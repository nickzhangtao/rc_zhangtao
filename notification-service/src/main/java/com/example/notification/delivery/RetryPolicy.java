package com.example.notification.delivery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
public class RetryPolicy {

    private final long baseDelaySeconds;
    private final long maxDelaySeconds;

    public RetryPolicy(
        @Value("${notification.retry.base-delay-seconds:5}") long baseDelaySeconds,
        @Value("${notification.retry.max-delay-seconds:600}") long maxDelaySeconds
    ) {
        this.baseDelaySeconds = baseDelaySeconds;
        this.maxDelaySeconds = maxDelaySeconds;
    }

    public Instant calculateNextRetryTime(int currentRetryCount) {
        long delay = Math.min(
            baseDelaySeconds * (1L << currentRetryCount),
            maxDelaySeconds
        );
        return Instant.now().plus(Duration.ofSeconds(delay));
    }

    public boolean shouldRetry(int currentRetryCount, int maxRetries) {
        return currentRetryCount < maxRetries;
    }
}
