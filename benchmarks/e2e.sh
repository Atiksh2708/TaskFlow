#!/usr/bin/env bash
# End-to-end benchmark: one API process plus WORKERS worker processes; k6
# submits SLEEP jobs at RATE/s for DURATION. Reports API latency (k6) and,
# from the database, enqueue-to-completion latency per job.
#
#   RATE=250 DURATION=30s WORKERS=2 CONC=8 bash benchmarks/e2e.sh
#
# Both created_at (API) and completed_at (worker) come from JVMs on the same
# host, so their difference is meaningful. The rate limiter is disabled: its
# default of 10 requests/minute per client is a product limit, not capacity.
set -euo pipefail
cd "$(dirname "$0")/.."

RATE="${RATE:-250}"
DURATION="${DURATION:-30s}"
WARMUP_S="${WARMUP_S:-15}"
WORKERS="${WORKERS:-2}"
CONC="${CONC:-8}"
SLEEP_MS="${SLEEP_MS:-0}"  # 0: system latency only (Windows sleeps >= ~15 ms)
PORT="${PORT:-8081}"
WORKER_EXTRA="${WORKER_EXTRA:-}"  # e.g. --taskflow.worker.poll-interval-ms=50  # 8080 is often taken by the docker compose api container
DB="${DB:-taskflow_bench}"
JAR="${JAR:-$(ls target/taskFlow-*.jar | grep -v plain | head -1)}"
OUT="${OUT:-benchmarks/out}"
mkdir -p "$OUT"
USER_ID=00000000-0000-0000-0000-0000000000e2

pg() { docker exec -i taskflow-postgres psql -U taskflow -d "$DB" -v ON_ERROR_STOP=1 -tAq "$@"; }

pids=()
cleanup() { for p in "${pids[@]:-}"; do kill "$p" 2>/dev/null || true; done; wait 2>/dev/null || true; }
trap cleanup EXIT

start_app() {  # name, then extra args
  local name=$1; shift
  SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/$DB" java -jar "$JAR" "$@" > "$OUT/$name.log" 2>&1 &
  pids+=("$!")
}
wait_started() {
  for _ in $(seq 1 120); do grep -q "Started TaskFlowApplication" "$OUT/$1.log" && return; sleep 0.5; done
  echo "$1 did not start"; tail -20 "$OUT/$1.log"; exit 1
}

# Clear tables before any process starts (TRUNCATE deadlocks with live workers).
if [ "$(pg -c "SELECT to_regclass('public.jobs') IS NOT NULL")" = "t" ]; then
  pg -c "TRUNCATE job_attempts, jobs, users CASCADE"
fi
start_app api --server.port="$PORT" --taskflow.worker.enabled=false --taskflow.rate-limit.enabled=false \
  --spring.datasource.hikari.maximum-pool-size=32
wait_started api
pg -c "INSERT INTO users (id) VALUES ('$USER_ID')"
for w in $(seq 1 "$WORKERS"); do
  start_app "e2e-worker-$w" --spring.main.web-application-type=none \
    --taskflow.worker.concurrency="$CONC" --spring.datasource.hikari.maximum-pool-size=$((CONC + 4)) $WORKER_EXTRA
done
for w in $(seq 1 "$WORKERS"); do wait_started "e2e-worker-$w"; done

k6 run -q -e BASE_URL="http://localhost:$PORT" -e WARMUP="${WARMUP_S}s" -e RATE="$RATE" -e DURATION="$DURATION" -e USER_ID="$USER_ID" -e SLEEP_MS="$SLEEP_MS" \
  --summary-export "$OUT/e2e-k6-$RATE.json" benchmarks/api-load.js > "$OUT/e2e-k6-$RATE.txt" 2>&1 || true
grep -E "scenario:submit" "$OUT/e2e-k6-$RATE.txt" | sed 's/^ */K6 /'

total="$(pg -c "SELECT count(*) FROM jobs")"
for _ in $(seq 1 240); do
  [ "$(pg -c "SELECT count(*) FROM jobs WHERE status IN ('SUCCEEDED','DEAD_LETTERED')")" -ge "$total" ] && break
  sleep 0.5
done

pg -c "
SELECT format('RESULT submitted=%s succeeded=%s attempts=%s jobs_with_retries=%s',
  count(*), count(*) FILTER (WHERE status = 'SUCCEEDED'),
  (SELECT count(*) FROM job_attempts), count(*) FILTER (WHERE attempt_count > 1))
FROM jobs;
SELECT format('RESULT measured window (after warm-up), enqueue-to-completion ms: p50=%s p95=%s p99=%s max=%s | queue wait p50=%s p99=%s',
  round(percentile_cont(0.50) WITHIN GROUP (ORDER BY e2e)::numeric, 1),
  round(percentile_cont(0.95) WITHIN GROUP (ORDER BY e2e)::numeric, 1),
  round(percentile_cont(0.99) WITHIN GROUP (ORDER BY e2e)::numeric, 1),
  round(max(e2e)::numeric, 1),
  round(percentile_cont(0.50) WITHIN GROUP (ORDER BY wait)::numeric, 1),
  round(percentile_cont(0.99) WITHIN GROUP (ORDER BY wait)::numeric, 1))
FROM (SELECT extract(epoch FROM completed_at - created_at) * 1000 AS e2e,
             extract(epoch FROM started_at - created_at) * 1000 AS wait
      FROM jobs
      WHERE status = 'SUCCEEDED'
        AND created_at >= (SELECT min(created_at) FROM jobs) + make_interval(secs => $WARMUP_S)) t;"
