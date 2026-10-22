
package com.atiksh.taskFlow.worker;

import com.atiksh.taskFlow.entity.Job;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class JobExecutor {

    private static final long MAX_SLEEP_MS = 600_000;

    public void execute(Job job) {
        switch (job.getJobType()) {
            case "SEND_EMAIL" -> simulateEmail(job);
            case "SLEEP" -> simulateWork(job);
            default -> throw new IllegalArgumentException(
                    "Unsupported job type: " + job.getJobType()
            );
        }
    }

    private void simulateEmail(Job job) {
        String recipient = job.getPayload()
                .get("recipient")
                .asString();

        if (recipient == null || recipient.isBlank()) {
            throw new IllegalArgumentException(
                    "Email recipient is required"
            );
        }

        // Simulate work without sending a real email.
        System.out.println(
                "Simulated email job " + job.getId()
                        + " for recipient " + recipient
        );
    }

    // Simulated work of a given duration, payload {"ms": N}. Used by tests and
    // benchmarks to control how long a job holds its lease.
    private void simulateWork(Job job) {
        JsonNode ms = job.getPayload().get("ms");
        long durationMs = ms == null ? 0 : ms.asLong();

        if (durationMs < 0 || durationMs > MAX_SLEEP_MS) {
            throw new IllegalArgumentException(
                    "SLEEP duration must be between 0 and " + MAX_SLEEP_MS + " ms"
            );
        }

        try {
            Thread.sleep(durationMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running job " + job.getId());
        }
    }
}
