
package com.atiksh.taskFlow.worker;

import com.atiksh.taskFlow.entity.Job;
import com.atiksh.taskFlow.service.JobClaimService;
import com.atiksh.taskFlow.service.JobCompletionService;
import com.atiksh.taskFlow.service.LeaseLostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    private final JobClaimService jobClaimService;
    private final JobCompletionService jobCompletionService;
    private final JobExecutor jobExecutor;
    private final LeaseHeartbeat leaseHeartbeat;

    public JobWorker(
            JobClaimService jobClaimService,
            JobCompletionService jobCompletionService,
            JobExecutor jobExecutor,
            LeaseHeartbeat leaseHeartbeat
    ) {
        this.jobClaimService = jobClaimService;
        this.jobCompletionService = jobCompletionService;
        this.jobExecutor = jobExecutor;
        this.leaseHeartbeat = leaseHeartbeat;
    }

    /** Claims, runs and completes one job. Returns false if no job was available. */
    public boolean processOneJob() {
        Optional<Job> claimed = jobClaimService.claimNextJob();

        if (claimed.isEmpty()) {
            return false;
        }

        Job job = claimed.get();
        int attemptNumber = job.getAttemptCount();
        String workerId = job.getWorkerId();
        Exception failure = null;

        try (LeaseHeartbeat.Handle ignored =
                     leaseHeartbeat.start(job.getId(), workerId, attemptNumber)) {
            jobExecutor.execute(job);
        } catch (Exception exception) {
            failure = exception;
        }

        try {
            if (failure == null) {
                jobCompletionService.markSucceeded(job.getId(), workerId, attemptNumber);
            } else {
                jobCompletionService.markFailed(
                        job.getId(), workerId, attemptNumber, failure.getMessage());
            }
        } catch (LeaseLostException lost) {
            // The lease expired while the job ran and recovery took it back, so
            // this result is fenced off. At-least-once: the job runs again.
            log.warn("Discarded result of job {} attempt {}: {}",
                    job.getId(), attemptNumber, lost.getMessage());
        }

        return true;
    }
}
