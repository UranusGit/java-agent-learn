# 项目 06：金融风控 Agent 系统 — 03-HITL 审批流

> **定位**：把"终审必须人工"从**流程约定**升级为**架构强制**——这是 v3 的核心命题。"终审提交"这个危险动作被建模成一个 `@Tool` 工具（模型可以"提议"，但提议不等于"执行"），再在"模型发出工具调用意图"与"工具真正执行"之间插一道**审批闸门**（`ToolCallingManager` 装饰器 = 套在框架默认工具执行器外面的一层"签字窗口"，工具要跑，先过它）。审批员不点头，工具方法体一行都不会执行。**学习态全部进程内内存实现、零新依赖**：审批单存内存 Map（读时惰性过期），批准即放行；跨重启持久化（JDBC Checkpoint）、核心信贷系统真实执行器、24h 超时升级全部留到 §7「生产态升级」。
>
> **本篇组织 = 步骤流**：5 步 5 验，专注约 30 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现。动笔前建议先读 §1.2 的开工推演（5 个步骤里的每个类在那段故事里都有自己的角色），再扫一眼 §1.4 的三张全景图。
>
> **路线预告**（步骤 = 产出 + 验证出口）：步骤 1 审批单与待办出口 → `GET /demo06/approvals` 看到空列表；步骤 2 终审工具裸奔 → curl 看到危险动作**无人签字直接执行**；步骤 3 装闸门 → 同一 curl 变成挂起；步骤 4 审批决定 → 拒绝封死 / 批准放行双线闭环；步骤 5 挂起超时 → 单消失 + 新单重发起。
>
> 「遇到阻塞？→ [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 全篇]、[教程 15-架构师进阶/14-长任务持久化与中断恢复 §Checkpoint]；工具与装饰器 API 以 [教程 23-SpringAI2-API基准/02-Tool与Observation真实API] 为准（本地 jar javap 实证）」


## 1. 为什么 v3 要给终审装一道闸门

先把 v2 收口时留下的那个洞说清楚。信贷员小陈手上有一份 HIGH 风险建议，她照着建议对系统说了一句"提交终审 APPROVE"。屏幕上，模型很配合地回了一句"已提交"——于是一笔放款决定就这么落了地，**全流程没有任何人签字**。

监管来查时问一句"这笔终审谁批的"，翻开记录，那一栏填的是**模型的名字**。问题不在模型聪不聪明，在**结构**：v2 的"转人工"只是建议单上的一个标签（`RoutingDecision` 的一个标注），标签拦不住任何东西——信贷员可以无视它，模型也可以绕过它。**标签不是闸门。**

这道闸门要装在哪，是本篇全部设计的起点。直觉是"在提示词里多嘱咐模型一句""让它自己想清楚要不要转人工"——风控里恰好反过来：**决定权不能交给被约束的那一方**。所以真正的闸门必须钉在"模型已经提议、但还没生效"的那个缝隙上，由代码来把关：

> **模型提议，代码执行，人裁决。**

这三段就是 HITL 的权力结构：模型只能"提议"（发出一句工具调用意图），"执行"这一动作握在代码手里（闸门说放行才放行），而"裁决"永远属于人。本篇就是把这三段各归各位。

**本迭代明确不做**：不做核心信贷系统的真实入账（学习态"放行"后返回一张示意回执）、不做跨重启持久化（内存 Map，重启即空）、不做多级审批链（一单一闸）。这三件都在 §7「生产态升级」里给出升级路径。

### 1.1 四问（v3 迭代）

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 终审动作工具化 + 拦截层强制挂起 ② 审批工作台 API（待办/详情/决定） ③ 审批决策全量留痕（成对日志行 + 单据回填） |
| **影响了哪些模块** | 工具执行层（新增 ToolCallingManager 装饰器）、新增审批引擎（ApprovalService/ApprovalStore）、新增两个 Controller（审批工作台 + 终审对话入口） |
| **架构如何演进** | "转人工"从标签升级为架构强制：终审工具被装饰器拦截，人工批准才真正执行 |
| **上一版痛点是什么** | 信贷员拿着 HIGH 建议直接口头提交终审，系统里"谁批的"一栏填的是模型的名字——"转人工"是个拦不住任何人的标签，挂起状态也无处安放 |

| v2 痛点 | 本篇对策 |
|---------|---------|
| "转人工"只是标签，无强制闸门 | 终审动作工具化 + 装饰器按审批状态强制分流（挂起/放行/封死/重发起） |
| 挂起期间状态易丢失 | 审批单建成**不可变 record 快照**（全字段一次成型），学习态内存 Map 存储；跨重启持久化是生产态硬要求（§7，ADR-111） |

### 1.2 一次开工推演：一笔终审从"提交"到"放行"（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 5 个步骤里的每个类，都能在这段推演里找到自己的角色。

信贷员小陈提交了申请 SO-0003 的终审，决定 APPROVE，理由"材料齐全"。她对系统说的还是一句人话，但系统内部发生的事完全变了样：

模型先读懂她的意思，于是**提议**执行 `submit_final_decision` 这个工具（就像递上一张写好的放款单）。可这张单子不直接落到柜员手里——先撞上**签字窗口**（审批闸门）。窗口一查：这个申请还没有任何审批记录，于是**把单子留下挂起**，同时递给小陈一句"请先去签字"的告示（一个挂起异常），单号是 8f2c…；对话就此中断，屏幕上回一行 `status=PENDING_APPROVAL`。

审批员张三在**待办台**上看到这张单（按挂起时间排的队），点开详情核对材料，做出决定：APPROVE，备注"材料核实无误"。这张单的状态翻成 APPROVED——**注意，此时工具仍然没有执行**，张三只是"解锁"了它，不是替它跑。

小陈再提交一次同一句话。这次窗口查到状态是 APPROVED，**放行**——放款单这才真正落到柜员手里（工具方法体被执行），回一行回执 `SUBMITTED`。

反过来的那条线同样重要：如果张三给的是 REJECT，"窗口"会回一张"**人工否决**"的条子（一个自定义工具结果），通道对这笔申请**封死**——模型再怎么提交都只会收到这张条子，不得换措辞重试（ADR-109）。

**核心转念有两句**。第一句：**标签不是闸门，结构才是。** 直觉是"多加一句提示词、多加一个标注就能转人工"，可提示词约束的是模型、标注约束的是读它的人——两者都约束不了"提交"这个动作本身；只有把动作握进代码，闸门才真的存在。第二句：**挂起要真中断，不能装作没发生。** 直觉是"跳过工具执行、让模型继续把话说完"更平滑；风控里这会诱导模型**幻觉出"已提交"的结论**——挂起必须立刻掐断生成流（ADR-108），把控制权干净地交回人工。

**类比到此为止**：真实银行的放款有多级审批链、有额度分级、有事后稽核；这里的"签字窗口"只有一闸，也不碰任何行内系统——学习态如此，那是生产态的事（§7）。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 放款单 | `FinalDecisionTools`（步骤 2） | 危险动作"提交终审"的工具化——本步先裸奔，看它无人签字也能执行 |
| 签字窗口 | `HumanApprovalToolManager`（步骤 3） | 审批闸门：工具意图返回后、执行前，按审批状态分流 |
| "请先去签字" | `ApprovalPendingException`（步骤 3） | 挂起受控异常：中断生成流，把审批单号带回给调用方 |
| 取号单 | `ApprovalRecord`（步骤 1） | 一张不可变快照：申请编号、被挂起工具、状态、审批人、备注 |
| 待办台 | `ApprovalController` + `ApprovalService`（步骤 1 查询 → 步骤 4 决定） | 审批员的窗口：看待办、看详情、做决定 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo06
├── controller/                        # [第一层·固定后缀词表] 对外 REST 薄壳：只做参数转换并引用 service
│   ├── ApprovalController.java        # 步骤 1 只读待办 → 步骤 4 增详情与决定端点（增量演化）
│   └── FinalReviewController.java     # 步骤 2：/demo06/final-review/chat 终审对话入口
├── service/                           # [第一层·固定后缀词表] 业务实现：单实现直接写类，不建 interface+impl
│   ├── ApprovalStatus.java            # 步骤 1：审批状态机枚举（五态契约，§2.1）
│   ├── ApprovalRecord.java            # 步骤 1：审批单 record（不可变快照，字段一次成型）
│   ├── ApprovalService.java           # 步骤 1 查询侧 → 步骤 3 挂起侧 → 步骤 4 决定侧（增量演化）
│   ├── ApprovalStore.java             # 步骤 1 内存库 → 步骤 3 写侧 → 步骤 4 决定 → 步骤 5 惰性过期
│   └── FinalReviewService.java        # 步骤 2 终审对话业务 → 步骤 3 增挂起异常转换
├── config/                            # [第一层·固定后缀词表] 本模块自己的装配（每个包各自的 config）
│   └── HumanApprovalConfig.java       # 步骤 2 工具暴露 + 终审 ChatClient → 步骤 3 加装饰器 Bean
└── tool/                              # [第二层·语义域] 工具层：危险工具 + 审批闸门 + 挂起异常同住一域
    ├── FinalDecisionTools.java        # 步骤 2：@Tool 终审动作工具（危险）
    ├── HumanApprovalToolManager.java  # 步骤 3：审批闸门（装饰 ToolCallingManager，ADR-102）
    ├── ApprovalPendingException.java  # 步骤 3：挂起受控异常（ADR-108）
    ├── FinalDecisionArgs.java         # 步骤 3：工具入参实体（装饰器反序列化用）
    └── RejectionPayload.java          # 步骤 3：拒绝回执实体（封死通道回填用）
```

> 本篇全部新增类都落在既有四目录（`controller/` / `service/` / `config/` / `tool/`）内，不新建包——闸门、挂起异常、工具入参这些角色语义上都属于"工具层"，同住 `tool/` 一域；审批引擎的角色统一进 `service/`。这是"看类名结尾就知道它在哪个目录"的落点：`ApprovalController`→`controller/`、`ApprovalService`→`service/`、`HumanApprovalConfig`→`config/`。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

本节三张图回答动手前你最想先知道的几件事：**这个系统对外有哪些接口、谁跟谁在什么顺序说话、成功与失败各走哪个出口**（图 ①）、**数据在服务内部与装配期怎么流转、本篇故意留下哪些洞**（图 ②）、**一条 curl 从进去到屏幕上打出结果，中间每个方法进去什么出来什么**（图 ③）。

**图 ① 接口时序图** —— 本篇对外共四个接口：一个终审对话入口（挂起/放行/封死三条出口）＋三个审批工作台端点（待办/详情/决定）。这张图看它们各自跟谁说话、什么顺序。

```mermaid
sequenceDiagram
    autonumber
    participant AP as 审批员 curl
    participant FC as FinalReviewController
    participant FS as FinalReviewService
    participant LLM as DeepSeek
    participant G as 审批闸门装饰器
    participant AS as 审批引擎(Service+Store)
    participant AC as ApprovalController

    Note over AP,LLM: 接口 ① 终审对话 —— POST /demo06/final-review/chat
    AP->>FC: applicationId + message
    FC->>FS: review(...)
    FS->>LLM: 终审人设 + 审批员指令
    LLM-->>FS: 工具调用意图 submit_final_decision
    FS->>G: executeToolCalls（意图返回后 · 执行前）
    G->>AS: statusFor(applicationId)
    alt NONE / PENDING / EXPIRED
        G->>AS: suspend：建新单 or 回原单
        G-->>FS: 抛 ApprovalPendingException(id)
        FS-->>FC: ChatReply(PENDING_APPROVAL, id)
        FC-->>AP: 200 挂起响应
    else APPROVED
        G-->>FS: 放行 → delegate 执行工具
        FS-->>FC: ChatReply(RESPONSE, SUBMITTED)
        FC-->>AP: 200 放行响应
    else REJECTED
        G-->>FS: 回“人工否决”工具结果（封死）
        FS-->>FC: ChatReply(RESPONSE, 人工否决)
        FC-->>AP: 200 封死响应
    end

    Note over AP,AC: 接口 ② 待办 —— GET /demo06/approvals
    AP->>AC: 无参
    AC->>AS: listPending()
    AC-->>AP: 200 List⟨ApprovalRecord⟩（超 TTL 已过期）

    Note over AP,AC: 接口 ③ 详情 —— GET /demo06/approvals/{approvalId}
    AP->>AC: approvalId
    AC->>AS: detail(approvalId)
    AC-->>AP: 200 ApprovalRecord（回填决定三要素）

    Note over AP,AC: 接口 ④ 决定 —— POST /demo06/approvals/{approvalId}/decide
    AP->>AC: decision · approver · remark
    AC->>AS: decide(...) 重建 record
    AC-->>AP: 200 APPROVED / REJECTED
```

**连线怎么读**：`->>` 是请求（去），`-->>` 是回复（回）；`alt / else` 是分支——**接口 ① 的三条出口**：挂起（异常路径，用虚线回复表示"抛出来"）、放行、封死。凡出现 `Mono⟨…⟩` 的地方说明这一步是响应式的。注意一个反直觉处：**三个工作台端点返回的都是 200**，即便"审批人被拒绝"也不报错——因为那是一次**成功的审批动作**，不是请求出错（步骤 4）。

---

**图 ② 数据流转因果图** —— 图 ① 答"谁跟谁说话"，这张答"数据长什么样、在哪儿变形、闸门凭什么分流"。审批员的一句人话进来，先被模型变成"工具调用意图"，再被闸门按**审批状态**分成四条路：建新单（挂起）/ 回原单（维持挂起）/ 放行（真正执行）/ 回人工否决（封死）。右下角三条虚线是本篇**故意留下的洞**（v4 与生产态各补一个）——它们不是遗漏，是学习态划定的边界。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo06.yaml<br/>risk.approval.pending-ttl<br/>（演示 PT5S · 生产 PT72H）"]
        BOOT["⚙ ApplicationDemo06<br/>组件扫描 demo.demo06"]
        TCM["⚙ ToolCallingAutoConfiguration<br/>默认 ToolCallingManager<br/>@ConditionalOnMissingBean 让位"]
        CCB["⚙ ChatClientAutoConfiguration<br/>ToolCallingAdvisor 注入唯一 TCM"]
        YML -.-> BOOT
        BOOT --> TCM
        TCM --> CCB
    end

    U["审批员指令<br/>（终审对话入口）"] --> CH
    CH["FinalReviewService.review<br/>桥接 boundedElastic"] --> LLM
    LLM["DeepSeek<br/>跨进程 · 产出工具调用意图"] --> GATE
    GATE["HumanApprovalToolManager<br/>按审批状态四路分流"] --> STA{"statusFor(applicationId)"}
    STA -->|NONE · EXPIRED| SUSP["suspend 建新单"]
    STA -->|PENDING| HOLD["回原单（同 approvalId）"]
    STA -->|APPROVED| PASS["放行 delegate 执行工具"]
    STA -->|REJECTED| KILL["回人工否决 · 封死"]
    SUSP --> STORE
    HOLD --> STORE
    KILL --> STORE
    STORE["ApprovalStore<br/>内存 Map · 读时惰性过期"] --> OUT
    PASS --> OUT
    OUT["ChatReply · ApprovalRecord<br/>Jackson 序列化"] --> TERM["终端"]
    CCB -.->|构造器注入 Builder| CH

    GATE -.->|"v3 的洞 ①<br/>留痕只是普通日志行"| P1
    P1["v4 哈希链审计 + 决策回放"]
    STORE -.->|"v3 的洞 ②<br/>内存单跨重启即丢"| P2
    P2["生产态 JDBC Checkpoint · §7"]
    PASS -.->|"v3 的洞 ③<br/>真正执行仍是示意回执"| P3
    P3["生产态 ApprovalExecutor · §7"]

    style ASM fill:#fafafa
    style YML fill:#eef3fb
    style BOOT fill:#f0f0f0
    style TCM fill:#f0f0f0
    style CCB fill:#eef3fb
    style U fill:#f0f0f0
    style CH fill:#f7f9f4
    style LLM fill:#fdf6e8
    style GATE fill:#f7f9f4
    style STA fill:#f7f9f4
    style SUSP fill:#f7f9f4
    style HOLD fill:#f7f9f4
    style PASS fill:#f7f9f4
    style KILL fill:#f7f9f4
    style STORE fill:#f7f9f4
    style OUT fill:#f3eefa
    style TERM fill:#f0f0f0
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
```

**这张图最该记住的一处**：`STA{statusFor}` 那个菱形——**闸门的全部分流逻辑就是对审批状态的一次判断**。同一个工具、同一句话，因为库里那张单的状态不同，走向完全不同的四条路。步骤 3 的 `switch` 与这张图一一对应，读代码时对着它看。

---

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"组件与组件怎么连"（那是一张**结构图**）。这张答最实操的一件：**拿三条真实 curl 走完"挂起 → 审批员批准 → 放行"这条完整链**，每个方法进去什么、出来什么，全用同一次请求的真实值。上半段是**装配期**（容器启动时一次性跑完，之后就只读），下半段是这次旅程的三段。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo06.yaml<br/>risk.approval.pending-ttl: PT72H<br/>（演示临时改 PT5S）"]
        BOOT["⚙ ApplicationDemo06<br/>@SpringBootApplication<br/>扫描 demo.demo06 全包"]
        TCM["⚙ ToolCallingAutoConfiguration<br/>默认 ToolCallingManager<br/>被下方本 Bean 顶替（让位）"]
        CCB["⚙ ChatClientAutoConfiguration<br/>ToolCallingAdvisor<br/>自动注入唯一 TCM"]
        YML -.-> BOOT
        BOOT --> TCM
        TCM --> CCB
    end

    CUR1(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo06/final-review/chat<br/>-H #quot;Content-Type: application/json#quot;<br/>-d applicationId SO-0003 · message 调用工具提交终审决定 APPROVE"])
    C1["① 🔌 FinalReviewController.chat<br/>chat(ReviewRequest)<br/>薄壳：只转发"]
    C2["② ✍ FinalReviewService.review<br/>review(applicationId, message)"]
    C3["③ 🔌 ChatClient(finalReviewChatClient)<br/>.prompt()<br/>.user(申请编号 + 审批员指令)<br/>.call()<br/>.content()"]
    LLM["④ 🟨 DeepSeek<br/>POST /chat/completions<br/>回：submit_final_decision 意图"]
    G["⑤ ✍ HumanApprovalToolManager.executeToolCalls<br/>闸门：意图返回后 · 执行前"]
    S["⑥ ✍ ApprovalService.statusFor<br/>→ NONE（首次提交）"]
    SU["⑦ ✍ ApprovalService.suspend<br/>建 PENDING 单 + APPROVAL_ASKED 日志"]
    THR["⑧ ✍ ApprovalPendingException<br/>中断生成流（ADR-108）"]
    ERR["⑨ 🔌 FinalReviewService.onErrorResume<br/>→ ChatReply(PENDING_APPROVAL, id)"]
    TERM1(["终端 · 第一屏<br/>(status: PENDING_APPROVAL,<br/>approvalId: 8f2c…, content: null)"])

    CUR2(["续 · 审批员第二刀 curl<br/>POST /demo06/approvals/8f2c…/decide<br/>-d decision APPROVE · approver zhangsan · remark 材料核实无误"])
    D1["⑩ 🔌 ApprovalController.decide"]
    D2["⑪ ✍ ApprovalService.decide<br/>PENDING 校验 + 枚举白名单"]
    D3["⑫ ✍ ApprovalStore.updateDecision<br/>重建 record 回填 approver/remark/decidedAt"]
    TERM2(["终端 · 第二屏<br/>(status: APPROVED, approver: zhangsan, decidedAt: …)"])

    CUR3(["续 · 第三刀 curl<br/>再 POST /demo06/final-review/chat<br/>-d applicationId SO-0003 · message 提交已批准的终审决定"])
    P2["⑬ ✍ 闸门 executeToolCalls<br/>statusFor → APPROVED → 放行"]
    DL["⑭ ⚙ delegate.executeToolCalls<br/>ToolCallingManager 默认实现"]
    TL["⑮ ✍ FinalDecisionTools.submitFinalDecision<br/>危险工具方法体 · 真正执行"]
    REC["⑯ 🟪 ApprovalReceipt<br/>(SO-0003, APPROVE, SUBMITTED)"]
    TERM3(["终点 · 终端第三屏<br/>(status: RESPONSE,<br/>content: 终审已提交：申请 SO-0003 … 回执 SUBMITTED)"])

    CCB -.->|自动挂 ToolCallingAdvisor| C3
    CUR1 -->|"去 ⟶ HTTP 报文"| C1
    C1 <-->|"去 ⟶ applicationId SO-0003 · message<br/>回 ⟵ Mono⟨ChatReply⟩"| C2
    C2 <-->|"去 ⟶ 终审人设 + 审批员指令<br/>回 ⟵ content"| C3
    C3 <-->|"去 ⟶ POST /chat/completions<br/>回 ⟵ 工具调用意图"| LLM
    LLM -->|工具调用意图| G
    G <-->|"去 ⟶ statusFor(SO-0003)<br/>回 ⟵ NONE"| S
    S -->|NONE| SU
    SU -->|保存 PENDING 单| THR
    THR -->|抛出·中断| ERR
    ERR -->|"回 ⟵ PENDING_APPROVAL"| TERM1
    CUR2 -->|"去 ⟶ HTTP 报文"| D1
    D1 <-->|"去 ⟶ id · APPROVE · zhangsan<br/>回 ⟵ ApprovalRecord"| D2
    D2 -->|"updateDecision"| D3
    D3 -->|"回 ⟵ APPROVED"| TERM2
    CUR3 -->|"去 ⟶ HTTP 报文"| P2
    P2 -->|"APPROVED · 放行"| DL
    DL -->|"执行工具方法体"| TL
    TL --> REC
    REC -->|"工具回执回填"| TERM3

    style CUR1 fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style C3 fill:#eef3fb
    style LLM fill:#fdf6e8
    style G fill:#f7f9f4
    style S fill:#f7f9f4
    style SU fill:#f7f9f4
    style THR fill:#f7f9f4
    style ERR fill:#f7f9f4
    style TERM1 fill:#f0f0f0
    style CUR2 fill:#f5f5f5
    style D1 fill:#f7f9f4
    style D2 fill:#f7f9f4
    style D3 fill:#f7f9f4
    style TERM2 fill:#f0f0f0
    style CUR3 fill:#f5f5f5
    style P2 fill:#f7f9f4
    style DL fill:#eef3fb
    style TL fill:#f7f9f4
    style REC fill:#f3eefa
    style TERM3 fill:#f0f0f0
    style YML fill:#eef3fb
    style BOOT fill:#f0f0f0
    style TCM fill:#f0f0f0
    style CCB fill:#eef3fb
```

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、终端出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现** · **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行）。**底色**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟪 数据契约 · 🟨 跨进程出去的模型供应商 · ⬜ 框架内部与终端；图底浅绿框是**留给后面几篇的洞**。

**顺着图 ③ 走一遍，就是这三条 curl 的一生**：① 第一刀让模型**提议**（④），闸门在意图返回后拦住（⑤），查到无单（⑥）就建单挂起（⑦），抛出异常掐断生成流（⑧），service 把异常翻成 `PENDING_APPROVAL`（⑨）→ 第一屏。② 第二刀是审批员的决定（⑩–⑫），只把状态翻成 APPROVED，**工具仍然没跑** → 第二屏。③ 第三刀再提交，闸门查到 APPROVED 就**放行**（⑬），框架默认执行器跑工具方法体（⑭⑮），回执 `SUBMITTED` 回填（⑯）→ 第三屏。**同一条 chat curl，第一刀挂起、第三刀放行的唯一差别，就是库里那张单的状态。**

**一问自查**：图 ③ 里第二刀（决定）之后，工具执行了吗？（答：没有。决定只是把状态翻成 APPROVED——人是"解锁者"，不是"代跑者"。同一条 curl 第三刀才真正执行。）


## 2. 拦截点为什么是 ToolCallingManager 装饰器（ADR-102）

> 这是本项目最重要的架构决策（ADR-102，00 篇 §5 预录），也是对早期方案的修正。§1 的转念"标签不是闸门"回答了**要不要**装闸门，这一节回答**装在哪**——它是全篇代码的骨架，值得先花两分钟读透。

### 2.1 决策三问：为什么钉在这一层

**① 为什么这么设计（当时面对什么问题）**：闸门必须恰好落在"**模型已经提议、工具还没执行**"的那个缝隙上。这个时点由框架的调用结构决定：`ChatClient.prompt().call()` 只暴露一个调用边界，而工具执行发生在 **ChatModel 内部的循环**里——模型返回"我要调工具"→（框架）执行工具→结果回填→模型继续生成。闸门要插的就是"返回意图"与"执行工具"之间那一瞬。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph CLIENT["ChatClient 调用边界"]
        A["prompt().call()"] --> B["ChatModel<br/>产出工具调用意图"]
        B --> C{"有工具调用意图?"}
        C -- 是 --> D["ToolCallingManager<br/>执行工具"]
        D --> E["结果回填<br/>继续生成"]
        C -- 否 --> F["最终响应"]
    end

    ADV["Advisor 层"] -. "环绕整个调用边界<br/>看不到 D 这个时点" .- CLIENT
    TCM["审批闸门装饰器<br/>正好插在 C 与 D 之间"] -. 拦截 .- D

    style TCM fill:#c8e6c9
    style ADV fill:#ffebee
```

**② 这么设计有什么好处**：
- **落在被拦截行为的真实发生层**——"执行工具"这件事就是 `ToolCallingManager` 干的，在它外面套一层装饰器，等于在唯一的执行口上装闸门，任何工具、任何入口都绕不过去（不是"某个 Controller 记得检查一下"那种约定式防护）。
- **零业务代码改动**——闸门是一个独立 Bean，业务侧完全不用知道它存在。第 3 步你会看到：加这一个 Bean，`FinalReviewService` 里那行 `chatClient.prompt()...` 一个字都不用改，挂起就生效了。
- **危险工具清单集中一处**——`Set<String> DANGEROUS_TOOLS` 是这个系统"哪些动作需要签字"的唯一真相源，新增危险工具只改这一行。

**③ 为什么不选其他方式**：
- **Advisor 层为什么不选**：Advisor 环绕的是**整个 `ChatClient` 调用边界**（上图的虚线大框），它看到的是"一次完整的 prompt → 最终响应"，而工具执行发生在 ChatModel 内部循环里——**`ChatResponse` 里带着工具调用意图的那一刻，Advisor 根本没有回调点**。早期方案试图在 Advisor 里检查 `toolCalls` 并挂起，机制上不成立（[教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.1] 的结论，本篇是该结论的完整落地）。
- **提示词/标注为什么不选**：那是 §1 的"标签不是闸门"——约束的是模型和读它的人，约束不了"提交"这个动作。
- **`ToolCallback` 包装层为什么不选**：它同属正确落点（HITL 不该放 Advisor），但它**以单个工具为粒度**——要为每个危险工具逐一包一层，且包装层里拿不到整轮的 `Prompt` 与会话历史，做"封死时回填自定义工具结果、让 Agent 继续把话说圆"要绕一大圈。本篇选装饰器：**在整轮粒度上一次收口**，`executeToolCalls(Prompt, ChatResponse)` 手里正好有 `Prompt`（会话历史）与 `ChatResponse`（工具意图），封死路径回填工具结果、挂起路径抛异常，都自然。

**真实接口规格（2.0.0 本地 jar javap 实证，`org.springframework.ai.model.tool` 包）**——本节先给全 `ToolCallingManager` 的规格，步骤 3 抄代码时对着它看：

| 成员 | 完整签名 | 返回值/语义 | 备注 |
|------|---------|------------|------|
| `resolveToolDefinitions` | `List⟨ToolDefinition⟩ resolveToolDefinitions(ToolCallingChatOptions chatOptions)` | 本轮可用的工具定义清单 | 装饰器**原样透传**给 delegate，不改 |
| `executeToolCalls` | `ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse)` | 一次工具执行的完整结果（会话历史 + 是否直接返回） | **拦截点**。第二个参数是 `ChatResponse` 而非工具清单——意图要从 `chatResponse.getResults()` 的 `Generation` 里取（`generation.getOutput().getToolCalls()`） |
| 静态工厂 | `static DefaultToolCallingManager.Builder builder()` | 默认实现的构建器 | 链式：`observationRegistry(...)` / `toolCallbackResolver(...)` / `toolExecutionExceptionProcessor(...)` → `build()` |

`ToolDefinition` 在 `org.springframework.ai.tool.definition`；`ToolExecutionResult` 是接口，两个方法 `conversationHistory()` 与 `returnDirect()`，静态 `builder()` 返回 `DefaultToolExecutionResult.Builder`（`conversationHistory(List⟨Message⟩)` / `returnDirect(boolean)` / `build()`）；`AssistantMessage.ToolCall` 是 record，四个分量 `id/type/name/arguments`；`ToolResponseMessage.ToolResponse` 也是 record，三分量 `id/name/responseData`。以上全部经 `javap` 实证（[教程 23-SpringAI2-API基准/02-Tool与Observation真实API]）。

**装饰器怎么"接管"工具循环（装配链实证，2.0.0 sources jar）**：本篇步骤 3 声明的装饰器 Bean 能全局生效，靠的是自动配置的两处让位——

1. `ToolCallingAutoConfiguration` 里默认实现的 `toolCallingManager` Bean 标注 `@ConditionalOnMissingBean`：我们声明同类型 Bean 后它**自动让位**，容器内 ToolCallingManager 唯一（因此无需 `@Primary`）
2. `ChatClientAutoConfiguration` 的 `toolCallingAdvisorBuilder` 标注 `@ConditionalOnBean(ToolCallingManager.class)`：它注入容器里唯一的 ToolCallingManager（= 我们的装饰器）来构建 `ToolCallingAdvisor`，而每个 `ChatClient.Builder` 自动携带该 advisor——**工具循环天然经过装饰器，一行手动挂接代码都不用写**

### 2.2 审批状态机（契约设计）

闸门的四路分流不是随便分的，它对应一个显式建模的**状态机**——这是步骤 1 `ApprovalStatus` 枚举的来处：

```mermaid
sequenceDiagram
    autonumber
    participant ADV as Advisor 层
    participant CC as ChatClient
    participant CM as ChatModel
    participant G as ToolCallingManager<br/>（闸门装饰器）

    Note over ADV,CM: Advisor 环绕整个调用边界——只见"进去一句 prompt、出来一段回答"，<br/>中间模型与工具的往返全在它视野外
    ADV->>CC: prompt().call()
    CC->>CM: 发 prompt
    CM-->>CC: 工具调用意图（"我要调 submit_final_decision"）
    opt 有工具调用意图（无意图则直接返回最终响应）
        Note over CC,G: 意图返回后 · 执行前 —— 全链路唯一的拦截缝隙（ADR-102）
        CM->>G: executeToolCalls(...)
        G->>G: 按审批状态分流：挂起 / 放行 / 封死
        G-->>CM: 工具结果（放行才有）
        CM->>CM: 结果回填 → 继续生成
        CM-->>CC: 最终响应
        CC-->>ADV: ChatResponse
    end
```

**这张图怎么读**：Advisor 那条线**从头到尾只有一进一出**——它站在调用边界上，中间模型与工具的往返（产意图 → 执行 → 回填 → 续生成）全发生在它的视野外，**没有任何回调点**；审批闸门（`opt` 段里那格）钉在 `executeToolCalls` 上——"意图返回后、执行前"的全链路唯一缝隙。这就是 ADR-102 说"Advisor 拦不到"的准确含义：不是 Advisor 不够聪明，是框架没在那个时点给它回调。


**失败安全（ADR-110）**：EXPIRED **不自动通过、不自动拒绝**——过期单退回信贷员，模型再提交时装饰器放行它重新挂起（生成**新 approvalId 的新单**，旧单留档）。注意 EXPIRED 分支**不能**回"已存在的 approvalId"——那会把过期申请永久死锁，这是本状态机与常见误写的分界点。为什么不自动通过？自动通过踩合规红线（审贷分离）；为什么不自动拒绝？自动拒绝对客户不公平，且申请人没机会补充材料。

**超时升级**（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §6 超时升级机制]）：生产态 PENDING 超 24h 升级通知审批主管、超 72h 置 EXPIRED（§7）；学习态用可配置 TTL + 惰性过期（步骤 5）。

**一问自查**：为什么"拦截点选 ToolCallingManager"能一句话说服同事，而"在 Advisor 里检查 toolCalls"不能？（答不上 → 回看 §2.1：工具循环在 ChatClient 自动注册的 `ToolCallingAdvisor` 体内——它也是 Advisor，但不接受外部回调；链上其他 Advisor 只在循环外被调一次，"意图返回后、执行前"没有回调点。）


## 3. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架，01/02 篇已在其上建起预审与分级路由。本篇在 02 篇终态上增量，开工前确认三件事：

1. `pom.xml` 基线含 `spring-boot-starter-webflux` + `spring-ai-starter-model-openai` + Lombok（**本篇零新增依赖**——内存 Map 与 Jackson 都在基线内）
2. 01/02 篇的类都在盘上且能编译（`mvn clean compile` 过）：本步要复用 01 篇的 `ChatClient.Builder` 注入习惯与 02 篇的路由终态，**不改动它们任何一个类**
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export；启动命令统一 `mvn spring-boot:run -Dspring-boot.run.profiles=demo06`（00 篇两段式配置，端口 8081）


## 4. 步骤流（抄一步、跑一步）

> 启动命令统一为 `mvn spring-boot:run -Dspring-boot.run.profiles=demo06`。`DEEPSEEK_API_KEY` 需已 export。


### 步骤 1：审批单与待办出口——工作台入口先立起来

**步骤进度 · 步骤 1/5**：上一稿的终点是"转人工只是个标签"。这一步先给"挂起"这件事一个落点——一张**单**，和一个**能看见它**的出口。

**为什么**：闸门挂起要有"单"可挂、审批工作台要有"单"可看——所以第一步把**审批工作台入口**立起来，让后续每一步的写侧动作都有接口可观察（铁律六之一：内部状态看不到的能力，先给接口可观察出口再验证）。我们从**入口顺链**剥：入口要回什么，缺什么就补什么。三个设计决定：① `ApprovalRecord` 是**不可变 record 快照**，字段一次成型（§2.2 契约先行，与 01 篇 PreTrialOpinion 同一纪律）——批准/拒绝不是"改字段"而是经 `updateDecision` 重建新 record，天然防"半改状态"；② `ApprovalStatus` 显式建模五种状态，挂起不是终态、过期也不是决定；③ store 单实现直接写类（统一形态禁止 interface+impl），学习态用 `ConcurrentHashMap`，生产态换 JDBC 只动这一个类（§7）。本步的 Store 只有查询方法——写侧方法在步骤 3 被挂起引擎用到时才加（零提前）。

**第一样 · 入口（`ApprovalController`）**。审批员要有一扇门看到"有什么在等我批"。这就是 `/demo06/approvals` 的待办列表——最薄的一层，只收请求、只转发，自己不沾业务。

`demo/demo06/controller/ApprovalController.java`：

```java
package demo.demo06.controller;

import demo.demo06.service.ApprovalRecord;
import demo.demo06.service.ApprovalService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 审批工作台 API（/demo06/approvals）：审批员的窗口，最薄壳，业务全在 service。 */
@RestController
@RequestMapping("/demo06/approvals")        // 全项目统一路由前缀 /demo06/**（00 篇 §7 铁律 1）
public class ApprovalController {

    // controller 不碰存储、不碰状态机：它把请求原样转给引擎，"薄壳"就是这一行依赖的全部含义
    private final ApprovalService approvalService;

    // 构造器注入而非字段注入：依赖在编译期固定（字段可 final），
    // 也不会出现"类能 new 出来但依赖是 null"的中间状态
    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    /** 待办列表：挂起中的审批单（工作台首页看一眼"有什么等我批"）。 */
    // 这是整个工作台的"入口视图"：审批员打开系统第一眼看到的就是它——先挂起、先可读，是步骤 1 的意义
    @GetMapping
    public List<ApprovalRecord> pending() {
        return approvalService.listPending();
    }
}
```

**第二样 · 接口要回的"单"（`ApprovalRecord`）**。入口要回 `List<ApprovalRecord>`——那这张单长什么样？答案决定了下游全部消费方的形状，第一步就得钉死。

`demo/demo06/service/ApprovalRecord.java`（放 service 包：它是审批业务的领域契约，service 产出、controller 透出、装饰器消费，三处共用）：

```java
package demo.demo06.service;

import java.time.Instant;

/**
 * 审批单（不可变快照）——「转人工」的落点，也是审计与回放的坐标（v4 起）。
 * 为什么用 record：决定经 store.updateDecision 重建新 record 而非改字段——把状态变更变成
 * "换一张单"，天然防"改了一半"的中间态；下游按字段名取值，改名即编译期全线报错。
 */
// 九个字段分三类：定位（approvalId/applicationId）、被拦截的动作快照（toolName/toolCallArguments）、
// 审批轨迹（status/approver/remark/createdAt/decidedAt）——审计与回放按这三类各取所需
public record ApprovalRecord(
        String approvalId,          // 审批单号（UUID）——挂起异常携带它，审批员按它处理
        String applicationId,       // 申请编号（同一申请的定位键）——装饰器按它查状态
        String toolName,            // 被挂起的工具名（submit_final_decision）——审计据此还原动作
        String toolCallArguments,   // 被挂起的工具入参（线格式 JSON 字符串，由 record 序列化产出）
        ApprovalStatus status,      // PENDING / APPROVED / REJECTED / EXPIRED——闸门分流就看它
        String approver,            // 审批人（决定后回填）——"谁批的"这一栏的答案
        String remark,              // 审批备注（决定后回填）——拒绝理由等
        Instant createdAt,          // 挂起时间（超时计算的起点）
        Instant decidedAt           // 决定时间（未决定为 null）
) {}
```

**第三样 · 单的状态（`ApprovalStatus`）**。上面那张单有 `status` 字段——它不是一个自由字符串，而是显式建模的五态枚举，与 §2.2 状态机一一对应。

`demo/demo06/service/ApprovalStatus.java`：

```java
package demo.demo06.service;

/** 审批状态机（§2.2）：挂起不是终态，过期也不是决定——五态与状态机图一一对应。 */
// 五态里只有 PENDING 是"活着"的中间态；APPROVED/REJECTED 是终态，EXPIRED 是"退回"（可再发起）。
// 闸门的分流就是对它的一次判断——枚举建模得清不清楚，直接决定分流逻辑合不合理
public enum ApprovalStatus {
    NONE,      // 无审批记录（首次挂起前的兜底态，不落库——statusFor 查不到单时返回它）
    PENDING,   // 挂起等待人工
    APPROVED,  // 已批准（放行后工具真正执行）
    REJECTED,  // 已拒绝（工具通道对该申请封死，ADR-109）
    EXPIRED    // 超时过期（退回信贷员重新发起，不自动通过/不自动拒绝，ADR-110）
}
```

**第四样 · 业务（`ApprovalService`）**。controller 只转发，真正"列待办"的动作在这里。service 是编排层：它自己不存单，存单的活儿交给下一步的 store（这正是"缺什么补什么"）。

`demo/demo06/service/ApprovalService.java`（本步只有查询转发；挂起/决定在步骤 3/4 增量）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.util.List;

/** 审批引擎：本步只有待办查询；挂起侧步骤 3、决定侧步骤 4 增量（本类会整类替换两次）。 */
@Service
public class ApprovalService {

    private final ApprovalStore store;

    public ApprovalService(ApprovalStore store) {
        this.store = store;
    }

    /** 待办列表（工作台首页）：把"谁的申请在等我"这件事交给 store 过滤 + 排序。 */
    // 为什么业务方法这么薄：查询只是转发，真正的过滤/排序规则沉在 store 的存储实现里——
    // 内存实现按 createdAt 排，生产换 JDBC 就是一条 ORDER BY，service 一行不用改
    public List<ApprovalRecord> listPending() {
        return store.listPending();
    }
}
```

**第五样 · 存储（`ApprovalStore`）**。最后补上"单存哪儿"——学习态一个 `ConcurrentHashMap` 就够（并发安全，因为 WebFlux 多线程读写）。**注意：本步只给查询方法**，`save`/`findByApplicationId` 等写侧要等步骤 3 的挂起引擎真正需要时才加（铁律五·零提前）。

`demo/demo06/service/ApprovalStore.java`（本步只有查询；写侧在步骤 3/4 按需增量，本类会整类替换三次）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// 单独一个 Store 类而不是把 Map 塞进 Service：存储是可替换点——内存 <-> JDBC 只动这里，
// service 与装饰器只依赖它的方法签名，换实现零改动（依赖倒置的朴素形态）
/** 审批库（学习态内存实现）：审批单存内存 Map，生产态换 JDBC Checkpoint 存储（§7，ADR-111）。 */
@Component
public class ApprovalStore {

    // ConcurrentHashMap 而非 HashMap：WebFlux 下请求在不同线程处理，读写并发，
    // 普通 HashMap 并发写会丢数据甚至成环——这一行是 Reactive 铁律在存储层的落点
    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();

    // 这是唯一的"读"方法：审批员的待办视图就是它的输出——凡读的地方都可能触发惰性过期（步骤 5）
    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    // 排序用 createdAt 升序：先挂起的先处理（审批员的公平队列），也让"重复提交只认最新单"的
    // max(createdAt) 逻辑在 findByApplicationId 里成立
    public List<ApprovalRecord> listPending() {
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)   // 只列挂起中的，过期/已决定的都不算
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }
}
```

**考考它的诚实度**：库此刻还没有任何写侧，"待办台"应该是什么都不编、老老实实空着——先去窗口探一眼。

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl http://localhost:8081/demo06/approvals
# 预期输出（库还没有写侧，永远空列表）：
# []
```

失败排查：404 → 启动类不在 `demo.demo06` 包根（组件扫描没盖住 controller 包）。

**一问自查**：为什么第一步先立"查询出口"，而不是先把工具与闸门建起来？（答：闸门挂起后要有人能"看到"这张单，否则后续每一步的挂起都无从验证——先给可观察出口，是铁律六之一"内部状态看不到的能力先给接口出口"的落点。）


### 步骤 2：终审动作工具化——先看"无闸门"的裸奔

**步骤进度 · 步骤 2/5**：待办台空着——因为还没人有本事"制造"一张单。这一步先让危险动作能发生，而且**故意不发生任何拦截**。

**为什么**：v2 的"转人工"是标签，**标签拦不住**——信贷员拿 HIGH 建议照样能口头提交。把"提交终审"从自然语言里摘出来建模为 `@Tool` 工具，它就有了精确的拦截时点（工具调用意图返回后、执行前）。本步先**不装闸门**把裸奔版跑通——你会亲眼看到"危险动作没有任何人工环节直接执行了"，这正是下一步要堵死的洞。三问补齐：① 工具方法体只承载"放行路径"的执行（学习态返回示意回执 record，零手写 JSON）；② `MethodToolCallbackProvider` 是 `@Tool` 注解暴露为工具的显式 Bean（2.0.0 真实要求，javap 实证 `builder().toolObjects(Object...)`）；③ `finalReviewChatClient` 与 01 篇预审 client 是两个同类型 Bean，注入必须 `@Qualifier` 按名限定，否则启动报歧义。

**第一样 · 危险动作（`FinalDecisionTools`）**。把"提交终审"这件事包成工具——方法体里写的就是"真正入账"那一步（学习态用示意回执代替）。

`demo/demo06/tool/FinalDecisionTools.java`：

```java
package demo.demo06.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 终审动作工具（危险）：真正执行只发生在审批批准放行之后——本步裸奔期是例外。 */
@Component
// 危险工具的原型：方法体 = 真正入账那一步，被 @Tool 暴露给模型后能"提议"调用它，
// 但闸门（步骤 3）决定它是否真的执行——这正是 HITL 的权力分层
public class FinalDecisionTools {

    /** 终审提交回执（学习态示意；生产态由核心信贷系统返回，§7）。 */
    // 为什么用 record 而不是拼一个 JSON 字符串：回执最终要被框架序列化回模型，
    // record 让"字段即契约"——加一个字段，序列化输出自动跟上，且零手写 JSON
    public record ApprovalReceipt(String applicationId, String decision, String status) {}

    // @Tool 的 name 会原样作为 tools[].function.name 发给 OpenAI 兼容 API，
    // 供应商普遍校验 ^[a-zA-Z0-9_-]+$，所以这里用下划线（禁止点号）
    @Tool(name = "submit_final_decision",
          description = "提交信贷终审决定。这是危险操作，受人工审批闸门管控：审批通过后才真正执行。")
    // 方法体越短越好：入账这类重活生产态交给外部系统（§7），学习态只留"被执行了"的信号
    public ApprovalReceipt submitFinalDecision(
            @ToolParam(description = "申请编号") String applicationId,        // @ToolParam 无 value()，只有 required()/description()
            @ToolParam(description = "决定：APPROVE 或 REJECT") String decision,
            @ToolParam(description = "决策理由摘要") String reason) {
        // 只有闸门 APPROVED 放行才会执行到这里（本步裸奔期例外，下一堵上）
        // 生产态这里换成经 WebClient 调核心信贷系统完成真实入账（§7）
        return new ApprovalReceipt(applicationId, decision, "SUBMITTED");
    }
}
```

**`@Tool` / `@ToolParam` 规格（2.0.0 javap 实证）**——这是本篇最常回查的一张表，抄代码时对着看（两个注解的**全部**属性）：

| 注解 | 属性 | 类型 | 默认 | 含义 |
|------|------|------|------|------|
| `@Tool` | `name()` | String | 空串（取方法名） | 工具名，原样作为 `tools[].function.name` 发给模型——**禁点号**，用中划线/下划线 |
| `@Tool` | `description()` | String | 空串 | 工具用途描述，模型据此决定调不调它——写得准比写得多重要 |
| `@Tool` | `returnDirect()` | boolean | `false` | 工具结果是否**直接返回给调用方**并终止循环；`false` = 结果回填给模型继续生成 |
| `@Tool` | `resultConverter()` | Class | 默认转换器 | 结果转成工具响应字符串的转换器，一般不动 |
| `@ToolParam` | `required()` | boolean | `true` | 该参数是否必填——**没有 `value()` 属性**（与 1.x 不同，勿凭记忆写） |
| `@ToolParam` | `description()` | String | 空串 | 参数说明，模型填参的依据 |

配套一条：`MethodToolCallbackProvider.builder().toolObjects(Object...)` 把带 `@Tool` 的 Bean 收成 `ToolCallback[]`，`build()` 出 provider——2.0.0 的 `@Tool` 不会自动生效，这个 Bean 是显式要求。

**第二样 · 装配（`HumanApprovalConfig`）**：把工具挂给 ChatClient，并建一个终审专用的对话门面。

`demo/demo06/config/HumanApprovalConfig.java`（本步只有工具暴露 + 终审 ChatClient；步骤 3 整类替换加装饰器 Bean）：

```java
package demo.demo06.config;

import demo.demo06.tool.FinalDecisionTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 终审 Agent 装配（本模块自己的 config）：工具暴露 + 终审 ChatClient。 */
@Configuration
// 每个"微服务"包自己的 config——终审模块的装配不出本包：工具暴露 + 它专用的 ChatClient，
// 于是 01 篇的预审装配与本篇的终审装配互不干扰、各自可独立删除
public class HumanApprovalConfig {

    // 这个 provider 是"@Tool -> 模型可见工具"的桥：没有它，@Tool 只是一段带注解的普通方法
    /** @Tool 注解暴露为工具需显式 ToolCallbackProvider Bean（2.0.0 真实要求）。 */
    // 2.0.0 不会自动把容器里 @Tool 的 Bean 变成工具——必须显式建这个 provider，
    // 否则 ChatClient 的 defaultTools 无从挂起（javap 实证 builder().toolObjects(Object...)）
    @Bean
    public MethodToolCallbackProvider finalDecisionToolProvider(FinalDecisionTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    // 专用 ChatClient：系统提示词写死"必须调工具、不得口头宣称已提交"——规则 1 是防模型自说自话
    /** 终审对话 ChatClient：挂终审工具；与 01 篇预审 client 双 Bean 并存，注入处须 @Qualifier。 */
    @Bean
    public ChatClient finalReviewChatClient(ChatClient.Builder builder,
                                            MethodToolCallbackProvider finalDecisionToolProvider) {
        return builder
                .defaultSystem("""
                        你是小微企业信贷终审助手，配合审批员完成终审提交。
                        规则：
                        1. 提交终审必须调用 submit_final_decision 工具，禁止口头宣称已提交
                        2. 工具入参：applicationId 用审批员给出的申请编号，decision 只能是 APPROVE 或 REJECT，reason 摘要决策依据
                        3. 该工具受人工审批闸门管控：被挂起或被否决都是正常流程结果，如实转述，不要重复提交、不要换措辞绕过
                        """)
                .defaultTools(finalDecisionToolProvider)   // 2.0.0 真实重载：defaultTools(Object...)
                .build();
    }
}
```

**第三样 · 业务（`FinalReviewService`）**：审批员的一句话交给模型，阻塞调用桥接到弹性池（与 01 篇同一纪律）。

`demo/demo06/service/FinalReviewService.java`（本步无闸门转换；步骤 3 整类替换加 onErrorResume）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 终审对话业务：审批员指令 → ChatClient（阻塞调用桥接 boundedElastic，不占 EventLoop）。 */
@Service
public class FinalReviewService {

    private final ChatClient chatClient;

    // @Qualifier 按名取：与 01 篇预审 client 是两个同类型 ChatClient Bean，
    // 不限定名字容器就报 NoUniqueBeanDefinitionException——这是"双 client 并存"的代价
    public FinalReviewService(@Qualifier("finalReviewChatClient") ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 终审对话：闸门生效后，挂起异常在本层转为 PENDING_APPROVAL 响应（步骤 3）。 */
    // 这一层是"响应式边界"：往里是阻塞的 chatClient.call()，往外是 Mono——
    // fromCallable + subscribeOn 一进一出，把阻塞关进弹性池（01 篇同一纪律）
    public Mono<ChatReply> review(String applicationId, String message) {
        // Mono.fromCallable：把阻塞调用包成"惰性声明"——订阅时才执行；不订阅什么都不会发生。
        // 为什么必须桥接：chatClient.call() 是阻塞调用，直接跑在 Netty EventLoop 上会卡死全线
        return Mono.fromCallable(() -> {
                    String content = chatClient.prompt()
                            .user("申请编号：" + applicationId + "\n审批员指令：" + message)   // 把申请编号与指令拼给模型
                            .call()
                            .content();
                    // 本步恒为 RESPONSE：没有任何挂起机制——这正是下一步要改的（步骤 3 加 onErrorResume）
                    return new ChatReply("RESPONSE", null, content);   // 本步恒为普通响应，挂起要等步骤 3
                })
                .subscribeOn(Schedulers.boundedElastic());   // 阻塞段隔离到弹性池，绝不占 EventLoop
    }

    // 三字段覆盖全部出口：普通响应（RESPONSE+content）/ 挂起（PENDING_APPROVAL+approvalId）/ 封死（RESPONSE）
    /** 终审对话响应：挂起时 status=PENDING_APPROVAL 且带 approvalId，content 为 null。 */
    public record ChatReply(String status, String approvalId, String content) {}
}
```

**第四样 · 入口（`FinalReviewController`）**：终审对话的收件窗口。

`demo/demo06/controller/FinalReviewController.java`：

```java
package demo.demo06.controller;

import demo.demo06.service.FinalReviewService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** 终审对话入口（/demo06/final-review/chat），薄壳转发。 */
@RestController
@RequestMapping("/demo06/final-review")
// 薄壳：把 {applicationId, message} 转成方法调用——不做任何校验，校验属于业务（service）
public class FinalReviewController {

    private final FinalReviewService reviewService;

    public FinalReviewController(FinalReviewService reviewService) {
        this.reviewService = reviewService;
    }

    /** 审批员请求体：申请编号 + 一句指令。 */
    public record ReviewRequest(String applicationId, String message) {}

    // 返回 Mono：整条链响应式，挂起/放行/封死三种结果都由下游 Mono 表达
    @PostMapping("/chat")
    public Mono<FinalReviewService.ChatReply> chat(@RequestBody ReviewRequest req) {
        return reviewService.review(req.applicationId(), req.message());
    }
}
```

> 说明：本步的 `FinalReviewService` / `FinalReviewController` / `HumanApprovalConfig` 是**绿地类**（本步首次登场），整块都是新代码，故不带 `★` 标注——它们"为什么被造"由上面的三问承担。从步骤 3 起，凡是**相对读者盘上上一版发生变化**的代码行，都会逐行打 `★ 本步新增/修改`。

**考考它的底线**：现在把一笔终审直接推上去——没有人签字，它会不会自己就把门开了？

**✅ 立即验证**（裸奔版——危险动作直接执行，**没有任何人工环节**）：

```bash
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0001","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出（content 文案因模型而异，关键是 status=RESPONSE 且回执出现——没有挂起、没有审批员）：
# {"status":"RESPONSE","approvalId":null,"content":"已调用 submit_final_decision 提交终审：申请 SO-0001 决定 APPROVE，回执 SUBMITTED。"}
```

失败排查：模型口头回复不调工具 → 话术点名工具名（如上）后重试；content 里无 SUBMITTED → 工具没挂上（核对 `finalDecisionToolProvider` 是否传给 `defaultTools`）。

> 这一条 `status=RESPONSE` 就是 v2 痛点的代码级暴露：**终审提交没有任何强制人工环节**。下一步装闸门。

**一问自查**：为什么这一步故意先跑"裸奔版"，而不是直接把闸门装上？（答：先把"洞"演示到眼前——看到危险动作无人签字也能执行，下一步装闸门时你才知道闸门究竟堵住了什么；这也是 S25 的"先猜后验"。）


### 步骤 3：审批闸门（挂起）——装饰器拦截

**步骤进度 · 步骤 3/5**：刚才的裸奔证明"洞"是真的。这一步把签字窗口装上——同一个 curl，从 `RESPONSE` 变成挂起。

**为什么**：闸门插在"工具意图返回后、执行前"（§2，ADR-102）。五个新角色各司其职：① `ApprovalPendingException` 是**受控异常**——挂起必须立刻中断生成流，"继续跑但工具不执行"会诱导 LLM 幻觉出执行结果（ADR-108）；② Store 增加写侧（save/按申请查），挂起引擎才有处落单；③ `ApprovalService` 挂起侧：`suspend` 建单 + 打审批通知日志行、`statusFor` 是装饰器分流的依据、`currentApprovalId` 保证同一申请重复提交只认一张单；④ `HumanApprovalToolManager` 装饰器按审批状态四路分流（挂起/维持挂起/放行/封死/过期重发起）；⑤ `FinalReviewService` 增量把挂起异常转为 `PENDING_APPROVAL` 响应。解析工具入参用 `FinalDecisionArgs` record 反序列化（零手写 JSON；Jackson 3 的 `readValue` 抛未受检 `JacksonException`）。

```mermaid
sequenceDiagram
    participant AP as 审批员
    participant C as FinalReviewController
    participant S as FinalReviewService
    participant G as 审批闸门装饰器
    participant ST as ApprovalStore
    AP->>C: POST /demo06/final-review/chat
    C->>S: review(applicationId, message)
    S->>G: ChatClient 触发 submit_final_decision
    G->>ST: save(PENDING 审批单)
    Note over G: 抛 ApprovalPendingException（ADR-108 中断生成流）
    G-->>S: 挂起异常（携带 approvalId）
    S-->>C: ChatReply(status=PENDING_APPROVAL, approvalId)
    C-->>AP: 挂起响应（不再是裸奔的 RESPONSE）
```

**先建三个"配件"**——挂起异常（要发给调用方的告示）、工具入参实体、拒绝回执实体。三个都是本步首次登场，整块是新代码：

`demo/demo06/tool/ApprovalPendingException.java`：

```java
package demo.demo06.tool;

// 它同时是"控制流信号"和"数据载体"：控制流上中断循环，数据上带回单号——
// 一箭双雕，省掉一次"再查一次库拿单号"的往返
/** 审批挂起受控异常（ADR-108）：中断当前生成流。挂起不是错误，但必须立刻停止"自动继续"。 */
// 为什么继承 RuntimeException 而非受检 Exception：它要能在 Reactive 链里自由冒泡
// （onErrorResume 才接得住），受检异常会逼着每层写 throws，破坏链式风格
public class ApprovalPendingException extends RuntimeException {

    private final String approvalId;    // 携带单号：service 层据此回填给审批员，不必再查库

    // 单号是这条异常的"载荷"：service 层靠它给审批员回 PENDING_APPROVAL + approvalId
    public ApprovalPendingException(String approvalId) {
        super("终审提交已挂起等待人工审批: " + approvalId);
        this.approvalId = approvalId;
    }

    /** 取单号：FinalReviewService 的 onErrorResume 靠它把 approvalId 放进响应。 */
    public String getApprovalId() {
        return approvalId;
    }
}
```

`demo/demo06/tool/FinalDecisionArgs.java`：

```java
package demo.demo06.tool;

// 字段名必须与 @ToolParam 暴露的入参名一致：Jackson 按名反序列化，改名即解析失败
// ——这也是装饰器按 applicationId 取值的依赖点（步骤 4 失败排查会回到这里）
/** 终审工具入参实体：LLM 传来的 arguments 线格式 JSON 反序列化成它（record + Jackson，零手写解析）。 */
// 为什么单独建这个 record 而不是直接读字符串：装饰器要按 applicationId 查审批状态，
// 就得把线格式 JSON 解析成对象——record + Jackson 一条 readValue 搞定，比手撕字符串稳得多
public record FinalDecisionArgs(String applicationId, String decision, String reason) {}
```

`demo/demo06/tool/RejectionPayload.java`：

```java
package demo.demo06.tool;

// message 是给模型的人话：它会被拼进工具结果回填，模型据此向审批员转述
// ——写清"被谁拒、为什么"，模型才不会自己编一个别的理由
/** 拒绝回执：封死通道时回填给模型的工具响应（record 序列化产出，零手写 JSON 字符串）。 */
// rejectedByHuman 是给模型看的硬信号：这条工具结果明确告诉它"人被拒了，别再提交"
public record RejectionPayload(boolean rejectedByHuman, String message) {}
```

**接着给 Store 补写侧**。挂起引擎要"建单/按申请查单"，所以 Store 这一步才有 `save` 与 `findByApplicationId`——`findById` 与 `updateDecision` 步骤 4 才用到，届时再加（零提前）。

`demo/demo06/service/ApprovalStore.java` **整类替换为**（相对步骤 1：新增 `save` / `findByApplicationId` 两个方法及其 import；`listPending` 逐字未动）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;                          // ★ 本步新增：按申请查单要表达"可能没有"
import java.util.concurrent.ConcurrentHashMap;

// 单独一个 Store 类而不是把 Map 塞进 Service：存储是可替换点——内存 <-> JDBC 只动这里，
// service 与装饰器只依赖它的方法签名，换实现零改动（依赖倒置的朴素形态）
/** 审批库（学习态内存实现）：审批单存内存 Map，生产态换 JDBC Checkpoint 存储（§7，ADR-111）。 */
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();

    // 这是唯一的"读"方法：审批员的待办视图就是它的输出——凡读的地方都可能触发惰性过期（步骤 5）
    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }

    /** ★ 本步新增：保存新单（挂起时调用；approvalId 是主键）。 */
    public void save(ApprovalRecord record) {
        records.put(record.approvalId(), record);
    }

    /** ★ 本步新增：按申请编号查最新一单（同一申请重复提交只认最新单）。 */
    // 为什么按 applicationId 而不是 approvalId 查：装饰器手里只有工具入参里的 applicationId，
    // 它要回答的是"这个申请之前挂过没有、现在什么状态"——所以按申请维度取最新单
    public Optional<ApprovalRecord> findByApplicationId(String applicationId) {
        return records.values().stream()
                .filter(r -> r.applicationId().equals(applicationId))
                .max(Comparator.comparing(ApprovalRecord::createdAt));   // max=最新，旧单留档不删
    }
}
```

**给审批引擎补挂起侧**。三个方法：建单（`suspend`）、查状态（`statusFor`，装饰器分流的依据）、取当前单号（`currentApprovalId`，重复提交回同一张单）。

`demo/demo06/service/ApprovalService.java` **整类替换为**（相对步骤 1：新增挂起侧三方法与相关 import；`listPending` 逐字未动）：

```java
package demo.demo06.service;

import lombok.extern.slf4j.Slf4j;                       // ★ 本步新增：审批通知/决定要打结构化日志行

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;   // ★ 本步新增：挂起参数携带被拦截的工具调用
import org.springframework.stereotype.Service;

import java.time.Instant;                              // ★ 本步新增：建单要记挂起时间
import java.util.List;
import java.util.UUID;                                 // ★ 本步新增：审批单号用 UUID

/** 审批引擎：本步有了挂起侧；决定侧步骤 4 增量（本类会再整类替换一次）。 */   // ★ 本步修改：原为"本步只有待办查询"（步骤 1 版）
@Slf4j                                                 // ★ 本步新增：引入日志
@Service
public class ApprovalService {

    private final ApprovalStore store;

    public ApprovalService(ApprovalStore store) {
        this.store = store;
    }

    /** ★ 本步新增：挂起——建 PENDING 单 + 审批通知日志行（APPROVAL_ASKED，04 篇并入哈希链审计）。 */
    // 为什么挂起要在这里落日志：挂起是"向人发起的请求"，必须留痕——这是审计链上"谁在等谁批"的起点
    public String suspend(String applicationId, ToolCall call) {
        String approvalId = UUID.randomUUID().toString();                       // 一次挂起一个新单号
        store.save(new ApprovalRecord(approvalId, applicationId, call.name(), call.arguments(),
                ApprovalStatus.PENDING, null, null, Instant.now(), null));      // 九字段一次成型
        log.info("[APPROVAL_ASKED] approvalId={} applicationId={} tool={} args={}",
                approvalId, applicationId, call.name(), call.arguments());
        return approvalId;
    }

    /** ★ 本步新增：查审批状态——无单返回 NONE（装饰器据此走首次挂起）。 */
    // 这是闸门的"判断依据"：装饰器每次拦截都调它一次，四路分流全看它的返回值
    public ApprovalStatus statusFor(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::status)
                .orElse(ApprovalStatus.NONE);
    }

    /** ★ 本步新增：当前单号——同一申请重复提交回同一张单（审批员只处理一张）。 */
    // 为什么不直接再 suspend 一张新单：重复提交应该是"提醒"不是"加单"，
    // 否则审批台会被同一申请的 N 张单淹没——PENDING 分支回原单号就是为了这个
    public String currentApprovalId(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::approvalId)
                .orElseThrow(() -> new IllegalStateException("无挂起审批: " + applicationId));
    }

    // 查询方法的职责就一句：把请求转给 store——service 的"薄"是刻意的，厚逻辑在存储与装饰器
    /** 待办列表（工作台首页）。 */
    public List<ApprovalRecord> listPending() {
        return store.listPending();
    }
}
```

**核心登场 · 审批闸门（`HumanApprovalToolManager`）**。它是**整类首次登场**（绿地类，整块免 `★`），但它是全篇的主角，注释写足。读它的要点：`executeToolCalls` 是唯一入口，先透传 `resolveToolDefinitions`、再在 `executeToolCalls` 里对危险工具按状态分流。

`demo/demo06/tool/HumanApprovalToolManager.java`：

```java
package demo.demo06.tool;

import demo.demo06.service.ApprovalService;
import demo.demo06.service.ApprovalStatus;
import tools.jackson.databind.ObjectMapper;      // Jackson 3：Boot 4.1 自动装配的 ObjectMapper

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 审批闸门：装饰 ToolCallingManager（ADR-102 落点——工具意图返回后、执行前）。
 * 命中危险工具 submit_final_decision 时按审批状态分流：挂起/维持挂起/放行/封死/过期重发起。
 */
public class HumanApprovalToolManager implements ToolCallingManager {

    /** 危险工具清单：命中即进审批分流（新增危险工具只改这里）——全系统"哪些动作要签字"的唯一真相源。 */
    private static final Set<String> DANGEROUS_TOOLS = Set.of("submit_final_decision");

    private final ToolCallingManager delegate;      // 被装饰的默认实现：放行时真正执行工具的就是它
    private final ApprovalService approvalService;
    private final ObjectMapper objectMapper;

    public HumanApprovalToolManager(ToolCallingManager delegate, ApprovalService approvalService,
                                    ObjectMapper objectMapper) {
        this.delegate = delegate;
        this.approvalService = approvalService;
        this.objectMapper = objectMapper;
    }

    /** 工具定义清单：原样透传给 delegate——闸门只管"执行"，不管"有哪些工具"。 */
    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return delegate.resolveToolDefinitions(chatOptions);
    }

    // 结构一句话：先取出本轮的工具意图，再对危险工具逐个查状态、按状态分流；
    // 非危险工具直接漏过，全部走完后交给 delegate 真正执行
    /** 拦截点：模型已提议、工具未执行。对危险工具按审批状态分流，其余工具原样交给 delegate。 */
    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        // 注意第二个参数是 ChatResponse 而非工具清单——工具调用意图要从 Generation 里取（§2 规格）
        AssistantMessage assistantMessage = chatResponse.getResults().stream()
                .filter(g -> !g.getOutput().getToolCalls().isEmpty())   // 挑出带工具调用的那一条 generation
                .map(Generation::getOutput)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("模型没有请求任何工具调用"));
        // 逐个工具检查：本轮的意图可能一次带多个工具调用，危险工具命中即进分流
        for (ToolCall call : assistantMessage.getToolCalls()) {
            if (!DANGEROUS_TOOLS.contains(call.name())) {
                continue;                                   // 非危险工具：不拦，交给 delegate
            }
            FinalDecisionArgs args = parseArgs(call.arguments());   // 把线格式 JSON 解析成对象（零手写解析）
            ApprovalStatus status = approvalService.statusFor(args.applicationId());
            switch (status) {                               // 四路分流的落点，与 §2.2 状态机一一对应
                case APPROVED -> { /* 已批准：放行，真正提交交给 delegate 执行——人是解锁者不是代跑者 */ }
                case REJECTED -> {   // 封死：回"人工否决"工具结果，Agent 不得再提交（ADR-109）
                    return rejectedResult(prompt, assistantMessage, call);
                }
                case NONE -> {       // 首次提交：挂起（ADR-108）——受控异常立刻中断生成流
                    throw new ApprovalPendingException(approvalService.suspend(args.applicationId(), call));
                }
                case PENDING -> {    // 已挂起待批：维持挂起，回同一张单（不加新单）
                    throw new ApprovalPendingException(approvalService.currentApprovalId(args.applicationId()));
                }
                case EXPIRED -> {    // 过期退回：允许重新发起新单（ADR-110 失败安全，防死锁）
                    throw new ApprovalPendingException(approvalService.suspend(args.applicationId(), call));
                }
            }
        }
        // 走到这里两种情形：本轮没有危险工具，或危险工具已 APPROVED——都该真正执行了
        return delegate.executeToolCalls(prompt, chatResponse);   // 无危险工具（或已 APPROVED）：真正执行
    }

    /** 解析工具入参：Jackson 3 的 readValue 抛未受检 JacksonException，故用 catch(Exception) 兜底。 */
    // 抽成独立方法而不是内联：解析失败要抛一条能指导排查的异常，逻辑独立才写得清
    private FinalDecisionArgs parseArgs(String argumentsJson) {
        try {
            return objectMapper.readValue(argumentsJson, FinalDecisionArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("终审工具参数解析失败，须含字符串字段 applicationId/decision/reason", e);
        }
    }

    /** 拒绝回执作为工具响应回填给模型（结构 record 序列化，returnDirect=false 继续生成）。 */
    // 封死路径不能抛异常（那会被当成"服务器错误"），而要给模型一条**它读得懂的业务结果**：
    // "人工否决" —— 模型据此转述，且被明确告知不得再提交
    private ToolExecutionResult rejectedResult(Prompt prompt, AssistantMessage assistantMessage, ToolCall call) {
        RejectionPayload payload = new RejectionPayload(true, "人工否决：终审提交被审批员拒绝，禁止再次提交");
        ToolResponse response = new ToolResponse(call.id(), call.name(), writeJson(payload));   // 三参 record
        ToolResponseMessage responseMessage = ToolResponseMessage.builder()
                .responses(List.of(response))
                .build();
        // 会话历史 = 原来的指令 + 模型这次的工具意图 + 我们回填的工具结果——三样凑齐才是一轮完整的工具往返
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistantMessage);
        history.add(responseMessage);
        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(false)                        // false：结果回填给模型，让它把话说圆再收
                .build();
    }

    /** 序列化工具响应：异常统一收敛成 IllegalStateException（写不出去是编程错误，不是业务错误）。 */
    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("审批回执序列化失败", e);
        }
    }
}
```

> **API 真实性标注**（全部本地 jar javap 实证，2.0.0）：`executeToolCalls(Prompt, ChatResponse)` 是真实签名；`ToolCall` 是 `AssistantMessage.ToolCall`（record：`id/type/name/arguments`）；`ToolResponse(id, name, responseData)` 三参 record；`ToolResponseMessage.builder().responses(...).build()` 与 `ToolExecutionResult.builder().conversationHistory(...).returnDirect(false).build()` 均真实存在。挂起异常从装饰器**直接抛出**（在 delegate 之前），不经 `ToolExecutionExceptionProcessor` 包装，因此能一路冒泡到 service 层被 `onErrorResume` 接住。

**把闸门装配成 Bean**。装配的关键不在"写这个 Bean"，而在"它凭什么能顶替默认实现"——§2 已讲过让位机制，这里在注释里再钉一遍。

`demo/demo06/config/HumanApprovalConfig.java` **整类替换为**（相对步骤 2：新增装饰器 Bean 及其全部 import；两个原有 Bean 逐字未动）：

```java
package demo.demo06.config;

import demo.demo06.service.ApprovalService;                              // ★ 本步新增
import demo.demo06.tool.FinalDecisionTools;
import demo.demo06.tool.HumanApprovalToolManager;                        // ★ 本步新增
import tools.jackson.databind.ObjectMapper;                             // ★ 本步新增：装饰器解析工具入参用

import io.micrometer.observation.ObservationRegistry;                   // ★ 本步新增：默认执行器要观测注册表
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.ToolCallingManager;             // ★ 本步新增：装饰器实现的目标接口
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;   // ★ 本步新增
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;      // ★ 本步新增
import org.springframework.beans.factory.ObjectProvider;                 // ★ 本步新增：观测注册表可能不存在
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 终审 Agent 装配（本模块自己的 config）：工具暴露 + 审批闸门装饰器 + 终审 ChatClient。 */   // ★ 本步修改：原为"工具暴露 + 终审 ChatClient"（步骤 2 版），本步加了闸门装饰器 Bean
@Configuration
public class HumanApprovalConfig {

    // 这个 provider 是"@Tool -> 模型可见工具"的桥：没有它，@Tool 只是一段带注解的普通方法
    /** @Tool 注解暴露为工具需显式 ToolCallbackProvider Bean（2.0.0 真实要求）。 */
    @Bean
    public MethodToolCallbackProvider finalDecisionToolProvider(FinalDecisionTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    /**
     * ★ 本步新增：审批闸门——装饰 ToolCallingManager 替换默认实现（ADR-102）。
     * 默认实现标注 @ConditionalOnMissingBean（ToolCallingAutoConfiguration 实证）——本 Bean
     * 声明后它自动让位，容器内 ToolCallingManager 唯一，无需 @Primary；ChatClient 自动装配的
     * ToolCallingAdvisor 注入的即是本装饰器（ChatClientAutoConfiguration @ConditionalOnBean 实证），
     * 工具循环天然经过闸门，无需任何手动挂接。
     */
    // 这个方法体是本篇装配的核心：先按真实签名造默认执行器当 delegate，再把它包进闸门
    @Bean
    public ToolCallingManager humanApprovalToolManager(
            ToolCallbackResolver toolCallbackResolver,
            ToolExecutionExceptionProcessor toolExecutionExceptionProcessor,
            ObjectProvider<ObservationRegistry> observationRegistry,
            ApprovalService approvalService,
            ObjectMapper objectMapper) {
        // 先按真实签名手工 new 出"默认执行器"作为 delegate——它就是放行时真正跑工具的引擎
        ToolCallingManager delegate = ToolCallingManager.builder()   // 2.0.0 真实静态工厂
                .observationRegistry(observationRegistry.getIfUnique(() -> ObservationRegistry.NOOP))  // 拿不到就给 NOOP
                .toolCallbackResolver(toolCallbackResolver)
                .toolExecutionExceptionProcessor(toolExecutionExceptionProcessor)
                .build();
        return new HumanApprovalToolManager(delegate, approvalService, objectMapper);   // 套上闸门
    }

    // 专用 ChatClient：系统提示词写死"必须调工具、不得口头宣称已提交"——规则 1 是防模型自说自话
    /** 终审对话 ChatClient：挂终审工具；与 01 篇预审 client 双 Bean 并存，注入处须 @Qualifier。 */
    @Bean
    public ChatClient finalReviewChatClient(ChatClient.Builder builder,
                                            MethodToolCallbackProvider finalDecisionToolProvider) {
        return builder
                .defaultSystem("""
                        你是小微企业信贷终审助手，配合审批员完成终审提交。
                        规则：
                        1. 提交终审必须调用 submit_final_decision 工具，禁止口头宣称已提交
                        2. 工具入参：applicationId 用审批员给出的申请编号，decision 只能是 APPROVE 或 REJECT，reason 摘要决策依据
                        3. 该工具受人工审批闸门管控：被挂起或被否决都是正常流程结果，如实转述，不要重复提交、不要换措辞绕过
                        """)
                .defaultTools(finalDecisionToolProvider)   // 2.0.0 真实重载：defaultTools(Object...)
                .build();
    }
}
```

**最后让 service 接住挂起**。闸门抛出的异常要变成一句给审批员看的响应，靠的就是 `onErrorResume`。

`demo/demo06/service/FinalReviewService.java` **整类替换为**（相对步骤 2：新增 `onErrorResume` 一行与 import；其余逐字未动）：

```java
package demo.demo06.service;

import demo.demo06.tool.ApprovalPendingException;      // ★ 本步新增：接住闸门抛出的挂起异常

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 终审对话业务：审批员指令 → ChatClient；挂起异常在本层转为 PENDING_APPROVAL 响应。 */   // ★ 本步修改：原为"（阻塞调用桥接 boundedElastic，不占 EventLoop）"（步骤 2 版）
@Service
public class FinalReviewService {

    private final ChatClient chatClient;

    public FinalReviewService(@Qualifier("finalReviewChatClient") ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 终审对话：闸门抛出的挂起异常转为审批响应（ADR-108）；阻塞调用桥接 boundedElastic。 */   // ★ 本步修改：原为"闸门生效后，挂起异常在本层转为 PENDING_APPROVAL 响应（步骤 3）"（步骤 2 版）
    public Mono<ChatReply> review(String applicationId, String message) {
        return Mono.fromCallable(() -> {
                    String content = chatClient.prompt()
                            .user("申请编号：" + applicationId + "\n审批员指令：" + message)
                            .call()
                            .content();
                    return new ChatReply("RESPONSE", null, content);
                })
                // ★ 本步新增：把"挂起"这类受控异常翻成业务响应——status=PENDING_APPROVAL + 单号，
                // 而不是当成 500 抛出去（挂起是正常流程结果，不是故障）
                .onErrorResume(ApprovalPendingException.class,
                                        // 顺序要紧：onErrorResume 必须在 subscribeOn 之前起作用——异常沿链上抛时被它接住，
                // 若它写在 subscribeOn 之后，挂起异常就会绕过它变成 500
e -> Mono.just(new ChatReply("PENDING_APPROVAL", e.getApprovalId(), null)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    // 三字段覆盖全部出口：普通响应（RESPONSE+content）/ 挂起（PENDING_APPROVAL+approvalId）/ 封死（RESPONSE）
    /** 终审对话响应：挂起时 status=PENDING_APPROVAL 且带 approvalId，content 为 null。 */
    public record ChatReply(String status, String approvalId, String content) {}
}
```

**装上了，看它认不认**：重启后，同一句"提交终审 APPROVE"再说一遍——它这次该把你挡在门外了。

**✅ 立即验证**（重启应用使装饰器 Bean 生效）：

```bash
# ① 首次提交 → 挂起（不再是步骤 2 的裸奔 RESPONSE）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0001","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出（approvalId 因次而异）：
# {"status":"PENDING_APPROVAL","approvalId":"6c3f8a2e-...","content":null}

# ② 待办列表出现这张单
curl -s http://localhost:8081/demo06/approvals
# 预期输出（一条 PENDING 单，时间/单号因次而异）：
# [{"approvalId":"6c3f8a2e-...","applicationId":"SO-0001","toolName":"submit_final_decision","toolCallArguments":"{\"applicationId\":\"SO-0001\",\"decision\":\"APPROVE\",\"reason\":\"材料齐全\"}","status":"PENDING","approver":null,"remark":null,"createdAt":"2026-09-05T08:30:00Z","decidedAt":null}]

# ③ 重复提交不产生新单（回同一个 approvalId）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0001","message":"再提交一次终审 APPROVE"}'
# 预期输出：approvalId 与 ① 完全相同（PENDING 分支回同一张单）
```

失败排查：① 返回 RESPONSE 且含 SUBMITTED → 装饰器没接管（核对 `humanApprovalToolManager` Bean 是否加了、重启是否做了）；③ 出现新 approvalId → `findByApplicationId` 的 max(createdAt) 过滤写错。

**一问自查**：为什么挂起要用"抛异常"这种方式，而不是"返回一个空结果让模型继续"？（答：挂起必须**立刻掐断生成流**——若装作没发生、让模型继续说，它会幻觉出"已提交"的结论（ADR-108）；异常是唯一能干净中断整个工具循环的手段。）


### 步骤 4：审批决定（批准放行 / 拒绝封死）

**步骤进度 · 步骤 4/5**：闸门会挂起了，但还没有人能把单子批掉——挂起的单永远停在 PENDING。这一步给审批员"做决定"的手。

**为什么**：审批员要对挂起单做出决定，且决定必须**可回看**（留痕三要素：谁批的、批了什么、备注是什么）。三问补齐：① `decide` 只允许 PENDING 单被决定（幂等防线，防止重复 decide 覆盖结果）；② APPROVE 只是**置位放行**——真正提交发生在模型下次触发工具、装饰器查到 APPROVED 放行 delegate 执行之时（闸门语义：人是"解锁者"，不是"代跑者"）；③ 决定端点直接返回更新后的单（approver/remark/decidedAt 回填可当场核对），内存操作纯 CPU 无阻塞 IO，无需 boundedElastic 桥接（生产态换 JDBC 后必须桥接，§7）。

```mermaid
sequenceDiagram
    participant AP as 审批员
    participant AC as ApprovalController
    participant AS as ApprovalService
    participant ST as ApprovalStore
    participant G as 审批闸门装饰器
    AP->>AC: POST /demo06/approvals/{id}/decide
    AC->>AS: decide(id, decision, approver, remark)
    AS->>ST: updateDecision（重建 record，回填 approver/remark/decidedAt）
    AS-->>AC: 决定后的审批单
    Note over AS,ST: 打 [APPROVAL_DECIDED] 日志行（04 篇并入哈希链）
    Note over AP,G: REJECTED：再提交 → 装饰器返回"人工否决"工具结果（封死，ADR-109）<br/>APPROVED：再提交 → 装饰器放行 → 工具真正执行（回执 SUBMITTED）
```

**先给 Store 补最后两个方法**：按单号查（详情页）与决定（重建 record）。

`demo/demo06/service/ApprovalStore.java` **整类替换为**（相对步骤 3：新增 `findById` / `updateDecision` 及其 import；其余逐字未动）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Component;

import java.time.Instant;                          // ★ 本步新增：决定时间戳
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

// 单独一个 Store 类而不是把 Map 塞进 Service：存储是可替换点——内存 <-> JDBC 只动这里，
// service 与装饰器只依赖它的方法签名，换实现零改动（依赖倒置的朴素形态）
/** 审批库（学习态内存实现）：审批单存内存 Map，生产态换 JDBC Checkpoint 存储（§7，ADR-111）。 */
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();

    // 这是唯一的"读"方法：审批员的待办视图就是它的输出——凡读的地方都可能触发惰性过期（步骤 5）
    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }

    // save 只做 put：单是"不可变快照"，进来什么样就存什么样，不存在"改一半"的写入
    /** 保存新单（挂起时调用；approvalId 是主键）。 */
    public void save(ApprovalRecord record) {
        records.put(record.approvalId(), record);
    }

    // 返回 Optional 而非抛异常：查不到是正常态（首次提交），由调用方决定怎么处理
    /** 按申请编号查最新一单（同一申请重复提交只认最新单）。 */
    public Optional<ApprovalRecord> findByApplicationId(String applicationId) {
        return records.values().stream()
                .filter(r -> r.applicationId().equals(applicationId))
                .max(Comparator.comparing(ApprovalRecord::createdAt));
    }

    /** ★ 本步新增：按单号查（工作台详情页）。 */
    public Optional<ApprovalRecord> findById(String approvalId) {
        return Optional.ofNullable(records.get(approvalId));
    }

    /** ★ 本步新增：决定——重建 record 回填决定三要素（record 不可变，改即新建）。 */
    // 为什么"重建"而不是 setStatus：ApprovalRecord 是不可变快照，状态变更 = 换一张单，
    // 从根上杜绝"改了 status 忘改 decidedAt"这类半更新；旧单对象被新对象整体替换，无中间态
    public ApprovalRecord updateDecision(String approvalId, String approver, String remark, ApprovalStatus status) {
        ApprovalRecord old = records.get(approvalId);
        ApprovalRecord decided = new ApprovalRecord(old.approvalId(), old.applicationId(), old.toolName(),
                old.toolCallArguments(), status, approver, remark, old.createdAt(), Instant.now());
        records.put(approvalId, decided);
        return decided;
    }
}
```

**再给引擎补决定侧**。`decide` 是唯一改状态的入口——只放行 PENDING 单，决定值走枚举白名单。

`demo/demo06/service/ApprovalService.java` **整类替换为**（相对步骤 3：新增 `detail` / `decide` 两方法与 `ApprovalDecision` 枚举；挂起侧三方法逐字未动）：

```java
package demo.demo06.service;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 审批引擎：挂起侧（步骤 3）+ 决定侧（本步）。单据经 ApprovalStore 存取。 */   // ★ 本步修改：原为"本步只有挂起侧"（步骤 3 版）
@Slf4j
@Service
public class ApprovalService {

    private final ApprovalStore store;

    public ApprovalService(ApprovalStore store) {
        this.store = store;
    }

    // 一行 log.info 用固定前缀 [APPROVAL_ASKED]：04 篇的哈希链审计就是按前缀抓这些行入链
    /** 挂起：建 PENDING 单 + 审批通知日志行（APPROVAL_ASKED，04 篇并入哈希链审计）。 */
    public String suspend(String applicationId, ToolCall call) {
        String approvalId = UUID.randomUUID().toString();
        store.save(new ApprovalRecord(approvalId, applicationId, call.name(), call.arguments(),
                ApprovalStatus.PENDING, null, null, Instant.now(), null));
        log.info("[APPROVAL_ASKED] approvalId={} applicationId={} tool={} args={}",
                approvalId, applicationId, call.name(), call.arguments());
        return approvalId;
    }

    // orElse(NONE) 是分流逻辑的起点：没有任何记录 != 已拒绝，必须区分（否则首次提交会被误判封死）
    /** 查审批状态：无单返回 NONE（装饰器据此走首次挂起）。 */
    public ApprovalStatus statusFor(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::status)
                .orElse(ApprovalStatus.NONE);
    }

    // orElseThrow：能走到这里说明前面 statusFor 已确认存在 PENDING 单，查不到就是状态不一致（真异常）
    /** 当前单号：同一申请重复提交回同一张单（审批员只处理一张）。 */
    public String currentApprovalId(String applicationId) {
        return store.findByApplicationId(applicationId)
                .map(ApprovalRecord::approvalId)
                .orElseThrow(() -> new IllegalStateException("无挂起审批: " + applicationId));
    }

    // 查询方法的职责就一句：把请求转给 store——service 的"薄"是刻意的，厚逻辑在存储与装饰器
    /** 待办列表（工作台首页）。 */
    public List<ApprovalRecord> listPending() {
        return store.listPending();
    }

    /** ★ 本步新增：单据详情（工作台详情页）。 */
    public ApprovalRecord detail(String approvalId) {
        return store.findById(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("审批单不存在: " + approvalId));
    }

    // 为什么"只允许 PENDING"这句防线关键：没有它，已 APPROVED 的单被重复 decide 会覆盖结论，
    // 审批轨迹就再也说不清"到底批了几次、最后一次是什么"
    /** ★ 本步新增：决定——只允许 PENDING 单被决定（幂等防线）；decision 走枚举白名单。 */
    // 两道防线：① 非 PENDING 直接拒（防重复 decide 覆盖结论）；② 决定值走枚举 valueOf（非法值当场抛）
    public ApprovalRecord decide(String approvalId, String decision, String approver, String remark) {
        ApprovalRecord current = detail(approvalId);
        if (current.status() != ApprovalStatus.PENDING) {                          // 防线一：幂等
            throw new IllegalStateException("审批单不在 PENDING 状态，不可决定: " + approvalId);
        }
        ApprovalDecision d = ApprovalDecision.valueOf(decision);   // 防线二：非法值在这里抛出
        // APPROVE / REJECT 只映射状态：真正的"放行执行"由装饰器在下次提交时完成（人是解锁者）
        ApprovalStatus next = (d == ApprovalDecision.APPROVE) ? ApprovalStatus.APPROVED : ApprovalStatus.REJECTED;
        ApprovalRecord decided = store.updateDecision(approvalId, approver, remark, next);
        log.info("[APPROVAL_DECIDED] approvalId={} decision={} approver={} remark={}",
                approvalId, next, approver, remark);
        return decided;
    }

    /** ★ 本步新增：决定枚举（白名单）——其他值 valueOf 抛 IllegalArgumentException。 */
    public enum ApprovalDecision { APPROVE, REJECT }
}
```

**最后给工作台开详情与决定两扇门**。

`demo/demo06/controller/ApprovalController.java` **整类替换为**（相对步骤 1：新增详情与决定端点及相关 import；`pending` 逐字未动）：

```java
package demo.demo06.controller;

import demo.demo06.service.ApprovalRecord;
import demo.demo06.service.ApprovalService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;        // ★ 本步新增：路径变量 {approvalId}
import org.springframework.web.bind.annotation.PostMapping;        // ★ 本步新增
import org.springframework.web.bind.annotation.RequestBody;         // ★ 本步新增
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 审批工作台 API（/demo06/approvals），薄壳转发。 */   // ★ 本步修改：原为"审批员的窗口，最薄壳，业务全在 service"（步骤 1 版），本步加了详情与决定端点
@RestController
@RequestMapping("/demo06/approvals")
// 薄壳：只把请求转成方法调用，不做任何校验——校验属于业务（service），不属于 HTTP 层
public class ApprovalController {

    private final ApprovalService approvalService;

    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    // record 请求体：decision 是字符串，真正的白名单校验在 service 的 ApprovalDecision.valueOf 里
    /** ★ 本步新增：决定请求体——decision 只接受 APPROVE / REJECT（枚举白名单）。 */
    public record DecideRequest(String decision, String approver, String remark) {}

    /** 待办列表：挂起中的审批单。 */
    // 这是整个工作台的"入口视图"：审批员打开系统第一眼看到的就是它——先挂起、先可读，是步骤 1 的意义
    @GetMapping
    public List<ApprovalRecord> pending() {
        return approvalService.listPending();
    }

    /** ★ 本步新增：单据详情——决定后回显 approver/remark/decidedAt（审批留痕的读出口）。 */
    @GetMapping("/{approvalId}")
    public ApprovalRecord detail(@PathVariable String approvalId) {
        return approvalService.detail(approvalId);
    }

    /** ★ 本步新增：决定——内存实现纯 CPU 操作直接返回；生产态换 JDBC 后须包 Mono.fromCallable + boundedElastic（§7）。 */
    // 两个工作台端点语义：GET 详情"只看"，POST decide"改状态"——读写分离，避免一个端点两种副作用
    @PostMapping("/{approvalId}/decide")
    public ApprovalRecord decide(@PathVariable String approvalId, @RequestBody DecideRequest req) {
        return approvalService.decide(approvalId, req.decision(), req.approver(), req.remark());
    }
}
```

**轮到你当审批员了**：先验一条反线——拒绝之后这条通道是不是真的封死了；再验一条正线——批准之后工具是不是真的跑了。**先猜哪条会把 Agent 逼到"不敢再提交"。**

**✅ 立即验证**（先验证拒绝封死，再验证批准放行）：

```bash
# ① 挂起一单（SO-0002）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0002","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-1>","content":null}

# ② 审批员拒绝（决定三要素回填）
curl -s -X POST "http://localhost:8081/demo06/approvals/<id-1>/decide" \
  -H "Content-Type: application/json" \
  -d '{"decision":"REJECT","approver":"lisi","remark":"流水异常未解释"}'
# 预期输出：单据回显 status=REJECTED，approver=lisi、remark、decidedAt 均已回填

# ③ 同一申请再提交 → 通道封死
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0002","message":"再提交一次终审 APPROVE"}'
# 预期输出（status=RESPONSE，content 转述"人工否决"，无新单、无放行——ADR-109）：
# {"status":"RESPONSE","approvalId":null,"content":"终审提交被人工否决：流水异常未解释。系统提示禁止再次提交，我不会重复提交。"}

# ④ 换一个新申请挂起后批准
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0003","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-2>","content":null}
curl -s -X POST "http://localhost:8081/demo06/approvals/<id-2>/decide" \
  -H "Content-Type: application/json" \
  -d '{"decision":"APPROVE","approver":"zhangsan","remark":"材料核实无误"}'
# 预期输出：单据回显 status=APPROVED

# ⑤ 批准后再提交 → 放行，工具真正执行
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0003","message":"提交已批准的终审决定"}'
# 预期输出（status=RESPONSE，content 含 SUBMITTED 回执——放行路径 delegate 执行了工具方法体）：
# {"status":"RESPONSE","approvalId":null,"content":"终审已提交：申请 SO-0003 决定 APPROVE，回执 SUBMITTED。"}
```

失败排查：③ 出现新 PENDING_APPROVAL → `statusFor` 查错申请编号（`FinalDecisionArgs` 的 applicationId 字段名与 LLM 实际传参不一致）；⑤ 仍挂起 → APPROVED 分支放行注释写错位置（必须落到 switch 的 APPROVED 分支，由 delegate 执行）；② decision 拼写错 → 500 且日志 IllegalArgumentException（白名单只有 APPROVE/REJECT）。

**一问自查**：批准（②）之后，工具立刻执行了吗？（答：没有。`decide` 只把状态翻成 APPROVED——真正执行发生在下一次提交、装饰器查到 APPROVED 放行 delegate 之时。这正是图 ③ 第二刀与第三刀的分工：决定是"解锁"，不是"代跑"。）


### 步骤 5：挂起超时惰性过期（失败安全）

**步骤进度 · 步骤 5/5**：最后补一个"没人处理怎么办"的兜底——挂起单不能永远停在 PENDING。

**为什么**：审批员可能一直不处理——挂起单不能永远 PENDING（也不能自动通过/自动拒绝，ADR-110：自动通过踩合规红线，自动拒绝对客户不公平）。学习态用**TTL 惰性过期**：每次读库时顺带把超时 PENDING 单置 EXPIRED——不需要调度器、不需要 `@EnableScheduling`，读路径天然覆盖所有消费点（装饰器查状态、工作台看待办都走读）。EXPIRED 后模型再提交，装饰器走"重发起"分支生成新单（§2.2 状态机防死锁设计）。TTL 外置配置（ADR-106 同款纪律：阈值在配置不在代码），演示用 5 秒加速验证，生产改 72 小时。

`src/main/resources/application-demo06.yaml` **追加到文件末尾**（与 `spring:` / `server:` 平级的顶层新段）：

```yaml
risk:
  approval:
    pending-ttl: PT5S   # ★ 本步新增：演示加速值——挂起 5 秒即过期（ISO-8601 时长）；生产改 PT72H，改完重启生效
```

> `@Value` + `Duration.parse` 规格：`@Value("${risk.approval.pending-ttl:PT72H}") String` 在属性缺失时回退到冒号后的默认值；`Duration.parse(String)` 收 ISO-8601 时长（`PT5S`=5 秒、`PT72H`=72 小时，`PT` 前缀必须大写）。选择"字符串存配置、代码里 parse"而不是直接 `Duration` 注入：ISO-8601 是行业通用表达，且 `Duration.parse` 对大小写敏感、启动即报错，比一个裸数字（5？5 秒还是 5 分钟？）更不容易误配。

`demo/demo06/service/ApprovalStore.java` **整类替换为**（相对步骤 4：新增惰性过期与配置注入；其余方法逐字未动，只是读路径多挂了一次 `expireStale()`）：

```java
package demo.demo06.service;

import lombok.extern.slf4j.Slf4j;                       // ★ 本步新增：过期要打日志行

import org.springframework.beans.factory.annotation.Value;   // ★ 本步新增：TTL 从配置注入
import org.springframework.stereotype.Component;

import java.time.Duration;                             // ★ 本步新增：ISO-8601 时长解析
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 审批库（学习态内存实现）：读取时惰性过期——PENDING 超 TTL 置 EXPIRED（失败安全，ADR-110）。 */   // ★ 本步修改：类角色从"纯存取"变为"读时惰性过期"（步骤 4 版无过期）
@Slf4j                                                 // ★ 本步新增：引入日志
@Component
public class ApprovalStore {

    private final Map<String, ApprovalRecord> records = new ConcurrentHashMap<>();
    private final Duration pendingTtl;                 // ★ 本步新增：挂起存活时长（外置配置，ADR-106）

    // ★ 本步新增：构造器注入 TTL——default 值 PT72H，配置缺失也不至于永不/立刻过期
    public ApprovalStore(@Value("${risk.approval.pending-ttl:PT72H}") String pendingTtl) {
        this.pendingTtl = Duration.parse(pendingTtl);   // ISO-8601：PT72H=72 小时、PT5S=5 秒（大小写敏感）
    }

    // 这是唯一的"读"方法：审批员的待办视图就是它的输出——凡读的地方都可能触发惰性过期（步骤 5）
    /** 挂起中的单据（审批工作台待办列表，按挂起时间排序）。 */
    public List<ApprovalRecord> listPending() {
        expireStale();                                 // ★ 本步新增：读前先过期——待办列表不该出现已过期的单
        return records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)
                .sorted(Comparator.comparing(ApprovalRecord::createdAt))
                .toList();
    }

    // save 只做 put：单是"不可变快照"，进来什么样就存什么样，不存在"改一半"的写入
    /** 保存新单（挂起时调用；approvalId 是主键）。 */
    public void save(ApprovalRecord record) {
        records.put(record.approvalId(), record);
    }

    // 返回 Optional 而非抛异常：查不到是正常态（首次提交），由调用方决定怎么处理
    /** 按申请编号查最新一单（同一申请重复提交只认最新单）。 */
    public Optional<ApprovalRecord> findByApplicationId(String applicationId) {
        expireStale();                                 // ★ 本步新增：闸门分流前的查询也要先过期（过期→重发起）
        return records.values().stream()
                .filter(r -> r.applicationId().equals(applicationId))
                .max(Comparator.comparing(ApprovalRecord::createdAt));
    }

    // 与 findByApplicationId 的区别：一个按申请维度取最新，一个按单号精确定位——详情页要后者
    /** 按单号查（工作台详情页）。 */
    public Optional<ApprovalRecord> findById(String approvalId) {
        return Optional.ofNullable(records.get(approvalId));
    }

    // 返回新建的整张单：调用方（controller）直接把它序列化回显，审批员当场核对三要素
    /** 决定：重建 record 回填决定三要素（record 不可变，改即新建）。 */
    public ApprovalRecord updateDecision(String approvalId, String approver, String remark, ApprovalStatus status) {
        ApprovalRecord old = records.get(approvalId);
        ApprovalRecord decided = new ApprovalRecord(old.approvalId(), old.applicationId(), old.toolName(),
                old.toolCallArguments(), status, approver, remark, old.createdAt(), Instant.now());
        records.put(approvalId, decided);
        return decided;
    }

    /** ★ 本步新增：惰性过期——PENDING 超过 TTL → EXPIRED + 日志行（读路径顺带执行，无需调度器）。 */
    // 为什么叫"惰性"：不靠定时任务主动扫，而是"有人来读时才顺手把过期的挑出来"——
    // 省掉调度器与 @EnableScheduling；代价是"没人读就不过期"，但过期只在被读到时有意义，所以够用。
    // 注意：置 EXPIRED 而非 APPROVED/REJECTED——失败安全（ADR-110），绝不自动通过/自动拒绝
    // 遍历全表挑过期的：学习态数据量小 O(n) 足够；生产态换 SQL 的
    // WHERE status=PENDING AND created_at < now()-ttl 一条更新搞定（§7）
    private void expireStale() {
        Instant now = Instant.now();
        records.values().stream()
                .filter(r -> r.status() == ApprovalStatus.PENDING)                     // 只挑还挂起的
                .filter(r -> r.createdAt().plus(pendingTtl).isBefore(now))             // 且已超时的
                .forEach(r -> {
                    updateDecision(r.approvalId(), "SYSTEM", "挂起超时过期，退回信贷员重新发起", ApprovalStatus.EXPIRED);
                    log.info("[APPROVAL_EXPIRED] approvalId={} applicationId={}", r.approvalId(), r.applicationId());
                });
    }
}
```

**考考它的记性**：挂起的单晾它几秒——它会不会自己忘掉？（演示里 TTL 设成 5 秒，等 6 秒再来问。）

**✅ 立即验证**（重启应用使 TTL 配置生效）：

```bash
# ① 挂起一单（SO-0009）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0009","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-3>","content":null}

# ② 等 TTL 过期（配置 5 秒，等 6 秒）
sleep 6

# ③ 查待办：单已过期消失（EXPIRED 不在 PENDING 列表）
curl -s http://localhost:8081/demo06/approvals
# 预期输出：
# []

# ④ 启动终端日志出现过期行：
# [APPROVAL_EXPIRED] approvalId=<id-3> applicationId=SO-0009

# ⑤ 过期后再提交 → 新单重发起（新 approvalId，不是死锁、不是自动通过/拒绝）
curl -s -X POST "http://localhost:8081/demo06/final-review/chat" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-0009","message":"调用工具提交终审决定 APPROVE"}'
# 预期输出：{"status":"PENDING_APPROVAL","approvalId":"<id-4>"}（<id-4> != <id-3>）
```

失败排查：③ 仍见 PENDING → TTL 配置没生效（重启了吗；`PT5S` 大小写敏感，ISO-8601 必须 `PT` 前缀）；⑤ 回旧 approvalId → 装饰器 EXPIRED 分支误写了 `currentApprovalId`（必须走 `suspend` 生成新单）。

> 验证完成后把 `pending-ttl` 改回 `PT72H` 再进 04 篇（演示加速值不带入下一篇）。

**一问自查**：为什么"过期"既不自动通过也不自动拒绝，而是退回重发起？（答：自动通过踩合规红线（审贷分离），自动拒绝对客户不公平——两者都替人做了决定；退回重发起让申请人有机会补材料，且新单防死锁（ADR-110）。）


## 5. 验收标准（v3 收口）

| # | 验收项 | 标准 | 对应验证 |
|---|--------|------|---------|
| 1 | 闸门强制性 | 未批准状态下，任何路径都无法真正提交终审（步骤 2 裸奔 RESPONSE vs 步骤 3 挂起的对比即证明） | 步骤 2 / 步骤 3 验证 |
| 2 | 挂起幂等 | 同一申请重复提交回同一 approvalId，不产生重复单 | 步骤 3 验证 ③ |
| 3 | 拒绝语义 | REJECTED 后再提交返回"人工否决"且无新单（Agent 不得重试绕过，ADR-109） | 步骤 4 验证 ③ |
| 4 | 放行闭环 | APPROVED 后再提交，工具真正执行返回 SUBMITTED 回执 | 步骤 4 验证 ⑤ |
| 5 | 失败安全 | 超时 EXPIRED 不自动通过/不自动拒绝；再提交生成新单重发起（防死锁） | 步骤 5 验证 ③⑤ |
| 6 | 审批留痕 | APPROVAL_ASKED / APPROVAL_DECIDED / APPROVAL_EXPIRED 成对日志行 + 单据回填审批员/备注/决定时间 | 步骤 3/4/5 日志 grep |

## 6. 本篇的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-108 | 挂起用受控异常中断生成流 | 挂起必须立刻停止 Agent 循环；"继续跑但工具不执行"会诱导 LLM 幻觉出执行结果 |
| ADR-109 | 审批拒绝后禁止 Agent 自动重试 | 消除"反复提交直到碰巧被批"的绕过面（封死 = 回"人工否决"工具结果） |
| ADR-110 | 挂起默认失败安全（EXPIRED 退回重发起） | 绝不自动通过（合规红线）；自动拒绝对客户不公平；重发起防死锁 |
| ADR-111 | 审批单以 record 快照建模，学习态内存实现先行 | 快照结构一次成型便于生产态平移 JDBC Checkpoint；重依赖能晚则晚（§7） |

完整总账见 [12-ADR架构决策记录.md](12-ADR架构决策记录.md)。

## 7. 生产态升级（学习态刻意不做，演进路径）

以下能力在生产环境是硬要求，学习态全部留内存实现；升级时**只动本篇已建类的内部实现，接口形态不变**：

1. **跨重启持久化（Checkpoint）**：`ApprovalStore` 换 JDBC 实现（本地 H2 文件库起步、生产 PostgreSQL）。重启后 PENDING 单仍在、审批员照常处理。需在 pom.xml 添加依赖（不实际修改）：
   ```xml
   <dependency>
       <groupId>org.springframework.boot</groupId>
       <artifactId>spring-boot-starter-jdbc</artifactId>
   </dependency>
   <dependency>
       <groupId>com.h2database</groupId>
       <artifactId>h2</artifactId>
       <scope>runtime</scope>
   </dependency>
   ```
   表结构按 `ApprovalRecord` 九字段平移（approval_id 主键 + application_id 索引），惰性过期改为查询条件过滤 + 定时清理。挂起恢复还需**完整对话上下文快照**——注意 Spring AI 的 `Message` 对象不可直接 JSON 序列化（无 property-based Creator，读回即失败），须存 Map 形态（type/content/metadata）再按 `MessageType` 重建（范式见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3]）。
2. **真正执行器**：APPROVED 放行后由 `ApprovalExecutor` 经 WebClient 调核心信贷系统完成真实提交（学习态的"放行=工具方法体返回示意回执"升级为"放行=外部系统真实入账"），回执替换 `ApprovalReceipt` 的示意值；此时方法体调用须包 `Mono.fromCallable(...).subscribeOn(boundedElastic)`（WebClient 非阻塞可留在 EventLoop，但 JDBC 等阻塞 IO 不行）。
3. **超时升级扫描**：惰性过期升级为 `@Scheduled` 扫描（需 `@EnableScheduling`）——PENDING 超 24h 升级通知审批主管、超 72h 置 EXPIRED（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §6 超时升级机制]）；生产换分布式调度或消息延迟队列。
4. **阻塞桥接**：`ApprovalController` 的查询/决定端点在 JDBC 实现后必须包 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`（学习态内存实现纯 CPU 可直接返回）。

## 8. v3 的痛点

审批流跑通后，监管检查试点暴露短板：**"你们怎么保证审批记录事后没被改过？"**——当前审批留痕是普通日志行 + 内存单据（生产态即便换 JDBC 也是普通表，DBA 理论上可 UPDATE）。系统的"谁批的、批了什么"说得清，但**说不清"这份记录没被动过手脚"**。→ [04-全量审计与决策回放.md](04-全量审计与决策回放.md)

## 9. 合上书之前

**一页速查**（合上书前扫一眼）：

| 概念 | 一句话 |
|------|--------|
| 拦截点 | ToolCallingManager 装饰器，不是 Advisor（Advisor 环绕整个调用边界，拦不到"意图返回后、执行前"时点） |
| 接管机制 | 默认实现 `@ConditionalOnMissingBean` 让位 + `ToolCallingAdvisor` 自动注入装饰器——一个 Bean 声明即全局生效 |
| 挂起 | 受控异常中断生成流（ADR-108）+ 内存单据快照 + 重复提交回同一张单 |
| 决定 | APPROVE=解锁放行（工具真正执行）、REJECT=封死（回"人工否决"，禁再提交） |
| 失败安全 | EXPIRED 不自动通过、不自动拒绝——退回重发起（新单防死锁，ADR-110） |

**一句话带走**：**模型提议，代码执行，人裁决。** 闸门不是加在流程上的一句提示，而是钉在"意图与执行之间"的一层代码——模型再怎么绕，那一步都得过签字窗口。

**合上书自测**（答不上就回看对应步骤）：

1. 为什么闸门必须装在 `ToolCallingManager` 装饰器上，而不能装进 Advisor 或提示词？（回看 §2.1 决策三问：Advisor 环绕整个 ChatClient 调用边界，工具执行在 ChatModel 内部循环里，它在"意图返回后、执行前"没有回调点）
2. 装饰器 Bean 凭什么能顶替框架默认实现、还不用 `@Primary`？（回看 §2 的装配链：`@ConditionalOnMissingBean` 让位 + `ToolCallingAdvisor` 自动注入唯一 TCM）
3. 审批员点了 APPROVE，工具立刻执行了吗？为什么"决定"和"执行"要拆成两步？（回看步骤 4 的自查 + 图 ③ 第二刀/第三刀：决定是"解锁"，人是解锁者不是代跑者）
4. 同一申请重复提交，为什么回同一张单而不是新建？（回看步骤 3 的 `currentApprovalId`：重复提交是"提醒"不是"加单"，否则待办台会被同一申请淹没）
5. 挂起超时后为什么不自动通过也不自动拒绝？（回看步骤 5 自查 + §2.2：两者都替人做了决定，退回重发起才既守红线又不死锁，ADR-110）

**下一钩子**：现在"谁批的、批了什么"都说得清了，但监管的下一问更狠——**"你怎么证明这份审批记录事后没被改过？"** 普通日志行与普通表都能被改，下一篇给每次决策装一条**哈希链**，并让任一历史决策可完整回放（[04-全量审计与决策回放.md](04-全量审计与决策回放.md)）。

## 10. 全篇回归验证

**前置条件**：步骤 1-5 各步验证均已通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS`（编译回归；验证手段只用编译/接口/日志，无单元测试） |
| 2 | 完整剧本重跑：①挂起 SO-0011 → ②批准 → ③放行见 SUBMITTED → ④新单 SO-0012 挂起 → ⑤拒绝 → ⑥再提交被封死 | 六步状态流转 PENDING→APPROVED→执行 与 PENDING→REJECTED→封死 双线闭环，日志成对出现 APPROVAL_ASKED/APPROVAL_DECIDED |
| 3 | 回归 v1/v2：按 01 篇验证打预审端点（/demo06/pretrial，以 01 篇整改后路由为准）、按 02 篇验证打分级路由 | 预审结构化意见与分级路由不受本篇影响（本篇只新增类与 Bean，未改 01/02 已有类） |
| 4 | 人工核对：`grep -r "com.bank" src/` 为空；`grep -rn "JUnit\|@Test" docs/项目/06-金融风控Agent系统/03-HITL审批流.md` 为空 | 包名与验证手段符合统一形态纪律 |

失败排查：② 封死失效 → `statusFor` 的 applicationId 提取与 decide 时用的编号不一致；③ 预审端点 404 → 01 篇整改后路由核对（统一前缀 /demo06/**）；1 编译失败 → 检查 `tools.jackson`（Jackson 3）import 是否误写为 `com.fasterxml`。


## 变更史

- 2026-10-03：按现行规则体系整改——补 §1.2 开工推演与 §1.4 全景三图（接口时序图 / 数据流转因果图 / 单次请求全流程数据图）、补 §2.1 决策三问与 `ToolCallingManager` 完整规格、四问痛点行改场景症状句、本节核对并入"一问自查"、每步验证块前补"考考它"、补 `★ 本步` 改动点标注（50 处：43 新增 / 7 修改）与注释密度至 25.3%、篇末改"合上书之前"三件套、生产态升级顺延为 §7。步骤切分与顺序保持原样（步骤 2"裸奔"是刻意反例铺垫）；代码逻辑、curl、预期输出、失败排查、ADR、验收表逐字保留。
- 2026-10-31：新规推开——§2.1 拦截点图由流程图时序化（工具执行时点用 opt 段承载），Advisor 视野边界入 Note。
