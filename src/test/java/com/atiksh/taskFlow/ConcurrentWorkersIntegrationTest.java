package com.atiksh.taskFlow;

import com.atiksh.taskFlow.worker.JobWorker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Many workers claiming from one queue at the same time: SKIP LOCKED must hand
 * each job to exactly one of them. Workers are driven directly (the pool is
 * disabled) so the test controls when they start.
 */
@SpringBootTest
@ActiveProfiles("test")
class ConcurrentWorkersIntegrationTest {

    private static final int JOBS = 500;
    private static final int THREADS = 8;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobWorker jobWorker;

    @BeforeEach
    void cleanTestDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE job_attempts, jobs, users CASCADE");
    }

    @Test
    void concurrentWorkersRunEveryJobExactlyOnce() throws Exception {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id) VALUES (?)", userId);
        jdbcTemplate.update("""
                INSERT INTO jobs (id, user_id, job_type, payload, status, available_at, max_attempts)
                SELECT gen_random_uuid(), ?, 'SLEEP', '{"ms": 0}'::jsonb, 'QUEUED', now(), 3
                FROM generate_series(1, ?)
                """, userId, JOBS);

        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        List<AtomicInteger> perThread = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            AtomicInteger processed = new AtomicInteger();
            perThread.add(processed);
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                    while (jobWorker.processOneJob()) {
                        processed.incrementAndGet();
                    }
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }));
        }
        go.countDown();
        for (Thread t : threads) t.join(60_000);

        assertNull(error.get(), () -> "worker thread failed: " + error.get());
        assertEquals(JOBS, perThread.stream().mapToInt(AtomicInteger::get).sum(),
                "jobs processed across threads");
        assertEquals(JOBS, count("SELECT count(*) FROM jobs WHERE status = 'SUCCEEDED'"));
        assertEquals(JOBS, count("SELECT count(*) FROM job_attempts"),
                "one attempt per job: no job was claimed twice");
        assertEquals(1, count("SELECT max(attempt_count) FROM jobs"));
        assertEquals(0, count("SELECT count(*) FROM job_attempts WHERE status <> 'SUCCEEDED'"));
        long busyThreads = perThread.stream().filter(n -> n.get() > 0).count();
        assertTrue(busyThreads > 1, "expected claims spread over several threads, got " + busyThreads);
    }

    private int count(String sql) {
        return jdbcTemplate.queryForObject(sql, Integer.class);
    }
}
