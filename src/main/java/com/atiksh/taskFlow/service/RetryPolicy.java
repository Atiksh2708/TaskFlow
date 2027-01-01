package com.atiksh.taskFlow.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Exponential backoff: base * 2^(attempt - 1), capped at max. */
@Component
public class RetryPolicy {

    private final long baseRetryDelaySeconds;
    private final long maxRetryDelaySeconds;

    public RetryPolicy(
            @Value("${taskflow.retry.base-delay-seconds:5}") long baseRetryDelaySeconds,
            @Value("${taskflow.retry.max-delay-seconds:300}") long maxRetryDelaySeconds
    ) {
        this.baseRetryDelaySeconds = baseRetryDelaySeconds;
        this.maxRetryDelaySeconds = maxRetryDelaySeconds;
    }

    public long calculateRetryDelay(int attemptCount) {
        int exponent = Math.min(Math.max(attemptCount - 1, 0), 10);

        return Math.min(
                baseRetryDelaySeconds * (1L << exponent),
                maxRetryDelaySeconds
        );
    }
}
