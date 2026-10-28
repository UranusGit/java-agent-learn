# 源码深读：ReActAgent 主循环与事件管线

> **定位**：源码深读系列第 1 篇——下钻到 `agentscope-core` 2.0.3 的 `ReActAgent.java`（全框架最大的单文件，5355 行），把 02/03/05 篇讲过的原理全部落到源码证据上：主循环怎么转、事件从哪里发出来、流式 chunk 怎么聚合、中断怎么传播。读者画像与时机：**初学者不必第一遍就读本篇**——02/03 篇的"行为描述"先用起来；当你遇到"事件顺序为什么这样""中断到底停在哪""状态会不会串"这类行为层答不了的问题时，回来读本篇找答案，收益最大。读法提示：§2 的分区地图先看（5355 行不可怕，它是六个功能区的组合），§5 主循环是核心，引用的行号随版本会漂移、方法名是稳定锚。前置阅读：[教程 26-AgentScopeJava框架/02-消息模型与事件流]、03 篇（ReActAgent 内核）、05 篇（中间件五阶段）。实证基线：本地 sources jar `agentscope-core-2.0.3-sources.jar`（与 jar 字节码严格同源），行号引用以解压后的源码为准。

## 1. 为什么值得下钻这 5355 行

02 篇给了 31 种事件的表，03 篇给了 ReAct 循环的图，但都停在"行为描述"层。有一个问题只有源码能回答：**`call()` 返回一个 `Mono<Msg>`，`streamEvents()` 返回一个 `Flux<AgentEvent>`，两个入口行为一致——它们是两套实现，还是同一套内核？**

答案是后者，而且实现方式相当精巧：`streamEvents` 是主路径，`call()` 是它的"折叠"（把事件流折叠回最终消息）。理解这一点，事件时序、中间件挂点、并发语义全部贯通。本篇读完你将能回答：

1. `AgentStartEvent` 为什么总是事件流第一个、`AgentResultEvent` 为什么紧贴 `AgentEndEvent`？
2. 一次推理的多个 chunk 怎么拼回一条 `AssistantMessage`？工具调用的参数 JSON 是流式拼的吗？
3. `interrupt(userId, sessionId)` 怎么做到只打断一个会话、不误伤同实例上的其他并发调用？
4. 权限 ASK 之后调用返回了，下次调用怎么"续上"？断点在哪、续点在哪？

先补一个读源码的常识：**sources jar** 是官方打包的"带原始 .java 源码的 jar"（与字节码 jar 同一次构建产出，内容严格一致）——比反编译字节码靠谱得多，变量名注释全在。本篇引用的行号来自解压后的源码文件。

**源码导航**（本篇引用的文件均在 `io/agentscope/core/` 下）：

| 文件 | 行数 | 职责 |
|---|---|---|
| `ReActAgent.java` | 5355 | 主循环 + 事件管线 + 状态槽位 + 中断（本篇主角） |
| `agent/accumulator/ReasoningContext.java` | 309 | 单轮推理的 chunk 聚合器 |
| `agent/accumulator/TextAccumulator.java` 等 3 个 | 60-322 | 文本/思考/工具调用三类累积器 |
| `event/AgentEventEmitter.java` | 97 | 跨 Agent 事件转发的函数式接口 |

> 版本提示：本文行号对应 2.0.3 sources jar。升级版本后行号会漂移，但方法名与结构（§2 的分区地图）是稳定的对照锚。

## 2. 大类解剖：5355 行的分区地图

`ReActAgent` 是一个"巨型单类"——不拆它，先给它画地图。按行号分区：

ReActAgent.java 全文 5355 行按职责切成六个区段，行号区间就是阅读顺序：

| 行号区段 | 内容 |
|---------|------|
| **构造期** L215-L475 | 字段装配 + 隐式中间件 + 停机状态保存器绑定 |
| **状态槽位层** L397-L702 | slotKey 槽位定位、loadOrCreate 三层加载、persistAgentStateCas 乐观锁 |
| **公共入口** L846-L1183 | call() 6 重载、stream() / streamEvents() 8 重载、interrupt() 7 重载 |
| **结构化输出** L1239-L1633 | 原生 JSON Schema 路、工具兜底路（generate_response） |
| **CallExecution 与主循环** L1638-L3968 | CallExecution 每调用作用域、reasoning → acting 循环、summarizing 收尾 |
| **状态管理公共 API** L3969-L5355 | getAgentState / clearContext / setPermissionMode / Builder |

先按这张表建立"哪段在哪"的空间感，再按行号顺序精读——注意主循环区段独占约 2300 行（近半篇幅），是本篇的主战场；构造期与状态槽位层行号有交叠（L397-L475 双属），正说明槽位层的三个方法在构造期就被绑定进字段。

**读这个类的正确姿势**：不要从头读到尾——先读 `CallExecution`（L1638）理解"每次调用一个作用域"（作用域 = 一次调用的全部私人行李：状态、身份、事件出口都在这个包里，调用结束整体丢弃），再读主循环三方法（`reasoning`/`acting`/`summarizing`），最后回头补入口与结构化输出。构造器里藏着两个容易漏掉的暗桩，先看它们。

❓ 一问自查：为什么要先读 `CallExecution` 再读主循环？（答案：主循环三方法全部是 `CallExecution` 的内部方法——不先知道"这些方法操作的状态都在每调用一个的作用域里"，读循环时会把字段误当成 Agent 级共享状态，并发模型就全理解错了。）

### 2.1 暗桩一：`GracefulShutdownMiddleware` 是框架偷偷挂的

构造器 L341-344：

```java
// ReActAgent.java L341-344（2.0.3 sources，节选）
List<MiddlewareBase> mws = new ArrayList<>();
mws.add(new GracefulShutdownMiddleware(shutdownManager));   // ← 框架隐式插入，永远第一个
mws.addAll(builder.middlewares);
this.middlewares = List.copyOf(mws);
```

这行代码解释了 18 篇的一个现象：**你从来没有手动配过停机中间件，但停机排水就是生效的**——因为它在构造器里被强制插到链头。05 篇讲过 `order()` 数值大者外层，而这里走的是"列表顺序 + 链构建"的组合：隐式中间件占据了管道最外层的物理位置。给我们的架构启示：**框架级横切能力（停机、观测）应该由框架自己保证挂载，而不是寄希望于用户配置正确**。

### 2.2 暗桩二：停机时的逐会话 CAS 保存

构造器 L359-390 把一个"状态保存器"绑到 `GracefulShutdownManager` 上：

```java
// ReActAgent.java L367-389（节选，注释有删节）
agentState -> {
    String slot = slotKey(agentState.getUserId(), agentState.getSessionId());
    long expected = slotVersions.getOrDefault(slot, AgentStateStore.UNVERSIONED);
    long newVersion = stateStore.saveIfVersion(
            uid, sid, "agent_state", agentState, expected);      // ← CAS 写
    if (newVersion == AgentStateStore.UNVERSIONED && stateStore.supportsVersioning()
            && expected != AgentStateStore.UNVERSIONED) {
        stateConflictCount.incrementAndGet();                     // ← 冲突计数器
        log.warn("Shutdown state save skipped due to concurrent modification ...");
    }
}
```

三个信息点：① 停机保存**精确到 `(userId, sessionId)` 槽位**，不是"最后一个活跃调用"——源码注释明说是为了并发正确性；② 保存走 `saveIfVersion` 乐观锁；③ CAS 冲突说明**会话已被别的副本接管**，此时放弃覆盖（只 warn + 计数）。这就是 18 篇"任意副本可接任意会话"在停机场景的最后一环：旧副本退出时不覆盖新副本已写入的状态。

## 3. 双入口统一内核：`buildAgentStream`

现在回答 §1 的问题。`streamEvents(List<Msg>, RuntimeContext)` 的实现只有一行（L1138-1140）：

```java
// ReActAgent.java L1138-1140
public Flux<AgentEvent> streamEvents(List<Msg> msgs, RuntimeContext context) {
    return buildAgentStream(msgs, context, this::doCall);
}
```

而 `call()` 家族最终走 `callInternal`（L1012），其内部同样汇入 `buildAgentStream`——把事件流折叠成 `Mono<Msg>`。**唯一内核，两种消费形态**。内核长这样（L1038-1098，删节注释）：

```java
// ReActAgent.java L1038-1098（核心结构节选）
private Flux<AgentEvent> buildAgentStream(
        List<Msg> msgs, RuntimeContext context, Function<List<Msg>, Mono<Msg>> doCallFn) {
    String replyId = UUID.randomUUID().toString().replace("-", "");
    Function<AgentInput, Flux<AgentEvent>> core = input ->
        Flux.<AgentEvent>create(sink -> {
            sink.next(new AgentStartEvent(null, replyId, getName()));       // ① 首事件
            Mono<Msg> lifecycle = runLifecycle(input.msgs(), doCallFn);     // ② 真正的生命周期
            Disposable lifecycleDisposable = lifecycle
                .contextWrite(c -> c.put(EVENT_SINK_KEY, sink))             // ③ 事件出口挂进 Reactor Context
                .contextWrite(c -> isSubagentBusPath ? c
                        : c.put(AgentEventEmitter.CONTEXT_KEY,
                                (AgentEventEmitter) sink::next))            // ④ 工具侧发射器
                .doFinally(signal -> {
                    sink.next(new AgentEndEvent(replyId));                  // ⑤ 终事件（成功路径可送达）
                    sink.complete();
                })
                .subscribe(finalMsg -> sink.next(new AgentResultEvent(finalMsg)),  // ⑥ 结果事件
                           sink::error);
            sink.onCancel(lifecycleDisposable);                             // ⑦ 取消即打断
        }, FluxSink.OverflowStrategy.BUFFER);
    return MiddlewareChain.build(middlewares, this, context, MiddlewareBase::onAgent, core)
            .apply(new AgentInput(msgs == null ? List.of() : msgs));        // ⑧ onAgent 链包裹
}
```

七个设计决策，逐个看（这一段是本篇含金量最高的部分——每条都是"为什么这样设计"的一手答案）：

1. **`Flux.create` + 内部 `subscribe`**：不是把 `Mono<Msg>` 直接转换，而是在一个手动泵（`FluxSink`）里订阅生命周期 Mono——这样"事件从深处的 reasoning/acting 冒出来"有了统一的物理出口；
2. **事件出口走 Reactor Context**（③ `EVENT_SINK_KEY`）：深处代码不持有 sink 引用，而是从上下文取——这是 WebFlux 铁律"禁止 ThreadLocal、用 Reactor Context"的框架内应用（本体系 [教程 04-Reactor响应式实操] 的同一原则）；
3. **`AgentEventEmitter.CONTEXT_KEY`**（④）：给工具代码一个 `emit(event)` 的口子（比如 `agent_spawn` 工具发 `SubagentExposedEvent`）——`@FunctionalInterface`，方法引用 `sink::next` 直接充当实现；
4. **`AgentEndEvent` 挂在 `doFinally`**（⑤）：完成、错误、取消三种信号都会触发 `doFinally` 这段代码——**但只有完成路径上 `AgentEndEvent` 能真正送达订阅方**：错误路径上 `sink::error` 先终止了 sink，随后 `doFinally` 里的 `sink.next` 被丢弃；取消路径上 sink 已取消，同样发不出去（2026-10-24 用 Reactor 3.8.6 最小程序实测：订阅方先收到 `onError`，再执行 `doFinally`）。所以"事件流有始有终"的准确版本是：**成功路径有 `AgentResultEvent` + `AgentEndEvent`；错误/取消路径以 Flux 的终止信号为准，别等 `AgentEndEvent`**（详见 §8.2）。
5. **`AgentResultEvent` 紧贴 `AgentEndEvent`**（⑥）：最终 `Msg` 只在结果事件里出现一次，成功路径专属；
6. **`sink.onCancel`**（⑦）：订阅方取消流 = 生命周期 Mono 被取消 = 下游模型 HTTP 流被取消——用户关页面即中止推理，链路零残留；
7. **`OverflowStrategy.BUFFER`**（无界缓冲）：事件生产速率不会被订阅方背压反压死——代价是慢消费者会积压内存（生产上 SSE 出口要自己加窗口/限速，呼应 13 篇）。

**子 Agent 分流**（L1065-1079 的 `isSubagentBusPath`）：如果当前 Reactor Context 里有 `SubagentEventBus.CONTEXT_KEY`（遗留的 `stream()` 路径），就不装 `CONTEXT_KEY`——否则子 Agent 事件会被错误吸进本流的 sink 再被过滤，"事件凭空消失"。这个防御性分支是 10 篇"子 Agent 事件转发"的底层护栏。

## 4. 一次调用的作用域：`CallExecution`

主循环不是类字段上的方法，而是**内部类 `CallExecution` 的方法**（L1638 起）——每次 `call()` 新建一个实例，绝大多数可变状态收在作用域里，`ReActAgent` 实例本身不携带会话状态（这是 18 篇"多副本无状态扩展"的源码根据；共享 Toolkit 与 `activeRc` 的例外见 §8.4）。作用域字段表：

| 字段 | 类型 | 职责 |
|---|---|---|
| `state` | `AgentState` | 本次调用的状态快照（对话历史/权限/工具组） |
| `loadedVersion` / `loadedContextSize` | `long` / `int` | 载入时的存储版本与上下文大小——CAS 与 `APPEND_MERGE` 冲突策略的基准 |
| `permissionEngine` | `PermissionEngine` | 本次调用的权限判定器 |
| `systemMsg` | `Msg` | 每调用一份的系统消息（PreCall 产出，跨阶段传递） |
| `eventSink` | `FluxSink<AgentEvent>` | 事件出口（从 Reactor Context 绑定，§3） |
| `externalEventEmitter` | `AgentEventEmitter` | 父 Agent 注入的转发发射器（子 Agent 场景，优先级低于 sink） |
| `rc` | `RuntimeContext` | 本次调用的身份与元数据 |
| `soTool` / `soCompleted` / `soResultMsg` | — | 结构化输出兜底工具的私有三件套（挂在作用域而非共享 Toolkit，防并发串台） |

作用域与单例的边界一张图钉住——读图引导：实线是每次调用私有的"作用域行李"，虚线指向全体调用共享的单例资产；**哪些东西天生并发安全、哪些要靠串行门与 CAS 保护**，一图分清。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    CE["CallExecution<br/>（每调用一个作用域）"] --> F1["state：AgentState 快照"]
    CE --> F2["loadedVersion / loadedContextSize<br/>（CAS 基准）"]
    CE --> F3["permissionEngine / systemMsg<br/>/ eventSink / rc"]
    CE -.读取单例共享件.-> RA["ReActAgent 单例<br/>middlewares 洋葱 · model · toolkit<br/>· AgentStateStore"]
```

**并发语义**：两个用户同时调同一个 Agent = 两个 `CallExecution` + 两个 `AgentState` 副本，互不可见；落库时才在存储层用版本号裁决（23 篇展开 CAS 细节）。**但有一处重要补充（22 篇 §7 源码实证）**：**同一会话**的两个并发调用不会产生两个并行作用域——`AgentBase.runLifecycle` 的同会话串行门（`serializeOnKey`，以 `(userId, sessionId)` 槽位为 key 的无锁 FIFO 链）让它们排队执行；不同会话才真正并行。同会话状态竞争在设计上就不可能发生，代价是同会话并发请求感受排队延迟。

### 4.1 `doCallInner`：五路分发——恢复语义的完整决策树

每次调用入口 `doCallInner(List<Msg> msgs)`（L1730-1794）先查上下文里有没有"悬而未决的工具调用"（`getPendingToolUseIds()`），按五路分发：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart TB
    IN["doCallInner(msgs)"] --> P{"上下文有 pending 工具调用?"}
    P -->|无| NORM["普通路：addToContext(msgs)<br/>→ coreAgent() 完整循环"]
    P -->|有| ASK{"有 ASKING 状态的工具?"}
    ASK -->|是| HITL["HITL 路：校验 msgs 里的<br/>ConfirmResults → resumeAgent()"]
    ASK -->|否| REC{"enablePendingToolRecovery?"}
    REC -->|开| PATCH["补写路：给孤儿调用合成<br/>错误结果 → 转普通路"]
    REC -->|关| RES{"msgs 为空?"}
    RES -->|是| RESUME["resume 路：直接 acting<br/>执行悬置工具"]
    RES -->|否| USER{"msgs 含 ToolResultBlock?"}
    USER -->|是| PROVIDED["用户提供路：校验后入上下文<br/>→ 视余量续 acting/循环"]
    USER -->|否| FAIL["抛 IllegalStateException<br/>（悬置且不可恢复）"]
```

这棵树就是 06 篇 HITL 与 03 篇"断点续跑"的源码本体。两个细节值得驻足：

- **HITL 校验在前、恢复补写在后**（L1751-1769 的注释明说）：ASKING 的工具必须等用户确认，自动补写不能抢跑——顺序反了会把"等人"变成"替人拒绝"；
- **关掉恢复又不给结果的调用直接抛异常**（L1789-1793）：`IllegalStateException` 列出全部 pending id——框架宁可不服务也不静默丢一致性。

## 5. 主循环三相位：reasoning → acting → summarizing

先把三相位串成一次 call 的方法级时序——读图引导：从上往下是完整调用链，前三步在入口层，第 4 步起进入 `CallExecution` 作用域；`loop` 框就是 reasoning → acting 的迭代体，三个出口（纯文本 / 权限 ASK / 轮数耗尽见 §5.4）都在图上：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant APP as 调用方
    participant RA as ReActAgent 入口层
    participant CE as CallExecution（每调用作用域）
    participant LLM as 模型（modelCallStream）
    participant TK as Toolkit

    APP->>RA: call(msgs, ctx)
    RA->>RA: buildAgentStream：生成 replyId + 事件 sink
    RA->>CE: onAgent 链 → runLifecycle → doCall，新建作用域
    CE->>CE: doCallInner 五路分发（§4.1 决策树）
    loop 每轮迭代（maxIters 封顶）
        CE->>LLM: reasoning：checkInterrupted → firePreReasoning → 流式推理
        LLM-->>CE: chunk 流（文本 / 思考 / 工具调用）
        CE->>CE: ReasoningContext 聚合 → runPostReasoningPipeline 五出口
        alt 产出工具调用
            CE->>CE: acting：evaluatePermissions 权限闸
            CE->>TK: runToolBatch 执行（ALLOW 批次）
            TK-->>CE: ToolResultBlock 写回上下文
        else 纯文本
            Note over CE: MODEL_STOP 收尾
        else 权限 ASK
            CE-->>RA: RequireUserConfirmEvent → 带 PERMISSION_ASKING 返回
        end
    end
    CE-->>RA: 最终 Msg（AgentResultEvent）
    RA-->>APP: AgentEndEvent（doFinally）→ 流终止
```

### 5.1 `reasoning(int iter, boolean ignoreMaxIters)`（L2294-2423）

推理相的骨架（源码结构重排，语义无损）：

```java
// ReActAgent.java L2294-2422（结构节选）
private Mono<Msg> reasoning(int iter, boolean ignoreMaxIters) {
    if (!ignoreMaxIters && iter >= maxIters) {
        return summarizing();                              // ① 迭代预算耗尽 → 总结相位
    }
    ReasoningContext context = new ReasoningContext(getName());
    return checkInterrupted()                              // ② 会话级中断检查点
        .then(hookDispatcher.firePreReasoning(
                state.contextMutable(), systemMsg, model.getModelName()))
        .flatMap(event -> {
            GenerateOptions options = /* hook 可改写 effectiveGenerateOptions */;
            List<Msg> modelInput = prependSystemMsg(
                    event.getInputMessages(), event.getSystemMessage());
            List<ToolSchema> tools = toolkit.getToolSchemas(
                    state.getToolContext().getActivatedGroups());   // ③ 只暴露激活组的工具
            if (soTool != null) { tools.add(buildSoToolSchema()); }  // ④ 兜底结构化工具（仅本次调用）
            Flux<AgentEvent> stream = MiddlewareChain.build(
                    middlewares, ReActAgent.this, rc,
                    MiddlewareBase::onReasoning, reasoningCore)     // ⑤ onReasoning 链
                .apply(new ReasoningInput(modelInput, tools, options));
            return stream.doOnNext(this::publishEvent)              // ⑥ 事件逐个外发
                .doOnNext(ev -> { if (ev instanceof RequestStopEvent rs)
                        stopRequested.compareAndSet(null, rs); })   // ⑦ 捕获中间件的停止请求
                .then(Mono.defer(() -> {
                    Msg finalMsg = context.buildFinalMessage();     // ⑧ chunk 聚合成最终消息
                    if (rs != null && finalMsg != null) {
                        state.contextMutable().add(finalMsg);       //    停止前先持久化
                        return Mono.just(finalMsg.withGenerateReason(rs.getGenerateReason()));
                    }
                    return Mono.justOrEmpty(finalMsg);
                }));
        })
        .onErrorResume(InterruptedException.class, error -> {       // ⑨ 中断时的部分成果策略
            boolean discard = state.interruptControl().getSource() == InterruptSource.SYSTEM
                && shutdownManager.getConfig().partialReasoningPolicy()
                        == PartialReasoningPolicy.DISCARD;
            if (!discard && context.buildFinalMessage() != null) {
                state.contextMutable().add(context.buildFinalMessage());  // 保住半截消息
            }
            return Mono.error(error);
        })
        .flatMap(msg -> /* MIDDLEWARE_STOP / PERMISSION_ASKING 短路，否则进 postReasoning 管线 */);
}
```

五个关键机制：

- **`ignoreMaxIters` 参数**：`gotoReasoning` 跳转（钩子要求"再推一轮"）时绕过预算检查——否则钩子会在预算耗尽时失效；
- **工具清单按激活组动态生成**（③）：`state.getToolContext().getActivatedGroups()`——04 篇 ToolGroup 的"运行期切换工具可见性"在这里兑现：**每一轮推理都重新解析可见工具**，不是构建时定死；
- **中断检查点在流上**（②）+ **模型流的每个 chunk 之间也会查**（`modelCallStream` L2541 的 `concatMap(chunk -> checkInterrupted().thenReturn(chunk))`）：中断信号最迟在下一个 chunk 边界生效，不用等整轮推理结束；
- **部分成果策略**（⑨）：`InterruptSource.SYSTEM`（停机）+ `DISCARD` 策略才丢弃半截消息，用户中断一律保留——停机重放时"重复输入去重"（L1731-1741 `checkAndClearShutdownInterruptedForState`）配合，构成 18 篇优雅停机的完整闭环；
- **`RequestStopEvent` 的"先持久化再返回"**（⑧）：中间件在推理中喊停时，已聚合的消息先进上下文——下一轮调用从 pending 工具调用续跑（§4.1 的恢复路），停止不丢上下文。

### 5.2 `runPostReasoningPipeline`：推理后的五个出口（L2426-2482）

`firePostReasoning` 钩子返回的事件决定了五条去路：① 钩子要求停止 → 带 `REASONING_STOP_REQUESTED` 返回；② 钩子要求 `gotoReasoning` → 注入消息后 `reasoning(iter + 1, true)` 跳回；③ `isFinished(msg)` → 完成；④ 消息既无工具调用又无可见文本（思考模型把答案全写进思考通道的病）→ 注入合成提醒后进 acting 旁路（实际是回环，见下）；⑤ 正常带工具调用 → `acting(iter)`。

`isFinished` 的判定（L3761-3774）：**无 `ToolUseBlock` 且有非空白 `TextBlock`**。空响应的处理是本文件里最有教学价值的一处（L2464-2471）：

```java
// ReActAgent.java L2464-2471（节选）
if (!hasToolCalls(eventMsg)) {
    log.warn("Final response has no visible content (empty reply) ...");
    state.contextMutable().add(buildEmptyResponseReminder());   // 合成 USER 提醒，持久化
}
```

`buildEmptyResponseReminder`（L3789-3801）造的是一条 `role=USER`、`name="system"`、带 `METADATA_SYNTHETIC=true` 与 `REMINDER_KIND="empty_response"` 的消息——源码注释特意对比：它与 `TaskReminderMiddleware` 的临时提醒不同，**这条提醒写进上下文并跨轮存活**，纠正信号持续可见。这是"自我反思"（08 篇）在内核层的实现：模型空答 → 框架替它看见问题 → 带着提醒再推一轮。

### 5.3 `acting(int iter)`（L2717-2811）与权限闸

行动相的结构：无 pending 工具 → 若近期调用全被拒绝则走 `emitAllToolsDeniedThroughMiddleware`（给中间件一个发 `AllToolsDeniedEvent`/喊停的机会，L3828）→ 否则直接 `executeIteration(iter + 1)` 回推理相；有 pending → `firePreActing` → **`onActing` 中间件链**包裹 `actingStream` → 按 `GenerateReason` 收尾。

`actingStream`（L2826-2889）里的权限闸是 HITL 的精确落点：

```java
// ReActAgent.java L2831-2887（结构节选）
Flux<AgentEvent> actingStream(List<ToolUseBlock> toolCalls, String replyId,
        AtomicReference<...> resultHolder) {
    return evaluatePermissions(toolCalls)                 // → PermissionGate(pendingAsk, autoDeniedIds)
        .flatMapMany(gate -> {
            // ALLOWED → 立即执行；DENIED → 合成 DENIED 结果；ASKING → 停下等人
            if (pending.isEmpty()) {
                return runToolBatch(toolCalls, autoDenied, replyId, resultHolder);
            }
            if (!autoDenied.isEmpty()) {
                writeAutoDeniedResults(toolCalls, autoDenied);   // 被拒结果就地写入，resume 不重判
            }
            persistPendingRequestReplyId(Msg.METADATA_CONFIRM_REQUEST_REPLY_ID, replyId);
            return Flux.just(
                new RequireUserConfirmEvent(replyId, pending),
                new RequestStopEvent("permission asking", GenerateReason.PERMISSION_ASKING));
        })
        .doOnNext(this::publishEvent);
}
```

06 篇的"权限三态"在源码里就是这样分流的：**ALLOW 进批次、DENY 合成 `ToolResultState.DENIED` 的结果块回写上下文（模型下一轮能看到"被拒了"）、ASK 发 `RequireUserConfirmEvent` + `RequestStopEvent` 让调用带 `PERMISSION_ASKING` 返回**。`writeAutoDeniedResults` 的"就地写入"防止恢复时重复评估——被拒过的不再问第二遍。

`runToolBatch`（L2916 起）执行批次时，denied 的工具直接合成 `ToolResultStartEvent → ToolResultTextDeltaEvent("Permission denied by rules") → ToolResultEndEvent(DENIED)` 三事件——**被拒调用在事件流里也有完整的三段式呈现**，前端不需要特殊分支。approved 的走 `executeToolCalls` + `toolkit.setInternalChunkCallback` 把工具产出的 chunk 转成 `ToolResultTextDeltaEvent`/`ToolResultDataDeltaEvent`（L2983-3029）——流式工具结果的外发通道就是它。

### 5.4 `summarizing()`（L3503-3582）：预算耗尽的体面收场

`maxIters` 用尽后：① 给所有未完成工具合成 `ToolResultBlock.error(...)` 错误结果入上下文（不留悬置）；② 发 `ExceedMaxItersEvent`；③ **不带工具 schema** 再调一次模型做总结（`summaryStream` → `ModelCallInput(messages, List.of(), ...)`，L3611——空工具列表是刻意的：总结轮禁止再调工具，防无限循环）；④ 结果标 `GenerateReason.MAX_ITERATIONS`。03 篇"maxIters 收敛防失控"的机制本体在此。

## 6. 流式聚合管线：chunk 怎么变成消息

主循环的"组装车间"是 `ReasoningContext`（`agent/accumulator/ReasoningContext.java`，309 行）——单轮推理一个实例，内含三个累积器：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    CH["模型 chunk<br/>ChatResponse"] --> PC["ReasoningContext<br/>processChunk()"]
    PC --> TA["TextAccumulator"]
    PC --> THA["ThinkingAccumulator"]
    PC --> TCA["ToolCallsAccumulator<br/>参数 JSON 增量拼接"]
    PC --> SM["即时 chunk Msg<br/>（钩子实时通知）"]
    TA & THA & TCA --> BF["buildFinalMessage()<br/>思考块 → 文本块 → 工具调用<br/>+ ChatUsage + 供应商元数据"]
    BF --> FM["一条 AssistantMessage<br/>入上下文"]
```

`processChunk`（L83-136）对每个 chunk 做四件事：记录 `messageId`、合并 `ChatUsage`（inputTokens/outputTokens/cachedTokens/time——最后一帧的 usage 为准）、透传供应商元数据（如 OpenAI reasoning 的 `encrypted_content`，供思考重放）、按块类型分发累积并**立即生成 chunk 级 `Msg` 返回**（供钩子实时通知——`allStreamedChunks` 同时留档）。

`buildFinalMessage`（L156-199）的拼装顺序是**思考块 → 文本块 → 全部工具调用**合成**一条** `AssistantMessage`——单轮推理只产生一条消息、多块内容，这就是 02 篇"一条消息多个内容块"的出处。usage 有值时写入 `MessageMetadataKeys.CHAT_USAGE` 元数据并同时挂到 `usage()` 字段。

工具调用的流式拼接有个暗坑处理（L219-239 `enrichToolUseBlockWithId`）：某些供应商的工具调用增量片段用占位名 `__fragment__` 且不带 id——聚合器从 `toolCallsAcc.getCurrentToolCallId()` 取当前 id 补上，否则订阅方没法把片段拼回正确的调用。这也是 §5.1 提到的工具 schema 只对 `__` 前缀隐藏（`ModelCallBlockLifecycle` L2660 `!toolName.startsWith("__")`）的同一约定：**双下划线前缀 = 框架内部占位，不对用户呈现**。

**块级事件配对**：`modelCallStream`（L2533-2585）+ `ModelCallBlockLifecycle`（L2630-2690）保证每种块的事件严格 `Start → Delta* → End` 配对。诀窍在块的**切换即收口**——`startText` 先 `flushThinking`（思考结束才开始文本），`startToolCall` 先 flush 文本、思考与全部已开启的工具调用；流结束时 `flushAll` 兜底。所以订阅方看到的块序列永远是闭合的，不需要自己猜"这个 TextBlockDelta 属于哪段"。`TextBlockDeltaEvent` 的 channel 参数固定 `"text"`/`"thinking"`，与块类型一一对应。

**中间件改写文本的回填**：`reasoningStream` 末尾（L2506-2530）把 `onModelCall` 链吐出的 `TextBlockDeltaEvent` 重新拼接成 `transformedText`，流结束后 `context.replaceAccumulatedText(...)` **用改写后的文本覆盖累积器**——中间件若改了 delta（脱敏/翻译/过滤），最终入上下文的消息与订阅方看到的一致。这是 05 篇"onModelCall 可改写请求与响应"承诺的完整兑现：改写不仅在事件流生效，还回填权威状态。

## 7. 中断与恢复：会话级精度

`interrupt()` 七个重载（L902-971）最终都落到同一机制：**`InterruptControl` 挂在 `AgentState` 上（会话粒度），而不是 Agent 实例上**。`checkInterrupted()`（L1721-1728）读的就是当前作用域 state 的 control：

```java
// ReActAgent.java L1721-1728
private Mono<Void> checkInterrupted() {
    return Mono.defer(() -> state.interruptControl().isInterrupted()
            ? Mono.error(new InterruptedException("Agent execution interrupted"))
            : Mono.empty());
}
```

于是 `interrupt(userId, sessionId)` 只影响该槽位——同实例上其他用户的并发调用不受该会话的中断影响（会话状态在作用域内，§4；共享物边界见 §8.4）。中断的传播路径：推理相检查点（相位边界）→ 模型流逐 chunk 检查（chunk 边界）→ `InterruptedException` 冒泡 → `onErrorResume` 按 `partialReasoningPolicy` 决定半截消息去留（§5.1 ⑨）→ `buildAgentStream` 的 `doFinally` 仍会执行，但错误路径上 sink 已被 `sink::error` 终止，`AgentEndEvent` 发不出去（§8.2 实测）。订阅方视角：**错误路径以 Flux 的 `onError` 为准**，`InterruptedException` 信号传递后不会再有 `AgentEndEvent`。

**恢复侧**（与 07 篇呼应）：停机中断的会话重入时，`doCallInner` 开头 `checkAndClearShutdownInterruptedForState(state)` 命中则**丢弃本次重复输入**（客户端重试往往原样重发同一条 prompt），直接从已保存的上下文续跑——"shutdownInterrupted 标记"的实际消费点就在这 10 行。

## 8. 终局、事件出口与并发边界（补充深水）

§5 讲了主循环怎么转，但"什么时候停"只给了骨架。这一段把循环当状态机来读：**入口有两个、出口有七条、事件有五个物理通道、中断有四个检查点**——这四个数字对齐了，读事件日志时就不会把"正常完成"误判成"卡住"。

### 8.1 两个入口与七条终局

入口只有两个（`ReActAgent.java` L2268-2280）：

```java
// ReActAgent.java L2268-2280
private Mono<Msg> coreAgent() { return executeIteration(0); }   // 新调用：从推理相第 0 轮进
private Mono<Msg> resumeAgent() { return acting(0); }           // 有悬置工具：直接跳过推理进行动相
```

`coreAgent` 与 `resumeAgent` 的分界就是 §4.1 五路分发的落地：有 pending 工具且无需再想 → `resumeAgent`；否则 `coreAgent`。此后循环在 `reasoning(iter)` 与 `acting(iter)` 之间递归推进，**每次递归都重新走一遍 `maxIters` 判断**（L2295-2297）：

```java
// ReActAgent.java L2295-2297
if (!ignoreMaxIters && iter >= maxIters) {
    return summarizing();
}
```

七条终局路径（按发生频率排序）如下，`GenerateReason` 是调用方区分"为什么回来"的唯一稳定信号：

| # | 终局 | 触发条件（源码位置） | 返回消息的 GenerateReason |
|---|---|---|---|
| 1 | 正常完成 | `isFinished`：无工具调用且有非空白文本（L3761-3774） | 未显式设置 → `Msg.getGenerateReason()` 默认 `MODEL_STOP`（`Msg.java` L620-628） |
| 2 | 推理中喊停 | 中间件/钩子发 `RequestStopEvent`（L2370-2389） | 事件携带的 reason（通常是 `MIDDLEWARE_STOP_REQUESTED`） |
| 3 | 权限询问 | `actingStream` 发 `RequireUserConfirmEvent + RequestStopEvent(PERMISSION_ASKING)`（L2885-2890） | `PERMISSION_ASKING`（L2764-2771） |
| 4 | 工具悬置 | 工具抛 `ToolSuspendException` 或 external 短路（L2778-2783） | `TOOL_SUSPENDED`（`buildSuspendedMsg` L3287-3302） |
| 5 | 行动后喊停 | `PostActingEvent.stopAgent()`（L2795-2807） | `ACTING_STOP_REQUESTED` |
| 6 | 全部工具被拒 | 最近一轮工具结果全 DENIED，经 `onActing` 链发 `AllToolsDeniedEvent`（L3828-3875） | `ALL_TOOLS_DENIED`（钩子未改时） |
| 7 | 迭代预算耗尽 | `iter >= maxIters` → `summarizing()`（L3503-3595） | `MAX_ITERATIONS` |

还有一条**不是终局的回环**：模型无工具调用、也没有可见文本（思考模型把答案全写进思考通道）时，框架注入一条持久化的空响应提醒并继续（L2461-2470）——它靠 `maxIters` 收口，所以在上表里看不到"空响应退出"这一行。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    R["reasoning(iter)"] --> M{"iter >= maxIters?"}
    M -->|是| S["summarizing()<br/>MAX_ITERATIONS"]
    M -->|否| F{"isFinished?"}
    F -->|有工具调用| A["acting(iter)"]
    F -->|无工具且有文本| DONE["返回结果<br/>MODEL_STOP"]
    F -->|无工具且空文本| REM["注入空响应提醒<br/>回环"]
    REM --> R
    A --> P{"权限闸"}
    P -->|ASK| ASK["RequireUserConfirmEvent<br/>PERMISSION_ASKING"]
    P -->|DENY 全部且钩子喊停| DENY["ALL_TOOLS_DENIED"]
    P -->|ALLOW| EXEC["执行工具"]
    EXEC --> SUS{"有悬置结果?"}
    SUS -->|是| SUSP["buildSuspendedMsg<br/>TOOL_SUSPENDED"]
    SUS -->|否| STOP{"中间件或钩子喊停?"}
    STOP -->|是| HALT["MIDDLEWARE_STOP_REQUESTED<br/>或 ACTING_STOP_REQUESTED"]
    STOP -->|否| R
```

### 8.2 事件的五个物理出口

`publishEvent` 不是唯一出口。事件从内核到订阅方共有五个通道，混起来看会以为"某些事件漏发了"：

| 通道 | 事件 | 源码位置 |
|---|---|---|
| ① `AgentStartEvent` / `AgentEndEvent` / `AgentResultEvent` | 流边界三件套 | `buildAgentStream` 直接 `sink.next`（L1045、L1080-1092） |
| ② 推理/行动/总结三相连线 | `ModelCall*`、`TextBlock*`、`ToolCall*`、`ToolResult*` 等 | 三处 `.doOnNext(this::publishEvent)`（L2361、L2888、L3612） |
| ③ 工具批次内部流 | 每个工具结果的 `Start → Delta* → End` | `runToolBatch` 直接 `sink.next`（L2973、L2994、L3007、L3095、L3117） |
| ④ 零散事件 | `UserConfirmResultEvent`（L1897）、`ExternalExecutionResultEvent`（L2246）、`ExceedMaxItersEvent`（L3532） | 直接 `publishEvent` |
| ⑤ 外部转发 | 子 Agent 事件回父流 | `publishEvent` 的 fallback：`eventSink` 为空时走 `externalEventEmitter`（L2119-2127） |

三个顺序保证值得记住：`AgentResultEvent` 在生命周期 `subscribe` 的成功回调里发，`AgentEndEvent` 在 `doFinally` 里发——**成功路径上 Result 一定先于 End**；但 `doFinally` 会在完成/错误/取消三种信号后执行，**只有完成路径上 sink 尚可用，`AgentEndEvent` 才送得出去**（错误路径 `sink::error` 先终止、取消路径 sink 已取消，2026-10-24 Reactor 3.8.6 最小程序实测确认），所以"流有终事件"不是成功判据；`publishEvent` 优先用本调用的 `eventSink`，子 Agent 没有自己的 sink 时才降级到父 emitter（L2119-2124），这就是 10 篇子 Agent 事件不串台的物理原因。

### 8.3 中断的四个检查点与两条善后路径

`checkInterrupted()`（L1721-1728）读的是 `state.interruptControl()`——**挂在会话状态上、不参与序列化**（`AgentState.java` L79 的 `transient volatile`）。四个检查点：

1. **相位边界**：每轮 `reasoning` 开头（L2302）；
2. **模型 chunk 边界**：`modelCallStream` 每个 chunk 前（L2541）；
3. **总结 chunk 边界**：`summaryModelCallStream` 每个 chunk 前（L3623）；
4. **进入行动相前**：`runPostReasoningPipeline` 末尾（L2474）。

中断从检查点冒泡到 `AgentBase.createErrorHandler`（`AgentBase.java` L495-505）后分成两条善后路径，**按 `InterruptSource` 分流**（`ReActAgent.handleInterrupt` L4041-4078）：

- **USER 中断**：先 `synthesizeErrorResultsForPendingToolCalls()`（L4058）给已写进上下文的 `tool_use` 补合成的错误结果——否则下一轮会带着"有调用无结果"的坏上下文重放；再追加一条 `GenerateReason.INTERRUPTED` 的恢复消息并落库（L4062-4075）。
- **SYSTEM 停机**：`saveOnInterruptObserved(requestId)` 后抛 `AgentShuttingDownException`（L4050-4057），把保存交给停机管理器（18 篇的排水路径）。

这条分流解释了两个常见疑问：为什么用户中断后历史里会多一句"I noticed that you have interrupted me"（框架替你给模型一个可续的语义锚点）；为什么停机中断不会在普通保存路径里抢跑（保存由 shutdown 路径统一做，避免半截状态先落盘）。

### 8.4 并发边界的诚实声明

20 篇 §4 说"实例本身保持无请求态"，这句话**只对 `CallExecution` 覆盖到的状态成立**。源码里仍有三处实例级共享可变物：

- `private volatile RuntimeContext activeRc`（L283，L747 写、L821 清）——供调用外的 getter 读取"最近一次调用"的身份；
- `toolkit.setActiveGroups(...)`（L696）——每次调用把该会话的工具组写进**共享 Toolkit**；
- `toolkit.setInternalChunkCallback(...)`（L2983）——工具批次执行时设置**共享回调**，并发批次会互相覆盖。

`AgentBase` 的类注释把边界说得更直白（L68-71）："Agent instances are NOT designed for concurrent execution... safe only under single-threaded execution per agent instance." 所以生产结论要改写为：**同会话由串行门排队；跨会话的并发安全只覆盖 `CallExecution` 里的状态，不覆盖共享 Toolkit 与 `activeRc`**。稳妥做法是**每会话/每请求一个 Agent 实例**（01 篇的 build-per-request 纪律），把"多副本扩展"放在进程级，而不是在单实例上压跨会话并发。

❓ 一问自查：看到 `AgentEndEvent` 就说明调用成功了吗？（答案：不。`doFinally` 在完成/错误/取消三种信号后都会执行，但只有完成路径上 sink 尚可用、`AgentEndEvent` 才送得出去；成功要看有没有 `AgentResultEvent`，以及结果消息的 `GenerateReason`。）

## 9. 转译到 Spring AI / Java 生态

把这套实现映射到本体系主线技术栈，四条可移植结论：

| AgentScope 的做法 | Spring AI 2.0 对应物 | 架构启示 |
|---|---|---|
| `Flux.create(sink)` + Reactor Context 传 `EVENT_SINK_KEY` | Advisor 链上的 `ChatClientRequest`/`stream()` + `contextWrite` | 事件/上下文出口统一走 Reactor Context，与 ThreadLocal 彻底切割——本体系 [教程 04-Reactor响应式实操/08-调度器与线程实操] 的守卫律在框架内核级的样板 |
| `CallExecution` 每调用作用域（共享 Toolkit 例外见 §8.4） | Spring AI 的 `ChatClient` 无状态 + 每请求 `prompt()` 组装 | "共享不可变、可变按调用隔离"是多副本扩展的通用前提，教程 11 的无状态扩展在两者同源 |
| `ReasoningContext` 三累积器 + 块切换即收口 | 无直接对应（Spring AI 流式返回 `Flux<ChatResponse>`，聚合交给应用） | 自研流式 UI 网关时，"Start/Delta/End 严格配对 + 切换收口"是可以直接抄的事件契约（13 篇 SSE 网关的帧设计） |
| `saveIfVersion` 乐观锁 + 冲突放弃 + 计数器 | 需自研（教程 23 的 ChatMemory 持久化无版本机制） | 多副本会话状态写冲突的裁决范式：CAS 失败 = 会话已被接管 = 放弃覆盖，宁丢写不串台 |

**给自研框架的三条取经**：① 横切能力（停机/观测）框架隐式挂链头，不靠用户自觉；② 悬置状态必须有恢复决策树（§4.1 五路），且"不可恢复"要显式抛异常而不是静默；③ 中间件改写要回填权威状态（§6 末），否则事件流与上下文悄悄分叉——这是很多自研 Agent 框架的隐性 bug 源。

## 10. 适用与不适用

**适用**：为 AgentScope 定制中间件/事件消费前想搞清事件时序保证的；排查"事件顺序异常/块不闭合/中断没生效"类问题的；自研 Agent 内核找参照实现的。

**不适用**：日常使用框架不需要读本篇（01-13 篇的行为描述够用）；本篇行号随版本漂移，升级后以方法名为锚重新定位；`state` 持久化细节（CAS/四后端）在 23 篇展开，本篇只取与主循环相关的部分。

## 11. 小结

金句：**一个 5355 行的类，内核却只有一句话——"推理到不再要工具为止"；其余全部工程量，都花在让这句话在流式、中断、权限、恢复、并发的现实下依然成立。**

合上书自测：

1. `call()` 与 `streamEvents()` 谁是主路径？两者怎么共享内核？
2. `AgentEndEvent` 挂在 `doFinally` 上意味着什么？为什么错误/取消路径它可能送不到？`AgentResultEvent` 为什么只在成功路径出现？
3. `doCallInner` 五路分发分别处理什么？"关恢复 + 无结果"为什么抛异常而不是静默？
4. 块级事件怎么保证 Start/Delta/End 严格配对？块切换时发生什么？
5. 中断精度为什么是会话级？`partialReasoningPolicy=DISCARD` 只在什么组合下生效？
6. 空响应回环注入的合成消息与 `TaskReminderMiddleware` 的提醒有何本质区别？
7. 七条终局路径各返回什么 `GenerateReason`？`AgentEndEvent` 为什么不能作为成功信号？
8. USER 中断与 SYSTEM 停机在 `handleInterrupt` 里各走哪条善后路径？为什么前者要先给 pending 工具补错误结果？

下一钩子：主循环每轮都要向 Toolkit 要工具清单、把调用分发下去——工具从注解到 schema 到执行的全链路源码，下一篇拆 `Toolkit` 的 1060 行。

---

**变更史**：2026-10-15 初版（全部行号与签名引自本地 `agentscope-core-2.0.3-sources.jar` 解压源码，与 2.0.3 jar 字节码同源；未实测运行行为处已按源码语义描述并标注）。2026-10-15 初学者适配（定位加"何时来读"指引 + sources jar/作用域白话 + 一处一问自查；技术层零回退）。2026-10-24 知识深化（新增 §8 终局/事件出口/中断/并发边界：七条终局与 `GenerateReason` 对照、五个事件物理通道、`handleInterrupt` 双路径、共享 Toolkit 的并发边界；§9-§11 顺延）。
