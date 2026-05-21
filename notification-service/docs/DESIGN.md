# API 通知系统设计文档

## 1. 问题理解

企业内部多个业务系统在关键事件发生时，需要调用外部供应商提供的 HTTP API 进行通知：

- 用户通过第三方广告系统引流并成功注册后，通知对应的广告系统
- 用户订阅付款成功后，通知 CRM 系统更改 Contact 状态
- 用户购买商品后，通知库存系统进行库存变更

**核心挑战**：不同供应商的 API 地址、Header、Body 格式各不相同。业务系统本身不关心外部 API 的返回值，只需确保通知请求能够被稳定、可靠地送达。

**目标**：设计并实现一个内部服务，接收业务系统提交的外部 HTTP 通知请求，并尽可能可靠地投递到目标地址。

## 2. 系统边界

### 2.1 我选择解决的问题

| 问题 | 解决方案 |
|------|----------|
| 统一通知接收 | 提供标准 REST API，所有业务系统统一调用 |
| 可靠投递 | 先持久化再异步投递，确保不丢消息 |
| 失败重试 | 指数退避重试，可配置最大重试次数 |
| 熔断保护 | 按目标主机熔断，防止雪崩效应 |
| 基础可观测性 | 提供任务状态查询 API |

### 2.2 我明确不解决的问题

| 问题 | 不解决的原因 |
|------|--------------|
| 协议转换 | 本系统定位是"投递管道"，不是"集成平台"。业务系统负责构造完整请求（URL、Header、Body）。 |
| 幂等保证 | 我们提供 at-least-once 语义。幂等性是外部系统的责任——超出了我们的系统边界。 |
| 返回值回调 | 需求明确"业务系统不关心返回值"。 |
| 认证代理（OAuth/签名） | 业务系统在请求中预填充认证信息。添加认证管理会显著扩大系统范围。 |
| 限流/流量整形 | V1 不需要。在演进路径中讨论。 |

**边界划定的依据**：系统定位为可靠的 HTTP 投递管道。每一个"不解决"的问题都会把它变成一个集成平台——这是一个完全不同（且大得多）的系统。

## 3. 整体架构

### 3.1 架构图

```
+-------------------+     +----------------------------------------------+
|  业务系统         |     |           通知服务                           |
|  A/B/C           |---->|                                              |
|                  |POST |  +------------+    +--------------------+    |
+-------------------+     |  | REST API   |--->| notification_task  |    |
                          |  | Controller |    |    (DB 表)         |    |
                          |  +------------+    +---------+----------+    |
                          |                              |               |
                          |                    +---------v----------+    |
                          |                    |  TaskDispatcher    |    |
                          |                    |  (定时轮询)        |    |
                          |                    +---------+----------+    |
                          |                              |               |
                          |                    +---------v----------+    |
                          |                    |  HttpDeliverer     |    |
                          |                    |  + CircuitBreaker  |    |
                          |                    +--------------------+    |
                          +----------------------------------------------+
```

### 3.2 核心组件

| 组件 | 职责 |
|------|------|
| `NotificationController` | 接收通知请求，校验参数，持久化到 DB，返回 taskId |
| `NotificationTask` | JPA 实体——存储目标 URL、Header、Body、状态、重试次数等 |
| `TaskDispatcher` | 定时轮询 DB 中 PENDING/RETRYING 的任务，分发给 HttpDeliverer |
| `HttpDeliverer` | 执行 HTTP 调用，处理响应，更新任务状态 |
| `RetryPolicy` | 使用指数退避计算下次重试时间 |
| `CircuitBreaker` | 按目标主机熔断——连续失败后暂停投递 |

### 3.3 数据模型

```sql
CREATE TABLE notification_task (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    -- 请求内容
    target_url      VARCHAR(2048) NOT NULL,
    http_method     VARCHAR(10) DEFAULT 'POST',
    headers         TEXT,           -- JSON 格式
    body            TEXT,
    -- 状态管理
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING',
                    -- PENDING / DELIVERING / SUCCESS / RETRYING / DEAD
    retry_count     INT DEFAULT 0,
    max_retries     INT DEFAULT 5,
    next_retry_at   TIMESTAMP,
    last_error      VARCHAR(1024),
    -- 元数据
    source_system   VARCHAR(100),   -- 来源业务系统标识
    created_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_task_dispatch ON notification_task(status, next_retry_at);
```

### 3.4 任务状态机

```
PENDING --(被调度器拾取)--> DELIVERING --(成功)--> SUCCESS
                                 |
                           (失败，有剩余重试次数)
                                 |
                                 v
                             RETRYING --(再次被拾取)--> DELIVERING
                                 |
                           (失败，达到最大重试次数)
                                 |
                                 v
                               DEAD
```

## 4. 可靠性与失败处理

### 4.1 投递语义：At-Least-Once（至少一次）

- 一旦通知被接收（向调用方返回 HTTP 202），系统保证至少尝试投递一次
- 重试可能导致重复投递，外部系统必须处理幂等性

**为什么不是 Exactly-Once？** 精确一次需要外部系统配合（如提供幂等键检查接口），这超出了我们的系统边界，会与供应商实现耦合。

**为什么不是 At-Most-Once？** 需求明确要求"确保通知可靠送达"。至多一次意味着接受消息丢失，与核心需求矛盾。

### 4.2 重试策略：指数退避

```
retryDelay = min(baseDelay * 2^retryCount, maxDelay)
```

| 重试次数 | 延迟（baseDelay=5s） |
|----------|---------------------|
| 1        | 10s                 |
| 2        | 20s                 |
| 3        | 40s                 |
| 4        | 80s                 |
| 5        | 160s (~2.7分钟)     |

- **最大重试次数**：5（可按请求配置）
- **最大延迟上限**：10 分钟
- **达到最大重试次数后**：任务状态变为 `DEAD`

**V1 有意跳过的设计**：
- **抖动（Jitter）**：生产系统应添加随机抖动以防止惊群效应。V1 为简化跳过，但设计上可容纳（只需修改延迟公式）
- **按供应商重试配置**：所有目标共享相同重试策略，可配置的按供应商策略是 V2 特性

### 4.3 熔断器设计

按**目标主机**熔断：

```
CLOSED --(连续失败 >= 阈值)--> OPEN --(冷却期过后)--> HALF_OPEN
                                                          |
                                               (探测成功) | (探测失败)
                                                    v          v
                                                 CLOSED       OPEN
```

- **失败阈值**：10 次连续失败
- **冷却期**：60 秒
- **HALF_OPEN 行为**：允许 1 个探测请求。成功 -> CLOSED，失败 -> OPEN
- **存储**：内存 `ConcurrentMap<String, HostState>`。不持久化——重启后重置为 CLOSED，因为重试会重新探测

**为什么手写而不用 Resilience4j？** 对于 MVP/作业场景，手写实现能展示对模式的理解。生产环境中，Resilience4j（或类似库）更优，因为有线程安全保证、指标集成和配置灵活性。

### 4.4 死信处理

达到 `DEAD` 状态的任务：
- **保留在 DB 中**——不删除，可通过状态 API 查询
- **V1 无自动告警**——运维人员手动查询死信
- **V1 无手动重触发**——未来特性：`POST /api/v1/notifications/{taskId}/retry`

## 5. API 设计

### 5.1 提交通知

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

**响应** `202 Accepted`：
```json
{
  "taskId": "10001",
  "status": "PENDING"
}
```

### 5.2 查询通知状态

```http
GET /api/v1/notifications/{taskId}
```

**响应** `200 OK`：
```json
{
  "taskId": "10001",
  "status": "SUCCESS",
  "retryCount": 2,
  "createdAt": "2026-05-20T10:00:00Z",
  "lastError": null
}
```

## 6. 技术选型

| 决策 | 选择 | 理由 |
|------|------|------|
| 框架 | Spring Boot 3.x + Java 17 | 成熟生态，LTS 版本 |
| 数据库 | H2（嵌入式） | MVP 零部署依赖；生产可替换为 MySQL/PostgreSQL |
| HTTP 客户端 | Spring RestClient | Spring Boot 3.x 原生支持，无额外依赖 |
| 调度 | `@Scheduled` | 简单的固定频率轮询；无需 Quartz |
| 熔断器 | 手写实现 | 展示模式理解；生产用 Resilience4j |
| 测试 | JUnit 5 + Mockito | 标准 Java 测试栈 |

### 为什么不用外部消息队列？

**决策**：使用 DB 作为队列，而不是 RabbitMQ/Kafka。

**理由**：
- 需求说"MVP"，不是生产级。基于 DB 的队列零外部依赖
- 描述场景中的通知量（用户注册、支付、购买）是中等规模——DB 轮询完全能处理
- DB 提供天然的持久化和可查询性，MQ 需要额外基础设施才能实现

**替代方案**：生产环境中如果 >10K 通知/分钟，替换为 RabbitMQ（更简单）或 Kafka（如果需要顺序）。设计中的抽象接口 `NotificationTaskRepository` 允许这种替换而不改变投递逻辑。

## 7. 关键工程决策与取舍

### 7.1 DB 轮询 vs 事件驱动

**选择**：DB 轮询

**取舍**：
- ✅ 零外部依赖，部署简单
- ✅ 天然持久化和可查询
- ❌ 轮询间隔带来的延迟（~1s）
- ❌ 高并发下 DB 压力

**依据**：需求场景对实时性要求不高（秒级延迟可接受），业务量中等。简单性 > 性能优化。

### 7.2 手写熔断器 vs Resilience4j

**选择**：手写实现

**取舍**：
- ✅ 展示对模式的理解（作业场景）
- ✅ 代码透明，无黑盒
- ❌ 缺少生产级线程安全考量
- ❌ 缺少指标集成

**依据**：作业场景下，展示理解比使用库更有价值。生产环境应用 Resilience4j。

### 7.3 不做协议转换

**选择**：业务系统自己构造完整请求

**取舍**：
- ✅ 系统职责清晰：只做投递
- ✅ 不与供应商 API 格式耦合
- ❌ 业务系统需要了解供应商格式

**依据**：系统定位是"投递管道"，不是"集成平台"。转换逻辑属于业务系统的领域。

### 7.4 不保证幂等

**选择**：At-least-once，幂等由外部系统负责

**取舍**：
- ✅ 系统边界清晰
- ✅ 不依赖外部系统提供幂等检查接口
- ❌ 可能重复投递

**依据**：幂等性的业务逻辑（判定什么是"重复"）属于外部系统，我们无权定义。

## 8. 演进路径

### 8.1 演进阶段总览

| 阶段 | 触发条件 | 核心变化 | 复杂度增量 |
|------|----------|----------|------------|
| V1（当前） | < 1000 通知/分钟 | DB 轮询，单实例 | 基线 |
| V2 | 流量 10x，需要水平扩展 | 多实例 + 任务认领优化 | +20% |
| V3 | 流量 100x，延迟敏感 | 消息队列替代 DB 轮询 | +100% |
| V4 | 多租户 / SLA 差异化 | 优先级队列 + 限流 | +50% |
| V5 | 近实时 + 高可用要求 | 事件驱动 + 多活部署 | +200% |

### 8.2 V1 → V2：多实例水平扩展

**触发信号**：
- 单实例 CPU 持续 >70%
- DB 轮询延迟 >5s
- 通知量 >5000/分钟

**方案设计**：

```
                    ┌─────────────────┐
                    │   Load Balancer │
                    └────────┬────────┘
              ┌──────────────┼──────────────┐
              ▼              ▼              ▼
        ┌──────────┐   ┌──────────┐   ┌──────────┐
        │ Instance │   │ Instance │   │ Instance │
        │    A     │   │    B     │   │    C     │
        └────┬─────┘   └────┬─────┘   └────┬─────┘
             │              │              │
             └──────────────┼──────────────┘
                            ▼
                    ┌───────────────┐
                    │   MySQL/PG    │
                    │  (主库)       │
                    └───────────────┘
```

**关键技术决策**：

| 问题 | 方案 | 理由 |
|------|------|------|
| 任务重复消费 | `SELECT ... FOR UPDATE SKIP LOCKED` | 利用 DB 原生行锁，无需引入 Redis/ZooKeeper |
| 熔断状态共享 | 各实例独立熔断 | 接受略不精确换取架构简单；实际影响：某实例多尝试几次 |
| 数据库选型 | MySQL 8.0+ 或 PostgreSQL | H2 仅用于开发；生产需要持久化和主从复制 |
| 部署方式 | K8s Deployment + HPA | 基于 CPU/内存自动扩缩容 |

**任务认领 SQL**：
```sql
-- MySQL 8.0+ / PostgreSQL 9.5+
SELECT * FROM notification_task 
WHERE status IN ('PENDING', 'RETRYING') 
  AND (next_retry_at IS NULL OR next_retry_at <= NOW())
ORDER BY created_at ASC
LIMIT 100
FOR UPDATE SKIP LOCKED;
```

**为什么不用分布式锁？**
- `SKIP LOCKED` 是数据库原生特性，性能高、无额外依赖
- Redis 分布式锁增加故障点，且需要处理锁续期、死锁等问题
- 任务认领场景天然适合"抢占式"而非"协调式"

**V2 不做的事情**：
- 不引入消息队列（DB 仍能承受）
- 不做跨机房部署（单机房足够）
- 不做读写分离（写多读少场景，意义不大）

---

### 8.3 V2 → V3：消息队列替代 DB 轮询

**触发信号**：
- DB 连接池频繁耗尽
- 轮询间隔已无法满足延迟要求（<100ms）
- 通知量 >50000/分钟
- 需要削峰填谷能力

**架构变化**：

```
┌──────────────┐     ┌─────────────────────────────────────────────┐
│  业务系统    │     │              通知服务                       │
│  A/B/C       │────▶│  ┌──────────┐      ┌───────────────────┐   │
└──────────────┘     │  │ REST API │─────▶│   RabbitMQ/Kafka  │   │
                     │  └──────────┘      └─────────┬─────────┘   │
                     │                              │             │
                     │       ┌──────────────────────┼─────┐       │
                     │       ▼                      ▼     ▼       │
                     │  ┌─────────┐           ┌─────────┐         │
                     │  │Consumer │           │Consumer │  ...    │
                     │  │   A     │           │   B     │         │
                     │  └─────────┘           └─────────┘         │
                     │       │                      │             │
                     │       └──────────┬──────────┘             │
                     │                  ▼                         │
                     │          ┌───────────────┐                 │
                     │          │   MySQL/PG    │                 │
                     │          │ (状态存储)    │                 │
                     │          └───────────────┘                 │
                     └─────────────────────────────────────────────┘
```

**消息队列选型**：

| 方案 | 优势 | 劣势 | 适用场景 |
|------|------|------|----------|
| **RabbitMQ** | 成熟稳定、延迟低（ms级）、支持优先级队列、死信队列原生支持 | 吞吐量有上限（~10万/秒）、集群运维复杂 | 通知量 <10万/秒，需要灵活路由 |
| **Kafka** | 吞吐量极高（百万/秒）、持久化强、支持回溯 | 延迟较高（10-100ms）、不支持消息优先级、运维成本高 | 通知量 >10万/秒，需要日志审计 |
| **Redis Streams** | 轻量、延迟低、已有 Redis 则零增量成本 | 持久化依赖 RDB/AOF、消费者组功能较弱 | 团队熟悉 Redis，规模中等 |

**我的推荐**：RabbitMQ

**理由**：
1. 通知场景天然适合"任务队列"模型，RabbitMQ 的 Work Queue 模式完美匹配
2. 死信队列（DLX）原生支持，失败消息自动进入死信，无需额外开发
3. 优先级队列支持为 V4 铺路
4. 团队学习成本低于 Kafka

**消息流转设计**：
```
Producer                  RabbitMQ                     Consumer
   │                         │                            │
   │  ──publish──▶          │                            │
   │              notification.pending                   │
   │                         │  ──────deliver────────▶   │
   │                         │                           │
   │                         │  ◀────ack (成功)────      │
   │                         │                           │
   │                         │  ◀────nack (失败)────     │
   │              notification.retry (TTL=delay)         │
   │                         │  ──(TTL过期)──▶           │
   │              notification.pending                   │
   │                         │                           │
   │              (max retries exceeded)                 │
   │              notification.dead                      │
   │                         │                            │
```

**DB 角色变化**：
- V1-V2：DB 是队列（存储 + 调度）
- V3：DB 仅存储状态（任务记录、查询、审计）

**代码层面的适配**：
```java
// V1-V2: TaskDispatcher 直接查 DB
@Scheduled(fixedDelay = 1000)
public void dispatch() {
    List<Task> tasks = repository.findDispatchable();
    tasks.forEach(this::process);
}

// V3: 改为 MQ Consumer
@RabbitListener(queues = "notification.pending")
public void onMessage(NotificationMessage msg) {
    process(msg);
}
```

**V3 不做的事情**：
- 不做多机房部署（单机房 RabbitMQ 集群足够）
- 不做消息去重（保持 at-least-once，幂等推给下游）
- 不做复杂路由（所有通知走同一队列）

---

### 8.4 V3 → V4：多租户与 SLA 差异化

**触发信号**：
- 不同业务方有不同优先级需求（支付 > 营销）
- 某些目标系统需要限流（合同约定 QPS 上限）
- 需要按来源系统隔离故障

**能力增量**：

| 能力 | 实现方式 | 技术选型 |
|------|----------|----------|
| 优先级队列 | RabbitMQ Priority Queue / 多队列 | `x-max-priority` 或 `payment.pending` + `marketing.pending` |
| 按目标限流 | 令牌桶 / 滑动窗口 | Resilience4j RateLimiter 或 Guava RateLimiter |
| 租户隔离 | 独立队列 + 独立消费者组 | 每租户一个 vhost 或 queue 前缀 |
| SLA 监控 | 投递延迟 P99、成功率 | Prometheus + Grafana |

**优先级队列设计**：

方案一：RabbitMQ 原生优先级
```java
// 声明优先级队列
Map<String, Object> args = Map.of("x-max-priority", 10);
channel.queueDeclare("notification.pending", true, false, false, args);

// 发送时指定优先级
AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
    .priority(msg.getPriority())  // 1-10
    .build();
channel.basicPublish("", "notification.pending", props, body);
```

方案二：多队列分级
```
notification.priority.high   ──▶ Consumer Pool A (多)
notification.priority.medium ──▶ Consumer Pool B (中)
notification.priority.low    ──▶ Consumer Pool C (少)
```

**我的推荐**：多队列分级

**理由**：
1. RabbitMQ 优先级队列在高负载下性能下降明显
2. 多队列可独立扩缩容，资源分配更灵活
3. 故障隔离更好——高优先级队列故障不影响低优先级

**限流实现**：
```java
@Component
public class RateLimitedDeliverer {
    // 按 host 维护限流器
    private final Map<String, RateLimiter> limiters = new ConcurrentHashMap<>();
    
    public DeliveryResult deliver(NotificationTask task) {
        String host = extractHost(task.getTargetUrl());
        RateLimiter limiter = limiters.computeIfAbsent(host, 
            h -> RateLimiter.create(getConfiguredQps(h)));  // 从配置读取
        
        if (!limiter.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            return DeliveryResult.rateLimited();  // 重新入队
        }
        return httpDeliverer.deliver(task);
    }
}
```

---

### 8.5 V4 → V5：近实时与高可用

**触发信号**：
- 业务要求端到端延迟 <50ms
- 需要 99.99% 可用性 SLA
- 多地域部署需求

**架构演进**：

```
                        ┌─────────────────┐
                        │   Global LB     │
                        │  (GeoDNS)       │
                        └────────┬────────┘
               ┌─────────────────┼─────────────────┐
               ▼                                   ▼
      ┌─────────────────┐                 ┌─────────────────┐
      │   Region A      │                 │   Region B      │
      │  ┌───────────┐  │                 │  ┌───────────┐  │
      │  │  API GW   │  │                 │  │  API GW   │  │
      │  └─────┬─────┘  │                 │  └─────┬─────┘  │
      │        ▼        │                 │        ▼        │
      │  ┌───────────┐  │                 │  ┌───────────┐  │
      │  │   Kafka   │◀─┼────同步复制────▶│  │   Kafka   │  │
      │  └─────┬─────┘  │                 │  └─────┬─────┘  │
      │        ▼        │                 │        ▼        │
      │  ┌───────────┐  │                 │  ┌───────────┐  │
      │  │ Consumers │  │                 │  │ Consumers │  │
      │  └───────────┘  │                 │  └───────────┘  │
      └─────────────────┘                 └─────────────────┘
```

**关键技术决策**：

| 问题 | 方案 | 理由 |
|------|------|------|
| 跨机房消息同步 | Kafka MirrorMaker 2 / Confluent Replicator | Kafka 原生支持，RabbitMQ 跨机房复杂 |
| 即时投递 | 同步投递 + 异步降级 | 先尝试同步，失败入队重试 |
| 状态存储 | TiDB / CockroachDB | 分布式 SQL，跨机房强一致 |
| 服务发现 | Consul / Nacos 多机房同步 | 支持健康检查和就近路由 |

**同步投递 + 异步降级模式**：
```java
public NotificationResponse submit(CreateNotificationRequest req) {
    NotificationTask task = createTask(req);
    
    // 尝试同步投递（超时 100ms）
    try {
        DeliveryResult result = httpDeliverer.deliverSync(task, Duration.ofMillis(100));
        if (result.success()) {
            task.setStatus(TaskStatus.SUCCESS);
            repository.save(task);
            return NotificationResponse.from(task);
        }
    } catch (TimeoutException e) {
        // 超时，降级到异步
    }
    
    // 降级：入队异步处理
    task.setStatus(TaskStatus.PENDING);
    repository.save(task);
    messageQueue.send(task);
    return NotificationResponse.from(task);
}
```

**V5 的复杂度代价**：
- 运维成本：多机房 Kafka、分布式数据库、全局负载均衡
- 一致性挑战：跨机房数据同步延迟
- 成本：基础设施费用 3-5x

**何时需要 V5？**
- 真正的全球业务（用户分布多地域）
- 金融级 SLA 要求（99.99%+）
- 监管要求（数据不出境）

**大多数业务在 V3-V4 就够了**——V5 是"有钱有需求"的选择。

---

### 8.6 演进决策树

```
                    当前是否满足需求？
                          │
            ┌─────────────┴─────────────┐
            ▼                           ▼
           是                          否
            │                           │
        保持现状              瓶颈在哪里？
                                        │
                    ┌───────────┬───────┴───────┬───────────┐
                    ▼           ▼               ▼           ▼
                  吞吐量      延迟           可用性      隔离性
                    │           │               │           │
                    ▼           ▼               ▼           ▼
               V2/V3:       V3/V5:          V3/V5:       V4:
               加实例       消息队列        多机房      多队列
               消息队列     同步投递        主从切换    限流
```

### 8.7 技术债与重构时机

| 阶段 | 可接受的技术债 | 必须还的债 |
|------|----------------|------------|
| V1 | 手写熔断器、H2 数据库、单实例 | 无——MVP 阶段债务是资产 |
| V2 | 各实例独立熔断状态 | H2 → MySQL/PG |
| V3 | — | 手写熔断器 → Resilience4j |
| V4 | — | 监控告警体系必须完善 |
| V5 | — | 全链路追踪（Jaeger/Zipkin）|

**重构原则**：
1. **业务驱动**：没有业务需求不重构
2. **渐进式**：每次只改一层，V1→V2→V3，不要跳级
3. **可回滚**：保留旧路径，新路径验证后再切换
4. **数据说话**：用监控数据证明瓶颈，而非猜测

## 9. 项目结构

```
notification-service/
├── pom.xml
├── src/main/java/com/example/notification/
│   ├── NotificationApplication.java
│   ├── controller/
│   │   └── NotificationController.java
│   ├── model/
│   │   ├── NotificationTask.java           // JPA 实体
│   │   ├── TaskStatus.java                 // 状态枚举
│   │   ├── CreateNotificationRequest.java  // 请求 DTO
│   │   └── NotificationResponse.java       // 响应 DTO
│   ├── repository/
│   │   └── NotificationTaskRepository.java // Spring Data JPA
│   ├── service/
│   │   ├── NotificationService.java        // 业务逻辑
│   │   └── TaskDispatcher.java             // 定时轮询
│   ├── delivery/
│   │   ├── HttpDeliverer.java              // HTTP 投递执行
│   │   ├── DeliveryResult.java             // 投递结果
│   │   ├── RetryPolicy.java                // 重试策略
│   │   └── CircuitBreaker.java             // 熔断器
│   └── config/
│       └── (配置类)
├── src/main/resources/
│   └── application.yml
├── src/test/java/...
├── docs/
│   ├── DESIGN.md                           // 本文档
│   └── AI-USAGE.md                         // AI 使用说明
└── README.md
```
