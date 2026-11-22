# 评估与可观测生态集成（Langfuse / Ragas / OpenLLMetry）

> **定位**：本文是对 [教程 15-架构师进阶/10-自我反思与Agent评估] 与 [教程 15-架构师进阶/15-数据飞轮与持续改进] 的深入展开——自研评估之外，业界事实标准工具（Langfuse/Ragas/promptfoo/OpenLLMetry）与 Spring AI Observation 的集成方式，以及"自研 vs 采用"的选型。§3.2-§3.6 进一步给出 RAGAS 四指标的精确口径、四象限联合判读、业务基线建设与 Java 侧导出管道。读者画像：要搭建评估闭环但不想全手写的团队。前置阅读：[教程 11-企业级架构主干/04-工具执行可观测与审计 §评估体系]、[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §OTel 集成]。


## 1. 自研 vs 采用：先回答选型问题

本体系教程 15-架构师进阶/10-自我反思与Agent评估 的手写评估（学习价值），生产选型的对照：

| 维度 | 自研 | Langfuse（观测+评估平台） | Ragas（RAG 评估库） | promptfoo（提示词评估） |
|------|------|--------------------------|--------------------|------------------------|
| 定位 | 完全控制 | Trace/数据集/评估一体 | RAG 专项指标 | 提示词回归测试 |
| 与 Spring 集成 | - | OTLP/OpenAI 兼容代理 | 侧车进程（Python） | CLI/CI 集成 |
| 何时用 | 特殊指标/强合规 | 需要可观测+评估闭环平台 | RAG 深度指标 | Prompt 变更防回归 |
| 代价 | 维护成本 | 引入外部平台 | Python 侧车 | - |

**主流组合**：Spring AI + OpenLLMetry OTel 导出 → Langfuse（观测与数据集）+ Ragas（RAG 离线指标）+ promptfoo（CI 回归）——三层各司其职，全开源可自托管（合规敏感场景的关键）。

## 2. OpenLLMetry / OTel：数据怎么流出去

Spring AI 原生 Observation 已经产出 gen_ai 语义约定的 Span（[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §gen_ai]）。接 Langfuse 只需把 OTLP 指到它（或经 OTel Collector 转发）：

```yaml
# 需在 pom.xml 中添加依赖（OTel 导出器）后配置导出端点
otel:
  exporter:
    otlp:
      endpoint: http://langfuse:3000/otel   # Langfuse 的 OTLP/HTTP 入口
  traces:
    exporter: otlp
# 预期效果: ChatClient/ChatModel/Tool/VectorStore 的 Span 树(教程 03-WebFlux与响应式编程/06-线程模型与调度器)
#          直接出现在 Langfuse 的 Trace 视图中——零代码改动
```

**Trace 关联会话与用户**（Langfuse 数据集质量的关键）：Span 的 session.id/user.id 属性从业务上下文注入（Baggage 传播，[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §Baggage]）。

### 2.5 Langfuse 的核心对象模型（照着它组织评估数据）

用 Langfuse 前先认识它的四个对象——你的数据组织方式将永久围绕它们（官方文档口径，未逐字段 javap 实证，版本演进以官网为准）：

| 对象 | 是什么 | 与本体系概念的对应 |
|------|--------|-------------------|
| **Trace** | 一次完整的请求旅程（根对象） | 一次 Agent 对话/一次任务执行——13 夹观测里的一个 trace |
| **Observation** | trace 内的一步（span：LLM 调用/工具/检索） | 13 夹的 span——Langfuse 复用 OpenTelemetry 的父子结构 |
| **Score** | 挂在 trace/observation 上的评分 | 人工标注分、LLM-as-Judge 分、线上用户反馈——评估数据的载体 |
| **Dataset / DatasetItem / DatasetRun** | 数据集与跑批记录 | 16 夹 02 篇的评估数据集——每次回归跑批是一个 Run |

自托管最小部署（docker-compose 形态，**需引入依赖**：Langfuse Server + Postgres；学习态资源占用约 1-2GB 内存）：

```bash
git clone https://github.com/langfuse/langfuse.git && cd langfuse
docker compose up -d      # 起 server:3000 + postgres;浏览器开 http://localhost:3000 注册
```

数据量级的账（决定要不要自托管）：万级月请求的团队，trace+observation 数据约 1-10GB/月——Postgres 单实例可扛；上去到百万级时再考虑 Langfuse Cloud 或拆库。**评测数据（Score/Dataset）与业务 trace 分库**是它的默认设计，正好接住 02 篇「金标资产防污染」的纪律。

### 2.6 Langfuse 自身的成本治理：观测也是要花钱的

LLM 应用的观测成本会被习惯性忽略——trace 里存着完整 Prompt/Completion 文本（可能带图片 base64），存储增长是 token 增长的直接函数。三个治理旋钮：

| 旋钮 | 机制 | 判据 |
|------|------|------|
| **采样** | OTel 侧按比例导出（parent-based traceidratio），而非全量 | 排障期全量、稳态期 10-20%——但**负反馈命中的会话必须 100% 保留**（采样与反馈标记联动，否则评估集失去最值钱的负样本） |
| **保留期分级** | 生产 trace 30 天滚动清理，评估资产（Score/Dataset/金标）永不过期 | 与 [教程 11-企业级架构主干/06-历史记录持久化与合规 §6.2] 的留存矩阵对齐——trace 是运维数据按运维期留，评测资产是资产按资产管 |
| **大字段剥离** | 图片 base64/超长工具返回在导出前截断或落对象存储换引用 | trace 单条超 1MB 的逐条治理——观测库塞满大字段后查询性能雪崩，症状是"Langfuse 越用越卡" |

## 3. Ragas：RAG 专项指标（侧车形态）

Java 生态没有 Ragas 等价物（RAG 评估的 Python 垄断区）。集成形态是**侧车进程**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    SA["Spring AI 应用"] -->|"① 导出评估集<br/>(question/retrieved/answer/ground_truth)"| JSON["评估数据集(JSONL)"]
    JSON --> RG["Ragas 侧车<br/>(Python, CI 或定时任务)"]
    RG -->|"② 指标: faithfulness/<br/>answer_relevancy/context_precision/<br/>context_recall"| RES["指标报告"]
    RES -->|"③ 回流"| LF["Langfuse/仪表板<br/>数据飞轮的评估输入(教程 15-架构师进阶/15-数据飞轮与持续改进)"]
```

**四个核心指标的业务含义**（选型必背）：

| 指标 | 测什么 | 什么问题会暴露 |
|------|--------|---------------|
| faithfulness | 答案是否忠于检索内容 | 幻觉（答案编造） |
| context_precision | 检索内容的相关度排序 | 检索质量/重排失效 |
| context_recall | 该检到的是否检到 | 知识库覆盖缺口 |
| answer_relevancy | 答案与问题的相关性 | 答非所问/提示词漂移 |

### 3.1 Ragas 落地前的三个工程质疑（架构师必答）

Ragas 指标表看起来开箱即用，落地前把三个质疑过一遍，避免"评估跑分很热闹、结论不可信"：

1. **它的指标是 LLM-as-Judge 实现**——faithfulness/context_precision 每条都要 LLM 打分：judge 自身的偏差会原样进入指标（判别 prompt 过敏 → faithfulness 系统性偏低）。校准方法：抽 20-30 条人工判一遍，与 Ragas 分数对比一致率，<80% 先调 judge prompt 再用（方法正本见 [教程 16-评估与可观测生态/01-LLM-as-Judge工程化]）
2. **分数波动与显著性**——LLM 打分有随机性：同一批数据跑两遍分数差 ±2 个点是常态。回归判定不能用"分数降了"——用 [教程 16-评估与可观测生态/03-在线实验与AB统计] 的显著性口径，或固定 seed + 多数投票压波动
3. **与自建评估的分工**——Ragas 是"快速起步的通用尺"（上线首周就有分数看），自建评估集（[教程 16-评估与可观测生态/02-评估数据集管理与版本化]）才是"业务的精准尺"。判据：Ragas 分数用于横向看趋势与报警，业务验收结论只用自建金标集出——**通用尺不许出验收结论**

### 3.2 四指标的精确口径：RAGAS 到底在算什么

> 口径来源：[Ragas 官方指标文档](https://docs.ragas.io/en/stable/concepts/metrics/available_metrics/) 的 faithfulness / answer_relevance / context_precision / context_recall 四页（2026-10 实抓原文）。Ragas 正处于新旧 API 交替期，字段名有 legacy 与新 collections 两套，差异见 §3.5。

**faithfulness（忠实度）**——度量答案中的每条 claim（可独立判断真假的陈述）能否由检索上下文支持。官方定义："A response is considered faithful if all its claims can be supported by the retrieved context." 计算思路：答案拆 claim → 逐条判断是否被 context 支持 → **支持数 ÷ claim 总数**（0~1）。需要输入：`user_input`、`response`、`retrieved_contexts`（不需要 ground truth）。常见误读：**高分 ≠ 答对**——它只检查"答案是否忠于拿到的上下文"，上下文本身错误时，答案可以既忠实又错误（忠实地复述了错误文档）；它衡量生成层对检索层的服从度，事实正确性要靠 answer correctness 或人工金标。边界：答案无 claim 可拆（空答案/纯拒答）时指标无定义或退化，具体返回值以实现版本为准（待核对，接门禁前用固定样本实测一次）。

**answer_relevancy（答案相关性）**——度量答案是否直接回应用户意图。官方强调它 "focuses on how well the answer matches the intent of the question, without evaluating factual accuracy"，并会惩罚不完整或含多余细节的答案。计算思路：由答案**反向生成 N 个问题**（默认 N=3，由 `strictness` 参数控制）→ 每个生成问题与原问题算 embedding 余弦相似度 → 取平均。需要输入：`user_input`、`response`，以及 embedding 模型——**它不是纯 LLM 指标**，embedding 模型换版本分数不可比。常见误读：① 短答案/拒答失真——"我不知道"反推不出与原问题同向的问题，低分不代表"答非所问"，可能只是信息量不足；② 不查事实对错，流畅但错误的答案可以很"相关"；③ 余弦相似度理论范围 -1~1，官方注明分数不保证落在 0~1。

**context_precision（上下文精确率）**——度量检索器"把相关 chunk 排到前面"的能力，官方定义落在 rank 上。计算思路：对每个名次 k 算 `Precision@k`（前 k 个中相关数 ÷ k），按第 k 位是否相关（`v_k ∈ {0,1}`）加权求和，再除以 top-K 中相关项总数：`Σ_{k=1..K}(Precision@k × v_k) ÷ (top-K 相关项总数)`。需要输入：`user_input`、`retrieved_contexts`，以及 `reference`（有参考答案版）或 `response`（无参考答案版 `ContextUtilization`）；相关性可由 LLM、非 LLM 相似度或文档 ID 金标判定。常见误读：① **它量的是排序质量，不是"上下文对不对"**——全部相关但顺序乱会掉分，只有一条相关但排第一仍可得满分；② 对头部位置敏感：官方示例中无关 chunk 从第 2 位挪到第 1 位，分数从 1.0 掉到 0.5；③ 与 recall 正交，precision 高不代表没漏。边界：top-K 内无任何相关项时分母为零、公式无定义，实现层返回值需实测（待核对）。

**context_recall（上下文召回率）**——度量标准答案所需信息是否都出现在检索上下文里，官方称 "recall is about not missing anything important"。计算思路：把 `reference` 拆成 claims → 逐条判断能否归因于 `retrieved_contexts` → **可归因数 ÷ reference claim 总数**。需要输入：`user_input`、`retrieved_contexts`、`reference`（**必须有 ground truth**，无金标答案算不了）。常见误读：① 它评的是"相对于这份参考答案"的召回，不是知识库绝对覆盖率——参考答案本身漏掉的信息不计入分母，高分不代表知识库完整；② reference 质量决定分数上限；③ 它不关心答案怎么写，只关心检索有没有给到料。

| 指标 | 需要问题 | 需要答案 | 需要上下文 | 需要参考答案 | 额外依赖 |
|------|:---:|:---:|:---:|:---:|------|
| faithfulness | ✓ | ✓ | ✓ | — | LLM 判官 |
| answer_relevancy | ✓ | ✓ | — | — | LLM 生成问题 + embedding |
| context_precision | ✓ | 无参考版需要 | ✓ | 有/无两版 | LLM 判官（或 ID/非 LLM 版本） |
| context_recall | ✓ | — | ✓ | ✓ | LLM 判官 |

### 3.3 四象限联合判读：单指标只会告诉你"哪里疼"

四个数分开看全是 0~1 的分数，合起来看才构成"检索问题还是生成问题"的归因。先按下面的决策路径分诊：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    R["RAG 指标异常"] --> Q1{"context_recall 低？"}
    Q1 -->|"是"| Q2{"context_precision 高？"}
    Q2 -->|"是"| A["排得准但漏检<br/>召回端缺口"]
    Q2 -->|"否"| B["又漏又乱<br/>检索/重排双修"]
    Q1 -->|"否"| Q3{"faithfulness 低？"}
    Q3 -->|"是"| C["有料但胡说<br/>生成层失守"]
    Q3 -->|"否"| Q4{"answer_relevancy 低？"}
    Q4 -->|"是"| D["答非所问<br/>意图/Prompt 漂移"]
    Q4 -->|"否"| E["四指标健康<br/>转看过程评估与业务指标"]
```

| 指标组合 | 症状 | 病灶 | 本教程去哪篇修 |
|---------|------|------|---------------|
| faithfulness 高 + context_recall 低 | 答案忠实但没答到点上 | 检索漏检 / 知识库覆盖缺口 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG]、[教程 15-架构师进阶/06-索引与检索工程深度] |
| faithfulness 低 + context_recall 高 | 料给到了，答案却编 | 生成层没用好上下文 / 幻觉 | [教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor]、[教程 11-企业级架构主干/16-输入输出护栏与内容审核] |
| context_precision 高 + context_recall 低 | 排得准，但该有的没检到 | 召回端：切分、多路召回、过滤条件 | [教程 15-架构师进阶/06-索引与检索工程深度]、[教程 15-架构师进阶/08-检索权限与文档级裁剪] |
| context_precision 低 + context_recall 高 | 料都在，但埋在下面 | 排序 / rerank 失效 | [教程 15-架构师进阶/07-重排序与Rerank工程] |
| answer_relevancy 低、其余尚可 | 答得没错但答非所问 | 意图路由 / Prompt 漂移 | [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例]、[教程 16-评估与可观测生态/02-评估数据集管理与版本化] |
| 四指标同时异常 | 不像业务退化，更像尺子坏了 | 数据集污染 / 判官漂移 / 字段错位 | 先查 [教程 16-评估与可观测生态/01-LLM-as-Judge工程化]、[教程 16-评估与可观测生态/02-评估数据集管理与版本化] |

读表纪律：**先看组合、再看单值**——例如 faithfulness 掉点先别改 Prompt，若 recall 同步掉，病灶在检索层，改生成层只会南辕北辙。

### 3.4 阈值不可跨域搬用：基线必须自己建

RAGAS 官方不给"合格线"，也不该给：分数基线随语料领域、语言、答案长度、judge 模型、embedding 模型而变。拿别人的 "faithfulness > 0.8" 当自己门禁，等于拿别人的体温计读自己的烧。正确做法是**用同一业务的历史分布建基线**：

1. **切业务切片**：按租户/任务类型/语言/文档域分开建基线——混在一起的均值会被大流量切片淹没。
2. **固定版本三元组**：每次跑批固定数据集版本、judge 模型版本、embedding 模型版本；任一变化，基线作废重建。
3. **跑够批次**：当前生产版本至少 3 批、每批 ≥100 条，取 `P50` 作常态中心。
4. **用分位数设红线**：红线取 `P10`（或 `P50 − 2σ`，σ 为批次间标准差），而不是跨域常量；否则正常波动天天报警。
5. **记录并复核**：基线、样本量、版本三元组进评估报告；换任何一样，只允许做方向比较，不做绝对分比较。基线四要素 = 数据集版本 + 切片、判官模型版本 + Prompt 哈希、embedding 版本 + top-k、`P50/P10/批间 σ`——任一变则基线作废。

### 3.5 Java 侧落地管道：导出 → 侧车 → 回流

RAGAS 的输入字段在 legacy 与 collections 两套 API 下叫法不同，**字段错位是侧车跑批失败的第一大原因**：

| 语义 | legacy（`SingleTurnSample`，官方标注 0.4 弃用、1.0 移除） | collections（新 API） |
|------|------|------|
| 用户问题 | `question` | `user_input` |
| 模型答案 | `answer` | `response` |
| 检索上下文 | `contexts` | `retrieved_contexts` |
| 金标答案 | `ground_truth` | `reference` |

新项目按 collections API 写（`Faithfulness(llm=...).ascore(user_input=..., response=..., retrieved_contexts=[...])`）。Spring AI 侧只负责**导出 JSONL**，评估在 Python 侧车跑，结果带版本三元组回流 Langfuse/数据库：

```java
// RagasExportService.java —— 评估侧导出骨架（概念代码；调用方须在 boundedElastic 上执行，文件 IO 不能占 EventLoop）
// 字段名严格对齐 RAGAS collections API：少一个字段侧车就会在样本校验阶段报错
record RagasSample(
        String user_input,                 // 原问题
        String response,                   // 线上最终答案
        List<String> retrieved_contexts,   // 实际注入 Prompt 的 chunk 原文（不是重排前候选）
        String reference                   // 金标答案；没有就写 null，context_recall 需跳过
) {}

public class RagasExportService {
    private final ObjectMapper mapper;      // record → JSON 交给 Jackson，禁止手写 JSON 字符串
    private final Path out;                 // 每批一个文件，文件名带数据集版本 + 批次号

    public RagasExportService(ObjectMapper mapper, @Value("${eval.ragas.out}") Path out) {
        this.mapper = mapper;
        this.out = out;
    }

    // 追加一行 = 一个样本；JSONL 让侧车可以按行流式读取，不必整批载入内存
    public void append(RagasSample sample) throws IOException {
        try (var w = Files.newBufferedWriter(out, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(mapper.writeValueAsString(sample));   // Jackson 负责转义，避免上下文引号破坏行结构
            w.newLine();
        }
    }

    // 从一次 RAG 调用组装样本：contexts 必须取 Advisor 实际注入的 Document 文本（javap 实证 Document.getText() -> String）
    public RagasSample from(String question, String answer, List<Document> docs, String reference) {
        return new RagasSample(question, answer,
                docs.stream().map(Document::getText).toList(), reference);
    }
}
```

管道四条纪律：① 导出走**异步补偿**（业务请求只投递事件，落盘失败由补偿任务重导），不阻塞主链路；② 每条样本带 `sample_id`，回流时用 `sample_id + 数据集版本 + 判官版本` 做幂等键；③ 侧车结果写回 Langfuse Score 或评估库，字段至少含四个指标 + 版本三元组；④ 门禁只比较**同一版本三元组**的批次，跨版本只做趋势。

### 3.6 与过程评估、检索观测的分工

| 层 | 回答什么 | 正本 |
|----|---------|------|
| 结果层（本节四指标） | 这一次问答的输入/输出好不好 | 本文 §3.2-§3.5 |
| 过程层（轨迹评估） | Agent 走了哪些步骤、工具选得对不对、反思是否有效 | [教程 15-架构师进阶/10-自我反思与Agent评估 §3] |
| 检索器层（离线指标） | 检索器本身的 Hit Rate / MRR / NDCG | [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测 §9.11] |

三层的口径不能互借：用结果层分数断言"rerank 坏了"会冤枉排序（可能是知识库缺料），用检索器层指标断言"答案变差"也不成立（检索好但生成差）。归因顺序固定为**结果层报警 → 检索器层定位 → 过程层复盘**。

## 4. promptfoo：Prompt 变更的回归测试

```yaml
# promptfooconfig.yaml —— CI 中的提示词回归门禁（接 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §灰度] 的影子验证）
prompts: [prompts/cs-main-v3.2.txt, prompts/cs-main-v3.3.txt]   # 新旧对照
providers: [deepseek:deepseek-chat]
tests:
  - vars: { question: "如何申请退款" }
    assert:
      - type: contains-any
        value: [退款流程, 7个工作日]
  - vars: { question: "订单 SO-123 状态" }
    assert:
      - type: llm-rubric
        value: "回答引导用户使用订单查询工具，不编造状态"
# 效果: Prompt v3.3 在既有测试集上不劣化 → 允许进灰度
```

## 5. 与数据飞轮的拼装（完整闭环）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    L1["在线: OTel→Langfuse<br/>(Trace/成本/用户反馈)"] -->|"badcase/高价值 trace 样本"| L2["数据集: 生产 trace<br/>筛选→标注→评估集"]
    L2 -->|"评估集 vN"| L3["离线: Ragas+promptfoo<br/>(指标+回归)"]
    L3 -->|"指标报告/回归清单"| L4["改进: Prompt/RAG/模型<br/>(微调决策框架, 教程 20-AIInfra与推理部署/03-微调与数据回流决策)"]
    L4 -->|"新 Prompt/模型版本"| L5["灰度: 教程 05-SpringAI核心机制/02-Advisor链与拦截器<br/>(影子验证=先跑 promptfoo)"]
    L5 -->|"新版本线上 trace"| L1
```

这就是 [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §飞轮] 的工具化版本：飞轮的每一环都有标准工具承接，自研部分只剩"业务判断"（什么指标达标、如何改）——**把工程留给工具，把判断留给自己**。

## 适用场景与不适用场景

上面选型表回答"选什么"，这里回答"什么场景才值得选"。

### 适用场景

- 合规敏感团队搭评估闭环：三件工具全开源可自托管，评估数据不出内网
- 已有 Spring AI Observation 基建，想把 gen_ai Span 直通评估平台做 Trace 级数据集（§2 零代码路径）
- RAG 服务需要 faithfulness/context_recall 这类检索专项指标（Java 侧无等价物，Ragas 侧车）
- Prompt 高频迭代需要 CI 回归门禁（promptfoo 进流水线，接教程灰度的影子验证）

### 不适用场景

- 原型探索期：随手 20 条 + 脚本评估就够，三件套的平台化运维是过早优化
- 强合规环境却用 SaaS 版 Langfuse：评估数据（含用户对话）出域，必须自托管或改自研
- 进程内实时评估（如单请求的即时质检）：Ragas 是 Python 离线侧车，进程内用 Spring AI 自带 Evaluator（见 [01-LLM-as-Judge工程化 §5]）

## 6. 陷阱

| 陷阱 | 纠正 |
|------|------|
| 平台替代思考 | Langfuse 给数据，"改什么"仍是人的判断 |
| 评估集污染 | 生产 trace 直接当评估集→用当前答案自我验证；需人工标注金标子集 |
| Ragas 指标迷信 | LLM-as-Judge 的指标本身有偏差（[教程 11-企业级架构主干/04-工具执行可观测与审计 §Judge 偏差]），趋势比绝对值有用 |
| 侧车无人维护 | Python 侧车进 CI 与告警体系，别做"一次性脚本" |
| 双写 Trace（OTel+SDK 手动） | 二选一（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]） |

## 7. 总结

| 概念 | 一句话 |
|------|--------|
| 组合拳 | OpenLLMetry→Langfuse（在线）+ Ragas（RAG 离线）+ promptfoo（回归） |
| 零代码观测 | Spring AI 原生 OTel Span 直通 Langfuse |
| 四指标 | faithfulness/precision/recall/relevancy 各暴露一类问题 |
| 飞轮工具化 | 工程环节用工具，业务判断留给自己 |

### 合上书自测

1. OpenLLMetry 路线下接 Langfuse 为什么零代码改动？是 Spring AI 的哪一层机制产出了 gen_ai 语义 Span？
2. Ragas 四个核心指标各暴露哪类问题？faithfulness 与 context_recall 的测点差在哪（一个管答案、一个管检索）？
3. "评估集污染"陷阱的成因是什么？为什么生产 trace 直接当评估集等于用当前答案自我验证？
4. Ragas 侧车进程要进 CI 与告警体系——为什么"一次性脚本"形态的侧车是陷阱？
5. 双写 Trace（OTel 导出 + SDK 手动埋点）为什么必须二选一？

**下一站**：工具给的是"能评"，评得可信是另一门工程——裁判的偏差与校准见 [01-LLM-as-Judge工程化]。

## 参考来源

- [Langfuse 官方文档（自托管/OTel 集成）](https://langfuse.com/docs)
- [Ragas 官方文档（RAG 评估指标）](https://docs.ragas.io/)
- [Ragas · Faithfulness](https://docs.ragas.io/en/stable/concepts/metrics/available_metrics/faithfulness/)
- [Ragas · Answer Relevancy](https://docs.ragas.io/en/stable/concepts/metrics/available_metrics/answer_relevance/)
- [Ragas · Context Precision](https://docs.ragas.io/en/stable/concepts/metrics/available_metrics/context_precision/)
- [Ragas · Context Recall](https://docs.ragas.io/en/stable/concepts/metrics/available_metrics/context_recall/)
- [promptfoo 官方文档（提示词回归测试）](https://www.promptfoo.dev/docs/intro/)
- [OpenLLMetry（traceloop，OTel 语义约定扩展）](https://github.com/traceloop/openllmetry)
- [OpenTelemetry OTLP 协议规范](https://opentelemetry.io/docs/specs/otlp/)

## 本夹知识地图（5 篇）

**按篇查**：00 是工具与指标口径（怎么把数据流出去、RAG 四指标怎么读）；01 是裁判可信度（谁来评、评得准不准）；02 是数据资产（拿什么评、怎么防污染）；03 是上线决策（离线赢了怎么证明线上也赢）；04 是人工产能（自动评不动的地方谁兜底）。
**按行为查**：先看「高频症状 → 落点」定位篇与节，再回本表确认上下文——评估链条的坑常出在相邻环节（比如 00 的指标口径错了，01 的裁判再准也白评）。
**深水区怎么用**：第 4 列只登记经深水增补、可独立检索的硬知识点；"——"只表示没有额外加厚的独立小节，不表示本篇浅。

| 篇 | 一句话学什么 | 卡住先跳 | 深水区（已深化标注） |
|----|-------------|---------|---------------------|
| [00] | 观测导出、Ragas 四指标与回归工具 | §3.3 四象限联合判读 | §3.2-3.6 RAGAS 四指标口径与联合判读 |
| [01] | 裁判偏差、校准、多采样与 Java 服务化 | §3 校准（让分数变成指标） | §6.1-6.6 裁判三道防线与成本模型 |
| [02] | 评估集构建、版本化、防污染与漂移 | §5 污染与泄漏 | ——（未做深水增补） |
| [03] | 分流、样本量、显著性与护栏指标 | §3 样本量与实验周期 | ——（未做深水增补） |
| [04] | 标注工作流、指南工程与抽检方法论 | §3 标注指南工程 | ——（未做深水增补） |

**五篇的推进关系**：00 解决"能评"，01 解决"评得可信"，02 解决"有得评且尺子不变形"，03 解决"敢上线"，04 解决"机器评不了的部分有人兜底"。倒着读会缺前两块前提——没有指标口径与裁判校准，A/B 的显著性只是把噪声算得更精确。

**最小闭环**：00 的 OTel 导出链路 → 01 的校准裁判 → 02 的金标集与版本化 → 03 的 Eval CI 与线上实验 → 04 的周期抽检。五篇各缺一环，闭环就退回"拍脑袋上线"。

**三条使用纪律**：
1. 先定指标口径再选工具——00 的 §3.2 口径没对齐，换 Langfuse 还是 Ragas 都只是换一种错法。
2. 裁判分数先校准再入闸门——01 的 §3 一致性不过关，评估集再干净也只会把偏差放大。
3. 数据集与裁判都要版本化——02 的"三元组"（系统 / 数据集 / 裁判）缺一项，结论就不可复现。

**本夹与 15 夹的分工**：15 夹讲"为什么要评估、指标体系怎么设计"（10 篇 §3/§6/§7）；本夹讲"拿什么工具、怎么工程化落地"。先读 15 夹建立方法论，再回本夹选型，顺序反了会把工具当方法。

**高频症状 → 落点**：

| 你遇到的现象 | 先跳 |
|---|---|
| Ragas 分数高但线上答非所问 | [00] §3.3 + §3.6 |
| faithfulness 与 context_recall 分不清 | [00] §3.2 |
| 裁判打分忽高忽低 | [01] §3 + §6.4 |
| 评估分数虚高、换个模型就掉 | [02] §5 |
| A/B 跑三天就宣布胜利 | [03] §3 + §5 |
| 标注员互相矛盾、指南越写越厚 | [04] §3.1 + §5 |
| 不知道该抽检多少条 | [04] §4.4 |
| promptfoo 与 Ragas 怎么分工 | [00] §3 + §4 |
| 评估集被生产 trace 污染 | [02] §5 |
| 裁判结论没理由、无法复核 | [01] §6.2 |
| 离线 pairwise 赢了，能不能直接全量 | [03] §1 |
| Ragas 侧车进程挂了没人知道 | [00] §6 |
| 标注指南改版后旧标注怎么处理 | [04] §3.4 |
| 抽检不合格率升高时先动什么 | [04] §5 |

**一问自查**：想确认"裁判 temperature=0 是否就可复现"，按本表跳哪篇哪节？（判据：[01] 深水区 §6.4——temperature=0 不等于确定性。）
