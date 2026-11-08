# ReAct 推理模式

> **定位**：讲透 ReAct（Reasoning + Acting）模式——Thought-Action-Observation 循环的完整机制、与传统一问一答的本质区别、在 Spring AI 2.0 中通过 Advisor 链循环实现，以及与 Plan-and-Execute 模式的对比选型。读完这篇，你能让 Agent 在"边想边做"中自主完成复杂任务。
>
> **读者画像**：已经掌握工具调用和 Advisor 链基础，需要让 Agent 具备自主推理-决策-执行循环能力的开发者。
>
> **前置阅读**：[03-工具调用](03-工具调用.md)、[02-ChatClient 与对话模型](02-ChatClient与对话模型.md)。


## 1. 从一问一答到 ReAct：Agent 的推理革命

传统 LLM 交互是"一问一答"——用户发一条消息，LLM 回复一条，结束。这种模式面对简单问答没问题，但面对**需要多步骤、需要根据中间结果调整策略**的复杂任务时，立刻暴露短板。

### 1.1 一问一答的局限

假设用户问："帮我查一下北京到上海的高铁票，选最便宜的一趟，然后帮我预定。"

先看传统一问一答：一次调用、一个回答，中间没有"看一眼结果再决定下一步"的机会：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant A as 对话应用
    participant L as LLM

    U->>A: 查北京到上海最便宜的高铁，并帮我预定
    A->>L: 一次提问（无工具，或只执行一轮）
    L-->>A: 我需要查实时班次，但无法访问订票系统
    A-->>U: 只能告诉你订票步骤，无法真的完成
```

第一张图的结局是"做不到"：没有 Observation 回填，模型只能一次把话说完。

同一个任务交给 ReAct 模式：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant A as Agent<br/>（Advisor 链）
    participant L as LLM
    participant T as 工具集

    U->>A: 查北京到上海最便宜的高铁，并帮我预定
    A->>L: 任务 + 工具定义
    L-->>A: Thought：先查班次 → Action：searchTickets
    A->>T: searchTickets(北京, 上海)
    T-->>A: G1 553 元、G3 553 元
    A->>L: Observation 回填
    L-->>A: Thought：选最早的 G1 → Action：bookTicket
    A->>T: bookTicket(G1, 张三)
    T-->>A: 预定成功，订单号 ORD-20261025-001
    A->>L: Observation 回填
    L-->>A: Final Answer：任务完成
    A-->>U: 已订好 G1（553 元），订单号 ORD-20261025-001
```

读图要点：

- **关键区别是 Observation 回没回到模型**（第 4、7 步）：回到模型，下一步决策才有依据；不回，就只能"一次说完"。
- **循环次数由模型决定，不由代码写死**：查几轮、要不要再订，都是模型看着 Observation 现场决定的（终止条件见 §2.3）。
- **Thought 是模型的内部推理，不是独立接口**：框架层看到的只有 `tool_call` 和文本，所谓"显式 Thought"是靠 Prompt 引导出来的（§3.3）。

关键区别：ReAct 模式让 LLM **在生成最终答案之前，先进行多轮"推理→行动→观察"**。每一轮的行动结果（Observation）都会喂回给 LLM，影响它下一步的推理和决策。

### 1.2 ReAct 的来源与本质

ReAct 由 Yao et al. 在 2022 年提出（论文："ReAct: Synergizing Reasoning and Acting in Language Models"），核心思想是让 LLM **交替进行推理（Reasoning）和行动（Acting）**：

- **Reasoning（Thought）**：LLM 用自然语言"自言自语"，分析当前状态、规划下一步
- **Acting（Action）**：LLM 选择一个工具并指定参数，由外部执行
- **Observation**：工具执行的结果反馈给 LLM，作为下一轮推理的输入

这三步构成一个**闭环**，不断循环直到任务完成。

> **想深入？→ [教程 01-LLM基础与Prompt工程/00-Transformer架构]（ReAct 原论文: arxiv.org/abs/2210.03629）**：ReAct 原论文的完整解读和实验数据。


## 2. Thought-Action-Observation 循环详解

### 2.1 循环时序图

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as Agent（Advisor链）
    participant L as LLM（DeepSeek）
    participant T as 工具集

    U->>A: "查北京到上海最便宜的高铁票并预定"

    Note over A,L: 第 1 轮循环
    A->>L: System(ReAct提示) + User(任务) + 工具定义
    L-->>A: Thought: 需要先查询所有班次<br/>Action: searchTickets(from=北京,to=上海)

    A->>T: 执行 searchTickets("北京","上海")
    T-->>A: Observation: [G1次 553元, G3次 553元, G5次 553元]

    Note over A,L: 第 2 轮循环
    A->>L: 上轮 Thought + Action + Observation
    L-->>A: Thought: 三趟票价相同，选最早的 G1<br/>Action: bookTicket(trainId=G1)

    A->>T: 执行 bookTicket("G1")
    T-->>A: Observation: 预定成功，订单号 ORD-20260813-001

    Note over A,L: 第 3 轮循环
    A->>L: 上轮 Thought + Action + Observation
    L-->>A: Thought: 任务已完成<br/>Final Answer: 已为您预定 G1 次...

    A-->>U: "已为您预定北京到上海的 G1 次列车（553元），订单号 ORD-20260813-001"
```

读图三个要点（后文的成本与限制都从这三条长出来）：

- **每一轮循环 = 一次完整的 LLM 调用**：第 2、7、11 步各打一次模型，且每次都携带前面全部历史——Token 随轮数累积（§5.1）。
- **循环终止看"模型不再要求行动"**：第 12 步输出 Final Answer 即结束；框架没有"调够几次自动停"的默认开关（§3.4）。
- **工具执行夹在两次模型调用之间**：第 4-5、8-9 步是框架干的活，模型只负责"点名要哪个工具、传什么参数"。

### 2.2 每一步在做什么

| 步骤 | 参与者 | 做什么 | 为什么需要 |
|------|--------|--------|-----------|
| **Thought** | LLM | 分析当前状态，决定下一步做什么 | 让推理过程显式化，避免"盲目行动" |
| **Action** | LLM 决策 + 框架执行 | 选择工具、指定参数、调用执行 | 将推理转化为实际行动 |
| **Observation** | 工具返回 | 把执行结果喂回 LLM | 提供新信息，影响下一轮推理 |
| **Final Answer** | LLM | 任务完成后输出最终回复 | 终止循环，回应用户 |

### 2.3 循环终止条件

ReAct 循环不能无限跑下去。终止条件包括：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    LOOP["ReAct 循环"] --> CHECK1{"LLM 输出<br/>Final Answer？"}
    CHECK1 -->|"是"| DONE["✅ 任务完成，返回结果"]
    CHECK1 -->|"否"| CHECK2{"达到最大循环次数？"}
    CHECK2 -->|"是"| FAIL["❌ 超出最大步数，强制终止"]
    CHECK2 -->|"否"| CHECK3{"Token 超限？"}
    CHECK3 -->|"是"| FAIL
    CHECK3 -->|"否"| CONTINUE["继续下一轮循环"]
    CONTINUE --> LOOP

    style DONE fill:#c8e6c9
    style FAIL fill:#ffcdd2
```

在 Spring AI 2.0 中，这些终止条件通过 Advisor 配置和框架内置的安全机制来保证。


## 3. Spring AI 2.0 中的 ReAct 实现

### 3.1 ReAct 的本质就是"工具调用循环"

在 Spring AI 2.0 中，ReAct 模式**不需要从零实现**。[教程 00-Agent基础与核心/03-工具调用] 讲过的 `ToolCallingAdvisor` 本身就是一个 ReAct 循环的实现——LLM 决定调用工具（Action），框架执行工具并返回结果（Observation），LLM 再决定是否继续调用或给出最终答案。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph SpringAI实现["Spring AI 2.0 的 ReAct 等价物"]
        TCA["ToolCallingAdvisor<br/>（自动插入 Advisor 链）"]
        TCA --> SEND["发送 Prompt + 工具定义给 LLM"]
        SEND --> REPLY{"LLM 回复类型"}
        REPLY -->|"工具调用请求"| EXEC["框架执行工具"]
        EXEC --> APPEND["工具结果追加到消息历史"]
        APPEND --> SEND
        REPLY -->|"最终文本回复"| DONE["返回结果"]

        NOTE["注：LLM 的'决策过程'<br/>就是隐式的 Thought<br/>工具调用就是 Action<br/>工具结果就是 Observation"]
    end

    style SpringAI实现 fill:#e3f2fd
```

### 3.2 基础 ReAct 实现

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

// Spring AI 2.0.0
@Component
public class TravelTools {

    private final TicketService ticketService;
    private final BookingService bookingService;

    public TravelTools(TicketService ticketService, BookingService bookingService) {
        this.ticketService = ticketService;
        this.bookingService = bookingService;
    }

    @Tool(description = "查询两个城市之间所有高铁班次，返回车次号、出发时间、到达时间、票价")
    public List<TicketInfo> searchTickets(
            @ToolParam(description = "出发城市") String from,
            @ToolParam(description = "目的城市") String to
    ) {
        return ticketService.search(from, to);
    }

    @Tool(description = "预定指定车次的票，返回订单号")
    public BookingResult bookTicket(
            @ToolParam(description = "车次号，如 G1、G3") String trainNumber,
            @ToolParam(description = "乘客姓名") String passengerName
    ) {
        return bookingService.book(trainNumber, passengerName);
    }
}
```

**`@Tool` / `@ToolParam` 注解全部属性**（`org.springframework.ai.tool.annotation`，javap 实证含注解默认值）——这张表回答"两个注解一共有哪些属性、不写时默认是什么"：

`@Tool`（标在方法上，声明一个可被 LLM 调用的工具）：

| 属性 | 类型 | 默认值 | 作用 |
|------|------|--------|------|
| `name()` | `String` | `""`（空则取 Java 方法名） | 工具名，原样作为 `tools[].function.name` 发给模型；各供应商普遍校验 `^[a-zA-Z0-9_-]+$`，**禁止点号**，层级分隔用中划线 |
| `description()` | `String` | `""` | 工具描述——LLM 选择工具的唯一依据，ReAct 循环选错工具多半是它没写清 |
| `returnDirect()` | `boolean` | `false` | `true` 时该工具返回值直接作为最终回复，不再回喂 LLM（结束循环） |
| `resultConverter()` | `Class<? extends ToolCallResultConverter>` | `DefaultToolCallResultConverter.class` | 工具返回值 → 文本的转换器 |

`@ToolParam`（标在工具方法参数上，2.0.0 只有以下两个属性——没有 `value()`）：

| 属性 | 类型 | 默认值 | 作用 |
|------|------|--------|------|
| `description()` | `String` | `""` | 参数描述，进入工具 JSON Schema 的参数说明 |
| `required()` | `boolean` | `true` | 参数是否必填（默认必填；可选参数显式标 `required = false`） |

```java
// Spring AI 2.0.0 — 注册工具后，ToolCallingAdvisor 自动实现 ReAct 循环
@Bean
ChatClient reactAgent(ChatClient.Builder builder, TravelTools travelTools) {
    return builder
            .defaultSystem("""
                你是一个出行助手。面对用户的需求，你需要：
                1. 先思考需要什么信息
                2. 调用合适的工具获取信息
                3. 根据工具返回的结果，决定下一步
                4. 任务完成后给出最终回复
                """)
            .defaultTools(travelTools)
            .build();
}

// 使用——底层自动运行 ReAct 循环
String result = chatClient.prompt()
        .user("帮我查北京到上海最便宜的高铁，帮我预定一张，乘客张三")
        .call()
        .content();
// result: "已为您预定 G1 次列车（553元），订单号 ORD-20260813-001"
```

这段代码背后发生了什么？`ToolCallingAdvisor` 自动执行了完整的 ReAct 循环：LLM 先决定调用 `searchTickets`（Thought+Action），框架执行后返回班次列表（Observation），LLM 再决定调用 `bookTicket`（Thought+Action），框架执行后返回订单号（Observation），最后 LLM 生成最终回复。

### 3.3 增强 ReAct：显式 Thought 输出

默认模式下，LLM 的 Thought 是"隐式"的——它在内部推理，只输出工具调用和最终答案。如果你需要让推理过程显式化（用于调试和可观测），可以通过 System Prompt 引导：

```java
// Spring AI 2.0.0 — 引导 LLM 显式输出推理过程
@Bean
ChatClient explicitReActAgent(ChatClient.Builder builder, TravelTools travelTools) {
    return builder
            .defaultSystem("""
                你是一个出行助手。请严格按照 ReAct 格式工作：

                每一轮你的回复必须包含：
                Thought: <你的推理过程，分析当前状态和下一步>
                Action: <工具调用，或 "Final Answer">

                示例：
                Thought: 用户要查北京到上海的票，我需要先搜索班次
                Action: searchTickets(from="北京", to="上海")

                收到工具结果后，继续推理：
                Thought: 搜索结果显示 G1 最便宜，553元，现在需要预定
                Action: bookTicket(trainNumber="G1", passengerName="张三")

                任务完成后：
                Thought: 预定成功，可以回复用户了
                Action: Final Answer
                """)
            .defaultTools(travelTools)
            .build();
}
```

### 3.4 控制 ReAct 循环的步数

ReAct 循环如果不限制步数，可能陷入死循环（LLM 反复调用同一工具）。Spring AI 2.0 提供了循环控制机制：

```java
// Spring AI 2.0.0 — 工具循环由 ToolCallingAdvisor + ToolCallingManager 驱动
@Bean
ChatClient boundedReActAgent(ChatClient.Builder builder, TravelTools tools) {
    return builder
            .defaultSystem("""
                你是一个出行助手。注意：
                最多尝试 10 次工具调用；信息足够时立即给出最终答案。
                """)
            .defaultTools(tools)
            .build();
}
```

```yaml
# application.yml — 全局配置 ToolCallingAdvisor
# （spring.ai.chat.client.tool-calling.* 由 spring-ai-autoconfigure-model-chat-client 提供，2.0.0 无 max-iterations 配置键）
spring:
  ai:
    chat:
      client:
        tool-calling:
          enabled: true        # 自动装配 ToolCallingAdvisor（默认开启）
          advisor-order: 0     # ToolCallingAdvisor 在 Advisor 链中的位置
```

> **注意**：2.0.0 没有 `max-iterations` 配置键——工具循环由 `ToolCallingAdvisor`（持 `ToolCallingManager`）驱动，一直执行到模型不再返回工具调用为止。要**硬性限制轮次**，需要在系统提示里约定尝试上限（如上例），或自定义一个守卫 Advisor（见 §3.5），或在 `ToolCallingAdvisor.builder().toolCallingManager(...)` 处注入带轮次上限的自定义 `ToolCallingManager`。

守卫 Advisor 截停循环的过程：

```mermaid
sequenceDiagram
    autonumber
    participant A as Agent
    participant G as 守卫 Advisor
    participant L as LLM

    loop 每轮
        A->>G: 请求（context 里带 react.step）
        alt step < maxSteps
            G->>L: 放行
            L-->>G: Thought + Action
            G-->>A: 继续循环
        else step >= maxSteps
            G->>L: 注入"立即给出最终答案"
            L-->>G: Final Answer
            G-->>A: 终止循环
        end
    end
```

这张图回答"没有 `max-iterations` 配置键时怎么刹车"：刹车装在你自己的 Advisor 里，靠请求级 context 计数，到点就改写系统提示逼模型收口。

**步数上限怎么估**：按"任务涉及的工具数 × 每工具平均轮次"起步（如 5 个工具 × 平均 2 轮 = 10 上限起步），再留少量余量。过小的症状是任务被提前强制终止——终止前模型还有未完成的意图（"我还要查…"却被掐断）；过大的症状是失控循环烧钱。上限兜底与异常检测配合 §3.5 的守卫 Advisor 使用。

**`spring.ai.chat.client` 配置键规格**（绑定类 `ChatClientBuilderProperties`，前缀与默认值经 javap 字节码实证）——这张表回答"这三个键的类型、默认值、生效位置"：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `spring.ai.chat.client.enabled` | `boolean` | `true` | 顶层开关：是否自动装配 `ChatClient.Builder`（默认就开着） |
| `spring.ai.chat.client.tool-calling.enabled` | `boolean` | `true` | 自动把 `ToolCallingAdvisor` 挂进每个 ChatClient 的 Advisor 链（ReAct 循环的来源，默认就开着） |
| `spring.ai.chat.client.tool-calling.advisor-order` | `int` | `-2147483348`（=`Ordered.HIGHEST_PRECEDENCE + 300`，即 `ToolCallingAdvisor.DEFAULT_ORDER`） | 自动装配的 `ToolCallingAdvisor` 在链中的顺序 |

### 3.5 自定义 ReAct Advisor

如果需要更细粒度地控制 ReAct 循环（比如在每一步加入日志、审批、条件终止），可以实现自定义 Advisor：

```java
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

// Spring AI 2.0.0 — 自定义 ReAct 控制 Advisor
// ⚠ 2.0.0 的 ChatClientRequest 只有 prompt() 与 context() 两个成员；
// 没有 1.x 的 userText()/systemText()/from()/contextEntry()——改写见下
public class ReActControlAdvisor implements CallAdvisor {

    private final int maxSteps;

    public ReActControlAdvisor(int maxSteps) {
        this.maxSteps = maxSteps;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 步数计数放在 ChatClientRequest.context（请求级，随链传递）；
        // WebFlux 主链路禁止用 ThreadLocal——同一线程复用多请求、一次请求跨线程切换，ThreadLocal 语义全错
        int current = (Integer) request.context().getOrDefault("react.step", 0);

        var builder = ChatClientRequest.builder()
                .prompt(request.prompt())
                .context(request.context());

        if (current >= maxSteps) {
            // 超过最大步数：在系统消息末尾追加"请立即给出最终答案"指令
            // （augmentSystemMessage(Function) 走 SystemMessage.mutate().text(...)，是追加语义）
            builder.prompt(request.prompt().augmentSystemMessage(sm ->
                    sm.mutate().text(sm.getText() +
                            "\n\n【系统警告】已达到最大推理步数(" + maxSteps +
                            ")，请立即基于已有信息给出最终答案。").build()));
        }

        // 步数 +1 写回上下文（随请求链传递，不跨线程污染）
        request = builder
                .context("react.step", current + 1)
                .build();

        // 记录每一步的推理日志（用户输入从 Prompt 中取，而非不存在的 userText()）
        System.out.println("[ReAct] Step " + (current + 1) +
                " | Prompt: " + request.prompt().getContents());
        return chain.nextCall(request);
    }

    @Override
    public int getOrder() {
        return 10; // 在 ToolCallingAdvisor 之后执行
    }

    @Override
    public String getName() {
        return "react-control";
    }
}
```

上面示例涉及的三个 API 规格（javap 实证）——这张表回答"自定义 CallAdvisor 到底要实现什么、ChatClientRequest 能改哪些"：

**`CallAdvisor` 接口**（`org.springframework.ai.chat.client.advisor.api`）：

| 成员 | 签名 | 来源 | 语义 |
|------|------|------|------|
| `adviseCall` | `ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain)` | `CallAdvisor` 声明（唯一抽象方法） | 拦截一次调用：处理 `request` 后必须 `chain.nextCall(request)` 把控制权交给链上下一个 Advisor |
| `getName` | `String getName()` | 父接口 `Advisor` | Advisor 名称（观测/日志标识） |
| `getOrder` | `int getOrder()` | 父接口 `Ordered`（Spring 核心） | 链中顺序，值越小越先执行 |

**`ChatClientRequest`**（`record`，`org.springframework.ai.chat.client`，两个成员就是 `prompt` 与 `context`）：

| 方法 | 签名 | 语义 |
|------|------|------|
| `prompt()` | `Prompt prompt()` | 读取当前 Prompt（含 system/user 消息） |
| `context()` | `Map<String, Object> context()` | 请求级上下文——跨 Advisor 传状态就放这里（WebFlux 下禁止用 ThreadLocal 的替代品） |
| `builder()` / `mutate()` | `ChatClientRequest.Builder` | 以当前值为初值开一个构建器，改完 `build()` 出新实例（record 不可变，改写必经此路） |
| `copy()` | `ChatClientRequest copy()` | 复制一份 |

`ChatClientRequest.Builder` 的方法：`prompt(Prompt)`、`context(Map<String,Object>)`、`context(String key, Object value)`（单键写入，示例中步数计数用的就是它）、`build()`。

配套用到的 `Prompt` 方法：`augmentSystemMessage(Function<SystemMessage, SystemMessage>)`（对系统消息做函数式改写，返回新 `Prompt`）与 `getContents()`（把 Prompt 内容拼为字符串）；`SystemMessage.mutate().text(...).build()` 是构建新系统消息的链式写法。

> **遇到阻塞？→ [教程 03-WebFlux与响应式编程/03-Sinks详解 链与拦截器]**：Advisor 的完整生命周期、order 机制、自定义 Advisor 的详细写法。


## 4. ReAct 的 Prompt 工程

ReAct 模式的效果高度依赖 System Prompt 的设计。以下是不同场景的 Prompt 模板。

### 4.1 通用 ReAct Prompt 模板

```java
// Spring AI 2.0.0 — 通用 ReAct System Prompt
String REACT_SYSTEM_PROMPT = """
    你是一个智能助手，能够通过工具调用来完成用户的任务。

    工作原则：
    1. 面对复杂任务，先思考再行动（Think before you act）
    2. 每次只执行一个工具调用，等结果回来再决定下一步
    3. 如果工具返回错误信息，分析原因并调整策略
    4. 不要重复调用同一个工具的相同参数
    5. 如果信息足够回答用户问题，立即给出最终答案
    6. 如果尝试 3 次仍无法完成任务，告知用户遇到困难

    你可以使用以下工具：
    {tools}

    记住：宁可多调用一次工具确认信息，也不要基于猜测行动。
    """;
```

除工作原则外，很多场景还需要给模型**显式的推理格式约定**——用 `Thought / Action / Action Input / Observation / Final Answer` 五段骨架约束每一轮的输出形态。需要解析中间推理步骤、或对接不支持原生 tool calling 的对话端点时，这个格式骨架尤其有用：

```java
// Spring AI 2.0.0 — 显式推理格式的 ReAct System Prompt（可与上方工作原则模板叠加使用）
String reactFormatPrompt = """
    你是一个智能助手。面对问题，请按以下格式推理：

    Thought: 分析当前情况，决定下一步
    Action: 调用工具的名称
    Action Input: 工具的输入参数（JSON 格式）
    Observation: 工具返回的结果

    （可以重复多次 Thought-Action-Observation）

    Final Answer: 最终给用户的回答

    规则：
    - 每次只执行一个 Action
    - 必须基于 Observation 推理
    - 不确定时优先调用工具验证
    """;
```

### 4.2 场景化 Prompt

| 场景 | Prompt 关键指令 | 效果 |
|------|----------------|------|
| **客服** | "先查用户订单，再根据订单状态决定操作" | 避免盲目回答 |
| **数据分析** | "先查表结构，再写 SQL，最后分析结果" | 步骤有序 |
| **代码生成** | "先理解需求，再查相关 API 文档，最后生成代码" | 减少幻觉 |
| **运维** | "先诊断问题，再执行修复，最后验证" | 安全可靠 |


## 5. ReAct 的循环深度与成本控制

### 5.1 每一轮循环都是一次 LLM 调用

ReAct 循环的每一步都意味着一次完整的 LLM API 调用（包含完整的上下文历史）。这意味着：

| 轮次 | LLM 调用 | 本轮输入 Token（示意） | 为什么变多 |
|------|----------|----------------------|-----------|
| 第 1 轮 | 1 次 | ~2000 | 初始任务 + 工具定义 |
| 第 2 轮 | 1 次 | ~3000 | 加上第 1 轮的 Thought/Action/Observation |
| 第 3 轮 | 1 次 | ~4000 | 加上前两轮全部历史 |
| 第 4 轮 | 1 次 | ~5000 | 加上前三轮全部历史 |

N 轮 ReAct 循环 = N 次 LLM 调用，且 Token 消耗随轮数线性增长（每轮都包含之前所有历史）。

### 5.2 成本优化策略

| 策略 | 做法 | 效果 |
|------|------|------|
| **限制最大步数** | 系统提示约定尝试上限 + 自定义守卫 Advisor（§3.5） | 防止无限循环 |
| **上下文压缩** | 每轮只保留 Thought 摘要，不保留完整工具返回 | 减少 Token 消耗 |
| **提前退出** | Prompt 中指示"信息足够时立即回答" | 减少不必要的循环 |
| **批量化工具** | 一个工具返回多个结果，减少调用轮次 | 减少 API 调用 |

> **想深入？→ [教程 15-架构师进阶/00-上下文工程]**：Token 预算管理、上下文窗口压缩技术。


## 6. ReAct vs Plan-and-Execute：如何选型

ReAct 不是唯一的 Agent 推理模式。Plan-and-Execute（先规划再执行）是另一个主流模式。这一节对比两者，帮你在实际项目中做出正确选型。

### 6.1 两种模式的核心差异

两种模式的时间线形状不同：ReAct 是"边想边做"——每一步的 Thought 都依赖上一步的 Observation，路径要到运行时才长出来；Plan-and-Execute 是"先出图纸再施工"——计划在开工前就完整列出，执行阶段只按图施工。逐项差异见 §6.2 的对比表。

### 6.2 详细对比

| 维度 | ReAct | Plan-and-Execute |
|------|-------|------------------|
| **决策时机** | 每一步都决策 | 先全局规划，再逐步执行 |
| **适应性** | 高——每步根据 Observation 调整 | 低——计划一旦确定，中途不轻易改 |
| **LLM 调用次数** | 不确定（3-10+ 次） | 确定（计划1次 + 每步1次） |
| **Token 消耗** | 较高（每轮携带全部历史） | 较低（每步独立执行） |
| **任务可追踪** | 低——无法预知路径 | 高——有完整计划 |
| **适合任务** | 探索性、不确定性高 | 步骤明确、可预知 |
| **失败恢复** | 自然适应——下一步自动调整 | 需要重新规划 |

### 6.3 选型决策树

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["任务来了"] --> Q1{"任务步骤<br/>是否可预知？"}
    Q1 -->|"是，步骤清晰"| Q2{"步骤之间<br/>是否强依赖？"}
    Q1 -->|"否，需要探索"| REACT["✅ 选 ReAct"]
    Q2 -->|"是，有先后顺序"| Q3{"是否需要根据<br/>中间结果调整？"}
    Q2 -->|"否，可并行"| PARALLEL["✅ Plan-and-Execute<br/>+ 并行执行"]
    Q3 -->|"是"| REACT
    Q3 -->|"否"| PLAN["✅ Plan-and-Execute"]

    style REACT fill:#e3f2fd
    style PLAN fill:#fff9c4
    style PARALLEL fill:#c8e6c9
```

### 6.4 实际场景对照

| 场景 | 推荐模式 | 理由 |
|------|---------|------|
| 智能客服（用户问题千变万化） | ReAct | 需要根据用户回答动态调整 |
| 数据 ETL 流水线 | Plan-and-Execute | 步骤固定：抽取→转换→加载 |
| 代码 Bug 诊断 | ReAct | 需要探索：看日志→查代码→假设→验证 |
| 报表生成（固定模板） | Plan-and-Execute | 步骤清晰：查数据→填模板→导出 |
| 旅行规划（多约束优化） | ReAct | 航班、酒店、景点互相影响，需要动态调整 |
| CI/CD 部署流水线 | Plan-and-Execute | 步骤确定：构建→测试→部署→验证 |

> → [教程 00-Agent基础与核心/08-Plan-and-Execute模式 模式]：Plan-and-Execute 的完整实现和任务分解策略。


## 7. 完整示例：ReAct 智能客服 Agent

```java
// Spring AI 2.0.0 — 完整的 ReAct 客服 Agent
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ReActAgentConfig {

    @Bean
    ChatClient customerServiceAgent(
            ChatClient.Builder builder,
            CustomerServiceTools tools,
            VectorStore vectorStore
    ) {
        return builder
                .defaultSystem("""
                    你是企业级智能客服。面对用户问题，按以下策略工作：

                    1. 判断问题类型：
                       - 订单问题 → 先查订单
                       - 产品咨询 → 先搜产品
                       - 售后投诉 → 先查订单，再搜FAQ，最后创建工单

                    2. 执行策略（每步只做一件事）：
                       - 先获取信息（查订单/搜产品/搜FAQ）
                       - 分析信息，判断需要什么操作
                       - 执行操作（创建工单/推荐产品/回答问题）

                    3. 原则：
                       - 信息不足时主动追问用户
                       - 涉及退款/换货等敏感操作，先确认用户身份
                       - 如果工具返回错误，换一种方式重试
                       - 最多尝试5次，超过则转人工

                    始终用礼貌、专业的语气回复。
                    """)
                .defaultTools(tools)
                .defaultAdvisors(
                        // RAG：自动检索知识库
                        QuestionAnswerAdvisor.builder(vectorStore)
                                .searchRequest(SearchRequest.builder()
                                        .topK(3)
                                        .similarityThreshold(0.7)
                                        .build())
                                .build()
                )
                .build();
    }
}
```
> **需在 pom.xml 中添加依赖**（`QuestionAnswerAdvisor` 所在模块）：2.0.0 起模块名从 `spring-ai-advisors-vector-store` 改为 `spring-ai-vector-store-advisor`（老坐标已不存在）——版本走 `spring-ai-bom`，不写 `<version>`：
>
> ```xml
> <dependency>
>     <groupId>org.springframework.ai</groupId>
>     <artifactId>spring-ai-vector-store-advisor</artifactId>
> </dependency>
> ```

```java
// Spring AI 2.0.0 — 客服工具集
@Component
public class CustomerServiceTools {

    private final OrderService orderService;
    private final TicketService ticketService;
    private final ProductService productService;

    // 构造器注入...

    @Tool(description = "根据订单号查询订单详情，包括商品、金额、物流状态")
    public OrderDetail queryOrder(@ToolParam(description = "订单号") String orderId) {
        return orderService.queryDetail(orderId);
    }

    @Tool(description = "为指定订单创建售后工单（退款/换货/维修/投诉）")
    public Ticket createTicket(
            @ToolParam(description = "订单号") String orderId,
            @ToolParam(description = "工单类型：退款/换货/维修/投诉") String type,
            @ToolParam(description = "问题描述") String description
    ) {
        String idempotentKey = orderId + ":" + type + ":" + description.hashCode();
        return ticketService.create(orderId, type, description, idempotentKey);
    }

    @Tool(description = "根据关键词搜索产品，返回价格、规格、库存")
    public List<ProductInfo> searchProduct(@ToolParam(description = "搜索关键词") String keyword) {
        return productService.search(keyword);
    }
}
```

```java
// Spring AI 2.0.0 — 使用 ReAct 客服 Agent
@RestController
public class CustomerServiceController {

    private final ChatClient agent;

    public CustomerServiceController(ChatClient agent) {
        this.agent = agent;
    }

    @PostMapping("/chat")
    public String chat(@RequestBody ChatRequest request) {
        return agent.prompt()
                .user(request.message())
                .call()
                .content();
    }
}
```

当用户发送 "我的订单 ORD-123456 收到了但商品有破损，我要换货" 时，Agent 会自动执行：

1. **Thought**: 用户要换货，需要先查订单确认 → **Action**: `queryOrder("ORD-123456")`
2. **Observation**: 订单信息返回，确认订单存在且状态为"已签收"
3. **Thought**: 订单有效，创建换货工单 → **Action**: `createTicket("ORD-123456", "换货", "商品破损")`
4. **Observation**: 工单创建成功，返回工单号
5. **Final Answer**: "已为您创建换货工单，工单号 TK-20260813-001..."

整个过程用户只需发送一条消息，Agent 自主完成所有步骤。


## 8. ReAct 的常见陷阱与解决方案

### 8.1 循环振荡

**问题**：LLM 在两个工具之间反复跳转，如：查订单 → 搜产品 → 查订单 → 搜产品...

**原因**：Prompt 不够明确，LLM 不知道何时停止。

**解决**：
```java
// 在 System Prompt 中明确禁止重复
.defaultSystem("""
    ...
    禁止行为：
    - 不要用相同参数重复调用同一个工具
    - 如果工具返回的信息已足够回答问题，立即给出最终答案
    - 如果连续两次工具调用都没有获得新信息，直接基于已知信息回答
    """)
```

### 8.2 过度调用

**问题**：LLM 对简单问题也反复调用工具验证，浪费 Token。

**解决**：
```java
// 引导 LLM 在简单问题上直接回答
.defaultSystem("""
    ...
    如果你的知识足以回答用户问题，直接回答，不需要调用工具。
    只在面对以下情况时才调用工具：
    1. 需要实时数据（订单状态、库存、天气）
    2. 需要执行操作（创建工单、发送通知）
    3. 需要访问私有数据（用户信息、公司数据）
    """)
```

### 8.3 工具选择错误

**问题**：LLM 在多个功能相似的工具中选错。

**解决**：优化工具的 `description`，明确区分适用场景。详见 → [教程 00-Agent基础与核心/03-工具调用]。

### 8.4 新手第一坑：工具描述写不清，模型干脆不调用

**问题**：工具明明注册成功了，模型却从不调用它——要么直接凭"常识"编一个答案，要么回复"抱歉，我无法查询该信息"。

**原因**：模型决定"调不调用、调用哪个工具"时，**唯一能看到的依据是工具名 + `description` + 参数 Schema**——它看不到方法体、看不到 JavaDoc、更看不到你的业务代码。`description` 就像超市货架上的标签：顾客（模型）不拆包装（不看方法实现），只凭标签决定拿不拿这件商品；标签只写"食品"两个字，顾客就永远不知道什么时候该拿它。

**自测判据**：把你的 `description` 单独抄到一张纸上，假装自己是个完全没见过代码的读者，问一句"**什么任务该用这个工具？**"——如果这句话回答不了，模型也回答不了。

**一句话修复**：`description` 别写"这个方法是干什么的"，改写三要素——"**什么时候用 + 参数从哪来 + 返回什么**"：

```java
// Spring AI 2.0.0 — 同一个工具的两种 description（类骨架从简），模型行为天差地别
public class CrmTools {

    private final CrmService crmService;   // 省略构造器注入

    // ❌ 反面：只复述了方法名，模型无从判断"什么任务该找它"——最常见结局是被直接跳过
    @Tool(description = "查询客户信息")
    public CustomerInfo getCustomer(
            @ToolParam(description = "id") String id) {
        return crmService.findCustomer(id);
    }

    // ✅ 正面：三要素齐了——什么时候用（提到客户编号问信息）、参数从哪来（形如 C-10086、从用户消息提取）、
    //    返回什么（姓名/等级/归属销售）；再补一句"查不到返回 null"，
    //    模型据此能决定下一步（换关键词重查/告知用户），而不是拿着空结果发呆
    @Tool(description = "根据客户编号查询客户的姓名、等级与归属销售；当用户提到客户编号（形如 C-10086）并询问该客户信息时使用；客户不存在时返回 null")
    public CustomerInfo getCustomer(
            @ToolParam(description = "客户编号，形如 C-10086，从用户消息中提取") String id) {
        return crmService.findCustomer(id);
    }
}
```

顺带一提：**多个功能相似的工具互相"抢戏"选错**是它的近亲问题——那类问题的处理思路（用 description 划分各自的适用边界）见 §8.3。

### 8.5 新手第二坑：参数 Schema 与实际不匹配，模型开始"编参数"

**问题**：模型调用了工具，但参数是它"编"出来的——日期格式对不上接口要求、订单号位数不对、该传"退款/换货/维修/投诉"四选一却传来一句"我想退款行不行"。

**原因**：模型构造参数时只能依据 `@ToolParam` 的 `description` 和参数类型。description 没写格式约定时，它会按训练数据里最常见的格式**猜**——像第一次帮你订票的实习生，你只告诉他字段叫"车次号"，他就按自己见过的样子填一个 "G101"；把"形如 G1"写在便利贴上，他才填得对。猜错轻则查无结果，重则接口直接报错，而且工具照常执行、错误照常回喂，每一轮都在白烧 Token。

**怎么修**（按参数形态三选一）：

| 参数形态 | 修法 | 本文已有范例 |
|---------|------|-------------|
| 有固定格式（日期、编号） | description 给格式示例（"形如 G1"、"yyyy-MM-dd"） | §3.2 `bookTicket` 的"车次号，如 G1、G3" |
| 取值有限（枚举语义） | 把全部合法取值列进 description | §7 `createTicket` 的"工单类型：退款/换货/维修/投诉" |
| 格式复杂、一句话说不清 | 收窄参数：让模型传原始文本，格式解析交给工具内部代码做 | — |

第三条最容易被忽略：**别让模型做精确格式转换**。它擅长的是语义提取（从"下周三下午"里识别出时间意图），不擅长的是精确换算（把"下周三"折算成具体日期）——换算交给工具里的 Java 代码，模型只负责把"下周三"原样递进来。

### 8.6 新手第三坑：工具返回大 JSON，几轮循环灌爆上下文

**问题**：前两三轮一切正常，第四五轮开始响应明显变慢、账单变贵，最后直接报 context length exceeded（上下文超限）。

**原因**：回到 §5.1——ReAct 每一轮都携带**全部历史**再调一次 LLM。工具返回的大 JSON（全量列表、全字段大对象）一旦进入消息历史，就**永久留在里面**，后续每一轮都重复计费。上下文像一个背包：模型每轮都要背着全部历史走完全程，往包里塞 500 条 JSON，等于让它后面每一轮都背着这 500 条爬山，还得为每一斤付运费。

**截断意识**：工具返回是给**模型**看的，不是给前端看的——模型只需要"做出下一步决策所需的最小信息"，所以在工具内部就裁剪：

```java
// Spring AI 2.0.0 — 工具返回前先裁剪：模型只需要"总数 + 前 5 条摘要"，不需要全量几百条
@Tool(description = "按城市统计今日异常订单，返回订单总数与最严重的前 5 条摘要")
public AbnormalOrderSummary summarizeAbnormalOrders(
        @ToolParam(description = "城市名，如 北京") String city) {
    List<Order> all = orderService.findAbnormal(city);          // 原始结果可能有几百条
    return new AbnormalOrderSummary(                             // record，两个字段——只回喂决策所需的最小信息
            all.size(),                                          // 总数：模型判断"问题多严重"用
            all.stream().limit(5).map(this::toBrief).toList());  // 前 5 条摘要：id/金额/状态，够模型继续推理即可
}
```

更系统的"输出截断判据"（什么该截、截到多少、怎么留尾部提示）→ [教程 22-前沿专题/11-CodeAct与代码执行环境]；上下文预算的整体管理 → §5.2 已锚定的 [教程 15-架构师进阶/00-上下文工程]。


## 9. 适用场景与不适用场景

### 适用场景

- 智能客服（用户问题多变，需要动态调整策略）
- 代码 Bug 诊断（需要探索性推理：看日志→查代码→验证假设）
- 多源数据查询（先查A系统，根据A的结果决定查B还是C）
- 复杂决策（多约束优化，需要逐步收集信息后综合判断）
- 故障排查（运维场景：诊断→修复→验证的循环）

### 不适用场景

- 步骤完全确定的流水线任务（用 Plan-and-Execute 或普通编排更合适）
- 对延迟敏感的实时响应（每轮循环都是一次 LLM 调用，累积延迟高）
- 简单的一问一答（不需要工具调用，直接对话即可）
- 对 Token 成本极度敏感（ReAct 的多轮调用消耗大）
- 任务逻辑可以用代码硬编码的（不需要 LLM 推理，直接编程实现）

### 学完本篇，去哪里深化：下钻地图

本篇是全体系 ReAct 的基础正本——到这里，"Thought-Action-Observation 循环 + Spring AI 的工具调用循环实现"已经完整。下面这些"深水区"各有专门一篇，**遇到对应需求时再下去**，不必现在就啃：

| 什么时候需要去 | 去哪 | 一句话预告 |
|--------------|------|-----------|
| 想钻进"框架执行一次工具调用"的内部管线——异常谁处理、重试谁负责、返回值怎么变成文本 | [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager] | 本篇讲的是"循环"这一层，`ToolCallingManager` 是循环里每一跳的执行引擎 |
| 发现"一个工具一个方法"太碎，想让模型写一段代码一次性表达多步逻辑 | [教程 22-前沿专题/11-CodeAct与代码执行环境] | CodeAct 把 Action 从"调一个函数"升级为"执行一段代码" |
| 任务跑到一半才发现需要新能力，想让 Agent 自己给自己造工具 | [教程 22-前沿专题/13-工具创造与技能自组织] | 工具创造：工具清单从"静态注册"进化为"按需生长" |
| 任务的步骤可预知，§6 的选型决策树落在了 Plan-and-Execute 一侧 | [教程 00-Agent基础与核心/08-Plan-and-Execute模式]（即下一篇） | 从选型对比进入完整实现：规划 Prompt、任务分解、计划执行器 |
| 循环里出现了"这一步有风险，得先经人批准再执行"的需求 | [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] | HITL 的挂点就在工具执行前后——本篇 §7 客服的"换货先确认身份"是它的雏形 |


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **ReAct** | LLM 交替进行推理和行动，通过 Thought-Action-Observation 循环完成任务 |
| **Thought** | LLM 的显式推理过程——分析当前状态，决定下一步 |
| **Action** | LLM 选择工具并指定参数，框架负责执行 |
| **Observation** | 工具执行结果反馈给 LLM，影响下一轮推理 |
| **ToolCallingAdvisor** | Spring AI 2.0 内置的 ReAct 实现——自动执行工具调用循环 |
| **循环终止** | LLM 输出 Final Answer / 达到最大步数 / Token 超限 |
| **成本控制** | 限制最大步数（§3.4/§3.5）、优化 Prompt 减少不必要循环、批量化工具调用 |
| **vs Plan-and-Execute** | ReAct 适合探索性任务，Plan-and-Execute 适合可预知的线性任务 |

### 合上书自测

1. `@Tool` 注解一共有几个属性？`returnDirect()` 设为 `true` 对 ReAct 循环意味着什么？
2. `@ToolParam` 有哪两个属性？哪个控制"这个参数是否必填"，默认值是什么？
3. `spring.ai.chat.client.tool-calling.enabled` 不配置时的默认值是什么？这解释了为什么"不挂任何 Advisor 也有 ReAct 循环"——为什么？
4. 为什么 2.0.0 没有硬性限制工具循环轮次的配置键？三种替代限制手段分别是什么？
5. `ChatClientRequest` 的步数计数为什么必须放 `context()` 而不能用 ThreadLocal？`context(String, Object)` 这个方法在哪个类上？
6. 自定义 `CallAdvisor` 必须实现哪三个方法？各自来自哪个接口？
7. 模型从不调用你注册的工具，你第一件事该检查什么？判断 description 是否合格的"土办法"是哪一句？
8. 工具参数取值有限（如工单类型四选一）时，`@ToolParam` 的 `description` 该怎么写？为什么"下周三 → 具体日期"这类换算不该交给模型做？
9. 工具返回 500 条记录的全量 JSON，对 ReAct 循环意味着什么？应该在工具内部先做什么？

**下一篇**：[08-Plan-and-Execute 模式](08-Plan-and-Execute模式.md) — 先规划再执行，适合步骤明确的复杂任务。


> → [教程 00-Agent基础与核心/03-工具调用]：@Tool 注解、工具注册、ToolCallingAdvisor 的完整机制。
> → [教程 03-WebFlux与响应式编程/03-Sinks详解 链与拦截器]：Advisor 链的 order 机制、自定义 Advisor 的详细实现。
> 想深入？→ [教程 01-LLM基础与Prompt工程/00-Transformer架构]（ReAct 原论文: arxiv.org/abs/2210.03629）：ReAct 原论文的完整解读。
> 遇到阻塞？→ [教程 15-架构师进阶/00-上下文工程]：Token 预算管理，控制 ReAct 循环的上下文增长。
