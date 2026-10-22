package com.atiksh.taskFlow;

import com.atiksh.taskFlow.service.JobRecoveryService;
import com.atiksh.taskFlow.worker.JobWorker;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Helpers for lease tests: queue a job and run one worker while recovery keeps scanning. */
final class LeaseTestSupport {

    private LeaseTestSupport() {
    }

    static UUID queueSleepJob(JdbcTemplate jdbc, long sleepMs) {
        UUID userId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id) VALUES (?)", userId);
        jdbc.update("""
                INSERT INTO jobs (id, user_id, job_type, payload, status, available_at, max_attempts)
                VALUES (?, ?, 'SLEEP', ?::jsonb, 'QUEUED', now(), 3)
                """, jobId, userId, "{\"ms\": " + sleepMs + "}");
        return jobId;
    }

    /**
     * Runs jobWorker.processOneJob() on a thread while this thread calls the
     * recovery service every 100 ms, as the recovery scheduler would.
     * Returns how many expired leases recovery reclaimed meanwhile.
     */
    static int runWorkerWithRecovery(JobWorker worker, JobRecoveryService recovery) throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                worker.processOneJob();
            } catch (Throwable e) {
                error.set(e);
            }
        });
        AtomicInteger recovered = new AtomicInteger();
        while (t.isAlive()) {
            if (recovery.recoverNextExpiredJob()) recovered.incrementAndGet();
            t.join(100);
        }
        if (error.get() != null) throw new AssertionError("worker threw", error.get());
        return recovered.get();
    }

    static String status(JdbcTemplate jdbc, UUID jobId) {
        return jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, jobId);
    }

    static String attemptStatuses(JdbcTemplate jdbc, UUID jobId) {
        return String.join(",", jdbc.queryForList(
                "SELECT status FROM job_attempts WHERE job_id = ? ORDER BY attempt_number",
                String.class, jobId));
    }
}
