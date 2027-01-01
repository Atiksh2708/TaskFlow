
package com.atiksh.taskFlow.service;

import com.atiksh.taskFlow.repository.JobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class JobHeartbeatService {

    private final JobRepository jobRepository;
    private final long leaseSeconds;

    public JobHeartbeatService(
            JobRepository jobRepository,
            @Value("${taskflow.worker.lease-seconds:30}") long leaseSeconds
    ) {
        this.jobRepository = jobRepository;
        this.leaseSeconds = leaseSeconds;
    }

    /** Extends the lease if this worker still holds it; false if the lease is already lost. */
    @Transactional
    public boolean renewLease(
            UUID jobId,
            String workerId,
            int attemptNumber
    ) {
        return jobRepository.renewLease(
                jobId,
                workerId,
                attemptNumber,
                leaseSeconds
        ) == 1;
    }
}
