package com.atiksh.taskFlow.worker;

import com.atiksh.taskFlow.service.JobHeartbeatService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Renews a running job's lease in the background while it executes, so a job
 * longer than one lease is not recovered and run again. An interval of 0
 * disables heartbeats (used by tests to show what happens without them).
 */
@Component
public class LeaseHeartbeat {

    private static final Logger log = LoggerFactory.getLogger(LeaseHeartbeat.class);

    private final JobHeartbeatService heartbeatService;
    private final long intervalMs;
    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "taskflow-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public LeaseHeartbeat(
            JobHeartbeatService heartbeatService,
            @Value("${taskflow.worker.heartbeat-interval-ms:10000}") long intervalMs
    ) {
        this.heartbeatService = heartbeatService;
        this.intervalMs = intervalMs;
    }

    public Handle start(UUID jobId, String workerId, int attemptNumber) {
        Handle handle = new Handle();
        if (intervalMs > 0) {
            handle.future = executor.scheduleWithFixedDelay(
                    () -> renew(handle, jobId, workerId, attemptNumber),
                    intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }
        return handle;
    }

    private void renew(Handle handle, UUID jobId, String workerId, int attemptNumber) {
        try {
            if (!heartbeatService.renewLease(jobId, workerId, attemptNumber)) {
                // Lease already expired or the job was recovered: stop renewing.
                handle.lost = true;
                handle.close();
                log.warn("Lost lease on job {} attempt {}", jobId, attemptNumber);
            }
        } catch (Exception e) {
            // Transient database error: keep trying; the lease may still expire.
            log.warn("Heartbeat failed for job {} attempt {}", jobId, attemptNumber, e);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** Stops the heartbeat when closed; reports whether the lease was lost. */
    public static final class Handle implements AutoCloseable {
        private volatile ScheduledFuture<?> future;
        private volatile boolean lost;

        public boolean leaseLost() {
            return lost;
        }

        @Override
        public void close() {
            ScheduledFuture<?> f = future;
            if (f != null) f.cancel(false);
        }
    }
}
