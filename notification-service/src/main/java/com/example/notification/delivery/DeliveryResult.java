package com.example.notification.delivery;

public record DeliveryResult(
    boolean success,
    int statusCode,
    String errorMessage
) {
    public static DeliveryResult success(int statusCode) {
        return new DeliveryResult(true, statusCode, null);
    }

    public static DeliveryResult failure(String errorMessage) {
        return new DeliveryResult(false, 0, errorMessage);
    }

    public static DeliveryResult failure(int statusCode, String errorMessage) {
        return new DeliveryResult(false, statusCode, errorMessage);
    }

    public static DeliveryResult circuitOpen() {
        return new DeliveryResult(false, 0, "Circuit breaker is open");
    }
}
