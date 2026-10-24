# MCP 协议接入

> **定位**：本篇讲 LangChain4j 的 MCP 客户端——为什么它是自研协议栈而非包装官方 SDK、`DefaultMcpClient` 的连接生命周期与超时体系、三种传输怎么选、`McpToolProvider` 的多服务器治理与运行时热插拔，以及与 Spring AI MCP 客户端的配置面对照；并把连接开销、工具清单 token 与命名冲突算成可校准的预算账。读者画像：已掌握 04 篇工具系统（`ToolProvider` SPI）的开发者。前置阅读：[教程 27-LangChain4j框架/04-工具调用全解]。所有签名以本地 `langchain4j-mcp:1.22.0-beta32` jar 与源码实证为准。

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

| 配置 | 默认（javap -c 实证） | 架构含义 |
|---|---|---|
| `key(String)` | **`UUID.randomUUID()`** | 多 client 时务必显式——随机 key 让日志/监控无法关联 |
| `clientName / clientVersion` | `"langchain4j"` / `"1.0"` | 握手时上报的客户端身份；server 侧按它做配额与兼容分支 |
| `protocolVersion(String)` | 空 = 自动探测 | 先探新协议（2026-07-28）失败回落 legacy（2025-11-25 / 2024-11-05）；**探测多一个往返**，已知版本显式设置可省——"老服务器收到未知方法就断连"的解法 |
| `initializationTimeout` | 30s | 握手超时 |
| `protocolDetectionTimeout` | **跟随 initializationTimeout（30s）** | 只约束"探测那一次"，不是总握手预算 |
| `toolExecutionTimeout` | 60s | 单工具执行超时（可改超时文案） |
| `resourcesTimeout` / `promptsTimeout` | 60s / 60s | 资源读取与提示词获取各自的超时 |
| `pingTimeout` | 10s | 健康探测单次 ping 超时 |
| `reconnectInterval` | 5s | 传输层重连间隔 |
| `autoHealthCheck(boolean)` + `autoHealthCheckInterval(Duration)` | true + 30s | 自动 ping：**每 client 一个单线程调度器**，每 30s 一跳 |
| `cacheToolList` | **true** | 工具表缓存直到服务器发 list-changed 通知；老 server 不发通知 → `evictToolListCache()` 或 `cacheToolList(false)`（资源表/提示词表同理，默认也 true） |
| `subscribeToToolListChanges` | true | 现代协议下订阅清单变更；老 server 不认时关掉可少一轮协商 |
| `multiRoundTripMaxRetries` | 3 | **只作用于现代协议的 `input_required` 多轮往返**（javap 实证 `handleMultiRoundTrip` 使用点），不是普通工具调用的重试 |
| `metaSupplier(McpMetaSupplier)` | 空 | **每个请求的 `_meta`**——traceparent 等分布式追踪上下文跨进程传递的正规入口 |
| `toolExecutionTimeoutErrorMessage` | `"There was a timeout executing the tool"` | 超时返回给模型的文本——可直接改成业务话术 |
| `toolResultConverter` / `toolResultExtractor` | 只设其一 | 两者同时设置抛 `IllegalArgumentException`（构造器实证），旧 extractor 走兼容适配器 |

**超时是一组，不是一个**——三条独立预算叠在同一次调用上：HTTP 传输的 `StreamableHttpMcpTransport.Builder.timeout`（单次 HTTP 往返）→ 客户端的 `toolExecutionTimeout`（一次工具调用）→ 上层 Agent 的 `maxToolCallingRoundTrips`（工具循环总轮数）。设计规则只有一条：**传输超时必须 ≥ 客户端工具超时**，否则 HTTP 先断，你精心设置的 60s 工具预算永远等不到；反过来，想让某类慢工具活满 60s，传输层就不能停在 30s。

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

### 3.1 传输的量化账：一次工具调用花在哪

把一次 MCP 工具调用的延迟拆开，账目只有四段：

| 段 | Stdio | Streamable HTTP | 可控旋钮 |
|---|---|---|---|
| 建立 | 子进程启动 + 握手（**冷启动最贵**） | TCP/TLS + 握手（连接池可摊薄） | client 复用、`protocolVersion` 显式化 |
| 序列化 | JSON-RPC 编解码（本地，亚毫秒级） | 同左 | 参数别塞大对象 |
| 传输 | 本地管道 RTT（微秒~毫秒级） | 网络 RTT（同机房个位数 ms，跨区几十 ms） | `timeout`、`setHttpVersion1_1()` |
| 服务端处理 | 工具执行本身（常是主项） | 同左 | `toolExecutionTimeout` 与业务 SLA 对齐 |

两条工程推论（不是框架保证，是容量评审的起点）：

1. **并发形态不同**：Stdio 一个 client 共用一根子进程管道——请求可以多路复用，但吞吐与并行度最终取决于 server 是否并发处理，客户端侧没有连接池可扩；HTTP 传输走连接池，可并发多请求。要稳定并发调多个工具，选 HTTP（或为每个子进程建独立 client）。
2. **client 是长生命周期对象，不是请求对象**：构造 `DefaultMcpClient` 会立刻启动传输、做握手并拉起健康检查线程（构造器字节码实证）；按请求 new 一个 = 每次都付冷启动与一次探测往返。正确姿势是**每 server 一个 client，应用级单例，`close()` 跟应用生命周期走**。

**容量口算**：设同机房 HTTP RTT 2ms、工具服务处理 50ms、JSON-RPC 开销 1ms，单次调用约 53ms；若串行跑 20 个工具就是 1.06s——**这时瓶颈是编排串行，不是 MCP 协议**。先量服务端处理时间，再决定要不要把工具调用并发化（04 篇 `executeToolsConcurrently`），别把账记到传输层头上。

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

### 4.1 工具名冲突是硬失败，不是后者覆盖

很多人以为"重名就按顺序覆盖"，实际是**构建期直接炸**：`ToolProviderResult.Builder` 收尾时用 `Map.putIfAbsent` 做重名检查（`buildFinalToolList` 字节码实证），一旦发现同名工具就抛 `IllegalConfigurationException`。所以两个 MCP server 都提供 `search` 时，不是"后挂的赢"，而是整个 AiService 装配失败——这个失败来得早、来得响，反而比静默覆盖安全，但要求你**在设计期就规划命名空间**。

正解是在 `toolNameMapper` 里前缀化，`BiFunction` 的第一个参数就是 `McpClient`，`client.key()` 天然是命名空间：

```java
// 工具名映射：server key 做前缀，重名从"装配失败"变成"天然共存"
McpToolProvider.builder()
        .mcpClients(clientA, clientB)                  // key 已显式命名：crm / erp
        .toolNameMapper((client, spec) ->
                client.key() + "__" + spec.name())      // crm__search / erp__search
        .build();
```

三条命名纪律：① 分隔符只用下划线或中划线——工具名通常要过 `^[a-zA-Z0-9_-]+$`（CLAUDE.md 工具命名铁律），点号会被供应商 400；② 映射发生在 `alwaysVisibleToolNames` 判断**之前**（字节码顺序实证），白名单要写映射后的名字；③ `filter` 看到的仍是**原始名**，过滤与命名两套口径别混。上线前加一条启动断言：把所有 spec 名收集计数，`size == distinct().size()` 不成立就拒绝启动——比等 AiService 构建报错更早暴露。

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

**错误语义**是自研协议栈的深度红利：服务器返回应用级错误（`isError: true`）时抛 `McpApplicationErrorException`（`extends LlmVisibleToolExecutionException` → `ToolExecutionException`，实现 `ToolErrorVisibleToLlm`）——配 04 篇的 `failInvocationUnlessVisibleToLlm()` 处理器时，服务器写给模型看的错误文本会自动送达 LLM 让它自行反应；协议级错误（调用本身失败）才失败整个 AI Service 调用。观测挂点是 `McpClientListener`（51 个 default 回调：每个协议动作的 before/after/onError 三段式 + 服务器通知回调），每个回调注入 `McpCallContext`。

### 6.1 失败语义矩阵：五种异常，五种处置

自研协议栈的"错误语义深度"具体就落在这组异常上（javap 实证类层次）：

| 异常 | 继承关系 | 触发时机 | 模型可见？ | 处置 |
|---|---|---|---|---|
| `McpApplicationErrorException` | `LlmVisibleToolExecutionException` → `ToolExecutionException`，实现 `ToolErrorVisibleToLlm` | 服务器返回 `isError: true`（工具业务失败） | **是**（`messageForLlm()`） | 配 04 篇可见性处理器，把服务器错误文本交给模型自纠 |
| `McpException` | `LangChain4jException` | 协议级 JSON-RPC 错误 | 否 | 读 `errorCode()` / `errorDataAsMap()` 分类；按协议问题告警 |
| `IllegalResponseException` | `LangChain4jException` | 响应结构不符合协议 | 否 | 视为 server 契约破坏，隔离该 server |
| `DefaultMcpClient$McpOperationTimeoutException` | `TimeoutException`（包私有内嵌类，外部不可直接 catch） | 单次操作超时 | 否 | 按 `TimeoutException`/通用异常兜底；先查服务端处理耗时，再决定调大 `toolExecutionTimeout` 还是换路 |
| 传输层失败 | `transport.onFailure` 回调 | 管道/连接断开 | 否 | 所有 pending 操作一起失败；靠健康检查与重连兜底 |

注意第一条的措辞：`McpApplicationErrorException` **不是**直接 `extends ToolExecutionException`，而是经由 `LlmVisibleToolExecutionException` 继承——但结论不变：它仍是工具执行异常，且带"给模型看"的通道。区分它和 `McpException` 是排障分水岭：**应用错误是工具"办砸了"，协议错误是连接"说不通"**，前者该让模型重试/换参，后者该让人修基础设施。

`failIfOneServerFails` 的两态也在这里收口：默认 `false` 时，单 server 拉工具失败只打一条 WARN（字节码里的原文是 `"Failed to retrieve tools from MCP server"`）并跳过该 server，其余照常聚合；设 `true` 则直接抛出、整次装配失败。默认容错适合"多 server 有一个可选"的网关，严格模式适合"少一个 server 业务就不完整"的核心链路——**选哪种取决于该 server 是不是可缺省件，而不是取决于想让启动更顺利**。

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

**不适用场景**：单进程内嵌工具（04 篇 `tools(...)` 更直接）；需要 YAML 配置面的运维模式（Spring AI MCP 更顺手）；订阅资源更新（`subscribeToResource` 已 @Deprecated，现代协议用 `subscribeToResources` 批量版——注意它是**阻塞**等确认的，且回调里不能再调它，死锁）。另：进程内静态工具不值得付 MCP 的跨进程开销；高频低延迟的热点工具本地化更好。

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
| `McpClient`（接口，extends AutoCloseable） | `listTools()` / `listTools(InvocationContext)` / `executeTool(request[, InvocationContext])` / `executeToolAsync(...)` / `listResources` / `listResourceTemplates` / `readResource` / `listPrompts` / `getPrompt` / `checkHealth()` / `subscribeToResources(List)` 返回 `long` / `unsubscribeFromResources(long)` / `setRoots(List)` |
| `DefaultMcpClient.builder()` | 约 30 方法；关键默认：key=UUID / clientName=`langchain4j` / clientVersion=`1.0` / init 30s / protocolDetection=init / toolExec 60s / resources 60s / prompts 60s / ping 10s / reconnect 5s / healthCheck true+30s / 三张清单缓存 true / metaRetries 3 / 三张清单变更订阅 true |
| `StreamableHttpMcpTransport.Builder` | `url / customHeaders(Map\|Supplier\|McpHeadersSupplier) / timeout / sslContext / setHttpVersion1_1() / followRedirects / subsidiaryChannel / executor / logger / logRequests / logResponses` |
| `StdioMcpTransport.Builder` | `command(List) / environment / workingDirectory / logEvents / executorService / logger` |
| `McpToolProvider.builder()` | `mcpClients / filter(叠加 AND，原始名) / filterToolNames / failIfOneServerFails(默认 false) / toolNameMapper（与 specMapper 互斥）/ toolWrapper / resourcesAsToolsPresenter / alwaysVisibleToolNames(映射后名) / returnToolResultAttributes(默认 false)` |
| `McpToolProvider` 实例方法 | `addMcpClient / removeMcpClient / addFilter / setFilter / resetFilters / setToolNameMapper / setToolSpecificationMapper`（运行时热插拔） |
| `ToolProviderResult.Builder` | 重名工具在 `build()` 抛 `IllegalConfigurationException`（`putIfAbsent` 实证） |
| `McpApplicationErrorException` | extends `LlmVisibleToolExecutionException`（→`ToolExecutionException`，实现 `ToolErrorVisibleToLlm`） |
| `McpException` | extends `LangChain4jException`；`errorCode()` / `errorMessage()` / `errorDataAsMap()` |
| `IllegalResponseException` / `DefaultMcpClient$McpOperationTimeoutException` | 协议响应非法 / 单次操作超时（后者包私有内嵌类，extends `TimeoutException`） |
| `McpClientListener` | 51 个 default 回调（before/after/onError × 协议动作 + 服务器通知） |

## 10. 量化账：连接、清单与重试预算

MCP 的成本不在"调一次工具"这一下，而在三笔常被忽略的固定开销上。把它们算清楚，选型与参数就有据可依：

**第一笔：健康检查的固定心跳。** 默认 `autoHealthCheckInterval=30s`，每 client 每天 ping 数为 `86400 ÷ 30 = 2,880` 次。10 个 server = 28,800 次/天。每次 ping 是一个完整 JSON-RPC 往返——单看很小，但它乘以 client 数、乘以所有副本后，会变成 server 侧稳定的 QPS 底噪。server 侧容量评审要把这笔算进基线；对不常变的 server，把间隔调到 60~120s 通常足够。

**第二笔：工具清单的 token 税。** 工具表缓存省的是"重复 listTools 的网络往返"，**省不了随请求发送的工具 schema token**——缓存的清单每轮仍要进模型上下文。估算式：

```text
每请求工具 token ≈ Σ(每个工具名 + 描述 + 参数 schema 的 token)
```

举例（数字为估算口径，按你的 schema 实测校准）：3 个 server × 各 20 个工具 × 平均 120 token ≈ **7,200 token/请求**。按 10 万请求/天、输入单价 $0.15/百万 token 计，仅工具清单就是 `720M × 0.15 / 1M ≈ $108/天`。这不是 MCP 的错，是"工具太多"的错——04 篇的工具搜索/过滤、本篇的 `filter` 与 `alwaysVisibleToolNames`，本质都是在给这笔税打折。

**第三笔：超时与重试的放大。** MCP 客户端对普通 `tools/call` 不做重试（`multiRoundTripMaxRetries` 只属于 `input_required` 多轮往返，字节码实证）。如果上层 Agent 或门面层再包一层重试 R 次，最坏耗时 ≈ `(R+1) × toolExecutionTimeout + 退避`。设 toolExec=60s、R=2，一次故障工具能占住调用线程 **180s+**——这已经超过多数 HTTP 请求的超时预算。正确拆法：**把慢工具的超时按 p99×3 收窄（如 10s），把"要不要重试"交给上层，并让上层总预算小于网关超时**。

一张快速校准表（起点值，按业务改）：

| 场景 | init | 工具超时 | ping 间隔 | 工具清单策略 |
|---|---|---|---|---|
| 本地 stdio 子进程 | 10s | 30s | 60s | 缓存开、变更订阅可关 |
| 同机房 HTTP 网关 | 10s | 15s | 30s | 缓存开、`filter` 收窄 |
| 跨区/第三方 server | 30s | 60s | 60~120s | 缓存开、前缀化、`failIfOneServerFails=false` + 告警 |

## 11. 小结

金句收束：**协议自研，挂点唯一，治理自选——MCP 服务器再多，到智能体手里都是一份带过滤器的工具清单；连接、清单、重试三笔账算清，网关才扛得住规模。**

合上书自测：

1. LangChain4j 的 MCP 客户端与 Spring AI 的根本差异是什么（协议栈层面）？
2. `key` 的默认值是什么问题？`cacheToolList` 的运维盲区怎么发生？
3. 协议自动探测多花什么代价？"老服务器断连"怎么解？
4. `failIfOneServerFails` 默认值与它的风险是什么？
5. 应用级错误与协议级错误的语义分野在哪？`ToolErrorVisibleToLlm` 起什么作用？
6. 多 server 工具重名时框架的行为是什么？前缀化为什么要放在 `toolNameMapper`？
7. 健康检查、工具 schema、重试放大这三笔账怎么估算？哪一笔最容易被漏掉？

下一钩子：单智能体的能力都齐了，怎么让多个智能体分工协作——下一篇进入 beta 线的 `langchain4j-agentic`：`@Agent` 声明、AgenticScope 共享状态、顺序/并行/循环/条件四种工作流与监督者模式。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-mcp 1.22.0-beta32 jar javap + 139 个源码文件全览 + pom 依赖实证"无官方 SDK"；`delegateToSingleServer` 已删除为全源码 grep 结论）；2026-10-24 深化（`DefaultMcpClient` 全量默认值经 javap -c 构造器逐项实证；工具重名 `IllegalConfigurationException` 为 `ToolProviderResult.Builder.buildFinalToolList` 字节码实证；异常层次修正为 `McpApplicationErrorException extends LlmVisibleToolExecutionException`；新增传输预算、失败语义矩阵与三笔成本账）。
