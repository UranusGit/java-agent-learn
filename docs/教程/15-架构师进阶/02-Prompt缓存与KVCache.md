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

## 10. 企业级应用场景

> **本节做什么**：前文把 Prompt Cache 的机制链讲完了——原理与命中条件（§2）、OpenAI/Anthropic 两家口径（§3/§4）、缓存友好的 Prompt 层序（§5）、多会话复用（§6）、监控（§7）、陷阱（§8）与成本账（§9）——这些是"机制"；本节把它们装进真实企业的业务现场：每个行业里**同一段前缀被谁反复付费、断在哪一行、账单上哪两栏对不上**，并用六个 demo 把多轮命中、补全复用、跨会话共享、折扣总账、断裂现场、命中率监控各跑一遍。分工先钉死：§9.5 回答"这类业务要不要上 Prompt Cache"的**选型判断题**，本节回答"决定要上之后，前缀在各行业的命中、失效与计费现场长什么样"的**行业现场题**；同夹隔壁 [教程 15-架构师进阶/01-语义缓存实现 §10] 的场景域是"按相似度命中答案"的**语义缓存**（应用层），本篇场景全部聚焦**前缀逐字一致的 KV 复用与折扣计价**（推理引擎侧）——§1 开篇划的两层边界在这里继续生效，行业与落点刻意错开、零重叠。
>
> **实证边界（先读再跑）**：六个 demo 的命中判定、记账、折扣计算全是**确定性逻辑**（SHA-256 块哈希链账本），实跑输出可逐字复现；需要"模型回复"的地方由固定文案桩扮演并自我声明，**零真实 LLM 调用**。推理引擎内部（vLLM 的 PagedAttention、块表、显存淘汰）无法用桩复现——涉及引擎行为的结论正文给**结构形态档**并标注"以真实引擎实测为准"；demo 的分块用"行"当块（真实引擎按固定 token 数分块，如 vLLM 默认 16 tokens/块），粒度不同、命中判定规则一致；token 数用字符数做确定性近似（真实引擎用分词器），数字以你自己的实跑为准。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：同一段前缀被谁反复付费 | 卡点：为什么"调大窗口 / 换便宜模型"不够 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 银行/保险·在线客服 | 一次咨询七八轮,系统提示+历史每轮原样重发,输入成本随轮数线性涨 | 窗口越大重发越多,换模型不动结构——重复付费照旧 | 场景一 多轮前缀命中:历史段逐字复用,只算增量段（§2.2/§5.1） |
| 研发效能·IDE 代码补全 | 千万级补全请求携带同一个三行系统提示 | 一次"往头部塞时间戳"的发布让命中归零,接口却完全正常 | 场景二 stable/stamped 对照:一行字决定 100% 与 0%（§3.1/§8.1） |
| SaaS 知识库·多会话助手 | 数千会话共享同一段"系统提示+工具规范+知识摘要"长指令 | 按会话独立装配,同一段长前缀每会话重复计算 | 场景三 块级共享:缓存库去重,8 块替代 18 块（§6） |
| 全行业·FinOps 成本账房 | 月账单分出"缓存读/缓存写"栏,拿总输入×单价对不上账 | 折扣不是全单打折:命中段折扣价+未命中段全价+写入溢价三栏各算 | 场景四 双价目总账:未命中×全价+命中×折扣（§3.2/§9.1） |
| 平台工程·发布日命中崩塌 | 发布把"今天是 X"写进系统提示头部,命中率归零 | 接口全部"正常",没有断点定位就不知道是哪一行杀的 | 场景五 三摆放对照:首断点位置=根因行号（§8.1/§8.3） |
| 全行业·缓存治理值班 | 命中率从 72% 掉到 0,只有账单月末才知道 | 账单滞后一个月,用户体感滞后到下一次调用——报警要靠命中率曲线 | 场景六 Usage 命中率监控+40% 红线告警（§7.1/§7.2） |
| 电商·大促客服 | 话术模板周更,更新当天命率先崩后爬 | 整段重写模板=共享前缀全部作废 | 模板只追加不重排,版本行后置（§5.1） |
| 在线教育·答疑助教 | 同一门课讲义前缀整晚被上千学生复用 | 讲义段混入学生个性化信息,前缀失稳 | 讲义层固定前置,个性化后置（§5.1/§6） |
| 医疗·导诊预问诊 | 合规声明段必须逐字稳定才过审 | 声明段里嵌"当前日期/版本号"逐字不稳 | 日期与版本号后置到用户段（§8.1） |
| 政务·政策问答 | 政策文本整段进前缀,修订频繁 | 政策行放前缀头,每次修订全量失效 | 固定规程前置,政策版本行后置（§8.1/§5.1） |
| 游戏·NPC 对话 | 世界观设定+角色卡长前缀跨会话复用 | 每会话独立装配,设定段重复计算 | 场景三同款块级共享（§6.1） |
| 电信·工单助手 | 工单模板+工具规范前缀高频复用 | 前缀不足 1024 tokens,想缓存也够不着自动档门槛 | 模板段凑足最小长度再上缓存（§2.2） |
| 零售·会员营销文案 | "千人千面"的开头杀掉一切复用 | 会员名/等级拼在开头,每请求前缀全变 | 公共话术前置,千人千面后置（§5.1） |
| 法律·合同审查 | 条款库+few-shot 示例前缀本可固定 | few-shot 每次随机抽,示例段天天变 | 确定性示例选择（§5.3） |
| 采购/IT·供应商选型 | "支持缓存的供应商写入贵 25%,值不值" | 只比单价不按自家命中率算,选型拍脑袋 | 场景四 双价目总账按自家负载复算（§9） |

### 10.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一/二/三/五走 HTTP（curl 按文档顺序打），场景四/六是纯确定性逻辑、无 HTTP 面（纯 main 用 exec:java 直跑——场景性质判定见约定块）。全部场景**零真实 LLM 调用**：命中判定来自"行分块 + SHA-256 键链"的确定性账本（下面全文给出），命不命中、断在第几块、省多少钱都是纯计算，输出可逐字复现；"模型回复"由固定文案桩扮演并在文案里自我声明。缓存 demo 天然带状态（缓存的本质就是状态）：**场景一/二按文档给出的顺序执行 curl**（同一进程内先问的写回、后问的才可能命中，冷启动后照序重跑输出逐字复现）；**场景三/五端点自包含**（每次调用用全新缓存库，重复 curl 输出不变）；**场景四/六每次直跑都是全新进程**。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test142`、启动类 `ApplicationTest142`、路由前缀 `/test142/**`、profile 名与配置文件名 `application-test142.yaml` 逐字一致；工程号本身可以换（本篇 = **test142**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 60072` 后，执行 `export PORT=60072`，下文 curl 统一用 `http://localhost:$PORT/...`（60072 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。场景四/六不起 HTTP：`mvn -q compile exec:java -Dexec.mainClass=test.test142.billing.DiscountLedgerMain` 这样直跑。

骨架目录树（六个场景共用这一个工程，骨架在场景一前建好）：

```text
test142/
├── pom.xml                                      # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + client-chat
└── src/main/
    ├── java/test/test142/
    │   ├── ApplicationTest142.java              # 启动类:挂 profile test142(下面给出全文)
    │   ├── billing/
    │   │   └── DiscountLedgerMain.java          # 场景四:缓存折扣成本账(纯 main,exec:java 直跑)
    │   ├── controller/
    │   │   ├── BreakController.java             # 场景五:前缀断裂三摆放对照端点(自包含,可重复 curl)
    │   │   ├── CompleteController.java          # 场景二:stable/stamped 补全对照端点
    │   │   ├── SessionShareController.java      # 场景三:三会话共享长指令段端点(自包含)
    │   │   └── TurnController.java              # 场景一:多轮对话逐块判定端点
    │   ├── ledger/
    │   │   └── BlockLedger.java                 # 六场景共用内核:行分块+SHA-256 键链+命中记账(下面给出全文)
    │   ├── monitor/
    │   │   ├── HitRateMonitorMain.java          # 场景六:命中率监控的一天(纯 main,exec:java 直跑)
    │   │   └── UsageStubChatModel.java          # 场景六:带缓存维度 Usage 的桩模型(只覆写 call(Prompt))
    │   └── service/
    │       ├── CompletionCacheService.java      # 场景二:补全 Prompt 装配(stable/stamped 双模式)
    │       ├── MultiTurnService.java            # 场景一:会话历史+缓存友好装配(系统提示固定前置/新输入置尾)
    │       └── SharedPrefixService.java         # 场景三:共享前缀装配与三会话汇总
    └── resources
        └── application-test142.yaml             # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test142</artifactId>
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
        <!-- WebFlux 栈:场景一/二/三/五的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Spring AI 客户端抽象:场景六的 Usage 接口与 ChatClient 全靠它,
             传递依赖带入 spring-ai-model(Usage/Prompt/Message 所在)——本 demo 不连真实供应商,零 LLM 费用 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 场景一/二/三/五走 HTTP:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
            <!-- 场景四/六是纯确定性逻辑,不起 HTTP 面:纯 main 用 exec:java 直跑 -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.1.0</version>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置 application-test142.yaml 全文（无关自动配置全部关掉，上下文才起得来；`server.port: 0` = 随机端口，同机多 demo 不抢端口）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,模型是场景六的进程内桩(monitor 包)——把无关自动配置关掉,
      # 上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动类全文：

```java
// test/test142/ApplicationTest142.java —— 启动类:挂 profile test142,与 application-test142.yaml 逐字自洽
package test.test142;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test142 全部子包:ledger/service/controller 全被收进来
public class ApplicationTest142 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test142 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest142.class);
        app.setAdditionalProfiles("test142");
        app.run(args);
    }
}
```

六场景共用的确定性账本全文（先看它——后面六个场景的每一行输出都出自这一个类）：

```java
// test/test142/ledger/BlockLedger.java —— 六场景共用的前缀缓存确定性内核(§2 命中条件的可跑版)
// 它模拟的是推理引擎 KV Cache 的"前缀分块 + 哈希链"命中判定,三条规则与正文逐条对应:
//   ① 分块:Prompt 按行切成块(真实引擎按固定 token 数分块,如 vLLM 默认 16 tokens/块;
//      demo 用"行"当块是为了让每块在输出里可读——粒度不同,命中判定规则完全一致);
//   ② 哈希链:块 i 的缓存键 = sha256(块 i-1 的键 + 块 i 的文本),从虚拟根 ROOT 起链。
//      这是"前缀逐字一致才命中"的结构化表达:第 i 块文本相同但前面任何一块变过,
//      它的键也会变——所以 §8.1"差一个字就全部失效"不用写任何特判,键链自动兑现;
//   ③ 命中与写回:键在库里 = HIT(计缓存读);不在 = MISS(计全价,并把块写入库)。
// token 数用"字符数"做确定性近似(真实引擎用分词器逐 token 计数)——近似让输出可逐字复现,
// 且不影响命中判定本身:判定只看文本是否逐字一致,与 token 数无关。
package test.test142.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class BlockLedger {

    /** 单块判定结果:idx=块序号 / line=块文本 / verdict=HIT(缓存读)或 MISS(全价计算+写回) / key=缓存键前 8 位十六进制 / tokens=字符数近似 */
    public record LineVerdict(int idx, String line, String verdict, String key, int tokens) {}

    /** 一次请求的完整判定报告:blocks=逐块判定 / 后四项=聚合(hitRate 为字符串,避免浮点序列化位数漂移) */
    public record EvalReport(List<LineVerdict> blocks, int totalBlocks, int hitBlocks, int missBlocks,
                             int totalTokens, int hitTokens, String hitRate, String summary) {}

    /** 缓存库条目:tokens=块大小(字符近似) / writer=首个写入者(会话或标记)——命中计数不参与判定,只为账本可解释 */
    private record BlockRecord(int tokens, String writer) {}

    /** 缓存库本体:键 = 64 位十六进制 sha256。真实引擎的库在显存/分层存储里,这里是进程内 Map */
    private final Map<String, BlockRecord> store = new ConcurrentHashMap<>();

    /** Prompt 文本 → 块序列:按行切,丢空行(空行不进 KV,也没有缓存意义) */
    public static List<String> toLines(String prompt) {
        List<String> lines = new ArrayList<>();
        for (String raw : prompt.split("\n")) {
            String line = raw.trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** 哈希链的单步:父键(前一块的键,首块用虚拟根 ROOT)+ 本块文本 → 64 位十六进制键。
     *  为什么用"键进哈希"而不是对全文直接哈希:键链让"第 i 块的键"依赖前面所有块的内容,
     *  前缀一断,后面所有块的键全部换轨——判定规则无需任何"从头重扫"的特判 */
    public static String chainKey(String parentKey, String line) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((parentKey + "|" + line).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 在所有 JDK 都必备,不可能缺失", e);
        }
    }

    /** 对一次请求 Prompt 做逐块判定:命中的块计缓存读,未命中的块写回缓存库。
     *  writer 用于在库条目里记"这块最早是谁写的"(场景三看跨会话共享用) */
    public EvalReport evaluate(String writer, String prompt) {
        List<String> lines = toLines(prompt);
        List<LineVerdict> verdicts = new ArrayList<>(lines.size());
        String parentKey = "ROOT";          // 哈希链的虚拟根:第一块的父键,任何真实键都不会与它撞
        int hitBlocks = 0;
        int missBlocks = 0;
        int totalTokens = 0;
        int hitTokens = 0;
        int firstMissIdx = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String key = chainKey(parentKey, line);
            int tokens = line.length();     // token 数的确定性近似:1 字符 ≈ 1 token(真实引擎用分词器)
            totalTokens += tokens;
            boolean hit = store.containsKey(key);
            if (hit) {
                hitBlocks++;
                hitTokens += tokens;
            } else {
                missBlocks++;
                store.put(key, new BlockRecord(tokens, writer));   // 未命中即写回:真实引擎此处是"算 KV 并写入缓存"
                if (firstMissIdx < 0) {
                    firstMissIdx = i;
                }
            }
            verdicts.add(new LineVerdict(i, line, hit ? "HIT" : "MISS", key.substring(0, 8), tokens));
            parentKey = key;               // 链式推进:无论命中与否,下一块的父键都是本块键
        }
        // 首个断点位置是命中率诊断的核心线索(场景五整节都在讲它怎么被一行日期挪出来)
        String summary = firstMissIdx < 0
                ? "全命中"
                : "首个断点在第 " + firstMissIdx + " 块(" + hitBlocks + "/" + totalTokens + " tokens 命中)";
        double rate = totalTokens == 0 ? 0.0 : 100.0 * hitTokens / totalTokens;
        return new EvalReport(verdicts, lines.size(), hitBlocks, missBlocks,
                totalTokens, hitTokens, String.format(Locale.ROOT, "%.1f%%", rate), summary);
    }

    /** 缓存库里的块总数(去重后的键数)——场景三用它说明"三个会话只写了 8 块而不是 18 块" */
    public int storeSize() {
        return store.size();
    }
}
```

**场景一：银行/保险·在线客服——多轮对话的前缀命中，多轮追加只缓存增量段（§2.2/§5.1）**

**业务现场**：银行在线客服，一次咨询动辄七八轮；每轮请求都要把系统提示 + 全部历史原样重发给模型，输入 token 随轮数线性增长。输入侧成本的大头从来不是"用户这一句"，而是"每一轮都重发的同一大段"。**卡点**：调大上下文窗口只会让重发更多；换更便宜的模型不动 Prompt 结构，重复付费照旧。真正的问题是：这些重复内容能不能被推理引擎认出"我算过"。**落点与设计要点**：§2.2 的前缀命中条件 + §5.1 固定内容放前面。三条纪律——① 系统提示固定且全平台逐字一致（共享前缀）；② 历史按轮次原样追加、不重排不摘编（历史是天然的前缀增长段）；③ 新输入放最尾（断点永远落在增量上）。先看全景，注意第二轮断点落在哪里：

```mermaid
sequenceDiagram
    participant C as 客服客户端（curl）
    participant S as MultiTurnService<br/>（会话历史 + Prompt 装配）
    participant L as BlockLedger<br/>（块哈希链账本）
    participant K as 缓存库<br/>（键 → 块）

    C->>S: 第 1 轮「查一下我的信用卡账单。」
    S->>L: evaluate(cs-1001, 系统提示3行 + 用户行)
    L->>K: 逐块查键——4 块全 MISS
    L->>K: 写回 4 块（92a723dd / de7f0613 / 20758d4e / af5e23bb）
    L-->>S: 0/63 tokens 命中（0.0%）
    S-->>C: turnNo=1，全量计算
    Note over S,K: 本轮的回复行要等下一轮才第一次进 Prompt——现在它还不是任何前缀的一部分
    C->>S: 第 2 轮「刚才说的账单，最低还款是多少？」
    S->>L: evaluate(cs-1001, 系统提示3行 + 历史2行 + 新用户行)
    L->>K: 逐块查键——前 4 块键链逐字对上
    K-->>L: HIT ×4（92a723dd → af5e23bb 原键复用）
    L->>K: 写回 2 块增量（回复行 138349f0 / 新用户行 c5e201e3）
    L-->>S: 4/6 块命中（64.9%），断点在第 4 块
    S-->>C: turnNo=2，只算增量 34 tokens
```

```java
// test/test142/service/MultiTurnService.java —— 场景一:银行客服多轮对话,看"多轮追加只缓存增量段"
// 会话状态(历史轮次)按 sessionId 存内存:真实系统这里是会话存储,DB/Redis 均可,demo 用 Map 即可。
// Prompt 装配遵守 §5.1 的缓存友好层序:系统提示(固定)在最前,历史居中,新输入(每次变化)最后。
// 关键教学点在第二轮:上一轮的"回复"文本虽然早就存在于会话里,但它是这一轮才第一次进 Prompt——
// KV 缓存只认"各次请求 Prompt 里算过的前缀",没进过请求的文本永远不命中。
package test.test142.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import test.test142.ledger.BlockLedger;

@Service
public class MultiTurnService {

    /** 系统提示:三行固定内容,全平台所有客服会话共享同一前缀(§6 多会话复用的最小形态) */
    static final String SYSTEM_PROMPT = """
            你是银行客服助手，需遵守合规话术。
            禁止承诺收益，禁止引导线下交易。
            退款与挂账问题先核验身份再作答。""";

    /** 桩回复:真实系统此处是 LLM 生成的回答;demo 用固定文案声明自己的桩身份,保证输出可复现 */
    static final String STUB_REPLY = "客服[桩回复]：已登记您的诉求。";

    /** 会话历史:sessionId → 该会话历轮的(用户行, 回复行)序列,按轮次追加 */
    private final Map<String, List<String[]>> histories = new ConcurrentHashMap<>();

    private final BlockLedger ledger = new BlockLedger();   // 场景一带状态的缓存库:先问的写回,后问的命中

    /** 回复记录:turnNo=第几轮(1 起) / blocks=逐块判定 / 后四项=聚合指标 */
    public record TurnResponse(String sessionId, int turnNo, int historyTurns,
                               BlockLedger.EvalReport report) {}

    public TurnResponse turn(String sessionId, String userText) {
        List<String[]> history = histories.computeIfAbsent(sessionId, k -> new ArrayList<>());
        // 缓存友好装配:系统提示 → 历史轮次(用户行+回复行成对) → 本轮新输入
        StringBuilder prompt = new StringBuilder(SYSTEM_PROMPT);
        for (String[] turn : history) {
            prompt.append('\n').append(turn[0]);
            prompt.append('\n').append(turn[1]);
        }
        prompt.append('\n').append("用户：").append(userText);
        BlockLedger.EvalReport report = ledger.evaluate(sessionId, prompt.toString());
        int turnNo = history.size() + 1;
        // 本轮写进历史,供下一轮装配——注意写回历史的是"用户行+回复行"两行,
        // 回复行要到下一轮才会第一次出现在 Prompt 里(所以下一轮它是 MISS)
        history.add(new String[]{"用户：" + userText, STUB_REPLY});
        return new TurnResponse(sessionId, turnNo, history.size(), report);
    }
}
```

```java
// test/test142/controller/TurnController.java —— 场景一 HTTP 面:打一轮对话,看逐块命中判定
// POST /turn:同一 sessionId 打两次,第二轮的逐块判定就是"多轮只缓存增量段"的现场证据;
// 控制器只做参数转换并引用服务,缓存态与会话历史都在 MultiTurnService 里。
package test.test142.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test142.service.MultiTurnService;

@RestController
@RequestMapping("/test142")
public class TurnController {

    private final MultiTurnService multiTurn;

    // 构造器注入:服务单例,会话历史在服务内部的 Map 里,控制器自身无状态
    public TurnController(MultiTurnService multiTurn) {
        this.multiTurn = multiTurn;
    }

    /** 入参只带会话号与用户话:Prompt 怎么装配(层序/历史拼接)是服务端的事,不由调用方声明 */
    public record TurnRequest(String sessionId, String userText) {}

    /** 返回 TurnResponse:轮次 + 历史轮数 + 逐块判定报告——历史轮数让"多轮追加"在响应里自证 */
    @PostMapping("/turn")
    public MultiTurnService.TurnResponse turn(@RequestBody TurnRequest request) {
        // 返回逐块判定(blocks)而不只是命中率:断点在第几块,一眼可读——命中率只是它的汇总
        return multiTurn.turn(request.sessionId(), request.userText());
    }
}
```

✅ **跑一下**（两条按顺序：第 1 轮冷启动写回 → 第 2 轮看逐块命中）：

```bash
# 1) 第一轮:缓存库是空的,应全量计算并写回
curl -s -X POST http://localhost:$PORT/test142/turn \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"cs-1001","userText":"查一下我的信用卡账单。"}'
# 2) 第二轮:同一会话追加一问,系统提示+上一轮历史应逐字命中
curl -s -X POST http://localhost:$PORT/test142/turn \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"cs-1001","userText":"刚才说的账单，最低还款是多少？"}'
```

预期输出（两行逐字对照，顺序对应两条 curl）：

```
{"sessionId":"cs-1001","turnNo":1,"historyTurns":1,"report":{"blocks":[{"idx":0,"line":"你是银行客服助手，需遵守合规话术。","verdict":"MISS","key":"92a723dd","tokens":17},{"idx":1,"line":"禁止承诺收益，禁止引导线下交易。","verdict":"MISS","key":"de7f0613","tokens":16},{"idx":2,"line":"退款与挂账问题先核验身份再作答。","verdict":"MISS","key":"20758d4e","tokens":16},{"idx":3,"line":"用户：查一下我的信用卡账单。","verdict":"MISS","key":"af5e23bb","tokens":14}],"totalBlocks":4,"hitBlocks":0,"missBlocks":4,"totalTokens":63,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/63 tokens 命中)"}}
{"sessionId":"cs-1001","turnNo":2,"historyTurns":2,"report":{"blocks":[{"idx":0,"line":"你是银行客服助手，需遵守合规话术。","verdict":"HIT","key":"92a723dd","tokens":17},{"idx":1,"line":"禁止承诺收益，禁止引导线下交易。","verdict":"HIT","key":"de7f0613","tokens":16},{"idx":2,"line":"退款与挂账问题先核验身份再作答。","verdict":"HIT","key":"20758d4e","tokens":16},{"idx":3,"line":"用户：查一下我的信用卡账单。","verdict":"HIT","key":"af5e23bb","tokens":14},{"idx":4,"line":"客服[桩回复]：已登记您的诉求。","verdict":"MISS","key":"138349f0","tokens":16},{"idx":5,"line":"用户：刚才说的账单，最低还款是多少？","verdict":"MISS","key":"c5e201e3","tokens":18}],"totalBlocks":6,"hitBlocks":4,"missBlocks":2,"totalTokens":97,"hitTokens":63,"hitRate":"64.9%","summary":"首个断点在第 4 块(4/97 tokens 命中)"}}
```

**怎么读这两条输出**：第一条——4 块全 MISS（0/63），这是冷启动的写回成本，命中率为 0 是"第一次付费"；第二条——前 4 块 HIT（键 92a723dd→af5e23bb 与第一轮逐字一致），断点落在第 4 块：回复行（138349f0）**本轮才第一次进 Prompt**——它虽然在会话里存在了一轮，但 KV 缓存只认"各次请求 Prompt 里算过的前缀"，没进过请求的文本永远不命中（真实引擎对生成结果是否回写缓存各家行为不同，以实测为准；demo 取最保守口径）——新用户行（c5e201e3）是纯增量。64.9% 命中省下的 63 tokens，就是"每轮重发的固定段"——多轮会话成本曲线由此变平。失败排查：第二轮前 4 块不是 HIT → 检查两次请求的系统提示与会话历史是否逐字一致（重排/摘编过历史都会换键）；命中率数字对不上 → 你的 Prompt 文本与本文不一致，块 token 按字符近似计，以自己的实跑为准。

**场景二：研发效能·IDE 代码补全——系统提示词复用的成与败（§3.1/§8.1）**

**业务现场**：IDE 代码补全服务，每次键入都发请求，一天千万级；系统提示只有三行（引擎角色/项目约定/日志规范），但这三行被每一次请求原样携带——补全场景的前缀复用率上限全在它身上。**卡点**：补全对首 token 延迟极度敏感；而一次看似无害的发布——排查日志时往 Prompt 头部塞了"当前时间"行、忘了删——能让全部命中归零，且接口完全"正常"，只有账单和延迟曲线知道。**落点与设计要点**：§3.1（OpenAI 对 ≥1024 tokens 的前缀自动缓存）+ §8.1（差一个字全部失效）。demo 用 stable/stamped 双模式对照（stamped 的时间行用自增序列号模拟墙钟，保证输出可复现）：stable 三连打——冷启动 0%，之后每次 100%；stamped 打两次——时间行每次不同，键链从第 0 块换轨，**连同后面逐字相同的系统提示一起全灭**（对比两次 stamped 的块 1-4 键值：3f75b96b→1e0dfb3e，全换了）。

```java
// test/test142/service/CompletionCacheService.java —— 场景二:IDE 代码补全,系统提示词复用的成与败
// 两种模式对照 §8.1 的"差一个字就全部失效":
//   stable  —— 系统提示固定放最前,千万人共用的补全服务靠它把前缀命中率拉满;
//   stamped —— 模拟真实事故:发布时在 Prompt 头部塞了"当前时间"行(排查日志加的,忘了删)。
// 每个时间行内容都不同 → 第 0 块键每次都变 → 哈希链从根换轨,后面即使逐字相同也全部 MISS。
// 真实事故里时间是墙钟,demo 用自增序列号(09:00:01 → 09:00:02 → …)代替,保证输出可逐字复现。
package test.test142.service;

import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Service;

import test.test142.ledger.BlockLedger;

@Service
public class CompletionCacheService {

    /** IDE 补全的系统提示:三行,补全服务的全部请求共享——这是补全场景成本结构的全部秘密 */
    static final String IDE_SYSTEM_PROMPT = """
            你是 IDE 代码补全引擎，只输出补全片段。
            项目约定：Java 21、Spring Boot 4.1、Lombok。
            日志统一 SLF4J，禁止 System.out。""";

    /** 桩补全:真实系统此处是模型生成的续写片段;固定文案声明桩身份,保证输出可复现 */
    static final String STUB_COMPLETION = "补全[桩回复]：log.info(\"completed\");";

    /** 桩时钟:stamped 模式的"当前时间"。自增秒序列,同一进程内每次 stamped 请求都拿到不同值 */
    private final AtomicInteger fakeClock = new AtomicInteger(0);

    private final BlockLedger ledger = new BlockLedger();   // 场景二带状态的缓存库:stable 模式靠冷启动后的重复请求命中

    /** 回复记录:mode=请求模式 / completion=桩补全 / report=逐块判定 */
    public record CompletionResponse(String mode, String completion, BlockLedger.EvalReport report) {}

    public CompletionResponse complete(String mode, String codeLine) {
        StringBuilder prompt = new StringBuilder();
        if ("stamped".equals(mode)) {
            // 事故形态:时间行在 Prompt 最头部(第 0 块)——一行之差,后面所有块跟着换轨
            String stamp = "当前时间: 2026-11-17T09:00:" + String.format("%02d", fakeClock.incrementAndGet());
            prompt.append(stamp).append('\n');
        }
        prompt.append(IDE_SYSTEM_PROMPT).append('\n');
        prompt.append("当前行：").append(codeLine);
        BlockLedger.EvalReport report = ledger.evaluate("complete-" + mode, prompt.toString());
        return new CompletionResponse(mode, STUB_COMPLETION, report);
    }
}
```

```java
// test/test142/controller/CompleteController.java —— 场景二 HTTP 面:stable/stamped 两种模式对照
// 控制器只做参数转换并引用服务(路由前缀 /test142 与包根、profile 四处自洽之一);
// 补全命中判定、时间戳推进都在 CompletionCacheService 里,控制器不碰缓存态。
package test.test142.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test142.service.CompletionCacheService;

@RestController
@RequestMapping("/test142")
public class CompleteController {

    private final CompletionCacheService completion;

    // 构造器注入:服务单例内部持有缓存库与桩时钟,控制器自身无状态
    public CompleteController(CompletionCacheService completion) {
        this.completion = completion;
    }

    /** mode 取值 stable|stamped:stable 是正确形态,stamped 是 §8.1 的事故现场——对照实验的旋钮就这一个 */
    public record CompleteRequest(String mode, String codeLine) {}

    /** 返回 CompletionResponse:mode 回显 + 桩补全 + 逐块判定,HTTP 层不做任何加工 */
    @PostMapping("/complete")
    public CompletionCacheService.CompletionResponse complete(@RequestBody CompleteRequest request) {
        // 两种模式共用同一服务方法:差异只在 Prompt 装配(时间行加不加、加在哪),命中判定零特判
        return completion.complete(request.mode(), request.codeLine());
    }
}
```

✅ **跑一下**（五条按顺序：stable 三连 → stamped 两次）：

```bash
# 1-3) 正确形态:同一系统提示三连打——第 2 条起应全命中
for i in 1 2 3; do curl -s -X POST http://localhost:$PORT/test142/complete \
  -H "Content-Type: application/json" \
  -d '{"mode":"stable","codeLine":"int billable = total - cached;}"; done
# 4-5) 事故形态:头部塞时间行——两条都应全 MISS,且键值互不相同
for i in 1 2; do curl -s -X POST http://localhost:$PORT/test142/complete \
  -H "Content-Type: application/json" \
  -d '{"mode":"stamped","codeLine":"int billable = total - cached;}"; done
```

预期输出（五行逐字对照，顺序对应五条 curl）：

```
{"mode":"stable","completion":"补全[桩回复]：log.info(\"completed\");","report":{"blocks":[{"idx":0,"line":"你是 IDE 代码补全引擎，只输出补全片段。","verdict":"MISS","key":"6e60b473","tokens":22},{"idx":1,"line":"项目约定：Java 21、Spring Boot 4.1、Lombok。","verdict":"MISS","key":"ea3259de","tokens":36},{"idx":2,"line":"日志统一 SLF4J，禁止 System.out。","verdict":"MISS","key":"8aa698e4","tokens":25},{"idx":3,"line":"当前行：int billable = total - cached;","verdict":"MISS","key":"56ce4cb9","tokens":34}],"totalBlocks":4,"hitBlocks":0,"missBlocks":4,"totalTokens":117,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/117 tokens 命中)"}}
{"mode":"stable","completion":"补全[桩回复]：log.info(\"completed\");","report":{"blocks":[{"idx":0,"line":"你是 IDE 代码补全引擎，只输出补全片段。","verdict":"HIT","key":"6e60b473","tokens":22},{"idx":1,"line":"项目约定：Java 21、Spring Boot 4.1、Lombok。","verdict":"HIT","key":"ea3259de","tokens":36},{"idx":2,"line":"日志统一 SLF4J，禁止 System.out。","verdict":"HIT","key":"8aa698e4","tokens":25},{"idx":3,"line":"当前行：int billable = total - cached;","verdict":"HIT","key":"56ce4cb9","tokens":34}],"totalBlocks":4,"hitBlocks":4,"missBlocks":0,"totalTokens":117,"hitTokens":117,"hitRate":"100.0%","summary":"全命中"}}
{"mode":"stable","completion":"补全[桩回复]：log.info(\"completed\");","report":{"blocks":[{"idx":0,"line":"你是 IDE 代码补全引擎，只输出补全片段。","verdict":"HIT","key":"6e60b473","tokens":22},{"idx":1,"line":"项目约定：Java 21、Spring Boot 4.1、Lombok。","verdict":"HIT","key":"ea3259de","tokens":36},{"idx":2,"line":"日志统一 SLF4J，禁止 System.out。","verdict":"HIT","key":"8aa698e4","tokens":25},{"idx":3,"line":"当前行：int billable = total - cached;","verdict":"HIT","key":"56ce4cb9","tokens":34}],"totalBlocks":4,"hitBlocks":4,"missBlocks":0,"totalTokens":117,"hitTokens":117,"hitRate":"100.0%","summary":"全命中"}}
{"mode":"stamped","completion":"补全[桩回复]：log.info(\"completed\");","report":{"blocks":[{"idx":0,"line":"当前时间: 2026-11-17T09:00:01","verdict":"MISS","key":"f7866187","tokens":25},{"idx":1,"line":"你是 IDE 代码补全引擎，只输出补全片段。","verdict":"MISS","key":"3f75b96b","tokens":22},{"idx":2,"line":"项目约定：Java 21、Spring Boot 4.1、Lombok。","verdict":"MISS","key":"5b0f924a","tokens":36},{"idx":3,"line":"日志统一 SLF4J，禁止 System.out。","verdict":"MISS","key":"2f8efdf3","tokens":25},{"idx":4,"line":"当前行：int billable = total - cached;","verdict":"MISS","key":"a0df27f8","tokens":34}],"totalBlocks":5,"hitBlocks":0,"missBlocks":5,"totalTokens":142,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/142 tokens 命中)"}}
{"mode":"stamped","completion":"补全[桩回复]：log.info(\"completed\");","report":{"blocks":[{"idx":0,"line":"当前时间: 2026-11-17T09:00:02","verdict":"MISS","key":"3768f81f","tokens":25},{"idx":1,"line":"你是 IDE 代码补全引擎，只输出补全片段。","verdict":"MISS","key":"1e0dfb3e","tokens":22},{"idx":2,"line":"项目约定：Java 21、Spring Boot 4.1、Lombok。","verdict":"MISS","key":"d0f3e62e","tokens":36},{"idx":3,"line":"日志统一 SLF4J，禁止 System.out。","verdict":"MISS","key":"fdf1aafe","tokens":25},{"idx":4,"line":"当前行：int billable = total - cached;","verdict":"MISS","key":"493e419d","tokens":34}],"totalBlocks":5,"hitBlocks":0,"missBlocks":5,"totalTokens":142,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/142 tokens 命中)"}}
```

**怎么读这五行输出**：第 1 条 0/117 全量写回（冷启动）；第 2/3 条 100.0% 全命中——**补全服务稳态该有的样子**，三行系统提示 + 代码行全部复用；第 4/5 条均 0/142，且块 1-4 的键值两次不同（3f75b96b→1e0dfb3e 等）——时间行一变，哈希链从第 0 块换轨，后面即使逐字相同也全部重算。补全系统的系统提示是"复用率最高、最断不起"的前缀：它一断，断掉的是整个服务的成本模型。失败排查：stamped 也命中了 → 你的时间行没有真正每次变化；stable 不命中 → 系统提示文本两次请求不一致（空格/标点/全半角都算差异）。

**场景三：SaaS 知识库·多会话共享长指令段（§6）**

**业务现场**：SaaS 知识库助手，"系统提示 + 工具调用规范 + 行为约束 + 知识库摘要"是全会话共享的长指令段；每个会话只问自己的问题。**卡点**：按"会话"隔离装配，每个会话都把同一段长指令从头算一遍；"我们已经有缓存了"与"缓存到底省了几个块"是两回事——共享收益无人度量。**落点与设计要点**：§6 的块级共享。缓存库按**块键**去重：三个会话的共享前缀在库里只存一份（storeBlocks=8，不共享要 18 块），后两个会话各自命中 153 tokens（savedTokens=306）。共享前缀越长、会话越多，这笔账越夸张——这正是 §6.1 那张三会话共享图的数字化版本。端点自包含（每次调用全新缓存库），重复 curl 输出不变。

```java
// test/test142/service/SharedPrefixService.java —— 场景三:多会话共享长指令段(§6 的可跑版)
// 三个会话问不同问题,但共享同一段"系统提示 + 工具规范 + 知识库摘要"长前缀。
// 关键教学点:缓存库按"块键"去重——共享前缀在库里只存一份,三个会话的 KV 只算一次。
// 每次请求用全新缓存库(端点自包含):三个会话在同一个请求内按序冷启动,输出可重复 curl 复现。
package test.test142.service;

import java.util.List;

import org.springframework.stereotype.Service;

import test.test142.ledger.BlockLedger;

@Service
public class SharedPrefixService {

    /** 共享长前缀:五行,跨全部会话逐字一致(系统提示两行 + 工具规范一行 + 行为约束一行 + 知识库一行) */
    static final String SHARED_HEAD = """
            你是 Spring 技术支持助手，用中文回答。
            回答先给结论，再给步骤。
            工具调用规范：查资料用 searchDocs，要示例用 codeSample。
            禁止编造不存在的 API，引用必须给出处。
            知识库摘要：Spring 上下文核心是 BeanFactory 与 ApplicationContext 两级容器。""";

    /** 三个会话各自的问题(对应正文 §6.1 图里的 DI/AOP/MVC 三会话) */
    static final List<String> QUESTIONS = List.of(
            "什么是依赖注入？",
            "AOP 的织入时机有哪些？",
            "MVC 的请求参数怎么绑定？");

    /** 汇总记录:sessions=各会话逐块判定 / storeBlocks=缓存库去重块数(对比三会话总块数看共享收益) / savedTokens=后两个会话命中共享前缀省掉的 tokens */
    public record ShareSummary(List<BlockLedger.EvalReport> sessions, int storeBlocks, int totalBlocksIfNoShare, int savedTokens) {}

    public ShareSummary run() {
        BlockLedger ledger = new BlockLedger();   // 每次调用全新库:三个会话在本次请求内冷启动,端点可重复调用
        List<BlockLedger.EvalReport> reports = new java.util.ArrayList<>(QUESTIONS.size());
        int savedTokens = 0;
        for (String question : QUESTIONS) {
            // 装配与场景一同序:共享前缀在前,会话私有输入(每次变化)在最后
            String prompt = SHARED_HEAD + "\n用户问题：" + question;
            BlockLedger.EvalReport report = ledger.evaluate("session-" + (reports.size() + 1), prompt);
            reports.add(report);
            savedTokens += report.hitTokens();    // 命中的都是前面会话已写回的共享前缀块——这就是省掉的重复计算
        }
        int blocksIfNoShare = QUESTIONS.size() * (toLineCount(SHARED_HEAD) + 1);
        return new ShareSummary(reports, ledger.storeSize(), blocksIfNoShare, savedTokens);
    }

    /** 共享前缀的行数:数非空行(demo 装配保证它决定三个会话 Prompt 的公共块数) */
    static int toLineCount(String text) {
        return BlockLedger.toLines(text).size();
    }
}
```

```java
// test/test142/controller/SessionShareController.java —— 场景三 HTTP 面:一次 GET 跑三个会话,看共享收益
// 用 GET 因为端点自包含:三个会话的设定是常量、每次调用都用全新缓存库,重复 curl 输出逐字节不变。
package test.test142.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test142.service.SharedPrefixService;

@RestController
@RequestMapping("/test142")
public class SessionShareController {

    private final SharedPrefixService shared;

    // 构造器注入:共享逻辑全在服务里,控制器是纯入口
    public SessionShareController(SharedPrefixService shared) {
        this.shared = shared;
    }

    /** 无入参:三个会话的场景设定写在服务里(常量),一次调用跑完冷启动→共享命中的全过程 */
    @GetMapping("/sessions")
    public SharedPrefixService.ShareSummary sessions() {
        // 返回值里直接给出"共享 vs 不共享"的对照数(storeBlocks vs totalBlocksIfNoShare),
        // savedTokens 是后两个会话命中共享前缀省掉的 tokens——收益不是口号,是三个可审计的数
        return shared.run();
    }
}
```

✅ **跑一下**（一条 GET，可重复执行验证输出不变）：

```bash
# 三个会话(DI/AOP/MVC)共用五行共享前缀,一次调用跑完冷启动→共享命中的全过程
curl -s http://localhost:$PORT/test142/sessions
```

预期输出（真实输出的单行 JSON 原文）：

```
{"sessions":[{"blocks":[{"idx":0,"line":"你是 Spring 技术支持助手，用中文回答。","verdict":"MISS","key":"af5d313f","tokens":23},{"idx":1,"line":"回答先给结论，再给步骤。","verdict":"MISS","key":"4bb6c790","tokens":12},{"idx":2,"line":"工具调用规范：查资料用 searchDocs，要示例用 codeSample。","verdict":"MISS","key":"707de541","tokens":39},{"idx":3,"line":"禁止编造不存在的 API，引用必须给出处。","verdict":"MISS","key":"2b3124c6","tokens":21},{"idx":4,"line":"知识库摘要：Spring 上下文核心是 BeanFactory 与 ApplicationContext 两级容器。","verdict":"MISS","key":"efa5c448","tokens":58},{"idx":5,"line":"用户问题：什么是依赖注入？","verdict":"MISS","key":"c1ce28b2","tokens":13}],"totalBlocks":6,"hitBlocks":0,"missBlocks":6,"totalTokens":166,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/166 tokens 命中)"},{"blocks":[{"idx":0,"line":"你是 Spring 技术支持助手，用中文回答。","verdict":"HIT","key":"af5d313f","tokens":23},{"idx":1,"line":"回答先给结论，再给步骤。","verdict":"HIT","key":"4bb6c790","tokens":12},{"idx":2,"line":"工具调用规范：查资料用 searchDocs，要示例用 codeSample。","verdict":"HIT","key":"707de541","tokens":39},{"idx":3,"line":"禁止编造不存在的 API，引用必须给出处。","verdict":"HIT","key":"2b3124c6","tokens":21},{"idx":4,"line":"知识库摘要：Spring 上下文核心是 BeanFactory 与 ApplicationContext 两级容器。","verdict":"HIT","key":"efa5c448","tokens":58},{"idx":5,"line":"用户问题：AOP 的织入时机有哪些？","verdict":"MISS","key":"1a983a07","tokens":18}],"totalBlocks":6,"hitBlocks":5,"missBlocks":1,"totalTokens":171,"hitTokens":153,"hitRate":"89.5%","summary":"首个断点在第 5 块(5/171 tokens 命中)"},{"blocks":[{"idx":0,"line":"你是 Spring 技术支持助手，用中文回答。","verdict":"HIT","key":"af5d313f","tokens":23},{"idx":1,"line":"回答先给结论，再给步骤。","verdict":"HIT","key":"4bb6c790","tokens":12},{"idx":2,"line":"工具调用规范：查资料用 searchDocs，要示例用 codeSample。","verdict":"HIT","key":"707de541","tokens":39},{"idx":3,"line":"禁止编造不存在的 API，引用必须给出处。","verdict":"HIT","key":"2b3124c6","tokens":21},{"idx":4,"line":"知识库摘要：Spring 上下文核心是 BeanFactory 与 ApplicationContext 两级容器。","verdict":"HIT","key":"efa5c448","tokens":58},{"idx":5,"line":"用户问题：MVC 的请求参数怎么绑定？","verdict":"MISS","key":"301ef5cf","tokens":19}],"totalBlocks":6,"hitBlocks":5,"missBlocks":1,"totalTokens":172,"hitTokens":153,"hitRate":"89.0%","summary":"首个断点在第 5 块(5/172 tokens 命中)"}],"storeBlocks":8,"totalBlocksIfNoShare":18,"savedTokens":306}
```

**怎么读这条输出**：会话 1 是写回者，6 块全 MISS（0/166）；会话 2/3 的前 5 块键与会话 1 **逐字相同**（af5d313f→efa5c448）——同一份 KV 只算了一次，只有各自的问题行 MISS（89.5%/89.0%）；汇总 `storeBlocks:8` vs `totalBlocksIfNoShare:18`、`savedTokens:306`——三个会话只写了 8 块而不是 18 块，省下的 306 tokens 就是"长指令段被复用的部分"。失败排查：会话 2 没命中共享块 → 你的共享前缀文本与本文不一致（前缀命中认逐字一致，一个空格都不行）。

**场景四：全行业·FinOps——缓存折扣成本账（§3.2/§9.1）**

**业务现场**：月底对账，账单上"输入 tokens"与"缓存读/缓存写"分栏列出；财务拿"总输入 × 单价"一估，与账单对不上。**卡点**：折扣不是全单打折——命中段按折扣价、未命中段按全价，Anthropic 式还要单付写入溢价（1.25×）；公式错一格，预算差数倍。**落点与设计要点**：§3.2 的分栏公式（cost = 未命中段 × 全价 + 命中段 × 折扣价）+ §9.1 的写入溢价。价目数字全部取自正文：正常 $2.5/1M（§1.2）；OpenAI 式缓存读半价 $1.25/1M、写读同价（§3.2）；Anthropic 式缓存写 $3.125/1M（1.25×）、缓存读 $0.25/1M（0.1×）（§9.1）。单位用 μ$（1μ$ = $0.000001）：tokens ×（$/1M）恰好等于 μ$ 数，全程整数运算零浮点误差。**为什么按未命中段收费**：usage 的 promptTokens 是"含命中段"的总输入，直接乘全价会把折扣部分按全价高估——这就是 §3.2 那条公式存在的理由。

```java
// test/test142/billing/DiscountLedgerMain.java —— 场景四:缓存折扣成本账(§3.2 与 §9.1 的可跑版)
// 纯 main 直跑(不起 HTTP 也不进 Spring 上下文):mvn compile exec:java -Dexec.mainClass=test.test142.billing.DiscountLedgerMain
// 记账规则(与 §3.2 的成本公式逐字对应):账单按"未命中段全价 + 命中段折扣价"分两栏算——
//   cost = (promptTokens - cachedTokens) × 全价 + cachedTokens × 折扣价。
// 为什么必须分两栏:usage 的 promptTokens 是"含命中段"的总输入,直接乘全价会把折扣部分按全价高估。
// 单位用 μ$(微美元,1μ$ = 0.000001$):tokens × ($/1M) 恰好等于 μ$ 数,全程整数运算,零浮点误差。
// 价目数字全部取自正文:正常 $2.5/1M(§1.2);OpenAI 式缓存读半价 $1.25/1M(§3.2,写读同价);
// Anthropic 式缓存写 $3.125/1M(1.25x,§9.1)、缓存读 $0.25/1M(0.1x,§9.1)。
package test.test142.billing;

import java.util.Locale;

public class DiscountLedgerMain {

    /** 价目表(单位 $/1M tokens):正常价两家通用,折扣价按供应商分栏 */
    static final double PRICE_NORMAL = 2.5;
    static final double PRICE_OPENAI_CACHED = 1.25;
    static final double PRICE_ANTH_WRITE = 3.125;
    static final double PRICE_ANTH_READ = 0.25;

    /** 负载:同一 3000-token 系统提示 + 100-token 用户输入,连续 10 次(客服一天里同一话术前缀的缩影) */
    static final int SYSTEM_TOKENS = 3000;
    static final int USER_TOKENS = 100;
    static final int REQUESTS = 10;

    public static void main(String[] args) {
        // 价目先亮出来:成本账的第一课是"折扣价不是一个数,是三栏结构"——正常/缓存读/缓存写各归各
        System.out.println("[价目] 正常 " + PRICE_NORMAL + "$/1M | OpenAI式缓存读 " + PRICE_OPENAI_CACHED
                + "$/1M(半价,写读同价) | Anthropic式缓存写 " + PRICE_ANTH_WRITE + "$/1M(1.25x)/缓存读 "
                + PRICE_ANTH_READ + "$/1M(0.1x)");
        System.out.println("[负载] " + SYSTEM_TOKENS + " tokens 系统提示 + " + USER_TOKENS
                + " tokens 用户输入,连续 " + REQUESTS + " 次");
        System.out.println("--- 逐请求计费(单位 μ$,1μ$=0.000001$;tokens×$/1M 恰为 μ$ 数,全程整数运算) ---");
        long noCacheTotal = 0;
        long openAiTotal = 0;
        long anthropicTotal = 0;
        // 循环体是三本账并排走同一个负载:唯一的状态是"当前是第几次请求"——
        // 第 1 次三家口径各不相同(无缓存/OpenAI 持平/Anthropic 付写入溢价),第 2 次起才见折扣
        for (int n = 1; n <= REQUESTS; n++) {
            // 无缓存:每次全价
            long noCache = bill(SYSTEM_TOKENS + USER_TOKENS, PRICE_NORMAL);
            // OpenAI 式:第 1 次没有缓存可读(3000 ≥ 1024 的门槛满足,但库里还没有),第 2 次起前缀整段按半价
            long openAi = (n == 1)
                    ? bill(SYSTEM_TOKENS + USER_TOKENS, PRICE_NORMAL)
                    : bill(SYSTEM_TOKENS, PRICE_OPENAI_CACHED) + bill(USER_TOKENS, PRICE_NORMAL);
            // Anthropic 式:第 1 次写入付 1.25x 溢价,第 2 次起读缓存只付 0.1x
            long anthropic = (n == 1)
                    ? bill(SYSTEM_TOKENS, PRICE_ANTH_WRITE) + bill(USER_TOKENS, PRICE_NORMAL)
                    : bill(SYSTEM_TOKENS, PRICE_ANTH_READ) + bill(USER_TOKENS, PRICE_NORMAL);
            noCacheTotal += noCache;
            openAiTotal += openAi;
            anthropicTotal += anthropic;
            System.out.printf(Locale.ROOT, "第%2d次 无缓存=%6d | OpenAI式=%6d%s | Anthropic式=%6d%s%n",
                    n, noCache, openAi,
                    n == 1 ? "(首请求,库中无可读)" : "(3000x1.25+100x2.5)",
                    anthropic,
                    n == 1 ? "(写入,1.25x 溢价)" : "(3000x0.25+100x2.5)");
        }
        System.out.println("--- 总账(" + REQUESTS + " 次) ---");
        // 省百分比统一以"无缓存口径"为分母:对照基准只有一个,账才对得上
        System.out.printf(Locale.ROOT, "无缓存       = %7d μ$ = $%.6f%n", noCacheTotal, noCacheTotal / 1_000_000.0);
        System.out.printf(Locale.ROOT, "OpenAI 式    = %7d μ$ = $%.6f  (省 %.1f%%)%n",
                openAiTotal, openAiTotal / 1_000_000.0, 100.0 * (noCacheTotal - openAiTotal) / noCacheTotal);
        System.out.printf(Locale.ROOT, "Anthropic 式 = %7d μ$ = $%.6f  (省 %.1f%%)%n",
                anthropicTotal, anthropicTotal / 1_000_000.0,
                100.0 * (noCacheTotal - anthropicTotal) / noCacheTotal);
        System.out.println("[读法] 两家的折扣结构不同:OpenAI 写读同价、首请求即持平;"
                + "Anthropic 写入贵 25% 但读只付一折——负载里同一前缀被复用的次数越多,写入溢价摊得越薄。");
        System.out.println("[对账] 你的账单要对上本表:cost 必须 = 未命中段×全价 + 命中段×折扣价;"
                + "拿 promptTokens 总数直接乘全价,折扣部分会被高估(§3.2 公式的意义)。");
    }

    /** tokens × 单价($/1M) = μ$ 数:先乘后四舍五入,本表全部数字都是精确整数 */
    static long bill(int tokens, double pricePerMillion) {
        return Math.round(tokens * pricePerMillion);
    }
}
```

✅ **跑一下**（纯 main 直跑，不起 HTTP 也不进 Spring 上下文）：

```bash
# 场景四在工程根目录直跑:两本账并排走同一个负载
mvn -q compile exec:java -Dexec.mainClass=test.test142.billing.DiscountLedgerMain
```

预期输出（控制台原文）：

```
[价目] 正常 2.5$/1M | OpenAI式缓存读 1.25$/1M(半价,写读同价) | Anthropic式缓存写 3.125$/1M(1.25x)/缓存读 0.25$/1M(0.1x)
[负载] 3000 tokens 系统提示 + 100 tokens 用户输入,连续 10 次
--- 逐请求计费(单位 μ$,1μ$=0.000001$;tokens×$/1M 恰为 μ$ 数,全程整数运算) ---
第 1次 无缓存=  7750 | OpenAI式=  7750(首请求,库中无可读) | Anthropic式=  9625(写入,1.25x 溢价)
第 2次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 3次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 4次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 5次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 6次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 7次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 8次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第 9次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
第10次 无缓存=  7750 | OpenAI式=  4000(3000x1.25+100x2.5) | Anthropic式=  1000(3000x0.25+100x2.5)
--- 总账(10 次) ---
无缓存       =   77500 μ$ = $0.077500
OpenAI 式    =   43750 μ$ = $0.043750  (省 43.5%)
Anthropic 式 =   18625 μ$ = $0.018625  (省 76.0%)
[读法] 两家的折扣结构不同:OpenAI 写读同价、首请求即持平;Anthropic 写入贵 25% 但读只付一折——负载里同一前缀被复用的次数越多,写入溢价摊得越薄。
[对账] 你的账单要对上本表:cost 必须 = 未命中段×全价 + 命中段×折扣价;拿 promptTokens 总数直接乘全价,折扣部分会被高估(§3.2 公式的意义)。
```

**怎么读这份账**：第 1 次三家口径各不相同——无缓存 7750、OpenAI 式持平（库中无可读）、Anthropic 式 9625（写入溢价 25%）；第 2 次起折扣兑现：4000 vs 1000。总账 77500 → 43750（省 43.5%）→ 18625 μ$（省 76.0%）。Anthropic 第 1 次贵 25%，但每次读只付一折——**同一前缀被复用的次数越多，写入溢价摊得越薄**，这正是 §9.1 成本曲线的算术底座。失败排查：你复算对不上 → 检查是不是"总输入 × 单价"的错形态；出现小数 → 你的单位没用 μ$ 整数口径。

**场景五：平台工程·发布日命中崩塌——前缀断裂失效现场（§8.1/§8.3）**

**业务现场**：发布日命中率归零，接口全部"正常"，没人第一时间发现；根因往往是一行字——"今天是 X"被塞进系统提示（为排查日志加的，忘了删）。**卡点**：出事之后只能全量重测；没有断点定位，就不知道是哪一行杀的、杀到哪一行为止。**落点与设计要点**：§8.1/§8.3 的可跑版。三种摆放各跑"昨天 vs 今天"：date-head（日期打头）0/3 全灭；date-tail（日期挪尾）2/3——只有日期行重算；one-char-mid（前缀中部会员等级 V3→V4 一个字符）1/4——**断点后的块文本逐字未变也 MISS**：对比 day1/day2 的块 2/3 键值（2a0d87b2/1b005538 vs 8fd1b04d/7ebdfcd8），哈希链从断点换轨——前缀缓存的账本认键链、不认"文本像不像"，这是 §2.2"从该点开始全部失效"的结构化证据。**首个断点位置就是根因行号**：监控读到断点块序号，直接定位到 Prompt 第几行被谁改了。

```java
// test/test142/controller/BreakController.java —— 场景五:前缀断裂失效现场(§8.1/§8.3 的可跑版)
// 三种摆放对照,每种都跑"昨天 vs 今天"两次请求:
//   date-head    —— 日期行在 Prompt 最头部:一行之差,三块全灭(0/3 命中);
//   date-tail    —— 日期行挪到末尾:前面固定块照常命中,只有日期行重算(2/3 命中);
//   one-char-mid —— 前缀中部差一个字(会员等级 V3→V4):断点之后的块即使逐字未变也全部 MISS(1/4 命中),
//                   因为哈希链从断点换轨——"前缀缓存"缓存的是键链,不是文本集合。
// 每次请求用全新缓存库:昨天先跑(写回)、今天后跑(判定),端点自包含,重复 curl 输出不变。
package test.test142.controller;

import java.util.ArrayList;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test142.ledger.BlockLedger;

@RestController
@RequestMapping("/test142")
public class BreakController {

    /** 单摆放记录:name=摆放名 / day1=昨天(全量写回) / day2=今天(看命中率掉多少) / conclusion=一句话结论 */
    public record Placement(String name, BlockLedger.EvalReport day1,
                            BlockLedger.EvalReport day2, String conclusion) {}

    /** 三种摆放一起返回,lesson 是整节的教学锚 */
    public record BreakResponse(List<Placement> placements,
                                String lesson) {}

    private static final String SYS = "你是合规导购助手，话术须过审核。";
    private static final String ASK = "用户问题：这款洗碗机能耗等级是多少？";

    @GetMapping("/break")
    public BreakResponse breaks() {
        List<Placement> placements = new ArrayList<>();
        // 摆放一:日期打头(§8.1 的错误示范)——日期在第 0 块,每天一变,后面全部换轨。
        // 每种摆放各用独立缓存库:昨天的链写回后再判今天,库互不串扰,摆放之间互不污染
        BlockLedger ledgerA = new BlockLedger();
        var a1 = ledgerA.evaluate("day1", "今天是 2026-11-16。\n" + SYS + "\n" + ASK);
        var a2 = ledgerA.evaluate("day2", "今天是 2026-11-17。\n" + SYS + "\n" + ASK);
        placements.add(new Placement("date-head", a1, a2,
                "日期行打头:今天 0/3 命中——一行之差把后面全部拖下水"));
        // 摆放二:日期挪到末尾——固定内容在前(§5.1),只有日期行每天重算
        BlockLedger ledgerB = new BlockLedger();
        var b1 = ledgerB.evaluate("day1", SYS + "\n" + ASK + "\n今天是 2026-11-16。");
        var b2 = ledgerB.evaluate("day2", SYS + "\n" + ASK + "\n今天是 2026-11-17。");
        placements.add(new Placement("date-tail", b1, b2,
                "日期挪到末尾:今天 2/3 命中——只有日期行重算,固定前缀照常复用"));
        // 摆放三:前缀中部差一个字——本摆放的教学核心:day2 的第 2/3 块文本与 day1 逐字相同,
        // 但父键链已从断点换轨,键必不同 → 仍 MISS。前缀缓存的账本认键链,不认"文本像不像"
        BlockLedger ledgerC = new BlockLedger();
        var c1 = ledgerC.evaluate("day1", SYS + "\n面向会员等级 V3。\n回答须先结论后依据。\n" + ASK);
        var c2 = ledgerC.evaluate("day2", SYS + "\n面向会员等级 V4。\n回答须先结论后依据。\n" + ASK);
        placements.add(new Placement("one-char-mid", c1, c2,
                "中部差一个字(V3→V4):今天 1/4 命中——断点后的块文本未变也 MISS,缓存认键链不认文本"));
        return new BreakResponse(placements,
                "前缀缓存的失效是链式的:从第一个不同的块起,后面全部重算——固定内容前置 + 易变内容后置是唯一的解");
    }
}
```

✅ **跑一下**（一条 GET，端点自包含，可重复执行验证输出不变）：

```bash
# 三种摆放一次全跑:每种都先昨天(写回)再今天(判定)
curl -s http://localhost:$PORT/test142/break
```

预期输出（真实输出的单行 JSON 原文）：

```
{"placements":[{"name":"date-head","day1":{"blocks":[{"idx":0,"line":"今天是 2026-11-16。","verdict":"MISS","key":"587e6ccb","tokens":15},{"idx":1,"line":"你是合规导购助手，话术须过审核。","verdict":"MISS","key":"5750142f","tokens":16},{"idx":2,"line":"用户问题：这款洗碗机能耗等级是多少？","verdict":"MISS","key":"66b6ab84","tokens":18}],"totalBlocks":3,"hitBlocks":0,"missBlocks":3,"totalTokens":49,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/49 tokens 命中)"},"day2":{"blocks":[{"idx":0,"line":"今天是 2026-11-17。","verdict":"MISS","key":"34e35bc4","tokens":15},{"idx":1,"line":"你是合规导购助手，话术须过审核。","verdict":"MISS","key":"bf8f76e9","tokens":16},{"idx":2,"line":"用户问题：这款洗碗机能耗等级是多少？","verdict":"MISS","key":"7f98e08e","tokens":18}],"totalBlocks":3,"hitBlocks":0,"missBlocks":3,"totalTokens":49,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/49 tokens 命中)"},"conclusion":"日期行打头:今天 0/3 命中——一行之差把后面全部拖下水"},{"name":"date-tail","day1":{"blocks":[{"idx":0,"line":"你是合规导购助手，话术须过审核。","verdict":"MISS","key":"78e2191d","tokens":16},{"idx":1,"line":"用户问题：这款洗碗机能耗等级是多少？","verdict":"MISS","key":"a466eeb8","tokens":18},{"idx":2,"line":"今天是 2026-11-16。","verdict":"MISS","key":"ed81edcf","tokens":15}],"totalBlocks":3,"hitBlocks":0,"missBlocks":3,"totalTokens":49,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/49 tokens 命中)"},"day2":{"blocks":[{"idx":0,"line":"你是合规导购助手，话术须过审核。","verdict":"HIT","key":"78e2191d","tokens":16},{"idx":1,"line":"用户问题：这款洗碗机能耗等级是多少？","verdict":"HIT","key":"a466eeb8","tokens":18},{"idx":2,"line":"今天是 2026-11-17。","verdict":"MISS","key":"a0489db2","tokens":15}],"totalBlocks":3,"hitBlocks":2,"missBlocks":1,"totalTokens":49,"hitTokens":34,"hitRate":"69.4%","summary":"首个断点在第 2 块(2/49 tokens 命中)"},"conclusion":"日期挪到末尾:今天 2/3 命中——只有日期行重算,固定前缀照常复用"},{"name":"one-char-mid","day1":{"blocks":[{"idx":0,"line":"你是合规导购助手，话术须过审核。","verdict":"MISS","key":"78e2191d","tokens":16},{"idx":1,"line":"面向会员等级 V3。","verdict":"MISS","key":"e5d5e933","tokens":10},{"idx":2,"line":"回答须先结论后依据。","verdict":"MISS","key":"2a0d87b2","tokens":10},{"idx":3,"line":"用户问题：这款洗碗机能耗等级是多少？","verdict":"MISS","key":"1b005538","tokens":18}],"totalBlocks":4,"hitBlocks":0,"missBlocks":4,"totalTokens":54,"hitTokens":0,"hitRate":"0.0%","summary":"首个断点在第 0 块(0/54 tokens 命中)"},"day2":{"blocks":[{"idx":0,"line":"你是合规导购助手，话术须过审核。","verdict":"HIT","key":"78e2191d","tokens":16},{"idx":1,"line":"面向会员等级 V4。","verdict":"MISS","key":"d2d7c7f8","tokens":10},{"idx":2,"line":"回答须先结论后依据。","verdict":"MISS","key":"8fd1b04d","tokens":10},{"idx":3,"line":"用户问题：这款洗碗机能耗等级是多少？","verdict":"MISS","key":"7ebdfcd8","tokens":18}],"totalBlocks":4,"hitBlocks":1,"missBlocks":3,"totalTokens":54,"hitTokens":16,"hitRate":"29.6%","summary":"首个断点在第 1 块(1/54 tokens 命中)"},"conclusion":"中部差一个字(V3→V4):今天 1/4 命中——断点后的块文本未变也 MISS,缓存认键链不认文本"}],"lesson":"前缀缓存的失效是链式的:从第一个不同的块起,后面全部重算——固定内容前置 + 易变内容后置是唯一的解"}
```

**怎么读这条输出**：三份摆放是同一个教训的三种死法——差异在**第 0 块**全灭（date-head：day2 三块全 MISS，键 34e35bc4/bf8f76e9/7f98e08e 与 day1 全不同）、在**末尾**只重算一行（date-tail：day2 前两块键 78e2191d/a466eeb8 与 day1 逐字相同，2/49）、在**中部**则断点之后全部换轨——one-char-mid 的 day2 块 2/3 文本与 day1 逐字相同，键却是 8fd1b04d/7ebdfcd8（day1 为 2a0d87b2/1b005538）："前缀缓存"认键链、不认文本集合。**首个断点位置就是根因行号**：监控读到断点块序号，直接定位到 Prompt 第几行被谁改了。失败排查：one-char-mid 的 day2 块 2/3 HIT 了 → 你的两版文本差异不止一个字符（或差异行没有落在中部）；date-tail 不是 2/3 → 固定段两版不一致。

**场景六：全行业·缓存治理值班——命中率监控的一天（§3.2/§7.1/§7.2）**

**业务现场**：缓存治理值班。命中率是唯一能**提前**报警的指标——账单滞后一个月，用户体感滞后到下一次调用，命中率曲线滞后 0 秒。**卡点**：监控代码要读"缓存命中 tokens"，但供应商上报形态不一：有的不上报（字段为 null），漏判空直接 NPE（§3.2 的红线）；有的口径是"含命中段的总输入"，直接拿总数乘单价又高估。**落点与设计要点**：§3.2 的 Usage 规格表（缓存维度是 default 方法、返回包装类型 Long、可空）+ §7.1 的指标口径（命中率按 tokens 加权）+ §7.2 的阈值（≥60% 达标、<40% 红线）。桩模型只覆写 ChatModel 唯一的 abstract 方法 call(Prompt)（2.0.0 javap 实证：其余方法全 default），把命中结果装进 Usage；监控端走 ChatClient → ChatResponse → getMetadata().getUsage() 的**真实 API 链路**（含 ChatResponseMetadata.builder().usage(...).build() 与 ChatResponse(List&lt;Generation&gt;, ChatResponseMetadata) 公开构造器，均 javap 实证）——换成真实供应商 Bean 后监控代码一字不改。剧本一天：上午正常多会话 72.1% 达标 → 午间时间戳污染 0.0% ALERT → 下午修复 65.6% → 尾声判空分支。

```java
// test/test142/monitor/UsageStubChatModel.java —— 场景六:带缓存维度 Usage 的桩模型(零真实 LLM 调用)
// ChatModel 在 2.0.0 只有 call(Prompt) 一个 abstract 方法(javap 实证,spring-ai-model-2.0.0),
// 其余 call(String)/getOptions()/stream(...) 全是 default——桩只覆写 call,行为面最小。
// 桩的职责:把 Prompt 全文交给 BlockLedger 判前缀命中,再把命中结果装进 Usage 接口返回——
// 于是监控端读 usage.getCacheReadInputTokens() 的代码与读真实供应商响应完全同形(§3.2 的流程)。
// reportCacheDimension 开关模拟两类供应商:true=上报缓存维度;false=不上报(方法返回 null,
// 正是 §3.2 警告的 NPE 雷区——监控端必须判空)。
package test.test142.monitor;

import java.util.List;
import java.util.StringJoiner;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import test.test142.ledger.BlockLedger;

public class UsageStubChatModel implements ChatModel {

    /** 桩回复:固定文案自我声明桩身份;长度参与 completionTokens,也参与可复现 */
    static final String CANNED_REPLY = "助手[桩回复]：已按合规话术作答。";

    private final BlockLedger ledger;
    private final String writerId;
    private final boolean reportCacheDimension;

    public UsageStubChatModel(BlockLedger ledger, String writerId, boolean reportCacheDimension) {
        this.ledger = ledger;
        this.writerId = writerId;
        this.reportCacheDimension = reportCacheDimension;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        // 拼接 Prompt 全文:各 Message 的 text 按行连上——账本只认文本前缀,与消息分界无关
        StringJoiner joiner = new StringJoiner("\n");
        for (Message message : prompt.getInstructions()) {
            joiner.add(message.getText());
        }
        BlockLedger.EvalReport report = ledger.evaluate(writerId, joiner.toString());
        // 匿名实现 Usage 接口:三个抽象方法(getPromptTokens/getCompletionTokens/getNativeUsage)必须实现,
        // 缓存维度是 default——只覆写 getCacheReadInputTokens(监控要读的那一栏),写入栏留 default(恒 0)
        Usage usage = new Usage() {
            @Override
            public Integer getPromptTokens() {
                return report.totalTokens();           // 总输入 = 含命中段(§3.2 规格表的口径)
            }

            @Override
            public Integer getCompletionTokens() {
                return CANNED_REPLY.length();          // 输出侧:桩回复的长度,口径与真实供应商一致
            }

            @Override
            public Object getNativeUsage() {
                return "stub-native-usage";            // 桩没有供应商原生对象,给个自声明的占位
            }

            @Override
            public Long getCacheReadInputTokens() {
                // 不上报缓存维度的供应商返回 null——这正是 §3.2 警告的 NPE 雷区
                return reportCacheDimension ? (long) report.hitTokens() : null;
            }
        };
        ChatResponseMetadata metadata = ChatResponseMetadata.builder().usage(usage).build();
        // ChatResponse(List<Generation>, ChatResponseMetadata) 公开构造器(javap 实证)——桩装配响应的最短路
        return new ChatResponse(List.of(new Generation(new AssistantMessage(CANNED_REPLY))), metadata);
    }
}
```

```java
// test/test142/monitor/HitRateMonitorMain.java —— 场景六:命中率监控的一天(§7.1/§7.2 的可跑版)
// 纯 main 直跑:mvn compile exec:java -Dexec.mainClass=test.test142.monitor.HitRateMonitorMain
// 剧本(全部确定性,零真实 LLM、零随机数、零墙钟):
//   上午 8 次——多会话共享同一系统提示,命中率健康(≥60% 目标线,§7.2);
//   午间 4 次——事故:有人在系统提示头部塞了"当前时间"行(§8.1 现场复现),命中率砸到 0;
//   下午 4 次——修复:时间戳挪到用户段末尾,固定段命中恢复;
//   尾声 1 次——供应商不上报缓存维度的形态:getCacheReadInputTokens() 返回 null,
//               演示 §3.2 的红线:判空后再运算,直接做减法就是 NPE。
// 计费公式与 §3.2 逐字对应:cost = (promptTokens-cachedTokens)×2.5 + cachedTokens×1.25(单位 μ$)。
package test.test142.monitor;

import java.util.Locale;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

import test.test142.ledger.BlockLedger;

public class HitRateMonitorMain {

    /** 被监控的系统提示:三行固定内容(与场景一同一套话术,呼应"全平台共享前缀") */
    static final String SYSTEM_PROMPT = """
            你是银行客服助手，需遵守合规话术。
            禁止承诺收益，禁止引导线下交易。
            退款与挂账问题先核验身份再作答。""";

    public static void main(String[] args) {
        // 全天一个缓存库:上午写回的前缀,午间事故后还能不能命中,全看键链——这也是故障"自愈不了"的原因
        BlockLedger ledger = new BlockLedger();
        UsageStubChatModel model = new UsageStubChatModel(ledger, "monitor", true);
        ChatClient client = ChatClient.builder(model).build();
        System.out.println("[场景六] 命中率监控:逐请求读 usage.getCacheReadInputTokens()(§3.2 流程,单位 μ$)");

        String[] morning = {"查一下我的信用卡账单。", "帮我看看最近一笔转账。", "如何修改预留手机号？",
                "储蓄卡密码锁了怎么办？", "打印两年流水怎么申请？", "境外消费怎么关闭？",
                "账单分期手续费多少？", "怎么解除快捷支付绑定？"};
        long[] cachedSum = new long[1];           // 窗口内命中 tokens 累计(命中率按 tokens 加权,§7.1)
        long[] totalSum = new long[1];            // 窗口内总输入 tokens 累计
        long costAll = 0;                         // 全天实付(按缓存折扣)
        long costNoCache = 0;                     // 全天无缓存口径(对照基准,分母)
        int seq = 0;
        cachedSum[0] = 0;
        totalSum[0] = 0;
        // 上午:每个请求 system 相同、user 不同——第 1 次冷启动全写回,第 2 次起固定段命中
        System.out.println("--- 上午 09:00-12:00 正常多会话(8 次) ---");
        for (String question : morning) {
            seq++;
            ChatResponse response = client.prompt().system(SYSTEM_PROMPT).user(question).call().chatResponse();
            costAll += printAndBill(response, seq, totalSum, cachedSum);
            costNoCache += noCacheBill(response);
        }
        verdict("上午", rateOf(cachedSum[0], totalSum[0]));
        // 午间事故:stamped 只改一行(系统提示最前),监控端唯一的可见症状就是 cachedTokens 全变 0
        System.out.println("--- 午间 12:00 事故:系统提示头部被塞入时间戳(4 次) ---");
        String[] noon = {"转账额度怎么提升？", "网银登录不上去怎么办？", "怎么查询开户支行？", "定期存款提前支取利息怎么算？"};
        cachedSum[0] = 0;
        totalSum[0] = 0;
        for (String question : noon) {
            seq++;
            // 事故形态:时间行拼在系统提示最前(第 0 块)——真实事故里这里是墙钟,demo 用循环序号保证可复现
            String stamped = "当前时间: 2026-11-17 12:0" + seq + "\n" + SYSTEM_PROMPT;
            ChatResponse response = client.prompt().system(stamped).user(question).call().chatResponse();
            costAll += printAndBill(response, seq, totalSum, cachedSum);
            costNoCache += noCacheBill(response);
        }
        verdict("午间", rateOf(cachedSum[0], totalSum[0]));
        // 下午修复:固定系统提示恢复原位 → 键链从 ROOT 重新对齐 → 上午写回的固定段全部复活;
        // 时间戳挂在易变用户行之后,跟着用户行一起重算——变化段之后的块永远命不中
        System.out.println("--- 下午 14:00 修复:时间戳挪到用户段末尾(4 次) ---");
        cachedSum[0] = 0;
        totalSum[0] = 0;
        for (String question : noon) {
            seq++;
            // 修复形态:固定系统提示恢复原位,时间戳挪到用户输入之后——固定段命中回来
            ChatResponse response = client.prompt().system(SYSTEM_PROMPT)
                    .user(question + "\n今天是 2026-11-17。").call().chatResponse();
            costAll += printAndBill(response, seq, totalSum, cachedSum);
            costNoCache += noCacheBill(response);
        }
        verdict("下午", rateOf(cachedSum[0], totalSum[0]));
        // 尾声:换一个"不上报缓存维度"的供应商形态——同一套监控代码,唯一变的是判空分支被走到
        System.out.println("--- 尾声:供应商不上报缓存维度的形态(判空演示) ---");
        UsageStubChatModel silentVendor = new UsageStubChatModel(ledger, "monitor-silent", false);
        ChatClient silentClient = ChatClient.builder(silentVendor).build();
        seq++;
        ChatResponse response = silentClient.prompt().system(SYSTEM_PROMPT)
                .user("这个供应商没开缓存上报。").call().chatResponse();
        Usage usage = response.getMetadata().getUsage();
        Long cachedTokens = usage.getCacheReadInputTokens();   // 可能是 null(§3.2 规格表:包装类型,可空)
        int promptTokens = usage.getPromptTokens();
        if (cachedTokens == null) {
            // 判空分支:按 0 命中计费——直接 cachedTokens 参与算术就是 NPE,§3.2 的红线在此兑现
            System.out.println("#" + String.format("%02d", seq) + " promptTokens=" + promptTokens
                    + " cachedTokens=null → 按 0 命中计费(§3.2 红线:判空后再运算,直接做减法就是 NPE)");
        }
        System.out.println("--- 全天小账(" + seq + " 次) ---");
        // 全天账只做两个口径的对照:无缓存(全价)vs 按缓存折扣实付——命中率的价值最终都落在这条差值上
        System.out.printf(Locale.ROOT, "无缓存口径=%d μ$ | 按缓存折扣实付=%d μ$ | 省 %.1f%%%n",
                costNoCache, costAll, 100.0 * (costNoCache - costAll) / costNoCache);
        System.out.println("[读法] 命中率按 tokens 加权(§7.1),不是按请求数;窗口掉到 40% 以下先查前缀头部"
                + "新增内容——午间事故的根因就一行字,命中率曲线比任何日志都先报警。");
    }

    /** 打单条请求的用量行并返回实付 μ$:cost = 未命中段×2.5 + 命中段×1.25(§3.2 公式的 μ$ 形态) */
    static long printAndBill(ChatResponse response, int seq, long[] totalSum, long[] cachedSum) {
        // 读法与真实供应商完全同形:ChatClient → ChatResponse → getMetadata().getUsage() → 读缓存维度。
        // 生产监控代码照这四行抄,换成真实 ChatModel Bean 就能用——桩只换"谁回答",不换"怎么读数"
        Usage usage = response.getMetadata().getUsage();
        int promptTokens = usage.getPromptTokens();
        Long cached = usage.getCacheReadInputTokens();
        long cachedTokens = cached == null ? 0 : cached;      // 判空后运算:可空的包装类型不做隐式拆箱
        totalSum[0] += promptTokens;
        cachedSum[0] += cachedTokens;
        long cost = Math.round((promptTokens - cachedTokens) * 2.5 + cachedTokens * 1.25);
        System.out.println("#" + String.format("%02d", seq) + " promptTokens=" + promptTokens
                + " cachedTokens=" + cachedTokens + " cost=" + cost + " μ$");
        return cost;
    }

    /** 无缓存口径账单:总输入直接乘全价(对照基准) */
    static long noCacheBill(ChatResponse response) {
        return Math.round(response.getMetadata().getUsage().getPromptTokens() * 2.5);
    }

    static double rateOf(long cached, long total) {
        // 命中率 = 命中 tokens / 总输入 tokens:按 tokens 加权而非按请求数——§7.1 的口径在此落地
        return total == 0 ? 0.0 : 100.0 * cached / total;
    }

    /** 窗口裁决:≥60% 达标(§7.2 目标线);<40% ALERT(§10 总结的优化红线);两者之间按 §7.2 逐项排查 */
    static void verdict(String window, double rate) {
        String judgement = rate >= 60.0 ? "达标(目标 ≥60%)"
                : rate < 40.0 ? "ALERT:低于 40% 红线——先查前缀头部新增内容(§8.1)"
                : "偏低(<60%),按 §7.2 四类原因逐项排查";
        System.out.println(window + "命中率 = " + String.format(Locale.ROOT, "%.1f%%", rate) + "  " + judgement);
    }
}
```

✅ **跑一下**（纯 main 直跑）：

```bash
# 场景六:一天的剧本在控制台一次演完(零真实 LLM、零随机数、零墙钟,输出可复现)
mvn -q compile exec:java -Dexec.mainClass=test.test142.monitor.HitRateMonitorMain
```

预期输出（控制台原文）：

```
[场景六] 命中率监控:逐请求读 usage.getCacheReadInputTokens()(§3.2 流程,单位 μ$)
--- 上午 09:00-12:00 正常多会话(8 次) ---
#01 promptTokens=60 cachedTokens=0 cost=150 μ$
#02 promptTokens=60 cachedTokens=49 cost=89 μ$
#03 promptTokens=59 cachedTokens=49 cost=86 μ$
#04 promptTokens=60 cachedTokens=49 cost=89 μ$
#05 promptTokens=60 cachedTokens=49 cost=89 μ$
#06 promptTokens=58 cachedTokens=49 cost=84 μ$
#07 promptTokens=59 cachedTokens=49 cost=86 μ$
#08 promptTokens=60 cachedTokens=49 cost=89 μ$
上午命中率 = 72.1%  达标(目标 ≥60%)
--- 午间 12:00 事故:系统提示头部被塞入时间戳(4 次) ---
#09 promptTokens=80 cachedTokens=0 cost=200 μ$
#10 promptTokens=83 cachedTokens=0 cost=208 μ$
#11 promptTokens=81 cachedTokens=0 cost=203 μ$
#12 promptTokens=86 cachedTokens=0 cost=215 μ$
午间命中率 = 0.0%  ALERT:低于 40% 红线——先查前缀头部新增内容(§8.1)
--- 下午 14:00 修复:时间戳挪到用户段末尾(4 次) ---
#13 promptTokens=73 cachedTokens=49 cost=121 μ$
#14 promptTokens=75 cachedTokens=49 cost=126 μ$
#15 promptTokens=73 cachedTokens=49 cost=121 μ$
#16 promptTokens=78 cachedTokens=49 cost=134 μ$
下午命中率 = 65.6%  达标(目标 ≥60%)
--- 尾声:供应商不上报缓存维度的形态(判空演示) ---
#17 promptTokens=61 cachedTokens=null → 按 0 命中计费(§3.2 红线:判空后再运算,直接做减法就是 NPE)
--- 全天小账(17 次) ---
无缓存口径=2766 μ$ | 按缓存折扣实付=2090 μ$ | 省 24.4%
[读法] 命中率按 tokens 加权(§7.1),不是按请求数;窗口掉到 40% 以下先查前缀头部新增内容——午间事故的根因就一行字,命中率曲线比任何日志都先报警。
```

**怎么读这份监控账**：上午 8 次——第 1 次冷启动 0 命中写回，第 2 次起固定段 49 tokens 稳定命中，窗口 72.1% 达标；午间 4 次——cachedTokens 全部为 0 是**唯一症状**，窗口 0.0% 触发 ALERT（§8.1 现场的监控视角：根因一行字，命中率曲线先于一切日志报警）；下午 4 次——固定段命中恢复（65.6%），时间戳挂在易变用户行之后只能跟着重算——变化段之后的块永远命不中；尾声 #17——cachedTokens=null 走判空分支按 0 命中计费，§3.2 的 NPE 红线在此兑现；全天省 24.4% 是"事故拖了 4 次请求"的代价——监控到位时这个数字会更好。失败排查：午间不是 0% → 你的"事故注入"没有真正落在前缀头部；直接 NPE → 把判空分支删了就是 §3.2 警告的原样复现（生产代码别这么写）。

❓ **一问自查**：六个场景共用同一个块哈希链账本，它们各自拧动的"唯一的旋钮"分别是什么？（判据：场景一是**会话历史追加**——历史段逐字复用、增量段只算一次，回复行第二轮才第一次进 Prompt 所以必 MISS；场景二是**时间行的有无与位置**——stable 全命中 vs stamped 键链从第 0 块换轨全灭；场景三是**共享前缀的长度与复用面**——三个会话 8 块替代 18 块、省 306 tokens；场景四是**价目表的两栏结构**——未命中×全价+命中×折扣，写入溢价单列，三家总账差 4 倍；场景五是**差异点的位置**——第 0 块全灭、末尾只重算一行、中部断点后键链换轨连文本未变也 MISS；场景六是**窗口阈值与判空纪律**——≥60% 达标、<40% ALERT，cachedTokens 可空必须判空后再运算。）


## 11. 总结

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

## 变更史

- **2026-11-17 企业级应用场景补充**：新增 §10 企业级应用场景（15 行行业速查总表 + 6 个重点场景 test142 demo 工程〔包根 test.test142，Boot 单工程：场景一/二/三/五走 HTTP 一次冷启 9 条 curl + 场景四/六纯 main exec:java 直跑——①银行客服多轮前缀命中：第 1 轮 0/63 全写回 → 第 2 轮 64.9% 断点在第 4 块（回复行本轮才首次进 Prompt 必 MISS），零真实 LLM；②IDE 补全系统提示复用：stable 三连 0%→100%→100% vs stamped 时间行两次全灭且块 1-4 键值互异（3f75b96b→1e0dfb3e 键链换轨铁证），demo 时间行用自增序列模拟墙钟保证可复现；③多会话共享长指令段：三会话 storeBlocks=8 替代 18 块、savedTokens=306，端点自包含可重复 curl；④缓存折扣成本账：μ$ 整数口径三家三本账 77500→43750（省 43.5%）→18625 μ$（省 76.0%），价目全部取自正文 §1.2/§3.2/§9.1，公式=未命中×全价+命中×折扣；⑤前缀断裂三摆放：date-head 0/3、date-tail 2/3、one-char-mid 1/4（断点后文本未变也 MISS——哈希链换轨的结构化证据，首断点=根因行号）；⑥命中率监控一天：72.1% 达标→时间戳污染 0.0% ALERT→修复 65.6%→供应商不上报缓存维度判空分支，桩模型只覆写 ChatModel 唯一 abstract call(Prompt)〕）；确定性内核 BlockLedger（行分块+SHA-256 键链+命中记账）六场景共用，pom+yaml+12 个 java 共 14 个代码块+1 目录树+1 时序图+6 个 bash 命令块+6 个输出块与 /tmp/test142 盘上文件/实跑记录程序化逐字节 diff 全 MATCH〔Boot 三次冷启 59951/59991/60072 全部 curl 输出逐字节一致，两 main 重跑一致〕；铁律 0 javap 补充实证：ChatModel 唯一 abstract=call(Prompt)/Usage 三 abstract（getPromptTokens/getCompletionTokens/getNativeUsage）+缓存维度 default 返 Long 可空/ChatResponseMetadata.builder().usage(...).build()/ChatResponse(List&lt;Generation&gt;, ChatResponseMetadata) 公开构造器/Generation(AssistantMessage)/AssistantMessage(String)/Message.getText（spring-ai-commons）/ChatClient.builder().build()+prompt().system().user().call().chatResponse()；顺移原 §10 总结→§11（场景节插 §9.5 之后），篇内零 §10/§11 自引（grep 核实），全库外部引用经 grep 逐处核实均 ≤§8.5 落插入点之前零受累；结构自检 0 发现 + mermaid 全块 0 阻断 parse 全过〔本节新增 1 时序图〕。