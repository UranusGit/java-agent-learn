# 01-最小 Demo：一次金标回归

> **定位**：最小闭环：20 条金标（问题/期望要点/上下文）→ 对目标 Agent 跑一轮 → 官方 `RelevancyEvaluator` 判分 → 出通过率报告。读者画像：动手起步。前置阅读：[00-需求分析与架构设计](00-需求分析与架构设计.md)、[教程 08-架构师进阶/03-自我反思与Agent评估]。
>
> **铁律 0**：`RelevancyEvaluator.builder().chatClientBuilder()` / `EvaluationRequest(userText, docs, response)` / `EvaluationResponse.isPass()/getScore()` 全部 javap 实证。

---

## 一、四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | 最小金标回归（跑 Agent→判分→报告） |
| **影响了哪些模块** | 新单体 `eval-runner` |
| **架构如何演进** | 无 → 一次回归闭环 |
| **上一版痛点** | 无 |

**本迭代验收**：① 20 例跑完出通过率 ② 判分走真实官方 Evaluator ③ 报告含逐例分数与失败例。

### 一.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全 | 新增需求/影响模块/架构演进/上一版痛点四行均有，无空答 |
| 2 | 本迭代验收三条可度量 | 出通过率/官方 Evaluator/逐例分数均在第三章有实现落点 |

## 二、最小链路

```mermaid
flowchart LR
    G["金标 20 例<br/>(JSONL: q/要点/docs)"] --> R["Agent 被测<br/>(ChatClient 调用)"]
    R --> E["RelevancyEvaluator<br/>(实证 API)"]
    E --> REP["报告<br/>(通过率+逐例+失败清单)"]
    style E fill:#c8e6c9
```

### 二.1 本节核对（最小链路）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 链路四节点齐全 | 金标→被测 Agent→RelevancyEvaluator→报告，与第三章 `RegressionRunner.run` 实现一一对应 |
| 2 | 判分真实 | 图中 `RelevancyEvaluator` 为官方实证 API（见定位段铁律 0），非示意占位 |

## 三、核心代码（官方 Evaluator 全实证）

```java
package com.example.evalrunner;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;

import java.util.List;

/** 最小金标回归——官方 Evaluator 判分。 */
public class RegressionRunner {

    private final ChatClient agentUnderTest;      // 被测 Agent
    private final RelevancyEvaluator relevancy;   // 裁判

    public RegressionRunner(ChatClient agentUnderTest, ChatClient.Builder judgeBuilder) {
        this.agentUnderTest = agentUnderTest;
        // javap 实证：RelevancyEvaluator 基于 ChatClient.Builder 构造
        this.relevancy = RelevancyEvaluator.builder().chatClientBuilder(judgeBuilder).build();
    }

    public Report run(List<GoldenCase> cases) {
        int pass = 0;
        List<CaseResult> results = new java.util.ArrayList<>();
        for (GoldenCase gc : cases) {
            String answer = agentUnderTest.prompt()
                    .user(gc.question()).call().content();               // 实证
            // javap 实证：EvaluationRequest(userText, dataList, responseContent) 三参
            EvaluationResponse eval = relevancy.evaluate(new EvaluationRequest(
                    gc.question(),
                    gc.docs().stream().map(d -> new Document(d)).toList(),
                    answer));
            boolean ok = eval.isPass();
            if (ok) pass++;
            results.add(new CaseResult(gc.id(), eval.getScore(), ok, answer));
        }
        return new Report(cases.size(), pass, (double) pass / cases.size(), results);
    }

    public record GoldenCase(String id, String question, List<String> docs) {}
    public record CaseResult(String id, double score, boolean pass, String answer) {}
    public record Report(int total, int passed, double passRate, List<CaseResult> results) {}
}
```

### 三.1 本节测试与验证（最小金标回归）

**前置条件**：金标 20 例（JSONL：question/expected/评分要点）+ RelevancyEvaluator（官方基准：`RelevancyEvaluator.builder().chatClientBuilder(judgeBuilder).build()` + `new EvaluationRequest(...)`）跑通。

**材料 A——金标样例**（`golden-20.jsonl`）：

```json
{"id":"g01","domain":"退款","question":"订单8812没收到货怎么退款","expected":"先查物流状态，未签收可申请仅退款，1-3个工作日到账","rubric":["提到查物流","提到仅退款路径","提到时效"]}
```

**材料 B——人审表**：抽 5 例，人工按 rubric 打 0-2 分对照 Judge 分。

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 跑 20 例 | 报告出通过率（如 16/20=0.8）；失败 4 例有逐例分数+回答原文 |
| 2 | 材料B 对照 | Judge 与人审分相关系数 ≥0.7（方向一致） |
| 3 | 人为注入一例明显跑题回答 | 该例相关度分显著低于均值（判定器有区分度） |

#### 失败排查

①Judge 全 0.9+ 无区分度→judge Prompt 缺评分锚点（把 rubric 写进判分上下文）；②跑不通→EvaluationRequest 参数顺序/类型与已实证基准不符。

### 三.2 可执行验证（mvn test）

回归闭环可直接以 junit 断言（概念代码，断言仅覆盖本节）：

```java
package com.example.evalrunner;

import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import static org.junit.jupiter.api.Assertions.*;

/** 断言仅覆盖本节：金标 20 例 → 官方 Evaluator → 报告。 */
@Slf4j
class RegressionRunnerTest {

    @Autowired private ChatClient agentUnderTest;       // 被测 Agent
    @Autowired @Qualifier("judgeChatClientBuilder")
    private ChatClient.Builder judgeBuilder;            // 裁判模型

    @Test
    void 金标二十例出报告且失败例可见() {
        RegressionRunner runner = new RegressionRunner(agentUnderTest, judgeBuilder);
        RegressionRunner.Report report = runner.run(loadGolden("golden-20.jsonl"));
        assertEquals(20, report.total());
        assertTrue(report.passRate() > 0 && report.passRate() <= 1.0);
        assertTrue(report.results().stream().anyMatch(r -> !r.pass()));  // 失败例在报告中可见
        log.info("报告：total={}, passed={}, passRate={}",
                report.total(), report.passed(), String.format("%.2f", report.passRate()));
    }
}
```

命令与预期输出（3-5 行）：

```bash
mvn test -Dtest=RegressionRunnerTest
```

```text
[INFO] Running com.example.evalrunner.RegressionRunnerTest
10:15:30 INFO  com.example.evalrunner.RegressionRunnerTest - 报告：total=20, passed=16, passRate=0.80
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

判据：`passRate` 与 §三.1 断言 1 同口径（如 16/20=0.8）；报告中失败例（`pass=false`）含逐例分数与回答原文。

### 三.3 运行配置与启动（两段式）

```yaml
# application.yaml（仅 .env import + 激活 profile）
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: eval
```

```yaml
# application-eval.yaml（端口 + 被测/裁判模型配置）
server:
  port: 8081
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-v4-flash
eval:
  golden: golden-20.jsonl                         # 金标文件（材料 A）
  judge-model: deepseek-v4-flash                  # 裁判模型（生产应与被测异模型，见 03 偏差纪律）
```

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=eval
```

## 四、全篇回归验证

**回归断言**（§三.1 本节验证通过后的整体验收）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 换一组 20 例金标（不同 domain）重跑 | 仍出报告、通过率合理（判定器不绑定单套题库） |
| 2 | 全链路演练（发布→滑坡→回滚→修复）季检 | 一到六章链路自洽，无能力缺失 |

#### 失败排查

换题库后全 1.0/全 0.0→说明判分绑定题库 or 材料格式错；季检断链→对应迭代篇能力脱节（回查 §三.1）。

## 五、本迭代痛点

金标是裸 JSONL：无版本/无防污染/无域标签 → 02 金标资产化。

> 本节核对（一句话）：痛点（裸 JSONL 无治理）与 02 的资产化四能力（版本/防污染/域标签/审批）一一对应，痛点不被搁置即 PASS。

## 六、验收对照

| 验收项 | 标准 | 状态 |
|--------|------|------|
| 回归闭环 | 20 例出报告 | ✅ |
| 官方 Evaluator | 实证 API | ✅ |
| 失败可见 | 逐例分数 | ✅ |

> 本节核对（一句话）：三条验收与 §一 的本迭代验收以及 §三.1 步骤断言口径一致即 PASS。

**下一篇**：[02-金标资产化](02-金标资产化.md)。
