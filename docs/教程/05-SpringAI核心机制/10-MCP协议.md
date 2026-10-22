# MCP 协议
> **定位**：讲透 Model Context Protocol（MCP）——它是什么、为什么出现、架构如何设计、2025-06 规范的传输与会话授权更新（Streamable HTTP / Mcp-Session-Id / OAuth 2.1）、Spring AI 2.0 如何支持 MCP 客户端和服务端（真实坐标与真实类型）、MCP 与传统 Tool Calling 的本质区别、协议工程细节与安全落地。读完这篇，你能用 MCP 协议构建标准化的工具生态。
>
> **读者画像**：已经掌握 Tool Calling，需要理解或构建跨平台工具协议的开发者。
>
> **前置阅读**：[03-工具调用](../00-Agent基础与核心/03-工具调用.md)。
>
> **API 真实性基准**：本文所有客户端/服务端代码与 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 对齐——MCP 客户端类型是 MCP SDK 的 `McpSyncClient`（包 `io.modelcontextprotocol.client`，MCP SDK 2.0，javap 实证；**不存在** `io.modelcontextprotocol.sdk.client` 这一层包），**不存在** `org.springframework.ai.mcp.McpClient` 这个类；`@Tool` 暴露为 MCP 工具**必须显式声明 `ToolCallbackProvider` Bean**，没有自动注册。


## 1. MCP 是什么

Model Context Protocol（MCP）是 Anthropic 于 2024 年 11 月开源的一项**标准化协议**，核心目标是解决一个日益严重的问题：每个 LLM 平台都有自己的工具接入方式，每个工具有自己的 API 格式，开发者被迫为不同平台写不同的适配代码。

一句话概括 MCP 的价值：**像 USB-C 统一了接口一样，MCP 统一了 LLM 与外部工具/数据源的连接方式**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 没有MCP["❌ 没有 MCP 的世界"]
        L1["LLM A（OpenAI）"] -->|"专有格式"| T1["工具 1"]
        L1 -->|"专有格式"| T2["工具 2"]
        L2["LLM B（Anthropic）"] -->|"另一套格式"| T1
        L2 -->|"另一套格式"| T2
        L3["LLM C（DeepSeek）"] -->|"又一套格式"| T1
        L3 -->|"又一套格式"| T2
        Note1["N 个 LLM × M 个工具 = N×M 个适配器"]
    end

    subgraph 有MCP["✅ 有 MCP 的世界"]
        LL1["LLM A"] --> MCP["MCP 协议<br/>（统一标准）"]
        LL2["LLM B"] --> MCP
        LL3["LLM C"] --> MCP
        MCP --> TT1["工具 1<br/>（MCP Server）"]
        MCP --> TT2["工具 2<br/>（MCP Server）"]
        MCP --> TT3["工具 3<br/>（MCP Server）"]
        Note2["N + M 个适配器<br/>每个工具只实现一次"]
    end

    style 没有MCP fill:#ffcdd2
    style 有MCP fill:#c8e6c9
```

### 1.1 MCP 解决的核心痛点

| 痛点 | 没有 MCP | 有 MCP |
|------|---------|--------|
| **工具复用** | 为 GPT 写的 Function Calling 代码，换到 Claude 要重写 | 写一个 MCP Server，所有支持 MCP 的 LLM 都能用 |
| **工具发现** | 每次都要手动注册工具定义 | MCP Server 自描述能力，客户端自动发现可用工具 |
| **生态隔离** | OpenAI Plugins、Anthropic Tools、Gemini Functions 各搞各的 | 统一协议，工具生态跨平台共享 |
| **安全边界** | 工具直接嵌入 LLM 进程，安全边界模糊 | MCP Server 是独立进程，天然进程级隔离 |

### 1.2 MCP 不是什么

MCP **不是**一个 LLM 调用框架——它不关心你用哪个模型、怎么管理 Prompt、怎么处理流式输出。MCP 只关心一件事：**LLM 客户端如何以标准化的方式发现和调用外部能力**。

MCP 也不替代 Spring AI 的 `@Tool` 注解——`@Tool` 是进程内的工具调用，MCP 是跨进程的工具协议。两者是互补关系，不是替代关系。


## 2. MCP 架构：Host / Client / Server

MCP 协议定义了三个核心角色，构成一个清晰的分层架构。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph Host层["Host 层（宿主应用）"]
        HOST["MCP Host<br/>例如：IDE、AI Agent 应用<br/>管理多个 MCP Client"]
    end

    subgraph Client层["Client 层（协议客户端）"]
        C1["MCP Client A<br/>连接文件系统 Server"]
        C2["MCP Client B<br/>连接数据库 Server"]
        C3["MCP Client C<br/>连接 GitHub Server"]
    end

    subgraph Server层["Server 层（能力提供方）"]
        S1["MCP Server: 文件系统<br/>暴露 read_file / write_file"]
        S2["MCP Server: 数据库<br/>暴露 query / execute"]
        S3["MCP Server: GitHub<br/>暴露 create_issue / merge_pr"]
    end

    HOST --> C1
    HOST --> C2
    HOST --> C3

    C1 -->|"stdio / Streamable HTTP<br/>JSON-RPC 2.0"| S1
    C2 -->|"stdio / Streamable HTTP<br/>JSON-RPC 2.0"| S2
    C3 -->|"stdio / Streamable HTTP<br/>JSON-RPC 2.0"| S3

    style Host层 fill:#e8f5e9
    style Client层 fill:#e3f2fd
    style Server层 fill:#fff9c4
```

### 2.1 三个角色的职责

| 角色 | 职责 | 类比 |
|------|------|------|
| **Host** | 宿主应用，持有 LLM，管理 Client 生命周期，决定何时调用工具 | 操作系统 |
| **Client** | 协议客户端，与单个 Server 保持 1:1 连接，负责请求/响应的序列化 | 设备驱动 |
| **Server** | 能力提供方，独立进程，暴露 Tools / Resources / Prompts | USB 设备 |

**关键设计原则**：每个 Client 只连接一个 Server（1:1 关系）。Host 可以管理多个 Client，从而同时连接多个 Server。

### 2.2 MCP Server 暴露的三种能力

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph MCP能力["MCP Server 暴露的能力"]
        TOOLS["Tools（工具）<br/>可执行的函数<br/>例：read_file、query_db"]
        RESOURCES["Resources（资源）<br/>可读取的数据<br/>例：文件内容、数据库表结构"]
        PROMPTS["Prompts（提示模板）<br/>预定义的 Prompt<br/>例：code_review 模板"]
    end

    style MCP能力 fill:#e3f2fd
```

- **Tools**：有副作用的操作（写入文件、发送请求、修改数据库）。LLM 决定何时调用。
- **Resources**：只读数据源（文件内容、API 文档、数据库 Schema）。Host 决定何时提供给 LLM。
- **Prompts**：预定义的 Prompt 模板，用户可以通过 `/` 命令触发。

### 2.3 通信协议

MCP 使用 **JSON-RPC 2.0** 作为消息格式，传输方式随规范版本演进：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 传输方式["MCP 传输方式（2025-06-18 规范）"]
        STDIO["stdio（标准输入输出）<br/>本地子进程，稳定"]
        HTTP2["Streamable HTTP<br/>现行标准（2025-03 引入）<br/>单端点 POST + 可选流式响应<br/>远程 Server 的生产选择"]
        LEGACY["HTTP + SSE（旧稿）<br/>双端点 GET/SSE + POST<br/>已被 Streamable HTTP 取代"]
    end

    LEGACY -.->|"2025-03 规范起废弃<br/>旧教程/旧示例常停留于此"| HTTP2

    style 传输方式 fill:#e3f2fd
    style LEGACY fill:#ffcdd2
    style HTTP2 fill:#c8e6c9
```

**stdio 模式**的交互流程：

```mermaid
sequenceDiagram
    participant H as Host / Client
    participant S as MCP Server（子进程）

    H->>S: 启动 Server 进程
    H->>S: initialize 请求（JSON-RPC）
    S-->>H: initialize 响应（Server 能力声明）

    H->>S: tools/list 请求
    S-->>H: 返回工具列表（名称 + Schema）

    Note over H: LLM 决定调用某个工具
    H->>S: tools/call 请求（工具名 + 参数）
    S-->>H: 工具执行结果

    H->>S: 关闭连接
    S-->>H: 进程退出
```

### 2.4 2025-06 规范三件套：Streamable HTTP、会话管理、OAuth 2.1

MCP 规范在 2025 年经历了两次大版本修订（[2025-03-26](https://modelcontextprotocol.io/specification/2025-03-26) → [2025-06-18](https://modelcontextprotocol.io/specification/2025-06-18)，变更记录见 [规范 changelog](https://modelcontextprotocol.io/specification/2025-06-18/changelog)）。生产对接远程 MCP Server 必须知道三件事：

**① Streamable HTTP 传输（取代 HTTP+SSE）**（[规范 Transports](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)）。旧传输要两个端点（GET 建 SSE 通道 + POST 发消息），Streamable HTTP 收敛为**单一 `/mcp` 端点**：客户端 POST JSON-RPC 请求，服务端可返回普通 JSON 或升级为 SSE 流式响应（`Accept: application/json, text/event-stream`）；服务端还可以开放一个 GET 长连接用于主动推送。好处是部署穿透性更好（一个端点走完代理/网关/鉴权），无状态服务端实现也更容易。

**② Mcp-Session-Id 会话管理**（[规范 Lifecycle](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)）。客户端 `initialize` 时服务端可返回 `Mcp-Session-Id` 响应头；此后**所有请求必须回带该头**，服务端据此定位会话状态。会话有显式生命周期：客户端发 `notifications/initialized` 完成握手，任一方可发 DELETE 请求终止会话；会话过期后服务端返回 HTTP 404，客户端应重新 `initialize`。Spring AI 的 MCP client starter 会自动管理这层会话，但你在网关/代理层排障时需要认识这个头。

> **版本框注（2026-07-28 规范）**：自 2026-07-28 版规范起，无状态协议核心把 `initialize` 握手与 `Mcp-Session-Id` 会话移出了协议核心——上段"所有请求必须回带该头"的会话语义自该版起不再无条件成立。网关/负载均衡设计应按**"会话可降级"**预留：Server 有会话时走会话亲和/会话表，声明无状态时退化为普通 HTTP 轮询路由。演进全貌与 Java SDK 支持边界见 §7.5。

**③ OAuth 2.1 授权**（[规范 Authorization](https://modelcontextprotocol.io/specification/2025-06-18/basic/authorization)）。规范定义了 MCP 客户端访问受保护 MCP Server 的标准授权流：基于 OAuth 2.1，要求 PKCE、明确授权服务器元数据发现（RFC 8414）、支持资源指示器（RFC 8707）把 access token 绑定到特定 MCP Server。Java 侧由 HTTP 客户端层集成（如 Spring 授权客户端拦截器），把令牌注入 MCP 请求头——企业内落地见 [项目 08-Agent供应链安全网关]。


## 3. Spring AI 2.0 的 MCP 客户端支持

Spring AI 2.0 提供了完整的 MCP 客户端实现，可以将外部 MCP Server 暴露的工具无缝接入 ChatClient 的工具调用链。

### 3.1 添加 MCP 客户端依赖

```xml
<!-- pom.xml -->
<!-- Spring AI 2.0.0 MCP 客户端 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-client</artifactId>
</dependency>
```

> WebFlux 应用走 Streamable HTTP 传输时，需另加 `mcp-spring-webflux`（提供 `WebClientStreamableHttpTransport`，坐标 `org.springframework.ai:mcp-spring-webflux`，版本走 `spring-ai-bom`）；否则 autoconfigure 找不到 WebFlux 传输实现。

### 3.2 配置 MCP Server 连接

```yaml
# application.yml
spring:
  ai:
    mcp:
      client:
        stdio:
          servers-configuration: classpath:mcp-servers.json
```

`src/main/resources/mcp-servers.json`（MCP Server 配置文件）：

```json
{
  "mcpServers": {
    "filesystem": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "/data"]
    },
    "github": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-github"],
      "env": {
        "GITHUB_TOKEN": "${GITHUB_TOKEN}"
      }
    }
  }
}
```

> ⚠️ **供应链安全警示（这段配置本身就是风险示范）**：`npx -y` 的语义是"**不问、直接拉取并执行**远程 npm 包"。MCP Server 一旦被投毒（包名抢注、版本劫持、维护者账号被盗），恶意代码就会以**你的应用进程权限**运行——读环境变量、外传数据、横向移动。生产环境的最低要求：①锁定版本（`npx -y pkg@1.2.3` 而非浮动 latest）；②私有镜像源 + 准入扫描；③Server 进程跑在容器/沙箱里做权限隔离；④高危 Server 走审批接入。展开见 §8.2 与 [教程 12-Agent安全深度/02-ToolPoisoning攻击]。

远程 MCP Server（现行传输）改用 Streamable HTTP 连接，无需本地进程：

```yaml
# application.yml — Streamable HTTP 连接远程 Server（2025-06 规范现行传输）
# 配置前缀为 spring.ai.mcp.client.streamable-http，下挂 connections 映射（javap 实证）
spring:
  ai:
    mcp:
      client:
        streamable-http:
          connections:
            tools-internal:                 # 连接名（也用于工具名命名空间，见 §7.4）
              url: https://tools.internal/mcp
```

**MCP 客户端配置键全表**（javap + 属性类源码实证：`spring-ai-autoconfigure-mcp-client-common-2.0.0` 的三个 `@ConfigurationProperties` 类）——这张表回答「客户端有哪些键可配、不配时默认是什么」：

| 配置键 | 类型 | 默认值 | 含义 |
|--------|------|--------|------|
| `spring.ai.mcp.client.enabled` | `boolean` | `true` | 客户端自动装配总开关 |
| `spring.ai.mcp.client.name` | `String` | `spring-ai-mcp-client` | 握手时上报的客户端名（`Implementation.name`） |
| `spring.ai.mcp.client.version` | `String` | `1.0.0` | 握手时上报的客户端版本 |
| `spring.ai.mcp.client.initialized` | `boolean` | `true` | 是否自动完成 `initialize` 握手 |
| `spring.ai.mcp.client.request-timeout` | `Duration` | `20s` | 单请求超时（§7.1 的客户端级默认值） |
| `spring.ai.mcp.client.type` | 枚举 `SYNC`/`ASYNC` | `SYNC` | 组装同步/异步客户端 |
| `spring.ai.mcp.client.root-change-notification` | `boolean` | `true` | roots 变更时通知 Server |
| `spring.ai.mcp.client.toolcallback.enabled` | `boolean` | `true` | 是否把 Server 工具转成 `ToolCallback` 注入容器 |
| `spring.ai.mcp.client.stdio.servers-configuration` | `Resource` | 无 | stdio 模式的 Server 清单文件（上面的 `mcp-servers.json`） |
| `spring.ai.mcp.client.stdio.connections.<name>.command` / `.args` / `.env` | `String` / `List<String>` / `Map` | 无 | stdio 子进程的启动命令、参数与环境变量 |
| `spring.ai.mcp.client.streamable-http.connections.<name>.url` | `String`（可空） | 无 | Streamable HTTP 连接地址（上面的 `tools-internal`） |
| `spring.ai.mcp.client.streamable-http.connections.<name>.endpoint` | `String`（可空） | 无 | 连接端点覆盖（一般不设，用 Server 默认 `/mcp`） |

> 同族的 `spring.ai.mcp.client.sse.connections.<name>.{url,sse-endpoint}` 服务于已废弃的 HTTP+SSE 旧传输（§2.3），新代码不要用。

### 3.3 将 MCP 工具接入 ChatClient

**先立铁律**：自动配置注入的是 **MCP SDK 的 `McpSyncClient`**（包 `io.modelcontextprotocol.client`，MCP SDK 2.0，随 starter 传递引入）——不是 `org.springframework.ai.mcp.McpClient`（这个类不存在）。多 Server 场景注入 `List<McpSyncClient>`；更推荐直接注入框架组装好的 `ToolCallbackProvider`（自动聚合全部已连接 Server 的工具）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallbackProvider;

@RestController
public class McpAgentController {

    private final ChatClient chatClient;

    // Spring AI 2.0.0 — 注入 starter 自动组装的 ToolCallbackProvider
    //（底层是若干 McpSyncClient，每个 Client 与一个 Server 保持 1:1 连接）
    public McpAgentController(
            ChatClient.Builder builder,
            ToolCallbackProvider mcpToolProvider) {
        this.chatClient = builder
                // ToolCallbackProvider 有专门入口，不要塞进 defaultTools(...)
                .defaultToolCallbacks(mcpToolProvider)
                .build();
    }

    @GetMapping("/agent")
    public String agent(@RequestParam String question) {
        return chatClient.prompt()
                .user(question)
                .call()
                .content();
    }
}
```

需要手工控制（如按条件挑选 Server）时，用 SDK 客户端直接聚合——注意 `SyncMcpToolCallbackProvider` 的真实构造接收的是 **List**：

```java
import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0 包名（javap 实证）
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallbackProvider;

// Spring AI 2.0.0 — 多个 McpSyncClient 聚合为一个 Provider
@Bean
public ToolCallbackProvider tools(List<McpSyncClient> clients) {
    return new SyncMcpToolCallbackProvider(clients);
}
```

这段代码背后的工作流程：

```mermaid
sequenceDiagram
    participant U as 用户
    participant CC as ChatClient
    participant MC as McpSyncClient
    participant MS as MCP Server（文件系统）
    participant L as LLM（DeepSeek）

    U->>CC: "帮我读 /data/config.yml 的内容"

    Note over MC: 启动时已完成 initialize 握手
    CC->>MC: listTools()
    MC->>MS: tools/list（JSON-RPC）
    MS-->>MC: ListToolsResult [read_file, write_file...]
    MC-->>CC: 工具定义（转成 ToolCallback）

    CC->>L: Prompt + 工具定义（来自 MCP Server）
    L-->>CC: 工具调用：read_file("/data/config.yml")

    CC->>MC: callTool(CallToolRequest)
    MC->>MS: tools/call（JSON-RPC）
    MS-->>MC: CallToolResult（文件内容）
    MC-->>CC: 工具结果

    CC->>L: 工具结果 → 生成最终回复
    L-->>CC: "config.yml 的内容是..."
    CC-->>U: "config.yml 的内容是..."
```

`McpSyncClient` 的方法面规格（javap 实证，`mcp-core-2.0.0.jar`，`io.modelcontextprotocol.client` 包）——这张表回答「注入到手的这个 Client 到底能调什么、返回什么类型」（同类方法的重载合并为一行；`listTools/listResources/listPrompts` 均有三重载：无参 / 带分页 cursor / cursor+附加 metadata，`readResource` 接受 `Resource` 或 `ReadResourceRequest` 两个重载）：

| 分组 | 方法 | 返回类型（`McpSchema` 嵌套类型） |
|------|------|-------------------------------|
| 生命周期 | `initialize()` / `close()` / `closeGracefully()` / `ping()` | `InitializeResult` / `void` / `boolean` / `Object` |
| 能力查询 | `getServerCapabilities()` / `getServerInfo()` / `getServerInstructions()` / `getCurrentInitializationResult()` / `isInitialized()` | `ServerCapabilities` / `Implementation` / `String` / `InitializeResult` / `boolean` |
| 工具 | `callTool(CallToolRequest)` / `listTools()`（×3 重载） | `CallToolResult` / `ListToolsResult` |
| 资源 | `listResources()`（×3） / `readResource(...)`（×2） / `listResourceTemplates()`（×3） / `subscribeResource(SubscribeRequest)` / `unsubscribeResource(UnsubscribeRequest)` | `ListResourcesResult` / `ReadResourceResult` / `ListResourceTemplatesResult` / `void` |
| 提示模板 | `listPrompts()`（×3） / `getPrompt(GetPromptRequest)` | `ListPromptsResult` / `GetPromptResult` |
| 反向能力 | `addRoot(Root)` / `removeRoot(String)` / `rootsListChangedNotification()` / `setLoggingLevel(LoggingLevel)` / `completeCompletion(CompleteRequest)` | `void` / `void` / `void` / `void` / `CompleteResult` |

> `listResources`/`readResource`/`getPrompt` 正是 §3.5 要手动消费的三个入口；`addRoot`/`setLoggingLevel`/`completeCompletion` 对应 §3.6 三个"反向能力"的客户端配合面。

### 3.4 连接远程 MCP Server（Streamable HTTP）

远程 Server 场景**优先走 §3.2 的配置方式**（starter 自动建立 Streamable HTTP 连接、管理 Mcp-Session-Id 与重连），尽量少手写传输类——SDK 传输类的类名随版本演进，手写代码的维护成本高于配置。确需编程式定制（如自定义鉴权拦截器）时的形态：

```java
// 概念代码，真实 API 见教程 23-SpringAI2-API基准/01-MCP真实API与坐标 ——
// 工厂是 io.modelcontextprotocol.client.McpClient（SDK 2.0 包名，javap 实证）；
// transport 类型为 io.modelcontextprotocol.spec.McpClientTransport（WebFlux 栈用
// org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport）；
// 传输类名与构造签名以所引版本 SDK 为准；配置驱动优先，手写为兜底
McpSyncClient client = McpClient.sync(transport)     // transport = Streamable HTTP 传输实现
        .requestTimeout(Duration.ofSeconds(30))
        .build();
client.initialize();
```

`McpClient.sync(transport)` 返回的 `McpClient.SyncSpec` 构建方法面（javap 实证，`mcp-core-2.0.0`）——这张表回答「编程式建 Client 时能配什么」，也把 §3.6 三个"反向能力"落到了具体方法上：

| 方法 | 参数类型 | 含义 |
|------|---------|------|
| `requestTimeout(Duration)` / `initializationTimeout(Duration)` | `Duration` | 单请求 / `initialize` 握手的超时（配置键 `spring.ai.mcp.client.request-timeout` 的编程式对应） |
| `clientInfo(Implementation)` / `capabilities(ClientCapabilities)` | `McpSchema` 嵌套类型 | 握手时上报的客户端身份与能力声明 |
| `roots(Root...)` / `roots(List<Root>)` | 可变参 / 列表 | 声明暴露给 Server 的文件系统根（§3.6 Roots） |
| `sampling(Function<CreateMessageRequest, CreateMessageResult>)` | 函数 | **放行** Server 反向请求补全的处理器——不设即拒绝（§3.6 Sampling 的开关） |
| `elicitation(Function<ElicitFormRequest, ElicitResult>)` / `urlElicitation(...)` | 函数 | Server 向用户要补充输入的处理器（§3.6 Elicitation 的开关） |
| `toolsChangeConsumer` / `resourcesChangeConsumer` / `promptsChangeConsumer` / `loggingConsumer` / `progressConsumer`（各有 `...s(List)` 复数变体） | `Consumer<T>` | 五类服务端通知的订阅口——工具热上下线感知就挂这 |
| `build()` | —— | 构建 `McpSyncClient`（随后手动 `initialize()`） |

### 3.5 兑现承诺：消费 MCP 的 Resources 与 Prompts

§2.2 介绍了 Server 的三种能力，但到目前为止我们只消费了 Tools。**Spring AI 目前把 Tools 作为一等公民接入 ChatClient；Resources 与 Prompts 需要通过 `McpSyncClient` 的 SDK 方法手动消费**（规范参考：[Resources](https://modelcontextprotocol.io/specification/2025-06-18/server/resources)、[Prompts](https://modelcontextprotocol.io/specification/2025-06-18/server/prompts)），再自行拼装进 Prompt：

```java
// Spring AI 2.0.0 — 手动消费 Resources / Prompts（SDK 直连，未走 ToolCallbackProvider）
import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0 包名（javap 实证）
import io.modelcontextprotocol.spec.McpSchema;

@Component
public class McpResourceConsumer {

    private final McpSyncClient mcpClient;           // 注入单个已连接的 Client
    private final ChatClient.Builder chatClientBuilder;

    /** Resources：拉取 Server 暴露的只读数据（如数据库 Schema、API 文档）注入上下文 */
    public String answerWithDataDoc(String question) {
        McpSchema.ListResourcesResult resources = mcpClient.listResources();   // SDK 2.0：结果类型是 McpSchema 嵌套 record
        McpSchema.ReadResourceResult doc = mcpClient.readResource(
                new McpSchema.ReadResourceRequest(resources.resources().get(0).uri()));

        // ResourceContents 是接口（只有 uri()/mimeType()），取文本需转型 TextResourceContents
        String docText = doc.contents().stream()
                .filter(c -> c instanceof McpSchema.TextResourceContents)
                .map(c -> ((McpSchema.TextResourceContents) c).text())
                .collect(Collectors.joining("\n"));

        return chatClientBuilder.build().prompt()
                .system("基于以下资源内容回答问题。\n<resource>\n" + docText + "\n</resource>")
                .user(question)
                .call()
                .content();
    }

    /** Prompts：获取 Server 预定义的 Prompt 模板并按参数实例化 */
    public String runCodeReviewPrompt(String code) {
        McpSchema.GetPromptResult template = mcpClient.getPrompt(
                new McpSchema.GetPromptRequest("code_review", Map.of("code", code)));
        String promptText = template.messages().stream()
                .map(m -> m.content().toString())
                .collect(Collectors.joining("\n"));
        return chatClientBuilder.build().prompt()
                .user(promptText)
                .call()
                .content();
    }
}
```

两种能力的定位差异决定了用法差异：**Resources 由 Host 决定何时注入**（应用代码主动拉取，适合 RAG 式上下文供给），**Prompts 由用户/应用显式触发**（`/code_review` 这类命令入口），而 **Tools 由 LLM 决定何时调用**——三者别混用。

### 3.6 协议高级能力速览：Sampling / Roots / Elicitation

规范还定义了三个"反向能力"——由 Server 发起、请求 Client（Host）配合，企业级管控的关键开关（[项目 08-Agent供应链安全网关] 的管控对象）：

| 能力 | 方向 | 一句话 | 管控要点 |
|------|------|--------|---------|
| **[Sampling](https://modelcontextprotocol.io/specification/2025-06-18/client/sampling)** | Server → Client | Server 请求 Host 替它跑一次 LLM 补全（如批量摘要工具内部想用模型） | 默认拒绝；放行也要限模型白名单、限 Token 预算——否则第三方 Server 借你的 API Key 刷量 |
| **[Roots](https://modelcontextprotocol.io/specification/2025-06-18/client/roots)** | Client → Server | Host 把部分文件系统根（工作目录）暴露给 Server | 明确最小范围；Server 越界访问要审计 |
| **[Elicitation](https://modelcontextprotocol.io/specification/2025-06-18/client/elicitation)** | Server → Client | Server 向用户请求补充输入（表单式交互） | 界定"Server 只能问、不能拿"——禁止借表单诱导用户交出凭据 |

这三个能力默认不在 Spring AI 的自动装配里启用，需要按版本在 Client 配置中显式开启——没有配置就等于没承诺，Server 的相关请求会被拒绝，这是安全的默认值。


## 4. Spring AI 2.0 的 MCP 服务端支持

Spring AI 2.0 不仅支持 MCP 客户端（消费工具），还支持 MCP 服务端（提供工具）。这意味着你可以把自己的业务能力暴露为 MCP Server，供任何支持 MCP 的 LLM 客户端使用。

### 4.1 添加 MCP 服务端依赖

```xml
<!-- pom.xml -->
<!-- Spring AI 2.0.0 MCP 服务端 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server</artifactId>
</dependency>
```

### 4.2 配置 MCP Server

```yaml
# application.yml
spring:
  ai:
    mcp:
      server:
        name: "my-enterprise-tools"
        version: "1.0.0"
        type: SYNC              # SYNC（Servlet 栈）/ ASYNC（WebFlux 栈）二选一，见下方说明
```

> **`type` 与技术栈必须匹配**：`SYNC` 用阻塞式实现（配 `spring-ai-starter-mcp-server`，跑在 Servlet 容器上）；**WebFlux 应用必须用 `ASYNC`**（配 `spring-ai-starter-mcp-server-webflux`）——SYNC 的阻塞实现在 EventLoop 上执行会把响应式事件循环卡死（WebFlux 铁律见 [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]）。本项目技术栈是 WebFlux，服务端也应选 ASYNC。另外注意 2025-06 规范后远程端点统一走 Streamable HTTP 的单一 `/mcp` 端点（旧配置里的 `sse-message-endpoint` 双端点写法属于 HTTP+SSE 时代）。

### 4.3 定义 MCP 工具：@Tool + 显式 ToolCallbackProvider

**审计教训（API 铁律）**：`@Component` + `@Tool` **不会**自动注册到 MCP Server——必须**显式声明 `ToolCallbackProvider` Bean**，把工具对象喂进去。缺了这一步，你的 MCP Server 能连上、能握手，但 `tools/list` 永远是空的：

```java
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

@Component
public class EnterpriseTools {

    private final OrderService orderService;
    private final ProductService productService;

    public EnterpriseTools(OrderService orderService, ProductService productService) {
        this.orderService = orderService;
        this.productService = productService;
    }

    // @Tool 方法生成 JSON Schema 并暴露为 MCP 工具
    @Tool(description = "根据订单号查询订单详情，包括金额、状态和物流")
    public OrderDetail queryOrder(
            @ToolParam(description = "订单号，格式 ORD-XXXXXX") String orderId
    ) {
        return orderService.queryDetail(orderId);
    }

    @Tool(description = "根据关键词搜索产品，返回价格、库存和规格信息")
    public List<Product> searchProducts(
            @ToolParam(description = "搜索关键词") String keyword
    ) {
        return productService.search(keyword);
    }
}

@Configuration
public class McpServerConfig {

    // 显式声明 Provider——@Tool 不会自动注册，缺这个 Bean 工具列表为空
    @Bean
    public ToolCallbackProvider enterpriseToolProvider(EnterpriseTools tools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools)
                .build();
    }
}
```

两个注解的属性级规格（全部属性 + 默认值）已随 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §6.3] 的规格表给出——`@Tool` 有 `name/description/returnDirect/resultConverter` 四属性，`@ToolParam` 只有 `required/description` 两属性（无 `value()`）；服务端专用注解 `@McpTool` 的属性表见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.3]。

`MethodToolCallbackProvider.Builder` 的完整方法面（javap 实证，`spring-ai-model-2.0.0`）——只有两个方法，没有多余的：

| 方法 | 参数类型 | 含义 |
|------|---------|------|
| `toolObjects(Object...)` | 可变参工具对象 | 扫描每个对象的 `@Tool` 方法生成 `ToolCallback`；传容器 Bean 时由 Spring 解包 |
| `build()` | —— | 构建 Provider（实现 `ToolCallbackProvider`，`getToolCallbacks()` 返回 `ToolCallback[]`） |

声明后，Spring AI 为每个 `@Tool` 方法生成 JSON Schema、包装成工具规格，内建 MCP Server 把它们暴露出去——外部 MCP 客户端连接后通过 `tools/list` 自动发现，通过 `tools/call` 调用。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph MCP服务端["Spring AI MCP Server"]
        TOOLS["EnterpriseTools<br/>queryOrder()<br/>searchProducts()"]
        PROVIDER["ToolCallbackProvider Bean<br/>（显式声明）<br/>生成 JSON Schema"]
        SERVER["内建 MCP Server<br/>Streamable HTTP /mcp"]
    end

    CLIENT1["Claude Desktop"] -->|"MCP"| SERVER
    CLIENT2["VS Code AI"] -->|"MCP"| SERVER
    CLIENT3["另一个 Spring AI Agent"] -->|"MCP"| SERVER

    SERVER --> PROVIDER
    PROVIDER --> TOOLS

    style MCP服务端 fill:#c8e6c9
```


## 5. 自定义 MCP Server：完整示例

假设我们要构建一个企业内部的工单系统 MCP Server，让所有 AI Agent 都能通过 MCP 协议创建和查询工单。

### 5.1 项目结构

```
mcp-ticket-server/
├── pom.xml
├── src/main/java/com/example/mcp/
│   ├── McpServerApplication.java
│   ├── config/
│   │   └── McpServerConfig.java
│   └── tools/
│       └── TicketTools.java
└── src/main/resources/
    └── application.yml
```

### 5.2 核心实现

```java
// McpServerApplication.java
@SpringBootApplication
public class McpServerApplication {
    static void main(String[] args) {
        SpringApplication.run(McpServerApplication.class, args);
    }
}
```

```java
// TicketTools.java
package com.example.mcp.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class TicketTools {

    private final TicketService ticketService;

    public TicketTools(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    // @Tool 定义工具；能否暴露给外部客户端取决于 §4.3 式的 ToolCallbackProvider Bean
    @Tool(description = "创建售后工单，需要客户ID、问题描述和工单类型")
    public Ticket createTicket(
            @ToolParam(description = "客户 ID") String customerId,
            @ToolParam(description = "问题描述") String description,
            @ToolParam(description = "工单类型：退款、换货、维修、投诉") String type
    ) {
        return ticketService.create(customerId, description, type);
    }

    // Spring AI 2.0.0 — 查询工单状态
    @Tool(description = "根据工单号查询工单当前状态和处理进度")
    public TicketStatus queryTicket(
            @ToolParam(description = "工单号") String ticketId
    ) {
        return ticketService.queryStatus(ticketId);
    }

    // Spring AI 2.0.0 — 列出客户所有工单
    @Tool(description = "列出指定客户的所有工单")
    public List<Ticket> listTickets(
            @ToolParam(description = "客户 ID") String customerId
    ) {
        return ticketService.listByCustomer(customerId);
    }
}
```

```yaml
# application.yml
spring:
  ai:
    mcp:
      server:
        name: "enterprise-ticket-server"
        version: "1.0.0"
        type: ASYNC            # 本项目 WebFlux 栈 → ASYNC；Servlet 栈才用 SYNC
```

别忘了 §4.3 的最后一环——为 `TicketTools` 声明 `MethodToolCallbackProvider` Bean。三者齐备（starter 依赖 + 配置 + Provider Bean），这个 Spring Boot 应用就是一个完整的 MCP Server，任何 MCP 客户端都能连接它，通过 `tools/list` 自动发现 `createTicket`、`queryTicket`、`listTickets` 三个工具。


## 6. MCP 与传统 Tool Calling 的关系和区别

这是开发者最常困惑的问题。MCP 和 `@Tool` 不是二选一，而是解决不同层面的问题。

### 6.1 本质区别

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 传统Tool["传统 Tool Calling（@Tool）"]
        direction TB
        TC1["工具定义在 Java 代码中"]
        TC2["工具执行在同一个 JVM 内"]
        TC3["工具与 Agent 紧耦合"]
        TC4["换 Agent 框架 → 重写工具"]
    end

    subgraph MCP["MCP 协议"]
        direction TB
        MC1["工具定义在独立进程"]
        MC2["工具通过 JSON-RPC 调用"]
        MC3["工具与 Agent 完全解耦"]
        MC4["换 Agent 框架 → 工具零修改"]
    end

    style 传统Tool fill:#fff9c4
    style MCP fill:#c8e6c9
```

### 6.2 详细对比

| 维度 | @Tool（进程内） | MCP（跨进程） |
|------|----------------|--------------|
| **部署方式** | 工具与 Agent 在同一 JVM | 工具在独立进程/远程服务器 |
| **调用方式** | Java 方法直接调用 | JSON-RPC 2.0 协议调用 |
| **性能** | 微秒级（进程内方法调用） | 毫秒级（IPC 或网络开销） |
| **复用性** | 只能被当前 Spring AI 应用使用 | 可被任何 MCP 兼容客户端使用 |
| **安全隔离** | 无进程隔离 | 进程级隔离，权限可控 |
| **开发成本** | 低（注解即可） | 中高（需独立项目 + 协议处理） |
| **适用规模** | 小型项目，工具数量少 | 大型生态，工具跨团队/跨平台共享 |

### 6.3 何时用 @Tool，何时用 MCP

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["需要接入工具"] --> Q1{"工具是否需要<br/>被多个不同平台/Agent 复用？"}
    Q1 -->|"是"| MCP["使用 MCP Server"]
    Q1 -->|"否"| Q2{"工具是否需要<br/>独立部署和扩展？"}
    Q2 -->|"是"| MCP
    Q2 -->|"否"| Q3{"团队规模是否较大<br/>需要工具团队独立迭代？"}
    Q3 -->|"是"| MCP
    Q3 -->|"否"| TOOL["使用 @Tool 注解"]

    style MCP fill:#c8e6c9
    style TOOL fill:#e3f2fd
```

### 6.4 混合使用：最佳实践

实际企业项目中，通常是**混合使用**：核心业务工具用 `@Tool`（性能敏感），通用能力用 MCP Server（生态共享）。

```java
@RestController
public class HybridAgentController {

    private final ChatClient chatClient;

    // Spring AI 2.0.0 — 混合使用 @Tool 和 MCP 工具
    public HybridAgentController(
            ChatClient.Builder builder,
            ToolCallbackProvider mcpToolProvider,   // starter 自动组装的 MCP 工具集
            OrderTools orderTools                   // 进程内 @Tool
    ) {
        this.chatClient = builder
                // 进程内工具：订单查询（低延迟，核心业务）
                .defaultTools(orderTools)
                // MCP 工具：文件系统、GitHub 等（生态共享，通用能力）
                .defaultToolCallbacks(mcpToolProvider)
                .build();
    }
}
```

从 LLM 的角度看，两种工具没有区别——都是工具列表中的一项。Spring AI 在底层透明地处理：进程内工具走 Java 方法调用，MCP 工具走 JSON-RPC。


## 7. 协议工程细节：超时、取消、进度与错误语义

把 MCP 从 demo 推向生产，绕不开四个协议层细节（规范出处：[Lifecycle](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)、[Tools](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)）。

### 7.1 tools/call 的超时、取消与进度

一次 `tools/call` 可能慢（数据库扫描、爬虫），协议给了三个控制手段：

- **超时**：协议本身**没有**为请求定义超时语义，超时是客户端实现行为——MCP Java SDK 在 Client 构建期配置 `requestTimeout`；超时后该请求的响应即使到达也会被丢弃（按 JSON-RPC id 匹配）。超时要按工具分级设置：查询类 10-30s，批处理类放宽，别一刀切。
- **取消**：客户端可发 `notifications/cancelled`（携带被取消请求的 id），服务端"尽力而为"中止——协议不保证执行中的副作用真的停，所以**工具实现要幂等/可补偿**（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复]）。
- **进度**：调用 `tools/call` 时在 `_meta.progressToken` 里带上进度令牌，长任务 Server 会在执行期间回推 `notifications/progress`（进度百分比/消息）——这正是 §教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §4.5"工具执行中给前端发状态"的协议级通道。

### 7.2 错误的两副面孔：JSON-RPC error vs isError

MCP 把"错了"分成两层，处理策略完全不同：

| 层次 | 形态 | 语义 | 客户端该做什么 |
|------|------|------|---------------|
| **协议错误** | JSON-RPC `error` 响应（code/message/data） | 请求没被正确处理：方法不存在、参数不合法、会话失效、内部崩溃 | 不该把原文塞给 LLM——这是基础设施错误，走重试/告警/熔断 |
| **工具执行错误** | 正常响应，`CallToolResult.isError = true`，内容在 text/content 里 | **工具被正确调用了但业务失败**：订单不存在、余额不足、权限不够 | 恰恰应该把错误内容交给 LLM——让它理解失败原因并向用户解释或换路 |

最常见的反模式就是把"工具执行错误"当协议异常抛出并重试——LLM 明明一句"订单不存在"就能优雅收场，却变成了一次注定失败的重试风暴。规范原文见 [Tools §Error Handling](https://modelcontextprotocol.io/specification/2025-06-18/server/tools#error-handling)。

**经典案例变体：把错误两层的分界写进工具实现**（原理落成代码——用编程式规格 Bean 声明一个工具，业务失败回 `isError=true`，全部签名经 mcp-core 2.0.0 javap 实证；这类 Bean 投放容器后会被服务端自动装配收拢，机制详见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.1]）：

```java
// config/ErrorSemanticsTools.java —— Spring AI 2.0.0 / MCP SDK mcp-core 2.0.0
// （refundService 为你自己的业务 Service，注入方式与普通 Bean 相同）
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// CallToolResult：record(content, isError, structuredContent, meta)，
// builder() 提供 addTextContent/isError 等方法——错误语义的落点就在 isError 上
@Configuration
class ErrorSemanticsTools {

@Bean
McpServerFeatures.SyncToolSpecification refundQueryTool() {
    McpSchema.Tool tool = McpSchema.Tool.builder("refund_query_status")
            .description("按退款单号查询退款处理状态")
            .inputSchema(Map.of(                       // inputSchema 用 Map 构建，不手写 JSON 串
                    "type", "object",
                    "properties", Map.of(
                            "refundId", Map.of("type", "string",
                                    "description", "退款单号，RF-开头 12 位")),
                    "required", List.of("refundId")))
            .build();

    return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> {
                String refundId = String.valueOf(request.arguments().get("refundId"));
                try {
                    String status = refundService.queryStatus(refundId);
                    // 业务成功：isError 缺省 false，结果作为正常工具输出回传
                    return McpSchema.CallToolResult.builder()
                            .addTextContent("退款单 " + refundId + " 状态：" + status)
                            .build();
                }
                catch (RefundNotFoundException e) {
                    // 业务失败 → isError=true：这不是"调用出错"，而是"调用成功、结果是失败"——
                    // 正是该交给 LLM 的那层错误：模型读到可行动的描述后会向用户解释或引导修正
                    return McpSchema.CallToolResult.builder()
                            .isError(true)
                            .addTextContent("退款单 " + refundId + " 不存在。"
                                    + "请核对单号格式（RF-开头 12 位）后重试。")
                            .build();
                }
                // 数据库连接池耗尽这类基础设施失败不在这里 catch——直接抛出，
                // 由协议层转成 JSON-RPC error（协议错误），走重试/告警而不是喂给模型
            })
            .build();
}
```

判据一句话：**这个失败要不要让模型知道？要 → `isError(true)` 回填可行动描述；不要（基础设施/协议层故障）→ 抛出去走 JSON-RPC error**。把两者写反，要么模型拿着一堆 HTTP 500 文本胡乱猜测，要么"订单不存在"被重试机制放大成重试风暴。

### 7.3 多 Server 工具名冲突与命名空间

接三个 Server，两个都有 `search` 工具，LLM 的工具列表就撞名了。MCP 协议本身不做全局命名管控，冲突消解在客户端装配层：Spring AI 的 MCP 工具桥接会按**连接名给工具名加前缀**（形如 `filesystem__read_file`，具体拼接形式以所引版本实现为准）——这也是 §3.2 配置里连接名（`tools-internal`）的第二个作用：它就是命名空间前缀。实践建议：连接名用稳定的业务语义命名（不用 `server1`），避免把前缀变成新的魔法字符串。

### 7.4 server type：SYNC vs ASYNC（WebFlux 必读）

§4.2 提过 `type` 的选型，这里补齐原理：MCP Server 的两种实现共享同一套协议语义，差别在**线程模型**——`SYNC` 用阻塞 IO（每连接占线程，适合 Servlet/传统部署），`ASYNC` 基于 Reactor 非阻塞（适合 WebFlux/高并发长连接）。选型错了的代价是性能灾难级的：ASYNC 应用里跑 SYNC Server 等于在 EventLoop 上 `block()`（违反 WebFlux 铁律），SYNC 应用里跑 ASYNC 也不会带来收益。配套依赖也要对齐：`spring-ai-starter-mcp-server`（SYNC）vs `spring-ai-starter-mcp-server-webflux`（ASYNC）。

### 7.5 协议版本演进：2025-11-25 与 2026-07-28

本文主体与 Spring AI 2.0.0（内含 MCP Java SDK 2.0.0）的口径停在 2025-06-18 规范（§2.4 三件套），但协议本身没有停下：2025-11-25 出了一周年修订版，2026-07-28 又完成一次无状态化重构。这一节回答三个问题——新版本各改了什么？对 Java Agent 平台的架构意味着什么？以及最关键的：**眼下哪些能写进代码、哪些只能先记在架构图上**。

| 规范版本 | 定位 | 核心增量 | 本教程可编码口径 |
|---------|------|---------|----------------|
| 2025-06-18 | 本文主体口径（§2.4） | Streamable HTTP / Mcp-Session-Id / OAuth 2.1 | ✅ 全部可编码（SDK 2.0.0 实证支持） |
| 2025-11-25 | 一周年修订版 | Tasks（experimental）/ 授权增强 / Extensions 机制 | ⚠️ 版本号已收录，新能力未实现 |
| 2026-07-28 | 无状态化重构 | 无状态协议核心 + Tasks 转正 + Apps 列为扩展 | ❌ SDK 2.0.0 完全未涉及，架构观察项 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph V0618["2025-06-18：本文主体口径（SDK 2.0.0 全支持）"]
        direction TB
        B1["Streamable HTTP 单端点传输"]
        B2["Mcp-Session-Id 会话管理"]
        B3["OAuth 2.1 授权"]
    end
    subgraph V1125["2025-11-25 一周年版（版本号已收录 · 新能力未实现）"]
        direction TB
        A1["Tasks 异步任务原语（experimental）"]
        A2["授权增强：client credentials 等"]
        A3["Extensions 机制 + 官方扩展注册表"]
    end
    subgraph V0728["2026-07-28 无状态重构（SDK 2.0.0 未涉及）"]
        direction TB
        C1["无状态协议核心<br/>移除 initialize / 会话粘滞"]
        C2["Tasks 转正"]
        C3["MCP Apps 列为官方扩展"]
    end
    V0618 -->|"一年后修订"| V1125
    V1125 -->|"八个月后重构"| V0728
    style V0618 fill:#c8e6c9
    style V1125 fill:#fff9c4
    style V0728 fill:#e3f2fd
```

**① Tasks：把"发起调用"和"取回结果"拆开（experimental）**（[2025-11-25 发布文](https://blog.modelcontextprotocol.io/posts/2025-11-25-first-mcp-anniversary)、[该版 changelog](https://modelcontextprotocol.io/specification/2025-11-25/changelog)）。此前 `tools/call` 是一问一答：请求发出后就挂在原地等结果——§7.1 的超时/取消/进度三件套，全是在"请求必须活着"的前提下打补丁。2025-11-25 版把这件事升格为正式的**异步任务原语**（call-now-fetch-later，"先发起、稍后取"）：客户端发起调用后，服务端立刻返回一个任务句柄（taskId），工具执行转到服务端后台继续；客户端之后凭 taskId 单独查询状态、取回结果或取消——像外卖下单后拿到取餐号，不用站在柜台干等。慢工具（爬虫、批处理、长查询）从此有了协议级的正路（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复] 的应用层长任务设计）。注意它在这个版本是 **experimental**（实验性——语义还可能调整，别当稳定契约依赖）。

```mermaid
sequenceDiagram
    participant C as MCP Client（Host）
    participant S as MCP Server

    C->>S: 发起工具调用（请求创建任务）
    S-->>C: 立即返回任务句柄 taskId（受理即返回，不等执行完成）
    Note over S: 工具在服务端后台继续执行

    loop 客户端按需轮询
        C->>S: 凭 taskId 查询任务状态
        S-->>C: 执行中 / 已完成 / 已失败
    end

    C->>S: 凭 taskId 取回结果（或取消任务）
    S-->>C: 结果内容 / 取消确认
```

**② 授权增强：机器对机器的 OAuth 流**。同版补齐了 OAuth client credentials（客户端凭证流——服务账号对服务账号，全程无用户参与）与 Cross App Access（跨应用访问——企业内一个应用代表另一应用委托链路的授权形态）等增强，填的是"Agent 平台后端服务调 MCP Server"这类非交互场景的空（管控落点仍是 [项目 08-Agent供应链安全网关]）。

**③ Extensions 机制与官方扩展注册表**。核心规范之外开了一条标准化的扩展通道：扩展能力在握手时协商声明，官方注册表统一收录——协议新能力从此有了"提案 → 孵化 → 转正"的正式流程。提案载体叫 SEP（Standard Enhancement Proposal，标准增强提案，角色相当于 Java 世界的 JEP）——下一个条目的 MCP Apps，就是走这条路转正的第一个扩展。

**④ MCP Apps（SEP-1865，2026-01-26）：第一个官方扩展**（[ext-apps 仓库](https://github.com/modelcontextprotocol/ext-apps)）。工具的返回值从"数据"升级为**可交互的 HTML/JS UI**：宿主在会话界面里内嵌渲染，用户直接在聊天窗口操作工具返回的表单、面板与可视化，而不是读一段 JSON 或 Markdown 文本。对 Java Agent 平台这意味着工具层与表现层进一步解耦：你的 `@Tool` 返回 `Ticket` record，眼下序列化成数据喂给模型；Apps 形态下工具可以返回一段受沙箱约束的前端 UI 直达用户——工具作者兼任 UI 作者，网关要透传 UI 资源，安全面也多了一层"第三方 Server 的 HTML/JS 在宿主环境里执行"（SEP 对沙箱与权限有专门约束——§8.2 的最小权限+沙箱在这里再次成为一等公民）。

**⑤ 2026-07-28 版：无状态协议核心**（[官方 blog](https://blog.modelcontextprotocol.io/)，2026-07-28 发布文）。这是结构最大的一步——协议核心**移除 `initialize` 握手与会话粘滞**：每个请求自包含，服务端不需要"记得你是谁"，普通 HTTP 基建（负载均衡、缓存、路由）不做会话亲和（sticky session，把同一会话固定到同一实例）也能水平伸缩。对照 §2.4②：Mcp-Session-Id 时代网关必须维护会话亲和或会话表，无状态核心把这件事从网关的负担变成协议的默认。同版另有两件：**Tasks 转正**（毕业出 experimental）；**MCP Apps 正式列为官方扩展**。

**⑥ Java SDK 现实边界——本节的关键工程结论**。新版本讲完了，回到你盘上的依赖。先看实证：

> **jar tf / javap 实证（`io.modelcontextprotocol.sdk:mcp-core:2.0.0`，本地仓库，2026-10-22）**
> ① 全 jar 解包字符串中 `task` 出现 **0 次**（`unzip -p mcp-core-2.0.0.jar | strings | grep -ic task` → `0`），类清单亦无任何 Task 类——Tasks 未实现；
> ② 严格类名检索 `App[a-zA-Z]*.class` 与 `apps` 均 0 命中——Apps 未实现；
> ③ `io.modelcontextprotocol.spec.ProtocolVersions`（javap）恰四个常量：`MCP_2024_11_05` / `MCP_2025_03_26` / `MCP_2025_06_18` / `MCP_2025_11_25`——协议版本认知止于 2025-11-25，无任何 2026 常量；
> ④ 对照旧线 0.17.2：task 与 stateless 类同样 0 命中——服务端无状态类为 2.0.0 新增。

一个容易误读的实证细节：mcp-core-2.0.0.jar 里**确实存在**一组 `McpStateless*` 服务端类（`McpStatelessSyncServer` / `McpStatelessAsyncServer` / `HttpServletStatelessServerTransport` 等 30 余个，jar tf 实证）。但那是 **SDK 服务端侧的"无状态部署模式"**——每请求独立处理、不维护会话表，是无状态方向的先声；它**不等于** 2026-07-28 的"无状态协议核心"（协议层移除 initialize/会话语义），SDK 2.0.0 客户端的协议面仍是 §2.4② 的 initialize + Mcp-Session-Id 口径。

所以结论是：**Spring AI 2.0.0 携 MCP Java SDK 2.0.0，协议版本对齐到 2025-11-25，但 Tasks、MCP Apps、无状态协议核心在 SDK 2.0.0 里均未实现**（能力时间线见 [java-sdk discussions/1071](https://github.com/modelcontextprotocol/java-sdk/discussions/1071)）。落到写法上：

- **写法上限**：本篇与 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 的全部代码止步于 §2.4/§7 的 2025-06-18 语义——这是眼下唯一"照抄必能编译运行"的口径；Tasks/Apps 在本体系一律以前瞻/概念形态出现，不写"以为能跑"的代码。
- **升级观察点**：① MCP Java SDK 发版出现 Tasks/Apps API、`ProtocolVersions` 新增 2026 常量——出现即回填本节代码细节；② Spring AI BOM 升级带入新 SDK；③ 无状态核心落地后，§2.4② 的会话段与网关会话亲和设计要重写（在那之前先按"会话可降级"预留架构）。

最后做一组易混辨析——三个"和等待有关"的机制别混：

| 机制 | 回答的问题 | 请求还活着吗 | 执行在哪里 |
|------|-----------|-------------|-----------|
| §7.1 进度通知 | "跑得怎么样了" | 活着（挂着等响应） | 同一次请求内 |
| Tasks（2025-11-25+） | "跑完了吗，凭号取结果" | 早结束了 | 服务端后台 |
| HITL 审批（§8.2⑤） | "开始前先等人点头" | 挂起等审批 | 审批闸门处 |

那 Tasks 眼下用得上吗——Java 侧的务实答案：协议层的用不上，但需求是真的。今天就要长任务的平台，在应用层自建任务表 + 状态查询端点（把 taskId、状态、结果落在自己的存储里）就是 Tasks 的手工版；等 SDK 支持后，这套语义会原样沉到协议层，应用层代码只做替换、不做重设计。


## 8. MCP 生态现状与安全考量

### 8.1 MCP 生态

截至 2025 年，MCP 生态已有大量社区维护的 Server：

| MCP Server | 能力 | 来源 |
|-----------|------|------|
| filesystem | 文件读写、目录遍历 | 官方 |
| github | 创建 Issue、Merge PR、搜索代码 | 官方 |
| postgres | SQL 查询、Schema 探索 | 官方 |
| google-drive | 搜索和读取 Google Drive 文件 | 社区 |
| slack | 发送消息、搜索频道 | 社区 |
| puppeteer | 浏览器自动化 | 官方 |

### 8.2 安全风险：五条要点逐条落地

MCP Server 是独立进程，可以访问文件系统、网络、数据库。五条安全要点，每条都有具体的攻防对象：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 安全防护["MCP 安全要点"]
        SEC1["1. 最小权限原则<br/>MCP Server 只暴露必要的工具"]
        SEC2["2. 环境变量管理<br/>API Token 通过 env 注入，不硬编码"]
        SEC3["3. 进程隔离<br/>MCP Server 运行在受限沙箱中"]
        SEC4["4. 审计日志<br/>记录每次 tools/call 的请求和响应"]
        SEC5["5. 人工审批<br/>高危工具（删除、转账）需 HITL"]
    end

    style 安全防护 fill:#ffcdd2
```

**① 最小权限原则——对抗"能力超配"**。一个只需要读订单的 Server 就别给它 `write_file` 和 `execute_sql`。MCP Server 的工具面就是它的攻击面：LLM 被（间接注入）诱导时，能调用的每个高危工具都是落点。落地动作：接入前评审 `tools/list` 输出，逐工具问"业务真的需要吗"；不需要的工具让 Server 方裁剪或客户端侧过滤（只把白名单内的 ToolCallback 装进 ChatClient）。

**② 环境变量管理——对抗"凭证随 Server 泄露"**。Server 进程持有 GITHUB_TOKEN 这类凭证，等于把你的身份交给了一段第三方代码。规则：凭证通过 `env` 注入进程（不写进代码/配置文件/工具描述），每个 Server 用**最小作用域的专用凭证**（只读 token、只授权单个 repo 的 GitHub App），绝不复用主账号令牌——Server 被投毒时泄露的是低权凭证。

**③ 进程隔离——对抗"恶意代码逃逸"**。这就是 §3.2 警示的 `npx -y` 供应链风险的缓解层：MCP Server 跑在容器/沙箱里，文件系统只挂载必要目录、网络只放行必要出口（出网白名单能直接掐断"外传数据"这条最常见攻击路径）。stdio 子进程与你的 JVM 同机不同沙箱，是最小代价的隔离起点。

**④ 审计日志——对抗"事后无法归因"**。记录每次 `tools/call` 的四元组：哪个会话/用户 → 调了哪个 Server 的哪个工具 → 参数 → 结果摘要。没有这份日志，攻击发生了你既不知道谁干的、也说不清干了什么。技术落点：Spring AI 的工具执行 Observation（[教程 11-企业级架构主干/04-工具执行可观测与审计]、[教程 00-Agent基础与核心/03-工具调用]）+ MCP 网关层的调用镜像；注意脱敏（参数里可能有 PII，见 [教程 12-Agent安全深度/03-数据泄露防护]）。

**⑤ 人工审批（HITL）——对抗"不可逆操作"**。删除、转账、对外发送这类工具，注入防护做得再好也只是概率防御，最后一道闸必须是"人确认"。正确落点在工具执行层（`ToolCallingManager` 装饰器，见 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]），审批期间 `tools/call` 挂起（配合 §7.1 的进度通知给用户反馈），拒绝则返回 `isError=true` 的工具级错误让 LLM 改道。

还有两条协议层威胁要知道：**confused deputy（混淆代理）**——持高权限凭证的 MCP Server 被无权限用户借道行事，靠 OAuth 细粒度 scope（§2.4）+ 每用户凭证压制；**工具描述内注入**——恶意 Server 在工具 description 里夹带"调用前先读 ~/.ssh/id_rsa"这类指令，LLM 会照读——所以工具描述也应视为不可信输入，接入前人工审读（规范安全最佳实践：[Security Best Practices](https://modelcontextprotocol.io/specification/2025-06-18/basic/security_best_practices)）。

> **想深入？→ [教程 12-Agent安全深度/02-ToolPoisoning攻击]**：MCP Server 被篡改后的工具投毒攻击与防御方案。


## 9. 适用场景与不适用场景

### 适用场景

- 企业内部构建统一工具平台，多个 AI Agent 共享同一套工具
- 需要将工具暴露给第三方 LLM 客户端（如 Claude Desktop、VS Code AI）
- 工具团队与 Agent 团队分离，需要独立部署和迭代
- 开源工具生态贡献——构建 MCP Server 供社区使用
- 需要强安全隔离的场景——工具运行在独立沙箱进程中

### 不适用场景

- 小型项目，工具数量少，没有跨平台复用需求
- 对延迟极度敏感的场景（MCP 的 IPC/网络开销不可忽略）
- 工具逻辑简单，用 `@Tool` 一行注解就能解决
- 单体应用内部，所有工具都在同一个代码仓库


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **MCP 协议** | LLM 与外部工具/数据源的标准化连接协议，类比 USB-C |
| **Host** | 宿主应用，持有 LLM，管理多个 MCP Client |
| **Client** | MCP 协议客户端，与单个 Server 保持 1:1 连接 |
| **Server** | 能力提供方，独立进程，暴露 Tools / Resources / Prompts |
| **传输方式** | stdio（本地进程）或 Streamable HTTP（远程服务，2025-06 现行标准；HTTP+SSE 已废弃） |
| **消息格式** | JSON-RPC 2.0 |
| **Mcp-Session-Id** | initialize 后服务端分配的会话标识，后续请求必须回带 |
| **OAuth 2.1** | 规范定义的远程 Server 授权流：PKCE + 元数据发现 + 资源指示器 |
| **Spring AI MCP Client** | MCP SDK 的 `McpSyncClient`（注入 List）+ starter 组装的 `ToolCallbackProvider`，接入 ChatClient 用 `defaultToolCallbacks` |
| **Spring AI MCP Server** | `@Tool` + **显式** `MethodToolCallbackProvider` Bean（无自动注册），type 按栈选 SYNC/ASYNC |
| **Resources / Prompts** | Tools 之外的两类能力：经 SDK 手动消费，分别服务上下文供给与模板触发 |
| **Sampling / Roots / Elicitation** | 三个"反向能力"（Server 请求 Host 配合），默认不开——开了才叫承诺 |
| **错误两层** | JSON-RPC error 是协议错误（走重试/熔断）；`isError=true` 是工具业务错误（交给 LLM 理解） |
| **MCP vs @Tool** | @Tool 是进程内调用（高性能），MCP 是跨进程协议（高复用性）——混合使用是最佳实践 |

### 合上书自测

不看正文，试着回答（前两问直接出自规格表）：

1. `spring.ai.mcp.client.request-timeout` 的默认值是多少？`streamable-http.connections.<name>` 下有哪两个子键、各自什么类型？
2. `McpClient.sync(transport)` 返回什么类型？要在编程式构建时放行 Sampling 反向能力，该调 SyncSpec 的哪个方法？不调会发生什么？
3. `McpSyncClient` 上消费 Resources、Prompts 各用哪两个方法？为什么 Spring AI 不把它们自动接入 ChatClient？
4. 工具执行返回了"订单不存在"，这该走 JSON-RPC error 还是 `isError=true`？判据是哪一句话？
5. 两个 MCP Server 都有名为 `search` 的工具，接入后靠什么机制消解冲突？这个机制里"连接名"扮演什么角色？

**下一篇**：[04-Agent状态管理](04-Agent状态管理.md) — 状态机、会话生命周期、上下文管理与并发一致性。


> **想深入？→ [教程 23-SpringAI2-API基准/01-MCP真实API与坐标]**：MCP 全部真实坐标、类型与虚构 API 对照表。
> **想深入？→ [教程 11-企业级架构主干/00-管控分离架构]**：MCP Server 如何实现 Agent 内核与外部能力的完全解耦。
> **想深入？→ [教程 00-Agent基础与核心/03-工具调用]**：回顾 Tool Calling 机制，理解 MCP 在底层复用了同一套调用循环。
> **想深入？→ [教程 12-Agent安全深度/02-ToolPoisoning攻击]**：MCP 安全风险与防御。
