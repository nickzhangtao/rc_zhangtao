package com.example.notification.controller;

import com.example.notification.model.NotificationTask;
import com.example.notification.model.TaskStatus;
import com.example.notification.service.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(NotificationController.class)
class NotificationControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private NotificationService notificationService;

    @Test
    void createNotification_returnsAccepted() throws Exception {
        NotificationTask task = createTask(1L, TaskStatus.PENDING);
        when(notificationService.createTask(any())).thenReturn(task);

        String requestBody = """
            {
                "targetUrl": "https://example.com/callback",
                "httpMethod": "POST",
                "body": "{\\"userId\\":\\"123\\"}",
                "sourceSystem": "user-service"
            }
            """;

        mockMvc.perform(post("/api/v1/notifications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.taskId").value(1))
            .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void createNotification_returnsBadRequestForMissingUrl() throws Exception {
        String requestBody = """
            {
                "httpMethod": "POST",
                "body": "{\\"userId\\":\\"123\\"}"
            }
            """;

        mockMvc.perform(post("/api/v1/notifications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody))
            .andExpect(status().isBadRequest());
    }

    @Test
    void getNotification_returnsTaskWhenFound() throws Exception {
        NotificationTask task = createTask(1L, TaskStatus.SUCCESS);
        when(notificationService.findById(1L)).thenReturn(Optional.of(task));

        mockMvc.perform(get("/api/v1/notifications/1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.taskId").value(1))
            .andExpect(jsonPath("$.status").value("SUCCESS"));
    }

    @Test
    void getNotification_returnsNotFoundWhenMissing() throws Exception {
        when(notificationService.findById(999L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/notifications/999"))
            .andExpect(status().isNotFound());
    }

    private NotificationTask createTask(Long id, TaskStatus status) {
        NotificationTask task = new NotificationTask();
        task.setId(id);
        task.setStatus(status);
        task.setTargetUrl("https://example.com/callback");
        task.setHttpMethod("POST");
        task.setCreatedAt(Instant.now());
        return task;
    }
}
