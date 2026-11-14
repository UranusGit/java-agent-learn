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
| `loadDocument(String\|Path [, parser])` | 单文件 |
| `loadDocuments(String\|Path [, PathMatcher] [, parser])` | 目录批量（可过滤扩展名） |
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
| `UrlDocumentLoader` | 2 个静态重载：`load(URL\|String, parser)` | `url` | 单个远程文档（无目录批量语义） |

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

## 8. 企业级应用场景

前七节讲的是机制；这一节把机制接到六个行业现场——每个场景先用四句话讲清业务，再配一个**自包含 demo**（纯 Java 小工程，照抄即可跑）。六个场景共用一个工程 `test90`（§8.2 一次给全），全部锚定本篇已讲过的机制、零新 API（唯一例外是 `store.size()`，首次出现处给了一行规格）。

> **验证口径（本篇的特殊性：六场景全确定性）**：嵌入不是云端 API，而是 demo 内给出的**词表 stub**（实现 §5 的 `EmbeddingModel` 接口，按"业务词命中置 1"生成向量，分数可手工复算）——六个场景的代码路径里**零模型 HTTP、零网络、零 API Key**，异常/删除/过滤/丢弃全部是纯框架 API 的确定性行为。下文预期输出均为 /tmp 实跑原文、逐字可复现（含三行 `SLF4J(W)`：纯 Java 工程没引日志实现的 stderr 无害提示，首个框架日志器初始化时打一次，六个场景都在首行输出之前）。换上 §5 的 bge-small-zh 后这些 demo 就是真知识库——排序结论不变，但分数随模型变化，那时预期输出就要降为形态档；stub 是为了"照抄即可复现"，不是生产形态。

### 8.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 金融与保险 | 合同库每月新增几十份合同，扫描件混在文本目录里 | 二进制喂给纯文本解析器，整批加载报错 | §3.1 加载器族 + PathMatcher 过滤（场景一） |
| 金融与保险 | 命中的条款段要能回溯到原件 | 切分后片段只剩文本，出处丢了 | §3.1 file_name 自动元数据 + index 序号（场景一） |
| 金融与保险 | 同一份合同重跑摄取不能留双份 | 默认随机 ID，重跑即翻倍 | §6.1 幂等三方案（场景四同型） |
| 在线教育 | 课程讲义入库按卡片检索，粒度要对齐"句" | recursive 中文卡在词层，切口切碎语句 | §4 降级链 + §4.1 中文正则切分（场景二） |
| 在线教育 | 切分参数调整要有对照口径 | 没有量化指标，盲调 300/30 | §4.1 选型表（场景二：段数+最长段两指标） |
| SaaS 与企业服务 | 多租户 FAQ 共用一个向量库省成本 | 不带 filter 的检索串出别家租户数据 | §6 Filter DSL 等值过滤（场景三） |
| SaaS 与企业服务 | 租户隔离要"默认安全"，不能靠调用方自觉 | filter 漏带 = 静默泄露 | 场景三对照组 + 08 篇多租户红线 |
| SaaS 与企业服务 | 租户标识要从摄取到检索全程类型可靠 | 元数据类型乱用，读回丢类型 | §2 Metadata 白名单六类型（场景三） |
| IT 运维 | runbook 改版后定时任务重跑摄取 | 默认不幂等，副本翻倍占掉 topK 名额 | §6.1 先删后加（场景四） |
| IT 运维 | 旧版本条款不能继续被检索到 | 删除条件缺业务键，删无可删 | §6.1 doc_id 幂等键（场景四） |
| 电商与零售 | FAQ 的"标题+答案"入库，问法常对不上答案文本 | 只嵌答案，标题关键词被丢掉 | §6 textSegmentTransformer 标题拼段（场景五） |
| 电商与零售 | 要向业务方证明"拼标题值得做" | 增益没有同库对照的口径 | 场景五同库两版对比（分数差即增益） |
| 内容与媒体 | 每天批量稿件入库，队列混着草稿与空稿 | 一份坏稿让整批摄取任务失败 | §3 BlankDocumentException 逐份隔离（场景六） |
| 内容与媒体 | 草稿不该进知识库，但也不能报错断批 | 入库前缺一道过滤闸 | §6 documentTransformer 返回 null 即丢弃（场景六） |
| 内容与媒体 | 摄取结果要出三态报表给运营对账 | 成功/丢弃/失败混在一起不可审计 | 场景六报表形态（逐文件三态输出） |

### 8.2 demo 工程：test90（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（本夹正文惯例形态，非 Boot），逐场景一个 main 类。全部 demo **自包含**：造数据（临时目录里的合同/稿件文件）、词表 stub 嵌入、摄取管道、main 都在类内，不引用本篇正文任何类，照抄即可独立运行。

```
test90/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test90/
    ├── Scene01ContractIngest.java            # 场景一：合同库批量摄取与扩展名过滤（实跑）
    ├── Scene02SplitCompare.java              # 场景二：中文讲义切分策略对比（实跑）
    ├── Scene03TenantFilter.java              # 场景三：多租户 FAQ 的租户过滤（实跑）
    ├── Scene04IngestIdempotent.java          # 场景四：运维手册增量更新幂等摄取（实跑）
    ├── Scene05TitleBoost.java                # 场景五：标题拼段的召回增益对比（实跑）
    └── Scene06IngestReport.java              # 场景六：批量稿件容错摄取报表（实跑）
```

pom.xml 全文（坐标与本夹 01 篇 §2 的 BOM 锁版口径逐字一致；主模块带上 core，六个场景够用——嵌入全走 stub，不需要任何模型供应商模块）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2000/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test90</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.release>21</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test90.Scene01ContractIngest</exec.mainClass>
    </properties>

    <!-- BOM 锁全家桶版本：依赖区从此不写版本号（与 01 篇 §2 同款） -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version> <!-- BOM 锁全家桶版本 -->
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- 主模块：加载器/切分器/Ingestor/InMemoryEmbeddingStore 都在这里（core 随之传递引入）；
             六个场景的嵌入全部走文内词表 stub（实现 EmbeddingModel 接口），零网络零 API Key -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test90.SceneNNXxx -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test90/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test90.Scene01ContractIngest
```

**词表 stub 是怎么工作的**：六个类各自内嵌同一个 `KeywordEmbeddingModel`——实现本篇 §5 的 `EmbeddingModel` 接口，**只覆写 `embedAll`** 一个方法（1.22.0 该接口方法全 default；`embed → validatedRequest → doEmbed` 的默认实现最终汇到 `embedAll`，本地 jar 字节码实证）。向量生成是纯查表：第 0 维恒为 1 的基底（保证任意向量非零、余弦恒有定义）+ 业务词命中位（`text.contains(词)` 置 1）——两个文本共享的业务词越多，余弦相似度越高，分数可在纸面上复算。这就是"检索链路确定性"的全部来源：**排序由业务词重叠决定，与任何网络、任何随机性无关**。

### 8.3 重点场景

#### 场景一：金融法务——合同库批量摄取与扩展名过滤（确定性·实跑）

- **业务现场**：法务知识库目录里每月新增几十份合同，.txt 文本与盖章扫描件（.png/.pdf）混在一起，入库前要做一轮批量摄取。
- **痛点**：目录批量加载把扫描件一起喂给纯文本解析器就报错；合同条款被切分成片段后"出处"丢了，审计没法从命中的条款回溯到原件。
- **落点**：§3.1 加载器族——`loadDocuments(Path, PathMatcher)` 扩展名过滤 + 加载器自动写入的 `file_name` 元数据；切分器追加的 `index` 序号键（§4 落段第 2 步）做片段级溯源。
- **设计要点**：临时目录里造 3 份合同 + 1 份图片附件还原混杂形态；摄取报表按文件名排序输出（目录流顺序不保证，排序后才可复现）；检索用"租金+违约金"双词业务问题验证命中与溯源。

```java
// src/main/java/test/test90/Scene01ContractIngest.java
package test.test90;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.loader.FileSystemDocumentLoader;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.Comparator;
import java.util.List;

/**
 * 场景一：金融法务——合同库批量摄取与扩展名过滤。
 * 法务知识库目录里混着文本合同与扫描附件：PathMatcher 只放行 .txt，
 * 加载器自动写入 file_name 元数据（片段级溯源），摄取后按业务问题检索。
 * 全程零网络：嵌入用词表 stub（见文内 KeywordEmbeddingModel），分数可复算。
 */
public class Scene01ContractIngest {

    public static void main(String[] args) throws Exception {
        // 造一个临时"合同库"目录：3 份文本合同 + 1 份图片附件（模拟真实目录的混杂形态）
        Path library = Files.createTempDirectory("test90-contracts");
        Files.writeString(library.resolve("NDA-保密协议.txt"),
                "乙方对在合作中知悉的甲方商业信息负有保密义务，未经书面许可不得向第三方披露。"
                        + "违反保密义务的，应向甲方支付违约金五十万元。\n\n"
                        + "保密期限自本协议终止之日起两年，期满后双方可另行约定。");
        Files.writeString(library.resolve("软件采购合同.txt"),
                "供应商交付软件后，采购方应在十个工作日内完成验收，验收合格后凭发票支付合同尾款。"
                        + "供应商逾期交付的，每日按合同总额的千分之三支付违约金。");
        Files.writeString(library.resolve("办公室租赁合同.txt"),
                "承租方应于每月五日前支付当月租金，逾期超过十五日的，出租方有权解除合同并要求违约金。"
                        + "租赁期内水电物业费由承租方承担。");
        Files.write(library.resolve("盖章扫描件.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1, 2, 3});

        // PathMatcher 只放行 .txt——扫描件/图片不许进文本解析器（§3.1 批量加载判据 2）
        PathMatcher onlyTxt = path -> path.toString().endsWith(".txt");
        List<Document> contracts = FileSystemDocumentLoader.loadDocuments(library, onlyTxt);
        // 目录流顺序不保证稳定：报表按文件名排序，输出在任何机器上都能复现
        contracts.sort(Comparator.comparing(d -> d.metadata().getString(Document.FILE_NAME)));
        System.out.println("== 批量加载（PathMatcher 只放行 .txt）==");
        System.out.println("目录共 4 个文件，加载 " + contracts.size() + " 份合同（跳过 1 份图片附件）");

        // 词表 stub 嵌入 + 内存库——契约是 §5 的 EmbeddingModel 接口，换成 bge-small-zh 即成真知识库
        EmbeddingModel embeddingModel = new KeywordEmbeddingModel();
        EmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();

        // 显式传齐 splitter 与 model——生产纪律：不走 SPI 隐式装配（§9 坑位 1/2）
        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(60, 10)) // 字符口径：60 字符/10 overlap
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();
        ingestor.ingest(contracts); // 批量摄取：transformer → splitter → embedAll → addAll

        System.out.println("== 摄取报表（file_name 由加载器自动写入，index 由切分器追加）==");
        for (Document doc : contracts) {
            String fileName = doc.metadata().getString(Document.FILE_NAME);
            long segments = store.search(EmbeddingSearchRequest.builder()
                            .queryEmbedding(embeddingModel.embed("合同").content())
                            .maxResults(50).build())
                    .matches().stream()
                    .filter(m -> fileName.equals(m.embedded().metadata().getString(Document.FILE_NAME)))
                    .count();
            System.out.println("  " + fileName + " → " + segments + " 段");
        }

        // 业务检索：命中"租金+违约金"两词齐备的租赁条款段——片段带 file_name 可溯源
        System.out.println("== 检索：租户逾期不付租金要赔多少违约金 ==");
        List<EmbeddingMatch<TextSegment>> matches = store.search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(embeddingModel.embed("租户逾期不付租金要赔多少违约金").content())
                        .maxResults(2)
                        .build())
                .matches();
        for (int i = 0; i < matches.size(); i++) {
            EmbeddingMatch<TextSegment> m = matches.get(i);
            TextSegment seg = m.embedded();
            System.out.printf("[%d] score=%.4f file=%s index=%s | %s%n",
                    i + 1, m.score(),
                    seg.metadata().getString(Document.FILE_NAME),
                    seg.metadata().getString("index"), // index 键是 String 形态写入（1.22.0 实证）
                    seg.text());
        }
    }

    // 词表嵌入 stub：9 维 = 第 0 维恒 1 的基底 + 8 个合同词命中位——纯查表，零网络零随机
    static final class KeywordEmbeddingModel implements EmbeddingModel {
        private static final String[] VOCAB =
                {"违约金", "保密", "发票", "验收", "租金", "知识产权", "定金", "保修"};

        @Override // embed→doEmbed 的默认实现最终汇到 embedAll（接口方法全 default，1.22.0 javap 实证）
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            return Response.from(segments.stream().map(s -> Embedding.from(vector(s.text()))).toList());
        }

        private static float[] vector(String text) {
            float[] v = new float[VOCAB.length + 1];
            v[0] = 1.0f; // 基底维保证任意文本向量非零，余弦恒有定义
            for (int i = 0; i < VOCAB.length; i++) {
                if (text.contains(VOCAB[i])) {
                    v[i + 1] = 1.0f; // 词表命中即置 1——相似度由业务词重叠决定
                }
            }
            return v;
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 批量加载（PathMatcher 只放行 .txt）==
目录共 4 个文件，加载 3 份合同（跳过 1 份图片附件）
== 摄取报表（file_name 由加载器自动写入，index 由切分器追加）==
  NDA-保密协议.txt → 2 段
  办公室租赁合同.txt → 1 段
  软件采购合同.txt → 2 段
== 检索：租户逾期不付租金要赔多少违约金 ==
[1] score=1.0000 file=办公室租赁合同.txt index=0 | 承租方应于每月五日前支付当月租金，逾期超过十五日的，出租方有权解除合同并要求违约金。租赁期内水电物业费由承租方承担。
[2] score=0.9082 file=软件采购合同.txt index=1 | 三支付违约金。
```

三个读点：

- **溯源链齐全**：`file_name` 是加载器自动写入的（§3.1 表的字节码实证），`index` 是切分器落段时 `String.valueOf(int)` 后经 `Metadata.put(String, String)` 追加的（字节码实证）——所以读取用 `getString("index")` 直取；这是 §2 白名单与容错读的实跑案例；
- top1 `score=1.0000` 是 stub 向量的"完全命中"（查询与片段命中了同一组业务词，余弦恰好为 1）——真实 bge 模型不会出现整数 1，但"双词齐备的条款段排第一"的排序结论一致；
- top2 `三支付违约金。` 是本场景最有教学价值的一行：采购合同的 67 字段落超出 60 字符预算，四层降级链把"千分之三"**拦腰切断**（前段尾部是"…千分之"，本段以"三支付"开头）——§4 中文双缺口不是论文里的脚注，它就长这样，这正是 §4.1 中文正则切分存在的理由。

#### 场景二：在线教育——中文讲义的切分策略对比（确定性·实跑）

- **业务现场**：课程讲义入库后按"知识卡片"检索，运营想把切分粒度对齐到"句"——一句话一张卡。
- **痛点**：`recursive` 的四层降级链对中文是黑盒：到底切在哪、切口什么样，盲调 300/30 没有对照口径。
- **落点**：§4 降级链 + §4.1 中文正则切分组合——同一份讲义喂两种切分器，用**段数与最长段**两个量化指标对照。
- **设计要点**：纯切分零嵌入（输出只由切分算法决定）；讲义首段故意写到 90+ 字逼出降级链的真实行为；打印每段**全文**让切口位置肉眼可见。

```java
// src/main/java/test/test90/Scene02SplitCompare.java
package test.test90;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.splitter.DocumentByCharacterSplitter;
import dev.langchain4j.data.document.splitter.DocumentByRegexSplitter;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.segment.TextSegment;

import java.util.List;

/**
 * 场景二：在线教育——中文课程讲义的切分策略对比。
 * 同一份讲义喂两种切分器：recursive 四层降级（中文常卡在句/词层）vs 中文正则句切 + 字符兜底。
 * 纯切分零嵌入：输出只由切分算法决定，段数与最长段长度就是策略差异的量化证据。
 */
public class Scene02SplitCompare {

    public static void main(String[] args) {
        // 讲义：两个"段落"（第一段 90+ 字超预算，逼出降级链的真实行为）
        String lecture = "向量检索的第一步是切分，切分把长文档拆成可嵌入的小块。块粒度决定召回粒度，"
                + "块太粗一个块里挤着多个主题，向量语义被稀释，块太细一句话被拦腰截断上下文断裂。"
                + "实践里推荐先按段落切，超长再按句兜底。\n"
                + "切分产物是 TextSegment。每个块继承原文档的全部元数据，并追加一个 index 序号。";

        Document doc = Document.from(lecture);

        // 策略 A：recursive(60,10)——默认起点，字符口径 60 字符/10 overlap（§4 工厂方法）
        compare("A", "recursive(60,10)", DocumentSplitters.recursive(60, 10), doc);

        // 策略 B：中文正则句切——在句末标点后切，单句仍超长时按字符兜底（§4.1 推荐组合）
        compare("B", "中文正则句切+字符兜底", new DocumentByRegexSplitter(
                        "(?<=[。！？])",                          // 零宽断言：标点留在上一句
                        "",                                       // 拼回时不补分隔符
                        60, 10,                                   // 仍是 60 字符预算/10 overlap
                        new DocumentByCharacterSplitter(60, 10)), // 兜底：固定字符切
                doc);
    }

    // 跑一个切分器并打印量化报表：段数 + 最长段 + 每段全文——切口落在哪里一眼可见
    private static void compare(String tag, String name, DocumentSplitter splitter, Document doc) {
        List<TextSegment> segments = splitter.split(doc);
        int maxLen = segments.stream().mapToInt(s -> s.text().length()).max().orElse(0);
        System.out.println("== 策略" + tag + "：" + name + " ==");
        System.out.println("切出 " + segments.size() + " 段，最长段 " + maxLen + " 字符");
        for (int i = 0; i < segments.size(); i++) {
            System.out.println("  [" + i + "] " + segments.get(i).text().length()
                    + " 字符 |" + segments.get(i).text() + "|");
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 策略A：recursive(60,10) ==
切出 3 段，最长段 60 字符
  [0] 60 字符 |向量检索的第一步是切分，切分把长文档拆成可嵌入的小块。块粒度决定召回粒度，块太粗一个块里挤着多个主题，向量语义被稀释，块|
  [1] 35 字符 |太细一句话被拦腰截断上下文断裂。实践里推荐先按段落切，超长再按句兜底。|
  [2] 48 字符 |切分产物是 TextSegment。每个块继承原文档的全部元数据，并追加一个 index 序号。|
== 策略B：中文正则句切+字符兜底 ==
切出 4 段，最长段 49 字符
  [0] 27 字符 |向量检索的第一步是切分，切分把长文档拆成可嵌入的小块。|
  [1] 49 字符 |块粒度决定召回粒度，块太粗一个块里挤着多个主题，向量语义被稀释，块太细一句话被拦腰截断上下文断裂。|
  [2] 38 字符 |实践里推荐先按段落切，超长再按句兜底。
切分产物是 TextSegment。|
  [3] 30 字符 |每个块继承原文档的全部元数据，并追加一个 index 序号。|
```

三个读点：

- **策略 A 的切口在词中间**：[0] 段尾是"…被稀释，块"、[1] 段头是"太细一句话…"——"块太细"这个词组被劈成两半。recursive 对中文降级到句/词层后切不出边界（OpenNLP 句模型只认英文句读，§4 硬缺口），预算用完就只能硬切；
- **策略 B 的 4 段全部对齐句末标点**，最长段 49 字符也天然低于预算——中文正则切分的存在意义就是这一行对比；
- 策略 B 的 [2] 暴露了句切的另一面：**"句"是唯一单元，段落边界不被尊重**——上一段尾句与下一段首句拼进了同一段（`joinDelimiter=""` 时原文换行原样保留）。段落结构有价值的文档（§4.1 判据）要配 `DocumentByParagraphSplitter` 才能保边界，句切是给"结构不可靠"的文本用的。

#### 场景三：SaaS 多租户——检索前的租户过滤（确定性·实跑）

- **业务现场**：SaaS 平台把全部租户的 FAQ 放进同一个向量库（成本低、运维简单），检索接口按租户出结果。
- **痛点**：检索不带 filter 时，别家租户的 FAQ 会混进结果——多租户串数据是**静默泄露**，用户不报错、日志无异常，被问到才知道。
- **落点**：§6 store 契约的 `filter` 字段 + `MetadataFilterBuilder` 等值过滤；租户标识 `tenantId` 在摄取端写进 Metadata（§2 白名单 String 类型）。
- **设计要点**：对照组/实验组共用**同一个查询向量**，唯一差异是 filter——串库现场与隔离生效放在一起看；查询"怎么开发票和账单"故意带两个业务词，让分数梯度拉开。

```java
// src/main/java/test/test90/Scene03TenantFilter.java
package test.test90;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 场景三：SaaS 多租户——检索前的租户过滤。
 * 多租户 FAQ 共用一个向量库：租户标识写进元数据（摄取端），
 * 检索端用 filter 圈定本租户——对照组演示"不带 filter 的串库"长什么样。
 * 全程零网络：嵌入用词表 stub，分数可复算。
 */
public class Scene03TenantFilter {

    public static void main(String[] args) {
        EmbeddingModel embeddingModel = new KeywordEmbeddingModel();
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();

        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(60, 10))
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();

        // 四份 FAQ：A/B 租户各两份，tenantId 是摄取端写入的租户标识（白名单 String 类型）
        ingestor.ingest(List.of(
                faq("A", "如何申请增值税发票？", "在控制台的账单页提交抬头信息，发票将在三个工作日内开出。"),
                faq("A", "怎么给成员提工单？", "在工作台右上角提交工单，值班工程师按权限角色响应。"),
                faq("B", "如何申请退款？", "试用期内的账号可在账单页自助退款，款项按原支付路径退回。"),
                faq("B", "支持私有化部署吗？", "旗舰版支持私有化部署与专有云集成，部署方案由交付团队提供。")));

        // 查询向量只算一次：下面两轮检索用同一个向量，差异全部来自 filter
        var queryVector = embeddingModel.embed("怎么开发票和账单").content();

        // 对照组：不带 filter——B 租户的退款 FAQ 挤进结果，租户数据串了
        System.out.println("== 对照：不带 filter（串库现场）==");
        print(store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(queryVector)
                .maxResults(3)
                .build()).matches());

        // 实验组：filter 圈定 tenantId=A——B 租户的段被挡在外面
        System.out.println("== 实验组：filter tenantId=A（隔离生效）==");
        print(store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(queryVector)
                .maxResults(3)
                .filter(metadataKey("tenantId").isEqualTo("A")) // Filter DSL：元数据等值过滤
                .build()).matches());
    }

    // 造一份带租户标识的 FAQ 文档：标题+答案一个 Document，tenantId 进元数据
    private static Document faq(String tenantId, String title, String answer) {
        return Document.from(title + "\n" + answer,
                Metadata.from("tenantId", tenantId) // 白名单类型，链式 put 同理
                        .put("title", title));
    }

    // 统一打印格式：租户 + 分数 + 文本预览——两轮检索可比的前提是格式一致
    private static void print(List<EmbeddingMatch<TextSegment>> matches) {
        for (int i = 0; i < matches.size(); i++) {
            EmbeddingMatch<TextSegment> m = matches.get(i);
            String text = m.embedded().text().replace("\n", " ");
            System.out.printf("[%d] tenant=%s score=%.4f | %s%n",
                    i + 1, m.embedded().metadata().getString("tenantId"), m.score(),
                    text.substring(0, Math.min(18, text.length())) + "…");
        }
    }

    // 词表嵌入 stub：9 维 = 第 0 维恒 1 的基底 + 8 个 SaaS 词汇命中位——纯查表，零网络零随机
    static final class KeywordEmbeddingModel implements EmbeddingModel {
        private static final String[] VOCAB =
                {"发票", "退款", "账号", "权限", "部署", "工单", "账单", "集成"};

        @Override // embed→doEmbed 的默认实现最终汇到 embedAll（接口方法全 default，1.22.0 javap 实证）
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            return Response.from(segments.stream().map(s -> Embedding.from(vector(s.text()))).toList());
        }

        private static float[] vector(String text) {
            float[] v = new float[VOCAB.length + 1];
            v[0] = 1.0f; // 基底维保证任意文本向量非零，余弦恒有定义
            for (int i = 0; i < VOCAB.length; i++) {
                if (text.contains(VOCAB[i])) {
                    v[i + 1] = 1.0f;
                }
            }
            return v;
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 对照：不带 filter（串库现场）==
[1] tenant=A score=1.0000 | 如何申请增值税发票？ 在控制台的账单…
[2] tenant=B score=0.7887 | 如何申请退款？ 试用期内的账号可在账…
[3] tenant=B score=0.6667 | 支持私有化部署吗？ 旗舰版支持私有化…
== 实验组：filter tenantId=A（隔离生效）==
[1] tenant=A score=1.0000 | 如何申请增值税发票？ 在控制台的账单…
[2] tenant=A score=0.6667 | 怎么给成员提工单？ 在工作台右上角提…
```

三个读点：

- **对照组 top3 里 B 租户占两席**（0.7887 退款 FAQ、0.6667 部署 FAQ）——A 租户的用户查"开发票"，看到的是别家的退款政策和部署条款。串库不是理论风险，是不带 filter 的默认行为；
- **实验组只剩 A 的两段**：过滤发生在 store 层（`EmbeddingSearchRequest.filter` 是 §6 契约的一部分），命中前就被挡掉，不是检索完再人工筛；
- 隔离的前提在**摄取端**：`tenantId` 写进 Document 元数据后随切分复制到每个片段（§2/§4）——摄取端不打标，检索端 filter 就无从过滤。filter 漏带的兜底纪律见 08 篇的静默失败红线。

#### 场景四：IT 运维——运维手册增量更新的幂等摄取（确定性·实跑）

- **业务现场**：runbook 改版（v1→v2）后定时任务重跑摄取，知识库必须反映新口径。
- **痛点**：`EmbeddingStoreIngestor` 默认不幂等（§6.1）——重跑一次库内副本翻倍，重复内容占掉 topK 名额；旧版条款还继续被检索到。
- **落点**：§6.1 先删后加方案——`removeAll(metadataKey("doc_id").isEqualTo(...))` 清旧版，再摄取新版；`doc_id` 是文档级幂等键（业务粒度，非向量 ID）。
- **设计要点**：三轮摄取的**片段计数**就是证据（2→4→0→2），与嵌入模型无关；末尾用检索验证"库里真的是 v2 文本"。

```java
// src/main/java/test/test90/Scene04IngestIdempotent.java
package test.test90;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 场景四：IT 运维——运维手册增量更新的幂等摄取。
 * 定时任务重跑摄取是常态：默认不幂等（§6.1），重跑一次库内副本翻倍；
 * 修复 = 先删后加：removeAll(filter doc_id) 清旧版，再 ingest 新版。
 * 三轮计数就是证据，与嵌入模型无关。
 */
public class Scene04IngestIdempotent {

    public static void main(String[] args) {
        EmbeddingModel embeddingModel = new KeywordEmbeddingModel();
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();

        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(60, 10))
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();

        // 手册 v1：两个"段落"切两段，doc_id 是文档级幂等键（业务粒度，非向量 ID）
        Document runbookV1 = runbook("runbook-v1",
                "发布失败的标准处置是回滚。回滚前先停止灰度放量，避免问题版本继续扩散。",
                "数据库故障先看主从延迟。延迟过大时熔断写入，防止数据分叉。");
        // 手册 v2：第一段口径更新（回滚前多记一步环境快照），doc_id 不变——同一份文档的新版本
        Document runbookV2 = runbook("runbook-v1",
                "发布失败的标准处置是回滚。回滚前先停止灰度放量，并记录环境快照供事后复盘。",
                "数据库故障先看主从延迟。延迟过大时熔断写入，防止数据分叉。");

        // 第一轮：正常摄取
        ingestor.ingest(runbookV1);
        System.out.println("第 1 轮摄取 v1 后库内片段 = " + store.size());

        // 第二轮：原样重跑——默认实现给每段生成全新随机 ID，副本翻倍（§6.1 字节码链条）
        ingestor.ingest(runbookV1);
        System.out.println("第 2 轮原样重跑后库内片段 = " + store.size() + "（默认不幂等，翻倍）");

        // 第三轮：先删后加——按 doc_id 清掉旧版本全部片段，再摄取 v2
        store.removeAll(metadataKey("doc_id").isEqualTo("runbook-v1")); // InMemory 已实现 removeAll(Filter)
        System.out.println("第 3 轮 removeAll(doc_id) 后库内片段 = " + store.size());
        ingestor.ingest(runbookV2);
        System.out.println("第 3 轮摄取 v2 后库内片段 = " + store.size() + "（无副本，内容已更新）");

        // 验证内容真的是 v2：检索"发布出问题怎么回滚"，top1 应是含"环境快照"的 v2 回滚段
        System.out.println("== 验证 v2 内容生效：检索：发布出问题怎么回滚 ==");
        List<EmbeddingMatch<TextSegment>> matches = store.search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(embeddingModel.embed("发布出问题怎么回滚，要不要停灰度").content())
                        .maxResults(1)
                        .build())
                .matches();
        System.out.printf("top1 score=%.4f | %s%n", matches.get(0).score(), matches.get(0).embedded().text());
    }

    // 造一份运维手册：每段一个 Document 段落，doc_id 写进元数据供 removeAll 匹配
    private static Document runbook(String docId, String para1, String para2) {
        return Document.from(para1 + "\n" + para2, Metadata.from("doc_id", docId));
    }

    // 词表嵌入 stub：7 维 = 第 0 维恒 1 的基底 + 6 个运维词命中位——纯查表，零网络零随机
    static final class KeywordEmbeddingModel implements EmbeddingModel {
        private static final String[] VOCAB = {"回滚", "灰度", "熔断", "扩容", "备份", "巡检"};

        @Override // embed→doEmbed 的默认实现最终汇到 embedAll（接口方法全 default，1.22.0 javap 实证）
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            return Response.from(segments.stream().map(s -> Embedding.from(vector(s.text()))).toList());
        }

        private static float[] vector(String text) {
            float[] v = new float[VOCAB.length + 1];
            v[0] = 1.0f; // 基底维保证任意文本向量非零，余弦恒有定义
            for (int i = 0; i < VOCAB.length; i++) {
                if (text.contains(VOCAB[i])) {
                    v[i + 1] = 1.0f;
                }
            }
            return v;
        }
    }
}
```

> **新 API 一行规格**：`store.size()`——`InMemoryEmbeddingStore` 的实例方法（**不在** `EmbeddingStore` 接口上），返回库内片段总数（1.22.0 javap 实证）；数片段不必遍历 search。生产 store 各家有各自的计数口，接库时先查它的 API。

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
第 1 轮摄取 v1 后库内片段 = 2
第 2 轮原样重跑后库内片段 = 4（默认不幂等，翻倍）
第 3 轮 removeAll(doc_id) 后库内片段 = 0
第 3 轮摄取 v2 后库内片段 = 2（无副本，内容已更新）
== 验证 v2 内容生效：检索：发布出问题怎么回滚 ==
top1 score=1.0000 | 发布失败的标准处置是回滚。回滚前先停止灰度放量，并记录环境快照供事后复盘。
```

三个读点：

- **2→4** 复现了 §6.1 的字节码链条：`ingest` 调无 ID 的 `addAll` → `generateIds` → 逐条 `randomUUID`——同一份内容拿到全新 ID，库只当它是新数据；
- **removeAll 归零** 成立的前提是 InMemory 实现了 `removeAll(Filter)`（§6.1 方案一的依赖条件），而匹配键 `doc_id` 是摄取端写进元数据的业务键——先删后加的三件套（业务键、按键删、再摄取）一个都不能少；
- top1 `score=1.0000` 且文本含"环境快照"——v2 的新口径已可被检索，v1 旧口径（"避免问题版本继续扩散"）已不在库内：**先删后加把"删旧版 + 写新版"收敛到同一个 `doc_id` 幂等键上**。

#### 场景五：电商客服——标题拼进片段的召回增益（确定性·实跑）

- **业务现场**：客服 FAQ 库每条记录是"标题+答案"，入库后用户问"退货的快递费谁出"要能命中退货条目。
- **痛点**：答案文本里往往没有标题的关键词（"运费"只出现在标题里）——只嵌答案文本，片段丢了标题信息，问法对不上；而且裸答案离开标题不知所云。
- **落点**：§6 `textSegmentTransformer`——段级加工把文档标题拼到每个片段开头（检索召回的经典增益）。
- **设计要点**：裸段版与标题版**共用一个库**（先裸后标题依次摄取），同一查询搜 top2——两版片段同场竞技，分数差就是增益本身。

```java
// src/main/java/test/test90/Scene05TitleBoost.java
package test.test90;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;

/**
 * 场景五：电商客服——标题拼进片段的召回增益。
 * FAQ 的"标题+答案"被切开后，答案文本常常丢掉标题里的关键词条：
 * textSegmentTransformer 把文档标题拼到每个片段开头（§6 经典增益），同查询对比两版片段的检索表现。
 * 全程零网络：嵌入用词表 stub，分数可复算。
 */
public class Scene05TitleBoost {

    public static void main(String[] args) {
        EmbeddingModel embeddingModel = new KeywordEmbeddingModel();
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();

        // 两个摄取器共用一个库：裸段版直接切；标题版先把文档标题拼进每个片段文本
        EmbeddingStoreIngestor plain = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(60, 10))
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();
        EmbeddingStoreIngestor boosted = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(60, 10))
                .textSegmentTransformer(seg -> TextSegment.from( // 段级加工：标题拼到段首
                        seg.metadata().getString("title") + "\n" + seg.text(),
                        seg.metadata()))                         // 元数据原样保留
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();

        // 两条 FAQ：答案文本不含标题里的关键词（"运费"只在标题里）——这就是增益的来源
        List<Document> faqs = List.of(
                Document.from("由商家承担，买家先垫付，审核通过后原路返还。",
                        Metadata.from("title", "退货运费谁承担？")),
                Document.from("下单时在结算页勾选，每单限用一张。",
                        Metadata.from("title", "优惠券怎么用？")));

        plain.ingest(faqs);     // 先入裸段版（doc 元数据不含版本标记，靠文本形态区分）
        boosted.ingest(faqs);   // 再入标题版

        // 同一查询搜 top2：标题版应排在裸段版前面——多命中了"运费"词条
        System.out.println("== 检索：退货的快递费谁出（top2 两版同库对比）==");
        List<EmbeddingMatch<TextSegment>> matches = store.search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(embeddingModel.embed("退货的快递费谁出").content())
                        .maxResults(2)
                        .build())
                .matches();
        for (int i = 0; i < matches.size(); i++) {
            String text = matches.get(i).embedded().text().replace("\n", " ⏎ ");
            System.out.printf("[%d] score=%.4f | %s%n", i + 1, matches.get(i).score(), text);
        }
    }

    // 词表嵌入 stub：7 维 = 第 0 维恒 1 的基底 + 6 个电商词命中位——纯查表，零网络零随机
    static final class KeywordEmbeddingModel implements EmbeddingModel {
        private static final String[] VOCAB = {"运费", "退货", "换货", "保修", "下单", "优惠券"};

        @Override // embed→doEmbed 的默认实现最终汇到 embedAll（接口方法全 default，1.22.0 javap 实证）
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            return Response.from(segments.stream().map(s -> Embedding.from(vector(s.text()))).toList());
        }

        private static float[] vector(String text) {
            float[] v = new float[VOCAB.length + 1];
            v[0] = 1.0f; // 基底维保证任意文本向量非零，余弦恒有定义
            for (int i = 0; i < VOCAB.length; i++) {
                if (text.contains(VOCAB[i])) {
                    v[i + 1] = 1.0f;
                }
            }
            return v;
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 检索：退货的快递费谁出（top2 两版同库对比）==
[1] score=0.9082 | 退货运费谁承担？ ⏎ 由商家承担，买家先垫付，审核通过后原路返还。
[2] score=0.8536 | 由商家承担，买家先垫付，审核通过后原路返还。
```

三个读点：

- **同一段内容、两版文本、0.9082 对 0.8536**：标题版多命中了"运费"词条（查询只含"退货"时，裸段版与查询只共享基底维度）。stub 下这个分数差可在纸面复算；真实嵌入模型同理——**标题把查询词带进了片段文本**，机制与模型无关；
- **增益不只是分数**：[2] 的裸段文本"由商家承担，买家先垫付…"离开标题不知所云——检索结果要直接展示给客服/用户时，片段自明性（一眼看懂在答什么）比 0.05 的分数差更值钱；
- `textSegmentTransformer` 返回的是**新的** `TextSegment`（`TextSegment.from(拼好的文本, 元数据原样保留)`）——§6 builder 表"段级加工"的落地形态：标题进文本、元数据不丢。

#### 场景六：内容与媒体——批量稿件的容错摄取报表（确定性·实跑）

- **业务现场**：内容中台每天定时把一批稿件入库，队列里混着正式稿、命名带"草稿-"前缀的废稿、偶尔还有空文件。
- **痛点**：一份坏稿（空文件）让整批摄取任务失败——夜里两点定时任务挂掉，早上没人知道哪些稿进了库；草稿不该进知识库，但"报错断批"和"静默入库"都不对。
- **落点**：§3 解析器契约——空文档在解析期抛 `BlankDocumentException`（逐份 try/catch 隔离）；§6 `documentTransformer`——返回 null 即丢弃、不报错。
- **设计要点**：两道防线各管一类坏稿——解析失败**逐份隔离**（坏一份记一份），草稿在管道第一站被 transformer 静默丢弃；末尾输出三态报表（入库/丢弃/失败），每个文件都有归宿，`store.size()` 做终局对账。

```java
// src/main/java/test/test90/Scene06IngestReport.java
package test.test90;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.loader.FileSystemDocumentLoader;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 场景六：内容与媒体——批量稿件的容错摄取与报表。
 * 摄取队列里混着草稿与空稿：坏稿不许让整批任务失败。
 * 两道防线：空稿在解析期抛 BlankDocumentException（逐份 try/catch 转失败计数）；
 * 草稿由 documentTransformer 返回 null 丢弃（§6：返回 null 即不入库、不报错）。
 */
public class Scene06IngestReport {

    public static void main(String[] args) throws Exception {
        // 造队列：2 份正式稿 + 1 份草稿（文件名约定）+ 1 份空稿
        Path inbox = Files.createTempDirectory("test90-inbox");
        Path ok1 = write(inbox, "选题日报.txt", "今日选题聚焦向量检索落地。定稿前需要补充基准测试数据。");
        Path draft = write(inbox, "草稿-周一专稿.txt", "周一专稿还在写，这部分内容不应进入知识库。");
        Path empty = write(inbox, "空稿.txt", "   "); // 空白稿：解析期 isBlank 即抛（1.22.0 字节码实证）
        Path ok2 = write(inbox, "终稿-周五特稿.txt", "周五特稿已定稿，讲 EmbeddingStore 的选型与替换路径。");
        List<Path> queue = List.of(ok1, draft, empty, ok2);

        // 第一道防线：逐份加载——空稿在解析期抛 BlankDocumentException，坏稿只记失败不拖垮整批
        List<Document> pass = new ArrayList<>();
        int parseFailed = 0;
        for (Path path : queue) {
            try {
                pass.add(FileSystemDocumentLoader.loadDocument(path));
            } catch (BlankDocumentException e) {
                parseFailed++; // 空稿：解析器直接抛（TextDocumentParser isBlank 字节码实证）
            }
        }

        // 第二道防线：documentTransformer 按"草稿-"文件名约定返回 null——丢弃不入库
        EmbeddingModel embeddingModel = new KeywordEmbeddingModel();
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .documentTransformer(doc -> doc.metadata().getString(Document.FILE_NAME).contains("草稿")
                        ? null   // 返回 null 即丢弃该文档（§6 builder 表）
                        : doc)
                .documentSplitter(DocumentSplitters.recursive(60, 10))
                .embeddingModel(embeddingModel)
                .embeddingStore(store)
                .build();
        ingestor.ingest(pass); // 只喂通过加载的稿件；草稿在管道第一站被丢弃

        // 摄取报表：三态分明，库里只有正式稿
        System.out.println("== 稿件批处理报表 ==");
        System.out.println("队列 " + queue.size() + " 份：入库 " + (queue.size() - parseFailed - 1)
                + " / 草稿丢弃 1 / 空稿解析失败 " + parseFailed);
        for (Path path : queue) {
            String name = path.getFileName().toString();
            if (name.contains("草稿")) {
                System.out.println("  " + name + " → 草稿丢弃（documentTransformer 返回 null）");
            } else if (name.contains("空稿")) {
                System.out.println("  " + name + " → 解析失败（BlankDocumentException，只记失败不断批）");
            } else {
                System.out.println("  " + name + " → 入库");
            }
        }
        System.out.println("库内片段数 = " + store.size() + "（草稿与空稿都不在库内）");
    }

    // 写一份稿件到收件箱目录，返回文件路径
    private static Path write(Path dir, String fileName, String content) throws Exception {
        Path path = dir.resolve(fileName);
        Files.writeString(path, content);
        return path;
    }

    // 词表嵌入 stub：5 维 = 第 0 维恒 1 的基底 + 4 个内容工序词命中位——纯查表，零网络零随机
    static final class KeywordEmbeddingModel implements EmbeddingModel {
        private static final String[] VOCAB = {"选题", "定稿", "排版", "校对"};

        @Override // embed→doEmbed 的默认实现最终汇到 embedAll（接口方法全 default，1.22.0 javap 实证）
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            return Response.from(segments.stream().map(s -> Embedding.from(vector(s.text()))).toList());
        }

        private static float[] vector(String text) {
            float[] v = new float[VOCAB.length + 1];
            v[0] = 1.0f; // 基底维保证任意文本向量非零，余弦恒有定义
            for (int i = 0; i < VOCAB.length; i++) {
                if (text.contains(VOCAB[i])) {
                    v[i + 1] = 1.0f;
                }
            }
            return v;
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 稿件批处理报表 ==
队列 4 份：入库 2 / 草稿丢弃 1 / 空稿解析失败 1
  选题日报.txt → 入库
  草稿-周一专稿.txt → 草稿丢弃（documentTransformer 返回 null）
  空稿.txt → 解析失败（BlankDocumentException，只记失败不断批）
  终稿-周五特稿.txt → 入库
库内片段数 = 2（草稿与空稿都不在库内）
```

三个读点：

- **空稿死在解析期**：`TextDocumentParser` 读入后 `isBlank()` 即抛 `BlankDocumentException`（字节码实证），异常在 `loadDocument` 就冒出来——所以逐份 try/catch 能把"整批失败"降级为"一份失败计数"，这正是 §3 解析器契约"空文档抛 `BlankDocumentException`"的生产用法；
- **草稿死在管道第一站**：`documentTransformer` 返回 null 后该文档不入库、不报错（§6 builder 表的"返回 null 即丢弃"）——文件名约定（`草稿-` 前缀）是最简单的过滤闸，生产可换成元数据状态位；
- **`库内片段数 = 2` 是终局对账**：报表三态是流程视角，库内计数是结果视角——两边对上（2 份正式稿各 1 段），运营对账才闭环。

❓ 一问自查：为什么六个场景的预期输出能**全部逐字照抄**？stub 嵌入在确定性里扮演什么角色？（答案：六个场景的代码路径里零模型 HTTP——嵌入由词表 stub 进程内查表完成，向量只由"业务词是否命中"决定，余弦分数可在纸面复算；解析异常、副本翻倍、removeAll、filter 过滤、null 丢弃全是纯框架 API 的确定性行为。stub 保证"照抄即可复现"，换上 §5 的 bge-small-zh 后排序结论不变但分数随模型漂移——那时预期输出就要按本夹两档口径降为形态档。）

## 9. 场景边界与架构师坑位

**适用场景**：文档问答的知识底座（本篇管"存得对"）；增量索引的定时任务（Ingestor 可重跑，配合 store 的 remove 按 id 更新）；分级切分（标题拼段、按租户打标）。

**不适用场景**：InMemoryEmbeddingStore 上生产（线性扫描 + 快照持久化只配教学/PoC）；把切分参数当"配一次就完"——切分粒度对召回质量的影响需要评测驱动（教程 16 夹评估主题）。另：图文混合文档 Document 目前只承载文本——图文走多模态模型的另一条路。

坑位清单：

1. **SPI 隐式装配的环境依赖**：classpath 上出现两个 `EmbeddingModelFactory` 时，运行期才抛 "Conflict: multiple embedding models"——**生产代码永远显式传参**（案例中的纪律）；
2. **默认切分即灾难**：Ingestor 不传 splitter 且 SPI 找不到时，整个文档变成一个段——大文档直接废掉检索粒度；
3. **`recursive` 双重语义**：传不传 estimator 决定 token/字符口径——同一组数字含义完全不同；
4. **minScore 口径不可移植**：`(1+cos)/2` 只是内存库口径，各向量库 score 归一方式不同，阈值按 store 实测标定；
5. **中文双缺口**：句切分模型是英文的（overlap 退化）+ 嵌入默认生态是英文——中文库两个都要显式换。

## 10. 规格参考：本篇用到的全部 API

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

## 11. 小结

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

2026-10-24 基础篇深化（§3.1 三类加载器方法族与元数据键、DocumentSource SPI、远程 loader 模块清单；§4.1 七种切分器构造签名与选型判据 + 中文正则切分代码；§5.1 maxSegmentsPerBatch=2048/maxRetries=2 与限流三症状，均 javap 实证；§6.1 默认随机 ID 与 InMemory 非 upsert 的字节码实证 + 三种幂等方案；修复迭代24合并遗留的 §9 表格截断行；自测补 7-10 + 本篇之后的路）。2026-11-14 企业级应用场景批次（新 §8 企业级应用场景：15 行六行业速查总表 + 六场景 demo 工程 test90 纯 Java main，**全确定性口径**——嵌入用文内词表 stub `KeywordEmbeddingModel`（实现 §5 EmbeddingModel 接口、只覆写 embedAll：1.22.0 接口方法全 default，embed→doEmbed 默认实现汇到 embedAll，字节码实证），六场景零网络零 Key 零 LLM 调用、/tmp 实跑原文逐字取证 + 双跑 diff 一致；字节码实证沉淀：切分器 index 键经 `String.valueOf(int)` → `Metadata.put(String,String)` 以 String 形态写入、TextDocumentParser `isBlank()` 即抛 BlankDocumentException、recursive 中文 60 字符切口实测落在词中间〔"千分之三"被拦腰切断的实跑证据〕、正则句切段可跨段落边界）；原 §8 场景边界→§9、§9 规格参考→§10、§10 小结→§11（篇内 § 引用全落 §1-§7 零改挂，外部引用仅项目 35 引 §2/§3 在插入点之前不受累）；新 API 唯一增补 = `store.size()`（InMemory 实例方法非接口方法，首现处一行规格）。
