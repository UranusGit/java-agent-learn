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

## 8. 企业级应用场景

前七节讲的是机制；这一节把机制接到六个行业现场——每个场景先用四句话讲清业务，再配一个**自包含 demo**（纯 Java 小工程 + 一个本地 stdio MCP 服务器，照抄即可跑）。六个场景共用一个工程 `test94`（§8.2 一次给全），全部锚定本篇已讲过的机制、零本篇新 API。

> **验证口径（为什么六个场景都敢给逐字原文）**：六个场景全部走**确定性·实跑**档——工具源是本地 stdio 子进程（管道通信，**零网络**，连 localhost 都不用），模型侧要么根本不参与（一/二/三/五/六直接在 `McpClient`/`McpToolProvider` 层验证），要么用桩模型（场景四：实现 `ChatModel` 接口只覆写 `doChat`，05 篇"唯一必改点"口径）。**零 API Key、零模型费用、零对外网络**，预期输出全部由 /tmp 实跑 stdout 原文逐字收录（三轮复跑逐字节 diff 一致）。控制台真实运行还会看到 stderr 噪音：三行 `SLF4J(W)` 无绑定提示 + 三行 JDK final-field 反射告警（Jackson 反序列化 JSON-RPC 协议消息所触发，**其中模块哈希 `@xxxx` 每次运行都不同**，故无法逐字收录）——stderr 与 stdout 分流、与 MCP 机制无关，不进下文逐字块。

### 8.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 金融与保险 | 客服助手要同时查工单、查客户——订单域与客户域各有 MCP server | 两域都有 `search`，聚合直接装配失败，"谁覆盖谁"根本不存在 | §4.1 重名硬失败 + key 前缀映射（场景一实跑） |
| 金融与保险 | 工单查询工具"办砸了"（工单号不存在）要模型自己换参重试 | 应用错误与协议错误混为一谈，模型拿到的是异常堆栈不是话术 | §6.1 失败语义矩阵第一行（场景五实跑） |
| 金融与保险 | 监管要求单笔外部工具调用有明确预算与兜底话术 | 默认 60s 太宽，上层重试一放大就是三倍超时 | §2 超时是一组 + §11 第三笔账（场景六实跑） |
| 电商与零售 | 订单域 + 客户域两个工具服务器聚给同一批客服智能体 | 工具名空间没规划，上线即撞重名 | 场景一同型 + §4.1 三条命名纪律 |
| 电商与零售 | 自研订单工具以本地进程形态随应用部署 | 进程间协议自造轮子：分帧/握手/超时全要自己管 | §3 Stdio 传输 + §2 生命周期（demo 工具源） |
| 电商与零售 | 大促扩容换工具服务器实例 | client 按请求 new，每次付冷启动 + 协议探测一跳 | §3.1 client 长生命周期纪律 |
| SaaS 与企业服务 | 发布单声明各 server 的工具清单，上线要核对 | 发布单与 server 实际漂移，LLM"永远叫不动"新工具 | §2 缓存盲区 + 对账门禁（场景二实跑） |
| SaaS 与企业服务 | 租户开通/注销要动态挂/摘专属工具服务器 | 以为改供给源要重建 Provider、重启 Agent | §6 addMcpClient/removeMcpClient（场景三实跑） |
| SaaS 与企业服务 | 多 server 日志监控要分清谁是谁 | key 默认随机 UUID，无法关联 | §2 表 key 行（场景一/三显式命名） |
| IT 运维 | 值班机器人接报表 server，深度报表一跑数秒 | 慢工具占住调用线程，故障被上层重试放大 | `toolExecutionTimeout` + §11 第三笔账（场景六实跑） |
| IT 运维 | 工具服务器发布后要启动期体检再放流量 | 装配期静默成功，第一个线上请求才发现 server 不在线 | §5 checkHealth 独立验证（场景二第一关） |
| IT 运维 | 全链路追踪要跨 MCP 进程透传 traceparent | `_meta` 默认不透传，MCP 段链路断 | §2 表 metaSupplier 行 + §6.1 末段 |
| 政务与公共服务 | 工具清单随政策版本增减，server 是不发通知的老实现 | 客户端缓存永不失效，模型永远看旧清单 | §2 缓存盲区 + `evictToolListCache`/对账 |
| 医疗与健康 | 内网合规要求工具执行不出网 | HTTP 传输要网络可达，安全评审过不了 | §3 Stdio 传输（本地子进程零网络） |

### 8.2 demo 工程：test94（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（本夹正文惯例形态，非 Boot）+ 一个本地 stdio MCP 服务器脚本，逐场景一个 main 类。全部 demo **自包含**：pom、Python 脚本、六个 main 都在本节给全，不引用读者仓库任何文件，照抄即可独立运行。

**为什么用 Python 写一个 MCP 服务器**：MCP 接入的"真"在于管道另一端**真的有一个 server 在说 JSON-RPC**——握手、探活、清单发现、工具执行、超时取消都是真的。用约 200 行 Python 实现客户端所需的最小协议面（initialize / ping / tools/list / tools/call），就换来这个"真"而不引入任何外部依赖：子进程经 stdin/stdout 管道通信，**零网络零端口**；`python3` 在 macOS/Linux 自带，前置条件只有 JDK 21 + Maven。demo 用到的 `AiServices` / `ChatModel` / `ToolProvider` 等 API 分别是 03/05/04 篇的主人（本夹前置阅读），MCP 面的 API 全部是本篇 §2-§6 已讲的——零本篇新 API。

```
test94/
├── mcp_server.py                             # 本地 stdio MCP 服务器：全部场景共用的工具源（下方全文）
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test94/
    ├── Scene01AggregationAndNameClash.java   # 场景一：两域聚合与重名消解（确定性·实跑）
    ├── Scene02StartupHealthGate.java         # 场景二：启动期体检门禁（确定性·实跑）
    ├── Scene03TenantHotSwap.java             # 场景三：租户工具源热插拔（确定性·实跑）
    ├── Scene04StubModelToolLoop.java         # 场景四：桩模型跑通工具循环全链路（确定性·实跑）
    ├── Scene05ApplicationErrorSemantics.java # 场景五：应用级错误语义（确定性·实跑）
    └── Scene06ToolTimeoutBudget.java         # 场景六：单工具超时预算（确定性·实跑）
```

pom.xml 全文（坐标与本夹 01 篇 §2 的 BOM 锁版口径逐字一致；`langchain4j-mcp` 是 beta 线，由 BOM 的 beta 属性锁到 1.22.0-beta32）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：坐标与版本与本夹 01 篇 §2 的 BOM 口径逐字一致 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test94</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test94.Scene01AggregationAndNameClash</exec.mainClass>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version> <!-- BOM 锁全家桶版本：langchain4j-mcp 是 beta 线，由 BOM 的 beta 属性锁到 1.22.0-beta32（01 篇 §2 口径） -->
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- 主模块：ToolProvider SPI 与 AiServices（场景四的挂载点，04 篇 SPI 的宿主） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
        <!-- MCP 模块：自研协议栈客户端（本篇主角），McpClient / StdioMcpTransport / McpToolProvider 全在这里 -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-mcp</artifactId> <!-- 版本由 BOM 管理（beta 线 1.22.0-beta32） -->
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test94.Scene02StartupHealthGate -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

mcp_server.py 全文（四个场景域各用一份独立子进程；`kind` 决定这个进程扮演哪个工具域）：

```python
#!/usr/bin/env python3
# 最小 MCP 服务器（学习态，stdio 传输）——demo 全部场景共用的本地工具源。
# 只实现 LangChain4j 客户端用到的协议方法：initialize / notifications/initialized（通知，不回包）
# / ping / tools/list / tools/call；未知方法回 -32601，让协议探测立即回落 legacy（不空等超时）。
# 铁律：stdout 只准出现 JSON-RPC 报文（一行一个、即写即刷）——任何诊断信息都走 stderr，
# 混进 stdout 一行就会污染 JSON-RPC 管道分帧（正文 §3 stdio 行）。
#
# 用法：python3 mcp_server.py <kind>
#   kind 决定这个进程扮演哪个工具域 server：
#   - orders  电商订单域（search + count_orders）——场景一/二/三/四的 A 侧
#   - crm     客户域（search + get_customer，与 orders 同名提供 search）——制造重名现场
#   - refund  退款工单域（search + refund_lookup，后者返回业务失败）——场景五的错误语义
#   - report  报表域（deep_report，工具体内 sleep 4 秒）——场景六的慢工具
import json
import sys
import time

# server 形态从命令行参数读：一份脚本跑出多个"域 server"，多 client 聚合的 demo 各连各的进程
KIND = sys.argv[1] if len(sys.argv) > 1 else "orders"
# 服务端锁 legacy 版本：客户端显式 .protocolVersion("2025-11-25") 时正好对上（不回 newer 版本，
# 免得触发客户端的版本再协商分支）——demo 里版本只有一个答案，确定性优先
PROTOCOL_VERSION = "2025-11-25"


def tools_for(kind):
    """各 server 形态的工具清单：name/description/inputSchema 三件套，与 MCP 规范同形。
    inputSchema 是标准 JSON Schema（type/properties/required）——客户端会把它转成
    ToolSpecification.parameters 发给模型，schema 写得好坏直接影响模型传参质量。
    四个 kind 各自独立成域：同一份脚本以不同参数启动四次，就是四个互不相干的工具源。"""
    if kind == "orders":
        # 订单域清单：两个工具一个必填参数一个全可选——required 的两种形态都齐
        return [
            {
                "name": "search",
                "description": "按关键词检索订单，返回订单号与状态",
                "inputSchema": {
                    "type": "object",
                    "properties": {"query": {"type": "string", "description": "订单号或商品关键词"}},
                    "required": ["query"],  # 必填字段：客户端校验与模型提示都靠它
                },
            },
            {
                "name": "count_orders",
                "description": "统计某状态的订单总数",
                "inputSchema": {
                    "type": "object",
                    "properties": {"status": {"type": "string", "description": "订单状态"}},
                    # 无 required：全部可选的统计工具，参数缺省也该能答
                },
            },
        ]
    if kind == "crm":
        return [
            {
                # 故意与 orders 域同名：场景一的重名硬失败与场景一的前缀消解都靠这个同名声
                "name": "search",
                "description": "按关键词检索客户档案",
                "inputSchema": {
                    "type": "object",
                    "properties": {"query": {"type": "string", "description": "客户名或关键词"}},
                    "required": ["query"],
                },
            },
            {
                # 域内第二工具：聚合场景里"同域清单一起搬家"的形态（前缀映射后 crm__get_customer）
                "name": "get_customer",
                "description": "按客户号取客户档案详情",
                "inputSchema": {
                    "type": "object",
                    "properties": {"customerId": {"type": "string", "description": "客户号"}},
                    "required": ["customerId"],
                },
            },
        ]
    if kind == "refund":
        # 退款域清单：search 是对照组的正常工具，refund_lookup 是错误语义的制造者
        return [
            {
                "name": "search",
                "description": "按工单号检索退款工单",
                "inputSchema": {
                    "type": "object",
                    "properties": {"query": {"type": "string", "description": "工单号或关键词"}},
                    "required": ["query"],
                },
            },
            {
                # 业务失败工具：调它必返回 isError:true——场景五的应用级错误由它制造
                "name": "refund_lookup",
                "description": "按工单号查退款办理进度",
                "inputSchema": {
                    "type": "object",
                    "properties": {"ticketId": {"type": "string", "description": "工单号"}},
                    "required": ["ticketId"],
                },
            },
        ]
    if kind == "report":
        # 单工具域：只挂一个慢工具——容量场景里"这一个工具独占预算"的形态最干净
        return [
            {
                # 慢工具：执行要 4 秒——场景六拿它撞 800ms 的客户端预算
                "name": "deep_report",
                "description": "生成深度报表（耗时数秒的真实慢工具）",
                "inputSchema": {
                    "type": "object",
                    "properties": {"range": {"type": "string", "description": "统计区间"}},
                },
            }
        ]
    return []  # 未知 kind：空清单（客户端会看到 0 工具，对账门禁会拦）


def call_tool(name, arguments):
    """工具执行体：固定数据 + 固定文案，保证 demo 预期输出可逐字复现。
    返回 (content 列表, isError)。isError=true 表示"工具办砸了"（应用级错误，正文 §6.1），
    客户端会把它翻译成 McpApplicationErrorException，文本原样进 messageForLlm()。"""
    if name == "search" and KIND == "orders":
        # 回显 query 再给固定结果：参数确实流到了 server 侧，又不引入随机性
        query = arguments.get("query", "")
        text = "检索「" + query + "」命中 2 条：SO-1001（已发货）、SO-1007（待支付）"
        return [{"type": "text", "text": text}], False
    if name == "count_orders":
        # 全可选参数的工具：arguments 可能是空对象——`or {}` 防 None 穿进来
        status = arguments.get("status", "")
        return [{"type": "text", "text": "状态「" + status + "」的订单共 37 单"}], False
    if name == "search" and KIND == "crm":
        # 与 orders 同名工具的执行体：同名 ≠ 同义——重名消解后由 key 前缀区分语义
        query = arguments.get("query", "")
        text = "客户档案检索「" + query + "」命中 2 条：C-8801（华东·金牌）、C-9042（华南·普通）"
        return [{"type": "text", "text": text}], False
    if name == "search" and KIND == "refund":
        # 退款域的正常工具：场景五拿它当对照组，先证明"正常路径结果直接可用"
        query = arguments.get("query", "")
        text = "工单检索「" + query + "」命中 2 条：WX-9024（办理中）、WX-9031（已到账）"
        return [{"type": "text", "text": text}], False
    if name == "get_customer":
        # 回显参数再给固定档案：参数确实流到了 server 侧，文案又不引入随机性
        cid = arguments.get("customerId", "")
        text = "客户 " + cid + "：华东区，金牌会员，近 30 天消费 12400 元"
        return [{"type": "text", "text": text}], False
    if name == "refund_lookup":
        # 业务失败现场：这句是"写给模型看的"——先说办砸了什么，再给下一步动作（核对工单号）。
        # isError=true 让客户端走异常通道而不是结果通道（场景五逐字取证）
        return [{"type": "text", "text": "工单 WX-9081 不存在或已归档，请核对工单号后再试"}], True
    if name == "deep_report":
        time.sleep(4)  # 慢工具：比客户端超时预算（800ms）慢整整一个量级，专供超时场景
        return [{"type": "text", "text": "深度报表生成完成"}], False
    # 未注册的工具：按应用级错误回，客户端同样抛 McpApplicationErrorException
    return [{"type": "text", "text": "工具 " + name + " 不存在"}], True


def send(message):
    """唯一 stdout 出口：一行 JSON + 立即 flush——管道另一端的 readLine 才能立刻收到。
    分帧格式 = 换行分隔（newline-delimited JSON），langchain4j 的 stdio 传输按行读。"""
    sys.stdout.write(json.dumps(message, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def reply(request_id, result):
    # 请求回包：id 原样带回——客户端靠 id 把响应与 pending 的请求配对。
    # jsonrpc 版本字段是协议帧的一部分，丢了客户端会当非法消息丢弃
    send({"jsonrpc": "2.0", "id": request_id, "result": result})


def reply_error(request_id, code, message):
    # 错误回包与成功回包同构：id 同样要原样带回——客户端靠 id 把错误配对到 pending 的请求；
    # code 用 JSON-RPC 规范保留值（-32601 = 方法不存在），客户端按码分支而非解析文案
    send({"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}})


def main():
    """协议分发主循环：stdin 每行一条 JSON-RPC 报文，逐条处理、逐条回包。
    单线程顺序处理对学习态足够——客户端的 ping 与工具调用即便并发到达，
    也只是在这里排队串行执行，协议语义不受影响。"""
    # 诊断信息走 stderr：stderr 进程另一端有专门的处理器，不会混进协议管道
    print("mini-mcp-server 已启动，kind=" + KIND, file=sys.stderr)
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue  # 空行跳过：分帧只认非空行
        try:
            message = json.loads(line)
        except ValueError:
            # 坏行丢弃但不退出：一行解析失败不该弄死整个子进程（客户端还要继续用）
            print("无法解析的行已丢弃（不影响后续消息）", file=sys.stderr)
            continue
        method = message.get("method", "")
        request_id = message.get("id")  # 通知（notification）没有 id，不回包
        # 分发不必刻意排序：单线程逐行处理天然串行；但 initialize 必须能应答——
        # 握手没完成前客户端不会发后续请求（LangChain4j 客户端在 build() 时就卡在握手）
        if method == "initialize":
            # 握手：回显协议版本 + 能力表 + server 身份。listChanged=false 是"老 server"形态——
            # 不发清单变更通知，客户端缓存永不失效（正文 §2 缓存盲区），靠对账监控兜底
            reply(request_id, {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "mini-" + KIND + "-server", "version": "1.0.0"},
            })
        elif method == "ping":
            # 探活：result 允许为空对象——checkHealth 只看这个回包在 pingTimeout 内到达
            reply(request_id, {})
        elif method == "tools/list":
            # 清单：客户端首次拉取后进缓存（cacheToolList 默认 true），后续不再来问
            reply(request_id, {"tools": tools_for(KIND)})
        elif method == "tools/call":
            # 工具执行：params.name + params.arguments（对象，不是字符串）——
            # 客户端已把模型产出的 arguments JSON 串解析成对象再发过来
            params = message.get("params", {})
            content, is_error = call_tool(params.get("name", ""), params.get("arguments", {}) or {})
            reply(request_id, {"content": content, "isError": is_error})
        elif method.startswith("notifications/"):
            # notifications/initialized（握手收尾）、notifications/cancelled（超时取消）等：
            # 通知没有 id、不回包，安静吞掉即可
            pass
        else:
            # 未知方法回 -32601：协议探测（server/discover）会立即回落 legacy initialize，
            # 而不是把探测往返拖到 protocolDetectionTimeout（正文 §2 协议探测行）
            reply_error(request_id, -32601, "Method not found: " + method)


if __name__ == "__main__":
    # 脚本直跑入口：Java 侧 StdioMcpTransport.command 拉起的就是"python3 mcp_server.py <kind>"
    main()
```

统一跑法（在 `test94/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test94.Scene01AggregationAndNameClash
```

三句话说明：**必须在工程根目录跑**——`StdioMcpTransport.command` 里的 `mcp_server.py` 是相对路径，子进程按当前工作目录找脚本；**环境变量不用设**——六场景全部零 API Key（`MODEL_API_KEY` 不设也能跑），场景一/二/三/五/六根本不创建 `ChatModel`，场景四的模型是桩（实现 `ChatModel` 接口覆写 `doChat`，见场景四）；**预期输出逐字可抄**——工具文案全部是脚本里的固定字符串，模型侧零参与或桩参与，下文原文均为 /tmp 实跑取证。

### 8.3 重点场景

#### 场景一：电商多平台接入——订单域 + 客户域聚合与重名消解（确定性·实跑）

- **业务现场**：电商集团的客服助手要同时会查订单、查客户——订单域与客户域各有一条产品线的 MCP server，平台要把两份清单聚合给同一个智能体。
- **痛点**：两域各有一个 `search`（订单搜索 / 客户搜索），名字撞车。直觉是"后挂的赢"，真实行为是**构建期直接炸**——把它理解成覆盖更危险：上线后另一半业务静默失灵。
- **落点**：§4.1 重名是硬失败；`toolNameMapper` 用 `client.key()` 做前缀，重名从"装配失败"变成"天然共存"。
- **设计要点**：三步递进——先看两域各自治清单，再故意走一遍无映射聚合看真实拦截，最后前缀映射让重名共存；key 在 build() 时显式命名，前缀就是命名空间。验证全程零模型：手动调 `provideTools`（04 篇 SPI 的 `ToolProviderRequest` 两参公开构造），聚合行为与"谁调它"无关。

```java
// src/main/java/test/test94/Scene01AggregationAndNameClash.java
package test.test94;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;

import java.time.Duration;
import java.util.List;

/**
 * 场景一：电商多平台接入——订单域 + CRM 域两个 MCP server 聚合成一份工具清单。
 * 实证两件事：① 重名工具（两边都有 search）是"构建期硬失败"而不是后者覆盖（§4.1）；
 * ② toolNameMapper 用 client.key() 做前缀，重名从"装配失败"变成"天然共存"（§4）。
 * 工具源 = 本地 stdio 子进程（mcp_server.py），零网络零模型调用。
 */
public class Scene01AggregationAndNameClash {

    public static void main(String[] args) throws Exception {
        // 先建句柄再进 try：finally 里要 close 的对象必须在这个作用域可见——
        // 两个 client 各是一根子进程管道，异常路径也得关（close 同时销毁 python 子进程）
        // 两个 client 各自显式 key（§2 表：key 默认随机 UUID，多 client 必显式）
        McpClient orders = client("orders");
        McpClient crm = client("crm");
        try {
            System.out.println("== 第一步：两个 server 各自连上，各看各的清单 ==");
            // listTools() 返回的是各自 server 的原始清单——聚合前的"各域自治"形态
            System.out.println("[orders] " + names(orders.listTools()));
            System.out.println("[crm]    " + names(crm.listTools()));

            // 第二步：不带名字映射直接聚合——两个 server 都提供 search，重名即硬失败
            System.out.println("== 第二步：无映射聚合——重名工具是硬失败 ==");
            // 先故意走错误装配路线：多 server 接入的第一反应往往是"聚起来再说"，
            // 这里把那一步的真实下场固定成可打印的证据（catch 的就是 §4.1 说的那个异常类型）
            ToolProvider strictProvider = McpToolProvider.builder()
                    .mcpClients(orders, crm) // 两份清单聚到同一 Provider
                    .build();
            try {
                strictProvider.provideTools(request());
                System.out.println("未被拦截？检查框架版本！");
            } catch (IllegalConfigurationException e) {
                // §4.1：ToolProviderResult.Builder 收尾 putIfAbsent 查重，同名即抛——不是"后挂的赢"
                System.out.println("构建期拦截（先于任何模型调用）：" + e.getClass().getSimpleName());
                System.out.println("报错文案：" + e.getMessage());
            }

            // 第三步：toolNameMapper 用 client.key() 做前缀——crm__search / orders__search 天然共存
            // 为什么用 key() 而不是自造字符串：key 在 build() 时已显式定死，是 client 的稳定身份，
            // 日志、监控、工具命名空间三处共用同一套名字——一处命名处处一致
            System.out.println("== 第三步：key 前缀映射聚合——重名变共存 ==");
            ToolProvider prefixedProvider = McpToolProvider.builder()
                    .mcpClients(orders, crm)
                    .toolNameMapper((client, spec) -> client.key() + "__" + spec.name()) // key 即命名空间
                    .build();
            ToolProviderResult result = prefixedProvider.provideTools(request());
            System.out.println("聚合后工具数 = " + result.tools().size());
            System.out.println("聚合后清单 = " + names(result.tools().keySet()));
        } finally {
            orders.close(); // client 是长生命周期对象（§3.1）：demo 用完即关，健康检查线程才不会拖住 JVM
            crm.close();
        }
    }

    // 一个 stdio 客户端的完整装配：命令行子进程 + 显式协议版本（跳过探测往返，§2 表）
    private static McpClient client(String kind) {
        McpTransport transport = StdioMcpTransport.builder()
                .command(List.of("python3", "mcp_server.py", kind)) // 子进程命令：脚本 + server 形态参数
                .logEvents(false)                                   // 排查期才开 true：能看到 JSON-RPC 全过程
                .build();
        return DefaultMcpClient.builder()
                .key(kind)                       // 显式命名：前缀映射与日志关联都靠它
                .transport(transport)
                .protocolVersion("2025-11-25")   // 已知 server 版本显式设置，省一次探测往返
                // 本地子进程握手毫秒级完成，10s 远宽于所需——30s 默认是给跨区远程 server 设计的
                .initializationTimeout(Duration.ofSeconds(10))
                .build();                        // 构造即握手 + 拉工具表缓存（§3.1 长生命周期对象）
    }

    // 不起模型直接构造 Provider 请求（04 篇 SPI 的两参公开构造），零 LLM 验证聚合
    // UserMessage 内容随便给：Provider 供给什么工具只跟"接了哪些 server"有关，不读消息内容
    private static ToolProviderRequest request() {
        return new ToolProviderRequest("demo", new UserMessage("聚合清单检视"));
    }

    private static List<String> names(Iterable<ToolSpecification> specs) {
        // 排序后输出：聚合顺序不进预期输出，画面只保留"有哪些名字"这个事实
        return java.util.stream.StreamSupport.stream(specs.spliterator(), false)
                .map(ToolSpecification::name)
                .sorted()
                .toList();
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 第一步：两个 server 各自连上，各看各的清单 ==
[orders] [count_orders, search]
[crm]    [get_customer, search]
== 第二步：无映射聚合——重名工具是硬失败 ==
构建期拦截（先于任何模型调用）：IllegalConfigurationException
报错文案：Duplicated definition for tool: search
== 第三步：key 前缀映射聚合——重名变共存 ==
聚合后工具数 = 4
聚合后清单 = [crm__get_customer, crm__search, orders__count_orders, orders__search]
```

三个读点：拦截文案 `Duplicated definition for tool: search` **不点名来自哪个 server**——聚合后语义上就是"一份清单里有两个 search"，所以命名空间规划要在接入期做（key 显式命名），不能等报错再补；前缀映射后 4 个工具、2 个域互不干扰，`crm__search` 与 `orders__search` 谁也不挤掉谁；两步清单都按名排序输出——"清单里有谁"与"聚合顺序"两件事被刻意分开。

#### 场景二：SaaS 平台工程——工具网关的启动期体检门禁（确定性·实跑）

- **业务现场**：工具网关统一接各业务线的 MCP server，发布流程要求"启动期体检两关——探活、清单对账，过闸才放流量"。
- **痛点**：两类故障都发生在"没人看的地方"：server 进程起不来或不回话（装配可能照样成功）；发布单声明与 server 实际清单漂移——工具表有缓存且老 server 不发 list-changed 通知（§2 盲区），漂移后不报错，只是 LLM"永远叫不动"新工具。
- **落点**：`checkHealth()` 真实 ping 往返 + `listTools()` 与发布单对账，差集**双向**算。
- **设计要点**：先探活再拉清单——连不通时清单调用只会白等超时，失败原因还更模糊；"缺了"指向 server 退化、"多了"指向发布单过期，两种病因处置动作不同，差集方向就是工单路由；门禁类的 client 都是短命检视对象，用完即关。

```java
// src/main/java/test/test94/Scene02StartupHealthGate.java
package test.test94;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 场景二：SaaS 平台工程——工具网关的启动期体检门禁。
 * 平台在启动期要拦两类故障：① server 进程起不来/不回话（checkHealth 真实 ping 往返）；
 * ② 清单漂移——server 侧加减了工具而客户端清单没跟上（§2 工具表缓存盲区的对账监控）。
 * 门禁两关都过才放行流量；预期不符时打印"缺失/多出"的差集，运维照单修 server。
 */
public class Scene02StartupHealthGate {

    public static void main(String[] args) throws Exception {
        // 两道门禁连着跑：第一道是发布单正确的 happy path（应放行），
        // 第二道是发布单过期现场（应拦截）——门禁的"放行"与"拦截"两条路径都要实测过才算体检台
        // 门禁一：预期与 server 实际清单一致——放行（正常发布的 happy path）
        gate("orders", Set.of("search", "count_orders"));
        // 门禁二：预期里多写了一个 server 没有的工具——发布单与 server 实际状态脱节的典型形态，
        // 不对账就会变成"LLM 永远叫不动 deploy_now"的静默故障（§2 缓存盲区的线上形态）
        gate("orders", Set.of("search", "count_orders", "deploy_now"));
    }

    // 体检门禁：ping 探活 → 清单拉取 → 与预期清单对账，任何一关不过就拒绝放行
    private static void gate(String kind, Set<String> expected) throws Exception {
        System.out.println("== 门禁：" + kind + "（预期 " + expected.size() + " 个工具）==");
        McpClient client = client(kind);
        try {
            // 第一关：探活——先探活再拉清单：连不通时清单调用只会白等超时，失败原因还更模糊
            client.checkHealth();
            System.out.println("  探活：ping 往返成功");
            // 第二关：清单对账——server 不发 list-changed 通知时（capabilities.listChanged=false），
            // 客户端缓存永不失效，对账是发现"server 侧加减了工具"的唯一手段（§2 盲区）
            // TreeSet 收集：输出按名排序——对账画面稳定，两次发布的清单才可直接比对
            Set<String> actual = client.listTools().stream()
                    .map(ToolSpecification::name)
                    .collect(Collectors.toCollection(TreeSet::new));
            System.out.println("  实际清单：" + actual);
            // 双向差集：只查"缺了"会漏掉"多了"——多余工具悄悄进模型上下文，token 税变大（§11 第二笔）
            // 为什么双向都要算：missing 指向"server 退化了"，unexpected 指向"发布单过期了"——
            // 两种病因的处置动作不同（修 server vs 修发布单），差集方向就是工单路由
            Set<String> missing = new TreeSet<>(expected);
            missing.removeAll(actual);   // 预期有、server 没有 → server 侧缺工具
            Set<String> unexpected = new TreeSet<>(actual);
            unexpected.removeAll(expected); // server 有、预期没有 → 清单漂移/发布单过期
            if (missing.isEmpty() && unexpected.isEmpty()) {
                System.out.println("  对账：一致——门禁放行");
            } else {
                System.out.println("  对账：不一致——门禁拦截，拒绝接入该 server");
                // 差集逐项打印：运维照单修 server 或修发布单，不用进代码翻
                if (!missing.isEmpty()) {
                    System.out.println("    预期有但 server 没有：" + missing);
                }
                if (!unexpected.isEmpty()) {
                    System.out.println("    server 有但预期没有：" + unexpected);
                }
            }
        } finally {
            client.close(); // 健康检查线程随 close 一起关——短生命周期检视也守长生命周期对象的纪律
        }
    }

    // 装配与场景一同款：门禁类的 client 都是短命检视对象，用完即关
    private static McpClient client(String kind) {
        McpTransport transport = StdioMcpTransport.builder()
                .command(List.of("python3", "mcp_server.py", kind))
                .logEvents(false)
                .build();
        return DefaultMcpClient.builder()
                .key(kind)
                .transport(transport)
                .protocolVersion("2025-11-25") // 显式版本：门禁要的是快，不为探测多付一跳
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 门禁：orders（预期 2 个工具）==
  探活：ping 往返成功
  实际清单：[count_orders, search]
  对账：一致——门禁放行
== 门禁：orders（预期 3 个工具）==
  探活：ping 往返成功
  实际清单：[count_orders, search]
  对账：不一致——门禁拦截，拒绝接入该 server
    预期有但 server 没有：[deploy_now]
```

两个读点：第一道放行、第二道拦截，缺的正是发布单里多写的 `deploy_now`——若没有这道门禁，这个工具会以"模型从不调用"的形态在网关上安静躺到下一次盘点；`ping 往返成功` 是 `checkHealth()` 的真实结果（demo 二把 `checkHealth` 写进 §5 的"独立于模型验证"：连接问题在这里暴露，而不是第一个线上请求）。

#### 场景三：SaaS 多租户——工具源运行时热插拔（确定性·实跑）

- **业务现场**：多租户平台按租户挂专属工具源：租户开通挂上来、注销摘下去，不能动其它租户，也不能重启智能体。
- **痛点**："改供给源要重建 Provider"是常见误解——重建意味着全部租户的装配重来一遍，热插拔的本意就是避免这一步。
- **落点**：§6 `addMcpClient` / `removeMcpClient` 实例方法（`CopyOnWriteArrayList` 支撑），Provider 实例全程同一只。
- **设计要点**：名字映射从第一天配好——租户 B 挂上来才发现两域同名就晚了，无映射聚合会在热挂后的第一次取清单时撞 §4.1 的重名硬失败；三次快照复用同一个 Provider 与同一个 request，证明清单变化只来自供给源增删；摘掉 ≠ 杀进程——`removeMcpClient` 只把 client 移出聚合清单，`close()` 归租户注销流程管（供给与生命周期两笔账分开算）。

```java
// src/main/java/test/test94/Scene03TenantHotSwap.java
package test.test94;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 场景三：SaaS 多租户——运行时热插拔按租户挂/摘 MCP server（§6 热插拔）。
 * McpToolProvider 实例是可变的：addMcpClient / removeMcpClient 都是实例方法，
 * 租户开通/注销时动态改"供给源"，Provider 不用重建、Agent 不用重启。
 * 三个时间点的清单快照：只挂 A → 挂上 B（并集）→ 摘掉 A（只剩 B）。
 */
public class Scene03TenantHotSwap {

    public static void main(String[] args) throws Exception {
        // 租户 A（orders 工具源）先开通，租户 B（crm 工具源）随后热插拔进来。
        // 每个 client 是一根子进程管道：租户隔离在"进程级工具源"这一层，互不共享
        McpClient tenantA = client("orders");
        McpClient tenantB = client("crm");
        try {
            McpToolProvider provider = McpToolProvider.builder()
                    .mcpClients(tenantA) // 开局只挂租户 A 的 server
                    // 名字映射从第一天就要配好：租户 B 挂上来后两域工具可能同名，
                    // 无映射聚合会在热挂后的第一次取清单时撞 §4.1 的重名硬失败
                    .toolNameMapper((c, spec) -> c.key() + "__" + spec.name())
                    .build();
            ToolProviderRequest request = new ToolProviderRequest("demo", new UserMessage("租户清单检视"));

            System.out.println("== T0：只挂租户 A ==");
            snapshot(provider, request);

            System.out.println("== T1：addMcpClient——租户 B 开通，工具源热挂上来 ==");
            provider.addMcpClient(tenantB); // CopyOnWriteArrayList 支撑：运行期直接加，不用重建 Provider
            snapshot(provider, request);

            System.out.println("== T2：removeMcpClient——租户 A 注销，工具源热摘下来 ==");
            // 摘掉 ≠ 杀进程：removeMcpClient 只把 client 移出聚合清单；client.close() 由
            // 租户注销流程自己负责（本 demo 在 finally 里关）——供给与生命周期两笔账分开算
            provider.removeMcpClient(tenantA);
            snapshot(provider, request);

            // 红线提醒（§6）：热插拔改的是"供给源"——下一轮 Agent 调用拿新清单；
            // 已进过对话历史的工具规格不会被撤回（04 篇 isDynamic 工具只增不减）。
            // 这条红线的运维含义：摘工具源前先确认没有进行中的对话引用它的工具，
            // 否则模型还按旧清单发起调用、执行器已经不在——表现为零星失败而非报错
            System.out.println("== 说明：供给源已变，已进对话历史的工具规格不回撤（04 篇红线）==");
        } finally {
            tenantA.close();
            tenantB.close();
        }
    }

    // 同一个 request 反复喂同一个 Provider——三次快照全部零模型调用、零重建
    // 复用同一个 request 是刻意的：证明清单变化完全来自 Provider 侧的供给源增删，
    // 与请求内容无关——热插拔是 Provider 的实例行为，不是每次调用重新装配
    private static void snapshot(ToolProvider provider, ToolProviderRequest request) {
        // 每次快照只做一次聚合：client.listTools() 有缓存（cacheToolList 默认 true），
        // 三次快照不会各发一轮 tools/list——开销集中在第一次，之后直达缓存（§2 缓存行）
        ToolProviderResult result = provider.provideTools(request);
        Set<String> names = result.tools().keySet().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toCollection(TreeSet::new));
        System.out.println("  可见工具 " + names.size() + " 个：" + names);
    }

    // 装配与场景一同款；租户级 client 常驻的话，生命周期应跟随租户开通/注销（§3.1）
    private static McpClient client(String kind) {
        McpTransport transport = StdioMcpTransport.builder()
                .command(List.of("python3", "mcp_server.py", kind))
                .logEvents(false)
                .build();
        return DefaultMcpClient.builder()
                .key(kind)
                .transport(transport)
                .protocolVersion("2025-11-25")
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== T0：只挂租户 A ==
  可见工具 2 个：[orders__count_orders, orders__search]
== T1：addMcpClient——租户 B 开通，工具源热挂上来 ==
  可见工具 4 个：[crm__get_customer, crm__search, orders__count_orders, orders__search]
== T2：removeMcpClient——租户 A 注销，工具源热摘下来 ==
  可见工具 2 个：[crm__get_customer, crm__search]
== 说明：供给源已变，已进对话历史的工具规格不回撤（04 篇红线）==
```

两个读点：`2 → 4 → 2` 三个快照全部来自同一只 Provider 实例——热插拔是实例行为，重建和重启都不存在；三次快照只付了一次 `tools/list` 往返（工具表缓存，§2）——热插拔的代价在聚合层，不在协议层。

#### 场景四：金融工单客服——桩模型跑通 MCP 工具循环全链路（确定性·实跑）

- **业务现场**：客服智能体通过 MCP 接订单工具服务器；联调期要验证"契约调用 → 工具选择 → MCP 执行 → 结果回填 → 收口"整条链路，但不烧模型费用、不让输出漂。
- **痛点**：真实模型输出不可复现、有费用；纯 mock 又验证不了框架行为——中间道路是**桩模型**：只替掉"模型决策"这一段，其余全走真机制。
- **落点**：§5 三步挂载（`.toolProvider(...)` 把 MCP 清单挂进 AiService 工具循环）+ 桩模型（实现 `ChatModel` 只覆写 `doChat`，05 篇"唯一必改点"口径）。
- **设计要点**：桩的回合判据读**消息类型**（`TOOL_EXECUTION_RESULT` 到没到）而不是自己计数——消息拼装错了桩自己也会答错，桩因此也是链路的一块检测板；`ToolExecutionRequest` 的 id/name/arguments 三件套与真实模型产出同形，id 是框架关联回结果的钥匙。

```java
// src/main/java/test/test94/Scene04StubModelToolLoop.java
package test.test94;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;

import java.time.Duration;
import java.util.List;

/**
 * 场景四：金融工单客服——AiServices 挂 McpToolProvider 的全链路往返（§5 三步挂载）。
 * 模型用桩（stub ChatModel：实现 doChat 返回固定回复，05 篇"唯一必改点"口径）代替真实 LLM：
 * 第一回合返回工具调用请求，第二回合汇总工具结果给最终答案——工具循环真实跑通，
 * 工具执行走的是真 MCP 子进程，但整条链路零模型 HTTP、零费用、输出可逐字复现。
 */
public class Scene04StubModelToolLoop {

    // AiService 契约：业务层只见方法签名；工具清单由 Provider 在循环里自动供给。
    // 单参数 String 方法无需表态注解（03 篇硬规则只约束多参方法）——契约保持最小形态
    interface OrderAssistant {
        String chat(String question);
    }

    public static void main(String[] args) throws Exception {
        // client 在 try 外建好：握手与工具表缓存在 build() 即完成——
        // 进 try 后 Provider 挂载只是"引用这个已就绪的 client"，装配本身零协议往返
        McpClient client = client("orders");
        try {
            // 桩模型实现 ChatModel 接口：只覆写 doChat（05 篇"唯一必改点"）——
            // 框架的工具循环、消息拼装、结果回填全是真机制，桩只替掉"模型决策"这一段
            ChatModel stub = new StubModel();
            OrderAssistant assistant = AiServices.builder(OrderAssistant.class)
                    .chatModel(stub)                  // 桩模型：撑起工具循环的"决策"两回合
                    .toolProvider(McpToolProvider.builder()
                            .mcpClients(client)       // §5 挂载点：MCP 清单进 AiService 工具循环
                            .build())
                    .build();

            System.out.println("== 发起契约调用（桩模型两回合 × MCP 真实工具执行）==");
            // 这一次调用的真实链路：契约代理 → 桩模型发起 search → MCP tools/call 走子进程管道
            // → 工具结果回填消息历史 → 桩模型收口——零模型 HTTP，每一段都是框架真实行为
            // 业务层只见 assistant.chat(String)：工具循环对调用方完全不可见（03 篇声明式契约的复利）
            String answer = assistant.chat("我的中秋礼盒订单到哪一步了？");
            System.out.println("[最终答案] " + answer);
        } finally {
            client.close();
        }
    }

    // 装配与场景一同款——契约调用这条路用的客户端、传输、握手与检视场景完全相同，
    // 唯一区别是 Provider 被挂进 AiServices 的工具循环而不是手动 provideTools
    private static McpClient client(String kind) {
        McpTransport transport = StdioMcpTransport.builder()
                .command(List.of("python3", "mcp_server.py", kind))
                .logEvents(false)
                .build();
        return DefaultMcpClient.builder()
                .key(kind)
                .transport(transport)
                .protocolVersion("2025-11-25")
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }

    // 桩模型：按"消息里有没有工具结果"决定回合——有结果 → 汇总；没结果 → 发起工具调用
    // 状态判据用消息类型而不是自己的计数器：桩读的是框架真实拼装的请求消息，
    // 这正是"桩只替掉模型决策、其余全走真机制"的落点——消息拼装错了桩自己也会答错
    private static class StubModel implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            // 工具循环的"回合探测器"：框架把工具结果作为 TOOL_EXECUTION_RESULT 消息追加进历史，
            // 见到它就说明上一轮的工具调用已执行完——桩据此从"发起工具"切到"汇总收口"
            boolean toolResultArrived = request.messages().stream()
                    .anyMatch(m -> m.type() == ChatMessageType.TOOL_EXECUTION_RESULT);
            if (toolResultArrived) {
                // 第二回合：工具结果已进消息列表——给最终答案（桩模型不做真推理，回固定文案）
                System.out.println("[桩模型] 第 2 回合 → 读到工具结果，收口给最终答案");
                return ChatResponse.builder()
                        .aiMessage(AiMessage.builder()
                                .text("您的订单 SO-1001 已发货、SO-1007 待支付——中秋礼盒两单都在路上。")
                                .build())
                        .build();
            }
            // 第一回合：决定调用 search 工具——id/name/arguments 三件套与真实模型产出的形态一致；
            // id 是框架关联回结果的钥匙（结果消息会带着同一个 id 回来），随便起但要非空
            System.out.println("[桩模型] 第 1 回合 → 决定调用工具 search");
            return ChatResponse.builder()
                    .aiMessage(AiMessage.builder()
                            .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                                    .id("call-1")
                                    .name("search")
                                    .arguments("{\"query\":\"中秋礼盒\"}") // JSON 参数由框架转发给 MCP server
                                    .build()))
                            .build())
                    .build();
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 发起契约调用（桩模型两回合 × MCP 真实工具执行）==
[桩模型] 第 1 回合 → 决定调用工具 search
[桩模型] 第 2 回合 → 读到工具结果，收口给最终答案
[最终答案] 您的订单 SO-1001 已发货、SO-1007 待支付——中秋礼盒两单都在路上。
```

两个读点：链路里每一段都是真的——契约代理是真的、工具循环是真的、`tools/call` 走子进程管道是真的、固定文案来自 Python 脚本里的 `call_tool`，唯一"假"的是模型的决策本身；这就是 MCP 接入在**无 Key 环境**的标准联调形态——把桩换成真模型，其余一行不改。

#### 场景五：金融客服——应用级错误语义实况（确定性·实跑）

- **业务现场**：客服工具会"办砸"——工单号不存在或已归档。服务器知道失败原因，错误文本要原样递给模型，让它自己换参重试，而不是把异常堆栈甩给用户。
- **痛点**：把应用错误当协议错误处理，模型拿到的是堆栈；反过来把所有错误都吞掉，模型以为工具成功了——两类错误的分野（§6.1）是排障与容错的分水岭。
- **落点**：§6.1 失败语义矩阵第一行的实况——`isError: true` → 客户端抛 `McpApplicationErrorException`，三层继承（`ToolExecutionException` 家族 + `ToolErrorVisibleToLlm`）逐个 `instanceof` 验证。
- **设计要点**：对照组 + 实况组同屏：正常路径 `resultText` 直接可用；业务失败抛异常且 `messageForLlm()` 就是服务器写的那句话术。两类错误直接在 `McpClient` 层验证——不过 Provider、不过模型，错误语义在协议层就已经定型。

```java
// src/main/java/test/test94/Scene05ApplicationErrorSemantics.java
package test.test94;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolErrorVisibleToLlm;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpApplicationErrorException;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.ToolExecutionResult;

import java.time.Duration;
import java.util.List;

/**
 * 场景五：金融客服——应用级错误语义（§6.1 失败语义矩阵第一行的实况）。
 * 服务器工具"办砸了"（isError:true）时，客户端抛 McpApplicationErrorException：
 * 它经由 LlmVisibleToolExecutionException 继承并实现 ToolErrorVisibleToLlm——
 * 服务器写给模型看的错误文本会原样进入 messageForLlm()，配可见性处理器即可交给模型自纠；
 * 对照组：正常工具执行返回 ToolExecutionResult，resultText 直接可用。
 * 两类错误直接在 McpClient 层验证，不经模型、不经 AiService，零 LLM 调用。
 */
public class Scene05ApplicationErrorSemantics {

    public static void main(String[] args) throws Exception {
        McpClient client = client("refund");
        try {
            // 对照组：正常工具——isError=false，resultText 即服务器写回的文本
            System.out.println("== 对照：正常工具执行 ==");
            // 直接在 McpClient 层调 executeTool：不过 Provider、不过模型——
            // 这正是"连通性可以独立于模型验证"的落点（§5），错误语义在协议层就已经定型
            ToolExecutionResult ok = client.executeTool(ToolExecutionRequest.builder()
                    .id("call-ok")
                    .name("search")
                    .arguments("{\"query\":\"WX\"}")
                    .build());
            System.out.println("isError = " + ok.isError());
            System.out.println("resultText = " + ok.resultText());

            // 实况组：业务失败——服务器回 isError:true + 给模型看的文本 → 客户端抛应用级错误。
            // 与协议级错误（McpException，连接"说不通"）的分野：应用错误是工具"办砸了"（§6.1）
            System.out.println("== 实况：业务失败（isError:true）==");
            try {
                client.executeTool(ToolExecutionRequest.builder()
                        .id("call-err")
                        .name("refund_lookup")
                        .arguments("{\"ticketId\":\"WX-9081\"}")
                        .build());
                System.out.println("未抛异常？检查框架版本！");
            } catch (McpApplicationErrorException e) {
                // 异常类名 + 两个 instanceof 把 §6.1 矩阵第一行的三层继承事实落成可打印的证据：
                // ToolExecutionException 家族（能进工具错误处理）+ ToolErrorVisibleToLlm（能进模型）
                System.out.println("抛出：" + e.getClass().getName());
                System.out.println("是工具执行异常（ToolExecutionException 家族）：" + (e instanceof dev.langchain4j.exception.ToolExecutionException));
                System.out.println("模型可见通道（ToolErrorVisibleToLlm）：" + (e instanceof ToolErrorVisibleToLlm));
                // messageForLlm() 就是服务器写的那句业务话术——文本从 server 一路透传到这里，
                // 配 04 篇可见性处理器即可把它交给模型自行换参重试
                System.out.println("messageForLlm() = " + e.messageForLlm());
            }
        } finally {
            client.close();
        }
    }

    private static McpClient client(String kind) {
        // 五个场景共用同一套装配：连通性验证、错误语义、超时预算用的客户端、
        // 传输、握手参数与检视场景完全一致——差异只在工具域和预算值
        McpTransport transport = StdioMcpTransport.builder()
                .command(List.of("python3", "mcp_server.py", kind))
                .logEvents(false)
                .build();
        return DefaultMcpClient.builder()
                .key(kind)
                .transport(transport)
                .protocolVersion("2025-11-25")
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 对照：正常工具执行 ==
isError = false
resultText = 工单检索「WX」命中 2 条：WX-9024（办理中）、WX-9031（已到账）
== 实况：业务失败（isError:true）==
抛出：dev.langchain4j.mcp.client.McpApplicationErrorException
是工具执行异常（ToolExecutionException 家族）：true
模型可见通道（ToolErrorVisibleToLlm）：true
messageForLlm() = 工单 WX-9081 不存在或已归档，请核对工单号后再试
```

三个读点：两个 `true` 就是 §6.1 矩阵"继承关系 + 模型可见"两列的可打印证据——它既是工具执行异常（能进 04 篇的工具错误处理），又带模型可见通道（能进模型自纠）；`messageForLlm()` 的文本与 Python 脚本里 `refund_lookup` 写的那句话**逐字一致**——"服务器写给模型的文本原样透传"不是修辞，是从 server 到异常对象的真实链路；正常路径 `isError = false` 的对照组说明同一根管道、同一套执行入口，"办成"与"办砸"只是 `isError` 位的一格之差。

#### 场景六：IT 运维——单工具超时预算（确定性·实跑）

- **业务现场**：值班机器人接报表服务器，深度报表一跑就是 4 秒。运维要给单工具一个明确预算：超了立刻以"工具失败"的形态回话，不让调用线程挂着等。
- **痛点**：直觉是"超时会抛 `TimeoutException`，上层 catch 一下就行"——真实行为相反：`tools/call` 超时**不抛异常**，`executeTool` 正常返回 `isError=true` 的结果；而默认 60s 太宽，叠加 §11 第三笔账的重试放大，一次故障工具能占住线程三倍于预算的时间。
- **落点**：`toolExecutionTimeout` + `toolExecutionTimeoutErrorMessage`（§2 表两行）；预算值与 §11 第三笔账（重试放大）配套收口。
- **设计要点**：预算 800ms、工具要跑 4s——必超时的形态才干净；超时文案直接写成业务话术（"改用 count_orders 摘要口径"），这段文本会作为工具结果回给模型，是给模型的自愈出口；耗时打档位不打毫秒数（毫秒值每次运行都变，档位是确定性的）；close 销毁子进程，超时那笔调用不留僵尸 Python 进程。

```java
// src/main/java/test/test94/Scene06ToolTimeoutBudget.java
package test.test94;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.ToolExecutionResult;

import java.time.Duration;
import java.util.List;

/**
 * 场景六：IT 运维——单工具执行超时的预算实况（§2 超时是一组 + §11 第三笔账）。
 * 服务器工具 deep_report 要跑 4 秒（真实慢工具），客户端只给它 800ms 预算。
 * 实证一个反直觉行为：tools/call 超时不抛异常——executeTool 返回 isError=true 的
 * 错误结果（文本 = toolExecutionTimeoutErrorMessage，可改成业务话术），并给 server
 * 发取消通知；超时兜底在客户端层面完成，不依赖调用方 catch 超时异常。
 */
public class Scene06ToolTimeoutBudget {

    public static void main(String[] args) throws Exception {
        // 这一个场景直接在 main 里装配（不复用 client() 工厂）：预算值是本场景的主角，
        // 独立装配让"哪个 builder 方法改了预算"一眼可辨——800ms 只出现在这一处
        McpTransport transport = StdioMcpTransport.builder()
                .command(List.of("python3", "mcp_server.py", "report")) // 工具体内 sleep 4 秒的慢 server
                .logEvents(false)
                .build();
        McpClient client = DefaultMcpClient.builder()
                .key("report")
                .transport(transport)
                .protocolVersion("2025-11-25")
                .initializationTimeout(Duration.ofSeconds(10))
                .toolExecutionTimeout(Duration.ofMillis(800)) // 预算 800ms，工具要跑 4s——必超时
                // 超时文案直接改成业务话术：这段文本会作为工具结果回给模型（§2 表末行"可改超时文案"）
                .toolExecutionTimeoutErrorMessage("深度报表 800ms 预算已耗尽，请改用 count_orders 摘要口径")
                .build();
        try {
            System.out.println("== 慢工具 vs 800ms 预算 ==");
            long startedAt = System.currentTimeMillis();
            ToolExecutionResult result = client.executeTool(ToolExecutionRequest.builder()
                    .id("call-slow")
                    .name("deep_report")
                    .arguments("{\"range\":\"近7天\"}")
                    .build());
            long elapsedMillis = System.currentTimeMillis() - startedAt;
            // 关键观察：没有异常——executeTool 正常返回，超时被折进 isError=true 的结果里。
            // 这与"传输层断连才整批失败"不同：预算耗尽是"这一笔办不成"，仍以工具结果的形式回话
            System.out.println("executeTool 正常返回（未抛超时异常）");
            System.out.println("isError = " + result.isError());
            System.out.println("resultText = " + result.resultText());
            // 耗时只打档位不打毫秒数：毫秒值每次运行都不同，档位是确定性的（预算生效即 <2s 档）
            System.out.println("耗时档位 = " + (elapsedMillis < 2000 ? "约一个预算期（未等满 4s）" : "等到 4s 以上（预算未生效？）"));
        } finally {
            // close 会连同销毁子进程：超时那笔 deep_report 不会留下僵尸 python——
            // 取消通知发出后 server 侧的 sleep(4) 仍会自己跑完，但进程随管道关闭退出，无残留
            client.close();
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 慢工具 vs 800ms 预算 ==
executeTool 正常返回（未抛超时异常）
isError = true
resultText = 深度报表 800ms 预算已耗尽，请改用 count_orders 摘要口径
耗时档位 = 约一个预算期（未等满 4s）
```

三个读点：**没有异常**——超时兜底在客户端层面完成、以工具结果的形式回话，`resultText` 与 builder 里设置的话术逐字一致，模型（而非调用方代码）是这段文本的第一读者；`耗时档位` 打出"约一个预算期"——客户端没等满 4 秒，预算真生效了；超时后客户端还给 server 发了取消通知（脚本侧 `notifications/cancelled` 静默吞掉）——"预算耗尽"与"协议取消"两件事在同一个场景里各自就位。

❓ 一问自查：为什么这六个场景的预期输出都能逐字照抄，03 篇的后三个场景却只能给形态？（答案：六场景代码路径里**零模型 HTTP**——工具源是本地 stdio 子进程、固定文案，模型侧要么不参与、要么是桩；输出由代码与脚本决定，三轮复跑逐字节一致。MCP 的特殊之处在于"零费用"不等于"假执行"——工具执行、握手、探活、超时取消全部真实发生在 server 子进程里，桩只替掉模型决策这一段。）

## 9. 场景边界与架构师坑位

**适用场景**：企业工具网关（多 MCP server 聚合 + 过滤 + 逻辑名）；按租户动态挂载工具；MCP 调用链路追踪（metaSupplier + listener）；与 Quarkus MCP Server 的深度集成。

**不适用场景**：单进程内嵌工具（04 篇 `tools(...)` 更直接）；需要 YAML 配置面的运维模式（Spring AI MCP 更顺手）；订阅资源更新（`subscribeToResource` 已 @Deprecated，现代协议用 `subscribeToResources` 批量版——注意它是**阻塞**等确认的，且回调里不能再调它，死锁）。另：进程内静态工具不值得付 MCP 的跨进程开销；高频低延迟的热点工具本地化更好。

坑位清单：

1. **key 默认随机 UUID**：监控/日志关联失效——多 client 必显式；
2. **工具表缓存盲区**：老 server 不发 list-changed → LLM 看旧清单——对账监控；
3. **协议探测多一跳**：延迟敏感场景显式 `protocolVersion`；
4. **`failIfOneServerFails` 默认 false**：静默容错可能掩盖 server 挂掉——配健康检查与告警，别只靠默认；
5. **`_meta` 默认不透传**：需要追踪属性时显式开，评估记忆体积；
6. **WebSocket 传输非标准**：仅 Quarkus server 保证兼容。

## 10. 规格参考：本篇用到的全部 API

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

## 11. 量化账：连接、清单与重试预算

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

## 12. 小结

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

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-mcp 1.22.0-beta32 jar javap + 139 个源码文件全览 + pom 依赖实证"无官方 SDK"；`delegateToSingleServer` 已删除为全源码 grep 结论）；2026-10-24 深化（`DefaultMcpClient` 全量默认值经 javap -c 构造器逐项实证；工具重名 `IllegalConfigurationException` 为 `ToolProviderResult.Builder.buildFinalToolList` 字节码实证；异常层次修正为 `McpApplicationErrorException extends LlmVisibleToolExecutionException`；新增传输预算、失败语义矩阵与三笔成本账）；2026-11-14 企业级应用场景批次（新增 §8：速查表 14 行 6 组 + demo 工程 test94 + 六场景**全确定性·实跑**〔电商多域聚合重名消解/SaaS 启动期体检门禁/SaaS 租户热插拔/金融桩模型工具循环全链路/金融应用级错误语义/IT 运维单工具超时预算〕——工具源 = 本地 stdio 子进程 mcp_server.py（约 225 行 Python 全文入文，实现 initialize/ping/tools/list/tools/call + -32601 立即回落探测），零网络零 LLM 零 API Key，/tmp/test94 六 main 编译全过 + 三轮实跑 stdout 逐字节 diff 全 REPRODUCIBLE、原文逐字入文，注释密度 Java 25.3-28.1% / Python 26.2%；铁律 0 复核：`ToolProviderRequest(Object,UserMessage)` 两参构造 / `ToolProviderResult.tools()` / `ToolExecutionResult.isError()/resultText()` / `ToolErrorVisibleToLlm.messageForLlm()`〔core jar 实证接口〕/ `DefaultMcpClient$Builder` 五配置方法 / `McpToolProvider` 实例方法族全部 javap 实证，`McpApplicationErrorException` 经 `LlmVisibleToolExecutionException → ToolExecutionException` 继承链 instanceof 实跑双 true 取证，tools/call 超时不抛异常、折进 isError=true 结果并改话术实跑取证；顺移原 §8 场景边界/§9 规格参考/§10 量化账/§11 小结→§9/§10/§11/§12，篇内既有 § 引用全落 §1-§7 零受累，demo Java 注释两处 §10 引用随移改 §11，夹内与全库外部引用对本篇均篇级零 § 锚零受累；结构自检 0 发现、本节零新增 mermaid）。
