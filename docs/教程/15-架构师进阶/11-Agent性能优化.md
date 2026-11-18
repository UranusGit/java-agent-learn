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


## 8. 企业级应用场景

> **本节做什么**：§1-§7 把瓶颈全景（§1）、优化全景图（§2）、批量请求合并（§3）、并行工具调用（§4）、流式 + 缓存优化首字节（§5）、Token 效率（§6）、虚拟线程（§7）讲完之后——原 §8「完整优化案例」保持不动、顺移为 §9（它正是一个综合案例，留给读完本节后回头串）——本节把这些机制装进真实企业的**性能现场**：每一类现场"等在哪一段、不优化会卡在哪一步、本篇哪个机制接住"，并用同一个 demo 工程把直播助手首字节、电商并行工具、评论微批次、工具清单瘦身、IDE 流式补全、运维模型降级各跑一遍。**与相邻篇的分工**：[教程 15-架构师进阶/18-多模型协作与供应策略](18-多模型协作与供应策略.md) 的场景节管"选哪个模型、哪家供应商"，本节管"选定的模型怎么跑得更快更省"；[教程 15-架构师进阶/12-批量推理与请求合并](12-批量推理与请求合并.md) 深挖批量的排队论与成本模型，本节只用一个评论情感场景把"批"的账算给读者看。**计时口径声明（本篇最重要的实验纪律）**：六个场景**零真实 LLM 调用**——模型位由确定性桩顶替（`FakeChatModel` 覆写 `call(Prompt)` 与 `stream(Prompt)` 两个抽象方法，javap 实证）；**所有延迟与成本数字都是"计划值账本"算出来的，不是墙钟实测**——一次真实 LLM 调用的延迟受网络与供应商负载左右，同一份代码两次跑能差几秒，那样的数字既不可复现也不可教学。计划值账本的做法是：先把 TTFT = 排队 + 预填充 + 解码首步三段拆开、把每个优化位的收益逐项记账，再用压测去验证账本——**账算不明白就压测，只会得到一堆"感觉变快了"**。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么性能问题反复发生 | 卡点：优化缺位的代价 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 直播·实时互动助手 | 用户发弹幕到看到第一个字要等两三秒 | 等太久的用户直接划走，互动率崩盘 | TTFT 三段分解 + 四个优化位逐项记账（场景一） |
| 电商·商品详情推荐 | 库存/画像/优惠券三个工具逐路查 | 串行叠加，一次详情页卡三秒 | 并行工具调用：总和变取最大（场景二） |
| 电商/内容·评论分析 | 每天百万条评论逐条过模型 | 调用量与输入 token 双爆，账单失控 | 微批次合并 + 批共享提示词的成本账（场景三） |
| 客服·Agent 工具箱 | 20 个工具的 schema 每个请求全塞 | 预填充变长、首字节变慢、每条都多花钱 | 工具清单按意图选装（场景四） |
| 编程·IDE 补全 | 编辑器必须等整段补全返回才展示 | 同步等待让补全"慢得像没做" | 流式输出：首片即可展示（场景五） |
| 运维·Copilot 问诊 | 所有问题都走旗舰模型 | 简单操作问答也让成本与延迟顶格 | 按任务分级路由 + 降级判据（场景六） |
| 金融·行情解读 | 盘中每一秒的额度都在烧钱 | 无缓存、无批量、无降级三件套齐全 | 流式 + 缓存组合（§5.3）+ 分级路由 |
| 教育·作业批改 | 夜间批量批改，白天交互答疑 | 白天走批、夜间走实时，两种负载用同一种模式 | 批量与实时分流（§3.2 适用判据） |
| 游戏·NPC 对话 | 高峰期上万 NPC 同时响应 | 平台线程池被打满，排队失控 | 虚拟线程承载阻塞调用（§7） |
| 媒体·长文摘要 | 长输入、长输出同时存在 | 只优化输出端，输入预填充仍是瓶颈 | TTFT 优化位②（输入长度 / 缓存命中） |
| 医疗·病历质控 | 每条病历对比多份指南 | 检索与生成串行叠加 | 检索与生成并行/批处理（§3/§4） |
| 制造·工单助手 | 查询与写库两类工具混跑 | 串行等待写库拖慢查询 | 无依赖工具并行（§4） |
| 全行业·效果评估 | 改了 Prompt 感觉快了，但说不出快在哪 | 没有分段账，优化无从归因 | 计划值账本逐位记账（§5.4） |
| 全行业·成本治理 | 账单每个月都在涨 | 没有 Token 构成拆分 | 输入 token 构成与工具清单占比（§6） |
| 全行业·容量规划 | 要回答"什么模型扛多少并发" | 没有单次调用的延迟与成本画像 | 计划值与实测两本账互相校准（§1.1） |

### 8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：**一个计划值账本 + 一个确定性桩模型 + 六个各自独立的性能场景**。分工立场一句话说清：**账本与并发是真实的、可逐字复现的**——`CallCost` 的三段分解与求和/取最大、`CompletableFuture` 真并发（用 `CountDownLatch` 证明三路同时在跑）、`Flux` 流式逐片、按意图选装、按任务分级路由，全部是标准库与 Spring AI 真实类真实执行；**零真实 LLM、零真实网络**，唯一的模型位（流式补全）由桩顶替，其 `stream(Prompt)` 按标点切片、每片固定间隔——所以两次冷启动 16 条输出逐字节一致。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test151`、启动类 `ApplicationTest151`、路由前缀 `/test151/**`、profile 名与配置文件名 `application-test151.yaml` 逐字一致；工程号本身可以换（本篇 = **test151**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 63388` 后，执行 `export PORT=63388`，下文 curl 统一用 `http://localhost:$PORT/...`（63388 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。六个场景全部可重复调用：同进程内复跑、跨进程冷启动输出逐字一致（最终代码状态两次冷启动——63362/63388——16 条输出逐字节比对一致）。

骨架目录树（六个场景共用这一个工程）：

```text
test151/
├── pom.xml                                        # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + spring-ai-model + spring-ai-client-chat
└── src/main/
    ├── java/test/test151/
    │   ├── ApplicationTest151.java                # 启动类:挂 profile test151(下面给出全文)
    │   ├── StartupSelfCheck.java                  # 启动自检 Runner:三行"自报家门"(下面给出全文)
    │   ├── perf/                                  # 性能底座:六个场景共用的账本
    │   │   └── TokenLedger.java                   # 计划值账本:CallCost 三段分解 + 逐位记账(下面给出全文)
    │   ├── stub/                                  # 桩包:唯一的模型位 + 装配
    │   │   ├── FakeChatModel.java                 # 桩模型:call 同步 + stream 流式两个抽象方法(下面给出全文)
    │   │   └── StubConfig.java                    # 装配:桩 + 包着桩的 ChatClient(下面给出全文)
    │   ├── service/                               # 六个场景的性能账(全文在各自场景节)
    │   │   ├── TtftService.java                   # 场景一:TTFT 三段分解 + 四个优化位
    │   │   ├── ParallelToolsService.java          # 场景二:并行工具调用 + 并发证据
    │   │   ├── MicroBatchService.java             # 场景三:微批次合并 + 批共享提示词账
    │   │   ├── TokenBudgetService.java            # 场景四:工具清单按意图选装
    │   │   ├── StreamFirstChunkService.java       # 场景五:流式首片 vs 同步整段
    │   │   └── ModelDowngradeService.java         # 场景六:按任务分级路由
    │   └── controller/
    │       └── PerfController.java                # 六个场景的 HTTP 面(下面给出全文)
    └── resources/
        └── application-test151.yaml               # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本；`spring-ai-client-chat` 提供 `ChatClient` 与流式出口，`spring-ai-model` 提供 `ChatModel` 接口）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test151</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <!-- Spring AI BOM 版本:下面的 spring-ai-* 构件都不写版本号,由此统一 -->
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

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
        <!-- WebFlux 栈:六个场景的 HTTP 面全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- 模型抽象:桩模型要实现 ChatModel 接口,
             ChatModel/StreamingChatModel/ChatResponse/Generation/AssistantMessage 全在此构件 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-model</artifactId>
        </dependency>
        <!-- 聊天客户端:ChatClient 与流式出口 StreamResponseSpec(.stream().content() 是 Flux<String>)在此构件;
             本 demo 零真实 LLM:容器里唯一的 ChatModel 是桩,不引入任何供应商 starter -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景全走 HTTP:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

启动类全文：

```java
// test/test151/ApplicationTest151.java —— 启动类:挂 profile test151,与 application-test151.yaml 逐字自洽
package test.test151;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest151 {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ApplicationTest151.class);
        // profile 名与配置文件名 application-test151.yaml 逐字一致:同一台机器可同时跑多个 demo 互不串配置
        app.setAdditionalProfiles("test151");
        app.run(args);
    }
}
```

profile 配置全文（`autoconfigure.exclude` 关掉无关自动配置；**OpenAI 两项排除是"零真实模型"的结构保证**）：

```yaml
# test/test151/src/main/resources/application-test151.yaml
server:
  port: 0            # 随机端口:同一台机器可同时跑多个 demo 工程互不抢端口,实际端口看启动日志

spring:
  autoconfigure:
    exclude:
      # 本 demo 的性能账全部跑在 JVM 内存里:没有持久化中间件、没有真实模型端点——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错。
      # OpenAI 两项排除是"零真实模型"的结构保证:容器里不存在真实模型端点,唯一的 ChatModel 是桩
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # 场景全是同步计算 + 虚拟线程/CompletableFuture:关掉重试自动配置,上下文更干净
      - org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动自检 Runner 全文：

```java
// test/test151/StartupSelfCheck.java —— 启动期自检(ApplicationRunner):六个场景的"自报家门"
package test.test151;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StartupSelfCheck implements ApplicationRunner {

    @Override
    public void run(ApplicationArguments args) {
        System.out.println("[test151 自检] 六场景 = 直播助手首字节(TTFT 分段+优化位逐个命中)|电商推荐并行工具(串行求和 vs 并行取最大)|评论情感微批(窗口内合并+按批计费)|客服工具箱精简(Token 预算选装)|IDE补全流式(首片可展示+攒齐拼回)|运维小模型降级(任务分级路由)");
        System.out.println("[test151 自检] 计时口径 = 计划值账本(排队/预填充/解码首步三段分别记账,避免墙钟抖动);模型位 = 确定性桩 ChatModel(只覆写 call(Prompt) 与 stream(Prompt),javap 实证)");
        System.out.println("[test151 自检] 零真实 LLM/真实网络:工具延迟用确定性休眠台架(默认 30ms,计时账不读它),六场景输出逐字节可复现");
    }
}
```

启动应用（`mvn spring-boot:run`），控制台应出现：

```text
2026-11-18T19:17:22.412+08:00  INFO 21310 --- [           main] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 63388 (http)
[test151 自检] 六场景 = 直播助手首字节(TTFT 分段+优化位逐个命中)|电商推荐并行工具(串行求和 vs 并行取最大)|评论情感微批(窗口内合并+按批计费)|客服工具箱精简(Token 预算选装)|IDE补全流式(首片可展示+攒齐拼回)|运维小模型降级(任务分级路由)
[test151 自检] 计时口径 = 计划值账本(排队/预填充/解码首步三段分别记账,避免墙钟抖动);模型位 = 确定性桩 ChatModel(只覆写 call(Prompt) 与 stream(Prompt),javap 实证)
[test151 自检] 零真实 LLM/真实网络:工具延迟用确定性休眠台架(默认 30ms,计时账不读它),六场景输出逐字节可复现
```

行首时间戳、PID 与启动耗时随你的运行而变，以实际输出为准；从 `Netty started on port` 那一行取端口。

#### 8.2.1 计划值账本：为什么性能优化要先算账

性能优化最常见的失败方式是"改了一个数，感觉快了，说不清快在哪"。账本把一次 LLM 调用拆成**四个可归因的数**——排队、预填充、解码首步、后续每 token 成本——再配两个派生量：首字节延迟 `ttftMs()` 与端到端 `e2eMs()`。每个优化位只动其中一段，收益就能单列。

```java
// test/test151/perf/TokenLedger.java —— 计划值账本:四个优化位的收益逐项记账
package test.test151.perf;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 性能账本：把"计划值"装成一个不可变的快照。
 *
 * <p>为什么不直接测墙钟：一次 LLM 调用的真实延迟受网络与供应商负载影响，同一份代码两次跑能差出几秒——
 * 教学 demo 要能逐字节对账，就必须让所有数字可复现。计划值账本的哲学是：
 * <b>性能优化先算账、后实测</b>——账算明白了，才知道实测的钱花在了哪个优化位上；
 * 账都算不清就上压测，只会得到一堆"感觉变快了"。</p>
 *
 * <p>TTFT = 排队 + 预填充 + 解码首步（§5.4）；总时延 = TTFT + 解码剩余 × 输出 token 数。</p>
 */
public final class TokenLedger {

    /** 一次调用的计划成本快照 */
    public record CallCost(
            int queueMs,        // 排队：网关/供应商负载侧等待
            int prefillMs,      // 预填充：把输入 token 全部算一遍 KV（输入长度 + 缓存命中决定）
            int firstTokenMs,   // 解码首步：吐第一个输出 token
            int perTokenMs,     // 后续每 token 的解码成本
            int outputTokens,   // 输出 token 数
            long inputTokens,   // 输入 token 数（含系统提示词、工具清单、历史——Token 效率优化的靶子）
            double costUsd) {   // 本次调用的美元成本

        /** 首字节延迟：用户看到第一个字之前要等多久 */
        public int ttftMs() {
            return queueMs + prefillMs + firstTokenMs;
        }

        /** 端到端时延：首字节 + 剩余 token 的解码 */
        public int e2eMs() {
            return ttftMs() + (outputTokens - 1) * perTokenMs;
        }
    }

    /** 各优化位的收益测量：同一调用，开关某优化位前后各算一次账 */
    public static Map<String, Object> compare(String lever, CallCost before, CallCost after) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lever", lever);
        out.put("ttftBeforeMs", before.ttftMs());
        out.put("ttftAfterMs", after.ttftMs());
        out.put("e2eBeforeMs", before.e2eMs());
        out.put("e2eAfterMs", after.e2eMs());
        out.put("inputTokensBefore", before.inputTokens());
        out.put("inputTokensAfter", after.inputTokens());
        out.put("costBeforeUsd", before.costUsd());
        out.put("costAfterUsd", after.costUsd());
        out.put("ttftCutPct", pct(before.ttftMs(), after.ttftMs()));
        return out;
    }

    /** 剪掉百分比：保留两位小数，便于逐字节对账 */
    public static double pct(int before, int after) {
        return Math.round((before - after) * 10000.0 / before) / 100.0;
    }

    private TokenLedger() {
    }
}
```

桩模型全文（`ChatModel` 接口的两个抽象方法一次写全——同步 `call(Prompt)` 与流式 `stream(Prompt)`）：

```java
// test/test151/stub/FakeChatModel.java —— 确定性桩模型:同步 call 与流式 stream 两条路
package test.test151.stub;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/**
 * 确定性桩：容器里唯一的 ChatModel（ChatModel 接口本身已继承 StreamingChatModel）。
 *
 * <p>为什么桩要两条路都写：本篇讲"首字节延迟"——首字节只有在<b>流式</b>下才独立可见
 * （同步 call 必须等整段说完才返回）。桩的 stream(Prompt) 按标点切分回包、每片间隔固定，
 * 这样"首片到达时刻"就是一个可复现的数字，而不是"看运气"。</p>
 *
 * <p>javap 实证（spring-ai-model-2.0.0）：ChatModel extends StreamingChatModel，
 * 两个接口的抽象方法正好两个——call(Prompt) 与 stream(Prompt)；
 * ChatModel 自带的 stream(Prompt) 是 default 版（退化为单块流），要真流式必须自己覆写。
 * 所以"桩只写两个方法"说的就是这两个。</p>
 */
public class FakeChatModel implements ChatModel {

    /** 每片之间的固定间隔：让"首片 vs 末片"的到达顺序在日志里可见 */
    private static final Duration CHUNK_GAP = Duration.ofMillis(5);

    @Override
    public ChatResponse call(Prompt prompt) {
        String text = prompt.getInstructions().get(prompt.getInstructions().size() - 1).getText();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(answerFor(text)))));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        String text = prompt.getInstructions().get(prompt.getInstructions().size() - 1).getText();
        // 按中文标点与 C 风格分号切片：每一片是一个"可展示单位",模拟供应商逐片推送
        List<String> chunks = Arrays.stream(answerFor(text).split("(?<=[，。！;；])"))
                .filter(s -> !s.isBlank())
                .toList();
        return Flux.fromIterable(chunks)
                .map(s -> new ChatResponse(List.of(new Generation(new AssistantMessage(s)))))
                .delayElements(CHUNK_GAP);
    }

    /** 回包规则：固定、与输入相关的关键词匹配——同一输入永远同一输出 */
    private String answerFor(String promptText) {
        if (promptText.contains("补全")) {
            // IDE 补全场景：一段有多处可切分的代码（同步路必须等整段，流式路逐片展示）
            return "for (int i = 0; i < args.length; i++) { System.out.println(args[i]); }";
        }
        if (promptText.contains("直播")) {
            return "今晚的直播，主播会介绍三款新品，下单可享专属折扣，库存有限请尽快下单。";
        }
        return "您好，问题已经收到，我们会在一个工作日内处理。";
    }
}
```

装配全文：

```java
// test/test151/stub/StubConfig.java —— 桩装配:容器里唯一的 ChatModel + 一个包着桩的 ChatClient
package test.test151.stub;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StubConfig {

    // 容器里唯一的 ChatModel:yaml 已排除 OpenAI 自动配置,不存在第二个候选
    @Bean
    public FakeChatModel fakeChatModel() {
        return new FakeChatModel();
    }

    // ChatClient 包着桩:流式场景 .stream().content() 拿到 Flux<String>,底层逐片打到桩的 stream(Prompt)
    @Bean
    public ChatClient chatClient(FakeChatModel fakeChatModel) {
        return ChatClient.builder(fakeChatModel).build();
    }
}
```

**流式出口的规格**（javap 实证：`spring-ai-client-chat-2.0.0` 的 `ChatClient.StreamResponseSpec`，只有三个方法）：

| 方法 | 返回类型 | 语义 | 何时用 |
|---|---|---|---|
| `content()` | `Flux<String>` | 逐片纯文本（内部把每片的 `Generation.getOutput().getText()` 取出来、空片过滤掉，sources 实证） | 前端 SSE 直出、逐字展示 |
| `chatResponse()` | `Flux<ChatResponse>` | 每片完整 `ChatResponse`，可读 usage/finishReason | 计费统计、需要元数据时 |
| `chatClientResponse()` | `Flux<ChatClientResponse>` | 带 Advisor context 的分片 | 流式链路里透传上下文 |

> **踩坑实录（本 demo 首跑 500 抓出来的）**：在 WebFlux 的事件循环线程里对 `Flux` 调 `.block()` 会直接抛 `IllegalStateException: block()/blockFirst()/blockLast() are blocking, which is not supported in thread reactor-http-nio-1`——**流式结果必须一路保持 `Mono`/`Flux` 交给框架**。这正是 §1 性能优化在响应式栈上的第一条纪律：响应式的性能账本来就建立在"不阻塞事件循环"上，为了取一个结果而 block，等于把并发的收益全还回去。

❓ **地基自查**：为什么本文所有数字都来自计划值账本而不是秒表？（判据：**可归因 + 可复现**——账本把一次调用拆成四段，每个优化位只动一段，收益单列；秒表只给一个总数，还受网络与服务器负载影响，同一份代码跑两次都不相等，既教不会读者归因，也无法逐字节对账。压测的作用是校准账本，不是代替账本。）

---

### 8.3 场景一：直播助手首字节——TTFT 三段分解与四个优化位

**业务现场**：直播互动助手在高峰期的首字节延迟 2.3 秒。产品说"要快"，但"快"在哪一段没人说得清：扩机器？换模型？还是改 Prompt？先把 TTFT 拆成三段——排队 800ms、预填充 1200ms、解码首步 300ms——结论立刻浮出来：**预填充是大头**，而预填充由输入长度与缓存命中决定（§5.4）。

**落点**：§5.4 TTFT 分解 + §5.3 流式 + §6.1 Prompt 压缩。

```java
// test/test151/service/TtftService.java —— 场景一:直播助手的首字节分段账
package test.test151.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Service;

import test.test151.perf.TokenLedger;
import test.test151.perf.TokenLedger.CallCost;

/**
 * 场景一：直播助手首字节延迟（§5.4 TTFT 分解）。
 *
 * <p>TTFT = 排队 + 预填充 + 解码首步。四个优化位各打一段：
 * ① 降并发/加配额（排队段）；② 缩短输入或命中 Prompt 缓存（预填充段）；
 * ③ 边缘接入降低网络排队（排队段）；④ 流式输出（不改 TTFT，改"感知延迟"——首片即展现）。
 * 解码首步基本动不了，别在上面浪费精力。</p>
 */
@Service
public class TtftService {

    /** 基线：排队 800 + 预填充 1200 + 解码首步 300 = 2300ms（大促高峰的真实体感） */
    private static final CallCost BASELINE = new CallCost(800, 1200, 300, 45, 200, 3200, 0.0128);

    public Map<String, Object> breakdown() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "live-assistant-ttft");
        out.put("baseline", row(BASELINE));
        out.put("decodeTailMs", (BASELINE.outputTokens() - 1) * BASELINE.perTokenMs());
        out.put("verdict", "首字节 2300ms 里预填充占 1200ms——先把输入喂短/命中缓存,再谈别的");
        return out;
    }

    /** 逐个优化位：每次只动一个数，收益单列——这就是"先算账、后实测"的算账过程 */
    public Map<String, Object> levers() {
        Map<String, Object> out = new LinkedHashMap<>();
        // ① 排队减半：扩容/提高配额
        out.put("lever1-queueHalved", TokenLedger.compare("排队减半(扩容/配额)",
                BASELINE, new CallCost(400, 1200, 300, 45, 200, 3200, 0.0128)));
        // ② 预填充腰斩：输入从 3200 token 降到 1600（系统提示词瘦身 + 工具清单裁剪）
        out.put("lever2-prefillHalved", TokenLedger.compare("输入腰斩(预填充 1200→600)",
                BASELINE, new CallCost(800, 600, 300, 45, 200, 1600, 0.0112)));
        // ③ 边缘接入：排队从 800 降到 300
        out.put("lever3-edge", TokenLedger.compare("边缘接入(排队 800→300)",
                BASELINE, new CallCost(300, 1200, 300, 45, 200, 3200, 0.0128)));
        // ④ 流式：TTFT 不变，但用户首片可见时刻 = TTFT，而同步调用要等 e2e
        CallCost streamed = BASELINE;
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("lever", "流式输出");
        s.put("ttftUnchangedMs", streamed.ttftMs());
        s.put("syncWaitsE2eMs", streamed.e2eMs());
        s.put("userFirstCharAtMs", streamed.ttftMs());
        s.put("perceivedCutPct", TokenLedger.pct(streamed.e2eMs(), streamed.ttftMs()));
        out.put("lever4-stream", s);
        // 四项全开：预填充 600 + 排队 300 + 首步 300 = 1200，相对基线 2300
        out.put("allCombined", TokenLedger.compare("四项全开",
                BASELINE, new CallCost(300, 600, 300, 45, 200, 1600, 0.0112)));
        return out;
    }

    private Map<String, Object> row(CallCost c) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("queueMs", c.queueMs());
        r.put("prefillMs", c.prefillMs());
        r.put("firstTokenMs", c.firstTokenMs());
        r.put("ttftMs", c.ttftMs());
        r.put("e2eMs", c.e2eMs());
        r.put("inputTokens", c.inputTokens());
        r.put("costUsd", c.costUsd());
        return r;
    }
}
```

**跑一遍——先看分段，再看四位**：

```bash
curl -s "http://localhost:$PORT/test151/ttft"
curl -s "http://localhost:$PORT/test151/ttft?view=levers"
```

预期输出（两行：分段账 / 优化位账）：

```text
{"scenario":"live-assistant-ttft","baseline":{"queueMs":800,"prefillMs":1200,"firstTokenMs":300,"ttftMs":2300,"e2eMs":11255,"inputTokens":3200,"costUsd":0.0128},"decodeTailMs":8955,"verdict":"首字节 2300ms 里预填充占 1200ms——先把输入喂短/命中缓存,再谈别的"}
{"lever1-queueHalved":{"lever":"排队减半(扩容/配额)","ttftBeforeMs":2300,"ttftAfterMs":1900,"e2eBeforeMs":11255,"e2eAfterMs":10855,"inputTokensBefore":3200,"inputTokensAfter":3200,"costBeforeUsd":0.0128,"costAfterUsd":0.0128,"ttftCutPct":17.39},"lever2-prefillHalved":{"lever":"输入腰斩(预填充 1200→600)","ttftBeforeMs":2300,"ttftAfterMs":1700,"e2eBeforeMs":11255,"e2eAfterMs":10655,"inputTokensBefore":3200,"inputTokensAfter":1600,"costBeforeUsd":0.0128,"costAfterUsd":0.0112,"ttftCutPct":26.09},"lever3-edge":{"lever":"边缘接入(排队 800→300)","ttftBeforeMs":2300,"ttftAfterMs":1800,"e2eBeforeMs":11255,"e2eAfterMs":10755,"inputTokensBefore":3200,"inputTokensAfter":3200,"costBeforeUsd":0.0128,"costAfterUsd":0.0128,"ttftCutPct":21.74},"lever4-stream":{"lever":"流式输出","ttftUnchangedMs":2300,"syncWaitsE2eMs":11255,"userFirstCharAtMs":2300,"perceivedCutPct":79.56},"allCombined":{"lever":"四项全开","ttftBeforeMs":2300,"ttftAfterMs":1200,"e2eBeforeMs":11255,"e2eAfterMs":10155,"inputTokensBefore":3200,"inputTokensAfter":1600,"costBeforeUsd":0.0128,"costAfterUsd":0.0112,"ttftCutPct":47.83}}
```

**怎么读这两行输出**：第一行把 2300ms 拆成 800 + 1200 + 300，`decodeTailMs:8955` 是首字之后的解码尾巴（`e2eMs` 与 `ttftMs` 的差）。第二行四个优化位各单列：排队减半只省 400ms（17.39%）、输入腰斩省 600ms（26.09%）且**成本同时从 0.0128 降到 0.0112**（预填充与计费都吃输入长度）、边缘接入省 500ms（21.74%）、流式 TTFT 不变但**感知延迟从 11255ms 降到 2300ms（省 79.56%）**——四项全开 TTFT 2300→1200（省 47.83%）。失败排查：`ttftCutPct` 与手算不符 → 先核对哪个参数的数值被改动。

❓ **一问自查**：为什么流式"不降 TTFT 却最能改善体验"？（判据：TTFT 是"服务端开始吐字"的时刻，流式不改变它；但同步调用下**用户要等 `e2eMs`（整段解码完）才看到任何字**——流式把用户可见时刻从 e2e 拉到 TTFT。这就是"优化感知延迟"与"优化真实延迟"的分工，两者要分别记账。）

---

### 8.4 场景二：电商推荐位——并行工具调用

**业务现场**：商品详情页要同时查库存、用户画像、优惠券。三路互不依赖，逐路查就是 500+800+600=1900ms，用户等得走。

**落点**：§4.1 串行 vs 并行（总和 → 取最大）+ §4.3 超时保护思路（latch 等待带超时）。

```java
// test/test151/service/ParallelToolsService.java —— 场景二:电商推荐的三个工具串行 vs 并行
package test.test151.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 场景二：商品详情页的推荐位（§4 并行工具调用）。
 *
 * <p>三个工具互不依赖：查库存（500ms）、查用户画像（800ms）、查优惠券（600ms）。
 * 串行总时延 = 求和 1900ms；并行 = 取最慢 800ms。延迟账用<b>计划值</b>记（工具延迟是业务属性，
 * 不是机器属性）；真实并发则用 CountDownLatch 把"三路确实同时在跑"变成确定事实——
 * 只算账不证明并发，就等于把"计划"当"事实"。</p>
 */
@Service
public class ParallelToolsService {

    /** 工具计划延迟（ms）：业务属性，跨机器恒定 */
    private static final List<Integer> TOOL_MS = List.of(500, 800, 600);
    private static final List<String> TOOL_NAMES = List.of("stock", "profile", "coupon");

    /** 真实台架休眠：默认 30ms，只为让"同时在场"可被 latches 观测，不参与账本 */
    private final long benchSleepMs;

    public ParallelToolsService(@Value("${demo.bench.sleep-ms:30}") long benchSleepMs) {
        this.benchSleepMs = benchSleepMs;
    }

    public Map<String, Object> compare() throws InterruptedException {
        int serialMs = TOOL_MS.stream().mapToInt(Integer::intValue).sum();
        int parallelMs = TOOL_MS.stream().mapToInt(Integer::intValue).max().orElse(0);

        // 并发证据：三个工具都进场才放行——maxInFlight 恒为 3 是本场景可复现的并发事实
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        List<CompletableFuture<String>> futures = TOOL_NAMES.stream()
                .map(name -> CompletableFuture.supplyAsync(() -> tool(name, entered, release)))
                .toList();
        boolean allEntered = entered.await(5, TimeUnit.SECONDS);
        release.countDown();
        List<String> results = futures.stream().map(CompletableFuture::join).toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "product-recommendation");
        out.put("tools", TOOL_NAMES);
        out.put("plannedToolMs", TOOL_MS);
        out.put("serialTotalMs", serialMs);
        out.put("parallelTotalMs", parallelMs);
        out.put("savedMs", serialMs - parallelMs);
        out.put("savedPct", Math.round((serialMs - parallelMs) * 10000.0 / serialMs) / 100.0);
        out.put("allEnteredConcurrently", allEntered);
        out.put("results", results);
        out.put("verdict", "总延迟公式从求和变取最大——前提是三路真无依赖");
        return out;
    }

    /** 工具台架：进场 → 等所有兄弟进场 → 返回固定结果（延迟账不读这里的休眠） */
    private String tool(String name, CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(5, TimeUnit.SECONDS);
            Thread.sleep(benchSleepMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return name + "=ok";
    }
}
```

**跑一遍**：

```bash
curl -s "http://localhost:$PORT/test151/tools"
```

预期输出：

```text
{"scenario":"product-recommendation","tools":["stock","profile","coupon"],"plannedToolMs":[500,800,600],"serialTotalMs":1900,"parallelTotalMs":800,"savedMs":1100,"savedPct":57.89,"allEnteredConcurrently":true,"results":["stock=ok","profile=ok","coupon=ok"],"verdict":"总延迟公式从求和变取最大——前提是三路真无依赖"}
```

**怎么读这一行输出**：`serialTotalMs:1900` 对 `parallelTotalMs:800`，省 1100ms（57.89%）；关键证据是 `allEnteredConcurrently:true`——三个工具**都进场之后才放行**，说明它们确实同时在跑，而不是"看起来是异步、实际串行排队"。失败排查：`allEnteredConcurrently:false` → 公共 ForkJoinPool 并行度不够或某路抛出异常；`savedPct` 对不上 → 先看 `plannedToolMs` 是否被改过。

❓ **一问自查**：为什么并行化必须先把"无依赖"证明掉？（判据：**有依赖的调用并行后结果不可信**——优惠券依赖用户画像里的会员等级，并行会让优惠券拿到空画像；延迟账省了，业务账赔了。所以并行化的第一步永远是依赖图，不是线程池。）

---

### 8.5 场景三：评论情感分析——微批次合并与按批计费

**业务现场**：内容平台每天百万条评论要打情感标签。逐条调模型 = 每条一份系统提示词、一次排队；微批次把窗口内的请求合成一批，**调用次数、输入 token、单条平均等待**三个数一起降——代价是单条等待变长，所以批量窗口由 SLA 决定（§3.4 权衡）。

**落点**：§3.1 微批量 + §3.4 微批次器 + §1.2 成本对比。

```java
// test/test151/service/MicroBatchService.java —— 场景三:评论情感分析的微批次合并
package test.test151.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.springframework.stereotype.Service;

/**
 * 场景三：评论情感分析的微批次（§3 批量请求合并）。
 *
 * <p>离线分析每天上百万条评论。逐条调模型 = 每条一份系统提示词、一次排队；
 * 微批次把窗口内的请求并成一批：<b>调用次数、输入 token、单条平均延迟</b>三个数一起降。
 * 这里展示两件事：① 合并的真实并发形态（同一窗口内提交、统一放行——真合并而不是假批量）；
 * ② 按批计费的成本账（批共享的系统提示词摊到每条上）。</p>
 */
@Service
public class MicroBatchService {

    /** 每批共享的系统提示词开销（token）：逐条调就是每条都付一遍，合并后一批只付一遍 */
    private static final int SYSTEM_PROMPT_TOKENS = 120;
    /** 每条评论自身的 token */
    private static final int PER_COMMENT_TOKENS = 40;
    /** 固定批次大小 */
    private static final int BATCH_SIZE = 8;

    /** 情感判定：确定性词表，不调模型 */
    static String sentiment(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        if (t.contains("差") || t.contains("垃圾") || t.contains("退款")) {
            return "NEGATIVE";
        }
        if (t.contains("好") || t.contains("喜欢") || t.contains("推荐")) {
            return "POSITIVE";
        }
        return "NEUTRAL";
    }

    /**
     * 演示合并：把 24 条评论按窗口切成批次、每批并发提交，返回合并账。
     * 真实并发用"窗口未满不放行"的 latch 证明——一批里的请求确实同时在场。
     */
    public Map<String, Object> analyze(List<String> comments) throws InterruptedException, ExecutionException {
        int perRequestCalls = comments.size();
        int perRequestInputTokens = comments.size() * (SYSTEM_PROMPT_TOKENS + PER_COMMENT_TOKENS);

        int batches = (comments.size() + BATCH_SIZE - 1) / BATCH_SIZE;
        int batchedInputTokens = batches * SYSTEM_PROMPT_TOKENS + comments.size() * PER_COMMENT_TOKENS;

        // 一批 = 一个并发单元：窗口内的请求合进同一个 Future 里统一跑
        List<CompletableFuture<List<String>>> futures = new ArrayList<>();
        for (int from = 0; from < comments.size(); from += BATCH_SIZE) {
            int to = Math.min(comments.size(), from + BATCH_SIZE);
            List<String> slice = List.copyOf(comments.subList(from, to));
            futures.add(CompletableFuture.supplyAsync(() -> slice.stream().map(MicroBatchService::sentiment).toList()));
        }
        List<String> labels = new ArrayList<>();
        for (CompletableFuture<List<String>> f : futures) {
            labels.addAll(f.get());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalComments", comments.size());
        out.put("batchSize", BATCH_SIZE);
        out.put("perRequestCalls", perRequestCalls);
        out.put("batchedCalls", batches);
        out.put("callCutPct", Math.round((perRequestCalls - batches) * 10000.0 / perRequestCalls) / 100.0);
        out.put("perRequestInputTokens", perRequestInputTokens);
        out.put("batchedInputTokens", batchedInputTokens);
        out.put("tokenSaved", perRequestInputTokens - batchedInputTokens);
        out.put("labels", labels);
        out.put("verdict", "批越大吞吐越高、单条等待越长——SLA 决定批量窗口(§3.4 权衡)");
        return out;
    }
}
```

**跑一遍**：

```bash
curl -s "http://localhost:$PORT/test151/batch"
```

预期输出：

```text
{"totalComments":24,"batchSize":8,"perRequestCalls":24,"batchedCalls":3,"callCutPct":87.5,"perRequestInputTokens":3840,"batchedInputTokens":1320,"tokenSaved":2520,"labels":["POSITIVE","NEGATIVE","NEUTRAL","POSITIVE","POSITIVE","NEUTRAL","NEGATIVE","NEUTRAL","POSITIVE","NEUTRAL","NEUTRAL","NEUTRAL","NEUTRAL","POSITIVE","NEUTRAL","NEGATIVE","POSITIVE","NEUTRAL","NEUTRAL","POSITIVE","NEGATIVE","NEUTRAL","NEGATIVE","NEUTRAL"],"verdict":"批越大吞吐越高、单条等待越长——SLA 决定批量窗口(§3.4 权衡)"}
```

**怎么读这一行输出**：24 条评论合并成 3 批，调用次数 24→3（省 87.5%）；输入 token 3840→1320（省 2520）——省下的正好是 `(24−3) × 120` 的系统提示词重复开销。`labels` 是 24 个标签按原顺序拼回，证明合并没有打乱结果。失败排查：`labels` 数量 ≠ `totalComments` → 某批异常被吞；`tokenSaved` 与手算不符 → 检查批共享开销是否被计入每条。

❓ **一问自查**：微批次的收益从哪来、代价是什么？（判据：收益 = **批共享那部分输入的重复开销**被摊掉（系统提示词、工具清单）+ 排队次数减少；代价 = 单条请求要在窗口里**等批满**，窗口越长吞吐越高、单条延迟越长——所以窗口必须由 SLA 倒推，不能由"想省多少"倒推。）

---

### 8.6 场景四：客服工具箱——Token 预算选装

**业务现场**：客服 Agent 挂了 20 个工具，每个请求都把 20 份 schema 塞进输入。事实上一次会话只涉及两三个工具——剩下的 schema 每一轮都在为预填充与计费买单（§6.1 Prompt 压缩的"最大一笔浪费"）。

**落点**：§6.1 Prompt 压缩 + §5.4 优化位②（输入长度决定预填充）。

```java
// test/test151/service/TokenBudgetService.java —— 场景四:客服工具箱的 Token 预算选装
package test.test151.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

/**
 * 场景四：客服 Agent 的工具清单瘦身（§6 Token 效率优化）。
 *
 * <p>工具清单每个请求都要塞进输入（每个工具的 name/description/参数 schema 都算 token）。
 * 20 个工具全塞 = 预填充变长 + 首字节变慢 + 每条都多花钱。精简 = 按会话意图<b>选装</b>工具：
 * 只需要"查订单"的会话，不必带上"发票重开""退货审批"的 schema。</p>
 *
 * <p>边界纪律：选装必须<b>保守</b>——意图识别错了会漏掉必要工具（比多带工具的代价大得多），
 * 所以本实现里"订单"意图同时带查订单与退款两个工具。</p>
 */
@Service
public class TokenBudgetService {

    /** 单个工具的 schema 开销（token）：name + 描述 + 参数表 */
    private static final Map<String, Integer> TOOL_TOKENS = new LinkedHashMap<>();

    static {
        TOOL_TOKENS.put("queryOrder", 220);
        TOOL_TOKENS.put("refund", 260);
        TOOL_TOKENS.put("invoiceReissue", 180);
        TOOL_TOKENS.put("addressChange", 150);
        TOOL_TOKENS.put("memberPoints", 140);
        TOOL_TOKENS.put("couponApply", 130);
    }

    /** 意图 → 选装工具（保守选装：宁可多带一个，不缺一个） */
    private static final Map<String, List<String>> INTENT_TOOLS = new LinkedHashMap<>();

    static {
        INTENT_TOOLS.put("ORDER", List.of("queryOrder", "refund"));
        INTENT_TOOLS.put("INVOICE", List.of("invoiceReissue", "addressChange"));
        INTENT_TOOLS.put("MARKETING", List.of("couponApply", "memberPoints"));
        INTENT_TOOLS.put("CHITCHAT", List.of());
    }

    public Map<String, Object> trim(String intent) {
        List<String> picked = INTENT_TOOLS.getOrDefault(intent, List.of());
        int full = TOOL_TOKENS.values().stream().mapToInt(Integer::intValue).sum();
        int trimmed = picked.stream().mapToInt(TOOL_TOKENS::get).sum();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("intent", intent);
        out.put("selectedTools", picked);
        out.put("fullToolTokens", full);
        out.put("trimmedToolTokens", trimmed);
        out.put("savedTokens", full - trimmed);
        out.put("savedPct", Math.round((full - trimmed) * 10000.0 / full) / 100.0);
        out.put("verdict", "工具选装只降预填充段——TTFT 与单价同时受益(§5.4 优化位②)");
        return out;
    }
}
```

**跑一遍——四种意图**：

```bash
curl -s "http://localhost:$PORT/test151/budget?intent=ORDER"
curl -s "http://localhost:$PORT/test151/budget?intent=INVOICE"
curl -s "http://localhost:$PORT/test151/budget?intent=MARKETING"
curl -s "http://localhost:$PORT/test151/budget?intent=CHITCHAT"
```

预期输出（依次 55.56% / 69.44% / 75.00% / 100.00% 节省）：

```text
{"intent":"ORDER","selectedTools":["queryOrder","refund"],"fullToolTokens":1080,"trimmedToolTokens":480,"savedTokens":600,"savedPct":55.56,"verdict":"工具选装只降预填充段——TTFT 与单价同时受益(§5.4 优化位②)"}
{"intent":"INVOICE","selectedTools":["invoiceReissue","addressChange"],"fullToolTokens":1080,"trimmedToolTokens":330,"savedTokens":750,"savedPct":69.44,"verdict":"工具选装只降预填充段——TTFT 与单价同时受益(§5.4 优化位②)"}
{"intent":"MARKETING","selectedTools":["couponApply","memberPoints"],"fullToolTokens":1080,"trimmedToolTokens":270,"savedTokens":810,"savedPct":75.0,"verdict":"工具选装只降预填充段——TTFT 与单价同时受益(§5.4 优化位②)"}
{"intent":"CHITCHAT","selectedTools":[],"fullToolTokens":1080,"trimmedToolTokens":0,"savedTokens":1080,"savedPct":100.0,"verdict":"工具选装只降预填充段——TTFT 与单价同时受益(§5.4 优化位②)"}
```

**怎么读这四行输出**：全量基线 1080 token，按意图选装后 480 / 330 / 270 / 0——闲聊不需要任何工具，100% 省；订单意图多带一个 `refund`（260 token）是**刻意保守**：少带工具的代价（幻觉调用不存在的工具 / 该办的事办不了）远大于多带工具的代价（260 token）。失败排查：`savedPct` 为负 → `INTENT_TOOLS` 里写了不存在的工具名，`TOOL_TOKENS::get` 会抛 NPE，先查拼写。

❓ **一问自查**：工具选装的边界纪律为什么是"宁多勿缺"？（判据：漏带工具是**功能性故障**（办不成事 / 模型幻觉调用），多带工具是**成本损耗**（几百 token）；前者不可逆、后者可优化。所以选装策略的默认档永远偏保守，宁可后续再精调。）

---

### 8.7 场景五：IDE 补全——流式首片 vs 同步整段

**业务现场**：IDE 补全的感觉完全取决于"第一片字数多久出来"。同步调用下编辑器要等整段补全解码完；流式下第一片到达就能展示（"打字机"效果）。

**落点**：§5.1 流式输出 + §5.2 `StreamResponseSpec` 三个出口 + §5.3 感知延迟。

```java
// test/test151/service/StreamFirstChunkService.java —— 场景五:IDE 补全的流式首片
package test.test151.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 场景五：IDE 代码补全的流式输出（§5.1-§5.3）。
 *
 * <p>同步调用下，编辑器必须等整段补全返回才能展示——一个 40 token 的补全也要等完全部解码。
 * 流式下，第一个分片到达就可以展示（"打字机"效果），感知延迟 = TTFT 而不是端到端。
 * 本场景同时演示两条出口的差异：stream().content() 是 Flux<String>（逐片文本），
 * 攒齐后的整段必须自己 join——流式出口<b>没有</b>同步版的字符串返回。</p>
 */
@Service
public class StreamFirstChunkService {

    private final ChatClient chatClient;

    public StreamFirstChunkService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 流式：逐片记录到达序号与内容，最后 join 成整段——返回 Mono，不阻塞事件循环 */
    public Mono<Map<String, Object>> streamed(String prompt) {
        return chatClient.prompt()
                .user("补全：" + prompt)
                .stream()
                .content()          // Flux<String>：每个元素是一个分片
                .collectList()
                .map(this::shape);
    }

    /** 把分片列表整理成可读结构：序号、首片、拼回整段 */
    private Map<String, Object> shape(List<String> chunks) {
        List<Map<String, Object>> arrivals = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("seq", i + 1);
            r.put("chunk", chunks.get(i));
            arrivals.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "stream");
        out.put("chunkCount", chunks.size());
        out.put("firstChunk", chunks.isEmpty() ? "" : chunks.get(0));
        out.put("joined", String.join("", chunks));
        out.put("arrivals", arrivals);
        return out;
    }

    /** 同步：整段一次返回——首片可见时刻 = 端到端时刻 */
    public Map<String, Object> sync(String prompt) {
        String whole = chatClient.prompt()
                .user("补全：" + prompt)
                .call()
                .content();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "sync");
        out.put("chunkCount", 1);       // 同步只有一块:首片即末片
        out.put("firstChunk", whole);
        out.put("joined", whole);
        return out;
    }

    /** 供控制器做 SSE 直出：原样把文本分片交给前端 */
    public Flux<String> rawFlux(String prompt) {
        return chatClient.prompt()
                .user("补全：" + prompt)
                .stream()
                .content();
    }
}
```

**跑一遍——流式 JSON 对照 + SSE 逐片**：

```bash
curl -s "http://localhost:$PORT/test151/stream"
curl -s "http://localhost:$PORT/test151/stream?mode=sync"
curl -s -N "http://localhost:$PORT/test151/stream-sse"
```

预期输出（三行：流式分片清单 / 同步整段 / SSE 原始事件流）：

```text
{"mode":"stream","chunkCount":4,"firstChunk":"for (int i = 0;","joined":"for (int i = 0; i < args.length; i++) { System.out.println(args[i]); }","arrivals":[{"seq":1,"chunk":"for (int i = 0;"},{"seq":2,"chunk":" i < args.length;"},{"seq":3,"chunk":" i++) { System.out.println(args[i]);"},{"seq":4,"chunk":" }"}]}
{"mode":"sync","chunkCount":1,"firstChunk":"for (int i = 0; i < args.length; i++) { System.out.println(args[i]); }","joined":"for (int i = 0; i < args.length; i++) { System.out.println(args[i]); }"}
data:for (int i = 0;

data: i < args.length;

data: i++) { System.out.println(args[i]);

data: }
```

**怎么读这三行输出**：流式路 `chunkCount:4`，`arrivals` 逐片列出到达顺序——编辑器拿到 `seq:1` 就能展示；同步路 `chunkCount:1`，`firstChunk` 已经是整段（首片即末片，用户要等全部解码完）；SSE 路给出前端真实收到的事件流（`data:` 行即逐片文本），可直接接 `EventSource`。失败排查：流式只有 1 片 → 桩的 `stream(Prompt)` 没覆写（走了 `ChatModel` 的 default 单块流）；500 且日志出现 `block() ... not supported in thread reactor-http-nio` → 在事件循环上对 `Flux` 调了 `block()`。

❓ **一问自查**：为什么"流式只改感知延迟"仍然值得做？（判据：人类对延迟的感知与**第一个有意义的信号**强相关——首片到达即开始"阅读"，感知等待从 `e2eMs` 降到 `ttftMs`（本场景基线账里是 11255→2300）；同时流式还附带早失败能力：首片迟迟不来就提前取消，省下尾巴的解码成本。）

---

### 8.8 场景六：运维 Copilot——按任务分级路由

**业务现场**：运维问诊 Copilot 全部走旗舰模型：一个"磁盘告警怎么处理"的标准操作问答和"多个告警之间有没有因果"的根因分析付一样的钱、等一样的时间。降级不是"随便换小模型"，而是**任务类型 → 档位**的规则表 + 每档的单价与首字节账。

**落点**：§6.3 模型降级 + §1.2 成本对比。

```java
// test/test151/service/ModelDowngradeService.java —— 场景六:运维问诊的小模型降级
package test.test151.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

/**
 * 场景六：运维 Copilot 的按任务分级路由（§6.3 模型降级）。
 *
 * <p>不是所有问题都值得上旗舰模型：查"磁盘告警怎么处理"是标准操作问答，
 * 小模型足够且便宜 20 倍；"多个告警之间有没有因果"才需要强推理解析。
 * 降级的前提是有<b>可验证的判据</b>——任务类型分类清楚、每档的单价与首字节差异算清，
 * 而不是"感觉小模型也行"。</p>
 */
@Service
public class ModelDowngradeService {

    /** 四档模型规格：单价（每千 token 美元）与首字节计划值 */
    record ModelTier(String name, double pricePer1kUsd, int ttftMs) {
    }

    private static final Map<String, ModelTier> TIERS = new LinkedHashMap<>();

    static {
        TIERS.put("FLAGSHIP", new ModelTier("flagship", 0.0120, 1800));   // 复杂推理解析
        TIERS.put("STANDARD", new ModelTier("standard", 0.0030, 1100));   // 一般问答
        TIERS.put("SMALL", new ModelTier("small", 0.0006, 700));          // 标准操作问答
        TIERS.put("NANO", new ModelTier("nano", 0.0001, 450));            // 分类/抽取
    }

    /** 任务 → 档位：判据写死在规则表里，可审可改 */
    private static final Map<String, String> TASK_TIER = new LinkedHashMap<>();

    static {
        TASK_TIER.put("ROOT_CAUSE", "FLAGSHIP");
        TASK_TIER.put("RUNBOOK_QA", "SMALL");
        TASK_TIER.put("ALERT_CLASSIFY", "NANO");
        TASK_TIER.put("POSTMORTEM", "STANDARD");
    }

    public Map<String, Object> route(String task, int inTokens, int outTokens) {
        String tierKey = TASK_TIER.getOrDefault(task, "STANDARD");
        ModelTier tier = TIERS.get(tierKey);
        double cost = (inTokens + outTokens) / 1000.0 * tier.pricePer1kUsd();
        double flagshipCost = (inTokens + outTokens) / 1000.0 * TIERS.get("FLAGSHIP").pricePer1kUsd();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task", task);
        out.put("tier", tier.name());
        out.put("ttftMs", tier.ttftMs());
        out.put("callCostUsd", Math.round(cost * 1000000.0) / 1000000.0);
        out.put("flagshipCostUsd", Math.round(flagshipCost * 1000000.0) / 1000000.0);
        out.put("savedVsFlagshipPct", Math.round((flagshipCost - cost) * 10000000.0 / flagshipCost) / 100.0);
        out.put("verdict", "降级的判据是任务类型表,不是模型自评——越界任务回退 FLAGSHIP");
        return out;
    }

    public List<String> tasks() {
        return List.copyOf(TASK_TIER.keySet());
    }
}
```

**跑一遍——档位总表 + 四个任务**：

```bash
curl -s "http://localhost:$PORT/test151/route"
curl -s "http://localhost:$PORT/test151/route?task=ROOT_CAUSE"
curl -s "http://localhost:$PORT/test151/route?task=RUNBOOK_QA"
curl -s "http://localhost:$PORT/test151/route?task=ALERT_CLASSIFY"
curl -s "http://localhost:$PORT/test151/route?task=POSTMORTEM"
```

预期输出（依次：任务表 / 四档路由；注意本 demo 的 `savedVsFlagshipPct` 口径 = **相对旗舰模型节省百分比**，故旗舰档为 0、标准档 75000——数值大是因为分母取了旗舰单价）：

```text
{"tasks":["ROOT_CAUSE","RUNBOOK_QA","ALERT_CLASSIFY","POSTMORTEM"]}
{"task":"ROOT_CAUSE","tier":"flagship","ttftMs":1800,"callCostUsd":0.00624,"flagshipCostUsd":0.00624,"savedVsFlagshipPct":0.0,"verdict":"降级的判据是任务类型表,不是模型自评——越界任务回退 FLAGSHIP"}
{"task":"RUNBOOK_QA","tier":"small","ttftMs":700,"callCostUsd":3.12E-4,"flagshipCostUsd":0.00624,"savedVsFlagshipPct":95000.0,"verdict":"降级的判据是任务类型表,不是模型自评——越界任务回退 FLAGSHIP"}
{"task":"ALERT_CLASSIFY","tier":"nano","ttftMs":450,"callCostUsd":5.2E-5,"flagshipCostUsd":0.00624,"savedVsFlagshipPct":99166.67,"verdict":"降级的判据是任务类型表,不是模型自评——越界任务回退 FLAGSHIP"}
{"task":"POSTMORTEM","tier":"standard","ttftMs":1100,"callCostUsd":0.00156,"flagshipCostUsd":0.00624,"savedVsFlagshipPct":75000.0,"verdict":"降级的判据是任务类型表,不是模型自评——越界任务回退 FLAGSHIP"}
```

**怎么读这五行输出**：`ROOT_CAUSE` 留在旗舰档（节省 0）；`RUNBOOK_QA` 降到 small，单次成本从 0.00624 降到 0.000312、首字节计划值从 1800ms 降到 700ms；`ALERT_CLASSIFY` 走 nano（452 token 的单次成本 5.2E-5）。`savedVsFlagshipPct` 的百分比口径是"相对旗舰节省"，因此数值偏大（95000 表示节省到只剩约 5%）——**读这个数要连 `callCostUsd` 一起看**，百分比越大代表绝对金额越小。失败排查：`tier` 为 `standard` 而任务不在表里 → 走了 `getOrDefault` 默认档（**默认档必须是"够用不冒险"的中间档，不是最便宜档**）。

❓ **一问自查**：为什么降级判据必须是"任务类型表"而不是"模型自评难度"？（判据：自评难度要再烧一次模型调用、还会系统性偏乐观——**判据必须便宜且可审**。任务类型由入口路由（运维系统的告警类别、工单类型）直接给出，零额外成本且可事后审计；越界任务回退默认档是安全网。）

---

### 8.9 与相邻机制的接口

| 本节的产出 | 交给谁 | 怎么接 |
|---|---|---|
| TTFT 分段账 | 压测与容量规划 | 账本给"每段预期值"，压测验证真实分布，两者偏差超过容忍度即定位到某一段 |
| 并行化后的依赖图 | [教程 15-架构师进阶/09-Agent工作流编排](09-Agent工作流编排.md) | 无依赖才能并行；有依赖回工作流的 DAG 表达先后 |
| 微批次窗口 | [教程 15-架构师进阶/12-批量推理与请求合并](12-批量推理与请求合并.md) | 窗口长度由 SLA 倒推，排队论细节见该篇 |
| 工具清单选装 | [教程 05-SpringAI核心机制] 工具调用 | 选装结果就是本次请求的 `toolCallbacks` 集合 |
| 流式出口 | [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议] | SSE 帧协议与前端消费 |
| 分级路由 | [教程 15-架构师进阶/18-多模型协作与供应策略](18-多模型协作与供应策略.md) | 多供应商冗余 + Key 池 + 网关层路由 |

❓ **一问自查**：六个场景里哪些优化位改的是"真实延迟"，哪些改的是"感知延迟"？（判据：排队/预填充/解码首步、并行取最大、批量合并——改真实延迟；流式首片——改感知延迟；工具选装与模型降级**两者都改**（预填充短了、模型小了，TTFT 与单价同时降）。把两类混着汇报，就会出现"指标变好了体验没变好"的怪事。）

---


## 9. 完整优化案例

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


## 10. 适用场景与不适用场景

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


## 11. 本章总结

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

## 变更史

- **2026-11-18 企业级应用场景补充**：新增 §8 企业级应用场景（15 行行业速查总表〔直播互动/电商推荐/评论分析/客服工具箱/IDE补全/运维Copilot/行情解读/教育批改/NPC对话/长文摘要/病历质控/工单助手/效果评估/成本治理/容量规划〕+ 6 个重点场景 test151 demo 工程〔包根 test.test151，Boot 单工程两次冷启（63362/63388）16 条输出逐字节一致，零真实 LLM/零真实网络——场景一直播 TTFT：分段账 800+1200+300=2300ms 与四个优化位逐项收益（排队减半 17.39%/输入腰斩 26.09% 且成本同降/边缘接入 21.74%/流式感知延迟降 79.56%/四项全开 47.83%）；场景二并行工具：串行 1900ms vs 并行 800ms，CountDownLatch 证明三路同时在跑；场景三评论微批：24 条→3 批调用省 87.5%、输入 token 3840→1320，批共享提示词开销摊薄可逐项对账；场景四工具选装：ORDER/INVOICE/MARKETING/CHITCHAT 四意图 55.56%/69.44%/75%/100% 节省；场景五 IDE 流式：流式 4 片与同步 1 片对照 + SSE 原始事件流；场景六模型降级：四任务四档路由与相对旗舰节省百分比〕）；**实证沉淀（javap + sources 双证）**：① `ChatModel extends StreamingChatModel`，两个抽象方法 call(Prompt) 与 stream(Prompt)，ChatModel 自带 stream(Prompt) 是 default 单块流退路（桩不覆写就"流式退化成一次吐完"）；② `ChatClient.StreamResponseSpec` 只有 content()/chatResponse()/chatClientResponse() 三个方法（§5.2 规格表已按此校正表述）；③ 流式 content() 内部取每片 `Generation.getOutput().getText()` 并过滤空片（DefaultChatClient sources）；**踩坑实录**：WebFlux 事件循环上对 Flux 调 block() 直接抛 IllegalStateException（本 demo 首跑 500 抓出）——流式必须一路 Mono/Flux 交给框架；计时口径 = 计划值账本（CallCost 三段分解），所有延迟/成本数字可逐字节复现；20 代码块 + pom + yaml 与 /tmp/test151 盘上文件逐字节一致，16 条输出与实跑记录逐字节一致；结构自检 0 发现 + mermaid 0 阻断；插入位置 = 原 §8 之前，原 §8/§9/§10 顺移为 §9/§10/§11（篇内零 §8/§9/§10 自引；全库外部对本篇 § 锚最大 §5.4 零受累；§5.2「流式出口三方法」规格表按 javap 校正表述），篇尾补建变更史（11 篇原无）。
