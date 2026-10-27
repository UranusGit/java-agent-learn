# Agent 间协作协议工程化
> **定位**：讲透 Agent 与 Agent 之间**协作的工程化**——把 [教程 00-Agent基础与核心/09-多Agent协作](../00-Agent基础与核心/09-多Agent协作.md)（编排）升级为**跨团队/跨组织异构 Agent 的互操作协议**（A2A 思路）。涵盖：**AgentCard 注册与能力发现、任务委托与协商、协作安全（身份/授权/注入边界）、A2A v1.0 协议骨架（任务状态机/三种传输绑定/卡片六块/错误语义/认证与委托链/与 MCP 边界/Java 落地）、失败与补偿**。读完这篇，你能把"Agent 之间怎么可信、可控地协作"做成系统。读者画像：要回答"不同团队/厂商的 Agent 怎么安全协作、不失控"的架构师。
>
> **前置阅读**：[09-多Agent协作](../00-Agent基础与核心/09-多Agent协作.md)、[教程 11-企业级架构主干/12-安全与权限控制](../11-企业级架构主干/12-安全与权限控制.md)、[教程 05-SpringAI核心机制/10-MCP协议](../05-SpringAI核心机制/10-MCP协议.md)、[前沿 00-A2A协议](../../前沿/00-A2A协议.md)。


## 1. 为什么需要 Agent 间协作协议

### 1.1 从"编排"到"互操作"

单 Agent 内部的 Agent 编排（[教程 00-Agent基础与核心/09-多Agent协作](../00-Agent基础与核心/09-多Agent协作.md)）是"主人调度仆从"；**Agent 间协作协议**解决的是**对等/跨信任域**的互操作——不同团队、不同厂商构建的 Agent 要"能对话、能安全地把活委托出去"。

| 维度 | 多 Agent 编排（09） | Agent 间协作协议（本文） |
|------|--------------------|--------------------------|
| 信任域 | 同应用内 | 跨团队/跨组织 |
| 能力发现 | 内部注册表 | AgentCard 协商 |
| 委托 | 内部调用 | 任务委托 + 凭证 |
| 安全 | RBAC | 身份互信 + 最小授权 |
| 失败 | 同进程编排 | 协商失败/超时/补偿 |

**核心**：A2A 这类协议（Google 2025，Apache 2.0）解决"纵向 MCP（Agent↔工具）之外的横向 Agent↔Agent"（呼应 [前沿 00-A2A协议](../../前沿/00-A2A协议.md)）。

> **与 [前沿 14-Chain-of-Agents与协作协议实证](../../前沿/14-Chain-of-Agents与协作协议实证.md) 的分工**：本篇讲**互操作协议工程**（Agent 之间怎么可信地发现、委托、安全协作）；前沿 14 讲**协作模式的实证增益**（串行摘要链/树状聚合在什么任务上值得多 Agent 化）。先读前沿 14 判断"要不要协作"，再用本篇解决"怎么协作"。

## 2. 能力发现：AgentCard

每个 Agent 发布一张**机器可读的 AgentCard**（能力、输入输出 schema、身份、认证要求、约束），客户端据此协商能否协作——**不是硬编码对方长什么样**。

```json
{
  "name": "finance-report-agent",
  "description": "生成财务经营报表",
  "capabilities": ["report.generate", "data.read"],
  "inputSchemas": [{ "name": "period", "type": "string", "required": true }],
  "auth": { "type": "bearer", "audience": "finance.biz" },
  "constraints": { "maxTokensPerRun": 20000, "requiresApproval": true }
}
```

**要点**：AgentCard 是协作的**契约**——发现（registry）、协商（能力匹配）、鉴权（auth）、约束（限流/审批）都基于它。（自研适配层/概念代码：A2A **官方 Java SDK 已存在**（`a2aproject/a2a-java`），但本地仓库无 jar、类签名未实证——引入前先 javap 核对，别照记忆写类名。）

**对齐指引（2026-10）**：自研 AgentCard 的字段建模不必另起炉灶——A2A v1.0 已把卡片固化为六块 schema（身份/端点/能力/skills/安全方案/签名验证），自研结构向它对齐，未来接官方生态是换传输层而不是重画契约（逐字段拆解见 [前沿 00-A2A协议 §9.2](../../前沿/00-A2A协议.md)）。

## 3. 任务委托与协商

能力匹配后，委托方把一个"任务"（含目标、入参、期望、回传方式）委托给被委托方：

```mermaid
sequenceDiagram
    participant A as 委托方 Agent
    participant B as 被委托方 Agent
    A->>B: 发布任务委托(目标+入参+scope)
    B->>B: 能力/权限/资源协商
    B-->>A: 接受(含预计成本/时长) 或 拒绝(原因)
    A->>B: 执行
    B-->>A: 任务结果 / 进度事件
    A->>A: 校验并交给本 Agent 用户
```

**协商**：接受前双方对齐"能做什么、花多少成本、何时交"——这是协作协议的"合同"环节，避免委托后才知道做不了/太贵（呼应 [教程 11-企业级架构主干/08-成本治理与Token计量](../11-企业级架构主干/08-成本治理与Token计量.md)）。

### 3.1 任务生命周期状态机

A2A 的"任务"不是一次 RPC，而是一个**有生命周期的实体**——委托方凭 task id 轮询/订阅状态，这是"异步长任务"协议化的核心（前沿篇 [00-A2A协议](../../前沿/00-A2A协议.md) 给了概念；本节给工程视角的状态机与 Java 侧落点）：

```mermaid
stateDiagram-v2
    [*] --> submitted: 委托(目标+入参+scope)
    submitted --> working: 被委托方接受
    submitted --> rejected: 协商拒绝(能力/权限/成本)
    working --> input_required: 需要补充输入(HITL)
    working --> completed: 产出 Artifact
    working --> failed: 不可恢复错误
    working --> canceled: 委托方取消
    input_required --> working: 补充后继续
    input_required --> canceled: 超时未补
    completed --> [*]
    failed --> [*]
    canceled --> [*]
```

工程要点：① `input_required` 状态是 A2A 区别于普通 RPC 的关键——跨组织委托里被委托方也能发起 HITL（呼应 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流](../11-企业级架构主干/09-Human-in-the-Loop与审批流.md)）② 状态迁移必须幂等可重放（重复收到同一事件的 completed 不产生副作用）③ canceled 要保证**被委托方安全收尾**后才算终态（见 §6 失败与补偿）。

### 3.2 传输与消息结构（协议栈技术层）

A2A 的协议栈：**JSON-RPC 2.0 over HTTP(S)**（请求/响应）+ **SSE**（流式更新与任务事件推送）——与本项目 WebFlux SSE 技术栈天然对齐（呼应 [教程 05-SpringAI核心机制/08-SSE流式通信](../05-SpringAI核心机制/08-SSE流式通信.md)）。消息侧三类实体：

| 实体 | 角色 | Java 侧对应 |
|------|------|------------|
| Message | 一次交互的输入/输出（role + parts） | 自研 DTO（record）|
| Part | 消息载荷：TextPart / FilePart / DataPart（结构化 JSON） | sealed interface + record |
| Artifact | 任务产出物（任务完成后可回查，独立于消息流） | 持久化对象 + URI |

```java
// 概念代码：A2A 消息三实体的 Java 建模（官方 SDK 存在但本地未实证，先用自研 DTO 对齐线格式）
// 用 sealed 而非开放 interface：Part 的合法实现须在本工程内穷尽声明，下游 switch 做模式匹配时才能免 default 兜底
public sealed interface Part permits TextPart, FilePart, DataPart {}
public record TextPart(String text) implements Part {}
public record FilePart(String mimeType, URI uri) implements Part {}
public record DataPart(Map<String, Object> data) implements Part {}   // 结构化载荷
// AgentMessage 与 Artifact 必须分家：消息随会话流转、用完即弃，产物则要独立持久化、事后可回查可审计
public record AgentMessage(String role, List<Part> parts) {}
public record Artifact(String artifactId, String name, List<Part> parts) {}
```

**要点**：① Artifact 与 Message 分离——产物要可回查可审计，不混在一次性消息里（呼应 [教程 11-企业级架构主干/06-历史记录持久化与合规](../11-企业级架构主干/06-历史记录持久化与合规.md)）② SSE 事件即状态机的迁移事件（state + timestamp + taskId），客户端断线重连按 taskId 补拉（呼应 [教程 11-企业级架构主干/05-多页面流式响应与会话管理](../11-企业级架构主干/05-多页面流式响应与会话管理.md)）。

## 4. 协作安全（最关键的工程化）

普通 MCP 是"工具调用"，A2A 是"把一整件事委托出去"——**风险面更大**，必须三层安全：

### 4.1 身份互信（谁在请求）

跨组织协作不能用内部 Session，要用**可验证的身份**（如 SPIFFE/SVID 或 OIDC/JWT）——被委托方能验证"来者是谁、属于哪"（呼应 [12-安全与权限控制](../11-企业级架构主干/12-安全与权限控制.md)、[08-供应链安全网关](../../项目/08-Agent供应链安全网关/00-需求分析与架构设计.md)）。

### 4.2 最小授权（能给多少）

**委托不放大**：跨组织请求的权限 ⊆ 原始授权 + 显式 scope。即使用户授权给委托方，委托方也不能把它未获授权的能力转委托出去（呼应 [项目16网格的"委托不放大"](../../项目/16-企业级Agent服务网格/10-A2A互操作与策略市场.md)）。

```java
// 概念代码：委托权限校验（不放大）
Set<String> effPerms(PermissionToken userToken, AgentCard target) {
    Set<String> granted = userToken.permissions();                   // 原始授权
    Set<String> allowed = target.capabilities().stream()
        .filter(granted::contains)                                    // 只能委托"你有且对方提供的"
        .collect(Collectors.toSet());
    return allowed;   // 缺省：不放大
}
```

### 4.3 注入边界（协作不等于无边界）

对方返回的内容**不自动当指令**——把"跨信任域返回"当**数据**而非**代码/系统提示**（防对方 Prompt 注入反向攻击，呼应 [12-安全与权限控制](../11-企业级架构主干/12-安全与权限控制.md)、[附录08-Agent安全深度](../12-Agent安全深度/00-Prompt注入分类与案例.md)）。

## 5. A2A v1.0 协议骨架

前四节解决"协作契约怎么设计"；这一节落到 v1.0 的线格式——状态名、传输绑定、卡片字段、错误码、认证与 Java 落点。规范版本 1.0.0，以下字段与状态名均以官方规范 [A2A Specification](https://a2a-protocol.org/latest/specification/) 为准。

### 5.1 任务生命周期：八个业务状态、谁发起、何时退出

A2A 的 Task 是**服务端生成**的实体，客户端凭 `taskId` 轮询/订阅；`contextId` 把多轮任务串成同一上下文。v1.0 的 TaskState 有九个枚举值，带 `TASK_STATE_` 前缀（线格式按 proto 名序列化），其中 `UNSPECIFIED` 只是零值；八个业务状态如下：

| 状态 | 谁发起 | 何时进入 | 退出条件 / 终态 |
|---|---|---|---|
| `SUBMITTED` | 服务端（收到 SendMessage 后） | 任务已受理、尚未开跑 | 转 `WORKING`；或直接 `REJECTED` |
| `WORKING` | 服务端 | 开始执行 | 转 `COMPLETED` / `FAILED` / `CANCELED` / 中断态 |
| `INPUT_REQUIRED` | 服务端（被委托方） | 缺用户输入，需客户端补充 | 客户端发后续消息回 `WORKING`；或取消 |
| `AUTH_REQUIRED` | 服务端（被委托方） | 缺凭证/授权，需客户端补 | 授权完成回 `WORKING`；或取消 |
| `COMPLETED` | 服务端 | 产出 Artifact | 终态 |
| `FAILED` | 服务端 | 不可恢复错误 | 终态 |
| `CANCELED` | 客户端发起（CancelTask），服务端落状态 | 取消请求被接受 | 终态；服务端须完成安全收尾 |
| `REJECTED` | 服务端 | 创建时或执行途中决定不接 | 终态；可能在任务创建即拒 |

§3.1 的简化状态机已含 `rejected`；v1.0 再补 `AUTH_REQUIRED`（中断态，等凭证），并把 `REJECTED` 的语义固定为"被委托方决定不接"（创建时或执行途中均可）。工程判据：① 中断态（`INPUT_REQUIRED` / `AUTH_REQUIRED`）**不是失败**，不要触发告警或重试——它们是非终态，流可以保持打开等恢复；② 四个终态 `COMPLETED` / `FAILED` / `CANCELED` / `REJECTED` 不可再迁移，重复事件按 `taskId + state` 幂等丢弃；③ 取消是"请求"不是"命令"——`CancelTask` 可能返回 `TaskNotCancelableError`（任务已终态），收尾期间客户端应继续订阅。

**Message 与 Artifact 的关系**：Message 是交互单元（`messageId` / `role` / `parts` / `contextId` / `taskId`），Artifact 是任务产出，挂在 Task 上。规范明确 **Message 不应承载任务结果**——结果走 Artifact，消息只做发起、澄清、状态说明与多轮补充。这样"过程"与"交付物"才能分别审计、分别持久化。

**两种主动推送形态**：SSE 流式（`SendStreamingMessage` / `SubscribeToTask`，逐帧推 `TaskStatusUpdateEvent` / `TaskArtifactUpdateEvent`）与 WebHook 推送（`TaskPushNotificationConfig` 的 Create/Get/List/Delete 四操作）。流式要求事件**按产生顺序**送达、同一任务可多流广播、关一条流不影响任务；推送是 HTTP POST、至少一次投递、客户端必须 2xx 并幂等处理，服务端建议 10-30s 超时——所以推送适合"客户端能被动接收"的服务端集成，不适合手机等不可达端。

### 5.2 三种传输绑定：同一语义、三种线格式

§3.2 的 JSON-RPC + SSE 是 v1.0 的**默认绑定之一**，不是全部。v1.0 把"数据模型（Protocol Buffers 为唯一规范源）→ 抽象操作 → 协议绑定"分层；规范原文把核心官方绑定列为 `JSONRPC`、`GRPC`、`HTTP+JSON`（`protocolBinding` 是开放字符串，自定义绑定须以 URI 标识），三种标准绑定**必须功能等价**（同一操作集、同语义结果、同错误映射、同认证方案）；客户端从 AgentCard 的 `supportedInterfaces` 里挑一个，首项为优选，**不得拿一个绑定的 URL 自己拼另一个绑定的路径**。

| 绑定 | 操作形态 | 优势 | 代价 | 选型判据 |
|---|---|---|---|---|
| JSON-RPC over HTTP | `SendMessage` / `SendStreamingMessage` / `GetTask` / `CancelTask` / `SubscribeToTask` | 生态最广、调试直观、网关友好 | 每操作一根 RPC，类型靠 schema 约束 | 跨组织互操作、最先要通 |
| gRPC | 同名 RPC，proto 强类型，HTTP/2 多路复用 | 类型安全、流式原生、吞吐高 | 需 proto/HTTP2 基础设施，浏览器不直接 | 企业内部高频、长连接多路 |
| HTTP+JSON/REST | `POST /message:send`、`POST /message:stream`、`GET /tasks/{id}`、`POST /tasks/{id}:cancel` | curl 可调、REST 网关/审计成熟 | 路径与动词须按规范，别自创 | REST-first 组织、API 网关托管 |

无论哪种绑定，v1.0 客户端**每个请求都带 `A2A-Version: 1.0` 头**（不带时按 0.3 处理）；版本只取 `Major.Minor`，补丁号不参与协商。绑定间错误码有规范映射，例如 `TaskNotFoundError`：JSON-RPC `-32001` ↔ gRPC `NOT_FOUND` ↔ HTTP `404`——客户端可以共用一套错误处理逻辑。

### 5.3 AgentCard 的六块契约与 JWS 签名

v1.0 的卡片路径固定为 `/.well-known/agent-card.json`，内容是六块机器契约（字段以官方 schema 为准）：

| 模块 | v1.0 关键字段 | 工程判据 |
|---|---|---|
| 身份 | `name` / `description` / `version` / `provider` / `iconUrl` / `documentationUrl` | 版本是协商依据不是装饰；`provider` 用于追责 |
| 传输 | `supportedInterfaces[]`：`url` / `protocolBinding` / `protocolVersion` / `tenant` | 首项优选；`tenant` 用于单端点多租户路由 |
| 能力 | `capabilities`：`streaming` / `pushNotifications` / `extensions` / `extendedAgentCard` | 未声明的能力被调用应返回显式错误；扩展 `required=true` 时客户端必须声明支持 |
| 技能 | `skills[]`：`id` / `name` / `description` / `tags` / `examples` / `inputModes` / `outputModes` / `securityRequirements` | 能力匹配粒度到 skill；I/O 模式可按 skill 覆盖默认 |
| 安全 | `securitySchemes`（`apiKeySecurityScheme` / `httpAuthSecurityScheme` / `oauth2SecurityScheme` / `openIdConnectSecurityScheme` / `mtlsSecurityScheme` 五选一）+ `securityRequirements` | 对齐 OpenAPI 3.2；技能可加更严要求 |
| 签名 | `signatures[]`：`protected` / `signature` / `header` | JWS（RFC 7515），防卡片发布后被篡改 |

**JWS 验签四步**（规范 §8.4.2-8.4.3）：① 从 `signatures[]` 取至少一条，解 `protected` 得到 `alg` / `typ` / `kid`，按 `kid` + `jku` 取公钥（或可信密钥库）；② 去掉卡片中"与默认值相同"的字段、剔除 `signatures` 自身，按 RFC 8785 JCS 规范化；③ 用规范化字节验签，过期/吊销密钥不得使用；④ 多签名并存用于密钥轮换。要记住边界：**签名只证明"这张卡发布后没被改过"，不证明"这个 Agent 值得信"**——后者靠身份与授权（§5.5）。

### 5.4 错误语义：协议错误、任务失败、业务拒绝

| 档位 | 典型信号 | 任务是否存在 | 重试判据 | 处置 |
|---|---|---|---|---|
| 协议级错误 | 401/403、400/`-32602`、404/`TaskNotFoundError`、500/503、`VersionNotSupportedError` | 通常没有或不可见 | 仅 429/503/`UNAVAILABLE` 等瞬时错误可退避重试；4xx 先修请求或凭证 | 刷新凭证、修参数、降版本、换绑定 |
| 任务级失败 | `task.state=FAILED` | 存在，可查历史 | 仅当失败被分类为瞬时（下游超时/模型过载）才重试；用新 `messageId` + 同一业务幂等键 | 查任务详情，按失败原因补偿 |
| 业务拒绝 | `task.state=REJECTED`，或 `COMPLETED` 的 Artifact 里带业务拒绝结论 | 存在 | **不对同一 Agent 原样重试**；先重新协商/换路由/转人工 | 记录拒绝原因，反馈给委托方用户 |
| 中断（不是错误） | `INPUT_REQUIRED` / `AUTH_REQUIRED` | 存在 | 不重试；补输入或补授权 | 恢复后继续 |

A2A 特有错误共九个，客户端应**按错误名分派而不是按 HTTP 状态码猜**。代表性映射：`TaskNotFoundError` → `-32001` / `NOT_FOUND` / 404；`TaskNotCancelableError` → `-32002` / `FAILED_PRECONDITION` / 400；`ContentTypeNotSupportedError` → `-32005` / `INVALID_ARGUMENT` / 400；`VersionNotSupportedError` → `-32009` / `FAILED_PRECONDITION` / 400。另五个是 `PushNotificationNotSupportedError`、`UnsupportedOperationError`、`InvalidAgentResponseError`、`ExtendedAgentCardNotConfiguredError`、`ExtensionSupportRequiredError`——完整表见规范 §5.4。

### 5.5 身份与授权：三形态与委托链

| 形态 | 证明谁 | 凭证形态 | 轮换 | 适用 | 典型失败 |
|---|---|---|---|---|---|
| OAuth2 / OIDC | Agent 或终端用户 | JWT access token | 短时效 + refresh | 跨组织用户委托、需要 scope 收敛 | scope 放大、audience 配错 |
| mTLS | 工作负载身份 | X.509 / SPIFFE SVID | 短时效证书自动轮换 | 内部服务网格、高保证链路 | 只有服务身份，没有用户上下文 |
| API Key | 共享密钥持有者 | 静态字符串 | 手工轮换 | 伙伴 MVP、低风险内部 | 无法定位到终端用户、泄露后难止血 |

**委托链怎么表达**：A2A 只规定"认证要求怎么发现、凭证怎么随请求带"——客户端从卡片 `securitySchemes` 看到要求，凭证 out-of-band 获取后随每个请求携带；**授权策略由服务端实现**（规范 §7.5 明确 authorization logic is implementation-specific）。链语义用 OAuth2 Token Exchange（RFC 8693）+ `act` 声明承载，机制见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth §3](../12-Agent安全深度/05-Agent机器身份与OAuth.md)；用户身份从企业 IdP 到 Agent 的传导见 [教程 12-Agent安全深度/06-用户身份联邦与企业权限传导 §5](../12-Agent安全深度/06-用户身份联邦与企业权限传导.md)。A2A 自己的钩子是 `TASK_STATE_AUTH_REQUIRED`：被委托方缺授权时把任务挂起，客户端补授权后继续；如果客户端本身也是 Agent，它可以把"自己的任务"同样置为 `AUTH_REQUIRED`，形成任务级授权链（规范 §7.6.2）。三条纪律：凭证不进 Prompt（12/05 §5.1）、委托不放大（§4.2）、`AUTH_REQUIRED` 本身不等于任何具体操作的授权（规范 §7.6.4）。

### 5.6 与 MCP 的边界：横向委托 vs 纵向能力

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    U["用户请求"] --> A["协调 Agent"]
    A -->|"A2A Task<br/>有状态 / 可取消"| B["财务 Agent"]
    A -->|"A2A Task"| C["合规 Agent"]
    B -->|"MCP Tool Call"| M1["MCP Server<br/>数据库"]
    C -->|"MCP Tool Call"| M2["MCP Server<br/>文件系统"]
    C -->|"MCP Tool Call"| M3["MCP Server<br/>工单系统"]
```

一张图看两层边界：**横向**是 Agent 之间的委托——协调 Agent 用 A2A Task 把有状态、可取消的子任务（查账、合规审查）派给财务/合规 Agent；**纵向**是 Agent 与工具的连接——各 Agent 用 MCP Tool Call 调数据库、文件系统、工单系统这些无状态能力。A2A 管"Agent 找 Agent 干活"，MCP 管"Agent 找工具干活"——两协议各管一层，不互相取代。

一句话判据：**对方要不要自己决定怎么做、并对结果负责——要，用 A2A；只是本 Agent 的一个确定性动作，用 MCP。** 落到工程信号上：需要任务状态机、跨组织身份、长任务取消与审计，是 A2A 的地盘；需要列工具、传 schema、同步拿结果，是 MCP 的地盘。

### 5.7 Java 侧落地：a2a-java 模块与 Spring Boot 骨架

官方 Java SDK 已存在（[a2aproject/a2a-java](https://github.com/a2aproject/a2a-java)），Maven 坐标族为 `org.a2aproject.sdk:a2a-java-sdk-*`；模块族与接入位置如下（模块名取自官方仓库 `pom.xml`；**本地 Maven 仓库无 jar，类签名未实证**，引入后先 javap 再落码）：

| 模块族 | 职责 | 接入位置 |
|---|---|---|
| `a2a-java-sdk-spec` / `-spec-grpc` | 数据模型与 gRPC proto | DTO/枚举来源，别手抄字段 |
| `a2a-java-sdk-client` + `-client-transport-{jsonrpc,grpc,rest}` | 客户端与三种绑定 | 委托方 Agent 的出站层 |
| `a2a-java-sdk-server-common` + `-transport-{jsonrpc,grpc,rest}` | 服务端骨架与绑定 | 被委托方 Agent 的入站层 |
| `a2a-java-sdk-reference-{jsonrpc,rest,grpc}` | 参考实现（Quarkus） | 学习/对照；Spring 侧需自接 |
| `a2a-java-sdk-opentelemetry` / extras | 观测、JPA 任务存储、Kafka 复制队列 | 生产态可插 |

```java
// 概念代码：A2A v1.0 服务端骨架（a2a-java 本地无 jar，线格式先用 Map；落码前 javap 实证）
@RestController
public class A2aServerController {
    private final A2aTaskService taskService;   // 自研端口：状态机 + 幂等表 + 持久化
    public A2aServerController(A2aTaskService taskService) { this.taskService = taskService; }
    // 发现端点：v1.0 固定路径；最小示意省略了 capabilities/securitySchemes/signatures，生产必须补齐
    @GetMapping("/.well-known/agent-card.json")
    public Mono<Map<String, Object>> agentCard() {
        // 首项即优选绑定；客户端不得拿这个 URL 拼另一种绑定的路径
        // capabilities 是必填项（streaming/pushNotifications），最小示例从略，生产必须声明
        return Mono.just(Map.of("name", "finance-report-agent", "version", "1.0.0",
                "supportedInterfaces", List.of(Map.of("url", "https://finance.example.com/a2a",
                        "protocolBinding", "JSONRPC", "protocolVersion", "1.0"))));
    }
    // 委托入口：REST 绑定的 message:send；messageId 是幂等线索，重发不应重复执行
    @PostMapping(path = "/message:send", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> sendMessage(@RequestBody Map<String, Object> request) {
        // 立即返回 working，客户端随后轮询/订阅；长任务不能靠一条 HTTP 连接硬等
        return taskService.accept(request).map(t -> Map.of("id", t.id(), "state", t.state()));
    }
}
```

```java
// 概念代码：客户端只挑自己实现的绑定；v1.0 起每个请求都带版本头
WebClient client = WebClient.builder().baseUrl("https://finance.example.com/a2a").build();
client.post().uri("/message:send").header("A2A-Version", "1.0")   // 不带时服务端按 0.3 处理
      .bodyValue(request).retrieve().bodyToMono(Map.class);       // 接入 SDK 后换成真实 Task 类型
```

## 6. 失败与补偿

协作必然跨网络/跨系统，失败要可补偿：

| 失败 | 处理 |
|------|------|
| 协商拒绝 | 委托方降级（换 Agent / 换模式 / 人工） |
| 执行超时 | 超时后查询任务状态（协议应支持"异步长任务"） |
| 结果校验失败 | 拒绝结果 + 审计，不静默采用 |
| 委托方取消 | 被委托方安全收尾（呼应 [24-长任务工作流引擎](../../项目/24-企业级长任务工作流引擎/10-预算可视化与HITL暂停恢复.md)） |

**要点**：协作协议要支持**异步、可查询、可取消**的任务语义（长任务委托），而非同步 RPC（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复](../15-架构师进阶/14-长任务持久化与中断恢复.md)）。

## 7. 适用场景与不适用场景

### 适用场景 ✅
- 跨团队/跨组织异构 Agent 协作，需**能力协商 + 身份互信 + 最小授权**。
- 需要 Agent 可发现（注册表 + AgentCard）、可委托长任务、可审计协作的生态。

### 不适用场景 ❌
- 同一应用内多 Agent 编排（[教程 00-Agent基础与核心/09-多Agent协作](../00-Agent基础与核心/09-多Agent协作.md) 即可，无需协议开销）。
- 固定、可信、同信任域的协作——用内部 RPC 更简单安全。
- 协作方完全不可信/无身份体系——先建身份基座，再谈互操作。


## 总结

Agent 间协作协议工程化，是把"Agent 能对话"从**概念**变成**可信可控的互操作**。本章建立六根支柱：

1. **能力发现**：AgentCard 协商（能力/身份/约束的机器契约），不硬编码对方。
2. **任务委托**：委托-协商-执行-结果，支持异步长任务与取消。
3. **协作安全三层**：身份互信 + 最小授权（委托不放大）+ 注入边界（跨域返回当数据不当指令）。
4. **失败补偿**：协商拒绝/超时/结果校验失败/取消，可降级可审计。
5. **v1.0 协议骨架**：任务状态机（八个业务状态 + 协议零值）、三种等价传输绑定、AgentCard 六块契约与 JWS 验签、三层错误语义、三形态身份与委托链、MCP 横向/纵向边界、a2a-java 模块落点。
6. **铁律**：A2A 为开放协议；官方 Java SDK（a2a-java）已存在但本地无 jar，落码前先 javap 实证——适配层暂标概念代码；基座用已验证的 MCP 2.0 SDK + WebFlux + 自研协议层。

### 合上书自测

1. 多 Agent 编排（同应用内）与 Agent 间协作协议（跨信任域）的分界线是什么？同一应用内套 A2A 协议为什么算过度设计？
2. 任务状态机里 `input_required` 状态为什么是 A2A 区别于普通 RPC 的关键？它把 HITL 的发起权给了谁？状态迁移为什么必须幂等可重放？
3. "委托不放大"的判据是什么？`effPerms` 的交集语义（原始授权 ∩ 对方 capabilities）保证了什么——用户授权给委托方的能力能直接转委托吗？
4. Artifact 与 Message 为什么必须分家建模？跨组织协作返回的内容为什么"当数据不当指令"？
5. 协商拒绝/执行超时/结果校验失败三类失败各自的补偿动作是什么？协作协议为什么要"异步、可查询、可取消"而非同步 RPC？
6. v1.0 的三种传输绑定为什么必须"功能等价"？`supportedInterfaces` 首项、`protocolBinding`、`A2A-Version` 三个字段在客户端选路时各起什么作用？
7. 协议级错误、任务级 `FAILED`、业务 `REJECTED` 三档的重试判据分别是什么？为什么"看到 500 就重发同一条消息"在任务级失败上可能造成重复执行？
8. AgentCard 的 JWS 签名证明了什么、没证明什么？验签时为什么要先剔除 `signatures` 和默认值字段再做 RFC 8785 规范化？

> **实操建议**：先做"AgentCard 注册 + 能力发现 + 最小授权委托"，跑通同组织两 Agent 协作；再扩身份互信与跨组织。落地完整企业平台 → [项目27-企业级Agent协作平台](../../项目/27-企业级Agent协作平台/00-需求分析与架构设计.md)。
