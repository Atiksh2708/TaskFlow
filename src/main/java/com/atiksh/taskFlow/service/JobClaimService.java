
package com.atiksh.taskFlow.service;

import com.atiksh.taskFlow.entity.Job;
import com.atiksh.taskFlow.entity.JobAttempt;
import com.atiksh.taskFlow.repository.JobAttemptRepository;
import com.atiksh.taskFlow.repository.JobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
import java.util.Optional;
import java.time.Instant;

@Service
public class JobClaimService {

    private final String workerId = "worker-" + UUID.randomUUID();
    private final JobRepository jobRepository;
    private final JobAttemptRepository jobAttemptRepository;
    private final long leaseSeconds;

    public JobClaimService(
            JobRepository jobRepository,
            JobAttemptRepository jobAttemptRepository,
            @Value("${taskflow.worker.lease-seconds:30}") long leaseSeconds
    ) {
        this.jobRepository = jobRepository;
        this.jobAttemptRepository = jobAttemptRepository;
        this.leaseSeconds = leaseSeconds;
    }

    @Transactional
    public Optional<Job> claimNextJob() {
        Optional<Job> nextJob = jobRepository.findNextJobToClaim();

        if (nextJob.isEmpty()) {
            return Optional.empty();
        }
        Job job = nextJob.get();
        Instant leaseExpiry = jobRepository.newLeaseExpiry(leaseSeconds);
        job.markRunning(workerId, leaseExpiry);

        jobRepository.save(job);

        JobAttempt attempt = new JobAttempt(
                job.getId(),
                job.getAttemptCount()
        );

        jobAttemptRepository.save(attempt);

        return Optional.of(job);
    }
}
