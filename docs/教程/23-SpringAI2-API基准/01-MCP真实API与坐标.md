# Spring AI 2.0 MCP 真实 API 与依赖坐标基准

> **定位**：本文是对 [教程 05-SpringAI核心机制/10-MCP协议 §API] 的深入展开，也是全体系的 **MCP API 真实性基准**：真实 starter 坐标、真实客户端类型（`McpSyncClient` 而非虚构的 `org.springframework.ai.mcp.McpClient`）、`@Tool` 暴露为 MCP 工具的正确姿势、Streamable HTTP 传输。前置阅读：[教程 05-SpringAI核心机制/10-MCP协议]。


## 1. 真实依赖坐标（对照表）

| 用途 | 真实坐标（Spring AI 2.0.0 生态，javap/本地仓库实证） | 审计发现的错误坐标 |
|------|--------------------------------|-------------------|
| MCP 客户端（同步+HTTP） | `org.springframework.ai:spring-ai-starter-mcp-client`（其 POM 传递 `spring-ai-autoconfigure-mcp-client-httpclient` + `spring-ai-mcp` + `spring-ai-mcp-annotations`） | ❌ `spring-ai-mcp-client-spring-boot-starter` |
| MCP 客户端（WebFlux 传输） | `org.springframework.ai:spring-ai-starter-mcp-client-webflux`（BOM 2.0.0 收录，本地仓库 jar 实证 2026-10-14；连带 `mcp-spring-webflux`） | ❌ `spring-ai-mcp-client-spring-boot-starter` |
| MCP 服务端（同步 Servlet） | `org.springframework.ai:spring-ai-starter-mcp-server` | ❌ `spring-ai-mcp-server-spring-boot-starter` |
| MCP 服务端（WebFlux） | `org.springframework.ai:spring-ai-starter-mcp-server-webflux` | 同上变体 |
| MCP 底层 SDK | `io.modelcontextprotocol.sdk` 三 jar：`mcp-core`（`McpSyncClient` 所在）/ `mcp` / `mcp-json-jackson3`（2026-10-08 拆分口径，本地仓库实证） | - |

> 使用规则不变：均需在 pom.xml 中添加依赖；版本随 Spring AI BOM 2.0.0 管理。

## 2. 客户端：真实类型与注入方式

### 2.1 自动配置注入的是什么

```java
// Spring AI 2.0.0 —— 自动配置提供的是 MCP SDK 的客户端与聚合 Provider
// McpSyncClient 来自 MCP SDK 2.0.0：io.modelcontextprotocol.client.McpSyncClient
//（javap 实证 mcp-core-2.0.0.jar；不是 org.springframework.ai.mcp.McpClient，也不是 .sdk.mcp 包）
private final List<McpSyncClient> mcpClients;          // 多 Server 时注入 List

// 或直接注入框架组装好的工具 Provider（推荐，省去手工转换）
private final ToolCallbackProvider mcpToolProvider;    // 自动发现全部 MCP 工具
```

### 2.2 真实调用签名

```java
// MCP SDK 真实 API（对比虚构形态）
ListToolsResult tools = mcpSyncClient.listTools();     // ❌虚构: mcpClient.listTools() 返回 List<Tool>
CallToolResult result = mcpSyncClient.callTool(
        new CallToolRequest("order.query", Map.of("orderId", "SO-123")));  // ❌虚构: callTool(String, Map) 裸签名
```

`McpSyncClient` 常用方法规格就地给全（`io.modelcontextprotocol.sdk:mcp-core:2.0.0` javap 复核于 2026-09-30）：

| 方法 | 返回类型 | 语义 |
|------|---------|------|
| `initialize()` | `McpSchema.InitializeResult` | 握手并交换能力（starter 自动配置已代劳） |
| `ping()` | `Object` | 心跳探活 |
| `listTools()` | `McpSchema.ListToolsResult` | 首页工具清单；返回值是 record，`tools()` 取列表、`nextCursor()` 判断是否还有下一页 |
| `listTools(String cursor)` | `McpSchema.ListToolsResult` | 按游标翻页（工具数超过一页时必须分页拉全） |
| `listTools(String cursor, Map extra)` | `McpSchema.ListToolsResult` | 翻页 + 请求级附加元数据 |
| `callTool(CallToolRequest)` | `McpSchema.CallToolResult` | 调用工具；`CallToolRequest` 是 record，构造器 `(String name, Map args)` / `(String name, Map args, Map meta)`，另有静态 `builder()` |

### 2.3 聚合多 Server 的正确方式

```java
// 多个 MCP Server → 一个 ToolCallbackProvider
@Bean
public ToolCallbackProvider tools(List<McpSyncClient> clients) {
    return new SyncMcpToolCallbackProvider(clients);   // 真实构造: 接受 List
    // ❌虚构形态: new SyncMcpToolCallbackProvider(mcpClient) 单参
    // ❌虚构形态: 注入 Map<String, McpClient>（不存在的注册机制）
}

// ChatClient 侧使用（真实方法名，2.0.0 统一入口）:
chatClient.prompt().tools(mcpToolProvider)
// defaultTools(...)/tools(Object...) 按 instanceof 分派 @Tool POJO / ToolCallback / ToolCallbackProvider
// ❌已废弃: .toolCallbacks(provider)——三个重载 @Deprecated(since="2.0.0", forRemoval=true)，3.0.0 移除，勿再使用
```

> **javap 实证**（`spring-ai-mcp-2.0.0.jar`）：`SyncMcpToolCallbackProvider` 共 4 个公开构造器——`(List<McpSyncClient>)`、`(McpSyncClient...)`、`(McpToolFilter, List<McpSyncClient>)`、`(McpToolFilter, McpToolNamePrefixGenerator, McpSyncClient...)`，另有静态 `builder()` 与静态 `syncToolCallbacks(List)`；`MethodToolCallbackProvider.builder().toolObjects(Object...)` 是 `@Tool` 工具对象装配为 Provider 的唯一入口（`spring-ai-model-2.0.0.jar`，`org.springframework.ai.tool.method` 包）。

```mermaid
sequenceDiagram
    participant C as ChatClient
    participant P as SyncMcpToolCallbackProvider
    participant S as McpSyncClient
    participant R as MCP Server（远端）
    C->>P: prompt().tools(provider)
    P->>S: listTools()
    S->>R: Streamable HTTP 请求
    R-->>S: ListToolsResult（tools + nextCursor）
    S-->>P: ListToolsResult
    P-->>C: 工具清单交给模型
    C->>P: 模型选择 order.query 并给出实参
    P->>S: callTool(new CallToolRequest(name, args))
    S->>R: Streamable HTTP 请求
    R-->>S: CallToolResult
    S-->>P: CallToolResult
    P-->>C: 工具结果回灌模型继续推理
```

读图引导：上半段是工具发现（`listTools()` 返回 `ListToolsResult`，工具多时靠 `nextCursor` 翻页），下半段是工具调用（`callTool(CallToolRequest)`）；中间的 `SyncMcpToolCallbackProvider` 把多个 `McpSyncClient` 聚合成模型可用的工具清单，所以注入处应是 `List<McpSyncClient>`，而不是凭空构造的 `Map<String, McpClient>`。

### 2.4 `McpToolUtils`：工具回调适配工具箱（javap 实证全方法面）

`org.springframework.ai.mcp.McpToolUtils`（`final` 工具类，`spring-ai-mcp-2.0.0.jar`）是"Spring AI 工具体系 ↔ MCP 协议规格"两套类型之间的官方转换缝——手工拼规格、动态挂工具、从 `ToolContext` 摸协议交换对象三个场景都落在它身上。全方法面：

| 方法 | 签名（javap 实证） | 场景 |
|------|-------------------|------|
| 回调→同步规格 | `toSyncToolSpecification(ToolCallback)` / `(ToolCallback, MimeType)` / `toSyncToolSpecifications(ToolCallback...)` / `toSyncToolSpecification(List<ToolCallback>)` → `List<McpServerFeatures$SyncToolSpecification>` | 编程式 MCP Server（§2.5 动态挂工具）把 `ToolCallback` 转成可直接注册的规格 |
| 回调→异步规格 | `toAsyncToolSpecification(...)` 同型四重载 → `AsyncToolSpecification`；`toStatelessAsyncToolSpecification(ToolCallback, MimeType)` 等无状态变体 | ASYNC/STATELESS 服务端同上 |
| 回调→ToolDefinition | `createToolDefinition(String, McpSchema$Tool)` | 反向：从协议层 `Tool` 造框架侧定义 |
| 摸协议交换对象 | `getMcpExchange(ToolContext)` → `Optional<McpSyncServerExchange>`；常量 `TOOL_CONTEXT_MCP_EXCHANGE_KEY` | `@Tool` 方法体里经 `ToolContext` 拿到 `McpSyncServerExchange`（sessionId/getClientInfo，11 篇 §3.3 的会话上下文表） |
| 客户端→回调 | `getToolCallbacksFromSyncClients(McpSyncClient...)` / `(List<McpSyncClient>)` → `List<ToolCallback>` | 不建 Provider、直接拿回调数组的轻量形态 |
| 命名 | `prefixedToolName(String, String)` / `(String, String, String)` / `format(String)` | 自定义前缀生成器（`McpToolNamePrefixGenerator` 实现）的工具方法 |

官方文档（MCP Utilities 页）给出的两个高频形态：多 Server 过滤聚合（按 `serverInfo().name()` 选子集再建 Provider）与静态 `SyncMcpToolCallbackProvider.syncToolCallbacks(clients)`（§2.3 已列）。`@Tool` 方法体里摸会话上下文的最小样例：

```java
// @Tool 方法内：从 ToolContext 取 MCP 协议交换对象（McpToolUtils 实证形态）
@Tool(description = "查询订单，按调用方租户过滤")
public Order query(@ToolParam(description = "订单号") String orderId, ToolContext ctx) {
    McpSyncServerExchange exchange = McpToolUtils.getMcpExchange(ctx).orElse(null);
    String tenant = exchange != null
            ? exchange.getClientInfo().name()   // 握手上报的 clientInfo 当租户线索（生产应换正式租户头）
            : "unknown";
    return orderService.query(orderId, tenant);
}
```

## 3. 服务端：@Tool 暴露为 MCP 工具

> **审计教训**：`@Component + @Tool` **不会**自动注册到内建 MCP Server——必须显式声明 `ToolCallbackProvider` Bean。

```java
// Spring AI 2.0.0 —— 正确姿势（缺 Provider 不生效）
@Component
public class OrderTools {
    @Tool(description = "按订单号查询订单状态")
    public OrderStatus queryOrder(@ToolParam(description = "订单号") String orderId) {
        // 真实方法体:按订单号查库并返回(此处给最小可编译实现)
        return orderRepository.findByOrderId(orderId);
    }
}

@Configuration
public class McpServerConfig {
    @Bean
    public ToolCallbackProvider orderToolProvider(OrderTools tools, /* 其他工具对象 */) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools /*, moreTools */)
                .build();
    }
}
```

```mermaid
classDiagram
    class OrderTools {
        +queryOrder(String orderId) OrderStatus
    }
    class ToolCallbackProvider {
        <<interface>>
    }
    class MethodToolCallbackProvider {
        +builder() Builder
    }
    class MethodToolCallbackProviderBuilder["MethodToolCallbackProvider.Builder"] {
        +toolObjects(Object...) Builder
        +build() ToolCallbackProvider
    }
    class McpServerConfig {
        +orderToolProvider(OrderTools) ToolCallbackProvider
    }
    MethodToolCallbackProviderBuilder ..> OrderTools : toolObjects 扫描 @Tool
    MethodToolCallbackProvider ..> MethodToolCallbackProviderBuilder : static builder()
    MethodToolCallbackProvider ..|> ToolCallbackProvider
    McpServerConfig ..> MethodToolCallbackProvider : 声明 Bean
```

读图引导：服务端暴露链从 `McpServerConfig` 声明 Bean 开始——`MethodToolCallbackProvider.builder().toolObjects(...)` 扫描 `@Tool` 方法，产出的 `ToolCallbackProvider` 才是 MCP Server 真正认识的工具来源；`@Component + @Tool` 本身不在这条链上，所以缺 Provider 就不生效。

## 4. 传输协议：Streamable HTTP 是现行标准

| 传输 | 规范状态 | 说明 |
|------|---------|------|
| stdio | 稳定 | 本地子进程场景 |
| HTTP+SSE（旧） | **2025-03 规范后废弃** | 旧稿大量示例停留在它——需更新 |
| Streamable HTTP | **现行标准**（2025-03+） | 单端点 POST+mixin 流式响应，取代 HTTP+SSE |

> **版本边界框注（2026-07）**：本表"现行标准"的口径止步于 2026-07-28 版规范——该版起无状态协议核心移除 `initialize`/会话粘滞，传输与会话语义再度演进。本教程与 Spring AI 2.0.0（MCP Java SDK 2.0.0，`ProtocolVersions` 最高收录 2025-11-25）的写法仍以 2025-06-18 语义为准。演进全貌见 [教程 05-SpringAI核心机制/10-MCP协议 §6.2]。

```yaml
# 客户端连接配置（javap 实证 McpStreamableHttpClientProperties）
# 真实键结构：spring.ai.mcp.client.streamable-http.connections.<name>.{url, endpoint}
spring:
  ai:
    mcp:
      client:
        streamable-http:
          connections:
            server1:
              url: https://tools.internal/mcp
        # ❌ 错误写法: spring.ai.mcp.client.streamable-http-connections（把前缀与字段名连写）
        # ❌ 虚构: spring.ai.mcp.client.servers 扁平列表
```

**旧稿必修点**（教程 03-WebFlux与响应式编程/00-WebFlux从零入门 / 前沿 04 / 项目 03）：传输层对照表补 Streamable HTTP 行；`HttpSseClientTransport` 的近似拼写更正为现行 SDK 类名（以所引版本 SDK 为准，建议统一走 starter 自动配置少手写传输类）。

## 5. MCP 高级能力的真实形态（简表）

| 能力 | 真实机制 | 本体系落点 |
|------|---------|-----------|
| OAuth 2.1 授权 | 规范定义的授权流（2025-04+ 修订）；Java 侧由 HTTP 客户端层集成 | [项目 08 v3] |
| Sampling | 服务端发起的补全请求，客户端授权代理 | [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §Sampling]、[项目 08 v3 管控] |
| Elicitation | 服务端向用户请求输入的表单机制 | [项目 08 v3 管控] |
| Roots | 客户端暴露文件系统根给服务端 | [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §Roots] |
| Tasks（异步任务原语，call-now-fetch-later） | 2025-11-25 规范引入（experimental）→ 2026-07-28 转正；**SDK 2.0.0 未支持，前瞻**——勿据此写实现代码 | [教程 05-SpringAI核心机制/10-MCP协议 §6.2] |

## 6. 全局替换规则

| 从（虚构/过时） | 到（基准） |
|----------------|-----------|
| `org.springframework.ai.mcp.McpClient` / `.sdk.mcp.McpSyncClient` | `io.modelcontextprotocol.client.McpSyncClient`（MCP SDK 2.0.0，注入 List） |
| `callTool(name, argsMap)` | `callTool(new CallToolRequest(name, argsMap))` |
| `mcpClient.listTools()` 直返工具列表 | 返回 `ListToolsResult` 解包 |
| `spring-ai-mcp-*-spring-boot-starter` | `spring-ai-starter-mcp-*` |
| `.toolCallbacks(provider)`（三个重载 @Deprecated 2.0.0） | `.tools(provider)` / `defaultTools(Object...)` |
| HTTP+SSE 传输表 | Streamable HTTP 为现行标准 |
| `@Tool` "自动注册" | 显式 `MethodToolCallbackProvider` Bean |

## 7. 总结

| 概念 | 一句话 |
|------|--------|
| 客户端类型 | MCP SDK 的 `McpSyncClient`，注入 List，聚合用 `SyncMcpToolCallbackProvider(List)` |
| 服务端暴露 | `@Tool` + 显式 `MethodToolCallbackProvider`，缺一不生效 |
| 坐标 | `spring-ai-starter-mcp-*` 家族 |
| 传输 | Streamable HTTP 是现行标准，HTTP+SSE 已废弃 |
| 存疑写法 | 以 starter 自动配置优先，手写传输类需对照 SDK 版本 |

### 合上书自测

1. 自动配置注入的 MCP 客户端类型是什么？为什么不能注入 `Map<String, McpClient>`？
2. `mcpSyncClient.listTools()` 的返回类型是什么？工具数量超过一页时怎么拿全？
3. `@Component + @Tool` 为什么不会自动注册为 MCP 工具？缺的那一环是什么 Bean？
4. WebFlux 技术栈下客户端传输层该引哪个依赖？（提示：`spring-ai-starter-mcp-client-webflux` 真实存在，本地仓库 jar 可实证）
5. HTTP+SSE 与 Streamable HTTP 在 MCP 规范里各处于什么状态？
