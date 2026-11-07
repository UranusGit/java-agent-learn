# Spring AI 2.0 ChatClient 与消息 API 基准

> **定位**：本篇是全体系的 **ChatClient / 消息 / Prompt API 真实性基准**，覆盖 `ChatClient` 及其请求/响应规格、`Message` 体系、`Prompt`/`PromptTemplate`、`ChatClientRequest`/`ChatClientResponse`。只写本地 jar javap 实证过的签名，教学解释不在这里展开——ChatClient 的用法教学见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例]，Advisor 链的写法正本见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]。
>
> **版本锚**：Spring AI 2.0.0（本地 Maven 仓库 `spring-ai-client-chat` / `spring-ai-model` / `spring-ai-commons` / `spring-ai-template-st` 四个 jar，javap 复核于 2026-10-24；2026-11-08 增补复核 `ToolCallingAdvisor` 钩子/`AdvisorParams`/`UsageCalculator`/`JsonHelper`/`ChatClientBuilderConfigurer`）。**前置**：[教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]、[教程 23-SpringAI2-API基准/02-Tool与Observation真实API]。

## 1. ChatClient 接口

### 1.1 静态工厂与顶层方法

`org.springframework.ai.chat.client.ChatClient` 是接口，实例由静态工厂创建（javap 实证）：

| 方法 | 签名 | 说明 |
|------|------|------|
| `builder` | `static ChatClient.Builder builder(ChatModel)` | 最常用；observation 用 `ObservationRegistry.NOOP` |
| `builder` | `static Builder builder(ChatModel, ObservationRegistry, ChatClientObservationConvention, AdvisorObservationConvention)` | 自定义观测约定 |
| `builder` | `static Builder builder(ChatModel, ObservationRegistry, ChatClientObservationConvention, AdvisorObservationConvention, ToolCallingAdvisor.Builder<?>)` | 可替换工具调用 Advisor；**传非 null 的第 5 参时由调用方自行管理其 ToolCallingManager/观测装配**（源码实证）；多 ChatModel 官方装配形态见 §1.3 |
| `create` | 三个同名重载，内部 `= builder(...).build()` | 直接得到实例；需要链式默认配置时用 `builder` |
| `prompt()` | `ChatClientRequestSpec prompt()` | 空请求规格 |
| `prompt(String)` | `ChatClientRequestSpec prompt(String content)` | 源码实证内部 `new Prompt(content)`，等价于一条 UserMessage |
| `prompt(Prompt)` | `ChatClientRequestSpec prompt(Prompt prompt)` | 用现成 Prompt 起手 |
| `mutate()` | `ChatClient.Builder mutate()` | 复制当前 ChatClient 的默认设置，返回新 Builder |

**常见误用**：`ChatClient.create(model).prompt().user("...")` 能跑，但每次都要重复默认配置；需要默认 Advisor/System/工具时先 `builder(...)`，且 `mutate()` 返回的是 Builder，不是 `ChatClientRequestSpec`。

### 1.2 ChatClient.Builder 的方法集

| 方法 | 签名（省略返回 `ChatClient.Builder`） | 说明 |
|------|------|------|
| `defaultAdvisors` | `(Advisor...)` / `(List<Advisor>)` / `(Consumer<AdvisorSpec>)` | 默认 Advisor 链 |
| `defaultOptions` | `(ChatOptions.Builder)` | **收 Builder 不收成品**；请求期与 `ChatModel.getOptions()` 合并 |
| `defaultSystem` | `(String)` / `(Resource)` / `(Resource, Charset)` / `(Consumer<PromptSystemSpec>)` | 默认系统消息 |
| `defaultUser` | `(String)` / `(Resource)` / `(Resource, Charset)` / `(Consumer<PromptUserSpec>)` | 默认用户消息 |
| `defaultTemplateRenderer` | `(TemplateRenderer)` | 变量模板渲染器（默认 ST） |
| `defaultTools` | `(Object...)` | 推荐：@Tool POJO / ToolCallback / Provider 混合自动分派 |
| `defaultToolCallbacks` | `(ToolCallback...)` / `(List<ToolCallback>)` / `(ToolCallbackProvider...)` | **三个重载在 2.0.0 全部 `@Deprecated(forRemoval=true)`**，迁移到 `defaultTools` |
| `defaultToolContext` | `(Map<String, Object>)` | 默认工具上下文 |
| `clone` / `build` | `()` | 复制 Builder / 建实例 |

**常见误用**：`defaultOptions(OpenAiChatOptions.builder().build())` 编译不过——参数类型是 `ChatOptions.Builder`。源码实证（`DefaultChatClientUtils`）：请求最终 options = `chatModel.getOptions().mutate()` 再 `combineWith(自定义 Builder)`。**复制 options 实例的唯一手段是 `mutate()` 链式改 + `build()`**——2.0.0 起 options 严格不可变，`copy()` 与 `fromOptions()` 已删（官方 upgrade-notes），options getter 返回的集合也是不可变视图（改它抛 `UnsupportedOperationException`）。

### 1.3 多 ChatClient 的官方装配形态

自动装配只产**一个** `ChatClient.Builder` Bean（`@Scope("prototype")` + `@ConditionalOnMissingBean`，javap 实证 `ChatClientAutoConfiguration`）——prototype 意味着**每个注入点拿到的是新 Builder 实例**，同型多 ChatClient 直接复用它即可（官方 chatclient.adoc「Multiple ChatClients」）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatClientConfig {

    @Bean
    ChatClient defaultChatClient(ChatClient.Builder builder) {   // prototype：每次注入都是新 Builder
        return builder.build();
    }

    @Bean
    ChatClient customChatClient(ChatClient.Builder builder) {    // 复用同一自动装配面，只覆盖默认系统提示
        return builder.defaultSystem("You are a helpful assistant.").build();
    }
}
```

**多 ChatModel 时**（如 OpenAI + Anthropic 并存），`ChatClient.create(chatModel)` / `builder(chatModel)` 一行起步很诱人，但官方明说它**绕过了自动装配的 `ChatClient.Builder`——观测（ObservationRegistry/约定）与全部 `ChatClientBuilderCustomizer` Bean 都被忽略**。正解 = 注入 `ChatClientBuilderConfigurer` 再装配（javap 实证：类在构件 **spring-ai-autoconfigure-model-chat-client**，包 `org.springframework.ai.model.chat.client.autoconfigure`；公开方法 `ChatClient.Builder configure(ChatClient.Builder)`，内部按序应用 customizer 并接好观测，镜像自动装配的内部动作）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
// 该类在 spring-ai-autoconfigure-model-chat-client 构件，pom 引 starter 后即可注入
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientBuilderConfigurer;

@Bean
ChatClient gatewayChatClient(ChatModel chatModel, ChatClientBuilderConfigurer configurer) {
    // create()/builder(model) 绕过自动装配 → 观测与 customizer 失效；
    // 注入 configurer.configure(builder) 才能把它们接回来
    return configurer.configure(ChatClient.builder(chatModel)).build();
}
```

配套定制钩子规格（javap 实证，均在 spring-ai-client-chat 的 `org.springframework.ai.chat.client` 包）：

| 类型 | 签名 | 说明 |
|------|------|------|
| `ChatClientBuilderCustomizer` | `void customize(ChatClient.Builder chatClientBuilder)` | 2.0 正道；声明 Bean 即被 configurer 收集应用 |
| `ChatClientCustomizer` | `void customize(ChatClient.Builder chatClientBuilder)` | **同签名旧接口，`@Deprecated(since="2.0.0", forRemoval=true)`**，整改一律换 BuilderCustomizer |
| `ChatClientBuilderConfigurer` | `ChatClient.Builder configure(ChatClient.Builder builder)` | 自动装配产出（`@ConditionalOnMissingBean`）；多 ChatModel 手工装配时注入它 |

**常见误用**：多 ChatModel 场景不标 `@Primary`——自动装配的 `ChatClient.Builder` 依赖单一 `ChatModel`，出现两个 ChatModel Bean 时 Spring 无法消歧（官方口径：给一个 ChatModel/ChatClient 标 `@Primary`，或自定义 `ChatClient.Builder` Bean 覆盖自动装配）；以及把观测丢了才发现要用 configurer——`create(model)` 起步的 demo 代码直接搬进多模型工程是高频事故。

## 2. ChatClientRequestSpec：一次请求的装配面

`ChatClient.ChatClientRequestSpec` 全部方法（javap 实证，返回类型均为 `ChatClientRequestSpec`，除注明外）：

| 方法 | 参数 | 说明 |
|------|------|------|
| `mutate` | `()` → `ChatClient.Builder` | 复制当前默认设置 |
| `advisors` | `(Consumer<AdvisorSpec>)` / `(Advisor...)` / `(List<Advisor>)` | 本次调用的 Advisor |
| `messages` | `(Message...)` / `(List<Message>)` | 追加消息 |
| `options` | `<B extends ChatOptions.Builder<?>> (B)` | **只收 Builder**；与模型默认 options 合并 |
| `tools` | `(Object...)` | @Tool POJO / ToolCallback / Provider 统一入口 |
| `toolCallbacks` | `(ToolCallback...)` / `(List<ToolCallback>)` / `(ToolCallbackProvider...)` | **三个重载在 2.0.0 全部 `@Deprecated(forRemoval=true)`**，改用 `tools(Object...)` |
| `toolContext` | `(Map<String, Object>)` | 工具上下文 |
| `system` | `(String)` / `(Resource)` / `(Resource, Charset)` / `(Consumer<PromptSystemSpec>)` | 系统消息 |
| `user` | `(String)` / `(Resource)` / `(Resource, Charset)` / `(Consumer<PromptUserSpec>)` | 用户消息 |
| `templateRenderer` | `(TemplateRenderer)` | 本次模板渲染器 |
| `call` | `()` → `CallResponseSpec` | 同步调用 |
| `stream` | `()` → `StreamResponseSpec` | 流式调用 |

**消息顺序由框架固定**（`DefaultChatClientUtils` 源码实证）：`system` 文本 → `messages(...)` → `user` 文本。`PromptUserSpec` 有 `text/params/param/media/metadata`；`PromptSystemSpec` 有 `text/params/param/metadata`（无 `media`）。

```mermaid
sequenceDiagram
    participant U as 业务代码
    participant CC as ChatClient
    participant RS as ChatClientRequestSpec
    participant CS as CallResponseSpec
    participant M as ChatModel
    U->>CC: builder(model).defaultXxx(...).build()
    U->>CC: prompt()
    CC-->>U: ChatClientRequestSpec
    U->>RS: system(...) → messages(...) → user(...)
    Note over RS: 消息顺序固定：system → messages → user
    U->>RS: call()
    RS-->>U: CallResponseSpec
    U->>CS: entity(Person.class)
    CS->>M: call(Prompt)
    M-->>CS: ChatResponse
    CS-->>U: Person 实体
```

读图引导：先看装配面的消息顺序固定为 `system → messages → user`，再看 `call()` 之后落到同步 `CallResponseSpec`；`entity(...)` 在返回前完成结构化转换，`content()` 则直接给 `String`——流式侧对应 `StreamResponseSpec`，且没有 `entity()`。

**常见误用**：`prompt().options(OpenAiChatOptions.builder().build())` 编译不过（泛型上界是 Builder）；`system()` 调多次不会“追加”，最终只保留装配面上的系统文本。

## 3. 响应规格

### 3.1 CallResponseSpec（同步）

| 方法 | 返回类型 | 说明 |
|------|---------|------|
| `content()` | `String` | **直接返回字符串**，不是 `Mono<String>`；无结果时为 `null` |
| `chatResponse()` | `ChatResponse` | 完整模型响应（generations + metadata） |
| `chatClientResponse()` | `ChatClientResponse` | 带 Advisor 上下文的响应 |
| `entity(Class<T>)` / `entity(Class<T>, Consumer<EntityParamSpec>)` | `T` | Bean 输出转换 |
| `entity(ParameterizedTypeReference<T>[, Consumer<EntityParamSpec>])` | `T` | 泛型容器 |
| `entity(StructuredOutputConverter<T>[, Consumer<EntityParamSpec>])` | `T` | 自定义转换器 |
| `responseEntity(...)` | `ResponseEntity<ChatResponse, T>` | 同时拿响应元数据与实体，6 个重载与 `entity` 一一对应 |

`EntityParamSpec` 只有 `useProviderStructuredOutput()` 与 `validateSchema()` 两个方法（详见 [23/02 §2]）。`entity(...)` 在响应内容为 `null` 时返回 `null`，不抛异常。

**常见误用**：`content()` 写成 `Mono<String>` 或 `.block()`；同步 `call()` 已经阻塞，不需要也不应该在 EventLoop 上再包 Mono。

### 3.2 StreamResponseSpec（流式）

| 方法 | 返回类型 |
|------|---------|
| `content()` | `Flux<String>` |
| `chatResponse()` | `Flux<ChatResponse>` |
| `chatClientResponse()` | `Flux<ChatClientResponse>` |

**版本差异**：`StreamResponseSpec` **没有** `entity()`——结构化输出只能走同步 `call()`，或自己在流上聚合并用 `BeanOutputConverter` 转换。

### 3.3 Usage 用量：工具循环的累计语义

读取路径（`Usage` 接口完整规格表见 [教程 23-SpringAI2-API基准/04-模型媒体与RAG API基准 §1.3]）：

```java
ChatResponse response = chatClient.prompt("查一下巴黎天气")
        .tools(new WeatherTools())
        .call()
        .chatResponse();

Usage usage = response.getMetadata().getUsage();   // ChatResponseMetadata.getUsage()
```

**累计语义（官方 usage-handling 实证口径，2.0 生效）**：经过工具调用循环的响应，`getUsage()` 报告的是**循环内每一次模型调用的累计值**，不是最后一次——一次带工具调用的对话至少两次模型调用，返回值就是两次之和。两个直接推论：

- **累计后 `getNativeUsage()` 返回 `null`**——供应商原生用量对象无法跨响应合并，只有单次调用才保留；要读原生明细（如 OpenAI 的 `cachedTokens`），从单次 `ChatModel.call()` 读，不要从多步 `ChatClient` 交换里读。
- **自定义循环 advisor 的累计要手动做**：2.0.0 的工具函数是 `UsageCalculator.getCumulativeUsage(...)`（javap + sources 实证，`org.springframework.ai.support`，spring-ai-model 构件）：

| 方法 | 签名 | 说明 |
|------|------|------|
| `getCumulativeUsage` | `static Usage getCumulativeUsage(Usage currentUsage, @Nullable ChatResponse previousChatResponse)` | **把上一轮响应的用量累加进当前用量**（prompt/completion/total + 缓存读/写两项；任一侧为 null 的缓存项按 null 保留）；返回 `DefaultUsage`，其 `getNativeUsage()` 固定为 `null`——这正是"累计后原生用量丢失"的机制源头；第二参为 null 时原样返回 currentUsage |
| `isEmpty` | `static boolean isEmpty(@Nullable Usage usage)` | null 或 totalTokens==0 时为 true |

**版本边界**：`UsageAccumulator` 与 `UsageCalculator.accumulateResponseUsage(...)` 是 **⚠2.0.1+ 形态，2.0.0 jar 不存在**（本地 spring-ai-model 2.0.0 类清单实证）——2.0.0 代码一律用上表 `getCumulativeUsage`，不写后者签名。

## 4. 消息类型体系

```mermaid
classDiagram
    class Content {
        <<interface>>
        +getText() String
        +getMetadata() Map
    }
    class MediaContent {
        <<interface>>
        +getMedia() List
    }
    class Message {
        <<interface>>
        +getMessageType() MessageType
    }
    class AbstractMessage
    class UserMessage
    class SystemMessage
    class AssistantMessage
    class ToolResponseMessage
    Content <|-- Message
    Content <|-- MediaContent
    Message <|-- AbstractMessage
    AbstractMessage <|-- UserMessage
    AbstractMessage <|-- SystemMessage
    AbstractMessage <|-- AssistantMessage
    AbstractMessage <|-- ToolResponseMessage
    MediaContent <|.. UserMessage
    MediaContent <|.. AssistantMessage
```

### 4.1 接口与枚举

| 类型 | 方法 | 说明 |
|------|------|------|
| `org.springframework.ai.content.Content` | `String getText()`、`Map<String,Object> getMetadata()` | 内容最小契约（在 commons jar） |
| `org.springframework.ai.chat.messages.Message` | `MessageType getMessageType()`，继承 `Content` | 消息契约 |
| `MessageType` | `USER` / `ASSISTANT` / `SYSTEM` / `TOOL`；`String getValue()` | 值是 `"user"/"assistant"/"system"/"tool"`；源码注释里的 FUNCTION 是旧称，枚举值叫 `TOOL` |
| `AbstractMessage` | `getText()` / `getMetadata()` / `getMessageType()` | 四个实现类的公共父类 |

### 4.2 四个实现类

| 类 | 公开构造器 | Builder 方法 |
|----|-----------|-------------|
| `UserMessage` | `(String)`、`(Resource)` | `text(String)` / `text(Resource)` / `media(List<Media>)` / `media(Media...)` / `metadata(Map)` / `build()` |
| `SystemMessage` | `(String)`、`(Resource)` | `text(String)` / `text(Resource)` / `metadata(Map)` / `build()`（**无 media**） |
| `AssistantMessage` | 只有 `(String)`；完整构造器是 `protected` | `content(String)` / `properties(Map)` / `toolCalls(List<ToolCall>)` / `media(List<Media>)` / `build()`；静态 `builder()` 返回 `Builder<?>` |
| `ToolResponseMessage` | 无公开构造器（`protected`） | `responses(List<ToolResponse>)` / `metadata(Map)` / `build()`；必须 `builder()` |

**常见误用**：`new UserMessage("文字", mediaList)` 不存在——带图片/文件必须走 `UserMessage.builder().text(...).media(...)`；`new ToolResponseMessage(...)` 编译不过，构造器是 `protected`。

### 4.3 工具调用载荷（两个 record）

| record | 组件 | 说明 |
|--------|------|------|
| `AssistantMessage.ToolCall` | `(String id, String type, String name, String arguments)` | 模型请求调用的工具；`arguments` 是 JSON 字符串 |
| `ToolResponseMessage.ToolResponse` | `(String id, String name, String responseData)` | 工具执行结果回填；`id` 对应 `ToolCall.id()` |

**常见误用**：`ToolResponse.id` 与 `ToolCall.id` 必须对齐；自己拼 JSON 字符串做 `arguments` 时注意转义，优先用 Jackson 序列化（[铁律 8]）。

## 5. Prompt 与 PromptTemplate

### 5.1 Prompt

| 成员 | 签名 | 说明 |
|------|------|------|
| 构造器 | `(String)` / `(Message)` / `(List<Message>)` / `(Message...)` | 纯消息 |
| 构造器 | `(String, ChatOptions)` / `(Message, ChatOptions)` / `(List<Message>, ChatOptions)` | 消息 + options |
| 读取 | `getContents()` / `getInstructions()` / `getOptions()` | 文本 / 消息列表 / 选项 |
| 读取 | `getSystemMessage()` / `getUserMessage()` / `getSystemMessages()` / `getUserMessages()` / `getLastUserOrToolResponseMessage()` | 便捷取消息 |
| 复制 | `copy()` / `mutate()` → `Prompt.Builder` | 不可变式复制 |
| 增强 | `augmentSystemMessage(Function<SystemMessage,SystemMessage>)` / `(String)`；`augmentUserMessage(...)` 同两形态 | **返回新 Prompt**；`String` 形态是替换文本，不是追加 |
| 静态 | `static Prompt.Builder builder()` | Builder：`content(String)` / `messages(...)` / `chatOptions(ChatOptions)` / `build()` |

**常见误用**：把 `augmentSystemMessage("请补充…")` 当作"在原有系统提示后追加"——源码实证它用 `systemMessage.mutate().text(newSystemText)` **整体替换**；要追加请用 Function 形态自行拼接。

### 5.2 PromptTemplate

| 成员 | 签名 | 说明 |
|------|------|------|
| 构造器 | `(String)` / `(Resource)` | 默认渲染器 = `StTemplateRenderer`（需 `spring-ai-template-st` 在 classpath） |
| 变量 | `add(String, Object)` | 写入内部变量表（可变） |
| 渲染 | `render()` / `render(Map<String,Object>)` | 后者在已有变量上合并 |
| 造消息 | `createMessage()` / `createMessage(List<Media>)` / `createMessage(Map)` | 默认产出 `UserMessage` |
| 造 Prompt | `create()` / `create(ChatOptions)` / `create(Map)` / `create(Map, ChatOptions)` | 渲染后包成 Prompt |
| 复制/静态 | `mutate()` / `static builder()` | Builder：`template(String)` / `resource(Resource)` / `variables(Map)` / `renderer(TemplateRenderer)` / `build()` |

**常见误用**：模板里的 `{name}` 没有提供变量时，默认 ST 渲染器 `ValidationMode.THROW` 会抛 `IllegalStateException: Not all variables were replaced in the template`——这不是静默留空。`template` 与 `resource` 二选一，同时设置 `build()` 抛 `IllegalArgumentException`。

### 5.3 其他模板

| 类 | 构造/创建 | 说明 |
|----|----------|------|
| `SystemPromptTemplate` | `(String)` / `(Resource)` / `static builder()` | `createMessage()` 产出 `SystemMessage` |
| `ChatPromptTemplate` | `(List<PromptTemplate>)` | 多消息模板；`createMessages()` / `create()`；**无 builder** |
| `TemplateRenderer` | 接口 | 自定义渲染器的扩展点；`NoOpTemplateRenderer` 不做替换 |

## 6. ChatClientRequest / ChatClientResponse

| 类型 | 组件 | Builder | 说明 |
|------|------|---------|------|
| `ChatClientRequest`（record） | `Prompt prompt()`、`Map<String,Object> context()` | `prompt(Prompt)` / `context(Map)` / `context(String,Object)` / `build()`；另有 `copy()`、`mutate()`、`static builder()` | Advisor 链上的请求；`context()` 跨 Advisor 传键值（框架装配时用 `ConcurrentHashMap`） |
| `ChatClientResponse`（record） | `ChatResponse chatResponse()`、`Map<String,Object> context()` | `chatResponse(ChatResponse)` / `context(Map)` / `context(String,Object)` / `build()` | Advisor 链上的响应 |

**常见误用**：`new ChatClientRequest(...)` 虽存在（record 规范构造器），但业务代码应使用 `builder()`/`mutate()`；`context()` 返回 `Map<String,Object>`，不是 Reactor `Context`。

## 7. 全局替换规则

| 从（旧/虚构） | 到（2.0.0 基准） |
|--------------|-----------------|
| `ChatClient.create(...)` 后重复堆默认配置 | `ChatClient.builder(...).defaultXxx(...).build()`，换配置用 `mutate()` |
| `defaultOptions(选项成品)` | `defaultOptions(选项.Builder)` |
| `.options(选项成品)` | `.options(选项.Builder)` |
| `call().content()` 当 `Mono<String>` | 同步 `String`（可空） |
| `stream().content()` 当 `String` | `Flux<String>` |
| `new UserMessage(text, mediaList)` | `UserMessage.builder().text(...).media(...).build()` |
| `new ToolResponseMessage(...)` | `ToolResponseMessage.builder().responses(...).build()` |
| `MessageType.FUNCTION` | `MessageType.TOOL` |
| `options.copy()` / `fromOptions(旧选项)` | `options.mutate().xxx(...).build()`（2.0.0 Options 严格不可变，`copy()`/`fromOptions()` 已删） |
| `PromptTemplate` 缺变量静默留空 | 默认抛 `IllegalStateException`，显式补变量 |
| `augmentSystemMessage(String)` 当追加 | 它是替换；追加用 Function 形态 |

### 7.1 JSON 门面：JsonHelper / JacksonUtils（ModelOptionsUtils 的 JSON 方法已删）

2.0.0 的 JSON 序列化/反序列化有了统一门面，且底层换到 **Jackson 3**（签名里的 `tools.jackson.*` 命名空间，区别于 Jackson 2 的 `com.fasterxml.*`）。四个相关类的 2.0.0 真实现状（javap 实证）：

| 类 | 构件 / 包 | 2.0.0 现存成员 | 说明 |
|------|------|------|------|
| `JsonHelper` | spring-ai-commons / `org.springframework.ai.util` | 构造器 `()`（用共享 mapper）与 `(JsonMapper)`；`fromJson(String, Class<T>)` / `fromJson(String, Type)` / `fromJson(String, ParameterizedTypeReference<T>)`；`fromJsonToMap(String)`；`toJson(Object)` / `toJson(Object, boolean)`；`convertFromMap(Map, Class<T>)` / `convertFromMap(Map, ParameterizedTypeReference<T>)`；`convertToMap(Object)`；`convertToTypedObject(Object, Class<?>)` | **官方定位的 canonical JSON 门面**；实例级（可注入自定义 mapper） |
| `JacksonUtils` | spring-ai-commons / 同上 | `static JsonMapper getDefaultJsonMapper()`；`static List<JacksonModule> instantiateAvailableModules()` | 共享预配置 `JsonMapper`（Jackson 3 类型） |
| `JsonParser` | **spring-ai-model** / `org.springframework.ai.util.json` | `static getJsonMapper()` / `fromJson(String, Class<T>)` / `fromJson(String, Type)` / `fromJson(String, TypeReference<T>)` / `toJson(Object)` / `toTypedObject(Object, Class<?>)` | 2.0.0 **仍存在**（静态工具类）；官方升级说明已定位 JsonHelper 为正道，新代码用 JsonHelper |
| `ModelOptionsUtils` | spring-ai-model / `org.springframework.ai.model` | **仅剩 `static <T> T mergeOption(T, T)` 一个方法** | 1.x 的全部 JSON 成员已删——模型 options 不再直接依赖 Jackson |

被删成员的迁移对照（官方 upgrade-notes 删员清单 + 2.0.0 jar 逐一复核落点）：

| 1.x `ModelOptionsUtils` 成员（已删） | 2.0.0 正确落点 |
|------|------|
| `JSON_MAPPER` 常量 | `JacksonUtils.getDefaultJsonMapper()` |
| `jsonToMap(String)` | `jsonHelper.fromJsonToMap(json)` |
| `jsonToObject(String, Class<T>)` | `jsonHelper.fromJson(json, type)` |
| `toJsonString(Object)` | `jsonHelper.toJson(object)` |
| `getJsonSchema(Type)` | `JsonSchemaUtils.getJsonSchema(type)`（`org.springframework.ai.util.json.schema`，spring-ai-model；2.0.0 仅此一个 `getJsonSchema` 重载，另有 `hoistDefsToRoot` / `ensureValidInputSchema`） |

**常见误用**：照抄新版官方文档的迁移表——`JsonSchemaUtils.getJsonSchema(Type, boolean)` 双参重载与 `toUpperCaseTypeValues(...)` 是 **⚠2.0.1+ 形态，2.0.0 编译不过**；以及继续 import 已删的 `ModelOptionsUtils.toJsonString(...)`（2.0.0 jar 里没有这些方法）。

## 8. 总结与自测

| 概念 | 一句话 |
|------|--------|
| ChatClient | 接口 + 静态 `builder()/create()`；`mutate()` 复制默认设置 |
| 多 ChatClient | 复用 prototype `ChatClient.Builder`；多 ChatModel 注入 `ChatClientBuilderConfigurer.configure(builder)`，`create(model)` 丢观测 |
| 请求规格 | `system → messages → user` 固定顺序；options/tools 都收 Builder/混合对象 |
| 响应规格 | 同步 `content()` 是 `String`；流式是 `Flux<String>`；`entity()` 仅同步侧 |
| Usage 累计 | 工具循环返回多轮累计值；累计后 `getNativeUsage()` 为 null；手动累计用 `UsageCalculator.getCumulativeUsage`（`UsageAccumulator` 是 ⚠2.0.1+） |
| 消息体系 | `Content → Message → AbstractMessage → 四实现`；媒体只走 Builder |
| Prompt | 不可变式 `augment*`；String 形态是替换不是追加 |
| PromptTemplate | 默认 ST 渲染，缺变量抛异常；Builder 的 template/resource 二选一 |
| 请求/响应 | 两个 record + Builder，`context()` 是普通 Map |
| JSON 门面 | `JsonHelper`（canonical）+ `JacksonUtils.getDefaultJsonMapper()`，Jackson 3 命名空间；`ModelOptionsUtils` 只剩 `mergeOption` |

**合上书自测**：

1. `ChatClient.Builder.defaultOptions(...)` 的参数为什么是 Builder 而不是 `ChatOptions`？
2. `ChatClientRequestSpec` 里 `system`、`messages`、`user` 的最终消息顺序是什么？由哪段源码决定？
3. `CallResponseSpec.content()` 与 `StreamResponseSpec.content()` 的返回类型各是什么？空结果时前者返回什么？
4. `new UserMessage(text, mediaList)` 为什么编译不过？带媒体消息的标准写法是什么？
5. `Prompt.augmentSystemMessage("新文本")` 是追加还是替换？要追加应怎么写？
