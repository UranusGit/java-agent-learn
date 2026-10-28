# RAG 进阶：检索编排

> **定位**：本篇讲 RAG 的检索侧（在线）——`DefaultRetrievalAugmentor` 五组件管线每一段怎么配、Naive RAG 与 Advanced RAG 的真实关系、查询改写与路由怎么提质量、多租户过滤的正确姿势与它的静默失败红线、以及"检索当工具"的 Agentic 演进。本篇另给检索器族与 `ContentRetriever` 接口规格、QueryTransformer/Router 扩展点、重排的接入点与过滤顺序。读者画像：已跑通 07 篇摄取管道的开发者。前置阅读：[教程 27-LangChain4j框架/07-RAG基础：摄取管道]。所有签名以本地 jar javap 实证为准。

## 1. 地图：五组件管线

检索增强不是"查一下向量库"一个动作，而是一条可插拔管线。`DefaultRetrievalAugmentor` 把它定型为五段，每段一个接口、每接口多个官方实现：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 320, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    Q["Query<br/>用户消息包装"] -->|"原始 Query"| T["① QueryTransformer<br/>改写/压缩/扩写"]
    T -->|"改写后的 Query（可多条）"| R["② QueryRouter<br/>选检索器"]
    R -->|"按路由分发"| RS["③ ContentRetriever ×N<br/>向量库/全网搜索"]
    RS -->|"命中 TextSegment ×N"| AG["④ ContentAggregator<br/>RRF 融合 / 重排"]
    AG -->|"融合排序后的片段"| IN["⑤ ContentInjector<br/>拼进用户消息"]
    IN -->|"增强后的 UserMessage"| LLM["增强后的请求 → ChatModel"]
```

这条管线用图不用表：**每段边上的产物形态就是下一段的输入契约**——五个组件接口的衔接关系顺着流向读，表格列得出组件清单，列不出"谁把什么交给谁"。

**先立核心转念**：直觉认为"Naive RAG 和 Advanced RAG 是两套东西"，但源码事实是——`AiServices.contentRetriever(r)` 内部就是 `DefaultRetrievalAugmentor.builder().contentRetriever(r).build()`（`AiServices.java` 926-928 行）——**Naive RAG 就是五组件全用缺省值的 Advanced RAG**。没有两套系统，只有一套管线的两种配置深度。口诀：**"检索五组件，Naive 是默认配置单。"**

五段的缺省值先立此存照（builder 不配时的行为）：转换器 = 直通；聚合器 = RRF 融合；注入器 = 默认模板拼接；**检索器或路由器必须二选一**（都不配 build 失败）；执行器 = 无界 cachedThreadPool（坑，§6）。

## 2. 基础案例：Naive RAG 端到端

接 07 篇的内存库，配上模型就是一个能答问题的 RAG——注意数据流里"检索发生在模型调用之前"：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant U as 业务代码
    participant P as AiService 代理
    participant A as RetrievalAugmentor
    participant S as 向量库
    participant M as ChatModel

    U->>P: assistant.chat("RAG 分几个阶段？")
    P->>A: augment(原始 UserMessage)
    A->>S: search(嵌入 + maxResults/minScore)
    S-->>A: TextSegment ×N
    A-->>P: 增强后 UserMessage（原文+资料拼接）
    P->>M: chat(增强消息)
    M-->>P: AiMessage
    P-->>U: 答案（Result<T>.sources() 可拿来源）
```

```java
// src/main/java/demo/l4j/NaiveRagDemo.java
package demo.l4j;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

public class NaiveRagDemo {

    interface Librarian {
        @SystemMessage("只根据提供的资料回答，资料里没有就说不知道")
        Result<String> ask(String question);   // Result 包装：sources() 拿检索来源
    }

    public static void main(String[] args) {
        EmbeddingModel embeddingModel = new BgeSmallZhV15EmbeddingModel();
        InMemoryEmbeddingStore<TextSegment> store = RagData.prepare(embeddingModel); // 07 篇摄取，复用

        // 检索器：Naive RAG 的全部配置就在这——topK 与阈值
        ContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(store)
                .embeddingModel(embeddingModel)     // 显式传：不走 SPI 隐式装配
                .maxResults(3)                      // 默认就是 3，显式写出防踩默认值
                .minScore(0.6)                      // 内存库口径的 (1+cos)/2 相关度
                .build();

        ChatModel chatModel = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        Librarian librarian = AiServices.builder(Librarian.class)
                .chatModel(chatModel)
                .contentRetriever(retriever)        // Naive RAG 入口：内部包成缺省五组件的 Augmentor
                .build();

        Result<String> r = librarian.ask("LangChain4j 的 RAG 分几个阶段？");
        System.out.println("答案: " + r.content());
        r.sources().forEach(c -> System.out.println("[来源] " + c.textSegment().text())); // 来源回传
    }
}
```

**✅ 立即验证**：预期输出 `答案: 分索引与检索两个阶段。` 式回答 + 1-2 行 `[来源]` 片段。判定标准：答案内容来自资料而非模型自由发挥（改个资料里的数字重跑能验证）。失败排查：答案与资料无关——`minScore` 太低放进无关块，或 system 的"只根据资料"被无视（换更强表述）；`sources()` 为空——返回类型必须是 `Result<T>` 才有 sources（String 返回拿不到）。

## 3. 查询改写与路由：质量与成本的两个杠杆

**QueryTransformer**（`Collection<Query> transform(Query)`）三个官方实现：

| 实现 | 机制 | 适合 |
|---|---|---|
| `DefaultQueryTransformer` | 直通 | 缺省 |
| `CompressingQueryTransformer` | 用 LLM 把对话历史压缩成独立查询（指代消解："它住哪"→"John 住哪"） | 多轮对话 RAG 的第一杠杆 |
| `ExpandingQueryTransformer` | LLM 把查询扩写成 n 条（默认 `DEFAULT_N = 3`）平行检索 | 单查询覆盖不足时 |

**QueryRouter**（`Collection<ContentRetriever> route(Query)`）决定"这单派给谁"：`DefaultQueryRouter` 广播到全部检索器；`LanguageModelQueryRouter` 让 LLM 按检索器描述选路（解析失败走 `FallbackStrategy`：`FAIL` 或 `ROUTE_TO_ALL`）；**1.22 新增 `DecisionModelQueryRouter`**——用 02 篇的决策模型做结构化选路，带 `minProbability` 概率阈值，**没人能答就不检索**（省一次向量查询）。路由与转换器一样可组合：扩写出的 3 条查询各自路由，天然多路并行。

### 3.1 两个接口的扩展契约：改写与路由都能自己写

五组件里最常被定制的是第 ① 与第 ② 段。javap 给出的接口面小得出奇——正因如此，扩展成本很低：

| 接口 | 抽象方法 | 异步方法（default） | 实现形态 |
|---|---|---|---|
| `QueryTransformer` | `Collection<Query> transform(Query)` | `CompletableFuture<Collection<Query>> transformAsync(Query)` | 一个输入 Query → 多个 Query（直通/压缩/扩写/自定义） |
| `QueryRouter` | `Collection<ContentRetriever> route(Query)` | `CompletableFuture<Collection<ContentRetriever>> routeAsync(Query)` | 一个 Query → 本次参与检索的检索器集合 |

**路由器的兜底策略有三个值，不是两个**（`FallbackStrategy` 枚举 javap 实证）：

| 值 | 行为 | 适用 |
|---|---|---|
| `FAIL` | 选路失败直接抛异常 | 强一致场景：宁可报错也不答错 |
| `ROUTE_TO_ALL` | 失败时广播到所有检索器 | 可用性优先：多查总比不查好 |
| `DO_NOT_ROUTE` | 失败时不检索，按无资料回答 | 成本敏感：寒暄/闲聊不该打向量库 |

> **补正**：§3 正文说 `LanguageModelQueryRouter` 的 fallback 是 `FAIL` 或 `ROUTE_TO_ALL`，那是常见两档；枚举实际有三个值（含 `DO_NOT_ROUTE`），`DecisionModelQueryRouter` 同用这三个值。选型时把“失败时要不要花钱检索”当成独立决策，而不是默认 `ROUTE_TO_ALL`。

自定义改写器只需实现一个方法；唯一不能忘的是**新 Query 必须带原 `metadata()`**（`Query.from(text, query.metadata())`）——多租户参数半路丢失就是从这里开始的。**扩展判据**：改写器管“问得对不对”，路由器管“去哪里找”，先改写再路由。

## 4. 检索器全参数与聚合重排

`EmbeddingStoreContentRetriever` 的 builder 全参数（javap 实证，检索行为的全部旋钮）：

| 方法 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `embeddingStore` | `EmbeddingStore<TextSegment>` | 必填 | — |
| `embeddingModel` | `EmbeddingModel` | SPI | 显式传（生产纪律） |
| `maxResults` / `minScore` / `filter` | 静态值 | 3 / 0.0 / null | topK 与阈值与过滤 |
| `dynamicMaxResults / dynamicMinScore / dynamicFilter` | `Function<Query,T>` | — | **按查询动态取值**（多租户的关键，§5） |
| `embeddingInputType` | `EmbeddingInputType` | null | 设 `QUERY` 与摄取端 `DOCUMENT` 配对（07 篇） |
| `offloadBlocking` | `boolean` | false | 异步链路阻塞降级开关（§6） |
| `displayName` | `String` | "Default" | 日志辨识 |

**文档漂移红线**：官方 rag.md 写的 `EmbeddingStoreContentRetriever.from(store, model)` 双参工厂**在 jar 里不存在**（javap 实证只有 `from(EmbeddingStore)` 单参）——照抄编译不过，用 builder 或双参构造器。

检索结果的多路汇聚在 **ContentAggregator**：`DefaultContentAggregator` 做**两阶段 RRF**（Reciprocal Rank Fusion，先同查询多列表融合、再跨查询融合——`ReciprocalRankFuser.fuse` 是公式本体）；要质量升级就换 `ReRankingContentAggregator`——用 `ScoringModel`（Cohere rerank / 本地 ONNX 交叉编码器，供应商模块**需引入依赖**）对候选重打分重排，命中分写进 `ContentMetadata.RERANKED_SCORE`。它的一个硬约束：`DEFAULT_QUERY_SELECTOR` 要求查询 Map **恰好一条**，配 `ExpandingQueryTransformer`（多查询）时必须自定义 querySelector——否则运行期 `IllegalStateException`。最后 **ContentInjector** 把内容拼进消息：`DefaultContentInjector` 默认模板在原文后追加 "Answer using the following information:" + 各片段；自定义模板**必须含 `{{userMessage}}` 与 `{{contents}}` 两个变量**。注入是纯内存操作（无异步版）。

### 4.1 检索器族：内建只有两类，关键词/混合靠“存储侧 + 自定义”

`ContentRetriever` 是第 ③ 段的唯一契约，javap 的接口面只有四个方法：

| 方法 | 签名 | 说明 |
|---|---|---|
| `retrieve` | `List<Content> retrieve(Query)` | 同步检索，返回 0..N 条内容 |
| `retrieveAsync` | `CompletableFuture<List<Content>> retrieveAsync(Query)` | default 实现，异步链路用 |
| `addListener` / `addListeners` | 返回 `ContentRetriever` | 装饰器模式挂观测钩子（14 篇） |

1.22 主仓**内建的检索器只有两类**、外加一个装饰器（jar 全量扫描实证）：

| 实现 | 检索方式 | 依赖 | 适用 |
|---|---|---|---|
| `EmbeddingStoreContentRetriever` | 向量相似度（§4 全参表） | `EmbeddingStore` + `EmbeddingModel` | 语义检索的主形态 |
| `WebSearchContentRetriever` | 全网搜索 | `WebSearchEngine`（Tavily/SearchApi/Google CSE 等模块） | 时效性知识、站外补充 |
| `ListeningContentRetriever` | 装饰器（包私有） | 由 `addListener` 自动包裹 | 不直接 new |

**关键词检索与混合检索没有通用内建实现**。官方 RAG 文档原话：全文与混合检索“目前只由 Azure AI Search 与 Elasticsearch 集成支持”（`AzureAiSearchContentRetriever` / `ElasticsearchContentRetriever`）[`1`](https://docs.langchain4j.dev/tutorials/rag)——这两个模块本机未下载，**类名与构造器需引入依赖后 javap 复核**。想在其他存储上做混合检索，两条路：

1. **存储侧**：让 `EmbeddingStore` 实现利用 `EmbeddingSearchRequest.query()`（1.22 新增的原始查询文本字段）在内部做“向量 + 关键词”融合，检索器仍用 `EmbeddingStoreContentRetriever`；
2. **检索器侧**：自己实现 `ContentRetriever`，在 `retrieve` 里并行调“向量检索 + 关键词检索”，再用 RRF 合并——融合逻辑参考 `ReciprocalRankFuser`。

```java
// 自定义混合检索器骨架：向量 + 关键词，RRF 合并（概念代码，import 省略）
static class HybridRetriever implements ContentRetriever {
    private final EmbeddingModel embeddingModel;      // 向量路：语义召回
    private final EmbeddingStore<TextSegment> store;
    private final KeywordIndex keywordIndex;          // 关键词路：Lucene/ES/数据库均可

    @Override
    public List<Content> retrieve(Query query) {
        var vector = store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(embeddingModel.embed(query.text()).content().vector())
                .query(query.text())                  // 1.22 钩子：支持混合检索的 store 会用到
                .maxResults(20).build()).matches().stream()
                .map(m -> Content.from(m.embedded())).toList();
        var keyword = keywordIndex.search(query.text(), 20);   // 两路各取候选
        return ReciprocalRankFuser.fuse(List.of(vector, keyword)); // 按名次融合，抹平分数量纲
    }
}
```

### 4.2 重排的接入点与过滤顺序：先粗排、再精排、最后截断

重排不是第六个组件，而是第 ④ 段 `ContentAggregator` 的一个实现。`ReRankingContentAggregator` 的构造面（javap 实证）：

| 构造器/Builder 方法 | 语义 |
|---|---|
| `(ScoringModel)` | 只重排，不额外截断 |
| `(ScoringModel, querySelector, Double minScore)` | 重排后按**重排分**过滤 |
| `(ScoringModel, querySelector, Double minScore, Integer maxResults)` | 再截断到 topN |
| `builder().scoringModel(...).querySelector(...).minScore(...).maxResults(...)` | 同上，推荐形态 |

`ScoringModel` 的抽象方法只有一个：`Response<List<Double>> scoreAll(List<TextSegment>, String query)`——`score(String,String)` 与 `score(TextSegment,String)` 是 default 便利方法，异步 `scoreAsync` 也是 default。**关键理解**：重排是“查询 × 候选”逐对打分，成本随候选数线性增长；所以正确的管道是**先用向量检索粗排 topK（如 20-50），再对这小批做精排**，而不是把全库丢给重排器。

过滤发生的位置决定语义，三者不能混：

| 过滤点 | 参数 | 作用对象 | 典型用途 |
|---|---|---|---|
| 存储侧 | `EmbeddingStoreContentRetriever.filter/dynamicFilter` | 向量库里的**全部数据** | 多租户、权限、文档类型（必须下推） |
| 检索侧 | `maxResults/minScore`（检索器） | 检索返回的候选 | 控制候选规模与低质召回 |
| 重排侧 | `ReRankingContentAggregator.minScore/maxResults` | **重排后的分数** | 精排质量门槛与最终注入条数 |

**顺序铁律**：`filter`（存储侧，越早越省）→ 向量 topK → RRF 融合 → 重排 → 重排分过滤/截断 → 注入。把租户过滤放到重排后才做，等于“先把别人的资料查出来再扔掉”——既浪费算力，也可能在日志/缓存里泄露（§5 红线）。

**判据一句话**：`DefaultContentAggregator` 用名次融合解决“多路怎么合”，`ReRankingContentAggregator` 用交叉编码器解决“哪条最相关”——前者便宜、后者准；候选少且质量敏感才上重排，别把重排当默认配置。

## 5. 多租户过滤：正确姿势与静默失败红线

多租户 RAG 的标准手法是**动态过滤器**——从查询元数据里取租户 ID（03 篇的 `InvocationParameters` 在这里接上头）：

```java
// 多租户检索器：每个查询按其携带的租户参数动态过滤（概念骨架，接 07 篇 tenantId 元数据）
ContentRetriever tenantAware = EmbeddingStoreContentRetriever.builder()
        .embeddingStore(store)
        .embeddingModel(embeddingModel)
        .dynamicFilter(query ->                      // 每次检索时求值，非构建期固化
                metadataKey("tenantId").isEqualTo(currentTenant(query))) // 取自 Query.metadata 的调用参数
        .build();
```

**红线必须完整复述**：`filter` / `dynamicFilter` 的过滤行为依赖**向量库实现支持 Filter**——支持矩阵是碎片化的（官方文档逐家标注）。如果你的 store 不支持，行为是**静默不过滤、全库可见**——这是租户越权级事故，不能依赖接口默认兜底。架构对策三条：选型时核对 store 的 filter 支持矩阵；集成测试断言"租户 A 查不到租户 B 的块"；在生产 store 上做越权渗透用例。这条与教程 12 夹 Agent 安全的"数据隔离"结论在框架层呼应。

## 6. 异步与线程模型：fail-loud 升级雷

同步路径下，多检索器/多查询用 builder 的 `executor(...)` 并行，**同步调用会 join 阻塞调用线程**；默认执行器是 keepAlive 1 秒的无界 cachedThreadPool——检索扇出大时线程数不可控，生产自建有界池。异步/响应式 AI Service（03 篇）走 `augmentAsync`，1.20 起**全链路 fail-loud**：管线组件的异步方法默认抛 `AsyncNotSupportedException`，两条出路——组件换真异步实现，或 `offloadBlocking(true)` 把阻塞调用甩到共享执行器（**Java 21+ 是虚拟线程**）。从同步代码迁异步 AI Service 时，这是最常见的运行期炸点（05 篇记忆、07 篇嵌入、本篇检索三层都有同款开关）。

## 7. RAG-as-a-Tool：检索当工具的 Agentic 演进

`retrievalAugmentor` 是**硬管线**——每次调用必检索（寒暄也打向量库）。把检索包成 `@Tool`（04 篇）则由模型决定何时检索：

```java
// LangChain4j 1.22.0：RAG as a Tool（官方 ai-services 文档正式化的形态）
static class SearchTool {
    private final ContentRetriever retriever;
    SearchTool(ContentRetriever retriever) { this.retriever = retriever; }

    @Tool("搜索 LangChain4j 与 RAG 配置相关的技术资料；寒暄或闲聊不要调用") // 描述 = 模型判断是否检索的唯一依据
    public String search(String query) {
        return retriever.retrieve(new Query(query)).stream()   // 手动触发一次检索
                .map(c -> c.textSegment().text())
                .collect(java.util.stream.Collectors.joining("\n\n"));
    }
}
// 挂载：AiServices.builder(Assistant.class).tools(new SearchTool(retriever)).build()——不再挂 augmentor
```

两种"Agentic RAG"的粒度对比：**工具级**（本节，LLM 每次对话自行决定，省寒暄成本、但多了决策不确定性）与**路由级**（§3 的 `DecisionModelQueryRouter`，管线内低概率不检索）。检索质量可控性要求高的用管线，成本敏感、对话形态多变的用工具。这是 15 篇三方选型里"Agentic RAG"话题的 LangChain4j 形态。

## 8. 场景边界与架构师坑位

**适用场景**：多轮对话 RAG（`CompressingQueryTransformer` 必配）；多知识库路由（多检索器 + LLM/决策路由）；多租户知识服务（dynamicFilter + 支持矩阵核对）；质量敏感场景（重排聚合）。

**不适用场景**：单轮精确查询的简单问答（Naive 足够，五组件定制是过度设计）；检索片段需要协议级溯源的审计场景——`DefaultContentInjector` 把片段拼成纯文本，结构语义丢失，需自定义 Injector 或从 `Result.sources()` 旁路取（对照：Spring AI Advisor 保留 Message 结构，见 [教程 23-SpringAI2-API基准]）。另：组件全默认的「伪 Advanced」不如 Naive——配了管线没做评测标定等于没配；强一致知识更新会被向量库最终一致 + 管线缓存放大陈旧性。

坑位清单（生产前逐条自查）：

1. **`storeRetrievedContentInChatMemory` 默认 true**：检索片段会写进对话记忆——多轮后 token 复利膨胀 + 历史被资料污染。多轮 RAG 显式 `false`（记忆只存原文，发给模型的仍是增强版）；
2. **多租户静默失败**：store 不支持 filter 时不报错、全库可见——测试断言兜底（§5）；
3. **重排的单查询限制**：`ReRankingContentAggregator` + 扩写查询必须自定义 querySelector；
4. **无界默认线程池**：自建有界 `executor(...)`；
5. **`from(store, model)` 不存在**：文档漂移，用 builder；
6. **异步迁移炸点**：三层的 `AsyncNotSupportedException` fail-loud（§6）；
7. **topK=3 / minScore=0 默认值**：显式写出并按评测标定，别让默认值上生产。

## 9. 规格参考：本篇用到的全部 API

| API | 关键签名/默认值 | 说明 |
|---|---|---|
| `RetrievalAugmentor.augment(AugmentationRequest)` | → `AugmentationResult`（chatMessage + contents） | 核心接口；`augmentAsync` 1.20+ fail-loud |
| `DefaultRetrievalAugmentor.builder()` | queryTransformer/queryRouter/contentRetriever/contentAggregator/contentInjector/executor/offloadBlocking | router 与 retriever 二选一 |
| `rag.query.Metadata` | `chatMessage()`（**不是** `userMessage()`）/ systemMessage / chatMemoryId / invocationContext / invocationParameters | 文档漂移点 |
| `CompressingQueryTransformer(ChatModel)` | 指代消解 | 多轮 RAG 必配 |
| `ExpandingQueryTransformer(ChatModel[, n])` | `DEFAULT_N = 3` | 扩写 |
| `LanguageModelQueryRouter` | `(ChatModel, Map<ContentRetriever,String>)` + FallbackStrategy | LLM 选路 |
| `DecisionModelQueryRouter` | `(DecisionModel, Map<...>)` + minProbability/fallbackStrategy/maxMessages | 1.22 新 |
| `EmbeddingStoreContentRetriever.builder()` | 全参表见 §4 | `from(store, model)` 不存在 |
| `DefaultContentAggregator` | 两阶段 RRF | 缺省 |
| `ReRankingContentAggregator(ScoringModel[, querySelector, minScore, maxResults])` | 单 Query 限制 | 重排 |
| `DefaultContentInjector([PromptTemplate][, metadataKeys])` | 模板必含 `{{userMessage}}`/`{{contents}}` | 注入 |
| `AiServices.contentRetriever / retrievalAugmentor / storeRetrievedContentInChatMemory` | 三者互斥；布尔默认 true | 挂接三口 |
| `Result<T>.sources()` / `TokenStream.onRetrieved(Consumer<List<Content>>)` | 来源回传双出口 | — |

## 10. 小结

金句收束：**Naive 是默认配置单，Advanced 是全旋钮厨房——RAG 的质量不在向量库，在五组件的每一格配置里。**

合上书自测：

1. Naive RAG 与 Advanced RAG 的源码级关系是什么？
2. 多轮对话 RAG 第一优先配哪个转换器？解决什么问题？
3. `dynamicFilter` 的静默失败指什么？三条架构对策是什么？
4. `ReRankingContentAggregator` 配扩写查询会炸在哪？怎么解？
5. `storeRetrievedContentInChatMemory` 默认值的两个副作用是什么？
6. 工具级与路由级 Agentic RAG 的取舍判据是什么？
7. 1.22 主仓内建的检索器只有哪两类？关键词/混合检索为什么没有通用实现？
8. `FallbackStrategy` 的三个值分别代表什么？`DO_NOT_ROUTE` 适合什么场景？
9. 重排应该接在管线的哪一段？为什么不能把全库丢给重排器？
10. 存储侧过滤、检索侧过滤、重排侧过滤的作用对象各是什么？顺序铁律为什么重要？

下一钩子：同一套统一 API 怎么落到 20+ 家供应商？下一篇拆供应商矩阵与适配层——OpenAI 双模块的故事、HTTP 客户端 SPI、以及自己写一个 `ChatModel` 实现的完整路径。

**本篇之后的路**：在线检索的质量上限已经拆完——回看 [教程 27-LangChain4j框架/07-RAG基础：摄取管道] 检查“存得对”是否成立，再进入 [教程 27-LangChain4j框架/09-模型供应商矩阵与适配层] 把检索所依赖的模型与嵌入落到具体供应商；多租户红线的治理纵深在教程 12 夹。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-core / 主模块 1.22.0 jar javap + 源码 DefaultRetrievalAugmentor/AiServices 921-944 行/EmbeddingStoreContentRetriever 核对；`from(store,model)` 与 `Metadata.userMessage()` 两条文档漂移为 jar 反证结论）。

2026-10-24 基础篇深化（§3.1 QueryTransformer/QueryRouter 抽象方法与异步 default、FallbackStrategy 三值补正（javap 实证）+ 自定义改写器代码；§4.1 ContentRetriever 四方法与内建检索器两类（jar 全量扫描），关键词/混合仅 Azure AI Search/Elasticsearch 的口径引官方 rag 文档并标需引入复核 + 混合检索器骨架；§4.2 ReRankingContentAggregator 构造面、ScoringModel 契约与三处过滤点的顺序铁律；修复迭代24合并遗留的 §9 表格截断行；自测补 7-10 + 本篇之后的路）。
