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

Spring AI 2.0 的能力可以归成九项，一张表看全（版本均为 2.0.0）：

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

### 1.3 为什么需要框架：手写 HTTP 的长路 vs ChatClient 的一行

先说清楚一句话：**LLM API 就是一个 HTTP 接口**，不用任何框架也能调通。那框架到底替你做了什么？拿最小的"问一句你好"做样例，先看不带框架的版本：

```mermaid
sequenceDiagram
    autonumber
    participant C as 你的 Controller
    participant H as HTTP 客户端
    participant API as LLM API

    C->>C: 手拼请求体（model / messages / temperature…）
    C->>H: 设置 Authorization、超时、重试
    H->>API: POST /chat/completions
    API-->>H: 响应 JSON 或 SSE 流
    H-->>C: 原始字节
    C->>C: 手动解析正文，或逐行解析 data:
    Note over C: 换一家供应商 = 重写 URL、<br/>字段名、错误码处理
```

第一张图的结果是"每一步都得自己写"：胶水代码散在业务里，换供应商就是一次重写。

同一个请求走 Spring AI：

```mermaid
sequenceDiagram
    autonumber
    participant C as 你的 Controller
    participant CC as ChatClient
    participant CM as OpenAiChatModel
    participant API as LLM API

    C->>CC: prompt().user("你好").call().content()
    CC->>CM: 组装好的 Prompt（system / user 消息）
    CM->>API: HTTPS POST（请求体由框架生成）
    API-->>CM: 响应 JSON 或 SSE 流
    CM-->>CC: ChatResponse（已解析）
    CC-->>C: String（已取正文）
```

读图要点：

- 第二张图里"少掉"的步骤没有消失——手拼请求体、鉴权、解析 SSE、错误码处理全部收编进了 `ChatClient` 与 `OpenAiChatModel` 内部。框架省下的不是一行代码，而是**每家供应商都不一样的胶水代码**。
- 链路边界没变：最终还是同一条 HTTPS 请求打到同一个端点，所以排查问题时"看 HTTP 原始报文"依然有效（§2.4 坑③就是靠这个思路定位的）。
- 换 DeepSeek 这类 OpenAI 兼容供应商，只改 `base-url` 与 `model` 两个配置，图的形状一步不动——这正是 §2.2 那份配置的由来。

### 1.4 一次对话请求的全流程

把 §1.3 第二张图的每一站展开，就是 Spring AI 一次对话请求的完整链路。后文所有 API 都长在这条链上，先建立"心里有数"：

```mermaid
sequenceDiagram
    autonumber
    actor U as 浏览器 / curl
    participant CTL as ChatController
    participant CC as ChatClient
    participant ADV as Advisor 链
    participant CM as OpenAiChatModel
    participant API as LLM API

    U->>CTL: GET /chat/stream?message=你好
    CTL->>CC: prompt().user("你好").stream().content()
    CC->>ADV: 前置处理（记忆 / RAG / 日志；未挂则直通）
    ADV->>CM: 组装好的 Prompt
    CM->>API: HTTPS POST /chat/completions（流式）
    API-->>CM: 逐 token 的 SSE 数据块
    CM-->>CC: Flux<ChatResponse>
    CC-->>CTL: Flux<String>
    CTL-->>U: SSE 帧（data: 你 / data: 好 …）
```

读图三个要点：

- 你亲手写的只有前三站：Controller 接请求、ChatClient 组装调用、配置一个 ChatModel（§2.3 的 `ChatController` 就是第 1-2 站）；`OpenAiChatModel` 和 SDK 是 starter 自动装进来的。
- Advisor 链（第 3-4 步）现在是"直通"，挂上记忆/RAG/日志后就变成多站中转——它是后文所有增强能力的统一挂点（§3.3）。
- `call()` 与 `stream()` 是**同一条链的两个出口**：前面的组包完全相同，差别只在第 5-8 步的数据形态（一次性返回 vs 逐 chunk 返回）。

一问自查：一次对话请求里，哪几站是框架提供的、哪几站是你必须写的？（答：你写 Controller + ChatClient 调用 + ChatModel 配置；组包、HTTP、解析、SSE 帧由框架与 WebFlux 提供。）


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
| `base-url` | DeepSeek 使用 `https://api.deepseek.com`；OpenAI 属性键无默认值，不配时代码兜底 `https://api.openai.com/v1`（SDK 真默认含 `/v1` 段）——自设时必须自带 `/v1` 后缀，抄成不带 `/v1` 的裸域名会 404 |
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

**接着这张表回答下一个常见问题：这些参数在哪一层配？** `chat.temperature`/`chat.max-tokens` 这类写在 yaml 里的键是**全局默认**——这只 ChatClient 之后发出的每个请求都带着它。某一次调用想临时改（比如这一条要求判定稳定、想把温度归零），在调用链上用 `.options(OpenAiChatOptions.builder().temperature(0.0))` 做单次覆盖，不用动配置文件；§3.5 经典案例里 `reviewClient` 挂的 `defaultOptions(...)` 则是中间一层——按 client 设默认，一处装配管一个场景。至于 temperature 这些旋钮转了到底改变了什么、什么场景该取什么值，正本见 [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制]。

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
| `defaultToolCallbacks(...)` | 3：`ToolCallback...` / `List` / `ToolCallbackProvider...` | **已废弃**（2.0.0 `@Deprecated(forRemoval=true)`）——统一改走 `defaultTools` |
| `defaultToolContext(Map)` | 1 | 默认工具上下文数据 |
| `defaultTemplateRenderer(TemplateRenderer)` | 1 | 默认模板渲染器（默认 StringTemplate） |
| `build()` | — | 构建 `ChatClient`（之后不可再改 Builder） |

`ChatClient` 还有静态工厂 `create(chatModel)`（1/2/4 参，裸创建）与 `builder(chatModel)`（1/4/5 参，可指定 ObservationRegistry 等）——自动配置注入的 `ChatClient.Builder` 已带可观测性，业务代码统一走注入这条路。

> ★ 一致性补全（javap 复核，上表各重载数已逐条核对无误）：`Builder` 上另有 `clone()` 方法——`build()` 产出 client 后还想派生一个"默认值略不同"的 Builder，clone 一份再改即可，不必重新注入。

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

### 2.4 新手第一坑三连：抄来的依赖与配置为什么安静地错

§2.1–§2.3 的搭建动作里埋着三个坑，它们有个共同点：**出错的时候往往不响**——要么 Maven 照常构建、应用照常启动，要么启动成功了但行为不对。每个坑按"现场 → 机制 → 对策"讲，全部结论来自本地 jar/pom 实证（javap 反编译、直接读 BOM 与 starter 的 pom）。这三个坑与 02 篇讲过的三坑（content() 返回类型 / call 与 stream 双链 / system 替换）不重叠——那边是"调 API 时的坑"，这边是"跑起来之前的坑"。

#### 坑① 版本号写死 vs BOM——写死的版本会悄悄压过版本清单

**现场**：从旧博客抄依赖，把版本号也一并抄了下来——`spring-ai-starter-model-openai` 下面多出一行 `<version>1.0.0-M6</version>`（老博客时代的里程碑版本）。构建照样通过、应用照样启动，直到某天调一个 2.0.0 才有的方法，运行期抛 `NoSuchMethodError`；更隐蔽的形态：项目里一半 Spring AI jar 是旧版、一半是 BOM 给的 2.0.0，混装着带病运行，症状时好时坏。

**机制**：两件事叠加。第一，**Boot 的版本清单不管 Spring AI**——`spring-boot-dependencies-4.1.0.pom`（Boot 给自家全家桶统一定版本的总表）里一个 `org.springframework.ai` 条目都没有（grep 实证 0 命中），所以 Spring AI 的版本必须靠 §2.1 那段 `dependencyManagement` 导入的 `spring-ai-bom` 来管。BOM（Bill of Materials，物料清单）说白了就是一把版本总闸：清单内的依赖，版本都听它的。第二，**Maven 规则：依赖上显式写的 `<version>` 优先于 dependencyManagement**——你亲手写死的版本会压过总闸，而且不打任何警告。两件叠加：BOM 对"写死了版本"的依赖完全失效。

**对策**：BOM 清单内的 Spring AI 依赖一律**不写 `<version>`**（§2.1 的 pom 片段就是标准形态）；接手别人的项目，先用 `mvn dependency:tree -Dincludes='org.springframework.ai:*'` 看实际解析出的版本是否清一色 2.0.0。写死一个仓库里拉不到的老版本号，构建会当场失败——这种"响的错"反而是好事，真正危险的是拉得到了、混进来的静默形态。依赖治理的完整方法论（升级前 jar 实证 diff、防腐层隔离）见 [教程 11-企业级架构主干/21-依赖与版本升级治理]。

#### 坑② starter 拿错——裸模块没有自动配置，ChatClient.Builder 起不来

**现场**：看到依赖名叫 `spring-ai-openai`，觉得比带 starter 的"更精确"，就用它替换 §2.1 里的 `spring-ai-starter-model-openai`。Maven 解析正常、编译正常，启动当场失败——构造器注入 `ChatClient.Builder` 的地方报找不到该类型的 Bean。

**机制**：把两个 jar 拆开看就明白了。`spring-ai-openai` 是**裸模块**，只装 `OpenAiChatModel` 这些模型类，它的 jar 里**没有** `META-INF/spring/...AutoConfiguration.imports` 文件（jar tf 实证零命中）——而 Spring Boot 正是靠这个文件决定"哪些自动配置类生效"（自动配置 = 框架替你把 Bean 装好，你只管注入）。`spring-ai-starter-model-openai`（starter，起步依赖）则是一张**聚合清单**，它自己的 pom 实证列着成员：`spring-ai-openai`（裸模块）+ `spring-ai-autoconfigure-model-openai`（模型自动配置，imports 文件在这里）+ `spring-ai-autoconfigure-model-chat-client`（装配 `ChatClient.Builder` 的那个）等一批。拿错成裸模块 = 只搬了机器没接电源，`ChatClient.Builder` 自然不存在。

**边界**：接 DeepSeek 的 OpenAI 兼容端点，用 `spring-ai-starter-model-openai` + `base-url` 改指向就是正道（§2.2 正是这么配的）。`spring-ai-bom` 2.0.0 里另有 `spring-ai-starter-model-deepseek`、`spring-ai-starter-model-ollama`、`spring-ai-starter-model-anthropic` 等 40 余个 starter（BOM pom 全名单实证），命名规律 = `spring-ai-starter-model-<供应商>`——一个工程用哪个就引哪个，不要叠加：叠加会装出多个 `ChatModel` Bean，而 `ChatClient.Builder` 的自动装配方法签名直收单个 `ChatModel`（源码实证），候选不唯一时启动即报装配歧义。老教程里 1.x 时代的 `spring-ai-openai-spring-boot-starter` 这类坐标在 2.0.0 的 BOM 中已不存在，照抄必解析失败。

坑②的因果链，一条时间线看清：

```mermaid
sequenceDiagram
    autonumber
    participant P as pom.xml
    participant M as Maven
    participant B as Spring Boot
    participant C as 你的 Controller

    P->>M: 只引入 spring-ai-openai（裸模块）
    M-->>B: classpath 没有 AutoConfiguration.imports
    B->>B: 条件装配不触发，无 ChatClient.Builder Bean
    C->>B: 构造器注入 ChatClient.Builder
    B--xC: NoSuchBeanDefinitionException
```

这张图回答"为什么启动就炸"：裸模块没有自动配置清单，Bean 根本不会创建——这也是"启动失败报缺 Bean → 查装配"这条口径的来源。

**对策（Bean 没起来的三层排查，从外向里）**：

1. **依赖层**：`mvn dependency:tree -Dincludes='org.springframework.ai:*'`，确认 `spring-ai-starter-model-openai` 在列、且下游挂着 `spring-ai-autoconfigure-model-openai`——只看到裸模块没有 autoconfigure，就是拿错了坐标。
2. **装配层**：依赖对了 Bean 仍没有，启动加 `--debug` 看 CONDITIONS EVALUATION REPORT（条件评估报告，Boot 逐条列出每个自动配置类"装了/没装、为什么"），确认 openai 相关条目是 matched，而不是被 `spring.autoconfigure.exclude` 排掉了。
3. **Bean 层**：前两层都对再查自己的代码——注入参数类型是否写错、Controller 是否落在组件扫描范围内。

症状口径记一条：**启动失败报缺 Bean → 查"装配没发生"（坑②这类）；启动成功但行为不对 → 查"配置没绑上"（坑③这类）**。

#### 坑③ 配置键前缀写错——静默回落默认值，一行报错都没有

**现场**：两种抄法，后果不同。抄 1.x 老配置：`spring.ai.openai.chat.options.model: deepseek-chat`（多了 `.options` 段）——**它今天仍然生效**（模型真的切到 deepseek-chat），但整个嵌套层已被标废弃，启动日志出弃用告警、下个版本就删，属于"能用但别用"；手滑少一段：`spring.ai.openai.temperature: 0.7`（少了 `.chat` 段）——这个才是真正的静默失效，应用正常启动、日志一行报错没有，温度设定压根没生效。

**机制**：Spring Boot 绑定配置时默认**忽略不认识的键**——`@ConfigurationProperties` 注解声明 `boolean ignoreUnknownFields() default true`（spring-boot 4.1.0 源码实证）。键写错不报错，只是无声消失。那 `chat.options.model` 这个 1.x 老键在 2.0.0 里到底怎么处理？javap + 源码实证的真实结构分三层：第一层，模型与采样参数（`model`/`temperature`/`topP`/`maxTokens` 等）是 `OpenAiChatProperties` 的**直接字段**，前缀 `spring.ai.openai.chat`——§2.2 的 `chat.model` 是推荐形态；第二层，属性类里确实还留着一个嵌套 `Options` 类（1.x 兼容遗物），但它的 setter 是**委托不是影子**——源码实证 `setModel`/`setTemperature` 等直接调用 `OpenAiChatProperties.this.setModel(...)` 把值写回平铺字段，自动装配构建运行时选项走的 `toOptions()`（源码实证）读的也是平铺字段——所以老键**绑了且被消费**，只是整个嵌套类标了 `@Deprecated(since="2.0.0", forRemoval=true)`（配置元数据 replacement 指向扁平键）。真正"绑了没人读"的是嵌套 `Options` 里的**连接字段**（`options.api-key`/`options.base-url`/`options.timeout` 等影子死键——私有字段、无委托、`toOptions()` 也不读）；第三层，`spring.ai.openai.temperature` 这种少段的键绑定目标根本不存在，静默消失。顺带一个反直觉点：大小写与连字符的"拼写变体"反而死不了（Spring Boot 的 relaxed binding，宽松绑定，会把 `max-tokens`/`maxTokens`/`MAX_TOKENS` 归一成同一个字段），真正致命的是**层级错、段名错**——绑定目标不存在（如 `spring.ai.openai.temperature` 少了 `.chat` 段）就写了就丢。

**对策**：① 键的层级拿不准，回到属性类本身——`javap -p` 看 `OpenAiChatProperties` 的字段清单，§2.2 那张规格表就是这么核对出来的；嵌套 `options.*` 是 deprecated 兼容层，新代码一律写扁平键；② 配完用行为验证：把 temperature 设为 0 后同一问题问两遍，回答应高度一致，不一致说明键没绑上；③ 接本地模型/兼容端点时 `base-url` 的路径形态（要不要 `/v1`）是同一类"写错不报错"的坑，正本见 [教程 20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成]。


## 3. Spring AI 2.0 架构详解

### 3.1 分层架构

四层各自负责什么，一张表看全：

| 层 | 内容 | 关键约束 |
|----|------|---------|
| 应用层（你的代码） | Controller / Service | 只写业务，不碰供应商 SDK |
| API 层（Spring AI 核心） | ChatClient + Advisor 链 | 统一入口，所有增强能力挂这里 |
| 抽象层（接口） | ChatModel / VectorStore / EmbeddingModel / ToolCallback / ChatMemory | 上层只依赖接口 |
| 实现层（各提供商） | OpenAiChatModel / PgVector / Redis … | 换供应商只换这一层 |

四层是**单向依赖**：每次调用从上往下穿过，上层只认下一层的接口，不认具体实现。

抽象层是一组接口，由 Advisor 链按能力挂载：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    ADV["Advisor 链<br/>（装配点）"] --> CM["ChatModel<br/>模型抽象"]
    ADV --> VS["VectorStore<br/>向量存储抽象"]
    ADV --> MEM["ChatMemory<br/>记忆抽象"]
    ADV --> TC["ToolCallback<br/>工具抽象"]
    VS -.-> EM["EmbeddingModel<br/>嵌入抽象"]
```

这张图回答"抽象层里有什么、谁在用"：模型、向量库、记忆、工具各是一个接口；嵌入模型是向量库的依赖。

实现层是每个接口背后的一套可替换实现：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    CM["ChatModel"] --> OA["OpenAiChatModel"]
    CM --> AN["DeepSeekChatModel"]
    VS["VectorStore"] --> PG[("PgVector")]
    VS --> RD[("Redis")]
    VS --> CH[("Chroma")]
```

这张图的关键是"一个接口、多个实现"：换供应商时改依赖与配置，业务代码面向接口不动。

一次调用穿过四层长这样（以"你好"为例）：

```mermaid
sequenceDiagram
    autonumber
    actor U as 浏览器
    participant C as Controller（应用层）
    participant CC as ChatClient（API 层）
    participant M as ChatModel 接口（抽象层）
    participant O as OpenAiChatModel（实现层）
    participant API as LLM API

    U->>C: GET /chat?message=你好
    C->>CC: prompt().user("你好").call()
    CC->>M: call(prompt)
    M->>O: 运行时多态：实际是哪个实现？
    O->>API: HTTPS POST /chat/completions
    API-->>O: 响应 JSON
    O-->>M: ChatResponse
    M-->>CC: ChatResponse
    CC-->>C: content()
    C-->>U: "你好！有什么可以帮你的？"
```

这张图回答"分层到底省了什么"：第 5 步是唯一知道具体供应商的地方；换 OpenAI→DeepSeek 只改这一站的 Bean 装配，前三站一行不动。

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

> ★ 一致性补全（javap 复核，上表签名已逐条核对无误）：链上另有 `toolContext(Map)`（本次调用携带工具上下文数据）与 `mutate()`（把当前调用规格变回一个 `Builder`，从一次调用派生新 client）两个方法上表未列；`advisors`/`messages`/`toolCallbacks` 除表中形态外还有 `List` 收参的重载。

### 3.3 Advisor 链：一切增强的基石

Advisor 是 Spring AI 最核心的架构模式。所有增强能力（记忆、RAG、工具调用、日志、审计）都通过 Advisor 实现。

Advisor 链像一条走廊：请求进去时依次经过前置处理，到链末端调用 LLM；响应出来时倒着走回来。以"记忆 + RAG"两个 Advisor 为例：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant A1 as Advisor 1（记忆）
    participant A2 as Advisor 2（RAG）
    participant L as LLM

    U->>A1: "我叫什么？顺便说下退货政策"
    A1->>A1: 前置：取会话历史，注入 Prompt
    A1->>A2: 带历史的请求
    A2->>A2: 前置：检索退货政策文档
    A2->>L: System + 历史 + 检索结果 + 问题
    L-->>A2: 回答
    A2->>A2: 后置：记录日志 / 指标
    A2-->>A1: 响应
    A1->>A1: 后置：写回会话记忆
    A1-->>U: 回答
```

这张图回答"Advisor 到底改变了什么"：A1 在请求前补历史、响应后写历史；A2 在请求前补知识、响应后记日志。前置按 `order` 从小到大，后置逆序——记住这条 U 形路径，后文所有"某个增强为什么没生效"的问题，都能先问一句：它挂在哪一段、`order` 排在谁前谁后。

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

一次请求在观测里长这样：

```mermaid
sequenceDiagram
    autonumber
    participant R as 请求
    participant C as ChatClient
    participant M as ChatModel
    participant T as Tool
    participant O as Observation

    R->>C: 发起一次对话
    C->>O: 开 span：chat-client（model / token 属性）
    C->>M: 调用模型
    M->>O: 子 span：chat-model（延迟 / Token）
    M->>T: 模型要求调用工具
    T->>O: 子 span：tool（工具名 / 参数 / 结果）
    T-->>M: 工具结果
    M-->>C: 最终响应
    C->>O: 结束 span，汇总指标
```

这张图回答"可观测性为什么开箱即用"：每个核心组件在调用处自带一个 span，不需要你在业务代码里埋点；链路自动串成 ChatClient → ChatModel → Tool 的树。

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

### 3.6 进阶衔接地图

本篇是 Spring AI 的**框架入门正本**——到这里你已经能把最小对话应用跑起来，也知道架构上分了哪几层。往后每个方向都有一篇正本等着你，先记路标，用到再出发：

| 方向 | 去处 | 一句话预告 |
|------|------|-----------|
| ChatClient 全量写法 | [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例] | 本篇管"跑起来"，那边是官网每个样例的企业级全量放大——多端点装配、响应解包全家桶、异常谱系与降级 |
| 工具调用 | [教程 00-Agent基础与核心/03-工具调用] | 让 LLM 调你的 Java 方法——Agent 区别于普通聊天机器人的第一块拼图 |
| 会话记忆 | [教程 00-Agent基础与核心/04-记忆与会话管理] | 多轮对话历史怎么挂进 Advisor 链、存到哪、按什么隔离会话 |
| RAG 检索增强 | [教程 00-Agent基础与核心/05-RAG检索增强生成] | 回答"模型没学过"的问题——向量库 + 检索 + 注入 Prompt 的完整链路 |
| 多模型路由与降级 | [教程 11-企业级架构主干/13-模型路由与降级] | §3.5 那个"第二个 client"长成体系的样子：按任务路由，主模型挂了走降级链 |
| 本地模型部署 | [教程 20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成] | 不花 API 费先把应用跑起来——Ollama 对 Spring AI 就是改一个 base-url（坑③的延伸实战） |
| 依赖与版本升级 | [教程 11-企业级架构主干/21-依赖与版本升级治理] | 坑①的架构级后续：BOM 对齐、升级前 jar 实证 diff、SDK 大版本换代怎么做手术 |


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
6. BOM 在 dependencyManagement 里管着版本，某个依赖上却又手写了一个 `<version>`——最终生效的是哪个？为什么 Boot 的 parent 替不了 Spring AI 的 BOM？（§2.4 坑①）
7. `spring.ai.openai.chat.options.model` 这个 1.x 老键写在 2.0.0 的配置里，应用会报错吗？实际生效的模型是谁？（§2.4 坑③）

**下一篇**：[02-ChatClient 与对话模型](02-ChatClient与对话模型.md) — 深入 ChatClient API、Prompt 工程、SystemMessage。


> **想深入？→ [教程 05-SpringAI核心机制/01-ChatClient执行链源码.md]**：ChatClient 内部执行链的源码级解析。
> **想深入？→ [教程 03-WebFlux与响应式编程/01-Reactor核心]**：Mono/Flux 操作符全解，掌握响应式编程底座。
