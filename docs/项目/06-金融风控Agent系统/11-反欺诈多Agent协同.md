# 项目 06：金融风控 Agent 系统 — 11-反欺诈多 Agent 协同

> **定位**：从"个案预审"扩展到"关联视角"——图关联分析（设备/账号/资金关系图）、团伙识别（统计预筛 + LLM 归因）、多 Agent 协同调查（图谱/行为/情报三 Agent 会签）、可疑团伙的人工定性与名单标记（HITL 升级）。多 Agent 协作在风控场景的完整落地。**本篇是 10 篇 v9 终态之上的增量：包 `demo.demo06`、单应用、端口 8081、单 profile `demo06` 不变，学习态零新增依赖**（图存储用内存邻接表起步，JDBC/CTE/Neo4j 全部放 §5 生产态升级）。
>
> **本篇组织 = 步骤流**：11 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> 「遇到阻塞？→ [教程 00-基础与核心/09-多Agent协作 全篇]、[教程 04-企业级架构主干/08-Human-in-the-Loop与审批流 §4.1 拦截点]、[教程 04-企业级架构主干/03-工具执行可观测与审计]、[附录 10-知识图谱工程/00-Neo4j落地GraphRAG]」

---

## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 图关联分析（申请人-设备-账号-资金的实体关系图）② 团伙识别（连通分量统计预筛 + LLM 归因）③ 多 Agent 协同调查（图谱 Agent + 行为 Agent + 情报 Agent 会签）④ 可疑团伙人工定性 + 名单标记走审批闸门 |
| **影响了哪些模块** | 新增反欺诈模块（图仓 `GraphStore`、子图查询 `GraphQueryService`、预筛 `CommunityDetector`、归因 `GangAttributionService`、开案 `CaseOpeningService`、会签 `InvestigationOrchestrator`、定性 `GangCaseService`、名单标记 `GangDesignationService`）+ 出口 `FraudGraphController`/`FraudScanController`；复用 03 篇审批闸门（危险动作工具化）；`AuditEvent` 枚举增量 3 值；行为调查工具复用 09 篇滑动窗口 |
| **架构如何演进** | 单 Agent 个案预审（材料输入）→ 多 Agent 调查工作流：统计预筛 → LLM 归因 → 三路会签 → 人工定性 → 名单标记过闸门 |
| **上一版痛点是什么** | 团伙跨申请作案：个案各自"低风险"，关联信号（同设备/资金闭环/联系人重叠）无人消费 |

| v9 痛点 | 对策 | 落点 |
|---------|------|------|
| 个案视角看不见团伙 | 实体关系图 + 连通分量统计预筛 | 步骤 2/3/4 |
| 统计社区检测误报高、不可解释 | 统计预筛 + LLM 归因两层（快慢双通道思想的图版） | 步骤 5 |
| 单 Agent 调查视角单一 | 三 Agent 分工会签（图谱/行为/情报），聚合不投票 | 步骤 7/8 |
| "给团伙定罪"动作风险极高 | 定性必须人工；名单标记工具化进审批闸门 | 步骤 9/10 |

### 1.1 本节核对（四问）

- [ ] 四条 v9 痛点与四项新增能力一一对应，且能指出各自的落点步骤
- [ ] "个案低风险、关联成网"的团伙欺诈特征能举例（同设备/资金闭环/联系人重叠）

## 2. 本篇建成什么：结构总览

**为什么第一个落点是"审计事件"而不是"图"**：本篇的每一步都要留下监管证据——边写入入链（ADR-136）、开案/归档入链、会签报告入链、定性入链、名单标记入链。所以步骤 1 先把三个新事件类型立起来（与 09/10 篇同一手法），步骤 2 起图数据才有"写了就留痕"的底座。

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo06
├── ApplicationDemo06.java               # 00 篇已建：启动类（包根唯一 main，组件扫描覆盖全部子包）
├── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，全部 /demo06 前缀，零业务逻辑
│   ├── （01-10 篇既有 Controller）       # 申请粒度预审/审批/审计/脱敏/流式/合规各入口——本篇零改动
│   ├── FraudGraphController.java        # 步骤 2 建 → 步骤 3 演化：/demo06/fraud/graph 插边/边列表/子图查询
│   └── FraudScanController.java         # 步骤 4 建 → 步骤 6/8/9/10 演化：/demo06/fraud 扫描与案件全生命周期出口
├── service/                             # 全部业务所在：单实现直接写真实业务类，禁止 interface+impl
│   ├── （v1-v9 既有类）                  # 本篇零改动（AuditEvent 除外——步骤 1 枚举与负载 record 演进）
│   ├── AuditEvent.java                  # 步骤 1 整类替换：EventType 11 值→14 值 + 3 个反欺诈负载 record
│   ├── GraphEdge.java                   # 步骤 2：关系边契约 record（图的线格式，全假名标识）
│   ├── GraphStore.java                  # 步骤 2：内存邻接表图仓（写边即入链 GRAPH_EDGE_APPENDED）
│   ├── GraphQueryService.java           # 步骤 3：三跳子图 BFS 查询（visited 防环，只读）
│   ├── CommunityDetector.java           # 步骤 4：连通分量 + 密度阈值统计预筛（并查集，确定性）
│   ├── GangHypothesis.java              # 步骤 5：团伙假说契约（LLM 归因的结构化产物）
│   ├── GangAttributionService.java      # 步骤 5：LLM 归因（子图 → 假说，entity 结构化输出）
│   ├── GangCase.java                    # 步骤 6：调查案件契约（状态机 enum 内嵌）
│   ├── GangCaseStore.java               # 步骤 6：内存案件库（开案/状态流转的唯一存储）
│   ├── CaseOpeningService.java          # 步骤 6：开案触发（归因成立开案入链 / 不成立归档入链）
│   ├── InvestigationReport.java         # 步骤 8：调查报告契约（三 Agent 统一产出）
│   ├── InvestigationOrchestrator.java   # 步骤 8：三路并行会签编排（Mono.zip + 聚合不投票）
│   ├── GangCaseService.java             # 步骤 9：人工定性业务（状态守卫 + 定性入链）
│   └── GangDesignationService.java      # 步骤 10：名单标记对话业务（挂起异常转审批响应）
├── tool/                                # @Tool 工具对象与审批闸门（03 篇已建闸门，本篇增量两处）
│   ├── HumanApprovalToolManager.java    # 步骤 10 增量：DANGEROUS_TOOLS 追加 submit_gang_designation
│   ├── GraphInvestigationTools.java     # 步骤 7：图谱 Agent 只读工具（expand_subgraph）
│   ├── BehaviorInvestigationTools.java  # 步骤 7：行为 Agent 只读工具（复用 09 篇滑动窗口）
│   ├── IntelInvestigationTools.java     # 步骤 7：情报 Agent 只读工具（演示桩，生产态接黑名单库）
│   └── GangDesignationTools.java        # 步骤 10：名单标记危险工具（闸门放行后才真执行）
└── config/
    ├── HumanApprovalConfig.java         # 03 篇已建（本篇零改动——闸门对全容器 ChatClient 生效）
    └── InvestigationAgentConfig.java    # 步骤 7 建 → 步骤 10 演化：三调查 Agent 装配 + 名单标记工具暴露
```

**前置条件**（三件事，缺一先回前置篇）：① 10 篇 v9 应用可启动（`mvn spring-boot:run`，8081）；② 04 篇审计链可用（`GET /demo06/audit/verify` 返回 intact）；③ 09 篇滑动窗口可用（`POST /demo06/stream/features` 可出快照）。本篇**零新增依赖**——全部类只用 pom 基线依赖 + JDK 并发原语。

步骤总览（每步的产出与验证出口）：

| 步骤 | 产出 | ✅ 立即验证 |
|------|------|-----------|
| 1 | EventType 14 值 + 3 个反欺诈负载 record | 重启 + 老事件一发 + verify（枚举演进向后兼容） |
| 2 | 图边契约 + 内存图仓（写边即入链）+ 插边/列表出口 | 插两条边 → verify size=2 + 边列表回读 |
| 3 | 三跳子图 BFS 查询 + 查询出口 | 子图返回三跳内节点边；重复边不死循环 |
| 4 | 连通分量预筛 + scan 出口 | 演示拓扑 → 1 个候选分量，孤立主体被滤 |
| 5 | LLM 归因（GangHypothesis）接入 scan | scan 响应每候选带假说（plausible/证据） |
| 6 | 案件契约 + 开案触发（开案/归档入链）+ 案件列表 | scan 开案 → cases 可查 + verify +1 |
| 7 | 三调查工具 + 三 Agent ChatClient 装配 | 重启冒烟：4 个 ChatClient Bean 并存无歧义 |
| 8 | 调查报告契约 + 三路会签编排 + investigate 出口 | 会签响应三报告齐全 + 分歧自洽 + 报告入链 |
| 9 | 人工定性（状态守卫 + 入链） | CONFIRMED 定性成功；重复定性被状态守卫拒绝 |
| 10 | 名单标记工具化进审批闸门 | 挂起 → 批准 → 放行三段式 + 全链事件可回放 |
| 11 | 端到端剧本 + 人工核对清单 | 重启空链全链路 13 事件贯通 + verify intact |

### 2.1 本节核对（结构与目录）

- [ ] 目录树中每个新类都能指出引入步骤号；本篇唯一改动的既有类是 `AuditEvent`（步骤 1）与 `HumanApprovalToolManager`（步骤 10，一行）
- [ ] 学习态零新增依赖能复述（图 = 内存邻接表；JDBC/CTE/Neo4j 在 §5 生产态升级）

## 3. 概念垫层：四个设计先看清再动手

### 3.1 图关联分析：边比点重要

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

存储选型（ADR-133）：本项目规模（十万级实体）用**邻接表起步**——SQL/图数据库是规模化演进（§5），学习态用内存邻接表（与 04 篇审计链、09 篇滑动窗口同一取舍：重依赖能晚则晚）。团伙识别的社区检测同理：标准算法（Louvain/Label Propagation）在 Neo4j GDS 库中提供（**第三方插件，本项目未引入**，概念参考 [附录 10-知识图谱工程/00-Neo4j落地GraphRAG]），本迭代落地**连通分量 + 密度阈值**的简化版。

### 3.2 团伙识别：统计预筛 + LLM 归因（快慢双通道的图版）

统计社区检测**快但误报高**（共享一台网吧设备的主体也会被聚成一群）；LLM 归因**慢但可解释**（给出团伙类型与证据评估）。所以分两层：连通分量做确定性预筛（快通道），候选分量才交 LLM 做归因（慢通道）——与 09 篇"规则前置 + LLM 旁路"同一个思想在图场景的投影。

```mermaid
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

### 3.3 多 Agent 会签：三视角独立调查，聚合不投票

单一 Agent 调查的问题与 v5 单模型预审相同：**视角单一，系统性盲点自证**。反欺诈调查拆三个正交视角（[教程 00-基础与核心/09-多Agent协作 §任务委派]）：**图谱 Agent**（查关系图）、**行为 Agent**（查行为序列，复用 v8 滑动窗口）、**情报 Agent**（查历史黑名单）。三个独立 ChatClient 并行调查，`Mono.zip` 汇合后会签聚合。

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

**会签不是投票**（ADR-134）：聚合器只整理"三个视角都指向的风险"与"视角间矛盾"，不给"少数服从多数"的自动结论——风控里多数视角一致仍然可能是同源数据污染（呼应 ADR-116 分歧一律人工）。定性权始终在人。

### 3.4 案件状态机：定性在人，名单动作过闸门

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

定性是"调查结论"（内部状态，人工即可）；名单标记是"给一群人贴欺诈标签"的**对外危险动作**（影响这些人后续的一切信贷准入）——复用 v3 的架构强制模式：**危险动作工具化 + 过审批闸门**。两者分开，是 ADR-134（定性权在人）与 ADR-135（写动作统一走审批）两条 ADR 的分界。

### 3.5 本节核对（概念垫层）

- [ ] 能说出"快慢双通道图版"的两层分工与各自的失败模式（预筛误报、归因幻觉）
- [ ] 能说出"定性"与"名单标记"的风险差异，以及为什么后者必须过闸门
- [ ] "会签不投票"的理由（同源数据污染可欺骗多数投票）与 ADR-116 的关系

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：审计事件演进（新增 3 枚举值 + 3 个负载 record）

**三问**：①它是干什么的——给 04 篇建立、09/10 篇演进到 11 值的 `AuditEvent` 再做一次增量：`EventType` 新增 `GRAPH_EDGE_APPENDED`（图边写入）、`INVESTIGATION`（调查动作：开案/归档/会签报告/定性）、`GANG_DESIGNATED`（名单标记执行）三个值，并配三个负载 record；②为什么此刻需要——本篇步骤 2 起的每个落链动作（写边/开案/会签/定性/名单）都依赖事件类型先存在（09/10 篇同法）；③为什么这么写——**枚举只能新增不能改名**：链上历史记录的 `payloadJson`/`type` 按名序列化，改名 = 老记录反序列化失败 = 审计断链；负载一律 record 经 ObjectMapper 序列化（禁止手写 JSON 字符串）。三个新负载把"图污染可回溯"（边五元组 + 来源事件）、"调查全程留痕"（动作 + 摘要 + 成员）、"名单动作留痕"（案件 + 成员 + 理由）各归其位。`AuditEvent` 其余部分与 10 篇终态逐字一致，整类替换。

`demo/demo06/service/AuditEvent.java`（**整类替换为**：新增三个枚举值与三个负载 record，标注「本步新增」；其余与 10 篇步骤 2 终态逐字一致）：

```java
package demo.demo06.service;

import java.time.Instant;
import java.util.List;

/** 审计事件：链上最小单元。信封字段由审计中心盖章，业务只给类型/申请号/负载 record。 */
public record AuditEvent(
        String eventId,          // 事件唯一号（UUID，审计中心生成）
        EventType type,          // 事件类型（14 值，本步从 11 值演进）
        String applicationId,    // 回放定位键（申请=申请编号；流式=事件号；规则=rule-config；卡片=model-card；门禁=变更号；本步新增：图边=边源节点，调查/名单=案件号）
        String payloadJson,      // 事件负载线格式（record 经 ObjectMapper 序列化产出，禁止手写）
        String promptVersion,    // 事件发生时生效的 Prompt 版本（"当时的提示词可追溯"的依据）
        Instant occurredAt       // 发生时间（审计中心盖章）
) {

    /** 事件类型：四个业务落链点 + 三个自涉事件 + 两个流式事件 + 两个合规事件 + 三个反欺诈事件（本步新增）。 */
    public enum EventType {
        PRETRIAL_REQUEST,      // 预审请求（材料快照）——04 篇接线
        OPINION_PRODUCED,      // 预审意见产出——04 篇接线
        TOOL_CALLED,           // 危险工具提交被闸门拦下（当时的 AI 终审建议快照）——04 篇接线
        APPROVAL_DECIDED,      // 审批决定（含 CONFIRM/OVERRIDE 判定）——04 篇接线
        CONFIG_CHANGED,        // 配置变更（校准因子/矩阵调整，v6/v7 篇接线）
        CROSS_VALIDATION,      // 交叉验证结果（05 篇接线）
        AUDIT_QUERY,           // 审计查询本身（ADR-113：查审计也入链）——04 篇接线
        STREAM_DECISION,       // v8：流式风控裁决（含 DEFERRED 降级与旁路意见）——09 篇接线
        RULE_UPDATED,          // v8：规则热更新（版本/规则数/操作人）——09 篇接线
        MODEL_CARD_PUBLISHED,  // v9：卡片发布（负载 = ModelCard 卡片本体 record）——10 篇接线
        COMPLIANCE_GATE,       // v9：门禁结论（负载 = ComplianceGateSnapshot）——10 篇接线
        GRAPH_EDGE_APPENDED,   // 本步新增 v10：图边写入（负载 = GraphEdgeAppendedSnapshot）——步骤 2 接线
        INVESTIGATION,         // 本步新增 v10：调查动作（开案/归档/会签报告/定性，负载 = InvestigationSnapshot）——步骤 6/8/9 接线
        GANG_DESIGNATED        // 本步新增 v10：名单标记执行（负载 = GangDesignationSnapshot）——步骤 10 接线
    }

    // ---- 各事件类型的负载 record（经序列化产出 payloadJson，禁止手写 JSON 字符串）----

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

    // ---- 本步新增 v10 ----

    /** GRAPH_EDGE_APPENDED 负载：边五元组 + 来源事件（哪次申请/哪笔交易产生了这条边——图污染可回溯，ADR-136）。 */
    public record GraphEdgeAppendedSnapshot(String src, String dst, String relType,
                                            double weight, String sourceEventId) {}

    /** INVESTIGATION 负载：调查动作（action=CASE_OPENED/ARCHIVED/REPORT_FILED/DECISION_CONFIRMED/DECISION_DISMISSED）。 */
    public record InvestigationSnapshot(String action, String summary, List<String> subjects) {}

    /** GANG_DESIGNATED 负载：名单标记执行（案件 + 成员假名 + 理由；审批过程本身由 TOOL_CALLED/APPROVAL_DECIDED 留痕）。 */
    public record GangDesignationSnapshot(String caseId, List<String> memberSubjects, String reason) {}
}
```

**✅ 立即验证**（重启应用——枚举演进的兼容性验证：老事件类型原样可用，老链路不受影响）：

```bash
curl -s -o /dev/null -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-ENUM" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年。流水: 月均回款50万元。征信: 无逾期。"
curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（PRETRIAL_REQUEST + OPINION_PRODUCED 两条，枚举扩展后老链路 verify 通过）：
# {"intact":true,"brokenAtSeq":-1,"size":2}
```

#### 失败排查

启动报枚举相关错 → 新值拼错或与旧值重名（枚举只能新增不能改名）；size 不是 2 → 预审请求失败（回查 API Key 或 04 篇落链接线）。

---

### 步骤 2：图边契约与内存图仓（写边即入链）+ 插边出口

**三问**：①它们是干什么的——`GraphEdge` 是关系边的**线格式契约**（五元组 + 权重 + 发生时间，实体标识全部为假名：图是 PII 密集区，设备/联系人/资金关系本身就是敏感信息，v6 假名化是进图的前置条件）；`GraphStore` 是学习态内存邻接表图仓（`CopyOnWriteArrayList` + 双向索引），`append` 是唯一写入口——边落仓的同时其来源事件落 `GRAPH_EDGE_APPENDED` 链（ADR-136"边来源入链"的落点，防"图本身被污染"无据可查）；`FraudGraphController` 是插边与边列表的 HTTP 出口；②为什么此刻需要——本篇一切团伙识别都从"有边可查"开始，且写边必须从第一天就留痕（先写后补链 = 图污染窗口）；③为什么这么写——学习态用内存（与 04 篇审计链同一取舍，重启即清空、验证脚本重灌）；写入跑在 HTTP 请求线程上的纯内存 CPU 操作，同步直调（10 篇口径：内存计算不切 boundedElastic）；审计 `record` 的定位键用边源节点（图侧回放的定位习惯：从某个主体/设备出发看它的边变更史）。

`demo/demo06/service/GraphEdge.java`：

```java
package demo.demo06.service;

import java.time.Instant;

/** 关系边契约：五元组 + 权重 + 发生时间。src/dst 实体标识一律为假名（v6 PseudonymVault 产物，无明文 PII）。 */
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
 * 生产态换 JDBC 邻接表 + 递归 CTE（§5），写入口签名不变。
 */
@Service
public class GraphStore {

    private final List<GraphEdge> edges = new CopyOnWriteArrayList<>();
    // 双向邻接索引：节点键（TYPE:ID）→ 从该节点出发/抵达的边
    private final ConcurrentHashMap<String, List<GraphEdge>> outEdges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<GraphEdge>> inEdges = new ConcurrentHashMap<>();
    private final AuditHashChain audit;

    public GraphStore(AuditHashChain audit) {
        this.audit = audit;
    }

    /** 写一条边并落链。sourceEventId 是产生该边的业务事件（申请/交易/审批）标识。 */
    public GraphEdge append(String srcType, String srcId, String dstType, String dstId,
                            String relType, double weight, String sourceEventId) {
        GraphEdge edge = new GraphEdge(srcType, srcId, dstType, dstId, relType, weight, Instant.now());
        String srcKey = key(srcType, srcId);
        String dstKey = key(dstType, dstId);
        edges.add(edge);
        outEdges.computeIfAbsent(srcKey, k -> new CopyOnWriteArrayList<>()).add(edge);
        inEdges.computeIfAbsent(dstKey, k -> new CopyOnWriteArrayList<>()).add(edge);
        // 来源入链：定位键 = 边源节点；负载 = 边五元组 + 来源事件
        audit.record(AuditEvent.EventType.GRAPH_EDGE_APPENDED, srcId,
                new AuditEvent.GraphEdgeAppendedSnapshot(srcKey, dstKey, relType, weight, sourceEventId));
        return edge;
    }

    /** 某节点的相邻边（双向——BFS 扩展用）。 */
    public List<GraphEdge> adjacent(String nodeType, String nodeId) {
        String k = key(nodeType, nodeId);
        List<GraphEdge> both = new ArrayList<>(outEdges.getOrDefault(k, List.of()));
        both.addAll(inEdges.getOrDefault(k, List.of()));
        return both;
    }

    /** 全量边（预筛/列表出口用，不可变快照）。 */
    public List<GraphEdge> all() {
        return List.copyOf(edges);
    }

    static String key(String type, String id) {
        return type + ":" + id;
    }
}
```

`demo/demo06/controller/FraudGraphController.java`（薄壳：只转发；步骤 3 类尾追加子图查询）：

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

/** 反欺诈图出口（/demo06/fraud/graph）：插边为演示/联调用，生产由申请/交易管线在业务事件点调用。 */
@RestController
@RequestMapping("/demo06/fraud/graph")
public class FraudGraphController {

    private final GraphStore graphStore;

    public FraudGraphController(GraphStore graphStore) {
        this.graphStore = graphStore;
    }

    /** 插边请求：weight/sourceEventId 可缺省（缺省按 1.0 / MANUAL）。 */
    public record EdgeRequest(String srcType, String srcId, String dstType, String dstId,
                              String relType, Double weight, String sourceEventId) {}

    @PostMapping("/edges")
    public GraphEdge addEdge(@RequestBody EdgeRequest req) {
        return graphStore.append(req.srcType(), req.srcId(), req.dstType(), req.dstId(),
                req.relType(), req.weight() == null ? 1.0 : req.weight(),
                req.sourceEventId() == null ? "MANUAL" : req.sourceEventId());
    }

    @GetMapping("/edges")
    public List<GraphEdge> edges() {
        return graphStore.all();
    }
}
```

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

#### 失败排查

404 → Controller 没被扫到（启动类是否在 `demo.demo06` 包根）或路由漏 `/demo06/fraud` 前缀；size 不是 2 → `append` 里 `audit.record(...)` 那行漏写（边进了图但没留痕）。

---

### 步骤 3：三跳子图查询（BFS 限深 + visited 防环）

**三问**：①它是干什么的——`GraphQueryService.expandSubgraph` 从种子节点做宽度优先扩展，深度 ≤ maxHops，返回可达节点与途经边——这是图谱 Agent 工具（步骤 7）与人工排查共用的只读取数口；②为什么此刻需要——步骤 4 的预筛用全图分量，但调查与归因需要"从某个主体出发看它的关联网"，子图查询是调查视角的最小取数单元；③为什么这么写——**visited 集合防环**：图里天然有环（A 用 DEV-1、DEV-1 又被 A 用——重复边/双向边），无限扩展会死循环；跳数按边计（种子为第 0 跳），与生产态递归 CTE 的 `lvl < N` 语义一致（§5）。节点/边统一序列化为人类可读串（`TYPE:ID`、`src -REL-> dst`），LLM 归因与 HTTP 响应共用同一形态。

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

/** 关系图查询（只读——调查类取数最小权限，ADR-135）。实体标识全部为假名，图数据本身不含明文 PII。 */
@Service
public class GraphQueryService {

    private final GraphStore graphStore;

    public GraphQueryService(GraphStore graphStore) {
        this.graphStore = graphStore;
    }

    /** 三跳（可调）关联子图：BFS 限深扩展，visited 防环。返回节点串与边串（人类可读形态）。 */
    public SubGraph expandSubgraph(String seedType, String seedId, int maxHops) {
        String seedKey = GraphStore.key(seedType, seedId);
        Set<String> visited = new HashSet<>();
        visited.add(seedKey);
        Deque<String> frontier = new ArrayDeque<>();
        frontier.add(seedKey);
        Set<String> nodes = new LinkedHashSet<>();
        nodes.add(seedKey);
        Set<String> edgeLines = new LinkedHashSet<>();   // 同一条边会从两端各枚举一次——去重
        for (int level = 0; level < maxHops && !frontier.isEmpty(); level++) {
            Deque<String> next = new ArrayDeque<>();
            while (!frontier.isEmpty()) {
                String cur = frontier.poll();
                for (GraphEdge e : graphStore.adjacent(typeOf(cur), idOf(cur))) {
                    String other = e.srcType().equals(typeOf(cur)) && e.srcId().equals(idOf(cur))
                            ? GraphStore.key(e.dstType(), e.dstId())
                            : GraphStore.key(e.srcType(), e.srcId());
                    edgeLines.add(edgeLine(e));
                    if (visited.add(other)) {
                        next.add(other);
                    }
                }
            }
            nodes.addAll(next);
            frontier = next;
        }
        return new SubGraph(List.copyOf(nodes), List.copyOf(edgeLines));
    }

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

    /** 子图快照（给图谱 Agent 与 LLM 归因消费）。 */
    public record SubGraph(List<String> nodes, List<String> edges) {}
}
```

在 `demo/demo06/controller/FraudGraphController.java` 做两处增量：**import 区追加** `demo.demo06.service.GraphQueryService`、`org.springframework.web.bind.annotation.PathVariable`、`org.springframework.web.bind.annotation.RequestParam`；**构造器整方法替换为**（新增注入子图查询）：

```java
    private final GraphStore graphStore;
    private final GraphQueryService graphQueryService;   // 本步新增

    public FraudGraphController(GraphStore graphStore, GraphQueryService graphQueryService) {
        this.graphStore = graphStore;
        this.graphQueryService = graphQueryService;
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

**✅ 立即验证**（沿用步骤 2 的两条边；若中途重启过应用，先重灌步骤 2 的两条插边）：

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

#### 失败排查

查询挂死不返回 → `visited.add(other)` 那行漏写（环把 BFS 打成死循环）；hops 改 0 仍返回邻居 → level 循环边界写错（0 跳应只返回种子自身）。

---

### 步骤 4：统计预筛（连通分量 + 密度阈值）+ scan 出口

**三问**：①它们是干什么的——`CommunityDetector` 是"快通道"：用并查集把图聚成连通分量，分量内主体数 ≥ 阈值且边密度 ≥ 阈值即为候选团伙（确定性、毫秒级、可解释）；`FraudScanService` 串"取全图 → 预筛 → 出候选"；`FraudScanController` 是扫描出口；②为什么此刻需要——图仓与子图查询已立（步骤 2/3），"从边到候选团伙"是 LLM 归因（步骤 5）的准入条件：没有统计预筛，LLM 要对着全图瞎猜，又慢又不可控；③为什么这么写——并查集近 O(n) 且代码短（连通分量标准解）；阈值外置配置（`@Value` 带默认值，与 04 篇 `risk.prompt-version` 同款纪律），**学习态默认 3 主体/0.5 密度让演示拓扑可命中**（生产建议 5 主体，改配置不改代码）；密度 = 分量边数/节点数（平均连接强度），主体数与密度双门槛拦"一个人自己转钱"这类单点分量。scan 是纯读操作不入链（候选不是事实，开案/归档才是动作——步骤 6 才落链）。

`src/main/resources/application-demo06.yaml` **末尾追加**（本步新增；阈值外置，生产调参不改代码）：

```yaml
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

/** 统计预筛（快通道）：连通分量 + 主体数/密度双阈值，确定性产出候选团伙。 */
@Service
public class CommunityDetector {

    private final int minSubjects;
    private final double minDensity;

    public CommunityDetector(@Value("${risk.fraud.min-subjects:3}") int minSubjects,
                             @Value("${risk.fraud.min-density:0.5}") double minDensity) {
        this.minSubjects = minSubjects;
        this.minDensity = minDensity;
    }

    /** 候选分量：componentId/主体假名/节点键/边集/密度（edgeCount/nodeCount）。 */
    public record Component(int componentId, List<String> subjects, List<String> nodeKeys,
                            List<GraphEdge> edges, int edgeCount, double density) {}

    public List<Component> detect(List<GraphEdge> edges) {
        Map<String, String> parent = new HashMap<>();
        for (GraphEdge e : edges) {
            String a = GraphStore.key(e.srcType(), e.srcId());
            String b = GraphStore.key(e.dstType(), e.dstId());
            parent.putIfAbsent(a, a);
            parent.putIfAbsent(b, b);
            union(parent, a, b);
        }
        Map<String, List<GraphEdge>> byRoot = new HashMap<>();
        for (GraphEdge e : edges) {
            byRoot.computeIfAbsent(find(parent, GraphStore.key(e.srcType(), e.srcId())),
                    k -> new ArrayList<>()).add(e);
        }
        List<Component> result = new ArrayList<>();
        int id = 0;
        for (List<GraphEdge> compEdges : byRoot.values()) {
            TreeSet<String> nodes = new TreeSet<>();
            compEdges.forEach(e -> {
                nodes.add(GraphStore.key(e.srcType(), e.srcId()));
                nodes.add(GraphStore.key(e.dstType(), e.dstId()));
            });
            List<String> subjects = nodes.stream().filter(k -> k.startsWith("SUBJECT:")).toList();
            double density = (double) compEdges.size() / nodes.size();
            if (subjects.size() >= minSubjects && density >= minDensity) {
                result.add(new Component(++id, subjects, List.copyOf(nodes), compEdges,
                        compEdges.size(), density));
            }
        }
        return result;
    }

    private void union(Map<String, String> parent, String a, String b) {
        parent.put(find(parent, a), find(parent, b));
    }

    private String find(Map<String, String> parent, String x) {
        while (!parent.get(x).equals(x)) {
            parent.put(x, parent.get(parent.get(x)));   // 路径折半压缩
            x = parent.get(x);
        }
        return x;
    }
}
```

`demo/demo06/service/FraudScanService.java`（单实现直接写类；步骤 5/6 会整类替换两次——归因、开案逐步接入）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/** 反欺诈扫描（v1：纯统计预筛——候选不是事实，不入链；开案/归档才是动作，步骤 6 落链）。 */
@Service
public class FraudScanService {

    private final GraphStore graphStore;
    private final CommunityDetector detector;

    public FraudScanService(GraphStore graphStore, CommunityDetector detector) {
        this.graphStore = graphStore;
        this.detector = detector;
    }

    /** 候选视图（对 HTTP 的窄投影：不带边集全量，字段序稳定）。 */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density) {}

    public record ScanSummary(List<CandidateView> candidates, Instant scannedAt) {}

    public ScanSummary scan() {
        List<CandidateView> candidates = detector.detect(graphStore.all()).stream()
                .map(c -> new CandidateView(c.componentId(), c.subjects(), c.nodeKeys(),
                        c.edgeCount(), c.density()))
                .toList();
        return new ScanSummary(candidates, Instant.now());
    }
}
```

`demo/demo06/controller/FraudScanController.java`（薄壳：只转发；步骤 6/8/9/10 类尾逐步追加案件端点）：

```java
package demo.demo06.controller;

import demo.demo06.service.FraudScanService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反欺诈扫描与案件出口（/demo06/fraud），薄壳随步骤生长。 */
@RestController
@RequestMapping("/demo06/fraud")
public class FraudScanController {

    private final FraudScanService scanService;

    public FraudScanController(FraudScanService scanService) {
        this.scanService = scanService;
    }

    @PostMapping("/scan")
    public FraudScanService.ScanSummary scan() {
        return scanService.scan();
    }
}
```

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

#### 失败排查

candidates 为空 → 阈值过严（`risk.fraud.min-density` 调到 0.5 以下再试）或拓扑边灌漏（`GET /demo06/fraud/graph/edges | grep -c USES_DEVICE` 应为 7）；E 混进候选 → `subjects.size() >= minSubjects` 过滤条件漏写。

---

### 步骤 5：LLM 归因（GangHypothesis）接入 scan

**三问**：①它们是干什么的——`GangHypothesis` 是归因的**结构化产物契约**（是否成立/团伙类型/证据/证据缺口/置信度）；`GangAttributionService` 把候选子图交给 LLM 做归因——"慢通道"：只有统计预筛命中的分量才花这一次 LLM 调用；`FraudScanService` 整类替换接入归因，scan 响应每候选带假说；②为什么此刻需要——步骤 4 产出的候选是"统计上可疑"，监管口径必须回答"为什么可疑"——归因假说就是候选团伙的**解释**，没有它开案（步骤 6）没有依据；③为什么这么写——**entity(Class) 结构化输出**（01 篇同款 API）+ **boundedElastic 桥接**（阻塞 LLM 调用不占 EventLoop）；System Prompt 两条硬规则：每条 evidence 必须引用子图中的具体节点/边（防臆造——证据可核对），证据不足时 plausible=false 并列出 missingEvidence（把"不确定"变成可行动的调查方向，而不是硬猜一个结论）；假说**此刻不入链**——它还是判断，步骤 6 的开案/归档动作才落链。

`demo/demo06/service/GangHypothesis.java`：

```java
package demo.demo06.service;

import java.util.List;

/** 团伙假说：LLM 归因的结构化产物（证据必须指向子图中的具体节点/边，禁止臆造）。 */
public record GangHypothesis(
        boolean plausible,
        String gangType,              // 设备农场 / 资金闭环 / 材料造假互助
        List<String> evidence,        // 引用子图节点/边的证据描述
        List<String> missingEvidence, // 证据缺口（下一步调查方向）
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

    private static final String SYSTEM_PROMPT = """
            你是反欺诈分析师。根据关联子图判断是否存在欺诈团伙。
            规则：
            1. 每条 evidence 必须引用子图中具体的节点或边（原样引用节点串/边串），禁止臆造
            2. 证据不足时 plausible 给 false，并把缺口写进 missingEvidence（下一步调查方向）
            3. gangType 只能是：设备农场 / 资金闭环 / 材料造假互助
            """;

    private final ChatClient chatClient;

    public GangAttributionService(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    public Mono<GangHypothesis> attribute(GraphQueryService.SubGraph subGraph) {
        return Mono.fromCallable(() -> chatClient.prompt()
                        .system(SYSTEM_PROMPT)
                        .user("子图节点：" + subGraph.nodes() + "\n子图边：" + subGraph.edges())
                        .call()
                        .entity(GangHypothesis.class))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo06/service/FraudScanService.java`（**整类替换为**：候选逐个接归因，scan 变慢通道端点；标注「本步新增」归因部分；`Mono.zip` 并行归因各候选）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/** 反欺诈扫描（v2：统计预筛 + LLM 归因——假说随候选返回，动作入链在步骤 6）。 */
@Service
public class FraudScanService {

    private final GraphStore graphStore;
    private final CommunityDetector detector;
    private final GangAttributionService attribution;   // 本步新增

    public FraudScanService(GraphStore graphStore, CommunityDetector detector,
                            GangAttributionService attribution) {
        this.graphStore = graphStore;
        this.detector = detector;
        this.attribution = attribution;
    }

    /** 候选视图（本步新增 hypothesis 字段——归因假说随候选返回）。 */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density, GangHypothesis hypothesis) {}

    public record ScanSummary(List<CandidateView> candidates, Instant scannedAt) {}

    public Mono<ScanSummary> scan() {
        List<CommunityDetector.Component> components = detector.detect(graphStore.all());
        return Flux.fromIterable(components)
                .flatMap(c -> attribution.attribute(toSubGraph(c))
                        .map(h -> toView(c, h)))            // 多候选并行归因（IO 型，EventLoop 安全）
                .collectSortedList(Comparator.comparingInt(CandidateView::componentId))
                .map(views -> new ScanSummary(views, Instant.now()));
    }

    private CandidateView toView(CommunityDetector.Component c, GangHypothesis h) {
        return new CandidateView(c.componentId(), c.subjects(), c.nodeKeys(),
                c.edgeCount(), c.density(), h);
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

同时 `demo/demo06/controller/FraudScanController.java` 的 `scan()` 方法**整方法替换为**（scan 从同步变异步 Mono——归因含 LLM 秒级调用）：

```java
    @PostMapping("/scan")
    public Mono<FraudScanService.ScanSummary> scan() {
        return scanService.scan();
    }
```

并在 **import 区追加** `reactor.core.publisher.Mono`。

**✅ 立即验证**（沿用步骤 4 的 7 条边；若中途重启过应用，先重灌再继续；LLM 输出内容因模型而异，结构必须一致）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/scan"
# 预期输出（结构：每候选带 hypothesis；plausible/evidence 文案因模型而异——设备共享型拓扑通常归因为设备农场）：
# {"candidates":[{"componentId":1,"subjects":["SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"nodeKeys":["DEVICE:DEV-1","DEVICE:DEV-2","DEVICE:DEV-3","SUBJECT:PSEUDO-A","SUBJECT:PSEUDO-B","SUBJECT:PSEUDO-C","SUBJECT:PSEUDO-D"],"edgeCount":7,"density":1.0,"hypothesis":{"plausible":true,"gangType":"设备农场","evidence":["SUBJECT:PSEUDO-A -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-1","SUBJECT:PSEUDO-B -USES_DEVICE-> DEVICE:DEV-3","SUBJECT:PSEUDO-C -USES_DEVICE-> DEVICE:DEV-3"],"missingEvidence":[],"confidence":0.8}}],"scannedAt":"2026-09-06T10:08:00Z"}

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（归因是判断不是动作，仍不入链）：
# {"intact":true,"brokenAtSeq":-1,"size":7}
```

#### 失败排查

500 且日志有 JSON 解析错 → `GangHypothesis` 字段名与 LLM 输出键不一致（entity 反序列化按名匹配）；evidence 出现子图里不存在的节点 → System Prompt 规则 1 被弱化（臆造证据必须拦在提示词层）；响应秒回且 hypothesis 为 null → `attribution.attribute(...)` 的返回值没接进 `map`。

---

### 步骤 6：案件契约与开案触发（开案/归档入链）+ 案件列表

**三问**：①它们是干什么的——`GangCase` 是调查案件契约（含状态机 `CaseStatus`，与 §3.4 状态图一一对应）；`GangCaseStore` 是学习态内存案件库；`CaseOpeningService` 是开案触发的业务落点：归因成立 → 开案（OPEN）+ `INVESTIGATION` 事件入链，不成立 → 归档且理由入链（**归档分支也不能无痕**——"预筛命中却无下文"在监管问询时是空窗）；`FraudScanService` 再次整类替换把开案串进 scan，`FraudScanController` 类尾追加案件查询出口；②为什么此刻需要——步骤 5 的假说已产出，"假说成立之后呢"必须有一个可查询、可留痕的载体，案件就是会签（步骤 8）、定性（步骤 9）、名单标记（步骤 10）的全部后续动作的挂靠点；③为什么这么写——**record + store 重建实现状态流转**（record 不可变，`updateStatus` 重建整个 record——状态变更本身就是一条新事实，没有"原地改字段"的暗箱）；归档走 `Mono.empty()`——候选被否决不是错误，不开案，但归档动作必须入链；开案定位键 = 案件号（`GC-` 前缀），后续回放 `/demo06/audit/replay/GC-xxx` 一键串起该案件全部事件。

`demo/demo06/service/GangCase.java`：

```java
package demo.demo06.service;

import java.time.Instant;
import java.util.List;

/** 团伙调查案件：统计预筛 + 归因成立后开案，进入三 Agent 会签（步骤 8）与人工定性（步骤 9）。 */
public record GangCase(
        String caseId,
        List<String> memberSubjects,   // 分量内主体假名清单（SUBJECT:PSEUDO-N 形态，无明文 PII）
        String subgraphSummary,        // 子图摘要（节点/边计数；全文经调查工具取数）
        GangHypothesis hypothesis,     // 开案依据：LLM 归因假说
        CaseStatus status,
        Instant openedAt
) {
    /** 案件状态机（§3.4）：枚举只增不改（审计链按名序列化）。 */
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

/** 内存案件库（学习态）：开案/状态流转的唯一存储。生产态换 JDBC 落库（§5），方法签名不变。 */
@Service
public class GangCaseStore {

    private final Map<String, GangCase> cases = new ConcurrentHashMap<>();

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

    /** 状态流转：record 重建（不可变契约下的状态变更——新状态是一条新事实）。 */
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

    private final GangAttributionService attribution;
    private final GangCaseStore store;
    private final AuditHashChain audit;

    public CaseOpeningService(GangAttributionService attribution, GangCaseStore store,
                              AuditHashChain audit) {
        this.attribution = attribution;
        this.store = store;
        this.audit = audit;
    }

    /** 归因成立 → 开案（OPEN，进三路会签）；不成立 → 归档入链后返回空流。 */
    public Mono<GangCase> openIfPlausible(List<String> memberSubjects,
                                          GraphQueryService.SubGraph subGraph) {
        return attribution.attribute(subGraph)
                .flatMap(hypothesis -> {
                    if (!hypothesis.plausible()) {
                        audit.record(AuditEvent.EventType.INVESTIGATION,
                                memberSubjects.isEmpty() ? "UNKNOWN" : memberSubjects.getFirst(),
                                new AuditEvent.InvestigationSnapshot("ARCHIVED",
                                        "归因不成立，缺口：" + String.join("；", hypothesis.missingEvidence()),
                                        memberSubjects));
                        return Mono.empty();
                    }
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
    private final CaseOpeningService opening;   // 本步新增：开案触发取代直接归因

    public FraudScanService(GraphStore graphStore, CommunityDetector detector,
                            CaseOpeningService opening) {
        this.graphStore = graphStore;
        this.detector = detector;
        this.opening = opening;
    }

    /** 候选视图（hypothesis 沿用步骤 5；caseId 为归因成立时开出的案件号，否则 null）。 */
    public record CandidateView(int componentId, List<String> subjects, List<String> nodeKeys,
                                int edgeCount, double density, GangHypothesis hypothesis,
                                String caseId) {}

    public record ScanSummary(List<CandidateView> candidates, int casesOpened,
                              int archived, Instant scannedAt) {}

    public Mono<ScanSummary> scan() {
        List<CommunityDetector.Component> components = detector.detect(graphStore.all());
        return Flux.fromIterable(components)
                .flatMap(c -> opening.openIfPlausible(c.subjects(), toSubGraph(c))
                        .map(gangCase -> toView(c, gangCase.hypothesis(), gangCase.caseId()))
                        .switchIfEmpty(Mono.defer(() -> Mono.just(toView(c, null, null)))))
                .collectSortedList(Comparator.comparingInt(CandidateView::componentId))
                .map(views -> new ScanSummary(views,
                        (int) views.stream().filter(v -> v.caseId() != null).count(),
                        (int) views.stream().filter(v -> v.hypothesis() != null && !v.hypothesis().plausible()).count(),
                        Instant.now()));
    }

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
    private final GangCaseStore caseStore;   // 本步新增

    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore) {
        this.scanService = scanService;
        this.caseStore = caseStore;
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

**✅ 立即验证**（沿用步骤 4/5 的 7 条边；归因成立与否因模型而异，两种分叉都已给出预期）：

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

#### 失败排查

cases 为空且 archived=0 → `openIfPlausible` 的空流分支没接 `switchIfEmpty`（候选被静默吞掉——这正是 ADR-134 要防的无痕）；verify size 仍 7 → 开案/归档两条 `audit.record(...)` 漏写其一。

---

### 步骤 7：三个调查工具 + 三 Agent 装配（工具面即权限面）

**三问**：①它们是干什么的——三个 `@Tool` 工具类各属一个调查视角：图谱 Agent 查子图（复用步骤 3 的 `GraphQueryService`）、行为 Agent 查滑动窗口特征（**真复用 09 篇 `SlidingWindowFeatureService`**——不是演示桩，09 篇灌过的事件这里直接可查）、情报 Agent 查黑名单（本迭代没有案件库存储，演示桩标注 + record 序列化返回，生产态接库）；`InvestigationAgentConfig` 把三个工具对象各暴露成一个 `MethodToolCallbackProvider`，再各装配一个独立 `ChatClient` Bean（视角写在 System Prompt、工具面写在 defaultToolCallbacks——**工具面即权限面**）；②为什么此刻需要——步骤 6 已有案件，步骤 8 的会签编排要注入三个"成品 Agent"，装配必须先于编排；③为什么这么写——**三个独立 ChatClient Bean + @Qualifier 注入**（03 篇 `finalReviewChatClient` 先例：容器内多 ChatClient Bean 并存，注入处一律 @Qualifier 消歧）；工具挂载用 `defaultToolCallbacks(provider)`——javap 实证的 2.0.0 真实重载（`defaultTools(Object...)` 收 @Tool 标注 POJO，provider 要走 `defaultToolCallbacks(ToolCallbackProvider...)`，类型直达不靠运行时嗅探）；**调查类工具全部只读**（ADR-135：Agent 被注入利用时爆炸半径最小化，写动作统一走危险工具审批——步骤 10）；`ChatClientAutoConfiguration` 不自动收集容器内 provider（javap 实证其 `chatClientBuilder` 只注入 ChatModel/Observation 相关），所以每个 Agent 的工具面精确等于它挂载的 provider，互不越界。

`demo/demo06/tool/GraphInvestigationTools.java`：

```java
package demo.demo06.tool;

import demo.demo06.service.GraphQueryService;
import demo.demo06.service.GraphQueryService.SubGraph;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 图谱 Agent 的工具（全部只读——调查类工具最小权限，ADR-135）。 */
@Component
public class GraphInvestigationTools {

    private final GraphQueryService graphQueryService;

    public GraphInvestigationTools(GraphQueryService graphQueryService) {
        this.graphQueryService = graphQueryService;
    }

    @Tool(name = "expand_subgraph",
          description = "查询某主体的三跳关联子图（只读）：节点类型与边语义，用于团伙关联分析。")
    public SubGraph expandSubgraph(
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

/** 行为 Agent 的工具：复用 v8 滑动窗口特征（只读快照，09 篇灌过的事件这里直接可查）。 */
@Component
public class BehaviorInvestigationTools {

    private final SlidingWindowFeatureService features;
    private final ObjectMapper objectMapper;

    public BehaviorInvestigationTools(SlidingWindowFeatureService features, ObjectMapper objectMapper) {
        this.features = features;
        this.objectMapper = objectMapper;
    }

    @Tool(name = "query_behavior_features",
          description = "查询某主体的行为特征画像（只读）：近 1/10/60 分钟事件数、1 小时设备数、10 分钟金额合计。")
    public String queryBehaviorFeatures(
            @ToolParam(description = "主体假名标识（如 PSEUDO-A）") String subjectId) {
        return writeJson(features.snapshot(subjectId));
    }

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

/** 情报 Agent 的工具：历史黑名单与案件库检索（只读）。 */
@Component
public class IntelInvestigationTools {

    /** 情报命中视图（演示桩的返回契约——生产态换真实检索结果，record 字段即接口）。 */
    public record IntelHit(String keyword, int blacklistHits, int similarCases) {}

    private final ObjectMapper objectMapper;

    public IntelInvestigationTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Tool(name = "search_intel",
          description = "检索内部黑名单与历史反欺诈案件（只读）：按主体/设备/账号假名匹配。")
    public String searchIntel(
            @ToolParam(description = "检索关键词（假名标识或团伙类型）") String keyword) {
        // 【演示桩】返回固定演示数据，非真实查询。生产实现：接黑名单库/历史案件库检索服务，
        // 接入前必须先落案件检索服务再替换本方法体（record 契约不变）。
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

`demo/demo06/config/InvestigationAgentConfig.java`（**本篇核心**，整类一次给出；步骤 10 类尾追加名单标记工具的 provider Bean）：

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

    private static final String COMMON_RULE = """
            你是反欺诈调查员，从你的专属视角调查候选团伙。
            规则：
            1. 结论只引用你的工具返回的证据，禁止编造；证据不足写进 missingEvidence
            2. 你没有定性权——只产出调查报告，不做 CONFIRMED/DISMISSED 结论
            """;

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

    @Bean
    public ChatClient fraudGraphAgent(ChatClient.Builder builder,
            @Qualifier("graphInvestigationToolsProvider") MethodToolCallbackProvider provider) {
        return builder.defaultSystem("你的视角：关系图（设备/账号/资金关联）。" + COMMON_RULE)
                .defaultToolCallbacks(provider)   // 2.0.0 真实重载：defaultToolCallbacks(ToolCallbackProvider...)
                .build();
    }

    @Bean
    public ChatClient fraudBehaviorAgent(ChatClient.Builder builder,
            @Qualifier("behaviorInvestigationToolsProvider") MethodToolCallbackProvider provider) {
        return builder.defaultSystem("你的视角：行为序列（频次/设备/渠道）。" + COMMON_RULE)
                .defaultToolCallbacks(provider)
                .build();
    }

    @Bean
    public ChatClient fraudIntelAgent(ChatClient.Builder builder,
            @Qualifier("intelInvestigationToolsProvider") MethodToolCallbackProvider provider) {
        return builder.defaultSystem("你的视角：历史情报（黑名单/历史案件）。" + COMMON_RULE)
                .defaultToolCallbacks(provider)
                .build();
    }
}
```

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

#### 失败排查

启动报 `NoUniqueBeanDefinitionException` → 某 ChatClient 注入处缺 @Qualifier（容器内已有 03 篇终审 + 本篇三个调查共 4 个 ChatClient Bean，按类型注入必须消歧）；启动报工具相关错 → provider Bean 的 `toolObjects(...)` 漏传工具对象。

---

### 步骤 8：调查报告契约 + 三路会签编排（聚合不投票）

**三问**：①它们是干什么的——`InvestigationReport` 是三 Agent 的统一产出契约（视角/是否支持假说/发现/证据缺口/置信度）；`InvestigationOrchestrator` 用 `Mono.zip` 三路并行调查、把三份报告聚合成 `JointReport`（一致点 + 分歧清单）并整体入链；`FraudScanController` 类尾追加 investigate 端点；②为什么此刻需要——案件已开（步骤 6）、Agent 已装配（步骤 7），"开案之后查什么、谁来查、结论给谁"就是会签这一步；③为什么这么写——**三路 `Mono.fromCallable + boundedElastic`**（每次 LLM 调用是秒级阻塞操作，不占 EventLoop）；`Mono.zip` 汇合（三路都完成才聚合——会签要的是齐套意见，缺一路就是证据缺口，`zip` 的"任一失败即整体失败"语义恰好符合"报告必须三份齐全"的验收口径）；**perspective 由编排器重建覆盖**（LLM 自己填视角字段不可靠，record 重建保证三份报告视角标注与注入的 Agent 一致）；**聚合只呈现不裁决**（ADR-134）：`allSupport` 与分歧清单是给调查员的整理材料，不是结论——三票一致也可能是三份报告引用了同一份被污染的数据。

`demo/demo06/service/InvestigationReport.java`：

```java
package demo.demo06.service;

import java.util.List;

/** 调查报告：三个 Agent 的统一产出契约（会签的输入）。 */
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

/**
 * 调查编排器：三路并行（Mono.zip）+ 会签聚合。
 * 聚合只整理一致/分歧，不投票、不定罪（ADR-134）；报告整体入链（REPORT_FILED）。
 */
@Service
public class InvestigationOrchestrator {

    private final ChatClient graphAgent;
    private final ChatClient behaviorAgent;
    private final ChatClient intelAgent;
    private final GangCaseStore caseStore;
    private final AuditHashChain audit;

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

    /** 会签产物：三份报告 + 一致性 + 分歧清单——提交人工定性。 */
    public record JointReport(String caseId, List<InvestigationReport> reports,
                              boolean allSupport, List<String> divergences) {}

    public Mono<JointReport> investigate(String caseId) {
        GangCase gangCase = caseStore.find(caseId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + caseId));
        String brief = "案件：" + caseId
                + "\n待验证假说：" + gangCase.hypothesis().gangType()
                + "\n成员：" + gangCase.memberSubjects()
                + "\n调用你的专属工具收集证据后，输出调查报告。";
        Mono<InvestigationReport> graph = run(graphAgent, "GRAPH", brief);
        Mono<InvestigationReport> behavior = run(behaviorAgent, "BEHAVIOR", brief);
        Mono<InvestigationReport> intel = run(intelAgent, "INTEL", brief);
        return Mono.zip(graph, behavior, intel)
                .map(t -> file(gangCase, aggregate(t.getT1(), t.getT2(), t.getT3())));
    }

    private Mono<InvestigationReport> run(ChatClient agent, String perspective, String brief) {
        return Mono.fromCallable(() -> agent.prompt()
                        .user(brief)
                        .call()
                        .entity(InvestigationReport.class))
                .subscribeOn(Schedulers.boundedElastic())
                .map(r -> new InvestigationReport(perspective, r.supportsHypothesis(),
                        r.findings(), r.missingEvidence(), r.confidence()));
    }

    /** 会签聚合：allSupport 与分歧清单是给调查员的整理材料，不是结论（ADR-134）。 */
    private JointReport aggregate(InvestigationReport a, InvestigationReport b, InvestigationReport c) {
        List<InvestigationReport> reports = List.of(a, b, c);
        boolean allSupport = reports.stream().allMatch(InvestigationReport::supportsHypothesis);
        List<String> divergences = allSupport ? List.of()
                : reports.stream()
                        .map(r -> r.perspective() + " 视点："
                                + (r.supportsHypothesis() ? "支持假说" : "不支持假说")
                                + "（置信 " + r.confidence() + "）")
                        .toList();
        return new JointReport(null, reports, allSupport, divergences);
    }

    /** 报告入链后回填案件号（REPORT_FILED——会签产物可回放）。 */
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
    private final InvestigationOrchestrator orchestrator;   // 本步新增

    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore,
                               InvestigationOrchestrator orchestrator) {
        this.scanService = scanService;
        this.caseStore = caseStore;
        this.orchestrator = orchestrator;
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

**✅ 立即验证**（沿用步骤 6 的 7 条边与案件；若中途重启过应用，先重灌 7 条边、再 scan 开案拿到新 caseId。三 Agent 报告内容因模型而异，结构与自洽性必须一致）：

```bash
curl -s -X POST "http://localhost:8081/demo06/fraud/cases/GC-3f2a91c4/investigate"
# 预期输出（三视角报告齐全；perspective 由编排器盖戳；allSupport 与 divergences 自洽——
# allSupport=true 时 divergences 必为空，false 时必含三行立场）：
# {"caseId":"GC-3f2a91c4","reports":[{"perspective":"GRAPH","supportsHypothesis":true,"findings":["4 个主体经 DEV-1/DEV-3/DEV-2 桥接成单一分量"],"missingEvidence":[],"confidence":0.85},{"perspective":"BEHAVIOR","supportsHypothesis":true,"findings":["PSEUDO-A 近 1 分钟 2 笔交易、1 台设备"],"missingEvidence":["其余成员无流式事件，窗口特征为空"],"confidence":0.6},{"perspective":"INTEL","supportsHypothesis":false,"findings":["历史案件命中 1 起"],"missingEvidence":["黑名单库未接入，命中为演示数据"],"confidence":0.4}],"allSupport":false,"divergences":["GRAPH 视点：支持假说（置信 0.85）","BEHAVIOR 视点：支持假说（置信 0.6）","INTEL 视点：不支持假说（置信 0.4）"]}

curl -s http://localhost:8081/demo06/audit/verify
# 预期输出（会签报告入链 REPORT_FILED，在上一步基础上 +1）：
# {"intact":true,"brokenAtSeq":-1,"size":9}
```

#### 失败排查

响应卡死或超时 → 某一路 `Mono.fromCallable` 漏 `subscribeOn(boundedElastic)`（LLM 阻塞占满 EventLoop）；perspective 出现 LLM 自填值（如"关系图专家"）→ `run` 里的 record 重建覆盖漏写；allSupport=false 但 divergences 为空 → `aggregate` 的三元分支写反。

---

### 步骤 9：人工定性（状态守卫 + 入链）

**三问**：①它是干什么的——`GangCaseService.decide` 是定性业务的落点：调查员看完会签报告，对 OPEN 案件做 CONFIRMED（定性确认）或 DISMISSED（排除）的人工决定，状态流转 + 决定入链；`FraudScanController` 类尾追加 decision 端点；②为什么此刻需要——会签报告（步骤 8）是定性的输入材料，定性是名单标记（步骤 10）的前置状态（只有 CONFIRMED 案件才能发起名单标记）；③为什么这么写——**定性不进审批闸门**：定性是内部调查结论（ADR-134 定性权在人——人已经在这里了，再让人审批人自己的决定是形式主义）；**名单标记才进闸门**（对外危险动作，步骤 10）。**状态守卫**：非 OPEN 案件拒绝定性（重复定性/对已定性案件翻案都必须显式走 CANCELLED 流程，不许静默覆盖——record 重建让每次状态变更是新事实，守卫让变更路径唯一）；decision 用 switch 白名单穷尽（CONFIRMED/DISMISSED 之外的值显式报错，不静默吞）。

`demo/demo06/service/GangCaseService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import org.springframework.stereotype.Service;

/** 人工定性业务：OPEN 案件的 CONFIRMED/DISMISSED 决定（状态守卫 + 入链；ADR-134 定性权在人）。 */
@Service
public class GangCaseService {

    private final GangCaseStore caseStore;
    private final AuditHashChain audit;

    public GangCaseService(GangCaseStore caseStore, AuditHashChain audit) {
        this.caseStore = caseStore;
        this.audit = audit;
    }

    /** 定性请求体（decision 只接受 CONFIRMED / DISMISSED——白名单穷尽）。 */
    public record DecisionRequest(String decision, String investigator, String reason) {}

    public GangCase decide(String caseId, DecisionRequest req) {
        GangCase gangCase = caseStore.find(caseId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + caseId));
        if (gangCase.status() != GangCase.CaseStatus.OPEN) {
            throw new IllegalStateException("案件不在 OPEN 状态，当前：" + gangCase.status() + "——翻案走 CANCELLED 流程");
        }
        GangCase.CaseStatus next = switch (req.decision()) {
            case "CONFIRMED" -> GangCase.CaseStatus.CONFIRMED;
            case "DISMISSED" -> GangCase.CaseStatus.DISMISSED;
            default -> throw new IllegalArgumentException("decision 只接受 CONFIRMED / DISMISSED");
        };
        caseStore.updateStatus(caseId, next);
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
    private final GangCaseService caseService;   // 本步新增

    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore,
                               InvestigationOrchestrator orchestrator, GangCaseService caseService) {
        this.scanService = scanService;
        this.caseStore = caseStore;
        this.orchestrator = orchestrator;
        this.caseService = caseService;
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

**✅ 立即验证**（沿用步骤 8 的案件；定性决定与理由可自定义）：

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

#### 失败排查

重复定性返回 200 → 状态守卫漏写（非 OPEN 直接放行——翻案无痕是合规事故）；400 → decision 拼写不在白名单（switch default 生效，属预期行为）。

---

### 步骤 10：名单标记工具化进审批闸门（HITL 升级）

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

    /** 执行回执（返回给 LLM 的确认信息——成员数而非名单本体）。 */
    public record DesignationResult(String caseId, String status, int memberCount) {}

    private final GangCaseStore caseStore;
    private final AuditHashChain audit;
    private final ObjectMapper objectMapper;

    public GangDesignationTools(GangCaseStore caseStore, AuditHashChain audit, ObjectMapper objectMapper) {
        this.caseStore = caseStore;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    @Tool(name = "submit_gang_designation",
          description = "将确认的团伙成员加入反欺诈名单（危险操作：需人工审批通过后才会真正执行）。")
    public String submitGangDesignation(
            @ToolParam(description = "审批定位键：团伙案件编号（GC- 开头），审批单挂在该编号名下") String applicationId,
            @ToolParam(description = "成员假名标识清单，逗号分隔") String memberSubjects,
            @ToolParam(description = "定性理由摘要") String reason) {
        GangCase gangCase = caseStore.find(applicationId)
                .orElseThrow(() -> new IllegalArgumentException("案件不存在：" + applicationId));
        if (gangCase.status() != GangCase.CaseStatus.CONFIRMED) {
            throw new IllegalStateException("案件不在 CONFIRMED 状态，禁止名单标记，当前：" + gangCase.status());
        }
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
    /** 危险工具清单：命中即进审批分流（新增危险工具只改这里）。本步新增 submit_gang_designation。 */
    private static final Set<String> DANGEROUS_TOOLS =
            Set.of("submit_final_decision", "submit_gang_designation");
```

在 `demo/demo06/config/InvestigationAgentConfig.java` 做两处增量：**import 区追加** `demo.demo06.tool.GangDesignationTools`；**类尾追加以下完整代码**（放在 `fraudIntelAgent` Bean 方法之后、类结束花括号之前）：

```java
    /** 名单标记工具暴露（本步新增：危险工具的 provider——挂给名单标记对话客户端）。 */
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
 */
@Service
public class GangDesignationService {

    /** 名单标记响应：挂起时 status=PENDING_APPROVAL 且带 approvalId，content 为 null。 */
    public record DesignationReply(String status, String approvalId, String content) {}

    private final ChatClient chatClient;

    public GangDesignationService(ChatClient.Builder chatClientBuilder,
                                  @Qualifier("gangDesignationToolsProvider")
                                  MethodToolCallbackProvider gangDesignationToolsProvider) {
        this.chatClient = chatClientBuilder.clone()
                .defaultSystem("""
                        你是反欺诈名单执行助手。调查员给出指令后，必须调用 submit_gang_designation 工具提交名单标记，
                        禁止口头宣称已提交。工具入参：applicationId 用指令中的团伙案件编号（GC- 开头），
                        memberSubjects 用案件成员假名清单（逗号分隔），reason 摘要定性理由。
                        该工具受人工审批闸门管控：被挂起或被否决都是正常流程结果，如实转述，不要重复提交。
                        """)
                .defaultToolCallbacks(gangDesignationToolsProvider)
                .build();
    }

    /** 名单标记：闸门抛出的挂起异常转为审批响应（ADR-108）；阻塞调用桥接 boundedElastic。 */
    public Mono<DesignationReply> designate(String caseId, String instruction) {
        return Mono.fromCallable(() -> {
                    String content = chatClient.prompt()
                            .user("团伙案件：" + caseId + "\n调查员指令：" + instruction)
                            .call()
                            .content();
                    return new DesignationReply("RESPONSE", null, content);
                })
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
    private final GangDesignationService designationService;   // 本步新增

    public FraudScanController(FraudScanService scanService, GangCaseStore caseStore,
                               InvestigationOrchestrator orchestrator, GangCaseService caseService,
                               GangDesignationService designationService) {
        this.scanService = scanService;
        this.caseStore = caseStore;
        this.orchestrator = orchestrator;
        this.caseService = caseService;
        this.designationService = designationService;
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

**✅ 立即验证**（沿用步骤 9 的 CONFIRMED 案件；三段式：挂起 → 批准 → 放行。LLM 转述文案因模型而异）：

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

#### 失败排查

①直接返回 RESPONSE 且案件已 DESIGNATED → `DANGEROUS_TOOLS` 追加行漏写（工具绕过闸门静默执行——回查本步字段声明行）；②待办列表 grep 为 0 → 挂起轮 LLM 没发起工具调用（重发一次，System Prompt 已强制调工具）；④仍 PENDING_APPROVAL → 审批单号拼错或 decide 的 decision 不是 APPROVE。

---

### 步骤 11：端到端剧本 + 人工核对清单

**为什么**：九个能力各自验证过了，但"图 → 预筛 → 归因 → 开案 → 会签 → 定性 → 名单"要作为**一条链**立住。学习态不引入测试框架（验证一律走接口三出口：curl / grep 日志 / 指标），用**一个端到端剧本 + 一份人工核对清单**收口。

① **端到端剧本**（重启应用，空链起步；LLM 归因成立分叉为主线，事件总数 13）：

```bash
# ① 灌演示拓扑 7 条边（步骤 4 同款循环）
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
- [ ] 三个调查工具类全部只读（无 INSERT/UPDATE/UPDATE 类 SQL、无 store 写方法调用；`expand_subgraph`/`query_behavior_features`/`search_intel` 均只调 service 只读方法）
- [ ] 每个 Agent 只挂自己的 provider（`InvestigationAgentConfig` 三个 Bean 各一个 provider；`defaultToolCallbacks` 而非 `defaultTools` 传 provider）
- [ ] 容器内 ChatClient Bean 共 4 个（03 篇终审 + 本篇三个调查），注入处一律 @Qualifier；名单标记客户端 clone() 现取现建（05 篇同款）
- [ ] `EventType` 只新增不改名（14 值 = 11 旧 + 3 新；历史记录反序列化兼容）
- [ ] 会签聚合无投票定罪路径（`aggregate` 只产出 allSupport/divergences，无任何状态写操作）
- [ ] 名单标记的唯一执行路径经过审批闸门（直接调 `GangDesignationTools` 的非闸门入口不存在——工具只被闸门放行轮执行）
- [ ] 全篇无 ThreadLocal、无 EventLoop block（LLM 调用全部 `Mono.fromCallable + boundedElastic`；图/案件内存操作同步直调）

**✅ 立即验证**：上面的端到端剧本即本步验证（⑧ 输出 13 + replay 命中 3 = 全链路贯通）。

#### 失败排查

size 停在 11 → 第二次 designation 未放行（审批单未 APPROVE 或 approvalId 拼错）；replay 命中 2 → 会签或定性漏发（③/④ 重跑，案件号是逐字匹配的回放键）。

---

## 5. 生产态升级（学习态不落地的部分，全部标注「需在 pom.xml 中添加依赖」）

### 5.1 图存储：内存邻接表 → JDBC 邻接表 + 递归 CTE → Neo4j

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
-- 递归 CTE：从种子主体出发的三跳关联子图（与步骤 3 BFS 的 lvl < 3 语义对齐）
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

改造点：`GraphStore` 增加 `JdbcTemplate` 依赖，`append` 换 INSERT + 入链不变、`adjacent` 换双向索引查询、`all` 换全表读；`GraphQueryService`/`CommunityDetector` **零改动**——它们只依赖 `GraphStore` 的方法签名，这正是"图存哪"被隔离在 GraphStore 单点内的红利。GDS 级社区检测（Louvain/Label Propagation）作为 Neo4j 迁移后的算法升级方向。

### 5.2 其余生产项

| 项 | 学习态形态 | 生产态改造 |
|----|-----------|-----------|
| 情报检索 | `IntelInvestigationTools` 演示桩 | 接黑名单库/历史案件库检索服务（record 契约不变，替换方法体） |
| 案件库 | `GangCaseStore` 内存 Map | JDBC 落库（与卡片注册表 §5.1 同款依赖），定性/名单动作加乐观锁 |
| 扫描触发 | 手动 `POST /demo06/fraud/scan` | 定时批扫（图边写入触发增量分量重算）+ 命中告警 |
| 闸门审批 | 内存审批单（03 篇学习态） | JDBC 审批单 + 超时工单系统联动（03 篇 §6 已给蓝图） |
| 边写入入口 | 演示插边端点 | 关闭 `/demo06/fraud/graph/edges`，由申请/交易管线在业务事件点调用 `append`（限内网） |

## 6. 验收对照

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 团伙召回 | 注入 20 个已知团伙样本（同设备/资金闭环），统计预筛 + 归因召回 ≥ 18 |
| 2 | 会签完整性 | 每个候选团伙 100% 三视角报告齐全；分歧清单呈现给调查员（步骤 8 验证） |
| 3 | 定性强制 | 名单标记 100% 经人工定性 + 审批闸门；无自动定罪路径（步骤 9/10 验证） |
| 4 | 工具最小权限 | 调查工具全部只读；三 Agent 工具面互不越界（步骤 7 人工核对项） |
| 5 | 审计闭环 | 会签报告/定性决定/名单标记/边写入 100% 入链；图边来源可回溯（步骤 2/11 验证） |
| 6 | 图数据合规 | 图实体全假名；还原仅授权角色且留痕（v6 复用） |

> 与步骤验证的映射：验收 1=步骤 4 材料 + 步骤 5 断言的样本扩展（20 团伙）、验收 2=步骤 8、验收 3=步骤 9/10、验收 4=步骤 7 清单、验收 5=步骤 2 + 步骤 11 终验、验收 6=步骤 2 假名口径（还原留痕复用 06 篇材料）。本表不重复材料。

## 7. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-133 | 图存储用邻接表起步（学习态内存 → 生产 JDBC/递归 CTE），Neo4j 为规模化演进 | 十万级实体 SQL 足够且可审计；新组件引入要走行内流程，规模没到不预付复杂度 |
| ADR-134 | 团伙定性必须三 Agent 会签 + 人工，禁止自动定罪；会签聚合不投票 | 多数投票会被同源数据污染欺骗（ADR-116 同理）；定罪动作不可逆，定性权必须在人 |
| ADR-135 | 调查类工具最小权限（全部只读），写动作统一走危险工具审批 | 调查 Agent 被注入利用时的爆炸半径最小化；工具面即权限面（每 Agent 只挂自己的 provider） |
| ADR-136 | 图数据全假名 + 边来源入链 | 图是 PII 密集区（设备/联系人/资金），假名是 v6 分级的延续；图污染必须可追溯 |

### 7.1 本节核对（ADR-133~136）

- [ ] ADR-134"会签不投票"的理由与 ADR-116 的关系能说出；定性（人工结论）与名单标记（危险动作过闸门）的风险分界能复述
- [ ] ADR-135 与步骤 7 人工核对项、ADR-136 与步骤 2 的入链断言分别对应

## 8. v10 的痛点

十个迭代走完，36 条 ADR 散落在各篇的"本迭代 ADR"小节里——架构师复盘、新人接手、监管问询"你们为什么这么设计"时，需要一本**决策总账**：每条决策的上下文、备选方案、取舍理由、回滚方式。→ [12-ADR架构决策记录.md](12-ADR架构决策记录.md)

## 9. 总结

| 概念 | 一句话 |
|------|--------|
| 关系图 | 邻接表起步（内存 → JDBC → Neo4j 演进）；边的语义比点的数量重要，写边即入链 |
| 团伙识别 | 统计预筛（连通分量+密度）→ LLM 归因（GangHypothesis）——快慢双通道的图版 |
| 多 Agent | 三视角独立 ChatClient + 只读工具 + Mono.zip 会签；会签不投票，聚合只呈现 |
| HITL 升级 | 定性权在人（人工端点）；名单标记工具化进 DANGEROUS_TOOLS，复用 v3 闸门三段式 |
| 合规延续 | 图全假名、边来源入链、案件全事件可回放（v4/v6 能力复用，回放键统一 GC-xxx） |

> §8 一句话核对：痛点（36 条 ADR 散落）指向 12 总账即 PASS；§9 总结五行与 ADR-133/§3.2 流程图/§3.3 会签/步骤 10/ADR-136 一一对应即 PASS。

→ [12-ADR架构决策记录.md](12-ADR架构决策记录.md)

**下一篇**：12-ADR架构决策记录——全项目架构决策资产复盘。

