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
| SearchRequest.Builder.similarityThreshold | `similarityThreshold(double)` | 相似度门槛，**2.0.0 默认 0.0 即不过滤**（构造器字节码实证）——与 1.x 的 0.75 不同，跨版本务必显式配 |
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
3. `SearchRequest` 不配 `similarityThreshold` 时 2.0.0 默认是多少？与 1.x 的差异意味着什么风险？
4. 内置 `VectorStoreQueryResponseObservationHandler` 生产慎用的两条理由是什么？自建 Handler 怎么避开？
5. RETRIEVAL 事件"命中=1 但答案仍错"时，下一步该怀疑检索还是模型？黄金路径怎么走？

**下一篇**：[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]——观测代码自己怎么测、trace 怎么跨服务传。
