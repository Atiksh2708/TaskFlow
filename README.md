# TaskFlow

A job queue built on PostgreSQL. Clients submit jobs over a REST API, and a pool of
workers picks them up, runs them, retries failures with backoff, and recovers jobs
from workers that crash mid-run. No job is lost, and a job only runs twice when its
worker died while running it.

Java 21 · Spring Boot · PostgreSQL 16 · Redis · Docker · Kubernetes · Argo CD · k6

**Measured on a laptop** (details in [`benchmarks/`](benchmarks/README.md)):

| | |
| --- | --- |
| Worker throughput | **1.9 → 760 jobs/s** (old single poller vs. 16-thread worker pool) |
| Duplicate runs | **0** across 285,000 jobs in the scaling runs |
| Worker hard-killed mid-run | **20,000 / 20,000** jobs still succeed; leases recovered in ~5.5 s |
| End to end at 250 jobs/s | enqueue-to-completion p50 / p99 **20 / 39 ms**, API p99 **14 ms** |
| Claim query at 400k rows | **115 ms → 0.05 ms** with a partial index |

## How it works

```mermaid
flowchart LR
    C[Client] -->|POST /api/v1/jobs| A[API]
    A -->|rate limit check| R[(Redis)]
    A -->|insert job| P[(PostgreSQL)]
    W1[Worker pool] -->|claim: FOR UPDATE SKIP LOCKED| P
    W2[Worker pool] -->|claim: FOR UPDATE SKIP LOCKED| P
    W1 -.->|heartbeat renews lease| P
    S[Recovery scan] -->|requeue expired leases| P
```

- **Claiming.** Each worker thread claims the oldest ready job with
  `SELECT ... FOR UPDATE SKIP LOCKED`, so many threads and processes can pull from one
  table without ever taking the same job.
- **Leases and heartbeats.** A claimed job gets a lease (30 s by default). While the
  job runs, a background heartbeat renews it. If the worker dies, the lease runs out
  and the recovery scan puts the job back in the queue.
- **Fenced completion.** A worker can only mark a job done if it still holds the
  lease for that attempt. A worker that lost its lease (for example after a long
  pause) has its late result discarded instead of overwriting the retry.
- **Retries.** Failures move to `RETRY_WAIT` with exponential backoff (5 s base,
  300 s cap) and go to `DEAD_LETTERED` after `maxAttempts`.
- **Idempotent submission.** A client can send an `idempotencyKey`. Sending the same
  request twice returns the original job; reusing the key with a different request
  returns `409 Conflict`. This also holds when two identical requests race.
- **Rate limiting.** A token bucket per client, implemented as a Lua script in Redis
  so the check is atomic. It returns `429` with `Retry-After` when empty.
- **One clock.** All scheduling times come from the database clock
  (`clock_timestamp()`), never the JVM's. See the bug below for why.

**Delivery guarantee: at least once.** If a worker is killed mid-job, that job runs
again on another worker. In the crash test, the jobs that ran twice were exactly the
killed worker's in-flight jobs (5–7 per run). Job handlers should therefore be
idempotent; the idempotency key only deduplicates submissions.

Job states: `QUEUED`, `SCHEDULED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `RETRY_WAIT`,
`DEAD_LETTERED`, `CANCELLED`.

## A bug the benchmarks found

End-to-end p99 was around 740 ms even at low load, in a sawtooth that climbed 50 ms
every second and then reset. The cause was clock skew: the Docker/WSL2 VM clock
drifted about 55 ms/s against the host and got corrected in ~1.4 s jumps. Jobs got
their `available_at` from the JVM clock, but claims compared it with the database
clock, so whenever the JVM was ahead, new jobs looked like they were scheduled in the
future. Taking scheduling times from the database clock fixed it: at 250 jobs/s,
p99 went from **738 ms to 245 ms** (and to 39 ms with a 50 ms idle poll).

## API

| Method | Path | |
| --- | --- | --- |
| `POST` | `/api/v1/jobs` | Submit a job |
| `GET` | `/api/v1/jobs/{id}` | Get one job |
| `GET` | `/api/v1/jobs?userId=...&page=0&size=20` | List a user's jobs, newest first |

```bash
curl -X POST localhost:8080/api/v1/jobs \
  -H "Content-Type: application/json" \
  -d '{
        "userId": "7f2c1a9e-3b4d-4c8e-9a1f-2d6b8e0c5a13",
        "jobType": "SEND_EMAIL",
        "payload": {"recipient": "test@example.com"},
        "maxAttempts": 3,
        "idempotencyKey": "welcome-email-42"
      }'
```

Optional fields: `scheduledAt` (run later), `maxAttempts` (1–10),
`idempotencyKey`. Job types are simulated: `SEND_EMAIL` logs a line and `SLEEP`
waits `{"ms": N}`, which the tests and benchmarks use for controllable work.

## Run it

```bash
docker compose up -d      # Postgres, Redis, API on :8080 and a worker
./mvnw test               # needs Postgres and Redis running (see compose.yaml)
```

Worker settings in `application.yaml` (defaults):

```yaml
taskflow:
  worker:
    concurrency: 4              # threads per process
    poll-interval-ms: 500       # only when the queue is empty
    lease-seconds: 30
    heartbeat-interval-ms: 10000
  retry:
    base-delay-seconds: 5
    max-delay-seconds: 300
```

## Tests

Integration tests run against real Postgres and Redis (also in CI). They cover:

- 8 threads draining 500 jobs: every job runs exactly once
- a 5 s job with a 2 s lease is kept alive by heartbeats and runs once
- a worker that loses its lease has its late result discarded, and the retry succeeds
- a worker that "crashes" after claiming is recovered and retried
- idempotent submission (same request returns the same job, a changed payload gets `409`)
- retries with backoff, dead-lettering after the last attempt, and the rate limiter

Removing `FOR UPDATE SKIP LOCKED` or disabling heartbeats makes these tests fail.

## Deployment

- **CI** (GitHub Actions): builds and tests against Postgres and Redis service
  containers, then publishes the Docker image to GHCR.
- **Kubernetes**: manifests for the API, workers and Postgres in [`k8s/base`](k8s/base).
- **GitOps**: an Argo CD `Application` ([`k8s/application.yaml`](k8s/application.yaml))
  syncs the cluster from `main` with self-heal on.

## Limits and next steps

- The ceiling is the database: about 11 ms of round trips per job per thread, so
  16 threads in one process and 8 threads in each of two processes both reach
  ~750 jobs/s. Claiming several jobs per transaction would raise it.
- Idle workers poll. A 50 ms poll keeps latency low but costs ~320 empty queries
  per second per idle process. Postgres `LISTEN/NOTIFY` would remove that trade-off.
- All numbers are from one laptop with Postgres in a Docker VM and other containers
  running. Jobs are simulated, and `Thread.sleep` on Windows rounds up to ~15.6 ms.
