# ReActAgent 内核与模型层

> **定位**：本篇拆开推理内核——ReAct 循环怎么转、模型怎么接、结构化输出怎么选路径、模型故障怎么自愈，约 30 分钟。读者画像：**初学者按序读**——§1 先把循环的图画懂（这是全夹的地基；§1.1 给四阶段的源码落点、§1.2 给全部终止路径），§2-4 讲模型怎么接（§2.1/§2.2 给 `Model` 与 `Formatter` 规格，三种接法按需选读），§5-6 讲两个生产话题，§7 是进阶内容（接私有模型，初学可跳过回头再看）。前置阅读：[教程 26-AgentScopeJava框架/02-消息模型与事件流]。签名以本地 `agentscope-core:2.0.3` javap 实证为准。

## 1. ReAct 循环：一次 call 的骨架

ReAct（Reasoning + Acting，"推理-行动"循环）不是 AgentScope 的发明，而是它把这个循环做成了内核。先用做饭类比它：**尝一口汤（推理：问模型该怎么办）→ 决定加盐（模型说：调一下查盐量的工具）→ 加盐尝味（行动：执行工具，结果交回模型）→ 再尝一口（再推理）……直到觉得味道对了（模型给出最终回复）**。权限检查、HITL、中间件、事件流全部挂在这个循环的关节上——这就是 00 篇说的"底层不变，能力分层挂载"。类比失效边界：做饭的人自己尝味道，而这里"尝味道"和"决定加什么"都是模型在做，工具只是它的手。

读图引导：从上往下是时间线，`loop` 框就是推理-行动的循环体——每轮推理后模型要么交回工具调用（循环继续），要么交回纯文本（循环到头）。对照点：`maxIters`（默认 10，builder 可调）是循环刹车——达到上限发 `EXCEED_MAX_ITERS` 事件并带 `MAX_ITERATIONS` 原因返回，这是防死循环的最后闸门。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant Core as ReAct 内核
    participant LLM as 模型 API
    participant T as 工具（经权限闸）

    Core->>Core: 载入会话状态（AgentState 上下文）
    loop 推理-行动循环（maxIters 默认 10 封顶）
        Core->>LLM: 推理：上下文 + 激活组工具 Schema
        alt 模型返回工具调用
            LLM-->>Core: ToolUseBlock（name + input）
            Core->>Core: 权限闸三态（deny / ask / allow）
            Core->>T: 执行 callAsync
            T-->>Core: 结果写回上下文，进入下一轮推理
        else 模型返回纯文本
            LLM-->>Core: 最终回复 Msg
            Note over Core: generateReason=MODEL_STOP，循环结束
        end
    end
    Note over Core: 另两个出口：MAX_ITERATIONS（轮数封顶）/ PERMISSION_ASKING（权限 ASK / 外部工具，挂起等人工）
```

**先猜后验**：没有工具时这个循环退化成什么？（答案：一轮推理直接到 `OUT`——这就是为什么"不带工具的 AgentScope"用起来和普通对话库没区别，循环成本为零。）

❓ 一问自查：`maxIters` 防的是什么事故？（答案：模型反复调工具不肯停的"死循环"——比如工具一直返回错误、模型一直重试；达到上限强制带 `MAX_ITERATIONS` 原因返回。）

拿这个循环与 Spring AI 的工具调用循环逐维对比（可见性 / 干预点 / 循环上限 / 悬置恢复 / 状态持久化——黑盒对白盒），见 [教程 26-AgentScopeJava框架/00-框架全景与选型定位 §4.2]。

### 1.1 四个阶段在源码里的落点

上图是概念骨架；落到 2.0.3 源码（`io.agentscope.core.ReActAgent` 内部类 `CallExecution`），一次 `call` 可以拆成下面五步。注意 **"观察（Observe）"在 AgentScope 里不是一个独立方法**——它是"工具结果写回上下文"这个动作，下一轮推理自然读到；这是理解源码时最容易找错的地方。

| 阶段 | 回答什么问题 | 源码方法（2.0.3） | 产物 | 可观察/可干预点 |
|---|---|---|---|---|
| **载入与恢复** | 这次调用从哪份状态开始？ | `doCallInner` → 加载 `AgentState`；有待执行工具调用时先处理 `ASKING` 确认/工具结果，再走 `resumeAgent()` 直接进行动阶段 | 本会话的状态槽位 | `onAgent` / `RuntimeContext` |
| **思考（Think）** | 下一步该做什么？ | `reasoning(iter, false)` → `reasoningStream` → `modelCallStream` | 一段助手消息（文本 / 思考块 / 工具调用） | `onReasoning` / `onModelCall` / 事件流 |
| **行动（Act）** | 模型要调的工具能不能执行、执行结果是什么？ | `acting(iter)` → 提取待执行工具 → 权限门 `evaluatePermissions` → 执行 → 结果写回上下文 | `ToolResultBlock` 列表 | `onActing` / `PreActing` / 事件流 |
| **观察（Observe）** | 工具结果怎么回到模型？ | **无独立方法**：结果以消息形式追加进 `state.contextMutable()`，下一轮 `reasoning` 读同一份上下文 | 更新后的上下文 | 事件流 / `AgentState` |
| **判定（Decide）** | 继续、结束，还是暂停？ | `isFinished(msg)` + 各停止事件分支 | 最终 `Msg` 或暂停态 | `Msg.getGenerateReason()` |

判定的精确规则（javap/源码实证）：

- **有工具调用** → 不结束，进入行动阶段；
- **无工具调用且有非空文本** → 结束，`GenerateReason.MODEL_STOP`；
- **无工具调用但文本为空**（例如模型把整段回答写进了"思考通道"，正文为空）→ 不静默结束，注入一条合成提醒后回到推理，累计次数受 `maxIters` 约束；
- **命中停止事件** → 按事件类型返回对应 `GenerateReason`（下表）。

### 1.2 循环终止：框架默认与自定义

"循环会不会停"是生产事故的高发区。2.0.3 的终止路径不止"模型说完了"一种，逐个列清：

| 终止路径 | 触发条件 | 默认行为 | `GenerateReason` |
|---|---|---|---|
| **自然结束** | 无工具调用 + 有可见文本 | 返回最终消息 | `MODEL_STOP` |
| **迭代上限** | `iter >= maxIters` | 先给未完成的工具调用补错误结果 → 发 `ExceedMaxItersEvent` → **额外调一次模型做总结** → 返回总结 | `MAX_ITERATIONS` |
| **权限待确认** | 任一工具调用判 ASK | 把待确认调用标 `ASKING`，发 `RequireUserConfirmEvent`，暂停 | `PERMISSION_ASKING` |
| **外部执行** | `externalTool=true` 的工具 | 挂起，等外部结果回传 | `TOOL_SUSPENDED` |
| **中间件刹车** | 推理/行动阶段收到 `RequestStopEvent` | 保留已产生的消息/结果后返回 | `REASONING_STOP_REQUESTED` / `ACTING_STOP_REQUESTED` / `MIDDLEWARE_STOP_REQUESTED` |
| **全部工具被拒** | 模型调用的工具全被用户拒绝 | **默认继续下一轮推理**（把拒绝结果给模型，让它换路）；要停需中间件发 `RequestStopEvent` | 默认无；停止时 `ALL_TOOLS_DENIED` |
| **中断** | `interrupt(...)` 在检查点被感知 | 给未完成工具补错误结果 → 写恢复消息 → 保存状态 | `INTERRUPTED` |

三个容易记错的默认值（2.0.3 实证）：

1. **`maxIters` 默认 10**（`ReActAgent.Builder` 与 `HarnessAgent.Builder` 的字段初值都是 10）；`ReactConfig.defaults()` 的常量是 20，那是直接构造配置记录时的默认值，**走 builder 时以 10 为准**——别把两个数混用；
2. **达到上限不是"直接报错"**：框架会多做一次总结模型调用（`summarizing()`），把当前局面收成一段可读回复；总结调用本身失败时，回一条"达到上限且总结失败"的文本消息，而不是把异常抛给调用方；
3. **`stopOnReject(boolean)` 的 2.0.3 实况**：builder 暴露该配置、`ReactConfig` 也有 `DEFAULT_STOP_ON_REJECT=false`，但主循环源码里**未见消费点**。想让"全部工具被拒即停"，用 05 篇 §3.2 的 `onActing` + `RequestStopEvent` 做法，不要假设这个布尔开关已经生效。

> **💡 提示**：自定义"什么时候停"的正确落点是**停止事件**而不是 `System.exit` 式硬中断——停止事件会让框架把已产生的消息与工具结果写回状态，下一轮还能接着跑；硬中断会留下"有 tool_use 没有 tool_result"的半截状态。类比：火车到站是拉制动阀（停止事件），不是直接拆铁轨（硬中断）。

❓ 一问自查：模型连续三轮都调用同一个失败工具，`maxIters=10` 时会立刻报错吗？（答案：不会立刻报错——到第 10 轮会先给未完成工具补错误结果，再额外调一次模型做总结，返回 `MAX_ITERATIONS` 的总结消息；如果总结调用也失败，则返回一条文本错误消息。）

## 2. 模型层结构：Credential 与 ChatModel

core 只保留模型**抽象**：`Model` 接口、`ChatModelBase` 抽象类、`Formatter`、`ModelRegistry` 与 `ModelProvider` SPI；六家具体实现全部在扩展模块。运行时是两层结构：

```text
CredentialBase（凭证：apiKey/baseUrl 等，可 listModels() 列模型卡片）
└── ChatModelBase（对话模型：doStream() 产 ChatResponse 流）
    ├── OpenAIChatModel        ← OpenAI 兼容端点（DeepSeek/Kimi/vLLM 反代）
    ├── OpenAIResponsesChatModel ← OpenAI 官方 Responses API
    ├── AnthropicChatModel / DashScopeChatModel / GeminiChatModel / OllamaChatModel
```

`Model` 接口暴露统一的 `stream(messages, tools, options)`，返回 `Flux<ChatResponse>`（`ChatResponse` 含内容块 + `ChatUsage`——后者是这次调用的 token 计量单：输入/输出各花了多少 token，成本核算就靠它）。实际开发不直接调它——Agent 调度它；但要直连模型做轻量调用（不进循环）时可直接用。

**Formatter** 是容易被忽略的第三层：把 `Msg` 翻译成各家 API 的请求载荷。每家默认给两个实现——`XxxChatFormatter`（单 Agent 对话，消息 1:1 映射保留角色）与 `XxxMultiAgentFormatter`（多 Agent 辩论场景，聚合连续消息并标注发言人）。做辩论类多 Agent 时切换 formatter 即可，业务代码零改动。

模型层四组件的关系一张图钉住——读图引导：core 只留抽象（Model 接口 / ChatModelBase / Formatter / Registry），六家具体实现全部在扩展模块；Formatter 是独立的第三层，切它不动业务代码：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    RA["ReActAgent<br/>model(&quot;dashscope:qwen-plus&quot;)"] --> REG["ModelRegistry 三级解析<br/>命名实例 → 自定义工厂 → SPI"]
    REG --> M["Model 接口<br/>stream(...) → Flux⟨ChatResponse⟩<br/>（含 ChatUsage token 计量）"]
    M --> IMPL["ChatModelBase 六家实现<br/>（全部在扩展模块）"]
    IMPL --> F["Formatter（第三层）<br/>Msg → 各家请求载荷<br/>对话版 / 多 Agent 辩论版"]
    IMPL -.持凭证.-> CR["CredentialBase<br/>apiKey / baseUrl · listModels()"]
```

### 2.1 `Model` 接口规格：五个方法定义"一个模型能干什么"

`Model` 是 core 里模型能力的唯一契约（javap 实证），实现类只需把厂商 SDK 包进 `doStream`：

| 方法 | 签名与默认值 | 作用 | 工程含义 |
|---|---|---|---|
| `stream` | `Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options)`（抽象） | 发起一次流式对话 | **唯一的推理入口**；`tools` 可为空，`options` 为 `null` 时用模型默认值 |
| `getModelName` | `String getModelName()`（抽象） | 日志/追踪里的模型标识 | 中间件、`ChatUsage`、Otel span 都靠它归因 |
| `supportsNativeStructuredOutput` | `default false` | 是否支持原生 `response_format` 的 JSON Schema | 决定结构化输出走 native 还是合成工具（§5） |
| `supportsNativeStructuredOutputWithTools` | `default = supportsNativeStructuredOutput()` | 带工具时是否仍能正确使用原生结构化 | 某些厂商会为了 `response_format` 放弃工具调用，故单独给开关 |
| `getContextWindowSize` | `default 0`（未知） | 模型上下文窗口 token 数 | Harness 的压缩中间件用它动态算压缩阈值；返回 0 表示"别依赖自动阈值" |

`ChatModelBase` 把 `stream` 声明为 `final`，在调用 `doStream` 外面套了一层追踪（`TracerRegistry.callModel`），并把三个开关（`contextWindowSize` / `nativeStructuredOutput` / `nativeStructuredOutputWithTools`）做成受保护字段。这解释了两件事：**为什么自定义模型只实现 `doStream` 就够了**（公共的追踪、上下文窗口、结构化能力声明由基类兜住），以及**为什么不要直接覆写 `stream`**（会绕过追踪）。

`ChatResponse` 是一次模型响应的不可变载体，五个字段：`id`（响应 ID）、`content`（`ContentBlock` 列表——文本/思考/工具调用都在这里）、`usage`（`ChatUsage` token 计量：输入/输出各多少）、`metadata`（厂商附加信息）、`finishReason`（厂商的停止原因原文）。**注意**：`finishReason` 是厂商原文（如 `stop` / `tool_calls` / `length`），不是 AgentScope 的 `GenerateReason`——后者是循环层对"这次为什么结束"的归一化结论，两者不要混用。

**流式语义**：`doStream` 返回的 `Flux<ChatResponse>` 可以是"一个响应含全部内容"，也可以是"多个增量响应各含一块"；Agent 侧用累加器（`ReasoningContext` + `TextAccumulator` / `ThinkingAccumulator` / `ToolCallsAccumulator`）把增量拼成最终 `Msg`。这就是为什么 `onModelCall` 能观察到 `TextBlockDeltaEvent` 这类细粒度事件——**流不是事后拆出来的，模型层天然就按流交付**。

### 2.2 `Formatter` 规格：厂商差异的隔离墙

`Formatter<TReq, TResp, TParams>` 是模型实现与厂商 SDK 之间的翻译器（javap 实证），三个泛型分别是"厂商请求消息类型 / 厂商响应类型 / 厂商参数构建器类型"：

| 方法 | 签名 | 职责 |
|---|---|---|
| `format` | `List<TReq> format(List<Msg> msgs)` | AgentScope 消息 → 厂商请求消息（角色、内容块、工具调用/结果都要翻译） |
| `parseResponse` | `ChatResponse parseResponse(TResp response, Instant startTime)` | 厂商响应 → AgentScope `ChatResponse`（含内容块与 usage） |
| `applyOptions` | `void applyOptions(TParams paramsBuilder, GenerateOptions options, GenerateOptions defaultOptions)` | 把温度、maxTokens、思考预算等写进厂商参数；`options` 为 null 时用默认值 |
| `applyTools` | `void applyTools(TParams paramsBuilder, List<ToolSchema> tools)` | 把工具 Schema 写进请求；另有带 `baseUrl/modelName` 的重载，用于按厂商做兼容降级（如去掉不支持的 `strict`） |
| `applyToolChoice` | `default void applyToolChoice(TParams paramsBuilder, ToolChoice toolChoice)` | 工具选择策略；默认空实现，厂商支持时才覆写（另有带 `baseUrl/modelName` 的重载） |

设计取舍（S28）：为什么把 formatter 独立成接口，而不是让每个 `ChatModel` 自己拼 JSON？因为**同一家的"单 Agent 对话"与"多 Agent 辩论"需要不同的消息聚合策略**——`XxxChatFormatter` 与 `XxxMultiAgentFormatter` 可以自由替换，而模型实现（`doStream`）不用改。类比：formatter 是插头转换器，模型是电器；换插座标准只换转换器，不拆电器。类比到此为止：转换器不只改形状，还会按厂商能力**丢弃/降级**不支持的字段（例如某些 OpenAI 兼容端点不接受某个工具参数）。

❓ 一问自查：你想接一家私有模型，厂商的请求/响应结构都很特殊。按 2.0.3 的扩展点，应该继承哪个类、实现哪个方法、再配哪个接口？（答案：继承 `ChatModelBase` 实现 `doStream`；再实现一个 `Formatter` 处理消息翻译与响应解析；最后用 `ModelRegistry.registerFactory(...)` 让 `model("myprov:xxx")` 能解析——§7 有最小三步。）

## 3. 三种接模型方式

```java
// 方式一：字符串快捷形式——key 自动读 DASHSCOPE_API_KEY，端点用内置官方地址（框架能力备查；本教程示例统一方式二显式形态，01 篇 §3）
ReActAgent.builder().model("dashscope:qwen-plus") ...
// 方式二：显式 builder（本教程统一形态）——baseUrl/apiKey/modelName 三要素全在代码里
DashScopeChatModel model = DashScopeChatModel.builder()
        .apiKey(System.getenv("DASHSCOPE_API_KEY"))
        .modelName("qwen-plus").stream(true)
        .formatter(new DashScopeChatFormatter())
        .build();
ReActAgent.builder().model(model) ...
// 方式三（Spring Boot）：提供商 starter 产 Model Bean（13 篇）
```

显式 builder 的共享字段规格（各家基本一致，javap + 官方文档双证）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `apiKey(String)` | `String` | 鉴权；部分提供商另支持 `credential(...)` 注入凭证对象 |
| `modelName(String)` | `String` | 模型标识 |
| `stream(boolean)` | `boolean` | 流式开关 |
| `baseUrl(String)` | `String` | 自定义端点（OpenAI 兼容反代必备） |
| `formatter(Formatter)` | `Formatter` | 覆盖默认消息翻译器 |
| `defaultOptions(GenerateOptions)` | `GenerateOptions` | 默认生成参数——⚠️ 方法名各家不一（javap 实证）：DashScope 系 builder 是 `defaultOptions`，**OpenAI 系 builder 是 `generateOptions`**——01 篇的 DeepSeek 路径用后者，照抄前先确认自家 builder |
| `nativeStructuredOutput(boolean)` | `boolean` | 显式开启 native 结构化路径（§5） |
| `enableThinking(boolean)` | `boolean` | 思考模式（DashScope 等支持） |

DeepSeek 走 OpenAI 兼容端点的典型配置：`OpenAIChatModel.builder().baseUrl("https://api.deepseek.com/v1").modelName("deepseek-chat")...`，或直接 `deepseek:` 前缀 + `MODEL_API_KEY`。

## 4. ModelRegistry：字符串怎么变成模型实例

`model("dashscope:qwen-plus")` 这行字符串背后是三级解析——类比在一家公司找人：先查**你自己的通讯录**（手工注册的命名实例），查不到再查**公司内线规则**（自定义工厂按规则生成），还查不到就问**总台**（SPI 扫描已安装的扩展模块）。按优先级：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 14, "rankSpacing": 22}}}%%
flowchart LR
    Q["resolve(id)"] --> R1{"1 手工注册命名实例?<br/>register(name, model)"}
    R1 -->|命中| M["返回实例"]
    R1 -->|未命中| R2{"2 自定义工厂?<br/>registerFactory(regex, factory)"}
    R2 -->|命中| M
    R2 -->|未命中| R3["3 SPI 扫描扩展模块<br/>ModelProvider.supports(id)"]
    R3 --> M
```

**缓存策略**（值得记住的坑）：`resolve(String)` 简单解析按 id 缓存复用；带 `ModelCreationContext` 的解析（多租户网关动态造模型的场景）**默认不缓存**——避免 A 租户的 apiKey 复用到 B 租户。显式要缓存用 `CachePolicy.ENABLED` 且必须给 `cacheId`。

> **⚠️ 注意**：`ModelCreationContext` 是给"集成层动态造模型"用的（按租户传 apiKey/baseUrl/options），普通应用用不到它——别为了"显得灵活"把静态配置改写成 context 动态解析，多一层间接多一类缓存问题。

## 5. 结构化输出：双路径与自动降级

让模型按 Java 类型返回结果，是工程对接的高频需求。`call` 的重载直接收类型：

```java
// AgentScope Java 2.0.3
public record WeatherResponse(String location, String temperature, String condition) {}

Msg result = agent.call(
        List.of(new UserMessage("旧金山天气如何？")),
        WeatherResponse.class,                       // 目标类型
        ctx).block();

WeatherResponse weather = result.getStructuredData(WeatherResponse.class);
System.out.println(weather.temperature());           // "18°C"
```

框架按模型能力自动选实现路径，**调用方代码两路完全相同**：

| 路径 | 触发条件 | 机制 |
|---|---|---|
| Native | `supportsNativeStructuredOutput() = true` | JSON Schema 走 `response_format`，模型原生保证合法 JSON |
| Fallback（默认路径之一） | 不支持原生时 | 注入一次性 `generate_response` 合成工具 + 瞬态系统提醒，模型以 tool call 交结构化结果 |

关键细节（工程上会真踩到的）：native 路径失败（供应商拒收/输出不合法）时**自动降级**到 fallback 重试，最多再触发 3 次推理；fallback 的合成工具**不注册进共享 Toolkit**，并发调用互不干扰。各提供商默认矩阵（官方文档实证）：OpenAI 双路原生 ✅；Kimi 原生但带工具时压制 `response_format`（需 `nativeStructuredOutputWithTools(false)`）；DeepSeek/GLM/DashScope/Anthropic/Gemini 默认走 fallback。

先白话一下机制：**JSON Schema** 是"描述 JSON 长什么样"的一份说明书（哪些字段、什么类型、哪些必填），把它交给模型，模型就知道该按什么结构回答。native 路径 = 直接把说明书交给模型 API，由 API 保证输出合法；fallback 路径 = 把说明书包装成一个"填空工具"让模型调用，用工具机制逼出结构。

不想定义 Java 类也可以直接传 `JsonNode`（JSON Schema）给 `call` 的 `JsonNode` 重载。

❓ 一问自查：你用的模型是 DeepSeek，调结构化输出会走哪条路径？如果失败了会怎样？（答案：默认走 fallback（合成工具）路径；native 路径失败时框架自动降级到 fallback 重试，最多再触发 3 次推理——调用方代码两路完全相同，无感。）

## 6. 模型容错：重试、降级与切换观察

生产模型的失败不是"会不会"而是"多久一次"。builder 两个开关 + 一个观察出口（javap + sources 双实证）：

```java
// AgentScope Java 2.0.3 —— 容错两件套（模型统一显式构建形态，与全教程一致）
OpenAIChatModel chatModel = OpenAIChatModel.builder()
        .baseUrl("https://api.deepseek.com/v1")     // 主模型：deepseek-chat
        .apiKey(System.getenv("MODEL_API_KEY"))
        .modelName("deepseek-chat")
        .stream(true)
        .build();
OpenAIChatModel backupModel = OpenAIChatModel.builder()
        .baseUrl("https://api.deepseek.com/v1")     // 备用模型：同端点换推理档
        .apiKey(System.getenv("MODEL_API_KEY"))
        .modelName("deepseek-reasoner")
        .stream(true)
        .build();
ReActAgent.builder()
        .model(chatModel)
        .maxRetries(3)                              // 失败自动重试（总次数语义：1 次首发 + 2 次重试，sources 实证 Retry.backoff(maxAttempts-1)）
        .fallbackModel(backupModel)                 // 主模型连败 → 切备用（fallbackModel(Model) 重载）
        .build();
// 切换现场只有框架内部的一条 WARN 日志（2.0.3 sources 实证，switchOnFirst 分支）：
//   Primary model deepseek-chat failed, switching to fallback deepseek-chat
// 2.0.3 没有 failoverListener 之类的进程内回调——观察切换就抓这条日志行（§8 场景六有实跑现场）。
```

> **💡 提示**：主模型的错误**不会**到达事件流或中间件——2.0.3 的切换现场**没有进程内回调钩子**（初版文档曾写的 `failoverListener` 在 2.0.3 jar 中不存在，已按铁律 0 修正），框架在切换那一刻只打一条内部 WARN 日志（sources 实证 `switchOnFirst` 分支）。观察切换 = 抓这条日志行；要按切换次数做指标，在备用模型外侧自己包一层装饰器 `Model`（同接口包装、委托时计数）即可。类比：备用轮胎换上的那一刻，仪表盘只响一声提示音（日志行），不会把换胎过程全程直播（事件流）。

**与 Spring AI 对照**：Spring AI 2.0 的动态凭证/换 key 走官方钩子（`BearerTokenCredential.create(Supplier)`）；AgentScope 把"换模型"升级为"降级到另一个 ChatModel 实例"——粒度从凭证到整个供应商。两条思路可以互相借鉴。

## 7. 自定义模型提供商：最小三步

接一家文档没有的私有模型，最小路径三步（全部 core 抽象，javap 实证接口存在）：

```java
// ① 凭证：继承 CredentialBase，指明对应 ChatModel 类
public class MyProvCredential extends CredentialBase {
    private final String apiKey;
    public MyProvCredential(String apiKey) {
        super("myprov:" + apiKey.substring(0, 4));
        this.apiKey = apiKey;
    }
    @Override
    public Class<? extends ChatModelBase> getChatModelClass() { return MyProvChatModel.class; }
}

// ② 模型：继承 ChatModelBase，实现 doStream —— 产 ChatResponse 流
public class MyProvChatModel extends ChatModelBase {
    @Override
    protected Flux<ChatResponse> doStream(List<Msg> messages,
                                          List<ToolSchema> tools,
                                          GenerateOptions options) {
        // 调你的 HTTP API，把响应翻译成 ChatResponse（内容块 + usage）
        return httpStream(messages, tools, options);
    }
}

// ③ 注册工厂：之后 model("myprov:xxx") 即可解析
ModelRegistry.registerFactory("myprov:.*",
        id -> new MyProvChatModel(new MyProvCredential(System.getenv("MYPROV_KEY")),
                                  id.substring("myprov:".length())));
```

扩展点设计哲学（S28 三问）：为什么是 `doStream` 而不是 `doCall`？——AgentScope 全链路以流为一等形态（事件流、增量块、工具参数增量都建立在流上），同步调用只是"消费完整个流"的特例；统一成流让容错重试、进度观测、子 Agent 转发共用一条管道。

❓ 一问自查：接入私有模型的三步里，哪一步是"让 `model("myprov:xxx")` 字符串能解析"的关键？（答案：第三步 `registerFactory`——前两步造好了类，没有这一步注册，ModelRegistry 不认识 `myprov:` 前缀。）

## 8. 企业级应用场景

> **本节做什么**：正文回答了"循环怎么转、模型怎么接、输出怎么保证结构、故障怎么自愈"；本节回答"真实企业里谁在为这件事买单、卡在哪、靠本篇哪个技术点接住"。每个重点场景配一个自包含基础 demo（确定性场景全部在本机实跑取证），读完你应该能对任何一个模型接入现场脱口说出"它该走三级解析的哪一级、结构化输出走哪条路、主模型挂了谁接住"。

> **demo 前置与两档口径**：本夹 demo 是**纯 Java main 形态**（不起 Boot、不开端口，每个场景一个 main 类，跑法见 §8.2），场景一~四为**确定性场景**——模型元数据读取或**桩模型**（stub：自己写的假模型类，回复写死、不联网，专门用来把框架行为跑给你看），零 LLM 调用、零网络，预期输出 = 本机实跑取证的逐字原文；场景五~六会**真实调用 DeepSeek API**（运行前 `export MODEL_API_KEY=你的Key`），预期输出只给结构形态、以实际返回为准。前置：JDK 17+（本体系用 21）、Maven 3.9+，agentscope 依赖可从中央仓库拉取。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 智能客服·工单自动流转 | 客服对话抽字段（订单号/状态/金额）回填工单系统 | 自由文本没法入库，字段解析失败就脏库 | §5 结构化输出 record + `getStructuredData`；本节场景五 |
| 智能客服·对外产品多模型线路 | 客服产品对外服务，单一供应商限流/宕机就全站瘫痪 | 无备用链路，切模型要改代码发版 | §6 `maxRetries` + `fallbackModel`；本节场景六 |
| 智能客服·私有化交付 | 银行/政务客户要求接内网网关上的自家模型 | 框架没有这家的现成实现 | §7 自定义提供商三步 + §4 `registerFactory`；本节场景三 |
| 金融风控·信贷材料字段抽取 | 报表字段严格 JSON 入数据库 | 模型偶发非法 JSON，重试代码各处散落 | §5 native 失败自动降级 + 至多重试 3 次（框架内聚） |
| 金融风控·反洗钱问答机器人 | 问答机器人反复调一个一直失败的工具烧钱 | 没有"必须停"的闸门 | §1.2 `maxIters` + `MAX_ITERATIONS` 总结出口；本节场景四 |
| 金融集团·多子公司账号隔离 | 集团统一平台，子公司模型 Key 各自隔离 | 串号 = 账单事故 | §4 带 context 解析**默认不缓存**（防 A 租户 Key 复用到 B 租户） |
| 电商零售·大促客服高峰 | 高峰期主模型超时率飙升，临时换端点来不及 | 备用线路要提前装配好 | §3 主备双实例显式构建（换端点只改一处 `baseUrl`） |
| 电商零售·商品文案批量生成 | 文案按字段（标题/卖点/SEO 词）落内容系统 | 字段结构不稳，下游解析天天炸 | §5 record 双路径，调用方代码两路完全相同 |
| 电商零售·多店铺分档配模型 | 高端店用好模型，长尾店用便宜模型 | 每店铺一套装配代码 | §4 字符串 id 三级解析收敛装配 |
| 企业 IT·研发助手接公司网关 | 内部助手统一走公司 LLM 网关计费审计 | 直连供应商绕过审计 | §3 `baseUrl` 指网关 + Key 走环境变量 |
| 企业 IT·审批流机器人 | 危险操作（退款/改配置）必须等人工确认 | 自动执行 = 事故，人工介入 = 断流 | §1.2 `PERMISSION_ASKING` 挂起路径（权限系统 06 篇展开） |
| 企业 IT·运维告警长任务 | 长任务跑一半要停机维护 | 硬中断留下"有调用没结果"的半截状态 | §1.2 停止事件 vs 硬中断（`INTERRUPTED` 写恢复消息） |
| 制造运维·厂区维修问答 | 设备维修知识问答，内网 vLLM 部署开源模型 | 数据不出厂区，公有 API 不可用 | §3 `baseUrl` 指 vLLM 的 OpenAI 兼容端点 |
| 制造运维·工单结构化进 MES | 工单字段（设备号/故障码/部位）进制造执行系统 | MES 只吃结构化 JSON | §5 结构化输出（同本节场景五形态） |

> **共同判据一眼看穿**：上表全部落点收敛到本篇的四个"生产开关"加一条扩展缝——**故障发生时谁接住**（§6 容错 / §1.2 刹车）、**输出交给谁消费**（§5 结构化）、**模型从哪来**（§2-§3 装配 / §4 解析）、**厂商不支持怎么办**（§7 自定义提供商）。先问故障与出口，再问结构与消费方，最后才轮到模型来源。

### 8.2 demo 工程：一个工程、六个 main

六个场景共用一个工程：包根 `test.test69`，每个场景一个 main 类，互不依赖、可单独跑。跑法统一为：

```bash
mvn compile exec:java -Dexec.mainClass=test.test69.Scene01ModelAssembly   # 换成对应场景类名即可
```

工程目录树（每个文件下文给出全文，照抄即可运行）：

```text
test69/
├── pom.xml                                             # 依赖与 exec 插件（下文全文）
└── src/main/java/test/test69/
    ├── Scene01ModelAssembly.java                       # 场景一：模型能力元数据对账（确定性）
    ├── Scene02RegistryResolve.java                     # 场景二：ModelRegistry 三级解析（确定性）
    ├── Scene03StubProviderLoop.java                    # 场景三：私有模型接入三步 + 桩模型跑循环（确定性）
    ├── Scene04MaxItersBrake.java                       # 场景四：maxIters 刹车现场（确定性）
    ├── Scene05StructuredOutput.java                    # 场景五：结构化输出双路径（LLM）
    └── Scene06Failover.java                            # 场景六：主备切换容错（LLM）
```

pom.xml 全文（依赖坐标即 01 篇 §2 的两件：harness 传递引入 core，模型扩展单列——core 里没有模型实现）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test69</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标：Java 21 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencies>
        <!-- AgentScope Java 2.0.3：声明 harness，core 传递引入（本篇 demo 全部用 core 层 API） -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-harness</artifactId>
            <version>2.0.3</version>
        </dependency>
        <!-- 模型扩展模块：必选——OpenAIChatModel 在这里，core 里没有模型实现 -->
        <dependency>
            <groupId>io.agentscope</groupId>
            <artifactId>agentscope-extensions-model-openai</artifactId>
            <version>2.0.3</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 插件：mvn compile exec:java -Dexec.mainClass=test.test69.SceneNNXxx 直跑 main -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.1.0</version>
            </plugin>
        </plugins>
    </build>
</project>
```

### 8.3 场景一（确定性）：模型能力元数据对账

- **业务现场**：公司要同时接 DeepSeek 主力档与备用推理档。上线前平台组要给每家模型对一遍账——支不支持原生结构化输出、上下文窗口多大——这些**元数据**（描述模型能力的数据）直接决定框架运行时走哪条路。
- **痛点**：这些信息散在各家官网文档里，版本一更新就过期；照着过期文档配，运行时行为和预期对不上。
- **落点**：§2.1 `Model` 五方法里三个能力声明方法 + §3 显式 builder 装配。
- **设计要点**：模型对象构造**零网络请求**（HTTP 发生在 `stream()` 被订阅时）——所以"对账"可以放进启动期体检，不花一个 token；用 `Model` 接口类型接住实现，业务代码不感知具体类。

```java
// src/main/java/test/test69/Scene01ModelAssembly.java
package test.test69;

// AgentScope Java 2.0.3 —— 场景一（确定性，零 LLM 调用）：模型层装配与"元数据出口"
// 教学锚点：03 篇 §2.1（Model 五方法规格）+ §3（显式 builder 三要素）
// 结论先看：同一套 builder，三处元数据各管一摊——getModelName 进日志归因、
// supportsNativeStructuredOutput 决定结构化输出走哪条路、getContextWindowSize 喂给压缩阈值。
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

public class Scene01ModelAssembly {

    public static void main(String[] args) {
        // 主模型：DeepSeek 官方 OpenAI 兼容端点，三要素 baseUrl/apiKey/modelName 全在代码里
        OpenAIChatModel mainModel = OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")          // 端点自带 /v1（换 Kimi/vLLM 反代只改这里）
                .apiKey(System.getenv("MODEL_API_KEY"))          // Key 从环境变量读（本场景不发起调用，不要求真的 export）
                .modelName("deepseek-chat")                      // 模型标识：进日志/追踪的归因锚点
                .stream(true)
                .build();

        // 备用模型：同端点换推理档，并显式声明两处"能力元数据"看框架怎么消费
        OpenAIChatModel backupModel = OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-reasoner")
                .stream(true)
                .contextWindowSize(131_072)                      // 显式声明上下文窗口：不声明时按模型名查内置表，查不到 = 0（未知）
                .nativeStructuredOutputWithTools(false)          // 声明"带工具时不能用原生结构化"（03 篇 §5 的 DeepSeek 矩阵行为）
                .build();

        // 用 Model 接口类型接住：业务代码只认抽象，不感知具体实现类
        for (Model model : new Model[] {mainModel, backupModel}) {
            System.out.println("模型 = " + model.getModelName());
            // 结构化输出能力声明：OpenAI 系默认开原生路径（builder 未显式给值时框架置 true）
            System.out.println("  支持原生结构化输出 = " + model.supportsNativeStructuredOutput());
            System.out.println("  带工具仍支持原生结构化 = " + model.supportsNativeStructuredOutputWithTools());
            // 上下文窗口：deepseek-chat 不在内置表 → 0 表示"别依赖自动压缩阈值"
            System.out.println("  上下文窗口 = " + model.getContextWindowSize());
        }
        // 构造阶段零网络请求：模型对象只是"配置好的调用器"，HTTP 发生在 stream() 被订阅时
        System.out.println("两个模型对象构造完成，未发起任何网络请求");
    }
}
```

**✅ 预期输出**（本机实跑原文；前面若出现三行 `SLF4J(W)` 警告是 classpath 无日志绑定的正常提示，不影响运行）：

```text
模型 = deepseek-chat
  支持原生结构化输出 = true
  带工具仍支持原生结构化 = true
  上下文窗口 = 0
模型 = deepseek-reasoner
  支持原生结构化输出 = true
  带工具仍支持原生结构化 = false
  上下文窗口 = 131072
两个模型对象构造完成，未发起任何网络请求
```

两个值得停一秒的读数：**`上下文窗口 = 0`** 印证 §2.1 的"default 0（未知）"——`deepseek-chat` 不在框架内置的窗口表里，框架在提醒"别依赖自动压缩阈值"；**`带工具仍支持原生结构化 = false`** 是显式 `nativeStructuredOutputWithTools(false)` 生效——这正是 §5 说的"某些厂商会为了 response_format 放弃工具调用"的声明式对策。

### 8.4 场景二（确定性）：集团模型注册表——字符串收敛装配

- **业务现场**：集团平台组把"哪个业务线用哪个模型"收敛成一张字符串注册表：`acme:primary` 是共享主力，`acme:dept-财务线` 这类 id 按规则即时装配。业务工程里只写 id，不写端点和 Key。
- **痛点**：端点和 Key 散落各工程，换一次供应商要全集团改代码。
- **落点**：§4 三级解析（命名实例 → 自定义工厂 → SPI）与"简单解析按 id 缓存复用"。
- **设计要点**：命名实例直接复用**同一个对象**；工厂按正则规则造、简单解析同样进缓存；第三级 SPI 用 `canResolve` 做体检——它**只查"能不能解析"、不造实例、不读环境变量**，最适合放进启动期配置检查。

```java
// src/main/java/test/test69/Scene02RegistryResolve.java
package test.test69;

// AgentScope Java 2.0.3 —— 场景二（确定性，零 LLM 调用）：ModelRegistry 三级解析
// 教学锚点：03 篇 §4（命名实例 → 自定义工厂 → SPI；简单解析按 id 缓存复用）
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

public class Scene02RegistryResolve {

    public static void main(String[] args) {
        // ── 第一级：手工注册命名实例（"你自己的通讯录"）──
        Model named = OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .stream(true)
                .build();
        ModelRegistry.register("acme:primary", named);

        // 命名实例两次 resolve 返回同一个对象（不做任何构造，直接命中注册表）
        Model hit1 = ModelRegistry.resolve("acme:primary");
        Model hit2 = ModelRegistry.resolve("acme:primary");
        System.out.println("命名实例两次 resolve 是同一对象 = " + (hit1 == hit2));

        // ── 第二级：自定义工厂（"公司内线规则"）——按 id 规则造实例 ──
        ModelRegistry.registerFactory(
                "acme:dept-.*",                                  // 正则：命中哪些 id 走这个工厂
                id -> OpenAIChatModel.builder()                  // id 整串进工厂，后缀自己截
                        .baseUrl("https://api.deepseek.com/v1")
                        .apiKey(System.getenv("MODEL_API_KEY"))
                        .modelName("deepseek-chat")
                        .stream(true)
                        .build());

        Model dept1 = ModelRegistry.resolve("acme:dept-finance"); // 工厂按规则造出来（简单解析进缓存）
        Model dept2 = ModelRegistry.resolve("acme:dept-finance"); // 第二次命中缓存，同一对象
        System.out.println("工厂产物两次 resolve 是同一对象 = " + (dept1 == dept2) + "（简单解析按 id 缓存复用）");

        // ── 第三级：SPI 扫描扩展模块（"问总台"）——只问"能不能解析"，不造实例、不读环境变量 ──
        System.out.println("canResolve(openai:gpt-4.1) = " + ModelRegistry.canResolve("openai:gpt-4.1"));
        System.out.println("canResolve(deepseek:deepseek-chat) = " + ModelRegistry.canResolve("deepseek:deepseek-chat"));
        System.out.println("canResolve(nosuch:x) = " + ModelRegistry.canResolve("nosuch:x"));
    }
}
```

**✅ 预期输出**（本机实跑原文）：

```text
命名实例两次 resolve 是同一对象 = true
工厂产物两次 resolve 是同一对象 = true（简单解析按 id 缓存复用）
canResolve(openai:gpt-4.1) = true
canResolve(deepseek:deepseek-chat) = true
canResolve(nosuch:x) = false
```

留意第三级的三行：`canResolve` 全程没碰网络也没读 Key——它验证的是"这串 id 落在三级解析的哪一级"。`nosuch:x` 返回 false 意味着运行期 `resolve` 会抛 `IllegalArgumentException`，这正是启动期体检该拦下的配置错误。

### 8.5 场景三（确定性）：私有模型网关接入三步——先用桩模型把循环跑通

- **业务现场**：银行要接内网自研模型网关（自家 RPC 协议）。按 §7 三步接入之前，先造一个**桩模型**（回复写死的假模型）把循环骨架本地跑通——确认消息进得去、回复出得来、token 账记得上，再把 `doStream` 里的桩实现换成真 HTTP 调用。
- **痛点**：私有模型接进来才发现循环不通，来回联调烧时间；直接连真模型联调又烧 token。
- **落点**：§7 最小三步（凭证 → 模型 → 注册工厂）+ §1 循环自然结束出口 `MODEL_STOP`。
- **设计要点**：`getModelName()` 基类不代实现，**必须自己覆写**；`doStream` 返回"一个响应含全部内容"的流是合法形态（§2.1 流式语义）；桩模型给的 `ChatUsage` 会流进最终 `Msg` 的 token 账——成本核算链路一并验证了。

```java
// src/main/java/test/test69/Scene03StubProviderLoop.java
package test.test69;

// AgentScope Java 2.0.3 —— 场景三（确定性，零 LLM 调用）：自定义模型提供商最小三步 + 桩模型跑通 ReAct 循环
// 教学锚点：03 篇 §7（凭证 → 模型 → 注册工厂）+ §1（循环自然结束出口 MODEL_STOP）
// 桩模型（stub）= 自己写的假模型：不联网、回复写死，用来把"循环骨架"跑给你看。
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.credential.CredentialBase;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import java.util.List;

public class Scene03StubProviderLoop {

    // ── 第 ① 步：凭证——继承 CredentialBase，指明这对凭证对应哪个 ChatModel 类 ──
    static final class MyStubCredential extends CredentialBase {
        MyStubCredential(String key) {
            super("mystub:" + key);          // 父类构造收一个凭证 id 字符串（javap 实证：protected CredentialBase(String)）
        }
        @Override
        public Class<? extends ChatModelBase> getChatModelClass() {
            return MyStubChatModel.class;    // 注册表凭它把"凭证 → 模型类"连起来
        }
    }

    // ── 第 ② 步：模型——继承 ChatModelBase，只实现 doStream（基类兜住追踪与流式包装）──
    static final class MyStubChatModel extends ChatModelBase {
        private final String name;
        private int calls = 0;               // 数自己被调了几次，把循环轮次打给你看

        MyStubChatModel(String name) {
            this.name = name;
        }

        @Override
        public String getModelName() {       // Model 接口的抽象方法，基类不代实现——必须自己给
            return name;
        }

        @Override
        protected Flux<ChatResponse> doStream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            calls++;
            // 打印这轮推理读到的上下文条数：循环每多转一轮消息就只增不减（"观察"=写回上下文，§1.1；多轮现场见场景四）
            System.out.println("[桩模型] 第 " + calls + " 次被调用，本次读到 " + messages.size() + " 条上下文消息");
            ChatResponse resp = ChatResponse.builder()
                    .id("stub-" + calls)
                    .content(List.of(TextBlock.builder().text("这是桩模型的固定回复。").build()))
                    .usage(new ChatUsage(12, 8, 0.01))   // 假 token 账：输入 12 / 输出 8 / 耗时 0.01s
                    .finishReason("stop")                 // 厂商原文停止原因，与循环层 GenerateReason 是两回事（§2.1）
                    .build();
            return Flux.just(resp);                       // "一个响应含全部内容"的合法流形态
        }
    }

    public static void main(String[] args) {
        // ── 第 ③ 步：注册工厂——此后 model("mystub:xxx") 字符串即可解析 ──
        ModelRegistry.registerFactory(
                "mystub:.*",
                id -> new MyStubChatModel(new MyStubCredential("demo").getId() + ":" + id.substring("mystub:".length())));

        // builder 的 model(String) 走三级解析命中我们的工厂
        ReActAgent agent = ReActAgent.builder()
                .name("stub-agent")
                .model("mystub:demo-1")
                .maxIters(10)                     // 循环刹车默认就是 10，这里写出来只为提示它的存在
                .build();
        try (agent) {                             // ReActAgent 实现 AutoCloseable（javap 实证）
            RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();
            Msg reply = agent.call(List.of(new UserMessage("随便说点什么")), ctx).block();
            System.out.println("回复文本 = " + reply.getTextContent());
            System.out.println("结束原因 GenerateReason = " + reply.getGenerateReason());
            System.out.println("token 账 input/output = " + reply.getChatUsage().getInputTokens()
                    + "/" + reply.getChatUsage().getOutputTokens());
        }
    }
}
```

**✅ 预期输出**（本机实跑原文）：

```text
[桩模型] 第 1 次被调用，本次读到 1 条上下文消息
回复文本 = 这是桩模型的固定回复。
结束原因 GenerateReason = MODEL_STOP
token 账 input/output = 12/8
```

一次调用、一轮推理、无工具调用即结束——这就是 §1 说的"退化形态"：循环成本为零，`MODEL_STOP` 收尾。接真模型时只改 `MyStubChatModel.doStream` 的方法体（换 HTTP 调用），其余三步结构原样保留。

### 8.6 场景四（确定性）：循环刹车防线——把"死循环"现场复现出来

- **业务现场**：客服机器人的查单工具挂了，模型不肯罢休、反复重试，账单翻倍才被发现。运维要求：**任何循环必须有硬上限**，且触发上限后的行为要可预期。
- **痛点**：这类事故在真模型上复现成本高、行为不可控；评审时说不清"触发上限后到底发生什么"。
- **落点**：§1.2 迭代上限路径——补错误结果 → `ExceedMaxItersEvent` → 额外一次总结调用 → `MAX_ITERATIONS` 收尾。
- **设计要点**：桩模型按**剧本**回话（前 2 次回工具调用模拟"不肯停"，第 3 次回纯文本接住总结调用）；上下文条数逐轮增长（1 → 3 → 6）就是 §1.1"观察 = 写回上下文"的实证。

```java
// src/main/java/test/test69/Scene04MaxItersBrake.java
package test.test69;

// AgentScope Java 2.0.3 —— 场景四（确定性，零 LLM 调用）：用桩模型把 maxIters 刹车踩出来
// 教学锚点：03 篇 §1.2（迭代上限路径：补错误结果 → ExceedMaxItersEvent → 额外一次总结调用 → MAX_ITERATIONS）
// 脚本设计：前 2 次推理都回"工具调用"（模拟模型反复调工具不肯停），第 3 次回纯文本（接总结调用）。
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

public class Scene04MaxItersBrake {

    // 按剧本回话的桩模型：script 逐次弹出，用完后重复最后一幕
    static final class ScriptedChatModel extends ChatModelBase {
        private final String name;
        private final List<ChatResponse> script;   // 剧本：第 N 次调用回第 N 幕
        private int cursor = 0;

        ScriptedChatModel(String name, List<ChatResponse> script) {
            this.name = name;
            this.script = script;
        }

        @Override
        public String getModelName() {
            return name;
        }

        @Override
        protected Flux<ChatResponse> doStream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int act = Math.min(cursor, script.size() - 1);
            cursor++;
            System.out.println("[桩模型] 推理第 " + cursor + " 轮，读到 " + messages.size() + " 条上下文");
            return Flux.just(script.get(act));
        }
    }

    public static void main(String[] args) {
        // 剧本第 1、2 幕：要调工具（id/name/input 三参构造，javap 实证）
        ChatResponse toolCall1 = ChatResponse.builder()
                .id("stub-1")
                .content(List.of(new ToolUseBlock("call-1", "query_order", Map.of("orderId", "A001"))))
                .usage(new ChatUsage(10, 6, 0.01))
                .finishReason("tool_calls")
                .build();
        ChatResponse toolCall2 = ChatResponse.builder()
                .id("stub-2")
                .content(List.of(new ToolUseBlock("call-2", "query_order", Map.of("orderId", "A002"))))
                .usage(new ChatUsage(14, 6, 0.01))
                .finishReason("tool_calls")
                .build();
        // 剧本第 3 幕：纯文本——专供达到上限后的"总结调用"消费
        ChatResponse summary = ChatResponse.builder()
                .id("stub-3")
                .content(List.of(TextBlock.builder()
                        .text("已达轮数上限的总结：两次查单工具调用都未完成，请检查工具是否注册。").build()))
                .usage(new ChatUsage(20, 12, 0.01))
                .finishReason("stop")
                .build();

        // 本工程没注册任何工具——模型的工具调用注定执行不了，正好复现"死循环"现场
        ReActAgent agent = ReActAgent.builder()
                .name("brake-agent")
                .model(new ScriptedChatModel("scripted-stub", List.of(toolCall1, toolCall2, summary)))
                .maxIters(2)                       // 把刹车调到 2，少跑几轮看得更清楚
                .build();
        try (agent) {
            RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();
            Msg reply = agent.call(List.of(new UserMessage("帮我查两个订单")), ctx).block();
            System.out.println("最终回复 = " + reply.getTextContent());
            System.out.println("结束原因 GenerateReason = " + reply.getGenerateReason());
        }
    }
}
```

**✅ 预期输出**（本机实跑原文）：

```text
[桩模型] 推理第 1 轮，读到 1 条上下文
[桩模型] 推理第 2 轮，读到 3 条上下文
[桩模型] 推理第 3 轮，读到 6 条上下文
最终回复 = 已达轮数上限的总结：两次查单工具调用都未完成，请检查工具是否注册。
结束原因 GenerateReason = MAX_ITERATIONS
```

三个读数对应 §1.2 的逐条机制：**1 → 3 → 6** 每轮 +2（助手的工具调用消息 + 工具执行结果消息，"观察"= 写回上下文）；**第 3 轮**是达到 `maxIters=2` 后的**额外总结调用**（剧本第 3 幕接住它）；**`MAX_ITERATIONS`** 是循环层归一化的结束原因——与 `finishReason("stop")` 的厂商原文是两回事（§2.1）。生产配方的取值思路：默认 10 覆盖绝大多数任务，宁可调小提前总结，不要调大放任烧钱。

### 8.7 场景五（LLM）：客服工单字段结构化抽取

- **业务现场**：客服对话结束后，把"订单号、状态、金额"抽成字段回填工单系统——下游只吃结构化数据。
- **痛点**：自由文本没法入库；自己写"解析失败就重试"的逻辑各处散落、口径不一。
- **落点**：§5 结构化输出——record 即契约，`call` 的 Class 重载一条龙；DeepSeek 默认走 fallback 合成工具路径，native 失败自动降级，重试内聚在框架里。
- **设计要点**：目标类型用普通 record，字段名即 JSON Schema 字段名；取结果用 `getStructuredData(目标类型.class)`。本场景运行前先 `export MODEL_API_KEY=你的Key`。

```java
// src/main/java/test/test69/Scene05StructuredOutput.java
package test.test69;

// AgentScope Java 2.0.3 —— 场景五（LLM 调用场景，会真实消耗 token）：结构化输出双路径
// 教学锚点：03 篇 §5（DeepSeek 默认走 fallback 合成工具路径；native 失败自动降级重试最多 3 次）
// 注意：本类运行会真实调用 DeepSeek API；预期输出以实际返回为准（03 篇场景节两档口径）。
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

import java.util.List;

public class Scene05StructuredOutput {

    // 目标类型：一个普通 record 就是结构契约，框架按它生成 JSON Schema
    record ExtractedOrder(String orderId, String status, String amount) {}

    public static void main(String[] args) {
        OpenAIChatModel model = OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))   // 运行前先 export，本场景真的会调模型
                .modelName("deepseek-chat")
                .stream(true)
                .build();

        ReActAgent agent = ReActAgent.builder()
                .name("extractor")
                .model(model)
                .build();
        try (agent) {
            RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();
            // call 的 Class 重载：传目标类型，返回的 Msg 里带结构化数据（两条路径调用方代码完全相同）
            Msg reply = agent.call(
                    List.of(new UserMessage("订单 A2024 已发货，实付 129.50 元，把订单号、状态、金额提取成字段。")),
                    ExtractedOrder.class,
                    ctx).block();

            ExtractedOrder order = reply.getStructuredData(ExtractedOrder.class);
            System.out.println("orderId = " + order.orderId());
            System.out.println("status  = " + order.status());
            System.out.println("amount  = " + order.amount());
            // 结构化结束的归因：DeepSeek 走 fallback 合成工具路径时同样落在这个原因上
            System.out.println("结束原因 GenerateReason = " + reply.getGenerateReason());
        }
    }
}
```

**✅ 预期输出**（形态档——字段值以实际返回为准；判断标准 = 三个字段齐全、类型正确、无异常栈）：

```text
orderId = （形如 A2024 的订单号）
status  = （形如 已发货 的状态值）
amount  = （形如 129.50 的金额值）
结束原因 GenerateReason = （以实际返回为准）
```

### 8.8 场景六（LLM）：主模型故障秒切备用

- **业务现场**：大促当晚主模型供应商故障。平台要求：重试预算内的失败自动切换到备用模型，用户无感，运维事后能查到"切过"。
- **痛点**：切换如果依赖人工改配置，恢复时长以小时计；如果异常埋在事件流里找不到，事后追责无凭据。
- **落点**：§6 容错两件套——`maxRetries` + `fallbackModel`；观察出口 = 切换现场的框架 WARN 日志行（2.0.3 无进程内回调）。
- **设计要点**：主模型故意指向保留端口 9（本机必有服务监听的概率为零，连接立刻被拒），**稳定复现故障**；`maxRetries(1)` 表示总共只试一次、不重试直接切（总次数语义）；备用模型是真实 DeepSeek 调用。本场景运行前先 `export MODEL_API_KEY=你的Key`。

```java
// src/main/java/test/test69/Scene06Failover.java
package test.test69;

// AgentScope Java 2.0.3 —— 场景六（LLM 调用场景，会真实消耗 token）：模型容错两件套
// 教学锚点：03 篇 §6（maxRetries 重试 + fallbackModel 主备切换）
// 演示设计：主模型故意指向一个不存在的端口（连接必失败）→ 触发自动切换到真备用模型。
// 备用模型是真实 DeepSeek 调用；运行会消耗少量 token，预期输出以实际返回为准。
// 切换现场只有框架内部的一条 WARN 日志（"Primary model ... failed, switching to fallback ..."）——
// 主模型的错误不进事件流、不进中间件，抓这条日志就是观察切换的出口。
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

import java.util.List;

public class Scene06Failover {

    public static void main(String[] args) {
        // 主模型：端口 9 是保留端口（本机不会有服务监听），连接立刻被拒——稳定复现"主模型故障"
        OpenAIChatModel deadPrimary = OpenAIChatModel.builder()
                .baseUrl("http://127.0.0.1:9/v1")
                .apiKey("unused")                          // 反正连不上，Key 随便给个占位
                .modelName("deepseek-chat")
                .stream(true)
                .build();

        // 备用模型：真实 DeepSeek 端点——切换后的第一句话由它回答
        OpenAIChatModel backup = OpenAIChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .stream(true)
                .build();

        ReActAgent agent = ReActAgent.builder()
                .name("failover-agent")
                .model(deadPrimary)
                .maxRetries(1)                             // 总次数语义：只试 1 次、不重试，失败立刻切备用
                .fallbackModel(backup)                     // 主模型连败 → 切备用
                .build();
        try (agent) {
            RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();
            Msg reply = agent.call(List.of(new UserMessage("用一句话说明什么是主备切换。")), ctx).block();
            // 这行能打出来 = 切换已经发生过：回答由备用模型给出（主模型连不上网）
            System.out.println("回复 = " + reply.getTextContent());
            System.out.println("结束原因 GenerateReason = " + reply.getGenerateReason());
        }
        // 控制台同时会出现框架的 WARN 日志行：
        // "Primary model deepseek-chat failed, switching to fallback deepseek-chat"
    }
}
```

**✅ 预期输出**（形态档——回复文本以实际返回为准）：

```text
（WARN 日志行）Primary model deepseek-chat failed, switching to fallback deepseek-chat   ← 结构确定：切换已发生；日志随带的异常栈以实际为准
回复 = （备用模型的一句话回答，以实际返回为准）
结束原因 GenerateReason = MODEL_STOP                                                      ← 结构确定：纯文本回复自然结束
```

**读数要领**：回复能打出来本身就证明切换发生过（主模型物理上连不上网）；WARN 行就是 §6 提示说的"唯一切换现场信号"——生产上把它接进日志告警（按行匹配 `switching to fallback`），就是切换次数指标的最低成本实现。

❓ **一问自查**：① 场景四里上下文条数为什么从 1 涨到 3 再涨到 6？每轮 +2 各是什么？（助手的工具调用消息 + 工具执行结果消息——"观察"不是一个方法，是结果写回上下文这个动作；达到上限时框架还给未完成的调用补了错误结果。）② 场景二里同一个 id 第二次 resolve 为什么拿到同一个对象？什么情况下会**不**缓存？（简单解析按 id 缓存复用；带 `ModelCreationContext` 的解析默认不缓存——防 A 租户 Key 复用到 B 租户，显式要缓存给 `CachePolicy.ENABLED` + `cacheId`。）③ 场景六里主模型挂了，为什么事件流里看不到主模型的错误？想统计切换次数怎么做？（2.0.3 切换现场只有框架内部一条 WARN 日志、无进程内回调；统计 = 抓日志行，或在备用模型外侧包一层装饰器 `Model` 委托时计数。）

## 9. 适用与不适用

**适用**：需要模型级容错与降级的任何生产部署；需要把输出交给下游程序消费（结构化输出）；私有/网关模型接入（SPI + 自定义提供商）。

**不适用**：`maxIters` 别调太大防失控成本（默认 10 已覆盖绝大多数任务）；不要在 fallback 链上挂超过一层（级联切换的等待时间会指数恶化体验）；thinking 模式与结构化输出在部分供应商互斥（DashScope 思考模式强制 fallback 路径），混用前先看 §5 矩阵。

## 10. 小结

金句：**循环是内核的心跳，`maxIters` 是刹车，双路径结构化输出是自动挡，failover 是备胎——四个机制各管一种"翻车"，架构师的工作是提前想清楚哪种翻车不能发生。**

合上书自测：

1. 一次 `call` 里模型最多被调几次？由什么控制？
2. `resolve("openai:gpt-4.1")` 的三级解析顺序是什么？带 context 的解析为什么不缓存？
3. 结构化输出两条路径各自的机制？DeepSeek 默认走哪条？
4. 主模型的异常会出现在事件流里吗？观察模型切换应该抓什么？

下一钩子：循环里"行动"阶段的执行者是谁——`@Tool` 注解怎么变成 JSON Schema、参数怎么自动注入 `RuntimeContext`、长任务怎么用 `ToolEmitter` 播进度、MCP 服务器怎么三行接入？下一篇工具系统全解。

**本篇之后的路**：04 篇接着讲"行动"阶段的执行者（工具系统）；05 篇讲怎么在循环的五个关节上做拦截与改写。若你只想先让 Agent 跑起来，03 篇的 §3-§4（三种接模型方式 + ModelRegistry）就够；§1.2 的终止路径建议在做生产部署前回读一遍。

---

**变更史**：2026-10-14 初版（ReActAgent.builder 全方法/CallableAgent/ModelRegistry 容错三件套 javap 实证；结构化输出供应商矩阵与降级语义来自官方文档 2026-10 快照）。2026-10-15 初学者适配（定位降门槛 + 做汤/找人/备胎类比 + ChatUsage/JSON Schema/SPI 白话 + 四处一问自查；技术层零回退）。2026-10-18 锚点补强（§1 末补 00 篇 §4.2"黑盒对白盒"六维对比的回指 + 修复一问自查缺右括号笔误；技术层零回退）。2026-10-24 知识深化（新增 §1.1 四阶段源码落点表——观察阶段无独立方法是本节关键实证；§1.2 七条终止路径 + 三处默认值纠偏（builder 10 / ReactConfig 20 两值辨析、maxIters 会额外做总结调用、stopOnReject 在 2.0.3 主循环无消费点）；§2.1 `Model` 五方法规格与流式语义；§2.2 `Formatter` 五方法规格；全部来自 2.0.3 sources jar 逐行核对，零既有技术层改动）。 2026-10-28 模型配置统一显式形态（方式一/二注释口径更新——显式为全教程统一形态；容错三件套改主备双实例显式构建，`fallbackModel(Model)` 重载 javap 实证）。2026-11-13 企业级应用场景批次（详见下方 ★ 修正记录）。

**★ 一致性修正记录（2026-11-13：企业级应用场景批次；确定性场景 demo 全部 /tmp 实跑取证，LLM 场景 /tmp 编译验证 + 形态档口径）**

1. 新增 §8「企业级应用场景」（速查总表 14 行业 + 6 个重点场景 × 自包含纯 Java main demo，工程号 test69；场景一~四确定性实跑取证、场景五~六 LLM 形态档），原 §8-9 顺移为 §9-10；全库对本篇的 § 引用面核查 = 外部全部指向 §1/§5/§6（零受累）、篇内引用全在 §1-§7 区（零受累），本节无新增 mermaid（速查表与场景结构均以表格/列表承载）。
2. **实证修正 §6 既有缺陷**：`failoverListener(...)` 在 agentscope-core 2.0.3 jar 中不存在（全 jar 类名与 sources 全文检索零命中）——§6 代码块删除该调用链，改为按 sources 实证写出真实观察出口：切换现场只有框架内部一条 WARN 日志（`switchOnFirst` 分支，`"Primary model {} failed, switching to fallback {}"`）；"builder 三个开关"改"两个开关 + 一个观察出口"；💡 提示块同步重写；§10 自测第 4 问"应该挂什么"改"应该抓什么"。
3. 场景层实证新知（sources jar 逐行核对）：① `maxRetries` 为总次数语义——喂给 `ExecutionConfig.maxAttempts`，重试规格 `Retry.backoff(maxAttempts-1)`（ModelUtils 实证），即 maxRetries(3) = 1 次首发 + 2 次重试，maxRetries(1) = 不重试直接切备用；② OpenAI 系模型 `supportsNativeStructuredOutput` 构建期默认置 true（builder 未显式给值时框架置 true，OpenAIChatModel.build() 实证）；③ `getContextWindowSize` 未显式声明时按模型名查 `ModelContextWindows` 内置表、查不到 = 0（"deepseek-chat" 不在表内，实跑读数 0）；④ `ChatModelBase` 不代实现 `getModelName()`——自定义模型必须自己覆写（§8.5 demo 注释同步）；⑤ `CredentialBase` 实际在 `io.agentscope.core.credential` 包（protected 构造收凭证 id 字符串）；⑥ 桩模型的 `ChatUsage` 会流进最终 `Msg` 的 token 账（§8.5 实跑读数 12/8）；⑦ `canResolve` 只查三级解析命中、不造实例不读环境变量（ModelRegistry sources 实证），适合启动期配置体检。
