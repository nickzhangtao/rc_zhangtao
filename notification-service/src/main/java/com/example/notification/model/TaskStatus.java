package com.example.notification.model;

/**
 * Notification task status enumeration.
 * 
 * State machine:
 * PENDING --> DELIVERING --> SUCCESS
 *                 |
 *          (failure, retries left)
 *                 v
 *             RETRYING --> DELIVERING
 *                 |
 *          (max retries reached)
 *                 v
 *               DEAD
 */
public enum TaskStatus {
    /**
     * Task created, waiting for dispatcher to pick up.
     */
    PENDING,

    /**
     * Task is being delivered (HTTP call in progress).
     */
    DELIVERING,

    /**
     * Delivery succeeded.
     */
    SUCCESS,

    /**
     * Delivery failed, waiting for retry.
     */
    RETRYING,

    /**
     * Max retries exhausted, task is dead.
     */
    DEAD
}
