# RAG 基础：摄取管道

> **定位**：本篇讲 RAG 的索引侧（离线）——Document 怎么加载与解析、切分算法每一刀怎么落、嵌入模型怎么选（含中文离线方案）、向量怎么写进存储，整条 ETL 管道一次打通。本篇另给加载器族规格、切分策略选型、嵌入批处理与限流、以及索引写入幂等的三种解法。读者画像：已掌握 02/03 篇的开发者。前置阅读：[教程 27-LangChain4j框架/02-消息模型与ChatModel内核]（ChatModel 已会用）。检索侧（在线）在下一篇 [教程 27-LangChain4j框架/08-RAG进阶：检索编排]。所有签名以本地 jar javap 实证为准。

## 1. 地图：两阶段三形态

LangChain4j 把 RAG 分成**索引（离线）与检索（在线）**两个阶段、三种形态——先认全地图，07 篇走索引阶段，08 篇走检索阶段：

| 形态 | 一句话 | 核心入口 | 版本线 |
|---|---|---|---|
| Easy RAG | 指个目录全自动（Tika 解析 + 300/30 切分 + 本地 ONNX 嵌入 + 内存库） | `langchain4j-easy-rag` + `EmbeddingStoreIngestor` | beta32 |
| Naive RAG | 手配一个检索器，每问必检索 | `AiServices.contentRetriever(...)` | 稳定 1.22.0 |
| Advanced RAG | 五组件可插拔管线 | `DefaultRetrievalAugmentor.builder()` | 稳定 1.22.0 |

**先立核心转念**：直觉上"RAG = 调个向量库"，但 LangChain4j 的世界观是"**RAG 是一条五组件管线，向量库只是其中一个组件的默认实现**"——查询改写、路由、检索、聚合、注入每一步都可插拔。理解了这一点，"为什么我的 RAG 答非所问"就有了一张组件级的排障地图（08 篇）。口诀：**"索引五步走，检索五组件。"**

索引阶段的五步（本篇的行进路线）：**加载 → 解析 → 切分 → 嵌入 → 入库**——官方 RAG 文档对索引阶段的定义与这一顺序一致[`1`](https://docs.langchain4j.dev/tutorials/rag)。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    A["① 加载 DocumentSource<br/>文件/ClassPath/URL/S3"] --> B["② 解析 DocumentParser<br/>Text/Tika/PdfBox"]
    B --> C["③ 切分 DocumentSplitter<br/>recursive 四层降级"]
    C --> D["④ 嵌入 EmbeddingModel<br/>云端 API 或本地 ONNX"]
    D --> E["⑤ 入库 EmbeddingStore<br/>addAll(embeddings, segments)"]
    C -.每段带元数据<br/>+ index 序号.-> E
```

## 2. 领域对象：Document、TextSegment 与 Metadata

三个对象划清"全文、块、属性"三个粒度：

- **`Document`**（core）：全文文本 + `Metadata`。目前只承载文本（javadoc 明示未来扩展图文表）；元数据键有约定常量 `FILE_NAME` / `ABSOLUTE_DIRECTORY_PATH` / `URL`，加载器负责写入；
- **`TextSegment`**（core）：切分后的块，嵌入与检索的**原子单位**；切分时自动复制 Document 全部元数据并追加 `index` 序号键；
- **`Metadata`**（core）：值类型**白名单**——String、UUID、Integer、Long、Float、Double 六种，不允许 null。读取方法带容错转型（有的向量库把值存成 String、有的经 JSON 往返丢类型，`getString/getInteger` 系列会解析收窄）；`merge` 键冲突直接抛异常。

为什么要白名单？因为 Metadata 要跨"内存 → 各家向量库 → 读回"的生命周期，无约束的 Object 会在某个 store 上炸——这是 Spring AI 自由 Map 元数据的对照面（Spring AI 侧无类型保障，见 [教程 23-SpringAI2-API基准]）。

## 3. 加载与解析：SPI 解耦的两件事

"从哪读"（`DocumentSource`：`inputStream()` + `metadata()`）与"怎么解析"（`DocumentParser`：`parse(InputStream)`，不负责关流、空文档抛 `BlankDocumentException`）是两个独立 SPI，`DocumentLoader.load(source, parser)` 组装。常用加载器（`FileSystemDocumentLoader` / `ClassPathDocumentLoader` / `UrlDocumentLoader` 在主模块）：

| 方法族 | 说明 |
|---|---|
| `loadDocument(String|Path [, parser])` | 单文件 |
| `loadDocuments(String|Path [, PathMatcher] [, parser])` | 目录批量（可过滤扩展名） |
| `loadDocumentsRecursively(...)` | 递归子目录 |

**默认解析器的 SPI 魔法**：不传 parser 时按 `DocumentParserFactory` SPI 找——classpath 上有 `langchain4j-document-parser-apache-tika`（或 easy-rag）就用 Tika 全格式解析，找不到才回退内置 `TextDocumentParser`（纯文本）。这意味着**加一个依赖就换了全局解析行为**——方便但隐式，多解析器共存时用 `DocumentParserFactory` 会抛冲突。

官方解析器按格式选装（**均需在 pom.xml 中添加依赖**，主解析器坐标与稳定性等级）：

| 坐标（`dev.langchain4j:<name>`） | 格式 | 版本线 |
|---|---|---|
| `langchain4j-document-parser-apache-pdfbox` | PDF | beta（BOM 实证） |
| `langchain4j-document-parser-apache-poi` | Office 全家 | beta（BOM 实证） |
| `langchain4j-document-parser-apache-tika` | 几乎全格式 | beta（BOM 实证） |
| `langchain4j-document-parser-markdown` / `-yaml` / `-docling` | Markdown/YAML/Docling | beta（BOM 实证） |

### 3.1 加载器族：三种内置位置 + 一条 SPI + 一排远程模块

“从哪读”的官方答案不止文件系统。本地的三个加载器都是 `DocumentLoader.load(source, parser)` 的静态门面，方法数经 javap 逐条清点如下：

| 加载器 | 方法族 | 自动写入的元数据（`source` 字节码实证） | 适用 |
|---|---|---|---|
| `FileSystemDocumentLoader` | 20 个静态重载：`loadDocument` / `loadDocuments` / `loadDocumentsRecursively`，各自带 `Path/String + 可选 PathMatcher + 可选 parser` | `file_name`、`absolute_directory_path` | 本地磁盘、批处理任务 |
| `ClassPathDocumentLoader` | 20 个静态重载，额外多一个 `ClassLoader` 参数 | `url`、`file_name` | 打进 jar 的随附资料 |
| `UrlDocumentLoader` | 2 个静态重载：`load(URL|String, parser)` | `url` | 单个远程文档（无目录批量语义） |

三条选择判据：

1. **单文件用 `loadDocument`，目录用 `loadDocuments`，要钻子目录才用 `loadDocumentsRecursively`**——目录方法不递归是高频误判；
2. **批量时用 `PathMatcher` 过滤扩展名**（如 `path -> path.toString().endsWith(".md")`），别把图片/二进制一起喂给解析器；
3. **需要“从数据库/对象存储流式读”时实现 `DocumentSource`**（core 两方法：`inputStream()` + `metadata()`），再交给 `DocumentLoader.load`——SPI 只有这两个契约，自己接任何来源都不需要改加载器。

远程来源官方另有独立模块（BOM 收录，均 beta 线）：`langchain4j-document-loader-amazon-s3` / `-azure-storage-blob` / `-google-cloud-storage` / `-github` / `-tencent-cos` / `-playwright` / `-selenium`。这些 jar 本机未下载，**类名与构造签名需引入依赖后 javap 复核**；选型时按“来源在哪个云、是否需要登录态”选，别自己用 `UrlDocumentLoader` 拼鉴权头。

## 4. 切分：递归算法每一刀怎么落

切分接口在 core，实现全在主模块。1.22 把算法收拢进抽象基类 **`HierarchicalDocumentSplitter`**，读懂它就读懂了全部具体切分器——子类只需回答三个问题：怎么切小单元（`split(String)`）、怎么拼回去（`joinDelimiter()`）、切不动了交给谁（`defaultSubSplitter()`）。`split(Document)` 的主算法四步：

1. 切出小单元，用 `SegmentBuilder` 尽量**多塞**进当前段；
2. 塞不下 → 落段：复制 Document 全部元数据 + 追加 `index` 序号（从 0 递增）；
3. 计算 **overlap**：总是按句子切、从段尾倒序收集塞得进 overlap 预算的**整句**，作为下一段开头——半句不做 overlap；
4. 加了 overlap 还塞不下 → 交给 `subSplitter` 递归细分。

工厂方法只有两个重载，且是本篇第一个大坑：

```java
DocumentSplitters.recursive(int maxSegmentSizeInTokens, int maxOverlapSizeInTokens, TokenCountEstimator estimator)
DocumentSplitters.recursive(int maxSegmentSizeInChars,   int maxOverlapSizeInChars)  // 不传 estimator = 按字符计
```

**同样两个 int 参数，语义由是否传 estimator 决定**——`recursive(300, 30)` 是 300 **字符**，`recursive(300, 30, estimator)` 才是 300 **token**。递归的降级链是段落 → 行 → 句 → 词四层（`DocumentByParagraphSplitter` → Line → Sentence → Word），另有 `DocumentByRegexSplitter`（自定义正则单元）与 `DocumentByCharacterSplitter`（终极兜底）。降级链的执行方式值得画出来——每一层都先"尽力切"，切不动才下沉：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart TB
    D["递归切分器收到一个'切不动的大块'"] --> P["第 1 层：按段落切"]
    P -->|"塞得下"| OK["产出片段<br/>（段尾整句做 overlap）"]
    P -->|"还塞不下"| L["第 2 层：按行切"]
    L -->|"塞得下"| OK
    L -->|"还塞不下"| SEN["第 3 层：按句切"]
    SEN -->|"塞得下"| OK
    SEN -->|"还塞不下（中文常卡在这层）"| W["第 4 层：按词切（终极兜底）"]
    W --> OK
```

**中文场景的两个硬缺口**（架构师必知）：① `DocumentBySentenceSplitter` 内置的是 **OpenNLP 英文句模型**（`opennlp-en-ud-ewt-sentence-1.2-2.5.0.bin`），中文句子切不准；而 overlap 又依赖句切分——中文文档的 overlap 会退化。对策：中文用 `DocumentByRegexSplitter`（如按 `。！？` 切句）或自实现 `DocumentSplitter`；② 嵌入模型默认生态是英文 bge——中文必须显式换 bge-small-zh（§5）。这与教程 15 夹"中文分词与切片"的结论在框架层印证。

### 4.1 切分策略选型：先按结构切，切不动才按长度切

`DocumentSplitters.recursive(...)` 是“四层降级的预设组合”，不是唯一选择。全部切分器（主模块 `data.document.splitter`，均继承 `HierarchicalDocumentSplitter`）的构造签名与适用面：

| 切分器 | 构造签名（核心两个 int = `maxSegmentSize, maxOverlapSize`） | 切分单元 | 什么时候选它 |
|---|---|---|---|
| `DocumentByParagraphSplitter` | `(int, int[, estimator][, subSplitter])` | 空行分隔的段落 | 结构化文档（Markdown 正文、规章制度） |
| `DocumentByLineSplitter` | 同上 | 换行 | 日志/表格型文本 |
| `DocumentBySentenceSplitter` | 同上（另有 `+ SentenceModel` 重载） | 英文句子（OpenNLP） | 英文正文；中文别用 |
| `DocumentByWordSplitter` | 同上 | 单词 | 兜底层，不单独用 |
| `DocumentByRegexSplitter` | `(String regex, String joinDelimiter, int, int[, estimator][, subSplitter])` | 自定义正则 | 中文句切（`(?<=[。！？])`）、特殊标记 |
| `DocumentByCharacterSplitter` | `(int, int[, estimator][, subSplitter])` | 固定字符 | 终极兜底（无结构文本） |
| `DocumentSplitters.recursive` | `(int, int[, estimator])` | 段落→行→句→词 | **默认起点**：结构优先、长度兜底 |

**判据一句话**：如果文档有天然结构（段落/标题/句读），用对应的结构切分器并给它配一个 `subSplitter`；只有结构不可靠时才退回 `recursive`。结构切分器同样有 overlap 逻辑——`HierarchicalDocumentSplitter.overlapFrom` 统一按“整句从段尾倒序取”，所以中文的结构切分器最好也挂一个中文正则子切分器，否则 overlap 仍会退化成整段。

```java
// 中文文档推荐组合：按中文句读切句 → 超长再按字符兜底（概念代码，import 省略）
DocumentSplitter chineseSentences = new DocumentByRegexSplitter(
        "(?<=[。！？；])",   // 零宽断言：在句末标点后切，标点仍留在上一句
        "",                  // joinDelimiter：子段拼回时不再补分隔符（标点已在文本里）
        300,                 // maxSegmentSize：默认按字符计；要按 token 就加 estimator
        30,                  // maxOverlapSize：段尾整句回填，保证上下文连续
        new DocumentByCharacterSplitter(300, 30)); // 单句仍超长时的终极兜底
```

## 5. 嵌入模型：云端 API 与本地 ONNX

`EmbeddingModel` 接口（core）1.22 已全面转向 Request/Response：`embed(EmbeddingRequest) → EmbeddingResponse`（供应商实现 `doEmbed`），便利方法 `embed(String/TextSegment)` 与 `embedAll(List<TextSegment>)` 保留。三个值得记住的设计：

1. **`EmbeddingInputType` 枚举（QUERY / DOCUMENT）**：部分模型（Cohere、Voyage、Google 系）对查询与文档用不同编码，摄取端设 `DOCUMENT`、检索端设 `QUERY` 可提检索质量——`EmbeddingStoreIngestor` 与 `EmbeddingStoreContentRetriever`（08 篇）两侧各有一个 `embeddingInputType` 参数接它；
2. **fail-fast 参数校验**：`supportedParameters()` / `supportedContentTypes()` 声明能力，请求带了不支持的就抛 `UnsupportedFeatureException`——不静默忽略；
3. **`dimension()`** 返回维度（首次可能需要真实嵌入一次来发现）。

**中文离线方案（本夹已实证）**：`dev.langchain4j:langchain4j-embeddings-bge-small-zh-v15:1.22.0-beta32`——jar 内置 ONNX 模型（约 53MB），同 JVM 进程离线推理、零网络依赖，类名 `dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel`（本地 jar `jar tf` 实证）。配套的 `EmbeddingModelFactory` SPI 让它在 classpath 上被 Ingestor 自动发现。**需在 pom.xml 中添加依赖**：

```xml
<!-- 需在 pom.xml 中添加依赖：中文 bge 嵌入（离线 ONNX，jar 内置模型） -->
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-embeddings-bge-small-zh-v15</artifactId>
    <version>1.22.0-beta32</version> <!-- beta 线：与主模块版本对齐 -->
</dependency>
```

云端方案的对应物是 `OpenAiEmbeddingModel`（open-ai 模块，`baseUrl/apiKey/modelName` 三件套同 01 篇）——DeepSeek 不提供嵌入 API，国内可用阿里/智谱的嵌入端点或直接用上面的本地方案。

相似度计算的三个工具类（core）也顺手记下：`CosineSimilarity.between(e1, e2)` 余弦相似度；`RelevanceScore.fromCosineSimilarity(cos) = (1+cos)/2` 把 [-1,1] 映到 [0,1]——**这就是 minScore 的 0~1 口径来源**（各家向量库的 score 归一方式不一，08 篇展开这个坑）。

### 5.1 嵌入的批处理与限流：框架只给你一个旋钮

摄取大文档时，`embedAll(List<TextSegment>)` 不是“一次请求把几百段全发过去”——`OpenAiEmbeddingModel.doEmbed` 的字节码里先按 `maxSegmentsPerBatch` 做 `partition`，再逐批调用 `embedTexts`，最后把各批的 `TokenUsage` 合并返回。旋钮与默认值（javap 实证）：

| Builder 方法 | 默认 | 语义 |
|---|---|---|
| `maxSegmentsPerBatch(Integer)` | **2048** | 每批最多多少段；必须 > 0（构造器 `ensureGreaterThanZero` 实证） |
| `maxRetries(Integer)` | **2** | 单批 HTTP 失败的重试次数（只覆盖传输层，不覆盖解析） |
| `dimensions(Integer)` | 模型默认 | 降维输出（供应商支持时） |

**没有内建限流器**：javap 翻遍 builder 与 `EmbeddingModel` 接口，找不到 QPS/并发阈值这类旋钮——框架只负责“分批 + 重试”，速率是你自己的责任。生产的三条做法：

| 症状 | 根因 | 处置 |
|---|---|---|
| 429 Too Many Requests 密集出现 | 批太大或并发摄取任务太多 | 调小 `maxSegmentsPerBatch`；给摄取任务加单实例锁；在模型外层包令牌桶 |
| 单次摄取耗时极长 | 批太碎导致请求数暴涨 | 增大批（2048 是供应商上限量级，别超）；用 `embedAsync` 并行批 |
| 内存/CPU 打满 | 本地 ONNX 模型（bge-zh）逐段推理 | 批处理不会加速本地推理，按 CPU 核数控制并行任务数 |

**判据一句话**：`maxSegmentsPerBatch` 调的是“每请求多少段”，令牌桶调的是“每秒多少请求”——一个是供应商单请求上限，一个是你的账单与配额护栏，两者不是一回事。

## 6. 向量存储与摄取管道

`EmbeddingStore<T>`（core）是全部向量库的统一契约——**唯一的抽象查询口是 `search(EmbeddingSearchRequest)`**（旧 1.x 的 `findRelevant` 已被取代）。请求对象五个字段：`queryEmbedding`（必填）、`query`（**1.22 新增的原始查询文本钩子**，供 store 实现混合检索用）、`maxResults`（默认 **3**）、`minScore`（默认 0.0，[0,1] 闭区间）、`filter`（元数据过滤）。写侧：`add` 三个重载 + `addAll`；删侧与异步 `searchAsync` 均为 default 抛 `UnsupportedFeatureException`——**能力是各家实现自报的，接口不假装**。

元数据过滤的 DSL：`Filter` 接口 13 个实现（比较八种 + And/Or/Not），惯用入口 `MetadataFilterBuilder`：

```java
// 元数据过滤：多租户/按文档过滤的统一表达
Filter filter = metadataKey("tenantId").isEqualTo("org-42");   // store 支持度不一，见 08 篇红线
```

`InMemoryEmbeddingStore`（**主模块**，非 core）是教学与 PoC 的默认选择：内部 `CopyOnWriteArrayList` 线性扫描余弦相似度（万级块内可用），带 `serializeToFile` / `fromFile` 快照式持久化——**快照不是增量日志**，写多读少场景自己设计增量。生产的第一次升级就是换 PgVector / Milvus / Redis 等真向量库（各家集成模块同名 builder，接口不变）。

把五步串起来的就是 `EmbeddingStoreIngestor`（core）——builder 五个可选 + 两个必填：

| Builder 方法 | 必填性 | 说明 |
|---|---|---|
| `documentTransformer(...)` | 可选 | 文档级清洗（返回 null 即丢弃） |
| `documentSplitter(...)` | 可选 | 不传走 SPI；仍没有则**整个文档变一个段**（大文档灾难） |
| `textSegmentTransformer(...)` | 可选 | 段级加工（如把文档标题拼进每段文本——检索召回的经典增益） |
| `embeddingModel(...)` | **必填** | 不传走 SPI，多个 factory 抛 Conflict |
| `embeddingStore(...)` | **必填** | — |
| `embeddingInputType(...)` | 可选（1.22） | 设 `DOCUMENT` 与检索端 `QUERY` 配对 |

`ingest(...)` 的执行序 = transformer → splitter → segmentTransformer → `embedAll` → `store.addAll`，返回 `IngestionResult` 带 `tokenUsage()`（嵌入也有成本计量）。

### 6.1 索引写入的幂等：默认实现为什么“重跑一次多一份”

定时任务重跑摄取是生产常态，但 `EmbeddingStoreIngestor` **默认不幂等**，字节码链条很清楚：

1. `EmbeddingStoreIngestor.ingest` 调用的是 `store.addAll(embeddings, segments)`（没有传 ID 的重载）；
2. `EmbeddingStore.addAll(List, List)` 的 default 实现先调 `generateIds(n)`；
3. `generateIds(int)` 的 default 实现逐条 `Utils.randomUUID()`。

结果：同一份文档摄取两次，向量库里就有两份**完全不同 ID** 的副本——检索时同一段内容占掉两个 topK 名额，去重成本转移给了在线链路。更要注意：**传了确定性 ID 也不等于 upsert**——`InMemoryEmbeddingStore.addAll(ids, embeddings, segments)` 的字节码仍是 `CopyOnWriteArrayList.add`，同 ID 会追加而不是覆盖。

| 幂等方案 | 做法 | 依赖条件 | 代价/风险 |
|---|---|---|---|
| **先删后加** | `store.removeAll(filter)`（按 `file_name`/`doc_id` 元数据）→ 再 `ingest` | store 必须实现 `removeAll(Filter)`；InMemory 实现了 | 删除与写入之间有空窗（检索短暂缺数据） |
| **确定性 ID + store 原生 upsert** | 自己算 ID（如 `sha256(fileName + index + contentHash)`）→ `addAll(ids, embeddings, segments)` | **store 必须把同 ID 当覆盖**；各家语义不一，选型时实测 | 可做到原子 upsert，但可移植性差 |
| **外部账本** | 维护 `doc_id → [embedding_id]` 映射，重跑时按旧 ID 先 `removeAll(ids)` | 需要持久化账本（数据库） | 多一套状态，但跨 store 可移植 |

```java
// 先删后加的最小实现（概念代码：store / ingestor 来自本篇 §7 的装配）
// 前提：Document 元数据里已经写入 doc_id（否则下面的删除条件匹配不到任何片段）
String docId = "l4j-intro-v3";                          // 文档级幂等键：版本变了就换 key
Filter sameDoc = metadataKey("doc_id").isEqualTo(docId); // 与摄取时写入的元数据键保持一致
store.removeAll(sameDoc);                                // ① 清掉旧版本的所有片段（InMemory 已实现）
ingestor.ingest(doc);                                    // ② 重跑完整五步管道（新片段带同样的 doc_id）
```

**判据一句话**：幂等键要选“**业务上同一份内容**”的粒度（文档 ID + 版本），而不是向量 ID——向量 ID 是存储层细节，只有存储层能保证覆盖语义；跨存储可移植的幂等永远靠“先删后加 + 外部账本”。

## 7. 基础案例：中文知识库的完整摄取

可运行的最小闭环——本地嵌入（离线）+ 内存库 + 摄取 + 验证查询（不调 LLM，先验证向量检索本身）：

```java
// src/main/java/demo/l4j/IngestDemo.java
package demo.l4j;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel; // 本地 jar 实证类名
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore; // 注意：主模块类
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;

public class IngestDemo {

    public static void main(String[] args) {
        // LangChain4j 1.22.0（嵌入模型 beta32）
        EmbeddingModel embeddingModel = new BgeSmallZhV15EmbeddingModel(); // 离线 ONNX，首次加载约数秒
        EmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>(); // 教学库：线性扫描

        // 显式传切分器与嵌入模型——不走 SPI 隐式装配（生产纪律）
        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(200, 40))   // 字符口径：200 字符/40 overlap
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();

        Document doc = Document.from(
                "LangChain4j 是 Java 生态的 LLM 应用框架，提供统一模型抽象。"
                        + "它的 RAG 管线分索引与检索两阶段。\n\n"
                        + "检索增强生成的质量取决于切分粒度、嵌入模型与检索编排三个环节。",
                Metadata.from("title", "l4j-简介").put("tenantId", "org-42")); // 白名单类型，可链式

        ingestor.ingest(doc);   // 五步管道一次执行，返回 IngestionResult（带 tokenUsage）

        // 验证检索：不调 LLM，直接搜向量——先确认"查得到"再谈"答得好"
        var response = embeddingModel.embed("这个框架的 RAG 分几个阶段？");
        var matches = store.search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(response.content().vector())
                        .maxResults(2)
                        .build())
                .matches();
        matches.forEach(m -> System.out.println("[score=" + m.score() + "] " + m.embedded().text()));
    }
}
```

**✅ 立即验证**：预期输出 1-2 行匹配块，每行带 `score=`（0~1 之间，本例相关块应 >0.6）与切分后的文本片段——第二段（含"索引与检索两阶段"）应排前面。首次运行会加载 ONNX 模型（数秒），属正常。失败排查：`NoClassDefFoundError: InMemoryEmbeddingStore`——import 口径问题，它在主模块不在 core；`score` 全在 0.5 以下——检查嵌入模型与查询语言是否一致（中文库配英文模型必崩相关性）；`OutOfMemoryError`——53MB 模型 + JVM 堆，给 `-Xmx512m` 以上。

## 8. 场景边界与架构师坑位

**适用场景**：文档问答的知识底座（本篇管"存得对"）；增量索引的定时任务（Ingestor 可重跑，配合 store 的 remove 按 id 更新）；分级切分（标题拼段、按租户打标）。

**不适用场景**：InMemoryEmbeddingStore 上生产（线性扫描 + 快照持久化只配教学/PoC）；把切分参数当"配一次就完"——切分粒度对召回质量的影响需要评测驱动（教程 16 夹评估主题）。另：图文混合文档 Document 目前只承载文本——图文走多模态模型的另一条路。

坑位清单：

1. **SPI 隐式装配的环境依赖**：classpath 上出现两个 `EmbeddingModelFactory` 时，运行期才抛 "Conflict: multiple embedding models"——**生产代码永远显式传参**（案例中的纪律）；
2. **默认切分即灾难**：Ingestor 不传 splitter 且 SPI 找不到时，整个文档变成一个段——大文档直接废掉检索粒度；
3. **`recursive` 双重语义**：传不传 estimator 决定 token/字符口径——同一组数字含义完全不同；
4. **minScore 口径不可移植**：`(1+cos)/2` 只是内存库口径，各向量库 score 归一方式不同，阈值按 store 实测标定；
5. **中文双缺口**：句切分模型是英文的（overlap 退化）+ 嵌入默认生态是英文——中文库两个都要显式换。

## 9. 规格参考：本篇用到的全部 API

| API | 位置 | 关键签名 |
|---|---|---|
| `Document.from(String[, Metadata])` | core data.document | `text()` / `metadata()` / 常量三键 |
| `TextSegment.from(String[, Metadata])` | core data.segment | 嵌入原子单位 |
| `Metadata` | core data.document | 六类型白名单；`put` 链式 / `getString/getInteger…` 容错读 / `merge` 冲突抛 |
| `DocumentLoader.load(source, parser)` | core | 组装 Source + Parser |
| `FileSystemDocumentLoader.loadDocuments(...)` | 主模块 | 20 个静态重载三族 |
| `DocumentSplitters.recursive(int, int[, TokenCountEstimator])` | 主模块 | 段落→行→句→词四层降级 |
| `EmbeddingModel.embed(EmbeddingRequest)` | core model.embedding | Request/Response API；`embedAll` 批量 |
| `EmbeddingInputType.QUERY / DOCUMENT` | core | 双编码提示 |
| `EmbeddingStore<TextSegment>.search(EmbeddingSearchRequest)` | core store.embedding | 唯一抽象查询口 |
| `EmbeddingSearchRequest.builder()` | core | queryEmbedding/query/maxResults(3)/minScore(0.0)/filter |
| `MetadataFilterBuilder.metadataKey(k).isEqualTo(v)` | core | Filter DSL |
| `InMemoryEmbeddingStore` | **主模块** | `serializeToFile` / `fromFile` 快照持久化 |
| `EmbeddingStoreIngestor.builder()` | core | 五可选 + 两必填；`ingest` 返回 `IngestionResult(tokenUsage)` |

## 10. 小结

金句收束：**索引五步走，每步一个扩展点——存得对是检索的地基，检索编排是答案的上限。**

合上书自测：

1. RAG 三形态分别用什么入口？Naive 与 Advanced 的关系是什么？
2. `recursive(300, 30)` 与 `recursive(300, 30, estimator)` 的区别在哪一个参数？
3. 中文场景的两个硬缺口是什么？各怎么解？
4. `EmbeddingSearchRequest` 的 1.22 新字段 `query` 是给谁用的？
5. Ingestor 不传 splitter 时会发生什么？为什么不建议依赖 SPI 装配？
6. minScore=0.75 在不同向量库上语义一致吗？为什么？
7. `loadDocuments` 与 `loadDocumentsRecursively` 的边界在哪？批量时怎么只保留 Markdown？
8. 什么情况下该用 `DocumentByRegexSplitter` 而不是 `recursive`？中文的 overlap 为什么容易退化？
9. `maxSegmentsPerBatch` 与“令牌桶限流”各管什么？框架有没有内建 QPS 限流？
10. 为什么 `EmbeddingStoreIngestor` 默认不幂等？确定性 ID 为什么在 InMemory 里也不等于 upsert？

下一钩子：知识已经入库，但"怎么查、查完怎么拼进 Prompt"才是 RAG 质量的主战场——下一篇拆五组件管线：查询改写、路由、检索器全参数、RRF 与重排聚合，以及多租户过滤的静默失败红线。

**本篇之后的路**：本篇只保证“存得对”——下一步 [教程 27-LangChain4j框架/08-RAG进阶：检索编排] 把存好的片段按需查出来、拼进 Prompt；如果你先要选存储，回看本篇 §6 的 store 契约与 09 篇的向量库矩阵。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-core / langchain4j 主模块 1.22.0 + easy-rag / bge-small-zh 1.22.0-beta32 jar javap + 源码 HierarchicalDocumentSplitter/EmbeddingStoreIngestor 逐行核对；bge-small-zh 坐标与类名为本地 jar 实证，非文档转抄）。

2026-10-24 基础篇深化（§3.1 三类加载器方法族与元数据键、DocumentSource SPI、远程 loader 模块清单；§4.1 七种切分器构造签名与选型判据 + 中文正则切分代码；§5.1 maxSegmentsPerBatch=2048/maxRetries=2 与限流三症状，均 javap 实证；§6.1 默认随机 ID 与 InMemory 非 upsert 的字节码实证 + 三种幂等方案；修复迭代24合并遗留的 §9 表格截断行；自测补 7-10 + 本篇之后的路）。
