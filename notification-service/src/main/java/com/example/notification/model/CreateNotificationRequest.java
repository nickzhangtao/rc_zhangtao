package com.example.notification.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Map;

public record CreateNotificationRequest(
    @NotBlank(message = "targetUrl is required")
    String targetUrl,

    @Pattern(regexp = "^(GET|POST|PUT|PATCH|DELETE)$", message = "httpMethod must be GET, POST, PUT, PATCH, or DELETE")
    String httpMethod,

    Map<String, String> headers,

    String body,

    String sourceSystem,

    @Min(value = 1, message = "maxRetries must be at least 1")
    @Max(value = 10, message = "maxRetries cannot exceed 10")
    Integer maxRetries
) {
    public CreateNotificationRequest {
        if (httpMethod == null || httpMethod.isBlank()) {
            httpMethod = "POST";
        }
        if (maxRetries == null) {
            maxRetries = 5;
        }
    }
}
