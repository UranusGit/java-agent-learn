# 项目 05：对话机器人平台 — 02-LLM 网关独立

> **定位**：第一次拆分红利兑现——给全平台立一个**统一的模型出入口**（**LLM 网关**：全部大模型调用必经的收口点），把 LLM 调用从单体中剥离为独立的**网关模块**：统一**计量**（每次调用记账，能按助手线对账）、**密钥收口**（供应商 API Key 只活在网关一处）、**模型路由**（换助手线 = 换供应商模型）。这是三座烟囱合并后的第一次架构红利兑现。**网关代码完整可手写**。
>
> **学习态 vs 生产态**（对照 [00-需求分析与架构设计 §3.1]）：生产态中网关是独立进程（独立 Spring Boot 应用 + 独立端口）；本篇学习态把它落为 `demo.demo05.gateway` 包（`controller/` 薄壳 + `service/` 编排主类 + `auth/`/`route/`/`metrics/` 角色功能目录）——**同一进程内的逻辑网关**，业务侧通过「同进程自环」（OpenAI 客户端 base-url 指向本应用自己的 `http://localhost:8081/demo05/gateway`）完成收口。凭证验签、签发、模型路由、流式透传、usage 窥探计量等网关核心逻辑**一行不少**；拆分为独立进程时只需把 base-url 的主机端口改为网关进程（路径前缀不变），业务代码零变更（迁移清单见 §5）——这正是本篇要让你亲手验证的"拆分缝"。
>
> **本篇组织 = 步骤流**：7 步 8 验，专注约 30 分钟。每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出）。**抄完一步、跑一步、看到效果，再进下一步**。验签（步骤 3）、签发（步骤 4）、计量（步骤 6）、路由（步骤 7）只在各自的步骤出现——连最小透传版 Service 里也绝不提前写它们。动笔前建议先读 §1.1 的收口推演——7 个步骤里的每个类，都在那段推演里有自己的岗位。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §LLM 网关]、[教程 04-企业级架构主干/07-成本治理与Token计量 §指标体系]、[教程 04-企业级架构主干/12-模型路由与降级]、[教程 04-企业级架构主干/02-全链路可观测性 §gen_ai 语义约定]」


## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 所有 LLM 调用必须经过网关；每次调用可归因（助手线/用户/会话）；密钥三个月轮换；按助手线配置不同模型与预算 |
| **影响了哪些模块** | 新增 `demo.demo05.gateway` 网关包（学习态；生产态为独立 `llm-gateway` 服务）；`platform` 包的 OpenAI 客户端（`platform/common/config/ChatConfig` 装配的 ChatClient Bean）从"直连供应商"改为"经网关"（步骤 5 只改 yaml） |
| **架构如何演进** | 单体直连 → 网关收口：`platform → gateway → 供应商`；网关统一鉴权/计量/路由 |
| **上一版痛点是什么** | **月底账单送到，说不清“旅游助手花了多少”**（成本黑箱：账单无法按助手线拆分）；供应商 API Key 直连业务进程、写死在配置里（密钥散乱）；模型想换换不动（供应商锁定）；一处出错全体陪绑（单进程故障域混合） |

四问的账算下来，落在动手的人身上是个好消息：由于走 OpenAI 兼容协议，这一步业务侧**零代码变更**（只改 base-url 配置）——这正是当初选择 OpenAI 兼容路线的远见（ADR-005）。

### 1.1 一次收口改造：全平台的模型调用，从此只走网关（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一段推演——后面 7 个步骤里的每个类，都能在这段推演里找到自己的岗位。读完这段推演，本篇'到底是做什么的'也就清楚了：**给全平台立一个统一的模型出入口，把直连业务进程的对外模型调用，收口成一处。**

v1 合练刚收官（01 篇末），第一张账单就让你皱了眉：三条助手线调用外部模型时，**供应商 API Key** 直连业务进程、写死在配置里，谁都能翻；每条线调了多少次、花了多少 token，**没处记账**（LLM 调用零计量，账单无法按助手线拆分）；供应商还写死在业务代码里，想换一家得挨个改业务代码（供应商锁定）。01 篇末报的五条症状，全部指向同一个还没建的建筑——**LLM 网关**。

v2 的做法：**网关独立成包**——挂牌当天，业务侧的供应商 API Key 上缴收口，这就是本篇标题里说的那次“收口”。从那天起，平台立一条新规矩：**发给外部模型的每一次调用，必须先送进网关，由网关统一转发。** 网关四个岗位，外加一条运行规矩，各司一职——

- **门禁验签**：业务侧不再揣供应商 Key，只持网关**凭证端点**签发的**短期 JWT 凭证**（15 分钟过期的标准 JWT，身份写在 `sub` 声明里）。进网关先验签：结构不像 JWT、签名是编的、签发方不对、证已过期——一律拒之门外。
- **凭证签发**：业务侧凭**长期密钥**换短期凭证，一处签发、随时可换新证。从此**供应商 Key 只活在网关的内存里**，出网调用模型的最后一瞬才由网关亲手装上——业务代码里翻遍每个配置，也找不出一份。
- **路由台**：通用助手走 DeepSeek（性价比）、读书助手走 GPT（质量优先）、旅游助手走本地 ollama（高频查询零边际成本）——路由台查**路由表**决定这次调用发给谁，顺手把请求里的模型名改写成对方听得懂的名字。“给旅游线换便宜模型”从“改三处业务代码”变成“路由表改一行”。
- **记账台**：每次调用登记一笔——谁的调用（助手线归因）、问了几句、答了多少字（prompt/completion token）。月底账单按助手线一翻，一目了然。
- **同进程自环**：网关暂时和业务同住一个应用（学习态同一个 Spring Boot 进程），但业务调用照走**真 HTTP**——打到 `localhost:8081` 本应用的网关端点。这条自环就是**拆分缝**：将来网关搬出去独立部署，调用格式一字不改，改的只是地址（URL 的主机端口）。

**核心转念：网关同院，调用异门——今天绕的一跳，就是明天拆分时省下的全部。** 直觉说：网关和业务侧同住一个进程，方法调用一步到位，何必绕一圈 HTTP 自环、平白多一跳 loopback？直觉在这翻车，是因为它只算今天的延迟账：方法调用一旦成立，验签、透传、计量的每一段代码都会长成“只有同进程才成立”的形状，将来搬网关时全要返工；而自环 HTTP 从第一行代码起就是拆分后的真实形态——搬出去那天，Java 一行不动，换个地址就完事。

**类比到此为止**：这里的“绕一圈”是真 HTTP——自环走一圈 loopback 网卡有真实的协议栈开销，但换来的是透传、验签、计量的每一行代码与生产态**逐字节相同**。另外，记账挡不住“模型时灵时不灵”——这家模型病了换一家再问（健康检查与降级）是 08 篇容灾的活，本篇先把路由表的位置留好。

| 岗位 | 真实组件（上岗步骤） | 一句话职责 |
|---|---|---|
| 网关本尊 | `gateway` 包（步骤 2 起逐类建成） | 全平台对外部模型的统一收口点 |
| 透传端点 | `LlmGatewayController`（步骤 2） | 全平台唯一的模型调用进出口（透传端点） |
| 编排主类 | `LlmGatewayService`（步骤 2 骨架） | 编排主链：验签→路由→计量→转发 |
| 门禁验签 | `CredentialVerifier`（步骤 3） | JWT 验签（格式/签名/签发方/过期），从 `sub` 声明还原助手线身份 |
| 凭证签发 | `CredentialIssuer` + `CredentialController`（步骤 4） | 长期密钥换 15 分钟短期 JWT 凭证 |
| 密钥保险柜 | 网关内存中的供应商 Key（步骤 4 收口） | Key 只在出网转发的一瞬装上 |
| 记账台 | `GatewayContext` + `UsageMeter`（步骤 6a/6b） | 逐次归因，流式尾包记 token 账 |
| 路由台 | `ModelRouter` + `ModelRoute`（步骤 7） | 按助手线选模型、改写模型名 |
| 指标看板 | Actuator 指标端点（步骤 1） | 计了量要看得见：按助手线可查 |
| 同进程自环 | OpenAI 兼容 HTTP + 自环 base-url（步骤 5） | 调用格式，今天与拆分后一字不改 |
| 外部模型 | DeepSeek / OpenAI / ollama（步骤 7 路由可达） | 按 token 计费——v2 起账记在网关 |

```mermaid
flowchart LR
    subgraph CAMP["业务侧（platform 包·同一应用内）"]
        direction TB
        BIZ["业务侧（platform 包）<br/>持短期凭证发起调用"]
        WINDOW["凭证签发 CredentialIssuer/Controller<br/>长期密钥换 15 分钟短期凭证"]
    end
    subgraph HQ["LLM 网关（gateway 包·学习态同进程）"]
        direction TB
        DOOR["透传端点 LlmGatewayController<br/>全平台唯一调用进出口"]
        RUNNER["编排主类 LlmGatewayService<br/>编排：验签→路由→计量→转发"]
        SENTRY["门禁验签 CredentialVerifier<br/>验凭证+还原助手线"]
        TRANS["路由台 ModelRouter<br/>按助手线选模型"]
        METER["记账台 GatewayContext/UsageMeter<br/>逐次归因记 token 账"]
    end
    ALLY["外部模型（DeepSeek/OpenAI/ollama）<br/>按 token 计费"]
    LEDGER["指标看板 Actuator 指标端点<br/>计了量看得见，按线可查"]
    BIZ -.->|"⓪ 长期密钥换短期凭证"| WINDOW
    BIZ -->|"① 发起调用：请求+凭证"| DOOR
    DOOR -->|"② 转交编排主类"| RUNNER
    RUNNER -->|"③ 先验凭证"| SENTRY
    RUNNER -->|"④ 查路由表定模型"| TRANS
    RUNNER -->|"⑤ 边转发边记账"| METER
    METER -.->|"⑥ 账目入看板"| LEDGER
    RUNNER -->|"⑦ 装供应商 Key 出网调模型"| ALLY
    classDef biz fill:#e8eef7
    classDef gw fill:#e9f2e4
    classDef out fill:#f7f0e4
    class BIZ,WINDOW biz
    class DOOR,RUNNER,SENTRY,TRANS,METER gw
    class ALLY,LEDGER out
```

这张图就是本篇的数据流旅程，也是 7 个步骤的施工图：步骤 1 先立指标看板（计量要先看得见），步骤 2 透传端点与编排主类开门（先把请求原样递出去），步骤 3 门禁验签上岗（验凭证），步骤 4 凭证签发开张、供应商 Key 入柜（收口完成），步骤 5 业务侧改道走网关（自环接通），步骤 6a/6b 记账台逐笔记账，步骤 7 路由台开张（换线 = 换模型）。**本篇的任务：把这张图上的每一条线，变成你盘上跑得通的代码。**

**一问自查**：网关与业务侧同住一个进程，调用为什么还要绕一圈 HTTP，而不是直接方法调用？（答“图快”→ 回看本节核心转念与 §2：今天绕的一跳，就是明天拆分时省下的全部）

### 1.2 本篇接口与数据流转全景（动手前先扫一眼）

§1.1 那段推演讲的是"网关这个建筑里谁站哪个岗"。这一节几组图讲的是动手前你最想先知道的几件事：**对外的接口长什么样**（图 ① 接口时序）、**数据在业务侧与网关之间怎么流转、每一跳传的是什么**（图 ② 数据流转因果）、**一条 curl 从 controller 进去、一个个方法进去什么出来什么、哪些代码要你自己写**（图 ③ 全流程数据图——自环那一跳的两侧落在同一张图上）。写到哪一步都可以回来对一眼。

**图 ① 接口时序图**——谁在什么顺序跟谁说话，每个接口的入参出参是什么：

```mermaid
sequenceDiagram
    autonumber
    actor U as 调用方／运维
    participant CC as ChatController
    participant S as ChatService
    participant G as ChatClient
    participant W as LlmGatewayController
    participant V as LlmGatewayService
    participant CV as CredentialVerifier
    participant L as 上游模型 DeepSeek
    participant A as Actuator

    Note over U,A: 阶段 ① 启动装配：WebClient／路由表／指标端点（一次性）
    U->>W: 阶段 ② 换凭证 POST /demo05/gateway/credentials
    Note over W: CredentialIssuer.issue() 签 15 分钟短期 JWT 凭证
    W-->>U: Credential(value, expiresAt)
    U->>CC: 阶段 ③ 对话 POST /demo05/chat
    CC->>S: chat(request)
    S->>G: prompt().system().toolCallbacks().user().stream()
    Note over G,W: base-url 自环 → loopback HTTP
    G->>W: POST /demo05/gateway/chat/completions
    W->>V: proxy(authorization, requestedModel, body)
    V->>CV: verify(credential)
    CV-->>V: JWT 验签 → sub 声明还原助手线（失败 → 401）
    Note over V: ModelRouter.resolve() 定模型；rewriteModel() 改写请求体
    V->>L: POST {endpoint}（末端装供应商 Key）
    L-->>V: SSE 帧（含 usage 尾包）
    Note over V: UsageMeter.wrap() 边转发边记账
    V-->>W: 流式响应
    W-->>G: SSE 帧
    G-->>S: Flux 增量文本
    S-->>CC: TokenDelta / Done
    CC-->>U: SSE 帧
    U->>A: 阶段 ④ 查账 GET /actuator/metrics/{name}
    A-->>U: 按 assistant_line 归因的量
```

三段读法：

- **阶段 ①②④ 是"网关之外"的三次交互**：换凭证（业务侧拿长期密钥换 15 分钟短期凭证）、查账（按助手线标签读指标）。它们与对话主链路互不依赖，所以网关一上线就能单独验收——步骤 1 的 actuator、步骤 4 的凭证端点，各自有独立的 curl。
- **阶段 ③ 是本篇的主链，也是 7 个步骤要建的东西**：调用方 → `ChatController` → `ChatService` → `ChatClient`（base-url 已指向本应用网关）→ **loopback HTTP** → `LlmGatewayController` → `LlmGatewayService` → 验签 → 路由 → 转发上游 → 记账 → 逐帧回流。中间那跳 `G→W` 是同进程自环：它在物理上是本应用自己，在形态上却是完整的网关调用。
- **只有两处真正出网**：`V→L`（网关装供应商 Key 调上游）与 `G→W` 之外的都不出网。业务侧从头到尾不接触供应商 Key —— 这正是本篇"收口"的字面意思。

本篇对外暴露的端点有四个，外加一个出站调用与一个运维出口：

| # | 接口 | 方向 | 入参 | 出参 | 作用 |
|---|---|---|---|---|---|
| ① | `POST /demo05/gateway/credentials` | 对外 | `IssueRequest`：`assistantLine` + `longTermKey` | `Credential(value, expiresAt)`，`value` 是 HS256 签名的 JWT，15 分钟有效 | 长期密钥换短期凭证 |
| ② | `POST /demo05/gateway/chat/completions` | 对外 | `Authorization: Bearer <短期凭证>` + OpenAI 兼容请求体 | SSE 帧（透传上游，含 usage 尾包） | 全平台唯一的模型调用进出口 |
| ③ | `POST /demo05/chat` | 对外 | 01 篇的四字段请求体（`assistantLine`/`message`/`sessionId`/`enabledTools`） | SSE 帧（`TokenDelta` 逐段 + 收尾 `Done`） | 业务侧对话入口（本迭代起经网关自环出网） |
| ④ | `POST {endpoint}/chat/completions` | 出站 | 改写后的请求体（模型名已按路由表改写，末端装供应商 Key） | SSE 帧（含 usage 尾包） | 网关向上游供应商请教 |
| ⑤ | `GET /actuator/metrics/{name}` | 运维 | 指标名 + `tag=assistant_line:<线名>` | 计数 / token 用量 | 计量的可观察出口 |

**图 ② 数据流转因果图** —— 时序图答"谁跟谁说话"，这张答"**数据在业务侧与网关之间怎么流转**"。读法只两条：**一个节点就是一次调用**（服务名 · 方法名(入参) → 返回值），**一根箭头就是一次交接**（`·` 前是发出去的数据、`·` 后是回来的数据）。绿框是整个应用（学习态），黄框是 `gateway` 包——生产态它整包搬进独立进程，框内代码一字不改。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"wrappingWidth": 320, "nodeSpacing": 12, "rankSpacing": 18}}}%%
flowchart TB
    U["调用方（curl / 前端）"]
    LLM["DeepSeek（OpenAI 兼容）<br/>POST /v1/chat/completions<br/>→ SSE 帧（含 usage 尾包）"]

    Q1["痛点一·账单说不清哪条线"]
    Q2["痛点二·供应商 Key 散在业务里"]
    Q3["痛点三·模型换不动"]
    Q4["痛点四·故障域混合"]
    U ~~~ Q1 ~~~ Q2 ~~~ Q3 ~~~ Q4

    subgraph ZONE["单应用 demo.demo05 · 端口 8081（学习态：网关与业务同进程）"]
        direction TB
        CC["ChatController<br/>chat(@RequestBody ChatRequest)<br/>→ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"]
        S["ChatService<br/>chat(assistantLine, message, sessionId, enabledTools)<br/>→ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"]
        G["ChatClient<br/>prompt().system().toolCallbacks().user().stream()<br/>→ Flux⟨String⟩"]
        CIC["CredentialController<br/>POST /demo05/gateway/credentials<br/>→ Credential"]
        CI["CredentialIssuer<br/>issue(assistantLine, longTermKey)<br/>→ Mono⟨Credential（JWT）⟩"]
        ACT["Actuator<br/>GET /actuator/metrics/{name}<br/>→ 按 assistant_line 标签的量"]
        subgraph GW["gateway 包（生产态：独立 llm-gateway 进程）"]
            direction TB
            GWC["LlmGatewayController<br/>chat(Authorization, body)<br/>→ Mono⟨ResponseEntity⟨Flux⟨DataBuffer⟩⟩⟩<br/>unauthorized(SecurityException) → ResponseEntity⟨GatewayError⟩"]
            GWS["LlmGatewayService<br/>proxy(authorization, requestedModel, body)<br/>→ Mono⟨ResponseEntity⟨Flux⟨DataBuffer⟩⟩⟩"]
            CV["CredentialVerifier<br/>verify(credential) → Mono⟨String⟩<br/>（JWT 验签 · 还原 sub）"]
            GC["GatewayContext<br/>from(authorization, requestedModel)"]
            MR["ModelRouter<br/>resolve(assistantLine, requestedModel) → ModelRoute"]
            UM["UsageMeter<br/>wrap(Flux⟨DataBuffer⟩, ctx) → Flux⟨DataBuffer⟩"]
        end
    end

    NEXT["下一步：03 控制面（路由表下发与策略治理）"]

    S <-->|"③ prompt().system().toolCallbacks().user().stream() · Flux⟨String⟩"| G
    G <-->|"④ POST /demo05/gateway/chat/completions（自环 HTTP）· SSE 帧"| GWC
    GWC <-->|"⑤ chat(Authorization, body) · 流式响应"| GWS
    GWS -. "⑥ 凭证 → 助手线身份" .-> CV
    GWS -. "⑫ 归因标签载体" .-> GC
    GWS -. "⑦ 路由决策 → ModelRoute" .-> MR
    GWS <-->|"⑧ 逐次记账后的流"| UM
    GWS <-->|"⑨ 转发（末端装供应商 Key）· SSE 帧"| LLM
    CIC <-->|"⑩ 长期密钥换短期凭证 · Credential"| CI
    CI -. "⑪ 共用 CredentialSecret（HS256 密钥）" .-> CV
    UM -. "⑬ 记账（gateway.llm.requests / gen_ai.client.token.usage）" .-> ACT
    CC <-->|"② chat(@RequestBody ChatRequest) · Flux⟨SSE⟨AgentEvent⟩⟩"| S
    U <-->|"① POST /demo05/chat · SSE 帧"| CC
    Q1 -. "逼出：逐次归因记账" .-> UM
    Q2 -. "逼出：凭证签发 + 密钥收口" .-> CI
    Q3 -. "逼出：路由表" .-> MR
    Q4 -. "⑧ 篇容灾承接" .-> NEXT
    ACT -. "收官" .-> NEXT

    style ZONE fill:#f7f9f4
    style GW fill:#fdf6e8
    style Q1 fill:#f5e8e8
    style Q2 fill:#f5e8e8
    style Q3 fill:#f5e8e8
    style Q4 fill:#f5e8e8
    style NEXT fill:#eef3fb
    CV ~~~ GC ~~~ MR

```
读这张图抓四处：

- **两条跨进程线**：`G → W` 是自环 HTTP（业务侧出网前必经的一跳，带短期凭证），`V → L` 是真出网（末端才装供应商 Key）。**供应商 Key 只出现在第二条线上**，这是"密钥收口"的可视证据。
- **网关内部的四次协作**：`LlmGatewayService` 依次问四家——`CredentialVerifier`（验签还原助手线）、`ModelRouter`（定模型）、`UsageMeter`（挂计量算子）、以及出网转发。四者都是被主链推着用到的，节点里写着各自的签名。
- **两处一次性产物**：启动装配（WebClient / 路由表 / 指标端点）与凭证签发（`CredentialIssuer` 用 `CredentialSecret` 里的密钥签 JWT，与验签器同源）——虚线，运行期不在对话主链上。
- **痛点 → 组件的因果**：左侧四个粉框是 v1 报的四处疼，各自逼出网关的一个岗位（账单说不清 → 记账台、Key 散落 → 凭证签发与收口、模型换不动 → 路由台、故障域混合 → 留给 08 篇容灾）。

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"组件与组件怎么连"（那是一张**结构图**，含装配期与痛点因果）。这张答最实操的一件：**拿一条 curl 从 `ChatController` 进去，一个个方法走下来——每个方法进去什么、出来什么，全用同一次请求的真实值**。样例就是步骤 5 验证那一条（签一张 travel 线凭证打业务端点、经网关自环出网——**穿过网关的一轮最完整**）。全图分两段：**上段装配期**（容器启动时一次性跑完，之后只读）与**下段运行期**（这条 curl 的一次完整旅程）。

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、终端出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现**（类体 / 方法体 / 配置）· **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行，是容器 / 框架替你做掉的事）。**底色与图 ① ② 同一套**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部与终端 · 浅灰大框 = 装配期（启动时一次性，运行期只读）。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
        MCFG["✍ ChatConfig.memory()<br/>@Bean → ChatMemory（窗口 20 条）"]
        MTC["🔌 MethodToolCallbackProvider<br/>扫 @Tool 方法 → ToolCallback"]
        TCFG["✍ TrAssistantConfig.travelLine()<br/>@Bean → AssistantLine"]
        AL["AssistantLine（record 契约）<br/>lineId · systemPrompt · List⟨ToolCallback⟩"]
        TRSC["✍ ToolRegistryService(List⟨AssistantLine⟩)<br/>构造器收成 lines 表"]
        WCC["🔌 WebClient<br/>webClientBuilder.build()"]
        MRC["✍ ModelRouter<br/>路由表 general / reading / travel"]
        CVC["✍ CredentialSecret · CredentialVerifier · CredentialIssuer<br/>共享 HS256 密钥 · 签 15 分钟 JWT · 验签还原 sub"]
        UMC["✍ UsageMeter(MeterRegistry, ObjectMapper)"]
        CCFG ~~~ MCFG ~~~ MTC ~~~ TCFG ~~~ TRSC
        WCC ~~~ MRC ~~~ CVC ~~~ UMC
        TCFG -. "产出的线卡" .-> AL
        AL -. "入盒" .-> TRSC
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot;<br/>-d '#123;assistantLine: travel,<br/>　　message: 用一句话介绍你自己,<br/>　　sessionId: s-gw, enabledTools: [] #125;'"])

    C1["① ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 四字段）<br/>assistantLine · message<br/>· sessionId · List⟨String⟩ enabledTools"]
    C2["② ✍ ChatService<br/>chat(assistantLine, message,<br/>sessionId, enabledTools)"]
    C3["③ ✍ ToolRegistryService<br/>resolveSystemPrompt(lineId)"]
    C4["④ ✍ ToolRegistryService<br/>resolveTools(lineId, enabledTools)"]
    C5["⑤ ✍ MemoryUtils<br/>getSessionKey(assistantLine, sessionId)"]
    C6["⑥ 🔌 MessageChatMemoryAdvisor<br/>按会话键读历史 → List⟨Message⟩"]
    C7["⑦ 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆 + 会话键)<br/>.system(人设)<br/>.user(话)<br/>.stream()<br/>.content()"]
    GW1["⑧ ✍ LlmGatewayController<br/>chat(@RequestHeader Authorization,<br/>@RequestBody Mono⟨String⟩)<br/>薄壳：只做搬运"]
    GW2["⑨ ✍ LlmGatewayService<br/>proxy(authorization, requestedModel, body)<br/>内部先 GatewayContext.from(...)"]
    CV["⑩ ✍ CredentialVerifier<br/>verify(credential) → Mono⟨String⟩<br/>（JWT 验签 · 还原 sub）"]
    MR["⑪ ✍ ModelRouter<br/>resolve(assistantLine, requestedModel)<br/>→ ModelRoute"]
    MET["⑫ 🔌 MeterRegistry<br/>counter(gateway.llm.requests,<br/>assistant_line · model · supplier)<br/>.increment()"]
    FWD["⑬ ✍ 转发三件套<br/>rewriteModel(body, modelName)<br/>→ fetchUpstream(route, body)<br/>→ WebClient POST {endpoint}"]
    LLM["⑭ ⚙ 上游模型（按路由选：DeepSeek / OpenAI / ollama）<br/>SSE 帧（末帧带 usage）"]
    UM["⑮ ✍ UsageMeter<br/>wrap(Flux⟨DataBuffer⟩, ctx)<br/>边转发边窥探尾帧 → 落账"]
    BACK["⑯ ⚙ ChatClient 解 SSE 帧<br/>DataBuffer 流 → Flux⟨String⟩"]
    MAP["⑰ ✍ ChatService 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent<br/>　　　　　.builder().data(event).build())"]
    WWW["⑱ ⚙ WebFlux<br/>按 ServerSentEvent<br/>自动写 text/event-stream"]
    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;我是旅游助手。#quot;#125;<br/>data:#123;#125;　　← 末行空对象收尾"])

    C5 ~~~ C6 ~~~ C7
    CV ~~~ MR ~~~ MET
    TRSC ~~~ CUR
    TRSC -. "装配产出的 Bean 由构造器注入" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ travel · 用一句话介绍你自己 · s-gw · []<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = travel<br/>回 ⟵「你是一个旅游助手，根据用户提供的信息，<br/>　　　给用户提供解答。」"| C3
    C2 <-->|"去 ⟶ lineId = travel · enabledTools = []<br/>回 ⟵ List⟨ToolCallback⟩"| C4
    C2 <-->|"去 ⟶ travel · s-gw<br/>回 ⟵「travel:s-gw」"| C5
    C2 <-->|"去 ⟶ 会话键「travel:s-gw」<br/>回 ⟵ List⟨Message⟩（首轮为空）"| C6
    C2 <-->|"去 ⟶ 人设 + 工具回调 + 会话键<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ HTTP POST /demo05/gateway/chat/completions<br/>　　　（自环 · Bearer 短期凭证）<br/>回 ⟵ SSE 帧"| GW1
    GW1 <-->|"去 ⟶ authorization · body<br/>回 ⟵ Mono⟨ResponseEntity⟨Flux⟨DataBuffer⟩⟩⟩"| GW2
    GW2 <-->|"去 ⟶ 短期 JWT 凭证<br/>回 ⟵ 助手线「travel」（取自 sub 声明）"| CV
    GW2 <-->|"去 ⟶ travel · 请求里的 model<br/>回 ⟵ ModelRoute(ollama · qwen2.5:7b · 端点 · Key)"| MR
    GW2 -. "计数 +1（三个标签）" .-> MET
    GW2 -->|"去 ⟶ rewriteModel 改写 model + 装供应商 Key"| FWD
    FWD <-->|"去 ⟶ POST {endpoint}/chat/completions<br/>回 ⟵ SSE 帧（含 usage 尾包）"| LLM
    LLM -->|"回 ⟵ 原始 SSE 帧"| UM
    UM -->|"回 ⟵ 记账后的 Flux⟨DataBuffer⟩"| GW1
    GW1 -->|"回 ⟵ SSE 帧（HTTP 响应体）"| BACK
    BACK -->|"回 ⟵ Flux⟨String⟩（增量文本）"| MAP
    MAP -->|"回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| WWW
    WWW -->|"去 ⟶ SSE 帧（data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style MCFG fill:#ffffff
    style MTC fill:#ffffff
    style TCFG fill:#ffffff
    style TRSC fill:#ffffff
    style WCC fill:#ffffff
    style MRC fill:#ffffff
    style CVC fill:#ffffff
    style UMC fill:#ffffff
    style AL fill:#f3eefa
    style REQ fill:#f3eefa
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style C3 fill:#f7f9f4
    style C4 fill:#f7f9f4
    style C5 fill:#f7f9f4
    style MAP fill:#f7f9f4
    style GW1 fill:#f7f9f4
    style GW2 fill:#f7f9f4
    style CV fill:#f7f9f4
    style MR fill:#f7f9f4
    style MET fill:#f7f9f4
    style FWD fill:#f7f9f4
    style UM fill:#f7f9f4
    style C6 fill:#eef3fb
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style BACK fill:#f0f0f0
    style WWW fill:#f0f0f0
```

顺着线从上往下读一遍，就是这条 curl 的完整旅程：

- **入网之前（①–⑦）与 01 篇同款**：`ChatController` 收到的是**一段 JSON 文本**，Jackson 按 record 字段名把它变成 `ChatRequest`；`ChatService.chat` 拿四个实参依次问四家——人设（`resolveSystemPrompt`）、工具回调（`resolveTools`）、会话键（`getSessionKey`）、历史消息（记忆 advisor）——凑齐交给 `ChatClient`。此刻返回的还只是"声明"，**HTTP 请求还没真正跑出去**。
- **跨进网关（⑧–⑫）**：`ChatClient` 按 base-url 把请求打到**自己**（`localhost:8081/demo05/gateway/chat/completions`），`Authorization` 头里带的**不是供应商 Key 而是短期凭证**；网关的 `verify` 把凭证还原成助手线 `travel`，`ModelRouter` 按助手线查路由表定这次发给谁（路由表里 travel 线 → ollama 的 `qwen2.5:7b`），计数器的三个标签同步挂上。
- **转发与回程（⑬–⑱）**：`rewriteModel` 把请求体里的 model 改成路由选定的名字，`fetchUpstream` **装上真供应商 Key** 出网；回来的 SSE 帧先过 `UsageMeter.wrap`——边转发边窥探末帧的 usage，流完落账；再原路回到 `ChatClient` 解析成 `Flux⟨String⟩`，`ChatService` 三步包成 `TokenDelta` / `Done`，WebFlux 按 `ServerSentEvent` 自动写成 `text/event-stream`，终端逐帧打印。
- **进出是成对的**：整条链一次大进出（curl 进 → 终端出），自环那一次一次中进出（网关请求出 → SSE 帧回），模型那一次一次小进出（请求体出 → chunk 回）——**每一个方法也各有自己的"进什么、出什么"**，这正是它比图 ① 多出来的东西。

**图 ③ 之外的落地物**：01 篇留下的三条线与四个工具类不必在这张图上重画——图 ③ 只画 travel 这一次请求（本例 `enabledTools: []`，走的是无工具调用的一轮；带工具的一轮见 01 篇图 ③）。网关侧这张 v2 本地路由表在 03 篇被控制面下发取代——那是下一篇的施工图。

**一问自查**：① 一次对话里，供应商 Key 在链路的哪一跳被装上去？业务侧的配置文件里还能翻到它吗？② 图 ③ 的 ⑩ 里 `verify` 的入参出参各是什么——它凭什么知道这通电话是 travel 线打来的？③ 从终端那行 curl 到终端那行打印，数据一共换了几次形状？（答不上 → 回看图 ② 的 `V → L` 那条线与图 ③ 的 ⑩–⑬）

## 2. 架构演进与"同进程自环"（动手前先看懂）

```mermaid
flowchart LR
    subgraph BEFORE["v1：直连"]
        APP1["platform 包<br/>ChatClient 直连"] -->|各自持有 Key| L1["DeepSeek"] & L2["OpenAI"] & L3["vLLM 内部"]
    end

    subgraph AFTER["v2：网关收口"]
        APP2["platform 包"] -->|"OpenAI 兼容协议<br/>+短期凭证"| GW["gateway 包（学习态同进程）<br/>鉴权/计量/路由"]
        GW --> L1 & L2 & L3
        GW -- "metrics(assistant_line标签)" --> M["Actuator 指标端点"]
        GW -- "audit log" --> DB["计量日志"]
    end

    BEFORE -->|拆分| AFTER
    style BEFORE fill:#ffebee
    style AFTER fill:#e8f5e9
```

先看懂再动手。用大白话说：下图 BEFORE 里，三条助手线各揣一份 API Key 直连外部模型；AFTER 里，所有调用先进网关、验过凭证、记完账，再由网关改写转发——**从 BEFORE 到 AFTER 的那道“拆分”箭头，就是本篇要建的网关**。而学习态最妙的一处机关藏在 AFTER 图里：网关和业务侧还在同一个应用里（同进程），调用却已经走起了完整的网关流程——这就是本节要讲透的**同进程自环**。

**为什么要先讲清"同进程自环"**（本篇学习态的关键机制，也是最容易迷惑的点）：

- **原理**：OpenAI 兼容协议的本质是"HTTP + 特定 JSON 结构"。`spring-ai-starter-model-openai` 只关心 base-url 指向谁，不关心对端是远端进程还是本进程——把 base-url 指向 `http://localhost:8081/demo05/gateway`（本应用自己的网关路由），请求就会经 loopback 网卡走一遍完整的 HTTP：客户端（OpenAI ChatModel）→ 服务端（网关 LlmGatewayController）→ 验签 → 路由 → WebClient 出网到真实供应商。**路径怎么拼（本地 jar 实证）**：2.0.0 已改用官方 OpenAI Java SDK（openai-java-core 4.39.1），chat 请求路径是 SDK 内硬编码的相对段 `chat/completions`，直接拼在 base-url 后（sources 实证：`HttpRequest.url()` = append(baseUrl) 后逐段补 `/`；`OpenAiChatProperties` 无任何可配置路径属性）——所以网关端点是 `/demo05/gateway/chat/completions`（**无 /v1**），路径前缀由 base-url 承载。
- **这样做的收益**：业务侧"零代码变更"的教学点原样保留；网关的透传、窥探、计量代码与生产态**逐字节相同**——你练的就是生产代码。
- **不这样做会怎样**：如果把网关降级成"业务进程内的一个工具类"（直接方法调用），鉴权/透传/流式处理的教学点全部失真，v5 跨服务 Trace、v8 容灾演练也没有了物理承接点。
- **WebFlux 安全性**：loopback 自调用是两个独立的 Netty socket（客户端连接池 → 服务端 EventLoop），不存在同线程自阻塞死锁；全程非阻塞，与生产态行为一致。
- **生产态拆分**：把 `gateway` 包整体搬进独立工程、独立端口，业务侧把 base-url 的主机端口改成 `http://gateway-host:port`——仅此而已。

> **学习态**：网关 = `demo.demo05.gateway` 包 + 8081 自环；**生产态**：`llm-gateway` 独立进程独立端口。接口缝 = OpenAI 兼容 HTTP 契约。

### 2.1 一问自查

**一问自查**：OpenAI SDK 发请求时，`/v1` 去哪了——为什么网关端点是 `/demo05/gateway/chat/completions`？（答不上 → 回看本节"路径怎么拼"：2.0.0 走官方 OpenAI Java SDK，`chat/completions` 相对段硬编码拼在 base-url 后，无 `/v1`，前缀全由 base-url 承载）

## 3. 网关职责边界（做什么/不做什么）

边界先立——这张职责表就是网关的“编制上限”：网关只管转发、路由、记账、守门；助手怎么回复（Prompt）、带什么工具、记什么会话历史（记忆与检索），一概是各助手线自己的业务事务，网关一概不碰。

| 做 | 不做 |
|----|------|
| 请求鉴权（助手线短期凭证） | Prompt 处理（业务侧自理，网关透传） |
| 模型路由（按助手线配置路由到不同供应商/模型） | 工具执行（工具在 toolhub 工具注册中心，未来迭代） |
| Token 计量与归因（gen_ai 语义约定） | 记忆/会话（业务侧） |
| 供应商密钥保管与轮换 | 检索（RAG 数据面） |
| 降级与故障切换（[教程 04-企业级架构主干/12-模型路由与降级 §5 降级链设计]，v8 深化） | Prompt 缓存（语义缓存属业务层优化，附录 07） |
| usage 流式计量（SSE 尾包的 usage 帧捕获） | |

**边界设计原则**：网关是"数据面基础设施"，保持薄与稳；策略（路由规则本身）由配置驱动，v3 起接受 Control Plane 下发。

**一问自查**：助手线请求网关"顺手把 System Prompt 改了再转发"，该答应吗？（答"顺手改了省事"→ 回看本节"不做"列与边界设计原则：网关是数据面基础设施，保持薄与稳）

## 4. 步骤流（抄一步、跑一步）

本篇结束时你会建成的 gateway 包（**代码按步骤逐步出现，不要提前抄**；类怎么归目录，先记两条包组织约定——第一层：类名带约定后缀的，后缀即目录（`XxxController`→`controller/`、`XxxService`→`service/`）；第二层：不带约定后缀的角色类按业务语义聚合（类名=业务+角色，聚合目录内不再出现约定后缀词））：

```
demo.demo05
└── gateway/                                # LLM 网关模块：收口全部供应商调用（鉴权/计量/路由）
    ├── controller/                         # 第一层：网关对外 HTTP 壳，只做参数接收与转发，零业务逻辑
    │   ├── LlmGatewayController.java       # 步骤 2：/demo05/gateway/chat/completions 透传端点 → 6a 加 model 参数
    │   └── CredentialController.java       # 步骤 4：/demo05/gateway/credentials 凭证签发端点
    ├── service/                            # 第一层：编排主类——把"验签→路由→计量→转发"串起来，只此一类
    │   └── LlmGatewayService.java          # 步骤 2 骨架（透传）→ 3/4/6/7 增量演化（整方法替换）
    ├── auth/                               # 第二层·凭证域：验签与签发——围绕"一张凭证"的行为角色类
    │   ├── CredentialVerifier.java         # 步骤 3：短期凭证验签
    │   └── CredentialIssuer.java           # 步骤 4：凭证签发（15 分钟 TTL）
    ├── error/                              # 公共目录：网关全域共用的错误响应体（不属任何业务域）
    │   └── GatewayError.java               # 步骤 3：网关错误体（401 响应用，透传/凭证两端点共用）
    ├── route/                              # 第二层·路由域：按助手线选供应商/模型——决策器与决策结果
    │   ├── ModelRoute.java                 # 步骤 7：一次路由决策的结果
    │   └── ModelRouter.java                # 步骤 7：按助手线查路由表
    └── metrics/                            # 第二层·计量归因域：归因标签载体 + 流式 usage 计量
        ├── GatewayContext.java             # 步骤 6a：归因标签上下文（显式传参，禁 ThreadLocal）
        └── UsageMeter.java                 # 步骤 6b：透传流窥探 + 尾帧解析 + 落账（计量域算子，Usage=业务+Meter=角色）
```

> 四条包组织约定先说清：①**包间**（gateway ↔ platform 等兄弟包）依旧零 Java 依赖——业务侧（platform 包）经 OpenAI 客户端 base-url **HTTP 自环**调用它，未来拆进程时 URL 改指网关进程即可，通信形态就是拆分后的真实形态；**包内**的功能目录之间是普通 Java 子包引用——`service/` 编排主类引用 auth/route/metrics 里的类时**跨子包必须显式 import**（每步代码块里会给齐）。②第二层聚合目录按语义域聚同类：一个域的角色类同住一个目录（auth/ 的验签+签发、metrics/ 的上下文+计量算子），类名=业务+角色、不带第一层固定后缀词；**类归属哪个域，看语义主域、不看消费方数量**——如 `GatewayContext` 虽被编排与计量两域消费，但字段全是归因标签，语义主域是计量归因，故留 metrics/。③**跨域共用的公共组件按公共角色建目录**（如 error/）——"错误响应"属网关全域而非任何业务域，公共类不塞进业务域聚合目录。④本篇网关没有装配类，暂不建 `config/` 目录——功能目录按需出现（见 [00-需求分析与架构设计 §3.1]），后续迭代网关需要 Bean 装配时再建。


### 步骤 1：运维端点就位（actuator——计量要先"看得见"）

**步骤进度 · 步骤 1/7**：网关还没动工，先立**指标看板**——运维端点不在网关编制里，却是全平台的公共设施：记账台（步骤 6）还没人上岗，看板得先立起来，将来每一笔账才有处落。

**为什么**（三问）：本篇要新增的第一个依赖是什么、为什么此刻引入？——`spring-boot-starter-actuator` 暴露 `/actuator/health`、`/actuator/metrics` 等运维端点，让 `MeterRegistry` 里的计数器能被查出来。网关的本轮使命是"计量收口"，**计了量却看不见等于没计**；v1 没有任何计量需求所以没引它，这就是"按迭代引入"的边界。`micrometer-registry-prometheus` 为什么推迟？——Prometheus 格式指标端点属"观测栈建设"，v5 才是它的主场——本篇不引入（能晚则晚），届时再给完整依赖片段；本篇验证用 `/actuator/metrics`（JSON）即可，零额外组件。

「需在 pom.xml 中添加依赖」：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

「需在 pom.xml 中添加依赖」——**第二个依赖在本篇步骤 3 才登场，此处先不引**（铁律五：用到才出现）；它对应的完整坐标列在步骤 3 的开头，读者抄到那一步再回来补。

`src/main/resources/application-demo05.yaml` 追加（单工程学习态只有一套两段式配置——`application.yaml` + `application-demo05.yaml`；网关是包不是进程，自然没有自己的配置文件）：

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,metrics
  metrics:
    tags:
      application: demo05        # 多维聚合时区分应用

# 网关密钥走环境变量（.env），yaml 中不出现明文（硬性规则 9）：
#   GATEWAY_CREDENTIAL_SECRET  JWT 签名密钥（HS256）——步骤 3/4 用到
#   GATEWAY_ADMIN_KEY          换取短期凭证的长期密钥——步骤 4 用到
```

**考考运维端点的反应**：喊一声 `health`，它应不应到？应一声 `UP` = 端点就位；不应（404）= 依赖或 exposure 没配好（回查上面的依赖与 exposure 配置）。

**✅ 立即验证**：

```bash
export GATEWAY_CREDENTIAL_SECRET=0123456789abcdef0123456789abcdef  # HS256 要求 ≥32 字节（256 位），短了 MACSigner 构造即抛 KeyLengthException
export GATEWAY_ADMIN_KEY=dev-admin-2026
mvn spring-boot:run    # 另开终端跑，或重启现有进程
curl -s http://localhost:8081/actuator/health
```

预期输出：

```
{"status":"UP"}
```

失败排查：404 → `exposure.include` 没加 `health`；端点整个不存在 → 依赖没加或未重启。


### 步骤 2：最小透传网关（先让字节流过去）

**步骤进度 · 步骤 2/7**：网关破土，先立两个类——**透传端点**（Controller）与**编排主类**（Service）。此刻的网关还是个“二传手”：不验凭证、不记账、不路由，请求原样进出——这是全篇唯一一段“不设防”的日子，谁递都能过。本步只求先把字节流跑通，门禁和账房随后逐步上岗。

**为什么**：先答三个三问。①为什么没有 `LlmGatewayApplication` 启动类？——学习态单工程只有 `ApplicationDemo05` 一个启动类（01 篇步骤 1）；网关是包，其 `@RestController`/`@Service` 由包根启动类的组件扫描自动发现——**"多一个服务 = 多一个包"，而不是多一个 main 方法**。②注解式 Controller 怎么做流式透传？——返回 `Mono<ResponseEntity<Flux<DataBuffer>>>`：响应体是 `Flux<DataBuffer>` **原始字节流**，SSE 帧不解析、不重组、原样直推客户端，与函数式路由的透传能力完全等价（全项目注解式约定因此无需偏离）；验签失败的 401 JSON 响应由 `@ExceptionHandler` 单独承担（步骤 3 引入），与流式正常分支互不纠缠。③本步的 Service 只做一件事：把请求原样转发给固定上游、把响应原样推回调用方——验签（步骤 3）、签发（步骤 4）、计量（步骤 6）、路由（步骤 7）此刻**都不存在**，后续步骤逐个长出。

`demo/demo05/gateway/controller/LlmGatewayController.java`（薄壳：只收参数转发，业务在 service）：

```java
package demo.demo05.gateway.controller;

import demo.demo05.gateway.service.LlmGatewayService;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 网关透传端点：OpenAI 客户端 SDK 在 base-url 后拼接相对段 chat/completions 访问到这里。 */
@RestController
@RequestMapping("/demo05/gateway")
public class LlmGatewayController {

    private final LlmGatewayService gateway;
    
    public LlmGatewayController(LlmGatewayService gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            // required=false：缺凭证先放进来——401 的判定权在 service 的验签器（单一裁决点），
            // controller 不提前拦截，否则步骤 6 的计量就拿不到"无凭证被拒"这个事件
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            // 请求体收 Mono<String> 而不是 String：不阻塞等完整报文，声明式把它编进转发链
            @RequestBody Mono<String> body) {
        // 薄壳纪律：验签/转发/计量全在 service，这里只做搬运
        return gateway.proxy(authorization, body);
    }
}
```

`demo/demo05/gateway/service/LlmGatewayService.java`（步骤 2 骨架）：

```java
package demo.demo05.gateway.service;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 网关核心业务（WebFlux，全链路非阻塞）。步骤 2 只做透传：
 * 验签/收口/计量/路由在步骤 3/4/6/7 逐个长出，本骨架不预写。
 */
@Service
public class LlmGatewayService {

    /** 学习态固定上游（步骤 2）；步骤 7 由 ModelRouter 接管后删除。 */
    private static final String UPSTREAM_CHAT = "https://api.deepseek.com/v1/chat/completions";

    private final WebClient webClient;

    public LlmGatewayService(WebClient.Builder webClientBuilder) {
        this.webClient = webClientBuilder.build();
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String authorization, Mono<String> body) {
        // flatMap 而不是 block：请求体到达才触发转发——EventLoop 线程绝不等待 IO
        return body.flatMap(requestBody -> {
            Flux<DataBuffer> upstream = webClient.post()
                    .uri(UPSTREAM_CHAT)
                    .headers(h -> {
                        if (authorization != null) h.set("Authorization", authorization); // 步骤 2 全透传；步骤 4 收口替换
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToFlux(DataBuffer.class);          // SSE 透传拿原始字节流（不解析不重组）
            // 响应体直接挂 upstream：字节块到一块推一块——首 token 延迟不受网关影响
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(upstream));
        });
    }
}
```

**考考透传管道**：递一个真实请求进去，模型的原话是不是一帧一帧**原样**滚回来了？SSE 逐帧流出且与直连 DeepSeek 完全一致 = 管道通了；卡住或 502 = 上游 Key 与网络的事（看下方失败排查）。

**✅ 立即验证**（业务侧 base-url 此时仍直连 DeepSeek，什么都不用改）：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer $DEEPSEEK_API_KEY" -H "Content-Type: application/json" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"你好"}],"stream":true}'
```

预期输出（供应商原样回包，内容因模型而异；关键是与直连 DeepSeek 完全一致——网关此刻只是管道）：

```
data:{"id":"e6f3a1...","object":"chat.completion.chunk","created":1785600000,"model":"deepseek-chat","choices":[{"index":0,"delta":{"role":"assistant","content":"你"},"finish_reason":null}]}

data:{"id":"e6f3a1...","object":"chat.completion.chunk","created":1785600000,"model":"deepseek-chat","choices":[{"index":0,"delta":{"content":"好！"},"finish_reason":null}]}

data:[DONE]
```

失败排查：502/连接被拒 → `DEEPSEEK_API_KEY` 无效或网络不通；404 → Controller 没被扫到（启动类是否在 `demo.demo05` 包根）。
### 步骤 3：验签（JWT 验签——伪凭证一律拒之门外）

**步骤进度 · 步骤 3/7**：**门禁验签**上岗。有个时序要说破：凭证签发（步骤 4）还没开张，此刻谁手里都没有真凭证——所以本步只考验签的“三条死路”：格式不对、签名是编的、证已过期，一把都别想进门；“签了证能进门”的完整闭环，下一步马上接上。

**本步为什么换成 JWT**：v2 最初把凭证做成"自己拼三段、自己算 HMAC"（`assistantLine.expiry.signature`）。能跑，但每加一个信息就得改格式、改验签、改测试——**格式是私有的，没有生态**。换成 **JWT（JSON Web Token，RFC 7519）** 之后：身份信息是 JSON（要加字段就加 claim，格式不动）、签名算法是标准（HS256/RS256 随便换）、凭证能直接进任何标准工具链验（你随手拿 [jwt.io](https://jwt.io) 贴上就能看内容）。这不是"换个加密方式"，是**把私有格式换成行业标准**。

```mermaid
flowchart LR
    IN["Authorization 头里的凭证"] --> P{"能 parse 成<br/>SignedJWT？"}
    P -->|"不是 JWT"| R1["401 非法凭证格式"]
    P -->|"是"| S{"HS256 签名<br/>验得过？"}
    S -->|"编的/改过"| R2["401 签名校验失败"]
    S -->|"对"| T{"过期了吗？<br/>（验签之后才看时间）"}
    T -->|"过期"| R3["401 凭证已过期"]
    T -->|"有效"| I{"签发方 iss<br/>是本网关？"}
    I -->|"别家的"| R4["401 签发方不符"]
    I -->|"是"| OK["还原助手线（sub 声明）放行"]
    style R1 fill:#ffebee
    style R2 fill:#ffebee
    style R3 fill:#ffebee
    style R4 fill:#ffebee
    style OK fill:#e8f5e9
```

**为什么**（三问）：①`CredentialVerifier` 是干什么的？——验证调用方递来的短期凭证（**HS256 签名的 JWT**），并从凭证的 `sub` 声明里**还原**助手线身份。②为什么此刻需要？——v1 的痛点是"密钥散乱、谁的调用说不清"；网关收口后，助手线身份必须来自**网关签发并可验证的凭证**，而不是请求参数里自报的字符串（自报=可以伪造）。③为什么这么写？——五个细节：**验签用 `MACVerifier`**（Nimbus 的 HS256 验签器，常量时间比较在库内部完成——你不用再手写 `MessageDigest.isEqual`）；**先验签、后看时间**（顺序不能反：没验签就信 `exp`，攻击者把过期时间改到 2099 年就绕过去了）；**`iss` 也要校**（同一把密钥可能签发多种用途的 token，不校签发方等于只验"没过期"）；JWT 私钥从环境变量读（硬性规则 9：不落明文）；验签失败直接抛 `SecurityException` 传播出去，由 Controller 的 `@ExceptionHandler` 统一转成 401——错误体（`GatewayError`）与流式正常体（`Flux<DataBuffer>`）是两种响应形态，分开处理才不必把方法返回类型改成含糊的通配符。**它该住哪个目录**：验签是"凭证"角色而非编排逻辑，不进 `service/`——它和步骤 4 的签发器干的是同一张凭证的两面，所以一起住 `auth/`（目录名与类角色呼应）；错误体 `GatewayError` 则**不进 auth/**——它被透传与凭证两个端点共用作错误响应，"错误"语义属于网关全域而不是凭证域，所以单独住 `error/`（见下方该类块）。从本步起 `service/` 里的 LlmGatewayService 引用验签器就是跨子包引用，import 显式可见。本步签发端点还没建，所以只验证"拒绝"三分支；"签发+通过"在步骤 4 马上接上。

「需在 pom.xml 中添加依赖」（**JWT 库在此登场**——Nimbus JOSE+JWT 是 Java 生态事实标准，Spring Security 自己的 `oauth2-jose` 模块内部就用它；版本 10.9 与 Spring Boot 4.1 管理的版本一致，无需写 `<version>`）：

```xml
<dependency>
    <groupId>com.nimbusds</groupId>
    <artifactId>nimbus-jose-jwt</artifactId>
</dependency>
```

**先补一个共享的签名密钥持有者**：签发与验签要用同一把密钥、同一个签发方，散在两个类里各读一次环境变量，改的时候容易只改一处。抽成 `auth/` 域内的一个小角色类，两边都引用它。

`demo/demo05/gateway/auth/CredentialSecret.java`（密钥/签发方常量的唯一持有者——`auth/` 域内共享，签发与验签同源）：

```java
package demo.demo05.gateway.auth;

import java.nio.charset.StandardCharsets;

import org.springframework.stereotype.Component;

/**
 * 凭证密钥与签发方常量的唯一持有者。
 * 签发器与验签器共用同一实例：密钥来源只有一处，轮换时不必满项目找。
 */
@Component
public class CredentialSecret {

    /** 本网关的签发方标识：写进 JWT 的 iss，验签时比对，挡住别家签发的 token。 */
    public static final String ISSUER = "demo05-gateway";

    private static final String SECRET_ENV = "GATEWAY_CREDENTIAL_SECRET";

    /** HS256 密钥字节：从环境变量读，不落代码与配置明文（硬性规则 9）。
     *  HS256 要求 ≥256 位（32 字节）——短于此 Nimbus 的 MACSigner 构造即抛 KeyLengthException。 */
    public byte[] bytes() {
        String secret = System.getenv(SECRET_ENV);
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            // 启动/首个请求即暴露，不带病运行：密钥缺失或过短都在这里挡下
            throw new IllegalStateException(SECRET_ENV + " 未配置或不足 32 字节（HS256 最低要求）");
        }
        return secret.getBytes(StandardCharsets.UTF_8);
    }
}
```

**被编译器推着补：验签器本尊**。

`demo/demo05/gateway/auth/CredentialVerifier.java`（角色目录：凭证验签落 `auth/`）：

```java
package demo.demo05.gateway.auth;

import java.text.ParseException;

import org.springframework.stereotype.Component;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import reactor.core.publisher.Mono;

/** 短期凭证验签：HS256 签名的 JWT，从 sub 声明还原助手线身份。 */
@Component
public class CredentialVerifier {

    private final CredentialSecret secret;

    public CredentialVerifier(CredentialSecret secret) {
        this.secret = secret;
    }

    public Mono<String> verify(String credential) {
        // fromCallable 把验签包成惰性 Mono：不订阅不执行——验签本身是轻量运算，
        // 留在 EventLoop 可接受（重活如 RSA 大数运算才需 boundedElastic）
        return Mono.fromCallable(() -> {
            // ① parse：不是三段式 JWT 结构 → ParseException，直接转 401
            SignedJWT jwt;
            try {
                jwt = SignedJWT.parse(stripBearer(credential));
            } catch (ParseException e) {
                throw new SecurityException("非法凭证格式");
            }

            // ② 验签：HMAC 常量时间比较由库内部完成；签名被篡改/密钥不符 → verify 返回 false
            if (!jwt.verify(new MACVerifier(secret.bytes()))) {
                throw new SecurityException("凭证签名校验失败");
            }

            // ③ 取声明：parse 与 verify 都过了，payload 才可信
            JWTClaimsSet claims = jwt.getJWTClaimsSet();

            // ④ 校签发方：同一把密钥可能签发多种用途的 token，不校 iss 等于只验了"没过期"
            if (!CredentialSecret.ISSUER.equals(claims.getIssuer())) {
                throw new SecurityException("签发方不符");
            }

            // ⑤ 看过期：必须在验签之后——先信 exp 就等于让攻击者自己声明"我 2099 年才过期"
            if (claims.getExpirationTime() == null
                    || claims.getExpirationTime().before(new java.util.Date())) {
                throw new SecurityException("凭证已过期");
            }

            return claims.getSubject();   // assistantLine 从 sub 声明还原，不可自报
        });
    }

    /** 兼容 "Bearer xxx" 与裸 token 两种递法。 */
    private String stripBearer(String credential) {
        return credential.replaceFirst("(?i)^Bearer ", "");
    }
}
```

验签失败的 `SecurityException` 要在 Controller 层翻译成 401——给 `LlmGatewayController` 加异常处理器（整类替换）。它引用的错误体 `GatewayError` 还不存在。

`demo/demo05/gateway/controller/LlmGatewayController.java` **整类替换为**（新增 `@ExceptionHandler`：SecurityException → 401 + GatewayError JSON；JSON 载荷由 record 经 Jackson 序列化，零手写字符串。注意 import 区：错误体落 `error/` 公共目录）：

```java
package demo.demo05.gateway.controller;

import demo.demo05.gateway.error.GatewayError;   // ★ 本步新增：错误体是跨端点共用组件，落 error/ 公共目录，跨子包引用需显式 import
import demo.demo05.gateway.service.LlmGatewayService;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 网关透传端点：业务转发到 service；验签失败统一转 401。 */
@RestController
@RequestMapping("/demo05/gateway")
public class LlmGatewayController {

    private final LlmGatewayService gateway;

    public LlmGatewayController(LlmGatewayService gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody Mono<String> body) {
        return gateway.proxy(authorization, body);
    }

    /** 验签失败 → 401（错误体与流式正常体分开处理，方法返回类型保持精确）。★ 本步新增：既有类上增量加的异常处理器（步骤 2 版无此方法，整方法随类替换带出） */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<GatewayError> unauthorized(SecurityException e) {
        // SecurityException 只在这里被翻译成 HTTP 语义：service 层保持"抛领域异常"，不做 HTTP 拼装
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new GatewayError(e.getMessage()));
    }
}
```

**最后补错误体**——它被透传与凭证两个端点共用作错误响应，"错误"语义属于网关全域，所以单独住 `error/`。

`demo/demo05/gateway/error/GatewayError.java`（网关错误体：401 响应的 JSON 载荷，record 序列化生成，零手写 JSON。字段名 `error` 而非 `message`——客户端按 `error` 取值，契约就写死在这一个字母上）：

```java
package demo.demo05.gateway.error;

/** 网关错误体（步骤 4 的凭证端点复用）。字段名即 JSON key——record 组件名 `error` 决定响应是 {"error":"..."} */
public record GatewayError(String error) {}
```

**考考验签的门禁**：拿三张假凭证轮番闯关——歪格式的、编签名的、过期一千年的。三次 `401` 各带各的错误体 = 门禁纪律成立；返回 SSE 而不是 401 = 验签器没接上（异常处理器挂错了地方，看下方失败排查）。

**✅ 立即验证**（拒绝三分支，全部真实可复现）：

```bash
# ① 格式错（连 JWT 三段式结构都不是）
curl -s -w "\n%{http_code}\n" -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer not-a-credential" -H "Content-Type: application/json" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"hi"}],"stream":true}'
# 预期：{"error":"非法凭证格式"} + 401

# ② 签名错（结构是 JWT，但签名是编的）
curl -s -w "\n%{http_code}\n" -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJnZW5lcmFsIn0.deadbeef" \
  -H "Content-Type: application/json" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"hi"}],"stream":true}'
# 预期：{"error":"凭证签名校验失败"} + 401
```

**③ 过期**这条要一张"签名合法但 `exp` 已过"的凭证。手算 HMAC 在这里行不通了（JWT 的签名是对 **base64url 编码后的 header.payload** 算的，不是对明文算）——这正是标准格式带来的变化：**你不能再用 openssl 拼一张假证**，必须真拿密钥签一张。用一个一次性小工具签（跑完即弃，不进 `src/`）：

```java
// 放到 /tmp/JwtForge.java，一次性用来签各类测试凭证（真实现见步骤 4 的 CredentialIssuer）
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;
import java.nio.charset.StandardCharsets;
import java.util.Date;

public class JwtForge {
    public static void main(String[] a) throws Exception {
        String secret = System.getenv("GATEWAY_CREDENTIAL_SECRET");
        long expMillis = Long.parseLong(a[1]);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("demo05-gateway")
                .subject(a[0])
                .expirationTime(new Date(expMillis))
                .issueTime(new Date())
                .build();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(), claims);
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        System.out.println(jwt.serialize());
    }
}
```

```bash
# 编译 + 生成一张"签发方正确、签名合法、但 1970 年就过期"的凭证
javac -cp ~/.m2/repository/com/nimbusds/nimbus-jose-jwt/*/nimbus-jose-jwt-*.jar /tmp/JwtForge.java
EXPIRED=$(java -cp /tmp:$HOME/.m2/repository/com/nimbusds/nimbus-jose-jwt/*/nimbus-jose-jwt-*.jar \
  JwtForge general 1000)
curl -s -w "\n%{http_code}\n" -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer $EXPIRED" -H "Content-Type: application/json" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"hi"}],"stream":true}'
# 预期：{"error":"凭证已过期"} + 401（签名验过了，才轮到看时间——顺序反了这张证就会放行）
```

三次预期输出（仅 message 不同）：

```
{"error":"非法凭证格式"}
401
```

失败排查：500 而非 401 → `GATEWAY_CREDENTIAL_SECRET` 未 export 或**不足 32 字节**（HS256 密钥长度硬要求，`CredentialSecret.bytes()` 会先抛 `IllegalStateException`）；返回 SSE 而非 401 → `@ExceptionHandler(SecurityException.class)` 没写在 LlmGatewayController 里（异常处理器只对所在 Controller 生效）；`ClassNotFoundException: com.nimbusds.*` → pom 依赖没加或没重新构建。

### 步骤 4：凭证签发 + 密钥收口（供应商 Key 从此只活在网关）

**步骤进度 · 步骤 4/7**：**凭证签发**开张，**供应商 Key 入柜**——收口的最后一块拼图。从这一步起，业务侧手里的供应商 Key 全部作废：换短期凭证走签发端点，出网调模型由网关亲手装上真 Key。

**为什么**（三问）：①`CredentialIssuer` + `CredentialController` 是干什么的？——前者用长期密钥换取 15 分钟短期 **JWT** 凭证，后者把它暴露成 HTTP 端点。②为什么此刻需要？——密钥收口的最后一环：供应商 Key 从此只活在网关进程里，业务进程只持有短期凭证（泄漏窗口 ≤ 15 分钟）。**收口在本步一并完成**：签发上线后，Authorization 头的对外语义换成网关凭证，转发前必须替换成真实供应商 Key——否则真凭证透传给 DeepSeek 只会 401。③为什么这么写？——签发前对长期密钥同样做常量时间比较；TTL 是显式常量（15 分钟，ADR-007 权衡安全时效与签发开销）；凭证内容用 **claim 表达**（`sub` 装助手线、`exp` 装过期、`iss` 装签发方）而不是拼字符串——加一个维度就加一个 claim，格式与验签代码都不用动；学习态下这个 Controller 跑在本应用 8081 上，生产态随 gateway 包搬走——你 curl 它拿凭证、再拿凭证打网关，与生产态流程完全一致。

签发端点先开张——**端点先行**：`CredentialController`（长期密钥换短期凭证的 HTTP 入口）。它引用的签发器 `CredentialIssuer` 还不存在——红着，下一步补。

`demo/demo05/gateway/controller/CredentialController.java`（端点薄壳落 `controller/`；签发器在 `auth/`、错误体在 `error/`，两处跨子包引用、import 显式。有了这个端点，你就能用 curl 直接做接口级配额测试与并发压测，对齐接口测试习惯）：

```java
package demo.demo05.gateway.controller;

import demo.demo05.gateway.auth.CredentialIssuer;
import demo.demo05.gateway.error.GatewayError;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 凭证签发端点：长期密钥换 15 分钟短期凭证（生产态随 gateway 包独立部署）。 */
@RestController
@RequestMapping("/demo05/gateway/credentials")
public class CredentialController {

    private final CredentialIssuer issuer;

    public CredentialController(CredentialIssuer issuer) {
        this.issuer = issuer;
    }

    @PostMapping
    public Mono<ResponseEntity<?>> issue(@RequestBody IssueRequest req) {
        return issuer.issue(req.assistantLine(), req.longTermKey())
                // 显式类型见证：成功分支（ResponseEntity<Credential>）与失败分支（ResponseEntity<GatewayError>）
                // 统一到 ResponseEntity<?>——直接写 map(ResponseEntity::ok) 两分支泛型不兼容，编译不过
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .onErrorResume(SecurityException.class, e -> Mono.just(
                        ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                .body(new GatewayError(e.getMessage()))));
    }

    public record IssueRequest(String assistantLine, String longTermKey) {}
}
```

**被推着补：签发器**。

`demo/demo05/gateway/auth/CredentialIssuer.java`（签发与验签是同一张凭证的两面，同落 `auth/` 目录——与 `CredentialSecret` 同包，直接引用）：

```java
package demo.demo05.gateway.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;

import org.springframework.stereotype.Component;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import reactor.core.publisher.Mono;

/** 签发网关私有 JWT 凭证（HS256 · 15 分钟 TTL，ADR-007）。业务进程内存中永远没有供应商 Key。 */
@Component
public class CredentialIssuer {

    private static final long TTL_MILLIS = 15 * 60 * 1000L;
    private final CredentialSecret secret;

    public CredentialIssuer(CredentialSecret secret) {
        this.secret = secret;
    }

    public Mono<Credential> issue(String assistantLine, String longTermKey) {
        // 长期密钥同样常量时间比较：签发端点暴露在 HTTP 上，逐字节比较会泄漏"第几位对了"
        String adminKey = System.getenv("GATEWAY_ADMIN_KEY");
        if (adminKey == null
                || !MessageDigest.isEqual(longTermKey.getBytes(StandardCharsets.UTF_8),
                        adminKey.getBytes(StandardCharsets.UTF_8))) {
            return Mono.error(new SecurityException("长期密钥错误"));
        }
        long expiresAt = System.currentTimeMillis() + TTL_MILLIS;
        try {
            // 凭证内容用 claim 表达：加一个维度就加一个 claim，签名与验签代码都不用动
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer(CredentialSecret.ISSUER)                 // iss：签发方，验签时挡住别家的 token
                    .subject(assistantLine)                          // sub：助手线身份，网关据此还原（不可自报）
                    .expirationTime(new Date(expiresAt))             // exp：过期时刻，标准声明
                    .issueTime(new Date())                           // iat：签发时刻，便于追溯
                    .build();
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.HS256)
                            .type(JOSEObjectType.JWT)                // typ：媒体类型，标出这是 JWT
                            .build(),
                    claims);
            jwt.sign(new MACSigner(secret.bytes()));                 // HS256 对称签名：签发与验签同一把密钥
            return Mono.just(new Credential(jwt.serialize(), expiresAt));
        } catch (Exception e) {
            // 签名失败（密钥不足 32 字节等）走这里：签发端立刻暴露，不产出半成品凭证
            return Mono.error(new IllegalStateException("凭证签发失败", e));
        }
    }

    /** 签发结果：value 是给调用方的 JWT 串，expiresAt 供调用方安排提前换发。 */
    public record Credential(String value, long expiresAt) {}
}
```

**收口动作**：签发上线后，出网转发必须换成真实供应商 Key——`passthrough` 整方法替换。

`demo/demo05/gateway/service/LlmGatewayService.java` 的 `passthrough` 方法**整方法替换为**（密钥收口：出网只带供应商 Key，调用方递来的凭证到此为止；`authorization` 参数随之删除——它已无消费方）：

```java
    private Mono<ResponseEntity<Flux<DataBuffer>>> passthrough(String requestBody) {   // ★ 本步修改：原为 passthrough(String requestBody, String authorization)——凭证到此为止，authorization 参数删除
        Flux<DataBuffer> upstream = webClient.post()
                .uri(UPSTREAM_CHAT)
                .headers(h -> h.setBearerAuth(System.getenv("DEEPSEEK_API_KEY")))   // ★ 本步修改：原为 if (authorization != null) h.set("Authorization", authorization) 条件透传调用方凭证——现固定注入真实供应商 Key，出网只带 Key
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestBody)
                .retrieve()
                .bodyToFlux(DataBuffer.class);
        return Mono.just(ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(upstream));
    }
```

同时 `proxy` 中的调用点同步改为 `passthrough(requestBody)`（去掉第二个实参）。

```mermaid
sequenceDiagram
    participant Biz as platform 包（业务侧）
    participant Auth as CredentialController（网关包）
    participant GW as LlmGatewayService（网关包）
    participant Sup as LLM 供应商

    Biz->>Auth: POST /demo05/gateway/credentials (助手线身份 + 长期密钥)
    Auth->>Biz: 短期 JWT 凭证（HS256 · 15min TTL · sub=助手线 · exp=过期）
    Biz->>GW: LLM 请求 + 短期凭证
    GW->>GW: JWT 验签 → 从 sub 还原 assistant_line
    GW->>Sup: 注入真实供应商 Key 转发
    Note over GW: 业务进程内存中永远没有供应商 Key

    Note over Biz,Auth: 与教程 02-SpringAI核心机制/07-MCP协议 §Credential Vault 的区别：<br/>本方案签发的是网关私有 JWT（HS256 对称密钥）<br/>——真实供应商 Key 不写进 JWT，只在网关出网时注入
```

> **为什么是 HS256 而不是 RS256**：HS256 是对称签名（签发与验签同一把密钥），RS256 是非对称（私钥签、公钥验）。网关**独揽签发与验签两端**，对称密钥更简单也更快——没有第三方需要拿公钥独立验签的场景。**什么时候该换 RS256**：当签发方与验签方分离时（例如控制面签发、多个网关数据面验签），验签方只能拿公钥——那时把 `MACSigner/MACVerifier` 换成 `RSASSASigner/RSASSAVerifier` 即可，**claim 与验签流程一字不变**。这正是 JWT 的收益：换算法不动业务。

**考考凭证签发与密钥收口**：错长期密钥换不出凭证；真密钥换来的凭证能一路打到模型——而你递进来的请求里，已经没有任何一份供应商 Key。

**✅ 立即验证**：

```bash
# ① 错误长期密钥 → 拒绝签发
curl -s -w "\n%{http_code}\n" -X POST http://localhost:8081/demo05/gateway/credentials \
  -H "Content-Type: application/json" -d '{"assistantLine":"general","longTermKey":"wrong"}'
# 预期输出：
# {"error":"长期密钥错误"}
# 401

# ② 正确长期密钥 → 三段式 JWT（sed 提取 value，没装 jq 的等价写法）
export CRED_VALUE=$(curl -s -X POST http://localhost:8081/demo05/gateway/credentials \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"general","longTermKey":"'"$GATEWAY_ADMIN_KEY"'"}' \
  | sed -E 's/.*"value":"([^"]+)".*/\1/')
echo "$CRED_VALUE"
# 预期输出：eyJ0eXAiOiJKV1QiLCJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJkZW1vMDUtZ2F0ZXdheSIsInN1YiI6ImdlbmVyYWwiLCJleHAiOjE3OTEwMjk1NjEsImlhdCI6MTc5MTAyODY2MX0.xxxxxxxx
#           └─ header ─┘ └──────────── payload（base64url）────────────┘ └─ 签名 ─┘
#           把中间那段丢进 jwt.io 的 Decoder，能直接看到 iss/sub/exp/iat 四个 claim

# ③ 真凭证打网关 → SSE 正常（网关已换真实供应商 Key 出网）
curl -s -N -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer $CRED_VALUE" -H "Content-Type: application/json" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"你好"}],"stream":true}'
# 预期输出：data:{"id":"e6f3a1...",...} ... data:[DONE]（与步骤 2 的原样回包一致）
```

失败排查：③ 502 → `DEEPSEEK_API_KEY` 未 export 或失效（此刻收口后的 Key 来源是它）；签发报 `GATEWAY_CREDENTIAL_SECRET 未配置或不足 32 字节` → 环境变量没 export 或太短（HS256 硬要求 256 位密钥）；`ClassNotFoundException: com.nimbusds.*` → 步骤 3 的 pom 依赖没加。

### 步骤 5：业务侧接入（base-url 自环，零代码变更）

**步骤进度 · 步骤 5/7**：业务侧改道走网关。只换门牌号（base-url 指向本应用的网关端点），一行 Java 不动——这一步跑通，开场推演里说的**拆分缝**就被你亲手验过了。

```mermaid
flowchart LR
    CC["业务侧 ChatClient<br/>base-url 指向自己"] -->|"① HTTP 打到<br/>localhost:8081 自己的网关端点"| GW["LlmGatewayController<br/>全平台唯一入口"]
    GW -->|"② 验签还原助手线"| V["CredentialVerifier"]
    V -->|"③ 路由查表改写 model"| R["ModelRouter"]
    R -->|"④ 装真实供应商 Key 出网"| DS["DeepSeek<br/>外部模型"]
    DS -->|"⑤ SSE 原路流回<br/>网关只是字节管道"| CC
    style GW fill:#e3f2fd
    style DS fill:#f7f0e4
```

**为什么**：业务侧只改配置、一行 Java 不动。原理：`spring-ai-starter-model-openai` 会把 api-key 作为 `Authorization: Bearer ...` 头发送——正好是网关凭证验签的读取位置；请求经 loopback 打到本应用 `/demo05/gateway/chat/completions`（步骤 2 LlmGatewayController），被网关验签、（步骤 7 起）改写 model、注入真实供应商 Key 后出网。**生产态拆分 = 把 base-url 的 `localhost:8081` 换成网关进程地址（路径前缀不变），Java 代码一行不动**。本步 `chat.model` 暂保留 `deepseek-chat`（步骤 7 路由接管 model 改写后，这里写什么都行）。模块化单体内三条助手线各自持有独立凭证的细化（每条助手线一个 `ChatClient` Bean）留到 v6 命名空间强制注入时一并落地。

`src/main/resources/application-demo05.yaml` 修改原 `spring.ai.openai` 段：

```yaml
spring:
  ai:
    openai:
      base-url: http://localhost:8081/demo05/gateway   # 学习态自环：指向本应用的网关路由；生产态改为网关进程地址
      api-key: ${GATEWAY_SHORT_TERM_CREDENTIAL}   # 短期凭证（含助手线签名），不再放供应商 Key
      chat:
        model: deepseek-chat    # 步骤 7 路由改写 model 后可写任意值（如 default）
```

> 密钥分布值得盯一眼：学习态同进程，所以业务客户端与网关共享同一份环境变量（`DEEPSEEK_API_KEY` 此刻只被网关的转发头消费）。生产态拆分后，**业务进程 env 里只剩 `GATEWAY_ADMIN_KEY` 与短期凭证，供应商 Key 只存在于网关进程**——这就是验收标准 3"业务进程（含 heap dump）不含供应商 Key"的由来。

**考考自环的全链路**：签一张 travel 线凭证去打业务端点——“业务 Controller → 自环 HTTP → 网关验签 → DeepSeek”的完整旅程，是不是一帧一帧流回来了？

**✅ 立即验证**（签 travel 线凭证 → 打业务端点，全链路走一遍自环）：

```bash
export GATEWAY_SHORT_TERM_CREDENTIAL=$(curl -s -X POST http://localhost:8081/demo05/gateway/credentials \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","longTermKey":"'"$GATEWAY_ADMIN_KEY"'"}' \
  | sed -E 's/.*"value":"([^"]+)".*/\1/')

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-gw","message":"用一句话介绍你自己","enabledTools":[]}'
```

预期输出（SSE 流，delta 内容因模型而异——这是"业务 Controller → ChatClient → 自环网关 → 验签 → DeepSeek"的完整链路；最后一帧 `data:{}` 是 01 篇的 Done 事件经网关原样透传）：

```
data:{"delta":"我是"}
data:{"delta":"旅游"}
data:{"delta":"助手。"}
data:{}
```

失败排查：401 → 短期凭证过了 15 分钟 TTL（重签再 export 即可）；业务侧仍直连 DeepSeek（改 yaml 不生效）→ 检查缩进层级 `spring.ai.openai`。
### 步骤 6a：请求计数（归因标签从此有载体）

**步骤进度 · 步骤 6/7（上）**：**记账台**开张，先记最粗的一笔——每次调用一条计数，按助手线归因。归因标签从此有了载体（`GatewayContext`），“谁的调用”不再是猜的。

**为什么**（三问）：①`GatewayContext` 是干什么的？——一次网关调用要打上归因标签（助手线/模型/供应商），这个类把这些标签收敛到一个对象里，贯穿转发与计量全程。②为什么此刻需要？——v1 里 LLM 调用没有统一归因载体；网关收口后所有调用经过同一个入口，才第一次"有地方"放这些标签。③为什么这么写？——普通 Web MVC 里可以用 ThreadLocal 存请求级状态，但 **WebFlux 铁律禁止 ThreadLocal**（一个 EventLoop 线程交替处理多个请求），所以用**显式参数传递**的不可变上下文对象，随调用链一路传下去。**它该住哪个目录**：归因标签载体是计量域的角色类——Context 这个名字不带 Controller/Service 那类约定后缀，就按它管的业务归进 `metrics/`（与 6b 的计量算子 `UsageMeter` 同住一处）。它虽同时被编排链与计量落账两处消费，但字段全是归因标签，语义上天生属于计量记账——目录跟着语义走，不跟着"谁在用"走。`model` 标签本步先不挂——路由落地（步骤 7）后以改写结果为准，届时追加。

从入口开写：`chat` 方法加 `model` 归因兜底参数（整方法替换）。

`demo/demo05/gateway/controller/LlmGatewayController.java` 的 `chat` 方法**整方法替换为**（新增 `model` 查询参数透传——OpenAI 协议的模型名在 body，这里仅作归因兜底）：

```java
    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(value = "model", required = false) String model,   // ★ 本步新增：OpenAI 协议模型名在 body，此处 query model 仅作归因兜底参数
            @RequestBody Mono<String> body) {
        return gateway.proxy(authorization, model, body);   // ★ 本步修改：原为 gateway.proxy(authorization, body)——model 透传进网关
    }
```

（import 补 `org.springframework.web.bind.annotation.RequestParam`。）

端点多传的 `model` 要一路进 service——先补构造器（`MeterRegistry` 计数落账用）。

`demo/demo05/gateway/service/LlmGatewayService.java` 的构造器块**整块替换为**（新增 `MeterRegistry` 字段与参数）：

```java
    private final WebClient webClient;
    private final CredentialVerifier credentialVerifier;
    private final MeterRegistry meterRegistry;   // ★ 本步新增：请求计数落账用（v2 版构造器无此字段）

    public LlmGatewayService(WebClient.Builder webClientBuilder,
                             CredentialVerifier credentialVerifier,
                             MeterRegistry meterRegistry) {   // ★ 本步修改：原为 (WebClient.Builder, CredentialVerifier) 双参——追加 MeterRegistry
        this.webClient = webClientBuilder.build();
        this.credentialVerifier = credentialVerifier;
        this.meterRegistry = meterRegistry;   // ★ 本步新增：MeterRegistry 装配进编排主类
    }
```

（import 补 `io.micrometer.core.instrument.MeterRegistry`。）

`proxy` 里先出场的是归因标签载体 `GatewayContext`——它还不存在，建它。

`demo/demo05/gateway/metrics/GatewayContext.java`（归因标签是计量口径的一部分，放 `metrics/` 目录；6b 的 usage 计量算子 `UsageMeter` 也放这里——同管一摊计量记账的两个角色类同住）：

```java
package demo.demo05.gateway.metrics;

/**
 * 网关请求上下文：验签还原的归因标签，贯穿转发与计量链路。
 * 禁 ThreadLocal（WebFlux 铁律）→ 显式参数传递的不可变载体。
 */
public final class GatewayContext {

    private final String credential;        // 短期凭证原文（仅用于验签）
    private final String requestedModel;    // 业务侧请求的模型名（OpenAI 协议在 body，query 仅兜底）
    private String assistantLine;            // 验签后还原 → 写入所有计量标签
    private String resolvedModel;           // 路由最终选定的模型名（步骤 7 才有路由写入）

    private GatewayContext(String credential, String requestedModel) {
        this.credential = credential;
        this.requestedModel = requestedModel;
    }

    public static GatewayContext from(String authorization, String requestedModel) {
        return new GatewayContext(authorization == null ? "" : authorization,
                requestedModel == null ? "" : requestedModel);
    }

    public String credential() { return credential; }
    public String requestedModel() { return requestedModel; }
    public String assistantLine() { return assistantLine; }
    public void setAssistantLine(String assistantLine) { this.assistantLine = assistantLine; }

    /** 未走路由（步骤 7 前）即请求的模型名；路由落地后返回路由改写结果。 */
    public String model() { return resolvedModel != null ? resolvedModel : requestedModel; }
    public void setResolvedModel(String resolvedModel) { this.resolvedModel = resolvedModel; }
}
```

`proxy` 方法**整方法替换为**（验签通过后先计数再放行）：

```java
    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String authorization, String requestedModel,   // ★ 本步修改：原为 proxy(String authorization, Mono<String> body)——新增 requestedModel 归因兜底参数
                                                        Mono<String> body) {
        GatewayContext ctx = GatewayContext.from(authorization, requestedModel);   // ★ 本步新增：归因标签载体，验签/计数/转发的显式传参对象（WebFlux 禁 ThreadLocal）
        return body.flatMap(requestBody -> credentialVerifier.verify(ctx.credential())
                .flatMap(assistantLine -> {
                    ctx.setAssistantLine(assistantLine);   // ★ 本步新增：验签还原的助手线写入计费标签
                    meterRegistry.counter("gateway.llm.requests",   // ★ 本步新增：请求计数——归因标签从此有落地
                            "assistant_line", assistantLine,   // 归因标签：从凭证还原，不可自报
                            "supplier", "deepseek")     // 步骤 7 路由接管前固定
                            .increment();
                    return passthrough(requestBody);
                }));
    }
```

（本方法首次消费 `GatewayContext`，import 补 `demo.demo05.gateway.metrics.GatewayContext`——上下文落 metrics/ 角色目录，service 跨子包引用需显式 import。）

**考考计数的归因**：拿 general 线凭证打一轮，指标端点报不报得出“general 调了一次”？`COUNT=1.0` 且标签齐全 = 归因有了着落。

**✅ 立即验证**：

```bash
# 用步骤 4 的 CRED_VALUE 打一轮（过期就重签）
curl -s -N -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer $CRED_VALUE" -H "Content-Type: application/json" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"你好"}],"stream":true}' > /dev/null

curl -s "http://localhost:8081/actuator/metrics/gateway.llm.requests?tag=assistant_line:general"
```

预期输出（Actuator JSON，measurements.COUNT 即计数）：

```json
{"name":"gateway.llm.requests","description":"","baseUnit":"","measurements":[{"statistic":"COUNT","value":1.0}],"availableTags":[{"tag":"supplier","values":["deepseek"]}]}
```

失败排查：`{"name":...,"measurements":[{"statistic":"COUNT","value":0.0}]}` → 计数器的标签组合与查询 tag 不一致（如打了 general 查 travel）；404 → actuator exposure 没含 `metrics`。

### 步骤 6b：usage 窥探（流式尾包帧捕获——网关最难点）

**步骤进度 · 步骤 6/7（下）**：记账台记**细账**——token 用量藏在流的最后一帧，边转发边窥探、流完落账、断连记遗失。这是全篇最考验手艺的一步，也是账本从“调了几次”升级到“花了多少钱”的关键。

**为什么**（先答三问）：最难的不是转发是**流式计量**：SSE 响应必须边收边转发（不能等收完再给客户端，那就不是流式了），而 usage 在**流的最后一帧**——解法是在透传流上挂一个"窥探"算子（`map` 里只看不消费 DataBuffer），`doOnComplete` 时落账、`doOnCancel`（客户端断连）时记"计量丢失"。①`UsageMeter` 是干什么的？——计量域角色类：把"帧窥探、尾帧解析、落账"三件事收进一个类，编排主类只需把上游流包一层。②为什么是独立类而不是往 service 里加几个方法？——§3 职责表里"usage 流式计量"是与转发并列的独立职责域；编排主类的定义是把验签/路由/转发串成主链，塞进几十行计量实现会让 service 变成"什么都管"——所以它和 `GatewayContext` 一样按业务语义归目录：窥探/解析/落账管的都是计量，就住 `metrics/`（与 `GatewayContext` 同目录；类名 `UsageMeter` = 业务 Usage + 角色 Meter，不带 Controller/Service 那类约定后缀）。③为什么这么写？——**DataBuffer 是引用计数对象，绝不能 `read()` 消费**（会移动读指针导致下游拿不到数据），窥探用 `asByteBuffer().duplicate()` 共享副本；`ObjectMapper` 由 Boot 自动装配为单例 Bean，`UsageMeter`（解析尾帧）与编排类（步骤 7 的 model 改写）各自注入同一 Bean、互不共享状态。

先把记账台的**收账流程**画出来——三条"职业操守"全在图上：窥探只看不动、普通帧零开销放行、断连记遗失不估算：

```mermaid
flowchart LR
    FRAME["透传帧流 DataBuffer<br/>帧到一块推一块"] --> PEEK["窥探算子<br/>duplicate 副本：只看不消费"]
    PEEK -->|"普通帧：无 usage 字段"| PASS["原样放行<br/>客户端零感知"]
    PEEK -->|"尾帧：带 usage 关键字"| STASH["解析 prompt/completion 数<br/>暂存等流收尾"]
    STASH -->|"流正常收尾"| BOOK["input/output 两笔入账<br/>gen_ai 语义约定"]
    FRAME -.->|"客户端中途断连"| MISS["记一笔'计量丢失'<br/>不估算（ADR-006）"]
    classDef flow fill:#e8eef7
    classDef ok fill:#e9f2e4
    classDef warn fill:#f7f0e4
    class FRAME,PEEK,PASS flow
    class STASH,BOOK ok
    class MISS warn
```

编排先行：`passthrough` 整方法替换——响应体交给 `UsageMeter.wrap`。

计量算子就位，编排类只剩包一层。`demo/demo05/gateway/service/LlmGatewayService.java` 的 `passthrough` 方法**整方法替换为**（追加 `GatewayContext ctx` 参数，响应体交给 `UsageMeter.wrap`——窥探/解析/落账的细节全部不进编排类）：

```java
    private Mono<ResponseEntity<Flux<DataBuffer>>> passthrough(String requestBody, GatewayContext ctx) {   // ★ 本步修改：原为 passthrough(String requestBody)（步骤 4 版无 ctx）——追加计量上下文参数，供 UsageMeter.wrap 落账用
        Flux<DataBuffer> upstream = webClient.post()
                .uri(UPSTREAM_CHAT)
                .headers(h -> h.setBearerAuth(System.getenv("DEEPSEEK_API_KEY")))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestBody)
                .retrieve()
                .bodyToFlux(DataBuffer.class);
        return Mono.just(ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(usageMeter.wrap(upstream, ctx)));   // ★ 本步修改：原为 .body(upstream) 原样直推——响应体换成计量包装后的流
    }
```

同时 `proxy` 中的调用点同步改为 `passthrough(requestBody, ctx)`（步骤 6a 的版本里已构造 ctx，只是传参多一项）。

`demo/demo05/gateway/service/LlmGatewayService.java` 的构造器块**整块替换为**（新增 `UsageMeter` 字段与参数——计量算子随编排主链注入）：

```java
    private final WebClient webClient;
    private final CredentialVerifier credentialVerifier;
    private final MeterRegistry meterRegistry;
    private final UsageMeter usageMeter;   // ★ 本步新增：流式 usage 计量算子（metrics/ 角色目录）

    public LlmGatewayService(WebClient.Builder webClientBuilder,
                             CredentialVerifier credentialVerifier,
                             MeterRegistry meterRegistry,
                             UsageMeter usageMeter) {   // ★ 本步修改：原为 (WebClient.Builder, CredentialVerifier, MeterRegistry) 三参——追加 UsageMeter
        this.webClient = webClientBuilder.build();
        this.credentialVerifier = credentialVerifier;
        this.meterRegistry = meterRegistry;
        this.usageMeter = usageMeter;   // ★ 本步新增：计量算子随编排主链装配
    }
```

（import 补 `demo.demo05.gateway.metrics.UsageMeter`——计量算子落 metrics/ 角色目录，service 跨子包引用需显式 import；Jackson 与 Buffer 窥探相关的 import 全部随 `UsageMeter` 走，编排类本步**不需要**任何新增 Jackson import。）

编排类引用的 `usageMeter` 字段还没有类型——计量算子登场（先搭骨架，三个私有方法随后补齐）。

`demo/demo05/gateway/metrics/UsageMeter.java`（计量域算子类骨架：公开入口只有一个 `wrap`——把窥探/解析/落账全部收在自己身后）：

```java
package demo.demo05.gateway.metrics;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;

/**
 * 流式 usage 计量（计量域角色类）：透传流上挂"帧窥探"，捕获流式尾包的 usage 帧并按
 * gen_ai 语义约定落账。独立于转发编排——编排主类只需把上游流包一层。
 */
@Component
public class UsageMeter {

    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    public UsageMeter(MeterRegistry meterRegistry, ObjectMapper objectMapper) {
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
    }

    /** 包装上游透传流：只窥探不消费；正常完成落账、断连记"计量丢失"（ADR-006）。 */
    public Flux<DataBuffer> wrap(Flux<DataBuffer> body, GatewayContext ctx) {
        AtomicReference<Usage> usageRef = new AtomicReference<>();
        return body
                .map(buffer -> {
                    Usage parsed = peekUsageFrame(buffer);   // 只窥探不消费
                    if (parsed != null) usageRef.set(parsed);
                    return buffer;
                })
                .doOnComplete(() -> recordUsage(ctx, usageRef.get(), true))    // 正常完成落账
                .doOnCancel(() -> recordUsage(ctx, usageRef.get(), false));    // 断连：没拿到 usage 记丢失
    }

    /** 一次尾包 usage 帧的解析结果（嵌套 record，唯一消费者是本类）。 */
    record Usage(long promptTokens, long completionTokens) {}
}
```

类内**追加三个私有方法**（窥探、解析、落账——`GatewayContext` 与本类同在 metrics/ 目录，同包互引无需 import）。三个方法各有一条"职业操守"，先说破再看代码：**窥探绝不动原指针**——DataBuffer 是引用计数对象，`read()` 一口就把下游要的字节吃了，所以用 `duplicate()` 副本看一眼就还回去；**计量绝不断流**——解析失败只当"这笔没账"，坏的是账、不能是透传；**遗失只在非正常结束时记**——正常收尾但供应商没回 usage，不算遗失（人家可能就是不回传）：

```java
    /** Buffer 窥探：DataBuffer 是引用计数对象，不得消费（read 会移动读指针）。 */
    private Usage peekUsageFrame(DataBuffer buffer) {
        ByteBuffer bb = buffer.asByteBuffer().duplicate();   // 共享读指针副本：窥探不移动原指针，透传链路零感知
        byte[] bytes = new byte[bb.remaining()];
        bb.get(bytes);
        String frame = new String(bytes, StandardCharsets.UTF_8);
        // 双条件过滤：只有带 usage 字段的尾帧才值得走解析——普通 content 帧直接返回 null，零开销放行
        if (frame.contains("\"usage\"") && frame.contains("prompt_tokens")) {
            return parseUsage(frame);
        }
        return null;
    }

    /** SSE 尾帧形如：data: {"choices":[{"index":0,"delta":{"content":""},"finish_reason":"stop"}],"usage":{"prompt_tokens":120,"completion_tokens":34}} */
    private Usage parseUsage(String frame) {
        try {
            // 剥掉 SSE 的 "data:" 前缀再交给 Jackson：尾帧是唯一手工解析点（供应商流式协议无实体可直接映射）
            int idx = frame.indexOf("data:");
            String json = idx >= 0 ? frame.substring(idx + 5).trim() : frame;
            JsonNode usage = objectMapper.readTree(json).path("usage");
            if (usage.isMissingNode()) return null;
            return new Usage(usage.path("prompt_tokens").asLong(0),
                    usage.path("completion_tokens").asLong(0));
        } catch (JacksonException e) {
            // 解析失败按"无 usage"处理：计量缺失可容忍，绝不能因计量把透传流打断
            return null;
        }
    }

    /** gen_ai 语义约定（锚点见本步正文）；断连且无 usage → 记"计量丢失"，不估算（ADR-006）。 */
    private void recordUsage(GatewayContext ctx, Usage usage, boolean complete) {
        if (usage != null) {
            // input/output 两条计数分开设 series：按 gen_ai.token.type 维度拆分是语义约定要求，
            // 这样成本归因（input 计价 vs output 计价不同）不用解析计数名就能拉出来
            meterRegistry.counter("gen_ai.client.token.usage",
                    "assistant_line", ctx.assistantLine(),
                    "gen_ai.token.type", "input").increment(usage.promptTokens());
            meterRegistry.counter("gen_ai.client.token.usage",
                    "assistant_line", ctx.assistantLine(),
                    "gen_ai.token.type", "output").increment(usage.completionTokens());
        } else if (!complete) {
            // 只在"非正常结束且没拿到 usage"时记丢失：正常 [DONE] 但无 usage 不算丢失（供应商可能不回传）
            meterRegistry.counter("gateway.llm.usage.missed",
                    "assistant_line", ctx.assistantLine()).increment();
        }
    }
```

**ADR-006**：usage 以流式尾包帧为准；断连拿不到 usage 时记"计量丢失"事件并告警——**不做估算兜底**（估算数据进入财务报表后无法审计）。gen_ai 语义约定详见 [教程 02-SpringAI核心机制/04-结构化输出 §gen_ai 语义约定详解] 与 [教程 03-React前端与AgenticUI/03-Agentic-UI设计 §Token 计量指标体系]；`UsageMeter` 的嵌套 `Usage` record 只归因 input/output，若需把前缀缓存命中纳入成本归因，可对接 Spring AI 的 `org.springframework.ai.chat.metadata.Usage`（`getCacheReadInputTokens()/getCacheWriteInputTokens()`）。

**考考记账的细账**：完整跑完一轮，账上有没有 prompt/completion 两个数？再故意中途 Ctrl+C——丢掉的那笔，它记不记“计量丢失”？

**✅ 立即验证**：

```bash
# 完整跑完一轮（不中断），再查：
curl -s "http://localhost:8081/actuator/metrics/gen_ai.client.token.usage?tag=assistant_line:general"
```

预期输出（COUNT = input 120 + output 34 的合并总量，值 = 尾包 usage 帧的 token 数）：

```json
{"name":"gen_ai.client.token.usage","description":"","baseUnit":"","measurements":[{"statistic":"COUNT","value":154.0}],"availableTags":[{"tag":"gen_ai.token.type","values":["input","output"]}]}
```

分 token 类型核对（应分别等于尾包帧里的两个数字）：

```bash
curl -s "http://localhost:8081/actuator/metrics/gen_ai.client.token.usage?tag=assistant_line:general&tag=gen_ai.token.type:input"
# 预期：COUNT = 120.0（prompt_tokens）
```

断连断言（打一轮，看到首个 delta 后 Ctrl+C，再查）：

```bash
curl -s "http://localhost:8081/actuator/metrics/gateway.llm.usage.missed?tag=assistant_line:general"
# 预期：COUNT ≥ 1.0（ADR-006：记丢失，不估算）
```

失败排查：usage 恒为 0 → 供应商尾包 usage 帧未含 `prompt_tokens` 关键字（`peekUsageFrame` 匹配不到）或流被上游聚合分帧截断；断连后无 missed 计数 → 断连未走到 `doOnCancel`（客户端 keep-alive 假断连）。

### 步骤 7：模型路由（换助手线 = 换供应商）

**步骤进度 · 步骤 7/7**：收官——**路由台**开张。路由表按助手线定模型：从此“给旅游线换便宜模型” = 路由表改一行，三条助手线代码一行不动。这也是网关的最后一间房，至此满编。

**为什么**（三问）：①`ModelRoute`/`ModelRouter` 是干什么的？——前者是"一次路由决策的结果"（供应商、模型名、端点、密钥四元组）；后者是决策器，按助手线查路由表。②为什么此刻需要？——痛点三"供应商锁定"：v1 各模块写死 DeepSeek；有了路由表，"给旅游线换便宜模型"变成改一行配置。③为什么这么写？——路由表放在 `AtomicReference<Map>` 里整体替换而不是逐项改：读侧永远拿到一致的完整快照（不会读到改了一半的路由表）；`applyRoutes` 的注释预告了 v3 控制面下发——这里就是 03 篇控制面 HTTP 下发路由表的落点。**它该住哪个目录**：路由是独立于编排的决策角色，两类一起住 `route/` 目录（同包互引，无需 import）；`service/` 的编排主类消费它们时跨子包 import（见本步 LlmGatewayService 改造）。

`proxy` 整方法替换先行——请求体缓冲一次、路由决策、计数挂 model 标签、转发改道；它引用的路由类与构造器字段随后逐个补上。

`proxy` 方法**整方法替换为**（请求体缓冲一次：改写 model 字段需要完整 body——响应仍是 SSE 流，不缓冲）：

```java
    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String authorization, String requestedModel,
                                                        Mono<String> body) {
        GatewayContext ctx = GatewayContext.from(authorization, requestedModel);
        return body.flatMap(requestBody -> credentialVerifier.verify(ctx.credential())
                .flatMap(assistantLine -> {
                    ctx.setAssistantLine(assistantLine);
                    // ① 路由：按助手线查路由表（v2 本地表；v3 起控制面下发）
                    ModelRoute route = modelRouter.resolve(assistantLine, ctx.requestedModel());   // ★ 本步新增：路由决策（supplier/model/endpoint/key 四元组）
                    ctx.setResolvedModel(route.modelName());   // ★ 本步新增：归因标签 model 以路由改写结果为准
                    // ② 计数：model 标签本步挂上（以路由改写结果为准）
                    meterRegistry.counter("gateway.llm.requests",
                            "assistant_line", assistantLine,
                            "model", route.modelName(),   // ★ 本步新增：计数 model 标签——6a 版无此一行
                            "supplier", route.supplier())   // ★ 本步修改：原为 "supplier","deepseek" 写死——供应商随路由走
                            .increment();
                    // ③ 转发：注入真实供应商密钥（业务侧永远拿不到）
                    return Mono.just(ResponseEntity.ok()   // ★ 本步修改：原为单参 passthrough(requestBody)（本步方法已删除）——响应体在新方法里经路由改写 + 计量包装后返回
                            .contentType(MediaType.TEXT_EVENT_STREAM)
                            .body(usageMeter.wrap(
                                    fetchUpstream(route, rewriteModel(requestBody, route.modelName())),
                                    ctx)));
                }));
    }
```

`proxy` 引用的 `ModelRouter` 还不存在——路由两类登场。

`demo/demo05/gateway/route/ModelRoute.java`：

```java
package demo.demo05.gateway.route;

public record ModelRoute(
        String supplier,     // "deepseek" | "openai" | "ollama"
        String modelName,    // 供应商侧的模型名（可能被改写进 body）
        String endpoint,     // 供应商 API 端点
        String apiKey        // 供应商密钥——只存在于网关内存
) {}
```

`demo/demo05/gateway/route/ModelRouter.java`（与 `ModelRoute` 同落 `route/`，同包互引无需 import）：

```java
package demo.demo05.gateway.route;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

/** 模型路由：v2 读本地配置；v3 起改由 policy-service Push 下发（版本化）。 */
@Component
public class ModelRouter {

    // 路由 = 按"助手线"选供应商/模型/端点：归因标签（步骤 6）与路由共用 assistantLine 键，
    // 计量口径天然一致——这是"网关统一收口"带来的第二个红利（第一个是密钥）
    private final AtomicReference<Map<String, RouteSpec>> routes = new AtomicReference<>(Map.of(
            // AtomicReference 整表替换：读侧无锁 get()，写侧整表原子换新——不出现"半新半旧"的路由表
            "general", new RouteSpec("deepseek", "deepseek-chat", "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY"),
            "reading", new RouteSpec("openai", "gpt-4o-mini", "https://api.openai.com/v1", "OPENAI_API_KEY"),
            "travel", new RouteSpec("ollama", "qwen2.5:7b", "http://localhost:11434/v1", "OLLAMA_API_KEY")
    ));

    public ModelRoute resolve(String assistantLine, String requestedModel) {
        // 未注册助手兜底到 general 条目：网关永远给得出一条路由，"没有路由"不是可暴露状态
        RouteSpec spec = routes.get().getOrDefault(assistantLine, routes.get().get("general"));
        return new ModelRoute(spec.supplier(), spec.modelName(), spec.endpoint(),
                System.getenv(spec.keyEnvVar()));   // 密钥运行时读环境变量，不落配置/代码
    }

    /** v3 起由 policy-service 调用：版本单调 + 原子引用替换。 */
    public void applyRoutes(Map<String, RouteSpec> newRoutes) {
        // Map.copyOf 固化快照：下发方后续改动不会渗入已发布的路由表
        routes.set(Map.copyOf(newRoutes));
    }

    public record RouteSpec(String supplier, String modelName, String endpoint, String keyEnvVar) {}
}
```

> **初学者实操提示**：路由表里的 `ollama/qwen2.5:7b`（旅游线走本地模型）假设你本地跑着 ollama——`ollama pull qwen2.5:7b` 装好模型即可，OpenAI 兼容端点在 `http://localhost:11434/v1`，Key 随便填一个非空值（ollama 不校验）。没装 ollama 的话，学习态把 `travel` 那行改成 DeepSeek 或另一个你真实持有 Key 的供应商即可（比如把 `endpoint` 换成 `https://api.deepseek.com/v1`、`modelName` 换成 `deepseek-chat`、`keyEnvVar` 保持 `DEEPSEEK_API_KEY`）；真用 ollama 跑通的话，步骤 7 验证的标签就是 `qwen2.5:7b`/`ollama`，机制完全一样。路由表的结构与替换机制才是知识点，表内容随你的真实资源而定。

`demo/demo05/gateway/service/LlmGatewayService.java` **最终改造**，按序四块（`proxy` 整方法替换 → 路由两类补建 → 构造器块整块替换 → 类内追加两个方法；同时**删除** `UPSTREAM_CHAT` 常量与 `passthrough` 方法——固定上游被路由接管；`usageMeter.wrap` 的调用点随 `proxy` 替换同步更新，6b 的计量能力不回退）：

构造器块**整块替换为**（新增 `ObjectMapper` 与 `ModelRouter` 字段与参数——前者供 `rewriteModel` 改写请求体，后者是路由决策器；6b 起尾帧解析归 `UsageMeter`，编排类到本步才第一次需要 Jackson）：

```java
    private final WebClient webClient;
    private final CredentialVerifier credentialVerifier;
    private final MeterRegistry meterRegistry;
    private final UsageMeter usageMeter;
    private final ObjectMapper objectMapper;      // ★ 本步新增：rewriteModel 改写请求体用
    private final ModelRouter modelRouter;        // ★ 本步新增：路由决策器（route/ 角色目录）

    public LlmGatewayService(WebClient.Builder webClientBuilder,
                             CredentialVerifier credentialVerifier,
                             MeterRegistry meterRegistry,
                             UsageMeter usageMeter,
                             ObjectMapper objectMapper,   // ★ 本步修改：原为四参构造器——追加 ObjectMapper（rewriteModel 用）+ ModelRouter
                             ModelRouter modelRouter) {
        this.webClient = webClientBuilder.build();
        this.credentialVerifier = credentialVerifier;
        this.meterRegistry = meterRegistry;
        this.usageMeter = usageMeter;
        this.objectMapper = objectMapper;   // ★ 本步新增：Jackson 在本步才第一次进编排类（6b 解析归 UsageMeter）
        this.modelRouter = modelRouter;   // ★ 本步新增：路由决策器装配
    }
```

（import 补 `demo.demo05.gateway.route.ModelRouter` 与 `demo.demo05.gateway.route.ModelRoute`——路由两类落 route/ 角色目录，service 跨子包引用需显式 import；另补 `tools.jackson.databind.ObjectMapper`、`tools.jackson.databind.JsonNode`、`tools.jackson.core.JacksonException`——Jackson 三件在本步才进编排类。）

类内**追加**两个方法（`fetchUpstream` 接管转发、`rewriteModel` 承担模型名改写；`UPSTREAM_CHAT` 常量与 `passthrough` 方法在本步**整体删除**）：

```java
    private Flux<DataBuffer> fetchUpstream(ModelRoute route, String body) {   // ★ 本步新增：接管原 passthrough 的转发（路由感知版，endpoint/key 随 route）
        return webClient.post()
                // endpoint 来自路由表：网关对"上游是谁"零硬编码——换供应商只改路由数据
                .uri(route.endpoint() + "/chat/completions")
                .headers(h -> h.setBearerAuth(route.apiKey()))   // 供应商 Key 只在网关出网时出现
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToFlux(DataBuffer.class);
    }

    /** 路由可能把模型名改写成供应商侧的名字（如 whatever → deepseek-chat）；非 JSON 原样透传。 */
    private String rewriteModel(String originalBody, String modelName) {   // ★ 本步新增：整方法——请求体 model 改写（v2 原样透传 body，无此逻辑）
        try {
            JsonNode root = objectMapper.readTree(originalBody);
            if (root.isObject()) {
                ((ObjectNode) root).put("model", modelName);
                return objectMapper.writeValueAsString(root);
            }
        } catch (JacksonException e) {
            // 非 JSON（或空体）：原样透传，路由只换 endpoint/key
        }
        return originalBody;
    }
```

（import 补 `tools.jackson.databind.node.ObjectNode`。）

**考考路由的改写**：请求里 model 故意写个“whatever”——模型最后收到的名字是谁定的？标签落出路由表指定的 model/supplier = 路由生效。

**✅ 立即验证**（按实操提示把 `travel` 行改为真实可用的供应商后）：

```bash
export CRED_TRAVEL=$(curl -s -X POST http://localhost:8081/demo05/gateway/credentials \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","longTermKey":"'"$GATEWAY_ADMIN_KEY"'"}' \
  | sed -E 's/.*"value":"([^"]+)".*/\1/')

# model 随便写——body 里的 model 已被路由改写（rewriteModel）
curl -s -N -X POST "http://localhost:8081/demo05/gateway/chat/completions" \
  -H "Authorization: Bearer $CRED_TRAVEL" -H "Content-Type: application/json" \
  -d '{"model":"whatever","messages":[{"role":"user","content":"你好"}],"stream":true}' > /dev/null

curl -s "http://localhost:8081/actuator/metrics/gateway.llm.requests?tag=assistant_line:travel"
```

预期输出（`model`/`supplier` 标签 = 路由表指定值，即"换助手线 = 换供应商"已生效）：

```json
{"name":"gateway.llm.requests","description":"","baseUnit":"","measurements":[{"statistic":"COUNT","value":1.0}],"availableTags":[{"tag":"model","values":["deepseek-chat"]},{"tag":"supplier","values":["deepseek"]}]}
```

业务侧补测：把 yaml 的 `chat.model` 改为 `default`（或任意值）重启，再跑步骤 5 的 `/demo05/chat`——照常出 SSE（model 由网关改写，业务侧写什么无所谓）。

失败排查：502 → 供应商 endpoint/Key 环境变量名与 `RouteSpec.keyEnvVar` 不一致；model 标签仍为空 → proxy 没换到带 `requestedModel` 参数的新签名或 `setResolvedModel` 漏调。

**一问自查**：路由表为什么用 `AtomicReference` 整表替换，而不是逐项改？（答不上 → 回看步骤 7 三问：读侧永远拿到一致的完整快照，不会读到改了一半的表——这也是 v3 控制面下发的落点）
## 5. 学习态 → 生产态迁移清单

步骤流里每一步的代码与生产态逐字节相同——搬家那天最重的体力活，是改配置里的门牌号。拆分只有五个动作：

| # | 动作 | 说明 |
|---|------|------|
| 1 | `gateway` 包整体搬入独立工程 | controller/service/auth/error/route/metrics 六个子包全部原样带走（含包内 import），独立端口启动 |
| 2 | 业务侧 base-url：`http://localhost:8081/demo05/gateway` → `http://gateway-host:port/demo05/gateway` | 只换主机端口，路径前缀不变；Java 代码零变更——ADR-005 的兑现（步骤 5 只改过一次 yaml，这次是第二次也是最后一次） |
| 3 | 密钥分布收紧 | 业务进程 env 只剩 `GATEWAY_ADMIN_KEY`（+短期凭证）；供应商 Key 只在网关进程（验收标准 3） |
| 4 | `/actuator/metrics` 改从网关进程查 | 计量端点随 gateway 包走；Prometheus 抓取 v5 引入 |
| 5 | 验证断言原样适用 | 步骤 3-7 的"拒绝三分支/签发/自环/计量/路由"流程在生产态一模一样，只是网关换了个地址 |

**一问自查**：拆分那天，业务侧的 Java 代码要改几处？（零处——只换 base-url 的门牌号；回看 §2 拆分缝与本表第 2 条）

## 6. 验收标准（v2 收口）

验收不认自我感觉，只认接口事实——六项全部能拿 curl 和指标端点当庭对质：

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 收口完整性 | 供应商账单调用量 = 网关计量总量（误差 < 1%，usage 丢失率 < 0.1%） |
| 2 | 归因报表 | 按助手线/模型/供应商三个维度的日报自动生成 |
| 3 | 密钥安全 | 业务进程（含其内存 dump）不含任何供应商 Key；Key 轮换不影响业务 |
| 4 | 流式计量 | 流式调用（含中途断连）均有计量或计量丢失事件 |
| 5 | 路由生效 | 旅游线路由到本地 ollama（零边际成本）、通用线路由到 DeepSeek，按配置即时切换 |
| 6 | 无阻塞 | 网关转发链路零 block（人工核对：`proxy`/`fetchUpstream`/`UsageMeter.wrap` 上无 `.block()`/`Thread.sleep()`；接口判据：curl 流式响应首个 delta 秒级可见、无整段聚合后一次性吐出） |

### 6.1 全篇回归验证

各步 `✅ 立即验证` 通过后，做跨验收项的整体回归：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 按步骤 5 改 yaml 指向网关，跑一轮 `/demo05/chat`（assistantLine=travel） | 端到端 SSE 正常；`gateway.llm.requests` 按 travel 归因（业务侧零代码变更，验收项 1/5） |
| 2 | 对比当日供应商账单与 `gen_ai.client.token.usage` 汇总 | 误差 < 1%；`usage.missed` 占比 < 0.1%（验收项 1/4） |
| 3 | 检查业务进程环境与 heap | 无供应商 Key 明文（只有 15 分钟短期凭证，验收项 3；对照 §5 迁移清单第 3 条） |
| 4 | 按 assistant_line/model/supplier 三标签查 `/actuator/metrics` | 三维均可出数（验收项 2）；生产态接 Prometheus 后同样三标签聚合（v5） |

失败排查：账单对不平 → 优先查 `usage.missed` 与非流式路径未计量；业务进程出现供应商 Key → 业务侧 yaml 未按步骤 5 替换 api-key。

**一问自查**：账单对不上时，第一嫌疑人是哪个计数器？（`gateway.llm.usage.missed` 与非流式路径未计量——回看本节失败排查与步骤 6b）

## 7. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-005 | 网关对外暴露 OpenAI 兼容协议 | 业务侧（platform 包）零代码变更完成迁移（步骤 5 实证）；未来换网关实现（LiteLLM/Higress）也平滑 |
| ADR-006 | usage 计量以"流式尾包帧"为准，缺失时记丢失事件并告警 | 不做估算兜底——估算数据进入财务报表后无法审计（步骤 6b 的 `UsageMeter`） |
| ADR-007 | 短期凭证 15 分钟 | 与教程 02-SpringAI核心机制/07-MCP协议 的 Credential Vault 方案闭环（本版本网关侧换取真实 Key），权衡安全时效与签发开销（步骤 4 的 `TTL_MILLIS` 常量） |

### 7.1 一问自查

**一问自查**：ADR-006 为什么宁可记"计量丢失"并告警，也不做估算兜底？（答不上 → 回看 ADR-006 理由：估算数据进入财务报表后无法审计——账可以缺，不可以假）

## 8. v2 的痛点（驱动下一迭代）

网关把**数据面**收得井井有条，可平台的**运行方案**（配置与策略）还散落各处——三件麻烦接连压到案头：

1. **配置三处漂移**：模型路由表在网关本地（步骤 7 的 `ModelRouter`）、人设台词在各线卡装配类（01 篇步骤 5 的 `Tr/Ge/RdAssistantConfig`，编译期 Bean）、工具开关靠请求体 `enabledTools` 手工约定（01 篇步骤 5）——改一句提示词要改装配类重新构建发版，三个地方互相不知道对方的存在
2. **策略无版本**：上周改的提示词把旅游助手的推荐风格改崩了，想回滚——发现没有历史版本
3. **变更无灰度**：任何配置变更都是"全量即时生效"，出问题只能靠手速回改

这些痛点指向一件事：配置与策略需要**集中管理、版本化、可灰度**——**Control Plane 建设**。→ [03-ControlPlane建设.md](03-ControlPlane建设.md)

## 9. 合上书之前

**金句收束**：网关同院，调用异门——今天绕的一跳，就是明天拆分时省下的全部；密钥收口一间房，一次调用一笔账。

**合上书自测**（答不出的，括号里有回看锚点）：

1. 业务侧从直连 DeepSeek 切到网关，Java 代码改了几行？（零行，只改 yaml 的 base-url 与 api-key——回看步骤 5 与 ADR-005）
2. 验签比较为什么用 `MessageDigest.isEqual` 而不是 `String.equals`？过期判断为什么放在验签之后？（常量时间比较防时序侧信道；先确认未篡改再看时间——回看步骤 3 三问）
3. 客户端中途断连，那笔没拿到的 usage 怎么记账？为什么不做估算？（记 `gateway.llm.usage.missed`；估算进财务报表无法审计——回看步骤 6b 与 ADR-006）
4. 请求里 model 写成任意值，为什么也能路由成功？（`rewriteModel` 按路由表改写 body 里的模型名，归因标签以改写结果为准——回看步骤 7）
5. 将来网关搬出应用独立部署（拆独立进程），调用方要改什么？（只有 base-url 的主机端口，调用格式一字不改——回看 §2 拆分缝与 §5 迁移清单）

**下一钩子**：网关把账记得井井有条，但三件麻烦已压到案头——路由表锁在网关本地、提示词散在各处常量里、改错一次只能全量硬着陆。运行方案需要集中管理、版本化、可灰度：**Control Plane 建设**。下一站 [03-ControlPlane建设.md](03-ControlPlane建设.md)。


## 变更史

- 2026-10-03 新增 §1.2「本篇接口与数据流转全景」（全景双图规范推广，样板见 01 篇 §1.4）：① **图①接口时序图**（2760×1388）——4 个阶段（启动装配 / 换凭证 / 对话主链 / 查账），9 个参与者；细粒度调用（`CredentialIssuer.issue`、`ModelRouter.resolve`、`UsageMeter.wrap`）收进 `Note` 以控宽度（14 参与者 → 4272px 太宽，合并 + 转 Note 后 2760px）。② **图②数据流转因果图**（2670×1498，比例 1.78）——21 节点：业务侧主链 + `gateway` 包（含 `LlmGatewayController/Service`、`CredentialVerifier`、`GatewayContext`、`ModelRouter`、`UsageMeter`、`CredentialIssuer/Controller`）+ 上游/Actuator + 四个痛点 + `NEXT`；`CV ~~~ GC ~~~ MR` 竖排消掉三处标签相碰。③ 新增**五端点速查表**（换凭证 / 网关透传 / 业务侧对话 / 出站上游 / actuator 指标）与两图读法段。签名逐条回本文代码块核对（`LlmGatewayService.proxy(authorization, requestedModel, body)`、`CredentialController` 的 `IssueRequest`、`UsageMeter.wrap`、`ModelRouter.resolve` 等）。结构自检 + mermaid 审计双 0。
- 2026-10-02 案例素材复查（用户指令「检查并修改案例与 mock 数据，使用中国特色案例」）：§8 "三张工单接连开到案头"与篇末「下一钩子」"三张工单已压到案头"改为"三件麻烦接连压到案头"/"三件麻烦已压到案头"（清除客服工单场景残留术语，与个人开发者场景一致）。本篇无景点/供应商类业务素材，其余零变更。
- 2026-10-02 承接新基调对齐（01 篇工具层架构重构后口径差清理）：① 对 01 篇的回指逐处更新——ChatConfig 路径改 `platform/common/config/`（实码口径）、"三份 Key 散三处"改"供应商 Key 直连业务进程写死在配置"（v1 单体一份配置）、§8 痛点 1"系统提示词在 ChatService switch（步骤 3）"改"人设台词在线卡装配类 Tr/Ge/RdAssistantConfig（步骤 5，编译期 Bean）"；② 步骤 5 预期输出补 `data:{}` 尾帧（01 篇 Done 事件经网关透传）；③ 修复漏网变量：步骤 7 验证 curl `$CRED_DA` → `$CRED_TRAVEL`（场景重写 da→travel 的残留）。网关本体代码/图/验证步骤零变更。
- 2026-10-02 图表增强批次（用户指令「看图为主」）：步骤 5 补自环全链路图（业务→loopback→验签→改写→出网→SSE 回流）；步骤 3 补验签三条死路判定图（格式/签名/过期三连闸）。叙述与代码零变更，纯增图。
- 2026-10-02 场景整体重写（批 2，用户裁定「个人开发者的对话机器人平台」）：§1.1 交接仪式故事章重写为「收口改造：全平台的模型调用，从此只走网关」（岗位对照表/核心转念/全景图全量白话直叙化，军事隐喻清零）；三条业务线→三条助手线（curl 值/路由表键/归因标签值 da→travel、cs→general、km→reading）；路由表生产态示例 vllm/internal-chat→ollama/qwen2.5:7b（localhost:11434，Key=OLLAMA_API_KEY），兜底条目 km→general；步骤 5 预期输出「数据分析助手」→「旅游助手」，curl 去除 userId（06 篇才引入）；补结构名场景化漏网：setBusinessLine→setAssistantLine、局部变量 bizLine→assistantLine；§8 痛点与篇末三件套白话化。技术层零回退：代码逻辑/36 处 ★ 标注/验证步骤/ADR/验收表结构原样（除上述命名漏网补齐与路由表场景值）

- 2026-10-01 步骤内特性驱动重排（铁律六之二整改，2026-10-01 用户裁定"步骤内也要入口先行"）：步骤 3/4/6a/6b/7 代码块顺序反转为"入口先行 → 被编译器推着补依赖"（3：Service 整类替换→Verifier→Controller 替换→GatewayError；4：CredentialController→CredentialIssuer→passthrough 收口；6a：chat 方法替换→构造器→GatewayContext→proxy；6b：passthrough 替换→构造器→UsageMeter 骨架→三私有方法；7：proxy 替换→路由两类→构造器→追加两方法，导语"按序三块"改四块），每处补"缺什么下一步补什么"衔接句。技术层零回退：全部代码块（含 36 处 ★ 标注）/curl/预期输出/时序图逐字节不变，双自检 0 发现
- 2026-09-28 生动化改版（重档·场景故事档位，主线题材：军事战争宇宙——参谋部与前线）：新增 §1.1 军情处交接仪式故事章（角色对照表 + 核心转念"署设营内，军令异门——今天绕的一跳，就是明天拆分时省下的全部" + 开场全景 Mermaid 横版图 + 类比失效声明）与步骤 6b 窥探分支图（中段补图，S21）；定位块术语律瘦身 + 时长预告（7 步 8 验）；§1 痛点行与 §8 痛点症状句化；步骤流节拍化（8 处战场进度锚点 + 8 处考考它场景句 + 7 处一问自查 + 步骤 6b 金注释上提，S11/S16/S18）；篇末三件套（金句/自测 5 问/下一钩子，S17），原四处"本节核对"按 S08 并入一问自查。技术层零回退：代码块（含 36 处 ★ 标注）/curl/预期输出原文/文件路径标注/验收表/ADR 卡/交叉引用锚点与改版前逐字节一致。特性驱动排序核验（铁律六之二）：7 步（6a/6b）顺序合格未重排——透传入口先行，验签/签发/计量/路由只在各自步骤出现，actuator 基建随第一个计量特性引入（步骤 1），无"基建开步"与"组件分层铺"；步骤切分维持原状，仅补场景归属标注（进度锚点）与本核验条目。
- 三条痛点均能由 03 篇 Control Plane 解答（配置集中/版本化/灰度）；`applyRoutes` 路由表写入点（步骤 7）就是控制面下发路由表的落点。
- 2026-10-01 行文整改（治理术语去泄漏+诙谐化）：叙述层增量，代码块/图零变更