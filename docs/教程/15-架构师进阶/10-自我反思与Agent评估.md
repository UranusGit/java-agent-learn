# 自我反思与 Agent 评估
> **定位**：讲透 Agent 的自我修正与质量保障——Reflection 模式（输出自评 → 迭代修正）、评估指标体系（准确率 / 延迟 / 成本 / Token 效率 / 工具调用成功率）、轨迹评估（过程指标与 outcome × process 双评组合）、在线监控 + 离线评估闭环、A/B 测试与回归测试、Spring AI Evaluator API。读完这篇，你能让 Agent 像人类一样"检查自己的作业"，并建立系统化的质量度量体系。
>
> **读者画像**：已经能编排多 Agent 工作流，需要让 Agent 输出更可靠、并且能量化 Agent 质量的开发者。
>
> **前置阅读**：[教程 15-架构师进阶/09-Agent工作流编排](09-Agent工作流编排.md)、[00-上下文工程](00-上下文工程.md)。


## 1. 为什么 Agent 需要"反思"

LLM 是**一次性生成**的——它不会自动检查自己的答案对不对。这导致三类典型问题：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph LLM质量问题["LLM 输出的三类质量问题"]
        Q1["幻觉<br/>编造不存在的事实"]
        Q2["不完整<br/>漏掉关键步骤或信息"]
        Q3["格式错<br/>不遵守输出格式要求"]
    end

    Q1 --> S1["反思 → 事实核查"]
    Q2 --> S2["反思 → 完整性检查"]
    Q3 --> S3["反思 → 格式校验"]

    style LLM质量问题 fill:#ffcdd2
    style S1 fill:#c8e6c9
    style S2 fill:#c8e6c9
    style S3 fill:#c8e6c9
```

**反思（Reflection）** 是一种让 Agent 对自己的输出进行自评、发现问题、迭代修正的模式。灵感来自人类的写作过程：**先写初稿，再修改，再校对**。


## 2. Reflection 模式

### 2.1 Reflection 循环

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    TASK["接收任务"] --> GENERATE["生成初稿"]
    GENERATE --> CRITIQUE["自我批评<br/>（找出问题）"]
    CRITIQUE --> REVISE["修正<br/>（基于批评改进）"]
    REVISE --> EVAL{"质量达标？"}
    EVAL -->|"否"| CRITIQUE
    EVAL -->|"是"| OUTPUT["输出最终结果"]

    Note["循环终止条件：<br/>1. 质量评分 ≥ 阈值<br/>2. 达到最大迭代次数<br/>3. 改进幅度递减"]

    style CRITIQUE fill:#fff9c4
    style REVISE fill:#c8e6c9
    style EVAL fill:#ffe0b2
```

### 2.2 三种反思策略

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 反思策略["三种反思策略"]
        R1["Self-Critique<br/>同一个 Agent 自评"]
        R2["Cross-Review<br/>另一个 Agent 评审"]
        R3["Tool-Verified<br/>用工具验证事实"]
    end

    R1 --> P1["成本低<br/>但可能'自己骗自己'"]
    R2 --> P2["更客观<br/>但成本翻倍"]
    R3 --> P3["最可靠<br/>但依赖工具可用性"]

    style 反思策略 fill:#e8f5e9
```

| 策略 | 原理 | 成本 | 可靠性 | 适用场景 |
|------|------|------|--------|---------|
| Self-Critique | 同一个 LLM 批评自己的输出 | 1x | 中 | 代码审查、文本润色 |
| Cross-Review | 另一个 LLM 实例评审 | 2x | 高 | 高质量要求的正式输出 |
| Tool-Verified | 调用工具 / 检索验证事实 | 1x + 工具 | 最高 | 事实性回答、计算 |

### 2.3 Java 代码：Self-Critique 实现

```java
@Service
public class ReflectionAgent {

    private final ChatClient agent;
    private static final int MAX_ITERATIONS = 3;
    private static final double QUALITY_THRESHOLD = 0.85;

    public String generateWithReflection(String task) {
        // 1. 生成初稿
        String draft = agent.prompt()
            .system("你是一个专业写作助手。根据要求生成内容。")
            .user(task)
            .call()
            .content();

        // 2. 反思循环
        for (int i = 0; i < MAX_ITERATIONS; i++) {
            // 2a. 自评
            EvaluationResult eval = selfCritique(task, draft);

            // 2b. 质量达标则终止
            if (eval.score() >= QUALITY_THRESHOLD) {
                return draft;
            }

            // 2c. 基于批评修正
            draft = agent.prompt()
                .system("你是一个专业写作助手。根据评审意见改进内容。")
                .user("""
                    原始任务：%s
                    当前草稿：%s
                    评审意见：%s
                    请改进草稿。
                    """.formatted(task, draft, eval.feedback()))
                .call()
                .content();
        }

        return draft;  // 达到最大迭代，返回最终版本
    }

    private EvaluationResult selfCritique(String task, String draft) {
        String response = agent.prompt()
            .system("""
                你是一个严格的评审员。评估以下内容的质量。
                输出 JSON：
                {"score": 0.0-1.0, "feedback": "具体改进建议"}
                评分维度：准确性、完整性、格式正确性、逻辑连贯性。
                """)
            .user("任务：" + task + "\n待评审内容：" + draft)
            .call()
            .content();
        return parseEvaluation(response);
    }
}
```

### 2.4 何时停止反思

反思循环最怕**无限迭代**——每次改动一点点，永远不会收敛。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 停止条件["三种停止条件"]
        C1["质量达标<br/>score ≥ 阈值"]
        C2["迭代上限<br/>达到 MAX_ITERATIONS"]
        C3["改进递减<br/>连续两轮 score 差 < ε"]
    end

    style 停止条件 fill:#c8e6c9
```

```java
// 改进递减检测
double prevScore = 0;
double improvementDelta = 0.01;  // 最小改进幅度

for (int i = 0; i < MAX_ITERATIONS; i++) {
    EvaluationResult eval = selfCritique(task, draft);
    if (eval.score() >= QUALITY_THRESHOLD) break;
    if (i > 0 && eval.score() - prevScore < improvementDelta) {
        // 改进幅度太小，不值得继续
        break;
    }
    prevScore = eval.score();
    draft = revise(task, draft, eval.feedback());
}
```

> **成本警告**：每轮反思 = 1 次批评 + 1 次修正 = 2 次 LLM 调用。3 轮反思就是 7 次调用（1 初稿 + 3×2）。**只在高质量要求场景使用**。

**两个停止参数的经验区间**（行业常见起点，按自家任务实测校准）：

- `MAX_ITERATIONS` 典型 **2~3**——反思增益通常集中在前 2 轮（第一轮修硬伤、第二轮修一致性与遗漏），之后基本持平或来回摇摆
- `improvementDelta` 经验区间 **0.01~0.05**：过大 → 真实的渐进改进也被判为停滞，提前放弃；过小 → 追逐评分抖动的噪声，烧钱空转
- **成本兜底判据**：一轮反思的期望增益（Δscore × 该任务的质量价值）小于一次反思循环的调用成本（2 次调用 + 延迟）即停


## 3. Agent 评估指标体系

反思是"Agent 自我修正"，评估是"外部度量 Agent 质量"。两者互补。

评估为什么必须**持续做**、不能一次验收？Agent 输出的三重困境决定的：**非确定性**（同一输入不同输出——单次好坏说明不了什么，要统计评估而非单次判断）、**开放式任务无标准答案**（"正确"本身要定义——要多维指标而非二元判断）、**持续漂移**（模型更新/Prompt 修改后质量可能悄悄下降——要持续监控而非一次验收）。评估因此有四个目标，各配触发频率：回归检测（每次变更）、版本对比（A/B 测试时）、质量监控（每日/实时）、成本优化（迁移评估时——更便宜的模型是否足够）。

### 3.1 五大评估维度

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 评估体系["Agent 评估五大维度"]
        E1["准确率<br/>答案正确吗？"]
        E2["延迟<br/>响应有多快？"]
        E3["成本<br/>每次调用多少钱？"]
        E4["Token 效率<br/>每颗 Token 的产出？"]
        E5["工具调用成功率<br/>工具执行成功了吗？"]
    end

    style 评估体系 fill:#e8f5e9
```

### 3.2 指标体系详解

| 维度 | 指标 | 计算方式 | 目标值 |
|------|------|---------|--------|
| **准确率** | 答案正确率 | 正确答案 / 总问题 | > 90% |
| **准确率** | 忠实度 | 有依据的句子 / 总句子 | > 95% |
| **准确率** | 幻觉率 | 编造内容 / 总内容 | < 3% |
| **延迟** | 首字节延迟（TTFT） | 请求到第一个 Token 的时间 | < 500ms |
| **延迟** | 端到端延迟 | 请求到完整响应的时间 | < 5s |
| **成本** | 单次请求成本 | Token 数 × 单价 | 可接受范围 |
| **成本** | 每千次请求成本 | $/1000 requests（按批归一化） | 预算线内（跨模型对比的统一口径） |
| **Token 效率** | 输入/输出比 | 输出 Token / 输入 Token | 越高越好 |
| **工具调用** | 调用成功率 | 成功调用 / 总调用 | > 95% |
| **工具调用** | 参数正确率 | 参数正确 / 总调用 | > 98% |
| **工具调用** | 不必要调用率 | 多余调用 / 总调用 | < 10% |

### 3.3 准确率的评估方法

准确率是最难量化的维度——"正确"本身就很主观。业界有三种方法：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 准确率评估["准确率评估的三种方法"]
        M1["人工标注<br/>最准但最贵"]
        M2["LLM-as-Judge<br/>用另一个 LLM 评判"]
        M3["规则匹配<br/>关键字 / 正则 / 结构化校验"]
    end

    M1 --> Q1["质量最高<br/>不可扩展"]
    M2 --> Q2["可扩展<br/>有偏见风险"]
    M3 --> Q3["最便宜<br/>只适合结构化输出"]

    style 准确率评估 fill:#fff9c4
```

**推荐组合**：LLM-as-Judge 做大规模评估 + 人工抽检做校准 + 规则匹配做格式校验。

规则匹配这一层（含可枚举的质量指标）不需要调 LLM——精确匹配与分类 F1 都是纯计算，是每轮评估里最便宜的第一层：

```java
// EvalResult 为用户自定义记录，例如：
// record EvalResult(String category, String predicted, String expected) {}
@Component
public class AccuracyEvaluator {

    /** 精确匹配率：归一化后逐条比对，答对数 / 总数 */
    public double exactMatch(List<EvalResult> results) {
        long correct = results.stream()
            // normalize：大小写、首尾空白、中英文标点差异都会造成"其实答对却判错"
            .filter(r -> normalize(r.predicted()).equals(normalize(r.expected())))
            .count();
        return (double) correct / results.size();
    }

    /** 分类 F1：按类别算精确率/召回率的调和平均——类别不均衡时比总准确率诚实 */
    public Map<String, Double> f1Score(List<EvalResult> results) {
        Map<String, List<EvalResult>> byCategory = results.stream()
            .collect(Collectors.groupingBy(EvalResult::expected));

        Map<String, Double> f1Scores = new HashMap<>();
        for (Map.Entry<String, List<EvalResult>> entry : byCategory.entrySet()) {
            String category = entry.getKey();
            List<EvalResult> categoryResults = entry.getValue();
            long tp = categoryResults.stream()              // 该类别：判对的
                .filter(r -> r.predicted().equals(r.expected()))
                .count();
            long fp = results.stream()                      // 别的类别被误判成该类别
                .filter(r -> r.predicted().equals(category) && !r.expected().equals(category))
                .count();
            long fn = categoryResults.stream()              // 该类别被漏判成别的
                .filter(r -> !r.predicted().equals(r.expected()))
                .count();
            // 分母 +1（及 F1 的 +0.001）是平滑项：某类别零命中时避免除零，只把分数压到接近 0
            double precision = (double) tp / (tp + fp + 1);
            double recall = (double) tp / (tp + fn + 1);
            double f1 = 2 * precision * recall / (precision + recall + 0.001);
            f1Scores.put(category, f1);
        }
        return f1Scores;
    }

    private String normalize(String s) {
        return s.trim().toLowerCase().replaceAll("[。.!！?？]", "");
    }
}
```


### 3.4 轨迹评估：过程对不对，不只结果对不对

§3.1-§3.3 的指标都是 outcome（结果）指标。Agent 是多步决策系统，一次任务可能调用十几个工具、走二十步；只看结果分，会把两种完全不同的失败混成一种：**假成功**——工具选错了、路径绕远了，但模型靠常识蒙对答案，仪表盘绿灯、换个相似输入就翻车；**假失败**——路径完全正确，却因下游超时/数据缺失中断，修模型没用、该修的是外部依赖。§3.2 的工具调用指标是服务级聚合（一次调用一次计数）；本节把它们落到单条轨迹上，并补上只有轨迹才看得见的路径类指标（步数效率、循环、关键步骤召回、恢复）。

结果评估回答"这次答对没有"，轨迹评估（trajectory evaluation）回答"按这个走法，下次还能答对吗"。业界把这条路线叫 process evaluation / trajectory-level judging——用完整执行轨迹而不是最后一条消息来评 Agent（[Agent-as-a-Judge, arXiv 2410.10934](https://arxiv.org/abs/2410.10934)）。

**双评组合：outcome × process 四象限**。把结果分 O 与过程分 P 都归一到 0～1，四个象限对应四种完全不同的处置：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    T["一次任务"] --> O["结果分 outcome<br/>答案对不对"]
    T --> P["过程分 process<br/>路径对不对"]
    O --> Q{"四象限"}
    P --> Q
    Q -->|"高 O / 高 P"| A["真强：沉淀为 golden trajectory"]
    Q -->|"高 O / 低 P"| B["脆弱成功：扰动复测 + 入回归集"]
    Q -->|"低 O / 高 P"| C["外部瓶颈：先修工具/数据/超时"]
    Q -->|"低 O / 低 P"| D["能力缺失：补工具/改 Prompt/换模型"]
    style A fill:#c8e6c9
    style B fill:#ffcdd2
    style C fill:#fff9c4
```

**高 O / 低 P 是唯一会让仪表盘"看起来很好"的坏象限**——它不报错、不告警，只是下次换个输入就崩。过程分不是主 KPI（它可以被"少走几步"刷高），它是诊断工具：解释"为什么结果好/坏"，以及预测"下次会不会坏"。

**轨迹指标清单**（每个都按"一次任务 × 一条轨迹"计算，再对数据集求平均）：

| 指标 | 定义 | 计算口径 | 低分先查什么 |
|------|------|---------|-------------|
| 工具选择正确率 | 该步选的工具是否在参考路径允许集合内 | 正确工具步数 / 工具调用总步数 | 工具描述、路由、模型选择 |
| 参数正确率 | 入参是否满足 schema + 业务约束 | 参数完全正确的调用数 / 总调用数，可按字段细分 | schema 描述、示例、必填标注 |
| 步数效率 | 实际步数相对最优步数的接近度 | `min(1, 最优步数 / 实际工具步数)`；无标注时用同任务成功轨迹中位数作参考 | 规划能力、是否绕路/重复 |
| 冗余调用率 | 同一工具 + 同一参数（规范化后）重复调用 | 冗余调用数 / 总调用数；**上次已成功**的重发才算冗余，错误后的重试不算 | 状态传递、循环终止条件 |
| 无效循环率 | 连续多步没有产生新信息 | 工具+参数+结果摘要哈希连续重复的步数 / 总步数 | 终止条件、最大轮次 |
| 关键步骤召回率 | 参考路径中"必须发生"的步骤是否出现 | 命中的关键步骤数 / 关键步骤总数（顺序可放宽） | 漏检、跳步、Prompt 漏约束 |
| 恢复成功率 | 工具报错/空结果后是否恢复并完成任务 | 恢复成功的错误事件数 / 可恢复错误事件数 | 错误处理、重试策略 |

**轨迹数据从哪来**：不必新造一套埋点，直接复用 13/14 夹的 span 树——一次任务 = 一条 trace，一次工具调用 = 一个 span，span 的父子关系就是步骤的调用树，span 的 duration 就是单步耗时（机制见 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期](../13-Observation可观测/01-读懂输出：span树与观测生命周期.md)、[教程 14-TraceId全链路追踪/01-读懂族谱：traceId、spanId与span树](../14-TraceId全链路追踪/01-读懂族谱：traceId、spanId与span树.md)，本节只锚不重讲）。导出时只保留"一步一记录"的最小 schema，完整结果留在 trace 后端，避免评测管道再读一遍海量原始载荷：

| 字段 | 含义 | 来源 |
|------|------|------|
| `step` | 步序（按 span 开始时间排序） | trace 内排序后编号 |
| `tool` | 工具名；非工具步（思考/收尾）记 `llm` | span 的 `gen_ai.tool.name` 或自定义标签 |
| `args` | 规范化 + 脱敏后的入参 | span attributes |
| `resultSummary` | 结果摘要（不存全文） | 工具返回值截断/摘要 |
| `latencyMs` | 单步耗时 | span duration |
| `parentSpanId` | 父子关系，用于还原嵌套/并行 | span parent |
| `status` | `ok` / `error` / `empty` | span 状态或业务标记 |

**落地管道：规则 → LLM 裁判 → 人工抽检**。第一层**规则评估**每条轨迹都跑、零 LLM 成本（schema 校验、重复调用检测、循环检测、步数统计、关键步骤是否出现、错误与恢复配对——上表大部分指标都能在这一层算出）；第二层**LLM 裁判**只对规则判不了的步骤出手（"在当前状态下这个工具选择合理吗""这一步是在恢复还是在瞎试"），必须给结构化 rubric（评分项 + 0/1/部分分）而不是开放式作文，过程级裁判的研究脉络见 [Agent-as-a-Judge, arXiv 2410.10934](https://arxiv.org/abs/2410.10934)；第三层**人工抽检**按四象限分层抽样，比较人工与裁判的一致率——一致率下降就重写 rubric 或补标注，别直接信分数。

**Java 骨架：从轨迹记录算三项自动指标**（纯 JDK）：

```java
import java.util.*;

final class TrajectoryScorer {

    /**
     * 一步轨迹：由 trace 的 span 导出，一条工具 span = 一步。
     * 这里只保留算三项指标所需字段；resultSummary/latencyMs/parentSpanId 见上文完整 schema。
     */
    record TrajectoryStep(
        int step,                     // 时间序，从 1 开始
        String tool,                  // 工具名；非工具步记 "llm"
        Map<String, String> args,     // 已规范化 + 脱敏的入参
        String status                 // "ok" / "error" / "empty"
    ) {}

    /** 三项自动可算的过程指标（0~1；冗余率越低越好） */
    record ProcessMetrics(
        double toolSelectionAccuracy,
        double stepEfficiency,
        double redundantCallRate
    ) {}

    /**
     * @param steps         一次任务的完整轨迹（按 step 升序）
     * @param expectedTools 参考路径允许的工具集合（标注或专家轨迹）
     * @param optimalSteps  参考最优工具步数；无标注时取同任务成功轨迹的中位数
     */
    static ProcessMetrics score(List<TrajectoryStep> steps,
                                Set<String> expectedTools,
                                int optimalSteps) {
        // 只统计工具调用步；LLM 思考/收尾步不参与工具指标
        List<TrajectoryStep> calls = steps.stream()
            .filter(s -> !"llm".equals(s.tool()))
            .toList();

        long correct = calls.stream()
            .filter(s -> expectedTools.contains(s.tool()))   // 命中参考工具集合的调用数
            .count();
        // 纯问答任务没有工具调用，直接给 1.0，避免除零把好轨迹判成 0
        double toolAccuracy = calls.isEmpty() ? 1.0 : (double) correct / calls.size();   // 工具选择正确率

        // 步数效率 = 最优 / 实际，上限 1.0；实际少于最优只记 1.0，留给人工复核"是否蒙对"
        double efficiency = calls.isEmpty()
            ? 1.0
            : Math.min(1.0, (double) optimalSteps / calls.size());

        // 冗余 = 工具名 + 规范化参数完全相同，且上一次调用已成功；错误后的重试不算冗余
        Map<String, String> lastStatus = new HashMap<>();
        long redundant = 0;
        for (TrajectoryStep s : calls) {
            // TreeMap 保证参数键序稳定，否则同一组参数换个顺序会被误判为不同调用
            String key = s.tool() + "|" + new TreeMap<>(s.args());
            String prev = lastStatus.put(key, s.status());
            if (prev != null && "ok".equals(prev)) {
                redundant++;
            }
        }
        double redundantRate = calls.isEmpty() ? 0.0 : (double) redundant / calls.size();

        // 三项指标交给上层加权成过程分 P；权重按任务类型定，不要无脑等权平均
        return new ProcessMetrics(toolAccuracy, efficiency, redundantRate);
    }
}
```

**与 RAGAS、RAG 观测的分工**：三层评估各看一段——[教程 16-评估与可观测生态/00-Langfuse与Ragas集成](../16-评估与可观测生态/00-Langfuse与Ragas集成.md) 的 RAGAS（[arXiv 2309.15217](https://arxiv.org/abs/2309.15217)）看**检索与生成质量**（context precision/recall、faithfulness、answer relevancy）；[教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测](../13-Observation可观测/09-Advisor与RAG观测：检索质量可观测.md) 提供**观测数据从哪来**；本节看**决策路径**（选了哪个工具、走了几步、怎么恢复）。RAG Agent 出问题时先分层：context recall 低 → 检索问题；工具选择率低 → Agent 决策问题；两者都高但 outcome 低 → 外部瓶颈或裁判口径问题。

**边界**：单轮问答没有轨迹，不需要本节；过程指标必须与 outcome 成对出现，单独看会被"少走步数"刷高；参考路径（最优步数/关键步骤）需要标注或专家轨迹，冷启动阶段可先用 LLM 裁判 + 人工抽检替代。


## 4. Spring AI Evaluator API

Spring AI 2.0 提供了评估抽象 `Evaluator`（`org.springframework.ai.evaluation`），以及两个内置评估器 `RelevancyEvaluator`、`FactCheckingEvaluator`（包坐标 `org.springframework.ai.chat.evaluation`）。**它们的底层都是 LLM-as-Judge**——基于注入的 `ChatClient.Builder` 构造专门的"评审 Prompt"调用 LLM 打分。自定义评估既可实现 `Evaluator` 接口，也可以直接用普通 `ChatClient` 调用。

**接口与数据规格 · `Evaluator` 体系**（javap 实证：`Evaluator` / `EvaluationRequest` / `EvaluationResponse` 在 spring-ai-commons-2.0.0）。这张表回答"接口长什么样、请求怎么构造、响应里有什么"——后面 §4.1/§4.2 两个内置评估器都长在这副骨架上：

| 类型 | 成员 | 签名 / 语义 |
|------|------|------------|
| `Evaluator`（接口） | `evaluate(EvaluationRequest)` | 返回 `EvaluationResponse`——唯一抽象方法；另有 default `doGetSupportingData(EvaluationRequest)` 提取上下文文本 |
| `EvaluationRequest`（类） | 构造器 ① `(String userText, String responseContent)` | 无检索上下文时用（纯对话评估） |
| | 构造器 ② `(List<Document> dataList, String responseContent)` | 只关心上下文一致性时用 |
| | 构造器 ③ `(String userText, List<Document> dataList, String responseContent)` | **最常用**——问题 + 检索上下文 + Agent 回答，本篇全部示例用它；getter 对应 `getUserText()` / `getDataList()` / `getResponseContent()` |
| `EvaluationResponse`（类） | 构造器 ① `(boolean pass, float score, String feedback, Map<String,Object> metadata)`（全参） | 自定义评估器用它包装结果 |
| | 构造器 ② `(boolean pass, String feedback, Map<String,Object> metadata)`（不含 score） | 只需二值结论时用；**score 固定为 0.0**（源码实证：`this.score = 0`），且字段 final——后续想补分值只能重建对象，不能 set |
| | `isPass()` | `boolean`——是否通过（二值结论） |
| | `getScore()` | `float`——0.0 ~ 1.0 分值；内置评估器返回的分数本质是 LLM 判断的量化 |
| | `getFeedback()` | `String`——不通过时的原因描述，进日志/报告的主字段 |
| | `getMetadata()` | `Map<String,Object>`——透传的附加信息（自定义评估器放证据/中间量，报告侧消费） |

### 4.1 Relevancy Evaluator（相关性评估）

评估回答是否与问题和检索上下文相关：

```java
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;

// 创建相关性评估器：基于 ChatClient.Builder 构建，内部即 LLM-as-Judge
Evaluator relevancyEvaluator = RelevancyEvaluator.builder()
    .chatClientBuilder(chatClientBuilder)   // 注入的 ChatClient.Builder
    .build();

// 评估一条问答（retrievalDocs 为检索到的上下文，类型 List<Document>）
EvaluationResponse result = relevancyEvaluator.evaluate(
    new EvaluationRequest(
        userQuestion,         // 用户问题（String）
        retrievalDocs,        // 检索到的上下文（List<Document>）
        agentAnswer           // Agent 的回答（String）
    )
);

boolean isRelevant = result.isPass();
float score = result.getScore();   // 0.0 - 1.0
String feedback = result.getFeedback();
```

**方法规格 · `RelevancyEvaluator`**（javap 实证：spring-ai-client-chat-2.0.0）——上面 builder 链的完整方法集：

| 成员 | 签名 | 语义 |
|------|------|------|
| `builder()` | 静态方法，无参 | 返回 `RelevancyEvaluator$Builder` |
| `Builder.chatClientBuilder(ChatClient.Builder)` | 必填 | 注入用于 LLM-as-Judge 评审的客户端构建器 |
| `Builder.promptTemplate(PromptTemplate)` | 可选 | 替换内置评审 Prompt 模板（内置模板含 `question`/`context` 变量）——校准 Judge 偏差的抓手 |
| `Builder.build()` | — | 构建评估器；另有直连构造器 `new RelevancyEvaluator(ChatClient.Builder)` 等价于只设 chatClientBuilder |
| `evaluate(EvaluationRequest)` | 继承 `Evaluator` | 返回 `EvaluationResponse` |

### 4.2 FactChecking Evaluator（事实核查）

评估回答是否忠实于检索上下文（检测幻觉）：

```java
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;

// 创建事实核查评估器
Evaluator factChecker = FactCheckingEvaluator.builder(chatClientBuilder).build();

EvaluationResponse factResult = factChecker.evaluate(
    new EvaluationRequest(
        userQuestion,
        retrievalDocs,
        agentAnswer
    )
);

if (!factResult.isPass()) {
    // 检测到幻觉！回答中有检索上下文不支持的内容
    logger.warn("检测到幻觉: {}", factResult.getFeedback());
}
```

**方法规格 · `FactCheckingEvaluator`**（javap 实证：spring-ai-client-chat-2.0.0）——与 `RelevancyEvaluator` 同族但入口不同，注意它的 `builder` 是**带参静态工厂**、构造器是 protected：

| 成员 | 签名 | 语义 |
|------|------|------|
| `builder(ChatClient.Builder)` | 静态工厂（带参） | 唯一推荐入口，返回 `FactCheckingEvaluator$Builder` |
| `Builder.chatClientBuilder(ChatClient.Builder)` | 与工厂参数等价 | 同上，链上可再覆盖 |
| `Builder.evaluationPrompt(String)` | 可选 | 自定义逐句核对用的评估 Prompt（默认为内置 minicheck 风格模板） |
| `Builder.build()` | — | 构建评估器 |
| `forBespokeMinicheck(ChatClient.Builder)` | 静态工厂 | 按定制 minicheck 模板直建（内部走 protected 双参构造器） |
| `evaluate(EvaluationRequest)` | 继承 `Evaluator` | 返回 `EvaluationResponse` |

### 4.3 批量评估管线

```java
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentEvaluationPipeline {

    // TestExample 为用户自定义记录，例如：
    // record TestExample(String id, String question, List<Document> context) {}
    private final Evaluator relevancyEvaluator;
    private final Evaluator factChecker;
    private final ChatClient agent;
    private final List<TestExample> testDataset;

    /**
     * 对整个测试集做批量评估
     */
    public void evaluate() {
        int relevantPass = 0;
        int factualPass = 0;

        for (TestExample example : testDataset) {
            // 运行 Agent
            String answer = agent.prompt()
                .user(example.question())
                .call()
                .content();

            // 评估
            boolean relevant = relevancyEvaluator
                .evaluate(new EvaluationRequest(
                    example.question(), example.context(), answer))
                .isPass();

            boolean factual = factChecker
                .evaluate(new EvaluationRequest(
                    example.question(), example.context(), answer))
                .isPass();

            if (relevant) relevantPass++;
            if (factual) factualPass++;
        }

        log.info("相关性通过率: {}/{}，事实性通过率: {}/{}",
            relevantPass, testDataset.size(), factualPass, testDataset.size());
    }
}
```

| Evaluator 类型 | 包坐标 | 评估什么 | 底层原理 |
|---------------|--------|---------|---------|
| `RelevancyEvaluator` | `org.springframework.ai.chat.evaluation` | 回答是否切题 | LLM-as-Judge 判断 Q-A-Ctx 三者关系 |
| `FactCheckingEvaluator` | `org.springframework.ai.chat.evaluation` | 回答是否忠于上下文 | LLM 逐句核对答案与上下文 |
| `Evaluator` 接口 | `org.springframework.ai.evaluation` | 自定义维度 | 实现 `evaluate(EvaluationRequest)` |


## 5. 在线监控 + 离线评估闭环

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 在线监控["在线监控（生产环境）"]
        O1["实时指标采集<br/>延迟 / Token / 错误率"]
        O2["用户反馈<br/>点赞 / 点踩 / 修正"]
        O3["异常检测<br/>幻觉 / 超时 / 工具失败"]
    end

    subgraph 离线评估["离线评估（开发环境）"]
        F1["测试数据集<br/>标准 Q&A 对"]
        F2["批量运行 Agent"]
        F3["Evaluator 打分"]
        F4["生成评估报告"]
    end

    在线监控 -.->|"用户反馈 / bad case<br/>补充进测试集"| 离线评估
    离线评估 -.->|"通过后<br/>部署新版本"| 在线监控

    style 在线监控 fill:#e3f2fd
    style 离线评估 fill:#fff9c4
```

### 5.1 在线监控实现

```java
import io.micrometer.core.instrument.MeterRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Aspect
@Component
public class AgentMonitoringAspect {

    private final MeterRegistry metrics;
    private final FeedbackStore feedbackStore;

    @Around("@annotation(AgentEndpoint)")
    public Object monitor(ProceedingJoinPoint pjp) throws Throwable {
        long start = System.nanoTime();
        String requestId = UUID.randomUUID().toString();
        String endpoint = pjp.getSignature().toShortString();

        try {
            Object result = pjp.proceed();
            long durationMs = (System.nanoTime() - start) / 1_000_000;

            metrics.timer("agent.request", "endpoint", endpoint)
                   .record(durationMs, TimeUnit.MILLISECONDS);

            return result;
        } catch (Exception e) {
            metrics.counter("agent.error", "type", e.getClass().getSimpleName())
                   .increment();
            throw e;
        }
    }

    /**
     * 用户反馈接口
     */
    public void recordFeedback(String requestId, boolean positive, String comment) {
        feedbackStore.save(requestId, positive, comment);
        if (!positive) {
            // 负反馈加入 bad case 池，供离线评估使用
            badCaseCollector.add(requestId);
        }
    }
}
```

**方法规格 · `MeterRegistry` 在线监控两件套**（javap 实证：micrometer-core-1.17.0，`io.micrometer.core.instrument.MeterRegistry`）——上面 AOP 切面记延迟与错误用的方法：

| 调用链 | 签名 | 语义 |
|--------|------|------|
| `timer(String name, String... tags)` | 返回 `Timer` | 按名字 + 标签键值对取（或建）计时器；`timer("agent.request", "endpoint", endpoint)` 即 2 个 tag |
| `Timer.record(long, TimeUnit)` | void（另有 `record(Duration)` / `record(Runnable)` 重载） | 记一次耗时样本，产出 P99/均值等分布统计 |
| `counter(String name, String... tags)` | 返回 `Counter` | 按名字 + 标签取（或建）计数器 |
| `Counter.increment()` | void（另有 `increment(double)`） | 计数 +1 |

> 监控大盘 / 告警规则 / 指标基准的完整正本见 [教程 15-架构师进阶/15-数据飞轮与持续改进 §4]。本节只给两条**最低告警判据**：
>
> - **负反馈率连续 3 日走高** → 回查近期的 Prompt / 模型变更（连续 3 日是排除单日流量波动的最小窗口；Agent 质量突降几乎总能追溯到最近一次变更）
> - **错误率 P99 超 2% 告警**（按小时窗口统计——对话类 Agent 单次失败可由用户重试挽回，2% 是用户可感知劣化的常见起点，超过即非个案）

### 5.2 离线评估报告

```java
public class EvaluationReport {
    private int totalExamples;
    private int relevantCount;
    private int factualCount;
    private double avgLatencyMs;
    private double avgTokenCost;

    public void printSummary() {
        System.out.printf("""
            === Agent 评估报告 ===
            总样本数: %d
            相关性通过率: %.1f%%
            事实性通过率: %.1f%%
            平均延迟: %.0fms
            平均成本: $%.4f/请求
            """,
            totalExamples,
            100.0 * relevantCount / totalExamples,
            100.0 * factualCount / totalExamples,
            avgLatencyMs,
            avgTokenCost
        );
    }
}
```


## 6. A/B 测试与回归测试

### 6.1 A/B 测试架构

当你改了 Prompt、换了模型、加了反思机制，怎么知道是"变好了"还是"变差了"？

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    TRAFFIC["用户流量"] --> SPLIT{"分流"}
    SPLIT -->|"90%"| A["版本 A（当前版本）"]
    SPLIT -->|"10%"| B["版本 B（实验版本）"]

    A --> MA["指标采集 A"]
    B --> MB["指标采集 B"]

    MA --> COMPARE["统计对比"]
    MB --> COMPARE

    COMPARE --> DECIDE{"B 显著优于 A？"}
    DECIDE -->|"是"| ROLLOUT["全量上线 B"]
    DECIDE -->|"否"| ROLLBACK["回滚到 A"]

    style SPLIT fill:#fff9c4
    style COMPARE fill:#e8f5e9
```

```java
@Service
public class AbTestRouter {

    private static final double EXPERIMENT_RATIO = 0.1;

    public String route(String userId, String question) {
        // 基于 userId 的确定性分流（同一用户始终进同一组）
        int hash = Math.abs(userId.hashCode());
        boolean isExperiment = (hash % 100) < (EXPERIMENT_RATIO * 100);

        if (isExperiment) {
            metrics.increment("ab.experiment.requests");
            return agentV2.answer(question);  // 新版本（如加了反思）
        } else {
            metrics.increment("ab.control.requests");
            return agentV1.answer(question);  // 当前版本
        }
    }
}
```

### 6.2 回归测试

每次改 Prompt 或升级模型后，跑一遍固定的测试集，确保质量没有退化。

```java
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;   // ⚠ 需引入依赖 org.springframework.boot:spring-boot-starter-test（本地未下载，未 javap 实证；以引入依赖后 javap 输出为准）

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

// TestExample 为用户自定义记录，例如：
// record TestExample(String question, List<Document> context, String expectedKeyword) {}
@SpringBootTest
class AgentRegressionTest {

    private final ChatClient agent;
    private final Evaluator relevancyEvaluator;

    @Autowired
    AgentRegressionTest(ChatClient.Builder chatClientBuilder) {
        this.agent = chatClientBuilder.build();
        this.relevancyEvaluator = RelevancyEvaluator.builder()
            .chatClientBuilder(chatClientBuilder)
            .build();
    }

    @ParameterizedTest
    @MethodSource("testDataset")
    void testAgentQuality(TestExample example) {
        String answer = agent.prompt().user(example.question()).call().content();

        // 结构化校验
        assertTrue(answer.contains(example.expectedKeyword()),
            "回答应包含关键词: " + example.expectedKeyword());

        // LLM-as-Judge 校验
        EvaluationResponse eval = relevancyEvaluator.evaluate(
            new EvaluationRequest(example.question(), example.context(), answer));
        assertTrue(eval.isPass(), "回答相关性不达标: " + eval.getFeedback());
    }

    static Stream<TestExample> testDataset() {
        return loadFromCsv("src/test/resources/agent-test-dataset.csv").stream();
    }
}
```

### 6.3 测试集管理

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 测试集来源["测试集的四大来源"]
        T1["人工编写<br/>核心场景覆盖"]
        T2["线上 bad case<br/>用户负反馈"]
        T3["边界用例<br/>极端输入 / 对抗样本"]
        T4["历史回归<br/>已修复的 bug"]
    end

    Note["测试集随时间增长<br/>是 Agent 质量的'保险库'<br/>必须版本化管理"]

    style 测试集来源 fill:#e8f5e9
```


## 7. 评测集资产治理

前面六章讲的是"怎么评"——指标、Evaluator、闭环、A/B。但有一个资产被默认存在却从未被正式管理：**评测集本身**。回归门禁（§6）的牙齿来自评测集的质量，而评测集会腐烂：badcase 散落在工单系统里没人入集、生产分布漂移后评测集还在测三个月前的用户、金标准标注互相矛盾没人仲裁。评测集是 Agent 质量的"保险库"，保险库本身也需要治理——这就是评测集资产管理（Evaluation Set Governance）要解决的问题。

### 7.1 版本化：评测集是代码，不是附件

评测集必须像代码一样版本化管理——进 Git、有版本号、有变更记录、随发布一起评审。三个理由：

1. **回归结果可比**：v3 数据集上的 92% 和 v4 数据集上的 92% 不可比。没有版本号的评测集，回归门禁的阈值就是摆设——你永远说不清"这次没过"是因为代码退步还是数据集变了
2. **变更可审计**：谁在什么时候为什么把 30 条样本删掉了？评测集被悄悄"瘦身"来让门禁通过，是真实发生过的作弊（反模式 §8 的近亲）
3. **回滚可能**：新版本评测集发现有问题（标注错误、分布偏了），能一键回到上个版本重跑历史对比

```yaml
# 概念代码：评测集清单文件（随代码进 Git）
dataset:
  name: customer-support-agent-eval
  version: 4.2.0            # 语义化版本：大版本=分布重构，小版本=增样本，补丁=修标注
  size: 487
  distribution:
    intent_query_order: 0.34   # 分布快照：门禁时可断言"新版本分布未大幅偏移"
    intent_complaint: 0.18
    intent_chitchat: 0.12
    ...
  changelog:
    - version: 4.2.0
      date: 2026-08-20
      change: "从生产 badcase 入集 23 条（工单 #4411-#4489）"
      approved_by: eval-governance-review
```

### 7.2 badcase 入集：让每个线上问题只发生一次

数据飞轮（[教程 15-架构师进阶/15-数据飞轮与持续改进]）里最关键的一环是"生产 badcase → 修复 → **入集**"。badcase 不入集，等于允许同一个 bug 反复上线。入集要做成带闸门的流程而不是口头约定：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    BC["线上 badcase<br/>（负反馈/人工发现）"] --> TRI{"triage 分诊"}
    TRI -->|"模型能力问题"| IN["构造最小复现样本<br/>+ ground truth 标注"]
    TRI -->|"Prompt 注入/攻击"| SEC["转入红队用例库<br/>（见教程 12-Agent安全深度/04-红队与对抗测试方法论）"]
    TRI -->|"产品需求非缺陷"| SKIP["不入集，归档说明"]
    IN --> GATE{"入集评审门禁"}
    GATE -->|"查重：是否已覆盖<br/>（语义去重）"| DUP["合并到已有样本"]
    GATE -->|"通过"| FIX["先修后入：修复本条<br/>并跑全量回归"]
    FIX --> MERGE["合入下一版本评测集<br/>+ changelog 记录"]
    MERGE --> REG["回归门禁永久包含此条<br/>（只增不减原则）"]
```

两条铁律：**只增不减**（已入集样本不允许删除，标注错误走"修正"而非"删除"，保留修正记录）；**先修后入**（入集评审时该 badcase 的修复必须已经完成并验证，防止"入集"变成"记账了但没人修"）。语义去重用 Embedding 相似度初筛 + 人工终审，避免评测集被同类样本膨胀拖慢回归。

### 7.3 漂移监控：评测集与生产分布的对照

评测集最大的隐性风险是**静默过期**：它还"全绿"，但已经不测真实用户了。对策是把"生产分布 vs 评测集分布"的对照做成例行监控：

| 监控项 | 做法 | 告警阈值示例 |
|--------|------|-------------|
| 意图分布漂移 | 生产意图分类占比 vs 评测集 `distribution` 快照逐项对比 | 任一意图偏差 > 10 个百分点 |
| 新意图出现 | 生产聚类发现评测集没有的意图簇 | 新簇占比 > 3% 即触发补样本 |
| 语言/渠道/租户维度 | 同上，按业务切片 | 片段占比偏差 > 15% |
| 轮询周期 | 双周例行重跑对照 | 漂移连续两个周期超标 → 升级大版本 |

漂移超标不是坏事，是评测集进化的发令枪：按新分布**重采样补样本**（不是全量重写——历史样本仍在回归集里），发布评测集新大版本，并同步复核回归门禁阈值。

### 7.4 标注治理：ground truth 自身的质量

金标准（ground truth）是评估的锚，锚本身会松。三个最低限度的治理动作：

1. **双人标注 + 一致性度量**：核心样本两人独立标注，用一致率（或 Cohen's Kappa）度量；一致率低于阈值（如 85%）说明标注规范本身有歧义，先修规范再继续标
2. **争议仲裁**：不一致样本进第三方仲裁，仲裁结论回写标注规范（每条争议都是规范漏洞）
3. **LLM 预标 + 人工复核**：增量标注用 LLM 预标提高效率，但复核人不能看到 LLM 的标注结果（避免锚定偏见），且抽样复检预标准确率

这三条是治理要求的"最低限度"——把双人标注、仲裁、预标复检建成可持续运转的运营体系（角色分层、标注指南工程、抽检的抽样方法论、一致率劣化后的归因处置），见 [教程 16-评估与可观测生态/04-标注平台与人工质检运营]。

### 7.5 把治理挂进回归门禁

评测集治理的落点仍是 §6 的回归门禁：CI 里跑的评测必须绑定**评测集版本号**，报告输出形如「agent@v2.3.1 × dataset@4.2.0 → 通过」。评测集大版本升级时，门禁阈值必须重新校准（历史通过率不可跨大版本比较）——这一条写进团队的开发规范，比任何工具都有效。


## 8. 评估的反模式

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 反模式["评估的五大反模式"]
        A1["只看准确率<br/>忽略延迟和成本"]
        A2["测试集过小<br/>不足以代表生产分布"]
        A3["无 ground truth<br/>无法客观判断对错"]
        A4["只离线不在线<br/>测试集与真实分布漂移"]
        A5["LLM-Judge 未校准<br/>Judge 本身有偏见"]
    end

    style 反模式 fill:#ffcdd2
```

| 反模式 | 后果 | 正确做法 |
|--------|------|---------|
| 只看准确率 | 上线后发现太慢太贵 | 多维度综合评估 |
| 测试集过小 | 过拟合少量样本 | 至少 200+ 条 |
| 无 ground truth | 评估本身不可靠 | 人工标注基准 |
| 只离线 | 生产漂移无法发现 | 在线 + 离线闭环 |
| Judge 未校准 | LLM 评估有系统性偏差 | 人工抽检 + 交叉验证 |


## 9. 适用场景与不适用场景

### ✅ 适用场景

- 高质量要求场景（医疗、法律、金融）
- 生产级 Agent 系统（需要持续质量保障）
- 频繁迭代的 Agent（Prompt / 模型经常变）
- 需要量化 Agent 质量的团队

### ❌ 不适用场景

- 原型阶段（先跑通再说）
- 创意生成场景（反思可能抑制创造力）
- 极低延迟场景（反思增加数秒延迟）
- 成本极敏感场景（反思翻倍 LLM 调用）


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **Reflection 模式** | 生成 → 自评 → 修正 → 评估的迭代循环 |
| **三种反思策略** | Self-Critique / Cross-Review / Tool-Verified |
| **停止条件** | 质量达标 / 迭代上限 / 改进递减 |
| **评估五维度** | 准确率 / 延迟 / 成本 / Token 效率 / 工具成功率 |
| **Spring AI Evaluator** | RelevancyEvaluator + FactCheckingEvaluator |
| **在线+离线闭环** | 在线监控采集 bad case → 离线评估验证修复 |
| **A/B 测试** | 确定性分流 + 统计显著性检验 |
| **回归测试** | 固定测试集 + CI 集成 |
| **评测集资产治理** | 版本化 + badcase 入集闸门 + 漂移监控 + 标注治理 |

### 合上书自测

1. `EvaluationRequest` 的三参构造器参数顺序是什么？`EvaluationResponse.getScore()` 的返回类型是 `float` 还是 `Float`——这决定了自定义评估器包装结果时怎么传值？
2. 三种反思策略（Self-Critique / Cross-Review / Tool-Verified）的成本倍数与可靠性排序是什么？"改进递减"停止条件解决的是哪两种条件都拦不住的什么问题？
3. `RelevancyEvaluator$Builder` 与 `FactCheckingEvaluator$Builder` 各自的可选方法是什么？想自定义 Judge 的评审 Prompt，两个类分别调哪个方法？
4. 评测集为什么必须进 Git 版本化？没有版本号时，回归门禁的阈值会遭遇什么"说不清"？
5. badcase 入集的两条铁律（只增不减 / 先修后入）各防的是哪种真实作弊或失效场景？
6. 轨迹指标里哪些能纯规则算、哪些必须请 LLM 裁判？为什么"高 O / 低 P"比"低 O / 低 P"更危险？

**下一篇**：[教程 15-架构师进阶/11-Agent性能优化](11-Agent性能优化.md) — 批量推理、并行工具调用、流式 + 缓存、虚拟线程。


> **前置回顾**：[教程 15-架构师进阶/09-Agent工作流编排](09-Agent工作流编排.md)讲了 IterativeRefinementWorkflow——本章的 Reflection 模式是其理论支撑。
> **RAG 评估**：检索召回率和答案忠实度的评估，详见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG](04-高级RAG与AgenticRAG.md) 第 7 节。
> **上下文影响**：Token 效率与上下文工程紧密相关，详见 [00-上下文工程](00-上下文工程.md)。
