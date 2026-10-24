# ChatClient 源码解析：从调用到响应的完整执行链

> 「本文是对 [教程 00-Agent基础与核心/02-ChatClient与对话模型 §1-§5] 的深入展开」

> **定位**：逐层拆解 Spring AI 2.0 `ChatClient` 的内部架构——从 `.prompt().user().call()` 到最终 HTTP 请求的全过程，覆盖 Prompt 装配、Advisor 链、Model 调用、响应处理四个阶段。
>
> **读者画像**：想知道 `chatClient.prompt().user("hi").call().content()` 到底发生了什么的开发者，以及需要扩展 ChatClient 行为的高级用户。


## 1. ChatClient 的顶层架构

### 1.1 从一行代码说起

> **声明**：本文中的接口与源码为**简化示意模型**，用于讲解执行链机制；真实签名以 [教程 23-SpringAI2-API基准] 与引入版本文档为准。

```java
String answer = chatClient.prompt()
    .system("你是助手")
    .user("你好")
    .tools(myTool)
    .advisors(securityAdvisor)
    .call()
    .content();
```

这行代码背后是一个**多层管道**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    ENTRY["chatClient.prompt()"] -->|"装配请求规格"| BUILDER["ChatClientRequest<br/>Builder 模式装配"]
    BUILDER -->|"call() 触发"| ADVISOR_CHAIN["Advisor Chain<br/>前置拦截"]
    ADVISOR_CHAIN -->|"链末端放行"| MODEL["ChatModel<br/>（OpenAI/Claude/Ollama）"]
    MODEL -->|"SDK 发 HTTP"| HTTP["HTTP 请求<br/>（WebClient）"]
    HTTP -->|"解析响应"| RESPONSE["ChatResponse"]
    RESPONSE -->|"回程后置处理"| ADVISOR_BACK["Advisor Chain<br/>后置处理"]
    ADVISOR_BACK -->|"解包"| RESULT["CallResult / Flux"]

    style ENTRY fill:#e1bee7
    style MODEL fill:#c8e6c9
    style HTTP fill:#fff9c4
```

### 1.2 核心类关系

```mermaid
classDiagram
    class ChatClient {
        +prompt() ChatClientRequestSpec
    }

    class ChatClientRequestSpec {
        +system(String) ChatClientRequestSpec
        +user(String) ChatClientRequestSpec
        +tools(ToolCallback) ChatClientRequestSpec
        +advisors(Advisor) ChatClientRequestSpec
        +call() CallResponseSpec
        +stream() StreamResponseSpec
    }

    class CallResponseSpec {
        +content() String
        +entity(Class~T~) T
        +chatResponse() ChatResponse
    }

    class ChatModel {
        <<interface>>
        +call(Prompt) ChatResponse
        +stream(Prompt) Flux~ChatResponse~
    }

    class Advisor {
        <<interface>>
        +adviseCall(ChatClientRequest) ChatClientRequest
        +adviseResponse(ChatClientResponse) ChatClientResponse
    }

    ChatClient --> ChatClientRequestSpec
    ChatClientRequestSpec --> CallResponseSpec
    CallResponseSpec --> ChatModel
    ChatClientRequestSpec --> Advisor
```

**真实接口规格**：上方类图是讲解用的简化示意模型；`ChatClient` 的工厂方法（`create`/`builder` 全部重载）、`ChatClientRequestSpec` 链式方法全家族、`CallResponseSpec` 的 `entity` 六重载、`StreamResponseSpec` 三出口——真实签名以 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §2/§3] 为准（javap 实证表齐全）。三个易漏点提前圈出：① `.tools(Object...)` 挂 **`@Tool` 注解对象**、`.toolCallbacks(...)` 挂已构建回调，两条道最终都汇入 `ToolCallingChatOptions`（[教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §2.1]）；② `system`/`user` 在链上多次调用时**文本后者覆盖前者**，不是追加（但 `media` 是累加，见 §2.3）；③ `entity` 六重载仅存在于 `CallResponseSpec`——`StreamResponseSpec` 只有三个出口（`content`/`chatResponse`/`chatClientResponse`），且结构化解析失败抛异常而非返回 `null`。

### 1.3 执行时机：call() 只装链，终端方法才发请求

这是读执行链时最容易被一行流畅 API 掩盖的事实。`chatClient.prompt().user("hi").call()` **并不会发请求**——`call()` 做两件事：① `buildAdvisorChain()` 把 Advisor 列表 + 链末端的 `ChatModelCallAdvisor`/`ChatModelStreamAdvisor` 装进 `DefaultAroundAdvisorChain`；② 把当前 spec 转成 `ChatClientRequest`，包成 `DefaultCallResponseSpec` 返回（源码 `DefaultChatClient.java` 的 `call()`/`stream()`，L1176-L1187）。真正的模型调用发生在 `content()`/`chatResponse()`/`chatClientResponse()`/`entity(...)`/`responseEntity(...)` 这些**终端方法**里。

更关键的一层：**响应规格对象是一次性的**。链里是一个 `ConcurrentLinkedDeque`，每调用一次终端方法就 `pop()` 一个 Advisor（`DefaultAroundAdvisorChain.nextCall`/`nextStream`，源码实证）；第二次调用终端方法时队列已空，直接抛 `IllegalStateException: No CallAdvisors available to execute`（流式侧是 `No StreamAdvisors available to execute`），**不会重发一次模型请求**。本地探针（/tmp 副本，Fake ChatModel 计数）实测：

| 操作序列 | 模型调用次数 | 结果 |
|---------|-------------|------|
| `var spec = ...call();` | 0 | 只装链 |
| 接着 `spec.content()` | 1 | 正常返回 |
| 接着 `spec.chatResponse()` | 仍是 1 | 抛 `No CallAdvisors available to execute` |
| `stream()` 返回的 Flux 订阅两次 | 1 | 第二次抛 `No StreamAdvisors available to execute` |

```java
// Spring AI 2.0.0 —— 错误：把响应规格当可复用对象
var spec = chatClient.prompt().user("hi").call();
String text = spec.content();
ChatResponse raw = spec.chatResponse();   // ← 抛 IllegalStateException，不是第二次调用模型

// 正确一：只要一个出口，调一次即可
ChatResponse raw2 = chatClient.prompt().user("hi").call().chatResponse();

// 正确二：既要响应元数据又要实体，用 responseEntity 一次取齐（内部只调一次模型）
// import 略：org.springframework.ai.chat.client.ResponseEntity（注意不是 Spring MVC 的同名类）
ResponseEntity<ChatResponse, Answer> pair = chatClient.prompt()
        .user("hi")
        .call()
        .responseEntity(Answer.class);
```

工程推论：**封装工具方法时不要返回 `CallResponseSpec`**——调用方拿到的是一次性游标，谁先消费谁用掉；要么在方法内部消费完再返回业务值，要么明确返回 `ResponseEntity`/自定义 record。这也是"看起来只是取个字段，线上却偶发 `No CallAdvisors available`"的根因：多半是某处对同一个 spec 取了两次。


## 2. 第一阶段：Prompt 装配

### 2.1 Builder 链的实现

```java
// 简化的 ChatClientRequest.Builder 内部逻辑
public class DefaultChatClientRequestSpec implements ChatClientRequestSpec {

    private String systemText;
    private String userText;
    private Map<String, Object> variables;
    private List<ToolCallback> toolCallbacks;
    private List<Advisor> advisors;
    private ChatModel chatModel;

    @Override
    public ChatClientRequestSpec user(String text) {
        this.userText = text;
        return this;
    }

    @Override
    public ChatClientRequestSpec tools(ToolCallback... callbacks) {
        this.toolCallbacks = Arrays.asList(callbacks);
        return this;
    }

    @Override
    public CallResponseSpec call() {
        // 装配最终的 Prompt 对象
        Prompt prompt = buildPrompt();
        // 进入 Advisor 链
        return new DefaultCallResponseSpec(prompt, advisors, chatModel);
    }

    private Prompt buildPrompt() {
        List<Message> messages = new ArrayList<>();
        if (systemText != null) {
            messages.add(new SystemMessage(renderTemplate(systemText, variables)));
        }
        if (userText != null) {
            messages.add(new UserMessage(renderTemplate(userText, variables)));
        }
        return new Prompt(messages);
    }
}
```

### 2.2 模板渲染

```java
private String renderTemplate(String template, Map<String, Object> variables) {
    // Spring AI 2.0 使用 StTemplateRenderer（StringTemplate）
    StTemplateRenderer renderer = StTemplateRenderer.builder()
        .groupDelimiterChar('$')
        .build();
    return renderer.apply(template, variables);
}
```

**关键点**：`{variable}` 在 Spring AI 2.0 中实际上是通过 StringTemplate 4 渲染的，支持条件判断、循环等高级语法。

> **⚠ 实证警示**（javap `spring-ai-template-st-2.0.0.jar`）：上方示意代码里的 `.groupDelimiterChar('$')` **在真实 API 中不存在**——`StTemplateRenderer.Builder` 没有该方法。真实的分隔符配置是两个方法：`startDelimiterToken(char)`（起始定界符，默认 `{`）与 `endDelimiterToken(char)`（结束定界符，默认 `}`）。正确写法对照：
>
> ```java
> // 真实 API（javap 实证）
> StTemplateRenderer renderer = StTemplateRenderer.builder()
>     .startDelimiterToken('{')   // 起始定界符（示意代码误写的 groupDelimiterChar 不存在）
>     .endDelimiterToken('}')     // 结束定界符
>     .build();
> ```

`StTemplateRenderer` 规格参考（javap 实证）：

| 元素 | 签名 | 说明 |
|------|------|------|
| `apply` | `String apply(String template, Map<String, ?> variables)` | 渲染模板；实现 `TemplateRenderer` 接口 |
| Builder.`startDelimiterToken` | `(char)` | 起始定界符，默认 `{` |
| Builder.`endDelimiterToken` | `(char)` | 结束定界符，默认 `}` |
| Builder.`validationMode` | `(ValidationMode)` | 模板校验模式（如 THROW/ELEMENT） |
| Builder.`validateStFunctions` | `()` | 启用 ST 函数白名单校验 |
| Builder.`build` | `()` | 构建（不可变对象） |


### 2.3 ChatClient.Builder 配置面与合并语义

`ChatClient.Builder` 是"每个客户端一份默认装配"的入口。接口方法（javap `spring-ai-client-chat-2.0.0.jar`，`ChatClient.Builder`）与配置语义：

| 方法 | 作用 | 与请求级写法的关系 |
|------|------|-------------------|
| `defaultSystem(String/Resource/Consumer<PromptSystemSpec>)` | 默认 system 文本/参数/元数据 | 请求级 `.system(String/Resource)` **整段覆盖**默认文本；`system(Consumer)` 仅在新文本非空时覆盖；参数与元数据 `putAll` 合并 |
| `defaultUser(String/Resource/Consumer<PromptUserSpec>)` | 默认 user 文本/参数/媒体 | 请求级 `.user(String/Resource)` 覆盖文本；`user(Consumer)` 仅在新文本非空时覆盖；media **追加**；参数/元数据合并 |
| `defaultOptions(ChatOptions.Builder)` | 默认生成参数（温度、模型…） | 请求级 `.options(ChatOptions.Builder)` 会**覆盖**这份 customizer，而不是叠加 |
| `defaultAdvisors(Advisor.../List/Consumer<AdvisorSpec>)` | 默认 Advisor 链 | 请求级 `.advisors(...)` **追加**到默认链（同一份 spec 的 `advisors` 列表） |
| `defaultTools(Object...)` | 默认工具（回调/Provider/`@Tool` POJO 自动分派） | 请求级 `.tools(...)` **完全覆盖**默认工具（javadoc 原文 completely override） |
| `defaultToolContext(Map)` | 默认工具上下文 | 请求级 `.toolContext(Map)` `putAll` 合并 |
| `defaultTemplateRenderer(TemplateRenderer)` | 默认模板渲染器 | 请求级 `.templateRenderer(...)` 覆盖 |
| `clone()` | 复制当前 Builder 状态 | 用于派生多套客户端而不互相污染 |
| `build()` | 产出 `ChatClient` | **不冻结默认规格**（见下） |

> `defaultToolCallbacks(...)` 三个重载在 2.0.0 已 `@Deprecated(forRemoval = true)`，统一改用 `defaultTools(...)`（javap 实证）。

两个容易踩的时序事实（2.0.0 sources 实证）：

1. **`build()` 不复制默认规格**：`DefaultChatClientBuilder.build()` 直接 `new DefaultChatClient(this.defaultRequest)`，而 `DefaultChatClient` 持有的是**同一个**可变 spec 引用。构建之后再调 `builder.defaultSystem("SYS-2")`，已构建客户端的默认 system 会跟着变（本地探针实测：客户端看到的是构建后才写入的 `SYS-AFTER-BUILD`）。要冻结一份基线，用 `builder.clone().build()` 或构建后不再改 Builder。
2. **请求拼装顺序固定为 system → messages → user**：`DefaultChatClientUtils.toChatClientRequest` 先放 system（有参数时先渲染模板），再放 `.messages(...)` 中间消息，最后放 user（media 挂在 user 上）。options 的合并顺序是**模型自带默认 options → spec 的 customizer**（`getOptions().mutate().combineWith(...)`），后者优先。

### 2.4 多 ChatClient 共存：三个 mutate/clone 别混

生产里常见"同一个模型、不同租户/不同用途各一套默认配置"。三个入口的复制对象不同：

| 入口 | 复制的是什么 | 典型用途 |
|------|-------------|---------|
| `ChatClient.mutate()` | 当前**客户端**的默认规格 → 新 Builder | 在已有客户端基线上派生一个变体（换默认温度/系统提示） |
| `ChatClient.Builder.clone()` | 当前**Builder**的状态 → 新 Builder | 同一装配代码分叉出多个客户端，互不影响 |
| `ChatClientRequestSpec.mutate()` | 当前**请求 spec**（含本次的 system/user/options/advisors） → 新 Builder | 把"这一次请求的完整配置"固化成新客户端基线 |

```java
// Spring AI 2.0.0 —— 两个客户端共享模型、不同默认配置，互不污染
ChatClient strict = ChatClient.builder(chatModel)
        .defaultSystem("你是合规审查员，只回答有依据的内容")
        .defaultOptions(ChatOptions.builder().temperature(0.0))
        .build();

ChatClient creative = strict.mutate()                    // 以 strict 为基线快照
        .defaultSystem("你是创意文案助手")
        .defaultOptions(ChatOptions.builder().temperature(0.9))
        .build();

// 注意：strict.mutate() 之后再改原 Builder，creative 不受影响；但改 strict 的 Builder
// 如果 strict 和某个客户端来自同一个 Builder，则那些客户端会一起变（见 §2.3）。
```

**默认工具是共享面**：javadoc 明确 "Default tools are shared across all requests produced by ChatClient instances built from this builder"——同一 Builder 产出的所有客户端共享默认工具集合；需要按客户端裁剪工具时，用请求级 `.tools(...)` 覆盖，或为不同用途分别 `clone()` 后再配置。


## 3. 第二阶段：Advisor 链

Advisor 链是 ChatClient 执行链的核心扩展点——安全、日志、缓存、RAG 都在这一环注入。其执行模型本文不再展开，**机制讲解与接口规格统一以 [教程 05-SpringAI核心机制/03-Advisor执行链源码] 为准**：§1 设计哲学（Advisor 与 AOP/Filter 的边界）、§2 接口体系（`Advisor`/`CallAdvisor`/`StreamAdvisor`/`BaseAdvisor` 真实签名）、§3 `DefaultAroundAdvisorChain` 责任链实现（构造时排序、游标推进、链末端接 ChatModel）、§4 `ChatClientRequest`/`ChatClientResponse` 的 context 传递；链的编排写法与 Order 规则见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2-§3]。

放进取电包前只带一句话上路：`chain.nextCall(request)` 是责任链的"放行动作"——所有 Advisor 都放行后，链末端调用 ChatModel；**不调用它就是短路**（缓存命中、限流拒绝的正式实现手段）。


## 4. 第三阶段：ChatModel 调用

### 4.1 ChatModel 接口

```java
public interface ChatModel extends Model {

    // 同步调用
    ChatResponse call(Prompt prompt);

    // 流式调用
    default Flux<ChatResponse> stream(Prompt prompt) {
        throw new UnsupportedOperationException("Streaming not supported");
    }

    // 工具调用循环
    default ChatResponse internalCall(Prompt prompt,
            ToolContext toolContext) {
        ChatResponse response = call(prompt);
        // 如果模型要求调用工具，自动执行工具并重新调用
        while (hasToolCalls(response)) {
            response = executeToolCalls(response, toolContext);
            response = call(buildFollowUpPrompt(prompt, response));
        }
        return response;
    }
}
```

**真实接口规格**（javap 实证 `spring-ai-model-2.0.0.jar`；上方示意中的 `internalCall` 等方法名是讲解模型，不在真实接口上）——`ChatModel extends Model<Prompt, ChatResponse>, StreamingChatModel`：

| 方法 | 种类 | 签名 | 说明 |
|------|------|------|------|
| `call` | abstract | `ChatResponse call(Prompt prompt)` | 唯一必须实现的核心调用 |
| `call` | default | `String call(String message)` | 文本快捷重载 |
| `call` | default | `String call(Message... messages)` | 消息变参快捷重载 |
| `stream` | default | `Flux<ChatResponse> stream(Prompt prompt)` | **默认抛 `UnsupportedOperationException("streaming is not supported")`**（javap -c 字节码实证）——支持流式的模型必须覆写 |
| `getOptions` | default | `ChatOptions getOptions()` | 运行时合并后的选项 |
| `getDefaultOptions` | default | `ChatOptions getDefaultOptions()` | 模型默认选项 |

另注意包路径：2.0.0 中 `ChatResponse`/`Generation` 在 `org.springframework.ai.chat.model` 包（1.x 的 `chat.response` 包已不存在）。

### 4.2 OpenAI ChatModel 的实现

> ⚠ **2.0.0 架构警示（先读这个再看代码）**：本节与下节展示的 `OpenAiChatApi`（WebClient 手写 HTTP、`setStream(true)`、`Authorization` 头拼接）是 **1.x 时代的架构形态**，保留在此只为讲清"ChatModel 底层在干什么"的分层思想。**2.0.0 真实架构是包装官方 openai-java SDK（OkHttp 传输）**——`OpenAiChatApi` 类在 2.0.0 jar 中不存在，连接三要素/动态凭证/customHeaders 的真实形态见 [教程 23-SpringAI2-API基准] 与 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例] §14 的官网-vs-本地差异表。下两节代码读"职责划分"，不要照抄类名与签名。

```java
// （1.x 形态示意——2.0.0 无此 API，见上方警示框）
public class OpenAiChatModel implements ChatModel {

    private final OpenAiChatApi api;  // 封装 WebClient 的 HTTP 客户端

    @Override
    public ChatResponse call(Prompt prompt) {
        // 1. 将 Prompt 转换为 API 请求体
        OpenAiChatRequest request = buildRequest(prompt);

        // 2. 发送 HTTP 请求
        OpenAiChatResponse apiResponse = api.chatCompletionEntity(request);

        // 3. 将 API 响应转换为 ChatResponse
        return buildChatResponse(apiResponse);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        OpenAiChatRequest request = buildRequest(prompt);
        request.setStream(true); // 开启 SSE

        return api.chatCompletionStream(request)  // 返回 Flux
            .map(this::buildChatResponse);
    }

    private OpenAiChatRequest buildRequest(Prompt prompt) {
        return OpenAiChatRequest.builder()
            .model(this.options.getModel())
            .messages(prompt.getInstructions().stream()
                .map(this::toApiMessage)
                .toList())
            .tools(buildToolSpecs(prompt))      // 工具定义
            .temperature(this.options.getTemperature())
            .build();
    }
}
```

### 4.3 HTTP 层

```java
// （1.x 形态示意——2.0.0 走 openai-java SDK/OkHttp，此层已不存在，见 §4.2 警示框）
// OpenAiChatApi 的核心
public class OpenAiChatApi {

    private final WebClient webClient;

    public Flux<OpenAiChatResponse> chatCompletionStream(OpenAiChatRequest request) {
        return this.webClient.post()
            .uri("/chat/completions")
            .header("Authorization", "Bearer " + apiKey)
            .body(Mono.just(request), OpenAiChatRequest.class)
            .accept(MediaType.TEXT_EVENT_STREAM)   // SSE
            .retrieve()
            .bodyToFlux(String.class)               // 逐 SSE 事件
            .takeUntil("[DONE]"::equals)            // 直到 [DONE]
            .filter(s -> !"[DONE]".equals(s))
            .map(this::parseSSEChunk);
    }
}
```

**2.0 的 HTTP 旋钮在哪（openai-java SDK/OkHttp，sources jar 实证）**：1.x 的 WebClient 手写层已不存在，HTTP 参数经 `OpenAiChatModel.Builder#httpClientBuilderCustomizer`（接口 `org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer`，2.0.0 javap 实证）改 OkHttp builder：

- **连接池按并发上限定**：空闲连接默认 5（OkHttp `ConnectionPool` 默认值），但真正卡并发的还有 `Dispatcher.maxRequests`（默认 64，`SpringAiOpenAiHttpClient` build 时把每主机上限抬到与总上限一致）——Agent 高并发场景两者都要上调，只加空闲连接没用。
- **read-timeout ≠ 整流时长（SDK 语义实证）**：`com.openai.core.Timeout.read()` 的 javadoc 明文是「两个数据包之间的最大允许间隔」——流式场景即**两帧间最大间隔**，防的是帧流卡死；**整流时长上限**由 `callTimeout(Timeout.request())` 承担（javadoc：完整 HTTP 调用的最大允许时长，默认 10 分钟）——长流式响应必须显式调大 request 超时，否则流到一半被掐。
- **Spring AI 的 `timeout` 默认 60s，且打到 request 超时上（2.0.0 字节码实证）**：`OpenAiChatOptions` 的 `timeout` 默认值来自 `AbstractOpenAiOptions.DEFAULT_TIMEOUT = Duration.ofSeconds(60)`；`OpenAiSetup` 把它传给 openai-java 的 `ClientOptions.Builder.timeout(Duration)`，而后者字节码只做一件事——`Timeout.builder().request(timeout)`（javap -c 实证）。也就是说**默认 60 秒是整次 HTTP 调用（含整条流）的上限**，不是两帧间隔；超过 60 秒的流式回答会被整流超时中止。长回答/慢模型必须显式调大 `OpenAiChatOptions.builder().timeout(Duration.ofMinutes(...))`，或经 `httpClientBuilderCustomizer` 单独设置 OkHttp 的 read timeout（两笔账分开算：request 管总时长、read 管帧间隔）。
- 动态凭证与连接三要素固化口径见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §6.5]；多渠道接入的超时分级思路见 [教程 11-企业级架构主干/18-IM渠道接入工程]。

### 4.4 错误类型全景：按执行阶段分诊

同步调用的异常不是"一种 LLM 错误"，而是按阶段分属不同家族。排障第一步不是看 message，而是看**它从哪个阶段抛出**：

| 阶段 | 典型异常 | 触发条件 | 处理姿势 |
|------|---------|---------|---------|
| 装配期 | `IllegalArgumentException` | `Assert` 校验失败：空文本、空工具数组、POJO 无 `@Tool` 方法、`system`/`user` 传空串 | 编程错误，启动/单测期暴露，不重试 |
| 响应规格误用 | `IllegalStateException: No CallAdvisors available to execute` / `No StreamAdvisors available to execute` | 同一个 `CallResponseSpec`/`Flux` 被消费第二次（§1.3） | 编程错误；每个 spec 只消费一次 |
| 传输/供应商 | `com.openai.errors.OpenAIException` 家族 | SDK 调用失败：`OpenAIServiceException`（抽象基类）下的 `RateLimitException`/`UnauthorizedException`/`BadRequestException`/`InternalServerException`/`SseException`；同级的 `OpenAIIoException`、`OpenAIInvalidDataException`（`OpenAIRetryableException` 用于 SDK 内部重试判定）（javap 实证） | 按类型分流：限流/5xx 退避重试，鉴权/参数错直接失败；SDK 默认 `maxRetries=3`、`timeout=60s` |
| 结构化转换 | `tools.jackson.core.JacksonException`（RuntimeException） | `BeanOutputConverter.convert` 对模型输出做 `readValue` 失败（多余解释、截断 JSON、markdown 围栏） | 视为"模型未遵守格式"；用重试/修复提示，不要吞成 null |
| 工具执行 | `org.springframework.ai.tool.execution.ToolExecutionException` | 工具参数解析失败或工具方法抛异常（具体是否回填给模型由 `ToolExecutionExceptionProcessor` 决定，见 07 篇） | 交给工具循环策略处理；记录工具名与参数 |
| 流式不支持 | `UnsupportedOperationException("streaming is not supported")` | 模型实现未覆写 `stream(Prompt)`（`ChatModel` 的 default 方法，见 §4.1） | 换支持流式的模型或走同步 |
| 流式 Advisor | `IllegalStateException("Stream processing failed", cause)` | 继承 `BaseAdvisor` 的流式 Advisor 下游出错时**包装**抛出（源码实证，见 03 篇 §7） | 取 `getCause()` 看原始错误；不要只按外层类型分诊 |

一张表背后的工程结论：**重试策略必须按阶段设计**——SDK 层已经对可重试错误做了 3 次退避，业务层再套一层"全异常重试"会把 400/401 也重放三遍；而结构化转换失败与 `No CallAdvisors` 属于不可重试的编程/协议错误，重试只会放大成本。完整重试与降级模式见 [教程 15-架构师进阶/16-响应式错误处理]。


## 5. 第四阶段：Tool Calling 循环

> ⚠ **归属修正（先读）**：本节的时序图与循环代码把工具循环画在 **ChatModel 内部**（`internalCall`/`executeToolCalls`）——这是**讲解用简化模型**。2.0.0 的真实归属：**循环上移到 `ToolCallingAdvisor`（Advisor 链末端）**，ChatModel 退化为"单程运输"（一次请求一次响应，不自己跑循环）；工具执行交 `ToolCallingManager`。初学者请以 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §1.1] 的实证口径为准（本篇先读会建立"循环在模型里"的印象，07 篇会修正它）。

### 5.1 工具调用流程

```mermaid
sequenceDiagram
    participant U as User
    participant M as ChatModel
    participant TC as ToolCallback
    participant LLM as LLM API

    U->>M: call(prompt + tools)
    M->>LLM: 发送请求
    LLM-->>M: "我需要调用 getWeather('北京')"
    M->>M: 解析 tool_calls
    M->>TC: execute({city: "北京"})
    TC-->>M: "28°C, 晴"
    M->>LLM: 重新发送（附加工具结果）
    LLM-->>M: "北京今天 28°C，晴天"
    M-->>U: ChatResponse
```

### 5.2 工具调用循环的实现

```java
public ChatResponse call(Prompt prompt) {
    int maxIterations = 10; // 防止无限循环
    ChatResponse response = doCall(prompt);

    for (int i = 0; i < maxIterations; i++) {
        if (!hasToolCalls(response)) {
            return response; // 无工具调用，返回最终结果
        }

        // 执行工具调用
        List<ToolResult> toolResults = executeToolCalls(response);

        // 构建后续 Prompt（原始消息 + 工具结果）
        Prompt followUpPrompt = buildFollowUpPrompt(prompt, response, toolResults);

        // 再次调用 LLM
        response = doCall(followUpPrompt);
    }

    throw new IllegalStateException("工具调用超过最大循环次数");
}

private List<ToolResult> executeToolCalls(ChatResponse response) {
    return response.getResult().getOutput().getToolCalls().stream()
        .map(toolCall -> {
            ToolCallback callback = findTool(toolCall.name());
            String toolInput = toolCall.arguments(); // JSON 字符串
            return callback.call(toolInput);
        })
        .toList();
}
```


## 6. 流式调用的源码路径

### 6.1 stream() 的完整链路

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    STREAM["chatClient.prompt().stream()"] --> ADVISOR_S["StreamAdvisorChain"]
    ADVISOR_S --> MODEL_S["chatModel.stream(prompt)"]
    MODEL_S --> WEBCLIENT_S["WebClient SSE"]
    WEBCLIENT_S --> FLUX_CHUNK["Flux<OpenAiResponse>"]
    FLUX_CHUNK --> MERGE["Flux<ChatResponse>"]
    MERGE --> TOOL_DETECTION{"包含 tool_calls?"}
    TOOL_DETECTION -->|"否"| OUTPUT["Flux<ChatResponse>"]
    TOOL_DETECTION -->|"是"| TOOL_EXEC["收集完整 tool_call<br/>执行工具<br/>重新 stream()"]
    TOOL_EXEC --> MERGE

    style STREAM fill:#e1bee7
    style TOOL_EXEC fill:#fff9c4
```

### 6.2 流式工具调用的挑战

流式模式下，`tool_calls` 是**分散在多个 SSE chunk** 中的。Spring AI 需要先聚合完整的 `tool_call` JSON，再执行工具，再重新发起流式请求：

```java
public Flux<ChatResponse> stream(Prompt prompt) {
    return doStream(prompt)
        .bufferUntil(this::isCompleteToolCall)  // 聚合到工具调用完整
        .flatMap(chunk -> {
            if (containsCompleteToolCall(chunk)) {
                return executeToolsAndRestream(prompt, chunk);
            }
            return Flux.fromIterable(chunk);
        });
}
```


## 7. 结构化输出的实现

### 7.1 entity() 的工作原理

```java
// chatClient.prompt().user("...").call().entity(MyClass.class)
public <T> T entity(Class<T> type) {
    // 1. 在 Prompt 中添加格式化指令
    String schema = JsonSchemaGenerator.generateForInput(type);
    String formatInstruction = "请输出符合以下 JSON Schema 的结果：\n" + schema;

    // 2. 调用 LLM
    String rawOutput = call(addFormatInstruction(prompt, formatInstruction))
        .content();

    // 3. 解析 JSON
    return objectMapper.readValue(rawOutput, type);
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    T["目标类型<br/>MyClass.class"] -->|"反射生成"| SCHEMA["JSON Schema<br/>生成"]
    SCHEMA -->|"注入格式指令"| PROMPT["注入 Prompt"]
    PROMPT -->|"要求 JSON 输出"| LLM["LLM 输出 JSON"]
    LLM -->|"原始文本"| PARSE["ObjectMapper<br/>解析"]
    PARSE -->|"反序列化"| OBJ["MyClass 实例"]

    style SCHEMA fill:#bbdefb
    style PARSE fill:#c8e6c9
```


## 8. 自定义扩展点

### 8.1 自定义 ChatModel

```java
@Component
public class MyCustomChatModel implements ChatModel {

    @Override
    public ChatResponse call(Prompt prompt) {
        // 自定义调用逻辑
        // 可以是本地模型、自定义协议、缓存优先等
        String result = myCustomCallLogic(prompt);
        return ChatResponse.builder()
            .generations(List.of(
                new Generation(new AssistantMessage(result))
            ))
            .build();
    }
}
```

### 8.2 自定义 Advisor

```java
@Component
public class CachingAdvisor implements CallAdvisor {

    @Override
    public String getName() {
        return getClass().getSimpleName();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE; // 最先执行
    }

    // 2.0.0 真实签名：adviseCall(请求, 链)——不是单参 before/after（那是 1.x 形态，
    // 本地 2.0.0 jar 编译不过；完整错误形态对照见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §1.3]）
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String cacheKey = generateKey(request);
        String cached = cache.get(cacheKey);
        if (cached != null) {
            // 缓存命中：短路——不调 chain.nextCall，后续链（含模型调用）整体跳过
            return ChatClientResponse.builder()
                .chatResponse(buildCachedResponse(cached))
                .context(request.context().put("cache.hit", "true"))
                .build();
        }
        // 未命中：放行到链上下一环，拿到响应后回填缓存
        ChatClientResponse response = chain.nextCall(request);
        cache.put(cacheKey, response.chatResponse().getResult().getOutput().getText());
        return response;
    }
}
```


## 9. 调试技巧

### 9.1 开启调试日志

```yaml
# application.yml
logging:
  level:
    org.springframework.ai: DEBUG
    org.springframework.ai.chat.client: TRACE
    org.springframework.ai.openai: TRACE
```

配置键参考（Spring Boot 通用 `logging.level.*` 前缀，值为日志级别）：

| 配置键 | 覆盖范围 | 建议级别 |
|--------|---------|---------|
| `logging.level.org.springframework.ai` | Spring AI 全部组件 | `DEBUG` |
| `logging.level.org.springframework.ai.chat.client` | ChatClient 装配与 Advisor 链 | `TRACE` |
| `logging.level.org.springframework.ai.openai` | OpenAI 模型 HTTP 交互 | `TRACE` |

### 9.2 请求/响应拦截

```java
@Component
public class ChatModelLoggingAdvisor implements CallAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        log.info("→ 请求：{}", request.prompt());
        long start = System.nanoTime();
        ChatClientResponse response = chain.nextCall(request);
        log.info("← 响应（{}ms）：{}",
            (System.nanoTime() - start) / 1_000_000,
            response.chatResponse());
        return response;
    }
}
```


## 10. 总结

ChatClient 的源码揭示了 Spring AI 的设计哲学——**分层、管道、可插拔**：

1. **Builder 模式装配 Prompt**——流畅 API 背后是 Prompt 对象的逐步构建。
2. **Advisor 链是核心扩展点**——安全、日志、缓存、RAG 都通过 Advisor 注入。
3. **ChatModel 是可替换的**——OpenAI/Claude/Ollama/自定义实现同一接口。
4. **Tool Calling 是自动循环，但循环不在 ChatModel 里**——2.0.0 由链末端的 `ToolCallingAdvisor` 负责"调模型 → 执行工具 → 带着结果再调模型"，ChatModel 只做单程调用（§5 的归属修正）。
5. **流式模式有额外的聚合逻辑**——分散在多个 chunk 中的 `tool_call` 需要先聚合。

理解这些内部机制，才能在需要时正确扩展 ChatClient——例如添加自定义缓存、多模型路由、或特殊的工具调用策略。

### 合上书自测

1. ChatClient 执行链分哪四个阶段？`.call()` 之后的响应规格对象叫什么、`stream()` 之后的叫什么？
2. 链式 API 里 `.tools(obj)` 与 `.toolCallbacks(cb)` 的参数类型差在哪？想挂一个 `@Tool` 注解的对象该用哪个？两条道最终汇流到哪里？
3. `entity(Class)` 六重载在 `StreamResponseSpec` 上找得到吗？`stream()` 侧一共有几个出口方法？
4. 真实 `ChatModel` 接口的 `stream(Prompt)` 是 abstract 还是 default？不覆写它会发生什么？
5. `StTemplateRenderer.Builder` 配置模板定界符的两个真实方法名是什么？默认定界符是哪一对字符？
6. `call()` 返回时模型请求发出去了吗？对同一个 `CallResponseSpec` 连续调 `content()` 与 `chatResponse()` 会发生什么——第二次是重发请求还是抛异常？（§1.3）
7. `ChatClient.Builder.build()` 会冻结默认配置吗？构建后继续改 Builder，已构建的客户端会怎样？要一份不受影响的基线该用哪个方法？（§2.3、§2.4）
8. Spring AI 的 `timeout` 默认值是多少、映射到 SDK 的哪个超时字段？60 秒的超时对一条超过 60 秒的流式回答意味着什么？（§4.3）

下一篇我们将更深入地分析 Advisor 执行链的拦截原理。
