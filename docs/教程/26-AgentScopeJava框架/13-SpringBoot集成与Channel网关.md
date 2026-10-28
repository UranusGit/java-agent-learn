# Spring Boot 集成与 Channel 网关

> **定位**：本篇讲 Agent 接入真实业务的三个层次——Spring Boot starter 装配、`ChatUiChannel` 一行接线的对话入口、Gateway 多 Agent 路由与自定义 Channel（含 IM 适配器），约 30 分钟。读者画像：**初学者按序读**——§1 的三层图先看懂（必做的是前两层，第三层按需），§2-3 各有一段可照抄的代码，§5-6 的多 Agent 路由与 IM 适配是平台化话题（单 Agent 应用可跳过）；§2.1/§3.1/§5.1 补 Bean 生命周期、会话并发容量与灰度路由的量化账。前置阅读：[教程 26-AgentScopeJava框架/01-环境搭建与第一个智能体]（Mono.using 生命周期）、10 篇 §8（暴露子 Agent）。Gateway/Channel/SendOptions 全家族 javap 实证存在于 2.0.3（`gateway` 17 类 + `gateway/channel` 13 类）。

## 1. 集成全景：三个层次

Agent 从 main 方法走进生产系统，按需选三个层次：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    SB["Spring Boot 宿主<br/>Web/安全/数据全家桶照旧"] --> L1["① 模型装配层<br/>提供商 starter 产 Model Bean"]
    L1 --> L2["② Agent 层<br/>HarnessAgent.builder() 组装"]
    L2 --> L3["③ 接入层 Channel<br/>Gateway 路由到各平台"]
    L3 --> C1["HTTP/SSE<br/>ChatUiChannel"]
    L3 --> C2["IM 适配器<br/>钉钉/飞书/企微/GitHub"]
    L3 --> C3["自定义 Channel<br/>实现 Channel 接口"]
```

- **层次 ①（必做）**：模型怎么变成 Spring Bean；
- **层次 ②（必做）**：Agent 怎么在容器里组装与持有；
- **层次 ③（按需）**：消息从哪个入口进来、路由给谁、回执发到哪——没有多入口诉求可以跳过，直接用自己的 Controller 调 Agent。

## 2. Spring Boot starter：模型装配层

六家模型各有 starter（`agentscope-openai-spring-boot-starter` / `-openai-official-` / `-dashscope-` / `-gemini-` / `-anthropic-` / `-ollama-`，官方文档实证；**本节为文档实证口径——starter 不在本地仓库，铁律 0 下属「需引入依赖后 javap 实证」，坐标与配置键以引入后实测为准**）。先白话两个 Spring 词：**starter** 是"一站式依赖包"——引一个坐标，它连带的库和自动配置全部到位；**Bean** 是"交给 Spring 容器统一保管的对象"——别处要用时按类型注入即可，不用自己 new。starter 直接依赖对应模型扩展模块，产出 Spring 管理的 `Model` Bean。配置走 yaml：

```yaml
# application.yaml —— OpenAI 兼容端点（DeepSeek 反代同理改 base-url）
agentscope:
  model:
    provider: openai
  openai:
    api-key: ${OPENAI_API_KEY}
    model-name: gpt-4.1-mini
    stream: true
```

starter 还提供**有序的 builder customizer**——yaml 覆盖常规配置、customizer 补 builder 专属能力（自定义 formatter、默认生成参数、代理配置）。可以注册多个，`@Order` 控制执行顺序，在属性绑定之后、`build()` 之前执行：

```java
// AgentScope Java 2.0.3 —— OpenAI 模型的默认参数定制
@Configuration(proxyBeanMethods = false)
class ModelCustomizerConfiguration {

    @Bean
    @Order(0)
    OpenAIChatModelBuilderCustomizer openAIModelDefaults() {
        return builder -> builder.defaultOptions(
                io.agentscope.core.model.GenerateOptions.builder()
                        .temperature(0.2)
                        .parallelToolCalls(false)
                        .build());
    }
}
```

> **💡 提示**：starter **不**通过静态 `ModelRegistry` 建模型（避免全局状态污染容器语义）；高级用户始终可以自己定义 `Model` Bean 完全接管。Agent 本身建议仍用 01 篇的共享 Builder 形态——把 `@Bean HarnessAgent.Builder` 声明为 Spring Bean，注入 Model Bean 进 builder，请求期 `build()`/`close()` 照旧。

❓ 一问自查：为什么 starter 不把 Agent 实例也做成 Bean，只做 Model Bean？（答案：Agent 实例是要用完即关的资源（01 篇生命周期），不适合容器长期持有；共享的应当是 Builder（不可变配置）——所以 starter 产 Model Bean，Agent 由应用在请求期自建自关。）

### 2.1 Bean 装配与生命周期：哪些对象该长命，哪些该用完即弃

把 AgentScope 的对象按生命周期分三层，装配就不会乱：

| 对象 | 建议作用域 | 生命周期 | 原因 |
|---|---|---|---|
| `Model` | 单例 Bean | 进程级 | 连接池/HTTP 客户端复用；starter 产出的就是它 |
| `HarnessAgent.Builder` | 单例 Bean | 进程级 | 只读配置模板，可被多请求共享（01 篇） |
| `HarnessAgent` | 请求级 | 一次 `call`/`streamEvents` | 持有会话状态与资源，用完 `Mono.using` 关闭 |
| `ChatUiChannel` | 单例或 Gateway 级 | 进程级 | 内部持有 Gateway/会话路由，重复创建会分裂会话表 |

一个常见的错误是把 `HarnessAgent` 直接做成单例 Bean：单例意味着所有用户共享同一个实例的运行时状态，隔离只能靠 `RuntimeContext` 的 `(userId, sessionId)` 寻址——能用，但一旦有人忘了传身份，状态就串了。更稳的形态是**Builder 单例、Agent 请求级**：`@Bean HarnessAgent.Builder` 注入 `Model`，Controller 里 `builder.build()` 后放进 `Mono.using` 的 resource supplier，`onTerminate` 里 `close()`。

`ChatUiChannel` 也一样：`agent.channel(ChatUiChannel.create())` 是懒建 Gateway 并注册，**同一个应用里应该只有一个 Gateway 实例**；每个请求都 `channel(...)` 一次会得到多个路由表，会话粘性就断了。多 Agent 场景用 `GatewayBootstrap` 统一 `build()` 一次，再 `chatUiChannel()` 取同一个入口。

### 2.2 starter 配置的验证顺序：先证 Bean，再证调用

starter 的配置不是"写上就生效"，按三步验证（**前提**：starter 已引入，类签名需 javap 复核）：

1. **Bean 存在**：启动后看 `Model` Bean 是否唯一——多个 provider starter 同时引入会产生多个候选，注入点必须 `@Qualifier` 或按配置排除；
2. **属性绑定**：`agentscope.model.provider` 选中的 provider 与 yaml 段落一致，密钥来自环境变量而非明文；
3. **一次真实调用**：用 01 篇的最小 `call` 打一发，确认模型名、baseUrl、超时都对。

三步任一失败，先别怀疑 Agent——多数"Agent 不工作"其实是 Model Bean 没装配对。starter 的 customizer 顺序用 `@Order` 控制（数值小的先跑），customizer 里不要做网络初始化（每次 `build()` 都会执行，§7）。

## 3. ChatUiChannel：一行接线的对话入口

`agent.channel(...)` 会**懒加载**（第一次用到时才创建，不是 build 时就建）创建内部 Gateway、注册当前 Agent、注入 Channel——一行代码把 Agent 变成"带会话管理的对话服务"：

```java
// AgentScope Java 2.0.3
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.gateway.channel.chatui.SendOptions;

OpenAIChatModel chatModel = OpenAIChatModel.builder()
        .baseUrl("https://api.deepseek.com/v1")     // 模型三要素显式入码（全教程统一形态，01 篇 §3）
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .modelName("deepseek-chat")
        .stream(true)
        .build();

HarnessAgent agent = HarnessAgent.builder()
        .name("assistant").agentId("assistant")
        .model(chatModel)
        .build();

ChatUiChannel chat = agent.channel(ChatUiChannel.create());   // 懒建 Gateway + 接线

// 每个 userId 自动获得独立 session；同 userId 同 session 即同段对话
Msg reply = chat.send(SendOptions.userId("user-1"), "你好！").block();
Msg follow  = chat.send(SendOptions.userId("user-1"), "再多说一些。").block(); // 记得上一句
```

`SendOptions` 工厂与方法（javap 实证全集）：`userId(String)`（一用户一会话）/ `of(userId, sessionId)`（同用户多对话）/ `withAgentId(String)`（多 Agent 路由）/ `withAttribute(String, Object)` 与 `withAttribute(Class<T>, T)`（字符串层 + 类型化层上下文）/ `withRuntimeContext(RuntimeContext)`（整包携带，如 `CTX_FORCE_SYNC` 开关）。

Gateway 在幕后干三件事（这就是"一行接线"换来的东西）：**会话管理**（用户对话映射到稳定 session id）、**per-session 并发控制**（同会话消息公平排队，Agent 不和自己打架）、**Agent 路由**（多 Agent 时把消息送对门）。类比酒店前台：记住哪位客人住哪间房（会话管理）、同一间房的请求排队处理（并发控制）、把客人的要求转给对的服务部门（路由）。`RuntimeContext` 合并顺序：调用方 base → `ChannelRuntimeContextResolver`（可配置替换）→ Gateway 覆盖身份字段（冲突以 Gateway 为准）。

一条消息从入口到回执的端到端时序——读图引导：从上往下是时间线，Gateway 的三件事（会话映射、排队、路由）发生在第 3-5 步，Agent 跑完原路返回：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant U as 用户 / IM 平台
    participant CH as Channel（ChatUi / IM 适配器）
    participant GW as HarnessGateway
    participant A as HarnessAgent

    U->>CH: 发消息（userId 会话键）
    CH->>GW: send(SendOptions, msg)
    GW->>GW: 会话映射：userId → 稳定 sessionId
    GW->>GW: SessionTurnGate 排队（同会话串行 · 跨会话并行）
    GW->>GW: 路由：withAgentId 指定 / 默认 mainAgent
    GW->>A: 调用（RuntimeContext 合并：base → Resolver → Gateway 覆盖身份）
    A-->>GW: 回复 Msg / 事件流
    GW-->>CH: 回执发回原入口
    CH-->>U: 答复
```

❓ 一问自查：`chat.send(SendOptions.userId("user-1"), "再多说一些")` 为什么记得上一句？（答案：Gateway 按 userId 映射出稳定 sessionId，同 userId 的两次 send 进同一会话——状态按会话存取，记忆自然延续。）

### 3.1 会话并发与容量：Gateway 的"排队"到底排什么

Gateway 的并发模型是**按会话串行、跨会话并行**：`HarnessGateway` 用 `SessionTurnGate` 对 `MsgContext.canonicalKey()` 加锁，默认实现 `LocalSessionTurnGate` 是"每个 key 一个公平 `Semaphore(1, true)`"（sources 实证）。这带来两个直接结论：

1. **同一会话的第二条消息不会插队**——它等第一条的整个 turn 结束才开跑；所以单会话吞吐 ≈ `1 / 平均 turn 时长`，多轮对话的端到端延迟是**累加**而不是并行。
2. **默认锁只在本进程内有效**——多副本部署时，同一 `(userId, sessionId)` 的两个请求落到不同副本，会**同时**跑同一个会话。官方注释的建议是：跨节点用分布式 turn gate，并把 `ReActAgent` 的 `conflictPolicy` 设为 `FAIL`，让并发写状态变成显式错误而不是静默覆盖；或者用粘性路由把同一会话钉到一个副本。

容量估算用 Little 定律（**前提**：请求到达率稳定、turn 时长可比）：

`并发 turn 数 L = 到达率 λ × 平均 turn 时长 W`

`所需副本数 ≈ ceil(L_peak / (C_instance × U))`，`C_instance` 是单副本能同时跑的 turn 数（受模型并发、线程、内存共同约束），`U` 是目标利用率（建议 0.6–0.7）。

算例（**假设**）：200 会话/小时、平均 turn 45 秒 → `L = 200/3600 × 45 = 2.5`；单副本实测可跑 8 个并发 turn、目标利用率 0.7 → 单副本容量 5.6，**1 个副本就够**。若峰值是均值的 10 倍（25 个并发 turn），则需要 `ceil(25/5.6)=5` 个副本。**注意**：这个模型只算 Gateway 的排队，不含模型 API 的限流；模型 QPS 才是多数系统的真瓶颈。

回算模型侧：`模型 QPS ≈ L × 每 turn 平均模型调用数 / W`。上例若每 turn 调 3 次模型，则 `2.5 × 3 / 45 ≈ 0.17 QPS`——看着很小，但峰值 10 倍就是 1.7 QPS，再乘每个子 Agent 的步数才是网关要扛的量。

SSE 场景再加一条连接账：每个 `sendStream` 占一条长连接，流未消费完时数据在 Reactor 缓冲里；`ChatUiChannel` 的主动外发队列是 `ConcurrentLinkedQueue`（sources 实证，**无容量上限**），只 `pollOutbound()` 不排空就会随消息增长。生产上要么定时 drain，要么监控 `outboundQueueSize()` 并告警。

同一会话连发 n 条消息时，第 n 条的最坏排队延迟 ≈ `(n−1) × 单 turn 时长`（公平信号量按到达顺序放行）。如果业务上允许"打断/合并"，要在应用层做去重或 `steer`，不要指望 Gateway 替你插队。

## 4. SSE Controller：事件流 + 暴露子 Agent

流式接口是 01 篇 `Flux.using` 模板与 10 篇"暴露子 Agent"的合体——同一个接口同时服务主 Agent 与被 `expose_to_user` 的子 Agent：

```java
// AgentScope Java 2.0.3
@GetMapping(value = "/demo26/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> chat(@RequestParam String userId,
                                          @RequestParam String message,
                                          @RequestParam(required = false) String subagentId) {
    Flux<io.agentscope.core.event.AgentEvent> events =
            (subagentId != null)
                    ? chat.sendToSubagentStream(subagentId, message)   // 直连子 Agent
                    : chat.sendStream(SendOptions.userId(userId), message); // 主 Agent

    return events.map(event -> {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("type", event.getType().getValue());
        if (event instanceof io.agentscope.core.event.TextBlockDeltaEvent d)
            payload.put("delta", d.getDelta());
        if (event instanceof io.agentscope.core.event.SubagentExposedEvent se) {
            payload.put("subagentId", se.getSubagentId());   // 前端据此渲染新会话入口
            payload.put("label", se.getLabel());
        }
        return ServerSentEvent.<String>builder()
                .event(event.getType().getValue())
                .data(payload.toString()).build();
    });
}
```

前端逻辑：收到 `SUBAGENT_EXPOSED` 渲染新标签页；后续请求带 `subagentId` 参数即切进子 Agent 对话。多副本 + 重启下子 Agent 入口仍可寻址——给 Agent 配 `distributedStore(...)`（10 篇 §8），子 Agent 注册进 `StoreBackedSubagentRegistry`（javap 实证存在），粘性路由建议见官方上生产指南。

## 5. GatewayBootstrap：多 Agent 路由

多个 `HarnessAgent` 实例（销售/客服/排查各有其人）用一个 Gateway 统一接管：

```java
// AgentScope Java 2.0.3
GatewayBootstrap gw = GatewayBootstrap.builder()
        .agent("sales", salesAgent)
        .agent("support", supportAgent)
        .mainAgent("sales")                       // 未指定 agentId 时的默认
        .runtimeContextResolver(req ->            // 可选：按请求解析租户等上下文
                RuntimeContext.builder(req.callerContext())
                        .put("tenant", resolveTenant(req)).build())
        .build();
ChatUiChannel chat = gw.chatUiChannel();
```

路由靠 `SendOptions.withAgentId("support")`。一张图看清 Gateway 的三件事怎么协作。

读图引导：左侧多入口、右侧多 Agent，中间的 Gateway 是唯一的会话与路由裁决点。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    U1["HTTP/SSE 请求"] --> GW
    U2["IM 消息<br/>（适配器）"] --> GW
    GW["Gateway<br/>① 会话管理 ② 并发排队 ③ 路由"] --> A1["sales Agent"]
    GW -->|"withAgentId(support)"| A2["support Agent"]
    GW -->|"默认 mainAgent"| A1
    A1 --> R1["回执发回原入口"]
    A2 --> R2["回执发回原入口"]
```

要在 Bootstrap 模式下启用"暴露子 Agent"，需把 `gw.gatewayBridge()` 接到各 Agent 的 `SubagentsMiddleware`（`agent.channel(...)` 方式则自动接好）——这是两种接线方式的一个行为差异，选型时记住。

### 5.1 路由灰度与租户隔离：把"切流量"做成确定性函数

多 Agent 路由的确定性来自一个原则：**分配键在会话生命周期内不变**。推荐用 `sessionId`（而不是每次请求的随机数）做哈希：

`bucket = hash(sessionId + "|" + experimentId) mod 100`，`bucket < percent` 走新 Agent。

为什么不是 `userId`？同一用户的多个会话可以落在不同实验组，便于更快攒样本；但**同一会话必须始终落同一组**，否则对话中途换 Agent，记忆与工具集都会断层。若合规要求"一个用户的所有会话同组"，就把键换成 `userId`——两种都行，关键是键一旦选定不要中途改。

租户隔离在 Gateway 层能做的是**路由与上下文注入**，不是数据隔离：`runtimeContextResolver` 可以按请求解析 tenant 并放进 `RuntimeContext`，但工作区/状态的隔离仍靠 `IsolationScope` 与 `(userId, sessionId)` 寻址（07/08 篇）。别把"路由到了正确的 Agent"误当成"租户数据已经隔离"。

`SendOptions` 的合并顺序是：调用方 base → `ChannelRuntimeContextResolver` → Gateway 覆盖身份字段（冲突以 Gateway 为准，§3）。灰度实验的参数（如 `experimentId`）放 `withAttribute`，不要放 `MsgContext.extra`——后者参与 session key 计算，改了会把老会话切成新会话。

### 5.2 多 Agent 路由的容量与回滚

`GatewayBootstrap` 把多个 Agent 注册进同一个 Gateway（`agent("sales", ...)`、`mainAgent("sales")`），路由表是构建时确定的（sources 实证）；这意味着**新增/下线 Agent 需要重建 Gateway**，不是热插拔。生产上把"Agent 注册表"当成配置：滚动发布时新旧副本各持一份路由表，灰度靠 §5.1 的会话键，而不是靠某个副本"认识新 Agent"。

容量上，Gateway 本身几乎不耗资源（一次路由 + 一次会话锁），真正的成本在**它背后的 Agent 池**：每个注册的 Agent 都有自己的模型配置与状态空间。估算 `内存 ≈ Σ(Agent 实例常驻) + 会话状态`，其中常驻部分主要是 Builder/工具/MCP 连接，会话状态才是大头（07 篇）。不要因为"Gateway 很轻"就无脑注册几十个 Agent——每个 Agent 的 MCP 客户端、沙箱池、模型连接都会独立占资源。

回滚判据：新 Agent 上线后，若 `TurnBusyException` 或同会话冲突率上升，先看是不是同一 `canonicalKey` 被路由到了两个 Agent（路由表不一致）；回滚 = 把路由表切回旧版本 + 让旧会话按 session 键自然回到旧 Agent。不要直接删 Agent 注册——进行中的会话会找不到目标。

## 6. 自定义 Channel 与 IM 适配器

适配新消息平台（企业内部 IM、短信网关）实现 `Channel` 接口五要素：`channelId()` / `config()` / `init(Gateway)` / `start()` / `stop()`，核心是 `dispatch(InboundMessage)`（非流式）与可选 `dispatchStream(...)`（流式）——实现里解析来源、选定目标 Agent、把回执投递回去。通过 `GatewayBootstrap.builder().channel(new MySlackChannel())` 注册，`gw.start()`/`gw.stop()` 统一管理生命周期。

开箱适配器（扩展模块，官方文档实证）：**钉钉**（Stream 持久 WebSocket）、**飞书/Lark**（事件订阅回调）、**GitHub**（Issue/PR 评论 webhook）、**GitLab**（Note hook）、**企业微信**（加密回调）——webhook 白话：平台有事时**主动发 HTTP 请求到你的地址**通知你（"有事打你电话"），而不是你反复去问。运维值班机器人、PR 审查机器人这类场景基本零代码接入。

**协议生态一页纸**：官方文档站还提供 Agent Protocol（远程子 Agent 的 HTTP+SSE 任务端点，10 篇远程子 Agent 的底层——`subagent/protocol` 包 javap 实证存在于 2.0.3）、A2A 与 AG-UI 协议支持、Higress/Nacos 基础设施集成、AgentScope Service 控制面。其中 A2A/AG-UI 的端到端服务端形态在 2.0.3 jar 中未完整实证到（文档站超前描述），升级后再按 07/09 篇的版本对照方法处理；本体系对 A2A 协议的系统性讲解见 [教程 22-前沿专题] 与 [前沿 00-A2A协议]。

## 7. 适用与不适用

**适用**：Spring Boot 宿主的一切 Agent 应用（层次 ①② 必做）；产品化对话入口（层次 ③ 的 ChatUiChannel + SSE）；值班/协作场景的 IM 机器人；多 Agent 分域（Bootstrap 路由）。

**不适用**：不要把 `chat.send(...)` 与 `agent.call(...)` 在同一会话上混用（两套入口会话管理语义不同，选一个）；不要把业务属性写进 Gateway 的 `MsgContext.extra`（它参与 session key 计算）；customizer 里不要做耗时初始化（每次 build 都执行）。

## 8. 小结

金句：**starter 管模型的 Bean，channel 管消息的门，Gateway 管会话与路由——宿主还是你的 Spring Boot，Agent 只是多了一个会说话的 Bean。**

合上书自测：

1. 三个集成层次各解决什么？哪层必做？
2. `SendOptions.userId` 与 `SendOptions.of` 的区别？`withAttribute` 的两个重载对应 RuntimeContext 的哪两层？
3. Gateway 在幕后做哪三件事？
4. `agent.channel(...)` 与 `GatewayBootstrap` 两种接线下，"暴露子 Agent"的启用方式有何不同？
5. 前端怎么发现并直连一个被暴露的子 Agent？
6. 为什么建议 Builder 单例、Agent 请求级？`ChatUiChannel` 重复创建会破坏什么？
7. 默认 `LocalSessionTurnGate` 在多副本下有什么漏洞？容量副本数怎么估？
8. 灰度分配的键该选 `sessionId` 还是 `userId`？为什么不能中途换？
9. 同一会话连发三条消息，第三条最坏等多久？Gateway 会替你插队吗？

下一钩子：15 篇内容全过一遍后，怎么把它们拧成"生产落地"的完整决策——上线检查单、与 Spring AI 的选型框架、官方四大示例的架构解读？收官篇见。

---

**变更史**：2026-10-14 初版（Gateway/Channel/SendOptions 全家族、StoreBackedSubagentRegistry、starter 与 customizer 清单 javap + 官方文档 2026-10 快照双证；A2A/AG-UI 端到端标注 2.0.3 未完整实证）。2026-10-15 初学者适配（定位降门槛 + 酒店前台类比 + starter/Bean/懒加载/webhook 白话 + 两处一问自查 + 修复 §5 围栏黏连缺陷；技术层零回退）。2026-10-24 深化（新增 §2.1 Bean 生命周期表、§3.1 会话串行/Little 定律容量模型与 SSE 外发队列、§5.1 灰度哈希与租户边界；`LocalSessionTurnGate` 公平信号量、`HarnessGateway.setSessionTurnGate`、`ChatUiChannel.outboundQueue` 无界均 2.0.3 sources 实证；既有正文零回退）。 2026-10-28 模型配置统一显式形态（ChatUiChannel 样例块首显式构建 chatModel，`.model(chatModel)` 挂接——全夹统一 DeepSeek 形态样板，01 篇 §3）。
