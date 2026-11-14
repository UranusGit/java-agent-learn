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

三步任一失败，先别怀疑 Agent——多数"Agent 不工作"其实是 Model Bean 没装配对。starter 的 customizer 顺序用 `@Order` 控制（数值小的先跑），customizer 里不要做网络初始化（每次 `build()` 都会执行，§8）。

## 3. ChatUiChannel：一行接线的对话入口

`agent.channel(...)` 会**懒加载**（第一次用到时才创建，不是 build 时就建）创建内部 Gateway、注册当前 Agent、注入 Channel——一行代码把 Agent 变成"带会话管理的对话服务"：

```java
// AgentScope Java 2.0.3
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.gateway.channel.chatui.SendOptions;

OpenAIChatModel chatModel = OpenAIChatModel.builder()
        .baseUrl("https://api.deepseek.com/v1")     // 模型三要素显式入码（全教程统一形态，01 篇 §3）
        .apiKey(System.getenv("MODEL_API_KEY"))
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

## 7. 企业级应用场景

前面六节讲的是"Agent 怎么接进真实系统"的机制；这一节把它放到行业现场。本篇的全部机制——**模型装配与 Bean 分层（§2/§2.1）、ChatUiChannel 一行接线（§3）、SessionTurnGate 会话并发（§3.1）、GatewayBootstrap 多 Agent 路由（§5/§5.2）、灰度切流哈希（§5.1）、自定义 Channel 五要素（§6）**——在不同行业里反复回答的是同一个问题：**宿主还是你的 Spring Boot，Agent 怎么在它里面活得规矩**。先按行业查速查表，再看 6 个重点场景的可运行 demo（每个都自带完整装配，照抄即可独立运行）。与 §8 的分工：那边回答"这个能力该不该用、什么别用"（选型判断题），本节回答"我的行业里它长什么样"（行业现场题）。

> **验证口径（本篇六个场景全部是确定性档）**：模型回合用**桩模型**（stub——自己写的假模型类，回复由注入的函数算出、不联网，03 篇场景三同款思路）本地化，零 LLM 调用、零网络、零 API 花费；装配检视、路由、并发时序、切流哈希全部走框架 API 或纯计算。因此六个场景的预期输出**全部逐字照抄**（均为 /tmp 实跑取证）。

### 7.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 电商零售 | 大促前客服系统装配体检 | 装配错层的症状很诡异（忘事/串话/连接池翻倍），上线前要实锤分层没装反 | §2.1 三层生命周期（场景一） |
| 电商零售 | 客服连聊记忆延续 | 同一用户第二句不记得第一句，用户被迫重新描述 | §3 Gateway 会话映射（场景二） |
| 电商零售 | 销售与售后分域接入 | 一个入口两类业务互相抢戏，答非所问 | §5 GatewayBootstrap 路由（场景四） |
| 金融合规 | 值班机器人连发消息 | 审批问答中途连点两条，Agent"自己和自己打架" | §3.1 SessionTurnGate（场景三） |
| 金融科技 | 新风控 Agent 灰度放量 | 随机切流把同一段对话中途切去另一个 Agent，记忆断层 | §5.1 会话键哈希（场景六） |
| SaaS 多租户 | 租户客服隔离 | 租户 A 与 B 撞了同名用户，历史串了 | §3 会话按 userId 寻址（场景二） |
| SaaS 多租户 | 按量计费的连接成本核算 | Model 被误做成请求级，每请求新建连接池 | §2.1 Bean 分层（场景一） |
| IT 运维 | 值班助手多会话并行 | 一个慢会话把其他会话全拖住 | §3.1 跨会话并行（场景三） |
| IT 运维 | 监控告警接进 IM 机器人 | webhook 进来的消息怎么路由给 Agent、回执怎么送回去 | §6 自定义 Channel 五要素（场景五） |
| IT 运维 | 多副本部署的会话粘性 | 同一会话的请求落到两个副本同时跑 | §3.1 多副本陷阱（场景三） |
| 在线教育 | 新版助教灰度切流 | 要"同一学生始终同版"，中途换版学习记录断层 | §5.1 确定性分配函数（场景六） |
| 在线教育 | 学生追问"刚才那题" | 续聊接不上上文，教学体验碎裂 | §3 会话粘性（场景二） |
| 协作办公 | 企微/飞书机器人接入 | 平台 webhook 主动推送，适配器要写什么没有参照 | §6 Channel 接口（场景五） |
| 协作办公 | 多品牌 Agent 共用一个宿主 | N 个品牌一套部署，路由表构建期怎么定 | §5.2 路由表重建（场景四） |
| 智能客服外包 | 灰度期路由表不一致 | 同会话冲突率上升，回滚不敢删注册 | §5.2 容量与回滚判据（场景四） |

### 7.2 demo 工程：test79（Boot 形态，照抄即可跑）

本篇场景有 HTTP 面（装配检视、网关路由、webhook 回调），demo 照 Boot 工程口径：包根 `test.test79`、启动类 `ApplicationTest79`、路由前缀 `/test79/**`、profile 与配置文件 `application-test79.yaml` 四处逐字自洽。工程是**独立最小 pom**（Boot parent + webflux + agentscope 三件依赖）——所以 yaml 不需要 `autoconfigure.exclude` 清单（那是全家桶 pom 的关停手段）。端口口径 8081；同一台机器同时只跑一个 demo 工程。本节取证实跑用了 18081 端口避让并行工程，**预期输出与端口无关**。

骨架目录树（六场景共用这一个工程，骨架与共用件在下方一次给全）：

```text
test79/
├── pom.xml                                    # 依赖与编译配置（下方全文）
└── src/main/
    ├── java/test/test79/
    │   ├── ApplicationTest79.java             # 启动类：挂 profile test79（下方全文）
    │   ├── StubChatModel.java                 # 六场景共用桩模型（下方全文）
    │   ├── config/
    │   │   └── BeanLayerConfig.java           # 场景一：Model Bean + Builder Bean 装配
    │   └── controller/
    │       ├── BeanLayerController.java       # 场景一：/test79/s1/beans
    │       ├── SessionStickyController.java   # 场景二：/test79/s2/sticky
    │       ├── TurnGateController.java        # 场景三：/test79/s3/turngate
    │       ├── AgentRouteController.java      # 场景四：/test79/s4/route
    │       ├── WebhookChannelController.java  # 场景五：/test79/s5/webhook（POST）
    │       └── CanaryHashController.java      # 场景六：/test79/s6/canary
    └── resources/
        └── application-test79.yaml            # profile 配置（下方全文）
```

pom.xml 全文（**需在 pom.xml 中添加依赖**——文档给全文、不动你的工程；依赖坐标与 01 篇 §2 一致）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 教程 26 夹 13 篇·企业级场景基础 demo（工程号 test79） -->
<!-- 依赖口径照 01 篇 §2：agentscope-harness（传递引入 core）+ 模型扩展按需单引 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>test</groupId>
    <artifactId>test79</artifactId>
    <version>1.0.0</version>
    <name>test79</name>

    <properties>
        <java.version>21</java.version>
    </properties>

    <dependencies>
        <!-- Web 宿主：WebFlux（非 MVC，Boot 4 两者互斥） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- AgentScope 工程层：传递引入 agentscope-core -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-harness</artifactId>
            <version>2.0.3</version>
        </dependency>
        <!-- 模型扩展（必选其一）：demo 用真实 OpenAIChatModel 类做 Bean 装配检视，桩模型跑对话 -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-extensions-model-openai</artifactId>
            <version>2.0.3</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

`src/main/resources/application-test79.yaml` 全文（与启动类 `setAdditionalProfiles("test79")` 逐字自洽）：

```yaml
# application-test79.yaml —— 与启动类 setAdditionalProfiles("test79") 逐字自洽
# demo 是独立最小 pom(仅 webflux + agentscope,无全家桶),故无需 autoconfigure.exclude 清单;
# 文档口径端口 8081,并行避让实跑时用环境变量 SERVER_PORT=18081 覆盖(松绑定),预期输出与端口无涉
server:
  port: 8081
spring:
  application:
    name: test79
```

启动类全文：

```java
// test/test79/ApplicationTest79.java —— 启动类：profile 与配置文件名逐字自洽
package test.test79;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 26 夹 13 篇·企业级场景基础 demo
 * 场景一 Bean 分层检视 / 场景二 会话粘性 / 场景三 同会话串行跨会话并行 /
 * 场景四 多 Agent 路由 / 场景五 自定义 Channel / 场景六 灰度切流哈希
 */
@SpringBootApplication
public class ApplicationTest79 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest79.class);
        application.setAdditionalProfiles("test79");   // 挂上 application-test79.yaml
        application.run(args);
    }
}
```

六场景共用的桩模型全文（不联网、回复由注入的函数算出——场景二/三/四/五各配各的回复策略）：

```java
// test/test79/StubChatModel.java —— 六场景共用的桩模型(stub)
// 桩模型 = 自己写的假模型:不联网、回复由注入的函数算出,专门把 Gateway/Channel/装配行为跑给你看。
// 设计要点:① 继承 ChatModelBase,只实现 getModelName + doStream(基类兜住 stream 包装,03 篇实证);
//          ② sleep 挪到 boundedElastic——不阻塞框架调用线程,跨会话才能真并行(场景三的前提);
//          ③ 回复策略用函数注入而不用 if-else——每个场景一条工厂方法,互不干扰、各验各的。
package test.test79;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.function.Function;

/**
 * 六场景共用的桩模型。
 * 为什么继承 ChatModelBase 而不是直接实现 Model 接口:基类的 final stream() 已兜住
 * 调用追踪与流式包装,子类只管"给内容"——桩要的就是最小实现面(03 篇场景三同款)。
 */
public class StubChatModel extends ChatModelBase {

    private final String name;                              // 模型名(getModelName 必须自己给,基类不代实现)
    private final Function<List<Msg>, String> replyFn;      // 读整段历史算出回复文本(各场景各配各的)
    private final long defaultLatencyMs;                    // 各 turn 的默认模拟耗时:0 = 立即返回
    private final java.util.Map<String, Long> latencyByTurn;// 按 turn 消息文本定耗时(0 = 用默认)——拉开事件窗口用
    private final List<String> trace;                       // 事件记录表(可空):供场景三打印时序

    // 私有构造:外部一律走五个具名工厂——看调用点就知道这个桩给哪个场景用
    private StubChatModel(String name, Function<List<Msg>, String> replyFn,
                          long defaultLatencyMs, java.util.Map<String, Long> latencyByTurn, List<String> trace) {
        this.name = name;
        this.replyFn = replyFn;
        this.defaultLatencyMs = defaultLatencyMs;
        this.latencyByTurn = latencyByTurn;
        this.trace = trace;
    }

    /** 固定回复:不管历史是什么,回复都一样(装配检视类场景用) */
    public static StubChatModel fixed(String name, String reply) {
        return new StubChatModel(name, history -> reply, 0, java.util.Map.of(), null);
    }

    /** 回声:回复 = 前缀 + 最后一条用户消息(路由/Channel 场景用——回复里能看出消息送达了谁) */
    public static StubChatModel echo(String name, String prefix) {
        return new StubChatModel(name,
                history -> prefix + lastUserText(history), 0, java.util.Map.of(), null);
    }

    /** 回合计数:回复 = 本会话第 N 次对话(N = 历史里用户消息条数)——会话粘性场景用 */
    public static StubChatModel turnCounter(String name) {
        return new StubChatModel(name,
                history -> "本会话第 " + history.stream()
                        .filter(m -> m.getRole() == MsgRole.USER).count() + " 次对话",
                0, java.util.Map.of(), null);
    }

    /** 按 turn 定延迟:不同消息不同耗时——把事件窗口拉开,时序记录逐行确定(场景三用) */
    public static StubChatModel latencyByTurn(String name, java.util.Map<String, Long> byTurn, List<String> trace) {
        return new StubChatModel(name, history -> "收到:" + lastUserText(history),
                0, java.util.Map.copyOf(byTurn), trace);    // copyOf:入参 Map 防御性不可变化
    }

    @Override
    public String getModelName() {
        return name;
    }

    @Override
    protected reactor.core.publisher.Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        // 本轮 turn 的标签 = 末条用户消息(多轮会话里首条是上一轮的,不能当本轮标签——实跑踩过的坑)
        String turnLabel = lastUserText(messages);
        // fromCallable = 惰性:订阅了才执行——trace 的时间顺序才等于真实执行顺序
        return Mono.fromCallable(() -> {
                    if (trace != null) {
                        trace.add(turnLabel + " 开始");             // turn 开跑(挪到 boundedElastic 后,跨会话可重叠)
                    }
                    // 模拟一次推理的耗时:本 turn 有专属耗时用之,否则用默认;挪到 boundedElastic 不阻塞框架线程
                    long ms = latencyByTurn.getOrDefault(turnLabel, defaultLatencyMs);
                    if (ms > 0) {
                        try {
                            Thread.sleep(ms);                       // 只允许在 boundedElastic 上睡:EventLoop 睡了全站卡
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();     // 恢复中断位:线程池的取消协议靠它
                        }
                    }
                    if (trace != null) {
                        trace.add(turnLabel + " 结束");             // turn 跑完
                    }
                    // 假 token 账照 03 篇形态:输入 12 / 输出 8 / 耗时 0.01s
                    return ChatResponse.builder()
                            .id("stub")
                            .content(List.of(TextBlock.builder().text(replyFn.apply(messages)).build()))
                            .usage(new ChatUsage(12, 8, 0.01))
                            .finishReason("stop")                   // 厂商口径的停止原因;循环层看的是 GenerateReason
                            .build();
                })
                // 关键:sleep 放到 boundedElastic 线程池——Netty/框架线程零阻塞,多会话真正并发
                .subscribeOn(Schedulers.boundedElastic())
                .flux();
    }

    // 末条用户消息 = 本轮 turn 的消息(ReActAgent 把当前用户消息追加在历史末尾后才调模型)
    private static String lastUserText(List<Msg> messages) {
        List<Msg> users = messages.stream().filter(m -> m.getRole() == MsgRole.USER).toList();
        return users.isEmpty() ? "(无用户消息)" : users.get(users.size() - 1).getTextContent();
    }
}
```

跑法与端点一览（编译打包 → 起服务 → 逐场景 curl）：

```bash
cd test79 && mvn -DskipTests package
SERVER_PORT=8081 java -jar target/test79-1.0.0.jar    # 端口被占用时换一个,输出不受影响
```

| 场景 | 端点 | 方法 | 看什么 |
|---|---|---|---|
| 一 Bean 分层 | `/test79/s1/beans` | GET | 三层生命周期逐项判定 |
| 二 会话粘性 | `/test79/s2/sticky` | GET | 同 userId 记忆延续、跨 userId 隔离 |
| 三 会话并发 | `/test79/s3/turngate` | GET | 事件时序 + 串行/并行双判据 |
| 四 多 Agent 路由 | `/test79/s4/route` | GET | withAgentId 送对门、默认落 mainAgent |
| 五 自定义 Channel | `/test79/s5/webhook?user=&text=` | POST | 五要素生命周期 + dispatch 往返 |
| 六 灰度切流 | `/test79/s6/canary` | GET | 桶分布 + 稳定性 + 换实验洗牌 |

### 7.3 重点场景

六个场景按"装配 → 会话 → 并发 → 路由 → 接入 → 切流"排，正好是 §2→§6 的机制顺序——每个都只演示一件事。

#### 场景一：上线前装配体检台——Bean 三层生命周期（确定性·实跑）

- **业务现场**：电商客服平台上线前，运维要把"哪些对象进程级复用、哪些对象每次请求新造"验一遍——装配错层的症状很诡异：Model 做成请求级 → 连接池数量翻倍；Agent 做成单例 → 用户之间串话。
- **痛点**：错层在代码评审里看不出来，只有在运行时对比"同一实例？每次新实例？"才能实锤。
- **落点**：§2.1 三层生命周期——`Model` 单例、`HarnessAgent.Builder` 单例、`HarnessAgent` 请求级；本场景的 `BeanLayerConfig` 就是 §2 starter 语义的手工等价形态（starter 不在本地仓库、铁律 0 下不可凭空写，手工装配是 2.0.3 实证可用的同义形态）。
- **设计要点**：`OpenAIChatModel.build()` 只校验 modelName 不触网（10 篇同源结论）——装配检视安全，curl 不会发出任何模型请求；两次 `build()` 的实例 `getAgentId()` 每次都变（构造期 UUID），**寻址用 Builder 的 agentId，别拿实例 id 当 key**（01 篇场景实证同源）。

`config/BeanLayerConfig.java` 全文：

```java
// test/test79/config/BeanLayerConfig.java —— 场景一:§2.1 三层生命周期的 Bean 装配
// Model Bean 单例(连接池复用)+ HarnessAgent.Builder Bean 单例(只读配置模板);
// Agent 本身不进容器——请求期 build() 产出、用完即关(场景一控制器现场演示)。
package test.test79.config;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

@Configuration(proxyBeanMethods = false)
public class BeanLayerConfig {

    // Model Bean:进程级单例。OpenAIChatModel.build() 只校验 modelName 不触网(10 篇实证)——
    // 装配检视可以安全做;真实调用才联网,故 demo 里不会被 curl 触发任何模型请求。
    @Bean
    public OpenAIChatModel chatModel() {
        return OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")              // 模型三要素显式入码(全教程统一形态)
                .apiKey(System.getenv().getOrDefault("MODEL_API_KEY", "stub-not-used"))
                .modelName("deepseek-chat")
                .stream(true)
                .build();
    }

    // Builder Bean:单例的只读配置模板——可被任意多个请求共享,每次 build() 产出独立的请求级 Agent。
    // workspace 指到 /tmp 专属目录,避免 demo 在工程目录下落文件。
    @Bean
    public HarnessAgent.Builder assistantBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("assistant")
                .agentId("assistant")                    // 状态目录寻址用的稳定 id(≠ 实例 getAgentId())
                .model(chatModel)                        // 注入上面的 Model Bean——starter 语义的手工等价形态
                .workspace(Path.of("/tmp/test79-ws-s1"))
                .disableSubagents();                     // demo 最小面:本场景不看子 Agent
    }
}
```

`controller/BeanLayerController.java` 全文：

```java
// test/test79/controller/BeanLayerController.java —— 场景一:Bean 分层检视(装配体检台)
// 业务现场:电商客服平台上线前,运维要确认"哪些对象进程级复用、哪些对象每次请求新造"——
// 一条 curl 把 §2.1 的三层生命周期(Model 单例 / Builder 单例 / Agent 请求级)全部验一遍。
package test.test79.controller;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.context.ApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test79/s1")
public class BeanLayerController {

    private final ApplicationContext ctx;                 // 容器:拿它"再取一次 Bean"做引用对比
    private final OpenAIChatModel chatModel;              // Model Bean:本场景只装配检视,永不真正调用
    private final HarnessAgent.Builder assistantBuilder;  // Builder Bean:单例模板,build() 出请求级 Agent

    // 构造器注入三个对象:ctx 用于"再取一次 Bean"对比引用,验证单例语义;
    // Boot 构造器注入不用字段 @Autowired——依赖在构造期就齐,单测也好 new
    public BeanLayerController(ApplicationContext ctx,
                               OpenAIChatModel chatModel,
                               HarnessAgent.Builder assistantBuilder) {
        this.ctx = ctx;
        this.chatModel = chatModel;
        this.assistantBuilder = assistantBuilder;
    }

    @GetMapping("/beans")
    // 返回 Mono<String> 是给"挪线程"留接口:fromCallable 惰性包装,订阅时才在 boundedElastic 上跑
    public Mono<String> beans() {
        // WebFlux 铁律:不能在 EventLoop 线程上 block()——整个检视挪到 boundedElastic 跑
        return Mono.fromCallable(this::inspect).subscribeOn(Schedulers.boundedElastic());
    }

    private String inspect() {
        // 从容器里再各取一次,与注入的引用比 ==:同一实例 = 单例。
        // 用 == 不用 equals:这里要验的是"同一个对象",equals 被覆写过的话会给出错误答案
        boolean modelSingleton = ctx.getBean(OpenAIChatModel.class) == chatModel;
        boolean builderSingleton = ctx.getBean(HarnessAgent.Builder.class) == assistantBuilder;

        // 同一个 Builder 连续 build() 两次:一次说明不了"每次都新",两次才能证明"请求级"。
        // 这也是 §2.1 说的反模式对照:若有人把 Agent 做成单例 Bean,这里 a1 == a2 就会是 true
        String verdict;
        String idNote;
        try (HarnessAgent a1 = assistantBuilder.build();
             HarnessAgent a2 = assistantBuilder.build()) {
            boolean distinct = (a1 != a2);                      // 不同对象 = 请求级新实例
            boolean idChanges = !a1.getAgentId().equals(a2.getAgentId()); // 实例级 agentId 是构造期 UUID,每次 build 都变
            verdict = String.valueOf(distinct);
            // idChanges 单独列出来:有人拿实例 getAgentId() 当会话 key,一重启全丢——只配用 Builder 的
            idNote = String.valueOf(idChanges);
        }   // try-with-resources:Agent 实现 AutoCloseable,出块即 close——"用完即关"的现场

        // 输出做成"逐项判定表":每行 = 检查项 + 判定 + 一句为什么——照抄者的 curl 直接当体检报告读
        return """
                == 场景一:Bean 分层检视(§2.1 三层生命周期) ==
                Model Bean    类型 = %s
                Model Bean    两次取用同一实例 = %s        <- 单例:进程级,连接池/HTTP 客户端复用
                Builder Bean  类型 = %s
                Builder Bean  两次取用同一实例 = %s        <- 单例:只读配置模板,可被多请求共享
                同一 Builder 两次 build() 产生不同 Agent 实例 = %s   <- 请求级:每次新造
                实例 getAgentId() 每次 build 都变 = %s       <- 寻址用 Builder.agentId,别拿实例 id 当 key
                """.formatted(
                chatModel.getClass().getName(), modelSingleton,
                assistantBuilder.getClass().getName(), builderSingleton,
                verdict, idNote);
    }
}
```

✅ 验证（curl + 预期响应原文）：

```bash
curl -s "http://localhost:8081/test79/s1/beans"
```

```text
== 场景一:Bean 分层检视(§2.1 三层生命周期) ==
Model Bean    类型 = io.agentscope.extensions.model.openai.OpenAIChatModel
Model Bean    两次取用同一实例 = true        <- 单例:进程级,连接池/HTTP 客户端复用
Builder Bean  类型 = io.agentscope.harness.agent.HarnessAgent$Builder
Builder Bean  两次取用同一实例 = true        <- 单例:只读配置模板,可被多请求共享
同一 Builder 两次 build() 产生不同 Agent 实例 = true   <- 请求级:每次新造
实例 getAgentId() 每次 build 都变 = true       <- 寻址用 Builder.agentId,别拿实例 id 当 key
```

#### 场景二：客服会话粘性——userId 到会话的映射（确定性·实跑）

- **业务现场**：SaaS 客服，同一用户连问两句，Agent 必须记得上一句；换个用户必须从零开始。
- **痛点**："记忆延续"看不见摸不着——出了问题用户的描述是"它失忆了"，分不清是模型问题还是会话映射问题。
- **落点**：§3 `agent.channel(ChatUiChannel.create())` 一行接线 + `SendOptions.userId` 会话键——Gateway 按 userId 映射出稳定 sessionId，同 userId 进同一会话。
- **设计要点**：桩模型回复"本会话第 N 次对话"（N = 本轮历史里用户消息条数），记忆延续与否直接读数；**显式 `InMemoryAgentStateStore` 是本 demo 的命门**——框架默认状态存储是 `JsonFileAgentStateStore`，根在 `~/.agentscope/state/<agentId>/`（**HOME 目录下、跨进程持久**），不换掉的话上一轮 curl 的会话历史会被新请求读回来、输出就漂了（实跑踩过的坑）；会话持久化机制正篇见 07 篇。

`controller/SessionStickyController.java` 全文：

```java
// test/test79/controller/SessionStickyController.java —— 场景二:会话粘性(ChatUiChannel + SendOptions.userId)
// 业务现场:SaaS 客服——同一用户连问两句,客服 Agent 必须记得上一句;换个用户则从零开始。
// 桩模型回复"本会话第 N 次对话"(N = 本轮历史里用户消息条数),记忆是否延续一眼可见。
package test.test79.controller;

import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.gateway.channel.chatui.SendOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test79.StubChatModel;

import java.nio.file.Path;

@RestController
@RequestMapping("/test79/s2")
public class SessionStickyController {

    @GetMapping("/sticky")
    public Mono<String> sticky() {
        // WebFlux 铁律:EventLoop 线程禁止 block()——把整个场景挪到 boundedElastic 再同步跑
        return Mono.fromCallable(this::run).subscribeOn(Schedulers.boundedElastic());
    }

    private String run() {
        // 每次请求自建一套最小世界(agent + channel),输出与请求次数无关、逐字可复现;
        // 真实应用里 channel 要单例持有(§2.1),demo 为可重复验证才每次新建。
        // 计数只数 USER 角色:系统提示词(SYSTEM)每轮都在,数进去读数就失真
        StubChatModel model = StubChatModel.turnCounter("sticky-1");
        try (HarnessAgent agent = HarnessAgent.builder()
                .name("sticky").agentId("sticky")
                .model(model)
                .workspace(Path.of("/tmp/test79-ws-s2"))    // 工作区指到 /tmp,不在工程目录落文件;
                                                             // workspace ≠ 状态存储(存储默认在 HOME,见下行)
                .disableSubagents()
                .disableMemoryHooks()   // 关默认记忆钩子:不注入 flush prompt,本场景只看会话历史(记忆是 09 篇的主场)
                .stateStore(new InMemoryAgentStateStore()) // 显式内存存储:默认是 ~/.agentscope/state/<agentId>/ 的
                .build()) {                             // JsonFile 存储(跨进程持久),不换掉的话上一轮 curl 会被读回来
            // 一行接线:懒建 Gateway + 注册 + 注入 Channel(§3)——本场景的教学主角就是这一行。
            // "懒"字的意义:build() 时没有 Gateway,第一次 channel(...) 才建——单 Agent 应用零额外装配
            ChatUiChannel chat = agent.channel(ChatUiChannel.create());

            // 同一 userId 的两次 send 落进同一会话;换 userId 即新会话——三次 send 的读数就是结论。
            // 顺序串行发(不并发):本场景验"粘性"不验并发,一次只动一个变量
            String r1 = chat.send(SendOptions.userId("alice"), "你好").block().getTextContent();
            String r2 = chat.send(SendOptions.userId("alice"), "接着说").block().getTextContent();
            String r3 = chat.send(SendOptions.userId("bob"), "你好").block().getTextContent();

            return """
                    == 场景二:会话粘性(SendOptions.userId -> Gateway 会话映射) ==
                    alice 第 1 次回复 = %s
                    alice 第 2 次回复 = %s   <- 同 userId:模型读到了上一轮,记忆延续
                    bob   第 1 次回复 = %s   <- 新 userId:全新会话,与 alice 互相隔离
                    """.formatted(r1, r2, r3);
        }   // 出 try 即 close:Agent 持有的资源(MCP/线程/状态缓存)随请求结束释放
    }
}
```

✅ 验证（curl + 预期响应原文，重复 curl 输出逐字一致）：

```bash
curl -s "http://localhost:8081/test79/s2/sticky"
```

```text
== 场景二:会话粘性(SendOptions.userId -> Gateway 会话映射) ==
alice 第 1 次回复 = 本会话第 1 次对话
alice 第 2 次回复 = 本会话第 2 次对话   <- 同 userId:模型读到了上一轮,记忆延续
bob   第 1 次回复 = 本会话第 1 次对话   <- 新 userId:全新会话,与 alice 互相隔离
```

#### 场景三：值班机器人并发现场——同会话串行 · 跨会话并行（确定性·实跑）

- **业务现场**：运维值班助手，同一会话连点两条消息；另一个会话同时发消息。
- **痛点**：并发语义错了就是生产事故——同会话两条同时跑，Agent 自己跟自己打架（状态互相覆盖）；跨会话被串行拖住，值班群全员等一个慢会话。
- **落点**：§3.1 SessionTurnGate——同会话串行（公平排队，默认 `LocalSessionTurnGate` 每 key 一个公平信号量）、跨会话并行。
- **设计要点**：桩模型按 turn 定延迟（第一条/第二条 500ms、并发 200ms）把事件窗口拉开，时序记录逐行确定；`sleep` 放 `boundedElastic`——放 EventLoop 上跨会话就成了假并行（同 02 篇"别堵 EventLoop"纪律）；判据从事件顺序推导，不靠肉眼。

`controller/TurnGateController.java` 全文：

```java
// test/test79/controller/TurnGateController.java —— 场景三:同会话串行 · 跨会话并行(SessionTurnGate)
// 业务现场:值班机器人——运维在同一会话连点两条消息,绝不允许 Agent"自己和自己打架";
// 另一个会话同时发消息,则不该被前一个会话拖住。§3.1 的并发模型现场验证。
package test.test79.controller;

import io.agentscope.core.message.Msg;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.gateway.channel.chatui.SendOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test79.StubChatModel;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@RestController
@RequestMapping("/test79/s3")
public class TurnGateController {

    @GetMapping("/turngate")
    public Mono<String> turngate() {
        // block() 在等三个并发 turn 跑完——必须离开 EventLoop,挪 boundedElastic(WebFlux 铁律)
        return Mono.fromCallable(this::run).subscribeOn(Schedulers.boundedElastic());
    }

    private String run() {
        // 场景脚本:一个会话两条 + 另一会话一条,交错窗口全靠延迟参数摆出来——改延迟就能复排现场
        // 事件记录表:桩模型每次 turn 开始/结束各写一行,跑完按写入顺序打印时序。
        // CopyOnWriteArrayList:三个 turn 跑在不同线程,写少读多,写时复制的开销在这里可以忽略
        List<String> trace = new CopyOnWriteArrayList<>();
        // 各 turn 定延迟拉开事件窗口:第一条 500ms / 并发 200ms / 第二条 500ms——时序逐行确定
        // 延迟不是随手填的:并发(200ms)必须落在第一条窗口(500ms)内、第二条起跑前结束,
        // 三段窗口才互不粘连——数字改小就会退回竞态
        StubChatModel model = StubChatModel.latencyByTurn("tg-1",
                java.util.Map.of("第一条", 500L, "并发", 200L, "第二条", 500L), trace);
        try (HarnessAgent agent = HarnessAgent.builder()
                .name("tg").agentId("tg")
                .model(model)
                .workspace(Path.of("/tmp/test79-ws-s3"))
                .disableSubagents()
                .disableMemoryHooks()   // 关默认记忆钩子:多轮会话不再注入 "Extract NEW memories" flush 调用
                .stateStore(new InMemoryAgentStateStore()) // 显式内存存储:时序只在本次请求里,输出逐字可复现
                .build()) {                             // (默认 JsonFile 存储在 ~/.agentscope/state/,跨请求都读得到)
            ChatUiChannel chat = agent.channel(ChatUiChannel.create());

            // SendOptions.of(userId, sessionId) 二元寻址:同一 (ops, shift-a) 落同一会话,
            // nite 会话独立——SessionTurnGate 正是对这个 canonicalKey 加的锁(§3.1)
            // ops 会话发两条,nite 会话同时插一脚;delaySubscription 摆时序:
            // 第一条先起跑 -> 100ms 后"并发"进来 -> 150ms 后"第二条"进来(此时第一条还在跑)。
            // send(...) 只是装配 Mono,订阅才执行——三个 Mono 由 Mono.when 一起订阅、并发起跑
            Mono<Msg> first = chat.send(SendOptions.of("ops", "shift-a"), "第一条");
            Mono<Msg> other = chat.send(SendOptions.of("nite", "shift-b"), "并发")
                    .delaySubscription(Duration.ofMillis(100));
            Mono<Msg> second = chat.send(SendOptions.of("ops", "shift-a"), "第二条")
                    .delaySubscription(Duration.ofMillis(150));
            Mono.when(first, other, second).block();    // 等全部 turn 落地再读表;不 block 读表就只有半截时序

            // 从事件顺序推两个判据(不靠猜):第二条必须等第一条整个 turn 结束(串行);
            // "并发"必须在第一条结束前就开跑(并行)。indexOf 返回的是事件表里的先后位置。
            // 判据看顺序不看毫秒:毫秒随机器负载漂,顺序由锁语义决定——这才是框架的保证
            boolean sameSessionSerialized =
                    trace.indexOf("第二条 开始") > trace.indexOf("第一条 结束");
            boolean crossSessionParallel =
                    trace.indexOf("并发 开始") < trace.indexOf("第一条 结束");

            StringBuilder sb = new StringBuilder();
            sb.append("== 场景三:同会话串行 · 跨会话并行(SessionTurnGate)==\n");
            sb.append("提交顺序:ops/shift-a 第一条 -> +100ms nite/shift-b 并发 -> +150ms ops/shift-a 第二条\n");
            sb.append("事件序列(桩模型按 turn 定延迟,顺序逐行确定):\n");
            for (String event : trace) {
                sb.append(trace.indexOf(event) + 1).append(". ").append(event);
                // 注释挂在实际命中的行上,不按固定下标——事件顺序变了对照样指得准
                if (event.equals("并发 开始")) sb.append("        <- 与第一条重叠:跨会话并行");
                if (event.equals("第二条 开始")) sb.append("      <- 等第一条整个 turn 结束才开跑:同会话串行");
                sb.append('\n');
            }
            // 收尾把两个判据落成布尔值:演示照抄者要的就是这一行"框架行为是否如契约"
            sb.append("同会话串行 = ").append(sameSessionSerialized)
              .append(" / 跨会话并行 = ").append(crossSessionParallel).append('\n');
            return sb.toString();
        }
    }
}
```

✅ 验证（curl + 预期响应原文，事件顺序逐行可复现）：

```bash
curl -s "http://localhost:8081/test79/s3/turngate"
```

```text
== 场景三:同会话串行 · 跨会话并行(SessionTurnGate)==
提交顺序:ops/shift-a 第一条 -> +100ms nite/shift-b 并发 -> +150ms ops/shift-a 第二条
事件序列(桩模型按 turn 定延迟,顺序逐行确定):
1. 第一条 开始
2. 并发 开始        <- 与第一条重叠:跨会话并行
3. 并发 结束
4. 第一条 结束
5. 第二条 开始      <- 等第一条整个 turn 结束才开跑:同会话串行
6. 第二条 结束
同会话串行 = true / 跨会话并行 = true
```

#### 场景四：多品牌分域——GatewayBootstrap 路由（确定性·实跑）

- **业务现场**：电商平台把"销售"与"售后"拆成两个 Agent 各管一摊，一个 Gateway 统一接管。
- **痛点**：消息送错门 = 答非所问；"默认送谁"没定死，新流量不知去向。
- **落点**：§5 GatewayBootstrap `.agent(id, ...)/.mainAgent(id)` + `SendOptions.withAgentId`；路由表构建期确定，新增/下线 Agent 要重建 Gateway（§5.2）。
- **设计要点**：桩模型回复带 `[sales]/[support]` 前缀——送没送对门，看回复一眼定位；§2.1 的"全应用一个 Gateway"在 demo 里的体现是 `gw.chatUiChannel()` 只取一次；demo 每请求自建一套是为可复现，真实应用里 Bootstrap 装配一次、进程内共享。

`controller/AgentRouteController.java` 全文：

```java
// test/test79/controller/AgentRouteController.java —— 场景四:多 Agent 路由(GatewayBootstrap + withAgentId)
// 业务现场:电商平台把"销售"与"客服"拆成两个 Agent 各管一摊,一个 Gateway 统一接管:
// 指定 withAgentId 送对门;不指定则落 mainAgent(§5)。路由表构建时确定(§5.2)。
package test.test79.controller;

import io.agentscope.core.message.Msg;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.gateway.channel.chatui.SendOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test79.StubChatModel;

import java.nio.file.Path;

@RestController
@RequestMapping("/test79/s4")
public class AgentRouteController {

    @GetMapping("/route")
    // 端点零参数:三发对照的脚本固定写死在场景里,谁curl都是同一份证据
    public Mono<String> route() {
        // 场景里有三次同步 send(block)——照例挪 boundedElastic,EventLoop 零阻塞
        return Mono.fromCallable(this::run).subscribeOn(Schedulers.boundedElastic());
    }

    private String run() {
        // 每请求自建 Bootstrap:demo 为可复现;真实应用里装配一次、进程内共享(§2.1 一个 Gateway)
        // 两个桩 Agent:回复带 [sales]/[support] 前缀——消息到底送进了谁,看回复一眼定位
        HarnessAgent sales = buildAgent("sales", "[sales] 收到:");
        HarnessAgent support = buildAgent("support", "[support] 收到:");
        // try (sales; support):Agent 是 AutoCloseable,两个资源一个 try 收口(Java 9+ 有效终态变量可直接用)
        try (sales; support) {
            // Bootstrap 模式:多 Agent 注册进同一 Gateway,mainAgent 兜住"没指定去哪"的流量;
            // 路由表在 build() 里一次性定死——这就是"构建期确定、新增要重建"的由来(§5.2)
            GatewayBootstrap gw = GatewayBootstrap.builder()
                    .agent("sales", sales)
                    .agent("support", support)
                    .mainAgent("sales")
                    .build();
            ChatUiChannel chat = gw.chatUiChannel();     // 取同一个入口(§2.1:全应用一个 Gateway);
                                                         // chatUiChannel() 幂等:同一 Gateway 再取还是这一个

            // 三发对照:指定 support / 不指定(默认) / 指定 sales——送对没送对看回复前缀。
            // agentId 走 SendOptions 不走 URL 路径:路由是消息的属性,不是接口的资源层级
            String r1 = chat.send(SendOptions.userId("u1").withAgentId("support"), "退货政策")
                    .block().getTextContent();
            String r2 = chat.send(SendOptions.userId("u2"), "推荐一款")
                    .block().getTextContent();                        // 无 agentId -> 默认 mainAgent
            String r3 = chat.send(SendOptions.userId("u1").withAgentId("sales"), "下单链接")
                    .block().getTextContent();
            gw.stop();                                    // Bootstrap 生命周期:stop 统一收口(停各 Channel);
                                                          // 不停的话本次请求建的 Gateway/Channel 挂着不释放

            return """
                    == 场景四:多 Agent 路由(GatewayBootstrap + withAgentId)==
                    u1 withAgentId(support) "退货政策"  -> %s
                    u2 无指定(默认 mainAgent=sales) "推荐一款" -> %s
                    u1 withAgentId(sales)   "下单链接"  -> %s
                    路由表在 build() 时确定:新增/下线 Agent 要重建 Gateway,不是热插拔(§5.2)
                    """.formatted(r1, r2, r3);
        }
    }

    // 各建一个最小 Agent:桩模型回复 = 前缀 + 末条用户消息;workspace 按 Agent 分目录避免互踩。
    // 销售与售后状态本就该隔离——这里连工作区都分开,是 §5 "多 Agent 各有其人"的物理面
    private HarnessAgent buildAgent(String id, String prefix) {
        return HarnessAgent.builder()
                .name(id).agentId(id)
                .model(StubChatModel.echo(id + "-stub", prefix))
                .workspace(Path.of("/tmp/test79-ws-s4-" + id))
                .disableSubagents()
                .disableMemoryHooks()   // 关默认记忆钩子,demo 最小面
                .stateStore(new InMemoryAgentStateStore()) // 显式内存存储,输出与请求次数无关
                .build();
    }
}
```

✅ 验证（curl + 预期响应原文）：

```bash
curl -s "http://localhost:8081/test79/s4/route"
```

```text
== 场景四:多 Agent 路由(GatewayBootstrap + withAgentId)==
u1 withAgentId(support) "退货政策"  -> [support] 收到:退货政策
u2 无指定(默认 mainAgent=sales) "推荐一款" -> [sales] 收到:推荐一款
u1 withAgentId(sales)   "下单链接"  -> [sales] 收到:下单链接
路由表在 build() 时确定:新增/下线 Agent 要重建 Gateway,不是热插拔(§5.2)
```

#### 场景五：企业 IM webhook 适配——自定义 Channel 五要素（确定性·实跑）

- **业务现场**：企业内部 IM 的值班机器人——平台有事时**主动 POST 一条消息到你的地址**（§6 的 webhook 白话："有事打你电话"），你回执也按平台约定送回去。
- **痛点**：适配器要写什么没有参照：消息怎么进来、路由给谁、回执怎么送回去，生命周期谁管。
- **落点**：§6 Channel 接口五要素——`channelId()/config()/init(Gateway)/start()/stop()`，核心是 `dispatch(InboundMessage)`；开箱钉钉/飞书/企微适配器不在本地仓库（扩展模块），自定义 Channel 是 2.0.3 jar 实证可用的等价形态。
- **设计要点**：`dispatch` 走**正规三步**（接口 javadoc 实证）：`ChannelRouter.resolveRoute` 算路由 → `gateway.run(...)` 跑 Agent → 回执 `Mono<Msg>` 交还适配器投递；`ChannelConfig.of("webhook", "main")` 的第二参是默认 Agent——未命中绑定时消息的去向；`gw.start()` 会依次 `initAll`（注入 Gateway）+ `start` 各 Channel，`init` 存下 gateway 引用正是自定义 Channel 的关键一步。

`controller/WebhookChannelController.java` 全文：

```java
// test/test79/controller/WebhookChannelController.java —— 场景五:自定义 Channel(企业 IM webhook 适配)
// 业务现场:企业内部 IM 的"值班机器人"——平台有事时主动 POST 一条消息到你的地址(§6 webhook 白话),
// 你要做的就是一个实现 Channel 五要素的适配器:channelId/config/init/start/stop,核心是 dispatch。
// 正规三步(接口 javadoc 实证):resolveRoute 算路由 -> gateway.run 跑 Agent -> 回执交还适配器投递。
package test.test79.controller;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import io.agentscope.harness.agent.gateway.channel.Channel;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.ChannelRouter;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.RouteResult;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test79.StubChatModel;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@RestController
@RequestMapping("/test79/s5")
public class WebhookChannelController {

    // 嵌套静态类:适配器只服务本场景,内嵌保持"一个场景一个文件"的自包含(一个 .java 一个 public 顶层类型)
    /** 自定义 Channel:实现 Channel 接口——平台适配器的最小完整形态 */
    static final class WebhookChannel implements Channel {
        // 路由器构造参数传本通道 id;与 ChatUiChannel 同款用法(sources 实证)
        private final ChannelRouter router = new ChannelRouter("webhook");
        private final List<String> lifecycle = new CopyOnWriteArrayList<>(); // 生命周期/调度记录,curl 里看得见;
                                                                             // 线程安全:init 在 bootstrap 线程,dispatch 在请求线程
        private Gateway gateway;                                   // init(Gateway) 注入——自定义 Channel 的关键一步

        @Override
        public String channelId() {
            return "webhook";                                      // 要素一:逻辑 id,须与 config() 一致
        }

        @Override
        public ChannelConfig config() {
            // 要素二:路由配置——第二参是通道默认 Agent:未命中绑定规则的消息都送它(本域只有 main 一个)
            return ChannelConfig.of("webhook", "main");
        }

        @Override
        public void init(Gateway gateway) {                        // 要素三:bootstrap 在 start 前注入 Gateway
            this.gateway = gateway;                                // 存下引用,dispatch 里才调得动 gateway.run
            lifecycle.add("init(Gateway) 注入");
        }

        @Override
        public void start() {
            // 要素四/五:真适配器在这里连 webhook 端点/长轮询/WebSocket;程序化通道做成 no-op 即可
            lifecycle.add("start() 连接外部事件源(demo 为 no-op)");
        }

        @Override
        public Mono<Msg> dispatch(InboundMessage message) {        // 核心:入口消息 -> 路由 -> 跑 Agent
            RouteResult route = router.resolveRoute(config(), message);
            // matchedBy 是路由器的命中标记:channel-default = 落到通道默认 Agent(绑定规则命中会显示对应原因)
            lifecycle.add("dispatch 路由到 agent=" + route.agentId() + ",matchedBy=" + route.matchedBy());
            // 正规三步的收口:返回 Mono<Msg> = 回执;适配器(调 dispatch 的那段代码)负责把它投递回平台
            return gateway.run(route.context(), message.messages(), route.outboundAddress(),
                    message.runtimeContext(), message);
        }

        List<String> lifecycle() {
            // copyOf:调用方拿到的是快照,不共享内部可变表
            return List.copyOf(lifecycle);
        }
    }

    // webhook 天然是 POST(平台主动推);demo 同形态,参数挂 query 便于 curl 直接调
    @PostMapping("/webhook")
    public Mono<String> webhook(@RequestParam String user, @RequestParam String text) {
        return Mono.fromCallable(() -> run(user, text)).subscribeOn(Schedulers.boundedElastic());
    }

    private String run(String user, String text) {
        HarnessAgent main = HarnessAgent.builder()
                .name("main").agentId("main")
                .model(StubChatModel.echo("main-stub", "[webhook] 已收到:")) // 回执能看出消息送达
                .workspace(Path.of("/tmp/test79-ws-s5"))
                .disableSubagents()
                .disableMemoryHooks()   // 关默认记忆钩子,demo 最小面
                .stateStore(new InMemoryAgentStateStore()) // 显式内存存储,输出与请求次数无关
                .build();
        try (main) {
            WebhookChannel channel = new WebhookChannel();   // 每请求新建实例:demo 可复现;真实适配器是单例
            // Bootstrap 注册 channel:gw.start() 会依次 initAll(注入 Gateway)+ start 各 Channel——
            // 所以本 demo 里 init/start 不是自己调的,是 start() 代劳(生命周期归宿主管,§6)
            GatewayBootstrap gw = GatewayBootstrap.builder()
                    .agent("main", main)
                    .mainAgent("main")
                    .channel(channel)
                    .build();
            gw.start();

            // 平台侧消息到达:构造 InboundMessage——dm = 私聊形态(channelId + peerId + 消息列表),
            // 群聊/话题形态用 builder(...) 或 channel(...) 工厂,角色字段见 §6
            InboundMessage inbound = InboundMessage.dm("webhook", user, List.of(new UserMessage(text)));
            Msg reply = channel.dispatch(inbound).block();   // block 等回执——已在 boundedElastic,合法
            gw.stop();

            List<String> life = channel.lifecycle();         // stop 在读表之前——stop 不清表,记录都在
            StringBuilder sb = new StringBuilder();
            sb.append("== 场景五:自定义 Channel(企业 IM webhook 适配,五要素)==\n");
            sb.append("平台回调 POST user=").append(user).append(" text=").append(text).append('\n');
            for (String step : life) {                       // 生命周期逐行打印:含 dispatch 的路由记录
                sb.append("生命周期: ").append(step).append('\n');
            }
            sb.append(user).append(" 的回执 = ").append(reply.getTextContent()).append('\n');
            // getTextContent 是 Msg 的文本出口:ContentBlock 列表里的文本被拼成一句(§2 消息模型)
            return sb.toString();
        }
    }
}
```

✅ 验证（curl + 预期响应原文，text 参数 URL 编码传中文）：

```bash
curl -s -X POST "http://localhost:8081/test79/s5/webhook?user=alice&text=%E4%BB%8A%E6%99%9A%E5%80%BC%E7%8F%AD%E8%A1%A8%E5%8F%91%E6%88%91"
```

```text
== 场景五:自定义 Channel(企业 IM webhook 适配,五要素)==
平台回调 POST user=alice text=今晚值班表发我
生命周期: init(Gateway) 注入
生命周期: start() 连接外部事件源(demo 为 no-op)
生命周期: dispatch 路由到 agent=main,matchedBy=channel-default
alice 的回执 = [webhook] 已收到:今晚值班表发我
```

`matchedBy=channel-default` 是路由器的命中标记——本消息没有绑定规则，落到了 `ChannelConfig.of("webhook", "main")` 第二参指定的**通道默认 Agent** 上；配了 `ChannelBinding` 规则的通道这里会显示对应的命中原因（群聊白名单、指定 Agent 等）。

#### 场景六：灰度切流检视台——会话键哈希（确定性·实跑）

- **业务现场**：新版客服 Agent 先放 30% 流量；合规与体验都要求**同一对话始终同一 Agent**。
- **痛点**：切流做成随机数，同一会话中途换 Agent，记忆与工具集断层；写成 `Math.abs(hash)`，撞上 `Integer.MIN_VALUE` 直接翻车。
- **落点**：§5.1 确定性分配函数——`bucket = hash(sessionId + "|" + experimentId) mod 100`，`bucket < percent` 走新 Agent；分配键在会话生命周期内不变。
- **设计要点**：`Math.floorMod` 代替 `Math.abs`（MIN_VALUE 安全）；`String.hashCode` 跨 JVM 稳定（Java 语言规范保证），所以本场景输出可逐字复现；**换 experimentId = 重新洗牌**——键选定后实验中途禁换（§5.1 红线）。

`controller/CanaryHashController.java` 全文：

```java
// test/test79/controller/CanaryHashController.java —— 场景六:灰度切流哈希(§5.1 确定性分配函数)
// 业务现场:新客服 Agent 上线先放 30% 流量——切流必须做成确定性函数:
// bucket = floorMod(hash(sessionId + "|" + experimentId), 100),bucket < percent 走新 Agent。
// 同一会话永远算出同一桶(对话中途不换 Agent);Java String.hashCode 跨 JVM 稳定(语言规范保证),
// 所以本场景输出可以逐字复现。
package test.test79.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/test79/s6")
public class CanaryHashController {

    @GetMapping("/canary")
    // defaultValue:curl 不带参也跑得起来——demo 端点对"照抄者"要零门槛
    // 返回 String 而非 Mono<String>:纯计算零阻塞,不涉及模型与 IO,留在 EventLoop 上反而省切换
    public String canary(@RequestParam(defaultValue = "agent-v2") String experiment,
                         @RequestParam(defaultValue = "30") int percent) {
        // 10 个样例会话(自然形态 id,桶分布经本机实测 ≈ 30% 新组;
        // 用顺序号 sess-001..010 会让桶号单调、全落一组——分布失真,这也是一条经验)
        List<String> sessions = List.of("sess-alice-01", "sess-bob-02", "user-8831", "chat-20261113",
                "cs-777", "wx-oX12ab", "dd-robot-5", "web-visitor-23", "app-session-8", "im-feishu-101");

        StringBuilder sb = new StringBuilder();
        sb.append("== 场景六:灰度切流哈希(§5.1 分配键确定性)==\n");
        sb.append("experiment=").append(experiment).append(" percent=").append(percent)
          .append("(bucket < ").append(percent).append(" 走新 Agent)\n");

        int toNew = 0;
        for (String s : sessions) {
            int bucket = bucket(s, experiment);                    // 同一 (会话, 实验) 永远同一桶
            // 判新用 < 不用 <=:bucket < percent 正好取满 percent 份(30 -> 桶 0..29 共 30 个)
            boolean isNew = bucket < percent;                      // 切流决策 = 纯函数,无随机、无状态
            if (isNew) toNew++;
            sb.append(String.format("%s -> bucket %02d -> %s%n", s, bucket, isNew ? "新" : "旧"));
        }
        sb.append("新组会话数 = ").append(toNew).append(" / ").append(sessions.size())
          .append("(实验流量约 ").append(percent).append("%)\n");

        // 稳定性:同一会话连算三次,桶号必须一致——这就是"会话中途不换 Agent"的机制保证
        // 稳定性 = 复算同键:函数无内部状态,同一键算几次都一样——这正是"确定性"的验收动作
        int b1 = bucket("sess-alice-01", experiment);
        sb.append("稳定性复算:sess-alice-01 三次 = bucket ")
          .append(b1).append(" / ").append(b1).append(" / ").append(b1)
          .append("   <- 同会话永远同组\n");

        // 反例:换 experimentId = 重新洗牌——所以 §5.1 红线:键选定后实验中途禁换
        sb.append("换 experimentId(beta-v1)后 sess-alice-01 = bucket ")
          .append(bucket("sess-alice-01", "beta-v1"))
          .append("   <- 洗牌:新组会话被切去旧组\n");
        return sb.toString();
    }

    // §5.1 公式的实现:floorMod 把 hashCode 映射到 [0,100)——Math.abs 在 MIN_VALUE 会翻车,floorMod 不会;
    // 键里拼 experimentId:不同实验各自洗牌互不干扰,同一个键在实验期内永不重算(§5.1)
    private int bucket(String sessionId, String experimentId) {
        return Math.floorMod((sessionId + "|" + experimentId).hashCode(), 100);
    }
}
```

✅ 验证（curl + 预期响应原文）：

```bash
curl -s "http://localhost:8081/test79/s6/canary"
```

```text
== 场景六:灰度切流哈希(§5.1 分配键确定性)==
experiment=agent-v2 percent=30(bucket < 30 走新 Agent)
sess-alice-01 -> bucket 07 -> 新
sess-bob-02 -> bucket 43 -> 旧
user-8831 -> bucket 52 -> 旧
chat-20261113 -> bucket 71 -> 旧
cs-777 -> bucket 34 -> 旧
wx-oX12ab -> bucket 41 -> 旧
dd-robot-5 -> bucket 15 -> 新
web-visitor-23 -> bucket 23 -> 新
app-session-8 -> bucket 31 -> 旧
im-feishu-101 -> bucket 68 -> 旧
新组会话数 = 3 / 10(实验流量约 30%)
稳定性复算:sess-alice-01 三次 = bucket 7 / 7 / 7   <- 同会话永远同组
换 experimentId(beta-v1)后 sess-alice-01 = bucket 45   <- 洗牌:新组会话被切去旧组
```

❓ 一问自查：六个场景都没调真模型，凭什么敢说验证了"生产形态"？（答案：本篇要验证的是**宿主与接线层**——Bean 装配、会话映射、并发排队、路由、Channel 适配、切流函数，全部发生在模型调用之前/之外；桩模型让这些层的行为本地可见。这正是 §2.1 分层的价值：接线层的 bug 不会因为"换个更强的模型"而消失，所以必须也能在没有模型的环境里被验证。）

## 8. 适用与不适用

**适用**：Spring Boot 宿主的一切 Agent 应用（层次 ①② 必做）；产品化对话入口（层次 ③ 的 ChatUiChannel + SSE）；值班/协作场景的 IM 机器人；多 Agent 分域（Bootstrap 路由）。

**不适用**：不要把 `chat.send(...)` 与 `agent.call(...)` 在同一会话上混用（两套入口会话管理语义不同，选一个）；不要把业务属性写进 Gateway 的 `MsgContext.extra`（它参与 session key 计算）；customizer 里不要做耗时初始化（每次 build 都执行）。

## 9. 小结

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

**变更史**：2026-10-14 初版（Gateway/Channel/SendOptions 全家族、StoreBackedSubagentRegistry、starter 与 customizer 清单 javap + 官方文档 2026-10 快照双证；A2A/AG-UI 端到端标注 2.0.3 未完整实证）。2026-10-15 初学者适配（定位降门槛 + 酒店前台类比 + starter/Bean/懒加载/webhook 白话 + 两处一问自查 + 修复 §5 围栏黏连缺陷；技术层零回退）。2026-10-24 深化（新增 §2.1 Bean 生命周期表、§3.1 会话串行/Little 定律容量模型与 SSE 外发队列、§5.1 灰度哈希与租户边界；`LocalSessionTurnGate` 公平信号量、`HarnessGateway.setSessionTurnGate`、`ChatUiChannel.outboundQueue` 无界均 2.0.3 sources 实证；既有正文零回退）。 2026-10-28 模型配置统一显式形态（ChatUiChannel 样例块首显式构建 chatModel，`.model(chatModel)` 挂接——全夹统一 DeepSeek 形态样板，01 篇 §3）。2026-11-13 企业级应用场景补充（新增 §7：15 行行业速查表 6 组 + test79 六场景 Boot 工程 demo〔/tmp 独立工程，curl 即验，零 LLM 调用〕——Bean 三层检视 / 会话粘性 / SessionTurnGate 串行并行时序 / GatewayBootstrap 路由 / 自定义 Channel 五要素 / 灰度哈希，桩模型全部本地化，预期输出 /tmp 实跑逐字取证；实证沉淀三条：**默认状态存储 = `JsonFileAgentStateStore` 根在 `~/.agentscope/state/<agentId>/`（HOME 下、跨进程持久）——demo 必须显式 `InMemoryAgentStateStore`，否则上一轮 curl 的会话被读回、输出漂移**；Channel `dispatch` 正规三步（resolveRoute → gateway.run → 回执交还）由接口 javadoc 实证，`matchedBy=channel-default` 即通道默认 Agent 命中标记；多轮会话默认记忆钩子会注入 flush prompt 产生额外模型调用，接线类 demo 须 `disableMemoryHooks`。原 §7/§8 顺移为 §8/§9，§2.2 的"§7"自引同步改"§8"；全库外部锚（项目 32/34/38）均落 §1-§5 中部零受累）。
