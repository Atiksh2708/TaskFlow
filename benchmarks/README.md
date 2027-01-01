# TaskFlow benchmarks

Every number here comes from the scripts in this folder; raw outputs are in
[`results/`](results/). Medians are over 3 runs unless stated.

## Platform

- Intel i7-13700H laptop, Windows 11; Temurin JDK 21.0.12.1 on the host.
- PostgreSQL 16.15 and Redis 7 in Docker Desktop (WSL2 backend), default
  Postgres settings (synchronous commit on). The database is reached through
  Docker's port forwarding, so every round trip crosses the VM boundary.
- k6 2.2.0 for HTTP load.
- Also running on the same machine during every run: the docker compose
  `taskflow-api`/`taskflow-worker` containers (idle, separate database) and
  Docker Desktop's Kubernetes cluster with the TaskFlow deployment and Argo CD.
  They add background load; all numbers were measured under the same conditions.
- Jobs are simulated (`SLEEP` with a duration, `SEND_EMAIL` prints a line).

## 1. Worker throughput (`drain.sh`, `scaling.sh`)

N jobs are inserted in one transaction; throughput is measured from the jobs'
own `completed_at` timestamps over the middle 80% of completions (excluding
JVM warm-up and the drain tail).

**Before:** the original poller handled one job per 500 ms tick:
**1.9 jobs/s** per worker (200 jobs in 105 s).

**After** (`JobWorkerPool`), 0 ms jobs, i.e. pure queue overhead (claim +
attempt row + completion, two transactions per job):

| Worker threads | Throughput (jobs/s), median [range] |
| --- | --- |
| 1 | 88.3 [87.8-90.7] (5 runs) |
| 2 | 185.7 [181.8-188.1] |
| 4 | 312.3 [312.3-314.7] |
| 8 | 527.9 [520.7-544.9] |
| 16 | 760.1 [750.0-766.7] |
| 2 processes x 8 | 749.8 [738.8-758.2] |

With 10 ms of simulated work per job:

| Worker threads | Throughput (jobs/s) |
| --- | --- |
| 1 | 31.4 [31.2-31.6] |
| 4 | 127.0 [126.5-127.2] |
| 16 | 445.6 [440.2-448.1] |

- 16 threads in one process and 8 threads in each of two processes reach the
  same ~750 jobs/s: the ceiling is the database (about 11 ms of round trips and
  commits per job per thread), not the JVM.
- "10 ms" jobs are really ~15 ms: `Thread.sleep` on Windows rounds up to the
  ~15.6 ms timer tick, which is why 1 thread gets 31 jobs/s rather than ~47.
- **Correctness under load: 285,000 jobs across these runs, 0 run more than
  once** (every job has exactly one attempt row).

## 2. Claim query index

`EXPLAIN ANALYZE` of the claim query with 200,000 queued and 200,000 finished
jobs:

| | Plan | Time per claim |
| --- | --- | --- |
| Before (V1 index) | Seq scan of 400k rows + 25 MB on-disk sort | 115 ms |
| After (V3 partial index on `created_at`) | Index scan, stops at first unlocked row | 0.05 ms |

The old index covered neither the `SCHEDULED` status nor the `created_at`
ordering the query uses.

## 3. Worker crash (`crash.sh`)

Two worker processes (8 threads each) drain 20,000 jobs of 5 ms; after 5 s one
is hard-killed (`taskkill /F`: no shutdown hooks, no completions). Lease 5 s,
heartbeat 1 s, recovery scan every 1 s, retry base 1 s.

| Run | Jobs succeeded | Jobs run twice | Kill to leases recovered | Kill to re-runs done |
| --- | --- | --- | --- | --- |
| 1 | 20,000 / 20,000 | 6 | 5.8 s | 6.4 s |
| 2 | 20,000 / 20,000 | 7 | 5.6 s | 7.1 s |
| 3 | 20,000 / 20,000 | 5 | 5.5 s | 7.0 s |

- No job lost, none dead-lettered. The jobs run twice are exactly the killed
  worker's in-flight jobs (the survivor logged recovering the same number):
  at-least-once delivery, as designed.
- Recovery time = lease (5 s) + up to one scan interval (1 s).
- Times compare the database clock (kill time) with the JVM clock (completion),
  so they carry up to ~0.5 s of skew (see section 5).

## 4. End to end (`e2e.sh`, `api-load.js`)

One API process and two worker processes (8 threads each). k6 submits 0 ms
jobs at a constant arrival rate (no coordinated omission): 15 s warm-up, then
30 s measured. API latency is k6's; enqueue-to-completion is
`completed_at - created_at` per job (both from JVM clocks on the same host),
for jobs submitted in the measured window. Rate limiting disabled (its 10
requests/minute per client is a product limit, not capacity).

| Rate (jobs/s) | Idle poll | API p50 / p99 | Enqueue to completion p50 / p95 / p99 |
| --- | --- | --- | --- |
| 100 | 500 ms | 6.4 / 13.6 ms | 36.8 / 113.8 / 139.3 ms |
| 250 | 500 ms | 6.8 / 15.0 ms | 35.2 / 99.3 / 244.8 ms |
| 250 | 50 ms | 7.5 / 14.1 ms | **20.4 / 29.3 / 38.5 ms** |
| 350 | 50 ms | 8.0 / 27.1 ms | 20.5 / 945.3 / 1,447.4 ms |
| 400 | 50 ms | 8.6 / 20.6 ms | 22.2 / 2,609.5 / 2,969.8 ms |
| 500 | 500 ms | 10.8 / 40.9 ms | 10.4 s (queue grows: saturated) |

- 0 failed requests and 0 retried jobs in every run.
- Sustainable rate with the API and workers sharing one Postgres on this
  laptop: about 250-300 jobs/s; the tail grows from ~350/s and the queue grows
  without bound by 500/s. (Drain alone reaches ~750/s: API inserts compete for
  the same database.)
- At low load, latency is mostly waiting for an idle worker to wake: a 500 ms
  idle poll leaves a ~245 ms p99 tail at 250/s; 50 ms removes it at the cost of
  ~320 empty claim queries per second per idle process. Postgres
  `LISTEN/NOTIFY` would remove both.

## 5. The clock-skew bug this found

Before commit `df0fe72`, end-to-end p95/p99 were 650-800 ms even at 100 jobs/s
([before](results/e2e-before-clock-fix.txt)). Bucketing queue wait by second
showed it rising 50 ms every second for ~14 s and then snapping back. Sampling
the host clock against Postgres's `clock_timestamp()` showed the Docker/WSL2
VM clock drifting ~55 ms/s and being corrected by ~1.4 s jumps (host minus
database swinging from about -0.8 s to +0.6 s).

Claims compare `available_at` with the database clock, but `available_at` was
set from the JVM's `Instant.now()`, so whenever the JVM clock was ahead, new
jobs looked "in the future" for the length of the skew. Scheduling times now
come from the database clock (leases already did). Effect at 250 jobs/s with
the default 500 ms poll: p50 / p95 / p99 went from 111.5 / 658.2 / 737.9 ms
to 35.2 / 99.3 / 244.8 ms.

## Reproduce

```bash
docker compose up -d postgres redis
./mvnw -DskipTests package
N=20000 EXTRA="--taskflow.worker.concurrency=8" bash benchmarks/drain.sh
bash benchmarks/scaling.sh > benchmarks/results/scaling.txt
N=20000 bash benchmarks/crash.sh
RATE=250 WORKER_EXTRA="--taskflow.worker.poll-interval-ms=50" bash benchmarks/e2e.sh
```

Scripts use a separate `taskflow_bench` database and truncate it before each
run. The API in `e2e.sh` listens on 8081 because the compose API takes 8080.
