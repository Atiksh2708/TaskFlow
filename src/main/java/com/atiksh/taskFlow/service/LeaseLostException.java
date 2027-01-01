package com.atiksh.taskFlow.service;

/**
 * Thrown when a worker tries to complete a job it no longer owns: its lease
 * expired, the job was recovered, or another attempt has started. The result is
 * fenced off; under at-least-once delivery the job runs (or has run) again.
 */
public class LeaseLostException extends IllegalStateException {

    public LeaseLostException(String message) {
        super(message);
    }
}
