#!/usr/bin/env bash
# Worker throughput as worker threads and processes scale.
#   bash benchmarks/scaling.sh > benchmarks/results/scaling.txt
#
# Two workloads, each repeated REPS times per configuration:
#   SLEEP 0 ms : pure queue overhead (claim + attempt row + completion), the
#                ceiling the database round trips and commits allow.
#   SLEEP 10 ms: I/O-like work, where more concurrent workers should help.
# Job counts grow with concurrency so every run lasts long enough for a steady
# window. The Hikari pool is sized to the worker threads plus headroom for the
# heartbeat and recovery threads.
set -uo pipefail
cd "$(dirname "$0")/.."
REPS="${REPS:-3}"
OUT="${OUT:-benchmarks/out}"

run() {  # label N workers concurrency ms
  local label=$1 n=$2 workers=$3 conc=$4 ms=$5
  for r in $(seq 1 "$REPS"); do
    N=$n WORKERS=$workers JOB_TYPE=SLEEP PAYLOAD="{\"ms\":$ms}" \
      EXTRA="--taskflow.worker.concurrency=$conc --spring.datasource.hikari.maximum-pool-size=$((conc + 4))" \
      bash benchmarks/drain.sh > "$OUT/scaling-last.txt" 2>&1
    if grep -q RESULT "$OUT/scaling-last.txt"; then
      echo "$label rep=$r | $(grep RESULT "$OUT/scaling-last.txt" | sed 's/RESULT //' | tr '\n' ' ')"
    else
      echo "$label rep=$r | FAILED:"; tail -5 "$OUT/scaling-last.txt" | sed 's/^/    /'
    fi
  done
}

mkdir -p "$OUT"
echo "# platform: $(java -version 2>&1 | head -1); postgres $(docker exec taskflow-postgres postgres --version | awk '{print $3}') in Docker; $(date -u +%F)"
run "sleep0ms processes=1 threads=1"  3000 1 1 0
run "sleep0ms processes=1 threads=2"  5000 1 2 0
run "sleep0ms processes=1 threads=4" 10000 1 4 0
run "sleep0ms processes=1 threads=8" 20000 1 8 0
run "sleep0ms processes=1 threads=16" 20000 1 16 0
run "sleep0ms processes=2 threads=8" 20000 2 8 0
run "sleep10ms processes=1 threads=1"  1000 1 1 10
run "sleep10ms processes=1 threads=4"  4000 1 4 10
run "sleep10ms processes=1 threads=16" 10000 1 16 10
