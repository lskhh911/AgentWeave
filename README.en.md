<div align="center">

# AgentWeave

**Distributed Runtime & Evaluation Harness for Heterogeneous Multi-Agent Orchestration**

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
  <a href="./README.md">简体中文</a> · <strong>English</strong>
</p>

<p>
  <a href="#motivation">Motivation</a> •
  <a href="#architecture">Architecture</a> •
  <a href="#key-engineering-decisions">Engineering Decisions</a> •
  <a href="#data-model--state-machine">State Machine</a> •
  <a href="#getting-started">Getting Started</a> •
  <a href="#roadmap">Roadmap</a>
</p>

</div>

---

## Motivation

Running multi-agent benchmarks (such as evaluating `AOrchestra` on the GAIA dataset) from standalone CLI scripts quickly exposes reliability gaps. A single task often spans multiple rounds of planner-subagent delegation and tool execution over 10 to 180 seconds. Transient network failures, upstream rate limits, 5-hour provider quota lockouts, or malformed JSON outputs can stall entire batches without clean suspension or resumption semantics. Meanwhile, offline evaluation scripts cannot directly power multi-tenant interactive chat sessions with cursor-based step replay.

**AgentWeave** separates concerns into a two-tier harness:

- **Java Control & Evaluation Plane (`server`)**: Unifies interactive multi-turn **Chat** and batch **Benchmark** workloads behind a single scheduling core. Handles request idempotency, transactional outbox publishing, RabbitMQ queue isolation, lease-based multi-worker task claiming with fencing tokens, Redis context caching, Lua-based cross-instance rate limiting, and SSE trajectory streaming.
- **Python Execution Plane (`aorchestra-engine`)**: Runs the stateless single-task `MainAgent -> ReActAgent` loop, model routing, tool sandboxing, and consecutive format-failure circuit breaking (`FORMAT_BREAKER`), streaming structured events back to Java over `application/x-ndjson` without ever touching ground-truth benchmark answers.

---

## Architecture

AgentWeave enforces **two entry points, one task scheduler, and one agent orchestration loop**. A chat turn creates `1` task; a benchmark run creates `N` tasks. Ground-truth reference answers are stripped at ingestion time and stored exclusively in `aw_score`, remaining physically inaccessible to the execution engine.

```mermaid
flowchart TB
    subgraph Entry["Ingress · API Profile"]
        ChatAPI["Chat API (Sessions & Attachments)"]
        BenchAPI["Benchmark API (Dataset Ingestion & Runs)"]
        SSE["EventStream API (SSE Cursor Backfill)"]
    end

    subgraph Storage["Persistence & Brokers"]
        MySQL[("MySQL 8.0 (Source of Truth)")]
        Redis[("Redis 7.2 (Versioned Cache / Lua Limiter)")]
        MQ[["RabbitMQ (aw.chat.q / aw.benchmark.q)"]]
    end

    subgraph WorkerPlane["Scheduling & Scoring · Worker Profile"]
        OutboxPub["OutboxPublisher (SKIP LOCKED)"]
        Consumer["TaskConsumer (Claim / Renew / Slot Guard)"]
        Reaper["LeaseReaper & RecoveryScanner"]
        Scorer["ScoreService (Strict & Semantic Audit)"]
    end

    subgraph PyEngine["Agent Runtime · Python Service"]
        Orch["Orchestrator.run (NDJSON Stream)"]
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

### Dual-Entry Workload Comparison

| Dimension | Chat Mode (Interactive) | Benchmark Mode (Evaluation) |
|---|---|---|
| **Input Context** | Current prompt + frozen conversation snapshot + authorized files | Isolated question + attachments + frozen model-pool & policy snapshot |
| **Ordering & Concurrency** | Serialized per session via `active_task_id`; parallel across sessions | Bounded across multiple workers via MySQL shared slots (`aw_slot`) |
| **Queue Isolation** | Dedicated `aw.chat.q` with reserved capacity against batch starvation | Dedicated `aw.benchmark.q` for bulk evaluation runs |
| **Output & Completion** | Natural prose with evidence citations; appends `aw_message` & bumps `revision` | Concise GAIA-compliant answer; triggers `aw_score` evaluation |
| **Missing Evidence** | Concludes turn with a clarification prompt for the next user turn | Reroutes within round budget; abstains (`ABSTAINED`) on final round |

---

## Key Engineering Decisions

### 1. Short-Lived Transaction State Machine
Holding an `@Transactional` database connection across a 60-second LLM HTTP call quickly exhausts connection pools (e.g., HikariCP). AgentWeave decomposes task execution into millisecond-scale database transactions (`create` -> `claim` -> `appendEvent` / `renew` -> `finish`), holding **zero database connections** while waiting on the Python engine. Cross-table mutations follow a strict top-down lock acquisition order (`aw_session` / `aw_run` -> `aw_task` -> `aw_slot`) to eliminate deadlocks.

### 2. Transactional Outbox & Dual-Version Fencing
- **Atomic Task Creation & Messaging**: The `create` transaction writes both `aw_task` and `aw_outbox` atomically in MySQL. `OutboxPublisher` polls pending entries using `SELECT ... FOR UPDATE SKIP LOCKED` and marks records `SENT` only after receiving RabbitMQ Publisher Confirms.
- **`dispatch_no` vs. `lease_version`**:
  - `dispatch_no` increments whenever a task is re-queued after a transient failure, allowing workers to discard stale duplicate deliveries still sitting in RabbitMQ.
  - `lease_version` acts as an execution **fencing token**, incrementing on every successful `claim`. If Worker A stalls (e.g., GC pause or network partition) and its lease expires, Worker B takes over and bumps `lease_version` to `2`. Any late events or final results arriving from Worker A fail the `WHERE lease_version = 1` check (`ROW_COUNT() = 0`) and are cleanly rejected.

### 3. Failure Taxonomy & Quota-Aware Recovery
AgentWeave distinguishes **model reasoning errors** from **infrastructure interruptions** so transient outages never corrupt benchmark accuracy:

| Failure Mode | Handled By | Recovery Behavior |
|---|---|---|
| Two consecutive empty responses or malformed JSONs | Python Runner | Trips `FORMAT_BREAKER`, returns control to `MainAgent`, reroutes to backup sub-models |
| Identical tool calls yielding identical outputs | Python ReActAgent | Injects strategy-shift hint on 2nd repeat; aborts delegation on 3rd repeat |
| Worker crash or mid-stream TCP disconnect | Java `LeaseReaper` | Closes stale `aw_attempt` as `EXPIRED`, releases concurrency slot, moves task to `RETRY_WAIT` |
| Explicit 5-hour account quota exhaustion / proxy outage | Java `ProviderGuard` | Persists UTC `resume_at`, halts affected dispatches, elects a single prober on expiry |
| Valid submission with wrong answer | Java `ScoreService` | Scored `0` and sealed permanently; **excluded from infrastructure retry queues** |

### 4. Deterministic Offline Replay
Behind the `EngineClient` interface, `ReplayEngineClient` streams pre-recorded `fixtures/*.ndjson` trajectories through the exact same persistence and state-transition code paths as `HttpEngineClient`. Developers and CI pipelines can deterministically test sequence-conflict detection, truncated streams, worker failover, and SSE `Last-Event-ID` reconnection without spending LLM API credits.

---

## Data Model & State Machine

Flyway migrations manage the relational schema (`V1` core 10 tables, extended by `V2`–`V4` for shared slots, provider guards, and attachments):
- **Idempotency & Ownership**: `aw_request` (SHA-256 payload hash verification), `aw_session`, `aw_message`, `aw_run`
- **Dispatch & Execution**: `aw_task`, `aw_outbox`, `aw_attempt`, `aw_slot`, `aw_guard`
- **Events & Evaluation**: `aw_event` (deduplicated per attempt via `engine_seq`, globally ordered across retries via `event_no`), `aw_result` (keyed by `task_id` to guarantee a single authoritative outcome), `aw_score`

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PENDING: create (aw_task + aw_outbox)
    PENDING --> RUNNING: claim (acquire slot / lease_version + 1)
    RUNNING --> COMPLETED: finish (valid lease / write aw_result)
    RUNNING --> ABSTAINED: finish (insufficient evidence)
    RUNNING --> RETRY_WAIT: lease expired / network or quota guard
    RETRY_WAIT --> PENDING: blocker cleared & budget remaining (dispatch_no + 1)
    RETRY_WAIT --> FAILED: retry budget exhausted or protocol violation
    PENDING --> CANCELLED: user cancel
    RUNNING --> CANCELLED: user cancel (invalidate active lease)
```

---

## Project Layout

```text
AgentWeave/
├── server/                     # Spring Boot backend (split via 'api' and 'worker' profiles)
│   └── src/main/
│       ├── java/io/agentweave/
│       │   ├── common/         # IdempotencyService & unified REST exception handling
│       │   ├── chat/           # Multi-turn session management & message endpoints
│       │   ├── benchmark/      # Dataset importer, answer isolation, run control & scoring
│       │   ├── task/           # Task state-machine repositories & atomic result writer
│       │   ├── dispatch/       # Outbox publisher, RabbitMQ consumer & lease reaper
│       │   ├── engine/         # EngineClient contract, ReplayEngineClient & HTTP NDJSON client
│       │   ├── event/          # Event persistence & cursor-based SSE controller
│       │   └── guard/          # Redis Lua rate limiter, shared slots & quota recovery scanner
│       └── resources/
│           ├── db/migration/   # Flyway SQL migrations
│           └── static/         # Minimalist Chat & Benchmark inspection UI
├── contracts/                  # JSON schemas and sample payloads for Java-Python RPC
├── fixtures/                   # Deterministic NDJSON trajectories & synthetic test datasets
├── infra/compose.yaml          # Local MySQL 8.0, Redis 7.2, and RabbitMQ 3.13 stack
├── bench/                      # Concurrency load scripts & fault-injection harnesses
└── docs/                       # Architecture notes & GAIA historical baseline reconciliation
```

---

## Getting Started

By default, the service boots in `replay` mode—**no external LLM API keys are required** to run the full asynchronous pipeline locally.

### Prerequisites
- **JDK 21** (LTS)
- **Docker** & **Docker Compose**

### 1. Start Infrastructure Dependencies

Create a `.env` file in the repository root:

```dotenv
AW_DB_PASSWORD=aw_dev_db_pass
AW_ROOT_PASSWORD=aw_dev_root_pass
AW_MQ_PASSWORD=aw_dev_mq_pass
```

Bring up MySQL (`127.0.0.1:13306`), Redis (`127.0.0.1:16379`), and RabbitMQ (AMQP `15673`, Management UI `15674`):

```powershell
docker compose --env-file .env -f infra/compose.yaml up -d
```

### 2. Run Tests & Boot API / Worker Processes

```powershell
cd server
.\mvnw.cmd test

# Terminal 1: Start API node (port 8080)
$env:AW_DB_PASSWORD="aw_dev_db_pass"
$env:AW_MQ_PASSWORD="aw_dev_mq_pass"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=api"

# Terminal 2: Start Worker node (port 8081; launch additional ports to test failover)
$env:AW_DB_PASSWORD="aw_dev_db_pass"
$env:AW_MQ_PASSWORD="aw_dev_mq_pass"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=worker" "-Dspring-boot.run.arguments=--server.port=8081"
```

Verify health and create an idempotent chat session:

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health

Invoke-RestMethod -Uri 'http://127.0.0.1:8080/api/v1/sessions' -Method Post `
  -ContentType 'application/json; charset=utf-8' `
  -Headers @{'Idempotency-Key'='demo-session-001'} `
  -Body '{"title":"Expense Check"}'
```

---

## Roadmap

- [x] **M0 · Contracts & Replay Engine**: Cross-service schemas, `ReplayEngineClient`, and unit tests for truncated streams & sequence conflicts
- [x] **M1 · Core Schema & Dual Ingress**: Flyway `V1` (10 tables), `IdempotencyService`, and atomic task creation for Chat & Benchmark
- [x] **M2 · Reliable Dispatch & Scoring**: `OutboxPublisher`, manual-ACK RabbitMQ consumer, `ResultWriter` fencing checks, and strict scoring
- [x] **M3 · Live Event Stream & Memory**: Cursor-based SSE (`Last-Event-ID`), versioned Redis context cache, and inspection web UI
- [ ] **M4 · Multi-Worker Concurrency**: `V2` shared slots, `LeaseReaper` failover, stale-write rejection, and Redis Lua rate limiting
- [ ] **M5 · Provider Guard & Self-Healing**: `V3` 5-hour quota cooldown persistence, injected-clock tests, and single-leader recovery probing
- [ ] **M6 · Python Engine Integration**: Extract shared `AOrchestra` orchestration loop, FastAPI NDJSON endpoint, and `HttpEngineClient`
- [ ] **M7 · Baseline Reconciliation & Chaos Tests**: Reconcile 4×165 historical GAIA runs and publish throughput / fault-injection metrics

---

## License

Released under the [MIT License](./LICENSE).