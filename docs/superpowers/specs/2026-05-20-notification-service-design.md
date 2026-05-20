# API Notification Service - Design Specification

## 1. Problem Understanding

Enterprise internal business systems need to call external vendor HTTP APIs when key events occur. Examples:

- User registers via third-party ad system -> notify the ad platform
- User subscription payment succeeds -> notify CRM to update contact status
- User purchases product -> notify inventory system for stock changes

**Core challenge**: Different vendors have different URLs, headers, and body formats. Business systems don't care about responses -- they only need assurance that notifications are reliably delivered.

**Goal**: Design and implement an internal service that accepts notification requests from business systems and reliably delivers them to target endpoints.

## 2. System Boundaries

### Problems We Solve

| Problem | How |
|---------|-----|
| Unified notification acceptance | Standard REST API for all business systems |
| Reliable delivery | Persist-first, then async delivery; no message loss |
| Failure retry | Exponential backoff with configurable max retries |
| Circuit breaking | Per-host circuit breaker prevents cascading failures |
| Observability (basic) | Status query API for notification tasks |

### Problems We Explicitly Don't Solve

| Problem | Reason |
|---------|--------|
| Protocol transformation | We are a "delivery pipeline", not an "integration platform". Business systems construct complete requests (URL, headers, body). |
| Idempotency guarantee | We provide at-least-once semantics. Idempotency is the external system's responsibility -- it's beyond our system boundary. |
| Response callback to callers | Requirements state "business systems don't care about return values". |
| Auth proxy (OAuth/signature) | Business systems pre-populate auth headers in the request. Adding auth management would significantly expand scope. |
| Rate limiting / traffic shaping | V1 doesn't need it. Discussed in evolution section. |

**Boundary rationale**: The system is positioned as a reliable HTTP delivery pipe. Every "not solved" item would turn it into an integration platform -- a fundamentally different (and much larger) system.

## 3. Architecture

### Overview

```
+-------------------+     +----------------------------------------------+
|  Business         |     |         Notification Service                 |
|  System A/B/C     |---->|                                              |
|                   |POST |  +------------+    +--------------------+    |
+-------------------+     |  | REST API   |--->| notification_task  |    |
                          |  | Controller |    |    (DB Table)      |    |
                          |  +------------+    +---------+----------+    |
                          |                              |               |
                          |                    +---------v----------+    |
                          |                    |  TaskDispatcher    |    |
                          |                    |  (Scheduled Poll)  |    |
                          |                    +---------+----------+    |
                          |                              |               |
                          |                    +---------v----------+    |
                          |                    |  HttpDeliverer     |    |
                          |                    |  + CircuitBreaker  |    |
                          |                    +--------------------+    |
                          +----------------------------------------------+
```

### Core Components

| Component | Responsibility |
|-----------|---------------|
| `NotificationController` | Receives notification requests, validates parameters, persists to DB, returns taskId |
| `NotificationTask` | JPA Entity -- stores target URL, headers, body, status, retry count, etc. |
| `TaskDispatcher` | Scheduled polling of DB for PENDING/RETRYING tasks, dispatches to HttpDeliverer |
| `HttpDeliverer` | Executes HTTP calls, handles responses, updates task status |
| `RetryPolicy` | Calculates next retry time using exponential backoff |
| `CircuitBreaker` | Per-host circuit breaker -- pauses delivery after consecutive failures |
| `TaskQueryController` | Query notification status (optional convenience endpoint) |

### Data Model

```sql
CREATE TABLE notification_task (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    -- Request content
    target_url      VARCHAR(2048) NOT NULL,
    http_method     VARCHAR(10) DEFAULT 'POST',
    headers         TEXT,           -- JSON format
    body            TEXT,
    -- Status management
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING',
                    -- PENDING / DELIVERING / SUCCESS / RETRYING / DEAD
    retry_count     INT DEFAULT 0,
    max_retries     INT DEFAULT 5,
    next_retry_at   TIMESTAMP,
    last_error      VARCHAR(1024),
    -- Metadata
    source_system   VARCHAR(100),   -- Source business system identifier
    created_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_task_dispatch ON notification_task(status, next_retry_at);
```

### Task State Machine

```
PENDING --(picked up by dispatcher)--> DELIVERING --(success)--> SUCCESS
                                            |
                                      (failure, retries remaining)
                                            |
                                            v
                                        RETRYING --(picked up again)--> DELIVERING
                                            |
                                      (failure, max retries reached)
                                            |
                                            v
                                          DEAD
```

## 4. Delivery Semantics

**At-least-once**.

- Once a notification is accepted (HTTP 202 returned to the caller), the system guarantees at least one delivery attempt.
- Retries may cause duplicate deliveries. External systems must handle idempotency.

**Why not exactly-once?** Exactly-once requires the external system to cooperate (e.g., provide an idempotency key check endpoint). This is beyond our system boundary and would couple us to vendor implementations.

**Why not at-most-once?** The requirements explicitly state "ensure notifications are reliably delivered". At-most-once would mean accepting message loss, which contradicts the core requirement.

## 5. Retry Strategy

### Exponential Backoff

```
retryDelay = min(baseDelay * 2^retryCount, maxDelay)
```

| Retry # | Delay (baseDelay=5s) |
|---------|---------------------|
| 1       | 10s                 |
| 2       | 20s                 |
| 3       | 40s                 |
| 4       | 80s                 |
| 5       | 160s (~2.7min)      |

- **Max retries**: 5 (configurable per request)
- **Max delay cap**: 10 minutes
- **After max retries**: Task status becomes `DEAD`

### What We Intentionally Skip (V1)

- **Jitter**: Production systems should add random jitter to prevent thundering herd. V1 skips this for simplicity, but the design accommodates it (just modify the delay formula).
- **Per-vendor retry config**: All targets share the same retry policy. Configurable per-vendor policies are a V2 feature.

## 6. Circuit Breaker

### Design

Per **target host** circuit breaker:

```
CLOSED --(consecutive failures >= threshold)--> OPEN --(cooldown expires)--> HALF_OPEN
                                                                                |
                                                                     (probe succeeds) | (probe fails)
                                                                          v                v
                                                                       CLOSED            OPEN
```

- **Failure threshold**: 10 consecutive failures
- **Cooldown period**: 60 seconds
- **HALF_OPEN behavior**: Allow 1 probe request. Success -> CLOSED, Failure -> OPEN.
- **Storage**: In-memory `Map<String, CircuitBreakerState>`. Not persisted -- restart resets to CLOSED, which is safe because retries will re-probe.

### Why Hand-Written Instead of Resilience4j

For an MVP/assignment context, a hand-written implementation demonstrates understanding of the pattern. In production, Resilience4j (or similar) would be preferred for thread-safety guarantees, metrics integration, and configuration flexibility.

## 7. Dead Letter Handling

Tasks reaching `DEAD` status:
- **Remain in DB** -- not deleted, queryable via status API
- **No automatic alerting in V1** -- operators query dead letters manually
- **No manual re-trigger in V1** -- future feature: `POST /api/v1/notifications/{taskId}/retry`

## 8. API Design

### Submit Notification

```http
POST /api/v1/notifications
Content-Type: application/json

{
  "targetUrl": "https://ads.example.com/callback",
  "httpMethod": "POST",
  "headers": {
    "Authorization": "Bearer xxx",
    "X-Custom-Header": "value"
  },
  "body": "{\"userId\":\"123\",\"event\":\"registration\"}",
  "sourceSystem": "user-service",
  "maxRetries": 5
}
```

**Response** `202 Accepted`:
```json
{
  "taskId": "10001",
  "status": "PENDING"
}
```

### Query Notification Status

```http
GET /api/v1/notifications/{taskId}
```

**Response** `200 OK`:
```json
{
  "taskId": "10001",
  "status": "SUCCESS",
  "retryCount": 2,
  "createdAt": "2026-05-20T10:00:00Z",
  "lastError": null
}
```

## 9. Project Structure

```
notification-service/
├── pom.xml
├── src/main/java/com/example/notification/
│   ├── NotificationApplication.java
│   ├── controller/
│   │   └── NotificationController.java
│   ├── model/
│   │   ├── NotificationTask.java           // JPA Entity
│   │   ├── TaskStatus.java                 // Status enum
│   │   └── CreateNotificationRequest.java  // Request DTO
│   ├── repository/
│   │   └── NotificationTaskRepository.java // Spring Data JPA
│   ├── service/
│   │   ├── NotificationService.java        // Business logic
│   │   └── TaskDispatcher.java             // Scheduled polling
│   ├── delivery/
│   │   ├── HttpDeliverer.java              // HTTP delivery execution
│   │   └── CircuitBreaker.java             // Circuit breaker
│   └── config/
│       └── DispatcherConfig.java           // Scheduler config
├── src/main/resources/
│   ├── application.yml
│   └── schema.sql
├── src/test/java/...
├── docs/
│   ├── DESIGN.md
│   └── AI-USAGE.md
└── README.md
```

## 10. Technology Choices

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Framework | Spring Boot 3.x + Java 17 | Mature ecosystem, LTS version |
| Database | H2 (embedded) | Zero deployment dependency for MVP; replaceable with MySQL/PostgreSQL in production |
| HTTP Client | Spring RestClient | Native to Spring Boot 3.x, no extra dependency |
| Scheduling | `@Scheduled` | Simple fixed-rate polling; no need for Quartz |
| Circuit Breaker | Hand-written | Demonstrates pattern understanding; Resilience4j for production |
| Testing | JUnit 5 + Mockito | Standard Java testing stack |

### Why Not Use External Message Queue

**Decision**: Use DB-as-queue instead of RabbitMQ/Kafka.

**Reasoning**:
- Requirements say "MVP", not production-grade. DB-based queue has zero external dependencies.
- Notification volume in the described scenarios (user registration, payment, purchase) is moderate -- DB polling handles this easily.
- DB provides natural persistence and queryability that MQ requires additional infrastructure to achieve.

**Alternative**: In production with >10K notifications/minute, replace with RabbitMQ (simpler) or Kafka (if ordering matters). The abstract `TaskStore` interface in the design allows this swap without changing delivery logic.

## 11. Evolution Path

| Phase | Trigger | Direction |
|-------|---------|-----------|
| V1 (current) | < 1000 notifications/min | DB polling, single instance |
| V2 | Volume grows 10x | DB -> Message Queue (RabbitMQ/Kafka), multiple consumers |
| V3 | Multi-tenant / SLA differentiation | Per-target delivery policies, rate limiting, priority queues |
| V4 | Near-real-time requirement | Event-driven immediate delivery, DB as fallback only |

### Multi-Instance Considerations (V2+)

When scaling to multiple instances:
- **Task claiming**: Use `SELECT ... FOR UPDATE SKIP LOCKED` to prevent duplicate consumption. No need for distributed locks (Redis/ZooKeeper) -- DB row-level locking suffices.
- **Circuit breaker state sharing**: Either accept per-instance independent circuit breakers (simpler, slightly less accurate) or share state via Redis (more accurate, more complex).

## 12. AI Assistance Disclosure

### Where AI Provided Key Help
- Initial architecture brainstorming and approach comparison
- Data model field design suggestions
- Code structure organization

### AI Suggestions Not Adopted
1. **Kafka/RabbitMQ for V1**: Over-engineering for an MVP
2. **Distributed locks (Redisson/ZooKeeper)**: Not needed for single-instance V1
3. **Full observability stack (Prometheus + Grafana + ELK)**: Overkill; logs + status API suffice
4. **Webhook callbacks to business systems**: Requirements explicitly say callers don't care about responses

### Key Decisions Made Independently
1. **DB polling over event-driven**: Simplicity wins when latency tolerance is high
2. **Hand-written circuit breaker**: Demonstrates understanding vs. importing a library (context: this is an assignment)
3. **System positioned as "delivery pipe" not "integration platform"**: This boundary decision drives every "not solved" item and keeps scope manageable
4. **No idempotency guarantee at service level**: Pushed to external systems because it's inherently their responsibility (they own the business logic to determine "duplicate")
