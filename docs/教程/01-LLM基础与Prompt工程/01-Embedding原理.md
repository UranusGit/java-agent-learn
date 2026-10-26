# Embedding 原理：向量表示与语义相似度

> 「本文是对 [教程 00-Agent基础与核心/05-RAG检索增强生成 §2-§3] 的深入展开」

> **定位**：系统讲解 Embedding（词嵌入/句嵌入）的数学原理——从 Word2Vec 到 Transformer Embedding、向量空间模型、余弦相似度、Spring AI 2.0 的 EmbeddingModel API，以及 RAG 场景中 Embedding 的工程实践。
>
> **读者画像**：有基本数学基础，想理解 RAG 检索"为什么能找到相关文档"背后原理的开发者。


## 1. Embedding 是什么

### 1.1 从离散到连续

计算机处理文本的第一步是将文字变成数字。最简单的方式是 One-Hot 编码——每个词一个几乎全零的长向量：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph OneHot["One-Hot 编码：任意两词恒等距"]
        W1["猫 = [1,0,0,0,...,0]"]
        W2["狗 = [0,1,0,0,...,0]"]
        W3["汽车 = [0,0,1,0,...,0]"]
        W1 <-->|"距离恒为 √2"| W2
        W2 <-->|"距离恒为 √2"| W3
    end
```

问题在图上一眼可见：维度 = 词汇表大小（约 10 万，几乎全是 0），且**任意两个词距离相同**——"猫和狗很像、猫和汽车不像"这件事在向量上完全不存在。Embedding 要解决的正是它：把词映射进一个**语义进得了几何**的空间。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph Emb["Embedding 编码：距离承载语义"]
        E1["猫 = [0.2, 0.8, -0.1, ...]"]
        E2["狗 = [0.3, 0.7, -0.2, ...]"]
        E3["汽车 = [-0.5, 0.1, 0.9, ...]"]
        E1 <-->|"距离近：语义相似"| E2
        E3 <-.->|"距离远：语义无关"| E2
    end
```

两图对照就是"为什么需要 Embedding"：同样是三个词，One-Hot 里彼此等距，Embedding 里距离开始说话——猫狗挨得近，猫与汽车离得远。维度降到 768-3072 的稠密向量，语义相似性变成了可计算的几何关系。

### 1.2 Embedding 的核心思想

Embedding 的目标：**把离散的文本映射到连续的向量空间，使得语义相似的文本在向量空间中距离相近**。

```java
// 在 Spring AI 中，Embedding 就是一组浮点数
float[] embedding = embeddingModel.embed("Spring AI 是一个 AI 框架");
// embedding = [0.0234, -0.0871, 0.1543, ..., 0.0421]  // 通常 768 或 1536 维

// 语义相似的文本，向量也相似
float[] similar = embeddingModel.embed("Spring AI 是 Spring 官方的 AI 开发框架");
// similar 的值会非常接近 embedding

// 语义不相关的文本，向量差异大
float[] different = embeddingModel.embed("今天天气真好");
// different 的值与 embedding 差异很大
```


## 2. Embedding 的演化

### 2.1 Word2Vec（2013）

Word2Vec 把每个词映射成约 300 维向量。它最著名的证明是：语义关系居然能用**向量运算**表达——

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    K["king"] -->|"向量运算：<br/>king − man + woman"| R["结果向量"]
    M["man"] --> R
    W["woman"] --> R
    R -->|"最近邻"| Q["queen ✓"]
    R -.->|"而不是随机的别的词"| X["词表其余 ~30 万词"]
```

`king − man + woman` 的结果向量，最近邻正是 `queen`——这说明向量空间的**方向**确实编码了语义关系（性别、时态、单复数都能被减出来）。

但它有三条硬局限：① **一词一义**——bank 只有一个向量，"银行"和"河岸"混在一起；② **没有上下文**——无法区分多义词；③ **词级别**——句子级语义没有载体。这三条正是下一节"上下文 Embedding"要解决的问题。

### 2.2 上下文 Embedding（BERT/GPT 时代）

Transformer 架构的革命性在于：**同一个词在不同上下文中产生不同的 Embedding**。

```java
// "bank" 在不同上下文中，Embedding 不同
float[] bankFinancial = embeddingModel.embed("I went to the bank to deposit money");
float[] bankRiver = embeddingModel.embed("I sat by the river bank");
// bankFinancial 和 bankRiver 是不同的向量
// 因为 Embedding 模型考虑了整个句子的上下文
```

### 2.3 现代 Embedding 模型

主流模型一览（选型时维度与部署方式是先看两个指标）：

| 模型 | 维度 | 特点 |
|------|------|------|
| text-embedding-3-small（OpenAI） | 1536 | 官方 API，性价比好（支持 MRL 降维，§6.3） |
| text-embedding-3-large（OpenAI） | 3072 | 精度更高，成本约为 small 的 6 倍 |
| BAAI/bge-large-zh | 1024 | 中文效果好，开源 |
| sentence-transformers 系列 | 多规格 | 多语言，开源可自部署 |
| nomic-embed-text | 768 | 轻量级，本地部署常见 |

关键特征一句话：**维度越高 = 表达能力越强，但存储和计算成本也越高**——选型就是在效果与成本之间找平衡点（量化账见 §6）。


## 3. 向量空间与相似度

### 3.1 余弦相似度（Cosine Similarity）

Embedding 最常用的距离度量是余弦相似度——衡量两个向量方向的接近程度：

```java
public class CosineSimilarity {

    /**
     * 余弦相似度 = dot(a, b) / (|a| * |b|)
     * 范围：[-1, 1]
     * 1 = 方向完全一致（语义相同）
     * 0 = 正交（语义无关）
     * -1 = 方向相反（语义对立）
     */
    public static double cosine(float[] a, float[] b) {
        double dotProduct = 0;
        double normA = 0;
        double normB = 0;

        for (int i = 0; i < a.length; i++) {
            dotProduct += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }

        return dotProduct / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 相似度可视化["余弦相似度示例"]
        Q["查询：如何使用 Spring AI"]
        D1["文档1：Spring AI 框架使用指南<br/>相似度：0.92<br/>（高度相关）"]
        D2["文档2：Spring Boot 入门教程<br/>相似度：0.71<br/>（部分相关）"]
        D3["文档3：Python Django 开发<br/>相似度：0.23<br/>（不相关）"]

        Q --> D1
        Q --> D2
        Q --> D3
    end

    style 相似度可视化 fill:#e3f2fd
```

读图要点：同一条查询向三篇文档发散，分数就是"该进上下文的优先级"——0.92 直接进，0.23 应被阈值拦掉。但注意**分数只有在这个模型内部才可比**，阈值怎么定见 §9.5。

### 3.2 其他距离度量

| 度量 | 公式 | 特点 | 适用场景 |
|------|------|------|---------|
| **余弦相似度** | `dot/(\|a\|*\|b\|)` | 只看方向 | 文本语义（最常用） |
| **欧几里得距离** | sqrt(Σ(ai-bi)^2) | 看绝对距离 | 图像、数值 |
| **点积** | Σ(ai*bi) | 简单快速 | 向量已归一化时等价于余弦 |
| **曼哈顿距离** | `Σ\|ai-bi\|` | 网格距离 | 稀疏向量 |

```java
// 不同距离度量的实现
public class VectorDistances {

    public static double euclidean(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            double diff = a[i] - b[i];
            sum += diff * diff;
        }
        return Math.sqrt(sum);
    }

    public static double dotProduct(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }

    // 如果向量已归一化（|v|=1），点积 = 余弦相似度
    // 有些模型会输出单位向量；但这不是通用契约——不要假设，先算一次 L2 范数确认（§9.3）
}
```

### 3.3 同一组向量，三把尺子可能给出两种排序（实测）

§3.2 的表只说"看什么"，没说"数值差多少、什么时候排序会变"。用 JDK 21 单文件跑一组最小向量（`/tmp` 实测）：

```java
// /tmp/EmbMath.java（节选）
static double cosine(double[] a, double[] b) { return dot(a, b) / (norm(a) * norm(b)); }
static double euclid(double[] a, double[] b) { /* sqrt(Σ(ai-bi)²) */ }

double[] q = {1, 0}, d1 = {1, 0.1}, d2 = {10, 8};
// d1：短、方向几乎一致；d2：长、方向偏约 38.7°
```

```text
同方向不同长度 a=[3,4], b=[6,8]: cosine=1.0000  dot=50.0000  euclid=5.0000
单位向量 u=[1,0], v=[0.6,0.8]: cosine=0.6000  dot=0.6000  euclid=0.8944 = sqrt(2-2cos)
长度偏置 q=[1,0]: d1 cosine=0.9950 / dot=1.0000；d2 cosine=0.7809 / dot=10.0000
→ 按 cosine：d1 胜；按 dot：d2 胜（长向量把点积抬起来了）
归一化后 d2'：dot = cosine = 0.7809；euclid^2 + 2*cos = 2.0000
```

三条判据（选度量就是选"谁占便宜"）：

| 度量 | 对长度敏感？ | 取值范围 | 什么时候用 |
|------|-------------|---------|-----------|
| 余弦 | 否 | [-1,1] | **默认**。文本语义检索、阈值可解释、跨长度公平 |
| 点积 | 是（长向量占便宜） | (-∞,∞) | 向量已统一归一化时——此时与余弦**同序**，但更快、索引支持更广 |
| 欧氏 | 是（短向量占便宜） | [0,∞) | 向量长度本身有业务含义（坐标、图像特征）；归一化后与余弦**同序**，只是刻度不同（`d² = 2 - 2cos`） |

工程上最容易翻车的是"标定用余弦、检索用点积"：未归一化时两者排序都可能不同，阈值 0.8 的含义也随之改变（§9.5）。选度量时必须和索引算子保持一致——pgvector 的 `vector_cosine_ops` / `vector_ip_ops` / `vector_l2_ops` 必须与查询用的运算符配套，否则索引可能不被使用或结果与全表扫描不一致（[pgvector README](https://github.com/pgvector/pgvector)）。


## 4. Spring AI 的 EmbeddingModel

`EmbeddingModel` 的 API 全量正本在 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例 §2]：全部方法签名（两个 abstract 与六个 default，`embed(List<String>, EmbeddingOptions)` 两参重载**不存在**）、四种调用形态、`EmbeddingRequest`/`EmbeddingOptions` 显式控制（`EmbeddingOptions.Builder` 只有 `model`/`dimensions` 两个方法）、`dimensions()` 预置表与探测、`BatchingStrategy` 批量分批与缓存降本。`SearchRequest.builder()` 的全部配置方法与默认值（`topK` 默认 4 = `DEFAULT_TOP_K`、`similarityThreshold` 默认 0.0 = `SIMILARITY_THRESHOLD_ACCEPT_ALL`、`filterExpression` 两种写法）见其 §4.2；`VectorStore.add/similaritySearch` 的"自动嵌入 + 存储"语义同见该篇。

本节只补两块该篇未展开的配置事实（javap 实证）：

```yaml
spring:
  ai:
    openai:
      embedding:
        model: text-embedding-3-small    # 模型名
        dimensions: 1536                  # 维度（3-small 支持降维）
```

> ★ **一致性修正（2026-10-24，sources jar 复核并修订 10-22 版）**：2.0.0 的**规范键**是平铺形态 `spring.ai.openai.embedding.model/dimensions`（`OpenAiEmbeddingProperties.CONFIG_PREFIX = "spring.ai.openai.embedding"`）。旧写法 `...embedding.options.*` **仍然存在、也确实会绑定**——`options` 字段整层标了 `@DeprecatedConfigurationProperty(replacement = "spring.ai.openai.embedding")` 与 `@Deprecated(since = "2.0.0", forRemoval = true)`，其 setter 委托到平铺字段；它不会被静默忽略，但已进入删除倒计时。新代码一律写平铺键。

```java
// 使用不同的 Embedding 模型
// javap 实证：OpenAiEmbeddingModel 真实构造含 (OpenAiEmbeddingOptions)；
// OpenAiConnectionProperties/openAiApi+MetadataMode 三参构造均不存在。
// 连接配置（base-url/api-key）走 spring.ai.openai.*（OpenAiCommonProperties 前缀 spring.ai.openai）。
@Bean
public EmbeddingModel embeddingModel() {
    return new OpenAiEmbeddingModel(
        OpenAiEmbeddingOptions.builder()
            .model("text-embedding-3-large")
            .dimensions(3072)  // 高维度 = 更精确
            .build()
    );
}
```


## 5. RAG 中的 Embedding 工程

先把 Embedding 在 RAG 里的**全流程**摆出来——离线建库与在线查询两条链路，嵌入模型在两条链路上各出现一次：

```mermaid
sequenceDiagram
    autonumber
    participant DOC as 文档
    participant EM as EmbeddingModel
    participant VS as VectorStore
    participant U as 用户查询

    Note over DOC,VS: 离线建库（一次性）
    DOC->>DOC: 分块（§5.1）
    DOC->>EM: 逐块嵌入
    EM->>VS: 向量 + 原文 + 元数据入库
    Note over U,VS: 在线查询（每次请求）
    U->>EM: 查询文本嵌入
    EM->>VS: 同空间 ANN 相似检索（§7）
    VS-->>U: top-K 片段进上下文
```

读图要点：两条链路必须用**同一个**嵌入模型——§9.4 坑一的根源就在这条约束上；分块粒度（§5.1）决定每条向量承载的语义密度；查询改写（§5.2）发生在嵌入之前。下面按环节展开。

### 5.1 分块（Chunking）策略

Embedding 是对"一段文本"的向量化，太长的文档需要先分块——分块粒度是检索质量的第一杠杆。`TokenTextSplitter` 的完整用法正本在 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例 §3.2]（builder 五个 `with*` 参数与默认值、参数联动语义、`chunkSize=800` 起步的调参方法）。表里易漏的两个附加配置（javap 实证）：`withEncodingType(EncodingType)` 指定 jtokkit 分词编码；`withPunctuationMarks(List<Character>)` 自定义断句标点集合（默认常量 `DEFAULT_PUNCTUATION_MARKS`）。分块落地时另有一个常用模式：给每个 chunk 注入 `source`/`chunk_index`/`total_chunks` 元数据，检索命中后可溯源到原文档位置。

### 5.2 查询优化

```java
@Service
public class QueryOptimizationService {

    private final ChatClient chatClient;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;

    public List<Document> optimizedSearch(String userQuery) {
        // 1. 查询改写（Query Rewriting）
        String expandedQuery = chatClient.prompt()
            .system("""
                将用户问题改写为更适合检索的关键词形式。
                保持语义不变，使用更精确的术语。
                只输出改写后的问题。
                """)
            .user(userQuery)
            .call()
            .content();

        // 2. 用改写后的查询做向量搜索
        return vectorStore.similaritySearch(
            SearchRequest.builder()
                .query(expandedQuery)
                .topK(5)
                .similarityThreshold(0.75)
                .build()
        );
    }
}
```


## 6. Embedding 的维度与成本

### 6.1 维度选择

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 维度["Embedding 维度选择决策"]
        Q{"检索精度要求？"}
        Q -->|"高（法律/医疗）"| HIGH["3072 维<br/>text-embedding-3-large<br/>存储大，检索精确"]
        Q -->|"中（通用知识库）"| MID["1536 维<br/>text-embedding-3-small<br/>性价比较好"]
        Q -->|"低（大规模粗筛）"| LOW["768 维<br/>bge-small / nomic<br/>速度快，成本低"]
    end

    style 维度 fill:#e3f2fd
```

读图要点：决策入口只有一个问句——**你的检索错不起到什么程度**；精度要求越高越往大维度走，代价是存储与延迟（成本账见 §6.2）。

### 6.2 成本计算

```java
// OpenAI Embedding 定价参考（2026年）
// text-embedding-3-small: $0.02 / 1M tokens
// text-embedding-3-large: $0.13 / 1M tokens

// 索引 100 万篇文档（每篇 ~500 tokens）的成本估算：
// small: 1,000,000 * 500 / 1,000,000 * $0.02 = $10
// large: 1,000,000 * 500 / 1,000,000 * $0.13 = $65
```

### 6.3 向量降维

OpenAI 的 text-embedding-3 系列支持原生降维——高维模型输出低维向量：

```java
@Bean
public EmbeddingModel embeddingModel() {
    return new OpenAiEmbeddingModel(
        openAiClient,  // ★ 一致性修正：原写 openAiApi——2.0.0 无 1.x 的 OpenAiApi 类型，此三参构造首参是官方 SDK 客户端 OpenAIClient（见下方构造器表）
        MetadataMode.EMBED,
        OpenAiEmbeddingOptions.builder()
            .model("text-embedding-3-large")
            .dimensions(1024)  // 从 3072 降到 1024，减少存储
            .build()
    );
}
```

这张表回答：`OpenAiEmbeddingModel` 全部 9 个真实构造器——2.0 已无 1.x 的 `OpenAiApi` 类型，OpenAI 官方 SDK 客户端是 `com.openai.client.OpenAIClient`（spring-ai-openai 2.0.0 `javap` 实证）。上面三参构造成立的前提是首参为 `OpenAIClient`。

| 构造器族 | 适用 |
|----------|------|
| `(OpenAIClient)` / `(OpenAIClient, MetadataMode)` / `(OpenAIClient, MetadataMode, OpenAiEmbeddingOptions)` / `(OpenAIClient, MetadataMode, OpenAiEmbeddingOptions, ObservationRegistry)` | 自行构建官方 SDK 客户端时使用（三参形态即此族） |
| `(OpenAiEmbeddingOptions)` / `(MetadataMode, OpenAiEmbeddingOptions)` / `(OpenAiEmbeddingOptions, ObservationRegistry)` / `(MetadataMode, OpenAiEmbeddingOptions, ObservationRegistry)` | 客户端由 Boot 自动装配提供、只定制选项时使用（§4.3 即此族的单参形态） |
| `()` | 全默认（测试/原型用） |

配套的 `OpenAiEmbeddingOptions.Builder`（`javap` 实证）：`model(String)`（继承自 `AbstractOpenAiOptions.AbstractBuilder`）、`dimensions(Integer)`、`user(String)`、`encodingFormat(EncodingFormat)`、`build()`。


上面 `dimensions(1024)` 这种"同一模型输出低维向量"的能力，背后是 **MRL（Matryoshka Representation Learning，套娃表示学习）**：训练时就给向量群的多个"前 k 维截断"各配一份损失，逼得向量**前面任意一段都是一份合格的低维向量**——像套娃一样层层可用。于是"降维"从"换一个更小的模型"变成"对输出截一刀"，且截断粒度可以按存储/延迟预算自由选。

截至写作时（2026-10）支持 MRL 的常见模型：OpenAI text-embedding-3 系列、Qwen3-Embedding（0.6B/4B/8B 全系）、jina-embeddings-v4、gte-multilingual-base 等（各家可截的维度范围不同，用前查模型卡；来源：[Qwen3-Embedding 官方仓库](https://github.com/QwenLM/Qwen3-Embedding)、[Supabase Matryoshka 实战](https://supabase.com/blog/matryoshka-embeddings)）。

**一条红线：只截"用 MRL 训练过的"模型。** 对普通模型的输出直接砍尾巴（如 `Arrays.copyOf(vector, 512)`），得到的是语义残缺的废向量——不报错、不抛异常，检索质量静默劣化，症状与 §9.4 的"混用两个模型"同款。判断依据：模型卡里有没有 MRL / Matryoshka / "custom dimensions" 字样。

MRL 最大的红利是**两段式检索**：全库用前 256 维之类的低维截断做粗筛（索引小、算得快），候选集再用全维度向量精排补回精度。一次查询穿过两段的完整旅程：

```mermaid
sequenceDiagram
    autonumber
    participant Q as 查询
    participant CS as 粗筛（前 256 维低维索引）
    participant JP as 精排（全维向量）

    Q->>CS: 低维截断向量做 ANN 检索
    Note over CS: 全库索引都只存低维——存储与算力大头在这里省
    CS-->>Q: top-50 候选
    Q->>JP: 候选集用全维度重算相似度
    JP-->>Q: top-5 进上下文
    Note over Q,JP: 粗筛保速度，精排把截断损失的精度补回来
```

读图要点：全库的 10 万条向量只需要存低维（省存储），但每次查询只对 50 个候选做全维计算（省算力）——两头的大头都被砍掉了，精度靠精排兜底。

工程侧的账（截断维度对索引内存/延迟的量化收益、与 ANN 参数选型的联动）在检索索引篇展开：[教程 15-架构师进阶/06-索引与检索工程深度 §1]。本篇记原理与红线即可。


## 7. 向量索引与近似最近邻搜索

### 7.1 精确搜索 vs 近似搜索

当向量数据库中有百万级向量时，计算每个向量的余弦相似度太慢。实际系统使用**近似最近邻（ANN）搜索**。两种方式的账先摆在一起：

| 方式 | 做法 | 复杂度 | 适用规模 | 代价 |
|------|------|--------|---------|------|
| 精确搜索（暴力） | 与全部 N 个向量逐一算相似度再排序 | O(N·D) | N < 10 万 | 无（结果精确），但在线延迟撑不住 |
| ANN（HNSW / IVF / PQ） | 预建索引结构，查询沿结构跳查 | O(log N · D) | N > 100 万 | 约 95% 召回率（不是 100%） |

同一次查询在两条路径里的命运：

```mermaid
sequenceDiagram
    autonumber
    participant Q as 查询向量
    participant DB as 向量库

    Q->>DB: 取 top-5 相似文档
    alt 精确搜索（小库，N < 10 万）
        DB->>DB: 与全部 N 个向量逐一算相似度
        DB-->>Q: 精确 top-5（每次查询全库扫描，慢）
    else ANN（大库，N > 100 万）
        DB->>DB: 沿 HNSW 图从入口逐层导航
        DB-->>Q: 近似 top-5（只访问对数级数量的向量，毫秒级）
    end
    Note over Q,DB: ANN 用约 5% 的召回损失，换百倍的查询速度
```

读图要点：两条路径的接口完全一样（都是"给查询、回 top-K"）——所以从精确切到 ANN 不用改业务代码，改的是向量库内部的索引；这正是 §7.2 各家向量数据库都默认建 ANN 索引的原因。

### 7.2 Spring AI 向量数据库的选择

```java
// 不同向量数据库的 ANN 支持
// Pinecone: HNSW + PQ
// Milvus: HNSW / IVF / DiskANN
// Weaviate: HNSW
// pgvector: HNSW / IVFFlat
// Chroma: HNSW

// pgvector 示例：创建 HNSW 索引
// CREATE INDEX ON documents USING hnsw (embedding vector_cosine_ops)
// WITH (m = 16, ef_construction = 64);
```


## 8. Embedding 质量评估

### 8.1 检索质量指标

```java
public class RetrievalQualityEvaluator {

    record EvalSet(
        List<QueryDocPair> pairs  // 查询-相关文档对
    ) {}

    record QueryDocPair(
        String query,
        String relevantDocId,      // 已知相关的文档ID
        List<String> irrelevantDocIds  // 已知不相关的文档ID
    ) {}

    // 计算 Recall@K：前K个结果中包含正确文档的比例
    public double recallAtK(VectorStore store, EvalSet evalSet, int k) {
        int hits = 0;

        for (QueryDocPair pair : evalSet.pairs()) {
            List<Document> results = store.similaritySearch(
                SearchRequest.builder()
                    .query(pair.query())
                    .topK(k)
                    .build()
            );

            boolean found = results.stream()
                .anyMatch(doc -> doc.getId().equals(pair.relevantDocId()));

            if (found) hits++;
        }

        return (double) hits / evalSet.pairs().size();
    }

    // 计算 MRR（Mean Reciprocal Rank）：正确文档的排名倒数的均值
    public double mrr(VectorStore store, EvalSet evalSet) {
        double sum = 0;

        for (QueryDocPair pair : evalSet.pairs()) {
            List<Document> results = store.similaritySearch(
                SearchRequest.builder()
                    .query(pair.query())
                    .topK(10)
                    .build()
            );

            for (int i = 0; i < results.size(); i++) {
                if (results.get(i).getId().equals(pair.relevantDocId())) {
                    sum += 1.0 / (i + 1);
                    break;
                }
            }
        }

        return sum / evalSet.pairs().size();
    }
}
```


## 9. 常见问题与最佳实践

### 9.1 跨语言 Embedding

```java
// 多语言 Embedding 模型：不同语言的相同含义文本，向量应该相似
float[] zh = embeddingModel.embed("人工智能");
float[] en = embeddingModel.embed("artificial intelligence");
// 好的多语言模型：cosine(zh, en) > 0.85

// 推荐模型：text-embedding-3-large（多语言）、BAAI/bge-m3
```

中英差异要拆成两件事看：

1. **分词效率不同**：同一个意思，中文的 token 数往往更高。用 Spring AI 同款 jtokkit（cl100k_base）实测：35 个汉字 = 39 tokens（1.11 token/字），对应英文 145 字符 = 24 tokens（0.17 token/字符）——中文字符少，但 token 不一定少。这直接影响按 token 计的 `chunkSize` 和成本估算：同样"800 token 一块"，中文块承载的字数远少于英文块。
2. **跨语言对齐是模型能力**：多语言模型会把中英文同义句映射到相近区域；纯英文模型不会。上面注释里的 `cosine(zh,en) > 0.85` 只是经验参考线，不是模型契约，必须拿自家语料按 §9.5 的方法标定。

```text
中文 35 字 → 39 tokens；英文 145 字符 → 24 tokens（jtokkit 1.1.0 / CL100K_BASE 实测）
```

### 9.2 长文本处理

```java
// Embedding 模型有输入长度限制（通常 512-8192 tokens）
// 超长文本需要分块后分别 Embedding

// 方法1：平均池化（简单但不精确）
float[] embedLongDocument(String longText) {
    List<Document> chunks = splitter.split(Document.builder().text(longText).build());
    List<float[]> embeddings = chunks.stream()
        .map(doc -> embeddingModel.embed(doc.getText()))
        .toList();

    // 对所有块的向量取平均
    return averageVectors(embeddings);
}

// 方法2：max pooling
// 方法3：使用支持长文本的 Embedding 模型（如 Voyage AI）
```

### 9.3 向量归一化

```java
// 确保 Embedding 向量归一化（|v| = 1）
// 有些模型（尤其托管 API）会输出单位向量，但这不是通用契约——
// 入库前用一次范数检查确认；不确定就显式归一化，保证 §3.3 的度量口径一致
float[] normalize(float[] vector) {
    double norm = 0;
    for (float v : vector) norm += v * v;
    norm = Math.sqrt(norm);

    float[] normalized = new float[vector.length];
    for (int i = 0; i < vector.length; i++) {
        normalized[i] = (float) (vector[i] / norm);
    }
    return normalized;
}
```


### 9.4 新手坑一：入库和查询用了两个不同的嵌入模型

先记住一条铁律：**同一个向量库里的所有向量、以及每一次查询，必须出自同一个嵌入模型**。违反它的后果是 RAG 检索质量"静默崩塌"——所谓静默，就是**不报错、不抛异常、日志一片祥和**，只是召回回来的文档越来越不像话。这也是"语义相近却没召回"的头号根因。

为什么？回到 §1.2 的核心思想：嵌入模型是把文本映射到**它自己的**向量空间。同样是"猫"这个词，在 bge 模型里可能是 `[0.2, 0.8, -0.1, ...]`，在 OpenAI 模型里可能是 `[-1.3, 0.05, 0.4, ...]`——两套数字根本不在同一个坐标系里。拿 A 空间的坐标去和 B 空间的坐标算余弦相似度，算出来的不是相似度，是**噪音**。

打个比方：入库向量是按**北京地图**标的经纬度，查询向量是按**上海地图**标的经纬度——数字都合法，但拿去互相比对，永远找不到正确位置。先看建库时发生了什么：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    DOC["文档分块"] --> MA["模型 A 嵌入<br/>bge-large-zh"]
    MA --> SA["向量空间 A<br/>库里存了 10 万条"]
    style DOC fill:#c8e6c9
    style MA fill:#c8e6c9
    style SA fill:#c8e6c9
```

再看查询时——换了一个模型，落进了另一个空间：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q["用户问题"] --> MB["模型 B 嵌入<br/>text-embedding-3-small"]
    MB --> SB["向量空间 B<br/>只有查询这一条"]
    style Q fill:#ffcdd2
    style MB fill:#ffcdd2
    style SB fill:#ffcdd2
```

两张图对照：绿色链（建库）产出 10 万条 A 空间坐标，红色链（查询）产出 1 条 B 空间坐标——两个空间永不相交，拿 B 的坐标去 A 里算相似度，产出的只有噪音。

补充一个细节：混用两个模型时，如果两者**维度不同**（如 1024 维 vs 1536 维），向量库建表时列宽固定，写入阶段就会当场报错——这反而"因祸得福"；真正危险的是**维度恰好相同**的两个模型混用，一路静默到底。所以"没报错"不代表"没踩坑"。

怎么防：Spring AI 的 `VectorStore` 底层持有**一个** `EmbeddingModel`，`add()` 和 `similaritySearch()` 自动走同一个模型（§4 开头说的"自动嵌入"语义）——单模型场景天然安全。坑集中在两类架构里：① 换模型时只改了查询侧配置，库里的旧向量没有重建；② 多个子系统各自配了不同的嵌入模型，却共写同一个库。排查口诀：**先核对两条链路的 model 名是否一致，再谈检索质量调优**。

衔接：换嵌入模型必然要重建或迁移索引，停机重建 / 双索引并行 / 版本化集合三套方案的完整工程正本在 [教程 05-SpringAI核心机制/14-嵌入模型升级与索引迁移]。

### 9.5 新手坑二：相似度分数跨模型不可比——阈值不能搬着走

§5.2 的代码里有一行 `similarityThreshold(0.75)`。初学者最容易把它当成"通用标准"，抄到任何项目、任何模型上——**这是错的**。0.75 只对"产生这批向量的那一个模型"有意义。

原因：不同模型对"语义相似"的**标定尺度**不同。有的模型把相似文本对的余弦相似度集中在 0.85–0.95 区间，有的集中在 0.5–0.7。同样是 0.8 这个分数：在前者可能只是"普通相关"，在后者可能已经是"几乎同义"。**分数只在同一个模型内部可比，跨模型比较毫无意义**——0.8 在 A 模型和 B 模型里，含义完全是两回事。

打个比方：两位老师批卷，一位手下留情、全班 90 分起步，一位严格、班均 60 分——同样一个 80 分，在两个班里代表的水平完全不同。

连带的工程规则：**换嵌入模型 = 所有阈值必须重新标定**（这也是坑一"升级迁移"成本的一部分）。标定不是拍脑袋：最小可操作方法在 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例 §4.3]——拿金标准问题集看正确文档的距离分位数，取 P10 附近起步。§5.2 那个 0.75 不是魔法数字，只是"那个模型"的一次标定结果。

落地时最好把"阈值"拆成两条线，而不是一个数：

- **召回线**：低于它完全不进候选——控制送进 rerank/LLM 的噪音与成本。
- **可用线**：高于它才允许模型直接据此回答；落在两线之间的结果走"资料不足/转人工"兜底。

两条线都用自家金标准分数分布定：正样本分位数定召回线，负样本分位数定可用线；两线之间交给 rerank 或人工。上线后持续监控分数分布——模型没换、语料分布变了，分数也会漂移。

### 9.6 新手坑三：入库和查询的文本"长相"不一致

第三个坑最隐蔽：两边用的**明明是同一个模型**，但喂进去的文本形态不一样。

典型现场：入库时给每个 chunk 拼了标题前缀（`《Spring AI 入门》第三章：Advisor……`），查询时却拿用户的裸问题（`advisor 是什么`）直接嵌入。前缀、Markdown 符号、大小写、空白都是输入的一部分，会把向量往不同方向拉——**同一个语义、两种文本形态，落在同一向量空间的不同区域**。注意它和坑一的区别：坑一是两个空间，坑三是同一个空间里错开了位置——但召回率照样掉，症状很像。

打个比方：仓库里贴了标签的货放在 A 区、没贴标签的同样的货放在 B 区——取货时按"贴了标签"的规矩去找，自然扑空。

怎么防：立一条**"查询形态 = 入库形态"**的纪律，并把预处理收敛成**一个公共函数**（清洗、加前缀、大小写规则全在里面），入库与查询两端都调用它——禁止两边各写一套"看起来差不多"的逻辑。§5.2 的查询改写（Query Rewriting）也受这条管辖：改写后的文本会拿去嵌入，它与你入库文本的形态差异，同样会吃掉召回率。

### 9.7 超长输入：先问"超了会怎样"，再决定怎么切

嵌入模型对**单条输入**有 token 上限，和批大小是两个独立限制。以 Azure OpenAI 托管的 text-embedding-3 系列为例：单条最大请求 8,192 tokens，单次数组最多 2,048 条输入（[Azure OpenAI 模型页](https://learn.microsoft.com/en-us/azure/ai-services/openai/concepts/models)；OpenAI 直连以官方模型页为准）。

超限后有三种可能，**不能靠猜**：

| 行为 | 表现 | 风险 |
|------|------|------|
| 直接拒绝 | HTTP 400 / 异常 | 最安全——至少你知道 |
| 静默截断 | 请求成功，尾部被 tokenizer 砍掉 | 最危险——向量只代表前半段，检索"后半段内容"永远召回不到 |
| 客户端预截断 | SDK/网关先切再发 | 取决于切法，通常也是静默的 |

**探测法**（需真实模型）：把一段长文本记为 `A = 前缀 + 唯一尾巴`，只嵌入前缀记为 `B`；若 `cosine(embed(A), embed(B)) ≈ 1.0`，说明尾巴根本没进模型——静默截断实锤。若直接抛错，则是拒绝型。把探测结果写进接入文档，别让下一个人再猜。

**对策**：入库前按 token 切块（§5.1），块大小留出安全余量（如上限的 80%）；用目标模型的分词器计数，不要用字符数估（§9.1 的中英差异就是反例）。注意：把多个 chunk 的向量取平均（§9.2）≠ 对整篇文档做嵌入，检索时应按 chunk 建索引、命中后回溯原文。

### 9.8 批量与并发：`embed(List)` 不等于"自动分批"

Spring AI 2.0 的三个批量入口（javap 实证 + 默认方法字节码）：

| 入口 | 实际行为 | 适用 |
|------|---------|------|
| `embed(List<String>)` | 把整个 list 装进**一个** `EmbeddingRequest`，只调用一次 `call()` | 小批量、能确保不超供应商单次条数上限 |
| `embed(List<Document>, EmbeddingOptions, BatchingStrategy)` | 先按策略切批，再**每批一次** `call()` | 大规模入库（`TokenCountBatchingStrategy` 按 token 数切） |
| `embedForResponse(List<String>)` | 返回 `EmbeddingResponse`，可拿 usage 元数据 | 需要计量/调试时 |

第一行是最容易踩的坑：拿 10,000 条 chunk 直接 `embed(list)`，只会发出一个巨型请求，供应商可能按"单次最多 2,048 条"直接拒绝（以 §9.7 的 Azure 口径为例）。大库入库用 Document 重载 + `TokenCountBatchingStrategy`，或自己按"条数 + token 数"双上限切。

并发的账：嵌入是网络 I/O，串行跑满带宽很慢；但**无界并行**会把限流打满、把重试风暴放大。用有界并发（信号量或 Reactor `flatMap(fn, concurrency)`），并发度按供应商 RPM/TPM 与失败率调；WebFlux 里 `embed` 是阻塞调用，必须挪到 `boundedElastic`（[教程 04-Reactor响应式实操/08-调度器与线程实操]）。另外，按内容哈希缓存向量：同一 chunk 重复入库时直接复用，省的是真金白银。


## 适用场景与不适用场景

**适用场景**：理解检索为什么「语义相近却没召回」（嵌入空间几何与分块粒度都是机制层原因）；选嵌入模型时读懂维度/最大长度/多语言能力三个指标；为 RAG 质量问题做机制级归因。
**不适用场景**：分块器的完整参数正本（→ [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例 §3.2]，本篇只讲机理）；嵌入模型升级与索引迁移的工程方案（→ [教程 05-SpringAI核心机制/14-嵌入模型升级与索引迁移]）。

## 10. 总结
<!-- ★ 一致性修正（2026-10-22）：原此处连续出现两个「## 10. 总结」标题，删除重复的一个 -->

Embedding 是 RAG 和语义搜索的数学基础。理解它的工作原理，才能在工程实践中做出正确的决策：

1. **本质**：把文本映射到连续向量空间，语义相似的文本向量距离近
2. **上下文感知**：现代 Embedding 模型（基于 Transformer）根据上下文生成不同的向量
3. **余弦相似度** 是最常用的语义相似度度量——衡量向量方向的接近程度
4. **分块策略**：长文档需要分块后分别 Embedding，块大小影响检索精度
5. **维度选择**：768（轻量）→ 1536（标准）→ 3072（高精度），权衡效果与成本
6. **近似搜索**：百万级向量需要 ANN 算法（HNSW/IVF），牺牲少量精度换取巨大速度提升
7. **质量评估**：用 Recall@K 和 MRR 量化检索质量

在教程 00-Agent基础与核心/05-RAG检索增强生成（RAG 检索增强生成）中，`VectorStore.similaritySearch()` 底层就是 Embedding + ANN 搜索。理解 Embedding 原理，才能优化分块策略、选择合适维度、调试检索质量问题。


**进阶衔接地图**——本篇是 Embedding 的基础正本，只负责"原理 + 第一坑"。工程层的每个方向都有一篇正本等着你，先记路标，用到再出发：

| 方向 | 去处 | 一句话预告 |
|------|------|-----------|
| 嵌入模型与向量库工程全量 | [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例] | EmbeddingModel 全部方法签名、四种调用形态、SearchRequest 全配置与 pgvector 落地——API 层的 ground truth |
| 嵌入模型升级与索引迁移 | [教程 05-SpringAI核心机制/14-嵌入模型升级与索引迁移] | 换模型的完整工程：三套迁移选型、回填管线、验证闭环与阈值重校准（§9.4 坑一的根治方案） |
| 批量向量化 | [教程 15-架构师进阶/12-批量推理与请求合并] | 百万级文档入库时"逐条调用"撑不住——把请求合并成批的吞吐与成本工程（含批量 Embedding 生成的决策节点） |
| 多模态检索与嵌入 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3.5] | 表格、图表、扫描件怎么进向量库——多模态 RAG 的解析层与嵌入层 |


### 合上书自测

1. `EmbeddingModel` 有 `embed(List<String>, EmbeddingOptions)` 重载吗？批量嵌入且要自定义选项的正确写法是什么？
2. `SearchRequest` 的 `topK` 与 `similarityThreshold` 默认值各是多少？对应哪两个常量？
3. `TokenTextSplitter` 不做任何配置时，每个 chunk 的目标大小是多少 token？`withKeepSeparator` 默认是开还是关？（builder 全参数正本在 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例 §3.2]，答案学到那边再回来对）
4. 余弦相似度与点积在什么条件下等价？这解释了"大多数 Embedding 模型输出可直接用点积"的什么前提？
5. Spring AI 2.0 里 OpenAI 官方 SDK 客户端的类型是什么？1.x 的 `OpenAiApi` 还存在吗？
6. 入库用模型 A、查询用模型 B，系统会报错吗？检索会发生什么？排查这个问题的第一步是什么？（§9.4）
7. 在模型 A 上标定好的 `similarityThreshold = 0.85`，迁移到模型 B 后能直接沿用吗？重标定的最小可操作方法在哪篇？（§9.5）
8. "入库 chunk 带标题前缀、查询不带"与"两边用不同模型"，哪个是两个向量空间的问题、哪个是同一空间内分布错位？（§9.4 / §9.6）
9. `dimensions(1024)` 对 text-embedding-3 为什么合法？对一个没有做过 MRL 训练的模型直接截断前 512 维，会发生什么？（§6.3）
10. 嵌入模型单条输入超限有哪三种可能行为？怎么用一次 `cosine` 对比探测出"静默截断"？（§9.7）
11. `embed(List<String>)` 传 10,000 条文本，实际发出几次供应商请求？大库入库应该用哪个重载？（§9.8）
