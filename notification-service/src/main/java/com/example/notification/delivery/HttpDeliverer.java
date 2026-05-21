package com.example.notification.delivery;

import com.example.notification.model.NotificationTask;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Map;

@Component
public class HttpDeliverer {

    private static final Logger log = LoggerFactory.getLogger(HttpDeliverer.class);

    private final CircuitBreaker circuitBreaker;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public HttpDeliverer(
        CircuitBreaker circuitBreaker,
        @Value("${notification.http.connect-timeout-seconds:5}") int connectTimeoutSeconds,
        @Value("${notification.http.read-timeout-seconds:30}") int readTimeoutSeconds
    ) {
        this.circuitBreaker = circuitBreaker;
        this.objectMapper = new ObjectMapper();
        this.restClient = RestClient.builder()
            .build();
    }

    public DeliveryResult deliver(NotificationTask task) {
        String targetUrl = task.getTargetUrl();

        if (circuitBreaker.isOpen(targetUrl) && !circuitBreaker.allowProbe(targetUrl)) {
            log.warn("Circuit breaker open for {}, skipping delivery", targetUrl);
            return DeliveryResult.circuitOpen();
        }

        try {
            var requestSpec = restClient.method(
                org.springframework.http.HttpMethod.valueOf(task.getHttpMethod())
            ).uri(targetUrl);

            if (task.getHeaders() != null && !task.getHeaders().isBlank()) {
                Map<String, String> headers = objectMapper.readValue(
                    task.getHeaders(),
                    new TypeReference<>() {}
                );
                headers.forEach(requestSpec::header);
            }

            if (task.getBody() != null) {
                requestSpec.body(task.getBody());
            }

            var response = requestSpec.retrieve()
                .onStatus(HttpStatusCode::isError, (req, res) -> {
                })
                .toBodilessEntity();

            int statusCode = response.getStatusCode().value();
            boolean success = response.getStatusCode().is2xxSuccessful();

            if (success) {
                circuitBreaker.recordSuccess(targetUrl);
                log.info("Delivery successful: taskId={}, status={}", task.getId(), statusCode);
                return DeliveryResult.success(statusCode);
            } else {
                circuitBreaker.recordFailure(targetUrl);
                log.warn("Delivery failed: taskId={}, status={}", task.getId(), statusCode);
                return DeliveryResult.failure(statusCode, "HTTP " + statusCode);
            }

        } catch (Exception e) {
            circuitBreaker.recordFailure(targetUrl);
            log.error("Delivery exception: taskId={}, error={}", task.getId(), e.getMessage());
            return DeliveryResult.failure(e.getMessage());
        }
    }
}
