package com.atiksh.taskFlow.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs `concurrency` worker threads. Each loops claim -> execute -> complete
 * and only waits (poll-interval-ms) when no job is available, so a busy queue
 * is drained as fast as the workers and database allow. Claims are safe across
 * threads and processes because they use SELECT ... FOR UPDATE SKIP LOCKED.
 * On shutdown, threads stop claiming and in-flight jobs are allowed to finish.
 */
@Component
@ConditionalOnProperty(
        prefix = "taskflow.worker",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class JobWorkerPool implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(JobWorkerPool.class);

    private final JobWorker jobWorker;
    private final int concurrency;
    private final long idleSleepMs;
    private final long shutdownTimeoutMs;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;

    public JobWorkerPool(
            JobWorker jobWorker,
            @Value("${taskflow.worker.concurrency:4}") int concurrency,
            @Value("${taskflow.worker.poll-interval-ms:500}") long idleSleepMs,
            @Value("${taskflow.worker.shutdown-timeout-ms:30000}") long shutdownTimeoutMs
    ) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("taskflow.worker.concurrency must be >= 1");
        }
        this.jobWorker = jobWorker;
        this.concurrency = concurrency;
        this.idleSleepMs = idleSleepMs;
        this.shutdownTimeoutMs = shutdownTimeoutMs;
    }

    @Override
    public synchronized void start() {
        running = true;
        for (int i = 0; i < concurrency; i++) {
            threads.add(Thread.ofPlatform().name("taskflow-worker-" + i).start(this::loop));
        }
        log.info("Started {} worker thread(s)", concurrency);
    }

    private void loop() {
        while (running) {
            boolean processed;
            try {
                processed = jobWorker.processOneJob();
            } catch (Exception exception) {
                // Keep a transient failure (e.g. database blip) from killing the thread.
                log.error("Unexpected error while processing a job", exception);
                processed = false;
            }
            if (!processed) {
                sleepQuietly(idleSleepMs);
            }
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        long deadline = System.currentTimeMillis() + shutdownTimeoutMs;
        for (Thread t : threads) {
            try {
                t.join(Math.max(1, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        threads.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
