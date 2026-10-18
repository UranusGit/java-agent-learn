# Spring AI 框架入门

> **定位**：从零搭建第一个 Spring AI 2.0 项目，理解框架架构、核心 API、配置方式。读完这篇，你能跑通一个最小可用的 AI 对话应用。
>
> **读者画像**：有 Spring Boot 经验的 Java 开发者，第一次使用 Spring AI。
>
> **前置阅读**：[00-Agent 核心概念](00-Agent核心概念.md)。


## 1. Spring AI 是什么

Spring AI 是 Spring 官方的 AI 应用开发框架。它的目标用一句话概括：

> **Connecting your enterprise Data and APIs with AI Models——把你的企业数据和 API 与 AI 模型连接起来。**

它不是 LangChain 的 Java 翻译版，而是一个基于 Spring 设计哲学的 AI 框架——可移植、可组合、Spring 原生。

### 1.1 核心能力一览

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph SpringAI["Spring AI 2.0 核心能力"]
        CC["ChatClient<br/>流畅 API"]
        AD["Advisor 链<br/>拦截器模式"]
        TC["Tool Calling<br/>工具调用"]
        CM["ChatMemory<br/>会话记忆"]
        RAG["RAG<br/>检索增强"]
        SO["Structured Output<br/>结构化输出"]
        VS["VectorStore<br/>向量存储"]
        MCP["MCP<br/>模型上下文协议"]
        OBS["Observability<br/>可观测性"]
    end

    style SpringAI fill:#e8f5e9
```

| 能力 | 作用 | 版本 |
|------|------|------|
| ChatClient | 与 LLM 对话的流畅 API | 2.0.0 |
| Advisor 链 | 拦截器模式增强对话流程 | 2.0.0 |
| Tool Calling | 让 LLM 调用 Java 方法 | 2.0.0 |
| ChatMemory | 多轮对话记忆管理 | 2.0.0 |
| RAG | 检索增强生成（知识库问答） | 2.0.0 |
| Structured Output | LLM 输出直接映射为 Java 对象 | 2.0.0 |
| VectorStore | 统一的向量数据库抽象 | 2.0.0 |
| MCP | Model Context Protocol 集成 | 2.0.0 |
| Observability | 基于 Micrometer 的原生可观测性 | 2.0.0 |

### 1.2 Spring AI 2.0 的新特性

Spring AI 2.0（2026 年 6 月 GA）相比 1.x 有重大升级：

- **统一 Tool Calling**：合并了 `FunctionCallback` 和 `ToolCallback` 为统一的 `@Tool` API
- **Advisor 循环支持**：Advisor 链支持循环（looping），实现 Agent 自我纠错
- **渐进式工具发现**（Progressive Tool Discovery）：工具按需加载，避免上下文爆炸
- **自纠错结构化输出**：JSON Schema 验证失败自动重试
- **MCP 原生集成**：开箱即用的 MCP 客户端和服务端
- **增强的可观测性**：全链路 Observation，gen_ai 语义约定

> **来源**：[Spring AI 2.0.0 GA Available Now](https://spring.io/blog/2026/06/12/spring-ai-2-0-0-GA-available-now)


## 2. 项目搭建

### 2.1 pom.xml 依赖

本项目的依赖栈：

```xml
<parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.1.0</version>
</parent>

<properties>
    <maven.compiler.source>21</maven.compiler.source>
    <maven.compiler.target>21</maven.compiler.target>
    <spring-ai.version>2.0.0</spring-ai.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-bom</artifactId>
            <version>${spring-ai.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <!-- 响应式 Web 框架 -->
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-webflux</artifactId>
    </dependency>
    <!-- OpenAI 模型集成（含 DeepSeek 兼容） -->
    <dependency>
        <groupId>org.springframework.ai</groupId>
        <artifactId>spring-ai-starter-model-openai</artifactId>
    </dependency>
    <!-- Lombok -->
    <dependency>
        <groupId>org.projectlombok</groupId>
        <artifactId>lombok</artifactId>
    </dependency>
</dependencies>
```

**为什么选 WebFlux 而不是 Web MVC？**

Agent 应用的核心交互模式是**流式响应**——LLM 逐 token 输出，服务端逐 token 推送给前端。WebFlux 基于 Reactor 的 `Flux`/`Mono` 天然支持流式，而 Web MVC 是阻塞式的。

> **想深入？→ [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]**：何时选 WebFlux 何时选 MVC 的完整对比。

### 2.2 配置文件

`application.yml`：

```yaml
spring:
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}  # 从环境变量读取，不硬编码
      base-url: https://api.deepseek.com  # DeepSeek 兼容 OpenAI API
      chat:
        model: deepseek-chat  # 2.0.0 配置键直接是 chat.model（.options 中缀已废弃，javap 实证 OpenAiChatProperties.CONFIG_PREFIX = "spring.ai.openai.chat"）
        temperature: 0.7      # 0=确定, 1=随机
```

**关键配置说明**：

| 配置 | 说明 |
|------|------|
| `api-key` | **必须**从环境变量读取，禁止硬编码 |
| `base-url` | DeepSeek 使用 `https://api.deepseek.com`；OpenAI 默认 `https://api.openai.com` |
| `model` | 模型名称，DeepSeek 用 `deepseek-chat`，OpenAI 用 `gpt-4o` 等 |
| `temperature` | 0=最确定（适合代码生成），1=最随机（适合创意写作） |

**配置键规格表**（javap 实证：`OpenAiCommonProperties.CONFIG_PREFIX = "spring.ai.openai"`、`OpenAiChatProperties.CONFIG_PREFIX = "spring.ai.openai.chat"`，spring-ai-autoconfigure-model-openai-2.0.0）。这张表回答"这两个前缀下还有哪些键、类型与默认值是什么、不配会怎样"：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `spring.ai.openai.api-key` | String | 无默认（字段 nullable） | API 密钥；缺失时请求在鉴权阶段失败，必须 `${ENV_VAR}` 注入 |
| `spring.ai.openai.base-url` | String | 无默认（字段 nullable） | 服务地址；接 DeepSeek 等兼容端点必须显式设置 |
| `spring.ai.openai.timeout` | Duration | `60s`（常量 `DEFAULT_TIMEOUT`） | HTTP 请求超时 |
| `spring.ai.openai.max-retries` | int | `3`（常量 `DEFAULT_MAX_RETRIES`） | 传输层自动重试次数 |
| `spring.ai.openai.chat.model` | String | OpenAI SDK 的 `ChatModel.GPT_5_MINI`（源码 `DEFAULT_CHAT_MODEL`） | 模型名 |
| `spring.ai.openai.chat.temperature` | Double | null（不发送该参数，由服务端默认行为生效） | 采样温度 |
| `spring.ai.openai.chat.max-tokens` | Integer | null | 最大输出 Token |
| `spring.ai.openai.chat.top-p` | Double | null | 核采样阈值 |

> 前缀 `spring.ai.openai` 下还有 `credential`/`organization-id`/`proxy`/`custom-headers`/`connection-pool-metrics-enabled` 等连接项，`spring.ai.openai.chat` 下还有 `n`/`seed`/`stop`/`user`/`parallel-tool-calls`/`reasoning-effort` 等 20 余个选项键——均可在 `OpenAiChatProperties`（javap）中核对，用到时再查。

### 2.3 第一个 AI 应用

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
public class ChatController {

    private final ChatClient chatClient;

    // Spring AI 自动配置注入 ChatClient.Builder
    public ChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultSystem("你是一个专业的 Java 架构师助手。")
                .build();
    }

    // 同步调用——等待完整回复后返回
    @GetMapping("/chat")
    public String chat(@RequestParam String message) {
        return chatClient.prompt()
                .user(message)
                .call()
                .content();
    }

    // 流式调用——逐 token 返回（SSE = Server-Sent Events，服务器向浏览器单向持续推送的 HTTP 标准协议，机制详见 [教程 05-SpringAI核心机制/08-SSE流式通信]）
    @GetMapping(value = "/chat/stream", produces = "text/event-stream")
    public Flux<String> stream(@RequestParam String message) {
        return chatClient.prompt()
                .user(message)
                .stream()
                .content();
    }
}
```

**规格卡 · `ChatClient.Builder`**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"Builder 上能配哪些默认值、每个方法有几种重载"——上面代码用到的 `defaultSystem`/`build` 只是其中两个：

| 方法 | 重载数 | 作用 |
|------|--------|------|
| `defaultSystem(...)` | 4：`String` / `Resource` / `Resource, Charset` / `Consumer<PromptSystemSpec>` | 默认 System Message |
| `defaultUser(...)` | 4：同上四种形态 | 默认 User Message |
| `defaultOptions(ChatOptions.Builder)` | 1 | 默认模型选项（2.0.0 收 Builder，如 `OpenAiChatOptions.builder()`，不带 `.build()`） |
| `defaultAdvisors(...)` | 3：`Advisor...` / `Consumer<AdvisorSpec>` / `List<Advisor>` | 默认 Advisor 链 |
| `defaultTools(Object...)` | 1 | 默认工具（挂 `@Tool` 的对象） |
| `defaultToolCallbacks(...)` | 3：`ToolCallback...` / `List` / `ToolCallbackProvider...` | 默认 ToolCallback |
| `defaultToolContext(Map)` | 1 | 默认工具上下文数据 |
| `defaultTemplateRenderer(TemplateRenderer)` | 1 | 默认模板渲染器（默认 StringTemplate） |
| `build()` | — | 构建 `ChatClient`（之后不可再改 Builder） |

`ChatClient` 还有静态工厂 `create(chatModel)`（1/2/4 参，裸创建）与 `builder(chatModel)`（1/4/5 参，可指定 ObservationRegistry 等）——自动配置注入的 `ChatClient.Builder` 已带可观测性，业务代码统一走注入这条路。

启动前补两件第一次跑最容易漏的事：

① 把模型 Key 设为环境变量（上面 yaml 里 `${DEEPSEEK_API_KEY}` 占位符就从这里取值——Key 不进代码、不进 git）：

```bash
export DEEPSEEK_API_KEY="sk-你的key"   # 还没有 Key？到 https://platform.deepseek.com 注册获取
```

② 启动应用（Maven 编译并拉起 Spring Boot，控制台看到 `Started ... in ... seconds` 即就绪）：

```bash
mvn spring-boot:run
```

启动后测试（另开一个终端窗口，应用保持运行）：

```bash
# 同步调用
curl "http://localhost:8080/chat?message=什么是依赖注入"

# 流式调用
curl -N "http://localhost:8080/chat/stream?message=什么是依赖注入"
```


## 3. Spring AI 2.0 架构详解

### 3.1 分层架构

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 应用层["应用层（你的代码）"]
        APP["Controller / Service"]
    end

    subgraph API层["API 层（Spring AI 核心）"]
        CC["ChatClient<br/>流畅 API 入口"]
        ADV["Advisor 链<br/>拦截器/中间件"]
    end

    subgraph 抽象层["抽象层（接口）"]
        CM["ChatModel<br/>模型抽象"]
        EM["EmbeddingModel<br/>嵌入抽象"]
        VS["VectorStore<br/>向量存储抽象"]
        TC["ToolCallback<br/>工具抽象"]
        MEM["ChatMemory<br/>记忆抽象"]
    end

    subgraph 实现层["实现层（各提供商）"]
        OA["OpenAiChatModel"]
        AN["DeepSeekChatModel"]
        PG[("PgVector")]
        RD[("Redis")]
        CH[("Chroma")]
    end

    APP --> CC
    CC --> ADV
    ADV --> CM
    CM --> OA
    CM --> AN
    ADV --> VS
    VS --> PG
    VS --> RD
    VS --> CH

    style API层 fill:#e8f5e9
    style 抽象层 fill:#e3f2fd
    style 实现层 fill:#fff3e0
```

**关键设计**：你的业务代码只依赖 `ChatClient` 和抽象接口（`ChatModel`、`VectorStore`），不直接依赖任何具体提供商的实现。切换提供商只需改 pom 依赖和配置。

### 3.2 ChatClient：统一入口

`ChatClient` 是你 90% 时间都在用的 API。它是一个**流畅接口（Fluent API）**，类似 `WebClient` 和 `RestClient`：

```java
// 最简调用
String result = chatClient.prompt()
    .user("你好")
    .call()
    .content();

// 带系统消息
String result = chatClient.prompt()
    .system("你是一个 Python 专家")
    .user("写一个快速排序")
    .call()
    .content();

// 带工具
String result = chatClient.prompt()
    .user("北京天气怎么样？")
    .tools(new WeatherTools())
    .call()
    .content();

// 带记忆
String result = chatClient.prompt()
    .user("我叫张三")
    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "session-1"))
    .call()
    .content();

// 带结构化输出
record Weather(String city, int temperature, String condition) {}
Weather weather = chatClient.prompt()
    .user("返回北京的天气信息")
    .call()
    .entity(Weather.class);

// 流式输出
Flux<String> stream = chatClient.prompt()
    .user("写一首诗")
    .stream()
    .content();
```

**规格卡 · `prompt()` 调用链**（javap 实证，spring-ai-client-chat-2.0.0）。这张表回答"`prompt()` 返回的规格对象上能挂哪些东西"——上面 6 段示例覆盖了其中 5 个：

`chatClient.prompt()` 返回 `ChatClient.ChatClientRequestSpec`，链上可用方法：

| 方法 | 作用 | 终止/继续 |
|------|------|-----------|
| `user(...)` / `system(...)` | 追加 user / system 消息（各 4 种重载） | 继续链 |
| `tools(Object...)` / `toolCallbacks(...)` | 注册工具（`@Tool` 对象 / `ToolCallback`） | 继续链 |
| `advisors(Consumer<AdvisorSpec>)` | 调用级 Advisor 与参数（如 Memory 的 `CONVERSATION_ID`） | 继续链 |
| `options(ChatOptions.Builder)` | 调用级覆盖模型选项 | 继续链 |
| `messages(Message...)` | 直接追加消息对象 | 继续链 |
| `templateRenderer(TemplateRenderer)` | 替换本次调用的模板渲染器 | 继续链 |
| `call()` | 同步执行 → 返回 `CallResponseSpec`（`.content()`/`.chatResponse()`/`.entity(...)`） | **终止** |
| `stream()` | 流式执行 → 返回 `StreamResponseSpec`（`.content()`/`.chatResponse()`） | **终止** |

`call()` 与 `stream()` 是链上唯二的"出口"——之后取值方法的完整参数表见 [教程 00-Agent基础与核心/02-ChatClient与对话模型 §5]。

### 3.3 Advisor 链：一切增强的基石

Advisor 是 Spring AI 最核心的架构模式。所有增强能力（记忆、RAG、工具调用、日志、审计）都通过 Advisor 实现。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    REQ["用户请求"] -->|"进入链"| A1["Advisor 1<br/>（前置处理）"]
    A1 -->|"链内传递"| A2["Advisor 2<br/>（前置处理）"]
    A2 -->|"调用模型"| LLM["LLM 调用"]
    LLM -->|"返回响应"| A2b["Advisor 2<br/>（后置处理）"]
    A2b -->|"链内回传"| A1b["Advisor 1<br/>（后置处理）"]
    A1b -->|"输出响应"| RES["最终响应"]

    style LLM fill:#fce4ec
```

Spring AI 2.0 内置的 Advisor：

| Advisor | 作用 | 何时用 |
|---------|------|--------|
| `MessageChatMemoryAdvisor` | 自动注入会话历史 | 需要多轮对话时 |
| `QuestionAnswerAdvisor` | RAG 检索增强 | 需要知识库问答时 |
| `ToolCallingAdvisor` | 工具调用循环 | 注册了工具时（自动添加） |
| `SimpleLoggerAdvisor` | 日志记录 | 开发调试时 |
| `StructuredOutputValidationAdvisor` | 结构化输出校验重试 | 需要 JSON 输出时 |

```java
// 组合多个 Advisor
ChatClient client = ChatClient.builder(chatModel)
    .defaultSystem("你是客服助手")
    .defaultAdvisors(
        MessageChatMemoryAdvisor.builder(chatMemory).build(),
        QuestionAnswerAdvisor.builder(vectorStore).build(),
        new SimpleLoggerAdvisor()
    )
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

> **遇到阻塞？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]**：Advisor API 深入、自定义 Advisor、执行顺序。

### 3.4 可观测性：开箱即用

Spring AI 2.0 基于 Micrometer 提供原生可观测性，不需要额外配置：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    CC["ChatClient<br/>observation"] --> CM["ChatModel<br/>observation"]
    CM --> TO["Tool<br/>observation"]
    CM --> VS["VectorStore<br/>observation"]
    CM --> EM["EmbeddingModel<br/>observation"]

    TO --> PROM["Prometheus<br/>指标"]
    CM --> OTEL["OpenTelemetry<br/>链路追踪"]
    VS --> PROM

    style PROM fill:#fff3e0
    style OTEL fill:#e3f2fd
```

每个核心组件都自动发出 Micrometer Observation，包含：
- **Metrics**（指标）：调用次数、延迟、Token 使用量（`gen_ai.client.token.usage`）
- **Traces**（链路）：ChatClient → ChatModel → Tool → VectorStore 全链路 Span
- **gen_ai 语义约定**：符合 OpenTelemetry GenAI 语义规范的标准化属性

```yaml
# 开启可观测性（通常默认开启）
spring:
  ai:
    chat:
      client:
        observations:
          log-prompt: true      # 记录 Prompt 内容（生产环境慎用）
          log-completion: true   # 记录回复内容（生产环境慎用）
```

两个键**默认都是 `false`**（javap 实证：`ChatClientBuilderProperties.Observations`，配置前缀 `spring.ai.chat.client.observations`）——只有显式设为 `true` 才把 Prompt/回复全文记入观测数据，生产环境开启前先评估敏感信息合规风险。

> **遇到阻塞？→ [教程 11-企业级架构主干/03-全链路可观测性]**：全链路 Trace、gen_ai 语义约定、OTel 集成。

### 3.5 经典案例：从 demo 到企业形态（§2.3 的进化）

§2.3 的 `ChatController` 把 client 装配、system 提示、端点全挤在一个类里——demo 够用，企业里会撞上三堵墙：client 配置散落难维护、LLM 调用必遇 429/超时却无兜底、多个场景共用一个 client 互相污染。经典形态是把**装配收口到配置类、端点只做参数转换与流式输出**：

```java
// src/main/java/com/example/ai/config/AgentClientConfig.java
// 为什么集中装配：client 的 system/options 是全局策略，收口到配置类 = 策略一处可改、多场景互不污染
package com.example.ai.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class AgentClientConfig {

    // 面向用户对话的 client：@Primary 让"直接注入 ChatClient"拿到它
    @Bean
    @Primary
    ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是企业知识助手，只基于公司文档回答，不确定时明确告知用户。")
                .build();
    }

    // 面向审查场景的 client：温度 0 保证判定稳定——同一 Builder 注入两次，各自 build 互不影响
    @Bean
    ChatClient reviewClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是代码审查官，只输出问题清单，按严重程度排序。")
                .defaultOptions(OpenAiChatOptions.builder()
                        .temperature(0.0))   // 2.0.0：defaultOptions 收 Builder，不带 .build()
                .build();
    }
}
```

```java
// src/main/java/com/example/ai/controller/AgentController.java
// 端点职责收敛：只做参数转换 + SSE 输出；稳定性策略（重试/兜底）在流上声明
package com.example.ai.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;               // ★ 本步新增：限流退避重试

import java.time.Duration;

@RestController
public class AgentController {

    private final ChatClient chatClient;

    // 注入 @Primary 的对话 client；审查端点另注入 reviewClient（参数名匹配 Bean 名）
    public AgentController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    // SSE 流式 + 指数退避重试 + 兜底文案：生产里 429/网络抖动是必答题不是选修
    @GetMapping(value = "/agent/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<String>> stream(@RequestParam String question) {
        return chatClient.prompt()
                .user(question)
                .stream()
                .content()
                // 429/503 类瞬时错误退避重试 2 次（1s 起步翻倍），耗尽后才走兜底
                .retryWhen(Retry.backoff(2, Duration.ofSeconds(1)))
                .map(chunk -> ServerSentEvent.<String>builder().data(chunk).build())
                // 兜底文案替代异常堆栈：用户看到的是"稍后重试"，不是 500 白页
                .onErrorResume(e -> Flux.just(ServerSentEvent.<String>builder()
                        .data("（服务繁忙，请稍后重试）").build()));
    }
}
```

✅ 立即验证（替换 §2.3 的类后重启）：

```bash
curl -N "http://localhost:8080/agent/stream?question=一句话介绍Spring AI"
# 预期输出（SSE 逐帧，data: 后每帧一小段文本）：
# data:Spring
# data: AI
# data: 是
# data: Spring
# data: 官方的
# ...
```

一行失败排查：连不上报 `401` → 环境变量 `DEEPSEEK_API_KEY` 没生效（`echo $DEEPSEEK_API_KEY` 检查）；报 404 → `base-url` 少了或多了 `/v1` 路径。


## 4. Spring AI 与其他框架对比

| 维度 | Spring AI 2.0 | LangChain (Python) | LangChain4j |
|------|--------------|-------------------|-------------|
| 语言 | Java | Python | Java |
| 设计理念 | Spring 原生，DI/AOP/自动配置 | Pythonic，函数式组合 | LangChain 的 Java 翻译 |
| 可移植性 | 接口抽象，切换提供商改配置 | 接口抽象 | 接口抽象 |
| 可观测性 | Micrometer 原生集成 | 需要 LangSmith | 基础日志 |
| 流式响应 | WebFlux `Flux` 天然支持 | 异步生成器 | 基础支持 |
| 企业集成 | Spring Boot 生态全家桶 | 需要自己整合 | 有限 |
| 成熟度 | 2.0.0 GA（2026.06） | 成熟 | 1.x |

**选择 Spring AI 的理由**：如果你的技术栈已经是 Spring Boot，Spring AI 是唯一不需要学习新范式的选择。你用 `@RestController`、`@Service`、构造器注入的方式写 AI 应用，和你写普通 Web 应用完全一样。


## 5. 适用场景与不适用场景

### ✅ 适用场景

- 企业级 AI 应用，技术栈是 Spring Boot
- 需要流式响应的对话型应用
- 需要多模型切换的应用
- 需要与 Spring 生态（Security、Data、Cloud）深度集成

### ❌ 不适用场景

- 非 Java 技术栈（用 LangChain、LlamaIndex）
- 纯研究/实验性质（Python 生态更丰富）
- 需要极致性能、极低延迟（Spring Boot 启动慢、内存占用大）


## 6. 本章总结

| 概念 | 一句话 |
|------|--------|
| **Spring AI 2.0** | Spring 官方 AI 框架，Spring 原生、可移植、可组合 |
| **ChatClient** | 核心入口，流畅 API，90% 时间用它 |
| **Advisor 链** | 一切增强的基石，像中间件一样组装 Agent 能力 |
| **抽象层** | ChatModel / VectorStore / EmbeddingModel 等接口，切换实现改配置 |
| **WebFlux** | 流式响应的基石，`Flux<String>` 逐 token 推送 |
| **可观测性** | Micrometer 原生，Metrics + Traces + gen_ai 语义约定 |


## 7. 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. `spring.ai.openai.timeout` 和 `spring.ai.openai.max-retries` 不配置时默认是多少？（§2.2 配置键规格表）
2. `ChatClient.Builder` 的 `defaultSystem(...)` 一共有几种重载？要从 classpath 文件加载 system 提示该用哪个？（§2.3 规格卡）
3. `prompt()` 返回的链式规格上，哪两个方法是"出口"？它们各自返回什么？（§3.2 规格卡）
4. 为什么企业形态要把 client 装配收口到 `@Configuration` 类，而不是在 Controller 里现场 build？（§3.5）
5. `spring.ai.chat.client.observations.log-prompt` 默认开还是关？生产环境开它要权衡什么？（§3.4）

**下一篇**：[02-ChatClient 与对话模型](02-ChatClient与对话模型.md) — 深入 ChatClient API、Prompt 工程、SystemMessage。


> **想深入？→ [教程 05-SpringAI核心机制/01-ChatClient执行链源码.md]**：ChatClient 内部执行链的源码级解析。
> **想深入？→ [教程 03-WebFlux与响应式编程/01-Reactor核心]**：Mono/Flux 操作符全解，掌握响应式编程底座。
