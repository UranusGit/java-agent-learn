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
                .apiKey(System.getenv("MODEL_API_KEY"))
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

检索结果的多路汇聚在 **ContentAggregator**：`DefaultContentAggregator` 做**两阶段 RRF**（Reciprocal Rank Fusion，先同查询多列表融合、再跨查询融合——`ReciprocalRankFuser.fuse` 是公式本体）；要质量升级就换 `ReRankingContentAggregator`——用 `ScoringModel`（Cohere rerank / 本地 ONNX 交叉编码器，供应商模块**需引入依赖**）对候选重打分重排，命中分写进 `ContentMetadata.RERANKED_SCORE`。它的一个硬约束：`DEFAULT_QUERY_SELECTOR` 要求查询 Map **恰好一条**，配 `ExpandingQueryTransformer`（多查询）时必须自定义 querySelector——否则运行期 `IllegalArgumentException`（2026-11-14 实跑修正：`Exceptions.illegalArgument` 抛的是 IAE，拦截话术见场景四）。最后 **ContentInjector** 把内容拼进消息：`DefaultContentInjector` 默认模板在原文后追加 "Answer using the following information:" + 各片段；自定义模板**必须含 `{{userMessage}}` 与 `{{contents}}` 两个变量**。注入是纯内存操作（无异步版）。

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

## 8. 企业级应用场景

前七节讲的是机制；这一节把机制接到六个行业现场——每个场景先用四句话讲清业务，再配一个**自包含 demo**（纯 Java 小工程，照抄即可跑）。六个场景共用一个工程 `test91`（§8.2 一次给全），全部锚定本篇已讲过的机制、零新 API——检索编排层（路由/改写/聚合/过滤）是纯框架 API，嵌入与打分两个"模型位"用**词典桩**替身：按"关键词词典出现位"组向量、同一文本必得同一向量，检索排序完全可预期，整条链路零模型调用零网络。

> **验证口径两档（为什么有的场景给原文、有的只给形态）**：**确定性场景**（一~五）走纯框架 API + 桩模型，代码路径里零模型调用——预期输出由代码决定，可逐字照抄（下文原文均为 /tmp 实跑取证，且双跑 diff 一致）；**LLM 调用场景**（六）"何时检索"由模型决策、回复是生成内容——只描述结构形态、**以实际返回为准**，demo 经 `mvn compile` 编译验证（编译通过 = 用到的 API 真实存在），绝不编造模型回复。
>
> 桩模型是合规替身不是简化欺骗：`EmbeddingModel` 接口的方法**全为 default**（javap 实证），覆写 `embed(String)` / `embedAll(List<TextSegment>)` / `dimension()` 三个即成桩；`ScoringModel` 的抽象方法只有 `scoreAll(List<TextSegment>, String)`（§4.2 规格表）。生产里换回真实嵌入模型与 Cohere rerank / 本地 ONNX 交叉编码器，管线代码一行不改。

### 8.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 金融与保险 | 合规条款库按业务线分库（产品条款/监管法规），问答要先选对库 | 一次广播全库既慢又把无关条款注入答案 | §3 QueryRouter 选路（场景一） |
| 金融与保险 | 条款问答候选多、注入条数有限，字面相似≠讲得对 | topK 截断把真正讲流程的条款挤掉 | §4.2 ReRankingContentAggregator 精排（场景四） |
| 金融与保险 | 重排服务不稳定时整条检索管线被拖住 | 重排是同步外呼，没设计降级路径 | §4.2 ScoringModel 契约（可换本地 ONNX 备选） |
| 电商与零售 | 售后咨询跨"政策库/物流库"，先分域再回答 | 单库检索答非所问，人工再分流一遍 | §3 QueryRouter + 空路由（场景一） |
| 电商与零售 | 客户追问"它怎么退"，指代全靠上下文 | 原句直查召回错档，答案张冠李戴 | §3.1 自定义改写器 + 元数据保真（场景二） |
| 电商与零售 | 大促政策临时改，存量知识要即时生效 | 检索端配好但摄取端没跟上，答案过期 | 07 篇摄取管道与本篇检索端配合 |
| SaaS 与企业服务 | 多租户共用一套知识检索服务 | 过滤依赖 store 支持矩阵，静默失败 = 越权 | §5 dynamicFilter + 体检断言（场景五） |
| SaaS 与企业服务 | 寒暄/闲聊也打向量库，费用随会话量空涨 | 硬管线每次调用必检索 | §3 空路由（场景一）+ §7 工具级（场景六） |
| SaaS 与企业服务 | 检索预算没人标定，topK 全默认 | `maxResults=3 / minScore=0` 默认值直接上生产 | §4 全参表 + §9 坑位 7 |
| IT 运维 | 值班助手只在真故障时才该查手册 | 寒暄也触发全管线检索 | §7 RAG-as-a-Tool（场景六） |
| IT 运维 | 排障对话多轮，每轮丢上下文 | "它又挂了"检索不到任何手册条目 | §3 压缩改写 + 05 篇记忆 |
| IT 运维 | 运维知识要"全文命中 + 语义相近"都召回 | 关键词检索无通用内建实现 | §4.1 混合检索两条路（场景三） |
| 企业知识管理 | 双路召回结果打架，没法直接比分 | 两路分数不同量纲，直接排序无意义 | §4 DefaultContentAggregator 两阶段 RRF（场景三） |
| 企业知识管理 | 审计要求检索结果可溯源到条目 | 默认注入拼成纯文本丢结构 | §9 不适用判据 + `Result.sources()` 旁路 |
| 在线教育 | 课程答疑跨"课程库 + FAQ 库" | FAQ 高频答案被课程长文淹没 | §3 路由分库 + §4.2 重排提权 |

### 8.2 demo 工程：test91（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（本夹正文惯例形态，非 Boot），逐场景一个 main 类。全部 demo **自包含**：嵌入桩、知识库、管线装配、main 都在类内，不引用本篇正文任何类，照抄即可独立运行。

```
test91/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test91/
    ├── Scene01MultiStoreRouter.java          # 场景一：多库路由 + 寒暄零检索（确定性·实跑）
    ├── Scene02PronounRewrite.java            # 场景二：查询改写指代消解（确定性·实跑）
    ├── Scene03HybridRrf.java                 # 场景三：混合检索 RRF 融合（确定性·实跑）
    ├── Scene04RerankGate.java                # 场景四：重排精排 + 单查询约束体检（确定性·实跑）
    ├── Scene05TenantIsolation.java           # 场景五：dynamicFilter 租户隔离体检（确定性·实跑）
    └── Scene06ManualAsTool.java              # 场景六：RAG-as-a-Tool（LLM·形态档）
```

pom.xml 全文（坐标与本夹 01 篇 §2 的 BOM 锁版口径逐字一致）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：坐标与版本与本夹 01 篇 §2 的 BOM 口径逐字一致 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test91</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test91.Scene01MultiStoreRouter</exec.mainClass>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version> <!-- BOM 锁全家桶版本（01 篇 §2 口径） -->
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- OpenAI 集成模块：OpenAiChatModel 装配（DeepSeek 走它；仅场景六 LLM 形态档用到） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-open-ai</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
        <!-- 主模块：AiServices 声明式层 + InMemoryEmbeddingStore（漏引编译报"找不到符号"） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test91.Scene01MultiStoreRouter -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test91/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test91.Scene01MultiStoreRouter
```

环境变量两句话：**确定性场景**（一~五）代码路径里零模型调用、不发任何 HTTP——嵌入与打分都走词典桩，`MODEL_API_KEY` 不设也能跑；**LLM 场景**（六）要真实 Key 才会得到模型回复。运行时另有三行 `SLF4J(W)` 提示打在 **stderr**（纯 Java 工程没引日志实现，框架日志器首次初始化时出现一次的无害提示），与本篇机制无关，不逐字收录。

### 8.3 重点场景

#### 场景一：电商客服——售后多库路由与寒暄零检索（确定性·实跑）

- **业务现场**：电商售后客服每天几万条咨询，知识分"售后政策库"（退款/发票）与"物流库"（发货/运费）两库、各自更新节奏不同；咨询先要落到对的库才有对的答案，闲聊问候根本不该消耗检索。
- **痛点**：两库拼成一个大库广播检索——答案混入另一域内容且每次多付一份向量查询；上 LLM 选路又给每条咨询加一次模型调用成本，寒暄也一样付。
- **落点**：§3 QueryRouter 扩展契约——自定义路由器按词典命中派单（`QueryRouter` 只有一个抽象方法 `route`）；**空路由 = 这次查询不检索**，是 `FallbackStrategy.DO_NOT_ROUTE`"没人能答就不检索"的手工版。
- **设计要点**：派单规则单列成 `routeNames` 方法，main 直接调它打印决策——路由逻辑与管线执行解耦、决策可单测；新增一个域 = 加一个检索器 + 一组命中词，路由器结构不动。

```java
package test.test91;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.AugmentationRequest;
import dev.langchain4j.rag.AugmentationResult;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.rag.query.router.QueryRouter;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 场景一：电商客服——售后问题按语义域分库路由，寒暄零检索（确定性·实跑）。
 * 售后知识分"政策/物流"两库：路由器按词典命中决定派单，寒暄返回空集合 = 不打向量库；
 * 全链路走 DefaultRetrievalAugmentor 五组件管线，嵌入用词典桩——同一文本必得同一向量，
 * 检索排序完全可预期，零模型调用零网络。
 */
public class Scene01MultiStoreRouter {

    /** 词典嵌入桩：第 i 维 = 第 i 个词典词是否出现（EmbeddingModel 方法全为 default，覆写三个即成桩）。 */
    static final class DictEmbeddingModel implements EmbeddingModel {
        private final List<String> dict;

        DictEmbeddingModel(String... dict) { this.dict = List.of(dict); }

        @Override
        public Response<Embedding> embed(String text) {
            // 出现位向量：词典词出现 → 该维置 1，未出现为 0——文档与查询用同一把尺子
            float[] v = new float[dict.size()];
            for (int i = 0; i < dict.size(); i++) {
                if (text.contains(dict.get(i))) v[i] = 1f;
            }
            Embedding e = Embedding.from(v);
            // L2 归一：与真实嵌入同口径，余弦相似只看方向——命中单维 cos=1，零重叠 cos=0
            e.normalize();
            return Response.from(e);
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            // 摄取端批量嵌入：逐段走同一个 embed，保证查询端与存储端同一向量空间（也包在 Response 里）
            return Response.from(segments.stream().map(s -> embed(s.text()).content()).toList());
        }

        // 显式声明维度：桩的维度 = 词典大小，不让 default 实现猜
        @Override
        public int dimension() { return dict.size(); }
    }

    static InMemoryEmbeddingStore<TextSegment> load(DictEmbeddingModel model, String... docs) {
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        for (String doc : docs) {
            // 嵌入与原文成对入库——07 篇摄取管道的最小形态
            store.add(model.embed(doc).content(), TextSegment.from(doc));
        }
        return store;
    }

    /**
     * 售后路由器：词典命中决定派单（QueryRouter 只有一个抽象方法 route）。
     * 空集合语义 = 这一次查询不检索——寒暄不打向量库（§3"没人能答就不检索"的手工版）。
     */
    static final class AfterSaleRouter implements QueryRouter {
        private final ContentRetriever policy;
        private final ContentRetriever logistics;

        AfterSaleRouter(ContentRetriever policy, ContentRetriever logistics) {
            this.policy = policy;
            this.logistics = logistics;
        }

        // 派单规则单列成方法：main 里直接调它打印决策，路由逻辑与管线执行解耦、决策可单测
        List<String> routeNames(Query q) {
            String t = q.text();
            List<String> hits = new ArrayList<>();
            // 命中词表与库一一对应：政策域两个词、物流域两个词；新增一个域 = 加一个检索器 + 一组词
            if (t.contains("退款") || t.contains("发票")) hits.add("政策库");
            if (t.contains("发货") || t.contains("运费")) hits.add("物流库");
            // 两类词都没命中 = 寒暄/闲聊 → 空路由，后面整条检索链一次都不会跑
            return hits;
        }

        @Override
        public Collection<ContentRetriever> route(Query q) {
            // 名字换回检索器引用：路由器对内管执行、对外的名字版给观测/单测用
            return routeNames(q).stream()
                    .map(n -> n.equals("政策库") ? policy : logistics)
                    .toList();
        }
    }

    public static void main(String[] args) {
        // 每个库配自己的嵌入桩：不同库向量空间独立——词典不同，维度都不同
        DictEmbeddingModel policyModel = new DictEmbeddingModel("退款", "发票");
        DictEmbeddingModel logisticsModel = new DictEmbeddingModel("发货", "运费");

        ContentRetriever policyRetriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(load(policyModel,
                        "退款政策：签收后 7 天内可申请退款。",
                        "发票政策：订单完成后 30 天内可开电子发票。"))
                .embeddingModel(policyModel)  // 显式传：不走 SPI 隐式装配（生产纪律）
                .maxResults(2)   // topK 显式写出，不让默认值上生产（§4 全参表）
                .minScore(0.6)   // 命中 cos=1 → 相关度 1.0；零命中 0.5 被阈值挡下
                .displayName("政策库")
                .build();

        ContentRetriever logisticsRetriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(load(logisticsModel,
                        "发货时效：付款后 48 小时内发货。",
                        "运费规则：单笔满 99 元包邮。"))
                .embeddingModel(logisticsModel)
                .maxResults(2)
                .minScore(0.6)
                .displayName("物流库")
                .build();

        AfterSaleRouter router = new AfterSaleRouter(policyRetriever, logisticsRetriever);
        RetrievalAugmentor augmentor = DefaultRetrievalAugmentor.builder()
                .queryRouter(router)
                .build();  // 转换器/聚合器/注入器不配 = 各自缺省值（§1 存照：直通/RRF/默认模板）

        // 三条查询覆盖三种派单：政策单、物流单、寒暄空单——路由器行为一次看全
        for (String question : List.of("退款怎么申请？", "发货后多久到？", "在吗？")) {
            UserMessage msg = UserMessage.from(question);  // 原始消息进管线，不做任何预处理
            // AugmentationRequest = 原始消息 + 元数据；会话记忆先给空列表（多轮改写在场景二展开）
            AugmentationResult result = augmentor.augment(
                    new AugmentationRequest(msg, Metadata.from(msg, "session-1", List.of())));
            System.out.println("== 问: " + question);
            // 决策打印走与管线同一个 routeNames——观测到的就是真实派的那张单
            System.out.println("路由决策: " + router.routeNames(Query.from(question)));
            // 检索内容条数 = 融合后的条数：寒暄空路由时为 0，向量库一次都没被打
            System.out.println("检索内容条数: " + result.contents().size());
            // contents() = 聚合器融合后的产出（也是注入器拼进消息的内容）——逐条打印即注入清单
            result.contents().forEach(c -> System.out.println("命中片段: " + c.textSegment().text()));
            System.out.println();
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 问: 退款怎么申请？
路由决策: [政策库]
检索内容条数: 1
命中片段: 退款政策：签收后 7 天内可申请退款。

== 问: 发货后多久到？
路由决策: [物流库]
检索内容条数: 1
命中片段: 发货时效：付款后 48 小时内发货。

== 问: 在吗？
路由决策: []
检索内容条数: 0
```

两个读点：三条查询的检索条数 1 / 1 / 0——"在吗？"**零检索零注入**，向量库一次都没被打，这是路由级 Agentic RAG 的省钱形态；路由决策打印发生在管线之外（`routeNames` 直调），与管线内的真实派单同源——决策可观测不是靠日志猜的。

#### 场景二：在线客服多轮——查询改写指代消解（确定性·实跑）

- **业务现场**：会员客服是多轮对话——上一轮聊"年卡会员怎么开通"，这一轮追问"它怎么退款？"；"它"指什么只有对话历史知道。
- **痛点**：原句直查，"它怎么退款？"反而与月卡政策最贴（语料里月卡条目没有"月卡会员"四字），第一命中张冠李戴——线上只表现为答非所问，定位不到是改写缺位。
- **落点**：§3.1 自定义 QueryTransformer——唯一抽象方法 `transform`，输入 Query 输出查询集合；指代消解读 `query.metadata().chatMemory()`（§10 规格表 `rag.query.Metadata` 三件套之一）。
- **设计要点**：★ 硬规则"新 Query 必须带原 `metadata()`"在 demo 里被显式断言（同引用 `== true`）——租户参数/记忆 ID 半路丢失就是从这里开始的；直通 vs 改写两档**同构对比**，唯一变量是转换器，第一命中月卡 → 年卡即改写的净收益。

```java
package test.test91;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.AugmentationRequest;
import dev.langchain4j.rag.AugmentationResult;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.rag.query.transformer.QueryTransformer;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.Collection;
import java.util.List;

/**
 * 场景二：在线客服多轮——查询改写做指代消解，元数据原样携带（确定性·实跑）。
 * 客户上一轮在聊"年卡会员"，这一轮问"它怎么退款？"——直通检索第一命中是月卡政策（答非所问）；
 * 自定义 QueryTransformer 把"它"消解成历史里最近提及的产品词后再检索，第一命中回到年卡政策。
 */
public class Scene02PronounRewrite {

    /** 词典嵌入桩：三维 = 年卡会员/月卡会员/退款。 */
    // 与场景一同款桩：检索行为确定性靠"同文本必得同向量"，这是全场景预期输出可逐字收录的前提
    static final class DictEmbeddingModel implements EmbeddingModel {
        private final List<String> dict;

        DictEmbeddingModel(String... dict) { this.dict = List.of(dict); }

        @Override
        public Response<Embedding> embed(String text) {
            // 出现位向量 + L2 归一：命中"年卡会员+退款"两维与查询同向时 cos=1
            float[] v = new float[dict.size()];
            for (int i = 0; i < dict.size(); i++) {
                if (text.contains(dict.get(i))) v[i] = 1f;
            }
            Embedding e = Embedding.from(v);
            e.normalize();
            return Response.from(e);
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            // 批量嵌入也包在 Response 里（1.22 签名口径，javap 实证）
            return Response.from(segments.stream().map(s -> embed(s.text()).content()).toList());
        }

        @Override
        public int dimension() { return dict.size(); }
    }

    static InMemoryEmbeddingStore<TextSegment> load(DictEmbeddingModel model, String... docs) {
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        for (String doc : docs) {
            store.add(model.embed(doc).content(), TextSegment.from(doc));
        }
        return store;
    }

    /**
     * 产品指代消解改写器：QueryTransformer 只有一个抽象方法 transform。
     * 硬规则：新 Query 必须带原 metadata()——租户/记忆参数半路丢失就是从这里开始的（§3.1）。
     */
    static final class ProductPronounRewriter implements QueryTransformer {
        // 产品词表：指代的候选对象。生产替换位 = CompressingQueryTransformer(chatModel) 让 LLM 消解
        private static final List<String> PRODUCTS = List.of("年卡会员", "月卡会员");

        @Override
        public Collection<Query> transform(Query query) {
            String text = query.text();
            // 改写器的原料在查询元数据里：chatMemory 是 rag.query.Metadata 三件套之一（§10 规格表）
            List<ChatMessage> history = query.metadata() == null
                    ? List.of() : query.metadata().chatMemory();
            String subject = null;
            // 从后往前扫对话历史，找最近一次被提及的产品词——最近提及 = 当前语境的指代对象
            for (int i = history.size() - 1; i >= 0 && subject == null; i--) {
                ChatMessage m = history.get(i);
                // ChatMessage 接口只有 type()，取文本按具体类型降级
                String utterance = m.type() == ChatMessageType.AI
                        ? ((AiMessage) m).text()
                        : ((UserMessage) m).singleText();
                for (String p : PRODUCTS) {
                    if (utterance.contains(p)) { subject = p; break; }
                }
            }
            // 没有指代可消解（无历史/无"它"）：原样返回——转换器必须总产出可用查询，不能给空集合
            if (subject == null || !text.contains("它")) {
                return List.of(query);
            }
            // ★ 元数据必须原样携带：改写只动文本，不动租户参数与记忆 ID（同引用在 main 里断言）
            return List.of(Query.from(text.replaceFirst("它", subject), query.metadata()));
        }
    }

    public static void main(String[] args) {
        DictEmbeddingModel model = new DictEmbeddingModel("年卡会员", "月卡会员", "退款");
        // 语料是精心排的雷：两段都含"退款"，差异只在有没有"月卡会员"四字——改写前后的排序翻转全靠它
        ContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(load(model,
                        // 向量含"年卡会员+退款"两维——与改写后查询同向，cos=1
                        "年卡会员退款政策：年卡会员随时可退，按剩余天数折算。",
                        // 文本只有"月卡"没有"月卡会员"——直通查询里它反而最像（单维满命中）
                        "月卡退款政策：随时退款，按整月折算。"))
                .embeddingModel(model)
                .maxResults(1)   // 只看第一命中：直通与改写的差异一眼可见
                .minScore(0.6)
                .build();

        // 多轮上下文：客户先问年卡开通，再追问"它怎么退款？"——"它"应指年卡会员
        // List.of 不可变 + 顺序固定：改写器扫描历史的行为完全可复现
        List<ChatMessage> history = List.of(
                UserMessage.from("年卡会员怎么开通？"),
                AiMessage.from("年卡会员在会员中心开通后即时生效。"));
        UserMessage msg = UserMessage.from("它怎么退款？");
        // Metadata.from 三参 = 用户消息 + 记忆 ID + 历史消息：改写器的全部原料
        Metadata meta = Metadata.from(msg, "tenant-a-user-1", history);
        Query original = Query.from(msg.singleText(), meta);

        // 改写器合同体检：一个输入 Query → 集合形态的输出 Query（与 Expanding 的多查询同一契约）
        ProductPronounRewriter rewriter = new ProductPronounRewriter();
        Collection<Query> rewritten = rewriter.transform(original);
        System.out.println("改写产出查询数: " + rewritten.size());
        Query rw = rewritten.iterator().next();
        // 改写前后只差两个字（它→年卡会员）：下游检索排序却完全反转——改写杠杆的"小改动大效果"
        System.out.println("改写前: " + original.text());
        System.out.println("改写后: " + rw.text());
        // ★ 元数据保真断言：同引用 = 租户参数与记忆 ID 一路都在（丢元数据 = 多租户灾难的开始）
        System.out.println("元数据同引用保留: " + (rw.metadata() == original.metadata()));
        System.out.println("记忆 ID 仍在: " + rw.metadata().chatMemoryId());

        // 两档管线对比：结构相同，唯一差异是转换器——直通=不配 queryTransformer 的缺省值
        RetrievalAugmentor passthrough = DefaultRetrievalAugmentor.builder()
                .contentRetriever(retriever)
                .build();
        RetrievalAugmentor withRewrite = DefaultRetrievalAugmentor.builder()
                .queryTransformer(rewriter)
                .contentRetriever(retriever)
                .build();

        System.out.println("-- 直通检索（原始查询直接查）--");
        printTop(passthrough, msg, meta);
        System.out.println("-- 改写后检索（先消解指代再查）--");
        printTop(withRewrite, msg, meta);
    }

    // 两档管线共用的测量仪：同一消息、同一元数据，只换管线——差异全部归因于转换器
    static void printTop(RetrievalAugmentor augmentor, UserMessage msg, Metadata meta) {
        AugmentationResult result = augmentor.augment(new AugmentationRequest(msg, meta));
        // 只看融合后的第一条——它就是会注入给模型的"答案素材"，第一命中错 = 答案必错
        if (result.contents().isEmpty()) {
            System.out.println("第一命中: （无命中，零注入）");
            return;
        }
        System.out.println("第一命中: " + result.contents().get(0).textSegment().text());
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
改写产出查询数: 1
改写前: 它怎么退款？
改写后: 年卡会员怎么退款？
元数据同引用保留: true
记忆 ID 仍在: tenant-a-user-1
-- 直通检索（原始查询直接查）--
第一命中: 月卡退款政策：随时退款，按整月折算。
-- 改写后检索（先消解指代再查）--
第一命中: 年卡会员退款政策：年卡会员随时可退，按剩余天数折算。
```

三个读点：直通档第一命中是月卡政策——"月卡退款政策"六个字里没有"月卡会员"，与只含"退款"的原查询反而同向，这正是改写杠杆要解决的"问得对不对"；改写档把它换成年卡政策——§3 表里"多轮对话 RAG 第一杠杆"的实跑形态；`元数据同引用保留: true` 是 §3.1 红线的可执行版——生产替换位很干净：把词典规则换成 `CompressingQueryTransformer(chatModel)`，管线代码不变、代价是每轮多一次 LLM 调用。

#### 场景三：企业知识库——混合检索 RRF 融合"双路共识"（确定性·实跑）

- **业务现场**：企业 IT 知识库（备份/权限/审计）既要求关键词全文命中（规章条目名必须字面对上），又要求语义相近（口语化提问"备份怎么恢复"）。
- **痛点**：1.22 主仓内建检索器只有向量与全网两类（§4.1）——"没有通用内建混合实现"容易被读成"做不了"；且两路分数不同量纲没法直接比，硬比就错。
- **落点**：§4.1 检索器侧混合路——向量路 = `EmbeddingStoreContentRetriever`，关键词路 = 自实现 `ContentRetriever`（唯一抽象方法 `retrieve`，命中词计数排序），汇合 = `DefaultQueryRouter` 广播 + 缺省聚合器的两阶段 RRF。
- **设计要点**：同一段"数据库备份策略"故意让两路都召回——RRF 按内容聚合名次（`DefaultContent.equals` 只比 `textSegment`，实测不重复注入），双路共识拿到两份名次加分稳坐第一；关键词路零命中的文档不进候选，避免注入噪音。

```java
package test.test91;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.AugmentationRequest;
import dev.langchain4j.rag.AugmentationResult;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.rag.query.router.DefaultQueryRouter;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;

/**
 * 场景三：企业 IT 知识库——向量与关键词两路召回，RRF 融合让"双路共识"排第一（确定性·实跑）。
 * 关键词检索没有通用内建实现（§4.1）：向量路用 EmbeddingStoreContentRetriever，
 * 关键词路自己实现 ContentRetriever（命中词计数排序），汇合交给缺省聚合器的两阶段 RRF。
 */
public class Scene03HybridRrf {

    /** 词典嵌入桩：四维 = 备份/恢复/权限/审计。 */
    static final class DictEmbeddingModel implements EmbeddingModel {
        private final List<String> dict;

        DictEmbeddingModel(List<String> dict) { this.dict = dict; }

        @Override
        public Response<Embedding> embed(String text) {
            // 出现位向量：命中的词典维越多，与同向查询的 cos 越接近 1
            float[] v = new float[dict.size()];
            for (int i = 0; i < dict.size(); i++) {
                if (text.contains(dict.get(i))) v[i] = 1f;
            }
            Embedding e = Embedding.from(v);
            e.normalize();  // L2 归一，余弦只看方向
            return Response.from(e);
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            // 批量嵌入也包在 Response 里（1.22 签名口径，javap 实证）
            return Response.from(segments.stream().map(s -> embed(s.text()).content()).toList());
        }

        @Override
        public int dimension() { return dict.size(); }
    }

    static InMemoryEmbeddingStore<TextSegment> load(DictEmbeddingModel model, String... docs) {
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        for (String doc : docs) {
            store.add(model.embed(doc).content(), TextSegment.from(doc));
        }
        return store;
    }

    /**
     * 关键词检索路：ContentRetriever 唯一抽象方法是 retrieve——检索器侧自定义混合检索的第二条路（§4.1）。
     * 排序规则 = 命中词典词个数降序（稳定排序：命中数并列时保持文档顺序，输出确定）。
     */
    static final class KeywordRetriever implements ContentRetriever {
        private final List<String> dict;
        private final List<String> docs;

        KeywordRetriever(List<String> dict, List<String> docs) {
            this.dict = dict;
            this.docs = docs;
        }

        // 命中数 = 文档里出现的词典词个数——与向量路的余弦是完全独立的度量（量纲不同，不能直接比）
        long hits(String doc) {
            return dict.stream().filter(doc::contains).count();
        }

        @Override
        public List<Content> retrieve(Query query) {
            // 先取查询命中的词，再按"文档含多少个命中词"排序——口语化提问也能全文命中
            List<String> words = dict.stream().filter(query.text()::contains).toList();
            return docs.stream()
                    .filter(d -> words.stream().anyMatch(d::contains))  // 零命中的文档不进候选，避免注入噪音
                    .sorted((a, b) -> Long.compare(hits(b), hits(a)))   // 命中数降序，稳定排序保序
                    .limit(3)
                    .map(Content::from)  // 转成第 ③ 段的统一产出形态，向量路与关键词路才能汇合
                    .toList();
        }
    }

    public static void main(String[] args) {
        List<String> dict = List.of("备份", "恢复", "权限", "审计");
        DictEmbeddingModel model = new DictEmbeddingModel(dict);

        ContentRetriever vectorRetriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(load(model,
                        // 备份+恢复两维，与查询完全同向 → 相关度 1.0
                        "数据库备份策略：每日全量备份，支持异地恢复。",
                        // 权限维与查询零重叠 → 0.5 被阈值挡下：向量路只回 1 条
                        "权限审批流程：权限变更需两级审批。"))
                .embeddingModel(model)
                .maxResults(2)
                .minScore(0.6)
                .displayName("向量路")
                .build();

        // 关键词路的文档清单含向量路同款一段——混合检索的"两路索引"在同一知识库上各建各的
        KeywordRetriever keywordRetriever = new KeywordRetriever(dict, List.of(
                "备份恢复演练：每季度执行一次恢复演练。",        // 备份+恢复 = 2 命中，关键词路第一
                // 与向量路同一段文字 = 双路共识候选：RRF 按内容判等，两路名次会累加在同一段上
                "数据库备份策略：每日全量备份，支持异地恢复。",
                "备份命名规范：按日期与库编号命名备份文件。"));  // 1 命中

        // 广播路由：两个检索器都参与——"这单派给谁"不需要选，融合交给缺省聚合器
        RetrievalAugmentor augmentor = DefaultRetrievalAugmentor.builder()
                .queryRouter(new DefaultQueryRouter(vectorRetriever, keywordRetriever))
                .build();  // 聚合器不配 = 缺省 DefaultContentAggregator（两阶段 RRF，名次公式常数 60）

        // 查询口语化（"怎么恢复"），两路却各有命中依据：向量按语义向、关键词按字面命中
        Query query = Query.from("备份怎么恢复？");
        UserMessage msg = UserMessage.from(query.text());
        Metadata meta = Metadata.from(msg, "session-1", List.of());

        // 先分别打印两路召回——对照融合结果，"双路共识"的排序跳变才看得见
        System.out.println("-- 向量路召回 --");
        vectorRetriever.retrieve(query).forEach(c -> System.out.println("  " + c.textSegment().text()));
        System.out.println("-- 关键词路召回（命中词计数降序）--");
        keywordRetriever.retrieve(query).forEach(c -> System.out.println("  " + c.textSegment().text()));

        System.out.println("-- RRF 融合后注入顺序 --");
        AugmentationResult result = augmentor.augment(new AugmentationRequest(msg, meta));
        // 同一段文字两路各产出一个 Content，融合后只出现一次——按 textSegment 判等去重聚合
        result.contents().forEach(c -> System.out.println("  " + c.textSegment().text()));
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
-- 向量路召回 --
  数据库备份策略：每日全量备份，支持异地恢复。
-- 关键词路召回（命中词计数降序）--
  备份恢复演练：每季度执行一次恢复演练。
  数据库备份策略：每日全量备份，支持异地恢复。
  备份命名规范：按日期与库编号命名备份文件。
-- RRF 融合后注入顺序 --
  数据库备份策略：每日全量备份，支持异地恢复。
  备份恢复演练：每季度执行一次恢复演练。
  备份命名规范：按日期与库编号命名备份文件。
```

两个读点：融合后顺序是"备份策略（双路共识）→ 恢复演练（关键词路第一）→ 命名规范"——**既不是向量序也不是关键词序，是名次融合序**，这就是 §4 判据"DefaultContentAggregator 用名次融合解决'多路怎么合'"的实跑形态；同一段文字两路各产出一个 `Content` 却只出现一次——RRF 的去重聚合（按 `textSegment` 判等）是混合检索能成立的前提，没有它双路共识会变成重复注入。

#### 场景四：金融合规——重排精排与单查询约束体检（确定性·实跑）

- **业务现场**：合规条款库检索候选多而注入条数有限——"存管资金怎么对账"字面最贴的"对账差异处理"只是单点说明，真正该注入的是把存管/对账/结算/备付金讲全的方案文档。
- **痛点**：向量 topK 直接注入，第一格被字面命中占据、流程文档被挤掉；重排是"查询 × 候选"逐对打分的外呼（Cohere rerank / 本地 ONNX），全库上重排成本线性爆炸。
- **落点**：§4.2 顺序铁律的落地——向量粗排 topK（`maxResults(3)`）→ `ReRankingContentAggregator` 精排（`minScore(2.0)` 门槛 + `maxResults(2)` 截断）；`ScoringModel` 唯一抽象方法 `scoreAll`，demo 用词典命中数打分桩。
- **设计要点**：粗排序与重排后 `RERANKED_SCORE` 同屏打印——顺序翻转即精排的净收益；体检二验证**单查询约束**：缺省 querySelector 在两条查询时运行期拦截，实测抛 `IllegalArgumentException`（§4.2 正文原记 IllegalStateException，已按本实跑修正），拦截话术逐字收录。

```java
package test.test91;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.scoring.ScoringModel;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.ContentMetadata;
import dev.langchain4j.rag.content.aggregator.ReRankingContentAggregator;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;
import java.util.Map;

/**
 * 场景四：金融合规——向量粗排后接重排精排，外加"单查询约束"体检（确定性·实跑）。
 * ScoringModel 唯一抽象方法是 scoreAll：用词典命中数做规则打分桩，替代 Cohere rerank/本地 ONNX；
 * 重排把"字面最贴"的第一换成"领域词覆盖最全"的流程文档，并用重排分门槛截断注入条数。
 */
public class Scene04RerankGate {

    /** 词典嵌入桩：五维 = 存管/结算/对账/保证金/备付金。 */
    static final class DictEmbeddingModel implements EmbeddingModel {
        private final List<String> dict;

        DictEmbeddingModel(List<String> dict) { this.dict = dict; }

        @Override
        public Response<Embedding> embed(String text) {
            // 出现位向量：五维全占的文档与两维查询夹角大，粗排反而排在单维命中的后面——这正是要重排的原因
            float[] v = new float[dict.size()];
            for (int i = 0; i < dict.size(); i++) {
                if (text.contains(dict.get(i))) v[i] = 1f;
            }
            Embedding e = Embedding.from(v);
            e.normalize();  // L2 归一，余弦只看方向
            return Response.from(e);
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            // 批量嵌入也包在 Response 里（1.22 签名口径，javap 实证）
            return Response.from(segments.stream().map(s -> embed(s.text()).content()).toList());
        }

        @Override
        public int dimension() { return dict.size(); }
    }

    static InMemoryEmbeddingStore<TextSegment> load(DictEmbeddingModel model, String... docs) {
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        for (String doc : docs) {
            store.add(model.embed(doc).content(), TextSegment.from(doc));
        }
        return store;
    }

    /** 规则重排桩：scoreAll 是唯一抽象方法——片段命中领域词个数即分数（顺序无关，确定可复现）。 */
    static final class KeywordHitScoringModel implements ScoringModel {
        private final List<String> dict;

        KeywordHitScoringModel(List<String> dict) { this.dict = dict; }

        @Override
        public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
            // 生产形态是"查询 × 候选"逐对交叉编码打分；桩退化为查词典，语义是"领域词覆盖面"
            // 分数只由片段文本决定、与传入顺序无关——多路候选合并时也不会引入顺序依赖
            List<Double> scores = segments.stream()
                    .map(s -> (double) dict.stream().filter(s.text()::contains).count())
                    .toList();
            return Response.from(scores);
        }
    }

    public static void main(String[] args) {
        List<String> dict = List.of("存管", "结算", "对账", "保证金", "备付金");
        DictEmbeddingModel model = new DictEmbeddingModel(dict);

        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(load(model,
                        // 五维全占 → 向量路只排第二（夹角被无关维稀释）；重排按覆盖面排第一
                        "客户资金存管方案：资金全额存管于银行专户，每日对账并完成结算，备付金与保证金分账管理。",
                        // 结算+对账两维
                        "每日结算流程：T+1 完成结算与对账。",
                        // 保证金一维，与查询零重叠 → 阈值挡下
                        "保证金规则：保证金比例不得低于 8%。",
                        // 只"对账"一维 → 与查询单字面重合，粗排第一
                        "对账差异处理：对账差异须当日核查上报。"))
                .embeddingModel(model)
                .maxResults(3)   // 粗排放大候选池：重排只在这 3 条里精挑，不给全库烧钱（§4.2 成本判据）
                .minScore(0.6)
                .build();

        ReRankingContentAggregator aggregator = ReRankingContentAggregator.builder()
                .scoringModel(new KeywordHitScoringModel(dict))
                .minScore(2.0)   // 重排分门槛：领域词覆盖不足 2 个的弃注入——作用对象是重排后的分数
                .maxResults(2)   // 最终注入条数在重排之后截断（顺序铁律：精排完了才截断）
                .build();

        // 查询命中存管+对账两维：粗排比的是"夹角"，重排比的是"覆盖面"——两把尺子排序不同
        Query query = Query.from("存管资金怎么对账？");
        // candidates = 粗排产出（3 条）：重排的成本与候选数线性相关，先粗排才敢精排
        List<Content> candidates = retriever.retrieve(query);
        System.out.println("-- 向量粗排（余弦相关度降序）--");
        candidates.forEach(c -> System.out.println("  " + c.textSegment().text()));

        // 单查询 Map = 缺省 querySelector 合法的唯一形态（§4.2 单查询约束）
        List<Content> reranked = aggregator.aggregate(Map.of(query, List.of(candidates)));
        System.out.println("-- 重排精排（门槛 2.0，取 top2）--");
        // RERANKED_SCORE 是重排器写回的元数据（ContentMetadata.RERANKED_SCORE）——精排分与向量分同屏对照
        reranked.forEach(c -> System.out.println("  [重排分="
                + c.metadata().get(ContentMetadata.RERANKED_SCORE) + "] " + c.textSegment().text()));

        // 体检：查询 Map 恰好两条时缺省 querySelector 运行期拦截——配扩写查询必须自定义 querySelector
        // 实测抛 IllegalArgumentException（Exceptions.illegalArgument），不是想当然的 IllegalStateException
        // 第二条查询只为触发体检：缺省 querySelector 见到两条查询立即抛，候选内容无所谓
        Query other = Query.from("保证金比例是多少？");
        try {
            aggregator.aggregate(Map.of(query, List.of(candidates), other, List.of(candidates)));
            System.out.println("未被拦截？检查框架版本！");
        } catch (IllegalArgumentException e) {
            // 拦截话术逐字收录：定位这类运行期炸点靠的是话术里的 querySelector 指引
            System.out.println("两条查询体检拦截: " + e.getMessage());
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
-- 向量粗排（余弦相关度降序）--
  对账差异处理：对账差异须当日核查上报。
  客户资金存管方案：资金全额存管于银行专户，每日对账并完成结算，备付金与保证金分账管理。
  每日结算流程：T+1 完成结算与对账。
-- 重排精排（门槛 2.0，取 top2）--
  [重排分=5.0] 客户资金存管方案：资金全额存管于银行专户，每日对账并完成结算，备付金与保证金分账管理。
  [重排分=2.0] 每日结算流程：T+1 完成结算与对账。
两条查询体检拦截: The 'queryToContents' contains 2 queries, making the re-ranking ambiguous. Because there are multiple queries, it is unclear which one should be used for re-ranking. Please provide a 'querySelector' in the constructor/builder.
```

两个读点：粗排第一是"对账差异处理"（单维字面重合），重排后换成了五维全占的"存管方案"——**先粗排再精排、最后截断**的顺序铁律每一格都可见；重排分 1.0 的"对账差异处理"被 `minScore(2.0)` 弃注入——重排侧过滤的作用对象是**重排后的分数**（§4.2 过滤三处点表的第三行），与向量阈值挡在存储/检索侧是两回事。

#### 场景五：SaaS 多租户——dynamicFilter 租户隔离体检（确定性·实跑）

- **业务现场**：SaaS 知识服务一套检索服务服务多个租户，每个知识块带 `tenantId` 元数据；查询侧租户号从调用参数传入（03 篇 InvocationParameters 在管线这头接上）。
- **痛点**：过滤是"必须下推存储侧"的活（§4.2 过滤三处点）——但 filter 支持矩阵碎片化，store 不支持时**静默全库可见**：租户 A 的查询第一命中可能是租户 B 的政策，越权级事故；集成测试往往只测"查得到"，不测"查不到别人的"。
- **落点**：§5 dynamicFilter——`Function<Query,Filter>` 每次检索现取租户号（非构建期固化）；元数据链 = `InvocationContext.builder().invocationParameters(...)` → `Metadata.builder().invocationContext(...)` → `query.metadata().invocationParameters().get("tenantId")`。
- **设计要点**：体检三步把红线变断言——①无过滤红灯现场 ②A 只见 A ③互不可见双向 PASS；断言写"不含对方租户内容"而不是"等于自己政策"——前者才是越权事故的直接反义；生产 store 换成 PgVector 等之后这套断言原样搬家，§5 三条对策的"集成测试断言 + 越权渗透用例"就落在这个形态上。

```java
package test.test91;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;
import java.util.Map;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 场景五：SaaS 多租户——dynamicFilter 按查询参数做租户隔离体检（确定性·实跑）。
 * 租户号放在调用参数里随 Query 传递：dynamicFilter 每次检索现取现过滤；
 * 体检三步 = ①无过滤会串库 ②租户 A 只见 A ③断言互不可见——把 §5 的静默失败红线变成可跑的断言。
 */
public class Scene05TenantIsolation {

    /** 词典嵌入桩：三维 = 退款/发票/积分。 */
    static final class DictEmbeddingModel implements EmbeddingModel {
        private final List<String> dict;

        DictEmbeddingModel(List<String> dict) { this.dict = dict; }

        @Override
        public Response<Embedding> embed(String text) {
            // 出现位向量 + L2 归一：B 段单维满命中相关度 1.0，A 段两维中一维 0.854——串库排序可预期
            float[] v = new float[dict.size()];
            for (int i = 0; i < dict.size(); i++) {
                if (text.contains(dict.get(i))) v[i] = 1f;
            }
            Embedding e = Embedding.from(v);
            e.normalize();
            return Response.from(e);
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            // 批量嵌入也包在 Response 里（1.22 签名口径，javap 实证）
            return Response.from(segments.stream().map(s -> embed(s.text()).content()).toList());
        }

        @Override
        public int dimension() { return dict.size(); }
    }

    // 段级元数据用 data.document.Metadata；与 rag.query.Metadata 同名——本类只 import 后者
    static void add(InMemoryEmbeddingStore<TextSegment> store, DictEmbeddingModel model,
                    String tenant, String doc) {
        // tenantId 写进段元数据：存储侧过滤（顺序铁律第一格，越早越省）的过滤对象就是它
        store.add(model.embed(doc).content(), TextSegment.from(doc,
                new dev.langchain4j.data.document.Metadata().put("tenantId", tenant)));
    }

    /** 组带租户参数的查询：租户号放 InvocationParameters，随 Query.metadata 全程可达。 */
    // 工厂方法把"组查询"收拢在一处：文本 + 租户号 → 带完整调用参数的 Query，体检三步复用
    static Query queryFor(String text, String tenant) {
        // 调用参数 = 框架的"随行行李"：03 篇 InvocationParameters 在检索管线这头接上头
        InvocationParameters params = InvocationParameters.from(Map.of("tenantId", tenant));
        InvocationContext ctx = InvocationContext.builder()
                .chatMemoryId("session-" + tenant)   // 会话号照常携带
                .invocationParameters(params)         // 租户号走调用参数，检索时现取
                .timestampNow()
                .build();
        UserMessage msg = UserMessage.from(text);
        // 元数据经 builder 挂上 InvocationContext——之后 query.metadata().invocationParameters() 才有值
        return Query.from(text, Metadata.builder().chatMessage(msg).invocationContext(ctx).build());
    }

    public static void main(String[] args) {
        // 两租户语料刻意同词根（都讲"退款"）：过滤缺失时相似度排序必然串库，红灯才亮得起来
        DictEmbeddingModel model = new DictEmbeddingModel(List.of("退款", "发票", "积分"));
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        // 两租户四段共用一个库：有过滤是隔离，没过滤是串库——库不是变量，过滤器才是
        add(store, model, "tenant-a", "A租户退款政策：签收后 7 天内可退款，退款时积分同步回退。");
        add(store, model, "tenant-a", "A租户发票规则：电子发票 48 小时开出。");
        add(store, model, "tenant-b", "B租户退款政策：签收后 15 天内可退款。");
        add(store, model, "tenant-b", "B租户积分规则：积分每年年底清零。");

        // 对照组：不配任何 filter——支持矩阵出问题时线上就是这个形态（静默全库可见）
        ContentRetriever unfiltered = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(store).embeddingModel(model)
                .maxResults(3).minScore(0.6)
                .build();

        // 实验组：dynamicFilter 每次检索现取租户号——Function<Query,Filter> 非构建期固化
        ContentRetriever tenantAware = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(store).embeddingModel(model)
                .maxResults(3).minScore(0.6)
                .dynamicFilter(query -> {
                    // 从查询元数据的调用参数里取租户号——取不到时过滤条件退化，是测试要覆盖的分支
                    String tenant = query.metadata().invocationParameters().get("tenantId");
                    return metadataKey("tenantId").isEqualTo(tenant);
                })
                .build();

        // 同一条退款提问跑三步体检：库不变、检索器不变，唯一变量是"有没有过滤器"
        Query qA = queryFor("退款政策是什么？", "tenant-a");

        System.out.println("-- 体检一：无过滤（红灯现场）--");
        // B 段与查询完全同向（相关度 1.0）排第一：静默失败不是查不到，是查到别人的
        unfiltered.retrieve(qA).forEach(c -> System.out.println("  命中: " + c.textSegment().text()));

        System.out.println("-- 体检二：租户 A 检索 --");
        List<Content> forA = tenantAware.retrieve(qA);
        forA.forEach(c -> System.out.println("  命中: " + c.textSegment().text()));
        // 断言写"不含对方租户内容"而不是"等于自己政策"——前者才是越权事故的直接反义
        boolean leakToB = forA.stream().anyMatch(c -> c.textSegment().text().contains("B租户"));
        System.out.println("断言 A 不含 B 租户内容: " + (!leakToB ? "PASS" : "FAIL——静默失败再现"));

        System.out.println("-- 体检三：租户 B 检索 --");
        // 同一句话、不同租户参数——过滤是按查询求值的，换参数即换视图
        List<Content> forB = tenantAware.retrieve(queryFor("退款政策是什么？", "tenant-b"));
        forB.forEach(c -> System.out.println("  命中: " + c.textSegment().text()));
        boolean leakToA = forB.stream().anyMatch(c -> c.textSegment().text().contains("A租户"));
        System.out.println("断言 B 不含 A 租户内容: " + (!leakToA ? "PASS" : "FAIL"));
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
-- 体检一：无过滤（红灯现场）--
  命中: B租户退款政策：签收后 15 天内可退款。
  命中: A租户退款政策：签收后 7 天内可退款，退款时积分同步回退。
-- 体检二：租户 A 检索 --
  命中: A租户退款政策：签收后 7 天内可退款，退款时积分同步回退。
断言 A 不含 B 租户内容: PASS
-- 体检三：租户 B 检索 --
  命中: B租户退款政策：签收后 15 天内可退款。
断言 B 不含 A 租户内容: PASS
```

两个读点：体检一红灯现场里租户 A 的查询**第一命中竟是 B 租户的政策**（B 段与查询完全同向、相关度 1.0）——"静默不过滤"不是查不到而是查到别人的；体检二/三与体检一是**同一个库**的检索，差异只有 `dynamicFilter` 一行——隔离能力是一行配置的差，回归断言却是必须长期在岗的门禁（§5"测试断言兜底"的实跑版）。

#### 场景六：IT 运维——RAG-as-a-Tool 故障手册检索（LLM·形态档）

- **业务现场**：值班运维助手既要能闲聊（"今晚谁值班"）也要能查故障手册（"支付网关 5xx 飙升怎么处置"）——检索只该在真问题时发生。
- **痛点**：`retrievalAugmentor` 是硬管线，每次调用必检索——寒暄也付一次向量查询，检索片段默认还写进记忆（§9 坑位 1）把闲聊历史越滚越大。
- **落点**：§7 RAG-as-a-Tool——检索包成 `@Tool`（方法名 + 描述是模型判断何时调用的**唯一依据**），AiServices 挂 `tools` 不挂 `retrievalAugmentor`；工具内的检索件仍用桩嵌入检索器，工具执行本身确定可测。
- **设计要点**：`@Tool` 描述写"何时该用/不该用"两面（处置类必须调用；寒暄不要调用）——与场景一的空路由是同一省钱语义的两个层位：路由级在管线内省、工具级把决策权交给模型、代价是不确定性（§7 粒度对比）。

```java
package test.test91;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 场景六：IT 运维——把检索包成 @Tool，由模型决定何时查手册（LLM·形态档，只编译验证）。
 * retrievalAugmentor 是硬管线（每次调用必检索）；@Tool 让模型自行判断——寒暄零检索，
 * 真实故障问题才触发 search。工具内的检索件用桩嵌入+内存库，工具执行本身确定可测；
 * 模型决策属于 LLM 调用，预期输出只给结构形态、以实际返回为准（demo 不编造模型回复）。
 */
public class Scene06ManualAsTool {

    interface OpsAssistant {
        // system 提示与工具描述各管一面：这里管"流程顺序"，@Tool 描述管"何时该调"
        @SystemMessage("你是值班运维助手。涉及故障与手册的问题先调用 search 查手册再回答；寒暄直接回答。")
        String answer(String question);
    }

    /** 检索工具：模型可见的只是方法名 + @Tool 描述——描述写清"何时该用/不该用"是唯一判断依据。 */
    static class ManualSearchTool {
        private final ContentRetriever retriever;

        ManualSearchTool(ContentRetriever retriever) { this.retriever = retriever; }

        // 描述两面都写：正向（处置类必须先调）+ 反向（寒暄不要调）——省寒暄检索全靠这句
        @Tool("检索运维故障手册。处置类问题（故障、告警、降级）必须先调用；寒暄或与手册无关的问题不要调用")
        public String search(String query) {
            // 手动触发一次检索：检索器复用场景一~五的同款件，工具内零 LLM、确定可测
            return retriever.retrieve(new Query(query)).stream()
                    .map(c -> c.textSegment().text())
                    // 多条命中拼成一段文本回给模型——工具返回值就是模型的"资料"
                    .collect(Collectors.joining("\n\n"));
        }
    }

    public static void main(String[] args) {
        // 工具内的检索件与硬管线同款：桩嵌入 + 内存库 + 显式 topK/阈值
        DictEmbeddingModel model = new DictEmbeddingModel("支付", "网关", "回滚", "限流");
        ContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(load(model,
                        "支付网关 5xx 处置：确认上游依赖后回滚最近发布。",
                        "限流预案：网关错误率超阈值自动触发下游限流。"))
                .embeddingModel(model)
                .maxResults(1)
                .minScore(0.6)
                .build();

        // 只编译验证（形态档）：构造模型 Bean 不触网，真实调用才需要 Key
        ChatModel chatModel = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY")) // LLM 场景：真实 Key 才有回复
                .modelName("deepseek-chat")
                .build();

        // 挂 tools 不挂 retrievalAugmentor——检索时机交给模型（RAG-as-a-Tool，§7）
        // 与硬管线的分工：管线 = 每次必检索的确定性路径；工具 = 模型决策的不确定但省成本路径
        OpsAssistant assistant = AiServices.builder(OpsAssistant.class)
                .chatModel(chatModel)
                .tools(new ManualSearchTool(retriever))
                .build();  // 三类装配各就各位：模型、工具、（不挂的）检索增强——缺省由注解与签名决定

        // 处置类提问：模型应先调 search（工具执行零 LLM、桩检索确定）再组织回答——LLM 调用只发生在决策与成稿
        String answer = assistant.answer("支付网关 5xx 飙升怎么处置？");
        // 输出是模型生成内容：结构形态可描述（先检索后成稿），措辞以实际返回为准——demo 不编造
        System.out.println("处置建议: " + answer);
    }

    /** 词典嵌入桩：四维 = 支付/网关/回滚/限流。 */
    static final class DictEmbeddingModel implements EmbeddingModel {
        private final List<String> dict;

        DictEmbeddingModel(String... dict) { this.dict = List.of(dict); }

        @Override
        public Response<Embedding> embed(String text) {
            // 出现位向量 + L2 归一：与场景一~五同款桩，工具执行路径确定可测
            float[] v = new float[dict.size()];
            for (int i = 0; i < dict.size(); i++) {
                if (text.contains(dict.get(i))) v[i] = 1f;
            }
            Embedding e = Embedding.from(v);
            e.normalize();
            return Response.from(e);
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            // 批量嵌入也包在 Response 里（1.22 签名口径，javap 实证）
            return Response.from(segments.stream().map(s -> embed(s.text()).content()).toList());
        }

        @Override
        public int dimension() { return dict.size(); }
    }

    static InMemoryEmbeddingStore<TextSegment> load(DictEmbeddingModel model, String... docs) {
        InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
        for (String doc : docs) {
            // 嵌入与原文成对入库——工具内的检索件与硬管线同构
            store.add(model.embed(doc).content(), TextSegment.from(doc));
        }
        return store;
    }
}
```

预期输出（**形态档**，以实际返回为准）：

```text
处置建议: （一段处置话术——模型先调用 search 检索手册、再基于手册内容组织回答；
是否调用工具与话术措辞每次运行可能不同，demo 不编造模型回复）
```

❓ 一问自查：六个场景里哪几个的预期输出能逐字照抄？词典桩为什么不算"编造输出"？（答案：一~五的代码路径里零模型调用——嵌入/打分是接口的确定性替身、检索与融合是纯框架 API，输出由代码决定；桩是替换位而非伪造模型回复，六的模型回复才必须"以实际返回为准"。）

## 9. 场景边界与架构师坑位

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

## 10. 规格参考：本篇用到的全部 API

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

## 11. 小结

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

2026-11-14 企业级场景补充（新 §8 企业级应用场景：15 行六行业速查总表 + 6 个重点场景 test91 纯 Java demo 工程〔场景一~五确定性 /tmp 实跑原文逐字取证〔场景四含重排单查询约束拦截话术原文〕且双跑 diff 可复现，场景六 LLM 形态档编译验证零实跑零计费；嵌入/打分用词典桩模型——EmbeddingModel 全 default 方法 javap 实证 + ScoringModel 唯一抽象 scoreAll，检索链路全确定性零网络〕；**铁律 0 顺带修正 1 处**——§4.2 缺省 querySelector 双查询拦截实测为 IllegalArgumentException（Exceptions.illegalArgument，话术原文入场景四）而非原记 IllegalStateException；原 §8 场景边界/§9 规格参考/§10 小结顺移为 §9/§10/§11，篇内既有 § 引用全落 §1-§7 零受累，夹内他篇对本篇引用均篇级或 §2 零改挂、全库外部锚零受累；结构自检 0 发现，本节零新增 mermaid）。
