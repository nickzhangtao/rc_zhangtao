package com.example.notification.controller;

import com.example.notification.model.CreateNotificationRequest;
import com.example.notification.model.NotificationResponse;
import com.example.notification.model.NotificationTask;
import com.example.notification.service.NotificationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @PostMapping
    public ResponseEntity<NotificationResponse> createNotification(
        @Valid @RequestBody CreateNotificationRequest request
    ) {
        NotificationTask task = notificationService.createTask(request);
        return ResponseEntity
            .status(HttpStatus.ACCEPTED)
            .body(NotificationResponse.from(task));
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<NotificationResponse> getNotification(@PathVariable Long taskId) {
        return notificationService.findById(taskId)
            .map(task -> ResponseEntity.ok(NotificationResponse.from(task)))
            .orElse(ResponseEntity.notFound().build());
    }
}
