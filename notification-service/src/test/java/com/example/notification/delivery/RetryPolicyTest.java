package com.example.notification.delivery;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class RetryPolicyTest {

    @Test
    void calculateNextRetryTime_shouldApplyExponentialBackoff() {
        RetryPolicy policy = new RetryPolicy(5, 600);

        Instant before = Instant.now();
        Instant retry1 = policy.calculateNextRetryTime(0);
        Instant retry2 = policy.calculateNextRetryTime(1);
        Instant retry3 = policy.calculateNextRetryTime(2);

        assertTrue(retry1.isAfter(before));
        assertTrue(retry2.isAfter(retry1));
        assertTrue(retry3.isAfter(retry2));

        long delay1 = Duration.between(before, retry1).toSeconds();
        long delay2 = Duration.between(before, retry2).toSeconds();

        assertTrue(delay1 >= 5 && delay1 <= 6);
        assertTrue(delay2 >= 10 && delay2 <= 11);
    }

    @Test
    void calculateNextRetryTime_shouldCapAtMaxDelay() {
        RetryPolicy policy = new RetryPolicy(5, 60);

        Instant retry10 = policy.calculateNextRetryTime(10);
        Instant now = Instant.now();

        long delay = Duration.between(now, retry10).toSeconds();
        assertTrue(delay <= 61);
    }

    @Test
    void shouldRetry_returnsTrueWhenRetriesRemaining() {
        RetryPolicy policy = new RetryPolicy(5, 600);

        assertTrue(policy.shouldRetry(0, 5));
        assertTrue(policy.shouldRetry(4, 5));
    }

    @Test
    void shouldRetry_returnsFalseWhenMaxRetriesReached() {
        RetryPolicy policy = new RetryPolicy(5, 600);

        assertFalse(policy.shouldRetry(5, 5));
        assertFalse(policy.shouldRetry(6, 5));
    }
}
