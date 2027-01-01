#!/usr/bin/env bash
# Worker drain benchmark.
#
# Starts WORKERS worker processes (the built jar) against a dedicated database,
# inserts N jobs in one transaction (so all become visible at once), waits until
# every job has SUCCEEDED, then reports throughput from the jobs' own timestamps.
#
#   N=20000 WORKERS=1 EXTRA="--taskflow.worker.concurrency=8" bash benchmarks/drain.sh
#
# Throughput uses the middle 80% of completions (10th to 90th percentile of
# completed_at), which excludes JVM warm-up at the start and the drain tail.
# Requires: docker compose postgres running (container taskflow-postgres), Java 21.
set -euo pipefail
cd "$(dirname "$0")/.."

N="${N:-2000}"
WORKERS="${WORKERS:-1}"
JOB_TYPE="${JOB_TYPE:-SEND_EMAIL}"
PAYLOAD="${PAYLOAD:-{\"recipient\":\"bench@example.com\",\"subject\":\"drain\"\}}"
EXTRA="${EXTRA:-}"
DB="${DB:-taskflow_bench}"
TIMEOUT_S="${TIMEOUT_S:-900}"
JAR="${JAR:-$(ls target/taskFlow-*.jar | grep -v plain | head -1)}"
OUT="${OUT:-benchmarks/out}"
mkdir -p "$OUT"

pg() { docker exec -i taskflow-postgres psql -U taskflow -d "$DB" -v ON_ERROR_STOP=1 -tAq "$@"; }

if ! docker exec taskflow-postgres psql -U taskflow -d taskflow -tAc \
     "SELECT 1 FROM pg_database WHERE datname = '$DB'" | grep -q 1; then
  docker exec taskflow-postgres createdb -U taskflow "$DB"
fi

# Clear tables before any worker starts: TRUNCATE takes an ACCESS EXCLUSIVE
# lock and deadlocked against idle workers' claim queries when run after them.
if [ "$(pg -c "SELECT to_regclass('public.jobs') IS NOT NULL")" = "t" ]; then
  pg -c "TRUNCATE job_attempts, jobs, users CASCADE"
fi

pids=()
cleanup() { for p in "${pids[@]:-}"; do kill "$p" 2>/dev/null || true; done; wait 2>/dev/null || true; }
trap cleanup EXIT

for w in $(seq 1 "$WORKERS"); do
  log="$OUT/worker-$w.log"
  SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/$DB" \
  SPRING_MAIN_WEB_APPLICATION_TYPE=none \
  TASKFLOW_WORKER_ENABLED=true \
    java -jar "$JAR" $EXTRA > "$log" 2>&1 &
  pids+=("$!")
done

# Wait until every worker has started (Flyway has migrated the schema by then).
for w in $(seq 1 "$WORKERS"); do
  for _ in $(seq 1 120); do
    grep -q "Started TaskFlowApplication" "$OUT/worker-$w.log" && break
    if ! kill -0 "${pids[$((w-1))]}" 2>/dev/null; then echo "worker $w died:"; tail -20 "$OUT/worker-$w.log"; exit 1; fi
    sleep 0.5
  done
done

user_id="$(pg -c "INSERT INTO users (id) VALUES (gen_random_uuid()) RETURNING id" | head -1)"
pg -c "INSERT INTO jobs (id, user_id, job_type, payload, status, available_at, max_attempts, created_at)
       SELECT gen_random_uuid(), '$user_id', '$JOB_TYPE', '$PAYLOAD'::jsonb, 'QUEUED', now(), 3, clock_timestamp()
       FROM generate_series(1, $N)" > /dev/null

start=$(date +%s)
while true; do
  done_n="$(pg -c "SELECT count(*) FROM jobs WHERE status IN ('SUCCEEDED','DEAD_LETTERED')")"
  [ "$done_n" -ge "$N" ] && break
  if (( $(date +%s) - start > TIMEOUT_S )); then echo "TIMEOUT: $done_n/$N done"; break; fi
  sleep 0.5
done

pg -c "
WITH c AS (SELECT completed_at FROM jobs WHERE status = 'SUCCEEDED'),
     q AS (SELECT percentile_disc(0.1) WITHIN GROUP (ORDER BY completed_at) AS t10,
                  percentile_disc(0.9) WITHIN GROUP (ORDER BY completed_at) AS t90,
                  min(completed_at) AS t0, max(completed_at) AS t1, count(*) AS n FROM c)
SELECT format('RESULT jobs=%s succeeded=%s dead=%s | steady throughput=%s jobs/s | wall=%s s',
       $N, q.n,
       (SELECT count(*) FROM jobs WHERE status = 'DEAD_LETTERED'),
       round((0.8 * q.n / NULLIF(extract(epoch FROM q.t90 - q.t10), 0))::numeric, 1),
       round(extract(epoch FROM (SELECT max(completed_at) - min(started_at) FROM jobs))::numeric, 2))
FROM q;
SELECT format('RESULT attempts=%s | jobs with >1 attempt=%s | max attempts on one job=%s',
       (SELECT count(*) FROM job_attempts),
       (SELECT count(*) FROM jobs WHERE attempt_count > 1),
       (SELECT max(attempt_count) FROM jobs));"
