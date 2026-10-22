package com.atiksh.taskFlow;

import com.atiksh.taskFlow.service.JobClaimService;
import com.atiksh.taskFlow.service.JobRecoveryService;
import com.atiksh.taskFlow.worker.JobWorker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lease expiry without heartbeats: a slow worker loses its job to recovery and
 * its late result is fenced off; a crashed worker's job is retried and
 * succeeds. Both show at-least-once delivery: the job runs again.
 * Retry backoff is 0 so retries are immediately claimable.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "taskflow.worker.lease-seconds=1",
        "taskflow.worker.heartbeat-interval-ms=0",
        "taskflow.retry.base-delay-seconds=0"
})
class LeaseExpiryIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobWorker jobWorker;

    @Autowired
    private JobClaimService jobClaimService;

    @Autowired
    private JobRecoveryService jobRecoveryService;

    @BeforeEach
    void cleanTestDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE job_attempts, jobs, users CASCADE");
    }

    @Test
    void slowWorkerLosesLeaseAndItsLateResultIsDiscarded() throws Exception {
        UUID jobId = LeaseTestSupport.queueSleepJob(jdbcTemplate, 2_500);  // 2.5x the lease

        int recovered = LeaseTestSupport.runWorkerWithRecovery(jobWorker, jobRecoveryService);

        assertEquals(1, recovered, "recovery should reclaim the expired lease once");
        // The slow worker finished after recovery: its success must not land.
        assertEquals("RETRY_WAIT", LeaseTestSupport.status(jdbcTemplate, jobId));
        assertEquals("FAILED", LeaseTestSupport.attemptStatuses(jdbcTemplate, jobId));

        // The retry runs the job again (it is still slower than the lease, so
        // shorten it) and succeeds as attempt 2.
        jdbcTemplate.update("UPDATE jobs SET payload = '{\"ms\": 0}'::jsonb WHERE id = ?", jobId);
        assertTrue(jobWorker.processOneJob());
        assertEquals("SUCCEEDED", LeaseTestSupport.status(jdbcTemplate, jobId));
        assertEquals("FAILED,SUCCEEDED", LeaseTestSupport.attemptStatuses(jdbcTemplate, jobId));
    }

    @Test
    void crashedWorkersJobIsRecoveredAndRetried() throws Exception {
        UUID jobId = LeaseTestSupport.queueSleepJob(jdbcTemplate, 0);

        // A worker claims the job and then dies: no execution, no heartbeat, no completion.
        assertTrue(jobClaimService.claimNextJob().isPresent());
        assertEquals("RUNNING", LeaseTestSupport.status(jdbcTemplate, jobId));

        long deadline = System.currentTimeMillis() + 10_000;
        while (!jobRecoveryService.recoverNextExpiredJob()) {
            assertTrue(System.currentTimeMillis() < deadline, "lease never expired");
            Thread.sleep(100);
        }
        assertEquals("RETRY_WAIT", LeaseTestSupport.status(jdbcTemplate, jobId));

        assertTrue(jobWorker.processOneJob(), "retry should be claimable");
        assertEquals("SUCCEEDED", LeaseTestSupport.status(jdbcTemplate, jobId));
        assertEquals("FAILED,SUCCEEDED", LeaseTestSupport.attemptStatuses(jdbcTemplate, jobId));
    }
}
