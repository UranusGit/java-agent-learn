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

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph TRADITIONAL["传统状态存储"]
        T1["UPDATE tasks SET status='completed' WHERE id=123"]
        T2["之前的状态丢失"]
    end

    subgraph ES["Event Sourcing"]
        E1["APPEND events: TaskCreated → Started → LLMCalled → Completed"]
        E2["当前状态 = 回放所有事件"]
        E3["完整审计轨迹"]
    end

    style TRADITIONAL fill:#ffcdd2
    style ES fill:#c8e6c9
```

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
        List<SagaStep> completedSteps = getSagaSteps(sagaId).stream()
            .takeWhile(step -> !step.name().equals(failedStep))
            .sorted(Comparator.reverseOrder())
            .toList();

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

        Mono.zip(deps)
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

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph WRITE["写模型（Command）"]
        CMD["用户命令"] --> HANDLER["Command Handler"]
        HANDLER --> ES["Event Store<br/>（追加写入）"]
        ES --> PUBLISH["发布事件"]
    end

    subgraph READ["读模型（Query）"]
        SUBSCRIBE["订阅事件"] --> PROJ["投影到读模型"]
        PROJ --> DB["查询数据库<br/>（优化查询的结构）"]
        DB --> QUERY["用户查询"]
    end

    WRITE -.->|"事件"| READ

    style WRITE fill:#c8e6c9
    style READ fill:#bbdefb
```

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


## 9. 总结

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
