# Codex Harness 总体架构与会话 Actor：harness 的最小正确骨架

> **定位**：codex harness（`codex-rs/`，Rust 实现）是包裹 LLM 的运行时骨架——模型只决定"下一次说什么"，驱动循环/执行工具/管上下文/保安全/上报状态的全部机制都是 harness。本系列逐层解析并**转译到 Spring AI / Java 生态**。本篇讲总体架构与"心脏"：单写者会话 Actor 与 Turn 生命周期。读者画像：要设计 Agent 会话引擎的 Java 架构师。锚点：[教程 05-SpringAI核心机制/04-Agent状态管理]、[教程 15-架构师进阶/14-长任务持久化与中断恢复]、[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议]。分析来源：codex-rs 源码行级分析（行号文内标注，基于分析时版本，升级后以实测为准）。系列纵向合成（Why/How/一条消息的完整旅程）见 [05-纵向合成与一条消息的完整旅程](05-纵向合成与一条消息的完整旅程.md)。


## 一、什么是 harness：职责边界

模型 API 的语义只有一件事：给定消息序列，返回下一段输出（文本或工具调用意图）。**其余一切都是 harness 的责任**：

| harness 职责 | codex 对应模块 | 本系列篇目 |
|-------------|---------------|-----------|
| 驱动主循环（采样→工具→回填→再采样） | `core/src/tasks/regular.rs` | 00/03 |
| 会话状态与并发管理 | `core/src/session/` | 本篇 |
| 工具定义/装配/执行 | `core/src/tools/` + `tools/` crate | 01 |
| 审批与沙箱 | `core/src/tools/orchestrator.rs` 等 | 01 |
| 上下文管理与压缩 | `core/src/context_manager/`、`compact*.rs` | 02 |
| 持久化与崩溃恢复 | rollout（JSONL） | 02 |
| 模型客户端/重试/多 provider | `core/src/client.rs` 等 | 03 |
| 前端协议（多宿主复用） | `app-server-protocol` | 03 |

**为什么值得 Java 架构师学**：这套职责切分对任何形态（Web 后端/CLI/IDE 插件/多 Agent 平台）都成立——Spring AI 给了你 ChatClient 和工具调用，但会话引擎、取消语义、审批缓存、上下文压缩这些"骨架"，框架不管，全要自建。

## 二、crate 拓扑（分层职责）

crate 拓扑分两段看：先看请求主路径，再看可复用 crate 清单。

**主路径**——前端宿主汇入核心层，核心层四条支线：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    TUI["tui"] --> CORE["core<br/>(harness 心脏)"]
    IDE["app-server<br/>(IDE/Web 复用)"] --> CORE
    CORE --> SES["session/thread_manager"] --> TASKS["tasks<br/>(SessionTask)"]
    CORE --> TOOLS["core/tools"]
    CORE --> CTXM["context_manager/compact"]
    CORE --> CLIENT["client/responses_retry"] --> MODEL["模型 API"]
    TOOLS --> SBX["sandboxing"]
```

两个前端宿主（tui 与 app-server）都只消费 core；core 向下分四条支线——session/thread_manager 管会话与任务（托出 SessionTask）、core/tools 管工具执行（落在 sandboxing 上）、context_manager/compact 管上下文与压缩、client/responses_retry 管模型调用（直达模型 API）。

**可复用 crate 清单**：

| 可复用 crate | 职责 | 被谁复用 |
|-------------|------|---------|
| tools（spec/executor 契约） | 工具契约层 | core/tools |
| sandboxing | 沙箱执行 | core/tools |
| protocol / app-server-protocol | IDE/Web 复用的协议层 | app-server（IDE/Web 宿主） |
| rmcp-client / mcp-server | MCP 客户端与服务端 | core/tools 及外部集成 |

可复用 crate 与 core 的关系是"契约下沉"：core/tools 消费 tools 与 sandboxing 的契约，app-server 不经过 core 直接复用 protocol——宿主与核心的解耦就落在这条协议缝上。

分层要点：**宿主（TUI/IDE/Web）只通过协议层消费事件**，核心层不依赖任何宿主——一个后端进程服务多前端，这正是"管控分离"思想在单机尺度上的体现（对照 [教程 11-企业级架构主干/00-管控分离架构]）。

## 三、会话 Actor：单写者 + 双通道

**会话 Actor 是什么**：把一个会话的全部可变状态收敛给唯一一个执行流（单写者）、会话与外界的全部交互只经过两条通道的并发模型。与相邻方案辨析：它不是"给共享状态加一把锁"——锁管理的是被允许的多写者，Actor 消灭的是多写者这个错误类本身；也不是普通的消息队列消费者——它的命令/事件双通道在容量与容错语义上刻意不对称（见下）。

`Session::spawn`（`session/mod.rs:466`）的三步：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    FE["前端"] -->|"Op 枚举<br/>有界通道(容量512)"| LOOP["submission_loop<br/>唯一写者"]
    LOOP -->|"Event 枚举<br/>无界通道"| FE
    LOOP --> TASK["tokio task<br/>(每 turn 一个)"]
    style LOOP fill:#fff9c4
```

1. **命令通道有界（512）**：前端提交过快时 `send().await` 挂起而非 OOM——天然反压；
2. **事件通道无界**：UI 状态不能缺块，事件绝不因背压丢失；
3. 前端只握有 `SessionIo`（`mod.rs:367`）= `Sender<Submission> + Receiver<Event>`——**封装边界即并发边界**，前端摸不到内部状态。

`submission_loop`（`handlers.rs:515`）串行 match 分发 `Op` 枚举（Interrupt/UserInput/各类审批应答/Compact/Rollback/Shutdown…）。**单消费者**让"读 active_turn → 决定 start/steer → 写 turn state"天然原子——不需要锁。

## 四、SessionTask：异构工作的统一生命周期

对话、压缩、review、shell 四类异构任务实现同一 trait（`tasks/mod.rs:187`）：

```rust
trait SessionTask {
    fn kind(&self) -> SessionTaskKind;   // Regular/Compact/Review/UserShell
    async fn run(self);
    fn abort(&mut self, reason: AbortReason);
}
```

**所有任务在同一个 spawn 点收尾**（`on_task_finished`，`tasks/mod.rs:571`）：统计、历史落盘、终态事件、idle 钩子零遗漏。加一种任务类型只需实现 run/abort，生命周期事件"免费"获得——这是开闭原则在会话引擎上的直接应用。

## 五、Steering：第三条路

用户在模型思考中途补充输入（"改成用 Rust"），harness 怎么办？

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    IN["Op::TurnInput 到达"] --> A{"active_turn 存在?"}
    A -->|"否"| S["start: 创建 ActiveTurn + spawn"]
    A -->|"是"| P["写入 TurnState.pending_input<br/>(steering 队列)"]
    P --> M["当前采样间隙<br/>原子合并注入"]
    style M fill:#c8e6c9
```

（`session/turn_input.rs:141`）Steering 比"打断重开"（丢工作）和"排队忽略"（丢输入）都好：**不打断也不丢失**。配套的 `MailboxDeliveryPhase`（CurrentTurn/NextTurn）状态机裁决"子代理来信到达时本轮还能不能吸收"——答案已展示给用户后的迟到消息归下一轮，避免模型行为与用户所见不一致（`state/turn.rs`）。另有**自动唤醒**：空闲会话被队列中带 trigger 的消息自动开新 turn（`tasks/mod.rs:490+`）。

## 六、三段式取消（interrupt 语义的工程答案）

`Op::Interrupt` → `interrupt_task`（`session/mod.rs:4149`）：

```mermaid
sequenceDiagram
    participant U as 前端
    participant S as Session
    participant T as Task
    U->>S: Op::Interrupt
    S->>T: ① cancellation_token.cancel()
    Note over T: 各 await 点 or_cancel 协作退出
    S->>T: ② 等 done.notified() ≤100ms（宽限）
    alt 宽限期内退出
        T-->>S: 优雅完成
    else 超时
        S->>T: ③ handle.abort() 强杀
    end
    S->>S: 写"被打断"标记 + flush 持久化
    S-->>U: TurnAborted（在 flush 之后发出）
```

三条纪律：**全链路 await 点套 or_cancel**（否则协作取消形同虚设）；**AbortOnDropHandle** 防任务泄漏；**持久化先于终态事件**——崩溃后重放转录时不会出现"被中止了却查无此事"的不一致。

本篇散落各节的源码符号与常量聚成一表备查（行号以分析时版本为准）：

| 符号 / 常量 | 位置 | 签名或取值 | 一句话职责 |
|------------|------|-----------|-----------|
| `Session::spawn` | `session/mod.rs:466` | 三步建立会话 | 会话 Actor 的出生点 |
| `SessionIo` | `mod.rs:367` | `Sender<Submission> + Receiver<Event>` | 前端唯一握有的会话把手，封装边界即并发边界 |
| `submission_loop` | `handlers.rs:515` | 串行 match 分发 | 唯一写者：读 active_turn → 决定 start/steer → 写状态 |
| `Op` 枚举 | — | Interrupt / UserInput / 各类审批应答 / Compact / Rollback / Shutdown… | 命令契约全集 |
| `SessionTask` trait | `tasks/mod.rs:187` | `kind()/run()/abort(reason)` | 对话/压缩/Review/UserShell 四类异构任务的统一生命周期 |
| `on_task_finished` | `tasks/mod.rs:571` | 单点收尾 | 统计/历史落盘/终态事件/idle 钩子零遗漏 |
| 命令通道容量 | — | 有界 512 | 提交过快 `send().await` 挂起而非 OOM，天然反压 |
| 事件通道 | — | 无界 | UI 状态不缺块，事件绝不因背压丢失 |
| `TurnState.pending_input` | `session/turn_input.rs:141` | steering 队列 | 采样间隙原子合并注入，不打断也不丢失 |
| `MailboxDeliveryPhase` | `state/turn.rs` | CurrentTurn / NextTurn | 裁决迟到消息归属（已展示给用户归下轮） |
| 自动唤醒 | `tasks/mod.rs:490+` | 空闲会话 + 带 trigger 的队列消息 | 自动开新 turn |
| `interrupt_task` | `session/mod.rs:4149` | cancel → 100ms 宽限 → abort | 三段式取消的完整实现 |

## 七、转译到 Spring AI / Java 生态

| codex 机制 | Java/Spring AI 对应 | 转译要点 |
|-----------|--------------------|---------| 
| 单写者 actor + 双通道 | WebFlux 下用 `Sinks.Many`（事件）/`阻塞有界队列`或 Reactor `Flux.create(requestN)` 反压（命令）；单写者=串行化的 `flatMap(i -> ..., 1)` 或 dedicated scheduler 上的循环 | 命令通道有界可用 `ArrayBlockingQueue` + 单消费者线程（虚拟线程承载）；Op/Event 枚举 = sealed interface（Java 21），与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] 的 AgentEvent 同构 |
| SessionTask trait | Java 接口 `SessionTask { Kind kind(); Mono<Void> run(); Mono<Void> abort(AbortReason); }` | 收尾单点：所有任务经同一 `doFinally` 统一钩子 |
| 三段式取消 | Reactor 无 CancellationToken：① `Disposable.dispose()`/`takeUntil(cancelSignal)` ② `block(Duration.ofMillis(100))` 宽限 ③ dispose 强停 | 持久化先于终态事件 → `concat(persist(), emitFinal())` 保序 |
| Steering | 会话级 pendingInput 队列 + 工具回填间隙合并（`concatMap` 内检查） | Spring AI 的 stream 工具循环间隙是注入点 |
| AbortOnDrop | Java 无 RAII：用 try-with-resources 包 Disposable，或 PhantomReference 兜底（通常省略） | — |

**最小骨架清单**（新会话引擎 cold start，转译版）：Op/Event 枚举 → 有界命令+无界事件+单写者 → SessionTask 接口+单点收尾 → 三段取消 → 持久化先于终态。

## 八、检验方式

- 对照自查：你现有系统的"取消"是哪一段？（多数项目只有第③段强杀）
- Steering PoC：流式回答中途追加输入，验证不打断且下一间隙合并。

**下一篇**：[01-工具子系统与审批沙箱](01-工具子系统与审批沙箱.md) ｜ **系列纵向合成**：[05-纵向合成与一条消息的完整旅程](05-纵向合成与一条消息的完整旅程.md)。

## 设计哲学与适用边界

**为什么这样设计**：

1. **单写者 Actor**：并发 bug 的根源是"多个执行流同时改一份状态"。把写者减到一，`submission_loop` 里"读 active_turn → 决定 start/steer → 写 turn state"天然原子——锁这个概念从系统中**消失**，而不是被正确使用。消灭错误类，永远优于管理错误。
2. **双通道不对称**：命令有界（512）、事件无界，源于两侧容错语义不同——命令迟到可接受（用户多等一瞬，`send().await` 反压），事件缺失不可接受（UI 状态缺块）。反压只加在"能等"的一侧。
3. **SessionTask 单点收尾**：统计/落盘/终态事件若散落在各任务里，每加一种任务类型必漏一项；集中到 `on_task_finished`，新增类型"免费"继承完整生命周期——开闭原则的收益不在扩展时，而在**不遗漏**时。
4. **持久化先于终态事件**：终端产品的信任建立在"账实相符"上，TurnAborted 若先于 flush 发出，崩溃重放就会出现"被中止了却查无此事"。

**好处**：无锁、无竞态类 bug；三段式取消语义完备（协作退出→100ms 宽限→强杀）；steering 让"不打断也不丢失"同时成立，而不必在丢工作和丢输入之间二选一。

**代价**：单消费者串行封顶了吞吐，一个 turn 卡住会阻塞后续 Op（Interrupt 靠 cancellation_token 旁路存活）；无界事件通道在消费端死亡时可能积压内存。省掉的锁换成了必须守住的纪律——全链路 await 点套 or_cancel、AbortOnDropHandle 防泄漏，纪律一破，协作取消形同虚设。

**适用边界**：交互式流式对话、需要取消/steering 的长会话引擎——必学；纯批处理管道（无中途输入、无取消需求、失败即重跑）用普通队列消费者即可，actor 骨架属于过度设计；若会话内还需多任务真并行，则要引入任务内并发模型，本骨架只管会话级串行。

### 合上书自测

1. 单写者 Actor 为什么能让"锁"从系统中消失？它为此牺牲了什么？
2. 命令通道有界（512）、事件通道无界——两条通道的容量策略为什么刻意不对称？"反压只加在能等的一侧"各指哪侧？
3. 三段式取消的三段分别是什么？"持久化先于终态事件"这条纪律防的是崩溃重放时的哪一种账实不符？
4. 用户在模型思考中途补充输入时，Steering 如何做到"不打断也不丢失"？相比"打断重开"与"排队忽略"各避免了什么损失？
5. 给会话引擎加一种新任务类型时，SessionTask 的单点收尾（`on_task_finished`）让你"免费"获得了什么保证？
