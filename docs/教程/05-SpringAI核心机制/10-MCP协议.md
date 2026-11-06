# MCP 协议
> **定位**：讲透 Model Context Protocol（MCP）——它是什么、为什么出现、架构如何设计、2025-06 规范的传输与会话授权更新（Streamable HTTP / Mcp-Session-Id / OAuth 2.1）、Spring AI 2.0 如何支持 MCP 客户端和服务端（真实坐标与真实类型）、MCP 与传统 Tool Calling 的本质区别、协议工程细节（含报文与握手的字段级规格、连接健康管理、企业级客户端对接的装配全景/生命周期/白名单/变更事件实证）与安全落地。读完这篇，你能用 MCP 协议构建标准化的工具生态。
>
> **读者画像**：已经掌握 Tool Calling，需要理解或构建跨平台工具协议的开发者。
>
> **前置阅读**：[03-工具调用](../00-Agent基础与核心/03-工具调用.md)。
>
> **API 真实性基准**：本文所有客户端/服务端代码与 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 对齐——MCP 客户端类型是 MCP SDK 的 `McpSyncClient`（包 `io.modelcontextprotocol.client`，MCP SDK 2.0，javap 实证；**不存在** `io.modelcontextprotocol.sdk.client` 这一层包），**不存在** `org.springframework.ai.mcp.McpClient` 这个类；`@Tool` 暴露为 MCP 工具**必须显式声明 `ToolCallbackProvider` Bean**，没有自动注册。


## 1. MCP 是什么

Model Context Protocol（MCP）是 Anthropic 于 2024 年 11 月开源的一项**标准化协议**，核心目标是解决一个日益严重的问题：每个 LLM 平台都有自己的工具接入方式，每个工具有自己的 API 格式，开发者被迫为不同平台写不同的适配代码。

一句话概括 MCP 的价值：**像 USB-C 统一了接口一样，MCP 统一了 LLM 与外部工具/数据源的连接方式**。

先看没有 MCP 的世界——每个 LLM 与每个工具之间都要单独适配：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    L1["LLM A（OpenAI）"] -->|"专有格式"| T1["工具 1"]
    L1 -->|"另一套专有格式"| T2["工具 2"]
    L2["LLM B（Anthropic）"] -->|"又一套格式"| T1
    L2 -->|"再一套"| T2
    L3["LLM C（DeepSeek）"] -->|"第四套格式"| T1
    L3 -->|"第五套"| T2
    style L1 fill:#ffcdd2
    style L2 fill:#ffcdd2
    style L3 fill:#ffcdd2
```

N 个 LLM × M 个工具 = **N×M 个适配器**——每接入一个新工具要改 N 处，每换一个 LLM 要改 M 处，组合爆炸。

再看有 MCP 的世界——协议层把 N×M 压成 N+M：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    LL1["LLM A"] --> MCP["MCP 协议<br/>（统一标准）"]
    LL2["LLM B"] --> MCP
    LL3["LLM C"] --> MCP
    MCP --> TT1["工具 1<br/>（MCP Server）"]
    MCP --> TT2["工具 2<br/>（MCP Server）"]
    MCP --> TT3["工具 3<br/>（MCP Server）"]
    style MCP fill:#c8e6c9
    style TT1 fill:#e8f5e9
    style TT2 fill:#e8f5e9
    style TT3 fill:#e8f5e9
```

每个 LLM 只实现一次 MCP Client、每个工具只实现一次 MCP Server——**N + M 个适配器**，新增任何一侧都不碰另一侧。这就是"AI 应用的 USB-C"这个比喻的数学含义。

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

三层各看一眼。Host 层——宿主应用，管"集成多少能力"：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    HOST["MCP Host<br/>例如：IDE、AI Agent 应用<br/>管理多个 MCP Client"]
```

Client 层——一条连接一个 Server：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    HOST2["MCP Host"] --> C1["MCP Client A<br/>连接文件系统 Server"]
    HOST2 --> C2["MCP Client B<br/>连接数据库 Server"]
    HOST2 --> C3["MCP Client C<br/>连接 GitHub Server"]
```

Server 层——能力怎么暴露：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    C1b["MCP Client A"] -->|"stdio / Streamable HTTP<br/>JSON-RPC 2.0"| S1["MCP Server: 文件系统<br/>暴露 read_file / write_file"]
    C2b["MCP Client B"] -->|"同协议"| S2["MCP Server: 数据库<br/>暴露 query / execute"]
    C3b["MCP Client C"] -->|"同协议"| S3["MCP Server: GitHub<br/>暴露 create_issue / merge_pr"]
```

三张图合看：一个 Client 只配一个 Server，多能力 = 多 Client 并存——Host 管"集成多少能力"、Client 管"连接"、Server 管"暴露"，各管一件事。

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

**③ 的展开：授权握手怎么走**（概念层，2025-06-18 规范 [Authorization](https://modelcontextprotocol.io/specification/2025-06-18/basic/authorization)）。客户端第一次连上受保护的 MCP Server 时，拿到的不是工具清单，而是一个 **401**——授权流程从这里开始，每一步都有 RFC 编号，架构评审与排障都绕不开：

```mermaid
sequenceDiagram
    participant C as MCP Client（你的 Agent）
    participant S as MCP Server（资源服务器）
    participant AS as 授权服务器（IdP）

    C->>S: ① POST /mcp（无凭证）
    S-->>C: ② 401 + WWW-Authenticate 头（指向元数据地址）
    C->>S: ③ 拉受保护资源元数据（RFC 9728：我是谁、我的授权服务器是谁）
    C->>AS: ④ 拉授权服务器元数据（RFC 8414：支持哪些端点与流）
    C->>AS: ⑤ 客户端注册（RFC 7591 动态注册，或预置 clientId）
    C->>AS: ⑥ 授权流换 token（浏览器场景=授权码+PKCE；后端服务=client credentials）
    C->>S: ⑦ POST /mcp（带 Authorization: Bearer 令牌）
    S-->>C: ⑧ 200，协议报文正常走
```

图上要读出的三个架构含义：**MCP Server 自己不签发令牌**——它是资源服务器，授权决策全在 AS（授权服务器）一侧，Server/网关只做校验；**发现是自动的**——客户端从 401 响应头出发两级跳转拿到全部端点，不需要硬编码授权服务器地址；**令牌只绑定这一个 Server**——RFC 8707 资源指示器把 token 绑到特定资源，防"A Server 的令牌被拿去调 B Server"（confused deputy 的协议级防线）。

三种客户端形态，授权流各不相同：

| 客户端形态 | 授权流 | 要点 |
|-----------|--------|------|
| 桌面/IDE 宿主（Claude Desktop 等） | 授权码 + PKCE（有浏览器、有用户） | 用户亲自点头；本地回调端口接 redirect |
| 后端服务对后端 Server（Agent 平台 → 内部 MCP Server） | client credentials（无用户参与，2025-11-25 版正名入规范，§7.5②） | 服务账号身份；凭证轮换与最小 scope 是管控重点 |
| 企业网关（统一出口） | 网关持上游凭证 + 对下游发自己的身份体系 | 凭证集中托管一处，后端 Server 永不见终端用户 |

**深潜导航**：Spring AI 2.0.0 的 MCP 客户端**没有内置 OAuth 配置键**（实证结论），令牌注入要落到传输层请求定制器——完整注入点、DPoP 与威胁模型见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth §4]；企业内以网关形态落地的完整工程见 [项目 03-MCP工具网关/05-MCPStreamableHTTP与OAuth21深化.md]。

### 2.5 把协议拆开看：报文、握手与版本协商

前面两节讲完"怎么配、怎么连"，这一节回到协议本尊——MCP 线上跑的到底是什么。类比先行：JSON-RPC 2.0 之于 MCP，就像 HTTP 报文之于网页——平时框架替你写，但抓包排障、跟网关同事对线、审第三方 Server 行为时，必须认得每一个字段。类比到此为止：HTTP 是无状态的请求-响应，JSON-RPC 在其上还多一种"通知"这种发完即走的单向报文。

**三类报文，一张表认全**（JSON-RPC 2.0 字段规格）：

| 报文类型 | 必有字段 | 禁止出现的字段 | 谁发给谁 | 要不要等回应 |
|---------|---------|---------------|---------|-------------|
| **Request（请求）** | `jsonrpc`（恒为 "2.0"）、`method`、`id`；`params` 可选 | `result`、`error` | 双向（客户端↔服务端） | 要——响应按 `id` 配对 |
| **Response（响应）** | `jsonrpc`、`id`、`result` **或** `error`（二选一） | `method`、`params` | 对请求方的回程 | —— |
| **Notification（通知）** | `jsonrpc`、`method`；`params` 可选 | **`id`**（带了 id 就不是通知）、`result`、`error` | 双向 | **不要**——发完即走 |

`id` 是请求的取餐号：响应靠它配对到自己的请求，并发多个在途请求全靠它区分；通知不带 id，因为它根本不等回应。两个高频手误：给通知带了 id（对端会当请求处理，徒等一个永远不来的响应）；响应同时写 `result` 和 `error`（协议规定二选一）。

**一次完整握手，逐字段走读**。以下字段结构来自本仓实测（Spring AI 2.0.0 服务端，2026-11-04，完整命令见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.4]）。initialize 请求侧：

| 字段 | 实测值/结构 | 含义 |
|------|------------|------|
| `method` | `initialize` | 握手方法名 |
| `params.protocolVersion` | `2025-06-18` | **客户端支持的最高协议版本**——协商的起点 |
| `params.capabilities` | 空对象 `{}` | 客户端能力声明（要开 sampling/roots/elicitation 才在此声明） |
| `params.clientInfo` | `{name, version}` | 客户端身份——配置键 `spring.ai.mcp.client.name/version` 最终就落到这里 |

服务端响应侧：

| 字段 | 实测值/结构 | 含义 |
|------|------------|------|
| `result.protocolVersion` | `2025-06-18` | **服务端选定的版本**——协商的终点（规则见下） |
| `result.capabilities` | `tools{listChanged:true}`、`resources{subscribe:false, listChanged:true}`、`prompts{listChanged:true}`、`completions{}`、`logging{}` | 服务端能力开关——客户端后续请求只能在这个范围内挑方法；`listChanged:true` 表示清单变更会推送通知（工具热上下线的协议基础，见 11-MCP服务端开发与治理篇 §2.5） |
| `result.serverInfo` | `{name, version}` | 服务端身份——配置键 `spring.ai.mcp.server.name/version` 的去向 |

**版本协商规则**（[规范 Lifecycle §Version Negotiation](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle#version-negotiation)，三句话记死）：客户端带自己支持的最高版本发起 → 服务端从自己支持的版本里**挑一个不超过客户端所求的最高版本**回应 → 客户端若不支持回应的版本，**断开连接**（降级协商失败即分手，不带病运行）。所以 §7.5 见到的 `ProtocolVersions` 四常量（`MCP_2024_11_05` … `MCP_2025_11_25`）就是 SDK 的协商候选集——SDK 2.0.0 能应答到的天花板是 2025-11-25；而 Spring AI starter 的配置键 `spring.ai.mcp.client.name/version` 决定的是握手时**上报的身份**，不是协议版本——协议版本由 SDK 候选集决定，两件事别混。

握手收尾是客户端补一条 `notifications/initialized` **通知**——实测返回 **HTTP 202 Accepted**（受理即止、无响应体），到这一步会话才算就绪。一个初学者常见误读：以为 202 是"出错"或"没连上"——恰恰相反，202 只对通知出现，看到它说明握手正在正常推进。

**错误码速查（本仓实测形态）**——排障第一步是分清"该看 HTTP 状态码还是 JSON-RPC error"：

| 场景 | 实测表现 | 你该做什么 |
|------|---------|-----------|
| 请求的 method 服务端不认识 | HTTP 200，响应体 `error.code = -32601`（Method not found） | 查协议方法拼写 |
| `tools/call` 带了不存在的工具名 | HTTP 200，响应体 `error.code = -32602`（Unknown tool） | 工具名或命名空间前缀对不上（§7.3） |
| 非 initialize 请求不带 `Mcp-Session-Id` 头 | HTTP 400，`Session ID missing` | 会话头丢了——网关/代理剥自定义头是常见根因 |
| `Mcp-Session-Id` 服务端认不出 | HTTP 404，`Session not found` | 会话已过期或服务端重启过 → 重新 initialize |
| `Accept` 头缺 `text/event-stream` | HTTP 400（空响应体） | 补全 Accept 头——Streamable HTTP 双形态都要声明 |

这张表与 §7.2 的"错误两层"配合使用：前两行（200 + error）是**协议错误**，走重试/告警；后三行是**传输/会话层故障**——连协议分发都没进去，先修 HTTP 面。工具业务失败（`isError=true`）不在此表，那是工具层的事。

**一问自查**：客户端带 `protocolVersion: "2025-11-25"` 发起握手，SDK 2.0.0 服务端会怎么回应？（答：从自己的候选集里挑不超过 2025-11-25 的最高版本——恰好就是 `MCP_2025_11_25`，协商成功；若客户端只支持 2024-11-05，服务端回 2024-11-05，同样成功。细节见本节协商规则与 §7.5 候选集。）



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

### 3.7 企业级客户端对接：装配全景、生命周期、白名单、动态变更与故障恢复

到 §3.6 为止，你已经能把 MCP 工具接进 ChatClient。但把场景换成"企业内 Agent 平台对接一组 MCP 服务端"，要回答的是另外四个问题：自动装配到底给了我哪些 Bean、扩展点挂在哪；**服务端不在线时我的应用会怎样**（失败语义与自愈）；能不能不让模型看见某些工具（白名单）；服务端动态上下线工具时我的清单怎么跟着动（变更事件链）。本节全部结论来自 2026-11-04 对 Spring AI 2.0.0 的端到端实测——服务端（WebFlux，端口 18081）与客户端（`spring-ai-starter-mcp-client`，streamable-http 双连接）两个工程跑通全链路，每个结论后面跟着实测输出原文。

#### 3.7.1 自动装配给了你什么——可注入 Bean 全景

客户端 starter 在背后装配了一组 Bean，它们就是企业级扩展点的挂接面。全部经 jar javap + 运行时注入实证：

| 可注入类型 | 装配来源 | 语义 | 企业级用法 |
|-----------|---------|------|-----------|
| `List<McpSyncClient>` | `McpClientAutoConfiguration.mcpSyncClients` | 每个配置的连接一个客户端实例 | Resources/Prompts 手动消费、健康探测（`ping()`）、故障自愈（手动 `initialize()`） |
| `ToolCallbackProvider`（实际类型 `SyncMcpToolCallbackProvider`） | `McpToolCallbackAutoConfiguration.mcpToolCallbacks` | 把全部连接的工具聚合为 Spring AI 工具回调 | 注入 ChatClient `defaultToolCallbacks`（§3.3 的用法） |
| `McpToolNamePrefixGenerator` | `McpToolCallbackAutoConfiguration.defaultMcpToolNamePrefixGenerator` | 工具名冲突消解策略（§3.7.5 实测其行为） | 自定义同类型 Bean 可覆盖默认策略 |
| `McpToolFilter`（消费方） | `McpToolCallbackAutoConfiguration.mcpToolCallbacks` 经 `ObjectProvider` 收拢 | 工具白名单过滤器（§3.7.3） | **容器里声明一个该类型 Bean 即生效** |
| `McpClientCustomizer<SyncSpec>`（消费方） | `McpSyncClientConfigurer` 链式调用 | 逐连接定制构建参数（§3.7.6） | 凭证注入、超时调整、回调挂接 |

关键认知：**`McpSyncClient`（协议面）与 `ToolCallbackProvider`（模型可见面）是两层**——前者是协议客户端本身，后者只负责"把协议工具翻译成模型能调的回调"。后面三个企业级问题全部长在这两层的分界上。

#### 合上书自查

只看 3.7.1 的表，你能答出"要手动调 `listTools()` 拿原始清单"该注入哪个 Bean、"要过滤模型可见的工具"该声明哪个 Bean 吗？

#### 3.7.2 连接生命周期与失败语义（实测）

装配期发生的握手是客户端对接的第一道坎。默认配置（`spring.ai.mcp.client.initialized=true`）下，**initialize 握手发生在 Bean 装配期**——这决定了失败语义，实测两种配置的行为差异如下（时序图先给全景，表给对照）：

```mermaid
sequenceDiagram
    participant Boot as 应用启动
    participant Auto as 自动装配
    participant Cl as McpSyncClient
    participant Srv as MCP Server

    Boot->>Auto: 刷新上下文，逐连接构建客户端
    alt initialized=true（默认）
        Auto->>Cl: initialize()（装配期握手）
        Cl->>Srv: initialize 请求
        Srv-->>Cl: InitializeResult（serverInfo + capabilities）
        Note over Boot,Srv: 服务端不在线时此步抛异常<br/>mcpSyncClients Bean 创建失败→应用启动退出（实测 exit 1）
    else initialized=false
        Note over Cl: 启动完成但未握手<br/>isInitialized()=false、serverInfo=null（实测输出）
        Boot->>Cl: 业务首次协议调用（如 listTools）
        alt 服务端此时在线
            Cl->>Srv: 自动补 initialize，调用照常成功（实测 listTools 直接 OK）
            Srv-->>Cl: 结果
        else 服务端仍不在线
            Note over Cl: 调用抛 failed to initialize listing tools<br/>服务端恢复后重试调用或手动 initialize() 即自愈（实测）
        end
    end
```

这张图讲的是：**失败发生的位置由 `initialized` 开关决定**——默认值把失败前移到启动期（fail-fast），`false` 把失败后移到首次调用（启动解耦）。对照表与实测依据：

| 配置 | 启动时服务端在线 | 启动时服务端不在线 |
|------|----------------|------------------|
| `initialized: true`（默认） | 装配期完成握手，注入即可用（实测 `serverInfo=mcp-verify-server`、capabilities 全量就绪） | **启动失败**：`mcpSyncClients` Bean 创建抛 `Client failed to initialize by explicit API call`，应用退出（实测 exit code 1） |
| `initialized: false` | 启动完成但未握手（`isInitialized()=false`）；**首次协议调用自动补握手**（实测 `listTools()` 首调直接成功） | 启动成功；首次调用失败（`Client failed to initialize listing tools`）；服务端恢复后**重试调用或手动 `initialize()` 即自愈，无需重启**（实测 8 秒后拉起服务端，下一轮重试全通） |

架构决策一句话：**微服务拓扑下服务端可能晚于客户端上线，生产客户端建议 `initialized: false` + 自建就绪探测**——eager 模式的 fail-fast 适合"客户端与服务端同生命周期强绑定"的单体式部署。自愈的最小代码形态（全部签名 javap 实证）：

```java
// 文件：demo/agent/mcp/McpClientRecovery.java（示例代码，API 为 2.0.0 实证签名）
import java.util.List;

import io.modelcontextprotocol.client.McpSyncClient;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;

@Bean
ApplicationRunner mcpRecoveryGuard(List<McpSyncClient> clients) {
    return args -> {
        McpSyncClient target = clients.get(0);   // 多连接时按需取目标；这里取第一个演示
        // 未初始化就先补握手——initialized:false 时启动后必然走到这
        if (!target.isInitialized()) {
            var init = target.initialize();       // 返回 InitializeResult；失败抛 RuntimeException
            // 握手成功后 serverInfo/capabilities 才有值（实测：null → mcp-verify-server）
        }
        var tools = target.listTools();            // 之后一切协议方法照常
    };
}
```

生产化时把"补握手"包进重试（`@Scheduled` 轮询或 Resilience4j Retry），重试间隔配合告警——连接恢复是**运维可见事件**，不该静默。轻量健康探测可以用 `ping()`——它是 `McpSyncClient` 的协议方法（javap 实证），配合 `isInitialized()` 先判状态再探活；握手超时另有专门的 `initializationTimeout(Duration)` 构建参数（javap 实证，与 `requestTimeout` 并列）。

#### 合上书自查

`initialized: false` 的客户端在服务端恢复后，靠什么恢复可用？答案是"重试一次协议调用（或手动 `initialize()`）"——说出这句，说明你分清了"启动期失败"与"首调期失败"。

#### 3.7.3 工具白名单：`McpToolFilter`（双层清单实测）

企业对接的第二个问题：第三方服务端给了 30 个工具，我只想让模型看见 5 个。MCP 协议没有白名单概念，Spring AI 在装配层给了挂接点——**`McpToolFilter`**，规格如下（jar javap 实证）：

| 项 | 值 |
|----|----|
| 接口 | `org.springframework.ai.mcp.McpToolFilter extends BiPredicate<McpConnectionInfo, McpSchema.Tool>` |
| `test` 入参一 | `McpConnectionInfo`（record，访问器 `clientCapabilities()` / `clientInfo()` / `initializeResult()`） |
| `test` 入参二 | `McpSchema.Tool`——协议层原始清单里的工具定义（**未加冲突前缀**） |
| 返回 | `true` 放行；`false` 该工具不进入工具回调清单 |
| 挂接方式 | 容器声明一个 `McpToolFilter` 类型 Bean——自动装配经 `ObjectProvider<McpToolFilter>` 收拢（javap 实证） |
| 生效层 | **Provider 层（模型可见清单）**，见下方双层对照实测 |

经典案例——按连接与工具名双维度放行：

```java
// 文件：demo/agent/mcp/ProductionToolWhitelist.java
import java.util.Map;
import java.util.Set;

import org.springframework.ai.mcp.McpToolFilter;
import org.springframework.context.annotation.Bean;

// 白名单数据建议放配置中心（Apollo/Nacos），运行时可改——这里用 Map 静态示意
@Bean
McpToolFilter productionWhitelist() {
    // key = 服务端标识（serverInfo.name），value = 放行的工具名集合
    Map<String, Set<String>> allow = Map.of(
            "ticket-server", Set.of("createTicket", "queryTicket"),   // 工单系统只开两件
            "crm-server",    Set.of("searchCustomer"));               // CRM 只开查询
    return (connInfo, tool) -> {
        // 连接身份从握手结果取（实测：McpConnectionInfo 里没有配置层的连接名！）
        String server = connInfo.initializeResult().serverInfo().name();
        return allow.getOrDefault(server, Set.of()).contains(tool.name());
    };
}
```

两个实测发现直接改写直觉，都是 2026-11-04 端到端跑出来的：

| 实测项 | 过滤器全拒时的表现 | 结论 |
|--------|------------------|------|
| 协议层 `client.listTools()` | 照常返回 `[echo]`——**不受过滤器影响** | 过滤器不碰协议能力，服务端工具该在还在 |
| Provider 层 `mcpTools.getToolCallbacks()` | 返回**空数组**（取 `[0]` 实测抛 `ArrayIndexOutOfBoundsException`） | 模型可见面收缩为零——白名单真正生效的位置 |

**白名单管的是"模型可见面"，不是"协议可达面"**——这是它和鉴权的分界：模型看不见 ≠ 连接打不进，传输层鉴权（Token/OAuth）该做的还得做（服务端做法见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §4.3]，客户端凭证注入见 §3.7.6）。另一个细节值得记住：过滤器**不感知配置层的连接名**（`McpConnectionInfo` record 里没有它）——要区分连接只能靠握手结果（`initializeResult().serverInfo()`）；连接名出现在另外两处：`McpClientCustomizer.customize(String connectionName, …)` 回调与 §3.7.4 的变更事件。

#### 合上书自查

过滤器把某工具拒了之后，`client.listTools()` 还能看到它吗？——能。说出"白名单是模型可见面的收缩、不是协议面的闸门"这句，说明这节你拿到了。

#### 3.7.4 动态工具变更：从服务端通知到清单刷新的事件链

服务端运行时动态上下线工具（`addTool/removeTool` + `notifyToolsListChanged()`，服务端机制见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.5]）之后，**客户端的工具回调清单会自动跟着刷新吗**？会——靠一条完整的自动装配事件链，五个角色全部 javap 实证：

```mermaid
sequenceDiagram
    participant Srv as MCP Server
    participant Em as McpSyncToolsChangeEventEmmiter
    participant Ctx as Spring 容器
    participant Prov as SyncMcpToolCallbackProvider
    participant Biz as 业务 @EventListener

    Srv->>Srv: addTool/removeTool + notifyToolsListChanged()
    Srv-->>Em: tools/list_changed 通知（经既有会话）
    Em->>Ctx: publishEvent(McpToolsChangedEvent)
    Ctx->>Prov: onApplicationEvent → invalidateCache()
    Ctx->>Biz: @EventListener 收到同一事件，做业务动作
    Note over Prov: 下次 getToolCallbacks() 重新拉取最新清单
```

这张图讲的是：**自动装配已经把"通知 → 事件 → 缓存失效"全链打通**（`McpSyncToolsChangeEventEmmiter` 本身是自动装配注册的 Bean、且实现了 `McpClientCustomizer<SyncSpec>` 接口往每个客户端挂消费者——两处均 javap 实证），业务侧唯一要写的是最后一跳。逐环规格：

| 环节 | 类型/方法 | 说明 |
|------|----------|------|
| ① 通知 | `tools/list_changed`（notification，无 id） | 服务端能力表 `tools{listChanged:true}` 是前提（§2.5 实测字段） |
| ② 事件 | `McpToolsChangedEvent(String connectionName, List<McpSchema.Tool>)` | 构造器两参；`getConnectionName()` / `getTools()` 取值——**配置层连接名只在这里出现** |
| ③ 缓存失效 | `SyncMcpToolCallbackProvider implements ApplicationListener<McpToolsChangedEvent>` → `invalidateCache()` | 自动完成；下次 `getToolCallbacks()` 拉新清单 |
| ④ 业务钩子 | `@EventListener void on(McpToolsChangedEvent e)` | 告警、审计、工具路由刷新（如按新清单重建 prompt） |

业务侧监听的最小实现：

```java
// 文件：demo/agent/mcp/ToolChangeAuditor.java
import java.util.List;

import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.McpToolsChangedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

// 监听 MCP 工具变更事件：企业级用来做审计、告警与依赖方提醒
@Component
public class ToolChangeAuditor {

    private static final Logger log = LoggerFactory.getLogger(ToolChangeAuditor.class);

    @EventListener
    public void onToolsChanged(McpToolsChangedEvent event) {
        // connectionName 是配置层连接名（如 verify）；tools 是该连接最新全量清单
        // 实际生产：发审计日志、更新工具路由表、给值班渠道发通知
        log.info("MCP 工具清单变更：connection={}, 现有工具={}",
                event.getConnectionName(),
                event.getTools().stream().map(McpSchema.Tool::name).toList());
    }
}
```

两个边界要知道：**SYNC 客户端与 ASYNC 客户端各有配套 emitter**（`McpSyncToolsChangeEventEmmiter` / `McpAsyncToolsChangeEventEmmiter`，javap 实证成对存在），`type` 选哪个就用哪对；**STATELESS 服务端形态发不出这类通知**（通知以会话为前提，见 11-MCP服务端开发与治理篇 §3.1）——无会话部署下动态变更要靠客户端定时重拉清单兜底。

#### 合上书自查

工具动态下线后，模型下一次调用还能命中旧回调吗？——`invalidateCache()` 之后 `getToolCallbacks()` 就拿不到它了；但已经发给 LLM 的当轮 prompt 里工具定义还在，模型可能仍尝试调用，服务端会回"工具不存在"的 `-32602`。三层时序分清了，这节就通了。

#### 3.7.5 多服务端对接与工具名冲突：实测修正一个流传甚广的说法

多连接是常态（工单、CRM、文件各一个服务端），撞名是必然（家家都有 `search`）。这一小节先给实测，再修正本篇旧稿的一个错误断言。实测拓扑：客户端配两个 streamable-http 连接（18081 / 18082），两个服务端都暴露 `echo` 工具——**模型可见的回调名分别是 `echo` 和 `alt_1_echo`**：

| 实测项 | 结果 | 含义 |
|--------|------|------|
| 注入的 `List<McpSyncClient>` | 2 个（每连接一个） | 多连接 = 多客户端实例，天然隔离 |
| 协议层 `listTools()` | 每连接各自 `[echo]` | 协议清单永远不带任何前缀 |
| Provider 层回调名 | `echo` 与 `alt_1_echo` | **重名才加前缀**；第一个连接保留裸名 |

默认策略（`DefaultMcpToolNamePrefixGenerator`）的规则，来自字节码反编译（`javap -c`）：

| 规则 | 内容 |
|------|------|
| 连接身份 | 按"客户端信息 + 握手结果（serverInfo）"识别，**不是配置层连接名** |
| 首次见到的连接 | 工具保留裸名（`echo`） |
| 与已用名冲突 | 改名 `alt_<N>_<原名>`（N 为全局计数器，从 1 起），并打 WARN 日志 |
| 逃生门 | `McpToolNamePrefixGenerator.noPrefix()`（静态工厂）——完全关闭改名 |

**修正声明（2026-11-04 实测，推翻本篇旧稿）**：旧稿写的是"按连接名给工具名加前缀（形如 `filesystem__read_file`），连接名就是命名空间前缀"——**实测不成立**。默认机制是**冲突消解**（重名才触发 `alt_N_`），不是命名空间（按连接名全量改名）；`alt_1_echo` 这种机器计数名可读性差，而且计数器全局递增，重启后顺序一变前缀就漂。架构结论：**`alt_N_` 是"不炸就行"的下限保障，不是可读命名空间**——企业级要稳定可读的前缀，就自定义 `McpToolNamePrefixGenerator` Bean（如"连接名_工具名"），它是 §3.7.1 表里的标准挂接点之一；要彻底不要前缀就 `noPrefix()`（自担撞名风险：`tool` 列表同名工具后者覆盖前者，模型调用无法指定命中哪个服务端）。配置层连接名（§3.2 的 `tools-internal` 这类）的真实作用是**配置标识**——出现在 customizer 回调与变更事件里（§3.7.4），默认**不**出现在工具名里。

#### 3.7.6 凭证与传输定制：`McpClientCustomizer` 钩子

最后一个企业级问题：连接远程服务端要带 Token（`Authorization` 头）、要调超时——改哪里？自动装配在"构建每个客户端"的位置留了标准缝：**`McpClientCustomizer<B>`**（接口签名 javap 实证）：

```java
// org.springframework.ai.mcp.customizer.McpClientCustomizer（javap 实证）
// 只有一个方法；B 是被定制的构建器类型（SYNC 客户端即 McpClient.SyncSpec）
public interface McpClientCustomizer<B> {
    void customize(String connectionName, B builder);   // connectionName = §3.2 配置的连接名
}
```

声明一个 `McpClientCustomizer<McpClient.SyncSpec>`（或 `AsyncSpec`，与 `type` 匹配）Bean，自动装配就会把它收进 `McpSyncClientConfigurer` 的定制链，对每个连接逐个调用——`connectionName` 参数在这里才把 §3.2 的连接名交到你手上。典型用法（凭证走环境变量，禁止硬编码——见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth] 的体系化讲法）：

```java
// 文件：demo/agent/mcp/McpAuthCustomizer.java
import java.time.Duration;

import io.modelcontextprotocol.client.McpClient;
import org.springframework.ai.mcp.customizer.McpClientCustomizer;
import org.springframework.context.annotation.Bean;

// WebFlux 传输形态下给每个连接注入凭证与超时（SyncSpec 定制）
@Bean
McpClientCustomizer<McpClient.SyncSpec> authAndTimeout() {
    return (connectionName, spec) -> {
        // 只给对外连接加凭证：连接名判别（这里的 connectionName 就是 §3.2 的 verify）
        if ("verify".equals(connectionName)) {
            String token = System.getenv("MCP_VERIFY_TOKEN");   // 环境变量注入，禁止硬编码
            spec.requestTimeout(Duration.ofSeconds(15));         // 单请求超时（默认 20s，配置键 spring.ai.mcp.client.request-timeout）
            // 请求头注入的具体挂法按传输实现提供的能力做——WebFlux 传输的 WebClient 定制缝见 12/05 篇
        }
    };
}
```

三个配置键补全本节（自动装配元数据实证，含默认值）：`spring.ai.mcp.client.enabled`（默认 `true`）、`spring.ai.mcp.client.initialized`（默认 `true`，§3.7.2 的开关）、`spring.ai.mcp.client.toolcallback.enabled`（默认 `true`，关掉则不装配工具回调——只要协议面不要模型面时用，如纯 Resources 消费方）。`request-timeout` 默认 `20s`。

到这里，客户端对接的四个企业级问题全部有了实证答案。服务端侧的对偶知识（工具怎么暴露、会话怎么管、怎么被网关聚合）在 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理]——两侧合起来才是完整闭环（§10 的全链路闭环地图把两侧串成一张图）。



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

> **`type` 与技术栈必须匹配**：`SYNC` 用阻塞式实现（stdio 子进程形态配 `spring-ai-starter-mcp-server`；Servlet 容器上的 HTTP 形态另有 `spring-ai-starter-mcp-server-webmvc` starter，2026-11-04 实证真实存在，栈选型对照见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.5]）；**WebFlux 应用必须用 `ASYNC`**（配 `spring-ai-starter-mcp-server-webflux`）——SYNC 的阻塞实现在 EventLoop 上执行会把响应式事件循环卡死（WebFlux 铁律见 [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]）。本项目技术栈是 WebFlux，服务端也应选 ASYNC。另外注意 2025-06 规范后远程端点统一走 Streamable HTTP 的单一 `/mcp` 端点（旧配置里的 `sse-message-endpoint` 双端点写法属于 HTTP+SSE 时代）。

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

抄完想确认真的跑通了？**不用起 LLM 也能验**：stdio 形态用管道喂四行 JSON-RPC、Streamable HTTP 形态用 curl 三连（握手 → tools/list → tools/call），完整命令与预期输出原文见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.4 本地验证三招]。



## 6. MCP 与传统 Tool Calling 的关系和区别

这是开发者最常困惑的问题。MCP 和 `@Tool` 不是二选一，而是解决不同层面的问题。

### 6.1 本质区别

传统 Tool Calling 与 MCP 的本质区别，四个维度对照：

| 维度 | 传统 Tool Calling（@Tool） | MCP 协议 |
|------|--------------------------|---------|
| 工具定义在哪 | Java 代码中 | 独立进程 |
| 怎么执行 | 同一个 JVM 内直接调用 | 通过 JSON-RPC 远程调用 |
| 耦合度 | 工具与 Agent 紧耦合 | 工具与 Agent 完全解耦 |
| 换 Agent 框架 | 工具要重写 | 工具零修改 |

一句话：`@Tool` 是"把工具焊在应用里"，MCP 是"把工具装在插座上"——解耦的代价是多一跳进程间通信，收益是工具资产跨框架复用。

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


## 7. 协议工程细节：超时、取消、进度、错误语义与连接健康

把 MCP 从 demo 推向生产，绕不开四个协议层细节（规范出处：[Lifecycle](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)、[Tools](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)）。

### 7.1 tools/call 的超时、取消与进度

一次 `tools/call` 可能慢（数据库扫描、爬虫），协议给了三个控制手段：

- **超时**：协议本身**没有**为请求定义超时语义，超时是客户端实现行为——MCP Java SDK 在 Client 构建期配置 `requestTimeout`；超时后该请求的响应即使到达也会被丢弃（按 JSON-RPC id 匹配）。超时要按工具分级设置：查询类 10-30s，批处理类放宽，别一刀切。
- **取消**：客户端可发 `notifications/cancelled`（携带被取消请求的 id），服务端"尽力而为"中止——协议不保证执行中的副作用真的停，所以**工具实现要幂等/可补偿**（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复]）。
- **进度**：调用 `tools/call` 时在 `_meta.progressToken` 里带上进度令牌，长任务 Server 会在执行期间回推 `notifications/progress`（进度百分比/消息）——这正是 §教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §4.5"工具执行中给前端发状态"的协议级通道。

把三个控制手段放进同一次调用的生命周期，一眼看清谁在什么时候出手：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端 Host<br/>（McpSyncClient）
    participant S as MCP Server<br/>（长任务工具）

    C->>S: tools/call（_meta.progressToken = "task-1"）
    Note over C,S: requestTimeout 在 Client 构建期配置——协议本身无超时语义

    loop 长任务执行期间
        S-->>C: notifications/progress（progressToken，百分比/消息）
    end

    alt 正常完成
        S-->>C: tools/call 响应（CallToolResult）
    else 超时——客户端计时器先到点
        Note over C: 迟到的响应按 JSON-RPC id 匹配后丢弃
    else 主动取消
        C->>S: notifications/cancelled（携带被取消请求的 id）
        Note over S: 尽力而为中止——副作用不保证停，工具须幂等/可补偿
    end
```

这张图把三个手段挂在同一次调用的三段时间轴上：**约定**（调用时带 `progressToken`）→ **执行中**（progress 回推是 Server 对"带令牌调用"的义务，不带令牌就没有进度）→ **收尾三分支**（正常响应 / 超时丢弃 / 主动取消）。看完应得出：超时与取消都是**客户端侧**手段，Server 永远只是"尽力而为"——所以慢工具的兜底责任在调用方的分级超时配置与被调方的幂等实现。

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

> **实证修订（2026-11-04，Spring AI 2.0.0 服务端 /tmp 实测）**：上表"参数不合法"一行按实测要收窄——**工具存在但入参没过 inputSchema 校验时，实测返回的是 `isError=true` 的工具级结果**（`Tool (echo) input validation failed: … 未找到所需属性"message"`），不是协议错误；真正走协议 error 的是**方法/工具不存在**（unknown method → `-32601`；unknown tool → `-32602`）。修正后的分界判据一句话：**"这次调用在协议上成不成立"（方法、工具、会话层面）→ 协议 error；"调用成立但输入或业务不合法" → `isError=true`**。SDK 在服务端分发层先查方法与工具存在性（协议层），再做 schema 校验（工具层）——两层挂点不同，错误归类就不同。这也意味着观测方案里"校验失败"应计入工具级错误指标而不是协议错误率（服务端观测方案见 11-MCP服务端开发与治理篇 §4.4）。


### 7.3 多 Server 工具名冲突与命名空间（2026-11-04 实测修订）

接三个 Server，两个都有 `search` 工具，LLM 的工具列表就撞名了。MCP 协议本身不做全局命名管控，冲突消解在客户端装配层。**本节结论来自双连接端到端实测**（两个服务端同暴露 `echo` 工具，模型可见回调名实测为 `echo` 与 `alt_1_echo`）——并在此修正本篇旧稿的错误断言："按连接名给工具名加前缀、连接名就是命名空间前缀"**实测不成立**。默认策略（`DefaultMcpToolNamePrefixGenerator`，字节码反编译实证）的规则是**冲突消解，不是命名空间**：

| 规则 | 内容 |
|------|------|
| 首次见到的连接 | 工具保留裸名（`echo`）——协议层 `listTools()` 清单永远不带前缀 |
| 与已用名冲突 | 该工具改名 `alt_<N>_<原名>`（N 为**全局计数器**，从 1 起），并打 WARN 日志 |
| 连接身份 | 按"客户端信息 + 握手结果（serverInfo）"识别——**配置层连接名不参与** |
| 逃生门 | `McpToolNamePrefixGenerator.noPrefix()`（静态工厂）完全关闭改名；自定义同类型 Bean 可换成任意策略 |

两个工程后果要掂量：`alt_1_echo` 这种机器计数名**可读性差**，且计数器顺序随启动次序漂移——同名工具"这次叫 `alt_1_echo`、重启后可能换一个"，模型侧的 prompt 与工具选择都会受影响。所以架构结论是：**`alt_N_` 是"不炸就行"的下限保障，不是可读命名空间**——企业级要稳定前缀就自定义 `McpToolNamePrefixGenerator` Bean（如"连接名_工具名"），挂接点见 §3.7.1；配置层连接名（§3.2 的 `tools-internal` 这类）的真实作用是**配置标识**（出现在 customizer 回调与变更事件里，§3.7.4），默认**不**进工具名。实测细节与代码级展开见 §3.7.5。

### 7.4 server type：SYNC vs ASYNC（WebFlux 必读）

§4.2 提过 `type` 的选型，这里补齐原理：MCP Server 的两种实现共享同一套协议语义，差别在**线程模型**——`SYNC` 用阻塞 IO（每连接占线程，适合 Servlet/传统部署），`ASYNC` 基于 Reactor 非阻塞（适合 WebFlux/高并发长连接）。选型错了的代价是性能灾难级的：ASYNC 应用里跑 SYNC Server 等于在 EventLoop 上 `block()`（违反 WebFlux 铁律），SYNC 应用里跑 ASYNC 也不会带来收益。配套依赖也要对齐：`spring-ai-starter-mcp-server`（SYNC）vs `spring-ai-starter-mcp-server-webflux`（ASYNC）。

### 7.5 协议版本演进：2025-11-25 与 2026-07-28

本文主体与 Spring AI 2.0.0（内含 MCP Java SDK 2.0.0）的口径停在 2025-06-18 规范（§2.4 三件套），但协议本身没有停下：2025-11-25 出了一周年修订版，2026-07-28 又完成一次无状态化重构。这一节回答三个问题——新版本各改了什么？对 Java Agent 平台的架构意味着什么？以及最关键的：**眼下哪些能写进代码、哪些只能先记在架构图上**。

| 规范版本 | 定位 | 核心增量 | 本教程可编码口径 |
|---------|------|---------|----------------|
| 2025-06-18 | 本文主体口径（§2.4） | Streamable HTTP / Mcp-Session-Id / OAuth 2.1 | ✅ 全部可编码（SDK 2.0.0 实证支持） |
| 2025-11-25 | 一周年修订版 | Tasks（experimental）/ 授权增强 / Extensions 机制 | ⚠️ 版本号已收录，新能力未实现 |
| 2026-07-28 | 无状态化重构 | 无状态协议核心 + Tasks 转正 + Apps 列为扩展 | ❌ SDK 2.0.0 完全未涉及，架构观察项 |

三个协议版本的关键变化与 SDK 支持状态（版本演进用表不用图——三版之间是增量修订关系，表格逐行对照最清楚）：

| 版本 | 关键变化 | SDK 2.0.0 状态 |
|------|---------|---------------|
| **2025-06-18（本文主体口径）** | Streamable HTTP 单端点传输；Mcp-Session-Id 会话管理；OAuth 2.1 授权 | ✅ 全支持 |
| **2025-11-25（一周年版）** | Tasks 异步任务原语（experimental）；授权增强（client credentials 等）；Extensions 机制 + 官方扩展注册表 | ⚠️ 版本号已收录，新能力未实现 |
| **2026-07-28（无状态重构）** | 无状态协议核心（移除 initialize / 会话粘滞）；Tasks 转正；MCP Apps 列为官方扩展 | ❌ 未涉及 |

读表要点：三版是"一年一修"的增量演进而非推倒重来——SDK 2.0.0 锁定在第一版的稳定子集上；生产系统按第一版口径开发即可，新版本能力等 SDK 跟进后再评估迁移。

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

### 7.6 连接健康：ping、keepAlive 与断线恢复

前五节都在讲"请求怎么走"，这一节讲"链路本身怎么保养"。生产事故里 MCP 的问题往往不是某个工具失败，而是**连接半死不活**：进程还在、会话表还在，对端却早已消失——之后每个请求都超时，超时又触发放大重试。三个手段按层排开：

**① ping：协议级活性探测**。`McpSyncClient.ping()`（javap 实证，返回 `Object`）向对端发一个协议 ping，对端回一个空结果——一次纯链路往返，不触发任何业务。它是你自建健康检查的原子操作：定时调它，通就是活，超时或抛错就标记降级。注意粒度：ping 只证明"这条连接活着"，不证明"工具可用"——工具级健康（慢查询拖垮响应时间）要用带配额的真实 tools/call 探针（[教程 18-调优实战与方法论/06-架构调优] 的分级探针思想）。

**② keepAlive：传输层自动保活——SDK 只给了服务端**。这里有一个必须实证说清的不对称（2026-11-04 javap 结论）：**客户端构建器（`McpClient.SyncSpec` 与客户端两个 HTTP transport 的 Builder）没有任何 keepAlive 方法**；`keepAliveInterval(Duration)` 只出现在**服务端**传输 Builder 上（SSE 与 Streamable 的 Servlet 形态、WebFlux/WebMvc 同族，底层是 mcp-core 的 `KeepAliveScheduler`）。服务端配了它就会对空闲连接定时发 ping、掐死半开连接；客户端侧没有对等物——**你的 Agent 作为客户端要保活，只能自建调度**（每 N 秒一个 ping 的调度器，失败进入 §7.1 的超时与降级通道）。配置键（configuration-metadata 实证）：

| 配置键 | 类型 | 默认值 | 含义 |
|--------|------|--------|------|
| `spring.ai.mcp.server.keep-alive-interval` | `Duration` | 无（禁用） | SSE 协议组的服务端保活间隔 |
| `spring.ai.mcp.server.streamable-http.keep-alive-interval` | `Duration` | 无（禁用） | Streamable HTTP 协议组的服务端保活间隔 |

**③ 断线判定与恢复，按传输形态分治**：

| 传输形态 | 断了怎么发现 | 恢复动作 | SDK 帮你做什么 |
|---------|-------------|---------|---------------|
| stdio | 子进程退出 = 输入流 EOF（立即可感知） | 重新拉起子进程 + 重新 initialize | starter 管理子进程生命周期 |
| Streamable HTTP | 请求超时 / 连接异常 / 会话请求回 404 | **重新 initialize 换新会话**（§2.4②：会话过期服务端回 404 是规范语义，重握手即可，不用重建连接池） | starter 管理会话头与重握手；**退避重试策略要自建** |

一个反直觉的实测发现要记下（2026-11-04，Spring AI 2.0.0 服务端）：**客户端发 DELETE 终止会话后，服务端实测该会话仍然可用**——DELETE 回 200，随后同一 `Mcp-Session-Id` 的 tools/list 照常 200，与规范描述的"DELETE 即终止"存在差距。工程含义：**不要把客户端 DELETE 当作服务端释放会话资源的可靠信号**，网关/负载均衡的会话表清理要以**空闲超时**为准（部署细节展开见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.5]）。

三幕连起来看——健康期怎么保养、半开怎么死、断掉怎么救：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端 Host<br/>（McpSyncClient + 自建 ping）
    participant S as MCP Server<br/>（keepAlive 只在服务端侧）

    rect rgb(232, 245, 233)
        Note over C,S: 第一幕 链路健康：探活与保活各司其职
        loop 每 N 秒——客户端自建调度（SDK 无 keepAlive）
            C->>S: ping()（协议级活性探测）
            S-->>C: 空结果（只证链路活，不证工具可用）
        end
        S->>S: keepAlive 对空闲连接定时 ping（keep-alive-interval）
    end

    rect rgb(255, 243, 224)
        Note over C,S: 第二幕 对端消失——半开连接被服务端掐死
        Note over C,S: 网络故障 / 进程死亡：连接半开，两端都无感知
        S->>S: keepAlive ping 无应答 → 掐死半开连接
    end

    rect rgb(255, 235, 238)
        Note over C,S: 第三幕 恢复——断了就重握手，别复用旧会话
        C->>S: tools/call（旧 Mcp-Session-Id）
        S-->>C: 404 Session not found
        C->>S: 重新 initialize（换新会话；退避重试策略自建）
        S-->>C: 200 + 新 Mcp-Session-Id（业务状态在自有存储，会话无损）
    end
```

三幕对应三个手段的分工：**第一幕**里客户端 ping 与服务端 keepAlive 并行各管一头（前者是探活与降级依据，后者负责收尸半开连接）；**第二幕**是半开连接的死法——对端消失后没有任何一方主动感知，直到 keepAlive 的 ping 无应答才被发现；**第三幕**是恢复的唯一正确姿势——收到 404 不重试旧会话，直接重新 initialize 换新会话，且业务状态留在自有存储（而非会话里），重握手才是无损操作。

把三个手段串成一句运维口诀：**服务端配 keepAlive 掐半开，客户端自建 ping 探活，断了就重握手别复用旧会话**。

**一问自查**：为什么 Agent 侧的自建健康探测不能只依赖服务端 keepAlive？（答：keepAlive 是服务端对入站连接的行为，客户端构建器没有对等配置；且它只保链路不保工具可用性——链路探活与工具探针各有分工。）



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

> **想深入？→ [前沿/04-MCP生态全景 §2]**：Smithery/mcp.run 等公共注册中心与企业私有注册中心的生态对比在调研篇有全景——本篇只讲协议与工程侧的"发现"（tools/list 与变更通知）。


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
| **JSON-RPC 三类报文** | Request 带 `id` 等回应；Response 带 `result`/`error` 二选一；Notification 无 `id` 发完即走（实测回 HTTP 202） |
| **版本协商** | 客户端带最高版发起 → 服务端回"不超所求的最高版" → 客户端不认就断开；SDK 2.0.0 候选集天花板 = 2025-11-25 |
| **keepAlive 不对称** | 服务端传输 Builder 有 `keepAliveInterval`，客户端构建器没有——客户端保活要自建调度 ping |
| **DELETE ≠ 会话失效** | 2.0.0 实测 DELETE 回 200 后会话仍可用——网关会话清理以空闲超时为准 |
| **客户端失败语义** | 默认 `initialized=true` 启动即握手（不在线→启动失败，fail-fast）；`false` 转为"启动成功、首调补握手"——服务端恢复后调用或手动 `initialize()` 即自愈，无需重启（实测） |
| **McpToolFilter 白名单** | 声明一个 Bean 即生效；过滤发生在 Provider 层（模型可见清单），协议层 `listTools()` 不受影响——模型看不见 ≠ 连接打不进 |
| **工具名冲突消解** | 默认重名才加 `alt_<N>_<名>`（全局计数，实测 `echo`/`alt_1_echo`），连接名不进默认前缀——要可读命名空间自定义 `McpToolNamePrefixGenerator`，`noPrefix()` 可关 |

#### 全链路闭环地图：一侧知识拼成一张图

MCP 的知识散落在协议（本篇）、服务端（11-MCP服务端开发与治理篇）、安全（12/05 篇）、观测（13/11 篇）与项目工程（项目 03 / 项目 08）里——架构师要能把它拼回一张闭环图。下图用一次真实的工具调用走完整个环（含动态变更回流），参与者从左到右就是企业拓扑：

```mermaid
sequenceDiagram
    participant Llm as LLM（模型）
    participant App as 业务应用（ChatClient）
    participant Cl as MCP Client（自动装配）
    participant Gw as 网关/鉴权（企业控制面）
    participant Srv as MCP Server（工具方）
    participant Obs as 观测与审计

    Note over App,Cl: 装配期：握手 + tools/list（协议面）<br/>经 McpToolFilter 白名单 → 工具回调清单（模型可见面，§3.7.3）
    App->>App: defaultToolCallbacks 注入 ChatClient（§3.3）
    Llm->>App: 发起 tool call（模型选了某个工具）
    App->>Cl: ToolCallback.call(参数 JSON)
    Cl->>Gw: tools/call（带会话头与凭证，§3.7.6）
    Gw->>Obs: 鉴权审计 + span 起点
    Gw->>Srv: 转发到工具方服务端
    Srv->>Srv: 执行工具（业务失败→isError=true；<br/>方法/工具不存在→协议 error，§7.2）
    Srv-->>Gw: CallToolResult
    Gw->>Obs: 指标/日志落点 + span 结束
    Gw-->>Cl: 结果回传
    Cl-->>App: 结果文本回给模型继续推理
    Note over Srv,App: 运行期回流：服务端动态上下线工具<br/>→ tools/list_changed → McpToolsChangedEvent → 清单自动刷新（§3.7.4）
```

这张图讲的是：**一次工具调用串起两侧全部知识点，任何一跳出问题都能回到对应章节定位**——客户端侧的清单收缩与凭证注入、控制面的鉴权与观测、服务端的错误语义、以及变更事件的回流闭环。逐环节导航表（按这张图的顺序）：

| 环节 | 客户端侧（本篇） | 服务端侧（11-MCP服务端开发与治理篇） | 工程落地 |
|------|----------------|-----------------------------------|---------|
| 协议报文/握手/版本协商 | §2.5 | §3.3 一次 tools/call 的完整交互 | — |
| 服务端能力暴露 | §3.2 连接配置 | §2 三条暴露路径 + 裸 SDK | [项目 03-MCP工具网关] |
| 客户端对接（装配/生命周期/自愈） | **§3.7** | — | 任何接 MCP 的 Agent 应用 |
| 清单收缩与命名 | §3.7.3 白名单 / §7.3 冲突消解 | §4.2 准入三级卡口 | [项目 08-Agent供应链安全网关] |
| 传输与会话 | §3.4 远程连接 / §7.6 连接健康 | §3.1 传输选型 / §3.5 部署与会话亲和 | [项目 03-MCP工具网关] |
| 鉴权与凭证 | §3.7.6 customizer 凭证注入 | §4.3 transport 层 OAuth/Token | [教程 12-Agent安全深度/05-Agent机器身份与OAuth] |
| 错误语义 | §7.2 错误两层 | §3.4 负路径速查 | 排障手册条目 |
| 观测 | — | §4.4 服务端观测 | [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面] |
| 网关化 | — | §5 统一接入面 | [项目 03-MCP工具网关] / [项目 08-Agent供应链安全网关] |

学习路线按图走一圈即可自查闭环是否合拢：**协议看本篇 §2.5 → 服务端看 11 篇 §2 → 客户端对接看本篇 §3.7 → 安全看 12/05 → 观测看 13/11 → 工程化看项目 03/08**。哪一环说不出"它上下游是什么"，就回对应章节补。



### 合上书自测

不看正文，试着回答（前两问直接出自规格表）：

1. `spring.ai.mcp.client.request-timeout` 的默认值是多少？`streamable-http.connections.<name>` 下有哪两个子键、各自什么类型？
2. `McpClient.sync(transport)` 返回什么类型？要在编程式构建时放行 Sampling 反向能力，该调 SyncSpec 的哪个方法？不调会发生什么？
3. `McpSyncClient` 上消费 Resources、Prompts 各用哪两个方法？为什么 Spring AI 不把它们自动接入 ChatClient？
4. 工具执行返回了"订单不存在"，这该走 JSON-RPC error 还是 `isError=true`？判据是哪一句话？
5. 两个 MCP Server 都有名为 `search` 的工具，接入后模型看到的工具名分别是什么？默认消解机制的完整规则是什么？想要稳定可读的连接前缀该怎么做？（实测依据见 §7.3）
6. 版本协商的三步规则是什么？SDK 2.0.0 的协商候选集天花板是哪个版本？
7. keepAlive 出现在 SDK 的哪一侧？你的 Agent 作为客户端要保活该怎么做？收到 DELETE 的 200 响应后，能假设服务端已释放会话吗？

8. 服务端不在线时，`initialized: true`（默认）与 `initialized: false` 两种配置下客户端应用分别会怎样？`false` 时服务端恢复了，不重启进程怎么让连接恢复可用？（§3.7.2）


**下一篇**：[04-Agent状态管理](04-Agent状态管理.md) — 状态机、会话生命周期、上下文管理与并发一致性。


> **想深入？→ [教程 23-SpringAI2-API基准/01-MCP真实API与坐标]**：MCP 全部真实坐标、类型与虚构 API 对照表。
> **想深入？→ [教程 11-企业级架构主干/00-管控分离架构]**：MCP Server 如何实现 Agent 内核与外部能力的完全解耦。
> **想深入？→ [教程 00-Agent基础与核心/03-工具调用]**：回顾 Tool Calling 机制，理解 MCP 在底层复用了同一套调用循环。
> **想深入？→ [教程 12-Agent安全深度/02-ToolPoisoning攻击]**：MCP 安全风险与防御。
