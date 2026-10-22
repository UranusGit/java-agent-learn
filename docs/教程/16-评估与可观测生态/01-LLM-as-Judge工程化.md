# LLM-as-Judge 工程化

> **定位**：把"用 LLM 评 LLM"从玄学变成工程——裁判的偏差分类与校准方法、pointwise vs pairwise 两种范式、多采样投票、裁判 Prompt 模板设计、裁判的成本与延迟账、以及 Java/Spring 侧的裁判服务化管道。本文是 [教程 15-架构师进阶/10-自我反思与Agent评估 §3.3]、[教程 15-架构师进阶/15-数据飞轮与持续改进 §5.3] 的下钻层，与 [教程 16-评估与可观测生态/00-Langfuse与Ragas集成]（工具生态侧）互补。
>
> **读者画像**：要为 Agent 平台搭离线评估流水线、被"裁判打分忽高忽低"困扰的工程师；需要向管理层解释"这个分数可信吗"的架构师。
>
> **前置阅读**：[教程 15-架构师进阶/10-自我反思与Agent评估]；[教程 15-架构师进阶/15-数据飞轮与持续改进 §5]（飞轮里裁判的位置）。
>
> **版本基准**：方法论文献为通用结论（2023-2026 社区共识），实现基于本体系技术栈（Spring Boot 4.1 / WebFlux）。


## 1. 为什么需要裁判，以及它的可信度公式

> 分工提示：Spring AI 内置 Evaluator（RelevancyEvaluator/FactCheckingEvaluator——YES/NO 解析协议的那对）的 API 规格正本在 [教程 05-SpringAI核心机制/15-评估测试Evaluation]；本文讲「评委模型怎么选、判分提示怎么写、一致性怎么校准」的方法论层，两者配套使用。

人工评估慢且贵（一条对话人工评分 1~5 分钟），规则评估只覆盖可枚举维度（长度/格式/关键词）——LLM 裁判填补中间地带。但**裁判分数只有在被校准后才是指标，否则只是另一个 LLM 的意见**：

```
裁判可信度 = 与人工标注的一致性 × 抗偏差设计 × 成本可负担性
```

三条全部可工程化，对应本文 §2/§3/§5。

## 2. 偏差分类与对抗设计

社区实证的四类主要偏差（MT-Bench/Chatbot Arena 时代以来反复验证）：

| 偏差 | 表现 | 对抗手段 |
|------|------|---------|
| **位置偏差** | 倾向选"第一个"或"第二个"答案 | pairwise 时**交换顺序评两次**，两次结论不一致记平局 |
| **长度偏差** | 更长 = 更好（verbosity bias） | rubric 显式声明"长度不是质量"；引用原文比对而非印象 |
| **自我偏好** | 偏爱与自己同家族模型的输出 | 裁判模型与被评模型异构（DeepSeek 被评、异构家族裁判） |
| **自偏好（self-preference）** | 偏爱与自己**风格相近、"像自己会写"**的答案——比"同家族"更细一层：换了异构家族裁判，只要候选答案的文风贴近裁判自己的产出习惯，仍会被偏爱 | 裁判模型≠被评模型只是底线，还需盲评去标识（隐去模型名/来源标记）再评；多裁判交叉稀释单一风格偏好 |
| **权威偏差** | 偏爱看起来权威/自信的回答（笃定语气、术语堆叠、引用格式），与内容对错无关 | 盲评：隐藏回答来源（模型名/长度/风格标记）再评；rubric 要求"论断需可验证" |
| **评分漂移** | 同一答案不同次评分差 1-2 分 | 量表从 1-10 收窄到 1-3/1-5；或改 pairwise；多次采样投票（§4） |

> 自偏好的定量证据（[Self-Preference Bias in LLM-as-a-Judge, arXiv 2410.21819](https://arxiv.org/abs/2410.21819)）：GPT-4 裁判的自偏好分高达 0.520（八个受测模型中最高），且根因被定位为**困惑度**——裁判偏爱自己"读着熟悉"（低困惑度）的文本，**与答案是否真出自它自己无关**。这解释了为什么"换异构家族裁判"不能根治：风格熟悉度靠换家族消不掉，盲评去标识 + 多裁判交叉才是现实解。

工程铁律：**每条偏差都要有对应设计或已知代价声明**——评审时"我们用了 LLM 裁判"必须能答出"位置偏差怎么处理的"。

## 3. 校准：让裁判分数变成指标

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    CAL["校准集：N≥100 条<br/>（分层抽样自生产流量）"]
    HU["人工标注<br/>（双人独立+仲裁）"]
    JU["同批 LLM 裁判评分"]
    AGREE{"一致性检验"}
    AGREE -->|"kappa ≥ 0.6"| PASS["裁判可用于<br/>日常回归评估"]
    AGREE -->|"kappa 低于 0.6"| FIX["迭代 rubric/Prompt<br/>或换裁判模型"]
    FIX --> JU
    PASS --> MON["运行期漂移监控：<br/>每周抽检 30 条 vs 人工"]

    style PASS fill:#c8e6c9
    style FIX fill:#ffcdd2
```

- **一致性指标用 Cohen's kappa**（而非裸一致率——50/50 猜也能对一半）：kappa ≥ 0.6 视为可用，≥ 0.8 良好；pairwise 用胜率一致性。
- **校准集分层**：按租户/任务类型/难度分层抽样，别只拿好答的样本（[教程 16-评估与可观测生态/02-评估数据集管理与版本化] 的金标集正是它）。
- **漂移监控**：裁判模型一旦更换（供应商静默更新，[教程 11-企业级架构主干/10-灰度发布与版本管理] 的模型漂移议题）需重新校准——把"裁判版本"记录进评估结果（§6 数据模型）。
- **抽检的执行方法论**：校准集的人工标注与运行期"每周 30 条 vs 人工"不是随手抓人评——抽样框怎么框（时间窗 × 版本 × 业务切片，灰度期版本混样是归因污染）、抽多少才敢说话（零不合格推断口径）、抽检结果怎么回流校准集，见 [教程 16-评估与可观测生态/04-标注平台与人工质检运营 §4]。

## 4. 两种范式与多采样投票

| 范式 | 问法 | 输出 | 适用 |
|------|------|------|------|
| **pointwise** | "这个回答按 rubric 打 1-5 分" | 绝对分 | 基线追踪、回归门槛（可与历史比） |
| **pairwise** | "A 和 B 哪个更好？" | 相对胜负 | A/B 对比、新旧 Prompt/模型对比（更可靠但 2 倍样本） |
| 组合 | pointwise 筛 + pairwise 决胜 | — | 大规模初筛 + 关键对决 |

**多采样投票（self-consistency 的裁判版）**：同一裁决采 3/5/7 次（temperature>0），取多数——显著压评分漂移，代价是线性成本。经验组合：pointwise 单次打分做全量回归门槛 + pairwise 双序（正反各一次）三采样做发布决策。

位置偏差还有一个**省钱变体**：预算撑不起双序 × 多采样时，至少**随机化展示顺序**——用 `ThreadLocalRandom.current().nextBoolean()` 决定 A/B 谁先进 Prompt，解析时再按翻转关系映射回真实胜者。单次随机期望无偏（不会系统性偏袒先手），代价是方差比双序大；"随机化 + 多数投票"是两者之间的中间档。

把位置偏差的对抗手段排成**校准三档阶梯**，按预算逐档升级：

1. **第一档·随机化**（上文省钱变体）：单次随机期望无偏，方差大——预算最紧时的底线。
2. **第二档·双序评两次**（§2 表格）：正反两序各评一次、结论不一致记平局——偏差直接对消，成本 ×2。
3. **第三档·校准式评审（进阶档）**：Wang et al. 2023（[Large Language Models are not Fair Evaluators](https://arxiv.org/abs/2305.17926)，FairEval）把对抗升级为三种系统化校准——**平衡位置校准**（balanced position：两序结果按位置平衡聚合，而非简单记平局，是第二档的正式化）、**多证据校准**（multi-evidence：先让裁判产出多条评估证据、证据齐了才下结论——§5"先理由后分数"的多证据强化版）、**人工介入校准**（human-in-the-loop：用人工标注探测裁判与人类偏好的对齐区间，只在对齐区间内采信裁判分——§3 kappa 校准思路的运行期延伸）。

第三档不是终点：2025-2026 的后续研究（[Evaluating Scoring Bias in LLM-as-a-Judge](https://arxiv.org/abs/2506.22316)，DASFAA 2026）发现 **pointwise 评分 Prompt 自身也会被带偏**——rubric 条目的排列顺序、分值档位的编号、参考答案里附带的分数，三者都会系统性移动打分。落到 §5 的模板设计上就是三条零成本纪律：rubric 条目顺序固定（或随机化）、档位编号中性化、参考答案不带分值。

## 5. 裁判 Prompt 模板（结构化输出落地）

```java
// 裁判请求——结构化输出（教程 03-WebFlux与响应式编程/03-Sinks详解），判据（rubric）显式注入
record Verdict(
    int score,                    // 1-5
    String rationale,             // 必须先写理由再给分（CoT 提升 judge 质量）
    List<String> rubricHits,      // 命中了哪些判据条目
    List<String> citationGaps     // 引用缺失（RAG 忠实度维度）
) {}

JudgePrompt prompt = JudgePrompt.builder()
    .rubric(rubricStore.active())          // 判据版本化管理（§6）
    .question(item.input())
    .reference(item.expectedOutput())      // 金标参考（有则评 correctness，无则只评 quality）
    .candidate(item.actualOutput())
    .scoringAnchors(ANCHORS_1_TO_5)        // 每档的锚定描述（压漂移）
    .build();
```

> ⚠ **实证警示（铁律 0 / javap 口径）**：`JudgePrompt` 及其 builder **不是 Spring AI 2.0.0 的真实 API**——上块为概念代码，只演示裁判请求的字段组织。真实的结构化输出落点是 `ChatClient` 调用链的 `entity(...)`：`chatClient.prompt().system(rubric 指令).user(候选答案).call().entity(Verdict.class)`，由框架把模型输出直接绑定为 `Verdict` record。规格如下表。

**`entity(...)` 规格表（Spring AI 2.0.0，javap 实证于 spring-ai-client-chat-2.0.0.jar；六个重载全部只在 `CallResponseSpec` 上）**：

| 重载签名 | 参数 | 返回值 | 适用 |
|---------|------|--------|------|
| `<T> T entity(Class<T> type)` | 目标 record/POJO 类型 | 绑定后的 `T` 实例 | 最常用：record 直绑（裁判 Verdict 场景） |
| `<T> T entity(Class<T>, Consumer<EntityParamSpec>)` | 同上 + schema 定制器 | `T` | 需微调发给模型的结构化 schema |
| `<T> T entity(StructuredOutputConverter<T>)` | 自带转换器（自控格式与解析） | `T` | 非默认 JSON 格式 |
| `<T> T entity(StructuredOutputConverter<T>, Consumer<EntityParamSpec>)` | 转换器 + schema 定制 | `T` | 两者皆需 |
| `<T> T entity(ParameterizedTypeReference<T>)` | 泛型类型引用（如 `List<Verdict>`） | `T` | 集合/泛型绑定 |
| `<T> T entity(ParameterizedTypeReference<T>, Consumer<EntityParamSpec>)` | 泛型 + schema 定制 | `T` | 集合/泛型 + 定制 |

错误处理：模型输出无法按目标类型解析时抛非受检异常（转换层包装）——裁判管道对单条样本要捕获降级为"该条裁判失败"，不能让一条毒样本炸掉整批评测。

模板设计四要点：**先理由后分数**（rationale 字段在前）；**锚定描述**（"3 分 = 部分正确但有关键遗漏"）比裸数字稳定；**判据条目化**（rubricHits 可审计）；**参考答案可选**（无参考时改评 helpfulness/coherence，并在结果里区分维度——混合口径是常见事故）。

**Spring AI 2.0.0 自带的裁判基件（javap 实证）**——§6 自建管道之外，框架内置了两个现成裁判类，适合起步与冒烟（基础案例）：

| API | 签名（javap 实证） | 说明 |
|-----|-------------------|------|
| `Evaluator`（接口，spring-ai-commons，`org.springframework.ai.evaluation`） | `EvaluationResponse evaluate(EvaluationRequest)`；另有 default `doGetSupportingData(EvaluationRequest)` | 唯一抽象方法，自研裁判实现它即可接入统一契约 |
| `EvaluationRequest` | 构造器 ×3：`(String userText, String responseContent)` / `(List<Document> dataList, String responseContent)` / `(String userText, List<Document> dataList, String responseContent)`；getter：`getUserText()` / `getDataList()` / `getResponseContent()` | 检索场景用带 `dataList` 的重载，纯质量评用两参重载 |
| `EvaluationResponse` | `isPass()` / `getScore()`（float）/ `getFeedback()` / `getMetadata()`；构造器 ×2：`(boolean, float, String, Map)` 全参 / `(boolean, String, Map)` 无分值 | 裁判结论的统一载体 |
| `RelevancyEvaluator`（**spring-ai-client-chat，包路径 `org.springframework.ai.chat.evaluation`**） | 构造 `(ChatClient.Builder)`；静态 `builder()`，Builder 链：`chatClientBuilder(...)` / `promptTemplate(...)` / `build()` | 评"回答是否切题于检索数据"——相关性维度；注意实现类与接口**不同包**，import 别想当然 |
| `FactCheckingEvaluator`（同包） | protected 构造；静态 `forBespokeMinicheck(ChatClient.Builder)` 与 `builder(ChatClient.Builder)` | 评"陈述是否被检索内容支持"——忠实度维度，内置 Minicheck 判别式 Prompt |

```java
// 基础案例：RelevancyEvaluator 最小用法（Spring AI 2.0.0，javap 实证）
Evaluator evaluator = RelevancyEvaluator.builder()
        .chatClientBuilder(chatClientBuilder)   // 裁判用的 ChatClient.Builder
        .build();
EvaluationResponse verdict = evaluator.evaluate(
        new EvaluationRequest(question, List.of(retrievedDocs), answer));
// verdict.isPass() / verdict.getScore() / verdict.getFeedback()
```

内置类的边界恰好是 §6 自建管道的存在理由：双序评两次、多采样投票、rubric 版本化、裁判成本记账这些偏差对抗能力内置类都没有——**生产评估用 §6 管道，内置类适合快速起步、冒烟验证与"相关性/忠实度"两个标准维度的低成本回归**（经典案例即 §6）。

## 6. 裁判服务化：Java 管道

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    Q[("评估任务队列<br/>（Kafka: eval.jobs）")]
    W["裁判 Worker（消费组）<br/>逐条/成对构造 JudgePrompt"]
    J["裁判模型调用<br/>（与被评模型异构路由）"]
    S["结果落库<br/>score/rationale/rubric 版本/裁判版本"]
    V["聚合视图<br/>按数据集版本/变体聚合"]
    Q --> W --> J --> S --> V

    style J fill:#fff9c4
```

实现纪律（全部呼应既有机制）：裁判调用本身套 Observation（裁判成本/延迟进 [教程 11-企业级架构主干/08-成本治理与Token计量] 成本账——**裁判 Token 是评估预算的大头**，全量回归一次可能比一天生产流量还贵）；判据（rubric）与裁判模型版本记进每条结果——可复现性是评估系统的第一属性；管道与 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念] 事件骨干同构（消费组扩缩容、DLT 处理毒样本）；失败样本进人工仲裁队列（裁判不确定的边界正是金标集的增量来源——飞轮闭环，[教程 15-架构师进阶/15-数据飞轮与持续改进]）。

## 7. 裁判的适用与不适用

### 适用场景

- 回归门槛：新 Prompt/模型上线前的全量离线对比（pointwise）
- 发布决策：新旧版本 pairwise + 双序 + 多采样
- 长文本/开放性任务的规模化评估（规则评不了的那部分）

### 不适用场景

- 可精确断言的任务（代码编译过没有/答案是不是 42）——**单元断言优先**，裁判是兜底不是万能闸
- 高风险合规结论（金融建议对错）——裁判只能做初筛，终审在人（HITL，[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）
- 裁判与被评同家族且无法换——自我偏好偏差无解时，至少在报告里声明该局限

## 8. 常见误区与反模式

1. **1-10 分 + 单次采样**——漂移大到回归门槛失去意义；收窄量表+多采样。
2. **拿裁判分数当 KPI 对外承诺**——它是相对指标（相对 rubric/裁判版本），版本变更即不可比。
3. **校准一次用一年**——裁判模型静默更新后漂移无声发生；周期抽检是运维项。
4. **pairwise 只评一次**——位置偏差未消除；双序是底线。
5. **裁判成本不进预算**——评估洪峰把 API 配额打穿影响生产（隔离 Key 池，[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §5]）。

## 9. 总结

LLM-as-Judge 工程化 = **偏差对抗（双序/异构/锚定）+ 校准（kappa 对人工，漂移周期抽检）+ 范式选择（pointwise 门槛 / pairwise 决胜）+ 服务化（版本可复现、成本进账、边界进金标）**。它接在 [教程 15-架构师进阶/10-自我反思与Agent评估] 的评估框架与 [教程 15-架构师进阶/15-数据飞轮与持续改进] 的飞轮之间，把"分数"变成可运营的指标。下一篇讲它的地基——数据：[教程 16-评估与可观测生态/02-评估数据集管理与版本化]。

### 合上书自测

1. `entity(...)` 的六个重载全部挂在哪个接口上？要把裁判输出绑定为 `List<Verdict>` 该用哪个重载？
2. `RelevancyEvaluator` 与 `FactCheckingEvaluator` 各评什么维度？它们在哪个 jar 的哪个包（注意与 `Evaluator` 接口不同包）？
3. `EvaluationRequest` 的三个构造器怎么选？评"检索相关性"与评"纯回答质量"分别用哪个？
4. 位置偏差与自我偏好偏差的对抗手段分别是什么？为什么 pairwise 只评一次等于没消偏差？
5. 裁判可信度公式的三个因子是什么？kappa 门槛是多少、为什么裸一致率不行？
6. 校准三档阶梯的三档分别是什么、各付出什么代价？为什么"换异构家族裁判"消不掉自偏好（提示：根因在困惑度）？

**外部来源**：[Judging LLM-as-a-Judge with MT-Bench and Chatbot Arena (Zheng et al., 2023)](https://arxiv.org/abs/2306.05685) · [G-Eval (Liu et al., 2023)](https://arxiv.org/abs/2303.16634) · [Cohen's kappa (Wikipedia)](https://en.wikipedia.org/wiki/Cohen%27s_kappa) · [Langfuse LLM-as-Judge](https://langfuse.com/docs/scores/llm-as-judge) · [Self-Preference Bias in LLM-as-a-Judge (Wataoka et al., 2024)](https://arxiv.org/abs/2410.21819) · [Large Language Models are not Fair Evaluators (Wang et al., 2023)](https://arxiv.org/abs/2305.17926) · [Evaluating Scoring Bias in LLM-as-a-Judge (Li et al., 2025)](https://arxiv.org/abs/2506.22316)
