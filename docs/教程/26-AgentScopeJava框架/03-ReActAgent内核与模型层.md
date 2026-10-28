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

DeepSeek 走 OpenAI 兼容端点的典型配置：`OpenAIChatModel.builder().baseUrl("https://api.deepseek.com/v1").modelName("deepseek-chat")...`，或直接 `deepseek:` 前缀 + `DEEPSEEK_API_KEY`。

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

生产模型的失败不是"会不会"而是"多久一次"。builder 三个开关（javap 实证存在）：

```java
// AgentScope Java 2.0.3 —— 容错三件套（模型统一显式构建形态，与全教程一致）
OpenAIChatModel chatModel = OpenAIChatModel.builder()
        .baseUrl("https://api.deepseek.com/v1")     // 主模型：deepseek-chat
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .modelName("deepseek-chat")
        .stream(true)
        .build();
OpenAIChatModel backupModel = OpenAIChatModel.builder()
        .baseUrl("https://api.deepseek.com/v1")     // 备用模型：同端点换推理档
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .modelName("deepseek-reasoner")
        .stream(true)
        .build();
ReActAgent.builder()
        .model(chatModel)
        .maxRetries(3)                              // 失败自动重试
        .fallbackModel(backupModel)                 // 主模型连败 → 切备用（fallbackModel(Model) 重载）
        .failoverListener((primary, error) ->       // 切换现场同步回调（唯一进程内信号）
                metrics.record(primary.getModelName(), error))
        .build();
```

> **💡 提示**：主模型的错误**不会**到达事件流或中间件——failoverListener 是观察切换的唯一进程内钩子（钩子 = 框架在特定时机回调你代码的位置），且必须非阻塞、线程安全（它在切换现场被同步调用）。类比：备用轮胎换上的那一刻，仪表盘只响一声提示（listener），不会把换胎过程全程直播（事件流）。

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

## 8. 适用与不适用

**适用**：需要模型级容错与降级的任何生产部署；需要把输出交给下游程序消费（结构化输出）；私有/网关模型接入（SPI + 自定义提供商）。

**不适用**：`maxIters` 别调太大防失控成本（默认 10 已覆盖绝大多数任务）；不要在 fallback 链上挂超过一层（级联切换的等待时间会指数恶化体验）；thinking 模式与结构化输出在部分供应商互斥（DashScope 思考模式强制 fallback 路径），混用前先看 §5 矩阵。

## 9. 小结

金句：**循环是内核的心跳，`maxIters` 是刹车，双路径结构化输出是自动挡，failover 是备胎——四个机制各管一种"翻车"，架构师的工作是提前想清楚哪种翻车不能发生。**

合上书自测：

1. 一次 `call` 里模型最多被调几次？由什么控制？
2. `resolve("openai:gpt-4.1")` 的三级解析顺序是什么？带 context 的解析为什么不缓存？
3. 结构化输出两条路径各自的机制？DeepSeek 默认走哪条？
4. 主模型的异常会出现在事件流里吗？观察模型切换应该挂什么？

下一钩子：循环里"行动"阶段的执行者是谁——`@Tool` 注解怎么变成 JSON Schema、参数怎么自动注入 `RuntimeContext`、长任务怎么用 `ToolEmitter` 播进度、MCP 服务器怎么三行接入？下一篇工具系统全解。

**本篇之后的路**：04 篇接着讲"行动"阶段的执行者（工具系统）；05 篇讲怎么在循环的五个关节上做拦截与改写。若你只想先让 Agent 跑起来，03 篇的 §3-§4（三种接模型方式 + ModelRegistry）就够；§1.2 的终止路径建议在做生产部署前回读一遍。

---

**变更史**：2026-10-14 初版（ReActAgent.builder 全方法/CallableAgent/ModelRegistry 容错三件套 javap 实证；结构化输出供应商矩阵与降级语义来自官方文档 2026-10 快照）。2026-10-15 初学者适配（定位降门槛 + 做汤/找人/备胎类比 + ChatUsage/JSON Schema/SPI 白话 + 四处一问自查；技术层零回退）。2026-10-18 锚点补强（§1 末补 00 篇 §4.2"黑盒对白盒"六维对比的回指 + 修复一问自查缺右括号笔误；技术层零回退）。2026-10-24 知识深化（新增 §1.1 四阶段源码落点表——观察阶段无独立方法是本节关键实证；§1.2 七条终止路径 + 三处默认值纠偏（builder 10 / ReactConfig 20 两值辨析、maxIters 会额外做总结调用、stopOnReject 在 2.0.3 主循环无消费点）；§2.1 `Model` 五方法规格与流式语义；§2.2 `Formatter` 五方法规格；全部来自 2.0.3 sources jar 逐行核对，零既有技术层改动）。 2026-10-28 模型配置统一显式形态（方式一/二注释口径更新——显式为全教程统一形态；容错三件套改主备双实例显式构建，`fallbackModel(Model)` 重载 javap 实证）。
