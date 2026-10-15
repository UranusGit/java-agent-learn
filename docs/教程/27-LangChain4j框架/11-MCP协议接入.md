# MCP 协议接入

> **定位**：本篇讲 LangChain4j 的 MCP 客户端——为什么它是自研协议栈而非包装官方 SDK、`DefaultMcpClient` 的连接生命周期与超时体系、三种传输怎么选、`McpToolProvider` 的多服务器治理与运行时热插拔，以及与 Spring AI MCP 客户端的配置面对照。读者画像：已掌握 04 篇工具系统（`ToolProvider` SPI）的开发者。前置阅读：[教程 27-LangChain4j框架/04-工具调用全解]。所有签名以本地 `langchain4j-mcp:1.22.0-beta32` jar 与源码实证为准。

## 1. 地图：MCP 在 LangChain4j 里的位置

**先立核心事实**：`langchain4j-mcp` 是**自研实现**——它自带 JSON-RPC 协议层（`dev.langchain4j.mcp.protocol.*`），pom 依赖只有 `langchain4j` + Jackson + HTTP 客户端 SPI，**不依赖 MCP 官方 Java SDK**。这与 Spring AI 的选择相反（Spring AI 包装官方 `mcp-core` 的 `McpSyncClient`，见 CLAUDE.md 的 MCP 坐标铁律）。自研的代价是协议演进要自己跟（好在它跟得很紧，支持到 2026-07-28 协议）；收益是零外部依赖、错误语义与自家工具系统深度打通。

MCP 在框架里的挂点就是 04 篇的 `ToolProvider` SPI——`McpToolProvider` 是它的头号实现：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 320, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    AIS["AiService<br/>工具循环"] --> TP["McpToolProvider<br/>（ToolProvider SPI 实现）"]
    TP --> C1["McpClient A<br/>（key 显式命名）"]
    TP --> C2["McpClient B"]
    C1 --> T1["StreamableHttp<br/>传输"]
    C2 --> T2["Stdio<br/>子进程传输"]
    T1 --> S1["MCP 服务器 A<br/>HTTP 端点"]
    T2 --> S2["MCP 服务器 B<br/>本地进程"]
    TP -.工具规格+执行器.-> AIS
```

口诀先立：**"协议自研，挂点唯一——MCP 服务器再多，到 AiService 手里都是一份工具清单。"**

## 2. 连接生命周期：DefaultMcpClient 的合同

`McpClient` 接口（`extends AutoCloseable`）的方法面覆盖 MCP 全能力：`listTools()` / `executeTool(request)`（+ 异步 `executeToolAsync`，不支持时返回失败 future——fail-loud 哲学再现）/ `listResources` / `readResource` / `listPrompts` / `getPrompt` / `checkHealth()`（ping 探活）。`DefaultMcpClient.Builder` 约 30 个方法，挑影响架构决策的讲：

| 配置 | 默认 | 架构含义 |
|---|---|---|
| `key(String)` | **`UUID.randomUUID()`** | 多 client 时务必显式——随机 key 让日志/监控无法关联 |
| `protocolVersion(String)` | 自动探测 | 先探新协议（2026-07-28）失败回落 legacy（2025-11-25 / 2024-11-05）；**探测多一个往返**，已知版本显式设置可省——"老服务器收到未知方法就断连"的解法 |
| `initializationTimeout` | 30s | 握手超时 |
| `toolExecutionTimeout` | 60s | 单工具执行超时（可改超时文案） |
| `cacheToolList` | **true** | 工具表缓存直到服务器发 list-changed 通知；老 server 不发通知 → `evictToolListCache()` 或 `cacheToolList(false)` |
| `autoHealthCheck(Interval)` | true / 30s | 自动 ping |
| `multiRoundTripMaxRetries` | 3 | 多轮往返重试 |
| `metaSupplier(McpMetaSupplier)` | 空 | **每个请求的 `_meta`**——traceparent 等分布式追踪上下文跨进程传递的正规入口 |

上表的几个行为在时间轴上的位置——握手、工具发现（缓存生效点）、工具执行三段，出错时先对图定位在哪一段：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant A as 应用 / McpToolProvider
    participant C as DefaultMcpClient
    participant S as MCP 服务器

    A->>C: build() / start()
    C->>S: initialize 握手（协议版本自动探测）
    Note over C,S: initializationTimeout=30s 内完成
    A->>C: listTools()
    C->>S: tools/list（首次）
    C-->>A: 工具清单（cacheToolList=true 起缓存）
    Note over C: 之后直达缓存，等 list-changed 通知才失效
    A->>C: executeTool(request)
    C->>S: tools/call（toolExecutionTimeout=60s）
    S-->>C: 工具结果
    C-->>A: 结果
```

**工具表缓存是运维盲区第一名**：服务器端动态加减工具后，客户端靠 `list-changed` 通知失效缓存；直连不支持通知的老 server 时，LLM 永远看到旧清单——不报错、只是"新工具叫不动"。生产监控加一条：对比 server 侧工具数与 `listTools().size()`。

## 3. 三种传输与选型

| Transport | 关键 builder 参数 | 适用 |
|---|---|---|
| `StdioMcpTransport` | `command(List)`（子进程命令）/ `environment(Map)` / `workingDirectory(Path)` / `logEvents` | 本地子进程；Docker 化 = command 写 docker 命令，或独立模块 `langchain4j-mcp-docker` 的 `DockerMcpTransport`（image/dockerHost） |
| `StreamableHttpMcpTransport` | `url`（服务器 POST 端点）/ `customHeaders`（Map/Supplier 三重载——动态鉴权头）/ `timeout` / `sslContext` / `setHttpVersion1_1()` / `followRedirects` | 标准远程协议（主流选择） |
| `WebSocketMcpTransport` | `url` / `timeout` | **非标准扩展**，兼容 Quarkus MCP Server 的 WebSocket 实现——除非你明确要它，别选 |

`customHeaders(Supplier)` 三重载与 09 篇滚动凭证同一套路；`setHttpVersion1_1()` 与 09 篇 h2c 坑同源（自建网关连不上先降版本）。

## 4. McpToolProvider：多服务器治理

`McpToolProvider implements ToolProvider` 的 builder 面覆盖了企业治理的全部需求（javap + 源码实证）：

| 方法 | 默认 | 说明 |
|---|---|---|
| `mcpClients(List / McpClient...)` | 必填 | 多 server 聚合成一份工具清单（旧 API `delegateToSingleServer` 已删除） |
| `filter(BiPredicate<McpClient,ToolSpecification>)` | 无 | 多次调用 AND 叠加；**在名字映射之前**应用（拿到原始名） |
| `filterToolNames(String...)` | 无 | 按名快捷过滤 |
| `failIfOneServerFails(boolean)` | **false** | 单 server 拉工具失败默认**忽略继续**——容错优先；要严格模式显式开 |
| `toolNameMapper(BiFunction<Client,Spec,String>)` | 无 | 逻辑名映射（重名消解/前缀化）；与 `toolSpecificationMapper` **互斥**，同设抛异常 |
| `toolWrapper(Function<ToolExecutor,ToolExecutor>)` | 无 | 执行器包装（tracing/审计钩子） |
| `resourcesAsToolsPresenter(...)` | 默认实现 | 把资源暴露成 `list_resources`/`get_resource` 两个合成工具 |
| `alwaysVisibleToolNames(...)` | 无 | 配 04 篇工具搜索时的白名单 |

对照 Spring AI 的工具名前缀生成器（`DefaultMcpToolNamePrefixGenerator`，CLAUDE.md MCP 铁律提到多 server 自动加前缀）——LangChain4j 的对应物就是 `toolNameMapper`，**默认不加前缀**，多 server 工具重名要自己映射。

## 5. 基础案例：连接、验证、挂载三步

MCP 连通性可以**独立于模型验证**——先连上、列出工具清单，再挂进 AiService：

```java
// src/main/java/demo/l4j/McpDemo.java
package demo.l4j;

import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.service.tool.ToolProvider;

import java.util.List;

public class McpDemo {

    public static void main(String[] args) throws Exception {
        // LangChain4j 1.22.0-beta32：MCP 客户端三步——传输 → 客户端 → Provider
        McpTransport transport = new StreamableHttpMcpTransport.Builder()
                .url("http://localhost:9001/mcp")           // 你的 MCP 服务器 POST 端点
                .timeout(java.time.Duration.ofSeconds(30))
                .logRequests(true)                          // 排查期打开：能看到 JSON-RPC 全过程
                .logResponses(true)
                .build();

        McpClient mcpClient = DefaultMcpClient.builder()
                .key("tools-gateway")                       // 显式命名：日志与监控按 key 关联
                .transport(transport)
                .build();
        mcpClient.checkHealth();                            // ping 探活：连接问题在这里暴露

        mcpClient.listTools()                               // 独立于 LLM 的连通性验证
                .forEach(t -> System.out.println("[工具] " + t.name() + " — " + t.description()));

        ToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(List.of(mcpClient))
                .build();                                   // 挂进 AiServices：.toolProvider(toolProvider)

        System.out.println("Provider 就绪：" + toolProvider);
        mcpClient.close();                                  // AutoCloseable：用完关
    }
}
```

**✅ 立即验证**：任起一个支持 Streamable HTTP 的本地 MCP 服务器（如官方 SDK 的示例 server 或你教程 25 夹用过的任一 server）后运行。预期输出：若干行 `[工具] 名称 — 描述` + `Provider 就绪：...`；`checkHealth()` 不抛异常即连接健康。失败排查：连接拒绝——url 指向的是 POST 端点不是根路径；握手超时——老 server 对探测请求断连，显式 `.protocolVersion("2025-11-25")` 跳过探测；工具清单为空——server 侧工具没注册或被 filter 滤掉。

## 6. 运行时热插拔与错误语义

**热插拔**：`McpToolProvider` 实例是可变的——`addMcpClient` / `removeMcpClient` / `addFilter` / `setToolNameMapper` 都是实例方法（`CopyOnWriteArrayList` + `AtomicReference` 支撑），可以在运行期接断服务器（如按租户动态挂专属 MCP server）。配合 04 篇"`isDynamic()=true` 每轮刷新但只增不减"的红线理解：热插拔改的是**供给源**，已进过对话的工具规格不会被撤回。

**错误语义**是自研协议栈的深度红利：服务器返回应用级错误（`isError: true`）时抛 `McpApplicationErrorException extends ToolExecutionException`，且**实现了 `ToolErrorVisibleToLlm`**——配 04 篇的 `failInvocationUnlessVisibleToLlm()` 处理器时，服务器写给模型看的错误文本会自动送达 LLM 让它自行反应；协议级错误（调用本身失败）才失败整个 AI Service 调用。观测挂点是 `McpClientListener`（51 个 default 回调：每个协议动作的 before/after/onError 三段式 + 服务器通知回调），每个回调注入 `McpCallContext`。

另有两个企业向细节：`metaSupplier` 给每个请求的 `_meta`（traceparent 跨进程传递的正规入口——教程 14 夹全链路追踪在 MCP 场景的接点）；工具响应的 `_meta` 默认**不透传**（`returnToolResultAttributes(true)` 才开，开之前想想体积——它随结果进记忆）。

## 7. 与 Spring AI MCP 客户端对照

你已深学 Spring AI 的 MCP 集成（`spring-ai-starter-mcp-client`），两个栈的配置面对照一张表：

| 维度 | Spring AI 2.0 | LangChain4j 1.22 |
|---|---|---|
| 协议栈 | 包装官方 `mcp-core`（`McpSyncClient`） | **自研** JSON-RPC 协议层 |
| 配置面 | 全 YAML（`spring.ai.mcp.client.streamable-http.connections.<name>.url`） | 全代码（`DefaultMcpClient.builder()`；starter 化程度低） |
| 多 server 工具名 | 自动加连接前缀（`DefaultMcpToolNamePrefixGenerator`） | 默认不加，`toolNameMapper` 自己映射 |
| 失败隔离 | 无内建 | `failIfOneServerFails` 默认容错 |
| 资源/提示 | 客户端能力内建 | 同样内建（resources/prompts 方法族 + 合成工具呈现） |
| 传输 | stdio / SSE / Streamable HTTP | stdio / Streamable HTTP / WebSocket（非标） |
| 与工具系统缝合 | `SyncMcpToolCallback implements ToolCallback` | `McpToolProvider implements ToolProvider` |

选型含义：**配置驱动的标准化接入选 Spring AI 的 YAML 面；需要热插拔、逻辑名映射、失败隔离策略、`_meta` 传递这类治理粒度的场景，LangChain4j 的代码面给得更全。**

## 8. 场景边界与架构师坑位

**适用场景**：企业工具网关（多 MCP server 聚合 + 过滤 + 逻辑名）；按租户动态挂载工具；MCP 调用链路追踪（metaSupplier + listener）；与 Quarkus MCP Server 的深度集成。

**不适用场景**：单进程内嵌工具（04 篇 `tools(...)` 更直接）；需要 YAML 配置面的运维模式（Spring AI MCP 更顺手）；订阅资源更新（`subscribeToResource` 已 @Deprecated，现代协议用 `subscribeToResources` 批量版——注意它是**阻塞**等确认的，且回调里不能再调它，死锁）。

坑位清单：

1. **key 默认随机 UUID**：监控/日志关联失效——多 client 必显式；
2. **工具表缓存盲区**：老 server 不发 list-changed → LLM 看旧清单——对账监控；
3. **协议探测多一跳**：延迟敏感场景显式 `protocolVersion`；
4. **`failIfOneServerFails` 默认 false**：静默容错可能掩盖 server 挂掉——配健康检查与告警，别只靠默认；
5. **`_meta` 默认不透传**：需要追踪属性时显式开，评估记忆体积；
6. **WebSocket 传输非标准**：仅 Quarkus server 保证兼容。

## 9. 规格参考：本篇用到的全部 API

| API | 关键签名/默认值 |
|---|---|
| `McpClient`（接口，extends AutoCloseable） | `listTools()` / `executeTool(request)` / `executeToolAsync(...)` / `listResources / readResource / listPrompts / getPrompt` / `checkHealth()` / `subscribeToResources(List)`（阻塞） |
| `DefaultMcpClient.builder()` | 约 30 方法；关键默认：key=UUID / 探测协议 / init 30s / toolExec 60s / cacheToolList=true / healthCheck 30s / metaRetries 3 |
| `StreamableHttpMcpTransport.Builder` | `url / customHeaders(Map\|Supplier\|McpHeadersSupplier) / timeout / sslContext / setHttpVersion1_1() / followRedirects / logRequests / logResponses` |
| `StdioMcpTransport.Builder` | `command(List) / environment / workingDirectory / logEvents` |
| `McpToolProvider.builder()` | `mcpClients / filter(叠加 AND) / filterToolNames / failIfOneServerFails(默认 false) / toolNameMapper（与 specMapper 互斥）/ toolWrapper / resourcesAsToolsPresenter / alwaysVisibleToolNames` |
| `McpToolProvider` 实例方法 | `addMcpClient / removeMcpClient / addFilter / setFilter / setToolNameMapper`（运行时热插拔） |
| `McpApplicationErrorException` | extends ToolExecutionException，implements `ToolErrorVisibleToLlm` |
| `McpClientListener` | 51 个 default 回调（before/after/onError × 协议动作 + 服务器通知） |
| `metaSupplier(McpMetaSupplier)` | 每请求 `_meta`（traceparent 传递入口） |

## 10. 适用与不适用

**适用场景**：把外部工具生态（文件系统、数据库、第三方 SaaS、企业内部服务）聚合进智能体的标准通道；多 server 治理与租户级动态挂载；MCP 服务器的健康监控与调用审计。

**不适用场景**：进程内静态工具（MCP 的跨进程开销不值得）；高频低延迟工具调用（每调一跳 JSON-RPC + 可能的 HTTP 往返，热点工具本地化更好）。

## 11. 小结

金句收束：**协议自研，挂点唯一，治理自选——MCP 服务器再多，到智能体手里都是一份带过滤器的工具清单。**

合上书自测：

1. LangChain4j 的 MCP 客户端与 Spring AI 的根本差异是什么（协议栈层面）？
2. `key` 的默认值是什么问题？`cacheToolList` 的运维盲区怎么发生？
3. 协议自动探测多花什么代价？"老服务器断连"怎么解？
4. `failIfOneServerFails` 默认值与它的风险是什么？
5. 应用级错误与协议级错误的语义分野在哪？`ToolErrorVisibleToLlm` 起什么作用？
6. `metaSupplier` 是全链路追踪的哪个接点？

下一钩子：单智能体的能力都齐了，怎么让多个智能体分工协作——下一篇进入 beta 线的 `langchain4j-agentic`：`@Agent` 声明、AgenticScope 共享状态、顺序/并行/循环/条件四种工作流与监督者模式。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-mcp 1.22.0-beta32 jar javap + 139 个源码文件全览 + pom 依赖实证"无官方 SDK"；`delegateToSingleServer` 已删除为全源码 grep 结论）。
