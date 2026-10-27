# Prompt 缓存与 KV Cache 深度解析

> 「本文是对 [教程 15-架构师进阶/11-Agent性能优化 §2-§5] 的深入展开」

> **定位**：系统讲解 LLM 推理引擎的 Prompt Caching 机制——服务端 KV Cache 复用、OpenAI/Anthropic 的缓存 API、缓存命中条件，以及如何在 Agent 系统中设计 Prompt 结构最大化缓存命中率。
>
> **读者画像**：Agent 已经处理大量长上下文请求，Prompt 中有大量重复内容（System Prompt、Few-shot 示例、长文档），希望降低延迟和成本的资深开发者。


## 1. 什么是 Prompt Caching

先与语义缓存划清边界：**Prompt Caching 不是应用侧的语义缓存**——语义缓存（本夹 00 篇，L3）在应用层用相似度判断"要不要发这次请求"，省掉的是**整次 LLM 调用**；Prompt Cache（本篇，L4）在**推理服务内部**复用重复前缀的 KV 计算，省不掉调用（请求照发、照常计费入口 token），省的是计算时间和部分费用。两者作用层不同、命中判据不同（语义相似 vs 前缀逐字节一致），生产上叠加使用。

### 1.1 问题：重复计算的开销

先看无 Prompt Caching 的开销——每个请求都从头算：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ1["请求 1<br/>System: 你是助手（500 tokens）<br/>+ 用户问题 A"] --> KVC1["计算 KV Cache<br/>~500ms"] --> RESP1["响应 A"]
    REQ2["请求 2<br/>System: 你是助手（500 tokens）<br/>+ 用户问题 B"] --> KVC2["重新计算 KV Cache<br/>~500ms（重复！）"] --> RESP2["响应 B"]
```

两个请求的 System 部分一字不差，KV 却各算各的——重复的那 500ms 纯属浪费。

再看有 Prompt Caching 的命运——System 的 KV 只算一次：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ3["请求 1<br/>System + 问题 A"] --> KVC3["计算 KV + 缓存"] --> CACHE_STORE["缓存 System 的 KV"] --> RESP3["响应 A"]
    REQ4["请求 2<br/>System + 问题 B"] --> REUSE["复用缓存的 KV<br/>~0ms！"] --> RESP4["响应 B"]
    style REUSE fill:#c8e6c9
```

两图对照：省的就是"公共前缀的重复计算"——这正是下一节"固定内容放前面"（§5.1）的全部物理基础。

### 1.2 收益

| 指标 | 无缓存 | 有缓存 | 改善 |
|------|--------|--------|------|
| 首 Token 延迟 (TTFT) | 500ms | 50ms | 10x |
| 输入 Token 成本 | $2.5/1M | $0.30/1M（缓存命中） | 8x |
| 吞吐量 | 基线 | +300% | 4x |


## 2. 工作原理

### 2.1 KV Cache 回顾

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    PROMPT["Prompt: [System(500T) + History(1000T) + User(50T)]"]
    PROMPT --> LAYER["Transformer Layer"]

    LAYER --> COMPUTE["计算 K, V 向量"]
    COMPUTE --> KV1["System 的 KV: [500, d]"]
    COMPUTE --> KV2["History 的 KV: [1000, d]"]
    COMPUTE --> KV3["User 的 KV: [50, d]"]

    KV1 --> ATTENTION["注意力计算"]
    KV2 --> ATTENTION
    KV3 --> ATTENTION

    KV1 -.->|"如果 System 不变<br/>可以缓存复用"| CACHE["KV Cache"]
    KV2 -.->|"如果 History 不变<br/>也可以缓存"| CACHE

    style KV1 fill:#c8e6c9
    style CACHE fill:#fff9c4
```

### 2.2 缓存命中条件

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    CHECK["缓存命中条件"]

    CHECK --> PREFIX["1. 前缀完全匹配"]
    CHECK --> MODEL["2. 相同模型版本"]
    CHECK --> LENGTH["3. 达到最小长度<br/>（OpenAI: 1024+ tokens）"]
    CHECK --> FRESH["4. 缓存未过期<br/>（5-10 分钟）"]

    PREFIX --> DETAIL["逐 Token 对比<br/>从第一个 Token 开始<br/>直到第一个不同"]

    style PREFIX fill:#c8e6c9
    style LENGTH fill:#fff9c4
```

**关键点**：缓存是**前缀匹配**——只要 Prompt 的开头部分完全相同，该部分就能命中缓存。一旦出现不同的 Token，从该点开始全部失效。


## 3. OpenAI Prompt Caching

### 3.1 自动缓存

OpenAI 的 GPT-4o 会**自动**对超过 1024 tokens 的前缀进行缓存，无需额外 API 参数。

```java
@Service
public class OptimizedAgentService {

    // 固定的 System Prompt（会被自动缓存）
    private static final String CACHED_SYSTEM_PROMPT = """
        你是一个专业的 Java 技术助手。

        你的职责：
        1. 回答 Spring Boot、Spring AI 相关问题
        2. 提供代码示例和最佳实践
        3. 审查代码质量

        你必须遵循的规则：
        （此处放置大量固定规则，约 2000 tokens）
        ...
        """;

    public String ask(String userQuestion) {
        return chatClient.prompt()
            .system(CACHED_SYSTEM_PROMPT)       // 前缀固定 → 缓存
            .user(userQuestion)                  // 变化部分
            .call()
            .content();
    }
}
```

### 3.2 从 API 响应中查看缓存命中

```java
ChatResponse response = chatClient.prompt()
    .system(CACHED_SYSTEM_PROMPT)
    .user(question)
    .call()
    .chatResponse();

Usage usage = response.getMetadata().getUsage();

// 查看缓存命中的 Token 数（2.0 真实方法：getCacheReadInputTokens()）
int promptTokens = usage.getPromptTokens();                 // 总输入
long cachedTokens = usage.getCacheReadInputTokens();        // 缓存命中的部分

log.info("总输入: {}, 缓存命中: {}, 实际计费输入: {}",
    promptTokens, cachedTokens, promptTokens - cachedTokens);

// 成本计算
double inputCost = (promptTokens - cachedTokens) * 0.0000025;  // 正常价
double cachedCost = cachedTokens * 0.00000125;                   // 半价
double totalCost = inputCost + cachedCost;
```

上面读缓存命中数的两个方法来自 `Usage` 接口，规格如下（已对本地 `spring-ai-model/2.0.0` jar javap 实证；获取入口 `ChatResponse.getMetadata().getUsage()` 同样实证存在）。

**`org.springframework.ai.chat.metadata.Usage`（接口）**：

| 方法 | 返回类型 | 默认方法 | 含义 |
|---|---|---|---|
| `getPromptTokens()` | `Integer` | 否（抽象） | 总输入 Token 数（含缓存命中部分） |
| `getCompletionTokens()` | `Integer` | 否（抽象） | 输出 Token 数 |
| `getTotalTokens()` | `Integer` | 是 | 输入+输出总数 |
| `getCacheReadInputTokens()` | `Long` | 是 | **前缀缓存命中**的输入 Token 数（本节主角） |
| `getCacheWriteInputTokens()` | `Long` | 是 | 写入缓存的输入 Token 数（Anthropic 写入价 1.25x 就按它计） |
| `getNativeUsage()` | `Object` | 否（抽象） | 供应商原生 usage 对象（各家结构不同） |

注意返回类型是**包装类型**（`Integer`/`Long`）：赋给 `int`/`long` 靠自动拆箱，若供应商未上报缓存维度（如未启用缓存的请求），`getCacheReadInputTokens()` 可能为 `null`——直接参与算术运算会 NPE，生产代码判空后再运算。


## 4. Anthropic Prompt Caching

### 4.1 显式缓存标记

Anthropic 的 Claude 需要显式标记要缓存的段落：

```java
// 概念代码：Anthropic 需要显式标记缓存断点（cache_control 参数）。
// 缓存标记是 Provider 专用能力，经 API 请求参数/头部透传，不属于 Spring AI Message API
//（SystemMessage/UserMessage 均无 withCache/of 方法）；此处仅展示真实的消息构造。
@Service
public class ClaudeCacheService {

    private final ChatClient claudeClient;

    public Mono<String> askWithCache(String userQuestion,
                                      List<Document> ragDocuments) {

        // 构建消息：System Prompt 与 RAG 文档是相对固定内容（可命中前缀缓存）
        Prompt prompt = Prompt.builder()
            .messages(
                new SystemMessage("""
                    你是专业助手。
                    （大量固定内容，~3000 tokens）
                    """),
                new UserMessage("参考文档：\n" + formatDocuments(ragDocuments)),
                new UserMessage(userQuestion)
            )
            .build();

        return Mono.fromCallable(() ->
            claudeClient.prompt(prompt).call().content()
        );
    }
}
```

### 4.2 缓存断点策略

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    PROMPT["Prompt 结构"]

    PROMPT --> BP1["缓存断点 1<br/>System Prompt 之后"]
    BP1 --> DESC1["固定不变<br/>缓存有效期 5 分钟"]

    PROMPT --> BP2["缓存断点 2<br/>Few-shot 示例之后"]
    BP2 --> DESC2["相对固定<br/>同一批示例"]

    PROMPT --> BP3["缓存断点 3<br/>RAG 文档之后"]
    BP3 --> DESC3["同一文档集查询时可复用"]

    PROMPT --> NOCACHE["不缓存部分<br/>用户输入"]
    NOCACHE --> DESC4["每次变化"]

    style BP1 fill:#c8e6c9
    style BP2 fill:#c8e6c9
    style BP3 fill:#bbdefb
    style NOCACHE fill:#ffcdd2
```


## 5. Prompt 结构优化策略

### 5.1 原则：固定内容放前面

先看错误排布——变化内容在前：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    B1["用户输入（变化）"] --> B2["System Prompt（固定）"] --> B3["Few-shot（固定）"]
    B1 -.->|"前缀每请求都变"| B_RESULT["缓存命中率：0%"]
    style B_RESULT fill:#ffcdd2
```

再看正确排布——固定内容在前：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    G1["System Prompt（固定）"] --> G2["Few-shot（固定）"] --> G3["RAG 文档（半固定）"] --> G4["用户输入（变化）"]
    G1 -.->|"前缀跨请求稳定"| G_RESULT["缓存命中率：60-80%"]
    style G_RESULT fill:#c8e6c9
```

两图对照：KV 缓存按**前缀**命中——固定内容放前面，缓存从第一个 token 就开始命中；变化内容放前面，等于每个请求都从零算起。排布顺序就是命中率。

### 5.2 分层 Prompt 装配器

§3.1 是只有一个固定 System Prompt 的基础案例；真实 Agent 的 Prompt 由六层内容拼成，缓存友好的装配顺序是企业级形态——下面这个装配器把 §5.1 的原则固化成代码。

```java
@Service
public class CacheAwarePromptBuilder {

    /**
     * 构建 Prompt 时，将内容按缓存友好性排序
     */
    public Prompt buildForCache(
            String systemPrompt,
            List<String> fewShotExamples,
            List<Document> ragDocuments,
            String userInput,
            List<ToolCallback> tools) {

        List<Message> messages = new ArrayList<>();

        // Layer 1: System Prompt（几乎不变 → 缓存友好）
        messages.add(new SystemMessage(systemPrompt));

        // Layer 2: Few-shot 示例（相对不变 → 缓存友好）
        if (!fewShotExamples.isEmpty()) {
            StringBuilder examples = new StringBuilder("示例：\n");
            for (String example : fewShotExamples) {
                examples.append(example).append("\n\n");
            }
            messages.add(new UserMessage(examples.toString()));
        }

        // Layer 3: 工具定义（半固定 → 缓存友好）
        // Spring AI 自动将工具定义放在 System 之后

        // Layer 4: RAG 文档（同一会话内可能复用）
        if (!ragDocuments.isEmpty()) {
            String docText = ragDocuments.stream()
                .map(Document::getText)
                .collect(Collectors.joining("\n---\n"));
            messages.add(new UserMessage("参考信息：\n" + docText));
        }

        // Layer 5: 对话历史（渐进增长）

        // Layer 6: 用户输入（每次变化 → 放最后）
        messages.add(new UserMessage(userInput));

        return new Prompt(messages);
    }
}
```

### 5.3 Few-shot 示例的缓存策略

```java
// 错误：每次随机选择示例
public List<String> getRandomExamples(int n) {
    return allExamples.stream()
        .shuffle()
        .limit(n)
        .toList();
    // → 每次不同，缓存失效
}

// 正确：按主题哈希选择，同一主题的查询用同样的示例
public List<String> getStableExamples(String queryTopic, int n) {
    int hash = queryTopic.hashCode();
    // 基于哈希确定性选择
    return selectDeterministic(allExamples, hash, n);
    // → 同主题查询用相同示例 → 缓存命中
}
```


## 6. 多会话缓存复用

### 6.1 共享 KV Cache

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph SESSION["多会话场景"]
        S1["会话 1: 问 Spring DI"]
        S2["会话 2: 问 Spring AOP"]
        S3["会话 3: 问 Spring MVC"]
    end

    SHARED["共享 System Prompt<br/>+ Spring 知识库<br/>~5000 tokens"]

    S1 --> SHARED
    S2 --> SHARED
    S3 --> SHARED

    SHARED --> CACHE["服务端 KV Cache"]
    CACHE --> SAVE["只计算一次<br/>复用于 3 个会话"]

    style SHARED fill:#c8e6c9
    style CACHE fill:#fff9c4
    style SAVE fill:#c8e6c9
```

### 6.2 实现

```java
@Service
public class SharedKnowledgeService {

    // 领域知识库：跨所有用户共享
    private static final String SHARED_KNOWLEDGE = """
        ## Spring Boot 4.1 核心知识
        （~3000 tokens 的固定知识库）
        ...
        """;

    public Mono<String> ask(String userSpecificContext, String question) {
        return Mono.fromCallable(() ->
            chatClient.prompt()
                .system(SHARED_KNOWLEDGE)    // 跨用户缓存
                .user(userSpecificContext)   // 用户上下文
                .user(question)              // 当前问题
                .call()
                .content()
        );
    }
}
```


## 7. 缓存监控

### 7.1 关键指标

```java
@Component
public class CacheMetricsTracker {
    private final MeterRegistry metrics;

    public CacheMetricsTracker(MeterRegistry metrics) {
        this.metrics = metrics;
    }

    public void record(Usage usage) {
        long total = usage.getPromptTokens();             // 总输入
        long cached = usage.getCacheReadInputTokens();    // 缓存命中（2.0 真实方法）
        long billable = total - cached;

        // 缓存命中率
        double hitRate = total > 0 ? (double) cached / total : 0;
        metrics.gauge("prompt_cache.hit_rate", hitRate);

        // 节省成本（正常价 - 缓存价）
        double savedCost = cached * (0.0000025 - 0.00000125);
        metrics.counter("prompt_cache.cost_saved").increment(savedCost);

        // 节省延迟（约每 token 节省 0.5ms）
        long savedLatencyMs = (long) (cached * 0.5);
        metrics.counter("prompt_cache.latency_saved_ms").increment(savedLatencyMs);
    }
}
```

### 7.2 命中率优化迭代

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    MONITOR["监控命中率<br/>当前: 45%"]
    MONITOR --> ANALYZE["分析未命中原因"]

    ANALYZE --> A1["System Prompt 太短<br/>（< 1024 tokens）"]
    ANALYZE --> A2["Few-shot 每次变化"]
    ANALYZE --> A3["RAG 文档顺序不稳定"]
    ANALYZE --> A4["请求间隔 > 5 分钟<br/>缓存过期"]

    A1 --> FIX1["扩大 System Prompt<br/>→ 命中率 +15%"]
    A2 --> FIX2["固定 Few-shot 选择<br/>→ +10%"]
    A3 --> FIX3["稳定文档排序<br/>→ +8%"]
    A4 --> FIX4["增加请求频率<br/>或使用会话亲和性<br/>→ +5%"]

    style MONITOR fill:#fff9c4
    style FIX1 fill:#c8e6c9
    style FIX2 fill:#c8e6c9
```


## 8. 常见陷阱

### 8.1 差一个字就全部失效

```java
// 错误：日期放在 System Prompt 中
String systemPrompt = """
    今天是 2024-01-15。  // ← 这个每天变，导致整个 System Prompt 缓存失效
    你是助手。
    """;

// 正确：日期放在 User Message 中
String systemPrompt = """
    你是助手。
    （固定内容，~2000 tokens）
    """;

String userMessage = "今天是 2024-01-15。" + userQuestion;
```

### 8.2 工具定义顺序影响缓存

```java
// 错误：工具列表顺序随机
List<ToolCallback> tools = allTools.stream()
    .filter(t -> isRelevant(t, query))
    .toList(); // 顺序可能不同 → 缓存失效

// 正确：固定顺序（ToolCallback 无 getName()，经 getToolDefinition().name() 取名称）
List<ToolCallback> tools = allTools.stream()
    .filter(t -> isRelevant(t, query))
    .sorted(Comparator.comparing(t -> t.getToolDefinition().name()))
    .toList();
```

### 8.3 JSON 格式的微差异

```java
// 错误：Map 的遍历顺序不确定
String ragSection = ragDocs.stream()
    .collect(Collectors.toMap(Document::getId, Document::getText))
    .toString(); // HashMap 无序 → 每次序列化结果可能不同

// 正确：使用有序结构
String ragSection = ragDocs.stream()
    .sorted(Comparator.comparing(Document::getId))
    .map(d -> d.getId() + ": " + d.getText())
    .collect(Collectors.joining("\n"));
```


## 9. 成本-收益分析

### 9.1 缓存写入成本

Anthropic 的缓存写入比正常输入贵 25%（1.25x），但后续读取只需 10%（0.1x）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    COST["缓存成本分析"]

    COST -->|"写一次：1.25x 贵"| WRITE["首次写入<br/>3000 tokens × $3.125/1M = $0.009375<br/>（比正常贵 25%）"]
    WRITE -->|"读 N 次：每次 0.1x"| READ["后续每次读取<br/>3000 tokens × $0.25/1M = $0.00075<br/>（正常价的 10%）"]
    READ -->|"N > 12.5 次回本"| BREAK["盈亏平衡点<br/>$0.009375 / $0.00075 = 12.5 次<br/>第 13 次开始赚钱"]

    style WRITE fill:#fff9c4
    style READ fill:#c8e6c9
    style BREAK fill:#c8e6c9
```

### 9.2 何时启用缓存

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    DECIDE["是否启用 Prompt Cache？"]

    DECIDE --> Q1{"同一前缀<br/>被复用几次？"}
    Q1 -->|"< 3 次"| SKIP["不值得<br/>写入成本 > 节省"]
    Q1 -->|"> 10 次/5min"| ENABLE["✓ 强烈推荐"]

    DECIDE --> Q2{"System Prompt > 1024 tokens？"}
    Q2 -->|"是"| ENABLE
    Q2 -->|"否"| SKIP

    DECIDE --> Q3{"请求频率 > 1/min？"}
    Q3 -->|"是"| ENABLE
    Q3 -->|"否<br/>缓存会过期"| SKIP

    style ENABLE fill:#c8e6c9
    style SKIP fill:#ffcdd2
```


## 9.5 适用场景与不适用场景

**适用场景**：System Prompt 与工具 Schema 稳定、多轮会话复用同一前缀（客服/助手类——KV Cache 命中率的主场）；同一长前缀被高频复用（RAG 模板、few-shot 示例库）；对首 token 延迟（TTFT）与成本都敏感的线上服务。判据一句话：**前缀越稳定、复用越高频，缓存收益越大**——§8 的四陷阱反过来读就是适用性检查表。

**不适用场景**：前缀高频变化（每请求动态注入时间戳/用户名在前缀头部——一个字符之差缓存全失效，前缀稳定性设计见本篇 §3）；单发短请求（无复用可言，缓存管理本身是负资产）；供应商不支持显式缓存标记且计费不区分缓存命中（省不了钱，白管缓存态）。语义缓存（按相似度命中）与本篇的 KV/Prompt 缓存（按前缀精确命中）是两层——需要模糊命中看 [教程 15-架构师进阶/01-语义缓存实现]。

## 10. 总结

Prompt Caching 是降低 Agent 成本和延迟的高效手段：

1. **固定内容放前面**——System → Few-shot → Tools → RAG → History → User Input。
2. **OpenAI 自动缓存，Anthropic 需显式标记**——注意 API 差异。
3. **前缀匹配是核心**——任何一个 Token 不同，从该点全部失效。
4. **注意微差异**——日期、JSON 顺序、工具顺序都会破坏缓存。
5. **监控缓存命中率**——目标 60%+，低于 40% 需要优化。
6. **盈亏平衡**——同一前缀被复用 13 次以上才值得缓存写入。

**下一篇**：[03-多级缓存架构](03-多级缓存架构.md) — 把语义缓存、KV Cache 与业务缓存组织成分层体系（批量推理降本在 12 篇等你）。

### 合上书自测

1. 语义缓存（本夹 00 篇）和 Prompt Cache（本篇）分别省掉的是什么？一个请求命中了 Prompt Cache，还会产生输入 Token 费用吗？
2. 为什么把"今天的日期"放进 System Prompt 会摧毁缓存命中？正确做法是什么？
3. `Usage.getCacheReadInputTokens()` 的返回类型是什么？生产代码直接拿它做减法会有什么隐患？
4. OpenAI 和 Anthropic 在缓存触发方式上的核心差异是什么？这个差异如何影响 Prompt 结构设计？
5. Few-shot 示例"每次随机选 N 条"错在哪里？§5.3 的确定性选择用什么保证了同主题查询的示例稳定？
