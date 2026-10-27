# Agent 性能优化
> **定位**：讲透 Agent 系统的性能优化全景——批量请求合并、并行工具调用、流式 + 缓存组合优化首字节延迟、Token 效率优化、Java 21 虚拟线程在 Agent 并发中的应用。读完这篇，你能把 Agent 的延迟降一半、成本降三成。
>
> **读者画像**：已经有可运行的 Agent，需要在大规模生产场景中优化延迟、吞吐量和成本的工程师。
>
> **前置阅读**：[00-上下文工程](00-上下文工程.md)、[教程 15-架构师进阶/09-Agent工作流编排](09-Agent工作流编排.md)。


## 1. Agent 性能的三大瓶颈

Agent 系统的性能瓶颈和传统 Web 应用完全不同：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 三大瓶颈["Agent 性能三大瓶颈"]
        B1["LLM 推理延迟<br/>单次请求 1-30 秒"]
        B2["Token 成本<br/>每次调用按 Token 计费"]
        B3["工具 I/O 延迟<br/>外部 API / 数据库调用"]
    end

    B1 --> O1["首字节延迟（TTFT）高<br/>端到端延迟高"]
    B2 --> O2["大规模部署成本爆炸"]
    B3 --> O3["串行工具调用拖慢整体"]

    style 三大瓶颈 fill:#ffcdd2
```

**传统 Web 应用**优化的是 QPS 和数据库查询；**Agent 应用**优化的是 LLM 调用效率和工具并行度。

### 1.1 延迟分解

一次典型的 Agent 请求，延迟构成如下：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 延迟分解["Agent 请求延迟分解"]
        D1["上下文组装<br/>~50ms"]
        D2["LLM 首 Token<br/>~500ms-3s"]
        D3["LLM 生成<br/>~1-10s（取决于输出长度）"]
        D4["工具调用<br/>~200ms-2s / 次"]
        D5["后处理<br/>~50ms"]
    end

    D1 --> D2 --> D3
    D3 --> D4 --> D5

    Note["LLM 生成 + 工具调用<br/>占 90% 以上延迟<br/>优化重点在这两项"]

    style 延迟分解 fill:#fff9c4
```

| 阶段 | 占比 | 优化方向 |
|------|------|---------|
| 上下文组装 | 5% | 减少 Token / 缓存 |
| LLM 首 Token | 20-30% | KV Cache / Prompt Cache |
| LLM 生成 | 40-60% | 减少输出长度 / 流式 |
| 工具调用 | 20-40% | 并行 / 缓存 |
| 后处理 | 5% | 异步化 |


## 2. 性能优化全景图

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 优化全景["Agent 性能优化五大方向"]
        O1["延迟优化<br/>首字节更快"]
        O2["吞吐优化<br/>QPS 更高"]
        O3["成本优化<br/>Token 更少"]
        O4["并发优化<br/>虚拟线程"]
        O5["缓存优化<br/>KV + 语义缓存"]
    end

    O1 --> T1["流式输出<br/>Prompt Cache<br/>并行工具"]
    O2 --> T2["批量推理<br/>虚拟线程池"]
    O3 --> T3["Prompt 压缩<br/>结构化精简<br/>模型降级"]
    O4 --> T4["Java 21 虚拟线程<br/>CompletableFuture"]
    O5 --> T5["KV Cache 前缀稳定<br/>语义缓存"]

    style 优化全景 fill:#e8f5e9
```


## 3. 批量请求合并（Batch Inference）

> 本节是全景概览；GPU 并行本质、微批次器的完整工程实现与成本对比，见 [教程 15-架构师进阶/12-批量推理与请求合并] 的深入展开。

### 3.1 为什么要批量

LLM 推理有**固定开销**（模型加载、KV 初始化）。把多个独立请求合并为一个批次，可以摊薄固定开销。

先看串行逐个调用的开销：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    S1["请求 1 ~2s"] --> S2["请求 2 ~2s"] --> S3["请求 3 ~2s"]
    S3 --> T1["总延迟：6s"]
    style T1 fill:#ffcdd2
```

再看批量合并调用的收益：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    B1["批量请求 [1+2+3]<br/>~3s"] --> T2["总延迟：3s<br/>吞吐提升 2x"]
    style T2 fill:#c8e6c9
```

两图对照：三个请求的公共开销（连接、编码、排队）合并后只付一次——延迟减半、吞吐翻倍，这就是"为什么要批量"的全部算术。

### 3.2 适用场景

| 场景 | 批量可行性 | 示例 |
|------|----------|------|
| Embedding 向量化 | ✅ 原生支持 | 批量文档 Embedding |
| 多文档摘要 | ✅ 推荐 | 一次提交多个摘要请求 |
| 多用户独立问答 | ⚠️ 需谨慎 | 增加单用户延迟 |
| 对话流 | ❌ 不适合 | 上下文依赖，无法批量 |

### 3.3 Java 代码：Embedding 批量化

```java
@Service
public class BatchEmbeddingService {

    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;

    /**
     * 批量向量化——一次 API 调用返回全部向量
     */
    public List<float[]> embedTexts(List<String> texts) {
        // ❌ 慢：逐条 Embedding
        // List<float[]> slow = texts.stream()
        //     .map(embeddingModel::embed)
        //     .toList();

        // ✅ 快：批量 Embedding（一次 API 调用）
        return embeddingModel.embed(texts);
    }

    /**
     * 写入向量库：VectorStore.add 内部调用注入的 EmbeddingModel 批量向量化，
     * 无需手动给 Document 设置向量（Spring AI 2.0 的 Document 不持有 embedding 字段）。
     */
    public void index(List<Document> docs) {
        vectorStore.add(docs);
    }
}
```

**方法规格 · `EmbeddingModel` 全部方法**（javap 实证：spring-ai-model-2.0.0，`org.springframework.ai.embedding.EmbeddingModel`）——批量化优化的主角，注意哪些是 default、哪个方法不许覆盖：

| 方法 | 返回类型 | 语义 |
|------|---------|------|
| `embed(String text)` | `float[]` | 单条向量化（default）——上面注释里"❌ 慢"的逐条路径就是它 |
| `embed(List<String> texts)` | `List<float[]>` | **批量**向量化（default），一次 API 调用返回全部向量——本节优化点 |
| `embed(Document document)` | `float[]` | 对文档向量化（abstract，实现类决定是否利用文档元数据） |
| `embed(List<Document>, EmbeddingOptions, BatchingStrategy)` | `List<float[]>` | 带选项与分批策略的文档批量向量化（default） |
| `embedForResponse(List<String>)` | `EmbeddingResponse` | 批量向量化并保留每个向量的索引元信息（default） |
| `dimensions()` | `int` | 向量维度，实现类通常缓存结果（default） |
| `call(EmbeddingRequest)` | `EmbeddingResponse` | 底层统一入口（abstract）——上面所有 default 方法最终都收口到这里 |

### 3.4 批量推理微批次器

对于需要聚合的独立请求，可以用微批次器在短时间窗口内收集请求后统一发送：

```java
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class MicroBatcher<T, R> {

    private final int batchSize;
    private final Duration batchWindow;
    private final Function<List<T>, List<R>> batchFunction;
    private final List<Map.Entry<T, CompletableFuture<R>>> pending = new ArrayList<>();
    private Instant lastFlush = Instant.now();

    public MicroBatcher(int batchSize, Duration batchWindow,
                        Function<List<T>, List<R>> batchFunction) {
        this.batchSize = batchSize;
        this.batchWindow = batchWindow;
        this.batchFunction = batchFunction;
    }

    /**
     * @param request 待批处理的请求
     * @return 由 flush 时统一完成的 Future
     */
    public synchronized CompletableFuture<R> submit(T request) {
        CompletableFuture<R> future = new CompletableFuture<>();
        pending.add(Map.entry(request, future));

        if (pending.size() >= batchSize) {
            flush();
        }
        return future;
    }

    @Scheduled(fixedDelay = 100)  // 每 100ms 检查一次
    public synchronized void flushIfTimeout() {
        if (!pending.isEmpty()
                && Duration.between(lastFlush, Instant.now()).compareTo(batchWindow) >= 0) {
            flush();
        }
    }

    private void flush() {
        if (pending.isEmpty()) {
            return;
        }
        List<T> requests = pending.stream().map(Map.Entry::getKey).toList();
        List<R> results = batchFunction.apply(requests);
        for (int i = 0; i < pending.size(); i++) {
            pending.get(i).getValue().complete(results.get(i));
        }
        pending.clear();
        lastFlush = Instant.now();
    }
}
```

**注解规格 · `@Scheduled` 全部属性**（javap 实证：spring-context-7.0.8，含各属性 AnnotationDefault 默认值）——微批次器的定时兜底靠它；注意 `@EnableScheduling` 是无属性的标记注解，缺了它 `@Scheduled` 不生效：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `fixedDelay` | long | `-1L`（未启用） | 上次执行**完成**到下次开始的固定间隔毫秒——批次器用它避免上批未消化又叠新批 |
| `fixedDelayString` | String | `""` | 同上，支持占位符配置化 |
| `fixedRate` | long | `-1L` | 上次**开始**到下次开始的固定间隔——批次堆积时会追赶执行 |
| `fixedRateString` | String | `""` | 同上，支持占位符 |
| `cron` | String | `""` | cron 表达式（6 域），[教程 15-架构师进阶/13-高级记忆架构] 的凌晨遗忘清理用它 |
| `zone` | String | `""`（取系统默认时区） | cron 的生效时区 |
| `initialDelay` / `initialDelayString` | long / String | `-1L` / `""` | 首次执行前的延迟（只配 fixedRate/fixedDelay 时有效） |
| `timeUnit` | `TimeUnit` | `TimeUnit.MILLISECONDS` | fixedDelay/fixedRate/initialDelay 的时间单位 |
| `scheduler` | String | `""` | 指定调度器 Bean 名，缺省用本地单线程默认调度器 |

> 约定：空串或 `-1` 都表示"该属性未启用"，同一时刻 `fixedRate`/`fixedDelay`/`cron` 只能生效一个。

> **权衡**：批量越大吞吐越高，但单请求延迟也越高。需要根据 SLA 调整 `batchWindow`（通常 50-200ms）。


## 4. 并行工具调用

### 4.1 串行 vs 并行

Agent 经常需要调用多个独立工具（查天气 + 查航班 + 查酒店）。串行调用会让延迟叠加。

先看串行调用——延迟逐段叠加：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    SE1["查天气 500ms"] --> SE2["查航班 800ms"] --> SE3["查酒店 600ms"]
    SE3 --> SET["总延迟：1900ms（求和）"]
    style SET fill:#ffcdd2
```

再看并行调用——延迟取最大值：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    PE1["查天气 500ms"] --> PET["总延迟：800ms（取最慢的那个）"]
    PE2["查航班 800ms"] --> PET
    PE3["查酒店 600ms"] --> PET
    style PET fill:#c8e6c9
```

两图对照：三个互不依赖的调用，串行求和（1900ms）、并行取最大（800ms）——**总延迟公式从"求和"变"取最大"**就是并行化的全部收益，前提是三路调用确实无依赖。

### 4.2 Java 代码：并行工具调用

```java
import java.util.concurrent.*;

@Service
public class ParallelToolExecutor {

    private final WeatherService weather;
    private final FlightService flights;
    private final HotelService hotels;

    public TravelInfo gatherAll(String city, String date) {
        // 三个工具调用完全独立，可以并行
        CompletableFuture<Weather> weatherFuture =
            CompletableFuture.supplyAsync(() -> weather.get(city, date));

        CompletableFuture<List<Flight>> flightFuture =
            CompletableFuture.supplyAsync(() -> flights.search(city, date));

        CompletableFuture<List<Hotel>> hotelFuture =
            CompletableFuture.supplyAsync(() -> hotels.search(city, date));

        // 等待全部完成
        CompletableFuture.allOf(weatherFuture, flightFuture, hotelFuture).join();

        return new TravelInfo(
            weatherFuture.join(),
            flightFuture.join(),
            hotelFuture.join()
        );
    }
}
```

### 4.3 超时保护

并行调用必须设置超时，防止某个慢工具拖垮整个请求：

```java
// 接上例：在 ParallelToolExecutor 类中新增的带超时方法
public TravelInfo gatherAllWithTimeout(String city, String date) throws InterruptedException {
    // 创建三个独立的工具调用任务
    CompletableFuture<Weather> weatherFuture =
        CompletableFuture.supplyAsync(() -> weather.get(city, date));
    CompletableFuture<List<Flight>> flightFuture =
        CompletableFuture.supplyAsync(() -> flights.search(city, date));
    CompletableFuture<List<Hotel>> hotelFuture =
        CompletableFuture.supplyAsync(() -> hotels.search(city, date));

    // 3 秒超时兜底：最多等 3 秒，超时则保留已完成的部分结果
    CompletableFuture<Void> all = CompletableFuture.allOf(
        weatherFuture, flightFuture, hotelFuture);
    try {
        all.get(3, TimeUnit.SECONDS);
    } catch (TimeoutException | ExecutionException e) {
        // 超时或失败：不中断已完成的任务，进入部分结果降级处理
    }

    // 已完成的任务取结果，未完成的用空值兜底
    return new TravelInfo(
        weatherFuture.isDone() ? weatherFuture.join() : null,
        flightFuture.isDone() ? flightFuture.join() : List.of(),
        hotelFuture.isDone() ? hotelFuture.join() : List.of()
    );
}
```


## 5. 流式 + 缓存：优化首字节延迟

### 5.1 流式输出

**首字节延迟（TTFT）** 是用户体验的关键指标。流式输出让用户在 LLM 生成第一个 Token 后就看到响应开始。

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatClient
    participant L as LLM

    Note over U,L: 非流式（等完整响应）
    U->>C: 提问
    C->>L: 请求
    Note over L: 生成完整响应...<br/>（3 秒）
    L-->>C: 完整响应
    C-->>U: 返回（用户等了 3 秒）

    Note over U,L: 流式（逐 Token 返回）
    U->>C: 提问
    C->>L: 请求
    L-->>C: Token 1（~500ms 后）
    C-->>U: 显示 Token 1
    L-->>C: Token 2
    C-->>U: 显示 Token 2
    Note over U: 用户 500ms 就看到响应开始
```

### 5.2 Spring AI 流式 API

```java
import reactor.core.publisher.Flux;

@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> chatStream(@RequestParam String question) {
    return chatClient.prompt()
        .user(question)
        .stream()
        .content();  // 返回 Flux<String>，逐 Token 推送
}
```

**方法规格 · `ChatClient.StreamResponseSpec`（流式出口）**（javap 实证：spring-ai-client-chat-2.0.0，`ChatClient` 的嵌套接口）——`.stream()` 后能接的出口只有三个：

| 方法 | 返回类型 | 语义 |
|------|---------|------|
| `content()` | `Flux<String>` | 只吐文本内容，逐 Token——前端 SSE 直出的首选 |
| `chatResponse()` | `Flux<ChatResponse>` | 吐完整响应分片，可读 metadata（usage、finishReason）——计费统计走它 |
| `chatClientResponse()` | `Flux<ChatClientResponse>` | 连 Advisor context 一起吐——需要在流式链路透传上下文时用 |

> **版本差异**：流式出口**没有 `entity()`**（结构化实体只在 `.call()` 出口提供，javap 实证）——流式场景要结构化结果，只能攒齐分片后自行反序列化。

### 5.3 流式 + Prompt Cache 组合

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 组合优化["流式 + Prompt Cache 的协同"]
        C1["Prompt Cache 降低<br/>首 Token 计算时间"]
        C2["流式输出让用户<br/>500ms 内看到响应"]
        C1 --> R1["TTFT 从 3s → 500ms"]
        C2 --> R2["感知延迟大幅降低"]
    end

    Note["两者叠加<br/>用户体验从'等 3 秒空白'<br/>变成'0.5 秒开始打字'"]

    style 组合优化 fill:#c8e6c9
```

### 5.4 TTFT 的分解与四个优化位

"首字节延迟"不是单一等待，优化前先拆开——**TTFT = 排队 + 预填充 + 解码首步**，三段的主宰者不同，乱枪打靶是 TTFT 调优最常见的浪费：

| 段 | 发生在哪 | 主宰因素 | 对应优化位 |
|----|---------|---------|-----------|
| **排队** | 网关/供应商负载侧 | 并发量 × 上游配额 | 优化位 ①③ |
| **预填充（prefill）** | 供应商计算侧：把输入 token 全部算一遍 KV | **输入长度 + 缓存命中** | 优化位 ②④ |
| **解码首步** | 供应商计算侧：吐第一个输出 token | 模型本身（基本动不了） | 基本无解，别在这浪费精力 |

**四个优化位**，按投入产出排序：

1. **前缀稳定性纪律**（零成本，收益最大）——Prompt Cache 命中的前提是前缀逐字节一致。三类常见写法悄悄毁掉缓存：请求开头放时间戳/随机 request ID、用户画像等易变内容排在 system 前段、多 A/B 模板把公共段拆散。纪律一句话：**静态内容（角色设定/工具 Schema/公共规则）按稳定序前置，动态内容（用户输入/检索结果/时间）一律后置**——机制详解见 [教程 15-架构师进阶/02-Prompt缓存与KVCache]，缓存友好层序的完整设计见 [教程 15-架构师进阶/00-上下文工程 §8.5]
2. **输入瘦身**——prefill 时间与输入 token 成正比，上下文里的死重量（过期检索块、重复工具 Schema、冗余历史）都在为 TTFT 付费。压缩手段正本见 [教程 15-架构师进阶/00-上下文工程 §4]
3. **排队治理**——并发冲高时 TTFT 的 P99 会数倍于 P50，根源在排队而不是计算。网关侧并发上限 + 排队时长单独打点（排队耗时与上游耗时分不开的监控等于没有监控，见 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]）
4. **暖机**——本地推理（vLLM/自托管）场景的首请求常含编译/显存分配冷启动，上线前置预热流量；供应商侧则选区域就近 + 保留吞吐承诺（[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划]）

**症状速查**：TTFT 突增时按序排查——P50 与 P99 一起涨（上游容量/限流）→ 只 P99 涨（排队，看并发曲线）→ 缓慢爬升（缓存命中率衰减，查前缀是否被"动态内容前置"污染）→ 换模型档位后突增（新档位 prefill 单价不同，重新校准预算）。


## 6. Token 效率优化

Token = 成本 + 延迟。**Token 越少，越快越省。**

### 6.1 Prompt 压缩

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 压缩策略["Prompt 压缩三种策略"]
        P1["精简措辞<br/>去掉冗余描述"]
        P2["结构化输出<br/>用 JSON / 表格替代散文"]
        P3["上下文裁剪<br/>只保留必要历史"]
    end

    style 压缩策略 fill:#e8f5e9
```

**压缩前（冗长）：**
```
请你作为一个专业的客服代表，根据用户提供的信息，为用户查询其订单状态。
在查询过程中，请确保准确无误地获取订单号，并返回详细的物流信息。
如果订单不存在，请礼貌地告知用户可能的原因。
```
**压缩后（精简）：**
```
查询订单状态。输入：订单号。输出：物流详情或"订单不存在"。
```

Token 减少 70%，效果几乎不变。

### 6.2 结构化输出精简

让 LLM 输出结构化格式（如 JSON），比自然语言更紧凑、解析更快：

```java
// ❌ 自然语言输出（冗长且解析困难）
// "根据查询结果，您的订单 ORD-12345 当前状态为已发货，
//  预计 2026 年 8 月 15 日送达，物流单号 SF1234567890。"

// ✅ 结构化输出（紧凑且解析容易）
record OrderStatus(String orderId, String status, String eta, String trackingNo) {}

OrderStatus result = chatClient.prompt()
    .user("查订单 ORD-12345 的状态")
    .call()
    .entity(OrderStatus.class);  // 直接反序列化为对象
```

**方法规格 · `ChatClient.CallResponseSpec.entity()` 重载族**（javap 实证：spring-ai-client-chat-2.0.0）——上面 `.entity(OrderStatus.class)` 是六重载之一：

| 重载 | 参数 | 适用场景 |
|------|------|---------|
| `entity(Class<T>)` | 目标类型 | 最常用，字段名与 JSON 对齐即可——本节示例 |
| `entity(Class<T>, Consumer<EntityParamSpec>)` | 类型 + 参数 spec | 目标类型带泛型字段需要辅助说明 |
| `entity(ParameterizedTypeReference<T>)` | 类型引用 | `List<OrderStatus>` 这类泛型集合 |
| `entity(ParameterizedTypeReference<T>, Consumer<EntityParamSpec>)` | 类型引用 + spec | 泛型集合 + 辅助说明 |
| `entity(StructuredOutputConverter<T>)` / `entity(StructuredOutputConverter<T>, Consumer<EntityParamSpec>)` | 自定义转换器 | 完全接管"格式指令 + 解析" |
| 非 entity 出口 | `content()` / `chatResponse()` / `chatClientResponse()` / `responseEntity(...)` 六重载 | 分别取纯文本 / 带元数据 / 带 Advisor 上下文 / "响应+实体"组合 |

### 6.3 模型降级

不是所有任务都需要最强模型。简单任务用小模型可以降低成本和延迟 5-10 倍。

```java
@Service
public class ModelTierRouter {

    private final ChatModel strongModel;  // 如 deepseek-reasoner（R1）
    private final ChatModel fastModel;    // 如 deepseek-chat（V3）

    public String answer(String question) {
        if (isSimpleQuestion(question)) {
            return fastModel.call(question);   // 快且便宜
        } else {
            return strongModel.call(question); // 强但慢贵
        }
    }

    private boolean isSimpleQuestion(String q) {
        return q.length() < 50 && !q.contains("对比") && !q.contains("分析");
    }
}
```

| 任务类型 | 推荐模型档位 | 成本 | 延迟 |
|---------|------------|------|------|
| 意图分类 / 路由 | 小模型 | $ | 极低 |
| 简单 FAQ | 小模型 | $ | 低 |
| 多跳推理 / 分析 | 大模型 | $$$ | 高 |
| 复杂代码生成 | 大模型 | $$$$ | 高 |
| 输出摘要 / 格式化 | 小模型 | $ | 低 |

> **经验**：80% 的请求可以用小模型处理，只有 20% 需要大模型。综合成本可降低 60%+。


## 7. Java 21 虚拟线程

### 7.1 为什么虚拟线程适合 Agent

Agent 应用是典型的 **I/O 密集型**场景——大量时间花在等 LLM 响应、等工具 API 返回。传统平台线程（OS 线程）在 I/O 等待时会阻塞，浪费资源。

平台线程与虚拟线程的关键差异（表格即容量账）：

| 维度 | ❌ 平台线程（OS 线程） | ✅ Java 21 虚拟线程 |
|------|---------------------|-------------------|
| 单线程成本 | ~1MB 栈空间 | ~KB 级 |
| I/O 等待行为 | 阻塞挂起，线程被占用 | yield 让出，不阻塞载体线程 |
| 数量上限 | 线程池受限，通常 200-500 | 可创建数百万个 |
| Agent 场景结论 | 并发上限 ~500，不够用 | 并发上限 ~百万级，绰绰有余 |

最后一行的差距就是本节的结论：Agent 的负载画像（大量并发的 LLM/工具 I/O 等待）正好踩在平台线程的死穴上——虚拟线程让"同步阻塞代码风格"也能扛住 Agent 并发（机理详见 [教程 02-Java21语言基座/02-虚拟线程]）。

### 7.2 启用虚拟线程

Spring Boot 4.1 + Java 21 只需一行配置即可启用虚拟线程：

```yaml
# application.yml
spring:
  threads:
    virtual:
      enabled: true   # 一行开启虚拟线程
```

**配置键规格 · 虚拟线程开关**（实证：spring-boot-4.1.0，`org.springframework.boot.thread.Threading$VIRTUAL.isActive` 字节码读取该键）：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `spring.threads.virtual.enabled` | boolean | `false` | 置 `true` 后 `Threading.VIRTUAL` 生效，`@ConditionalOnThreading(Threading.VIRTUAL)` 的自动装配（Tomcat 请求处理等）切换到虚拟线程 |

开启后，Spring MVC（Servlet 容器如 Tomcat）的请求处理会自动使用虚拟线程。**本项目是 WebFlux（响应式事件循环），请求处理本身不走虚拟线程**——虚拟线程的价值在于承载 Agent 流程中的阻塞式调用（JDBC 查询、同步工具 SDK、LLM 同步客户端），让它们运行在独立执行器上而不阻塞事件循环。Agent 场景大量"等 LLM / 等工具 API 返回"的 I/O 等待正是虚拟线程的理想场景。

### 7.3 在 Agent 并发中的应用

```java
@Service
public class VirtualThreadAgentService {

    // Java 21 中直接用 Thread.startVirtualThread 创建虚拟线程
    public List<ToolResult> callToolsParallel(List<ToolCall> calls) throws InterruptedException {
        List<ToolResult> results = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();

        for (ToolCall call : calls) {
            Thread vt = Thread.startVirtualThread(() -> {
                ToolResult result = executeTool(call);
                results.add(result);
            });
            threads.add(vt);
        }

        // 等待所有虚拟线程完成
        for (Thread t : threads) {
            t.join();
        }
        return results;
    }

    // 或者用新式的 StructuredTaskScope（Java 21 预览特性）
    public List<ToolResult> callToolsWithStructured(List<ToolCall> calls)
            throws InterruptedException {
        try (var scope = new StructuredTaskScope.ShutdownOnFailure()) {
            List<StructuredTaskScope.Subtask<ToolResult>> subtasks = calls.stream()
                .map(call -> scope.fork(() -> executeTool(call)))
                .toList();

            scope.join();           // 等待全部完成
            scope.throwIfFailed();  // 任一失败则抛出

            return subtasks.stream()
                .map(StructuredTaskScope.Subtask::get)
                .toList();
        }
    }
}
```

### 7.4 虚拟线程的注意事项

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 注意事项["虚拟线程的三条铁律"]
        N1["不要池化<br/>虚拟线程用完即弃<br/>用 Thread.startVirtualThread"]
        N2["避免 synchronized 块<br/>会 pin 载体线程<br/>改用 ReentrantLock"]
        N3["不要用于 CPU 密集型<br/>虚拟线程优势在 I/O<br/>CPU 任务用平台线程"]
    end

    style 注意事项 fill:#fff9c4
```

| 坑 | 原因 | 解决方案 |
|----|------|---------|
| `synchronized` 导致 pin | synchronized 持有载体线程 | 改用 `ReentrantLock` |
| `ThreadLocal` 滥用 | 每个虚拟线程独立 ThreadLocal | 用 Scoped Values |
| CPU 密集任务 | 虚拟线程无优势 | 用平台线程池 |


## 8. 完整优化案例

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 优化前后["Agent 请求优化前后对比"]
        BEFORE["优化前<br/>延迟 8s / 成本 $0.05"]
        AFTER["优化后<br/>延迟 2.5s / 成本 $0.015"]
    end

    BEFORE --> B1["串行工具调用"]
    BEFORE --> B2["无 Prompt Cache"]
    BEFORE --> B3["大模型处理所有请求"]
    BEFORE --> B4["平台线程"]

    AFTER --> A1["并行工具 + 虚拟线程"]
    AFTER --> A2["Prompt Cache 命中"]
    AFTER --> A3["小模型处理 80% 请求"]
    AFTER --> A4["Prompt 压缩"]

    style BEFORE fill:#ffcdd2
    style AFTER fill:#c8e6c9
```

| 优化项 | 延迟降幅 | 成本降幅 |
|--------|---------|---------|
| 并行工具调用 | -40% | 0% |
| Prompt Cache | -30%（TTFT） | -25% |
| 模型降级 | -20% | -60% |
| Prompt 压缩 | -10% | -15% |
| 流式输出 | -80%（感知 TTFT） | 0% |
| 虚拟线程 | +300%（QPS） | 0% |


## 9. 适用场景与不适用场景

### ✅ 适用场景

- 大规模生产 Agent（高 QPS）
- 实时对话产品（低延迟要求）
- 多用户并发场景
- 成本敏感的 SaaS 产品

### ❌ 不适用场景

- 原型阶段（先功能正确再优化）
- 单用户低频使用（优化收益不大）
- CPU 密集型 AI 任务（如本地模型推理）
- 严格顺序依赖的流程（无法并行）


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **三大瓶颈** | LLM 推理延迟、Token 成本、工具 I/O |
| **批量推理** | 多请求合并，摊薄固定开销 |
| **并行工具** | 独立工具同时调用，取最大延迟 |
| **流式 + 缓存** | Prompt Cache 降 TTFT + 流式输出降感知延迟 |
| **Token 优化** | Prompt 压缩 + 结构化输出 + 模型降级 |
| **虚拟线程** | Java 21 轻量级并发，Agent I/O 密集场景的理想选择 |
| **模型降级** | 80% 请求用小模型，成本降 60%+ |

### 合上书自测

1. `EmbeddingModel.embed(String)` 与 `embed(List<String>)` 的成本差异来自哪里？`embed(Document)` 为什么是 abstract 而其余是 default？
2. 微批次器的 `@Scheduled(fixedDelay = 100)` 里，`fixedDelay` 与 `fixedRate` 的语义差异是什么？为什么批次器场景必须用前者？`@Scheduled` 缺了哪个标记注解会完全不生效？
3. `.stream()` 出口为什么没有 `entity()`？需要流式 + 结构化结果时你的兜底方案是什么？
4. `join()` 与 `get(3, TimeUnit.SECONDS)` 在超时与受检异常上的差异是什么？并行工具调用的部分结果降级为什么不能用 `join()` 裸等？
5. `spring.threads.virtual.enabled` 在本项目 WebFlux 架构下改变了什么、不改变什么？虚拟线程的价值落点在哪类调用上？
6. 模型降级路由 `strongModel.call(question)` 里 `call(String)` 是 `ChatModel` 的哪个方法形态？它和 `call(Prompt)` 谁是 abstract？

**下一篇**：[13-高级记忆架构](13-高级记忆架构.md) — 三层记忆、语义 vs 情景记忆、记忆演化与衰减。


> **前置回顾**：[00-上下文工程](00-上下文工程.md)讲了 Token 预算分配——本章的 Token 效率优化是其延伸实践。
> **工作流**：并行工具调用在工作流编排中的应用，详见 [教程 15-架构师进阶/09-Agent工作流编排](09-Agent工作流编排.md)。
> **评估**：优化效果需要量化评估，详见 [教程 15-架构师进阶/10-自我反思与Agent评估](10-自我反思与Agent评估.md)。
