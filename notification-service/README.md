# Notification Service

企业内部 HTTP 通知投递服务，接收业务系统的通知请求，可靠地投递到外部目标地址。

## 快速开始

### 环境要求

- Java 17+
- Maven 3.6+

### 运行服务

```bash
cd notification-service
mvn spring-boot:run
```

服务将在 `http://localhost:18888` 启动。

### 运行测试

```bash
mvn test
```

## API 使用

### 提交通知

```bash
curl -X POST http://localhost:18888/api/v1/notifications \
  -H "Content-Type: application/json" \
  -d '{
    "targetUrl": "https://example.com/callback",
    "httpMethod": "POST",
    "headers": {
      "Authorization": "Bearer token123"
    },
    "body": "{\"userId\":\"123\",\"event\":\"registration\"}",
    "sourceSystem": "user-service",
    "maxRetries": 5
  }'
```

响应：
```json
{
  "taskId": 1,
  "status": "PENDING"
}
```

### 查询状态

```bash
curl http://localhost:18888/api/v1/notifications/1
```

响应：
```json
{
  "taskId": 1,
  "status": "SUCCESS",
  "retryCount": 0,
  "createdAt": "2026-05-21T00:00:00Z",
  "lastError": null
}
```

## 核心特性

- **可靠投递**：先持久化再异步投递，At-Least-Once 语义
- **指数退避重试**：失败后按 5s, 10s, 20s, 40s... 递增重试
- **熔断保护**：按目标主机熔断，防止雪崩
- **状态可查**：任意时刻查询任务投递状态

## 文档

- [设计文档](docs/DESIGN.md) - 架构设计、技术决策、取舍说明
- [AI 使用说明](docs/AI-USAGE.md) - AI 辅助开发情况说明

## 配置

主要配置项（`application.yml`）：

```yaml
notification:
  retry:
    base-delay-seconds: 5      # 基础重试延迟
    max-delay-seconds: 600     # 最大重试延迟
  circuit-breaker:
    failure-threshold: 10      # 熔断失败阈值
    cooldown-seconds: 60       # 熔断冷却时间
  dispatcher:
    poll-interval-ms: 1000     # 轮询间隔
    batch-size: 100            # 单批处理任务数
```

## 技术栈

- Spring Boot 3.2.5
- Java 17
- H2 Database（嵌入式）
- Spring Data JPA
- JUnit 5 + Mockito
