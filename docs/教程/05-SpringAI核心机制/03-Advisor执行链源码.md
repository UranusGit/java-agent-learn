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

    class BaseAdvisor {  %% 简化示意模型
        <<abstract>>
    }

    Advisor <|-- CallAdvisor
    Advisor <|-- StreamAdvisor
    CallAdvisor <|-- BaseAdvisor   %% 简化示意: 真实 2.0 中 BaseAdvisor 同时 extends CallAdvisor+StreamAdvisor
    StreamAdvisor <|-- BaseAdvisor
    %% 注意: BaseAdvisor 在 2.0.0 真实存在（before/after 带 AdvisorChain 参数，javap 实证；真实签名见教程 23-SpringAI2-API基准 §3）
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

### 3.2 CallAdvisorChain 实现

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
- **链不可重用**——每次请求创建新的 Chain 实例（`currentIndex` 是有状态的）。
- **排序在构造时完成**——按 `getOrder()` 升序排列。
- **链末端是 ChatModel**——当所有 Advisor 都调用 `nextCall` 后，实际调用 Model（真实形态：链末端是两个 final 类 `ChatModelCallAdvisor`/`ChatModelStreamAdvisor`，由它们发起模型调用——javap 实证，全表见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §4.1]）。

### 3.3 StreamAdvisorChain 实现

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

### 7.1 流式中的 before/after 不对称

在同步模式下，`before` 和 `after` 是配对的。但在流式模式下：

> ⚠ **形态警示**：下面代码用单参 `before(request)`/`after(response)` 是**示意写法**——2.0.0 真实形态没有这对单参方法（BaseAdvisor 的 before/after 是双参且已实证存在，直接实现 StreamAdvisor 则只有 `adviseStream(request, chain)`）。看结构即可：**装配逻辑在订阅前、逐帧逻辑在 map 里**，真实签名见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]。

```java
// 流式（示意）：before 在订阅前执行，after 对每个 chunk 执行
@Override
public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                                               StreamAdvisorChain chain) {
    // before 阶段：装配时执行
    ChatClientRequest processed = before(request);

    // after 阶段：对每个流式 chunk 执行
    return chain.nextStream(processed)
        .map(this::after)
        .doOnComplete(() -> {
            // 流结束后的清理逻辑
            log.info("流式完成");
        })
        .doOnCancel(() -> {
            log.info("流式被取消");
        });
}
```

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
// 执行顺序不确定！
```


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
5. 本文的 `BaseAdvisor` 是讲解用的简化示意模型——2.0 真实接口是直接实现 `CallAdvisor`/`StreamAdvisor` 并通过 `chain.nextCall()`/`nextStream()` 传递控制（权威口径见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]）。
6. **生产级 Advisor 必须考虑**——短路、错误处理、流式聚合、上下文清理。

### 合上书自测

1. `BaseAdvisor` 在 2.0.0 中是抽象类还是接口？它的 `before`/`after` 各有几个参数、参数类型是什么？
2. `Advisor` 接口继承自 Spring Framework 的哪个接口？不写 `getOrder()` 时 Advisor 的 order 值从哪来？
3. `CallAdvisorChain` 除 `nextCall` 外还有哪两个方法？`copy(CallAdvisor)` 的用途是什么？
4. `ChatClientRequest` 是普通类还是 record？想"基于旧请求改 Prompt 得到新请求"，`mutate()` 与 `copy()` 各返回什么、各适合什么场景？

下一篇进入 [04-Agent状态管理]——Advisor 之上，会话状态与跨请求上下文怎么管（测试 Advisor 的正确姿势在 [教程 17-测试策略/00-单元测试]，与 TestObservationRegistry 观测测试见 [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传]）。
