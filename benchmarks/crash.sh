#!/usr/bin/env bash
# Crash test: two worker processes drain N jobs; after KILL_AFTER seconds one is
# hard-killed (TerminateProcess / SIGKILL: no shutdown hooks, no completions).
# The survivor's recovery scheduler must reclaim the dead worker's leases.
#
#   N=20000 bash benchmarks/crash.sh
#
# Short lease (5 s), 1 s heartbeats, 1 s recovery scans and a 1 s retry base
# so recovery is visible within the run. Reports: every job succeeded, how many
# ran more than once (at-least-once duplicates), and recovery time.
set -euo pipefail
cd "$(dirname "$0")/.."

N="${N:-20000}"
CONC="${CONC:-8}"
SLEEP_MS="${SLEEP_MS:-5}"
KILL_AFTER="${KILL_AFTER:-5}"
DB="${DB:-taskflow_bench}"
JAR="${JAR:-$(ls target/taskFlow-*.jar | grep -v plain | head -1)}"
OUT="${OUT:-benchmarks/out}"
mkdir -p "$OUT"

pg() { docker exec -i taskflow-postgres psql -U taskflow -d "$DB" -v ON_ERROR_STOP=1 -tAq "$@"; }

# Clear tables before any worker starts (TRUNCATE deadlocks with live workers).
if [ "$(pg -c "SELECT to_regclass('public.jobs') IS NOT NULL")" = "t" ]; then
  pg -c "TRUNCATE job_attempts, jobs, users CASCADE"
fi

pids=()
cleanup() { for p in "${pids[@]:-}"; do kill "$p" 2>/dev/null || true; done; wait 2>/dev/null || true; }
trap cleanup EXIT

for w in 1 2; do
  SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/$DB" java -jar "$JAR" \
    --spring.main.web-application-type=none \
    --taskflow.worker.concurrency="$CONC" --spring.datasource.hikari.maximum-pool-size=$((CONC + 4)) \
    --taskflow.worker.lease-seconds=5 --taskflow.worker.heartbeat-interval-ms=1000 \
    --taskflow.worker.recovery-interval-ms=1000 --taskflow.retry.base-delay-seconds=1 \
    > "$OUT/crash-worker-$w.log" 2>&1 &
  pids+=("$!")
done
for w in 1 2; do
  for _ in $(seq 1 120); do grep -q "Started TaskFlowApplication" "$OUT/crash-worker-$w.log" && break; sleep 0.5; done
done

user_id="$(pg -c "INSERT INTO users (id) VALUES (gen_random_uuid()) RETURNING id" | head -1)"
pg -c "INSERT INTO jobs (id, user_id, job_type, payload, status, available_at, max_attempts, created_at)
       SELECT gen_random_uuid(), '$user_id', 'SLEEP', '{\"ms\": $SLEEP_MS}'::jsonb, 'QUEUED', now(), 3, clock_timestamp()
       FROM generate_series(1, $N)" > /dev/null

sleep "$KILL_AFTER"
victim="${pids[0]}"
winpid="$(cat /proc/$victim/winpid 2>/dev/null || echo)"
if [ -n "$winpid" ]; then taskkill //F //PID "$winpid" > /dev/null; else kill -9 "$victim"; fi
kill_at="$(pg -c "SELECT clock_timestamp()")"
in_flight="$(pg -c "SELECT count(*) FROM jobs WHERE status = 'RUNNING'")"
echo "RESULT killed worker 1 at $kill_at with $in_flight job(s) RUNNING across both workers"

start=$(date +%s)
while [ "$(pg -c "SELECT count(*) FROM jobs WHERE status IN ('SUCCEEDED','DEAD_LETTERED')")" -lt "$N" ]; do
  (( $(date +%s) - start > 600 )) && { echo "TIMEOUT"; break; }
  sleep 0.5
done

pg -c "
SELECT format('RESULT jobs=%s succeeded=%s dead_lettered=%s attempts=%s | jobs run more than once=%s',
  count(*), count(*) FILTER (WHERE status = 'SUCCEEDED'),
  count(*) FILTER (WHERE status = 'DEAD_LETTERED'),
  (SELECT count(*) FROM job_attempts), count(*) FILTER (WHERE attempt_count > 1))
FROM jobs;
SELECT format('RESULT kill -> leases recovered: %s s (lease 5 s, scans every 1 s) | kill -> re-runs done: %s s | kill -> all done: %s s',
  round(extract(epoch FROM (SELECT max(completed_at) FROM job_attempts WHERE status = 'FAILED') - '$kill_at'::timestamptz)::numeric, 1),
  round(extract(epoch FROM max(completed_at) FILTER (WHERE attempt_count > 1) - '$kill_at'::timestamptz)::numeric, 1),
  round(extract(epoch FROM max(completed_at) - '$kill_at'::timestamptz)::numeric, 1))
FROM jobs;
SELECT format('RESULT failed attempts by reason: %s', coalesce(string_agg(DISTINCT error_message, '; '), 'none'))
FROM job_attempts WHERE status = 'FAILED';"
grep -q "Recovered" "$OUT/crash-worker-2.log" && grep "Recovered" "$OUT/crash-worker-2.log" | sed 's/^.*Recovered/RESULT survivor log: Recovered/' | head -3
