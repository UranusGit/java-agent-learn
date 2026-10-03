# 项目 05：对话机器人平台 — 03-Control Plane 建设

> **定位**：本项目的架构制高点——把散落在三处的配置/提示词/策略收进**控制面**（`controlplane/` 包，Prompt/Policy/Config 三组域前缀类平铺），实现版本化、审批化、集中治理。[教程 04-企业级架构主干/00-管控分离架构] 的完整落地。本篇遵循全项目「学习态」约定（[00-需求分析与架构设计 §3.1]）：生产态中控制面是**三个独立微服务**（prompt-service / policy-service / config-service），本篇把它们落为**单应用内的一个 controlplane 包（三域类名前缀平铺）**——服务边界 = 域前缀 + **HTTP 契约**（数据面只调控制面 controller 暴露的端点，`localhost:8081` 自环；包间零 Java 依赖），端口仍为全局唯一的 8081。**所有代码完整可手写（一行不省略）**。
>
> **本篇组织 = 步骤流**：9 个步骤，按"每步一个可验证的最小闭环"推进——先让数据面用上控制面的提示词（步骤 1），再逐层长出版本化、状态机、审批全流程、实验登记（步骤 2-5），最后铺开 policy / config 两个域并以故障演练收口（步骤 6-9）。每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文）。**所有类只在被使用的步骤出现**（零提前），后续需要时对已有类做**增量演化**（演化点显式标注"本步新增了什么"，一律整方法/整类替换）。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/00-管控分离架构 全篇]、[附录 06-企业级架构模式/00-ControlPlane设计模式]、[教程 04-企业级架构主干/09-灰度发布与版本管理 §Prompt 版本控制]、[00-需求分析与架构设计 §3.1]」


## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 所有 Prompt 变更走审批+版本记录；配置变更 1 分钟内生效（Pull 通道）；策略变更即时生效（Push 通道）；策略与配置的变更有完整审计日志 |
| **影响了哪些模块** | 新增 `demo.demo05.controlplane` 包（prompt / policy / config 三个域）；`platform` 包的提示词与配置改为控制面拉取；`gateway` 的路由表改为 policy 下发 |
| **架构如何演进** | 数据面组件从"自治"转为"受控"：`Push+Pull 双通道`；控制面成为新的高可用责任对象 |
| **上一版痛点是什么** | 配置三处漂移、Prompt 无版本无回滚、变更全量即时生效、策略散落 |

| v2 痛点 | 本次迭代对策 | 兑现步骤 |
|---------|-------------|---------|
| 配置三处漂移 | 统一收敛到 config 模块，单一真相源 | 步骤 8 |
| Prompt 无版本、无回滚 | prompt 模块：版本化存储、审批流、一键回滚 | 步骤 2-4 |
| 变更全量即时生效 | 配置下发带版本号，支持灰度分批（完整灰度在迭代七深化） | 步骤 5 |
| 策略散落（路由表在网关内存） | policy 模块集中策略，网关只执行 | 步骤 6-7 |

**这是管控分离的分水岭**——数据面从自治转受控：以前每条助手线自己揣着提示词和路由表、想改就改，现在"改主意"的权力上交控制面。但权力上交不等于生死上交——控制面故障不得传染数据面（Pull 兜底 + 本地缓存续命，步骤 9 演练时我们会亲手"拔线"验证）。

学习态下"拆三个服务"先落为"包内分三域"（ADR-008）：**变更频率与故障域的差异先用域前缀与目录组织表达**，物理拆分推迟到生产态（见 §6.3）——这正是 ADR-001"边界先在单体内验证"在控制面上的应用。

### 1.1 本篇接口与数据流转全景（动手前先扫一眼）

本节几组图回答动手前你最想先知道的几件事：**控制面对外开了哪些口子**（图 ① 接口时序）、**数据在控制面与数据面之间怎么流转**（图 ② 数据流转因果）、**一条 curl 从 controller 进去、一个个方法进去什么出来什么、哪些代码要你自己写**（图 ③ 全流程数据图）。本篇是"管控分离"的分水岭，三张图看完，"权力上交、生死不上交"这句话就有了坐标。

**图 ① 接口时序图**——管理动作与下发通道各走哪条线：

```mermaid
sequenceDiagram
    autonumber
    actor O as 运营
    participant PC as 控制面 REST
    participant PS as 控制面 Service+Store
    participant PR as PromptResolver
    participant SR as PolicyRouteRefreshService
    participant CR as ConfigResolver
    participant CS as ChatService
    participant MR as ModelRouter

    Note over O,MR: 阶段 ① 启动装配：数据面三个解析/订阅组件就位（一次性）
    O->>PC: 阶段 ② 改提示词 POST /prompts/{promptId}/draft
    PC->>PS: submitDraft(promptId, content, actor)
    PS-->>PC: PromptVersion(versionId, versionNo, status=DRAFT)
    PC-->>O: 草稿版本
    O->>PC: POST /prompts/versions/{versionId}/publish
    PC->>PS: publish(versionId, actor)（状态机 + 审计）
    PS-->>PC: PromptVersion(status=PUBLISHED)
    PC-->>O: 已发布版本
    Note over PR,PC: Pull 通道① —— @Scheduled 每 30s GET /prompts/published（自环 HTTP）
    PC-->>PR: 已发布全量（promptId / content / versionNo）
    PR->>PR: 版本号比对，变了才替换本地缓存
    O->>PC: 阶段 ③ 改路由 PUT /policies/routes
    PC->>PS: updateRoutes(assistantLine, route, actor)（版本 +1）
    PS-->>PC: PolicyUpdate(version, routes)
    Note over SR,PC: Push 通道② —— 启动即订阅 GET /policies/stream（SSE）
    PC-->>SR: SSE 推送 PolicyUpdate（毫秒级）
    SR->>SR: 版本单调校验后 apply
    SR->>MR: applyRoutes()（替换路由表）
    Note over CR,PC: Pull 通道③ —— @Scheduled 每 30s GET /configs（全量快照）
    PC-->>CR: 配置全量（key / value / version）
    O->>PC: 阶段 ④ 审批 / 回滚 / 审计
    PC->>PS: submitForReview / reject / rollback / auditTrail
    PS-->>PC: 版本状态变迁记录
    PC-->>O: GET /prompts/audit 审计轨迹
    CS->>PR: 阶段 ⑤ 对话时 resolve(assistantLine, name)
    PR-->>CS: 人设文案（未命中 → 本地文件兜底）
    Note over PC,PS: 阶段 ⑥ 失联演练：控制面整体不可用时数据面仍用最后已知配置
```

四段读法：

- **阶段 ② ④ 是管理面的全部动作**：草稿 → 发布（或提交评审 → 驳回 → 回滚），每一步都落审计。注意它们**只有运营会调**——数据面代码里永远看不到这些 URL（§2.2 的"管控分离先在 URL 空间上成立"）。
- **三条下发通道是本篇的主链，机制各不同**：`Pull ①`（提示词，30s 轮询 + 版本号比对，允许秒级滞后）、`Push ②`（策略，SSE 订阅，毫秒级）、`Pull ③`（配置，同提示词但更简单）。步骤 1/2 建第一条、步骤 6/7 建第二条、步骤 8 建第三条——**为什么策略不能也用轮询**：安全与预算类变更要求即时生效，30 秒的窗口不可接受（ADR-003）。
- **阶段的 ②③ 与 ①②③ 是"发"与"收"的两端**：运营改动经管理端点写入控制面 Store，数据面经下发通道取走——**中间隔着 HTTP 契约，没有 Java 依赖**。数据面各自定义本地 DTO（`PublishedPromptView` / `PolicySnapshot`），控制面重构内部字段它零感知。
- **阶段 ⑥ 是管控分离的生存纪律**：控制面整体失联时，数据面用最后已知配置继续跑（步骤 9 会亲手拔线验证）——**控制面故障不传染数据面**。

本篇对外暴露的端点分三类，共 13 个路由：

| # | 接口组 | 归属 | 入参 | 出参 | 作用 |
|---|---|---|---|---|---|
| ① | `GET /demo05/controlplane/prompts/published` | 数据面拉取 | 无 | 已发布全量（`promptId` / `content` / `versionNo`） | Pull 通道：提示词下发（30s） |
| ② | `POST /prompts/{promptId}/draft`、`POST /prompts/versions/{versionId}/publish｜review｜reject｜rollback`、`GET /prompts/audit` | 运营管理 | 内容 / `actor` | `PromptVersion`（含状态）/ `PromptChange` 轨迹 | 草稿、状态机流转、审计 |
| ③ | `POST /prompts/experiments`、`GET /prompts/experiments`、`POST /prompts/experiments/{id}/rollback` | 运营管理 | `CreateExperimentRequest`（`id` / `promptId` / 分桶规则） | `Experiment` | 灰度实验登记（**消费在 07 篇**） |
| ④ | `PUT /policies/routes`、`GET /policies/routes`、`GET /policies/audit` | 运营管理 | `UpdateRequest`（`assistantLine` + `RoutePolicy`） | `PolicyUpdate(version, routes)` / `PolicyView` | 路由策略集中与审计（版本 +1） |
| ⑤ | `GET /policies/stream`（SSE） | 数据面订阅 | 无 | `PolicyUpdate` 事件流 | Push 通道：策略即时下发 |
| ⑥ | `PUT /configs/{key}`、`GET /configs/{key}`、`GET /configs` | 运营管理 / 数据面拉取 | 配置值 | `ConfigValue(key, value, version)` / 全量 `Map` | 运行时配置（Pull 通道，30s） |
| ⑦ | `POST /prompts/failsafe/{onOff}`、`POST /policies/drill/stale-push` | 演练 | 开关 | — | 步骤 9 的失联与乱序演练开关 |

**图 ② 数据流转因果图** —— 时序图答"谁跟谁说话"，这张答"**数据在控制面与数据面之间怎么流转**"。读法同前：**一个节点就是一次调用**（服务名 · 方法名(入参) → 返回值），**一根箭头就是一次交接**。绿框是应用边界，黄框是 `controlplane` 包（生产态它拆成 prompt-service / policy-service / config-service 三个进程，框内代码一字不改），蓝框是受控化改造后的数据面。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"wrappingWidth": 320, "nodeSpacing": 12, "rankSpacing": 20}}}%%
flowchart TB
    OPS["运营（学习态＝同进程管理端点）"]
    Q1["痛点一·提示词改一行要重启"]
    Q2["痛点二·改错了没人管"]
    Q3["痛点三·路由配置散在网关内存"]
    OPS ~~~ Q1 ~~~ Q2 ~~~ Q3

    subgraph ZONE["单应用 demo.demo05 · 端口 8081（学习态：控制面与数据面同进程，调用走真 HTTP）"]
        direction TB
        subgraph CTRL["controlplane 包（生产态＝prompt-service / policy-service / config-service 三进程）"]
            direction TB
            PAC["PromptAdminController<br/>GET /prompts/published<br/>POST /{promptId}/draft<br/>POST /versions/{id}/publish·review·reject·rollback<br/>GET /prompts/audit"]
            PS["PromptService<br/>submitDraft / publish / submitForReview / reject / rollback<br/>published / auditTrail"]
            PST["PromptStore<br/>insertVersion / updateStatus / setCurrentVersion<br/>findPublishedAll / findPreviousPublished / listChanges"]
            ER["ExperimentRegistry<br/>create / rollback / active"]
            PLC["PolicyAdminController<br/>PUT /policies/routes<br/>GET /policies/routes<br/>GET /policies/stream（SSE）"]
            POLS["PolicyService<br/>updateRoutes / stream / currentView / auditTrail"]
            POLST["PolicyStore<br/>commitUpdate / view / listChanges"]
            CAC["ConfigAdminController<br/>PUT /configs/{key}<br/>GET /configs/{key}"]
            CST["ConfigStore<br/>put / all"]
        end

        subgraph DP["数据面：受控化改造（不新增端口）"]
            direction TB
            PR["PromptResolver<br/>refresh() · resolve(assistantLine, name)"]
            CPC["ControlPlaneClient<br/>@GetExchange /prompts/published"]
            CR["ConfigResolver<br/>refresh() · get(key, fallback)"]
            SARS["PolicyRouteRefreshService<br/>subscribe() · apply(PolicySnapshot)"]
            PSC["PolicyStreamClient<br/>@GetExchange /policies/stream"]
        end

        CHATS["ChatService<br/>chat(assistantLine, message, sessionId, enabledTools)"]
        MR["ModelRouter<br/>resolve(assistantLine, requestedModel) → ModelRoute"]
    end

    NEXT["下一步：04 工具服务化与注册中心"]

    OPS <-->|"① 管理动作：草稿 / 发布 / 审批 / 回滚 / 改路由 / 改配置"| PAC
    OPS <-->|"管理动作"| PLC
    OPS <-->|"管理动作"| CAC
    PAC <-->|"② 编排主类"| PS
    PS <-->|"③ 版本与审计落库"| PST
    PS -. "实验登记" .-> ER
    PLC <-->|"编排主类"| POLS
    POLS <-->|"版本与审计落库"| POLST
    CAC <-->|"存取"| CST
    CPC <-->|"④ GET /prompts/published（Pull · 30s，自环 HTTP）· 已发布全量"| PAC
    PR <-->|"⑤ refresh() 拉取 · 本地缓存"| CPC
    CR <-->|"GET /configs（Pull · 30s）· 全量快照"| CAC
    PSC <-->|"⑥ GET /policies/stream（SSE，自环）· PolicyUpdate"| PLC
    SARS <-->|"⑦ 订阅的流"| PSC
    CHATS -. "⑧ resolve() 取人设" .-> PR
    MR -. "⑨ apply() 版本单调校验后替换路由表" .-> SARS
    PST -. "溯源：findPreviousPublished" .-> NEXT
    Q1 -. "逼出：版本库 + 热刷新" .-> PST
    Q2 -. "逼出：状态机 + 审计" .-> PS
    Q3 -. "逼出：策略集中 + SSE 推送" .-> POLS

    style ZONE fill:#f7f9f4
    style CTRL fill:#fdf6e8
    style DP fill:#eef3fb
    style Q1 fill:#f5e8e8
    style Q2 fill:#f5e8e8
    style Q3 fill:#f5e8e8
    style NEXT fill:#eef3fb
```
读这张图抓四处：

- **两条 Pull 通道形态相同、对象不同**：`PromptResolver` 拉提示词、`ConfigResolver` 拉配置，都是"30s 定时 → 全量快照 → 版本号比对 → 变了才换本地缓存"。**为什么允许滞后**：提示词与配置改错不致命，用滞后换实现简单；而策略改错可能直接击穿预算或安全边界，所以走 Push。
- **一条 Push 通道是唯一的长连接**：`PolicyRouteRefreshService` 启动即订阅 `/policies/stream`，收到 `PolicyUpdate` 后**先做版本单调校验**再 `apply` —— 防的是乱序与重放（步骤 9 的 stale-push 演练专打这一处）。
- **两处消费落点是本迭代与数据面的接缝**：`ChatService.resolve()` 取人设（以前读本地文件，现在读 `PromptResolver` 的缓存），`ModelRouter.applyRoutes()` 换路由表（以前路由表是网关内存里的常量，现在由控制面下发）。
- **痛点 → 组件的因果**：左侧三个粉框是 v2 报的三处疼，各自逼出控制面的一个域（改一行要重启 → 版本库 + 热刷新、改错了没人管 → 状态机 + 审计、路由散在网关内存 → 策略集中 + SSE 推送）。

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"控制面与数据面怎么连"（那是一张**结构图**，含装配期与痛点因果）。这张答最实操的一件：**拿一条 curl 走完全程——每个方法进去什么、出来什么，全用同一次请求的真实值**。本篇选的不是对话 curl，而是**发布这条 curl**（`POST /prompts/versions/{versionId}/publish`）——它是控制面唯一会**改变数据面行为**的请求：运营按下发布之后，数据面每 30s 拉一次，下一次对话就用上新提示词。全图分两段：**上段装配期**（容器启动时一次性跑完，之后只读）与**下段运行期**——运行期里又分三拍：**发布**（①–④）、**30s 后的拉取与缓存替换**（⑤–⑧）、**下次对话取用**（⑨–⑩）。

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、响应出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现**（类体 / 方法体 / 配置）· **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行，是容器 / 框架替你做掉的事）。**底色与图 ① ② 同一套**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部与终端 · 浅灰大框 = 装配期（启动时一次性，运行期只读）；本篇的**控制面三件套**（Controller → Service → Store）统一用 🟨 一档的暖色标出，一眼可辨（生产态它们整包搬进 prompt-service 进程）。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CPCC["🔌 ControlPlaneClientConfig<br/>HttpServiceProxyFactory → 声明式代理 Bean"]
        CSC["🔌 ChatSchedulingConfig<br/>@EnableScheduling · @Scheduled 30s"]
        PSC["🔌 PolicyStreamClient（@HttpExchange）<br/>@GetExchange GET /policies/stream"]
        SARS["✍ PolicyRouteRefreshService<br/>启动即订阅 · 版本单调校验"]
        CPCC ~~~ CSC ~~~ PSC ~~~ SARS
    end

    CUR(["起点 · 运营敲下的这条 curl<br/>curl -X POST http://localhost:8081/demo05<br/>/controlplane/prompts/versions/p42-v3/publish<br/>-H #quot;Content-Type: application/json#quot;<br/>-d '#123;actor: op-zhangsan#125;'"])

    A1["① ✍ PromptAdminController<br/>publish(@PathVariable versionId,<br/>@RequestBody ActorRequest)　→ Mono⟨PromptVersion⟩"]
    A2["② ✍ PromptService<br/>publish(versionId, actor)<br/>先经 transition 校验状态合法性"]
    A3["③ ✍ PromptStore<br/>updateStatus(versionId, published,<br/>actor, action, diff)<br/>改状态与追加审计在同一方法"]
    A4["④ ✍ PromptStore<br/>setCurrentVersion(promptId, versionId)<br/>移动“当前发布”指针"]
    RESP["PromptVersion（record 契约）<br/>versionId · versionNo · status=published"]

    REF["⑤ ✍ PromptResolver.refresh()<br/>@Scheduled 每 30s 触发"]
    QUERY["⑥ 🔌 ControlPlaneClient<br/>@GetExchange GET /prompts/published<br/>（自环 HTTP）"]
    PUB["⑦ ✍ PromptAdminController.published()<br/>→ PromptService.published()<br/>→ PromptStore.findPublishedAll()"]
    CACHE["⑧ ✍ PromptResolver 版本比对<br/>versionNo 变了才替换本地缓存"]

    CHAT["⑨ ✍ ChatService.chat(assistantLine,<br/>message, sessionId, enabledTools)"]
    RESLV["⑩ ✍ PromptResolver.resolve(assistantLine, name)<br/>→ 新提示词文案（未命中 → 本地文件兜底）"]
    RET(["终点 · 运营看到的响应<br/>#123;versionId: p42-v3, status: published,<br/> versionNo: 3, changeReason: ...#125;"])
    NEXT["下游对话链（工具 / ChatClient / 自环网关 / 上游 / 回程）<br/>与 02 篇图 ③ 逐字相同"]

    CSC -. "每 30s 触发 refresh()" .-> REF
    CUR -->|"去 ⟶ HTTP 报文"| A1
    A1 -->|"去 ⟶ versionId · actor"| A2
    A2 -->|"去 ⟶ versionId · published · actor · publish"| A3
    A2 -->|"去 ⟶ promptId · versionId"| A4
    A3 -->|"回 ⟵ 改后的版本"| RESP
    RESP -->|"回 ⟵ JSON 响应"| RET
    REF -->|"去 ⟶ 拉取已发布全量"| QUERY
    QUERY -->|"去 ⟶ GET /prompts/published"| PUB
    PUB -. "回 ⟵ 已发布全量" .-> CACHE
    CACHE -. "缓存里的新提示词" .-> RESLV
    CHAT -->|"去 ⟶ assistantLine · name"| RESLV
    RESLV -->|"回 ⟵ 人设文案（来自缓存）"| CHAT
    CHAT -. "⑨ 起的链路" .-> NEXT
    CPCC -. "产出代理 Bean" .-> QUERY
    A4 ~~~ REF

    style ASM fill:#fafafa
    style CPCC fill:#ffffff
    style CSC fill:#ffffff
    style PSC fill:#ffffff
    style SARS fill:#ffffff
    style A1 fill:#fdf6e8
    style A2 fill:#fdf6e8
    style A3 fill:#fdf6e8
    style A4 fill:#fdf6e8
    style PUB fill:#fdf6e8
    style REF fill:#f7f9f4
    style CACHE fill:#f7f9f4
    style CHAT fill:#f7f9f4
    style RESLV fill:#f7f9f4
    style QUERY fill:#eef3fb
    style RESP fill:#f3eefa
    style RET fill:#f3eefa
    style NEXT fill:#eef3fb
```

顺着线从上往下读一遍，就是发布这条 curl 引发的连锁：

- **发布那一拍（①–④）**：`publish` 不是简单地"把状态改成 published"——`PromptService` 先经 `transition` 校验状态合法性（草稿不能直接发布，须先过 `in_review`），`PromptStore.updateStatus` **五参版把状态变更与审计追加压在同一个方法里**（状态改了、审计丢了 = 合规事故），随后 `setCurrentVersion` 移动"当前发布"指针。
- **拉取那一拍（⑤–⑧）**：30s 后 `@Scheduled` 触发 `PromptResolver.refresh()`，经 `ControlPlaneClient`（`@HttpExchange` 声明式代理）自环 HTTP 打到 `PromptAdminController.published()`，拿回已发布全量；**版本号比对，变了才替换本地缓存**——这就是 Pull 通道"允许滞后"的字面意思。
- **取用那一拍（⑨–⑩）**：一次对话里 `ChatService` 问 `PromptResolver.resolve(assistantLine, name)` 要人设——这一步在本迭代前是**读本地文件**，现在**读的是缓存**；缓存里已经是新提示词，而数据面一行 Java 没改。
- **进出是成对的**：整条发布链一次进出（curl 进 → 响应出），拉取那一次一次进出（拉取请求出 → 已发布全量回）——**每个方法也各有自己的"进什么、出什么"**，这正是它比图 ① 多出来的东西。

**图 ③ 之外的落地物**：提示词之外的两条通道（策略 SSE Push、配置 Pull）不在这条线上——它们在步骤 6/7/8 各自建，链路见正文；下游对话链（工具 / `ChatClient` / 自环网关 / 上游 / 回程）与 02 篇图 ③ 逐字相同，不在这里重画。

**一问自查**：① 运营把某条线的提示词从 v2 回滚到 v1，数据面大概多久生效？换成改路由策略呢？（答不上 → 回看图 ① 的 Pull ① 与 Push ②：前者 ≤30s，后者毫秒级——这正是 ADR-003 选择双通道的原因）② 图 ③ 的 ③ 里，为什么"改状态"与"写审计"必须压在同一个方法里？③ ⑧ 那一步"版本号比对"是在防什么？（答不上 → 回看图 ③ 的 ③ 与 ⑧，以及步骤 2 的热刷新小节）

## 2. 架构演进：双通道下发与包拓扑（动手前先看终局）

### 2.1 生产态蓝图（先看终局再落地）

生产态中，控制面是三个独立进程，数据面通过网络通道受控：

```mermaid
flowchart TB
    subgraph CP["Control Plane（控制面：三个独立服务）"]
        CFG["config-service<br/>运行时配置（工具开关/限流参数）"]
        PROMPT["prompt-service<br/>Prompt 版本库+审批流"]
        POLICY["policy-service<br/>模型路由/预算/安全策略"]
    end

    subgraph DP["Data Plane（数据面：受控化改造）"]
        GW["llm-gateway<br/>路由表改由 policy 下发"]
        APP["agent-platform<br/>Prompt 改由 prompt-service 拉取"]
    end

    OPERATOR["运营操作（学习态=你本人）"] -->|"版本提交+审批"| PROMPT
    OPERATOR -->|"策略编辑"| POLICY
    PROMPT -- "① Pull(启动时+定时): 带版本号" --> APP
    POLICY -- "② Push(变更即时): SSE 长连接通知" --> GW
    CFG -- "①Pull+版本号" --> APP

    APP -- "心跳上报:当前生效版本" --> CFG
    GW -- "心跳上报" --> POLICY

    style CP fill:#f3e5f5
    style DP fill:#e8f5e9
```

这张图是**生产态蓝图**——本篇全文的所有代码都是在为它"预切割"。学习态映射规则见 §2.2。

### 2.2 学习态包拓扑（本篇实际要写的，HTTP 契约版）

三个控制面服务 → `demo.demo05.controlplane` **一个包**：包内 `controller/` + `service/` + `store/` + `registry/` 四个功能目录一级平铺，Prompt/Policy/Config 三组域前缀类同层并列（`PromptAdminController`/`PolicyAdminController`/`ConfigAdminController`…），**不建 prompt/policy/config 业务域子包**（[00-需求分析与架构设计 §3.1] 的"组件级一级包 + 功能目录平铺"约定，域的区分交给类名前缀）。目录归属按**两层规则**组织——**第一层｜固定后缀词表（严格）**：Controller/Service/Config/Event/Mapper/Filter/Handler/Util/Tool/DTO/Entity/Repository/Registry/Client/Resolver 等惯例后缀（开放集），类名结尾必须与所在目录名逐字对应，`service/` 只放 `Service` 结尾的编排主类；**第二层｜聚合角色目录（语义域）**：`store/` 这类目录按关注点聚合（同一组件不同角色可同住，命名=业务+角色），**硬约束：聚合目录里的类名禁止携带第一层固定后缀词**（`store/` 不出现 XxxService/XxxRepository——`PromptStore`/`PolicyStore`/`ConfigStore` 的 Store 是第二层角色词）。

那遇到一个新类，目录怎么定？顺着"后缀优先"的直觉走：类名带着惯例后缀的，直接住进同名目录（`ExperimentRegistry`→`registry/`）——后缀就是它的身份证，不用纠结；被多个域共用的公共组件（错误体/通用响应/全局常量）谁的家都不是，按公共角色单建目录（`common/`、`error/`），塞进任何业务域聚合目录都会让别的域借住时碍手碍脚；同一个域里确实聚集了多个类的，才值得建聚合目录（platform 的 `PromptResolver`/`ConfigResolver` 同属 Pull 解析角色 → `resolver/`）——目录是给"会扎堆的角色"准备的，不是给独行侠开的；至于单个动词型角色（Refresher/Watcher/Runner…），优先给它改个名挂靠惯例目录（本篇 `PolicyRouteRefresher`→`PolicyRouteRefreshService` 落 `gateway/service/`）——为一个类单开目录是最后手段。每个域两件套对称：**编排主类落 `service/` + 状态/审计落 `store/`**（PromptService+PromptStore、PolicyService+PolicyStore；config 域无编排——纯存取，故只有 ConfigStore）。**载荷 record 一律以嵌套类型定义在其唯一生产者/仓储类体内**（`PromptService.PublishedPrompt`；`PromptStore.PromptVersion`/`PromptChange`、`PolicyStore.RoutePolicy`/`PolicyUpdate`/`PolicyChange`/`PolicyView`、`ConfigStore.ConfigValue`、`ExperimentRegistry.Experiment`）——"record 载荷跟随其唯一消费者"的物理实现：嵌套类型就在消费者的文件里，顶层文件名因此全部角色后缀收口。**数据面与控制面之间零 Java 依赖**：数据面（platform/gateway 包）只调控制面 controller 暴露的 HTTP 端点（学习态 `localhost:8081` 自环）；管理动作走管理端点，数据面消费走拉取/订阅端点——两类端点同居一个 controller，但语义与生产态的网络归属不同：

```mermaid
flowchart TB
    subgraph CTRL["controlplane 包（本次新增：控制面逻辑，controller/ + service/ + store/ + registry/ 四功能目录，域前缀类平铺）"]
        PROMPT["Prompt* 域类<br/>版本化+审批+实验登记"]
        POLICY["Policy* 域类<br/>路由策略+SSE 推送"]
        CONFIG["Config* 域类<br/>运行时配置+版本号"]
    end

    subgraph SEAM["HTTP 契约（/demo05/controlplane/**——数据面唯一可见层）"]
        PULLP["GET /prompts/published"]
        PUSHE["GET /policies/stream（SSE）"]
        PULLC["GET /configs（全量快照）"]
        ADMIN["POST/PUT 管理端点（草稿/发布/审批/路由/配置）"]
    end

    subgraph DP["数据面（受控化改造，不新增端口）"]
        CHATP["platform 包<br/>PromptResolver / ConfigResolver<br/>+ ChatService 接入"]
        GWP["gateway 包<br/>PolicyRouteRefreshService → ModelRouter"]
    end

    OPS["运营操作（学习态=同进程管理端点<br/>/demo05/controlplane/**）"] --> ADMIN
    PROMPT --> PULLP
    POLICY --> PUSHE
    CONFIG --> PULLC
    PULLP -- "Pull+版本号（30s 轮询 HTTP）" --> CHATP
    PUSHE -- "Push（SSE 订阅，即时）" --> GWP
    PULLC -- "Pull+版本号（30s 轮询 HTTP）" --> CHATP

    style CTRL fill:#f3f9ff
    style SEAM fill:#fff8e1
    style DP fill:#e8f5e9
```

**为什么管理动作与数据面消费"同一个 controller 包、两类端点"**：GET 拉取/订阅端点是数据面契约（生产态随控制面服务暴露给数据面网络）；POST/PUT 管理端点是运营入口（生产态挂运营控制台 + 管理鉴权）。数据面代码只会写 `GET /demo05/controlplane/prompts/published` 这样的调用，审批/回滚等管理动作对它**不存在**——管控分离先在 URL 空间上成立，生产态再叠加进程与网络隔离。

**为什么 URL 资源用复数（prompts/policies/configs）、不再映射包层级**：URL 是对外契约，只表达"能力前缀（controlplane）+ 资源集合（复数名词）"的 REST 惯例；包内三域的划分是**内部组织**（类名前缀 + 平铺目录）——两者解耦后，域内类怎么摆、未来怎么拆进程，URL 一概不动。

**为什么消费方各自定义本地 DTO（不 import 控制面的类）**：跨包零 Java 依赖铁律下，契约就是 JSON 字段名。`PromptResolver` 自己定义 `PublishedPromptView` record、`PolicyRouteRefreshService` 自己定义 `PolicySnapshot` record——字段与控制面 DTO 对齐即可。这正是微服务的真实形态：消费方持有自己的响应模型，服务端重构内部字段（不破坏契约）时消费方零感知；拆分时 URL 改个主机端口，代码一行不动。

### 2.3 Push+Pull 双通道（ADR-003 的落地）

| 通道 | 适用 | 机制（学习态 → 生产态） | 时效 |
|------|------|------|------|
| Pull + 版本号 | 配置/提示词（允许短暂滞后） | 30s 定时 GET 全量快照（学习态 loopback 自环 HTTP）→ 生产态 URL 改指独立进程 | ≤30s + 拉取耗时 |
| Push 事件 | 策略（安全/预算类需即时） | SSE 订阅 `GET /policies/stream`（学习态 loopback 自环，WebFlux 原生支持、零新依赖）→ 生产态同一订阅代码改指 policy-service 进程 | 毫秒级（同进程 loopback）／秒级（跨进程） |

```mermaid
flowchart LR
    subgraph PULL["Pull 通道：配置 / 提示词（允许秒级滞后）"]
        direction LR
        P1["数据面<br/>@Scheduled 每 30s"] -->|"GET 全量快照<br/>带版本号比对"| P2["控制面<br/>config / prompt 端点"]
        P2 -->|"变了才替换本地缓存"| P1
    end
    subgraph PUSH["Push 通道：策略（安全/预算类需即时）"]
        direction LR
        S1["运营改路由<br/>PUT /routes"] --> S2["控制面 policy<br/>版本+1 组装快照"]
        S2 -->|"SSE 推送<br/>毫秒级"| S3["网关订阅<br/>版本单调校验后替换"]
    end
    PULL ~~~ PUSH
    style PULL fill:#e3f2fd
    style PUSH fill:#fff3e0
```

> **学习态 = 生产态同形态**：Pull 与 Push 都是真实 HTTP（自环），拆分时只改 base-url 的主机端口——通信形态就是拆分后的真实形态（§3.1 映射规则）。

Pull 兜底的意义：控制面整体不可用时，数据面用最后已知配置继续运行（控制面故障**不传染**数据面——这是管控分离的生存纪律）。学习态里这条纪律同样成立且**可验证**（步骤 9 的故障演练）。

## 3. 步骤流（先看地图，再抄代码）

**先答三问（为什么先看文件总览）**：①这张树是干什么的？——本迭代全部新增/改造文件的终态一览与出现步骤。②为什么此刻先看它？——十几个新文件逐个讲完再看全景，"位置感"就丢了；先有地图，后面每抄一个类都知道它站在哪。③为什么这么组织？——树就是 §2.2 包拓扑图的文件级投影，每个文件标注它**在哪一步出现**——**代码按步骤逐步出现，不要提前抄**。

```
demo.demo05
├── controlplane/                                   # ★ v3 新增：控制面（配置/策略/Prompt 集中治理）
│   ├── controller/                                 # 第一层：*Controller 固定后缀——治理端点壳：管理动作 + 数据面拉取契约
│   │   ├── PromptAdminController.java              # 步骤 1（/demo05/controlplane/prompts/**）→ 2/3/5/9 增量
│   │   ├── PolicyAdminController.java              # 步骤 6（/demo05/controlplane/policies/**）→ 9 增量演练端点
│   │   └── ConfigAdminController.java              # 步骤 8（/demo05/controlplane/configs/**）
│   ├── service/                                    # 第一层：*Service 固定后缀——编排主类（载荷 record 以嵌套类型随类定义）
│   │   ├── PromptService.java                      # 步骤 1（内置数据源 + 嵌套 PublishedPrompt）→ 2 版本库 → 3 状态机审计 → 9 演练开关
│   │   └── PolicyService.java                      # 步骤 6：Sinks 广播流 + 变更编排转发（存储/审计下沉 PolicyStore）→ 9 增量演练
│   ├── store/                                      # 第二层·仓储域：内存仓储——目录内全 *Store（不带第一层固定后缀词），行类型嵌套类体内
│   │   ├── PromptStore.java                        # 步骤 2：内存版本库（嵌套 PromptVersion 版本行）→ 步骤 3 审计增量（嵌套 PromptChange）
│   │   ├── PolicyStore.java                        # 步骤 6：策略版本号+全表快照+审计账本（嵌套 RoutePolicy/PolicyUpdate/PolicyChange/PolicyView）
│   │   └── ConfigStore.java                        # 步骤 8：内存配置表（嵌套 ConfigValue 键值行，写入递增版本）
│   └── registry/                                   # 第一层：*Registry 固定后缀——登记表仓储
│       └── ExperimentRegistry.java                 # 步骤 5：实验登记表（嵌套 Experiment 登记行）
├── gateway/                                        # v2 已建：LLM 网关（本篇只增一个订阅编排类）
│   ├── service/                                    # 第一层：*Service 固定后缀——网关编排主类（v2 建；本篇平铺追加订阅编排类）
│   │   └── PolicyRouteRefreshService.java          # 步骤 7：网关订阅侧（SSE 订阅 + 版本单调 → ModelRouter；动词型角色 Refresher 改挂业界惯例的 Service 后缀，落 service/）
│   ├── client/                                     # 第一层：*Client 固定后缀——跨包声明式 HTTP 接口（@HttpExchange）
│   │   └── PolicyStreamClient.java                 # 步骤 7：策略 SSE 订阅接口（gateway → controlplane，包间零 Java 依赖）
│   └── config/
│       └── PolicyClientConfig.java                 # 步骤 7：订阅客户端 Bean 装配（WebClientAdapter，唯一知道 controlplane 在哪）
└── platform/                                       # v1/v2 已建：平台服务（本篇增两个拉取器 + ChatService 受控化）
    ├── common/config/                              # 第一层：*Config 固定后缀——平台装配（v1 起 ChatConfig 已在此；本篇新增两个）
    │   ├── ChatSchedulingConfig.java               # 步骤 1：@EnableScheduling（两个 30s 拉取器依赖它）
    │   └── ControlPlaneClientConfig.java           # 步骤 1：控制面客户端 Bean 装配（WebClientAdapter；步骤 8 增量注册 configs 端点）
    ├── client/                                     # 第一层：*Client 固定后缀——跨包声明式 HTTP 接口（@HttpExchange）
    │   └── ControlPlaneClient.java                 # 步骤 1：控制面拉取接口（步骤 8 增量加 configs 方法；platform → controlplane 零 Java 依赖）
    ├── resolver/                                   # 第一层：*Resolver 固定后缀——控制面拉取解析器（HTTP 拉取+版本比对缓存+兜底）
    │   ├── PromptResolver.java                     # 步骤 1：HTTP 拉取 + 版本比对缓存 + 出厂文件兜底
    │   └── ConfigResolver.java                     # 步骤 8：HTTP 拉取 + 版本比对缓存 + fail-safe 默认值
    └── service/                                    # 第一层：*Service 固定后缀——平台编排主类（v1 建；本篇受控化整类替换）
        └── ChatService.java                        # 步骤 1 受控化：提示词数据源换 PromptResolver（整类替换）
```

> 装配说明：全项目已废除根级"组装根"——本篇所有组件类直接 `@Service`/`@Component` 注册（01 篇 `ChatService` 同款），消费者构造器直注。控制面包内 `controller/` → `service/` / `store/` / `registry/` 四个功能目录即四个子包，**双层规则**：第一层固定后缀目录内类名结尾=目录名（controller/ 全 `*Controller`、service/ 全 `*Service`、registry/ 全 `*Registry`），第二层聚合目录 `store/` 内全 `*Store` 且禁止出现第一层固定后缀词；载荷 record 不设顶层文件、以嵌套类型定义在生产者/仓储类体内。**跨功能目录的 Java 引用必须显式 import**（如 `PromptService` import `store` 包的 `PromptStore`，嵌套类型 import 写全 `PromptStore.PromptVersion`），Spring 注入照旧按类型装配不受影响；依赖严格单向——`store/`/`registry/` 不 import `service/` 与 `controller/`（仓储是被依赖的底座）。唯一需要的配置类是数据面自己的 `ChatSchedulingConfig`（放 `platform/common/config/`，与 ChatConfig 同目录，开调度开关）加上跨包客户端装配 `ControlPlaneClientConfig`/`PolicyClientConfig`（`@HttpExchange` 接口 → `HttpServiceProxyFactory` 动态代理，装配处是唯一知道"对端在哪"的地方）。platform/gateway 不 import controlplane 任何类——跨包只走声明式 HTTP 客户端端点。

步骤总览（序号 = 你的实际操作顺序，每步抄完立刻验证）：

| 步骤 | 目标 | 新增/演化 | 验证 |
|------|------|----------|------|
| 1 | 控制面第一条缝：提示词从编译期常量变运行期数据 | PromptService（内置版）/ PublishedPrompt / PromptAdminController / ChatSchedulingConfig / ControlPlaneClient / ControlPlaneClientConfig / PromptResolver / ChatService 受控化 | curl `/demo05/chat` 控制面提示词生效 |
| 2 | Prompt 版本化：从硬编码到版本库 | PromptVersion / PromptStore / PromptService 版本库版 / 管理端点 | curl 发布新版本 + 版本号递增 |
| 3 | 状态机与审计：把"谁能发布"管起来 | PromptChange / transition / reject / rollback / 审计账本 | curl 非法转移被拒 + 审计可查 |
| 4 | 审批全流程贯通（纯验证，无新代码） | — | curl 全流程 draft→review→publish→rollback |
| 5 | Experiment 登记：灰度的控制面落点 | Experiment / ExperimentRegistry / GET experiments 端点 | curl 创建实验 + GET 可见 |
| 6 | policy 控制面：策略集中与 SSE 推送 | PolicyStore / PolicyService / PolicyAdminController（嵌套 RoutePolicy/PolicyUpdate/PolicyChange/PolicyView） | curl PUT routes 版本递增 + 审计 |
| 7 | 网关订阅侧：SSE 订阅 + 版本单调接线 | PolicyRouteRefreshService / PolicyStreamClient / PolicyClientConfig | curl 后网关日志确认生效 |
| 8 | config 域：Pull + 版本号 | config 域 4 个类 + ConfigResolver（ControlPlaneClient 增量加 configs） | curl 配置键版本单调 |
| 9 | 失联与乱序演练（控制面故障不传染数据面） | failsafe 开关 + stale-push 演练端点 | curl 扳开关 + 日志观察 |

生产态升级（存储/SSE/拆分清单）整节保留在文末 §6。


> **前置条件**：01 篇（模块化单体）与 02 篇（LLM 网关）已完成，应用以 profile `demo05` 启动（端口 8081）。

### 步骤 1：控制面第一条缝——最小 Prompt 下发闭环

**为什么**：本迭代价值最快兑现的一刀——把 01 篇步骤 5 起从线卡盒取的提示词（线卡装配类里的编译期声明），换成"从控制面版本库拉取的运行期数据"。数据面怎么拿到控制面的 Prompt？——Pull 协议三件套：**定时拉全量 + 版本号比对 + 本地缓存续命**。为什么要缓存？——控制面 SLA 低于数据面是被允许的（ADR-009）：控制面抖一下，数据面不能跟着抖，用最后一次成功的结果继续服务。降级次序为什么是"控制面 → 缓存 → 出厂文件 → 拒绝"？——越靠后的来源越稳定、也越陈旧，就像断网查资料：先翻聊天记录（缓存），再翻打印出来的手册（出厂文件），都没有就只能明说"查不到"。缓存比控制面旧但比出厂文件新；出厂文件是打包时固定的"最后防线"；三者都没有说明这个 Prompt 从未存在过——**这时必须拒绝**（宁可明着失败，不可静默用错提示词）。

本步的控制面数据源先用**内置两条 Prompt** 的最简版（版本库步骤 2 才建成）——先跑通"下发→缓存→生效"，再回头换真数据源。降级次序先看图——越靠后的来源越稳定、也越陈旧：

```mermaid
flowchart LR
    NEED["ChatService 要一条提示词"] --> L1{"① 控制面缓存<br/>30s 内拉到的最新版"}
    L1 -->|"命中（主路径）"| OK["用缓存内容"]
    L1 -->|"未命中"| L2{"② 出厂文件<br/>classpath 打包时固定"}
    L2 -->|"有"| OK2["用出厂版<br/>旧但可用，无 CP 标记"]
    L2 -->|"也没有"| REJ["③ 显式拒绝<br/>IllegalStateException<br/>宁可失败不用错提示词"]
    style OK fill:#e8f5e9
    style OK2 fill:#fff9c4
    style REJ fill:#ffebee
```


**先答三问（PromptService + PublishedPrompt）**：①它们是干什么的？——prompt 域的业务服务与数据面拉取 DTO：`GET /published` 的响应就是一列 `PublishedPrompt`（promptId、content、versionNo 三个字段）。②为什么此刻需要？——PromptResolver 的缓存键与版本比对依据就是它；没有独立 DTO，响应结构就散在 controller 里没有权威定义。③为什么这么写？——**字段超发是缝泄漏**：status/createdBy/审计字段是管理面关注（步骤 2 的 `PromptVersion` 才有），数据面拉取契约永远不该看见——响应 DTO 只给三个字段；versionNo 是数据面比对增量的依据，一个都不能少。落位：`PublishedPrompt` 以**嵌套 record** 定义在 `PromptService` 类体内——它是唯一生产者的直接产出（record 载荷跟随消费者）；同时守住**后缀-目录一致性**：`service/` 目录里只能出现 `*Service.java`，裸 record 不设顶层文件。

`demo/demo05/controlplane/service/PromptService.java`（步骤 1 内置数据源版；步骤 2 整类替换为版本库版。`PublishedPrompt` 以嵌套 record 定义在类体内）：

```java
package demo.demo05.controlplane.service;

import java.util.List;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

/** Prompt 控制面服务。步骤 1 为内置数据源（硬编码两条已发布 Prompt），步骤 2 升级为版本库。 */
@Service
public class PromptService {

    /** 数据面 Pull 通道 DTO：已发布 Prompt 的快照（含版本号，供数据面比对增量）。
     *  嵌套 record：载荷跟随唯一生产者（service/ 目录只放 *Service.java——后缀-目录一致性）。 */
    public record PublishedPrompt(String promptId, String content, int versionNo) {}

    /** 步骤 1 临时内置：版本库（PromptStore）建成前，先让"下发→生效"链路可验证。
     *  返回 Mono 是刻意的：方法签名即数据面契约的形态——步骤 2 换版本库实现时消费方一行不改。 */
    public Mono<List<PublishedPrompt>> published() {
        // List.of 不可变：缓存快照从源头就不可变，下游误改会立即暴露而非静默污染
        return Mono.just(List.of(
                new PublishedPrompt("travel-main-system",
                        "你是旅游助手（提示词标记 CP-v3，由控制面下发），根据用户提供的信息，给用户提供解答。"
                                + "回答时自然带上标记【CP-v3】。",
                        1),
                new PublishedPrompt("general-main-system",
                        "你是通用助手（提示词标记 CP-v3，由控制面下发），处理日常问答与待办记录。"
                                + "回答时自然带上标记【CP-v3】。",
                        1)));
    }
}
```

`demo/demo05/controlplane/controller/PromptAdminController.java`（本步 1 个端点；注意路由前缀 `/demo05/controlplane`——管理面与数据面在 URL 空间就分开）：

```java
package demo.demo05.controlplane.controller;

import java.util.List;

import demo.demo05.controlplane.service.PromptService;
import demo.demo05.controlplane.service.PromptService.PublishedPrompt;   // 嵌套类型：载荷跟随唯一生产者（service/ 只放 *Service 顶层文件）

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * Prompt 治理端点：GET /published 是数据面契约（生产态暴露给数据面网络），
 * 管理动作端点在步骤 2/3/5 逐步长出（生产态挂运营控制台 + 管理鉴权）。
 * 铁律：数据面（platform/gateway）只调 GET 拉取端点，永不调管理端点。
 */
@RestController
@RequestMapping("/demo05/controlplane/prompts")
public class PromptAdminController {

    private final PromptService promptService;

    public PromptAdminController(PromptService promptService) {
        this.promptService = promptService;
    }

    /** 数据面 Pull 契约：全量已发布 Prompt（数据面本地按版本号比对增量替换）。 */
    @GetMapping("/published")
    public Mono<List<PublishedPrompt>> published() {
        return promptService.published();
    }
}
```

`demo/demo05/platform/common/config/ChatSchedulingConfig.java`（**platform 包自己的 config**，与 v1 的 ChatConfig 同目录——配置类跟随所属组件包，无根级统一 config；`@EnableScheduling` 开启 `@Scheduled` 调度，本篇两个 30s 拉取器都依赖它）：

```java
package demo.demo05.platform.common.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 开启 @Scheduled 调度：PromptResolver / ConfigResolver 的 30s Pull 依赖此开关。
 * 独立成类而非塞进业务配置：调度开关是一个独立的装配决策——关掉它 = 关掉全部 Pull，
 * 不必去别的配置类里翻找；落位 platform/common/config/——与 ChatConfig 同目录，
 * 配置类跟随所属组件包，不建根级统一 config。
 */
@Configuration
@EnableScheduling
public class ChatSchedulingConfig {
}
```

**先答三问（PromptResolver）**：①它是干什么的？——数据面的 Prompt 解析器：30s 定时拉取 + 版本比对缓存 + 出厂文件兜底。②为什么此刻需要？——01 篇线卡装配类（`Tr/Ge/RdAssistantConfig`）里的人设台词就是"Prompt 散落"痛点本体：改提示词要改 Java 代码重新发版；接上控制面后，提示词变更走审批+下发，应用零发版。③为什么这么写？——它**不 import controlplane 任何类**（跨包零 Java 依赖铁律）：响应结构用本地 record `PublishedPromptView` 承接，契约 = JSON 字段名对齐——生产态把地址改指 prompt-service 进程，装配处一行零改动，本类零改动；拉取走声明式 `@HttpExchange` 客户端 `ControlPlaneClient`（WebClientAdapter，WebFlux 全链路非阻塞），失败分支只记 warn 不重抛——**Pull 失败不是数据面的故障**，是它启用降级的信号。落位：`platform/resolver/`——它与步骤 8 的 `ConfigResolver` 同属 Pull 解析角色、共用同一套协议形态，这样的同域角色后面只会越聚越多，索性给它们一个专属目录，目录内全是 `*Resolver.java`；`ChatService`（`service/`）跨功能目录引用它需显式 import。

`demo/demo05/platform/resolver/PromptResolver.java`（01 篇没有此类，本步新增）：

```java
package demo.demo05.platform.resolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import demo.demo05.platform.client.ControlPlaneClient;

/**
 * Prompt 解析三层来源（ADR-009）：控制面 HTTP 拉取 → 本地缓存 → 出厂文件。
 * 不 import controlplane 任何类——契约 = JSON 字段名（本地 DTO record）；
 * 生产态把地址改指 prompt-service 进程，装配处一行改动，本类零改动（见 §6.3）。
 */
@Component
public class PromptResolver {

    private static final Logger log = LoggerFactory.getLogger(PromptResolver.class);

    /** 控制面 /published 响应的本地 DTO：只取数据面需要的三个字段（窄契约）。 */
    public record PublishedPromptView(String promptId, String content, int versionNo) {}

    // ★ 本步修改：原为 WebClient webClient 字段——换注入的声明式客户端（跨包通信一律 @HttpExchange，装配在 ControlPlaneClientConfig）
    private final ControlPlaneClient controlPlane;
    /** AtomicReference 包整张表而非逐键 volatile：读侧一次 get 拿到整表快照，替换时整体切换（见 merge）。 */
    private final AtomicReference<Map<String, VersionedPrompt>> cache = new AtomicReference<>(Map.of());

    // ★ 本步修改：原为 (WebClient.Builder) 构造器（内部 baseUrl 自建）——换直注现成客户端 Bean
    public PromptResolver(ControlPlaneClient controlPlane) {
        this.controlPlane = controlPlane;
    }

    /** Pull 通道：每 30s 拉全量 + 版本号比对，变了才替换（本地缓存续命）。 */
    @Scheduled(fixedDelay = 30_000)
    public void refresh() {
        // fixedDelay：上一轮结束后再计时——控制面慢也不叠加并发拉取
        // ★ 本步修改：原为 webClient.get().uri(...).retrieve().bodyToMono(...) 手写调用链——换接口方法调用
        controlPlane.publishedPrompts()
                .subscribe(list -> {
                    merge(list);
                    log.info("Prompt 全量同步完成，当前 {} 条", list.size());
                },
                // 失败只 warn 不重抛：定时任务的异常会被调度器吞掉，显式日志是它唯一的出口
                err -> log.warn("Prompt 拉取失败，沿用本地缓存/出厂文件兜底: {}", err.getMessage()));
    }

    /** 版本号比对 + 原子整体替换（读侧永远拿到一致的快照）。 */
    private void merge(List<PublishedPromptView> fresh) {
        // 先拷贝再改，最后一次性 set：resolve 读到的要么旧表要么新表，绝不看到中间态
        Map<String, VersionedPrompt> merged = new ConcurrentHashMap<>(cache.get());
        for (PublishedPromptView p : fresh) {
            VersionedPrompt existing = merged.get(p.promptId());
            if (existing == null || p.versionNo() > existing.versionNo()) {
                merged.put(p.promptId(), new VersionedPrompt(p.content(), p.versionNo()));
                log.info("Prompt 更新生效: {} v{}", p.promptId(), p.versionNo());
            }
        }
        cache.set(Map.copyOf(merged));
    }

    /** promptId 约定 = 助手线前缀 + "-" + 名称（如 general-main-system）。 */
    public String resolve(String assistantLine, String name) {
        VersionedPrompt p = cache.get().get(assistantLine + "-" + name);
        if (p != null) {
            return p.content();   // 缓存命中：数据面主路径，控制面不可用时靠它续命
        }
        // 缓存未命中（新 Prompt 未拉到/控制面从未发布）→ 落出厂文件；两级都没有才抛异常（宁可明着失败）
        return fallbackFromLocalFile(assistantLine, name);
    }

    /** 第二层兜底：类路径永远保留一份"出厂版本"作为最后防线。 */
    private String fallbackFromLocalFile(String assistantLine, String name) {
        try (InputStream in = getClass().getResourceAsStream(
                "/prompts/" + assistantLine + "/" + name + ".txt")) {
            if (in == null) {
                throw new IllegalStateException(
                        "Prompt 无任何可用来源（控制面未拉到 + 出厂文件缺失）: " + assistantLine + "/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("出厂 Prompt 读取失败: " + assistantLine + "/" + name, e);
        }
    }

    /** 数据面本地版本化缓存条目。 */
    record VersionedPrompt(String content, int versionNo) {}
}
```

`PromptResolver` 注入的 `ControlPlaneClient` 还不存在——它是 platform → controlplane 的**声明式 HTTP 接口**（`@HttpExchange`）：URL/方法/返回类型全部收进接口注解与方法签名，Spring 在装配期用 `HttpServiceProxyFactory` 生成动态代理，业务代码调接口方法 = 发 HTTP。这个接口会随后续步骤**增量演化**（步骤 8 加 `configs()`）——跨包客户端按提供方分包，一个 controlplane 一个接口，方法跟消费场景长。

`demo/demo05/platform/client/ControlPlaneClient.java`（步骤 1 建的接口**整类替换**——步骤 8 消费场景出现，接口跟着长一个方法；这就是"一个提供方一个客户端接口、方法跟消费场景增量生长"）：

```java
package demo.demo05.platform.client;

import java.util.List;
import java.util.Map;

import org.springframework.web.service.annotation.GetExchange;

import demo.demo05.platform.resolver.ConfigResolver;
import demo.demo05.platform.resolver.PromptResolver;

import reactor.core.publisher.Mono;

/**
 * 控制面客户端：platform → controlplane 的声明式 HTTP 接口。
 * 不 import controlplane 任何类——返回类型用 platform 自己的本地 DTO（窄契约），
 * 契约 = JSON 字段名对齐；方法跟消费场景增量生长。
 */
public interface ControlPlaneClient {

    /**
     * 拉取全部已发布 Prompt 的当前版本。
     * @return 本地窄 DTO 列表（泛型参数由代理内部转 ParameterizedTypeReference，嵌套泛型安全）
     */
    @GetExchange("/demo05/controlplane/prompts/published")
    Mono<List<PromptResolver.PublishedPromptView>> publishedPrompts();

    // ★ 本步新增：config 域全量快照端点——ConfigResolver 的 30s Pull 通道
    /** 拉取全部运行时配置（键 → 本地窄 DTO）。 */
    @GetExchange("/demo05/controlplane/configs")
    Mono<Map<String, ConfigResolver.ConfigEntry>> configs();
}
```

接口只是说明书，代理要人装配——在 `config/` 里造（这是唯一知道"对端在哪"的地方，生产态换进程只改 baseUrl）：

`demo/demo05/platform/common/config/ControlPlaneClientConfig.java`（绿地类）：

```java
package demo.demo05.platform.common.config;

import demo.demo05.platform.client.ControlPlaneClient;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 控制面客户端装配：唯一知道"controlplane 在哪"的地方。
 * 用 WebClientAdapter（响应式）——拉取器跑在 @Scheduled 线程但 subscribe 即返回不阻塞，
 * 全链路非阻塞；生产态拆独立进程只改下面这一个 baseUrl。
 */
@Configuration
public class ControlPlaneClientConfig {

    @Bean
    public ControlPlaneClient controlPlaneClient() {
        WebClient webClient = WebClient.builder()
                .baseUrl("http://localhost:8081")   // 学习态单进程自环；生产态 = prompt-service/config-service 独立地址
                .build();
        // createClient 生成接口的动态代理：方法调用 → 读注解元数据 → 组装 HTTP 请求发出去
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(ControlPlaneClient.class);
    }
}
```

出厂文件示例（`src/main/resources/prompts/travel/main-system.txt`，手写时自行创建；**不含** CP-v3 标记——它与控制面下发内容的差异就是"兜底是否生效"的判据）：

```
你是旅游助手，根据用户提供的信息，给用户提供解答。
```

数据面消费方——01 篇 `ChatService` 的提示词来源受控化，**整类替换为**（本步新增 `PromptResolver` 注入，`.system(...)` 的数据源从线卡盒换成控制面版本库；其余与 01 篇终态逐字一致——`ChatClient` 仍是 ChatConfig 装配的单例 Bean，注入即可，不重新 build）：

`demo/demo05/platform/service/ChatService.java`：

```java
package demo.demo05.platform.service;

import java.util.List;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.Done;
import demo.demo05.platform.common.content.TokenDelta;
import demo.demo05.platform.common.utils.MemoryUtils;
import demo.demo05.platform.resolver.PromptResolver;   // ★ 本步新增：Pull 解析器落 resolver/ 子包，跨功能目录引用必须 import

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;
    private final ChatMemory memory;
    private final ToolRegistryService registry;
    private final PromptResolver prompts;   // ★ 本步新增：Prompt 解析器——提示词从编译期线卡改运行期数据，本步的受控化落点

    // ★ 本步修改：原为 (ChatClient, ChatMemory, ToolRegistryService) 三参构造器（01 篇终态）——追加 PromptResolver 入参
    public ChatService(ChatClient client, ChatMemory memory,
                       ToolRegistryService registry, PromptResolver prompts) {
        this.client = client;
        this.memory = memory;
        this.registry = registry;
        this.prompts = prompts;   // ★ 本步新增：随新字段一并注入
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message,
                                                  String sessionId, List<String> enabledTools) {
        return client.prompt()
                .advisors(advisor -> advisor
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID,
                                MemoryUtils.getSessionKey(assistantLine, sessionId)))
                // ★ 本步修改：原为 registry.resolveSystemPrompt(assistantLine)（线卡编译期台词）——
                //   改由 PromptResolver 解析控制面版本库下发的提示词，"main-system" 是每线系统提示词的约定名；
                //   控制面失联时的三层降级（缓存→出厂文件→拒绝）全部封装在 PromptResolver 内部，编排链不感知
                .system(prompts.resolve(assistantLine, "main-system"))
                .toolCallbacks(registry.resolveTools(assistantLine, enabledTools))
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(TokenDelta::new)
                .concatWithValues(new Done())
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
}
```

**为什么只改一处消费点？**——01 篇"声明即边界"的红利：助手线差异早已收敛为线卡数据（人设、工具清单），编排逻辑不含任何按线分支，所以受控化 = 换数据源，不动控制流。`ToolRegistryService` 与本类同在 `platform/service/` 目录（同包直注无需 import）；`PromptResolver` 落 `platform/resolver/`（Pull 解析角色的聚集目录），跨功能目录引用须显式 import（上方 import 区）；数据面任何类都不 import controlplane 的类型——跨包只走 HTTP 契约（见 §2.2）。

**关键点解读（Pull 协议）**：
- **进程内自环为什么还要 `@Scheduled` + 版本号比对？** 学习态里 URL 是 loopback，但 Pull 协议（定时、版本比对、缓存、降级次序）是本篇的核心知识点，也是拆分缝的一部分：生产态把 URL 改指 prompt-service 进程后，这同一套代码就是真实的 30 秒生效预算。**拆分时不该需要重写消费方**，所以现在就按生产态的形态写。
- **`merge` 里"只接受更大版本号"** 与步骤 7 的版本单调一脉相承：Pull 场景下两次拉取之间不会有"旧覆盖新"（每次都是全量最新），但防御式判断让两套协议的语义对齐——版本号是唯一的真相，不是到达顺序。
- `cache.set(Map.copyOf(merged))` 整体原子替换而非逐键更新：读侧（对话请求线程）要么看到旧全量、要么看到新全量，不会读到"改了一半"的混合状态。
- 订阅的 `err` 分支只记日志不重抛：把异常抛出去反而会把控制面的故障传染给数据面（步骤 9 演练验证这条纪律）。
- `PublishedPromptView` 只取三个字段：数据面缓存键就是 promptId（约定 = 助手线前缀 + "-" + 名称），解析约定写在 `PromptResolver`；生产态把 promptId 拆为 `assistant_line`/`name` 两列存储（§6.1 DDL），DTO 不需要跟着变。

**✅ 立即验证**（应用重启装载新类；首次同步在启动后 30s 内完成）：

```bash
# ① 契约端点直查（控制面视角）
curl http://localhost:8081/demo05/controlplane/prompts/published
# 预期输出：
# [{"promptId":"travel-main-system","content":"你是旅游助手（提示词标记 CP-v3，由控制面下发），根据用户提供的信息，给用户提供解答。回答时自然带上标记【CP-v3】。","versionNo":1},{"promptId":"general-main-system","content":"你是通用助手（提示词标记 CP-v3，由控制面下发），处理日常问答与待办记录。回答时自然带上标记【CP-v3】。","versionNo":1}]

# ② 数据面消费生效（≤30s 后）
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-cp1","message":"用一句话介绍你自己","enabledTools":[]}'
```

②的预期输出（SSE 流，delta 内容因模型而异；判据是标记出现；最后一帧 `data:{}` 是 01 篇的 Done 事件）：

```
data:{"delta":"我是"}
data:{"delta":"旅游助手"}
data:{"delta":"，当前提示词标记【CP-v3】。"}
data:{}
```

应用日志同时出现（30s 内）：

```
Prompt 全量同步完成，当前 2 条
Prompt 更新生效: travel-main-system v1
Prompt 更新生效: general-main-system v1
```

失败排查：②无 CP-v3 → 同步未发生（启动日志查"Prompt 全量同步"；`@EnableScheduling` 是否在 `ChatSchedulingConfig` 上、`refresh` 是否 public）或 promptId 与 `resolve` 拼键（`travel` + `-` + `main-system`）不一致；①404 → Controller 没被扫到（启动类是否在 `demo.demo05` 包根）。


### 步骤 2：Prompt 版本化——从硬编码到版本库

**为什么**：内置数据源的痛点立刻浮现——改提示词要改 Java 代码、重启应用，这就是"Prompt 是源代码"的翻版：运营每提一个措辞建议，后端就得陪着重启一次，这不是治理，是人肉发版。Prompt 是 Agent 的"源代码级"行为开关：一个字改错，全线上翻车。没有版本管理，改坏了既不知道"改了什么、谁改的"，也回不去（回滚 = 凭记忆重打一遍）。学习态单人开发，`createdBy`/`actor` 用 op-zhangsan/op-lisi 两个假名分饰“提议者”与“审批者”两顶帽子——治理流程的价值在角色分离而非人多，生产态它们就是两个真实账号。核心思路：**发布不删旧版本，回滚 = 移动指针**——发布动作只是把"当前版本"指针指向新版本，回滚就是把指针移回去——秒级生效、无需重新部署。

本步先建"版本库 + 最短发布路径"（draft 直发 published，审批门槛步骤 3 再加）——先让数据能存、能发、能查版本号，再收紧治理。

数据模型（生产态 ER 图，学习态内存结构与此同构——三个"表"就是三个 Map）：

```mermaid
erDiagram
    PROMPT ||--o{ PROMPT_VERSION : "has"
    PROMPT_VERSION ||--o{ PROMPT_CHANGE : "audited_by"
    PROMPT {
        string id PK "如 general-main-system（助手线前缀-名称）"
        string assistant_line
        string name "如 main-system"
        string current_version "指向已发布版本"
    }
    PROMPT_VERSION {
        string id PK
        string prompt_id FK
        int version_no
        text content
        string status "draft|in_review|published|rolled_back"
        string created_by
        datetime created_at
        string change_reason
    }
    PROMPT_CHANGE {
        bigint id PK
        string version_id FK
        string actor
        string action "submit|approve|publish|rollback"
        json diff
        datetime at
    }
```

**先答三问（PromptVersion + PromptStore）**：①它们是干什么的？——`PromptVersion` 是一次 Prompt 变更的完整快照（内容、版本号、状态、谁提的、为什么改），版本化/审批/回滚全部围绕它流转；`PromptStore` 是内存版本库（版本序列、版本表、当前指针三张"内存表"）。②为什么此刻需要？——本迭代的核心需求就是"Prompt 变更走审批+版本记录"，没有它们，diff、审计、回滚都没有载体（v2 痛点二）。③为什么这么写？——`record` 值对象不可变：状态流转不改字段而是**替换实例**，天然线程安全（易错点是习惯性地想"原地 setStatus"，并发下会造出半更新的记录）；发号用每 Prompt 一个 `AtomicInteger`（"查最大值+1"在并发提交时会重号）；`Mono.fromCallable` 惰性执行——副作用时机归订阅者管。落位：两者同落 `controlplane/store/`——`PromptStore` 后缀 Store 与目录名逐字对应；`PromptVersion` 是版本库的"行"，以**嵌套 record** 定义在 `PromptStore` 类体内（`store/` 目录里只能出现 `*Store.java`——看目录名就知道里面所有文件长什么样），消费方经 `PromptStore.PromptVersion` 引用；`service/` 只放编排主类，不收仓储。

`demo/demo05/controlplane/store/PromptStore.java`（内存版本库；本步三张表，审计账本步骤 3 增量加入——生产态换成 JDBC 实现时本类即替换点，见 §6.1。`PromptVersion` 版本行以嵌套 record 定义在类体头部）：

```java
package demo.demo05.controlplane.store;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/** 内存版本库：版本序列 + 版本表 + 当前指针。生产态换 JDBC 实现时本类即替换点（§6.1）。 */
@Component
public class PromptStore {

    /** Prompt 版本记录（值对象：不可变，状态变更 = 新实例替换）。
     *  嵌套 record：版本库的"行"跟随库本身（store/ 目录只放 *Store.java——后缀-目录一致性）。 */
    public record PromptVersion(
            String id,
            String promptId,
            int versionNo,
            String content,
            String status,          // draft | in_review | published | rolled_back
            String createdBy,
            LocalDateTime createdAt,
            String changeReason
    ) {}

    /** promptId → versionNo 序列（每 Prompt 独立递增；生产态由唯一索引 (prompt_id, version_no) 兜底）。 */
    private final Map<String, AtomicInteger> versionSeqByPrompt = new ConcurrentHashMap<>();

    /** versionId → 版本记录。 */
    private final Map<String, PromptVersion> versions = new ConcurrentHashMap<>();

    /** promptId → 当前发布版本 id（"移动指针"的落点）。 */
    private final Map<String, String> currentVersionByPrompt = new ConcurrentHashMap<>();

    public Mono<PromptVersion> insertVersion(String promptId, String content, String status,
                                             String createdBy, String changeReason) {
        return Mono.fromCallable(() -> {
            // fromCallable 惰性包装：内存操作虽快，但保持"每个仓库方法都返回 Mono"的统一契约，
            // 生产态换 JDBC 时消费方（service 层）不需要改调用形态
            int versionNo = versionSeqByPrompt
                    .computeIfAbsent(promptId, k -> new AtomicInteger(0))
                    .incrementAndGet();   // 同 Prompt 的版本号严格递增：v3 一定晚于 v2，回滚后重新发布也继续涨（不复用旧号）
            PromptVersion v = new PromptVersion(
                    UUID.randomUUID().toString(), promptId, versionNo, content, status,
                    createdBy, LocalDateTime.now(), changeReason);
            versions.put(v.id(), v);
            return v;
        });
    }

    public Mono<PromptVersion> findVersion(String versionId) {
        return Mono.fromCallable(() -> {
            PromptVersion v = versions.get(versionId);
            if (v == null) {
                // 查无此版本显式报错：审批/发布流程拿错 id 必须立刻暴露，不能静默返回 null 往下走
                throw new IllegalStateException("版本不存在: " + versionId);
            }
            return v;
        });
    }

    /** 更新状态（步骤 3 增量演化：合并审计参数 actor/action/diff，对应生产态同一事务）。 */
    public Mono<PromptVersion> updateStatus(String versionId, String status) {
        return Mono.fromCallable(() -> {
            PromptVersion current = versions.get(versionId);
            if (current == null) {
                throw new IllegalStateException("版本不存在: " + versionId);
            }
            // 值对象不可变：状态变更 = 新实例替换（天然线程安全，无锁更新）
            PromptVersion updated = new PromptVersion(current.id(), current.promptId(),
                    current.versionNo(), current.content(), status,
                    current.createdBy(), current.createdAt(), current.changeReason());
            versions.put(versionId, updated);
            return updated;
        });
    }

    /** 移动"当前版本"指针（发布/回滚共用）。 */
    public Mono<Void> setCurrentVersion(String promptId, String versionId) {
        return Mono.fromRunnable(() -> currentVersionByPrompt.put(promptId, versionId));
    }

    /** 全部已发布版本（当前指针指向、status=published）。 */
    public Mono<List<PromptVersion>> findPublishedAll() {
        return Mono.fromCallable(() -> currentVersionByPrompt.values().stream()
                .map(versions::get)
                .filter(v -> v != null && "published".equals(v.status()))
                .sorted(Comparator.comparing(PromptVersion::promptId))
                .toList());
    }
}
```

`demo/demo05/controlplane/service/PromptService.java` **整类替换为**（步骤 1 的内置数据源退役——`published()` 改从版本库取，新增草稿/发布两个管理动作；本步直发版无状态校验，步骤 3 引入状态机。注意：`PromptStore`/`PromptVersion` 已下沉 `store/` 子包，本类跨功能目录引用它们必须显式 import）：

```java
package demo.demo05.controlplane.service;

import java.util.List;

import demo.demo05.controlplane.store.PromptStore;                 // ★ 本步新增：内存版本库下沉 store/ 子包，跨功能目录引用必须 import
import demo.demo05.controlplane.store.PromptStore.PromptVersion;   // ★ 本步新增：管理动作的返回类型（PromptVersion 是 PromptStore 的嵌套 record）

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

/**
 * Prompt 控制面服务：版本库之上的发布/拉取业务编排。
 * 消费者 PromptAdminController（controller/）构造器直注本类，无接口——单实现直接写类；
 * 本类自身依赖 store/ 的 PromptStore（依赖方向 controller → service → store，单向）。
 */
@Service
public class PromptService {

    /** 数据面 Pull 通道 DTO（步骤 1 引入的嵌套 record，整类替换时保持）。 */
    public record PublishedPrompt(String promptId, String content, int versionNo) {}

    private final PromptStore store;   // ★ 本步新增：内存版本库（步骤 2 才建成）成为唯一数据源

    public PromptService(PromptStore store) {   // ★ 本步新增：构造器注入 store（步骤 1 无依赖构造器删除）
        this.store = store;
    }

    /** 提交新草稿（draft）。★ 本步新增：管理动作——版本化的入口。 */
    public Mono<PromptVersion> submitDraft(String promptId, String content,
                                           String createdBy, String changeReason) {
        return store.insertVersion(promptId, content, "draft", createdBy, changeReason);
    }

    /** 本步直发版：draft 直接置为 published 并移指针（状态合法性校验步骤 3 引入）。★ 本步新增。 */
    public Mono<PromptVersion> publish(String versionId, String actor) {
        return store.updateStatus(versionId, "published")
                .flatMap(v -> store.setCurrentVersion(v.promptId(), v.id())
                        .thenReturn(v));
    }

    /** 数据面 Pull 契约：全量已发布 Prompt。★ 本步修改：原为 Mono.just(内置两条 Prompt)（步骤 1 临时数据源，已删除），改从版本库取。 */
    public Mono<List<PublishedPrompt>> published() {
        return store.findPublishedAll().map(list -> list.stream()
                .map(v -> new PublishedPrompt(v.promptId(), v.content(), v.versionNo()))
                .toList());
    }
}
```

`demo/demo05/controlplane/controller/PromptAdminController.java` **整类替换为**（新增草稿/发布两个管理端点；薄壳只转发，业务全在 service）：

```java
package demo.demo05.controlplane.controller;

import java.util.List;

import demo.demo05.controlplane.service.PromptService;
import demo.demo05.controlplane.service.PromptService.PublishedPrompt;   // 嵌套类型（步骤 1 已引入）
import demo.demo05.controlplane.store.PromptStore.PromptVersion;   // ★ 本步新增：草稿/发布端点的返回类型（PromptStore 的嵌套 record，跨目录 import）

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;   // ★ 本步新增
import org.springframework.web.bind.annotation.PostMapping;   // ★ 本步新增
import org.springframework.web.bind.annotation.RequestBody;   // ★ 本步新增
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * Prompt 治理端点：GET /published 是数据面契约；draft/publish 是管理端点（学习态运营入口）。
 * 生产态：本类端点随 prompt-service 独立进程暴露，路径与语义不变（见 §6.3）。
 */
@RestController
@RequestMapping("/demo05/controlplane/prompts")
public class PromptAdminController {

    private final PromptService promptService;

    public PromptAdminController(PromptService promptService) {
        this.promptService = promptService;
    }

    /** 数据面 Pull 契约：全量已发布 Prompt（数据面本地按版本号比对增量替换）。 */
    @GetMapping("/published")
    public Mono<List<PublishedPrompt>> published() {
        return promptService.published();
    }

    /** ★ 本步新增：提交草稿端点。 */
    @PostMapping("/{promptId}/draft")
    public Mono<PromptVersion> submitDraft(@PathVariable String promptId,
                                           @RequestBody DraftRequest req) {
        return promptService.submitDraft(promptId, req.content(), req.createdBy(), req.changeReason());
    }

    /** ★ 本步新增：发布端点（本步直发版，审批门槛步骤 3 再加）。 */
    @PostMapping("/versions/{versionId}/publish")
    public Mono<PromptVersion> publish(@PathVariable String versionId,
                                       @RequestBody ActorRequest actor) {
        return promptService.publish(versionId, actor.actor());
    }

    /** ★ 本步新增：两个请求体 record。 */
    public record DraftRequest(String content, String createdBy, String changeReason) {}

    public record ActorRequest(String actor) {}
}
```

**关键点解读（内存版本库）**：
- `versionSeqByPrompt` 用每 Prompt 一个 `AtomicInteger` 而不是"查最大值 +1"：后者在并发提交两个草稿时会分到同一个号（读-改-写竞态）。学习态虽然单人操作，但并发意识要先行——生产态由 `UNIQUE KEY (prompt_id, version_no)`（§6.1 DDL）在数据库层兜底。
- `Mono.fromCallable` 是惰性的：不订阅不执行。这保证了仓储操作进入调用方的响应式链后才有副作用——副作用时机归订阅者管，这是响应式的基本纪律。
- `publish` 里 `setCurrentVersion(...).thenReturn(v)`：`Mono<Void>` 没有返回值，不能直接 `flatMap`（没有元素可铺平），用 `thenReturn` 把链条接回版本记录。
- **内置数据源 vs 版本库的交接**：步骤 1 的内置两条 Prompt 不再存在——重启后版本库为空，`published()` 返回空列表，数据面走降级（见验证①）。这正是下一轮迭代的起点：数据从"代码里"搬进了"可治理的库"。

**✅ 立即验证**：

```bash
# ① 版本库为空时的降级验证：出厂文件兜底（无 CP-v3 标记 = 兜底生效）
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-cp2","message":"用一句话介绍你自己","enabledTools":[]}'
# 预期：自述旅游助手但【无】CP-v3 标记；日志"Prompt 全量同步完成，当前 0 条"

# ② 提交草稿
curl -X POST http://localhost:8081/demo05/controlplane/prompts/general-main-system/draft \
  -H "Content-Type: application/json" \
  -d '{"content":"你是通用助手，处理日常问答与待办记录。（控制面下发 v1）","createdBy":"op-zhangsan","changeReason":"初始版本"}'
```

预期输出（JSON 原文，id 每次不同）：

```json
{"id":"7c9e6679-7425-40de-944b-e07fc1f90ae7","promptId":"general-main-system","versionNo":1,"content":"你是通用助手，处理日常问答与待办记录。（控制面下发 v1）","status":"draft","createdBy":"op-zhangsan","createdAt":"2026-09-05T10:00:00.123456","changeReason":"初始版本"}
```

```bash
# ③ 发布（versionId 取上一步返回的 id 字段）
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/7c9e6679-7425-40de-944b-e07fc1f90ae7/publish \
  -H "Content-Type: application/json" -d '{"actor":"op-lisi"}'
# 预期：同上 JSON 但 "status":"published"

# ④ 查询已发布版本
curl http://localhost:8081/demo05/controlplane/prompts/published
```

```json
[{"promptId":"general-main-system","content":"你是通用助手，处理日常问答与待办记录。（控制面下发 v1）","versionNo":1}]
```

```bash
# ⑤ 再发一条新版本，看版本号独立递增
curl -X POST http://localhost:8081/demo05/controlplane/prompts/general-main-system/draft \
  -H "Content-Type: application/json" \
  -d '{"content":"你是通用助手，处理日常问答与待办记录。（v2：回答更简短）","createdBy":"op-zhangsan","changeReason":"话术优化"}'
# 预期：versionNo=2；再 publish 后 GET /published 显示 versionNo=2 的新内容
```

失败排查：② 返回 404 → Controller 未被扫描（启动类在 `demo.demo05` 包根）；`versionNo` 不递增 → `versionSeqByPrompt` 的 `computeIfAbsent` 键不是 promptId；① 仍有 CP-v3 → 内置数据源没删干净（`PromptService` 是否整类替换）。

### 步骤 3：状态机与审计——把"谁能发布"管起来

**为什么（上一步的痛点）**：步骤 2 的直发版没有审批——"写 Prompt 的人"和"承担线上后果的人"是同一个人，相当于自己写的代码自己 review、自己 merge、自己上线，出了事连个第二双眼睛都没有，风险不对等无从制衡；回滚之后也回答不了"上一个生效版本是谁发布的"。本迭代四问的明确需求就是"所有 Prompt 变更走审批 + 变更有完整审计日志"。**状态机显式化的理由**：如果"能不能发布"散落在各处的 `if` 里，新增一种状态（如灰度中的 `canary`）就要重新人肉排查所有分支；显式状态机把合法性收敛为"转移表"，非法转移一律拒绝。

发布流（简版状态机）：

```mermaid
stateDiagram-v2
    [*] --> draft: 提交新版本
    draft --> in_review: 提交审批
    in_review --> published: 审批通过+发布
    in_review --> draft: 驳回
    published --> rolled_back: 回滚（current_version 指回旧版）
    note right of published
        发布不删旧版本
        回滚 = 移动指针
        （秒级，无需重新部署）
    end note
```

**先答三问（PromptChange）**：①审计记录——谁（actor）何时（at）对哪个版本（versionId）做了什么（action）。②为什么此刻需要？——"策略与配置的变更有完整审计日志"是本迭代明确需求（§1 四问表）；没有它，回滚后无法回答"上一个生效版本是谁发布的"。③为什么这么写？——`diff` 本篇以空串占位（diff 计算属生产态能力，§6.1 的 `diff JSON` 列已预留）；action 用字符串而非枚举，让审计记录可读可导出（人查日志不用反查枚举表）。落位：`PromptChange` 以**嵌套 record** 定义在 `PromptStore` 类体内——审计记录由仓储构造与存取，行类型跟随账本所有者（`store/` 目录只放 `*Store.java`——后缀-目录一致性），消费方经 `PromptStore.PromptChange` 引用。

**本步增量演化清单（先改谁、后改谁，照序做；一律整方法/整块替换）**：

| # | 演化点 | 内容 |
|---|--------|------|
| 1 | `PromptStore` | 新增嵌套 record `PromptChange`；`updateStatus` 扩为 5 参（+actor/action/diff）；新增 `findPreviousPublished`、`listChanges` 与审计账本两字段 |
| 2 | `PromptService` | 状态机收敛到私有 `transition`；`publish` 改走状态机；新增四方法 |
| 3 | `PromptAdminController` | 新增 review / reject / rollback / audit 四端点 |

**演化 1——`PromptStore` 合并审计语义**（嵌套 record 与字段块为类内**新增**；`updateStatus` 方法**整方法替换**；`findPreviousPublished`/`listChanges` 为类内**新增**方法）：

嵌套 record（类内**新增**——审计记录的行类型跟随账本所有者）：

```java
    /** 审计记录：谁（actor）在何时对哪个版本做了什么（action）。★ 本步新增嵌套类型。 */
    public record PromptChange(
            long id,
            String versionId,
            String actor,
            String action,          // submit | approve | publish | reject | rollback
            String diff,
            LocalDateTime at
    ) {}
```

字段块（原三张表基础上，新增审计账本两字段；import 补 `java.util.List`、`java.util.concurrent.CopyOnWriteArrayList`、`java.util.concurrent.atomic.AtomicLong`）：

```java
    /** promptId → versionNo 序列（每 Prompt 独立递增；生产态由唯一索引 (prompt_id, version_no) 兜底）。 */
    private final Map<String, AtomicInteger> versionSeqByPrompt = new ConcurrentHashMap<>();

    /** versionId → 版本记录。 */
    private final Map<String, PromptVersion> versions = new ConcurrentHashMap<>();

    /** promptId → 当前发布版本 id（"移动指针"的落点）。 */
    private final Map<String, String> currentVersionByPrompt = new ConcurrentHashMap<>();

    /** ★ 本步新增：审计账本（追加只写）——"谁在何时对哪个版本做了什么"。
     *  CopyOnWriteArrayList：审计只追加不修改，/audit 遍历拿不可变快照免锁；写极少的场景 COW 无复制抖动。 */
    private final List<PromptChange> auditLog = new CopyOnWriteArrayList<>();

    /** ★ 本步新增：审计记录主键序列。 */
    private final AtomicLong changeSeq = new AtomicLong(0);
```

`updateStatus` **整方法替换为**（改状态+追加审计在同一方法内完成，生产态对应同一事务——状态改了、审计丢了 = 合规事故）：

```java
    public Mono<PromptVersion> updateStatus(String versionId, String status,
                                            String actor, String action, String diff) {
        // ★ 本步修改：原 2 参签名 (versionId, status) 整方法替换为 5 参——追加审计参数 actor/action/diff
        return Mono.fromCallable(() -> {
            PromptVersion current = versions.get(versionId);
            if (current == null) {
                throw new IllegalStateException("版本不存在: " + versionId);
            }
            // 值对象不可变：状态变更 = 新实例替换（天然线程安全，无锁更新）
            PromptVersion updated = new PromptVersion(current.id(), current.promptId(),
                    current.versionNo(), current.content(), status,
                    current.createdBy(), current.createdAt(), current.changeReason());
            versions.put(versionId, updated);
            // ★ 本步新增：状态变更与审计追加同方法完成（生产态对应同一事务——状态改了、审计丢了 = 合规事故）
            auditLog.add(new PromptChange(changeSeq.incrementAndGet(), versionId,   // ★ 本步新增：审计追加行为行（原 2 参版无——步骤 3 起状态机动作一律留痕）
                    actor, action, diff, LocalDateTime.now()));
            return updated;
        });
    }

    /** ★ 本步新增：指定 Prompt 上一个 published 版本（回滚目标；排除正在被回滚的版本）。 */
    public Mono<PromptVersion> findPreviousPublished(String promptId, String excludeVersionId) {
        return Mono.fromCallable(() -> versions.values().stream()
                .filter(v -> v.promptId().equals(promptId))
                .filter(v -> "published".equals(v.status()))
                .filter(v -> !v.id().equals(excludeVersionId))
                .max(Comparator.comparingInt(PromptVersion::versionNo))   // 版本号严格递增 → max = 距今最近的一次发布
                .orElseThrow(() -> new IllegalStateException(
                        "无可回滚版本: " + promptId + "（之前没有已发布版本）")));
    }

    /** ★ 本步新增：全量审计记录查询（管理端点 /audit 的数据源）。 */
    public Mono<List<PromptChange>> listChanges() {
        return Mono.fromCallable(() -> List.copyOf(auditLog));
    }
```

（`PromptChange` 是 `PromptStore` 的嵌套类型，仓储内部直接名引用无需 import；`PromptService` 消费它则需 import，见演化 2。）

**演化 2——`PromptService` 状态机改造**（`transition` 把"状态合法性"收敛到一个方法：新增状态时只改一张转移矩阵。`publish` 方法**整方法替换**为走状态机的版本；`submitForReview`/`reject`/`rollback`/`auditTrail` 为类内**新增**；`transition` 为类内**新增**私有方法）：

```java
    /** 提交审批：draft → in_review。★ 本步新增。 */
    public Mono<PromptVersion> submitForReview(String versionId, String actor) {
        return transition(versionId, "draft", "in_review", actor, "submit", "");
    }

    /**
     * 发布：需先过审批状态机（in_review → published）并移指针。
     * ★ 本步修改：原为步骤 2 直发版（draft 不经审批直接 updateStatus("published")），整方法替换为走状态机。
     */
    public Mono<PromptVersion> publish(String versionId, String actor) {
        return transition(versionId, "in_review", "published", actor, "publish", "")
                .flatMap(v -> store.setCurrentVersion(v.promptId(), v.id())
                        .thenReturn(v));   // setCurrentVersion 返回 Mono<Void>：移完指针原样交回版本对象给调用方
    }

    /** 驳回：in_review → draft。★ 本步新增。 */
    public Mono<PromptVersion> reject(String versionId, String actor) {
        return transition(versionId, "in_review", "draft", actor, "reject", "");
    }

    /** 回滚：published → rolled_back，指针切回上一个 published 版本（秒级）。★ 本步新增。 */
    public Mono<PromptVersion> rollback(String versionId, String actor) {
        return transition(versionId, "published", "rolled_back", actor, "rollback", "")
                .flatMap(v -> store.findPreviousPublished(v.promptId(), v.id())
                        .flatMap(prev -> store.setCurrentVersion(v.promptId(), prev.id())
                                .thenReturn(prev)));
    }

    /** 全量审计记录（submit/publish/reject/rollback 各有 actor+时间）。★ 本步新增。 */
    public Mono<List<PromptChange>> auditTrail() {
        return store.listChanges();
    }

    /** 状态机核心：只有 from 状态匹配才允许转移到 to（非法转移显式拒绝，见本步状态机图）。★ 本步新增。 */
    private Mono<PromptVersion> transition(String versionId, String from, String to,
                                           String actor, String action, String diff) {
        return store.findVersion(versionId)
                .flatMap(v -> {
                    if (!from.equals(v.status())) {
                        return Mono.error(new IllegalStateException(
                                "非法状态转移: %s -> %s（当前 %s）".formatted(from, to, v.status())));
                    }
                    return store.updateStatus(versionId, to, actor, action, diff);
                });
    }
```

（import 补 `java.util.List` 与 `demo.demo05.controlplane.store.PromptStore.PromptChange`——审计 record 是 PromptStore 的嵌套类型，编排类跨功能目录引用必须 import。）

**关键点解读（状态机）**：
- `transition` 把"状态合法性"收敛到一个方法：`draft` 未审批直接 `publish` 会被拒绝（draft→published 无转移），这是本步验证的断言对象。
- `rollback` 是两段式：先把本版本置为 `rolled_back`，再把指针移到**上一个 published 版本**。注意顺序——如果先移指针再改状态，中间态会同时有两个"当前版本"；生产态这两步在同一事务里。
- `findPreviousPublished` 把回滚目标查找下沉到存储类——SQL 里一个 ORDER BY + LIMIT 的事（§6.1），不该在服务层全量拉回来过滤。

**演化 3——`PromptAdminController` 类内追加四端点**（每个方法完整代码；import 补 `demo.demo05.controlplane.store.PromptStore.PromptChange`）：

```java
    /** ★ 本步新增：提交审批端点。 */
    @PostMapping("/versions/{versionId}/review")
    public Mono<PromptVersion> submitForReview(@PathVariable String versionId,
                                               @RequestBody ActorRequest actor) {
        return promptService.submitForReview(versionId, actor.actor());
    }

    /** ★ 本步新增：驳回端点。 */
    @PostMapping("/versions/{versionId}/reject")
    public Mono<PromptVersion> reject(@PathVariable String versionId,
                                      @RequestBody ActorRequest actor) {
        return promptService.reject(versionId, actor.actor());
    }

    /** ★ 本步新增：回滚端点。 */
    @PostMapping("/versions/{versionId}/rollback")
    public Mono<PromptVersion> rollback(@PathVariable String versionId,
                                        @RequestBody ActorRequest actor) {
        return promptService.rollback(versionId, actor.actor());
    }

    /** ★ 本步新增：审计查询端点。 */
    @GetMapping("/audit")
    public Mono<List<PromptChange>> audit() {
        return promptService.auditTrail();
    }
```

**✅ 立即验证**（承接步骤 2：general-main-system 已有 v1/v2 两个 published 版本）：

```bash
# ① 发 v3 草稿
curl -X POST http://localhost:8081/demo05/controlplane/prompts/general-main-system/draft \
  -H "Content-Type: application/json" \
  -d '{"content":"你是通用助手（v3：增加追问澄清话术）","createdBy":"op-zhangsan","changeReason":"话术升级"}'
# 预期：versionNo=3，status=draft（记下返回的 id）

# ② draft 未审批直接 publish → 被状态机拒绝
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v3的id}/publish \
  -H "Content-Type: application/json" -d '{"actor":"op-lisi"}'
# 预期：HTTP 500；应用日志出现——
#   非法状态转移: in_review -> published（当前 draft）
# （IllegalStateException 的 message 默认不回显在响应体，以应用日志为准）

# ③ 走正门：review → publish
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v3的id}/review \
  -H "Content-Type: application/json" -d '{"actor":"op-zhangsan"}'
# 预期："status":"in_review"
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v3的id}/publish \
  -H "Content-Type: application/json" -d '{"actor":"op-lisi"}'
# 预期："status":"published"

# ④ 查审计
curl http://localhost:8081/demo05/controlplane/prompts/audit
```

预期输出（JSON 原文节选；本步产生的记录——审计从本步才开始记账，步骤 2 的直发不在账上）：

```json
[{"id":1,"versionId":"…v3的id…","actor":"op-zhangsan","action":"submit","diff":"","at":"2026-09-05T10:05:00.123456"},{"id":2,"versionId":"…v3的id…","actor":"op-lisi","action":"publish","diff":"","at":"2026-09-05T10:05:30.654321"}]
```

失败排查：② 竟成功 → 状态机校验缺失（检查 `transition` 的 from 匹配）；audit 为空 → `updateStatus` 的审计参数没用新签名（旧 2 参方法残留）；④ 编译错误 → `listChanges` 返回类型或 `List.copyOf(auditLog)` 漏写。

### 步骤 4：审批全流程贯通（纯验证，无新代码）

**为什么**：端点与管理方法在步骤 2/3 已集齐（零提前的自然结果），本步把"治理闭环"完整走一遍——**版本化 → 审批 → 下发生效 → 回滚 → 数据面切回**。这条链是验收标准第 1 条的实测形态。

**✅ 立即验证**（全流程，操作对象换成 travel-main-system——它还没有任何控制面版本）：

```bash
# ① v1 草稿 → review → publish
curl -X POST http://localhost:8081/demo05/controlplane/prompts/travel-main-system/draft \
  -H "Content-Type: application/json" \
  -d '{"content":"你是旅游助手（控制面 v1），根据用户提供的信息，给用户提供解答。回答带【TR-v1】。","createdBy":"op-zhangsan","changeReason":"旅游线首版"}'
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v1id}/review \
  -H "Content-Type: application/json" -d '{"actor":"op-zhangsan"}'
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v1id}/publish \
  -H "Content-Type: application/json" -d '{"actor":"op-lisi"}'
```

```bash
# ② ≤30s 后数据面用上新提示词（Pull 生效预算 = 指针已移 + 一次轮询）
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-cp3","message":"用一句话介绍你自己","enabledTools":[]}'
# 预期：delta 出现【TR-v1】；日志出现"Prompt 更新生效: travel-main-system v1"

# ③ v2 草稿 → review → publish（制造"可回滚的上一版"）
curl -X POST http://localhost:8081/demo05/controlplane/prompts/travel-main-system/draft \
  -H "Content-Type: application/json" \
  -d '{"content":"你是旅游助手（控制面 v2，改坏了）。回答带【TR-v2】。","createdBy":"op-zhangsan","changeReason":"实验话术"}'
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v2id}/review \
  -H "Content-Type: application/json" -d '{"actor":"op-zhangsan"}'
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v2id}/publish \
  -H "Content-Type: application/json" -d '{"actor":"op-lisi"}'

# ④ 回滚 v2：published → rolled_back，指针切回 v1（秒级，无需重新部署）
curl -X POST http://localhost:8081/demo05/controlplane/prompts/versions/{v2id}/rollback \
  -H "Content-Type: application/json" -d '{"actor":"op-lisi"}'
# 预期："status":"rolled_back"；返回体其余字段不变（旧版本记录保留，不删除）

# ⑤ 数据面切回旧提示词（≤30s）
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-cp4","message":"用一句话介绍你自己","enabledTools":[]}'
# 预期：delta 回到【TR-v1】；日志"Prompt 更新生效: travel-main-system v1"

# ⑥ 审计全查：travel 线五次动作全留痕
curl http://localhost:8081/demo05/controlplane/prompts/audit
# 预期：travel-main-system 5 条（submit/publish ×2 + rollback 1），action 与 actor 一一对应
```

**全流程断言表**：

| # | 断言 | PASS 判据 |
|---|------|----------|
| 1 | 发布生效预算 | publish 后 ≤30s 对话用新提示词（无需重启应用） |
| 2 | 回滚 = 移动指针 | rollback 后 ≤30s 数据面回到旧内容；旧版本记录仍在（`rolled_back`，不删除） |
| 3 | 审计完整 | 每次状态变更都有 actor+时间；步骤 2 的直发（无状态机时期）不在账上 |
| 4 | 版本号独立递增 | travel-main-system 与 general-main-system 各自从 1 计数，互不干扰 |

失败排查：② 不生效 → `merge` 的版本比对条件写反（`>` 写成 `<`）或 `@Scheduled` 未跑；⑤ 切不回 → `setCurrentVersion` 指针未生效或 `findPreviousPublished` 排除条件写错；⑥ 缺 rollback 记录 → `rollback` 两段式的 `transition` 调用漏了。


### 步骤 5：Experiment 登记——灰度的控制面落点（消费在 07）

**为什么此刻建**：07 篇灰度发布要"随 Pull 通道下发实验"——v3 先把**登记与下发**打通（现在不做，07 篇就得回头改控制面）。**红线（对照 [00-需求分析与架构设计 §8.1] 时间表 07 行）**：分桶**消费**类（按用户落桶、按桶取版本的 `ExperimentBucketService`、`PromptResolver` 升 3 参）属于 07 篇，本篇**零引入**——本步只到"实验可登记、GET /experiments 可见"为止。

**先答三问（Experiment + ExperimentRegistry）**：①它们是干什么的？——`Experiment` 是灰度实验登记（"哪些流量桶用哪个版本内容"的映射表，`promptId` 指明实验作用于哪个 Prompt）；`ExperimentRegistry` 是实验登记表（create/rollback/active 三个动作的内存存储）。②为什么此刻需要？——07 篇要经 HTTP 拉实验清单，控制面落点先行；`GET /experiments` 端点就是未来数据面拉取的同一契约。③为什么这么写？——桶规则用 `from-to` 闭区间映射版本内容（"0-4"→v2、"5-99"→对照组）而非逐桶列表：实验按比例粗分，区间表达紧凑且校验简单（区间连续即覆盖率 100%）；`active()` 在**读取侧**过滤 `status=active`：回滚实验立即从下发通道消失（数据面回到基线版本），回滚语义落在"查询过滤"而不是"删除数据"——数据永远只增不改状态之外的字段，审计可回放。实验登记为什么独立成类而不塞进 PromptService？——实验生命周期（创建/回滚）与 Prompt 版本状态机是两个变更轴，混在一起服务类会膨胀；独立后 07 篇灰度深化只动这一个类。落位：`ExperimentRegistry` 落 `controlplane/registry/`——后缀 Registry 与目录名逐字对应（仓储目录按后缀收口：版本/配置库进 `store/`、登记表进 `registry/`）；`Experiment` 是登记表的"行"，以**嵌套 record** 定义在 `ExperimentRegistry` 类体内（`registry/` 目录只放 `*Registry.java`——目录名即清单，点开就知道里面全是登记表），消费方经 `ExperimentRegistry.Experiment` 引用。

`demo/demo05/controlplane/registry/ExperimentRegistry.java`（实验登记表；`Experiment` 登记行以嵌套 record 定义在类体头部）：

```java
package demo.demo05.controlplane.registry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/** 实验登记表（内存）。生产态随 Prompt 一并入库（§6.1），GET /experiments 契约不变。 */
@Component
public class ExperimentRegistry {

    /** 灰度实验登记：按桶区间映射版本内容（07 篇灰度发布的控制面落点）。
     *  嵌套 record：登记行的唯一所有者是本登记表（registry/ 目录只放 *Registry.java——后缀-目录一致性）。 */
    public record Experiment(String id, String promptId, List<BucketRule> bucketRules,
                             int allocatedPercent, String status) {

        /** 桶规则："0-4"→v2 内容、"5-99"→对照组内容。 */
        public record BucketRule(int from, int to, String versionContent) {}
    }

    private final Map<String, Experiment> store = new ConcurrentHashMap<>();

    public Mono<Experiment> create(String id, String promptId, List<Experiment.BucketRule> bucketRules,
                                   int allocatedPercent) {
        return Mono.fromCallable(() -> {
            // 同 id 拒绝：实验 id 是灰度生效判据，重名 = 数据面行为不可预测
            if (store.containsKey(id)) {
                throw new IllegalStateException("实验已存在: " + id);
            }
            // List.copyOf 固化入参：登记后的桶规则不可被调用方绕过登记表篡改
            Experiment exp = new Experiment(id, promptId, List.copyOf(bucketRules), allocatedPercent, "active");
            store.put(id, exp);
            return exp;
        });
    }

    /** 回滚实验：状态置 rolled_back；数据面拉取时实验失效（回到基线版本）。 */
    public Mono<Experiment> rollback(String id) {
        return Mono.fromCallable(() -> {
            Experiment exp = store.get(id);
            if (exp == null) {
                throw new IllegalArgumentException("实验不存在: " + id);
            }
            // 回滚 = 状态翻转，规则保留：留痕（审计要能查"曾经灰度过什么"），不是物理删除
            Experiment rolled = new Experiment(exp.id(), exp.promptId(), exp.bucketRules(),
                    exp.allocatedPercent(), "rolled_back");
            store.put(id, rolled);
            return rolled;
        });
    }

    /** 生效中的实验清单（status=active）：回滚的实验从这里消失——数据面拉不到即回到基线版本（读取侧过滤的回滚语义）。 */
    public Mono<List<Experiment>> active() {
        return Mono.fromCallable(() -> store.values().stream()
                .filter(e -> "active".equals(e.status()))
                .toList());
    }
}
```

`demo/demo05/controlplane/controller/PromptAdminController.java` **类内追加**（构造器追加 `ExperimentRegistry experiments` 字段与参数——既有 1 参构造器 `PromptAdminController(PromptService)` 扩为双参；三端点与请求体 record 完整代码。为什么 GET 端点直接注入 ExperimentRegistry 而不是绕道 PromptService？——实验清单的权威来源就是登记表，管理核对与未来数据面拉取走同一契约，无需经手版本库服务）：

先改这一处装配缝（字段 + 2 参构造器；`PromptService promptService` 原样保留）：

```java
    private final PromptService promptService;
    private final ExperimentRegistry experiments;   // ★ 本步新增：实验登记表（registry/ 角色域；本类前几版构造器只注 promptService）

    public PromptAdminController(PromptService promptService,
                                 ExperimentRegistry experiments) {   // ★ 本步修改：原为 (PromptService) 单参构造器——追加实验登记表入参
        this.promptService = promptService;
        this.experiments = experiments;   // ★ 本步新增
    }
```

再类内追加三端点与请求体 record：

```java
    /** 创建灰度实验：作用于 promptId，桶区间 → 版本内容映射（"0-4"→v2 内容、"5-99"→对照组内容）。★ 本步新增。 */
    @PostMapping("/experiments")
    public Mono<Experiment> createExperiment(@RequestBody CreateExperimentRequest req) {
        return experiments.create(req.id(), req.promptId(), req.bucketRules(), req.allocatedPercent());
    }

    /** ★ 本步新增：回滚实验端点（实验从 active 清单消失，数据面回到基线版本）。 */
    @PostMapping("/experiments/{id}/rollback")
    public Mono<Experiment> rollbackExperiment(@PathVariable String id) {
        return experiments.rollback(id);
    }

    /** 生效中的实验清单（status=active；07 篇数据面将经 HTTP 消费同一契约，本篇仅登记与核对）。★ 本步新增。 */
    @GetMapping("/experiments")
    public Mono<List<Experiment>> activeExperiments() {
        return experiments.active();
    }

    /** ★ 本步新增：创建实验的请求体 record。 */
    public record CreateExperimentRequest(String id,
                                          String promptId,
                                          List<Experiment.BucketRule> bucketRules,
                                          int allocatedPercent) {}
```

（import 补 `demo.demo05.controlplane.registry.ExperimentRegistry` 与 `demo.demo05.controlplane.registry.ExperimentRegistry.Experiment`——controller 与 registry 是不同功能目录（跨子包），嵌套类型 import 需写全外层类名。）

**✅ 立即验证**：

```bash
# ① 创建实验
curl -X POST http://localhost:8081/demo05/controlplane/prompts/experiments \
  -H "Content-Type: application/json" \
  -d '{"id":"exp-general-greet","promptId":"general-main-system","bucketRules":[{"from":0,"to":4,"versionContent":"你是通用助手（实验组：新问候话术）。"},{"from":5,"to":99,"versionContent":"你是通用助手，处理日常问答与待办记录。（控制面下发 v1）"}],"allocatedPercent":10}'
```

预期输出（JSON 原文）：

```json
{"id":"exp-general-greet","promptId":"general-main-system","bucketRules":[{"from":0,"to":4,"versionContent":"你是通用助手（实验组：新问候话术）。"},{"from":5,"to":99,"versionContent":"你是通用助手，处理日常问答与待办记录。（控制面下发 v1）"}],"allocatedPercent":10,"status":"active"}
```

```bash
# ② GET 可见
curl http://localhost:8081/demo05/controlplane/prompts/experiments
# 预期：数组含 exp-general-greet（status=active）

# ③ 回滚实验 → 从 active 清单消失（未来数据面回到基线版本）
curl -X POST http://localhost:8081/demo05/controlplane/prompts/experiments/exp-general-greet/rollback
curl http://localhost:8081/demo05/controlplane/prompts/experiments
# 预期：空数组 []（读取侧过滤，数据未删除）
```

失败排查：① 报"实验已存在" → 同 id 重复创建（幂等由调用方保证，换 id）；② 为空 → `active()` 的 `status` 过滤条件写错；③ 编译错误 → controller 没注入 `ExperimentRegistry`（构造器漏改）。

**时间表自检（零提前）**：全篇到此为止，`ExperimentBucketService`、`PromptResolver` 的 3 参 `resolve`、按 userId 分桶的任何代码——0 命中。Experiment 的 `bucketRules` 只被**登记、下发、按 active 过滤**，从未被消费。

### 步骤 6：policy 控制面——策略集中与 SSE 推送（控制面侧）

**先答三问（policy 域总起）**：①为什么策略要走 Push 而不是像配置那样 Pull？——策略里混着**安全与预算类规则**（某助手线配额烧穿了要立刻停），30 秒轮询窗口就是 30 秒的损失窗口；而策略变更频率低，Push 的常驻订阅成本可以接受——时效与频率的权衡就是 ADR-003。②Push 协议的命门是什么？——**版本单调**：乱序到达（先发后至）的旧推送必须被拒收，否则一次网络重排就能把新策略改回旧的。学习态 loopback 自环天然有序，但校验代码**现在就写**（步骤 7）——生产态换跨进程 SSE 后网络重排是必然事件（ADR-010），拆分时不该补写消费方逻辑。③怎么替换才安全？——路由表放 `AtomicReference` **整体替换**：进行中的请求用旧表跑完，新请求用新表，永远读不到"改了一半"的路由表（02 篇 `ModelRouter` 已预埋此结构）。域内结构与 prompt 域对称两件套：**`PolicyStore`（store/，版本号+全表+审计账本+变更事件组装）+ `PolicyService`（service/，Sinks 广播流+编排）**——存储可替换（生产态换 JDBC）、广播通道稳定（Sinks），两个变更轴分开。

本步建控制面侧（`PolicyStore` 策略存储、`PolicyService` 广播编排、`PolicyAdminController` 管理与订阅端点）；网关订阅侧（消费端）步骤 7 接线——先让控制面能发，再让数据面来收。

**先答三问（PolicyStore 及其嵌套 record）**：①它是干什么的？——policy 域的内存仓储：全局版本号、当前全表快照、审计账本三张"内存表"，外加一个**原子变更入口 `commitUpdate`**（发号→合并全表→落表→审计→组装下发事件，同一方法内完成——对称 `PromptStore.updateStatus` 的"状态+审计同方法"，生产态对应同一事务）。四个嵌套 record 与它同体：`RoutePolicy` 单条路由策略四元组（策略表的"行"，对称 `PromptVersion` 之于版本表）、`PolicyUpdate` SSE 下发事件（版本号+全表快照+时间戳，唯一组装点就是 commitUpdate）、`PolicyChange` 审计行（对称 PromptChange，生产态落 `policy_change` 表）、`PolicyView` 读视图（版本号+全表）。②为什么此刻需要？——"策略集中+审计"是本迭代明确需求（v2 痛点四）；存储与编排分家后，§6.1 生产态换 JDBC 时 `PolicyStore` 就是替换点（schema 已含 `policy_change` 表）。③为什么这么写？——`keyEnvVar` 而非明文 key：**密钥永不下发**，只下发"去哪拿"的指针（网关运行时读环境变量，02 篇步骤 7 已如此）；`AtomicLong` 版本只增不减（推送协议命门，ADR-010）；**全表快照而非单条增量**：运营改一条，控制面合并进全表再发——消费方整体替换、天然幂等（重放同版本无副作用）、无需感知"单条"语义；字段名与网关侧消费 DTO 对齐（步骤 7），消费方零转换。落位：`store/` 聚合目录（类名后缀 Store 是第二层角色词，不携带第一层固定后缀词）；四个嵌套 record 跟随其唯一所有者，不设顶层文件。

`demo/demo05/controlplane/store/PolicyStore.java`（内存策略仓储；`RoutePolicy`/`PolicyUpdate`/`PolicyChange`/`PolicyView` 以嵌套 record 定义在类体头部）：

```java
package demo.demo05.controlplane.store;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/**
 * 策略内存仓储：版本号 + 全表快照 + 审计账本 + 变更事件组装。
 * 生产态换 JDBC 实现时本类即替换点（§6.1，policy_change 表已在上文 schema）。
 */
@Component
public class PolicyStore {

    /** 单条路由策略：某助手线的模型供应商四元组（字段名与网关消费 DTO 对齐，SSE JSON 直读零转换）。
     *  嵌套 record：策略表的"行"跟随表本身（对称 PromptStore.PromptVersion——store/ 只放 *Store.java）。 */
    public record RoutePolicy(String supplier, String modelName, String endpoint, String keyEnvVar) {}

    /** 下发事件：版本号 + 全表快照（不是单条增量——快照式下发无漂移，消费方整体替换）。
     *  嵌套 record：唯一组装点是本仓储的 commitUpdate。 */
    public record PolicyUpdate(long version, Map<String, RoutePolicy> routes, Instant at) {}

    /** 审计记录：谁（actor）对哪条助手线策略做了什么（action）。与 Prompt 域 PromptChange 同构。
     *  嵌套 record：审计行跟随账本所有者（生产态落 policy_change 表，§6.1）。 */
    public record PolicyChange(long version, String assistantLine, String actor,
                               String action, RoutePolicy route, Instant at) {}

    /** 读视图：版本号 + 全表（version 与 routes 在同一方法内读取 = 同一时刻一致快照）。 */
    public record PolicyView(long version, Map<String, RoutePolicy> routes) {}

    /** 全局版本号：单调递增，只增不减（推送协议的命门，ADR-010）。 */
    private final AtomicLong version = new AtomicLong(0);

    /** 当前生效全表（快照式维护）。 */
    private final AtomicReference<Map<String, RoutePolicy>> current = new AtomicReference<>(Map.of());

    /** 审计账本（内存；生产态落 policy_change 表，§6.1）。 */
    private final CopyOnWriteArrayList<PolicyChange> auditLog = new CopyOnWriteArrayList<>();

    /** 原子变更入口：发号 → 合并全表 → 落表 → 审计 → 组装快照事件（同一方法 = 生产态同一事务）。
     *  单条更新合并进全表再快照下发（消费方整体替换，不感知"单条"概念）。 */
    public Mono<PolicyUpdate> commitUpdate(String assistantLine, RoutePolicy route, String actor) {
        return Mono.fromCallable(() -> {
            long v = version.incrementAndGet();
            Map<String, RoutePolicy> next = new HashMap<>(current.get());
            next.put(assistantLine, route);
            Map<String, RoutePolicy> snapshot = Map.copyOf(next);
            current.set(snapshot);

            Instant at = Instant.now();
            auditLog.add(new PolicyChange(v, assistantLine, actor, "update", route, at));
            return new PolicyUpdate(v, snapshot, at);
        });
    }

    /** 读视图（GET /routes 与心跳对账的数据源）。 */
    public Mono<PolicyView> view() {
        return Mono.fromCallable(() -> new PolicyView(version.get(), current.get()));
    }

    /** 全量审计记录查询。 */
    public Mono<List<PolicyChange>> listChanges() {
        return Mono.fromCallable(() -> List.copyOf(auditLog));
    }
}
```

**先答三问（PolicyService）**：①它是干什么的？——policy 域的编排主类：持有 SSE 广播流，把"策略变更"转成"即时推送"，并对 controller 提供唯一门面（变更/订阅/视图/审计四个入口）。②为什么此刻需要？——"策略集中+即时下发"本迭代的落点就是它；没有它，路由策略继续散在网关内存里（v2 痛点四）。③为什么它看起来"薄"（大部分方法一行转发 `PolicyStore`）？——**薄是设计出来的**：存储与审计已下沉 `PolicyStore`（可整体换 JDBC），本类只留**广播流**这个传输职责——`Sinks.many().replay().limit(100)` 让新订阅者（含重启后的网关）自动补发最近 100 条，版本单调校验按序应用后路由表自动恢复，这正是 §6.2 生产态"服务端重放缓冲"支柱的学习态预演；存储会换实现而广播通道稳定，两个变更轴分开后各自演化互不牵连。`tryEmitNext` 推送无订阅者也不报错（广播安全空转）。

`demo/demo05/controlplane/service/PolicyService.java`（编排+广播；状态与审计全部经 `PolicyStore`）：

```java
package demo.demo05.controlplane.service;

import java.time.Instant;
import java.util.List;

import demo.demo05.controlplane.store.PolicyStore;                     // 跨功能目录：策略仓储在 store/ 子包
import demo.demo05.controlplane.store.PolicyStore.PolicyChange;        // 嵌套类型：审计行跟随账本所有者
import demo.demo05.controlplane.store.PolicyStore.PolicyUpdate;        // 嵌套类型：下发事件（唯一组装点在仓储）
import demo.demo05.controlplane.store.PolicyStore.PolicyView;          // 嵌套类型：读视图
import demo.demo05.controlplane.store.PolicyStore.RoutePolicy;         // 嵌套类型：策略表的"行"

import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 路由策略编排：SSE 广播 + 变更/视图/审计门面（状态与审计全部下沉 PolicyStore）。
 * 学习态经 loopback SSE 推给网关（步骤 7）；生产态同一订阅代码改指 policy-service 进程（§6.2）。
 */
@Service
public class PolicyService {

    /** SSE 广播流：replay(100) 让新订阅者补发最近事件（网关重启后按版本单调自动恢复）。 */
    private final Sinks.Many<PolicyUpdate> broadcast = Sinks.many().replay().limit(100);

    private final PolicyStore store;

    public PolicyService(PolicyStore store) {
        this.store = store;
    }

    /** 运营侧改某助手线路由：仓储原子提交（发号+合并+审计），变更事件即时广播。 */
    public Mono<PolicyUpdate> updateRoutes(String assistantLine, RoutePolicy route, String actor) {
        return store.commitUpdate(assistantLine, route, actor)
                .doOnNext(broadcast::tryEmitNext);
    }

    /** SSE 订阅端点的数据源（PolicyAdminController 的 GET /stream 契约）。 */
    public Flux<PolicyUpdate> stream() {
        return broadcast.asFlux();
    }

    /** 当前生效视图：版本号 + 全表一次拿全（组合逻辑下沉仓储——version 与 routes 同一方法内读取）。 */
    public Mono<PolicyView> currentView() {
        return store.view();
    }

    /** 全量审计记录（submit/publish 类操作各有 actor+时间）。 */
    public Mono<List<PolicyChange>> auditTrail() {
        return store.listChanges();
    }
}
```

`demo/demo05/controlplane/controller/PolicyAdminController.java`（策略管理端点 + SSE 订阅契约端点；生产态 = policy-service 的 HTTP API，路径与语义不变）：

```java
package demo.demo05.controlplane.controller;

import java.util.List;

import demo.demo05.controlplane.service.PolicyService;
import demo.demo05.controlplane.store.PolicyStore.PolicyChange;    // 嵌套类型：审计行在 store/ 子包（跟随账本所有者）
import demo.demo05.controlplane.store.PolicyStore.PolicyUpdate;    // 嵌套类型：下发事件在 store/ 子包（唯一组装点在仓储）
import demo.demo05.controlplane.store.PolicyStore.PolicyView;      // 嵌套类型：读视图在 store/ 子包
import demo.demo05.controlplane.store.PolicyStore.RoutePolicy;     // 嵌套类型：策略表的"行"在 store/ 子包

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 策略端点：PUT/GET /routes 与 GET /audit 是管理面；GET /stream 是数据面订阅契约
 * （生产态随 policy-service 独立进程暴露，路径与语义不变，见 §6.3）。
 */
@RestController
@RequestMapping("/demo05/controlplane/policies")
public class PolicyAdminController {

    private final PolicyService policyService;

    public PolicyAdminController(PolicyService policyService) {
        this.policyService = policyService;
    }

    @PutMapping("/routes")
    public Mono<PolicyUpdate> updateRoutes(@RequestBody UpdateRequest req) {
        return policyService.updateRoutes(req.assistantLine(),
                new RoutePolicy(req.supplier(), req.modelName(), req.endpoint(), req.keyEnvVar()),
                req.actor());
    }

    /** 当前生效全表（含版本号）——人工核对数据面是否跟上。 */
    @GetMapping("/routes")
    public Mono<PolicyView> current() {
        return policyService.currentView();
    }

    /** 数据面 Push 契约：SSE 长连接订阅（学习态网关 loopback 自环订阅，步骤 7）。 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<PolicyUpdate>> stream() {
        return policyService.stream()
                .map(u -> ServerSentEvent.<PolicyUpdate>builder(u).build());
    }

    @GetMapping("/audit")
    public Mono<List<PolicyChange>> audit() {
        return policyService.auditTrail();
    }

    public record UpdateRequest(String assistantLine, String supplier, String modelName,
                                String endpoint, String keyEnvVar, String actor) {}
}
```

**关键点解读（为什么组合视图 `view()` 下沉在 `PolicyStore`，而不是在 Web 层拼）**：`GET /routes` 要同时返回"版本号 + 路由全表"两个信息。响应式的直觉陷阱是在控制器里拼装——先取路由表再单独取版本号，而把两个 Mono 的同步值拼到一起会诱使人写下 `block()`，这在 WebFlux EventLoop 上是铁律级禁止。正确解法是**把组合逻辑下沉到持有状态的仓储层**：`PolicyStore.view()` 一次返回组合 DTO（`version` 与 `routes` 在同一个 `fromCallable` 里读取，天然是同一时刻的一致快照——比在 Web 层先后取两个值更正确，不是更将就；`PolicyService.currentView()` 只做一行转发）。以后写端点遇到"要同时返回两个来源的数据"，第一反应是组合 DTO（或 `Mono.zip`），永远不是 block。

**✅ 立即验证**（此刻网关侧还没有订阅者——控制面对着空气广播，应当**安全空转**：不报错、不堆积、不阻塞，这本身就是断言）：

```bash
# ① 修改 travel 线路由策略（触发 Push：版本+1、快照组装、审计入账、SSE 广播）
curl -X PUT http://localhost:8081/demo05/controlplane/policies/routes \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","supplier":"ollama","modelName":"qwen2.5:7b","endpoint":"http://localhost:11434/v1","keyEnvVar":"OLLAMA_API_KEY","actor":"op-lisi"}'
```

预期输出（JSON 原文——**同步**返回，版本化与广播即时完成，无轮询延迟）：

```json
{"version":1,"routes":{"travel":{"supplier":"ollama","modelName":"qwen2.5:7b","endpoint":"http://localhost:11434/v1","keyEnvVar":"OLLAMA_API_KEY"}},"at":"2026-09-05T10:10:00.123456Z"}
```

```bash
# ② 核对当前生效全表与审计
curl http://localhost:8081/demo05/controlplane/policies/routes
# 预期：{"version":1,"routes":{"travel":{…同上…}}}
curl http://localhost:8081/demo05/controlplane/policies/audit
# 预期：[{"version":1,"assistantLine":"travel","actor":"op-lisi","action":"update","route":{…},"at":"…"}]

# ③ SSE 契约端点冒烟（手动订阅一次，2 秒后 Ctrl+C；replay 缓冲会把 v1 事件补发出来）
curl -s -N --max-time 2 http://localhost:8081/demo05/controlplane/policies/stream
# 预期输出（SSE 帧）：
# data:{"version":1,"routes":{"travel":{…}},"at":"2026-09-05T10:10:00.123456Z"}

# ④ 应用日志：无"路由策略更新生效"——网关尚未订阅，广播空转（无订阅者也不报错）
```

失败排查：① version 不是 1 → 有历史操作未清（`AtomicLong` 从 0 起计数，重启即复位——学习态的约定，生产态落库后不复位）；② `routes` 缺其他助手线 → `commitUpdate` 里 `next` 没从 `current.get()` 起底（丢了合并语义）；③ 收不到 SSE 帧 → produces 没设 `TEXT_EVENT_STREAM` 或 `ServerSentEvent.builder` 包装修漏写；④ 日志报编译错 `PolicyChange cannot find symbol` → `PolicyService`/controller 漏 import `store` 包嵌套类型（写全外层类名 `PolicyStore.PolicyChange`）。

### 步骤 7：网关订阅侧——PolicyRouteRefreshService 版本单调

**为什么**：02 篇 `ModelRouter.applyRoutes` 写好了却无人调用（注释里写着"v3 起由 policy 下发"）；本步的类就是那个"谁"。**先答三问（PolicyRouteRefreshService）**：①它是干什么的？——Push 通道的数据面落点：SSE 订阅控制面的 `/policy/stream`，校验后把路由表交给 ModelRouter。它**不 import controlplane 任何类**——推送事件用本地 record `PolicySnapshot` 承接，契约 = JSON 字段名（`version`/`routes` + `RoutePolicy` 四字段与网关 `RouteSpec` 同名同序，Jackson 直接反序列化成 `RouteSpec`，零转换代码）。②为什么此刻需要？——步骤 6 控制面能发了，数据面还没人收——接缝的最后一块。③为什么这么写？——版本单调两道闸：先 `<=` 拒收旧推送（乱序/重放——生产态跨进程网络下必然出现，ADR-010；学习态订阅建立时 replay 缓冲补发的旧事件同样会被它按序消化），再 CAS 抢占防并发重复应用；两道都过才 `applyRoutes` 整体替换。易错点：把单调校验写进 ModelRouter 就错位了——路由器只管"按表路由"，下发协议的卫生归订阅者管。落位：原名 `PolicyRouteRefresher`——Refresher 是动词型角色后缀，为一个角色单开目录不如给它改个名：挂上 `Service` 后缀落 `gateway/service/`（与 ModelRouter 同包）；注解随角色用 `@Service`（组件扫描等价，`@Component` 亦可）。

`demo/demo05/gateway/service/PolicyRouteRefreshService.java`（02 篇预埋的 `applyRoutes` 缝在此接通；gateway 与 platform 一样，对 controlplane 零 Java 依赖，只走 HTTP）：

```java
package demo.demo05.gateway.service;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import demo.demo05.gateway.client.PolicyStreamClient;
import reactor.core.publisher.Flux;

/**
 * Push 通道数据面落点：SSE 订阅 + 版本单调拒收旧推送（ADR-010）+ ModelRouter 原子替换路由表。
 * 不 import controlplane 任何类——契约 = JSON 字段名（本地 PolicySnapshot record）。
 * 命名：动词型角色 Refresher 改挂业界惯例的 Service 后缀落 service/，订阅编排是网关的"业务动作"。
 */
@Service
public class PolicyRouteRefreshService {

    private static final Logger log = LoggerFactory.getLogger(PolicyRouteRefreshService.class);

    /** 控制面 /policy/stream 推送事件的本地 DTO（routes 值直接反序列化为同包 RouteSpec）。 */
    public record PolicySnapshot(long version, Map<String, ModelRouter.RouteSpec> routes) {}

    // ★ 本步修改：原为 WebClient webClient 字段——换注入的声明式客户端（跨包通信一律 @HttpExchange，装配在 PolicyClientConfig）
    private final PolicyStreamClient policyStream;
    private final ModelRouter modelRouter;

    /** 数据面已应用的最大版本号（单调防线：旧推送一律拒收）。 */
    private final AtomicLong lastVersion = new AtomicLong(0);

    // ★ 本步修改：原为 (WebClient.Builder, ModelRouter) 构造器（内部 baseUrl 自建）——换直注现成客户端 Bean
    public PolicyRouteRefreshService(PolicyStreamClient policyStream, ModelRouter modelRouter) {
        this.policyStream = policyStream;
        this.modelRouter = modelRouter;
    }

    /** 应用就绪后才建立订阅：避开启动早期控制面尚未就绪的连接失败（失败分支有 warn，断开由 §6.2 重连语义接管）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void subscribe() {
        // ★ 本步修改：原为 webClient.get().uri(...).retrieve().bodyToFlux(...) 手写调用链——换接口方法调用
        policyStream.stream()
                .map(ServerSentEvent::data)
                .subscribe(this::apply,
                        err -> log.warn("策略订阅断开（生产态由重连+fromVersion 补齐，§6.2）: {}",
                                err.getMessage()));
    }

    private void apply(PolicySnapshot update) {
        long last = lastVersion.get();
        if (update.version() <= last) {
            // 先发后至的旧推送：生产态跨进程下必然出现（重连重放、网络重排），必须拒收
            log.warn("拒收旧版本策略推送: v{}（当前 v{}）——乱序防护（ADR-010）", update.version(), last);
            return;
        }
        if (!lastVersion.compareAndSet(last, update.version())) {
            // 并发竞争：别的线程先应用了更新，本次放弃（下一个更大版本会覆盖）
            log.info("版本竞争失败，放弃本次应用: v{}", update.version());
            return;
        }
        modelRouter.applyRoutes(update.routes());   // 原子引用整体替换：进行中的请求用旧表跑完
        log.info("路由策略更新生效: v{}，覆盖 {} 条助手线路由", update.version(), update.routes().size());
    }
}
```

`PolicyRouteRefreshService` 注入的 `PolicyStreamClient` 还不存在——gateway 与 platform 各有各的跨包客户端（各自包内 `client/` 目录，互不共享），这是 gateway → controlplane 的 SSE 订阅接口。返回类型 `Flux<ServerSentEvent<PolicySnapshot>>` 由 `WebClientAdapter` 的 `exchangeForBodyFlux` 支撑——声明式接口对 SSE 流式订阅零妥协。

`demo/demo05/gateway/client/PolicyStreamClient.java`（绿地类）：

```java
package demo.demo05.gateway.client;

import demo.demo05.gateway.service.PolicyRouteRefreshService;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.service.annotation.GetExchange;

import reactor.core.publisher.Flux;

/**
 * 策略推送订阅客户端：gateway → controlplane 的声明式 SSE 接口。
 * 返回 Flux<ServerSentEvent<T>>——长连接订阅，事件一条条到达（非一次性响应）；
 * 本地 DTO 嵌套在消费方类体内（PolicySnapshot），契约 = JSON 字段名对齐。
 */
public interface PolicyStreamClient {

    /** 订阅策略快照推送流：控制面每发布一版推一条，断开时 Flux onError 结束（重连语义见 §6.2）。 */
    @GetExchange("/demo05/controlplane/policies/stream")
    Flux<ServerSentEvent<PolicyRouteRefreshService.PolicySnapshot>> stream();
}
```

`demo/demo05/gateway/config/PolicyClientConfig.java`（绿地类）：

```java
package demo.demo05.gateway.config;

import demo.demo05.gateway.client.PolicyStreamClient;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 策略订阅客户端装配：gateway 包内唯一知道"controlplane 在哪"的地方。
 * WebClientAdapter 响应式——SSE 长连接订阅天然是 Flux 管道；生产态改指 policy-service 只换 baseUrl。
 */
@Configuration
public class PolicyClientConfig {

    @Bean
    public PolicyStreamClient policyStreamClient() {
        WebClient webClient = WebClient.builder()
                .baseUrl("http://localhost:8081")   // 学习态单进程自环；生产态 = policy-service 独立地址
                .build();
        return HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(PolicyStreamClient.class);
    }
}
```

`PolicyUpdate` 的完整旅程（SSE 版；生产态跨进程对应图见 §6.2）：

```mermaid
sequenceDiagram
    participant OP as 运营（管理端点）
    participant PS as PolicyService<br/>(controlplane.policy)
    participant L as PolicyRouteRefreshService<br/>(gateway.service)
    participant MR as ModelRouter<br/>(gateway.service)

    OP->>PS: PUT /demo05/controlplane/policies/routes（travel 线切本地模型）
    PS->>PS: 版本+1 + 合并全表快照 + 审计入账
    PS-->>L: SSE 推送 PolicyUpdate(v=42)——loopback 长连接
    L->>L: 版本单调校验（42 > 41 通过）+ CAS 抢占
    L->>MR: applyRoutes(全表快照)——原子引用整体替换
    Note over MR: 进行中的请求用旧表跑完<br/>新请求用新表
```

> **学习态**：Push = loopback SSE 订阅（同进程自环，毫秒级；`replay(100)` 让重启后的网关补发最近事件、按版本单调自动恢复路由表）。／**生产态**：同一订阅代码把 URL 改指 policy-service 进程，断线重连/重放/心跳对账机制见 §6.2。`PolicyRouteRefreshService` 的单调校验与 `applyRoutes` 调用**一行不改**——变的只是"事件从哪个地址送来"。

**✅ 立即验证**（承接步骤 6 的 v1；应用需重启以装载本步新类）：

```bash
# ① 订阅建立后，replay 缓冲自动补发步骤 6 的事件 → 网关日志出现：
#   路由策略更新生效: v1，覆盖 1 条助手线路由

# ② 再改一次路由（reading 线）→ Push 即时生效
curl -X PUT http://localhost:8081/demo05/controlplane/policies/routes \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"reading","supplier":"openai","modelName":"gpt-4o-mini","endpoint":"https://api.openai.com/v1","keyEnvVar":"OPENAI_API_KEY","actor":"op-zhangsan"}'
# 预期（同步返回）：{"version":2,"routes":{"travel":{…},"reading":{…}},"at":"…"}

# ③ 网关日志即时确认（loopback SSE，毫秒级，无 30s 轮询）
#   路由策略更新生效: v2，覆盖 2 条助手线路由

# ④ 版本一致性核对：控制面视图的 version 应与网关日志应用的最大版本一致
curl http://localhost:8081/demo05/controlplane/policies/routes
# 预期："version":2 —— 与 ③ 的日志版本号一致
```

失败排查：② 后无"更新生效"日志 → `PolicyRouteRefreshService` 没注册为 Bean（检查 `@Service` 与包扫描根）或 `subscribe` 的 `@EventListener(ApplicationReadyEvent)` 漏写；版本没递增 → 步骤 6 的 `PolicyService`/`PolicyStore` Bean 未装配；日志报 JSON 反序列化错 → `PolicySnapshot` 字段名与 `PolicyUpdate` 的 JSON 键不一致（`version`/`routes` 逐字核对）。

### 步骤 8：config 域——Pull + 版本号

**先答三问（config 域总起）**：①配置为什么用 Pull 不用 Push？——运行时配置（工具开关、限流参数）允许秒级~30 秒级滞后，不值得为它维持常驻推送通道；量小、频低，30s 轮询的成本可以忽略——**时效要求决定通道选型**（与步骤 6 的策略正好相反，两相对照才好记）。②版本号为什么长在每个键上？——数据面比对用：新拉到的键版本 **更大才替换**，防止任何形式的旧值覆盖。③控制面挂了怎么办？——`get(key, fallback)`：缓存有值用缓存，没有用调用方给的默认值——配置拉取失败**绝不抛给业务**。

**先答三问（ConfigValue + ConfigStore）**：①它们是干什么的？——`ConfigValue` 是运行时配置的键值单元（key、value、version 三元组）；`ConfigStore` 是内存配置表 + 写入递增版本——体内只有一张 Map 与 put/all 两个存取方法，**它是仓储不是编排**，类名从习惯性的 Service 正名为 Store（与 `PromptStore` 同构）。②为什么此刻需要？——配置 Pull 协议的比对依据就是每键版本号；没有版本号，"变了才替换"退化为"每次全量覆盖"。③为什么这么写？——version 长在**键**上而非全局：数据面按键比对，一个键的旧值永远不会覆盖另一个键的新值；put 的版本号"读旧值+1"：同键重复写单调递增、永不复位（学习态 ConcurrentHashMap 下读-改-写有竞态，并发写同键可能同号，生产态由 DB 自增/乐观锁兜底——接口语义先行钉死）；value 用字符串（开关、JSON 数组、阈值都能装），类型解析留给消费方——配置消费频率低，解析一次缓存即可。落位：两者同落 `controlplane/store/`——`ConfigStore` 后缀 Store 与目录名逐字对应（判别法：给这个类起目录名，第一个想到的词是"内存配置表"（store）不是业务）；`ConfigValue` 是配置表的"行"，以**嵌套 record** 定义在 `ConfigStore` 类体内（`store/` 目录只放 `*Store.java`——目录名即清单），消费方与配置读取方都按 `ConfigStore.ConfigValue` 引用。

`demo/demo05/controlplane/store/ConfigStore.java`（`ConfigValue` 键值行以嵌套 record 定义在类体头部）：

```java
package demo.demo05.controlplane.store;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/** 内存配置表：写入递增版本，读取返回全量快照。生产态换 DB 表/配置中心时本类即替换点（§6.3）。 */
@Component
public class ConfigStore {

    /** 运行时配置键值（版本号单调递增，数据面比对用）。
     *  嵌套 record：配置表的"行"跟随表本身（store/ 目录只放 *Store.java——后缀-目录一致性）。 */
    public record ConfigValue(String key, String value, long version) {}

    private final Map<String, ConfigValue> store = new ConcurrentHashMap<>();

    /** 写入并递增版本号（同 key 重复写 → version+1，不复位）。 */
    public Mono<ConfigValue> put(String key, String value) {
        return Mono.fromCallable(() -> {
            long v = store.containsKey(key) ? store.get(key).version() + 1 : 1;
            ConfigValue cv = new ConfigValue(key, value, v);
            store.put(key, cv);
            return cv;
        });
    }

    /** 全量快照（GET /config 契约；数据面按键版本比对增量替换）。 */
    public Mono<Map<String, ConfigValue>> all() {
        return Mono.fromCallable(() -> Map.copyOf(store));
    }
}
```

`demo/demo05/controlplane/controller/ConfigAdminController.java`（配置管理端点；GET 走 `ConfigStore.all()`——管理写入、读出核对，一条链路验证到底。仓储在 `store/` 子包，import 与注入类型随之）：

```java
package demo.demo05.controlplane.controller;

import java.util.Map;

import demo.demo05.controlplane.store.ConfigStore;
import demo.demo05.controlplane.store.ConfigStore.ConfigValue;   // 嵌套类型：配置表的"行"跟随表本身（store/ 只放 *Store 顶层文件）

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Mono;

/** 配置端点（学习态运营入口，8081）。生产态 = config-service 的 HTTP API（§6.3）。 */
@RestController
@RequestMapping("/demo05/controlplane/configs")
public class ConfigAdminController {

    private final ConfigStore configStore;

    public ConfigAdminController(ConfigStore configStore) {
        this.configStore = configStore;
    }

    @PutMapping("/{key}")
    public Mono<ConfigValue> put(@PathVariable String key, @RequestBody String value) {
        // PUT 幂等：同值重复写只是版本号 +1，数据面按版本比对会跳过无变化替换
        return configStore.put(key, value);
    }

    /** 单键查询：键不存在显式 404（消费方语义 = 走 fail-safe 默认值）。 */
    @GetMapping("/{key}")
    public Mono<ConfigValue> get(@PathVariable String key) {
        return configStore.all()
                .flatMap(all -> {
                    ConfigValue v = all.get(key);
                    if (v == null) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "键不存在: " + key);
                    }
                    return Mono.just(v);
                });
    }

    /** 全量快照端点：与 GET /{key} 同源（ConfigStore.all()），供数据面拉取比对与管理端核对。 */
    @GetMapping
    public Mono<Map<String, ConfigValue>> all() {
        return configStore.all();
    }
}
```

**先答三问（ConfigResolver）**：①它是干什么的？——配置的数据面消费端：30s 定时拉取 + 版本比对缓存 + fail-safe 读取。②为什么此刻需要？——运行时配置（限流参数、工具开关）01 篇起就有潜在需求但一直没有来源；控制面就位后第一个消费场景出现。③为什么这么写？——与 PromptResolver 同一套 Pull 协议但**不抽公共基类**：两者兜底语义不同（Prompt 缓存空了要看出厂文件、看不着就拒绝；配置缓存空了用调用方默认值）——为省一点重复而强行抽象，会把两种降级语义搅在一起；重复 30 行好过错误抽象。同样不 import controlplane 任何类——本地 record `ConfigEntry` 承接响应。易错点：`get` 的 fallback 是调用方声明的"键未配置时的合理默认"，不是控制面下发的默认值。落位：`platform/resolver/`（与 PromptResolver 同一个道理——两者都是 Pull 解析角色，扎堆住在同一个目录，目录内全是 `*Resolver.java`）。

`demo/demo05/platform/resolver/ConfigResolver.java`（与 PromptResolver 同一套 Pull 协议）：

```java
package demo.demo05.platform.resolver;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import demo.demo05.platform.client.ControlPlaneClient;

/**
 * 运行时配置拉取：与 PromptResolver 同一套 Pull 协议（30s 比对版本号、本地缓存续命、fail-safe 默认值）。
 * 差别仅在兜底：配置允许"缓存也没有就用调用方默认值"——配置错了通常只是行为退化，不像 Prompt 是行为开关。
 */
@Component
public class ConfigResolver {

    private static final Logger log = LoggerFactory.getLogger(ConfigResolver.class);

    /** 控制面 /config 响应值的本地 DTO（字段名与控制面 ConfigValue 对齐）。 */
    public record ConfigEntry(String key, String value, long version) {}

    // ★ 本步修改：原为 WebClient webClient 字段——复用步骤 1 的 ControlPlaneClient（本步接口加 configs 方法，装配零改动）
    private final ControlPlaneClient controlPlane;
    private final AtomicReference<Map<String, ConfigEntry>> cache = new AtomicReference<>(Map.of());

    // ★ 本步修改：原为 (WebClient.Builder) 构造器（内部 baseUrl 自建）——换直注现成客户端 Bean
    public ConfigResolver(ControlPlaneClient controlPlane) {
        this.controlPlane = controlPlane;
    }

    @Scheduled(fixedDelay = 30_000)
    public void refresh() {
        // 与 PromptResolver 同节奏：数据面统一 30s Pull——控制面不进热路径，配置秒级时效已够
        // ★ 本步修改：原为 webClient.get().uri(...).retrieve().bodyToMono(...) 手写调用链——换接口方法调用
        controlPlane.configs()
                .subscribe(all -> {
                    merge(all);
                    log.info("配置全量同步完成，当前 {} 个键", all.size());
                },
                // 拉取失败沿用缓存：配置中心不可达绝不能拖垮数据面（fail-safe 的第一层）
                err -> log.warn("配置拉取失败，沿用本地缓存/默认值: {}", err.getMessage()));
    }

    private void merge(Map<String, ConfigEntry> fresh) {
        // 拷贝-改-整体替换：版本号只增不减，乱序到达的旧版本不会覆盖新配置
        Map<String, ConfigEntry> merged = new ConcurrentHashMap<>(cache.get());
        fresh.forEach((key, incoming) -> {
            ConfigEntry existing = merged.get(key);
            if (existing == null || incoming.version() > existing.version()) {
                merged.put(key, incoming);
                log.info("配置更新生效: {} v{}", key, incoming.version());
            }
        });
        cache.set(Map.copyOf(merged));
    }

    /** 读取运行时配置；控制面不可达 → 本地缓存；缓存也空 → 调用方默认值（绝不抛给业务）。 */
    public String get(String key, String fallback) {
        // 注意 fallback 是"调用方声明的合理默认"，不是控制面的值——键未配置时业务自己最清楚该退到哪
        ConfigEntry v = cache.get().get(key);
        return v != null ? v.value() : fallback;
    }
}
```

> **学习态**：loopback HTTP 轮询 `ConfigStore`（内存 Map）。／**生产态**：URL 改指 config-service 进程，后端换 DB 表或配置中心（如 Nacos/Apollo；需按所选组件添加依赖），`GET /config` 全量快照契约不变——"全量快照 + 每键版本号"正是对接任何配置源的最小公共契约。

**✅ 立即验证**：

```bash
# ① 写入配置（版本从 1 起）
curl -X PUT http://localhost:8081/demo05/controlplane/configs/travel.rate-limit.per-minute \
  -H "Content-Type: application/json" -d '"10"'
```

预期输出（JSON 原文）：

```json
{"key":"travel.rate-limit.per-minute","value":"\"10\"","version":1}
```

```bash
# ② GET 单键（读出核对——管理写入、读出一致，一条链路）
curl http://localhost:8081/demo05/controlplane/configs/travel.rate-limit.per-minute
# 预期：同上 JSON

# ③ 同键重复写 → 版本单调递增
curl -X PUT http://localhost:8081/demo05/controlplane/configs/travel.rate-limit.per-minute \
  -H "Content-Type: application/json" -d '"30"'
# 预期：{"key":"travel.rate-limit.per-minute","value":"\"30\"","version":2}

# ④ 不存在的键 → 显式 404
curl -s -w "\n%{http_code}\n" http://localhost:8081/demo05/controlplane/configs/no.such.key
# 预期：404（fail-safe 的 HTTP 证据：消费方对缺失键走 fallback，不炸）

# ⑤ 数据面侧观察（≤30s，30s 轮询节奏）
#   日志："配置更新生效: travel.rate-limit.per-minute v1"、"配置更新生效: travel.rate-limit.per-minute v2"
```

失败排查：版本不递增 → `put` 的 `containsKey` 分支漏读旧 version；④ 返回 200 → `ResponseStatusException` 没抛（null 检查漏写）；⑤ 无日志 → `ConfigResolver` 未注册或 `@Scheduled` 未开（查 `ChatSchedulingConfig`）。

### 步骤 9：失联演练与乱序演练（控制面故障不传染数据面）

**为什么此刻必须有演练**：学习态控制面与数据面同进程，物理上"kill 控制面"做不到；不演练，"控制面故障不传染数据面"就只是口号，直到生产态第一次故障才被验证。**演练手段 = 接口可观察出口**（全项目验证纪律：验证一律走接口——curl 打端点、看应用日志；单元测试不作为验证手段）：给被测能力装一个**注入开关**，用 curl 扳动开关，用日志与对话行为观察结果——与 08 篇 `FaultInjector` 同一思想，这里先小规模落地。学习态里这两个开关是"演练基建"；生产态它们可以被原样保留（定期故障演练），也可以删除——网络故障会天然触发同一条代码分支。

```mermaid
flowchart LR
    ON["curl 扳下失联开关"] --> F["GET /published 返回 503<br/>注入的是 HTTP 错误而非空表"]
    F --> W["拉取失败只记 warn<br/>不重试风暴、不上抛"]
    W --> CACHE["对话照常：本地缓存续命<br/>控制面故障不传染数据面"]
    CACHE --> OFF["curl 扳回开关"]
    OFF --> REC["≤30s 拉取恢复<br/>Prompt 全量同步完成"]
    style CACHE fill:#e8f5e9
    style F fill:#ffebee
```

**先答三问（失联开关）**：①它是干什么的？——让 `GET /published` 真实地返回 503，模拟"控制面失联"。②为什么注入在控制面端点而不是改 PromptResolver？——故障必须发生在**HTTP 调用链上**（生产态网络故障发生的位置），消费方的降级分支保持原样被测；改消费方等于"为了考试改题目"，测出来的不是生产行为。③为什么这么写？——开关是 `AtomicBoolean`（演练端点线程与拉取线程并发读写）；注入的是 **HTTP 错误**（503）而不是返回空表——**错误与"无数据"是两种故障**：降级分支对错误的反应是 warn + 沿用缓存，对空表是清空缓存走出厂文件；注入错一种就测不到真实分支。

`demo/demo05/controlplane/service/PromptService.java` **类内追加**（字段块追加 `AtomicBoolean failing`；`published` 方法**整方法替换为**带开关检查的版本；import 补 `java.util.concurrent.atomic.AtomicBoolean`、`org.springframework.http.HttpStatus`、`org.springframework.web.server.ResponseStatusException`）：

```java
    /** 失联演练开关（仅学习态）：true = GET /published 返回 503，模拟控制面失联。★ 本步新增。 */
    private final AtomicBoolean failing = new AtomicBoolean(false);

    /** ★ 本步新增：开关的写入入口（演练端点调用）。 */
    public void setFailing(boolean failing) {
        this.failing.set(failing);
    }

    /** 数据面 Pull 契约：全量已发布 Prompt（演练开关打开时真实返回 503）。★ 本步修改：原为直接查版本库返回（步骤 2 版），整方法替换——开头插入开关检查分支，注入的是 HTTP 错误而非空表。 */
    public Mono<List<PublishedPrompt>> published() {
        if (failing.get()) {   // ★ 本步新增：开关检查分支（原方法开头即查库，无此短路）
            return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,   // ★ 本步新增：注入 HTTP 503（失联错误体）而非空表
                    "控制面失联（演练注入）"));
        }
        return store.findPublishedAll().map(list -> list.stream()
                .map(v -> new PublishedPrompt(v.promptId(), v.content(), v.versionNo()))
                .toList());
    }
```

演练开关的 HTTP 出口——`PromptAdminController` **类内追加**（构造器无需改动：开关在已注入的 `promptService` 上）：

```java
    /** 失联演练开关（仅学习态；生产态由网络故障自然触发同一分支）。★ 本步新增。 */
    @PostMapping("/failsafe/{onOff}")
    public Mono<Void> failsafe(@PathVariable String onOff) {
        if (!"on".equals(onOff) && !"off".equals(onOff)) {
            return Mono.error(new IllegalArgumentException("路径仅支持 on / off"));
        }
        promptService.setFailing("on".equals(onOff));
        return Mono.empty();
    }
```

**✅ 立即验证（演练一：控制面失联不传染数据面，ADR-009）**（前置：步骤 4 已发布 travel-main-system v1，缓存有值）：

```bash
# ① 扳下失联开关
curl -X POST http://localhost:8081/demo05/controlplane/prompts/failsafe/on
# 预期：HTTP 200 空体

# ② 开关生效证据：契约端点真的 503 了
curl -s -w "\n%{http_code}\n" http://localhost:8081/demo05/controlplane/prompts/published
# 预期：503

# ③ ≤30s 后应用日志（拉取失败被 warn 吞掉，不重试风暴、不上抛）
#   Prompt 拉取失败，沿用本地缓存/出厂文件兜底: 503 Service_Unavailable …"控制面失联（演练注入）"

# ④ 失联期间对话照常——缓存续命，控制面故障不传染数据面
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-drill1","message":"用一句话介绍你自己","enabledTools":[]}'
# 预期：正常出话，标记仍是【TR-v1】（最后一次成功拉取的缓存版本）

# ⑤ 恢复
curl -X POST http://localhost:8081/demo05/controlplane/prompts/failsafe/off
# ≤30s 日志：Prompt 全量同步完成，当前 2 条
```

（三层降级的第二层"出厂文件兜底"已在步骤 2 验证过——版本库为空时出厂顶上；第三层"拒绝"在出厂文件也缺失时触发：`resolve` 明着抛 `IllegalStateException`，不静默用错提示词。）

**先答三问（旧推送重放出口）**：①为什么需要专门出口？——控制面版本号单调递增（`AtomicLong`），**正常操作永远发不出旧推送**；生产态乱序来自网络重排与断线重放（§6.2），学习态 loopback 又天然有序——拒收分支唯一的触发方式就是构造性注入。②为什么版本号置 0？——必然小于网关已应用的任何版本，等价于"最旧的乱序/重放推送"（replay 缓冲也不会保存它为"最新"，但已订阅的网关会实时收到它）。③演练断言是什么？——`PolicyRouteRefreshService` 在拒收分支直接 return，`applyRoutes` 不被调用：网关日志出现"拒收"，`GET /routes` 的版本与路由内容**均不回退**，且后续正常推送（更大版本）照常生效。

演练出口（`PolicyService` **类内追加**方法 → `PolicyAdminController` **类内追加**端点；controller 侧 import 补 `org.springframework.web.bind.annotation.PostMapping`——步骤 6 初版只有 GET/PUT 端点，无 POST）：

```java
    // PolicyService 类内追加：
    /** 【演练出口，仅学习态】重放一条版本号置 0 的旧推送（模拟生产态网络重排/重放）。★ 本步新增。 */
    public Mono<PolicyUpdate> drillStalePush() {
        return store.view().map(view -> {
            // 版本号置 0：必然小于网关已应用的最大版本——乱序/重放推送的等价物（当前全表快照照常携带）
            PolicyUpdate stale = new PolicyUpdate(0, view.routes(), Instant.now());
            broadcast.tryEmitNext(stale);
            return stale;
        });
    }
```

```java
    // PolicyAdminController 类内追加：
    /** 乱序演练：构造 v0 旧推送 SSE 广播（网关应拒收，路由表不回退）。★ 本步新增。 */
    @PostMapping("/drill/stale-push")
    public Mono<PolicyUpdate> drillStalePush() {
        return policyService.drillStalePush();
    }
```

**✅ 立即验证（演练二：旧推送被拒收、路由表不回退，ADR-010）**（前置：策略已 PUT 过 ≥1 次——记下当前版本号 N）：

```bash
# ① 注入一条 v0 旧推送（当前全表快照 + 版本号 0）
curl -X POST http://localhost:8081/demo05/controlplane/policies/drill/stale-push
# 预期（同步返回）：{"version":0,"routes":{…当前全表…},"at":"…"}

# ② 网关日志即时出现拒收记录（N 为当前真实版本号）
#   拒收旧版本策略推送: v0（当前 vN）——乱序防护（ADR-010）

# ③ 路由表不回退：版本仍为 N、内容不变
curl http://localhost:8081/demo05/controlplane/policies/routes
# 预期："version":N —— 与注入前一致

# ④ 拒收不影响后续正常推送：再正常 PUT 一次
curl -X PUT http://localhost:8081/demo05/controlplane/policies/routes \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","supplier":"ollama","modelName":"qwen2.5:7b","endpoint":"http://localhost:11434/v1","keyEnvVar":"OLLAMA_API_KEY","actor":"op-lisi"}'
# 预期：返回 version=N+1；网关日志"路由策略更新生效: vN+1"
```

失败排查：演练一 ④ 对话失败 → 降级分支把异常上抛了（检查 PromptResolver `refresh` 的 `err` 分支只记日志）或开关没生效（重复验证 ② 的 503）；演练一 ③ 无 warn 日志 → `@Scheduled` 未跑（查 `ChatSchedulingConfig`）；演练二 ② 无"拒收"日志 → `PolicyRouteRefreshService` 未订阅或拒收判断用了 `<` 而非 `<=`（v0 < N 本就该被 `<=` 拦下）；演练二 ③ 版本回退 → 拒收分支漏写 `return`（旧推送被当成新推送应用了——ADR-010 防线失效，必须修复后再继续）。

## 4. 验收标准

| # | 验收项 | 标准 | 验证步骤 |
|---|--------|------|---------|
| 1 | Prompt 治理 | 修改→审批→发布全流程留痕（audit 可查）；回滚 < 1 分钟生效（指针移动 + 一次轮询，无需重启） | 步骤 3/4 |
| 2 | 下发时效 | 策略事件 SSE 推送毫秒级（loopback 即时）；配置 Pull ≤ 35s 生效 | 步骤 7/8 |
| 3 | 版本一致性 | `GET /demo05/controlplane/policies/routes` 的版本号与网关 `PolicyRouteRefreshService` 日志应用的最大版本一致（Prompt/Config 同理比对 `published`/`configs` 快照） | 步骤 7 |
| 4 | 控制面容错 | 失联演练（步骤 9）通过：curl 开启失联开关后契约端点 503、日志出现降级 warn、对话照常（缓存/出厂文件/默认值兜底，ADR-009） | 步骤 9 |
| 5 | 推送乱序防护 | 乱序演练（步骤 9）通过：curl 注入 v0 旧推送被网关拒收、路由表不回退、后续正常推送不受影响（ADR-010） | 步骤 9 |
| 6 | 审计 | Prompt 与策略的全部变更可查 actor/action/时间（两个 audit 端点） | 步骤 3/6 |
| 7 | 零提前纪律 | `ExperimentBucketService`/3 参 `resolve` 等时间表 07 行类目在本篇 0 命中（Experiment 只登记与下发，不消费） | §3 时间表自检 |

### 4.1 全篇回归验证（控制面整体）

> 探针材料已按主题内联各步骤的 `✅ 立即验证`。本节只做跨模块回归。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean package` | 编译通过；依赖纪律人工核对——`platform/*` 与 `gateway/*` 不 import `controlplane` 任何类（grep 核对），数据面仅经 HTTP 端点消费控制面 |
| 2 | 同时改 Prompt（发布新版，步骤 4）+ 策略（PUT 路由，步骤 7）+ 配置（PUT 开关，步骤 8），观察三个数据面组件 | 三通道各自按时效生效（Prompt/配置 ≤30s、策略 SSE 即时），互不干扰 |
| 3 | 发布新 Prompt 后立即发 travel 线对话 | ≤30s 后对话使用新提示词（步骤 1 消费方改造生效）；策略 PUT 后网关日志即时确认走新路由（步骤 7 即时生效） |
| 4 | 回滚 Prompt 版本 | <1 分钟内业务侧回到旧提示词（验收项 1） |
| 5 | 检查端口与部署形态 | 全程仅 8081 一个端口（管理端点与业务端点同进程）；单 jar 单进程单 profile（application-demo05.yaml） |

失败排查：三通道互相拖慢 → 三个消费场景共用了同一个阻塞资源（学习态不应有：跨包客户端全是非阻塞 WebClientAdapter 代理）；演练时业务失败 → 某组件把控制面异常抛给了业务（检查 err 分支只记日志）。

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-008 | 控制面拆三个模块（prompt/policy/config）而非一个"大一统"控制面 | 变更频率与故障域不同（Prompt 高频/策略低频）；一统则任一模块发布影响全部。学习态先落为同包三域（类名前缀预切割），生产态拆三进程（§6.3） |
| ADR-009 | Prompt 降级三层（控制面→出厂文件→拒绝） | 控制面 SLA 低于数据面是被允许的，前提是数据面有底线 |
| ADR-010 | 推送协议强制版本单调 +（生产态）断线重连 + 心跳对账 | 网络重排与推送丢失是必然事件，不是异常事件；学习态先落版本单调（loopback 有序，校验防的是未来的跨进程传输层）+ replay 缓冲（网关重启自动补齐），重连/对账随跨进程 SSE 在 §6.2 讲解 |

## 6. 生产态升级（学习态降级点的完整出口）

本篇共四处学习态降级，本节给出每一处的生产态完整方案。**升级动作的共同特征：HTTP 契约不变、实现替换、调用方零改动**——这就是把拆分缝做进 HTTP 端点的价值。

### 6.1 存储升级：PromptStore 换 MySQL

> **学习态**：`PromptStore`（ConcurrentHashMap，重启即失）。／**生产态**：MySQL 持久化（**需在 pom.xml 中添加依赖**：`spring-boot-starter-jdbc` + `com.mysql:mysql-connector-j`，片段如下）。

**先答三问（两个依赖）**：①它们是干什么的？——`spring-boot-starter-jdbc` 提供 `JdbcClient` 与事务管理（数据访问骨架）；`com.mysql:mysql-connector-j` 是 JDBC 驱动（MySQL 线协议实现）。②为什么生产态升级时才引入？——学习态内存实现不需要它们；引早了，初学者要先背数据源配置再学管控分离，顺序颠倒。③为什么这么写？——驱动 `runtime` scope：编译期不碰驱动类、运行时才需要，依赖面最小化；选 `starter-jdbc` 而非 JPA——控制面是简单 CRUD+事务，`JdbcClient` 显式 SQL 比 ORM 映射直白且无懒加载陷阱。

```xml
<!-- 需在 pom.xml 中添加依赖（生产态；学习态不加） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
    <groupId>com.mysql</groupId>
    <artifactId>mysql-connector-j</artifactId>
    <scope>runtime</scope>
</dependency>
```

**先答三问（schema.sql）**：①它是干什么的？——控制面四张表的建表脚本：prompt 三表（版本化语义的物理落地）+ policy_change（策略审计）。②为什么此刻给出？——升级到 MySQL 时它是第一步，也是步骤 2 ER 图的最终物理形态。③为什么这么设计？——`UNIQUE KEY uk_version_prompt_no (prompt_id, version_no)` 用数据库唯一索引兜底版本号防重（步骤 2 `AtomicInteger` 的生产态对应物）；`idx_version_prompt_status` 覆盖"找某 Prompt 某状态的版本"（回滚查找走它）；`diff JSON` 用 MySQL 原生 JSON 类型，承接 PromptChange.diff 且可查询。

`schema.sql`（控制面库 `control_plane`——prompt 三表 + policy 审计表一次给全）：

```sql
CREATE TABLE IF NOT EXISTS prompt (
    id                   VARCHAR(64)  PRIMARY KEY,
    assistant_line        VARCHAR(16)  NOT NULL,
    name                 VARCHAR(64)  NOT NULL,
    current_version_id   VARCHAR(64)  NULL,
    UNIQUE KEY uk_prompt_line_name (assistant_line, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS prompt_version (
    id             VARCHAR(64)  PRIMARY KEY,
    prompt_id      VARCHAR(64)  NOT NULL,
    version_no     INT          NOT NULL,
    content        TEXT         NOT NULL,
    status         VARCHAR(16)  NOT NULL DEFAULT 'draft',
    created_by     VARCHAR(64)  NOT NULL,
    created_at     DATETIME(6)  NOT NULL,
    change_reason  VARCHAR(255) NULL,
    UNIQUE KEY uk_version_prompt_no (prompt_id, version_no),
    KEY idx_version_prompt_status (prompt_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS prompt_change (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    version_id  VARCHAR(64) NOT NULL,
    actor       VARCHAR(64) NOT NULL,
    action      VARCHAR(16) NOT NULL,
    diff        JSON        NULL,
    at          DATETIME(6) NOT NULL,
    KEY idx_change_version (version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS policy_change (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    version_no    BIGINT       NOT NULL,
    assistant_line VARCHAR(16)  NOT NULL,
    action        VARCHAR(16)  NOT NULL,
    route_json    TEXT         NULL,
    at            DATETIME(6)  NOT NULL,
    KEY idx_change_version (version_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

`PromptStore` 的 JDBC 生产态示意（**类名与公开方法签名不变、内部三张内存表换成 `JdbcClient` 调用**——`PromptService` 与全部消费方零改动；以下给两个代表性方法演示"阻塞 JDBC 进响应式链"的写法，其余方法同模式）：

```java
// 生产态示意代码（需先添加上文依赖并完成 schema 初始化后按此模式实证）：
// demo.demo05.controlplane.store.PromptStore（替换内部实现，方法签名不变）
public class PromptStore {

    private final JdbcClient jdbcClient;   // Spring Boot 自带，spring-boot-starter-jdbc 提供

    public PromptStore(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Mono<PromptVersion> insertVersion(String promptId, String content, String status,
                                             String createdBy, String changeReason) {
        return Mono.fromCallable(() -> {
            // 版本号用 MAX+1：生产态由 (prompt_id, version_no) 唯一索引兜底并发冲突
            Integer versionNo = jdbcClient.sql(
                    "SELECT COALESCE(MAX(version_no), 0) + 1 FROM prompt_version WHERE prompt_id = :pid")
                    .param("pid", promptId)
                    .query(Integer.class).single();
            String id = UUID.randomUUID().toString();
            LocalDateTime now = LocalDateTime.now();
            // 参数全部走 .param 绑定：拼 SQL 字符串是注入入口，绝不出现
            jdbcClient.sql("""
                    INSERT INTO prompt_version
                        (id, prompt_id, version_no, content, status, created_by, created_at, change_reason)
                    VALUES (:id, :pid, :vno, :content, :status, :author, :at, :reason)
                    """)
                    .param("id", id).param("pid", promptId).param("vno", versionNo)
                    .param("content", content).param("status", status)
                    .param("author", createdBy).param("at", now).param("reason", changeReason)
                    .update();
            return new PromptVersion(id, promptId, versionNo, content, status, createdBy, now, changeReason);
        }).subscribeOn(Schedulers.boundedElastic());   // 阻塞 JDBC 移出 EventLoop（响应式铁律）
    }

    // 学习态 findPreviousPublished 的"内存 stream max 比较"在这里下沉为一条 ORDER BY + LIMIT（存储类同签名换实现，服务层零改动）
    public Mono<PromptVersion> findPreviousPublished(String promptId, String excludeVersionId) {
        return Mono.fromCallable(() -> jdbcClient.sql("""
                SELECT id, prompt_id, version_no, content, status,
                       created_by, created_at, change_reason
                FROM prompt_version
                WHERE prompt_id = :pid AND status = 'published' AND id <> :vid
                ORDER BY version_no DESC LIMIT 1
                """)
                .param("pid", promptId).param("vid", excludeVersionId)
                .query(PromptVersion.class).optional()
                .orElseThrow(() -> new IllegalStateException("无可回滚版本: " + promptId)))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

升级要点：

1. **契约不变、单类替换**：`PromptStore` 的类名与方法签名不变，内存表换 `JdbcClient`——`PromptService` 与 controller 零改动；替换点就是这一个类（没有接口层的"一行换绑"，也不需要：单实现场景下"换实现"天然就是"换类内实现"）。policy 域同理：`PolicyStore` 的 `commitUpdate`/`view`/`listChanges` 换 `JdbcClient`（审计落上文 `policy_change` 表）——`PolicyService` 只管广播、零改动，这正是"存储下沉仓储"换来的替换自由。
2. **`subscribeOn(boundedElastic)` 是 JDBC 实现的义务**：内存实现不加（无阻塞），JDBC 实现必须加——契约不变不等于"实现同质"，各实现对自己的执行模型负责。控制面调用频率低，boundedElastic 足够；这也不违反 WebFlux 铁律：EventLoop 上不发生任何 block。
3. **`UNIQUE KEY (prompt_id, version_no)` 兜底版本号**：学习态用 `AtomicInteger` 防重号（步骤 2），生产态并发提交时由数据库唯一索引兜底（撞号 → 插入失败 → 重试），两层防御对应两种实现形态。
4. **datasource 配置**（生产态 `application-demo05.yaml` 追加；凭证走环境变量）：`spring.datasource.url/username/password` 三项，指向控制面专用库——控制面库与业务库分库，故障域隔离。
5. 注意：`PromptVersion` 无 `@JsonProperty` 构造器标注，JDBC 映射依赖 `JdbcClient` 的列名→记录组件匹配（`prompt_id AS promptId` 别名对齐），不要试图把它直接 JSON 序列化入库（多态 SDK 对象序列化的坑，见 [附录 05-SpringAI2-API基准 §2.3] 的 round-trip 教训）。

### 6.2 策略下发生产态升级：同进程 SSE → 跨进程 + 重连/对账

> **学习态**：网关经 loopback SSE 订阅 `GET /demo05/controlplane/policies/stream`（`replay(100)` 缓冲 + 版本单调已落地）。／**生产态**：policy-service 独立进程，网关订阅同一端点（URL 换主机端口），补齐**断线重连**与**心跳对账**两块生产态专属机制。

```mermaid
sequenceDiagram
    participant OPS as 运营
    participant PS as policy-service（控制面进程）
    participant GW as llm-gateway（数据面进程）

    OPS->>PS: PUT /policy/routes（改路由）
    PS->>PS: 版本化 + 审计落库 + Sinks 广播
    PS-->>GW: SSE 推送 PolicyUpdate(v=42)
    GW->>GW: 版本单调校验 + 原子替换路由表
    Note over PS,GW: SSE 是单向推送，无 ACK 语义——<br/>推送丢失靠"重连 + fromVersion 重放"补齐
    GW-->>PS: 心跳上报当前生效版本（对账兜底）
```

生产态机制的四个支柱（学习态已就位其中两个，其余两个在拆分时随传输层实现）：

| 支柱 | 解决什么 | 机制 | 状态 |
|------|---------|------|------|
| 1. 版本单调 | 乱序/重放的旧推送覆盖新策略 | `if (v <= last) 拒收`——已在步骤 7 `PolicyRouteRefreshService` 落地 | 学习态已落地 |
| 2. 服务端重放缓冲 | 重连/重启后补发错过的事件 | `Sinks.many().replay().limit(100)`——已在步骤 6 落地（网关重启后订阅即补发，按单调校验自动恢复路由表） | 学习态已落地 |
| 3. 断线重连 | 跨进程连接抖动后错过推送 | 订阅错误分支补 `retryWhen(Retry.backoff(...))` 指数退避重连（学习态 loopback 断连概率≈0，故只记 warn） | 生产态补齐 |
| 4. 心跳对账 | 极端情况（事件全部丢失）下发现漂移 | 数据面定期上报"当前生效版本"（控制面 `currentView()` 已有），与本地 `lastVersion` 比对，不一致触发全量拉取 | 生产态补齐 |

原理要点：
- **为什么重放缓冲是 `limit(100)` 而不是全部**：策略事件只增不减地全量重放，几个月后重连一次要回放几万条；`limit(100)` 保证"短暂断线可无损补齐"，更长的缺口由**心跳对账**（支柱 4）用全量拉取兜底——快速路径 + 兜底路径分层，不追求单机制覆盖一切。
- **SSE 没有消费确认**：与 MQ 不同，SSE 推完即忘。这不是缺陷而是取舍——策略下发的正确性不靠传输层确认，靠**版本对账**（最终一致），换来的是无需消息中间件（ADR-003 已否决为两位数日事件量引入 Kafka）。
- **反向代理缓冲坑**：生产态网关（Nginx 等）默认会缓冲 SSE 流导致"秒级"变"分钟级"，需对 SSE 路径关闭缓冲（如 `X-Accel-Buffering: no`）——这是 SSE 上生产最常见的翻车点。
- **心跳对账的频率**：分钟级即可（它是兜底不是主路径）；对账不一致的处理是全量拉取 + 版本单调校验后整体替换——`PolicyRouteRefreshService` 无需为"拉取补齐"新增逻辑，快照式下发让它天然幂等。

### 6.3 拆分为三个独立进程的动作清单

包 → 进程的拆分是**部署动作**，不是设计动作——设计（HTTP 契约、版本化、状态机、单调校验、replay 缓冲）已全部就位。逐域拆分动作：

| 拆分项 | 学习态（本篇） | 生产态动作 |
|--------|---------------|-----------|
| 进程 | 三域类同驻 8081 | 每域一个独立 Spring Boot 应用（prompt/policy/config-service），独立端口、独立部署与扩缩容 |
| Prompt 拉取 | `PromptResolver` 轮询 `http://localhost:8081/demo05/controlplane/prompts/published` | URL 改指 prompt-service 进程，`PromptResolver` 零改动 |
| 策略订阅 | `PolicyRouteRefreshService` 订阅 loopback `/demo05/controlplane/policies/stream` | URL 改指 policy-service 进程 + §6.2 支柱 3/4（重连/对账），单调校验与替换逻辑零改动 |
| 配置拉取 | `ConfigResolver` 轮询 loopback `/demo05/controlplane/config` | URL 改指 config-service 进程，`ConfigResolver` 零改动 |
| 管理端点 `/demo05/controlplane/**` | 同进程运营入口 | 随各控制面服务独立暴露，前面挂运营控制台 + 管理鉴权 |
| 存储 | 内存 Map | MySQL（§6.1）；policy 审计落 `policy_change` 表 |
| 配置 | 内存 Map | DB 表或配置中心（Nacos/Apollo，按选型加依赖） |

**拆分的判据**（何时值得拆）：控制面与数据面的**发布节奏**开始互相牵制（改 Prompt 要重启网关）、**故障域**开始互相传染（控制面 OOM 拖垮数据面）、或**合规**要求变更系统物理隔离——三者出现其一才拆。学习态阶段它们都不成立，这正是"包边界先行"的依据（呼应 ADR-001 与 [00-需求分析与架构设计 §3.1] 的映射规则）。

## 7. v3 的痛点（驱动下一迭代）

控制面就位后，能力复用的矛盾浮上水面：

1. **工具借调零门槛但无治理**：四个工具组类与平台同住一个包（01 篇 `platform/tools/`），reading 线想把 general 已有的 `TodoTools` 装进自己线卡，`new TodoTools()` 一行照抄即可——零成本借调听着是好事，但**谁能点单哪个工具全凭装配时的一念之差**，没有目录、没有分级、没有审计；等工具独立成服务（04 篇），这种"抄类借调"在跨进程世界里根本行不通
2. **工具治理缺位**：线卡盒是纯内存（01 篇步骤 5 `ToolRegistryService`），线卡是编译期 Bean——改一张卡要重新构建发版；工具没有目录、版本与分级管理，可用工具全靠请求体 `enabledTools` 手工约定
3. **工具无法独立扩缩容**：重 IO 的 attraction-search（真实形态要查景点库）和轻量的 todo-create（内存拼单号）挤在同一进程（01 篇步骤 5/6 的 `platform/tools/`），一个慢查询拖累全部

→ [04-工具服务化与注册中心.md](04-工具服务化与注册中心.md)

## 变更史

- 2026-10-03 新增 §1.1「本篇接口与数据流转全景」（全景双图规范推广）：① **图①接口时序图**（2567×1718）——六阶段：启动装配 / 改提示词走状态机 / Pull 通道①（30s 拉已发布）/ 改路由经 Push 通道②（SSE 毫秒级）/ Pull 通道③（配置）/ 审批回滚审计 / 对话时 `resolve()` 取人设 / 失联演练。② **图②数据流转因果图**（2516×1246，比例 2.02）——21 节点：`controlplane` 包（Prompt/Policy/Config 三域的 Controller+Service+Store，加 `ExperimentRegistry` 共 9 节点）+ 数据面四个受控化组件（`PromptResolver`/`ControlPlaneClient`/`ConfigResolver`/`PolicyRouteRefreshService`/`PolicyStreamClient`）+ 两个消费落点（`ChatService`/`ModelRouter`）+ 三痛点 + `NEXT`。③ 新增**七组端点速查表**（13 条路由，按 Pull 拉取 / 运营管理 / Push 订阅 / 演练分类）。签名逐条回本文代码块核对。两图一次成型（0 重叠 0 游离），结构自检 + mermaid 审计双 0。
- 2026-10-02 案例素材本土化（用户指令「检查并修改案例与 mock 数据，使用中国特色案例」）：运营假名 op-alice/op-bob → op-zhangsan/op-lisi（步骤 2 两顶帽子说明、全部草稿/发布 curl 的 `createdBy`、审计预期输出的 `actor` 共 22 处同步；历史条目内假名一并替换以保持全篇一致）。本篇无景点类业务素材，其余零变更。
- 2026-10-02 承接新基调对齐（01 篇工具层架构重构后口径差清理）：① 步骤 1 ChatService 受控化整类替换块按 01 篇新终态重写——契约 import 改 `common/content/`（AgentEvent/TokenDelta/Done 顶层类型，原 event.AgentEvent 嵌套引用）、会话键改 `MemoryUtils.getSessionKey`（删 SessionMemory）、构造器四参 `(ChatClient, ChatMemory, ToolRegistryService, PromptResolver)`、chat 参数序对齐 01 篇、`.tools(registry.resolve(...))` 改 `.toolCallbacks(registry.resolveTools(...))`、SSE builder 改 `.builder().data(event).build()`、resolveSystemPrompt 私有方法删除（`.system` 直调 `prompts.resolve`）；② 装配类落位对齐实码——ChatSchedulingConfig/ControlPlaneClientConfig 从 `platform/config/` 改 `platform/common/config/`（与 ChatConfig 同目录，目录树/路径标注/package 行/装配说明同步，MemoryConfig 引用删除）；③ 对 01 篇回指更新——"步骤 6 注册表自注册取提示词"改"步骤 5 线卡盒取编译期声明"、PromptResolver 三问的痛点本体改线卡装配类台词、步骤 7 去掉"platform/assistant"残留；④ travel 线人设去 SQL 残留——内置 Prompt/出厂文件/步骤 4 草稿/验证①预期输出统一为"根据用户提供的信息，给用户提供解答"；⑤ §7 痛点三条按新 01 形态重写（AssistantDefinition/自注册时序坑/RemoteToolCallback 引用清除，改线卡借调无治理+线卡编译期+同进程挤占）；⑥ 步骤 1 验证预期补 `data:{}` Done 尾帧。控制面本体（状态机/SSE 推送/演练开关/@HttpExchange 客户端）零变更。
- 2026-10-02 图表增强批次（用户指令「看图为主」）：§2.3 补 Push+Pull 双通道对比图（两泳道：30s 拉取 vs SSE 即时）；步骤 1 补提示词三层降级阶梯图（控制面→缓存→出厂文件→拒绝）；步骤 9 补失联演练五拍图（开关→503→warn→缓存续命→恢复）。叙述与代码零变更，纯增图。
- 2026-10-02 场景整体重写（批 3，用户裁定「个人开发者的对话机器人平台」）：三条业务线→三条助手线（promptId da/cs-main-system→travel/general-main-system、curl 值与路由策略键 da/km→travel/reading、实验 exp-cs-greet→exp-general-greet、标记【DA-v*】→【TR-v*】）；内置提示词/草稿内容按 01 篇人设重写（旅游助手=只读 SQL 查景点库、通用助手=日常问答与待办）；路由策略生产态示例 vllm/internal-chat→ollama/qwen2.5:7b（localhost:11434，OLLAMA_API_KEY）；步骤 8 配置示例 da.tools.enabled[sql-query]→travel.rate-limit.per-minute（限流参数示例，配置域职责自带）；步骤 2 补单人开发 op-zhangsan/op-lisi 两顶帽子说明；ChatService.chat 签名去 userId（对齐 01 篇基线：userId 06 篇才引入，本篇 curls 同步不带）。技术层零回退：类结构/状态机/SSE 推送/演练开关/62 处 ★ 标注/验证步骤原样（除签名对齐项）。 @HttpExchange 化（2026-10-01 用户裁定"微服务之间交互一律 httpexchange"，API 经 javap 实证 spring-web 7.0.8）：① 步骤 1 新增 `platform/client/ControlPlaneClient.java`（@GetExchange，步骤 8 整类替换增量加 configs 方法）+ `platform/config/ControlPlaneClientConfig.java`（WebClientAdapter 装配）；`PromptResolver`/`ConfigResolver` 手写 WebClient 调用链删除改注客户端（字段/构造器/refresh 带 ★ 修改）。② 步骤 7 新增 `gateway/client/PolicyStreamClient.java`（SSE 订阅接口，Flux<ServerSentEvent<T>> 返回）+ `gateway/config/PolicyClientConfig.java`；`PolicyRouteRefreshService` 手写 WebClient 删除改注客户端（★）。③ §2 目录树补 4 文件行、装配说明与步骤总览表同步。curl/预期输出/验证零变更。
- 2026-10-01 行文整改（治理术语去泄漏+诙谐化）：叙述层增量，代码块/图零变更
- 2026-10-01 遗留清零：围栏内 4 处注释措辞改自然语言、5 张「本节核对」自证小节清理（上文「代码块零变更」以本条为准）
