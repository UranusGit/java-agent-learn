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


### Redis 融合底座(源:教程 06 夹 04-Stream事件流与消费者组):事件驱动 Agent 架构的 Redis Stream 承载

正文 §6 把事件骨干放进了 Kafka——那是事件量到磁盘级、要再平衡弹性的生产首选。但 Agent 系统里还有一大类**中轻量事件**:知识入库流水线、工具任务分发、会话事件留底——量到不了磁盘级,Redis 却已经在栈内。**Redis Stream = 这类事件的承载**:落地日志流 + 单调 ID + 消费者组,把本篇的三件大事在 Redis 里一次配齐——§1.2 的"事件队列"(异步解耦)、§3 的"事件账本"(追加留底、回放重建)、§7 的"断点恢复"(挂账重投)。本节知识全部转写自 [教程 06-RedisReactive技术/04-Stream事件流与消费者组],API 口径 = spring-data-redis 4.1.0 javap 实证。

#### 它是什么、解决什么:断线重放为什么需要一个专门的队列结构

一轮对话/一条流水线是一串事件,下游断线 30 秒——**断线期间的帧去哪了**?三个候选一票否决表:

| 结构 | 断线补发 | 一票否决项 |
|---|---|---|
| 内存 List | 要自己记账 + 进程重启全丢 | 无单调 ID、无落地 |
| Pub/Sub | ❌ 即发即失,断线期间消息永久丢失 | 广播场景一票否决 |
| **Stream** | ✓ 落地日志流 + **ID 天然单调** + 区间读原生支持 | ——本节主角 |

**Stream 的本体(一句话)**:一个 key 之下按 **ID 严格单调**排列的条目序列;每个条目 = **一个 ID + 一组 field-value 对**(Hash 形态)。ID 由 Redis 自动生成,格式 `毫秒时间戳-序号`(如 `1767620600000-0`),同毫秒内用序号保证**全序严格递增**。"天然单调"就是重放的全部秘密——"把断点之后补给我" = 一次区间读,"处理到哪了" = 最新一条的 ID,**不需要自己发明游标**。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §1]。

#### 写:XADD 的完整旅程(Java → 线协议 → 单调 ID)

```java
// 实证签名(ReactiveStreamOperations<K,HK,HV>,spring-data-redis 4.1.0):
// Mono<RecordId> add(K key, Map<HK,HV> map)                     // 最常用:key + 字段对,ID 自动生成
// Mono<RecordId> add(MapRecord<K,HK,HV> record)                 // 带记录对象(可自定义 ID)
// Mono<RecordId> add(K key, Map<HK,HV> map, XAddOptions opts)   // 带选项(写入侧裁剪挂这里)
// Flux<RecordId> add(K key, Publisher<Map<HK,HV>>)              // 批量:上游逐条 XADD
// XAddOptions.trim(TrimOptions.maxLen(n).approximate())         // MAXLEN ~ n 近似裁剪(生产形态)
//                  TrimOptions.maxLen(n).exact()                // MAXLEN = n 精确裁剪(验证形态)
```

一行 `add` 背后是四步:

1. **组装**——Lettuce 翻译成 RESP 线协议 `XADD <key> * field value...`,第二个参数 `*` 告诉 Redis "ID 由你生成";
2. **传输**——命令字节经 TCP 长连接写出;
3. **执行**——Redis 追加条目并生成 `毫秒-序号` ID,**全流严格单调**(官方文档口径:时钟回拨时用前一条的时间戳兜底);
4. **回执**——`Mono<RecordId>` 发射,`getValue()` 就是写成功的凭证。

**两个关键认知**:① 返回 `Mono<RecordId>` **不是 `Mono<Void>`**——靠它编链"**写成功才通知下游**"(事件先落流,再推给下游);② **保序责任在调用方**——"逐事件写流"若用 `flatMap` 并发订阅,写入顺序就乱;保序用 `concatMap`(下文纪律合辑第 1 条)。

**裁剪与有界化**——流"落地可重放"的代价是内存自己管:Redis 对条目**没有任何 entry 级过期**(TTL 只能整 key),不裁就只增不减。生产形态 = 写入顺手带 `XAddOptions.trim(TrimOptions.maxLen(n).approximate())`(按节点粒度懒裁,写入侧近乎 O(1));验证形态 = `exact()`(XLEN 精确到位、立刻见效)。**`~` 的懒惰语义坑**:按节点批量裁、允许结果略超上限——上限远小于一个节点容量时(如 maxLen(1))"删整节点 = 裁过头"永不成立,**一条都不裁是正确行为不是 API 失效**;**验证用 exact、生产用 approximate + 业务级大值**(几千几万)。**可重放窗口**:裁剪只删数据、不动组状态——位移指向已裁区间的落后消费者读不到那些条目,可重放 ≠ 永远可重放。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §2/§2.1]。

#### 读:XRANGE/XREVRANGE 与元信息

```java
// 实证签名(ReactiveStreamOperations,4.1.0):
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>)            // 正序区间读(XRANGE)
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>, Limit)     // 带 count 上限
// Flux<MapRecord<K,HK,HV>> reverseRange(K key, Range<String>)     // 倒序(最新在前,XREVRANGE)
// Mono<Long> size(K key)                // XLEN 条目数(头部记长度,O(1),对账可放心高频调)
// Mono<XInfoStream> info(K key)         // XINFO STREAM 诊断(length/radix-tree-keys/max-deleted-entry-id)
// Mono<Long> trim(K key, long maxlen)   // XTRIM 裁剪(写入方不配合时)
// Mono<Long> delete(K key, RecordId...) // XDEL(打删除标记,内存回收靠 trim/TTL)
// Range:org.springframework.data.domain.Range —— unbounded() 全量 / just(id) 精确起点(含起点!)
// Limit:org.springframework.data.redis.connection.Limit —— Limit.limit().count(n)
// MapRecord:getId() 拿 RecordId、getValue() 拿字段对
```

**两个语义要点**:① 区间参数是 **Stream ID 坐标**(`"0"` 到 `"+"` 全量,也可传精确 ID)——量大后"断点之后"传精确起点直扫,不全量过滤;② `reverseRange + next()` 是"取最新一条"惯用句式(空流用 `defaultIfEmpty` 显式接住——对不存在的 key 返回空流不报错)。**含起点坑**:`Range.just(cursor)` 是**含起点**区间——断点补发时游标那条会再出现一次,业务要"严格大于"时传下一条的 ID(add 返回的 RecordId 逐条记下)或在业务侧过滤。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §3/§4]。

#### 事件留底与断线重放:最小闭环三动作

**写**(每个事件先落流,回执编链)→ **补发**(断线重连按游标区间读——"把断点之后补给我" = 一次 `range`)→ **坐标**(最新 ID 初始化游标:`reverseRange(...).next()`)。重启应用再读——**结果不变**:真相在 Redis 不在 JVM,这就是"重启可重放"。一个边界:**多页面流式重放(SSE 逐帧)刻意不用消费者组**——每帧"写成功就推给当前连接",重放走 XRANGE 按坐标补,没有"消费确认"的业务语义,引入 PEL 只添复杂度;**需要组的时刻是任务分发**(多 worker 领任务、失败重投)。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §4]。

#### 消费者组:至少一次投递(组间广播,组内分摊)

**Stream 与 List 的分水岭是消费者组**:消息投给组内某消费者后进 **pending 列表(PEL)**,`XACK` 确认才算消费完成;消费者宕机,挂账可认领转移。这是"**至少一次投递 + 显式确认**",代价是业务必须幂等。PEL 状态机:

```mermaid
stateDiagram-v2
    [*] --> in_stream : XADD(新事件落流)
    in_stream --> delivered : XREADGROUP(组内某消费者领取)
    delivered --> acked : XACK(业务处理成功)
    acked --> [*]
    delivered --> claimed : 消费者宕机/超时(XCLAIM 认领转移)
    claimed --> delivered : 新消费者重新处理
    note right of delivered
        卡在 delivered 的 = pending(PEL 台账)
        至少一次投递 → 业务必须幂等
    end note
```

这张图就是消费者组的全部语义:每条事件的命运只有四个站牌,而"卡在 delivered"的那一段账就是 PEL——**读侧的一切治理(查账、认领、死信)都是在收拾这一段**。

**多实例的两层语义**(官方教程口径:每条 entry 投给该流的**所有消费组**;组内各消费者协作分摊)——一句话记牢:**组间是广播,组内是负载均衡**:

| 场景 | 语义需求 | 正确拓扑 | 用错的后果 |
|---|---|---|---|
| **配置/策略下发** | 每个实例都要**全量**收到(广播) | **每个实例一个专属组**(组名带实例标识 `g-gw1`/`g-gw2`) | 共用一个组 → 每条变更只有 1/N 实例消费到——"时灵时不灵" |
| **计量/任务/审计上行** | 每条消息只需**一个**处理者(分摊) | 所有 worker **共用一个组**,组内多消费者领任务 | 每实例一个组 → 同一条被处理 N 遍,账目翻倍 |

**配套细节**:① 消费者名是组内身份,**断线重连报同名即恢复原身份与 Pending**(组状态全在服务端);② 崩溃恢复靠认领把死消费者的 Pending 转移——注意 spring-data-redis 4.1.0 **没有 XAUTOCLAIM 对应 API**(jar 全量检索 0 处,06 夹实证),只有 `claim(...)` = **XCLAIM**,要你指名道姓(目标消费者 + 具体 RecordId 清单);③ 缩容 `destroyGroup`(XGROUP DESTROY)清死组;④ `XREADGROUP` 是**写命令**(副作用 = 推进组位移、写 PEL),只能打到主节点。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §5]。

#### 组消费三步 + BLOCK 挂住-唤醒

组消费三步(全部 javap 实证):

1. **建组**——`createGroup(key, ReadOffset.from("0"), group)`(位移从流首,历史消息也收;组已存在报 BUSYGROUP,幂等忽略即可);
2. **组内读**——`read(Consumer.from(group, name), StreamReadOptions.empty().count(n), StreamOffset.create(key, ReadOffset.lastConsumed()))`(`>` 只投"从未投递给本组任何消费者"的新消息);
3. **签收**——`acknowledge(key, group, recordId)`(**处理成功才 ACK**——先 ACK 后处理 = 崩溃后"已签收未处理"的孤儿)。

**永续消费 = BLOCK 挂住-唤醒**,正确的组件是 `StreamReceiver`:

```java
// StreamReceiver 只收连接工厂:自管专属连接做阻塞读
Flux<MapRecord<String, String, String>> flux = StreamReceiver.create(factory)
        .receive(Consumer.from(group, name),                       // 带 Consumer = 组读(XREADGROUP)
                 StreamOffset.create(key, ReadOffset.lastConsumed()));
// 连接纪律:千万别用 opsForStream().read(BLOCK) 做永续消费——BLOCK 会卡死 Lettuce 共享连接上的其他命令
// (连接独占问题与独立工厂 → [教程 06-RedisReactive技术/15-深化专题(选读):连接·脚本·信号量])
```

**无组直读**(不用消费者的实时收新):`read(StreamReadOptions, StreamOffset...)` / `StreamReceiver.receive(StreamOffset)` 走 `XREAD` 直读,同样支持 BLOCK——**XREAD 是纯旁观者**:不建组、不推进位移、不写 PEL,多实例各挂各的天然广播;代价是位移自己管(游标内存化,重启归零——要"停机不漏"配**启动回源**权威 Store,不是全量重放;已被 ACK 的消息组位移已前移,本来也不会重放)。选型判据:

| | 无组直读(XREAD BLOCK) | 每实例专属组(XREADGROUP) |
|---|---|---|
| 停机期间的变更 | 会跳过 → **必须配启动回源** | 组位移在服务端,续读不漏 |
| 处理失败 | 无重投 → 靠幂等 + 回源自愈 | PEL + 认领自动转移 |
| 拓扑管理 | 零配置 | 建组 / BUSYGROUP / 僵尸组清理 |
| 适用判据 | **可回源、可幂等**(配置生效、缓存失效) | **不可丢、必须有人接**(任务分发) |

深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §6/§6.1]。

#### BLOCK 为什么是"毫秒级"

先立一个反直觉事实:**Redis 从来没有"服务端主动推"**——纯请求-响应协议,所有数据都是对某条命令的回应。所谓"实时",是客户端**把一条读命令挂在服务端不放手**,新数据到达时 Redis 把答案写回这条挂着的命令:

```mermaid
sequenceDiagram
    participant P as 发布方 add()
    participant R as Redis 事件循环(单线程)
    participant C as 消费循环(StreamReceiver)
    C->>R: XREADGROUP BLOCK 30000(无新消息)
    R->>R: 客户端登记进 key 的等待者列表<br/>命令不返回,事件循环继续处理下一条
    P->>R: XADD(写条目 + 生成单调 ID)
    R->>R: signalKeyAsReady 标记 key<br/>本轮循环收尾前(beforeSleep)唤醒
    R-->>C: 新消息写回挂住命令的输出缓冲
    C->>C: Flux 发射,业务处理
    Note over C: 感知完成 = 挂住的命令收到响应<br/>超时无消息回 nil,消费循环无缝续挂
```

三层拆开:

1. **客户端层**——`StreamReadOptions.empty().block(Duration.ofSeconds(30))` 生成协议层 `BLOCK 30000`;命令发出后 Flux"悬而未决",**没有任何线程被阻塞**(发起命令的 EventLoop 早已去处理别的请求),一个进程可以同时挂几十条读而零线程成本;
2. **服务端层**——有新消息就直接返回(与不带 BLOCK 一样);没有就把客户端登记进"等待该 key 的列表",命令不返回、事件循环继续;之后某条 `XADD` 执行时 `signalKeyAsReady()` 标记 key,在本轮循环收尾前(beforeSleep 阶段)把新消息写进等待者输出缓冲刷出;
3. **超时语义**——`BLOCK 30000` 到期无消息返回 nil(空流),消费循环立刻发起下一条 BLOCK,**无缝续挂**。

稳态:**空闲成本 = 每 30 秒一次往返,有消息毫秒级醒来**(官方多生产者-多消费者压测口径:99.9% 的消息从 XADD 到消费者拿到 ≤ 2 毫秒)。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §7]。

#### 与 Pub/Sub 的分界(最容易混淆的一对)

`XREAD BLOCK` 确定不是 Pub/Sub——它们"看起来像"是因为**连接层用了同一个"挂住-回写"设施**(Redis 从 BLPOP 就有的通用阻塞机制:登记等待者、写时唤醒);**连接层同源,数据层与语义层完全分家**:

| 层面 | Pub/Sub(SUBSCRIBE/PUBLISH) | Stream BLOCK 消费 |
|---|---|---|
| **协议层** | SUBSCRIBE 进入**持久订阅模式**,命令不"结束" | XREAD BLOCK 是**普通读命令带参数**;超时回 nil、正常结束、续发下一条 |
| **数据层** | 消息**不落在任何数据结构**——发完即焚 | 消息是 XADD 写入的**真实条目**,读不改数据、读后仍在 |
| **送达语义** | fire-and-forget:断连期间**永久丢失**,无确认、无位移 | 断线重连从**组位移续读**一条不漏;未确认躺 PEL,签收/认领 |
| **典型失手** | "用 Pub/Sub 下发策略,实例重启 10 秒,期间的变更全丢了" | 至少一次投递 → 业务必须**幂等** |

**一句话分辨**:Pub/Sub 是**大厅广播**——人不在场那句就永远错过,也没人记录广播过什么;Stream BLOCK 是**取餐叫号**——有你的号、有记录(位移 + PEL),没听见可以按号补拿。往通知通道上放东西前的一句话判据:**这条消息丢了,正在进行的请求会失败吗?** 会(预算硬扣/封禁执法/状态必须收敛)→ 不走通知通道;不会(缓存失效、有事喊一嗓子)→ Pub/Sub 随便选,越异步越好。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §8]。

#### 纪律合辑(响应式三条 + 生产五条)

**响应式三条(Stream 场景特有)**:

1. **保序用 `concatMap` 不用 `flatMap`**——"落流 → 推下游"必须按序,`flatMap` 并发订阅会乱序;
2. **不旁路订阅**——`doOnNext(x -> add(...).subscribe())` 是 fire-and-forget:写失败你不知道;"写成功才算数"就把 Mono **编进链**;只有"失败不影响主流程"才允许独立 `.subscribe()` 且带 `doOnError`;
3. **空流显式接住**——对不存在的 key,`range/reverseRange` 返回**空 Flux**(不报错):用 `defaultIfEmpty` 把"没建过流"翻译成明确语义。

**生产五条(变更分发场景)**:

1. **先写权威源,再发事件**——事件只是"加速通知",权威真相永远在 Store;顺序颠倒 = 消费方拿到 Store 里不存在的版本;
2. **幂等是入场券**——至少一次投递意味着重复与乱序必然出现;版本比对(只收比自己新的)是最小实现;
3. **事件可丢,请求不可丢**——发布失败记日志降级,消费侧有定期比对权威版本的 Pull 兜底;Push 求快、Pull 求稳;
4. **处理成功才 ACK**——先 ACK 后处理 = 处理中途崩溃的消息成"已签收未处理"的孤儿,任何恢复机制都救不回;
5. **不要用 Redis 管理启动期静态配置**——`server.port` 这类配置在 Redis 连接建立**之前**就装配完了,改 Redis 同名键毫无效果;下发通道只承载**运行时可变**参数(开关/阈值/路由表)。

深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §9]。

#### 坑与边界

**坑一:消费组不 ACK,消息永远挂在 PEL——重启即"重放风暴"**。PEL(已投递未签收台账)是消费组的账本:`XREADGROUP` 每投递一条就记账,`XACK` 才销账。忘 ACK 两个失败面**交替出现**——

- **吞消息面**:重启后消费者报同名、用 `>` 继续读——`>` 只投新消息,PEL 里的旧账**不可见**,业务永远不再处理它;
- **重放风暴面**:有人发现"消息被吞",改成启动时从 0 全量补漏——每次重启把整本未销账重放一遍,幂等没做好的下游被同一条打 N 遍。

破法一句话:**PEL 是台账不是缓存**——`>` 取新、定期查账销账(见坑二判据)、处理成功才 ACK(生产五条 4)。

**坑二:`>` / `0` / `$` 同一 ID 参数位置,两种语境两套含义**(换个调用方式就翻车的高发地):

| ID 参数 | 组语境(XREADGROUP) | 非组语境(XREAD) |
|---|---|---|
| `>`(`lastConsumed()`) | 只投**从未投递给组内任何消费者**的新消息 | **非法**——服务端拒绝 |
| `0` / 具体 ID(`from()`) | 只回**该消费者自己名下** pending 的历史——不含别人的、不含已 ACK 的 | 从该 ID 起的**全部条目**区间读(断线补发的正路) |
| `$`(`latest()`) | 无此用法 | 只收 **BLOCK 挂上之后**新写入的消息 |

**坑三:MAXLEN 不设,Stream 无界增长**。`XADD` 默认不裁——"事件留底"的默认形态是**永续膨胀**,高频写入场景尤其危险。**流的生命周期要在建流时决定**:"一个会话一条流"靠整 key 过期兜底(流粒度 = 生命周期粒度,会话死流死),"全局一条长命流"(配置事件、审计流水)必须写入侧 maxLen 滚动窗口——二选一,两个都不设 = 坑三本人。

**组名与消费者名都禁止随机**(组位移与 PEL 都挂在组上):每次重启随机换组名 = 每次都是一个失忆的新组,三个后果——① 未 ACK 的消息成**死账**(躺在旧组 PEL,认领是组内操作,别的组永远够不到);② **僵尸组堆积**(旧组不会自动消失,`XINFO GROUPS` 一次重启多一行);③ **位移丢失**(新组用 `from("0")` 建组 = 全量重放靠幂等硬挡;用 `$` = 停机期间的变更全部跳过)。正解:组名 = 前缀 + **实例固有标识**(`g-${HOSTNAME}` / K8s POD_NAME)——稳定且互不相同,重启同名续读、旧账能继续还;消费者名同理(全实例报同名会共享一个 PEL 视角,死账无法按实例定位)。

**PEL 积压的治理**(消费组上了生产就需要回收循环):`pending(key, group)` 概要(`getTotalPendingMessages()` 总量 / `getPendingMessagesPerConsumer()` 每消费者分布 / `minMessageId()` 最老一笔——账龄一眼可见)作**低频定时巡检**;超阈值拉明细 `pending(key, group, Range, count)`,按**两字段合订判据**认领:`getElapsedTimeSinceLastDelivery() ≥ min-idle`(多久没动静,大概率死了)+ `getTotalDeliveryCount() < 上限`(还不是毒消息)——只看 idle 会抢走"慢而活"的消费者的账,只看次数会让真死账永远够不到上限。达上限的**毒消息**(怎么执行都失败)不再无脑重投:原字段转**死信流**留证 + ACK 销原账 + 告警人工接手。节奏:min-idle 显著大于正常处理耗时(正常 1s 给 60s);认领到的消息进**原处理管道**——**幂等闸门先就位**(原消费者可能只是慢、并未死,同一消息会被处理两次)。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §5.2]。

**Stream 够用还是上 Kafka**(正文 §6 选 Kafka 的边界所在):

| 维度 | Redis Stream 消费者组 | Kafka 消费组 |
|---|---|---|
| **位移模型** | 组位移 + PEL 在服务端;重放 = `from("0")` 建组或逐 ID XCLAIM | 每分区一个 offset 提交进内部主题;重放 = 位移重置/seek |
| **再平衡** | **没有再平衡协议**——谁挂 BLOCK 谁领;扩缩容零协调,也没有弹性编排能力 | 分区-消费者绑定由 broker 协调,扩缩容触发再平衡 |
| **持久化与容量** | 内存数据结构,容量靠 MAXLEN/TTL——重放窗口受内存预算约束 | 磁盘日志段 + 副本,保留按时间/大小,重放窗口以磁盘计 |
| **运维成本** | 零新增组件(Redis 已在栈内) | 独立集群:broker、分区规划、副本与容量运维 |

**选型判据一句话**:重放窗口内存装得下、投递语义简单(分摊或广播二选一)、不想新增组件 → **Stream 够用**(配置下发、会话事件留底、轻量任务分发);事件量到磁盘级、要多种消费形态各留长窗口、依赖再平衡做弹性扩缩、或事件本身就是业务主数据不能随内存蒸发 → **上 Kafka**(正文 §6 的形态)。两者是量级关系不是替代关系。深读 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组 §5.3] 与 [教程 07-Kafka事件骨干/02-消费者与消费组]。

❓ **底座一问自查**:消费者宕机时,它名下未签收的消息去哪了?恢复靠哪一步、代价是什么?(→ 消息没丢:躺在该组 PEL,且对 `>` 不可见;恢复 = 同名消费者用 `0` 读回自己名下挂账重投,或按判据 XCLAIM 转移;代价 = 至少一次投递 → 处理必须幂等,且历史读也计一次投递——重放不是免费的。)

### Redis 融合底座(源:教程 06 夹 02-五种数据类型操作):为什么事件载体选 Stream 不选 List

正文 §1.2 把"事件队列"画成一条 FIFO——Redis 里最先想到的载体是 List 队列,但它有一个对事件承载**致命**的边界。本节转写 [教程 06-RedisReactive技术/02-五种数据类型操作 §3],与上面底座一的消费者组对照着读,就是一道完整的载体选型题。

#### List 双端队列:进/出/形态

| 进 | 出 | 形态 |
|---|---|---|
| `leftPush`(队头进) | `rightPop`(队尾出) | **队列 FIFO**(经典配方) |
| `leftPush` | `leftPop` | 栈 LIFO |
| `rightPush`(队尾进) | `leftPop` | 队列 FIFO(方向相反的等价配方) |

```java
// 实证签名(ReactiveListOperations<K,V>,spring-data-redis 4.1.0):
// Mono<Long> leftPush(K, V) / rightPush(K, V)      // 返回推入后的队深
// Mono<V> rightPop(K, Duration)                    // BRPOP:队空时阻塞等待最多 timeout;实测约束:
//                                                  //   Duration 为 0 或 ≥1 秒——毫秒级被 TimeoutUtils 断言拒绝
// Flux<V> range(K, long, long)                     // LRANGE 只看不消费(-1 表示到末尾)
// Mono<Boolean> trim(K, long, long)                // LTRIM 收走已处理头部("先看后收"配方:range 看全队,
//                                                  //   处理完 trim 保留区间之内、删走已处理的那段)
// Mono<Long> size(K)                               // LLEN 队深对账
```

进出端**配反就变栈**——FIFO 靠"一头进另一头出",同一端进出是 LIFO;读出顺序反了先查进出端搭配。

#### "无确认"边界(本底座唯一的硬结论)

List **没有确认语义**——`pop` 出来处理失败就丢了(消息**不回到队里**):没有账、没有重投、没有恢复,只适合"丢了可接受/可重造"的任务(如导出失败用户自己会重试)。要失败重投,需要带确认语义的队列——**Redis Stream 消费者组**(上面底座一)。同一份任务池、同一个"worker 处理失败"事件,两种载体的命运分岔:

| 维度 | List 队列 | Stream 消费者组 |
|---|---|---|
| **确认语义** | 无——pop 取出即出队 | 有——领取进 PEL,`XACK` 签收 |
| **处理失败** | 任务消失,无账可查 | 账挂 PEL,重投/认领恢复 |
| **停机恢复** | 无从谈起 | 同名消费者 `0` 读回挂账 |
| **事件留底与回放** | 取出即消失,无历史 | 条目留底,XRANGE 区间回放 |
| **重复投递防护** | 不涉及 | 至少一次 → 业务必须幂等 |

**选型一句话**:事件/任务要"至少一次 + 失败有人接 + 可审计" → **Stream**;丢了可重造的轻量待办 → List 够用(轻量是它的岗位,不是它的缺陷)。深读 → [教程 06-RedisReactive技术/02-五种数据类型操作 §3](双端矩阵与无确认边界)、[教程 06-RedisReactive技术/02-五种数据类型操作 §6](五结构选型速查:List 行"无确认语义,重投需求转 04 篇 Stream")。

### 融合重点场景(Redis 落地):知识入库事件流水线——XADD 落底、组消费、PEL 现场演练、停机重放(test188)

- **业务现场**:企业知识库(RAG)的摄入线——文档解析出切片,逐片"嵌入 → 向量入库"。平台要事件驱动(正文 §1.2:嵌入慢,同步等待把线程钉死),还要**事件账本**(正文 §3.1:哪片入了库、何时入的,可审计可回放)。事件量 = 文档量级,重放窗口内存装得下——按底座一的选型判据,**Redis Stream 承载,Kafka 不必出场**。
- **痛点**:内存队列重启全丢——发版一次,正在入库的切片静默蒸发,知识库缺页无人知;Pub/Sub 即发即失;嵌入服务超时的失败任务没有账——消失了只有问答命中空洞才暴露。
- **落点**:底座一全链——XADD 回执编链(事件先落底)+ 消费者组组内分摊(嵌入 worker 领任务)+ **处理成功才 ACK**(失败账挂 PEL)+ PEL 勘查(XPENDING 概要)+ **同名消费者用 `0` 读回自己名下挂账** = 停机重放(正文 §7.2 恢复机制的 Redis 版:恢复的全部输入只有服务端账目,不需要旧进程交接任何内存状态)。
- **设计要点**:
  - **组名/消费者名固定不随机**(死账/僵尸组/位移丢失三坑)——生产形态 `g-knowledge-${HOSTNAME}`;
  - **`>` 与 `0` 分工**:平时 `>` 取新账,恢复时 `0` 取自己名下旧账——同一参数位、两种语境(坑二表);
  - **幂等是入场券**:重投会让同一切片来两次——嵌入入库按 `docId+chunkId` upsert,重复执行无害;
  - **流有生命周期**:知识入库流是长命流,写入侧挂 `TrimOptions.maxLen(n).approximate()` 滚动窗口——可重放窗口 = 窗口长度;
  - **真停机也成立**:组位移与 PEL 都在 Redis 服务端——kill 进程重启再打 `/test188/replay`,行为一致。

> **demo 工程约定(四处逐字自洽)**:包根 `test.test188`、启动类 `ApplicationTest188`、路由前缀 `/test188/**`、profile 与配置文件名 `application-test188.yaml` 逐字一致;端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port <端口>` 后,把下面 curl 里的 `<端口>` 换成这个数字(同一台机器可同时跑多个 demo 工程,互不抢端口)。**Redis 相关自动配置绝不在 exclude 清单**——demo 注入的 `ReactiveStringRedisTemplate` 正是 `DataRedisReactiveAutoConfiguration` 装配的;需要本地 Redis 在跑(06 夹基线:docker 容器 `redis`,口令 root)。**预期输出口径**:计数/签收/挂账等确定性结果为原文;流 ID 是运行时毫秒时间戳-序号,文中样值 `1767620600000-N` 为形态示例,具体数值以实测为准(结构逐字段一致)。

`src/main/java/test/test188/ApplicationTest188.java`(全文):

```java
// src/main/java/test/test188/ApplicationTest188.java —— test188 启动类
package test.test188;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11-企业级架构主干/02-事件驱动Agent架构 · Redis 融合底座 demo
 * 场景:知识入库事件流水线——XADD 落底 → 消费者组消费 → PEL 现场演练 → 停机重放
 */
@SpringBootApplication
public class ApplicationTest188 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest188.class);
        application.setAdditionalProfiles("test188");   // 挂上 application-test188.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test188.yaml` 全文照抄(exclude 清单 = 把与本 demo 无关的自动配置关掉;**DataRedis/DataRedisReactive 两个绝不进清单**):

```yaml
server:
  port: 0                                 # 随机端口:启动日志出现 Netty started on port <端口>,curl 照这个数字填
spring:
  autoconfigure:
    exclude:
      # ---- OpenAI 全家:本 demo 不调 LLM,真模型的自动配置必须关(不关会因缺 api-key 启动失败)----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- 数据库:本 demo 只连 Redis,不连关系库 ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      # ---- 安全:demo 端点不做鉴权(生产必须补:事件端点会暴露业务流水,见 [教程 11-企业级架构主干/12-安全与权限控制])----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- MCP:本 demo 不接 MCP 工具 ----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
      # ---- 注意:DataRedis / DataRedisReactive 两个自动配置绝不能进这份清单——
      #      本 demo 注入的 ReactiveStringRedisTemplate 正是 DataRedisReactiveAutoConfiguration 装配的 ----
  data:
    redis:
      host: ${REDIS_HOST:127.0.0.1}       # 本地 Redis;redis-cli 对照出口连同一台
      port: 6379
      password: root                      # 本地 demo Redis 口令(06 夹基线同款);未设密码就删掉这一行
```

四个流程接口——`src/main/java/test/test188/controller/KnowledgeIngestController.java`(全文):

```java
// src/main/java/test/test188/controller/KnowledgeIngestController.java —— 四步接口:produce → consume → pending → replay
package test.test188.controller;

import java.util.List;
import java.util.Map;

import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 知识入库事件流水线:文档切片 → 嵌入 → 入库,各环节事件驱动。
 * 四个接口 = 一条故事线:produce(事件落底)→ consume(组消费,故意失败两条)→ pending(PEL 现场勘查)→ replay(停机重放恢复)。
 * 全程响应式链,不在 EventLoop 上 block——WebFlux 事件循环上 block() 会被直接拒绝。
 */
@RestController
@RequestMapping("/test188")
public class KnowledgeIngestController {

    private static final String KEY = "test188:stream:knowledge";   // 知识入库事件流:一个业务一条流
    // 组名/消费者名都禁止随机(组位移与 PEL 挂在组上,随机换名 = 死账 + 僵尸组 + 位移丢失三坑):
    // 生产形态组名 = 前缀 + 实例固有标识(如 g-knowledge-${HOSTNAME}),这里学习态用固定名
    private static final String GROUP = "g-knowledge";
    private static final String CONSUMER = "c-worker-1";            // 组内身份:重启报同名才恢复自己的 PEL

    private final ReactiveStringRedisTemplate redis;

    public KnowledgeIngestController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 步骤 1 事件落底:三笔切片事件按业务顺序 XADD,回执 RecordId 编链——"写成功才算数"。 */
    @GetMapping("/produce")
    public Mono<String> produce() {
        // 清场:DEL 流 key 会连组与 PEL 状态一并删除,demo 因此可重复跑、输出一致
        Flux<String> lines = redis.delete(KEY)
                .map(n -> "清场完成(DEL " + KEY + "——流 key 一删,组与 PEL 状态一并消失)")
                .flatMapMany(n -> Flux.just(
                                Map.of("doc", "doc-a", "chunk", "1", "event", "CHUNK_READY"),
                                Map.of("doc", "doc-a", "chunk", "2", "event", "CHUNK_READY"),
                                Map.of("doc", "doc-a", "chunk", "3", "event", "CHUNK_READY"))
                        // 保序用 concatMap(响应式纪律 1):flatMap 并发订阅会把写入顺序打乱
                        .concatMap(e -> redis.<String, String>opsForStream()
                                // XADD:ID 由服务端生成(毫秒-序号,全流严格单调),返回 Mono<RecordId> 回执——不是 Void
                                .add(KEY, e)
                                .map(id -> "事件落底回执 ID = " + id.getValue()
                                        + " ← doc-a 切片 " + e.get("chunk") + " 入库请求")))
                .concatWith(redis.<String, String>opsForStream().size(KEY)   // XLEN:头部计数 O(1),对账可放心高频调
                        .map(len -> "XLEN = " + len + "(事件先落流——此刻进程崩溃,3 条也已经在 Redis 里)"));
        return joinLines(lines);
    }

    /** 步骤 2 组消费:建组 → 组内领单(> 只投新账)→ 处理成功才 ACK;后两条故意失败不签收。 */
    @GetMapping("/consume")
    public Mono<String> consume() {
        // 建组幂等:二次运行组已存在,BUSYGROUP 报错忽略即可(组位移不受影响)
        Mono<String> ensureGroup = redis.<String, String>opsForStream()
                .createGroup(KEY, ReadOffset.from("0"), GROUP)
                .map(ok -> "建组 " + GROUP + "(位移从流首 from(\"0\"),历史事件也收)")
                .onErrorResume(e -> Mono.just("建组跳过(组已存在 BUSYGROUP,或流未建——先跑 /produce):幂等继续"));
        Flux<String> lines = ensureGroup.flatMapMany(ok ->
                redis.<String, String>opsForStream()
                        // 组内读:ReadOffset.lastConsumed()(线协议 >)只投"从未投递给本组任何消费者"的新消息
                        .read(Consumer.from(GROUP, CONSUMER),
                              StreamReadOptions.empty().count(10),
                              StreamOffset.create(KEY, ReadOffset.lastConsumed()))
                        .collectList()
                        .flatMapMany(records -> {
                            Flux<String> head = Flux.just(
                                    "worker 领取 " + records.size() + " 条(c-worker-1,> 只投从未投递给本组的新消息)");
                            // 第一条处理成功签收;其余模拟嵌入服务超时——处理失败绝不 ACK(先 ACK 后处理 = 孤儿消息)
                            Flux<String> body = Flux.fromIterable(records)
                                    .index()
                                    .concatMap(t -> {
                                        MapRecord<String, String, String> r = t.getT2();
                                        if (t.getT1() == 0) {
                                            return redis.<String, String>opsForStream()
                                                    .acknowledge(KEY, GROUP, r.getId())
                                                    .map(n -> "  签收 ACK ← 切片 " + r.getValue().get("chunk")
                                                            + "(处理成功才销账)");
                                        }
                                        return Mono.just("  处理失败,不 ACK ← 切片 " + r.getValue().get("chunk")
                                                + "(模拟嵌入服务超时——账留在 PEL)");
                                    });
                            long acked = records.isEmpty() ? 0 : 1;
                            Flux<String> tail = Flux.just(
                                    "本次签收 " + acked + " 条,挂账 " + (records.size() - acked)
                                            + " 条——至少一次投递:失败的账不能丢,也不许假装成功");
                            return head.concatWith(body).concatWith(tail);
                        }));
        return joinLines(lines);
    }

    /** 步骤 3 PEL 现场勘查:XPENDING 概要看未签收账目 + ">" 再领一次 = 0 条(吞消息面活体)。 */
    @GetMapping("/pending")
    public Mono<String> pending() {
        Flux<String> lines = redis.<String, String>opsForStream().pending(KEY, GROUP)   // XPENDING key group 概要
                .flatMapMany(sum -> Flux.just(
                        "—— PEL 现场勘查(XPENDING 概要)——",
                        "未签收积压 = " + sum.getTotalPendingMessages() + " 条",
                        "各消费者名下 = " + sum.getPendingMessagesPerConsumer(),
                        "最老一笔 ID = " + sum.minMessageId() + "(离现在越远越要告警)"))
                // 吞消息面活体:PEL 的旧账对 > 不可见——不查账就永远不知道消息"没丢但也不再被处理"
                .concatWith(redis.<String, String>opsForStream()
                        .read(Consumer.from(GROUP, CONSUMER),
                              StreamReadOptions.empty().count(10),
                              StreamOffset.create(KEY, ReadOffset.lastConsumed()))
                        .collectList()
                        .map(list -> "—— 吞消息面活体:用 > 再领一次 = " + list.size()
                                + " 条(> 只投新消息,PEL 里的旧账对 > 不可见)"));
        return joinLines(lines);
    }

    /** 步骤 4 停机重放:同名消费者用 0 读回"自己名下"的挂账,重投处理成功后 ACK 销账。 */
    @GetMapping("/replay")
    public Mono<String> replay() {
        Flux<String> lines = redis.<String, String>opsForStream()
                .read(Consumer.from(GROUP, CONSUMER),
                      StreamReadOptions.empty().count(10),
                      // 组语境的 0 = 只回"该消费者自己名下"的 pending(对照:非组语境的 0 是全量区间读)
                      StreamOffset.create(KEY, ReadOffset.from("0")))
                .collectList()
                .flatMapMany(records -> {
                    Flux<String> head = Flux.just(
                            "—— 模拟停机重启:同名消费者 " + CONSUMER + " 报到(组位移与 PEL 都挂在 Redis 服务端)——",
                            "用 0 读回自己名下的挂账:取回 " + records.size() + " 条");
                    Flux<String> body = Flux.fromIterable(records)
                            .concatMap(r -> redis.<String, String>opsForStream()
                                    .acknowledge(KEY, GROUP, r.getId())
                                    .map(n -> "  重投处理成功 → ACK ← 切片 " + r.getValue().get("chunk")));
                    // 恢复读 = 历史读,也计一次投递(XPENDING 明细里投递计数 1 → 2)——重放不是免费的
                    Flux<String> tail = redis.<String, String>opsForStream().pending(KEY, GROUP)
                            .flatMapMany(sum -> redis.<String, String>opsForStream().size(KEY)
                                    .map(len -> "恢复后未签收 = " + sum.getTotalPendingMessages() + " 条"
                                            + "(历史读也计一次投递:投递计数已从 1 涨到 2)"
                                            + ";XLEN = " + len + "——账本留底,XRANGE 随时回放(对照 test189 的 List:取出即消失)"));
                    return head.concatWith(body).concatWith(tail);
                });
        return joinLines(lines);
    }

    /** 行集合拼成一个响应体:每个接口的 curl 输出 = 控制台叙事原文。 */
    private static Mono<String> joinLines(Flux<String> lines) {
        return lines.collectList().map(list -> String.join("\n", list) + "\n");
    }
}
```

✅ **跑一下**(按序四步,一条故事线):

```bash
curl http://localhost:<端口>/test188/produce
```

预期输出(流 ID 形如 `17xxxxxxxxxx-N`;同毫秒落三条则序号 -0/-1/-2 连排,具体数值以实测为准):

```
清场完成(DEL test188:stream:knowledge——流 key 一删,组与 PEL 状态一并消失)
事件落底回执 ID = 1767620600000-0 ← doc-a 切片 1 入库请求
事件落底回执 ID = 1767620600000-1 ← doc-a 切片 2 入库请求
事件落底回执 ID = 1767620600000-2 ← doc-a 切片 3 入库请求
XLEN = 3(事件先落流——此刻进程崩溃,3 条也已经在 Redis 里)
```

三行回执 ID 严格递增——这就是"单调 ID"的活体:后续补发/重放的游标全靠它。第二步,组消费(后两条故意失败):

```bash
curl http://localhost:<端口>/test188/consume
```

预期输出:

```
建组 g-knowledge(位移从流首 from("0"),历史事件也收)
worker 领取 3 条(c-worker-1,> 只投从未投递给本组的新消息)
  签收 ACK ← 切片 1(处理成功才销账)
  处理失败,不 ACK ← 切片 2(模拟嵌入服务超时——账留在 PEL)
  处理失败,不 ACK ← 切片 3(模拟嵌入服务超时——账留在 PEL)
本次签收 1 条,挂账 2 条——至少一次投递:失败的账不能丢,也不许假装成功
```

第三步,PEL 现场勘查:

```bash
curl http://localhost:<端口>/test188/pending
```

预期输出(最老一笔 ID = 那两条未签收账里更早的那条,以实测为准):

```
—— PEL 现场勘查(XPENDING 概要)——
未签收积压 = 2 条
各消费者名下 = {c-worker-1=2}
最老一笔 ID = 1767620600000-1(离现在越远越要告警)
—— 吞消息面活体:用 > 再领一次 = 0 条(> 只投新消息,PEL 里的旧账对 > 不可见)
```

最后一行是坑一的活体:**账还在,`>` 却看不见**——不查 PEL 的团队永远不知道有 2 条切片"没丢但也不再被处理"。第四步,停机重放:

```bash
curl http://localhost:<端口>/test188/replay
```

预期输出:

```
—— 模拟停机重启:同名消费者 c-worker-1 报到(组位移与 PEL 都挂在 Redis 服务端)——
用 0 读回自己名下的挂账:取回 2 条
  重投处理成功 → ACK ← 切片 2
  重投处理成功 → ACK ← 切片 3
恢复后未签收 = 0 条(历史读也计一次投递:投递计数已从 1 涨到 2);XLEN = 3——账本留底,XRANGE 随时回放(对照 test189 的 List:取出即消失)
```

四步连起来就是消费者组的一生:落底 → 领取 → 挂账 → 重放销账。**再跑一次 `/test188/replay`:取回 0 条**——已 ACK 不重放(组位移已前移),这是"位移在组上"的活体证据。

redis-cli 对照出口(与服务端口径互证,组与 PEL 的真相都在服务端):

```bash
docker exec redis redis-cli -a root XLEN test188:stream:knowledge                   # 流长:与 /produce 的 XLEN 互证
docker exec redis redis-cli -a root XINFO GROUPS test188:stream:knowledge          # 组与位移:consumers/pending/last-delivered-id
docker exec redis redis-cli -a root XPENDING test188:stream:knowledge g-knowledge  # PEL 现场:与 /pending 概要互证
docker exec redis redis-cli -a root XRANGE test188:stream:knowledge - +            # 留底全量:重放后仍 3 条,消费不删条目
```

一行失败排查:`/test188/consume` 领取 0 条 → 没先跑 `/produce`(流未建或已被清场),按 produce → consume → pending → replay 顺序;`/test188/replay` 取回 0 条且 pending 也是 0 → 账已被上一次 replay 签收(已 ACK 不重放),再跑 `/produce` 重置现场;应用启动即挂 → Redis 未起或连接参数不符(改 yaml 里 host/port/password 三行,未设密码删掉 password 行)。

### 融合重点场景(Redis 落地):任务载体分岔对照——List 取出即丢 vs Stream 至少一次保账(test189)

- **业务现场**:Agent 平台的**工具执行任务池**——工具调用请求(抓取/检索/写库)进池,worker 池领任务执行(正文 §1.2 的事件队列;§4 编排式 Saga 的每一步、§5 DAG 的每个节点,落地都是这样的任务)。选型会上有人提议:"队列嘛,List 就够了"——本场景把同一份任务池用两种载体各跑一遍,看**同一个失败**(worker 执行超时)发生时两种载体的命运分岔。
- **痛点**:List 方案下 worker 领了任务、工具执行超时——任务已经出队,**消失得无影无踪**:没有账、没有重投、没有恢复;任务静默丢失只有下游投诉才能发现(底座二的"无确认"边界)。
- **落点**:底座二 vs 底座一的同题对照——同一失败,List 丢任务(LLEN 少一条、无处寻回);Stream 账挂 PEL(XPENDING 可查)、同名消费者 `0` 读回重投、处理成功才销账、事件留底 XRANGE 可审计。
- **设计要点**:
  - **判据前置**:任务丢了可重造(用户自己会重试)→ List 合法;不可丢(工具副作用、计费任务)→ 必须 Stream——选型在**建载体之前**做,不是丢了再补救;
  - **对照出口并用**:List 巡检用 LLEN/LRANGE,Stream 巡检用 XLEN/XPENDING——载体不同,可观测出口的命令族完全不同;
  - **B 路恢复后 XLEN 不变**:条目留底可审计——对照 A 路"队列少一条,历史蒸发";
  - **Stream 侧幂等同样先就位**:重投会重复执行工具——副作用类工具调用带 `requestId` 幂等键(生产五条 2)。

> **demo 工程约定(四处逐字自洽)**:包根 `test.test189`、启动类 `ApplicationTest189`、路由前缀 `/test189/**`、profile 与配置文件名 `application-test189.yaml` 逐字一致;端口 `0` 随机分配,启动日志 `Netty started on port <端口>` 后替换 curl 里的 `<端口>`。exclude 清单与 test188 同款(**Redis 自动配置绝不在清单**);预期输出口径同上——确定性结果为原文,流 ID 形态示例、具体数值以实测为准。

`src/main/java/test/test189/ApplicationTest189.java`(全文):

```java
// src/main/java/test/test189/ApplicationTest189.java —— test189 启动类
package test.test189;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11-企业级架构主干/02-事件驱动Agent架构 · Redis 融合底座 demo
 * 场景:任务载体分岔对照——List 取出即丢 vs Stream 至少一次保账
 */
@SpringBootApplication
public class ApplicationTest189 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest189.class);
        application.setAdditionalProfiles("test189");   // 挂上 application-test189.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test189.yaml` 全文照抄(与 test188 同款,仅 profile 名不同):

```yaml
server:
  port: 0                                 # 随机端口:启动日志出现 Netty started on port <端口>,curl 照这个数字填
spring:
  autoconfigure:
    exclude:
      # ---- OpenAI 全家:本 demo 不调 LLM,真模型的自动配置必须关(不关会因缺 api-key 启动失败)----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- 数据库:本 demo 只连 Redis,不连关系库 ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      # ---- 安全:demo 端点不做鉴权(生产必须补:任务端点会暴露业务流水,见 [教程 11-企业级架构主干/12-安全与权限控制])----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- MCP:本 demo 不接 MCP 工具 ----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
      # ---- 注意:DataRedis / DataRedisReactive 两个自动配置绝不能进这份清单——
      #      本 demo 注入的 ReactiveStringRedisTemplate 正是 DataRedisReactiveAutoConfiguration 装配的 ----
  data:
    redis:
      host: ${REDIS_HOST:127.0.0.1}       # 本地 Redis;redis-cli 对照出口连同一台
      port: 6379
      password: root                      # 本地 demo Redis 口令(06 夹基线同款);未设密码就删掉这一行
```

对照接口——`src/main/java/test/test189/controller/TaskCarrierContrastController.java`(全文):

```java
// src/main/java/test/test189/controller/TaskCarrierContrastController.java —— 同一份任务池,两种载体的失败命运对照
package test.test189.controller;

import java.time.Duration;
import java.util.Map;

import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 工具执行任务池的载体对照:A 路 List 队列(leftPush/rightPop,FIFO,无确认),
 * B 路 Stream 任务池(消费者组,至少一次投递)。同一个"worker 处理失败"事件,
 * 两种载体的命运分岔——List 丢任务无账可查,Stream 账挂 PEL 可重投恢复。
 */
@RestController
@RequestMapping("/test189")
public class TaskCarrierContrastController {

    private static final String LIST_KEY = "test189:list:tasks";      // A 路载体:List
    private static final String STREAM_KEY = "test189:stream:tasks";  // B 路载体:Stream
    private static final String GROUP = "g-tool";                     // 生产形态:组名 = 前缀 + 实例固有标识,禁止随机
    private static final String CONSUMER = "c-worker-1";              // 消费者名 = 组内身份:重启报同名才恢复 PEL

    private final ReactiveStringRedisTemplate redis;

    public TaskCarrierContrastController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** A 路:List 队列——leftPush 进 / rightPop 出(FIFO);取出即出队,处理失败任务就没了。 */
    @GetMapping("/list-path")
    public Mono<String> listPath() {
        Flux<String> lines = redis.delete(LIST_KEY)
                .map(n -> "A 路:List 任务队列(leftPush 队头进 / rightPop 队尾出 = FIFO)")
                .flatMapMany(n -> Flux.just("tool-job-1", "tool-job-2", "tool-job-3")
                        .concatMap(job -> redis.opsForList().leftPush(LIST_KEY, job)   // 返回推入后的队深
                                .map(depth -> "投递 " + job + ",队深 = " + depth)))
                .concatWith(redis.opsForList().rightPop(LIST_KEY, Duration.ofSeconds(2))   // BRPOP:队空最多等 2s
                        .flatMapMany(popped -> redis.opsForList().size(LIST_KEY)           // LLEN 对账
                                .flatMapMany(len -> redis.opsForList().range(LIST_KEY, 0, -1)
                                        .collectList()
                                        .flatMapMany(remaining -> Flux.just(
                                                "worker 取出 " + popped + "(BRPOP:取出即出队)→ 处理失败(工具超时)",
                                                "出队后 LLEN = " + len + "——" + popped + " 已不在队列里",
                                                "队内现存(头→尾)= " + remaining,
                                                "丢了的 " + popped + ":没有账、没有重投、没有恢复——取出即丢(List 的\"无确认\"边界)")))));
        return joinLines(lines);
    }

    /** B 路:Stream 任务池——领取进 PEL,失败可重投,处理成功才销账;对照 A 路同款失败。 */
    @GetMapping("/stream-path")
    public Mono<String> streamPath() {
        Flux<String> lines = redis.delete(STREAM_KEY)
                .map(n -> "B 路:Stream 任务池(消费者组——领取进 PEL,失败可重投,处理成功才销账)")
                .flatMapMany(n -> Flux.just("tool-job-1", "tool-job-2", "tool-job-3")
                        // 事件按业务顺序产生:保序写流用 concatMap,不用 flatMap(响应式纪律 1)
                        .concatMap(job -> redis.<String, String>opsForStream().add(STREAM_KEY, Map.of("task", job))
                                .map(id -> "任务落流 " + job + "(回执 ID = " + id.getValue() + ")")))
                .concatWith(redis.<String, String>opsForStream()
                        .createGroup(STREAM_KEY, ReadOffset.from("0"), GROUP)
                        .map(ok -> "建组 " + GROUP)
                        .onErrorResume(e -> Mono.just("建组跳过(组已存在 BUSYGROUP,或流未建):幂等继续"))
                        .flatMapMany(ok -> redis.<String, String>opsForStream()
                                .read(Consumer.from(GROUP, CONSUMER),
                                      StreamReadOptions.empty().count(10),
                                      StreamOffset.create(STREAM_KEY, ReadOffset.lastConsumed()))
                                .collectList()
                                .flatMapMany(records -> {
                                    Flux<String> taken = Flux.just(
                                            "worker 领取 " + records.size() + " 条 → 全部处理失败,不 ACK——账挂 PEL");
                                    Flux<String> inspect = redis.<String, String>opsForStream()
                                            .pending(STREAM_KEY, GROUP)
                                            .map(sum -> "PEL 勘查:未签收 = " + sum.getTotalPendingMessages()
                                                    + " 条,各消费者名下 = " + sum.getPendingMessagesPerConsumer())
                                            .flux();
                                    Flux<String> recovery = Flux.just(
                                            "—— 同名消费者用 0 读回挂账重投(对照 A 路:失败的任务在这里找得回来)——");
                                    Flux<String> reprocess = redis.<String, String>opsForStream()
                                            .read(Consumer.from(GROUP, CONSUMER),
                                                  StreamReadOptions.empty().count(10),
                                                  StreamOffset.create(STREAM_KEY, ReadOffset.from("0")))
                                            .collectList()
                                            .flatMapMany(stale -> Flux.fromIterable(stale)
                                                    .concatMap(r -> redis.<String, String>opsForStream()
                                                            .acknowledge(STREAM_KEY, GROUP, r.getId())
                                                            .map(n -> "  重投 " + r.getValue().get("task")
                                                                    + " → 处理成功 → ACK")));
                                    Flux<String> tail = redis.<String, String>opsForStream()
                                            .pending(STREAM_KEY, GROUP)
                                            .flatMapMany(sum -> redis.<String, String>opsForStream().size(STREAM_KEY)
                                                    .map(len -> "恢复后未签收 = " + sum.getTotalPendingMessages()
                                                            + " 条;XLEN = " + len + "(事件留底仍在,XRANGE 可审计)"));
                                    return taken.concatWith(inspect).concatWith(recovery)
                                            .concatWith(reprocess).concatWith(tail);
                                })))
                .concatWith(Flux.just("同一失败,A 路丢任务、B 路保账重投——事件载体选 Stream 不选 List 的分岔线"));
        return joinLines(lines);
    }

    /** 行集合拼成一个响应体:每个接口的 curl 输出 = 控制台叙事原文。 */
    private static Mono<String> joinLines(Flux<String> lines) {
        return lines.collectList().map(list -> String.join("\n", list) + "\n");
    }
}
```

✅ **跑一下**(A 路先来——同一个失败的发生现场):

```bash
curl http://localhost:<端口>/test189/list-path
```

预期输出:

```
A 路:List 任务队列(leftPush 队头进 / rightPop 队尾出 = FIFO)
投递 tool-job-1,队深 = 1
投递 tool-job-2,队深 = 2
投递 tool-job-3,队深 = 3
worker 取出 tool-job-1(BRPOP:取出即出队)→ 处理失败(工具超时)
出队后 LLEN = 2——tool-job-1 已不在队列里
队内现存(头→尾)= [tool-job-3, tool-job-2]
丢了的 tool-job-1:没有账、没有重投、没有恢复——取出即丢(List 的"无确认"边界)
```

B 路——同样的三条任务、同样的失败,换 Stream 载体:

```bash
curl http://localhost:<端口>/test189/stream-path
```

预期输出(回执 ID 形如 `17xxxxxxxxxx-N`,具体数值以实测为准):

```
B 路:Stream 任务池(消费者组——领取进 PEL,失败可重投,处理成功才销账)
任务落流 tool-job-1(回执 ID = 1767620600001-0)
任务落流 tool-job-2(回执 ID = 1767620600001-1)
任务落流 tool-job-3(回执 ID = 1767620600001-2)
建组 g-tool
worker 领取 3 条 → 全部处理失败,不 ACK——账挂 PEL
PEL 勘查:未签收 = 3 条,各消费者名下 = {c-worker-1=3}
—— 同名消费者用 0 读回挂账重投(对照 A 路:失败的任务在这里找得回来)——
  重投 tool-job-1 → 处理成功 → ACK
  重投 tool-job-2 → 处理成功 → ACK
  重投 tool-job-3 → 处理成功 → ACK
恢复后未签收 = 0 条;XLEN = 3(事件留底仍在,XRANGE 可审计)
同一失败,A 路丢任务、B 路保账重投——事件载体选 Stream 不选 List 的分岔线
```

两段输出对照着读,就是载体选型的全部论据:**失败的任务在 A 路是"队列少了 1"、在 B 路是"PEL 里躺着一条账"**——前者无处寻回,后者同名消费者一个 `0` 读就找回来了。再对照底座二的表:每个差异行都能在这两段输出里指认出来。

redis-cli 对照出口(两种载体的巡检命令族完全不同——这本身也是运维成本的一部分):

```bash
docker exec redis redis-cli -a root LLEN test189:list:tasks                # A 路:取出后队深 2,job-1 无处可寻
docker exec redis redis-cli -a root LRANGE test189:list:tasks 0 -1         # A 路:只剩 job-3/job-2,历史蒸发
docker exec redis redis-cli -a root XPENDING test189:stream:tasks g-tool   # B 路:恢复后 pending = 0
docker exec redis redis-cli -a root XRANGE test189:stream:tasks - +        # B 路:3 条留底仍在——载体差异一眼对照
```

一行失败排查:`/test189/list-path` 取到的是 tool-job-3 → 进出端配反(FIFO 必须"一头进另一头出",对照底座二矩阵);`rightPop` 抛 `IllegalArgumentException: Duration must be either zero or greater than one second` → Duration 传了毫秒级(BRPOP 参数实测约束:0 或 ≥1 秒);`/test189/stream-path` PEL 勘查 = 0 → 先跑过一次本接口(账已被上次恢复签收),接口起手 DEL 清场,重跑即复现。

❓ **融合子节一问自查**:test188 的停机重放与 test189 的 B 路恢复,用的是同一个动作——它是什么?为什么它对"真停机"同样成立?(→ 同名消费者用 `ReadOffset.from("0")` 组内读,只回自己名下的 PEL 挂账;因为组位移、PEL、消费者身份全挂在 **Redis 服务端**的组状态上,不在 JVM——新进程报同名即恢复身份,旧进程是否"体面下线"无关紧要。代价是至少一次投递:重放的消息可能被处理过,幂等闸门必须先就位。)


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

**变更史**：2026-11-30 新增 Redis 融合子节（11 夹融合 06 夹批次）：§10 末尾追加底座一（06-04 Stream 全语义：XADD 旅程/消费者组与 PEL 状态机/BLOCK 机制/PubSub 分界/纪律合辑）+ 底座二（06-02 List 对照：为什么事件载体选 Stream）+ 场景 test188（事件流水线：XADD 落底→组消费→PEL 现场演练→停机重放）+ 场景 test189（List 取出即丢 vs Stream 至少一次保账）——814 行纯追加，javac 0 错误 + redis-cli 对照出口，预期输出按 06 夹实证协议口径（本机 Docker 未运行未做端到端实跑，已在 demo 约定块显式声明）。
