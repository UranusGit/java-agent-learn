# RAG 进阶：检索编排

> **定位**：本篇讲 RAG 的检索侧（在线）——`DefaultRetrievalAugmentor` 五组件管线每一段怎么配、Naive RAG 与 Advanced RAG 的真实关系、查询改写与路由怎么提质量、多租户过滤的正确姿势与它的静默失败红线、以及"检索当工具"的 Agentic 演进。读者画像：已跑通 07 篇摄取管道的开发者。前置阅读：[教程 27-LangChain4j框架/07-RAG基础：摄取管道]。所有签名以本地 jar javap 实证为准。

## 1. 地图：五组件管线

检索增强不是"查一下向量库"一个动作，而是一条可插拔管线。`DefaultRetrievalAugmentor` 把它定型为五段，每段一个接口、每接口多个官方实现：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 320, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    Q["Query<br/>用户消息包装"] --> T["① QueryTransformer<br/>改写/压缩/扩写"]
    T --> R["② QueryRouter<br/>选检索器"]
    R --> RS["③ ContentRetriever ×N<br/>向量库/全网搜索"]
    RS --> AG["④ ContentAggregator<br/>RRF 融合 / 重排"]
    AG --> IN["⑤ ContentInjector<br/>拼进用户消息"]
    IN --> LLM["增强后的请求 → ChatModel"]
```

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

**不适用场景**：单轮精确查询的简单问答（Naive 足够，五组件定制是过度设计）；检索片段需要协议级溯源的审计场景——`DefaultContentInjector` 把片段拼成纯文本，结构语义丢失，需自定义 Injector 或从 `Result.sources()` 旁路取（对照：Spring AI Advisor 保留 Message 结构，见 [教程 23-SpringAI2-API基准]）。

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

## 10. 适用与不适用

**适用场景**：把"答得好"从运气变成工程——改写提召回、路由提精度、重排提排序、注入模板提服从；多租户与多知识库的平台化 RAG 服务。

**不适用场景**：组件全默认的"伪 Advanced"（配了管线没做评测标定不如 Naive）；强一致知识更新场景（向量库最终一致 + 管线缓存会放大陈旧性，需自行设计失效）。

## 11. 小结

金句收束：**Naive 是默认配置单，Advanced 是全旋钮厨房——RAG 的质量不在向量库，在五组件的每一格配置里。**

合上书自测：

1. Naive RAG 与 Advanced RAG 的源码级关系是什么？
2. 多轮对话 RAG 第一优先配哪个转换器？解决什么问题？
3. `dynamicFilter` 的静默失败指什么？三条架构对策是什么？
4. `ReRankingContentAggregator` 配扩写查询会炸在哪？怎么解？
5. `storeRetrievedContentInChatMemory` 默认值的两个副作用是什么？
6. 工具级与路由级 Agentic RAG 的取舍判据是什么？

下一钩子：同一套统一 API 怎么落到 20+ 家供应商？下一篇拆供应商矩阵与适配层——OpenAI 双模块的故事、HTTP 客户端 SPI、以及自己写一个 `ChatModel` 实现的完整路径。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-core / 主模块 1.22.0 jar javap + 源码 DefaultRetrievalAugmentor/AiServices 921-944 行/EmbeddingStoreContentRetriever 核对；`from(store,model)` 与 `Metadata.userMessage()` 两条文档漂移为 jar 反证结论）。
