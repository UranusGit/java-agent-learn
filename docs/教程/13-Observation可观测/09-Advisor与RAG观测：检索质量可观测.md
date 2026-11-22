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
- 内置的 `VectorStoreQueryResponseObservationHandler`（javap 实证存在于 spring-ai-vector-store）在 2.0.0 的真实形态 = onStop 把命中正文整段打进 INFO 日志（sources + 实跑双证，§9.8 场景三有对照实验）；查询文本则由默认 Convention 进高基数键 `db.vector.query.content`——**生产慎用**：正文与查询文本出请求边界 = 内容泄露面，自建 Handler 只取 `size()` 等聚合值正是 07 关基数纪律的实践。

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
- 内置 QueryResponse Handler 会把命中正文整段打进 INFO 日志（2.0.0 实跑实证，§9.8 场景三），生产用自建 Handler 只取聚合值；
- RAG 排障先看时间线再怀疑模型——观测切开"检索问题"与"模型问题"。

**下一关**：观测代码自己怎么测？trace 怎么跨服务传？→ [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]


## 9.8 企业级应用场景


> **本节做什么**：§9.1-9.7 给了检索观测的完整机制——三问（检索了吗/命中多少/Advisor 耗时分布）、Advisor 与 VectorStore 两个观测点、`getQueryResponse()` 的 null 状态机、命中数水位三表。这些是**机制**；本节把它们装进**检索质量观测的行业现场**：IT 知识库的三问归因、律所判例库的换版漂移指纹、药企医学文献库的属性分流对照、设计院图集库的过滤观测、餐饮 SOP 库的离线金标准评估、出版社选题库的热更新状态机——六个场景同一件核心事：**让"检索了吗、命中多少、分多高"从感觉变成可取证、可对账、可归因的数**。分工说清楚：与 §9.9 的分工——那边回答"什么场景该上检索观测、哪些坑别踩"的选型判断题，本节回答"决定要做之后，各行业怎么落"的行业现场题；与 00-08 关场景节的分工——00 关是接入**看见**、01 关是**读懂**、02 关是**治理**、03 关是**存证**、04 关是**合规**、05 关是**出门**、06 关是**贯穿**、07 关是**入账**、08 关是**流式账**，本篇是**检索质量账**——观测把"检索问题"与"模型问题"切开，命中数、分数、命中 0 占比都要能逐字对账。六个场景的行业+落点组合与前九关零重复。
>
> **零真实 LLM + 双桩口径（本篇特化）**：六场景的"模型行为"由聊天桩扮演——`FakeChatModel` 只覆写 `call(Prompt)`（铁律 0 实证，spring-ai-model 2.0.0：ChatModel 唯一 abstract；本篇全同步链路，不涉流式），观测包裹与真模型同构（`CHAT_MODEL_OPERATION.observation(...)`，LLM 行才与 RETRIEVAL 行同进一条账本）。**检索行为由嵌入桩定死**——`DeterministicEmbeddingModel` 只实现 EmbeddingModel 的两个 abstract：`call(EmbeddingRequest)` 与 `embed(Document)`（铁律 0 实证：`embed(String)/embed(List)/dimensions()` 全是 default，`embed(String)` 经 `embed(List)` 落到 `call`；SimpleVectorStore 灌库走 `embed(Document)`、查询向量化走 `embed(String)→call`，两条路同一个 `embedText` 兜底，库内自洽）。嵌入桩有两代"模型"：**v1 词级**（词表词出现一次在其专属维度计 1）与 **v2 字级**（相邻字符对摊到 128 个哈希桶）——同一批语料同一批问题，v2 分数整体下移（实测 top1 p50 从 0.8165 落到 0.3145），§9.13 事故③"换版漂移"由此变成一次 curl 可复现的指纹。检索的全部读数（命中数、逐文档分数、命中 0 占比）确定性可对账：本批四次冷启动（50963/51137/51258/51454）13 份输出逐字节一致。
>
> **阈值口径（先看数再判档）**：场景二的漂移对照用 `similarityThresholdAll()` 阈值全放取数——若按 0.5 检索，v2 那批 0.18~0.46 的分数会整个被挡掉，你连"漂移了"都看不见；0.5 的命中判定挪到代码里做。**排障先拿分数、判定另用一把尺**，这正是 §9.11.2"相似度分数分布"聚合口径的落地姿势。

### 9.8.1 场景速查总表（按行业）


| 行业/业务线 | 现场：检索质量观测要解决什么 | 卡点：为什么"没治理"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| IT 服务台·企业知识库 | 用户投诉"答非所问"，检索问题与模型问题分不开 | 责任判给模型还是判给语料全靠吵，改一轮错一轮 | RETRIEVAL 事件命中数切开两种锅：命中=0 先查阈值/topK/语料（§9.5 黄金路径，场景一） |
| 电信运营商·话务质检知识库 | 命中 0 占比缓慢爬升数天无人察觉 | 没有"命中 0 占比"这个数，批量答非所问无前兆 | `has_hit` 两态计数器 + 占比出口（§9.5 水位表第三行，场景一同款机制） |
| 律所·判例库检索 | 换 embedding 供应商后成批误杀，无人告警 | 分数整体下移没有 error span，漂移起点查不到 | p50 聚合 + 命中 0 上升的指纹告警（§9.13 事故③，场景二） |
| 高校·教务问答知识库 | 学期选课后分数分布整体漂移，阈值失灵 | "分数是模型的产物不是物理量"没人当真 | 分数周环比 + 嵌入版本低基数标签定位漂移起点（§9.12 表末行，场景二同款机制） |
| 药企·医学文献问答 | 文献正文进了观测出口，合规审计过不了 | 习惯性挂内置 Handler，正文整段进日志 | 自建 Handler 只取聚合值 + 对照实验机器证据（§9.4，场景三） |
| 银行·产品说明书问答 | 想把 docId 打进指标标签按产品聚合命中量 | 每个标签组合一条独立时间序列，TSDB 撑爆 | 分流表：指标只留聚合值，docId 进事件流/trace（§9.12，场景三同款机制） |
| 设计院·规范图集库 | 按专业分卷检索，跨专业命中是噪音 | 命中 0 分不清"被过滤"还是"语料缺口" | `filterExpression` 元数据过滤 + 表达式进观测（§9.3 规格卡，场景四） |
| 法律援助·多业务线问答 | 同一库按业务线过滤后，质量没法横向比 | 过滤改变了召回池，裸命中率不可比 | 过滤器表达式进 RETRIEVAL 行，过滤口径随行留痕（场景四同款机制） |
| 餐饮连锁·出品标准库 | SOP 问答上线前没人说得清检索准不准 | 在线代理指标答不了"好不坏"，没有金标准没法定级 | 离线金标准集 HitRate@3 / MRR（§9.11.1，场景五） |
| 保险公司·条款知识库 | 客服说"知识库没有"其实条款就在库里 | 词表外表达的召回全灭被当成"没有" | 金标准集 miss 行暴露语料覆盖缺口（§9.11.1，场景五同款机制） |
| 出版社·选题资料库 | 语料热更新后新流程问题仍答不上 | ADD 不是 QUERY，"灌库失败还是检索没重启"靠猜 | `operation=add/query` 状态机观测 + 命中 0→1 翻转（§9.4，场景六） |
| 政务·惠企政策问答 | 政策库分批次热更新，检索口径漂移 | 灌库动作没有观测，更新效果不可对账 | ADD 观测 + 热更新前后命中数对账（场景六同款机制） |
| 电商·客服话术库 | topK 调大命中率涨了，答案投诉反而变多 | 命中率把"召回更多"记成"更好"，凑数命中 | 分层分数判读：后段贴阈值线 = 凑数命中（§9.13 事故②检索侧） |
| 全行业·检索观测方案评审 | 评审"要不要把文档正文记进观测" | 各说各话，有人全记有人全不记 | 分流表逐项裁决：指标聚合值/事件流 docId 与分数/正文不记（§9.12，场景三同款机制） |
| 全行业·RAG 上线验收 | "给检索质量装个监控要多久"说不清 | 观测/评估/治理三件事混在一句话里报价 | 三问验收单：有无 span、命中数水位、离线 MRR 基线（§9.9 与 §9.14 分工表） |

速查表的读法：**卡点列**是"没有检索观测"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（三问归因、命中数水位、属性分流、过滤观测、离线指标、ADD/QUERY 状态机）——没有一个落点需要本篇之外的新 API。

### 9.8.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：一颗确定性嵌入桩（带 v1/v2 版本开关）+ 一颗聊天桩 + 六个语料库 + 一个检索观测账本，一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由聊天桩扮演，检索读数（命中数/分数/命中 0 占比）全部由嵌入桩与 SimpleVectorStore 的确定性算法定死，逐字可对账。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test169`、启动类 `ApplicationTest169`、路由前缀 `/test169/**`、profile 名与配置文件名 `application-test169.yaml` 逐字一致；工程号本身可以换（本篇 = **test169**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 51454 (http)` 后，执行 `export PORT=51454`，下文 curl 统一用 `http://localhost:$PORT/...`（51454 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。**中文查询参数一律用 `curl -G --data-urlencode` 代劳编码**——把 UTF-8 原始字节直接排进请求行是协议违规，reactor-netty 会直接 400（08 关首跑实抓的同款坑）。语料与查询的措辞决定一切读数：每条语料的文本都是按嵌入桩词表校过的（共享哪个词、差多少分），照抄即可复现全部数字。RAG 检索是同步计算，端点一律 `Mono.fromCallable + subscribeOn(boundedElastic)`——WebFlux EventLoop 上不 block（15 夹沉淀）。每个 demo 照抄即可独立运行。

骨架目录树（六个场景共用这一个工程；桩/账本/控制器是全部场景的公共底座）：

```text
test169/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + vector-store + vector-store-advisor
└── src/main/
    ├── java/test/test169/
    │   ├── ApplicationTest169.java                    # 启动类:挂 profile test169(骨架节给出全文)
    │   ├── config/
    │   │   ├── RagStackConfig.java                    # 公共件:嵌入桩/聊天桩/六库/两支 Advisor 客户端/对照实验台
    │   │   └── CorpusSeeder.java                      # 公共件:启动灌库(固定 id)+ 开账本启动门
    │   ├── stub/
    │   │   ├── DeterministicEmbeddingModel.java       # 公共件:确定性嵌入桩(v1 词级/v2 字级两代"模型")
    │   │   └── FakeChatModel.java                     # 公共件:同步聊天桩(只覆写 call(Prompt),观测包裹与真模型同构)
    │   ├── obs/
    │   │   ├── RetrievalLedger.java                   # 公共件:检索观测账本(四类上下文 + 质量账 + 命中 0 计数)
    │   │   └── ContrastCapture.java                   # 场景三件:对照实验台的高基数键抓取 Handler
    │   └── controller/
    │       └── RetrievalOpsController.java            # 六场景共用端点:三问/漂移/对照/过滤/评估/热更新
    └── resources/
        └── application-test169.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；**vector-store 与 vector-store-advisor 两个 jar 是检索观测的全部能力来源**——观测点跟着能力 jar 走，§9.2 说过"依赖未引入则事件不发"，反过来这两个 jar 一入库，`db.vector.client.operation` 观测点就位）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test169</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:RAG 问答端点与 /actuator 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:双钥匙——自动装配 ObservationRegistry(向量库/Advisor 的观测才有真总线可挂)
             与 MeterRegistry(命中数/命中0占比计数器的本体);/actuator/metrics 直查端点也随它就位 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链与 AdvisorObservationContext 的本体,桩模型所在 ChatModel SPI -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- 向量库本体:SimpleVectorStore 与 db.vector.client.operation 观测都在这一个 jar 里 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-vector-store</artifactId>
        </dependency>
        <!-- RAG Advisor:QuestionAnswerAdvisor 挂载 ChatClient 用;sources 实证它是 BaseAdvisor,进 defaultAdvisors 即挂载 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-vector-store-advisor</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 全场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（`server.port: 0` 随机端口 + 排除无关自动配置 + 放开指标端点）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商与真实嵌入模型(全部由桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
management:
  endpoints:
    web:
      exposure:
        # 检索观测的 HTTP 出口:/actuator/metrics 直查命中两态计数(agent.retrieval.queries 的 has_hit 标签),
        # 命中 0 占比的分子分母从这里也可读——与 /test169/quality 互为印证
        include: health,metrics
```

启动类全文：

```java
// test/test169/ApplicationTest169.java —— 启动类:挂 profile test169(与配置文件名逐字自洽)
// 包根 test.test169:组件扫描覆盖 config/stub/obs/controller 全部子包——
// 嵌入桩与模型桩(stub/)、账本与抓取 Handler(obs/)、装配与灌库(config/)、六场景端点(controller/)都是普通 Bean。
package test.test169;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest169 {

    public static void main(String[] args) {
        // main 只做两件事:挂 profile + 启动——观测装配全交给自动配置(本篇知识点的本体),
        // 启动类里不放任何一行业务/观测代码,这是与 demo01 主工程一致的纪律
        // setAdditionalProfiles:profile 名与 application-test169.yaml 逐字一致,四处自洽纪律之一
        SpringApplication app = new SpringApplication(ApplicationTest169.class);
        app.setAdditionalProfiles("test169");
        app.run(args);
    }
}
```

装配全文（嵌入桩两代 + 聊天桩 + 六个库 + 两支 Advisor 客户端 + 对照实验台；**两处 sources 级关键点都在注释里**：`SimpleVectorStore.builder` 默认 `ObservationRegistry.NOOP`——不挂真总线则检索观测一发不发；对照实验台的裸 Registry 绝不能声明成 Bean——首跑实抓的装配级教训见注释）：

```java
// test/test169/config/RagStackConfig.java —— RAG 观测台装配:嵌入桩/模型桩/六个语料库/两支 Advisor 客户端/对照实验台。
// 关键一着:SimpleVectorStore.builder(...).observationRegistry(registry)——builder 默认 ObservationRegistry.NOOP,
// 不挂真总线向量库观测一发不发(sources 实证 AbstractVectorStoreBuilder.observationRegistry 默认 NOOP)。
package test.test169.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.observation.VectorStoreQueryResponseObservationHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test169.obs.ContrastCapture;
import test.test169.stub.DeterministicEmbeddingModel;
import test.test169.stub.FakeChatModel;

@Configuration
public class RagStackConfig {

    // 本装配类回答"检索观测怎么接线":观测点跟着能力 jar 走(vector-store 一入库,观测点就位),
    // 但观测能不能发出来,取决于每颗库的 builder 是否挂了真总线——见各 store 的 observationRegistry 行。

    /** v1 词级嵌入桩:IT/设计/餐饮/出版/对照五个库与判例库 v1 版共用 */
    @Bean
    public DeterministicEmbeddingModel embeddingV1() {
        return new DeterministicEmbeddingModel(1);
    }

    /** v2 字级嵌入桩:只服务判例库 v2 版——事故③"换版漂移"的对照面 */
    @Bean
    public DeterministicEmbeddingModel embeddingV2() {
        return new DeterministicEmbeddingModel(2);
    }

    /** 模型桩:同步链路唯一 ChatModel,yaml 已排除 OpenAI 自动配置——零真实 LLM 是结构保证。
     *  本篇六场景全部走同步链路(检索质量在 call 返回前就定型),stream(Prompt) 不覆写即够:
     *  default 方法只会在流式场景炸(08 关沉淀),同步场景碰不到它 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry) {
        return new FakeChatModel(registry);
    }

    /** IT 服务台库:五个 Bean 共用同一构造法——builder(嵌入桩) + observationRegistry(真总线)。
     *  关键一着在 observationRegistry:builder 默认 NOOP,不挂真总线则 QUERY/ADD 观测一发不发
     *  (sources 实证 AbstractVectorStoreBuilder.observationRegistry 默认 ObservationRegistry.NOOP) */
    @Bean
    public VectorStore itStore(DeterministicEmbeddingModel embeddingV1, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingV1).observationRegistry(registry).build();
    }

    /** 设计院规范库:文档带 discipline 标量元数据,供 §9.3 规格卡的 filterExpression 行落地 */
    @Bean
    public VectorStore designStore(DeterministicEmbeddingModel embeddingV1, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingV1).observationRegistry(registry).build();
    }

    /** 判例库 v1 版:词级向量——漂移对照的"旧刻度" */
    @Bean
    public VectorStore lawStoreV1(DeterministicEmbeddingModel embeddingV1, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingV1).observationRegistry(registry).build();
    }

    /** 判例库 v2 版:字级向量——同一批语料同一批问题,分数整体下移(漂移对照的"新刻度")。
     *  两库各挂各的嵌入版本是刻度隔离的关键:库内自洽(向量与查询同版本),库间不可横比——
     *  这正是 §9.12 事故③"分数是模型的产物,不是物理量"的可复现形态 */
    @Bean
    public VectorStore lawStoreV2(DeterministicEmbeddingModel embeddingV2, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingV2).observationRegistry(registry).build();
    }

    /** 餐饮出品标准库:固定 id(sop-001..006)是金标准集能对上的前提——
     *  评估指标(HitRate/MRR)全是按 id 对答案的算术,id 一漂,分数全废 */
    @Bean
    public VectorStore sopStore(DeterministicEmbeddingModel embeddingV1, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingV1).observationRegistry(registry).build();
    }

    /** 出版社选题库:只有两条种子语料——热更新语料的 ADD 观测(场景六)在它上面发生 */
    @Bean
    public VectorStore pubStore(DeterministicEmbeddingModel embeddingV1, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingV1).observationRegistry(registry).build();
    }

    /** 对照库:实验台 Registry 在本方法内局部创建(绝不声明成 Bean!)——实证教训:一旦把裸 Registry 声明成
     *  @Bean,Boot 的 ObservationRegistry 自动装配(@ConditionalOnMissingBean)整个退位,全上下文只剩这一颗,
     *  所有组件共用它,new 进去的内置 Handler 也就上了全总线(首跑实测:全部库的命中正文都进了日志)。
     *  局部对象才真正与主总线隔离:对照库的 QUERY 不进主账本、不进指标,只进内置 Handler(日志)与抓取 Handler */
    @Bean
    public VectorStore contrastStore(DeterministicEmbeddingModel embeddingV1, ContrastCapture capture) {
        ObservationRegistry contrastRegistry = ObservationRegistry.create();
        contrastRegistry.observationConfig().observationHandler(new VectorStoreQueryResponseObservationHandler());
        contrastRegistry.observationConfig().observationHandler(capture);
        return SimpleVectorStore.builder(embeddingV1).observationRegistry(contrastRegistry).build();
    }

    /** IT 服务台客户端:QuestionAnswerAdvisor 挂 defaultAdvisors 即挂载(topK=3、阈值=0.5)——
     *  RAG 即 Advisor:controller 零感知检索的存在,这正是 §9.3"第一层红利"在本 demo 的样子 */
    @Bean
    public ChatClient itClient(FakeChatModel fakeChatModel, ObservationRegistry registry,
                               @Qualifier("itStore") VectorStore itStore) {
        return ChatClient.builder(fakeChatModel, registry, null, null)
                .defaultAdvisors(QuestionAnswerAdvisor.builder(itStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(3)
                                .similarityThreshold(0.5)
                                .build())
                        .build())
                .build();
    }

    /** 设计院客户端:同一挂法架在 designStore 上;过滤器表达式由端点按请求参数经 context 注入 */
    @Bean
    public ChatClient designClient(FakeChatModel fakeChatModel, ObservationRegistry registry,
                                   @Qualifier("designStore") VectorStore designStore) {
        return ChatClient.builder(fakeChatModel, registry, null, null)
                .defaultAdvisors(QuestionAnswerAdvisor.builder(designStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(3)
                                .similarityThreshold(0.5)
                                .build())
                        .build())
                .build();
    }
}
```

启动灌库全文（固定 id 语料 + 开启动门；文档 id 全部固定是评估能对答案的前提，`new Document(text)` 会生成随机 UUID）：

```java
// test/test169/config/CorpusSeeder.java —— 启动灌库:六个语料库的固定语料在容器就绪后一次灌入,灌完开启动门。
// ApplicationRunner 时机:晚于全部 Handler Bean 挂上总线——灌库的 ADD 观测会被账本的启动门挡住(开门前不落),
// 账本里才只剩运行期事件;文档 id 全部固定(金标准集按 id 对答案,随机 id 会让评估对不上)。
// 为什么灌库放在 runner 而不是 Bean 构造期:构造期观测总线还没挂齐 Handler,那时发的观测谁也收不到——
// 这与 02 关坑②"启动期埋点早于 Handler Bean 初始化 = 回调 0 次"同源,runner 是"总线就绪后干活"的标准位。
package test.test169.config;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import test.test169.obs.RetrievalLedger;

/**
 * 六库灌入器:全应用唯一的语料入口——各场景对语料的全部假设(IT 五条/设计六条/判例五条两版/餐饮六条/
 * 出版两条/对照两条)都在这一个文件里,调参不改场景,改这里就够。
 */
@Component
public class CorpusSeeder implements ApplicationRunner {

    /** 七颗库各自注入:多个 VectorStore Bean 共存,@Qualifier 按名指认——靠类型自动装配会撞车 */
    private final VectorStore itStore;
    private final VectorStore designStore;
    private final VectorStore lawStoreV1;
    private final VectorStore lawStoreV2;
    private final VectorStore sopStore;
    private final VectorStore pubStore;
    private final VectorStore contrastStore;
    private final RetrievalLedger ledger;

    public CorpusSeeder(@Qualifier("itStore") VectorStore itStore,
                        @Qualifier("designStore") VectorStore designStore,
                        @Qualifier("lawStoreV1") VectorStore lawStoreV1,
                        @Qualifier("lawStoreV2") VectorStore lawStoreV2,
                        @Qualifier("sopStore") VectorStore sopStore,
                        @Qualifier("pubStore") VectorStore pubStore,
                        @Qualifier("contrastStore") VectorStore contrastStore,
                        RetrievalLedger ledger) {
        this.itStore = itStore;
        this.designStore = designStore;
        this.lawStoreV1 = lawStoreV1;
        this.lawStoreV2 = lawStoreV2;
        this.sopStore = sopStore;
        this.pubStore = pubStore;
        this.contrastStore = contrastStore;
        this.ledger = ledger;
    }

    /** 灌库主体:每条语料的措辞都是按嵌入桩词表校过的——查询与文档共享哪个词、差多少分,场景一至六的
     *  预期命中数全由这里的文本定死;改一个词,下游数字全变(这正是"检索质量可对账"的演示根基) */
    @Override
    public void run(ApplicationArguments args) {
        // IT 服务台语料:五条——词表词全在其中,词表外查询(食堂菜单)命中 0
        this.itStore.add(List.of(
                doc("it-001", "VPN 连不上排查：先重启客户端并切换热点，再检查证书有效期，仍不通提交网络组工单。"),
                doc("it-002", "VPN 证书过期更新：旧证书卸载后再装新证书，从门户下载新证书包并重连，证书有效期一年。"),
                doc("it-003", "打印机卡纸处理：打开前盖取出卡纸，合盖后长按进纸键复位。"),
                doc("it-004", "域密码重置：自助平台短信验证后重置，十分钟内生效。"),
                doc("it-005", "邮箱客户端配置：服务器地址与端口见门户公告，协议选 Exchange。")));
        // 设计院规范语料:六条,discipline 是标量元数据(集合值元数据会触发 SimpleVectorStore 过滤器抛
        // IllegalArgumentException——15 夹实证的标量比对限制,元数据一律用标量)
        this.designStore.add(List.of(
                docWith("spec-stru-001", "结构", "混凝土结构验收：强度等级按 28 天试块评定，裂缝宽度超限需专家评审。"),
                docWith("spec-stru-002", "结构", "钢结构焊接验收：一级焊缝要求 100% 超声检测，二级抽检 20%。"),
                docWith("spec-elec-001", "电气", "电气接地验收：接地电阻不大于 4 欧姆，配电箱回路标识齐全。"),
                docWith("spec-elec-002", "电气", "电缆敷设验收：桥架内电缆排列整齐，转弯半径不小于外径 10 倍。"),
                docWith("spec-hvac-001", "暖通", "风管安装验收：漏光检测每 10 米不超过一处漏光点。"),
                docWith("spec-hvac-002", "暖通", "空调水系统验收：冷冻水管道保温后做严密性试验，保压 24 小时。")));
        // 判例语料:同一批五条,v1/v2 两个库各灌一份——两库唯一差别是嵌入模型版本
        // (同一 List 两库共用:文档与 id 完全一致,分数差异才全部归因于嵌入版本,这正是漂移对照的控制变量)
        List<Document> cases = List.of(
                doc("case-001", "借款合同纠纷：约定利息超过法定上限的部分不受保护，法院按 LPR 四倍核算。"),
                doc("case-002", "劳动合同纠纷：未签书面合同满一个月，用人单位需支付二倍工资差额。"),
                doc("case-003", "商标侵权纠纷：近似标识用在同类商品上且易致混淆，构成侵权。"),
                doc("case-004", "房屋租赁纠纷：承租人擅自转租，出租人有权解除合同并要求赔偿。"),
                doc("case-005", "网络购物纠纷：虚假宣传构成欺诈，消费者可主张三倍赔偿。"));
        this.lawStoreV1.add(cases);
        this.lawStoreV2.add(cases);
        // 餐饮出品标准语料:六条,金标准集按固定 id 对答案
        this.sopStore.add(List.of(
                doc("sop-001", "炸鸡出锅标准：中心温度不低于 74 度，出锅后 30 分钟未售出即废弃。"),
                doc("sop-002", "奶茶封口标准：封口膜完整无褶皱，出杯前摇匀 8 下。"),
                doc("sop-003", "收银对账标准：每班次交接盘点现金，差异超过 10 元上报店长。"),
                doc("sop-004", "闭店流程标准：断水断电，锁冷库，监控回传后台确认。"),
                doc("sop-005", "食材验收标准：冷藏食材中心温度高于 8 度拒收并拍照留档。"),
                doc("sop-006", "卫生检查标准：操作台每 2 小时消毒一次，记录表当班签字。")));
        // 出版社选题语料:只有两条——"三审三校"问题的命中 0 -> 1 翻转(场景六)靠第三条热更新补进
        this.pubStore.add(List.of(
                doc("pub-001", "选题申报流程：填写选题表交编辑部初审，通过后报总编会。"),
                doc("pub-002", "书号申请流程：选题立项后由出版部向出版社申领书号。")));
        // 对照库语料:两条——一条温度相关(命中 1.0)、一条消防(命中 0.0),阈值全放时两条都回来
        // (那条 0.0 分的消防文档是场景三的演示关键:命中 != 相关,分数才是质量信号)
        this.contrastStore.add(List.of(
                doc("doc-a", "机房温度标准：冷通道 22 到 26 度，湿度 40% 到 60%。"),
                doc("doc-b", "机房消防标准：气体灭火系统每年检测一次。")));
        // 全部语料就位,开启动门:此后运行期的观测正常入账——门开着之前,账本把启动期行全部挡住。
        // 门放在 runner 末尾(而不是构造器/字段初始化)是刻意为之:语料灌完才算"系统就绪",
        // 门开早了启动期行漏进来,门开晚了头几个请求的观测丢失——就绪语义必须与业务对齐
        this.ledger.openGate();
    }

    /** 固定 id 文档:builder().id().text()——new Document(text) 会生成随机 UUID,评估对不上答案。
     *  随机 id 的另一层危害在观测:RETRIEVAL 质量行的 hitIds 每次冷启动都变,输出没法逐字对账 */
    private Document doc(String id, String text) {
        return Document.builder().id(id).text(text).build();
    }

    /** 带 discipline 标量元数据的文档:过滤器(§9.3 规格卡 filterExpression 行)按它筛。
     *  Map.of 一键一值已是标量;若放 List 当值,SimpleVectorStore 过滤器求值时直接抛
     *  IllegalArgumentException(15 夹实证)——"元数据一律标量"不是风格建议,是运行时红线 */
    private Document docWith(String id, String discipline, String text) {
        return Document.builder().id(id).text(text).metadata(Map.of("discipline", discipline)).build();
    }
}
```

**确定性嵌入桩全文（本 demo 的正文之一——检索的全部读数由它定死）**：

```java
// test/test169/stub/DeterministicEmbeddingModel.java —— 确定性嵌入桩:替身替我们固定"向量行为",检索命中与分数全可对账。
// 铁律 0 实证(spring-ai-model 2.0.0):EmbeddingModel 只有两个 abstract——call(EmbeddingRequest) 与
// embed(Document);embed(String)/embed(List)/dimensions() 全是 default(embed(String) 经 embed(List) 落到
// call),桩实现这两个 abstract 即拦住全部调用。SimpleVectorStore 灌库走 embed(Document)、查询向量化走
// embed(String)→call——两条路都落在同一个 embedText 上,同一版本内口径自洽。
//
// 两代"模型"的向量规则(演示 §9.12 事故③"换版分数整体漂移"用的正是这个版本开关):
//   v1(词级):词表词出现一次,在其专属维度计 1——共享词的问答对余弦高,词表外查询向量全零。
//   v2(字级):把全部文本拆成相邻字符对(bigram),摊到 128 个哈希桶——词级语义信号被字级摊平,
//             同样的问答对分数整体下移(实测 p50 0.8165 -> 0.3145),跨版本分数不可横比。
package test.test169.stub;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

public class DeterministicEmbeddingModel implements EmbeddingModel {

    /** v1 向量维度:38 个词表词各占一维(0-37),共 40 维 */
    public static final int DIM_V1 = 40;

    /** v2 向量维度:相邻字符对摊到 128 个哈希桶 */
    public static final int DIM_V2 = 128;

    /** v1 词表:词 -> 专属维度。覆盖本 demo 六个语料库的全部"语义词",词表外的查询向量全零(场景五的词表外 miss 靠它) */
    private static final Map<String, Integer> LEXICON = Map.ofEntries(
            Map.entry("vpn", 0), Map.entry("证书", 1), Map.entry("打印机", 2), Map.entry("卡纸", 3),
            Map.entry("密码", 4), Map.entry("邮箱", 5), Map.entry("借款", 6), Map.entry("合同", 7),
            Map.entry("利息", 8), Map.entry("劳动", 9), Map.entry("工资", 10), Map.entry("商标", 11),
            Map.entry("侵权", 12), Map.entry("租赁", 13), Map.entry("转租", 14), Map.entry("欺诈", 15),
            Map.entry("假货", 16), Map.entry("购物", 17), Map.entry("接地", 18), Map.entry("电阻", 19),
            Map.entry("电缆", 20), Map.entry("风管", 21), Map.entry("保温", 22), Map.entry("混凝土", 23),
            Map.entry("焊缝", 24), Map.entry("空调", 25), Map.entry("炸鸡", 26), Map.entry("奶茶", 27),
            Map.entry("收银", 28), Map.entry("闭店", 29), Map.entry("食材", 30), Map.entry("卫生", 31),
            Map.entry("温度", 32), Map.entry("菜单", 33), Map.entry("三审", 34), Map.entry("书号", 35),
            Map.entry("选题", 36), Map.entry("消防", 37));

    /** 版本号:1=词级向量,2=字级向量——两代"模型"的唯一差别 */
    private final int version;

    public DeterministicEmbeddingModel(int version) {
        this.version = version;
    }

    public int getVersion() {
        return this.version;
    }

    // 版本号会出现在端点响应里(两代库对账时的"刻度名牌")——除此之外它不进任何观测标签:
    // 嵌入模型版本若要进指标,按 §9.12 分流表是低基数标签(版本数有限),由指标侧自行决定

    /** 批量嵌入入口(SimpleVectorStore 查询向量化走 embed(String)→embed(List)→这里;铁律 0:唯一 abstract 之一) */
    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        // 逐条向量化,Embedding 的 index=该向量在请求里的下标——Embedding(vector,index) 双参构造 javap 实证
        List<String> instructions = request.getInstructions();
        List<Embedding> results = new ArrayList<>();
        for (int i = 0; i < instructions.size(); i++) {
            results.add(new Embedding(embedText(instructions.get(i)), i));
        }
        return new EmbeddingResponse(results);
    }

    /** 文档嵌入入口(SimpleVectorStore 灌库 doAdd 对每个 Document 调这里;铁律 0:唯一 abstract 之二)。
     *  两条 abstract 各接一端:embed(Document) 管"库里的向量",call(...) 管"查询的向量"——
     *  同一个 embedText 兜底,库内才自洽;真实系统里两端的模型版本一旦错开,就是 §9.13 事故③ */
    @Override
    public float[] embed(Document document) {
        // getEmbeddingContent 的 default 实现就是 getText()——与真实嵌入模型"嵌正文"口径一致
        return embedText(getEmbeddingContent(document));
    }

    /** 向量规则本体:按版本分派,全部整数运算——跨 JVM/跨冷启动逐位可复现 */
    private float[] embedText(String text) {
        // 统一小写后再匹配词表:嵌入对大小写不敏感,"VPN"与"vpn"必须落同一维度,否则查询与语料错位
        String normalized = text.toLowerCase(Locale.ROOT);
        if (this.version == 1) {
            return lexiconVector(normalized);
        }
        return bigramVector(normalized);
    }

    /** v1:词级向量——词表词每出现一次,专属维度 +1;词表外字符一概不计(全零向量由此而来) */
    private float[] lexiconVector(String text) {
        float[] vector = new float[DIM_V1];
        LEXICON.forEach((term, dim) -> {
            int count = 0;
            int from = 0;
            int at;
            while ((at = text.indexOf(term, from)) >= 0) {
                count++;
                from = at + term.length();
            }
            vector[dim] = count;
        });
        return vector;
    }

    /** v2:字级向量——相邻字符对(floorMod 防负数)摊到 128 个桶,词级对齐被摊平,分数整体下移 */
    private float[] bigramVector(String text) {
        List<Integer> codePoints = text.codePoints().boxed().toList();
        float[] vector = new float[DIM_V2];
        for (int i = 0; i + 1 < codePoints.size(); i++) {
            int bucket = Math.floorMod(codePoints.get(i) * 31 + codePoints.get(i + 1), DIM_V2);
            vector[bucket] += 1;
        }
        return vector;
    }
}
```

聊天桩全文（同步链路唯一 ChatModel；观测包裹与真模型同构，LLM 行才与 RETRIEVAL 行同进一条账本）：

```java
// test/test169/stub/FakeChatModel.java —— 同步剧本桩:替身替我们固定"模型行为",桩外全是真的。
// 铁律 0 实证(spring-ai-model 2.0.0):ChatModel 唯一 abstract = call(Prompt),桩只覆写它即拦全部同步调用;
// getOptions() 必须覆写返回 DefaultToolCallingChatOptions——返回普通 ChatOptions 时 per-call 选项与工具池
// 会被静默丢弃(13 夹批次沉淀的双静默坑)。本篇六场景零工具、全同步,stream(Prompt) 不覆写即够用
// (default 抛 UnsupportedOperationException,只有流式场景才必须覆写——08 关沉淀)。
// 观测包裹与真模型同构:CHAT_MODEL_OPERATION.observation(...).observe(...)——LLM 观测(gen_ai.client.operation)
// 才会与 RETRIEVAL/ADVISOR 观测同进一条事件流,"检索事件夹在 LLM 与 CHAT_CLIENT 之间"才可被账本对账。
package test.test169.stub;

import java.util.List;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;

public class FakeChatModel implements ChatModel {

    /** 桩固定答复:六场景共用一句——"模型说了什么"不是本篇主角,检索行为才是 */
    static final String ANSWER = "【桩答复】已结合检索到的资料作答。";

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,与向量库观测同流 */
    private final ObservationRegistry registry;

    public FakeChatModel(ObservationRegistry registry) {
        // registry 必须注入而非 NOOP:本篇的账本要靠"RETRIEVAL 与 LLM 同流"才能对出落账序——
        // 桩的观测若发进空总线,LLM 行消失,"检索夹在哪"就无从谈起
        this.registry = registry;
    }

    /** 同步路径(唯一 abstract):观测上下文 -> observe 内同步回填响应——观测 stop 在 call 返回前完成,
     *  落账序因此确定(RETRIEVAL 先于 LLM 先于 ADVISOR 先于 CHAT_CLIENT),跨冷启动逐字可对账 */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
                .observe(() -> obsContext.setResponse(new ChatResponse(
                        List.of(new Generation(new AssistantMessage(ANSWER))),
                        ChatResponseMetadata.builder().build())));
        return obsContext.getResponse();
    }

    /** 可装工具的选项基座:不覆写时 per-call 选项与工具池被静默丢弃(双静默坑),纪律照守 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }
}
```

检索观测账本全文（认领四类观测上下文 + 检索质量账 + 命中 0 两态计数；§9.4 两个 Handler 的 testNN 形态合一）：

```java
// test/test169/obs/RetrievalLedger.java —— 检索观测账本:认领四类观测上下文,把"检索了吗/命中多少/夹在哪"记成行。
// 认领面:Advisor 观测(链上每颗 advisor 一行)+ 向量库观测(QUERY/ADD 一行一行)+ 聊天模型观测(LLM 一行)
// + 聊天客户端观测(CHAT_CLIENT 一行)——HTTP 服务器观测等其他上下文一概不认(03 关认领纪律)。
// 落账时机只选终止面(onStop):同步链路 stop 全在请求线程顺序完成,落账序=确定,跨冷启动逐字可对账。
// 指标纪律(§9.11 分流表):账本行只留低基数聚合值(topK/阈值/命中数/docId/分数),命中正文一概不进任何出口。
package test.test169.obs;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.vectorstore.filter.converter.PrintFilterExpressionConverter;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class RetrievalLedger implements ObservationHandler<Observation.Context> {

    /** 一行账:phase 是四类观测的阶段名,name 取"最有排障价值的名字"(ADVISOR 行取 advisor 名,其余取观测名) */
    public record EventRow(long seq, String phase, String name, String detail) {
    }

    /** 一行检索质量账:query=查询原文(账本行的查询侧锚点)/hits=命中数/hitIds=命中文档 id(高基数只进事件流,
     *  不进指标)/scores=逐文档分数(4 位小数;词表外查询向量全零时 SimpleVectorStore 给 NaN,如实记 NaN) */
    public record QualityRow(String query, int topK, String threshold, String filter,
                             int hits, List<String> hitIds, List<String> scores) {
    }

    /** 账本本体:并发队列——Handler 回调虽在请求线程,容器仍可能并发收尾,并发安全不靠自觉
     *  (ConcurrentLinkedDeque:观测回调来自哪个线程不由我们挑,容器结构先保证安全) */
    private final Deque<EventRow> rows = new ConcurrentLinkedDeque<>();

    /** 检索质量账(只记 QUERY):chat/drift/eval 端点按"调用前的行数"切出自家这次检索的质量行。
     *  为什么单独一份账:事件行给"过程"(哪次检索),质量行给"结果"(命中几个、分多少)——
     *  混在一份里,排障的和看板的互相碍事;§9.12 分流表的"每类消费面一个去处"就是这意思 */
    private final List<QualityRow> qualityRows = new ArrayList<>();

    /** 全局行号:跨请求单调递增 */
    private final AtomicLong seq = new AtomicLong();

    /** 启动门:语料灌库(ApplicationRunner)产生的 ADD 观测发生在 Handler 已挂好之后——开门前的行一律不落,
     *  账本里才只剩"运行期"事件;开门动作由灌库收尾触发 */
    private volatile boolean open = false;

    /** 命中 0 计数:低基数两态(has_hit=true/false)——命中 0 占比的分子分母都从这里来。
     *  为什么在 Handler 里数而不是事后扫账本:水位线(§9.5 <10% 告警)要的是"从开机起的全量累计",
     *  账本会被 /events 清走,计数器不清——观测生命周期与业务统计的生命周期本就不同 */
    private final AtomicLong queryTotal = new AtomicLong();
    private final AtomicLong hitZero = new AtomicLong();

    @Autowired
    private MeterRegistry meterRegistry;

    /** 认领面:判型 instanceof(01 关纪律,判名会在 start 前踩到 null)——四类各归各的 phase */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof AdvisorObservationContext
                || context instanceof VectorStoreObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ChatClientObservationContext;
    }

    /** 有意不落账:start 行会让"检索发生在哪"变含糊——本账本只看终止面(内层先停的落账序即发生序) */
    @Override
    public void onStart(Observation.Context context) {
    }

    @Override
    public void onStop(Observation.Context context) {
        if (!this.open) {
            return;                                        // 启动门:灌库期的 ADD 观测不入账
        }
        record(rowOf(context));
    }

    /** 四类上下文分流成行:每一类的"行名 + detail"都取排障时真正要看的字段(§9.4 规格卡的方法在这里兑现)。
     *  分支次序即认领优先级:向量库最具体放最前,CHAT_CLIENT 兜底——判型 instanceof 的次序就是语义的次序 */
    private EventRow rowOf(Observation.Context context) {
        if (context instanceof VectorStoreObservationContext vs) {
            return vectorStoreRow(vs);
        }
        if (context instanceof AdvisorObservationContext advisor) {
            return new EventRow(this.seq.incrementAndGet(), "ADVISOR", advisor.getAdvisorName(),
                    "order=" + advisor.getOrder());
        }
        if (context instanceof ChatModelObservationContext model) {
            return new EventRow(this.seq.incrementAndGet(), "LLM", context.getName(),
                    "provider=fake streaming=" + model.isStreaming());
        }
        return new EventRow(this.seq.incrementAndGet(), "CHAT_CLIENT", context.getName(),
                "responsePresent=" + (context instanceof ChatClientObservationContext client
                        ? client.getResponse() != null : Boolean.FALSE));
    }

    /** 向量库行:query 带 topK/阈值/过滤器/命中数并把质量行记进 qualityRows;add 是"查询=无 命中=无"——
     *  getQueryRequest/getQueryResponse 为 null 不是异常,是 §9.4 说的真实状态机。
     *  铁律 0:Operation 枚举 value 是小写——QUERY.value()="query"、ADD.value()="add"(sources 实证),比较串必须小写 */
    private EventRow vectorStoreRow(VectorStoreObservationContext context) {
        String operation = context.getOperationName();
        if (!"query".equals(operation)) {
            return new EventRow(this.seq.incrementAndGet(), "RETRIEVAL", context.getName(),
                    "operation=" + operation + " 查询=无 命中=无");
        }
        var request = context.getQueryRequest();
        var response = context.getQueryResponse();
        // null 容忍照旧(§9.4 真实状态机):QUERY 完成前/出错时 response 为 null——命中算 0,错误另记在 detail
        int hits = response != null ? response.size() : 0;
        // 低基数指标出口:has_hit 两态计数——命中 0 占比的分子分母(§9.5 水位表第一/三行的原料)
        this.queryTotal.incrementAndGet();
        if (hits == 0) {
            this.hitZero.incrementAndGet();
        }
        // 双出口之一(指标):has_hit 是布尔——低基数四问的"值域闭合"正面案例,放 docId 就红线(§9.12 维度一)
        this.meterRegistry.counter("agent.retrieval.queries", "has_hit", hits > 0 ? "true" : "false").increment();
        String filter = request != null && request.getFilterExpression() != null
                ? new PrintFilterExpressionConverter().convertExpression(request.getFilterExpression())
                : null;
        // 双出口之二(质量账):分数留 4 位小数——§9.10.2 的 p50/p95 聚合就从这里拿原始材料;
        // getScore() 可能返回 null(具体实现自定),format 对 null 会打 "null",本 demo 的 SimpleVectorStore 恒非 null
        List<String> scores = response == null ? List.of() : response.stream()
                .map(doc -> String.format(Locale.ROOT, "%.4f", doc.getScore()))
                .toList();
        // docId/逐文档分数进质量行:高基数但"有限"——§9.12 分流表判它去事件流/trace,不是指标
        List<String> ids = response == null ? List.of() : response.stream()
                .map(doc -> doc.getId())
                .toList();
        this.qualityRows.add(new QualityRow(request != null ? request.getQuery() : "?",
                request != null ? request.getTopK() : -1,
                request != null ? String.valueOf(request.getSimilarityThreshold()) : "?",
                filter, hits, ids, scores));
        String detail = "operation=" + operation + " topK=" + (request != null ? request.getTopK() : "?")
                + " 阈值=" + (request != null ? request.getSimilarityThreshold() : "?")
                + " 命中=" + hits
                + (filter != null ? " 过滤器=" + filter : "")
                // 错误面如实入账:检索抛异常(如全零向量余弦无定义)时 [start,error,stop] 的 error 行仍会走到 onStop——
                // detail 带上异常简名,事件流里"崩掉的检索"与"干净的命中 0"一眼可分(01 关生命周期纪律的检索版)
                + (context.getError() != null ? " 错误=" + context.getError().getClass().getSimpleName() : "");
        return new EventRow(this.seq.incrementAndGet(), "RETRIEVAL", context.getName(), detail);
    }

    /** 落账:账本追加一行(线程安全队列)——单一出口,将来接 SSE/远端采集只改这里(03 关 collector 纪律) */
    private void record(EventRow row) {
        this.rows.addLast(row);
    }

    /** 开启动门:灌库收尾后调用——此后所有观测正常入账 */
    public void openGate() {
        this.open = true;
    }

    /** 当前全局行号(下一位):控制器在请求开头取它当"这一单"的区间起点 */
    public long currentSeq() {
        return this.seq.get();
    }

    /** 质量行区间起点:与 currentSeq 同理,chat 端点按它切出自家这次的检索质量行 */
    public int qualityMark() {
        return this.qualityRows.size();
    }

    /** 区间取行:mark 之后追加的质量行(不清账)——一次 chat 只产生一条 QUERY 质量行 */
    public List<QualityRow> qualitySince(int mark) {
        return this.qualityRows.subList(mark, this.qualityRows.size());
    }

    /** /events 出口:整本快照并清空——落账序即终止面顺序,同步链路下跨冷启动逐字一致 */
    public List<EventRow> drain() {
        List<EventRow> snapshot = new ArrayList<>(this.rows);
        this.rows.clear();
        return snapshot;
    }

    /** /quality 出口:检索质量账全量 + 命中 0 占比(指标只留聚合值——§9.11 分流表第一行的兑现)。
     *  rows 字段是排障视图(逐查询的分数明细),hit0Ratio 才是看板水位——两类消费面一份账,读法分开 */
    public List<QualityRow> qualitySnapshot() {
        return List.copyOf(this.qualityRows);
    }

    public long queryTotal() {
        return this.queryTotal.get();
    }

    public long hitZero() {
        return this.hitZero.get();
    }
}
```

对照实验台的抓取 Handler 全文（只挂对照库的裸 Registry，主总线不受影响）：

```java
// test/test169/obs/ContrastCapture.java —— 对照实验的抓取 Handler:把"默认 Convention 往高基数键里放了什么"如实记下。
// 只挂在对照实验台的裸 Registry 上(config 装配),主总线不受它影响——抓到的内容进 /guardrails/contrast 响应,
// 机器证明"查询原文进了高基数键 db.vector.query.content"(§9.4 生产慎用纪律的另一半证据)。
package test.test169.obs;

import java.util.ArrayList;
import java.util.List;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.stereotype.Component;

@Component
public class ContrastCapture implements ObservationHandler<VectorStoreObservationContext> {

    /** 抓取结果:高基数键值对列表(key=value 字符串),每次对照实验覆盖——键序由 Convention 写入序决定,demo 单请求可复现 */
    private final List<String> captured = new ArrayList<>();

    /** 查询原文键的取值(db.vector.query.content):默认 Convention 把查询文本整段放这里——内容泄露面的入口 */
    private volatile String queryContent = null;

    @Override
    public boolean supportsContext(Observation.Context context) {
        // 判型不判名(01 关纪律):实验台上只会有向量库观测,判型是足够的认领面
        return context instanceof VectorStoreObservationContext;
    }

    @Override
    public void onStop(VectorStoreObservationContext context) {
        // 终止面读高基数键:Convention 在 start 段写入的键值此时已就位,原样抄录不加工。
        // 只抄键值、不抄正文(getQueryResponse 里的文档文本)——抓取 Handler 自己也守分流纪律,
        // 否则"证明别人泄露"的工具自己先泄露,实验台就成了反例
        List<String> snapshot = new ArrayList<>();
        for (KeyValue kv : context.getHighCardinalityKeyValues()) {
            snapshot.add(kv.getKey() + "=" + kv.getValue());
        }
        this.captured.clear();
        this.captured.addAll(snapshot);
        KeyValue content = context.getHighCardinalityKeyValue("db.vector.query.content");
        this.queryContent = content != null ? content.getValue() : null;
    }

    /** 对照端点取走抓取结果(快照拷贝,防并发改写)——拷贝时机在 curl 响应构造前,
     *  单请求串行下不会撞;拷贝而非直接引用,防下一次次覆盖时响应里内容被换 */
    public List<String> snapshot() {
        return List.copyOf(this.captured);
    }

    public String queryContent() {
        // 单独暴露查询原文键:它是场景三的"泄露面"主角——键值成对出现,读者一眼看到自己的话进了观测
        return this.queryContent;
    }
}
```

六场景控制器全文（端点全部对着跑：三问/漂移/对照/过滤/评估/热更新 + 账本与质量出口）：

```java
// test/test169/controller/RetrievalOpsController.java —— 检索观测六场景端点:三问黄金路径/漂移指纹/属性分流对照/离线评估/热更新/设计过滤。
// WebFlux 纪律:RAG 检索与评估是同步计算,一律 Mono.fromCallable + subscribeOn(boundedElastic)——链原样返回,
// 不在 EventLoop 上 block(15 夹沉淀 ④);/events 与 /quality 是纯内存读,直接返回。
package test.test169.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test169.obs.ContrastCapture;
import test.test169.obs.RetrievalLedger;
import test.test169.obs.RetrievalLedger.EventRow;
import test.test169.obs.RetrievalLedger.QualityRow;

@RestController
@RequestMapping("/test169")
public class RetrievalOpsController {

    // 两支 ChatClient 各架在各的库上:itClient 服务场景一,designClient 服务场景四——
    // 客户端本身零检索知识(RAG 全在 Advisor 里),端点只管把查询送进去
    /** IT 服务台客户端:QuestionAnswerAdvisor(topK=3、阈值=0.5)挂默认配置 */
    @Autowired
    @Qualifier("itClient")
    private ChatClient itClient;

    /** 设计院客户端:同一挂法,过滤器按请求参数注入 */
    @Autowired
    @Qualifier("designClient")
    private ChatClient designClient;

    /** 判例库两代版本:漂移对照(场景二) */
    @Autowired
    @Qualifier("lawStoreV1")
    private VectorStore lawStoreV1;

    @Autowired
    @Qualifier("lawStoreV2")
    private VectorStore lawStoreV2;

    /** 餐饮出品标准库:离线金标准集评估(场景五) */
    @Autowired
    @Qualifier("sopStore")
    private VectorStore sopStore;

    /** 出版社选题库:热更新语料的 ADD 观测(场景六) */
    @Autowired
    @Qualifier("pubStore")
    private VectorStore pubStore;

    /** 对照库+抓取 Handler:属性分流对照实验(场景三) */
    @Autowired
    @Qualifier("contrastStore")
    private VectorStore contrastStore;

    /** 抓取 Handler:对照实验台的高基数键读取口(它的正文纪律与主账本一致——只抄键值,不抄命中正文) */
    @Autowired
    private ContrastCapture capture;

    /** 检索观测账本:/events 与 /quality 的出口,也是 chat 端点切质量区间的坐标源 */
    @Autowired
    private RetrievalLedger ledger;

    // ---------- 场景一:IT 服务台——检索三问 + 命中 0 占比 ----------
    // 行业现场:企业知识库上线后的第一类客诉是"答非所问"——没有检索观测时,责任判给模型还是判给
    // 语料全靠吵;本场景把 §9.1 的三问变成响应体里的字段,归因一句话说清。

    /** IT 问答:一次响应里同时给出"答案/命中数/归因判读"——三问的机器版 */
    public record ItChatView(String answer, int hits, String topScore, String topK, String threshold,
                             String attribution) {
    }
    // 字段设计:answer 是业务面,hits/topScore/topK/threshold 全是观测面——两类信息一份响应,
    // 读者第一眼就能对照"业务结论"与"观测证据"(§9.1 三问的回答载体)

    @GetMapping("/it/chat")
    public Mono<ItChatView> itChat(@RequestParam String q) {
        return Mono.fromCallable(() -> {
            // 区间坐标先取后用:marker 之前的行是别人的,之后的才是这一单的——多场景共用账本时靠它切账
            int mark = this.ledger.qualityMark();
            String answer = this.itClient.prompt().user(q).call().content();
            // 本次调用的检索质量行:同步链路下 call 返回时 QUERY 观测已 stop 并入账
            // (Answer 是桩固定的,本篇看点全在检索侧——qualitySince 里那一条 QUERY 行才是主角)
            QualityRow row = this.ledger.qualitySince(mark).isEmpty()
                    ? null : this.ledger.qualitySince(mark).get(0);
            return new ItChatView(answer,
                    row != null ? row.hits() : -1,
                    row != null && !row.scores().isEmpty() ? row.scores().get(0) : "-",
                    row != null ? String.valueOf(row.topK()) : "-",
                    row != null ? row.threshold() : "-",
                    row == null || row.hits() == 0
                            ? "检索问题·入口层（命中=0，先查阈值/topK/语料覆盖）"
                            : "检索有命中——先比对命中内容是否相关，再判生成层");
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------- 场景二:判例检索——换版漂移指纹 ----------
    // 行业现场:律所判例库升级嵌入模型(或供应商静默改版同款)后,阈值 0.5 成批误杀、命中 0 缓慢爬升,
    // 期间没有任何 error span——§9.13 事故③的完整剧场,本场景把它变成一次 curl 能复现的指纹。

    public record DriftItem(String question, String v1Top1, String v1TopId, String v2Top1, String v2TopId) {
    }

    public record DriftView(List<DriftItem> items, String v1P50, String v2P50, int v1Hit0, int v2Hit0,
                            boolean scoreDropped, boolean hit0Rose, boolean alert) {
    }

    /** 漂移对照:同一批判例问题分别打两个库,排障口径取数(阈值全放,先把分数拿到手),0.5 命中判定在代码里做——
     *  同一把尺先看数再判档;v1/v2 的 top1 分数、p50 与命中 0 计数当场对账。
     *  alert 字段是"指纹组合"的裁决:分数下移与命中 0 上升单独看都有歧义,两者同时成立才告警 */
    @GetMapping("/law/drift")
    public Mono<DriftView> lawDrift() {
        return Mono.fromCallable(() -> {
            List<String> questions = List.of(
                    "借款利息约定过高法院怎么判",
                    "没签劳动合同能要双倍工资吗",
                    "别人仿冒我的商标涉嫌侵权吗",
                    "租客偷偷转租房子怎么处理",
                    "网络购物遇到假货欺诈怎么索赔");
            List<DriftItem> items = new ArrayList<>();
            // 两代分数分开收集:p50 在代码里聚合(观测只管"检索发生了没有多大",分布聚合是评估侧的活)
            List<Double> v1Scores = new ArrayList<>();
            List<Double> v2Scores = new ArrayList<>();
            int v1Hit0 = 0;
            int v2Hit0 = 0;
            for (String q : questions) {
                Document d1 = top1Any(this.lawStoreV1, q);
                Document d2 = top1Any(this.lawStoreV2, q);
                double s1 = d1 != null && d1.getScore() != null ? d1.getScore() : 0.0;
                double s2 = d2 != null && d2.getScore() != null ? d2.getScore() : 0.0;
                // 命中判定:0.5 这把尺在这里用——阈值全放的检索只负责把分数拿出来
                if (s1 < 0.5) v1Hit0++;
                if (s2 < 0.5) v2Hit0++;
                v1Scores.add(s1);
                v2Scores.add(s2);
                items.add(new DriftItem(q, fmt(s1), d1 != null ? d1.getId() : "-", fmt(s2), d2 != null ? d2.getId() : "-"));
            }
            // p50:五个数取排序后第 3 位(下标 2)——固定样本、固定口径,跨冷启动可复现
            String v1P50 = fmt(percentile(v1Scores, 2));
            String v2P50 = fmt(percentile(v2Scores, 2));
            // 漂移指纹:分数整体下移 + 命中 0 上升——§9.12 事故③的看板组合
            boolean scoreDropped = Double.parseDouble(v2P50) < Double.parseDouble(v1P50) * 0.6;
            boolean hit0Rose = v2Hit0 > v1Hit0;
            return new DriftView(items, v1P50, v2P50, v1Hit0, v2Hit0, scoreDropped, hit0Rose, scoreDropped && hit0Rose);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------- 场景三:属性分流对照——自建只取聚合值 vs 内置 Handler 正文进日志 ----------
    // 行业现场:药企医学文献库不允许正文出现在任何观测出口(合规红线),而内置 Handler 的习惯性挂法
    // 恰恰会整段打正文进日志——本场景把"生产慎用"从一句告诫变成一次可以亲眼看的对照实验。

    public record ContrastView(String query, int hits, List<String> hitIds, List<String> scores,
                               List<String> highCardinalityKeys, String queryContentValue, String note) {
    }

    @GetMapping("/guardrails/contrast")
    public Mono<ContrastView> guardrailsContrast() {
        // 这个端点只碰对照库:主账本与指标计数全程不动——隔离本身是实验结论的一半
        return Mono.fromCallable(() -> {
            // 对照库搜索:阈值全放(topK=2),温度文档命中 1.0、消防文档命中 0.0——两条都回来
            List<Document> hits = this.contrastStore.similaritySearch(SearchRequest.builder()
                    .query("机房温度多少合适")
                    .topK(2)
                    .similarityThresholdAll()
                    .build());
            // 内置 VectorStoreQueryResponseObservationHandler 已把两条正文整段打进 INFO 日志(见控制台);
            // 抓取 Handler 记下默认 Convention 放进高基数键的全部键值——查询原文就在 db.vector.query.content
            List<String> ids = hits.stream().map(Document::getId).toList();
            // 分数原样带出(4 位小数):0.0 分的消防文档也在命中里——"命中 != 相关"的机器证据
            List<String> scores = hits.stream()
                    .map(d -> fmt(d.getScore() != null ? d.getScore() : Double.NaN))
                    .toList();
            return new ContrastView("机房温度多少合适", hits.size(), ids, scores,
                    this.capture.snapshot(), this.capture.queryContent(),
                    "内置 Handler 已把命中正文整段打进 INFO 日志（见控制台 Vector Store Query Response 行）——"
                            + "正文出请求边界；自建账本只留聚合值，对照 /events 的 RETRIEVAL 行（无正文）");
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------- 场景四:设计院规范库——标量元数据过滤器 ----------
    // 行业现场:图集库按专业分卷,跨专业的命中是噪音(结构专业的问题不该被电气文档"接住");
    // 过滤是范围语义,不是质量语义——过滤器表达式必须进观测,命中 0 才分得清"被过滤"还是"语料缺口"。

    public record DesignChatView(String answer, String filterParam, String filterObserved,
                                 int hits, List<String> hitIds) {
    }

    @GetMapping("/design/chat")
    public Mono<DesignChatView> designChat(@RequestParam String q,
                                           @RequestParam(required = false) String discipline) {
        // discipline 可选:不传 = 无过滤的全库检索,传 = 按专业卷检索——两种形态的观测差异见 RETRIEVAL 行的过滤器段
        return Mono.fromCallable(() -> {
            int mark = this.ledger.qualityMark();
            // 过滤器经 context 注入(§9.3 规格卡:QuestionAnswerAdvisor 读 qa_filter_expression 键)
            ChatClient.ChatClientRequestSpec spec = this.designClient.prompt().user(q);
            if (discipline != null && !discipline.isBlank()) {
                spec = spec.advisors(a -> a.param(QuestionAnswerAdvisor.FILTER_EXPRESSION,
                        "discipline == '" + discipline + "'"));
            }
            String answer = spec.call().content();
            QualityRow row = this.ledger.qualitySince(mark).isEmpty()
                    ? null : this.ledger.qualitySince(mark).get(0);
            return new DesignChatView(answer,
                    discipline != null ? discipline : "-",
                    row != null && row.filter() != null ? row.filter() : "-",
                    row != null ? row.hits() : -1,
                    row != null ? row.hitIds() : List.of());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------- 场景五:餐饮出品标准库——离线金标准集 HitRate@3 / MRR ----------
    // 行业现场:连锁 SOP 问答上线前要回答"检索准不准"——在线代理指标答不了"好不坏",
    // 离线金标准集才是裁决口(§9.11.1);本场景用 6 题金标准把 HitRate@3 与 MRR 一次算清。

    public record EvalItem(String question, String gold, int hits, int firstHitRank, String reciprocalRank,
                           String error) {
    }

    public record EvalView(String hitRateAt3, String mrr, List<EvalItem> items) {
    }

    /** 金标准集:问题 -> 应命中的文档 id(6 题,5 题词表内、1 题词表外——"打烊落锁"问的是闭店流程) */
    private static final List<Map.Entry<String, String>> GOLD_SET = List.of(
            Map.entry("炸鸡炸到什么程度可以出锅", "sop-001"),
            Map.entry("食材到货怎么验收", "sop-005"),
            Map.entry("闭店要注意什么", "sop-004"),
            Map.entry("收银差账怎么办", "sop-003"),
            Map.entry("奶茶怎么做才合格", "sop-002"),
            Map.entry("打烊后卷帘门要落锁吗", "sop-004"));

    @GetMapping("/eval/run")
    public Mono<EvalView> evalRun() {
        return Mono.fromCallable(() -> {
            List<EvalItem> items = new ArrayList<>();
            // 两个聚合数与 §9.11.1 的公式一一对应:hitAt3 数"进没进前 3",rrSum 攒"第一名次的倒数"
            int hitAt3 = 0;
            double rrSum = 0;
            for (Map.Entry<String, String> gold : GOLD_SET) {
                // 检索形态与线上同款:topK=3、阈值=0.5——离线评估用的就是这条链
                List<Document> docs;
                String error = "-";
                try {
                    docs = this.sopStore.similaritySearch(SearchRequest.builder()
                            .query(gold.getKey())
                            .topK(3)
                            .similarityThreshold(0.5)
                            .build());
                }
                catch (IllegalArgumentException crash) {
                    // 实测边缘:词表外查询向量全零,SimpleVectorStore 的 EmbeddingMath 对零范数直接抛
                    // IllegalArgumentException("Vectors cannot have zero norm")——评估把崩溃接住记 miss,
                    // 这正是金标准集存在的意义:第一跑就抓出"词表外表达会让线上请求 500"的真 bug
                    docs = List.of();
                    error = crash.getClass().getSimpleName() + ": " + crash.getMessage();
                }
                int rank = 0;
                for (int i = 0; i < docs.size(); i++) {
                    if (docs.get(i).getId().equals(gold.getValue())) {
                        rank = i + 1;
                        break;
                    }
                }
                if (rank >= 1 && rank <= 3) {
                    hitAt3++;
                }
                double rr = rank >= 1 ? 1.0 / rank : 0.0;
                rrSum += rr;
                items.add(new EvalItem(gold.getKey(), gold.getValue(), docs.size(), rank, fmt(rr), error));
            }
            int total = GOLD_SET.size();
            // 出口与 §9.11.1 的公式同构:HitRate@3 = 命中题数 / 总题数,MRR = 倒数排名均值——
            // demo 的 5/6 = 0.8333 两个指标恰好同值,纯属样本巧合,口径并不相同
            return new EvalView(fmt((double) hitAt3 / total), fmt(rrSum / total), items);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------- 场景六:出版社选题库——ADD/QUERY 状态机与热更新 ----------
    // 行业现场:语料热更新后用户问"新流程"仍答不上——没人分得清"灌库失败"还是"检索没重启";
    // ADD 与 QUERY 是两种观测形态(getQueryRequest/getQueryResponse 均可 null),账本一行行分得清。

    public record HotAddView(int beforeHits, String addedId, int afterHits) {
    }
    // 三个字段就是一幕剧:0(灌前没检索到)-> "hot-001"(这单灌了它)-> 1(灌后立刻检索到)——
    // 响应体即叙事,读数顺序即时间线

    @GetMapping("/pub/hotadd")
    public Mono<HotAddView> pubHotAdd() {
        // 一次 curl 走完"查(0) -> 灌 -> 查(1)"三步:翻转前后各一次 QUERY、中间一次 ADD,
        // 账本里三行连排——命中 0 -> 1 的归因从此有据(ADD 成功 + QUERY 命中),不再靠重启猜
        return Mono.fromCallable(() -> {
            SearchRequest request = SearchRequest.builder()
                    .query("三审三校是怎么安排的")
                    .topK(3)
                    .similarityThreshold(0.5)
                    .build();
            int before = this.pubStore.similaritySearch(request).size();
            // 热更新语料:ADD 观测的真实形态(getQueryRequest/getQueryResponse 均为 null)由此入账
            this.pubStore.add(List.of(Document.builder().id("hot-001")
                    .text("三审三校流程：初审编辑、复审室主任、终审总编，三校后付印。").build()));
            int after = this.pubStore.similaritySearch(request).size();
            return new HotAddView(before, "hot-001", after);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------- 账本与质量出口 ----------
    // 出口设计:/events 是"过程账"(哪次检索、夹在哪,排障读),/quality 是"结果账"(分多少、命中 0 占比,
    // 看板读)——一份观测两种读法,消费面分开,§9.12 分流表的"每类数据一个去处"在这里收口。

    /** /events:账本整本快照并清空——落账序即终止面顺序。
     *  清空语义:排障读完即弃,账本不无限涨;/quality 的质量账不清,水位与分数分布要全量 */
    @GetMapping("/events")
    public List<EventRow> events() {
        return this.ledger.drain();
    }

    public record QualityView(long queryTotal, long hitZero, String hit0Ratio, List<QualityRow> rows) {
    }
    // hit0Ratio 的判读线在 §9.5 水位表:命中 0 占比 >10% 即告警——demo 的 22 次检索里 4 次 0(18.18%)
    // 恰好演示了"超线"形态:真系统把它画进看板,趋势比单点更重要

    /** /quality:检索质量账全量 + 命中 0 占比(水位表第一/三行的原料,指标只留聚合值) */
    @GetMapping("/quality")
    public QualityView quality() {
        long total = this.ledger.queryTotal();
        long zero = this.ledger.hitZero();
        // 占比在出口算而不是每次 QUERY 时算:口径集中一处,水位线(§9.5 第三行 <10%)在消费侧比对
        String ratio = total == 0 ? "0/0"
                : zero + "/" + total + " = " + fmt((double) zero / total);
        return new QualityView(total, zero, ratio, this.ledger.qualitySnapshot());
    }

    // ---------- 公共小件 ----------

    /** 一次检索的 top1(排障口径):阈值全放 similarityThresholdAll(),0.5 判定交给调用方——
     *  先把分数拿到手再判档,漂移对照才有"分数本身"可看(§9.10.2 相似度分数分布);
     *  若用阈值 0.5 检索,v2 那批 0.18~0.46 的分数会整个被挡掉,你连"漂移了"都看不见。
     *  同理 topK 收 1:对照只要第一名次的分数,名次再深属于 MRR 的事(§9.11.1),别混口径 */
    private Document top1Any(VectorStore store, String question) {
        List<Document> docs = store.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(1)
                .similarityThresholdAll()
                .build());
        return docs.isEmpty() ? null : docs.get(0);
    }

    /** 固定口径的 p50:升序排序后取给定下标(0-based)——样本固定为 5,取中位即下标 2;
     *  真系统样本多时换 p95/直方图,但"口径写死、可复现"的纪律不变(§9.10.2 分数分布的聚合口径) */
    private double percentile(List<Double> values, int index) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compare);
        return sorted.get(index);
    }

    /** 分数统一 4 位小数:JSON 里只出现可复现的字符串,跨冷启动逐字一致;
     *  为什么转字符串再出 JSON:double 直接序列化会带全精度尾数(0.70710678...),既难读又没必要——
     *  教学与看板都只关心前 4 位,精度取舍在出口一次做完 */
    private String fmt(double v) {
        return String.format(Locale.ROOT, "%.4f", v);
    }
}
```

#### 场景一：IT 服务台知识库——三问归因 + 命中 0 占比（水位表的机器版）

- **业务现场**：企业 IT 知识库上线，服务台收到投诉"机器人答非所问"。
- **痛点**：没有检索观测时，"模型笨还是知识库没有"全靠吵；命中 0 占比爬升无前兆。
- **落点**：§9.1 三问 → 响应体字段；§9.5 水位表第三行（命中 0 占比）→ `has_hit` 两态计数器。
- **设计要点**：`/it/chat` 一次返回"答案 + 命中数 + 归因判读"；问一次库内问题（VPN）与一次库外问题（食堂菜单），命中率与命中 0 占比当场读出。

先看一次库内问答的观测落账时序——start 侧自外向内展开，**落账序却是内层先停**（RETRIEVAL 最先入账，CHAT_CLIENT 永远压轴）：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户(curl)
    participant CC as ChatClient 观测
    participant QA as QuestionAnswerAdvisor 观测
    participant VS as 向量库观测(RETRIEVAL)
    participant M as 模型观测(LLM)
    participant L as 检索账本

    U->>CC: GET /it/chat?q=VPN 连不上怎么办
    CC->>QA: 进入 Advisor 链（start）
    QA->>VS: similaritySearch(topK=3 阈值=0.5)
    VS-->>QA: 命中 1 条（it-001，0.7071）
    VS->>L: RETRIEVAL 行最先落账
    QA->>M: 检索上下文拼进 prompt 后交链（LLM start）
    M-->>QA: 桩答复返回
    M->>L: LLM 行落账
    QA->>L: ADVISOR 三行按内层先停依次落账
    QA-->>CC: after() 完成
    CC->>L: CHAT_CLIENT 行压轴落账
    CC-->>U: 响应体（答案 + hits + 归因）
```

库内问题（命中）与库外问题（命中 0）各一发：

```bash
curl -sG "http://localhost:$PORT/test169/it/chat" --data-urlencode "q=VPN 连不上怎么办"
```

预期输出原文：

```json
{"answer":"【桩答复】已结合检索到的资料作答。","hits":1,"topScore":"0.7071","topK":"3","threshold":"0.5","attribution":"检索有命中——先比对命中内容是否相关，再判生成层"}
```

```bash
curl -sG "http://localhost:$PORT/test169/it/chat" --data-urlencode "q=食堂菜单今天有什么"
```

预期输出原文：

```json
{"answer":"【桩答复】已结合检索到的资料作答。","hits":0,"topScore":"-","topK":"3","threshold":"0.5","attribution":"检索问题·入口层（命中=0，先查阈值/topK/语料覆盖）"}
```

判读：库内问题 `hits=1`、`topScore=0.7071`（it-001 命中），归因判读给"检索有命中——先比对命中内容是否相关，再判生成层"；库外问题 `hits=0`、`topScore="-"`，归因判读当场改口"检索问题·入口层（命中=0，先查阈值/topK/语料覆盖）"。**同一句话"机器人答非所问"，两次提问的归因完全不同**——这就是观测切开"检索问题"与"模型问题"的机器版。

命中 0 占比的指标出口（低基数 `has_hit` 两态，/actuator 直查）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/agent.retrieval.queries?tag=has_hit:false"
curl -s "http://localhost:$PORT/actuator/metrics/agent.retrieval.queries?tag=has_hit:true"
```

预期输出原文（两次查询恰好一真一假，各计 1）：

```json
{"availableTags":[],"measurements":[{"statistic":"COUNT","value":1.0}],"name":"agent.retrieval.queries"}
```

```json
{"availableTags":[],"measurements":[{"statistic":"COUNT","value":1.0}],"name":"agent.retrieval.queries"}
```

两发问答后查账本（`/events` 整本快照并清空）：

```bash
curl -s "http://localhost:$PORT/test169/events"
```

预期输出原文（12 行：两次问答各 6 行，行序 = 内层先停的落账序）：

```json
[{"seq":1,"phase":"RETRIEVAL","name":"db.vector.client.operation","detail":"operation=query topK=3 阈值=0.5 命中=1"},{"seq":2,"phase":"LLM","name":"gen_ai.client.operation","detail":"provider=fake streaming=false"},{"seq":3,"phase":"ADVISOR","name":"call","detail":"order=2147483647"},{"seq":4,"phase":"ADVISOR","name":"QuestionAnswerAdvisor","detail":"order=0"},{"seq":5,"phase":"ADVISOR","name":"Tool Calling Advisor","detail":"order=-2147483348"},{"seq":6,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","detail":"responsePresent=true"},{"seq":7,"phase":"RETRIEVAL","name":"db.vector.client.operation","detail":"operation=query topK=3 阈值=0.5 命中=0"},{"seq":8,"phase":"LLM","name":"gen_ai.client.operation","detail":"provider=fake streaming=false"},{"seq":9,"phase":"ADVISOR","name":"call","detail":"order=2147483647"},{"seq":10,"phase":"ADVISOR","name":"QuestionAnswerAdvisor","detail":"order=0"},{"seq":11,"phase":"ADVISOR","name":"Tool Calling Advisor","detail":"order=-2147483348"},{"seq":12,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","detail":"responsePresent=true"}]
```

判读（每个问答 6 行，行序固定）：**RETRIEVAL 最先**（`operation=query topK=3 阈值=0.5 命中=1`——检索在 Advisor 的 before() 里发生，span 最内层最先闭合）；**LLM 其次**（`gen_ai.client.operation`）；**ADVISOR 三行按内层先停**：`call`（order=2147483647，链尾模型调用 Advisor）、`QuestionAnswerAdvisor`（order=0）、`Tool Calling Advisor`（order=-2147483348，链上空转的工具顾问——本工程零工具场景，链上仍有一条）；**CHAT_CLIENT 压轴**。"检索事件夹在哪"从此不是推断，是账本里排好序的事实。

#### 场景二：律所判例库——换版漂移指纹（事故③的机器版）

- **业务现场**：律所判例库升级嵌入模型（或供应商静默改版同款），阈值 0.5 开始成批误杀。
- **痛点**：分数整体下移没有任何 error span；"分数跨模型版本不可比"没人当真，阈值按旧分布拍死。
- **落点**：§9.11.2 相似度分数分布（p50 聚合）+ §9.13 事故③防复发的指纹组合（分数下移 + 命中 0 上升）。
- **设计要点**：同一批五条判例语料灌进 v1/v2 两个库（唯一差别 = 嵌入版本，控制变量），同一批五个问题分别打两个库；排障口径阈值全放先拿分数，0.5 判定在代码里做。

```bash
curl -s "http://localhost:$PORT/test169/law/drift"
```

预期输出原文：

```json
{"items":[{"question":"借款利息约定过高法院怎么判","v1Top1":"0.8165","v1TopId":"case-001","v2Top1":"0.3273","v2TopId":"case-005"},{"question":"没签劳动合同能要双倍工资吗","v1Top1":"0.9428","v1TopId":"case-002","v2Top1":"0.3962","v2TopId":"case-002"},{"question":"别人仿冒我的商标涉嫌侵权吗","v1Top1":"0.9487","v1TopId":"case-003","v2Top1":"0.2552","v2TopId":"case-003"},{"question":"租客偷偷转租房子怎么处理","v1Top1":"0.5774","v1TopId":"case-004","v2Top1":"0.1839","v2TopId":"case-002"},{"question":"网络购物遇到假货欺诈怎么索赔","v1Top1":"0.8165","v1TopId":"case-005","v2Top1":"0.3145","v2TopId":"case-005"}],"v1P50":"0.8165","v2P50":"0.3145","v1Hit0":0,"v2Hit0":5,"scoreDropped":true,"hit0Rose":true,"alert":true}
```

判读（三层证据链，全在同一份响应里）：**逐题分数**——v1 五题 top1 全部 ≥0.5774，v2 同样五题全部落在 0.1839~0.3962；**聚合分布**——p50 从 0.8165 落到 0.3145（`scoreDropped=true`）；**业务面**——按 0.5 判命中，v1 命中 0 计数 = 0、v2 = 5（`hit0Rose=true`）。两布尔同时成立 → `alert=true`。再细看 v2TopId 列：第 1 题的 top1 从 case-001 漂到 case-005、第 4 题从 case-004 漂到 case-002——**换版不仅拉低分数，连排序本身都在漂**，"分数只是换了刻度"的最坏形态。这套指纹组合正是 §9.13 事故③防复发给的看板配方：p50/p95 与命中 0 占比联动，漂移起点一查便知。

#### 场景三：药企医学文献库——属性分流对照（内置 Handler 的机器证据）

- **业务现场**：药企医学文献库有合规红线——文献正文不允许出现在任何观测出口。
- **痛点**：内置 `VectorStoreQueryResponseObservationHandler` 的习惯性挂法恰恰会整段打正文——但"慎用"如果没有亲眼见过，评审会上永远有人主张"挂着方便排障"。
- **落点**：§9.4 生产慎用纪律 + §9.12 分流表逐项落地。
- **设计要点**：对照实验台（裸 Registry，**Bean 方法内局部创建**）只挂内置 Handler 与抓取 Handler；对照库两条语料（温度 1.0 分、消防 0.0 分），阈值全放检索，命中 2 条——正文与高基数键当场对照。

> **首跑实抓的装配级实证（比场景本身更值钱）**：本 demo 第一版把对照实验台的裸 Registry **声明成了 `@Bean`**——Boot 的 ObservationRegistry 自动装配是 `@ConditionalOnMissingBean`，用户一声明它就整个退位：全上下文只剩这一颗 Registry，所有组件共用它，new 进对照台的内置 Handler 也就**上了全总线**——首跑日志里全部六个库的命中正文都整段进了 INFO 日志（一次对照实验，全线泄露）。改回 Bean 方法内局部对象（现在的 `contrastStore` 装配）才真正隔离。**自己声明 ObservationRegistry Bean = 接管整条观测总线**——这是 Registry 治理（02 关）在装配层的另一张面孔。

```bash
curl -s "http://localhost:$PORT/test169/guardrails/contrast"
```

预期输出原文：

```json
{"query":"机房温度多少合适","hits":2,"hitIds":["doc-a","doc-b"],"scores":["1.0000","0.0000"],"highCardinalityKeys":["db.collection.name=in-memory-map","db.search.similarity_metric=cosine","db.vector.dimension_count=40","db.vector.query.content=机房温度多少合适","db.vector.query.similarity_threshold=0.0","db.vector.query.top_k=2"],"queryContentValue":"机房温度多少合适","note":"内置 Handler 已把命中正文整段打进 INFO 日志（见控制台 Vector Store Query Response 行）——正文出请求边界；自建账本只留聚合值，对照 /events 的 RETRIEVAL 行（无正文）"}
```

同一时刻控制台的内置 Handler 日志原文（时间戳/进程号以实测为准，正文整段一条不落）：

```text
INFO ... c.t.o.r.VectorStoreQueryResponseObservationHandler : Vector Store Query Response:
["机房温度标准：冷通道 22 到 26 度，湿度 40% 到 60%。", "机房消防标准：气体灭火系统每年检测一次。"]
```

判读（分流表逐项对账，§9.12 的每一行都有了去处）：**命中正文**——内置 Handler 把两条文献正文（含 0.0 分那条毫不相关的消防文档）整段打进 INFO 日志，正文出请求边界 = 内容泄露面，这就是"生产慎用"的机器形态；**查询原文**——抓取 Handler 显示默认 Convention 把查询文本放进了高基数键 `db.vector.query.content=机房温度多少合适`（同一响应里还可见 `db.vector.query.top_k=2`、`db.vector.query.similarity_threshold=0.0`），查询侧内容同样出了边界；**主账本**——同一时刻 `/events` 的 RETRIEVAL 行只有 `operation=query topK=2 阈值=0.0 命中=2` 这样的聚合值，无一个字的正文（自建 Handler 的守纪形态）；**指标**——`has_hit` 两态计数（场景一已见）。顺带一个检索质量信号：0.0 分的消防文档也在"命中 2 条"里——**命中不等于相关，分数才是质量信号**，这正是 §9.12 事故①"链路全绿但检索全空"要靠聚合值之外的分数补的课。

#### 场景四：设计院规范图集库——过滤器观测（命中 0 的第三种死因）

- **业务现场**：图集库按专业分卷（结构/电气/暖通），结构专业的问题不该被电气文档"接住"。
- **痛点**：过滤器把命中挡掉后，"命中 0"分不清是语料缺口还是范围语义——归因错一层，下游全错。
- **落点**：§9.3 规格卡 `SearchRequest.Builder.filterExpression` 行 + QuestionAnswerAdvisor 读 context 的 `qa_filter_expression` 键（公开常量 `FILTER_EXPRESSION`，sources 实证）。
- **设计要点**：discipline 元数据**必须标量**（集合值元数据会让 SimpleVectorStore 过滤器抛 IllegalArgumentException，15 夹实证的运行时红线）；过滤器表达式经 per-call context 注入，表达式进 RETRIEVAL 行留痕。

```bash
curl -sG "http://localhost:$PORT/test169/design/chat" --data-urlencode "q=接地电阻验收标准是什么" --data-urlencode "discipline=电气"
```

预期输出原文（语料里有电气接地文档，过滤后照常命中）：

```json
{"answer":"【桩答复】已结合检索到的资料作答。","filterParam":"电气","filterObserved":"discipline EQ \"电气\"","hits":1,"hitIds":["spec-elec-001"]}
```

```bash
curl -sG "http://localhost:$PORT/test169/design/chat" --data-urlencode "q=混凝土强度怎么评定" --data-urlencode "discipline=电气"
```

预期输出原文（答案在结构卷里，电气过滤器挡掉——命中 0）：

```json
{"answer":"【桩答复】已结合检索到的资料作答。","filterParam":"电气","filterObserved":"discipline EQ \"电气\"","hits":0,"hitIds":[]}
```

两发请求的 RETRIEVAL 行（从 `/events` 账本摘出）：

```text
operation=query topK=3 阈值=0.5 命中=1 过滤器=discipline EQ "电气"
operation=query topK=3 阈值=0.5 命中=0 过滤器=discipline EQ "电气"
```

判读：`filterObserved=discipline EQ "电气"`——解析后的表达式进了观测（PrintFilterExpressionConverter 的可读形态），**过滤口径随行留痕**。第二发命中 0 的死因与场景一完全不同：语料里明明有 spec-stru-001（混凝土验收），是被 `discipline == '电气'` 挡掉的——**命中 0 ≠ 语料缺口**，归因分界（§9.11.2 的归因图）在"入口被挡"之前还要先看过滤器。没有过滤器留痕，这类误判每天都会发生。

#### 场景五：餐饮连锁出品标准库——离线金标准集评估（HitRate@3 / MRR）

- **业务现场**：连锁 SOP 问答上线前要回答"检索准不准"——在线代理指标（命中数/分数）答不了"好不坏"。
- **痛点**：没有金标准集就没法定级，调 topK/阈值全靠感觉。
- **落点**：§9.11.1 离线指标（Hit Rate@k、MRR）——MRR 的最小 Java 形态正是本节代码的形状（金标准集 `问题 → 相关docId`，检索 topK=3，按 `Document.getId()` 对答案）。
- **设计要点**：6 题金标准（5 题词表内、1 题词表外）；检索形态与线上完全同款（topK=3、阈值 0.5）——**离线评估用的就是这条链**，分数才有代表性。

```bash
curl -s "http://localhost:$PORT/test169/eval/run"
```

预期输出原文：

```json
{"hitRateAt3":"0.8333","mrr":"0.8333","items":[{"question":"炸鸡炸到什么程度可以出锅","gold":"sop-001","hits":1,"firstHitRank":1,"reciprocalRank":"1.0000","error":"-"},{"question":"食材到货怎么验收","gold":"sop-005","hits":1,"firstHitRank":1,"reciprocalRank":"1.0000","error":"-"},{"question":"闭店要注意什么","gold":"sop-004","hits":1,"firstHitRank":1,"reciprocalRank":"1.0000","error":"-"},{"question":"收银差账怎么办","gold":"sop-003","hits":1,"firstHitRank":1,"reciprocalRank":"1.0000","error":"-"},{"question":"奶茶怎么做才合格","gold":"sop-002","hits":1,"firstHitRank":1,"reciprocalRank":"1.0000","error":"-"},{"question":"打烊后卷帘门要落锁吗","gold":"sop-004","hits":0,"firstHitRank":0,"reciprocalRank":"0.0000","error":"IllegalArgumentException: Vectors cannot have zero norm"}]}
```

判读（三件事一次看全）：**总分**——HitRate@3 = 5/6 = 0.8333，MRR = (5×1 + 1×0)/6 = 0.8333（两个指标恰好同值纯属 5/6 的样本巧合，口径并不相同：前者数"进没进前 3"，后者算"第一名次的倒数"）；**命中题**——五题全部 rank=1，金标准集按固定 id 对答案；**miss 行**——"打烊后卷帘门要落锁吗"（gold=sop-004，语义上问的就是闭店流程）`hits=0`，且 `error` 字段如实记着 `IllegalArgumentException: Vectors cannot have zero norm`。**这就是金标准集第一跑的价值**：这一题的问法在嵌入桩词表外（打烊/卷帘门/落锁都不在词表里）——查询向量全零，SimpleVectorStore 的 `EmbeddingMath.cosineSimilarity` 对零范数直接抛异常（2.0.0 sources 实证：`if (normX == 0 || normY == 0) throw new IllegalArgumentException("Vectors cannot have zero norm")`）。放到线上这就是一次 500；评估端点把它接住记 miss——**语料覆盖缺口/词表外表达从"偶发客诉"变成"可复现的评估用例"**，正是 §9.11.1 说的"金标准集起步不必大，先覆盖高频问题类型"的实践。

#### 场景六：出版社选题资料库——ADD/QUERY 状态机与热更新

- **业务现场**：编辑部热更新了一条"三审三校"流程语料，用户立刻提问仍答不上。
- **痛点**："灌库失败还是检索没重启"靠猜——没人知道 ADD 与 QUERY 在观测里是两种形态。
- **落点**：§9.4 的 null 状态机（`getQueryRequest/getQueryResponse` 在 ADD 时为 null 不是异常）。
- **设计要点**：一次 curl 走完"查（0）→ 灌 → 查（1）"；账本三行连排，翻转归因有据。

```bash
curl -s "http://localhost:$PORT/test169/pub/hotadd"
```

预期输出原文：

```json
{"beforeHits":0,"addedId":"hot-001","afterHits":1}
```

这次热更新在账本里的三行（从 `/events` 摘出）：

```text
operation=query topK=3 阈值=0.5 命中=0
operation=add 查询=无 命中=无
operation=query topK=3 阈值=0.5 命中=1
```

判读：中间那行 `operation=add 查询=无 命中=无` 就是 §9.4 说的真实状态机——ADD 没有查询参数、没有查询结果，两个 null 如实记录；铁律 0 补一笔：`VectorStoreObservationContext.Operation` 枚举的 value 是**小写** `add`/`query`（sources 实证），账本行里的小写不是笔误。前后两行 QUERY 命中数 0→1：热更新生效的归因从此有据（ADD 成功入列 + 新语料可被检回），"检索没重启"类的猜测当场作废。启动期灌库的 ADD 行被账本启动门挡住（开门前不落），账本里只剩运行期事件——灌库在 runner 末尾开门，是"语料灌完才算系统就绪"的就绪语义。

#### 全天水位读数：一份检索质量账收口

全部六场景跑完后，`/quality` 给出整段检索质量账（不清账，与 `/events` 的过程账分工）：

```bash
curl -s "http://localhost:$PORT/test169/quality"
```

预期输出原文（22 次检索的全量质量行 + 命中 0 占比；行序 = 请求序）：

```json
{"queryTotal":22,"hitZero":4,"hit0Ratio":"4/22 = 0.1818","rows":[{"query":"VPN 连不上怎么办","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["it-001"],"scores":["0.7071"]},{"query":"食堂菜单今天有什么","topK":3,"threshold":"0.5","filter":null,"hits":0,"hitIds":[],"scores":[]},{"query":"借款利息约定过高法院怎么判","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-001"],"scores":["0.8165"]},{"query":"借款利息约定过高法院怎么判","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-005"],"scores":["0.3273"]},{"query":"没签劳动合同能要双倍工资吗","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-002"],"scores":["0.9428"]},{"query":"没签劳动合同能要双倍工资吗","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-002"],"scores":["0.3962"]},{"query":"别人仿冒我的商标涉嫌侵权吗","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-003"],"scores":["0.9487"]},{"query":"别人仿冒我的商标涉嫌侵权吗","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-003"],"scores":["0.2552"]},{"query":"租客偷偷转租房子怎么处理","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-004"],"scores":["0.5774"]},{"query":"租客偷偷转租房子怎么处理","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-002"],"scores":["0.1839"]},{"query":"网络购物遇到假货欺诈怎么索赔","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-005"],"scores":["0.8165"]},{"query":"网络购物遇到假货欺诈怎么索赔","topK":1,"threshold":"0.0","filter":null,"hits":1,"hitIds":["case-005"],"scores":["0.3145"]},{"query":"接地电阻验收标准是什么","topK":3,"threshold":"0.5","filter":"discipline EQ \"电气\"","hits":1,"hitIds":["spec-elec-001"],"scores":["0.9487"]},{"query":"混凝土强度怎么评定","topK":3,"threshold":"0.5","filter":"discipline EQ \"电气\"","hits":0,"hitIds":[],"scores":[]},{"query":"炸鸡炸到什么程度可以出锅","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["sop-001"],"scores":["0.7071"]},{"query":"食材到货怎么验收","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["sop-005"],"scores":["0.8944"]},{"query":"闭店要注意什么","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["sop-004"],"scores":["1.0000"]},{"query":"收银差账怎么办","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["sop-003"],"scores":["1.0000"]},{"query":"奶茶怎么做才合格","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["sop-002"],"scores":["1.0000"]},{"query":"打烊后卷帘门要落锁吗","topK":3,"threshold":"0.5","filter":null,"hits":0,"hitIds":[],"scores":[]},{"query":"三审三校是怎么安排的","topK":3,"threshold":"0.5","filter":null,"hits":0,"hitIds":[],"scores":[]},{"query":"三审三校是怎么安排的","topK":3,"threshold":"0.5","filter":null,"hits":1,"hitIds":["hot-001"],"scores":["1.0000"]}]}
```

判读：`queryTotal=22、hitZero=4、hit0Ratio=4/22 = 0.1818`——**超过 §9.5 水位表"命中 0 占比 <10%"的告警线**（demo 语料小、命中少，超线是刻意凑出的形态；真系统把它画进看板看趋势）。四条 0 各有死因，占比只是触发器，归因靠质量行的字段：`食堂菜单今天有什么`（词表外，场景一）、`混凝土强度怎么评定`（被过滤器挡掉，场景四）、`打烊后卷帘门要落锁吗`（词表外且向量全零出错，场景五）、`三审三校是怎么安排的`（灌库前，场景六）——**同一条水位线下面，四种完全不同的病**。这就是本篇开篇那句"观测切开检索问题与模型问题"的全天候版本：水位线管"要不要查"，质量行管"病在哪"。

❓ **一问自查**：六个场景各自把检索观测的哪条纪律钉成了机器证据？（判据：场景一 → 三问进响应体，命中 0 占比两态计数 1:1 当场读出，账本 6 行内层先停；场景二 → 同批语料两代嵌入 p50 0.8165→0.3145 + 命中 0 0→5，双布尔同时成立才告警；场景三 → 内置 Handler 正文整段进日志 vs 自建只留聚合值，查询原文在高基数键 `db.vector.query.content` 里被当场抓出；场景四 → 过滤器表达式进 RETRIEVAL 行，命中 0 分清"被过滤"还是"缺口"；场景五 → 金标准集 6 题算出 HitRate@3 与 MRR 各 0.8333，miss 行抓出词表外表达的全零向量异常；场景六 → `operation=add 查询=无 命中=无` 状态机行 + 命中 0→1 翻转对账。一句话收束：**检索质量有三本账——事件行答"检索了吗、夹在哪"，质量行答"命中多少、分多高"，离线金标准答"到底好不好"——观测与评估各裁半步，谁也不替代谁。**）

## 9.9 适用场景与不适用场景

**✅ 适用场景**：

- 回答 RAG 观测三问——"这次回答检索了吗（有无 db span）/检索回了什么（topK、命中数）/检索占多少时延（Advisor+Embedding span 嵌套）"；
- 回答质量排障的黄金路径——答案胡说 → 查 RETRIEVAL 事件命中数 → 命中 0 或命中无关文档就调 topK/阈值/切库，切开"检索问题"与"模型问题"；
- Advisor 编排观测——`AdvisorObservationContext` 的 getAdvisorName/getOrder 定位每个 Advisor 的执行与耗时；
- 检索质量进事件流——自建 VectorStore Handler 只取 topK/命中数等聚合值，走 `collector.accept` 统一出口；
- 辨析两种知识来源——时间线上 RETRIEVAL 与 TOOL 事件一眼可分（RAG 问答 vs 工具问答）。

**❌ 不适用场景**：

- 把命中正文交给内置 QueryResponse Handler——2.0.0 它会把正文整段打进 INFO 日志（正文出请求边界 = 内容泄露面），自建 Handler 只取聚合值（§9.8 场景三的机器对照）；
- 假定 `getQueryResponse()` 恒非 null——ADD 操作没有查询结果，null 容忍是这个 API 的真实状态机；
- 不引向量库/embedding 依赖就等检索观测——观测点跟着能力 jar 走，依赖未引入则事件不发；
- 用检索观测替代检索效果评估——观测回答"检索了吗/回了多少"，命中好坏要靠离线评估闭环（数据飞轮）；
- 未做 06 关时硬注入 Tracer——去掉 Tracer 字段、traceId 传 `"no-trace"` 即可，结构不变。

## 9.10 本章总结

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

## 9.11 架构师深水区 I：检索质量的离线指标与在线代理指标

9.5 的水位判据回答"检索环节**活着吗**"（运行时健康）；深水区第一问是"检索得**好不好**"。这件事分两个世界，混用口径是最常见的架构错误。

### 9.11.1 离线指标：拿金标准集算"真分数"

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

### 9.11.2 在线代理指标：没有标准答案时的"行为信号"

线上请求没有金标准答案，只能找**代理指标**（proxy：本身不是质量，但与质量相关、可实时计算的行为信号）。检索观测链上现成的三个：

1. **rerank 后 top1 置信度**——先看实证前提：Spring AI 2.0.0 **没有内置 rerank 组件**（[教程 15-架构师进阶/07-重排序与Rerank工程] §0 的 jar 实证）；自建 rerank 管线（同篇 §3）的 top1 分数就是现成的检索质量代理——它的 p50 分布持续下沉 = 检索退化或语料漂移的前兆，往往比"命中数"见顶更早。
2. **相似度分数分布**——`Document.getScore()`（javap 实证返回 `Double`、**可能为 null**：是否填充取决于具体 VectorStore 实现，接告警前先对所用实现实测一遍）。记 p50/p95 聚合值（分流口径见 9.12）；注意分数**跨模型版本不可比**——这是事故③的根源。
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

归因分界的尽头是两个世界的接口：观测与人工抽检只能判"相关不相关"这半步，**"相关但答案仍错"是不是生成的问题、检索排序整体好不好，最终裁决权在离线评估**（9.14 分工表）。

类比：离线指标像**驾校科目考试**（有标准答案、可反复重考），在线代理指标像**行车记录仪**（没人给你打分，只能从刹车、变道信号推断开得好不好）——拿代理指标当考试成绩，是检索质量治理里最常见的口径错位。

**节末自查**：你的系统今天就算得出 Hit Rate 吗？算不出的话，缺的是金标准集，还是检索结果的留痕？

## 9.12 架构师深水区 II：检索观测自身的开销账——每个 chunk 的属性往哪放

9.4 立了规矩（内置 QueryResponse Handler 生产慎用、自建只取 size）；深水区把这笔账算全。检索观测自身的开销有三个维度，每个维度对应一条"该进哪"的分流线：

**维度一：标签基数（最重的一笔）**。把 docId 打进指标标签 = **高基数红线**的最典型案例：基数（cardinality：一个标签能取的不同值的个数）——10 万文档库 × 每天被命中的组合数，Prometheus 里**每个标签组合是一条独立时间序列**（一条独立曲线），序列总量按"文档数 × 天"滚雪球，TSDB（时序数据库）直接被撑爆。类比：指标标签像账本的**索引页**——每来一个新组合就要新开一页，docId 这种取值上万的标签等于按客户逐个开页，账本先胖死。熔断机制正本在 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5；检索场景的落实：**指标只留低基数聚合值**（命中数/topK/阈值/有无命中），docId 级的"哪些文档被命中最多"走日志/数仓离线聚合，不进指标。

**维度二：span 体积**。命中正文进 span 属性，每条 trace 膨胀约 `chunk 长度 × topK` 字节——采样留存的存储成本按倍数涨（"一次观测多少钱"的总账在 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.12）。结论：正文不进 span；要内容看日志采样或专门的评估留痕。

**维度三：Handler 时延**。`onStop` 在请求路径上同步执行——自建 Handler 只做取值 + 字符串拼接 + `collector.accept`（内存队列）；任何 IO（写库/发远端）都必须挪到异步侧，否则观测自己变成时延源。

| 数据 | 去处 | 基数性质 |
|---|---|---|
| 命中数 / topK / 阈值 / 有无命中 | 指标（聚合） | 低基数，可告警 |
| docId、逐文档分数 | trace 属性（随采样兜底） | 高但有限 |
| 命中正文 | 事件流/日志采样，甚至不记 | 无基数概念但体积大 |
| embedding 模型版本 | 指标标签（版本数有限） | 可控——事故③的定位钥匙 |

**节末自查**：有人提议"把 docId 放进指标标签，方便按文档聚合命中量"——你用哪个维度的哪笔账拦住他？替代方案走哪条出口？

## 9.13 架构师深水区 III：生产事故反查三例——检索观测的三个盲区

（承接 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11 的反查风格，聚焦检索专属盲区；每例按症状→根因→第一动作→防复发。）

### 事故① 检索全空但链路全绿

- **症状**：用户反馈"回答全是泛泛而谈"；看板上 span 全部正常闭合、无 error span、无超时——一片绿。
- **根因**：观测只记"查询执行了吗"，不记"结果集多大"。VectorStore span 正常闭合只说明**查询成功**——命中 0 条也是成功；若没接自建 Handler 聚合命中数（9.4 的 RETRIEVAL 事件只在接了自建 Handler 时才存在），这就是盲区。
- **第一动作**：先看有没有"命中 0 占比"指标（9.5 水位表第三行）；没有就补——`getQueryResponse() == null || isEmpty()` 计数器（方法均 javap 实证；null 容忍是 9.4 讲过的真实状态机）。顺手核对相似度阈值：2.0.0 默认 0.0 不过滤（9.3 规格卡），若配了 0.5 这类值，阈值挡掉全部召回正是"全空"的最常见直接死因。
- **防复发**：命中 0 占比 >10% 告警；阈值变更走灰度与数据飞轮闭环（[教程 15-架构师进阶/15-数据飞轮与持续改进]）。

### 事故② top_k 调大后指标反而降

- **症状**：为提命中率把 topK 3→10；命中率确实涨了，答案质量投诉却变多——"检索看起来更好了，效果更差了"。
- **根因**：**Lost in the Middle**（Liu et al. 2023 实证的现象：长上下文中间段的信息利用率显著低于头尾）——topK 调大后无关片段成批挤进 prompt，真正相关的片段被淹没在中间。观测口径同步错位：命中率把"召回更多"记成"更好"，与业务口径（答案对不对）脱钩。
- **第一动作**：按名次分层看分数——top1 分数 vs 第 5~10 名分数；后段普遍贴着阈值线 = 凑数命中。对策组合：`similarityThreshold` 收紧 + rerank 把相关片段顶到头尾（[教程 15-架构师进阶/07-重排序与Rerank工程] §1 的 bi/cross-encoder 结构性分工正是为这一步服务）。
- **防复发**：9.5 水位表第二行"平均命中数/topK 长期顶满 = 凑数命中"进日常看板；调 topK 必须回离线金标准集重算（9.11.1），不许只看在线命中率拍板。

### 事故③ Embedding 换版后相似度分数整体漂移没告警

- **症状**：升级 embedding 模型（或供应商静默改版同款模型）后，相似度分数整体下移；阈值 0.5 开始成批误杀，命中 0 占比缓慢爬升数天无人察觉——期间没有任何 error span。
- **根因**：相似度分数是**模型的产物，不是物理量**——不同模型/版本的分数分布整体平移、不可横比（类比：换了刻度不同的体温计，老的发烧线不能沿用）；阈值却按旧分布拍死，观测侧又没有"分数分布"监控——单次分数看不出整体漂移。
- **第一动作**：查分数分布周环比（9.12 分流表里的 p50/p95 聚合值——这就是它存在的意义）；确认整体平移后冻结阈值自动调整，用离线金标准集重建基线再定新阈值；embedding 模型版本作为低基数标签随指标记录（9.12 表末行），漂移起点一查便知。
- **防复发**：分数 p50/p95 与命中 0 占比联动进看板——"分数整体下移 + 命中 0 上升"是换版漂移的指纹组合。

**节末自查**：三例的共同点是什么？（提示：都是"span 全绿但业务已坏"——指标体系里必须有一个直接绑业务结果的量，不能只有链路健康量。）

## 9.14 架构师深水区 IV：分工地图——观测、评估、架构升级各管一段

| 要深挖什么 | 去哪 | 分工边界 |
|---|---|---|
| span 树长相倒推根因（通用手法） | [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11-1.14 | 13/01 管全组件通用的反查/量化账/采样决策；本篇只管检索专属盲区 |
| 指标基数治理与熔断机制 | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5 | 机制正本在 13/07；本篇给检索场景的具体案例（docId 红线） |
| 观测代码怎么测、trace 怎么透传 | [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.1-10.3 | 自建 Handler 的测试归 13/10 |
| 七大观测点与配置键总表 | [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面] §11.2-11.3 | jar 实证 ground truth 在 13/11 |
| 检索效果最终裁决（金标准集/Ragas 指标） | [教程 16-评估与可观测生态/02-评估数据集管理与版本化] §2、[教程 16-评估与可观测生态/00-Langfuse与Ragas集成] §3 | 观测回答"发生了什么"，评估回答"好不好"——9.11 只是两界的接口 |
| 混合检索 / Agentic RAG（检索架构升级） | [教程 15-架构师进阶/04-高级RAG与AgenticRAG] §3 | 多路召回 + 重排的架构正本 |
| rerank 管线与 top1 置信度代理 | [教程 15-架构师进阶/07-重排序与Rerank工程] §1、§3 | 2.0.0 无内置 rerank；自建管线的分数是本篇代理指标的来源 |

总判据一句话：**观测回答"检索发生了没有、多大、多快"；评估回答"结果好不好"；架构升级回答"怎么变好"**——三者互相喂信号，谁也不能替代谁。

**节末自查**：老板问"给检索质量装个监控要多久"——你的第一反问应该是什么？（提示：他要的是观测、评估还是指标治理？三者工作量差一个量级。）

**下一篇**：[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]——观测代码自己怎么测、trace 怎么跨服务传。

## 变更史

- 2026-11-22：新增「企业级应用场景」节（§9.8：15 行行业速查总表 + 6 场景 × test169 自包含 demo + ❓ 一问自查），原 §9.8-9.13 顺移为 §9.9-9.14（篇内裸自引 6 处定点同步）。本节 demo 实跑顺带实证修正 3 处对内置 `VectorStoreQueryResponseObservationHandler` 的表述——2.0.0 实际行为是把命中正文整段打进 INFO 日志（非"放入高基数标签"），查询文本由默认 Convention 进高基数键 `db.vector.query.content`（sources + /tmp/test169 实跑双证），"生产慎用"结论不变。本批实证沉淀：EmbeddingModel 双 abstract（call+embed(Document)）、SimpleVectorStore builder 默认 NOOP 须显式 observationRegistry、Operation 枚举 value 小写（add/query）、EmbeddingMath 零范数向量抛 IllegalArgumentException、用户声明 ObservationRegistry Bean 令 Boot 观测装配整体退位（裸 Registry 只能做 Bean 方法内局部对象）。
