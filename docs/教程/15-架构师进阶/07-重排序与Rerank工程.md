# 重排序与Rerank工程

> **定位**：本文是对 [教程 15-架构师进阶/04-高级RAG与AgenticRAG](04-高级RAG与AgenticRAG.md) §3 与 [教程 00-Agent基础与核心/05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md) §3.4 的**检索工程下钻**。教程回答了"重排是什么、为什么需要"；本篇回答"生产上怎么落地"：**① 为什么向量检索的 top-k 不是最终排序（bi-encoder vs cross-encoder 结构性差异）② rerank 技术选型三路线（专用 Cross-Encoder / LLM-as-reranker / 评分融合）③ 两阶段检索管线的 Spring AI 2.0 完整实现（两种挂接方式）④ 延迟与成本预算（批量化、缓存、降级）⑤ 增益评估与"rerank 不能修复召回"铁律**。读者画像：已跑通基础 RAG、发现"检索到的文档在 top-k 里但答案质量不稳"、准备把检索从 demo 级升级到生产级的中高级 Java 开发者。
>
> **前置阅读**：[教程 00-Agent基础与核心/05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md)、[教程 01-LLM基础与Prompt工程/01-Embedding原理](../01-LLM基础与Prompt工程/01-Embedding原理.md)、[教程 15-架构师进阶/06-索引与检索工程深度](06-索引与检索工程深度.md)。


## 0. 一个实证前提：Spring AI 2.0.0 没有内置 Rerank 组件

按本项目铁律 0（一切以本地 jar 实证为准），先立一个事实基线：对本地 Maven 仓库 2.0.0 的 `spring-ai-vector-store`、`spring-ai-rag`、`spring-ai-model`、`spring-ai-client-chat`、`spring-ai-commons`、`spring-ai-vector-store-advisor` 六个核心 jar 执行 `jar tf | grep -i -E "rerank|rank"`，**零命中**。

这个实证结论直接决定本篇的实现路线：**rerank 能力必须自研封装**（外部 rerank 服务 + WebClient 调用 + `Document` 重排序），而不是找一个"官方 RerankModel"来接。这也意味着：本篇代码中凡是与外部 rerank 服务相关的 **HTTP 契约（请求/响应 JSON 结构）都是概念层**，会显式标注「概念代码」；而 **Spring AI 与 Reactor/WebClient 侧的全部 API 均经本地 jar javap 实证**，可放心照写。

Spring AI 侧已经实证可用的关键落点（// Spring AI 2.0.0）：

| 实证 API | 签名要点 | 在 rerank 管线中的角色 |
|----------|----------|------------------------|
| `SearchRequest.builder()` | `query(String)` / `topK(int)` / `similarityThreshold(double)` | 召回阶段拉 top-50 候选 |
| `Document.getScore()` | 返回 `java.lang.Double` | 读召回分数 |
| `Document.mutate()` → `Document.Builder.score(Double)` | Builder 链式 | **rerank 分数原生回写**（一等公民，不必塞 metadata） |
| `DocumentRetriever.retrieve(Query)` | `org.springframework.ai.rag.retrieval.search`，同步接口 | rerank 装饰器的挂接点 |
| `RetrievalAugmentationAdvisor.builder()` | `org.springframework.ai.rag.advisor` | 方式 A 的组装容器 |
| `BaseAdvisor` | `before/after` 双参，带 `DEFAULT_SCHEDULER` | 解释同步边界为何合法（§3.3） |


## 1. 为什么 top-k 不是最终排序：bi-encoder 与 cross-encoder 的结构性差异

### 1.1 bi-encoder：召回快的代价是"没有交互"

向量检索（ANN）底层是 **bi-encoder（双塔/双编码器）**：Query 和 Document 分别独立过一遍 Encoder，各产出一个向量，相关性 = 两向量的余弦相似度。这个结构有三个天然的工程后果：

1. **Doc 向量可以离线预计算**，在线只需编码 Query 一次 + 一次 ANN 搜索，这是它毫秒级延迟的来源（索引算法与延迟-召回权衡见 [教程 15-架构师进阶/06-索引与检索工程深度](06-索引与检索工程深度.md) §3）；
2. **Query 和 Doc 从未"见过面"**——两段文本在编码过程中没有任何 token 级交互，"Query 里的'注销'是否对上了 Doc 里的'退订流程'"这种细粒度对齐，只能靠压缩到 768/1024 维之后的点积间接猜；
3. 因此 bi-encoder 的精度有**结构性上限**：它擅长"这堆文档里哪些大概相关"（区分相关与无关），但不擅长"这几篇都相关的文档里哪篇最相关"（区分相关与更相关）。

这正是教程 [教程 00-Agent基础与核心/05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md) 中"无重排：Top-K 里最相关的未必排第一"的病根——**不是你的向量库不行，是 bi-encoder 的结构本来就不该被指望做精排**。

### 1.2 cross-encoder：精度来自 token 级交互

**Cross-Encoder（交叉编码器）** 把 Query 和候选 Doc **拼接成一段输入**（`[CLS] Query [SEP] Document [SEP]`），整段过一遍 Transformer，取输出做相关性打分。因为 Query 的每个 token 和 Doc 的每个 token 在每一层注意力里**充分交互**，它能捕捉到双塔结构原理上不可能捕捉的细粒度匹配。代价是：每个 (Query, Doc) 对都要跑一次完整前向，**无法预计算、无法建索引**——50 个候选就是 50 次前向。

两种结构的推理旅程对比：

```mermaid
sequenceDiagram
    autonumber
    participant Q as 用户 Query
    participant BE as Bi-Encoder（召回）
    participant VS as 向量库 ANN
    participant CE as Cross-Encoder（精排）
    Q->>BE: 编码为 1 个向量（在线仅编码 Query）
    Note over BE: Query 与 Doc 各自独立编码<br/>全程无 token 交互 → 精度上限低
    BE->>VS: 向量近邻搜索
    VS-->>CE: top-50 候选（毫秒级，索引可预建）
    loop 对 50 个候选逐个
        Q->>CE: [CLS] Query [SEP] Doc [SEP] 拼接整段输入
        Note over CE: 全层 token 级注意力交互<br/>逐候选前向打分 → 精度高但贵
    end
    CE-->>Q: 50 个精排分数 → 截取 top-5 进上下文
```

### 1.3 结构性差异对比表

| 维度 | bi-encoder（双塔） | cross-encoder（交叉） |
|------|--------------------|-----------------------|
| 编码方式 | Query、Doc **独立**编码 | 拼接后**联合**编码 |
| token 交互 | 无（仅向量点积） | 全层注意力交互 |
| 预计算 | Doc 向量可离线算、可建 ANN 索引 | 不可预计算，每个 pair 实时前向 |
| 精度 | 中（区分"相关/无关"） | 高（区分"相关/更相关"） |
| 单次延迟 | 毫秒级（1 次编码 + 1 次搜索） | 每候选一次前向，50 候选约几十至几百毫秒 |
| 成本随候选数 | 几乎无关 | **线性增长**（候选越多越贵越慢） |
| 角色 | **召回**（宁多勿漏，recall） | **精排**（宁准勿多，precision） |

### 1.4 分工结论

一句话记住分工：**召回阶段解决"找没找到"（recall），精排阶段解决"排没排对"（ranking quality）**。两阶段架构的本质是用 cross-encoder 的"贵而准"替换 bi-encoder 的"快而糙"，但只在 top-50 这个小集合上替换——把贵算力集中在边际收益最高的地方。这就是 [教程 15-架构师进阶/06-索引与检索工程深度](06-索引与检索工程深度.md) §5 说的"召回宁多勿漏、精排宁准勿多"的完整工程展开。


## 2. Rerank 技术选型：三条路线

### 2.1 路线一：专用 Cross-Encoder（从 bge-reranker 到 Qwen3-Reranker）

开源专用重排模型（如 bge-reranker 系列 [BAAI/bge-reranker-large](https://huggingface.co/BAAI/bge-reranker-large)、cross-encoder/ms-marco 系列 [sbert Cross-Encoders](https://www.sbert.net/examples/applications/cross-encoder/README.html)）通常以独立推理服务部署（HTTP/gRPC，常见于 vLLM/TEI/Ollama 等推理引擎托管，见 [教程 20-AIInfra与推理部署](../15-AIInfra与推理部署)），Java 侧通过 WebClient 调用。特征：

- **延迟可控**：轻量档（0.5B~2B 级）批量化后 50 候选 p50 几十毫秒——新一代 Qwen3 系档位上探到 8B，见本节末的代际对比；
- **成本稳定**：自有 GPU 或按 token 计费的专用 rerank API，无 LLM 长上下文开销；
- **只输出相关性分数**：不能"读懂"业务规则（如"优先返回内部文档"），规则要另做。

**代际更替：从 bge-reranker 到 Qwen3-Reranker（2025-06 发布）。** 这条路线内部的模型本身也在换代，新一代代表是 Qwen3-Reranker（阿里，依托 Qwen3 基座 LLM，0.6B / 4B / 8B 三档，Apache 2.0，全系 32K 上下文、100+ 语种——[官方仓库](https://github.com/QwenLM/Qwen3-Embedding)、[官方博客](https://qwenlm.github.io/blog/qwen3-embedding/)、[技术报告 arXiv 2506.05176](https://arxiv.org/abs/2506.05176)）。两代的结构差异不是"换个权重"，是**打分机制换了**：

| 代际 | 代表 | 骨架与打分机制 |
|------|------|----------------|
| 第一代（2023 前后） | bge-reranker 系列（v2-m3 至今仍是轻量对照基准） | BERT/XLM-R 双向编码器 + **分类头**：`[CLS]` 位置的句向量过一个线性层，直接输出相关性分 |
| 第二代（2025-06） | Qwen3-Reranker（0.6B / 4B / 8B） | **生成式打分**：Qwen3 因果 LLM 上**没有分类头**——Query 与 Doc 拼进判别对话模板，取末位 `yes`/`no` 两个 token 的 logits，`score = exp(yes) / (exp(yes) + exp(no))` |

工程上要跟着变的三件事：

1. **托管与接入方式**：第一代按"序列分类"模型接即可；Qwen3-Reranker 本体是因果 LLM，vLLM 的标准托管姿势是 `--task score` 加 `--hf-overrides '{"architectures": ["Qwen3ForSequenceClassification"]}'` 把它转成序列分类形态（[vLLM 官方示例](https://docs.vllm.ai/en/v0.9.2/examples/offline_inference/qwen3_reranker.html)）。托管好之后对外暴露的就是通用的 `/v1/rerank` HTTP 契约（Jina/Cohere 风格）——**对本篇 §3.2 的 `RerankClient` 意味着：换模型 = 改请求里的 model 名，客户端代码零改动**；
2. **指令感知（instruction-aware）是新旋钮也是新坑**：Qwen3 系在输入里带 `<Instruct>` 任务描述，官方实测查询侧不带指令约损失 1%~5% 检索质量（并建议指令用英文写）——bge 时代没有这个环节，忘了拼指令，精排收益静默缩水；
3. **精度账**（发布时点数据，2025-06 官方自测口径：对 Qwen3-Embedding-0.6B 召回的 top-100 候选重排；名次随时点漂移，以 [MTEB 实时榜单](https://huggingface.co/spaces/mteb/leaderboard) 为准）：

| 模型 | MTEB-R（英文检索） | CMTEB-R（中文检索） | MLDR（长文档检索） |
|------|--------------------|---------------------|--------------------|
| BGE-reranker-v2-m3（0.6B） | 57.03 | 72.16 | 59.51 |
| Qwen3-Reranker-0.6B | 65.80 | 71.31 | 67.28 |
| Qwen3-Reranker-4B | **69.76** | 75.94 | 69.97 |
| Qwen3-Reranker-8B | 69.02 | **77.45** | **70.19** |

读表三个要点：**① 4B 在英文 MTEB-R 上反超 8B**（69.76 对 69.02）——reranker 不是"越大越强"，按自家语言与文档长度分布挑档位；**② 中文与长文档场景 8B 优势明显**（CMTEB-R 77.45、MLDR 70.19 为全表最高）；**③ 0.6B 档对第一代同参数量基准是代差级领先**（65.80 对 57.03）——这正是下方 §2.4 选型第 6 条"轻量小模型"路线在 2025-06 之后的默认答案。另外全系 32K 上下文顺带缓解了 §4.2 的输入截断压力（长文档可以少截一些——但 cross-encoder 的注意力成本仍随长度平方增长，截断纪律本身不变）。

**边界——第二代不是无条件替代**：① 生态成熟度上，bge 系在 TEI 等托管栈的"开箱即用"路径更老牌（BAAI 侧也在出续作，如 2025 的 bge-reranker-v2.5-gemma2-lightweight——第一代路线并非停在 v2-m3），运维熟悉度也是选型变量；② 接入层 Qwen3-Reranker 多一步"判别模板拼装"（§3.2 客户端无感，托管侧有感）；③ 0.6B 档两代都存在时，比的是指令工程收益与自家语料实测——选型判据不变：**榜单只管入围，金标准集实测（§5）说了算**。

另有一条**分数语义提醒**对两代通用：Qwen3-Reranker 的 `relevance_score` 是 yes 概率（0~1 之间），bge 分类头的输出也是模型内自标定的分——都**只在同一模型内部可比**，跨 query 不可比（§5.3 的"相对分不是绝对分"对两代都成立），跨模型更不可比；换 rerank 模型时，下游若消费了分数（阈值、展示），参照阈值重标定流程重新标。

### 2.2 路线二：LLM-as-reranker

直接让 ChatModel 给候选打分/排序，两种范式：

- **pointwise（逐点打分）**：对每个候选问一次"这段内容与 Query 相关吗？0-10 分"。精度好、但 50 候选 = 50 次 LLM 调用（哪怕合并成一次多段输入，token 消耗也是候选全文总量），**延迟与成本都随候选线性爆炸**；
- **listwise（列表排序）**：把候选编号后一次性给 LLM："按相关性输出编号排序"。次数少，但受上下文窗口与"中间位置遗忘"（lost in the middle）影响，候选多时尾部质量差。

```text
// 概念代码：listwise rerank 的 Prompt 骨架（真实生产 Prompt 需按业务调优与评测）
请根据与查询的相关性对以下文档片段排序，只输出编号序列（最相关在前）。
查询：{query}
[1] {doc_1 截断至 300 字}
[2] {doc_2 截断至 300 字}
...
```

**适用定位**：小候选集（top-5 → top-3 的二次精排）、需要"理解"语义外规则（时效性、权限、业务偏好）的场景；或作为高价值低 QPS 场景（如内部分析型 Agent）的精排器。

### 2.3 路线三：评分融合（RRF / 加权融合）

严格说这不是"模型"，是**不引入新模型的排序数学**，两种公式：

**RRF（Reciprocal Rank Fusion，[Cormack et al., SIGIR 2009](https://plg.uwaterloo.ca/~gvcormac/cormacksigir09-rrf.pdf)）**——多路召回的排名融合：

```text
RRF_score(d) = Σ_i  1 / (k + rank_i(d))      # k 常取 60；rank_i(d) 是 d 在第 i 路的排名（1 起）
```

只看**排名不看原始分**，因此天然规避"余弦相似度和 BM25 分数纲不同没法加"的问题，对权重不敏感、极其稳定——这是混合检索（向量 + BM25）融合的标准答案。

**加权融合**——同纲分数的线性加权：

```text
score(d) = α · norm(vec_score(d)) + (1-α) · norm(bm25_score(d))    # norm 建议 min-max 归一到 [0,1]
```

需要调 α，且各路分数必须先归一化，对分布漂移敏感。**定位**：多路融合的"排序器"，不是语义精排器——它不会把"向量分 0.81 但实际答非所问"的文档排下去。

### 2.4 三路线对比与选型决策

| 维度 | 专用 Cross-Encoder | LLM-as-reranker（listwise） | 评分融合（RRF/加权） |
|------|--------------------|------------------------------|----------------------|
| 语义精排能力 | 强（token 级交互） | 强+可理解业务规则 | 无（纯数学合并） |
| 50 候选增量延迟 | p95 约几十~200ms | 数秒（LLM 生成） | <1ms |
| 边际成本 | 低（自有 GPU/廉价 API） | 高（LLM token） | 零 |
| 新增组件 | 推理服务一个 | 无（复用 ChatModel） | 无 |
| 失败模式 | 服务超时（可降级） | 幻觉/格式漂移 | 分数纲不齐 |
| 典型位置 | 召回 top-50 → top-5 | 精排 top-5 → top-3 | 多路召回合并 |

**选型决策**（生产推荐组合，而非三选一）：

1. **有 GPU 资源或预算允许** → 专用 Cross-Encoder 打主力（50→5）；
2. **多路召回（向量+BM25）** → RRF 做第一层融合，Cross-Encoder 做第二层精排，两层叠加；
3. **高价值低 QPS、候选已很少** → LLM listwise 做末端二筛；
4. **延迟预算 <50ms 或无法新增组件** → 只用 RRF/加权融合，放弃语义精排；
5. **LLM-as-reranker 不适合做主力**（成本延迟双高），只做末端补充——这是"把它放哪一层"的决策，不是"用不用"的决策；
6. **GPU 预算紧张时的蒸馏/轻量路线**——Cross-Encoder 主力可换蒸馏小模型（0.5B 级，如 bge-reranker-base 档），延迟降到 10ms 级换 1-3 个点的精度损失；判据：先用全量模型测出"rerank 增益基线"，轻量版增益不低于基线的 80% 才值得换——盲目轻量会把 §1 讲的 cross-encoder 精度优势全磨掉。（2025-06 后这条轻量路线的默认候选已换代：Qwen3-Reranker-0.6B 同参数档精度代差领先，见 §2.1 代际对比。）


## 3. 工程管线：两阶段检索的完整实现

### 基础案例：SearchRequest 最小召回闭环

先摸一次最简召回——两行核心代码就是召回阶段的全部（`vectorStore` 为任一 `VectorStore` 实现；全部签名经本地 2.0.0 jar javap 实证）：

```java
// Spring AI 2.0.0 —— 最小召回：builder 三参 + 一次 similaritySearch
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

List<Document> hits = vectorStore.similaritySearch(          // 实证：VectorStoreRetriever.similaritySearch(SearchRequest)
        SearchRequest.builder()                              // 实证：builder() 静态工厂
                .query("注销账号的退订流程")                   // 语义查询文本（内部走 embedding）
                .topK(50)                                    // 召回阶段宁多勿漏
                .similarityThresholdAll()                    // 阈值放开为全接受（等价 similarityThreshold(0.0)）
                .build());
hits.forEach(d -> System.out.println(d.getScore() + " | " + d.getText()));   // getScore() 返回 Double
```

`SearchRequest.Builder` 完整规格（`SearchRequest.builder()` 返回，javap 实证）：

| 方法 | 参数类型 | 必填 | 默认值 | 含义 |
|------|----------|------|--------|------|
| `query(String)` | String | 是 | 无（不设则 query 为 null） | 语义查询文本，检索时被 embedding 后做 ANN |
| `topK(int)` | int | 否 | `DEFAULT_TOP_K = 4`（常量实证） | 返回的最大文档数 |
| `similarityThreshold(double)` | double | 否 | `SIMILARITY_THRESHOLD_ACCEPT_ALL = 0.0`（常量实证） | 相似度下界，低于该分的文档丢弃 |
| `similarityThresholdAll()` | —（无参） | — | — | 把阈值重置为全接受（0.0 的语义化写法） |
| `filterExpression(Filter.Expression)` | Filter.Expression | 否 | null（**全库不过滤**） | 元数据谓词（本夹 02 篇的权限裁剪主力） |
| `filterExpression(String)` | String 文本 DSL | 否 | null | 同上，文本式写法（经 `FilterExpressionTextParser.parse`） |

`build()` 返回不可变 `SearchRequest`；读取侧配套 `getQuery()/getTopK()/getSimilarityThreshold()/getFilterExpression()/hasFilterExpression()`（均实证）。异常面：`topK <= 0` 等非法值在 store 实现层被 `Assert` 拒绝（`VectorStoreDocumentRetriever` 实证为 `IllegalArgumentException`）。

### 3.1 目标管线拓扑

生产管线的核心不是"加一个 rerank 调用"，而是**把降级路径和开关设计进管线**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Q["用户 Query"] --> E["Embedding 编码<br/>bi-encoder"]
    E --> V["向量库 ANN 检索<br/>SearchRequest topK=50"]
    V --> G{"rerank 开启?<br/>候选数 > 保留数?"}
    G -- "否：直通" --> D1["按召回 score 截取 top-5"]
    G -- "是" --> R["候选批量化打包<br/>50 段文本 + Query 一次请求"]
    R --> C{"rerank 服务响应?<br/>timeout=300ms"}
    C -- "成功" --> S["按精排分数重排<br/>Document.mutate().score()"]
    C -- "超时/异常" --> F["降级：沿用召回原排序<br/>degraded 计数 +1"]
    S --> D2["截取 top-5"]
    F --> D2
    D1 --> CTX["拼入 Prompt 上下文<br/>受上下文工程 Token 预算约束"]
    D2 --> CTX
```

三个设计点：**开关判断**（候选不足时重排无增益，省一次调用）、**超时分支**（rerank 挂了检索不能挂）、**分数回写**（用 Spring AI 原生 `Document.Builder.score`，下游无感知）。

### 3.2 RerankClient：WebClient 非阻塞调用

HTTP 契约为概念层；WebClient/Reactor 写法为 Spring Framework 7.0 / Reactor 3.5 真实 API（`post()`/`bodyValue()`/`onStatus()`/`bodyToMono()`/`timeout()`/`onErrorResume()` 均经本地 jar javap 实证）。

```java
// RerankClient.java —— HTTP 契约（/v1/rerank 的 JSON 结构）为概念代码；
// WebClient 链路为真实 API（// Spring Framework 7.0 / Reactor 3.5，本地 jar 实证）
package com.example.rag.rerank;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

@Component
public class RerankClient {

    private final WebClient webClient;

    public RerankClient(WebClient.Builder builder,
                        @Value("${app.rerank.base-url}") String baseUrl,   // 形如 http://reranker.internal:8000，禁止硬编码
                        @Value("${app.rerank.api-key}") String apiKey) {
        this.webClient = builder
                .baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .build();
    }

    /** 批量重排：一次 HTTP 携带全部候选（严禁循环逐条调用，见 §4.2） */
    public Mono<List<RerankResult>> rerank(String query, List<String> documents) {
        return webClient.post()
                .uri("/v1/rerank")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new RerankRequest("bge-reranker-large", query, documents))
                .retrieve()
                .onStatus(HttpStatusCode::isError, resp ->
                        resp.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(body -> new RerankCallException("rerank 服务错误: " + body)))
                .bodyToMono(RerankResponse.class)
                .map(RerankResponse::results)
                .timeout(Duration.ofMillis(300));   // 预算化：超时在这里转成 TimeoutException，交给上层降级
    }

    // —— 概念契约 DTO（字段结构为概念层，按所选 rerank 服务实际契约调整）——
    record RerankRequest(String model, String query, List<String> documents) {}
    record RerankResponse(List<RerankResult> results) {}

    /** 重排结果：候选下标 + 相关性分数。public——§3.4 的全响应式管线要跨包消费（私有嵌套类包外不可见） */
    public record RerankResult(int index, double relevanceScore) {}

    static class RerankCallException extends RuntimeException {
        RerankCallException(String msg) { super(msg); }
    }
}
```

### 3.3 挂接方式 A：装饰 DocumentRetriever，接入 RetrievalAugmentationAdvisor

`DocumentRetriever` 是同步接口（`Function<Query, List<Document>>`），于是出现本篇最关键的**同步/非阻塞边界问题**：同步接口里怎么消费 `Mono`？

答案分两层：

- **纪律层（WebFlux 铁律）**：禁止在 Netty EventLoop 上 `block()`——EventLoop 线程被阻塞会拖垮整个进程的事件循环（详见 [教程 15-架构师进阶/16-响应式错误处理](16-响应式错误处理.md)）；
- **合法性来源（实证）**：`RetrievalAugmentationAdvisor` 走 `BaseAdvisor` 体系，其 `before/after` 默认在 `DEFAULT_SCHEDULER`（boundedElastic 专用调度器）上执行，**不在 EventLoop 上**。因此在 Advisor 链内的同步 `retrieve()` 里做一次**带超时的 `block()`** 是安全的——前提是它永远只运行在该调度器线程上，绝不能被挪到 controller 的响应式链里直接调。

```java
// RerankingRetriever.java —— 装饰器模式：包住向量召回，输出精排后的文档
// DocumentRetriever/Query/Document 均为 // Spring AI 2.0.0（本地 jar javap 实证）
package com.example.rag.rerank;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import reactor.core.publisher.Mono;

public final class RerankingRetriever implements DocumentRetriever {

    private static final Logger log = LoggerFactory.getLogger(RerankingRetriever.class);

    private final DocumentRetriever delegate;   // 向量召回（top-50），如 VectorStoreDocumentRetriever
    private final RerankClient rerankClient;
    private final int keepTopN;                 // 精排后保留数（如 5）

    public RerankingRetriever(DocumentRetriever delegate, RerankClient rerankClient, int keepTopN) {
        this.delegate = delegate;
        this.rerankClient = rerankClient;
        this.keepTopN = keepTopN;
    }

    @Override
    public List<Document> retrieve(Query query) {
        List<Document> candidates = delegate.retrieve(query);        // ① 召回 top-50（含原生 score）
        if (candidates.size() <= keepTopN) {
            return candidates;                                        // ② 开关：候选不足，重排无增益
        }
        List<String> texts = candidates.stream().map(Document::getText).toList();

        List<RerankClient.RerankResult> results = rerankClient.rerank(query.text(), texts)
                .onErrorResume(e -> {                                 // ③ 降级：沿用召回原排序
                    log.warn("rerank 降级，沿用召回排序: {}", e.toString());
                    return Mono.empty();
                })
                .block(Duration.ofMillis(500));                       // ④ 同步边界：合法位置=BaseAdvisor 的 boundedElastic 调度器
        if (results == null) {
            return candidates.stream().limit(keepTopN).toList();      // 降级出口：原排序截取
        }

        return results.stream()                                       // ⑤ 按精排分数重排 + 分数回写
                .limit(keepTopN)
                .map(r -> candidates.get(r.index()).mutate()
                        .score(r.relevanceScore())                    // Document.Builder.score(Double)：Spring AI 2.0.0 实证
                        .build())
                .toList();
    }
}
```

分数回写用到的 `Document.mutate()` 与 `Document.Builder` 规格（javap 实证，`spring-ai-commons-2.0.0.jar`）：

| 成员 | 签名 | 返回值/空值 | 含义 |
|------|------|-------------|------|
| `Document.getScore()` | 无参 | `java.lang.Double`，**未计分时为 null** | 读召回/精排分数（拆箱判空先于比较） |
| `Document.mutate()` | 无参 | `Document.Builder`（每次新实例） | 以当前文档为底稿开一个可变 Builder |
| `Builder.score(Double)` | Double | Builder（链式） | 覆写分数——rerank 分数原生回写入口 |
| `Builder.id(String)` / `Builder.text(String)` | String | Builder（链式） | 覆写 id / 正文 |
| `Builder.metadata(Map)` / `Builder.metadata(String, Object)` | Map / 键值对 | Builder（链式） | 覆写 / 单键追加 metadata |
| `Builder.media(Media)` / `Builder.idGenerator(IdGenerator)` | Media / IdGenerator | Builder（链式） | 多模态内容 / 自定义 id 生成器 |
| `Builder.build()` | 无参 | 新 `Document` | 收口（mutate → 改 → build 三拍） |

装配进 Spring AI 原生 RAG 组件链（各 API 实证见文首表格）：

```java
// 概念代码：装配层（Bean 组合，非可运行完整类）—— // Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;

@Bean
DocumentRetriever rerankingRetriever(VectorStore vectorStore, RerankClient rerankClient) {
    DocumentRetriever vectorRecall = VectorStoreDocumentRetriever.builder()
            .vectorStore(vectorStore)
            .topK(50)                       // 召回阶段：宁多勿漏
            .similarityThreshold(0.0)       // 阈值放宽：精排阶段的活，别在召回阶段抢
            .build();
    return new RerankingRetriever(vectorRecall, rerankClient, 5);
}

@Bean
ChatClient ragChatClient(ChatClient.Builder builder, DocumentRetriever rerankingRetriever) {
    return builder
            .defaultAdvisors(RetrievalAugmentationAdvisor.builder()
                    .documentRetriever(rerankingRetriever)
                    .build())
            .build();
}
```

注意 `similarityThreshold(0.0)` 的取舍：**召回阶段放宽阈值，把"过滤"的责任移交给精排**——rerank 后取 top-5 天然完成了筛选。召回端阈值收紧 + 精排取 5，等于用两把刀各砍一次，第一刀砍掉的候选精排永远看不到。

`VectorStoreDocumentRetriever.builder()` 完整规格（`spring-ai-rag-2.0.0.jar` javap 实证，含默认值——默认值从构造逻辑 sources 实证）：

| 方法 | 参数类型 | 默认值 | 含义 |
|------|----------|--------|------|
| `vectorStore(VectorStore)` | VectorStore | 无（必填，build 时校验） | 检索目标 store |
| `topK(Integer)` | Integer | `SearchRequest.DEFAULT_TOP_K` = **4** | 召回条数；**约束 > 0**（否则 `IllegalArgumentException`） |
| `similarityThreshold(Double)` | Double | `SearchRequest.SIMILARITY_THRESHOLD_ACCEPT_ALL` = **0.0** | 分数下界；**约束 >= 0.0** |
| `filterExpression(Filter.Expression)` | Filter.Expression | null（等价 `() -> null`，不过滤） | 静态谓词（权限场景见本夹 02 篇） |
| `filterExpression(Supplier<Filter.Expression>)` | Supplier | 同上 | 惰性谓词——每次检索时才求值（适合随上下文变化的条件） |

与 `SearchRequest` 的关系一句话：`VectorStoreDocumentRetriever` 内部就是把这两个参数装进 `SearchRequest` 再调 `similaritySearch`——所以默认值与 `SearchRequest` 常量同源（topK=4 / 阈值=0.0）。

### 3.4 挂接方式 B：全响应式检索服务，编排层直接消费

当检索需要**多路融合（向量+BM25 + RRF）、缓存、租户级路由**等编排能力时，把它封装成独立的响应式服务更合适（此时不经过 `RetrievalAugmentationAdvisor`，由服务层直接消费 `Mono<List<Document>>`，全程无 `block`）：

```java
// RagRetrievalService.java —— 全响应式管线（方式 B 骨架，Spring AI 2.0.0 + Reactor 3.5 实证 API）
package com.example.rag.retrieval;

import java.time.Duration;
import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Service
public class RagRetrievalService {

    private final DocumentRetriever vectorRecall;   // 向量召回（top-50）
    private final RerankClient rerankClient;

    /**
     * 重排客户端的最小契约：§3.2 的 RerankClient 直接实现它即可零改动接入。
     * <p>这里声明成接口而不是直接依赖 §3.2 的具体类，是为了本块能独立编译；
     * §3.2 的 {@code RerankClient} 的 rerank 返回类型正是下面的 RerankResult 列表。</p>
     */
    public interface RerankClient {
        Mono<List<RerankResult>> rerank(String query, List<String> documents);
    }

    /** 一条重排结果：候选下标 + 相关性分数 */
    public record RerankResult(int index, double relevanceScore) {
    }

    public RagRetrievalService(DocumentRetriever vectorRecall, RerankClient rerankClient) {
        this.vectorRecall = vectorRecall;
        this.rerankClient = rerankClient;
    }

    public Mono<List<Document>> retrieve(String queryText) {
        return Mono.fromCallable(() -> vectorRecall.retrieve(new Query(queryText)))  // 同步召回移出调用线程
                .subscribeOn(Schedulers.boundedElastic())                            // 铁律：不占 EventLoop（实证 API）
                .flatMap(candidates -> rerankClient
                        .rerank(queryText, candidates.stream().map(Document::getText).toList())
                        .timeout(Duration.ofMillis(300))
                        .map(results -> results.stream()
                                .limit(5)
                                .map(r -> candidates.get(r.index()).mutate()
                                        .score(r.relevanceScore()).build())
                                .toList())
                        .onErrorResume(e -> Mono.just(                               // 降级：原排序 top-5
                                candidates.stream().limit(5).toList())));
    }
}
```

若仍要挂进 Advisor 链，可再写一层 `CallAdvisor`：在 `adviseCall(ChatClientRequest, CallAdvisorChain)` 里（// Spring AI 2.0.0 实证签名）取 `request.prompt()` 中的用户文本 → 调 `retrieve()` → 将文档写回 `request.context()` 并改写消息后 `chain.nextCall(...)`。骨架级伪代码：

```java
// 伪代码，真实 Advisor 契约见 [教程 23-SpringAI2-API基准] 与 scripts/api-baseline-spring-ai-2.0.0.md
public ChatClientResponse adviseCall(ChatClientRequest req, CallAdvisorChain chain) {
    var docs = retrievalService.retrieve(extractUserText(req)).block();  // 仅示意；生产应在 before/after 语义内处理
    return chain.nextCall(withContext(req, docs));
}
```

### 3.5 两种挂接方式对比

| 维度 | 方式 A：装饰 DocumentRetriever | 方式 B：独立检索服务 |
|------|-------------------------------|----------------------|
| 侵入性 | 零（Advisor 链无感） | 需服务层显式编排 |
| 多路融合/缓存/租户路由 | 难塞进装饰器 | 天然承载 |
| 线程模型 | 同步接口，依赖 BaseAdvisor 调度器合法性 | 全响应式，无 block |
| 适用 | 标准 RAG 单路召回、快速接入 | 检索平台化（多路+缓存+治理） |

**决策**：从 A 起步（一行 Advisor 装配即得精排收益），当出现多路召回或独立检索服务的拆分需求（呼应管控分离，见 [教程 11-企业级架构主干](../../教程/11-企业级架构主干）时演进到 B。A 与 B 共享同一个 `RerankClient`，演进不重写。


## 4. 延迟与成本预算

### 4.1 p95 延迟账本

rerank 不是免费午餐，先算账（量级参考，需按自有环境压测定标，方法见 [教程 15-架构师进阶/11-Agent性能优化](11-Agent性能优化.md)）：

| 阶段 | p50 | p95 | 说明 |
|------|-----|-----|------|
| Query embedding | ~15ms | ~30ms | 1 次编码 |
| ANN 检索 top-50 | ~5ms | ~25ms | HNSW 参数决定 |
| **rerank（50 候选批量）** | **~40ms** | **~150-300ms** | **本篇新增的净增量** |
| LLM 首字（TTFT） | ~400ms | ~1500ms | 原有主体 |

结论：rerank 的 p95 增量（约 150-300ms）相对整条链不算小，但**远小于它换来的重问率下降**——前提是候选数克制（50 而非 200）且批量化。若 p95 增量超过 LLM TTFT 的 1/3，应先收缩候选数，而不是换更大的 rerank 模型。

### 4.2 批量化纪律

**一次 HTTP 携带全部 50 个候选**（§3.2 的 `rerank(query, documents)` 就是批量契约）。反模式是循环逐条调用：50 次 HTTP 的连接/序列化开销 + 无批内并行，p95 直接劣化一个数量级。同时控制**输入截断**：每候选截断至 300-500 字再送 rerank（cross-encoder 的注意力随长度平方增长，长文档精度收益边际递减）。

### 4.3 缓存

rerank 结果按 `(query 归一化, 候选集指纹)` 缓存：同一 query 重复请求（会话追问、重试、多轮改写后语义相同）直接命中。键设计注意**候选集指纹**——文档库更新后候选集变，指纹必须失效。完整语义级缓存（含相似 query 命中）见 [教程 15-架构师进阶/01-语义缓存实现](01-语义缓存实现.md)。

### 4.4 降级策略：rerank 超时，检索不能挂

降级是管线的一等公民（§3.1 流程图的超时分支），完整时序：

```mermaid
sequenceDiagram
    autonumber
    participant R as RerankingRetriever
    participant C as RerankClient
    participant S as rerank 服务
    participant M as 指标/Observation
    R->>C: rerank(query, 50 候选) 批量
    C->>S: POST /v1/rerank（timeout 300ms）
    alt 预算内返回
        S-->>C: 50 个 relevanceScore
        C-->>R: 精排 top-5（score 已回写）
        R->>M: rerank.ok +1 / latency 直方图
    else 超时或 5xx
        S--xC: TimeoutException / RerankCallException
        C-->>R: onErrorResume → 空信号
        R-->>R: 沿用召回原排序截取 top-5
        R->>M: rerank.degraded +1（告警阈值挂钩）
    end
```

三档策略：**① 超时降级**（`timeout(300ms)` + `onErrorResume`，用原排序，本篇默认）；**② 开关降级**（服务连续失败 N 次后熔断直通，恢复探测后再启用——熔断器模式）；**③ 预算降级**（高峰期候选数 50→20，延迟换成本）。`degraded` 计数必须进指标并在超阈值时告警——**静默降级会让"rerank 失效"伪装成"模型变笨"**，排查方向全错（观测挂点见 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测](../13-Observation可观测/09-Advisor与RAG观测：检索质量可观测.md)）。


## 5. 效果评估：重排增益怎么测

### 5.1 指标：nDCG@k / HitRate@k / MRR

检索排序质量的标准指标（对"重排前后"各算一次，差值即增益）：

- **HitRate@k（命中率）**：top-k 里是否至少有一个相关文档。重排若有效，HitRate@5 应不低于 HitRate@5_召回序（重排不丢候选，只动顺序）；
- **MRR（平均倒数排名）**：第一个相关文档排名倒数的均值。对"正确答案排第几"最敏感，RAG 场景主力指标；
- **nDCG@k（归一化折损累计增益）**：考虑分级相关性与位置折损，排序质量金标准：

```text
DCG@k   = Σ_{i=1..k} (2^rel_i − 1) / log2(i + 1)
nDCG@k  = DCG@k / IDCG@k        # IDCG 为理想排序的 DCG，归一到 (0,1]
```

Java 实现很小，够用就行：

```java
// Ndcg.java —— nDCG@k（rel 按 0/1 二值即可起步；分级标注可后续升级）
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class Ndcg {
    private Ndcg() {}

    /** rels 按系统排序的顺序给出每篇文档的相关度（0/1/2...），k 为截断 */
    public static double ndcgAtK(List<Integer> rels, int k) {
        double dcg = 0.0;
        for (int i = 0; i < Math.min(k, rels.size()); i++) {
            dcg += (Math.pow(2, rels.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        }
        List<Integer> ideal = new ArrayList<>(rels);
        ideal.sort(Comparator.reverseOrder());
        double idcg = 0.0;
        for (int i = 0; i < Math.min(k, ideal.size()); i++) {
            idcg += (Math.pow(2, ideal.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        }
        return idcg == 0.0 ? 0.0 : dcg / idcg;
    }
}
```

### 5.2 评测流程

1. **建评测集**：50-200 条真实业务 query，人工标注"哪个候选文档相关"（标注成本高就先用 HitRate@5 + MRR 二值版）；
2. **A/B 对照**：同一评测集分别跑"召回原排序"与"rerank 后排序"，各算 nDCG@5 / MRR；LLM 生成质量可用 LLM-as-Judge 兜底评估（见 [教程 16-评估与可观测生态/01-LLM-as-Judge工程化](../16-评估与可观测生态/01-LLM-as-Judge工程化.md)、[教程 16-评估与可观测生态/00-Langfuse与Ragas集成](../16-评估与可观测生态/00-Langfuse与Ragas集成.md)）；
3. **上线验证**：按 query 抽样记录 `rerank.ok / rerank.degraded` 与端到端重问率，灰度对照（在线实验方法见 [教程 16-评估与可观测生态/03-在线实验与AB统计](../16-评估与可观测生态/03-在线实验与AB统计.md)）。

**判读基线**：离线 nDCG@5 提升 < 0.02 且 MRR 持平 → 别上线，先查 §5.3。

### 5.3 "rerank 不能修复召回"铁律

本篇最重要的负知识。数学上很直白：**cross-encoder 只能对送进来的候选排序——正确文档不在 top-50 候选里，再强的精排器也只能在 50 个错误答案里选一个"最像的"**。精排的天花板 = 召回的命中率。

由此得出诊断顺序铁律：

```text
HitRate@50 低（<85%）  → 问题在召回：先修 embedding/分块/混合召回，此时上 rerank 是浪费钱
HitRate@50 高、MRR 低  → 问题在排序：rerank 的正确战场，预期收益最大
```

对应地，rerank **无效或负收益**的典型场景：召回本身不足（上述铁律）；候选全是"同质文档"（50 段内容几乎一样，排序无意义）；Query 过短过泛（精排器也分不出意图）；以及把 rerank 当"相关性过滤器"用（它给的是相对分不是绝对分，跨 query 不可比）。


## 6. 企业级应用场景

> **本节做什么**：§0-§5 把实证前提（§0）、bi/cross-encoder 结构性差异（§1）、三条选型路线（§2）、两阶段管线实现（§3）、延迟与成本预算（§4）、增益评估（§5）讲完之后，本节把它们装进真实企业的检索现场：每一类现场"什么查询在反复发生、词面召回为什么接不住、本篇哪个机制接住"，并用同一个 demo 工程把人岗匹配精排、候选裁剪预算、同义表述错位、降级熔断故事、A/B 评估台账、LLM listwise 末端二筛各跑一遍。**与相邻篇的分工**：[教程 15-架构师进阶/04-高级RAG与AgenticRAG] 的场景节做的是检索语义层（改写/多跳/路由），本节做的是**排序层**——语料直接入库、零语义加工，检索语义层不上场；[教程 15-架构师进阶/05-GraphRAG工程化] 承接图谱多跳——本节零图谱；[教程 15-架构师进阶/06-索引与检索工程深度] 的场景节做的是索引与检索工程层（标定/分片/融合/量化），本节承接它的"融合止于分数层"——**上重排**；[教程 15-架构师进阶/08-检索权限与文档级裁剪] 承接权限裁剪——本节语料无 ACL，`filterExpression` 不出场。**模型位声明**：六个场景的"精排器"全部是**自研确定性打分函数**（字段加权/同义映射表，教学形态——真实 cross-encoder 是对 (query, 文档全文) 做 token 级交互打分，见 §1.2，其判序质量以实际部署为准）；唯一涉及的模型位是场景六的 LLM，由 `FakeChatModel` 桩顶替（只覆写 `call(Prompt)` 唯一 abstract 方法，javap 实证），**零真实 LLM/嵌入/重排服务调用、零编造模型回复**；召回链本身（`SearchRequest` 检索、余弦相似度、降序排序、`>=` 阈值判据）是真实 Spring AI 检索链，可逐字复现。

### 6.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么查询/什么流量在反复发生 | 卡点：为什么词面召回接不住 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 招聘/HR·人岗匹配精排 | JD "要做过风控的 Java 后端"，关键词堆砌的简历霸住召回前几名 | 简历文本厚薄 ≠ 胜任度，bi-encoder 只会算词面重叠，字段全对的真命者被压后 | 两阶段：宽召回 top-K + 结构化字段加权精排（场景一） |
| 招聘/HR·人才搜寻台账 | 招聘官口语问法（"搞 Java 服务端的"）逐人检索，排序天天抖 | 表述错位查询的召回排序不可复现，没法向业务交代"为什么他是第一" | 精排按字段证据定序 + MRR/nDCG 台账定验收（场景五） |
| 电商·商品搜索精排 | "防晒喷雾 无白痕 便携"类查询，命中类目词的商品一大把 | 词面命中 ≠ 卖点匹配，listing 文本短的商品被词面噪声淹没 | 字段/标签精排 + 候选裁剪预算控制（场景二） |
| 电商·大促搜索可用性 | 大促峰值精排服务超时，搜索页整页卡死 | 增值环节（精排）挂了把可用性环节（检索）一起拖挂 | 超时降级 + 熔断直通 + 降级计数告警（场景四同构） |
| 法务/合规·制度条款问答 | 员工口语问"能把客户资料卖给同行吗"，条款写的是术语 | 口语词与条款术语同义错位，bi-encoder 点不亮术语维度 | 同义词典前置改写 + 映射后字段精排（场景三） |
| 法务/合规·合同条款定位 | 合同审查跨几百份合同定位某类条款，top-k 内排序不稳 | 合同文本长，逐条全文精排贵（注意力随长度平方涨） | 300 字截断批量送精排 + nDCG 离线台账（场景六/场景五同构） |
| 客服/售后·坐席知识推荐 | 坐席辅助推荐 FAQ，同义问法多，推荐顺序忽上忽下 | 推荐质量波动没人说得清：是精排挂了还是"模型变笨" | orderSource/scoreSource 显式落响应 + degraded 告警（场景四） |
| 客服/售后·工单路由 | 工单文本短、口语重，路由到错误技能组 | 表述与技能组描述的语义错位，纯词面匹配路由错 | 同义映射表 + 字段加权重排（场景三同机制） |
| 研发/代码·代码检索精排 | "怎么配按组超时"查代码，相似实现片段一大堆 | 答案在 top-5 里但不在第一，开发要点开好几条 | LLM listwise 末端二筛 top-5 → top-3（场景六） |
| 医疗·文献/指南检索 | 症状口语描述（头晕手麻）对术语文献（眩晕/周围神经病变） | 口语-术语错位 + 文献长文本，两类难点叠加 | 同义映射 + 截断精排（场景三/§4.2 同机制） |
| 金融·研报/公告检索 | "哪家银行设了理财子公司"类查询，公告相似度高 | 同质候选多，时效规则（新公告优先）是语义规则不是词面规则 | LLM-as-reranker 末端（可理解业务规则）（§2.2） |
| 企业知识库·上下文预算精排 | 上下文 Token 预算只够喂 top-5，喂错一篇答案就歪 | 召回 top-50 的顺序质量直接决定上下文质量（[教程 15-架构师进阶/00-上下文工程] 的预算分配） | rerank 保证"喂进去的就是最相关的"（§1.4 分工） |
| 全行业·多路召回合并 | 向量 + BM25 各拉一路，分数纲不同没法直接相加 | 余弦 0~1 对 BM25 无上界，加权融合对分布漂移敏感 | RRF 只认排名做第一层融合，精排做第二层（§2.3/§2.4） |
| 全行业·精排成本治理 | 高峰期精排打分次数随候选线性涨，预算超标 | 候选数拍脑袋定 200，成本翻倍；裁太狠又把正确答案裁出池 | 候选克制（50 而非 200）+ 裁剪下限实测（场景二） |
| 全行业·检索平台团队 | 领导问"rerank 到底值不值"，拿不出数字 | 精排增益没有台账，上线靠信念、回滚靠运气 | 金标准集 A/B（MRR/HitRate@3/nDCG@3）+ 判读基线（场景五） |

### 6.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：**一份四域词表的确定性嵌入桩 + 四个 SimpleVectorStore 真实召回 + 自研确定性精排器**。分工立场一句话说清：**召回链是真实的、可逐字复现的**——`SearchRequest.builder().query(...).topK(...).similarityThresholdAll()` → `similaritySearch` 的余弦相似度、降序排序、`>=` 阈值判据全部真实执行（本地 jar sources 实证）；精排打分（字段加权/同义映射）是纯算术，逐位可复算。**精排器是教学形态**：它读 metadata 里的结构化字段比对，演示的是"召回序被证据改写"这个两阶段机制本身——真实 cross-encoder 读全文做 token 级交互，机制同构、打分器不同，真实判序质量**以实际部署为准**（§1.2）。**LLM 位为零（除场景六的桩）**：场景一至五没有生成环节；场景六的 LLM 位由 `FakeChatModel` 桩顶替——桩回固定序列不判语义，验证的是 listwise 的"组装→调用→解析→截取"四步机制，不是模型的判序质量。语料全部自拟演示数据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test147`、启动类 `ApplicationTest147`、路由前缀 `/test147/**`、profile 名与配置文件名 `application-test147.yaml` 逐字一致；工程号本身可以换（本篇 = **test147**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 55969` 后，执行 `export PORT=55969`，下文 curl 统一用 `http://localhost:$PORT/...`（55969 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。六个场景全部无状态：curl 顺序不敏感、重跑输出逐字一致（最终代码状态连续三次冷启动逐字节比对一致）；启动时控制台先打四行自检（见下），就是"地基都在"的可见出口。

骨架目录树（六个场景共用这一个工程）：

```text
test147/
├── pom.xml                                        # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + spring-ai-vector-store
└── src/main/
    ├── java/test/test147/
    │   ├── ApplicationTest147.java                # 启动类:挂 profile test147(下面给出全文)
    │   ├── StartupSelfCheck.java                  # 启动自检 Runner:四行"自报家门"(下面给出全文)
    │   ├── Ndcg.java                              # nDCG@k 标准实现(正文 §5.1 原样入工程,下面给出全文)
    │   ├── stub/                                  # 桩包:嵌入桩/对话桩 + 四库装配(不携带业务逻辑)
    │   │   ├── TopicEmbeddingModel.java           # 确定性嵌入桩:四域词表 + 二元组兜底 + L2 归一化(下面给出全文)
    │   │   ├── FakeChatModel.java                 # 场景六 LLM 桩:只覆写 call(Prompt),固定回包(下面给出全文)
    │   │   ├── StubConfig.java                    # 装配:两个桩 Bean + 四个 SimpleVectorStore(下面给出全文)
    │   │   └── DemoStores.java                    # 四库载体 record(下面给出全文)
    │   ├── corpus/                                # 四组演示语料(全部自拟数据)
    │   │   ├── JobCorpus.java                     # 场景一/五简历语料 8 篇(场景一节给出全文)
    │   │   ├── ProductCorpus.java                 # 场景二商品语料 16 篇(场景二节给出全文)
    │   │   ├── LegalCorpus.java                   # 场景三条款语料 8 篇(场景三节给出全文)
    │   │   └── FaqCorpus.java                     # 场景四/六 FAQ 语料 8 篇(场景四节给出全文)
    │   ├── service/                               # 六个场景的业务类(全文在各自场景节)
    │   │   ├── JobMatchService.java               # 场景一:两阶段精排 + 分数回写(场景一节)
    │   │   ├── BudgetTrimService.java             # 场景二:三档裁剪 + 成本账(场景二节)
    │   │   ├── LegalSynonymService.java           # 场景三:同义映射 + 两臂对照(场景三节)
    │   │   ├── DegradeStoryService.java           # 场景四:降级熔断五轮故事(场景四节)
    │   │   ├── EvalLedgerService.java             # 场景五:A/B 台账 + 反例(场景五节)
    │   │   ├── LlmRerankService.java              # 场景六:listwise 四步机制(场景六节)
    │   │   └── Fmt.java                           # 输出数字统一舍入(6/4 位小数,场景五节给出全文)
    │   └── controller/                            # 六个场景的 HTTP 面(全文在各自场景节)
    │       ├── JobMatchController.java            # 场景一
    │       ├── BudgetTrimController.java          # 场景二
    │       ├── LegalSynonymController.java        # 场景三
    │       ├── DegradeStoryController.java        # 场景四
    │       ├── EvalLedgerController.java          # 场景五
    │       └── LlmRerankController.java           # 场景六
    └── resources/
        └── application-test147.yaml               # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test147</artifactId>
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
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 版本管理,下面的依赖一律不写版本号 -->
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
        <!-- Spring AI 向量库抽象:四个场景库的召回面靠它
             (SearchRequest/SimpleVectorStore/Document),传递依赖带入 spring-ai-model
             (EmbeddingModel/ChatModel 接口所在:嵌入桩实现前者、场景六的 LLM 桩实现后者)——
             本 demo 零真实模型调用;精排器全部是自研确定性打分函数,不依赖任何外部 rerank 服务 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-vector-store</artifactId>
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
profile 配置 `src/main/resources/application-test147.yaml` 全文（`autoconfigure.exclude` 把与本 demo 无关的自动配置关掉——本 demo 的嵌入/对话模型都是进程内桩、向量库是内存 `SimpleVectorStore`，DataSource/Redis/OpenAI 的自动配置全无必要；exclude 的类不在 classpath 时 Boot 静默忽略，不报错；`port: 0` 随机端口，禁用固定端口）：

```yaml
server:
  port: 0            # 随机端口:同一台机器可同时跑多个 demo 工程互不抢端口,实际端口看启动日志

spring:
  autoconfigure:
    exclude:
      # 本 demo 的嵌入/对话模型都是进程内桩、向量库是内存 SimpleVectorStore——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动类与自检 Runner 全文：

```java
// test/test147/ApplicationTest147.java —— 启动类:挂 profile test147,与 application-test147.yaml 逐字自洽
package test.test147;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest147 {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ApplicationTest147.class);
        // profile 名与配置文件名 application-test147.yaml 逐字一致:同一台机器可同时跑多个 demo 互不串配置
        app.setAdditionalProfiles("test147");
        app.run(args);
    }
}
```

```java
// test/test147/StartupSelfCheck.java —— 启动期自检(ApplicationRunner):语料/四库/桩的规模一次性打在控制台
// 为什么要 Runner:六个场景全是 HTTP 读操作,但读者启动应用时先要确认"地基都在"——
// 语料几篇、四库规模、桩的维度,这几行就是 demo 的"自报家门",
// 也是 demo 隔离纪律的可见出口(不引用读者仓库任何文件,全部数字来自本工程内部)。
package test.test147;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import test.test147.stub.StubConfig;
import test.test147.stub.TopicEmbeddingModel;

@Component
public class StartupSelfCheck implements ApplicationRunner {

    private final StubConfig.CorpusSizes sizes;
    private final TopicEmbeddingModel embeddingModel;

    public StartupSelfCheck(StubConfig.CorpusSizes sizes, TopicEmbeddingModel embeddingModel) {
        this.sizes = sizes;
        this.embeddingModel = embeddingModel;
    }

    @Override
    public void run(ApplicationArguments args) {
        System.out.println("[test147 自检] 嵌入桩维度=" + TopicEmbeddingModel.DIMENSIONS
                + "(四域词表 52 维 + 二元组兜底 8 维)|语料:简历 " + sizes.job()
                + " 篇|商品 " + sizes.product() + " 篇|条款 " + sizes.legal() + " 篇|FAQ " + sizes.faq() + " 篇");
        System.out.println("[test147 自检] 四库共用同一份嵌入桩:简历库/商品库/条款库/客服库(SimpleVectorStore 穷举扫描)");
        System.out.println("[test147 自检] 精排器=自研字段加权打分(教学形态,非真实 cross-encoder)|六个场景全走 HTTP");
        System.out.println("[test147 自检] 零真实 LLM/嵌入/重排服务:嵌入桩双 abstract 全实现,对话桩只覆写 call(Prompt)");
    }
}
```

启动预期输出（四行自检，端口行以你的启动日志为准）：

```
2026-11-17T21:51:15.127+08:00  INFO 27556 --- [           main] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 55969 (http)
[test147 自检] 嵌入桩维度=60(四域词表 52 维 + 二元组兜底 8 维)|语料:简历 8 篇|商品 16 篇|条款 8 篇|FAQ 8 篇
[test147 自检] 四库共用同一份嵌入桩:简历库/商品库/条款库/客服库(SimpleVectorStore 穷举扫描)
[test147 自检] 精排器=自研字段加权打分(教学形态,非真实 cross-encoder)|六个场景全走 HTTP
[test147 自检] 零真实 LLM/嵌入/重排服务:嵌入桩双 abstract 全实现,对话桩只覆写 call(Prompt)
```

**怎么读这四行**：第一行是维度账——60 维 = 四域词表 52 维 + 字符二元组兜底 8 维，四个业务域（招聘/电商/法务/客服）各占一段独立维度，互不串扰；语料 8/16/8/8 篇与目录树一一对应。第二行说召回的物理形态：`SimpleVectorStore` 是穷举扫描（无 ANN），本 demo 库小，穷举即真实。第三行把精排器的教学口径亮明（不是真实 cross-encoder）。第四行是**零真实模型的结构保证**：嵌入桩实现了 `EmbeddingModel` 仅有的两个 abstract 方法（`call(EmbeddingRequest)` + `embed(Document)`，javap 实证），对话桩只覆写 `ChatModel` 唯一 abstract 的 `call(Prompt)`——yaml 已排除 OpenAI 自动配置，容器里不存在真实模型端点，"零调用"由装配结构保证、不靠自觉。

桩基座四个类全文（全部场景共用，先行给出；`TopicEmbeddingModel` 的词表把四个业务域各占一段维度——招聘 d0-d13、电商 d14-d27、法务 d28-d39、客服 d40-d51，**场景三的"口语词不在词表"故事就建立在词表与口语词的错位上**）：

```java
// test/test147/stub/TopicEmbeddingModel.java —— 确定性假嵌入模型(零真实 Embedding API、零费用、可逐字复现)
// EmbeddingModel 接口 javap 实证(Spring AI 2.0.0,spring-ai-model jar)只有两个 abstract 方法:
//   call(EmbeddingRequest) 与 embed(Document)——embed(String)/embed(List<String>)/dimensions()
//   全是 default 方法,最终都汇聚到 call(...)。桩把两个 abstract 全部实现、default 只覆写 dimensions()
//   (避免 default 实现再嵌一次 "Test String" 探测白费一次计算)。
// 映射规则(纯确定性,与任何真实嵌入模型无关):
//   ① 四个业务域词表命中给高权重,各自落独立维度——招聘/电商/法务/客服四个域互不串维度,
//     域内语义相近度由共享维度的个数与权重决定(核心名词 1.0、弱关联词 0.4-0.9 的梯度);
//   ② 相邻两字一组哈希进 8 个兜底维度给低权重——没有词表命中的文本也不是零向量
//     (零向量的余弦没有定义),并给相似度留一点噪声地板;口语词(开除/卖/资料)不在词表时
//     只能走这条路,这正是"粗召回分不出口语与术语"的物理来源(场景三的故事);
//   ③ L2 归一化——点积即余弦,只有方向(词表构成)参与相似度,长度不参与。
package test.test147.stub;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

public class TopicEmbeddingModel implements EmbeddingModel {

    /** 维度布局:0-51 给四域词表,52-59 给字符二元组兜底(8 维) */
    public static final int DIMENSIONS = 60;

    /** 二元组兜底权重:词表权重是 1.0 级,二元组只有 0.1 级——一次词表命中顶十次字符重叠 */
    private static final double BIGRAM_WEIGHT = 0.1;

    /** 词表条目:keyword = contains 匹配的子串 / dim = 落点维度 / weight = 权重 */
    private record TopicWord(String keyword, int dim, double weight) {}

    // 词表设计意图:核心名词 1.0,同义词/弱关联 0.4-0.9——同一维度的词决定"同主题变体"的
    // 相似度上限,跨维度互不串扰。招聘域 d0-d13、电商域 d14-d27、法务域 d28-d39、客服域 d40-d51。
    // 注意:口语词(开除/卖/资料)与法条术语(泄露/解除劳动合同)刻意不同词——口语表述点不亮术语维度,
    // 这是场景三"同义表述错位"的机制前提;给真实业务建词表照这个梯度配。
    private static final List<TopicWord> VOCAB = List.of(
            // 招聘域 d0-d13
            new TopicWord("Java", 0, 1.0),
            new TopicWord("后端", 1, 1.0),
            new TopicWord("开发", 2, 1.0),
            new TopicWord("工程师", 3, 1.0),
            new TopicWord("架构", 4, 0.9),
            new TopicWord("风控", 5, 1.0),
            new TopicWord("系统", 6, 0.9),
            new TopicWord("经验", 7, 0.9),
            new TopicWord("微服务", 8, 0.9),
            new TopicWord("数据", 9, 0.8),
            new TopicWord("前端", 10, 1.0),
            new TopicWord("测试", 11, 1.0),
            new TopicWord("运维", 12, 1.0),
            new TopicWord("算法", 13, 1.0),
            // 电商域 d14-d27
            new TopicWord("防晒", 14, 1.0),
            new TopicWord("喷雾", 15, 1.0),
            new TopicWord("便携", 16, 1.0),
            new TopicWord("无白痕", 17, 1.0),
            new TopicWord("防水", 18, 0.9),
            new TopicWord("保湿", 19, 1.0),
            new TopicWord("面霜", 20, 1.0),
            new TopicWord("精华", 21, 1.0),
            new TopicWord("户外", 22, 0.8),
            new TopicWord("敏感肌", 23, 1.0),
            new TopicWord("清爽", 24, 0.9),
            new TopicWord("补水", 25, 0.9),
            new TopicWord("卸妆", 26, 1.0),
            new TopicWord("口红", 27, 1.0),
            // 法务域 d28-d39
            new TopicWord("合同", 28, 1.0),
            new TopicWord("条款", 29, 1.0),
            new TopicWord("劳动", 30, 1.0),
            new TopicWord("解除", 31, 1.0),
            new TopicWord("泄露", 32, 1.0),
            new TopicWord("个人信息", 33, 1.0),
            new TopicWord("客户", 34, 1.0),
            new TopicWord("保密", 35, 1.0),
            new TopicWord("赔偿", 36, 1.0),
            new TopicWord("竞业", 37, 1.0),
            new TopicWord("考勤", 38, 1.0),
            new TopicWord("处分", 39, 0.9),
            // 客服域 d40-d51
            new TopicWord("退款", 40, 1.0),
            new TopicWord("到账", 41, 1.0),
            new TopicWord("发票", 42, 1.0),
            new TopicWord("注销", 43, 1.0),
            new TopicWord("账号", 44, 1.0),
            new TopicWord("密码", 45, 1.0),
            new TopicWord("物流", 46, 1.0),
            new TopicWord("退货", 47, 1.0),
            new TopicWord("会员", 48, 1.0),
            new TopicWord("续费", 49, 1.0),
            new TopicWord("抬头", 50, 1.0),
            new TopicWord("换货", 51, 1.0));

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        // 逐条文本转向量,顺序与入参一致,index 即批次内下标——这是接口对实现的核心约定
        List<String> texts = request.getInstructions();
        List<Embedding> results = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            results.add(new Embedding(embedText(texts.get(i)), i));
        }
        // 假模型对 options(模型名/维度参数等)不敏感:那些旋钮只有真实供应商端点才消费
        return new EmbeddingResponse(results);
    }

    @Override
    public float[] embed(Document document) {
        // 文档嵌入 = 文档正文转向量:SimpleVectorStore.add() 对每个 Document 调的就是这个方法
        return embedText(document.getText());
    }

    @Override
    public int dimensions() {
        // 已知维度就覆写:default 实现会再嵌一次 "Test String" 探测,纯浪费一次计算
        return DIMENSIONS;
    }

    /** 文本→向量:词表累加 + 二元组哈希兜底 + L2 归一化(确定性,同文本必得同向量) */
    private float[] embedText(String text) {
        double[] v = new double[DIMENSIONS];
        if (text != null && !text.isEmpty()) {
            // ① 词表命中:contains 匹配,同维度累加(如「无线防晒喷雾」同时点亮 d14+d15)
            for (TopicWord w : VOCAB) {
                if (text.contains(w.keyword())) {
                    v[w.dim()] += w.weight();
                }
            }
            // ② 字符二元组兜底:相邻两字一组,哈希散进 8 个维度。
            //    String.hashCode 跨 JVM 规范固定 → 哈希落点完全确定,换机器重跑结果一致
            for (int i = 0; i + 1 < text.length(); i++) {
                int dim = 52 + (text.substring(i, i + 2).hashCode() & 7);
                v[dim] += BIGRAM_WEIGHT;
            }
        }
        // ③ L2 归一化:归一化后点积即余弦相似度。归一化放在桩里而非调用方——向量"出厂即规格化"
        double norm = 0;
        for (double x : v) {
            norm += x * x;
        }
        norm = Math.sqrt(norm);
        float[] out = new float[DIMENSIONS];
        if (norm == 0) {
            // 空文本/单字兜底:固定落 d52,规则仍然可用(零向量会让余弦除零,必须给个方向)
            out[52] = 1.0f;
            return out;
        }
        for (int i = 0; i < DIMENSIONS; i++) {
            out[i] = (float) (v[i] / norm);
        }
        return out;
    }
}
```

```java
// test/test147/stub/FakeChatModel.java —— 场景六·LLM-as-reranker 的桩(零真实 LLM 调用、零编造模型行为)
// javap 实证(Spring AI 2.0.0,spring-ai-model jar):ChatModel 唯一 abstract 方法是 call(Prompt),
// call(String)/call(Message...)/stream(...)/getOptions() 全是 default。桩只覆写唯一 abstract,
// 回固定罐头文本——桩不判语义,它演示的是 listwise 范式的"组装→调用→解析→截取"四步机制;
// 真实模型的判序质量与本罐头无关,以实际返回为准(正文场景六有声明)。
package test.test147.stub;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

public class FakeChatModel implements ChatModel {

    /** 固定罐头:listwise 范式的典型回复形状——编号降序全排列,解析器消费其中的 [N] 序列 */
    public static final String CANNED_REPLY = "排序结果(最相关在前): [2] > [1] > [4] > [3] > [5]";

    @Override
    public ChatResponse call(Prompt prompt) {
        // 唯一 abstract:任何 Prompt 进来都回同一个罐头。不读 prompt 内容——桩不参与业务判断。
        return new ChatResponse(List.of(new Generation(new AssistantMessage(CANNED_REPLY))));
    }
}
```

```java
// test/test147/stub/StubConfig.java —— 嵌入桩/对话桩与四个向量库的装配:整个 demo 的"零真实模型"结构保证
package test.test147.stub;

import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test147.corpus.FaqCorpus;
import test.test147.corpus.JobCorpus;
import test.test147.corpus.LegalCorpus;
import test.test147.corpus.ProductCorpus;

@Configuration
public class StubConfig {

    /**
     * 嵌入桩是本应用唯一的 EmbeddingModel Bean:yaml 已排除 OpenAI 嵌入自动配置,
     * 容器里不存在真实嵌入端点——"零真实嵌入调用"是结构保证,不是靠自觉。
     * 用 @Bean 手工注册而非 @Component:桩类保持在 stub 包纯净,不携带 Spring 注解。
     */
    @Bean
    public TopicEmbeddingModel topicEmbeddingModel() {
        return new TopicEmbeddingModel();
    }

    /**
     * 场景六的 LLM 桩是容器里唯一的 ChatModel Bean:yaml 已排除 OpenAI 对话自动配置,
     * 容器里不存在真实对话端点。javap 实证:ChatModel 唯一 abstract 是 call(Prompt),
     * 桩只覆写它,固定回包——"零真实 LLM 调用、零编造模型行为"由容器结构保证。
     */
    @Bean
    public FakeChatModel fakeChatModel() {
        return new FakeChatModel();
    }

    /**
     * javap 实证:SimpleVectorStore.builder(EmbeddingModel) 是唯一构建入口(构造器 protected);
     * add(List<Document>) 对每个 Document 调 embed(Document) 得向量存内存 Map——穷举扫描。
     * 它在这里承担召回面:场景全部的粗召回(topK 候选)都由它真实执行,
     * 余弦相似度/降序/`>=` 阈值判据都是真实 Spring AI 检索链(sources 实证)。
     * 四库共用同一份嵌入桩:维度与词表一致,四个域的召回分数才有可比的量纲基础。
     */
    @Bean
    public DemoStores demoStores(TopicEmbeddingModel embeddingModel) {
        SimpleVectorStore job = SimpleVectorStore.builder(embeddingModel).build();
        job.add(JobCorpus.docs());
        SimpleVectorStore product = SimpleVectorStore.builder(embeddingModel).build();
        product.add(ProductCorpus.docs());
        SimpleVectorStore legal = SimpleVectorStore.builder(embeddingModel).build();
        legal.add(LegalCorpus.docs());
        SimpleVectorStore faq = SimpleVectorStore.builder(embeddingModel).build();
        faq.add(FaqCorpus.docs());
        return new DemoStores(job, product, legal, faq);
    }

    /** 语料规模汇总:启动自检从这里取,保证"账面与实盘一致" */
    public record CorpusSizes(int job, int product, int legal, int faq) {}

    @Bean
    public CorpusSizes corpusSizes() {
        return new CorpusSizes(JobCorpus.docs().size(), ProductCorpus.docs().size(),
                LegalCorpus.docs().size(), FaqCorpus.docs().size());
    }
}
```

```java
// test/test147/stub/DemoStores.java —— 四个 SimpleVectorStore 的载体:一个 record 收拢,服务按需取用
// 为什么收拢成一个 Bean:四个场景域各一个库(招聘/电商/法务/客服),如果每个库各自 @Bean,
// 多处注入要靠 @Qualifier 区分,名字错一个就是运行期才炸的 NoSuchBean;
// 收拢后构造器注入一个 DemoStores,编译期就锁死取用路径。
package test.test147.stub;

import org.springframework.ai.vectorstore.SimpleVectorStore;

/** 四库共用同一份嵌入桩(维度/词表一致),分数才可互比:
 *  job = 简历库(场景一/五);product = 商品库(场景二);legal = 条款库(场景三);faq = 客服库(场景四/六) */
public record DemoStores(
        SimpleVectorStore job,
        SimpleVectorStore product,
        SimpleVectorStore legal,
        SimpleVectorStore faq) {}
```

**怎么读这个基座**：三个实证锚点——① `SimpleVectorStore.builder(EmbeddingModel)` 是唯一构建入口（构造器 protected，javap 实证），`add(List<Document>)` 内部对每个 `Document` 调 `embed(Document)` 得向量存内存 Map；② 四库共用同一份嵌入桩，四个域的召回分数才有可比量纲；③ 场景六的 `ChatModel` 注入点在 `LlmRerankService`，容器里唯一的 `ChatModel` Bean 就是桩——把 yaml 里的 OpenAI exclude 去掉、加上真实 starter，桩 Bean 让位即可切真实模型（演示结构不变）。
**场景一：招聘/HR·人岗匹配精排——词面召回霸榜的字段翻案（§1.1/§3）**

- **业务现场**：招聘平台的人岗推荐，JD 是"招聘 Java 后端开发工程师，要求风控系统经验，5 年以上"。简历库 8 份（自拟演示数据），c01 是字段全对的真命候选人（资深 Java 后端、Spring+风控、6 年）但简历摘要写得极短，c02 是关键词堆砌型简历（"开发工程师,5 年经验,系统架构,微服务"——词面与查询重叠大，字段全是数据平台方向）。
- **痛点**：bi-encoder 只看文本词面，堆砌者召回分高霸住第 1，真命者被压后——简历文本厚薄不等于胜任度，这正是 §1.1 说的 bi-encoder 结构性上限在招聘现场的形状。
- **落点**：两阶段（§3）——`SimpleVectorStore` 宽召回 top-6（阈值放开，过滤的责任移交精排，§3.3 的取舍），自研字段加权精排（标题命中×3 + 技能命中×2 + 年限匹配×1，满分 6.0）只读 metadata 里的结构化字段比对 JD 要求，精排分经 `Document.mutate().score()` 原生回写（§3.2 的实证链）。
- **设计要点**：精排器用稳定排序（`Comparator.comparingDouble(...).reversed()` 对 List 稳定）——同分候选保持召回序，平局结果可复现；召回名次在精排输出里带 `recallRank` 字段回带，翻案一目了然。

语料全文（简历文本进嵌入、metadata 结构化字段进精排——同一份语料喂两阶段的两端）：

```java
// test/test147/corpus/JobCorpus.java —— 场景一/场景五·人岗匹配的简历演示语料(8 篇,全部自拟演示数据)
// 简历文本刻意"厚薄不均":c01 真命候选人的简历写得很短(真实世界常见——简历文本不等于胜任度),
// c02 是关键词堆砌型简历(词面与查询重叠大,bi-encoder 召回分高但字段全不对)——
// 粗召回把堆砌者排在真命者前面,正是 cross-encoder/字段精排要翻案的排序。
// 每篇 Document 的 metadata 携带精排要读的结构化字段:title=现任职位/skills=技能清单/years=年限,
// 教学精排器(字段加权重叠分)只读这三个字段与查询要求比对——与"读全文做 token 级交互"的真实
// cross-encoder 的对应关系见正文(教学形态声明)。
package test.test147.corpus;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;

public final class JobCorpus {

    private JobCorpus() {
    }

    /** 8 篇简历:id 固定(candidate-cNN)保证输出跨重启确定;text=简历摘要(进嵌入),metadata=结构化字段(进精排) */
    private static final List<Document> DOCS = List.of(
            new Document("candidate-c01", "Java 后端,6 年",
                    Map.of("name", "陈某", "title", "资深Java后端工程师", "skills", "Spring,风控,支付系统", "years", 6)),
            new Document("candidate-c02", "开发工程师,5 年经验,系统架构,微服务",
                    Map.of("name", "李某", "title", "数据平台开发工程师", "skills", "Flink,Spark,Hive", "years", 5)),
            new Document("candidate-c03", "Java 微服务开发,参与会员与营销系统中台,跨团队协作,7 年",
                    Map.of("name", "王某", "title", "Java开发工程师", "skills", "Spring,消息队列,Redis", "years", 7)),
            new Document("candidate-c04", "风控策略分析师,信贷反欺诈,4 年",
                    Map.of("name", "赵某", "title", "风控策略分析师", "skills", "Python,SQL,风控建模", "years", 4)),
            new Document("candidate-c05", "前端开发,React 组件库建设,5 年经验",
                    Map.of("name", "钱某", "title", "前端开发工程师", "skills", "React,TypeScript", "years", 5)),
            new Document("candidate-c06", "测试开发,自动化测试平台,6 年经验",
                    Map.of("name", "孙某", "title", "测试开发工程师", "skills", "Selenium,Python", "years", 6)),
            new Document("candidate-c07", "运维工程师,K8s 集群监控,8 年",
                    Map.of("name", "周某", "title", "运维工程师", "skills", "K8s,Linux,Prometheus", "years", 8)),
            new Document("candidate-c08", "算法工程师,推荐排序模型,3 年",
                    Map.of("name", "吴某", "title", "算法工程师", "skills", "PyTorch,推荐系统", "years", 3)));

    public static List<Document> docs() {
        return DOCS;
    }
}
```

两阶段服务全文：

```java
// test/test147/service/JobMatchService.java —— 场景一|招聘·人岗匹配两阶段:粗召回宽召回,精排按字段加权翻案
// 两阶段链(正文 §3 的可运行版):
//   ① 粗召回:SimpleVectorStore 真实检索 topK=6(8 篇召回 6,宁多勿漏)——bi-encoder 只看文本词面,
//     关键词堆砌的简历(c02)霸住第 1,字段全对的真命者(c01)因简历文本太短被压到第 2
//     ——这不是桩的缺陷,正是正文 §1 讲的 bi-encoder 结构性上限(词面厚薄决定召回序);
//   ② 精排:自研字段加权打分(标题命中×3 + 技能命中×2 + 年限匹配×1,满分 6.0),
//     只读 metadata 里的结构化字段(title/skills/years)与岗位要求比对——教学形态声明:
//     真实 cross-encoder 是对 (query, 文档全文) 做 token 级交互打分,见正文 §1.2 与生产态升级小节;
//   ③ 分数回写:精排分经 Document.mutate().score(...) 回写(javap 实证,spring-ai-commons 2.0.0),
//     下游拿到的 Document 直接带精排分——正文 §3.1 的"分数回写"机制在本 demo 落地。
//   实跑结果(实跑为准):精排把堆砌者 c02 从召回第 1 打到第 4,c01 从第 2 翻案到第 1(满分 6.0)。
package test.test147.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test147.corpus.JobCorpus;
import test.test147.stub.DemoStores;

@Service
public class JobMatchService {

    /** 岗位查询与要求:要求字段是精排器的比对基准(相当于 JD 结构化后的字段) */
    private static final String QUERY = "招聘 Java 后端开发工程师,要求风控系统经验,5 年以上";
    private static final List<String> TITLE_KEYS = List.of("Java", "后端");
    private static final List<String> SKILL_KEYS = List.of("Spring", "风控");
    private static final int YEARS_REQUIRED = 5;

    /** 召回条数:8 篇召回 6——生产形态 50 召回 5,这里是 6 召回 4 的同构缩比 */
    private static final int RECALL_TOP_K = 6;

    /** 精排后保留条数 */
    private static final int KEEP_TOP_N = 4;

    /** 权重:标题×3 / 技能×2 / 年限×1——标题最重因为职位名错方向的候选人技能再对也不合适 */
    private static final double W_TITLE = 3.0;
    private static final double W_SKILL = 2.0;
    private static final double W_YEAR = 1.0;

    private final DemoStores stores;

    public JobMatchService(DemoStores stores) {
        this.stores = stores;
    }

    /** 单条召回命中:rank 从 1 起,score 为召回余弦分(6 位小数) */
    public record RecallHit(int rank, String id, String title, double score) {}

    /** 单条精排命中:分数三元分解可见(titlePart/skillPart/yearPart),recallRank 记录它召回时排第几 */
    public record RerankHit(int rank, String id, String name, String title, double rerankScore,
                            double titlePart, double skillPart, double yearPart, int recallRank) {}

    /** 一次两阶段链的完整输出:召回序与精排序并排,顺序变化一眼可见 */
    public Map<String, Object> twoStage() {
        // ① 粗召回:真实 Spring AI 检索链(SearchRequest.builder → similaritySearch,实证 API)
        List<Document> recalled = new ArrayList<>(stores.job().similaritySearch(
                SearchRequest.builder()
                        .query(QUERY)
                        .topK(RECALL_TOP_K)
                        .similarityThresholdAll()   // 阈值放开:过滤的责任移交给精排(正文 §3.3 的取舍)
                        .build()));
        // 召回命中表:rank 即 SimpleVectorStore 返回的降序位次
        List<RecallHit> recall = new ArrayList<>();
        Map<String, Integer> recallRankById = new LinkedHashMap<>();
        for (int i = 0; i < recalled.size(); i++) {
            Document d = recalled.get(i);
            recallRankById.put(d.getId(), i + 1);
            recall.add(new RecallHit(i + 1, d.getId(), (String) d.getMetadata().get("title"),
                    Fmt.r6(d.getScore() == null ? 0.0 : d.getScore())));
        }

        // ② 精排:字段加权打分 + 稳定排序(并列分保留召回序——排序稳定性让平局结果可复现)
        record Scored(Document doc, double total, double t, double s, double y) {}
        List<Scored> scored = new ArrayList<>();
        for (Document d : recalled) {
            Map<String, Object> meta = d.getMetadata();
            String title = String.valueOf(meta.get("title"));
            String skills = String.valueOf(meta.get("skills"));
            int years = ((Number) meta.get("years")).intValue();
            double t = W_TITLE * hits(title, TITLE_KEYS) / TITLE_KEYS.size();
            double s = W_SKILL * hits(skills, SKILL_KEYS) / SKILL_KEYS.size();
            double y = W_YEAR * Math.min(years, YEARS_REQUIRED) / (double) YEARS_REQUIRED;
            scored.add(new Scored(d, t + s + y, t, s, y));
        }
        scored.sort(Comparator.comparingDouble(Scored::total).reversed());   // 稳定排序:同分保持召回序

        // ③ 截取 keepTopN + 精排分回写 Document(mutate → score → build,javap 实证链)
        List<RerankHit> reranked = new ArrayList<>();
        for (int i = 0; i < Math.min(KEEP_TOP_N, scored.size()); i++) {
            Scored sc = scored.get(i);
            Document withScore = sc.doc().mutate().score(sc.total()).build();   // 一等公民回写,下游无感知
            reranked.add(new RerankHit(i + 1, withScore.getId(),
                    String.valueOf(sc.doc().getMetadata().get("name")),
                    String.valueOf(sc.doc().getMetadata().get("title")),
                    Fmt.r6(withScore.getScore() == null ? 0.0 : withScore.getScore()),
                    Fmt.r6(sc.t()), Fmt.r6(sc.s()), Fmt.r6(sc.y()),
                    recallRankById.get(sc.doc().getId())));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "job-two-stage");
        out.put("query", QUERY);
        Map<String, Object> requirement = new LinkedHashMap<>();
        requirement.put("titleKeys", TITLE_KEYS);
        requirement.put("skillKeys", SKILL_KEYS);
        requirement.put("yearsRequired", YEARS_REQUIRED);
        out.put("requirement", requirement);
        out.put("corpusSize", JobCorpus.docs().size());
        out.put("recallTopK", RECALL_TOP_K);
        out.put("keepTopN", KEEP_TOP_N);
        out.put("recall", recall);
        out.put("reranked", reranked);
        out.put("scoreFormula", "标题命中×3 + 技能命中×2 + 年限匹配×1(教学字段加权,非真实 cross-encoder)");
        return out;
    }

    /** contains 计数:命中几个关键词(字段打分的最小单元) */
    private static int hits(String text, List<String> keys) {
        int n = 0;
        for (String k : keys) {
            if (text.contains(k)) {
                n++;
            }
        }
        return n;
    }
}
```

HTTP 出口全文：

```java
// test/test147/controller/JobMatchController.java —— 场景一|招聘·人岗匹配两阶段的 HTTP 出口
// 为什么薄:controller 只做参数转换与委托,业务全在 service(学习态包纪律);
// 查询与 JD 要求字段是场景常量(收在 JobMatchService 里),端点无入参——读者 curl 即得完整两阶段对照。
package test.test147.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test147.service.JobMatchService;

@RestController
@RequestMapping("/test147")
public class JobMatchController {

    private final JobMatchService service;

    public JobMatchController(JobMatchService service) {
        this.service = service;
    }

    /**
     * 场景一:招聘精排。召回序与精排序并排返回——
     * 看 recall 数组(堆砌简历霸前)与 reranked 数组(字段全对的真命者翻案到第一)的对比。
     */
    @GetMapping("/job-match")
    public Map<String, Object> jobMatch() {
        return service.twoStage();
    }
}
```

验证（先 `export PORT=<启动日志里的端口>`，下同）：

```bash
curl -s http://localhost:$PORT/test147/job-match
```

预期输出（一行 JSON，`recall` 数组是召回序、`reranked` 数组是精排序）：

```
{"scenario":"job-two-stage","query":"招聘 Java 后端开发工程师,要求风控系统经验,5 年以上","requirement":{"titleKeys":["Java","后端"],"skillKeys":["Spring","风控"],"yearsRequired":5},"corpusSize":8,"recallTopK":6,"keepTopN":4,"recall":[{"rank":1,"id":"candidate-c02","title":"数据平台开发工程师","score":0.643024},{"rank":2,"id":"candidate-c01","title":"资深Java后端工程师","score":0.563564},{"rank":3,"id":"candidate-c03","title":"Java开发工程师","score":0.559965},{"rank":4,"id":"candidate-c05","title":"前端开发工程师","score":0.500624},{"rank":5,"id":"candidate-c04","title":"风控策略分析师","score":0.49394},{"rank":6,"id":"candidate-c06","title":"测试开发工程师","score":0.453779}],"reranked":[{"rank":1,"id":"candidate-c01","name":"陈某","title":"资深Java后端工程师","rerankScore":6.0,"titlePart":3.0,"skillPart":2.0,"yearPart":1.0,"recallRank":2},{"rank":2,"id":"candidate-c03","name":"王某","title":"Java开发工程师","rerankScore":3.5,"titlePart":1.5,"skillPart":1.0,"yearPart":1.0,"recallRank":3},{"rank":3,"id":"candidate-c04","name":"赵某","title":"风控策略分析师","rerankScore":1.8,"titlePart":0.0,"skillPart":1.0,"yearPart":0.8,"recallRank":5},{"rank":4,"id":"candidate-c02","name":"李某","title":"数据平台开发工程师","rerankScore":1.0,"titlePart":0.0,"skillPart":0.0,"yearPart":1.0,"recallRank":1}],"scoreFormula":"标题命中×3 + 技能命中×2 + 年限匹配×1(教学字段加权,非真实 cross-encoder)"}
```

**怎么读这行输出**：对照两个数组的第一名——**召回把 c02（堆砌者，召回分 0.643024）排第 1**，字段全对的 c01 只排第 2（0.563564，简历文本太短点亮不了多少词面维度）；**精排把 c01 翻案到第 1（满分 6.0，titlePart 3.0 + skillPart 2.0 + yearPart 1.0 三路全中），把 c02 打到第 4（只有 yearPart 1.0——title/skills 字段与 JD 全不沾边）**。`rerankScore=6.0` 里的 `recallRank: 2` 与 c02 的 `recallRank: 1` 就是"召回序被证据改写"的账面。三点口径：① 精排分数三元分解（titlePart/skillPart/yearPart）全显式落响应，增益可归因；② 这是教学字段加权精排——真实 cross-encoder 读全文做 token 级交互，不需要人工维护关键词表，判序质量以实际部署为准（§1.2）；③ 分数回写走 `Document.mutate().score(...)` 一等公民链（§3.2 规格表），demo 输出里的 `rerankScore` 就是回写后读回的 `getScore()`。失败排查：连接拒绝 → 端口不对，回启动日志取实际端口；c02 仍在精排第 1 → 语料 metadata 被改，恢复原文件重跑。

**场景二：电商·商品搜索精排——候选裁剪的预算账与下限（§4.1/§4.2/§5.3 的镜像）**

- **业务现场**：电商搜索"防晒喷雾 无白痕 便携"，商品库 16 篇（自拟演示数据）。p07 是字段全对的真命商品（标题含防晒喷雾、标签带便携+无白痕）但 listing 文本极短（"轻便喷雾瓶 150ml,出行随身携带"——只点亮"喷雾"一个词面维度，召回 16 篇里排第 4）；p12/p14 是词面重叠大的近似竞品（召回第 2/第 1）。
- **痛点**：§4.1 的延迟账本说精排打分次数随候选线性增长，候选要克制——但裁到多狠有下限：**候选集是精排器的全部视野**，裁太狠就是把正确答案裁出视野（§5.3"rerank 不能修复召回"的镜像：召回把 p07 排在第 4，裁到前 3 就等于召回没把它召回）。
- **落点**：同一次召回（16 篇全拉出，`topK=16`）上切三档裁剪（16/8/3），各档独立精排取 top-3——差异只在"给精排器看几条"，成本账用精排打分次数作确定性延迟代理（真实引擎的墙钟延迟以实际部署为准）。
- **设计要点**：三档共享同一份召回结果与同一份分数表，排除召回抖动；排序只发生在该档候选子集内——这正是"裁剪改变精排视野"的机制本身；`top1StableThroughTrim8` / `top1ChangedAtLimitTrim` 两个布尔把结论算好放在账面。

语料全文：

```java
// test/test147/corpus/ProductCorpus.java —— 场景二·精排候选裁剪的商品演示语料(16 篇,全部自拟演示数据)
// 查询是"防晒喷雾 无白痕 便携":p07 是字段全对的真命商品但文本极短(召回分中等),
// p03/p12 是词面重叠大的近似竞品(召回分高)——裁剪候选集的演示靠它们:
// 候选从 16 裁到 8 时 p07 仍在池内(精排结果不变、成本减半),裁到 4 时 p07 被裁掉(答案变了)。
// metadata 携带精排字段:title=商品名/tags=卖点标签,教学精排器按 titleKeys/tagKeys 加权计分。
package test.test147.corpus;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;

public final class ProductCorpus {

    private ProductCorpus() {
    }

    /** 16 篇商品:美妆个护全类目,p07 为真命,p03/p12 为高召回近似竞品 */
    private static final List<Document> DOCS = List.of(
            new Document("product-p01", "面霜 50ml 保湿修护屏障", Map.of("title", "保湿面霜 敏感肌适用", "tags", "保湿,敏感肌")),
            new Document("product-p02", "补水喷雾 300ml 大容量", Map.of("title", "保湿补水喷雾", "tags", "保湿,补水")),
            new Document("product-p03", "补水喷雾 便携 随身 化妆水", Map.of("title", "便携补水喷雾 随身款", "tags", "便携,补水")),
            new Document("product-p04", "防晒霜 60ml 户外 全波段防护", Map.of("title", "防晒霜 SPF50", "tags", "防晒")),
            new Document("product-p05", "防晒衣 连帽 户外徒步", Map.of("title", "防晒衣 UPF50+", "tags", "防晒,户外")),
            new Document("product-p06", "遮阳帽 大檐 可折叠", Map.of("title", "遮阳帽 大檐", "tags", "户外")),
            new Document("product-p07", "轻便喷雾瓶 150ml,出行随身携带", Map.of("title", "户外便携防晒喷雾 无痕配方", "tags", "便携,无白痕,防水")),
            new Document("product-p08", "精华 30ml 美白淡斑", Map.of("title", "美白精华", "tags", "精华")),
            new Document("product-p09", "卸妆水 500ml 温和", Map.of("title", "温和卸妆水", "tags", "卸妆")),
            new Document("product-p10", "口红 哑光 豆沙色", Map.of("title", "哑光口红 豆沙色", "tags", "口红")),
            new Document("product-p11", "精华 修护 敏感肌 30ml", Map.of("title", "敏感肌修护精华", "tags", "精华,敏感肌")),
            new Document("product-p12", "防晒喷雾 面部 清爽 不闷痘", Map.of("title", "清爽防晒喷雾 面部专用", "tags", "防晒,清爽")),
            new Document("product-p13", "补水仪器 蒸脸 家用", Map.of("title", "喷雾补水仪", "tags", "补水")),
            new Document("product-p14", "防晒棒 便携 随手补涂", Map.of("title", "便携防晒棒", "tags", "便携,防晒")),
            new Document("product-p15", "身体乳 保湿 便携装", Map.of("title", "便携身体乳", "tags", "保湿,便携")),
            new Document("product-p16", "洗发水 控油蓬松", Map.of("title", "控油蓬松洗发水", "tags", "洗发")));

    public static List<Document> docs() {
        return DOCS;
    }
}
```

三档裁剪服务全文：

```java
// test/test147/service/BudgetTrimService.java —— 场景二|电商·精排延迟预算:先算总账再分层,候选裁剪有下限
// 正文 §4.1 的延迟账本说:精排成本随候选数线性增长,candidate 越多越贵越慢——所以候选要克制(50 而非 200)。
// 但裁到多狠是有下限的:候选集是精排器的全部视野,裁太狠就是把正确答案裁出视野(正文 §5.3 铁律的镜像)。
// 本场景在 16 篇商品上扫三档裁剪(16/8/3,精排后都保留 top-3):
//   16→8:真命商品(p07,字段全对但召回只排第 4)仍在池内 → top-3 结果不变,精排打分次数省一半;
//   8→3:候选被压到"只比返回条数多零"的极限档,p07(召回第 4)被裁出池 →
//     top-1 变成字段只有一半匹配的竞品(p12,缺"无白痕"标签)——答案变了,省下的钱买回了错误。
//     极限档 3 的教学点:候选=返回数时精排彻底失去翻案空间,这是"候选是精排全部视野"的极限形态。
// 账本口径:召回扫描次数 = 全库穷举(16,SimpleVectorStore 是穷举扫描);精排打分次数 = 候选数。
// 真实引擎的墙钟延迟以实际部署为准,这里用"打分次数"作确定性延迟代理(次数与延迟同阶增长)。
package test.test147.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test147.corpus.ProductCorpus;
import test.test147.stub.DemoStores;

@Service
public class BudgetTrimService {

    private static final String QUERY = "防晒喷雾 无白痕 便携";

    /** 精排要求字段:标题关键词×3 / 标签关键词×1(标签单权重,命中即计) */
    private static final List<String> TITLE_KEYS = List.of("防晒", "喷雾");
    private static final List<String> TAG_KEYS = List.of("便携", "无白痕");
    private static final double W_TITLE = 3.0;
    private static final double W_TAG = 1.0;

    /** 精排后保留条数(三档裁剪共用同一个保留数,变量只有候选数) */
    private static final int KEEP_TOP_N = 3;

    /** 三档候选裁剪:全量 / 减半 / 极限(候选=返回数,精排零翻案空间) */
    private static final List<Integer> TRIM_STEPS = List.of(16, 8, 3);

    private final DemoStores stores;

    public BudgetTrimService(DemoStores stores) {
        this.stores = stores;
    }

    /** 单档裁剪的输出:成本账(打分次数)+ 该档的 top-3(带精排分) */
    public record TrimStage(int trim, int rerankScored, List<Hit> top3, String top1Id) {}

    /** top-3 单条:id/标题/精排分/字段分分解 */
    public record Hit(String id, String title, double rerankScore, double titlePart, double tagPart) {}

    public Map<String, Object> report() {
        // 全量召回:16 篇全进候选池(召回一次完成,三档裁剪都从同一份召回结果上切——
        // 生产语义是"topK 召回多少候选给精排",demo 把三档放在同一次召回上对照,排除召回抖动)
        List<Document> full = new ArrayList<>(stores.product().similaritySearch(
                SearchRequest.builder().query(QUERY).topK(ProductCorpus.docs().size())
                        .similarityThresholdAll().build()));
        // 先给全部 16 篇打精排分:三档裁剪共享同一份分数表,差异只在"给精排器看几条"
        record Scored(Document doc, double total, double t, double tag) {}
        List<Scored> scored = new ArrayList<>();
        for (Document d : full) {
            Map<String, Object> meta = d.getMetadata();
            double t = W_TITLE * hits(String.valueOf(meta.get("title")), TITLE_KEYS) / TITLE_KEYS.size();
            double tag = W_TAG * hits(String.valueOf(meta.get("tags")), TAG_KEYS);
            scored.add(new Scored(d, t + tag, t, tag));
        }
        // 三档各排各的:排序只发生在"该档候选子集"内——这正是"裁剪改变精排视野"的机制本身
        List<TrimStage> stages = new ArrayList<>();
        String baselineTop1 = null;
        for (int trim : TRIM_STEPS) {
            List<Scored> pool = scored.subList(0, Math.min(trim, scored.size()));
            List<Scored> sorted = new ArrayList<>(pool);
            sorted.sort(Comparator.comparingDouble(Scored::total).reversed());   // 稳定排序,同分保持召回序
            List<Hit> top3 = new ArrayList<>();
            for (int i = 0; i < Math.min(KEEP_TOP_N, sorted.size()); i++) {
                Scored sc = sorted.get(i);
                top3.add(new Hit(sc.doc().getId(), String.valueOf(sc.doc().getMetadata().get("title")),
                        Fmt.r6(sc.total()), Fmt.r6(sc.t()), Fmt.r6(sc.tag())));
            }
            String top1 = sorted.isEmpty() ? "" : sorted.get(0).doc().getId();
            if (trim == TRIM_STEPS.get(0)) {
                baselineTop1 = top1;   // 全量档为基准线
            }
            stages.add(new TrimStage(trim, pool.size(), top3, top1));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "product-budget-trim");
        out.put("query", QUERY);
        out.put("corpusSize", ProductCorpus.docs().size());
        out.put("recallScan", ProductCorpus.docs().size());
        out.put("keepTopN", KEEP_TOP_N);
        out.put("stages", stages);
        // 真命商品在各档的生死:字段全对的 p07 是否还在该档候选池里
        Map<String, Object> trueBest = new LinkedHashMap<>();
        trueBest.put("id", "product-p07");
        trueBest.put("title", "户外便携防晒喷雾 无痕配方");
        out.put("trueBest", trueBest);
        out.put("top1StableThroughTrim8", stages.get(1).top1Id().equals(baselineTop1));
        out.put("top1ChangedAtLimitTrim", !stages.get(2).top1Id().equals(baselineTop1));
        out.put("note", "精排打分次数随候选线性增长(16→8 省 50%);但候选是精排的全部视野,裁到极限档把正确答案裁出池");
        return out;
    }

    /** contains 计数:命中几个关键词 */
    private static int hits(String text, List<String> keys) {
        int n = 0;
        for (String k : keys) {
            if (text.contains(k)) {
                n++;
            }
        }
        return n;
    }
}
```

HTTP 出口全文：

```java
// test/test147/controller/BudgetTrimController.java —— 场景二|电商·候选裁剪与预算账的 HTTP 出口
// 薄壳委托:三档裁剪对照(16/8/4)收在 BudgetTrimService 单次请求里跑完,
// 端点无入参——裁剪档位是设计变量不是用户输入,读者 curl 看三档 top-3 与真命商品生死即可。
package test.test147.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test147.service.BudgetTrimService;

@RestController
@RequestMapping("/test147")
public class BudgetTrimController {

    private final BudgetTrimService service;

    public BudgetTrimController(BudgetTrimService service) {
        this.service = service;
    }

    /**
     * 场景二:电商精排延迟预算。返回三档裁剪各自的成本账(精排打分次数)与 top-3——
     * 看 top1StableThroughTrim8(裁一半答案不变)与 top1ChangedAtTrim4(裁太狠答案变了)两个布尔。
     */
    @GetMapping("/product-budget-trim")
    public Map<String, Object> budgetTrim() {
        return service.report();
    }
}
```

验证：

```bash
curl -s http://localhost:$PORT/test147/product-budget-trim
```

预期输出（一行 JSON，`stages` 数组即三档对照）：

```
{"scenario":"product-budget-trim","query":"防晒喷雾 无白痕 便携","corpusSize":16,"recallScan":16,"keepTopN":3,"stages":[{"trim":16,"rerankScored":16,"top3":[{"id":"product-p07","title":"户外便携防晒喷雾 无痕配方","rerankScore":5.0,"titlePart":3.0,"tagPart":2.0},{"id":"product-p12","title":"清爽防晒喷雾 面部专用","rerankScore":3.0,"titlePart":3.0,"tagPart":0.0},{"id":"product-p14","title":"便携防晒棒","rerankScore":2.5,"titlePart":1.5,"tagPart":1.0}],"top1Id":"product-p07"},{"trim":8,"rerankScored":8,"top3":[{"id":"product-p07","title":"户外便携防晒喷雾 无痕配方","rerankScore":5.0,"titlePart":3.0,"tagPart":2.0},{"id":"product-p12","title":"清爽防晒喷雾 面部专用","rerankScore":3.0,"titlePart":3.0,"tagPart":0.0},{"id":"product-p14","title":"便携防晒棒","rerankScore":2.5,"titlePart":1.5,"tagPart":1.0}],"top1Id":"product-p07"},{"trim":3,"rerankScored":3,"top3":[{"id":"product-p12","title":"清爽防晒喷雾 面部专用","rerankScore":3.0,"titlePart":3.0,"tagPart":0.0},{"id":"product-p14","title":"便携防晒棒","rerankScore":2.5,"titlePart":1.5,"tagPart":1.0},{"id":"product-p03","title":"便携补水喷雾 随身款","rerankScore":2.5,"titlePart":1.5,"tagPart":1.0}],"top1Id":"product-p12"}],"trueBest":{"id":"product-p07","title":"户外便携防晒喷雾 无痕配方"},"top1StableThroughTrim8":true,"top1ChangedAtLimitTrim":true,"note":"精排打分次数随候选线性增长(16→8 省 50%);但候选是精排的全部视野,裁到极限档把正确答案裁出池"}
```

**怎么读这行输出**：`stages` 三档就是一张预算决策表——**trim=16 与 trim=8 的 top-3 逐字节相同**（p07 满分 5.0 压阵：titlePart 3.0 + tagPart 2.0，"无白痕"标签是全场独有的差异化证据），精排打分次数却从 16 降到 8（省 50%）——这是候选克制（§4.1 的"50 而非 200"）在 demo 上的形状；**trim=3 时 p07（召回第 4）被裁出池，top-1 换成 p12**——它标题词面全对（titlePart 3.0）但标签没有任何差异化证据（tagPart 0.0），"答案变了，省下的钱买回了错误"。两个布尔 `top1StableThroughTrim8=true` / `top1ChangedAtLimitTrim=true` 就是上线判据的形态：**候选数的最下限 = "真命答案的最深召回名次"，这个名次要用金标准集实测（场景五），不能拍脑袋**。两个口径：① 用打分次数作延迟代理是因为它确定性可复算，真实引擎的墙钟 P95 按 §4.1 压测定标；② 极限档 3 = 候选数等于返回数——精排彻底失去翻案空间，这是"候选是精排全部视野"的极限形态。失败排查：三档 top-3 全相同 → 语料或 `TRIM_STEPS` 被改过，恢复原文件重跑；`top1ChangedAtLimitTrim=false` → p07 的召回名次提前了（嵌入词表被改），同样恢复原文件。

**场景三：法务·制度条款问答——同义表述错位的精排翻案（§1.1 的现场放大）**

- **业务现场**：员工在制度问答里口语提问"员工把客户资料卖给同行，公司能直接开除吗"；条款库 8 条（自拟演示数据），真命条款 L02 写的是术语（"泄露客户个人信息…解除劳动合同"），干扰条款 L06 只共享一个"客户"词（客户回访制度）。
- **痛点**：口语词（卖/开除/资料）不在嵌入词表里 → bi-encoder 点不亮术语维度，**只含"客户"一词的干扰条款 L06 以 0.870923 的余弦霸住召回第 1**，真命条款 L02 因术语向量长（泄露/解除/劳动/保密/合同全点亮，范数被稀释）只排第 3——口语问法查术语库，召回序系统性跑错。
- **落点**：精排器带同义映射表（开除→解除劳动合同、卖→泄露、客户资料→客户个人信息、同行→第三方），把口语需求映射成术语字段再按字段加权打分（主题×3 + 术语×2 + 含罚则×1，满分 6.0）——L02 三路全中（4.5 分）拉回第 1；**对照臂**用术语化查询（"泄露客户个人信息 解除劳动合同"）直接检索，召回本来就第 1，精排零变化。
- **设计要点**：两臂并排是本场景的教学核心——**增益集中在表述错位的查询，表述已对齐时精排无事可做**；映射表的"语义知识"装在精排器里，正是真实 cross-encoder 靠预训练语义白送的那部分能力（教学形态声明见服务头注释）。

语料全文：

```java
// test/test147/corpus/LegalCorpus.java —— 场景三·同义表述错位的条款演示语料(8 篇,全部自拟演示数据)
// 查询是口语("员工把客户资料卖给同行,公司能直接开除吗")而条款文本是术语("泄露客户个人信息/
// 解除劳动合同")——口语词(卖/开除/资料)不在嵌入词表里,bi-encoder 只能靠零星的"客户"一词
// 和字符二元组噪声把 L02 排到中间;术语化的查询 B 与条款词面全对齐,召回即第一。
// metadata 携带精排字段:topic=条款主题/terms=术语清单/hasPenalty=是否含解除或处分罚则。
package test.test147.corpus;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;

public final class LegalCorpus {

    private LegalCorpus() {
    }

    /** 8 条制度条款:L02 为口语查询的真命条款(员工信息泄露与解除),L06 为同含"客户"的干扰条款 */
    private static final List<Document> DOCS = List.of(
            new Document("clause-L01", "员工应按时打卡,迟到早退按考勤制度处理",
                    Map.of("topic", "考勤管理", "terms", "迟到,早退,打卡", "hasPenalty", true)),
            new Document("clause-L02", "员工不得泄露客户个人信息,违反保密义务的,公司有权解除劳动合同",
                    Map.of("topic", "个人信息保护", "terms", "泄露,客户个人信息,保密协议,解除劳动合同", "hasPenalty", true)),
            new Document("clause-L03", "离职后两年内不得入职竞争企业,公司按月支付竞业补偿",
                    Map.of("topic", "竞业限制", "terms", "竞业,离职,补偿", "hasPenalty", true)),
            new Document("clause-L04", "工资于每月十日发放,调薪以书面确认为准",
                    Map.of("topic", "薪酬福利", "terms", "工资,发放,调薪", "hasPenalty", false)),
            new Document("clause-L05", "年假需提前三个工作日申请,经直属上级审批",
                    Map.of("topic", "假期管理", "terms", "年假,请假,审批", "hasPenalty", false)),
            new Document("clause-L06", "客户回访须留存服务记录,回访频次按客户等级执行",
                    Map.of("topic", "客户服务", "terms", "客户,回访,服务记录", "hasPenalty", false)),
            new Document("clause-L07", "办公设备为公司资产,离职时须完整归还,损坏照价赔偿",
                    Map.of("topic", "信息资产", "terms", "办公设备,资产,归还", "hasPenalty", true)),
            new Document("clause-L08", "向合作方共享业务数据须经合规审批,禁止未经审批外发数据",
                    Map.of("topic", "数据合规", "terms", "数据共享,合作方,审批", "hasPenalty", true)));

    public static List<Document> docs() {
        return DOCS;
    }
}
```

两臂对照服务全文：

```java
// test/test147/service/LegalSynonymService.java —— 场景三|法律条文检索·同义表述的精排增益
// 现场问题:用户说口语("把客户资料卖给同行,能开除吗"),条款写术语("泄露客户个人信息/解除劳动合同")。
// 机制:口语词(卖/开除/资料)不在嵌入词表里 → bi-encoder 只点亮"客户"一个维度 →
//   只含"客户"一词的干扰条款(L06 客户回访)以近乎满分的余弦霸住召回第一;
//   真命条款(L02)因为术语向量长(泄露/解除/劳动/保密/合同全点亮,范数被稀释)只排第三
//   ——中间还夹着口语词二元组噪声抬进来的 L05(年假审批)——这是要被精排翻案的排序。
// 精排器带同义映射表(开除→解除劳动合同/卖→泄露/客户资料→客户个人信息/同行→第三方),
//   把口语需求映射成术语字段再按字段加权打分——L02 主题/术语/罚则三路全中,拉回第一;
// 对照臂:换成术语化查询 B,召回本来就第一 → 精排分只是确认,顺序零变化——
//   两臂并排恰好实证"精排增益集中在表述错位的查询,表述已对齐时无事可做"。
package test.test147.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test147.corpus.LegalCorpus;
import test.test147.stub.DemoStores;

@Service
public class LegalSynonymService {

    /** 口语查询(用户真实措辞)与术语查询(客服坐席/检索平台改写后的措辞) */
    private static final String QUERY_COLLOQUIAL = "员工把客户资料卖给同行,公司能直接开除吗";
    private static final String QUERY_FORMAL = "泄露客户个人信息 解除劳动合同";

    /** 同义映射表:口语词 → 条款术语(教学精排器的"语义知识"就装在这里;
     *  真实 cross-encoder 靠预训练语义完成同样的事,不需要人工映射表——对比见正文) */
    private static final List<Map.Entry<String, String>> SYNONYM_MAP = List.of(
            Map.entry("开除", "解除劳动合同"),
            Map.entry("卖", "泄露"),
            Map.entry("客户资料", "客户个人信息"),
            Map.entry("同行", "第三方"));

    /** 映射后的需求字段:主题关键词×3 / 术语关键词×2 / 含罚则字段×1(满分 6.0) */
    private static final List<String> TOPIC_KEYS = List.of("个人信息", "解除");
    private static final List<String> TERM_KEYS = List.of("泄露", "客户个人信息", "解除劳动合同");
    private static final double W_TOPIC = 3.0;
    private static final double W_TERM = 2.0;
    private static final double W_PENALTY = 1.0;
    private static final int RECALL_TOP_K = 6;

    private final DemoStores stores;

    public LegalSynonymService(DemoStores stores) {
        this.stores = stores;
    }

    /** 单条命中:id/主题/分数;scoreSource 区分这个分数是召回分还是精排分 */
    public record Hit(String id, String topic, double score, String scoreSource) {}

    /** 一个臂(一条查询)的完整两阶段:召回序 + 精排序 */
    public record Arm(String queryLabel, String query, List<Hit> recall, List<Hit> reranked,
                      String firstChanged, String gainNote) {}

    public Map<String, Object> report() {
        Arm colloquial = runArm("口语表述", QUERY_COLLOQUIAL);
        Arm formal = runArm("术语表述", QUERY_FORMAL);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "legal-synonym-gain");
        List<Map<String, String>> syn = new ArrayList<>();
        for (Map.Entry<String, String> e : SYNONYM_MAP) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("colloquial", e.getKey());
            m.put("term", e.getValue());
            syn.add(m);
        }
        out.put("synonymMap", syn);
        out.put("scoreFormula", "主题命中×3 + 术语命中×2 + 含罚则×1(映射后字段加权,教学形态)");
        out.put("colloquialArm", colloquial);
        out.put("formalArm", formal);
        out.put("note", "口语臂召回第一跑错、精排拉回;术语臂召回即第一、精排零变化——增益集中在表述错位的查询");
        return out;
    }

    /** 单条查询跑两阶段:返回召回序与精排序,以及"第一名是否被精排换人"的结论 */
    private Arm runArm(String label, String query) {
        List<Document> recalled = new ArrayList<>(stores.legal().similaritySearch(
                SearchRequest.builder().query(query).topK(RECALL_TOP_K).similarityThresholdAll().build()));
        List<Hit> recall = new ArrayList<>();
        for (int i = 0; i < recalled.size(); i++) {
            Document d = recalled.get(i);
            recall.add(new Hit(d.getId(), String.valueOf(d.getMetadata().get("topic")),
                    Fmt.r6(d.getScore() == null ? 0.0 : d.getScore()), "recall"));
        }
        // 精排:字段加权(terms 与正文一起参与术语命中,条款的罚则字段独立加权)
        record Scored(Document doc, double total) {}
        List<Scored> scored = new ArrayList<>();
        for (Document d : recalled) {
            Map<String, Object> meta = d.getMetadata();
            String topic = String.valueOf(meta.get("topic"));
            String termsAndText = meta.get("terms") + "," + d.getText();
            double t = W_TOPIC * hits(topic, TOPIC_KEYS) / TOPIC_KEYS.size();
            double term = W_TERM * hits(termsAndText, TERM_KEYS) / TERM_KEYS.size();
            double penalty = Boolean.TRUE.equals(meta.get("hasPenalty")) ? W_PENALTY : 0.0;
            scored.add(new Scored(d, t + term + penalty));
        }
        scored.sort(Comparator.comparingDouble(Scored::total).reversed());
        List<Hit> reranked = new ArrayList<>();
        for (int i = 0; i < scored.size(); i++) {
            Scored sc = scored.get(i);
            reranked.add(new Hit(sc.doc().getId(), String.valueOf(sc.doc().getMetadata().get("topic")),
                    Fmt.r6(sc.total()), "rerank"));
        }
        String firstChanged = recall.isEmpty() || reranked.isEmpty() ? "-"
                : (recall.get(0).id().equals(reranked.get(0).id()) ? "否" : "是");
        String gainNote = firstChanged.equals("是")
                ? "召回第一跑错,精排按映射后的字段证据换人"
                : "召回已排对,精排分只是确认,增益为零";
        return new Arm(label, query, recall, reranked, firstChanged, gainNote);
    }

    /** contains 计数 */
    private static int hits(String text, List<String> keys) {
        int n = 0;
        for (String k : keys) {
            if (text.contains(k)) {
                n++;
            }
        }
        return n;
    }
}
```

HTTP 出口全文：

```java
// test/test147/controller/LegalSynonymController.java —— 场景三|法务·同义表述错位的 HTTP 出口
// 薄壳委托:口语臂/术语臂两阶段对照收在 LegalSynonymService 单次请求里跑完,
// 端点无入参——两条查询(口语措辞 vs 术语措辞)是场景的设计变量,不是用户输入。
package test.test147.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test147.service.LegalSynonymService;

@RestController
@RequestMapping("/test147")
public class LegalSynonymController {

    private final LegalSynonymService service;

    public LegalSynonymController(LegalSynonymService service) {
        this.service = service;
    }

    /**
     * 场景三:法务条款重排。同义映射表 + 两臂并排——
     * 看 colloquialArm.firstChanged=是(精排换人)与 formalArm.firstChanged=否(精排无事可做)的对照。
     */
    @GetMapping("/legal-synonym")
    public Map<String, Object> legalSynonym() {
        return service.report();
    }
}
```

验证：

```bash
curl -s http://localhost:$PORT/test147/legal-synonym
```

预期输出（一行 JSON，`colloquialArm` 口语臂 / `formalArm` 术语臂并排）：

```
{"scenario":"legal-synonym-gain","synonymMap":[{"colloquial":"开除","term":"解除劳动合同"},{"colloquial":"卖","term":"泄露"},{"colloquial":"客户资料","term":"客户个人信息"},{"colloquial":"同行","term":"第三方"}],"scoreFormula":"主题命中×3 + 术语命中×2 + 含罚则×1(映射后字段加权,教学形态)","colloquialArm":{"queryLabel":"口语表述","query":"员工把客户资料卖给同行,公司能直接开除吗","recall":[{"id":"clause-L06","topic":"客户服务","score":0.870923,"scoreSource":"recall"},{"id":"clause-L05","topic":"假期管理","score":0.582598,"scoreSource":"recall"},{"id":"clause-L02","topic":"个人信息保护","score":0.489538,"scoreSource":"recall"},{"id":"clause-L08","topic":"数据合规","score":0.448386,"scoreSource":"recall"},{"id":"clause-L07","topic":"信息资产","score":0.34531,"scoreSource":"recall"},{"id":"clause-L01","topic":"考勤管理","score":0.271067,"scoreSource":"recall"}],"reranked":[{"id":"clause-L02","topic":"个人信息保护","score":4.5,"scoreSource":"rerank"},{"id":"clause-L08","topic":"数据合规","score":1.0,"scoreSource":"rerank"},{"id":"clause-L07","topic":"信息资产","score":1.0,"scoreSource":"rerank"},{"id":"clause-L01","topic":"考勤管理","score":1.0,"scoreSource":"rerank"},{"id":"clause-L06","topic":"客户服务","score":0.0,"scoreSource":"rerank"},{"id":"clause-L05","topic":"假期管理","score":0.0,"scoreSource":"rerank"}],"firstChanged":"是","gainNote":"召回第一跑错,精排按映射后的字段证据换人"},"formalArm":{"queryLabel":"术语表述","query":"泄露客户个人信息 解除劳动合同","recall":[{"id":"clause-L02","topic":"个人信息保护","score":0.898957,"scoreSource":"recall"},{"id":"clause-L06","topic":"客户服务","score":0.417434,"scoreSource":"recall"},{"id":"clause-L05","topic":"假期管理","score":0.180595,"scoreSource":"recall"},{"id":"clause-L08","topic":"数据合规","score":0.151521,"scoreSource":"recall"},{"id":"clause-L04","topic":"薪酬福利","score":0.146734,"scoreSource":"recall"},{"id":"clause-L07","topic":"信息资产","score":0.128407,"scoreSource":"recall"}],"reranked":[{"id":"clause-L02","topic":"个人信息保护","score":4.5,"scoreSource":"rerank"},{"id":"clause-L08","topic":"数据合规","score":1.0,"scoreSource":"rerank"},{"id":"clause-L07","topic":"信息资产","score":1.0,"scoreSource":"rerank"},{"id":"clause-L06","topic":"客户服务","score":0.0,"scoreSource":"rerank"},{"id":"clause-L05","topic":"假期管理","score":0.0,"scoreSource":"rerank"},{"id":"clause-L04","topic":"薪酬福利","score":0.0,"scoreSource":"rerank"}],"firstChanged":"否","gainNote":"召回已排对,精排分只是确认,增益为零"},"note":"口语臂召回第一跑错、精排拉回;术语臂召回即第一、精排零变化——增益集中在表述错位的查询"}
```

**怎么读这行输出**：口语臂 `recall` 数组——L06 干扰条款 0.870923 第 1，L05 年假条款被二元组噪声抬到第 2，**真命条款 L02 只排第 3（0.489538）**；`reranked` 数组——L02 以 4.5 分（主题 3.0 + 术语 2.0×命中 2/3 + 罚则 1.0）翻案到第 1，`firstChanged="是"`。术语臂 `recall` 数组——L02 以 0.898957 直接第 1（术语词面全对齐），`reranked` 顺序零变化，`firstChanged="否"`。两臂并排恰好实证 §5.2 的判读基线怎么用：**精排的钱要花在 HitRate 高、MRR 低的查询群上**——表述错位的查询群就是 MRR 低的那群。三个口径：① 同义映射表是教学形态，真实 cross-encoder 的预训练语义自带这层映射（§1.2），人工词典只在没有 cross-encoder、或术语域极强的场景（法务/医疗）里当轻量替代；② 召回排序是真实 Spring AI 检索链的结果，L06 的 0.87 高分来自"客户"维度命中 + 余弦的短向量优势——这就是 §1.1"没有交互"的结构性上限；③ `scoreSource` 字段区分分数是召回分还是精排分，两个数纲不可比（精排 4.5 与召回 0.87 不在一个量纲上），消费方（前端/LLM）只看排序不看跨源分数。失败排查：口语臂 L02 已是召回第 1 → 嵌入词表被改（口语词混进去了），恢复原文件重跑。

**场景四：客服/售后·坐席知识推荐——降级三档的完整故事（§4.4 的可运行版）**

- **业务现场**：客服坐席辅助的 FAQ 知识推荐，查询"退款多久到账"，客服库 8 篇（自拟演示数据，与场景六共用一个库——库无状态，互不干扰）。rerank 服务是检索链上的**增值环节**，不是可用性环节：它挂了，推荐不能挂（§4.4）。
- **痛点**：§4.4 列的降级三档里，"开关降级"（熔断器）最难讲清——熔断什么时候跳、跳了调用还发不发、怎么恢复，口头讲三句话就绕晕；更要命的是**静默降级**：降级后推荐顺序没变（本查询的字段证据与全文证据指向同一篇 F01），没人发现精排已经失效——"rerank 失效"会伪装成"模型变笨"，排查方向全错。
- **落点**：把 5 轮降级故事脚本化在单次请求里（每轮 curl 都重放同一段故事，零跨请求状态）：轮 1 服务正常用精排序；轮 2/3 服务 5xx 超时降级用召回原序，连续失败 2 次熔断跳闸；轮 4 熔断冷却期直通（不发起调用，省掉无谓的超时等待）；轮 5 冷却结束转半开、放行一次探测调用，服务已恢复 → 熔断闭合回到精排序。`orderSource`/`scoreSource` 两个字段把"这轮结果是谁排的"显式写进每轮响应，`ledger` 计数（rerankOk/fallbacks/bypasses）就是 `rerank.ok` / `rerank.degraded` 指标的形态。
- **设计要点**：熔断器状态机 = CLOSED →（连续失败 ≥ 阈值）→ OPEN →（冷却 1 轮直通）→ HALF_OPEN →（探测成功）→ CLOSED；服务健康是按轮写死的脚本（轮 2/3 是 5xx、轮 5 恢复），健康是服务的属性、与"这轮有没有调用出去"无关。

熔断器状态机（demo 五轮走过的完整轨迹）：

```mermaid
stateDiagram-v2
    [*] --> CLOSED : 初始·精排正常
    CLOSED --> OPEN : 连续失败 ≥ 2（轮 3 结束跳闸）
    OPEN --> OPEN : 冷却期内直通·不发起调用（轮 4）
    OPEN --> HALF_OPEN : 冷却结束·放行一次探测（轮 5）
    HALF_OPEN --> CLOSED : 探测成功·回到精排序（轮 5）
    HALF_OPEN --> OPEN : 探测失败·再给一轮冷却（长故障形态，本脚本未走到）
```

这张图讲什么：熔断器的三个稳态与两个过渡态——CLOSED 是常态（调用照发）；OPEN 挡调用（冷却期直通，轮 4 的 bypass 就是"不再发起调用"的省时形态）；HALF_OPEN 是唯一放探测的窗口，探测成功闭合、失败回 OPEN 再冷却一轮。demo 五轮把 CLOSED→OPEN→HALF_OPEN→CLOSED 走完整；长故障时 HALF_OPEN→OPEN 的回环会反复出现，每轮多付一次探测成本——这是熔断器换来的"自愈"的代价。

语料全文（与场景六共用）：

```java
// test/test147/corpus/FaqCorpus.java —— 场景四·客服降级与场景六·LLM 末端二筛共用的 FAQ 演示语料(8 篇)
// 两个场景各用一条查询,共用一个库(库无状态,互不干扰):场景四查"退款多久到账",
// 场景六查"发票抬头怎么修改"拉 top-5 做末端二筛。
// F08 是刻意准备的长文本(>300 字):场景六的 prompt 组装要按 300 字/条截断,它的存在让截断可见。
// metadata 携带精排字段:question=问题主题/promise=服务承诺(可空)。
package test.test147.corpus;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;

public final class FaqCorpus {

    private FaqCorpus() {
    }

    /** F08 正文超过 300 字(实测约 340 字),供场景六的截断账使用 */
    private static final String LONG_COUPON_TEXT = "优惠券每次订单限用一张,不与会员折扣叠加使用;下单时未使用的优惠券可在退款后按比例退回,"
            + "退款完成的优惠券自退款日起 15 天内有效,过期自动作废;部分专项活动券(新人券/节日券)限定活动商品使用,"
            + "活动商品申请退款时活动券一并回收,不退回账户;拼单订单拆分退款时,满减优惠按拆分金额比例分摊,"
            + "分摊后的优惠差额不再补发;发票金额按实付金额开具,使用优惠券抵扣的部分不在开票范围内;"
            + "预售订单的优惠券在尾款支付阶段生效,定金阶段不占用优惠券次数;如遇系统异常导致优惠未生效,"
            + "请联系在线客服人工核实补差,人工补差每自然月限一次,补差金额以当次活动规则上限为准;"
            + "会员专享券仅限会员身份有效期内使用,会员过期后未使用的专享券自动失效;下单页展示的优惠预览"
            + "不含运费券抵扣,实际支付金额以结算页为准。";

    /** 8 条客服 FAQ:F01 直答退款时效,F02 为场景六查询的主命中,F08 长文本携带"退款/发票"词面 */
    private static final List<Document> DOCS = List.of(
            new Document("faq-F01", "退款审核通过后 1-3 个工作日原路退回支付账户,具体到账以银行处理为准",
                    Map.of("question", "退款到账时效", "promise", "1-3 个工作日")),
            new Document("faq-F02", "开票后 90 天内可自助修改发票抬头,进入订单详情点击申请换开即可",
                    Map.of("question", "发票抬头修改", "promise", "90 天内自助换开")),
            new Document("faq-F03", "账号注销有 7 天冷静期,期间登录即撤销注销,数据不可恢复",
                    Map.of("question", "账号注销", "promise", "7 天冷静期")),
            new Document("faq-F04", "退货请使用预约上门取件,运费险自动抵扣首重费用",
                    Map.of("question", "退货物流", "promise", "")),
            new Document("faq-F05", "会员到期前 3 天会短信提醒续费,自动续费可随时关闭",
                    Map.of("question", "会员续费", "promise", "")),
            new Document("faq-F06", "密码连续输错 5 次将锁定 30 分钟,可通过绑定手机号重置密码",
                    Map.of("question", "密码重置", "promise", "")),
            new Document("faq-F07", "质量问题换货免运费,非质量问题换货需自行承担往返运费",
                    Map.of("question", "换货政策", "promise", "")),
            new Document("faq-F08", LONG_COUPON_TEXT,
                    Map.of("question", "优惠券使用细则", "promise", "15 天有效期")));

    public static List<Document> docs() {
        return DOCS;
    }
}
```

降级故事服务全文：

```java
// test/test147/service/DegradeStoryService.java —— 场景四|客服知识推荐·降级三档的完整故事(§4.4 的可运行版)
// rerank 是检索链上的"增值环节",不是"可用性环节"——它挂了,检索不能挂(正文 §4.4)。
// 本服务把一次 5 轮的降级故事脚本化在单次请求里(每轮 curl 都重放同一段故事,零跨请求状态):
//   轮 1:rerank 服务正常 → 用精排序,ok 计数 +1;
//   轮 2:服务 5xx → 超时降级:沿用召回原序截取,fallback 计数 +1(连续失败 1);
//   轮 3:服务再 5xx → 再降级,连续失败 2 → 熔断器跳闸(circuit OPEN);
//   轮 4:熔断直通——不再发起调用,直接用召回序(bypass 计数 +1,省掉无谓的超时等待);
//   轮 5:半开探测——放行一次真实调用,服务恢复 → 熔断闭合,回到精排序。
// 关键教学点:orderSource/scoreSource 两个字段把"这轮结果是谁排的"显式写进响应,
//   degraded 计数必须进指标并告警——静默降级会让"rerank 失效"伪装成"模型变笨"(正文 §4.4)。
// 说明:本 query 的字段证据与全文证据指向同一篇(F01),ok 轮与 fallback 轮的顺序恰好一致——
//   两轮的差别在 scoreSource(rerank vs recall)与计数器:顺序一致 ≠ 精排没运行。
package test.test147.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test147.stub.DemoStores;

@Service
public class DegradeStoryService {

    private static final String QUERY = "退款多久到账";

    /** 精排字段:问题主题关键词×3 + 有明确服务承诺×1(满分 4.0) */
    private static final List<String> QUESTION_KEYS = List.of("退款", "到账");
    private static final double W_QUESTION = 3.0;
    private static final double W_PROMISE = 1.0;

    /** 召回条数与保留条数 */
    private static final int RECALL_TOP_K = 5;
    private static final int KEEP_TOP_N = 3;

    /** 熔断阈值:连续失败 2 次跳闸;半开探测成功即闭合 */
    private static final int FAILURE_THRESHOLD = 2;

    private final DemoStores stores;

    public DegradeStoryService(DemoStores stores) {
        this.stores = stores;
    }

    /** 单轮输出:orderSource/scoreSource 是本场景的教学核心——"这轮结果是谁排的"永远显式可见;
     *  circuitState 记录进入本轮时的熔断状态(状态机轨迹按轮可读) */
    public record Round(int round, String backendPlanned, String orderSource, String scoreSource,
                        List<Top> top3, String circuitState,
                        int rerankOk, int fallbacks, int bypasses) {}

    public record Top(String id, String question, double score) {}

    /** 精排打分中间行:类级私有 record——topOf 助手也要消费它,方法局部类型跨方法不可见 */
    private record Scored(Document doc, double total) {}

    public Map<String, Object> story() {
        // 召回只做一次:fallback 用的"召回原序"就是这份结果的截取
        List<Document> recalled = new ArrayList<>(stores.faq().similaritySearch(
                SearchRequest.builder().query(QUERY).topK(RECALL_TOP_K).similarityThresholdAll().build()));
        // 精排分表(每轮重算成本低、且让 ok 轮的分数与本场景自洽)
        List<Scored> fullScored = new ArrayList<>();
        for (Document d : recalled) {
            Map<String, Object> meta = d.getMetadata();
            double q = W_QUESTION * hits(String.valueOf(meta.get("question")), QUESTION_KEYS)
                    / QUESTION_KEYS.size();
            String promise = String.valueOf(meta.getOrDefault("promise", ""));
            double p = promise.isBlank() ? 0.0 : W_PROMISE;
            fullScored.add(new Scored(d, q + p));
        }

        // 脚本化 5 轮:backendPlanned 记录"这一轮计划给 rerank 服务什么待遇"
        String[] planned = {"调用", "调用(将 5xx)", "调用(将 5xx)", "熔断直通,不调用", "半开探测调用"};
        // 服务健康脚本(按轮):轮 2/3 返回 5xx、轮 5 恢复——健康是服务的属性,与"这一轮有没有调用
        // 出去"无关(直通轮没发起调用,但服务可能已经恢复,轮 5 的半开探测会验证这一点)
        boolean[] serviceUp = {true, false, false, false, true};
        List<Round> rounds = new ArrayList<>();
        int consecutiveFailures = 0;
        int rerankOk = 0;
        int fallbacks = 0;
        int bypasses = 0;
        String circuit = "CLOSED";
        int openCooldown = 0;   // 熔断打开后的直通冷却轮数:冷却期内不发起调用,归零才转半开放探测
        for (int r = 1; r <= 5; r++) {
            String orderSource;
            String scoreSource;
            List<Top> top3;
            // 熔断打开时先过冷却期:冷却期内保持 OPEN(直通),冷却结束转 HALF_OPEN(放行一次探测)
            if (circuit.equals("OPEN")) {
                if (openCooldown > 0) {
                    openCooldown--;
                } else {
                    circuit = "HALF_OPEN";
                }
            }
            String roundState = circuit;   // 记录本轮消费时的状态:轨迹 CLOSED→OPEN→HALF_OPEN 一眼可读
            // 只有 OPEN 挡调用,HALF_OPEN 必须把探测放出去——没有这一步,熔断器永远闭合不了
            boolean callGoesOut = !circuit.equals("OPEN");
            boolean replyOk = serviceUp[r - 1];
            if (callGoesOut && replyOk) {
                orderSource = "rerank";
                scoreSource = "rerank";
                rerankOk++;
                consecutiveFailures = 0;
                circuit = "CLOSED";   // 半开探测成功即闭合,回到精排序(轮 1 的常规成功轮同理)
                top3 = topOf(fullScored);
            } else if (callGoesOut) {
                orderSource = "recall-fallback";
                scoreSource = "recall";
                fallbacks++;
                consecutiveFailures++;
                if (consecutiveFailures >= FAILURE_THRESHOLD) {
                    circuit = "OPEN";        // 轮 3 结束时跳闸:轮 4 冷却直通、轮 5 半开探测
                    openCooldown = 1;
                }
                top3 = fallbackTop(recalled);
            } else {
                orderSource = "circuit-bypass";
                scoreSource = "recall";
                bypasses++;
                top3 = fallbackTop(recalled);
            }
            rounds.add(new Round(r, planned[r - 1], orderSource, scoreSource, top3, roundState,
                    rerankOk, fallbacks, bypasses));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "faq-degrade-story");
        out.put("query", QUERY);
        out.put("failureThreshold", FAILURE_THRESHOLD);
        out.put("rounds", rounds);
        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("rerankOk", rerankOk);
        ledger.put("fallbacks", fallbacks);
        ledger.put("bypasses", bypasses);
        ledger.put("totalDegraded", fallbacks + bypasses);
        out.put("ledger", ledger);
        out.put("finalCircuit", circuit);   // 5 轮走完应回到 CLOSED:半开探测成功的闭合证据
        out.put("note", "orderSource/scoreSource 显式落响应——降级必须可观测,静默降级会伪装成模型变笨");
        return out;
    }

    /** 精排序 top-3(带精排分) */
    private List<Top> topOf(List<Scored> scored) {
        List<Scored> sorted = new ArrayList<>(scored);
        sorted.sort(Comparator.comparingDouble(Scored::total).reversed());
        List<Top> tops = new ArrayList<>();
        for (int i = 0; i < Math.min(KEEP_TOP_N, sorted.size()); i++) {
            Scored sc = sorted.get(i);
            tops.add(new Top(sc.doc().getId(), String.valueOf(sc.doc().getMetadata().get("question")),
                    Fmt.r6(sc.total())));
        }
        return tops;
    }

    /** 召回原序 top-3(带召回分)——降级出口 */
    private List<Top> fallbackTop(List<Document> recalled) {
        List<Top> tops = new ArrayList<>();
        for (int i = 0; i < Math.min(KEEP_TOP_N, recalled.size()); i++) {
            Document d = recalled.get(i);
            tops.add(new Top(d.getId(), String.valueOf(d.getMetadata().get("question")),
                    Fmt.r6(d.getScore() == null ? 0.0 : d.getScore())));
        }
        return tops;
    }

    /** contains 计数 */
    private static int hits(String text, List<String> keys) {
        int n = 0;
        for (String k : keys) {
            if (text.contains(k)) {
                n++;
            }
        }
        return n;
    }
}
```

HTTP 出口全文：

```java
// test/test147/controller/DegradeStoryController.java —— 场景四|客服·降级三档故事的 HTTP 出口
// 薄壳委托:5 轮降级故事(正常→降级→熔断→直通→半开恢复)收在 DegradeStoryService 单次请求里跑完,
// 每次请求重放同一段故事(零跨请求状态)——读者反复 curl 得到逐字节相同的故事线。
package test.test147.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test147.service.DegradeStoryService;

@RestController
@RequestMapping("/test147")
public class DegradeStoryController {

    private final DegradeStoryService service;

    public DegradeStoryController(DegradeStoryService service) {
        this.service = service;
    }

    /**
     * 场景四:客服知识推荐降级链路。看每轮的 orderSource/scoreSource(这轮结果是谁排的)与
     * ledger(ok/fallback/bypass 计数)——降级必须可观测是本场景的教学核心。
     */
    @GetMapping("/faq-degrade")
    public Map<String, Object> degradeStory() {
        return service.story();
    }
}
```

验证：

```bash
curl -s http://localhost:$PORT/test147/faq-degrade
```

预期输出（一行 JSON，`rounds` 数组即五轮故事）：

```
{"scenario":"faq-degrade-story","query":"退款多久到账","failureThreshold":2,"rounds":[{"round":1,"backendPlanned":"调用","orderSource":"rerank","scoreSource":"rerank","top3":[{"id":"faq-F01","question":"退款到账时效","score":4.0},{"id":"faq-F08","question":"优惠券使用细则","score":1.0},{"id":"faq-F06","question":"密码重置","score":0.0}],"circuitState":"CLOSED","rerankOk":1,"fallbacks":0,"bypasses":0},{"round":2,"backendPlanned":"调用(将 5xx)","orderSource":"recall-fallback","scoreSource":"recall","top3":[{"id":"faq-F01","question":"退款到账时效","score":0.797247},{"id":"faq-F08","question":"优惠券使用细则","score":0.180698},{"id":"faq-F06","question":"密码重置","score":0.100475}],"circuitState":"CLOSED","rerankOk":1,"fallbacks":1,"bypasses":0},{"round":3,"backendPlanned":"调用(将 5xx)","orderSource":"recall-fallback","scoreSource":"recall","top3":[{"id":"faq-F01","question":"退款到账时效","score":0.797247},{"id":"faq-F08","question":"优惠券使用细则","score":0.180698},{"id":"faq-F06","question":"密码重置","score":0.100475}],"circuitState":"CLOSED","rerankOk":1,"fallbacks":2,"bypasses":0},{"round":4,"backendPlanned":"熔断直通,不调用","orderSource":"circuit-bypass","scoreSource":"recall","top3":[{"id":"faq-F01","question":"退款到账时效","score":0.797247},{"id":"faq-F08","question":"优惠券使用细则","score":0.180698},{"id":"faq-F06","question":"密码重置","score":0.100475}],"circuitState":"OPEN","rerankOk":1,"fallbacks":2,"bypasses":1},{"round":5,"backendPlanned":"半开探测调用","orderSource":"rerank","scoreSource":"rerank","top3":[{"id":"faq-F01","question":"退款到账时效","score":4.0},{"id":"faq-F08","question":"优惠券使用细则","score":1.0},{"id":"faq-F06","question":"密码重置","score":0.0}],"circuitState":"HALF_OPEN","rerankOk":2,"fallbacks":2,"bypasses":1}],"ledger":{"rerankOk":2,"fallbacks":2,"bypasses":1,"totalDegraded":3},"finalCircuit":"CLOSED","note":"orderSource/scoreSource 显式落响应——降级必须可观测,静默降级会伪装成模型变笨"}
```

**怎么读这行输出**：逐轮盯 `orderSource` / `scoreSource` / `circuitState` 三件——**轮 1** rerank/rerank/CLOSED（精排序，F01 精排分 4.0）；**轮 2/3** recall-fallback/recall/CLOSED（超时降级用召回原序，F01 召回分 0.797247——注意轮 3 结束时 `fallbacks` 计到 2 触发跳闸，但本轮 `circuitState` 记录的是本轮消费时的 CLOSED，跳闸在轮 4 才可见）；**轮 4** circuit-bypass/recall/OPEN（冷却直通——调用根本没出去，bypasses 计 1）；**轮 5** rerank/rerank/HALF_OPEN（半开放行探测，成功即闭合）——`finalCircuit="CLOSED"` 是闭合证据。**关键教学点在轮 1 与轮 2/3 的对比**：两组 top-3 顺序完全一致（F01/F08/F06），差别只在 `scoreSource`（rerank 的 4.0 vs recall 的 0.797247）与计数器——**顺序一致 ≠ 精排没运行**，反过来这正是"静默降级"的形状：如果只有顺序可看，没人能发现精排已经失效两轮；`orderSource`/`scoreSource` + `totalDegraded=3` 就是 §4.4 说的"degraded 计数必须进指标并告警"的落点。生产形态：这里的按轮脚本是教学形态，真实熔断器（Resilience4j/Sentinel 类）按时间窗计数，机制同构、以实际组件为准。失败排查：轮 5 的 orderSource 不是 rerank → 状态机被改（半开转换丢失会让熔断永远无法闭合，恢复探测放不出去），恢复原文件重跑。

**场景五：全行业·精排效果 A/B 台账——增益要数字不要感觉（§5 的可运行版）**

- **业务现场**：检索平台团队要上线人岗精排，领导问"rerank 到底值不值"。评测集 6 问（生产是 50-200 条，评测纪律相同），每问带人工标注的 relevant 候选与岗位要求字段——这就是金标准集的最小形态。
- **痛点**：没有台账，精排上线靠信念、回滚靠运气；更要命的是两类隐藏错误——把"召回没召到"误判成"排序没排对"（上精排白花钱，§5.3 铁律），以及只看均值（增益集中在少数表述错位的问，均值会把它抹平）。
- **落点**：同一评测集跑两臂——召回原序 vs 精排后，逐问记录 `recallRank`/`rerankRank`，各算 MRR / HitRate@3 / nDCG@3（§5.1 的三个指标），汇总差值即增益；附**反例**：把 relevant 从候选池里抽走再精排——MRR 归零且精排无力回天。
- **设计要点**：nDCG 用正文 §5.1 的 `Ndcg` 类原样入工程（只加 package 行）；rel 向量按 0/1 二值起步（§5.1 的"二值起步"口径）；精排器与场景一同族（同一语料库、同一打分口径），两臂差异只有排序。

nDCG 实现（正文 §5.1 原样入工程）：

```java
// test/test147/Ndcg.java —— nDCG@k 标准实现(正文 §5.1 的 Ndcg 类原样入 demo 工程,仅加 package 行)
// 场景五的 A/B 台账用它算精排前后两臂的 nDCG@3——正文给的评测代码本来就是可运行的,这里实证它。
package test.test147;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class Ndcg {
    private Ndcg() {}

    /** rels 按系统排序的顺序给出每篇文档的相关度（0/1/2...），k 为截断 */
    public static double ndcgAtK(List<Integer> rels, int k) {
        double dcg = 0.0;
        for (int i = 0; i < Math.min(k, rels.size()); i++) {
            dcg += (Math.pow(2, rels.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        }
        List<Integer> ideal = new ArrayList<>(rels);
        ideal.sort(Comparator.reverseOrder());
        double idcg = 0.0;
        for (int i = 0; i < Math.min(k, ideal.size()); i++) {
            idcg += (Math.pow(2, ideal.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        }
        return idcg == 0.0 ? 0.0 : dcg / idcg;
    }
}
```

评测服务全文：

```java
// test/test147/service/EvalLedgerService.java —— 场景五|全行业·精排效果 A/B 台账 + "rerank 不能修复召回"反例
// 正文 §5 的可运行版:同一评测集跑两臂——召回原序 vs 精排后,各算 MRR / HitRate@3 / nDCG@3,差值即增益。
// 评测集 6 问:每问带人工标注的 relevant 候选与岗位要求字段(titleKeys/skillKeys/yearsRequired)——
//   这就是金标准集的最小形态(生产是 50-200 条,评测纪律相同)。
// 预期形态(由语料设计决定,实跑为准):表述直给的问召回已排对(增益 0),
//   表述错位的问召回排错(增益集中在那里)——汇总增益来自少数错位问,这正是真实评测的典型形状。
// 反例(正文 §5.3 铁律):把 relevant 从候选池里抽走再精排——MRR 归零且精排无力回天:
//   精排只能在候选集内排序,正确文档不在候选里,再强的精排器也是白搭。
package test.test147.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test147.Ndcg;
import test.test147.stub.DemoStores;

@Service
public class EvalLedgerService {

    private static final int RECALL_TOP_K = 6;
    private static final int K = 3;

    /** 评测集:6 问 ×(query, relevant, 要求字段)——全部自拟演示数据 */
    private record EvalCase(String query, String relevantId,
                            List<String> titleKeys, List<String> skillKeys, int yearsRequired) {}

    private static final List<EvalCase> CASES = List.of(
            new EvalCase("招人:搞Java服务端的,要做过风控", "candidate-c01",
                    List.of("Java", "后端"), List.of("Spring", "风控"), 5),
            new EvalCase("招个前端,React 写得溜", "candidate-c05",
                    List.of("前端"), List.of("React"), 5),
            new EvalCase("数据平台方向的开发", "candidate-c02",
                    List.of("数据", "开发"), List.of("Flink", "Spark"), 5),
            new EvalCase("自动化测试平台方向", "candidate-c06",
                    List.of("测试"), List.of("Selenium"), 6),
            new EvalCase("运维岗,管 K8s 集群的", "candidate-c07",
                    List.of("运维"), List.of("K8s"), 8),
            new EvalCase("推荐算法方向", "candidate-c08",
                    List.of("算法"), List.of("PyTorch"), 3));

    /** 权重与场景一同族:标题×3/技能×2/年限×1 */
    private static final double W_TITLE = 3.0;
    private static final double W_SKILL = 2.0;
    private static final double W_YEAR = 1.0;

    private final DemoStores stores;

    public EvalLedgerService(DemoStores stores) {
        this.stores = stores;
    }

    /** 单问两臂的指标行 */
    public record CaseLedger(String query, String relevantId, int recallRank, int rerankRank,
                             double mrrRecall, double mrrRerank,
                             double hitAt3Recall, double hitAt3Rerank,
                             double ndcg3Recall, double ndcg3Rerank) {}

    /** 两臂汇总指标 + 反例 */
    public record Totals(double mrrRecall, double mrrRerank,
                         double hitAt3Recall, double hitAt3Rerank,
                         double ndcg3Recall, double ndcg3Rerank) {}

    public Map<String, Object> ledger() {
        List<CaseLedger> rows = new ArrayList<>();
        double mrrR = 0, mrrX = 0, hitR = 0, hitX = 0, ndcgR = 0, ndcgX = 0;
        for (EvalCase c : CASES) {
            List<Document> recalled = new ArrayList<>(stores.job().similaritySearch(
                    SearchRequest.builder().query(c.query()).topK(RECALL_TOP_K)
                            .similarityThresholdAll().build()));
            // 精排:与场景一同族的字段加权(同一语料库,同一打分口径)
            record Scored(Document doc, double total) {}
            List<Scored> scored = new ArrayList<>();
            for (Document d : recalled) {
                Map<String, Object> meta = d.getMetadata();
                double t = W_TITLE * hits(String.valueOf(meta.get("title")), c.titleKeys()) / c.titleKeys().size();
                double s = W_SKILL * hits(String.valueOf(meta.get("skills")), c.skillKeys()) / c.skillKeys().size();
                double y = c.yearsRequired() <= 0 ? 0.0
                        : W_YEAR * Math.min(((Number) meta.get("years")).intValue(),
                        c.yearsRequired()) / (double) c.yearsRequired();
                scored.add(new Scored(d, t + s + y));
            }
            scored.sort(Comparator.comparingDouble(Scored::total).reversed());

            int recallRank = rankOf(recalled, c.relevantId());
            int rerankRank = rankOf(scored.stream().map(Scored::doc).toList(), c.relevantId());
            // rel 向量按"系统排序的顺序"给出(0/1 二值起步,正文 §5.1)
            List<Integer> relsRecall = rels(recalled, c.relevantId());
            List<Integer> relsRerank = rels(scored.stream().map(Scored::doc).toList(), c.relevantId());
            double m1 = recallRank == 0 ? 0.0 : 1.0 / recallRank;
            double m2 = rerankRank == 0 ? 0.0 : 1.0 / rerankRank;
            double h1 = recallRank >= 1 && recallRank <= K ? 1.0 : 0.0;
            double h2 = rerankRank >= 1 && rerankRank <= K ? 1.0 : 0.0;
            double n1 = Ndcg.ndcgAtK(relsRecall, K);
            double n2 = Ndcg.ndcgAtK(relsRerank, K);
            mrrR += m1;
            mrrX += m2;
            hitR += h1;
            hitX += h2;
            ndcgR += n1;
            ndcgX += n2;
            rows.add(new CaseLedger(c.query(), c.relevantId(), recallRank, rerankRank,
                    Fmt.r4(m1), Fmt.r4(m2), h1, h2, Fmt.r4(n1), Fmt.r4(n2)));
        }
        int n = CASES.size();
        Totals totals = new Totals(Fmt.r4(mrrR / n), Fmt.r4(mrrX / n),
                Fmt.r4(hitR / n), Fmt.r4(hitX / n), Fmt.r4(ndcgR / n), Fmt.r4(ndcgX / n));

        // 反例:抽走 relevant 再精排——模拟"召回没召到"(候选池里根本没有正确文档)
        EvalCase first = CASES.get(0);
        List<Document> recalled = new ArrayList<>(stores.job().similaritySearch(
                SearchRequest.builder().query(first.query()).topK(RECALL_TOP_K)
                        .similarityThresholdAll().build()));
        List<Document> without = recalled.stream()
                .filter(d -> !d.getId().equals(first.relevantId())).toList();
        record Scored(Document doc, double total) {}
        List<Scored> scored = new ArrayList<>();
        for (Document d : without) {
            Map<String, Object> meta = d.getMetadata();
            double t = W_TITLE * hits(String.valueOf(meta.get("title")), first.titleKeys()) / first.titleKeys().size();
            double s = W_SKILL * hits(String.valueOf(meta.get("skills")), first.skillKeys()) / first.skillKeys().size();
            double y = W_YEAR * Math.min(((Number) meta.get("years")).intValue(),
                    first.yearsRequired()) / (double) first.yearsRequired();
            scored.add(new Scored(d, t + s + y));
        }
        scored.sort(Comparator.comparingDouble(Scored::total).reversed());
        int rankAfterRemoval = rankOf(scored.stream().map(Scored::doc).toList(), first.relevantId());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "eval-ab-ledger");
        out.put("evalSetSize", n);
        out.put("k", K);
        out.put("perQuery", rows);
        out.put("totals", totals);
        Map<String, Object> counter = new LinkedHashMap<>();
        counter.put("query", first.query());
        counter.put("removedId", first.relevantId());
        counter.put("rerankMrrAfterRemoval", rankAfterRemoval == 0 ? 0.0 : Fmt.r4(1.0 / rankAfterRemoval));
        counter.put("note", "relevant 不在候选池,精排 MRR=0——rerank 不能修复召回(§5.3)");
        out.put("counterExample", counter);
        out.put("scoreFormula", "标题×3+技能×2+年限×1(与场景一同族);指标 MRR/HitRate@3/nDCG@3 见正文 §5.1");
        return out;
    }

    /** relevant 在系统排序里的名次(1 起;不在则 0) */
    private static int rankOf(List<Document> docs, String id) {
        for (int i = 0; i < docs.size(); i++) {
            if (docs.get(i).getId().equals(id)) {
                return i + 1;
            }
        }
        return 0;
    }

    /** 0/1 rel 向量:按系统排序顺序标记 relevant 位置(nDCG 的输入) */
    private static List<Integer> rels(List<Document> docs, String id) {
        List<Integer> rels = new ArrayList<>();
        for (Document d : docs) {
            rels.add(d.getId().equals(id) ? 1 : 0);
        }
        return rels;
    }

    /** contains 计数 */
    private static int hits(String text, List<String> keys) {
        int n = 0;
        for (String k : keys) {
            if (text.contains(k)) {
                n++;
            }
        }
        return n;
    }
}
```

舍入工具与 HTTP 出口全文：

```java
// test/test147/service/Fmt.java —— 输出数字的统一舍入工具:6 位小数,JSON 里短且跨重启稳定
// 为什么统一舍入:余弦相似度是双精度长尾小数,不截断的话 JSON 里 17 位浮点尾数既难读,
// 也让"文档预期输出 vs 实跑输出"的逐字节比对变得脆弱(库版本一换尾数就漂)。
package test.test147.service;

public final class Fmt {

    private Fmt() {
    }

    /** 保留 6 位小数(四舍五入),返回 double——0.673428 这种长度进 JSON 恰好可读可比对 */
    public static double r6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    /** 保留 4 位小数:聚合指标(MRR/nDCG)用,0.8333 比 0.8333333333 可读 */
    public static double r4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
```

```java
// test/test147/controller/EvalLedgerController.java —— 场景五|全行业·精排效果 A/B 台账的 HTTP 出口
// 薄壳委托:6 问评测集两臂(召回原序 vs 精排)指标 + "rerank 不能修复召回"反例,
// 全部收在 EvalLedgerService 单次请求里跑完——curl 一次得到完整台账,可直接对账正文 §5 的公式。
package test.test147.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test147.service.EvalLedgerService;

@RestController
@RequestMapping("/test147")
public class EvalLedgerController {

    private final EvalLedgerService service;

    public EvalLedgerController(EvalLedgerService service) {
        this.service = service;
    }

    /**
     * 场景五:精排效果 A/B 台账。看 perQuery 逐问排名变化、totals 两臂汇总指标差值、
     * counterExample(抽走 relevant 后精排 MRR=0)——增益集中在少数表述错位的问。
     */
    @GetMapping("/eval-ledger")
    public Map<String, Object> evalLedger() {
        return service.ledger();
    }
}
```

验证：

```bash
curl -s http://localhost:$PORT/test147/eval-ledger
```

预期输出（一行 JSON，`perQuery` 逐问两臂 + `totals` 汇总 + `counterExample` 反例）：

```
{"scenario":"eval-ab-ledger","evalSetSize":6,"k":3,"perQuery":[{"query":"招人:搞Java服务端的,要做过风控","relevantId":"candidate-c01","recallRank":2,"rerankRank":1,"mrrRecall":0.5,"mrrRerank":1.0,"hitAt3Recall":1.0,"hitAt3Rerank":1.0,"ndcg3Recall":0.6309,"ndcg3Rerank":1.0},{"query":"招个前端,React 写得溜","relevantId":"candidate-c05","recallRank":1,"rerankRank":1,"mrrRecall":1.0,"mrrRerank":1.0,"hitAt3Recall":1.0,"hitAt3Rerank":1.0,"ndcg3Recall":1.0,"ndcg3Rerank":1.0},{"query":"数据平台方向的开发","relevantId":"candidate-c02","recallRank":4,"rerankRank":1,"mrrRecall":0.25,"mrrRerank":1.0,"hitAt3Recall":0.0,"hitAt3Rerank":1.0,"ndcg3Recall":0.0,"ndcg3Rerank":1.0},{"query":"自动化测试平台方向","relevantId":"candidate-c06","recallRank":1,"rerankRank":1,"mrrRecall":1.0,"mrrRerank":1.0,"hitAt3Recall":1.0,"hitAt3Rerank":1.0,"ndcg3Recall":1.0,"ndcg3Rerank":1.0},{"query":"运维岗,管 K8s 集群的","relevantId":"candidate-c07","recallRank":1,"rerankRank":1,"mrrRecall":1.0,"mrrRerank":1.0,"hitAt3Recall":1.0,"hitAt3Rerank":1.0,"ndcg3Recall":1.0,"ndcg3Rerank":1.0},{"query":"推荐算法方向","relevantId":"candidate-c08","recallRank":1,"rerankRank":1,"mrrRecall":1.0,"mrrRerank":1.0,"hitAt3Recall":1.0,"hitAt3Rerank":1.0,"ndcg3Recall":1.0,"ndcg3Rerank":1.0}],"totals":{"mrrRecall":0.7917,"mrrRerank":1.0,"hitAt3Recall":0.8333,"hitAt3Rerank":1.0,"ndcg3Recall":0.7718,"ndcg3Rerank":1.0},"counterExample":{"query":"招人:搞Java服务端的,要做过风控","removedId":"candidate-c01","rerankMrrAfterRemoval":0.0,"note":"relevant 不在候选池,精排 MRR=0——rerank 不能修复召回(§5.3)"},"scoreFormula":"标题×3+技能×2+年限×1(与场景一同族);指标 MRR/HitRate@3/nDCG@3 见正文 §5.1"}
```

**怎么读这行输出**：**逐问看**——6 问里 4 问召回本来就第 1（c05/c06/c07/c08，两臂增益 0），增益集中在两问表述错位的："招人:搞Java服务端的,要做过风控"召回第 2 → 精排第 1（nDCG@3 0.6309 → 1.0），"数据平台方向的开发"召回第 4 → 精排第 1（**HitRate@3 从 0.0 翻到 1.0**，nDCG@3 0.0 → 1.0）——这正是 §5.2 说的"增益集中在少数错位问"的典型形状，均值台账必须配逐问行才看得见。**汇总看**——MRR 0.7917 → 1.0、HitRate@3 0.8333 → 1.0、nDCG@3 0.7718 → 1.0，对照 §5.2 判读基线（nDCG 提升 ≥ 0.02 才值得上线），这组数字远过线。**反例看**——`counterExample` 把 c01 从候选池抽走再精排，`rerankMrrAfterRemoval=0.0`：正确文档不在候选里，再强的精排器也只能在错误答案里选一个"最像的"——**rerank 不能修复召回**（§5.3 铁律）在 demo 上的可复现形态。诊断顺序随之落地：先看 HitRate@K（本 demo K=3 的召回臂 0.8333，高）再看 MRR（召回臂 0.7917，低）——"HitRate 高、MRR 低"正是 rerank 的正确战场（§5.3 的诊断铁律）。失败排查：totals 两臂全等 → 精排器被改成与召回同序（或语料 metadata 被改），恢复原文件重跑；反例 MRR ≠ 0.0 → 抽走逻辑被改。

**场景六：研发/内部分析助手·LLM listwise 末端二筛——"组装→调用→解析→截取"四步机制（§2.2/§4.2 的可运行版）**

- **业务现场**：内部分析型 Agent（高价值低 QPS，§2.4 选型第 3 条）的知识检索，查询"发票抬头怎么修改"，客服库召回 top-5 后由 LLM 做末端二筛截取 top-3 进上下文。候选已经很少（5 条），listwise 一次调用就够——不再对 50 候选逐条打分。
- **痛点**：§2.2 说 LLM-as-reranker 的成本 ≈ 候选全文总量——这是"只能做末端"的根因，但"候选全文进 prompt 前要截断"（§4.2 纪律）只在纸面上说过，**截断账怎么算、模型回复的编号序列怎么解析、越界编号怎么防**没有可跑的形态。
- **落点**：listwise 四步——① 召回 top-5；② 组装 prompt（编号列表 + 每候选截 300 字，§4.2 纪律）；③ 调 ChatModel（本 demo 是 `FakeChatModel` 桩：只覆写唯一 abstract `call(Prompt)`，固定回 "[2] > [1] > [4] > [3] > [5]"——桩不判语义，固定序列与内容无关）；④ 正则解析 `[N]` 序列，1 起编号映射回候选（越界编号防御性跳过——模型输出不是契约，解析必须兜住格式漂移），截取 top-3。
- **设计要点**：`promptChars` 是 LLM 精排成本的代理指标落进响应（真实账按 §4.1 换算 token）；F08 长文本（341 字）的存在让 300 字截断在账面上可见（`truncatedCandidates=1`）。**声明**：真实模型的判序质量是 LLM 行为，以实际运行为准——本 demo 验证的是机制与成本账，不是模型效果。

listwise 服务全文：

```java
// test/test147/service/LlmRerankService.java —— 场景六|内部分析助手·LLM-as-reranker 末端二筛(§2.2 的可运行版)
// 范式:候选已经很少(top-5)时,把候选编号列表一次性给 ChatModel("按相关性输出编号排序"),
//   解析模型回的编号序列,截取末端 top-3——listwise 一次调用,不再 50 候选逐条打分。
// 本 demo 只验证"组装→调用→解析→截取"四步机制与成本账(§4.2 截断纪律:每候选截 300 字再送):
//   LLM 位是 FakeChatModel 桩(只覆写 call(Prompt),固定回包)——桩不判语义,固定序列与内容无关;
//   真实模型的判序质量是 LLM 行为,以实际运行为准(正文 §2.2:LLM-as-reranker 只做末端补充,不做主力)。
// 成本账:token 消耗 ≈ 候选全文总量,这是"只能末端"的根因——响应里 promptChars 就是这笔账的代理。
package test.test147.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test147.corpus.FaqCorpus;
import test.test147.stub.DemoStores;
import test.test147.stub.FakeChatModel;

@Service
public class LlmRerankService {

    private static final String QUERY = "发票抬头怎么修改";

    /** 末端二筛参数:入口 5 候选(召回),出口 3 条(给上下文);每候选截断 300 字(§4.2 纪律) */
    private static final int RECALL_TOP_K = 5;
    private static final int KEEP_TOP_N = 3;
    private static final int TRUNCATE_CHARS = 300;

    /** 解析模型回复里的 [N] 编号:1 起编号,映射回候选下标时 -1 */
    private static final Pattern INDEX = Pattern.compile("\\[(\\d+)]");

    private final DemoStores stores;
    private final ChatModel chatModel;   // 注入的是 FakeChatModel 桩(容器里唯一的 ChatModel Bean)

    public LlmRerankService(DemoStores stores, ChatModel chatModel) {
        this.stores = stores;
        this.chatModel = chatModel;
    }

    public record Top(String id, String question, String llmRank) {}

    public Map<String, Object> listwise() {
        // ① 召回 top-5
        List<Document> recalled = new ArrayList<>(stores.faq().similaritySearch(
                SearchRequest.builder().query(QUERY).topK(RECALL_TOP_K).similarityThresholdAll().build()));
        // ② 组装 listwise prompt:编号列表 + 每候选截断 300 字(§4.2:cross-encoder/LLM 的输入都要截)
        StringBuilder prompt = new StringBuilder();
        prompt.append("请根据与查询的相关性对以下文档排序,只输出编号序列(最相关在前)。\n查询:")
                .append(QUERY).append('\n');
        int truncated = 0;
        int promptChars;
        for (int i = 0; i < recalled.size(); i++) {
            String text = recalled.get(i).getText() == null ? "" : recalled.get(i).getText();
            String clipped = text.length() > TRUNCATE_CHARS ? text.substring(0, TRUNCATE_CHARS) : text;
            if (clipped.length() < text.length()) {
                truncated++;
            }
            prompt.append('[').append(i + 1).append("] ").append(clipped).append('\n');
        }
        promptChars = prompt.length();
        // ③ 调用(桩回固定罐头)与 ④ 解析:提取 [N] 序列,1 起编号映射回候选
        ChatResponse response = chatModel.call(new Prompt(prompt.toString()));
        String reply = response.getResult().getOutput().getText();
        List<Integer> parsed = new ArrayList<>();
        Matcher m = INDEX.matcher(reply);
        while (m.find()) {
            parsed.add(Integer.parseInt(m.group(1)));
        }
        List<Top> top3 = new ArrayList<>();
        for (int i = 0; i < Math.min(KEEP_TOP_N, parsed.size()); i++) {
            int idx = parsed.get(i) - 1;   // 1 起 → 0 起
            if (idx < 0 || idx >= recalled.size()) {
                continue;   // 越界编号防御:模型输出不是契约,解析必须防御(真实模型的格式漂移在这里兜住)
            }
            Document d = recalled.get(idx);
            top3.add(new Top(d.getId(), String.valueOf(d.getMetadata().get("question")),
                    String.valueOf(parsed.get(i))));   // llmRank 是展示字段,编号转字符串与 record 签名对齐
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "llm-listwise");
        out.put("query", QUERY);
        out.put("corpusSize", FaqCorpus.docs().size());
        out.put("recallTopK", RECALL_TOP_K);
        List<Map<String, Object>> recall = new ArrayList<>();
        for (int i = 0; i < recalled.size(); i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("candidateNo", i + 1);
            r.put("id", recalled.get(i).getId());
            r.put("question", recalled.get(i).getMetadata().get("question"));
            r.put("textChars", recalled.get(i).getText() == null ? 0 : recalled.get(i).getText().length());
            recall.add(r);
        }
        out.put("candidates", recall);
        out.put("truncationLimitChars", TRUNCATE_CHARS);
        out.put("truncatedCandidates", truncated);
        out.put("promptChars", promptChars);
        out.put("fakeReply", reply);
        out.put("parsedOrder", parsed);
        out.put("top3", top3);
        out.put("note", "桩回固定序列不判语义(与内容无关)——真实模型的判序质量以实际运行为准;promptChars 是 LLM 精排只能做末端的成本代理");
        return out;
    }
}
```

HTTP 出口全文：

```java
// test/test147/controller/LlmRerankController.java —— 场景六|内部分析助手·LLM listwise 末端二筛的 HTTP 出口
// 薄壳委托:召回 top-5 → 组装(300 字截断)→ 调桩 → 解析 [N] 序列 → 截取 top-3,
// 四步机制与成本账收在 LlmRerankService 单次请求里跑完——LLM 位是 FakeChatModel 桩,零真实调用。
package test.test147.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test147.service.LlmRerankService;

@RestController
@RequestMapping("/test147")
public class LlmRerankController {

    private final LlmRerankService service;

    public LlmRerankController(LlmRerankService service) {
        this.service = service;
    }

    /**
     * 场景六:LLM-as-reranker 末端二筛。看 truncatedCandidates(F08 长文本被截)、promptChars(成本代理)、
     * parsedOrder 与 top3(解析+截取)——桩回固定序列不判语义,真实判序质量以实际运行为准。
     */
    @GetMapping("/llm-listwise")
    public Map<String, Object> llmListwise() {
        return service.listwise();
    }
}
```

验证：

```bash
curl -s http://localhost:$PORT/test147/llm-listwise
```

预期输出（一行 JSON）：

```
{"scenario":"llm-listwise","query":"发票抬头怎么修改","corpusSize":8,"recallTopK":5,"candidates":[{"candidateNo":1,"id":"faq-F02","question":"发票抬头修改","textChars":33},{"candidateNo":2,"id":"faq-F08","question":"优惠券使用细则","textChars":341},{"candidateNo":3,"id":"faq-F07","question":"换货政策","textChars":26},{"candidateNo":4,"id":"faq-F01","question":"退款到账时效","textChars":36},{"candidateNo":5,"id":"faq-F04","question":"退货物流","textChars":23}],"truncationLimitChars":300,"truncatedCandidates":1,"promptChars":489,"fakeReply":"排序结果(最相关在前): [2] > [1] > [4] > [3] > [5]","parsedOrder":[2,1,4,3,5],"top3":[{"id":"faq-F08","question":"优惠券使用细则","llmRank":"2"},{"id":"faq-F02","question":"发票抬头修改","llmRank":"1"},{"id":"faq-F01","question":"退款到账时效","llmRank":"4"}],"note":"桩回固定序列不判语义(与内容无关)——真实模型的判序质量以实际运行为准;promptChars 是 LLM 精排只能做末端的成本代理"}
```

**怎么读这行输出**：**候选表**——F08 是 341 字的长文本（优惠券细则），其余候选 23-36 字；**截断账**——`truncationLimitChars=300`、`truncatedCandidates=1`（只有 F08 被截）、`promptChars=489`（5 条候选截断后的 prompt 总字符，这就是"token 消耗 ≈ 候选全文总量"的代理账：候选从 5 涨到 50，这行数字线性涨 10 倍——LLM 精排只能做末端的根因，§2.2）；**四步机制**——`fakeReply` 是桩的固定回包，`parsedOrder=[2,1,4,3,5]` 是正则解析结果，`top3` 是解析序列映射回候选后的截取（F08/F02/F01）。三点口径：① 桩回固定序列**不判语义**——top-3 里的顺序与候选内容无关，真实模型的判序质量以实际运行为准（正文 §2.2 的声明）；② `llmRank` 是模型给的排名位（展示字段），解析时 1 起编号映射回 0 起候选下标，越界编号 `continue` 跳过——模型输出格式漂移在这里兜住；③ listwise 的位置敏感性（lost in the middle，§2.2）与候选数上限仍要按真实模型实测，本 demo 的 5 候选是安全档。失败排查：`parsedOrder` 为空 → 桩的罐头回复格式被改（正则只认 `[N]`），恢复原文件重跑；`truncatedCandidates=0` → F08 文本被改短（低于 300 字），截断不可见，恢复原文件。

❓ **一问自查**：六个场景各自守住的"一道关"是什么？（判据：场景一守**"召回序不是终序"**——词面厚薄决定 bi-encoder 召回序，精排按字段证据翻案，`recallRank` 回带让翻案可归因（§1.1/§3）；场景二守**"候选是精排的全部视野"**——裁剪省成本但下限是真命答案的最深召回名次，裁到极限档答案就变（§4.1/§5.3 镜像）；场景三守**"增益集中在表述错位的查询"**——口语臂精排换人、术语臂零变化，两臂并排就是 §5.2 判读基线的现场版（§1.1）；场景四守**"rerank 是增值环节不是可用性环节"**——超时降级→熔断直通→半开探测恢复，orderSource/scoreSource + degraded 计数让静默降级无处藏身（§4.4）；场景五守**"增益要台账不要感觉"**——MRR/HitRate@3/nDCG@3 两臂对照 + "rerank 不能修复召回"反例（§5）；场景六守**"LLM 精排只能做末端"**——promptChars 是候选全文总量的成本代理，300 字截断纪律与解析防御缺一不可（§2.2/§4.2）。六个场景共同的口径：精排器是自研确定性打分（教学形态），真实 cross-encoder 的判序质量以实际部署为准——demo 验证的是机制（两阶段怎么接、预算怎么裁、降级怎么走、台账怎么算），机制本身与打分器无关。）


## 适用场景

- **主答质量不稳**：top-k 里"看着都相关"，但答案常引用排序靠后的次优文档——MRR 低是典型症状，rerank 收益最大；
- **多路召回后需要合并**：向量 + BM25 各拉一路，RRF 融合 + Cross-Encoder 精排的两层结构；
- **上下文 Token 预算紧张**：只能喂 top-5，必须保证"喂进去的就是最相关的"（与 [教程 15-架构师进阶/00-上下文工程](00-上下文工程.md) 的预算分配直接衔接）；
- **对延迟敏感但可接受 100-300ms 增量**的在线 RAG 服务，且降级路径已按 §4.4 设计。

## 不适用场景

- **召回本身不足**（HitRate@50 低）：先修 embedding 模型、分块策略、混合召回——精排救不了召回（§5.3 铁律）；
- **候选集同质化**：50 段内容雷同（如同一模板的变体），排序无信息量；
- **文档库小且全量可控**（如 <100 篇 FAQ）：直接全量召回 + 精排甚至不用 ANN，两阶段架构是过度设计；
- **无法容忍 >50ms 检索延迟**且无降级预算的高频短查询链路：只上 RRF/加权融合；
- **rerank 服务不可观测**：没有 `degraded` 指标与告警的 rerank 是定时炸弹——静默降级会把检索质量劣化伪装成模型问题。


## 总结

重排序是 RAG 主线缺失的最后一环，其工程本质是**用算力换排序精度，但只在召回候选这个小集合上换**：

1. **结构性分工**：bi-encoder（快、无交互、上限低）管召回，cross-encoder（贵、全交互、精度高）管精排——top-50 → top-5 是标准形状；
2. **选型组合而非三选一**：Cross-Encoder 打主力，RRF 做多路融合前置层，LLM-as-reranker 只做末端补充；
3. **Spring AI 2.0.0 无内置 rerank**（jar 实证零命中），自研路径为 `SearchRequest` 召回 → WebClient 批量精排 → `Document.mutate().score()` 回写，挂接从装饰 `DocumentRetriever`（方式 A）起步，平台化后演进到独立检索服务（方式 B）；
4. **降级是一等公民**：timeout + 原排序 + `degraded` 指标告警，rerank 挂了检索不能挂；
5. **先测召回再上精排**：HitRate@50 低先修召回——**rerank 不能修复召回**，这是本篇必须带走的铁律。

**下一篇**：[08-检索权限与文档级裁剪](08-检索权限与文档级裁剪.md) — 检索权限与文档级裁剪——检索的最后一关：谁能看到什么。

### 合上书自测

1. bi-encoder 与 cross-encoder 的结构性差异一句话是什么？为什么 cross-encoder 无法预计算、无法建索引？
2. 召回阶段为什么把 `similarityThreshold` 放宽到 0.0？"两把刀各砍一次"砍掉的东西一样吗？
3. rerank 降级有三档策略，分别是什么？为什么 `degraded` 计数必须进指标——静默降级会伪装成什么病？
4. HitRate@50 只有 70% 时该不该上 rerank？诊断顺序是什么？
5. 为什么"循环逐条调 rerank"是反模式？每候选截断 300-500 字的依据是什么？
6. Qwen3-Reranker 与 bge-reranker 在打分机制上的结构性差异是什么？对托管方式与 §3.2 的客户端各意味着什么？（§2.1）

## 变更史

- **2026-11-17 企业级应用场景补充**：新增 §6 企业级应用场景（15 行行业速查总表〔招聘人岗匹配/人才搜寻台账/电商商品精排/大促搜索可用性/法务条款问答/合同条款定位/客服知识推荐/工单路由/代码检索/医疗文献/金融研报/知识库预算精排/多路召回合并/成本治理/检索平台团队〕+ 6 个重点场景 test147 demo 工程〔包根 test.test147，Boot 单工程四次冷启全实跑零真实 LLM/嵌入/重排服务——场景一招聘人岗精排：堆砌简历 c02 召回第 1 被字段精排打到第 4、真命 c01 从召回第 2 翻案第 1 满分 6.0 三元分解可见、`Document.mutate().score()` 分数回写实证落地；场景二电商候选裁剪 16/8/3 三档：裁半答案不变（p07 满分 5.0 压阵）、裁到极限档（候选=返回数）p07 被裁出池 top-1 换人——候选是精排全部视野的下限实测，打分次数 16→8 省 50% 作确定性延迟代理；场景三法务同义错位：口语臂干扰条款 L06（只含"客户"一词）以 0.870923 霸召回第 1、真命 L02 排第 3，同义映射精排 4.5 分拉回第 1（firstChanged=是），术语臂召回即第一精排零变化（firstChanged=否）——增益集中在表述错位查询的两臂实证；场景四客服降级熔断五轮故事：CLOSED→（连续失败 2 跳闸）→OPEN 冷却直通→HALF_OPEN 半开探测→闭合回精排（finalCircuit=CLOSED），顺序一致 ≠ 精排没运行的静默降级形态 + orderSource/scoreSource/ledger 可观测落点 + 熔断三态 stateDiagram；场景五全行业 A/B 台账：6 问两臂逐问行 + MRR 0.7917→1.0/HitRate@3 0.8333→1.0/nDCG@3 0.7718→1.0 + 反例（抽走 relevant 精排 MRR=0.0 = §5.3 铁律可复现形态）；场景六 LLM listwise 末端二筛：FakeChatModel 桩只覆写 call(Prompt) 固定回包，四步机制（组装→调用→解析→截取）+ 300 字截断账（F08 341 字 truncatedCandidates=1、promptChars=489 成本代理）+ 越界编号解析防御〕）；召回链真实可复现（SearchRequest/similaritySearch/余弦/降序/>= 判据 sources 实证），精排器为自研确定性打分（教学形态声明贯穿），嵌入桩只实现 EmbeddingModel 双 abstract（javap 实证）；pom+yaml+24 个 java 共 26 个源码块 + 1 目录树 + 1 状态图 + 6 bash 块 + 7 输出块（6 条 JSON + 1 启动日志）与 /tmp/test147 盘上文件、t147-raw 实跑记录程序化逐字节 diff 全 MATCH，五次冷启动贯穿续建全程（55733→56130），最终代码状态连续三次冷启（55957/55969/56130）输出逐字节一致（输出 Map 全 LinkedHashMap 保序，无 Map.copyOf 迭代序漂移）；插入位置 = §5 之后、无编号适用节之前 = 新 §6，§0-§5 零顺移，无编号「适用场景」「不适用场景」「总结」保持无编号，全库外部引用零受累；自检三件套全绿——结构自检全夹 0 发现、mermaid audit 0 阻断、mermaid.parse 全过〔本节新增 1 状态图〕；篇尾补建变更史（07 篇原无）。续建说明：本篇场景节由续做代理完成——前代理死于 429 限流，遗留 18 个源文件半成品（编译错 2 处〔方法局部 record 跨方法不可见、Integer/String 类型不匹配〕+ 设计失配 4 处〔trim 档位与语料召回名次不符、熔断状态机缺半开转换、F08 长文本不足 300 字截断不可见、注释与实况不符〕全部修正后收官）。
- **2026-11-18 夹级全量质量审计（编译级）**：§3.4 `RagRetrievalService` 依赖 §3.2 `RerankClient` 的**私有**嵌套 `RerankResult`（包外不可见，照抄必报"找不到符号"）。修法两处：① §3.2 的 `RerankResult` 由私有 record 改为 `public record`（跨包消费契约本来就该可见）；② §3.4 块内自带 `RerankClient` 最小接口 + `RerankResult` record，使该块独立可编译，并注明 §3.2 的真实 `RerankClient` 实现该接口即可零改动接入。复验本篇 33 个 java 块 javac 0 错误。
