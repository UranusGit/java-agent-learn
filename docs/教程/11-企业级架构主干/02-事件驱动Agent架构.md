# 事件驱动 Agent 架构

> 「本文是对 [教程 11-企业级架构主干/01-微服务拆分与Agent部署 §2-§5] 的深入展开；Kafka 中间件层机制（生产者/消费者/事务/存储/运维）全面下钻见 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念]」

> **定位**：系统讲解事件驱动架构（EDA）在 Agent 系统中的应用——Event Sourcing、Saga 模式、异步任务编排、多 Agent 通信，以及 Spring Boot + Kafka/RabbitMQ 的实现方案。
>
> **读者画像**：正在设计多 Agent 协作系统或长耗时 Agent 任务的架构师，需要理解事件驱动模型如何解决同步调用的瓶颈。
>
> **前置阅读**：[教程 11-企业级架构主干/01-微服务拆分与Agent部署]（服务拆分与通信背景）；Kafka 中间件细节卡住时查 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念]。


## 1. 为什么 Agent 需要事件驱动

### 1.1 同步调用的瓶颈

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as Agent
    participant L as LLM 推理
    participant T as 工具执行

    U->>A: 请求
    A->>L: 阻塞 30s
    A->>T: 阻塞 10s
    A->>L: 阻塞 15s（第二轮 LLM）
    L-->>U: 返回结果（总耗时 55s）
    Note over U,L: 全程同步——其他用户只能等待，线程被占用
```

**问题**：
- 单个请求耗时 30s-5min
- 线程/连接被长时间占用
- 无法取消、无法重试、无法并行
- 多 Agent 协作时延迟叠加

### 1.2 事件驱动的优势

```mermaid
sequenceDiagram
    participant U as 用户
    participant Q as 事件队列
    participant A as Agent（异步消费）
    participant LW as LLM 队列 / LLM Worker
    participant TW as 工具队列 / 工具 Worker
    participant N as 通知用户

    U->>Q: 用户请求
    Q->>A: 异步消费（入队即解耦）
    A->>LW: 事件 LLM_Requested
    LW-->>A: 事件 LLM_Completed
    A->>TW: 事件 Tool_Requested
    TW-->>A: 事件 Tool_Completed
    A->>N: 事件 Task_Completed
    Note over U,Q: 其他用户的请求同样入队并行处理，不再占用等待线程
```


## 2. 核心模式

### 2.1 Agent 事件分类

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    EVENTS["Agent 事件类型"]

    EVENTS --> LIFECYCLE["生命周期事件"]
    LIFECYCLE --> L1["TaskCreated"]
    LIFECYCLE --> L2["TaskStarted"]
    LIFECYCLE --> L3["TaskCompleted"]
    LIFECYCLE --> L4["TaskFailed"]
    LIFECYCLE --> L5["TaskCancelled"]

    EVENTS --> EXECUTION["执行事件"]
    EXECUTION --> E1["LLMCallRequested"]
    EXECUTION --> E2["LLMCallCompleted"]
    EXECUTION --> E3["ToolCallRequested"]
    EXECUTION --> E4["ToolCallCompleted"]

    EVENTS --> COLLAB["协作事件"]
    COLLAB --> C1["AgentMessageSent"]
    COLLAB --> C2["AgentMessageReceived"]
    COLLAB --> C3["TaskDelegated"]
    COLLAB --> C4["TaskDelegationAccepted"]

    EVENTS --> OBSERVABILITY["可观测性事件"]
    OBSERVABILITY --> O1["TokenUsageRecorded"]
    OBSERVABILITY --> O2["LatencyMeasured"]
    OBSERVABILITY --> O3["ErrorOccurred"]

    style LIFECYCLE fill:#c8e6c9
    style EXECUTION fill:#bbdefb
    style COLLAB fill:#fff9c4
    style OBSERVABILITY fill:#ffe0b2
```

### 2.2 事件结构

```java
// 事件契约 = sealed interface + record 实现（Java 硬规则：record 只能 implements 接口、
// 不能 extends 类——上一版把公共字段写成抽象类，事件 record 根本编译不过）。
// sealed 契约标准形态见 [教程 02-Java21语言基座/01-SealedClasses]；每个实现 record 一个文件的布局纪律见 CLAUDE.md「Java 可见性与文件布局铁律」。
public sealed interface AgentEvent
    permits TaskCreatedEvent, LLMCallCompletedEvent {
    String eventId();      // UUID
    String taskId();       // 任务 ID
    String agentId();      // Agent ID
    String tenantId();     // 租户 ID
    Instant timestamp();   // 时间戳
    int version();         // 事件版本（兼容性）
    Map<String, String> metadata(); // 追踪信息
}

public record TaskCreatedEvent(
    String eventId, String taskId, String agentId,
    String tenantId, Instant timestamp, int version,
    String userId, String userInput,
    TaskPriority priority,
    Map<String, String> metadata
) implements AgentEvent {}

public record LLMCallCompletedEvent(
    String eventId, String taskId, String agentId,
    String tenantId, Instant timestamp, int version,
    String responseId,
    int promptTokens, int completionTokens,
    long latencyMs,
    String modelUsed,
    Map<String, String> metadata
) implements AgentEvent {}
```


## 3. Event Sourcing

### 3.1 核心思想

不存储当前状态，而是存储**所有状态变更事件**。当前状态通过回放事件得到。

先看传统状态存储——UPDATE 覆盖，历史蒸发：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    T1["UPDATE tasks SET status='completed'<br/>WHERE id=123"] --> T2["之前的状态全部丢失"]
    style T2 fill:#ffcdd2
```

一条 UPDATE 把"怎么走到 completed"的全程抹掉——审计、回放、调试都失去了原料。

再看 Event Sourcing——追加事件，状态靠回放：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    E1["APPEND events:<br/>TaskCreated → Started → LLMCalled → Completed"] --> E2["当前状态 = 回放所有事件"]
    E1 --> E3["完整审计轨迹"]
    style E2 fill:#c8e6c9
    style E3 fill:#c8e6c9
```

两图对照就是事件溯源的核心思想：不存"当前值"、存"变更序列"——当前状态随时可重算，历史天然完整。

### 3.2 任务状态重建

```java
@Entity
@Table(name = "agent_events")
public class AgentEventEntity {
    @Id @GeneratedValue
    private Long id;
    private String taskId;
    private String eventType;
    private String eventData;     // JSON
    private Instant timestamp;
    private Long sequenceNumber;  // 顺序号
}

@Service
public class TaskStateReconstructor {

    public TaskState reconstruct(String taskId) {
        List<AgentEventEntity> events = eventRepository
            .findByTaskIdOrderBySequenceNumberAsc(taskId);

        TaskState state = TaskState.initial();
        for (AgentEventEntity event : events) {
            state = apply(state, deserialize(event));
        }
        return state;
    }

    private TaskState apply(TaskState state, AgentEvent event) {
        return switch (event) {
            case TaskCreatedEvent e -> state.withStatus(Status.CREATED)
                                            .withInput(e.userInput());
            case TaskStartedEvent e -> state.withStatus(Status.RUNNING)
                                            .withStartedAt(e.timestamp());
            case LLMCallCompletedEvent e -> state.addTokenUsage(
                                            e.promptTokens() + e.completionTokens());
            case TaskCompletedEvent e -> state.withStatus(Status.COMPLETED)
                                            .withResult(e.result());
            case TaskFailedEvent e -> state.withStatus(Status.FAILED)
                                          .withError(e.errorMessage());
            default -> state;
        };
    }
}
```

### 3.3 Snapshot 优化

```java
// 每 100 个事件存一个快照，避免全量回放
@Entity
@Table(name = "task_snapshots")
public class TaskSnapshot {
    @Id
    private String taskId;
    private Long atSequenceNumber;
    private String stateJson;  // 序列化的 TaskState
    private Instant createdAt;
}

public TaskState reconstruct(String taskId) {
    // 1. 找到最近的快照
    Optional<TaskSnapshot> snapshot = snapshotRepository
        .findLatestByTaskId(taskId);

    TaskState state;
    long fromSequence;
    if (snapshot.isPresent()) {
        state = deserialize(snapshot.get().getStateJson());
        fromSequence = snapshot.get().getAtSequenceNumber();
    } else {
        state = TaskState.initial();
        fromSequence = 0;
    }

    // 2. 只回放快照之后的事件
    List<AgentEventEntity> events = eventRepository
        .findByTaskIdAndSequenceNumberAfter(taskId, fromSequence);

    for (AgentEventEntity event : events) {
        state = apply(state, deserialize(event));
    }

    return state;
}
```


## 4. Saga 模式

### 4.1 多 Agent 协作的分布式事务

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    SAGA["Saga: "分析并报告用户数据""]

    SAGA --> S1["Step 1: DataAgent 提取数据"]
    S1 --> S2["Step 2: AnalysisAgent 分析数据"]
    S2 --> S3["Step 3: ReportAgent 生成报告"]
    S3 --> S4["Step 4: NotifyAgent 通知用户"]

    S1 -.->|"失败"| C1["补偿: 记录失败原因"]
    S2 -.->|"失败"| C2["补偿: 清理已提取数据"]
    S3 -.->|"失败"| C3["补偿: 丢弃分析结果"]

    style SAGA fill:#e1bee7
    style S1 fill:#c8e6c9
    style S2 fill:#c8e6c9
    style C1 fill:#ffcdd2
    style C2 fill:#ffcdd2
```

### 4.2 编排式 Saga

```java
@Service
public class DataAnalysisSaga {

    private final EventPublisher eventPublisher;

    public Mono<Void> execute(SagaRequest request) {
        String sagaId = UUID.randomUUID().toString();

        // 启动 Saga
        eventPublisher.publish(new SagaStartedEvent(sagaId, request));

        return Flux.just(
            new SagaStep("extract-data", "data-agent",
                new ExtractDataCommand(request.dataSource())),
            new SagaStep("analyze", "analysis-agent",
                new AnalyzeCommand()),
            new SagaStep("report", "report-agent",
                new GenerateReportCommand()),
            new SagaStep("notify", "notify-agent",
                new NotifyCommand(request.userId()))
        )
        .concatMap(step -> executeStep(sagaId, step))
        .then()
        .doOnSuccess(v -> eventPublisher.publish(new SagaCompletedEvent(sagaId)))
        .doOnError(e -> eventPublisher.publish(new SagaFailedEvent(sagaId, e.getMessage())));
    }

    private Mono<Void> executeStep(String sagaId, SagaStep step) {
        return agentClient.sendCommand(step.agentId(), step.command())
            .timeout(Duration.ofMinutes(5))
            .flatMap(response -> {
                if (response.success()) {
                    eventPublisher.publish(new SagaStepCompletedEvent(sagaId, step.name()));
                    return Mono.empty();
                } else {
                    eventPublisher.publish(new SagaStepFailedEvent(sagaId, step.name()));
                    return Mono.error(new SagaStepException(step.name(), response.error()));
                }
            });
    }
}
```

### 4.3 补偿事务

```java
@Service
public class SagaCompensator {

    public void compensate(String sagaId, String failedStep) {
        // 获取已完成的步骤（逆序）
        // ★ 修正：Comparator.reverseOrder() 要求元素实现 Comparable，SagaStep 是普通 record 编译不过——
        // 逆序补偿语义 = "后完成的先撤"，反转完成序即可（可跑版见 §10.2 场景二）
        List<SagaStep> completedSteps = new ArrayList<>(getSagaSteps(sagaId).stream()
            .takeWhile(step -> !step.name().equals(failedStep))
            .toList());
        Collections.reverse(completedSteps);

        // 逆序执行补偿
        for (SagaStep step : completedSteps) {
            CompensationCommand comp = getCompensation(step);
            try {
                agentClient.sendCommand(step.agentId(), comp)
                    .block(Duration.ofMinutes(2));
                log.info("补偿成功: {}", step.name());
            } catch (Exception e) {
                log.error("补偿失败: {}", step.name(), e);
                // 补偿失败需要人工介入
                alertService.send("Saga 补偿失败: " + sagaId);
            }
        }
    }
}
```

### 4.4 2PC / TCC / 编排式 Saga：选型对比

Saga 不是分布式事务的唯一方案——工程上还有 2PC（两阶段提交）和 TCC（Try-Confirm-Cancel）可选，但 Agent 场景对三者的适配度差异极大。选型的关键不在"哪个更高级"，而在**各方案对参与方的前提要求**：

| 维度 | 2PC（两阶段提交） | TCC | 编排式 Saga（本篇 §4.2/§4.3） |
|------|-----------------|-----|------------------------------|
| 一致性 | 强一致（同步阻塞到全部提交） | 最终一致（Try 预留 + Confirm/Cancel 收尾） | 最终一致（正向执行 + 补偿回滚） |
| 对参与方的前提 | 必须支持 XA 协议（两阶段锁定、可回滚的事务资源） | 每个参与方必须实现 **Try（资源预留/冻结）**、Confirm、Cancel 三个接口 | 只需"能正向执行 + 有一个可达的补偿动作" |
| 阻塞与单点 | 协调者单点，参与者锁定资源等协调者裁决 | 无长期锁定，但业务侵入大（三个接口都要写） | 无锁定，各步独立推进 |
| Agent 场景相关性 | **低**——Agent 工具多是外部 HTTP/SaaS（发邮件、建工单、调三方 API），没有 XA 参与者可言 | **低**——外部系统的副作用无法冻结：你没法让第三方 API"先冻结这封邮件等确认"，Try 阶段对组织边界之外的资源不成立 | **高**——每步只要求正向动作 + 补偿动作，恰是工具调用的自然形态 |

结论收敛为一句话：**Agent 的工具副作用大多发生在组织边界之外（外部 HTTP/SaaS），既做不了 XA 的两阶段锁定，也做不了 TCC 的 Try 阶段资源预留——两个前提性方案在 Agent 侧先天不成立，编排式 Saga（事件驱动推进 + 逆序补偿 + 补偿失败人工介入）是默认也是唯一现实的选择**。TCC 唯一有效的落点在 Agent 自己体系内的资源上（如先冻结租户配额再执行高成本任务、先预占工单号再分发），这类"自家资源可 freeze"的场景按 TCC 做预留、其余跨边界步骤仍走 Saga 补偿。补偿失败的兜底（告警 + 人工介入）已在 §4.3 实现——那是 Saga 方案里"最终一致收敛不了"时的最后闸门。


## 5. 异步任务编排

### 5.1 DAG 任务图

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    TASK["用户请求：完整数据分析报告"]

    TASK --> FETCH["数据获取<br/>（并行）"]
    FETCH --> F1["API 1"]
    FETCH --> F2["API 2"]
    FETCH --> F3["数据库"]

    F1 --> MERGE["数据合并"]
    F2 --> MERGE
    F3 --> MERGE

    MERGE --> ANALYSIS["分析"]
    ANALYSIS --> A1["统计分析"]
    ANALYSIS --> A2["趋势预测"]

    A1 --> REPORT["报告生成"]
    A2 --> REPORT

    REPORT --> SEND["发送报告"]

    style FETCH fill:#c8e6c9
    style ANALYSIS fill:#bbdefb
    style REPORT fill:#fff9c4
```

### 5.2 实现

```java
@Service
public class DAGTaskOrchestrator {

    public Mono<TaskResult> execute(TaskGraph graph) {
        return Mono.create(sink -> {
            Map<String, TaskNodeState> states = new ConcurrentHashMap<>();
            AtomicInteger remainingTasks = new AtomicInteger(graph.totalNodes());

            // 拓扑排序 + 并行执行
            for (TaskNode node : graph.getRoots()) {
                executeNode(node, graph, states, remainingTasks, sink);
            }
        });
    }

    private void executeNode(TaskNode node, TaskGraph graph,
            Map<String, TaskNodeState> states,
            AtomicInteger remaining, MonoSink<TaskResult> sink) {

        // 等待所有依赖完成
        List<Mono<NodeResult>> deps = node.getDependencies().stream()
            .map(depId -> waitForCompletion(depId, states))
            .toList();

        // ★ 修正（reactor-core 3.8.6 javap 实证）：Mono.zip 没有单参 zip(List) 重载——
        // Iterable 版必须带结果合并函数；且 zip 对空 Iterable 永不完成，根节点（零依赖）要先短路
        Mono<List<NodeResult>> joined = deps.isEmpty()
            ? Mono.just(List.<NodeResult>of())
            : Mono.zip(deps, arr -> java.util.Arrays.<NodeResult>asList(arr));
        joined
            .flatMap(results -> {
                // 执行当前节点
                states.put(node.getId(), TaskNodeState.running());
                return agentClient.execute(node.getAgentId(),
                    node.getCommand(), results.stream().toList());
            })
            .subscribe(result -> {
                states.put(node.getId(), TaskNodeState.completed(result));

                if (remaining.decrementAndGet() == 0) {
                    // 所有节点完成
                    sink.success(aggregateResults(states));
                }

                // 触发后继节点
                for (TaskNode successor : graph.getSuccessors(node)) {
                    if (allDependenciesMet(successor, states)) {
                        executeNode(successor, graph, states, remaining, sink);
                    }
                }
            }, error -> {
                sink.error(error);
            });
    }
}
```


## 6. Kafka 集成

### 6.1 主题设计

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    TOPICS["Kafka 主题设计"]

    TOPICS --> CMD["agent.commands<br/>命令主题"]
    CMD --> CMD1["Partition: agentId<br/>保证同一 Agent 命令有序"]

    TOPICS --> EVT["agent.events<br/>事件主题"]
    EVT --> EVT1["Partition: taskId<br/>同一任务的事件有序"]

    TOPICS --> COLLAB["agent.collaboration<br/>协作主题"]
    COLLAB --> C1["Agent 间消息传递"]

    TOPICS --> DLQ["agent.dlq<br/>死信队列"]
    DLQ --> D1["处理失败的事件"]

    style CMD fill:#c8e6c9
    style EVT fill:#bbdefb
    style DLQ fill:#ffcdd2
```

### 6.2 Spring Boot 配置

```java
@Configuration
public class KafkaConfig {

    @Bean
    public ProducerFactory<String, AgentEvent> producerFactory() {
        Map<String, Object> config = new HashMap<>();
        config.put(BOOTSTRAP_SERVERS_CONFIG, kafkaServers);
        config.put(KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        return new DefaultKafkaProducerFactory<>(config);
    }

    @Bean
    public KafkaTemplate<String, AgentEvent> kafkaTemplate() {
        return new KafkaTemplate<>(producerFactory());
    }
}

@Service
public class KafkaEventPublisher implements EventPublisher {

    private final KafkaTemplate<String, AgentEvent> kafka;

    @Override
    public void publish(AgentEvent event) {
        kafka.send("agent.events", event.taskId(), event);
    }
}

@Component
public class AgentEventConsumer {

    @KafkaListener(topics = "agent.commands", groupId = "${agent.id}")
    public void handleCommand(AgentCommand command) {
        // 处理命令
        commandHandler.handle(command)
            .subscribe(
                result -> eventPublisher.publish(result),
                error -> eventPublisher.publish(new ErrorEvent(error))
            );
    }
}
```


## 7. 长耗时任务管理

### 7.1 任务状态机

```mermaid
stateDiagram-v2
    [*] --> Pending: 用户提交
    Pending --> Queued: 入队
    Queued --> Running: Agent 拾取
    Running --> Paused: 用户暂停
    Paused --> Running: 用户恢复
    Running --> WaitingTool: 调用工具
    WaitingTool --> Running: 工具返回
    Running --> WaitingLLM: 调用 LLM
    WaitingLLM --> Running: LLM 返回
    Running --> Completed: 成功完成
    Running --> Failed: 错误
    Running --> Cancelled: 用户取消
    Running --> TimedOut: 超时
    Completed --> [*]
    Failed --> [*]
    Cancelled --> [*]
    TimedOut --> [*]
```

### 7.2 任务恢复

```java
@Service
public class TaskRecoveryService {

    /**
     * 系统重启后，恢复所有中断的任务
     */
    @PostConstruct
    public void recoverInterruptedTasks() {
        List<TaskState> interrupted = taskStore.findByStatusIn(
            Status.RUNNING, Status.WAITING_TOOL, Status.WAITING_LLM
        );

        for (TaskState task : interrupted) {
            // 检查是否真的中断（超时）
            if (task.updatedAt().isBefore(Instant.now().minus(Duration.ofMinutes(5)))) {
                log.info("恢复中断的任务: {}", task.taskId());
                resumeTask(task);
            }
        }
    }

    private void resumeTask(TaskState task) {
        // 通过 Event Sourcing 重建状态
        TaskState current = stateReconstructor.reconstruct(task.taskId());

        // 从中断点继续
        if (current.status() == Status.WAITING_LLM) {
            // 重新发起 LLM 调用
            eventPublisher.publish(new LLMCallRequestedEvent(
                current.taskId(), current.lastPrompt()
            ));
        }
    }
}
```


## 8. CQRS 模式

### 8.1 读写分离

先看写模型（Command 侧）——只管接收命令、追加事件：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    CMD["用户命令"] --> HANDLER["Command Handler"]
    HANDLER --> ES["Event Store<br/>（追加写入）"]
    ES --> PUBLISH["发布事件"]
```

再看读模型（Query 侧）——只管订阅事件、维护查询友好的投影：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    SUBSCRIBE["订阅事件"] --> PROJ["投影到读模型"]
    PROJ --> DB["查询数据库<br/>（优化查询的结构）"]
    DB --> QUERY["用户查询"]
```

两侧的唯一交汇是那条"事件"虚线：写模型发布、读模型订阅——写侧为一致性优化（追加不可变事件），读侧为查询优化（任意投影结构），各干各的、事件缝合。

```java
// 写模型：命令处理
@Service
public class TaskCommandHandler {

    public Mono<Void> handle(StartTaskCommand cmd) {
        // 1. 验证
        // 2. 生成事件
        TaskStartedEvent event = new TaskStartedEvent(
            UUID.randomUUID().toString(),
            cmd.taskId(), cmd.agentId(), cmd.tenantId(),
            Instant.now(), cmd.input()
        );
        // 3. 持久化事件
        return eventStore.append(event)
            .then(eventPublisher.publish(event).then());
    }
}

// 读模型：投影
@Service
public class TaskProjection {

    @KafkaListener(topics = "agent.events")
    public void project(AgentEvent event) {
        switch (event) {
            case TaskStartedEvent e ->
                queryRepository.save(new TaskView(
                    e.taskId(), e.agentId(), "RUNNING",
                    e.timestamp(), null, null
                ));
            case TaskCompletedEvent e -> {
                TaskView view = queryRepository.findById(e.taskId()).orElseThrow();
                view.setStatus("COMPLETED");
                view.setCompletedAt(e.timestamp());
                queryRepository.save(view);
            }
            // ...
        }
    }
}
```


## 9. 主动触发：定时、阈值与调度型 Agent

前八节有一个隐含假设：**事件已经来了**——用户发消息、上游发指令，Agent 响应。生产系统的另一半真相是**没人发消息 Agent 也得动**：每天 9 点自动生成运营日报（定时）、工单积压超阈值自动启动分析（阈值）、库存告警进来自动补货建议（外部信号）。这类**主动触发型 Agent** 的工程难点不在"跑起来"——一个 `@Scheduled` 就能跑——而在**触发纪律**：同一周期不重复触发、边界震荡不打爆下游、每次触发可治理可审计。漏了纪律的主动 Agent 是生产事故的头号新来源。

**三类触发源与各自的工程要点**：

| 触发源 | 形态 | 头号工程问题 |
|--------|------|-------------|
| 定时 | cron / 延迟队列（Kafka 定时消息，见 [教程 07-Kafka事件骨干/05-性能调优与容量规划]） | 重复执行（重启后补偿重跑）+ 任务超时重叠（上一轮没跑完下一轮又起） |
| 阈值 | 指标越限 → 去抖 → 转事件 | **边界震荡**：指标在阈值上下抖动（79%↔81%），反复触发；以及阈值风暴（大盘下跌时几百个目标同时越限） |
| 外部信号 | Webhook / MQ 消息 | 来源可信校验 + 签名验证（复用输入闸，[教程 11-企业级架构主干/16-输入输出护栏与内容审核 §2.2]） |

**四条触发纪律**（缺一条就是事故，不是扣分项）：

1. **幂等闸**——触发 ID = 周期标识 + 目标标识（如 `daily-report:2026-10-21`），执行前原子占位（Redis `SETNX` + TTL，[教程 06-Redis响应式技术] 正本）：进程重启、消息重投、人工重放都撞在闸上，同一周期永远只跑一次
2. **去抖窗口**——阈值类触发必须在窗口内确认：进入越限状态后**持续**越限 N 秒才算真触发，窗口内的反复穿越合并为一次。窗口取值用观测数据定：先看指标自然震荡周期（毛刺宽度），去抖窗 > 最宽毛刺、< 业务可接受延迟
3. **队列削峰与并发上限**——触发风暴（大盘事件导致成批越限）不直接打 Agent，先进 Kafka（§6 的消费组形态），消费端限并发；Agent 自身处理不过来时拒收并告警，而不是排队到天荒地老
4. **触发链可观测 + 反馈回路熔断**——每次触发带贯穿全程的触发 ID（[教程 14-TraceID全链路追踪]），且**必须防"自我触发"失控回路**：Agent 写出的数据（如它发的通知）再次满足触发条件，形成每小时自我触发的死循环。治理手段：触发来源分类打标 + 同源触发频率上限 + 回路检测（同一触发链 24h 内重复出现即熔断告警）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph src["三类触发源"]
        T1["定时 cron"]
        T2["阈值监控"]
        T3["外部 Webhook"]
    end
    T2 --> DB["去抖窗口<br/>（毛刺合并）"]
    T1 --> GATE
    T3 --> SIG["签名校验闸"]
    SIG --> GATE
    DB --> GATE["幂等闸<br/>SETNX(触发ID)+TTL"]
    GATE -->|"占位成功"| MQ["Kafka 削峰队列<br/>（消费端限并发）"]
    GATE -->|"已占位"| DROP["丢弃（本周期已跑）"]
    MQ --> AG["Agent 执行<br/>触发ID贯穿 Trace"]
    AG --> OUT["产出/通知"]
    OUT -.->|"防自我触发：同源频率熔断"| GOV["触发治理<br/>（频率上限+回路检测）"]
    style GATE fill:#fff9c4
    style GOV fill:#ffe0b2
    style DROP fill:#ffcdd2
```

**最小落地**（定时 + 幂等闸，Spring Boot 4.1 形态）：

```java
// demo/ops/scheduler/DailyReportTrigger.java（模式讲解代码）
// 定时触发 + 幂等闸 + 队列削峰：主动 Agent 的骨架三件
package demo.ops.scheduler;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDate;

@Component
public class DailyReportTrigger {

    private final ReactiveStringRedisTemplate redis;   // 06 夹正本形态：响应式 Redis
    private final AgentDispatchService dispatcher;     // 投递进削峰队列（Kafka producer 封装）

    public DailyReportTrigger(ReactiveStringRedisTemplate redis, AgentDispatchService dispatcher) {
        this.redis = redis;
        this.dispatcher = dispatcher;
    }

    @Scheduled(cron = "0 0 9 * * *")
    public Mono<Void> fireDailyReport() {
        // 幂等键 = 任务 + 周期日：重启补偿重跑、人工重放都撞在同一个键上
        String triggerId = "daily-report:" + LocalDate.now();
        return redis.opsForValue()
                // setIfAbsent = SETNX 语义：原子占位，TTL 兜底（键永不清理会挡住次年重放？——
                // 不：TTL 必须 > 周期长度且 < "合理的重放窗口"，日报场景取 25h）
                .setIfAbsent(triggerId, "locked", Duration.ofHours(25))
                .flatMap(acquired -> {
                    if (!acquired) {
                        // 占位失败 = 本周期已触发过（重启补偿/双实例竞争），静默丢弃
                        return Mono.empty();
                    }
                    // 占位成功才投递——Agent 本体走队列消费（削峰、限并发、失败可重投但幂等闸兜底）
                    return dispatcher.dispatch(triggerId, "generate-daily-report");
                })
                .onErrorResume(e -> {
                    // Redis 故障时的取舍：宁可漏跑（可人工重放）也不双跑——占位失败即放弃
                    return Mono.empty();
                });
    }
}
```

**调优要点**（主动型 Agent 的成本模型与响应型不同——它的量是**自己决定的**）：单日成本 = 触发次数 × 单次执行成本，两个旋钮都是你的：① 触发频率按**业务收益密度**定，不是"越勤越好"——日报任务把 cron 从每小时提到每 15 分钟，成本 ×4，收益通常为 0；② 阈值类触发的去抖窗与恢复窗（恢复到阈值以下多少才算"解除"）联合决定触发次数，两个参数用触发率曲线调：目标触发率 = 业务方能消化的处置量/天，反推参数。

**与体系的交接点**：触发型任务要人审批的，产出挂 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]（生成草案 → 人工放行）；跨时长任务的断点续跑挂 [教程 15-架构师进阶/14-长任务持久化与中断恢复]（触发是入口，恢复靠检查点）；A2A 场景下外部平台作为触发源的标准接入见 [教程 22-前沿专题/07-Agent间协作协议工程化]。


## 10. 企业级应用场景

> **本节做什么**：前文讲透了事件驱动 Agent 的机制本体——§3 事件溯源（账本与回放）、§4 Saga（编排与逆序补偿）、§5 DAG 编排、§7 断点恢复、§8 CQRS 读写分离、§9 主动触发纪律；本节把这些机制装进真实企业的业务现场——每个行业"什么需求打破了同步调用与覆盖式存储"、用哪个形态接住、demo 跑起来什么效果。本篇没有"适用/不适用"节，与正文的分工一句话：**正文回答"机制怎么工作、为什么这么设计"，本节回答"什么业务现场需要它、需要到什么程度"**。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么需求 | 卡点：为什么常规做不到 | 落点：本篇哪个形态接住 |
|---|---|---|---|
| 金融风控·交易审计 | 监管问"这笔大额交易为什么放行"，要求逐环节还原决策链 | UPDATE 覆盖式存储只剩终态，历史蒸发无原料 | 事件账本 + 回放重建（§3.1/§3.2） |
| 金融支付·跨服务对账 | 支付/积分/通知三个服务协同，中途失败不能留"半笔账" | 外部服务副作用冻结不了，2PC/TCC 先天不成立（§4.4） | 编排式 Saga + 逆序补偿（§4.2/§4.3） |
| 金融风控·规则回放演练 | 新风控规则上线前，要在历史真实流量上重演一遍 | 历史是覆盖式快照，"当时的样子"无从重算 | 同一份事件账本换 apply 逻辑重放（§3.2） |
| 电商大促·下单链路 | 扣库存/扣券/建物流单跨三个服务，物流挂了要撤前两步 | 服务各自部署无共享事务，手写撤销漏一环就是资金事故 | Saga 步骤定义：正向 + 补偿成对（§4.2/§4.3） |
| 电商数据·经营分析报告 | 三路数据源并行拉取 → 合并 → 分析 → 报告，串行太慢 | 同步编排线程全程等待，依赖先后靠人工排 | DAG 任务图编排（§5.1/§5.2） |
| 物流/车联网·轨迹回放 | 客诉"货为什么走了这条路线"，要逐步还原 | 位置表只存最新点，历史轨迹被覆盖 | 事件流天然时序，回放即轨迹（§3.1） |
| IT 运维·长任务断点恢复 | 夜间巡检跑到一半赶上发版重启 | 内存状态随进程蒸发，从头重跑烧 token 烧时间 | 事件账本重建 + 从中断点续跑（§7.2+§3.2） |
| IT 运维·定时巡检 | 每天 9 点自动巡检，重启补偿/双实例不能重复跑 | `@Scheduled` 多实例各跑各的，补偿重跑没有闸 | 幂等闸：触发 ID + 原子占位（§9 纪律 1） |
| 监控告警·阈值触发 | CPU 越限自动起分析 Agent | 指标在阈值上下抖动，反复触发打爆下游 | 去抖窗口 + 削峰队列（§9 纪律 2/3 + §6） |
| SaaS 多租户·任务看板 | 客户随时按状态/租户查任务列表 | 账本是追加流，每次查询全量回放越查越慢 | CQRS 读模型投影（§8.1） |
| SaaS 计费·Token 出账 | 月底按租户出账，每笔要能对到事件 | 事后只有聚合数，对不上单笔明细 | 事件自带计量字段（§2.1 可观测事件）+ 账本（§3） |
| DevOps 平台·流水线 | 构建→测试→部署按依赖图并行推进，单环节失败不牵连全链 | 串行流水慢，失败全链重来 | DAG 依赖等待 + 断点恢复（§5 + §7） |
| 智能客服·多 Agent 工单 | 分诊→处理→回访三 Agent 接力，一环失败全链回收 | Agent 间直接调用强耦合，已完成环节无法回收 | 协作事件（§2.1）+ Saga 补偿（§4.1/§4.3） |
| 内容平台·发布流水线 | 生成→审核→发布三步，审核驳回要撤草稿与素材 | 各步独立服务，无统一事务边界 | 编排式 Saga + 补偿（§4.2） |
| 政务/医疗·合规留痕 | 决策过程留存数年备查，格式统一可审计 | 日志散落各服务，格式不一、时序不可信 | 统一事件契约（§2.2）+ 事件账本（§3.1） |

### 10.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态，每个配一个**自包含**基础 demo——一个 main 类照抄即跑，效果全在控制台。六个场景全是**进程内机制**（账本回放、Saga 补偿、DAG 编排、幂等闸），没有 HTTP 面，所以不走"Boot 工程 + curl"形态，用**纯 Java main**（26/27 夹口径）。

> **demo 工程约定**：目录 `test111/`、包根 `test.test111`、六个 main 类（每类自包含，照抄一个跑一个）；跑法 = `mvn compile exec:java -Dexec.mainClass=test.test111.Scene01AuditReplay`（每个场景换 mainClass 类名）。工程号 test111 可以换，自洽不能破。场景三需要 `reactor-core`（读者的 Boot 工程里本来就有），其余场景零依赖；**Kafka/Redis/LLM 全程不实连**——Kafka 出口的生产形态走 §6、幂等闸的 Redis 正本走 §9 最小落地，token 计量全用事件字段模拟（§2.1 可观测事件的字段形态）。

`test111/pom.xml`（全文照抄——场景三的 Reactor 与正文 §5.2 同栈）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- test111：11 夹 02 篇·企业级场景 demo 工程（纯 Java main 形态——六个场景全是进程内机制，无 HTTP 面） -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>test</groupId>
  <artifactId>test111</artifactId>
  <version>1.0.0</version>
  <packaging>jar</packaging>

  <properties>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <maven.compiler.release>21</maven.compiler.release> <!-- 本体系编译目标 Java 21 -->
  </properties>

  <dependencies>
    <!-- 仅场景三（DAG 编排）需要 Reactor——与正文 §5.2 同栈；读者 Boot 工程里这个依赖已经存在 -->
    <dependency>
      <groupId>io.projectreactor</groupId>
      <artifactId>reactor-core</artifactId>
      <version>3.8.6</version>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <!-- 跑法：mvn compile exec:java -Dexec.mainClass=test.test111.Scene01AuditReplay -->
      <plugin>
        <groupId>org.codehaus.mojo</groupId>
        <artifactId>exec-maven-plugin</artifactId>
        <version>3.1.0</version>
      </plugin>
    </plugins>
  </build>
</project>
```

**场景一：金融风控·Event Sourcing 审计回放——监管要的答案在账本里**（确定性·实跑）

- **业务现场**：监管与内审对每笔大额交易问同一个问题——"Agent 为什么放行它？"答案要能逐环节还原：谁提交的、LLM 怎么审的、规则引擎说什么、人工怎么批的。
- **痛点**：覆盖式存储（`UPDATE tasks SET status='APPROVED'`）只留终态——正文 §3.1 上图的困境：审计无原料，token 成本也对不上单笔。
- **落点**：§3.1 事件账本 + §3.2 回放重建——决策链每步一条事件，当前状态随时可重算；审计要的三样（终态 / token / 决策链条）全从账本算出。

`src/main/java/test/test111/Scene01AuditReplay.java`（全文）：

```java
// src/main/java/test/test111/Scene01AuditReplay.java —— 场景一：金融风控审计回放（自包含，照抄即用）
package test.test111;

import java.util.ArrayList;
import java.util.List;

/**
 * 场景一：金融风控·Event Sourcing 审计回放（正文 §3.1/§3.2 的进程内最小落地）
 *
 * 业务现场：监管问"这笔大额交易为什么放行"——覆盖式存储只剩一行 UPDATE 结果，
 * 事件账本把决策链全程留在案。demo 演示：同一笔业务，两种存储视角的审计能力差距。
 */
public class Scene01AuditReplay {

    // ===== 事件契约：sealed 接口 + record（正文 §2.2 形态的风控特化；
    // 生产版事件还要带 eventId/agentId/tenantId/timestamp/version/metadata 全字段）=====
    sealed interface RiskEvent permits Submitted, LlmReviewed, RulesChecked, DecisionMade {}

    /** seq=1 交易提交——风控任务的起点（正文 §2.1 生命周期事件 TaskCreated 的业务化） */
    record Submitted(String taskId, String merchant, long amountCents) implements RiskEvent {}

    /** seq=2 LLM 审核完成——执行事件必须带 token 计量（正文 §2.1 可观测事件），成本对账全靠它 */
    record LlmReviewed(String taskId, int promptTokens, int completionTokens) implements RiskEvent {}

    /** seq=3 规则引擎检查完成——工具事件的产物 */
    record RulesChecked(String taskId, String rule, boolean pass) implements RiskEvent {}

    /** seq=4 终审决策——终态事件 */
    record DecisionMade(String taskId, String outcome, String reason) implements RiskEvent {}

    /**
     * 回放累积出的状态（正文 §3.2 TaskState 的最小版）。
     * 它只是"现在的样子"，不承载任何历史——历史全在事件账本里，这是两种存储的本质分界。
     */
    record RiskState(String status, int tokenTotal) {
        static final RiskState INITIAL = new RiskState("NEW", 0);
    }

    public static void main(String[] args) {
        // 事件账本：append-only，只有追加没有 UPDATE（正文 §3.1 下图的存储形态）
        List<RiskEvent> ledger = new ArrayList<>();
        ledger.add(new Submitted("T-1001", "商户A", 480000));
        ledger.add(new LlmReviewed("T-1001", 120, 85));
        ledger.add(new RulesChecked("T-1001", "大额阈值", false));
        ledger.add(new DecisionMade("T-1001", "APPROVED", "人工复核通过"));

        System.out.println("== 视角一：覆盖式存储（正文 §3.1 上图）==");
        System.out.println("tasks 表：taskId=T-1001, status=APPROVED");
        System.out.println("  ← 监管问\"为什么放行\"：表里没有答案，历史蒸发");

        System.out.println();
        System.out.println("== 视角二：事件账本回放（正文 §3.2 reconstruct + apply）==");
        RiskState state = RiskState.INITIAL;
        for (int i = 0; i < ledger.size(); i++) {
            state = apply(state, ledger.get(i));
            System.out.printf("  seq=%d %-13s → status=%-13s tokenTotal=%d%n",
                    i + 1, ledger.get(i).getClass().getSimpleName(), state.status(), state.tokenTotal());
        }

        System.out.println();
        System.out.println("== 审计出口（监管与成本对账要的三样，全从账本算出）==");
        System.out.println("  当前状态（随时可重算）：" + state.status());
        System.out.println("  Token 消耗：205 tok（来自 LlmReviewed 事件，不是事后统计）");
        System.out.println("  决策链条：提交 4800 元 → LLM 审核 205 tok → 大额阈值不通过转人工 → 人工复核放行");
    }

    /**
     * 正文 §3.2 apply 的风控特化：一条事件一个状态迁移。
     * switch 对 sealed 事件族穷尽匹配——新增事件类型时编译器强制补分支，漏不掉。
     */
    private static RiskState apply(RiskState s, RiskEvent e) {
        return switch (e) {
            case Submitted t   -> new RiskState("REVIEWING", s.tokenTotal());
            case LlmReviewed l -> new RiskState("REVIEWING", s.tokenTotal() + l.promptTokens() + l.completionTokens());
            case RulesChecked r -> new RiskState(r.pass() ? "REVIEWING" : "MANUAL_REVIEW", s.tokenTotal());
            case DecisionMade d -> new RiskState(d.outcome(), s.tokenTotal());
        };
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test111.Scene01AuditReplay
```

预期输出（原文）：

```
== 视角一：覆盖式存储（正文 §3.1 上图）==
tasks 表：taskId=T-1001, status=APPROVED
  ← 监管问"为什么放行"：表里没有答案，历史蒸发

== 视角二：事件账本回放（正文 §3.2 reconstruct + apply）==
  seq=1 Submitted     → status=REVIEWING     tokenTotal=0
  seq=2 LlmReviewed   → status=REVIEWING     tokenTotal=205
  seq=3 RulesChecked  → status=MANUAL_REVIEW tokenTotal=205
  seq=4 DecisionMade  → status=APPROVED      tokenTotal=205

== 审计出口（监管与成本对账要的三样，全从账本算出）==
  当前状态（随时可重算）：APPROVED
  Token 消耗：205 tok（来自 LlmReviewed 事件，不是事后统计）
  决策链条：提交 4800 元 → LLM 审核 205 tok → 大额阈值不通过转人工 → 人工复核放行
```

对照两段输出就是事件溯源的全部卖点：视角一里监管问"为什么放行"、表里没有答案；视角二里同一问题逐 seq 可回放——**状态可重算、历史天然完整**。一行失败排查：报"找不到或无法加载主类" → 检查 `-Dexec.mainClass=` 后的 `test.test111.` 包根是否逐字一致。

**场景二：电商大促·下单链 Saga 补偿——第三方挂了，前两步的副作用必须撤**（确定性·实跑）

- **业务现场**：大促下单 = 扣库存 → 扣优惠券 → 建物流单，三个服务各自部署；第三方物流超时是大促常态。
- **痛点**：物流单建不成，前两步的副作用必须撤——2PC/TCC 对组织边界外的服务都做不了（§4.4）；手工写撤销逻辑，漏一环就是资金事故。
- **落点**：§4.2 编排式 Saga（正向推进、失败短路）+ §4.3 逆序补偿（后完成的先撤）+ 补偿失败告警人工介入兜底。先看第一单的完整时序——失败发生在步骤 3，补偿从步骤 2 倒着走：

```mermaid
sequenceDiagram
    participant O as Saga 编排器
    participant S as 库存服务
    participant C as 优惠券服务
    participant L as 物流服务（第三方）

    O->>S: 步骤 1：扣库存 3 件
    S-->>O: 成功（剩余 97 件）
    O->>C: 步骤 2：核销券 C-9001
    C-->>O: 成功
    O->>L: 步骤 3：创建物流单
    L-->>O: 超时失败（第三方不可用）
    Note over O,L: 正向链断在步骤 3——2PC/TCC 对第三方都做不了（§4.4）
    O->>C: 补偿 2：撤销券 C-9001（逆序）
    C-->>O: 已回补
    O->>S: 补偿 1：回补库存 3 件（逆序）
    S-->>O: 剩余恢复 100 件
    Note over O,S: Saga 终态 COMPENSATED——三服务对账后一致（最终一致）
```

图上读出的关键纪律：补偿是**逆序**的——先撤券再补库存（后完成的先撤）；把这个顺序写反的 Saga 比不补偿更危险。

`src/main/java/test/test111/Scene02OrderSaga.java`（全文）：

```java
// src/main/java/test/test111/Scene02OrderSaga.java —— 场景二：电商下单Saga补偿（自包含，照抄即用）
package test.test111;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 场景二：电商大促·下单链路 Saga 补偿（正文 §4.2 编排式 + §4.3 逆序补偿 + 补偿失败人工兜底）
 *
 * 业务现场：大促下单 = 扣库存 → 扣优惠券 → 建物流单，三个服务各自部署；
 * 第三个服务挂了，前两步的副作用必须撤掉——2PC/TCC 在外部服务上都做不了（正文 §4.4），
 * 编排式 Saga（正向推进 + 逆序补偿）是唯一现实解。
 */
public class Scene02OrderSaga {

    /**
     * 一个 Saga 步骤 = 正向动作 + 补偿动作成对出现（正文 §4.4：
     * Saga 对每个参与方的全部要求就这两样，多一样都是奢求）。
     * 用 Runnable 而不是接口+实现类：补偿动作和正向动作是同一业务的两面，放一起才不会改一处漏一处。
     */
    record SagaStep(String name, Runnable action, Runnable compensation) {}

    public static void main(String[] args) {
        // 两单对照：第一单补偿全部成功（Saga 自己能救回来），
        // 第二单连补偿都失败（只能人工介入）——Saga 方案的完整能力边界就是这两档
        order("S-20261114-0001", false, false);   // 第一单：物流超时，补偿全部成功
        System.out.println();
        order("S-20261114-0002", true, true);     // 第二单：补偿自己也失败 → 告警人工介入
    }

    /**
     * 一单的完整 Saga 生命周期。
     * @param couponBroken    券服务是否故障（第二单的断点提前到步骤 2）
     * @param stockCompBroken 库存补偿是否也故障（演示 §4.3 的人工介入兜底）
     */
    private static void order(String sagaId, boolean couponBroken, boolean stockCompBroken) {
        System.out.println("== 订单 " + sagaId + "：扣库存 → 扣优惠券 → 建物流单 ==");
        int[] stock = {100};                       // 数组当可变盒子：lambda 里要改它
        List<String> usedCoupons = new ArrayList<>();   // 已核销的券——补偿时回补
        List<SagaStep> completed = new ArrayList<>();   // 已完成的步骤——逆序补偿按它倒着走（§4.3）

        // 三步的正向/补偿定义：补偿不是"删记录"而是"反向业务动作"（撤销券 ≠ 删核销流水——
        // 券要回到可用状态、库存要回到可售数量，对账口径才能闭合）。
        // 正向抛异常 = 本步失败；补偿抛异常 = Saga 救不回来（下面的兜底分支接住它）
        SagaStep reserveStock = new SagaStep("扣库存",
                () -> {
                    stock[0] -= 3;
                    System.out.println("  步骤 1 扣库存       → 成功（剩余 " + stock[0] + " 件）");
                },
                () -> {
                    if (stockCompBroken) throw new IllegalStateException("库存服务连接超时");
                    stock[0] += 3;
                    System.out.println("  补偿 1 回补库存     → 成功（剩余恢复 " + stock[0] + " 件）");
                });
        SagaStep useCoupon = new SagaStep("扣优惠券",
                () -> {
                    if (couponBroken) throw new IllegalStateException("券服务返回：券已过期");
                    usedCoupons.add("C-9001");
                    System.out.println("  步骤 2 扣优惠券     → 成功（券 C-9001 已核销）");
                },
                () -> {
                    usedCoupons.remove("C-9001");
                    System.out.println("  补偿 2 撤销优惠券   → 成功（券 C-9001 已回补）");
                });
        SagaStep createShipment = new SagaStep("创建物流单",
                () -> {
                    throw new IllegalStateException("物流服务超时");   // 模拟第三方物流不可用
                },
                () -> {});

        // 编排推进：顺序走正向，任何一步失败即转逆序补偿（正文 §4.2 concatMap 短路 + §4.3 compensate）。
        // demo 用 for 循环表达"顺序"；正文 §4.2 用 Flux.concatMap 表达同一件事——
        // 换成响应式只改编排器外壳，每步"正向+补偿"的定义不变
        List<SagaStep> steps = List.of(reserveStock, useCoupon, createShipment);
        boolean failed = false;
        for (SagaStep step : steps) {
            try {
                step.action().run();
                completed.add(step);               // 记进"已完成"账，补偿范围就是它
            } catch (Exception e) {
                failed = true;
                System.out.println("  断在[" + step.name() + "]：" + e.getMessage());
                break;                             // 后续步骤不再执行（§4.2 失败短路）
            }
        }

        if (!failed) {
            System.out.println("  Saga 终态：COMPLETED");
            return;
        }
        // 补偿范围 = 已完成的步骤（§4.3 takeWhile 的等价物：失败那步和它之后的全都不在账上）
        System.out.println("  —— 正向链断裂，开始逆序补偿（§4.3：已完成步骤倒序回滚）——");
        List<SagaStep> rollback = new ArrayList<>(completed);
        Collections.reverse(rollback);             // 逆序：后完成的先撤（依赖先行完成的才成立）
        boolean allCompensated = true;
        for (SagaStep step : rollback) {
            try {
                step.compensation().run();
            } catch (Exception e) {
                // 补偿失败 = Saga 自己也救不回来——这是"最终一致收敛不了"的最后闸门（§4.3）。
                // 生产上这一行对应告警平台 + 人工对账工单，不是 try-catch 吞掉就完事
                allCompensated = false;
                System.out.println("  补偿 1 回补库存     → 失败：" + e.getMessage());
                System.out.println("  ⚠ Saga 补偿失败: " + sagaId + " → 告警值班人工介入（§4.3 最后闸门）");
            }
        }
        System.out.println(allCompensated
                ? "  Saga 终态：COMPENSATED（三个服务对账后一致——最终一致）"
                : "  Saga 终态：NEED_MANUAL（补偿走不完，人工接手对账）");
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test111.Scene02OrderSaga
```

预期输出（原文——两单对照：Saga 自己能救回来 vs 连补偿都失败）：

```
== 订单 S-20261114-0001：扣库存 → 扣优惠券 → 建物流单 ==
  步骤 1 扣库存       → 成功（剩余 97 件）
  步骤 2 扣优惠券     → 成功（券 C-9001 已核销）
  断在[创建物流单]：物流服务超时
  —— 正向链断裂，开始逆序补偿（§4.3：已完成步骤倒序回滚）——
  补偿 2 撤销优惠券   → 成功（券 C-9001 已回补）
  补偿 1 回补库存     → 成功（剩余恢复 100 件）
  Saga 终态：COMPENSATED（三个服务对账后一致——最终一致）

== 订单 S-20261114-0002：扣库存 → 扣优惠券 → 建物流单 ==
  步骤 1 扣库存       → 成功（剩余 97 件）
  断在[扣优惠券]：券服务返回：券已过期
  —— 正向链断裂，开始逆序补偿（§4.3：已完成步骤倒序回滚）——
  补偿 1 回补库存     → 失败：库存服务连接超时
  ⚠ Saga 补偿失败: S-20261114-0002 → 告警值班人工介入（§4.3 最后闸门）
  Saga 终态：NEED_MANUAL（补偿走不完，人工接手对账）
```

第二单是 §4.3 最后闸门的活体：补偿本身也失败时，Saga 的能力边界就到了——**告警 + 人工对账**是方案的一部分，不是可选项。一行失败排查：第二单若没有"补偿失败"行 → main 里两个布尔参数必须都传 `true`（券故障 + 库存补偿故障）。

**场景三：数据分析平台·DAG 并行编排——依赖汇合与并行扇出的运行时形态**（确定性·实跑）

- **业务现场**：经营分析报告 = 三路数据源并行拉取（订单 API / 数据库 / 物流 API）→ 合并 → 统计与趋势并行 → 出报告，就是 §5.1 那张任务图。
- **痛点**：串行跑全部等待（demo 里合计 800ms）；同步编排把线程钉死在等待上；依赖先后靠人工排，流程一改全改。
- **落点**：§5.2 编排器骨架的可跑迷你版——`Mono.create` 手工驱动、`Mono.zip` 等依赖汇合、完成即触发后继、收口计数归零即全图完成。

`src/main/java/test/test111/Scene03ReportDag.java`（全文）：

```java
// src/main/java/test/test111/Scene03ReportDag.java —— 场景三：DAG并行编排（唯一用Reactor的场景）（自包含，照抄即用）
package test.test111;

import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 场景三：数据分析平台·DAG 并行编排（正文 §5.1 DAG 任务图 + §5.2 executeNode 的迷你版）
 *
 * 业务现场："完整数据分析报告"要拉三个数据源 → 合并 → 并行做统计与趋势 → 出报告。
 * 串行跑要 800ms，DAG 编排只等关键路径 480ms；依赖关系由框架编排，不靠人工排先后。
 * 看点在完成序：三个 fetch 谁快谁先汇合，stats/trend 并行推进——这就是 §5.1 图的运行时形态。
 * 收口看点：sink.success 只在 remaining 归零（report 完成）时触发，那一刻全图才算跑完。
 */
public class Scene03ReportDag {

    /** 任务节点：id + 依赖清单（DAG 边）+ 模拟耗时 + 产出描述（正文 §5.2 TaskNode 的可跑版） */
    record TaskNode(String id, List<String> deps, long costMs, String output) {}

    public static void main(String[] args) {
        // 正文 §5.1 的数据分析 DAG：三个 fetch 并行 → merge 汇合 → stats/trend 并行 → report 收口。
        // 耗时故意拉开梯度（80/140/220、90/160）：完成序有 40ms 以上间隔，输出序才确定可复现
        List<TaskNode> nodes = List.of(
                new TaskNode("fetch-api1", List.of(), 140, "订单 API 数据"),
                new TaskNode("fetch-db",   List.of(),  80, "数据库快照"),
                new TaskNode("fetch-api2", List.of(), 220, "物流 API 数据"),
                new TaskNode("merge",      List.of("fetch-api1", "fetch-db", "fetch-api2"), 60, "合并数据集"),
                new TaskNode("stats",      List.of("merge"), 160, "统计结论"),
                new TaskNode("trend",      List.of("merge"),  90, "趋势预测"),
                new TaskNode("report",     List.of("stats", "trend"), 40, "最终报告"));

        // done：节点 id → 完成信号。后继节点 zip 这些信号实现"等依赖"（§5.2 states Map 的角色）
        ConcurrentHashMap<String, Mono<String>> done = new ConcurrentHashMap<>();
        AtomicInteger remaining = new AtomicInteger(nodes.size());   // 收口计数：归零即全图完成
        // 产出账：synchronizedList——stats/trend 并行完成，append 会来自不同线程
        List<String> outputs = Collections.synchronizedList(new ArrayList<>());

        // Mono.create：手工驱动的编排器（§5.2 Mono.create(sink -> ...) 同款骨架）。
        // sink.success 的时机 = remaining 归零——编排器自己决定"全图何时算完"，不靠外层数 Mono
        String report = Mono.create((MonoSink<String> sink) -> {
            for (TaskNode node : nodes) {
                if (node.deps().isEmpty()) {        // 根节点没有依赖，直接开跑（§5.2 graph.getRoots()）
                    run(node, nodes, done, remaining, outputs, sink);
                }
            }
        }).block();                                  // main 方法里阻塞等全图完成——demo 允许，服务内禁止占 EventLoop

        System.out.println("[全部完成] " + nodes.size() + " 个节点收口，产出：" + report);
    }

    /** §5.2 executeNode 迷你版：等依赖汇合 → 执行 → 登记完成 → 触发后继 */
    private static void run(TaskNode node, List<TaskNode> nodes,
                            ConcurrentHashMap<String, Mono<String>> done,
                            AtomicInteger remaining, List<String> outputs,
                            MonoSink<String> sink) {
        // 依赖的完成信号收成 List——zip 到齐才往下走。两个实测踩坑都在这行附近：
        // ① 3.8.6 的 Iterable 版 zip 必须带结果合并函数（arr -> arr 即原样给出数组；
        //   不能写 Object[]::new——那是"按长度建数组"的构造引用，编译不过）；
        // ② zip 对空 Iterable 永不完成——根节点零依赖必须短路成 Mono.just，否则整图挂死
        List<Mono<String>> deps = node.deps().stream().map(done::get).toList();
        Mono<Object[]> joined = deps.isEmpty()
                ? Mono.just(new Object[0])
                : Mono.zip(deps, arr -> arr);
        joined
                .flatMap(results -> {
                    System.out.println("[启动] " + node.id()
                            + "（依赖 " + node.deps().size() + " 项已汇齐）");
                    // Mono.delay 模拟节点耗时：真实节点 = 一次 LLM 调用或一次工具执行
                    return Mono.delay(Duration.ofMillis(node.costMs())).map(i -> node.output());
                })
                .subscribe(result -> {
                    done.put(node.id(), Mono.just(result));   // 完成信号挂账，后继节点靠它解除等待
                    outputs.add(node.id() + " → " + result);
                    System.out.println("[完成] " + node.id() + " → " + result);
                    // 触发后继：依赖全满足且还没跑过的节点此时开跑（§5.2 allDependenciesMet）。
                    // demo 的耗时梯度保证"最后一个依赖完成时才恰好满足 containsAll"，不会有双启动；
                    // 生产版要给每个节点加"已启动"原子标记防并发重复触发（§5.2 用 states Map 承担）
                    for (TaskNode next : nodes) {
                        if (next.deps().contains(node.id())
                                && done.keySet().containsAll(next.deps())
                                && !done.containsKey(next.id())) {
                            run(next, nodes, done, remaining, outputs, sink);
                        }
                    }
                    if (remaining.decrementAndGet() == 0) {   // 最后一个节点完成 → 整图收口（§5.2 sink.success）。
                        sink.success(result);                 // 收口值 = 最后完成节点的产出（这里是 report）
                    }
                });
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test111.Scene03ReportDag
```

预期输出（原文——注意完成序：fetch-db 最快先完成，但 merge 等齐 3/3 才启动）：

```
[启动] fetch-api1（依赖 0 项已汇齐）
[启动] fetch-db（依赖 0 项已汇齐）
[启动] fetch-api2（依赖 0 项已汇齐）
[完成] fetch-db → 数据库快照
[完成] fetch-api1 → 订单 API 数据
[完成] fetch-api2 → 物流 API 数据
[启动] merge（依赖 3 项已汇齐）
[完成] merge → 合并数据集
[启动] stats（依赖 1 项已汇齐）
[启动] trend（依赖 1 项已汇齐）
[完成] trend → 趋势预测
[完成] stats → 统计结论
[启动] report（依赖 2 项已汇齐）
[完成] report → 最终报告
[全部完成] 7 个节点收口，产出：最终报告
```

输出里藏着 DAG 编排的两个本质：① **并行扇出**——三个 fetch 同时启动、谁快谁先汇合；② **依赖汇合**——merge 等齐 3/3 而不是逐个接力。一行失败排查：整图无输出挂死 → 那正是空依赖 zip 坑（`Mono.zip` 对空 Iterable 永不完成），确认根节点零依赖走了 `deps.isEmpty()` 短路（代码注释"两个实测踩坑"处）。

**场景四：IT 运维·长任务断点恢复——重启后从断点接着跑**（确定性·实跑）

- **业务现场**：夜间巡检 Agent 第 2 轮 LLM 调用进行中赶上发版重启——§7.1 状态机的 Running→WaitingLLM 边走到一半。
- **痛点**：状态放内存随进程蒸发；从头重跑——已花的 165 tok 和 12 台主机扫描全部重来，任务越长、发版越痛。
- **落点**：§7.2 恢复扫描（回放状态 ∈ RUNNING/WAITING_TOOL/WAITING_LLM 即中断）+ §3.2 回放重建——**状态不用迁移，回放即恢复**。

`src/main/java/test/test111/Scene04TaskRecovery.java`（全文）：

```java
// src/main/java/test/test111/Scene04TaskRecovery.java —— 场景四：长任务断点恢复（自包含，照抄即用）
package test.test111;

import java.util.ArrayList;
import java.util.List;

/**
 * 场景四：运维·长任务断点恢复（正文 §7.1 状态机 + §7.2 recoverInterruptedTasks + §3.2 回放重建）
 *
 * 业务现场：夜间巡检 Agent 跑长任务赶上发版重启——从头重跑烧钱烧时间；
 * 事件账本 + 回放让它"从断点接着跑"，且账本不随进程死亡而消失。
 */
public class Scene04TaskRecovery {

    // ===== 巡检任务的事件族（正文 §2.1 生命周期+执行事件的运维特化）=====
    sealed interface TaskEvent permits Created, Started, LlmRoundDone, HostsScanned, LlmRequested, Completed {}

    record Created(String taskId) implements TaskEvent {}

    record Started(String taskId) implements TaskEvent {}

    /** 一轮 LLM 推理完成（带 token 计量——恢复后账能对上，靠的就是每条事件自带计量） */
    record LlmRoundDone(String taskId, int round, int tokens) implements TaskEvent {}

    /** 工具扫描完成：本轮扫了多少台主机 */
    record HostsScanned(String taskId, int hosts) implements TaskEvent {}

    /** LLM 请求已发出——进程若死在这一步，任务停在 WAITING_LLM（正文 §7.1 状态机的中间态） */
    record LlmRequested(String taskId, int round) implements TaskEvent {}

    record Completed(String taskId) implements TaskEvent {}

    /** 回放得到的任务状态（正文 §7.1 状态机的可计算形态——由事件推导，不落"当前值"） */
    record TaskState(String status, int lastRound, int tokenTotal, int hosts) {
        static final TaskState INITIAL = new TaskState("PENDING", 0, 0, 0);
    }

    public static void main(String[] args) {
        String taskId = "T-2001";

        // ===== 重启前：任务跑到第 2 轮 LLM 调用、请求已发出未返回时进程被发版杀掉。
        //      这正是 §7.1 状态机里 Running → WaitingLLM 那条边走到一半的状态 =====
        List<TaskEvent> ledger = new ArrayList<>();
        ledger.add(new Created(taskId));
        ledger.add(new Started(taskId));
        ledger.add(new LlmRoundDone(taskId, 1, 165));
        ledger.add(new HostsScanned(taskId, 12));
        ledger.add(new LlmRequested(taskId, 2));          // ← 中断点（seq=5）
        System.out.println("== 重启前：账本 5 条，回放状态 = " + replay(ledger).status() + "（在等第 2 轮 LLM 响应）==");

        // ===== 模拟重启：新进程、同一份账本。生产里账本 = 数据库事件表（§3.1），
        //      demo 里 = 同一个 List——共同点是"账本的生命周期 > 进程的生命周期" =====
        System.out.println();
        System.out.println("== 模拟重启：新运行时进程，同一份事件账本（§3.1：账本才是真相源）==");
        // 恢复的全部输入只有账本——新进程不需要旧进程交接任何内存状态，
        // 这是"状态放事件里"对发版/扩容/故障恢复的直接回报
        TaskState recovered = replay(ledger);             // §3.2：状态不用迁移，回放即恢复
        System.out.println("恢复扫描（§7.2：回放状态 ∈ RUNNING/WAITING_TOOL/WAITING_LLM 即中断）");
        // 正文 §7.2 还有第二道判据"5 分钟无心跳才恢复"——防刚启动的任务被误判中断；
        // demo 用回放状态单判据演示主链路，心跳判据生产必带
        System.out.println("  发现中断任务 " + taskId + "：status=" + recovered.status()
                + "（第 " + recovered.lastRound() + " 轮请求已发出、响应未回来）");
        // §7.2 resumeTask：按回放状态决定从哪个断点续——WAITING_LLM 就重发 LLM 请求；
        // 已完成的第 1 轮与工具扫描不重跑（哪些完成过，回放状态免费告诉你）
        System.out.println("  → 从断点续跑：重发第 2 轮 LLM 请求（第 1 轮与工具扫描不重放）");

        // ===== 续跑完成：只追加中断点之后的事件，回放即得终态。
        //      没有任何"UPDATE status"式的修补——恢复也是追加事件，账本纪律全程不破 =====
        ledger.add(new LlmRoundDone(taskId, 2, 98));
        ledger.add(new Completed(taskId));
        TaskState done = replay(ledger);
        System.out.println();
        System.out.println("== 续跑完成：账本追加 seq=6/7，最终回放 ==");
        System.out.println("  " + taskId + " status=" + done.status()
                + " tokenTotal=" + done.tokenTotal() + " tok hosts=" + done.hosts());
    }

    /** 正文 §3.2 的运维版：逐事件 apply，switch 对 sealed 事件族穷尽匹配 */
    private static TaskState replay(List<TaskEvent> ledger) {
        TaskState s = TaskState.INITIAL;
        for (TaskEvent e : ledger) {
            s = switch (e) {
                case Created c      -> new TaskState("QUEUED", s.lastRound(), s.tokenTotal(), s.hosts());
                case Started st     -> new TaskState("RUNNING", s.lastRound(), s.tokenTotal(), s.hosts());
                case LlmRoundDone r -> new TaskState("RUNNING", r.round(), s.tokenTotal() + r.tokens(), s.hosts());
                case HostsScanned h -> new TaskState("RUNNING", s.lastRound(), s.tokenTotal(), h.hosts());
                case LlmRequested rq -> new TaskState("WAITING_LLM", rq.round(), s.tokenTotal(), s.hosts());
                case Completed c    -> new TaskState("COMPLETED", s.lastRound(), s.tokenTotal(), s.hosts());
            };
        }
        return s;
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test111.Scene04TaskRecovery
```

预期输出（原文）：

```
== 重启前：账本 5 条，回放状态 = WAITING_LLM（在等第 2 轮 LLM 响应）==

== 模拟重启：新运行时进程，同一份事件账本（§3.1：账本才是真相源）==
恢复扫描（§7.2：回放状态 ∈ RUNNING/WAITING_TOOL/WAITING_LLM 即中断）
  发现中断任务 T-2001：status=WAITING_LLM（第 2 轮请求已发出、响应未回来）
  → 从断点续跑：重发第 2 轮 LLM 请求（第 1 轮与工具扫描不重放）

== 续跑完成：账本追加 seq=6/7，最终回放 ==
  T-2001 status=COMPLETED tokenTotal=263 tok hosts=12
```

恢复的全部输入只有账本——新进程不需要旧进程交接任何内存状态。一行失败排查：回放状态不是 WAITING_LLM → 检查 `LlmRequested` 是否是账本最后一条（中断点必须在 seq 末尾，"请求已发出未返回"才构成中断）。

**场景五：SaaS 多租户·CQRS 投影看板——查询走投影，不回放账本**（确定性·实跑）

- **业务现场**：客户成功团队随时按租户查任务清单；平台底座是事件账本（写侧真相源）。
- **痛点**：账本是追加流，每次查询全量回放是 O(账本总长)，越查越慢——查询形态被存储形态绑架。
- **落点**：§8.1 CQRS——写侧只追加事件，读侧把事件投影成查询友好视图；租户隔离落在投影行的 `tenantId` 字段上，查询侧天然只见本租户的行。

`src/main/java/test/test111/Scene05CqrsProjection.java`（全文）：

```java
// src/main/java/test/test111/Scene05CqrsProjection.java —— 场景五：CQRS投影看板（自包含，照抄即用）
package test.test111;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景五：SaaS 多租户·CQRS 投影看板（正文 §8.1 写模型 + 读模型的最小落地）
 *
 * 业务现场：客户成功团队随时要按租户看任务清单——事件账本是追加流，
 * 每次查询都全量回放会越查越慢；CQRS 用读模型投影把查询摊薄成 O(1)。
 */
public class Scene05CqrsProjection {

    // ===== 写侧事件族（tenantId 是事件公共字段——正文 §2.2 事件结构的租户字段）=====
    sealed interface TaskEvent permits Created, Started, Completed {}

    record Created(String taskId, String tenantId, String title) implements TaskEvent {}

    record Started(String taskId) implements TaskEvent {}

    record Completed(String taskId) implements TaskEvent {}

    /** 读模型：为查询而生的投影行（正文 §8.1 TaskView）——冗余租户/标题，换来免回放查询 */
    record TaskView(String taskId, String tenantId, String title, String status) {}

    public static void main(String[] args) {
        // ===== 写侧：命令进来只追加事件（§8.1 写模型三件事：验证 → 生成事件 → 持久化+发布）。
        //      注意写侧不知道读模型的存在——两边只靠事件契约缝合，这正是"读写分离"的解耦含义 =====
        List<TaskEvent> ledger = new ArrayList<>();
        ledger.add(new Created("T-1", "acme", "月度对账报告"));
        ledger.add(new Created("T-2", "acme", "客服知识库巡检"));
        ledger.add(new Created("T-3", "globex", "合同抽取批处理"));
        ledger.add(new Started("T-1"));
        ledger.add(new Completed("T-3"));
        System.out.println("== 写侧：追加 5 条事件（2 租户 3 任务），账本只进不改 ==");

        // ===== 读侧：投影消费事件 → 查询友好视图（§8.1 TaskProjection.project 的同步版）=====
        // LinkedHashMap：保序读模型——真实投影落到数据库后由 SQL 排序，这里用插入序代替。
        // 投影行的写法是"整体替换"而非字段修补：record 不可变，投影端按事件类型重建行，
        // 语义与正文 §8.1 的 setStatus/setCompletedAt（可变视图）等价
        Map<String, TaskView> views = new LinkedHashMap<>();
        for (TaskEvent e : ledger) {
            // 投影 = 读侧自己的 apply：账本原样不动，视图随事件推进——
            // 同一份事件流，写侧用它保真相，读侧用它养视图（§8.1"事件缝合"两侧）
            switch (e) {
                // 每条事件只改投影行，不碰账本——写侧与读侧的唯一交汇就是这串事件（§8.1）
                case Created c -> views.put(c.taskId(),
                        new TaskView(c.taskId(), c.tenantId(), c.title(), "CREATED"));
                case Started s -> {
                    TaskView old = views.get(s.taskId());
                    views.put(s.taskId(), new TaskView(s.taskId(), old.tenantId(), old.title(), "RUNNING"));
                }
                case Completed c -> {
                    TaskView old = views.get(c.taskId());
                    views.put(c.taskId(), new TaskView(c.taskId(), old.tenantId(), old.title(), "COMPLETED"));
                }
            }
        }

        System.out.println();
        System.out.println("== 读侧看板：查询走投影（O(1) 读现成视图，不回放账本）==");
        // 两次查询都只是读内存里的现成投影行——账本哪怕涨到百万条事件，查询耗时也不变，
        // 这就是 CQRS 把"写入形态"与"查询形态"拆开的全部动机
        printTenant(views, "acme");
        printTenant(views, "globex");
        System.out.println();
        System.out.println("对比：直接回放账本 = 每次查询 O(账本总长)，账本越长越慢；");
        System.out.println("      查投影 = O(1)——写侧多付一份冗余，读侧无限次查询摊薄它。");
    }

    /** 按租户打印任务清单——租户过滤直接落在投影行的 tenantId 字段上（数据隔离前置到投影阶段，
     *  查询侧天然只见本租户的行——多租户读隔离的正解，比查询时再过滤省一道全表扫描） */
    private static void printTenant(Map<String, TaskView> views, String tenantId) {
        System.out.println(tenantId + " 的任务：");
        views.values().stream()
                .filter(v -> v.tenantId().equals(tenantId))
                .forEach(v -> System.out.println("  " + v.taskId() + "  " + v.title() + "  [" + v.status() + "]"));
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test111.Scene05CqrsProjection
```

预期输出（原文）：

```
== 写侧：追加 5 条事件（2 租户 3 任务），账本只进不改 ==

== 读侧看板：查询走投影（O(1) 读现成视图，不回放账本）==
acme 的任务：
  T-1  月度对账报告  [RUNNING]
  T-2  客服知识库巡检  [CREATED]
globex 的任务：
  T-3  合同抽取批处理  [COMPLETED]

对比：直接回放账本 = 每次查询 O(账本总长)，账本越长越慢；
      查投影 = O(1)——写侧多付一份冗余，读侧无限次查询摊薄它。
```

一行失败排查：acme 的 T-1 若不是 RUNNING → 检查 `Started` 事件是否在 `Created` 之后追加（投影按事件到达序推进，序错了视图就错）。

**场景六：运维/内容平台·主动触发的幂等闸与去抖——没人发消息也得动，但不能乱动**（确定性·实跑）

- **业务现场**：每日 9 点自动日报（定时触发）+ CPU 越限自动起分析 Agent（阈值触发）——§9 两类触发源的最低配组合。
- **痛点**：双实例 `@Scheduled` 各跑各的、重启补偿重跑——日报发两遍；指标在阈值上下抖动（79%↔81%）——告警打爆下游（§9 开篇"事故头号新来源"的两种活法）。
- **落点**：§9 纪律 1 幂等闸（触发 ID = 任务 + 周期标识，原子占位）+ 纪律 2 去抖窗口（持续越限才真触发）。生产形态 = Redis SETNX + TTL（§9 最小落地、06 夹正本）；demo 用内存 Set 演示同一原子占位语义。

`src/main/java/test/test111/Scene06TriggerGate.java`（全文）：

```java
// src/main/java/test/test111/Scene06TriggerGate.java —— 场景六：幂等闸+去抖窗口（自包含，照抄即用）
package test.test111;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景六：主动触发·幂等闸 + 去抖窗口（正文 §9 纪律 1/2 的进程内最小落地）
 *
 * 业务现场：没人发消息 Agent 也得动（每日 9 点日报、CPU 越限告警）——
 * 主动触发的难点不在跑起来，在触发纪律：同周期不重复、毛刺不打爆下游。
 * 生产形态 = Redis SETNX + TTL（正文 §9 最小落地，正本见教程 06 夹）；
 * demo 用 ConcurrentHashMap.newKeySet() 演示同一原子占位语义。
 */
public class Scene06TriggerGate {

    public static void main(String[] args) {
        idempotentGate();
        System.out.println();
        debounceWindow();
    }

    /**
     * 纪律 1：幂等闸——触发 ID = 任务 + 周期标识，原子占位，占位成功才投递。
     * 双实例竞争、重启补偿重跑、人工重放，全都撞在同一把闸上。
     */
    private static void idempotentGate() {
        // 内存闸没有 TTL：生产必须换 Redis SET NX + TTL（25h，>周期且<重放窗口，正文 §9）——
        // demo 单进程跑完即弃，语义演示够了
        Set<String> gate = ConcurrentHashMap.newKeySet();
        System.out.println("== A. 幂等闸：触发 ID = 任务 + 周期（§9 纪律 1）==");
        tryFire(gate, "daily-report:2026-11-14", "实例 A 09:00 首次触发");
        tryFire(gate, "daily-report:2026-11-14", "实例 B 09:00 同时触发（双实例竞争）");
        tryFire(gate, "daily-report:2026-11-14", "09:05 重启补偿重跑");
        tryFire(gate, "daily-report:2026-11-15", "次日 09:00 新周期");
    }

    /** add = 原子占位：同一触发 ID 全局只有一个线程能成功（SETNX 的内存等价物） */
    private static void tryFire(Set<String> gate, String triggerId, String who) {
        if (gate.add(triggerId)) {
            System.out.println("  " + who + "：" + triggerId + " → 占位成功 → 投递 Agent");
        } else {
            System.out.println("  " + who + "：" + triggerId + " → 占位失败 → 丢弃（本周期已跑）");
        }
    }

    /**
     * 纪律 2：去抖窗口——进入越限状态后持续越限 N 个采样才算真触发，
     * 窗口内的反复穿越合并为一次。窗口取值 > 最宽毛刺、< 业务可接受延迟（正文 §9）。
     */
    private static void debounceWindow() {
        int threshold = 80;    // 阈值 80%
        int window = 3;        // 连续 3 个采样越限才真触发
        int streak = 0;        // 当前连续越限计数
        boolean fired = false; // 本周期是否已触发过（触发后锁存，避免越限期内反复触发）
        int crossings = 0;     // 统计"穿越阈值"的采样数——对照最终触发次数
        System.out.println("== B. 去抖窗口：阈值 " + threshold + "%，连续 " + window + " 个采样越限才触发（§9 纪律 2）==");
        // 采样序列带毛刺：79→81→79 是"在阈值上下抖动"，82 起才是真过载
        int[] samples = {79, 81, 79, 82, 83, 84, 85};
        for (int cpu : samples) {
            if (cpu >= threshold) {
                crossings++;
                streak++;
                if (streak >= window && !fired) {
                    fired = true;
                    System.out.println("  CPU=" + cpu + "% 越限 x" + streak + " → 真触发（投递告警事件）");
                } else if (!fired) {
                    System.out.println("  CPU=" + cpu + "% 越限 x" + streak + " → 窗口内，暂不触发");
                } else {
                    System.out.println("  CPU=" + cpu + "% 越限 x" + streak + " → 本周期已触发，不重复");
                }
            } else {
                streak = 0;    // 回落清零：毛刺（81 又回 79）就这样被合并掉
                System.out.println("  CPU=" + cpu + "% 回落 → 计数清零（毛刺合并）");
            }
        }
        System.out.println("去抖效果：7 次采样穿越阈值 " + crossings + " 次，只触发 1 次告警");
    }
}
```

✅ **跑一下**：

```bash
mvn compile exec:java -Dexec.mainClass=test.test111.Scene06TriggerGate
```

预期输出（原文）：

```
== A. 幂等闸：触发 ID = 任务 + 周期（§9 纪律 1）==
  实例 A 09:00 首次触发：daily-report:2026-11-14 → 占位成功 → 投递 Agent
  实例 B 09:00 同时触发（双实例竞争）：daily-report:2026-11-14 → 占位失败 → 丢弃（本周期已跑）
  09:05 重启补偿重跑：daily-report:2026-11-14 → 占位失败 → 丢弃（本周期已跑）
  次日 09:00 新周期：daily-report:2026-11-15 → 占位成功 → 投递 Agent

== B. 去抖窗口：阈值 80%，连续 3 个采样越限才触发（§9 纪律 2）==
  CPU=79% 回落 → 计数清零（毛刺合并）
  CPU=81% 越限 x1 → 窗口内，暂不触发
  CPU=79% 回落 → 计数清零（毛刺合并）
  CPU=82% 越限 x1 → 窗口内，暂不触发
  CPU=83% 越限 x2 → 窗口内，暂不触发
  CPU=84% 越限 x3 → 真触发（投递告警事件）
  CPU=85% 越限 x4 → 本周期已触发，不重复
去抖效果：7 次采样穿越阈值 5 次，只触发 1 次告警
```

A 段四次触发尝试只有两次投递——**同一周期永远只跑一次**；B 段 5 次穿越阈值只触发 1 次——**毛刺全部合并**。一行失败排查：次日新周期也被丢弃 → 触发 ID 没带周期标识（日期变了闸才换，`daily-report:2026-11-15` 是一把新闸）。

❓ **一问自查**：场景二（Saga 补偿）和场景四（断点恢复）都依赖"每步记账"，它们的账本可以是同一份吗？（可以，而且最好是同一份——同一任务的事件账本既是恢复的原料（§7.2 回放重建），也是补偿范围清单（§4.3"已完成步骤"）的来源；差别只在消费方式：恢复按序回放重建状态，补偿只取已完成子清单倒序回放。所以工程次序是**事件账本先落地，Saga 与恢复都长在它上面**——这正是 §11 总结把"Event Sourcing 提供完整审计"列为第二支柱的原因。）


## 11. 总结

事件驱动架构是复杂 Agent 系统的**核心架构选择**：

1. **事件驱动解耦**——Agent 之间通过事件通信，无直接依赖。
2. **Event Sourcing 提供完整审计**——所有状态变更可追溯。
3. **Saga 管理多 Agent 协作**——分布式事务 + 补偿机制。
4. **DAG 编排并行任务**——拓扑排序 + 并行执行 + 依赖等待。
5. **Kafka 是生产级选择**——高吞吐、持久化、分区有序。
6. **CQRS 优化读写**——写用 Event Store，读用投影视图。
7. **长耗时任务需要恢复机制**——重启后从中断点继续。

事件驱动架构的代价是**复杂度增加**——调试困难、最终一致性、需要幂等处理。但对于多 Agent 协作、长耗时任务、高吞吐场景，这是值得的权衡。

### 合上书自测

1. Agent 场景里 2PC 和 TCC 为什么先天不成立？判据落在哪个前提上（组织边界外的副作用做不了什么）？
2. Event Sourcing 下"当前状态"怎么得到？Snapshot 优化把回放成本从多少降到多少量级？
3. `agent.events` 主题的 Partition 键为什么用 taskId 而不是 agentId？换成 agentId 会破坏什么？
4. 编排式 Saga 的补偿失败兜底是什么？为什么说它是"最终一致收敛不了时的最后闸门"？
5. 三重交付物之外，事件驱动架构自己引入的复杂度代价有哪三项？

**返回阅读路径**：上一篇 [教程 11-企业级架构主干/01-微服务拆分与Agent部署]；下一篇 [教程 11-企业级架构主干/03-全链路可观测性]。编排模式深水区 → [教程 15-架构师进阶/09-Agent工作流编排]；投递语义与 Outbox 正本 → [教程 07-Kafka事件骨干/03-投递语义与事务]。

---

**变更史**：2026-11-14 新增 §10 企业级应用场景（test111 六场景全部确定性实跑：§10.1 速查表 15 行 + §10.2 六场景〔金融审计回放 / 电商 Saga 补偿（含补偿时序图） / DAG 并行编排 / 长任务断点恢复 / CQRS 投影看板 / 幂等闸+去抖窗口〕——/tmp/test111 纯 Java main 工程 `mvn compile exec:java` 实跑，stdout 原文逐字入文，代码块与盘上文件程序化逐字节 diff 一致，零 LLM 实跑、零 Kafka/Redis 实连）；原 §10 总结顺移 §11，篇内无 §10 自引、夹内与全库对本篇的 § 锚全部落在 §1-§9 或篇级，零改挂。顺带铁律 0 修正两处照抄必炸缺陷：① §5.2 `Mono.zip(deps)`——reactor-core 3.8.6 无单参 zip(List) 重载（Iterable 版必须带结果合并函数，且对空 Iterable 永不完成、根节点零依赖要先短路，实测挂死取证）；② §4.3 `sorted(Comparator.reverseOrder())`——要求元素实现 Comparable，普通 record SagaStep 编译不过，改 `Collections.reverse` 反转完成序（顺带实证：`Stream.toList()` 不可变，reverse 前必须包一层 `new ArrayList<>`；`Object[]::new` 是数组构造引用（IntFunction），不能当 `Function<Object[],R>` 用）。
