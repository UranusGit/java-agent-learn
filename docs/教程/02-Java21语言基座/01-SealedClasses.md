# 密封类（Sealed Classes）在 Agent 状态/事件建模中的应用

> 「本文是对 [教程 05-SpringAI核心机制/04-Agent状态管理 §1.3（状态机）与 §6.3（任务状态模型）] 的深入展开」

> **定位**：深入讲解 Java 17+ 的密封类（Sealed Classes）特性，以及它如何在 Agent 状态机建模、事件溯源（Event Sourcing）、密封类型层级中实现"穷举安全"。
>
> **读者画像**：理解 Java 继承机制，需要在 Agent 架构中构建类型安全的状态/事件模型的开发者。


## 1. 密封类是什么

### 1.1 继承的两难

Java 的类继承体系一直面临两难：`final` 完全封闭（不允许任何继承——太极端），默认（无修饰符）完全开放（任何类都能继承——不可控，库/框架场景尤甚）。同一个"第三方想扩展你的类型"的请求，三种修饰符给出三种命运：

```mermaid
sequenceDiagram
    autonumber
    participant T as 第三方开发者
    participant L as 你的库（State 类型）

    Note over T,L: 命运一：final——想扩展？没门
    T->>L: class MyState extends State
    L-->>T: ✗ 无法从 final State 继承
    Note over T,L: 命运二：默认开放——能继承，但契约被击穿
    T->>L: class MyState extends State（无修饰符）
    L-->>T: ✓ 编译通过
    Note over L: 你的穷举 switch 漏了 MyState → 运行期才炸
    Note over T,L: 命运三：sealed——精确指路
    T->>L: class MyState extends State（未在 permits 清单）
    L-->>T: ✗ 类不得扩展密封类：State（未列在其 'permits' 子句中）
    Note over T: 想加？找契约作者把 MyState 写进 permits——扩展被收口到契约层
```

命运三是密封类（Sealed Classes，Java 17 正式）给出的**第三条路**：允许继承，但只允许 `permits` 清单上的子类继承——"能扩展谁"从编译器猜变成契约作者声明。

### 1.2 基本语法

```java
// 密封接口：指定允许的实现
public sealed interface AgentState
    permits Idle, Thinking, ToolExecuting, WaitingApproval, Completed, Failed {
    // 接口方法
    String describe();
}

// 子类必须声明为 final、sealed 或 non-sealed
public record Idle(String reason) implements AgentState {
    @Override
    public String describe() { return "空闲: " + reason; }
}

public record Thinking(String currentStep) implements AgentState {
    @Override
    public String describe() { return "推理中: " + currentStep; }
}

public record ToolExecuting(String toolName, Map<String, Object> args) implements AgentState {
    @Override
    public String describe() { return "执行工具: " + toolName; }
}

public record WaitingApproval(String action, String requestedBy) implements AgentState {
    @Override
    public String describe() { return "等待审批: " + action; }
}

public record Completed(String result, long durationMs) implements AgentState {
    @Override
    public String describe() { return "已完成"; }
}

public record Failed(String error, boolean retryable) implements AgentState {
    @Override
    public String describe() { return "失败: " + error; }
}
```

### 1.3 三个修饰符的含义

| 修饰符 | 含义 | 能否再被继承 |
|--------|------|-------------|
| `final` | 最终，不可继承 | 不能 |
| `sealed` | 密封，继续限制子类 | 能，但子类必须指定（permits） |
| `non-sealed` | 非密封，回到开放继承 | 能，任何类都可以继承它 |

这张表回答：`permits` 子句怎么写、什么时候能省——这是 sealed 语法里最容易写错的位置（规则来源：Java SE 21 JLS §8.1.1.2，链接：https://docs.oracle.com/javase/specs/jls/se21/html/jls-8.html#jls-8.1.1.2 ）。

| permits 规则 | 说明 |
|--------------|------|
| 同文件可省略 | 密封类与全部直接子类声明在**同一个编译单元**（同一 `.java` 文件）时，`permits` 子句可整体省略，编译器以同文件子类清单为准 |
| 跨文件必须显式 | 子类分布在其他文件时必须显式 `permits`，跨包时需写全限定名 |
| 书写位置 | `permits` 在 `extends`/`implements` 之后：`sealed class A extends Base permits B, C` |
| 子类可访问性 | 直接子类必须位于同一模块（具名模块下）或同包（未命名模块下），且可访问性不得低于密封类 |

```java
// 密封语法速览：接口密封 + 三种子类修饰符（本块自足可编译，每行演示一条规则）
sealed interface Event permits LoginEvent, LogoutEvent, SystemEvent, CustomEvent;
// ① permits 清单 = 全部直接子类，一个不能多也不能少；接口声明以分号结尾

record LoginEvent(String userId, Instant time) implements Event {}   // ② record 实现密封接口：隐式 final（record 总是 final）

record LogoutEvent(String userId, Instant time) implements Event {}  // ③ 同上——在 permits 里就必须真的定义

sealed abstract class SystemEvent permits ErrorEvent, InfoEvent { }  // ④ 继续密封：SystemEvent 的直接子类只有两个

final class ErrorEvent extends SystemEvent {
    final String message;
    ErrorEvent(String message) { this.message = message; }
}   // ⑤ 密封链继续收口：ErrorEvent 不可再被继承

final class InfoEvent extends SystemEvent {
    final String message;
    InfoEvent(String message) { this.message = message; }
}

non-sealed class CustomEvent implements Event { }   // ⑥ 开放：任何类都可以再继承 CustomEvent（但必须显式声明 non-sealed）
```

> 布局提示：上面为了讲语法把多个 `public` 类型放进同一个代码块；真实项目必须**一个 public 类型一个文件**（铁律 8.1）——接口一个文件，每个 record 一个文件。§5.3 给出补类型时的联动清单。

### 1.4 permits 的六种真实报错（JDK 21 逐条编译）

语法规则文字抽象，报错原文最能定位。以下每行都是独立文件的最小复现：

| 违规写法 | 编译器报错（原文） | 规则 |
|---------|------------------|------|
| 子类只写 `class A implements S` | `需要密封、非密封或最终修饰符` | 直接子类必须是 final / sealed / non-sealed |
| permits 漏列一个同文件实现类 | `类不得扩展密封类：S3（因为它未列在其 'permits' 子句中）` | permits 清单必须**恰好**等于全部直接子类 |
| permits 列了不存在的类 | `找不到符号: 类 B2` + `无效的 permits 子句` | 清单里每个名字都必须真实存在 |
| permits 重复同一类 | `无效的 permits 子句（不得包含重复项：A4）` | 不能重复 |
| 密封类型没有任何子类 | `密封类必须具有子类` | 至少一个直接子类 |
| 子类在别的包（未命名模块） | `未命名模块中的类 S2 无法扩展其他程序包中的密封类` | 未命名模块下必须同包；具名模块下必须同模块 |

另外两条容易混：① `permits` 可以省略的前提是**全部直接子类与密封类在同一个编译单元**，跨文件省略会得到上面"密封类必须具有子类"+"未列在其 permits 子句中"两条错；② 嵌套类可以直接写 `permits S.A`，`record A` 嵌套在 `S` 体内也合法（实测编译通过）。版本事实：sealed 是 [JEP 409](https://openjdk.org/jeps/409)（JDK 17 正式，Closed/Delivered）；本篇用到的 record 模式是 [JEP 440](https://openjdk.org/jeps/440)、switch 模式匹配是 [JEP 441](https://openjdk.org/jeps/441)（均 JDK 21 正式）。


## 2. 密封类在 Agent 状态机中的应用

### 2.1 Agent 状态机的完整建模

Agent 的生命周期是一个典型的状态机。用密封类建模：

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Thinking: 收到用户消息
    Thinking --> ToolExecuting: 决定调用工具
    ToolExecuting --> Thinking: 工具结果返回
    Thinking --> WaitingApproval: 需要人工审批
    WaitingApproval --> Thinking: 审批通过
    WaitingApproval --> Failed: 审批拒绝
    Thinking --> Completed: 生成最终回答
    ToolExecuting --> Failed: 工具执行异常
    Failed --> Thinking: 可重试
    Failed --> [*]: 不可重试
    Completed --> [*]
    Completed --> Idle: 新一轮对话
```

```java
// ==== Agent 状态的密封层级 ====

public sealed interface AgentState
    permits Idle, Thinking, ToolExecuting, WaitingApproval, Completed, Failed {

    String sessionId();
    Instant enteredAt();
}

// 每个状态用 Record 实现（不可变 + 简洁）
public record Idle(
    String sessionId,
    Instant enteredAt,
    String lastTopic   // 上一轮对话话题
) implements AgentState {}

public record Thinking(
    String sessionId,
    Instant enteredAt,
    String userQuery,
    int reasoningStep,    // 推理步骤编号
    int maxSteps          // 最大步数
) implements AgentState {}

public record ToolExecuting(
    String sessionId,
    Instant enteredAt,
    String toolName,
    String toolCallId,
    Map<String, Object> arguments
) implements AgentState {}

public record WaitingApproval(
    String sessionId,
    Instant enteredAt,
    String proposedAction,
    String justification,
    String approver        // 审批人ID
) implements AgentState {}

public record Completed(
    String sessionId,
    Instant enteredAt,
    String result,
    long durationMs,
    int tokensConsumed
) implements AgentState {}

public record Failed(
    String sessionId,
    Instant enteredAt,
    String errorMessage,
    Throwable cause,
    boolean retryable
) implements AgentState {}
```

### 2.2 穷举式状态处理

密封类的最大价值：**编译器保证 switch 穷举所有子类型**。如果你新增了一个状态但忘记处理某处逻辑，编译器报错：

```java
public class StateProcessor {

    // 编译器强制处理所有 6 个状态——遗漏任何一个就编译报错
    public String describe(AgentState state) {
        return switch (state) {
            case Idle s -> "会话 " + s.sessionId() + " 空闲中";
            case Thinking s -> "推理第 " + s.reasoningStep() + "/" + s.maxSteps() + " 步";
            case ToolExecuting s -> "执行工具: " + s.toolName();
            case WaitingApproval s -> "等待 " + s.approver() + " 审批";
            case Completed s -> "完成，耗时 " + s.durationMs() + "ms";
            case Failed s -> "失败: " + s.errorMessage()
                + (s.retryable() ? "（可重试）" : "（不可重试）");
        };
    }

    public boolean canTransition(AgentState from, AgentState to) {
        return switch (from) {
            case Idle _ -> to instanceof Thinking;
            case Thinking _ -> to instanceof ToolExecuting
                            || to instanceof WaitingApproval
                            || to instanceof Completed
                            || to instanceof Failed;
            case ToolExecuting _ -> to instanceof Thinking
                                 || to instanceof Failed;
            case WaitingApproval _ -> to instanceof Thinking
                                   || to instanceof Failed;
            case Completed _ -> to instanceof Idle;  // 新一轮对话
            case Failed _ -> to instanceof Thinking  // 重试
                          || to instanceof Idle;     // 放弃
        };
    }

    // 如果将来新增了状态 Aborted，上述所有 switch 都会编译报错
    // 强制你处理新状态——这是密封类的核心价值
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 穷举保障["密封类 + Switch = 编译时穷举保障"]
        S["sealed interface AgentState<br/>permits Idle, Thinking, ..."]
        SW["switch(state) {<br/>  case Idle -> ...<br/>  case Thinking -> ...<br/>  ...<br/>}"]
        C["编译器检查穷举性"]
        E1["遗漏？ → 编译报错"]
        E2["完整？ → 编译通过"]
    end

    S --> SW --> C
    C --> E1
    C --> E2

    style 穷举保障 fill:#e8f5e9
    style E1 fill:#ffcdd2
    style E2 fill:#c8e6c9
```

读图要点：这张图的关键在"检查穷举性"这一步是**编译器**在做——不是测试覆盖、不是 code review 兜底。§2.2 代码注释里"新增 Aborted 状态后所有 switch 编译报错"就是它的实战效果。

### 2.3 状态转换的守卫

```java
public class StateMachine {

    public AgentState transition(AgentState current, Event event) {
        return switch (current) {
            case Idle idle when event instanceof UserMessageEvent um ->
                new Thinking(
                    idle.sessionId(),
                    Instant.now(),
                    um.content(),
                    0,
                    10
                );

            case Thinking t when event instanceof ToolDecisionEvent td ->
                new ToolExecuting(
                    t.sessionId(),
                    Instant.now(),
                    td.toolName(),
                    td.callId(),
                    td.arguments()
                );

            case Thinking t when event instanceof FinalAnswerEvent fa ->
                new Completed(
                    t.sessionId(),
                    Instant.now(),
                    fa.answer(),
                    Duration.between(t.enteredAt(), Instant.now()).toMillis(),
                    fa.tokens()
                );

            case Thinking t when event instanceof ApprovalRequiredEvent ar ->
                new WaitingApproval(
                    t.sessionId(),
                    Instant.now(),
                    ar.action(),
                    ar.reason(),
                    ar.approver()
                );

            case ToolExecuting te when event instanceof ToolResultEvent tr ->
                new Thinking(
                    te.sessionId(),
                    Instant.now(),
                    "工具 " + te.toolName() + " 返回结果",
                    0,
                    10
                );

            case ToolExecuting te when event instanceof ToolErrorEvent terr ->
                new Failed(
                    te.sessionId(),
                    Instant.now(),
                    "工具 " + te.toolName() + " 执行失败: " + terr.error(),
                    terr.cause(),
                    terr.retryable
                );

            // 非法转换
            default -> throw new IllegalStateTransitionException(
                "无法从 " + current.getClass().getSimpleName()
                + " 处理事件 " + event.getClass().getSimpleName()
            );
        };
    }
}
```

> ★ 穷举提示：上面 `transition` 末尾的 `default` 是为了兜住"状态合法、但事件不匹配"的组合，代价是——将来新增状态时这个 switch **不会**编译报错，新状态会静默落进 default。要保留穷举守护，把非法事件的兜底**下沉到每个 case 分支内部**（每个状态分支自己 throw），让最外层 switch 保持无 default；判据与对照见 00 篇 §3.5。

### 2.4 `case null`、总模式与支配规则

密封层级的 switch 还有几个常被忽略的细节（JDK 21 实测）：

1. **null 不会自动兜底**：`switch (state)` 的 selector 为 null 且没有 `case null` 时，运行时直接抛 `NullPointerException`——穷举性检查管的是"类型分支"，不管 null。
2. **`case null` 可以单独写，也可以和 default 合并**：`case null -> "null"` 或 `case null, default -> "null-or-其他"`（JDK 21 支持，实测输出正确）。只有确实把 null 当合法输入时才写；否则让 NPE 暴露调用方 bug 更诚实。
3. **总模式（total pattern）也是"兜底"**：`case AgentState s -> ...` 能编译且覆盖全部，但它和 default 一样会让"新增子类型"失去编译提醒。它必须放在最后，放在前面会报 `此 case 标签由前一个 case 标签支配`。
4. **父类型分支可以一次覆盖整棵子树**：`case RequestMessage req -> ...` 会覆盖 `RequestMessage` 的全部 permitted 子类型，不需要逐个列出——这是 §4.2 多层路由能写得这么短的原因。

一句话：想要穷举守护，就**只写具体子类型、不写 default/总模式、显式处理 null**（若 null 合法）。


## 3. 密封类在事件溯源中的应用

### 3.1 领域事件的密封层级

事件溯源（Event Sourcing）是 Agent 系统的常见模式——所有状态变化以事件形式记录。密封类让事件类型完整可控：

```java
// 所有 Agent 生命周期事件的密封接口
public sealed interface AgentEvent
    permits UserInputEvent, LLMCallEvent, ToolCallEvent, ToolResultEvent,
            StateTransitionEvent, MemoryUpdateEvent, ErrorEvent {

    String eventId();
    String sessionId();
    Instant timestamp();
}

// 用户输入事件
public record UserInputEvent(
    String eventId, String sessionId, Instant timestamp,
    String userMessage,
    Map<String, String> metadata
) implements AgentEvent {}

// LLM 调用事件
public record LLMCallEvent(
    String eventId, String sessionId, Instant timestamp,
    String model,
    int inputTokens,
    int outputTokens,
    long latencyMs,
    double cost
) implements AgentEvent {}

// 工具调用事件
public record ToolCallEvent(
    String eventId, String sessionId, Instant timestamp,
    String toolName,
    Map<String, Object> arguments
) implements AgentEvent {}

// 工具返回事件
public record ToolResultEvent(
    String eventId, String sessionId, Instant timestamp,
    String toolName,
    String result,
    boolean success
) implements AgentEvent {}

// 状态转换事件
public record StateTransitionEvent(
    String eventId, String sessionId, Instant timestamp,
    String fromState,
    String toState,
    String reason
) implements AgentEvent {}

// 记忆更新事件
public record MemoryUpdateEvent(
    String eventId, String sessionId, Instant timestamp,
    String operation,    // ADD / UPDATE / DELETE
    String memoryKey,
    String memoryValue
) implements AgentEvent {}

// 错误事件
public record ErrorEvent(
    String eventId, String sessionId, Instant timestamp,
    String errorCode,
    String errorMessage,
    boolean retryable
) implements AgentEvent {}
```

### 3.2 事件处理器的穷举式分发

```java
@Component
public class AgentEventProcessor {

    private final MeterRegistry meters;

    // 穷举所有事件类型——新增事件类型时编译器强制处理
    public void process(AgentEvent event) {
        switch (event) {
            case UserInputEvent e -> {
                meters.counter("agent.user_input",
                    "session", e.sessionId()).increment();
            }
            case LLMCallEvent e -> {
                meters.counter("agent.llm.tokens",
                    "model", e.model(),
                    "direction", "input").increment(e.inputTokens());
                meters.counter("agent.llm.tokens",
                    "model", e.model(),
                    "direction", "output").increment(e.outputTokens());
                meters.timer("agent.llm.latency",
                    "model", e.model()).record(e.latencyMs(), TimeUnit.MILLISECONDS);
            }
            case ToolCallEvent e -> {
                meters.counter("agent.tool.call",
                    "tool", e.toolName()).increment();
            }
            case ToolResultEvent e -> {
                meters.counter("agent.tool.result",
                    "tool", e.toolName(),
                    "success", String.valueOf(e.success())).increment();
            }
            case StateTransitionEvent e -> {
                // 记录状态转换审计日志
                auditLog.record(e);
            }
            case MemoryUpdateEvent e -> {
                // 同步记忆更新
                memoryStore.apply(e);
            }
            case ErrorEvent e -> {
                meters.counter("agent.error",
                    "code", e.errorCode(),
                    "retryable", String.valueOf(e.retryable())).increment();
                errorLog.record(e);
            }
        }
    }
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 事件溯源["密封类事件溯源架构"]
        E1["AgentEvent<br/>（sealed interface）"]
        E1 --> E2["UserInputEvent"]
        E1 --> E3["LLMCallEvent"]
        E1 --> E4["ToolCallEvent"]
        E1 --> E5["ToolResultEvent"]
        E1 --> E6["StateTransitionEvent"]
        E1 --> E7["MemoryUpdateEvent"]
        E1 --> E8["ErrorEvent"]

        E2 --> P["EventProcessor<br/>switch (穷举)"]
        E3 --> P
        E4 --> P
        E5 --> P
        E6 --> P
        E7 --> P
        E8 --> P

        P --> M["Micrometer Metrics"]
        P --> A["Audit Log"]
        P --> S["Memory Store"]
        P --> L["Error Log"]
    end

    style 事件溯源 fill:#e8f5e9
```

读图要点：左边 7 类事件 = `permits` 清单，中间一个穷举 switch = §3.2 的处理器，右边 4 个出口 = 指标/审计/记忆/错误各归各的观测通道。新增事件类型时，编译器会逼着你在中间那层补分支——事件不会"静默没人处理"。


## 4. 密封类 + Record + Pattern Switch 三位一体

### 4.1 完整示例：Agent 消息协议

```java
// ==== 密封接口：Agent 间通信消息 ====
public sealed interface AgentMessage
    permits RequestMessage, ResponseMessage, ErrorMessage, ControlMessage {

    UUID messageId();
    String fromAgent();
    String toAgent();
    Instant sentAt();
}

// 请求类消息
public sealed interface RequestMessage extends AgentMessage
    permits QueryRequest, ActionRequest, DelegateRequest {}

public record QueryRequest(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    String query,
    Map<String, String> context
) implements RequestMessage {}

public record ActionRequest(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    String action,
    Map<String, Object> parameters
) implements RequestMessage {}

public record DelegateRequest(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    String task,
    String deadline,
    int priority
) implements RequestMessage {}

// 响应类消息
public sealed interface ResponseMessage extends AgentMessage
    permits SuccessResponse, PartialResponse {}

public record SuccessResponse(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    UUID inReplyTo,
    Object result
) implements ResponseMessage {}

public record PartialResponse(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    UUID inReplyTo,
    Object partialResult,
    boolean isFinal
) implements ResponseMessage {}

// 错误消息
public record ErrorMessage(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    UUID inReplyTo,
    String errorCode,
    String errorMessage
) implements AgentMessage {}

// 控制消息
public sealed interface ControlMessage extends AgentMessage
    permits PingMessage, ShutdownMessage {}

public record PingMessage(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt
) implements ControlMessage {}

public record ShutdownMessage(
    UUID messageId, String fromAgent, String toAgent, Instant sentAt,
    String reason,
    int gracePeriodSeconds
) implements ControlMessage {}
```

### 4.2 消息路由：层层解构

```java
public class MessageRouter {

    // 第一层：大类型分发
    public Mono<Void> route(AgentMessage message) {
        return switch (message) {
            case RequestMessage req -> handleRequest(req);
            case ResponseMessage res -> handleResponse(res);
            case ErrorMessage err -> handleError(err);
            case ControlMessage ctrl -> handleControl(ctrl);
        };
    }

    // 第二层：子类型分发（RequestMessage 的子类仍然密封）
    private Mono<Void> handleRequest(RequestMessage req) {
        return switch (req) {
            case QueryRequest q -> processQuery(q);
            case ActionRequest a -> processAction(a);
            case DelegateRequest d -> processDelegation(d);
        };
    }

    private Mono<Void> handleResponse(ResponseMessage res) {
        return switch (res) {
            case SuccessResponse s -> completeFuture(s);
            case PartialResponse p -> {
                updatePartialResult(p);
                if (!p.isFinal()) {
                    yield Mono.empty();  // 等待更多部分结果
                } else {
                    yield completeFuture(p);
                }
            }
        };
    }

    private Mono<Void> handleControl(ControlMessage ctrl) {
        return switch (ctrl) {
            case PingMessage ping -> sendPong(ping);
            case ShutdownMessage shutdown -> gracefulShutdown(shutdown);
        };
    }
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 多层分发["密封类多层模式匹配"]
        M["AgentMessage"]
        M --> L1{"第一层 Switch"}
        L1 -->|"RequestMessage"| RQ["handleRequest()"]
        L1 -->|"ResponseMessage"| RS["handleResponse()"]
        L1 -->|"ErrorMessage"| ER["handleError()"]
        L1 -->|"ControlMessage"| CT["handleControl()"]

        RQ --> L2{"第二层 Switch"}
        L2 -->|"QueryRequest"| Q["processQuery()"]
        L2 -->|"ActionRequest"| A["processAction()"]
        L2 -->|"DelegateRequest"| D["processDelegation()"]

        RS --> L3{"第二层 Switch"}
        L3 -->|"SuccessResponse"| SF["completeFuture()"]
        L3 -->|"PartialResponse"| PF["updatePartial()"]

        CT --> L4{"第二层 Switch"}
        L4 -->|"PingMessage"| PG["sendPong()"]
        L4 -->|"ShutdownMessage"| SD["gracefulShutdown()"]
    end

    style 多层分发 fill:#e8f5e9
```

每一层 switch 都有编译时穷举保障。新增任何消息子类型，编译器会指出所有遗漏的 switch 分支。

### 4.3 包级可见性：JSON 能通，Java 侧未必能穷举

"public sealed interface + 包私有 record 实现"是很常见的封闭 API 写法：外部能拿到 `Shape`，但不能 new 具体实现。它在两个边界上的表现完全不同（JDK 21 + Jackson 实测）：

| 场景 | 结果 |
|------|------|
| 同包内 switch 穷举 `Circle/Square` | 正常编译、穷举检查生效 |
| 跨包 switch 写 `case p.Circle c` | 编译错：`Circle 在 p 中不是公共的; 无法从外部程序包中对其进行访问` |
| 跨包只写 `default` 或总模式 `case Shape s` | 能编译，但**失去按子类型的穷举检查** |
| 跨包 Jackson 反序列化 `{"@type":"circle",...}` | 成功——Jackson 用反射实例化包私有 record，能拿到 `p.Circle` |

结论：**JSON 边界能通 ≠ Java 侧能穷举**。如果这个契约的使用方需要"新增子类型就编译报错"，子类型就必须对使用方可见（public，且按铁律 8.1 一文件一个）；如果就是要隐藏实现，那就接受使用方只能写 default/总模式，改为在接口上提供操作（把 `area()` 这类行为放进接口，让每个实现自己实现），而不是依赖外部 switch。


## 5. 密封类在结构化输出中的角色

### 5.1 多态结构化输出

LLM 可能返回不同类型的结构化结果。用密封类建模：

```java
public sealed interface ExtractionResult
    permits PersonExtraction, OrganizationExtraction, EventExtraction {}

public record PersonExtraction(
    String name, Integer age, String email, String organization
) implements ExtractionResult {}

public record OrganizationExtraction(
    String name, String industry, int employeeCount, String headquarters
) implements ExtractionResult {}

public record EventExtraction(
    String title, LocalDate date, String location, List<String> participants
) implements ExtractionResult {}
```

### 5.2 与 Spring AI 的配合

Spring AI 的 `entity()` 方法配合密封类时，需要在 Prompt 中指明返回哪种子类型。Spring AI 2.0 支持通过 `@JsonTypeInfo` 注解处理多态：

```java
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "@type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = PersonExtraction.class, name = "person"),
    @JsonSubTypes.Type(value = OrganizationExtraction.class, name = "organization"),
    @JsonSubTypes.Type(value = EventExtraction.class, name = "event")
})
public sealed interface ExtractionResult
    permits PersonExtraction, OrganizationExtraction, EventExtraction {}
```

这张表回答：`@JsonTypeInfo` 与 `@JsonSubTypes` 每个属性的类型与默认值——多态反序列化配错属性时按表排查（jackson-annotations 2.21 `javap` 反汇编注解 `AnnotationDefault` 实证）。

**`@JsonTypeInfo`**（标在密封接口上，告诉 Jackson 用什么字段区分子类型）：

| 属性 | 类型 | 必填 | 默认值 | 作用 |
|------|------|------|--------|------|
| `use` | `JsonTypeInfo.Id` | 是 | —（无默认） | 类型标识形态；`Id.NAME` = 人类可读名字（配合 `@JsonSubTypes` 的 `name`），`Id.CLASS` = 全限定类名 |
| `include` | `JsonTypeInfo.As` | 否 | `As.PROPERTY` | 标识放哪；`As.PROPERTY` = 作为 JSON 属性（正文即此形态） |
| `property` | `String` | 否 | `""` | 属性名；正文显式指定为 `"@type"` |
| `visible` | `boolean` | 否 | `false` | 反序列化时类型标识是否也参与目标类型的属性绑定 |
| `defaultImpl` | `Class<?>` | 否 | 不启用兜底 | 未匹配任何子类型时的兜底实现类 |
| `requireTypeIdForSubtypes` | `OptBoolean` | 否 | `OptBoolean.DEFAULT` | 是否强制子类型必须携带类型标识（jackson-annotations 2.21 实证存在） |

**`@JsonSubTypes`**（列出全部允许的子类型）与其嵌套注解 **`@JsonSubTypes.Type`**（每个子类型一行）：

| 注解属性 | 类型 | 必填 | 默认值 | 作用 |
|----------|------|------|--------|------|
| `@JsonSubTypes.value` | `Type[]` | 是 | — | 子类型清单 |
| `@JsonSubTypes.failOnRepeatedNames` | `boolean` | 否 | `false` | 子类型名重复是否报错 |
| `Type.value` | `Class<?>` | 是 | — | 子类型的 Class 对象 |
| `Type.name` | `String` | 否 | `""` | 该子类型的标识名（`Id.NAME` 时即写进 `@type` 字段的值） |

### 5.3 落地清单：sealed + record + JSON 的三处联动

多态 JSON 不是只加两个注解就完事。新增一个子类型时，要同步改**四处**，漏一处就是线上事故：

| 位置 | 要做什么 | 漏了会怎样 |
|------|---------|-----------|
| 文件布局 | 新建 `XxxRecord.java`，一个 public 类型一个文件 | 多个 public 类型塞一个文件直接编译错（铁律 8.1） |
| 密封契约 | 接口 `permits` 加新类型 | 编译错：`类不得扩展密封类 ... 未列在其 'permits' 子句中`（§1.4） |
| Jackson 注册 | `@JsonSubTypes` 加 `@Type(value=..., name=...)` | **序列化能过、反序列化失败**（实测见下） |
| 消费方 switch | 补分支（无 default 时编译器会逼你） | 编译错（这正是我们要的） |

第三行最隐蔽。实测（Jackson 2.21.4 / 3.1.4 行为一致）：`permits` 有两个子类，但 `@JsonSubTypes` 只登记了一个——

```text
序列化未登记子类型: {"@type":"Square2","side":1.0}   ← 居然成功，type 用了简单类名
反序列化未登记子类型失败 -> InvalidTypeIdException    ← 读回来就炸
```

因为 Jackson 序列化时能按运行时类型兜底写类名，但反序列化只认 `@JsonSubTypes` 登记表。**测试必须覆盖"每个子类型各一次 round-trip"**，只测一个子类型会漏掉这种半通状态。

其他落地要点：① `@JsonTypeInfo` 标在**密封接口**上，不是每个 record 上；② 优先 `Id.NAME` 而不是 `Id.CLASS`——后者把全限定类名写进 JSON，改包名/类名就破坏历史数据；③ 未知 `@type` 与缺 `@type` 都抛 `InvalidTypeIdException`（实测），需要兜底时用 `defaultImpl`，但要明确兜底类型是否真的语义安全；④ 不要指望 `entity()` 自动生成的 Schema 把多态的所有合法 `@type` 都表达清楚——Prompt 里应显式列出允许的取值，否则模型可能编一个没登记的名字。


## 6. 密封类的设计原则

### 6.1 何时使用密封类

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    Q{"类型层级是否<br/>封闭且可枚举？"}
    Q -->|"是"| S["使用 sealed"]
    Q -->|"否，需要开放扩展"| NS["使用 non-sealed 或普通接口"]

    S --> Q2{"子类是否都是<br/>不可变数据？"}
    Q2 -->|"是"| RS["sealed interface + record<br/>（最佳实践）"]
    Q2 -->|"否，子类有行为"| RC["sealed interface + class"]

    style S fill:#c8e6c9
    style NS fill:#fff3e0
```

**适合密封类的场景**：
- Agent 状态机（状态数量固定）
- 事件类型（领域事件可枚举）
- 消息协议（通信消息类型固定）
- 配置选项（有限选项集合）
- API 响应类型（有限响应模式）

**不适合的场景**：
- 面向用户的插件接口（用户需要自由扩展）
- 开源库的核心 SPI（使用者需要实现）

### 6.2 sealed interface + record 的黄金组合

```java
// 最佳实践：sealed interface 做类型约束，record 做数据载体
public sealed interface Shape permits Circle, Rectangle, Triangle {}

public record Circle(double radius) implements Shape {}
public record Rectangle(double width, double height) implements Shape {}
public record Triangle(double a, double b, double c) implements Shape {}

// area 计算穷举所有形状——新增形状时编译器提醒
public double area(Shape shape) {
    return switch (shape) {
        case Circle c -> Math.PI * c.radius() * c.radius();
        case Rectangle r -> r.width() * r.height();
        case Triangle t -> {
            double s = (t.a() + t.b() + t.c()) / 2;
            yield Math.sqrt(s * (s - t.a()) * (s - t.b()) * (s - t.c()));
        }
    };
}
```

这就是 **代数数据类型（Algebraic Data Type, ADT）** 在 Java 中的实现——"或类型"（sealed interface 表示"或"）+ "和类型"（record 表示"和"），是函数式编程中经过数十年验证的建模方式。


## 适用场景与不适用场景
**适用场景**：Agent 状态机/事件类型的封闭层级建模（编译器强制穷举 switch——漏分支直接编译报错）；对外契约的「实现集受控」声明（SDK 不允许第三方乱继承）。
**不适用场景**：开放扩展点的插件体系（恰好相反——插件要允许第三方实现，用普通接口 + non-sealed 或 SPI）；层级会频繁增员的领域（sealed 的 permits 清单每次增员都要改接口文件 + 全量交叉编译，频繁变更时收益为负——布局纪律见 CLAUDE.md「Java 可见性与文件布局铁律」）。

## 7. 总结

密封类为 Java 的类型系统补上了"受控继承"这一块拼图。在 Agent 架构中，它的价值集中在三个方面：

1. **状态机穷举安全**：Agent 状态用密封接口建模，switch 处理所有状态，新增状态时编译器强制更新所有处理逻辑
2. **事件溯源类型安全**：领域事件用密封层级建模，事件处理器穷举所有事件类型，杜绝运行时遗漏
3. **消息协议完整性**：Agent 间通信消息用密封类层级，路由器层层解构，保证消息处理不遗漏

密封类 + Record + Pattern Switch 是 Java 21 提供的"三位一体"——它们不是孤立的新特性，而是**代数数据类型（ADT）**在 Java 中的完整实现。在 Agent 系统的每一层——状态、事件、消息、配置——这套组合都能带来编译时类型安全和运行时可靠性。


### 合上书自测

1. `final`、`sealed`、`non-sealed` 三个修饰符分别给子类留下多大的扩展空间？
2. 什么时候 `permits` 子句可以省略？子类跨文件/跨包时必须怎么写？
3. `@JsonTypeInfo` 的哪个属性必填、没有默认值？`include` 的默认值是什么？
4. 为什么"面向用户的插件接口"和"开源库的核心 SPI"不适合 sealed？判断标准是什么？
5. sealed interface + record 的组合对应函数式编程里的什么概念？它给 switch 带来哪项编译期保障？
6. 直接子类漏写 final/sealed/non-sealed、permits 漏列/多列/重复，各会得到什么编译错误？（§1.4）
7. `permits` 和 `@JsonSubTypes` 都登记了子类型，只漏了后者会怎样？为什么测试必须每个子类型各做一次 round-trip？（§5.3）
