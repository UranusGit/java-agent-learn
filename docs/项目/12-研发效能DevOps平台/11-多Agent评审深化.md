# 项目 12：研发效能 DevOps 平台 — 11-进阶迭代二：多Agent评审深化

> **定位**：把 v5 的"并列 fan-out + 一次性聚合"升级为**角色分工 + 辩论共识**——专家面板配置化（专家 = System Prompt + 工具挂载声明的配置项）、分歧进入**辩论轮**（≤2 轮，互看论据各自修订一次）、僵持交**仲裁**（只裁决不重审，确定性证据优先）、评审结论带**置信度分级**并与动作联动（低置信不骚扰开发者）。**本篇代码完整可手写**，全部落在 `demo.demo12.devops.debate/` 语义域（10 篇终态 = 本篇读者落盘基线：index/qa/review/testgen/ci/workflow/eval/security/graph 九域与 RagConfig 平台 ChatClient 单例（`@Primary`）均已就位；本篇对既有域**零改动**——立场数据由演练载荷注入，测试专家消费的 v9 影响分析在叙事层借力、代码层零 import，跨域纪律见 §1.2）。旧稿的 `review.expert-panel` 裸配置类、`/api/v1/debate-review` 旧路由、对 `com.rd.devops.review.*` 的直接 import 全部按归档口径归位。
>
> **读者画像**：已完成 [10-代码理解与仓库知识图谱](10-代码理解与仓库知识图谱.md)（v9 图谱），准备进入进阶迭代第二轮。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，绿地类整类登场块豁免）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——分歧检测（步骤 2）、仲裁（步骤 3）、置信度分级（步骤 4）、真实辩论链（步骤 5）互不提前。
>
> 「遇到阻塞？→ [教程 00-基础与核心/09-多Agent协作 §协作模式]、[教程 08-架构师进阶/03-自我反思与Agent评估 §评估指标体系]、[教程 08-架构师进阶/00-上下文工程 §Token预算]；API 真实性以 [附录 05-SpringAI2-API基准/02-Tool与Observation真实API] 为准」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 专家面板**配置化**（专家 = System Prompt + 工具挂载声明的配置项，增删专家不改 Java 代码）② 分歧走**辩论轮**（≤2 轮，互看论据修订立场）③ 僵持交**仲裁**（只裁决现有论据，确定性证据优先，禁止引入新发现）④ 结论**置信度分级联动动作**（高置信输出、中置信带注输出、低置信隐藏待反馈） |
| **影响了哪些模块** | 新增 `debate/` 语义域七件（ExpertDefinition/ReviewPosition/DebateOrchestrator/ArbiterAgent/ConfidenceScorer + config/ExpertPanelConfig + controller/DebateReviewController）；01-10 篇全部类**零改动** |
| **架构如何演进** | 评审拓扑从 v5 的"星型一次聚合"演进为"星型 + 按需辩论环"：fan-out → 分歧检测 → 辩论 → 仲裁 → 置信度分级 |
| **上一版痛点是什么** | 专家互相看不见（重复/矛盾发现）；v5 分歧 100% 上抛 HITL，人工仲裁负担线性增长（分歧率 ~15% 时每 100 PR 要人工看 15 组冲突）；`ReviewComment.confidence` 是裸数字不与动作联动；误报率压在 5% 生死线上（ADR-724）缺乏分级手段 |

### 1.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全且痛点承接 | 四行均有；痛点（专家互不可见、分歧 100% 上抛、裸 confidence、5% 生死线）对应 v5 篇验收矩阵与 ADR-724 |
| 2 | 新增模块落点 | debate 域七件在 §3 步骤流均有类，且与 [00 篇 §3.1 树] debate 段逐字一致 |
| 3 | 演进可落地 | "星型 + 按需辩论环"与 §3 步骤 2 分歧检测 → 步骤 3 仲裁 → 步骤 4 分级一一对应 |
| 4 | 基线零改动 | 对 review/graph 域零 import（§1.2 纪律），立场由演练载荷注入，本篇无任何既有类替换（§3 逐步验证） |

### 1.2 跨域纪律（本篇裁定）

debate 是**服务型语义域**——对 review/graph/testgen 等域 **零 Java 依赖**（10 项目先例：跨域走 HTTP 自环 + 嵌套窄视图）。本篇的特殊性：辩论的输入是"各专家的立场"，而立场收集（fan-out）在生产态由 review 域的 `ReviewOrchestrator` 承担——**学习态立场由演练载荷直接注入**（02 篇 drill/pr fixture 同款纪律），debate 域只消费自己的 `ReviewPosition` record，对 review/graph 零 import（grep 判据入 §3 步骤 6 验收）。测试专家消费的 v9 影响分析（`RepoGraphService.impactOf`）是**叙事层借力**：影响结论作为论据文本进入立场（如 `impacted=[...] 但补测 0`），图域代码不进 debate 域——生产态接线（review 域专家挂图工具）入 §4 迁移清单。唯一代码层借力是 `ChatClient.Builder`（prototype 作用域，五 Bean 并存无歧义，05 篇 `RagConfig` `@Primary` 纪律线的地基侧）。

## 2. 从"并列评审"到"角色分工 + 辩论共识"（动手前先看懂）

### 2.1 为什么并列 fan-out 不够

v5 的实证教训：四个专家并列评审后一次性聚合，专家 A 报 critical、专家 B 认为没问题——聚合层只能整体上抛 HITL。两个后果：**人工仲裁负担线性增长**；**专家互不可见导致重复劳动**（安全与测试专家都抓"未验证输入"）。行业解法是给多 Agent 加**辩论与共识机制**——但要带两条纪律：辩论轮数有上限（防死循环烧 Token，[教程 08-架构师进阶/00-上下文工程 §Token预算]），仲裁者只裁决不重审（对撕式重审实证性降低 precision，ADR-704 红线不变）。

```mermaid
flowchart TB
    PR["PR（静态层前置后）"] --> PANEL{"专家面板<br/>（配置驱动注册）"}
    PANEL --> E1["安全专家<br/>挂 SAST 工具"]
    PANEL --> E2["性能专家<br/>挂代码索引工具"]
    PANEL --> E3["风格专家<br/>挂团队规范 RAG"]
    PANEL --> E4["测试专家<br/>挂影响分析（v9 图）"]
    E1 & E2 & E3 & E4 --> POS["立场收集<br/>ReviewPosition（支持/反对+论据）"]
    POS --> DIV{"分歧检测<br/>同一 file:line 结论冲突?"}
    DIV -->|无分歧| AGG["聚合 + 置信度分级"]
    DIV -->|有分歧| DEB["辩论轮（≤2）<br/>互看论据，各自修订一次"]
    DEB --> CONV{"收敛?"}
    CONV -->|是| AGG
    CONV -->|否| ARB["仲裁<br/>只裁决现有论据"]
    ARB -->|裁决| AGG
    ARB -->|证据不足| HITL["上抛人工（剩余 ~30%）"]
    AGG -->|高置信| OUT["评论输出"]
    AGG -->|低置信| HIDE["隐藏区（反馈回流后再升级）"]
    style DEB fill:#fff9c4
    style ARB fill:#e3f2fd
    style HITL fill:#ffebee
    style HIDE fill:#f3e5f5
```

### 2.2 角色分工：四个专家各管一段

专家面板本迭代默认四个角色（v5 的架构/合规专家保留在配置里，按仓库特性启用）：

| 专家 | 职责边界 | 证据来源（声明于面板配置） | 独有信号 |
|------|---------|---------------------------|---------|
| **安全专家** | 越权/注入/弱加密/密钥硬编码 | SAST 工具（v5 `SastTools`） | SAST 规则命中（**确定性证据**） |
| **性能专家** | N+1/复杂度/资源泄漏 | 代码索引工具（v5 `CodeIndexTools`） | 真实调用量级 |
| **风格专家** | 命名/分层/团队规范一致性 | 规范检索（v5 `CompliancePolicyRetriever` 同款） | 团队规范条款 |
| **测试专家** | 改动是否有测试保护/测试有效性 | 影响分析（v9 `impactOf`） | 受影响测试清单 |

**测试专家是新增价值最大的一环**：它直接消费 v9 影响分析——"这次改动波及 `submit(2)` 但 `impactedTests` 只覆盖 1 个、`CheckoutController#submit` 无保护"这类评论，人肉评审很难系统性地做对。学习态它的证据以论据文本进入立场（演练载荷），工具挂载的生产态接线入 §4。

### 2.3 辩论与共识：一轮辩论的消息流

```mermaid
sequenceDiagram
    participant O as DebateOrchestrator
    participant A as 安全专家
    participant B as 测试专家
    participant AR as 仲裁
    participant H as HITL 队列

    O->>A: 评审 PR #128（含静态层结果）
    O->>B: 评审 PR #128
    A-->>O: 立场 A：critical（未验证输入，[SAST] 命中）
    B-->>O: 立场 B：minor（上游已校验，附调用链论据）
    O->>O: 分歧检测：同 file:line，stance 相反
    rect rgb(255, 249, 196)
        O->>A: 辩论轮 1：这是反方论据，请修订或坚持
        O->>B: 辩论轮 1：这是正方论据，请修订或坚持
        A-->>O: 坚持 critical（[SAST] 确定性命中，除非加注解抑制）
        B-->>O: 修订为 major（上游校验在另一分支，本分支缺失）
    end
    O->>O: 仍未收敛 → 仲裁
    O->>AR: 双方论据（禁止补充新证据）
    AR-->>O: 裁决：critical 胜（[SAST] 确定性证据优先）
    O->>O: 写入共识 + 置信度分级 → 评论输出
    Note over AR,H: 仅当仲裁也证据不足才进 HITL（~30% 分歧）
```

**辩论轮上限是预算问题**（[教程 08-架构师进阶/00-上下文工程 §Token预算]）：每轮辩论 = 2 次 LLM 调用 × 分歧专家数，无上限会指数放大成本。上限 2 轮是实测权衡（第 3 轮边际收敛 < 3%）。

### 2.4 置信度分级与动作联动

`confidence`（v2 就有的字段）第一次真正被消费——**置信度决定评论的去向**：

```mermaid
stateDiagram-v2
    [*] --> 待分级: 辩论收敛
    待分级 --> 高置信: ≥3 专家共识 或 SAST 交叉确认
    待分级 --> 中置信: 2 专家共识 或单专家 + SAST
    待分级 --> 低置信: 单专家 且无确定性证据
    高置信 --> 已输出: critical/major 直接评论
    中置信 --> 已输出: 输出但标注 "AI 置信中等"
    低置信 --> 隐藏区: 不打扰开发者
    隐藏区 --> 升级评审: 开发者反馈命中（FalsePositiveLibrary 正样本）
    隐藏区 --> 归档: 30 天无反馈
    已输出 --> [*]
    归档 --> [*]
    升级评审 --> 待分级: 反馈回流重算
```

**为什么低置信要隐藏**：误报率是生死线（ADR-724，<5%）。单专家、无确定性证据的评论历史误报率 ~18%——与其推给开发者然后被驳回（污染信任），不如留在隐藏区等反馈回流（v2 `FalsePositiveLibrary` 的正向通道）。

### 2.5 本节核对（分工 / 辩论 / 置信度三机制）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四专家边界不重叠 | 安全/性能/风格/测试各管一段（2.2 表），且测试专家独有"影响分析缺口"信号是新增价值点 |
| 2 | 辩论纪律可读 | 「辩论轮上限 2（Token 预算）」「仲裁只裁决不重审（ADR-704 红线）」在 2.1/2.3 出现，且步骤 1 `maxDebateRounds`、步骤 3 仲裁（禁新发现）是落地 |
| 3 | 置信度分级与动作联动清楚 | 2.4 状态机（高/中/低 → OUTPUT/OUTPUT_WITH_NOTE/HIDE）与步骤 4 `ConfidenceScorer.Action` 枚举对应 |

## 3. 步骤流（抄一步、跑一步）

> 本篇 debate 域终态树（与 [00 篇 §3.1 树] debate 段逐字一致；每文件注释 = 引入步骤 + 演化轨迹 + 职责）：

```
demo/demo12/devops/debate/            # 语义域·多Agent辩论评审（11，二轮 v10）：辩论 + 仲裁 + 置信度
├── controller/
│   └── DebateReviewController.java   # 步骤 1 骨架（panel 出口）→ 2/3/4/5 增量演化（整类替换）：辩论评审端点
├── config/
│   └── ExpertPanelConfig.java        # 步骤 1：专家面板配置（@ConfigurationProperties，增删专家不改代码）
├── DebateOrchestrator.java           # 步骤 2 骨架（分歧检测+演练环）→ 步骤 5 整类替换（+真实 LLM 通道）：辩论编排
├── ArbiterAgent.java                 # 步骤 3：仲裁 Agent（只裁决不重审，INSUFFICIENT → 上抛）
├── ConfidenceScorer.java             # 步骤 4：置信度分级（共识数 × 确定性证据加成 → 动作指令）
├── ExpertDefinition.java             # 步骤 1：专家定义 record
└── ReviewPosition.java               # 步骤 2：专家立场 record（辩论的输入输出单元）
```

> 零新 Maven 依赖、零既有类改动。演练判定规则与真实 LLM 通道**共用同一编排骨架**（回合上限/分歧复检/升级判定）——验证的就是真纪律（02/04/07 篇 drill 通道先例）。

### 步骤 1：专家面板配置化（ExpertDefinition / ExpertPanelConfig + panel 出口）

**为什么**（三问）：①`ExpertDefinition`/`ExpertPanelConfig` 是干什么的？——把"专家"从 v5 的**硬编码 Bean**（`ReviewAgentConfig` 四个 `@Bean` 方法）升级为**配置项**：专家 = 名字 + System Prompt + 工具挂载声明（Bean 名数组），增删专家改配置不改代码（ADR-730）。②为什么此刻需要？——辩论的前提是"立场来自谁"可配置：辩论轮喂给对方的论据要标注专家角色，仲裁的确定性证据加权要看专家挂的是不是 SAST 工具——没有统一的专家定义，辩论链无输入。③为什么这么写？——`@Component + @ConfigurationProperties` 组合让配置类免改启动类（01-10 篇类零改动的 Self 纪律；`@ConfigurationPropertiesScan`/`@EnableConfigurationProperties` 两条路都要动既有类，`@Component` 自注册是唯一零侵入路径）；`toolBeanNames` 用字符串数组而非类型引用——debate 域对 review/tools 零 import 的跨域纪律（§1.2），工具真实挂载发生在 review 域装配侧（生产态，§4）；默认四专家内联在字段初始化——配置缺失时面板仍可用（fail-open 的配置面，与评审业务 fail-close 不同层不冲突）。

`demo/demo12/devops/debate/ExpertDefinition.java`（绿地类，整类登场）：

```java
package demo.demo12.devops.debate;

/** 专家定义：面板的一个角色（配置驱动，不再每个专家一个硬编码 Bean）。 */
public record ExpertDefinition(
        String name,               // security / performance / style / test
        String systemPrompt,
        String[] toolBeanNames) {} // 挂载的工具 Bean 名声明（可为空；真实挂载在 review 域装配侧，§4）
```

`demo/demo12/devops/debate/config/ExpertPanelConfig.java`（绿地类，整类登场）：

```java
package demo.demo12.devops.debate.config;

import demo.demo12.devops.debate.ExpertDefinition;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/** 专家面板配置：默认四专家，仓库可按需启用 architecture/compliance（v5 遗留角色，ADR-730）。 */
@Component
@ConfigurationProperties(prefix = "review.expert-panel")
public class ExpertPanelConfig {

    private List<ExpertDefinition> experts = List.of(
            new ExpertDefinition("security",
                    "你是安全评审工程师。审查越权/注入/弱加密/密钥硬编码。SAST 命中必须交叉确认后方可降级。",
                    new String[]{"sastTools"}),
            new ExpertDefinition("performance",
                    "你是性能评审工程师。审查 N+1 查询/复杂度/资源泄漏，必须引用真实调用方数据。",
                    new String[]{"codeIndexTools"}),
            new ExpertDefinition("style",
                    "你是风格评审工程师。依据团队规范审查命名/分层/一致性，规范条款必须给出出处。",
                    new String[]{}),
            new ExpertDefinition("test",
                    "你是测试评审工程师。对照影响分析结论审查测试保护缺口，必须指出未覆盖的受影响方法。",
                    new String[]{}));

    private int maxDebateRounds = 2;

    public List<ExpertDefinition> getExperts() {
        return experts;
    }

    public void setExperts(List<ExpertDefinition> experts) {
        this.experts = experts;
    }

    public int getMaxDebateRounds() {
        return maxDebateRounds;
    }

    public void setMaxDebateRounds(int maxDebateRounds) {
        this.maxDebateRounds = maxDebateRounds;
    }
}
```

`src/main/resources/application-demo12.yaml` 末尾追加（两段式 profile 侧）：

```yaml
review:                                      # ★ 本步新增：辩论评审面板段（ debate 域，v10）
  expert-panel:
    max-debate-rounds: 2                     # 辩论轮上限（预算闸门；不配置时用类内默认值 2）
```

`demo/demo12/devops/debate/controller/DebateReviewController.java` **整类替换为**（骨架：面板读出口）：

```java
package demo.demo12.devops.debate.controller;

import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 辩论评审端点：panel 出口（本步）→ 演练辩论环（步骤 2）→ 仲裁出口（步骤 3）→ 置信度分级（步骤 4）→ 真实链（步骤 5）。 */
@RestController
@RequestMapping("/demo12/debate")
public class DebateReviewController {

    private final ExpertPanelConfig panelConfig;

    public DebateReviewController(ExpertPanelConfig panelConfig) {
        this.panelConfig = panelConfig;
    }

    /** 面板读出口：配置化专家清单 + 轮上限（增删专家改配置不改代码的验证窗）。 */
    @GetMapping("/panel")
    public Map<String, Object> panel() {
        List<String> names = panelConfig.getExperts().stream()
                .map(e -> e.name() + (e.toolBeanNames().length > 0
                        ? "(" + String.join(",", e.toolBeanNames()) + ")" : ""))
                .toList();
        return Map.of("experts", names, "maxDebateRounds", panelConfig.getMaxDebateRounds());
    }
}
```

**✅ 立即验证**（重启应用 → 面板配置化生效）：

```bash
curl -s http://localhost:8081/demo12/debate/panel
# 预期输出（四专家 + 工具挂载声明 + 轮上限，数值与 ExpertPanelConfig 默认值逐字一致）：
# {"experts":["security(sastTools)","performance(codeIndexTools)","style","test"],"maxDebateRounds":2}

curl -s "http://localhost:8081/actuator/health" | head -c 60
# 预期输出：{"status":"UP"（配置类装配失败会在启动期抛绑定异常而非静默吞）
```

#### 失败排查

`/panel` 404 → `debate/` 域不在 `demo.demo12.devops` 扫描范围（包根核对，启动类在包根覆盖全部子包）；`experts` 为空数组 → `experts` 字段被 yaml 误配为空列表覆盖默认值（删掉 yaml 里的 experts 键重启）；启动报 `ConfigurationProperties` 绑定异常 → yaml 缩进错（`expert-panel` 在 `review:` 下一级）。

### 步骤 2：立场与分歧检测（ReviewPosition + DebateOrchestrator 演练环）

**为什么**（三问）：①`ReviewPosition`/`DebateOrchestrator` 是干什么的？——立场是辩论的输入输出单元（专家对同一 file:line 的结论 + 论据）；编排器做三件事：**冲突检测**（同位置、stance 相反或 severity 档位差 ≥2）→ **辩论环**（每轮把反方论据喂回去各自修订一次）→ **升级**（轮上限内未收敛的交仲裁/上抛）。②为什么此刻需要？——冲突检测和回合纪律是整个辩论链的**骨架判定**，必须先于任何 LLM 通道独立可验（铁律六之一：先给确定性出口再接模型）。③为什么这么写？——`conflictsWith` 做成 record 内纯函数（判定逻辑零依赖可单点复演）；`DebateOrchestrator` 把"修订函数/仲裁函数"作为参数抽象（步骤 2 传**演练字面规则**、步骤 5 传**真实 LLM 通道**）——回合上限、分歧复检、升级判定这些**编排纪律代码逐字节共用**，演练验证的就是真纪律（04 篇 `drillHypothesize` 同款）；`Mono.fromCallable + boundedElastic` 桥接（编排内聚合等待是阻塞语义，EventLoop 上禁止，06 篇状态机同款）。本步所有判定**零 LLM**。

`demo/demo12/devops/debate/ReviewPosition.java`（绿地类，整类登场）：

```java
package demo.demo12.devops.debate;

import java.util.List;

/** 专家立场：对同一 file:line 的结论 + 论据（辩论的输入输出单元）。 */
public record ReviewPosition(
        String expert,
        String file,
        int line,
        String severity,        // critical / major / minor / none
        String stance,          // SUPPORT（有问题）/ OPPOSE（无问题或降级）
        List<String> arguments) {

    /** 确定性证据标记（SAST 命中的论据以 [SAST] 前缀进入 arguments）。 */
    public boolean hasDeterministicEvidence() {
        return arguments.stream().anyMatch(a -> a.startsWith("[SAST]"));
    }

    /** 立场是否与另一方冲突（同位置、stance 相反 或 severity 档位差 ≥ 2）。 */
    public boolean conflictsWith(ReviewPosition other) {
        if (!other.file().equals(file) || other.line() != line) {
            return false;
        }
        boolean stanceConflict = !stance.equals(other.stance());
        boolean severityGap = Math.abs(level(severity) - level(other.severity())) >= 2;
        return stanceConflict || severityGap;
    }

    private static int level(String severity) {
        return switch (severity) {
            case "critical" -> 3;
            case "major" -> 2;
            case "minor" -> 1;
            default -> 0;   // none
        };
    }
}
```

`demo/demo12/devops/debate/DebateOrchestrator.java` **整类替换为**（骨架：编排纪律 + 演练双函数；绿地类整类登场）：

```java
package demo.demo12.devops.debate;

import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/** 辩论编排：冲突检测 → 辩论环（互看论据修订）→ 僵持仲裁/上抛。修订与仲裁以函数注入：
 *  步骤 2 演练字面规则、步骤 5 真实 LLM 通道——回合上限/分歧复检/升级判定逐字节共用。 */
@Component
public class DebateOrchestrator {

    private final ExpertPanelConfig panelConfig;

    public DebateOrchestrator(ExpertPanelConfig panelConfig) {
        this.panelConfig = panelConfig;
    }

    /** 编排产物：已收敛立场 + 上抛立场。 */
    public record PanelResult(List<ReviewPosition> settled, List<ReviewPosition> escalated) {}

    /** 演练入口：修订/仲裁用字面规则（DrillRules，controller 侧），判定零 LLM 可复演。 */
    public Mono<PanelResult> drillResolve(List<ReviewPosition> positions,
                                          BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> reviseFn,
                                          BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> arbitrateFn) {
        return runLoop(positions, reviseFn, arbitrateFn);
    }

    /** 编排骨架（真实/演练共用）：轮上限内辩论 → 僵持仲裁 → 仲裁无解上抛。 */
    private Mono<PanelResult> runLoop(List<ReviewPosition> positions,
                                      BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> reviseFn,
                                      BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> arbitrateFn) {
        return Mono.fromCallable(() -> {
            List<ReviewPosition> current = new ArrayList<>(positions);
            List<ReviewPosition> disputed = findDisputes(current);
            int rounds = 0;
            for (; rounds < panelConfig.getMaxDebateRounds() && !disputed.isEmpty(); rounds++) {
                List<ReviewPosition> revised = new ArrayList<>(current);
                for (ReviewPosition p : disputed) {
                    ReviewPosition updated = reviseFn.apply(p, opponentOf(p, current));   // 互看论据修订一次
                    revised.remove(p);
                    revised.add(updated);
                }
                current = revised;
                disputed = findDisputes(current);                                         // 分歧复检
                System.out.println("DEBATE|round=" + (rounds + 1) + "|disputed=" + disputed.size());
            }
            List<ReviewPosition> escalated = new ArrayList<>();
            for (ReviewPosition p : disputed) {                                           // 僵持 → 仲裁
                ReviewPosition verdict = arbitrateFn.apply(p, opponentOf(p, current));
                if (verdict == null) {
                    escalated.add(p);                                                     // 证据不足 → 上抛 HITL
                } else {
                    current.add(verdict);
                }
            }
            System.out.println("DEBATE|settled=" + current.size() + "|escalated=" + escalated.size()
                    + "|roundsUsed=" + rounds);
            return new PanelResult(current, escalated);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 收集同 file:line 上互斥的立场（冲突组第一条为代表）。 */
    private List<ReviewPosition> findDisputes(List<ReviewPosition> positions) {
        List<ReviewPosition> disputes = new ArrayList<>();
        for (ReviewPosition p : positions) {
            boolean conflicted = positions.stream()
                    .filter(o -> o != p && !o.expert().equals(p.expert()))
                    .anyMatch(p::conflictsWith);
            if (conflicted && disputes.stream().noneMatch(d ->
                    d.file().equals(p.file()) && d.line() == p.line())) {
                disputes.add(p);
            }
        }
        return disputes;
    }

    private ReviewPosition opponentOf(ReviewPosition p, List<ReviewPosition> positions) {
        return positions.stream()
                .filter(o -> !o.expert().equals(p.expert())
                        && o.file().equals(p.file()) && o.line() == p.line())
                .findFirst()
                .orElse(p);
    }
}
```

`demo/demo12/devops/debate/controller/DebateReviewController.java` **整类替换为**（+演练辩论环与字面规则）：

```java
package demo.demo12.devops.debate.controller;

import demo.demo12.devops.debate.DebateOrchestrator;
import demo.demo12.devops.debate.ReviewPosition;
import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 辩论评审端点：panel 出口与演练辩论环（本篇）→ 仲裁/置信度/真实链（步骤 3-5）。
 *  演练字面规则（DrillRules）与真实 LLM 通道共用 DebateOrchestrator 同一编排骨架。 */
@RestController
@RequestMapping("/demo12/debate")
public class DebateReviewController {

    private final ExpertPanelConfig panelConfig;
    private final DebateOrchestrator orchestrator;                                   // ★ 本步新增

    public DebateReviewController(ExpertPanelConfig panelConfig,                     // ★ 本步修改：原为单参构造器
                                  DebateOrchestrator orchestrator) {
        this.panelConfig = panelConfig;
        this.orchestrator = orchestrator;
    }

    /** 面板读出口（步骤 1 既有端点照抄）。 */
    @GetMapping("/panel")
    public Map<String, Object> panel() {
        List<String> names = panelConfig.getExperts().stream()
                .map(e -> e.name() + (e.toolBeanNames().length > 0
                        ? "(" + String.join(",", e.toolBeanNames()) + ")" : ""))
                .toList();
        return Map.of("experts", names, "maxDebateRounds", panelConfig.getMaxDebateRounds());
    }

    /** 演练辩论环：字面规则修订/仲裁，编排纪律（轮上限/分歧复检/升级）零 LLM 可复演。 */
    @PostMapping("/drill/resolve")                                                   // ★ 本步新增
    public DebateOrchestrator.PanelResult drillResolve(@RequestBody DrillRequest request) {
        return orchestrator.drillResolve(request.positions(),
                DrillRules::revise, DrillRules::arbitrate).block();
    }

    /** 演练载荷：立场清单（record 交 Jackson；字段与 ReviewPosition 非 camelCase 逐字对齐）。 */
    public record DrillRequest(List<ReviewPosition> positions) {}                    // ★ 本步新增

    /** 演练字面规则（真实通道的判定契约，步骤 3/5 的 LLM 提示词按此语义书写）：
     *  修订：唯我方论据含 [SAST] → 坚持；唯反方含 → 让步（改判为反方 severity/stance）；对等 → 坚持。
     *  仲裁：恰一方含 [SAST] → 该方胜；双方都含 → severity 高者胜（平级 INSUFFICIENT）；
     *        都不含 → INSUFFICIENT（返回 null → 上抛）。 */
    static final class DrillRules {                                                  // ★ 本步新增

        private DrillRules() {}

        static ReviewPosition revise(ReviewPosition self, ReviewPosition opponent) {
            boolean mine = self.hasDeterministicEvidence();
            boolean theirs = opponent.hasDeterministicEvidence();
            if (mine == theirs) {
                return self;                                                         // 对等 → 坚持
            }
            return mine ? self
                    : new ReviewPosition(self.expert(), self.file(), self.line(),
                        opponent.severity(), opponent.stance(),
                        List.of("让步：反方持有确定性证据 [SAST]，我方证据为语义判断"));
        }

        static ReviewPosition arbitrate(ReviewPosition a, ReviewPosition b) {
            boolean aHas = a.hasDeterministicEvidence();
            boolean bHas = b.hasDeterministicEvidence();
            if (aHas == bHas) {
                if (!aHas) {
                    return null;                                                     // 都不含 → 证据不足
                }
                return levelOf(a.severity()) > levelOf(b.severity()) ? a : b;        // 都含 → 高者胜
            }
            return aHas ? a : b;
        }

        private static int levelOf(String severity) {
            return switch (severity) {
                case "critical" -> 3;
                case "major" -> 2;
                case "minor" -> 1;
                default -> 0;
            };
        }
    }
}
```

**✅ 立即验证**（重启应用 → 编排纪律三场景一次复演：收敛 / 轮上限 / 上抛，全部零 LLM）：

```bash
# ① 一轮收敛：安全专家持 [SAST] 确定性证据，测试专家无 → 辩论轮 1 测试专家让步（反方有 [SAST]）
curl -s -X POST http://localhost:8081/demo12/debate/drill/resolve \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20 未验证输入命中规则注入-01"]},
    {"expert":"test","file":"OrderService.java","line":12,"severity":"minor","stance":"OPPOSE","arguments":["上游 createOrder 已校验"]}]}'
# 预期输出（心算可核：conflict = stance 相反 → 辩论轮 1；test 无 [SAST] 而反方有 → 让步为 critical/SUPPORT → 分歧清零）：
# {"settled":[
#   {"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20 未验证输入命中规则注入-01"]},
#   {"expert":"test","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["让步：反方持有确定性证据 [SAST]，我方证据为语义判断"]}],
#  "escalated":[]}

# ② 轮上限 + 上抛：双方都无 [SAST] → 双双坚持 2 轮 → 仲裁 INSUFFICIENT → escalated（应用日志出现两行 DEBATE|round=）
curl -s -X POST http://localhost:8081/demo12/debate/drill/resolve \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"PaymentService.java","line":30,"severity":"major","stance":"SUPPORT","arguments":["token 校验缺失"]},
    {"expert":"test","file":"PaymentService.java","line":30,"severity":"minor","stance":"OPPOSE","arguments":["上游已校验"]}]}' ; echo
# 预期输出：
# {"settled":[
#   {"expert":"security","file":"PaymentService.java","line":30,"severity":"major","stance":"SUPPORT","arguments":["token 校验缺失"]},
#   {"expert":"test","file":"PaymentService.java","line":30,"severity":"minor","stance":"OPPOSE","arguments":["上游已校验"]}],
#  "escalated":[
#   {"expert":"security","file":"PaymentService.java","line":30,"severity":"major","stance":"SUPPORT","arguments":["token 校验缺失"]}]}
# 应用日志（grep DEBATE|，轮上限 2 生效、无死循环）：
# DEBATE|round=1|disputed=1
# DEBATE|round=2|disputed=1
# DEBATE|settled=2|escalated=1|roundsUsed=2

# ③ 无分歧直通：不同位置不冲突 → 零轮零仲裁
curl -s -X POST http://localhost:8081/demo12/debate/drill/resolve \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"A.java","line":1,"severity":"major","stance":"SUPPORT","arguments":[]},
    {"expert":"test","file":"B.java","line":2,"severity":"minor","stance":"OPPOSE","arguments":[]}]}' ; echo
# 预期输出（两位置不同 → conflictsWith=false → 全部落 settled）：
# {"settled":[{...A.java...},{...B.java...}],"escalated":[]}
```

#### 失败排查

① 未收敛就返回 → `DrillRules.revise` 让步分支漏写（反方含 [SAST] 时 test 应改判 critical/SUPPORT）；② 死循环（请求不返回）→ `maxDebateRounds` 未读到配置（yaml 段缩进错或 `@Component` 漏了，步骤 1 失败排查同款）；③ escalated 为空但预期上抛 → `DrillRules.arbitrate` 都不含 [SAST] 分支没返回 null；④ 反序列化全 null → 载荷字段与 `ReviewPosition` 非 camelCase 逐字对齐（entity/反序列化头号反模式）。

### 步骤 3：仲裁 Agent（ArbiterAgent：只裁决不重审）

**为什么**（三问）：①`ArbiterAgent` 是干什么的？——僵持分歧的裁决人：只依据双方既有论据裁决，**禁止引入新论据/新问题**（ADR-704"聚合层禁止重审"红线的辩论侧延伸），确定性证据（[SAST] 标记）优先，证据不足输出 INSUFFICIENT → 上抛 HITL。②为什么此刻需要？——步骤 2 的演练仲裁已把**判定契约**固化（恰一方 SAST → 该方胜 / 都含 → 高者胜 / 都不含 → INSUFFICIENT），本步给契约接上真实 LLM 通道——提示词把三条契约规则逐字写入 System Prompt，并加"禁止新发现"红线。③为什么这么写？——`Mono.fromCallable + boundedElastic` 隔离 LLM 阻塞（EventLoop 上禁止）；`entity(ReviewPosition.class)` 真实 API（record 组件 `List<String>` 由 Jackson 反序列化；如需严格泛型可换 `entity(new ParameterizedTypeReference<ReviewPosition>() {})`，两种重载 2.0.0 均真实存在）；INSUFFICIENT 映射为 `Mono.empty()`——调用方（编排骨架的 null 分支）语义不变，仲裁失败与"无结论"在类型上不可混淆。仲裁纪律的**确定性验证**靠步骤 2 的 `DrillRules.arbitrate`（同一契约的字面版）：`drill/arbitrate` 出口让三条规则逐条 curl 可核，真通道的提示词是否守约由 §3 步骤 6 验收 4 的抽检覆盖。

`demo/demo12/devops/debate/ArbiterAgent.java`（绿地类，整类登场）：

```java
package demo.demo12.devops.debate;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 仲裁 Agent：仅依据双方既有论据裁决，禁止引入新发现（ADR-704 红线延伸）。
 *  判定契约与步骤 2 DrillRules.arbitrate 逐条对应——提示词是契约的 LLM 化书写。 */
@Component
public class ArbiterAgent {

    private final ChatClient.Builder chatClientBuilder;

    public ArbiterAgent(ChatClient.Builder chatClientBuilder) {
        this.chatClientBuilder = chatClientBuilder;
    }

    /** 返回裁决立场；证据不足返回空 Mono（编排骨架 null 分支 → 上抛 HITL）。 */
    public Mono<ReviewPosition> arbitrate(ReviewPosition a, ReviewPosition b) {
        return Mono.fromCallable(() -> chatClientBuilder.build().prompt()
                        .system("""
                                你是评审仲裁人。双方对同一位置结论冲突。
                                规则：① 只能依据双方给出的论据裁决，不得提出任何新论据/新问题
                                ② 一方论据含 [SAST] 确定性标记而另一方没有 → 持 [SAST] 的一方胜出
                                ③ 双方都含 [SAST] → severity 更高的一方胜出
                                ④ 双方都没有确定性证据，或 [SAST] 双方 severity 平级 →
                                   输出 severity = "none" 且 stance = "INSUFFICIENT"
                                """)
                        .user("正方：" + a + "\n反方：" + b)
                        .call()
                        .entity(ReviewPosition.class))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(verdict ->
                        "INSUFFICIENT".equals(verdict.stance())
                                ? Mono.empty()
                                : Mono.just(verdict));
    }
}
```

`demo/demo12/devops/debate/controller/DebateReviewController.java` **整类替换为**（+仲裁契约演练出口）：

```java
package demo.demo12.devops.debate.controller;

import demo.demo12.devops.debate.DebateOrchestrator;
import demo.demo12.devops.debate.ReviewPosition;
import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 辩论评审端点：panel/演练辩论环（步骤 1-2）→ 仲裁契约出口（本步）→ 置信度/真实链（步骤 4-5）。 */
@RestController
@RequestMapping("/demo12/debate")
public class DebateReviewController {

    private final ExpertPanelConfig panelConfig;
    private final DebateOrchestrator orchestrator;

    public DebateReviewController(ExpertPanelConfig panelConfig,
                                  DebateOrchestrator orchestrator) {
        this.panelConfig = panelConfig;
        this.orchestrator = orchestrator;
    }

    /** 面板读出口（步骤 1 既有端点照抄）。 */
    @GetMapping("/panel")
    public Map<String, Object> panel() {
        List<String> names = panelConfig.getExperts().stream()
                .map(e -> e.name() + (e.toolBeanNames().length > 0
                        ? "(" + String.join(",", e.toolBeanNames()) + ")" : ""))
                .toList();
        return Map.of("experts", names, "maxDebateRounds", panelConfig.getMaxDebateRounds());
    }

    /** 演练辩论环（步骤 2 既有端点照抄）。 */
    @PostMapping("/drill/resolve")
    public DebateOrchestrator.PanelResult drillResolve(@RequestBody DrillRequest request) {
        return orchestrator.drillResolve(request.positions(),
                DrillRules::revise, DrillRules::arbitrate).block();
    }

    /** 仲裁契约演练出口：三条规则逐条可核（ArbiterAgent 真通道的判定契约字面版）。 */
    @PostMapping("/drill/arbitrate")                                                 // ★ 本步新增
    public Map<String, Object> drillArbitrate(@RequestBody DrillRequest request) {
        ReviewPosition a = request.positions().get(0);
        ReviewPosition b = request.positions().get(1);
        ReviewPosition verdict = DrillRules.arbitrate(a, b);
        return verdict == null
                ? Map.of("escalated", true,
                    "reason", "双方均无确定性证据或 severity 平级 → INSUFFICIENT，上抛 HITL")
                : Map.of("verdict", verdict, "escalated", false);
    }

    /** 演练载荷（步骤 2 既有 record 照抄）。 */
    public record DrillRequest(List<ReviewPosition> positions) {}

    /** 演练字面规则（步骤 2 既有类照抄）。 */
    static final class DrillRules {

        private DrillRules() {}

        static ReviewPosition revise(ReviewPosition self, ReviewPosition opponent) {
            boolean mine = self.hasDeterministicEvidence();
            boolean theirs = opponent.hasDeterministicEvidence();
            if (mine == theirs) {
                return self;
            }
            return mine ? self
                    : new ReviewPosition(self.expert(), self.file(), self.line(),
                        opponent.severity(), opponent.stance(),
                        List.of("让步：反方持有确定性证据 [SAST]，我方证据为语义判断"));
        }

        static ReviewPosition arbitrate(ReviewPosition a, ReviewPosition b) {
            boolean aHas = a.hasDeterministicEvidence();
            boolean bHas = b.hasDeterministicEvidence();
            if (aHas == bHas) {
                if (!aHas) {
                    return null;
                }
                return levelOf(a.severity()) > levelOf(b.severity()) ? a : b;
            }
            return aHas ? a : b;
        }

        private static int levelOf(String severity) {
            return switch (severity) {
                case "critical" -> 3;
                case "major" -> 2;
                case "minor" -> 1;
                default -> 0;
            };
        }
    }
}
```

**✅ 立即验证**（重启应用 → 仲裁契约三条规则逐条 curl 可核，零 LLM）：

```bash
# ① 恰一方持 [SAST] → 该方胜
curl -s -X POST http://localhost:8081/demo12/debate/drill/arbitrate \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20"]},
    {"expert":"test","file":"OrderService.java","line":12,"severity":"minor","stance":"OPPOSE","arguments":["上游已校验"]}]}'
# 预期输出（恰一方有 → security 胜）：
# {"verdict":{"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20"]},"escalated":false}

# ② 都不含 → INSUFFICIENT → 上抛
curl -s -X POST http://localhost:8081/demo12/debate/drill/arbitrate \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"P.java","line":1,"severity":"major","stance":"SUPPORT","arguments":["校验缺失"]},
    {"expert":"style","file":"P.java","line":1,"severity":"minor","stance":"OPPOSE","arguments":["命名合规"]}]}'
# 预期输出：
# {"escalated":true,"reason":"双方均无确定性证据或 severity 平级 → INSUFFICIENT，上抛 HITL"}

# ③ 都含 [SAST]、severity 平级 → 上抛（规则 3 平级分支）
curl -s -X POST http://localhost:8081/demo12/debate/drill/arbitrate \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"A.java","line":5,"severity":"major","stance":"SUPPORT","arguments":["[SAST] 注入"]},
    {"expert":"performance","file":"A.java","line":5,"severity":"major","stance":"OPPOSE","arguments":["[SAST] 无 N+1"]}]}' ; echo
# 预期输出：
# {"escalated":true,"reason":"双方均无确定性证据或 severity 平级 → INSUFFICIENT，上抛 HITL"}
```

#### 失败排查

① ①号用例 escalated=true → `DrillRules.arbitrate` 的"恰一方"分支漏写（`aHas == bHas` 先判把不同分支吞了）；② ③号用例返回某一方 → `levelOf` 平级返回 0 分支没走到（`>` 是严格大于，平级必须落 null）；③ 真通道 `POST /resolve`（步骤 5）裁决总带新问题 → `ArbiterAgent` System Prompt 规则 ① 被改写（对照本步源码逐字核对）。

### 步骤 4：置信度分级与动作联动（ConfidenceScorer + score 出口）

**为什么**（三问）：①`ConfidenceScorer` 是干什么的？——把"共识专家数 × 确定性证据加成"折算成置信度并**映射为动作指令**（OUTPUT / OUTPUT_WITH_NOTE / HIDE）：置信度不再是裸数字，而是评论去向的决定字段（高置信直接评论、中置信带"AI 置信中等"注输出、低置信隐藏待反馈回流）。②为什么此刻需要？——辩论收敛后每个立场都带着"几位专家、有没有 [SAST]"的元数据，分级是其直接消费方；低置信隐藏是 ADR-724 误报率生死线（<5%）的分级手段。③为什么这么写？——分级是**纯函数**（零 LLM 零 IO，全链 curl 可核）；`ScoredVerdict` 是嵌套 record（唯一生产者是 `ConfidenceScorer.score`，载荷嵌套纪律）；返回**新**结论实例而不是改字段——置信度由元数据推导，与原 severity/stance 一起整体换实例（record 不可变推进，05 篇 ReviewAggregator 同款）。

`demo/demo12/devops/debate/ConfidenceScorer.java`（绿地类，整类登场）：

```java
package demo.demo12.devops.debate;

import org.springframework.stereotype.Component;

/** 置信度计算与分级：共识专家数 × 确定性证据加成，输出动作指令（ADR-732）。 */
@Component
public class ConfidenceScorer {

    public enum Action { OUTPUT, OUTPUT_WITH_NOTE, HIDE }

    /** 分级产物：结论 + 动作指令 + 档位（唯一生产者嵌套 record）。 */
    public record ScoredVerdict(String expert, String file, int line, String severity,
                                String stance, double confidence, String grade, Action action) {}

    /** 分级规则：高（≥3 专家，或 2 专家 + SAST 交叉）/ 中（2 专家，或单专家 + SAST）/ 低（单专家无证据）。
     *  纯函数：scored(expert,file,line,severity,stance, agentHits, sastConfirmed) → ScoredVerdict。 */
    public ScoredVerdict score(ReviewPosition p, int agentHits, boolean sastConfirmed) {
        double confidence;
        String grade;
        if (agentHits >= 3 || (agentHits >= 2 && sastConfirmed)) {
            confidence = Math.min(0.95, 0.6 + 0.1 * agentHits + (sastConfirmed ? 0.15 : 0));
            grade = "HIGH";
        } else if (agentHits == 2) {
            confidence = 0.7;
            grade = "MEDIUM";
        } else {
            confidence = sastConfirmed ? 0.65 : 0.4;   // 单专家但 SAST 命中保底中置信
            grade = sastConfirmed ? "MEDIUM" : "LOW";
        }
        return new ScoredVerdict(p.expert(), p.file(), p.line(), p.severity(), p.stance(),
                confidence, grade, actionOf(grade));
    }

    private Action actionOf(String grade) {
        return switch (grade) {
            case "HIGH" -> Action.OUTPUT;
            case "MEDIUM" -> Action.OUTPUT_WITH_NOTE;
            default -> Action.HIDE;   // 低置信隐藏：误报率生死线（ADR-724）的分级手段
        };
    }
}
```

`demo/demo12/devops/debate/controller/DebateReviewController.java` **整类替换为**（+置信度分级出口）：

```java
package demo.demo12.devops.debate.controller;

import demo.demo12.devops.debate.ConfidenceScorer;
import demo.demo12.devops.debate.DebateOrchestrator;
import demo.demo12.devops.debate.ReviewPosition;
import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 辩论评审端点：panel/辩论环/仲裁（步骤 1-3）→ 置信度分级（本步）→ 真实链（步骤 5）。 */
@RestController
@RequestMapping("/demo12/debate")
public class DebateReviewController {

    private final ExpertPanelConfig panelConfig;
    private final DebateOrchestrator orchestrator;
    private final ConfidenceScorer scorer;                                           // ★ 本步新增

    public DebateReviewController(ExpertPanelConfig panelConfig,                     // ★ 本步修改：原为双参构造器
                                  DebateOrchestrator orchestrator,
                                  ConfidenceScorer scorer) {
        this.panelConfig = panelConfig;
        this.orchestrator = orchestrator;
        this.scorer = scorer;
    }

    /** 面板读出口（步骤 1 既有端点照抄）。 */
    @GetMapping("/panel")
    public Map<String, Object> panel() {
        List<String> names = panelConfig.getExperts().stream()
                .map(e -> e.name() + (e.toolBeanNames().length > 0
                        ? "(" + String.join(",", e.toolBeanNames()) + ")" : ""))
                .toList();
        return Map.of("experts", names, "maxDebateRounds", panelConfig.getMaxDebateRounds());
    }

    /** 演练辩论环（步骤 2 既有端点照抄）。 */
    @PostMapping("/drill/resolve")
    public DebateOrchestrator.PanelResult drillResolve(@RequestBody DrillRequest request) {
        return orchestrator.drillResolve(request.positions(),
                DrillRules::revise, DrillRules::arbitrate).block();
    }

    /** 仲裁契约演练出口（步骤 3 既有端点照抄）。 */
    @PostMapping("/drill/arbitrate")
    public Map<String, Object> drillArbitrate(@RequestBody DrillRequest request) {
        ReviewPosition a = request.positions().get(0);
        ReviewPosition b = request.positions().get(1);
        ReviewPosition verdict = DrillRules.arbitrate(a, b);
        return verdict == null
                ? Map.of("escalated", true,
                    "reason", "双方均无确定性证据或 severity 平级 → INSUFFICIENT，上抛 HITL")
                : Map.of("verdict", verdict, "escalated", false);
    }

    /** 置信度分级出口：纯函数全链可核（高/中/低三档 → 三种动作）。 */
    @PostMapping("/score")                                                           // ★ 本步新增
    public ConfidenceScorer.ScoredVerdict score(@RequestBody ReviewPosition position,
                                                @RequestParam int agentHits,
                                                @RequestParam boolean sastConfirmed) {
        return scorer.score(position, agentHits, sastConfirmed);
    }

    /** 演练载荷（步骤 2 既有 record 照抄）。 */
    public record DrillRequest(List<ReviewPosition> positions) {}

    /** 演练字面规则（步骤 2 既有类照抄）。 */
    static final class DrillRules {

        private DrillRules() {}

        static ReviewPosition revise(ReviewPosition self, ReviewPosition opponent) {
            boolean mine = self.hasDeterministicEvidence();
            boolean theirs = opponent.hasDeterministicEvidence();
            if (mine == theirs) {
                return self;
            }
            return mine ? self
                    : new ReviewPosition(self.expert(), self.file(), self.line(),
                        opponent.severity(), opponent.stance(),
                        List.of("让步：反方持有确定性证据 [SAST]，我方证据为语义判断"));
        }

        static ReviewPosition arbitrate(ReviewPosition a, ReviewPosition b) {
            boolean aHas = a.hasDeterministicEvidence();
            boolean bHas = b.hasDeterministicEvidence();
            if (aHas == bHas) {
                if (!aHas) {
                    return null;
                }
                return levelOf(a.severity()) > levelOf(b.severity()) ? a : b;
            }
            return aHas ? a : b;
        }

        private static int levelOf(String severity) {
            return switch (severity) {
                case "critical" -> 3;
                case "major" -> 2;
                case "minor" -> 1;
                default -> 0;
            };
        }
    }
}
```

**✅ 立即验证**（重启应用 → 三档分级一次复演，零 LLM）：

```bash
# ① 单专家无 SAST → LOW / HIDE（低置信不打扰开发者）
curl -s -X POST "http://localhost:8081/demo12/debate/score?agentHits=1&sastConfirmed=false" \
  -H "Content-Type: application/json" \
  -d '{"expert":"style","file":"OrderService.java","line":42,"severity":"minor","stance":"SUPPORT","arguments":["命名可读性"]}'
# 预期输出：
# {"expert":"style","file":"OrderService.java","line":42,"severity":"minor","stance":"SUPPORT","confidence":0.4,"grade":"LOW","action":"HIDE"}

# ② 2 专家共识 → MEDIUM / OUTPUT_WITH_NOTE
curl -s -X POST "http://localhost:8081/demo12/debate/score?agentHits=2&sastConfirmed=false" \
  -H "Content-Type: application/json" \
  -d '{"expert":"security","file":"OrderService.java","line":12,"severity":"major","stance":"SUPPORT","arguments":["token 校验缺失"]}'
# 预期输出：
# {"expert":"security","file":"OrderService.java","line":12,"severity":"major","stance":"SUPPORT","confidence":0.7,"grade":"MEDIUM","action":"OUTPUT_WITH_NOTE"}

# ③ 2 专家 + SAST 交叉 → HIGH / OUTPUT（0.6 + 0.1*2 + 0.15 = 0.95 封顶，心算可核）
curl -s -X POST "http://localhost:8081/demo12/debate/score?agentHits=2&sastConfirmed=true" \
  -H "Content-Type: application/json" \
  -d '{"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20"]}'
# 预期输出：
# {"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","confidence":0.95,"grade":"HIGH","action":"OUTPUT"}
```

#### 失败排查

①①号返回 OUTPUT → `actionOf` 的 default 分支被改成 OUTPUT（LOW 必须隐藏）；②③号 confidence 不是 0.95 → `Math.min(0.95, ...)` 封顶漏写（agentHits=3 时 0.6+0.3=0.9，agentHits 更大才触顶）；③ score 400 → `agentHits`/`sastConfirmed` 查询参数没带（`@RequestParam` 无默认值必填）。

### 步骤 5：真实辩论链（DebateOrchestrator 接 LLM 双通道）

**为什么**（三问）：①真实通道是干什么的？——把步骤 2 的演练字面规则换成 LLM 调用：修订通道（互看论据坚持/让步）与仲裁通道（`ArbiterAgent`）——**编排骨架逐字节不动**，换的只是两个函数实现。②为什么此刻需要？——前四步已把骨架纪律（轮上限/分歧复检/升级）与判定契约全部零 LLM 验证完，真实通道只剩"提示词写清契约"这一件事——这是演练通道"验证的就是真纪律"的兑现时刻。③为什么这么写？——`revise` 的提示词把 DrillRules 语义逐条写入（唯反方有 [SAST] → 让步；对等 → 坚持），输出 `entity(ReviewPosition.class)` 结构化回收；仲裁经 `ArbiterAgent`（步骤 3）；LLM 修订不可控地可能连原本无冲突的立场也"改判"——所以 `reviseFn` 只作用于 `disputed` 集合（骨架已保证），无冲突立场永不进 LLM（成本闸门：LLM 调用数 = 分歧数 × 轮数，可预测）；每次修订/仲裁留 `DEBATE|` 结构化日志行（grep 出口，[教程 04-企业级架构主干/02-全链路可观测性] 的工业标签纪律）。本通道依赖 `DEEPSEEK_API_KEY`——失败排查给 drill 通道对照法。

`demo/demo12/devops/debate/DebateOrchestrator.java` **整类替换为**（+真实 LLM 双通道）：

```java
package demo.demo12.devops.debate;

import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/** 辩论编排：冲突检测 → 辩论环（互看论据修订）→ 僵持仲裁/上抛。
 *  步骤 2 骨架（runLoop/findDisputes/opponentOf）逐字节保留；本步整类替换 = 追加 LLM 双通道。 */
@Component
public class DebateOrchestrator {

    private final ExpertPanelConfig panelConfig;
    private final ChatClient.Builder chatClientBuilder;                              // ★ 本步新增
    private final ArbiterAgent arbiter;                                              // ★ 本步新增

    public DebateOrchestrator(ExpertPanelConfig panelConfig,                         // ★ 本步修改：原为单参构造器
                              ChatClient.Builder chatClientBuilder,
                              ArbiterAgent arbiter) {
        this.panelConfig = panelConfig;
        this.chatClientBuilder = chatClientBuilder;
        this.arbiter = arbiter;
    }

    /** 编排产物：已收敛立场 + 上抛立场。 */
    public record PanelResult(List<ReviewPosition> settled, List<ReviewPosition> escalated) {}

    /** 真实链：修订/仲裁走 LLM（契约 = DrillRules 语义的提示词化）。 */
    public Mono<PanelResult> resolve(List<ReviewPosition> positions) {               // ★ 本步新增
        return runLoop(positions, this::revise, arbiter::arbitrateOrDefault);
    }

    /** 演练入口（步骤 2 既有方法照抄：字面规则，判定零 LLM 可复演）。 */
    public Mono<PanelResult> drillResolve(List<ReviewPosition> positions,
                                          BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> reviseFn,
                                          BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> arbitrateFn) {
        return runLoop(positions, reviseFn, arbitrateFn);
    }

    /** 编排骨架（真实/演练共用，步骤 2 逐字节保留）：轮上限内辩论 → 僵持仲裁 → 仲裁无解上抛。 */
    private Mono<PanelResult> runLoop(List<ReviewPosition> positions,
                                      BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> reviseFn,
                                      BiFunction<ReviewPosition, ReviewPosition, ReviewPosition> arbitrateFn) {
        return Mono.fromCallable(() -> {
            List<ReviewPosition> current = new ArrayList<>(positions);
            List<ReviewPosition> disputed = findDisputes(current);
            int rounds = 0;
            for (; rounds < panelConfig.getMaxDebateRounds() && !disputed.isEmpty(); rounds++) {
                List<ReviewPosition> revised = new ArrayList<>(current);
                for (ReviewPosition p : disputed) {
                    ReviewPosition updated = reviseFn.apply(p, opponentOf(p, current));
                    revised.remove(p);
                    revised.add(updated);
                }
                current = revised;
                disputed = findDisputes(current);
                System.out.println("DEBATE|round=" + (rounds + 1) + "|disputed=" + disputed.size());
            }
            List<ReviewPosition> escalated = new ArrayList<>();
            for (ReviewPosition p : disputed) {
                ReviewPosition verdict = arbitrateFn.apply(p, opponentOf(p, current));
                if (verdict == null) {
                    escalated.add(p);
                } else {
                    current.add(verdict);
                }
            }
            System.out.println("DEBATE|settled=" + current.size() + "|escalated=" + escalated.size()
                    + "|roundsUsed=" + rounds);
            return new PanelResult(current, escalated);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 单专家修订（LLM）：契约与 DrillRules.revise 逐条对应——唯反方持 [SAST] → 让步；对等 → 坚持。 */
    private ReviewPosition revise(ReviewPosition self, ReviewPosition opponent) {    // ★ 本步新增
        return chatClientBuilder.build().prompt()
                .system("""
                        你是 %s 评审专家。反方对你的结论提出如下论据。
                        规则：① 反方论据含 [SAST] 确定性标记而你方没有 → 让步（severity/stance 改判为反方）
                        ② 你方论据含 [SAST] 而反方没有 → 坚持
                        ③ 双方对等 → 坚持原立场
                        输出修订后的立场（arguments 必须写明坚持或让步的理由）。
                        """.formatted(self.expert()))
                .user("我方立场：" + self + "\n反方论据：" + opponent.arguments())
                .call()
                .entity(ReviewPosition.class);
    }

    /** 收集同 file:line 上互斥的立场（步骤 2 逐字节保留）。 */
    private List<ReviewPosition> findDisputes(List<ReviewPosition> positions) {
        List<ReviewPosition> disputes = new ArrayList<>();
        for (ReviewPosition p : positions) {
            boolean conflicted = positions.stream()
                    .filter(o -> o != p && !o.expert().equals(p.expert()))
                    .anyMatch(p::conflictsWith);
            if (conflicted && disputes.stream().noneMatch(d ->
                    d.file().equals(p.file()) && d.line() == p.line())) {
                disputes.add(p);
            }
        }
        return disputes;
    }

    private ReviewPosition opponentOf(ReviewPosition p, List<ReviewPosition> positions) {
        return positions.stream()
                .filter(o -> !o.expert().equals(p.expert())
                        && o.file().equals(p.file()) && o.line() == p.line())
                .findFirst()
                .orElse(p);
    }
}
```

配套增量——`ArbiterAgent` 类尾追加编排侧适配方法（既有类增量，整方法追加；`arbitrate` 逐字保留）：

```java
    // ★ 本步新增：编排骨架的仲裁函数形态（null = 上抛）。INSUFFICIENT 与异常都归一为 null，
    //   使真实通道与 DrillRules.arbitrate 的 null 语义逐字节同构（编排骨架零改动）。
    public ReviewPosition arbitrateOrDefault(ReviewPosition a, ReviewPosition b) {
        try {
            ReviewPosition verdict = arbitrate(a, b).block();
            return verdict;
        } catch (Exception e) {
            System.out.println("DEBATE|arbitrate-error|" + e.getClass().getSimpleName());
            return null;
        }
    }
```

`demo/demo12/devops/debate/controller/DebateReviewController.java` **整类替换为**（+真实链入口）：

```java
package demo.demo12.devops.debate.controller;

import demo.demo12.devops.debate.ConfidenceScorer;
import demo.demo12.devops.debate.DebateOrchestrator;
import demo.demo12.devops.debate.ReviewPosition;
import demo.demo12.devops.debate.config.ExpertPanelConfig;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/** 辩论评审端点：panel/辩论环/仲裁/置信度（步骤 1-4）→ 真实链入口（本步）。 */
@RestController
@RequestMapping("/demo12/debate")
public class DebateReviewController {

    private final ExpertPanelConfig panelConfig;
    private final DebateOrchestrator orchestrator;
    private final ConfidenceScorer scorer;

    public DebateReviewController(ExpertPanelConfig panelConfig,
                                  DebateOrchestrator orchestrator,
                                  ConfidenceScorer scorer) {
        this.panelConfig = panelConfig;
        this.orchestrator = orchestrator;
        this.scorer = scorer;
    }

    /** 面板读出口（步骤 1 既有端点照抄）。 */
    @GetMapping("/panel")
    public Map<String, Object> panel() {
        List<String> names = panelConfig.getExperts().stream()
                .map(e -> e.name() + (e.toolBeanNames().length > 0
                        ? "(" + String.join(",", e.toolBeanNames()) + ")" : ""))
                .toList();
        return Map.of("experts", names, "maxDebateRounds", panelConfig.getMaxDebateRounds());
    }

    /** 演练辩论环（步骤 2 既有端点照抄）。 */
    @PostMapping("/drill/resolve")
    public DebateOrchestrator.PanelResult drillResolve(@RequestBody DrillRequest request) {
        return orchestrator.drillResolve(request.positions(),
                DrillRules::revise, DrillRules::arbitrate).block();
    }

    /** 仲裁契约演练出口（步骤 3 既有端点照抄）。 */
    @PostMapping("/drill/arbitrate")
    public Map<String, Object> drillArbitrate(@RequestBody DrillRequest request) {
        ReviewPosition a = request.positions().get(0);
        ReviewPosition b = request.positions().get(1);
        ReviewPosition verdict = DrillRules.arbitrate(a, b);
        return verdict == null
                ? Map.of("escalated", true,
                    "reason", "双方均无确定性证据或 severity 平级 → INSUFFICIENT，上抛 HITL")
                : Map.of("verdict", verdict, "escalated", false);
    }

    /** 置信度分级出口（步骤 4 既有端点照抄）。 */
    @PostMapping("/score")
    public ConfidenceScorer.ScoredVerdict score(@RequestBody ReviewPosition position,
                                                @RequestParam int agentHits,
                                                @RequestParam boolean sastConfirmed) {
        return scorer.score(position, agentHits, sastConfirmed);
    }

    /** 真实辩论链：立场 → LLM 辩论/仲裁 → 分级（LLM 调用数 = 分歧数 × 轮数，预算可预测）。 */
    @PostMapping("/resolve")                                                         // ★ 本步新增
    public Mono<Map<String, Object>> resolve(@RequestBody DrillRequest request) {
        return orchestrator.resolve(request.positions())
                .map(result -> Map.of(
                        "settled", result.settled(),
                        "escalated", result.escalated(),
                        "maxDebateRounds", panelConfig.getMaxDebateRounds()));
    }

    /** 演练载荷（步骤 2 既有 record 照抄）。 */
    public record DrillRequest(List<ReviewPosition> positions) {}

    /** 演练字面规则（步骤 2 既有类照抄）。 */
    static final class DrillRules {

        private DrillRules() {}

        static ReviewPosition revise(ReviewPosition self, ReviewPosition opponent) {
            boolean mine = self.hasDeterministicEvidence();
            boolean theirs = opponent.hasDeterministicEvidence();
            if (mine == theirs) {
                return self;
            }
            return mine ? self
                    : new ReviewPosition(self.expert(), self.file(), self.line(),
                        opponent.severity(), opponent.stance(),
                        List.of("让步：反方持有确定性证据 [SAST]，我方证据为语义判断"));
        }

        static ReviewPosition arbitrate(ReviewPosition a, ReviewPosition b) {
            boolean aHas = a.hasDeterministicEvidence();
            boolean bHas = b.hasDeterministicEvidence();
            if (aHas == bHas) {
                if (!aHas) {
                    return null;
                }
                return levelOf(a.severity()) > levelOf(b.severity()) ? a : b;
            }
            return aHas ? a : b;
        }

        private static int levelOf(String severity) {
            return switch (severity) {
                case "critical" -> 3;
                case "major" -> 2;
                case "minor" -> 1;
                default -> 0;
            };
        }
    }
}
```

**✅ 立即验证**（重启应用 → 真实链跑通 + 演练链回归零破坏。真实链依赖 `DEEPSEEK_API_KEY`；drill 通道全链零 LLM 随时可验）：

```bash
# ① 真实链（LLM）：[SAST] 一方 vs 语义反方 → 提示词契约引导 1 轮内让步或仲裁裁决
curl -s -X POST http://localhost:8081/demo12/debate/resolve \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20 未验证输入命中规则注入-01"]},
    {"expert":"test","file":"OrderService.java","line":12,"severity":"minor","stance":"OPPOSE","arguments":["上游 createOrder 已做白名单校验"]}]}' ; echo
# 预期输出（形态判据：escalated 可为空——[SAST] 一方按契约胜出或反方让步；settled 内 [SAST] 方立场保持 critical/SUPPORT；
# 数值因 LLM 非确定性而异，判据 = escalated=false 且 settled 含 [SAST] 方原结论）：
# {"settled":[...含 security critical/SUPPORT...],"escalated":[],"maxDebateRounds":2}

# ② 演练链回归（零 LLM）：步骤 2 ① 号用例原样重放，预期输出逐字不变
curl -s -X POST http://localhost:8081/demo12/debate/drill/resolve \
  -H "Content-Type: application/json" \
  -d '{"positions":[
    {"expert":"security","file":"OrderService.java","line":12,"severity":"critical","stance":"SUPPORT","arguments":["[SAST] CWE-20 未验证输入命中规则注入-01"]},
    {"expert":"test","file":"OrderService.java","line":12,"severity":"minor","stance":"OPPOSE","arguments":["上游 createOrder 已校验"]}]}' ; echo
# 预期输出：与步骤 2 ① 号逐字一致（骨架零改动的回归判据）

# ③ 轮上限日志：真实链永不收敛对立场（两个都说 [SAST]）跑一次，grep 轮数 ≤ 2
grep -c "DEBATE|round=" <(重启后跑 ② 的应用日志) 
# 预期输出：≤ 2（maxDebateRounds 预算闸门在真实通道同样生效）
```

#### 失败排查

①真实链 401/超时 → `DEEPSEEK_API_KEY` 未设置或网络不可达（先跑 ② 确认骨架无恙再查模型端点）；②真实链修订把无冲突立场也改了 → `reviseFn` 被作用到全量立场（骨架只对 `disputed` 调用——对照 `runLoop` 逐字核对）；③轮数超 2 → `runLoop` 循环条件被改（`rounds < panelConfig.getMaxDebateRounds()` 逐字核对）；④仲裁总报错 → `ArbiterAgent.arbitrateOrDefault` 的 try 块吞掉了配置错误（看 `DEBATE|arbitrate-error|` 日志行的异常类名定位）。

### 步骤 6：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 面板配置化 | 增删专家改配置不改 Java 代码；`/panel` 清单与配置一致 | 步骤 1 `/panel` curl + 改 yaml 重启复跑 |
| 2 | 分歧解决率 | drill 三场景：[SAST] 单方 → 1 轮收敛；对等 → 2 轮仲裁/上抛；无分歧 → 零轮（100% 按契约消化，确定性通道） | 步骤 2 ①②③ + 步骤 5 ② 回归 |
| 3 | 辩论预算 | 轮上限 2 生效、无死循环、日志 `DEBATE\|round=` ≤ 2 行 | 步骤 2 ② 日志 + 步骤 5 ③ |
| 4 | 仲裁纪律 | 三条契约规则逐条 curl 可核；真通道零新发现抽检（LLM 非确定性，抽 5 次核对裁决论据均来自双方 arguments） | 步骤 3 ①②③ + 步骤 5 ① 人工核对 |
| 5 | 置信度联动 | 三档 → 三动作全对；低置信 0 条直达开发者（HIDE） | 步骤 4 ①②③ |
| 6 | 跨域纪律 | debate 域对 review/graph 等 9 个语义域 import 为 0（唯一域外引用 = 无；`ChatClient.Builder` 是 Spring AI 契约非业务域） | `grep -rn "import demo.demo12.devops.\(review\|graph\|testgen\|ci\|workflow\|eval\|security\|qa\|index\)" demo/demo12/devops/debate/` 零命中 |
| 7 | 基线零改动 | 01-10 篇全部类零替换零增量 | `git diff` 不出现 debate 以外 java 块变更 |
| 8 | 静态纪律 | 全篇无 `@Test`/JUnit/mvn test、零 ThreadLocal、零手写 JSON 字面量（curl/LLM 契约文本豁免） | `grep -rn "@Test\|Mockito\|ThreadLocal" demo/demo12/devops/debate/` 零命中 |

**全篇回归**（重启应用后按序重跑）：步骤 1 `/panel` → 步骤 2 ①②③ → 步骤 3 ①②③ → 步骤 4 ①②③ → 步骤 5 ②（演练链零 LLM 全链复验）；步骤 5 ① 真实链按 API Key 可用性选跑。失败排查：回归某步与首次结果不一致 → 该步对应类的"照抄"块被后续步骤误改（对照各步"既有端点照抄"注记逐字核对）；`/panel` 404 → 配置类被误删 `@Component`。

## 4. 学习态 → 生产态迁移清单

| 学习态等价物 | 生产态形态 | 替换缝 |
|-------------|-----------|--------|
| 立场由演练载荷注入（`/drill/resolve`、`/resolve` 请求体） | review 域 `ReviewOrchestrator` fan-out 产出立场后调 debate 端点（跨服务 HTTP），工具真实挂载（`SastTools`/`CodeIndexTools`/`CompliancePolicyRetriever`、测试专家挂 v9 `impactOf`） | 立场来源替换；`ReviewPosition` 契约不变 |
| 演练字面规则（`DrillRules.revise/arbitrate`） | 即真实 LLM 提示词的判定契约（已同步实现），规则本身留在测试侧做回归闸门 | 无需替换——字面规则是质量门不是等价物 |
| `DEBATE|` 结构化日志行 | Micrometer 指标（辩论轮数分布/收敛率/上抛率）+ Observation Span | 日志行追加标签字段 |
| 低置信隐藏区为内存语义（`HIDE` 动作返回调用方） | 隐藏区持久化 + 30 天归档 + 反馈回流升级（`FalsePositiveLibrary` 正样本通道接 `score` 重算） | `ConfidenceScorer` 上游消费方扩展，score 纯函数不动 |
| `pgvector`（无） | 测试专家影响分析证据经 v9 图谱服务 + 合规专家 pgvector 策略检索 | review 域装配侧（本篇零改动） |

## 5. 验收标准（v10 辩论共识收口）

| 验收项 | 达标标准 | 本迭代 |
|--------|---------|--------|
| 面板配置化 | 专家 = 配置项（增删专家不改 Java 代码） | ✅ 步骤 1 |
| 分歧解决纪律 | 确定性通道 100% 按契约消化（收敛/仲裁/上抛三路均可 curl 复演） | ✅ 步骤 2/3 |
| 辩论预算 | 轮上限 2 生效，无死循环（LLM 调用数 = 分歧数 × 轮数，可预测） | ✅ 步骤 2 ② + 步骤 5 ③ |
| 仲裁纪律 | 仲裁零新发现（契约字面版 curl 可核 + 真通道抽检） | ✅ 步骤 3 |
| 置信度联动 | 低置信评论 0 条直达开发者（HIDE）；分级纯函数三档全对 | ✅ 步骤 4 |
| 未提前引入后续能力 | 未做 CI 自愈（12 篇） | ✅ |

### 5.1 本节核对（验收口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 验收项可度量 | 六项均含数值或可判定标准（配置化、100% 契约消化、轮限 2、零新发现、0 条直达、未引入），非空话 |
| 2 | 每项有代码落点 | 面板配置化 → 步骤 1 `ExpertPanelConfig`；分歧消化 → 步骤 2 `runLoop`；轮限 → 步骤 1 `maxDebateRounds`；仲裁 → 步骤 3 `ArbiterAgent`；置信度 → 步骤 4 `ConfidenceScorer` |

## 6. 本迭代的 ADR

> **编号说明**：旧稿 ADR-729/730/731 与 10 篇冲突（10 篇已占 727-729，728=反向 BFS、729=图检索契约）——本篇三条顺延为 **ADR-730/731/732**；[13-ADR架构决策记录] 对账时按本篇口径统一。

| # | 决策 | 理由 |
|----|------|------|
| ADR-730 | 专家面板配置化（定义 = Prompt + 工具挂载声明） | 专家组合是业务策略，改面板不该改代码（呼应 ADR-719 流程声明式） |
| ADR-731 | 分歧走"辩论轮（≤2）+ 仲裁"，仲裁禁止新发现 | 消化分歧降 HITL 负担；重审降低 precision（ADR-704 红线不变）；确定性证据优先让裁决可复演 |
| ADR-732 | 置信度分级联动动作（低置信隐藏 + 反馈回流升级） | 单专家无证据评论历史误报 ~18%；生死线 <5%（ADR-724）需要分级手段 |

### 6.1 本节核对（ADR 730-732 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 每条 ADR 有代码落点 | 730 → 步骤 1 `ExpertPanelConfig`；731 → 步骤 2 辩论环 + 步骤 3 仲裁禁新发现；732 → 步骤 4 `ConfidenceScorer` 分级 |
| 2 | 与 13-ADR 总账衔接 | ADR-730/731/732 编号顺延史已登记（727-729 = 10 篇图谱），[13-ADR架构决策记录] 对账时按本篇口径统一 |
| 3 | 既有红线延伸 | 731 呼应 ADR-704（仲裁不重审）、732 呼应 ADR-724（误报率生死线），文中已显式标注 |

## 7. v10 的痛点（驱动下一迭代）

评审深化把"看得准"解决了，但 CI 侧还是"看得见、治不了"：v4 诊断只读 + 全部动作人工审批——flaky 测试也要人点重试（占审批量 60%），夜间失败没人响应平均挂 8 小时；流水线越来越慢（P50 从 25 分钟涨到 41 分钟）也没人知道慢在哪。**需要 CI 自愈分级 + 瓶颈分析**。→ [12-CICD自愈与瓶颈优化.md](12-CICD自愈与瓶颈优化.md)

> 本节核对（一句话）：v10 痛点（flaky 也要人点、夜间挂 8h、P50 涨无归因）与下一迭代 [12 篇]"自愈分级+瓶颈分析"方案一一对应，痛点不被搁置即 PASS。

## 8. 总结

v10 把评审从"并列 fan-out"深化为"角色分工 + 辩论共识"：`ExpertPanelConfig` 让专家面板配置化（默认安全/性能/风格/测试四专家，测试专家的 v9 影响分析证据以论据进入立场）、`DebateOrchestrator` 做分歧检测 → 辩论轮（上限 2，预算闸门）→ 仲裁调度——**编排骨架与演练字面规则逐字节共用**（步骤 2 全链零 LLM 可验，步骤 5 换 LLM 双通道零骨架改动）、`ArbiterAgent` 只裁决不重审（INSUFFICIENT 才上抛）、`ConfidenceScorer` 让置信度第一次真正联动动作（高置信输出/中置信带注/低置信隐藏待反馈回流）。**仲裁禁新发现与低置信隐藏是对 ADR-704/724 两条既有红线的工程化延伸**（ADR-730/731/732）。API 全部对齐 [附录 05-SpringAI2-API基准/02-Tool与Observation真实API]（`entity(Class)` 真实 API、`ChatClient.Builder` prototype、boundedElastic 阻塞隔离）。

> 本节核对（一句话）：总结中四组件（ExpertPanelConfig、DebateOrchestrator、ArbiterAgent、ConfidenceScorer）分别对应步骤 1、2/5、3、4；"红线延伸"对应 ADR-704/724，与正文口径一致即 PASS。

**下一篇**：12-CICD自愈与瓶颈优化——错误签名分组、根因自动定位、分级自愈动作、关键路径瓶颈分析。
