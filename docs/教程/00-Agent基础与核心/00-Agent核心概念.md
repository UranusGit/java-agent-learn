# Agent 核心概念

> **定位**：本文是整个教程体系的第一篇，讲透"什么是 AI Agent"、"Agent 由什么组成"、"Agent 和普通应用有什么本质区别"。读完这篇，你将拥有理解后续所有教程的概念基础。
>
> **读者画像**：有 Java 与 Spring Boot 基础的开发者——哪怕从没接触过 AI/LLM 也能从这篇零起步；体系的目标是带你一路学成能设计生产级 Agent 架构的架构师。
>
> **前置阅读**：无（这是起点）。


## 1. 从 LLM 到 Agent：一段思维演化

### 1.1 LLM 是什么：一个超强的"文本计算器"

大语言模型（LLM，Large Language Model）本质是一个**文本到文本的函数**：

```
f(文本输入) → 文本输出
```

你给它一段话，它返回一段话。听起来简单，但它能做的远超想象——写代码、翻译、总结、推理、分析数据。GPT、Claude、DeepSeek 都是 LLM。

但 LLM 有一个致命局限：**它是冻结的**。训练完成那一刻，它的知识就停止更新了。它不能：
- 查今天天气
- 访问你公司的数据库
- 执行一段代码
- 发送一封邮件

LLM 就像一个被关在房间里的顶级专家——知识渊博，但无法与外界交互。

### 1.2 Chatbot：给 LLM 加了对话外壳

第一步演化是 Chatbot（聊天机器人）。你在 LLM 外面包了一层对话管理：

```mermaid
sequenceDiagram
    participant U as 用户
    participant UI as 对话界面
    participant L as LLM

    U->>UI: 提问
    UI->>L: 拼接历史消息
    L-->>UI: 回复
    UI-->>U: 展示
```

这张图是 Chatbot 的最小闭环：界面拼历史、LLM 回一句、界面展示。

Chatbot 解决了"多轮对话"的问题——LLM 本身是无状态的，每次调用都是独立的。Chatbot 通过维护消息历史，让 LLM"记住"了之前的对话。

但 Chatbot 仍然只能**聊天**——它不能采取行动。你问它"帮我订一张明天去北京的机票"，它只能告诉你怎么订，不能真的帮你订。

### 1.3 Agent：让 LLM 能感知、决策、行动

**Agent = LLM + 工具 + 记忆 + 规划**

Agent 的核心突破是让 LLM 从"只能说话"变成"能做事"。它不再只是一个文本生成器，而是一个**能感知环境、做出决策、采取行动的自主系统**。

传统应用的决策路径是一条直线：代码写死流程 → 分支判断 → 执行操作。**没有回头路**——走哪条分支在写代码时就定死了，运行期不会根据结果改变策略。

Agent 的决策路径则是一个环：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    A1["LLM 动态决策"] --> A2["选择工具"] --> A3["执行操作"]
    A3 -->|"观察结果"| A1
```

这张图的关键是那条回边：执行结果会回到 LLM，下一轮决策可以据此调整——这就是"自主"的来源。

关键区别在这里：

| 维度 | 传统应用 | AI Agent |
|------|---------|----------|
| **决策方式** | 代码写死的 if-else 分支 | LLM 根据上下文动态决策 |
| **流程** | 预定义的固定流程 | 根据目标自主规划流程 |
| **工具使用** | 编译时确定 | 运行时由 LLM 选择 |
| **适应性** | 遇到未预见情况就报错 | 遇到新情况可以调整策略 |
| **不确定性** | 确定——同样输入永远同样输出 | 不确定——同样输入可能不同输出 |

#### 同一句话，两种命运

上面的对比表讲的是"结构差异"，落到真实请求上是什么样？拿一句两边都会收到的话做样例——"帮我订明天北京到上海的机票"。先看没有 Agent 能力的系统：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant APP as 订票应用
    participant CODE as 业务代码
    participant B as 订票系统

    U->>APP: 帮我订明天北京→上海的机票
    APP->>CODE: 解析输入，匹配"订票"指令
    CODE-->>APP: 只有"选航班→填信息→提交"的固定表单
    Note over CODE: 流程是程序员写死的：<br/>能订，但必须先点选航班；<br/>无法直接理解一句自然语言
    APP-->>U: 请先选择航班，再填写乘机人信息
```

这张图的关键是"自然语言进不来"：系统只认表单，用户必须先自己把需求拆成航班、乘机人这些字段。

同一个请求交给 Agent：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant AG as 订票 Agent
    participant L as LLM
    participant T as 工具集
    participant B as 订票系统

    U->>AG: 帮我订明天北京→上海的机票
    AG->>L: 用户原话 + 可用工具清单
    L-->>AG: 决定调用 searchFlights
    AG->>T: searchFlights(北京, 上海, 明天)
    T->>B: 查询班次
    B-->>T: 8:00、12:30 两班，均有余票
    T-->>AG: 班次列表
    AG->>L: 工具结果回填
    L-->>AG: 选 8:00 班次，调用 bookFlight
    AG->>T: bookFlight(CA1501, 张三)
    T->>B: 创建订单
    B-->>T: 订单号 ORD-20261025-001
    AG-->>U: 已订好 8:00 的 CA1501，订单号 ORD-20261025-001
```

读图两个要点：

- **差别不在"能不能调接口"，而在"谁来决策"**——传统应用的订票顺序是程序员提前写死的分支；Agent 把"先查、再挑、最后订"这个决策交给 LLM（第 2、8 步），你的 Java 代码只负责执行被选中的那一步（第 4、10 步）。
- **LLM 全程没有碰过订票系统**——它只输出"调用哪个工具、传什么参数"，真正的查询与下单发生在你的工具代码里。这条边界是后面所有 Agent 设计的基石。

> **想深入？→ [教程 01-LLM基础与Prompt工程/00-Transformer架构]**：理解 Transformer 架构和注意力机制，搞清楚 LLM 为什么能"理解"语言。


## 2. Agent 的四大核心组成

一个完整的 Agent 系统由四大支柱组成。后续的每一篇教程都在深入展开其中一个或多个。

```mermaid
sequenceDiagram
    participant U as 用户
    participant P as 🧠 Planner 规划器
    participant M as 💬 Model（LLM 大脑）
    participant T as 🔧 Tool 工具
    participant MM as 💾 Memory 记忆

    U->>P: 用户目标
    P->>M: 分解任务
    M->>T: 选择调用
    T-->>M: 返回结果
    M->>MM: 存储上下文
    MM-->>M: 提供历史
    M-->>U: 最终回复
```

这张图把四大支柱的分工画成了一条链：Planner 拆目标、Model 做决策、Tool 执行、Memory 提供历史。

### 2.1 Model（LLM 大脑）——推理引擎

Model 是 Agent 的核心推理引擎。它负责：
- **理解**用户意图
- **推理**应该怎么做
- **决策**用哪个工具
- **综合**工具返回的结果，生成最终回复

在 Spring AI 2.0 中，Model 通过 `ChatModel` 接口抽象：

```java
// Spring AI 2.0.0
// ChatModel 是所有对话模型的统一抽象
// javap 实证（spring-ai-model-2.0.0）：interface ChatModel extends Model<Prompt, ChatResponse>, StreamingChatModel
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.StreamingChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.Model;
import reactor.core.publisher.Flux;

public interface ChatModel extends Model<Prompt, ChatResponse>, StreamingChatModel {

    // 同步调用：输入 Prompt，返回完整 ChatResponse
    ChatResponse call(Prompt prompt);

    // 流式调用：返回逐 chunk 的 Flux<ChatResponse>（StreamingChatModel 提供的默认方法）
    Flux<ChatResponse> stream(Prompt prompt);
}
```

Spring AI 为每个模型提供商提供了实现（`OpenAiChatModel`、`DeepSeekChatModel` 等，javap 实证均存在于 2.0.0 jar），切换模型只需改配置，不改代码。

> **遇到阻塞？→ [教程 00-Agent基础与核心/01-Spring-AI框架入门]**：了解 Spring AI 2.0 的完整架构和项目搭建。
> **遇到阻塞？→ [教程 00-Agent基础与核心/02-ChatClient与对话模型]**：深入 ChatClient API 和 Prompt 工程。

### 2.2 Tool（工具）——Agent 的手和眼

工具让 Agent 从"只能说话"变成"能做事"。一个工具就是一个 Java 方法，用 `@Tool` 注解标记：

```java
// Spring AI 2.0.0
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public class WeatherTools {

    @Tool(description = "查询指定城市的当前天气")
    public String getWeather(@ToolParam(description = "城市名称") String city) {
        // 实际调用天气 API
        return "北京，25°C，晴";
    }
}
```

工作流程：

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatClient
    participant L as LLM
    participant T as 工具(WeatherTools)

    U->>C: "北京天气怎么样？"
    C->>L: 发送 Prompt + 工具定义
    L->>L: 推理：需要调用 getWeather
    L-->>C: 返回工具调用请求 getWeather("北京")
    C->>T: 执行 getWeather("北京")
    T-->>C: 返回 "北京，25°C，晴"
    C->>L: 发送工具执行结果
    L-->>C: "北京当前天气 25°C，晴天"
    C-->>U: 展示最终回复
```

这张图把"谁决策、谁执行"画成了两段：LLM 只输出工具名与参数，Java 代码负责真正调用。

LLM 自己**不执行**工具——它只是"决定"调用哪个工具、传什么参数。实际执行由你的 Java 代码完成，结果再发回给 LLM 做最终总结。

**规格卡 · `@Tool` / `@ToolParam`**（javap 实证，spring-ai-model-2.0.0）。这张表回答"这两个注解一共有哪几个属性、不写会怎样"——概念篇先给全貌，逐属性的设计细节在 [教程 00-Agent基础与核心/03-工具调用 §3] 展开：

`@Tool`（标注在工具方法上），全部 4 个属性：

| 属性 | 类型 | 默认值 | 作用 |
|------|------|--------|------|
| `name()` | String | `""` | 工具名；**缺省时取 Java 方法名**。该值会原样作为 `tools[].function.name` 发给 LLM API，多数供应商校验 `^[a-zA-Z0-9_-]+$`（点号实测 400，空格等特殊字符官方警告有兼容风险，层级分隔用中划线） |
| `description()` | String | `""` | 工具功能描述；**缺省时同样取方法名**。这是 LLM 判断"要不要调用"的唯一依据，建议永远显式写清 |
| `returnDirect()` | boolean | `false` | `true` = 工具结果直接作为最终回复返回给用户，不再送回 LLM 总结 |
| `resultConverter()` | Class | `DefaultToolCallResultConverter.class` | 把工具返回值转换为字符串的转换器，特殊返回类型才需要替换 |

`@ToolParam`（标注在工具参数上），全部 2 个属性：

| 属性 | 类型 | 默认值 | 作用 |
|------|------|--------|------|
| `required()` | boolean | `true` | 参数是否必填；设 `false` 时 LLM 可以省略该参数 |
| `description()` | String | `""` | 参数含义，LLM 据此决定传什么值。注意它**没有** `name`/`value` 属性——参数名直接取 Java 形参名 |

> **遇到阻塞？→ [教程 00-Agent基础与核心/03-工具调用]**：深入 Function Calling、工具注册与发现、@Tool 注解全解。

### 2.3 Memory（记忆）——Agent 的短期和长期记忆

LLM 是无状态的——每次调用都是独立的，它不会"记住"你上一句话说了什么。Memory 解决了这个问题。

两次调用实际发给 LLM 的内容，差别一眼可见：

| 轮次 | 无 Memory 时 LLM 收到的 | 有 Memory 时 LLM 收到的 |
|------|------------------------|------------------------|
| 第 1 轮 | "我叫张三" | "我叫张三"（回答后写入历史） |
| 第 2 轮 | "我叫什么？" | System + 历史[我叫张三 / 你好，张三！] + "我叫什么？" |

第二列只有一句问句，模型只能老实说不知道；第三列把历史重新发了过去，模型才"看起来记得"。注意 LLM 本身仍然无状态，"记住"是外部补上的。Memory 的作用就落在这一步"存"与"取"上：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant C as ChatClient
    participant M as ChatMemory
    participant L as LLM

    U->>C: 我叫张三
    C->>L: 只发"我叫张三"
    L-->>C: 你好，张三！
    C->>M: 写入本轮 user + assistant
    U->>C: 我叫什么？
    C->>M: 按 conversationId 取历史
    M-->>C: [User:我叫张三, Assistant:你好，张三！]
    C->>L: System + 历史 + "我叫什么？"
    L-->>C: 你叫张三
    C-->>U: 你叫张三
```

这张图把 Memory 的职责边界画清楚了：它不产生任何回答，只负责在调用前"取"、调用后"存"；真正让回答连贯的，是历史被重新塞进了 Prompt。

在 Spring AI 2.0 中，Memory 通过 `ChatMemory` 接口实现：

```java
// Spring AI 2.0.0
// ChatMemory 管理会话历史
// 源码实证（spring-ai-model-2.0.0）：Builder 默认使用 InMemoryChatMemoryRepository；
// 显式设置 chatMemoryRepository 可切换为 JDBC/Redis 等持久化仓库
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;

ChatMemory chatMemory = MessageWindowChatMemory.builder()
    .chatMemoryRepository(new InMemoryChatMemoryRepository())  // 内存存储（重启丢失，生产请用 JDBC/Redis 仓库）
    .maxMessages(20)  // 保留最近 20 条消息
    .build();

// 挂 Advisor + 每次调用传会话号，记忆才会注入——会话号 CONVERSATION_ID 是必填参数
// （漏传在调用时抛 IllegalArgumentException，见 [教程 00-Agent基础与核心/04-记忆与会话管理 §3.1]）
ChatClient client = ChatClient.builder(chatModel)
    .defaultAdvisors(
        MessageChatMemoryAdvisor.builder(chatMemory).build()
    )
    .build();

// 调用时传会话号（同一会话号 = 同一段记忆）
String answer = client.prompt()
    .user("北京今天天气如何？")
    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-001"))
    .call()
    .content();
```

**规格卡 · `MessageWindowChatMemory.Builder`**（javap 实证，spring-ai-model-2.0.0）。这张表回答"上面这条 builder 链每个方法是什么、不写会怎样"：

| 方法 | 参数 | 不调用时（默认） | 作用 |
|------|------|------------------|------|
| `chatMemoryRepository(ChatMemoryRepository)` | 存储仓库实现 | `InMemoryChatMemoryRepository`（内存，重启即丢） | 切换 JDBC/Redis 等持久化仓库 |
| `maxMessages(int)` | 窗口条数 | `20`（源码常量 `DEFAULT_MAX_MESSAGES`） | 滑动窗口大小；必须大于 0，否则抛 `IllegalArgumentException` |
| `build()` | — | — | 构建 `MessageWindowChatMemory` 实例 |

`MessageWindowChatMemory` 实现的是 `ChatMemory` 接口（`add`/`get`/`clear` 三个操作），接口的完整方法规格与滑动窗口裁剪规则见 [教程 00-Agent基础与核心/04-记忆与会话管理 §2]。

Memory 不只是"存聊天记录"这么简单。一个成熟的 Agent 系统有三层记忆：

| 记忆层 | 作用 | 类比 |
|--------|------|------|
| **短期记忆**（上下文窗口） | 当前对话的最近几轮消息 | 人的工作记忆 |
| **长期记忆**（向量化存储） | 跨会话的用户偏好、历史事实 | 人的长期记忆 |
| **外部记忆**（RAG 检索） | 从知识库中按需检索 | 人去查资料 |

> **遇到阻塞？→ [教程 00-Agent基础与核心/04-记忆与会话管理]**：深入 ChatMemory API、短期 vs 长期记忆、会话隔离。
> **想深入？→ [教程 15-架构师进阶/13-高级记忆架构]**：三层记忆架构、语义记忆 vs 情景记忆、记忆演化与衰减。

### 2.4 Planner（规划器）——Agent 的大脑皮层

当任务复杂时，Agent 不能只靠一轮"用户提问 → LLM 回答"。它需要**规划**：把一个大目标拆解成多个小步骤，逐步执行。

两种核心规划模式：

先看 ReAct（边想边做）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    R1["思考 Thought"] --> R2["行动 Action"]
    R2 --> R3["观察 Observation"]
    R3 -->|"需要继续"| R1
    R3 -->|"任务完成"| R4["输出结果"]
```

这张图的关键是环：每一步都根据观察结果决定下一步，路径在运行时才长出来。

Plan-and-Execute 则是先规划再执行，顺序是固定的五段：

1. 规划 Plan：拆解所有步骤
2. 执行步骤 1
3. 执行步骤 2
4. ……依次执行到步骤 N
5. 汇总结果

它没有回边：步骤在开工前就全部列出，执行阶段只负责按单干活。

Planner 的作用可以用一句话概括：**把"一个目标"变成"一串可执行的步骤"**。落到一次订票任务上：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant P as Planner
    participant L as LLM
    participant T as 工具

    U->>P: 帮我订明天北京→上海最便宜的机票
    P->>L: 把目标拆成步骤清单
    L-->>P: 1 查航班 → 2 选最便宜 → 3 下单
    P->>T: 步骤1 查航班
    T-->>P: 三个班次
    P->>P: 步骤2 选出最便宜
    P->>T: 步骤3 下单
    T-->>P: 订单号
    P-->>U: 已订好 + 订单号
```

这张图的关键是"拆解发生在执行之前"（P&E）；ReAct 则是"边做边拆"——同样的规划能力，两种模式的区别只在拆解的时机。

**ReAct**（Reasoning + Acting）适合：步骤不确定、需要根据中间结果调整策略的场景。

**Plan-and-Execute** 适合：步骤比较明确、可以提前规划的场景。

Spring AI 2.0 中，规划能力通过 **Advisor 链 + 工具调用循环**实现——ChatClient 会自动在 Advisor 链中循环，直到 LLM 认为任务完成。

> **遇到阻塞？→ [教程 00-Agent基础与核心/07-ReAct推理模式]**：深入 Thought-Action-Observation 循环。
> **遇到阻塞？→ [教程 00-Agent基础与核心/08-Plan-and-Execute模式]**：深入规划-执行分离架构。


## 3. Spring AI 2.0 的 Agent 架构全景

了解了四大核心概念后，我们来看 Spring AI 2.0 是怎么把这些组装在一起的。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    CTL["Controller<br/>WebFlux REST API"] --> CC["ChatClient<br/>流畅 API 入口"]
    CC --> AD["Advisor 链<br/>拦截器模式"]
    AD --> CM["ChatModel<br/>模型抽象层"]
    CM --> LLM["LLM API<br/>OpenAI / DeepSeek"]
    AD -->|"工具调用"| TC["ToolCallback<br/>工具注册与执行"]
    TC --> TOOL["业务工具<br/>数据库/API/文件"]
    AD -->|"RAG 检索"| QA["QuestionAnswerAdvisor"]
    QA --> VS["VectorStore<br/>向量存储抽象"]
    VS --> DB[("向量数据库<br/>PgVector / Redis")]
```

主干是 Controller → ChatClient → Advisor 链 → ChatModel → LLM API；Advisor 链上分叉出两条支线——工具调用在模型要求时展开（结果送回链上继续），RAG 检索在请求到达模型前展开（知识拼进 Prompt 再交给模型）。之所以画在一张图里，是因为两条支线的分叉点都在 Advisor 链上。

### 3.1 一次 Agent 请求的全流程

架构图看的是"零件怎么摆"，时序图看的是"一次请求怎么跑"。下面这张图把一个完整请求从进门到出门串起来——它同时是后文各篇的"地图"：图上每一站，后面都有一篇专门展开。

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant CC as ChatClient<br/>（含 Advisor 链）
    participant MEM as 会话记忆
    participant VS as 向量库
    participant L as LLM
    participant T as 工具

    U->>CC: "ORD-123 到哪了？顺便说说退货政策"
    CC->>MEM: 按 conversationId 取历史
    MEM-->>CC: 最近几轮消息
    CC->>VS: 检索"退货政策"
    VS-->>CC: 相关文档块（带相似度）
    CC->>L: System + 历史 + 检索结果 + 工具定义 + 问题
    L-->>CC: 决定调用 queryOrder("ORD-123")
    CC->>T: 执行 queryOrder("ORD-123")
    T-->>CC: "已签收，昨天 15:00 送达"
    CC->>L: 工具执行结果回填
    L-->>CC: 最终回答（物流 + 政策）
    CC->>MEM: 写回本轮 user/assistant 消息
    CC-->>U: SSE 逐帧推送最终回答
```

读图三个要点：

- 一次请求分三段：**第 2-5 步是"请求前增强"**（记忆、RAG 把上下文备齐），**第 7-11 步是"对话中往返"**（工具调用循环），**第 12 步是"请求后收尾"**（写回记忆）。三段合起来，才是一条完整的 Agent 请求。
- LLM 只出现在第 6、10-11 步：它负责决策和组织语言；所有真实的数据读写（读历史、查向量库、跑工具）都发生在你的 Java 代码或外部系统里。
- 抽掉其中任意一段，就得到一个"降级版 Agent"：没有记忆是单轮问答（[04-记忆与会话管理](04-记忆与会话管理.md)），没有 RAG 只能凭训练知识说话（[05-RAG检索增强生成](05-RAG检索增强生成.md)），没有工具就只会说不会做（[03-工具调用](03-工具调用.md)）。

一问自查：图里的 MEM / L / T / VS 四个参与者，分别对应 `## 2` 四大组成里的谁？（答：MEM=Memory，L=Model，T=Tool；VS 是 RAG 的外部知识来源，属于 Model 能"看到"的额外上下文。）

### 3.2 核心设计理念

Spring AI 2.0 的架构设计遵循三个原则：

**1. 可移植性（Portability）**

```java
// 切换模型只需改配置，代码零修改
// application.yml
// spring.ai.openai.chat.model: gpt-4o        // 2.0.0 起配置项去掉 .options 中缀
// 改为：
// spring.ai.openai.chat.model: deepseek-chat
```

`ChatModel`、`VectorStore`、`EmbeddingModel` 都是接口，有多套实现。你的业务代码面向接口编程，切换提供商改配置即可。

**2. Spring 原生（Spring Native）**

```java
// 和你写 Spring Boot 的方式完全一样
@RestController
class AgentController {

    private final ChatClient chatClient;

    AgentController(ChatClient chatClient) {  // 构造器注入
        this.chatClient = chatClient;
    }

    @GetMapping("/agent")
    String ask(@RequestParam String question) {
        return chatClient.prompt()
            .user(question)
            .tools(new MyTools())
            .call()
            .content();
    }
}
```

没有新的编程范式，没有新的构建工具。你用 Spring Boot 的方式写 Agent，就像你用 Spring Boot 写 Web 应用一样。

**3. 可组合性（Composability）**

```java
// Advisor 链让你像搭积木一样组装 Agent 能力
// ⚠ 记忆 Advisor 挂上后，每次调用还须传会话号 CONVERSATION_ID（必填，漏传抛异常）：
//   .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-001"))
// 完整挂载与传参教学见 [教程 00-Agent基础与核心/04-记忆与会话管理 §3.1]
ChatClient client = ChatClient.builder(chatModel)
    .defaultSystem("你是一个专业的客服助手")
    .defaultAdvisors(
        MessageChatMemoryAdvisor.builder(chatMemory).build(),    // 记忆
        QuestionAnswerAdvisor.builder(vectorStore).build(),       // RAG
        new SimpleLoggerAdvisor()                                 // 日志
    )
    .defaultTools(new OrderTools(), new FaqTools())               // 工具
    .build();
```
> **需在 pom.xml 中添加依赖**（`QuestionAnswerAdvisor` 所在模块）：2.0.0 起模块名从 `spring-ai-advisors-vector-store` 改为 `spring-ai-vector-store-advisor`（老坐标已不存在）——版本走 `spring-ai-bom`，不写 `<version>`：
>
> ```xml
> <dependency>
>     <groupId>org.springframework.ai</groupId>
>     <artifactId>spring-ai-vector-store-advisor</artifactId>
> </dependency>
> ```

每个能力（记忆、RAG、日志、工具）都是一个 Advisor，通过链式组装。增删能力只需增删一行 Advisor 配置。

> **遇到阻塞？→ [教程 00-Agent基础与核心/01-Spring-AI框架入门]**：从零搭建第一个 Spring AI 项目。
> **遇到阻塞？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]**：深入 Advisor API 和中间件模式。


## 4. Agent vs 传统应用：架构师视角

作为架构师，你需要理解 Agent 给系统设计带来的根本变化。

### 4.1 确定性 vs 概率性

传统应用的每一步都是确定的——同样的输入永远产生同样的输出。Agent 的每一步都涉及 LLM——**同样的输入可能产生不同的输出**。

传统应用是一条直线：HTTP Request → Controller → Service（确定逻辑）→ Database → HTTP Response，同样的输入走同样的代码，得到同样的输出。

Agent 应用的路径会分叉：

同一个请求两次进来，可能走两条不同的工具路径：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant A as Agent 应用
    participant L as LLM
    participant T as 工具

    U->>A: 这个订单能退吗？
    A->>L: 问题 + 工具定义
    alt 这次模型选了 queryOrder
        L-->>A: 调用 queryOrder
        A->>T: 查订单
    else 下次模型选了 searchFaq
        L-->>A: 调用 searchFaq
        A->>T: 查 FAQ
    end
    T-->>A: 结果
    A-->>U: 回答（结果可能不同）
```

Agent 应用在 LLM 这一步产生分叉：同样的输入可能选不同的工具、走不同的路径，所以输出不确定。`alt` 的两个分支不是写死的——选哪条由模型现场决定，这正是"概率性"在图上的样子。

这意味着：
- **测试方式变了**：你不能用"断言固定输出"的方式测 Agent，需要用评估框架（Evaluation）
- **错误处理变了**：LLM 可能返回错误的信息（幻觉），需要兜底策略
- **监控指标变了**：除了延迟和吞吐，还要监控 Token 消耗、工具调用成功率、回答准确率

> **遇到阻塞？→ [教程 11-企业级架构主干/11-容错与弹性设计]**：重试、降级、熔断、超时策略。
> **遇到阻塞？→ [教程 15-架构师进阶/10-自我反思与Agent评估]**：如何量化评估 Agent 效果。

### 4.2 同步阻塞 vs 流式响应

传统 Web 应用是"请求 → 处理 → 返回完整结果"。Agent 调用 LLM 可能需要 10-30 秒，如果用同步方式，用户体验极差。

```mermaid
sequenceDiagram
    participant U as 用户
    participant S as 服务端
    participant L as LLM

    Note over U,L: ❌ 同步方式——用户等 15 秒才看到任何内容
    U->>S: 提问
    S->>L: 调用 LLM
    Note over L: 处理中...（15秒）
    L-->>S: 完整回复
    S-->>U: 一次性返回

    Note over U,L: ✅ 流式方式——用户立即看到逐字输出
    U->>S: 提问
    S->>L: 调用 LLM (stream)
    L-->>S: token1
    S-->>U: "你"
    L-->>S: token2
    S-->>U: "好"
    L-->>S: token3
    S-->>U: "！"
```

这张图把两种体验并排放：同步方式用户干等 15 秒，流式方式第一个 token 立刻出现。

Spring AI 2.0 + WebFlux 天然支持流式响应：

```java
// Spring AI 2.0.0 + WebFlux
@GetMapping(value = "/chat/stream", produces = "text/event-stream")
Flux<String> stream(@RequestParam String question) {
    return chatClient.prompt()
        .user(question)
        .stream()
        .content();  // 返回 Flux<String>，逐 token 推送
}
```

> **遇到阻塞？→ [教程 05-SpringAI核心机制/08-SSE流式通信]**：WebFlux SSE 流式响应、前端对接。

### 4.3 成本模型变了

传统应用的成本主要是服务器和带宽。Agent 应用多了一个巨大的成本项——**LLM API 调用费**。

```
每次 LLM 调用都花钱：
- 输入 Token 计费（约 $0.01-0.06 / 1K tokens）
- 输出 Token 计费（约 $0.03-0.12 / 1K tokens）
- 工具调用循环可能触发多次 LLM 调用
- RAG 检索涉及 Embedding 调用（也要计费）
```

架构师必须从一开始就考虑成本治理——Token 预算、模型路由（简单任务用小模型）、语义缓存（避免重复调用）。

> **遇到阻塞？→ [教程 11-企业级架构主干/08-成本治理与Token计量]**：Token 计量、预算控制、成本归因。


## 5. Agent 的演进路线

Agent 不是一夜之间从"只有 LLM"变成"完整 Agent"的。它有自己的成熟度模型——每一级都是上一级叠加一个新组件：

| Level | 构成 | 能力 | Spring AI 组件 | 对应教程 |
|-------|------|------|---------------|---------|
| L0 | 纯 LLM 直连 | 一问一答，无状态 | ChatClient | [教程 00-Agent基础与核心/02-ChatClient与对话模型](02-ChatClient与对话模型.md) |
| L1 | LLM + Memory | 多轮对话，有记忆 | ChatMemory + MemoryAdvisor | [教程 00-Agent基础与核心/04-记忆与会话管理](04-记忆与会话管理.md) |
| L2 | LLM + Tool | 能执行操作 | @Tool + ToolCallingAdvisor | [教程 00-Agent基础与核心/03-工具调用](03-工具调用.md) |
| L3 | LLM + Tool + RAG | 有私有知识 | VectorStore + QuestionAnswerAdvisor | [教程 00-Agent基础与核心/05-RAG检索增强生成](05-RAG检索增强生成.md) |
| L4 | 规划 + 工具 + 记忆 + 知识全组合 | 完整 Agent | 全部组件组合 | 项目实战 |
| L5 | 多个完整 Agent 协作 | 多 Agent 协作 | 多 ChatClient 编排 | [教程 00-Agent基础与核心/09-多Agent协作](09-多Agent协作.md) |

**你的成长路径就是沿着这条线走**——每一篇教程都在把你的 Agent 推向下一个 Level。


## 6. 适用场景与不适用场景

### ✅ 适用场景

- **知识密集型问答**：客服、文档问答、技术支持（RAG 驱动）
- **多步骤任务编排**：工单处理、审批流程、数据分析报告
- **创意生成**：文案撰写、代码生成、方案设计
- **信息聚合**：从多个来源采集数据并整合
- **对话式交互**：需要理解自然语言意图的场景

### ❌ 不适用场景

- **精确计算**：需要 100% 数学精度的场景（LLM 会算错——用计算器工具）
- **高频低延迟**：要求毫秒级响应的场景（LLM 调用至少几百毫秒）
- **严格合规**：每一步都必须可审计、可追溯、不可变（Agent 的非确定性带来合规挑战）
- **简单 CRUD**：标准的增删改查不需要 LLM 参与决策


## 7. 本章总结

| 概念 | 一句话 |
|------|--------|
| **Agent** | LLM + 工具 + 记忆 + 规划 = 能感知、决策、行动的自主系统 |
| **Model** | 推理引擎，理解意图、做决策、生成回复（Spring AI: ChatModel） |
| **Tool** | Agent 的手和眼，让 LLM 能执行实际操作（Spring AI: @Tool） |
| **Memory** | Agent 的记忆，让 LLM 能记住上下文（Spring AI: ChatMemory） |
| **Planner** | Agent 的规划能力，把大目标拆成小步骤（ReAct / Plan-Execute） |
| **ChatClient** | Spring AI 的核心 API，流畅接口组装所有能力 |
| **Advisor** | Spring AI 的拦截器模式，像中间件一样增强 Agent |
| **确定性变了** | Agent 是概率性的，测试/监控/错误处理都要适配 |
| **成本变了** | 每次 LLM 调用都花钱，架构师必须做成本治理 |


## 8. 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. `@Tool` 注解一共有 4 个属性，`description()` 不写时默认值是什么？`@ToolParam` 有哪两个属性？（§2.2 规格卡）
2. `MessageWindowChatMemory.builder()` 一个方法都不调、直接 `build()`，得到的是什么存储、多大窗口？（§2.3 规格卡）
3. LLM 自己会执行你的 Java 工具方法吗？它和你的代码各自负责哪一半？（§2.2）
4. ReAct 和 Plan-and-Execute 两种规划模式各适合什么场景？（§2.4）
5. 为什么 Agent 不能用"断言固定输出"的传统方式测试？架构师要新增监控哪三类指标？（§4.1）

**下一篇**：[01-Spring-AI框架入门](01-Spring-AI框架入门.md) — 从零搭建第一个 Spring AI 2.0 项目。


> **想深入？→ [教程 01-LLM基础与Prompt工程/00-Transformer架构]**：理解 Transformer 和注意力机制，搞清楚 LLM 为什么能"理解"语言。
> **想深入？→ [教程 01-LLM基础与Prompt工程/02-上下文窗口与Token]**：理解 Token 和上下文窗口的限制，这决定了 Agent 每次能"看到"多少信息。
