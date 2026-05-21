package com.example.notification.delivery;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CircuitBreakerTest {

    private CircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        circuitBreaker = new CircuitBreaker(3, 60);
    }

    @Test
    void isOpen_returnsFalseForNewHost() {
        assertFalse(circuitBreaker.isOpen("http://example.com/api"));
    }

    @Test
    void isOpen_returnsTrueAfterThresholdFailures() {
        String url = "http://example.com/api";

        circuitBreaker.recordFailure(url);
        circuitBreaker.recordFailure(url);
        assertFalse(circuitBreaker.isOpen(url));

        circuitBreaker.recordFailure(url);
        assertTrue(circuitBreaker.isOpen(url));
    }

    @Test
    void recordSuccess_resetsCircuitState() {
        String url = "http://example.com/api";

        circuitBreaker.recordFailure(url);
        circuitBreaker.recordFailure(url);
        circuitBreaker.recordFailure(url);
        assertTrue(circuitBreaker.isOpen(url));

        circuitBreaker.recordSuccess(url);
        assertFalse(circuitBreaker.isOpen(url));
    }

    @Test
    void circuitState_isPerHost() {
        String url1 = "http://host1.com/api";
        String url2 = "http://host2.com/api";

        circuitBreaker.recordFailure(url1);
        circuitBreaker.recordFailure(url1);
        circuitBreaker.recordFailure(url1);

        assertTrue(circuitBreaker.isOpen(url1));
        assertFalse(circuitBreaker.isOpen(url2));
    }

    @Test
    void allowProbe_returnsTrueForClosedCircuit() {
        String url = "http://example.com/api";
        assertTrue(circuitBreaker.allowProbe(url));
    }
}
