package com.example.notification.service;

import com.example.notification.delivery.DeliveryResult;
import com.example.notification.delivery.HttpDeliverer;
import com.example.notification.delivery.RetryPolicy;
import com.example.notification.model.CreateNotificationRequest;
import com.example.notification.model.NotificationTask;
import com.example.notification.model.TaskStatus;
import com.example.notification.repository.NotificationTaskRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationTaskRepository taskRepository;
    private final HttpDeliverer httpDeliverer;
    private final RetryPolicy retryPolicy;
    private final ObjectMapper objectMapper;

    public NotificationService(
        NotificationTaskRepository taskRepository,
        HttpDeliverer httpDeliverer,
        RetryPolicy retryPolicy
    ) {
        this.taskRepository = taskRepository;
        this.httpDeliverer = httpDeliverer;
        this.retryPolicy = retryPolicy;
        this.objectMapper = new ObjectMapper();
    }

    @Transactional
    public NotificationTask createTask(CreateNotificationRequest request) {
        NotificationTask task = new NotificationTask();
        task.setTargetUrl(request.targetUrl());
        task.setHttpMethod(request.httpMethod());
        task.setBody(request.body());
        task.setSourceSystem(request.sourceSystem());
        task.setMaxRetries(request.maxRetries());
        task.setStatus(TaskStatus.PENDING);

        if (request.headers() != null && !request.headers().isEmpty()) {
            try {
                task.setHeaders(objectMapper.writeValueAsString(request.headers()));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid headers format", e);
            }
        }

        return taskRepository.save(task);
    }

    public Optional<NotificationTask> findById(Long taskId) {
        return taskRepository.findById(taskId);
    }

    @Transactional
    public void processTask(NotificationTask task) {
        task.setStatus(TaskStatus.DELIVERING);
        taskRepository.save(task);

        DeliveryResult result = httpDeliverer.deliver(task);

        if (result.success()) {
            task.setStatus(TaskStatus.SUCCESS);
            task.setLastError(null);
        } else {
            handleFailure(task, result.errorMessage());
        }

        taskRepository.save(task);
    }

    private void handleFailure(NotificationTask task, String errorMessage) {
        task.setRetryCount(task.getRetryCount() + 1);
        task.setLastError(truncateError(errorMessage));

        if (retryPolicy.shouldRetry(task.getRetryCount(), task.getMaxRetries())) {
            task.setStatus(TaskStatus.RETRYING);
            task.setNextRetryAt(retryPolicy.calculateNextRetryTime(task.getRetryCount()));
            log.info("Task {} scheduled for retry #{} at {}",
                task.getId(), task.getRetryCount(), task.getNextRetryAt());
        } else {
            task.setStatus(TaskStatus.DEAD);
            log.warn("Task {} marked as DEAD after {} retries",
                task.getId(), task.getRetryCount());
        }
    }

    private String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 1000 ? error.substring(0, 1000) : error;
    }
}
