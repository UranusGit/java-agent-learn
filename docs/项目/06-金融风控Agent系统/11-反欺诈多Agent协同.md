# 项目 06：金融风控 Agent 系统 — 11-反欺诈多 Agent 协同

> **定位**：从"个案预审"升到"关联视角"——把一桩桩**看起来各自都低风险**的申请连成一张**关系网**（谁和谁共用设备、谁给谁转账、谁的联系人重叠），让统计算法先扫出可疑**团伙**（一群人协同作案），再派三个不同视角的 Agent（图谱 / 行为 / 情报）分头调查、把三份报告摆在一起**会签**，最后交给**人**定性、走**审批闸门**（危险动作要第二个人点头才生效）才拉黑名单。本篇把「多 Agent 协作」在风控场景里从头到尾落一遍。
>
> **本篇组织 = 步骤流**：12 步 12 验，专注约 60 分钟——**这是全项目最长的一篇，别一口气啃**，抄完一步、跑一步、看到效果再进下一步。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。动笔前建议先读 §1.2 的开工推演（12 个步骤里的每个类在那段故事里都有自己的角色），再扫一眼 §1.4 的三张全景图（全篇接口与数据流转一次看清）；§2 的四个设计看完再动手，能省掉一半返工。
>
> **环境不变**：本篇是 10 篇 v9 终态之上的增量——包 `demo.demo06`、单应用、端口 8081、单 profile `demo06` 全部沿用，**学习态零新增依赖**（图存储用内存邻接表起步，JDBC / 递归 CTE / Neo4j 全部放 §4 生产态升级）。
>
> 「遇到阻塞？→ [教程 00-Agent基础与核心/09-多Agent协作 全篇]、[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §4.1 拦截点]、[教程 11-企业级架构主干/04-工具执行可观测与审计]、[教程 15-架构师进阶/05-GraphRAG工程化]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 为什么这一版要做"关联视角"

前十个版本，系统一直在回答同一个问题：**这一份申请怎么样**？材料贴进来，出一个风险等级。可风控最怕的从来不是"某一笔看着有点问题"，而是**每一笔单独看都干净、连起来看是一伙人**——同一台设备申请了八次（设备农场）、资金在一圈账号里转了个闭环（资金闭环）、不同申请人留的紧急联系人填的是同一个人（材料造假互助）。**个案视角，看不见这张网。**

直觉说：那就让 AI 把可疑的查一遍，查完三个视角都一致，就定性拉黑。风控里这一步恰恰要慢下来——**三个视角查出来一致，也可能是因为它们读的是同一份被污染的数据（同源污染），多数投票骗得过去；而"把一群人拉进欺诈名单"是不可逆的动作，影响他们往后一切信贷准入**。所以本篇给自己立的规矩是：**Agent 负责查，人负责定；会签不投票，名单过闸门。**

### 1.1 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 图关联分析（申请人-设备-账号-资金的实体关系图）② 团伙识别（连通分量统计预筛 + LLM 归因）③ 多 Agent 协同调查（图谱 Agent + 行为 Agent + 情报 Agent 会签）④ 可疑团伙人工定性 + 名单标记走审批闸门 |
| **影响了哪些模块** | 新增反欺诈模块（图仓 `GraphStore`、子图查询 `GraphQueryService`、预筛 `CommunityDetector`、归因 `GangAttributionService`、开案 `CaseOpeningService`、会签 `InvestigationOrchestrator`、定性 `GangCaseService`、名单标记 `GangDesignationService`）+ 出口 `FraudGraphController`/`FraudScanController`；复用 03 篇审批闸门（危险动作工具化）；`AuditEvent` 枚举增量 3 值；行为调查工具复用 09 篇滑动窗口 |
| **架构如何演进** | 单 Agent 个案预审（材料输入）→ 多 Agent 调查工作流：统计预筛 → LLM 归因 → 三路会签 → 人工定性 → 名单标记过闸门 |
| **上一版痛点是什么** | 团伙跨申请作案：每一份申请单独看都是"低风险"，可同设备 / 资金闭环 / 联系人重叠这些**关联信号没人消费**——等到集体违约，坏账已经发生了 |

| v9 痛点 | 对策 | 落点 |
|---------|------|------|
| 个案视角看不见团伙 | 实体关系图 + 连通分量统计预筛 | 步骤 3/4/5 |
| 统计社区检测误报高、不可解释 | 统计预筛 + LLM 归因两层（快慢双通道思想的图版） | 步骤 6 |
| 单 Agent 调查视角单一 | 三 Agent 分工会签（图谱/行为/情报），聚合不投票 | 步骤 8/9 |
| "给团伙定罪"动作风险极高 | 定性必须人工；名单标记工具化进审批闸门 | 步骤 10/11 |

**本迭代明确不做**：不接真实图数据库（内存邻接表起步）、不接真实黑名单库（情报工具是演示桩）、不做定时批扫（手动触发 `POST /demo06/fraud/scan`）、不做图数据的假名还原展示——这些都在 §4 生产态升级里给蓝图。

### 1.2 一次开工推演：一桩团伙案从扫描到名单（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 12 个步骤里的每个类，都能在这段推演里找到自己的角色。

风控调查员老周盯着一批小额消费贷：单笔额度都不大，材料也齐整，可这批申请的**集体坏账率比别人高出一个量级**。他逐个翻，每一笔都不算异常；把申请编号横着排一排，才发现不对劲——有八笔用的是**同一台设备**（`DEV-1`），另外几笔的收款账号**绕了一圈又转回自己人**。人眼盯几百份材料找这种"圈"，是盯不出来的。

行里要上一套反欺诈系统。老周给出的需求很朴素：**先帮我把可疑的"一群人"圈出来，再帮我把"为什么可疑"写清楚**，最后——他特意加了一句——**"定不定性我来，拉不拉黑名单得有人批。"**

本篇要建的，就是这套系统的第一版。它是一间"反欺诈调查所"：

- **图仓（`GraphStore`）**：存"谁和谁有关系"的**边**——谁用了哪台设备、谁给谁转了钱。**写入一条边，同时就进审计链**（图是 PII 密集区，谁往里写了什么必须可回溯）；
- **取数口（`GraphQueryService`）**：从某个主体出发，看它三跳之内都关联到谁——这是所有调查的"最小取数单元"；
- **快筛员（`CommunityDetector`）**：并查集把全图聚成若干**连通分量**，主体数够多、连接够密的才留下当**候选**——毫秒级、确定性、可解释，但**会误报**（网吧里所有人共用一台机器也会被圈进来）；
- **归因分析师（`GangAttributionService`）**：只对候选分量花一次 LLM 调用，让它给出"团伙类型 + 证据"（慢但可解释）——**快慢双通道**：统计先筛掉绝大多数，LLM 只啃精挑细选的那几个；
- **三个调查员（图谱 / 行为 / 情报 Agent）**：各挂一件**只读**工具，从自己的视角查一遍，各出一份报告；
- **会签台（`InvestigationOrchestrator`）**：三路**并行**调查，汇合后只整理"三个视角都指向什么、哪里互相打架"——**不投票、不定罪**；
- **定性官（`GangCaseService`）**：调查员看完三份报告，人工给 `CONFIRMED`（确认）或 `DISMISSED`（排除）；
- **闸门与执行（`GangDesignationTools`）**：把名单标记做成一个**危险工具**，走 03 篇那套审批闸门——**挂起 → 审批员批准 → 放行轮才真执行**。

**核心转念**（本篇最反直觉的一处）：直觉以为"三个 Agent 都说是，那就是了"，可**三个视角一致也可能是同一份数据喂出来的假共识**——所以会签聚合**只呈现不裁决**，定性权始终握在人手里。一句话记牢：**会签只整理证据，定性只在人；名单是危险动作，一律过闸门。**

**类比到此为止**：真实的图关联分析会跑在 Neo4j / 图数据库上、情报 Agent 接的是行内黑名单库与历史案件库；这里的"图"是内存里一张邻接表、情报工具是个返回固定演示数据的桩。学习态如此——图存哪、情报接哪，都在 §4 生产态升级里给了迁移蓝图。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 扫描入口 | `FraudScanController` + `FraudScanService`（步骤 1 骨架 → 步骤 5/6/7 长真本事） | `/demo06/fraud/scan` 一键扫描全图，扫出候选团伙 |
| 图仓 | `GraphEdge` + `GraphStore`（步骤 3） | 存"谁和谁有关系"的边，写边即入链（ADR-136） |
| 取数口 | `GraphQueryService`（步骤 4） | 从某个主体出发，取三跳内的关联网 |
| 快筛员 | `CommunityDetector`（步骤 5） | 连通分量 + 密度双阈值，毫秒级圈候选（快，会误报） |
| 归因分析师 | `GangAttributionService`（步骤 6） | 候选子图 → LLM 假说（慢，可解释） |
| 案件 | `GangCase` + `GangCaseStore` + `CaseOpeningService`（步骤 7） | 归因成立就开案，后续动作全挂案件名下 |
| 三个调查员 | 图谱 / 行为 / 情报 Agent（步骤 8） | 各挂一件只读工具，从自己的视角查 |
| 会签台 | `InvestigationOrchestrator`（步骤 9） | `Mono.zip` 三路并行，只整理一致/分歧（不投票） |
| 定性官 | `GangCaseService`（步骤 10） | 调查员人工 CONFIRMED / DISMISSED |
| 闸门与执行 | `GangDesignationTools`（步骤 11） | 名单标记是危险动作，过审批闸门才真执行 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo06
├── ApplicationDemo06.java               # 00 篇已建：启动类（包根唯一 main，组件扫描覆盖全部子包）
├── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，全部 /demo06 前缀，零业务逻辑
│   ├── （01-10 篇既有 Controller）       # 申请粒度预审/审批/审计/脱敏/流式/合规各入口——本篇零改动
│   ├── FraudGraphController.java        # 步骤 3 建 → 步骤 4 演化：/demo06/fraud/graph 插边/边列表/子图查询
│   └── FraudScanController.java         # 步骤 1 建 → 步骤 6/7/9/10/11 演化：/demo06/fraud 扫描与案件全生命周期出口
├── service/                             # 全部业务所在：单实现直接写真实业务类，禁止 interface+impl
│   ├── （v1-v9 既有类）                  # 本篇零改动（AuditEvent 除外——步骤 2 枚举与负载 record 演进）
│   ├── AuditEvent.java                  # 步骤 2 整类替换：EventType 11 值→14 值 + 3 个反欺诈负载 record
│   ├── GraphEdge.java                   # 步骤 3：关系边契约 record（图的线格式，全假名标识）
│   ├── GraphStore.java                  # 步骤 3：内存邻接表图仓（写边即入链 GRAPH_EDGE_APPENDED）
│   ├── GraphQueryService.java           # 步骤 4：三跳子图 BFS 查询（visited 防环，只读）
│   ├── CommunityDetector.java           # 步骤 5：连通分量 + 密度阈值统计预筛（并查集，确定性）
│   ├── GangHypothesis.java              # 步骤 6：团伙假说契约（LLM 归因的结构化产物）
│   ├── GangAttributionService.java      # 步骤 6：LLM 归因（子图 → 假说，entity 结构化输出）
│   ├── GangCase.java                    # 步骤 7：调查案件契约（状态机 enum 内嵌）
│   ├── GangCaseStore.java               # 步骤 7：内存案件库（开案/状态流转的唯一存储）
│   ├── CaseOpeningService.java          # 步骤 7：开案触发（归因成立开案入链 / 不成立归档入链）
│   ├── InvestigationReport.java         # 步骤 9：调查报告契约（三 Agent 统一产出）
│   ├── InvestigationOrchestrator.java   # 步骤 9：三路并行会签编排（Mono.zip + 聚合不投票）
│   ├── GangCaseService.java             # 步骤 10：人工定性业务（状态守卫 + 定性入链）
│   └── GangDesignationService.java      # 步骤 11：名单标记对话业务（挂起异常转审批响应）
├── tool/                                # @Tool 工具对象与审批闸门（03 篇已建闸门，本篇增量两处）
│   ├── HumanApprovalToolManager.java    # 步骤 11 增量：DANGEROUS_TOOLS 追加 submit_gang_designation
│   ├── GraphInvestigationTools.java     # 步骤 8：图谱 Agent 只读工具（expand_subgraph）
│   ├── BehaviorInvestigationTools.java  # 步骤 8：行为 Agent 只读工具（复用 09 篇滑动窗口）
│   ├── IntelInvestigationTools.java     # 步骤 8：情报 Agent 只读工具（演示桩，生产态接黑名单库）
│   └── GangDesignationTools.java        # 步骤 11：名单标记危险工具（闸门放行后才真执行）
└── config/
    ├── HumanApprovalConfig.java         # 03 篇已建（本篇零改动——闸门对全容器 ChatClient 生效）
    └── InvestigationAgentConfig.java    # 步骤 8 建 → 步骤 11 演化：三调查 Agent 装配 + 名单标记工具暴露
```

**前置条件**（三件事，缺一先回前置篇）：① 10 篇 v9 应用可启动（`mvn spring-boot:run`，8081）；② 04 篇审计链可用（`GET /demo06/audit/verify` 返回 intact）；③ 09 篇滑动窗口可用（`POST /demo06/stream/features` 可出快照）。本篇**零新增依赖**——全部类只用 pom 基线依赖 + JDK 并发原语。

**步骤总览**（步骤 = 产出 + 验证出口，赶时间先扫这一张）：

| 步骤 | 产出 | ✅ 立即验证 |
|------|------|-----------|
| 1 | 扫描入口骨架（controller + 占位 service + 候选契约） | curl `/demo06/fraud/scan` 出空候选（链路通） |
| 2 | EventType 14 值 + 3 个反欺诈负载 record | 重启 + 老事件一发 + verify（枚举演进向后兼容） |
| 3 | 图边契约 + 内存图仓（写边即入链）+ 插边/列表出口 | 插两条边 → verify size=2 + 边列表回读 |
| 4 | 三跳子图 BFS 查询 + 查询出口 | 子图返回三跳内节点边；重复边不死循环 |
| 5 | 连通分量预筛 + scan 真出候选 | 演示拓扑 → 1 个候选分量，孤立主体被滤 |
| 6 | LLM 归因（GangHypothesis）接入 scan | scan 响应每候选带假说（plausible/证据） |
| 7 | 案件契约 + 开案触发（开案/归档入链）+ 案件列表 | scan 开案 → cases 可查 + verify +1 |
| 8 | 三调查工具 + 三 Agent ChatClient 装配 | 重启冒烟：4 个 ChatClient Bean 并存无歧义 |
| 9 | 调查报告契约 + 三路会签编排 + investigate 出口 | 会签响应三报告齐全 + 分歧自洽 + 报告入链 |
| 10 | 人工定性（状态守卫 + 入链） | CONFIRMED 定性成功；重复定性被状态守卫拒绝 |
| 11 | 名单标记工具化进审批闸门 | 挂起 → 批准 → 放行三段式 + 全链事件可回放 |
| 12 | 端到端剧本 + 人工核对清单 | 重启空链全链路 13 事件贯通 + verify intact |

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

本节三张图回答动手前你最想先知道的几件事：**这个系统对外有哪些接口、谁跟谁在什么顺序说话**（图 ①）、**数据在服务内部怎么流转、每一步变形后是什么样**（图 ②）、**一条 curl 从进去到屏幕上打出结果，中间每个方法进去什么出来什么**（图 ③）。

**图 ① 接口时序图** —— 本篇在 `/demo06/fraud` 下开出一串接口：插边、扫描、会签、定性、名单标记。这张图看它们各自跟谁说话、什么顺序、成功与失败的出口分别是什么——**三 Agent 会签的顺序是重点**（三路并行，齐了才聚合）。

```mermaid
sequenceDiagram
    autonumber
    participant U as 调查员 curl
    participant GC as 图出口<br/>FraudGraphController
    participant SC as 案件出口<br/>FraudScanController
    participant DS as 扫描服务<br/>FraudScanService
    participant ORC as 会签台<br/>InvestigationOrchestrator
    participant AG as 三调查 Agent
    participant LLM as DeepSeek
    participant AUD as 审计链<br/>AuditHashChain

    Note over U,AUD: 接口 ① 插边 —— POST /demo06/fraud/graph/edges
    U->>GC: EdgeRequest(五元组 + 权重 + 来源事件)
    GC->>AUD: GraphStore.append 写边即入链
    GC-->>U: 200 GraphEdge（回显）

    Note over U,AUD: 接口 ② 扫描 —— POST /demo06/fraud/scan
    U->>SC: 无参
    SC->>DS: scan() → Mono⟨ScanSummary⟩
    DS->>DS: CommunityDetector 连通分量 + 密度预筛
    DS->>LLM: 候选子图 → 归因
    LLM-->>DS: GangHypothesis
    alt 假说成立
        DS->>AUD: INVESTIGATION(CASE_OPENED)
        DS-->>U: 200 候选（带 caseId）
    else 假说不成立
        DS->>AUD: INVESTIGATION(ARCHIVED)
        DS-->>U: 200 候选（caseId=null）
    end

    Note over U,AUD: 接口 ③ 会签 —— POST /demo06/fraud/cases/{caseId}/investigate
    U->>ORC: investigate(caseId)
    par 三路并行 Mono.zip
        ORC->>AG: 图谱 Agent expand_subgraph
    and
        ORC->>AG: 行为 Agent query_behavior_features
    and
        ORC->>AG: 情报 Agent search_intel
    end
    AG-->>ORC: 三份 InvestigationReport
    ORC->>AUD: INVESTIGATION(REPORT_FILED)
    ORC-->>U: 200 JointReport(三报告 + 一致点 + 分歧清单)

    Note over U,AUD: 接口 ④ 定性 —— POST /demo06/fraud/cases/{caseId}/decision
    U->>SC: DecisionRequest(CONFIRMED / DISMISSED)
    alt 案件处于 OPEN
        SC->>AUD: INVESTIGATION(DECISION_CONFIRMED)
        SC-->>U: 200 GangCase(status=CONFIRMED)
    else 非 OPEN（重复定性 / 翻案）
        SC-->>U: 500 状态守卫拒绝（翻案走 CANCELLED 流程）
    end

    Note over U,AUD: 接口 ⑤ 名单标记 —— POST /demo06/fraud/cases/{caseId}/designation
    U->>SC: instruction
    alt 审批闸门未放行（挂起轮）
        SC-->>U: 200 PENDING_APPROVAL + approvalId
    else 审批员已批（放行轮）
        SC->>AUD: GANG_DESIGNATED
        SC-->>U: 200 DESIGNATED（成员数回执）
    end
    Note over U,AUD: 接口 ⑥ 审批 —— POST /demo06/approvals/{id}/decide（03 篇既有，本篇复用不新建）
```

**连线怎么读**：`->>` 是请求（去），`-->>` 是回复（回）；`alt / else` 是同一接口的两条出口，`par / and` 是三路并行（`Mono.zip` 汇合）。两处反直觉值得先记一眼：**扫描接口的"假说成立 / 不成立"两条出口都回 200**（拒绝开案是正常结论，不是错误）；**定性接口对已定性案件回 500**（状态守卫把"重复定性"当异常拦下——翻案必须显式走另一条路）。

---

**图 ② 数据流转因果图** —— 图 ① 答"谁跟谁说话"，这张答"数据长什么样、在哪儿变形"。全篇的主线是一条流水线：**边进图仓 → 子图查询 → 统计预筛 → LLM 归因 → 开案 → 三路会签 → 人工定性 → 名单标记过闸门**。右上角浅灰是**装配期**（启动时一次性），右下角三条虚线是本篇**故意留下的洞**（后续篇或生产态补）——它们不是遗漏，是这一版划定的边界。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo06.yaml<br/>risk.fraud.min-subjects / min-density"]
        BOOT["⚙ ApplicationDemo06<br/>组件扫描 demo.demo06 + 自动配置"]
        CBB["⚙ ChatClient.Builder<br/>Spring AI 自动配置产出"]
        CFG["✍ InvestigationAgentConfig<br/>三调查 Agent + 各自只读 provider"]
        YML -.-> BOOT
        BOOT --> CBB
        CBB --> CFG
    end

    EDGE["GraphEdge<br/>SUBJECT / DEVICE / ACCOUNT + 关系类型"] --> STORE
    STORE["GraphStore 内存邻接表<br/>写边即入链 GRAPH_EDGE_APPENDED"] --> SUBG
    SUBG["GraphQueryService 三跳 BFS<br/>人群网络视图"] --> DET
    DET{"CommunityDetector<br/>连通分量 · 主体数≥阈值 且 密度≥阈值"} -->|命中| CAND
    DET -->|不命中| DROP["丢弃（非候选）"]
    CAND["候选分量<br/>一组主体 + 子图"] --> ATTR
    ATTR["GangAttributionService<br/>LLM 归因 → GangHypothesis"] --> PL
    PL{"假说成立?"} -->|是| OPEN
    PL -->|否| ARCH["归档 INVESTIGATION(ARCHIVED)"]
    OPEN["CaseOpeningService 开案<br/>GangCase(OPEN) + INVESTIGATION(CASE_OPENED)"] --> INV
    INV["InvestigationOrchestrator<br/>Mono.zip 三路并行"] --> REP
    REP["三份 InvestigationReport<br/>图谱 / 行为 / 情报"] --> JOINT
    JOINT["会签聚合<br/>allSupport + divergences（不投票）"] --> DEC
    DEC["GangCaseService 人工定性<br/>CONFIRMED / DISMISSED"] --> DES
    DES["GangDesignationTools 名单标记<br/>过审批闸门 → GANG_DESIGNATED"]

    CFG -.->|三个正交视角<br/>各只挂自己的工具| INV
    STORE -.->|"v10 的洞 ①<br/>内存图重启即空"| P1["生产态：JDBC 邻接表 + 递归 CTE"]
    ATTR -.->|"v10 的洞 ②<br/>情报工具是演示桩"| P2["生产态：接黑名单库 / 历史案件库"]
    DES -.->|"v10 的洞 ③<br/>手动扫描 · 无告警"| P3["生产态：定时批扫 + 命中告警"]

    style ASM fill:#fafafa
    style EDGE fill:#f3eefa
    style STORE fill:#f7f9f4
    style SUBG fill:#f7f9f4
    style DET fill:#f7f9f4
    style CAND fill:#f3eefa
    style ATTR fill:#f7f9f4
    style PL fill:#f7f9f4
    style OPEN fill:#f7f9f4
    style INV fill:#f7f9f4
    style REP fill:#f3eefa
    style JOINT fill:#f7f9f4
    style DEC fill:#f7f9f4
    style DES fill:#f7f9f4
    style DROP fill:#f0f0f0
    style ARCH fill:#eef7ee
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
    style YML fill:#eef3fb
    style BOOT fill:#f0f0f0
    style CBB fill:#eef3fb
    style CFG fill:#f7f9f4
```

**这张图最该记住的一处**：`CommunityDetector`（统计）与 `GangAttributionService`（LLM）之间那道**快 / 慢分界**。统计先毫秒级筛掉绝大多数、只留下候选，LLM 才对着候选花一次调用——全篇最省钱的取舍就在这里；而 `JOINT`（会签聚合）到 `DEC`（人工定性）之间是另一条红线：**聚合只产出"一致点 + 分歧清单"，谁也不能越过它自动定罪**。

---

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"组件与组件怎么连"（那是一张**结构图**，含装配期与后续篇的洞）。这张答最实操的一件：**拿一条 curl 从 `FraudScanController` 进去，一个个方法走下来——每个方法进去什么、出来什么，全用同一次请求的真实值**，直到终端打出扫描结果。上半段是**装配期**（容器启动时一次性跑完，之后就只读），下半段是这次请求的完整旅程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo06.yaml<br/>risk.fraud.min-subjects: 3<br/>risk.fraud.min-density: 0.5"]
        BOOT["⚙ ApplicationDemo06<br/>@SpringBootApplication<br/>扫描 demo.demo06 全包"]
        CBB["⚙ ChatClient.Builder<br/>spring-ai 自动配置产出<br/>（归因服务现取现建）"]
        YML -.-> BOOT
        BOOT --> CBB
    end

    DATA["✍ 请求前已灌：7 条边<br/>POST /demo06/fraud/graph/edges ×7<br/>A/B/C/D 经 DEV-1/3/2 桥接 + E 孤立"]

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo06/fraud/scan"])

    S1["① 🔌 FraudScanController<br/>scan()"]
    S2["② ✍ FraudScanService<br/>scan() → Mono⟨ScanSummary⟩"]
    S3["③ ✍ CommunityDetector.detect(edges)<br/>7 条边 → 1 个候选分量<br/>A/B/C/D 密度 1.0；E 主体数 1 被滤"]
    S4["④ ✍ GangAttributionService.attribute(subGraph)"]
    LLM["⑤ 🟨 DeepSeek<br/>POST /chat/completions<br/>跨进程 · 按 token 计费"]
    S5["⑥ ✍ CaseOpeningService.openIfPlausible<br/>plausible=true → 开案 GC-3f2a91c4"]
    S6["⑦ ✍ GangCaseStore.save(GangCase)"]
    AUD["⑧ ✍ AuditHashChain.record<br/>INVESTIGATION(CASE_OPENED)"]
    JX["⑨ ⚙ Jackson 3<br/>ScanSummary → JSON 文本"]
    WWW["⑩ ⚙ WebFlux<br/>写 200 + application/json"]
    BAD(["另一条出口 · 假说不成立时<br/>INVESTIGATION(ARCHIVED) 入链 · 候选 caseId=null"])
    END(["终点 · 终端屏幕上的样子<br/>#123;candidates:[#123;componentId:1, subjects:[…4 个假名…],<br/>edgeCount:7, density:1.0,<br/>hypothesis:#123;plausible:true, gangType:#quot;设备农场#quot;,<br/>confidence:0.8#125;, caseId:#quot;GC-3f2a91c4#quot;#125;],<br/>casesOpened:1, archived:0, scannedAt:…#125;"])

    CBB -.->|构造器注入 Builder · 现取现建| S4
    YML -.->|"min-subjects=3 / min-density=0.5"| S3
    DATA -.->|"已完成：图仓里 7 条边"| S3
    CUR -->|"去 ⟶ HTTP 报文"| S1
    S1 <-->|"去 ⟶ 无参<br/>回 ⟵ Mono⟨ScanSummary⟩"| S2
    S2 <-->|"去 ⟶ graphStore.all()<br/>回 ⟵ List⟨Component⟩"| S3
    S2 <-->|"去 ⟶ 候选子图（节点串/边串）<br/>回 ⟵ GangHypothesis"| S4
    S4 <-->|"去 ⟶ POST /chat/completions<br/>回 ⟵ JSON 文本"| LLM
    S2 <-->|"去 ⟶ 成员假名 + 子图<br/>回 ⟵ Mono⟨GangCase⟩"| S5
    S5 -->|"GangCase(OPEN)"| S6
    S5 -.->|"归因不成立"| BAD
    S5 -->|"开案落链"| AUD
    S6 ~~~ AUD
    S2 -->|"聚合 ScanSummary"| JX
    JX --> WWW
    WWW --> END

    style CUR fill:#f5f5f5
    style S1 fill:#f7f9f4
    style S2 fill:#f7f9f4
    style S3 fill:#f7f9f4
    style S4 fill:#f7f9f4
    style LLM fill:#fdf6e8
    style S5 fill:#f7f9f4
    style S6 fill:#f7f9f4
    style AUD fill:#f7f9f4
    style JX fill:#f0f0f0
    style WWW fill:#f0f0f0
    style BAD fill:#eef7ee
    style END fill:#f0f0f0
    style DATA fill:#f5f5f5
    style YML fill:#eef3fb
    style BOOT fill:#f0f0f0
    style CBB fill:#eef3fb
```

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链两端各是一根单向（curl 进、终端出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现**（类体 / 方法体 / 配置）· **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行，是容器 / 框架替你做掉的事）。**底色**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟪 数据契约 · 🟨 跨进程出去的模型供应商 · ⬜ 框架内部与终端；图底浅绿框是**留给后面几篇 / 生产态的洞**。

**顺着图 ③ 走一遍，就是这条 curl 的一生**：① 案件出口把请求（无参）转给扫描服务 → ② 扫描服务从图仓取全量边 → ③ 预筛把 7 条边聚成 1 个候选分量（E 太孤单被滤掉）→ ④ 候选子图交给归因服务，跨进程问一次 LLM → ⑤ 模型回来一份假说（`plausible=true`）→ ⑥ 开案服务据此建一个 OPEN 案件 → ⑦⑧ 案件落库、开案动作落审计链 → ⑨ 候选 + 假说 + 案件号序列化成 JSON → ⑩ 由 WebFlux 写出 200。**假说不成立时，链子在 ⑥ 转向另一条出口**：归档入链、`caseId` 返回 null。


## 2. 动手前：四个设计先看清 + 工程基线

这一节把本篇的四个关键设计先摊开——**图长什么样、团伙怎么筛、三 Agent 怎么分工、案件怎么流转**。它们全是"看一眼图就懂、不看图要想半天"的结构问题，所以用四张图承载；每张图后面随文交代这个方案**为什么这么设计、好在哪、为什么不选别的**（这也是后面几个 ADR 的正文落点）。

### 2.1 图关联分析：边比点重要

反欺诈图的核心不是点多，是**边的语义**：共用设备、资金流转、联系人重叠、申请时间聚集。先建图模型（Mermaid ER 图表达，学习态落地为内存邻接表）：

```mermaid
erDiagram
    SUBJECT ||--o{ DEVICE_USE : "使用设备"
    SUBJECT ||--o{ ACCOUNT : "持有账号"
    SUBJECT ||--o{ APPLICATION : "发起申请"
    DEVICE_USE }o--|| DEVICE : "指向设备"
    ACCOUNT ||--o{ FUND_TRANSFER : "转出"
    FUND_TRANSFER }o--|| ACCOUNT : "转入"
    SUBJECT ||--o{ CONTACT : "留存联系人"
    APPLICATION ||--o{ STREAM_DECISION : "被实时裁决"
```

**存储选型（ADR-133）**——本项目规模（十万级实体）用**邻接表起步**：SQL / 图数据库是规模化演进（§4），学习态用内存邻接表，与 04 篇审计链、09 篇滑动窗口同一个取舍——**重依赖能晚则晚**。为什么不直接上 Neo4j？因为十万级实体用一张 `graph_edge` 表加两个索引就够跑，还能顺带被审计（SQL 可读、可回放）；新组件引入要走行内流程，规模没到就不预付这份复杂度。等边到了亿级、多跳查询高频，再迁 Neo4j（GDS 库提供 Louvain / Label Propagation 等社区检测，**第三方插件，本项目未引入**，概念参考 [教程 15-架构师进阶/05-GraphRAG工程化]）；本迭代落地**连通分量 + 密度阈值**的简化版。**换存储不改业务**：`GraphStore` 是唯一的读写口，`GraphQueryService` / `CommunityDetector` 只依赖它的方法签名，迁移时它们零改动（§4.1 会印证这一点）。

### 2.2 团伙识别：统计预筛 + LLM 归因（快慢双通道的图版）

统计社区检测**快但误报高**（共享一台网吧设备的主体也会被聚成一群）；LLM 归因**慢但可解释**（给出团伙类型与证据评估）。所以分两层：连通分量做确定性预筛（快通道），候选分量才交 LLM 做归因（慢通道）——与 09 篇"规则前置 + LLM 旁路"同一个思想在图场景的投影。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    G["图数据更新<br/>(边持续写入)"] --> CD["连通分量<br/>(统计预筛)"]
    CD --> T{{"分量主体数 ≥ 阈值<br/>且边密度 ≥ 阈值?"}}
    T -- "否" --> DROP["丢弃(非候选)"]
    T -- "是" --> LLM["LLM 归因<br/>GangHypothesis 结构化输出"]
    LLM --> H{{"假说成立?"}}
    H -- "否" --> DROP2["归档(理由入链)"]
    H -- "是" --> CASE["开调查案件 GangCase<br/>转多 Agent 会签"]

    style CASE fill:#fff9c4
```

**为什么分两层、不直接全图喂 LLM**：全图几十万个节点丢给模型，一是贵（每次调用按 token 计费）、二是不可控（模型对着全图容易说空话）。统计层毫秒级把候选压到个位数，LLM 才对着**小而具体**的子图给证据——慢通道只花在刀刃上。**为什么不把统计层丢掉、纯靠 LLM**：统计层是确定性的、可复现的、能被审计口径接受的"初筛证据"，纯 LLM 的初筛连"为什么把它圈进来"都说不清。两层各管一段，是 ADR-134"会签 + 人工"之前的第一道分工。

### 2.3 多 Agent 会签：三视角独立调查，聚合不投票

单一 Agent 调查的问题与 v5 单模型预审相同：**视角单一，系统性盲点自证**。反欺诈调查拆三个正交视角（[教程 00-Agent基础与核心/09-多Agent协作 §任务委派]）：**图谱 Agent**（查关系图）、**行为 Agent**（查行为序列，复用 v8 滑动窗口）、**情报 Agent**（查历史黑名单）。三个独立 ChatClient 并行调查，`Mono.zip` 汇合后会签聚合。

```mermaid
sequenceDiagram
    participant GA as 图谱Agent(expand_subgraph)
    participant BA as 行为Agent(query_behavior_features)
    participant IA as 情报Agent(search_intel)
    participant ORC as 调查编排器
    participant HU as 反欺诈调查员
    ORC->>GA: 调查指令(案件+假说)
    ORC->>BA: 调查指令(案件+假说)
    ORC->>IA: 调查指令(案件+假说)
    par 三路并行(Mono.zip)
        GA-->>ORC: InvestigationReport(图谱视角)
    and
        BA-->>ORC: InvestigationReport(行为视角)
    and
        IA-->>ORC: InvestigationReport(情报视角)
    end
    ORC->>ORC: 会签聚合(一致点/分歧点,不投票不定罪)
    ORC->>HU: 提交人工定性(三份报告+分歧清单)
    HU-->>ORC: 定性: CONFIRMED / DISMISSED
```

**为什么三视角而不是一个更聪明的 Agent、又为什么聚合不投票（ADR-134）**：① 拆三个正交视角，是因为单 Agent 容易"自己查、自己信、自己圆"——三个视角各查各的，互相是对方的对照组；② 但聚合**只整理"三个视角都指向的风险"与"视角间矛盾"，不给少数服从多数的自动结论**——风控里多数视角一致仍然可能是**同源数据污染**（三份报告读的是同一份被污染的边），多数投票骗得过去；③ 而且定罪不可逆，影响这批人后续一切信贷准入，所以定性权始终在人（呼应 ADR-116：分歧一律人工）。一句话：**会签只把证据摆齐，不替人做决定。**

### 2.4 案件状态机：定性在人，名单动作过闸门

```mermaid
stateDiagram-v2
    [*] --> OPEN: 归因成立开案(入链)
    OPEN --> CONFIRMED: 调查员定性确认(纯人工,理由入链)
    OPEN --> DISMISSED: 调查员排除(理由入链)
    CONFIRMED --> DESIGNATED: submit_gang_designation 审批通过后真执行
    CONFIRMED --> CANCELLED: 定性后撤销(罕见,理由入链)
    DESIGNATED --> [*]
    DISMISSED --> [*]
    CANCELLED --> [*]
```

**为什么把"定性"和"名单标记"分成两个动作**：定性是"调查结论"（内部状态，人自己看报告说了算，再让人审批人自己的决定是形式主义）；名单标记是"给一群人贴欺诈标签"的**对外危险动作**（影响这些人后续的一切信贷准入）——复用 v3 的架构强制模式：**危险动作工具化 + 过审批闸门**。两者分开，正是 ADR-134（定性权在人）与 ADR-135（写动作统一走审批）两条 ADR 的分界。

### 2.5 工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架、04 篇已交付审计链、09 篇已交付滑动窗口，本篇在其上增量。确认三件事：

1. 10 篇 v9 应用可启动：`mvn spring-boot:run` 起得来、8081 在监听
2. 审计链可用：`GET /demo06/audit/verify` 返回 `{"intact":true,…}`
3. 滑动窗口可用：`POST /demo06/stream/features` 能出快照（行为 Agent 复用它——**真复用，不是演示桩**）

本篇**零新增依赖**：图 = 内存邻接表 + JDK 并发原语；三个调查工具只用 pom 基线内的 Spring AI；名单标记闸门复用 03 篇已建的 `HumanApprovalToolManager`。

**一问自查**：为什么统计预筛（快）和 LLM 归因（慢）要分成两层，而不能合成一个"更聪明"的 Agent？（答不上 → 回看 §2.2：贵与不可控 vs 确定性与可审计，两层各管一段）


## 3. 步骤流（抄一步、跑一步）

**路线**：入口先活（步骤 1）→ 立地基（步骤 2 事件、步骤 3 图、步骤 4 子图）→ 扫描真出候选（步骤 5）→ 归因（步骤 6）→ 开案（步骤 7）→ 三 Agent 上岗（步骤 8）→ 会签（步骤 9）→ 定性（步骤 10）→ 名单过闸门（步骤 11）→ 端到端收口（步骤 12）。**三条链**：图关联（3-5）、团伙识别（5-6）、三 Agent 会签（8-11）。

### 步骤 1：团伙扫描入口先活起来——curl 一打，先出一份空候选

**步骤进度 · 步骤 1/12**：机器是热的（前置篇都跑过），这一步先给本篇的**主入口**挂上——`POST /demo06/fraud/scan`。

**为什么先搭"空架子"而不是直接写扫描逻辑**：真人写代码就是这个顺序——先把**接口长什么样、回什么**想清楚，让这条链子先接通、跑一次看它真活着，再回头把里面的空壳一块块换成真本事。扫描要扫的"图"此刻还不存在，但**入口可以先活**——它返回一份空候选，就证明路由、序列化、装配都没问题。反过来（先把图、预筛、归因全写完再想接口）会写出一堆"能跑但没法对着看"的代码，出问题时也没法一眼分清是装配错还是业务错。

**三问**：①它们是干什么的——`FraudScanController` 是反欺诈扫描与案件的**统一出口**（`/demo06/fraud`，本篇后续所有扫描/案件端点都长在这里）；`FraudScanService` 此刻是**占位版**，`CandidateView`/`ScanSummary` 是它对外返回的**候选契约**（一组候选分量 + 扫描时间）；②为什么此刻需要——接口的返回类型就是它，没有契约连方法签名都写不出来；且下游步骤（5/6/7）都要往 `CandidateView` 上加字段，契约先立、逐步长大；③为什么这么写——**薄壳纪律**：controller 只做参数接收与转发，一句业务逻辑都不沾；契约用 record（Jackson 3 原生支持，字段即接口），下游改字段名会编译期报错。

`demo/demo06/controller/FraudScanController.java`（薄壳：只转发；步骤 6/7/9/10/11 会往类尾逐步追加案件端点）：

```java
package demo.demo06.controller;

import demo.demo06.service.FraudScanService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 反欺诈扫描与案件出口（/demo06/fraud），薄壳随步骤生长。
 * 本篇所有对外端点（扫描/案件/会签/定性/名单）都长在这一个类上——它只做参数接收与转发，业务全在 service。
 */
@RestController
@RequestMapping("/demo06/fraud")                 // 全项目统一路由前缀 /demo06/**（00 篇 §7 铁律 1）
public class FraudScanController {

    private final FraudScanService scanService;

    // 构造器注入而非 @Autowired 字段注入：依赖在编译期固定（字段可 final），
    // 也不会出现"类能 new 出来但依赖是 null"的中间状态
    public FraudScanController(FraudScanService scanService) {
        this.scanService = scanService;
    }

    /** 扫描全图：统计预筛 + LLM 归因，扫出候选团伙（本篇主入口）。 */
    // 薄壳只做转发：拿到服务的返回值原样返回，不在此处过滤/加工任何字段
    // 返回类型此刻是同步的 ScanSummary——步骤 6 接入 LLM 归因后会整方法换成 Mono（秒级阻塞的出口）
    @PostMapping("/scan")
    public FraudScanService.ScanSummary scan() {
        return scanService.scan();
    }
}
```

`demo/demo06/service/FraudScanService.java`（**占位版**：本步只证明"接口链子是通的"）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * 反欺诈扫描（占位版）—— 本步只证明"接口链子是通的"。
 * 为什么允许占位：装配错误（Bean 缺失/路由写错）和业务错误（预筛逻辑不对）混在一起排查会翻倍耗时，
 * 先让入口活、再换真本事，出了问题一眼知道该查哪一层。步骤 5 起整类替换为真预筛。
 */
@Service
public class FraudScanService {

    /**
     * 候选视图（对 HTTP 的窄投影：不带边集全量，字段序稳定）——下游步骤会往这里增量加字段。
     * 为什么另起一个视图而不是直接回 Component：Component 里挂着整份边集，HTTP 不该回那么重的东西。
     */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density) {}

    // 后续步骤会往这里加 casesOpened / archived——先立壳，用到再加字段
    /** 扫描结果：候选清单 + 扫描时刻（各步骤逐步往 ScanSummary 上加统计字段）。 */
    public record ScanSummary(List<CandidateView> candidates, Instant scannedAt) {}

    // 为什么返回空候选而不是抛"未实现"异常：接口要"先活着"——200 + 空候选能证明路由与序列化都通
    /** 返回一份空候选：链路先通，扫出真候选是步骤 5 的事。 */
    public ScanSummary scan() {
        return new ScanSummary(List.of(), Instant.now());   // 空列表占位——还没有图可扫
    }
}
```

**考考它**：现在打一条扫描进去——它会扫出团伙吗？不会，它现在是个"空手而归的探员"。但这次空手而归证明了一件要紧事：**入口是活的**。看到 200 + 空候选 = 路由通、序列化对；如果 404，问题在装配层，跟扫描逻辑无关。

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/scan"
# 预期输出（candidates 为空；scannedAt 以实际时间为准）：
# {"candidates":[],"scannedAt":"2026-09-06T10:04:00Z"}
```

失败排查：404 → 启动类是否在 `demo.demo06` 包根（Controller 没被扫到）或路由漏了 `/demo06/fraud` 前缀；500 且日志报 `NoSuchBeanDefinitionException` → `FraudScanService` 没被扫到（检查它是否带了 `@Service`）。

**一问自查**：这一步我们故意写了"假"的扫描逻辑，为什么不算提前铺代码？（答：占位实现是**被入口推着出现的**——接口要活就得有人接单，它是链路闭环的最小代价。步骤 5 整个类会被换掉，不产生任何遗留。）


### 步骤 2：审计事件立起来——老链路照常，新枚举就位

**步骤进度 · 步骤 2/12**：入口通了，但它扫的是空气——**图还没有**。建图之前，先立一件地基：本篇每一步动作都要留下监管证据，事件类型是这条流水线的底座。

**为什么"第一个落点是审计事件"而不是直接建图**：本篇的每一步都要留痕——边写入入链（ADR-136）、开案/归档入链、会签报告入链、定性入链、名单标记入链。图仓的写入口（步骤 3 的 `GraphStore.append`）一落笔就要调 `audit.record(GRAPH_EDGE_APPENDED, …)`，所以**事件类型必须先于图存在**。这与 09/10 篇同一手法：动作的"落链点"先立类型，动作本身随后到来。

**三问**：①它是干什么的——给 04 篇建立、09/10 篇演进到 11 值的 `AuditEvent` 再做一次增量：`EventType` 新增 `GRAPH_EDGE_APPENDED`（图边写入）、`INVESTIGATION`（调查动作：开案/归档/会签报告/定性）、`GANG_DESIGNATED`（名单标记执行）三个值，并配三个负载 record；②为什么此刻需要——本篇步骤 3 起的每个落链动作（写边/开案/会签/定性/名单）都依赖事件类型先存在（09/10 篇同法）；③为什么这么写——**枚举只能新增不能改名**：链上历史记录的 `payloadJson`/`type` 按名序列化，改名 = 老记录反序列化失败 = 审计断链；负载一律 record 经 ObjectMapper 序列化（禁止手写 JSON 字符串）。三个新负载把"图污染可回溯"（边五元组 + 来源事件）、"调查全程留痕"（动作 + 摘要 + 成员）、"名单动作留痕"（案件 + 成员 + 理由）各归其位。`AuditEvent` 其余部分与 10 篇终态逐字一致，整类替换。

`demo/demo06/service/AuditEvent.java`（**整类替换为**：新增三个枚举值与三个负载 record，逐行标 `★ 本步新增`；其余与 10 篇终态逐字一致）：

```java
package demo.demo06.service;

import java.time.Instant;
import java.util.List;

/** 审计事件：链上最小单元。信封字段由审计中心盖章，业务只给类型/申请号/负载 record。 */
public record AuditEvent(
        String eventId,          // 事件唯一号（UUID，审计中心生成）
        EventType type,          // 事件类型（14 值）★ 本步修改：原为「11 值」，本步演进到 14
        String applicationId,    // 回放定位键（申请=申请编号；流式=事件号；规则=rule-config；卡片=model-card；门禁=变更号）★ 本步修改：图边=边源节点，调查/名单=案件号（见下）
        String payloadJson,      // 事件负载线格式（record 经 ObjectMapper 序列化产出，禁止手写）
        String promptVersion,    // 事件发生时生效的 Prompt 版本（"当时的提示词可追溯"的依据）
        Instant occurredAt       // 发生时间（审计中心盖章）
) {

    // 本枚举是"每个动作都要留痕"的词汇表：写边、开案、会签、定性、名单用的都是下面这些值
    /**
     * 事件类型——审计链按"名字"序列化，所以本枚举只增不改名（改名 = 老记录反序列化失败 = 审计断链）。
     * 分组：四个业务落链点 + 三个自涉事件 + 两个流式事件 + 两个合规事件 + 三个反欺诈事件（★ 本步新增）。
     */
    public enum EventType {
        // ---- 四个业务落链点 ----
        PRETRIAL_REQUEST,      // 预审请求（材料快照）——04 篇接线
        OPINION_PRODUCED,      // 预审意见产出——04 篇接线
        TOOL_CALLED,           // 危险工具提交被闸门拦下（当时的 AI 终审建议快照）——04 篇接线
        APPROVAL_DECIDED,      // 审批决定（含 CONFIRM/OVERRIDE 判定）——04 篇接线
        // ---- 三个自涉 / 合规事件 ----
        CONFIG_CHANGED,        // 配置变更（校准因子/矩阵调整，v6/v7 篇接线）
        CROSS_VALIDATION,      // 交叉验证结果（05 篇接线）
        AUDIT_QUERY,           // 审计查询本身（ADR-113：查审计也入链）——04 篇接线
        // ---- 两个流式事件 ----
        STREAM_DECISION,       // v8：流式风控裁决（含 DEFERRED 降级与旁路意见）——09 篇接线
        RULE_UPDATED,          // v8：规则热更新（版本/规则数/操作人）——09 篇接线
        MODEL_CARD_PUBLISHED,  // v9：卡片发布（负载 = ModelCard 卡片本体 record）——10 篇接线
        COMPLIANCE_GATE,       // v9：门禁结论（负载 = ComplianceGateSnapshot）——10 篇接线
        // ★ 本步新增（v10 三个反欺诈事件）——各自在对应步骤被消费，此处一次整类替换加齐（同一文件的单次演进）
        GRAPH_EDGE_APPENDED,   // ★ 本步新增：图边写入（负载 = GraphEdgeAppendedSnapshot）——步骤 3 接线
        INVESTIGATION,         // ★ 本步新增：调查动作（开案/归档/会签报告/定性，负载 = InvestigationSnapshot）——步骤 7/9/10 接线
        GANG_DESIGNATED        // ★ 本步新增：名单标记执行（负载 = GangDesignationSnapshot）——步骤 11 接线
    }

    // ---- 各事件类型的负载 record（经序列化产出 payloadJson，禁止手写 JSON 字符串）-
    // 负载一一对应事件类型：查到一条链上记录，按 type 就知道该拿哪个 record 去读 payloadJson
    /** PRETRIAL_REQUEST 负载：材料快照。 */
    public record MaterialSnapshot(String material) {}

    /** TOOL_CALLED 负载：被挂起的工具调用意图（当时的 AI 终审建议=decision+reason）。 */
    public record ToolCallSnapshot(String toolName, String toolCallArguments, String approvalId) {}

    /** APPROVAL_DECIDED 负载：决定三要素 + 人工决定与 AI 建议的比对结果（CONFIRM/OVERRIDE）。 */
    public record ApprovalDecisionSnapshot(String decision, String approver, String remark, String outcome) {}

    /** AUDIT_QUERY 负载：查询动作。 */
    public record AuditQuerySnapshot(String action) {}

    /** STREAM_DECISION 负载：流式裁决（outcome=PASS/REVIEW/BLOCK/DEFERRED/LOW/HIGH 等）。 */
    public record StreamDecisionSnapshot(String eventId, String eventType, String outcome,
                                         String reason, String ruleVersion) {}

    /** RULE_UPDATED 负载：规则热更新（版本 + 规则数 + 操作人）。 */
    public record RuleUpdateSnapshot(String version, int ruleCount, String operator) {}

    /** COMPLIANCE_GATE 负载：门禁结论（failures 逐条人类可读驳回原因，全量留痕）。 */
    public record ComplianceGateSnapshot(String changeId, boolean approved, List<String> failures) {}

    // ---- ★ 本步新增：v10 三个反欺诈负载 record —— 每个动作一个 record，字段即接口 -
    // 为什么用 record 而不用 Map：字段名/类型编译期锁定，写错键名直接编译不过；序列化/反序列化交给 Jackson
    /** ★ 本步新增：GRAPH_EDGE_APPENDED 负载——边五元组 + 来源事件（哪次申请/哪笔交易产生了这条边：图污染可回溯，ADR-136）。 */
    public record GraphEdgeAppendedSnapshot(String src, String dst, String relType,
                                            double weight, String sourceEventId) {}

    /** ★ 本步新增：INVESTIGATION 负载——调查动作（action=CASE_OPENED/ARCHIVED/REPORT_FILED/DECISION_CONFIRMED/DECISION_DISMISSED）。 */
    public record InvestigationSnapshot(String action, String summary, List<String> subjects) {}

    /** ★ 本步新增：GANG_DESIGNATED 负载——名单标记执行（案件 + 成员假名 + 理由；审批过程本身由 TOOL_CALLED/APPROVAL_DECIDED 留痕）。 */
    public record GangDesignationSnapshot(String caseId, List<String> memberSubjects, String reason) {}
}
```

**考考它**：改完枚举，老链路会不会被带崩？这一步不新建任何能力，专门考**向后兼容**——跑一条老预审，再看链完不完整。看到 `verify` 还是 intact = 枚举扩员没伤到老记录；如果 `size` 不是 2，那问题不在枚举而在预审链路。

**✅ 立即验证**（重启应用——枚举演进的兼容性验证：老事件类型原样可用，老链路不受影响）：

```bash
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-ENUM" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年。流水: 月均回款50万元。征信: 无逾期。"
curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（PRETRIAL_REQUEST + OPINION_PRODUCED 两条，枚举扩展后老链路 verify 通过）：
# {"intact":true,"brokenAtSeq":-1,"size":2}
```

失败排查：启动报枚举相关错 → 新值拼错或与旧值重名（枚举只能新增不能改名）；size 不是 2 → 预审请求失败（回查 API Key 或 04 篇落链接线）。

**一问自查**：为什么枚举要"一次加齐三个值"而不是"用到哪个加哪个"？（答：`AuditEvent` 是一个既有类，三次增量就意味着这个文件被整类重印三次——同一份文件的单次演进更省阅读成本；且三个值都是本篇同一条流水线上的落链点，边界清晰。）


### 步骤 3：把"图"建起来——插两条边，verify 立刻 +2（写边即入链）

**步骤进度 · 步骤 3/12**：事件类型就位了。这一步把扫描要扫的"图"建出来——**契约、图仓、出口**三样，一样推着一样出来。

**三问**：①它们是干什么的——`GraphEdge` 是关系边的**线格式契约**（五元组 + 权重 + 发生时间，实体标识全部为假名：图是 PII 密集区，设备/联系人/资金关系本身就是敏感信息，v6 假名化是进图的前置条件）；`GraphStore` 是学习态内存邻接表图仓（`CopyOnWriteArrayList` + 双向索引），`append` 是唯一写入口——边落仓的同时其来源事件落 `GRAPH_EDGE_APPENDED` 链（ADR-136"边来源入链"的落点，防"图本身被污染"无据可查）；`FraudGraphController` 是插边与边列表的 HTTP 出口；②为什么此刻需要——本篇一切团伙识别都从"有边可查"开始，且写边必须从第一天就留痕（先写后补链 = 图污染窗口）；③为什么这么写——学习态用内存（与 04 篇审计链同一取舍，重启即清空、验证脚本重灌）；写入跑在 HTTP 请求线程上的纯内存 CPU 操作，同步直调（10 篇口径：内存计算不切 boundedElastic）；审计 `record` 的定位键用边源节点（图侧回放的定位习惯：从某个主体/设备出发看它的边变更史）。

`demo/demo06/service/GraphEdge.java`：

```java
package demo.demo06.service;

import java.time.Instant;

/**
 * 关系边契约：五元组 + 权重 + 发生时间。
 * 为什么"边"是图的第一等公民：反欺诈看的不是有多少人，而是这些人通过什么关系连在一起；
 * src/dst 实体标识一律为假名（v6 PseudonymVault 产物，无明文 PII）——图是 PII 密集区，假名是进图的前置条件。
 */
public record GraphEdge(
        String srcType,      // SUBJECT / DEVICE / ACCOUNT
        String srcId,        // 假名标识（如 PSEUDO-A / DEV-1 / ACC-1）
        String dstType,
        String dstId,
        String relType,      // USES_DEVICE / OWNS_ACCOUNT / TRANSFERS_TO / SHARES_CONTACT
        double weight,
        Instant occurredAt
) {}
```

`demo/demo06/service/GraphStore.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 内存邻接表图仓（学习态）：全量边表 + 双向索引。
 * append 是唯一写入口——边落仓即入链 GRAPH_EDGE_APPENDED（ADR-136：图污染可回溯）。
 * 生产态换 JDBC 邻接表 + 递归 CTE（§4.1），写入口签名不变——图存哪被隔离在本类单点内。
 */
@Service
public class GraphStore {

    // 全量边表：预筛要遍历所有边，列表形态最直接
    private final List<GraphEdge> edges = new CopyOnWriteArrayList<>();
    // 双向邻接索引：节点键（TYPE:ID）→ 从该节点出发 / 抵达的边
    // 为什么备份：BFS 既要沿出边走（主体→设备）也要沿入边走（设备→使用者），一份单向索引不够
    private final ConcurrentHashMap<String, List<GraphEdge>> outEdges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<GraphEdge>> inEdges = new ConcurrentHashMap<>();
    // 图仓与审计链同生共死：写边与落链是同一动作的两面，构造时就把它捆进来（不给出"忘了落链"的机会）
    private final AuditHashChain audit;

    public GraphStore(AuditHashChain audit) {
        this.audit = audit;
    }

    /**
     * 写一条边并落链——图仓的唯一写入口。
     * why 唯一：所有写入都走这里，才保证"每一条边都有来源、都能回溯"；绕过它写边 = 图污染无据可查（ADR-136）。
     * 并发取舍：CopyOnWriteArrayList 承载全量边（读多写少，遍历天然不加锁）；
     * 两张 ConcurrentHashMap 做双向邻接索引（出边/入边各一张，BFS 两个方向都要能走）。
     * sourceEventId 是产生该边的业务事件（申请/交易/审批）标识——审计链靠它回答"这条边哪来的"。
     */
    public GraphEdge append(String srcType, String srcId, String dstType, String dstId,
                            String relType, double weight, String sourceEventId) {
        GraphEdge edge = new GraphEdge(srcType, srcId, dstType, dstId, relType, weight, Instant.now());
        String srcKey = key(srcType, srcId);
        String dstKey = key(dstType, dstId);
        // 三处写入一次做全：全量边表 + 出边索引 + 入边索引——查询时两个方向都能命中，不必全表扫
        edges.add(edge);
        outEdges.computeIfAbsent(srcKey, k -> new CopyOnWriteArrayList<>()).add(edge);
        inEdges.computeIfAbsent(dstKey, k -> new CopyOnWriteArrayList<>()).add(edge);
        // 来源入链：定位键 = 边源节点；负载 = 边五元组 + 来源事件——这一步让"这条边怎么来的"永远查得到
        audit.record(AuditEvent.EventType.GRAPH_EDGE_APPENDED, srcId,
                new AuditEvent.GraphEdgeAppendedSnapshot(srcKey, dstKey, relType, weight, sourceEventId));
        return edge;
    }

    // 为什么同时取出边和入边：一条边 (A)-USES->(DEV-1)，从 A 出发要走它、从 DEV-1 出发也要走它——
    // 子图查询要求"从任意端点都能扩展"，所以两个方向的索引都得查
    /** 某节点的相邻边（双向——BFS 扩展用）。 */
    public List<GraphEdge> adjacent(String nodeType, String nodeId) {
        String k = key(nodeType, nodeId);
        // 合并出边与入边：从任意一端都能走出这张图（BFS 扩展要求双向可达）
        List<GraphEdge> both = new ArrayList<>(outEdges.getOrDefault(k, List.of()));
        both.addAll(inEdges.getOrDefault(k, List.of()));
        return both;
    }

    // 返回副本而非内部列表：调用方拿到的是快照，改它不会污染图仓（防御性拷贝）
    /** 全量边（预筛/列表出口用，不可变快照——防止调用方拿到内部列表后随手改）。 */
    public List<GraphEdge> all() {
        return List.copyOf(edges);
    }

    static String key(String type, String id) {
        return type + ":" + id;
    }
}
```

`demo/demo06/controller/FraudGraphController.java`（薄壳：只转发；步骤 4 类尾追加子图查询）：

```java
package demo.demo06.controller;

import demo.demo06.service.GraphEdge;
import demo.demo06.service.GraphStore;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 反欺诈图出口（/demo06/fraud/graph）：插边为演示/联调用，生产由申请/交易管线在业务事件点调用。
 * 学习态用插边端点手工造图；生产态这个端点会关闭（§4.2），边由真实业务事件驱动写入。
 */
@RestController
@RequestMapping("/demo06/fraud/graph")
public class FraudGraphController {

    private final GraphStore graphStore;

    public FraudGraphController(GraphStore graphStore) {
        this.graphStore = graphStore;
    }

    /** 插边请求：weight/sourceEventId 可缺省（缺省按 1.0 / MANUAL）。 */
    // 为什么用包装类型 Double 而不是 double：null 才区分得出"没传"，缺省值在方法体里补——基本类型无法表达"未传"
    // 为什么插边要单开一个端点：学习态里没有申请/交易管线写边，只能手工灌——它同时是验证与演示的入口
    public record EdgeRequest(String srcType, String srcId, String dstType, String dstId,
                              String relType, Double weight, String sourceEventId) {}

    // 薄壳照旧：参数缺省补齐后转交给图仓的唯一写入口，本方法不自己拼 GraphEdge
    @PostMapping("/edges")
    public GraphEdge addEdge(@RequestBody EdgeRequest req) {
        return graphStore.append(req.srcType(), req.srcId(), req.dstType(), req.dstId(),
                req.relType(), req.weight() == null ? 1.0 : req.weight(),
                req.sourceEventId() == null ? "MANUAL" : req.sourceEventId());
    }

    // 边列表是验证与排障的观察出口：插完边来这里回读，确认真的进了图仓（all() 返回不可变快照）
    @GetMapping("/edges")
    public List<GraphEdge> edges() {
        return graphStore.all();
    }
}
```

**考考它**：写一条边，然后马上去审计链里找它——找得到吗？这就是"写边即入链"要考的东西。两条边插完，`verify` 的 `size` 应该正好是 **2**；如果边列表里有两条、`size` 还是 0，说明**边进了图但没留痕**（图污染窗口）。

**✅ 立即验证**（重启应用，空链起步）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/graph/edges" -H "Content-Type: application/json" \
  -d '{"srcType":"SUBJECT","srcId":"PSEUDO-A","dstType":"DEVICE","dstId":"DEV-1","relType":"USES_DEVICE","sourceEventId":"EVT-001"}'
# 预期输出（GraphEdge 实体序列化回显；occurredAt 以实际时间为准）：
# {"srcType":"SUBJECT","srcId":"PSEUDO-A","dstType":"DEVICE","dstId":"DEV-1","relType":"USES_DEVICE","weight":1.0,"occurredAt":"2026-09-06T10:00:00Z"}

curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/graph/edges" -H "Content-Type: application/json" \
  -d '{"srcType":"SUBJECT","srcId":"PSEUDO-B","dstType":"DEVICE","dstId":"DEV-1","relType":"USES_DEVICE","sourceEventId":"EVT-002"}'

curl -s http://localhost:8081/demo06/fraud/graph/edges | grep -c PSEUDO
# 预期输出：2（两条边都进了图仓）

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（写边即入链：2 条 GRAPH_EDGE_APPENDED）：
# {"intact":true,"brokenAtSeq":-1,"size":2}
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo06` 包根）或路由漏 `/demo06/fraud` 前缀；size 不是 2 → `append` 里 `audit.record(...)` 那行漏写（边进了图但没留痕）。

**一问自查**：`GraphStore` 把"边存哪"隔离在一个类里，好处是什么？（答：`GraphQueryService`/`CommunityDetector` 只依赖它的方法签名，将来换 JDBC/Neo4j 时它们零改动——§4.1 会印证这一点。）


### 步骤 4：三跳子图查询——从 PSEUDO-A 出发，三跳内关联网一次取回

**步骤进度 · 步骤 4/12**：图仓能存边了，但"从某个主体出发看它的关联网"还没有取数口。这一步补上——它是后面所有调查的**最小取数单元**。

**三问**：①它是干什么的——`GraphQueryService.expandSubgraph` 从种子节点做宽度优先扩展，深度 ≤ maxHops，返回可达节点与途经边——这是图谱 Agent 工具（步骤 8）与人工排查共用的只读取数口；②为什么此刻需要——步骤 5 的预筛用全图分量，但**调查与归因需要"从某个主体出发看它的关联网"**，子图查询是调查视角的最小取数单元；③为什么这么写——**visited 集合防环**：图里天然有环（A 用 DEV-1、DEV-1 又被 A 用——重复边/双向边），无限扩展会死循环；跳数按边计（种子为第 0 跳），与生产态递归 CTE 的 `lvl < N` 语义一致（§4.1）。节点/边统一序列化为人类可读串（`TYPE:ID`、`src -REL-> dst`），LLM 归因与 HTTP 响应共用同一形态。

`demo/demo06/service/GraphQueryService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 关系图查询（只读——调查类取数最小权限，ADR-135）。
 * 为什么只读：图谱 Agent 用工具调用它，Agent 一旦被注入利用，也只可能"多读"，不可能"多写"。
 * 实体标识全部为假名，图数据本身不含明文 PII。
 */
@Service
public class GraphQueryService {

    private final GraphStore graphStore;

    public GraphQueryService(GraphStore graphStore) {
        this.graphStore = graphStore;
    }

    // BFS 而非 DFS：按"跳数"分层扩展，天然匹配"三跳内关联"的语义，也不易被深链拖爆递归栈
    /** 三跳（可调）关联子图：BFS 限深扩展，visited 防环。返回节点串与边串（人类可读形态）。 */
    public SubGraph expandSubgraph(String seedType, String seedId, int maxHops) {
        String seedKey = GraphStore.key(seedType, seedId);
        // visited 是防环的关键：图里天然有环（重复边/双向边），没有它 BFS 会被环拽进死循环
        Set<String> visited = new HashSet<>();
        visited.add(seedKey);
        // frontier = 当前层的待扩展节点；next = 下一层——用两层队列实现"按跳分层"，
        // 层数到 maxHops 就停，等价于生产态递归 CTE 里 lvl < N 的语义
        Deque<String> frontier = new ArrayDeque<>();
        frontier.add(seedKey);
        Set<String> nodes = new LinkedHashSet<>();          // LinkedHashSet：保持发现顺序，输出稳定可读
        nodes.add(seedKey);
        Set<String> edgeLines = new LinkedHashSet<>();      // 同一条边会从两端各枚举一次——用 Set 去重
        for (int level = 0; level < maxHops && !frontier.isEmpty(); level++) {
            Deque<String> next = new ArrayDeque<>();
            while (!frontier.isEmpty()) {
                String cur = frontier.poll();
                for (GraphEdge e : graphStore.adjacent(typeOf(cur), idOf(cur))) {
                    // 一条边有两个端点，判断"另一端"是哪个：当前端等于边的 src 就取 dst，否则取 src
                    String other = e.srcType().equals(typeOf(cur)) && e.srcId().equals(idOf(cur))
                            ? GraphStore.key(e.dstType(), e.dstId())
                            : GraphStore.key(e.srcType(), e.srcId());
                    edgeLines.add(edgeLine(e));
                    if (visited.add(other)) {               // 只把新见到的节点放进下一层——见过了就不再入队
                        next.add(other);
                    }
                }
            }
            // 一层扩完：把新见到的节点并入结果，再以它们为起点扩下一层（frontier 换班）
            nodes.addAll(next);
            frontier = next;
        }
        return new SubGraph(List.copyOf(nodes), List.copyOf(edgeLines));
    }

    // 边的可读形态："SRC:ID -REL-> DST:ID"——LLM 能直接把它当证据引用，HTTP 响应也回同一串
    private String edgeLine(GraphEdge e) {
        return GraphStore.key(e.srcType(), e.srcId()) + " -" + e.relType() + "-> "
                + GraphStore.key(e.dstType(), e.dstId());
    }

    private String typeOf(String nodeKey) {
        return nodeKey.substring(0, nodeKey.indexOf(':'));
    }

    private String idOf(String nodeKey) {
        return nodeKey.substring(nodeKey.indexOf(':') + 1);
    }

    // 节点/边都用字符串：LLM 能直接引用、HTTP 能直接序列化——省掉"对象→文本"的二次转换
    /** 子图快照（给图谱 Agent 与 LLM 归因消费）——节点串 + 边串，两个消费者共用同一形态。 */
    public record SubGraph(List<String> nodes, List<String> edges) {}
}
```

在 `demo/demo06/controller/FraudGraphController.java` 做两处增量：**import 区追加** `demo.demo06.service.GraphQueryService`、`org.springframework.web.bind.annotation.PathVariable`、`org.springframework.web.bind.annotation.RequestParam`；**构造器整方法替换为**（新增注入子图查询）：

```java
    // ★ 本步新增：注入子图查询——图出口从"只能插边/列边"升级到"能按种子查关联"
    private final GraphStore graphStore;
    private final GraphQueryService graphQueryService;   // ★ 本步新增

    public FraudGraphController(GraphStore graphStore, GraphQueryService graphQueryService) {   // ★ 本步修改：原为单参构造器
        this.graphStore = graphStore;
        this.graphQueryService = graphQueryService;      // ★ 本步新增
    }
```

**类尾追加以下完整代码**（放在 `edges()` 方法之后、类结束花括号之前）：

```java
    /** 子图查询：从种子节点三跳（可调）扩展。 */
    @GetMapping("/subgraph")
    public GraphQueryService.SubGraph subgraph(@RequestParam String seedType, @RequestParam String seedId,
                                               @RequestParam(defaultValue = "3") int hops) {
        return graphQueryService.expandSubgraph(seedType, seedId, hops);
    }
```

**考考它**：让查询自己出题——**先故意灌一条重复边，制造一个环**（A→DEV-1 再来一条），再从 A 出发查。它会不会晕？看到节点里 `SUBJECT:PSEUDO-A` 只出现 **1 次** = visited 去重生效、没被环带进去；如果查询挂死不返回，就是 `visited.add(other)` 那行漏写了。

**✅ 立即验证**（沿用步骤 3 的两条边；若中途重启过应用，先重灌步骤 3 的两条插边）：

```bash
curl -s "http://localhost:8081/demo06/fraud/graph/subgraph?seedType=SUBJECT&seedId=PSEUDO-A&hops=3"
# 预期输出（A→DEV-1→B 两跳可达；节点含种子自身）：
# {"nodes":["SUBJECT:PSEUDO-A","DEVICE:DEV-1","SUBJECT:PSEUDO-B"],"edges":["SUBJECT:PSEUDO-A -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-1"]}

# 防环验证：重复灌同一条边（制造 A-DEV-1 双边环），再查——不死循环、节点不重复
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/graph/edges" -H "Content-Type: application/json" \
  -d '{"srcType":"SUBJECT","srcId":"PSEUDO-A","dstType":"DEVICE","dstId":"DEV-1","relType":"USES_DEVICE","sourceEventId":"EVT-003"}'
curl -s "http://localhost:8081/demo06/fraud/graph/subgraph?seedType=SUBJECT&seedId=PSEUDO-A&hops=3" | grep -o "SUBJECT:PSEUDO-A" | wc -l
# 预期输出：1（visited 去重生效，种子只出现一次）
```

失败排查：查询挂死不返回 → `visited.add(other)` 那行漏写（环把 BFS 打成死循环）；hops 改 0 仍返回邻居 → level 循环边界写错（0 跳应只返回种子自身）；404 → 构造器替换漏改（`subgraph()` 注入没生效）。

**一问自查**：为什么子图查询返回的是"节点串 + 边串"而不是 `GraphEdge` 对象列表？（答：同一份子图要给两个消费者——图谱 Agent 工具与 LLM 归因，都要人类/模型可读的文本形态；统一成串，两处共用一套，不必各自转一遍。）


### 步骤 5：统计预筛接上 scan——7 条边喂进去，扫出 1 个候选分量

**步骤进度 · 步骤 5/12**：取数口有了。这一步把步骤 1 的空壳 `scan` 换成真本事——**从边到候选团伙**，这是 LLM 归因的准入条件。

**三问**：①它们是干什么的——`CommunityDetector` 是"快通道"：用并查集把图聚成连通分量，分量内主体数 ≥ 阈值且边密度 ≥ 阈值即为候选团伙（确定性、毫秒级、可解释）；`FraudScanService` 串"取全图 → 预筛 → 出候选"；②为什么此刻需要——图仓与子图查询已立（步骤 3/4），"从边到候选团伙"是 LLM 归因（步骤 6）的准入条件：没有统计预筛，LLM 要对着全图瞎猜，又慢又不可控；③为什么这么写——并查集近 O(n) 且代码短（连通分量标准解）；阈值外置配置（`@Value` 带默认值，与 04 篇 `risk.prompt-version` 同款纪律），**学习态默认 3 主体/0.5 密度让演示拓扑可命中**（生产建议 5 主体，改配置不改代码）；密度 = 分量边数/节点数（平均连接强度），主体数与密度双门槛拦"一个人自己转钱"这类单点分量。scan 是纯读操作不入链（候选不是事实，开案/归档才是动作——步骤 7 才落链）。

`src/main/resources/application-demo06.yaml` **末尾追加**（本步新增；阈值外置，生产调参不改代码）：

```yaml
# ★ 本步新增：反欺诈预筛阈值——外置配置，生产调参不改代码（与 04 篇 risk.prompt-version 同款纪律）
risk:
  fraud:
    min-subjects: 3      # 候选团伙最少主体数（生产建议 5，学习态取 3 让演示拓扑可命中）
    min-density: 0.5     # 分量边密度阈值（边数/节点数，拦单点分量）
```

`demo/demo06/service/CommunityDetector.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 统计预筛（快通道）：连通分量 + 主体数/密度双阈值，确定性产出候选团伙。
 * 为什么确定性这么重要：预筛结果要能进审计口径——"为什么把这几个人圈成一群"必须能复现、能解释，
 * 而 LLM 归因是不可复现的，所以预筛必须是纯统计。
 * 两个阈值都外置配置（@Value 带默认值）：学习态取 3/0.5 让演示拓扑可命中，生产调高不改一行代码。
 */
@Service
public class CommunityDetector {

    private final int minSubjects;
    private final double minDensity;

    // @Value 带默认值：配置缺省也能起（学习态靠 application-demo06.yaml 覆盖），生产改配置不改代码
    public CommunityDetector(@Value("${risk.fraud.min-subjects:3}") int minSubjects,
                             @Value("${risk.fraud.min-density:0.5}") double minDensity) {
        this.minSubjects = minSubjects;
        this.minDensity = minDensity;
    }

    // 内部态（比对外 CandidateView 重）：带整份边集，供归因用；对外投影时再剥掉
    /** 候选分量：componentId/主体假名/节点键/边集/密度（edgeCount/nodeCount）。 */
    public record Component(int componentId, List<String> subjects, List<String> nodeKeys,
                            List<GraphEdge> edges, int edgeCount, double density) {}

    // 并查集两个阶段：① 把每条边的两端 union 进同一集合；② 按根把边分组，每组即一个连通分量
    public List<Component> detect(List<GraphEdge> edges) {
        // 第一阶段：并查集。每个节点先当自己的父节点（parent.putIfAbsent），每条边把两端 union 到一起——
        // 跑完一遍，属于同一连通分量的节点就有同一个根
        Map<String, String> parent = new HashMap<>();
        for (GraphEdge e : edges) {
            String a = GraphStore.key(e.srcType(), e.srcId());
            String b = GraphStore.key(e.dstType(), e.dstId());
            parent.putIfAbsent(a, a);
            parent.putIfAbsent(b, b);
            union(parent, a, b);            // 并查集：把一条边的两端并进同一集合
        }
        Map<String, List<GraphEdge>> byRoot = new HashMap<>();
        for (GraphEdge e : edges) {
            byRoot.computeIfAbsent(find(parent, GraphStore.key(e.srcType(), e.srcId())),
                    k -> new ArrayList<>()).add(e);   // 按代表元分组——同一分量的边聚到一起
        }
        List<Component> result = new ArrayList<>();
        int id = 0;
        for (List<GraphEdge> compEdges : byRoot.values()) {
            TreeSet<String> nodes = new TreeSet<>();      // TreeSet：输出节点序稳定，便于对照 diff
            compEdges.forEach(e -> {
                nodes.add(GraphStore.key(e.srcType(), e.srcId()));
                nodes.add(GraphStore.key(e.dstType(), e.dstId()));
            });
            List<String> subjects = nodes.stream().filter(k -> k.startsWith("SUBJECT:")).toList();
            // 密度 = 边数 / 节点数：平均每个节点挂在几条边上，衡量"这群人连得多紧"——
            // 光人多不够（可能是网吧路人），还得连得密才算可疑
            double density = (double) compEdges.size() / nodes.size();
            // 双门槛：主体数不够（一个人自转）或连接太稀疏（偶然共用一次设备）都不算候选
            if (subjects.size() >= minSubjects && density >= minDensity) {
                result.add(new Component(++id, subjects, List.copyOf(nodes), compEdges,
                        compEdges.size(), density));
            }
        }
        return result;
    }

    // 合并两个集合：把 a 的根挂到 b 的根下——跑完所有边，"根相同"即"同属一个连通分量"
    private void union(Map<String, String> parent, String a, String b) {
        parent.put(find(parent, a), find(parent, b));
    }

    // 并查集查找：一路把节点父指针指向它的祖父（路径折半压缩），摊还后近 O(1)
    private String find(Map<String, String> parent, String x) {
        while (!parent.get(x).equals(x)) {
            parent.put(x, parent.get(parent.get(x)));   // 路径折半压缩：摊还近 O(1)
            x = parent.get(x);
        }
        return x;
    }
}
```

`demo/demo06/service/FraudScanService.java`（**整类替换为**：空壳换成真预筛；标注「本步新增」的字段与构造器、「本步修改」的 scan 方法体；步骤 6/7 还会整类替换两次——归因、开案逐步接入）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/** 反欺诈扫描（v1：纯统计预筛——候选不是事实，不入链；开案/归档才是动作，步骤 7 落链）。 */
@Service
public class FraudScanService {

    // ★ 本步新增：图仓（占位版没有任何依赖）——扫描要扫的"图"从这里取
    private final GraphStore graphStore;          // ★ 本步新增：图仓
    private final CommunityDetector detector;     // ★ 本步新增：快通道预筛（毫秒级、确定性）

    // ★ 本步修改：原为无参构造器——注入图仓与预筛器
    // 图仓供"取全图"，预筛器供"圈候选"——扫一次就是这两步的串联
    public FraudScanService(GraphStore graphStore, CommunityDetector detector) {
        this.graphStore = graphStore;
        this.detector = detector;
    }

    // 对外视图：只带扫描阶段要用的几个字段（后续步骤会增量加 hypothesis / caseId）
    /** 候选视图（对 HTTP 的窄投影：不带边集全量，字段序稳定）。 */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density) {}

    public record ScanSummary(List<CandidateView> candidates, Instant scannedAt) {}

    // ★ 本步修改：原为"返回空候选"的占位——整段换成真预筛
    // 链路：取全图 -> 预筛出候选分量 -> 投影成对外的 CandidateView（剥掉内部才需要的边集）
    public ScanSummary scan() {
        // 投影：内部态 Component（带整份边集）→ 对外态 CandidateView（瘦字段）——
        // HTTP 不该回那么重的边集，边集只在内部给归因用
        List<CandidateView> candidates = detector.detect(graphStore.all()).stream()
                .map(c -> new CandidateView(c.componentId(), c.subjects(), c.nodeKeys(),
                        c.edgeCount(), c.density()))
                .toList();
        return new ScanSummary(candidates, Instant.now());
    }
}
```

**考考它**：给系统喂一张"有团伙也有路人"的拓扑——4 个主体链式共用三台设备，外带一个孤零零的主体 E。**先猜扫出来几个候选**——是 1 个还是 2 个？看到 1 个候选（A/B/C/D 被圈、E 被滤）= 双门槛生效；如果 E 也混进候选，就是 `subjects.size() >= minSubjects` 那个过滤条件漏写了。

**✅ 立即验证**（重启应用，空链起步；先灌满演示拓扑——4 主体链式共用三台设备 + 1 孤立主体）：

```bash
for e in \
  'SUBJECT:PSEUDO-A:DEVICE:DEV-1' 'SUBJECT:PSEUDO-B:DEVICE:DEV-1' \
  'SUBJECT:PSEUDO-B:DEVICE:DEV-3' 'SUBJECT:PSEUDO-C:DEVICE:DEV-3' \
  'SUBJECT:PSEUDO-C:DEVICE:DEV-2' 'SUBJECT:PSEUDO-D:DEVICE:DEV-2' \
  'SUBJECT:PSEUDO-E:DEVICE:DEV-9'; do
  IFS=':' read -r st si dt di <<< "$e"
  curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/graph/edges" -H "Content-Type: application/json" \
    -d "{\"srcType\":\"$st\",\"srcId\":\"$si\",\"dstType\":\"$dt\",\"dstId\":\"$di\",\"relType\":\"USES_DEVICE\",\"sourceEventId\":\"SEED\"}"
done

curl -s -X POST "http://localhost:8081/demo06/fraud/scan"
# 预期输出（1 个候选分量：A/B/C/D 经 DEV-1/3/2 桥接成一个分量；E 孤立分量主体数 1 < 3 被滤；scannedAt 以实际为准）：
# {"candidates":[{"componentId":1,"subjects":["SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"nodeKeys":["DEVICE:DEV-1","DEVICE:DEV-2","DEVICE:DEV-3","SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"edgeCount":7,"density":1.0}],"scannedAt":"2026-09-06T10:05:00Z"}

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（7 条插边入链；scan 本身不入链）：
# {"intact":true,"brokenAtSeq":-1,"size":7}
```

失败排查：candidates 为空 → 阈值过严（`risk.fraud.min-density` 调到 0.5 以下再试）或拓扑边灌漏（`GET /demo06/fraud/graph/edges | grep -c USES_DEVICE` 应为 7）；E 混进候选 → `subjects.size() >= minSubjects` 过滤条件漏写。

**一问自查**：为什么 `scan` 这一步不入链？（答：候选是"统计上可疑"，不是事实；开案/归档才是动作——动作才落链，步骤 7 落。）


### 步骤 6：LLM 归因接上 scan——每个候选带走一份团伙假说

**步骤进度 · 步骤 6/12**：候选扫出来了，但它是"统计上可疑"。这一步让扫描能回答**"为什么可疑"**——给每个候选配一份 LLM 归因假说。

**三问**：①它们是干什么的——`GangHypothesis` 是归因的**结构化产物契约**（是否成立/团伙类型/证据/证据缺口/置信度）；`GangAttributionService` 把候选子图交给 LLM 做归因——"慢通道"：只有统计预筛命中的分量才花这一次 LLM 调用；`FraudScanService` 整类替换接入归因，scan 响应每候选带假说；②为什么此刻需要——步骤 5 产出的候选是"统计上可疑"，监管口径必须回答"为什么可疑"——归因假说就是候选团伙的**解释**，没有它开案（步骤 7）没有依据；③为什么这么写——**`entity(Class)` 结构化输出**（01 篇同款 API）+ **boundedElastic 桥接**（阻塞 LLM 调用不占 EventLoop）；System Prompt 两条硬规则：每条 evidence 必须引用子图中的具体节点/边（防臆造——证据可核对），证据不足时 plausible=false 并列出 missingEvidence（把"不确定"变成可行动的调查方向，而不是硬猜一个结论）；假说**此刻不入链**——它还是判断，步骤 7 的开案/归档动作才落链。

> **API 规格**（本地 jar javap 实证，Spring AI 2.0.0）：`CallResponseSpec.entity(Class<T>)` 把模型返回的 JSON 反序列化成 `T`；真实重载还有 `entity(Class<T>, Consumer<EntityParamSpec>)`（`EntityParamSpec` 仅 `useProviderStructuredOutput()` / `validateSchema()` 两个方法，**没有** `maxAttempts()`），以及 `entity(ParameterizedTypeReference<T>)`。返回值：`T`（解析失败抛异常）；泛型集合用 `ParameterizedTypeReference` 重载。本篇用最简 `entity(GangHypothesis.class)`——对 DeepSeek（仅 `json_object` 一档）两种变体效果差别不大。详见 01 篇步骤 3 与 [教程 23-SpringAI2-API基准]。

`demo/demo06/service/GangHypothesis.java`：

```java
package demo.demo06.service;

import java.util.List;

/**
 * 团伙假说：LLM 归因的结构化产物。
 * 为什么 evidence/missingEvidence 各是一栏：把"我看到了什么"和"我还差什么"分开——
 * 前者是证据（可核对），后者是调查方向（下一步派给三个调查 Agent）；证据必须指向子图中的具体节点/边，禁止臆造。
 */
public record GangHypothesis(
        boolean plausible,
        String gangType,              // 设备农场 / 资金闭环 / 材料造假互助
        List<String> evidence,        // 引用子图节点/边的证据描述——每条都能回子图核对
        List<String> missingEvidence, // 证据缺口（下一步调查方向）——把"不确定"变成可行动项
        double confidence
) {}
```

`demo/demo06/service/GangAttributionService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 团伙归因（慢通道）：候选子图 → GangHypothesis。与 01 篇同款：Builder 现取现建 + entity 结构化输出。 */
@Service
public class GangAttributionService {

    // 提示词写成 static final 常量：它是"规则"不是"数据"，与请求无关，编译期固定
    private static final String SYSTEM_PROMPT = """
            你是反欺诈分析师。根据关联子图判断是否存在欺诈团伙。
            规则：
            1. 每条 evidence 必须引用子图中具体的节点或边（原样引用节点串/边串），禁止臆造
            2. 证据不足时 plausible 给 false，并把缺口写进 missingEvidence（下一步调查方向）
            3. gangType 只能是：设备农场 / 资金闭环 / 材料造假互助
            """;

    // 归因是一次性对话（不用记忆、不用工具），所以直接 build 一个干净实例即可——与三个调查 Agent 的装配方式不同，
    // 因为那三个要挂工具面、要并存在容器里给 @Qualifier 注入，才必须做成 Bean
    private final ChatClient chatClient;

    // 注入 Builder 现取现建：本项目零 @Bean ChatClient，容器里不会出现多个同类型 Bean，也就不需要 @Primary 消歧
    public GangAttributionService(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    public Mono<GangHypothesis> attribute(GraphQueryService.SubGraph subGraph) {
        // Mono.fromCallable：把阻塞调用包成"惰性声明"，订阅才执行；subscribeOn 把阻塞段隔离到弹性池
        return Mono.fromCallable(() -> chatClient.prompt()
                        .system(SYSTEM_PROMPT)
                        .user("子图节点：" + subGraph.nodes() + "\n子图边：" + subGraph.edges())
                        .call()
                        .entity(GangHypothesis.class))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo06/service/FraudScanService.java`（**整类替换为**：候选逐个接归因，scan 变慢通道端点；标注「本步新增」归因部分；`Flux` 并行归因各候选）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;                 // ★ 本步新增：多候选并行归因
import reactor.core.publisher.Mono;                 // ★ 本步新增：scan 变异步（归因含 LLM）

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/** 反欺诈扫描（v2：统计预筛 + LLM 归因——假说随候选返回，动作入链在步骤 7）。 */
@Service
public class FraudScanService {

    private final GraphStore graphStore;
    private final CommunityDetector detector;
    private final GangAttributionService attribution;   // ★ 本步新增：慢通道归因

    // ★ 本步修改：原为 (GraphStore, CommunityDetector) 两参——新增归因依赖
    public FraudScanService(GraphStore graphStore, CommunityDetector detector,
                            GangAttributionService attribution) {
        this.graphStore = graphStore;
        this.detector = detector;
        this.attribution = attribution;
    }

    // 候选视图长出一栏 hypothesis：扫描的产出从"可疑的一组人"升级成"可疑 + 为什么可疑"
    /** 候选视图（本步新增 hypothesis 字段——归因假说随候选返回）。 */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density, GangHypothesis hypothesis) {}

    public record ScanSummary(List<CandidateView> candidates, Instant scannedAt) {}

    // ★ 本步修改：原为同步 ScanSummary（只做预筛）——整段换成"预筛 + 并行归因"的异步链
    // 为什么是异步：归因含跨进程 LLM 调用（秒级阻塞），同步签名会占死 EventLoop；Mono 让出口与阻塞解耦
    public Mono<ScanSummary> scan() {
        List<CommunityDetector.Component> components = detector.detect(graphStore.all());
        return Flux.fromIterable(components)
                .flatMap(c -> attribution.attribute(toSubGraph(c))
                        .map(h -> toView(c, h)))            // flatMap 并发：多候选并行归因（IO 型，不占 EventLoop）
                // 排序收敛：flatMap 并发执行后完成顺序不定，按 componentId 排一下，让响应稳定、可比对
                .collectSortedList(Comparator.comparingInt(CandidateView::componentId))
                .map(views -> new ScanSummary(views, Instant.now()));
    }

    private CandidateView toView(CommunityDetector.Component c, GangHypothesis h) {
        return new CandidateView(c.componentId(), c.subjects(), c.nodeKeys(),
                c.edgeCount(), c.density(), h);
    }

    // 分量 → 子图：把内部态的分量转成归因服务认得的 SubGraph（节点串/边串），两个步骤共用同一形态
    private GraphQueryService.SubGraph toSubGraph(CommunityDetector.Component c) {
        // 把分量的边集转成"节点串/边串"——与步骤 4 的 SubGraph 同一形态，归因服务直接消费
        List<String> edgeLines = c.edges().stream()
                .map(e -> GraphStore.key(e.srcType(), e.srcId()) + " -" + e.relType() + "-> "
                        + GraphStore.key(e.dstType(), e.dstId()))
                .toList();
        return new GraphQueryService.SubGraph(c.nodeKeys(), edgeLines);
    }
}
```

同时 `demo/demo06/controller/FraudScanController.java` 的 `scan()` 方法**整方法替换为**（scan 从同步变异步 Mono——归因含 LLM 秒级调用）：

```java
    // ★ 本步修改：原为同步 FraudScanService.ScanSummary——归因含 LLM 秒级调用，换异步 Mono 出口
    @PostMapping("/scan")
    public Mono<FraudScanService.ScanSummary> scan() {
        return scanService.scan();
    }
```

并在 **import 区追加** `reactor.core.publisher.Mono`。

**考考它**：再扫一次同一张拓扑，这次结果里多了一栏 `hypothesis`。**先猜模型会把这群共设备的归成什么类型**——设备农场？资金闭环？看到 `gangType` 落在三种类型里、`evidence` 引用的都是子图里真实存在的边串 = 归因没臆造；如果 `evidence` 冒出子图里没有的节点，是 System Prompt 规则 1 被弱化了。

**✅ 立即验证**（沿用步骤 5 的 7 条边；若中途重启过应用，先重灌再继续；LLM 输出内容因模型而异，结构必须一致）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/scan"
# 预期输出（结构：每候选带 hypothesis；plausible/evidence 文案因模型而异——设备共享型拓扑通常归因为设备农场）：
# {"candidates":[{"componentId":1,"subjects":["SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"nodeKeys":["DEVICE:DEV-1","DEVICE:DEV-2","DEVICE:DEV-3","SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"edgeCount":7,"density":1.0,"hypothesis":{"plausible":true,"gangType":"设备农场","evidence":["SUBJECT:PSEUDO-A -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-3","SUBJECT:PSEUDO-C -USES_DEVICE-> DEVICE:DEV-3"],"missingEvidence":[],"confidence":0.8}}],"scannedAt":"2026-09-06T10:08:00Z"}

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（归因是判断不是动作，仍不入链）：
# {"intact":true,"brokenAtSeq":-1,"size":7}
```

失败排查：500 且日志有 JSON 解析错 → `GangHypothesis` 字段名与 LLM 输出键不一致（entity 反序列化按名匹配）；evidence 出现子图里不存在的节点 → System Prompt 规则 1 被弱化（臆造证据必须拦在提示词层）；响应秒回且 hypothesis 为 null → `attribution.attribute(...)` 的返回值没接进 `map`。

**一问自查**：为什么这一步的 scan 要变成异步 `Mono`，而步骤 5 的 scan 可以是同步的？（答：步骤 5 是纯内存计算（毫秒级，不切线程）；这一步引入了 LLM 调用（秒级阻塞）——同步签名会占死 EventLoop，必须包成 `Mono` 并 `subscribeOn(boundedElastic)`。）


### 步骤 7：归因成立就开案——cases 里出现一个 OPEN 案件

**步骤进度 · 步骤 7/12**：假说有了，但"假说成立之后呢"还没有载体。这一步把扫描的产出**落成一个可查询、可留痕的案件**——它会签（步骤 9）、定性（步骤 10）、名单标记（步骤 11）全往它身上挂。

**三问**：①它们是干什么的——`GangCase` 是调查案件契约（含状态机 `CaseStatus`，与 §2.4 状态图一一对应）；`GangCaseStore` 是学习态内存案件库；`CaseOpeningService` 是开案触发的业务落点：归因成立 → 开案（OPEN）+ `INVESTIGATION` 事件入链，不成立 → 归档且理由入链（**归档分支也不能无痕**——"预筛命中却无下文"在监管问询时是空窗）；`FraudScanService` 再次整类替换把开案串进 scan，`FraudScanController` 类尾追加案件查询出口；②为什么此刻需要——步骤 6 的假说已产出，"假说成立之后呢"必须有一个可查询、可留痕的载体，案件就是会签（步骤 9）、定性（步骤 10）、名单标记（步骤 11）的全部后续动作的挂靠点；③为什么这么写——**record + store 重建实现状态流转**（record 不可变，`updateStatus` 重建整个 record——状态变更本身就是一条新事实，没有"原地改字段"的暗箱）；归档走 `Mono.empty()`——候选被否决不是错误，不开案，但归档动作必须入链；开案定位键 = 案件号（`GC-` 前缀），后续回放 `/demo06/audit/replay/GC-xxx` 一键串起该案件全部事件。

`demo/demo06/service/GangCase.java`：

```java
package demo.demo06.service;

import java.time.Instant;
import java.util.List;

/**
 * 团伙调查案件：统计预筛 + 归因成立后开案，进入三 Agent 会签（步骤 9）与人工定性（步骤 10）。
 * 为什么案件号是回放键：整条流水线（开案/会签/定性/名单）都以它为 applicationId，
 * /demo06/audit/replay/GC-xxx 一键串起一个案件的全部事件——这是本篇合规叙事的骨架。
 */
public record GangCase(
        String caseId,
        List<String> memberSubjects,   // 分量内主体假名清单（SUBJECT:PSEUDO-N 形态，无明文 PII）
        String subgraphSummary,        // 子图摘要（节点/边计数；全文经调查工具取数）
        GangHypothesis hypothesis,     // 开案依据：LLM 归因假说
        CaseStatus status,
        Instant openedAt
) {
    /** 案件状态机（§2.4）：枚举只增不改（审计链按名序列化）。 */
    public enum CaseStatus { OPEN, CONFIRMED, DISMISSED, DESIGNATED, CANCELLED }
}
```

`demo/demo06/service/GangCaseStore.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存案件库（学习态）：开案/状态流转的唯一存储。
 * 生产态换 JDBC 落库（§4.2），方法签名不变——案件存哪同样被隔离在本类单点内。
 */
@Service
public class GangCaseStore {

    // 为什么用 ConcurrentHashMap：案件读写来自不同请求线程，学习态用并发容器兜住并发写，不引额外锁
    private final Map<String, GangCase> cases = new ConcurrentHashMap<>();

    // save 回吐保存后的对象：调用方可直接接着用，不必再 find 一次
    public GangCase save(GangCase gangCase) {
        cases.put(gangCase.caseId(), gangCase);
        return gangCase;
    }

    public Optional<GangCase> find(String caseId) {
        return Optional.ofNullable(cases.get(caseId));
    }

    public List<GangCase> all() {
        return List.copyOf(cases.values());
    }

    // record 不可变，所以"改状态"= 用旧值 + 新状态重建一个 GangCase——变更本身成为一条新事实，不留暗箱
    /** 状态流转：record 重建（不可变契约下的状态变更——新状态是一条新事实，不是原地改字段）。 */
    public GangCase updateStatus(String caseId, GangCase.CaseStatus next) {
        GangCase cur = find(caseId).orElseThrow(() -> new IllegalArgumentException("案件不存在：" + caseId));
        GangCase updated = new GangCase(cur.caseId(), cur.memberSubjects(), cur.subgraphSummary(),
                cur.hypothesis(), next, cur.openedAt());
        return save(updated);
    }
}
```

`demo/demo06/service/CaseOpeningService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 开案触发：归因成立开案 + INVESTIGATION 入链；不成立归档且理由入链（无痕即漏）。 */
@Service
public class CaseOpeningService {

    // 三样依赖各司其职：attribution 判断、store 落案件、audit 落链——判断与动作在本服务里绑定
    private final GangAttributionService attribution;
    private final GangCaseStore store;
    private final AuditHashChain audit;

    // 依赖归因（判断）、案件库（落案件）、审计链（落链）——"判断 + 动作 + 留痕"三件套收口在本服务
    public CaseOpeningService(GangAttributionService attribution, GangCaseStore store,
                              AuditHashChain audit) {
        this.attribution = attribution;
        this.store = store;
        this.audit = audit;
    }

    // 为什么这个服务自己调归因、而不是沿用步骤 6 里 scan 直接调：动作（开案/归档）与判断（归因）绑在一起，
    // 才能保证"每次归因都有对应的动作落链"——不留"归因了但没人记录"的窗口
    // 开案与归档共用一次归因结果：plausible 决定走哪条分支——两条分支都落链，只是事件摘要不同
    /** 归因成立 → 开案（OPEN，进三路会签）；不成立 → 归档入链后返回空流。 */
    public Mono<GangCase> openIfPlausible(List<String> memberSubjects,
                                          GraphQueryService.SubGraph subGraph) {
        // flatMap 而非 map：开案分支要返回 Mono<GangCase>、归档分支返回 Mono.empty()，
        // flatMap 才能让"空流"这一条语义透出去（map 会把空流包成 Mono<Mono<...>>）
        return attribution.attribute(subGraph)
                .flatMap(hypothesis -> {
                    if (!hypothesis.plausible()) {
                        // 归档分支也要留痕：候选被否决不是错误，但"为什么没下文"必须可查（监管问询的空窗）
                        audit.record(AuditEvent.EventType.INVESTIGATION,
                                memberSubjects.isEmpty() ? "UNKNOWN" : memberSubjects.getFirst(),
                                new AuditEvent.InvestigationSnapshot("ARCHIVED",
                                        "归因不成立，缺口：" + String.join("；", hypothesis.missingEvidence()),
                                        memberSubjects));
                        return Mono.empty();     // 空流：不开案（被否决不是异常，交由调用方 switchIfEmpty 处理）
                    }
                    // 案件号 GC- + 8 位随机——它同时是审计回放键（/demo06/audit/replay/GC-xxx）
                    // 案件号 = GC- + 8 位随机后缀：短、可读、天然唯一——它同时是审计回放的定位键
                    GangCase gangCase = new GangCase(
                            "GC-" + UUID.randomUUID().toString().substring(0, 8),
                            memberSubjects,
                            "nodes=" + subGraph.nodes().size() + ",edges=" + subGraph.edges().size(),
                            hypothesis,
                            GangCase.CaseStatus.OPEN,
                            Instant.now());
                    store.save(gangCase);
                    audit.record(AuditEvent.EventType.INVESTIGATION, gangCase.caseId(),
                            new AuditEvent.InvestigationSnapshot("CASE_OPENED",
                                    "类型=" + hypothesis.gangType() + " 置信=" + hypothesis.confidence(),
                                    memberSubjects));
                    return Mono.just(gangCase);
                });
    }
}
```

`demo/demo06/service/FraudScanService.java`（**整类替换为**：scan 串起"预筛 → 归因 → 开案/归档"，返回开案数与归档数；标注「本步新增」开案部分）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/** 反欺诈扫描（v3 终态：预筛 → 归因 → 开案/归档——动作全部入链）。 */
@Service
public class FraudScanService {

    private final GraphStore graphStore;
    private final CommunityDetector detector;
    // ★ 本步新增：开案触发取代直接归因——归因下沉进 opening，scan 只管"编排"
    private final CaseOpeningService opening;

    // ★ 本步修改：原为 (GraphStore, CommunityDetector, GangAttributionService)——归因移交给 CaseOpeningService
    public FraudScanService(GraphStore graphStore, CommunityDetector detector,
                            CaseOpeningService opening) {
        this.graphStore = graphStore;
        this.detector = detector;
        this.opening = opening;
    }

    /** 候选视图（hypothesis 沿用步骤 6；caseId 为归因成立时开出的案件号，否则 null）。 */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density, GangHypothesis hypothesis,
                                String caseId) {}   // ★ 本步新增：caseId 字段

    public record ScanSummary(List<CandidateView> candidates, int casesOpened,   // ★ 本步修改：新增 casesOpened
                              int archived, Instant scannedAt) {}                 // ★ 本步新增：archived

    // ★ 本步修改：原为"预筛 + 归因"——开案/归档接进链尾，并统计开案数与归档数
    // switchIfEmpty 是本步的关键：openIfPlausible 对"归因不成立"返回空流（不是异常），
    // 这里必须显式补一个 caseId=null 的候选视图，否则候选会被静默吞掉（ADR-134 要防的无痕）
    public Mono<ScanSummary> scan() {
        List<CommunityDetector.Component> components = detector.detect(graphStore.all());
        return Flux.fromIterable(components)
                .flatMap(c -> opening.openIfPlausible(c.subjects(), toSubGraph(c))
                        .map(gangCase -> toView(c, gangCase.hypothesis(), gangCase.caseId()))
                        // 归档分叉：空流不是异常，用 switchIfEmpty 补一个 caseId=null 的候选视图
                        .switchIfEmpty(Mono.defer(() -> Mono.just(toView(c, null, null)))))
                // 排序收敛：并发归因 + 归档分叉后顺序不定，按 componentId 排序让响应稳定
                .collectSortedList(Comparator.comparingInt(CandidateView::componentId))
                .map(views -> new ScanSummary(views,
                        (int) views.stream().filter(v -> v.caseId() != null).count(),
                        (int) views.stream().filter(v -> v.hypothesis() != null && !v.hypothesis().plausible()).count(),
                        Instant.now()));
    }

    // toView 把"分量 + 假说 + 案件号"三样收进候选视图——无论归因成立与否都产出同一形态（caseId 可为 null）
    private CandidateView toView(CommunityDetector.Component c, GangHypothesis h, String caseId) {
        return new CandidateView(c.componentId(), c.subjects(), c.nodeKeys(),
                c.edgeCount(), c.density(), h, caseId);
    }

    private GraphQueryService.SubGraph toSubGraph(CommunityDetector.Component c) {
        List<String> edgeLines = c.edges().stream()
                .map(e -> GraphStore.key(e.srcType(), e.srcId()) + " -" + e.relType() + "-> "
                        + GraphStore.key(e.dstType(), e.dstId()))
                .toList();
        return new GraphQueryService.SubGraph(c.nodeKeys(), edgeLines);
    }
}
```

在 `demo/demo06/controller/FraudScanController.java` 做两处增量：**import 区追加** `demo.demo06.service.GangCase`、`demo.demo06.service.GangCaseStore`、`org.springframework.web.bind.annotation.GetMapping`、`org.springframework.web.bind.annotation.PathVariable`、`java.util.List`；**构造器整方法替换为**（新增注入案件库）：

```java
    private final FraudScanService scanService;
    // ★ 本步新增：案件库——扫描开出的案件要有地方查（cases 端点）
    private final GangCaseStore caseStore;

    // ★ 本步修改：原为单参构造器——新增案件库依赖
    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore) {
        this.scanService = scanService;
        this.caseStore = caseStore;          // ★ 本步新增
    }
```

**类尾追加以下完整代码**（放在 `scan()` 方法之后、类结束花括号之前）：

```java
    /** 案件清单（验证开案是否成功的观察出口）。 */
    @GetMapping("/cases")
    public List<GangCase> cases() {
        return caseStore.all();
    }

    /** 单案件详情。 */
    @GetMapping("/cases/{caseId}")
    public GangCase caseDetail(@PathVariable String caseId) {
        return caseStore.find(caseId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + caseId));
    }
```

**考考它**：scan 完立刻查 `cases`——开出来的案子和刚才 scan 返回的 `caseId` 对得上吗？先看 `casesOpened` 猜一个数，再对账。看到案件状态 `OPEN`、案件号与 scan 里的一致 = 开案入链闭合；如果 `cases` 为空且 `archived=0`，说明候选被静默吞了——这正是 ADR-134 要防的"无痕"。

**✅ 立即验证**（沿用步骤 5/6 的 7 条边；归因成立与否因模型而异，两种分叉都已给出预期）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/scan"
# 预期输出（归因成立分叉：candidates 带 caseId；归因不成立则 hypothesis.plausible=false 且 caseId=null——两种都合法）：
# {"candidates":[{"componentId":1,"subjects":["SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"nodeKeys":["DEVICE:DEV-1","DEVICE:DEV-2","DEVICE:DEV-3","SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"edgeCount":7,"density":1.0,"hypothesis":{"plausible":true,"gangType":"设备农场","evidence":["SUBJECT:PSEUDO-A -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-3","SUBJECT:PSEUDO-C -USES_DEVICE-> DEVICE:DEV-3"],"missingEvidence":[],"confidence":0.8},"caseId":"GC-3f2a91c4"}],"casesOpened":1,"archived":0,"scannedAt":"2026-09-06T10:12:00Z"}

curl -s http://localhost:8081/demo06/fraud/cases
# 预期输出（1 个 OPEN 案件；caseId 以上一步 scan 返回为准）：
# [{"caseId":"GC-3f2a91c4","memberSubjects":["SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"subgraphSummary":"nodes=7,edges=7","hypothesis":{"plausible":true,"gangType":"设备农场","evidence":["SUBJECT:PSEUDO-A -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-3","SUBJECT:PSEUDO-C -USES_DEVICE-> DEVICE:DEV-3"],"missingEvidence":[],"confidence":0.8},"status":"OPEN","openedAt":"2026-09-06T10:12:00Z"}]

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（开案/归档各落 1 条 INVESTIGATION——两种分叉 size 都是 8）：
# {"intact":true,"brokenAtSeq":-1,"size":8}

# 归因不成立分叉的留痕核对（若 scan 返回 archived:1）：归档理由在链上可查
curl -s "http://localhost:8081/demo06/audit/replay/UNKNOWN" | grep -c ARCHIVED
# 预期输出（仅归因不成立分叉执行）：1
```

失败排查：cases 为空且 archived=0 → `openIfPlausible` 的空流分支没接 `switchIfEmpty`（候选被静默吞掉——这正是 ADR-134 要防的无痕）；verify size 仍 7 → 开案/归档两条 `audit.record(...)` 漏写其一。

**一问自查**：为什么归档（不开案）也要写一条审计事件？（答：归档也是"系统做过的决定"——"预筛命中却查无下文"在监管问询时是空窗，必须留下"为什么没开案"的理由。）


### 步骤 8：三个调查员上岗——4 个 ChatClient Bean 并存无歧义

**步骤进度 · 步骤 8/12**：案件开出来了，接下来"谁来查、从哪些角度看、看到的东西能改数据吗"要定清楚。这一步给案件配**三个各挂一件只读工具的调查 Agent**。

**三问**：①它们是干什么的——三个 `@Tool` 工具类各属一个调查视角：图谱 Agent 查子图（复用步骤 4 的 `GraphQueryService`）、行为 Agent 查滑动窗口特征（**真复用 09 篇 `SlidingWindowFeatureService`**——不是演示桩，09 篇灌过的事件这里直接可查）、情报 Agent 查黑名单（本迭代没有案件库存储，演示桩标注 + record 序列化返回，生产态接库）；`InvestigationAgentConfig` 把三个工具对象各暴露成一个 `MethodToolCallbackProvider`，再各装配一个独立 `ChatClient` Bean（视角写在 System Prompt、工具面写在 defaultTools——**工具面即权限面**）；②为什么此刻需要——步骤 7 已有案件，步骤 9 的会签编排要注入三个"成品 Agent"，装配必须先于编排；③为什么这么写——**三个独立 ChatClient Bean + @Qualifier 注入**（03 篇 `finalReviewChatClient` 先例：容器内多 ChatClient Bean 并存，注入处一律 @Qualifier 消歧）；工具挂载用 `defaultTools(provider)`——2.0.0 统一入口（`defaultTools(Object...)` 按 `instanceof` 分派 `@Tool` 标注 POJO / ToolCallback / Provider，源码实证；旧 `defaultToolCallbacks` 三重载已 `@Deprecated(forRemoval=true)`，勿再使用）；**调查类工具全部只读**（ADR-135：Agent 被注入利用时爆炸半径最小化，写动作统一走危险工具审批——步骤 11）；`ChatClientAutoConfiguration` 不自动收集容器内 provider（javap 实证其 `chatClientBuilder` 只注入 ChatModel/Observation 相关），所以每个 Agent 的工具面精确等于它挂载的 provider，互不越界。

> **API 规格**（本地 jar javap 实证，Spring AI 2.0.0；下面三个注解/方法在这一步首次使用，规格就地给，抄代码时对照看）：

| API | 完整签名 | 说明 |
|---|---|---|
| `@Tool` | `name()` default `""`；`description()` default `""`；`returnDirect()` default `false`；`resultConverter()` default `ToolCallResultConverter` 实现类 | 标在方法上；`name()` 不填则用方法名（**工具名只能用字母数字下划线中划线点，禁空格**）；`returnDirect=true` 时工具结果直接返回给调用方、不再过模型 |
| `@ToolParam` | `required()` default `true`；`description()` default `""` | 标在方法参数上；**只有这两个属性，没有 `value()`**；参数名本身取自 Java 形参名 |
| `MethodToolCallbackProvider.builder()` | `builder()` → `Builder`；`Builder.toolObjects(Object...)` → `Builder`；`Builder.build()` → `MethodToolCallbackProvider` | 把带 `@Tool` 的 POJO 收成一个 `ToolCallbackProvider` |
| `ChatClient.Builder.defaultToolCallbacks` | `(ToolCallback...)` / `(List<ToolCallback>)` / `(ToolCallbackProvider...)` | **已废弃**（2.0.0 `@Deprecated(forRemoval=true)`，3.0.0 移除）——勿再使用 |
| `ChatClient.Builder.defaultTools` | `defaultTools(Object...)` | **统一入口**：`@Tool` POJO / `ToolCallback` / `Provider` 混装按 `instanceof` 自动分派 |

`demo/demo06/tool/GraphInvestigationTools.java`：

```java
package demo.demo06.tool;

import demo.demo06.service.GraphQueryService;
import demo.demo06.service.GraphQueryService.SubGraph;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 图谱 Agent 的工具（全部只读——调查类工具最小权限，ADR-135）。
 * 为什么工具类里只有"查"：Agent 被注入利用时，工具面即爆炸半径——只读工具最多泄露，写不了数据。
 */
@Component
public class GraphInvestigationTools {

    private final GraphQueryService graphQueryService;

    public GraphInvestigationTools(GraphQueryService graphQueryService) {
        this.graphQueryService = graphQueryService;
    }

    // 工具方法把"读图"这一个动作暴露给 LLM；参数只能是假名，方法体只调只读的 expandSubgraph
    @Tool(name = "expand_subgraph",
          description = "查询某主体的三跳关联子图（只读）：节点类型与边语义，用于团伙关联分析。")
    public SubGraph expandSubgraph(
            // 只收假名（PSEUDO-A），不收明文——工具面本身也不接受 PII（v6 假名化的延续）
            @ToolParam(description = "种子主体假名标识（如 PSEUDO-A）") String seedSubject) {
        return graphQueryService.expandSubgraph("SUBJECT", seedSubject, 3);
    }
}
```

`demo/demo06/tool/BehaviorInvestigationTools.java`（真复用 09 篇滑动窗口——不是演示桩）：

```java
package demo.demo06.tool;

import tools.jackson.databind.ObjectMapper;

import demo.demo06.service.SlidingWindowFeatureService;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 行为 Agent 的工具：复用 v8 滑动窗口特征（只读快照，09 篇灌过的事件这里直接可查）。
 * 为什么说"真复用"而不是演示桩：它注入的就是 09 篇那个 SlidingWindowFeatureService，
 * 09 篇灌过的事件在这里真的查得到——三个视角只有情报视角是桩（本迭代没有黑名单库）。
 */
@Component
public class BehaviorInvestigationTools {

    private final SlidingWindowFeatureService features;
    private final ObjectMapper objectMapper;

    public BehaviorInvestigationTools(SlidingWindowFeatureService features, ObjectMapper objectMapper) {
        this.features = features;
        this.objectMapper = objectMapper;
    }

    // 返回值经 Jackson 序列化成字符串（LLM 工具入参/出参都是文本）——不手写 JSON，也不回内部对象
    @Tool(name = "query_behavior_features",
          description = "查询某主体的行为特征画像（只读）：近 1/10/60 分钟事件数、1 小时设备数、10 分钟金额合计。")
    public String queryBehaviorFeatures(
            @ToolParam(description = "主体假名标识（如 PSEUDO-A）") String subjectId) {
        return writeJson(features.snapshot(subjectId));
    }

    // 工具返回值是"线格式"，用 Jackson 序列化 record 产出——禁止手写 JSON 字符串
    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("行为特征序列化失败", e);
        }
    }
}
```

`demo/demo06/tool/IntelInvestigationTools.java`（演示桩已 record 化——零手写 JSON；生产态接黑名单库后替换方法体）：

```java
package demo.demo06.tool;

import tools.jackson.databind.ObjectMapper;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 情报 Agent 的工具：历史黑名单与案件库检索（只读）。
 * 本迭代没有黑名单库存储，故是【演示桩】——但它照样走 record 契约与 Jackson 序列化（零手写 JSON），
 * 生产态只需替换方法体、record 契约不动。
 */
@Component
public class IntelInvestigationTools {

    // 返回契约先定死：将来接真库时字段不变，只是取值从"演示常量"换成"真实命中数"
    /** 情报命中视图（演示桩的返回契约——生产态换真实检索结果，record 字段即接口）。 */
    public record IntelHit(String keyword, int blacklistHits, int similarCases) {}

    private final ObjectMapper objectMapper;

    public IntelInvestigationTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // 演示桩也走同一条"record + Jackson"通道——将来换成真检索，方法体一换即可，调用方无感
    @Tool(name = "search_intel",
          description = "检索内部黑名单与历史反欺诈案件（只读）：按主体/设备/账号假名匹配。")
    public String searchIntel(
            @ToolParam(description = "检索关键词（假名标识或团伙类型）") String keyword) {
        // 【演示桩】返回固定演示数据，非真实查询——本迭代没有黑名单库存储。
        // 生产实现：接黑名单库/历史案件库检索服务，接入前先落案件检索服务再替换本方法体（record 契约不变）。
        return writeJson(new IntelHit(keyword, 0, 1));
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("情报结果序列化失败", e);
        }
    }
}
```

`demo/demo06/config/InvestigationAgentConfig.java`（**本篇核心**，整类一次给出；步骤 11 类尾追加名单标记工具的 provider Bean）：

```java
package demo.demo06.config;

import demo.demo06.tool.BehaviorInvestigationTools;
import demo.demo06.tool.GraphInvestigationTools;
import demo.demo06.tool.IntelInvestigationTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 三个调查 Agent：独立 ChatClient Bean（03 篇 finalReviewChatClient 同模式，注入处 @Qualifier 消歧）。
 * 每个 Agent 只挂自己的只读 provider——工具面即权限面（ADR-135）。
 * 自动配置不收集容器内 provider（javap 实证），工具面精确等于显式挂载的 provider。
 */
@Configuration
public class InvestigationAgentConfig {

    // 三个 Agent 的公共纪律抽成常量：只引工具返回的证据、不定性——视角差异由各 Bean 的 defaultSystem 前缀补。
    // 规则 2 尤其关键：Agent 只出报告、不做 CONFIRMED/DISMISSED 结论——定性权在步骤 10 的人手里
    private static final String COMMON_RULE = """
            你是反欺诈调查员，从你的专属视角调查候选团伙。
            规则：
            1. 结论只引用你的工具返回的证据，禁止编造；证据不足写进 missingEvidence
            2. 你没有定性权——只产出调查报告，不做 CONFIRMED/DISMISSED 结论
            """;

    // provider 与 Agent 是两个 Bean：先把工具对象收成 provider（工具面），再把它挂给某个 Agent——
    // 这样同一个工具类将来可以只挂给需要的 Agent，工具面与 Agent 一一对应（ADR-135 的落点）
    @Bean
    public MethodToolCallbackProvider graphInvestigationToolsProvider(GraphInvestigationTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    @Bean
    public MethodToolCallbackProvider behaviorInvestigationToolsProvider(BehaviorInvestigationTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    @Bean
    public MethodToolCallbackProvider intelInvestigationToolsProvider(IntelInvestigationTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    // 每个 Agent 的差异只有两处：defaultSystem 的视角前缀、挂哪个 provider——其余纪律由 COMMON_RULE 统一
    @Bean
    // Bean 名 = 注入处的 @Qualifier 值：三个 Bean 同类型，只能靠名字消歧
    public ChatClient fraudGraphAgent(ChatClient.Builder builder,
            @Qualifier("graphInvestigationToolsProvider") MethodToolCallbackProvider provider) {
        return builder.defaultSystem("你的视角：关系图（设备/账号/资金关联）。" + COMMON_RULE)
                .defaultTools(provider)   // 2.0.0 统一入口：defaultTools 按 instanceof 分派 Provider
                .build();
    }

    // 视角前缀与图谱/情报 Agent 不同，provider 也换成行为工具——同一个 Agent 模板，三份"注入"
    @Bean
    public ChatClient fraudBehaviorAgent(ChatClient.Builder builder,
            @Qualifier("behaviorInvestigationToolsProvider") MethodToolCallbackProvider provider) {
        return builder.defaultSystem("你的视角：行为序列（频次/设备/渠道）。" + COMMON_RULE)
                .defaultTools(provider)
                .build();
    }

    // 情报视角：只能查黑名单/历史案件——三个 Agent 中唯一工具还是桩的一个（生产态接库）
    @Bean
    public ChatClient fraudIntelAgent(ChatClient.Builder builder,
            @Qualifier("intelInvestigationToolsProvider") MethodToolCallbackProvider provider) {
        return builder.defaultSystem("你的视角：历史情报（黑名单/历史案件）。" + COMMON_RULE)
                .defaultTools(provider)
                .build();
    }
}
```

**考考它**：现在容器里一共有几个 `ChatClient` Bean？03 篇的终审 + 本篇三个调查 = **4 个**。这一步专门考装配——重启能不能起得来。起得来 = 所有注入处的 @Qualifier 都消歧了；如果启动报 `NoUniqueBeanDefinitionException`，就是某个按类型注入 `ChatClient` 的地方漏了 @Qualifier。

**✅ 立即验证**（重启应用——三 Agent Bean 与既有 Bean 并存的装配验证；内存链/图仓清空，本步只验装配与老链路）：

```bash
# 老链路照旧（预审一发落 2 事件——多 ChatClient Bean 不影响 Builder 注入路径）
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-AGT" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年。流水: 月均回款50万元。征信: 无逾期。"
curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（重启空链起步 + 预审 2 事件）：
# {"intact":true,"brokenAtSeq":-1,"size":2}

# 行为工具底层出口真数据核对（09 篇滑动窗口同源——灌一条流式事件，特征窗口里应能查到）
curl -s -X POST "http://localhost:8081/demo06/stream/events" -H "Content-Type: application/json" \
  -d '{"eventId":"EVT-B1","type":"TRANSACTION","subjectId":"PSEUDO-A","deviceId":"DEV-1","amountWan":2.0,"channel":"app","occurredAt":"2026-09-06T10:00:00Z"}'
curl -s -X POST "http://localhost:8081/demo06/stream/features" -H "Content-Type: application/json" \
  -d '{"eventId":"EVT-B2","type":"TRANSACTION","subjectId":"PSEUDO-A","deviceId":"DEV-1","amountWan":3.0,"channel":"app","occurredAt":"2026-09-06T10:01:00Z"}'
# 预期输出（FeatureSnapshot：1min 计数 2——行为 Agent 的工具取的就是这份数据）：
# {"subjectId":"PSEUDO-A","txnCount1min":2,"txnCount10min":2,"txnCount1h":2,"distinctDevice1h":1,"amountSum10min":5.0}
```

失败排查：启动报 `NoUniqueBeanDefinitionException` → 某 ChatClient 注入处缺 @Qualifier（容器内已有 03 篇终审 + 本篇三个调查共 4 个 ChatClient Bean，按类型注入必须消歧）；启动报工具相关错 → provider Bean 的 `toolObjects(...)` 漏传工具对象。

**一问自查**：为什么每个 Agent 只挂一个 provider，而不是把三个工具类的 provider 都挂上去？（答：工具面即权限面——图谱 Agent 不该能查黑名单、情报 Agent 不该能读行为序列；每个 Agent 的工具面精确等于它挂的 provider，是 ADR-135 的落点。）


### 步骤 9：三路并行会签——一次 investigate 拿回三份报告

**步骤进度 · 步骤 9/12**：三个调查员都上岗了，但"谁来派活、三份报告怎么合、合出来的算什么"还没定。这一步把它们串成一条**会签流水线**。

**三问**：①它们是干什么的——`InvestigationReport` 是三 Agent 的统一产出契约（视角/是否支持假说/发现/证据缺口/置信度）；`InvestigationOrchestrator` 用 `Mono.zip` 三路并行调查、把三份报告聚合成 `JointReport`（一致点 + 分歧清单）并整体入链；`FraudScanController` 类尾追加 investigate 端点；②为什么此刻需要——案件已开（步骤 7）、Agent 已装配（步骤 8），"开案之后查什么、谁来查、结论给谁"就是会签这一步；③为什么这么写——**三路 `Mono.fromCallable + boundedElastic`**（每次 LLM 调用是秒级阻塞操作，不占 EventLoop）；`Mono.zip` 汇合（三路都完成才聚合——会签要的是齐套意见，缺一路就是证据缺口，`zip` 的"任一失败即整体失败"语义恰好符合"报告必须三份齐全"的验收口径）；**perspective 由编排器重建覆盖**（LLM 自己填视角字段不可靠，record 重建保证三份报告视角标注与注入的 Agent 一致）；**聚合只呈现不裁决**（ADR-134）：`allSupport` 与分歧清单是给调查员的整理材料，不是结论——三票一致也可能是三份报告引用了同一份被污染的数据。

`demo/demo06/service/InvestigationReport.java`：

```java
package demo.demo06.service;

import java.util.List;

/**
 * 调查报告：三个 Agent 的统一产出契约（会签的输入）。
 * 为什么三份报告同一个类型：聚合器只按字段整理"一致/分歧"，不关心是哪一路——
 * 视角靠 perspective 字段区分，类型统一让 Mono.zip 能把三个不同类型的报告收成同一形态。
 */
public record InvestigationReport(
        String perspective,          // GRAPH / BEHAVIOR / INTEL（编排器重建覆盖，不信任 LLM 自填）
        boolean supportsHypothesis,
        List<String> findings,       // 关键发现（引用工具证据）
        List<String> missingEvidence,
        double confidence
) {}
```

`demo/demo06/service/InvestigationOrchestrator.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

// 它只做两件事：把三份独立报告凑齐（zip），把"一致/分歧"整理成人看得懂的一段（aggregate）——
// 不投票、不写状态、不定罪
/**
 * 调查编排器：三路并行（Mono.zip）+ 会签聚合。
 * 聚合只整理一致/分歧，不投票、不定罪（ADR-134）；报告整体入链（REPORT_FILED）。
 * 三个 Agent 从容器按 @Qualifier 注入——它们是独立 Bean，视角与工具面在装配期就固化好，编排器只负责"派活 + 汇总"。
 */
@Service
public class InvestigationOrchestrator {

    // 三个 Agent 由容器按 @Qualifier 注入：它们是独立 Bean，视角/工具面在装配期就固化好
    private final ChatClient graphAgent;
    private final ChatClient behaviorAgent;
    private final ChatClient intelAgent;
    private final GangCaseStore caseStore;
    private final AuditHashChain audit;

    // 三个 Agent 同类型（ChatClient），构造参数上逐个 @Qualifier 按 Bean 名消歧
    public InvestigationOrchestrator(
            @Qualifier("fraudGraphAgent") ChatClient graphAgent,
            @Qualifier("fraudBehaviorAgent") ChatClient behaviorAgent,
            @Qualifier("fraudIntelAgent") ChatClient intelAgent,
            GangCaseStore caseStore, AuditHashChain audit) {
        this.graphAgent = graphAgent;
        this.behaviorAgent = behaviorAgent;
        this.intelAgent = intelAgent;
        this.caseStore = caseStore;
        this.audit = audit;
    }

    // allSupport 只是"三路是否都支持"的快照，不是结论——真正的定性由步骤 10 的人工端点做
    /** 会签产物：三份报告 + 一致性 + 分歧清单——提交人工定性。 */
    public record JointReport(String caseId, List<InvestigationReport> reports,
                              boolean allSupport, List<String> divergences) {}

    public Mono<JointReport> investigate(String caseId) {
        // 先取案件：取不到直接抛（会签必依附于一个真实案件，凭空会签没有意义）
        GangCase gangCase = caseStore.find(caseId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + caseId));
        // 三个 Agent 拿到同一份调查简报（案件 + 待验证假说 + 成员），各自用自己的工具取证
        String brief = "案件：" + caseId
                + "\n待验证假说：" + gangCase.hypothesis().gangType()
                + "\n成员：" + gangCase.memberSubjects()
                + "\n调用你的专属工具收集证据后，输出调查报告。";
        // 三路各自独立发起（互不等待）——Mono 是惰性声明，真正并行发生在后面 zip 订阅时
        Mono<InvestigationReport> graph = run(graphAgent, "GRAPH", brief);
        Mono<InvestigationReport> behavior = run(behaviorAgent, "BEHAVIOR", brief);
        Mono<InvestigationReport> intel = run(intelAgent, "INTEL", brief);
        // zip：三路都完成才聚合——缺一路（含某路失败）整体失败，恰合"报告必须三份齐全"的验收口径
        return Mono.zip(graph, behavior, intel)
                .map(t -> file(gangCase, aggregate(t.getT1(), t.getT2(), t.getT3())));
    }

    // 每一路都一样：发简报 -> 等报告 -> 用编排器的视角盖戳。三路共用这一个方法，视角差异全靠入参
    private Mono<InvestigationReport> run(ChatClient agent, String perspective, String brief) {
        // entity(InvestigationReport.class)：把模型返回的 JSON 直接反序列化成报告契约（结构化输出）
        return Mono.fromCallable(() -> agent.prompt()
                        .user(brief)
                        .call()
                        .entity(InvestigationReport.class))
                .subscribeOn(Schedulers.boundedElastic())
                // 重建覆盖 perspective：不信任 LLM 自填的视角字段，由编排器盖戳，保证与注入的 Agent 一致
                .map(r -> new InvestigationReport(perspective, r.supportsHypothesis(),
                        r.findings(), r.missingEvidence(), r.confidence()));
    }

    /** 会签聚合：allSupport 与分歧清单是给调查员的整理材料，不是结论（ADR-134）。 */
    // 注意这个方法只"读"报告、只"整理"文本——它不调任何 store、不写任何状态：聚合无权改数据
    private JointReport aggregate(InvestigationReport a, InvestigationReport b, InvestigationReport c) {
        List<InvestigationReport> reports = List.of(a, b, c);
        boolean allSupport = reports.stream().allMatch(InvestigationReport::supportsHypothesis);
        List<String> divergences = allSupport ? List.of()
                : reports.stream()
                        .map(r -> r.perspective() + " 视点："
                                + (r.supportsHypothesis() ? "支持假说" : "不支持假说")
                                + "（置信 " + r.confidence() + "）")
                        .toList();
        // 注意：这里没有任何状态写操作、没有投票、没有定罪——只把证据整理成"一致 or 逐条分歧"
        return new JointReport(null, reports, allSupport, divergences);
    }

    /** 报告入链后回填案件号（REPORT_FILED——会签产物可回放）。 */
    // file 才让 JointReport 带上 caseId：aggregate 阶段还不知道案件号，先置 null，落链时补齐
    private JointReport file(GangCase gangCase, JointReport joint) {
        String summary = joint.allSupport() ? "三视角一致支持" : "存在分歧：" + joint.divergences().size() + " 条";
        audit.record(AuditEvent.EventType.INVESTIGATION, gangCase.caseId(),
                new AuditEvent.InvestigationSnapshot("REPORT_FILED", summary, gangCase.memberSubjects()));
        return new JointReport(gangCase.caseId(), joint.reports(), joint.allSupport(), joint.divergences());
    }
}
```

在 `demo/demo06/controller/FraudScanController.java` 做两处增量：**import 区追加** `demo.demo06.service.InvestigationOrchestrator`、`org.springframework.web.bind.annotation.PostMapping`（已有则跳过）；**构造器整方法替换为**（新增注入编排器）：

```java
    private final FraudScanService scanService;
    private final GangCaseStore caseStore;
    // ★ 本步新增：会签编排器——investigate 端点把它请进出口类
    private final InvestigationOrchestrator orchestrator;

    // ★ 本步修改：原为 (FraudScanService, GangCaseStore) 两参——新增编排器依赖
    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore,
                               InvestigationOrchestrator orchestrator) {
        this.scanService = scanService;
        this.caseStore = caseStore;
        this.orchestrator = orchestrator;                    // ★ 本步新增
    }
```

**类尾追加以下完整代码**（放在 `caseDetail` 方法之后、类结束花括号之前）：

```java
    /** 三路会签：三 Agent 并行调查 → 聚合报告（LLM 秒级调用，异步 Mono 出口）。 */
    @PostMapping("/cases/{caseId}/investigate")
    public Mono<InvestigationOrchestrator.JointReport> investigate(@PathVariable String caseId) {
        return orchestrator.investigate(caseId);
    }
```

并在 **import 区追加** `reactor.core.publisher.Mono`（已有则跳过）。

**考考它**：对同一个案件会签两次，看两次的 `divergences` 逻辑自洽吗——**先猜**：`allSupport=true` 时分歧清单该不该为空？看到 `allSupport=true` 的分歧清单必为空、`false` 时必含三行立场 = 聚合逻辑自洽；如果 `allSupport=false` 但 `divergences` 空，就是 `aggregate` 的三元分支写反了。

**✅ 立即验证**（沿用步骤 7 的 7 条边与案件；若中途重启过应用，先重灌 7 条边、再 scan 开案拿到新 caseId。三 Agent 报告内容因模型而异，结构与自洽性必须一致）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4/investigate"
# 预期输出（三视角报告齐全；perspective 由编排器盖戳；allSupport 与 divergences 自洽——
# allSupport=true 时 divergences 必为空，false 时必含三行立场）：
# {"caseId":"GC-3f2a91c4","reports":[{"perspective":"GRAPH","supportsHypothesis":true,"findings":["4 个主体经 DEV-1/DEV-3/DEV-2 桥接成单一分量"],"missingEvidence":[],"confidence":0.85},{"perspective":"BEHAVIOR","supportsHypothesis":true,"findings":["PSEUDO-A 近 1 分钟 2 笔交易、1 台设备"],"missingEvidence":["其余成员无流式事件，窗口特征为空"],"confidence":0.6},{"perspective":"INTEL","supportsHypothesis":false,"findings":["历史案件命中 1 起"],"missingEvidence":["黑名单库未接入，命中为演示数据"],"confidence":0.4}],"allSupport":false,"divergences":["GRAPH 视点：支持假说（置信 0.85）","BEHAVIOR 视点：支持假说（置信 0.6）","INTEL 视点：不支持假说（置信 0.4）"]}

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（会签报告入链 REPORT_FILED，在上一步基础上 +1）：
# {"intact":true,"brokenAtSeq":-1,"size":9}
```

失败排查：响应卡死或超时 → 某一路 `Mono.fromCallable` 漏 `subscribeOn(boundedElastic)`（LLM 阻塞占满 EventLoop）；perspective 出现 LLM 自填值（如"关系图专家"）→ `run` 里的 record 重建覆盖漏写；allSupport=false 但 divergences 为空 → `aggregate` 的三元分支写反。

**一问自查**：为什么 `Mono.zip` 而不是合并后"有几路算几路"？（答：会签要的是**齐套意见**——缺一路就是证据缺口，"三份齐全"是验收口径；`zip` 的"任一失败即整体失败"语义正好对上。）


### 步骤 10：人工定性——CONFIRMED 落链，重复定性被守卫拦下

**步骤进度 · 步骤 10/12**：会签报告备齐了，但它是"材料"不是"结论"。这一步把**定性权交给调查员**——人工写下 CONFIRMED 或 DISMISSED。

**三问**：①它是干什么的——`GangCaseService.decide` 是定性业务的落点：调查员看完会签报告，对 OPEN 案件做 CONFIRMED（定性确认）或 DISMISSED（排除）的人工决定，状态流转 + 决定入链；`FraudScanController` 类尾追加 decision 端点；②为什么此刻需要——会签报告（步骤 9）是定性的输入材料，定性是名单标记（步骤 11）的前置状态（只有 CONFIRMED 案件才能发起名单标记）；③为什么这么写——**定性不进审批闸门**：定性是内部调查结论（ADR-134 定性权在人——人已经在这里了，再让人审批人自己的决定是形式主义）；**名单标记才进闸门**（对外危险动作，步骤 11）。**状态守卫**：非 OPEN 案件拒绝定性（重复定性/对已定性案件翻案都必须显式走 CANCELLED 流程，不许静默覆盖——record 重建让每次状态变更是新事实，守卫让变更路径唯一）；decision 用 switch 白名单穷尽（CONFIRMED/DISMISSED 之外的值显式报错，不静默吞）。

`demo/demo06/service/GangCaseService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

/**
 * 人工定性业务：OPEN 案件的 CONFIRMED/DISMISSED 决定（状态守卫 + 入链；ADR-134 定性权在人）。
 * 为什么定性只在这里、不在别处：它是人拍板的业务落点，状态守卫与入链都收口在 decide 一个方法里，
 * 保证"改状态"与"留痕"永远成对发生。
 */
@Service
public class GangCaseService {

    private final GangCaseStore caseStore;
    private final AuditHashChain audit;

    // 只依赖案件库与审计链：定性不需要 LLM、不需要图——它是纯人工业务
    public GangCaseService(GangCaseStore caseStore, AuditHashChain audit) {
        this.caseStore = caseStore;
        this.audit = audit;
    }

    // 请求体只带三样：决定、调查员、理由——判据（报告）在链上，这里只落"谁拍了什么板"
    /** 定性请求体（decision 只接受 CONFIRMED / DISMISSED——白名单穷尽）。 */
    public record DecisionRequest(String decision, String investigator, String reason) {}

    // 一次 decide = 守卫 + 白名单 + 改状态 + 落链，四步收口在一个方法里，路径唯一
    public GangCase decide(String caseId, DecisionRequest req) {
        GangCase gangCase = caseStore.find(caseId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + caseId));
        // 状态守卫：只有 OPEN 能定性——重复定性/翻案必须显式走 CANCELLED，不许静默覆盖（合规事故）
        if (gangCase.status() != GangCase.CaseStatus.OPEN) {
            throw new IllegalStateException("案件不在 OPEN 状态，当前：" + gangCase.status() + "——翻案走 CANCELLED 流程");
        }
        // switch 白名单穷尽：白名单外的值显式报错，不静默吞（防止误传一个字符串就改了状态）
        GangCase.CaseStatus next = switch (req.decision()) {
            case "CONFIRMED" -> GangCase.CaseStatus.CONFIRMED;
            case "DISMISSED" -> GangCase.CaseStatus.DISMISSED;
            default -> throw new IllegalArgumentException("decision 只接受 CONFIRMED / DISMISSED");
        };
        // 先改状态、再落链——两步成对；任一步抛异常都不会留下"改了状态没留痕"的半成品
        caseStore.updateStatus(caseId, next);
        // 定性理由入链：谁定的、为什么定，全部可回放（监管问询"你凭什么把这人定性了"的答案）
        audit.record(AuditEvent.EventType.INVESTIGATION, caseId,
                new AuditEvent.InvestigationSnapshot("DECISION_" + req.decision(),
                        "调查员=" + req.investigator() + " 理由=" + req.reason(),
                        gangCase.memberSubjects()));
        return caseStore.find(caseId).orElseThrow();
    }
}
```

在 `demo/demo06/controller/FraudScanController.java` 做两处增量：**import 区追加** `demo.demo06.service.GangCaseService`、`org.springframework.web.bind.annotation.RequestBody`（已有则跳过）；**构造器整方法替换为**（新增注入定性业务）：

```java
    private final FraudScanService scanService;
    private final GangCaseStore caseStore;
    private final InvestigationOrchestrator orchestrator;
    // ★ 本步新增：定性业务——人工决定从它这里进
    private final GangCaseService caseService;

    // ★ 本步修改：原为 (FraudScanService, GangCaseStore, InvestigationOrchestrator) 三参——新增定性业务
    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore,
                               InvestigationOrchestrator orchestrator, GangCaseService caseService) {
        this.scanService = scanService;
        this.caseStore = caseStore;
        this.orchestrator = orchestrator;
        this.caseService = caseService;          // ★ 本步新增
    }
```

**类尾追加以下完整代码**（放在 `investigate` 方法之后、类结束花括号之前）：

```java
    /** 调查员定性：CONFIRMED / DISMISSED（人工决定，同步内存操作直调）。 */
    @PostMapping("/cases/{caseId}/decision")
    public GangCase decide(@PathVariable String caseId, @RequestBody GangCaseService.DecisionRequest req) {
        return caseService.decide(caseId, req);
    }
```

**考考它**：故意对同一个案件**定性两次**——第二次会悄无声息地覆盖第一次吗？**先猜它回什么**。看到第二次返回 **500**、控制台日志里有守卫文案 = 状态守卫生效、翻不了案；如果第二次返回 200，说明守卫漏写了（翻案无痕是合规事故）。

**✅ 立即验证**（沿用步骤 9 的案件；定性决定与理由可自定义）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4/decision" -H "Content-Type: application/json" \
  -d '{"decision":"CONFIRMED","investigator":"wang-diaocha","reason":"三视角报告两支持一存疑，图谱证据充分"}'
# 预期输出（案件状态流转为 CONFIRMED，其余字段不变）：
# {"caseId":"GC-3f2a91c4","memberSubjects":["SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"subgraphSummary":"nodes=7,edges=7","hypothesis":{"plausible":true,"gangType":"设备农场","evidence":["SUBJECT:PSEUDO-A -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-3","SUBJECT:PSEUDO-C -USES_DEVICE-> DEVICE:DEV-3"],"missingEvidence":[],"confidence":0.8},"status":"CONFIRMED","openedAt":"2026-09-06T10:12:00Z"}

# 状态守卫：对已定性案件重复定性 → 显式拒绝（HTTP 500 + 守卫文案进应用控制台日志——grep 出口核对）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4/decision" \
  -H "Content-Type: application/json" \
  -d '{"decision":"DISMISSED","investigator":"wang-diaocha","reason":"试图翻案"}'
# 预期输出：500
# 应用控制台日志应出现（grep 出口②）：
# IllegalStateException: 案件不在 OPEN 状态，当前：CONFIRMED——翻案走 CANCELLED 流程

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（定性入链 DECISION_CONFIRMED，在上一步基础上 +1；重复定性被守卫拦截未入链）：
# {"intact":true,"brokenAtSeq":-1,"size":10}
```

失败排查：重复定性返回 200 → 状态守卫漏写（非 OPEN 直接放行——翻案无痕是合规事故）；400 → decision 拼写不在白名单（switch default 生效，属预期行为）。

**一问自查**：为什么定性**不**走审批闸门，名单标记**必须**走？（答：定性是内部调查结论，人看报告自己拍板即可；名单标记是影响一群人信贷准入的对外危险动作——危险动作要第二个人点头，这是 ADR-134 与 ADR-135 的分界。）


### 步骤 11：名单标记过闸门——挂起 → 批准 → 放行三段式

**步骤进度 · 步骤 11/12**：定性 CONFIRMED 了，最后一步——**把成员拉进黑名单**。这是全链风险最高的动作，所以它必须过闸门。

**三问**：①它们是干什么的——`GangDesignationTools` 是危险动作的**工具化**：真正执行（`GANG_DESIGNATED` 入链 + 案件转 DESIGNATED）只发生在审批通过后的闸门放行轮；`HumanApprovalToolManager.DANGEROUS_TOOLS` 追加工具名——**一行增量复用 v3 全套闸门**（挂起/维持/放行/封死/过期五路分流原样生效）；provider Bean 追加进 `InvestigationAgentConfig`；`GangDesignationService` 是名单标记的对话业务（05 篇同款 `clone()` 现取现建客户端 + 03 篇同款挂起异常转审批响应）；`FraudScanController` 类尾追加 designation 端点；②为什么此刻需要——定性 CONFIRMED 之后，"把成员拉进黑名单"是全链风险最高的动作（影响这批人后续一切信贷准入），必须有第二个人说"同意"才生效——这就是 ADR-101 的 HITL 红线在团伙场景的延伸；③为什么这么写——**闸门不认识团伙案件，它只认 applicationId 键**：`submit_gang_designation` 的入参把案件编号放进 `applicationId` 字段位（闸门解析 `FinalDecisionArgs` 时按名取键），审批单就挂在 `GC-xxx` 名下——回放键统一，`/demo06/audit/replay/GC-xxx` 一键串起 TOOL_CALLED（挂起）→ APPROVAL_DECIDED（批准）→ GANG_DESIGNATED（执行）三段全链。工具方法体是**放行轮才执行的真业务**（挂起轮根本到不了方法体——闸门在工具执行前抛异常）；标注成员数而非全名单回显（返回给 LLM 的是确认回执，不是名单本体）。

`demo/demo06/tool/GangDesignationTools.java`：

```java
package demo.demo06.tool;

import tools.jackson.databind.ObjectMapper;

import demo.demo06.service.AuditEvent;
import demo.demo06.service.AuditHashChain;
import demo.demo06.service.GangCase;
import demo.demo06.service.GangCaseStore;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * 团伙名单标记：危险动作工具化——真正执行发生在审批通过后（复用 v3 闸门）。
 * 闸门按入参 JSON 的 applicationId 字段查审批状态：案件编号占据该键位，审批单挂 GC-xxx 名下。
 */
@Component
public class GangDesignationTools {

    // 只回"几人了、什么状态"，不回整份名单——给 LLM 的是确认回执，不是名单本体
    /** 执行回执（返回给 LLM 的确认信息——成员数而非名单本体）。 */
    public record DesignationResult(String caseId, String status, int memberCount) {}

    private final GangCaseStore caseStore;
    private final AuditHashChain audit;
    private final ObjectMapper objectMapper;   // 回执序列化用——工具返回值是线格式，禁止手写 JSON

    public GangDesignationTools(GangCaseStore caseStore, AuditHashChain audit, ObjectMapper objectMapper) {
        this.caseStore = caseStore;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    // 方法体是"放行轮"才执行的真业务——挂起轮根本到不了这里（闸门在工具执行前就抛 ApprovalPendingException）
    @Tool(name = "submit_gang_designation",
          description = "将确认的团伙成员加入反欺诈名单（危险操作：需人工审批通过后才会真正执行）。")
    public String submitGangDesignation(
            // 入参键名 applicationId 是"闸门的通用键位"——这里装的是案件编号，闸门按名取键查审批状态
            @ToolParam(description = "审批定位键：团伙案件编号（GC- 开头），审批单挂在该编号名下") String applicationId,
            @ToolParam(description = "成员假名标识清单，逗号分隔") String memberSubjects,
            @ToolParam(description = "定性理由摘要") String reason) {
        GangCase gangCase = caseStore.find(applicationId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + applicationId));
        // 二次守卫：即便闸门放行，也再确认案件确已定性 CONFIRMED——防止对未定性案件误标
        if (gangCase.status() != GangCase.CaseStatus.CONFIRMED) {
            throw new IllegalStateException("案件不在 CONFIRMED 状态，禁止名单标记，当前：" + gangCase.status());
        }
        // 逗号分隔字符串 → 假名清单；顺带 trim 掉空格，避免"PSEUDO-A, PSEUDO-B"里带前导空格
        List<String> members = Arrays.stream(memberSubjects.split(",")).map(String::trim).toList();
        caseStore.updateStatus(applicationId, GangCase.CaseStatus.DESIGNATED);
        audit.record(AuditEvent.EventType.GANG_DESIGNATED, applicationId,
                new AuditEvent.GangDesignationSnapshot(applicationId, members, reason));
        return writeJson(new DesignationResult(applicationId, "DESIGNATED", members.size()));
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("名单回执序列化失败", e);
        }
    }
}
```

在 `demo/demo06/tool/HumanApprovalToolManager.java` 做**一处增量**（危险工具清单追加——只改字段声明行，其余逐字不动）：

```java
    /** 危险工具清单：命中即进审批分流（新增危险工具只改这里）。★ 本步新增 submit_gang_designation。 */
    private static final Set<String> DANGEROUS_TOOLS =
            Set.of("submit_final_decision", "submit_gang_designation");   // ★ 本步新增：append 第二个名字
```

在 `demo/demo06/config/InvestigationAgentConfig.java` 做两处增量：**import 区追加** `demo.demo06.tool.GangDesignationTools`；**类尾追加以下完整代码**（放在 `fraudIntelAgent` Bean 方法之后、类结束花括号之前）：

```java
    /** 名单标记工具暴露（★ 本步新增：危险工具的 provider——挂给名单标记对话客户端）。 */
    @Bean
    public MethodToolCallbackProvider gangDesignationToolsProvider(GangDesignationTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
```

`demo/demo06/service/GangDesignationService.java`（单实现直接写类，不建接口；05 篇 clone 同款 + 03 篇挂起转换同款）：

```java
package demo.demo06.service;

import demo.demo06.tool.ApprovalPendingException;
import demo.demo06.tool.GangDesignationTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 名单标记对话业务：调查员指令 → 名单标记 Agent（挂 submit_gang_designation，经审批闸门）。
 * clone() 现取现建（05 篇同款：不新增容器 Bean）；挂起异常转 PENDING_APPROVAL 响应（03 篇同款）。
 * 为什么 clone 而不是 build：要从自动配置的 Builder 派生一份"只多一个工具面"的副本，
 * 保留它已有的模型/观测默认配置，又不污染原 Builder（原 Builder 还要给别的对话用）。
 */
@Service
public class GangDesignationService {

    // 一个响应壳承载两态：RESPONSE（真跑完，content 有值）或 PENDING_APPROVAL（被闸门拦下，带审批单号）
    /** 名单标记响应：挂起时 status=PENDING_APPROVAL 且带 approvalId，content 为 null。 */
    public record DesignationReply(String status, String approvalId, String content) {}

    private final ChatClient chatClient;   // 挂名单工具 + 审批闸门的对话客户端（clone 现取现建）

    public GangDesignationService(ChatClient.Builder chatClientBuilder,
                                  @Qualifier("gangDesignationToolsProvider")
                                  MethodToolCallbackProvider gangDesignationToolsProvider) {
        // clone() 而非 build()：从自动配置的 Builder 派生一份带默认人设与工具面的副本，不污染原 Builder
        this.chatClient = chatClientBuilder.clone()
                .defaultSystem("""
                        你是反欺诈名单执行助手。调查员给出指令后，必须调用 submit_gang_designation 工具提交名单标记，
                        禁止口头宣称已提交。工具入参：applicationId 用指令中的团伙案件编号（GC- 开头），
                        memberSubjects 用案件成员假名清单（逗号分隔），reason 摘要定性理由。
                        该工具受人工审批闸门管控：被挂起或被否决都是正常流程结果，如实转述，不要重复提交。
                        """)
                .defaultTools(gangDesignationToolsProvider)
                .build();
    }

    /** 名单标记：闸门抛出的挂起异常转为审批响应（ADR-108）；阻塞调用桥接 boundedElastic。 */
    // 两态合一：这一轮要么真执行完（RESPONSE），要么被闸门拦下等审批（PENDING_APPROVAL）——
    // 调用方靠 status 字段分流，不必自己 catch 异常
    // caseId 拼进 user 消息；真正的 applicationId 键位由 LLM 按 System Prompt 从案件号填进工具入参
    public Mono<DesignationReply> designate(String caseId, String instruction) {
        return Mono.fromCallable(() -> {
                    String content = chatClient.prompt()
                            .user("团伙案件：" + caseId + "\n调查员指令：" + instruction)
                            .call()
                            .content();
                    return new DesignationReply("RESPONSE", null, content);
                })
                // 挂起不是错误，是审批流的正常一站：把异常翻译成"待审批"的响应体（03 篇同款）
                .onErrorResume(ApprovalPendingException.class,
                        e -> Mono.just(new DesignationReply("PENDING_APPROVAL", e.getApprovalId(), null)))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

在 `demo/demo06/controller/FraudScanController.java` 做两处增量：**import 区追加** `demo.demo06.service.GangDesignationService`；**构造器整方法替换为**（新增注入名单标记业务）：

```java
    private final FraudScanService scanService;
    private final GangCaseStore caseStore;
    private final InvestigationOrchestrator orchestrator;
    private final GangCaseService caseService;
    // ★ 本步新增：名单标记业务——挂审批闸门的对话客户端封装
    private final GangDesignationService designationService;

    // ★ 本步修改：原为四参构造器——新增名单标记业务
    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore,
                               InvestigationOrchestrator orchestrator, GangCaseService caseService,
                               GangDesignationService designationService) {
        this.scanService = scanService;
        this.caseStore = caseStore;
        this.orchestrator = orchestrator;
        this.caseService = caseService;
        this.designationService = designationService;      // ★ 本步新增
    }
```

**类尾追加以下完整代码**（放在 `decide` 方法之后、类结束花括号之前）：

```java
    /** 名单标记：CONFIRMED 案件发起，经审批闸门（挂起 → 审批员决定 → 放行三段式）。 */
    @PostMapping("/cases/{caseId}/designation")
    public Mono<GangDesignationService.DesignationReply> designate(@PathVariable String caseId,
                                                                   @RequestBody DesignationRequest req) {
        return designationService.designate(caseId, req.instruction());
    }

    /** 名单标记请求体。 */
    public record DesignationRequest(String instruction) {}
```

**考考它**：连发两次同一条名单标记指令——第一次和第二次的结果会一样吗？**先猜**：第一次该"卡住"，第二次该"过"。看到第一次 `PENDING_APPROVAL` + 审批单号、审批员批完后第二次变成 `DESIGNATED` = 三段式成立；如果**第一次就直接 `RESPONSE` 且案件已 DESIGNATED**，说明 `DANGEROUS_TOOLS` 追加行漏写——工具绕过了闸门、静默执行了。

**✅ 立即验证**（沿用步骤 10 的 CONFIRMED 案件；三段式：挂起 → 批准 → 放行。LLM 转述文案因模型而异）：

```bash
# ① 第一次发起：闸门挂起（TOOL_CALLED 入链），返回审批单号
curl -s -X POST "http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4/designation" -H "Content-Type: application/json" \
  -d '{"instruction":"将该团伙成员加入反欺诈名单，理由：设备农场定性成立"}'
# 预期输出（挂起，尚未执行；approvalId 以实际返回为准）：
# {"status":"PENDING_APPROVAL","approvalId":"<id-1>","content":null}

# ② 审批员视角：待办列表出现该单（03 篇工作台出口，名单单与终审单同列）
curl -s http://localhost:8081/demo06/approvals | grep -c GC-3f2a91c4
# 预期输出：1

# ③ 审批员批准
curl -s -X POST "http://localhost:8081/demo06/approvals/<id-1>/decide" -H "Content-Type: application/json" \
  -d '{"decision":"APPROVE","approver":"li-shenpi","remark":"定性材料齐全，同意列入名单"}'
# 预期输出：单据回显 status=APPROVED，approver=li-shenpi、remark、decidedAt 均已回填

# ④ 第二次发起：闸门放行，工具真执行（GANG_DESIGNATED 入链 + 案件转 DESIGNATED）
curl -s -X POST "http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4/designation" -H "Content-Type: application/json" \
  -d '{"instruction":"审批已通过，执行名单标记"}'
# 预期输出（工具回执经 LLM 转述，出现 DESIGNATED 与成员数 4）：
# {"status":"RESPONSE","approvalId":null,"content":"名单标记已执行：案件 GC-3f2a91c4 状态 DESIGNATED，成员 4 人已加入反欺诈名单。"}

curl -s http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4 | grep -o '"status":"[A-Z]*"'
# 预期输出：唯一的 "status":"DESIGNATED"（hypothesis 内的 plausible 是布尔不在本 grep 内）

# ⑤ 全链事件回放：一个案件号串起挂起 → 批准 → 执行（+开案/会签/定性）
curl -s "http://localhost:8081/demo06/audit/replay/GC-3f2a91c4" | grep -o 'CASE_OPENED\|REPORT_FILED\|DECISION_CONFIRMED\|TOOL_CALLED\|APPROVAL_DECIDED\|GANG_DESIGNATED' | sort | uniq -c
# 预期输出（6 类事件各 1 条；顺序在 replay 里按 seq 排列）：
#   1 APPROVAL_DECIDED
#   1 CASE_OPENED
#   1 DECISION_CONFIRMED
#   1 GANG_DESIGNATED
#   1 REPORT_FILED
#   1 TOOL_CALLED
```

失败排查：①直接返回 RESPONSE 且案件已 DESIGNATED → `DANGEROUS_TOOLS` 追加行漏写（工具绕过闸门静默执行——回查本步字段声明行）；②待办列表 grep 为 0 → 挂起轮 LLM 没发起工具调用（重发一次，System Prompt 已强制调工具）；④仍 PENDING_APPROVAL → 审批单号拼错或 decide 的 decision 不是 APPROVE。

**一问自查**：闸门"不认识团伙案件"，那它凭什么知道该不该放行？（答：闸门只认入参里的 `applicationId` 键位——工具把案件编号放进这个键位，审批单就挂在 `GC-xxx` 名下；键名统一，闸门不必懂业务。）


### 步骤 12：端到端剧本——一条命令串起 13 个事件

**步骤进度 · 步骤 12/12**：十一个能力各自验证过了，但"图 → 预筛 → 归因 → 开案 → 会签 → 定性 → 名单"要作为**一条链**立住。最后做一件事——把散在十一步里的能力串成一个可复跑的剧本。

**为什么这么收口**：学习态不引入测试框架（验证一律走接口三出口：curl / grep 日志 / 指标），用一个**端到端剧本 + 一份人工核对清单**证明"它一直可以是好的"。这条剧本从空链起步，一条命令接一条命令地把 13 个事件叠出来——任何一处装配断裂都会在末尾的 `verify` 上爆掉。

① **端到端剧本**（重启应用，空链起步；LLM 归因成立分叉为主线，事件总数 13）：

```bash
# ① 灌演示拓扑 7 条边（步骤 5 同款循环）
for e in \
  'SUBJECT:PSEUDO-A:DEVICE:DEV-1' 'SUBJECT:PSEUDO-B:DEVICE:DEV-1' \
  'SUBJECT:PSEUDO-B:DEVICE:DEV-3' 'SUBJECT:PSEUDO-C:DEVICE:DEV-3' \
  'SUBJECT:PSEUDO-C:DEVICE:DEV-2' 'SUBJECT:PSEUDO-D:DEVICE:DEV-2' \
  'SUBJECT:PSEUDO-E:DEVICE:DEV-9'; do
  IFS=':' read -r st si dt di <<< "$e"
  curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/graph/edges" -H "Content-Type: application/json" \
    -d "{\"srcType\":\"$st\",\"srcId\":\"$si\",\"dstType\":\"$dt\",\"dstId\":\"$di\",\"relType\":\"USES_DEVICE\",\"sourceEventId\":\"SEED\"}"
done
# size 累计：7

# ② 扫描开案（size +1 = 8），取 caseId
CASE=$(curl -s -X POST "http://localhost:8081/demo06/fraud/scan" | grep -o '"caseId":"GC-[a-f0-9]*"' | head -1 | cut -d'"' -f4)
echo "caseId=$CASE"

# ③ 三路会签（size +1 = 9）
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/cases/$CASE/investigate"

# ④ 调查员定性 CONFIRMED（size +1 = 10）
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/cases/$CASE/decision" -H "Content-Type: application/json" \
  -d '{"decision":"CONFIRMED","investigator":"wang-diaocha","reason":"端到端剧本定性"}'

# ⑤ 名单标记挂起（size +1 = 11）
APPROVAL=$(curl -s -X POST "http://localhost:8081/demo06/fraud/cases/$CASE/designation" -H "Content-Type: application/json" \
  -d '{"instruction":"执行名单标记"}' | grep -o '"approvalId":"[^"]*"' | cut -d'"' -f4)
echo "approvalId=$APPROVAL"

# ⑥ 审批员批准（size +1 = 12）
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/approvals/$APPROVAL/decide" -H "Content-Type: application/json" \
  -d '{"decision":"APPROVE","approver":"li-shenpi","remark":"同意"}'

# ⑦ 放行执行（size +1 = 13）
curl -s -X POST "http://localhost:8081/demo06/fraud/cases/$CASE/designation" -H "Content-Type: application/json" \
  -d '{"instruction":"审批已通过，执行名单标记"}' | grep -o DESIGNATED | head -1
# 预期输出：DESIGNATED

# ⑧ 终验：整链完整 + 案件全事件可回放
curl -s http://localhost:8081/demo06/audit/verify
# 预期输出：
# {"intact":true,"brokenAtSeq":-1,"size":13}

curl -s "http://localhost:8081/demo06/audit/replay/$CASE" | grep -c INVESTIGATION
# 预期输出：3（CASE_OPENED + REPORT_FILED + DECISION_CONFIRMED）

# 归因不成立分叉预案（scan 返回 archived:1 时）：补强拓扑证据后重扫——同设备共享密度不足以支撑假说时，补灌两主体共设备边再扫
# curl -s -o /dev/null -X POST "http://localhost:8081/demo06/fraud/graph/edges" -H "Content-Type: application/json" \
#   -d '{"srcType":"SUBJECT","srcId":"PSEUDO-A","dstType":"ACCOUNT","dstId":"ACC-9","relType":"OWNS_ACCOUNT","sourceEventId":"SEED"}'
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 全部端点带 `/demo06/fraud` 前缀；两个 Controller 都是薄壳（只参数接收与转发，零业务逻辑）
- [ ] 代码零手写 JSON 字符串（审计负载/工具返回/案件契约全 record + Jackson；curl 命令里的 JSON 字面量不受限）
- [ ] 三个调查工具类全部只读（无 INSERT/UPDATE 类 SQL、无 store 写方法调用；`expand_subgraph`/`query_behavior_features`/`search_intel` 均只调 service 只读方法）
- [ ] 每个 Agent 只挂自己的 provider（`InvestigationAgentConfig` 三个 Bean 各一个 provider；统一走 `defaultTools` 传 provider——`defaultToolCallbacks` 已废弃）
- [ ] 容器内 ChatClient Bean 共 4 个（03 篇终审 + 本篇三个调查），注入处一律 @Qualifier；名单标记客户端 clone() 现取现建（05 篇同款）
- [ ] `EventType` 只新增不改名（14 值 = 11 旧 + 3 新；历史记录反序列化兼容）
- [ ] 会签聚合无投票定罪路径（`aggregate` 只产出 allSupport/divergences，无任何状态写操作）
- [ ] 名单标记的唯一执行路径经过审批闸门（直接调 `GangDesignationTools` 的非闸门入口不存在——工具只被闸门放行轮执行）
- [ ] 全篇无 ThreadLocal、无 EventLoop block（LLM 调用全部 `Mono.fromCallable + boundedElastic`；图/案件内存操作同步直调）

**考考它**：把上面 ①-⑦ 连跑一轮，最后盯 `⑧` 那两行——`size=13` 且 `replay` 命中 3 吗？**先猜**哪一步最容易漏（提示：最容易被"顺手跳过"的是 ③ 会签）。两行都对 = 全链路贯通；`size` 停在 11 = 第二次 designation 没放行；`replay` 命中 2 = 会签或定性漏发。

**✅ 立即验证**：上面的端到端剧本即本步验证（⑧ 输出 13 + replay 命中 3 = 全链路贯通）。

失败排查：size 停在 11 → 第二次 designation 未放行（审批单未 APPROVE 或 approvalId 拼错）；replay 命中 2 → 会签或定性漏发（③/④ 重跑，案件号是逐字匹配的回放键）。

**一问自查**：这条剧本里哪一段是"只有 v10 在、前面几版都没有"的证明？（答：`GRAPH_EDGE_APPENDED` / `INVESTIGATION` / `GANG_DESIGNATED` 三类新事件、以及会签与名单标记两段——它们在 v9 及之前一行都没有。）


## 4. 生产态升级（学习态不落地的部分，全部标注「需在 pom.xml 中添加依赖」）

### 4.1 图存储：内存邻接表 → JDBC 邻接表 + 递归 CTE → Neo4j

依赖（**需在 pom.xml 中添加依赖**；本机 Maven 仓库未下载 h2 运行时之外的新组件，引入前自行实证版本）：

```xml
<!-- 邻接表起步（ADR-133：十万级实体 SQL 足够且可审计） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
    <groupId>com.h2database</groupId>
    <artifactId>h2</artifactId>
    <scope>runtime</scope>
</dependency>
<!-- 概念坐标：Neo4j 官方 Java 驱动（亿级边 + 高频多跳时才引入；本机仓库未下载，未实证）
<dependency>
    <groupId>org.neo4j.driver</groupId>
    <artifactId>neo4j-java-driver</artifactId>
    <version>5.28.0</version>
</dependency>
-->
```

`graph_edge` DDL 与递归 CTE（从种子主体出发的三跳关联，H2 PostgreSQL 模式支持 `WITH RECURSIVE`；**概念 SQL，落地时按所选库实测**）：

```sql
-- 实体关系表（邻接表；实体标识一律用 v6 脱敏后的假名，还原走 PseudonymVault 授权）
CREATE TABLE IF NOT EXISTS graph_edge (
    id          BIGINT PRIMARY KEY AUTO_INCREMENT,
    src_type    VARCHAR(16) NOT NULL,     -- SUBJECT / DEVICE / ACCOUNT
    src_id      VARCHAR(64) NOT NULL,
    dst_type    VARCHAR(16) NOT NULL,
    dst_id      VARCHAR(64) NOT NULL,
    rel_type    VARCHAR(32) NOT NULL,     -- USES_DEVICE / OWNS_ACCOUNT / TRANSFERS_TO / SHARES_CONTACT
    weight      DOUBLE      NOT NULL DEFAULT 1.0,
    occurred_at TIMESTAMP   NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_edge_src ON graph_edge(src_type, src_id);
CREATE INDEX IF NOT EXISTS idx_edge_dst ON graph_edge(dst_type, dst_id);
```

```sql
-- 递归 CTE：从种子主体出发的三跳关联子图（与步骤 4 BFS 的 lvl < 3 语义对齐）
WITH RECURSIVE expand(lvl, node_type, node_id) AS (
    SELECT 0, 'SUBJECT', :seedSubject
    UNION ALL
    SELECT e.lvl + 1, re.dst_type, re.dst_id
    FROM expand e
    JOIN graph_edge re
      ON re.src_type = e.node_type AND re.src_id = e.node_id
    WHERE e.lvl < 3
)
SELECT DISTINCT node_type, node_id FROM expand;
```

Cypher 查询示例（**概念代码**，图版落地时参考）：

```cypher
// 概念代码：两跳设备关联（Neo4j Cypher，本项目未落地）
MATCH (s1:Subject)-[:USES]->(d:Device)<-[:USES]-(s2:Subject)
WHERE s1 <> s2 AND d.riskLevel = "HIGH"
RETURN s1, s2, count(d) AS sharedDevices ORDER BY sharedDevices DESC
```

改造点：`GraphStore` 增加 `JdbcTemplate` 依赖，`append` 换 INSERT + 入链不变、`adjacent` 换双向索引查询、`all` 换全表读；`GraphQueryService`/`CommunityDetector` **零改动**——它们只依赖 `GraphStore` 的方法签名，这正是"图存哪"被隔离在 GraphStore 单点内的红利（§2.1 的承诺在这里兑现）。GDS 级社区检测（Louvain/Label Propagation）作为 Neo4j 迁移后的算法升级方向。

### 4.2 其余生产项

| 项 | 学习态形态 | 生产态改造 |
|----|-----------|-----------|
| 情报检索 | `IntelInvestigationTools` 演示桩 | 接黑名单库/历史案件库检索服务（record 契约不变，替换方法体） |
| 案件库 | `GangCaseStore` 内存 Map | JDBC 落库（与卡片注册表同款依赖），定性/名单动作加乐观锁 |
| 扫描触发 | 手动 `POST /demo06/fraud/scan` | 定时批扫（图边写入触发增量分量重算）+ 命中告警 |
| 闸门审批 | 内存审批单（03 篇学习态） | JDBC 审批单 + 超时工单系统联动（03 篇已给蓝图） |
| 边写入入口 | 演示插边端点 | 关闭 `/demo06/fraud/graph/edges`，由申请/交易管线在业务事件点调用 `append`（限内网） |


## 5. 验收对照

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 团伙召回 | 注入 20 个已知团伙样本（同设备/资金闭环），统计预筛 + 归因召回 ≥ 18 |
| 2 | 会签完整性 | 每个候选团伙 100% 三视角报告齐全；分歧清单呈现给调查员（步骤 9 验证） |
| 3 | 定性强制 | 名单标记 100% 经人工定性 + 审批闸门；无自动定罪路径（步骤 10/11 验证） |
| 4 | 工具最小权限 | 调查工具全部只读；三 Agent 工具面互不越界（步骤 8 人工核对项） |
| 5 | 审计闭环 | 会签报告/定性决定/名单标记/边写入 100% 入链；图边来源可回溯（步骤 3/12 验证） |
| 6 | 图数据合规 | 图实体全假名；还原仅授权角色且留痕（v6 复用） |

> 与步骤验证的映射：验收 1=步骤 5 材料 + 步骤 6 断言的样本扩展（20 团伙）、验收 2=步骤 9、验收 3=步骤 10/11、验收 4=步骤 8 清单、验收 5=步骤 3 + 步骤 12 终验、验收 6=步骤 3 假名口径（还原留痕复用 06 篇材料）。本表不重复材料。


## 6. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-133 | 图存储用邻接表起步（学习态内存 → 生产 JDBC/递归 CTE），Neo4j 为规模化演进 | 十万级实体 SQL 足够且可审计；新组件引入要走行内流程，规模没到不预付复杂度 |
| ADR-134 | 团伙定性必须三 Agent 会签 + 人工，禁止自动定罪；会签聚合不投票 | 多数投票会被同源数据污染欺骗（ADR-116 同理）；定罪动作不可逆，定性权必须在人 |
| ADR-135 | 调查类工具最小权限（全部只读），写动作统一走危险工具审批 | 调查 Agent 被注入利用时的爆炸半径最小化；工具面即权限面（每 Agent 只挂自己的 provider） |
| ADR-136 | 图数据全假名 + 边来源入链 | 图是 PII 密集区（设备/联系人/资金），假名是 v6 分级的延续；图污染必须可追溯 |

「这几条 ADR 的正文取舍点分别在 §2.1（ADR-133）、§2.3/§2.4（ADR-134/135）、步骤 3（ADR-136），本表只留结论——完整总账见 [12-ADR架构决策记录.md](12-ADR架构决策记录.md)。」

**一问自查**：ADR-135 的"工具面即权限面"在代码里的落点是哪一行？（答：`InvestigationAgentConfig` 里每个 Agent 的 `defaultTools(provider)`——只挂自己那一个 provider。）


## 7. v10 的痛点

十个迭代走完，36 条 ADR 散落在各篇的"本迭代 ADR"小节里——架构师复盘、新人接手、监管问询"你们为什么这么设计"时，需要一本**决策总账**：每条决策的上下文、备选方案、取舍理由、回滚方式。→ [12-ADR架构决策记录.md](12-ADR架构决策记录.md)


## 8. 合上书之前

**一句话带走**：**会签只整理证据，定性只在人；名单是危险动作，一律过闸门。** 前十个版本让系统学会了"看一份材料"，这一版让它学会了"看一群人"——但看懂了人群，也把"定罪"这把刀递到人手里，而不是交给算法。

**全篇速览**（扫一眼带走五件事）：

| 概念 | 一句话 |
|------|--------|
| 关系图 | 邻接表起步（内存 → JDBC → Neo4j 演进）；边的语义比点的数量重要，写边即入链 |
| 团伙识别 | 统计预筛（连通分量+密度）→ LLM 归因（GangHypothesis）——快慢双通道的图版 |
| 多 Agent | 三视角独立 ChatClient + 只读工具 + Mono.zip 会签；会签不投票，聚合只呈现 |
| HITL 升级 | 定性权在人（人工端点）；名单标记工具化进 DANGEROUS_TOOLS，复用 v3 闸门三段式 |
| 合规延续 | 图全假名、边来源入链、案件全事件可回放（v4/v6 能力复用，回放键统一 GC-xxx） |

**合上书自测**（答不上就回看对应步骤）：

1. 为什么统计预筛（快）和 LLM 归因（慢）要分两层？各自失败模式是什么？（回看 §2.2 + 步骤 5 的一问自查）
2. "会签不投票"的理由是什么？三个视角一致为什么**不**能当成定罪依据？（回看 §2.3 + 步骤 9 的聚合逻辑）
3. 定性（人工端点）和名单标记（过审批闸门）为什么要拆成两条路？（回看步骤 10 的一问自查）
4. 三个调查 Agent 各自能碰到哪些数据、碰不到哪些？这个边界由代码里哪一行决定？（回看步骤 8：每个 Agent 只挂自己的 `defaultTools(provider)`）
5. `Mono.zip` 在这里要的是"有几路算几路"还是"三份齐全"？为什么？（回看步骤 9 的一问自查）

**下一钩子**：36 条 ADR 散在各篇的"本迭代 ADR"小节里——架构师复盘、新人接手、监管问询"你们为什么这么设计"时，得一本总账把它们串起来：每条决策的上下文、备选方案、取舍理由、回滚方式（[12-ADR架构决策记录.md](12-ADR架构决策记录.md)）。


## 变更史

- 2026-10-03：按现行规则体系整改——入口顺链重排为 12 步（扫描入口骨架先行 → 审计事件 → 图 → 子图 → 预筛 → 归因 → 开案 → 三 Agent 装配 → 会签 → 定性 → 名单 → 端到端剧本），补 `★ 本步` 改动点标注、注释密度提至 ≥25%、补 §1.2 开工推演与 §1.4 三图、四大节末核对表清零改一问自查、API 首现处挂规格表、篇末补近因收束三件套。
