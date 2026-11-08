# RAG 检索增强生成

> **定位**：讲透 RAG（Retrieval Augmented Generation）的完整流程——文档处理、Embedding、向量存储、检索策略、Prompt 增强。**本篇的向量库固定用 Spring AI 自带的内存版 `SimpleVectorStore`**：零部署、零外部组件、重启即清空，把学习成本全部留给 RAG 本身的知识点。读完这篇，你的 Agent 能基于私有知识库回答问题。
>
> **读者画像**：已经掌握 ChatClient、工具调用、记忆管理，需要让 Agent 具备"知识库问答"能力。
>
> **前置阅读**：[04-记忆与会话管理](04-记忆与会话管理.md)。
>
> **与下一篇的分工**：本篇只回答"RAG 这套流程怎么转起来"；要不要换 PgVector / Milvus、怎么选生产向量库，是 [06-向量数据库选型](06-向量数据库选型.md) 的事。学习阶段**不要提前部署任何外部向量库**。


## 1. 为什么需要 RAG

LLM 知识有限——它只知道训练数据中的内容。在企业场景中，用户问的问题通常涉及**私有数据**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    LLM["LLM"] --> U1["公司内部文档<br/>产品手册、政策文件"]
    LLM --> U2["实时数据<br/>今天的库存、最新订单"]
    LLM --> U3["个人数据<br/>我的报销单、我的工单"]
    LLM --> U4["专业领域知识<br/>医疗、法律、金融"]
```

这张图列出模型的"知识盲区"：这些内容不在训练数据里，或者已经过期。

RAG 用四步补上：

1. 私有数据向量化，存入向量库
2. 用户提问时检索相关文档块
3. 把检索结果塞进 Prompt
4. LLM 基于检索结果生成回复

这四步就是 RAG 的全部：不改模型参数，只在推理时动态补上相关知识。

### RAG vs Fine-tuning vs Prompt Stuffing

| 方法 | 原理 | 优势 | 劣势 |
|------|------|------|------|
| **Fine-tuning** | 用私有数据重新训练模型 | 模型"内化"了知识 | 极贵、极慢、更新困难 |
| **Prompt Stuffing** | 把所有数据塞进 Prompt | 简单直接 | 超出上下文窗口限制 |
| **RAG** | 检索相关数据，只塞相关部分到 Prompt | 成本低、实时更新、可控 | 检索质量影响回复质量 |

RAG 是企业级 Agent 的标配方案——**不修改模型，只在推理时动态注入相关知识**。

### 1.1 同一个问题，两种命运

拿本篇后面要反复用的那个问题做样例——"生鲜商品能无理由退款吗"。先看没有 RAG 的系统：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant A as 对话应用
    participant L as LLM

    U->>A: 生鲜商品能无理由退款吗？
    A->>L: 用户问题（没有公司制度可参考）
    L-->>A: 按训练数据里"常见电商政策"编一个
    Note over L: 训练数据里没有这家公司的退款政策：<br/>它只能按"一般情况"推测，<br/>答得像模像样，但可能完全不符
    A-->>U: "生鲜商品一般支持 7 天无理由退款"（错的）
```

同一个问题，经 RAG 检索增强：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant QA as QuestionAnswerAdvisor
    participant E as EmbeddingModel
    participant V as VectorStore
    participant L as LLM

    U->>QA: 生鲜商品能无理由退款吗？
    QA->>E: 把问题向量化
    E-->>QA: float[768]
    QA->>V: similaritySearch(topK=4, 阈值 0.5)
    V-->>QA: [生鲜类商品不支持无理由退款…]
    QA->>L: System（只依据上下文）+ 检索结果 + 问题
    L-->>QA: 不能，生鲜类商品不支持无理由退款
    QA-->>U: 不能；质量问题请在签收后 24 小时内联系客服
```

读图要点：

- **RAG 不改模型，改的是"提问时给它看什么"**：同一个 LLM，第一张图手里只有训练记忆，第二张图手里有公司文档（第 4 步）。
- **检索质量 = 回答质量的上限**：第 3-4 步检索不到，模型拿空上下文，要么说不知道、要么继续编（§5.3 三坑、§8.3）。
- **文档块是"证据"不是"指令"**：System 提示必须约束"只依据上下文"（第 5 步），否则模型可能无视检索结果自由发挥。


## 2. RAG 全流程

RAG 分为两个阶段：**数据摄入**（离线，应用启动时跑一次）和**检索增强**（在线，每次提问都跑）。两个阶段的产物与触发时机完全不同。

> **先建立直觉**：RAG 就像开卷考试——向量库是"能在几毫秒内翻到相关那几页"的索引，LLM 是答题人。索引做得好不好，决定它翻到的是答案页还是隔壁菜谱。

### 2.1 全流程时序：离线灌库 + 在线检索

下面两条时间线看的是"每件东西什么时候被谁加工"——离线是启动时跑一次，在线是每次提问都跑。

**离线阶段：把文档变成可检索的向量（应用启动时执行一次）**

```mermaid
sequenceDiagram
    autonumber
    participant D as 知识文档
    participant S as KnowledgeBaseService
    participant E as EmbeddingModel
    participant V as VectorStore

    D->>S: classpath:knowledge/refund-policy.txt
    S->>S: TextReader 读取 → 整篇 1 个 Document
    S->>S: TokenTextSplitter 切块（chunkSize=300）
    S->>S: 每块补元数据（category=after-sales）
    S->>E: 逐块 embed
    E-->>S: float[768] × N 块
    S->>V: add(chunks)（文本 + 元数据 + 向量）
    V-->>S: 入库完成，可检索
```

这条线回答"文档怎么变成向量"：读取 → 切块 → 补元数据 → 嵌入 → 入库，全部在启动时完成。

**在线阶段：把问题变成向量、捞回证据、交给模型（每次提问执行）**

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant C as KnowledgeController
    participant QA as QuestionAnswerAdvisor
    participant E as EmbeddingModel
    participant V as VectorStore
    participant L as LLM

    U->>C: 生鲜商品能无理由退款吗
    C->>QA: prompt().user(...).call()
    QA->>E: embed(query)
    E-->>QA: float[768]
    QA->>V: similaritySearch(topK=4, 阈值 0.5)
    V-->>QA: 相关块 + score
    QA->>L: System（只依据上下文）+ 检索结果 + 问题
    L-->>QA: 基于文档的回答
    QA-->>C: Answer
    C-->>U: 回答
```

读图四个要点：

- **两次 `embed` 必须是同一个模型**：离线第 5 步和在线第 4 步各嵌入一次，模型不同 = 两个向量空间，检索全错（06 篇 §7.4 坑一）。
- **元数据在离线第 4 步写死进库**：在线过滤（§7）查的是"库里存了什么"，入库后改 Java 对象不会同步。
- **在线第 3-6 步由 Advisor 自动完成**：业务代码只有第 1-2 步；§5 讲的 `QuestionAnswerAdvisor` 就是这三步的实现。
- **在线第 7 步是唯一的"模型调用"**：检索、打分、拼装全是确定性的代码，只有这一步花 Token。

一问自查：如果启动日志没有"知识库加载完成"，在线问答会怎样？（答：向量库是空的，检索永远返回 0 条；模型要么说不知道、要么凭训练记忆编——先修离线阶段。）


## 3. 数据摄入：ETL Pipeline

### 3.1 文档读取

本篇只读**纯文本**——`TextReader` 随核心依赖传递引入（在 `spring-ai-commons` 里），不用额外加任何依赖：

```java
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.document.Document;

// 字符串参数交给 Spring 的 DefaultResourceLoader 解析：classpath:/file: 前缀都可用
List<Document> docs = new TextReader("classpath:knowledge/refund-policy.txt").get();
```

读出来是**一个** `Document`（整篇文本装进去），并自动带上 `source`（来源标识）与 `charset`（字符集，默认 UTF-8）两个元数据键。

要读 PDF 时再加一个依赖：

> **需在 pom.xml 中添加依赖**（PDF 读取）：

```xml
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-pdf-document-reader</artifactId>
</dependency>
```

```java
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;

// PDF 按页拆分：一页一个 Document，并自动写入起止页码与文件名元数据
List<Document> pdfDocs = new PagePdfDocumentReader("classpath:knowledge/manual.pdf").get();
```

**Reader 规格**（`org.springframework.ai.document.DocumentReader`，javap 实证）——统一接口继承 `Supplier<List<Document>>`，只有 `List<Document> get()`（执行读取）与 `default List<Document> read()`（转调 `get()` 的别名）两个方法：

| 实现类 | 构造器（重载清单） | 读取行为与自动写入的元数据 |
|--------|-------------------|---------------------------|
| `TextReader`（`spring-ai-commons`） | `(String 资源路径)`、`(Resource)` | 全文聚合为**一个** `Document`；自动写入 `SOURCE_METADATA` 与 `CHARSET_METADATA`；`setCharset(Charset)` 可改字符集，`getCustomMetadata()` 返回可注入自定义键值的 Map |
| `PagePdfDocumentReader`（`spring-ai-pdf-document-reader`） | `(String)`、`(Resource)`、`(String, PdfDocumentReaderConfig)`、`(Resource, PdfDocumentReaderConfig)` | 每页一个 `Document`；自动写入 `METADATA_START_PAGE_NUMBER` / `METADATA_END_PAGE_NUMBER` / `METADATA_FILE_NAME` |

返回值统一为 `List<Document>`；两个 `get()` 均不声明受检异常——资源缺失等失败以非受检异常抛出，调用处按运行时异常处理。

> **Markdown / HTML / Tika Reader 说明**：BOM 2.0.0 还收录了 `spring-ai-markdown-document-reader`、`spring-ai-jsoup-document-reader`、`spring-ai-tika-document-reader`，但本机仓库未下载对应 jar，本篇不展开其构造器与配置项。要用时先引入依赖、再按 [教程 23-SpringAI2-API基准] 的方法对 jar 做 javap 核对，不要凭记忆写参数。

**为什么本篇从纯文本起步**：PDF 解析本身是另一条知识线（版面识别、页码元数据、扫描件 OCR），对"理解 RAG 流程"没有增量。先用一个你能完全掌控的 `.txt` 把整条管线跑通，换成 PDF 时只改 Reader 这一行——这正是 `DocumentReader` 抽象存在的意义。

### 3.2 文本分块

文档通常很长，不能整个塞进向量库。需要分块（Splitting）：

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

| 切分方式 | 相邻块长什么样 | 单独被检索到时 |
|---------|--------------|---------------|
| 无重叠 | 块1：…虚拟线程是 Java 21 ／ 块2：[没有上文] 的轻量级线程… | 第二块缺主语，读不懂 |
| 有重叠 | 块1：…虚拟线程是 Java 21 的轻量级线程… ／ 块2：Java 21 的轻量级线程，由 JVM 调度… | 相邻块共享上下文，任何一块都能读懂 |

注意：Spring AI 内置的 `TokenTextSplitter` **不提供重叠参数**，上表只是说明重叠策略的价值；真要重叠切分，需要自定义 `DocumentTransformer`。

### 3.3 向量化（Embedding）

分块后的文本需要转化为向量（高维浮点数数组），才能进行相似度搜索：

```java
import org.springframework.ai.embedding.EmbeddingModel;

// Spring AI 自动注入 EmbeddingModel（依赖 spring-ai-starter-model-openai）
@Autowired
EmbeddingModel embeddingModel;

// 单文本向量化
float[] vector = embeddingModel.embed("虚拟线程是 Java 21 的新特性");
// vector.length 由嵌入模型决定：text-embedding-3-small 是 1536，BAAI/bge-m3 是 1024，本地 nomic-embed-text-v1.5 是 768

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
| `float[] embed(Document document)` | `float[]` | 直接向量化一个 `Document` 对象（向量库入库时走的就是它） |
| `List<float[]> embed(List<Document> documents, EmbeddingOptions options, BatchingStrategy batchingStrategy)` | `List<float[]>` | 批量向量化 + 显式选项与分批策略 |
| `EmbeddingResponse embedForResponse(List<String> texts)` | `EmbeddingResponse` | 批量向量化并返回完整响应对象（含每条向量索引） |
| `int dimensions()` | `int` | 该模型的向量维度——校验模型与外部向量库的维度是否一致就用它（本篇 `SimpleVectorStore` 不需要预声明维度） |
| `EmbeddingResponse call(EmbeddingRequest request)` | `EmbeddingResponse` | 底层通用入口（`Model` 接口方法，自动装配路径用它） |

前两个 `embed` 重载是 default 方法；`embed(Document)` 与 `call(...)` 是抽象方法，由具体模型实现（如 OpenAI 的嵌入模型）提供。

**Embedding 的原理**：语义相近的文本，在向量空间中距离也近。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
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

#### 3.3.1 嵌入模型怎么配：聊天和嵌入可以是两家

这是初学者最容易卡住、文档却常常一笔带过的一步：**聊天模型能跑，不等于嵌入模型能跑**。二者是两条独立的通道，供应商也允许不同——

- 你的对话供应商可能只提供 `/chat/completions`，不提供 `/embeddings`；
- 嵌入模型可以本地跑（本篇用 LM Studio），也可以换一家专做向量化的云服务，成本与中文效果各有取舍。

Spring AI 的 OpenAI 兼容模块支持**分开配**：`spring.ai.openai.embedding.*` 下的连接三要素会**覆盖**顶层 `spring.ai.openai.*`，没配的再继承顶层（javap 实证：`OpenAiAutoConfigurationUtil.resolveCommonProperties` 的逐字段回退逻辑）。

| 配置键 | 类型 | 不配时 | 作用 |
|--------|------|--------|------|
| `spring.ai.openai.base-url` | `String` | — | 聊天通道的 OpenAI 兼容前缀（SDK 会在其后拼 `chat/completions`） |
| `spring.ai.openai.api-key` | `String` | — | 聊天通道密钥 |
| `spring.ai.openai.chat.model` | `String` | — | 聊天模型名 |
| `spring.ai.openai.embedding.base-url` | `String` | 继承顶层 `base-url` | 嵌入通道的 OpenAI 兼容前缀（SDK 会在其后拼 `embeddings`，通常要带 `/v1`） |
| `spring.ai.openai.embedding.api-key` | `String` | 继承顶层 `api-key` | 嵌入通道密钥 |
| `spring.ai.openai.embedding.model` | `String` | `text-embedding-ada-002`（Spring AI 2.0.0 常量实测值） | 嵌入模型名——**必须显式配**；默认的 ada-002 在多数本地/第三方服务上并不存在 |
| `spring.ai.openai.embedding.dimensions` | `Integer` | 不填（由模型决定） | 请求模型输出多少维；本模型填 `768`，LM Studio 会忽略该参数，实际长度仍由模型决定 |
| `spring.ai.openai.embedding.timeout` | `Duration` | `60s` | 嵌入请求超时 |
| `spring.ai.openai.embedding.max-retries` | `int` | `3` | 嵌入请求重试次数 |

一篇可运行的配置长这样（聊天走 DeepSeek，嵌入走本机 LM Studio；聊天 key 从环境变量取）：

```yaml
# application.yml
spring:
  ai:
    openai:
      # ---- 聊天通道 ----
      base-url: https://api.deepseek.com        # DeepSeek 的 OpenAI 兼容前缀
      api-key: ${DEEPSEEK_API_KEY}
      chat:
        model: deepseek-v4-flash
        timeout: 600s
      # ---- 嵌入通道：本机 LM Studio，覆盖上面的 base-url / api-key ----
      embedding:
        base-url: http://localhost:1234/v1      # 带 /v1；SDK 会在后面拼 embeddings
        api-key: ""                             # 显式空值 = no-auth；LM Studio 启用了 API Key 就填那个 key
        model: text-embedding-nomic-embed-text-v1.5   # 扁平规范键（javap 实证）；options.* 前缀已废弃勿用
        dimensions: 768                         # 与模型实际维度一致
        timeout: 60s
```

这个模型是 **768 维**，LM Studio 当前上下文 **2048 tokens**；中文文本超过约 2000 字会被静默截断，分块用 §3.2 的 800 或降到 500。启动前用 `curl http://localhost:1234/v1/models` 核对模型 ID。

> 换模型（比如同机的 `text-embedding-bge-large-zh-v1.5`，1024 维）时，同步改 `embedding.model` 和 `dimensions`，旧向量全部作废。
>
> **⚠ 弃用键勿用**：`spring.ai.openai.embedding.options.*`（如 `embedding.options.model`）是 2.0.0 标注 `@Deprecated(forRemoval=true)` 的兼容层（配置元数据 replacement 指向扁平键 `spring.ai.openai.embedding.model`）——旧键经 setter 委托今天仍生效，但进入删除倒计时，新代码一律写扁平键。

**两个坑**：

1. **忘配 `embedding.model`**：会回落到 `text-embedding-ada-002`；LM Studio 还可能忽略这个模型名、直接用已加载的模型返回 768 维——接口成功，但配置是错的。必须显式写模型名。
2. **忘配 `embedding.api-key`**：会继承聊天通道的 key；LM Studio 会忽略，云端会 401。显式写 `api-key: ""`。

**一分钟自检**：

```java
float[] probe = embeddingModel.embed("测试");
System.out.println("嵌入维度 = " + probe.length);
// 预期：768（nomic）；换模型后按新模型维度核对
```

> **一句话记住**：换嵌入模型 = 换向量空间，旧向量全部作废，必须清库重灌。

### 3.4 存入向量库：SimpleVectorStore

> **需在 pom.xml 中添加依赖**（内存向量库 `SimpleVectorStore` 所在模块）：

```xml
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-vector-store</artifactId>
</dependency>
```

最小可用形态只有两行：

```java
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;

// 传入 EmbeddingModel 是必须的：入库时由它把每个 Document 变成向量
VectorStore vectorStore = SimpleVectorStore.builder(embeddingModel).build();

// 一次性写入所有分块：内部逐条做 Embedding，再连原文与元数据存进进程内的 Map
vectorStore.add(chunks);
```

就这么多——没有连接串、没有 Docker、没有建表语句。数据活在 JVM 堆里，**应用一停就没了**；这对学习反而是优点：每次启动都是干净状态，不会有历史脏数据干扰你观察参数效果。

它为什么不用任何配置就能工作、以及它到底怎么检索，是下一节的正题。


## 4. 向量库：学习阶段就用内存版

### 4.1 为什么是 SimpleVectorStore

`SimpleVectorStore` 是 Spring AI 官方的**进程内向量库**：一个 `ConcurrentHashMap` 存"文档 id → 文本 + 元数据 + 向量"，检索时做全量余弦相似度扫描。它没有索引、没有持久化、不跨进程——但对你现在要学的东西（分块、嵌入、topK、阈值、过滤、注入 Prompt），**每一环都真实参与，没有一环被省掉**。

| 维度 | `SimpleVectorStore`（本篇） | 生产向量库（06 篇） |
|------|----------------------------|---------------------|
| 部署成本 | 0（一个 Java 对象） | 需要服务/扩展/容器 |
| 数据位置 | JVM 堆内存 | 独立存储 |
| 检索方式 | 全量精确扫描（O(N)） | ANN 近似索引（HNSW/IVF 等） |
| 重启后 | 清空（可选 save/load 快照） | 持久化 |
| 多实例共享 | 不支持 | 支持 |
| 适合规模 | 学习、原型、几千到几万块 | 百万级以上、多租户、高可用 |
| 维度声明 | 不需要（按向量实际长度存） | 建表 / 建集合时按模型维度声明 |

学习阶段 vs 生产向量库的启动路径：

```mermaid
sequenceDiagram
    autonumber
    participant S as 应用启动
    participant M as SimpleVectorStore
    participant P as PgVector

    alt 学习阶段
        S->>M: SimpleVectorStore.builder(embeddingModel).build()
        M-->>S: 就绪（0 外部依赖）
    else 生产阶段
        S->>P: 连接 PgVector 服务
        P-->>S: 建表 / 建索引 / 校验维度
    end
```

这张图回答"为什么学习阶段用内存版"：省掉的不是功能，而是连接、建表、运维这一整段启动路径；RAG 的每一环仍然真实参与。

**学习阶段唯一要守的纪律**：业务代码只依赖 `VectorStore` 接口，不依赖 `SimpleVectorStore` 的具体行为（唯一例外是 §4.5 的快照读写——那是学习期的加速手段，换库时一并删掉即可）。等你把整条 RAG 管线跑顺，换生产库时改的是依赖 + 一个 `@Bean`，业务代码一行不动（这点在 06 篇 §5 有完整演示）。

生产向量库长什么样，这里只留一张路标表，**现在一个都不用装**：

| 向量库 | 典型部署 | 什么时候考虑 |
|--------|---------|-------------|
| **PgVector** | PostgreSQL 扩展 | 已有 PG，想零新增组件 |
| **Redis** | 独立/云 Redis | 已有 Redis，要低延迟 |
| **Chroma** | 本地/Docker | 开发调试（但它仍比内存版重） |
| **Milvus** | 独立集群 | 大规模生产、亿级向量 |
| **Pinecone** | 云托管 | 不想运维、按量付费 |
| **MongoDB Atlas** | 云托管 | 已有 MongoDB |

> **遇到阻塞？→ [教程 00-Agent基础与核心/06-向量数据库选型](06-向量数据库选型.md)**：五库全面对比、决策树、零代码切换与调优。

### 4.2 装配：自己声明 Bean（没有自动配置）

这里有一个必须知道的差异：**多数外部向量库有 starter 自动配置，`SimpleVectorStore` 没有**。Spring AI 2.0.0 本地全部 jar 扫描不到 `SimpleVectorStoreAutoConfiguration`——它只提供类，不替你建 Bean。所以必须自己声明：

```java
package config;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class VectorStoreConfig {

    /**
     * 进程内向量库：数据只活在本 JVM 堆里，重启即清空。
     * 返回具体类型 SimpleVectorStore，是为了让需要 save/load 快照的组件能直接注入；
     * QuestionAnswerAdvisor 等只依赖 VectorStore 接口的组件照样能拿到它。
     */
    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) {
        // EmbeddingModel 由 spring-ai-starter-model-openai 自动配置提供
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
```

三问答清楚这段代码：

1. **它是干什么的**——把"文本 → 向量 → 可检索"这件事收进一个 Spring Bean，业务代码只认 `VectorStore` 接口。
2. **为什么此刻需要**——§3.4 的 `add(chunks)` 与 §5 的 `QuestionAnswerAdvisor` 都要求容器里有一个 `VectorStore` Bean；没有它，应用启动时注入失败。
3. **为什么这么写**——`builder(EmbeddingModel)` 的模型参数必填（检索时要用它把查询也向量化，且必须与入库用的是**同一个模型**）；返回具体类型 `SimpleVectorStore` 是给 §4.5 的 `save/load` 留口子。

> **为什么不能靠自动配置**：自动配置需要知道用哪家、连哪里、维度多少——这些都是外部向量库才有的信息。`SimpleVectorStore` 没有外部依赖，Spring AI 把"建不建、怎么建"的决定权留给了你。

### 4.3 方法规格

**`SimpleVectorStore` 公开 API**（`org.springframework.ai.vectorstore`，javap 实证；`add / similaritySearch / delete` 三个核心方法声明在父接口 `VectorStore` / `VectorStoreRetriever` 上）：

| 方法签名 | 返回值 | 行为 |
|----------|--------|------|
| `static SimpleVectorStore.SimpleVectorStoreBuilder builder(EmbeddingModel)` | Builder | 唯一创建入口；模型必填，为 null 直接抛异常 |
| `builder.observationRegistry(ObservationRegistry)` | Builder | 绑定观测注册表（接 Micrometer 时用） |
| `builder.customObservationConvention(VectorStoreObservationConvention)` | Builder | 自定义向量库观测约定 |
| `builder.batchingStrategy(BatchingStrategy)` | Builder | 批量嵌入的分批策略 |
| `builder.build()` | `SimpleVectorStore` | 构建实例（返回具体类型，可协变赋给 `VectorStore`） |
| `void add(List<Document>)` | `void` | 写入：非 null、非空、**仅文本**文档；逐条调 `embeddingModel.embed(document)` 后按 `Document.getId()` 存入 Map |
| `void accept(List<Document>)` | `void` | default 方法，直接转调 `add`（`VectorStore` 继承自 `DocumentWriter`） |
| `void write(List<Document>)` | `void` | default 方法，转调 `accept`——三个名字最终都落到 `add` |
| `List<Document> similaritySearch(SearchRequest)` | `List<Document>` | 检索主入口：余弦相似度、阈值过滤、降序、取 topK（详见 §4.4） |
| `List<Document> similaritySearch(String)` | `List<Document>` | default 便捷重载，等价于 `SearchRequest.builder().query(q).build()`（topK=4、阈值 0.0、无过滤） |
| `void delete(List<String>)` | `void` | 按**文档 id** 批量删除；id 不存在时静默跳过 |
| `void delete(Filter.Expression)` | `void` | 按**过滤表达式**删除（如"删掉 source==旧手册的所有块"） |
| `void delete(String)` | `void` | default 方法，参数是**过滤表达式字符串**，不是文档 id（内部构造 `SearchRequest.filterExpression(...)` 后转调上一行） |
| `void save(File)` | `void` | 把整个库（含向量）序列化成 JSON 快照落盘 |
| `void load(File)` | `void` | 从 JSON 快照恢复——**整体替换**当前库内容 |
| `void load(Resource)` | `void` | 从 classpath/文件资源恢复，同样整体替换 |
| `String getName()` | `String` | default 方法，返回实现类简单名（此实现即 `SimpleVectorStore`） |

四个易错点，都是 javap 实证：

- **`add` 的空串/空表行为**：传 `null` 抛 `NullPointerException`，传空 `List` 抛 `IllegalArgumentException`（消息 "Documents list cannot be empty"）——不是静默跳过。
- **同 id 覆盖**：写入按 `Document.getId()` 放进 Map，重复 id 是**覆盖**而非追加。默认 `Document` 用 `RandomIdGenerator`（UUID）生成 id，所以"同一份文档重灌两次"会得到两套不同 id 的块——库里看起来就是双份（§4.5 专门讲怎么防）。
- **`delete(String)` 不是按 id 删**：想按 id 删必须用 `delete(List.of(id))`；`delete("source == 'old.pdf'")` 才是过滤删除。
- **只收文本**：`add` 会先校验文档类型，含 `Media`（图片、音频等）的文档直接抛 `IllegalArgumentException`——`SimpleVectorStore` 不做多模态向量。

### 4.4 一次检索发生了什么

`similaritySearch` 没有魔法，全部动作可以拆成两段看：先编码查询并召回打分，再按阈值排序截断。

一次检索的完整动作，按时间顺序拆开：

```mermaid
sequenceDiagram
    autonumber
    participant A as 应用
    participant E as EmbeddingModel
    participant V as SimpleVectorStore
    participant D as 文档 Map

    A->>E: embed("退款政策是什么")
    E-->>A: 查询向量 float[768]
    A->>V: similaritySearch(SearchRequest)
    loop 遍历每个文档
        V->>D: 读文档向量 + 元数据
        V->>V: 元数据过滤不匹配 → 丢弃
        V->>V: 匹配 → 计算余弦相似度 score
    end
    V->>V: 阈值过滤（score >= threshold）
    V->>V: 按 score 降序，取 topK
    V-->>A: List⟨Document⟩（含 score）
```

这张图回答"一次检索到底做了什么"：元数据过滤在打分**之前**、阈值在打分**之后**、排序截断在最后；三个环节任何一环参数不对，返回的条数和质量都会变（§5.3 三坑）。

**行为规格**（反编译 `doSimilaritySearch` 逐行实证）：

| 环节 | 真实行为 | 初学者容易误以为 |
|------|---------|------------------|
| 相似度度量 | **余弦相似度**（`EmbeddingMath.cosineSimilarity`），取值 -1~1，实践中常用文档多在 0~1 | "距离越小越相似"（那是距离度量，不是相似度） |
| 元数据过滤 | 在**打分之前**先按 `Filter.Expression` 筛掉不匹配的块 | "先检索再过滤" |
| 阈值 | 保留 `score >= similarityThreshold`（含等于） | "阈值是距离上限" |
| 排序 | 按 score **降序**（最相似排第一） | — |
| 截断 | 取排序后的前 `topK` 条 | "库里有多少相关就给多少" |
| 复杂度 | 每个查询扫全库：O(N × d)，N=块数、d=维度；无 ANN 索引 | "向量库都很快" |
| 线程安全 | 底层 `ConcurrentHashMap`，读写并发安全 | — |

**容量直觉**（决定你什么时候必须换库）：向量本身占 `N × d × 4` 字节，外加原文与元数据的开销。以 1024 维为例，1 万块约 40 MB（向量部分），10 万块约 400 MB——学习与原型的舒适区在**几千到几万块**；再往上，堆内存和 O(N) 扫描都会开始顶天花板（§4.6）。

### 4.5 可选：让内存库跨重启保留（save/load）

内存库默认"重启即清空"。如果你不想每次启动都重新调嵌入 API（费时、费钱、费额度），可以让它落一个 JSON 快照。

> **读法提示**：本节是**可选升级**。只想要最小可用版，跳过本节直接看 §6.2；要让数据跨重启保留，把 §6.2 的 `KnowledgeBaseService` 换成下面这份（类名相同，是同一个类的演化，不是两个类）。

```java
package service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.List;

@Component
public class KnowledgeBaseService {

    private final SimpleVectorStore vectorStore;

    // 快照放在工作目录下的 data/ 里；父目录必须先存在，否则 save 会失败
    private final File snapshot = new File("data/vector-store.json");

    public KnowledgeBaseService(SimpleVectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @PostConstruct
    public void loadOrIngest() {
        // 有快照：直接恢复（向量一并恢复，不再调嵌入 API）
        if (snapshot.exists()) {
            vectorStore.load(snapshot);
            System.out.println("已从快照恢复向量库：" + snapshot.getAbsolutePath());
            return;
        }
        // 没快照：走一遍摄入管线
        List<Document> docs = new TextReader("classpath:knowledge/refund-policy.txt").get();
        List<Document> chunks = TokenTextSplitter.builder()
                .withChunkSize(300)
                .build()
                .apply(docs);
        chunks.forEach(doc -> doc.getMetadata().put("category", "after-sales"));
        vectorStore.add(chunks);
        System.out.println("知识库加载完成：" + chunks.size() + " 个文档块");
    }

    @PreDestroy
    public void saveSnapshot() {
        // 应用关闭时落盘；父目录不存在就先建出来（纯文件名时父目录为 null，要判空）
        File parent = snapshot.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        vectorStore.save(snapshot);
        System.out.println("向量库快照已保存：" + snapshot.getAbsolutePath());
    }
}
```

**`save/load` 的真实语义**（javap 实证）：

- `save(File)` 把内部 Map 用 Jackson 序列化成**带缩进的 JSON**（向量数组也在里面），文件不存在会自动创建；**父目录不存在**则抛运行时异常（所以上面先 `mkdirs()`）。
- `load(File)` 读回 JSON 后**整体替换**内部 Map——不是合并。先 `add` 再 `load`，之前加的数据会被清掉。
- 快照里存了向量，所以恢复时**不再调用嵌入 API**；这也意味着**快照绑定嵌入模型**——换模型后：维度不同（如 768→1024）时，查询直接在 `cosineSimilarity` 抛 `IllegalArgumentException: Vectors lengths must be equal`；维度相同但模型不同时，分数没有可比性，检索结果全错。

**★ 新手第一层坑：快照 + 重新摄入 = 库里双份**

`load()` 之后如果你又跑了一遍"读取 → 分块 → add"，由于默认 `Document` id 是随机 UUID，新块和旧块的 id 不同——Map 里就会出现两份内容相同、id 不同的块。症状是模型回答开始重复、topK 里一半是重复证据，而日志一切正常。

三条修复路径，按学习阶段推荐度排序：

1. **二选一，不要都做**：有快照就 `return`，没快照才摄入（上面代码就是这么写的）；
2. **固定 id**：用 `Document.builder().id(稳定哈希).text(...)` 让同一块每次生成同一个 id，`add` 时自然覆盖；
3. **先删后加**：`vectorStore.delete("source == 'refund-policy.txt'")` 再 `add`，实现"按来源整体替换"的幂等重灌。

### 4.6 什么时候必须换掉它

`SimpleVectorStore` 的边界很清晰，撞到下面任意一条，就该去 06 篇选生产库了：

| 信号 | 为什么内存版扛不住 |
|------|--------------------|
| 块数到几十万、上百万 | 向量占满堆内存，O(N) 扫描单次查询变慢 |
| 需要多实例/水平扩容 | 每个 JVM 一份数据，实例之间不共享 |
| 需要重启不丢、故障恢复 | 只能靠 JSON 快照，且是整库重写 |
| 需要按租户/权限强隔离 | 只有一个 Map，隔离只能靠过滤表达式自觉 |
| 需要 ANN 索引、混合检索、稀疏向量 | 内存版只做全量余弦扫描 |

在这些条件出现之前，**不要为了"像生产"而提前引入外部组件**——那会把你要学的 RAG 知识点淹没在环境问题里。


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
> **需在 pom.xml 中添加依赖**（`QuestionAnswerAdvisor` 所在模块）：2.0.0 起模块名从 `spring-ai-advisors-vector-store` 改为 `spring-ai-vector-store-advisor`（老坐标已不存在）——版本走 `spring-ai-bom`，不写 `<version>`。该模块会传递引入 `spring-ai-vector-store`（§3.4 已显式加过的，不必重复）：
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
| `protectFromBlocking(boolean)` | `boolean` | **不调用 ≠ 传 false**（见下方注） | 是否把检索调度到 `boundedElastic` 线程以防阻塞 |
| `scheduler(Scheduler)` | `Scheduler` | 构造器回落到 `BaseAdvisor.DEFAULT_SCHEDULER`（`Schedulers.boundedElastic()`） | 执行检索用的 Reactor 调度器 |
| `order(int)` | `int` | `0` | Advisor 在链中的顺序 |

> **调度器的反直觉默认值（javap 实证）**：build 时若 `scheduler` 字段为 null，构造器会回落到 `BaseAdvisor.DEFAULT_SCHEDULER` = `Schedulers.boundedElastic()`——**默认就是"防阻塞"的**。而显式调用 `protectFromBlocking(false)` 会把调度器换成 `Schedulers.immediate()`，反而变成"就在当前线程执行检索"。所以在 WebFlux 的流式链路里：**不写（默认保护）或写 `true` 都行，千万不要手滑写 `false`**。`protectFromBlocking(true)` 与不写的效果相同。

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

这张图是 QuestionAnswerAdvisor 在内部替你做掉的三件事：检索、拼上下文、把问题一起交给 LLM。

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

上面表里的默认值（`topK=4`、阈值 `0.0`）是初学者第一次搭 RAG 最容易踩的坑——坑的特别之处在于**系统全程不报错**，你只看到"回答质量不对劲"，却查不出哪里炸了。以下行为均经本地 2.0.0 jar 实证（javap 读常量 + `SimpleVectorStore` 端到端实测）：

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

### 6.1 准备：配置 + 知识文件

配置就是 §3.3.1 那份（聊天 + 嵌入分开配）。知识文件放进 `src/main/resources/knowledge/refund-policy.txt`，内容随便写几段售后政策即可——**用纯文本，是为了让你把注意力放在 RAG 流程上，而不是文件格式解析上**。

```text
# src/main/resources/knowledge/refund-policy.txt

退款政策

1. 签收后 7 天内，商品未使用且包装完好，支持无理由退款。
2. 生鲜类商品不支持无理由退款，质量问题请在签收后 24 小时内联系客服。
3. 退款申请提交后，1-3 个工作日审核，审核通过后 3-7 个工作日退回原支付账户。
4. 定制类商品（刻字、改尺寸）一经制作不支持退款，下单前请确认尺寸与文案。
5. 使用优惠券的订单，退款金额按实际支付金额计算，优惠券不退回。

售后流程

1. 用户在订单详情页点击"申请售后"，选择问题类型（仅退款 / 退货退款 / 换货）。
2. 客服在 24 小时内响应，确认问题类型与责任归属。
3. 退货退款需在审核通过后 7 天内寄回商品，超时申请自动关闭。
4. 换货商品由仓库在 48 小时内发出，物流单号会通过短信通知。

运费说明

1. 质量问题导致的退换货，往返运费由平台承担。
2. 无理由退货，寄回运费由用户承担；订单满 99 元可使用运费险。
3. 生鲜类商品的质量问题需提供开箱照片或视频，否则无法判定责任。

客服时间

在线客服每日 9:00-22:00 在线；非工作时间可留言，次日 12:00 前回复。
```

### 6.2 数据摄入（应用启动时执行一次）

> 这一版是**最小可用版**（不带快照）：每次启动都重新摄入。要让数据跨重启保留，见 §4.5。

```java
package service;

import jakarta.annotation.PostConstruct;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
public class KnowledgeBaseService {

    private final VectorStore vectorStore;

    public KnowledgeBaseService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @PostConstruct
    public void load() {
        // 1. 读取纯文本：整篇装进一个 Document
        List<Document> docs = new TextReader("classpath:knowledge/refund-policy.txt").get();

        // 2. 分块：小文件设 300 token 一块就够，块太大相似度会被稀释
        TokenTextSplitter splitter = TokenTextSplitter.builder()
                .withChunkSize(300)            // 每块目标 token 数
                .withMinChunkSizeChars(50)     // 块内段落最小字符数
                .withMinChunkLengthToEmbed(5)  // 太短的块直接跳过嵌入
                .withMaxNumChunks(1000)        // 单文档最大块数
                .withKeepSeparator(true)       // 保留换行等分隔符，语义更完整
                .build();
        List<Document> chunks = splitter.apply(docs);

        // 3. 补元数据：必须在 add 之前——入库后改内存对象，库里不会跟着变（§7）
        chunks.forEach(doc -> {
            doc.getMetadata().put("source", "refund-policy.txt");
            doc.getMetadata().put("category", "after-sales");
        });

        // 4. 入库：内部逐块调 EmbeddingModel，再连同原文与元数据放进进程内 Map
        vectorStore.add(chunks);

        System.out.println("知识库加载完成：" + chunks.size() + " 个文档块");
    }
}
```

> **为什么用 `@PostConstruct`**：摄入要在应用开始接请求之前完成。嵌入调用是阻塞 HTTP，但这里发生在启动线程、不在 EventLoop 上，是安全的。代价是**配置错会启动失败**——这反而是好事，比"跑起来后每次提问都 500"更早暴露问题。

### 6.3 检索增强（在线）

```java
package controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/rag")
public class KnowledgeController {

    private final ChatClient chatClient;

    public KnowledgeController(ChatClient.Builder builder, VectorStore vectorStore) {
        this.chatClient = builder
                // 系统提示词负责"只依据上下文"的边界，Advisor 负责把上下文递进来
                .defaultSystem("你是售后知识助手。只根据提供的上下文回答；" +
                        "上下文里没有的信息，直接回答不知道，不要编造。")
                .defaultAdvisors(
                        QuestionAnswerAdvisor.builder(vectorStore)
                                .searchRequest(SearchRequest.builder()
                                        .topK(4)                    // 取 4 条证据
                                        .similarityThreshold(0.5)   // 低于 0.5 的块不进 Prompt
                                        .build())
                                .build())
                .build();
    }

    // 同步版：调用方等完整答案
    @GetMapping("/ask")
    public String ask(@RequestParam String question) {
        return chatClient.prompt().user(question).call().content();
    }

    // 流式版：WebFlux 下推荐用这个，用户能边生成边看
    @GetMapping(value = "/ask-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> askStream(@RequestParam String question) {
        // 检索仍由 Advisor 完成；流式链路里它默认跑在 boundedElastic，不堵 EventLoop
        return chatClient.prompt().user(question).stream().content();
    }
}
```

> **挂在哪一层很重要**：上面把 RAG Advisor 挂在"知识问答专用"的 `ChatClient` 上。如果挂到全局 `ChatClient`，连"你好"这类闲聊都会先触发一次检索——多花一次嵌入调用，还可能把无关文档塞进上下文让模型答偏。按场景建多个 `ChatClient`，或者在单次请求上用 `.advisors(...)` 动态挂（`ChatClientRequestSpec` 有 `advisors(Advisor...)` 重载，javap 实证），都比全局一刀切更稳。

### 6.4 跑起来看什么

**启动日志**——知识库摄入成功会看到块数（示例文本约 600 字，`chunkSize=300` 时通常切成 2 块；你的文本更长，数字会更大）：

```text
知识库加载完成：2 个文档块
```

**同步问答**（`-G` + `--data-urlencode` 负责把中文参数正确编码）：

```bash
curl -G "http://localhost:8080/rag/ask" --data-urlencode "question=生鲜商品能无理由退款吗"
```

预期回答（措辞会变，但事实必须来自知识文件）：

```text
不能。生鲜类商品不支持无理由退款；如果是质量问题，请在签收后 24 小时内联系客服。
```

**流式问答**：

```bash
curl -N -G "http://localhost:8080/rag/ask-stream" --data-urlencode "question=退款多久能到账"
```

预期逐帧输出（帧的切分位置由模型决定，下面只是示意）：

```text
data:退款申请提交后
data:1-3 个工作日审核
data:审核通过后 3-7 个工作日退回原支付账户
```

> **阈值的分数区间是模型相关的**：这里用 `0.5` 是因为本地 `nomic-embed-text-v1.5`、云端 `BAAI/bge-m3` 与 OpenAI 的 `text-embedding-*` 分数分布各不相同——同一个 0.5，在 A 模型上可能筛掉一半相关内容，在 B 模型上可能什么都筛不掉。§5.3 的 0.6-0.8 只是通用起点，换模型后用"打印检索条数"的办法重新标定——先不设阈值，打印 topK 的 score 分布，再定 `similarityThreshold`。

**看不到效果时按这个顺序排查**：

1. 启动日志有没有"知识库加载完成"——没有就是摄入阶段挂了（多半是嵌入配置，看 §3.3.1 的两个坑）；
2. 回答张冠李戴 → 阈值太低或没设（§5.3 坑一）；
3. 回答"不知道"但库里有答案 → topK 太小或阈值太高（§5.3 坑二/坑三）；把 `similaritySearch(...).size()` 打到日志，先看检索到底返回了几条。


## 7. 元数据过滤

向量库不仅能做语义搜索，还能基于元数据过滤：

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

过滤发生在打分之前的顺序：

```mermaid
sequenceDiagram
    autonumber
    participant A as 应用
    participant V as VectorStore

    A->>V: similaritySearch(query, filter: tenant = A)
    V->>V: 先按 tenant 过滤候选（不匹配的直接跳过）
    V->>V: 只对剩余候选算相似度
    V-->>A: 属于租户 A 的 topK
```

这张图回答"过滤为什么要放进检索参数"：过滤在打分之前生效，既不浪费算力，也不会把别的租户的文档捞进来；如果先检索再用权限筛结果，就是篇末说的结构性错误。

这在多租户、多产品线场景中非常重要——不同用户只检索自己有权限的文档。

`SimpleVectorStore` 的过滤是**在内存里逐条求值**的，支持完整表达式集（javap 实证 `Filter.ExpressionType` 共 13 种）：`AND` / `OR` / `NOT` / `EQ` / `NE` / `GT` / `GTE` / `LT` / `LTE` / `IN` / `NIN` / `ISNULL` / `ISNOTNULL`。表达式语法是全库统一的 Filter DSL，换库通常只改配置；但个别生产向量库不一定支持全部算子，上生产前按 06 篇 §5 的对照表确认。

#### ★ 新手第一层坑：过滤"没生效"——静默空结果，不是报错

先用实测给你吃颗定心丸：**内置分块器不丢元数据**。本地 2.0.0 jar 实测：给父文档挂上 `category` / `source` 元数据再用 `TokenTextSplitter` 切，切出的每个 chunk 都带着父文档的元数据（还自动多出 `chunk_index` / `total_chunks` / `parent_document_id` 三个内置键）——"先加元数据、再分块、再入库"这个顺序是安全的，不用担心拆分丢字段。

真正的坑在**入库之后**：过滤表达式查的是**向量库里存了什么**，不是你 Java 对象上现在挂了什么。下面三种写法里 key 根本没进库，而症状一模一样——检索返回 0 条、无任何异常，LLM 拿着空上下文开始编：

1. **入库之后才加元数据**：`vectorStore.add(chunks)` 执行完再 `doc.getMetadata().put(...)`——你改的是内存对象，库里已落盘的数据不会跟着变；
2. **手工重建 Document 时忘带元数据**：自己 `new Document(文本)` 造的块，父文档的元数据不会自动长出来（§6.2 的顺序是"分块 → 补元数据 → 入库"，照抄别倒序）；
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

> **内存版的额外一条**：`SimpleVectorStore` 每次重启都重新嵌入，所以"改 `chunkSize` → 重启 → 立刻看效果"的调参循环很快；一旦你用了 §4.5 的快照，改分块策略后**必须删掉旧快照**，否则加载的是旧分块，调参看起来完全没反应。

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
| **ETL Pipeline** | 文档读取→分块→向量化→存入向量库 |
| **Embedding** | 把文本转为高维向量，语义相近的文本向量距离近 |
| **VectorStore** | 统一的向量库抽象：`add` / `similaritySearch` / `delete` |
| **SimpleVectorStore** | 学习阶段的内存实现：零部署、全量余弦扫描、重启即清空、可选 JSON 快照 |
| **QuestionAnswerAdvisor** | 自动完成"检索→注入→生成"的 RAG Advisor |
| **topK + similarityThreshold** | 控制检索结果数量和质量的核心参数 |
| **元数据过滤** | 按类别/权限/租户过滤检索范围 |

### 学完本篇的下钻地图

本篇是全体系 RAG 的基础正本——§1-§9 给你的是"能跑起来的标准管线"。生产上撞到下列信号时，按图去对应深化篇（每条一句话说清"什么时候需要去"）：

| 你撞到的信号 | 去哪深化 |
|--------------|----------|
| 想换掉内存库：数据量上来了、要多实例共享、要持久化与高可用 | [教程 00-Agent基础与核心/06-向量数据库选型](06-向量数据库选型.md) |
| `TokenTextSplitter` 切得语义破碎——检索命中了块，答案却拼不完整；想换递归字符/结构感知/父子分块等策略 | [教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor §10.3] |
| 同义词、关键词就是检索不到（纯向量检索的天花板）；想把关键词召回（BM25）与向量召回合并成一路 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3]（重排专项另见 [教程 15-架构师进阶/07-重排序与Rerank工程]） |
| 知识库里的表格、架构图、扫描件怎么都检索不出来 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3.5] |
| "每次提问必检索"不够用——想让 Agent 自己决定要不要检索、检索结果够不够、要不要补捞 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §4.4]（任务级编排与 Deep Research 形态看 §4.6） |
| 说不清"检索质量到底好不好"，调参全靠感觉 | [教程 15-架构师进阶/04-高级RAG与AgenticRAG §7] 与 [教程 16-评估与可观测生态/00-Langfuse与Ragas集成] |

一条图上没写的通用规律：**先评估，再优化**——上表任何高级手段，都该在评估指标证明"基础管线确实到顶"之后再上，否则指标不动时，你连该翻上面哪一行都不知道。

### 合上书自测

1. `SearchRequest.builder()` 一个参数都不设时，`topK` 和 `similarityThreshold` 的默认值分别是多少？`similaritySearch(String)` 与 `similaritySearch(SearchRequest)` 的行为差异是什么？
2. `TokenTextSplitter.builder()` 的哪个参数控制"短于它的 chunk 跳过嵌入"？它不设置时的默认值是多少？
3. `QuestionAnswerAdvisor.builder(vectorStore)` 不调用 `searchRequest(...)` 时，实际生效的检索参数是什么？`builder(...)` 能不传 `vectorStore` 吗？
4. `vectorStore.add(chunks)` 内部会不会做向量化？写入时按什么键去重/覆盖？
5. 为什么 `SimpleVectorStore` 必须自己声明 `@Bean`，而 PgVector 这类 starter 不用？
6. `SimpleVectorStore` 重启后数据还在吗？`save` / `load` 的真实语义是什么？`load` 之后再跑一遍摄入会发生什么？
7. `SimpleVectorStore` 一次检索的时间复杂度是多少？撞到什么信号就该换生产向量库？
8. 聊天用 A 家、嵌入用 B 家时，哪些配置键会覆盖顶层 `spring.ai.openai.*`？嵌入模型名不配时会回落到哪个默认模型，为什么在 LM Studio 上可能"看起来能跑"？
9. 为什么"先检索、再用权限筛结果"在生产上是结构性错误？正确做法是什么？
10. 元数据过滤返回 0 条但不报错，你排查的第一步是什么？"key 没进库"的三种常见原因分别是什么？
11. 同一个与知识库无关的查询，阈值 0.0 和阈值 0.9 各返回什么？这两种情况下模型分别会发生什么？

**下一篇**：[06-向量数据库选型](06-向量数据库选型.md) — RAG 的知识库落在哪里：主流向量库的选型矩阵与决策框架（赶进度可先读 §1-§2 与选型结论表；**学习阶段读完结论就可以回来继续用内存版**）。


> **想深入？→ [教程 15-架构师进阶/04-高级RAG与AgenticRAG]**：GraphRAG 多跳推理、Agentic RAG 自主决策检索。
> **想深入？→ [教程 01-LLM基础与Prompt工程/01-Embedding原理.md]**：Embedding 的数学原理和语义直觉。
