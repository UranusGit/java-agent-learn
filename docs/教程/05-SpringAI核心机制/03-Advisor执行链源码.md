# Advisor 执行链源码解析：拦截链原理与自定义

> 「本文是对 [教程 05-SpringAI核心机制/02-Advisor链与拦截器] 的源码级深入——02 篇讲 Advisor 怎么用，本篇拆开链子看执行机制」

> **定位**：深入分析 Spring AI 2.0 Advisor 机制的设计原理、责任链模式实现、同步与流式链的差异，以及如何编写生产级 Advisor（安全审计、语义缓存、多模型路由）。
>
> **读者画像**：理解 ChatClient 基本用法，想要利用 Advisor 机制实现横切关注点（日志、安全、缓存、限流）的开发者。


## 1. Advisor 机制的设计哲学

### 1.1 什么是 Advisor

Advisor 是 Spring AI 的**拦截器抽象**——类似于 Servlet Filter 或 Spring AOP Around Advice，但专门为 LLM 调用链设计。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ["ChatClient 请求"] --> A["Advisor 层<br/>（拦截/修改/短路）"]
    A --> M["ChatModel<br/>（调用 LLM）"]
    M --> A
    A --> RESP["返回给调用者"]

    subgraph Advisor能做什么["Advisor 能做什么"]
        AD1["修改 Prompt（注入上下文）"]
        AD2["修改参数（温度/模型）"]
        AD3["短路返回（缓存命中）"]
        AD4["后置处理（日志/脱敏）"]
        AD5["重试/降级"]
    end

    style A fill:#e1bee7
```

### 1.2 为什么不用 AOP

| 维度 | Spring AOP | Spring AI Advisor |
|------|-----------|-------------------|
| 拦截粒度 | 方法级 | LLM 请求/响应级 |
| 流式支持 | 不支持 | 原生支持 Flux |
| 上下文传递 | 通过参数 | 通过 `context` Map |
| 链式调用 | 不直观 | 显式 Chain |
| 可短路 | 需要抛异常 | 直接返回响应 |


## 2. 核心接口体系

### 2.1 接口层次

```mermaid
classDiagram
    class Advisor {
        <<interface>>
        +getName() String
        +getOrder() int
    }

    class CallAdvisor {
        <<interface>>
        +adviseCall(ChatClientRequest, CallAdvisorChain) ChatClientResponse
    }

    class StreamAdvisor {
        <<interface>>
        +adviseStream(ChatClientRequest, StreamAdvisorChain) Flux~ChatClientResponse~
    }

    class BaseAdvisor {
        <<interface>>
        +before(ChatClientRequest, AdvisorChain) ChatClientRequest
        +after(ChatClientResponse, AdvisorChain) ChatClientResponse
    }

    Advisor <|-- CallAdvisor
    Advisor <|-- StreamAdvisor
    CallAdvisor <|-- BaseAdvisor
    StreamAdvisor <|-- BaseAdvisor
    %% 注意: BaseAdvisor 在 2.0.0 是真实 interface（不是抽象类），before/after 双参（javap 实证；真实签名见教程 23-SpringAI2-API基准 §3）
```

### 2.2 关键接口定义

> **声明**：本文中的接口与源码为**简化示意模型**，用于讲解执行链机制；真实签名以 [教程 23-SpringAI2-API基准] 与引入版本文档为准。

```java
// 顶层标记接口
public interface Advisor {
    default String getName() {
        return this.getClass().getSimpleName();
    }
    default int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

// 同步调用拦截器
public interface CallAdvisor extends Advisor {
    ChatClientResponse adviseCall(ChatClientRequest request,
                                   CallAdvisorChain chain);
}

// 流式调用拦截器
public interface StreamAdvisor extends Advisor {
    Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                           StreamAdvisorChain chain);
}

// 双模式基类（推荐继承）——简化示意模型（讲解用）
// ⚠️ 概念代码：真实 2.0.0 中 BaseAdvisor 的 before/after 是「带 AdvisorChain 参数」的抽象方法：
//    before(ChatClientRequest, AdvisorChain) / after(ChatClientResponse, AdvisorChain)
//    （javap 实证 spring-ai-client-chat-2.0.0.jar；完整真实签名见 [教程 23-SpringAI2-API基准 §3]）
public abstract class BaseAdvisor implements CallAdvisor, StreamAdvisor {

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        ChatClientRequest processed = before(request);
        ChatClientResponse response = chain.nextCall(processed);
        return after(response);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        ChatClientRequest processed = before(request);
        return chain.nextStream(processed).map(this::after);
    }

    // 子类覆盖这两个方法即可（真实签名需带 AdvisorChain 参数）
    protected ChatClientRequest before(ChatClientRequest request) {
        return request;
    }

    protected ChatClientResponse after(ChatClientResponse response) {
        return response;
    }
}
```

**真实接口规格**：上方代码是讲解用的简化示意模型；`Advisor`/`CallAdvisor`/`StreamAdvisor`/`AdvisorChain`（含 `nextCall`/`nextStream`/`getCallAdvisors`/`copy`）/`BaseAdvisor`（**是 interface 不是抽象类**，`before`/`after` 双参 abstract，`DEFAULT_SCHEDULER` 常量与 `getScheduler()` default 方法）的完整实证规格以 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.1] 为准（javap 实证，包 `org.springframework.ai.chat.client.advisor.api`；`DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER` 常量见其 §3.1）。本篇其余各节专注机制：责任链内部实现（§3）、context 传递（§4）、生产级示例（§5）、流式差异（§7）。


## 3. AdvisorChain 的责任链实现

### 3.1 数据结构

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph Chain["AdvisorChain 执行链"]
        A1["Advisor #1<br/>order=100"] --> A2["Advisor #2<br/>order=200"]
        A2 --> A3["Advisor #3<br/>order=300"]
        A3 --> MODEL["ChatModel<br/>（链末端）"]
    end

    RESPONSE["ChatResponse"] --> A3
    A3 --> A2
    A2 --> A1
    A1 --> RESULT["最终返回"]

    style A1 fill:#bbdefb
    style A2 fill:#c8e6c9
    style A3 fill:#fff9c4
    style MODEL fill:#ffcdd2
```

### 3.2 责任链模型（简化示意）

> 下方类名与字段是**讲解用简化模型**；2.0.0 的真实实现类叫 `DefaultAroundAdvisorChain`（一个类同时实现 `CallAdvisorChain` 与 `StreamAdvisorChain`，源码实证——不存在 `DefaultCallAdvisorChain`/`DefaultStreamAdvisorChain` 这两个类）。真实语义见 §3.3。

```java
public class DefaultCallAdvisorChain implements CallAdvisorChain {

    private final List<CallAdvisor> advisors;
    private final ChatModel chatModel;
    private int currentIndex = 0;

    public DefaultCallAdvisorChain(List<Advisor> allAdvisors, ChatModel chatModel) {
        // 过滤 + 排序
        this.advisors = allAdvisors.stream()
            .filter(a -> a instanceof CallAdvisor)
            .map(a -> (CallAdvisor) a)
            .sorted(Comparator.comparingInt(Advisor::getOrder))
            .toList();
        this.chatModel = chatModel;
    }

    @Override
    public ChatClientResponse nextCall(ChatClientRequest request) {
        if (currentIndex < advisors.size()) {
            CallAdvisor advisor = advisors.get(currentIndex++);
            return advisor.adviseCall(request, this);
        }
        // 所有 Advisor 执行完毕 → 调用 ChatModel
        return invokeModel(request);
    }

    private ChatClientResponse invokeModel(ChatClientRequest request) {
        ChatResponse response = chatModel.call(request.prompt());
        return ChatClientResponse.builder()
            .chatResponse(response)
            .context(request.context())
            .build();
    }
}
```

**关键设计点**：
- **链不可重用**——链在每次 `call()`/`stream()` 时构建（`DefaultChatClient.buildAdvisorChain`），内部用 `ConcurrentLinkedDeque` 逐次 `pop()`；同一个响应规格对象只能消费一次（详见 01 篇 §1.3）。
- **排序在构造时完成**——`OrderComparator.sort` 按 `getOrder()` 升序排列；该排序是稳定的，同 Order 的 Advisor 保持注册顺序（显式依赖这一点的代码很脆，见 §8.3）。
- **链末端是 ChatModel**——`buildAdvisorChain()` 在业务 Advisor 之后追加两个 final 类 `ChatModelCallAdvisor`/`ChatModelStreamAdvisor`（两者 `getOrder()` 都是 `LOWEST_PRECEDENCE`），由它们发起模型调用（javap 实证）。

### 3.3 真实实现：DefaultAroundAdvisorChain 的五个事实

`DefaultAroundAdvisorChain`（`org.springframework.ai.chat.client.advisor`）同时实现 `CallAdvisorChain` 与 `StreamAdvisorChain`，2.0.0 源码给出的可依赖事实：

| # | 事实 | 工程含义 |
|---|------|---------|
| 1 | 构造器把 Advisor 列表拆成 **call 队列**与 **stream 队列**（只实现 `CallAdvisor` 的进前者，只实现 `StreamAdvisor` 的进后者，两栖的进两个队列） | 一个 Advisor 只实现 `adviseCall`，在 `stream()` 路径上根本不在队列里——静默绕过 |
| 2 | `nextCall`/`nextStream` 每次 `pop()` 队首；队列空时抛 `IllegalStateException` | 链是**一次性游标**，不是可重放管道；响应规格不能二次消费 |
| 3 | `copy(CallAdvisor after)` / `copy(StreamAdvisor after)` 取 `getCallAdvisors()` 原始列表中 **after 之后**的 `subList`，重建一条新链 | 供 `ToolCallingAdvisor` 在工具循环里"跳过自己、从下一环重新走"；`after` 不在链里则抛 `IllegalArgumentException` |
| 4 | `mutate()` 用 `LinkedHashSet` 合并 call + stream 两份原始列表后重建 | 运行时增删 Advisor 的入口（如结构化输出校验临时插入 `StructuredOutputValidationAdvisor`） |
| 5 | 每个 Advisor 的执行都被 `AdvisorObservationDocumentation.AI_ADVISOR` 包成 span（`advisorName`/`order` 进上下文） | 链上每环的耗时与顺序在观测里逐环可见；排查"谁拖慢了"按 span 看 |

`copy(after)` 的一个细节：它按 **identity** 在原始列表中找 `after`（Advisor 没重写 `equals`），所以传一个"内容相同的新实例"会找不到而抛异常——必须传链里那个对象本身。

### 3.4 StreamAdvisorChain 实现

> 本段类名同样是简化示意；真实形态仍是 §3.3 的 `DefaultAroundAdvisorChain`——它另有一个 stream 队列，`nextStream` 从该队列 `pop()`，队列空时抛 `No StreamAdvisors available to execute`。

```java
public class DefaultStreamAdvisorChain implements StreamAdvisorChain {

    private final List<StreamAdvisor> advisors;
    private final ChatModel chatModel;
    private int currentIndex = 0;

    @Override
    public Flux<ChatClientResponse> nextStream(ChatClientRequest request) {
        if (currentIndex < advisors.size()) {
            StreamAdvisor advisor = advisors.get(currentIndex++);
            return advisor.adviseStream(request, this);
        }
        // 链末端：调用 ChatModel.stream()
        return chatModel.stream(request.prompt())
            .map(chatResponse -> ChatClientResponse.builder()
                .chatResponse(chatResponse)
                .context(request.context())
                .build());
    }
}
```


## 4. 上下文传递机制

### 4.1 ChatClientRequest 的 context

```java
public class ChatClientRequest {
    private Prompt prompt;
    private Map<String, Object> context;   // 贯穿整个链的上下文

    public ChatClientRequest mutate() {
        // 不可变模式：每次修改返回新实例
        return new ChatClientRequest(this.prompt, new HashMap<>(this.context));
    }
}
```

**真实类型规格**（javap 实证）——`ChatClientRequest` 与 `ChatClientResponse` 在 2.0.0 中都是 **record**（上方是简化示意）：

| 类型 | record 组件 | 访问器 | 派生方法 |
|------|------------|--------|---------|
| `ChatClientRequest` | `(Prompt prompt, Map<String, Object> context)` | `prompt()` / `context()` | `copy()`（同值新实例）；`mutate()` → `ChatClientRequest.Builder`（方法：`prompt(Prompt)` / `context(Map)` / `context(String, Object)` / `build()`）；静态 `builder()` |
| `ChatClientResponse` | `(ChatResponse chatResponse, Map<String, Object> context)` | `chatResponse()` / `context()` | `copy()`；`mutate()` → `ChatClientResponse.Builder`（`chatResponse(...)` / `context(...)` ×2 / `build()`）；静态 `builder()` |

注意 record 访问器是 `prompt()` 而非 `getPrompt()`；`context()` 返回的 Map 在 Advisor 间共享同一实例（这是 §4.2 借 context 通信的前提）。

### 4.2 Advisor 间通过 context 通信

```mermaid
sequenceDiagram
    participant RAG as RAG Advisor
    participant SEC as Security Advisor
    participant MOD as ChatModel

    RAG->>RAG: before(): context.put("retrieved_docs", docs)
    RAG->>SEC: nextCall(request with context)
    SEC->>SEC: before(): context.put("user_id", "u123")
    SEC->>MOD: nextCall(request with context)
    MOD-->>SEC: response
    SEC->>SEC: after(): 读取 context.get("user_id")
    SEC-->>RAG: response
    RAG->>RAG: after(): 读取 context.get("retrieved_docs")
```

```java
// Advisor 1: 注入上下文
public class RAGAdvisor implements CallAdvisor {
    @Override
    protected ChatClientRequest before(ChatClientRequest request) {
        List<Document> docs = vectorStore.search(request.prompt());
        // 向 context 写入
        request.context().put("retrieved_docs", docs);

        // 修改 Prompt 注入检索结果
        String enrichedPrompt = request.prompt() + "\n参考信息：" + docs;
        return request.mutate().prompt(new Prompt(enrichedPrompt));
    }
}

// Advisor 2: 读取上下文
public class LoggingAdvisor implements CallAdvisor {
    @Override
    protected ChatClientResponse after(ChatClientResponse response) {
        List<Document> docs = (List<Document>) response.context().get("retrieved_docs");
        log.info("RAG 使用了 {} 个文档", docs != null ? docs.size() : 0);
        return response;
    }
}
```


### 4.3 请求 context 与响应 context 是两份东西

上面两个示例代码把"向 context 写入"写得像操作同一个 Map，真实语义要拆开看（2.0.0 sources + /tmp 探针实证）：

| 维度 | 请求 `ChatClientRequest.context()` | 响应 `ChatClientResponse.context()` |
|------|-----------------------------------|-------------------------------------|
| 底层类型 | 初始为 `ConcurrentHashMap`（`toChatClientRequest` 用 `new ConcurrentHashMap<>(advisorParams)`）；经 `mutate()` 派生后是普通 `HashMap` | 每个响应新建的 `HashMap`（`ChatClientResponse.Builder` 的字段） |
| 来源 | 请求级 `AdvisorSpec.param(...)` + 各 Advisor 的写入 | 由链末端从请求 context 复制；流式下 `ChatClientMessageAggregator` 用**同一个 HashMap** 跨 chunk 累积 |
| 修改语义 | 同一请求对象在链内共享，直接 `put` 对下游可见；`mutate()` 则复制出新 Map/新请求 | 修改只对拿到该响应对象的**外层** Advisor 可见，**不会回写请求 context** |
| 正确用途 | 传租户、用户身份、trace 标签等"下游都要看"的请求级数据 | 回传本次结果元数据（命中文档、缓存标记、审计结论）给调用方 |

两个直接后果：

1. **从响应往请求方向传数据不可行**。在 `after()` 里 `response.context().put("k", v)`，外层 Advisor 能读到（同一个响应对象往外传），但请求链已经走完，`ChatClientRequest.context()` 里没有这个键。需要让外层在**请求阶段**看到的数据，必须在 `before()`/`adviseCall` 调 `nextCall` 之前写进 `request.mutate().context(...)`。
2. **响应 context 可直接改但不是不可变契约**。它是 HashMap，`put` 能成功（探针实测）；但下次框架实现换成 `Map.copyOf` 就会抛 `UnsupportedOperationException`。跨 Advisor 回传请统一走 `response.mutate().context(k, v).build()`，语义显式且不依赖实现细节。

```java
// Spring AI 2.0.0 —— 响应改写：ChatResponse 不可变，用 builder().from(...) 派生
// import 略：ChatResponse、Generation、AssistantMessage
@Override
public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
    ChatResponse original = response.chatResponse();
    if (original == null || original.getResult() == null) {
        return response;
    }
    // 只改文本、保留 usage/metadata/工具调用：from(original) 先全量复制
    String masked = maskPii(original.getResult().getOutput().getText());
    ChatResponse rewritten = ChatResponse.builder()
            .from(original)
            .generations(java.util.List.of(new Generation(
                    new AssistantMessage(masked), original.getResult().getMetadata())))
            .build();
    return response.mutate()
            .chatResponse(rewritten)
            .context("audit.masked", true)
            .build();
}
```

**返回值重写的边界**：`ChatResponse`/`Generation`/`AssistantMessage` 都是不可变对象，任何"改一个字段"都必须构造新对象；`builder().from(original)` 是保留 metadata/usage 的安全起点。改写时容易丢的三样东西——`Generation.getMetadata()`（finishReason）、`ChatResponse.getMetadata()`（usage/模型名）、`AssistantMessage.getToolCalls()/getMedia()`——脱敏或缓存回放场景务必逐项确认。上面示例按"单 Generation"写；`n > 1` 的多候选场景要遍历 `getResults()` 逐条重建，不能只取 `getResult()`。


## 5. 实战：生产级 Advisor 示例

### 5.1 语义缓存 Advisor

```java
@Component
@Order(50)  // 最先执行，缓存命中时短路
public class SemanticCacheAdvisor implements CallAdvisor, StreamAdvisor {

    private final VectorStore vectorStore;

    // ⚠ 修正（javap 实证）：CallAdvisor 无单参 before()——缓存查找逻辑并入 adviseCall；
    // SearchRequest 无静态 query()（用 builder().query(String)）；context() 只读，不直接 put
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        // 1. 在缓存中按查询文本搜索相似
        List<CacheEntry> similar = vectorStore.similaritySearch(
            SearchRequest.builder()
                .query(request.prompt().getContents())
                .topK(1)
                .similarityThreshold(0.95)
                .build()
        );

        if (!similar.isEmpty()) {
            // 2. 缓存命中 → 短路（不调用 chain.nextCall）
            metrics.increment("cache.hit");
            return ChatClientResponse.builder()
                .chatResponse(buildResponse(similar.get(0).answer()))
                .context(request.context())
                .build();
        }

        // 3. 缓存未命中 → 放行并缓存新结果
        metrics.increment("cache.miss");
        ChatClientResponse response = chain.nextCall(request);
        vectorStore.add(List.of(
            Document.builder().text(request.prompt().getContents())
                .metadata(Map.of("answer", response.chatResponse().getResult().getOutput().getText()))
                .build()
        ));
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        List<CacheEntry> similar = vectorStore.similaritySearch(
            SearchRequest.builder()
                .query(request.prompt().getContents())
                .topK(1)
                .similarityThreshold(0.95)
                .build()
        );
        if (!similar.isEmpty()) {
            return Flux.just(ChatClientResponse.builder()
                .chatResponse(buildResponse(similar.get(0).answer()))
                .context(request.context())
                .build());
        }
        return chain.nextStream(request);
    }

    @Override
    public String getName() { return "SemanticCacheAdvisor"; }
}
```

`cache.hit` / `cache.miss` 埋点上来之后，命中率这样判读：

- **命中率过低（<20%）**：白付检索与 Embedding 成本——语义缓存每次未命中都要跑一次向量检索，命中率兜不住这笔开销时，应撤下缓存或重定键（如按业务意图分桶后再做相似度匹配）。
- **命中率突增（如 30% → 70%）**：先别庆祝，大概率是**大面积误命中**——典型诱因是上游 Prompt 改动导致问句聚集，相似度阈值被批量击穿。立即抽检命中样本的答案一致性，不一致就收紧阈值或回滚。

### 5.2 限流 Advisor

```java
@Component
@Order(10)  // 安全检查最先执行
public class RateLimitAdvisor implements CallAdvisor {

    private final RateLimiter rateLimiter;  // Redis + 令牌桶

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        String userId = (String) request.context().get("user_id");

        if (!rateLimiter.tryAcquire(userId, 10, Duration.ofMinutes(1))) {
            // 限流 → 直接返回错误，不调用 LLM
            metrics.increment("rate_limit.exceeded");
            return ChatClientResponse.builder()
                .chatResponse(buildErrorResponse("请求过于频繁，请稍后再试"))
                .context(request.context())
                .build();
        }

        return chain.nextCall(request);
    }
}
```

### 5.3 多模型路由 Advisor

```java
@Component
@Order(100)
public class ModelRoutingAdvisor implements CallAdvisor, StreamAdvisor {

    private final ChatModel gptModel;
    private final ChatModel claudeModel;
    private final ChatModel ollamaModel;

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        // 根据请求特征选择模型（selectModel 判据见下——逻辑照搬可用，落点在 ChatClient 层）
        ChatModel selected = selectModel(request);

        // ⚠ 机制留白（诚实声明）：单个 ChatModel 请求发出后，链末端用哪个模型已定——
        // Advisor 内"换模型"没有干净的公开挂点（context 是只读视图，直接 put 不是有效机制）。
        // 生产正解是**多 ChatClient Bean 架构**：路由在 ChatClient 层完成（每模型一个 Bean），
        // 完整实现见 [教程 11-企业级架构主干/13-模型路由与降级]；本类的 selectModel 判据逻辑照搬可用。
        return chain.nextCall(request);
    }

    private ChatModel selectModel(ChatClientRequest request) {
        String prompt = request.prompt().getContents();

        if (prompt.length() > 50000) {
            return claudeModel;  // 长上下文用 Claude
        }
        if (isCodeTask(prompt)) {
            return gptModel;     // 代码任务用 GPT
        }
        return ollamaModel;      // 其他用本地 Ollama（成本最低）
    }
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ["请求进入"] --> ROUTE{"模型路由 Advisor"}
    ROUTE -->|"长上下文"| CLAUDE["Claude"]
    ROUTE -->|"代码任务"| GPT["GPT-4"]
    ROUTE -->|"通用/低成本"| OLLAMA["Ollama（本地）"]

    CLAUDE --> CACHE{"语义缓存 Advisor"}
    GPT --> CACHE
    OLLAMA --> CACHE

    CACHE -->|"命中"| RETURN_C["返回缓存"]
    CACHE -->|"未命中"| RATE{"限流 Advisor"}
    RATE -->|"放行"| LLM["调用 LLM"]
    RATE -->|"超限"| RETURN_R["返回限流错误"]
    LLM --> LOG{"日志 Advisor"}
    LOG --> RESULT["最终返回"]

    style ROUTE fill:#e1bee7
    style CACHE fill:#c8e6c9
    style RATE fill:#ffcdd2
```


## 6. Advisor 的 Order 规则

执行顺序的洋葱模型图解（前置按 Order 升序、后置按降序回程）见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.3-§2.4]；内置 Advisor 的默认 Order 清单与设计四原则（依赖/安全/性能/可观测）见其 §3。本篇补一张工程上的**数值段分配约定表**——给自定义 Advisor 选 Order 时按段入座，避免全挤在默认值上互相踩（本篇 §5 的三个示例 Advisor 就是按这张表选的值）：

| Order 范围 | 用途 | 示例 |
|-----------|------|------|
| 1-50 | 安全/认证（最先执行） | 限流、Token 验证 |
| 50-100 | 缓存（可能短路） | 语义缓存 |
| 100-200 | 路由/选择 | 模型路由、A/B 测试 |
| 200-500 | 内容增强 | RAG 检索、上下文注入 |
| 500+ | 后置处理（可观测性） | 日志、指标、脱敏 |


## 7. 流式 Advisor 的特殊考量

### 7.1 流式中的 before/after 不对称——而且 after 不是逐 chunk 执行

同步模式下 `before` 与 `after` 一次配对；流式模式下两者**执行时机完全不同**，且真实 `BaseAdvisor` 的语义比"after 对每个 chunk 执行"更窄：

| 阶段 | 同步 `adviseCall`（BaseAdvisor 默认实现） | 流式 `adviseStream`（BaseAdvisor 默认实现） |
|------|------------------------------------------|---------------------------------------------|
| `before` | 调 `chain.nextCall` 之前，调用线程上执行一次 | `Mono.just(request).publishOn(getScheduler())` 后执行一次——**默认在 `boundedElastic` 线程**（`DEFAULT_SCHEDULER`，javap + 源码实证） |
| 下游 | `chain.nextCall(request)` 单值返回 | `chain.nextStream(request)` 返回 Flux（订阅才真正开始） |
| `after` | 收到响应后执行一次 | **只在带 `finishReason` 的那个 chunk 上执行一次**——`AdvisorUtils.onFinishReason()` 判定，不是每个 chunk |
| 异常 | 原样传播 | 下游任意错误被包装成 `IllegalStateException("Stream processing failed", cause)` 后外抛 |

这一条直接决定流式审计/脱敏 Advisor 怎么写：如果按"每个 chunk 调 after"写，你的脱敏会**只对最后一个 chunk 生效**；如果按"after 一次性处理整段"，又拿不到逐帧视图。正确分工是：

```java
// Spring AI 2.0.0 —— 直接实现 StreamAdvisor：逐帧逻辑放 map/doOnNext，整段逻辑放 doOnComplete
// 注：metrics/audit 为你的依赖，此处只示意挂点
public class StreamingAuditAdvisor implements StreamAdvisor {

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                 StreamAdvisorChain chain) {
        StringBuilder whole = new StringBuilder();
        return chain.nextStream(request)
                .doOnNext(r -> {                       // 逐帧：这里才是"每个 chunk 一次"
                    String text = textOf(r.chatResponse());
                    whole.append(text);
                    metrics.countChunk(text.length());
                })
                .doOnComplete(() -> audit.record(request, whole.toString()))  // 整段：完成时一次
                .doOnError(e -> audit.failed(request, e))                     // 失败：留证后原样外传
                .doFinally(signal -> metrics.terminated(signal));              // 终止方式分桶
    }

    private String textOf(ChatResponse r) {
        return r == null || r.getResult() == null ? "" : r.getResult().getOutput().getText();
    }

    @Override
    public String getName() { return "StreamingAuditAdvisor"; }

    @Override
    public int getOrder() { return 600; }
}
```

> **为什么不用 `BaseAdvisor` 写这个**：继承 `BaseAdvisor` 会得到"`before` 在 boundedElastic、`after` 只在 finishReason chunk、异常被包一层"的三件套。只有确实需要"请求前改一次、结束时看一次"的 Advisor（如记忆注入、RAG 增强）才适合它；需要逐帧处理的 Advisor 直接实现 `StreamAdvisor`，心智负担更低（RAG Advisor 正是 `BaseAdvisor`，所以流式下它只在最后一帧回填文档元数据——[教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor §9.3] 的 `.last()` 读法不是巧合）。

### 7.2 流式聚合 Advisor

有些 Advisor 需要看到完整的流式输出才能做决策（如内容审查）：

```java
// 流式能力必须实现 StreamAdvisor（CallAdvisor 只有 adviseCall，挂 adviseStream 编译不过）
@Component
public class StreamingContentFilter implements StreamAdvisor {

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                                   StreamAdvisorChain chain) {
        StringBuilder buffer = new StringBuilder();

        return chain.nextStream(request)
            .doOnNext(response -> {
                buffer.append(response.chatResponse().getResult().getOutput().getText());
            })
            .filter(response -> {
                // 累积检查
                String soFar = buffer.toString();
                return !containsForbidden(soFar);
            });
    }
}
```


## 8. 常见陷阱

### 8.1 忘记调用 chain.nextCall()

```java
// 错误：不调用 nextCall，链断裂
@Override
public ChatClientResponse adviseCall(ChatClientRequest request,
                                       CallAdvisorChain chain) {
    log.info("处理请求");
    // 没有 chain.nextCall() → LLM 永远不会被调用！
    return ChatClientResponse.builder().build();
}
```

### 8.2 在 before 中做阻塞操作

```java
// 错误：阻塞 Event Loop（aside：private 方法加 @Override 也编译不过——接口实现必须 public）
@Override
public ChatClientRequest before(ChatClientRequest request) {
    Thread.sleep(5000); // ← 在 Event Loop 上阻塞
    return request;
}
```

### 8.3 Order 冲突

```java
// 两个 Advisor 都用默认 Order
@Component
public class AdvisorA implements CallAdvisor {} // order = LOWEST_PRECEDENCE
@Component
public class AdvisorB implements CallAdvisor {} // order = LOWEST_PRECEDENCE
// 实际顺序 = 注册顺序（OrderComparator 稳定排序），但这不是可依赖的契约
```

**修正一个常见说法**：同 Order 时执行顺序**并非"不确定"**——`DefaultAroundAdvisorChain` 用 `OrderComparator.sort(...)`，底层是稳定排序，同值元素保持进入列表的顺序（本地探针：两个 order=0 的 Advisor 按声明顺序 `A before → B before → B after → A after`）。真正的问题是**"进入列表的顺序"本身不可控**：来自不同 `@Configuration` 的 Bean 注入顺序、`@Order` 注解与接口方法混用、运行期 `mutate()` 插入，都可能改变相对位置。所以工程纪律仍然是：**每个 Advisor 显式 `getOrder()`，且按 §6 的数值段分配，不依赖注册顺序**。默认值 `LOWEST_PRECEDENCE` 是"你没有排序意图"的标记，不是"最后执行"的可靠保证——链末端的 `ChatModelCallAdvisor` 也用同一个值。


## 9. 测试 Advisor

```java
@SpringBootTest
class AdvisorTest {

    @Test
    void testCacheAdvisor_shouldShortcut() {
        ChatClientRequest request = ChatClientRequest.builder()
            .prompt(new Prompt("hello"))
            .context(new HashMap<>())
            .build();

        // 预置缓存命中（直接把答案写进缓存，模拟上一次请求已回填）
        cache.put(generateKey(request), "cached answer");

        CallAdvisorChain mockChain = mock(CallAdvisorChain.class);
        // 2.0.0 真实签名：adviseCall(请求, 链)——命中即短路，chain 不该被碰
        ChatClientResponse response = cacheAdvisor.adviseCall(request, mockChain);

        // 验证 chain 没有被调用（短路）
        verify(mockChain, never()).nextCall(any());
        assertThat(response.chatResponse().getResult().getOutput().getText())
            .isEqualTo("cached answer");
    }
}
```


## 10. 总结

Advisor 是 Spring AI 最强大的扩展机制，掌握它等于掌握了 Agent 的横切关注点：

1. **责任链模式**——`chain.nextCall()` 是核心，不调用就短路。
2. **Order 决定顺序**——安全 > 缓存 > 路由 > 增强 > 日志。
3. **context Map 是通信管道**——Advisor 间通过 `context` 传递数据。
4. **同步与流式需要分别实现**——`adviseCall` 和 `adviseStream` 逻辑不同。
5. **`BaseAdvisor` 是真实接口（不是抽象类）**——`before(ChatClientRequest, AdvisorChain)`/`after(ChatClientResponse, AdvisorChain)` 双参；流式下 `before` 在 `getScheduler()`（默认 boundedElastic）执行一次、`after` 只在带 `finishReason` 的末端 chunk 执行一次，异常被包装为 `IllegalStateException("Stream processing failed", cause)`（权威口径见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]）。
6. **生产级 Advisor 必须考虑**——短路、错误处理、流式聚合、上下文清理。

### 合上书自测

1. `BaseAdvisor` 在 2.0.0 中是抽象类还是接口？它的 `before`/`after` 各有几个参数、参数类型是什么？
2. `Advisor` 接口继承自 Spring Framework 的哪个接口？不写 `getOrder()` 时 Advisor 的 order 值从哪来？
3. `CallAdvisorChain` 除 `nextCall` 外还有哪两个方法？`copy(CallAdvisor)` 的用途是什么？
4. `ChatClientRequest` 是普通类还是 record？想"基于旧请求改 Prompt 得到新请求"，`mutate()` 与 `copy()` 各返回什么、各适合什么场景？
5. 真实的责任链实现类叫什么？它内部的 call/stream 队列用什么数据结构、为什么同一个响应规格消费第二次会抛异常？（§3.3）
6. 请求 `context()` 与响应 `context()` 的底层类型和修改语义差在哪？在 `after()` 里 `response.context().put(...)` 能把数据回传给请求链吗？（§4.3）
7. 继承 `BaseAdvisor` 的流式 Advisor，`after()` 对一个 100 帧的流会执行几次？判定依据是什么？异常经过它时类型会变吗？（§7.1）
8. 两个 Advisor 的 `getOrder()` 相同，执行顺序真的"不确定"吗？工程上仍然要求显式 Order 的理由是什么？（§8.3）

下一篇进入 [04-Agent状态管理]——Advisor 之上，会话状态与跨请求上下文怎么管（测试 Advisor 的正确姿势在 [教程 17-测试策略/00-单元测试]，与 TestObservationRegistry 观测测试见 [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]）。
