# 上下文窗口与 Token 计数

> 「本文是对 [教程 15-架构师进阶/00-上下文工程 §2-§5] 的深入展开」

> **定位**：深入讲解 LLM 的上下文窗口（Context Window）机制、Token 的定义与计算方式、上下文管理策略（截断、摘要、选择性保留），以及 Spring AI 2.0 中的 Token 计数和上下文工程实践。
>
> **读者画像**：已经能运行 Agent，但遇到"上下文超限"、"Token 消耗过高"、"长对话记忆丢失"等问题的开发者。


## 1. 什么是 Token

### 1.1 Token 不是"词"

LLM 处理文本的基本单位不是"词"（word），也不是"字符"（character），而是 **Token**。Token 是 LLM 分词器（Tokenizer）定义的文本片段：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph Token化["Token 分词示例"]
        I["输入文本：<br/>Hello, I love Spring AI!"]
        T1["Token 1: Hello"]
        T2["Token 2: ,"]
        T3["Token 3: I"]
        T4["Token 4: love"]
        T5["Token 5: Spring"]
        T6["Token 6: AI"]
        T7["Token 7: !"]
        COUNT["总计：7 个 Token<br/>而非 5 个英文单词"]
    end

    subgraph 中文["中文 Token 化"]
        CI["输入：人工智能很有趣"]
        CT1["Token: 人"]
        CT2["Token: 工"]
        CT3["Token: 智能"]
        CT4["Token: 很"]
        CT5["Token: 有趣"]
        CCOUNT["总计：~5-7 个 Token<br/>（取决于分词器）"]
    end

    style Token化 fill:#e3f2fd
    style 中文 fill:#e8f5e9
```

### 1.2 Token 的粗略估算规则

| 语言 | 大约规则 | 示例 |
|------|---------|------|
| **英文** | 1 Token ≈ 0.75 个单词 | 100 词 ≈ 130 Token |
| **中文** | 1 Token ≈ 0.5-1.5 个汉字 | 100 字 ≈ 70-200 Token |
| **代码** | 1 Token ≈ 3-4 个字符 | JSON 格式开销大 |
| **特殊符号** | 每个标点 1 Token | `.,!?:` 各 1 Token |

```java
// Spring AI 2.0 中的 Token 计数
// 利用模型返回的 Usage 信息
ChatResponse response = chatClient.prompt()
    .user("解释量子计算的基本原理")
    .call()
    .chatResponse();

Usage usage = response.getMetadata().getUsage();
int inputTokens = usage.getPromptTokens();    // 输入 Token 数
int outputTokens = usage.getCompletionTokens(); // 输出 Token 数
int totalTokens = usage.getTotalTokens();      // 总 Token 数

System.out.printf("Input: %d, Output: %d, Total: %d%n",
    inputTokens, outputTokens, totalTokens);
// 可能输出：Input: 15, Output: 350, Total: 365
```


## 2. 上下文窗口

### 2.1 什么是上下文窗口

上下文窗口是 LLM 单次推理能处理的**最大 Token 数**——包括输入（Prompt + 对话历史 + 检索结果）和输出（生成内容）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph CW["上下文窗口的结构"]
        direction TB
        W["上下文窗口（如 128K Token）"]

        W --> SYS["System Prompt<br/>~200-500 Token"]
        W --> HISTORY["对话历史<br/>~1000-50000 Token"]
        W --> RAG["RAG 检索结果<br/>~500-10000 Token"]
        W --> TOOLS["工具描述<br/>~200-2000 Token"]
        W --> USER["当前用户输入<br/>~10-500 Token"]
        W --> OUTPUT["输出空间（生成）<br/>~100-4000 Token"]

        NOTE["所有部分的总和不能超过窗口大小"]
    end

    style CW fill:#e3f2fd
```

### 2.2 主流模型的上下文窗口大小

| 模型 | 上下文窗口 | 输出上限 | 说明 |
|------|-----------|---------|------|
| GPT-4o | 128K | 16K | 通用 |
| GPT-4o-mini | 128K | 16K | 轻量级 |
| Claude 3.5 Sonnet | 200K | 8K | 超长上下文 |
| Claude 3 Opus | 200K | 4K | |
| Gemini 1.5 Pro | 2M | 8K | 超大窗口 |
| Gemini 1.5 Flash | 1M | 8K | |
| DeepSeek-V3 | 64K | 8K | 开源 |

```java
// 配置模型时指定上下文相关参数
spring:
  ai:
    openai:
      chat:
        options:
          model: gpt-4o
          max-tokens: 4096        # 输出最大 Token
          temperature: 0.7
```

### 2.3 上下文窗口的影响

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 影响["上下文窗口大小的影响"]
        direction LR
        subgraph 大["大窗口的好处"]
            B1["更多对话历史"]
            B2["更多 RAG 文档"]
            B3["更长的文档处理"]
            B4["更少的上下文管理"]
        end

        subgraph 代价["大窗口的代价"]
            C1["成本更高<br/>（Token 计费）"]
            C2["延迟更高<br/>（处理更多 Token）"]
            C3["「Lost in the Middle」问题<br/>中间内容容易被忽略"]
            C4["精度可能下降<br/>（超长上下文中注意力分散）"]
        end
    end

    style 大 fill:#c8e6c9
    style 代价 fill:#fff3e0
```


## 3. Token 计数的实现

### 3.1 精确 Token 计数

```java
@Service
public class TokenCountingService {

    private final ChatClient chatClient;
    private final JTokkitTokenCounter tokenCounter;  // 使用 jtokkit 库

    // 方式一：使用专门的 Token 计数器（不需要调用 LLM）
    public int countTokens(String text, String model) {
        return tokenCounter.count(text, model);
    }

    // 方式二：通过 LLM 调用获取（精确但消耗 API 调用）
    public TokenUsage countWithModel(String prompt) {
        ChatResponse response = chatClient.prompt()
            .user(prompt)
            .call()
            .chatResponse();
        return response.getMetadata().getUsage();
    }
}

// jtokkit 是 OpenAI Tokenizer 的 Java 实现
// dependency: com.knuddels:jtokkit
```

### 3.2 对话历史 Token 估算

```java
@Service
public class ConversationTokenEstimator {

    private static final int SYSTEM_PROMPT_TOKENS = 300;  // 估算
    private static final int PER_MESSAGE_OVERHEAD = 4;    // 每条消息的固定开销
    private static final double CHINESE_TOKEN_RATIO = 1.5; // 中文：1字 ≈ 1.5 Token

    public int estimateConversationTokens(
        String systemPrompt,
        List<ChatMessage> history,
        String currentUserInput
    ) {
        int total = 0;

        // System Prompt
        total += estimateTokens(systemPrompt);

        // 对话历史
        for (ChatMessage msg : history) {
            total += PER_MESSAGE_OVERHEAD;  // 角色标记开销
            total += estimateTokens(msg.content());
        }

        // 当前用户输入
        total += PER_MESSAGE_OVERHEAD;
        total += estimateTokens(currentUserInput);

        // 预留输出空间
        total += 4096;

        return total;
    }

    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        // 粗略估算：英文 1 word ≈ 1.3 token，中文 1 char ≈ 1.5 token
        int chineseChars = countChineseChars(text);
        int englishWords = countEnglishWords(text);
        return (int) (chineseChars * CHINESE_TOKEN_RATIO + englishWords * 1.3);
    }

    private int countChineseChars(String text) {
        return (int) text.chars()
            .filter(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)
            .count();
    }
}
```


## 4. 上下文管理策略

对话历史线性增长、最终撑爆窗口，是每个长会话应用的必经之路。工程上的应对已形成四策略谱系，**策略一（滑动窗口）、策略二（Token 级裁剪）、策略三（摘要压缩）的实现正本**不在本篇：

- 自研记忆的接口地基（`ChatMemory` 四成员签名、`MessageWindowChatMemory` 的 `maxMessages` 默认 20 与 USER 消息边界对齐、Repository 挂载）→ [教程 05-SpringAI核心机制/04-Agent状态管理 §3.3]（全量签名另见 [教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储 §2]）
- Token 预算的分配与动态裁剪 → [教程 15-架构师进阶/00-上下文工程 §3]
- LLM 摘要压缩的 Advisor 完整实现（压缩触发、摘要 Prompt、渐进式三级压缩）→ [教程 05-SpringAI核心机制/04-Agent状态管理 §4.3] 与 [教程 15-架构师进阶/00-上下文工程 §4]

一句话对比三策略的取舍：滑动窗口最简单但机械丢旧信息；Token 级裁剪预算精确但仍按时间丢弃；摘要压缩保信息但有 LLM 调用成本与摘要失真风险。第四策略换了一个维度——**不按时间按重要性**保留：

### 4.1 策略四：选择性保留

### 4.5 策略四：选择性保留

```java
@Service
public class SelectiveMemoryManager {

    // 根据重要性评分选择性保留消息
    public List<Message> selectImportant(List<Message> messages, int maxTokens) {
        // 为每条消息评分
        List<ScoredMessage> scored = messages.stream()
            .map(m -> new ScoredMessage(m, scoreImportance(m)))
            .sorted(Comparator.comparingDouble(ScoredMessage::score).reversed())
            .toList();

        // 按分数从高到低选择，直到达到 Token 上限
        List<Message> selected = new ArrayList<>();
        int tokens = 0;
        for (ScoredMessage sm : scored) {
            int msgTokens = estimateTokens(sm.message().getText());
            if (tokens + msgTokens > maxTokens) break;
            selected.add(sm.message());
            tokens += msgTokens;
        }

        // 按时间顺序排列
        return selected.stream()
            .sorted(Comparator.comparingInt(messages::indexOf))
            .toList();
    }

    private double scoreImportance(Message message) {
        double score = 0;
        String text = message.getText();

        // 包含决策/结论的加分
        if (text.contains("决定") || text.contains("结论") || text.contains("最终")) score += 3;
        // 包含数据的加分
        if (text.matches(".*\\d+.*")) score += 1;
        // 较长的消息通常更重要
        score += Math.min(text.length() / 100.0, 2);
        // 工具调用结果重要
        if (message.getMessageType() == MessageType.TOOL) score += 2;
        // 用户消息比 AI 回复更重要
        if (message.getMessageType() == MessageType.USER) score += 1.5;

        return score;
    }
}
```


## 5. "Lost in the Middle" 问题

### 5.1 现象

研究表明，LLM 在处理长上下文时，对**中间部分**的注意力较弱——开头和结尾的信息更容易被"记住"：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph LIM["Lost in the Middle 效应"]
        D["10 篇检索文档"]
        D --> D1["文档1（开头）<br/>高注意力"]
        D --> D2["文档2<br/>中等"]
        D --> D3["文档3<br/>低"]
        D --> D4["文档4<br/>低"]
        D --> D5["文档5（中间）<br/>最低！"]
        D --> D6["文档6<br/>低"]
        D --> D7["文档7<br/>低"]
        D --> D8["文档8<br/>中等"]
        D --> D9["文档9（结尾）<br/>高注意力"]
    end

    style LIM fill:#fff3e0
    style D5 fill:#ffcdd2
```

### 5.2 缓解策略

```java
@Service
public class LostInMiddleMitigator {

    // 策略：重新排列检索结果，把最相关的放在开头和结尾
    public List<Document> reorderForContext(List<Document> ranked) {
        int n = ranked.size();
        List<Document> reordered = new ArrayList<>(n);

        // 交错排列：最相关的放头尾，次相关的放中间两端
        int left = 0, right = n - 1;
        boolean putLeft = true;
        for (int i = 0; i < n; i++) {
            if (putLeft) {
                reordered.add(ranked.get(left++));
            } else {
                reordered.add(right, ranked.get(right--));
            }
            putLeft = !putLeft;
        }

        return reordered;
    }

    // 或者：只保留最相关的 Top-K，减少中间噪音
    public List<Document> truncateToTopK(List<Document> ranked, int k) {
        return ranked.subList(0, Math.min(k, ranked.size()));
    }
}
```


## 6. 成本优化

### 6.1 Token 成本模型

```java
// LLM API 的计费模型
// 输入 Token 和输出 Token 价格不同（输出通常贵 3-5 倍）

// GPT-4o 定价（2026年参考）
// 输入：$2.50 / 1M Token
// 输出：$10.00 / 1M Token

// 一个有 1000 用户、每人每天 10 次对话的 Agent
// 每次对话平均：输入 2000 Token，输出 500 Token
// 日输入：1000 * 10 * 2000 = 20M Token → $50
// 日输出：1000 * 10 * 500 = 5M Token → $50
// 日成本：$100 → 月成本：$3000
```

### 6.2 降低成本的策略

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 降本["Token 成本优化策略"]
        direction TB
        S1["压缩对话历史<br/>（摘要/截断）"]
        S2["减少 RAG 文档数量<br/>（Top-K + 高阈值）"]
        S3["工具描述精简化<br/>（简洁的描述）"]
        S4["模型路由<br/>（简单问题用小模型）"]
        S5["Prompt 缓存<br/>（重复的 System Prompt）"]
        S6["输出长度限制<br/>（max_tokens）"]
    end

    style 降本 fill:#c8e6c9
```

```java
// 模型路由：简单问题用便宜的模型
@Service
public class CostAwareRouter {

    private final ChatClient expensiveModel;  // GPT-4o
    private final ChatClient cheapModel;      // GPT-4o-mini

    public String chat(String query) {
        // 简单问题用小模型
        if (isSimple(query)) {
            return cheapModel.prompt()
                .user(query)
                .call()
                .content();
        }
        // 复杂问题用大模型
        return expensiveModel.prompt()
            .user(query)
            .call()
            .content();
    }

    private boolean isSimple(String query) {
        // 启发式判断
        return query.length() < 50
            && !query.contains("分析")
            && !query.contains("推理")
            && !query.contains("比较");
    }
}
```


## 7. Spring AI 2.0 的上下文工程支持

### 7.1 Token 计数 Advisor

用 Advisor 在调用链上做 Token 计量（Micrometer `agent.tokens{direction=input|output}` 双计数器）是企业成本归因的标准手法，实现正本不在本篇：`CallAdvisor` 的方法义务（`adviseCall`/`getName`/`getOrder` 三个抽象方法——**漏 `getOrder()` 编译不过**，它声明继承自 `Ordered`）与 `DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER` 常量见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.1/§3.1]；`Usage` 全部读取方法（`getPromptTokens`/`getCompletionTokens` 返回包装类型 `Integer`、`getTotalTokens` 为 default、缓存读写 token 的 `Long` 出口）与判空防 NPE 的注意点见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §3.2]；预算分配器与压缩触发里的计数实践见 [教程 15-架构师进阶/00-上下文工程 §3-§4]。

### 7.2 Memory Advisor 的上下文管理

```java
// Spring AI 的 MessageWindowChatMemory + Advisor 自动管理上下文
@Bean
public ChatClient chatClient(ChatClient.Builder builder, ChatMemory memory) {
    return builder
        .defaultAdvisors(
            MessageChatMemoryAdvisor.builder(memory)
                .build()
        )
        .build();
}

// Memory Advisor 自动在每次对话时注入历史消息
// 并在超过窗口时自动裁剪
```


## 8. 监控与告警

### 8.1 Token 消耗监控

```java
@RestController
@RequestMapping("/admin")
public class TokenMonitorController {

    @GetMapping("/token-usage")
    public TokenUsageReport getTokenUsage(
        @RequestParam(required = false) String sessionId,
        @RequestParam(required = false, defaultValue = "24h") String period
    ) {
        // 从 Micrometer 查询 Token 使用统计
        return TokenUsageReport.builder()
            .inputTokens(meters.counter("agent.tokens", "direction", "input").count())
            .outputTokens(meters.counter("agent.tokens", "direction", "output").count())
            .estimatedCost(calculateCost())
            .build();
    }

    // Token 预算告警
    @Scheduled(fixedRate = 60_000)  // 每分钟检查
    public void checkTokenBudget() {
        double dailyCost = getDailyTokenCost();
        if (dailyCost > DAILY_BUDGET * 0.8) {
            alertService.notify("Token 消耗已达日预算的 80%: $" + dailyCost);
        }
    }
}
```


## 适用场景与不适用场景

**适用场景**：估算 Token 成本与上下文预算（报价/容量规划）；判断「多轮对话为什么越聊越贵、越来越慢」；为窗口裁剪策略选型做定量依据（四策略谱系的入口）。
**不适用场景**：查裁剪/压缩的完整实现（→ [教程 05-SpringAI核心机制/04-Agent状态管理] 与 [教程 15-架构师进阶/00-上下文工程]，本篇只讲窗口与计数的机理）；Tokenizer 的精确分词实现细节（各供应商 BPE 词表不同，以供应商文档为准）。

## 9. 总结

上下文窗口和 Token 计数是 Agent 工程的基础约束。理解它们，才能有效管理成本、避免超限、保证对话连贯性：

1. **Token 是 LLM 的基本计费单位**——不是词也不是字符，需要专门的 Tokenizer 精确计数
2. **上下文窗口** 是单次推理的上限——System Prompt + 对话历史 + RAG + 工具 + 用户输入 + 输出
3. **上下文管理四策略**：滑动窗口（简单）、Token 级裁剪（精确）、摘要压缩（高效）、选择性保留（智能）
4. **"Lost in the Middle"** ——LLM 对长上下文中间部分的注意力弱，需要重新排列文档顺序
5. **成本优化**：模型路由、历史压缩、RAG 精简、输出长度限制
6. **监控**：Token 消耗需要实时监控和预算告警

在 [教程 15-架构师进阶/00-上下文工程] 中，这些概念是 Agent 系统设计的核心约束。Agent 的记忆管理、RAG 检索量、工具数量、Prompt 设计，都需要在上下文窗口的边界内做出权衡。


### 合上书自测

1. `ChatMemory` 接口有哪四个方法？其中哪个是 default 便捷形态？（接口签名的全量正本在 [教程 05-SpringAI核心机制/04-Agent状态管理 §3.3]——本篇只引用，答案学到那边再回来对）
2. `MessageWindowChatMemory` 默认保留多少条消息？裁剪时以哪种消息类型对齐？（同上，见该篇 §3.3）
3. 为什么实现 `CallAdvisor` 必须写 `getOrder()`？这个方法声明继承自哪个接口？（方法义务的正本在 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.1]）
4. `Usage.getPromptTokens()` 的返回类型是什么？把它直接赋给 `int` 有什么风险？
5. 上下文管理四策略（滑动窗口 / Token 级裁剪 / 摘要压缩 / 选择性保留）各自的前提与代价是什么？
