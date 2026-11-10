# Embeddings 与向量数据库全量样例

> **定位**：本文讲 Spring AI 2.0.0 的 **Embeddings 与 VectorStore 工程化全量样例**——`EmbeddingModel` 的全部调用形态与维度探测机制、`Document` 的构建与切分、`VectorStore` 抽象的全量方法、`SearchRequest` 与相似度阈值调优、元数据过滤 DSL 的两种写法、pgvector 的完整企业落地（依赖/配置键/索引/批量导入/维度容错），以及与 ChatClient 组合的检索服务。向量库**选型对比**见 [教程 00-Agent基础与核心/06-向量数据库选型]，**高级 RAG 与 Agentic 检索**见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG]——本文专讲官网 Embeddings/VectorStore 的工程化落地。
>
> **怎么读这篇**：全篇按「样例 → 知识」组织——**每个样例先给可跑代码与预期输出，规格与边界随后从样例中引出**。四个企业级样例层层加深：① 缓存装饰器（§2.6）→ ② 多租户过滤检索（§5.5）→ ③ 批量导入与维度守卫（§6.4-6.5）→ ④ 检索服务完整 Controller（§7）；§1.3 的样例全景表是全篇地图，通读按序最顺，带着问题可按表直奔对应样例。
>
> **工程基线**：本篇**不新建工程**——沿用你在 [教程 00-Agent基础与核心/05-RAG检索增强生成] 跑通的基础 RAG 工程（`spring-ai-starter-model-openai` 自动装配 `EmbeddingModel`），所有样例类逐个拷进该工程即可编译运行。§2-§5 的检索样例在内存版 `SimpleVectorStore` 上就能跑（过滤表达式与阈值都是 `VectorStore` 接口语义），§6 起按 pgvector 生产落地升级（依赖与配置见 §6.1，升级时摘除内存 Bean——§6.1 有说明）。跑通 §7 的检索服务后，你手里就是 [教程 05-SpringAI核心机制/14-嵌入模型升级与索引迁移] §1.1 实验要用的那个工程。
>
> **读者画像**：已经跑通基础 RAG demo，需要把检索层落到生产（pgvector、多租户过滤、批量导入、缓存降本）的中高级 Java 工程师。
>
> **前置阅读**：[教程 00-Agent基础与核心/05-RAG检索增强生成]（RAG 基础概念）、[教程 00-Agent基础与核心/02-ChatClient与对话模型]（对话 API）。


## 1. 检索管线全景与本文坐标

### 1.1 写入与查询的两条链路

你已经有一个能跑的 RAG 服务（工程基线见篇首）。把它落到生产之前，先看清这个系统的全貌：向量检索系统有两条独立链路——**写入链路**（文档 → 切分 → 嵌入 → 入库）与**查询链路**（问题 → 嵌入 → 过滤检索 → 喂给 LLM）。两条链路的成本结构与故障模式完全不同，分别治理。

写入链路（离线/准实时）——从数据源到向量库的六站，每一站的输入与产物：

| 站 | 做什么 | 输入 → 产物 |
|----|--------|------------|
| ① 数据源 | 从 DB / 文件 / 结构化记录取原始内容 | 原始记录 |
| ② 构建 Document | 打包正文与元数据（§3.1） | `Document`（text + metadata） |
| ③ TokenTextSplitter 切分 | 按 Token 预算切块（§3.2） | `List<Document>` 文档块 |
| ④ BatchingStrategy 分批 | 按 Token 上限切批（§2.5） | `List<List<Document>>` 批次 |
| ⑤ `EmbeddingModel.embed(List)` | 批量嵌入（§2.1 形态二） | 每文档一个 `float[]` 向量 |
| ⑥ `VectorStore.add` | pgvector 批量入库（§6.4） | `vector(%d)` 行 |

六站纯先后、无分支——按图规范硬闸门用表格不用图；读完应能说出"一份文档要经过哪几次加工才能变成一行向量"。

查询链路（在线）——一次检索从问题到候选：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    Q1["用户问题"] --> Q2["EmbeddingModel.embed(query)<br/>单条嵌入（在线成本点）"]
    Q2 --> Q3["SearchRequest<br/>query/topK/threshold"]
    Q3 --> Q4{"filterExpression<br/>租户过滤?"}
    Q4 -->|"是"| Q5["Filter DSL 转 native 条件<br/>AND metadata->>'tenantId'"]
    Q4 -->|"否"| Q6["全库检索"]
    Q5 --> Q7["相似度检索<br/>ORDER BY distance LIMIT topK"]
    Q6 --> Q7
    Q7 --> Q8["Document.getScore()<br/>阈值截断后喂 LLM"]
```

读图要点：与写入链路相反，查询链路有真分支——`filterExpression` 有无决定了走过滤翻译还是全库扫描，两条支路在相似度检索处汇合。后面 §5（Filter DSL）、§6.7（过滤与近似索引的召回陷阱）都长在这个分支上。

两条链路在**向量存储**处衔接：写入链路的终点（`vector(%d)` 行）正是查询链路 Q7 扫描的数据——写一次、查万次，这就是"离线贵、在线省"的成本结构。

两条链路的治理重点不同：写入链路是**吞吐问题**（批量嵌入分批、JDBC 批大小、幂等去重），失败恢复靠水位重跑；查询链路是**延迟与成本问题**（单条嵌入一次 RPC、库内检索一次 SQL、缓存命中可省掉前者）。把两条链路混在一个服务里同步治理，是检索系统早期最常见的设计错误——离线批量导入挤占在线检索资源。

### 1.2 实证基准

与全体系一致，本文 spring-ai-model / spring-ai-vector-store 等本机已有 jar 的类、方法签名均经 `javap` 实证（版本 `2.0.0`）；**⚠ 例外：pgvector 族（`PgVectorStore`/`PgVectorStoreAutoConfiguration`/`PgVectorStoreProperties` 及其全部配置键）本地仓库未拉取**（BOM 2.0.0 收录但 jar 不在本机）——§6 的 pgvector 签名/常量/键名按官方 2.0.x 文档与 GitHub v2.0.0 tag 源码形态书写（未实证区），引入依赖后需先拉包 javap 复核：

| 类 | 关键成员（实证签名） |
|------|------|
| `embedding.EmbeddingModel` | `call(EmbeddingRequest)` abstract / `embed(Document)` abstract / `embed(String)` / `embed(List<String>)` / `embed(List<Document>, EmbeddingOptions, BatchingStrategy)` / `embedForResponse(List<String>)` / `dimensions()` 均为 default |
| `embedding.EmbeddingRequest` | 构造器 `(List<String>, EmbeddingOptions)` |
| `embedding.EmbeddingResponse` | `getResults()` / `getResult()` / `getMetadata()` |
| `embedding.Embedding` | `(float[], Integer)` + `getOutput()` / `getIndex()` |
| `embedding.EmbeddingOptions` | `getModel()` / `getDimensions()` / `static builder()` |
| `embedding.AbstractEmbeddingModel` | `dimensions()` 缓存 + 静态 `dimensions(model, modelName, dummyContent)` 探测 |
| `embedding.BatchingStrategy` | `batch(List<Document>)` → `List<List<Document>>` |
| `document.Document` | 5 构造器 + `builder()` / `getText()` / `getMetadata()` / `getScore()` / `mutate()` |
| `transformer.splitter.TokenTextSplitter` | 5 构造器 + `builder()`（7 个 withXxx 方法） |
| `vectorstore.VectorStore` | `add(List<Document>)` / `delete(List<String>)` / `delete(Filter.Expression)` / `delete(String)` / `similaritySearch(SearchRequest)` / `getName()` / `getNativeClient()` |
| `vectorstore.SearchRequest` | `builder()`：`query/topK/similarityThreshold/similarityThresholdAll/filterExpression(Expression或String)/build` |
| `vectorstore.filter.Filter` | `Expression` record `(type, left[, right])`；`ExpressionType` 枚举 13 值 |
| `vectorstore.filter.FilterExpressionBuilder` | `eq/ne/gt/gte/lt/lte/in/nin/isNull/isNotNull/group/and/or/not` |
| `pgvector.PgVectorStore` ⚠未实证区 | `builder(JdbcTemplate, EmbeddingModel)`；常量 `OPENAI_EMBEDDING_DIMENSION_SIZE=1536`、`MAX_DOCUMENT_BATCH_SIZE=10_000` 等（官方文档口径，jar 未拉取） |

> **2.0.0 无 LIKE / BETWEEN**：`Filter.ExpressionType` 枚举只有 `AND/OR/EQ/NE/GT/GTE/LT/LTE/IN/NIN/NOT/ISNULL/ISNOTNULL` 十三值（javap 实证），文本 DSL 同样不支持——网上常见的 `like`/`between` 写法属其他版本或记忆混淆，本文不采用。

### 1.3 本篇的样例全景：按这张表挑样例跑

全篇是"样例集"而非单线故事——每个样例独立可跑、只做一件事，做完顺手收下它背后的规格与边界。按节号顺序通读最顺；带着具体问题来时，按表直奔对应样例：

| 样例 | 节 | 做什么 | 你会看到什么 | 带出的知识 |
|------|----|--------|-------------|-----------|
| 四种调用形态 | §2.1 | 把一段文本嵌成向量 | 控制台打印 index / dims / model | `EmbeddingModel` 方法面、`EmbeddingResponse` |
| 显式 EmbeddingRequest | §2.3 | 换模型档位、请求侧降维 | 返回向量长度 = 1024 | `EmbeddingOptions` 的两个自由度 |
| 企业级样例① 缓存装饰器 | §2.6 | 给 `embed(String)` 加容量上限缓存 | 同一问题第二次检索零出网 | abstract/default 分界、装饰器顺序 |
| 文档构建与切分 | §3.1-3.2 | 业务记录变 Document 块 | 块列表（chunkSize=800） | 业务 ID 幂等、切分参数分工 |
| 内存库快照 | §4.4 | `SimpleVectorStore` save/load | 快照文件生成、二次启动零嵌入 | 单元测试与本地原型 |
| 企业级样例② 多租户过滤 | §5.5 | 租户条件服务端强制注入 | 只回本租户的文档 | Filter DSL 两种写法、注入防御 |
| pgvector 落地 | §6.1-6.3 | 依赖 / 配置 / 建表 / 编程式装配 | 启动后库里多出 `vector_store` 表 | 配置键全表、Builder 全参 |
| 企业级样例③ 批量导入+维度守卫 | §6.4-6.5 | 十万级导入、维度容错 | 入库块数；维度不匹配直接报错 | 两层分批、幂等、换模型纪律 |
| 企业级样例④ 检索服务 | §7 | 租户头 → 过滤检索 → 生成回答 | `curl /ask` 拿到回答或兜底话术 | WebFlux 阻塞包装、空结果分支 |


## 2. EmbeddingModel：API 全量

### 2.1 四种调用形态

先跑起来：`EmbeddingModel` 的四种调用形态，一个类看全。拷进基线工程，在任意能拿到 Bean 的入口（如一个 `ApplicationRunner`）里调 `shapes()`，启动应用：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;

public class EmbeddingShapes {

    private final EmbeddingModel embeddingModel;

    public EmbeddingShapes(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    public void shapes() {
        // 形态一：单文本 → float[]（最常用，查询链路）
        float[] queryVector = embeddingModel.embed("如何配置 pgvector 索引?");

        // 形态二：批量文本 → List<float[]>（写入链路）
        List<float[]> batchVectors = embeddingModel.embed(List.of("第一段文本", "第二段文本"));

        // 形态三：批量 → EmbeddingResponse（带索引与用量元数据）
        EmbeddingResponse response = embeddingModel.embedForResponse(List.of("a", "b"));
        response.getResults().forEach(e ->
                System.out.println("index=" + e.getIndex() + " dims=" + e.getOutput().length));
        System.out.println("model=" + response.getMetadata().getModel());

        // 形态四：Document → float[]（内容提取由 getEmbeddingContent 决定，默认 getText()）
        float[] docVector = embeddingModel.embed(new Document("要被嵌入的正文内容"));
    }
}
```

**预期输出**（基线配置 `text-embedding-3-small`，默认 1536 维）：

```text
index=0 dims=1536
index=1 dims=1536
model=text-embedding-3-small
```

四个形态一眼分工：**形态一**是查询链路的每一次在线嵌入；**形态二**是写入链路的批量嵌入；**形态三**在批量之上多给索引与用量元数据（对账与排错用）；**形态四**是 `VectorStore.add` 内部实际走的入口。看到 `dims=1536` 了吗——维度由配置的模型决定，本文 §6 的建表示例写的是 `vector(1024)`，两者不一致就是生产事故——"维度从哪来、怎么守住"正是 §2.4 与 §6.5 的主题。

### 2.2 接口分层：两个 abstract 与六个 default

四种形态背后是同一个接口。`EmbeddingModel` 的方法面回答一个问题：「供应商实现要写多少、框架替你做了多少」：

| 分层 | 方法 | 谁提供实现 |
|------|------|-----------|
| **abstract** | `call(EmbeddingRequest)` | 供应商必写——「原始调用」原语：一次请求打供应商 API |
| **abstract** | `embed(Document)` | 供应商必写——「文档内容提取」原语（默认 `getText()`） |
| **default** | `embed(String)` / `embed(List<String>)` / `embedForResponse(List<String>)` / `embed(List<Document>, EmbeddingOptions, BatchingStrategy)` / `dimensions()` | 框架组合——接口 default 方法，用上面两个原语组合出来 |

设计要点就一句：**只有 `call(EmbeddingRequest)` 和 `embed(Document)` 是抽象的**——供应商实现只需实现两个原语，其余全部由接口 default 方法组合出来。这决定了：任何装饰器（缓存、重试、计量）只要实现 `EmbeddingModel` 接口包一层，就能对全部调用形态生效——§2.6 的缓存样例正是这么做的。

多个装饰器叠加时有顺序语义：

| 位置 | 装饰器 | 为什么 |
|------|--------|--------|
| 最外层 | 缓存 | 命中直接返回，零下游调用 |
| 缓存内层 | 计量/观测 | 只统计真实 API 调用——顺序错了，指标会把缓存命中也算进 API 调用量，观测数据失真 |
| 最内层 | 重试 | 紧贴供应商客户端 |

先立一条铁律：**写入与查询必须使用同一个嵌入模型（含相同版本与维度配置）**。嵌入空间的几何结构由模型唯一决定——两个模型的向量空间互不可比，混用的结果不是「精度下降」而是「语义错乱」：余弦相似度看起来有值，实际是随机噪音。这条例程决定了后面所有的维度守卫与迁移设计（§6.5）。

### 2.3 EmbeddingRequest/EmbeddingOptions：显式控制一次调用

`embed(String)` 便捷方法背后走的是「默认 options + 单元素 request」。需要**换模型档位或降维**时，直接构造 `EmbeddingRequest`：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

public class ExplicitEmbeddingRequest {

    private final EmbeddingModel embeddingModel;

    public ExplicitEmbeddingRequest(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    public EmbeddingResponse embedWithOptions(List<String> texts) {
        EmbeddingRequest request = new EmbeddingRequest(
                texts,
                EmbeddingOptions.builder()
                        .model("text-embedding-3-small")   // 供应商模型档位
                        .dimensions(1024)                  // 请求侧降维（OpenAI 3 系支持）
                        .build());
        return embeddingModel.call(request);
    }
}
```

**预期现象**：`dimensions(1024)` 生效时，返回的每个 `Embedding.getOutput().length` 都是 1024——供应商在嵌入时就完成了降维。

`EmbeddingOptions.Builder` 只有 `model(String)` 和 `dimensions(Integer)` 两个方法（javap 实证）——比 ChatOptions 朴素得多，因为嵌入调用本质上只有这两个自由度。

注意 `dimensions(1024)` 的语义是**请求供应商在嵌入时就压缩到目标维度**（OpenAI text-embedding-3 系列支持 Matryoshka 式截断降维），与「嵌入后手动截断前 1024 维」不等价——供应商侧降维经过重训练对齐，精度损失远小于硬截断。不支持的模型（如 ada-002）会忽略该参数或报错，行为以供应商为准——这也是 §6.5 维度守卫必须在写入前做的原因。

### 2.4 dimensions()：预置表与真实探测

维度（vector 的长度）是向量库建表的前提，`dimensions()` 的实现是两层策略（`AbstractEmbeddingModel` 源码实证）：

1. **预置表**：`embedding-model-dimensions.properties` 内置了 `text-embedding-ada-002=1536` 等已知模型的维度，命中直接返回，**零成本**；
2. **真实探测**：表里查不到时，`embeddingModel.embed(dummyContent).length` ——**发一次真实的嵌入请求**数返回数组长度，结果缓存在 `AtomicInteger` 里，进程内只探一次。

预置表内置于 `spring-ai-model` jar 的 `embedding/embedding-model-dimensions.properties`（`text-embedding-ada-002=1536` 等条目），只覆盖 OpenAI 系列老模型——第三方模型（bge、m3e、自微调模型）一律走探测路径。

并发语义上，`embeddingDimensions` 是 `AtomicInteger`，多线程同时首次调用可能出现几次重复探测（CAS 竞争），最终收敛到同一值——探测成本可忽略，但**探测发生在启动建表路径上**（pgvector `embeddingDimensions()` 内部调用），意味着 dimensions 未配置且模型不在预置表时，应用启动即触发一次嵌入 API 调用，启动依赖外部服务的可用性。

工程含义：`dimensions()` 首次调用可能产生一次 API 计费；非 OpenAI 兼容模型在 pgvector 建表前必须让 `dimensions()` 可用（配置化指定优于探测，§6.5）。

### 2.5 BatchingStrategy：批量嵌入的分批策略

`embed(List<Document>, EmbeddingOptions, BatchingStrategy)` 的分批由 `BatchingStrategy` 决定。默认可用的实现是 `TokenCountBatchingStrategy`（按 Token 数切批，防止单请求超模型上限）：

```java
// Spring AI 2.0.0 —— Token 预算分批（构造器三参版：编码类型 + 每批 Token 名义上限 + 预留比例）
import com.knuddels.jtokkit.api.EncodingType;
// Spring AI 2.0.0
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;

public class EmbeddingBatchSamples {

    public BatchingStrategy batching() {
        // CL100K_BASE 为 GPT 系列编码；2048 为每批名义上限；0.1 为预留比例（上限的 10% 作缓冲）
        // ★ 实证修正：原写 1.0——预留比例合法区间是 [0,1)，传 1.0 构造期直接抛 IllegalArgumentException；
        //   实际每批预算 = 2048 × (1 − 0.1) ≈ 1847 Token（sources jar L106/L110 实证）
        // 另有五参构造器可指定 ContentFormatter 与 MetadataMode（控制参与计数的文本形态）
        return new TokenCountBatchingStrategy(EncodingType.CL100K_BASE, 2048, 0.1);
    }
}
```

批大小直接影响写入链路的吞吐与失败半径：批太大容易撞供应商单请求限制，批太小则 RPC 次数暴增。pgvector 侧还有一层独立的 JDBC 批大小（`MAX_DOCUMENT_BATCH_SIZE = 10_000`），两层批次是**相乘关系**，容量规划时别只看其一。

`MetadataMode.EMBED` 值得一提：切批计 Token 用的文本默认是 `getFormattedContent(MetadataMode.EMBED)`——元数据以「为嵌入优化」的格式参与计数。若你的元数据很大（全文摘要、标签串），计入批 Token 会显著降低每批有效正文占比，此时五参构造器换 `MetadataMode.NONE` 计数更精准。

### 2.6 企业级样例①：embedding 缓存降本

查询链路里每次 `similaritySearch` 都会调一次 `embed(query)`（pgvector 源码：`getQueryEmbedding` 内联调用）。高频重复问题是缓存的最佳目标——装饰 `EmbeddingModel`，对 `embed(String)` 加 LRU 缓存：

```java
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
// Spring AI 2.0.0
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/**
 * 带容量上限的 embedding 查询缓存（装饰 EmbeddingModel）。
 * 只缓存 embed(String) 单条查询——写入链路的批量嵌入是一次性成本，不缓存。
 * 生产环境可替换为 Caffeine/Redis 实现，接口不变。
 */
public class CachingEmbeddingModel implements EmbeddingModel {

    private static final int MAX_ENTRIES = 50_000;

    private final EmbeddingModel delegate;
    private final ConcurrentHashMap<String, float[]> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public CachingEmbeddingModel(EmbeddingModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public float[] embed(String text) {
        float[] hit = cache.get(text);
        if (hit != null) {
            return hit;
        }
        // 同文本并发未命中时只放一个请求出去（防缓存击穿）
        ReentrantLock lock = locks.computeIfAbsent(text, k -> new ReentrantLock());
        lock.lock();
        try {
            float[] cached = cache.get(text);
            if (cached != null) {
                return cached;
            }
            float[] computed = delegate.embed(text);
            if (cache.size() >= MAX_ENTRIES) {
                cache.clear();   // 简单保护；Caffeine 实现请换 LRU 淘汰
            }
            cache.put(text, computed);
            return computed;
        }
        finally {
            lock.unlock();
            locks.remove(text);
        }
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        // 批量请求不缓存（一次性写入成本），直接透传
        return delegate.call(request);
    }

    @Override
    public float[] embed(org.springframework.ai.document.Document document) {
        return delegate.embed(document);
    }

    public int cacheSize() {
        return cache.size();
    }
}
```

**预期现象**：同一问题第一次检索，缓存未命中——嵌入请求真实出网（计费）；第二次检索同一问题，`cacheSize()` 增长 1，供应商侧没有任何新的嵌入请求（日志/账单口径零增量）。这就是"高频重复问题是缓存的最佳目标"的可观察形态。

接线时的一个坑：装饰器 Bean 的构造参数**不能注入 `EmbeddingModel` 自己**——容器里唯一的候选就是待装配的装饰器，会自引用循环。正解是按具体供应商实现类型注入原始模型，包一层后用 `@Primary` 让检索服务拿到装饰后的实例。

生产版替换为 Redis 时只需改存储层（`ReactiveStringRedisTemplate` 存 Base64 编码的向量，读回 `toFloatArray`），装饰器结构不变；Redis 键建议 `emb:{modelName}:{dimensions}:{sha256(text)}`——把模型与维度编进键，换模型迁移时旧缓存自动失效，不会出现「新模型查到旧向量」的静默错乱。

装饰器实现接口后，`VectorStore` 内部持有的 `embeddingModel.embed(query)` 自动走缓存——**检索服务的改动量为零**。缓存收益随问题重复度上升：客服 FAQ、报表查询类场景命中率可观；长尾开放问答场景收益有限，别为缓存而缓存。

本节的天花板也要看清：单实例的 LRU/Redis 缓存挡住的只是"进程内重复"与"精确 key 重复"。当 Agent 服务水平扩容到多实例、缓存对象从 embedding 向量扩展到租户配置、工具 schema、会话态与 LLM 答案时，单层缓存就该升级为分层体系——L1 进程内 → L2 Redis → L3 语义缓存的分工、穿透/击穿/雪崩的 Agent 特化形态与跨层失效传播，见 [教程 15-架构师进阶/03-多级缓存架构]。

### 2.7 批量嵌入的顺序、索引与部分失败

`embed(List<String>)` 的返回顺序有一个容易忽略的契约细节（`EmbeddingModel` 源码实证）：它直接把 `EmbeddingResponse.getResults()` 按**响应顺序**映射成 `List<float[]>`，**不按 `getIndex()` 排序**；`embed(List<Document>, options, batchingStrategy)` 更是用 `response.getResults().get(i)` **按位置**取第 i 个结果并对齐第 i 个文档（源码 L112）。这在 OpenAI 系供应商上通常没问题（返回顺序 = 请求顺序），但自建模型、代理网关或兼容供应商不保证时，会出现"向量与文本错位"——检索看似正常，语义全是乱的，且没有任何异常。

```java
// Spring AI 2.0.0 —— 不信任返回顺序时，按 getIndex() 自己归位
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class OrderedEmbedding {

    public List<float[]> embedPreservingIndex(EmbeddingModel model, List<String> texts) {
        EmbeddingResponse response = model.call(new EmbeddingRequest(
                texts, EmbeddingOptions.builder().model("text-embedding-3-small").build()));

        List<float[]> ordered = new ArrayList<>(Collections.nCopies(texts.size(), null));
        for (Embedding e : response.getResults()) {
            Integer idx = e.getIndex();
            if (idx == null || idx < 0 || idx >= texts.size() || ordered.get(idx) != null) {
                throw new IllegalStateException("嵌入响应 index 非法或重复: " + idx);
            }
            ordered.set(idx, e.getOutput());
        }
        if (ordered.contains(null)) {
            throw new IllegalStateException("嵌入响应缺少部分 index，计数=" + response.getResults().size());
        }
        return ordered;
    }
}
```

三个相关边界：

- **没有逐条错误通道**：`EmbeddingResponse` 只有成功结果列表，没有"第 3 条失败"的字段；供应商通常整批失败，重试就是整批重发。嵌入是纯函数（同输入同输出），整批重试安全，但计费会重复——所以失败率要监控（§8）。
- **`BatchingStrategy` 只管 token 预算，不管限流**：`TokenCountBatchingStrategy` 按 token 切批，不会因为供应商 429 自动降速；批量导入的并发/节奏控制要在调用侧做（§6.4 的批间 pacing、§14 篇的 `concatMap` + 退避）。
- **不要对 `getIndex()` 做假设**：规范上它标识"该向量对应输入列表的下标"，但类型是 `Integer`，框架没有对空值/重复做防御（源码无校验）；自研供应商适配层时这是必须自测的一项。


## 3. Document 与切分

### 3.1 Document：不只是文本

`Document` 是检索层的通用载体，五个构造器加 `builder()`。两个容易忽略的能力：**`getScore()`**（相似度得分，检索结果里由 store 填充）与 **`mutate()`**（派生修改，切分器的实现基础）。ID 默认由 `RandomIdGenerator` 生成（源码实证）——**幂等导入必须用业务 ID 覆盖**，否则重跑一遍导入库就翻倍。

```java
import java.util.Map;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;

public class DocumentFactory {

    public Document build(String orderId, String title, String body) {
        return Document.builder()
                .id("order-" + orderId)          // 业务 ID：保证导入幂等（覆盖而非追加）
                .text(title + "\n" + body)
                .metadata(Map.of(
                        "tenantId", "t-1001",
                        "docType", "order",
                        "orderId", orderId,
                        "createdAt", System.currentTimeMillis()))
                .build();
    }
}
```

`Document` 还有 `Media` 形态的构造器（图文混合内容），对应多模态嵌入场景；`getFormattedContent(MetadataMode)` 控制参与嵌入的文本形态（`EMBED` 模式剔除对检索无意义的元数据段落，`ALL` 全量）——`TokenCountBatchingStrategy` 五参构造器正是用它控制计 Token 的内容。ID 层面，`IdGenerator` 接口有两个实现：`RandomIdGenerator`（默认，UUID）与 `JdkSha256HexIdGenerator`（内容哈希——**内容寻址**：同内容同 ID，天然去重，幂等导入的另一种解法）。

元数据键的设计在写入时就决定了查询期能过滤什么——**过滤键、租户键、排序键**是三类必设元数据，事后补要重建全库。

### 3.2 TokenTextSplitter：按 Token 预算切分

`TokenTextSplitter` 是内置的 Token 级切分器（`TextSplitter` 抽象类的实现，实现 `DocumentTransformer`）。它不依赖 Tika 文件读取器，对任何字符串（DB 记录、API 返回、日志）都能切：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

public class ChunkingService {

    public List<Document> chunk(List<Document> documents) {
        TokenTextSplitter splitter = TokenTextSplitter.builder()
                .withChunkSize(800)              // 每块目标 Token 数
                .withMinChunkSizeChars(350)      // 块内最小字符数（避免碎块）
                .withMinChunkLengthToEmbed(5)    // 低于该长度不入嵌入（噪音过滤）
                .withMaxNumChunks(10000)         // 单文档最大块数
                .withKeepSeparator(true)         // 保留分隔符
                .build();
        return splitter.apply(documents);        // DocumentTransformer 语义：List → List
    }
}
```

切分粒度是检索质量的第一杠杆：块太大则向量语义被稀释（检索「差不多都对」），块太小则上下文断裂。四个参数的真实分工容易记反（源码实证，完整拆解见 [教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor §10.3]）：`chunkSize` 决定窗口上限；`minChunkSizeChars` 是**按标点截断的前缀门槛**（不是"小于它就合并"——源码没有合并逻辑）；`minChunkLengthToEmbed` 过滤噪音（单位是字符）；`maxNumChunks` 只限制主循环次数，**不限制尾块大小**（超限后剩余 token 会作为一个大块追加）。中文语料还要显式 `withPunctuationMarks(List.of('。','！','？','；','\n'))`——默认标点集只有英文 `.`、`?`、`!` 与换行。调参从 `chunkSize=800` 起步（约 2-3 段落），按检索评测的召回率反馈微调。切分参数的调优方法论见 [教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值] 的检索环节指标。


## 4. VectorStore 抽象与 SearchRequest

### 4.1 接口全量

`VectorStore extends DocumentWriter, VectorStoreRetriever`，能力分三组外加一个逃生舱口（javap 实证）：

| 能力组 | 方法 | 治理语义 |
|--------|------|---------|
| **写入** | `add(List<Document>)`（另有 `accept`/`write` 同义 default） | 接收 Document 并负责嵌入 + 存储（§6.4 的契约说明） |
| **删除** | `delete(List<String>)` 按 ID / `delete(String)` 按过滤表达式字符串 / `delete(Filter.Expression)` 按过滤条件 | 按 ID 删精确、可批量，配业务 ID 幂等（接口 default 实证：`delete(String)` 的参数是**过滤表达式字符串**——内部解析后转调 `delete(Filter.Expression)`，**传文档 ID 进去不是删单条而是解析异常**，按 ID 删单条用 `delete(List.of(id))`）；**按条件删是数据合规场景（某租户要求删除其全部数据）的正确工具，但执行前务必先用同条件的 `similaritySearch` 预览命中集，确认无误再删——过滤删除没有「撤销」** |
| **检索** | `similaritySearch(SearchRequest)` / `similaritySearch(String)` 便捷 | 查询的全部自由度见 §4.2 |
| **逃生舱口** | `getNativeClient()` | 暴露底层客户端（pgvector 下是 `JdbcTemplate`），优先不用 |

### 4.2 SearchRequest：查询的全部自由度

`SearchRequest.builder()` 五个参数就是相似度检索的全部自由度，其中 `filterExpression` 支持 **`Filter.Expression` 对象**与 **String 文本表达式**两种写法（两个重载，§5 详解）：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

public class SearchService {

    private final VectorStore vectorStore;

    public SearchService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    public List<Document> search(String question) {
        // 文本表达式适合静态条件（来自配置/代码，不含用户输入）；
        // 含用户输入的过滤条件请用 Builder 写法（§5.4 注入风险说明）
        return vectorStore.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(5)                                   // 默认 4（DEFAULT_TOP_K）
                .similarityThreshold(0.75d)                // 相似度下限，低于则丢弃
                .filterExpression("docType == 'manual' OR docType == 'faq'")
                .build());
    }
}
```

`SearchRequest.Builder` 方法全量（javap 实证）——这张表回答"builder 一共能配什么、某个方法不调用时检索行为退化成什么样"：

| 方法 | 参数类型 | 不调用时的生效行为 | 说明 |
|------|---------|------------------|------|
| `query(String)` | `String` | 空查询 | 查询文本，嵌入后参与相似度计算 |
| `topK(int)` | `int` | `DEFAULT_TOP_K = 4` | 返回条数上限 |
| `similarityThreshold(double)` | `double` | `SIMILARITY_THRESHOLD_ACCEPT_ALL = 0.0`（全收） | 相似度下限，pgvector 内部换算为距离上限 |
| `similarityThresholdAll()` | — | — | 便捷方法（源码即 `similarityThreshold = 0.0`），显式表达"全收"语义，替代裸的 0.0 魔法数 |
| `filterExpression(Filter.Expression)` | `Filter.Expression` | 无过滤（全库检索） | 类型安全写法，Builder/程序化构造（§5.2） |
| `filterExpression(String)` | `String` | 同上 | 文本表达式，内部经 `FilterExpressionTextParser` 解析（§5.3）；只承载静态配置 |

另有静态方法 `SearchRequest.from(SearchRequest)`（实证），以既有请求为模板派生新 Builder。

两个默认值要记住：`DEFAULT_TOP_K = 4`（不设 topK 时只返回 4 条——很多「检索结果太少」的困惑源于此）与 `SIMILARITY_THRESHOLD_ACCEPT_ALL = 0.0`（不设阈值时全收，噪音会直接进上下文）。

### 4.3 相似度阈值调优：语义与换算

`similarityThreshold` 的语义在 pgvector 源码里有一行铁证：`double distance = 1 - request.getSimilarityThreshold();` ——**threshold 是相似度（越大越严），库内换算为距离上限**。默认值 `SIMILARITY_THRESHOLD_ACCEPT_ALL = 0.0`（全收）。调优经验表：

| 场景 | 建议 threshold | 理由 |
|------|---------------|------|
| RAG 上下文填充 | 0.70 – 0.80 | 宁可多喂几条让模型自己甄别，漏检比冗余贵 |
| 精确事实查询（订单状态） | 0.85 – 0.92 | 宁缺毋滥，低分直接走「未找到」分支 |
| 去重/近重复检测 | 0.95+ | 高相似才判定重复 |
| 探索式检索（调试期） | 0.0 + 小 topK | 先看原始距离分布再定阈值 |

阈值测量不需要完整评测体系，最小可操作版：对每个金标准问题，检索出 top-20 并记录正确文档的距离分位数，把 threshold 定在「90% 的问题能召回正确文档」的水平。pgvector 的 `embeddingDistance(String)` 方法（官方源码形态，未本地实证；返回全库距离列表）可以辅助观察距离分布的形状——双峰分布意味着数据里混着异质文档类型，先按 `docType` 拆库再调阈值。

不同距离类型下 threshold 的可读性不同：`COSINE_DISTANCE` 下 `similarity = 1 - distance` 语义最直观（1 为完全同向），推荐检索场景默认用它；`EUCLIDEAN_DISTANCE` 适合未归一化向量（Sentence-Transformers 系，源码注释明确警示）；`NEGATIVE_INNER_PRODUCT` 只对已归一化向量有几何意义（OpenAI 向量已归一化，性能最优）。

阈值不是拍出来的——用金标准问题集跑分布（同租户正确文档的距离分位数），取 P10 附近起步。这套量化方法在调优系列完整展开。

### 4.4 SimpleVectorStore：测试与本地原型

`SimpleVectorStore` 是内存实现，`builder(EmbeddingModel)` 创建，支持 `save(File)`/`load(File)` 持久化快照。单元测试与本地原型的好帮手，**不要进生产**（无过滤索引、全内存、单机）：

```java
import java.io.File;
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.embedding.EmbeddingModel;

public class LocalVectorStoreFactory {

    public SimpleVectorStore localStore(EmbeddingModel embeddingModel, File snapshot) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        if (snapshot.exists()) {
            store.load(snapshot);   // 启动时加载快照，省去重新嵌入
        }
        else {
            // 导入测试数据：最小两篇即可固化一批嵌入结果（首次要调嵌入 API，之后全走快照）
            store.add(List.of(
                    new Document("Spring AI 是用于 AI 工程的应用框架"),
                    new Document("pgvector 为 PostgreSQL 提供向量类型与相似度检索")));
            store.save(snapshot);   // 快照落盘：测试数据固化，CI 环境零嵌入成本
        }
        return store;
    }
}
```

`save/load` 把内存向量连元数据序列化为 JSON 快照——单测里固化一批嵌入结果，CI 每次跑都从快照加载，不调供应商 API。

**预期现象**：第一次运行 `snapshot.exists()` 为 false，走 else 分支嵌入两篇测试文档并生成快照文件；第二次运行直接 `load`，启动过程不再出现任何嵌入 API 调用——CI 每次跑都从快照加载，零嵌入成本。


## 5. 元数据过滤 DSL：两种写法

### 5.1 AST 层：Filter.Expression

过滤条件在 Spring AI 里是一棵**抽象语法树（AST，Abstract Syntax Tree——把"键等于值"这类条件拆成树形对象）**，由 `Filter` 的嵌套类型构成（javap 实证）：

| 类型 | 形态 | 角色 |
|------|------|------|
| `Filter.Expression` | record `(ExpressionType type, Operand left, Operand right)` | 树节点；一元运算（如 NOT）只用 left |
| `Operand` 实现一 | `Key(String)` | 条件左侧的元数据键 |
| `Operand` 实现二 | `Value(Object)` | 条件右侧的值 |
| `Filter.Group` | 分组节点 | 表达括号分组（Builder 的 `b.group(op)` 产生），用于覆盖默认优先级（NOT > AND > OR） |

以 `tenantId == 't-1' AND score >= 0.8` 为例，AST 形态是：

```text
Expression(
    AND,
    Expression(EQ,  Key(tenantId), Value(t-1)),
    Expression(GTE, Key(score),    Value(0.8)))
```

树形组合，天然支持任意深度嵌套。AST 层的价值在于「构造期校验 + 存储无关」——拼错的 key 名在 build 时就是 Java 对象错误而非线上解析故障。这套 AST 与具体向量库无关——各 store 用自己的 `FilterExpressionConverter` 把它翻译成原生语法（pgvector 是 JSON 路径条件，§6.6）。

AST 与文本两条通道的故障画像正好相反，这决定了 §5.4 的选型结论：

| 通道 | 错误暴露时机 | 故障画像 |
|------|-------------|---------|
| Builder → AST | 编译期 / build 时 | 发布前暴露 |
| 文本字符串 → 解析器 | 查询期解析失败 | 生产流量里暴露 |

### 5.2 写法一：FilterExpressionBuilder 链式构造

类型安全，适合**程序化拼装**（过滤条件来自代码逻辑而非用户输入）。两种写法最终殊途同归于 `Filter.Expression` AST，再由各 store 的 converter 翻译为原生语法：

先看两种入口写法——殊途同归到同一个 AST：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    B1["写法一：Builder 链式（类型安全，代码里用）<br/>FilterExpressionBuilder 的 b.eq / b.in / b.and"] --> B2["Filter.Expression AST<br/>(type, left, right)"]
    T1["写法二：文本表达式（配置友好）<br/>tenantId == 't-1' AND docType IN [...]"] -->|"FilterExpressionTextParser<br/>ANTLR 解析"| B2
```

两张入口在 B2 汇合：代码里写的走左路（编译期就校验），配置里存的走右路（查询期才解析）。

再看 AST 之后——按目标 Store 翻译成 native 条件：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    B2b["Filter.Expression AST"] --> C1{"目标 Store?"}
    C1 -->|"pgvector"| C2["PgVectorFilterExpressionConverter<br/>metadata->>'key' 条件"]
    C1 -->|"其他 store"| C3["各自 Converter<br/>（Redis/Milvus/...）"]
    C2 --> D1["WHERE ... AND 过滤条件<br/>ORDER BY distance LIMIT topK"]
    C3 --> D1
```

两张图合看：表达式怎么写是入口差异（Builder vs 字符串），翻译成什么 SQL 是 Converter 的责任——两层解耦，换 Store 只换 Converter。

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.vectorstore.filter.Filter.Expression;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

public class FilterDslBuilder {

    public Expression tenantAndTypeFilter(String tenantId, List<String> docTypes) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        return b.and(
                b.eq("tenantId", tenantId),
                b.in("docType", docTypes))
            .build();   // Op.build() 产出 Filter.Expression
    }

    public Expression recentHighValue(double minScore) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        return b.and(
                b.gte("score", minScore),
                b.or(
                        b.eq("status", "ACTIVE"),
                        b.isNull("status")))
            .build();
    }

    public Expression excludedCategory(String category) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        return b.not(b.eq("category", category)).build();
    }
}
```

可用的方法（javap 全量）：`eq/ne/gt/gte/lt/lte/in(List或可变参数)/nin/isNull/isNotNull/group/not/and/or`。**没有 `isLike`、没有 `between`**——模糊匹配与区间查询在 2.0.0 的 DSL 里不存在，区间只能拆成 `gte + lte` 的 AND 组合，前缀匹配只能业务层预处理元数据后用 `eq/in` 表达。

### 5.3 写法二：文本表达式字符串

`FilterExpressionTextParser`（ANTLR 实现）解析 SQL WHERE 风格的字符串，`SearchRequest.builder().filterExpression(String)` 内部走的就是它：

```java
// Spring AI 2.0.0 —— 文本 DSL：SQL WHERE 子集
// 支持运算符（FilterExpressionTextParser 词法源码实证）：
//   ==  !=  <  <=  >  >=  IN  NOT IN  AND  OR  NOT  IS NULL  IS NOT NULL
// ★ 边界修正：NE 只认 !=，不支持 <>（jshell 实测 parse("year <> 2020") 直接解析失败——
//   与 SQL 习惯不同，照搬 WHERE 语法会查询期报错）；词法器另支持数值 +/- 算术记号
// 优先级：NOT > AND > OR；括号显式分组
public class TextFilterDslSamples {

    public void samples() {
        String expr1 = "tenantId == 't-1001' AND docType IN ['order', 'invoice']";
        String expr2 = "(score >= 0.8 OR status == 'ACTIVE') AND NOT (category == 'internal')";
        String expr3 = "createdAt >= 1700000000000 AND status IS NOT NULL";
    }
}
```

### 5.4 两种写法的选型

两种写法产出同一套 AST，选型的分水岭是「值从哪来」：

| 维度 | Builder 链式 | 文本字符串 |
|------|-------------|-----------|
| 类型安全 | 编译期（值装箱在方法签名里） | 运行期解析失败才暴露 |
| 动态性 | 程序化拼装（if/else 组合分支） | 配置化下发（配置中心/规则引擎存字符串） |
| 注入风险 | 无（值不进字符串拼接） | **有**——用户输入直接拼字符串就是注入口 |
| 适用 | 过滤逻辑在代码里 | 过滤规则在配置里 |

**多租户的租户键必须走 Builder（或参数化拼装）**——租户 ID 来自请求头，拼进文本表达式等于把越权风险写进代码。下面样例演示正确姿势。

工程上常见的中间形态是「规则引擎下发过滤规则」：规则存储为受限的表达式片段（值从受控枚举取），下发后先过白名单校验（key 必须在元数据注册表内、运算符必须在 DSL 支持列表内）再交给解析器——字符串通道的安全成本不低，能用 Builder 组合就不要上字符串通道。

### 5.5 企业级样例②：多租户 metadata 过滤检索

业务背景：SaaS 检索服务，同一套 pgvector 库承载所有租户的数据（`tenantId` 元数据隔离），检索接口的租户身份来自请求头。原则：**租户条件由服务端强制注入，业务过滤条件才由调用方提供**——两层条件 AND 组合，租户键不可被覆盖：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter.Expression;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

@Service
public class TenantScopedSearchService {

    private final VectorStore vectorStore;

    public TenantScopedSearchService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    /**
     * 租户隔离检索：租户条件服务端强制注入（Builder 构造，不拼字符串），
     * docTypes 等业务过滤可与租户条件安全组合。
     */
    public List<Document> search(String tenantId, String question, List<String> docTypes) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        Expression tenantIsolation = b.eq("tenantId", tenantId).build();
        Expression combined = (docTypes == null || docTypes.isEmpty())
                ? tenantIsolation
                : b.and(tenantIsolation, b.in("docType", docTypes)).build();

        return vectorStore.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(5)
                .similarityThreshold(0.75d)
                .filterExpression(combined)
                .build());
    }
}
```

**预期现象**：同一个问题，租户 t-1001 的请求只回 `tenantId=t-1001` 的文档；把租户身份换成 t-2002，命中集完全切换——租户条件是服务端注入的，调用方传什么都不影响隔离边界。（基线工程的 `SimpleVectorStore` 上同样能观察到：它的过滤是内存谓词求值，语义与 pgvector 一致。）

这套「服务端强制租户条件」与 §6 的 pgvector JSON 路径过滤配合，实现库级租户隔离。更完整的多租户治理（配额、数据隔离分层）见 [教程 11-企业级架构主干/07-多租户隔离与资源治理]。

攻击面再明确一次：假设检索服务把调用方传入的 `docType` 直接拼进文本表达式——

```java
// 危险示范（不要这样写）：docType 来自请求参数——反例讲解片段，非可抄代码
String expr = "tenantId == '" + tenantId + "' AND docType == '" + docTypeFromRequest + "'";
// 攻击者传 docType = "x' OR tenantId == 't-other" 即可越权读他租户数据
```

字符串拼接的过滤表达式等价于十年前的 SQL 注入——`FilterExpressionTextParser` 是一个小型语言解析器，字符串里能表达的所有逻辑（OR 逃逸、注释截断）都会被解析执行。防御只有一条：**变量值一律走 Builder 的方法参数**（`b.eq("tenantId", tenantId)` 值是装箱对象，不进解析器），文本 DSL 只承载静态配置。


## 6. pgvector 企业落地

### 6.1 依赖与自动装配

pgvector 支持需添加依赖（pom 未声明，**需在 pom.xml 手工添加**）：

```xml
<!-- 需在 pom.xml 添加依赖：Spring AI pgvector 向量库 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-vector-store-pgvector</artifactId>
</dependency>
<!-- 版本由 spring-ai-bom 2.0.0 管理 -->
<!-- JDBC starter：提供 DataSource 自动装配（连接池）与 JdbcTemplate——pgvector store 的读写都走它 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<!-- PostgreSQL JDBC 驱动：版本显式声明（本地仓库实证 42.7.13 可用） -->
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <version>42.7.13</version>
    <scope>runtime</scope>
</dependency>
```

```yaml
# application.yml —— 配置键前缀 spring.ai.vectorstore.pgvector（官方 2.0.x 文档口径，构件未本地实证）
# 可用属性（官方文档全量）：dimensions / index-type / distance-type / schema-name / table-name /
#   id-type / schema-validation / initialize-schema / remove-existing-vector-store-table / max-document-batch-size
spring:
  ai:
    vectorstore:
      pgvector:
        dimensions: 1024                  # 向量维度（建表 vector(%d)）
        distance-type: COSINE_DISTANCE    # EUCLIDEAN_DISTANCE | NEGATIVE_INNER_PRODUCT | COSINE_DISTANCE
        index-type: HNSW                  # NONE | IVFFLAT | HNSW
        schema-name: public
        table-name: vector_store
        initialize-schema: true           # ★ 必须显式开：默认 false（官方明示 opt-in）——不开则 §6.2 的"启动建表"不会发生，首次检索报 relation does not exist；生产建议 false + Flyway/Liquibase 迁移建表
        schema-validation: false          # true 时启动校验表结构
        remove-existing-vector-store-table: false
        max-document-batch-size: 10000    # JDBC 批量上限
  datasource:
    url: jdbc:postgresql://${PG_HOST}:5432/${PG_DB}
    username: ${PG_USER}
    password: ${PG_PASSWORD}
```

自动装配条件（官方 2.0.x 文档与 GitHub v2.0.0 tag 源码形态，未本地实证）：`PgVectorStoreAutoConfiguration` 在检测到 `JdbcTemplate` + `EmbeddingModel` Bean 时生效，装配链自动应用上述配置属性；`BatchingStrategy` 缺省提供 `TokenCountBatchingStrategy`。

还有一个**多 store 共存**的细节：自动装配类带 `@ConditionalOnProperty(name = SpringAIVectorStoreTypes.TYPE, havingValue = "pgvector", matchIfMissing = true)`——classpath 上同时存在多个 store starter 时，`spring.ai.vectorstore.type=pgvector` 显式指定才生效（不配则缺省匹配）。让位的精确条件（官方 v2.0.0 源码形态）：自动装配的 `@Bean @ConditionalOnMissingBean` 是**裸注解、按方法返回类型 `PgVectorStore` 匹配**——只有你自己声明的 Bean 本身是 **PgVectorStore 类型**（§6.3 编程式装配正属此）时自动装配才让位，这也是 §6.3 能覆盖默认值的原因。

从篇首基线工程升级时，上面这条正是第一个坑——但**病与想的不一样**：你保留的 `SimpleVectorStore` Bean（非 PgVectorStore 类型）**不会**触发让位；真实后果是**启动报错**——Bean 名都叫 `vectorStore` 时抛 `BeanDefinitionOverrideException`（同名定义冲突），把自定义 Bean 改名后则容器里出现两个 `VectorStore`，§7 检索服务按类型注入时因候选歧义启动失败。所以升级动作不变：**摘除内存 Bean**（让自动装配接管 yaml 配置），或走 §6.3 编程式 PgVectorStore Bean 并删掉自动装配的前提——结论是"升级必须摘内存 Bean"，病理论据如上。

### 6.2 建表 DDL 与索引：源码级行为

`PgVectorStore` 实现 `InitializingBean`，`afterPropertiesSet` 阶段执行建表与索引（官方 v2.0.0 tag 源码形态，未本地实证）：

```sql
CREATE TABLE IF NOT EXISTS public.vector_store (
    id UUID PRIMARY KEY,
    content text,
    metadata json,
    embedding vector(1024)
);
CREATE INDEX IF NOT EXISTS spring_ai_vector_index
    ON public.vector_store USING HNSW (embedding vector_cosine_ops);
```

**预期现象**：应用启动完成后，pgvector 库里多出 `public.vector_store` 表与 `spring_ai_vector_index` 索引（`\d vector_store` 可见 `embedding vector(1024)` 列）；第二次启动表已存在，`IF NOT EXISTS` 让建表幂等跳过。

`vectorTableValidationsEnabled(true)`（配置键 `schema-validation: true`）是另一层保护：不建表，只在启动时**校验**既有表结构与预期一致（列名、维度、类型）——生产环境的推荐姿势：建表交给迁移脚本（Flyway/Liquibase），应用只校验不建（`initializeSchema(false)` + `vectorTableValidationsEnabled(true)`），把 DDL 变更纳入变更管理流程。

四列结构与 `Document` 的字段一一对应：`id` ← `getId()`（业务 ID 显式设置的重要性在这里落地——主键冲突即覆盖，天然幂等）、`content` ← `getText()`、`metadata json` ← `getMetadata()`（过滤条件的落点）、`embedding vector(%d)` ← 嵌入向量。检索结果由 `DocumentRowMapper`（内部类，官方源码形态，未本地实证）把行映射回 `Document` 并填充 `getScore()`。

三个结论（全部来自源码级行为）：

- **维度在建表时烧进列定义** `vector(%d)`，改维度等于重建表；
- **索引类型二选一**（`PgIndexType`：`NONE/IVFFLAT/HNSW`），**2.0.0 不暴露 HNSW 的 m/ef 与 IVFFLAT 的 lists 参数**（源码 SQL 只有 `USING %s (embedding %s)` 两占位符）——需要调索引参数就得用 `index-type: NONE` + 迁移脚本自建索引；
- **距离类型决定索引算子**（`COSINE_DISTANCE → vector_cosine_ops`，`EUCLIDEAN_DISTANCE → vector_l2_ops`，`NEGATIVE_INNER_PRODUCT → vector_ip_ops`，官方源码形态，未本地实证）。

### 6.3 Builder 编程式装配

绕过自动装配、全参数显式控制：

```java
// Spring AI 2.0.0
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import io.micrometer.observation.ObservationRegistry;

@Configuration
public class PgVectorStoreConfig {

    @Bean
    public VectorStore pgVectorStore(JdbcTemplate jdbcTemplate,
                                     EmbeddingModel embeddingModel,
                                     ObservationRegistry observationRegistry) {
        return PgVectorStore.builder(jdbcTemplate, embeddingModel)
                .observationRegistry(observationRegistry)
                .dimensions(1024)
                .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                .indexType(PgVectorStore.PgIndexType.HNSW)
                .schemaName("public")
                .vectorTableName("vector_store")
                .idType(PgVectorStore.PgIdType.UUID)
                .initializeSchema(true)
                .vectorTableValidationsEnabled(false)
                .maxDocumentBatchSize(10_000)
                .build();
    }
}
```

Builder 全方法（官方源码形态，未本地实证）：`schemaName/vectorTableName/idType/vectorTableValidationsEnabled/dimensions/distanceType/removeExistingVectorStoreTable/indexType/initializeSchema/maxDocumentBatchSize/build`，基类 `AbstractVectorStoreBuilder` 提供 `observationRegistry/customObservationConvention/batchingStrategy`。

`batchingStrategy(...)` 在此配置的是**写入链路的嵌入分批**（§2.5）——自动装配的默认 `TokenCountBatchingStrategy` 对大多数场景够用，中文语料建议显式换构造参数（中文 Token 密度与 CL100K 默认假设有偏差，实测校准）。

**预期现象**：此 Bean 生效时启动即建表（同 §6.2），且 yaml 里的 pgvector 配置段不再参与——编程式装配的每个值都以代码为准；这就是"自定义 Bean 存在时自动装配让位"的实际效果。

### 6.4 企业级样例③：批量导入性能

业务背景：知识库初始化要导入十万级业务记录（订单、工单、制度文档），每条记录已含业务主键与租户归属——这是检索系统上线前最重的离线作业，跑一次的成本（嵌入 API 费用 + 时间）决定了对幂等与断点续跑的要求。

大批量导入的三个杠杆：**切分后批量嵌入**（复用 `embed(List<Document>, options, batchingStrategy)` 的分批）、**业务 ID 幂等**、**大 JDBC 批**。注意 2.0.0 的 `add()` 内部按 `MAX_DOCUMENT_BATCH_SIZE` 上限分批执行 JDBC 复制：

```java
import java.util.List;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

@Service
public class BulkImportService {

    private final VectorStore vectorStore;
    private final TokenTextSplitter splitter;

    public BulkImportService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
        this.splitter = TokenTextSplitter.builder().withChunkSize(800).build();
    }

    /** 文档批量导入：切分 → 入库（store 内部完成分批嵌入与分批写库） */
    public int importDocuments(List<Document> documents) {
        List<Document> chunks = splitter.apply(documents);
        vectorStore.add(chunks);
        return chunks.size();
    }
}
```

**预期现象**：`importDocuments` 返回切分后的块数——十万级原始记录切分后通常是它的数倍；跑完后 `SELECT count(*) FROM vector_store;` 与该值对账，且配合业务 ID 幂等（§3.1），同一批数据重跑条数不翻倍。

> **不要在 `add()` 之前手动 `embed()`**：`VectorStore.add` 的契约是「接收 Document 并负责嵌入 + 存储」（`AbstractObservationVectorStore.add` 源码内部调用 `embeddingModel.embed(List<Document>, options, batchingStrategy)`）。手动先嵌入再 add，批次会被**重复嵌入**，成本直接翻倍。需要自定义嵌入参数（如降维）时，正解是装饰 `EmbeddingModel`（§2.6）改写默认行为，而不是在调用侧绕开 store 的管线。

大批量导入的失败恢复：批内任何一条失败会让整批回滚或中断，重跑的正确粒度是**批**而非全量——导入任务按批记录水位（已完成的 Document ID 区间），失败从水位续跑；配合业务 ID 幂等，重复执行天然安全。`MAX_DOCUMENT_BATCH_SIZE = 10_000` 是硬上限（官方源码形态常量，未本地实证），调大 `max-document-batch-size` 超过它会取两者较小值。

导入性能的观测抓手：`VectorStoreObservationContext` 的 `Operation` 枚举（`ADD/DELETE/QUERY`）会为每次操作产出 span，写入吞吐与失败率直接进指标。

### 6.5 企业级样例③续：维度不匹配的容错

维度问题的三种现场与对应容错（全部围绕「维度在建表时固化」这一事实）：

```java
// Spring AI 2.0.0
import org.springframework.ai.embedding.EmbeddingModel;

public class DimensionGuard {

    private final EmbeddingModel embeddingModel;
    private final int expectedDimensions;

    public DimensionGuard(EmbeddingModel embeddingModel, int expectedDimensions) {
        this.embeddingModel = embeddingModel;
        this.expectedDimensions = expectedDimensions;
    }

    /** 写入前守卫：维度不匹配直接失败（禁止脏向量入库） */
    public void checkBeforeEmbed(float[] vector) {
        if (vector.length != expectedDimensions) {
            throw new IllegalStateException(
                    "嵌入维度不匹配：期望 " + expectedDimensions + "，实际 " + vector.length
                            + "。请检查 EmbeddingOptions.dimensions 与建表 vector(%d) 是否一致。");
        }
    }

    /** 启动期自检：配置维度与模型真实维度比对（dimensions() 有预置表缓存，成本可控） */
    public void verifyOnStartup() {
        int actual = embeddingModel.dimensions();
        if (actual != expectedDimensions) {
            throw new IllegalStateException(
                    "向量库维度(" + expectedDimensions + ")与模型维度(" + actual
                            + ")不一致。换模型必须重建表并全量重嵌入——迁移前先跑双写灰度。");
        }
    }
}
```

换模型迁移的完整流程是四步双写灰度——**全量正本**（双集合装配、回填管线、验证闭环、回滚设计）见 [教程 05-SpringAI核心机制/14-嵌入模型升级与索引迁移 §3-§6]：

1. 新表（新维度）与旧表并存；
2. 写入链路双写（新旧模型各嵌一份）；
3. 查询逐步切流到新表（灰度租户先行）；
4. 观测指标稳定后下线旧表。

`remove-existing-vector-store-table: true` 在这套流程里只属于开发环境——生产用它等于抹掉全部向量资产。

三条纪律收口：

- **配置维度显式声明**（`spring.ai.vectorstore.pgvector.dimensions` 或 Builder `.dimensions(...)`），不要依赖探测（探测的 dummyContent 嵌入是一次隐性 API 计费）；
- **换模型 = 重建表**（`remove-existing-vector-store-table: true` 只该出现在开发环境，生产的正确姿势是新表双写灰度迁移）；
- **写入守卫前置**（`PgVectorStore.OPENAI_EMBEDDING_DIMENSION_SIZE = 1536` 只是默认值约定，换模型后它就是错的）。

### 6.6 FilterExpressionConverter：DSL 到原生 SQL 的翻译

`similaritySearch` 时 `Filter.Expression` 由 `PgVectorFilterExpressionConverter`（继承 `AbstractFilterExpressionConverter`）翻译成 pgvector 的 JSON 路径条件——pgvector 的 metadata 存为 `json` 列，翻译产物形如 `metadata->>'tenantId' == 't-1001'`。

需要自定义 key 映射（如把元数据键映射到独立列以吃索引）时，实现 `FilterExpressionConverter` 接口替换即可。什么时候值得做、代价是什么：

| 问题 | 答案 |
|------|------|
| 默认实现的性能特征 | `metadata->>'key'` 条件**不走 B-tree 索引**，大数据量下每行都要解析 JSON |
| 自定义的收益 | 把高频过滤键（tenantId、docType）提升为独立物理列并用 converter 改写条件，过滤代价从 O(n) 降为索引查找 |
| 代价 | 写入链路要多维护一列 |
| 时机 | 数据量上规模后的优化项，早期不做 |


### 6.7 过滤 + 近似索引的召回陷阱：为什么 topK=5 只回来 1 条

多租户过滤一上量，最容易遇到的怪现象是：**同样的查询，不加 filter 回来 5 条，加了 `tenantId == 't-1'` 只回来 1 条甚至 0 条，但库里明明有该租户的数据**。这不是 Spring AI 的 bug，是 pgvector HNSW/IVFFlat 这类近似索引的工作方式：

1. 索引扫描先按向量距离取出 `ef_search`（HNSW 默认 **40**；IVFFlat 对应 `ivfflat.probes`）个候选；
2. `WHERE metadata->>'tenantId' = ...` 的过滤在**候选之后**生效（post-filter）；
3. 若租户数据只占全库 2%，40 个候选里平均只剩 0.8 条——`LIMIT 5` 自然凑不满。

全库越杂、过滤越严，召回缺口越大；`similarityThreshold` 再一卡，直接空结果。三种治理手段按优先级：

| 手段 | 做法 | 适用/代价 |
|------|------|----------|
| **物理隔离/分区索引** | 每租户一个表或分区，或为高频过滤键建 partial index | 最彻底；租户数可控时首选，租户极多时表数量爆炸 |
| **提升过滤键的索引性** | `tenantId` 从 JSON metadata 提升为独立列并建 B-tree；配合 partial index | 过滤列有 B-tree 后，规划器可先缩小范围；要改写入链路与 converter（§6.6） |
| **迭代索引扫描（pgvector ≥ 0.8.0）** | `SET hnsw.iterative_scan = relaxed_order;` 让索引继续扫描直到凑够结果或达到 `hnsw.max_scan_tuples`（默认 20,000） | 改动最小；代价是空命中查询会扫到上限，延迟显著上升 |

迭代扫描的两种模式（[pgvector README](https://github.com/pgvector/pgvector#iterative-index-scans) 口径）：`strict_order` 保证距离严格有序、成本高；`relaxed_order` 允许轻微乱序换取更好召回与性能，适合 RAG topK 场景。Spring AI 2.0 **没有提供这些 GUC 的配置键**（`PgVectorStoreBuilder` 的配置面见本夹 14 篇 §3.1，无对应项）——要在数据源层设置，例如 Hikari 的 `connection-init-sql`（对连接池每条连接生效）：

```yaml
# application.yml —— 数据库侧参数，不是 Spring AI 配置键
spring:
  datasource:
    hikari:
      connection-init-sql: >-
        SET hnsw.iterative_scan = relaxed_order;
        SET hnsw.ef_search = 100;
```

> 若驱动不支持一次执行多条语句，拆成两条 `SET` 或改用连接初始化回调；这两条是数据库会话参数，不是 Spring AI 配置键。

上线前先量三件事：**过滤命中率**（该租户文档占全库比例）、**空检索率**（R2 指标）、**P99 延迟**。过滤命中率低于 5% 时，迭代扫描的空查询成本会很明显——此时优先做租户隔离或 partial index，而不是无限调大 `ef_search`。pgvector 版本用 `SELECT extversion FROM pg_extension WHERE extname = 'vector';` 确认，迭代扫描需要 ≥ 0.8.0。

> 这条与 §4.3 的 `similarityThreshold` 调优是一对：阈值决定"候选里留多少"，近似索引决定"候选池本身够不够大"。只调阈值不解决候选池被过滤掏空的问题——先看 `topK` 与实际返回条数的差值，差值大就是本节的问题。


## 7. 企业级样例④：检索服务完整 Controller（WebFlux）

把前面所有组件串成一条在线服务：租户头 → 强制租户过滤 → 相似度检索 → 组装上下文 → ChatClient 生成回答。全程 Mono 非阻塞，阻塞调用包进 `Mono.fromSupplier`：

```mermaid
sequenceDiagram
    participant U as 前端
    participant C as RetrievalChatController
    participant E as EmbeddingModel(缓存装饰)
    participant V as VectorStore(pgvector)
    participant L as ChatClient

    U->>C: GET /ask(X-Tenant-Id, question)
    C->>C: 组装 SearchRequest + 租户 Filter AST
    C->>E: embed(question)
    alt 缓存命中
        E-->>C: 缓存向量(零成本)
    else 未命中
        E->>E: 调供应商嵌入 API(计费)
        E-->>C: 向量 + 写入缓存
    end
    C->>V: similaritySearch(SearchRequest)
    V->>V: Filter 转 JSON 路径条件<br/>distance = 1 - threshold
    V-->>C: List<Document>(含 getScore)
    alt 命中为空
        C-->>U: 「未找到相关内容」兜底话术
    else 有命中
        C->>L: context + question
        L-->>C: 回答
        C-->>U: 回答(Mono 包装)
    end
```

这张图讲的是一次 `/ask` 的完整分工：缓存装饰器（§2.6）挡住重复嵌入，租户过滤（§5.5）在 store 层收窄候选，pgvector 内部把阈值换算成距离上限（§4.3），命中为空走兜底话术而不是硬答——前面每个样例都在这条线上有位置。

```java
import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter.Expression;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
public class RetrievalChatController {

    private static final int TOP_K = 5;
    private static final double THRESHOLD = 0.75d;

    private final VectorStore vectorStore;
    private final ChatClient chatClient;

    public RetrievalChatController(VectorStore vectorStore, ChatClient.Builder chatClientBuilder) {
        this.vectorStore = vectorStore;
        this.chatClient = chatClientBuilder.build();
    }

    @GetMapping("/ask")
    public Mono<String> ask(@RequestHeader("X-Tenant-Id") String tenantId,
                            @RequestParam String question) {
        return Mono.fromSupplier(() -> {
            // ① 检索：租户条件强制注入（Builder 构造，禁拼字符串）
            FilterExpressionBuilder b = new FilterExpressionBuilder();
            Expression tenantFilter = b.eq("tenantId", tenantId).build();
            List<Document> hits = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question)
                    .topK(TOP_K)
                    .similarityThreshold(THRESHOLD)
                    .filterExpression(tenantFilter)
                    .build());

            // ② 组装上下文：得分低于阈值的已在 store 层过滤，这里拼接引用
            StringBuilder context = new StringBuilder();
            for (int i = 0; i < hits.size(); i++) {
                Document doc = hits.get(i);
                context.append("[片段").append(i + 1)
                        .append(" 相似度=").append(doc.getScore())
                        .append("]\n").append(doc.getText()).append("\n\n");
            }
            if (context.isEmpty()) {
                return "知识库中未找到相关内容，请换个问法或联系管理员。";
            }

            // ③ 生成：上下文 + 问题喂给模型
            return chatClient.prompt()
                    .system("仅根据提供的知识库片段回答；片段中没有的信息明确说不知道。")
                    .user(context + "\n问题：" + question)
                    .call()
                    .content();
        // ★ subscribeOn 不可省：fromSupplier 只是把阻塞挪到订阅时刻，不换线程——
        //   缺了它，检索与 LLM 调用照旧跑在订阅方的 EventLoop 上（Reactor 语义）
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

**✅ 立即验证**（基线工程启动后；`SimpleVectorStore` 上同样能跑——过滤与阈值都是 `VectorStore` 接口语义）：

```bash
curl -s "http://localhost:8080/ask?question=如何配置pgvector索引" -H "X-Tenant-Id: t-1001"
```

命中知识库时，返回的是拼接上下文喂给模型后的回答文本（内容随语料与模型而异）；库里没有相关知识时，返回兜底话术原文：

```text
"知识库中未找到相关内容，请换个问法或联系管理员。"
```

一行失败排查：返回 404 先查路径与端口；启动后 curl 报缺 `X-Tenant-Id` 是 `@RequestHeader` 的必填校验——命令忘带请求头了。

上下文拼接的格式本身也是检索质量变量：片段编号 + 相似度分数让模型能区分强证据与弱证据；片段之间双换行分隔减少跨片段语义粘连。如果片段来自不同文档，把 `docType` 或文档标题一并拼进上下文，模型的引用准确率会明显提升（模型需要「这段话从哪来」来组织回答）。

四个工程要点：

- **`doc.getScore()` 把相似度透传给调用方/前端**（低置信回答可触发降级话术）；
- **空结果有显式分支**（「未找到」是合法输出，硬编一个「我不知道」不如业务侧定义兜底）；
- **`Mono.fromSupplier` + `subscribeOn(boundedElastic)` 才是阻塞包装的完整形态**——`similaritySearch` 与 `call()` 都是同步方法，直接放在 WebFlux 端点里会占死 EventLoop；只写 `fromSupplier` 不换线程（阻塞挪到订阅时刻、订阅方是 EventLoop），链尾必须补 `subscribeOn(Schedulers.boundedElastic())`；
- **接入层限流与超时**要在 Mono 链外做（网关层统一），检索 + 生成两段都可能慢，端到端超时预算要按「嵌入 + 检索 + 生成」三段之和规划。

更复杂的编排（检索 + 重排 + 多路召回合并）在 `Mono.fromSupplier` 里会越写越长——把同步检索逻辑抽成独立 `@Service` 方法、Controller 只做响应式包装，是保持 WebFlux 层整洁的分界线；需要真正的非阻塞检索时，自研 store 实现 `ReactiveVectorStore` 语义（2.0.0 内置 store 均为同步 `JdbcTemplate` 风格，异步化需自建 `R2dbcTemplate` 版本并标注概念代码范围）。

响应式错误处理的完整模式见 [教程 15-架构师进阶/16-响应式错误处理]。


## 8. 观测简表

Embedding 与 VectorStore 都有原生观测：`EmbeddingModelObservationContext`（嵌入调用 span，含模型与用量）与 `VectorStoreObservationContext`（`databaseSystem/collectionName/dimensions/similarityMetric/queryRequest/queryResponse`，操作枚举 `ADD/DELETE/QUERY`）。检索延迟的 P99 拆解（嵌入耗时 vs 库内检索耗时）就靠这两段 span 相减——优化前先看占比：嵌入占比高先上缓存（§2.6），库内占比高再看索引与过滤条件。

落到指标定义上：查询链路关注三个数——**嵌入延迟**（`EmbeddingModel` span 时长）、**库内检索延迟**（`VectorStore` span 的 QUERY 操作时长）、**命中数**（`queryResponse` 文档数，持续走低说明语料过期或阈值过严）；写入链路关注**批次失败率**与**批大小分布**。这三个数进监控大盘后，检索质量的劣化会在用户投诉前暴露。`VectorStoreObservationContext` 的 `queryRequest/queryResponse` 字段还会把 SearchRequest 参数与返回文档数记进 span 属性，为「阈值/topK 调优回归」提供数据底座。观测体系用法见 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]。

## 9. 反模式清单

以下条目全部来自实证过的 API 行为或源码级语义，不是泛泛的最佳实践——每条的正解都在前文有对应章节。

| 反模式 | 症状 | 正解 |
|--------|------|------|
| 文档 ID 用随机默认 | 重复导入库翻倍 | 业务 ID 显式设置（`Document.builder().id(...)`） |
| 阈值凭感觉定 | 检索结果「时好时坏」 | 金标准问题集跑距离分布，按分位数定（§4.3） |
| 租户条件拼进文本 DSL | 提示注入/参数注入可越权 | Builder 构造 + 服务端强制注入（§5.5） |
| 依赖 dimensions() 探测建表 | 首次启动隐性计费 + 探测维度与配置漂移 | 配置显式声明维度（§6.5） |
| 换嵌入模型直接改配置 | 新向量与旧向量同库，检索结果错乱 | 新表双写灰度迁移，禁止原地换 |
| `add` 前手动 embed | 双重嵌入成本翻倍 | 交给 `VectorStore.add`（§6.4 注） |
| WebFlux 端点直调同步检索 | EventLoop 被占死 | `Mono.fromSupplier` 包装（§7） |
| 过滤键没进元数据设计 | 事后想按新维度过滤，只能全库重建 | 过滤/租户/排序三类键写入时定齐（§3.1） |
| threshold 设 0 上了生产 | 召回噪音淹没回答，Token 成本失控 | 分场景阈值表 + 金标准分布测量（§4.3） |


## 10. 企业级应用场景

> **本节做什么**：前文回答了"EmbeddingModel 与 VectorStore 怎么用"（四种调用形态 → 文档切分 → 内存库与阈值 → 过滤 DSL → pgvector 落地 → 检索服务）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§10.1 是看图题（每个行业的现场长什么样），§10.2 是照抄题（三个场景各配一个自包含小工程：两个**确定性观测**——输出逐字可预期，一个**端到端真实嵌入**——结构确定、数值以实际返回为准）。与本篇 §11「适用场景与不适用场景」分工：那边是选型判断题，这边是行业现场题。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 电商·商品语义搜索 | 用户搜"夏天穿的轻薄外套"，没有品牌没有货号 | 关键词检索匹配不到"轻薄""凉快"这类口语词，词面命中为零 | 查询嵌入 + `similaritySearch`（§2.1 形态一/§4.2）：query 与商品标题同空间比对，口语描述也能命中 |
| 智能客服·相似工单推荐 | 新工单进来，系统给客服推"历史最像的 5 张工单及其解法" | 工单文本千奇百怪，关键词规则库维护不过来；重复工单没人发现，同一问题反复人肉处理 | topK 检索 + 阈值分档（§4.2/§4.3）：高分作参考，0.95+ 档还能顺手识别重复工单 |
| 内容平台·文章查重与推荐 | 创作者发文，平台既要拦"洗稿"又要配"相关阅读" | 逐字查重拦不住改写洗稿；标签推荐对冷门标签失灵 | 高阈值相似度（§4.3 的 0.95+ 档）做近重复识别；正文向量相似做相关推荐 |
| 招聘·简历与职位双向匹配 | 候选人找"最匹配的职位"，HR 找"最匹配的简历" | 简历写"大促稳定性保障"，JD 写"高可用架构"——词面不同语义相同 | 双侧嵌入 + 相似度排序（§4.2）：语义空间里两个说法距离很近 |
| 法务·相似案例检索 | 律师输入案情描述，要找相似历史判例与裁判要旨 | 法律文书术语密度高、案情表述各异，关键词检索漏检率高 | 文书切分（§3.2）+ 元数据过滤检索（§5）：按案由/审级元数据过滤后再比语义 |
| 运维·相似告警聚合 | 一夜涌入上千条告警，值班员要的是"哪几类根因"而不是刷屏 | 告警文本模板多变（IP、时间戳、序号都不同），规则聚合的规则库爆炸 | 告警文本嵌入 + 高分归并（§4.3）：相似告警合并成一个事件 |
| 企业知识库·多租户问答 | SaaS 知识产品，几百企业租户共用一套向量库 | A 租户的内部制度出现在 B 租户的答案里就是泄露事故 | 租户过滤服务端强制注入（§5.5）：Builder 构造、调用方覆盖不了 |
| 金融·制度文档检索 | 合规岗按问题检索内部制度与条文生成答复，全程留痕 | 制度多版本并存，答错旧版本是合规事故 | 过滤/排序键写入时定齐（§3.1）：version/effectiveDate 进元数据再过滤 |
| 制造售后·设备手册问答 | 售后工程师现场用自然语言查故障代码含义与操作步骤 | 手册几百页，故障代码表和操作步骤分在不同章节 | 切分入库（§3.1/§3.2）+ 检索服务（§7）：一次提问带回带分数的原文片段 |
| 数据工程·知识库增量导入 | 知识库每日增量导入，调度重跑不能让库里翻倍 | 文档 ID 用随机默认时重跑即翻倍，检索出重复结果 | 业务 ID 幂等导入（§3.1/§6.4）：同 ID 覆盖写入 |
| 成本治理·换嵌入模型迁移 | 首期用 1536 维海外模型，二期切 768 维国产模型省成本 | 新旧向量同库就是语义错乱，检索"看着正常全是随机" | 维度守卫 + 双写灰度（§6.5）：新表并存、逐步切流 |
| 合规删除·租户数据清理 | 租户合同终止，要求删除其全部向量数据 | 向量库删除没有"回收站"，删错不可逆 | `delete(Filter.Expression)` 按条件删 + 同条件预览确认（§4.1） |

> 共同判据一眼看穿：上表能落地的行，全部出现"**语义相近的文本要在向量空间里被找出来，而'找谁不找谁、留谁不留谁'由元数据过滤与阈值说了算**"。反例是精确查找（按订单号查订单、按金额对账）——那是关系数据库的本职，向量检索帮不上忙（§11 的不适用场景）。

### 10.2 重点场景 × 基础 demo：照抄就能跑

三个最高频的落地形态——**租户过滤检索观测、相似度阈值沙盘、端到端语义搜索**（分别对应本篇 §5 的 DSL 与注入防御、§4.3 的阈值语义、§7 的检索服务）。前两个是**确定性观测**：固定文档集 + 固定向量，命中哪些文档、每个分数是多少，全部逐字可预期、手算可复核；第三个真调嵌入端点，字段结构与排序判据确定、score 与内容以实际返回为准。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test53`、启动类 `ApplicationTest53`、路由前缀 `/test53/**`、profile 名与配置文件名 `application-test53.yaml` 逐字一致；工程号本身可以换（本篇 = **test53**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。yaml 保留 OpenAI **embedding** 自动配置（场景三要真调嵌入端点——本机 LM Studio，前置条件写在 yaml 注释里）；场景一/二用固定向量模型，**不调任何嵌入 API**，端点不通也能启动验证。

demo 骨架目录树（三个场景共用这一个工程，骨架在下面"三件套"建好）：

```text
src/main/java/test/test53/
├── ApplicationTest53.java                # 启动类：挂 profile test53（下面给出全文）
├── embedding/
│   └── FixedVectorEmbeddingModel.java    # 场景一：固定向量嵌入模型——实现 EmbeddingModel 两个 abstract（场景一给出全文）
├── config/
│   └── RetrievalDemoConfig.java          # 场景三：SimpleVectorStore Bean + 启动导入知识库（场景三给出全文）
└── controller/
    ├── TenantFilterSearchController.java # 场景一：AST 对照 / 租户过滤检索 / 泄漏对照三个端点（场景一给出全文）
    ├── ThresholdMathController.java      # 场景二：阈值沙盘（零 API 零存储，场景二给出全文）
    └── SemanticSearchController.java     # 场景三：端到端语义搜索（真实嵌入，场景三给出全文）
src/main/resources/
└── application-test53.yaml               # profile 配置（下面给出全文）
```

**骨架三件套（先建好，三个场景直接加类）**——启动类全文：

```java
// test/test53/ApplicationTest53.java —— 启动类：profile 与配置文件名逐字自洽
package test.test53;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 13 篇·企业级场景基础 demo
 * 场景一 租户过滤检索观测 / 场景二 相似度阈值沙盘 / 场景三 端到端语义搜索
 */
@SpringBootApplication
public class ApplicationTest53 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest53.class);
        application.setAdditionalProfiles("test53");   // 挂上 application-test53.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test53.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不来；**`OpenAiEmbeddingAutoConfiguration` 不排除**——场景三要用真实 EmbeddingModel）：

```yaml
# application-test53.yaml —— 教程 05 夹 13 篇·企业级场景 demo（test53）
server:
  port: 8081                              # 同一台机器同时只跑一个 demo 工程
spring:
  ai:
    openai:
      # ---- 嵌入通道：本机 LM Studio（只有场景三真调嵌入 API；场景一/二端点不通也能启动）----
      # 前置条件：LM Studio 运行中且已加载嵌入模型 nomic-embed-text-v1.5（768 维）
      embedding:
        base-url: http://localhost:1234/v1   # 带 /v1；SDK 会在后面拼 embeddings
        api-key: ""                          # 显式空值 = no-auth；LM Studio 启用了 API Key 就填那个 key
        dimensions: 768                      # 与模型实际维度一致（nomic-embed-text-v1.5 = 768 维）
        model: text-embedding-nomic-embed-text-v1.5   # 平铺键（实证活键）；embedding.options.model 是 deprecated 兼容层
        timeout: 60s
  autoconfigure:
    exclude:
      # ---- 数据与存储：向量库用内存版 SimpleVectorStore，不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补——租户请求头不能当鉴权用，见 §5.5）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 embedding 能力：本 demo 只用嵌入模型（embedding 的自动配置保留）----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- MCP：本 demo 不接 MCP 工具 ----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
```

**场景一：多租户知识库的过滤检索观测——过滤决定"谁进候选池"，逐字可预期**

- **业务现场**：SaaS 知识产品几百企业租户共用一套向量库，检索接口的租户身份来自请求头；A 租户问"索引怎么配"，候选池里绝不能出现 B 租户的文档。
- **痛点**：§5.5 讲过的注入面——把租户 ID 拼进文本 DSL 就是越权入口；更麻烦的是"到底隔离住了没有"在真实环境要靠线上数据才看得出来，开发期是盲区。
- **落点**：§5.2/§5.4 的 Filter DSL 两种写法 + §5.5 服务端强制注入——在**固定文档集 + 固定向量**上观测，谁命中、按什么顺序排逐字可预期，隔离效果当场看见。
- **设计要点**：向量来自 `FixedVectorEmbeddingModel` 查表——实现 EmbeddingModel 的两个 abstract 方法即可全形态生效（§2.2 接口分层的落地演练）；查询向量与 kb-1001-01 完全同向，"第一名是谁"是设计出来的，四个分值 1.0/0.6/0.3846/0.0 全是 3-4-5、5-12-13 勾股数的商，手算可复核；阈值 0.0 全收（§4.2 默认值语义），让**过滤成为唯一的筛子**。

固定向量模型全文（新文件，照抄即用）：

```java
// test/test53/embedding/FixedVectorEmbeddingModel.java —— 场景一专用：固定向量嵌入模型（不调任何 API）
package test.test53.embedding;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/**
 * 固定向量嵌入模型：把"文本 → 向量"变成查表，让相似度数值成为手算可复核的确定值。
 *
 * 为什么只需要两个方法：EmbeddingModel 的方法面里只有 call(EmbeddingRequest) 与
 * embed(Document) 是 abstract（§2.2 接口分层），其余全是接口 default 组合——
 * 实现这两个原语，embed(String) 等形态自动可用，SimpleVectorStore 直接吃它。
 */
public class FixedVectorEmbeddingModel implements EmbeddingModel {

    // 固定映射表：键 = 全文原文，值 = 预先设计好的三维向量（演示语料的语义方向是"手选"的）
    private final Map<String, float[]> vectorsByText;

    // 表外文本的兜底向量：非零三维，保证兜底命中的相似度仍是有意义的数（零向量除模长得 NaN）
    private static final float[] FALLBACK = {1.0f, 1.0f, 1.0f};

    public FixedVectorEmbeddingModel(Map<String, float[]> vectorsByText) {
        // 防御性拷贝：构造后表结构不可变，多请求并发读表才安全
        this.vectorsByText = Map.copyOf(vectorsByText);
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<Embedding> results = new ArrayList<>();
        List<String> texts = request.getInstructions();
        for (int i = 0; i < texts.size(); i++) {
            // 原语一：按输入下标 i 产出一个 Embedding（向量 + 索引）——顺序与输入严格对齐（§2.7 契约）
            results.add(new Embedding(vectorFor(texts.get(i)), i));
        }
        return new EmbeddingResponse(results);
    }

    @Override
    public float[] embed(Document document) {
        // 原语二：文档内容提取——SimpleVectorStore.add() 的写入链路走的就是这里
        return vectorFor(document.getText());
    }

    private float[] vectorFor(String text) {
        return vectorsByText.getOrDefault(text, FALLBACK);
    }
}
```

场景一 controller 全文（新文件，照抄即用；三个端点各观测一件事）：

```java
// test/test53/controller/TenantFilterSearchController.java —— 场景一：租户过滤检索观测（确定性，零 API）
package test.test53.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.filter.Filter.Expression;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.FilterExpressionTextParser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test53.embedding.FixedVectorEmbeddingModel;

/**
 * 场景一：多租户知识库的过滤检索观测（对照本篇 §5.4 选型 / §5.5 服务端强制注入）
 * 固定文档集 + 固定向量：谁命中、按什么顺序排，全部逐字可预期——
 * 唯一的变量是"租户过滤有还是没有"，这正是元数据隔离被看见的方式。
 */
@RestController
@RequestMapping("/test53/filter")
public class TenantFilterSearchController {

    // 查询文本与其向量 [1,0,0]：与 kb-1001-01 完全同向——"第一名是谁"是提前设计好的
    private static final String QUERY = "索引配置怎么弄";

    // 演示租户常量：AST 对照端点的文本 DSL 必须是静态字面量，不含任何请求输入（§5.4 注入防线）
    private static final String DEMO_TENANT = "t-1001";

    private final SimpleVectorStore store;

    // 响应载荷 record：Jackson 自动序列化成 JSON——代码里不手写 JSON 字符串
    public record ScoredHit(int rank, double score, String id, String tenantId, String docType, String text) {}

    public record AstComparison(String builderAst, String textDslAst, boolean identical) {}

    public record FilterSearchOutcome(String tenantId, String appliedFilterAst, List<ScoredHit> hits) {}

    public record LeakOutcome(String warning, List<ScoredHit> hits) {}

    public TenantFilterSearchController() {
        // 内存库 + 固定模型：builder(EmbeddingModel)（§4.4），写入与查询都经它"嵌入"
        this.store = SimpleVectorStore.builder(new FixedVectorEmbeddingModel(corpusVectors())).build();
        // 固定语料：2 租户 × 2 文档类型；业务 ID 显式设置（§3.1 的幂等纪律在 demo 同样成立）
        List<Document> corpus = List.of(
                doc("kb-1001-01", "pgvector 索引配置手册：HNSW 与 IVFFlat 的选型与建索引语句", "t-1001", "manual"),
                doc("kb-1001-02", "常见问题：索引建好了检索还是慢，先查 ef_search 与租户过滤命中率", "t-1001", "faq"),
                doc("kb-2002-01", "租户 t-2002 专属手册：数据批量导入与断点续跑流程", "t-2002", "manual"),
                doc("kb-2002-02", "租户 t-2002 专属 FAQ：如何申请扩容配额与提升限流阈值", "t-2002", "faq"));
        this.store.add(corpus);   // add 内部完成"嵌入"与入库（§6.4 的契约，这里是查表）
    }

    // 一篇语料文档：正文、业务 ID 与两个过滤键（tenantId/docType——§3.1 的"过滤键写入时定齐"）
    private static Document doc(String id, String text, String tenantId, String docType) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("tenantId", tenantId);
        metadata.put("docType", docType);
        return Document.builder().id(id).text(text).metadata(metadata).build();
    }

    // 固定向量表：每个正文对应一个手选三维向量，查询向量与 kb-1001-01 同向
    private static Map<String, float[]> corpusVectors() {
        return Map.of(
                "pgvector 索引配置手册：HNSW 与 IVFFlat 的选型与建索引语句", new float[]{1.0f, 0.0f, 0.0f},
                "常见问题：索引建好了检索还是慢，先查 ef_search 与租户过滤命中率", new float[]{0.0f, 1.0f, 0.0f},
                "租户 t-2002 专属手册：数据批量导入与断点续跑流程", new float[]{3.0f, 4.0f, 0.0f},
                "租户 t-2002 专属 FAQ：如何申请扩容配额与提升限流阈值", new float[]{5.0f, 0.0f, 12.0f},
                QUERY, new float[]{1.0f, 0.0f, 0.0f});
    }

    /** 端点一：两种写法的 AST 对照——"殊途同归"是 equals 为 true 级别的同一个 AST（§5.2/§5.3） */
    @GetMapping("/ast")
    public AstComparison ast() {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        // 写法一（代码拼装）：值装箱在方法参数里，构建期就校验
        Expression built = b.eq("tenantId", DEMO_TENANT).build();
        // 写法二（文本 DSL）：只承载静态配置——这里是固定字面量，不含请求输入
        Expression parsed = new FilterExpressionTextParser().parse("tenantId == 't-1001'");
        // record 的 equals 逐组件比较：type 枚举、Key、Value 全等才算同一个 AST
        boolean identical = built.equals(parsed);
        System.out.println("[AST 对照] Builder 构造  : " + built);
        System.out.println("[AST 对照] 文本 DSL 解析: " + parsed);
        System.out.println("[AST 对照] 两种写法同一个 AST？ " + identical);
        return new AstComparison(String.valueOf(built), String.valueOf(parsed), identical);
    }

    /** 端点二：租户过滤检索——租户条件服务端强制注入，调用方改变不了隔离边界（§5.5） */
    @GetMapping("/search")
    public FilterSearchOutcome search(@RequestParam String tenantId, @RequestParam String question) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        // 租户条件用 Builder 构造：值经参数装箱、不进文本解析器——§5.4 的注入防线
        Expression tenantFilter = b.eq("tenantId", tenantId).build();
        System.out.println("[场景一] 强制注入的租户过滤 AST: " + tenantFilter);

        // 阈值 0.0 = 全收（§4.2 默认值语义）——让"过滤"成为唯一的筛子，观测面最干净
        List<Document> docs = store.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(10)
                .similarityThreshold(0.0d)
                .filterExpression(tenantFilter)
                .build());
        List<ScoredHit> hits = toHits(docs);
        for (ScoredHit h : hits) {
            System.out.println("[场景一]   #" + h.rank() + " score=" + h.score() + " id=" + h.id()
                    + " [" + h.tenantId() + "/" + h.docType() + "] " + h.text());
        }
        System.out.println("[场景一] 租户 " + tenantId + " 命中 " + hits.size() + " 条（候选池只含本租户文档）");
        return new FilterSearchOutcome(tenantId, String.valueOf(tenantFilter), hits);
    }

    /** 端点三：危险对照——同一查询不带租户过滤，跨租户文档按相似度混进候选池 */
    @GetMapping("/leak-demo")
    public LeakOutcome leakDemo(@RequestParam(defaultValue = QUERY) String question) {
        // 与 /search 唯一的差别：不调 filterExpression——§9 反模式表"租户条件没强制注入"的现场
        List<Document> docs = store.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(10)
                .similarityThreshold(0.0d)
                .build());
        List<ScoredHit> hits = toHits(docs);
        System.out.println("[对照] 同一查询不带租户过滤——跨租户文档混进候选池：");
        for (ScoredHit h : hits) {
            // 他租户的文档打上标记：不带过滤时，它们会排在部分本租户文档前面
            String mark = "t-1001".equals(h.tenantId()) ? "" : "  ← 他租户文档";
            System.out.println("[对照]   #" + h.rank() + " score=" + h.score() + " id=" + h.id()
                    + " [" + h.tenantId() + "/" + h.docType() + "] " + h.text() + mark);
        }
        return new LeakOutcome("演示端点：真实系统必须像 /search 一样服务端强制注入租户过滤", hits);
    }

    // store 返回的 Document 按分数降序带 score——映射成响应载荷，分数四舍五入到 4 位便于逐字对照
    private List<ScoredHit> toHits(List<Document> docs) {
        List<ScoredHit> hits = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            Document d = docs.get(i);
            double raw = d.getScore() == null ? 0.0d : d.getScore();
            double rounded = Math.round(raw * 10000.0d) / 10000.0d;
            hits.add(new ScoredHit(i + 1, rounded, d.getId(),
                    String.valueOf(d.getMetadata().get("tenantId")),
                    String.valueOf(d.getMetadata().get("docType")), d.getText()));
        }
        return hits;
    }
}
```

✅ **跑一下**（先起 `ApplicationTest53`，控制台见 `Netty started on port 8081` 即成功；三个观测点各一条 curl）：

```bash
# 观测点 1：两种写法的 AST 对照
curl -s "http://localhost:8081/test53/filter/ast"

# 观测点 2/3：租户过滤检索。-G + --data-urlencode 让中文参数自动百分号编码——
# 裸中文 query 直接拼 URL 会被 reactor-netty 以 400 拒收（实测），编码后正常
curl -s -G "http://localhost:8081/test53/filter/search" \
  --data-urlencode "tenantId=t-1001" --data-urlencode "question=索引配置怎么弄"

curl -s -G "http://localhost:8081/test53/filter/search" \
  --data-urlencode "tenantId=t-2002" --data-urlencode "question=索引配置怎么弄"
```

观测点 1 预期响应（逐字——注意 `identical:true`：两种写法产出的是 equals 相等的同一个 AST）：

```json
{"builderAst":"Expression[type=EQ, left=Key[key=tenantId], right=Value[value=t-1001]]","textDslAst":"Expression[type=EQ, left=Key[key=tenantId], right=Value[value=t-1001]]","identical":true}
```

观测点 2 预期响应（逐字——t-1001 的候选池只有它自己的两篇，分数与手算一致：kb-1001-01 同向 1.0，kb-1001-02 正交 0.0）：

```json
{"tenantId":"t-1001","appliedFilterAst":"Expression[type=EQ, left=Key[key=tenantId], right=Value[value=t-1001]]","hits":[{"rank":1,"score":1.0,"id":"kb-1001-01","tenantId":"t-1001","docType":"manual","text":"pgvector 索引配置手册：HNSW 与 IVFFlat 的选型与建索引语句"},{"rank":2,"score":0.0,"id":"kb-1001-02","tenantId":"t-1001","docType":"faq","text":"常见问题：索引建好了检索还是慢，先查 ef_search 与租户过滤命中率"}]}
```

观测点 3 预期响应（逐字——同一问题换成 t-2002，命中集**完全切换**：0.6 与 0.3846 分别是 3/5 与 5/13，勾股数商的手算复核点）：

```json
{"tenantId":"t-2002","appliedFilterAst":"Expression[type=EQ, left=Key[key=tenantId], right=Value[value=t-2002]]","hits":[{"rank":1,"score":0.6,"id":"kb-2002-01","tenantId":"t-2002","docType":"manual","text":"租户 t-2002 专属手册：数据批量导入与断点续跑流程"},{"rank":2,"score":0.3846,"id":"kb-2002-02","tenantId":"t-2002","docType":"faq","text":"租户 t-2002 专属 FAQ：如何申请扩容配额与提升限流阈值"}]}
```

同一时刻控制台出现逐字一致的明细行（观测点 2 的形态；命中数与顺序确定）：

```text
[场景一] 强制注入的租户过滤 AST: Expression[type=EQ, left=Key[key=tenantId], right=Value[value=t-1001]]
[场景一]   #1 score=1.0 id=kb-1001-01 [t-1001/manual] pgvector 索引配置手册：HNSW 与 IVFFlat 的选型与建索引语句
[场景一]   #2 score=0.0 id=kb-1001-02 [t-1001/faq] 常见问题：索引建好了检索还是慢，先查 ef_search 与租户过滤命中率
[场景一] 租户 t-1001 命中 2 条（候选池只含本租户文档）
```

再补一枪**危险对照**（`/leak-demo`——同一查询故意不带租户过滤）：

```bash
curl -s -G "http://localhost:8081/test53/filter/leak-demo" --data-urlencode "question=索引配置怎么弄"
```

预期响应（逐字——t-2002 的两篇排到了本租户 FAQ 的**前面**）：

```json
{"warning":"演示端点：真实系统必须像 /search 一样服务端强制注入租户过滤","hits":[{"rank":1,"score":1.0,"id":"kb-1001-01","tenantId":"t-1001","docType":"manual","text":"pgvector 索引配置手册：HNSW 与 IVFFlat 的选型与建索引语句"},{"rank":2,"score":0.6,"id":"kb-2002-01","tenantId":"t-2002","docType":"manual","text":"租户 t-2002 专属手册：数据批量导入与断点续跑流程"},{"rank":3,"score":0.3846,"id":"kb-2002-02","tenantId":"t-2002","docType":"faq","text":"租户 t-2002 专属 FAQ：如何申请扩容配额与提升限流阈值"},{"rank":4,"score":0.0,"id":"kb-1001-02","tenantId":"t-1001","docType":"faq","text":"常见问题：索引建好了检索还是慢，先查 ef_search 与租户过滤命中率"}]}
```

数字怎么读：**这不是概率是必然**——kb-2002-01 与查询的相似度是 0.6，本租户 FAQ 只有 0.0，不带过滤时他租户文档**必然**排前面，这就是 §5.5 那条"租户条件必须服务端强制注入"的可视化现场。还有一个执行位置的差异值得知道：SimpleVectorStore 源码里过滤在相似度计算**之前**生效（stream 先 filter 再 map），pgvector 的近似索引则相反——过滤在候选之后（§6.7 的 post-filter 召回陷阱）；语义一致、执行位置不同，小语料看不出差别，大数据量就是 §6.7 那一节的问题。

**场景二：相似度阈值调优沙盘——同一批候选在四个阈值档下的生死名单**

- **业务现场**：检索上线前必须定 `similarityThreshold`——§4.3 的四档调优表给的是经验区间，但"我的语料在这个档位下会剩下谁"没跑过就不敢定。
- **痛点**：§9 反模式表点名的"阈值凭感觉定"——调过头，正确文档被卡掉（漏检）；调太松，噪音进上下文（Token 成本与回答质量双输）。
- **落点**：§4.3 的阈值语义——**threshold 是相似度下限**，pgvector 内部换算成距离上限（`distance = 1 - threshold`）。用固定 `double[]` 手工算出每个候选的分数，再把四档阈值套上去看名单变化。
- **设计要点**：零 API、零向量库——cos = 点积 / (模长 × 模长)，每个数都能拿计算器复核；doc-b 故意用未归一化向量 [3, 3]，顺带验证"未归一化向量也能算余弦"（§4.3 三种距离类型的适用性口径）。

controller 全文（新文件，照抄即用）：

```java
// test/test53/controller/ThresholdMathController.java —— 场景二：相似度阈值数学观测（纯手算，零 API 零存储）
package test.test53.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景二：同一批候选向量在四个阈值档下的"生死名单"（对照本篇 §4.3 阈值语义与调优表）
 * 相似度手工计算：cos(q, d) = 点积 / (模长 × 模长)——每一行都能拿计算器复核。
 * 不调嵌入 API、不进向量库：阈值是纯数学的"相似度下限"，把它看穿再谈调优。
 */
@RestController
@RequestMapping("/test53/threshold")
public class ThresholdMathController {

    // 阈值阶梯：四档全部来自 §4.3 的调优经验表（档位名 → 阈值）
    private static final double[] LADDER = {0.95d, 0.85d, 0.75d, 0.0d};
    private static final String[] LADDER_LABELS = {"0.95 去重/近重复档", "0.85 精确事实档", "0.75 RAG 上下文档",
            "0.0 探索档（threshold 全收默认值）"};

    @GetMapping("/demo")
    public String demo() {
        // 查询向量：二维平面 x 轴正方向——与四个候选的夹角一目了然
        double[] query = {1.0d, 0.0d};
        String[] names = {"doc-a", "doc-b", "doc-c", "doc-d"};
        String[] notes = {"方向相同", "夹角 45°", "正交无关", "方向相反"};
        double[][] candidates = {
                {1.0d, 0.0d},    // doc-a：夹角 0°，cos = 1.0
                {3.0d, 3.0d},    // doc-b：夹角 45°，cos = 3/(1×√18) ≈ 0.7071（未归一化向量同样算得动）
                {0.0d, 1.0d},    // doc-c：夹角 90°，cos = 0.0
                {-1.0d, 0.0d}};  // doc-d：夹角 180°，cos = -1.0

        StringBuilder out = new StringBuilder();
        out.append("[场景二] 手算余弦相似度：cos(q,d) = 点积 / (模长×模长)；pgvector 侧距离 = 1 - 相似度（§4.3）\n");
        double[] scores = new double[candidates.length];
        for (int i = 0; i < candidates.length; i++) {
            scores[i] = round4(cosine(query, candidates[i]));
            // distance = 1 - similarity：pgvector 内部把阈值换算成距离上限的就是这一行语义
            double distance = round4(1.0d - scores[i]);
            out.append("  ").append(names[i]).append(" ").append(vec(candidates[i]))
                    .append("  cos=").append(scores[i])
                    .append("  → 距离 ").append(distance)
                    .append("（").append(notes[i]).append("）\n");
        }
        out.append("[场景二] 阈值阶梯：score >= threshold 判存活（threshold 是相似度下限）\n");
        for (int t = 0; t < LADDER.length; t++) {
            StringBuilder survivors = new StringBuilder();
            for (int i = 0; i < names.length; i++) {
                if (scores[i] >= LADDER[t]) {
                    if (survivors.length() > 0) {
                        survivors.append(", ");
                    }
                    survivors.append(names[i]);
                }
            }
            if (survivors.isEmpty()) {
                survivors.append("无");
            }
            out.append("  ").append(LADDER_LABELS[t]).append(" → 存活: [").append(survivors).append("]\n");
        }
        String report = out.toString();
        System.out.println(report);
        return report;
    }

    // 余弦相似度：点积除以两个模长的乘积——SimpleVectorStore 内部 EmbeddingMath 是同一套数学
    private double cosine(double[] a, double[] bVec) {
        double dot = 0.0d;
        double normA = 0.0d;
        double normB = 0.0d;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * bVec[i];
            normA += a[i] * a[i];
            normB += bVec[i] * bVec[i];
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    // 四舍五入到 4 位小数：浮点尾数不影响逐字对照
    private double round4(double v) {
        return Math.round(v * 10000.0d) / 10000.0d;
    }

    private String vec(double[] v) {
        return "[" + v[0] + ", " + v[1] + "]";
    }
}
```

✅ **跑一下**：

```bash
curl -s "http://localhost:8081/test53/threshold/demo"
```

预期响应与控制台逐字一致（端点把整段报告原样返回，控制台同步打印同一段）：

```text
[场景二] 手算余弦相似度：cos(q,d) = 点积 / (模长×模长)；pgvector 侧距离 = 1 - 相似度（§4.3）
  doc-a [1.0, 0.0]  cos=1.0  → 距离 0.0（方向相同）
  doc-b [3.0, 3.0]  cos=0.7071  → 距离 0.2929（夹角 45°）
  doc-c [0.0, 1.0]  cos=0.0  → 距离 1.0（正交无关）
  doc-d [-1.0, 0.0]  cos=-1.0  → 距离 2.0（方向相反）
[场景二] 阈值阶梯：score >= threshold 判存活（threshold 是相似度下限）
  0.95 去重/近重复档 → 存活: [doc-a]
  0.85 精确事实档 → 存活: [doc-a]
  0.75 RAG 上下文档 → 存活: [doc-a]
  0.0 探索档（threshold 全收默认值） → 存活: [doc-a, doc-b, doc-c]
```

数字怎么读：四个候选把 §4.3 的表"变成活的"——**0.95 去重档**连同主题沾边的 doc-b 都进不来（近重复判定就是这么严）；**0.75 RAG 档**刚好把 0.7071 卡掉——阈值差 0.05，名单差一倍，这就是"阈值是调出来的不是拍出来的"的具象形态；**0.0 全收档**也有底线——doc-d 的 -1.0 连它都过不去（`score >= threshold` 判存活，负相似度在任何非负阈值下出局；对应 pgvector 侧距离 2.0 > 全收档的距离上限 1.0）。把这份名单对照 §4.3 的调优表各档位，你就知道自己的语料该从哪一档起步、再用金标准问题集校准（§4.3 的分位数测量法）。

**场景三：端到端语义搜索——真实嵌入的最小检索服务**

- **业务现场**：知识库问答的查询链路（§1.1）：问题 → 在线嵌入 → 相似度检索 → 带分数的文档片段。
- **痛点**：前两个场景用固定向量，"语义检索"这四个字还没真跑过——口语问法能不能命中正确文档，要真实嵌入才作数。
- **落点**：§2.1 形态一（`embed(query)` 在线嵌入）+ §4.4 SimpleVectorStore + §7 检索服务的阻塞包装纪律（`Mono.fromSupplier` + `subscribeOn(boundedElastic)`）。
- **设计要点**：启动时 `ApplicationRunner` 把 4 篇主题互斥的文档嵌入入库（写入链路），`/test53/search` 每次查询真调 LM Studio（查询链路）；响应字段结构确定，score 与预览以实际返回为准——**排序合理性是判据**：问索引配置，kb-01 必须排第 1。

config 全文（新文件，照抄即用）：

```java
// test/test53/config/RetrievalDemoConfig.java —— 场景三装配：真实嵌入模型 + 内存向量库 + 启动导入
package test.test53.config;

import java.util.List;
import java.util.Map;

// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 场景三装配：自动装配的真实 EmbeddingModel（LM Studio，yaml 配置）+ 内存向量库 + 启动导入。
 * SimpleVectorStore 不进生产（§4.4）——这里借它的"零外部依赖"演示端到端语义检索的最小形态；
 * 生产替换成 pgvector 只动这里的 Bean，检索服务代码不变（§6.1-6.3）。
 */
@Configuration
public class RetrievalDemoConfig {

    @Bean
    SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) {
        // builder(EmbeddingModel)：写入与查询都经它嵌入（§4.4 同款）
        return SimpleVectorStore.builder(embeddingModel).build();
    }

    @Bean
    ApplicationRunner knowledgeSeeder(SimpleVectorStore store, EmbeddingModel embeddingModel) {
        return args -> {
            // 四篇主题互斥的知识文档：任何一条查询的"第一名"都能凭语义判断对错
            List<Document> kb = List.of(
                    Document.builder()
                            .id("kb-01")
                            .text("pgvector 索引配置：建表时用 vector(768) 声明维度，HNSW 索引配 vector_cosine_ops 算子。")
                            .metadata(Map.of("docId", "kb-01", "docType", "manual"))
                            .build(),
                    Document.builder()
                            .id("kb-02")
                            .text("退货政策：签收后 7 天内可无理由退货，退货运费由商家承担。")
                            .metadata(Map.of("docId", "kb-02", "docType", "faq"))
                            .build(),
                    Document.builder()
                            .id("kb-03")
                            .text("发票流程：在订单详情页点击申请开票，电子发票 24 小时内发送到邮箱。")
                            .metadata(Map.of("docId", "kb-03", "docType", "faq"))
                            .build(),
                    Document.builder()
                            .id("kb-04")
                            .text("账号安全：开启两步验证后，异地登录需要短信验证码二次确认。")
                            .metadata(Map.of("docId", "kb-04", "docType", "manual"))
                            .build());
            try {
                store.add(kb);   // add 内部完成分批嵌入与入库（写入链路，§1.1/§6.4 契约）
                System.out.println("[启动导入] 知识库就绪：4 篇文档嵌入入库，嵌入维度=" + embeddingModel.dimensions());
            }
            catch (Exception e) {
                // 嵌入端点不可达（LM Studio 未启动/模型未加载）时降级放行：
                // 场景一/二不依赖嵌入 API 仍可验证；场景三会返回"知识库为空"的降级提示
                System.out.println("[启动导入] 嵌入端点不可达（" + e.getClass().getSimpleName()
                        + "），知识库为空——启动 LM Studio 并加载 nomic 模型后重启本工程");
            }
        };
    }
}
```

controller 全文（新文件，照抄即用）：

```java
// test/test53/controller/SemanticSearchController.java —— 场景三：端到端语义搜索（真实嵌入，混合验证）
package test.test53.controller;

import java.util.ArrayList;
import java.util.List;

// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景三：端到端语义搜索（对照本篇 §7 检索服务 + §2.1 形态一 + §4.4 内存库）
 * 真实嵌入：查询经 LM Studio 的 nomic-embed-text-v1.5 嵌成 768 维向量再检索——
 * 阻塞调用按 §7 的纪律包进 Mono.fromSupplier + boundedElastic，不占 EventLoop。
 */
@RestController
@RequestMapping("/test53")
public class SemanticSearchController {

    // 响应载荷 record：字段结构确定，向量值/分数以嵌入服务实际返回为准
    public record SemanticHit(int rank, double score, String docId, String docType, String preview) {}

    public record SearchOutcome(String question, int hitCount, String note, List<SemanticHit> hits) {}

    private final SimpleVectorStore vectorStore;

    public SemanticSearchController(SimpleVectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @GetMapping("/search")
    public Mono<SearchOutcome> search(@RequestParam String question,
                                      @RequestParam(defaultValue = "3") int topK,
                                      @RequestParam(defaultValue = "0.0") double threshold) {
        // ★ fromSupplier 只是把阻塞挪到订阅时刻，subscribeOn 才真正换线程——两者缺一不可（§7）
        return Mono.fromSupplier(() -> {
            // 单次查询嵌入（在线成本点，§1.1）+ 库内相似度检索：threshold 是相似度下限（§4.3）
            List<Document> docs = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question)
                    .topK(topK)
                    .similarityThreshold(threshold)
                    .build());

            List<SemanticHit> hits = new ArrayList<>();
            for (int i = 0; i < docs.size(); i++) {
                Document d = docs.get(i);
                double raw = d.getScore() == null ? 0.0d : d.getScore();
                double rounded = Math.round(raw * 10000.0d) / 10000.0d;
                hits.add(new SemanticHit(i + 1, rounded,
                        String.valueOf(d.getMetadata().getOrDefault("docId", d.getId())),
                        String.valueOf(d.getMetadata().getOrDefault("docType", "unknown")),
                        preview(d.getText())));
            }
            if (hits.isEmpty()) {
                // 空结果有显式分支（§7）——把阈值调高后无命中是合法输出，不是异常
                System.out.println("[场景三] 「" + question + "」无命中（阈值 " + threshold + " 过滤后为空）");
                return new SearchOutcome(question, 0, "无命中：阈值过滤后为空，可调低 threshold 重试", hits);
            }
            for (SemanticHit h : hits) {
                System.out.println("[场景三]   #" + h.rank() + " score=" + h.score()
                        + " [" + h.docId() + "/" + h.docType() + "] " + h.preview());
            }
            System.out.println("[场景三] 「" + question + "」命中 " + hits.size() + " 条，按相似度降序");
            return new SearchOutcome(question, hits.size(), "按相似度降序；score 与预览以嵌入服务实际返回为准", hits);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // 预览截到 24 个字符：响应体短小可读，全文仍以入库原文为准
    private String preview(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 24 ? text : text.substring(0, 24) + "…";
    }
}
```

✅ **跑一下**（前置条件：LM Studio 已 Start Server，`http://localhost:1234/v1/models` 能看到 nomic 嵌入模型）：

```bash
# 主题命中：问 pgvector 索引配置
curl -s -G "http://localhost:8081/test53/search" \
  --data-urlencode "question=如何配置pgvector索引" --data-urlencode "topK=3"

# 阈值收紧看空结果分支
curl -s -G "http://localhost:8081/test53/search" \
  --data-urlencode "question=如何配置pgvector索引" --data-urlencode "topK=3" --data-urlencode "threshold=0.99"
```

启动时控制台预期（逐字——`dimensions()` 走 §2.4 的探测路径：nomic 不在预置表里，发一次真实嵌入数维度，探测的 dummy 文本实测就是一句 "Hello World"；`768` 以你加载的模型实际返回为准）：

```text
[启动导入] 知识库就绪：4 篇文档嵌入入库，嵌入维度=768
```

第一条 curl 预期响应（**结构形态档**——字段名、嵌套结构、`note` 文案与排序判据是确定的；score 数值随模型与语料而变，以实际返回为准。**必须成立的是 kb-01 排第 1**——问的就是索引配置，语义最近的文档不排第一才说明有问题）：

```json
{"question":"如何配置pgvector索引","hitCount":3,"note":"按相似度降序；score 与预览以嵌入服务实际返回为准","hits":[{"rank":1,"score":0.78,"docId":"kb-01","docType":"manual","preview":"pgvector 索引配置：建表时用 vecto…"},{"rank":2,"score":0.62,"docId":"kb-03","docType":"faq","preview":"发票流程：在订单详情页点击申请开票，电…"},{"rank":3,"score":0.55,"docId":"kb-02","docType":"faq","preview":"退货政策：签收后 7 天内可无理由退货，退…"}]}
```

控制台同步明细（每条一行的形态，score 以实际返回为准）：

```text
[场景三]   #1 score=0.78 [kb-01/manual] pgvector 索引配置：建表时用 vecto…
[场景三]   #2 score=0.62 [kb-03/faq] 发票流程：在订单详情页点击申请开票，电…
[场景三]   #3 score=0.55 [kb-02/faq] 退货政策：签收后 7 天内可无理由退货，退…
[场景三] 「如何配置pgvector索引」命中 3 条，按相似度降序
```

第二条 curl 预期响应（逐字——空结果分支是合法输出不是异常，§7 的显式分支在这里落地）：

```json
{"question":"如何配置pgvector索引","hitCount":0,"note":"无命中：阈值过滤后为空，可调低 threshold 重试","hits":[]}
```

一行失败排查：启动即打印 `嵌入端点不可达（OpenAIIoException），知识库为空` = LM Studio 没起或模型没加载——**场景一/二不受影响仍可验证**（它们不调嵌入 API），起好 LM Studio 重启本工程即可。

一个值得知道的实证细节：参与嵌入的不是裸正文——`VectorStore.add` 走 `embed(Document)`，OpenAI 模块按 `MetadataMode.EMBED` 格式化（§2.5），默认格式化器把元数据拼在正文前（实测嵌入请求里的文本形态是 `docType: manual`、`docId: kb-01` 这样的"键: 值"行 + 空行 + 正文）。**元数据因此也参与向量语义**——`faq`、`manual` 这类短值会轻微影响分数；想让正文独占语义，元数据键值要短、要克制（§3.1 的元数据设计纪律在这里多了一条理由）。

❓ **一问自查**：

1. 场景一里换成 tenantId=t-2002 后命中集"完全切换"，是因为调用方传了不同的租户参数、隔离开关跟着变了吗？（不是——tenantId 只决定过滤条件**的值**，条件本身是服务端用 Builder 强制注入的；调用方能换的是"我是谁"，换不了"隔离有没有"。机制在 §5.5，注入防线在 §5.4。）
2. 场景二的 doc-b（cos=0.7071）在 0.75 档被卡掉、在 0.0 档存活，说明阈值扮演什么角色？doc-d（cos=-1.0）为什么连 0.0 档都进不去？（阈值是**相似度下限**，`score >= threshold` 判存活；-1.0 小于任何非负阈值——对应 pgvector 侧距离 2.0，超过全收档的距离上限 1.0。语义在 §4.3。）
3. 场景三的输出里，哪两层是确定的、哪两层以实际返回为准？（确定：字段结构、`note` 文案、排序判据（kb-01 排第 1）、空结果分支话术；以实际返回为准：score 数值与 preview 内容——它们由真实嵌入向量决定。检索的阻塞包装纪律在 §7。）

## 11. 适用场景与不适用场景

### 适用场景

- 需要把 RAG demo 落到 **pgvector 生产环境**：schema 管理、索引选型、批量导入、维度守卫
- **多租户检索**：metadata 过滤 DSL + 服务端强制租户条件
- 高频重复问题的**嵌入缓存降本**（装饰 EmbeddingModel 零侵入）
- 需要**程序化拼装过滤条件**的检索服务（Builder 链式 + AST）
- 单元测试与本地原型（SimpleVectorStore 快照固化嵌入结果，CI 零嵌入成本）
- **数据合规删除**（`delete(Filter.Expression)` 按条件清理 + 预览确认流程）
- 换嵌入模型的安全迁移（维度守卫 + 双写灰度流程）

### 不适用场景

- 向量库**选型决策**——那是体系结构问题，见 [教程 00-Agent基础与核心/06-向量数据库选型]
- **混合检索/重排/GraphRAG** 等高级检索策略——见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG]
- 十亿级向量与超低延迟要求——pgvector 之外还有专门向量数据库赛道（本文不比较）
- 需要 LIKE 模糊匹配 / BETWEEN 区间过滤的检索——2.0.0 DSL 不支持，需业务层预处理元数据（§5.2）
- 追求**极端召回精度**的检索场景（重排模型、混合检索是正解，本文的单路向量检索是其底座）
- 非结构化文件解析（PDF/Office）——本文从文本直接构建 Document，文件读取器体系另见官方文档与 [教程 00-Agent基础与核心/05-RAG检索增强生成]


## 12. 本章总结

| 概念 | 一句话 |
|------|--------|
| **EmbeddingModel 分层** | 只有 `call(EmbeddingRequest)` 与 `embed(Document)` 抽象，其余 default 组合——装饰器实现接口即可全形态生效 |
| **dimensions() 两层策略** | 预置表零成本命中；未命中发一次真实嵌入探测并缓存——配置化声明优于探测 |
| **embedding 缓存** | 只缓查询侧单条 `embed(String)`，写入批量是一次性成本 |
| **Document** | 业务 ID 保幂等；过滤/租户/排序三类元数据写入时定；`getScore()` 透传相似度 |
| **SearchRequest 五参数** | query/topK/similarityThreshold/filterExpression；threshold 是相似度，pgvector 内部换算 `distance = 1 - threshold` |
| **过滤 DSL 双写法** | Builder 类型安全用于代码拼装；文本表达式用于配置下发但防注入 |
| **2.0.0 无 LIKE/BETWEEN** | `ExpressionType` 十三值实证；区间拆 gte+lte，前缀匹配业务层预处理 |
| **pgvector 三固化** | 维度烧进 `vector(%d)`、索引类型二选一且参数不可配、距离类型绑定算子 |
| **批量导入** | `add()` 内部两层分批（Token 批 × JDBC 万条批）；业务 ID 幂等 |
| **换模型** | 维度不兼容 = 重建表；生产走双写灰度，禁原地换 |
| **检索服务** | 租户条件服务端强制注入；空结果显式分支；阻塞调用包 `Mono.fromSupplier` |
| **过滤性能** | JSON 路径条件不走索引；高频过滤键提升为物理列是上规模后的优化项 |

把本文的管线跑通只是起点：检索质量的持续水位要靠评估闭环守住——金标准问题集、召回率指标、badcase 回流，正是下一篇的主题。本文的阈值测量（§4.3）、缓存命中率（§2.6）、维度守卫（§6.5）为评估提供了可量化的抓手，两篇合读才是完整的检索工程。

## 合上书自测

不看正文回答，答不出的回对应小节重读：

1. `EmbeddingModel` 接口只有哪两个 abstract 方法？这个分界为什么决定了"缓存装饰器实现接口即可对全部调用形态生效"？（§2.2）
2. `similarityThreshold = 0.75` 在 pgvector 源码里被换算成什么？不设 topK 时最多返回几条——很多"检索结果太少"的困惑源于哪个默认值？（§4.2、§4.3）
3. 2.0.0 的过滤 DSL 为什么没有 LIKE / BETWEEN？区间查询与前缀匹配分别怎么表达？（§5.2）
4. 为什么不能在 `vectorStore.add()` 之前手动 `embed()`？需要自定义嵌入参数（如降维）时正解是什么？（§6.4）
5. 换嵌入模型时"原地改配置"会导致什么后果？安全的迁移流程是哪四步？（§6.5）
6. 加了租户 filter 后 `topK=5` 只回来 1 条，是过滤条件写错了吗？HNSW 的 `ef_search` 与 post-filter 各自扮演什么角色？三种治理手段的取舍是什么？（§6.7）

**下一篇**：[15-评估测试Evaluation](15-评估测试Evaluation.md) — 检索质量与回答质量的量化评估。


> **遇到阻塞？→ [教程 00-Agent基础与核心/05-RAG检索增强生成]**：RAG 基础流程与检索-生成组合的最小可运行样例。
> **遇到阻塞？→ [教程 00-Agent基础与核心/06-向量数据库选型]**：pgvector/Milvus/Redis 等向量库的选型对比框架。
> **想深入？→ [教程 15-架构师进阶/04-高级RAG与AgenticRAG]**：混合检索、重排与 Agent 自主检索。
> **想深入？→ [教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值]**：检索环节的金标准问题集与指标量化。
