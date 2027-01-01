package com.atiksh.taskFlow;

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

/** A job that runs longer than its lease keeps it through heartbeats and runs exactly once. */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "taskflow.worker.lease-seconds=2",
        "taskflow.worker.heartbeat-interval-ms=300"
})
class HeartbeatIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobWorker jobWorker;

    @Autowired
    private JobRecoveryService jobRecoveryService;

    @BeforeEach
    void cleanTestDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE job_attempts, jobs, users CASCADE");
    }

    @Test
    void jobLongerThanLeaseKeepsItAndRunsOnce() throws Exception {
        UUID jobId = LeaseTestSupport.queueSleepJob(jdbcTemplate, 5_000);  // 2.5x the lease

        int recovered = LeaseTestSupport.runWorkerWithRecovery(jobWorker, jobRecoveryService);

        assertEquals(0, recovered, "recovery must not take a job whose lease is being renewed");
        assertEquals("SUCCEEDED", LeaseTestSupport.status(jdbcTemplate, jobId));
        assertEquals("SUCCEEDED", LeaseTestSupport.attemptStatuses(jdbcTemplate, jobId));
    }
}
