# 上下文窗口与 Token 计数

> 「本文是对 [教程 15-架构师进阶/00-上下文工程 §2-§5] 的深入展开」

> **定位**：深入讲解 LLM 的上下文窗口（Context Window）机制、Token 的定义与计算方式、上下文管理策略（截断、摘要、选择性保留），以及 Spring AI 2.0 中的 Token 计数和上下文工程实践。
>
> **读者画像**：已经能运行 Agent，但遇到"上下文超限"、"Token 消耗过高"、"长对话记忆丢失"等问题的开发者。


## 1. 什么是 Token

### 1.1 Token 不是"词"

LLM 处理文本的基本单位不是"词"（word），也不是"字符"（character），而是 **Token**。Token 是 LLM 分词器（Tokenizer）定义的文本片段。先看英文：5 个单词被切成 7 个 token——每个标点单独占一个。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph En["英文：Hello, I love Spring AI!"]
        I["输入文本（5 个单词）"] --> T1["Hello"]
        I --> T2[","]
        I --> T3["I"]
        I --> T4["love"]
        I --> T5["Spring"]
        I --> T6["AI"]
        I --> T7["!"]
    end
```

再看中文：7 个汉字约切成 5~7 个 token——中文常见 **1 字 ≈ 1~2 token**，与英文"1 词 ≈ 1.3 token"的密度完全不同（这正是 §1.3 坑①的根源）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph Zh["中文：人工智能很有趣（7 个汉字）"]
        CI["输入文本"] --> CT1["人"]
        CI --> CT2["工"]
        CI --> CT3["智能"]
        CI --> CT4["很"]
        CI --> CT5["有趣"]
    end
```

两图对照的结论：**token 边界既不等于词也不等于字**，计数必须靠分词器，估算口诀见 §1.2 与坑①。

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

> ★ 一致性核对（本地 jar javap 实证，Spring AI 2.0.0）：`Usage.getPromptTokens()` / `getCompletionTokens()` 返回的是**包装类型 `Integer`**（不是 `int`），`getTotalTokens()` 是 default 方法——上面代码直接赋给 `int` 是自动拆箱，供应商没回 usage 时会 NPE。判空防 NPE 的完整口径见 §7.1。

### 1.3 新手第一坑①：拿「字符数 ÷ 4」当估算公式——对中文必翻车

你在网上最常见到的估算口诀是「1 token ≈ 4 个字符，所以字符数 ÷ 4 就是 token 数」。它对**英文**勉强成立（OpenAI 系英文词表的局部经验），但它**不是宇宙常数**——换到中文，这个公式会**低估 4~8 倍**：

- 主流 BPE 词表里中文普遍是 **1 个汉字 ≈ 1~2 token**（换算过来正好落在 §1.2 表「1 Token ≈ 0.5~1.5 个汉字」的比例带上）；
- 一个 4000 字的中文需求文档：按 ÷4 估是 1000 token，实际约 **4000~8000 token**——若按 1000 做预算和窗口规划，账单与超限风险都是估出来的 4~8 倍。

**公式的适用边界**：英文纯文本可用 ÷4 粗估；代码 ≈ 3~4 字符/token；**中文或中英混合文本，把中文部分按 1 字 ≈ 1~2 token 另算，别套 ÷4**——混合文本分开算完再相加。

**工程上更稳的三步**：① 分语种粗算打底（英文 ÷4、中文 ×1~2）；② 一律再留 30%~50% 余量给标点、结构符号与 JSON 开销；③ 拿 §1.2 代码返回的真实 `Usage` 持续校准你的估算系数——本地估算器（§3 的 `estimate()`）是零成本的**闸门口径**，供应商返回的 `Usage` 才是**计费真值**，两者永远有偏差，别互相冒充。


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

读图要点：窗口是**总账**——六个构成部分共享同一个额度，任何一项膨胀都挤占其他项的空间；新手最容易漏掉的是"工具定义"和"输出预留"两项（§2.4 坑②专讲）。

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

```yaml
# 配置模型时指定上下文相关参数（2.0.0 扁平规范键；嵌套 options.* 已废弃勿用）
spring:
  ai:
    openai:
      chat:
        model: gpt-4o
        max-tokens: 4096        # 输出最大 Token
        temperature: 0.7
```

### 2.3 上下文窗口的影响

大窗口不是免费午餐——收益与代价同步放大，选型时两边一起看：

| 维度 | 大窗口 | 小窗口 |
|------|--------|--------|
| 对话历史容量 | 更多轮次可装 | 需要滑窗/摘要裁剪 |
| RAG 文档容量 | 更多片段可放 | Top-K 收得更紧 |
| 长文档处理 | 整篇直读 | 必须分块/摘要 |
| 上下文管理成本 | 更少裁剪逻辑 | 截断/摘要成常态 |
| 单次请求成本 | **更高**（token 按量计费） | 更低 |
| 延迟 | **更高**（处理更多 token） | 更低 |
| 注意力质量 | 中段易丢失（§5 Lost in the Middle） | 内容少、密度相对高 |

表里最后两行最容易被忽略：窗口开大不只是"贵一点"——成本、延迟、注意力质量三笔账一起涨。

### 2.4 新手第一坑②：「窗口明明没超，怎么报超限？」——看不见的窗口构成

新手最懵的报错：明明只发了一句话，API 却回「上下文长度超限」。原因是把 §2.1 的图看成了「**我的输入** vs 窗口」，而 API 校验的是**总账**——两个最常被漏掉的构成：

1. **工具定义也在窗口里**。每个注册工具的名称、描述、参数 Schema 会转成 JSON 随请求发给模型：一个带 5 个参数的工具常见就占几百 token（量级示意，随词表浮动），挂上十几个工具、还没说第一句话，几千 token 已经没了——小窗口模型（8K/32K 档）直接被工具清单吃掉一小半。类比：去餐厅订位，占座的不只是吃饭的人，还有随身的背包和婴儿车（工具定义），以及给上菜留的空位（输出预留）。
2. **maxTokens 是「预扣」不是「结果」**。不少供应商（OpenAI/DeepSeek 兼容 API 均属此类，各家校验口径略有差异、以实际报错为准）在下发前校验的是「**输入 + maxTokens ≤ 窗口**」——输出上限设得越大，留给输入的空间越小。所以「输入没超却报超限」的头号嫌疑就是 maxTokens 预扣过大；把 maxTokens 从 8192 降到 2048、报错随之消失，是这类问题的经典剧情。maxTokens 本身的完整规格与调优判据 → [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制 §2.4]。

框架佐证这不是你一个人的坑：Spring AI 2.0.0 在 spring-ai-client-chat 里自带 `LastMaxTokenSizeContentPurger`（javap 实证）——构造时传入 `TokenCountEstimator + maxTokenSize`，`purgeExcess(...)` 按 token 估算从最老的消息开始丢、保住尾部内容不超预算：框架内部都为「总账超限」准备了专用工具。

**超限自查口诀——先算三笔账**：① 历史累积了多少（见坑③）；② 工具定义占了多少；③ maxTokens 预扣了多少。

把这次报错走一遍，三笔账在服务端加总的时刻一目了然：

```mermaid
sequenceDiagram
    autonumber
    participant U as 你（以为只发了一句话）
    participant API as 模型服务端

    U->>API: 用户输入「你好」（约 10 token）
    Note over API: 服务端算的是总账，不只算你这句话
    API->>API: 加上 System Prompt（数百 token）
    API->>API: 加上工具定义 × N（每个数百 token）
    API->>API: 加上全部对话历史
    API->>API: 再加 maxTokens 预扣（输出预留）
    API-->>U: ✗ 总账 + maxTokens > 窗口 → 400 上下文超限
```

读图要点：你以为的"输入"只有第一行；服务端校验的是最后一条——「把 maxTokens 从 8192 降到 2048、报错随之消失」的经典剧情，改变的就是倒数第二行那个预扣数。


## 3. Token 计数的实现

### 3.1 精确 Token 计数

```java
@Service
public class TokenCountingService {

    private final ChatClient chatClient;
    // ★ 一致性修正：原为 JTokkitTokenCounter——Spring AI 2.0.0 无此类；真实类是
    //   org.springframework.ai.tokenizer.JTokkitTokenCountEstimator（spring-ai-commons jar，javap 实证）
    private final JTokkitTokenCountEstimator tokenCounter;

    // 方式一：使用专门的 Token 计数器（不需要调用 LLM）
    // ★ 一致性修正：原为 count(text, model)——真实方法是 estimate(String)（TokenCountEstimator 接口），
    //   它没有"按模型切参数"的能力：词表 EncodingType 在构造器里定死
    public int countTokens(String text) {
        return tokenCounter.estimate(text);
    }

    // 方式二：通过 LLM 调用获取（精确但消耗 API 调用）
    // ★ 一致性修正：原为 TokenUsage——Spring AI 2.0.0 没有 TokenUsage 类，返回类型是
    //   org.springframework.ai.chat.metadata.Usage 接口（javap 实证）
    public Usage countWithModel(String prompt) {
        ChatResponse response = chatClient.prompt()
            .user(prompt)
            .call()
            .chatResponse();
        return response.getMetadata().getUsage();
    }
}

// jtokkit 是 OpenAI Tokenizer 的 Java 实现
// ★ 一致性修正：坐标不必手工引——spring-ai-commons 的 pom 已声明 com.knuddels:jtokkit:1.1.0
//   compile 依赖（pom 实证），引 spring-ai 坐标时随传递依赖自动进来
```

> ★ 一致性核对（本地 jar javap 实证，Spring AI 2.0.0）——上面两个类的真实形态，写代码以此为准：
>
> - **`TokenCountEstimator` 接口**（`org.springframework.ai.tokenizer` 包，spring-ai-commons jar），三个抽象方法：
>
> | 方法签名 | 返回 | 说明 |
> |---|---|---|
> | `int estimate(String text)` | int | 估算纯文本的 token 数（最常用） |
> | `int estimate(MediaContent content)` | int | 估算单条内容 |
> | `int estimate(Iterable<MediaContent> contents)` | int | 估算一批内容的合计 |
>
> - **`JTokkitTokenCountEstimator`** 两个构造器：`new JTokkitTokenCountEstimator()`（无参构造默认词表 `EncodingType.CL100K_BASE`，javap -c 实证）与 `new JTokkitTokenCountEstimator(EncodingType)`。
> - **`Usage`** 是接口不是类，全套读取方法（含缓存读写的 `Long` 出口）见 §7.1 的锚点；另有工具类 `org.springframework.ai.support.UsageCalculator`：静态方法 `getCumulativeUsage(Usage, ChatResponse)`（流式多段聚合累计）与 `isEmpty(Usage)`（判空防 NPE）。
>
> 一句话分工：`estimate()` 是**闸门口径**（预算判断、裁剪触发，本地零成本）；供应商返回的 `Usage` 是**计费口径**（真值）——两者有偏差，别互相冒充（坑① 的校准闭环靠的正是这个分工）。

### 3.2 对话历史 Token 估算

```java
@Service
public class ConversationTokenEstimator {

    private static final int SYSTEM_PROMPT_TOKENS = 300;  // 估算
    private static final int PER_MESSAGE_OVERHEAD = 4;    // 每条消息的固定开销
    private static final double CHINESE_TOKEN_RATIO = 1.5; // 中文：1字 ≈ 1.5 Token

    // ★ 一致性修正：原为 List<ChatMessage>——Spring AI 2.0.0 没有 ChatMessage 类（javap 报"找不到类"），
    //   真实类型是 org.springframework.ai.chat.messages.Message 接口
    public int estimateConversationTokens(
        String systemPrompt,
        List<Message> history,
        String currentUserInput
    ) {
        int total = 0;

        // System Prompt
        total += estimateTokens(systemPrompt);

        // 对话历史
        for (ChatMessage msg : history) {
            total += PER_MESSAGE_OVERHEAD;  // 角色标记开销
            total += estimateTokens(msg.getText());  // ★ 一致性修正：原为 msg.content()——Message 取文本的方法是 getText()（继承自 Content 接口，javap 实证）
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

- 自研记忆的接口地基（`ChatMemory` 四成员签名、`MessageWindowChatMemory` 的 `maxMessages` 默认 20 与 USER 消息边界对齐、Repository 挂载）→ [教程 05-SpringAI核心机制/04-Agent状态管理 §3.3]（全量签名另见 [教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储 §2.4]）
- Token 预算的分配与动态裁剪 → [教程 15-架构师进阶/00-上下文工程 §3]
- LLM 摘要压缩的 Advisor 完整实现（压缩触发、摘要 Prompt、渐进式三级压缩）→ [教程 05-SpringAI核心机制/04-Agent状态管理 §5.4] 与 [教程 15-架构师进阶/00-上下文工程 §4]

一句话对比三策略的取舍：滑动窗口最简单但机械丢旧信息；Token 级裁剪预算精确但仍按时间丢弃；摘要压缩保信息但有 LLM 调用成本与摘要失真风险。第四策略换了一个维度——**不按时间按重要性**保留：

### 4.4 策略四：选择性保留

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

研究表明，LLM 在处理长上下文时，对**中间部分**的注意力较弱——开头和结尾的信息更容易被"记住"，注意力呈 U 形分布：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph LIM["10 篇检索文档的注意力分布（U 形）"]
        D["10 篇文档按顺序进上下文"] --> P1["位置 1-2（开头）<br/>高注意力"]
        D --> P2["位置 3-4<br/>中等"]
        D --> P3["位置 5-6（正中间）<br/>最低 ⚠"]
        D --> P4["位置 7-8<br/>中等"]
        D --> P5["位置 9-10（结尾）<br/>高注意力"]
    end

    style LIM fill:#fff3e0
    style P3 fill:#ffcdd2
```

读图要点：排最中间的文档（红色）恰好是被"看丢"的那篇——不是没进窗口，是进了没被看见。这个现象的机制根源（注意力的远程衰减）在 [教程 01-LLM基础与Prompt工程/00-Transformer架构 §7]，那里有"同一个 RAG 请求、两种摆放、两种命运"的完整时序图；本篇给缓解手段。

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

六条降本杠杆按"动哪里"分类，每条给锚点：

| 策略 | 动什么 | 锚点 |
|------|--------|------|
| 压缩对话历史 | 历史做摘要/滑窗，别全量背着跑 | §4 策略谱系 |
| 减少 RAG 文档数量 | Top-K 收紧 + 提高相似度阈值 | §5.2 |
| 工具描述精简化 | 描述写短、不用的工具不挂载 | §2.4 坑②（工具定义占窗口） |
| 模型路由 | 简单问题走小模型 | 下文 `CostAwareRouter` 代码 |
| Prompt 缓存 | 重复的 System Prompt 走缓存计费 | [教程 15-架构师进阶/02-Prompt缓存与KVCache] |
| 输出长度限制 | maxTokens 按任务输出分布定 | [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制 §2.4] |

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

### 6.3 新手第一坑③：多轮对话的平方账——历史不是发一次，是每轮全量重发

多数人默认「10 轮对话的历史成本 = 每轮的历史 × 10」。错了，因为 LLM API **无状态**：服务端不记得你上一轮说过什么，每一轮请求都要把 System Prompt + **全部历史** + 新输入完整重发一遍。三轮对话在网络上实际长这样：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端
    participant A as LLM API（无状态）

    Note over C,A: 第 1 轮
    C->>A: system + 「你好」
    A-->>C: 回答 1
    Note over C,A: 第 2 轮——上一轮的内容必须原样重发
    C->>A: system + 「你好」 + 回答1 + 「继续」
    A-->>C: 回答 2
    Note over C,A: 第 3 轮——包袱越来越重
    C->>A: system + 「你好」 + 回答1 + 「继续」 + 回答2 + 「再讲细一点」
    A-->>C: 回答 3
    Note over C,A: 每轮请求都比上一轮更长，历史全程陪跑
```

第 n 轮的单次输入 ≈ 底座 + n × 每轮新增——于是 **n 轮的累计输入按平方涨**。拿数字感受一下（底座 200 token/轮、每轮新增 500 token，示意口径）：

| 轮次 n | 第 n 轮单次输入 | n 轮累计输入 |
|--------|--------------|-------------|
| 1 | 700 | ≈ 0.07 万 |
| 10 | 5,200 | ≈ 2.95 万 |
| 20 | 10,200 | ≈ 10.9 万 |
| 40 | 20,200 | ≈ 41.8 万 |

第 40 轮的单次输入只是第 1 轮的 29 倍（线性），累计账单却是 597 倍（平方）。三个体感后果：**账单随轮数平方上涨**；**响应越来越慢**（每轮要重新处理的输入越来越长）；**同样的窗口预算，能撑的轮数远比直觉短**。

两个治理方向别搞混：§6.2 的压缩/滑动窗口管的是「**单轮别撑爆窗口**」；而「system + 早期历史每轮原样重发」这部分重复开销，靠 **Prompt 缓存**命中来降费 → [教程 15-架构师进阶/02-Prompt缓存与KVCache]；累计口径的预算与归因 → [教程 11-企业级架构主干/08-成本治理与Token计量]。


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

// 调用时必须显式传会话号——2.0.0 的内存 Advisor 不再接受构造期默认会话号
// （.conversationId(...) builder 方法已删除），漏传直接抛 IllegalArgumentException：
String answer = chatClient.prompt()
    .user(userInput)
    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId)) // 每次调用必传
    .call()
    .content();

// Memory Advisor 自动按会话号注入历史消息
// 并在超过窗口时自动裁剪（MessageWindowChatMemory 默认窗口 20 条）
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

### 学完本篇的下钻地图

本篇负责把「窗口与 Token」的**机理**讲对；下面的篇目负责把它用成**生产能力**——按你卡住的问题挑着跳（每条一句话说明去那儿能拿到什么）：

- **Token 计量与指标治理** → [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]——`Usage` 的原始数字如何变成生产级指标：指标命名、SLO 与基数熔断。
- **成本治理** → [教程 11-企业级架构主干/08-成本治理与Token计量]——预算上限、配额、按租户/用户的成本归因怎么落地（本篇 §6 只给了成本模型的直觉）。
- **上下文工程与预算分配** → [教程 15-架构师进阶/00-上下文工程]——窗口预算在 System Prompt/工具/记忆/RAG 各层之间怎么分（本篇 §4 策略谱系的总设计图）。
- **推理参数** → [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制]——maxTokens 等参数的完整规格与调优判据（坑②那笔「预扣账」的参数正本）。
- **Lost in the Middle 不用外跳**——本篇 §5 已就地讲透现象与缓解，读完 §5 即闭环。


### 合上书自测

1. `ChatMemory` 接口有哪四个方法？其中哪个是 default 便捷形态？（接口签名的全量正本在 [教程 05-SpringAI核心机制/04-Agent状态管理 §3.3]——本篇只引用，答案学到那边再回来对）
2. `MessageWindowChatMemory` 默认保留多少条消息？裁剪时以哪种消息类型对齐？（同上，见该篇 §3.3）
3. 为什么实现 `CallAdvisor` 必须写 `getOrder()`？这个方法声明继承自哪个接口？（方法义务的正本在 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2.1]）
4. `Usage.getPromptTokens()` 的返回类型是什么？把它直接赋给 `int` 有什么风险？
5. 上下文管理四策略（滑动窗口 / Token 级裁剪 / 摘要压缩 / 选择性保留）各自的前提与代价是什么？
6. 「字符数 ÷ 4」的估算公式对中文为什么严重失真？分语种的粗算口径分别是什么？（坑①）
7. 只发了一句话却报「上下文超限」，应该先算哪三笔账？（坑②）
8. 多轮对话的累计输入为什么按平方增长？「单轮窗口」和「重复前缀的重复计费」分别靠什么手段治理？（坑③）
