package com.atiksh.taskFlow;

import com.atiksh.taskFlow.entity.Job;
import com.atiksh.taskFlow.service.JobService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Claims compare available_at with the database clock, so an immediately
 * runnable job must get its available_at from that clock too. With the
 * application clock, any skew delays new jobs by the skew: on WSL2/Docker the
 * database VM drifted up to ~0.8 s from the host, which showed up as a
 * sawtooth in queue wait. This test fails whenever the JVM clock is ahead of
 * the database's and available_at comes from the JVM.
 */
@SpringBootTest
@ActiveProfiles("test")
class DatabaseClockIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobService jobService;

    @BeforeEach
    void cleanTestDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE job_attempts, jobs, users CASCADE");
    }

    @Test
    void newJobIsClaimableByTheDatabaseClockImmediately() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id) VALUES (?)", userId);

        for (int i = 0; i < 20; i++) {
            Job job = jobService.createJob(userId, "SLEEP",
                    JsonMapper.builder().build().readTree("{\"ms\": 0}"), null, 3, null);

            assertEquals(Job.Status.QUEUED, job.getStatus());
            assertTrue(jdbcTemplate.queryForObject(
                    "SELECT available_at <= clock_timestamp() FROM jobs WHERE id = ?",
                    Boolean.class, job.getId()),
                    "available_at is in the database's future: it was not taken from the database clock");
        }
    }
}
