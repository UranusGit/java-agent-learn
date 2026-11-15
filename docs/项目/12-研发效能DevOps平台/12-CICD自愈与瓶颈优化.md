# 项目 12：研发效能 DevOps 平台 — 12-进阶迭代三：CICD自愈与瓶颈优化

> **定位**：把 v4 的"只读诊断 + 全人工审批"升级为**分级自愈**——失败聚类从单次构建内升级为**跨构建错误签名库**（历史统计驱动决策）、自愈动作**分级**（flaky 重试/换 runner 可自动带预算熔断，回滚/改代码必须 HITL——ADR-733 对 ADR-713 的显式修订）、根因定位关联**日志/Trace/代码三源**、流水线**瓶颈分析**（关键路径识别 + 并行化建议，数字全部来自测量）。**本篇代码完整可手写**，全部落在 `demo.demo12.devops.healing/` CI 自愈与瓶颈域（11 篇终态 = 本篇读者落盘基线：index/qa/review/testgen/ci/workflow/eval/security/graph/debate 十域均已就位，本篇对既有域**零改动**——跨域借力全走 HTTP 自环）。
>
> **读者画像**：已完成 [11-多Agent评审深化](11-多Agent评审深化.md)。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，整类/绿地类登场块豁免）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——签名库（步骤 1）、分级策略（步骤 2）、自愈执行（步骤 3）、三源根因（步骤 4）、瓶颈分析（步骤 5）互不提前。
>
> 「遇到阻塞？→ [教程 11-企业级架构主干/03-全链路可观测性 §Trace]、[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流 §风险分级]、[教程 11-企业级架构主干/11-容错与弹性设计 §熔断]；API 真实性以 [教程 23-SpringAI2-API基准/02-Tool与Observation真实API] 为准」


## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 跨构建**错误签名库**（签名 → 历史出现次数/flaky 率/连败计数）② 自愈动作**分级**（RETRY_FLAKY/SWAP_RUNNER 自动；ROLLBACK/APPLY_FIX 人工）③ 自愈**预算与熔断**（单 build 最多 3 次、同签名连败 3 次停手）④ 根因三源关联（签名 → 同链路日志簇 → 代码影响面）⑤ 流水线**瓶颈分析**（step 时长 → 关键路径 → 并行化建议） |
| **影响了哪些模块** | 新增 `healing/` 语义域五件（SignatureStats/HealingPolicy/SelfHealingService/TraceCorrelator/BottleneckAnalyzer——旧 perf 包的 BottleneckAnalyzer 单类按四层判定④归并本域，不建 perf/）+ `healing/controller/HealingController`（00 树微调补记项，收官回填）；既有域**零改动**：自愈执行借 04 篇 ci 域 HITL 通道、根因定位借 04 篇聚类与 10 篇 graph 影响面（全走 HTTP 自环） |
| **架构如何演进** | 诊断管线（v4 只读）→ 签名统计层 + 分级策略引擎 + 预算熔断 + 三源根因 + 瓶颈测量管线 |
| **上一版痛点是什么** | flaky 测试也要人点重试（占审批量 60%，夜间失败平均挂 8 小时）；全部动作一刀切 HITL 是 ADR-713 的过度保守；流水线 P50 从 25 分钟涨到 41 分钟无量化归因 |

> **本迭代验收**（详见步骤 6 验收矩阵）：① flaky 自动重试恢复率 ≥ 80% ② 自愈类 MTTR 从 20 分钟 → ≤ 3 分钟 ③ 高风险动作 100% HITL ④ 熔断生效（连败停手）⑤ 瓶颈建议 100% 引用测量数字。

### 1.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全 | 新增需求/影响模块/架构演进/上一版痛点四行均有；痛点（flaky 也人点、夜间挂 8h、P50 涨无归因）承接 11 篇末尾 |
| 2 | 新增模块落点 | healing 五件与 00 篇 §3.1 树 healing 段逐字一致；controller 为 00 树微调补记项（本篇正文已注明） |
| 3 | 架构演进可落地 | "签名统计 → 分级策略 → 预算熔断 → 三源根因 → 瓶颈测量"与步骤 1-5 一一对应 |

## 2. 从"只读诊断"到"分级自愈"

### 2.1 ADR-713 的修订：不是推翻，是分层

v4 定下的 ADR-713（"诊断只读，修复 HITL 审批"）在当时是对的——没有历史统计，任何自动动作都是盲赌。v11 有了跨构建签名库后，**证据足以支撑分层**：

| 动作 | 风险特征 | v11 策略 |
|------|---------|---------|
| RETRY_FLAKY（重试 flaky 测试/单 step） | 无代码变更、无生产影响、可重复 | **自动**（历史 flaky 率 ≥ 70% 且出现 ≥ 5 次才触发，带审计） |
| SWAP_RUNNER（换构建机重调度） | 无代码变更、环境类失败 | **自动**（同上，审计 + 可一键关闭） |
| ROLLBACK（回滚上一绿版本） | 影响线上 | **HITL**（审批闸门，超时升级） |
| APPLY_FIX（改代码/配置） | 永久性变更 | **HITL**（v4 的 `CiFixApprovalManager` 通道不变） |

> **修订纪律**（呼应 [13-ADR架构决策记录 §ADR 使用规范]）：ADR-713 状态从"采纳"改为"被 ADR-733 修订"（编号说明：旧稿此决策编 732，与 11 篇 730-732 冲突，本篇三条顺延为 **733/734/735**，13 篇对账时按本篇口径统一），修订记录写明新证据（签名库 + 历史统计）——不是静默改主意。

### 2.2 自愈决策流：签名 → 统计 → 分级 → 预算

```mermaid
flowchart TB
    subgraph IN["失败输入（04 篇管线产出）"]
        SIG["template_signature<br/>（Drain 模板签名）"]
        BUILD["buildId + stepType"]
    end
    subgraph STATS["签名统计层（跨构建）"]
        HIT["历史出现 N 次"]
        FLAKY["flaky 率 = 重试成功/出现"]
        CTR["连败计数（最近窗口）"]
    end
    subgraph DECIDE["策略引擎（分级）"]
        AUTO["自动：flaky 率 ≥ 70% 且 ≥5 次<br/>→ RETRY_FLAKY / SWAP_RUNNER"]
        HUMAN["人工：ROLLBACK / APPLY_FIX<br/>→ 上抛 04 篇 HITL 通道"]
        STOP["熔断：同签名连败 3 次<br/>→ 停手转人工"]
    end
    subgraph BUDGET["预算闸门"]
        MAXP["单 build 自愈 ≤ 3 次"]
        AUD["全量审计 HEAL| 日志行"]
    end

    SIG & BUILD --> STATS
    HIT & FLAKY & CTR --> DECIDE
    AUTO --> BUDGET
    HUMAN --> BUDGET
    STOP --> BUDGET
    BUDGET --> R["结果：HEALED / ESCALATED / CIRCUIT_BROKEN"]
    style AUTO fill:#e8f5e9
    style HUMAN fill:#ffebee
    style STOP fill:#ffcdd2
    style BUDGET fill:#fff9c4
```

**为什么必须有熔断**：自动重试的最大风险是"自愈风暴"——一个真 bug 的测试失败被反复重试，烧光 runner 资源还掩盖问题。同签名连续 3 次自愈失败即熔断转人工，是把"自动"关在笼子里的最后一道闸（[教程 11-企业级架构主干/11-容错与弹性设计 §熔断]）。

### 2.3 根因三源关联：签名簇 + 同链路日志 + 代码影响面

```mermaid
sequenceDiagram
    participant CI as CI 失败事件
    participant H as SelfHealingService
    participant S as SignatureStats（签名库）
    participant C as 04 篇聚类（HTTP 自环）
    participant G as 10 篇图谱（HTTP 自环）
    participant A as 人工队列（04 篇 HITL）

    CI->>H: build #9021 失败（step=TEST）
    H->>S: 签名 OrderService#place 断言失败 查历史
    S-->>H: 出现 10 次，flaky 率 80%，连败 0
    H->>S: 决策 RETRY_FLAKY（预算 1/3）
    H->>H: 自动动作执行 → HEALED，台账回填闭环
    Note over H,A: 另一例：签名连败 3 次 → 熔断，零自动动作
    CI->>H: build #9035 失败（step=DEPLOY）
    H->>C: 自环 GET /demo12/ci/drill/cluster/9035
    C-->>H: 同 build 其他失败簇（同链路关联）
    H->>G: 自环 GET /demo12/graph/{repo}/impact
    G-->>H: 变更方法影响 3 方法 + 测试 2 个（riskScore）
    H->>A: ROLLBACK 属高风险 → ESCALATED 上抛（附根因链）
```

**Trace 关联的落点**：v4 的 `LogEntry` 已有 `traceId` 字段（当时只做了存储没做消费）——本迭代把它用起来：学习态经 04 篇聚类出口取"同 build 全部失败簇"，同链路关联在聚类粒度上表达（生产态按 traceId 反查同链路全部日志行，替换缝=数据源方法）。

### 2.4 瓶颈分析：关键路径，不是"感觉慢"

流水线优化最常见的错误是优化非关键路径（把 2 分钟的 step 优化到 1 分钟，总时长纹丝不动）。正确做法是**测量每 step 时长 → 计算关键路径 → 只对关键路径给并行化建议**——数字全部来自测量（学习态=演练注入的 step timing，生产态=webhook 写入的测量表 + Micrometer 直方图），LLM 只负责把"分片方案"表述成可执行建议——**确定性优先、LLM 收尾**在性能域的同一套打法（ADR-702）。

### 2.5 本节核对（自愈分级 / 熔断 / 根因三源 / 瓶颈关键路径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 动作分级清晰 | 2.1 表四动作（RETRY_FLAKY/SWAP_RUNNER 自动；ROLLBACK/APPLY_FIX HITL）与步骤 2 `HealingPolicy.Action` 枚举、步骤 3 switch 分支对应 |
| 2 | 熔断/预算纪律可读 | 2.2「单 build ≤3 次、连败 3 次熔断」（防自愈风暴）与步骤 2 `MAX_HEALS_PER_BUILD`/`CIRCUIT_BREAK_THRESHOLD` 常量一致 |
| 3 | 根因三源与瓶颈关键路径清楚 | 2.3 聚类簇+图谱影响面对应步骤 4 `TraceCorrelator`；2.4 只对关键路径提建议对应步骤 5 `BottleneckAnalyzer` |

## 3. 步骤流

> **落位口径**：本篇全部新类落 `demo.demo12.devops.healing/`（00 篇 §3.1 树 healing 段五件 + controller 为 00 树微调补记项——同 02-11 篇先例，收官回填时补树行）；载荷 record 全部嵌套进唯一生产者类体（`healing/` 目录顶层只出五件 + controller）；跨域借力（ci 聚类/graph 影响面）全走 HTTP 自环 + 嵌套视图承接，healing 域对十一个既有域 **import 零命中**；`ChatClient` 注入 05 篇 `RagConfig` 的 `@Primary` 平台单例（地基纪律线先例）。学习态**零新依赖零新配置**：PG `ci_log`/`healing_log`/`pipeline_step_timing` 三表 → 内存台账（字段与查询语义打全，签名即替换缝，DDL 留 §6 生产态）；真实 CI API 重试调用 → `HEAL|` 结构化日志行（动作执行唯一留痕出口，与 04 篇 `ACTION|` 同款纪律）。

本篇目录总览（树上每个文件都在正文真实出现）：

```text
demo/demo12/devops/healing/              # 第二层·CI 自愈与瓶颈域（12，二轮 v11）：签名库分级自愈
├── controller/HealingController.java    # 步骤 1 骨架（签名库演练出口）→ 2 策略出口 → 3 自愈主链 → 4 根因 → 5 瓶颈（类内追加，改动点见 ★ 标注）
├── SignatureStats.java                  # 步骤 1：跨构建签名库（统计三元组 + 审计台账嵌套类体）
├── HealingPolicy.java                   # 步骤 2：动作分级策略（含预算/熔断常量）
├── SelfHealingService.java              # 步骤 3：自愈编排（熔断→预算→分级执行→审计回填）
├── TraceCorrelator.java                 # 步骤 4：三源根因关联（ci 聚类 + graph 影响面，HTTP 自环）
└── BottleneckAnalyzer.java              # 步骤 5：瓶颈分析（关键路径纯函数 + LLM 建议表述）
```

### 步骤 1：失败签名库 SignatureStats（跨构建统计 + 审计台账）

**为什么**（三问）：①`SignatureStats` 是干什么的？——跨构建的"失败签名历史档案"：每个 Drain 模板签名记录出现次数、重试成功次数（flaky 率的分子分母）、最近连败计数——这是分级决策的**证据层**，没有它任何自动动作都是盲赌（ADR-713 当年一刀切的理由正是缺这层数据）。②为什么此刻需要？——v11 的主题就是"证据达标才自动"：签名库是全篇第一个类，步骤 2 的策略引擎和步骤 3 的执行层都只读它，读侧先立（01-11 篇台账先例）才能被 curl 验证。③为什么这么写？——统计与审计台账**同源**：`HealingOutcome`（每次自愈的结果流水）嵌套进 `SignatureStats` 类体（唯一生产者/唯一读者都是统计层，载荷嵌套纪律），flaky 率直接从台账反推（`healed/occurrences`）而不是另建一张统计表——两张表必然漂移，一份流水两种读法永不漂移；连败计数取"最近 3 条流水"窗口内 FAILED 数（与熔断阈值同常量）。

`demo/demo12/devops/healing/SignatureStats.java`（绿地类整类登场；审计台账 `HealingOutcome` 嵌套进唯一生产者类体）：

```java
package demo.demo12.devops.healing;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** 跨构建失败签名库：flaky 率/连败计数做分级决策的证据层；自愈结果流水（审计）与统计同源。 */
@Component
public class SignatureStats {

    public record Stats(int occurrences, double flakyRate, int consecutiveFailures) {}

    /** 自愈结果流水（学习态内存台账；生产态 = healing_log 表，字段一一对应）。 */
    public record HealingOutcome(long buildId, String signature, String outcome,
                                 String detail, Instant at) {}

    private final Map<String, List<HealingOutcome>> ledger = new ConcurrentHashMap<>();

    /** 记一次自愈结果（HEALED/FAILED/ESCALATED/CIRCUIT_BROKEN）——审计与统计的唯一写入点。 */
    public void record(long buildId, String signature, String outcome, String detail) {
        ledger.computeIfAbsent(signature, k -> new ArrayList<>())
                .add(new HealingOutcome(buildId, signature, outcome, detail, Instant.now()));
    }

    /** 签名统计：出现次数 = 同签名失败注入数；flaky 率 = HEALED / 出现；连败 = 最近 3 条流水内 FAILED 数。 */
    public Stats of(String signature) {
        List<HealingOutcome> outcomes = ledger.getOrDefault(signature, List.of());
        long healed = outcomes.stream().filter(o -> o.outcome().equals("HEALED")).count();
        int consecutive = 0;
        for (int i = outcomes.size() - 1; i >= 0 && i >= outcomes.size() - 3; i--) {
            if (outcomes.get(i).outcome().equals("FAILED")) {
                consecutive++;
            } else {
                break;
            }
        }
        double flakyRate = outcomes.isEmpty() ? 0.0 : (double) healed / outcomes.size();
        return new Stats(outcomes.size(), flakyRate, consecutive);
    }

    /** 审计读出口：全量流水按签名分组（验证出口之一，SIEM/对账用）。 */
    public Map<String, List<HealingOutcome>> allOutcomes() {
        return ledger.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> List.copyOf(e.getValue())));
    }
}
```

`demo/demo12/devops/healing/controller/HealingController.java`（骨架；步骤 1 只挂签名库演练与统计出口）：

```java
package demo.demo12.devops.healing.controller;

import demo.demo12.devops.healing.SignatureStats;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** CI 自愈与瓶颈端点：签名库演练/统计（步骤 1）→ 策略（步骤 2）→ 自愈主链（步骤 3）→ 根因（步骤 4）→ 瓶颈（步骤 5）。 */
@RestController
@RequestMapping("/demo12/healing")
public class HealingController {

    private final SignatureStats stats;

    public HealingController(SignatureStats stats) {
        this.stats = stats;
    }

    /** 演练注入：模拟"某签名第 N 次失败"（生产态 = CI webhook 失败事件，签名由 Drain 管线产出）。 */
    public record FailureRequest(long buildId, String signature) {}   // 嵌套进唯一消费者

    @PostMapping("/drill/failure")   // ★ 本步新增：签名失败演练注入
    public Map<String, Object> failure(@RequestBody FailureRequest req) {
        stats.record(req.buildId(), req.signature(), "FAILED", "演练注入：构建失败");
        return Map.of("recorded", true, "buildId", req.buildId());
    }

    /** 签名统计出口（读侧先立——策略引擎与自愈执行都只读它）。 */   // ★ 本步新增：统计出口
    @GetMapping("/drill/stats/{signature}")
    public SignatureStats.Stats statsOf(@PathVariable String signature) {
        return stats.of(signature);
    }

    /** 审计台账出口（全量流水，SIEM/对账用）。 */   // ★ 本步新增：台账出口
    @GetMapping("/drill/outcomes")
    public Map<String, List<SignatureStats.HealingOutcome>> outcomes() {
        return stats.allOutcomes();
    }
}
```

**✅ 立即验证**（注入 5 次同签名失败 → 读统计 → 读台账）：

```bash
for i in 1 2 3 4 5; do
curl -s -X POST "http://localhost:8081/demo12/healing/drill/failure" \
  -H "Content-Type: application/json" \
  -d "{\"buildId\":900$i,\"signature\":\"flaky-test:OrderService#place\"}" > /dev/null
done
# 预期输出（每次）：{"recorded":true,"buildId":9001}（9001~9005 递增）

# 注：%23 是 # 的 URL 编码——# 在 path 里会截断 URL 必须转义（签名原文 = flaky-test:OrderService#place，与上方 -d 里注入的一致）
curl -s "http://localhost:8081/demo12/healing/drill/stats/flaky-test:OrderService%23place"
# 预期输出（出现 5 次、零自愈成功、连败 3——最近 3 条流水全 FAILED）：
# {"occurrences":5,"flakyRate":0.0,"consecutiveFailures":3}

curl -s "http://localhost:8081/demo12/healing/drill/outcomes"
# 预期输出（台账按签名分组，5 条流水 outcome 全 FAILED，at 为 ISO 时间戳）：
# {"flaky-test:OrderService#place":[{"buildId":9001,"signature":"flaky-test:OrderService#place","outcome":"FAILED","detail":"演练注入：构建失败","at":"..."}, ...]}
```

失败排查：①stats 返回全 0→签名 URL 未编码（`#` 必须写 `%23`，否则被当锚点截断）；②台账只有 1 条→for 循环没跑满 5 次（`buildId` 递增可见即成功）；③404→路由前缀不是 `/demo12/healing`（对照 `@RequestMapping`）。

### 步骤 2：HealingPolicy 分级策略（含预算/熔断常量）

**为什么**（三问）：①`HealingPolicy` 是干什么的？——分级决策的**纯判定器**：签名 + 统计三元组 → `Decision(action, reason, automatic)`。红线规则硬编码在类内：ROLLBACK/APPLY_FIX 永不自动（无论统计多漂亮）——策略表只是"加速器"（命中即按表执行），不是"越权器"。②为什么此刻需要？——签名库（步骤 1）已能给证据，下一步自愈执行（步骤 3）需要有人"拍板"：拍板逻辑独立成纯函数，才能被 curl 在**不启 LLM、不执行动作**的前提下穷举验证（04 篇 `drillHypothesize` 纪律：判定契约先可验）。③为什么这么写？——决策是纯函数（无副作用），预算与熔断是**执行层**纪律不是策略层纪律（同一签名换个 build 预算重置，连败是全局历史）——所以 `MAX_HEALS_PER_BUILD`/`CIRCUIT_BREAK_THRESHOLD` 作为公共常量放本类（全篇唯一引用点），执行在步骤 3；无显式策略时的默认规则取保守值（出现 ≥5 次且 flaky 率 ≥70% 才自动），低频新签名一律 HUMAN_ONLY——**证据不支持自动就不自动**。

`demo/demo12/devops/healing/HealingPolicy.java`（绿地类整类登场；`Decision` 嵌套进唯一生产者）：

```java
package demo.demo12.devops.healing;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 分级策略引擎：签名 → 动作分级。ROLLBACK/APPLY_FIX 永不自动（ADR-733 对 ADR-713 的修订边界）。 */
@Component
public class HealingPolicy {

    public enum Action { RETRY_FLAKY, SWAP_RUNNER, ROLLBACK, APPLY_FIX, HUMAN_ONLY }

    public static final int MAX_HEALS_PER_BUILD = 3;      // 预算：单 build 自愈上限（执行层消费）
    public static final int CIRCUIT_BREAK_THRESHOLD = 3;  // 熔断：同签名连败阈值（执行层消费）

    /** 显式策略表：签名 → 动作（学习态内存表，drill 出口维护；生产态 = healing_policy 表，人工沉淀/高频签名升华）。 */
    private final Map<String, Action> policies = new ConcurrentHashMap<>();

    public record Decision(Action action, String reason, boolean automatic) {}

    public Decision decide(String signature, SignatureStats.Stats s) {
        Action configured = policies.get(signature);
        if (configured != null) {
            boolean automatic = configured == Action.RETRY_FLAKY || configured == Action.SWAP_RUNNER;
            return new Decision(configured, "策略表命中", automatic);
        }
        // 无显式策略：历史 flaky 率达标走 RETRY_FLAKY；低频新签名保守转人工
        if (s.occurrences() >= 5 && s.flakyRate() >= 0.7) {
            return new Decision(Action.RETRY_FLAKY,
                    "flaky 率 %.0f%%（%d 次）".formatted(s.flakyRate() * 100, s.occurrences()), true);
        }
        return new Decision(Action.HUMAN_ONLY,
                "签名低频（%d 次）或 flaky 率 %.0f%% 不足，证据不支持自动"
                        .formatted(s.occurrences(), s.flakyRate() * 100), false);
    }

    /** 策略表维护出口（生产态 = 管理端点写 healing_policy 表）。 */
    public void configure(String signature, Action action) {
        policies.put(signature, action);
    }
}
```

`demo/demo12/devops/healing/controller/HealingController.java` **整类替换**（承接步骤 1 终态：构造器追加 `HealingPolicy`，追加策略维护与判定出口）：

```java
package demo.demo12.devops.healing.controller;

import demo.demo12.devops.healing.HealingPolicy;
import demo.demo12.devops.healing.SignatureStats;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/healing")
public class HealingController {

    private final SignatureStats stats;
    private final HealingPolicy policy;   // ★ 本步新增：分级策略注入

    public HealingController(SignatureStats stats, HealingPolicy policy) {   // ★ 本步修改：原为单参
        this.stats = stats;
        this.policy = policy;
    }

    /** 演练注入（步骤 1 既有，逐字保留）。 */
    public record FailureRequest(long buildId, String signature) {}

    @PostMapping("/drill/failure")
    public Map<String, Object> failure(@RequestBody FailureRequest req) {
        stats.record(req.buildId(), req.signature(), "FAILED", "演练注入：构建失败");
        return Map.of("recorded", true, "buildId", req.buildId());
    }

    /** 签名统计出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/stats/{signature}")
    public SignatureStats.Stats statsOf(@PathVariable String signature) {
        return stats.of(signature);
    }

    /** 审计台账出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/outcomes")
    public Map<String, List<SignatureStats.HealingOutcome>> outcomes() {
        return stats.allOutcomes();
    }

    /** 策略表维护（drill 通道；生产态 = 管理端点 + 鉴权）。 */   // ★ 本步新增：策略维护
    public record PolicyRequest(String action) {}   // RETRY_FLAKY / SWAP_RUNNER / ROLLBACK / APPLY_FIX

    @PostMapping("/drill/policy/{signature}")
    public Map<String, String> configure(@PathVariable String signature,
                                         @RequestBody PolicyRequest req) {
        policy.configure(signature, HealingPolicy.Action.valueOf(req.action()));
        return Map.of("configured", req.action());
    }

    /** 分级判定出口（纯判定可穷举验证——不执行任何动作）。 */   // ★ 本步新增：判定出口
    @GetMapping("/drill/policy/{signature}/decide")
    public HealingPolicy.Decision decide(@PathVariable String signature) {
        return policy.decide(signature, stats.of(signature));
    }
}
```

**✅ 立即验证**（四种签名四象限：高频 flaky 自动 / 低频保守 / 策略表命中 / 策略表人工）：

```bash
# ① 高频 flaky（步骤 1 已注入 5 次全 FAILED 的签名——先补 3 次 HEALED 流水让 flaky 率达标）
# 注：path 里的 %23 是 # 的 URL 编码（# 在 path 里会截断 URL 必须转义），签名原文见步骤 1 注入的 -d
curl -s "http://localhost:8081/demo12/healing/drill/stats/flaky-test:OrderService%23place"
# 当前预期（全 FAILED）：{"occurrences":5,"flakyRate":0.0,"consecutiveFailures":3}
# （HEALED 流水由步骤 3 自愈闭环回填，此处先验证"证据不足→保守"路径）

curl -s "http://localhost:8081/demo12/healing/drill/policy/flaky-test:OrderService%23place/decide"
# 预期输出（flaky 率 0% 不足 → HUMAN_ONLY，automatic=false）：
# {"action":"HUMAN_ONLY","reason":"签名低频（5 次）或 flaky 率 0% 不足，证据不支持自动","automatic":false}

# ② 策略表命中-自动：配 RETRY_FLAKY
curl -s -X POST "http://localhost:8081/demo12/healing/drill/policy/env-flaky:OssClient%23upload" \
  -H "Content-Type: application/json" -d '{"action":"RETRY_FLAKY"}'
# 预期输出：{"configured":"RETRY_FLAKY"}

curl -s "http://localhost:8081/demo12/healing/drill/policy/env-flaky:OssClient%23upload/decide"
# 预期输出（策略表命中 → 自动）：
# {"action":"RETRY_FLAKY","reason":"策略表命中","automatic":true}

# ③ 策略表命中-人工红线：配 ROLLBACK（历史再好也不自动）
curl -s -X POST "http://localhost:8081/demo12/healing/drill/policy/deploy:Gateway%23rollback" \
  -H "Content-Type: application/json" -d '{"action":"ROLLBACK"}'
curl -s "http://localhost:8081/demo12/healing/drill/policy/deploy:Gateway%23rollback/decide"
# 预期输出（表命中但 automatic=false——红线不越权）：
# {"action":"ROLLBACK","reason":"策略表命中","automatic":false}
```

失败排查：①① 的 reason 里 flaky 率不是 0%→台账没清（重启应用后重跑步骤 1 注入）；②③ 仍 automatic=true→`decide` 的 automatic 判定漏了 ROLLBACK 分支（对照 `configured == RETRY_FLAKY || configured == SWAP_RUNNER`）；④400→`PolicyRequest.action` 拼写不在枚举内（五个值逐字对照）。

### 步骤 3：SelfHealingService 自愈编排（熔断 → 预算 → 分级执行 → 审计回填）

**为什么**（三问）：①`SelfHealingService` 是干什么的？——自愈的**唯一编排入口**：失败事件进来，按"熔断 → 预算 → 分级"三道闸走完，输出四态结果（HEALED/FAILED/ESCALATED/CIRCUIT_BROKEN）并 100% 落审计台账。②为什么此刻需要？——签名库（证据）与策略（判定）都就位了，缺的是把两者串起来并对**自动动作的副作用**负责的执行层。③为什么这么写？——三道闸的顺序不可换：熔断最先（签名已连败 3 次就别再试了，预算都不用看）；预算第二（单 build ≤3 次防自愈风暴，`merge` 原子累加防并发超卖）；分级最后（自动动作学习态体 = `HEAL|` 日志行——真实 CI API 留生产态，**动作的教学等价物是留痕**，与 04 篇 `ACTION|` 同款纪律）；成功结果 `record(...HEALED...)` 回填台账使 flaky 率统计**闭环**（下次同签名自动触发正是靠这条流水）；人工动作 ESCALATED 上抛——**走 04 篇 `CiFixApprovalManager` 既有通道**（本篇零改动零 import：生产态 healing 域经 HTTP 自环调 `/demo12/ci/approvals/{toolCallId}` 裁决，学习态先落台账转人工），不自建平行审批。

`demo/demo12/devops/healing/SelfHealingService.java`（绿地类整类登场）：

```java
package demo.demo12.devops.healing;

import org.springframework.stereotype.Service;

/** 自愈编排：熔断 → 预算 → 分级执行 → 审计回填。高风险动作只上抛，不执行（ADR-733 红线）。 */
@Service
public class SelfHealingService {

    private final SignatureStats stats;
    private final HealingPolicy policy;

    private final Map<Long, Integer> buildBudget = new ConcurrentHashMap<>();   // buildId → 已用自愈次数

    public SelfHealingService(SignatureStats stats, HealingPolicy policy) {
        this.stats = stats;
        this.policy = policy;
    }

    /** 自愈入口：CI 失败事件（生产态 = webhook 触发；学习态 = HealingController /heal 演练）。 */
    public String onBuildFailure(long buildId, String signature) {
        SignatureStats.Stats s = stats.of(signature);

        // ① 熔断：同签名连败达阈值 → 停手转人工（防自愈风暴）
        if (s.consecutiveFailures() >= HealingPolicy.CIRCUIT_BREAK_THRESHOLD) {
            stats.record(buildId, signature, "CIRCUIT_BROKEN", "连败 " + s.consecutiveFailures() + " 次熔断");
            return "CIRCUIT_BROKEN";
        }
        // ② 分级判定（策略纯函数，无副作用）
        HealingPolicy.Decision d = policy.decide(signature, s);
        if (!d.automatic()) {
            stats.record(buildId, signature, "ESCALATED", d.reason());
            return "ESCALATED";   // 上抛人工（生产态走 04 篇 CiFixApprovalManager 通道，HTTP 自环裁决）
        }
        // ③ 预算：单 build 自愈次数上限（merge 原子累加，防并发超卖）
        int used = buildBudget.merge(buildId, 1, Integer::sum);
        if (used > HealingPolicy.MAX_HEALS_PER_BUILD) {
            stats.record(buildId, signature, "ESCALATED",
                    "预算耗尽（" + used + " > " + HealingPolicy.MAX_HEALS_PER_BUILD + "）");
            return "ESCALATED";
        }
        // ④ 自动执行（学习态体 = HEAL| 日志行；真实 CI API 重试/重调度留生产态 §6）
        boolean ok = executeAuto(buildId, signature, d);
        stats.record(buildId, signature, ok ? "HEALED" : "FAILED", d.action() + "：" + d.reason());
        return ok ? "HEALED" : "FAILED";
    }

    /** 自动动作体（学习态=留痕即执行的教学等价；生产态替换缝=本方法体，调 CI API）。 */
    private boolean executeAuto(long buildId, String signature, HealingPolicy.Decision d) {
        org.slf4j.LoggerFactory.getLogger(SelfHealingService.class)
                .info("HEAL| action={} build={} signature={}", d.action(), buildId, signature);
        return true;   // 演练替身恒成功——FAILED/CIRCUIT_BROKEN 路径由台账预置数据驱动（见步骤 3 验证③）
    }
}
```

`demo/demo12/devops/healing/controller/HealingController.java` **整类替换**（承接步骤 2 终态：构造器追加 `SelfHealingService`，追加自愈主链端点）：

```java
package demo.demo12.devops.healing.controller;

import demo.demo12.devops.healing.HealingPolicy;
import demo.demo12.devops.healing.SelfHealingService;
import demo.demo12.devops.healing.SignatureStats;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/healing")
public class HealingController {

    private final SignatureStats stats;
    private final HealingPolicy policy;
    private final SelfHealingService selfHealing;   // ★ 本步新增：自愈编排注入

    public HealingController(SignatureStats stats, HealingPolicy policy,
                             SelfHealingService selfHealing) {   // ★ 本步修改：原为双参
        this.stats = stats;
        this.policy = policy;
        this.selfHealing = selfHealing;
    }

    /** 演练注入（步骤 1 既有，逐字保留）。 */
    public record FailureRequest(long buildId, String signature) {}

    @PostMapping("/drill/failure")
    public Map<String, Object> failure(@RequestBody FailureRequest req) {
        stats.record(req.buildId(), req.signature(), "FAILED", "演练注入：构建失败");
        return Map.of("recorded", true, "buildId", req.buildId());
    }

    /** 签名统计出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/stats/{signature}")
    public SignatureStats.Stats statsOf(@PathVariable String signature) {
        return stats.of(signature);
    }

    /** 审计台账出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/outcomes")
    public Map<String, List<SignatureStats.HealingOutcome>> outcomes() {
        return stats.allOutcomes();
    }

    /** 策略表维护（步骤 2 既有，逐字保留）。 */
    public record PolicyRequest(String action) {}

    @PostMapping("/drill/policy/{signature}")
    public Map<String, String> configure(@PathVariable String signature,
                                         @RequestBody PolicyRequest req) {
        policy.configure(signature, HealingPolicy.Action.valueOf(req.action()));
        return Map.of("configured", req.action());
    }

    /** 分级判定出口（步骤 2 既有，逐字保留）。 */
    @GetMapping("/drill/policy/{signature}/decide")
    public HealingPolicy.Decision decide(@PathVariable String signature) {
        return policy.decide(signature, stats.of(signature));
    }

    /** 自愈主链：失败事件 → 熔断/预算/分级 → 四态结果。 */   // ★ 本步新增：自愈主链
    public record HealRequest(long buildId, String signature) {}   // 嵌套进唯一消费者

    @PostMapping("/heal")
    public Map<String, String> heal(@RequestBody HealRequest req) {
        String outcome = selfHealing.onBuildFailure(req.buildId(), req.signature());
        return Map.of("buildId", String.valueOf(req.buildId()), "outcome", outcome);
    }
}
```

**✅ 立即验证**（四态全覆盖：熔断/保守上抛/策略自动/预算耗尽；建议重启应用清台账后按序跑）：

```bash
# ① 熔断：步骤 1 已注入 5 连败的签名（连败 3 ≥ 阈值）→ 直接熔断，零自动动作
curl -s -X POST "http://localhost:8081/demo12/healing/heal" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9021,"signature":"flaky-test:OrderService#place"}'
# 预期输出：{"buildId":"9021","outcome":"CIRCUIT_BROKEN"}
# 应用日志（应无 HEAL| 行）：grep "HEAL|" 零命中

# ② 低频新签名 → 保守上抛
curl -s -X POST "http://localhost:8081/demo12/healing/heal" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9022,"signature":"timeout:PaymentGateway#charge"}'
# 预期输出（0 次历史 → 证据不足）：
# {"buildId":"9022","outcome":"ESCALATED"}

# ③ 策略表自动：配 SWAP_RUNNER 后触发（path 里 %23 = # 的 URL 编码，同上）
curl -s -X POST "http://localhost:8081/demo12/healing/drill/policy/env-flaky:OssClient%23upload" \
  -H "Content-Type: application/json" -d '{"action":"SWAP_RUNNER"}'
for i in 1 2 3; do
curl -s -X POST "http://localhost:8081/demo12/healing/heal" \
  -H "Content-Type: application/json" \
  -d "{\"buildId\":9023,\"signature\":\"env-flaky:OssClient#upload\"}" > /dev/null
done
curl -s "http://localhost:8081/demo12/healing/drill/stats/env-flaky:OssClient%23upload"
# 预期输出（3 次自动全 HEALED → flaky 率 100%、连败归零）：
# {"occurrences":3,"flakyRate":1.0,"consecutiveFailures":0}
# 应用日志：grep "HEAL| action=SWAP_RUNNER" 命中 3 行

# ④ 预算耗尽：同 build 连续触发自动签名第 4 次（MAX_HEALS_PER_BUILD=3）
curl -s -X POST "http://localhost:8081/demo12/healing/heal" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9023,"signature":"env-flaky:OssClient#upload"}'
# 预期输出（同 build 第 4 次自愈被预算拦下）：
# {"buildId":"9023","outcome":"ESCALATED"}
```

失败排查：①非熔断→台账连败计数没到 3（重跑步骤 1 注入 5 次或检查 `consecutiveFailures` 的窗口循环）；②自动动作没留痕→`HEAL|` 日志行没打（`executeAuto` 的 slf4j 调用被删）；③预算不生效→`buildBudget` 未按 buildId 隔离或 `MAX_HEALS_PER_BUILD` 常量被改；④ROLLBACK 被执行→步骤 2 `decide` 的 automatic 判定漏分支（回看步骤 2 验证③）。

### 步骤 4：TraceCorrelator 三源根因关联（ci 聚类 + graph 影响面，HTTP 自环）

**为什么**（三问）：①`TraceCorrelator` 是干什么的？——把"一个失败签名"还原成**因果链**：同 build 的其他失败簇（同链路关联——04 篇 `LogEntry.traceId` 在聚类粒度上的消费）+ 变更代码的影响面（10 篇图谱反查）——审批人拿到的不该是"测试失败了"，而是"连接池耗尽连锁导致断言超时；变更方法 place 影响 3 方法 2 测试，riskScore=4"。②为什么此刻需要？——自愈动作分级之后，**上抛人工的案例必须附带根因链**（审批质量取决于证据质量）；自动案例也需要关联日志区分"真 flaky"与"环境连锁失败"。③为什么这么写？——两路数据源都是既有域的**既有出口**（04 篇 `GET /demo12/ci/drill/cluster/{buildId}`、10 篇 `GET /demo12/graph/{repo}/impact`），healing 域经 HTTP 自环消费 + 嵌套窄视图承接（`ClusterView`/`ImpactView` 只取关联所需字段——跨域契约最小化，08 篇同款纪律）；healing 对十一个既有域 import 零命中（验收判据）；自环调用包 `boundedElastic`（WebFlux 铁律：阻塞调用不占 EventLoop）。

`demo/demo12/devops/healing/TraceCorrelator.java`（绿地类整类登场；`RootCauseChain`/`ClusterView`/`ImpactView` 嵌套进唯一生产者）：

```java
package demo.demo12.devops.healing;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/** 三源根因关联：失败签名 → 同 build 失败簇（04 篇）→ 变更影响面（10 篇），HTTP 自环消费。 */
@Component
public class TraceCorrelator {

    private final WebClient webClient = WebClient.create("http://localhost:8081");

    public record RootCauseChain(String signature, List<String> correlatedClusters,
                                 List<String> impactedMethods, List<String> impactedTests,
                                 int riskScore) {}

    /** 04 篇 LogCluster 的窄视图（只取关联所需字段——跨域契约最小化）。 */
    record ClusterView(String stepType, String templateSignature, List<String> representativeLines) {}

    /** 10 篇 ImpactReport 的窄视图。 */
    record ImpactView(String changed, List<String> impacted, List<String> impactedTests, int riskScore) {}

    /** 学习态关联：同 build 失败簇（聚类即关联好的日志组）+ 图谱影响面（生产态按 traceId 反查日志行，替换缝=数据源）。 */
    public Mono<RootCauseChain> locate(String repo, long buildId, String signature) {
        Mono<List<ClusterView>> clustersMono = webClient.get()
                .uri("/demo12/ci/drill/cluster/{buildId}", buildId)
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<List<ClusterView>>() {})
                .subscribeOn(Schedulers.boundedElastic());
        Mono<ImpactView> impactMono = webClient.get()
                .uri(uri -> uri.path("/demo12/graph/{repo}/impact")
                        .queryParam("method", changedMethodOf(signature)).build(repo))
                .retrieve()
                .bodyToMono(ImpactView.class)
                .onErrorReturn(new ImpactView(signature, List.of(), List.of(), 0))   // 图谱无锚点：影响面诚实为空
                .subscribeOn(Schedulers.boundedElastic());
        return Mono.zip(clustersMono, impactMono).map(tuple -> {
            List<ClusterView> clusters = tuple.getT1();
            List<String> correlated = clusters.stream()
                    .filter(c -> !c.templateSignature().equals(signature))
                    .map(c -> c.stepType() + ": " + c.templateSignature())
                    .toList();
            ImpactView impact = tuple.getT2();
            return new RootCauseChain(signature, correlated,
                    impact.impacted(), impact.impactedTests(), impact.riskScore());
        });
    }

    /** 从签名抽取变更方法提示（Drain 参数位的类#方法启发式；生产态由 CI 事件携带 commit 栈帧）。 */
    static String changedMethodOf(String signature) {
        int hash = signature.indexOf('#');
        return hash > 0 ? signature.substring(signature.lastIndexOf(':', hash - 1) + 1) : signature;
    }
}
```

`demo/demo12/devops/healing/controller/HealingController.java` **整类替换**（承接步骤 3 终态：构造器追加 `TraceCorrelator`，追加根因端点）：

```java
package demo.demo12.devops.healing.controller;

import demo.demo12.devops.healing.HealingPolicy;
import demo.demo12.devops.healing.SelfHealingService;
import demo.demo12.devops.healing.SignatureStats;
import demo.demo12.devops.healing.TraceCorrelator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/healing")
public class HealingController {

    private final SignatureStats stats;
    private final HealingPolicy policy;
    private final SelfHealingService selfHealing;
    private final TraceCorrelator correlator;   // ★ 本步新增：三源根因注入

    public HealingController(SignatureStats stats, HealingPolicy policy,
                             SelfHealingService selfHealing, TraceCorrelator correlator) {   // ★ 本步修改：原为三参
        this.stats = stats;
        this.policy = policy;
        this.selfHealing = selfHealing;
        this.correlator = correlator;
    }

    /** 演练注入（步骤 1 既有，逐字保留）。 */
    public record FailureRequest(long buildId, String signature) {}

    @PostMapping("/drill/failure")
    public Map<String, Object> failure(@RequestBody FailureRequest req) {
        stats.record(req.buildId(), req.signature(), "FAILED", "演练注入：构建失败");
        return Map.of("recorded", true, "buildId", req.buildId());
    }

    /** 签名统计出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/stats/{signature}")
    public SignatureStats.Stats statsOf(@PathVariable String signature) {
        return stats.of(signature);
    }

    /** 审计台账出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/outcomes")
    public Map<String, List<SignatureStats.HealingOutcome>> outcomes() {
        return stats.allOutcomes();
    }

    /** 策略表维护（步骤 2 既有，逐字保留）。 */
    public record PolicyRequest(String action) {}

    @PostMapping("/drill/policy/{signature}")
    public Map<String, String> configure(@PathVariable String signature,
                                         @RequestBody PolicyRequest req) {
        policy.configure(signature, HealingPolicy.Action.valueOf(req.action()));
        return Map.of("configured", req.action());
    }

    /** 分级判定出口（步骤 2 既有，逐字保留）。 */
    @GetMapping("/drill/policy/{signature}/decide")
    public HealingPolicy.Decision decide(@PathVariable String signature) {
        return policy.decide(signature, stats.of(signature));
    }

    /** 自愈主链（步骤 3 既有，逐字保留）。 */
    public record HealRequest(long buildId, String signature) {}

    @PostMapping("/heal")
    public Map<String, String> heal(@RequestBody HealRequest req) {
        String outcome = selfHealing.onBuildFailure(req.buildId(), req.signature());
        return Map.of("buildId", String.valueOf(req.buildId()), "outcome", outcome);
    }

    /** 三源根因关联出口。 */   // ★ 本步新增：根因端点
    @GetMapping("/correlate/{repo}/{buildId}")
    public Mono<TraceCorrelator.RootCauseChain> correlate(@PathVariable String repo,
                                                          @PathVariable long buildId,
                                                          @RequestParam String signature) {
        return correlator.locate(repo, buildId, signature);
    }
}
```

> import 增量：类头补 `org.springframework.web.bind.annotation.RequestParam` 与 `reactor.core.publisher.Mono` 两行（★ 本步新增 import，整类替换时随块带上）。

**✅ 立即验证**（前置：10 篇 graph 样例图已 seed、04 篇 9001 构建日志已注入——各篇验证步骤回放；签名里的方法名在图谱锚点内）：

```bash
# ① 根因链：签名带变更方法提示 → 同链路簇 + 影响面一次取回
curl -s -G "http://localhost:8081/demo12/healing/correlate/core/9001" --data-urlencode 'signature=createOrder:OrderService#place'
# 预期输出（correlatedClusters=同 build 其他失败簇；impacted/impactedTests/riskScore 来自 10 篇 impactOf 判据数值）：
# {"signature":"createOrder:OrderService#place","correlatedClusters":["TEST: assertion failed: expected 200"],"impactedMethods":["..."],"impactedTests":["..."],"riskScore":1}
# （correlatedClusters/impacted* 具体值取决于 04/10 篇已注入的演练数据——判据：三字段均非结构缺失即可，riskScore 与 10 篇 impact 端点同值）

# ② 图谱无锚点 → 影响面诚实为空（onErrorReturn 兜底，不假造根因）
curl -s -G "http://localhost:8081/demo12/healing/correlate/no-such-repo/9001" --data-urlencode 'signature=unknown:Foo#bar'
# 预期输出（impacted 空数组、riskScore=0——诚实返回，正文论证"图谱无锚点不等于无影响"由生产态补齐）：
# {"signature":"unknown:Foo#bar","correlatedClusters":[...],"impactedMethods":[],"impactedTests":[],"riskScore":0}
```

失败排查：①自环 404→04/10 篇对应演练数据没先注入（`drill/cluster/9001` 与 `/graph/core/impact` 分别手打确认）；②卡死→自环没包 `boundedElastic`（WebFlux EventLoop 被阻塞）；③impact 恒空→`changedMethodOf` 抽取的方法名与图谱锚点不一致（10 篇 `/callers` 先手验锚点拼写）。

### 步骤 5：BottleneckAnalyzer 瓶颈分析（关键路径纯函数 + LLM 建议表述）

**为什么**（三问）：①`BottleneckAnalyzer` 是干什么的？——把"流水线慢"变成**可测量、可归因、可建议**：step 时长（演练注入）→ 关键路径排序 → 并行化建议（LLM 只表述、数字全部来自测量）。②为什么此刻需要？——P50 从 25 涨到 41 分钟无人能归因，是因为没人有"每 step 时长"的结构化视图；测量层独立后，建议的质量才有下限。③为什么这么写？——关键路径计算是**纯函数**（学习态简化模型=时长降序，DAG 拓扑最长路径留生产态——正文诚实标注边界）；LLM 建议走"真通道 + `drill` 确定性通道同契约"双轨（02/04/07/11 篇纪律：判定逻辑先零 LLM 可验，drill 建议用字面模板与提示词逐条同契约）；`ChatClient` 注入 05 篇 `RagConfig` 的 `@Primary` 平台单例（不建域内 config——00 树 healing 五件无 config 目录）；测量数据源 = 演练端点注入的内存 Map（生产态 = CI webhook 写 `pipeline_step_timing` 表，DDL 留 §6）。

`demo/demo12/devops/healing/BottleneckAnalyzer.java`（绿地类整类登场；`StepTiming`/`BottleneckReport` 嵌套进唯一生产者）：

```java
package demo.demo12.devops.healing;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 瓶颈分析：step 时长测量 → 关键路径计算 → LLM 只做建议表述（数字全部来自测量，ADR-735）。 */
@Service
public class BottleneckAnalyzer {

    public record StepTiming(String step, long minutes) {}

    public record BottleneckReport(List<StepTiming> criticalPath, long totalMinutes,
                                   List<String> suggestions) {}

    /** 测量数据源（学习态=演练注入；生产态=CI webhook 写 pipeline_step_timing 表）。 */
    private final Map<Long, List<StepTiming>> timings = new ConcurrentHashMap<>();

    private final ChatClient chatClient;

    public BottleneckAnalyzer(ChatClient chatClient) {   // RagConfig @Primary 平台单例（05 篇裁定）
        this.chatClient = chatClient;
    }

    public void recordTiming(long buildId, List<StepTiming> steps) {
        timings.put(buildId, List.copyOf(steps));
    }

    /** 关键路径计算（学习态简化模型=时长降序；生产态按 DAG 拓扑取最长路径，替换缝=本方法）。 */
    List<StepTiming> criticalPath(List<StepTiming> steps) {
        return steps.stream()
                .sorted(Comparator.comparingLong(StepTiming::minutes).reversed())
                .toList();
    }

    /** 确定性建议通道（drill）：字面模板规则，与 LLM 提示词逐条同契约（分片/缓存/并行三类）。 */
    public List<String> drillSuggestions(List<StepTiming> critical, long total) {
        if (critical.isEmpty()) {
            return List.of("无 step 测量数据，先注入 timing");
        }
        StepTiming worst = critical.getFirst();
        if (worst.minutes() >= 30) {
            return List.of("step「%s」占 %d/%d 分钟（关键路径最慢），建议分片 4 路并行，预估关键路径 -%d 分钟"
                    .formatted(worst.step(), worst.minutes(), total, worst.minutes() * 3 / 4));
        }
        if (worst.minutes() >= 10) {
            return List.of("step「%s」占 %d 分钟，建议产物缓存（增量跳过），预估 -%d 分钟"
                    .formatted(worst.step(), worst.minutes(), worst.minutes() / 2));
        }
        return List.of("各 step 均 ≤10 分钟，无显著瓶颈；如需进一步压缩，考虑相邻 step 并行");
    }

    /** LLM 建议通道（真链）：纪律①只对最长 step 建议 ②收益引用测量数字 ③不虚构工具名。 */
    public Mono<String> suggest(List<StepTiming> critical, long total) {
        return Mono.fromCallable(() -> chatClient.prompt()
                .system("""
                        你是 CI/CD 性能工程师。基于给定的测量数据给出并行化建议。
                        纪律: ① 只对最长 step 提建议（关键路径优先）② 预估收益必须引用给定数字
                        ③ 不虚构工具名，分片/缓存/并行三类手段内选择。
                        """)
                .user("step 时长（分钟）：" + critical + "；总计 " + total + " 分钟")
                .call()
                .content())
            .subscribeOn(Schedulers.boundedElastic());
    }

    /** 分析主链：测量 → 关键路径 → 建议（学习态默认 drill 通道保证零 LLM 可验）。 */
    public Mono<BottleneckReport> analyze(long buildId) {
        List<StepTiming> steps = timings.getOrDefault(buildId, List.of());
        List<StepTiming> critical = criticalPath(steps);
        long total = steps.stream().mapToLong(StepTiming::minutes).sum();
        return Mono.just(new BottleneckReport(critical, total, drillSuggestions(critical, total)));
    }
}
```

`demo/demo12/devops/healing/controller/HealingController.java` **整类替换**（承接步骤 4 终态：构造器追加 `BottleneckAnalyzer`，追加 timing 注入与瓶颈端点）：

```java
package demo.demo12.devops.healing.controller;

import demo.demo12.devops.healing.BottleneckAnalyzer;
import demo.demo12.devops.healing.HealingPolicy;
import demo.demo12.devops.healing.SelfHealingService;
import demo.demo12.devops.healing.SignatureStats;
import demo.demo12.devops.healing.TraceCorrelator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/healing")
public class HealingController {

    private final SignatureStats stats;
    private final HealingPolicy policy;
    private final SelfHealingService selfHealing;
    private final TraceCorrelator correlator;
    private final BottleneckAnalyzer bottleneck;   // ★ 本步新增：瓶颈分析注入

    public HealingController(SignatureStats stats, HealingPolicy policy,
                             SelfHealingService selfHealing, TraceCorrelator correlator,
                             BottleneckAnalyzer bottleneck) {   // ★ 本步修改：原为四参
        this.stats = stats;
        this.policy = policy;
        this.selfHealing = selfHealing;
        this.correlator = correlator;
        this.bottleneck = bottleneck;
    }

    /** 演练注入（步骤 1 既有，逐字保留）。 */
    public record FailureRequest(long buildId, String signature) {}

    @PostMapping("/drill/failure")
    public Map<String, Object> failure(@RequestBody FailureRequest req) {
        stats.record(req.buildId(), req.signature(), "FAILED", "演练注入：构建失败");
        return Map.of("recorded", true, "buildId", req.buildId());
    }

    /** 签名统计出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/stats/{signature}")
    public SignatureStats.Stats statsOf(@PathVariable String signature) {
        return stats.of(signature);
    }

    /** 审计台账出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/outcomes")
    public Map<String, List<SignatureStats.HealingOutcome>> outcomes() {
        return stats.allOutcomes();
    }

    /** 策略表维护（步骤 2 既有，逐字保留）。 */
    public record PolicyRequest(String action) {}

    @PostMapping("/drill/policy/{signature}")
    public Map<String, String> configure(@PathVariable String signature,
                                         @RequestBody PolicyRequest req) {
        policy.configure(signature, HealingPolicy.Action.valueOf(req.action()));
        return Map.of("configured", req.action());
    }

    /** 分级判定出口（步骤 2 既有，逐字保留）。 */
    @GetMapping("/drill/policy/{signature}/decide")
    public HealingPolicy.Decision decide(@PathVariable String signature) {
        return policy.decide(signature, stats.of(signature));
    }

    /** 自愈主链（步骤 3 既有，逐字保留）。 */
    public record HealRequest(long buildId, String signature) {}

    @PostMapping("/heal")
    public Map<String, String> heal(@RequestBody HealRequest req) {
        String outcome = selfHealing.onBuildFailure(req.buildId(), req.signature());
        return Map.of("buildId", String.valueOf(req.buildId()), "outcome", outcome);
    }

    /** 三源根因关联出口（步骤 4 既有，逐字保留）。 */
    @GetMapping("/correlate/{repo}/{buildId}")
    public Mono<TraceCorrelator.RootCauseChain> correlate(@PathVariable String repo,
                                                          @PathVariable long buildId,
                                                          @RequestParam String signature) {
        return correlator.locate(repo, buildId, signature);
    }

    /** step 时长演练注入（生产态 = CI webhook 完成事件写测量表）。 */   // ★ 本步新增
    public record TimingRequest(long buildId, List<BottleneckAnalyzer.StepTiming> steps) {}

    @PostMapping("/drill/timing")
    public Map<String, Object> timing(@RequestBody TimingRequest req) {
        bottleneck.recordTiming(req.buildId(), req.steps());
        return Map.of("recorded", req.steps().size());
    }

    /** 瓶颈分析出口（drill 通道零 LLM 可验）。 */   // ★ 本步新增
    @GetMapping("/drill/analyze/{buildId}")
    public Mono<BottleneckAnalyzer.BottleneckReport> analyze(@PathVariable long buildId) {
        return bottleneck.analyze(buildId);
    }
}
```

> LLM 表述通道（`BottleneckAnalyzer.suggest`）学习态**不挂端点**：建议的生产数据源是 webhook 测量表，学习态演练注入的临时数据不值得为它开真链出口——`drillSuggestions` 的字面模板与 `suggest` 的提示词逐条同契约（分片/缓存/并行三类、只对最长 step、收益引用测量数字），判定纪律已可零 LLM 验证；生产态接线 = `analyze` 内按配置切到 `suggest` 通道（§4）。

**✅ 立即验证**（注入"42m 单测 + 18m 集成 + 6m 打包"的测量 → drill 分析零 LLM 可验）：

```bash
# ① 注入测量数据（心算可核：总 66 分钟，关键路径最慢=单测 42m）
curl -s -X POST "http://localhost:8081/demo12/healing/drill/timing" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9021,"steps":[{"step":"build","minutes":4},{"step":"unit-tests","minutes":42},{"step":"integration","minutes":18},{"step":"package","minutes":2}]}'
# 预期输出：{"recorded":4}

curl -s "http://localhost:8081/demo12/healing/drill/analyze/9021"
# 预期输出（关键路径按时长降序；建议引用 42m 测量数字、收益 42*3/4=31 可心算）：
# {"criticalPath":[{"step":"unit-tests","minutes":42},{"step":"integration","minutes":18},{"step":"build","minutes":4},{"step":"package","minutes":2}],"totalMinutes":66,"suggestions":["step「unit-tests」占 42/66 分钟（关键路径最慢），建议分片 4 路并行，预估关键路径 -31 分钟"]}

# ② 低瓶颈场景：各 step ≤10 分钟 → 诚实无建议
curl -s -X POST "http://localhost:8081/demo12/healing/drill/timing" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9022,"steps":[{"step":"build","minutes":4},{"step":"test","minutes":8}]}'
curl -s "http://localhost:8081/demo12/healing/drill/analyze/9022"
# 预期输出：
# {"criticalPath":[{"step":"test","minutes":8},{"step":"build","minutes":4}],"totalMinutes":12,"suggestions":["各 step 均 ≤10 分钟，无显著瓶颈；如需进一步压缩，考虑相邻 step 并行"]}
```

失败排查：①suggestions 为空数组→timing 没注入成功（重跑 ① 看 `recorded`）；②建议里数字与测量不符→`drillSuggestions` 的 `worst.minutes() * 3 / 4` 被改（整型除法截断是设计行为，42*3/4=31）。

### 步骤 6：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | flaky 自动恢复 | 策略表/历史达标的签名 → `HEALED`，`HEAL\|` 日志留痕 | 步骤 3 验证③：stats flakyRate=1.0 |
| 2 | 自愈类 MTTR | 自动路径零人工介入（失败到 HEALED 一次调用内完成） | 步骤 3 验证③三连 curl |
| 3 | 分级正确性 | ROLLBACK/APPLY_FIX 100% 上抛（automatic=false），零执行 | 步骤 2 验证③ + 步骤 3 验证② |
| 4 | 预算与熔断 | 单 build ≤3 次；连败 3 次熔断 | 步骤 3 验证①④ |
| 5 | 审计完整 | 每次决策/执行/结果 100% 落台账（含熔断/预算分支） | `/drill/outcomes` 分组对账步骤 1-3 全部注入 |
| 6 | 根因三源 | 同链路簇 + 影响面一次取回；图谱无锚点诚实为空 | 步骤 4 验证①② |
| 7 | 瓶颈量化 | 建议 100% 引用测量数字（收益可心算）；低瓶颈诚实无建议 | 步骤 5 验证①② |
| 8 | 跨域纪律 | healing 对十一既有域 import 零命中 | `grep -rn "import demo.demo12.devops.(index|qa|review|testgen|ci|workflow|eval|security|graph|debate)" demo/demo12/devops/healing/` 零命中 |

**人工核对清单**：

- [ ] healing 五件与 00 篇 §3.1 树逐字一致；`controller/HealingController` 为 00 树微调补记项（收官回填补树行）
- [ ] `BottleneckAnalyzer` 落 healing/（旧 perf 包单类四层判定④归并），全仓无 `perf/` 目录
- [ ] 旧口径残留：全篇无 `com.rd`/`/api/v1`/`@Test`/`Mockito`/`JdbcClient`/`psql`（grep 0；curl 载荷 JSON 豁免）
- [ ] 零 ThreadLocal；阻塞段（HTTP 自环/LLM）均 `boundedElastic` 桥接
- [ ] 静态纪律：`grep -rn "@Test\|Mockito\|ThreadLocal" demo/demo12/devops/healing/` 零命中
- [ ] 验证只走 curl / grep 结构化日志（`HEAL|`）/ 台账端点三出口；本篇零单测

**全篇回归**（重启应用 → 按 04 篇注入 9001 构建日志、10 篇 seed 样例图 → 重跑步骤 1→5 全部验证 curl）：全链 PASS 后本篇收官；HEALED 流水回填后同签名再失败会走自动路径（步骤 3 验证③）——这是统计闭环的活体证明。

失败排查：①回归时熔断误触发→台账是进程内存量但重启后应清零（未清=模拟器/演练端点在启动时自动注入，检查是否有 @PostConstruct 残留）；②impact 恒空→10 篇 seed 没跑（`/graph/core/stats` 应 >0）；③建议不引用数字→`drillSuggestions` 模板被改写（对照字面模板逐字核对）。

## 4. 生产态升级（学习态不落地）

| 学习态等价物 | 生产态形态 | 为什么等价 / 替换缝 |
|------------|-----------|-------------------|
| `SignatureStats` 内存流水台账 | PG `healing_log` 表（`build_id/signature/action/outcome/detail/created_at` + `(signature, created_at DESC)` 索引）+ `healing_policy` 策略表 | 字段与查询语义 v1 打全；替换缝 = `record`/`of` 两方法体（「需在 pom.xml 添加依赖」`spring-boot-starter-jdbc` + `org.postgresql:postgresql`；本地无 PG jar 未实证） |
| `executeAuto` 的 `HEAL\|` 日志行 | CI API WebClient 调用（重试 step/重调度 runner），block 有界等待 | 动作语义不变；替换缝 = 单方法体；真实 Jenkins/GitLab API 形态同 04 篇 §6.2 |
| ESCALATED 落台账转人工 | HTTP 自环 `POST /demo12/ci/approvals/{toolCallId}` 走 04 篇 `CiFixApprovalManager` 裁决 | 审批语义零重建；本篇学习态已按"不自建平行审批"裁定 |
| `drill/timing` 演练注入 | CI webhook 完成事件写 `pipeline_step_timing`（`build_id/step/started_at/ended_at`）+ Micrometer 直方图 | 测量语义不变；关键路径生产版按 DAG 拓扑取最长路径（`criticalPath` 单方法替换） |
| `TraceCorrelator` 聚类粒度关联 | 按 `trace_id` 反查同链路全部日志行（OTel Span 级因果链） | 数据源方法替换缝；`LogEntry.traceId` 字段 v4 已备 |

## 5. 本迭代的 ADR

> **编号说明**：旧稿 ADR-732/733/734 与 11 篇冲突（11 篇已占 730-732）——本篇三条顺延为 **ADR-733/734/735**；[13-ADR架构决策记录] 对账时按本篇口径统一（含"ADR-733 修订 ADR-713"的修订轨迹）。

| # | 决策 | 理由 |
|----|------|------|
| ADR-733 | 自愈动作分级：无代码变更类（RETRY_FLAKY/SWAP_RUNNER）证据达标可自动；永久变更类永远 HITL（修订 ADR-713） | 签名库提供历史证据后一刀切保守是过度成本；分级不是放松红线而是精确化 |
| ADR-734 | 自愈预算（单 build ≤3）+ 熔断（同签名连败 3 次停手） | 防自愈风暴：自动动作烧资源 + 掩盖真 bug 的双风险 |
| ADR-735 | 瓶颈分析基于测量（关键路径计算），LLM 只做建议表述 | 优化非关键路径零收益；数字来自测量不来自模型 |

### 5.1 本节核对（ADR 733-735 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 每条 ADR 有代码落点 | 733→HealingPolicy 分级 + SelfHealingService switch；734→预算熔断常量与两道闸；735→BottleneckAnalyzer（测量优先） |
| 2 | 修订轨迹可追溯 | ADR-733 显式"修订 ADR-713"并写明新证据（签名库+历史统计），非静默推翻，与 §2.1 一致 |
| 3 | 编号顺延已登记 | 733-735 与 11 篇 730-732 无重号；顺延说明已登记，13 篇对账统一 |

## 6. v11 的痛点（驱动下一迭代）

三个进阶迭代（v9 图谱、v10 辩论、v11 自愈）走完，平台能力成型，但**决策资产散落在 11 个迭代篇里**：编号散落在各篇 §5 小表且经历多轮顺延让位（709/715/717/722-724/727-729/730-732/733-735），没有统一上下文/备选/取舍结构；ADR-713 被修订这件事只在本文 §2.1 提了一句，三个月后的新人根本不知道"为什么当初一刀切、后来为什么分级"。**需要 ADR 体系化汇编**。→ [13-ADR架构决策记录.md](13-ADR架构决策记录.md)

> 本节核对（一句话）：v11 痛点（ADR 散落、顺延史复杂、修订无轨迹）与下一迭代 [13]"ADR 体系化汇编"方案一一对应，痛点不被搁置即 PASS。


## 7. 总结

v11 把 CI 侧从"看得见"推进到"治得了、快得起"：`SignatureStats` 建跨构建签名统计（flaky 率/连败计数做证据层，审计与统计同源永不漂移）、`HealingPolicy` 落地动作分级（无代码变更类自动、永久变更类 100% HITL——ADR-733 对 ADR-713 的显式修订而非静默推翻）、`SelfHealingService` 用预算 + 熔断把自动关进笼子（人工动作上抛 04 篇既有审批通道，零平行体系）、`TraceCorrelator` 消费 v4 就存了的 `traceId` 做聚类/图谱三源根因关联、`BottleneckAnalyzer` 用关键路径测量驱动优化建议（LLM 只表述不发明数字）。**零新增 Maven 依赖**；全部 API 对齐 [教程 23-SpringAI2-API基准/02-Tool与Observation真实API]。

> 本节核对（一句话）：总结中五组件（SignatureStats、HealingPolicy、SelfHealingService、TraceCorrelator、BottleneckAnalyzer）分别对应步骤 1-5；"ADR-733 显式修订 713"与 §2.1/§5 ADR 一致，与正文口径一致即 PASS。

**下一篇**：13-ADR架构决策记录——全部决策的体系化汇编（上下文/备选/取舍/可回滚）。
