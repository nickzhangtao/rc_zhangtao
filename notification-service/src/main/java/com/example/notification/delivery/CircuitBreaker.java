package com.example.notification.delivery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Component
public class CircuitBreaker {

    private final int failureThreshold;
    private final long cooldownSeconds;
    private final ConcurrentMap<String, HostState> hostStates = new ConcurrentHashMap<>();

    public CircuitBreaker(
        @Value("${notification.circuit-breaker.failure-threshold:10}") int failureThreshold,
        @Value("${notification.circuit-breaker.cooldown-seconds:60}") long cooldownSeconds
    ) {
        this.failureThreshold = failureThreshold;
        this.cooldownSeconds = cooldownSeconds;
    }

    public boolean isOpen(String targetUrl) {
        String host = extractHost(targetUrl);
        HostState state = hostStates.get(host);
        if (state == null) {
            return false;
        }
        return state.isOpen(cooldownSeconds);
    }

    public boolean allowProbe(String targetUrl) {
        String host = extractHost(targetUrl);
        HostState state = hostStates.get(host);
        if (state == null) {
            return true;
        }
        return state.allowProbe(cooldownSeconds);
    }

    public void recordSuccess(String targetUrl) {
        String host = extractHost(targetUrl);
        hostStates.remove(host);
    }

    public void recordFailure(String targetUrl) {
        String host = extractHost(targetUrl);
        hostStates.compute(host, (k, existing) -> {
            if (existing == null) {
                return new HostState(1, Instant.now(), false);
            }
            int newCount = existing.consecutiveFailures + 1;
            boolean shouldOpen = newCount >= failureThreshold;
            return new HostState(newCount, Instant.now(), shouldOpen);
        });
    }

    private String extractHost(String targetUrl) {
        try {
            URI uri = URI.create(targetUrl);
            return uri.getHost() + ":" + (uri.getPort() == -1 ? 80 : uri.getPort());
        } catch (Exception e) {
            return targetUrl;
        }
    }

    private record HostState(
        int consecutiveFailures,
        Instant lastFailureAt,
        boolean circuitOpen
    ) {
        boolean isOpen(long cooldownSeconds) {
            if (!circuitOpen) {
                return false;
            }
            return !cooldownExpired(cooldownSeconds);
        }

        boolean allowProbe(long cooldownSeconds) {
            if (!circuitOpen) {
                return true;
            }
            return cooldownExpired(cooldownSeconds);
        }

        private boolean cooldownExpired(long cooldownSeconds) {
            return Instant.now().isAfter(lastFailureAt.plusSeconds(cooldownSeconds));
        }
    }
}
