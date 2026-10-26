# Prompt 设计模式：Few-shot、Chain-of-Thought 与高级技巧

> 「本文是对 [教程 00-Agent基础与核心/02-ChatClient与对话模型 §2-§4] 的深入展开」

> **定位**：系统讲解 Prompt Engineering 的核心设计模式——Zero-shot、Few-shot、Chain-of-Thought、Self-Consistency、ReAct、Tree-of-Thoughts——并给出在 Spring AI `ChatClient` 中的 Java 实现与调优经验。
>
> **读者画像**：已经能用 `ChatClient` 写出基本的 Prompt，但希望系统掌握 Prompt 设计方法论、提升输出质量与稳定性的开发者。


## 1. Prompt 设计模式的分类体系

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    ROOT["Prompt 设计模式"]

    ROOT --> BASIC["基础模式"]
    ROOT --> REASON["推理增强模式"]
    ROOT --> DECOMP["分解模式"]
    ROOT --> ITER["迭代优化模式"]

    BASIC --> ZS["Zero-shot"]
    BASIC --> FS["Few-shot"]
    BASIC --> ROLE["Role-playing<br/>角色设定"]

    REASON --> COT["Chain-of-Thought<br/>思维链"]
    REASON --> SC["Self-Consistency<br/>多次采样投票"]
    REASON --> TOT["Tree-of-Thoughts<br/>思维树"]

    DECOMP --> REACT["ReAct<br/>推理+行动"]
    DECOMP --> PLAN["Plan-and-Execute<br/>先规划后执行"]

    ITER --> REFINE["Refine<br/>迭代精炼"]
    ITER --> CRITIC["Self-Critique<br/>自我批评"]

    style ROOT fill:#e1bee7
    style BASIC fill:#bbdefb
    style REASON fill:#c8e6c9
    style DECOMP fill:#fff9c4
    style ITER fill:#ffe0b2
```

读图要点：四族对应四类症状——输出格式不稳找基础模式、多步推理出错找推理增强、任务太大无从下手找分解、质量总是差一口气找迭代优化。后面各节按此顺序展开。


## 2. Zero-shot 与 Few-shot

### 2.1 Zero-shot

不给示例，直接描述任务。适合简单、明确的任务：

```java
String prompt = """
    将以下用户评论分类为「正面」「负面」「中性」：
    评论：{review}
    分类：
    """.replace("{review}", review);

String result = chatClient.prompt().user(prompt).call().content();
```

**优点**：Token 少、响应快。
**缺点**：格式不可控、边界 case 容易出错。

### 2.2 Few-shot：给模型看几个例子

```java
String fewShotPrompt = """
    任务：将用户评论分类为「正面」「负面」「中性」。

    示例 1：
    输入：这个产品太棒了，强烈推荐！
    输出：正面

    示例 2：
    输入：质量一般，用了一周就坏了。
    输出：负面

    示例 3：
    输入：包装不错，但功能还需要验证。
    输出：中性

    现在请分类：
    输入：{input}
    输出：
    """;
```

### 2.3 Few-shot 示例数选择

| 示例数 | Token 消耗 | 准确率（示意） | 适用场景 |
|--------|-----------|---------------|----------|
| 0 (Zero-shot) | 最低 | ~70%（基线） | 简单任务 |
| 1 (One-shot) | +50 tokens | ~80% | 格式示范 |
| 3-5 (Few-shot) | +150-250 | ~88-92% | **推荐区间** |
| 10 | +500+ | ~94% | 复杂/边缘 case 多 |
| 20 | +1000+ | ~95%（边际递减） | 极少值得 |

**经验法则**：3-5 个 Few-shot 示例是性价比最高的区间——从 5 加到 20，准确率只挪 2~3 个点，token 却翻四倍。表里的提升幅度是经验区间，不是论文结论——不同任务差异很大，必须用自家评测集验证（§8.4）。

### 2.4 示例选择的三个原则

1. **多样性**：覆盖不同类别和边界 case，不要全是简单例子。
2. **均衡性**：每个类别的示例数量大致相同，避免模型偏向多数类。
3. **顺序敏感性**：GPT/Claude 对最后几个示例更敏感，把最典型的放最后。

### 2.5 示例池怎么选：静态好控，动态能覆盖长尾

示例不是越多越好，难点在"选哪几个"。两种工程形态：

| 形态 | 做法 | 优点 | 代价/风险 | 适用 |
|------|------|------|-----------|------|
| 静态示例池 | 人工挑 3-5 个，随 Prompt 一起版本化 | 稳定、可审计、零额外延迟 | 覆盖不了长尾；示例会"过期" | 标签空间小、输入形态稳定 |
| 动态检索示例 | 把标注好的示例存成池，按 query 的嵌入相似度取 top-k | 长尾覆盖好、跨领域自适应 | 多一次检索延迟；检索错了会"教错"；必须防评测集泄漏 | 输入分布广、标注数据多 |

动态示例的三条纪律：① **示例标签必须经过和线上同一套校验**——Few-shot 靠模仿学习，一条错标示例的破坏力可能大于十句指令；② **示例池与评测集物理隔离**，否则离线指标虚高；③ 取 top-k 后仍要做类别均衡与去重，不能把 5 个几乎一样的例子全塞进去。示例的排序敏感性见 §2.4 第 3 条。


## 3. Chain-of-Thought（CoT）

### 3.1 核心思想

让模型"展示推理过程"，而不是直接给答案。这对多步推理任务（数学、逻辑、规划）至关重要——同一道题的两种命运摆在一起看：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant M as 模型

    U->>M: 商店 23 个苹果，卖 8 又进 15，现在几个？
    M-->>U: 「30 个」（一步给答案，中间计算不可见）
    Note over U,M: 答错了看不出错在哪一步；数字一复杂，跳步失误率上升
```

加上一句"请一步步推理"之后：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant M as 模型

    U->>M: 同一道题 + 「请一步步推理」
    M-->>U: 初始 23 → 卖 8：23−8=15 → 进 15：15+15=30
    M-->>U: 答案：30
    Note over U,M: 每一步可见、可检查——即使错，也错在某一步，可定位可修
```

两图对比就是 CoT 的全部价值：**把"凭感觉一口报答案"变成"把中间结果写出来"**——写出来的每一步都会成为下一步的上下文，模型相当于"打草稿"，跳步失误自然下降；代价是输出变长（token 更贵）。

```java
// 不加 CoT
String directPrompt = "小明有 5 个苹果，给了小红 2 个，又买了 3 个，现在有几个？";

// 加 CoT
String cotPrompt = """
    小明有 5 个苹果，给了小红 2 个，又买了 3 个，现在有几个？
    请一步步推理：
    """;
```

### 3.2 CoT 的两种触发方式

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    COT["Chain-of-Thought"] --> IMPLICIT["隐式 CoT<br/>（仅触发推理）"]
    COT --> EXPLICIT["显式 CoT<br/>（给推理示例）"]

    IMPLICIT --> T1["添加『请一步步思考』"]
    IMPLICIT --> T2["添加『Let's think step by step』"]

    EXPLICIT --> E1["Few-shot 中展示推理过程"]
    E1 --> E2["示例包含完整的推理步骤和最终答案"]

    style IMPLICIT fill:#bbdefb
    style EXPLICIT fill:#c8e6c9
```

读图要点：隐式靠一句话触发，轻、零示例成本，但推理的深度与格式不可控；显式在 Few-shot 里示范完整推理，重一些，但推理的**形态**（几步、什么风格、怎么收尾）都可控——生产上的多步任务首选显式（模板见 §3.3）。

### 3.3 显式 CoT 示例

```java
String cotFewShot = """
    Q: 一个商店有 23 个苹果。上午卖了 8 个，下午又进了 15 个。现在有几个？
    A: 让我一步步推理。
       初始：23 个
       上午卖了 8 个：23 - 8 = 15 个
       下午进了 15 个：15 + 15 = 30 个
       答案：30 个

    Q: 一个班级有 40 个学生。男生比女生多 4 个。男生有几个？
    A: 让我一步步推理。
       设女生 x 人，男生 x + 4 人
       x + x + 4 = 40
       2x = 36
       x = 18（女生）
       男生 = 18 + 4 = 22
       答案：22 个

    Q: {question}
    A:
    """;
```

### 3.4 CoT 的适用场景

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["任务类型"] --> Q1{"是否需要多步推理？"}
    Q1 -->|"是"| COT["✅ 使用 CoT"]
    Q1 -->|"否"| Q2{"是否是分类/提取？"}
    Q2 -->|"是"| NOCOT["❌ 不需要 CoT<br/>直接回答更快"]
    Q2 -->|"否"| Q3{"答案是否有唯一正确值？"}
    Q3 -->|"是"| COT
    Q3 -->|"否（创意/开放）"| NOCOT

    style COT fill:#c8e6c9
    style NOCOT fill:#bbdefb
```

怎么用这张图：按三问依次自检——任何一问答"否"都可以直接跳过 CoT；省下的 token 预算拿去喂 Few-shot 示例，通常比一句"一步步思考"更划算。

### 3.5 CoT 与推理模型：两种"思考"不是一回事

上面讲的 CoT 是**把推理过程写进输出**，靠 Prompt 逼模型多算几步。推理模型（reasoning model）走的是另一条路：模型在内部生成一段**不展示**的 reasoning tokens，再给出最终答案。两类模型处理同一道题的实际过程：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant N as 普通对话模型
    participant R as 推理模型

    U->>N: 同一道逻辑题
    Note over N: 推理只在你要求"一步步思考"时才写进输出
    N-->>U: 推理过程 + 答案（全部计输出 token）
    U->>R: 同一道逻辑题
    Note over R: 内部先生成 reasoning tokens——不展示，但占窗口、按输出计费
    R-->>U: 只回最终答案
    Note over U,R: 思考的账单照付，只是不给你看
```

Azure OpenAI 的说明很直接：reasoning tokens "never appear in the message content"，但**占用上下文窗口、按输出 token 计费**（[Azure OpenAI reasoning 指南](https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/reasoning)）；思考深度由 `reasoning_effort` 这类参数控制，而不是靠"请一步步思考"这句话。

所以两类模型的 Prompt 策略相反：

| | 普通对话模型 | 推理模型 |
|---|---|---|
| 多步推理 | 显式 CoT：给步骤、给推理示例 | 不必教它"怎么想"；说清目标、约束、验收标准即可 |
| 控制思考量 | 调 temperature / 提示步骤数 | 调 `reasoning_effort`（取值随模型不同） |
| 想看推理过程 | 输出里就有 | 原始 reasoning 不暴露；只能要"解释/结论摘要" |
| 成本 | 输出 token 随 CoT 变长 | 隐藏 reasoning tokens 也计费，可能比答案本身还贵 |

Spring AI 2.0 已把该参数接进 `OpenAiChatOptions`（javap 实证）：`builder().reasoningEffort("high")`；配置键的规范形态是 `spring.ai.openai.chat.reasoning-effort`。旧写法 `spring.ai.openai.chat.options.reasoning-effort` 仍能绑定（`options` 整层是 `@Deprecated(forRemoval = true)` 的兼容层），新代码别再用。

判定口诀：**先看模型类型，再决定要不要写 CoT**。给推理模型硬塞"Let's think step by step"，通常没有必要，也可能与它内置的推理策略冲突；给普通模型省掉 CoT，多步任务就会跳步。Self-Consistency（§4）在两类模型上都可用，但推理模型的单次采样更贵，采样数要按预算重算。


## 4. Self-Consistency（多路投票）

### 4.1 核心思想

CoT 的单次推理可能有误。**多次采样 + 投票**可以显著提升准确率。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    Q["问题"] --> S1["采样 1: CoT → 答案 A"]
    Q --> S2["采样 2: CoT → 答案 A"]
    Q --> S3["采样 3: CoT → 答案 B"]
    Q --> S4["采样 4: CoT → 答案 A"]
    Q --> S5["采样 5: CoT → 答案 A"]

    S1 --> VOTE["投票"]
    S2 --> VOTE
    S3 --> VOTE
    S4 --> VOTE
    S5 --> VOTE

    VOTE --> FINAL["最终答案: A（4/5 票）"]

    style VOTE fill:#c8e6c9
    style FINAL fill:#c8e6c9
```

读图要点：5 次采样里有 1 次"走岔了"（采样 3 得到 B）——单次推理确实可能错；但正确答案通常被多数路径命中，投票把"单次的运气"变成"统计上的稳"。代价是成本翻倍（§4.3），所以它留给关键决策。

### 4.2 Java 实现

```java
public Mono<String> selfConsistentAnswer(String question, int samples) {
    // 设置较高的 temperature 增加推理路径多样性。
    // 注意：call().content() 是阻塞调用，返回 String（不是 Mono）——想并行 samples 次采样，
    // 必须用 Mono.fromCallable 包住并 subscribeOn(boundedElastic) 挪到弹性线程池，
    // 再交给 flatMap 并发执行；直接循环调用会把 N 次采样变成串行阻塞
    return Flux.range(0, samples)
        .flatMap(i -> Mono.fromCallable(() ->
                    chatClient.prompt()
                        .user(question + "\n请一步步推理。")
                        .call()
                        .content())
                .subscribeOn(Schedulers.boundedElastic()))
        .collectList()
        .map(this::extractAndVote);
}

private String extractAndVote(List<String> answers) {
    // 提取每个回答的最终答案
    Map<String, Long> voteCount = answers.stream()
        .map(this::extractFinalAnswer)
        .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));

    return voteCount.entrySet().stream()
        .max(Map.Entry.comparingByValue())
        .map(Map.Entry::getKey)
        .orElseThrow();
}
```

### 4.3 成本-收益分析

| 采样数 | 准确率 | Token 成本 | 延迟 | 推荐场景 |
|--------|--------|-----------|------|----------|
| 1（单次 CoT） | ~85% | 1x | 1x | 一般任务 |
| 3 | ~92% | 3x | ~1x（可并行） | 推荐默认 |
| 5 | ~95% | 5x | ~1x | 关键决策 |
| 10 | ~97% | 10x | ~1x | 高价值、低频率 |

**关键洞察**：如果可以并行调用，延迟不会线性增加——只有成本增加。


## 5. ReAct 模式（Reasoning + Acting）

ReAct = 让模型交替进行**推理**（Thought）与**行动**（Action：工具调用），根据工具返回的 Observation（观察结果）继续推理，直到能给出 Final Answer。它是 Agent 执行循环的元模式，本篇作为 Prompt 设计视角只保留定位一句：**Prompt 设计者的 ReAct** = 用 System Prompt 约定推理格式骨架与工具使用纪律（模板见下面指针）；**框架的 ReAct** = Spring AI 2.0 的 `ToolCallingAdvisor` 自动跑循环，你只写工具与提示词。

模式全量知识以正本为准，本篇不再重复：

- 循环机制（Thought-Action-Observation 时序、终止条件）与 Spring AI 2.0 实现（`@Tool` 注解形态 / `FunctionToolCallback` 函数式形态的完整实证规格）→ [教程 00-Agent基础与核心/07-ReAct推理模式 §2-§3]（函数式注册另见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §5.1]）
- ReAct 的 Prompt 工程（通用工作原则模板、显式推理格式骨架、场景化模板）→ [教程 00-Agent基础与核心/07-ReAct推理模式 §4]
- 循环深度与成本控制 → [教程 00-Agent基础与核心/07-ReAct推理模式 §5]；与 Plan-and-Execute 的选型对比 → [教程 00-Agent基础与核心/07-ReAct推理模式 §6] 与 [教程 00-Agent基础与核心/08-Plan-and-Execute模式 §5]


## 6. Plan-and-Execute（先规划后执行）

Plan-and-Execute = 先让 LLM 生成完整步骤计划，再逐步（无依赖步骤可并行）执行，最后综合答案——与 ReAct"边推理边执行"的最大差异是**规划与执行物理分离**（ReAct 适合任务不确定、需要根据中间结果调整策略；Plan-and-Execute 适合任务结构清晰、步骤可并行、需要全局视角）。

模式全量知识以正本为准，本篇不再重复：

- 规划-执行分离架构与组件职责（Planner/Dispatcher/Executor/Validator）→ [教程 00-Agent基础与核心/08-Plan-and-Execute模式 §2]
- 完整实现（结构化输出生成计划、Executor、编排器、Replan 机制）→ [教程 00-Agent基础与核心/08-Plan-and-Execute模式 §4]——响应式栈可用 `Flux.merge` 并行执行无依赖步骤（Reactor 操作符正本见 [教程 04-Reactor响应式实操]）
- 与 ReAct 的深度对比与选型（执行流对比图、决策维度、何时选谁、混合模式）→ [教程 00-Agent基础与核心/08-Plan-and-Execute模式 §5]


## 7. Self-Critique（自我批评与精炼）

### 7.1 单轮精炼

```java
// 初稿
String draft = chatClient.prompt()
    .user("写一段关于" + topic + "的技术总结")
    .call()
    .content();

// 自我批评 + 精炼
String refined = chatClient.prompt()
    .user("""
        以下是关于 %s 的技术总结初稿。请：
        1. 指出其中的不准确之处
        2. 补充遗漏的关键点
        3. 输出改进后的版本

        初稿：%s
        """.formatted(topic, draft))
    .call()
    .content();
```

### 7.2 多轮精炼循环

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    DRAFT["初稿"] --> CRITIQUE["批评"]
    CRITIQUE --> REFINE["精炼"]
    REFINE --> Q{"达到质量阈值？"}
    Q -->|"否"| CRITIQUE
    Q -->|"是"| FINAL["最终输出"]

    style Q fill:#fff9c4
    style FINAL fill:#c8e6c9
```

读图要点：循环的刹车在"达到质量阈值？"这个判断上——生产实现里它通常是「批评意见为空」或「达到最大轮数」二选一，对应下面代码里的 `maxRounds`；没有刹车的自我精炼会无限烧 token。

```java
public Mono<String> iterativeRefine(String task, int maxRounds) {
    // 初稿与每一轮 refine 都是阻塞的 call().content()（返回 String，不是 Mono）：
    // 先用 Mono.fromCallable + boundedElastic 把初稿包成 Mono 起链，
    // 之后每轮 reduce 用 flatMap 串行衔接——上一轮的输出是下一轮的输入
    Mono<String> firstDraft = Mono.fromCallable(
            () -> chatClient.prompt().user(task).call().content())   // 初稿
        .subscribeOn(Schedulers.boundedElastic());

    return Flux.range(0, maxRounds)
        .reduce(firstDraft, (current, round) -> current.flatMap(text ->
            Mono.fromCallable(() ->
                    chatClient.prompt()
                        .user("批评并改进（第 " + (round + 1) + " 轮）：\n" + text)
                        .call()
                        .content())
                .subscribeOn(Schedulers.boundedElastic()))
        );
}
```


## 7.5 适用场景与不适用场景

**适用场景**：为「回答质量不稳」设计系统性解法（Few-shot 补格式稳定、CoT 补推理、Self-Consistency 补关键决策、ReAct/Plan-and-Execute 补工具与编排——按症状选模式）；通读一遍建立「什么症状用什么模式」的选型直觉。
**不适用场景**：各模式的框架级实现正本（ReAct/Plan-and-Execute 的完整机制在 [教程 00-Agent基础与核心/07-ReAct推理模式] 与 [教程 00-Agent基础与核心/08-Plan-and-Execute模式]，本篇是 Prompt 设计视角）；效果差的系统性调优流程（→ [教程 18-调优实战与方法论/03-Prompt调优工程]）。

## 8. Prompt 设计的通用原则

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    PRINCIPLES["Prompt 设计六大原则"]

    PRINCIPLES --> P1["1. 明确角色<br/>设定 Expert 身份"]
    PRINCIPLES --> P2["2. 明确格式<br/>输出 JSON / Markdown / 自定义"]
    PRINCIPLES --> P3["3. 明确约束<br/>长度限制、禁止事项"]
    PRINCIPLES --> P4["4. 给出示例<br/>Few-shot 比纯描述更有效"]
    PRINCIPLES --> P5["5. 分步推理<br/>复杂任务用 CoT"]
    PRINCIPLES --> P6["6. 负面示例<br/>「不要这样做」的例子"]

    style PRINCIPLES fill:#e1bee7
```

### 8.1 完整的高质量 Prompt 模板

```java
String highQualityPrompt = """
    ## 角色
    你是一位资深的 Java 架构师，精通 Spring Boot 和微服务架构。

    ## 任务
    为以下需求设计技术方案。

    ## 需求
    {requirement}

    ## 输出格式
    请严格按照以下结构输出：
    ```json
    {
      "summary": "一句话方案概述",
      "components": [
        {"name": "组件名", "responsibility": "职责", "tech": "技术选型"}
      ],
      "dataFlow": "数据流向描述",
      "risks": ["风险1", "风险2"],
      "alternatives": "其他可选方案"
    }
    ```

    ## 约束
    - 技术栈限定：Spring Boot 4.1 + Java 21
    - 方案需可落地，不要空中楼阁
    - 风险至少列 2 个
    - 不要使用 XML 配置

    ## 示例
    需求：实现一个简单的用户注册接口
    ```json
    {
      "summary": "基于 Spring MVC 的 RESTful 注册 API",
      "components": [
        {"name": "RegistrationController", "responsibility": "接收请求", "tech": "Spring MVC"},
        {"name": "UserService", "responsibility": "业务逻辑", "tech": "Spring Service"},
        {"name": "UserRepository", "responsibility": "持久化", "tech": "Spring Data JPA"}
      ],
      ...
    }
    ```

    ## 开始
    """;
```

### 8.2 三种高频失败模式：冲突、污染、挤压

Prompt 出问题，多数不是"模型不够聪明"，而是输入结构有缺陷。三类症状与根因：

| 失败模式 | 典型现场 | 根因 | 修法 |
|---------|---------|------|------|
| **指令冲突** | 系统提示"回答不超过 50 字"，用户模板又要求"详细展开 500 字" | 同一约束有多个来源，模型只能猜优先级 | 硬约束只留一个来源（通常系统提示）；用户输入只放任务参数，不重复/覆盖约束 |
| **示例污染** | Few-shot 里混进一条错标、旧 schema、或与当前任务不同分布的例子 | 模型按示例模仿，示例的示范作用往往压过抽象指令 | 示例与线上同一套校验；schema 变更时全量重审；示例池与评测集隔离 |
| **长度挤压** | 系统提示 + 10 个示例 + 8 段 RAG + 长历史，把真正的问题挤到中段 | 上下文窗口有限；经验上中段信息最容易被忽略 | 给输入做 token 预算（§8.3）；示例/历史可裁，指令和当前问题不可裁 |

三条的共同点：**坏输入不会报错，只会让输出"看起来还行"**。所以不要靠肉眼验收，要靠固定评测集（§8.4）。

### 8.3 长度挤压时，先裁谁？

长 Prompt 不是"信息越多越好"，而是**预算分配**。按优先级从高到低：

1. **当前任务与硬约束**（不可裁）
2. **输出格式契约**（不可裁，裁了格式就崩）
3. **最相关的 RAG 片段**（可裁数量，不可裁到 0）
4. **对话历史**（先摘要/滑窗，保留最近轮次）
5. **Few-shot 示例**（可减到 1-3 个，优先保留边界 case）
6. **背景介绍/角色修饰**（最先裁）

落地时用 tokenizer 实测，不要用字符数估：中文和英文的 token/字符比差异很大（见 [教程 01-LLM基础与Prompt工程/01-Embedding原理 §9.1] 的 jtokkit 实测）。给每块设预算上限，超了就按上表从上往下裁；裁完再跑评测集，确认没裁掉关键信息。

### 8.4 评估驱动迭代：一次只改一个变量

Prompt 调优最忌"凭感觉改一版，试几个 case 觉得好就上线"。最小闭环：

1. **固定评测集**：30-100 条，覆盖正常、边界、对抗输入；与 Few-shot 示例池隔离。
2. **固定指标**：格式合规率（能否被 `entity()` 解析）、任务准确率、平均 token、P95 延迟——至少各看一个。
3. **一次只改一个变量**：改示例数就不动指令，改指令就不动模型；否则归因不了。
4. **版本化**：Prompt 模板进版本库，带版本号/变更说明；线上日志记录"哪版 Prompt + 哪个模型"。
5. **灰度和回滚**：新版本先小流量，指标劣化能一键切回。

版本化与 A/B 的工程正本在 [教程 01-LLM基础与Prompt工程/04-Prompt模板管理]；系统性调优流程在 [教程 18-调优实战与方法论/03-Prompt调优工程]。本篇只强调一条：**没有评测集的"优化"只是换了一种写法，不是改进**。


## 9. 总结

Prompt 设计模式不是"记住哪个公式"，而是**理解每种模式解决的问题，然后组合使用**：

1. **Few-shot 是基础**——3-5 个高质量示例比 500 字描述更有效。
2. **CoT 用于推理**——涉及多步计算、逻辑推断时必加 CoT。
3. **Self-Consistency 用于关键决策**——多次采样投票，用成本换准确率。
4. **ReAct 用于工具调用**——Spring AI 的 Tool Calling 天然支持。
5. **Plan-and-Execute 用于复杂编排**——先全局规划，再并行执行。
6. **Self-Critique 用于质量提升**——让模型自己批评自己，多轮精炼。

### 合上书自测

1. `FunctionToolCallback.builder` 的四个静态工厂分别对应什么函数形态？需要读 `ToolContext` 时选哪个？（工具注册的完整实证规格正本在 [教程 00-Agent基础与核心/07-ReAct推理模式 §2-§3] 与 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §5.1]——本篇只带过，答案学到那边再回来对）
2. Few-shot 示例数从 5 增到 20，准确率与成本分别怎么变化？"性价比最高"的区间是？
3. 哪两类任务不该加 CoT？判定流程的第一问是什么？
4. Self-Consistency 用成本换准确率，它的适用前提是什么？为什么并行采样时延迟不随采样数线性增长？
5. 同一个任务，什么信号提示你该从 ReAct 换成 Plan-and-Execute？
6. 推理模型与普通模型的 CoT 策略为什么相反？reasoning tokens 在账单和上下文里各占什么位置？（§3.5）
7. Few-shot 示例错标一条，为什么比多写一句"请准确分类"更危险？（§2.5 / §8.2）
8. 上下文快满时，按什么顺序裁？为什么不能按"谁长裁谁"？（§8.3）

下一篇我们将讨论**Prompt 模板管理**——如何版本化、A/B 测试、动态组装 Prompt。
