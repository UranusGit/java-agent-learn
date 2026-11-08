# ChatClient 与对话模型

> **定位**：深入 ChatClient API 的每个细节——Prompt 构建、System/User Message、模板变量、同步/流式调用、结构化输出。读完这篇，你能熟练使用 ChatClient 完成任何对话交互。
>
> **读者画像**：已经搭建了 Spring AI 项目，需要深入理解 ChatClient API 的开发者。
>
> **前置阅读**：[01-Spring AI 框架入门](01-Spring-AI框架入门.md)。


## 1. Prompt 的本质

在深入 ChatClient 之前，先搞清楚 Prompt 到底是什么。

LLM 的 API 接收的不是"一段字符串"，而是一组**带角色的消息**。每条消息有一个角色（role）。

一个 Prompt 就是按顺序排列的消息序列。拿一次带工具的对话做样例，它实际发出去的是这样一串：

1. **System**：你是客服助手（定义人格与规则）
2. **User**：你好
3. **Assistant**：你好！有什么可以帮你的？
4. **User**：北京天气？
5. **Tool**：25°C，晴（工具执行结果）
6. **Assistant**：北京现在 25°C，晴天

每条消息都带角色标签，LLM 靠角色区分"谁在说话"——这也是它区别于"一段普通字符串"的地方。

| 角色 | 作用 | 在 ChatClient 中设置 |
|------|------|---------------------|
| **system** | 全局指令，告诉 LLM"你是谁、该怎么做" | `.system()` / `.defaultSystem()` |
| **user** | 用户的提问 | `.user()` |
| **assistant** | LLM 之前的回复（多轮对话历史） | 由 Memory Advisor 自动注入 |
| **tool** | 工具执行结果 | 由 ToolCallingAdvisor 自动注入 |

### 1.1 为什么需要 ChatClient：直接调 ChatModel 的代价

Prompt 是"带角色的消息序列"——这句话本身就解释了为什么需要一层 `ChatClient`。`ChatModel` 是模型适配器，只负责"把 Prompt 发出去、把 ChatResponse 收回来"；而真实业务每次调用前要做的一堆事（拼 system、塞历史、挂工具、解析结构化输出），如果都写在调用点，会变成这样：

```mermaid
sequenceDiagram
    autonumber
    participant C as 业务代码
    participant M as ChatModel
    participant API as LLM API

    C->>C: new SystemMessage(...) + 手工拼历史 List<Message>
    C->>C: 自己裁剪窗口、自己维护会话 Map
    C->>C: 把工具注解反射成 ToolCallback，自己解析 tool_call
    C->>M: call(new Prompt(messages))
    M->>API: HTTPS POST /chat/completions
    API-->>M: 响应 JSON
    M-->>C: ChatResponse
    C->>C: 手动取正文 / 手动反序列化成对象
    Note over C: 换一个调用场景，<br/>上面每一行都要再写一遍
```

换成 `ChatClient`，同样的事变成一条声明式调用链：

```mermaid
sequenceDiagram
    autonumber
    participant C as 业务代码
    participant CC as ChatClient
    participant M as ChatModel
    participant API as LLM API

    C->>CC: prompt().system(...).user(...).tools(...).advisors(...)
    CC->>CC: 组装 Prompt、挂 Advisor、把工具转成定义
    CC->>M: 调用链末端统一走 ChatModel
    M->>API: HTTPS POST /chat/completions
    API-->>M: 响应 JSON
    M-->>CC: ChatResponse
    CC-->>C: .content() / .entity(...) 直接拿到想要的结果
```

读图要点：

- 两张图的**底部完全相同**——`ChatModel` 和 HTTP 请求没有变。变的只是"调用前的胶水"从业务代码挪进了 `ChatClient`：一处装配、所有调用复用。
- `ChatClient` 同时是**增强能力的挂载点**——记忆、RAG、日志都是 Advisor（§6.3 与后文各篇），没有这一层，每次调用都得在调用点手动拼一遍。
- 换句话说：`ChatModel` 管"和模型说话"，`ChatClient` 管"怎么组织这一句话"。初学者只需先记住这条分工，后文所有 API 都落在这两层之一。

一问自查：`ChatClient` 和 `ChatModel` 各负责链路里的哪一段？它们的交界点在哪一行调用上？（答：ChatClient 负责调用前的组包与增强，ChatModel 负责收发；交界点是链末端那次 `chatModel.call(prompt)`。）


## 2. ChatClient 创建方式

### 2.1 自动配置注入（推荐）

```java
@RestController
public class MyController {

    private final ChatClient chatClient;

    // 注入 ChatClient.Builder（prototype 作用域）
    public MyController(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }
}
```

`ChatClient.Builder` 是 Spring Boot 自动配置的 Bean，会自动接入可观测性和自定义器。

### 2.2 带默认配置创建

```java
@Configuration
public class ChatClientConfig {

    @Bean
    ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是一个专业的 Java 架构师助手，回答简洁准确。")
                .defaultOptions(OpenAiChatOptions.builder()
                        .temperature(0.3)  // 低温度=更确定
                        .maxTokens(2000))   // Spring AI 2.0.0：defaultOptions 直接收 Builder（不带 .build()）
                .build();
    }
}
```

**规格卡 · `defaultSystem` / `defaultOptions`**（javap 实证，spring-ai-client-chat-2.0.0 / spring-ai-openai-2.0.0）。这张表回答"这两个配置方法各有几种写法、模型选项能调哪些"：

`defaultSystem(...)` 共 4 个重载（调用期的 `system(...)` 与之同构，见 §3.1）：

| 重载 | 适用场景 |
|------|----------|
| `defaultSystem(String)` | 直接给文本，最常用 |
| `defaultSystem(Resource)` | 从 classpath/文件加载模板（§7.1 外部化 Prompt 即此形态） |
| `defaultSystem(Resource, Charset)` | 加载时指定字符编码 |
| `defaultSystem(Consumer<PromptSystemSpec>)` | Lambda 内 `text(...)` + `param(...)` 组合（§3.2 形态） |

`defaultOptions(ChatOptions.Builder)` 收的是 **Builder**——这是 2.0.0 与 1.x 的签名差异（1.x 收成品对象）。`OpenAiChatOptions.Builder` 常用 setter（标"通用"的继承自 `ChatOptions.Builder`，全模型可移植；其余为 OpenAI 专有）：

| setter | 参数类型 | 归属 | 作用 |
|--------|----------|------|------|
| `model(String)` | String | 通用 | 覆盖模型名（如切 `deepseek-reasoner`） |
| `temperature(Double)` | Double | 通用 | 采样温度 |
| `topP(Double)` | Double | 通用 | 核采样阈值 |
| `maxTokens(Integer)` | Integer | OpenAI | 最大输出 Token |
| `stop(List<String>)` | List | OpenAI | 停止序列 |
| `seed(Integer)` | Integer | OpenAI | 随机种子（追求可复现时用） |

设置了 `defaultSystem` 后，后续每次调用只需提供 user 消息：

```java
// 不需要每次重复 system 消息
String answer = chatClient.prompt()
        .user("什么是响应式编程？")
        .call()
        .content();
```

### 2.3 多 ChatClient 实例

不同场景用不同的系统提示和模型配置：

```java
@Configuration
public class MultiChatClientConfig {

    @Bean
    @Primary
    ChatClient generalClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是一个通用助手")
                .build();
    }

    @Bean
    ChatClient codeReviewClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是一个严格的代码审查专家，逐行检查代码问题")
                .defaultOptions(OpenAiChatOptions.builder()
                        .temperature(0.0)  // 代码审查需要确定性
                        )
                .build();
    }
}
```

> **注意**：当需要完全不同的 `ChatModel`（如一个 OpenAI、一个 Anthropic）时，必须使用 `ChatClientBuilderConfigurer` 来保留可观测性。详见 [Spring AI ChatClient 文档](https://docs.spring.io/spring-ai/reference/api/chatclient.html)。


## 3. System Message：定义 Agent 人格

System Message 是 Prompt 中最重要的部分——它定义了 Agent 的"人格"、行为规则、输出格式。

### 3.1 基本用法

```java
// 方式一：构建时设置默认值
ChatClient client = ChatClient.builder(chatModel)
        .defaultSystem("你是客服助手，只回答产品相关问题，不回答无关问题")
        .build();

// 方式二：每次调用时覆盖
String answer = chatClient.prompt()
        .system("你现在是一个严厉的代码审查官")
        .user("帮我看看这段代码")
        .call()
        .content();
```

同一句用户输入，换一条 System Message，回答方向完全不同：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant C1 as 客服 ChatClient
    participant C2 as 审查 ChatClient
    participant L as LLM

    U->>C1: 这段代码怎么样？
    C1->>L: System：你是客服助手，只答产品问题
    L-->>C1: 把话题引导回产品
    U->>C2: 这段代码怎么样？
    C2->>L: System：你是严格的代码审查官
    L-->>C2: 逐行指出问题
```

这张图回答"System Message 的作用是什么"：它不改变模型能力，只改变模型"以什么身份、按什么规则"回答；同一句输入，两条 System Message 得到两种完全不同的回复。

**规格卡 · `system(...)` / `user(...)` 的重载**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"给一次调用设置 system/user 消息共有几种写法"——`ChatClientRequestSpec` 上的 `system`/`user` 各 4 个重载，且与 Builder 上的 `defaultSystem`/`defaultUser` 完全同构（一个设默认、一个每次覆盖）：

| 重载 | 适用场景 |
|------|----------|
| `(String)` | 纯文本，最常用 |
| `(Resource)` | 从文件/classpath 加载模板 |
| `(Resource, Charset)` | 加载时指定编码 |
| `(Consumer<PromptSystemSpec>)` / `(Consumer<PromptUserSpec>)` | Lambda 内组合模板文本与变量（§3.2 / §4.2 形态） |

### 3.2 带参数的 System Message

```java
// 配置时定义模板
@Bean
ChatClient chatClient(ChatClient.Builder builder) {
    return builder
            .defaultSystem("你是{company}的{role}，回答风格{style}")
            .build();
}

// 运行时填充参数
String answer = chatClient.prompt()
        .system(s -> s
                .param("company", "阿里巴巴")
                .param("role", "高级架构师")
                .param("style", "严谨专业"))
        .user("微服务怎么拆分")
        .call()
        .content();
```

**规格卡 · `PromptSystemSpec`**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"上面 Lambda 里的 `s` 还能调哪些方法"：

| 方法 | 参数 | 作用 |
|------|------|------|
| `text(...)` | `String` / `Resource` / `Resource, Charset` | 设置模板文本（三种重载） |
| `param(String, Object)` | 变量名、值 | 填充单个模板变量 |
| `params(Map<String, Object>)` | 变量表 | 一次填充多个变量 |
| `metadata(String, Object)` / `metadata(Map)` | 元数据 | 附加元数据（不进 Prompt 文本） |

注意 `PromptSystemSpec` **没有** `media(...)`——多模态附件只在 `PromptUserSpec` 上（§4.2 的对比表）。

### 3.3 System Message 最佳实践

**✅ 好的 System Message**：

```
你是一个专业的客服助手，遵循以下规则：
1. 只回答与公司产品相关的问题
2. 如果用户问无关问题，礼貌引导回产品话题
3. 不确定的信息要明确告知用户"我需要确认"
4. 回答使用中文，语气友好专业
5. 如果需要查询订单，引导用户提供订单号
```

**❌ 坏的 System Message**：

```
你是一个助手。
```

区别在于：好的 System Message 包含**明确的行为规则和边界约束**，不只是"你是什么角色"。

> **想深入？→ [教程 01-LLM基础与Prompt工程/03-Prompt设计模式.md]**：Few-shot、CoT、Self-consistency 等 Prompt 设计模式。


## 4. User Message：用户输入与模板

### 4.1 简单文本

```java
String answer = chatClient.prompt()
        .user("什么是 Java 21 的虚拟线程？")
        .call()
        .content();
```

### 4.2 带变量的模板

Spring AI 使用 StringTemplate 作为默认模板引擎，变量用 `{变量名}` 标记：

```java
String answer = chatClient.prompt()
        .user(u -> u
                .text("解释 {concept} 在 {context} 中的应用")
                .param("concept", "响应式编程")
                .param("context", "AI Agent 开发"))
        .call()
        .content();
```

**规格卡 · `PromptUserSpec` 与 `PromptSystemSpec` 的差异**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"user 侧的 `u` 比 system 侧的 `s` 多什么"——文本/变量/元数据方法完全一致，user 侧独有多模态附件：

| 方法 | System 侧 | User 侧 | 说明 |
|------|-----------|---------|------|
| `text(...)` / `param(...)` / `params(...)` / `metadata(...)` | 有 | 有 | 语义一致 |
| `media(MimeType, URL)` | 无 | 有 | 按 URL 附加图片/音频 |
| `media(MimeType, Resource)` | 无 | 有 | 按 classpath/文件附加 |
| `media(Media...)` | 无 | 有 | 直接给 `Media` 对象 |

### 4.3 处理 JSON 内容

当 Prompt 中需要包含 JSON 数据时，`{}` 语法会和 JSON 的花括号冲突。解决方案是自定义分隔符：

```java
String json = "{\"name\":\"张三\",\"age\":25}";

String answer = chatClient.prompt()
        .user(u -> u
                .text("分析这个用户数据： <data>")
                .param("data", json))
        .templateRenderer(StTemplateRenderer.builder()
                .startDelimiterToken('<')
                .endDelimiterToken('>')
                .build())
        .call()
        .content();
```

**规格卡 · `StTemplateRenderer.Builder`**（javap 实证，spring-ai-template-st-2.0.0）。这张表回答"换分隔符之外还能配什么、各方法默认值是什么"：

| 方法 | 参数类型 | 默认值 | 作用 |
|------|----------|--------|------|
| `startDelimiterToken(char)` | char | `'{'` | 模板变量起始分隔符（含 JSON 时换 `'<` 外的其他字符） |
| `endDelimiterToken(char)` | char | `'}'` | 模板变量结束分隔符 |
| `validationMode(ValidationMode)` | 枚举 | `THROW` | 变量未填充时的行为：`THROW` 抛异常（尽早暴露漏传参数） |
| `validateStFunctions()` | — | `false` | 校验 StringTemplate 函数调用合法性 |

> 上面示例用 `<` `>` 做分隔符后，`.param("data", json)` 的 JSON 里的 `{}` 不再被当作模板变量——这就是"换分隔符"要解决的问题。


## 5. 同步调用 vs 流式调用

### 5.1 同步调用（`call()`）

```java
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.Usage;

// 等待 LLM 完整回复后返回
String content = chatClient.prompt()
        .user("写一个冒泡排序")
        .call()
        .content();

// 获取完整的 ChatResponse（含 metadata）
ChatResponse response = chatClient.prompt()
        .user("写一个冒泡排序")
        .call()
        .chatResponse();

// 从 metadata 中提取 Token 使用量
// javap 实证：Usage 真实方法为 getPromptTokens()/getCompletionTokens()/getTotalTokens()
Usage usage = response.getMetadata().getUsage();
System.out.println("输入 Token: " + usage.getPromptTokens());
System.out.println("输出 Token: " + usage.getCompletionTokens());
```

**规格卡 · `call()` 的取值出口 `CallResponseSpec`**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"`.call()` 之后能接什么"：

| 方法 | 返回类型 | 语义与空值情况 |
|------|----------|----------------|
| `content()` | `String` | 只取正文文本；LLM 无返回时可能为 `null` |
| `chatResponse()` | `ChatResponse` | 完整响应（含 `getMetadata()` 的 Usage/finishReason、`getResults()` 多候选） |
| `chatClientResponse()` | `ChatClientResponse` | 最全：含 Advisor 链上下文数据 |
| `entity(Class)` / `entity(Class, Consumer<EntityParamSpec>)` | `T` | 结构化输出映射（§6 详述） |
| `entity(ParameterizedTypeReference<T>)` / `(…, Consumer)` | `T` | 泛型集合目标类型 |
| `entity(StructuredOutputConverter<T>)` / `(…, Consumer)` | `T` | 自定义转换器 |
| `responseEntity(Class)` 等同构 6 重载 | `ResponseEntity<ChatResponse, T>` | 正文对象 + 完整响应一起拿（要 Token 计量又要对象时用） |

`Usage` 还有两个 default 方法 `getCacheReadInputTokens()`/`getCacheWriteInputTokens()`（缓存命中计量，供应商支持时才有值）。

**⚠ 新手第一坑 ①：`.call().content()` 返回的是 `String`，不是 `Mono<String>`**

从 §5.3 的流式示例回头再看 `.call().content()`，初学者很容易把它当成"响应式 API"——不是。规格卡里写得明白：`content()` 返回普通 `String`，整条调用链上没有 `Mono` 也没有 `Flux`。这意味着**调用线程会原地等 LLM 吐完最后一个字**（一次生成十几秒很正常）才往下走。这不是猜测，是源码形态（spring-ai-client-chat-2.0.0 实证）：`.call()` 沿 `advisorChain.nextCall(...)` 走到链末端的 `ChatModelCallAdvisor`，里面就是一行同步的 `this.chatModel.call(prompt)`，全程跑在发起调用的那条线程上。

这在本仓库的 WebFlux 技术栈里是个真坑：WebFlux 用**固定的少数几条事件循环线程**（EventLoop）接待**所有**请求——像一个只有四五个服务员的餐厅，每个服务员同时照看一大片客人。你在 controller 里直接 `.call().content()`，等于让一个服务员守着一锅慢炖汤站十几秒，这条线程上排队的所有其他请求跟着干等。

- 命令行工具、启动脚本、内部低并发场景：直接 `call()` 没问题，它最简单直白。
- WebFlux 服务：要么改用 `stream()`（§5.2，响应式，天然不占线程干等），要么坚持 `call()` 时把它挪出事件循环：`Mono.fromCallable(() -> ...call().content()).subscribeOn(Schedulers.boundedElastic())`。
- 特别提醒：**只包 `Mono.fromCallable` 不加 `subscribeOn` 是不够的**——它只是"先别急着执行"，真正执行时仍落在订阅它的那条线程上，该占事件循环还是占。§6.4 的经典案例正是这个形态，生产落地记得补上 `subscribeOn(boundedElastic())` 这一行。

> **遇到阻塞？→ [教程 03-WebFlux与响应式编程/06-线程模型与调度器]**：EventLoop 与 `Schedulers.boundedElastic()` 的分工细节。

### 5.2 流式调用（`stream()`）

```java
// 流式返回——逐 token 输出
Flux<String> stream = chatClient.prompt()
        .user("写一个冒泡排序")
        .stream()
        .content();

// 流式返回 ChatResponse（含每个 chunk 的 metadata）
Flux<ChatResponse> stream = chatClient.prompt()
        .user("写一个冒泡排序")
        .stream()
        .chatResponse();
```

**规格卡 · `stream()` 的取值出口 `StreamResponseSpec`**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"流式侧能接什么、与同步侧差在哪"：

| 方法 | 返回类型 | 语义 |
|------|----------|------|
| `content()` | `Flux<String>` | 逐 chunk 正文文本，最常用 |
| `chatResponse()` | `Flux<ChatResponse>` | 逐 chunk 完整响应（含每个 chunk 的 metadata） |
| `chatClientResponse()` | `Flux<ChatClientResponse>` | 逐 chunk 含 Advisor 上下文 |

**与 `call()` 侧的关键差异：`StreamResponseSpec` 上没有 `entity(...)`**——结构化输出只支持同步一次性解析；需要"流式展示 + 结构化落库"时，流式渲染给前端、同时聚合完整文本后自行反序列化（见 §6.4 经典案例）。

**⚠ 新手第一坑 ②：`stream()` 与 `call()` 跑的是两条 Advisor 链**

本篇 §6.3 你已经给 client 挂过一次 Advisor（Advisor = 挂在请求/响应路上的"拦截器"，每个 Advisor 都有机会改请求、改响应）。新手最典型的翻车现场：写了一个自定义 Advisor（打日志、改写请求），同步接口上一切正常，一换流式接口就"静默失效"——不报错，就是没效果。

这是机制不是 bug（2.0.0 源码实证）：`.call()` 和 `.stream()` 各自经 `buildAdvisorChain()` 建链，链对象 `DefaultAroundAdvisorChain` 内部维护**两张名单**——构建时用 `instanceof CallAdvisor` / `instanceof StreamAdvisor` 分别过滤收人。同步路径 `nextCall()` 只从 `callAdvisors` 名单取人调 `adviseCall()`；流式路径 `nextStream()` 只从 `streamAdvisors` 名单取人调 `adviseStream()`。**只实现了 `CallAdvisor` 的 Advisor 进不了流式名单**——在 `stream()` 的世界里它根本不存在。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["你挂上的 Advisor 列表<br/>（defaultAdvisors / advisors）"]
    subgraph CH["DefaultAroundAdvisorChain 内部（源码实证）"]
        C["callAdvisors 名单<br/>instanceof CallAdvisor 才收"]
        D["streamAdvisors 名单<br/>instanceof StreamAdvisor 才收"]
    end
    A --> C
    A --> D
    C --> E[".call() 路径<br/>nextCall() 逐站调 adviseCall()"]
    D --> F[".stream() 路径<br/>nextStream() 逐站调 adviseStream()"]
    G["只实现 CallAdvisor 的自定义 Advisor<br/>进不了流式名单，stream() 时静默缺席"]
    D -.-> G
    style G fill:#ffebee
```

让一个 Advisor 两侧都生效，两条正道：① 同时实现 `CallAdvisor` 与 `StreamAdvisor` 两个接口——§6.3 规格卡里 `StructuredOutputValidationAdvisor` 就双实现了（javap 实证：`implements CallAdvisor, StreamAdvisor`），**但双实现 ≠ 两条链都能跑**：它的 `adviseStream` 直接抛 `UnsupportedOperationException`，只能挂 `call()` 链——挂进流式名单与真正支持流式是两回事；② 继承 `BaseAdvisor` 接口，只写一遍 `before(...)`/`after(...)` 逻辑（javap 实证：`BaseAdvisor extends CallAdvisor, StreamAdvisor`，两个 advise 方法是 default 实现，自动把你写的 before/after 套进两条链——这条才是两侧都真正生效）。

> **想深入？→ [教程 05-SpringAI核心机制/09-流式执行链源码解析 §1]**：同步链与流式链分叉点的源码级全景。

### 5.3 流式 + 前端 SSE 对接

```java
@GetMapping(value = "/chat", produces = "text/event-stream")
public Flux<ServerSentEvent<String>> chat(@RequestParam String message) {
    return chatClient.prompt()
            .user(message)
            .stream()
            .content()
            .map(chunk -> ServerSentEvent.<String>builder()
                    .data(chunk)
                    .build());
}
```

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant S as 服务端
    participant L as LLM

    B->>S: GET /chat (SSE)
    S->>L: stream call
    loop 逐 token
        L-->>S: token chunk
        S-->>B: data: token
    end
    S-->>B: [连接关闭]
```

这张图是浏览器、服务端、LLM 三方在流式调用中的分工：服务端只做转发，token 一个一个到浏览器。

> **遇到阻塞？→ [教程 05-SpringAI核心机制/08-SSE流式通信]**：WebFlux SSE 完整实现、断线重连、前端 EventSource 对接。

### 5.4 一次 prompt() 调用的全流程

到这一节，零件已经齐了：`prompt()` 收集参数、`.call()` 执行、`Advisor` 增强、`ChatModel` 发请求。把它们串成一条时间线，问一句很典型的"北京天气怎么样"（挂了工具、挂了记忆）：

```mermaid
sequenceDiagram
    autonumber
    participant U as 业务代码
    participant SPEC as prompt() 请求规格
    participant CC as ChatClient<br/>（Advisor 链）
    participant CM as ChatModel
    participant API as LLM API
    participant T as 工具

    U->>SPEC: prompt().user("北京天气怎么样？")
    U->>SPEC: .system(...) / .tools(...) / .advisors(...)
    U->>CC: .call()
    CC->>CC: 按 CallAdvisor 名单建链，逐个前置处理
    CC->>CM: 链末端：chatModel.call(prompt)
    CM->>API: HTTPS POST /chat/completions
    API-->>CM: tool_call：getWeather("北京")
    CM-->>CC: ChatResponse（含工具调用请求）
    CC->>T: ToolCallingAdvisor 执行 getWeather
    T-->>CC: "北京 25°C 晴"
    CC->>CM: 工具结果回填，再次调用
    CM->>API: HTTPS POST（带工具结果）
    API-->>CM: 最终回答
    CM-->>CC: ChatResponse
    CC-->>U: .content() 取出 String
```

读图四个要点：

- **`.call()` 之前全是"收集参数"**：第 1-2 步只是往请求规格里挂东西，还没有任何网络请求；第 3 步的 `.call()` 才是真正的发令枪。
- **一次提问可能打两次模型**：第 6-13 步是一个完整的工具往返——框架发现 `tool_call` 后自动执行工具、把结果回填、再请求一次。所以"问一句天气"的账单和延迟，要按两次 LLM 调用算（这正是 07 篇 ReAct 的成本来源）。
- **同步与流式的分叉在第 4 步**：`.call()` 建的是 `CallAdvisor` 名单，`.stream()` 建的是 `StreamAdvisor` 名单——只实现 `CallAdvisor` 的自定义 Advisor 在流式路径里不会出现（§5.2 坑②）。
- **`.content()` / `.entity(...)` 只是终点站的取货口**：链本身跑完才轮到它们，取到什么形态由第 3 步选 `call()` 还是 `stream()` 决定。

一问自查：如果第 6 步 LLM 直接返回文本、不调工具，整条链会少掉哪几步？（答：第 7-13 步整个工具往返都不发生，一次 LLM 调用就结束。）


## 5.5 调用的失效模式与错误处理（企业级必修）

demo 示例从不告诉你 LLM 调用会怎么坏。生产里 ChatClient 的失效有五类，处置各不相同：

| 失效 | 表现 | 处置 |
|------|------|------|
| 限流/配额 | 429、Retry-After 头 | `retryWhen(Retry.backoff(...))` 指数退避，尊重服务端头 |
| 超时 | 无响应挂死 | 构建期配 `timeout`（WebClient/HttpClient 层），不要裸等 |
| 内容截断 | `finishReason=length` | 检查 `ChatResponse.getResult().getMetadata().getFinishReason()`，截断≠完成，要续写或报错 |
| 流中断 | `stream()` 中途 onError | 流式部分结果要决定"保留部分输出+标注"还是整体重试——见教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测 |
| 模型过载/降级 | 5xx | 降级路由（教程 11-企业级架构主干/04-工具执行可观测与审计），不要原地重试打爆 |

```java
// 流式 + 退避重试 + 部分结果保护的骨架（Spring AI 2.0.0 / WebFlux）
Flux<String> safe = chatClient.prompt().user(q).stream().content()
    .retryWhen(Retry.backoff(2, Duration.ofSeconds(1))
        .filter(e -> e instanceof WebClientResponseException.TooManyRequests))
    .onErrorResume(e -> Flux.just("（生成中断，已保留部分内容）")); // 业务决策：保部分
```

> **遇到阻塞？→ [教程 15-架构师进阶/16-响应式错误处理]**：onErrorResume/onErrorMap/retryWhen 的完整语义与流中断恢复。

## 6. 结构化输出：让 LLM 返回 Java 对象

LLM 默认返回纯文本字符串。但企业级应用通常需要结构化数据（POJO / JSON）。

### 6.1 entity() — 直接映射 POJO

```java
// 定义返回类型
public record Filmography(String actor, List<String> movies) {}

// LLM 输出直接映射为 Java 对象
Filmography result = chatClient.prompt()
        .user("生成一个演员的电影作品列表")
        .call()
        .entity(Filmography.class);

// result.actor() = "Tom Hanks"
// result.movies() = ["Forrest Gump", "Cast Away", ...]
```

Spring AI 在底层自动做了三件事：
1. 根据 `Filmography.class` 生成 JSON Schema
2. 将 Schema 作为指令追加到 Prompt 中
3. 将 LLM 返回的 JSON 字符串反序列化为 Java 对象

这三件事在一次调用里长这样：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant C as ChatClient
    participant S as BeanOutputConverter
    participant L as LLM

    U->>C: 生成一个演员的电影作品列表
    C->>S: 根据 Filmography.class 生成 JSON Schema
    S-->>C: Schema（字段名 / 类型 / 约束）
    C->>L: Prompt + Schema 指令
    L-->>C: JSON：{"actor":"Tom Hanks","movies":[...]}
    C->>S: 把 JSON 反序列化成对象
    S-->>C: Filmography 实例
    C-->>U: result.actor() / result.movies()
```

这张图回答"结构化输出到底谁在做"：Schema 生成与反序列化由 `BeanOutputConverter` 完成，LLM 只负责按格式吐 JSON——所以格式约束是"叮嘱"，不是强制（失败情形见 §8.5）。

**规格卡 · `entity(...)` 全部重载**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"结构化输出共有几种写法、各自什么时候用"——`CallResponseSpec` 上共 6 个 `entity` 重载：

| 重载 | 参数 | 何时用 |
|------|------|--------|
| `entity(Class<T>)` | 目标类 | 单对象映射，最常用 |
| `entity(Class<T>, Consumer<EntityParamSpec>)` | 目标类 + 规格回调 | 需要 Schema 校验/供应商原生结构化输出时（§6.3） |
| `entity(ParameterizedTypeReference<T>)` | 泛型类型引用 | `List<Xxx>`、`Map<String, Xxx>` 等泛型目标 |
| `entity(ParameterizedTypeReference<T>, Consumer<EntityParamSpec>)` | 同上 + 规格回调 | 泛型目标 + 校验 |
| `entity(StructuredOutputConverter<T>)` | 自定义转换器 | 自控 Schema 生成与反序列化（如 BeanOutputConverter 定制） |
| `entity(StructuredOutputConverter<T>, Consumer<EntityParamSpec>)` | 同上 + 规格回调 | 自定义转换 + 校验 |

`entity()` 转换失败（模型输出不是合法 JSON、字段对不上）会抛转换异常——三种失败形态与防护见 §8.5 误区清单。

### 6.2 返回集合

```java
List<Filmography> result = chatClient.prompt()
        .user("生成 5 个演员的电影作品列表")
        .call()
        .entity(new ParameterizedTypeReference<List<Filmography>>() {});
```

### 6.3 Schema 验证 + 自动重试（Spring AI 2.0 新特性）

`entity(Class, Consumer<EntityParamSpec>)` 是真实重载（javap 实证），`EntityParamSpec` 提供 `validateSchema()` 与 `useProviderStructuredOutput()`：

```java
// Spring AI 2.0.0
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;

// 方式一：entity(Class, spec) + validateSchema() —— 按 Class 生成 JSON Schema 并校验
Filmography result = chatClient.prompt()
        .user("生成一个演员的电影作品列表")
        .call()
        .entity(Filmography.class, spec -> spec.validateSchema());
```

要"校验失败自动重试"，挂 `StructuredOutputValidationAdvisor`（javap 实证：`builder().outputType(Type).maxRepeatAttempts(int)`）：

```java
// 方式二：StructuredOutputValidationAdvisor 显式开启 Schema 校验 + 重试
ChatClient client = ChatClient.builder(chatModel)
        .defaultAdvisors(StructuredOutputValidationAdvisor.builder()
                .outputType(Filmography.class)  // 输出目标类型
                .maxRepeatAttempts(2)           // 校验失败自动重试最多 2 次
                .build())
        .build();
```

校验失败自动重试的过程：

```mermaid
sequenceDiagram
    autonumber
    participant C as ChatClient
    participant A as StructuredOutputValidationAdvisor
    participant L as LLM

    C->>A: entity(Filmography.class, validateSchema)
    A->>L: Prompt + Schema
    L-->>A: 输出（缺字段 / 非法 JSON）
    A->>A: Schema 校验失败
    A->>L: 重试：指出错误 + 原 Schema（第 1 次）
    L-->>A: 修正后的 JSON
    A->>A: 校验通过
    A-->>C: Filmography 实例
    alt 达到 maxRepeatAttempts 仍失败
        A-->>C: 抛转换异常
    end
```

这张图回答"重试加在哪一层"：不是包在业务代码里，而是 Advisor 在每次响应返回前校验；失败就把错误喂回模型再要一次——业务代码只看到最终成功或最终异常。

**规格卡 · `EntityParamSpec` 与 `StructuredOutputValidationAdvisor.Builder`**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"两个规格对象的全部方法与默认行为"：

`entity(Class, spec -> ...)` 回调里的 `EntityParamSpec`（两个方法都返回自身，可链式）：

| 方法 | 作用 |
|------|------|
| `validateSchema()` | 按 `outputType` 生成 JSON Schema 并校验模型输出；不调用则跳过校验 |
| `useProviderStructuredOutput()` | 改用供应商原生结构化输出能力（response_format），而非 Prompt 注入 Schema |

`StructuredOutputValidationAdvisor.Builder`（全属性）：

| 方法 | 参数类型 | 作用 |
|------|----------|------|
| `outputType(...)` | `Type` / `TypeReference<T>` / `ParameterizedTypeReference<T>`（三种重载） | 目标类型，用于生成校验用 Schema |
| `outputJsonSchema(String)` | String | 直接给 JSON Schema 字符串（与 `outputType` 二选一） |
| `maxRepeatAttempts(int)` | int | 校验失败自动重试上限 |
| `advisorOrder(int)` | int | Advisor 链位置 |
| `jsonMapper(JsonMapper)` | JsonMapper | 自定义 JSON 解析器 |
| `build()` | — | 构建（该 Advisor 同时实现 CallAdvisor 与 StreamAdvisor，但流式路径**不支持**——`adviseStream` 直接抛 `UnsupportedOperationException`，官方 validation 文档同口径；只能挂 `call()` 链，`validateSchema()` 生效期间不要挂到带 `stream()` 的 client 上） |

> **遇到阻塞？→ [教程 05-SpringAI核心机制/06-结构化输出]**：JSON Schema、BeanOutputConverter、Provider Native Structured Output。

### 6.4 经典案例：生产级结构化输出服务

把 §6.1–6.3 的三块积木（entity 映射 + Schema 校验重试 + §5.5 的失效处置）拼成一个企业级形态——信息抽取服务：流式场景之外，同步抽取才是结构化输出的主战场，生产上要补三件事：**校验重试挡住格式抖动、finishReason 检查挡住截断、业务断言挡住"格式对但语义错"**：

```java
// src/main/java/com/example/ai/service/ExtractionService.java
// 经典形态：entity + 校验重试 Advisor + finishReason 检查 + 业务断言四层防护
package com.example.ai.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class ExtractionService {

    private final ChatClient chatClient;

    public ExtractionService(ChatClient.Builder builder) {
        // 校验重试 Advisor 挂 client 级：Schema 校验失败自动重试 2 次，挡住模型的格式抖动
        this.chatClient = builder
                .defaultAdvisors(StructuredOutputValidationAdvisor.builder()
                        .outputType(ExtractedOrder.class)
                        .maxRepeatAttempts(2)
                        .build())
                .build();
    }

    public Mono<ExtractedOrder> extractOrder(String rawText) {
        return Mono.fromCallable(() ->
                chatClient.prompt()
                        .system("从文本中抽取订单信息，缺失字段填 null，不要编造")
                        .user(rawText)
                        .call()
                        // responseEntity(Class)：一次调用同时拿到完整 ChatResponse 和 entity 对象
                        // （javap 实证：ResponseEntity 是 record，访问器 response()/entity()）
                        .responseEntity(ExtractedOrder.class))
                .map(resp -> {
                    ChatResponse chatResp = resp.response();
                    String finish = chatResp.getResult().getMetadata().getFinishReason();
                    if ("length".equals(finish)) {
                        // 输出被 maxTokens 截断：JSON 必然残缺，重试也救不回，直接失败
                        throw new IllegalStateException("输出被截断（finishReason=length），请缩小抽取范围");
                    }
                    return resp.entity();
                })
                // 第三层：Schema 校验抓不住"格式合法但语义错"——业务断言兜底
                .map(order -> {
                    if (order.orderId() == null || order.orderId().isBlank()) {
                        throw new IllegalStateException("模型未抽到订单号，需人工复核原文");
                    }
                    return order;
                });
    }
}

// 抽取结果 record：字段即 Schema——字段名与类型同时决定 Prompt 里注入的 JSON Schema
record ExtractedOrder(String orderId, java.math.BigDecimal amount, String status) {}
```

✅ 立即验证（本案例块只给了 `ExtractionService`，curl 前需自配一个薄壳 controller 暴露它——照 §2.3 的 `ChatController` 形态加一个 `@GetMapping("/extract/order")`，参数收 `text`、返回 `extractOrder(text)` 即可）：

```bash
curl "http://localhost:8080/extract/order?text=订单ORD-88923，金额399.00元，已发货"
# 预期输出（JSON）：
# {"orderId":"ORD-88923","amount":399.00,"status":"已发货"}
```

一行失败排查：报 `IllegalStateException: 输出被截断` → 输入文本太长导致抽取字段被挤出 `maxTokens`，缩小输入或调大 `maxTokens`。


## 7. Prompt 模板管理

### 7.1 外部化 Prompt

生产环境中，Prompt 不应该硬编码在 Java 代码里。Spring AI 支持从资源文件加载：

```java
// 从 classpath 加载 Prompt 模板
@Bean
ChatClient chatClient(ChatClient.Builder builder) {
    return builder
            .defaultSystem(new ClassPathResource("prompts/customer-service.st"))
            .build();
}
```

外部化模板的加载与填充过程：

```mermaid
sequenceDiagram
    autonumber
    participant C as ChatClient
    participant R as ClassPathResource
    participant T as TemplateRenderer
    participant L as LLM

    C->>R: 读取 prompts/customer-service.st
    R-->>C: 模板文本（含 {company} / {product}）
    C->>T: 用 param 填充变量
    T-->>C: 渲染后的 System Message
    C->>L: 发送 Prompt
```

这张图回答"Prompt 为什么要外置"：改文案不用改 Java、不用重新编译；模板文件与代码分离，产品/运营也能维护。

`src/main/resources/prompts/customer-service.st`：

```
你是 {company} 的客服助手。
你的职责是回答用户关于 {product} 的问题。
回答规则：
- 语气友好专业
- 不确定的信息明确告知
- 涉及订单查询时引导用户提供订单号
```

### 7.2 运行时使用模板

```java
String answer = chatClient.prompt()
        .system(s -> s
                .text(new ClassPathResource("prompts/customer-service.st"))
                .param("company", "某某科技")
                .param("product", "智能客服系统"))
        .user(userMessage)
        .call()
        .content();
```

> **想深入？→ [教程 01-LLM基础与Prompt工程/04-Prompt模板管理.md]**：模板版本管理、A/B 测试、灰度发布。


## 8. 运行时覆盖默认配置

ChatClient 的所有 `default*` 配置都可以在运行时覆盖：

```java
// 构建时设置默认值
ChatClient client = ChatClient.builder(chatModel)
        .defaultSystem("你是通用助手")
        .defaultOptions(OpenAiChatOptions.builder().temperature(0.7))   // 2.0.0：传 Builder，不带 .build()
        .build();

// 运行时覆盖
String answer = client.prompt()
        .system("你现在是一个 Python 专家")  // 覆盖 defaultSystem
        .options(OpenAiChatOptions.builder()
                .temperature(0.0)  // 覆盖 temperature
                .model("deepseek-reasoner"))  // 切换模型（2.0.0：options 同样收 Builder）
        .user("写一个快速排序")
        .call()
        .content();
```

**⚠ 新手第一坑 ③：`.system(...)` 是"替换"默认值，不是"叠加"**

看上面这段代码，多数初学者的预期是：Prompt 里会有两段 system——先"你是通用助手"，再"你是 Python 专家"，两段都在。错。`.system("你现在是一个 Python 专家")` 会**整句顶掉** `defaultSystem`。机制（2.0.0 源码实证）：每次调用的请求规格里只有一个 `systemText` 字段，构建时从 `defaultSystem` 拷来初值，`.system(String)` 就是一行直接赋值把它换掉；组装 Prompt 时这个字段生成**唯一一条** SystemMessage——默认值和覆盖值永远不会同框。

`.system(...)` 四个重载的覆盖语义分两派，精确规则一张表：

| 写法 | 对 `defaultSystem` 的语义 |
|------|--------------------------|
| `.system("文本")` / `.system(Resource, ...)` | 整句替换 |
| `.system(s -> s.text("新文本") ...)` | Lambda 给了 `text(...)` → 整句替换 |
| `.system(s -> s.param("company", "某某科技"))`（不带 `text`） | **不替换**：保留默认模板文本，变量按 `putAll` 合并进去——§3.2 正是靠这条实现"默认模板 + 运行时填空" |
| 想要"默认 + 追加"的叠加效果 | 框架不支持，自己拼：把可变段落设计成模板变量，在默认模板里预留位置（§7.1 外部化模板 + `param`） |

一句话记忆：**文本字段是"换人"，变量字段是"喂料"**。user 侧的 `.user(...)` 覆盖 `defaultUser` 同理。

> **想深入？→ [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §4.1]**：defaultSystem 的企业级基线写法（Resource 化 + 多环境覆盖）。


## 8.5 边界情况与常见误区（踩坑清单）

1. **ChatClient 是线程安全的，但带状态的 Advisor 链不是自动安全**——自定义 Advisor 里放可变字段（计数器/缓存）时，多请求并发共享同一实例；计数要用原子类型，上下文要走 Reactor Context（教程 10-React前端与AgenticUI/02-React与SSE流式UI）。
2. **多轮上下文不会自动带上**——ChatClient 每次调用都是无状态的；"多轮对话"要靠 `MessageChatMemoryAdvisor`（教程 00-Agent基础与核心/00-Agent核心概念 §12），新手最常以为框架帮你记住了历史。
3. **上下文长度是硬预算**——System+历史+工具 Schema+用户输入全算 token；超长不是报错而是静默截断或 400。工具多时 Schema 占用惊人（教程 13-Observation可观测/01-读懂输出：span树与观测生命周期 的五层预算分配）。
4. **`entity()` 失败的三种形态**——模型输出夹带 markdown 代码围栏、字段名对不上 Schema、返回了合法 JSON 但语义错（Schema 校验抓不住第三种，需要业务断言）。
5. **Builder 是 prototype 的**——`ChatClient.Builder` 每次注入都是新实例，所以"配置多个不同默认值的 client"互不污染；但不要把 Builder 当单例缓存复用。
6. **temperature 不是"创意旋钮"是分布形状**——0.0 也不保证完全确定（采样实现差异）；要确定性输出用结构化输出+校验，别指望温度。

## 8.6 进阶衔接地图

本篇是 ChatClient 的**基础正本**——到这里的你已经能用它完成任何一次对话。往深处走有五个方向，按需取用、不必顺序读：

| 想深入什么 | 去哪 | 一句话导读 |
|-----------|------|-----------|
| ChatClient 全量企业级写法 | [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例] | 本篇管"每个方法学懂"，那边管"每个方法生产里还有哪些写法"——官网样例的企业级全量放大版 |
| 执行链源码 | [教程 05-SpringAI核心机制/01-ChatClient执行链源码] | 从 `prompt()` 到 ChatModel 之间每一站发生了什么——坑①③的机制细节都在这条链上 |
| Advisor 链与拦截 | [教程 05-SpringAI核心机制/02-Advisor链与拦截器] | Advisor 的排序、短路、上下文传递——把 ChatClient 用成"可编程管道" |
| 流式执行链 | [教程 05-SpringAI核心机制/09-流式执行链源码解析] | 坑②双链分叉的源码级全景（其 §1 就是分叉点） |
| 推理参数与采样控制 | [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制] | `temperature`/`topP`/`seed` 在模型内部到底改了什么——"掷骰子"是怎么掷的、何时要可复现 |

## 9. 适用场景与不适用场景

### ✅ 适用场景

- 对话型交互（问答、聊天、咨询）
- 结构化数据提取（从文本中提取实体）
- 内容生成（文案、代码、摘要）
- 分类与判断（情感分析、意图识别）

### ❌ 不适用场景

- 需要精确数学计算（用工具而不是让 LLM 算）
- 需要检索大量文档（用 RAG 而不是塞进 Prompt）
- 需要实时数据（用工具调用 API 而不是问 LLM）


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **Prompt** | 不是一段字符串，而是带角色的消息序列（system / user / assistant / tool） |
| **System Message** | 定义 Agent 人格和行为规则，是 Prompt 中最重要的部分 |
| **call()** | 同步调用，等待完整回复 |
| **stream()** | 流式调用，逐 token 返回 `Flux<String>` |
| **entity()** | 结构化输出，LLM 回复直接映射为 Java 对象 |
| **模板引擎** | StringTemplate，`{变量}` 语法，支持外部化 Prompt 文件 |
| **默认配置** | `default*` 系列方法设置默认值，运行时可覆盖 |
| **失效模式** | 限流退避/超时/截断检查/流中断保部分/降级路由五类各有处置 |
| **无状态** | 多轮记忆靠 Memory Advisor，框架不自动记历史 |


## 11. 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. `entity()` 一共有 6 个重载；`stream()` 侧能直接接 `entity(...)` 吗？为什么？（§5.2 / §6.1 规格卡）
2. `entity(Filmography.class, spec -> ...)` 里 `spec.validateSchema()` 和 `spec.useProviderStructuredOutput()` 各干什么？（§6.3 规格卡）
3. `system(...)` 有几种重载？要从 classpath 加载带变量的模板该用哪种？（§3.1 规格卡）
4. `StTemplateRenderer` 默认的起止分隔符是什么？`validationMode` 默认值是什么、意味着什么？（§4.3 规格卡）
5. 一次调用想同时拿 Token 用量和结构化对象，该接 `.call()` 后的哪个方法？（§5.1 / §6.4）
6. temperature 设成 0.0 能保证输出 100% 确定吗？要确定性输出正确姿势是什么？（§8.5）
7. 在 WebFlux 的 controller 里直接 `.call().content()`，坏在哪？只包一层 `Mono.fromCallable` 为什么不够？（§5.1 坑①）
8. 只实现 `CallAdvisor` 接口的自定义 Advisor，在 `.stream()` 调用里会执行吗？让两侧都生效的两条正道是什么？（§5.2 坑②）
9. `.system("新人格")` 之后，Prompt 里有几条 system 消息？`.system(s -> s.param("company", "某某科技"))`（不带 `text`）又是什么语义？（§8 坑③ / §3.2）

**下一篇**：[03-工具调用](03-工具调用.md) — Function Calling、@Tool 注解、工具注册与发现。


> **想深入？→ [教程 05-SpringAI核心机制/01-ChatClient执行链源码.md]**：ChatClient 内部执行链的源码级解析。
> **想深入？→ [教程 01-LLM基础与Prompt工程/03-Prompt设计模式.md]**：Few-shot、CoT 等 Prompt 工程高级模式。
