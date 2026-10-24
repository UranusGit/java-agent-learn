# NIST AI RMF 框架企业落地指南

「本文是对 [教程 15-架构师进阶/17-Agent治理与合规框架] 的治理纵深下钻——框架篇讲治理要做什么，本文讲 NIST AI RMF 怎么在企业里落地」

> 本文是治理合规系列的开篇，系统讲解美国国家标准与技术研究院（NIST）发布的 AI 风险管理框架（AI Risk Management Framework，AI RMF 1.0）如何在企业 Java Agent 项目中落地。除了讲清四大职能，本文还给出每个职能的**可勾选证据**、与中国/欧盟监管的**映射表**，以及小团队的**最小落地集**——让框架从"读过了"变成"审计时拿得出"。

> 技术栈：Spring Boot 4.1 + Spring AI 2.0.0 + WebFlux + Java 21


## 一、为什么选择 NIST AI RMF

### 1.1 框架定位

NIST AI RMF 1.0 于 2023 年 1 月正式发布，是一份**自愿性、非强制性**的 AI 风险管理参考框架。它在国际层面被广泛引用，原因有三：

- **技术中立**：不绑定具体模型或算法，对规则引擎、传统 ML、大语言模型（LLM）Agent 同样适用。
- **治理导向**：它谈的不是"怎么训练模型"，而是"怎么让组织对 AI 系统负责"。
- **可映射**：欧盟《AI 法案》、ISO/IEC 42001、新加坡 Model AI Governance Framework 都能与 AI RMF 做交叉映射，对企业做多地区合规极有价值。

对于 Java Agent 项目而言，AI RMF 给出了一组通用词汇，让架构师、安全团队、法务、产品经理在同一个语义层面上沟通风险——这比每场会议重新发明术语要高效得多。

### 1.2 与本系列其他文档的关系

本文聚焦框架总览与落地流程；具体的透明度工具（Model Card / Data Card）见 `01-模型卡片与数据卡片.md`；隐私合规与偏见检测见 `02-数据隐私与偏见检测.md`。三篇构成治理合规的"骨架—证件—体检"三件套。


## 二、AI RMF 核心结构

AI RMF 由两部分组成：**基础（Foundations）**解释风险概念与可信特征；**框架（Framework）**给出四个执行职能（Functions）。

### 2.1 可信 AI 的七大特征

```mermaid
mindmap
  root((可信 AI))
    安全可靠
      鲁棒性
      失败安全
    可解释
      决策可追溯
      输出可解读
    隐私增强
      数据最小化
      差分隐私
    公平管理偏见
      群体公平
      个体公平
    可治理可审计
      角色职责
      日志留痕
    有效可靠
      任务达标
      一致性
    负责任透明
      文档公开
      用户告知
```

这七个特征不是互相独立的列别，而是会相互拉扯：增加可解释性可能降低预测精度；强化隐私可能限制训练数据规模。架构师的工作不是"全部拉满"，而是在业务约束下做**显式的权衡记录**。

### 2.2 四大核心职能（GOVERN, MAP, MEASURE, MANAGE）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    G[GOVERN 治理] -->|"规则先行"| M[MAP 识别]
    M -->|"场景已识别"| ME[MEASURE 度量]
    ME -->|"风险已量化"| MA[MANAGE 管理]
    MA -.反馈.-> G
    MA -.反馈.-> M

    style G fill:#e8f0fe,stroke:#1a73e8
    style M fill:#e6f4ea,stroke:#34a853
    style ME fill:#fef7e0,stroke:#f9ab00
    style MA fill:#fce8e6,stroke:#ea4335
```

| 职能 | 一句话定位 | 典型产出 |
|------|-----------|----------|
| **GOVERN** | 谁对什么负责，规则怎么定 | AI 治理章程、角色矩阵、策略文档 |
| **MAP** | 这个 AI 系统在什么场景、给谁用、可能出什么问题 | 上下文清单、风险登记册 |
| **MEASURE** | 风险到底有多大，用数据说话 | 评估报告、指标基线、红队测试结果 |
| **MANAGE** | 风险不可接受时怎么处理 | 缓解措施、应急响应、退役计划 |

GOVERN 是一个"横切"职能——它贯穿 MAP/MEASURE/MANAGE，确保这三步是有组织、有授权、有审计的，而不是工程师个人临时决定。

### 2.3 四大职能的证据包：把"做了"变成"拿得出"

AI RMF 原文回答"做什么"，审计和监管问询回答的是"证据在哪"。每个职能都要落成一组**可勾选证据**，四类形态缺一不可：**文档**（写了什么）、**流程**（谁在什么时点执行）、**指标**（数字能否复现）、**审批记录**（谁签字负责）。只有制度文档、没有审批记录，等于无法证明制度被执行；只有指标、没有测法说明，等于数字不可复核。

| 职能 | 可勾选证据（验收判据） | 对应 RMF 类别 |
|------|----------------------|--------------|
| **GOVERN** | ① 治理章程与策略基线（版本化、12 个月内复审）；② RACI 权限矩阵（每行 A 唯一且为具名人类，AI 不得为 A）；③ 责任人与培训记录（任命书 + 培训签到）；④ 例外/豁免审批（风险接受人、补偿控制、到期日）；⑤ 第三方供应商治理记录（合同条款 + 审计报告） | GOVERN 1（政策流程）、GOVERN 2（问责）、GOVERN 3（队伍）、GOVERN 6（第三方） |
| **MAP** | ① 每个用例一份上下文表（用户、场景、模型、依赖、潜在危害）；② 系统分类记录（用途、能力、数据、算法）；③ 能力/收益/成本基线（与同类方案对比）；④ 风险登记册（危害、严重度、可能性、owner）；⑤ 影响评估（个人、群体、社会三层） | MAP 1（上下文）、MAP 2（分类）、MAP 3（能力与收益）、MAP 4（风险）、MAP 5（影响） |
| **MEASURE** | ① 测试集、指标与评测工具说明（MEASURE 2.1 明确要求文档化）；② 基线值与漂移记录（每次版本变更的可比数字）；③ 分群体指标与公平性报告；④ 红队/对抗测试报告（攻击类型、样本数、通过率）；⑤ 在线监控指标（投诉率、回退率、护栏拦截率） | MEASURE 1（方法）、MEASURE 2（评测）、MEASURE 3（跟踪）、MEASURE 4（反馈） |
| **MANAGE** | ① 每项风险的处理决策（缓解/降级/退役 + 理由）；② 事件响应 Runbook 与演练记录；③ 第三方故障的应急预案；④ 风险沟通计划（对内/对外/监管）；⑤ 残余风险接受记录（签字 + 到期复审） | MANAGE 1（响应）、MANAGE 2（恢复）、MANAGE 3（第三方）、MANAGE 4（沟通） |

证据不是"越多越好"，而是**能被抽样复核**：审计时随机抽 3 个用例，任选一条风险，要求从 MAP 的登记一路追到 MEASURE 的数字、MANAGE 的决策与签字，中间任何一环只能口头解释，就是证据链断裂。这个抽样法建议每季度自跑一次，比等外部审计发现问题便宜得多。想进一步展开每一类证据，可对照 NIST 官方的 AI RMF Playbook 中按子类给出的 suggested actions——它不增加新义务，只是把"这一类该做什么"写得更细。

### 2.4 证据成熟度：从"能拿出来"到"持续产生"

同样一条证据，手工归档和自动流水线产出的可信度完全不同。用三级成熟度给自己定位，避免把"有文档"误当"有治理"：

| 成熟度 | 特征 | 典型形态 | 失效信号 |
|--------|------|---------|---------|
| **L1 手工** | 有人记得在评审前填表 | Wiki 页面、共享盘里的评估报告 | 换一个人就漏填；报告日期停在半年前 |
| **L2 流程化** | 检查点嵌入了工单/发布流程 | Jira 必填字段、发布前 checklist、签字记录 | 字段被填成"无""N/A"；签字只是走过场 |
| **L3 持续化** | 指标与证据自动产生、可追溯 | CI 门禁输出、审计日志、注册中心对账 | 指标口径变更未同步，数字不可比 |

升级顺序不是"全都上 L3"，而是**先让关键门禁 L2 化，再让高频证据 L3 化**：上线评审、高风险变更、供应商准入这类低频高后果动作，L2 足够；调用量、拦截率、分群体指标这类高频数据，只有 L3 才撑得住问询。L3 的落地形态（审计日志、评估报告、资产台账）分别见 [教程 11-企业级架构主干/06-历史记录持久化与合规 §4]、[教程 15-架构师进阶/10-自我反思与Agent评估] 与 [教程 19-AI治理与合规/05-Agent资产清单与影子治理]。

## 三、在 Java Agent 项目中的落地路径

下面给出一套可复用的四阶段落地流程，适合中型团队（5–20 人）的 Agent 项目。

### 3.1 阶段一：GOVERN——建立治理基座

**关键动作：**

1. **指定 AI 责任人**（AI Risk Owner）：在 RACI 矩阵里写清楚，通常是首席架构师或 CTO 办公室成员，对 AI 系统的总体风险负最终责任。
2. **成立 AI 评审委员会**（AI Review Board）：法务、安全、产品、工程各一名代表，每月例会评审新增 AI 用例。
3. **制定策略基线**：包括"高风险用例清单""模型上线门槛""数据使用规范"三份文档，存放在 Confluence 或内部 Wiki。

**代码侧体现：** 在项目根目录新增 `governance/` 目录，存放治理文档版本化的快照，并在 CI 中校验文档是否在有效期内（例如每 12 个月必须复审一次）。

#### 人员权限矩阵与 RACI

"指定 AI 责任人"落不到具体操作上就等于没指定——GOVERN 的可执行形态是一张**人员 × 操作的权限矩阵**：每一类高风险操作，谁执行（R）、谁担责（A）、谁被咨询（C）、谁被告知（I），四个格子都不允许为空，且 **A 每行有且仅有一个**（"都有责任"="没人负责"）。以 Agent 平台最常见的五类操作为例：

| 操作 | 业务团队 | AI 评审委员会 | 平台团队 | 值班 on-call | AI 责任人 |
|------|---------|--------------|---------|-------------|----------|
| Prompt 版本上线 | R | C（高风险用例） | I（版本登记） | I | **A** |
| 工具注册与权限分级 | R（声明） | C | R（ schema 审核） | I | **A** |
| 护栏红线规则变更 | C | C | R | I | **A** |
| 灾备切换宣布 | I | I | C（预案与预检） | R（执行切换） | **A**（宣布权） |
| P0/P1 事件定级与升级 | I | I | C | R（初判） | **A**（终判） |

其中灾备切换的宣布权要特别说明：切换演练与预检可以按 [教程 11-企业级架构主干/19-高可用与灾备设计 §5] 的 runbook 反复操练，但"正式宣布切换"这个动作必须是具名的人——因为它同时触发对外通告、计费影响与合规留痕，是不可逆的组织级决策，runbook 只授权到"执行"，不授权到"宣布"。

矩阵里专门有一列 **AI**（Agent 本身），规则只有一条：**AI 可为 R、不可为 A**。AI 可以是切换预检的执行者（跑健康检查、给出切换建议、生成演练报告），可以起草 Prompt 回归报告供上线评审，但 Accountable 意味着"对后果承担解释与追责义务"——AI 无法被追责，把 A 写给 AI 等于这一行没有负责人。这条也是评审委员会审查自动化审批 proposals 时的固定判据：凡是提案里出现"AI 审批通过即生效"且无人类 A 兜底的流程，一律退回（审批流的人类卡点设计见 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）。矩阵本身作为治理文档进入 `governance/` 目录，随组织架构与人员变动每季度复审。

### 3.2 阶段二：MAP——绘制风险地图

对每个 Agent 用例，填写一份**上下文表（Context Sheet）**：

```yaml
use_case_id: AGENT-RECOMMEND-001
description: 客服 Agent 根据用户问题推荐知识库文章
intended_users: 内部客服坐席
ai_component: LLM (GPT-4o) + 向量检索
deployment_mode: 内网 API
third_party_deps:
  - OpenAI API
  - Pinecone 向量库
potential_harms:
  - type: 误导性建议
    severity: 中
    likelihood: 中
  - type: 敏感数据外泄
    severity: 高
    likelihood: 低
```

这份表不是写在 Word 里吃灰的，它要成为评审会的输入和后续度量阶段的基线。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A[识别用例] --> B[填写上下文表]
    B --> C{是否高风险?}
    C -- 是 --> D[进入深度评估]
    C -- 否 --> E[标准评估]
    D --> F[评审委员会审批]
    E --> F
    F --> G[进入 MEASURE 阶段]
```

### 3.3 阶段三：MEASURE——量化风险

MEASURE 不是一次性测试，而是一组持续运行的评估。建议建立三层评估体系：

- **离线评估**：在固定的测试集上跑准确率、召回率、公平性指标。对于 Agent，还要测工具调用成功率、任务完成率。
- **在线监控**：在生产环境埋点，追踪用户反馈（点赞/点踩）、投诉率、回退到人工的比例。
- **红队测试**：定期由安全团队或第三方对 Agent 进行对抗性测试，包括 Prompt 注入、越狱、数据投毒场景。

**推荐工具链：**

| 用途 | 工具 |
|------|------|
| LLM 评估 | LangSmith、Promptfoo、DeepEval |
| 公平性指标 | AIF360（IBM）、Fairlearn |
| 日志审计 | ELK + 自定义 AI 事件 schema |
| 红队自动化 | Garak、PyRIT |

### 3.4 阶段四：MANAGE——风险响应

MEASURE 出来的问题，要进入一个**风险响应闭环**：

```mermaid
stateDiagram-v2
    [*] --> 识别: 监控告警
    识别 --> 分类: 风险等级评定
    分类 --> 缓解: 可缓解
    分类 --> 降级: 需限制功能
    分类 --> 退役: 不可接受
    缓解 --> 验证: 重新评估
    验证 --> 关闭: 通过
    验证 --> 缓解: 未达标
    降级 --> 验证
    退役 --> [*]
    关闭 --> [*]
```

关键原则：**每一项已识别风险都要有明确的处理决策**，不允许"知道但不管"。决策和理由要记录在风险登记册中。

### 3.5 小团队最小落地集：先做"挡得住事故"的那 20%

全套 AI RMF 对 5–20 人团队是重税，照抄只会得到一套没人执行的文档。按"事故概率 × 后果严重度"排序，最小集只保留三个动作，外加 GOVERN 的两个最低动作：**指定具名责任人 + 高风险用例评审**。

| 优先级 | 动作 | 最小产物 | 升级信号 |
|--------|------|---------|---------|
| **P0（第 1 月）** | 用例清单 + 责任人 | 一页表：useCaseId / owner / 用户 / 模型 / 风险等级 | 用例超过 5 个，或首次对外服务 |
| **P0** | 上线前三问 | 评估集通过率、红队高危数、回滚方案 | 每次对外发布 |
| **P1（第 2–3 月）** | 风险登记册 | 每条风险带等级、owner、due date、处置决定 | 首次事故或首次监管问询 |
| **P1** | 供应商条款底线 | 数据不用于训练、留存期、事件通知时限 | 签第一份年度合同（见 [教程 19-AI治理与合规/06-模型供应商合同与SLA审查]） |
| **P2（第 4–6 月）** | 指标基线 + 漂移告警 | 3–5 个核心指标 + 月度复盘 | 用户量或调用量翻倍 |
| **P2** | RACI + 评审委员会 | §3.1 的矩阵 + 月度例会 | 团队超过 10 人或跨部门协作 |

三个反模式要主动避开：**先写全套制度再上线**（制度永远写不完，产品先死了）、**只做红队不做基线**（没有基线就无法判断"这次比上次更差"）、**把合规当项目而不是运营**（项目会结项，风险不会）。最小集的判据只有一条：**每一条证据都能被下一个人独立复核**，而不是只有当事人知道它存在。

## 四、与 SDLC（软件开发生命周期）的集成

AI RMF 不应该是一套独立的流程，它必须嵌入到现有的研发流程中才能持续运转。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph SDLC
        A1[需求] --> A2[设计]
        A2 --> A3[开发]
        A3 --> A4[测试]
        A4 --> A5[部署]
        A5 --> A6[运维]
    end

    subgraph AI_RMF
        B1[MAP 上下文]
        B2[MEASURE 指标设计]
        B3[MEASURE 离线评估]
        B4[MEASURE 上线评审]
        B5[MANAGE 在线监控]
    end

    A1 -.-> B1
    A2 -.-> B2
    A3 -.-> B3
    A4 -.-> B3
    A5 -.-> B4
    A6 -.-> B5
```

在 Java 项目中的具体落地点：

- **需求阶段**：产品经理在 Jira 模板中必填"AI 用例上下文表"字段。
- **设计阶段**：架构师在 ADR（架构决策记录）中新增"AI 风险评估"章节。
- **开发阶段**：在 CI 流水线中接入 Prompt 回归测试。
- **测试阶段**：QA 团队执行公平性测试和对抗性测试用例。
- **部署阶段**：发布前由 AI 评审委员会签字（高风险用例）。
- **运维阶段**：在线监控仪表盘，异常自动告警到值班群。


## 五、常见落地陷阱与对策

| 陷阱 | 表现 | 对策 |
|------|------|------|
| **文档两层皮** | 治理文档写得漂亮，但没人执行 | 把治理检查点嵌入 CI 和发布流程，强制卡口 |
| **一次性运动** | 上线前做了一次评估，之后再没做过 | 把评估自动化、定期化，建立指标基线和漂移告警 |
| **风险登记册没人看** | 填完就归档 | 在每周工程例会上 review 高风险项，未关闭项必须有 owner 和 due date |
| **红队测试流于形式** | 只测了 happy path | 引入第三方或跨团队红队，使用自动化工具（Garak）覆盖已知攻击模式 |
| **第三方依赖盲区** | 忽略 LLM API 供应商自身的风险 | 在供应商合同中加入 SLA、数据使用条款、审计权条款 |

其中"第三方依赖盲区"最容易停在口头——"在合同中加入 SLA、数据使用条款、审计权条款"说出口容易，条款怎么审、审出红旗怎么办是专门的合同工程：见 [教程 19-AI治理与合规/06-模型供应商合同与SLA审查]。


## 六、与其他框架的协同

AI RMF 不排斥其他框架，实际落地中通常是多框架协同：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    RMF[NIST AI RMF]
    ISO[ISO/IEC 42001<br/>AI 管理体系]
    EU[EU AI Act<br/>欧盟 AI 法案]
    GDPR[GDPR<br/>数据隐私]
    SOC[SOC 2<br/>安全审计]

    RMF -.映射.-> ISO
    RMF -.映射.-> EU
    ISO --> GDPR
    ISO --> SOC
```

实务建议：**以 AI RMF 为内部操作骨架，以 ISO 42001 为管理体系认证，以 GDPR/EU AI Act 为合规底线**。这样既能对外证明合规，又能在内部形成可操作的工作流。

### 6.1 与 EU AI Act 风险分级、中国生成式 AI 管理办法的映射

映射的前提是承认差异：AI RMF 是**自愿性风险管理框架**，EU AI Act 是**直接适用的法律**（Regulation (EU) 2024/1689），中国《生成式人工智能服务管理暂行办法》+ 算法推荐/深度合成规定 + 标识办法是**部门规章与强制性标准的组合**。三者不是同义词，映射只能做到"同一件事在三个体系里各由哪条承载"，不能把 RMF 的某个职能直接当作合规证明。

EU AI Act 的义务按风险分级展开：**不可接受风险**（第 5 条禁止类实践）、**高风险**（第 6 条 + 附件三用途清单，触发第 8–15 条义务包）、**有限风险/透明度**（第 50 条）、**最小风险**（不额外设义务）。中国的义务模型不是"按风险等级自动归入"，而是**按服务形态与舆论属性触发**：生成式 AI 办法第 17 条把安全评估与算法备案绑定，标识办法第 4–7 条按"服务提供者/传播平台/分发平台"分配标识与核验义务。

| RMF 职能 | EU AI Act 对应（条款） | 中国法规对应（条款） | 工程落点 |
|----------|----------------------|---------------------|---------|
| **GOVERN** | 高风险提供者的质量管理体系（第 17 条）、提供者一般义务（第 16 条） | 生成式 AI 办法第 4 条（内容与伦理要求）、第 7–9 条（训练数据、标注、主体责任） | RACI、策略基线、评审记录（§3.1） |
| **MAP** | 风险分级与用途分类（第 6 条 + 附件三）、风险管理体系（第 9 条） | 生成式 AI 办法第 17 条（安全评估 + 备案）；算法推荐规定第 24 条（备案与时限） | 上下文表、备案判定轴、风险登记册（§3.2） |
| **MEASURE** | 准确性/鲁棒性/网络安全（第 15 条）、数据治理（第 10 条）、上市后监测（第 72 条） | 生成式 AI 办法第 7 条（语料）、TC260-003《生成式 AI 服务安全基本要求》的安全评估章（章节号以正式文本为准） | 评估集、红队、分群体指标、审计日志（§3.3） |
| **MANAGE** | 人工监督（第 14 条）、严重事件报告（第 73 条）、上市后监测与纠正（第 72 条） | 生成式 AI 办法第 14–15 条（违法内容处置、投诉举报） | 事件 Runbook、回滚、退役与报送（§3.4） |

使用这张表的正确姿势：**先按业务事实判断法域义务，再用 RMF 组织内部证据**。例如"这个 Agent 是否高风险"是 EU 第 6 条 + 附件三的法律判断，"是否触发中国备案"是舆论属性 + 服务对象的行政判断——两者都不能用 RMF 的"风险等级"字段代替。反过来，一旦某个法域的结论是"需要做"，RMF 的四大职能就是最省力的证据组织方式：EU 的技术文档对应 MAP/MEASURE 的产物，中国的安全评估报告对应 MEASURE/MANAGE 的产物。

## 七、在 Spring AI 中落地 AI RMF 检查点

以下 Java 代码展示如何把 AI RMF 的 MAP / MEASURE / MANAGE 三步嵌入 Spring AI 的 Advisor 链，实现"上线前评估 + 运行时监控 + 风险响应"的自动化骨架。

```java
/**
 * MEASURE 阶段：运行时持续度量 Agent 的风险指标。
 * 把这些指标接入 Prometheus + Grafana 即可形成 AI RMF 的可观测面板。
 */
@Component
@Order(200)
public class AIRmfMeasureAdvisor implements CallAdvisor {

    private final MeterRegistry meters;
    private final RiskRegisterClient register;   // 对接风险登记册

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest req, CallAdvisorChain chain) {
        String tenantId = req.context().get("tenantId");
        String useCaseId = req.context().get("useCaseId");   // AI RMF 上下文表 ID

        ChatClientResponse resp;
        try {
            resp = chain.nextCall(req);
        } catch (Exception e) {
            // MANAGE：记录安全/可靠性事件
            register.logEvent(RiskEvent.builder()
                .useCaseId(useCaseId)
                .tenantId(tenantId)
                .category(RiskCategory.RELIABILITY)
                .severity(Severity.HIGH)
                .description("Agent 调用失败: " + e.getMessage())
                .build());
            meters.counter("agent.risk.event",
                "useCase", useCaseId,
                "category", "reliability").increment();
            throw e;
        }

        // MEASURE：采集偏差与性能指标
        // javap 实证：ChatClientResponse.chatResponse() → ChatResponse.getMetadata() → ChatResponseMetadata.getUsage()
        Usage usage = resp.chatResponse().getMetadata().getUsage();
        meters.counter("agent.rmf.tokens",
                "useCase", useCaseId,
                "type", "prompt")
              .increment(usage.getPromptTokens());

        return resp;
    }
}

/**
 * MANAGE 阶段：对高风险用例强制走人工审批（HITL）。
 */
@Component
@Order(300)
public class AIRmfManageAdvisor implements CallAdvisor {

    private final AIRiskPolicyStore policies;
    private final HitlApprovalService hitlApprovalService;

    // ⚠ 修正（javap 实证）：ToolAroundAdvisorChain/aroundTool/nextAroundTool、req.toolName()/toolArguments() 均不存在；
    // ChatClientRequest 只有 prompt()/context()。工具级 HITL 审批的正确落点见
    // [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §正确落点]（ToolCallback 包装层 / ToolCallingManager 装饰器）。
    // 此处 Advisor 只做「请求级」风控分级。
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest req, CallAdvisorChain chain) {
        String useCaseId = (String) req.context().get("useCaseId");
        AIRmfContext ctx = policies.getContext(useCaseId);

        // 高风险用例 → 请求级人工确认；低/中风险放行（中风险限流可在此叠加）
        if (ctx.riskLevel() == RiskLevel.HIGH) {
            Boolean approved = hitlApprovalService.requestApproval(useCaseId)
                    .block(Duration.ofSeconds(30));   // 同步调用；响应式链中调用方须 subscribeOn(boundedElastic)
            if (Boolean.FALSE.equals(approved)) {
                return rejected(req);
            }
        }
        return chain.nextCall(req);
    }

    private ChatClientResponse rejected(ChatClientRequest req) {
        ChatResponse error = ChatResponse.builder()
                .generations(List.of(new Generation(
                        new AssistantMessage("高风险用例未获审批，请求被拒绝"))))
                .build();
        return ChatClientResponse.builder()
                .chatResponse(error)
                .context(req.context())
                .build();
    }

    @Override
    public String getName() { return "AIRmfManageAdvisor"; }
}
```

上块代码涉及的 Spring AI 2.0.0 API 规格速查（全部经本地 jar `javap` 实证，来源 spring-ai-client-chat-2.0.0.jar 与 spring-ai-model-2.0.0.jar）——治理代码要写对，先认准这套 SPI 的真实形态：

| API | 签名（javap 实证） | 在本节代码中的角色 |
|-----|-------------------|-------------------|
| `CallAdvisor`（接口） | `ChatClientResponse adviseCall(ChatClientRequest, CallAdvisorChain)` | 非流式拦截主接口（2.0 式，禁止 1.x 的 `adviseRequest`） |
| `Advisor`（父接口） | `String getName()`；`getOrder()` 继承自 `org.springframework.core.Ordered` | 两个实现类必须给链名与排序 |
| `CallAdvisorChain` | `ChatClientResponse nextCall(ChatClientRequest)` | 放行到下一环（洋葱模型） |
| `ChatClientRequest`（record） | 组件：`prompt`（Prompt）/ `context`（`Map<String,Object>`）；访问器 `prompt()` / `context()` | `tenantId`/`useCaseId` 从 context 读取 |
| `ChatClientResponse`（record） | 组件：`chatResponse` / `context`；Builder：`chatResponse(...)` / `context(...)` / `build()` | 拒答时重建响应，context 原样透传 |
| `ChatResponse` 及其 Builder | `builder()`；Builder：`from(ChatResponse)` / `generations(List<Generation>)` / `build()`；实例：`hasToolCalls()` / `getResult()` / `getMetadata()` | 组装/检查响应 |
| `Generation` / `AssistantMessage` | `new Generation(AssistantMessage)`；`new AssistantMessage(String)` | 拒答文案的载体 |
| `Usage` | `Integer getPromptTokens()` / `getCompletionTokens()`；default `Integer getTotalTokens()` | Token 计量入口（注意返回包装类型） |

**落地要点**：

1. **`AIRmfContext`（上下文表）** 是 AI RMF MAP 阶段的产物，每个 AI 用例对应一条记录，存入数据库或配置中心。
2. **`RiskRegisterClient`** 对接风险登记册（可以是 Jira / 自研系统），所有 MEASURE/MANAGE 事件自动入册，形成审计链。
3. **`AIRmfManageAdvisor` 按 `riskLevel` 分级处理**：低风险自动放行、中风险限流、高风险人工确认。这与 [教程 11-企业级架构主干/00-管控分离架构] 的管控分离模式一致。
4. **指标接入可观测**：把 `agent.risk.event`、`agent.rmf.tokens` 等指标接入 Grafana，形成 AI RMF 治理面板，供合规审计时直接呈现。


## 八、关键指标参考（KPI）

落地效果需要可度量。以下指标可以作为治理健康度的参考：

- **覆盖率**：已填写上下文表的 AI 用例占比（目标：100%）。
- **评估通过率**：上线前通过评估的用例比例（目标：>95%）。
- **风险关闭周期**：从风险识别到关闭的平均天数（目标：<30 天）。
- **红队发现数**：每季度红队测试发现的高危问题数（趋势应下降）。
- **事件响应时间**：线上 AI 事件从告警到介入的平均时间（目标：<15 分钟）。

## 适用场景与不适用场景

- **适用**：5~20 人以上、多个 Agent 用例并行的团队需要一套跨部门共同语言时（架构师/安全/法务/产品在同一语义层讨论风险）；有多地区合规诉求、需要与 EU AI Act / ISO 42001 做交叉映射时；高风险用例占比高、需要评审委员会卡点的业务。
- **不适用**：一两个人的原型期——GOVERN 全套（委员会/RACI/策略基线）此时是纯税，先做轻量 MAP + MEASURE，规模化后再补；已通过 ISO/IEC 42001 认证、有成熟管理体系的企业——把 AI RMF 当映射词典用，不要再建一套并行流程；纯离线研究、不面向用户的模型实验。


## 九、总结

NIST AI RMF 的价值不在于它是一份"标准答案"，而在于它提供了一套**共同语言和可操作的四步流程**（GOVERN → MAP → MEASURE → MANAGE），让企业从"口头重视 AI 安全"走向"制度化地管理 AI 风险"。

对于 Java Agent 架构师来说，关键把握三点：

1. **治理先于技术**：在写第一行 Agent 代码之前，先明确谁负责、出问题怎么办。GOVERN 是其他三步的前提。
2. **嵌入而非叠加**：把 AI RMF 的检查点嵌入到现有的 SDLC、CI/CD、发布审批流程中，而不是另起炉灶做一套并行体系。
3. **闭环而非开环**：MANAGE 阶段的反馈要回流到 GOVERN 和 MAP，形成持续改进的循环。风险登记册不是档案，而是活文档。

### 合上书自测

1. 四大职能中哪一个是"横切"职能？它横切的是什么？
2. 权限矩阵里为什么"AI 可为 R、不可为 A"？评审委员会审查自动化审批提案时的固定判据是什么？
3. 上节 Advisor 代码里，`@Order(200)` 与 `@Order(300)` 的数值大小和"进入链条早晚"是什么关系？重建 `ChatClientResponse` 时为什么必须透传原 `context()`？
4. MEASURE 的三层评估体系分别是什么？各自的典型产出？
5. "文档两层皮"陷阱的对策是什么？风险登记册怎么避免"填完就归档"？
6. 四大职能各举一条可勾选证据；如果只有制度文档、没有审批记录，证据链断在哪？
7. 小团队最小落地集的 P0 是哪三个动作？为什么说"证据成熟度"不要求全部升到 L3？

下一篇 `01-模型卡片与数据卡片.md` 将进入"证件"层面，讲解如何用 Model Card 和 Data Card 把 Agent 的关键信息结构化地暴露给干系人。

> **本篇之后的路**：带着 §2.3 的证据清单去 `01-模型卡片与数据卡片.md`，把 MAP/MEASURE 的产出固化成可机读的卡片；再用 `04-算法备案与监管报送运营.md` 把同一批证据汇编成监管报送材料。三篇合起来，才是"框架 → 证件 → 报送"的完整闭环。

## 参考来源

- [NIST AI Risk Management Framework（AI RMF）官方页](https://www.nist.gov/itl/ai-risk-management-framework)
- [NIST AI 100-1: AI Risk Management Framework (AI RMF 1.0) 全文 PDF](https://nvlpubs.nist.gov/nistpubs/ai/NIST.AI.100-1.pdf)
- [NIST AI RMF Playbook（按子类的建议动作）](https://www.nist.gov/itl/ai-risk-management-framework/nist-ai-rmf-playbook)
- [ISO/IEC 42001:2023 AI 管理体系标准页](https://www.iso.org/standard/81230.html)
- [Regulation (EU) 2024/1689 (EU AI Act) 官方文本（EUR-Lex）](https://eur-lex.europa.eu/eli/reg/2024/1689/oj)
- [GDPR 官方文本（EUR-Lex）](https://eur-lex.europa.eu/eli/reg/2016/679/oj)
- [《生成式人工智能服务管理暂行办法》全文（中国网信网）](https://www.cac.gov.cn/2023-07/13/c_1690898327029107.htm)
- [《互联网信息服务算法推荐管理规定》全文（中国政府网）](https://www.gov.cn/zhengce/2022-01/04/content_5728941.htm)
- [TC260-003《生成式人工智能服务安全基本要求》专家解读（全国网安标委）](https://www.tc260.org.cn/tc260/hygd1/202403/42628d8f510f43f0b66a5590bb23b809.shtml)
