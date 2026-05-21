package com.example.notification.service;

import com.example.notification.model.NotificationTask;
import com.example.notification.model.TaskStatus;
import com.example.notification.repository.NotificationTaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Component
public class TaskDispatcher {

    private static final Logger log = LoggerFactory.getLogger(TaskDispatcher.class);

    private final NotificationTaskRepository taskRepository;
    private final NotificationService notificationService;
    private final int batchSize;

    public TaskDispatcher(
        NotificationTaskRepository taskRepository,
        NotificationService notificationService,
        @Value("${notification.dispatcher.batch-size:100}") int batchSize
    ) {
        this.taskRepository = taskRepository;
        this.notificationService = notificationService;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${notification.dispatcher.poll-interval-ms:1000}")
    public void dispatchPendingTasks() {
        List<NotificationTask> tasks = taskRepository.findDispatchableTasks(
            TaskStatus.PENDING,
            TaskStatus.RETRYING,
            Instant.now()
        );

        if (tasks.isEmpty()) {
            return;
        }

        int toProcess = Math.min(tasks.size(), batchSize);
        log.info("Dispatching {} tasks (found {})", toProcess, tasks.size());

        for (int i = 0; i < toProcess; i++) {
            NotificationTask task = tasks.get(i);
            try {
                notificationService.processTask(task);
            } catch (Exception e) {
                log.error("Unexpected error processing task {}: {}", task.getId(), e.getMessage());
            }
        }
    }
}
