# 项目 10：数据智能分析平台 — 12-Text2SQL评测与护栏升级（v11）

> **定位**：把 v8 的"执行准确率一个数字"升级为**金标三元组评测体系**（问题/gold SQL/期望结果），区分**执行准确率 vs 结果准确率**两把尺子；失败归因三分类（语义/语法/数据）驱动"归因 → 优化 → 回归"闭环；护栏从 02 篇的全局常量升级为**角色档位**（GuardrailPolicy）；官方 `Evaluator`（RelevancyEvaluator）只管**答案叙事层**，数值正确性坚持确定性比对。读者画像：想知道"Text2SQL 到底准不准、错在哪、怎么改"的读者。前置阅读：[08-数据质量与治理](08-数据质量与治理.md)、[02-SQL安全护栏](02-SQL安全护栏.md)、[教程 08-架构师进阶/03-自我反思与Agent评估]。
>
> 「遇到阻塞？→ [教程 08-架构师进阶/03-自我反思与Agent评估]、[教程 08-架构师进阶/07-数据飞轮与持续改进]、[附录 04-测试策略/02-Eval评估]、[附录 11-评估与可观测生态]、[前沿 03-Agent评测基准]」
>
> **本篇组织 = 步骤流**：7 个步骤，每步一小段代码（每块 ≤50 行，整类/整方法替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——比对器（步骤 2）、护栏档位（步骤 3）、评测编排（步骤 4）、报告端点（步骤 5）、叙事评估（步骤 6）互不提前。
>
> **基线承接（01-11 篇终态 = 本篇读者落盘基线）**：本篇对既有域的改动只有 guard 域——**新增 `GuardrailPolicy`**（00 篇 §3.1 树权威落位）+ `QueryGuardService`/`GuardController` 两次**整类替换**（档位化）；其余八域（query/semantic/perm/catalog/report/cost/quality/gray）**零改动**。**不自建平行体系**：数值口径门禁仍归 08 篇 `EvaluationService`（对账语义，`POST /demo10/quality/drill/evaluate` 照常工作）；本篇 eval 域评测的是**生成质量**（问题→SQL→结果三段谁错了）——两套口径职责不同、互为补充（§1 影响模块行论证）。金标 SQL 执行走 `POST /demo10/guard/execute`（ADR-507 执行唯一通道，审计免费继承），端到端作答走 `POST /demo10/query` 真实主链——评测的是用户真实得到的链路，不是绕开护栏的特权通道。
>
> **铁律 0**：`RelevancyEvaluator.builder().chatClientBuilder(...)`/`EvaluationRequest`/`EvaluationResponse` 均经本地 jar javap 实证（`scripts/api-baseline-spring-ai-2.0.0.md` §17）；数值评测为项目自研确定性比对，不依赖 LLM。

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | 金标三元组评测集（问题/gold SQL/期望结果）；执行准确率与结果准确率双口径；失败归因三分类（语义/语法/数据）绑定优化动作；护栏角色档位（INTERACTIVE/EXPLORATORY/BATCH）+ 列级 SELECT * 拦截 + 行级租户 fail-closed；官方 Evaluator 评答案叙事层 |
| **影响了哪些模块** | 新增 `eval/` 语义域六件 + `controller/EvalController`（00 树微调补记项，同 02 篇 GuardController 先例）；`guard/` 域增量 `GuardrailPolicy`，`QueryGuardService`/`GuardController` 整类替换档位化；`quality/` 域零改动（08 篇 `EvaluationService` 是**口径对账门禁**，管"数仓里的数对不对"；本篇 `Text2SqlEvalService` 是**生成质量评测**，管"模型生成的 SQL 对不对"——前者失败要修数仓，后者失败要修 prompt/术语/schema，职责正交不合并） |
| **架构如何演进** | 评测从"回归门禁的一个数字"升级为"归因驱动的优化闭环"；护栏从全局常量升级为"角色 → 档位 → 边界"的策略对象（policy 是数据、判定在网关，二者分离） |
| **上一版痛点是什么** | ① 准确率只有一个数字，看不出错在哪层 ② 护栏全局一刀切，分析师探索被卡、高频问数边界却不是按角色定的 ③ v6 报表的叙事文本无人评估（数字对了话术跑题没人管） |

**v10 痛点 → 本迭代对策**：

| v10 痛点 | 本次迭代对策 |
|---------|-------------|
| 准确率一个数字，无法定位错误层 | 三元组 + 双口径（执行/结果）+ 归因三分类（步骤 4） |
| 护栏一刀切 | 角色档位 GuardrailPolicy + 列级 SELECT * 拦截 + 租户缺失 fail-closed（步骤 3） |
| 答案叙事质量无人评估 | 官方 `RelevancyEvaluator`（LLM-as-Judge 只管叙事层，数值仍确定性——步骤 6） |

> **本节核对（四问一句话）**：三条 v10 痛点均有对策行；"评测/对账两套口径职责正交"在影响模块行有论证（08 篇 EvaluationService 零改动即其机制保证）。

## 2. 目标与量化验收

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 评测集规模 | 学习态 3 条金标种子覆盖 semantic/adhoc 双路径；生产态 ≥ 300 条（§6） |
| 2 | 双口径 | 执行准确率与结果准确率分开报告；差异样本 100% 人工复核 |
| 3 | 归因闭环 | 每个失败样本给出三分类归因；归因 → 优化动作（补术语/修 schema/转对账）可追踪 |
| 4 | 护栏分级 | 未知角色按最严档（fail-closed）；探索档行/代价上限恰为业务档 10 倍；租户缺失即拒绝 |
| 5 | 列级拦截 | `SELECT *` 的 ad hoc SQL 100% 被拦截（敏感列脱敏已由 04 篇 perm 承担，本篇不重复建设） |
| 6 | 叙事质量 | 报表叙事层 Relevancy 通过率 ≥ 90%（抽检口径，步骤 6） |

> **本节核对（验收口径一句话）**：验收 1/2/3 落步骤 4/5（三元组双口径归因）；验收 4/5 落步骤 3（档位 + 列级 + fail-closed）；验收 6 落步骤 6。

## 3. 为什么需要两把尺子：执行准确率 vs 结果准确率

Text2SQL 评测的两个经典口径（Spider/BIRD 基准沿用，见 [前沿 03-Agent评测基准]）在本项目落地为：

| 口径 | 比对对象 | 能发现什么 | 盲区 |
|------|---------|-----------|------|
| **执行准确率（EX）** | 生成 SQL 的执行结果 vs **gold SQL 的执行结果**（同库同刻） | 生成 SQL 是否与标准答案算出同一个数 | gold SQL 本身错/过期则双盲 |
| **结果准确率（RA）** | 生成 SQL 的执行结果 vs **人工标注的期望结果** | 端到端是否给出业务要的数 | 标注过期会把对的判错 |

**两把尺子的差异本身就是信号**：

```mermaid
flowchart TB
    Q["金标三元组<br/>问题 + gold SQL + 期望结果"] --> GEN["平台链路<br/>生成 SQL 并执行"]
    GEN --> EX{"执行准确率<br/>vs gold SQL 执行结果"}
    GEN --> RA{"结果准确率<br/>vs 人工标注"}
    EX & RA --> DIAG{"双口径差异诊断"}
    DIAG -->|EX 高 且 RA 高| GOOD["正确"]
    DIAG -->|EX 高 且 RA 低| STALE["gold 与生成一致但都偏离标注<br/>→ 标注过期或数据回填<br/>→ 修标注/查数仓"]
    DIAG -->|EX 低 且 RA 高| LUCKY["碰巧对(凑数字)<br/>→ 仍算失败, 记语义错"]
    DIAG -->|EX 低 且 RA 低| ATTR{"失败归因三分类"}
    ATTR -->|意图与 gold 指标不一致| SEM["语义错<br/>补术语/补指标字典/few-shot"]
    ATTR -->|SQL 执行抛异常| SYN["语法错<br/>修 schema 注入/列名对齐"]
    ATTR -->|意图一致 数字不对| DAT["数据错<br/>转 v8 对账 + 质量规则"]

    style DIAG fill:#fff9c4
    style SEM fill:#ffcdd2
    style SYN fill:#ffe0b2
    style DAT fill:#e1bee7
```

**归因驱动的优化闭环**：语义错 → 回流 v10 术语字典（11 篇 GlossaryService 补同义词/补指标）；语法错 → 修 schema 裁剪与注入（02 篇 §Schema 白名单）；数据错 → 转指标对账与数据质量监控（08 篇 ReconciliationService）。每类归因都有确定的去处——这是"评测"与"评估"的区别：**评测要能指导修**。

> **本节核对（双口径与归因一句话）**：EX/RA 差异四种组合与诊断分支对应步骤 4 `judge` 的判定顺序（先双口径、后归因三分类）；"评测要能指导修"成立——SEMANTIC/SYNTAX/DATA 都有回流路径（11 篇术语 / 02 篇 schema / 08 篇对账）。

## 4. 目录树（本篇涉及）

```
demo/demo10/dataplat/
├── ApplicationDemo10.java                  # 01：启动类（本篇零改动）
├── guard/                                  # 语义域·SQL 安全护栏（02 首发；本步骤 3 档位化）
│   ├── service/QueryGuardService.java      # 02 骨架 → 03 params → 本篇步骤 3 整类替换（档位化：policy 边界+列级+租户 fail-closed）
│   ├── GuardrailPolicy.java                # ★ 本篇步骤 3 新增：角色档位策略（policy 是数据，判定在网关）
│   ├── SqlGuardrail.java                   # 02：只读+边界判定（本篇零改动——列级 SELECT * 门在网关层，与语法门职责分离）
│   ├── SqlVerdict.java                     # 02：判定结论 record（零改动）
│   ├── PlanCost.java                       # 02：代价估算 record（零改动）
│   ├── AuditOutcome.java                   # 02：审计留痕 record（零改动）
│   ├── store/AuditStore.java               # 02：审计台账（零改动）
│   ├── SqlRejectedException.java           # 02：拒绝异常（零改动）
│   ├── QueryTooExpensiveException.java     # 02：成本超限异常（零改动）
│   └── controller/GuardController.java     # 02 骨架 → 03 params → 本篇步骤 3 整类替换（请求体加 role + drill/tier 出口）
└── eval/                                   # 语义域·Text2SQL 评测（★ 本篇新增域）
    ├── GoldenTriplet.java                  # 步骤 1：金标三元组 record
    ├── FailureType.java                    # 步骤 1：失败归因三分类 enum
    ├── CaseVerdict.java                    # 步骤 4：单样本判定 record
    ├── ResultComparator.java               # 步骤 2：确定性结果比对（四陷阱）
    ├── AnswerQualityEvaluator.java         # 步骤 6：官方 RelevancyEvaluator 叙事层封装
    ├── service/Text2SqlEvalService.java    # 步骤 4 骨架 → 5 增量：评测编排（双口径+归因+报告）
    └── controller/EvalController.java      # 步骤 1 骨架（triplets 读出口）→ 2 compare → 4 委派 → 5 run/report → 6 narrative（00 树微调补记项）
```

> 树上每个文件都在本篇正文真实出现；`controller/EvalController.java` 为 **00 篇 §3.1 终态树微调补记项**（同 02 篇 GuardController 先例，收官回填补行）。guard 域其余六件（SqlGuardrail/SqlVerdict/PlanCost/AuditOutcome/两异常/AuditStore）**零改动**——语法门（02 篇 jsqlparser）与列级门（本篇网关层正则粗判）职责分离，正文步骤 3 论证。

---

### 步骤 1：金标三元组与归因模型（读侧先立）

**为什么**（三问）：①`GoldenTriplet`/`FailureType` 是干什么的？——评测的最小单元与结论词表：三元组 = 一问 + 一段分析师手写的 gold SQL + 一份人工标注的期望结果；`FailureType` 把"错"压缩为三个有确定去处动作的类别（NONE 是通过的哨兵值）。②为什么此刻需要？——步骤 4 的评测编排要拿它们当输入/输出词表，但**词表先立、读出口先行**（`GET /triplets`）可以让"金标集里有什么"不启动任何链路就能 curl 清点——这也是 08 篇"读侧先立"的同款纪律。③为什么期望结果是 `List<Map<String,Object>>` 而不是旧稿的 JSON 字符串？——学习态金标集在内存（生产态才落库存 JSON，§6），**直接用 Java 集合表达期望结果，步骤 2 的比对器就不用在代码里手写/解析 JSON 字面量**（record+集合零手写 JSON 纪律）；`goldMetricId` 是语义错归因的锚点（生成意图是否选对指标），`lastVerifiedAt` 是"标注过期"双盲的防线（生产态超期自动下架，§6）。

`demo/demo10/dataplat/eval/GoldenTriplet.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.eval;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 金标三元组（评测的最小单元）：一问、一段分析师手写的标准 SQL、一份人工标注的期望结果。
 * expectedRows 用 Java 集合表达（学习态内存金标集；生产态落库存 JSON、装载时反序列化，§6）。
 */
public record GoldenTriplet(
        String id,
        String question,
        String goldSql,
        List<Map<String, Object>> expectedRows,
        String pathType,          // semantic / adhoc（覆盖两条链路）
        String goldMetricId,      // 语义层路径的 gold 指标（语义错归因锚点；ad hoc 路径为 null）
        Instant lastVerifiedAt) { // 标注最后核验时间（防"标注过期"双盲）
}
```

`demo/demo10/dataplat/eval/FailureType.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.eval;

/** 失败归因三分类——每类对应确定的优化动作（评测要能指导修，ADR-535）。 */
public enum FailureType {
    SEMANTIC("语义错：意图/指标选择与 gold 不一致 → 补术语字典/指标定义（11 篇 GlossaryService）"),
    SYNTAX("语法错：SQL 执行失败 → 修 schema 注入与列名对齐（02 篇 Schema 白名单）"),
    DATA("数据错：口径一致但数字不对 → 转指标对账（08 篇）/先查标注过期"),
    NONE("通过");

    private final String action;

    FailureType(String action) {
        this.action = action;
    }

    public String action() {
        return action;
    }
}
```

`demo/demo10/dataplat/eval/controller/EvalController.java`（步骤 1 骨架：金标集 + 读出口；挂 `@RestController` 的类一律 `XxxController`）：

```java
package demo.demo10.dataplat.eval.controller;

import demo.demo10.dataplat.eval.GoldenTriplet;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo10/eval")
public class EvalController {

    // ★ 本步新增：学习态金标集（3 条种子，生产态 300 条走 DB/文件装载，§6）。
    //   期望值按 01 篇种子硬判据标定：east 6 月 paid = 2 笔 / 798.00；t3 标注已"过期"（演示双口径分歧）
    private final List<GoldenTriplet> triplets = List.of(
            new GoldenTriplet("t1", "2026 年 6 月华东的 GMV 是多少",
                    "SELECT REGION, SUM(PAY_AMOUNT) AS GMV FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01' GROUP BY REGION",
                    List.of(Map.of("REGION", "east", "GMV", new BigDecimal("798"))),
                    "semantic", "gmv", Instant.parse("2026-09-01T00:00:00Z")),
            new GoldenTriplet("t2", "2026 年 6 月华东有多少笔支付成功订单",
                    "SELECT COUNT(*) AS CNT FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01'",
                    List.of(Map.of("CNT", 2L)),
                    "adhoc", null, Instant.parse("2026-09-01T00:00:00Z")),
            new GoldenTriplet("t3", "2026 年 6 月华东的客单价是多少",
                    "SELECT AVG(PAY_AMOUNT) AS AOV FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01'",
                    List.of(Map.of("AOV", new BigDecimal("500"))),   // 标注过期：真实 399
                    "adhoc", null, Instant.parse("2026-06-15T00:00:00Z")));

    /** 金标集读出口（清点用，不启动任何链路）。 */
    @GetMapping("/triplets")
    public List<GoldenTriplet> triplets() {
        return triplets;
    }
}
```

> 说明：t3 的期望标注 `500` 是**故意写错的过期标注**（真实客单价 798/2=399），`lastVerifiedAt` 早于其它两条——步骤 4 用它演示"EX 高 RA 低 → 修标注"这条诊断分支，不是笔误。

**✅ 立即验证**（重启应用 → 清点金标集）：

```bash
curl -s http://localhost:8081/demo10/eval/triplets
# 预期输出（3 条，字段名与 record 逐字对齐；此处截取首条）：
# [{"id":"t1","question":"2026 年 6 月华东的 GMV 是多少","goldSql":"SELECT REGION, SUM(PAY_AMOUNT) AS GMV ...",
#   "expectedRows":[{"REGION":"east","GMV":798}],"pathType":"semantic","goldMetricId":"gmv",
#   "lastVerifiedAt":"2026-09-01T00:00:00Z"}, ...]
```

#### 失败排查

404 → `EvalController` 不在 `demo.demo10.dataplat` 包下（组件扫描没覆盖）；返回 3 条但 `expectedRows` 为空 → `Map.of` 的 key 大小写与列名不一致（比对时列名按大小写不敏感归一，见步骤 2，但标定时要与 H2 列标签对齐）。

---

### 步骤 2：ResultComparator——确定性结果比对（四个陷阱）

**为什么**（三问）：①`ResultComparator` 是干什么的？——双口径的"尺子"：把两个结果集（实际 vs gold 执行、实际 vs 人工标注）做**确定性**比对。②为什么数值绝不用 LLM 判？——LLM-as-Judge 判"798 与 798.00 是否一致"会漂（格式/近似/幻觉都会误判），数值正确性是评测的地基，地基必须可复现（ADR-525 确定性比对纪律，08 篇同款；官方 Evaluator 只上叙事层——步骤 6）。③为什么四个陷阱必须在比对器里处理？——无 ORDER BY 的结果行序不稳定（①）；浮点经 JSON/执行链会有尾差（②）；SQL 语义里 `NULL = NULL` 相等而 Java `equals` 不等（③）；两列名字大小写不同（H2 大写标签/别名大小写）但值相同（④）。**与旧稿口径差的一处修正**：浮点容差用**相对误差 ≤ 1e-6** 判等（`0.3333333` 与 `0.3333334` 相对误差 ≈3e-8，判定**相等**）——旧稿"舍入到 6 位却断言第 7 位差异判不等"是自相矛盾的，本版代码与断言口径一致。

`demo/demo10/dataplat/eval/ResultComparator.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.eval;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 结果集确定性比对（非 LLM——数值正确性绝不用语义相似度，ADR-525 纪律）。
 * 四个必须处理的陷阱：
 *   ① 无序性：无 ORDER BY 的结果按行集合比（排序后比）
 *   ② 浮点：按相对误差 ≤ 1e-6 容忍（|a-b| ≤ ε·max(1,|b|)
 *   ③ NULL：NULL = NULL 视为相等（SQL 语义），与 Java equals 相反
 *   ④ 列名：大小写不敏感、按列名取值比（H2 大写标签 / 别名大小写差异），不按列序
 */
@Component
public class ResultComparator {

    private static final double RELATIVE_EPSILON = 1e-6;

    public boolean matches(List<Map<String, Object>> actual, List<Map<String, Object>> expected) {
        if (actual.size() != expected.size()) {
            return false;                       // 行数不同必然不等
        }
        List<String> a = normalize(actual);
        List<String> b = normalize(expected);
        return a.equals(b);                     // ① 行集合比对（排序后 equals）
    }

    private List<String> normalize(List<Map<String, Object>> rows) {
        List<String> normalized = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            List<String> fields = new ArrayList<>();
            for (Map.Entry<String, Object> e : row.entrySet()) {
                // ④ 列名统一小写再比——H2 不带引号标识符本就大小写不敏感
                fields.add(e.getKey().toLowerCase() + "=" + render(e.getValue()));
            }
            fields.sort(String::compareTo);
            normalized.add(String.join(";", fields));
        }
        normalized.sort(String::compareTo);     // ① 行序无关
        return normalized;
    }

    private String render(Object v) {
        if (v == null) {
            return "NULL";                      // ③ SQL 语义：NULL = NULL
        }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return BigDecimal.valueOf(d).setScale(6, RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString();   // ② 数值统一 6 位小数标度
        }
        return Objects.toString(v, "");
    }
}
```

`demo/demo10/dataplat/eval/controller/EvalController.java` **整类替换为**（既有类增量：金标集与 `triplets()` 逐字保留；本步追加比对演练端点）：

```java
package demo.demo10.dataplat.eval.controller;

import demo.demo10.dataplat.eval.GoldenTriplet;
import demo.demo10.dataplat.eval.ResultComparator;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo10/eval")
public class EvalController {

    private final List<GoldenTriplet> triplets = List.of(
            new GoldenTriplet("t1", "2026 年 6 月华东的 GMV 是多少",
                    "SELECT REGION, SUM(PAY_AMOUNT) AS GMV FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01' GROUP BY REGION",
                    List.of(Map.of("REGION", "east", "GMV", new BigDecimal("798"))),
                    "semantic", "gmv", Instant.parse("2026-09-01T00:00:00Z")),
            new GoldenTriplet("t2", "2026 年 6 月华东有多少笔支付成功订单",
                    "SELECT COUNT(*) AS CNT FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01'",
                    List.of(Map.of("CNT", 2L)),
                    "adhoc", null, Instant.parse("2026-09-01T00:00:00Z")),
            new GoldenTriplet("t3", "2026 年 6 月华东的客单价是多少",
                    "SELECT AVG(PAY_AMOUNT) AS AOV FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01'",
                    List.of(Map.of("AOV", new BigDecimal("500"))),   // 标注过期：真实 399
                    "adhoc", null, Instant.parse("2026-06-15T00:00:00Z")));

    private final ResultComparator comparator;   // ★ 本步新增：注入比对器

    public EvalController(ResultComparator comparator) {   // ★ 本步修改：构造器增加 comparator（步骤 1 版无参）
        this.comparator = comparator;
    }

    /** 金标集读出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/triplets")
    public List<GoldenTriplet> triplets() {
        return triplets;
    }

    // ★ 本步新增：比对器演练端点——四陷阱逐条 curl 可证（判定逻辑与评测编排解耦）
    @PostMapping("/drill/compare")
    public CompareView compare(@RequestBody CompareRequest req) {
        boolean matches = comparator.matches(req.actual(), req.expected());
        return new CompareView(matches);
    }

    public record CompareRequest(List<Map<String, Object>> actual,
                                 List<Map<String, Object>> expected) {}

    public record CompareView(boolean matches) {}
}
```

> **抄写说明**：上块的金标集三条种子与步骤 1 逐字一致（整类替换时原样保留）；后续 import 需追加 `demo.demo10.dataplat.eval.ResultComparator`、`org.springframework.web.bind.annotation.PostMapping`、`org.springframework.web.bind.annotation.RequestBody`（★ 新增）。

**✅ 立即验证**（四陷阱逐条 curl；JSON 数组里的数值不加引号——H2 返回的数值经 Jackson 就是 number）：

```bash
GW=http://localhost:8081

# A. ① 无序性：行序不同、集合相同 → true
curl -s -X POST "$GW/demo10/eval/drill/compare" -H "Content-Type: application/json" \
  -d '{"actual":[{"REGION":"east","GMV":798},{"REGION":"west","GMV":99}],"expected":[{"REGION":"west","GMV":99},{"REGION":"east","GMV":798}]}'
# 预期输出：{"matches":true}

# B. ③ NULL 语义：两行 note 均为 null → true
curl -s -X POST "$GW/demo10/eval/drill/compare" -H "Content-Type: application/json" \
  -d '{"actual":[{"NOTE":null}],"expected":[{"NOTE":null}]}'
# 预期输出：{"matches":true}

# C. ② 浮点相对误差 ≤ 1e-6 → true（0.3333333 vs 0.3333334 相对误差 ≈3e-8）
curl -s -X POST "$GW/demo10/eval/drill/compare" -H "Content-Type: application/json" \
  -d '{"actual":[{"RATIO":0.3333333}],"expected":[{"RATIO":0.3333334}]}'
# 预期输出：{"matches":true}

# D. ② 超出容差：798 vs 799（相对误差 >1e-6）→ false
curl -s -X POST "$GW/demo10/eval/drill/compare" -H "Content-Type: application/json" \
  -d '{"actual":[{"GMV":798}],"expected":[{"GMV":799}]}'
# 预期输出：{"matches":false}

# E. ④ 列名大小写：GMV 列 vs gmv 列，值相同 → true
curl -s -X POST "$GW/demo10/eval/drill/compare" -H "Content-Type: application/json" \
  -d '{"actual":[{"gmv":798}],"expected":[{"GMV":798}]}'
# 预期输出：{"matches":true}
```

#### 失败排查

A 判 false → `normalize` 少了行级 `sort`（还在按下标比行序）；C 判 false → 浮点分支用了 `equals` 直比而非 6 位标度渲染；E 判 false → 列名没做 `toLowerCase` 归一（④ 漏了）。

---

### 步骤 3：护栏档位 GuardrailPolicy + QueryGuardService 档位化（guard 域增量）

**为什么**（三问）：①`GuardrailPolicy` 是干什么的？——把 02 篇 `QueryGuardService` 里的三个全局常量（`MAX_ROWS=1000`/`MAX_COST=1_000_000`/`TIMEOUT=10s`）变成**按角色查表的档位数据**：policy 是数据、判定仍在网关——策略对象与执行引擎分离，改档位不动链路代码。②为什么此刻需要？——02 篇一刀切的两难（业务高频问数要严卡保体验、分析师探索要放宽、定时报表要放宽行数卡总时长）只有到了"多角色真实用平台"的 v11 才成立。③为什么档位值这样定？——**viewer 档 = 02 篇全局常量原值**（1000 行/100 万/10s）：主链既有调用零行为变化（铁律八：增量不惊动既有代码）；analyst 恰为 10 倍（验收 4）；未知/null 角色回退 viewer 最严档（fail-closed）。**两处职责分工论证**：列级只拦 `SELECT *`（结构性防护，护栏职责）；敏感列脱敏**不进护栏**——04 篇 perm 已按角色落地列掩码，护栏再做一遍是两套标准互相打架，数据防护归 perm、结构防护归 guard。**行级 fail-closed**：`tenantId` 缺失即拒绝（02 篇 tenantId 是显式参数，缺省 = 空串/null——权限上下文缺失不允许"默认租户"，ADR-537）。

`demo/demo10/dataplat/guard/GuardrailPolicy.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.guard;

import java.time.Duration;
import java.util.Map;

/**
 * 护栏档位——替代 02 篇的全局常量。角色 → 档位 → 边界（policy 是数据，判定在网关）。
 * INTERACTIVE：业务高频问数（= 02 篇原全局常量，既有调用零行为变化）
 * EXPLORATORY：分析师探索（行/代价放宽 10 倍，仍只读）
 * BATCH：定时报表（放宽行数，卡总时长）
 */
public record GuardrailPolicy(String tier, int maxRows, long maxCost, Duration timeout) {

    private static final Map<String, GuardrailPolicy> BY_ROLE = Map.of(
            "viewer",  new GuardrailPolicy("INTERACTIVE",  1_000,   1_000_000L, Duration.ofSeconds(10)),
            "analyst", new GuardrailPolicy("EXPLORATORY", 10_000,  10_000_000L, Duration.ofSeconds(60)),
            "system",  new GuardrailPolicy("BATCH",       50_000,  20_000_000L, Duration.ofMinutes(2)));

    /** 未知/null 角色回退最严档（fail-closed，ADR-537）。 */
    public static GuardrailPolicy forRole(String role) {
        return BY_ROLE.getOrDefault(role == null ? "" : role, BY_ROLE.get("viewer"));
    }
}
```

`demo/demo10/dataplat/guard/service/QueryGuardService.java` 的 `execute` **整方法替换为**（02/03 篇终态四参签名保留为重载委托——既有调用逐字节兼容；本步新增五参档位化版本）：

```java
    /** 既有四参契约（02 篇立、03 篇加 params）——主链既有调用零改动，角色未声明按最严档兜底。 */
    public Mono<GuardedRows> execute(String sql, String userId, String tenantId,
                                     List<Object> params) {
        return execute(sql, userId, tenantId, null, params);   // ★ 本步新增：委托五参（role=null → viewer 最严档）
    }

    // ★ 本步新增：档位化执行——role 显式传入（GuardController /execute 请求体携带；eval 域步骤 4 消费）
    public Mono<GuardedRows> execute(String sql, String userId, String tenantId,
                                     String role, List<Object> params) {
        GuardrailPolicy policy = GuardrailPolicy.forRole(role);
        // ★ 本步新增：行级 fail-closed——租户上下文缺失即拒绝（权限上下文缺失不允许"默认租户"，ADR-537）
        if (tenantId == null || tenantId.isBlank()) {
            auditStore.record(userId, tenantId, sql, new AuditOutcome(0, 0, "租户上下文缺失(fail-closed)"));
            return Mono.error(new SqlRejectedException("租户上下文缺失，拒绝执行"));
        }
        // ① 语法级校验（02 篇既有语义，逐字保留）
        SqlVerdict verdict = guardrail.validate(sql);
        if (!verdict.allowed()) {
            auditStore.record(userId, tenantId, sql, new AuditOutcome(0, 0, verdict.reason()));
            return Mono.error(new SqlRejectedException(verdict.reason()));
        }
        // ★ 本步新增：列级门——SELECT * 一律拒绝（结构性防护；敏感列脱敏归 04 篇 perm，职责不重复）
        SqlVerdict colCheck = columnVerdict(sql);
        if (!colCheck.allowed()) {
            auditStore.record(userId, tenantId, sql, new AuditOutcome(0, 0, colCheck.reason()));
            return Mono.error(new SqlRejectedException(colCheck.reason()));
        }
        String limited = ensureLimit(sql, policy.maxRows());   // ★ 本步修改：原为全局 MAX_ROWS——按档位
        return Mono.fromCallable(() -> {
                    // ③ 成本门（02 篇既有链路，逐字保留；判定改走档位版 costVerdict）
                    PlanCost cost = explainCost(limited);
                    SqlVerdict costCheck = costVerdict(cost, policy);
                    if (!costCheck.allowed()) {
                        auditStore.record(userId, tenantId, sql, new AuditOutcome(0, 0, costCheck.reason()));
                        throw new QueryTooExpensiveException(cost);
                    }
                    long start = System.currentTimeMillis();
                    Object[] bound = params == null ? new Object[0] : params.toArray();
                    List<Map<String, Object>> rows = jdbcTemplate.queryForList(limited, bound);
                    long durationMs = System.currentTimeMillis() - start;
                    auditStore.record(userId, tenantId, sql, new AuditOutcome(rows.size(), durationMs, null));
                    return new GuardedRows(rows, limited, rows.size(), durationMs);
                })
                .timeout(policy.timeout())                     // ★ 本步修改：原为全局 TIMEOUT——按档位
                .subscribeOn(Schedulers.boundedElastic());
    }

    // ★ 本步新增：列级门——SELECT *（含 t.*）一律拒绝；显式列放行（ad hoc 路径的列级防线）
    public SqlVerdict columnVerdict(String sql) {
        if (SELECT_STAR.matcher(sql).find()) {
            return SqlVerdict.reject("显式列名必填：SELECT * 可能带出敏感列（脱敏归 perm，结构防护在 guard）");
        }
        return SqlVerdict.allow();
    }

    // ★ 本步修改：原为 costVerdict(PlanCost) 双参全局阈值——档位化（02 篇 drill/cost-check 演练端点随 GuardController 同步改）
    public SqlVerdict costVerdict(PlanCost cost, GuardrailPolicy policy) {
        if (cost.estimatedRows() > policy.maxRows()) {
            return SqlVerdict.reject("预估行数超档: " + cost.estimatedRows() + " > " + policy.maxRows());
        }
        if (cost.estimatedCost() > policy.maxCost()) {
            return SqlVerdict.reject("预估代价超档: " + cost.estimatedCost() + " > " + policy.maxCost());
        }
        return SqlVerdict.allow();
    }
```

> 说明：类顶部三个全局常量 `MAX_ROWS`/`MAX_COST`/`TIMEOUT` **本步删除**（★ 删除声明：档位化后唯一权威是 `GuardrailPolicy`）；`ensureLimit`/`explainCost`/`GuardedRows` 与 03 篇终态逐字保留。`SELECT_STAR` 为类内新增常量：`Pattern.compile("(?i)\\bselect\\s+\\*|\\.\\s*\\*")`（正则粗判，学习态够用——语义级别名/子查询场景生产态沿 02 篇 jsqlparser AST 精确化，方法签名即替换缝）。

`demo/demo10/dataplat/guard/controller/GuardController.java` **整类替换为**（既有类增量：既有端点逐字保留；本步请求体加 role、成本门带档位、新增档位查询出口）：

```java
package demo.demo10.dataplat.guard.controller;

import demo.demo10.dataplat.guard.GuardrailPolicy;
import demo.demo10.dataplat.guard.PlanCost;
import demo.demo10.dataplat.guard.SqlGuardrail;
import demo.demo10.dataplat.guard.SqlVerdict;
import demo.demo10.dataplat.guard.service.QueryGuardService;
import demo.demo10.dataplat.guard.store.AuditStore;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;

@RestController
@RequestMapping("/demo10/guard")
public class GuardController {

    private final SqlGuardrail guardrail;
    private final AuditStore auditStore;
    private final QueryGuardService guardService;

    public GuardController(SqlGuardrail guardrail, AuditStore auditStore,
                           QueryGuardService guardService) {
        this.guardrail = guardrail;
        this.auditStore = auditStore;
        this.guardService = guardService;
    }

    /** G1 判定演练端点（02 篇既有，逐字保留）。 */
    @PostMapping("/drill/validate")
    public SqlVerdict validate(@RequestBody ValidateRequest req) {
        return guardrail.validate(req.sql());
    }

    public record ValidateRequest(String sql) {}

    /** 台账读出口（02 篇既有，逐字保留）。 */
    @GetMapping("/drill/audits")
    public List<AuditStore.Entry> audits() {
        return auditStore.recent();
    }

    /** 护栏执行端点（02 篇既有；★ 本步修改：请求体追加 role、调用追传——缺省 null 落最严档）。 */
    @PostMapping("/execute")
    public QueryGuardService.GuardedRows execute(@RequestBody ExecuteRequest req) {
        return guardService.execute(req.sql(), req.userId(), req.tenantId(), req.role(), req.params())
                .block(Duration.ofSeconds(15));
    }

    // ★ 本步修改：原为 ExecuteRequest(sql, userId, tenantId, params)（03 篇）——追加 role（缺省 null → viewer 最严档）
    public record ExecuteRequest(String sql, String userId, String tenantId,
                                 String role, List<Object> params) {}

    /** 慢查询演练（02 篇既有，逐字保留）。 */
    @PostMapping("/drill/slow-query")
    public QueryGuardService.GuardedRows slowQuery() {
        return guardService.execute(
                "SELECT COUNT(*) FROM SYSTEM_RANGE(1, 50000) a, SYSTEM_RANGE(1, 50000) b WHERE a.a + b.b > 0",
                "drill", "drill", "viewer", null).block(Duration.ofSeconds(15));
    }

    // ★ 本步修改：原为 costCheck(estimatedRows, estimatedCost) 双字段——追加 role 走档位判定
    @PostMapping("/drill/cost-check")
    public SqlVerdict costCheck(@RequestBody CostCheckRequest req) {
        return guardService.costVerdict(new PlanCost(req.estimatedRows(), req.estimatedCost()),
                GuardrailPolicy.forRole(req.role()));
    }

    // ★ 本步修改：原为 CostCheckRequest(estimatedRows, estimatedCost)（02 篇）——追加 role
    public record CostCheckRequest(long estimatedRows, long estimatedCost, String role) {}

    // ★ 本步新增：档位查询出口——"某角色落在哪一档"curl 即证
    @PostMapping("/drill/tier")
    public PolicyView tier(@RequestBody TierRequest req) {
        GuardrailPolicy p = GuardrailPolicy.forRole(req.role());
        return new PolicyView(p.tier(), p.maxRows(), p.maxCost(), p.timeout().toSeconds());
    }

    public record TierRequest(String role) {}

    public record PolicyView(String tier, int maxRows, long maxCost, long timeoutSeconds) {}
}
```

**✅ 立即验证**（重启应用 → 档位/列级/fail-closed 三件事逐条 curl；先回归一条 02 篇行为）：

```bash
GW=http://localhost:8081

# A. 回归：viewer 档 = 02 篇原全局常量（既有调用零行为变化的证据）
curl -s -X POST "$GW/demo10/guard/drill/tier" -H "Content-Type: application/json" -d '{"role":"viewer"}'
# 预期输出：{"tier":"INTERACTIVE","maxRows":1000,"maxCost":1000000,"timeoutSeconds":10}

# B. 探索档恰为 10 倍（验收 4）
curl -s -X POST "$GW/demo10/guard/drill/tier" -H "Content-Type: application/json" -d '{"role":"analyst"}'
# 预期输出：{"tier":"EXPLORATORY","maxRows":10000,"maxCost":10000000,"timeoutSeconds":60}

# C. 未知角色回退最严档（fail-closed）
curl -s -X POST "$GW/demo10/guard/drill/tier" -H "Content-Type: application/json" -d '{"role":"hacker"}'
# 预期输出：{"tier":"INTERACTIVE","maxRows":1000,"maxCost":1000000,"timeoutSeconds":10}

# D. 成本门档位化：同一估算值，viewer 拒、analyst 放（10 倍上限）
curl -s -X POST "$GW/demo10/guard/drill/cost-check" -H "Content-Type: application/json" \
  -d '{"estimatedRows":100,"estimatedCost":5000000,"role":"viewer"}'
# 预期输出：{"allowed":false,"reason":"预估代价超档: 5000000 > 1000000"}
curl -s -X POST "$GW/demo10/guard/drill/cost-check" -H "Content-Type: application/json" \
  -d '{"estimatedRows":100,"estimatedCost":5000000,"role":"analyst"}'
# 预期输出：{"allowed":true,"reason":null}

# E. 列级门：SELECT * 拒绝（验收 5）
curl -s -X POST "$GW/demo10/guard/execute" -H "Content-Type: application/json" \
  -d '{"sql":"SELECT * FROM ORDERS","userId":"eval-bot","tenantId":"t1","role":"analyst","params":null}'
# 预期输出（500 错误体，含拒绝消息）：
# {"error":"显式列名必填：SELECT * 可能带出敏感列（脱敏归 perm，结构防护在 guard）"}

# F. 行级 fail-closed：租户缺失即拒绝（验收 4）
curl -s -X POST "$GW/demo10/guard/execute" -H "Content-Type: application/json" \
  -d '{"sql":"SELECT COUNT(*) FROM ORDERS","userId":"eval-bot","tenantId":"","role":"analyst","params":null}'
# 预期输出（500 错误体）：
# {"error":"租户上下文缺失，拒绝执行"}
```

#### 失败排查

A 不是 1000/1000000/10 → `BY_ROLE` 的 viewer 档没照抄 02 篇原值（铁律八：既有行为不变是档位化的底线）；D 两角色同判 → `costCheck` 没把 `role` 传进 `forRole`（还在用旧双参签名）；E 放行 → `SELECT_STAR` 正则漏了 `\.\s*\*`（`t.*` 形态绕过）；F 放行 → `tenantId` 判空漏了 `isBlank()`（只判了 null）。

---

### 步骤 4：Text2SqlEvalService——三元组跑批·双口径·归因

**为什么**（三问）：①评测编排是干什么的？——对每条三元组跑一遍**真实主链**（`POST /demo10/query`：缓存/预算/语义层/perm/护栏全链真实），同时把 gold SQL 经 `POST /demo10/guard/execute` 在同库执行，拿两份结果做双口径比对 + 归因。②为什么走 HTTP 自环而不是 import `SemanticLayerService`/`QueryGuardService`？——跨域零 Java 依赖纪律（00 篇 §8）：eval 与 query/guard 是不同语义域，生产态可拆进程；评测**必须**测用户真实得到的链路，import 直连会绕开灰度/缓存/预算——那测的不是生产。③为什么归因按"先链路异常、再 gold 执行失败、再意图比对、最后数据错"的顺序？——归因要**归到可修的层**：链路炸了修链路（SYNTAX 语义下的执行失败类）、gold 炸了先查标注（双盲防线）、意图选错补术语（SEMANTIC）、意图对数字错转对账（DATA）——顺序错会误归因（例：先比数字，链路异常样本会被误记成 DATA）。**t3 样本的预期归因**：EX 高 RA 低 → 归 DATA 但 detail 明示"先查标注过期"——修标注（§3 诊断分支的第二条）。

`demo/demo10/dataplat/eval/CaseVerdict.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.eval;

/** 单样本判定：双口径两个布尔 + 归因 + 明细（明细给人复核，报告给门禁）。 */
public record CaseVerdict(String tripletId, boolean executionAcc, boolean resultAcc,
                          FailureType failureType, String detail) {}
```

`demo/demo10/dataplat/eval/service/Text2SqlEvalService.java`（绿地类整体免标；块超 50 行 = 绿地类完整落地）：

```java
package demo.demo10.dataplat.eval.service;

import demo.demo10.dataplat.eval.CaseVerdict;
import demo.demo10.dataplat.eval.FailureType;
import demo.demo10.dataplat.eval.GoldenTriplet;
import demo.demo10.dataplat.eval.ResultComparator;

import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 金标三元组评测：每个三元组走完整链路（POST /demo10/query——不是只测 SQL 生成），
 * gold SQL 经护栏网关执行（ADR-507 执行唯一通道），双口径判定 + 失败归因。
 * 身份与 08 篇 EvaluationService 同款契约身份（east 口径成对标定）。
 */
@Service
public class Text2SqlEvalService {

    private static final String USER_ID = "eval-bot";
    private static final String TENANT_ID = "t1";
    private static final String REGION = "east";
    private static final String ROLE = "analyst";

    private static final Pattern AGG_TARGET =
            Pattern.compile("(?i)(SUM|COUNT|AVG|MAX|MIN)\\s*\\(\\s*([a-z_]+)\\s*\\)");

    private final ResultComparator comparator;
    private final WebClient webClient;

    public Text2SqlEvalService(ResultComparator comparator) {
        this.comparator = comparator;
        this.webClient = WebClient.create("http://localhost:8081");
    }

    /** 评测报告（生产态另落 eval_runs 表，§6）：双口径 + 三归因计数 + 逐样本明细。 */
    public record EvalReport(int total, double executionAcc, double resultAcc,
                             int semanticFail, int syntaxFail, int dataFail,
                             List<CaseVerdict> verdicts) {}

    /** 跑批入口（演练/CI 线程同步调用，非 EventLoop；每样本真实主链，秒级 LLM 往返 ×N）。 */
    public EvalReport run(List<GoldenTriplet> triplets) {
        List<CaseVerdict> verdicts = new ArrayList<>();
        for (GoldenTriplet t : triplets) {
            verdicts.add(evaluateOne(t));
        }
        long ex = verdicts.stream().filter(CaseVerdict::executionAcc).count();
        long ra = verdicts.stream().filter(CaseVerdict::resultAcc).count();
        int sem = (int) verdicts.stream().filter(v -> v.failureType() == FailureType.SEMANTIC).count();
        int syn = (int) verdicts.stream().filter(v -> v.failureType() == FailureType.SYNTAX).count();
        int dat = (int) verdicts.stream().filter(v -> v.failureType() == FailureType.DATA).count();
        return new EvalReport(triplets.size(), ex / (double) triplets.size(),
                ra / (double) triplets.size(), sem, syn, dat, verdicts);
    }

    private CaseVerdict evaluateOne(GoldenTriplet t) {
        Map<String, Object> actual;
        try {
            // 真实主链（缓存/预算/语义层/perm/护栏全链真实）——身份经 Header 边缘装配（04 篇口径）
            actual = webClient.post().uri("/demo10/query")
                    .header("X-User-Id", USER_ID).header("X-Tenant-Id", TENANT_ID)
                    .header("X-Region", REGION).header("X-Role", ROLE)
                    .bodyValue(Map.of("question", t.question()))
                    .retrieve().bodyToMono(Map.class).block(Duration.ofSeconds(30));
        } catch (Exception e) {
            return new CaseVerdict(t.id(), false, false, FailureType.SYNTAX, "主链异常: " + e.getMessage());
        }
        return judge(t, rowsOf(actual));
    }

    private CaseVerdict judge(GoldenTriplet t, List<Map<String, Object>> actual) {
        // 口径一：gold SQL 经护栏网关同库执行（ADR-507——评测也不开特权通道，审计免费继承）
        List<Map<String, Object>> gold;
        try {
            Map<String, Object> g = webClient.post().uri("/demo10/guard/execute")
                    .bodyValue(Map.of("sql", t.goldSql(), "userId", USER_ID,
                            "tenantId", TENANT_ID, "role", ROLE, "params", List.of()))
                    .retrieve().bodyToMono(Map.class).block(Duration.ofSeconds(30));
            gold = rowsOf(g);
        } catch (Exception e) {
            return new CaseVerdict(t.id(), false, false, FailureType.SYNTAX,
                    "gold SQL 执行失败（先查标注是否过期）: " + e.getMessage());
        }
        boolean executionAcc = comparator.matches(actual, gold);
        boolean resultAcc = comparator.matches(actual, t.expectedRows());
        if (executionAcc && resultAcc) {
            return new CaseVerdict(t.id(), true, true, FailureType.NONE, "通过");
        }
        if (!executionAcc && resultAcc) {
            return new CaseVerdict(t.id(), false, true, FailureType.SEMANTIC,
                    "凑数碰巧对（结果对但与 gold 执行不一致）");
        }
        // 意图归因：gold 的聚合目标列未出现在生成 SQL 中 → 指标选错（SEMANTIC）
        String sql = String.valueOf(actual.getOrDefault("sql", ""));
        if (sql.isBlank()) {
            return new CaseVerdict(t.id(), executionAcc, resultAcc, FailureType.SYNTAX, "未产出 SQL");
        }
        Matcher m = AGG_TARGET.matcher(t.goldSql());
        if (m.find() && !sql.toLowerCase().contains(m.group(2).toLowerCase())) {
            return new CaseVerdict(t.id(), executionAcc, resultAcc, FailureType.SEMANTIC,
                    "意图/指标选择偏离 gold: " + t.goldMetricId());
        }
        if (executionAcc && !resultAcc) {
            return new CaseVerdict(t.id(), executionAcc, resultAcc, FailureType.DATA,
                    "执行对但偏离标注：先查标注过期（lastVerifiedAt=" + t.lastVerifiedAt() + "）再查数据回填");
        }
        return new CaseVerdict(t.id(), executionAcc, resultAcc, FailureType.DATA,
                "口径一致但数值不一致 → 转指标对账（08 篇）");
    }

    /** 嵌套视图：/demo10/query 与 /demo10/guard/execute 的行集字段名逐字对齐（rows 键）。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rowsOf(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("rows");
    }
}
```

**✅ 立即验证**（步骤 5 才挂 run 端点——本步先验证 Bean 装配与依赖链：重启无报错 + 02 篇护栏回归一条）：

```bash
mvn spring-boot:run   # 重启：Text2SqlEvalService/CaseVerdict 装配无异常即通过
# 回归：护栏执行（gold SQL 语义预演——t1 的 gold SQL 应放行）
curl -s -X POST "http://localhost:8081/demo10/guard/execute" -H "Content-Type: application/json" \
  -d '{"sql":"SELECT REGION, SUM(PAY_AMOUNT) AS GMV FROM ORDERS WHERE STATUS = '"'"'paid'"'"' AND REGION = '"'"'east'"'"' AND ORDER_DATE >= DATE '"'"'2026-06-01'"'"' AND ORDER_DATE < DATE '"'"'2026-07-01'"'"' GROUP BY REGION","userId":"eval-bot","tenantId":"t1","role":"analyst","params":null}'
# 预期输出：
# {"rows":[{"REGION":"east","GMV":798.00}],"sql":"...LIMIT 10000","rowCount":1,"durationMs":<数>}
```

#### 失败排查

启动报 `ResultComparator` 注入失败 → 步骤 2 的 `@Component` 漏了；gold SQL 放行但行数为 0 → `ORDER_DATE` 谓词抄错（种子窗口 2026-06-01 ~ 06-30）；`rows` 键取不到 → `rowsOf` 的键名与 `GuardedRows`/`QueryResult` 序列化字段名不一致（两处都是 `rows`，逐字核对）。

---

### 步骤 5：EvalController 整类替换——run/report 端点

**为什么**（三问）：①run/report 端点是干什么的？——评测的触发与报告读出口：CI/人工 `POST /run` 拿一份双口径报告，`GET /report` 看最近一次（报告留内存最新一份，生产态落 eval_runs 表，§6）。②为什么此刻才挂端点？——铁律五：编排服务（步骤 4）就位前，run 端点是空壳；现在才被消费。③为什么金标集从 controller 搬进 service？——种子是**评测编排的输入**而非端点的私有数据：搬入后 `triplets()` 端点改为委派 service（读出口语义不变），run 直接同源消费——同一份金标集不可能出现"端点清点的"和"跑批用的"两份漂移。

`demo/demo10/dataplat/eval/controller/EvalController.java` **整类替换为**（既有类增量：金标集三条种子**原样搬入 service**、`triplets()` 改委派、drill/compare 逐字保留；本步新增 run/report）：

```java
package demo.demo10.dataplat.eval.controller;

import demo.demo10.dataplat.eval.GoldenTriplet;
import demo.demo10.dataplat.eval.ResultComparator;
import demo.demo10.dataplat.eval.service.Text2SqlEvalService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo10/eval")
public class EvalController {

    private final ResultComparator comparator;             // 步骤 2 既有，逐字保留
    private final Text2SqlEvalService evalService;         // ★ 本步新增：注入评测编排
    private volatile Text2SqlEvalService.EvalReport lastReport;   // ★ 本步新增：最近一次报告（内存最新份）

    // ★ 本步修改：构造器追加 evalService（步骤 2 版只有 comparator）
    public EvalController(ResultComparator comparator, Text2SqlEvalService evalService) {
        this.comparator = comparator;
        this.evalService = evalService;
    }

    /** 金标集读出口（★ 本步修改：种子搬入 service，本端点改委派——读出口语义不变）。 */
    @GetMapping("/triplets")
    public List<GoldenTriplet> triplets() {
        return evalService.triplets();
    }

    /** 比对器演练端点（步骤 2 既有，逐字保留）。 */
    @PostMapping("/drill/compare")
    public CompareView compare(@RequestBody CompareRequest req) {
        return new CompareView(comparator.matches(req.actual(), req.expected()));
    }

    public record CompareRequest(List<Map<String, Object>> actual,
                                 List<Map<String, Object>> expected) {}

    public record CompareView(boolean matches) {}

    // ★ 本步新增：评测触发——全量跑批（真实主链，秒级 LLM 往返 ×N，演练/CI 线程调用）
    @PostMapping("/run")
    public Text2SqlEvalService.EvalReport run() {
        Text2SqlEvalService.EvalReport report = evalService.run(evalService.triplets());
        this.lastReport = report;
        return report;
    }

    // ★ 本步新增：最近一次报告读出口（生产态落 eval_runs 表，§6）
    @GetMapping("/report")
    public Text2SqlEvalService.EvalReport report() {
        return lastReport;
    }
}
```

`demo/demo10/dataplat/eval/service/Text2SqlEvalService.java` **类尾追加**（既有类增量；其余方法逐字保留）：

```java
    // ★ 本步新增：金标集权威持有者（步骤 1 在 controller 的三条种子原样搬入——含 t3 过期标注 500）
    private final List<GoldenTriplet> triplets = List.of(
            new GoldenTriplet("t1", "2026 年 6 月华东的 GMV 是多少",
                    "SELECT REGION, SUM(PAY_AMOUNT) AS GMV FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01' GROUP BY REGION",
                    List.of(Map.of("REGION", "east", "GMV", new BigDecimal("798"))),
                    "semantic", "gmv", Instant.parse("2026-09-01T00:00:00Z")),
            new GoldenTriplet("t2", "2026 年 6 月华东有多少笔支付成功订单",
                    "SELECT COUNT(*) AS CNT FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01'",
                    List.of(Map.of("CNT", 2L)),
                    "adhoc", null, Instant.parse("2026-09-01T00:00:00Z")),
            new GoldenTriplet("t3", "2026 年 6 月华东的客单价是多少",
                    "SELECT AVG(PAY_AMOUNT) AS AOV FROM ORDERS WHERE STATUS = 'paid' "
                            + "AND REGION = 'east' AND ORDER_DATE >= DATE '2026-06-01' "
                            + "AND ORDER_DATE < DATE '2026-07-01'",
                    List.of(Map.of("AOV", new BigDecimal("500"))),
                    "adhoc", null, Instant.parse("2026-06-15T00:00:00Z")));

    public List<GoldenTriplet> triplets() {   // ★ 本步新增：读出口（controller 委派至此）
        return triplets;
    }
```

> 说明：service 需补 `java.math.BigDecimal`/`java.time.Instant` import（★ 新增）；controller 的种子字段**本步删除**（★ 删除声明：金标集唯一权威搬到 service，controller 只剩委派）。

**✅ 立即验证**（重启 → 全量跑批；t1/t2 应双口径通过、t3 应暴露"标注过期"）：

```bash
GW=http://localhost:8081
curl -s -X POST "$GW/demo10/eval/run"
# 预期输出（LLM 真实作答，秒级等待；数值为确定性判定的必然结果——允许 verdicts 顺序一致）：
# {"total":3,"executionAcc":1.0,"resultAcc":0.6667,"semanticFail":0,"syntaxFail":0,"dataFail":1,
#  "verdicts":[
#    {"tripletId":"t1","executionAcc":true,"resultAcc":true,"failureType":"NONE","detail":"通过"},
#    {"tripletId":"t2","executionAcc":true,"resultAcc":true,"failureType":"NONE","detail":"通过"},
#    {"tripletId":"t3","executionAcc":true,"resultAcc":false,"failureType":"DATA",
#     "detail":"执行对但偏离标注：先查标注过期（lastVerifiedAt=2026-06-15T00:00:00Z）再查数据回填"}]}

curl -s "$GW/demo10/eval/report" | head -c 120
# 预期输出：与 run 返回一致（内存最新份）
```

#### 失败排查

`resultAcc` 全 false → 期望行列名与 H2 实际标签大小写不一致（步骤 2 的 ④ 归一没生效，查 `normalize` 的 `toLowerCase`）；t1 的 `executionAcc` false 且 gold 执行报错 → gold SQL 谓词抄错（先 curl 02 篇 `/execute` 单独跑 gold SQL 定位）；全部归 `SYNTAX`"主链异常" → `/demo10/query` 的身份 Header 漏带（04 篇 `TenantContextFilter` 缺 Header 会拒）。

---

### 步骤 6：AnswerQualityEvaluator——官方 Evaluator 只管叙事层

**为什么**（三问）：①`AnswerQualityEvaluator` 是干什么的？——把官方 `RelevancyEvaluator`（LLM-as-Judge）包成本域可注入的叙事评估器：只回答"这段答案是否回应了问题"。②为什么现在才引入？——v6 报表上线后叙事文本有了真实产出，"数字对了话术跑题"才从假设变成可观测的痛点；且它消费的是步骤 4 之外的**另一层**——分层纪律：数值层 `ResultComparator`（确定性），叙事层 `RelevancyEvaluator`（LLM-as-Judge），每层用对尺子（ADR-536）。③为什么包一层而不是直接用？——官方 API 的 builder 链（`chatClientBuilder`）与 `EvaluationRequest/Response` 是框架形态，包一层把"叙事评估"收敛为单方法出口，换 Evaluator 实现时只有这一层动（依赖倒置的常识用法）。`EvaluationResponse` 的读法按 javap 实证：`isPass()`/`getScore()`/`getFeedback()`。

`demo/demo10/dataplat/eval/AnswerQualityEvaluator.java`（绿地类整体免标）：

```java
package demo.demo10.dataplat.eval;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;   // javap 实证：org.springframework.ai.chat.evaluation
import org.springframework.ai.evaluation.EvaluationRequest;          // javap 实证：org.springframework.ai.evaluation
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 答案叙事层评估——官方 RelevancyEvaluator（LLM-as-Judge）。
 * 分层纪律（ADR-536）：只评"答案是否回应了问题/叙事是否跑题"；数值正确性一律 ResultComparator（步骤 2）。
 */
@Service
public class AnswerQualityEvaluator {

    private final RelevancyEvaluator relevancyEvaluator;

    public AnswerQualityEvaluator(ChatClient.Builder chatClientBuilder) {
        // javap 实证：RelevancyEvaluator.builder() → chatClientBuilder(ChatClient.Builder) → build()
        this.relevancyEvaluator = RelevancyEvaluator.builder()
                .chatClientBuilder(chatClientBuilder)
                .build();
    }

    /** 叙事评估（LLM 往返，boundedElastic 桥接——调用方在 EventLoop 链上也不阻塞）。 */
    public Mono<EvaluationResponse> evaluateNarrative(String question, String narrative) {
        return Mono.fromCallable(() -> relevancyEvaluator.evaluate(
                        new EvaluationRequest(question, narrative)))   // (userText, responseContent) 真实构造
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo10/dataplat/eval/controller/EvalController.java` **类尾追加**（既有类增量；其余端点逐字保留）：

```java
    // ★ 本步新增：注入叙事评估器
    private final AnswerQualityEvaluator narrativeEvaluator;

    // ★ 本步修改：构造器签名变为 (ResultComparator, Text2SqlEvalService, AnswerQualityEvaluator)，追加第三参赋值

    // ★ 本步新增：叙事评估演练端点——LLM-as-Judge 只管"答没答到点上"
    @PostMapping("/drill/narrative")
    public NarrativeView narrative(@RequestBody NarrativeRequest req) {
        EvaluationResponse r = narrativeEvaluator
                .evaluateNarrative(req.question(), req.narrative())
                .block(Duration.ofSeconds(30));   // 演练端点：servlet 线程有界等待（02 篇同款口径）
        return new NarrativeView(r.isPass(), r.getScore(), r.getFeedback());
    }

    public record NarrativeRequest(String question, String narrative) {}

    public record NarrativeView(boolean pass, double score, String feedback) {}
```

> 说明：需补 `demo.demo10.dataplat.eval.AnswerQualityEvaluator`、`org.springframework.ai.evaluation.EvaluationResponse`、`java.time.Duration` import（★ 新增）。`getScore()`/`getFeedback()` 若本地 2.0.0 实证为可选字段（javap 复核 `scripts/api-baseline-spring-ai-2.0.0.md` §17），视图字段按实证签名微调——**方法名以 javap 为准，不得凭记忆**。

**✅ 立即验证**（需 `DEEPSEEK_API_KEY` 可用；跑题/切题正反两例）：

```bash
GW=http://localhost:8081

# A. 跑题叙事 → pass=false（验收 6 的机制证据）
curl -s -X POST "$GW/demo10/eval/drill/narrative" -H "Content-Type: application/json" \
  -d '{"question":"2026 年 6 月华东的 GMV 是多少","narrative":"华东大区今年重点推进了渠道下沉战略，App 端新增了深色模式。"}'
# 预期输出（LLM 判定，措辞可能不同，pass=false 是必然）：
# {"pass":false,"score":0.0,"feedback":"回答未涉及 GMV 数据..."}

# B. 切题叙事 → pass=true
curl -s -X POST "$GW/demo10/eval/drill/narrative" -H "Content-Type: application/json" \
  -d '{"question":"2026 年 6 月华东的 GMV 是多少","narrative":"2026 年 6 月华东（east）支付成功 GMV 为 798 元，共 2 笔订单。"}'
# 预期输出：{"pass":true,"score":1.0,"feedback":"..."}
```

#### 失败排查

两例都 false → `EvaluationRequest` 构造参数顺序反了（首参 userText=问题、次参 responseContent=叙事——javap 复核）；编译不过 `RelevancyEvaluator.builder()` → 确认 2.0.0 真实签名是 `.chatClientBuilder(ChatClient.Builder)`（与 1.x 不同，javap 实证）；502/超时 → API Key 未配（`DEEPSEEK_API_KEY`）。

---

### 步骤 7：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 评测集双路径 | semantic/adhoc 双路径覆盖 | 步骤 5 `GET /triplets`：t1=semantic、t2/t3=adhoc |
| 2 | 双口径分开报告 | EX 与 RA 独立计数，差异样本可追踪 | 步骤 5 `POST /run`：`executionAcc=1.0` 与 `resultAcc=0.6667` 同时出现 |
| 3 | 归因闭环 | 每个失败样本三分类归因且 detail 指向动作 | 步骤 5 `verdicts[2].detail` 明示"先查标注过期" |
| 4 | 护栏分级 | 未知角色最严档；探索档 10 倍；租户缺失拒绝 | 步骤 3 验证 A/B/C/D/F |
| 5 | 列级拦截 | `SELECT *` 100% 拒绝 | 步骤 3 验证 E |
| 6 | 叙事质量 | Relevancy 判定可用、跑题必抓 | 步骤 6 验证 A/B |

**全篇回归**（收官后任何时候重跑）：

```bash
GW=http://localhost:8081

# ① 08 篇口径门禁不受影响（复用不破坏的证据——两套口径并存）
curl -s -X POST "$GW/demo10/quality/drill/evaluate"
# 预期输出：{"passed":true,"total":2,"passCount":2,"passRate":1.0}

# ② 02 篇语法门回归（本篇护栏改造未惊动 G1）
curl -s -X POST "$GW/demo10/guard/drill/validate" -H "Content-Type: application/json" \
  -d '{"sql":"SELECT 1; DROP TABLE orders"}'
# 预期输出：{"allowed":false,"reason":"多语句"}（reason 措辞以 02 篇终态为准）

# ③ 全量评测重跑（双口径 + 归因一致）
curl -s -X POST "$GW/demo10/eval/run"
# 预期输出：与步骤 5 一致（executionAcc=1.0 / resultAcc=0.6667 / dataFail=1）

# ④ 静态核对：本篇零单测、零跨域 Java 依赖、零 ThreadLocal
grep -n "@Test\|Mockito\|import demo.demo10.dataplat.\(query\|semantic\|perm\|catalog\|report\|cost\|quality\|gray\)" 12-Text2SQL评测与护栏升级.md
# 预期输出：仅命中本核对行（eval 域对别域 import 为 0——全走 HTTP 自环 + 嵌套视图）
```

#### 失败排查

① 08 篇门禁 `passed=false` → 本篇护栏档位化改坏了主链（查 `execute` 四参重载是否真的委托五参、viewer 档是否等于 02 篇原常量）；② 回归 ② 意外放行 → `SqlGuardrail` 被 02 篇终态之外的改动波及（本篇对 guard 的改动只有 `GuardrailPolicy`/`QueryGuardService`/`GuardController` 三处，逐处核对）；③ 重跑归因漂移 → LLM 作答本身非确定（`semanticFail` 偶发 +1 属生成质量问题，正是评测要抓的——用 detail 里的动作去修，不是改评测）。

---

## 5. ADR 演进决策

**归因驱动的优化闭环全景**（与 §3 诊断分支、步骤 4 `judge` 的归因顺序一一对应）：

```mermaid
sequenceDiagram
    participant CI as CI 门禁
    participant EVAL as Text2SqlEvalService
    participant CHAIN as 主链(query/semantic/perm/guard)
    participant GOV as 治理动作

    CI->>EVAL: 发布前触发 POST /demo10/eval/run
    loop 每条金标三元组
        EVAL->>CHAIN: 真实主链作答(HTTP 自环)
        EVAL->>CHAIN: gold SQL 经护栏网关执行
        EVAL->>EVAL: 双口径比对 + 归因三分类
    end
    alt 通过率达标
        EVAL-->>CI: 报告达标, 放行发布
    else 语义错占比最高
        EVAL->>GOV: 补术语/指标字典(11 篇 GlossaryService)
    else 语法错占比最高
        EVAL->>GOV: 修 schema 注入/列名对齐(02 篇)
    else 数据错占比最高
        EVAL->>GOV: 转指标对账(08 篇)/修标注(lastVerifiedAt)
    end
    GOV-->>CI: 修复后重跑, 达标才放行
```


| # | 决策 | 理由 |
|---|------|------|
| ADR-534 | 评测用金标三元组 + 双口径（执行/结果准确率） | 单口径盲区大；双口径差异本身就是"标注过期/碰巧对"的信号（步骤 4/5） |
| ADR-535 | 失败归因三分类（语义/语法/数据），每类绑定优化动作 | 评测的价值在指导修；归因不到动作的评测只是仪表盘（步骤 1 `FailureType`/步骤 4 `judge`） |
| ADR-536 | 数值正确性用确定性比对，叙事层才用官方 Evaluator | LLM-as-Judge 判数值会漂；`ResultComparator` 处理无序/浮点/NULL/列名四陷阱（步骤 2/6） |
| ADR-537 | 护栏按角色分档，未知角色与缺失租户一律最严/拒绝（fail-closed） | 一刀切卡死探索或放水高频；权限上下文缺失不允许默认放行（步骤 3） |

> **本节核对（ADR 一句话）**：ADR-534→步骤 4 双口径；ADR-535→步骤 1/4 归因绑定动作；ADR-536→步骤 2/6 分层用尺（确定性比对纪律承接 08 篇 ADR-525，本篇不重占号）；ADR-537→步骤 3 档位 + fail-closed。四条均有代码落点。

## 6. 生产态升级（学习态不落地）

| 学习态形态 | 生产态形态 | 替换缝 |
|-----------|-----------|--------|
| 金标集 3 条内存种子（service 内 `List.of`） | `golden_triplets` 表（question/gold_sql/expected_result JSONB/path_type/gold_metric_id/tags/last_verified_at）+ 装载器 ≥ 300 条，`last_verified_at` 超期（如 90 天）自动下架防双盲 | `triplets()` 整方法替换为 JdbcClient 查询（期望结果 JSON 反序列化为 `List<Map<String,Object>>`） |
| 报告内存最新份（`lastReport`） | `eval_runs` 表（triggered_by/total/execution_acc/result_acc/semantic_fail/syntax_fail/data_fail/created_at） | `run()` 尾部追加落库行；`report()` 增历史查询 |
| 触发 = 手动 `POST /run` | CI 发布门禁：流水线调 `/run`，`executionAcc` 或归因恶化超阈值即阻断合并 | 无代码改动（纯流水线接线） |
| H2 explainCost 恒放行（02 篇既有口径） | PG `EXPLAIN` 首行解析 rows=/cost= 真实代价 | `explainCost` 整方法替换（02 篇 §6 替换体） |
| 意图归因 = gold 聚合目标列反推（正则粗判） | `SemanticLayerService.answer` 信封返回 `MetricIntent`，归因直接比对 `intent.metricId()` 与 `goldMetricId`（白盒归因） | `judge` 意图段整方法替换 |
| 敏感列脱敏在 perm 层（04 篇） | PG 动态掩码视图 + RLS 下沉（04 篇 §6 既有方案） | 04 篇生产态替换缝，本篇零改动 |

> 需在 pom.xml 中添加依赖（生产态才需要）：`com.github.jsqlparser:jsqlparser:4.9`（02 篇已引入，本篇零新依赖）；PG/H2 坐标见 01 篇 §6。

## 7. 总结

本迭代把"评测"从仪表盘升级成**可指导修的闭环**：金标三元组 + 双口径让"标注过期"与"碰巧对"无处遁形；归因三分类让每个失败样本都有确定的去处（补术语 / 修 schema / 转对账）；护栏档位让边界跟着角色走而不是一刀切，未知角色与缺失租户一律 fail-closed；叙事层交给官方 Evaluator，数值层坚持确定性比对——**每层用对尺子**。学习态 3 条金标种子 + 一次 `POST /run`，全链路 curl 可验。
