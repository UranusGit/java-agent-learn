# 项目 05：对话机器人平台 — 11-平台能力开放与 API 市场

> **定位**：平台从"三助手线定制承接"转向"能力商品化"——助手线**自助接入**（声明式配置 + SDK 风格客户端，接入周期从两周压到一天）、能力**目录化**（API 市场：有什么能力、SLA 几级、怎么计费、评分如何）、对外**受控开放**（开放网关：API Key / 短期开放凭证双轨）。v3 的注册中心、v6 的配额归因在本迭代被重新组装成"市场"。本篇遵循全项目「学习态」口径（[00-需求分析与架构设计 §3.1]）：生产态的双新增（独立进程 **open-gateway** + 独立依赖 jar **agent-sdk**）在学习态落为**同一个 `demo.demo05` 工程里的 `open/` 包**（组件级一级包，包内 `controller/` + `filter/` + `registry/` + `accessor/` + `catalog/` + `service/` + `config/` 功能目录一级平铺，按**"类名后缀定目录"的包组织约定**分两层组织：第一层固定后缀即目录——`*Service` 收 `service/`（编排主类 `OpenCapabilityService` + 凭证签发 `OpenCredentialService`）、`*Registry` 收 `registry/`（`AccessorRegistry`）、`*Filter` 收 `filter/`（`ApiKeyAuthWebFilter`）；第二层非固定后缀角色类按语义域聚合——`accessor/`（身份 `Accessor`）、`catalog/`（市场货架 `CapabilityCard` + `CapabilityDirectory`）。同进程 8081，路由 `/demo05/open/**`）与 **assistant 包新增的 `Rc` 前缀 SDK 风格客户端类**（平铺进既有功能目录并新增 `client/`/`credential/`/`properties/` 角色目录：门面 `RcOpenAgentClient` 落 `client/`、续期器 `RcCredentialRefresher` 落 `credential/`、声明式配置 `RcSdkProperties` 落 `properties/`，与 Tr/Ge/Rd 同一前缀纪律；生产态 = 独立 jar agent-sdk，学习态不造 jar，自动装配机制完整讲解见步骤 5）。**SDK 门面 / 凭证续期 / SLA 策略 / 开放网关鉴权代码完整可手写（一行不省略）**；OAuth 轨保留概念讲解并按铁律 0 标注（本地仓库未下载相关 jar，不得写成真实 API）。
>
> **本篇组织 = 步骤流**：7 个步骤，每步一小段代码（单块 ≤50 行）+ `✅ 立即验证`（完整 curl / 日志 grep + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现；已有类的增量演化（如 `AccessorRegistry` 随轨道逐次加方法）都显式标注"本步新增"。**跨"微服务"包通信一律 HTTP**（open → toolhub/gateway/platform 全部走对方 controller 端点，消费方用声明式 `@HttpExchange` 客户端接口 + 镜像 record，包间零 Java 依赖）。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/11-安全与权限控制 §API Key 与 OAuth]、[教程 04-企业级架构主干/00-管控分离架构 §控制面职责]、[教程 04-企业级架构主干/06-多租户隔离与资源治理 §配额分级]；凭证链前置见 [02-LLM网关独立.md 步骤 3/4]，目录前置见 [04-工具服务化与注册中心.md 步骤 1a]，受信头链路见 [06-多助手隔离与资源治理.md 步骤 2]」


## 1. 需求与上一版痛点（四问）

v10 一句话：平台开张——能力摆上货架、接入改成自助、对外开放装上门禁。四问照例先答：

| 问 | 答 |
|----|----|
| **新增了什么需求** | 5 个新助手（旅行攻略/日常记账/法务查询/健身打卡/学习督工）**自助**接入平台；能力有公开目录（搜得到、看得到 SLA 与价格）；调用方按 SLA 分级获得差异化保障；朋友的系统（rc 菜谱 bot 等）经**受控通道**使用部分能力 |
| **影响了哪些模块** | 新增 `open/` 包（能力目录 + 开放网关 + 接入方治理，生产态 = 独立进程 open-gateway）与 assistant 包新增 `Rc` 前缀类（首条"自助接入"试点线，平铺进既有 controller/service/config 功能目录并按角色新增 `client/`（门面 `RcOpenAgentClient`）/`credential/`（续期器 `RcCredentialRefresher`）/`properties/`（声明式配置 `RcSdkProperties`），生产态 = 业务侧依赖 jar agent-sdk）；`controlplane` 包增补 SLA 分级三件（SlaTier / SlaPolicy 落新增 `sla/` 策略角色目录，MarketPolicyController 进既有 controller/ 目录）；`platform`、`toolhub`、`gateway` **零改动**——开放网关是新增入口，经 HTTP 复用既有能力；控制面 prompt 部分不变（能力市场只卖"入口"，不卖 Prompt 资产） |
| **架构如何演进** | 平台入口从"内网直连 + 人肉对接"演进为"SDK 声明式 + 目录自助 + 开放网关分级鉴权"；治理对象从"助手线"泛化为"接入方"（内部助手线 + 外部朋友接入同一模型） |
| **上一版痛点是什么** | 接入靠人肉对接（每个一周起）；能力没有目录——新助手线不知道 todo-query 能不能用、怎么用；无 SLA 承诺——故障时"谁先恢复"靠喊；对外没有受控通道，合作伙伴要走"内网穿透+共享 Key"的野路子 |

| v9 痛点 | 本次迭代对策（落点 = 步骤） |
|---------|-------------|
| 接入周期一周起、人肉对接成瓶颈 | SDK 风格客户端：声明式配置 + 凭证自动续期，一天自助接入（步骤 4-5） |
| 能力不可见、重复问询 | 能力目录：市场货架视图（能力/SLA/价格/评分，步骤 2） |
| 无 SLA 承诺、故障互相扯皮 | 金/银/铜三级 SLA，映射到资源保障策略（步骤 6） |
| 对外开放无受控通道 | 开放网关：API Key（简单场景）+ 短期开放凭证（内部助手线）（步骤 1/3/4） |

**先答三问（整个 open 包）**：①它是干什么的？——平台的"前台"：把 v2-v9 沉淀的能力（对话/工具/检索）包装成**可被发现的商品**（目录）、**可被自助消费的商品**（SDK 风格客户端）、**可被受控售卖的商品**（开放网关鉴权与配额）。②为什么此刻才需要？——v9 之前平台只有 3 条"亲生"助手线，接不接入、怎么接入都是平台团队和业务团队一对一谈判的事，"商品化"没有对象；v9 之后能力分层（任务档位）、成本可归因（计量）、工具有目录（注册中心），商品化的**原材料**才齐了。③为什么是"网关 + SDK"两个东西？——因为接入方有两类且诉求相反：内部助手线要的是**开发体验**（一份配置、一个门面类就能用），外部合作伙伴要的是**安全边界**（不能进内网、只能调订阅的能力、密钥可单点吊销）。一个组件同时讨好两类人必然两头不讨好，所以拆成 SDK 风格客户端（对内体验）与开放网关（对外边界），生产态它们甚至不在同一信任域里。

### 1.1 本节核对（四问）

- 四问完整；对策落点全部对应本篇步骤：SDK→步骤 4-5、目录/SLA→步骤 2/6、开放网关→步骤 1/3/4、市场运营→步骤 7。
- 「影响了哪些模块」的包名与本工程实际结构一致：`toolhub`（[04-工具服务化与注册中心.md 步骤 1a]）、`controlplane`（[03-ControlPlane建设.md]、[06-多助手隔离与资源治理.md 步骤 3]，SlaTier/SlaPolicy 落其新增 `sla/` 角色目录、MarketPolicyController 进既有 controller/ 目录）。

### 1.1 本篇接口与数据流转全景（动手前先扫一眼）

本节几组图回答动手前你最想先知道的几件事：**平台对外开了哪些市场端点**（图 ① 接口时序）、**一次三方调用怎么从 open 层穿到内部能力**（图 ② 数据流转因果）、**一条 curl 从 API Key 进门到 SSE 帧回来，中间换了几次凭证**（图 ③ 全流程数据图）。本篇把平台从"自用"变成"可被接入"：**能力目录**（有什么可卖）、**接入方注册**（谁在买）、**开放凭证**（凭什么调）、**SLA 分级**（服务到什么程度）。

**图 ① 接口时序图**——一次三方调用的完整往返，外加市场与治理两条支线：

```mermaid
sequenceDiagram
    autonumber
    actor E as 外部接入方
    participant AKF as ApiKeyAuthWebFilter
    participant OGC as OpenGatewayController
    participant AR as AccessorRegistry
    participant CD as CapabilityDirectory
    participant OCS as OpenCapabilityService
    participant OCV as OpenCredentialService
    participant PC as PlatformChatClient
    participant GW as GatewayCredentialClient
    participant ACT as Actuator

    Note over E,ACT: 阶段 ① 装配期：能力目录、接入方注册表、三个 @HttpExchange 客户端就位（一次性）
    E->>OGC: 阶段 ② 逛市场 GET /demo05/open/catalog
    OGC->>CD: catalog()
    CD-->>OGC: List⟨CapabilityCard⟩（能力类型 / 服务方 / 计价 / 健康分）
    OGC-->>E: 能力卡片清单
    E->>OCV: 阶段 ③ 换开放凭证 POST /demo05/open/credentials（accessorId + longTermKey）
    OCV-->>E: OpenCredential(value, expiresAt)
    E->>AKF: 阶段 ④ 调用能力 POST /demo05/open/v1/agent/chat（API Key 头 + 消息体）
    AKF->>AR: find(apiKey)
    AR-->>AKF: Accessor（有效 / 已吊销）
    Note over AKF: 未注册或已吊销 → 401；正常 → 放行
    AKF->>OGC: 放行
    OGC->>OCS: chat(OpenChatRequest)
    OCS->>GW: 换内部网关凭证（@PostExchange /gateway/credentials）
    GW-->>OCS: 内部短期凭证
    OCS->>PC: 转发到内部对话入口（@PostExchange /demo05/chat）
    PC-->>OCS: SSE 帧
    OCS-->>OGC: SSE 帧
    OGC-->>E: SSE 帧（逐段透传）
    E->>OGC: 阶段 ⑤ 反馈 POST /demo05/open/v1/feedback
    OGC-->>E: 受理（反馈进入能力健康分计算）
    Note over E,AR: 阶段 ⑥ 管理面：POST /demo05/open/management/accessors/{id}/revoke-key 吊销后立即失效
    Note over OGC,ACT: 阶段 ⑦ SLA 分级（GOLD/SILVER/BRONZE）影响准入与限流档位，压力演练开关在控制面
```

四段读法：

- **open 包是唯一对三方暴露的一层**：`/demo05/open/**` 之外的所有端点（`/demo05/chat`、`/toolhub/**`、`/controlplane/**`）对三方一概不可见。**这不是靠约定，是靠路径空间**——将来 open 层独立部署时，网关只放行这一个前缀即可。
- **一次调用要换两次凭证**：三方先用自己的长期密钥换 `OpenCredential`（开放凭证），open 层再拿它换**内部网关凭证**（`GatewayCredentialClient`）才能调 platform。**两次换证不是多余**：外部凭证的信任域是"接入方 ↔ 平台"，内部凭证的信任域是"服务 ↔ 服务"，混用会让三方凭证长驱直入到内部链路（痛点二）。
- **转发而不是直连**：open 层调 `/demo05/chat` 走的是**和普通用户完全相同的入口**（`PlatformChatClient` → `POST /demo05/chat`）。**为什么不让 open 层直接调 `ChatService`**：一旦直连，open 层就会绕过 06 篇的命名空间隔离、配额与准入——**内部治理必须在同一条链路上生效**。
- **阶段 ⑥⑦ 是市场治理的两端**：管理面吊销 Key（立即失效），控制面调 SLA 档位（`GOLD`/`SILVER`/`BRONZE` 影响准入与限流）。**先有市场、后有治理**——这是本迭代的顺序，也是真实平台化的顺序。

本篇新增或消费的端点共八组：

| # | 接口组 | 归属 | 入参 | 出参 | 作用 |
|---|---|---|---|---|---|
| ① | `GET /demo05/open/catalog` | open（三方可见） | 无 | 能力卡片清单（类型 / 服务方 / `PriceLine` / `HealthScore`） | **能力市场目录** |
| ② | `POST /demo05/open/v1/agent/chat`（SSE） | open（三方可见） | API Key + `OpenChatRequest` | SSE 帧（逐段透传） | 开放对话端点 |
| ③ | `POST /demo05/open/v1/feedback` | open（三方可见） | `FeedbackRequest`（`capabilityId` + `upvote`） | — | 反馈，进 `HealthScore` 计算 |
| ④ | `POST /demo05/open/credentials` | open（三方可见） | `IssueCredentialRequest`（`accessorId` + `longTermKey`） | `OpenCredential(value, expiresAt)` | 换开放凭证 |
| ⑤ | `POST /demo05/open/management/accessors/{accessorId}/revoke-key` | open（管理面） | `RevokeRequest`（`apiKey`） | — | **吊销 API Key**，立即失效 |
| ⑥ | `POST /demo05/assistant/rc/chat`、`GET /demo05/assistant/rc/catalog` | assistant/rc（接入方示例） | `ChatRequest`（`sessionId` / `userId` / `message`） | SSE 帧 | 接入方示例线（SDK 用法示范） |
| ⑦ | `GET /demo05/controlplane/policy/market/sla`、`POST /market/sla/pressure/{onOff}` | controlplane | — / 压力开关 | SLA 分级视图 | 市场 SLA 与压力演练 |
| ⑧ | 内部三客户端：`/gateway/credentials`、`/demo05/chat`、`/toolhub/tools` | open → 内部 | 各端点的原生入参 | 各端点的原生出参 | **开放层到内部能力的 HTTP 缝**（`@HttpExchange` 声明） |

**图 ② 数据流转因果图** —— 时序图答"谁跟谁说话"，这张答"**三方请求的数据怎么从外到内穿过去**"。读法同前：**一个节点就是一次调用**（服务名 · 方法名(入参) → 返回值），**一根箭头就是一次交接**。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"wrappingWidth": 320, "nodeSpacing": 12, "rankSpacing": 20}}}%%
flowchart TB
    EXT["外部接入方（三方 Agent / 应用）"]
    Q1["痛点一·平台能力只能自己用"]
    Q2["痛点二·人情接入没有门槛与账"]
    Q3["痛点三·服务质量没有分级"]
    EXT ~~~ Q1 ~~~ Q2 ~~~ Q3

    subgraph ZONE["单应用 demo.demo05 · 端口 8081"]
        direction TB
        subgraph OPEN["open 包（能力开放面：唯一对三方暴露的一层）"]
            direction TB
            AKF["ApiKeyAuthWebFilter<br/>filter(exchange, chain)<br/>→ 校验 API Key 与接入方状态"]
            OGC["OpenGatewayController<br/>GET /demo05/open/catalog<br/>POST /demo05/open/v1/agent/chat（SSE）<br/>POST /demo05/open/v1/feedback<br/>POST /demo05/open/credentials"]
            OCS["OpenCapabilityService<br/>chat(OpenChatRequest) → SSE 帧"]
            CD["CapabilityDirectory<br/>catalog() → List⟨CapabilityCard⟩<br/>CapabilityType：CHAT / TOOL / RETRIEVAL"]
            AR["AccessorRegistry<br/>find(apiKey) → Accessor<br/>revoke(accessorId)"]
            OCSV["OpenCredentialService<br/>issue(accessorId, longTermKey)<br/>→ OpenCredential"]
            OAC["OpenAccessAdminController<br/>POST /demo05/open/management<br/>/accessors/{id}/revoke-key"]
        end
        subgraph RC["assistant/rc 包（接入方示例 SDK）"]
            direction TB
            RCC["RcAssistantController<br/>POST /demo05/assistant/rc/chat（SSE）<br/>GET /demo05/assistant/rc/catalog"]
            RCR["RcCredentialRefresher<br/>@Scheduled 到期前换新凭证"]
            RCO["RcOpenAgentClient<br/>经 OpenGatewayApi 调开放端点"]
        end
        subgraph INNER["内部能力面（被 open 层调用）"]
            direction TB
            GWC["GatewayCredentialClient<br/>@PostExchange /gateway/credentials"]
            PCC["PlatformChatClient<br/>@PostExchange /demo05/chat"]
            THP["ToolhubProbeClient<br/>@GetExchange /toolhub/tools"]
        end
        subgraph SLA["controlplane 包（市场 SLA）"]
            direction TB
            MPC["MarketPolicyController<br/>GET /controlplane/policy/market/sla<br/>POST /market/sla/pressure/{onOff}"]
            SLP["SlaPolicy<br/>SlaTier：GOLD / SILVER / BRONZE"]
        end
    end

    NEXT["下一步：12 混沌工程与容量治理"]

    EXT <-->|"① API Key + 能力调用（SSE）"| AKF
    AKF -. "② 鉴权通过" .-> OGC
    OGC -. "查接入方" .-> AR
    OGC <-->|"③ catalog() · 能力卡片"| CD
    OGC <-->|"④ chat(request) · SSE 帧"| OCS
    OGC <-->|"⑤ issue(...) · OpenCredential"| OCSV
    OAC -. "⑥ 吊销 Key" .-> AR
    RC <-->|"⑦ 示例接入"| OGC
    RCC -. "经 RCO 调用" .-> RCO
    RCR -. "定时换凭证" .-> OCSV
    OCS <-->|"⑧ 转发到内部对话入口"| PCC
    OCS <-->|"⑨ 换内部网关凭证"| GWC
    CD -. "⑩ 探测工具能力" .-> THP
    MPC <-->|"⑪ SLA 分级查询 / 压力演练开关"| SLP
    SLP -. "⑫ 影响准入与限流档位" .-> AKF
    Q1 -. "逼出：能力目录 + 开放端点" .-> OGC
    Q2 -. "逼出：API Key + 接入方注册" .-> AR
    Q3 -. "逼出：SLA 分级" .-> SLP
    CD -. "收官" .-> NEXT

    style ZONE fill:#f7f9f4
    style OPEN fill:#eef3fb
    style RC fill:#f3f9ff
    style INNER fill:#fdf6e8
    style SLA fill:#fdeaea
    style Q1 fill:#f5e8e8
    style Q2 fill:#f5e8e8
    style Q3 fill:#f5e8e8
    style NEXT fill:#eef3fb
    OAC ~~~ AR
```
读这张图抓四处：

- **三层结构一目了然**：蓝框 open（对外开放面）、浅蓝框 rc（接入方示例）、黄框内部能力、红框 SLA 治理。**数据只能从外往里穿过 open 层**，没有第二条通路。
- **鉴权在过滤器里，不在控制器里**：`ApiKeyAuthWebFilter` 统一拦 `/demo05/open/**`，控制器只管业务。**为什么用 WebFilter 而不是在每个方法里判**：鉴权是横切关注点，且将来换成 OAuth/JWT（§步骤里给了 `OAuthResourceServerConfig` 的注释形态）时，只换这一个类。
- **能力目录的数据有三个来源**：`CapabilityDirectory` 汇总本地声明的能力卡片、`ToolhubProbeClient` 探测工具服务的实时能力、反馈折算的健康分。**目录不是静态表，是聚出来的视图**——这也是它必须独立成组件的原因。
- **痛点 → 组件的因果**：左侧三个粉框各逼出一个机制——能力只能自己用 → 能力目录 + 开放端点、人情接入没门槛 → API Key + 接入方注册、服务质量没分级 → SLA 分级。

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"三方请求的数据怎么从外到内穿过去"（那是一张**结构图**，含装配期与痛点因果）。这张答最实操的一件：**拿一条三方 curl 从开放端点进去，一个个方法走下来——每个方法进去什么、出来什么，全用同一次请求的真实值**。样例是接入方示例线（rc）那条自带的 curl：**它走的正是三方会走的那条路**（API Key 进门 → 换两次凭证 → 内部对话 → SSE 回传）。全图分两段：**上段装配期**（容器启动时一次性跑完，之后只读）与**下段运行期**（这条 curl 的一次完整旅程）。

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、响应出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现**（类体 / 方法体 / 配置）· **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行，是容器 / 框架替你做掉的事）。**底色与图 ① ② 同一套**：🟩 你手写的类 · 🟦 你接上的框架类与跨包客户端 · 🟪 数据契约 · ⬜ 框架内部与终端 · 浅灰大框 = 装配期；图底浅绿框是市场目录与反馈两个出口。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CD["✍ CapabilityDirectory<br/>catalog() → List⟨CapabilityCard⟩"]
        ARR["✍ AccessorRegistry.register(...)<br/>表里只存 sha256 哈希，不存 Key 明文"]
        OCVS["✍ OpenCredentialService<br/>issue(accessorId, longTermKey)"]
        SLP["✍ SlaPolicy<br/>SlaTier：GOLD / SILVER / BRONZE"]
        CD ~~~ ARR ~~~ OCVS ~~~ SLP
    end

    CUR(["起点 · 外部接入方敲下的这条 curl<br/>curl -N -X POST http://localhost:8081<br/>/demo05/open/v1/agent/chat<br/>-H #quot;X-Api-Key: ak-rc-demo#quot;<br/>-d '#123;sessionId: s11-rc, userId: u-9,<br/>　　message: 帮我查北京的景点,<br/>　　capabilities: [chat-travel]#125;'"])

    AKF["① ✍ ApiKeyAuthWebFilter<br/>filter(exchange, chain)<br/>查 Key → 无效 / 已吊销一律 401"]
    AR["② ✍ AccessorRegistry.byApiKey(apiKey)<br/>先哈希再查表 → Optional⟨Accessor⟩"]
    OGC["③ ✍ OpenGatewayController<br/>chat(@RequestBody OpenChatRequest)"]
    REQ["OpenChatRequest（record 契约）<br/>sessionId · userId · message<br/>· List⟨String⟩ capabilities"]
    OCS["④ ✍ OpenCapabilityService<br/>chatFor(accessor, request)<br/>三段串接：校验 → 凭证交换 → SSE 透传"]
    GWC["⑤ 🔌 GatewayCredentialClient（@HttpExchange）<br/>@PostExchange /demo05/gateway/credentials<br/>→ 内部短期网关凭证"]
    PCC["⑥ 🔌 PlatformChatClient（@HttpExchange）<br/>@PostExchange /demo05/chat<br/>（与普通用户同一个入口）"]
    INNER["⑦ ✍ 内部对话链<br/>ChatService → 工具 / 记忆 → 网关 → 上游<br/>命名空间 / 配额 / 熔断全程照常生效"]
    BACK["⑧ ⚙ SSE 帧逐段透传回三方<br/>open 层只搬运，不改写"]
    CAT["⚙ 出口 · 市场目录<br/>GET /demo05/open/catalog"]
    FB["⚙ 出口 · 反馈<br/>POST /demo05/open/v1/feedback<br/>（进 HealthScore 计算）"]
    END(["终点 · 三方看到的响应<br/>data:#123;#quot;delta#quot;:#quot;推荐故宫、颐和园… #quot;#125;<br/>data:#123;#125;　　← 末行空对象收尾"])

    CAT ~~~ FB
    CUR -->|"去 ⟶ HTTP 报文（API Key 头 + JSON 体）"| AKF
    AKF -->|"去 ⟶ apiKey"| AR
    AR -->|"回 ⟵ Accessor（缺失 → 401 短路）"| AKF
    AKF -->|"去 ⟶ 放行"| OGC
    OGC -. "Jackson 按 record 字段名反序列化" .-> REQ
    OGC <-->|"去 ⟶ accessor · OpenChatRequest<br/>回 ⟵ Flux⟨ServerSentEvent⟨String⟩⟩"| OCS
    OCS <-->|"去 ⟶ accessor.mappedLine()<br/>回 ⟵ 内部网关凭证"| GWC
    OCS <-->|"去 ⟶ 内部请求（携内部凭证）<br/>回 ⟵ SSE 帧"| PCC
    PCC -. "HTTP 自环" .-> INNER
    INNER -->|"回 ⟵ SSE 帧（TokenDelta / Done 原样）"| BACK
    BACK -->|"回 ⟵ 逐帧透传"| END
    OGC -. "目录查询走它" .-> CAT
    OGC -. "反馈受理" .-> FB
    CD -. "目录快照" .-> CAT

    style ASM fill:#fafafa
    style CD fill:#ffffff
    style ARR fill:#ffffff
    style OCVS fill:#ffffff
    style SLP fill:#ffffff
    style AKF fill:#eef3fb
    style AR fill:#f7f9f4
    style OGC fill:#f7f9f4
    style OCS fill:#f7f9f4
    style REQ fill:#f3eefa
    style GWC fill:#eef3fb
    style PCC fill:#eef3fb
    style INNER fill:#eef3fb
    style BACK fill:#f0f0f0
    style CAT fill:#eef7ee
    style FB fill:#eef7ee
```

顺着线从上往下读一遍，就是这条三方 curl 的完整旅程：

- **进门（①–②）**：`ApiKeyAuthWebFilter` 先拦——拿 `X-Api-Key` 去 `AccessorRegistry.byApiKey` 查身份（**先哈希再查表，表里从不存 Key 明文**）；查不到或已吊销一律 401，**过滤不过门，后面一行都不会跑**。
- **编排三段（③–④）**：控制器拆包交给 `OpenCapabilityService.chatFor`——它把三件事串成一链：**校验**（这条接入方许不许用这个能力）→ **凭证交换** → **SSE 透传**；前段不过，后段零副作用。
- **换两次凭证是这条链的骨架（⑤–⑥）**：先用接入方身份换**内部网关凭证**（`GatewayCredentialClient`），再用它请求**内部对话入口**（`PlatformChatClient` → `POST /demo05/chat`）——**外部凭证的信任域是"接入方 ↔ 平台"，内部凭证的是"服务 ↔ 服务"**，混用会让三方凭证长驱直入。
- **内部链路一步不少（⑦）**：请求进的是**和普通用户完全相同的入口**——06 篇的命名空间、配额，07 篇的灰度，08 篇的熔断在它身上全部照常生效。**open 层不直连 `ChatService`，就是为了不绕过这些治理**。
- **回程（⑧）**：SSE 帧逐段透传，open 层只搬运、不改写；终端看到的与三方拿到的完全一致。

**图 ③ 之外的落地物**：能力目录（`CapabilityCard` 的字段与货架口径）见步骤 2；开放凭证的签发与**自动续期**（rc 线的 `RcCredentialRefresher`）见步骤 4/5；SLA 分级与密钥吊销见步骤 6；计费计量与评分闭环见步骤 7。

**一问自查**：① 三方调 `/demo05/open/v1/agent/chat` 之后，请求最终是从哪个内部端点进的对话主链？（答不上 → 回看图 ② 的 `OCS → PCC`：`@PostExchange /demo05/chat`，即**与普通用户同一个入口**——开放层不绕过内部治理）② 图 ③ 的 ① 里为什么查不到 Key 就直接 401，而不是交给后面的编排去判？③ 这条链上一共换了几次凭证，为什么不能合成一次？（答不上 → 回看图 ③ 的 ⑤⑥ 与步骤 1/4）

## 2. 开放架构全景（学习态）

**原理先行——为什么开放网关是"新增入口"而不是改造 llm-gateway**：先亮结论——开放语义装不进薄网关的编制，另起新门、不改旧门。llm-gateway 的存在意义是"数据面薄网关"（[02-LLM网关独立.md §3] 的边界纪律：鉴权、计量、路由三件事，不做语义）。而"开放语义"要处理的是另一族问题：鉴权形态不同（API Key/开放凭证对外，短期凭证对内）、配额口径不同（开放配额按接入方而非助手线）、审计深度不同（对外审计要求可追溯到具体合作伙伴合同）。把开放语义塞进 llm-gateway，薄网关立刻变厚——每一层安全边界都应该有自己的门。所以 open 包是**新增的第二道门**，它鉴权之后**以内网身份**复用既有能力：替接入方向 [02-LLM网关独立.md 步骤 4] 的凭证端点换取内部短期凭证，再带着凭证把对话透传给 `/demo05/chat`（[06-多助手隔离与资源治理.md 步骤 2] 的受信头链路原样复用，ns 归因到 mappedLine）。

```mermaid
flowchart TB
    subgraph OUTER["接入方（生产态 = 独立进程/外部系统）"]
        RC["assistant 包 Rc 前缀类（示意接入方）<br/>client/ 门面 + credential/ 续期器"]
        PART["合作伙伴系统（外部）"]
    end
    subgraph APP["demo.demo05 单应用（学习态，端口 8081）"]
        subgraph OPEN["open 包（本次新增）"]
            FILTER["filter/<br/>ApiKeyAuthWebFilter<br/>双轨身份验证 + 剥受信头"]
            SVC["service/<br/>开放网关执行体<br/>订阅/目录校验 + 凭证交换 + 透传"]
            DIR["catalog/<br/>能力目录<br/>卡片 + 评分"]
        end
        subgraph INNER["平台既有能力（02-08 包，零改动）"]
            TOOLS["toolhub<br/>GET /demo05/toolhub/tools/{id}"]
            CHAT["platform<br/>POST /demo05/chat（SSE）"]
            GW["gateway<br/>POST /demo05/gateway/credentials"]
            POL["controlplane<br/>SLA 分级（步骤 6）"]
        end
    end

    PART -->|"公网 + X-Api-Key"| FILTER
    RC -->|"Bearer 开放凭证<br/>（SDK 风格客户端走 HTTP）"| FILTER
    FILTER -->|"验身份→Reactor Context"| SVC
    SVC -->|"TOOL 型存在性判定"| TOOLS
    SVC -->|"凭证换凭证（Token Exchange）<br/>Bearer 内部凭证 + SSE 透传"| CHAT
    SVC -->|"内部短期凭证签发"| GW
    SVC -->|"能力卡/评分"| DIR
    POL -.->|"SLA 分级参数<br/>（治理面，步骤 6）"| SVC

    style OPEN fill:#fff9c4
    style INNER fill:#e8f5e9
```

**关键决策**：开放网关是**新增入口**而不是改造 llm-gateway——llm-gateway 保持"数据面薄网关"（v2 的边界纪律），鉴权形态、配额口径、审计深度都不同的"开放语义"由 open 包承接，再以**内部短期凭证**调用内部能力（复用 v2 凭证端点，ADR-033）。open 包与既有包**零 Java 依赖**：能借力的只有对方 controller 暴露的 HTTP 端点，契约 = JSON 字段名对齐 + 消费方镜像 record。

**学习态/生产态映射（全项目映射规则 [00-需求分析与架构设计 §3.1] 的应用）**：

| 生产态元素 | 学习态等价物 | 为什么等价 |
|-----------|-------------|-----------|
| open-gateway 独立进程（公网入口，独立端口） | `open/` 包（同进程 8081，`/demo05/open/**` 路径） | 包边界 + WebFilter 路径门槛 = 进程边界的预切割线；生产态整包搬出即可 |
| agent-sdk 独立依赖 jar（业务方 pom 引入） | assistant 包 `client/`（门面）+ `credential/`（续期器）+ `properties/`（声明式配置）里的 SDK 风格客户端三件套（`Rc` 前缀类平铺） | SDK 的本质 = "门面 + 凭证续期 + 声明式配置"，三件都在 rc 线（Rc 前缀类）名下完整演练；jar 化的自动装配机制（@AutoConfiguration + imports 文件）保留完整讲解与「生产态升级」（步骤 5），学习态不造 jar |
| 开放网关与 SDK 分进程（SDK 走公网/内网 HTTP） | 学习态同为 localhost:8081 自调用（HTTP 形态不变） | 调用协议线上就是 HTTP；拆分只改部署物，代码零改动（与 ToolRegistryService"01 篇进程内、04 篇 HTTP 目录客户端"同一范式的 HTTP 版） |
| 密钥表由 policy-service 下发、加密存储 | `open/config/` 启动种子（环境变量注入） | 登记动作的学习态等价物；密钥同样不落明文（硬性规则 9） |
| 开放凭证由 policy-service 签发/验签 | `OpenCredentialService` 自包含 HMAC（密钥与 v2 网关同源） | 跨包零 Java 依赖铁律下不 import gateway 类：凭证格式（`accessorId.expiry.signature`）、HMAC 密钥（`GATEWAY_CREDENTIAL_SECRET`）、TTL（15 分钟）三样全部与 v2 同源——"复用凭证链"复用的是**协议与密钥**，不是 Java 类 |

> **每处学习态降级都带「学习态：… ／ 生产态：…」对照**。你在本篇学的是**开放语义的分层**（鉴权轨、目录、SLA、计费）——物理拆分只是把这些包变成进程，属于部署动作而非设计动作。

### 2.1 本节核对（开放架构全景）

- 全景图中开放网关与内部网关（gateway 包）职责分离；能力目录的存在性判定复用 toolhub（ADR-031），无第二个"真相源"——`CapabilityDirectory.contains()` 的工具型能力判定直接 HTTP 查 `GET /demo05/toolhub/tools/{id}`（步骤 2 代码可证）。
- open 包对既有包只有 HTTP 消费（toolhub / gateway / platform 三个端点），无任何跨包 import；assistant 包（Rc 前缀类）只经自己的 client/credential/properties 功能目录 HTTP 调 open 包端点——依赖方向无环（与 §4 人工核对清单口径一致）。

## 3. 步骤流（关键实现：抄一步、跑一步）

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo05
├── open/                                    # 开放能力包（本次新增的组件级一级包）：市场货架 + 开放网关 + 接入方治理；生产态整包搬出为 open-gateway 进程
│   ├── controller/                          # 第一层：开放网关 HTTP 壳——只做参数接收与转发，零业务逻辑（/demo05/open/**）
│   │   ├── OpenGatewayController.java       # 步骤 2：目录浏览 /catalog → 3 整类替换增对话端点 → 7 类内追加 feedback
│   │   ├── OpenCredentialController.java    # 步骤 4：/demo05/open/credentials 开放凭证签发端点
│   │   └── OpenAccessAdminController.java   # 步骤 6：/demo05/open/management API Key 单点吊销治理端点
│   ├── filter/                              # 第一层：*Filter 固定后缀即目录——开放网关入口鉴权过滤器
│   │   └── ApiKeyAuthWebFilter.java         # 步骤 1：API Key 轨（剥受信头 + 哈希查表）→ 4 整类替换加开放凭证轨
│   ├── registry/                            # 第一层：*Registry 固定后缀即目录——接入方登记表仓储
│   │   └── AccessorRegistry.java            # 步骤 1：双钥匙（API Key/长期密钥）哈希登记表 → 4 增量 byLongTermKey/byId → 6 增量 revokeApiKey
│   ├── accessor/                            # 第二层·接入方域：接入方身份载体（登记表本体已按 *Registry 分立 registry/）
│   │   └── Accessor.java                    # 步骤 1：接入方身份 record（身份/订阅集/映射 ns/密钥哈希 + Reactor Context 键）
│   ├── catalog/                             # 第二层·市场货架域：能力卡 + 目录（上架元数据/存在性判定/评分回写）
│   │   ├── CapabilityCard.java              # 步骤 2：能力卡契约 record（嵌套 PriceLine/HealthScore；目录基本单元）
│   │   └── CapabilityDirectory.java         # 步骤 2：上架元数据 + 观测统计 + TOOL 型存在性 HTTP 判定 → 7 增量评分回写
│   ├── service/                             # 第一层：*Service 固定后缀收口——开放网关两个服务类
│   │   ├── OpenCapabilityService.java       # 步骤 3：开放编排主类（订阅/目录校验 → 凭证交换 → SSE 透传）
│   │   └── OpenCredentialService.java       # 步骤 4：开放凭证编解码与签发（HMAC，密钥/格式/TTL 与 v2 凭证链同源）
│   ├── client/                              # 第一层：*Client 固定后缀即目录——跨包声明式 HTTP 接口（@HttpExchange）
│   │   ├── ToolhubProbeClient.java          # 步骤 2：注册中心存在性探针（open → toolhub，Mono<Void> 404 映射语义）
│   │   ├── GatewayCredentialClient.java     # 步骤 3：凭证签发接口（open → gateway，镜像 record 随接口走）
│   │   └── PlatformChatClient.java          # 步骤 3：平台对话 SSE 接口（open → platform，@RequestHeader 带凭证）
│   └── config/                              # 第一层：本包装配（每"微服务"包自带 config，无根级组装根）
│       ├── OpenAccessConfig.java            # 步骤 1：接入方登记种子（partner-x）→ 4 整方法替换追加 rc 登记
│       ├── OpenCatalogConfig.java           # 步骤 2：目录上架种子（7 张卡）+ 观测示意值注入
│       └── OpenClientConfig.java            # 步骤 3：三个客户端接口集中装配（WebClientAdapter，唯一知道对端在哪）
├── assistant/                                # 助手线包（Tr/Ge/Rd 声明类 + 公共宿主已有，Rc 前缀类本篇平铺进既有功能目录——不建 rc 子包）
│   ├── controller/                          # 第一层：助手线 HTTP 壳（Tr/Ge/Rd 无独立 Controller——公共宿主 AssistantToolController 泛化承接；rc 走 SDK 门面才需专属薄壳，/demo05/assistant/rc/**）
│   │   └── RcAssistantController.java       # 步骤 5：rc 薄壳（chat/catalog）→ 7 类内追加 feedback
│   ├── client/                              # 第一层：*Client 固定后缀即目录——SDK 门面 + 跨包声明式 HTTP 接口（@HttpExchange）
│   │   ├── RcOpenAgentClient.java           # 步骤 5：门面主体（chat/catalog/启动自检）→ 7 类内追加 feedback（HTTP 细节已下沉 OpenGatewayApi）
│   │   ├── OpenGatewayApi.java              # 步骤 5：开放网关对话/目录声明式接口（SSE 流直通）
│   │   └── OpenCredentialApi.java           # 步骤 4：换证声明式接口（同步——启动线程/守护线程专用）
│   ├── credential/                          # 第二层·凭证续期域：SDK 侧短期开放凭证自动续期
│   │   └── RcCredentialRefresher.java       # 步骤 4：10 分钟主动换证（daemon 调度线程 + AtomicReference 原子替换）
│   ├── properties/                          # 第一层：*Properties 固定后缀即目录——声明式接入配置
│   │   └── RcSdkProperties.java             # 步骤 4：声明式接入配置 record（demo05.assistant.rc.sdk.*，紧凑构造器缺省归一）
│   ├── service/                             # 第一层：公共宿主编排类（AssistantToolService/AssistantPublishService，[01-最小Demo搭建.md] 建；本篇 Rc 类零改动、不进此目录）
│   └── config/                              # 第一层：本包装配
│       ├── RcSdkConfig.java                 # 步骤 4：@EnableConfigurationProperties 启用声明式配置绑定
│       ├── OpenGatewayClientConfig.java     # 步骤 5：对话/目录客户端装配（WebClientAdapter，RC_OPEN_BASE_URL 可配）
│       └── OpenCredentialClientConfig.java  # 步骤 4：换证客户端装配（RestClientAdapter 同步）
└── controlplane/                            # 控制面包（03 篇建的组件级一级包，本篇增补 SLA 分级三件）
    ├── sla/                                 # 第二层·SLA 策略域：SLA 三档与映射策略（把档位翻译成既有机制参数）
    │   ├── SlaTier.java                     # 步骤 6：SLA 三档枚举（GOLD/SILVER/BRONZE）
    │   └── SlaPolicy.java                   # 步骤 6：SLA 策略——队列优先级/降级顺序/预算保护三组参数 + 容量压力开关
    ├── service/                             # 第一层：03 篇既有编排类（PromptService/PolicyService 等），本篇零改动
    └── controller/                          # 第一层：控制面治理端点壳
        └── MarketPolicyController.java      # 步骤 6：SLA 参数巡检 + 容量压力开关（/demo05/controlplane/policy/**）
```

**运行基线**（单应用、端口 8081、单 profile `demo05`；前四个变量 02 篇起即需，`DEMO05_RC_ACCESSOR_KEY` 步骤 4 才用）：

```sh
export DEEPSEEK_API_KEY=sk-xxx
export GATEWAY_CREDENTIAL_SECRET=dev-secret-32bytes-minimum-length   # v2 起即需：凭证 HMAC 密钥
export GATEWAY_ADMIN_KEY=gw-admin-2026                               # v2 起即需：内部凭证签发管理密钥
export DEMO05_PARTNER_API_KEY=partner-key-2026                       # 合作伙伴 API Key
mvn spring-boot:run -Dspring-boot.run.profiles=demo05
```

### 步骤 1：开放之门——接入方登记与 API Key 鉴权过滤器

**为什么（先答"为什么是双轨"）**：接入方两类、信任域两重：内部助手线（SDK 轨）在内网，拿**长期密钥换 15 分钟短期开放凭证**（步骤 4 建，泄漏窗口有界）；外部合作伙伴（HTTP 轨）在公网，拿**长期有效的 API Key**（简单、可单点吊销；泄漏风险用"只存哈希 + 即时吊销"对冲，吊销治理面在步骤 6）。两轨的鉴权强度、凭证形态、吊销语义都不同，但**下游数据路径只有一条**（验身份 → 校验订阅 → 映射命名空间 → 透传会话编排，步骤 3）——双轨只发生在"身份从哪来"，不发生在"身份来了之后怎么办"。

**为什么第一道门是过滤器（三问）**：①`Accessor` 是"接入方身份"的不可变载体（身份、订阅集、映射命名空间、长期密钥哈希），`AccessorRegistry` 是双钥匙（API Key、长期密钥）的登记表，`ApiKeyAuthWebFilter` 拦下所有 `/demo05/open/**` 请求：无 Key/伪造 Key 一律 401，有效 Key 则把身份放进 Reactor Context 放行。

②为什么此刻需要？——开放网关的一切判定（订阅校验、SLA、命名空间映射）都依赖"这个调用者是谁"，而身份在开放语义下必须来自**登记表 + 凭证**，不能来自请求自报（v6 防伪造纪律的开放版）；合作伙伴从公网进来，这是第一道也是唯一一道"认人"的机会。③为什么这么写？——四个安全细节：**只存哈希**（表泄露不泄露 Key 本体）；**常量时间比较**（先哈希再查表/比较哈希字节，比较成本与输入无关，防时序侧信道——与 [02-LLM网关独立.md 步骤 3] 同一手法）；**先剥头再鉴权**（失败路径也不能让伪造的内部受信头进下游）；**Context 而非 ThreadLocal**（WebFlux 铁律，一个 EventLoop 线程交替处理多个请求，ThreadLocal 必串）。

入口先行——`ApiKeyAuthWebFilter` 是开放网关的第一道门，先写它（两段：类骨架 + filter 主流程）。它引用的 `AccessorRegistry` 与 `Accessor` 还不存在——红着，下一步逐个补。

`demo/demo05/open/filter/ApiKeyAuthWebFilter.java`（本步只有 API Key 轨；Bearer 开放凭证分支步骤 4 随 `OpenCredentialService` 一起整方法替换进来。类名以 `Filter` 结尾——`Filter` 是固定后缀，**后缀即目录**（包组织约定的第一层），故落 `filter/` 而非 `security/` 这类聚合目录；它拦所有 `/demo05/open/**` 请求，是开放网关的入口鉴权基础设施）：

```java
package demo.demo05.open.filter;

import java.util.Optional;

import demo.demo05.open.accessor.Accessor;
import demo.demo05.open.registry.AccessorRegistry;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * 开放网关 API Key 鉴权：只管 /demo05/open/** 路径（公网轨）。
 * 「学习态：同进程 WebFilter 路径门槛 ／ 生产态：独立 open-gateway 进程的整入口（包整体搬出，代码不变）」
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyAuthWebFilter implements WebFilter {

    /** 内部受信头：外部请求一律剥除（v6 防伪造纪律——受信头只可能由凭证链按登记身份注入）。 */
    public static final String NS_HEADER = "X-Agent-Ns";

    private final AccessorRegistry registry;

    public ApiKeyAuthWebFilter(AccessorRegistry registry) {
        this.registry = registry;
    }
```

`demo/demo05/open/filter/ApiKeyAuthWebFilter.java`（同文件下半：filter 方法——先剥头、再鉴权、身份进 Context）：

```java
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        // 路径门槛：开放网关只拦 /demo05/open/**（业务口/管理口走各自的鉴权设施）
        if (!path.startsWith("/demo05/open/")) {
            return chain.filter(exchange);   // 非开放路径零干预
        }
        // ① 先剥内部受信头：即便鉴权失败，脏头也不能流进任何下游
        ServerHttpRequest stripped = exchange.getRequest().mutate()
                .headers(headers -> headers.remove(NS_HEADER))
                .build();
        // 不可变重建 exchange：WebFlux 的 request 不能原地改头，只能 mutate 出新实例替换
        ServerWebExchange cleanExchange = exchange.mutate().request(stripped).build();
        // ② API Key 鉴权（哈希查表，常量时间语义）；有效则身份进 Reactor Context（铁律：禁 ThreadLocal）
        Optional<Accessor> accessor = registry.byApiKey(
                cleanExchange.getRequest().getHeaders().getFirst("X-Api-Key"));
        // 验过才放行：身份进 Context 与链续传绑定（一次 contextWrite 完成）
        return accessor
                .map(found -> chain.filter(cleanExchange)
                        .contextWrite(ctx -> ctx.put(Accessor.CONTEXT_KEY, found)))
                .orElseGet(() -> {
                    // 401 直接短路回写：不进任何下游 handler（fail-closed，不降级放行）
                    cleanExchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                    return cleanExchange.getResponse().setComplete();
                });
    }
}
```

**被推着补：接入方身份载体**——一个不可变 record。

`demo/demo05/open/accessor/Accessor.java`（身份字段本步全量给出：订阅集、映射命名空间、密钥哈希都是登记表的既有消费方——`sla` 档位**刻意不加**：本篇没有任何运行时逻辑读它，等真实消费方出现再增量，铁律五）：

```java
package demo.demo05.open.accessor;

import java.util.List;

/** 接入方身份（学习态内存登记；生产态身份/密钥表由 policy-service 下发并加密存储）。 */
public record Accessor(
        String accessorId,                  // 全局唯一："rc" | "partner-x"
        String partner,                     // 外部合作伙伴名称；内部助手线为空串
        String mappedLine,                  // 映射的内部命名空间："rc"（自有）/ "general"（合作方挂靠既有线）
        List<String> allowedCapabilities,   // 订阅的能力（能力目录 capability id）
        String longTermKeyHash              // sha256(长期密钥)——明文密钥永不进内存表
) {
    /** Reactor Context 键：写入方（ApiKeyAuthWebFilter）与读取方（OpenGatewayController）共用一个常量。 */
    public static final String CONTEXT_KEY = "open.accessor";
}
```

`demo/demo05/open/registry/AccessorRegistry.java`（本步先有 API Key 轨的两个方法；`byId` 步骤 4、`byLongTermKey` 步骤 4、`revokeApiKey` 步骤 6 随各自消费方增量加入——登记表随轨道变厚。「学习态：进程内 ConcurrentHashMap（config 种子）／ 生产态：policy-service 密钥表 + 加密存储（需在 pom.xml 中添加依赖：spring-boot-starter-data-r2dbc——生产态选型见 [00-需求分析与架构设计 §3.1]，本篇不引入）」）：

```java
package demo.demo05.open.registry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo05.open.accessor.Accessor;

import org.springframework.stereotype.Component;

/** 接入方登记表：API Key（HTTP 轨）与长期密钥（SDK 凭证轨）的双钥匙查询。 */
@Component
public class AccessorRegistry {

    private final Map<String, String> accessorIdByApiKeyHash = new ConcurrentHashMap<>();  // sha256(apiKey) → accessorId
    private final Map<String, Accessor> accessors = new ConcurrentHashMap<>();             // accessorId → 身份

    /** 登记接入方（生产态由 policy 下发时调用；学习态 config 种子调用）。 */
    public void register(Accessor accessor, String apiKey, String longTermKey) {
        accessors.put(accessor.accessorId(), new Accessor(
                accessor.accessorId(), accessor.partner(),
                accessor.mappedLine(), accessor.allowedCapabilities(), sha256(longTermKey)));
        accessorIdByApiKeyHash.put(sha256(apiKey), accessor.accessorId());
    }
```

`demo/demo05/open/registry/AccessorRegistry.java`（同文件下半：查询与哈希工具）：

```java
    /** HTTP 轨：API Key → 身份（先哈希再查表，比较成本与 Key 无关）。 */
    public Optional<Accessor> byApiKey(String apiKey) {
        // 无头/匿名请求统一空 Optional：调用方（过滤器）把空值当"鉴权失败"一种形态处理
        if (apiKey == null) {
            return Optional.empty();
        }
        // 两次 Map 跳转 O(1)：Key → 哈希 → id → 身份
        return Optional.ofNullable(accessors.get(accessorIdByApiKeyHash.get(sha256(apiKey))));
    }

    /** SHA-256 十六进制摘要：注册表里只存哈希不存 Key 明文——表被日志/堆转储泄露也不泄钥。 */
    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            // 摘要失败 = 基础设施故障：直接炸而不是返回可碰撞的空/默认哈希
            throw new IllegalStateException(e);
        }
    }
}
```

`demo/demo05/open/config/OpenAccessConfig.java`（open 包**自己的** config——接入方登记种子。没有根级 bootstrap 组装根：每个"微服务"包的装配类放各自包内。登记是纯内存操作，`@PostConstruct` 无 01 篇自注册的端口时序坑。密钥一律环境变量（硬性规则 9），未配置时跳过登记并告警——应用可无密钥启动）：

```java
package demo.demo05.open.config;

import java.util.List;

import demo.demo05.open.accessor.Accessor;
import demo.demo05.open.registry.AccessorRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/** 接入方登记种子（学习态的"policy 下发密钥表"等价物）；rc 登记步骤 4 增量。 */
@Component
public class OpenAccessConfig {

    private static final Logger LOG = LoggerFactory.getLogger(OpenAccessConfig.class);

    private final AccessorRegistry registry;

    public OpenAccessConfig(AccessorRegistry registry) {
        // 只握登记表：本类是"种子数据播种器"，不做任何运行期鉴权
        this.registry = registry;
    }

    /** 启动期播种接入方：学习态把"密钥表下发"固化为启动动作（生产态走控制面下发热更新）。 */
    @PostConstruct
    void seedAccessors() {
        // 密钥只从环境变量读（硬性规则 9）：不进代码、不进配置文件、不进日志
        String partnerKey = System.getenv("DEMO05_PARTNER_API_KEY");
        // 有密钥才登记：空配置 = 该接入方不存在（而非登记一个空身份）
        if (partnerKey != null) {
            // 订阅集 = 可声明能力上限：chat + todo-query（步骤 3 探针③的待办对话依赖 todo-query 在订阅内）
            registry.register(new Accessor("partner-x", "供应商X", "general",
                    List.of("agent.chat", "todo-query"), ""), partnerKey, partnerKey);
        } else {
            // 告警不炸：无密钥应用照常启动（开放轨缺席是可观测状态，不阻塞其他能力）
            LOG.warn("未配置 DEMO05_PARTNER_API_KEY：partner-x 接入方未登记（开放 HTTP 轨不可用）");
        }
    }
}
```

**✅ 立即验证**（应用启动后，四连 curl 考考这位门卫的脾气：无证者、持假证者、真证走错门者、真证却揣伪造工牌者——四种人四种待遇，一次看全）：

```bash
# ① 无 X-Api-Key → 401（过滤器在 404 之前拦下——/demo05/open/catalog 此刻根本不存在）
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/demo05/open/catalog"
# 预期输出：401

# ② 伪造 Key → 401
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/demo05/open/catalog" -H "X-Api-Key: wrong-key"
# 预期输出：401

# ③ 有效 Key 打尚不存在的路径 → 404（放行证据：过滤器只认人不管路）
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/demo05/open/nothing" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
# 预期输出：404

# ④ 有效 Key + 伪造内部受信头 → 仍 404（伪造头已被剥除，不产生任何效果）
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/demo05/open/nothing" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "X-Agent-Ns: rc"
# 预期输出：404
```

失败排查：①返回 404 而非 401 → 过滤器没被注册（`@Component` 缺失或启动类不在 `demo.demo05` 包根）；③返回 401 → `DEMO05_PARTNER_API_KEY` 与登记值不一致（config 种子读的是同名环境变量，须逐字一致）。剥头双保险：即使本过滤器漏剥，[06-多助手隔离与资源治理.md 步骤 2] 的 `CredentialNamespaceFilter`（`@Order(-200)`）也会剥——但本过滤器 order 数值更小（`HIGHEST_PRECEDENCE + 10`，先执行），`/demo05/open/**` 的脏头在最早的关口就已消失。

### 步骤 2：能力目录——CapabilityCard 与市场货架（/demo05/open/catalog）

**为什么（原理先行——目录是市场的"货架"）**：市场成立的前提是买家**不看代码就能决定买不买**：有什么能力（描述/文档）、SLA 几级（承诺什么）、怎么计费（价格线）、别人用得怎么样（评分）。这四件事合起来就是**能力卡（Capability Card）**。而 ADR-031 的决策是：**能力市场复用 toolhub 注册中心，不另建市场服务**——目录的本质就是注册中心的"消费者视图"：工具型能力的存在性、健康位已经在 toolhub 的目录里（[04-工具服务化与注册中心.md 步骤 1a]），市场只是在其上叠加"卖"的元数据（定价、文档、评分）并换个面向消费者的读法。另建市场服务 = 两个"真相源"必然漂移（市场说有、注册中心说无），这是所有"目录型系统"的头号事故源——维护过"两份名单哪份才是真的"的人都懂：漂移不需要理由，只需要时间。**跨包零 Java 依赖下的"复用"形态**：存在性判定不 import toolhub 的类，而是 HTTP 查它的单查端点 `GET /demo05/toolhub/tools/{id}`（200 = 存在 / 404 = 不存在）——复用不是数据同步，是**判定权移交**。

端点先行——`OpenGatewayController` 的目录浏览端点（市场货架的 HTTP 面）。它引用的 `CapabilityDirectory` 还不存在——红着，下一步补。

`demo/demo05/open/controller/OpenGatewayController.java`（本步只有目录浏览端点；对话端点步骤 3 增量。类级 `/demo05/open` 前缀 = 全项目 REST 统一前缀）：

```java
package demo.demo05.open.controller;

import java.util.List;

import demo.demo05.open.catalog.CapabilityCard;
import demo.demo05.open.catalog.CapabilityDirectory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 开放网关 HTTP 面：身份已由 ApiKeyAuthWebFilter 验过（Reactor Context），端点只做转发。 */
@RestController
@RequestMapping("/demo05/open")
public class OpenGatewayController {

    /** 身份已在 ApiKeyAuthWebFilter 进 Reactor Context：端点零鉴权代码（横切收在过滤器）。 */
    private final CapabilityDirectory directory;

    public OpenGatewayController(CapabilityDirectory directory) {
        this.directory = directory;
    }

    /** 能力目录（市场货架全景）。 */
    @GetMapping("/catalog")
    public Mono<List<CapabilityCard>> catalog() {
        return directory.market();   // 直通目录读路径：排序/过滤在 service（薄壳不加工）
    }
}
```

**被推着补：货架本体**——先是能力卡契约，再是目录（上架元数据 + 存在性判定，两段）。

`demo/demo05/open/catalog/CapabilityCard.java`（全篇的目录契约 record；`defaultSla` 用字符串档名——SLA 枚举属 policy 包（步骤 6），跨包不 import，词表靠注释对齐）：

```java
package demo.demo05.open.catalog;

import java.util.List;

/** 能力卡：目录的基本单元（对话能力/工具能力/检索能力统一编目，ADR-031）。 */
public record CapabilityCard(
        String capabilityId,        // "agent.chat" | "todo-query" | "recipe-qa"
        CapabilityType type,        // CHAT / TOOL / RETRIEVAL
        String servedBy,            // 内部提供方："general" | "reading" | "travel"（能力归属的命名空间/工具组）
        String description,         // 面向接入方的说明（市场展示）
        String documentationUrl,    // 接入文档
        String defaultSla,          // 目录默认 SLA 档名（"GOLD"/"SILVER"/"BRONZE"，与 policy 包 SLA 三档同词表）
        List<PriceLine> pricing,    // 计费线（内部转账价，计费对账在步骤 7）
        HealthScore score           // 能力健康分（评分，反馈回写在步骤 7）
) {
    public enum CapabilityType { CHAT, TOOL, RETRIEVAL }

    public record PriceLine(String unit, double internalTransferPrice) {}   // unit: 次/千Token/千调用

    public record HealthScore(double satisfaction, double errorRate, double trend30d) {}
}
```

`demo/demo05/open/catalog/CapabilityDirectory.java`（上半：上架元数据与观测统计。单类直写无接口——service 不对外暴露 Java 接口；`seed`/`refreshStats` 是装配特权方法，只被 open 包 config 调用。「学习态：进程内 ConcurrentHashMap 元数据表 + HTTP 查 toolhub 存在性 ／ 生产态：registry-service 目录表 + 观测聚合任务（持久化按 [04-工具服务化与注册中心.md §5 生产态升级] 对照清单；观测侧复用 v5 的 Micrometer→Prometheus 栈，无新增依赖）」）：

```java
package demo.demo05.open.catalog;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo05.open.client.ToolhubProbeClient;

import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 能力目录：上架元数据 + 观测统计；工具型能力存在性 HTTP 查注册中心（ADR-031 判定权移交）。 */
@Service
public class CapabilityDirectory {

    /** 上架元数据（市场侧维护；生产态 = registry-service 目录表）。 */
    public record CardMeta(CapabilityCard.CapabilityType type, String servedBy, String description,
                           String documentationUrl, String defaultSla,
                           List<CapabilityCard.PriceLine> pricing) {}

    /** 观测统计（学习态由 config 注入示意值；生产态 = v5 观测聚合任务定时刷新）。 */
    public record MarketStats(double errorRate, double trend30d) {}

    private static final double DEFAULT_SATISFACTION = 4.2;

    private final Map<String, CardMeta> metas = new ConcurrentHashMap<>();   // 两表并行：元数据与统计生命周期不同（市场维护 vs 观测刷新）
    private final Map<String, MarketStats> stats = new ConcurrentHashMap<>();
    // ★ 本步修改：原为 WebClient.create("http://localhost:8081") 内联字段——换注入的声明式客户端（跨包通信一律 @HttpExchange，装配在 OpenClientConfig）
    private final ToolhubProbeClient toolhub;

    // ★ 本步新增：探针客户端构造注入（原无构造器，字段内联自建）
    public CapabilityDirectory(ToolhubProbeClient toolhub) {
        this.toolhub = toolhub;
    }

    /** config 装配专用：上架种子。 */
    public void seed(Map<String, CardMeta> seed) {
        metas.putAll(seed);
    }

    /** config/演练专用：注入观测统计（生产态由观测聚合任务调用）。 */
    public void refreshStats(Map<String, MarketStats> fresh) {
        stats.putAll(fresh);
    }
```

`CapabilityDirectory` 注入的 `ToolhubProbeClient` 还不存在——open → toolhub 的**声明式存在性探针**（`@HttpExchange`）：开放包不 import toolhub 任何类，目录判定权移交只过 HTTP 契约。

`demo/demo05/open/client/ToolhubProbeClient.java`（绿地类）：

```java
package demo.demo05.open.client;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.service.annotation.GetExchange;

import reactor.core.publisher.Mono;

/**
 * 注册中心探针客户端：open → toolhub 的声明式 HTTP 接口（ADR-031 判定权移交的通道）。
 * 只要状态码不要体：Mono<Void> 空完成 = 200，404 由代理原样抛 NotFound 给消费方映射业务语义。
 */
public interface ToolhubProbeClient {

    /** 探测一个工具是否在注册中心目录（404 = 无此物）。 */
    @GetExchange("/demo05/toolhub/tools/{id}")
    Mono<Void> toolExists(@PathVariable String id);
}
```

（装配集中在 `open/config/OpenClientConfig`——本篇三个客户端接口共用一处，见 `OpenCapabilityService` 三件套之后。）

`demo/demo05/open/catalog/CapabilityDirectory.java`（下半：目录读路径——同一类的成员方法。`market()`/`contains()` 返回 `Mono`——TOOL 型存在性要过一次 HTTP，同步方法在 WebFlux 里会 block EventLoop，必须响应式）：

```java
    /** 全量上架能力（只含通过存在性校验的卡片）。 */
    public Mono<List<CapabilityCard>> market() {
        // flatMap 并发查存在性再 collectList：TOOL 型要过 HTTP，同步 for 循环会 block EventLoop
        return Flux.fromIterable(metas.keySet())
                .flatMap(this::cardIfListable)
                .collectList();
    }

    /** 能力存在性：TOOL 型以注册中心为准（registry 说无，市场就不可见）；其余类型本地元数据即真相。 */
    public Mono<Boolean> contains(String capabilityId) {
        CardMeta meta = metas.get(capabilityId);
        // 未上架：目录里没有直接 false（不用问注册中心）
        if (meta == null) {
            return Mono.just(false);
        }
        // 非 TOOL 型：本地元数据即真相（CHAT/RETRIEVAL 没有注册中心可查）
        if (meta.type() != CapabilityCard.CapabilityType.TOOL) {
            return Mono.just(true);
        }
        // 单查端点判定：404 映射 false（业务"无此物"）；连接拒绝走异常 fail-closed（注册中心挂了市场不误报有货）
        // ★ 本步修改：原为 http.get().uri(...).retrieve().toBodilessEntity().map(resp -> true)... 手写调用链——换接口方法调用
        return toolhub.toolExists(capabilityId)
                .thenReturn(true)   // Mono<Void> 空完成 = 200：映射为存在
                .onErrorResume(WebClientResponseException.NotFound.class, e -> Mono.just(false));
    }

    /** 是否 TOOL 型能力（本地元数据判定，步骤 3 组装 enabledTools 用）。 */
    public boolean isToolType(String capabilityId) {
        CardMeta meta = metas.get(capabilityId);
        return meta != null && meta.type() == CapabilityCard.CapabilityType.TOOL;   // 本地判定不过 HTTP：enabledTools 过滤是热路径（每对话都调）
    }

    /** 存在性过滤 + 组卡：不可见能力在这里被丢弃（market 的谓词环节）。 */
    private Mono<CapabilityCard> cardIfListable(String capabilityId) {
        return contains(capabilityId)
                .filter(Boolean::booleanValue)
                .map(ok -> toCard(capabilityId, metas.get(capabilityId)));
    }

    /** 元数据 + 观测统计 → 市场卡片（满意度本步默认值，评分回写步骤 7 才登场）。 */
    private CapabilityCard toCard(String capabilityId, CardMeta meta) {
        MarketStats s = stats.getOrDefault(capabilityId, new MarketStats(0.0, 0.0));
        return new CapabilityCard(capabilityId, meta.type(), meta.servedBy(), meta.description(),
                meta.documentationUrl(), meta.defaultSla(), meta.pricing(),
                new CapabilityCard.HealthScore(DEFAULT_SATISFACTION, s.errorRate(), s.trend30d()));
    }
}
```

**关键点解读**：
- **`contains` 是 ADR-031 的一行代码版**：工具型能力只有 toolhub 的单查端点认它才上架——工具被下线（DEPRECATING→retired）后市场自动消失该卡片，**市场永不展示注册中心不认的东西**。404 映射为 `false` 而非异常，是"存在性判定"与"故障"的区分：连接拒绝（注册中心挂了）会以异常传播、fail-closed，404 是业务的"无此物"。
- **errorRate/trend30d 是"观测输入"不是本类计算**——学习态由 config 注入示意值并显式标注，生产态来自 v5 观测聚合；把"计算"与"来源"分开，切换数据源时零改动。满意度本步固定为默认值，评分回写（滚动均值）步骤 7 才登场。
- **`seed`/`refreshStats` 刻意留在实现类、不设接口**：装配特权收在目录实现类内部，消费者（open 包 config）跨目录 import 实现类直接注入——没有"接口小拆分缝"的需求就没有接口。

`demo/demo05/open/config/OpenCatalogConfig.java`（目录上架种子——open 包 config 的第二项装配职责。7 张卡对齐既有工具组：general 的 time-tools/todo-tools、reading 的 book-tools、travel 的 attraction-tools，与 [04-工具服务化与注册中心.md 步骤 1a/3/4] 的注册种子同名）：

```java
package demo.demo05.open.config;

import java.util.Map;

import demo.demo05.open.catalog.CapabilityCard;
import demo.demo05.open.catalog.CapabilityDirectory;

import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;

/** 能力目录上架种子（市场元数据；工具型存在性不在此判——运行时 HTTP 查 toolhub）。 */
@Configuration
public class OpenCatalogConfig {

    private final CapabilityDirectory directory;

    public OpenCatalogConfig(CapabilityDirectory directory) {
        // 只握目录：本类是"上架播种器"，不做运行期存在性判定（那在 CapabilityDirectory.contains）
        this.directory = directory;
    }

    /** 启动上架：市场元数据播种——此处只管"货架上有什么"，工具型在不在货运行时才判。 */
    @PostConstruct
    void seedCatalog() {
        // 7 张卡与 04 篇注册种子同名：市场货架 = 注册中心工具组的商品化视图（同一批工具的两个视角）
        // Map.of 上限 10 键值对：7 张卡恰好放得下，第 8 张起换 Map.ofEntries
        directory.seed(Map.of(
                // CHAT 型：servedBy = 编排所在助手线；SILVER = 默认 SLA 档（步骤 6 起可被订阅覆盖）
                "agent.chat", new CapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.CHAT, "general",
                        "多助手线对话入口（含工具编排）",   // 货架文案面向接入方，不是内部注释
                        "https://docs.internal/capabilities/agent-chat", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("千次调用", 8.0))),
                // TOOL 型：servedBy = 工具注册的助手线（在不在货运行时查 toolhub，此处不判）
                "todo-query", new CapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "general",
                        "待办查询（general 线共享工具组）",
                        "https://docs.internal/capabilities/todo-query", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("千次调用", 2.0))),
                "todo-create", new CapabilityDirectory.CardMeta(   // 0.01/次 = 高频小动作定价（调用量最大、单价最低）
                        CapabilityCard.CapabilityType.TOOL, "general",
                        "待办创建",
                        "https://docs.internal/capabilities/todo-create", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("次", 0.01))),
                // RETRIEVAL 型：编目概念（对话编排间接消费，不直接变工具参数）
                "book-search", new CapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.RETRIEVAL, "reading",
                        "书摘笔记检索",
                        "https://docs.internal/capabilities/book-search", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("千次检索", 1.5))),
```

`demo/demo05/open/config/OpenCatalogConfig.java`（同文件下半：种子的后三张卡 + 观测示意值注入）：

```java
                // rc 线的检索能力直接上架：servedBy 是能力宿主线，不是消费线（能力与助手线解耦）
                "recipe-qa", new CapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.RETRIEVAL, "reading",
                        "菜谱问答（rc 线检索能力打包）",
                        "https://docs.internal/capabilities/rc-policy-qa", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("千次问答", 3.0))),
                // 12.0 千次 = 查询类能力最贵档：真实形态要查景点库（重 IO，ADR-014），定价反映查询成本（成本归因对账见 v6）
                "attraction-search", new CapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "travel",
                        "热门景点查询（个人景点库）",
                        "https://docs.internal/capabilities/attraction-search", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("千次调用", 12.0))),
                // 1.0 千次 = 轻量查询最便宜档：价格梯度本身是市场的产品决策
                "time-query", new CapabilityDirectory.CardMeta(
                        CapabilityCard.CapabilityType.TOOL, "general",
                        "当前时间查询",
                        "https://docs.internal/capabilities/time-query", "SILVER",
                        java.util.List.of(new CapabilityCard.PriceLine("千次调用", 1.0)))
        ));
        // 观测统计示意值（生产态 = v5 观测聚合任务定时刷新，判定函数不变）
        // 只覆盖 4 个代表能力：未列出的能力取 0/0 默认（toCard 的 getOrDefault 兜底）
        directory.refreshStats(Map.of(
                "agent.chat", new CapabilityDirectory.MarketStats(0.006, 0.02),   // 0.006 = 0.6% 错误率（失败调用/总调用）
                "todo-query", new CapabilityDirectory.MarketStats(0.003, 0.05),   // trend30d 带符号：正值 = 调用上升趋势
                "recipe-qa", new CapabilityDirectory.MarketStats(0.008, -0.01),   // 唯一负趋势示意：trend30d 是带符号的 30 天变化率
                "attraction-search", new CapabilityDirectory.MarketStats(0.012, 0.00)
        ));
    }
}
```

**✅ 立即验证**（货架铺好没有，一眼验货——七张能力卡各就各位）：

```bash
# 目录浏览（货架全景）
curl -s "http://localhost:8081/demo05/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
```

预期输出（7 张卡全集；`curl -s` 原始输出为单行 JSON，下为按卡片拆行的阅读形态，字段逐字一致；顺序随哈希桶序不保证，集合一致即可）：

```json
[{"capabilityId":"agent.chat","type":"CHAT","servedBy":"general","description":"多助手线对话入口（含工具编排）","documentationUrl":"https://docs.internal/capabilities/agent-chat","defaultSla":"SILVER","pricing":[{"unit":"千次调用","internalTransferPrice":8.0}],"score":{"satisfaction":4.2,"errorRate":0.006,"trend30d":0.02}},
 {"capabilityId":"todo-query","type":"TOOL","servedBy":"general","description":"待办查询（general 线共享工具组）","documentationUrl":"https://docs.internal/capabilities/todo-query","defaultSla":"SILVER","pricing":[{"unit":"千次调用","internalTransferPrice":2.0}],"score":{"satisfaction":4.2,"errorRate":0.003,"trend30d":0.05}},
 {"capabilityId":"todo-create","type":"TOOL","servedBy":"general","description":"待办创建","documentationUrl":"https://docs.internal/capabilities/todo-create","defaultSla":"SILVER","pricing":[{"unit":"次","internalTransferPrice":0.01}],"score":{"satisfaction":4.2,"errorRate":0.0,"trend30d":0.0}},
 {"capabilityId":"book-search","type":"RETRIEVAL","servedBy":"reading","description":"书摘笔记检索","documentationUrl":"https://docs.internal/capabilities/book-search","defaultSla":"SILVER","pricing":[{"unit":"千次检索","internalTransferPrice":1.5}],"score":{"satisfaction":4.2,"errorRate":0.0,"trend30d":0.0}},
 {"capabilityId":"recipe-qa","type":"RETRIEVAL","servedBy":"rc","description":"菜谱问答（rc 线检索能力打包）","documentationUrl":"https://docs.internal/capabilities/rc-policy-qa","defaultSla":"SILVER","pricing":[{"unit":"千次问答","internalTransferPrice":3.0}],"score":{"satisfaction":4.2,"errorRate":0.008,"trend30d":-0.01}},
 {"capabilityId":"attraction-search","type":"TOOL","servedBy":"travel","description":"热门景点查询（个人景点库）","documentationUrl":"https://docs.internal/capabilities/attraction-search","defaultSla":"SILVER","pricing":[{"unit":"千次调用","internalTransferPrice":12.0}],"score":{"satisfaction":4.2,"errorRate":0.012,"trend30d":0.0}},
 {"capabilityId":"time-query","type":"TOOL","servedBy":"general","description":"当前时间查询","documentationUrl":"https://docs.internal/capabilities/time-query","defaultSla":"SILVER","pricing":[{"unit":"千次调用","internalTransferPrice":1.0}],"score":{"satisfaction":4.2,"errorRate":0.0,"trend30d":0.0}}]
```

巡检形态（卡片数 + 货架四要素非空校验，§4 回归复用）：

```bash
curl -s "http://localhost:8081/demo05/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" \
  | python3 -c "import json,sys; cards=json.load(sys.stdin); print(len(cards), all(c['documentationUrl'] and c['pricing'] and c['score'] for c in cards))"
# 预期输出：7 True
```

失败排查：401 → 回查步骤 1（Key 与登记不一致）；缺某工具卡片 → `contains` 判定失败（该工具未在 [04-工具服务化与注册中心.md 步骤 1a] 注册种子里，先注册工具再上架）；`errorRate` 全 0 → `refreshStats` 种子漏注入。

### 步骤 3：开放对话端点——双轨汇合的唯一数据路径

```mermaid
flowchart LR
    subgraph T1["API Key 轨（外部朋友接入）"]
        direction LR
        K["开放 API Key<br/>ApiKeyAuthWebFilter 验真"] --> M
    end
    subgraph T2["SDK 凭证轨（内部 rc 线）"]
        direction LR
        C["开放凭证<br/>SDK 自动续期"] --> M
    end
    M["开放对话端点<br/>订阅集校验 + 线名映射"] --> INNER["内部 ChatService<br/>记忆/工具/网关全套既有能力"]
    INNER --> SSE["SSE 事件流原路返回"]
    style M fill:#fff9c4
    style INNER fill:#e8f5e9
```

**为什么（三问）**：①`OpenChatRequest` 定义请求契约、`OpenCapabilityService.chatFor` 是"能力开放"语义的执行体：市场卖的是**订阅范围内的能力**，越权调用、目录外能力、伪造身份都在这里被挡下。②为什么此刻需要？——货架（目录）已就位，现在把"买"的通道打开：`POST /demo05/open/v1/agent/chat` 是合作伙伴系统（没有 JVM、引不了 SDK）唯一能用的协议入口，也是本篇所有 curl 探针的打点。③为什么这么写？——校验 **fail-closed**（目录说没有 = 拒绝）；会话键与用户标识都带接入方前缀（多接入方共用一条内部线时互不串会话——命名空间隔离在开放语义下的延伸）；能力声明里只有 TOOL 型才进 `enabledTools`（CHAT/RETRIEVAL 型是编目概念，不直接变工具参数）；**请求体里没有身份字段**——身份只能来自已验证的凭证/登记表，绝不来自请求体（防伪造）。

端点先行——`OpenGatewayController` 整类替换：新增开放对话端点（两轨汇合的唯一入口，含 `deferContextual` 取 Context 身份的两段）。它委托的 `OpenCapabilityService` 还不存在——红着，下一步补。

`demo/demo05/open/controller/OpenGatewayController.java` **整类替换为**（新增对话端点：从 Reactor Context 取过滤器写入的身份，防伪造纪律的最后一道闸——没有身份就 401，绝不信任请求体）：

```java
package demo.demo05.open.controller;

import java.util.List;

import demo.demo05.open.accessor.Accessor;
import demo.demo05.open.catalog.CapabilityCard;
import demo.demo05.open.catalog.CapabilityDirectory;
import demo.demo05.open.service.OpenCapabilityService;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 开放网关 HTTP 面：身份取自 Reactor Context（ApiKeyAuthWebFilter 写入），执行委托 OpenCapabilityService。 */
@RestController
@RequestMapping("/demo05/open")
public class OpenGatewayController {

    private final CapabilityDirectory directory;
    private final OpenCapabilityService capabilityService;   // ★ 本步新增：开放对话执行体（步骤 2 版只有目录依赖）

    public OpenGatewayController(CapabilityDirectory directory,
                                 OpenCapabilityService capabilityService) {   // ★ 本步修改：原单参构造器（步骤 2 版）
        this.directory = directory;
        this.capabilityService = capabilityService;
    }

    /** 能力目录（市场货架全景）。 */
    @GetMapping("/catalog")
    public Mono<List<CapabilityCard>> catalog() {
        return directory.market();
    }
```

`demo/demo05/open/controller/OpenGatewayController.java`（同文件下半：开放对话端点——两轨在此汇合）：

```java
    /** 开放对话：HTTP 轨（X-Api-Key）与 SDK 轨（Bearer 开放凭证）在此汇合。★ 本步新增端点。 */
    @PostMapping(value = "/v1/agent/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chat(@RequestBody OpenCapabilityService.OpenChatRequest body) {
        // deferContextual：订阅时才读 Context（装配时读是空的——Context 是订阅时的链路属性）
        return Flux.deferContextual(ctx -> {
            Accessor accessor = ctx.getOrDefault(Accessor.CONTEXT_KEY, null);
            if (accessor == null) {
                return Flux.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺失接入方身份"));
            }
            return capabilityService.chatFor(accessor, body);   // 校验失败 → 403/404
        });
    }
}
```

**为什么是 `Flux.deferContextual`**：Context 是**订阅时**的链路属性，不是装配时的——`deferContextual` 延迟到订阅时才读 Context；身份缺失显式 401（过滤器只放行"有有效 Key"的请求，Context 里身份对象缺失属于防御分支）。

**被推着补：开放执行体**——契约与依赖、编排入口、三个私有方法，三段按序抄。

`demo/demo05/open/service/OpenCapabilityService.java`（上半：契约与依赖。单类直写无接口；它是开放网关的**编排主类**，与回迁的 `OpenCredentialService` 同收 `service/`（`*Service` 固定后缀即目录）；目录/登记/鉴权组件已按角色落 `catalog/`、`registry/`、`accessor/`、`filter/`，本类跨目录 import 它们。对 platform/gateway 的调用收进两个声明式客户端接口——镜像 record 随各自的接口走，本类不再持有 WebClient）：

```java
package demo.demo05.open.service;

import java.util.List;

import demo.demo05.open.accessor.Accessor;
import demo.demo05.open.catalog.CapabilityDirectory;
import demo.demo05.open.client.GatewayCredentialClient;
import demo.demo05.open.client.PlatformChatClient;

import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 开放网关执行体：订阅/目录校验 → 凭证交换 → 以内部身份透传会话编排（双轨汇合后只有一条路径）。 */
@Service
public class OpenCapabilityService {

    /** 开放对话请求：身份不在此处——它永远来自已验证的凭证，绝不来自请求体（防伪造，步骤 1/4）。 */
    public record OpenChatRequest(
            String sessionId,
            String userId,
            String message,
            List<String> capabilities   // 本次对话使用的能力（SDK = 声明集；HTTP 轨 = 请求方声明）
    ) {
        // 紧凑构造器防御性处理：null 容错 + 不可变拷贝（契约类自己保证不变量，不依赖调用方自觉）
        public OpenChatRequest {
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        }
    }

    private final CapabilityDirectory directory;
    // ★ 本步修改：原为 WebClient.create("http://localhost:8081") 内联字段——换注入的两个声明式客户端（装配在 OpenClientConfig）
    private final GatewayCredentialClient gateway;
    private final PlatformChatClient platform;

    // ★ 本步修改：原单参构造器——追加两个跨包客户端
    public OpenCapabilityService(CapabilityDirectory directory,
                                 GatewayCredentialClient gateway,
                                 PlatformChatClient platform) {
        this.directory = directory;
        this.gateway = gateway;
        this.platform = platform;
    }
```

`demo/demo05/open/service/OpenCapabilityService.java`（同文件下半：编排入口——`chatFor` 的响应式链 = 校验（Mono）→ 凭证交换（Mono）→ SSE 透传（Flux），三段拼接：校验不过根本不发生凭证交换与转发）：

```java
    /** 已验身份的公共路径（两轨身份都经过滤器写入 Reactor Context 后由控制器调用）。 */
    public Flux<ServerSentEvent<String>> chatFor(Accessor accessor, OpenChatRequest request) {
        // thenMany 串接三段：校验（Mono）通过才触发凭证交换与转发——校验失败短路，零副作用
        return verifyAccess(accessor, request)
                .thenMany(issueInternalCredential(accessor.mappedLine())
                        .flatMapMany(credential -> forward(accessor, request, credential)));
    }
```

`demo/demo05/open/service/OpenCapabilityService.java`（下半：三个私有方法。**凭证交换**是本类的核心动作——开放身份验证完后，open 包替接入方向 gateway 凭证端点换取 `assistantLine=mappedLine` 的内部短期凭证，再带 `Authorization: Bearer` 调 `/demo05/chat`：[06-多助手隔离与资源治理.md 步骤 2] 的 `CredentialNamespaceFilter` 验签后注入受信 ns，内部归因链原样复用。这就是开放网关版的 **Token Exchange**：生产态里"换凭证+带头转发"对应"剥除外部头→重注入受信头→转发内部平台"，语义不变、载体从头换成了标准 HTTP 凭证头）：

```java
    /** ① 订阅 + 目录校验（fail-closed）：声明能力 ⊆ 登记订阅，且目录（注册中心）认领。 */
    private Mono<Void> verifyAccess(Accessor accessor, OpenChatRequest request) {
        // concatMap 逐个串行校验：第一个失败立即短路，不做无意义的后续查询
        return Flux.fromIterable(request.capabilities())
                .concatMap(capabilityId -> {
                    // 订阅校验先行：越权（403 FORBIDDEN）与不在目录（404 NOT_FOUND）语义分开
                    if (!accessor.allowedCapabilities().contains(capabilityId)) {
                        return Mono.error(new ResponseStatusException(
                                HttpStatus.FORBIDDEN, "能力未订阅: " + capabilityId));
                    }
                    return directory.contains(capabilityId)
                            .filter(Boolean::booleanValue)   // filter(false) 变空：Mono 空语义复用为"业务不存在"
                            .switchIfEmpty(Mono.error(new ResponseStatusException(
                                    HttpStatus.NOT_FOUND, "能力不在目录: " + capabilityId)))
                            .then();
                })
                .then();
    }

    /** ② 凭证交换：mappedLine → 内部短期凭证（管理密钥来自环境变量，硬性规则 9）。 */
    private Mono<GatewayCredentialClient.GatewayCredential> issueInternalCredential(String mappedLine) {
        // ★ 本步修改：原为 http.post().uri(...).contentType(...).bodyValue(...).retrieve().bodyToMono(...) 手写调用链——换接口方法调用
        return gateway.issue(new GatewayCredentialClient.CredentialIssueRequest(
                mappedLine, System.getenv("GATEWAY_ADMIN_KEY")));   // 管理密钥现场从环境变量读：不落字段、不进日志
    }

    /** ③ 透传：Bearer 内部凭证 + 接入方前缀改写，SSE 流原样返回（delta 载荷不解析——网关是协议转发层）。 */
    private Flux<ServerSentEvent<String>> forward(Accessor accessor, OpenChatRequest request,
                                                  GatewayCredentialClient.GatewayCredential credential) {
        // ★ 本步修改：原为 http.post().uri(...).headers(...).bodyValue(...).retrieve().bodyToFlux(...) 手写调用链——换接口方法调用
        return platform.chat(
                // 内部凭证放 Authorization：对内这就是一次普通平台调用（06 篇验签链自动生效）
                "Bearer " + credential.value(),
                new PlatformChatClient.ChatRequestBody(
                        accessor.mappedLine(),
                        // 会话键/用户键带接入方前缀：多接入方共用内部线时不串会话（06 篇 ns 隔离的开放版）
                        accessor.accessorId() + ":" + request.sessionId(),
                        accessor.accessorId() + ":" + request.userId(),
                        request.message(),
                        enabledTools(request)));
    }

    /** 只有 TOOL 型能力进入 enabledTools（CHAT/RETRIEVAL 是编目概念，不直接变工具参数）。 */
    private List<String> enabledTools(OpenChatRequest request) {
        return request.capabilities().stream()
                .filter(directory::isToolType)   // 能力 ≠ 工具：CHAT/RETRIEVAL 由对话编排间接消费
                .toList();
    }
}
```

`OpenCapabilityService` 注入的两个客户端接口还不存在——镜像 record 随各自的接口走（契约跟着消费它的客户端，不再散落在编排类体内）。

`demo/demo05/open/client/GatewayCredentialClient.java`（绿地类：open → gateway 凭证签发的声明式接口）：

```java
package demo.demo05.open.client;

import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

import reactor.core.publisher.Mono;

/**
 * 网关凭证客户端：open → gateway 凭证端点的声明式 HTTP 接口。
 * 嵌套镜像 record 字段与 [02-LLM网关独立.md 步骤 4] CredentialController 契约逐字对齐（不 import 对方类）。
 */
public interface GatewayCredentialClient {

    /** gateway 凭证端点的请求/响应镜像。 */
    record CredentialIssueRequest(String assistantLine, String longTermKey) {}

    /** 镜像三件套之三：字段与被调方契约逐字对齐（不 import 对方类）。 */
    record GatewayCredential(String value, long expiresAt) {}

    /** 以管理密钥换一条助手线内部短期凭证（Token Exchange 的换取半程）。 */
    @PostExchange("/demo05/gateway/credentials")
    Mono<GatewayCredential> issue(@RequestBody CredentialIssueRequest request);
}
```

`demo/demo05/open/client/PlatformChatClient.java`（绿地类：open → platform 对话端点的声明式 SSE 接口）：

```java
package demo.demo05.open.client;

import java.util.List;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.PostExchange;

import reactor.core.publisher.Flux;

/**
 * 平台对话客户端：open → platform /demo05/chat 的声明式 HTTP 接口。
 * 返回 Flux<ServerSentEvent<String>>——SSE 流直通（WebClientAdapter 的 exchangeForBodyFlux 承接）；
 * 请求体镜像 record 字段与 [01-最小Demo搭建.md 步骤 5] ChatRequest 对齐。
 */
public interface PlatformChatClient {

    /** platform 对话端点（ChatController）的请求体镜像。 */
    record ChatRequestBody(String assistantLine, String sessionId, String userId,
                           String message, List<String> enabledTools) {}

    /**
     * 以内部身份发起一次会话（SSE 流式）。
     * @param authorization 完整凭证头值（"Bearer xxx"——open 包换来的内部短期凭证）
     */
    @PostExchange("/demo05/chat")
    Flux<ServerSentEvent<String>> chat(@RequestHeader("Authorization") String authorization,
                                       @RequestBody ChatRequestBody body);
}
```

`demo/demo05/open/config/OpenClientConfig.java`（绿地类：本篇三个客户端接口的集中装配——唯一知道"对端在哪"的地方，生产态换独立进程只改这里的 baseUrl）：

```java
package demo.demo05.open.config;

import demo.demo05.open.client.GatewayCredentialClient;
import demo.demo05.open.client.PlatformChatClient;
import demo.demo05.open.client.ToolhubProbeClient;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 开放包客户端装配：toolhub 探针 / gateway 凭证 / platform 对话三件一次装配。
 * 全部 WebClientAdapter 响应式——三个客户端都跑在响应式链上（contains/chatFor 转发链），必须非阻塞。
 */
@Configuration
public class OpenClientConfig {

    @Bean
    public ToolhubProbeClient toolhubProbeClient() {
        return build(ToolhubProbeClient.class);
    }

    @Bean
    public GatewayCredentialClient gatewayCredentialClient() {
        return build(GatewayCredentialClient.class);
    }

    @Bean
    public PlatformChatClient platformChatClient() {
        return build(PlatformChatClient.class);
    }

    // 三个接口同一对端地址与适配器：收敛一个私有工厂，装配声明只留"谁是谁"
    private static <S> S build(Class<S> type) {
        WebClient webClient = WebClient.builder()
                .baseUrl("http://localhost:8081")   // 学习态单进程自环；生产态 = 各独立服务地址
                .build();
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(type);
    }
}
```

**关键点解读**：
- **会话键带接入方前缀**（`accessorId + ":" + sessionId`）：内部 `ChatService` 的会话键是 `ns:sessionId`（[06-多助手隔离与资源治理.md 步骤 1]），partner-x 与 general 线自己共用 `general:` 命名空间时不加前缀必串会话——开放层的改写让隔离不依赖内部契约变更。
- **SSE 载荷不解析**：`bodyToFlux(ServerSentEvent<String>)` 拿到的 data 就是 `{"delta":"..."}` 原始文本，原样透传给调用方——开放网关是协议转发层，强类型解析既多余又把 open 包焊死在 `AgentEvent` 的 Java 类型上（那正是跨包 Java 依赖的变体）。
- **每次对话签发一次内部凭证**：签发是本地 HMAC 计算（HTTP 自调用，无网络开销），15 分钟 TTL 每次新签最简单且不引入缓存失效问题；生产态换独立进程后此处加凭证缓存（TTL 内复用），接口不变。

**OAuth 2.0 客户端凭证轨（合作伙伴，二期）**：对需要更细授权范围（scope 限定能力子集）与可吊销凭证的合作伙伴，开放网关增加 OAuth client_credentials 端点（`/oauth/token` 签发短寿命 JWT，网关本地验签）。基于 spring-security-oauth2-resource-server 实现为业界标准做法——**需在 pom.xml 中添加依赖 `org.springframework.boot:spring-boot-starter-oauth2-resource-server` 并引入后 javap 实证其过滤器链 API（本地仓库未下载该 jar，按铁律 0 标注，以下为概念代码）**；本项目手写 API Key 轨已覆盖内部主场景，OAuth 轨作为对外开放的二期目标（ADR-033 记录双轨取舍）。

```java
// 概念代码：OAuth client_credentials 轨的接入形态骨架（真实 API 需引入依赖后 javap 实证，见上注）
// @Component
// public class OAuthResourceServerConfig {
//     // 注册 JwtDecoder（网关本地验签，不外呼）；scope → 订阅能力的映射复用 Accessor.allowedCapabilities
//     // 令牌自省/吊销走 policy-service（与 API Key 吊销同一治理面，步骤 6）
// }
```

**✅ 立即验证**（四类请求一次打全，让网关自证清白——鉴权/防伪造/订阅边界全覆盖）：

```bash
# ① 无 X-Api-Key → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo05/open/v1/agent/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查待办","capabilities":["agent.chat","todo-query"]}'
# 预期输出：401

# ② 伪造 Key → 401
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo05/open/v1/agent/chat" \
  -H "X-Api-Key: wrong-key" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查待办","capabilities":["agent.chat","todo-query"]}'
# 预期输出：401

# ③ 有效 Key + 伪造内部头 → 200 且 SSE 正常（伪造头被剥除，身份按登记表还原）
curl -N -X POST "http://localhost:8081/demo05/open/v1/agent/chat" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "X-Agent-Ns: rc" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"查一下待办状态","capabilities":["agent.chat","todo-query"]}'
# 预期（SSE 流，delta 内容因模型而异）：
# data:{"delta":"您"}
# data:{"delta":"的待办"}
# data:{"delta":"状态是…"}
# 且 general 线系统提示词生效（mappedLine=general，而非伪造头声称的 rc）

# ④ 有效 Key + 未订阅能力 → 403（市场只卖订阅内的能力）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo05/open/v1/agent/chat" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-p1","userId":"u1","message":"宫保鸡丁怎么做","capabilities":["agent.chat","recipe-qa"]}'
# 预期输出：403
```

失败排查：③中伪造头生效（rc 线系统提示词出现）→ 内部头未被剥除（受信头纪律破坏，查 `ApiKeyAuthWebFilter` 剥除顺序是否在鉴权之前）；④返回 200 → 订阅校验漏做；③ 500 且日志有 401 回包 → `GATEWAY_ADMIN_KEY` 与 02 篇网关凭证端点校验值不一致（凭证交换被拒，逐字核对环境变量）；总耗时明显高于直连 `/demo05/chat` → 正常（首次调用含模型首 token 延迟，属模型侧而非网关侧）。

### 步骤 4：开放凭证签发与自动续期（SDK 轨的地基）

**为什么（三问）**：①`OpenCredentialService` 把"长期密钥"换成一个 15 分钟 TTL 的 HMAC 短期开放凭证（格式 `accessorId.expiry.signature`），过滤器凭它认出 SDK 轨身份；rc 线的 `RcCredentialRefresher`（SDK 风格客户端的第一个组件）让业务代码**永远接触不到"过期凭证"这个概念**——它在 10 分钟处主动换新。②为什么此刻需要？——内部助手线（SDK 轨）从公网语义里借道 `/demo05/open/**`，必须持可验签的短期凭证；步骤 5 的门面消费的正是这两个组件。③为什么这么写？——**签名密钥、凭证格式、TTL 三样全部与 v2 网关凭证链同源**（同一个 `GATEWAY_CREDENTIAL_SECRET`、同一种 HMAC-SHA256、同为 15 分钟，ADR-007/ADR-033）——但**不 import gateway 包的任何类**（跨包零 Java 依赖铁律）：`OpenCredentialService` 是 open 包内的自包含最小实现，"复用凭证链"复用的是**协议与密钥**，不是 Java 类；生产态签发/验签收口到 policy-service 或独立 open-gateway 进程，代码形态不变。

换证入口先行——`OpenCredentialController`（SDK 轨的长期密钥换证 HTTP 面）。它委托的 `OpenCredentialService` 还不存在——红着，下一步补。

`demo/demo05/open/controller/OpenCredentialController.java`（SDK 轨的换证入口；过滤器对 `/demo05/open/credentials` 白名单放行——它以长期密钥自证身份，不要求已持凭证。错误体 `OpenError` 与正常体分开，401 语义清晰）：

```java
package demo.demo05.open.controller;

import demo.demo05.open.service.OpenCredentialService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 开放凭证签发端点：接入方长期密钥 → 15 分钟短期凭证（生产态随 open 包独立部署）。 */
@RestController
@RequestMapping("/demo05/open")
public class OpenCredentialController {

    private final OpenCredentialService credentials;

    public OpenCredentialController(OpenCredentialService credentials) {
        // 签发逻辑全在 service：controller 只做"SecurityException → 401"的 HTTP 映射
        this.credentials = credentials;
    }

    @PostMapping("/credentials")
    public Mono<ResponseEntity<?>> issue(@RequestBody IssueCredentialRequest req) {
        // issue 是同步 HMAC 计算：fromCallable 适配成 Mono——订阅时才执行，不占 EventLoop
        return Mono.fromCallable(() -> credentials.issue(req.accessorId(), req.longTermKey()))
                .map(ResponseEntity::ok)   // 200 + 凭证体：SDK 拿到即用（无额外握手）
                .onErrorResume(SecurityException.class, e -> Mono.just(
                        ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                .body(new OpenError(e.getMessage()))));
    }

    /** 换证请求：长期密钥在此自证身份（本端点被过滤器白名单放行，不要求已持凭证）。 */
    public record IssueCredentialRequest(String accessorId, String longTermKey) {}

    /** 错误体与正常体分开：401 语义在类型上可辨（接入方 SDK 好解析）。 */
    public record OpenError(String error) {}
}
```

**被推着补：签发器**（两段：字段/构造/签名 + 验签与签发）。它的 `issue()` 要查登记表——还缺两个方法，紧随其后补上。

`demo/demo05/open/service/OpenCredentialService.java`（上半：字段、构造、签名。HMAC 密钥构造期从环境变量加载——缺失直接启动失败，与 v2 网关同一 fail-fast 口径）：

```java
package demo.demo05.open.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;

import demo.demo05.open.accessor.Accessor;
import demo.demo05.open.registry.AccessorRegistry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/** 开放凭证：编解码与签发（HMAC-SHA256；密钥/格式/TTL 与 v2 凭证链同源——复用协议与密钥，不 import 网关类）。 */
@Component
public class OpenCredentialService {

    private static final long TTL_MILLIS = 15 * 60 * 1000L;   // 与 v2 凭证同 TTL（ADR-007）

    private final byte[] secret;   // HMAC 密钥字节串：构造器 requireNonNull 启动 fail-fast——无密钥不带病开轨
    private final AccessorRegistry registry;

    public OpenCredentialService(AccessorRegistry registry) {
        this.registry = registry;
        this.secret = Objects.requireNonNull(
                System.getenv("GATEWAY_CREDENTIAL_SECRET"),
                "GATEWAY_CREDENTIAL_SECRET 未配置：开放凭证轨不可用").getBytes(StandardCharsets.UTF_8);
    }

    /** 短期开放凭证（value 形态：accessorId.expiry.signature）。 */
    public record OpenCredential(String value, long expiresAt) {}

    /** HMAC-SHA256 签名（十六进制——与 v2 CredentialVerifier 同手法）。 */
    private String sign(String payload) {
        try {
            // 每次新建 Mac 实例：Mac 非线程安全，共享实例会串签名状态
            Mac mac = Mac.getInstance("HmacSHA256");
            // 密钥只进 Mac：byte[] 无 toString 泄露面
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC 初始化失败", e);
        }
    }
```

`demo/demo05/open/service/OpenCredentialService.java`（下半：验签与签发。**过期判断在验签之后**——先确认凭证没被篡改，再看时间（[02-LLM网关独立.md 步骤 3] 同纪律）；验签比较用 `MessageDigest.isEqual` 常量时间）：

```java
    /** 验签 → 还原 accessorId（畸形/伪造/过期一律 Optional.empty，不抛异常——过滤器按"未验出身份"处理）。 */
    public java.util.Optional<String> verify(String credential) {
        if (credential == null) {
            return java.util.Optional.empty();
        }
        // 三段式拆解：accessorId.expiry.signature（点号分隔，段数不对即畸形）
        String[] parts = credential.split("\\.");
        if (parts.length != 3) {
            return java.util.Optional.empty();
        }
        String accessorId = parts[0];
        String expiry = parts[1];
        // 先验签后看时间：被篡改的凭证不告诉它"你过期了"（不向伪造者泄露任何校验顺序信息）
        boolean signatureOk = MessageDigest.isEqual(
                sign(accessorId + "." + expiry).getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8));
        // 两种失败返回同一种空：验签方无法从响应区分"伪造"还是"过期"（防探测）
        if (!signatureOk || System.currentTimeMillis() > Long.parseLong(expiry)) {
            return java.util.Optional.empty();
        }
        // 最小还原：凭证里只有 id，权限/订阅在登记表（凭证不背业务数据）
        return java.util.Optional.of(accessorId);
    }

    /** 签发：长期密钥校验通过后，用同一 HMAC 造 15 分钟凭证。 */
    public OpenCredential issue(String accessorId, String longTermKey) {
        Accessor accessor = registry.byLongTermKey(accessorId, longTermKey)
                .orElseThrow(() -> new SecurityException("接入方未登记或长期密钥错误"));
        // TTL 从签发时刻起算：死线写进凭证本体，验签方无状态（不需要存储"签发过什么"）
        long expiresAt = System.currentTimeMillis() + TTL_MILLIS;
        // 载荷最小化：只含 id + 死线，不塞权限/订阅（那些在登记表）
        String payload = accessor.accessorId() + "." + expiresAt;
        return new OpenCredential(payload + "." + sign(payload), expiresAt);
    }
}
```

`AccessorRegistry` 增量（本步新增两个方法：SDK 轨的长期密钥校验——哈希字节常量时间比较，防时序侧信道；凭证验签后的身份回查。——上面的 `issue()` 签发要用 `byLongTermKey` 校验长期密钥，下一步过滤器的凭证轨要用 `byId` 回查身份）：

```java
    /** SDK 轨：接入方 id + 长期密钥 → 身份（哈希字节常量时间比较，防时序侧信道）。★ 本步新增方法。 */
    public Optional<Accessor> byLongTermKey(String accessorId, String longTermKey) {
        Accessor accessor = accessors.get(accessorId);
        // id 缺失与 key 为空同样返回空：不区分（防账号枚举探测）
        if (accessor == null || longTermKey == null) {
            return Optional.empty();
        }
        // 双方都转字节再比：MessageDigest.isEqual 是常量时间比较——普通 equals 首字节命中即短路，会泄露"猜对几位"
        byte[] given = HexFormat.of().parseHex(sha256(longTermKey));
        byte[] stored = HexFormat.of().parseHex(accessor.longTermKeyHash());
        return MessageDigest.isEqual(given, stored)
                ? Optional.of(accessor)
                : Optional.empty();
    }

    /** 开放凭证验签后的身份回查（principal = accessorId）。★ 本步新增方法。 */
    public Optional<Accessor> byId(String accessorId) {
        return Optional.ofNullable(accessors.get(accessorId));   // 直接 get：登记表是唯一真相（无缓存/无二级表）
    }
```

**第二道口接上 SDK 轨**：`ApiKeyAuthWebFilter` 整类替换（API Key 优先、开放凭证兜底，两轨汇合进 Reactor Context，三段按序抄）。

`demo/demo05/open/filter/ApiKeyAuthWebFilter.java` **整类替换为**（新增 Bearer 开放凭证轨：API Key 优先、开放凭证兜底，两轨身份**都在过滤器汇合**写进 Reactor Context——"双轨只发生在身份从哪来，不发生在身份来了之后怎么办"的字面代码化。构造器多注入 `OpenCredentialService`）：

```java
package demo.demo05.open.filter;

import java.util.Optional;

import demo.demo05.open.accessor.Accessor;
import demo.demo05.open.registry.AccessorRegistry;
import demo.demo05.open.service.OpenCredentialService;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/** 开放网关双轨鉴权：X-Api-Key（公网轨）+ Bearer 开放凭证（SDK 轨），身份汇合进 Reactor Context。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyAuthWebFilter implements WebFilter {

    /** 内部受信头：外部请求一律剥除（v6 防伪造纪律——受信头只可能由凭证链按登记身份注入）。 */
    public static final String NS_HEADER = "X-Agent-Ns";

    private final AccessorRegistry registry;
    private final OpenCredentialService credentials;   // ★ 本步新增：SDK 轨验签器（步骤 1 版只有 registry）

    public ApiKeyAuthWebFilter(AccessorRegistry registry, OpenCredentialService credentials) {   // ★ 本步修改：原单参构造器（步骤 1 版）
        this.registry = registry;
        this.credentials = credentials;
    }
```

`demo/demo05/open/filter/ApiKeyAuthWebFilter.java`（同文件中段：filter 主流程——换证端点白名单、API Key 轨优先、开放凭证轨兜底）：

```java
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {   // ★ 本步修改：原仅 API Key 轨单分支（步骤 1 版）——现白名单 + 双轨汇合
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/demo05/open/")) {
            return chain.filter(exchange);   // 非开放路径零干预
        }
        if (path.startsWith("/demo05/open/credentials")) {
            return chain.filter(stripped(exchange));   // 换证端点以长期密钥自证，白名单放行
        }
        ServerWebExchange cleanExchange = stripped(exchange);
        // 白名单过完先剥头：换证端点也要干净（白名单 ≠ 免剥头）
        // ① API Key 轨（公网合作伙伴）：先哈希再查表
        Optional<Accessor> byKey = registry.byApiKey(
                cleanExchange.getRequest().getHeaders().getFirst("X-Api-Key"));
        if (byKey.isPresent()) {
            return chain.filter(cleanExchange)
                    .contextWrite(ctx -> ctx.put(Accessor.CONTEXT_KEY, byKey.get()));
        }
        // ② 开放凭证轨（内部助手线 SDK）：验签 → 还原 accessorId → 查登记表
        Optional<Accessor> byCredential = credentials
                .verify(bearerToken(cleanExchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION)))
                .flatMap(registry::byId);   // 验签得 id 再查表：verify 只信签名，身份以登记表为准
        if (byCredential.isPresent()) {
            // 两轨汇合点：无论从哪轨来，进 Context 的都是同一个 Accessor——下游零分叉
            return chain.filter(cleanExchange)
                    .contextWrite(ctx -> ctx.put(Accessor.CONTEXT_KEY, byCredential.get()));
        }
        cleanExchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        return cleanExchange.getResponse().setComplete();
    }
```

`demo/demo05/open/filter/ApiKeyAuthWebFilter.java`（同文件末段：两个私有工具方法）：

```java
    /** 先剥内部受信头再鉴权：失败路径也不能让伪造头流进任何下游。 */
    private ServerWebExchange stripped(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(headers -> headers.remove(NS_HEADER))
                .build();
        return exchange.mutate().request(request).build();   // 不可变重建：WebFlux 请求不能原地改头
    }

    /** "Bearer <token>" 取 token 段；无头/畸形返回 null（verify 对 null 一律 Optional.empty）。 */
    private String bearerToken(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length())
                : null;   // null 交给 verify 统一吞：畸形与缺失同语义
    }
}
```

`demo/demo05/open/config/OpenAccessConfig.java` 的 `seedAccessors()` 方法**整方法替换为**（追加 rc 登记——**长期密钥轨**的种子；注意 rc 的 API Key 与长期密钥学习态同源演示，生产态两者独立签发）：

```java
    @PostConstruct
    void seedAccessors() {   // ★ 本步修改：原仅 partner-x 登记（步骤 1 版）——追加 rc 的长期密钥轨登记
        String partnerKey = System.getenv("DEMO05_PARTNER_API_KEY");
        if (partnerKey != null) {
            // 订阅集 = 可声明能力上限：chat + todo-query（步骤 3 探针③的待办对话依赖 todo-query 在订阅内）
            registry.register(new Accessor("partner-x", "供应商X", "general",
                    List.of("agent.chat", "todo-query"), ""), partnerKey, partnerKey);
        } else {
            LOG.warn("未配置 DEMO05_PARTNER_API_KEY：partner-x 接入方未登记（开放 HTTP 轨不可用）");
        }
        String hrKey = System.getenv("DEMO05_RC_ACCESSOR_KEY");   // ★ 本步新增：rc 登记（SDK 轨种子）
        if (hrKey != null) {
            // 第二参空串 = 不走 API Key 轨：rc 是内部助手线，只走 SDK 凭证轨
            registry.register(new Accessor("rc", "", "rc",
                    List.of("agent.chat", "todo-query", "recipe-qa"), ""),
                    hrKey, hrKey);   // 学习态演示：长期密钥与 API Key 同源；生产态两者独立签发
        } else {
            // 与 partner 同纪律：缺配置告警不炸（SDK 轨缺席可观测）
            LOG.warn("未配置 DEMO05_RC_ACCESSOR_KEY：rc 接入方未登记（SDK 轨不可用）");
        }
    }
```

rc 线的 SDK 风格客户端从这里开始（类平铺在 assistant 包的功能目录、用 `Rc` 前缀与 Tr/Ge/Rd 区分——门面 `RcOpenAgentClient` 以 `Client` 固定后缀落 `client/`，续期器 `RcCredentialRefresher` 按"凭证续期"角色落 `credential/`，声明式配置 `RcSdkProperties` 以 `Properties` 后缀落 `properties/`；**不 import open 包任何类**，全部契约用本包镜像 record，这就是"接入方与平台之间只有 JSON 契约"的代码证据）：

`demo/demo05/assistant/properties/RcSdkProperties.java`（声明式接入配置——**这就是 rc 线"全部的接入代码"的配置面**。record 的**紧凑构造器**在字段赋值前运行，是属性类做"缺省归一"的最佳位置：一处归一 vs 消费方 N 处防御，构造完成即合法）：

```java
package demo.demo05.assistant.properties;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 声明式接入配置（前缀 demo05.assistant.rc.sdk）。生产态前缀由 SDK 品牌定（如 agent.sdk），机制相同。 */
@ConfigurationProperties(prefix = "demo05.assistant.rc.sdk")   // 声明式三行 yaml 接入：业务代码零硬编码
public record RcSdkProperties(
        String accessorId,                  // 接入方身份（"rc"），对应开放网关登记表
        String longTermKey,                 // 长期密钥（换开放凭证用；业务代码永远不直接拿它调能力）
        List<CapabilityRef> capabilities    // 声明使用的能力（对应能力目录 capability id）
) {
    /** 能力引用只带 id：声明最小契约，未来加参数不动行格式。 */
    public record CapabilityRef(String id) {}

    /** 紧凑构造器：缺省值在属性侧归一，消费方永远拿到合法对象。 */
    public RcSdkProperties {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }
}
```

`demo/demo05/assistant/credential/RcCredentialRefresher.java`（上半：凭证自动续期——15 分钟 TTL 的前 2/3 处主动换新。它是"凭证续期"角色而非编排，按功能目录角色细分落独立目录 `credential/`（`Rc` 前缀保留，与助手线平铺纪律一致；`RcSdkProperties` 落 `properties/`，本类跨目录 import 它）。换证走声明式接口 `OpenCredentialApi`（同步 `RestClientAdapter` 装配），调用只出现在**启动主线程**（构造期首签）与 **SDK 守护线程**（定时续期），两类线程都不是 WebFlux EventLoop——"EventLoop 禁 block"铁律的边界论证：禁的是事件循环线程上的阻塞调用，不是所有后台线程）。**可观察出口**（后台组件没有 HTTP 面，结构化日志行就是它的接口——铁律六之一形态②）：首签成功打一行 `INFO`、续期成功打一行 `DEBUG`：

```java
package demo.demo05.assistant.credential;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import demo.demo05.assistant.properties.RcSdkProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import demo.demo05.assistant.client.OpenCredentialApi;

/** 短期开放凭证续期器：10 分钟主动换新（15 分钟 TTL 的前 2/3），失败沿用旧凭证并退避重试。 */
@Component
public class RcCredentialRefresher {

    private static final Logger LOG = LoggerFactory.getLogger(RcCredentialRefresher.class);
    private static final Duration RENEW_EVERY = Duration.ofMinutes(10);   // TTL 15min 的 2/3 节律

    /** 开放凭证的镜像 record（只声明消费方字段：value/expiresAt）。 */
    public record OpenCredentialView(String value, long expiresAt) {}

    private final RcSdkProperties props;
    // ★ 本步修改：原为 RestClient.create() 内联字段——换注入的声明式接口（跨包通信一律 @HttpExchange，装配在 OpenCredentialClientConfig）
    private final OpenCredentialApi openApi;
    /** 凭证持有：AtomicReference 原子换新——读侧永不空窗（要么旧要么新）。 */
    private final AtomicReference<OpenCredentialView> current =
            new AtomicReference<>(new OpenCredentialView("", 0L));

    // ★ 本步修改：原单参构造器——追加声明式接口入参（调用仍只在启动线程/守护线程，EventLoop 禁 block 的边界论证见上方正文）
    public RcCredentialRefresher(RcSdkProperties props, OpenCredentialApi openApi) {
        this.props = props;
        this.openApi = openApi;
        try {
            issue();   // 构造期首签：启动即持证（失败不炸——定时器 10 分钟后自动补签）
            LOG.info("开放凭证已签发 accessorId={} expiresAt={}",
                    props.accessorId(), current.get().expiresAt());   // 可观察出口①
        } catch (Exception e) {
            LOG.warn("首次凭证签发失败（10 分钟后自动重试）: {}", e.getMessage());
        }
        // 固定频率调度：续期偶发变慢也不漂移节律（scheduleAtFixedRate 按"计划点"排程）
        REFRESHER.scheduleAtFixedRate(this::refreshSafe,
                RENEW_EVERY.toMillis(), RENEW_EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }
```

`demo/demo05/assistant/credential/RcCredentialRefresher.java`（下半：换证与节律。**原子替换、永不空窗**——`AtomicReference.set` 是单次原子写，读侧要么拿到旧凭证要么新凭证；**失败静默降级**——续期失败只记日志、沿用旧凭证，SDK 的容错原则是"我的失败不能变成业务的失败"）：

```java
    /** 当前有效凭证（业务代码不感知续期节奏）。 */
    public OpenCredentialView current() {
        return current.get();   // 普通读即可：引用不可变，读到旧版/新版都是合法完整凭证
    }

    /** 换证：长期密钥 → 短期凭证，成功后原子替换。 */
    private void issue() {
        // ★ 本步修改：原为 http.post().uri(...).contentType(...).body(...).retrieve().body(...) 手写调用链——换接口方法调用
        // 响应只取声明字段（镜像 record 随接口走）：开放契约加字段不破坏旧 SDK
        OpenCredentialView credential =
                openApi.issue(new OpenCredentialApi.IssueRequest(props.accessorId(), props.longTermKey()));
        current.set(credential);   // 单次原子写：无"删旧再放新"的中间空窗
    }

    /** 定时续期入口：异常全吞——调度线程的异常逃逸会终止后续所有调度。 */
    private void refreshSafe() {
        try {
            issue();
            LOG.debug("开放凭证已续期 expiresAt={}", current.get().expiresAt());   // 可观察出口②
        } catch (Exception e) {
            // 失败沿用旧凭证：SDK 的失败不能变成业务的失败（距过期还有 5 分钟余量）
            LOG.warn("凭证续期失败，沿用旧凭证: {}", e.getMessage());
        }
    }

    /** 单线程守护调度器：SDK 内部唯一的后台线程；daemon 不阻塞 JVM 退出。 */
    private static final ScheduledExecutorService REFRESHER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "rc-sdk-credential-refresher");
                t.setDaemon(true);
                return t;
            });
}
```

`demo/demo05/assistant/client/OpenCredentialApi.java`（绿地类：换证的声明式接口——镜像 record 随接口走；调用只在启动线程/守护线程，同步 `RestClientAdapter` 装配）：

```java
package demo.demo05.assistant.client;

import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

/**
 * 开放凭证客户端：助手线 SDK → open 包换证端点的声明式 HTTP 接口。
 * 同步返回——消费方在启动主线程与守护线程调用（EventLoop 禁 block 的边界：禁的是事件循环，不是后台线程）。
 */
public interface OpenCredentialApi {

    /** 换证请求的镜像 record（/demo05/open/credentials 契约）。 */
    record IssueRequest(String accessorId, String longTermKey) {}

    /** 长期密钥换一条短期开放凭证（镜像 record 只声明消费方字段）。 */
    @PostExchange("/demo05/open/credentials")
    RcCredentialRefresher.OpenCredentialView issue(@RequestBody IssueRequest request);
}
```

`demo/demo05/assistant/config/OpenCredentialClientConfig.java`（绿地类）：

```java
package demo.demo05.assistant.config;

import demo.demo05.assistant.client.OpenCredentialApi;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 开放凭证客户端装配：同步 RestClientAdapter——调用方是启动线程/SDK 守护线程，同步接口即可；
 * 学习态自环 8081；生产态 = 开放网关独立地址（与 OpenGatewayClientConfig 同址可配）。
 */
@Configuration
public class OpenCredentialClientConfig {

    @Bean
    public OpenCredentialApi openCredentialApi() {
        RestClient http = RestClient.builder()
                .baseUrl("http://localhost:8081")   // 学习态单进程自环；生产态 = 开放网关独立地址
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(http))
                .build()
                .createClient(OpenCredentialApi.class);
    }
}
```

`demo/demo05/assistant/config/RcSdkConfig.java`（rc 线自己的 config：启用声明式配置绑定。生产态这一步由 agent-sdk jar 的自动装配替代——步骤 5「生产态升级」）：

```java
package demo.demo05.assistant.config;

import demo.demo05.assistant.properties.RcSdkProperties;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** rc 线 SDK 客户端装配：声明式配置绑定（生产态 = agent-sdk jar 的 @AutoConfiguration）。 */
@Configuration
@EnableConfigurationProperties(RcSdkProperties.class)   // 显式启用绑定：学习态手开，生产态 jar 自动装配自带
public class RcSdkConfig {
}
```

`src/main/resources/application-demo05.yaml` **追加**（v10 增量：rc 线声明式接入。`long-term-key` 默认空串——未配置时启动不炸，走 fail-safe 告警）：

```yaml
demo05:
  assistant:
    rc:
      sdk:
        accessor-id: rc                       # 接入方身份（对应开放网关登记的 accessorId）
        long-term-key: ${DEMO05_RC_ACCESSOR_KEY:}   # 长期密钥（换证用，非调用凭证）
        capabilities:                         # 声明使用的能力（对应能力目录 capability id）
          - id: agent.chat
          - id: recipe-qa
          - id: todo-query
```

**✅ 立即验证**（`export DEMO05_RC_ACCESSOR_KEY=rc-ltk-2026` 后重启应用——SDK 轨不走人工 curl，本步的观察出口是启动日志）：

```bash
# 启动日志中出现（成功路径——INFO 行）：
#   开放凭证已签发 accessorId=rc expiresAt=1725513600000
# 且不出现「首次凭证签发失败」。expiresAt 减当前时间 ≈ 900000 毫秒（15 分钟 TTL）
```

对照实验（fail-safe：缺密钥不炸启动）：

```bash
unset DEMO05_RC_ACCESSOR_KEY && mvn spring-boot:run -Dspring-boot.run.profiles=demo05
# 预期：应用照常启动（yaml 默认空串 + 登记跳过 + 签发失败仅 WARN），日志出现两条告警——
#   未配置 DEMO05_RC_ACCESSOR_KEY：rc 接入方未登记（SDK 轨不可用）
#   首次凭证签发失败（10 分钟后自动重试）: 接入方未登记或长期密钥错误
# 演练后重新 export 并重启，恢复成功路径。
```

失败排查：无「开放凭证已签发」且无 WARN → 装配没生效（`@Component`/`@EnableConfigurationProperties` 缺失或启动类不在 `demo.demo05` 包根）；签发一直失败但 rc 已登记 → `GATEWAY_CREDENTIAL_SECRET` 未 export（`OpenCredentialService` 构造期直接启动失败，见不到 WARN）或与 02 篇网关不一致；日志报 401 → 换证请求的长期密钥与登记值不一致（环境变量逐字核对）。

### 步骤 5：SDK 风格客户端门面——rc 线一天自助接入

**为什么（原理先行——SDK 凭什么把接入周期从两周压到一天）**：两周去哪了？人肉对接模式下，每一周都耗在"约定"上：端点地址、鉴权方式、请求体字段、事件协议、降级语义……SDK 的做法是**把约定固化成代码**：端点/身份/能力声明收敛为一份配置（`demo05.assistant.rc.sdk.*`，步骤 4），鉴权与续期收敛为一个后台组件（步骤 4 的续期器），调用收敛为一个门面类（本步 `RcOpenAgentClient`）。业务方写的每一行代码都只剩"业务"。门面把三类参数各归其位——**身份**来自配置（accessorId），**凭证**来自续期器（业务方不可见、不可错），**能力集**来自声明（每次对话都带上，网关据此做订阅校验）。业务方调用签名里只有 `(sessionId, userId, message)` 三个业务参数——这就是"SDK 体验"的字面含义。

**先答三问（SDK 风格客户端三件套）**：①它是干什么的？——助手线接入平台的"遥控器"：声明式配置 + 凭证自动续期 + 对话门面。②为什么此刻需要？——痛点是接入靠人肉对接；SDK 把"约定"固化为"代码与配置"，平台团队从对接中解放。③为什么放 assistant 包而不是 `open/` 包？——**消费方在自己包内写 HTTP 客户端**是全项目的跨包纪律（[00-需求分析与架构设计 §8]）：rc 线不 import open 包任何类，三件套全是 assistant 包自己的 `Rc` 前缀类 + 镜像 record（与 Tr/Ge/Rd 前缀平铺同一纪律）。三件套按"类名后缀定目录、非固定后缀按角色归目录"的包组织约定各就各位：门面 `RcOpenAgentClient` 以 `Client` 固定后缀落 `client/`；续期器 `RcCredentialRefresher` 是"凭证续期"角色而非编排，落 `credential/`；配置 `RcSdkProperties` 以 `Properties` 后缀落 `properties/`（Spring Boot 配置属性类的业界目录形态）。生产态它们整体搬进独立 jar `agent-sdk`（任意助手线引依赖即用——三个功能子目录随生产态整体打包，不影响部署物边界），学习态放在接入方所在包内演练全部分层——包边界已能表达"SDK 代码与业务代码是两个发布物"。

**自动装配（生产态 jar 化的机制讲解）**是压垮最后一公里的一环：业务方连"创建客户端 Bean"都不用写——引依赖即得门面。这件事在 Spring Boot 里的标准机制是**自动配置类 + 注册文件**：

- **自动配置类**：一个标注 `@AutoConfiguration` 的配置类，用 `@Bean` 方法把门面、续期器、属性类装配成 Bean。它等价于普通 `@Configuration`，只是语义上声明"我是给别的工程用的装配件"。
- **注册文件**：真正的魔法在 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`——一行一个自动配置类的全限定名。Boot 启动时由 `ImportCandidates.load` 读取这个文件加载装配（这是 Boot 2.7+ 的机制；Boot 2.6 及以前走 `spring.factories` 文件，Boot 3 起该旧机制对自动配置已失效——所以今天只写 imports 文件）。**接入方应用根本不扫描 SDK 的包**，装配照样发生：这就是"引依赖即用"的机制本质。
- **学习态不造 jar，为什么还要讲**：rc 线的 `RcSdkConfig`（`@Configuration` + `@EnableConfigurationProperties`）与生产态的 `@AutoConfiguration` 是同一件事的两种登记方式——学习态被组件扫描发现，生产态被 imports 文件发现。机制看懂了，jar 化只是"搬文件 + 加一行登记"。

入口先行——`RcAssistantController`（rc 线对外的全部 HTTP 面，业务方"全部接入代码"的另一半薄壳）。它依赖的门面 `RcOpenAgentClient` 还不存在——红着，下一步补。

`demo/demo05/assistant/controller/RcAssistantController.java`（薄壳——rc 线对外的全部 HTTP 面。只依赖本包 `service/` 门面，与 open 包零 import：拆分时这三件套 + 一个薄壳随 agent-sdk 依赖整体搬走）：

```java
package demo.demo05.assistant.controller;

import java.util.List;

import demo.demo05.assistant.client.RcOpenAgentClient;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** rc 线助手：经 SDK 风格客户端接入平台（薄壳——拆分时随 agent-sdk 依赖整体搬走）。 */
@RestController
@RequestMapping("/demo05/assistant/rc")   // 助手线统一路由前缀（/demo05/assistant/<线>）
public class RcAssistantController {

    private final RcOpenAgentClient openAgent;   // 只用本包 service——新助手线的接入形态

    public RcAssistantController(RcOpenAgentClient openAgent) {
        this.openAgent = openAgent;
    }

    /** SSE 对话端点：直接透传 SDK 的流（薄壳不加工——拆 SDK 时本类零改动）。 */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chat(@RequestBody ChatRequest req) {
        return openAgent.chat(req.sessionId(), req.userId(), req.message());
    }

    /** 目录端点：rc 侧也能自助查货架（市场"搜得到"承诺的接入方视角）。 */
    @GetMapping("/catalog")
    public Mono<List<RcOpenAgentClient.CapabilityCardView>> catalog() {
        return openAgent.catalog();
    }

    /** rc 线自己的请求契约：与 open 包契约解耦（跨包零 Java 依赖）。 */
    public record ChatRequest(String sessionId, String userId, String message) {}
}
```

**被推着补：SDK 门面**（上半主体 + 下半对话/目录/自检，两段按序抄）。

`demo/demo05/assistant/client/RcOpenAgentClient.java`（上半：门面主体——以 `Client` 固定后缀落 `client/`；续期器在 `credential/`、配置在 `properties/`，跨目录 import。SSE 流经声明式接口 `OpenGatewayApi` 返回 `Flux<ServerSentEvent<String>>` **原样透传**——delta 载荷是字符串世界，SDK 不解析也不强类型化，业务方拿到什么就给前端什么。**启动自检放在装配后而不是第一次调用时**——声明了一个目录里不存在的能力（拼错 id、能力已下线）属于配置错误，必须在启动时爆炸（fail-fast），而不是等到线上第一个请求 404——SDK 产品化的基本功）：

```java
package demo.demo05.assistant.client;

import java.time.Duration;
import java.util.List;

import demo.demo05.assistant.credential.RcCredentialRefresher;
import demo.demo05.assistant.properties.RcSdkProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** SDK 风格门面：凭证取自续期器、能力声明取自配置，业务参数之外的东西一个都不让业务方操心。 */
@Component
public class RcOpenAgentClient {

    private static final Logger LOG = LoggerFactory.getLogger(RcOpenAgentClient.class);
    private static final Duration SELF_CHECK_TIMEOUT = Duration.ofSeconds(5);

    /** 开放对话请求的镜像 record（/demo05/open/v1/agent/chat 契约——字段名对齐，不 import 对方类）。 */
    record RcChatRequest(String sessionId, String userId, String message, List<String> capabilities) {}

    /** 能力卡瘦镜像：目录校验只消费 capabilityId（Boot 默认忽略未知字段——消费方侧防腐）。 */
    public record CapabilityCardView(String capabilityId) {}

    private final RcSdkProperties props;
    private final RcCredentialRefresher refresher;
    // ★ 本步修改：原为 WebClient.create("http://localhost:8081") 内联字段——换注入的声明式接口（同包 client/ 目录，装配在 OpenGatewayClientConfig）
    private final OpenGatewayApi openApi;

    // ★ 本步修改：原双参构造器——追加声明式接口入参
    public RcOpenAgentClient(RcSdkProperties props, RcCredentialRefresher refresher, OpenGatewayApi openApi) {
        this.props = props;
        this.refresher = refresher;
        this.openApi = openApi;
    }
```

`demo/demo05/assistant/client/RcOpenAgentClient.java`（下半：对话/目录/自检。自检挂 `ApplicationReadyEvent`——此刻 open 包的目录种子已装配完成（所有 `@PostConstruct` 都已跑完），且监听器跑在启动主线程，`block` 有 5 秒上限、不碰 EventLoop；自检抛错沿 `ApplicationReadyEvent` 传播出 `run()`，应用直接退出——fail-fast）：

```java
    /** 对话：命名空间/凭证/能力声明全部由 SDK 处理，业务方只见对话流。 */
    public Flux<ServerSentEvent<String>> chat(String sessionId, String userId, String message) {
        if (refresher.current().value().isEmpty()) {
            // 签发一直失败才会走到这：错误信息指向排查方向，而不是让业务方猜
            return Flux.error(new IllegalStateException(
                    "尚无有效开放凭证（签发失败待重试）——检查接入方登记与长期密钥配置"));
        }
        // ★ 本步修改：原为 http.post().uri(...).headers(...).bodyValue(...).retrieve().bodyToFlux(...) 手写调用链——换接口方法调用
        // 走开放网关协议入口（不是内部 /demo05/chat）：合作伙伴视角的同一条路径
        return openApi.chat(
                // 每次请求读当前凭证：续期在 SDK 内部节律里，业务零感知
                "Bearer " + refresher.current().value(),
                // 能力声明由 SDK 从配置转译：业务方只给对话三要素，不拼 capabilities
                new RcChatRequest(sessionId, userId, message, declaredIds()));
    }

    /** 能力目录（市场自助：搜得到、看得到 SLA 与价格）。 */
    public Mono<List<CapabilityCardView>> catalog() {
        // ★ 本步修改：原为 http.get().uri(...).retrieve().bodyToMono(...) 手写调用链——换接口方法调用
        // 镜像 record 反序列化：接入方只见自己的类型（不 import open 包任何类）
        return openApi.catalog();
    }

    /** 启动自检（ApplicationReadyEvent 触发）：声明的能力必须全部在目录——配置错误不放过夜。 */
    @EventListener(ApplicationReadyEvent.class)
    public void validateOnboarding() {
        List<String> unknown = declaredIds().stream()
                .filter(id -> catalog()
                        .flatMapMany(Flux::fromIterable)
                        .map(RcOpenAgentClient.CapabilityCardView::capabilityId)
                        .take(SELF_CHECK_TIMEOUT)
                        .collectList()
                        // 启动主线程 block 且有界（5s 上限）：不碰 EventLoop、不无限等
                        .block(SELF_CHECK_TIMEOUT)
                        .stream()
                        .noneMatch(realId -> realId.equals(id)))
                .toList();
        if (!unknown.isEmpty()) {
            // 抛错沿 ApplicationReadyEvent 传播出 run()：应用直接退出——fail-fast，错误信息直指拼写/上架
            throw new IllegalStateException(
                    "声明的能力不在能力目录: " + unknown + "（capability id 拼写不一致或能力未上架）");
        }
        LOG.info("能力目录校验通过：{}", declaredIds());   // 观察出口：启动日志可证自检真跑过
    }

    /** 声明能力 id 列表（CapabilityRef → String 投影，chat 与自检共用）。 */
    private List<String> declaredIds() {
        return props.capabilities().stream()
                .map(RcSdkProperties.CapabilityRef::id)
                .toList();
    }
}
```

`RcOpenAgentClient` 注入的 `OpenGatewayApi` 是助手线 → 开放网关的**声明式接口**——同包 `client/` 目录（record 镜像就在隔壁 `RcOpenAgentClient` 类体内，同包直接可见）；SDK 门面的价值不变（凭证节律/能力转译/自检），HTTP 细节下沉到接口注解。

`demo/demo05/assistant/client/OpenGatewayApi.java`（绿地类）：

```java
package demo.demo05.assistant.client;

import java.util.List;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 开放网关客户端：助手线 SDK → open 包端点的声明式 HTTP 接口。
 * 学习态自环直连；生产态 base-url 走 properties 可配（装配处 @Value）。
 */
public interface OpenGatewayApi {

    /**
     * 开放对话（合作伙伴协议入口 /demo05/open/v1/agent/chat，SSE 流直通——SDK 不解析 delta）。
     * @param authorization 完整凭证头值（"Bearer xxx"，由 RcCredentialRefresher 供给）
     */
    @PostExchange("/demo05/open/v1/agent/chat")
    Flux<ServerSentEvent<String>> chat(@RequestHeader("Authorization") String authorization,
                                       @RequestBody RcOpenAgentClient.RcChatRequest request);

    /** 能力目录（市场自助：搜得到、看得到 SLA 与价格）。 */
    @GetExchange("/demo05/open/catalog")
    Mono<List<RcOpenAgentClient.CapabilityCardView>> catalog();
}
```

`demo/demo05/assistant/config/OpenGatewayClientConfig.java`（绿地类）：

```java
package demo.demo05.assistant.config;

import demo.demo05.assistant.client.OpenGatewayApi;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 开放网关客户端装配：唯一知道"开放网关在哪"的地方。
 * WebClientAdapter 响应式——chat 返回 SSE 流、catalog 挂在自检的响应式链上；
 * RC_OPEN_BASE_URL 可配：学习态零配置回退 loopback，生产态只改配置不改代码。
 */
@Configuration
public class OpenGatewayClientConfig {

    @Bean
    public OpenGatewayApi openGatewayApi(@Value("${RC_OPEN_BASE_URL:http://localhost:8081}") String baseUrl) {
        WebClient webClient = WebClient.builder()
                .baseUrl(baseUrl)   // 学习态自环 8081；生产态 = 开放网关独立地址（properties 可配）
                .build();
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(OpenGatewayApi.class);
    }
}
```

**接入时序**（rc 线视角的"一天"——此刻 SDK 栈完整，回看全景）：

```mermaid
sequenceDiagram
    participant RC as assistant 包 Rc 前缀类（接入方示意）
    participant SDK as assistant SDK 风格客户端（client/ + credential/ + properties/）
    participant OG as open 包（开放网关）
    participant TH as toolhub（注册中心）
    participant GW as gateway（凭证端点）
    participant PL as platform（ChatController）

    Note over RC,SDK: 上午：市场自助（写一份 yaml + 一个薄壳）
    RC->>SDK: 注入 RcOpenAgentClient（装配即续期器就绪）
    SDK->>OG: POST /demo05/open/credentials（长期密钥换证）
    OG->>OG: byLongTermKey 校验 → HMAC 签发
    OG-->>SDK: 开放凭证（15min TTL，此后每 10 分钟续期）
    SDK->>OG: GET /demo05/open/catalog（启动自检）
    OG-->>SDK: 目录校验通过（日志「能力目录校验通过」）
    Note over RC,PL: 下午：首条对话
    RC->>SDK: POST /demo05/assistant/rc/chat（业务方只见对话流）
    SDK->>OG: POST /demo05/open/v1/agent/chat（Bearer 开放凭证）
    OG->>TH: TOOL 型能力逐个 GET /demo05/toolhub/tools/{id}
    TH-->>OG: 存在性确认（ADR-031 判定权移交）
    OG->>GW: POST /demo05/gateway/credentials（Token Exchange）
    GW-->>OG: 内部短期凭证（assistantLine=rc）
    OG->>PL: POST /demo05/chat（Bearer 内部凭证 + 接入方前缀会话键）
    PL-->>OG: SSE 流（ns=rc 受信归因）
    OG-->>SDK: SSE 原样透传
    SDK-->>RC: SSE 原样透传
```

**生产态升级（agent-sdk 独立 jar + SPI 自动装配完整原理）**：
- **发布形态**：assistant 包 `client/`/`credential/`/`properties/` 里的三件套（`Rc` 前缀类）整体搬入独立工程 `agent-sdk`（三个功能子目录随生产态整体打包，不影响部署物边界；`RcSdkProperties`→`AgentSdkProperties`、`RcCredentialRefresher`→`AgentCredentialRefresher`、`RcOpenAgentClient`→`OpenAgentClient`），`mvn deploy` 到私有 Maven 仓库；接入方 pom 引依赖即得门面（学习态不造 jar，无需此步）：

```xml
<dependency>
    <groupId>demo</groupId>
    <artifactId>agent-sdk</artifactId>
    <version>1.0.0</version>
</dependency>
```

- **装配登记**：在 jar 内放 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，内容一行：`demo.sdk.OpenAgentAutoConfiguration`（Boot 2.7+ 机制；`spring.factories` 是 2.6 及以前的旧通道，Boot 3 起对自动配置失效，新 SDK 一律写 imports 文件）。登记后接入方的组件扫描会跳过它（`AutoConfigurationExcludeFilter` 只排除"是 `@Configuration` **且**已登记进 imports 文件"的类——Boot 4.1.0 `AutoConfigurationExcludeFilter.match()` 字节码实证），装配由 Boot 的 `ImportCandidates.load` 统一驱动——**一份代码，两种扫描行为**，这正是 `@AutoConfiguration` 与普通 `@Configuration` 的全部区别。
- **线上协议转译**：生产态 SDK 与网关隔进程，事件流从进程内 `ServerSentEvent<String>` 对象变为跨网络 SSE 文本协议。转译映射（保留知识，为写真实 SDK 时对照）：

> | 网关线上事件 | SDK 转译 | 业务方可见 |
> |---------|---------|-----------|
> | `data: {"delta":"..."}` | `ServerSentEvent<String>` 直接透传 | `Flux<ServerSentEvent<String>>` 逐条增量 |
> | `event: degraded`（降级标记在事件元数据——SSE 单事件无响应头） | 事件元数据带降级标记 | 业务方从事件元数据读取降级原因 |
> | `event: recoverable-error` | 可恢复错误事件家族 | 提示用户"重试"而非重头再来（v8 ADR-026 语义） |
> | `event: error` | 终态错误事件 | 展示错误 |

> 学习态无需转译：三段链路（rc→open→chat）全是 `Flux<ServerSentEvent<String>>` 同构透传；上表的价值在写真实 jar SDK 时——**线上协议是字符串世界，转译层是 SDK 的防腐层**。

**✅ 立即验证**（`export DEMO05_RC_ACCESSOR_KEY=rc-ltk-2026` 已就位、应用重启后——考考 SDK 的成色："一天自助接入"到底是不是吹的）：

```bash
# ① SDK 栈首条对话（rc 线的全部接入代码就是一份 yaml + 一个薄壳）
curl -N -X POST "http://localhost:8081/demo05/assistant/rc/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-rc-1","userId":"emp-42","message":"红烧肉怎么做"}'
# 预期（SSE 流，delta 内容因模型而异）：
# data:{"delta":"红烧肉"}
# data:{"delta":"先焯水去腥…"}
# recipe-qa / agent.chat 能力被使用

# ② SDK 门面的目录（业务方视角同一货架）
curl -s "http://localhost:8081/demo05/assistant/rc/catalog" \
  | python3 -c "import json,sys; print([c['capabilityId'] for c in json.load(sys.stdin)])"
# 预期输出（7 个 capabilityId 全集；顺序随哈希桶序不保证，集合一致即可）：
# ['agent.chat', 'todo-query', 'todo-create', 'book-search', 'recipe-qa', 'attraction-search', 'time-query']

# ③ 启动日志应出现：能力目录校验通过：[agent.chat, recipe-qa, todo-query]
```

fail-fast 实验（配置错误不放过夜）：

```bash
# 把 yaml 里 capability id 故意改成 rc.policy 再重启
# 预期：启动失败，错误信息「声明的能力不在能力目录: [rc.policy]」
```

缺凭证实验（可读错误，不裸栈）：

```bash
unset DEMO05_RC_ACCESSOR_KEY && mvn spring-boot:run -Dspring-boot.run.profiles=demo05
# 应用启动成功（fail-safe），探针 /demo05/assistant/rc/chat 失败，但错误体可读到
# 「尚无有效开放凭证（签发失败待重试）——检查接入方登记与长期密钥配置」——指向排查方向，而非模糊 500
# 演练后重新 export 并重启。
```

失败排查：③目录校验失败 → 声明的能力 id 不在步骤 2 目录种子（命名不一致或未上架）；①报"尚无有效开放凭证" → 续期器构造期首签失败（查 `AccessorRegistry` 登记与环境变量）；会话无记忆 → 会话键没带接入方前缀（步骤 3 `forward` 的 `accessorId + ":" + sessionId`）。

### 步骤 6：SLA 分级与市场治理面（SLA 参数 / 压力开关 / 密钥吊销）

**为什么（原理先行——SLA 是"映射"不是"隔离"）**：市场承诺了 SLA，就要回答"金/银/铜差别在哪"。ADR-032 的答案是：**SLA 翻译成三组既有机制的参数**——队列优先级（v2 网关排队）、降级顺序（v9 降档链的插入点）、预算保护（v6 配额的守卫参数）——**用治理参数实现分级，而不是用物理资源实现隔离**。金牌的 99.95% 承诺**不要求**专属集群：平台的故障大头在供应商与模型层（v8/v9 的教训），物理隔离的集群救不了供应商级故障，却让成本翻倍、金铜峰谷互补的利用率红利消失。

| SLA 档 | 可用性承诺 | 资源保障（映射到既有迭代能力） | 被降级顺序 |
|--------|-----------|------------------------------|-----------|
| 金牌 GOLD | 99.95% | 专属 tool-service 组（v4 按组部署）+ 网关优先队列 + 预算保护（v6 配额不因全局降级被抢占） | 最后 |
| 银牌 SILVER（默认） | 99.9% | 共享容量 + 常规配额 | 中间 |
| 铜牌 BRONZE | 99.5% | 尽力而为：高峰可被金牌流量抢占（网关排队降优先级）、可被切到边缘档模型（v9 降档优先打铜牌） | 最先 |

```mermaid
flowchart LR
    subgraph RES["共享资源池（金铜同池）"]
        GWQ["gateway 请求队列<br/>金牌=高优先级<br/>铜牌=可抢占"]
        TSG["toolhub 工具容量<br/>金牌组专属 / 银铜共享组"]
        BUD["Token 预算<br/>金牌保护 / 铜牌可挪用"]
    end
    subgraph POL["controlplane SLA 策略"]
        S1["队列优先级规则"]
        S2["降级链插入点<br/>(铜牌先降档)"]
        S3["预算保护线"]
    end
    G["金牌接入方"] --> GWQ
    S["银牌接入方"] --> GWQ
    B["铜牌接入方"] --> GWQ
    POL --> RES

    style G fill:#fff8e1
    style B fill:#efebe9
```

治理面端点先行——`MarketPolicyController`（SLA 巡检 + 压力开关的 HTTP 面）。它引用的 `SlaPolicy` 还不存在——红着，下一步补。

`demo/demo05/controlplane/controller/MarketPolicyController.java`（SLA 治理面：三档参数巡检 + 压力开关——"内部状态看不到"的能力在此获得接口可观察出口。与 03 篇 `PolicyAdminController` 同一路由前缀、不同子路径；学习态内网直达、不走 `/demo05/open/**` Key——policy 不持开放网关身份；生产态 = policy-service 治理 API。注意它**只依赖本包 `sla/` 目录**——不 import open 包任何类，与开放包的解耦在包边界上成立）：

```java
package demo.demo05.controlplane.controller;

import java.util.Map;

import demo.demo05.controlplane.sla.SlaPolicy;
import demo.demo05.controlplane.sla.SlaTier;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** SLA 治理面：三档参数巡检 / 容量压力开关（学习态内网直达；生产态 = policy-service 治理 API）。 */
@RestController
@RequestMapping("/demo05/controlplane/policy")
public class MarketPolicyController {

    /** 只依赖本包 sla/：与 open 包解耦在包边界成立（不 import open 类）。 */
    private final SlaPolicy slaPolicy;

    public MarketPolicyController(SlaPolicy slaPolicy) {
        this.slaPolicy = slaPolicy;
    }

    /** 三档参数巡检（运维核对 / 接入方自助查询"我买的档位享什么"）。 */
    @GetMapping("/market/sla")
    public Map<String, Object> sla(@RequestParam SlaTier tier, @RequestParam String ns) {
        // 五元组一次看全：巡检端点 = 策略参数 + 当前压力的快照（演练断言逐项对照它）
        return Map.of(
                "tier", tier,   // 原样回显档位：调用方核对服务端解析正确
                "queuePriority", slaPolicy.queuePriority(ns, tier),
                "shouldDegradeTier", slaPolicy.shouldDegradeTier(ns, tier),
                "quotaGuards", slaPolicy.quotaGuards(ns, tier),
                "capacityPressure", slaPolicy.capacityPressure());
    }

    /** 容量压力开关（生产态：订阅 v5 观测指标自动翻转——12 篇容量模型的数据源）。 */
    @PostMapping("/market/sla/pressure/{onOff}")
    public Map<String, Boolean> pressure(@PathVariable String onOff) {
        slaPolicy.setCapacityPressure("on".equals(onOff));   // on/off 路径参数：运维 curl 友好，不用构造 JSON 体
        return Map.of("capacityPressure", slaPolicy.capacityPressure());
    }
}
```

`demo/demo05/controlplane/sla/SlaTier.java`（SLA 枚举住在 controlplane 包——SLA 语义的归属地是策略层。open 包的 `CapabilityCard.defaultSla` 用字符串档名（步骤 2），跨包不 import 枚举，词表靠命名对齐——这正是"跨包只有 JSON 契约"在类型上的体现）：

```java
package demo.demo05.controlplane.sla;

/** SLA 三档（本步骤表）：枚举收在 controlplane 的 sla 角色目录——SLA 语义的归属地是策略层。 */
public enum SlaTier { GOLD, SILVER, BRONZE }
```

`demo/demo05/controlplane/sla/SlaPolicy.java`（SLA 分级的全部运行时逻辑——三个纯函数 + 一个开关。SLA 是"策略"角色而非编排，按功能目录角色细分落独立目录 `sla/`，不与既有 service/ 编排类混放；单类直写无接口）：

```java
package demo.demo05.controlplane.sla;

import java.util.Map;

import org.springframework.stereotype.Service;

/** SLA 策略：把金/银/铜翻译成队列优先级 / 降级顺序 / 预算保护三组既有参数（ADR-032）。 */
@Service
public class SlaPolicy {

    /** 网关排队优先级（越大越先出队；铜牌高峰时降为负值即可被抢占）。 */
    public int queuePriority(String ns, SlaTier tier) {
        return switch (tier) {
            case GOLD -> 100;   // 金牌最高优先：switch 是 SLA 承诺的字面表达
            case SILVER -> 50;
            // 铜牌动态：容量紧张时负优先级 = 排队末位让行（SLA 分级的核心数值）
            case BRONZE -> underCapacityPressure() ? -10 : 10;
        };
    }

    /** 降档顺序：全局容量吃紧时铜牌先降档（v9 降档链的 SLA 插入点，[10-多模型路由与成本深化.md 步骤 5]）。 */
    public boolean shouldDegradeTier(String ns, SlaTier tier) {
        return tier == SlaTier.BRONZE && underCapacityPressure();
    }

    /** 预算保护：金牌配额不被全局降级挪用（v6 配额的扩展参数，[06-多助手隔离与资源治理.md 步骤 3]）。 */
    public Map<String, String> quotaGuards(String ns, SlaTier tier) {
        return tier == SlaTier.GOLD
                ? Map.of("protected", "true")
                : Map.of();
    }

    /** 容量压力开关：单写多读的 volatile 最简正确形态（治理面写入；生产态 = 订阅 v5 观测指标自动翻转）。 */
    private volatile boolean capacityPressure = false;

    /** 压力开关写入：唯一写入口（学习态经 MarketPolicyController，生产态由压力探测器翻转）。 */
    public void setCapacityPressure(boolean on) {
        this.capacityPressure = on;
    }

    public boolean capacityPressure() {
        return capacityPressure;
    }

    /** 语义化读名：策略方法读"是否压力中"而不是裸字段（可读性缝，与 capacityPressure() 同值）。 */
    private boolean underCapacityPressure() {
        return capacityPressure;
    }
}
```

**关键点解读**：三个方法都是**纯函数 + 一个开关**：可注入、可被 12 篇的容量预算门直接复用；`capacityPressure` 用 `volatile` 裸开关——单写多读的最简正确形态，生产态它是一个订阅了观测指标的压力探测器，接口不变。

**为什么不给 `Accessor` 加 `sla` 字段**：接入方定档在生产态登记表里是一列，但本篇**没有任何运行时逻辑读它**（SLA 策略全部经治理端点按查询参数驱动，不回查登记表）——按铁律五，无消费方的字段一行都不提前写。等 12 篇容量模型真正消费"按接入方定档做预算"时，再对 `Accessor` 做增量演化。

**密钥吊销放 open 包而不是 controlplane 包**：吊销的对象是 open 包登记表里的一把钥匙——身份表的唯一持有者做吊销，治理职责跟着数据走；controlplane 包不 import open 的类，跨包注入在这里同样被禁止。这就是"每个微服务包自成一国"在治理面上的体现。

吊销端点先行——`OpenAccessAdminController`（API Key 单点吊销的 HTTP 面）。它调用的 `revokeApiKey` 还不存在——红着，下一步补。

`demo/demo05/open/controller/OpenAccessAdminController.java`（open 包治理面：API Key 单点吊销。学习态内网直达；生产态 = open-gateway 的管理端点，与业务端点分端口/分网络暴露）：

```java
package demo.demo05.open.controller;

import java.util.Map;

import demo.demo05.open.registry.AccessorRegistry;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 开放接入治理面：API Key 单点吊销（身份表的唯一持有者做吊销——治理职责跟着数据走）。 */
@RestController
@RequestMapping("/demo05/open/management")
public class OpenAccessAdminController {

    /** 登记表直握：吊销就是表操作（学习态无缓存层，摘除即生效）。 */
    private final AccessorRegistry accessors;

    public OpenAccessAdminController(AccessorRegistry accessors) {
        this.accessors = accessors;
    }

    /** 吊销 API Key：哈希表摘除即生效（学习态演练后重启应用即恢复种子登记）。 */
    @PostMapping("/accessors/{accessorId}/revoke-key")
    public Map<String, String> revoke(@PathVariable String accessorId,
                                      @RequestBody RevokeRequest req) {
        accessors.revokeApiKey(req.apiKey());   // 摘除即 401：下一次请求验证（验收口径 <1min）
        return Map.of("revoked", accessorId);
    }

    /** Key 走请求体不进 URL：URL 会进访问日志（泄露面控制）。 */
    public record RevokeRequest(String apiKey) {}
}
```

`AccessorRegistry` 增量（本步新增最后一个方法——登记表随轨道长全：API Key 轨（步骤 1）→ 长期密钥轨与身份回查（步骤 4）→ 治理吊销（本步））：

```java
    /** 吊销 API Key：哈希表摘除，下一次请求即 401（<1min 生效，验收口径）。★ 本步新增方法。 */
    public void revokeApiKey(String apiKey) {
        // 按 Key 哈希摘除：O(1) 且不遍历整表（不暴露"哪把 Key 属于谁"）
        accessorIdByApiKeyHash.remove(sha256(apiKey));
    }
```

**✅ 立即验证**（应用带新 Bean 重启后。验验金/银/铜到底是承诺还是口号——注入压力，看铜牌先降、金牌纹丝不动）：

```bash
# ① 巡检三档参数（金/银/铜各一次——注意 GOLD 与 BRONZE 的差异位）
curl -s "http://localhost:8081/demo05/controlplane/policy/market/sla?tier=GOLD&ns=general"
# 预期输出：{"tier":"GOLD","queuePriority":100,"shouldDegradeTier":false,"quotaGuards":{"protected":"true"},"capacityPressure":false}
curl -s "http://localhost:8081/demo05/controlplane/policy/market/sla?tier=SILVER&ns=general"
# 预期输出：{"tier":"SILVER","queuePriority":50,"shouldDegradeTier":false,"quotaGuards":{},"capacityPressure":false}
curl -s "http://localhost:8081/demo05/controlplane/policy/market/sla?tier=BRONZE&ns=general"
# 预期输出：{"tier":"BRONZE","queuePriority":10,"shouldDegradeTier":false,"quotaGuards":{},"capacityPressure":false}

# ② 注入容量压力 → 铜牌先降档，金牌纹丝不动（SLA 分级的核心断言）
curl -s -X POST "http://localhost:8081/demo05/controlplane/policy/market/sla/pressure/on"
# 预期输出：{"capacityPressure":true}
curl -s "http://localhost:8081/demo05/controlplane/policy/market/sla?tier=BRONZE&ns=general" | python3 -c "import json,sys; d=json.load(sys.stdin); print(d['queuePriority'], d['shouldDegradeTier'])"
# 预期输出：-10 True（铜牌降为负优先级、进入降档链）
curl -s "http://localhost:8081/demo05/controlplane/policy/market/sla?tier=GOLD&ns=general" | python3 -c "import json,sys; d=json.load(sys.stdin); print(d['queuePriority'], d['shouldDegradeTier'], d['quotaGuards'])"
# 预期输出：100 False {'protected': 'true'}（金牌零降档 + 预算保护）

# ③ 解除压力
curl -s -X POST "http://localhost:8081/demo05/controlplane/policy/market/sla/pressure/off"
# 预期输出：{"capacityPressure":false}

# ④ API Key 单点吊销演练（泄露响应）
curl -s -X POST "http://localhost:8081/demo05/open/management/accessors/partner-x/revoke-key" \
  -H "Content-Type: application/json" -d "{\"apiKey\":\"${DEMO05_PARTNER_API_KEY}\"}"
# 预期输出：{"revoked":"partner-x"}
curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8081/demo05/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}"
# 预期输出：401（哈希表摘除即生效——远快于"1 分钟内"的验收口径）
# 演练后重启应用即恢复种子登记（config 种子重新注册）。
```

失败排查：②金/银档也翻转 → `shouldDegradeTier`/`queuePriority` 的 switch 分支写反（金牌分支不得读压力开关）；④吊销后仍 200 → 摘除未生效或存在未失效缓存（学习态直查登记表无缓存，生产态注意密钥表的本地缓存 TTL）；吊销 Key 却想同时封 SDK 轨 → 双钥匙语义如此：`revokeApiKey` 只摘 API Key 哈希表，长期密钥轨的吊销是登记表整行摘除（生产态由 policy-service 密钥表下发生效）——两把钥匙、两条吊销路径。

### 步骤 7：计费计量与评分闭环（市场运营的双引擎）

**为什么（原理先行——计费为什么是"视图"而不是"系统"，ADR-034）**：计量（每次调用记了多少 Token、哪个 ns、哪条能力）在 v2/v6 已经逐笔落账；计费只是**计量 × 价格线的一次聚合投影**。另建计费系统 = 第二套口径，月末对账必然对不上（v6 三方对账纪律的直接推论）。价格线维护在能力卡上（`CapabilityCard.pricing`，步骤 2 已上架），价格调整 = 改卡片元数据，不碰计量链路。开放链路的归因闭环：rc 经开放网关的调用被交换成 `assistantLine=rc` 的内部凭证 → [06-多助手隔离与资源治理.md 步骤 2] 的受信链路注入 `ns=rc` → 计量 tag `assistant_line=rc`——**开放调用在既有计量体系里不留盲区**。

| 运营能力 | 数据来源（复用） | 产出 |
|---------|----------------|------|
| 计费 | v2/v6 的 `gen_ai.client.token.usage` 按 ns×能力聚合 × 能力卡价格线（学习态：`curl /actuator/metrics/...` 取数，[05-全链路可观测.md 步骤 5/6]；生产态：Prometheus 聚合月度批处理） | 月度内部转账单（助手线预算 ↔ 平台收入） |
| 配额 | v6 配额服务（学习态进程内原子扣减；生产态 Redis Lua，见 [06-多助手隔离与资源治理.md §5 生产态升级]）按 SLA 档分级：金牌预扣保护、铜牌共享池 | 超限行为：金牌告警+人工、铜牌自动降档（v9） |
| 评分 | v5 观测（错误率/P99）+ 调用方点赞点踩反馈（`feedback` 透传链，本步打通） | 能力健康分 → 反哺注册中心健康位（v4 的 deprecating 决策有了数据依据） |

**评分闭环的意义**：v4 下线一个工具靠"人工拍板 + 7 天宽限"；有了评分，连续 30 天满意度 < 3.0 且调用量衰减 > 50% 的能力自动进入 `DEPRECATING` 候选清单——**市场淘汰机制替代委员会评审**。学习态下这条规则演练为：用调用方点踩接口压低满意度 + 观察 `refreshStats` 注入的劣化统计（errorRate/trend30d 维度生产态由观测聚合供给）；生产态由定时任务按观测数据自动判定（判定函数与学习态同一份）。

本步把评分链路从头到尾接通（四处增量演化——每处都是既有类加一个方法）：

沿调用链开写——rc 轨端点 → SDK 门面 → 网关端点 → 目录回写，四级依次补齐（每级都引用下一级还不存在的方法，红着往下走）。

两个 HTTP 出口（评分本就是"调用方"的反馈——两轨都该能打分）：

`RcAssistantController` **类内追加**（rc 轨 HTTP 面；import 补 `org.springframework.web.bind.annotation.PostMapping/RequestBody` 已有、无新增）：

```java
    /** rc 轨评分透传端点。★ 本步新增方法与 record。 */
    @PostMapping("/feedback")
    public Mono<Void> feedback(@RequestBody FeedbackRequest req) {
        return openAgent.feedback(req.capabilityId(), req.upvote());   // 透传门面：薄壳不加工
    }

    public record FeedbackRequest(String capabilityId, boolean upvote) {}
```

`RcOpenAgentClient` **类内追加**（SDK 轨打分入口——业务方的点赞点踩透传给开放网关；无新增 import——`toBodilessEntity()` 的返回类型不经简单名出现，无需 import `ResponseEntity`）：

```java
    /** 能力评价（点赞/点踩透传——市场评分闭环的数据源之一）。★ 本步新增方法与 record。 */
    public Mono<Void> feedback(String capabilityId, boolean upvote) {
        return http.post().uri("/demo05/open/v1/feedback")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new RcFeedbackRequest(capabilityId, upvote))
                .retrieve()
                .toBodilessEntity()
                .then();   // 只关心送达不关心响应体：打分是火后不管
    }

    /** 评价请求的镜像 record（/demo05/open/v1/feedback 契约）。 */
    record RcFeedbackRequest(String capabilityId, boolean upvote) {}
```

`OpenGatewayController` **类内追加**（HTTP 轨打分入口；import 补 `org.springframework.web.bind.annotation.PostMapping` 已有、无新增）：

```java
    /** 能力评价（HTTP 轨点赞/点踩透传——市场评分闭环的数据源之一）。★ 本步新增方法与 record。 */
    @PostMapping("/v1/feedback")
    public Mono<Void> feedback(@RequestBody FeedbackRequest req) {
        // fromRunnable 适配同步副作用：包成 Mono（订阅才执行，链路里可组合）
        return Mono.fromRunnable(() -> directory.recordFeedback(req.capabilityId(), req.upvote()));
    }

    public record FeedbackRequest(String capabilityId, boolean upvote) {}
```

`CapabilityDirectory` 增量（评分回写——消费者是网关执行体与两轨 HTTP 端点。**满意度滚动均值**是本篇目录里唯一新增的有状态物；字段加在 `stats` 之后）：

```java
    // ★ 本步新增字段（stats 之后）：满意度滚动均值表——本篇目录里唯一新增的有状态物
    private final Map<String, Double> satisfaction = new ConcurrentHashMap<>();
    private static final double FEEDBACK_ALPHA = 0.1;   // 指数滑动：新评分权重 0.1

    /** 评价回写（feedback 透传）：点赞/点踩滚动进健康分，返回更新后的卡片。★ 本步新增方法。 */
    public CapabilityCard recordFeedback(String capabilityId, boolean upvote) {
        CardMeta meta = metas.get(capabilityId);
        if (meta == null) {
            throw new IllegalArgumentException("能力不在目录: " + capabilityId);
        }
        // compute 原子滑动：无历史评分以 DEFAULT_SATISFACTION 为基线——首次点踩 = 4.2×0.9 + 1.0×0.1 ≈ 3.88，单条评价打不穿历史
        satisfaction.compute(capabilityId, (id, previous) ->
                (previous == null ? DEFAULT_SATISFACTION : previous) * (1 - FEEDBACK_ALPHA)
                        + (upvote ? 5.0 : 1.0) * FEEDBACK_ALPHA);
        return toCard(capabilityId, meta);
    }
```

同时 `toCard` 方法**整方法替换为**（满意度从固定默认值改为"评分表优先、默认值兜底"——本步之前的卡片渲染行为不变）：

```java
    private CapabilityCard toCard(String capabilityId, CardMeta meta) {   // ★ 本步修改：原满意度恒为 DEFAULT_SATISFACTION（步骤 2 版）——现评分表优先、默认值兜底
        MarketStats s = stats.getOrDefault(capabilityId, new MarketStats(0.0, 0.0));
        double sat = satisfaction.getOrDefault(capabilityId, DEFAULT_SATISFACTION);   // ★ 本步新增：评分表查得的当期满意度（原恒用默认值，无此行）
        return new CapabilityCard(capabilityId, meta.type(), meta.servedBy(), meta.description(),
                meta.documentationUrl(), meta.defaultSla(), meta.pricing(),
                new CapabilityCard.HealthScore(sat, s.errorRate(), s.trend30d()));   // ★ 本步修改：原 HealthScore(DEFAULT_SATISFACTION, ...)——满意度换成查得的 sat
    }
```

**关键点解读**：`compute` + 指数滑动（新评分权重 0.1）让评分对近期反馈更敏感又不会被单条评价打穿——4.2 分的卡片一次点踩只跌到约 3.88，连续点踩才逼近 1.0。满意度维度是本类唯一计算的分数；errorRate/trend30d 仍是观测输入（步骤 2 的纪律不变）。

**能力生命周期**（市场视角——评分是生命周期的判决输入）：

```mermaid
stateDiagram-v2
    [*] --> registered : 能力注册（v4 机制）
    registered --> trial : 目录试运行（仅金牌试用）
    trial --> ga : 评分达标（错误率 < 1%）
    trial --> registered : 评分不达标退回
    ga --> deprecating : 评分 30 天低于淘汰线
    deprecating --> ga : 改进后评分回升
    deprecating --> retired : 7 天宽限期满（v4 ADR-013）
    retired --> [*]
```

> 「市场机制只是"有人来用"的一半：Golden Path、采纳度量与平台团队运营模式 → [附录 07-架构决策方法论/01-平台工程与组织采纳 §2-§4]」

**✅ 立即验证**（评分闭环 + 计费对账，两条 curl 链——先压评分看滑落，再跑流量对账本）：

```bash
# ① 评分闭环：rc 轨对 recipe-qa 点踩 → 目录健康分滑落
curl -s -X POST "http://localhost:8081/demo05/assistant/rc/feedback" \
  -H "Content-Type: application/json" \
  -d '{"capabilityId":"recipe-qa","upvote":false}' -o /dev/null -w "%{http_code}\n"
# 预期输出：200
curl -s "http://localhost:8081/demo05/open/catalog" -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" \
  | python3 -c "import json,sys; card=[c for c in json.load(sys.stdin) if c['capabilityId']=='recipe-qa'][0]; print(card['score']['satisfaction'])"
# 预期输出：3.8800000000000003（4.2×0.9 + 1.0×0.1 ≈ 3.88——指数滑动生效）

# ② HTTP 轨也能打分（partner 对 agent.chat 点赞）
curl -s -X POST "http://localhost:8081/demo05/open/v1/feedback" \
  -H "X-Api-Key: ${DEMO05_PARTNER_API_KEY}" -H "Content-Type: application/json" \
  -d '{"capabilityId":"agent.chat","upvote":true}' -o /dev/null -w "%{http_code}\n"
# 预期输出：200
# agent.chat 满意度：4.2×0.9 + 5.0×0.1 = 4.28

# ③ 计费对账（ADR-034：计量 × 价格线的聚合投影——先产生一笔真实用量，再看账本）
curl -s -N -X POST "http://localhost:8081/demo05/assistant/rc/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-bill","userId":"emp-42","message":"宫保鸡丁怎么做"}' > /dev/null
curl -s "http://localhost:8081/actuator/metrics/gen_ai.client.token.usage?tag=assistant_line:rc"
# 预期输出（字段结构同源 [05-全链路可观测.md 步骤 5/6] 的实测形态——description/baseUnit 为 null、测量项 COUNT/TOTAL 两项）：
# {"name":"gen_ai.client.token.usage","description":null,"baseUnit":null,"measurements":[{"statistic":"COUNT","value":2.0},{"statistic":"TOTAL","value":N}],"availableTags":[{"tag":"model","values":["deepseek-chat"]},{"tag":"gen_ai.token.type","values":["input","output"]}]}
# COUNT=2.0：一次对话记两笔（gen_ai.token.type=input/output 各一笔）；TOTAL=N 为本次对话 token 总量（动态值，随对话长度而异）；model 标签值 = rc 流量实际路由到的模型（单供应商基线为 deepseek-chat，按 10 篇路由引向别家则随之变化）；被 ?tag= 钉死的 assistant_line 不再列入 availableTags（该字段只列可继续下钻的标签）
# COUNT/TOTAL 出现增量 = rc 线（ns=rc，经开放凭证交换归因）的调用已按线落账——月度转账单 = 该计数 × agent.chat 价格线（千次调用 8.0）
```

失败排查：①satisfaction 仍 4.2 → `recordFeedback` 没接到（透传链四处增量漏一处：目录实现→网关端点→SDK 门面→rc 端点，逐段 curl 定位）；点踩报 500「能力不在目录」→ capabilityId 与步骤 2 种子不一致（逐字核对）；③metrics 无 assistant_line:rc 标签 → 凭证交换的 `assistantLine` 不是 `mappedLine`（回查步骤 3 `issueInternalCredential`——计量 tag 源自凭证链注入的受信 ns）；对账差异大 → 价格线或档位映射错（回查步骤 2 种子与 [05-全链路可观测.md 步骤 5/6] 指标口径）。


## 4. 全篇回归验证（v10 端到端）

> 分主题验证已内联到各步骤（鉴权→步骤 1/3、目录→步骤 2、凭证→步骤 4、SDK→步骤 5、SLA/吊销→步骤 6、计费/评分→步骤 7）。本节只做市场运营级回归。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 计费对账（月度演练） | `/actuator/metrics/gen_ai.client.token.usage` 按 assistant_line 聚合 × 能力卡价格线逐笔核对（学习态脚本形态：对每条线 curl 取数 × 步骤 2 种子价格线），差异 < 0.5%（与 v6 三方对账同一口径纪律） |
| 2 | rc 线试点全流程计时 | 申请到首条对话 ≤ 1 个工作日（本机演练：写 yaml 配置 + 重启 + `/demo05/assistant/rc/chat` 打通，对照原两周人肉对接） |
| 3 | 目录巡检 | `GET /demo05/open/catalog` 全部能力 100% 有能力卡（文档/SLA/价格/评分四要素非空——步骤 2 的 python 巡检命令复用，输出 `7 True`） |
| 4 | 评分闭环演练 | 对 `recipe-qa` 连续 `POST /demo05/assistant/rc/feedback` 点踩（约 5 次后满意度跌破 3.0：4.2→3.88→3.59→3.33→3.10→2.89）→ 结合 `refreshStats` 注入的劣化统计（trend30d 为负）满足 DEPRECATING 候选判定条件（步骤 7 生命周期图 `ga → deprecating` 迁移；判定函数生产态由定时任务按观测数据驱动，与学习态同一份） |
| 5 | 存在性判定权移交 | 下线 toolhub 里某 TOOL 型工具（`retired`）后，`GET /demo05/open/catalog` 不再出现该卡（ADR-031：注册中心说无，市场就不可见——步骤 2 `contains` 的运行期证明） |

失败排查：对账差异大 → 价格线或档位映射错（回查步骤 7 计费视图与步骤 2 目录种子）；接入超时 → 目录校验/凭证签发链路卡点定位（步骤 4/5 的日志与 fail-fast 实验）；巡检缺卡 → 步骤 2 `contains` 判定（工具未注册）。

**人工核对清单**（依赖规则等纯静态纪律——验收前过一遍，违反任意一条即回改；学习态不引入 ArchUnit，那属于构建期单测，不属于接口验证）：

- [ ] `assistant` 包（含 Rc 前缀类）不 import `open/*` 任何类——SDK 三件套是 assistant 自己的 HTTP 客户端（门面在 client/、配置在 properties/、续期器在 credential/）+ 本包镜像 record（"自助接入"的依赖证据，与 01 篇步骤 9 依赖核对清单口径一致）
- [ ] `assistant/*` 内没有任何类 import 另一个 `assistant/*` 的类
- [ ] `open/*` 不 import `toolhub` / `gateway` / `platform` / `controlplane` / `assistant` 任何类——存在性判定、凭证交换、会话透传全部 HTTP + 镜像 record
- [ ] `controlplane` 包本篇新增三件（SlaTier/SlaPolicy/MarketPolicyController）不 import `open/*`（SLA 与开放包只共享档名词表，不共享类型）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有端点带 `/demo05` 前缀
- [ ] 代码零手写 JSON 字符串：跨包线格式全部由 record + Jackson 序列化/反序列化产出（curl 命令里的 JSON 字面量不受此限）

## 5. 验收对照

| 验收项 | 目标 | 实测口径 |
|--------|------|---------|
| 自助接入 | 新助手线从申请到首条对话 ≤ 1 个工作日 | rc 线试点实测（§4 步骤 2；原两周） |
| 能力目录 | 全部能力 100% 有能力卡（文档/SLA/价格/评分） | 目录巡检（步骤 2 + §4 步骤 3） |
| SLA 分级可验证 | 容量压力注入下金牌零降级、铜牌先降 | 步骤 6 curl ②（-10/True vs 100/False/protected） |
| 开放鉴权 | API Key 泄露可单点吊销（哈希表摘除 < 1min 生效） | 吊销演练（步骤 6 curl ④——实测即时生效） |
| 内部头防伪造 | 外部伪造 X-Agent-Ns 100% 被剥除 | 步骤 1 验证④ + 步骤 3 探针③ |
| 订阅边界 | 未订阅能力 100% 被 403 拒绝 | 步骤 3 探针④ |
| 凭证轨隔离 | 无凭证/过期凭证打开放端点 100% 401 | 步骤 1 四连 + 步骤 4 缺凭证实验 |
| 计费对账 | 转账单与计量聚合差异 < 0.5% | 月度批处理对账（§4 步骤 1） |
| 评分闭环 | 淘汰候选清单月更；deprecating 决策引用评分数据 | 步骤 7 点踩滑落演练 + §4 步骤 4（市场看板为生产态） |
| 判定权移交 | 注册中心下线工具 → 市场自动消失该卡 | §4 步骤 5 |

### 5.1 本节核对（验收对照）

- 每项验收的"实测口径"均可由本篇步骤或 §4 回归直接执行（自助接入→步骤 5、SLA→步骤 6、鉴权/防伪造/订阅/凭证→步骤 1/3/4、对账/评分→步骤 7/§4），无仅有目标无口径的条目。

## 6. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-031 | 能力市场复用 toolhub 注册中心（不另建市场服务） | 目录的本质就是注册中心的消费者视图；两个"真相源"必然漂移。**学习态落点**：复用不是数据同步，是判定权移交——`CapabilityDirectory.contains()` 对 TOOL 型能力直接 HTTP 查 `GET /demo05/toolhub/tools/{id}`（步骤 2），注册中心下线工具市场即消失（§4 步骤 5） |
| ADR-032 | SLA 用资源映射（优先级/降级顺序/预算保护）不用物理隔离 | 金铜同池提高利用率；隔离集群成本翻倍且金牌也救不了供应商级故障。**落点**：`SlaPolicy` 三组参数 + 治理面巡检（步骤 6） |
| ADR-033 | 开放鉴权 API Key（手写 WebFilter）先行、OAuth 二期 | 内部主场景 Key 够用；OAuth 引入 spring-security 全套过滤器链，等外部接入量证明必要性再付复杂度。**学习态备注**：SDK 轨开放凭证与 v2 凭证链**同密钥同格式同 TTL**（`GATEWAY_CREDENTIAL_SECRET` / `accessorId.expiry.signature` / 15 分钟），跨包零 Java 依赖下不 import 网关类、open 包自包含最小实现；内部归因走 HTTP 凭证交换（步骤 3，Token Exchange 形态）；OAuth 依赖本地仓库未下载，按铁律 0 只给概念骨架（步骤 3） |
| ADR-034 | 计费复用 v2/v6 计量口径，只加价格线 | 计费是计量的视图变换；另建计费系统 = 两套口径必然对不上账。**学习态备注**：计量源 = Actuator 指标端点（[05-全链路可观测.md 步骤 5/6]），开放调用经凭证交换落入既有 ns 归因、零盲区，生产态换 Prometheus 聚合，口径不变（步骤 7） |

### 6.1 本节核对（ADR）

- 四条 ADR 可回指落点：ADR-031→步骤 2 目录复用 + §4 步骤 5、ADR-032→步骤 6 SLA 映射、ADR-033→步骤 1/3/4 双轨取舍（OAuth 二期已按铁律 0 标注未实证依赖）、ADR-034→步骤 7 计费视图。
- 学习态备注与 [00-需求分析与架构设计 §3.1] 的映射规则口径一致：决策内核不因学习态降级而改变。

## 7. v10 的痛点（驱动下一迭代）

市场开放后接入方数量翻倍，两件事同时暴露：① v8 的容灾演练是**季度手工剧本**，接入方越多"演练覆盖不过来"，且监管要求常态化证据链；② 新接入方没有容量意识，营销线一次活动把共享容量打满，银牌全线受影响——**扩容靠拍脑袋，且扩容不看预算**（步骤 6 的 `capacityPressure` 开关此刻还靠人工翻转，12 篇给它真实数据源与容量模型）。→ [12-混沌工程与容量治理.md](12-混沌工程与容量治理.md)

### 7.1 本节核对（v10 痛点衔接）

- 痛点与本篇一致：v10 只解决"商品化接入"（鉴权/目录/SLA/计费），演练仍是 v8 的季度手工剧本、扩容无容量模型；常态化演练与容量治理由 12 篇承接，SLA 的容量压力开关（步骤 6 `capacityPressure`）将由 12 篇的容量模型供给真实数据源。


## 变更史

- 2026-10-03 新增 §1.1「本篇接口与数据流转全景」（全景双图规范推广）：① **图①接口时序图**（3073×1393）——七阶段：装配 / 逛市场（catalog）/ 换开放凭证 / 三方调用（过滤器鉴权 → 换内部凭证 → 转发内部对话入口）/ 反馈 / 管理面吊销 / SLA 分级。② **图②数据流转因果图**（2529×1256，比例 2.01）——14 节点四层：open 包（`ApiKeyAuthWebFilter`/`OpenGatewayController`/`OpenCapabilityService`/`CapabilityDirectory`/`AccessorRegistry`/`OpenCredentialService`/`OpenAccessAdminController`）+ assistant/rc 示例 SDK（`RcAssistantController`/`RcCredentialRefresher`/`RcOpenAgentClient`）+ 内部三客户端（`GatewayCredentialClient`/`PlatformChatClient`/`ToolhubProbeClient`）+ controlplane SLA（`MarketPolicyController`/`SlaPolicy`）；`OAC ~~~ AR` + ⑦ 标签精简消掉 90×45 的相碰（**在 textContent 路径下复验**）。③ 新增**八组端点速查表**（市场目录 / 开放对话 / 反馈 / 开放凭证 / 吊销 / 接入方示例线 / SLA / 内部三客户端）。④ 读法段点明三处设计取舍：open 是唯一对三方暴露的一层（靠路径空间而非约定）、一次调用换两次凭证（外部与内部信任域分离）、转发而非直连（内部治理必须在同一链路生效）。签名逐条回本文代码块核对（`CapabilityCard`/`CapabilityType`/`Accessor`/`OpenCredential` 等）。结构自检 + mermaid 审计双 0。

- 2026-10-02 案例素材本土化 + 货架与真实工具集对齐（用户指令「检查并修改案例与 mock 数据，使用中国特色案例」）：① **能力卡修正**——`attraction-search` 描述由"只读 SQL 查询（attraction 工具组）"改为"热门景点查询（个人景点库）"（定价注释同步改写，挂 ADR-014 重 IO 依据）；② **已删工具下架**——货架上的 `schema-describe`（04 篇步骤 5 已裁定「SQL/schema-describe 故事不回归」，权限种子与注册目录均已移除）替换为真实存在的 `time-query` 卡（TOOL 型、servedBy=general、1.0 千次轻量档），**7 张卡总数不变**（所有计数引用与巡检预期 `7 True` 无需改动）；同步步骤 2 导语工具组枚举（补 time-tools）、目录预期 JSON 两行、SDK 门面目录 capabilityId 全集；③ **rc 线（菜谱 bot）话术归位**——"查一下员工差旅政策"/"查员工政策"/"用一句话说明销售额口径"→"红烧肉怎么做"/"宫保鸡丁怎么做"，SSE 预期 delta 同步。技术层零回退：其余卡片、价格、SLA、评分与全部验证命令原样。
- 2026-10-02 图表增强批次（用户指令「看图为主」）：步骤 3 补双轨汇合图（API Key 轨/SDK 凭证轨→同一开放端点→内部能力）。叙述与代码零变更，纯增图。
- 2026-10-01 跨包通信 @HttpExchange 化（2026-10-01 用户裁定，API 经 javap 实证 spring-web 7.0.8）：open 包新增三声明式接口 `ToolhubProbeClient`/`GatewayCredentialClient`/`PlatformChatClient`（镜像 record 随接口迁入）+ 集中装配 `config/OpenClientConfig`；`CapabilityDirectory`/`OpenCapabilityService` 手写 WebClient 全部删除改注客户端（★）。assistant 包新增 `OpenGatewayApi`/`OpenCredentialApi` 两接口 + 两装配 Config（同步换证走 RestClientAdapter）；`RcOpenAgentClient`/`RcCredentialRefresher` 手写 WebClient/RestClient 删除改注接口（★）。§2 目录树补 10 文件行、篇头口径与 §2.1 核对同步。curl/预期输出/验证零变更。
- 2026-10-01 步骤内特性驱动重排（铁律六之二整改，2026-10-01 用户裁定"步骤内也要入口先行"；本篇为全项目契约先行最重灾篇，七步全排）：每步反转为"入口 HTTP 面先行 → 被编译器推着补依赖"（1：Filter→Accessor→Registry→Config；2：Catalog 端点→CapabilityCard→Directory→Config；3：chat 端点整类替换→OpenCapabilityService 三段；4：换证端点→签发器→Registry 增量→Filter 双轨替换→rc 三件套（顺序不变）；5：RcAssistantController→门面两段；6：MarketPolicyController→SlaTier/SlaPolicy、AdminController→revokeApiKey；7：Assistant→Client→Gateway→Directory 沿调用链四级），每处补"缺什么下一步补什么"衔接句；Registry 增量导语"先于 OpenCredentialService 给出"随新顺序改写。技术层零回退：全部代码块/★标注/curl/预期输出/图逐字节不变，双自检 0 发现
- 2026-10-01 行文整改（治理术语去泄漏+诙谐化）：叙述层增量，代码块/图零变更