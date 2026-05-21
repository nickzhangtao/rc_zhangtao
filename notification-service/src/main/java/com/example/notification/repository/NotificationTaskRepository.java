package com.example.notification.repository;

import com.example.notification.model.NotificationTask;
import com.example.notification.model.TaskStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface NotificationTaskRepository extends JpaRepository<NotificationTask, Long> {

    @Query("SELECT t FROM NotificationTask t WHERE " +
           "(t.status = :pendingStatus) OR " +
           "(t.status = :retryingStatus AND t.nextRetryAt <= :now) " +
           "ORDER BY t.createdAt ASC")
    List<NotificationTask> findDispatchableTasks(
        @Param("pendingStatus") TaskStatus pendingStatus,
        @Param("retryingStatus") TaskStatus retryingStatus,
        @Param("now") Instant now
    );

    List<NotificationTask> findByStatus(TaskStatus status);
}
