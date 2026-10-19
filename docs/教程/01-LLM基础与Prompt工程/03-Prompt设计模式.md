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

| 示例数 | Token 消耗 | 准确率提升 | 适用场景 |
|--------|-----------|------------|----------|
| 0 (Zero-shot) | 最低 | 基线 | 简单任务 |
| 1 (One-shot) | +50 tokens | +5-10% | 格式示范 |
| 3-5 (Few-shot) | +150-250 | +15-25% | 推荐范围 |
| 10+ | +500+ | +25-30% | 复杂/边缘 case 多 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    X["示例数"] --> Y["准确率"]
    Y --> P1["0: 70%"]
    Y --> P2["1: 80%"]
    Y --> P3["3: 88%"]
    Y --> P4["5: 92%"]
    Y --> P5["10: 94%"]
    Y --> P6["20: 95%（边际递减）"]

    style P3 fill:#c8e6c9
    style P4 fill:#c8e6c9
```

**经验法则**：3-5 个 Few-shot 示例是性价比最高的区间。

### 2.4 示例选择的三个原则

1. **多样性**：覆盖不同类别和边界 case，不要全是简单例子。
2. **均衡性**：每个类别的示例数量大致相同，避免模型偏向多数类。
3. **顺序敏感性**：GPT/Claude 对最后几个示例更敏感，把最典型的放最后。


## 3. Chain-of-Thought（CoT）

### 3.1 核心思想

让模型"展示推理过程"，而不是直接给答案。这对多步推理任务（数学、逻辑、规划）至关重要。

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

    IMPLICIT --> T1["添加"请一步步思考""]
    IMPLICIT --> T2["添加"Let's think step by step""]

    EXPLICIT --> E1["Few-shot 中展示推理过程"]
    E1 --> E2["示例包含完整的推理步骤和最终答案"]

    style IMPLICIT fill:#bbdefb
    style EXPLICIT fill:#c8e6c9
```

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

下一篇我们将讨论**Prompt 模板管理**——如何版本化、A/B 测试、动态组装 Prompt。
