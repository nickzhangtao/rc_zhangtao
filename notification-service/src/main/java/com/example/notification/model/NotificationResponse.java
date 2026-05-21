package com.example.notification.model;

import java.time.Instant;

public record NotificationResponse(
    Long taskId,
    TaskStatus status,
    Integer retryCount,
    Instant createdAt,
    String lastError
) {
    public static NotificationResponse from(NotificationTask task) {
        return new NotificationResponse(
            task.getId(),
            task.getStatus(),
            task.getRetryCount(),
            task.getCreatedAt(),
            task.getLastError()
        );
    }
}
