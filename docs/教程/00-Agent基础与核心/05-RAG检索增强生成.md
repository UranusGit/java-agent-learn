# RAG 检索增强生成

> **定位**：讲透 RAG（Retrieval Augmented Generation）的完整流程——文档处理、Embedding、向量存储、检索策略、Prompt 增强。读完这篇，你的 Agent 能基于私有知识库回答问题。
>
> **读者画像**：已经掌握 ChatClient、工具调用、记忆管理，需要让 Agent 具备"知识库问答"能力。
>
> **前置阅读**：[04-记忆与会话管理](04-记忆与会话管理.md)。


## 1. 为什么需要 RAG

LLM 知识有限——它只知道训练数据中的内容。在企业场景中，用户问的问题通常涉及**私有数据**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph LLM不知道["LLM 不知道的"]
        U1["公司内部文档（产品手册、政策文件）"]
        U2["实时数据（今天的库存、最新订单）"]
        U3["个人数据（我的报销单、我的工单）"]
        U4["专业领域知识（医疗、法律、金融）"]
    end

    subgraph RAG解决["RAG 解决方案"]
        R1["先把私有数据向量化存入数据库"]
        R2["用户提问时检索相关内容"]
        R3["把检索结果塞进 Prompt"]
        R4["LLM 基于检索结果生成回复"]
    end

    U1 --> R1
    U2 --> R2
    U3 --> R3
    U4 --> R4

    style LLM不知道 fill:#ffcdd2
    style RAG解决 fill:#c8e6c9
```

### RAG vs Fine-tuning vs Prompt Stuffing

| 方法 | 原理 | 优势 | 劣势 |
|------|------|------|------|
| **Fine-tuning** | 用私有数据重新训练模型 | 模型"内化"了知识 | 极贵、极慢、更新困难 |
| **Prompt Stuffing** | 把所有数据塞进 Prompt | 简单直接 | 超出上下文窗口限制 |
| **RAG** | 检索相关数据，只塞相关部分到 Prompt | 成本低、实时更新、可控 | 检索质量影响回复质量 |

RAG 是企业级 Agent 的标配方案——**不修改模型，只在推理时动态注入相关知识**。


## 2. RAG 全流程

RAG 分为两个阶段：**数据摄入**（离线）和**检索增强**（在线）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 数据摄入["数据摄入阶段（离线）"]
        D1["原始文档<br/>PDF/Word/Markdown"] --> D2["文档解析<br/>ETL Pipeline"]
        D2 --> D3["文本分块<br/>Text Splitter"]
        D3 --> D4["向量化<br/>Embedding Model"]
        D4 --> D5["存入向量数据库<br/>VectorStore"]
    end

    subgraph 检索增强["检索增强阶段（在线）"]
        Q1["用户提问"] --> Q2["问题向量化<br/>Embedding"]
        Q2 --> Q3["向量检索<br/>相似度搜索"]
        Q3 --> Q4["获取 Top-K<br/>最相关的文档块"]
        Q4 --> Q5["组装 Prompt<br/>问题 + 检索结果"]
        Q5 --> Q6["LLM 生成回复"]
    end

    D5 -.->|"向量数据库"| Q3

    style 数据摄入 fill:#e3f2fd
    style 检索增强 fill:#fff9c4
```


## 3. 数据摄入：ETL Pipeline

### 3.1 文档读取

Spring AI 提供 `DocumentReader` 接口读取各种格式的文档：

```java
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.markdown.MarkdownDocumentReader;
import org.springframework.ai.document.Document;

// 读取纯文本
List<Document> textDocs = new TextReader("classpath:docs/policy.txt").get();

// 读取 PDF（按页）
List<Document> pdfDocs = new PagePdfDocumentReader("classpath:docs/manual.pdf").get();

// 读取 Markdown
List<Document> mdDocs = new MarkdownDocumentReader("classpath:docs/guide.md").get();
```

> **需在 pom.xml 中添加依赖**（PDF 读取）：`spring-ai-pdf-document-reader`；（Markdown 读取）：`spring-ai-markdown-document-reader`

**Reader 家族规格**（以下签名均经本地 2.0.0 jar javap 实证）——这张表回答"每种 Reader 怎么构造、读出来每个文档长什么样"：

统一接口 `DocumentReader`（`org.springframework.ai.document`，继承 `Supplier<List<Document>>`）只有两个方法：`List<Document> get()`（从 `Supplier` 继承，执行读取）与 `default List<Document> read()`（转调 `get()` 的别名）。三个实现类：

| 实现类 | 构造器（重载清单） | 读取行为与自动写入的元数据 |
|--------|-------------------|---------------------------|
| `TextReader` | `(String 资源路径)`、`(Resource)` | 全文聚合为**一个** `Document`；自动写入 `SOURCE_METADATA`（来源标识）与 `CHARSET_METADATA`（字符集，可用 `setCharset` 调整）；`getCustomMetadata()` 返回可注入自定义键值的 Map |
| `PagePdfDocumentReader` | `(String)`、`(Resource)`、`(String, PdfDocumentReaderConfig)`、`(Resource, PdfDocumentReaderConfig)` | 每页一个 `Document`；自动写入 `METADATA_START_PAGE_NUMBER` / `METADATA_END_PAGE_NUMBER` / `METADATA_FILE_NAME` |
| `MarkdownDocumentReader` | `(String)`、`(String, MarkdownDocumentReaderConfig)`、`(Resource, MarkdownDocumentReaderConfig)`、`(List<Resource>, MarkdownDocumentReaderConfig)` | 按 Markdown 结构（标题/段落）拆分为多个 `Document`；`MarkdownDocumentReaderConfig.builder()` 提供 `horizontalRuleCreateDocument` / `includeCodeBlock` / `includeBlockquote` / `additionalMetadata` 四个开关 |

返回值统一为 `List<Document>`；三个 `get()` 均不声明受检异常——资源缺失等失败以非受检异常抛出，调用处按运行时异常处理。

### 3.2 文本分块

文档通常很长，不能整个塞进向量数据库。需要分块（Splitting）：

```java
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

// 将文档分块——Spring AI 2.0.0：构造器自 2.0.0-M3 起弃用（forRemoval），统一使用 builder()
TokenTextSplitter splitter = TokenTextSplitter.builder()
        .withChunkSize(800)            // 每个 chunk 的目标 token 数
        .withMinChunkSizeChars(100)    // chunk 内段落最小字符数
        .withMinChunkLengthToEmbed(5)  // 短于该长度的 chunk 跳过嵌入
        .withMaxNumChunks(10000)       // 单文档最大 chunk 数
        .withKeepSeparator(true)       // 切分时保留分隔符
        .build();

List<Document> chunks = splitter.apply(documents);
```

**`TokenTextSplitter.builder()` 参数规格**（javap 实证，括号内为不设置时的默认值）——这张表回答"每个 with* 方法调什么类型、默认行为是什么"：

| builder 方法 | 参数类型 | 默认值 | 作用 |
|--------------|---------|--------|------|
| `withChunkSize` | `int` | `800` | 每个 chunk 的目标 token 数 |
| `withMinChunkSizeChars` | `int` | `350` | chunk 内文本的最小字符数（上文示例设 100 是自定义收紧值） |
| `withMinChunkLengthToEmbed` | `int` | `5` | 短于该字符数的 chunk 跳过嵌入 |
| `withMaxNumChunks` | `int` | `10000` | 单文档最大 chunk 数 |
| `withKeepSeparator` | `boolean` | `true` | 切分时保留分隔符 |
| `withPunctuationMarks` | `List<Character>` | 内置默认标点集 | 断句用的标点集合 |
| `withEncodingType` | `EncodingType`（jtokkit） | `CL100K_BASE` | token 计数使用的分词编码 |

`splitter.apply(documents)` 的 `apply` 来自 `DocumentTransformer`（即 `Function<List<Document>, List<Document>>`）；同族便捷方法还有 `split(List<Document>)` 与 `split(Document)`。

**注意：`TokenTextSplitter` 并没有「重叠」参数**——`withMinChunkSizeChars(100)` 表示 chunk 内段落最小字符数，不是相邻块的重叠窗口。重叠是分块领域的通用策略（下图为通用示意），Spring AI 内置的 `TokenTextSplitter` 不提供；若业务确需重叠切分，需要自定义 `DocumentTransformer`。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 无重叠["❌ 无重叠——可能切断语义"]
        C1["块1: ...虚拟线程是 Java 21"]
        C2["块2: [无上下文] 的轻量级线程..."]
    end

    subgraph 有重叠["✅ 有重叠——语义连贯"]
        C3["块1: ...虚拟线程是 Java 21 的轻量级线程..."]
        C4["块2: Java 21 的轻量级线程，由 JVM 调度..."]
    end

    style 无重叠 fill:#ffcdd2
    style 有重叠 fill:#c8e6c9
```

### 3.3 向量化（Embedding）

分块后的文本需要转化为向量（高维浮点数数组），才能进行相似度搜索：

```java
import org.springframework.ai.embedding.EmbeddingModel;

// Spring AI 自动注入 EmbeddingModel（依赖 spring-ai-starter-model-openai）
@Autowired
EmbeddingModel embeddingModel;

// 单文本向量化
float[] vector = embeddingModel.embed("虚拟线程是 Java 21 的新特性");
// vector.length = 1536（OpenAI text-embedding-3-small 的维度）

// 批量向量化
List<float[]> vectors = embeddingModel.embed(List.of(
    "Java 21 虚拟线程",
    "Spring AI 框架",
    "响应式编程"
));
```

**`EmbeddingModel` 方法规格**（`org.springframework.ai.embedding`，javap 实证）——这张表回答"同一个接口有哪些向量化入口、各自吃什么返回什么"：

| 方法签名 | 返回值 | 说明 |
|----------|--------|------|
| `float[] embed(String text)` | `float[]` | 单文本向量化（本篇用法） |
| `List<float[]> embed(List<String> texts)` | `List<float[]>` | 批量向量化（本篇用法） |
| `float[] embed(Document document)` | `float[]` | 直接向量化一个 `Document` 对象 |
| `List<float[]> embed(List<Document> documents, EmbeddingOptions options, BatchingStrategy batchingStrategy)` | `List<float[]>` | 批量向量化 + 显式选项与分批策略 |
| `EmbeddingResponse embedForResponse(List<String> texts)` | `EmbeddingResponse` | 批量向量化并返回完整响应对象（含每条向量索引） |
| `int dimensions()` | `int` | 该模型的向量维度——校验"向量库 dimensions 配置是否与模型一致"就用它 |
| `EmbeddingResponse call(EmbeddingRequest request)` | `EmbeddingResponse` | 底层通用入口（`Model` 接口方法，自动装配路径用它） |

前两个 `embed` 重载是 default 方法；`embed(Document)` 与 `call(...)` 是抽象方法，由具体模型实现（如 OpenAI 的嵌入模型）提供。

**Embedding 的原理**：语义相近的文本，在向量空间中距离也近。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    V1["'Java 虚拟线程' → [0.12, 0.85, ...]"]
    V2["'Virtual Thread' → [0.11, 0.83, ...]"]
    V3["'意大利面食谱' → [0.91, 0.22, ...]"]

    V1 -.->|"语义相近<br/>向量距离小"| V2
    V1 -.->|"语义无关<br/>向量距离大"| V3

    style V1 fill:#e3f2fd
    style V2 fill:#e3f2fd
    style V3 fill:#ffcdd2
```

> **想深入？→ [教程 01-LLM基础与Prompt工程/01-Embedding原理.md]**：向量表示的数学原理、余弦相似度、语义空间的直觉理解。

### 3.4 存入向量数据库

```java
import org.springframework.ai.vectorstore.VectorStore;

// Spring AI 提供统一的 VectorStore 抽象
// 向量数据库自动存储向量 + 原始文本 + 元数据
vectorStore.add(chunks);  // 一次性写入所有分块
```


## 4. 向量数据库

Spring AI 2.0 支持的向量数据库（部分）：

| 向量库 | 部署方式 | 适合场景 |
|--------|---------|---------|
| **PgVector** | PostgreSQL 扩展 | 已有 PostgreSQL，不想引入新组件 |
| **Redis** | 独立部署 | 已有 Redis，需要低延迟 |
| **Chroma** | 本地/Docker | 开发调试、小规模 |
| **Milvus** | 独立部署 | 大规模生产、亿级向量 |
| **Pinecone** | 云托管 | 不想运维、按量付费 |
| **MongoDB Atlas** | 云托管 | 已有 MongoDB |

> **遇到阻塞？→ [教程 00-Agent基础与核心/06-向量数据库选型]**：4+ 向量库的详细对比和选型决策。

### PgVector 示例

**需在 pom.xml 中添加依赖**：

```xml
<!-- 需在 pom.xml 中添加依赖 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-vector-store-pgvector</artifactId>
</dependency>
```

```yaml
# application.yml
spring:
  ai:
    vectorstore:
      pgvector:
        index-type: HNSW           # 索引类型
        distance-type: COSINE_DISTANCE  # 距离度量
        dimensions: 1536           # 向量维度（匹配 Embedding 模型）
```

```java
// VectorStore 由 Spring Boot 自动配置注入
@Autowired
VectorStore vectorStore;

// 存入文档
vectorStore.add(chunks);

// 检索
List<Document> results = vectorStore.similaritySearch("虚拟线程怎么用");
```

**`VectorStore` 本篇用到的两个方法**（javap 实证；完整接口方法清单见 [06-向量数据库选型 §5.2]）：

| 方法签名 | 说明 |
|----------|------|
| `void add(List<Document> documents)` | 写入文档——各实现内部先调 `EmbeddingModel` 向量化，再连同原文与元数据落库；抽象方法，必须由具体向量库实现 |
| `List<Document> similaritySearch(SearchRequest request)` | 相似度检索（抽象方法，声明在 `VectorStoreRetriever` 父接口） |
| `List<Document> similaritySearch(String query)` | 便捷重载（default 方法）：内部等价于 `similaritySearch(SearchRequest.builder().query(query).build())`，即 topK=4、相似度阈值 0.0、无元数据过滤 |

上例 `similaritySearch("虚拟线程怎么用")` 走的正是第三行的 String 重载——能跑通，但检索参数全是默认值；要控制 `topK` 与阈值，用 §5.3 的 `SearchRequest` 形态。


## 5. 检索增强：QuestionAnswerAdvisor

### 5.1 基本用法

`QuestionAnswerAdvisor` 是 Spring AI 内置的 RAG Advisor，自动完成"检索→注入→生成"：

```java
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;

ChatClient client = ChatClient.builder(chatModel)
        .defaultAdvisors(
                QuestionAnswerAdvisor.builder(vectorStore).build()
        )
        .build();

// 直接提问——Advisor 自动检索相关知识并注入
String answer = client.prompt()
        .user("公司的退款政策是什么？")
        .call()
        .content();
```
> **需在 pom.xml 中添加依赖**（`QuestionAnswerAdvisor` 所在模块）：2.0.0 起模块名从 `spring-ai-advisors-vector-store` 改为 `spring-ai-vector-store-advisor`（老坐标已不存在）——版本走 `spring-ai-bom`，不写 `<version>`：
>
> ```xml
> <dependency>
>     <groupId>org.springframework.ai</groupId>
>     <artifactId>spring-ai-vector-store-advisor</artifactId>
> </dependency>
> ```

**`QuestionAnswerAdvisor` 构建规格**（`org.springframework.ai.chat.client.advisor.vectorstore`，javap 实证；实现 `BaseAdvisor`）——这张表回答"builder 上每个方法调什么、不调时默认行为是什么"：

静态入口 `QuestionAnswerAdvisor.builder(VectorStore vectorStore)`：`vectorStore` 必填（为 null 直接抛 `IllegalArgumentException`），**没有无参 builder**。

| Builder 方法 | 参数类型 | 不调用时的默认值 | 作用 |
|--------------|---------|-----------------|------|
| `searchRequest(SearchRequest)` | `SearchRequest` | `SearchRequest.builder().build()`（即 topK=4、阈值 0.0） | 控制检索行为，见 §5.3 |
| `promptTemplate(PromptTemplate)` | `PromptTemplate` | 内置默认模板（占位符 `{query}` 与 `{question_answer_context}`） | 自定义"检索结果如何拼进用户消息"的文案 |
| `protectFromBlocking(boolean)` | `boolean` | `false` | 是否把检索调度到非 EventLoop 线程以防阻塞 |
| `scheduler(Scheduler)` | `Scheduler` | `BaseAdvisor.DEFAULT_SCHEDULER` | 执行检索用的 Reactor 调度器 |
| `order(int)` | `int` | `0` | Advisor 在链中的顺序 |

两个公开常量（context 键名）：`QuestionAnswerAdvisor.RETRIEVED_DOCUMENTS = "qa_retrieved_documents"`（检索到的文档列表放入此键）、`QuestionAnswerAdvisor.FILTER_EXPRESSION = "qa_filter_expression"`（检索过滤表达式的键）。§7 的元数据过滤走的就是 `SearchRequest.filterExpression(...)`。

### 5.2 Advisor 内部做了什么

```mermaid
sequenceDiagram
    participant U as 用户
    participant QA as QuestionAnswerAdvisor
    participant VS as VectorStore
    participant L as LLM

    U->>QA: "公司的退款政策是什么？"

    Note over QA: 前置处理
    QA->>VS: similaritySearch("退款政策")
    VS-->>QA: [文档1: 7天无理由退款..., 文档2: 退款流程...]

    Note over QA: 组装增强 Prompt
    QA->>L: System: 基于以下上下文回答问题
    QA->>L: Context: 文档1内容... 文档2内容...
    QA->>L: User: 公司的退款政策是什么？

    L-->>QA: "公司支持7天无理由退款..."
    QA-->>U: "公司支持7天无理由退款..."
```

### 5.3 自定义检索参数

```java
import org.springframework.ai.vectorstore.SearchRequest;

QuestionAnswerAdvisor qaAdvisor = QuestionAnswerAdvisor.builder(vectorStore)
        .searchRequest(SearchRequest.builder()
                .topK(5)              // 检索 Top 5 最相关的文档块
                .similarityThreshold(0.7)  // 相似度阈值（0-1，越高越严格）
                .build())
        .build();

ChatClient client = ChatClient.builder(chatModel)
        .defaultAdvisors(qaAdvisor)
        .build();
```

| 参数 | 作用 | 建议 |
|------|------|------|
| `topK` | 检索多少条结果 | 3-5 条，太多会浪费 Token |
| `similarityThreshold` | 相似度过滤阈值 | 0.6-0.8，太低会引入无关内容 |

**`SearchRequest` 完整规格**（`org.springframework.ai.vectorstore`，javap 实证）——这张表回答"builder 全部方法、默认值与读取侧 getter"：

常量：`SearchRequest.DEFAULT_TOP_K = 4`、`SearchRequest.SIMILARITY_THRESHOLD_ACCEPT_ALL = 0.0`。

| Builder 方法 | 参数类型 | 不调用时的默认值 | 作用 |
|--------------|---------|-----------------|------|
| `query(String)` | `String` | `""`（空串） | 检索查询文本；经 `QuestionAnswerAdvisor` 使用时会自动填入用户消息 |
| `topK(int)` | `int` | `4` | 返回最相似的 K 条 |
| `similarityThreshold(double)` | `double` | `0.0`（接受全部） | 相似度下限，低于该值的结果被丢弃 |
| `similarityThresholdAll()` | 无参 | — | 便捷方法：把阈值设回 0.0，关闭阈值过滤 |
| `filterExpression(String)` | `String` | `null` | 文本 DSL 过滤表达式（如 `category == 'after-sales'`，见 §7） |
| `filterExpression(Filter.Expression)` | `Filter.Expression` | `null` | 类型化过滤表达式（程序化构建，两个重载二选一） |
| `build()` | 无参 | — | 构建不可变的 `SearchRequest` |

读取侧（自定义检索组件时用）：`getQuery()` / `getTopK()` / `getSimilarityThreshold()` / `getFilterExpression()`；`hasFilterExpression()` 判断是否设置了过滤。另有静态方法 `SearchRequest.from(SearchRequest)` 复制一份现有请求再修改。

#### ★ 新手第一层坑：默认参数不报错，但会静默坑你

上面表里的默认值（`topK=4`、阈值 `0.0`）是初学者第一次搭 RAG 最容易踩的坑——坑的特别之处在于**系统全程不报错**，你只看到"回答质量不对劲"，却查不出哪里炸了。以下行为均经本地 2.0.0 jar 实证（javap 读常量 + `SimpleVectorStore` 内存向量库端到端实测）：

**坑一：`similarityThreshold` 默认 0.0 = 完全不过滤，不是"最差也给 0 分"。**
常量名 `SIMILARITY_THRESHOLD_ACCEPT_ALL`（接受全部）已经剧透了语义：阈值 0.0 时，只要向量库里还有文档，**再离谱的问题也照样返回 topK 条**。实测：知识库里只有"退款政策"和"意大利面做法"两篇，用"量子纠缠的实验装置"去查——返回 2 条，排第一的是意大利面，全程无任何警告。接下来就是你的 LLM 拿着意大利面菜谱回答量子纠缠，然后一本正经地编（§8.3 的幻觉由此而来）。
- **判据**：回答张冠李戴、一本正经地胡说，但日志与接口都没有异常 → 十有八九是没设阈值。
- **一句话修复**：`similarityThreshold(0.6)` 起步（本节上方表格的建议区间），再用 §8.3 的 Prompt 约束兜底。

**坑二：`topK` 默认 4 的量级直觉——不是"最多 4 条"，是"只取前 4 条"。**
topK 是"从检索结果里拿相似度最高的 K 条"，不是"库里有 4 条相关就给 4 条"。默认 4 意味着：答案需要的证据若落在相似度排名第 5、第 6 的块里，**它们永远不会进入 Prompt**——同样不报错，只是"恰好没检到"。反过来 topK 设太大（比如 20）会把一堆不相关内容塞进上下文，浪费 Token 还稀释答案（§8.2 的上下文溢出就是这么来的）。
- **判据**：明明库里"有"答案（人工翻库能找到），模型却说不知道 → 先把 topK 从 4 提到 8 再看。
- **一句话修复**：3-8 之间起步试，且与阈值**成对调**——调大 topK 常常要同步调高阈值，否则新捞进来的全是低质量结果。

**坑三（反方向）：阈值设太高 → 检索 0 条，还是不报错。**
实测：同样这个无关查询，把阈值提到 0.9——返回 0 条、无异常。LLM 拿到空上下文，要么老实说"我不知道"（好情况），要么凭训练知识自由发挥（坏情况）。
- **判据**：回答总是"我没有找到相关信息"，或毫无依据地自由发挥 → 阈值可能卡死了所有候选，调低一档再看。
- **一句话修复**：调参期间**先把检索条数打到日志**（`similaritySearch(...)` 返回的 `results.size()`）——条数是 0 还是 K，一秒区分"过滤卡死"与"阈值没设"。


## 6. 完整 RAG 示例

### 6.1 数据摄入（一次性）

```java
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;
import java.util.List;

@Component
public class KnowledgeBaseLoader {

    private final VectorStore vectorStore;

    public KnowledgeBaseLoader(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @PostConstruct
    public void load() {
        // 1. 读取文档
        List<Document> docs = new PagePdfDocumentReader("classpath:docs/product-manual.pdf").get();

        // 2. 分块（Spring AI 2.0.0：构造器弃用，等价改写——参数逐位映射到 builder）
        TokenTextSplitter splitter = TokenTextSplitter.builder()
                .withChunkSize(800)            // 每个 chunk 的目标 token 数
                .withMinChunkSizeChars(100)    // chunk 内段落最小字符数
                .withMinChunkLengthToEmbed(5)  // 短于该长度的 chunk 跳过嵌入
                .withMaxNumChunks(10000)       // 单文档最大 chunk 数
                .withKeepSeparator(true)       // 切分时保留分隔符
                .build();
        List<Document> chunks = splitter.apply(docs);

        // 3. 添加元数据
        chunks.forEach(doc -> {
            doc.getMetadata().put("source", "product-manual.pdf");
            doc.getMetadata().put("category", "product");
        });

        // 4. 存入向量数据库（自动向量化）
        vectorStore.add(chunks);

        System.out.println("知识库加载完成：" + chunks.size() + " 个文档块");
    }
}
```

### 6.2 检索增强（在线）

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.web.bind.annotation.*;

@RestController
public class KnowledgeController {

    private final ChatClient chatClient;

    public KnowledgeController(ChatClient.Builder builder, VectorStore vectorStore) {
        this.chatClient = builder
                .defaultSystem("你是产品知识助手。基于提供的上下文回答用户问题。" +
                        "如果上下文中没有相关信息，明确告知用户你不知道。")
                .defaultAdvisors(
                        QuestionAnswerAdvisor.builder(vectorStore)
                                .searchRequest(SearchRequest.builder()
                                        .topK(5)
                                        .similarityThreshold(0.7)
                                        .build())
                                .build()
                )
                .build();
    }

    @GetMapping("/ask")
    public String ask(@RequestParam String question) {
        return chatClient.prompt()
                .user(question)
                .call()
                .content();
    }
}
```


## 7. 元数据过滤

向量数据库不仅能做语义搜索，还能基于元数据过滤：

```java
// 只在"售后"类别的文档中检索
List<Document> results = vectorStore.similaritySearch(
        SearchRequest.builder()
                .query("退款流程")
                .topK(5)
                .filterExpression("category == 'after-sales'")  // 元数据过滤
                .build()
);
```

这在多租户、多产品线场景中非常重要——不同用户只检索自己有权限的文档。

#### ★ 新手第一层坑：过滤"没生效"——静默空结果，不是报错

先用实测给你吃颗定心丸：**内置分块器不丢元数据**。本地 2.0.0 jar 实测：给父文档挂上 `category` / `source` 元数据再用 `TokenTextSplitter` 切，切出的每个 chunk 都带着父文档的元数据（还自动多出 `chunk_index` / `total_chunks` / `parent_document_id` 三个内置键）——"先加元数据、再分块、再入库"这个顺序是安全的，不用担心拆分丢字段。

真正的坑在**入库之后**：过滤表达式查的是**向量库里存了什么**，不是你 Java 对象上现在挂了什么。下面三种写法里 key 根本没进库，而症状一模一样——检索返回 0 条、无任何异常，LLM 拿着空上下文开始编：

1. **入库之后才加元数据**：`vectorStore.add(chunks)` 执行完再 `doc.getMetadata().put(...)`——你改的是内存对象，库里已落盘的数据不会跟着变；
2. **手工重建 Document 时忘带元数据**：自己 `new Document(文本)` 造的块，父文档的元数据不会自动长出来（§6.1 的顺序是"分块 → 补元数据 → 入库"，照抄别倒序）；
3. **key 拼写错**：入库写 `category`，过滤写 `categoray`。

实测验证（`SimpleVectorStore` 端到端）：`filterExpression("categoray == 'after-sales'")`（拼错的 key）返回 0 条，**不抛任何异常**。

- **判据**：过滤检索返回 0 条，把 `filterExpression(...)` 去掉又能查到结果 → 就是 key 没进库，不是"库里没有相关文档"。
- **一句话修复**：先打印一条入库前的 `doc.getMetadata()` 确认 key 就在里面，再按上面三种情况排查赋值时机与拼写。

> **遇到阻塞？→ [教程 11-企业级架构主干/07-多租户隔离与资源治理]**：多租户 RAG 的数据隔离与权限控制。
> **想深入？→ [教程 15-架构师进阶/08-检索权限与文档级裁剪 §1-§2]**：上面这种"检索完再靠权限筛结果"在生产上是结构性错误（filter-after-retrieve 有三重泄露路径）——权限条件必须与语义查询同构下发，该篇给出威胁模型、Filter DSL 与正确架构。


## 8. RAG 的常见问题与优化

### 8.1 检索质量不够好

| 问题 | 原因 | 解决方案 |
|------|------|---------|
| 检索到无关内容 | 相似度阈值太低 | 提高 `similarityThreshold` |
| 检索不到相关内容 | 分块太大/太小 | 调整 `chunkSize`（`TokenTextSplitter` 无重叠参数） |
| 同义词检索不到 | Embedding 模型不擅长该领域 | 换更好的 Embedding 模型 |
| 跨段落信息丢失 | 分块切断了语义 | 自定义重叠分块或改用语义分块 |

### 8.2 上下文窗口溢出

检索到的文档太多太长，超过了 LLM 的上下文窗口。解决方案：
- 减少 `topK`（少检索几条）
- 用摘要代替原文（先让 LLM 摘要每条，再拼接）
- 分级检索（先检索标题/摘要，再检索完整内容）

> **遇到阻塞？→ [教程 15-架构师进阶/00-上下文工程]**：Token 预算分配、上下文压缩。
> **遇到阻塞？→ [教程 15-架构师进阶/04-高级RAG与AgenticRAG]**：GraphRAG、多跳推理、自适应检索。

### 8.3 幻觉问题

LLM 可能无视检索到的上下文，自己编造答案。缓解策略：
- System Message 中明确要求"只基于上下文回答，不要编造"
- 如果检索结果相似度低，直接回复"我没有找到相关信息"而非强行回答
- 使用结构化输出让 LLM 标注每句话的来源


## 9. 适用场景与不适用场景

### ✅ 适用场景

- 企业知识库问答（产品手册、政策文件、技术文档）
- 客服系统（FAQ 检索 + 对话）
- 法律/医疗/金融等专业领域问答
- 代码库问答
- 个人笔记/知识管理

### ❌ 不适用场景

- 实时数据（用工具调用 API 更合适）
- 需要精确匹配（如订单号查询——用工具查数据库更准确）
- 数据量极小（少于 10 篇文档——直接塞进 Prompt 更简单）
- 数据更新频率极高（频繁重建向量索引成本高）


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **RAG** | 检索私有数据→注入 Prompt→LLM 基于检索结果生成回复 |
| **ETL Pipeline** | 文档读取→分块→向量化→存入向量数据库 |
| **Embedding** | 把文本转为高维向量，语义相近的文本向量距离近 |
| **VectorStore** | 统一的向量数据库抽象，支持 PgVector/Redis/Milvus 等 |
| **QuestionAnswerAdvisor** | 自动完成"检索→注入→生成"的 RAG Advisor |
| **topK + similarityThreshold** | 控制检索结果数量和质量的核心参数 |
| **元数据过滤** | 按类别/权限/租户过滤检索范围 |

### 学完本篇的下钻地图

本篇是全体系 RAG 的基础正本——§1-§9 给你的是"能跑起来的标准管线"。生产上撞到下列信号时，按图去对应深化篇（每条一句话说清"什么时候需要去"）：

| 你撞到的信号 | 去哪深化 |
|--------------|----------|
| `TokenTextSplitter` 切得语义破碎——检索命中了块，答案却拼不完整；想换递归字符/结构感知/父子分块等策略 | [教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor §10.3] |
| 同义词、关键词就是检索不到（纯向量检索的天花板）；想把关键词召回（BM25）与向量召回合并成一路 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3]（重排专项另见 [教程 15-架构师进阶/07-重排序与Rerank工程]） |
| 知识库里的表格、架构图、扫描件怎么都检索不出来 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3.5] |
| "每次提问必检索"不够用——想让 Agent 自己决定要不要检索、检索结果够不够、要不要补捞 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §4.4]（任务级编排与 Deep Research 形态看 §4.6） |
| 说不清"检索质量到底好不好"，调参全靠感觉 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §7] 与 [教程 16-评估与可观测生态/00-Langfuse与Ragas集成] |

一条图上没写的通用规律：**先评估，再优化**——上表任何高级手段，都该在评估指标证明"基础管线确实到顶"之后再上，否则指标不动时，你连该翻上面哪一行都不知道。

### 合上书自测

1. `SearchRequest.builder()` 一个参数都不设时，`topK` 和 `similarityThreshold` 的默认值分别是多少？对应什么检索行为？
2. `TokenTextSplitter.builder()` 的哪个参数控制"短于它的 chunk 跳过嵌入"？它不设置时的默认值是多少？
3. `QuestionAnswerAdvisor.builder(vectorStore)` 不调用 `searchRequest(...)` 时，实际生效的检索参数是什么？`builder(...)` 能不传 `vectorStore` 吗？
4. `similaritySearch(String)` 与 `similaritySearch(SearchRequest)` 两个重载的行为差异是什么？
5. `vectorStore.add(chunks)` 内部会不会做向量化？依据是什么？
6. 为什么"先检索、再用权限筛结果"在生产上是结构性错误？正确做法是什么？
7. 元数据过滤返回 0 条但不报错，你排查的第一步是什么？"key 没进库"的三种常见原因分别是什么？
8. 同一个与知识库无关的查询，阈值 0.0 和阈值 0.9 各返回什么？这两种情况下模型分别会发生什么？

**下一篇**：[06-向量数据库选型](06-向量数据库选型.md) — RAG 的知识库落在哪里：主流向量库的选型矩阵与决策框架（赶进度可先读 §1-§2 与选型结论表）。


> **想深入？→ [教程 15-架构师进阶/04-高级RAG与AgenticRAG]**：GraphRAG 多跳推理、Agentic RAG 自主决策检索。
> **想深入？→ [教程 01-LLM基础与Prompt工程/01-Embedding原理.md]**：Embedding 的数学原理和语义直觉。
