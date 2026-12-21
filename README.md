# AgentWeave

![Java](https://img.shields.io/badge/Java-21-2c3e50?style=flat-square)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-Web_%7C_JDBC_%7C_AMQP-2c3e50?style=flat-square)
![MySQL](https://img.shields.io/badge/MySQL-8.0-2c3e50?style=flat-square)
![Redis](https://img.shields.io/badge/Redis-7.2-2c3e50?style=flat-square)
![RabbitMQ](https://img.shields.io/badge/RabbitMQ-3.13-2c3e50?style=flat-square)
![Python](https://img.shields.io/badge/Engine-FastAPI_%7C_AsyncIO-2c3e50?style=flat-square)

AgentWeave 是一个面向异构大语言模型的多智能体任务调度与评测底座（Runtime & Evaluation Harness）。

项目起初源于在命令行下跑 GAIA 多智能体评测（`AOrchestra`）时遇到的几个实际工程问题：单题多轮工具调用耗时较长，遇到上游限流、配额耗尽或网络抖动时缺乏持久化的中断恢复机制；同时，离线跑批脚本无法直接复用于带上下文隔离和实时步骤推送的在线多轮对话。

为此，AgentWeave 将系统拆分为两层：
- **Java 控制面（`server`）**：负责双入口（在线对话 Chat / 离线评测 Benchmark）统一建单、请求幂等、事务发件箱（Outbox）、RabbitMQ 异步派发、基于 MySQL 租约的多 Worker 并发抢占与故障接管、Redis 会话缓存与跨实例限流，以及 SSE 轨迹断点回放。
- **Python 执行面（`aorchestra-engine`）**：专注于单次任务内的主子智能体编排（`MainAgent` + `ReActAgent`）、工具环境隔离、坏 JSON 熔断换路（Format Breaker），并通过 NDJSON 流式上报中间步骤。

---

## 架构概览

系统遵循**“两个业务入口、一套任务调度、一套智能体编排”**的原则。一次用户追问生成 1 条任务，一次数据集跑批生成 N 条任务；标准答案仅存放在独立的 `aw_score` 表中，对执行引擎物理隔离。

```mermaid
flowchart LR
    Chat["Chat API<br/>多轮会话与附件"] --> TaskSvc["TaskService<br/>幂等与短事务落库"]
    Bench["Benchmark API<br/>题集导入与答案隔离"] --> TaskSvc

    TaskSvc --> MySQL[("MySQL 8.0<br/>aw_task / aw_outbox")]
    MySQL --> Publisher["OutboxPublisher<br/>FOR UPDATE SKIP LOCKED"]
    Publisher --> MQ[["RabbitMQ<br/>chat.q / benchmark.q"]]

    MQ --> Worker["Java Worker<br/>领取 / 续租 / 槽位控制"]
    Redis[("Redis 7<br/>上下文缓存 / Lua 限流")] -.-> Worker
    Redis -.-> Chat

    Worker -- "HTTP + NDJSON 流" --> Engine["Python Orchestrator<br/>MainAgent -> ReActAgent"]
    Engine -- "步骤事件与终态" --> Worker

    Worker --> Finish["ResultWriter<br/>校验 lease_version 提交"]
    Finish --> SSE["SSE 推送<br/>Last-Event-ID 补发"]
    Finish --> Scorer["ScoreService<br/>严格匹配与语义复核"]
```

---

## 核心工程设计

### 1. 短事务状态机（不跨外部调用持有数据库连接）
一次多智能体任务通常包含多轮模型推理与工具调用，耗时从数秒到数分钟不等。Java Worker 严禁在 `@Transactional` 中直接发起 HTTP 调用，而是将生命周期拆分为毫秒级短事务：
- **`claim`**：校验批次/会话状态与槽位，条件更新 `state = 'RUNNING'` 并递增 `lease_version`，写入 `aw_attempt` 后立即释放连接。
- **`appendEvent` / `renew`**：流式消费 Python 返回的每一行 NDJSON 事件，核对租约有效后独立落库；后台线程定期续租 `lease_until`。
- **`finish`**：携带 `lease_version` 条件提交最终结果、助手回复或待评分状态，并在同一事务内释放会话锁与并发槽位。

### 2. 事务发件箱与双版本号防脑裂
- **`aw_outbox`**：业务数据与待发消息在同一本地事务内落库，由定时发布器通过 `SELECT ... FOR UPDATE SKIP LOCKED` 并发安全地投递至 RabbitMQ，配合 Publisher Confirm 消除“写库成功但消息丢失”的不一致窗口。
- **`dispatch_no` vs `lease_version`**：`dispatch_no` 标记任务第几次入队派发，拦截队列中积压的过期投递；`lease_version` 作为执行期的 Fencing Token，当某个 Worker 因进程假死或断网导致租约过期、任务被其他节点接管后，旧节点迟到的事件写入与结果提交会因版本号不匹配被数据库直接拒绝（受影响行数为 0）。

### 3. 确定性离线回放（Replay Mode）
`EngineClient` 抽象了 `ReplayEngineClient` 与 `HttpEngineClient` 两种实现。在未配置外部大模型密钥或进行并发故障注入测试时，系统默认读取 `fixtures/` 下的 NDJSON 轨迹进行确定性回放，可直接验证序号冲突拦截、无终态断流检测、Worker 崩溃接管及 SSE 断线重连逻辑。

### 4. 在线对话与离线评测的边界隔离
- **Chat 模式**：按 `aw:ctx:{ownerId}:{sessionId}:{revision}` 缓存会话快照（未命中时回源 MySQL），单会话内通过 `active_task_id` 约束在途任务顺序。
- **Benchmark 模式**：冻结模型池配置与策略快照，区分“已提交答错（计 0 分）”与“基础设施/配额中断（进入 `RETRY_WAIT` 待探测恢复，不误判为答错）”。

---

## 目录结构

```text
AgentWeave/
├── server/                 # Java 21 + Spring Boot 服务（通过 api / worker Profile 分离角色）
│   └── src/main/
│       ├── java/io/agentweave/
│       │   ├── chat/       # 会话管理与消息提交接口
│       │   ├── benchmark/  # 数据集导入、批次控制与评分模块
│       │   ├── task/       # 核心任务仓储与短事务状态流转
│       │   ├── dispatch/   # Outbox 发布器、MQ 消费者、租约回收扫描
│       │   ├── engine/     # EngineClient 接口、本地回放与 HTTP NDJSON 客户端
│       │   ├── event/      # 事件持久化与 SSE 游标推送
│       │   └── guard/      # Redis Lua 限流、共享槽位与配额冷却恢复
│       └── resources/
│           └── db/migration/   # Flyway 数据库版本迁移脚本 (V1 ~ V4)
├── contracts/              # Java 与 Python 跨服务通信 JSON Schema 及请求样例
├── fixtures/               # 离线确定性回放轨迹（NDJSON）与合成测试题集
├── infra/compose.yaml      # 本地开发依赖（MySQL 8.0 / Redis 7.2 / RabbitMQ 3.13）
├── bench/                  # 并发负载与故障注入验证脚本
└── docs/                   # 架构说明与实验对账记录
```

---

## 本地快速启动

本地运行默认启用 `replay` 模式，**无需配置任何大模型 API Key** 即可完整跑通依赖环境与核心链路。

### 环境要求
- JDK 21
- Docker & Docker Compose

### 1. 启动基础中间件

在仓库根目录下创建 `.env` 文件：

```dotenv
AW_DB_PASSWORD=your_db_password
AW_ROOT_PASSWORD=your_root_password
AW_MQ_PASSWORD=your_mq_password
```

启动 MySQL（`13306`）、Redis（`16379`）和 RabbitMQ（`15673` / 管理台 `15674`）：

```powershell
docker compose --env-file .env -f infra/compose.yaml up -d
```

### 2. 运行单元测试

```powershell
cd server
.\mvnw.cmd test
```

### 3. 分别启动 API 与 Worker 进程

启动时 Flyway 会自动执行 `db/migration` 下的建表脚本。

```powershell
# 终端 1：启动 API 节点（端口 8080）
$env:AW_DB_PASSWORD="your_db_password"
$env:AW_MQ_PASSWORD="your_mq_password"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=api"

# 终端 2：启动 Worker 节点（端口 8081）
$env:AW_DB_PASSWORD="your_db_password"
$env:AW_MQ_PASSWORD="your_mq_password"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=worker" "-Dspring-boot.run.arguments=--server.port=8081"
```

验证服务状态：

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health
```

---

## 开发路线与进度

- [x] **M0**：跨服务执行契约定义、`ReplayEngineClient` 及协议异常（断流/序号冲突）单元测试
- [ ] **M1**：Flyway V1 十张核心表迁移、请求幂等键校验、Chat 与 Benchmark 双入口建单
- [ ] **M2**：`OutboxPublisher`、RabbitMQ 手动确认消费、`ResultWriter` 终态落库与严格匹配评分
- [ ] **M3**：基于 `event_no` 游标的 SSE 实时推送、断线补发与 Redis 版本化会话上下文缓存
- [ ] **M4**：多 Worker 共享并发槽位、`LeaseReaper` 过期租约接管与 Redis Lua 跨实例速率限制
- [ ] **M5**：上游网络故障与 5 小时配额冷却保护（`ProviderGuard`）及到期自动探测恢复
- [ ] **M6**：Python `AOrchestra` 编排循环抽取、FastAPI NDJSON 接口与 `HttpEngineClient` 联调
- [ ] **M7**：历史评测轨迹回归对账、并发故障注入压测报告与前端演示页面

---

## License

MIT