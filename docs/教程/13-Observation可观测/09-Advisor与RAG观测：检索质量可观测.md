# Advisor 与 RAG 观测：让检索质量可观测

> **定位**：Agent 一旦上 RAG（工业场景：设备手册、维修知识库），"检索得好不好"直接决定回答质量——而检索是黑盒重灾区。这一关观测两条链路：**Advisor 链**（RAG 就是通过 Advisor 注入的）与**向量检索**（TopK、命中文档数、相似度阈值、耗时）。javap 实证载体：`AdvisorObservationContext`（`getAdvisorName/getOrder/getChatClientRequest`）与 `VectorStoreObservationContext`（`getQueryRequest/getQueryResponse/getDimensions/getSimilarityMetric`）。
>
> **前置阅读**：[教程 00-Agent基础与核心/05-RAG检索增强生成]、[教程 05-SpringAI核心机制/02-Advisor链与拦截器]、[教程 00-Agent基础与核心/02-ChatClient与对话模型]。


## 9.1 RAG 场景下你要回答的三个观测问题

1. **这次回答检索了吗？**（Agentic 场景下检索可能是模型决策的）——看有没有 `db` 观测；
2. **检索回了什么？**（命中文档数、相似度）——高基数内容，只进事件流/trace；
3. **Advisor 耗时分布如何？**（embedding + 检索占了总时延多少）——Advisor span 与 VectorStore span 的嵌套关系直接可见。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    A["ChatClient 观测"] --> B1["Advisor 观测<br/>QuestionAnswerAdvisor"]
    B1 --> E["Embedding 观测<br/>(query向量化)"]
    B1 --> V["VectorStore 观测<br/>ADD / QUERY"]
    A --> B2["ChatModel 观测<br/>(带检索上下文的推理)"]
    V -->|"内置Handler<br/>VectorStoreQueryResponseObservationHandler"| Q["命中内容入Context<br/>(高基数,只进事件流)"]
```

## 9.2 依赖与准备

> **需在 pom.xml 中添加依赖，本篇不实际添加**（RAG 属教学规划：`spring-ai-starter-vector-store-pgvector` + `spring-ai-vector-store-advisor`；demo01 现有 pom 无 profile 机制）：

向量库用 PgVector（`spring-ai-starter-vector-store-pgvector` + `spring-ai-vector-store-advisor`）。**没有本地 PG 也能学**：本关核心是观测结构，VectorStore 换 `SimpleVectorStore`（内存实现，spring-ai-vector-store 自带）全部结论不变——学习第一，零安装（与 07 关同一原则）。新增两个配置类（完整文件）：

```java
// src/main/java/demo/demo01/config/SimpleVectorStoreConfig.java（完整文件，零安装路线）
package demo.demo01.config;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SimpleVectorStoreConfig {

    @Bean
    public VectorStore vectorStore(EmbeddingModel embeddingModel) {
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
```

```java
// src/main/java/demo/demo01/config/KnowledgeBaseInitializer.java（完整文件）
package demo.demo01.config;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/** 启动时一次性灌入"设备手册"，模拟工业知识库（ApplicationRunner：容器就绪后执行） */
@Component
public class KnowledgeBaseInitializer implements ApplicationRunner {

    private final VectorStore vectorStore;

    public KnowledgeBaseInitializer(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @Override
    public void run(ApplicationArguments args) {
        vectorStore.add(List.of(
                new Document("CNC-001 主轴温度超过75度需停机检查冷却系统，常见原因是冷却液不足或散热器堵塞。"),
                new Document("AGV-07 振动超过4说明导轮磨损，建议更换导轮并校准轨道。")));
    }
}
```

## 9.3 RAG Agent：Advisor 注入检索（`ChatConfig` v3 + `ChatController` v5）

RAG 的挂载点在 **ChatClient 构造处**——按 demo01 习惯就是升级 `ChatConfig`，controller 不动：

```java
// src/main/java/demo/demo01/config/ChatConfig.java（本关完整版 v3，RAG 版）
package demo.demo01.config;

import demo.demo01.tool.TimeTool;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    // 9.2 关的 SimpleVectorStore（或 pgvector 自动装配）
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, VectorStore vectorStore) {
        return builder
                .defaultTools(new TimeTool())
                .defaultAdvisors(QuestionAnswerAdvisor.builder(vectorStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(3)
                                .similarityThreshold(0.5)
                                .build())
                        .build())
                .build();
    }
}
```

规格卡：`QuestionAnswerAdvisor` 与 `SearchRequest`（javap 实证，spring-ai-vector-store-advisor 2.0.0 / spring-ai-vector-store 2.0.0）——这张表回答"RAG 挂载链上每个 builder 能配什么、不配时默认是什么"：

| 方法 | 签名 | 说明 |
|---|---|---|
| QuestionAnswerAdvisor.builder | `builder(VectorStore)` | 静态工厂；产物实现 `BaseAdvisor`，进 `defaultAdvisors` 即挂载 |
| Builder.searchRequest | `searchRequest(SearchRequest)` | 检索参数整体注入；不配时用 `SearchRequest` 默认值（topK=4、阈值 0.0） |
| Builder.order | `order(int)` | Advisor 链序，多 Advisor 共存时定执行先后；**默认 0**（构造器字节码实证） |
| Builder.promptTemplate | `promptTemplate(PromptTemplate)` | 命中文档注入 prompt 的模板，默认"问题+上下文"形态 |
| Builder.protectFromBlocking | `protectFromBlocking(boolean)` | scheduler 便捷开关（字节码实证）：`true` → 用 `BaseAdvisor.DEFAULT_SCHEDULER`（boundedElastic，检索不堵 EventLoop）；`false` → `Schedulers.immediate()`；与 `scheduler(...)` 二选一 |
| SearchRequest.Builder.topK | `topK(int)` | 召回条数，**默认 4**（构造器字节码实证） |
| SearchRequest.Builder.similarityThreshold | `similarityThreshold(double)` | 相似度门槛，**2.0.0 默认 0.0 即不过滤**（构造器字节码实证；1.0 GA 起默认同为 0.0，并非更早传闻的 0.75）——跨版本务必显式配，别把过滤交给默认值 |
| SearchRequest.Builder.similarityThresholdAll | `similarityThresholdAll()` | 语义化写法：阈值设 0 全量召回 |
| SearchRequest.Builder.filterExpression | `filterExpression(String)` | 元数据过滤表达式（如按设备类型筛文档），另有 `Filter.Expression` 形态 |

`ChatController` 本关**零改动**（仍是 08 关 v4）——Advisor 是 ChatClient 的默认配置，挂载对使用方完全透明；这也是"RAG 是 Advisor"这个设计的第一层红利。

```java
// src/main/java/demo/demo01/controller/ChatController.java（本关完整版 v5，与 v4 相同——列出以供对照）
package demo.demo01.controller;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

@RestController
@RequestMapping("/demo01")
public class ChatController {

    @Autowired
    private ChatClient client;               // ★ ChatConfig v3：TimeTool + RAG Advisor

    @Autowired
    private AgentEventCollector eventCollector;

    @Autowired
    private ObservationRegistry registry;

    @GetMapping("/chat")
    public String chat(String prompt) {
        return client.prompt().user(prompt).call().content();
    }

    @GetMapping("/events")
    public List<AgentEvent> events() {
        return eventCollector.drain();
    }

    @GetMapping(value = "/observe/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<AgentEvent>> observeStream() {
        return eventCollector.stream()
                .map(e -> ServerSentEvent.<AgentEvent>builder(e).event("agent-event").build());
    }

    @GetMapping(value = "/chat/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<String>> chatStream(String prompt) {
        String reqId = String.valueOf(System.nanoTime());
        return doStream(prompt)
                .doOnCancel(() -> Observation
                        .createNotStarted("agent.stream.cancelled", Observation.Context::new, registry)
                        .highCardinalityKeyValue("stream.req", reqId)
                        .observe(() -> { }))
                .doOnError(e -> Observation
                        .createNotStarted("agent.stream.error", Observation.Context::new, registry)
                        .lowCardinalityKeyValue("phase", "stream")
                        .error(e)
                        .observe(() -> { }));
    }

    private Flux<ServerSentEvent<String>> doStream(String prompt) {
        return client.prompt()
                .system("你是工厂现场巡检与交接助手。")
                .user(prompt)
                .stream()
                .content()
                .map(token -> ServerSentEvent.<String>builder(token).event("delta").build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder("[完成]").event("done").build()));
    }
}
```

## 9.4 观测侧：新增 Advisor 与 VectorStore 两个 Handler（完整文件）

```java
// src/main/java/demo/demo01/config/RagObservationHandlers.java（完整文件）
package demo.demo01.config;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;

/** Advisor + 检索质量观测：产出"检索环节"专属事件（一个文件两个 Handler，事件都走 collector.accept 统一出口） */
@Configuration
public class RagObservationHandlers {

    @Autowired
    private AgentEventCollector collector;

    @Autowired
    private Tracer tracer;

    @Bean
    public ObservationHandler<AdvisorObservationContext> advisorTraceObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof AdvisorObservationContext;
            }

            @Override
            public void onStop(AdvisorObservationContext context) {
                collector.accept(new AgentEvent("ADVISOR", context.getAdvisorName(),
                        "order=" + context.getOrder(), traceId(), Instant.now()));
            }
        };
    }

    @Bean
    public ObservationHandler<VectorStoreObservationContext> vectorStoreTraceObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof VectorStoreObservationContext;
            }

            @Override
            public void onStop(VectorStoreObservationContext context) {
                String detail = "operation=" + context.getOperationName()
                        + " topK=" + (context.getQueryRequest() != null ? context.getQueryRequest().getTopK() : "?")
                        + " 命中=" + (context.getQueryResponse() != null ? context.getQueryResponse().size() : 0);
                collector.accept(new AgentEvent("RETRIEVAL", context.getOperationName(), detail, traceId(), Instant.now()));
            }
        };
    }

    private String traceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

规格卡：两个观测 Context（javap 实证，spring-ai-client-chat 2.0.0 / spring-ai-vector-store 2.0.0）——这张表回答"Handler 里能从上下文取到哪些字段、哪些可能为 null"：

`AdvisorObservationContext`（继承 `Observation.Context`）：

| 方法 | 返回值 | 说明 |
|---|---|---|
| getAdvisorName | `String` | Advisor 名（如 `QuestionAnswerAdvisor`），时间线 name 列取它 |
| getOrder | `int` | 链序号，多 Advisor 排障时定位执行顺序 |
| getChatClientRequest | `ChatClientRequest` | 进入该 Advisor 时的请求快照 |
| getChatClientResponse | `ChatClientResponse` | 离开时的响应快照——**onStart 阶段为 null**，stop 后才有值 |

`VectorStoreObservationContext`（继承 `Observation.Context`）：

| 方法 | 返回值 | 空值/边界 |
|---|---|---|
| getOperationName | `String` | `QUERY` / `ADD` 等操作名 |
| getQueryRequest | `SearchRequest` | 查询参数（topK/阈值）——**ADD 操作无查询，可为 null** |
| getQueryResponse | `List<Document>` | 命中文档列表——**QUERY 完成前 / ADD 时为 null**（正文说的"真实状态机"就是它） |
| getDimensions | `Integer` | 向量维度，由具体实现填，可 null |
| getSimilarityMetric | `String` | 相似度度量名（如 cosine），可 null |

两个工程细节：

- `collector.accept(...)` 是 03 关就留下的公共入口（05 关接 SSE 也在它里面）——本关两个 Handler 直接复用，前端时间线不用区分事件来自哪个 Handler。**注意**：若你未做 06 关（没引 tracing bridge），去掉 `Tracer` 相关字段即可，traceId 传 `"no-trace"`。
- **`getQueryResponse()` 可能为 null**——ADD 操作没有查询结果；QUERY 操作才有。观测代码对 null 的容忍不是防御式编程，是这个 API 的真实状态机。
- 内置的 `VectorStoreQueryResponseObservationHandler`（javap 实证存在于 spring-ai-vector-store）会把命中内容放入高基数标签——**生产慎用**：命中文档正文进标签 = 基数灾难 + 内容泄露，自建 Handler 只取 `size()` 正是 07 关基数纪律的实践。

## 9.5 RAG 全链路的观测事件序列（预期）

一次 `CNC-001 主轴温度高怎么办？` 的 `/chat` 请求：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant CC as ChatClient
    participant QA as QuestionAnswerAdvisor
    participant VS as 向量检索（RETRIEVAL）
    participant M as ChatModel

    U->>CC: /chat？prompt=CNC-001 主轴温度高怎么办
    CC->>QA: 进入 Advisor 链（ADVISOR 事件：检索开始）
    QA->>VS: QUERY topK=3
    VS-->>QA: 命中 = 1（手册片段）
    QA-->>CC: 手册上下文拼进 Prompt
    CC->>M: 带手册上下文推理
    M-->>CC: 回答
    CC-->>U: 返回回答（CHAT_CLIENT span 闭合）
```

回答质量排障的黄金路径：**答案胡说 → 查 RETRIEVAL 事件 → 命中 0 或命中了无关文档 → 调 topK/阈值/切库**。观测把"模型问题"和"检索问题"切开了——这是 RAG 可观测的核心价值。

黄金路径再补一组**水位判据**——命中数不止排障时用，聚合起来就是检索健康的日常水位线：

| 水位指标 | 健康区间 | 越界判读（先查什么） |
|---|---|---|
| 检索命中率（命中 ≥1 的请求占比） | >90% | 先查相似度阈值过高 / topK 过小，再查语料覆盖 |
| 平均命中数 / topK | 30%～70% | 长期顶满 = 语料太稀或阈值太松（凑数命中）；长期贴 0 = 查询与语料错位 |
| 「命中 0」占比 | <10% | >10% 即告警——批量答非所问的前兆；顺序：阈值/topK → embedding 模型 → 语料覆盖缺口 |

## 9.6 Postman 测试

| 用例 | 操作 | 现象 |
|---|---|---|
| RAG 问答 | `GET /demo01/chat?prompt=CNC-001主轴温度高该怎么处理` | 回答含手册内容（冷却系统/散热器），而非泛泛建议 |
| 检索事件 | 查 `/demo01/events` 或订阅 SSE | 出现 `ADVISOR(QuestionAnswerAdvisor)` 与 `RETRIEVAL(QUERY topK=3 命中=1)` 事件，位于两个 LLM 事件之间 |
| 命中数变化 | 问一个知识库没有的问题（"食堂菜单"） | `命中=0`，回答退化为模型常识——用观测解释"为什么答得差" |
| 工具 vs 检索对比 | `prompt=现在几点` | 无 RETRIEVAL 事件、有 TOOL 事件；RAG 问答反之——两种知识来源在时间线上一眼可辨 |
| Embedding 观测 | 观察事件流/console | RETRIEVAL 前有 embedding 相关 span（query 向量化）——检索耗时的大头常在这里 |

## 9.7 本关沉淀

- Advisor/VectorStore/Embedding 都有原生观测点，加 Handler 即可消费；
- 检索质量三要素：检索了吗（有无 span）、命中多少（size）、命中好坏（内容看 trace）；前两个进事件流，第三个只进 trace；
- 内置 QueryResponse Handler 会把文档正文放高基数标签，生产用自建 Handler 只取聚合值；
- RAG 排障先看时间线再怀疑模型——观测切开"检索问题"与"模型问题"。

**下一关**：观测代码自己怎么测？trace 怎么跨服务传？→ [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]

## 9.8 适用场景与不适用场景

**✅ 适用场景**：

- 回答 RAG 观测三问——"这次回答检索了吗（有无 db span）/检索回了什么（topK、命中数）/检索占多少时延（Advisor+Embedding span 嵌套）"；
- 回答质量排障的黄金路径——答案胡说 → 查 RETRIEVAL 事件命中数 → 命中 0 或命中无关文档就调 topK/阈值/切库，切开"检索问题"与"模型问题"；
- Advisor 编排观测——`AdvisorObservationContext` 的 getAdvisorName/getOrder 定位每个 Advisor 的执行与耗时；
- 检索质量进事件流——自建 VectorStore Handler 只取 topK/命中数等聚合值，走 `collector.accept` 统一出口；
- 辨析两种知识来源——时间线上 RETRIEVAL 与 TOOL 事件一眼可分（RAG 问答 vs 工具问答）。

**❌ 不适用场景**：

- 生产开 `log-query-response` 让文档正文进标签——基数灾难 + 内容泄露，内置 QueryResponse Handler 生产慎用；
- 假定 `getQueryResponse()` 恒非 null——ADD 操作没有查询结果，null 容忍是这个 API 的真实状态机；
- 不引向量库/embedding 依赖就等检索观测——观测点跟着能力 jar 走，依赖未引入则事件不发；
- 用检索观测替代检索效果评估——观测回答"检索了吗/回了多少"，命中好坏要靠离线评估闭环（数据飞轮）；
- 未做 06 关时硬注入 Tracer——去掉 Tracer 字段、traceId 传 `"no-trace"` 即可，结构不变。

## 9.9 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| AdvisorObservationContext | 编排层观测：getAdvisorName / getOrder / getChatClientRequest(Response) |
| VectorStoreObservationContext | 检索观测：getOperationName / getQueryRequest(topK) / getQueryResponse(size) |
| 检索质量三要素 | 检索了吗（有无 span）、命中多少（size）、命中好坏（正文只进 trace） |
| collector.accept 复用 | RAG Handler 走 03 关公共出口，前端时间线不区分事件来源 |
| RETRIEVAL 事件判读 | 命中=0 或命中无关文档 = 检索问题；命中正常仍答错 = 模型/上下文问题 |
| Embedding 观测 | query 向量化常是检索耗时大头，事件先于 RETRIEVAL 出现 |
| QuestionAnswerAdvisor | RAG 即 Advisor：挂 ChatClient 默认配置，controller 零改动、对使用方透明 |

### 合上书自测（先答再回正文核对）

1. "这次回答检索了吗"看哪个事件？命中数从 `VectorStoreObservationContext` 的哪个方法取？
2. `getQueryRequest()` 与 `getQueryResponse()` 各自什么时候为 null？哪种操作形态会踩到？
3. `SearchRequest` 不配 `similarityThreshold` 时 2.0.0 默认是多少？为什么"跨版本务必显式配"仍然成立？
4. 内置 `VectorStoreQueryResponseObservationHandler` 生产慎用的两条理由是什么？自建 Handler 怎么避开？
5. RETRIEVAL 事件"命中=1 但答案仍错"时，下一步该怀疑检索还是模型？黄金路径怎么走？

## 9.10 架构师深水区 I：检索质量的离线指标与在线代理指标

9.5 的水位判据回答"检索环节**活着吗**"（运行时健康）；深水区第一问是"检索得**好不好**"。这件事分两个世界，混用口径是最常见的架构错误。

### 9.10.1 离线指标：拿金标准集算"真分数"

**金标准集**（gold standard：人工标好"这个问题应该命中哪些文档"的问答对集合）是离线评估的地基——起步不必大，先 50~100 条覆盖高频问题类型，再按用途分层扩；构建方法论、分层与版本化见 [教程 16-评估与可观测生态/02-评估数据集管理与版本化] §2，人工标注的产能与质检联动见 [教程 16-评估与可观测生态/04-标注平台与人工质检运营] §2.4。三个核心指标（评估侧离线算，不在服务进程里）：

| 指标 | 回答什么 | 怎么算（top-k 检索、共 Q 个问题） | 对标注的要求 |
|---|---|---|---|
| Hit Rate@k（命中率） | 相关文档"进没进"前 k | 至少含一个相关文档的问题数 ÷ 问题总数 | 二值（相关/不相关） |
| MRR（平均倒数排名，Mean Reciprocal Rank） | 第一个相关文档"排多前" | 各问题第一个相关名次的倒数（第 1 名记 1、第 2 名记 0.5…）取平均 | 二值 + 名次 |
| NDCG（归一化折损累计增益，Normalized Discounted Cumulative Gain） | 全部相关文档"整体排多好"（越相关越该靠前） | 每个名次的贡献按 log 折损累加，再除以理想排序值归一到 0~1 | **分级**相关性（0/1/2…） |

三者分工：Hit Rate 管"召回底座漏没漏"，MRR 管"好的排没排前面"，NDCG 管"分级相关的整体编排"——Ragas 的 context 系列指标与 Langfuse 侧车是它们的工程化承载（[教程 16-评估与可观测生态/00-Langfuse与Ragas集成] §3）。MRR 的最小 Java 形态（方法级片段，评估工程内自组织成类；只依赖 `Document.getId()`——javap 实证 spring-ai-commons 2.0.0，金标准集形态 `Map<问题, Set<相关docId>>`）：

```java
// 评估侧离线脚本（方法级片段；import：java.util.function.Function / java.util.Map / java.util.List
// 与 org.springframework.ai.document.Document）
static double mrr(Map<String, Set<String>> gold, Function<String, List<Document>> retrieve, int k) {
    double sum = 0;
    for (Map.Entry<String, Set<String>> e : gold.entrySet()) {
        List<String> ids = retrieve.apply(e.getKey()).stream()
                .map(Document::getId)               // javap 实证：Document.getId() -> String
                .limit(k)
                .toList();
        int best = k + 1;                           // 找第一个命中的相关文档名次（1-based）
        for (int i = 0; i < ids.size(); i++) {
            if (e.getValue().contains(ids.get(i))) { best = i + 1; break; }
        }
        sum += best <= k ? 1.0 / best : 0.0;        // 第 1 名记 1、第 2 名记 0.5……未命中记 0
    }
    return sum / gold.size();
}
```

### 9.10.2 在线代理指标：没有标准答案时的"行为信号"

线上请求没有金标准答案，只能找**代理指标**（proxy：本身不是质量，但与质量相关、可实时计算的行为信号）。检索观测链上现成的三个：

1. **rerank 后 top1 置信度**——先看实证前提：Spring AI 2.0.0 **没有内置 rerank 组件**（[教程 15-架构师进阶/07-重排序与Rerank工程] §0 的 jar 实证）；自建 rerank 管线（同篇 §3）的 top1 分数就是现成的检索质量代理——它的 p50 分布持续下沉 = 检索退化或语料漂移的前兆，往往比"命中数"见顶更早。
2. **相似度分数分布**——`Document.getScore()`（javap 实证返回 `Double`、**可能为 null**：是否填充取决于具体 VectorStore 实现，接告警前先对所用实现实测一遍）。记 p50/p95 聚合值（分流口径见 9.11）；注意分数**跨模型版本不可比**——这是事故③的根源。
3. **命中数水位**——9.5 已给；它的局限也在那："命中更多"不等于"更好"（事故②）。

**归因分界**——答案被判错时，观测能把"检索的锅"与"生成的锅"切到多细：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["一次回答被判错"] --> B{"RETRIEVAL 事件<br/>命中 = 0？"}
    B -->|"是：入口被挡"| C["检索问题·入口层<br/>阈值过高 / topK 过小 / 语料缺口"]
    B -->|"否：有命中"| D{"命中片段与问题相关吗<br/>（离线金标准集或人工抽检裁决）"}
    D -->|"不相关"| E["检索问题·排序层<br/>换 embedding / 上 rerank"]
    D -->|"相关"| F["生成问题<br/>prompt 模板 / 模型能力"]
```

归因分界的尽头是两个世界的接口：观测与人工抽检只能判"相关不相关"这半步，**"相关但答案仍错"是不是生成的问题、检索排序整体好不好，最终裁决权在离线评估**（9.13 分工表）。

类比：离线指标像**驾校科目考试**（有标准答案、可反复重考），在线代理指标像**行车记录仪**（没人给你打分，只能从刹车、变道信号推断开得好不好）——拿代理指标当考试成绩，是检索质量治理里最常见的口径错位。

**节末自查**：你的系统今天就算得出 Hit Rate 吗？算不出的话，缺的是金标准集，还是检索结果的留痕？

## 9.11 架构师深水区 II：检索观测自身的开销账——每个 chunk 的属性往哪放

9.4 立了规矩（内置 QueryResponse Handler 生产慎用、自建只取 size）；深水区把这笔账算全。检索观测自身的开销有三个维度，每个维度对应一条"该进哪"的分流线：

**维度一：标签基数（最重的一笔）**。把 docId 打进指标标签 = **高基数红线**的最典型案例：基数（cardinality：一个标签能取的不同值的个数）——10 万文档库 × 每天被命中的组合数，Prometheus 里**每个标签组合是一条独立时间序列**（一条独立曲线），序列总量按"文档数 × 天"滚雪球，TSDB（时序数据库）直接被撑爆。类比：指标标签像账本的**索引页**——每来一个新组合就要新开一页，docId 这种取值上万的标签等于按客户逐个开页，账本先胖死。熔断机制正本在 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5；检索场景的落实：**指标只留低基数聚合值**（命中数/topK/阈值/有无命中），docId 级的"哪些文档被命中最多"走日志/数仓离线聚合，不进指标。

**维度二：span 体积**。命中正文进 span 属性，每条 trace 膨胀约 `chunk 长度 × topK` 字节——采样留存的存储成本按倍数涨（"一次观测多少钱"的总账在 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11）。结论：正文不进 span；要内容看日志采样或专门的评估留痕。

**维度三：Handler 时延**。`onStop` 在请求路径上同步执行——自建 Handler 只做取值 + 字符串拼接 + `collector.accept`（内存队列）；任何 IO（写库/发远端）都必须挪到异步侧，否则观测自己变成时延源。

| 数据 | 去处 | 基数性质 |
|---|---|---|
| 命中数 / topK / 阈值 / 有无命中 | 指标（聚合） | 低基数，可告警 |
| docId、逐文档分数 | trace 属性（随采样兜底） | 高但有限 |
| 命中正文 | 事件流/日志采样，甚至不记 | 无基数概念但体积大 |
| embedding 模型版本 | 指标标签（版本数有限） | 可控——事故③的定位钥匙 |

**节末自查**：有人提议"把 docId 放进指标标签，方便按文档聚合命中量"——你用哪个维度的哪笔账拦住他？替代方案走哪条出口？

## 9.12 架构师深水区 III：生产事故反查三例——检索观测的三个盲区

（承接 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.10 的反查风格，聚焦检索专属盲区；每例按症状→根因→第一动作→防复发。）

### 事故① 检索全空但链路全绿

- **症状**：用户反馈"回答全是泛泛而谈"；看板上 span 全部正常闭合、无 error span、无超时——一片绿。
- **根因**：观测只记"查询执行了吗"，不记"结果集多大"。VectorStore span 正常闭合只说明**查询成功**——命中 0 条也是成功；若没接自建 Handler 聚合命中数（9.4 的 RETRIEVAL 事件只在接了自建 Handler 时才存在），这就是盲区。
- **第一动作**：先看有没有"命中 0 占比"指标（9.5 水位表第三行）；没有就补——`getQueryResponse() == null || isEmpty()` 计数器（方法均 javap 实证；null 容忍是 9.4 讲过的真实状态机）。顺手核对相似度阈值：2.0.0 默认 0.0 不过滤（9.3 规格卡），若配了 0.5 这类值，阈值挡掉全部召回正是"全空"的最常见直接死因。
- **防复发**：命中 0 占比 >10% 告警；阈值变更走灰度与数据飞轮闭环（[教程 15-架构师进阶/15-数据飞轮与持续改进]）。

### 事故② top_k 调大后指标反而降

- **症状**：为提命中率把 topK 3→10；命中率确实涨了，答案质量投诉却变多——"检索看起来更好了，效果更差了"。
- **根因**：**Lost in the Middle**（Liu et al. 2023 实证的现象：长上下文中间段的信息利用率显著低于头尾）——topK 调大后无关片段成批挤进 prompt，真正相关的片段被淹没在中间。观测口径同步错位：命中率把"召回更多"记成"更好"，与业务口径（答案对不对）脱钩。
- **第一动作**：按名次分层看分数——top1 分数 vs 第 5~10 名分数；后段普遍贴着阈值线 = 凑数命中。对策组合：`similarityThreshold` 收紧 + rerank 把相关片段顶到头尾（[教程 15-架构师进阶/07-重排序与Rerank工程] §1 的 bi/cross-encoder 结构性分工正是为这一步服务）。
- **防复发**：9.5 水位表第二行"平均命中数/topK 长期顶满 = 凑数命中"进日常看板；调 topK 必须回离线金标准集重算（9.10.1），不许只看在线命中率拍板。

### 事故③ Embedding 换版后相似度分数整体漂移没告警

- **症状**：升级 embedding 模型（或供应商静默改版同款模型）后，相似度分数整体下移；阈值 0.5 开始成批误杀，命中 0 占比缓慢爬升数天无人察觉——期间没有任何 error span。
- **根因**：相似度分数是**模型的产物，不是物理量**——不同模型/版本的分数分布整体平移、不可横比（类比：换了刻度不同的体温计，老的发烧线不能沿用）；阈值却按旧分布拍死，观测侧又没有"分数分布"监控——单次分数看不出整体漂移。
- **第一动作**：查分数分布周环比（9.11 分流表里的 p50/p95 聚合值——这就是它存在的意义）；确认整体平移后冻结阈值自动调整，用离线金标准集重建基线再定新阈值；embedding 模型版本作为低基数标签随指标记录（9.11 表末行），漂移起点一查便知。
- **防复发**：分数 p50/p95 与命中 0 占比联动进看板——"分数整体下移 + 命中 0 上升"是换版漂移的指纹组合。

**节末自查**：三例的共同点是什么？（提示：都是"span 全绿但业务已坏"——指标体系里必须有一个直接绑业务结果的量，不能只有链路健康量。）

## 9.13 架构师深水区 IV：分工地图——观测、评估、架构升级各管一段

| 要深挖什么 | 去哪 | 分工边界 |
|---|---|---|
| span 树长相倒推根因（通用手法） | [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.10-1.13 | 13/01 管全组件通用的反查/量化账/采样决策；本篇只管检索专属盲区 |
| 指标基数治理与熔断机制 | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5 | 机制正本在 13/07；本篇给检索场景的具体案例（docId 红线） |
| 观测代码怎么测、trace 怎么透传 | [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.1-10.3 | 自建 Handler 的测试归 13/10 |
| 七大观测点与配置键总表 | [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面] §11.2-11.3 | jar 实证 ground truth 在 13/11 |
| 检索效果最终裁决（金标准集/Ragas 指标） | [教程 16-评估与可观测生态/02-评估数据集管理与版本化] §2、[教程 16-评估与可观测生态/00-Langfuse与Ragas集成] §3 | 观测回答"发生了什么"，评估回答"好不好"——9.10 只是两界的接口 |
| 混合检索 / Agentic RAG（检索架构升级） | [教程 15-架构师进阶/04-高级RAG与AgenticRAG] §3 | 多路召回 + 重排的架构正本 |
| rerank 管线与 top1 置信度代理 | [教程 15-架构师进阶/07-重排序与Rerank工程] §1、§3 | 2.0.0 无内置 rerank；自建管线的分数是本篇代理指标的来源 |

总判据一句话：**观测回答"检索发生了没有、多大、多快"；评估回答"结果好不好"；架构升级回答"怎么变好"**——三者互相喂信号，谁也不能替代谁。

**节末自查**：老板问"给检索质量装个监控要多久"——你的第一反问应该是什么？（提示：他要的是观测、评估还是指标治理？三者工作量差一个量级。）

**下一篇**：[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]——观测代码自己怎么测、trace 怎么跨服务传。
