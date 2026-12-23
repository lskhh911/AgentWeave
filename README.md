<div align="center">

# AgentWeave

**面向异构大语言模型的动态多智能体调度与评测底座**  
*Distributed Runtime & Evaluation Harness for Multi-Agent Orchestration*

<p>
  <img src="https://img.shields.io/badge/Java-21_LTS-1e293b?style=flat-square&logo=openjdk&logoColor=white" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring_Boot-Web_%7C_JDBC_%7C_AMQP-0f766e?style=flat-square&logo=springboot&logoColor=white" alt="Spring Boot" />
  <img src="https://img.shields.io/badge/MySQL-8.0_InnoDB-1d4ed8?style=flat-square&logo=mysql&logoColor=white" alt="MySQL 8.0" />
  <img src="https://img.shields.io/badge/Redis-7.2_%2B_Lua-b91c1c?style=flat-square&logo=redis&logoColor=white" alt="Redis 7.2" />
  <img src="https://img.shields.io/badge/RabbitMQ-3.13-c2410c?style=flat-square&logo=rabbitmq&logoColor=white" alt="RabbitMQ 3.13" />
  <img src="https://img.shields.io/badge/Engine-Python_FastAPI-374151?style=flat-square&logo=fastapi&logoColor=white" alt="FastAPI" />
  <img src="https://img.shields.io/badge/License-MIT-475569?style=flat-square" alt="License" />
</p>

<p>
  <strong>简体中文</strong> · <a href="./README.en.md">English</a>
</p>

<p>
  <a href="#项目背景">项目背景</a> •
  <a href="#总体架构">总体架构</a> •
  <a href="#核心机制与设计取舍">核心机制</a> •
  <a href="#数据模型与状态机">状态机</a> •
  <a href="#快速启动">快速启动</a> •
  <a href="#开发进度">开发进度</a>
</p>

</div>

---

## 项目背景

在命令行下运行多智能体基准评测（如基于 `AOrchestra` 跑 GAIA 数据集）时，单机脚本很容易撞上工程瓶颈：一道复杂推理题往往跨越数轮主子代理委派与工具调用，耗时数十秒至数分钟；一旦遭遇上游 API 速率限制、5 小时配额耗尽、网络闪断或坏 JSON 输出，批次状态难以精确挂起与续跑。此外，实验脚本无法直接承载多用户隔离、支持断线回放的在线多轮对话。

**AgentWeave** 将多智能体系统拆解为职责清晰的双层架构：

- **Java 控制面（Outer Control & Eval Harness）**：统一收敛在线对话（Chat）与离线跑批（Benchmark）两类流量，处理请求幂等、事务发件箱（Outbox）、RabbitMQ 异步削峰、基于 MySQL 租约与版本号的多实例抢占接管、Redis 会话快照缓存与 Lua 跨实例限流，以及基于游标的 SSE 实时步骤推送。
- **Python 执行面（Inner Execution Harness）**：无状态封装单次任务的 `MainAgent -> ReActAgent` 编排循环、工具沙箱路由与连续格式错误熔断（Format Breaker），通过 `application/x-ndjson` 流式输出结构化事件，不持有任何数据集标准答案或用户会话主数据。

---

## 总体架构

系统采用**“双业务入口、同一套任务调度、同一套智能体编排”**的设计。一次对话提问产生 `1` 条任务，一次评测批次拆分为 `N` 条任务；评测集标准答案独立封存于 `aw_score` 表，在物理层面对执行引擎完全不可见。

```mermaid
flowchart TB
    subgraph Entry["接入层 · API Profile"]
        ChatAPI["Chat API (多轮会话 / 附件)"]
        BenchAPI["Benchmark API (题集导入 / 批次控制)"]
        SSE["EventStream API (SSE 游标补发)"]
    end

    subgraph Storage["持久化与中间件"]
        MySQL[("MySQL 8.0 (唯一真相源)")]
        Redis[("Redis 7.2 (版本化缓存 / Lua 限流)")]
        MQ[["RabbitMQ (aw.chat.q / aw.benchmark.q)"]]
    end

    subgraph WorkerPlane["调度执行层 · Worker Profile"]
        OutboxPub["OutboxPublisher (SKIP LOCKED 锁定读)"]
        Consumer["TaskConsumer (抢占 / 续租 / 槽位约束)"]
        Reaper["LeaseReaper & RecoveryScanner"]
        Scorer["ScoreService (严格匹配 / 语义复核)"]
    end

    subgraph PyEngine["智能体运行时 · Python Service"]
        Orch["Orchestrator.run (NDJSON 事件流)"]
        Agents["MainAgent -> ReActAgent + Tools"]
    end

    ChatAPI --> MySQL
    BenchAPI --> MySQL
    ChatAPI -.-> Redis
    MySQL --> OutboxPub --> MQ --> Consumer
    Consumer <--> MySQL
    Consumer -.-> Redis
    Reaper <--> MySQL
    Consumer == "HTTP Stream (NDJSON)" ==> Orch --> Agents
    MySQL --> SSE
    MySQL --> Scorer

    classDef api fill:#f8fafc,stroke:#334155,stroke-width:1.5px,color:#0f172a;
    classDef store fill:#eff6ff,stroke:#1d4ed8,stroke-width:1.5px,color:#1e3a8a;
    classDef worker fill:#f0fdfa,stroke:#0f766e,stroke-width:1.5px,color:#134e4a;
    classDef engine fill:#fffbeb,stroke:#b45309,stroke-width:1.5px,color:#78350f;

    class ChatAPI,BenchAPI,SSE api;
    class MySQL,Redis,MQ store;
    class OutboxPub,Consumer,Reaper,Scorer worker;
    class Orch,Agents engine;
```

### 双模式行为对照

| 维度 | Chat（在线多轮对话） | Benchmark（离线基准评测） |
|---|---|---|
| **输入上下文** | 本轮提问 + 冻结的会话历史快照 + 授权附件 | 独立题干 + 附件 + 冻结的模型池与策略版本快照 |
| **并发与顺序约束** | 单会话内通过 `active_task_id` 保证串行，跨会话并行 | 按批次 `aw_slot` 与全局共享槽位控制多实例总并发上限 |
| **队列隔离** | 独立队列 `aw.chat.q`，保留专属保底槽位防饿死 | 独立队列 `aw.benchmark.q`，大批量导入不阻塞在线对话 |
| **输出与收尾** | 自然语言说明与依据引用；写 `aw_message` 并推进 `revision` | 短答案格式约束；触发 `aw_score` 严格匹配与可选语义补分 |
| **信息不足处理** | 输出澄清问题结束当前轮，等待用户下一轮补充 | 预算内换路尝试，末轮无可靠证据则标记弃答（`ABSTAINED`） |

---

## 核心机制与设计取舍

### 1. 毫秒级短事务状态机
多智能体推理是典型的长耗时外部 I/O（10s～180s）。如果在 `@Transactional` 内直接调用 Python 引擎，HikariCP 连接池会在高并发下迅速耗尽。AgentWeave 将单次任务执行拆解为互不阻塞的短事务（`create` -> `claim` -> `appendEvent` / `renew` -> `finish`），外部 HTTP 流式调用期间**零数据库连接占用**，仅依靠持久化状态与租约到期时间（`lease_until`）维持逻辑互斥。所有跨表写事务严格遵守**“父表（`aw_session` / `aw_run`）-> 任务表（`aw_task`）-> 槽位与子表”**的固定加锁顺序，从根源上避免死锁。

### 2. 事务发件箱（Outbox）与双版本号防脑裂
- **解决双写不一致**：建单事务仅在同一 MySQL 本地事务内写入 `aw_task` 与 `aw_outbox`。后台 `OutboxPublisher` 使用 `SELECT ... FOR UPDATE SKIP LOCKED` 并发捞取待发记录，结合 RabbitMQ `Publisher Confirm` 与 `Mandatory Return` 确保消息至少投递一次。
- **为什么需要两个版本号**：
  - `dispatch_no`（派发版本）：每次任务因故障退避重新入队时递增，用于丢弃 RabbitMQ 中滞留的历史重复消息。
  - `lease_version`（执行租约版本 / Fencing Token）：每次 Worker 成功 `claim` 时递增。若 Worker A 因 Full GC 或网络分区失联，租约过期后被 Worker B 接管（`lease_version` 升至 `2`）；即便 Worker A 随后恢复并尝试回写事件或结果，也会因 `WHERE lease_version = 1` 条件失配（`ROW_COUNT() = 0`）被数据库原子拦截。

### 3. 故障分级与配额冷却恢复
系统严格区分**“模型能力导致的答错”**与**“基础设施故障导致的中断”**：

| 故障类型 | 拦截位置 | 平台处置策略 |
|---|---|---|
| 子代理连续两次空响应或坏 JSON | Python Runner | 触发 `FORMAT_BREAKER` 熔断，交还主代理并优先路由至候选池其他模型 |
| 同一工具重复调用产出相同结果 | Python ReActAgent | 第 2 次注入换路提示，第 3 次强制终止当前委派交还主代理 |
| Worker 进程崩溃或单节点断流 | Java `LeaseReaper` | 租约到期后关闭旧 `aw_attempt` 为 `EXPIRED`，释放并发槽位，转入 `RETRY_WAIT` |
| 上游账号 5 小时配额耗尽 / 共享网络中断 | Java `ProviderGuard` | 记录 `resume_at`（UTC），停止向受影响作用域派发新单，到期单实例持探测租约恢复 |
| 正常提交但答案与标准答案不符 | Java `ScoreService` | 记 `0` 分并封存轨迹，**绝不纳入故障重跑名单**，保证评测客观性 |

### 4. 确定性离线回放（Replay Engine）
通过 `EngineClient` 接口隔离了 `ReplayEngineClient`（读取 `fixtures/*.ndjson`）与 `HttpEngineClient`（JDK 21 `HttpClient` 流式逐行解析）。无需真实 LLM API 额度，即可在本地和 CI 中确定性复现序号篡改冲突、无终态静默断流、Worker 强杀接管以及 SSE `Last-Event-ID` 断点补发。

---

## 数据模型与状态机

Flyway 管理的核心库包含 10 张基础表（`V1`）及槽位、配额守卫扩展表（`V2`～`V4`）：
- **幂等与归属**：`aw_request`（SHA-256 请求体摘要校验）、`aw_session`、`aw_message`、`aw_run`
- **调度与发件**：`aw_task`、`aw_outbox`、`aw_attempt`、`aw_slot`、`aw_guard`
- **轨迹与结果**：`aw_event`（单次尝试内按 `engine_seq` 去重，跨重试分配全局连续 `event_no`）、`aw_result`（以 `task_id` 为主键保证唯一生效结果）、`aw_score`

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PENDING: create (写入 aw_task 与 aw_outbox)
    PENDING --> RUNNING: claim (占用槽位 / lease_version + 1)
    RUNNING --> COMPLETED: finish (校验有效租约 / 写入 aw_result)
    RUNNING --> ABSTAINED: finish (证据不足弃答)
    RUNNING --> RETRY_WAIT: 租约过期 / 网络或配额阻塞
    RETRY_WAIT --> PENDING: 阻塞解除且预算充足 (dispatch_no + 1)
    RETRY_WAIT --> FAILED: 超过最大重试预算或协议致命错误
    PENDING --> CANCELLED: 用户主动取消
    RUNNING --> CANCELLED: 用户取消 (使在途租约失效)
```

---

## 目录结构

```text
AgentWeave/
├── server/                     # Spring Boot 后端（通过 api / worker Profile 分离运行角色）
│   └── src/main/
│       ├── java/io/agentweave/
│       │   ├── common/         # 通用幂等执行器 (IdempotencyService) 与全局异常映射
│       │   ├── chat/           # 会话管理、上下文冻结与消息接口
│       │   ├── benchmark/      # 数据集导入、标准答案剥离、批次控制与评分服务
│       │   ├── task/           # 任务状态机仓储与结果落库事务
│       │   ├── dispatch/       # Outbox 发布器、RabbitMQ 消费者、过期租约回收
│       │   ├── engine/         # EngineClient 契约、离线回放客户端与 HTTP NDJSON 客户端
│       │   ├── event/          # 事件流存储与 SSE (SseEmitter) 断点补发控制器
│       │   └── guard/          # Redis Lua 速率限制、共享并发槽位与配额恢复扫描
│       └── resources/
│           ├── db/migration/   # Flyway SQL 版本迁移脚本
│           └── static/         # 轻量对话页与评测批次监控页
├── contracts/                  # 跨语言执行请求与 NDJSON 事件 Schema 样例
├── fixtures/                   # 离线确定性回放轨迹与合成评测题集
├── infra/compose.yaml          # 本地基础设施编排 (MySQL 8.0 / Redis 7.2 / RabbitMQ 3.13)
├── bench/                      # 并发压测与故障注入脚本
└── docs/                       # 架构演进记录与 GAIA 历史基线对账报告
```

---

## 快速启动

系统默认以 `replay` 离线回放模式启动，**无需任何外部大模型密钥**即可验证完整异步调度链路。

### 1. 环境依赖
- **JDK 21**（LTS）
- **Docker** 与 **Docker Compose**

### 2. 启动中间件

在仓库根目录创建 `.env`：

```dotenv
AW_DB_PASSWORD=aw_dev_db_pass
AW_ROOT_PASSWORD=aw_dev_root_pass
AW_MQ_PASSWORD=aw_dev_mq_pass
```

拉起本地 MySQL（`127.0.0.1:13306`）、Redis（`127.0.0.1:16379`）与 RabbitMQ（AMQP `15673` / 管理后台 `15674`）：

```powershell
docker compose --env-file .env -f infra/compose.yaml up -d
```

### 3. 运行测试与服务进程

```powershell
cd server
.\mvnw.cmd test

# 终端 1：启动 API 服务 (端口 8080)
$env:AW_DB_PASSWORD="aw_dev_db_pass"
$env:AW_MQ_PASSWORD="aw_dev_mq_pass"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=api"

# 终端 2：启动 Worker 服务 (端口 8081，可改端口启动多个实例验证抢占接管)
$env:AW_DB_PASSWORD="aw_dev_db_pass"
$env:AW_MQ_PASSWORD="aw_dev_mq_pass"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=worker" "-Dspring-boot.run.arguments=--server.port=8081"
```

健康检查与会话建单快速验证：

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health

Invoke-RestMethod -Uri 'http://127.0.0.1:8080/api/v1/sessions' -Method Post `
  -ContentType 'application/json; charset=utf-8' `
  -Headers @{'Idempotency-Key'='demo-session-001'} `
  -Body '{"title":"费用核对"}'
```

---

## 开发进度

- [x] **M0 · 协议契约与离线引擎**：定义跨语言执行模型，实现 `ReplayEngineClient` 及流截断、序号冲突单元测试
- [ ] **M1 · 核心存储与双入口建单**：Flyway `V1` 十张表迁移、`IdempotencyService` 幂等控制、Chat 与 Benchmark 提交落库
- [ ] **M2 · 可靠异步派发与闭环评分**：`OutboxPublisher`、RabbitMQ 手动确认消费、`ResultWriter` 终态事务与严格匹配评分
- [ ] **M3 · 实时事件流与会话记忆**：SSE `Last-Event-ID` 断点续传、Redis 版本化上下文缓存与前端联调页
- [ ] **M4 · 多实例并发与防脑裂**：`V2` 共享槽位、`LeaseReaper` 过期接管、迟到回写拦截与 Redis Lua 跨实例限流
- [ ] **M5 · 外部故障保护与自愈**：`V3` `ProviderGuard` 配额冷却持久化、Clock 注入推进测试与到期自动探测恢复
- [ ] **M6 · Python 编排引擎联调**：抽取 `AOrchestra` 共享循环，封装 FastAPI NDJSON 接口并对通 `HttpEngineClient`
- [ ] **M7 · 回归对账与故障压测**：导入 4×165 条 GAIA 历史实验基线对账，输出并发吞吐与故障注入验收报告

---

## License

Released under the [MIT License](./LICENSE).