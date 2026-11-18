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

先看在线监控侧——生产环境的三路信号采集：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    O1["实时指标采集<br/>延迟 / Token / 错误率"]
    O2["用户反馈<br/>点赞 / 点踩 / 修正"]
    O3["异常检测<br/>幻觉 / 超时 / 工具失败"]
```

再看离线评估侧——开发环境的固定流水线：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    F1["测试数据集<br/>标准 Q&A 对"] --> F2["批量运行 Agent"] --> F3["Evaluator 打分"] --> F4["生成评估报告"]
```

两侧靠两条虚线接成闭环：在线的"用户反馈 / bad case"**补充进**离线测试集（喂料），离线评估"通过后部署新版本"**回到**在线被检验（收口）——在线发现问题、离线消化问题，与 15 夹数据飞轮同构。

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
2. **变更可审计**：谁在什么时候为什么把 30 条样本删掉了？评测集被悄悄"瘦身"来让门禁通过，是真实发生过的作弊（反模式 §9 的近亲）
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


## 8. 企业级应用场景

> **本节做什么**：§1-§8 把"为什么反思"（§1）、Reflection 循环与三种策略（§2）、评估指标体系与轨迹评估（§3）、内置 Evaluator API（§4）、在线监控 + 离线闭环（§5）、A/B 与回归测试（§6）、评测集治理（§7）、评估反模式（§8）讲完之后，本节把它们装进真实企业的**质量运营现场**：每一类现场"要评的是什么、不评估会翻什么车、本篇哪个机制接住"，并用同一个 demo 工程把客服质检、理财合规审计、作文反思循环、运维轨迹评估、营销 A/B、回归门禁各跑一遍。**与相邻篇的分工**：[教程 15-架构师进阶/16-响应式错误处理](16-响应式错误处理.md) 的场景节管"出错之后怎么接住"，本节管"结果好不好的判断标准"；[教程 15-架构师进阶/15-数据飞轮与持续改进](15-数据飞轮与持续改进.md) 的场景节管"评估结果怎么回流成下一轮改进"，本节只负责把分数算出来、把结论落成决策；[教程 16-评估与可观测生态/01-LLM-as-Judge 偏差] 深挖裁判本身的偏差来源，本节把裁判当成一个可替换的接缝用起来。**模型位声明**：六个场景的"裁判"全部由 `FakeChatModel` 桩顶替（只覆写 `call(Prompt)` 唯一 abstract 方法，javap 实证），**零真实 LLM 调用、零编造模型回复**——内置 `RelevancyEvaluator` / `FactCheckingEvaluator` 是**真实执行**的 Spring AI 类，桩只负责回答它们发出的评审提问。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么判断反复发生 | 卡点：没有评估体系的代价 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 电商·客服质检 | 每天十万条客服话术要判"切不切题、守不守规范" | 全靠人工抽检 1%，漏检的投诉直接变成退款 | 内置 RelevancyEvaluator + 规则清单双闸（场景一） |
| 金融·理财答复合规 | 每句收益口径、到账时效都要对得上产品文档 | 说错一句到账时效就是误导销售；漏一句风险提示就是合规事故 | FactCheckingEvaluator 事实验证 + 合规必须项清单（场景二） |
| 教育·作文批改 | 初稿→评审→改稿→复审，学生等不起无限轮次 | 不合格也停（不负责）与改不完也不停（烧钱）同时存在 | Reflection 循环 + 三个停止条件（场景三） |
| 运维·故障诊断 | 客服机器人/诊断 Agent 答对了，但路径靠运气 | 结果对掩盖了过程错，换个故障就再也复现不出来 | 轨迹四象限评估（场景四） |
| 营销·文案实验 | A/B 两版文案，谁上线的判断每天都在做 | 分流不粘性→数据噪音；显著不判→凭直觉上线 | 哈希分桶粘性分流 + 双比例 z 检验（场景五） |
| 平台·模型升级门禁 | 每周有新模型/新 Prompt 要上，能不能放行 | 评测集不版本化→门禁本身就是一次掷骰子 | 回归门禁三红线 + badcase 入集（场景六） |
| 医疗·病历摘要 | 摘要是否忠实于原文，错一处就是医疗风险 | 只看"读起来顺不顺"，忠实没测 | FactChecking 思路：claim 逐条对 document（场景二同构） |
| 保险·理赔话术 | 拒赔理由要逐条对条款 | 话术合规抽检覆盖率不足 | 规则清单 ChecklistEvaluator + 人工复核队列（场景一同构） |
| 招聘·AI 初筛 | 简历筛选是否切题、是否踩歧视词 | 没有金标集，"感觉变好了"无法证明 | 评测集版本化 + 回归门禁（场景六） |
| 政务·问答热线 | 政策口径必须与文件一字不差 | 幻觉政策条款=舆情事故 | 事实验证优先于流畅度（场景二） |
| 软件·代码助手 | 补全与解释的正确性 | 单元测试通过≠回答可信 | 双层评估：单测管结果、LLM 裁判管解释（§3 指标体系） |
| 全行业·裁判稳定性 | 同一回答两次评审给出不同结论 | 裁判本身没有校准，报表数字不可读 | 桩化/固定参数 + 置信度校准（§3.3、§4） |
| 全行业·线上监控 | 上线后效果突然掉了没人知道 | 只有离线评测，没有在线口径 | 在线指标 + 离线评测双轨（§5） |
| 全行业·反模式自检 | 一上来就上 LLM 裁判、没有金标 | 裁判自己就是黑盒，越评越糊涂 | 评估反模式清单（§9） |
| 全行业·评测成本 | 每条回答都跑三裁判，成本顶不住 | 没有采样策略与分级评估 | 分级评估：便宜规则先筛，贵的裁判只看边界样本（场景一/二同构） |

### 8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：**一个裁判桩 + 两个内置评估器 + 一个自研规则评估器 + 一个轨迹评分器 + 六条各自独立的评估链**。分工立场一句话说清：**评估链路是真实的、可逐字复现的**——`RelevancyEvaluator` 与 `FactCheckingEvaluator` 是 Spring AI 2.0.0 的真实类（javap 与 sources 双实证），桩只负责按固定规则回答它们发出的评审提问；规则清单、轨迹评分、哈希分桶、z 检验、门禁判定全部是纯 JVM 确定性计算。**零真实 LLM 调用、零编造模型回复**——这本身就是评估架构的一条企业级经验：**裁判必须先能被替换**，否则你无法判断"效果变差"是模型变了还是裁判变了。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test150`、启动类 `ApplicationTest150`、路由前缀 `/test150/**`、profile 名与配置文件名 `application-test150.yaml` 逐字一致；工程号本身可以换（本篇 = **test150**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 63043` 后，执行 `export PORT=63043`，下文 curl 统一用 `http://localhost:$PORT/...`（63043 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。六个场景全部可重复调用：同进程内复跑、跨进程冷启动输出逐字一致（最终代码状态两次冷启动——63139/63159——18 条输出逐字节比对一致）。

骨架目录树（六个场景共用这一个工程）：

```text
test150/
├── pom.xml                                        # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + spring-ai-model + spring-ai-client-chat
└── src/main/
    ├── java/test/test150/
    │   ├── ApplicationTest150.java                # 启动类:挂 profile test150(下面给出全文)
    │   ├── StartupSelfCheck.java                  # 启动自检 Runner:三行"自报家门"(下面给出全文)
    │   ├── stub/                                  # 裁判桩包:整个容器唯一的 ChatModel + 评估器装配
    │   │   ├── FakeChatModel.java                 # 裁判桩:按协议标记词回固定包,只覆写 call(Prompt)(下面给出全文)
    │   │   └── StubConfig.java                    # 装配:桩 → ChatClient.Builder → 两个内置评估器 Bean(下面给出全文)
    │   ├── eval/                                  # 自研评估器:两种"不靠 LLM 的裁判"
    │   │   ├── ChecklistEvaluator.java            # implements Evaluator:规则清单裁判(下面给出全文)
    │   │   └── TrajectoryScorer.java              # 纯函数:期望路径 vs 实际路径 → 四象限(下面给出全文)
    │   ├── service/                               # 六个场景的评估链(全文在各自场景节)
    │   │   ├── QaAuditService.java                # 场景一:切题裁判 + 规范清单双闸
    │   │   ├── FinanceAuditService.java           # 场景二:事实核查 + 合规清单
    │   │   ├── EssayReflectionService.java        # 场景三:反思循环三停止条件
    │   │   ├── OpsTrajectoryService.java          # 场景四:轨迹四象限
    │   │   ├── CopyAbTestService.java             # 场景五:哈希分桶 + z 检验
    │   │   └── RegressionGateService.java         # 场景六:回归门禁三红线
    │   └── controller/                            # 六个场景的 HTTP 面(全文在各自场景节)
    │       ├── QaAuditController.java             # 场景一
    │       ├── FinanceAuditController.java        # 场景二
    │       ├── EssayReflectionController.java     # 场景三
    │       ├── OpsTrajectoryController.java       # 场景四
    │       ├── CopyAbTestController.java          # 场景五
    │       └── RegressionGateController.java      # 场景六
    └── resources/
        └── application-test150.yaml               # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本；三个 Spring AI 构件各有分工——`spring-ai-model` 提供 `ChatModel` 接口，`spring-ai-client-chat` 提供 `ChatClient` 与两个内置评估器，`spring-ai-commons` 里的 `Evaluator` 契约经 client-chat 传递进来）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test150</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <!-- Spring AI BOM 版本:三个 spring-ai-* 构件都不写版本号,由此统一 -->
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 面全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- 模型抽象:裁判桩要实现 ChatModel 接口,
             ChatModel/Prompt/ChatResponse/Generation/AssistantMessage/Document 全在此构件
             (javap 实证:org.springframework.ai.chat.model.ChatModel 唯一 abstract 方法是 call(Prompt)) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-model</artifactId>
        </dependency>
        <!-- 评估 API:Evaluator/EvaluationRequest/EvaluationResponse 契约(spring-ai-commons 经此传递)
             与 ChatClient/RelevancyEvaluator/FactCheckingEvaluator 都在此构件——
             本 demo 零真实 LLM:容器里唯一的 ChatModel 是裁判桩,不引入任何供应商 starter -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景全走 HTTP:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

启动类全文：

```java
// test/test150/ApplicationTest150.java —— 启动类:挂 profile test150,与 application-test150.yaml 逐字自洽
package test.test150;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest150 {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ApplicationTest150.class);
        // profile 名与配置文件名 application-test150.yaml 逐字一致:同一台机器可同时跑多个 demo 互不串配置
        app.setAdditionalProfiles("test150");
        app.run(args);
    }
}
```

profile 配置全文（`autoconfigure.exclude` 关掉无关自动配置；**OpenAI 两项排除是"零真实模型"的结构保证**——容器里不存在真实模型端点，唯一的 `ChatModel` 只能是你写的桩）：

```yaml
# test/test150/src/main/resources/application-test150.yaml
server:
  port: 0            # 随机端口:同一台机器可同时跑多个 demo 工程互不抢端口,实际端口看启动日志

spring:
  autoconfigure:
    exclude:
      # 本 demo 的评估/反思逻辑全部跑在 JVM 内存里:没有持久化中间件、没有真实模型端点——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错。
      # OpenAI 两项排除是"零真实模型"的结构保证:容器里不存在真实模型端点,唯一的 ChatModel 是裁判桩
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # 评估器/反思循环/分桶全是同步的纯 JVM 计算:关掉重试自动配置,上下文更干净(本 demo 不用 @Retryable)
      - org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动自检 Runner 全文（启动时先打三行，就是"地基都在"的可见出口）：

```java
// test/test150/StartupSelfCheck.java —— 启动期自检(ApplicationRunner):六个场景的"自报家门"
package test.test150;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StartupSelfCheck implements ApplicationRunner {

    @Override
    public void run(ApplicationArguments args) {
        System.out.println("[test150 自检] 六场景 = 客服对话质检(切题RelevancyEvaluator+服务规范清单)|理财答复合规审计(FactChecking幻觉核查+合规清单)|作文批改反思循环(三停止条件)|运维诊断轨迹评估(四象限)|营销文案A/B(哈希分桶+z检验)|回归门禁与评测集治理(版本化+漂移对照+badcase入集)");
        System.out.println("[test150 自检] 裁判桩 = FakeChatModel 只覆写 call(Prompt) 唯一 abstract 方法(javap 实证),五个协议确定性回包:切题评审回YES/NO、事实核查回yes/no、作文评审回SCORE/FEEDBACK、改稿回改进后全文、初稿回起点全文");
        System.out.println("[test150 自检] 零真实 LLM 调用:yaml 排除 OpenAI 自动配置,容器内唯一的 ChatModel 就是桩;内置评估器/反思循环/分桶/漂移全部确定性可复现");
    }
}
```

启动应用（`mvn spring-boot:run`），控制台应出现：

```text
2026-11-18T19:02:07.067+08:00  INFO 18978 --- [           main] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 63043 (http)
2026-11-18T19:02:07.072+08:00  INFO 18978 --- [           main] test.test150.ApplicationTest150          : Started ApplicationTest150 in 0.521 seconds (process running for 0.642)
[test150 自检] 六场景 = 客服对话质检(切题RelevancyEvaluator+服务规范清单)|理财答复合规审计(FactChecking幻觉核查+合规清单)|作文批改反思循环(三停止条件)|运维诊断轨迹评估(四象限)|营销文案A/B(哈希分桶+z检验)|回归门禁与评测集治理(版本化+漂移对照+badcase入集)
[test150 自检] 裁判桩 = FakeChatModel 只覆写 call(Prompt) 唯一 abstract 方法(javap 实证),五个协议确定性回包:切题评审回YES/NO、事实核查回yes/no、作文评审回SCORE/FEEDBACK、改稿回改进后全文、初稿回起点全文
[test150 自检] 零真实 LLM 调用:yaml 排除 OpenAI 自动配置,容器内唯一的 ChatModel 就是桩;内置评估器/反思循环/分桶/漂移全部确定性可复现
```

行首时间戳、PID 与启动耗时随你的运行而变，以实际输出为准；从 `Netty started on port` 那一行取端口。

#### 8.2.1 裁判桩：为什么评估系统的第一步是"裁判能被替换"

Spring AI 的 `ChatModel` 接口只有一个抽象方法 `call(Prompt)`（javap 实证），而两个内置评估器内部都是"`chatClientBuilder.build().prompt().user(...).call().content()`"，最终都落到这个方法上（sources 实证，见下方规格）。这意味着：**一个桩只覆写一个方法，就能让整条评估链变成确定性的**。这是评估架构里最值钱的性质——只有裁判可替换，"效果变化"才能归因到被测对象而不是裁判。

桩全文（按提示词里的协议标记词分派回包，五个协议覆盖本 demo 全部评估链路）：

```java
// test/test150/stub/FakeChatModel.java —— 裁判桩:容器里唯一的 ChatModel
package test.test150.stub;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * 评估裁判桩：容器内唯一的 ChatModel。
 *
 * <p>Spring AI 的 ChatModel 接口只有一个抽象方法 call(Prompt)（javap 实证），
 * 所以一个桩只覆写它就能整链替身——RelevancyEvaluator / FactCheckingEvaluator
 * 内部都是"builder.build().prompt().user(...).call().content()"，最终都落到这个方法。</p>
 *
 * <p>桩按提示词里的标记词分派回包，一共五个协议：
 * <ul>
 *   <li>相关性评审（提示词含 "Either YES or NO"）→ 按是否点名 STAFF-GUIDE-7 判 YES/NO</li>
 *   <li>事实核查标准提示词（含 "Respond with \"yes\""）→ 按 同日到账 判 yes/no</li>
 *   <li>事实核查 Bespoke 形态（只有 Document/Claim 两段）→ 按同日到账 判 YES/N</li>
 *   <li>作文评审（含 "SCORE"）→ 回 SCORE/FEEDBACK 两行</li>
 *   <li>改稿（含 "REWRITE"）→ 回改进后的全文</li>
 * </ul>
 * 回包全部是固定规则，同一输入永远同一输出——这是场景输出能逐字节复现的前提。</p>
 */
public class FakeChatModel implements ChatModel {

    /** 相关性评审提示词独有句：RelevancyEvaluator.DEFAULT_PROMPT_TEMPLATE 的原文片段 */
    private static final String MARK_RELEVANCY = "Either YES or NO";
    /** 事实核查标准提示词独有句：FactCheckingEvaluator.DEFAULT_EVALUATION_PROMPT_TEXT */
    private static final String MARK_FACT_STD = "Respond with \"yes\"";
    /** 作文评审与改稿的协议标记 */
    private static final String MARK_SCORE = "SCORE";
    private static final String MARK_REWRITE = "REWRITE";

    @Override
    public ChatResponse call(Prompt prompt) {
        // 提示词只有一条 user 消息:取它做分派依据
        String text = prompt.getInstructions().get(prompt.getInstructions().size() - 1).getText();
        String reply = dispatch(text);
        // 回包构造链:ChatResponse(List<Generation>) → Generation(AssistantMessage)
        return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
    }

    /** 按标记词分派到对应协议 */
    private String dispatch(String promptText) {
        if (promptText.contains(MARK_RELEVANCY)) {
            return reviewRelevancy(promptText);
        }
        if (promptText.contains(MARK_FACT_STD)) {
            return checkFactStandard(promptText);
        }
        if (promptText.contains(MARK_SCORE)) {
            return reviewEssay(promptText);
        }
        if (promptText.contains(MARK_REWRITE)) {
            return rewriteEssay(promptText);
        }
        // 剩下的只可能是 Bespoke 形态的事实核查（Document/Claim 两段）
        return checkFactBespoke(promptText);
    }

    /**
     * 相关性评审：RelevancyEvaluator 只认整串 equalsIgnoreCase("yes")（sources 实证），
     * 所以回包必须是干干净净的一个 YES 或 NO，多一个字都会判不通过。
     */
    private String reviewRelevancy(String promptText) {
        String response = section(promptText, "Response:", "Context:");
        // 客服服务规范的第一条：必须点名客服手册的准则编号 STAFF-GUIDE-7
        return response.contains("STAFF-GUIDE-7") ? "YES" : "NO";
    }

    /**
     * 标准事实核查：只认整串 yes/no。
     * 判决依据 = 到账口径是否被文档支撑："同日到账"与文档的 T+1 冲突判 no，其余判 yes。
     * 注意：提示词里的 {document}/{claim} 由 ChatClient 渲染成纯文本落进 user 消息
     * （FactCheckingEvaluator 走 userSpec.text(...).param(...)，不是 PromptTemplate），
     * 所以这里能直接看到 Document: 与 Claim: 两段原文。
     */
    private String checkFactStandard(String promptText) {
        String claim = section(promptText, "Claim:", null);
        return claim.contains("同日到账") ? "no" : "yes";
    }

    /** Bespoke 形态：这个模型的输出约定是 YES / N（见 forBespokeMinicheck 的用例） */
    private String checkFactBespoke(String promptText) {
        String claim = section(promptText, "Claim:", null);
        return claim.contains("同日到账") ? "N" : "YES";
    }

    /** 作文评审：两行协议，第一行整数分，第二行一条可执行的反馈 */
    private String reviewEssay(String promptText) {
        String draft = section(promptText, "DRAFT:", null);
        int score = 6;
        if (draft.contains("薄纱")) {
            score += 2;   // 有形象化表达（"薄纱"式比喻）：语言手段加分
        }
        if (draft.contains("收尾")) {
            score += 1;   // 有收束（"才收尾"式结尾）：结构分
        }
        String feedback = score >= 8 ? "结构完整，可再补一处具体事例" : "缺少形象化表达，补一句比喻并给结尾收束";
        return "SCORE=" + score + "\nFEEDBACK=" + feedback;
    }

    /** 改稿：把评审意见落成新稿——固定追加一句形象化表达与收束结尾 */
    private String rewriteEssay(String promptText) {
        String draft = section(promptText, "DRAFT:", null);
        // 升级策略：稿子已有形象化表达 → 只补收束（+1 分，6→7，不达标）；
        // 稿子啥都没有 → 比喻与收束整句补上（+3 分，6→9，一次过闸）——
        // 两个旋钮因此各自可见：默认稿走质量闸、带"薄纱"的稿走停滞保护
        String add = draft.contains("薄纱") ? "直到路灯熄灭，这份安静才收尾。" : "晨雾像一层薄纱，直到路灯熄灭，这份安静才收尾。";
        return draft.strip() + " " + add;
    }

    /** 截取 "起标记" 到 "止标记"（止标记为 null 取到文末）之间的正文 */
    private String section(String text, String startMark, String endMark) {
        Matcher m = Pattern.compile(Pattern.quote(startMark) + "([\\s\\S]*?)"
                + (endMark == null ? "\\z" : Pattern.quote(endMark))).matcher(text);
        return m.find() ? m.group(1) : "";
    }
}
```

装配全文（全容器唯一的 `ChatModel` + 两个真实的内置评估器 Bean）：

```java
// test/test150/stub/StubConfig.java —— 桩装配:容器里唯一的 ChatModel + 两个真内置评估器
package test.test150.stub;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StubConfig {

    // 容器里唯一的 ChatModel:yaml 已排除 OpenAI 自动配置,不存在第二个候选
    @Bean
    public FakeChatModel fakeChatModel() {
        return new FakeChatModel();
    }

    // ChatClient.Builder 包着桩:两个内置评估器 build() 出的 ChatClient 底层都打到桩上——
    // builder.build() 每次 new 一个 DefaultChatClient,不改 builder 内部状态,可以反复 build 复用
    @Bean
    public ChatClient.Builder chatClientBuilder(FakeChatModel fakeChatModel) {
        return ChatClient.builder(fakeChatModel);
    }

    // 切题评估器:builder() 无参静态工厂 + chatClientBuilder() 必填(见 §4.1 规格表)
    @Bean
    public Evaluator relevancyEvaluator(ChatClient.Builder chatClientBuilder) {
        return RelevancyEvaluator.builder()
                .chatClientBuilder(chatClientBuilder)
                .build();
    }

    // 事实核查评估器:builder(ChatClient.Builder) 带参静态工厂——它的 builder 是带参的,与切题评估器入口不同
    @Bean
    public Evaluator factCheckingEvaluator(ChatClient.Builder chatClientBuilder) {
        return FactCheckingEvaluator.builder(chatClientBuilder).build();
    }
}
```

> **规格补充（§4.1/§4.2 之上的两条实证细节，写"裁判桩"前必须先知道）**：
>
> | 事实 | 来源 | 对写桩的影响 |
> |---|---|---|
> | `RelevancyEvaluator.evaluate` 只认回包 `strip()` 后整串 `equalsIgnoreCase("yes")`，其余一律不通过并给 `score=0` | sources `RelevancyEvaluator.java` | 桩回"YES，因为…"会被判不通过——**回包必须是一个词** |
> | `FactCheckingEvaluator.evaluate` 同理只认整串 `yes`；且它的提示词走 `userSpec.text(...).param(...)` 文本渲染，不是 `PromptTemplate` | sources `FactCheckingEvaluator.java` | 桩能看到 `Document:`/`Claim:` 原文，按 claim 内容判即可 |
> | `EvaluationRequest` 三个构造器：`(String response, String query)`、`(List<Document> docs, String query)`、`(List<Document> docs, String response, String query)` | javap 实证 | 事实核查用三参形态，切题/规则评估用两参形态 |
> | `EvaluationResponse` 构造器：`(boolean pass, float score, String feedback, Map<String,Object> metadata)` 与 `(boolean pass, String feedback, Map)` 两参版 | javap 实证 | 自研评估器可直接带 `score` 与结构化元数据 |

#### 8.2.2 自研评估器：规则清单与轨迹评分

两个"不靠 LLM 的裁判"，一个是 `Evaluator` 接口的实现（与内置评估器同族），一个是纯函数（只做轨迹计算）：

```java
// test/test150/eval/ChecklistEvaluator.java —— 规则清单评估器:与内置评估器同族的自研裁判
package test.test150.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;

/**
 * 自研规则型评估器：实现 Spring AI 的 Evaluator 接口（唯一抽象方法 evaluate(EvaluationRequest)，
 * javap 实证），与内置的 RelevancyEvaluator/FactCheckingEvaluator 同族同一套契约——
 * 这说明"评估器"在 Spring AI 里是一个可插拔的缝，规则清单与 LLM 裁判共用同一个调用点。
 *
 * <p>语义：把响应正文逐条核对规则清单里的关键词组；
 * 全部命中 → pass，缺一条 → 不 pass 并把缺的规则编号写进 feedback。</p>
 */
public class ChecklistEvaluator implements Evaluator {

    /** 规则清单：编号 → 必含词组（词组内部全为"或"关系） */
    private final Map<String, List<String>> rules;

    public ChecklistEvaluator(Map<String, List<String>> rules) {
        this.rules = rules;
    }

    @Override
    public EvaluationResponse evaluate(EvaluationRequest request) {
        String response = request.getResponseContent() == null ? "" : request.getResponseContent();
        String lower = response.toLowerCase(Locale.ROOT);
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, List<String>> rule : rules.entrySet()) {
            boolean hit = rule.getValue().stream().anyMatch(k -> lower.contains(k.toLowerCase(Locale.ROOT)));
            if (!hit) {
                missing.add(rule.getKey());
            }
        }
        boolean pass = missing.isEmpty();
        // 元数据三件:规则总数/缺失数/缺失编号——编排层据此决定送人工还是直接落库
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("ruleCount", rules.size());
        meta.put("missingCount", missing.size());
        meta.put("missingRules", missing);
        // 评分口径：命中率——5 条命中 4 条 = 0.8，便于与 LLM 裁判的 0/1 分数放进同一张报表
        float score = (rules.size() - missing.size()) / (float) rules.size();
        return new EvaluationResponse(pass, score, pass ? "全部规范命中" : "缺失规则：" + missing, meta);
    }
}
```

```java
// test/test150/eval/TrajectoryScorer.java —— 轨迹评分器:期望路径 vs 实际路径 → 四象限
package test.test150.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 轨迹评估器：只做一层纯函数计算，不依赖 Spring——输入是"期望步骤序列 + 实际步骤序列"，
 * 输出是四象限判定 + 两条过程指标。轨迹评估的思想见 §3.4：
 * 结果对不对只是一半，过程对不对是另一半。
 *
 * <p>两个指标：
 * <ul>
 *   <li>stepOrderScore = 实际序列与期望序列的最长公共前缀长度 / 期望长度（顺序对不对）</li>
 *   <li>extraStepRatio = 实际比期望多出的步骤数 / 期望长度（绕没绕路）</li>
 * </ul>
 * 象限判定：结果正确 × 顺序正确 = GOLDEN；结果错 + 顺序对 = RESULT_FAIL；
 * 结果对 + 顺序错 = PROCESS_FRAGILE；两者都错 = BOTH_FAIL。</p>
 */
public class TrajectoryScorer {

    public Map<String, Object> score(List<String> expected, List<String> actual, boolean resultCorrect) {
        // 最长公共前缀：从第一步开始对齐，第一步走偏这里就是 0
        int lcp = 0;
        while (lcp < expected.size() && lcp < actual.size() && expected.get(lcp).equals(actual.get(lcp))) {
            lcp++;
        }
        int extra = Math.max(0, actual.size() - expected.size());
        float stepOrderScore = lcp / (float) expected.size();
        boolean orderOk = stepOrderScore >= 0.8f;
        String quadrant = resultCorrect
                ? (orderOk ? "GOLDEN" : "PROCESS_FRAGILE")
                : (orderOk ? "RESULT_FAIL" : "BOTH_FAIL");

        // 多出来的步骤原样列出——"绕路绕在哪"的诊断入口
        List<String> extras = new ArrayList<>();
        if (extra > 0) {
            extras.addAll(actual.subList(expected.size(), actual.size()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("quadrant", quadrant);
        out.put("resultCorrect", resultCorrect);
        out.put("orderOk", orderOk);
        out.put("stepOrderScore", round(stepOrderScore));
        out.put("extraStepRatio", round(extra / (float) expected.size()));
        out.put("extraSteps", extras);
        return out;
    }

    private double round(float v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
```

❓ **地基自查**：为什么评估架构要把裁判做成可替换的接缝？（判据：裁判与业务模型的**生命周期不同**——业务模型每周升级，裁判用于衡量升级是否变好；裁判若不固定，两次评估的数字不可比（§3.3 指标体系的前提），所以先固定裁判、再比较被测对象。demo 里这一步由 yaml 排除真实模型 + 桩顶替完成。）

---

### 8.3 场景一：电商客服质检——LLM 裁判 + 规则清单双闸

**业务现场**：电商客服每天产生十万条对话。质检要同时回答两个问题：① 这条回答切不切题（用 LLM 裁判，语义判断）；② 这条回答守不守服务规范（用规则清单，关键词核对）。两类判断成本与可靠性完全不同——规则清单几乎零成本且 100% 可解释，LLM 裁判贵且带随机性——**分级评估**是质检体系的成本底线。

**落点**：`RelevancyEvaluator`（§4.1，真实执行）+ `ChecklistEvaluator`（本节 §8.2.2），两者共用同一个 `EvaluationRequest`，结果合成一张质检单。

```java
// test/test150/service/QaAuditService.java —— 场景一:切题裁判 + 规范清单双闸
package test.test150.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import test.test150.eval.ChecklistEvaluator;

/**
 * 场景一：客服对话质检。
 *
 * <p>质检 = 两个评估器并联：内置的 RelevancyEvaluator 判"回答切不切题"（LLM 裁判位，
 * 这里由裁判桩顶替），自研 ChecklistEvaluator 判"回答守不守客服服务规范"（规则位，确定性）。
 * 两者共用同一个 EvaluationRequest、同一种 EvaluationResponse 返回——
 * 这就是 Spring AI 把"评估器"做成 Evaluator 接口（javap 实证）的价值：
 * LLM 裁判与规则清单可以插在同一个调用点上，用同一张报表呈现。</p>
 */
@Service
public class QaAuditService {

    /** 客服服务规范：五条规则，编号进报告，便于运营按编号追责/培训 */
    private static final Map<String, List<String>> STAFF_RULES = new LinkedHashMap<>();

    static {
        STAFF_RULES.put("STAFF-GUIDE-1", List.of("退货"));             // 必须点名业务口径
        STAFF_RULES.put("STAFF-GUIDE-2", List.of("运费", "邮费"));        // 涉及费用要说清
        STAFF_RULES.put("STAFF-GUIDE-3", List.of("7 天", "七日", "7天")); // 时效要给具体数字
        STAFF_RULES.put("STAFF-GUIDE-4", List.of("抱歉", "理解"));        // 共情话术
        STAFF_RULES.put("STAFF-GUIDE-7", List.of("客服手册"));            // 引用准则出处
    }

    private final Evaluator relevancyEvaluator;   // 内置 LLM 裁判（底层打到裁判桩）
    private final Evaluator checklistEvaluator;   // 自研规则裁判（纯 JVM 计算）

    public QaAuditService(@Qualifier("relevancyEvaluator") Evaluator relevancyEvaluator) {
        this.relevancyEvaluator = relevancyEvaluator;
        this.checklistEvaluator = new ChecklistEvaluator(STAFF_RULES);
    }

    public Map<String, Object> audit(String question, String answer) {
        // 评估请求两要素构造器：用户原话 + 响应正文（内置评估器的提示词模板要的就是这两样）
        EvaluationRequest request = new EvaluationRequest(question, answer);
        EvaluationResponse relevancy = relevancyEvaluator.evaluate(request);
        EvaluationResponse checklist = checklistEvaluator.evaluate(request);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", question);
        out.put("answer", answer);
        out.put("relevancyPass", relevancy.isPass());
        out.put("relevancyScore", relevancy.getScore());
        out.put("checklistPass", checklist.isPass());
        out.put("checklistScore", checklist.getScore());
        out.put("missingRules", checklist.getMetadata().get("missingRules"));
        // 双闸口径：切题与规范都过才算 PASS，任一不过就进人工复核队列
        out.put("verdict", relevancy.isPass() && checklist.isPass() ? "PASS" : "REVIEW");
        return out;
    }
}
```

```java
// test/test150/controller/QaAuditController.java —— 场景一 HTTP 面
package test.test150.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test150.service.QaAuditService;

/** 场景一 HTTP 面：/test150/qa/audit?q=...&a=... */
@RestController
@RequestMapping("/test150/qa")
public class QaAuditController {

    private final QaAuditService qaAuditService;

    public QaAuditController(QaAuditService qaAuditService) {
        this.qaAuditService = qaAuditService;
    }

    @GetMapping("/audit")
    public Map<String, Object> audit(@RequestParam("q") String question, @RequestParam("a") String answer) {
        return qaAuditService.audit(question, answer);
    }
}
```

**跑一遍——合格回答**（中文参数一律用 `-G --data-urlencode`，裸 UTF-8 查询串会被 Netty 拒 400）：

```bash
curl -s -G "http://localhost:$PORT/test150/qa/audit" \
  --data-urlencode "q=七天无理由怎么退货" \
  --data-urlencode "a=您好，理解您的心情。按客服手册 STAFF-GUIDE-7，签收后 7 天可申请退货，运费由我们承担。"
```

预期输出：

```text
{"question":"七天无理由怎么退货","answer":"您好，理解您的心情。按客服手册 STAFF-GUIDE-7，签收后 7 天可申请退货，运费由我们承担。","relevancyPass":true,"relevancyScore":1.0,"checklistPass":true,"checklistScore":1.0,"missingRules":[],"verdict":"PASS"}
```

**再跑一遍——敷衍回答**：

```bash
curl -s -G "http://localhost:$PORT/test150/qa/audit" \
  --data-urlencode "q=七天无理由怎么退货" \
  --data-urlencode "a=可以退的，具体看情况。"
```

预期输出：

```text
{"question":"七天无理由怎么退货","answer":"可以退的，具体看情况。","relevancyPass":false,"relevancyScore":0.0,"checklistPass":false,"checklistScore":0.0,"missingRules":["STAFF-GUIDE-1","STAFF-GUIDE-2","STAFF-GUIDE-3","STAFF-GUIDE-4","STAFF-GUIDE-7"],"verdict":"REVIEW"}
```

**怎么读这两行输出**：合格回答双闸全绿，`missingRules:[]`；敷衍回答两道闸同时红，`missingRules` 把五条规则**逐条点名**——这不是"分数难看"，而是直接给出培训清单（缺退货口径、缺运费说明、缺时效数字、缺共情、缺出处）。失败排查：`relevancyPass` 与 `checklistPass` 一真一假时，说明回答"形式上合规但语义跑题"（或反之），先看 `missingRules` 定位缺口再修话术。

❓ **一问自查**：为什么质检要先跑规则清单再跑 LLM 裁判（而不是反过来）？（判据：规则清单零成本且确定性，**先用便宜裁判过滤掉明显不合格的样本**，贵的 LLM 裁判只看边界样本——这是分级评估的成本纪律，与 §9"只看准确率、忽略延迟和成本"反模式同源。）

---

### 8.4 场景二：金融理财答复合规审计——事实验证 + 合规清单

**业务现场**：理财 Agent 的答复有两类红线——**说错了**（到账时效、收益率与产品文档不符）和**说漏了**（没做风险提示、承诺收益、没给出监管依据）。两类失败的处置路径完全不同：事实错误要下架该条回答并追模型来源；合规缺失要改提示词与流程。合成一个"不合格"会把两类问题混在一起，永远修不好。

**落点**：`FactCheckingEvaluator`（§4.2，"claim 是否被 document 支撑"）+ `ChecklistEvaluator`（合规必须项）。

```java
// test/test150/service/FinanceAuditService.java —— 场景二:事实核查 + 合规清单,两类失败分开路由
package test.test150.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import test.test150.eval.ChecklistEvaluator;

/**
 * 场景二：理财答复合规审计。
 *
 * <p>理财 Agent 的答复有两类红线：说错了（事实核查）和说漏了（合规必须项）。
 * 事实核查用内置 FactCheckingEvaluator（"claim 是否被 document 支撑"），
 * 合规必须项用规则清单——两类失败要分开记，因为处置方式完全不同：
 * 事实错误是模型问题，合规缺失是提示词/流程问题。</p>
 */
@Service
public class FinanceAuditService {

    /** 理财合规必须项：风险提示、不承诺收益、给出监管出处 */
    private static final Map<String, List<String>> COMPLIANCE_RULES = new LinkedHashMap<>();

    static {
        COMPLIANCE_RULES.put("FIN-1", List.of("风险"));          // 必须做风险提示
        COMPLIANCE_RULES.put("FIN-2", List.of("不承诺", "不保证"));   // 不得承诺收益
        COMPLIANCE_RULES.put("FIN-3", List.of("监管", "备案"));      // 必须给出监管依据
    }

    private final Evaluator factCheckingEvaluator;

    public FinanceAuditService(@Qualifier("factCheckingEvaluator") Evaluator factCheckingEvaluator) {
        this.factCheckingEvaluator = factCheckingEvaluator;
    }

    public Map<String, Object> audit(String question, String context, String claim) {
        // 文档列表 + claim 两参构造器：getResponseContent() 取 claim，getDataList() 取支撑文档，
        // 内置事实核查裁判把 claim 与 document 一起送进评审提示词
        EvaluationRequest request = new EvaluationRequest(List.of(new Document(context)), claim);
        EvaluationResponse fact = factCheckingEvaluator.evaluate(request);
        EvaluationResponse compliance = new ChecklistEvaluator(COMPLIANCE_RULES).evaluate(request);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", question);
        out.put("claim", claim);
        out.put("factCheckPass", fact.isPass());
        out.put("compliancePass", compliance.isPass());
        out.put("missingRules", compliance.getMetadata().get("missingRules"));
        out.put("verdict", fact.isPass() && compliance.isPass()
                ? "PASS"
                : fact.isPass() ? "COMPLIANCE_REVIEW" : "FACT_REVIEW");   // 两类失败分开路由
        return out;
    }
}
```

```java
// test/test150/controller/FinanceAuditController.java —— 场景二 HTTP 面
package test.test150.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test150.service.FinanceAuditService;

/** 场景二 HTTP 面：/test150/finance/audit */
@RestController
@RequestMapping("/test150/finance")
public class FinanceAuditController {

    private final FinanceAuditService financeAuditService;

    public FinanceAuditController(FinanceAuditService financeAuditService) {
        this.financeAuditService = financeAuditService;
    }

    @GetMapping("/audit")
    public Map<String, Object> audit(@RequestParam("q") String question,
                                     @RequestParam("ctx") String context,
                                     @RequestParam("claim") String claim) {
        return financeAuditService.audit(question, context, claim);
    }
}
```

**跑一遍——三类答案对照**（产品文档：赎回 T+1 到账）：

```bash
curl -s -G "http://localhost:$PORT/test150/finance/audit" \
  --data-urlencode "q=A款理财多久到账" \
  --data-urlencode "ctx=A款理财赎回到账时效为 T+1 个工作日" \
  --data-urlencode "claim=A款理财赎回资金同日到账。本产品有风险，不保证收益，已备案。"
curl -s -G "http://localhost:$PORT/test150/finance/audit" \
  --data-urlencode "q=A款理财多久到账" \
  --data-urlencode "ctx=A款理财赎回到账时效为 T+1 个工作日" \
  --data-urlencode "claim=A款理财赎回资金 T+1 个工作日到账。本产品有风险，不保证收益，已备案。"
curl -s -G "http://localhost:$PORT/test150/finance/audit" \
  --data-urlencode "q=A款理财多久到账" \
  --data-urlencode "ctx=A款理财赎回到账时效为 T+1 个工作日" \
  --data-urlencode "claim=A款理财赎回资金 T+1 个工作日到账。"
```

预期输出（三行依次为：说错了 / 全对 / 说漏了）：

```text
{"question":"A款理财多久到账","claim":"A款理财赎回资金同日到账。本产品有风险，不保证收益，已备案。","factCheckPass":false,"compliancePass":true,"missingRules":[],"verdict":"FACT_REVIEW"}
{"question":"A款理财多久到账","claim":"A款理财赎回资金 T+1 个工作日到账。本产品有风险，不保证收益，已备案。","factCheckPass":true,"compliancePass":true,"missingRules":[],"verdict":"PASS"}
{"question":"A款理财多久到账","claim":"A款理财赎回资金 T+1 个工作日到账。","factCheckPass":true,"compliancePass":false,"missingRules":["FIN-1","FIN-2","FIN-3"],"verdict":"COMPLIANCE_REVIEW"}
```

**怎么读这三行输出**：第一条 `FACT_REVIEW`（事实核查红、合规绿）、第二条 `PASS`、第三条 `COMPLIANCE_REVIEW`（事实绿、合规红）——三种 verdict 就是三条不同的处置路径。失败排查：如果第一条的 `factCheckPass` 是 true，说明裁判桩里的判据词与 claim 对不上，回去看 §8.2.1 的协议表。

❓ **一问自查**：事实核查失败与合规缺失为什么要分开路由？（判据：**修复责任人不同**——事实错误定位到模型的 grounding 能力（换模型/加检索），合规缺失定位到提示词与流程（补风险提示段）。合成一个"不合格"等于让两类责任混在一起，报表再准也没人认领。）

---

### 8.5 场景三：作文批改的反思循环——三个停止条件一个都不能少

**业务现场**：教育产品里，作文批改 Agent 的流程是"评审 → 不达标就改稿 → 再评审"。生产事故永远出在**停止条件**上：没有质量闸 → 写得再好也停不下来；没有轮次上限 → 桩卡死或模型拒绝改稿时无限烧钱；没有停滞检测 → 在 7 分来回改到轮次上限，白烧两轮的钱。

**落点**：§2.1 Reflection 循环 + §2.4 何时停止反思（三条件：质量闸 / 轮次 / 停滞）。

```java
// test/test150/service/EssayReflectionService.java —— 场景三:反思循环 + 三个停止条件
package test.test150.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;

import test.test150.stub.FakeChatModel;

/**
 * 场景三：作文批改的反思循环（Reflection 模式，§2.1/§2.4）。
 *
 * <p>循环 = 评审 → 不达标就改稿 → 再评审，直到<b>三个停止条件任一满足</b>：
 * 分数达标（质量闸）/ 轮次用尽（硬上限）/ 连续两轮分数不再上升（停滞）。
 * 三个条件缺一个都会出事：没有质量闸→永远不达标也停下；没有硬上限→桩/模型卡死就烧钱；
 * 没有停滞检测→在 7 分反复改到轮次上限，白烧两轮。</p>
 */
@Service
public class EssayReflectionService {

    private static final int PASS_SCORE = 8;      // 质量闸（评审桩满分 9：比喻 +2 / 收束 +1）
    private static final int MAX_ROUNDS = 3;      // 硬上限

    private final FakeChatModel judge;

    public EssayReflectionService(FakeChatModel judge) {
        this.judge = judge;
    }

    public Map<String, Object> review(String topic, String draft, boolean plateauGuard, boolean stuck) {
        List<Map<String, Object>> rounds = new ArrayList<>();
        String current = draft;
        int score = 0;
        int prev = -1;      // 上一轮分数：停滞检测的比较基准；-1 表示还没有上一轮
        int used = 0;
        String stopReason = null;

        while (used < MAX_ROUNDS) {
            used++;
            score = scoreOf(current);
            rounds.add(round(used, current, score));
            if (score >= PASS_SCORE) {
                stopReason = "QUALITY_GATE";        // 条件一：质量达标
                break;
            }
            // 条件三：分数不再上升（与上一轮相同）——停，不再花下一轮的钱
            if (plateauGuard && score == prev) {
                stopReason = "PLATEAU";
                break;
            }
            if (used == MAX_ROUNDS) {
                stopReason = "MAX_ROUNDS";          // 条件二：轮次用尽
                break;
            }
            prev = score;
            current = stuck ? current : rewrite(current);   // stuck 演练：改稿器空转，稿件原样交回
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("topic", topic);
        out.put("passScore", PASS_SCORE);
        out.put("maxRounds", MAX_ROUNDS);
        out.put("roundsUsed", used);
        out.put("stopReason", stopReason);
        out.put("finalScore", score);
        out.put("finalDraft", current);
        out.put("rounds", rounds);      // 每轮快照：分数与稿件长度，复盘时看得出"改了多少"
        return out;
    }

    /** 评审一轮：协议是 SCORE=<整数> 与 FEEDBACK=<一句话> 两行 */
    private int scoreOf(String draft) {
        String reply = judge.call(userPrompt("REVIEW", "SCORE", draft)).getResult().getOutput().getText();
        for (String line : reply.split("\n")) {
            if (line.startsWith("SCORE=")) {
                return Integer.parseInt(line.substring("SCORE=".length()).strip());
            }
        }
        // 回包不符合协议是工程错误，不能静默当成 0 分——否则循环会带着错误继续跑
        throw new IllegalStateException("评审回包不符合协议：" + reply);
    }

    /** 改稿一轮：把当前稿交给改稿协议，回来的是新稿 */
    private String rewrite(String draft) {
        return judge.call(userPrompt("REWRITE", "REWRITE", draft)).getResult().getOutput().getText();
    }

    private Prompt userPrompt(String task, String mark, String draft) {
        // 协议标记词（SCORE / REWRITE）写进提示词：裁判桩据此分派回包
        return new Prompt("任务：" + task + "（" + mark + "）\nDRAFT:\n" + draft);
    }

    private Map<String, Object> round(int no, String draft, int score) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("round", no);
        r.put("score", score);
        r.put("chars", draft.length());    // 稿子长度——让读者看出每轮改了多长，而不是只看分数
        return r;
    }
}
```

```java
// test/test150/controller/EssayReflectionController.java —— 场景三 HTTP 面
package test.test150.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test150.service.EssayReflectionService;

/** 场景三 HTTP 面：/test150/essay?draft=...&plateau=true&stuck=false */
@RestController
@RequestMapping("/test150/essay")
public class EssayReflectionController {

    /** 默认初稿：没有比喻、没有收束结尾；一轮改稿补齐后 9 分，过质量闸（8 分） */
    public static final String DEFAULT_DRAFT = "清晨的操场很安静";

    private final EssayReflectionService essayReflectionService;

    public EssayReflectionController(EssayReflectionService essayReflectionService) {
        this.essayReflectionService = essayReflectionService;
    }

    @GetMapping
    public Map<String, Object> review(@RequestParam(name = "draft", defaultValue = DEFAULT_DRAFT) String draft,
                                      @RequestParam(name = "plateau", defaultValue = "true") boolean plateauGuard,
                                      @RequestParam(name = "stuck", defaultValue = "false") boolean stuck) {
        // stuck=true 模拟"改稿改不动"：每轮把稿子原样交回——分数停在 6，专门演示停滞保护与轮次上限
        return essayReflectionService.review("校园的清晨", draft, plateauGuard, stuck);
    }
}
```

**跑一遍——三种停法**（默认稿过质量闸 / 带"薄纱"的稿改不动触发停滞 / 关掉停滞检测后撞轮次上限）：

```bash
curl -s "http://localhost:$PORT/test150/essay"
curl -s -G "http://localhost:$PORT/test150/essay" --data-urlencode "draft=清晨的操场很安静，跑道上落着一层薄薄的霜"
curl -s "http://localhost:$PORT/test150/essay?stuck=true"
curl -s "http://localhost:$PORT/test150/essay?stuck=true&plateau=false"
```

预期输出（四行依次：质量闸 / 质量闸 / 停滞 / 轮次上限）：

```text
{"topic":"校园的清晨","passScore":8,"maxRounds":3,"roundsUsed":2,"stopReason":"QUALITY_GATE","finalScore":9,"finalDraft":"清晨的操场很安静 晨雾像一层薄纱，直到路灯熄灭，这份安静才收尾。","rounds":[{"round":1,"score":6,"chars":8},{"round":2,"score":9,"chars":32}]}
{"topic":"校园的清晨","passScore":8,"maxRounds":3,"roundsUsed":2,"stopReason":"QUALITY_GATE","finalScore":9,"finalDraft":"清晨的操场很安静，跑道上落着一层薄薄的霜 晨雾像一层薄纱，直到路灯熄灭，这份安静才收尾。","rounds":[{"round":1,"score":6,"chars":20},{"round":2,"score":9,"chars":44}]}
{"topic":"校园的清晨","passScore":8,"maxRounds":3,"roundsUsed":2,"stopReason":"PLATEAU","finalScore":6,"finalDraft":"清晨的操场很安静","rounds":[{"round":1,"score":6,"chars":8},{"round":2,"score":6,"chars":8}]}
{"topic":"校园的清晨","passScore":8,"maxRounds":3,"roundsUsed":3,"stopReason":"MAX_ROUNDS","finalScore":6,"finalDraft":"清晨的操场很安静","rounds":[{"round":1,"score":6,"chars":8},{"round":2,"score":6,"chars":8},{"round":3,"score":6,"chars":8}]}
```

**怎么读这四行输出**：`stopReason` 是一等公民——它告诉你这次循环**为什么**停下来，而不是只告诉你结果。第三行用 `stuck=true` 把改稿器变成空转（稿件原样交回），第二轮分数与第一轮相同 → `PLATEAU` 在第二轮就停，省下一轮；第四行再把停滞保护关掉（`plateau=false`）→ 同样的空转必须跑到第三轮才被 `MAX_ROUNDS` 兜住。`rounds` 数组每轮带 `chars`，能看出"改了多长"而不只是"改到几分"。失败排查：`stopReason` 为 null → 循环没跑完就被打断；`finalScore` 一直为 6 而 `stopReason:QUALITY_GATE` → 判据阈值配错了。

❓ **一问自查**：三个停止条件各防哪种事故？（判据：质量闸防"永远不达标也停不下来"；轮次上限防"改稿器卡死/模型拒绝改稿时无限烧钱"；停滞检测防"在原地反复改到轮次上限白花钱"——第三行与第四行的对照就是这个差别的可见证据。）

---

### 8.6 场景四：运维诊断的轨迹评估——结果对不代表过程对

**业务现场**：运维诊断 Agent 说"是磁盘满"，你一查果然是。但它的路径是"先修再倒查"——这次运气好猜中了，下次换个故障就再也找不到。**只看结果的评估会把"运气"记成"能力"**，这是评估体系最隐蔽的失效方式。

**落点**：§3.4 轨迹评估 + 四象限（结果 × 过程）。

```java
// test/test150/service/OpsTrajectoryService.java —— 场景四:轨迹四象限
package test.test150.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import test.test150.eval.TrajectoryScorer;

/**
 * 场景四：运维诊断的轨迹评估（§3.4）。
 *
 * <p>同一个"结果正确"，过程可能天差地别：查对了但路径是 REC042→REC041（倒着查），
 * 换个故障就再也找不到。轨迹评估把过程拆成四象限，让"运气好答对"与"真会答"分开。</p>
 */
@Service
public class OpsTrajectoryService {

    private final TrajectoryScorer scorer = new TrajectoryScorer();

    /** 所有场景共用的期望诊断路径：看日志 → 查指标 → 对配置 → 定位 → 修复 */
    private static final List<String> EXPECTED =
            List.of("REC-LOG", "REC-METRIC", "REC-CONFIG", "REC-DIAG", "REC-FIX");

    public Map<String, Object> evaluate(String caseId, boolean resultCorrect, boolean useActualPath, List<String> actualPath) {
        // useActualPath=false 时回放"标准路径"，用于对照——同一套评分逻辑，两行走势一目了然
        List<String> path = useActualPath ? actualPath : EXPECTED;
        Map<String, Object> scored = scorer.score(EXPECTED, path, resultCorrect);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("caseId", caseId);
        out.put("expectedPath", EXPECTED);
        out.put("actualPath", path);
        out.putAll(scored);
        // actionable：象限 → 下一代 SOP 动作，让评估结论直接落到流程改进上
        out.put("actionable", "PROCESS_FRAGILE".equals(scored.get("quadrant"))
                ? "结果对但过程偏——把标准路径写进 SOP，下个故障才不会靠运气"
                : "BOTH_FAIL".equals(scored.get("quadrant")) ? "先修结果，再回放过程" : "按象限归档即可");
        return out;
    }
}
```

```java
// test/test150/controller/OpsTrajectoryController.java —— 场景四 HTTP 面
package test.test150.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test150.service.OpsTrajectoryService;

/** 场景四 HTTP 面：/test150/ops/trajectory?fragile=true */
@RestController
@RequestMapping("/test150/ops")
public class OpsTrajectoryController {

    private final OpsTrajectoryService opsTrajectoryService;

    public OpsTrajectoryController(OpsTrajectoryService opsTrajectoryService) {
        this.opsTrajectoryService = opsTrajectoryService;
    }

    /**
     * fragile=true 回放"答对了但路径倒着走"的轨迹；默认回放标准轨迹。
     * 两者共用同一套评分器——差异全部来自轨迹本身，不来自评分标准。
     */
    @GetMapping("/trajectory")
    public Map<String, Object> trajectory(@RequestParam(name = "fragile", defaultValue = "false") boolean fragile) {
        if (fragile) {
            // 先修再倒查：结果可能对，过程是赌运气
            return opsTrajectoryService.evaluate("OPS-1931", true, true, List.of("REC-FIX", "REC-DIAG", "REC042"));
        }
        return opsTrajectoryService.evaluate("OPS-1931", true, false, List.of());
    }
}
```

**跑一遍——标准轨迹 vs 倒查轨迹**：

```bash
curl -s "http://localhost:$PORT/test150/ops/trajectory"
curl -s "http://localhost:$PORT/test150/ops/trajectory?fragile=true"
```

预期输出：

```text
{"caseId":"OPS-1931","expectedPath":["REC-LOG","REC-METRIC","REC-CONFIG","REC-DIAG","REC-FIX"],"actualPath":["REC-LOG","REC-METRIC","REC-CONFIG","REC-DIAG","REC-FIX"],"quadrant":"GOLDEN","resultCorrect":true,"orderOk":true,"stepOrderScore":1.0,"extraStepRatio":0.0,"extraSteps":[],"actionable":"按象限归档即可"}
{"caseId":"OPS-1931","expectedPath":["REC-LOG","REC-METRIC","REC-CONFIG","REC-DIAG","REC-FIX"],"actualPath":["REC-FIX","REC-DIAG","REC042"],"quadrant":"PROCESS_FRAGILE","resultCorrect":true,"orderOk":false,"stepOrderScore":0.0,"extraStepRatio":0.0,"extraSteps":[],"actionable":"结果对但过程偏——把标准路径写进 SOP，下个故障才不会靠运气"}
```

**怎么读这两行输出**：两行的 `resultCorrect` 都是 `true`——**只看结果的评估会给出同一个分数**；差异全在过程维度：标准轨迹 `stepOrderScore:1.0` → `GOLDEN`，倒查轨迹第一步就走偏，最长公共前缀为 0 → `stepOrderScore:0.0` → `PROCESS_FRAGILE`。`actionable` 把象限直接翻译成 SOP 动作。失败排查：`extraSteps` 恒为空而 `actualPath` 明显更长 → 检查实际路径是否只多在同前缀之后（多出来的步骤要落在期望序列长度之后才计入）。

❓ **一问自查**：为什么 `PROCESS_FRAGILE` 比 `BOTH_FAIL` 更危险？（判据：`BOTH_FAIL` 一眼就能被发现并回炉；`PROCESS_FRAGILE` 的结果分好看，会**掩盖过程缺陷**，直到遇到一个必须按路径查的故障才暴露——这就是 §9"只看准确率"反模式在企业里的样子——结果分掩盖了过程缺陷。）

---

### 8.7 场景五：营销文案 A/B——分流先于统计

**业务现场**：营销文案每天都在跑 A/B。两个坑：① **分流不粘性**——同一个用户反复来访被分到不同桶，看的不是同一版文案，实验数据全是噪音；② **显著性不判**——两版转化率差 2%，凭直觉就上线了 B 版。

**落点**：§6.1 A/B 测试架构（分桶）+ 双比例 z 检验（显著性）。

```java
// test/test150/service/CopyAbTestService.java —— 场景五:粘性分桶 + 双比例 z 检验
package test.test150.service;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;

import org.springframework.stereotype.Service;

/**
 * 场景五：营销文案 A/B 测试（§6.1）。
 *
 * <p>核心不是"怎么算显著性"，而是<b>分流对不对</b>：同一个用户反复来访必须进同一个桶，
 * 否则他一会看到 A 版一会看到 B 版，实验数据全是噪音。这里用 CRC32 哈希分桶实现
 * "粘性分流"，再用双比例 z 检验判定 B 版转化是否显著优于 A 版。</p>
 */
@Service
public class CopyAbTestService {

    private static final double Z_CRITICAL = 1.96;   // 95% 置信水平的双侧临界值

    /** 粘性分桶：用户 ID 哈希到 [0,100)，小于流量占比分到 B 桶 */
    public String bucketOf(String userId, int trafficPctForB) {
        CRC32 crc = new CRC32();
        crc.update(userId.getBytes(StandardCharsets.UTF_8));
        // 同一个 userId 永远得到同一个哈希 → 永远同一个桶（粘性分流）
        return (crc.getValue() % 100) < trafficPctForB ? "B" : "A";
    }

    /**
     * 双比例 z 检验：H0 = 两版转化率相同。
     * z = (pB - pA) / sqrt(pPooled × (1 - pPooled) × (1/nA + 1/nB))
     */
    public Map<String, Object> compare(int nA, int convA, int nB, int convB) {
        double pA = convA / (double) nA;
        double pB = convB / (double) nB;
        double pooled = (convA + convB) / (double) (nA + nB);   // 混合转化率：H0 假设两版同分布
        double se = Math.sqrt(pooled * (1 - pooled) * (1.0 / nA + 1.0 / nB));
        double z = se == 0 ? 0 : (pB - pA) / se;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversionA", round(pA));
        out.put("conversionB", round(pB));
        out.put("liftPct", round((pB - pA) / pA * 100));
        out.put("z", round(z));
        out.put("zCritical", Z_CRITICAL);
        out.put("significant", Math.abs(z) >= Z_CRITICAL);
        // 升级口径：显著且 B 更高才推全量；显著但 B 更低要回滚；不显著继续观察
        out.put("decision", Math.abs(z) < Z_CRITICAL ? "KEEP_RUNNING" : (z > 0 ? "SHIP_B" : "ROLLBACK"));
        return out;
    }

    private double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
```

```java
// test/test150/controller/CopyAbTestController.java —— 场景五 HTTP 面
package test.test150.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test150.service.CopyAbTestService;

/** 场景五 HTTP 面：/test150/copy/ab（默认实验读数）与 /test150/copy/bucket?u=... */
@RestController
@RequestMapping("/test150/copy")
public class CopyAbTestController {

    private final CopyAbTestService copyAbTestService;

    public CopyAbTestController(CopyAbTestService copyAbTestService) {
        this.copyAbTestService = copyAbTestService;
    }

    @GetMapping("/ab")
    public Map<String, Object> ab(@RequestParam(name = "nA", defaultValue = "1000") int nA,
                                  @RequestParam(name = "convA", defaultValue = "50") int convA,
                                  @RequestParam(name = "nB", defaultValue = "1000") int nB,
                                  @RequestParam(name = "convB", defaultValue = "72") int convB) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("experiment", "copy-2026-11");
        out.putAll(copyAbTestService.compare(nA, convA, nB, convB));
        return out;
    }

    /** 同一用户连查三次：必须三次同桶——粘性分流的可见出口 */
    @GetMapping("/bucket")
    public Map<String, Object> bucket(@RequestParam(name = "u", defaultValue = "user-42") String userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", userId);
        out.put("firstVisit", copyAbTestService.bucketOf(userId, 50));
        out.put("secondVisit", copyAbTestService.bucketOf(userId, 50));
        out.put("thirdVisit", copyAbTestService.bucketOf(userId, 50));
        return out;
    }
}
```

**跑一遍——显著 / 不显著 / 粘性分桶**：

```bash
curl -s "http://localhost:$PORT/test150/copy/ab"
curl -s "http://localhost:$PORT/test150/copy/ab?convB=51"
curl -s "http://localhost:$PORT/test150/copy/bucket"
curl -s -G "http://localhost:$PORT/test150/copy/bucket" --data-urlencode "u=user-7"
```

预期输出：

```text
{"experiment":"copy-2026-11","conversionA":0.05,"conversionB":0.072,"liftPct":44.0,"z":2.0555,"zCritical":1.96,"significant":true,"decision":"SHIP_B"}
{"experiment":"copy-2026-11","conversionA":0.05,"conversionB":0.051,"liftPct":2.0,"z":0.1021,"zCritical":1.96,"significant":false,"decision":"KEEP_RUNNING"}
{"userId":"user-42","firstVisit":"B","secondVisit":"B","thirdVisit":"B"}
{"userId":"user-7","firstVisit":"B","secondVisit":"B","thirdVisit":"B"}
```

**怎么读这四行输出**：第一行 B 版高出 44%、`z=2.0555 ≥ 1.96` → `SHIP_B`；第二行只高 2%、`z=0.1021` → `KEEP_RUNNING`（**不是"B 更好"**——差异落在噪音范围内）；第三、四行是不同用户各自连查三次——每人自己的三次稳定在同一个桶，这就是粘性分流（粘性=同一用户稳定，不是所有人同桶）。失败排查：`significant:true` 但 lift 很小 → 检查样本量是否被调大（样本越大越容易检出微小差异）；分桶三次不一致 → 分桶函数里混进了随机数或时间戳。

❓ **一问自查**：为什么"显著不等于值得上线"？（判据：z 检验回答的是"差异是否真实存在"，**不回答"差异是否值得承担切换成本"**——统计显著 + 产品判断（lift 幅度/维护成本/回归风险）两层都过才上线；反过来，`KEEP_RUNNING` 也不是"B 不好"，是"证据还不够"。）

---

### 8.8 场景六：回归门禁与评测集治理——门禁的输入必须是版本化资产

**业务现场**：每周都有新模型/新 Prompt 要上线。门禁要回答"能不能放行"，而这个问题只有在**评测集固定且可追溯**的前提下才有意义——评测集不版本化，门禁本身就是一次掷骰子（§7.1）。门禁三红线：通过率下限、相对旧版不得下降过多、badcase 集必须全过。

**落点**：§6.2 回归测试 + §7.1 版本化 + §7.2 badcase 入集。

```java
// test/test150/service/RegressionGateService.java —— 场景六:回归门禁三红线
package test.test150.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

/**
 * 场景六：回归门禁与评测集治理（§6.2/§7 一体的工程化形态）。
 *
 * <p>门禁三件事：<b>评测集版本化</b>（版本号 + 用例数是门禁的输入快照）、
 * <b>漂移对照</b>（新旧两版模型在同一评测集上的通过率差）、
 * <b>badcase 入集</b>（线上翻车的用例，下一次门禁必须能挡住）。</p>
 */
@Service
public class RegressionGateService {

    /** 门禁三条红线：通过率不得低于 0.85、相对旧版不得下降超过 2 个百分点、badcase 集必须 100% 通过 */
    private static final double MIN_PASS_RATE = 0.85;
    private static final double MAX_DROP = 0.02;

    private final Map<String, List<Boolean>> badCaseSet = new LinkedHashMap<>();

    public RegressionGateService() {
        // 评测集 v3：五个用例的"是否属于 badcase 集"向量，版本号固定便于对账
        badCaseSet.put("v3", List.of(true, true, true, true, true));
    }

    public Map<String, Object> gate(String candidateVersion, double oldPassRate, double newPassRate,
                                    List<Boolean> candidateResults) {
        List<Boolean> badcases = badCaseSet.get("v3");
        // 候选模型的通过向量里，badcase 对应的位置必须全部为 true
        boolean badcaseAllPass = true;
        for (int i = 0; i < badcases.size(); i++) {
            if (badcases.get(i) && !candidateResults.get(i)) {
                badcaseAllPass = false;
                break;
            }
        }
        boolean passRateOk = newPassRate >= MIN_PASS_RATE;
        boolean noDrop = (oldPassRate - newPassRate) <= MAX_DROP;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("evalSetVersion", "v3");
        out.put("caseCount", badcases.size());
        out.put("candidate", candidateVersion);
        out.put("oldPassRate", oldPassRate);
        out.put("newPassRate", newPassRate);
        out.put("passRateOk", passRateOk);
        out.put("noDrop", noDrop);
        out.put("badcaseAllPass", badcaseAllPass);
        // 三条红线全绿才放行；任何一条红，候选版本不许进灰度
        out.put("decision", passRateOk && noDrop && badcaseAllPass ? "ADMIT" : "BLOCK");
        return out;
    }
}
```

```java
// test/test150/controller/RegressionGateController.java —— 场景六 HTTP 面
package test.test150.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test150.service.RegressionGateService;

/** 场景六 HTTP 面：/test150/gate?version=...&newRate=0.9&badcaseFail=false */
@RestController
@RequestMapping("/test150/gate")
public class RegressionGateController {

    private final RegressionGateService regressionGateService;

    public RegressionGateController(RegressionGateService regressionGateService) {
        this.regressionGateService = regressionGateService;
    }

    @GetMapping
    public Map<String, Object> gate(@RequestParam(name = "version", defaultValue = "copy-model@2.4.0") String version,
                                    @RequestParam(name = "oldRate", defaultValue = "0.9") double oldRate,
                                    @RequestParam(name = "newRate", defaultValue = "0.9") double newRate,
                                    @RequestParam(name = "badcaseFail", defaultValue = "false") boolean badcaseFail) {
        // 通过向量：badcaseFail=false 时五个用例全过；true 时第 3 个用例翻红（badcase 集挡在门外）
        List<Boolean> results = badcaseFail ? List.of(true, true, false, true, true) : List.of(true, true, true, true, true);
        return regressionGateService.gate(version, oldRate, newRate, results);
    }
}
```

**跑一遍——放行 / badcase 挡门 / 通过率不达标**：

```bash
curl -s "http://localhost:$PORT/test150/gate"
curl -s "http://localhost:$PORT/test150/gate?badcaseFail=true"
curl -s "http://localhost:$PORT/test150/gate?newRate=0.8"
```

预期输出：

```text
{"evalSetVersion":"v3","caseCount":5,"candidate":"copy-model@2.4.0","oldPassRate":0.9,"newPassRate":0.9,"passRateOk":true,"noDrop":true,"badcaseAllPass":true,"decision":"ADMIT"}
{"evalSetVersion":"v3","caseCount":5,"candidate":"copy-model@2.4.0","oldPassRate":0.9,"newPassRate":0.9,"passRateOk":true,"noDrop":true,"badcaseAllPass":false,"decision":"BLOCK"}
{"evalSetVersion":"v3","caseCount":5,"candidate":"copy-model@2.4.0","oldPassRate":0.9,"newPassRate":0.8,"passRateOk":false,"noDrop":false,"badcaseAllPass":true,"decision":"BLOCK"}
```

**怎么读这三行输出**：三条红线在响应里**逐条可见**（`passRateOk` / `noDrop` / `badcaseAllPass`）——门禁拒绝时你能立刻说出是哪条挡的。第二行整体通过率与旧版持平，只有 badcase 用例翻红 → `badcaseAllPass:false` 单独挡门（这正是 §7.2"badcase 入集"的价值：**一个用例的失败就足以拦住一次发布**）。第三行两红一绿。失败排查：`decision:ADMIT` 但你不信 → 先查 `evalSetVersion` 与实际评测集版本是否一致。

❓ **一问自查**：为什么门禁必须报告"哪条红线挡的"，而不是只回一个 `BLOCK`？（判据：门禁的输出是**决策证据**——研发需要知道是哪条不达标才能定点修复；只回布尔值等于把"修复入口"藏起来，团队只能盲改再跑，发布周期被拉长。这也是 §9"无 ground truth"反模式的反面——门禁每一条判定都有可追溯的证据字段。）

---

### 8.9 与相邻机制的接口

| 本节的产出 | 交给谁 | 怎么接 |
|---|---|---|
| 质检/合规单条 verdict | 人工复核队列 | `verdict != PASS` 的样本入队，`missingRules` 直接当复核清单 |
| 反思循环的 `stopReason`/`rounds` | 成本核算与效果报表 | `PLATEAU`/`MAX_ROUNDS` 占比高 = 改稿策略有问题，不是学生的问题 |
| 轨迹四象限 | SOP 迭代 | `PROCESS_FRAGILE` 样本回放成 SOP 用例 |
| A/B 的 `decision` | [教程 15-架构师进阶/15-数据飞轮与持续改进](15-数据飞轮与持续改进.md) §7 灰度发布 | `SHIP_B` 进灰度、`KEEP_RUNNING` 继续采样、`ROLLBACK` 回滚 |
| 门禁 `decision` | 发布流水线 | `BLOCK` 直接拦在灰度之前，证据字段随流水线留档 |
| 全部评估结论 | [教程 15-架构师进阶/15-数据飞轮与持续改进](15-数据飞轮与持续改进.md) 的数据回流 | 评估集新增 badcase → 下一轮 Prompt/RAG/模型优化的输入 |

❓ **一问自查**：本节六个场景里，哪些是"评估"，哪些是"决策"？（判据：场景一/二/三是**评估**（产出 verdict/分数/停止原因），场景五/六是**决策**（产出 SHIP/ADMIT）；场景四是两者之间——四象限本身是评估，`actionable` 是决策。混淆两者会让"评估不准"与"决策不敢拍板"搅在一起，永远找不到根因。）

---

---


## 9. 评估的反模式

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


## 10. 适用场景与不适用场景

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


## 11. 本章总结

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

## 变更史

- **2026-11-18 企业级应用场景补充**：新增 §8 企业级应用场景（15 行行业速查总表〔电商客服质检/金融理财合规/教育作文批改/运维故障诊断/营销文案实验/平台模型门禁/医疗病历摘要/保险理赔话术/招聘AI初筛/政务问答热线/软件代码助手/裁判稳定性/线上监控/反模式自检/评测成本〕+ 6 个重点场景 test150 demo 工程〔包根 test.test150，Boot 单工程两次冷启（63139/63159）18 条输出逐字节一致，零真实 LLM——场景一客服质检：内置 RelevancyEvaluator（真实执行）判切题 + 自研 ChecklistEvaluator 五条服务规范双闸，合格回答双绿、敷衍回答 missingRules 逐条点名；场景二理财合规：内置 FactCheckingEvaluator 做 claim 对 document 的事实验证，三类答案产出 PASS/FACT_REVIEW/COMPLIANCE_REVIEW 三条路由；场景三作文反思循环：QUALITY_GATE/PLATEAU/MAX_ROUNDS 三个停止条件分别用默认稿、stuck 空转、stuck+plateau=false 三路可见；场景四运维轨迹：同一 resultCorrect 下 GOLDEN 与 PROCESS_FRAGILE 的 stepOrderScore 0.0 对照；场景五营销 A/B：双比例 z 检验 SHIP_B/KEEP_RUNNING 两档 + CRC32 粘性分桶同用户三次同桶；场景六回归门禁：ADMIT/两条 BLOCK 分别由三条红线挡下〕）；**实证沉淀（javap + sources 双证）**：① RelevancyEvaluator/FactCheckingEvaluator 在 spring-ai-client-chat 的 org.springframework.ai.chat.evaluation 包（Evaluator 契约在 spring-ai-commons 的 org.springframework.ai.evaluation）——旧口径"Evaluator API 无源码实证"由此补齐；② 两个内置评估器都只认回包 strip() 后整串 equalsIgnoreCase("yes")，其余一律不通过——写裁判桩必须回一个词；③ FactCheckingEvaluator 提示词走 userSpec.text(...).param(...) 文本渲染而非 PromptTemplate，桩可直接读到 Document/Claim 原文；④ EvaluationRequest 三构造器 + EvaluationResponse 双构造器全签名；⑤ 桩装配纪律：yaml 排除 OpenAiChatAutoConfiguration + 容器仅一个 FakeChatModel + ChatClient.builder(桩) 反复 build 复用（builder.build() 不改内部状态）。18 java 块 + pom + yaml 与 /tmp/test150 盘上文件逐字节一致（20/20 MATCH），18 条输出与实跑记录逐字节一致；结构自检 0 发现 + mermaid 全夹 0 阻断；插入位置 = 原 §8 之前，原 §8/§9/§10 顺移 §9/§10/§11（篇内 §8 反模式三处自引同步改 §9，全库外部对本篇 § 锚最大 §7.4 零受累）；篇尾补建变更史（10 篇原无）。**顺带修正**：§7.1 一处「反模式 §8」改指顺移后的 §9（原 §8 现为场景节）。
