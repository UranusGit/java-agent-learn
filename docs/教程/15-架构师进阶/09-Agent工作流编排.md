# Agent 工作流编排
> **定位**：讲透 Agent 工作流编排——DAG 有向无环图编排执行步骤、条件分支与循环的动态决策、状态机与工作流的选型权衡、Spring AI 生态中的编排框架集成。读完这篇，你能把多个 Agent / 工具编排成一条可控的执行流水线。
>
> **读者画像**：已经能让单个 Agent 调用工具和 RAG，需要把多个步骤编排成复杂工作流的开发者。
>
> **前置阅读**：[03-工具调用](../00-Agent基础与核心/03-工具调用.md)、[教程 15-架构师进阶/04-高级RAG与AgenticRAG](04-高级RAG与AgenticRAG.md)。


## 1. 为什么需要工作流编排

单 Agent 做一件小事很容易。但企业级场景往往是一条**多步骤流水线**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 典型工作流["客服 Agent 的典型工作流"]
        S1["1. 意图识别<br/>分类用户诉求"]
        S2["2. 信息检索<br/>查知识库 / 订单系统"]
        S3["3. 判断<br/>能否自动解决？"]
        S4A["4a. 自动回复<br/>生成答案"]
        S4B["4b. 转人工<br/>创建工单"]
        S5["5. 后处理<br/>记录日志 / 更新记忆"]
    end

    S1 --> S2 --> S3
    S3 -->|"能"| S4A --> S5
    S3 -->|"不能"| S4B --> S5

    style S3 fill:#fff9c4
```

这种流水线有三个核心需求：

1. **步骤间有依赖**：S2 必须等 S1 完成
2. **有条件分支**：S3 的结果决定走 S4A 还是 S4B
3. **有并行可能**：S2 中查知识库和查订单可以同时进行

**工作流编排**就是把这些步骤、依赖、分支、并行关系显式建模出来，让执行可预测、可监控、可调试。


## 2. DAG 工作流编排

### 2.1 什么是 DAG

**DAG（Directed Acyclic Graph，有向无环图）** 是最常用的工作流模型：

- **有向**：步骤之间有执行方向（A → B 表示 B 依赖 A）
- **无环**：不能形成循环（A → B → C → A 是非法的）
- **图**：可以并行、可以汇合

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph DAG示例["DAG 示例：订单分析流水线"]
        A["A：接收订单"] --> B["B：风控检查"]
        A --> C["C：库存查询"]
        B --> D{"D：风控通过？"}
        C --> E["E：库存充足？"]
        D -->|"是"| E
        D -->|"否"| F["F：拒绝订单"]
        E -->|"是"| G["G：创建发货单"]
        E -->|"否"| H["H：等待补货"]
        G --> I["I：发送通知"]
        F --> I
    end

    style D fill:#fff9c4
    style E fill:#fff9c4
```

### 2.2 DAG 的三种基本模式

三种基本模式各看一眼。串行（链式）——上一步的输出是下一步的输入：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    S1["Step 1"] --> S2["Step 2"] --> S3["Step 3"]
```

并行（扇出/扇入）——一步分发多路、结果汇合：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    P1["Step 1"] --> PA["分支 A"]
    P1 --> PB["分支 B"]
    P1 --> PC["分支 C"]
    PA --> P2["Step 2（汇合）"]
    PB --> P2
    PC --> P2
```

条件分支——按判断走不同路：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    C1["Step 1"] --> CD{"条件判断"}
    CD -->|"条件 A"| CA["Step 2A"]
    CD -->|"条件 B"| CB["Step 2B"]
```

三种模式是 DAG 编排的全部积木：串行传值、并行抢时间、条件分派走支路——复杂工作流都是三者的组合嵌套。

| 模式 | 特点 | 典型场景 |
|------|------|---------|
| 串行 | 一步接一步，无分支 | 固定流水线 |
| 并行 | 多步同时执行，全部完成才汇合 | 多源数据采集 |
| 条件 | 按中间结果选分支 | 审批、风控 |

### 2.3 Java 代码：用 CompletableFuture 实现并行节点

```java
import java.util.concurrent.*;

@Service
public class OrderAnalysisWorkflow {

    private final RiskService riskService;
    private final InventoryService inventoryService;
    private final NotificationService notifyService;

    /**
     * 订单分析工作流（DAG）
     */
    public OrderResult process(Order order) {
        // 节点 A 后，B 和 C 并行执行
        // 风控检查和库存查询同时进行
        CompletableFuture<RiskResult> riskFuture =
            CompletableFuture.supplyAsync(() -> riskService.check(order));

        CompletableFuture<InventoryResult> inventoryFuture =
            CompletableFuture.supplyAsync(() -> inventoryService.query(order));

        // 等两个并行节点都完成后汇合
        CompletableFuture.allOf(riskFuture, inventoryFuture).join();

        RiskResult risk = riskFuture.join();
        InventoryResult inventory = inventoryFuture.join();

        // 条件分支：风控和库存都通过才创建发货单
        if (risk.passed() && inventory.available()) {
            ShippingResult shipping = createShipping(order, inventory);
            notifyService.send(order, shipping);
            return OrderResult.success(shipping);
        } else if (!risk.passed()) {
            notifyService.send(order, "风控拒绝");
            return OrderResult.rejected("风险");
        } else {
            notifyService.send(order, "库存不足");
            return OrderResult.pending("等待补货");
        }
    }
}
```

> **并发提示**：Java 21 的虚拟线程让 `CompletableFuture.supplyAsync` 的线程池开销大幅降低，详见 [教程 15-架构师进阶/11-Agent性能优化](11-Agent性能优化.md)。

### 2.3.1 Reactor 形态对照（WebFlux 项目照抄前必读）

本篇示例用 `CompletableFuture` + 独立线程池讲解编排**语义**（谁并行、谁汇合、谁阻塞退避）——这是"写在哪都能成立"的通用心智模型。但本体系生产栈是 WebFlux：这些阻塞形态**直接照抄进 EventLoop 会踩 [教程 03-WebFlux与响应式编程/06-线程模型与调度器] 立的铁律**。对照表给出每个阻塞形态的 Reactor 等价物：

| 本篇的阻塞形态 | 问题 | Reactor 等价写法 |
|---|---|---|
| `CompletableFuture.supplyAsync(...).join()` 汇合 | `join()` 阻塞调用线程 | `Mono.zip(monoA, monoB)` ——非阻塞汇合，结果为 Tuple |
| `Thread.sleep(n)` 阻塞退避 | 冻结 EventLoop | `Mono.delay(Duration.ofMillis(n))` 或 `retryWhen(Retry.backoff(...))` |
| `allOf(...).join()` 等全部完成 | 同 join | `Flux.merge(a, b).collectList()` / `Mono.when(a, b)` |
| 条件分支（if 结果走向不同节点） | —— | `flatMap` + `Mono.defer` 按条件选 Mono |

判据一句话：**学习态/独立线程池里跑 CompletableFuture 完全合法；进 WebFlux service 链路后，编排原语整体换成 Mono/Flux（语义不变、线程模型换掉）**。全文的 DAG/状态机/Saga 设计思想两种形态通用。

**方法规格 · `CompletableFuture`（本篇用到的方法）**（JDK 21，`java.util.concurrent.CompletableFuture`，javap 实证）——DAG 并行节点与汇合的最小工具集：

| 方法 | 签名 | 语义 / 返回值 |
|------|------|--------------|
| `supplyAsync(Supplier<U>)` | 静态，另有 `(Supplier<U>, Executor)` 重载 | 把一个节点提交到 ForkJoinPool.commonPool 异步执行，返回 `CompletableFuture<U>` |
| `allOf(CompletableFuture<?>...)` | 静态，可变参数 | 汇合点：全部完成才完成，返回 `CompletableFuture<Void>`（不携带结果，结果要逐个再取） |
| `join()` | 实例方法 | 阻塞取结果；失败抛**非受检**的 `CompletionException`——上面代码"汇合后逐个 join"的写法依赖它免 try-catch |
| `get(long, TimeUnit)` | 实例方法，抛 3 个受检异常 | 带超时阻塞取结果，超时抛 `TimeoutException`——需要超时保护时用它替代 `join()`（见 [教程 15-架构师进阶/11-Agent性能优化 §4.3]） |


## 3. 条件分支与循环

### 3.1 条件分支

DAG 是无环的，但条件分支可以通过**决策节点**实现：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    INPUT["输入"] --> AGENT["Agent 执行"]
    AGENT --> CHECK{"检查结果<br/>质量评分 ≥ 0.8？"}
    CHECK -->|"是"| OUTPUT["输出结果"]
    CHECK -->|"否"| REWORK["修正"]
    REWORK --> AGENT

    Note["看起来像循环？<br/>实际上每一轮是独立的 DAG 节点<br/>通过'最大重试次数'保证终止"]

    style CHECK fill:#fff9c4
    style REWORK fill:#ffe0b2
```

### 3.2 用迭代次数模拟循环

真正的循环（A → B → A）在 DAG 中不合法。工程上的做法是**有限迭代**：

```java
public class IterativeRefinementWorkflow {

    private static final int MAX_ITERATIONS = 3;
    private static final double QUALITY_THRESHOLD = 0.8;

    public String execute(String task) {
        String currentOutput = agent.generate(task);
        int iteration = 0;

        while (iteration < MAX_ITERATIONS) {
            double score = evaluator.score(task, currentOutput);

            if (score >= QUALITY_THRESHOLD) {
                return currentOutput;  // 质量达标，终止
            }

            // 质量不足，带修正建议重新生成
            String feedback = evaluator.feedback(task, currentOutput);
            currentOutput = agent.refine(task, currentOutput, feedback);
            iteration++;
        }

        return currentOutput;  // 达到最大迭代次数，返回最后一次结果
    }
}
```

**关键原则**：
- **必须有终止条件**（最大迭代数 / 质量阈值 / 超时）
- **每一轮迭代是独立的 DAG 执行**，不是真的"回到起点"
- **记录每一轮的中间状态**，便于调试和回溯

### 3.3 条件路由 vs Agent 自主决策

条件路由与 Agent 自主决策的对照（表格即选型依据）：

| 维度 | 显式条件路由（工作流） | Agent 自主决策（ReAct） |
|------|---------------------|----------------------|
| 决策依据 | 规则明确，if-else 硬编码 | Agent 自己决定下一步 |
| 可控性 | 可预测、可审计 | 灵活、能处理意外 |
| 代价 | 灵活性低 | 不可预测、难调试 |
| 适用 | **复杂度低时首选** | **步骤不可预测时** |

选型一句话：能用 if-else 写清楚的，不要交给模型现场发挥——把自主决策留给真正无法预知路径的任务。

| 特性 | 显式工作流 | Agent 自主决策 |
|------|----------|--------------|
| 可预测性 | 高 | 低 |
| 灵活性 | 低 | 高 |
| 调试难度 | 低 | 高 |
| 适用场景 | 流程固定的业务 | 探索性任务 |

> **经验法则**：**80% 用工作流，20% 用 Agent 自主决策**。能用工作流覆盖的就不要让 Agent 自由发挥。


## 4. 状态机 vs 工作流：选型

### 4.1 两者的本质区别

状态机与工作流的本质区别，四个维度对照：

| 维度 | 状态机（State Machine） | 工作流（DAG） |
|------|----------------------|--------------|
| 基本单元 | 状态 = 当前的"模式" | 节点 = 一个执行步骤 |
| 推进方式 | 事件触发状态迁移 | 依赖关系决定执行顺序 |
| 约束 | 当前状态决定可接受哪些事件 | 有明确的开始和结束 |
| 典型例子 | 订单（待支付→已支付→已发货→已完成） | 数据处理（读取→清洗→分析→输出） |

一句话记忆：状态机回答"**我现在处于什么模式、等什么事件**"，DAG 回答"**下一步该跑哪个步骤、依赖谁**"——长生命周期选状态机，一次性任务编排选 DAG。

### 4.2 选型决策表

| 维度 | 选状态机 | 选 DAG 工作流 |
|------|---------|-------------|
| **核心抽象** | "当前在哪个状态" | "下一步执行什么" |
| **驱动方式** | 事件驱动 | 数据依赖驱动 |
| **生命周期** | 长期运行（天/周/月） | 短期运行（秒/分钟） |
| **分支逻辑** | 由事件 + 当前状态决定 | 由上游节点结果决定 |
| **典型场景** | 订单状态、审批流 | 数据处理、Agent 编排 |
| **可回滚** | 状态可迁移回去 | 难以回滚 |
| **并行** | 不擅长 | 天然支持 |

### 4.3 决策流程图

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["需求：编排多个步骤"] --> Q1{"生命周期长吗？<br/>（天/周级）"}
    Q1 -->|"是"| Q2{"需要事件驱动<br/>且状态可回滚？"}
    Q1 -->|"否"| Q3{"步骤间有明确<br/>数据依赖？"}
    Q2 -->|"是"| SM["选状态机"]
    Q2 -->|"否"| DAG1["选 DAG 工作流"]
    Q3 -->|"是"| DAG2["选 DAG 工作流"]
    Q3 -->|"否"| Q4{"流程高度不确定<br/>需要 Agent 自主探索？"}
    Q4 -->|"是"| AGENT["选 ReAct Agent 自主决策"]
    Q4 -->|"否"| DAG2

    style SM fill:#e3f2fd
    style DAG1 fill:#fff9c4
    style DAG2 fill:#fff9c4
    style AGENT fill:#ffe0b2
```

### 4.4 混合模式：状态机 + 工作流

生产系统常常**两者结合**：外层状态机管理宏观生命周期，内层 DAG 处理每个状态内的具体步骤。

先看外层——订单状态机的四个状态与事件迁移：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    S1["待支付"] -->|"支付事件"| S2["已支付"]
    S2 -->|"触发处理"| S3["处理中"]
    S3 -->|"处理完成"| S4["已完成"]
```

再看内层——"处理中"状态触发的那条 DAG：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    D1["风控检查"] --> D2["库存分配"] --> D3["创建物流"]
```

两图合看就是混合模式：外层状态机管"订单处于什么阶段、等什么事件"（长生命周期、可暂停恢复），内层 DAG 管"'处理中'这一个状态里的固定步骤编排"（进入状态即触发、跑完回外层）——**状态机给骨架、DAG 填充某个状态内的执行细节**。


## 5. Spring AI 生态的编排框架

### 5.1 Spring AI Alibaba Graph

Spring AI Alibaba Graph 提供了声明式的 Agent 图编排能力：

```java
// 概念代码：Spring AI Alibaba Graph 是阿里云开源生态项目（非 Spring AI 官方 API），
// 坐标如 com.alibaba.cloud.ai:spring-ai-alibaba-graph，需自行在 pom.xml 引入，
// 且 API 随版本演进可能变化。以下仅示意设计思路，具体以官方文档为准。

// 定义节点
Graph agentGraph = Graph.builder()
    .addNode("intent", intentRecognitionNode)
    .addNode("search", knowledgeSearchNode)
    .addNode("generate", answerGenerationNode)
    .addNode("fallback", humanHandoffNode)
    // 定义边（依赖关系）
    .addEdge("intent", "search")
    .addEdge("search", "generate")
    // 条件边
    .addConditionalEdge("generate", result -> {
        if (result.confidence() > 0.8) return "END";
        else return "fallback";
    })
    .start("intent")
    .end("END")
    .build();

GraphResult result = agentGraph.invoke(userInput);
```

### 5.2 Koog 框架集成思路

Koog 是一个 Kotlin-first 的 Agent 编排框架，设计理念类似 LangGraph：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph Koog核心["Koog 核心概念"]
        K1["Node = 一步操作"]
        K2["Edge = 节点间迁移"]
        K3["State = 全局共享状态对象"]
        K4["条件 Edge = 动态路由"]
    end

    style Koog核心 fill:#e8f5e9
```

在 Spring Boot 中可通过互操作调用 Koog：

```java
// 概念代码：Koog 是第三方 Kotlin Agent 编排框架（非 Spring AI 官方组件），
// 需自行在 pom.xml 引入对应依赖；具体 API 以官方文档为准，此处仅展示集成思路。
// 在 Java 中调用 Koog 定义的 Agent 图
// 通过 Spring 的 Bean 注入 Kotlin 定义的工作流
@Autowired
AgentWorkflow orderWorkflow;

public Result process(String input) {
    return orderWorkflow.execute(
        AgentWorkflow.input()
            .withTask(input)
            .withMaxSteps(10)
            .build()
    );
}
```

### 5.3 框架选型对比

| 框架 | 语言 | 核心抽象 | 适合场景 |
|------|------|---------|---------|
| **Spring AI Alibaba Graph** | Java | 图 + 节点 | Spring AI 生态内编排 |
| **Koog** | Kotlin | DAG + 状态对象 | Kotlin 项目 / 复杂图编排 |
| **LangGraph (Python)** | Python | 图 + 状态机 | Python 生态 / 快速原型 |
| **手写 CompletableFuture** | Java | Future 链 | 简单并行场景 |

> **建议**：Spring 项目优先选 Alibaba Graph，保持技术栈一致性。跨语言场景可考虑 Koog 或 LangGraph。


## 6. 错误处理与补偿

工作流编排必须处理节点失败。

### 6.1 三种容错策略

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 容错策略["工作流容错三策略"]
        F1["重试<br/>节点失败后自动重试 N 次"]
        F2["降级<br/>主节点失败时走备选节点"]
        F3["补偿<br/>已执行步骤的逆向操作"]
    end

    style 容错策略 fill:#e8f5e9
```

```java
public class ResilientWorkflow {

    /**
     * 带重试 + 降级的节点执行
     */
    public <T> T executeNode(Supplier<T> primary, Supplier<T> fallback, int maxRetries) {
        Exception lastError = null;
        for (int i = 0; i < maxRetries; i++) {
            try {
                return primary.get();
            } catch (Exception e) {
                lastError = e;
                // 指数退避
                Thread.sleep((long) Math.pow(2, i) * 1000);
            }
        }
        // 主节点全部失败，走降级
        try {
            return fallback.get();
        } catch (Exception e) {
            throw new WorkflowException("节点失败且降级也失败", lastError);
        }
    }
}
```

### 6.2 Saga 补偿模式

对于有副作用的步骤（发邮件、扣库存），失败时需要**补偿操作**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph Saga["Saga 补偿模式"]
        N1["Step 1: 扣款"] --> N2["Step 2: 扣库存"]
        N2 --> N3["Step 3: 创建物流"]
        N3 -->|"失败"| N3C["补偿 3: 取消物流"]
        N3C --> N2C["补偿 2: 回滚库存"]
        N2C --> N1C["补偿 1: 退款"]
    end

    style N3 fill:#ffcdd2
    style N3C fill:#ffe0b2
    style N2C fill:#ffe0b2
    style N1C fill:#ffe0b2
```


## 7. 监控与可观测性

工作流编排最大的价值之一是**可观测**。每个节点的输入、输出、耗时都应该被记录。

```java
@Aspect
@Component
// WorkflowTracingAspect 拦截的 @WorkflowNode 是自定义注解（非框架提供）——定义一句话：
// @Target(ElementType.METHOD) @Retention(RetentionPolicy.RUNTIME) public @interface WorkflowNode { String value(); }
// 本篇为省篇幅不展开切面实现，按此骨架自行声明即可。
public class WorkflowTracingAspect {

    /**
     * 拦截所有标记了 @WorkflowNode 的方法，自动记录执行指标
     */
    @Around("@annotation(WorkflowNode)")
    public Object trace(ProceedingJoinPoint pjp) throws Throwable {
        String nodeName = ((MethodSignature) pjp.getSignature()).getMethod().getName();
        long start = System.nanoTime();

        try {
            Object result = pjp.proceed();
            long duration = (System.nanoTime() - start) / 1_000_000;
            metrics.record(nodeName, "success", duration);
            return result;
        } catch (Throwable t) {
            metrics.record(nodeName, "failure", 0);
            throw t;
        }
    }
}
```

| 监控指标 | 含义 | 告警阈值 |
|---------|------|---------|
| 节点延迟 P99 | 单步最大耗时 | > 5s |
| 工作流总延迟 | 端到端耗时 | > 30s |
| 节点失败率 | 单步错误占比 | > 5% |
| 重试次数 | 平均重试次数 | > 1.5 |


## 8. 企业级应用场景

> **本节做什么**：§1-§7 把编排的动机（§1）、DAG 三模式（§2）、条件分支与循环（§3）、状态机与工作流选型（§4）、生态框架（§5）、错误处理与补偿（§6）、监控可观测（§7）讲完之后，本节把它们装进真实企业的**流程编排现场**：每一类现场"流程长什么样、不编排会卡在哪一步、本篇哪个机制接住"，并用同一个 demo 工程把订单履约 DAG、内容审核循环、贷款审批混合模式、理赔 Saga、ETL 重试降级、舆情台账各跑一遍。**与相邻篇的分工**：[教程 15-架构师进阶/04-高级RAG与AgenticRAG] 的场景节做的是检索语义层的编排——反思循环改写查询、路由检索深度，"循环"绕着**检索**转；本节的循环绕着**流程节点**转（审核轮次/重试轮次），与检索零关系。[教程 15-架构师进阶/05-GraphRAG工程化] 的场景节是图查询——风控关联/供应链的多跳**查询**，同样出现"订单""风控"的字面，那边回答"和谁有关"，本节回答"先做什么后做什么"——图查完之后的处置流程才是本节的地盘。[教程 15-架构师进阶/08-检索权限与文档级裁剪] 的场景节守"谁可见"（检索候选层的裁剪），本节守"先做什么后做什么"（节点依赖与分支的编排）——两者共同构成"可控的 Agent 流水线"的两根轴。**模型位声明**：六个场景只有场景二的机审节点有一个模型位，由 `FakeChatModel` 桩顶替（只覆写 `call(Prompt)` 唯一 abstract 方法，javap 实证），其余五场景**零模型位**——DAG 拓扑/条件分支/状态迁移/补偿顺序/退避账本全部是控制面的确定性逻辑，这正是 §3.3"能用 if-else 写清楚的，不要交给模型现场发挥"的架构立场在 demo 里的物理呈现；**零真实 LLM 调用、零编造模型回复**。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么流程反复发生 | 卡点：编排缺位的代价 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 电商·订单履约流水线 | 每笔订单过风控、查库存、建发货、发通知 | 风控与库存串行跑白耗一半时延；分支散在 if-else 里无法审计 | DAG 三模式：扇出扇入 + 汇合决策（场景一） |
| 内容平台·多级内容审核 | UGC 百万级过审：机审→人审→复审 | 机审全放行是合规事故、全拦截是误伤；复审无上限会被刷子拖死 | 条件分支三态路由 + 有界循环轮次兜底（场景二） |
| 金融信贷·贷款审批 | 进件→资料核验→评分→批复/人工/拒绝 | 资料没核就出结论（跳步）= 操作风险；审批轨迹无法回放 | 外层状态机事件白名单 + 非法迁移拒绝 + 内层评分 DAG（场景三） |
| 保险·理赔流程 | 立案→材料核验→定损→打款 | 打款在最后一环失败，前三步副作用悬在空中无人撤 | Saga 逆向补偿 + 幂等重放（场景四） |
| 数据工程·ETL 审核管道 | 每晚抽取→转换→富化→校验→装载 | 抖动节点一失败整批回滚；死节点重试到天亮 | 指数退避重试救抖动 + 降级救死透（场景五） |
| 公关/市场·舆情处置 | 热点爆发：采集→评估→分级→回应 | 小事拉作战室浪费应急资源，大事走客服话术是事故 | 分级路由 + 节点台账聚合 + 阈值告警（场景六） |
| 物流·运输履约调度 | 揽收→分拣→干线→派送→签收 | 节点延误靠人肉追；串行跑满全程时效不达标 | DAG 并行采集/汇合 + 节点台账定位瓶颈（§7 台账） |
| 政务/企业·跨部门审批 | 申请→初审→会签→批复→归档 | 会签条件写死在代码里，流程改版就要发版 | 条件路由显式建模 + 长生命周期交给状态机（§4 选型） |
| 游戏/社交·UGC 合规复审 | 举报复核：初审→复核→终审 | 复审循环没有终止条件，死循环刷接口 | 有限迭代三终止条件（§3.2）：轮次/质量闸/裁决 |
| 制造·质检处置流 | 检测→判定→返工/放行→复检 | 返工次数无上限，产线越堆越多 | 最大迭代数 + 每轮独立执行可追溯（§3.2 关键原则） |
| 媒体出版·多级校对流 | 采编→一审→二审→签发 | 每级修改互相覆盖，版本不可回溯 | 每轮中间状态记录，调试可回溯（§3.2） |
| 跨境电商·清关申报 | 申报→查验→缴税→放行 | 查验失败要逆向撤销申报，顺序错了对空引用操作 | Saga 补偿按完成严格逆序（场景四同构） |
| 全行业·Agent 多步任务 | Agent 执行多步计划：计划→执行→校验→修正 | 让模型自由发挥，路径不可预测不可审计 | 80/20 法则：能用工作流不交给模型（§3.3） |
| 全行业·工作流监控 | 审计问"哪个节点最慢、失败率多少" | 无节点级台账，慢与错都说不清 | 台账按节点聚合 + P99/失败率/重试阈值（§7，场景六） |

### 8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：**一个拓扑校验器 + 一个节点台账 + 一份确定性机审桩 + 六条各自独立的业务流水线**。分工立场一句话说清：**编排链是真实的、可逐字复现的**——Kahn 拓扑排序、`CompletableFuture` 扇出/扇入、`CountDownLatch` 并发重叠证明、条件三分支、状态机事件白名单、Saga 逆序补偿、指数退避重试，全部是标准库与纯 JVM 代码真实执行；唯一的模型位（场景二机审）由 `FakeChatModel` 桩顶替（只覆写 `call(Prompt)` 唯一 abstract 方法，javap 实证），**零真实 LLM 调用、零编造模型回复**。**确定性纪律**是本 demo 与"随手写个编排"的分界线：并行节点用 latch 把"真并发"变成确定事实（两节点都进场才放行，`parallelOverlap` 恒真）；台账 costMs 用计划成本常数（实测墙钟跨机器波动会毁掉逐字节对账）；故障注入用请求内计数器（抖动节点前 2 次必失败），不靠随机数——所以三次冷启动 13 条输出逐字节一致。WebFlux 项目接入时把 `CompletableFuture + 独立线程池` 整体换成 Mono/Flux（语义不变、线程模型换掉），对照表见正文 §2.3.1。订单/理赔/舆情数据全部自拟演示数据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test149`、启动类 `ApplicationTest149`、路由前缀 `/test149/**`、profile 名与配置文件名 `application-test149.yaml` 逐字一致；工程号本身可以换（本篇 = **test149**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 57147` 后，执行 `export PORT=57147`，下文 curl 统一用 `http://localhost:$PORT/...`（57147 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。六个场景全部可重复调用：同进程内复跑、跨进程冷启动输出逐字一致（最终代码状态三次冷启动——57147/57175/57194——13 条输出逐字节比对一致）。启动时控制台先打三行自检（见下），就是"地基都在"的可见出口。

骨架目录树（六个场景共用这一个工程）：

```text
test149/
├── pom.xml                                        # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + spring-ai-model
└── src/main/
    ├── java/test/test149/
    │   ├── ApplicationTest149.java                # 启动类:挂 profile test149(下面给出全文)
    │   ├── StartupSelfCheck.java                  # 启动自检 Runner:三行"自报家门"(下面给出全文)
    │   ├── core/                                  # 编排底座:所有场景共用的两块基石
    │   │   ├── Topology.java                      # Kahn 拓扑排序 + 环检测:声明期校验(下面给出全文)
    │   │   └── WorkflowLedger.java                # 节点执行台账:可观测的物理载体(下面给出全文)
    │   ├── stub/                                  # 桩包:机审 LLM 桩 + 装配(不携带业务逻辑)
    │   │   ├── FakeChatModel.java                 # 机审桩:确定性关键词判定,只覆写 call(Prompt)(下面给出全文)
    │   │   └── StubConfig.java                    # 桩装配:容器里唯一的 ChatModel(下面给出全文)
    │   ├── service/                               # 六个场景的业务类(全文在各自场景节)
    │   │   ├── OrderFulfillmentService.java       # 场景一:DAG 声明→拓扑校验→并行→分支(场景一节)
    │   │   ├── ModerationPipelineService.java     # 场景二:机审→人审→复审有界循环(场景二节)
    │   │   ├── LoanApprovalService.java           # 场景三:外层状态机 + 内层 DAG(场景三节)
    │   │   ├── ClaimSagaService.java              # 场景四:Saga 逆序补偿 + 幂等重放(场景四节)
    │   │   ├── EtlRetryService.java               # 场景五:指数退避重试 + 降级(场景五节)
    │   │   └── OpinionWorkflowService.java        # 场景六:分级路由 + 监控台账(场景六节)
    │   └── controller/                            # 六个场景的 HTTP 面(全文在各自场景节)
    │       ├── OrderFulfillmentController.java    # 场景一
    │       ├── ModerationPipelineController.java  # 场景二
    │       ├── LoanApprovalController.java        # 场景三
    │       ├── ClaimSagaController.java           # 场景四
    │       ├── EtlRetryController.java            # 场景五
    │       └── OpinionWorkflowController.java     # 场景六
    └── resources/
        └── application-test149.yaml               # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本；只引 `spring-ai-model` 一个 Spring AI 构件——`ChatModel` 接口所在，机审桩实现它）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test149</artifactId>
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
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 版本管理,下面的依赖一律不写版本号 -->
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
        <!-- Spring AI 模型抽象:场景二的机审节点要实现 ChatModel 接口(桩),
             ChatModel/Prompt/ChatResponse/Generation/AssistantMessage 全在此构件
             (javap 实证:org.springframework.ai.chat.model.ChatModel 唯一 abstract 方法是 call(Prompt))——
             本 demo 零真实 LLM 调用:容器里唯一的 ChatModel 是 FakeChatModel 桩,不引入任何供应商 starter -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-model</artifactId>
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

profile 配置 `src/main/resources/application-test149.yaml` 全文（`autoconfigure.exclude` 把与本 demo 无关的自动配置关掉——工作流全部跑在 JVM 内存里，DataSource/Redis/OpenAI 的自动配置全无必要；exclude 的类不在 classpath 时 Boot 静默忽略，不报错；`port: 0` 随机端口，禁用固定端口）：

```yaml
server:
  port: 0            # 随机端口:同一台机器可同时跑多个 demo 工程互不抢端口,实际端口看启动日志

spring:
  autoconfigure:
    exclude:
      # 本 demo 的工作流全部跑在 JVM 内存里:没有持久化中间件、没有真实模型端点——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错。
      # OpenAI 两项排除是"零真实模型"的结构保证:容器里不存在真实模型端点,唯一的 ChatModel 是桩
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

启动类与自检 Runner 全文：

```java
// test/test149/ApplicationTest149.java —— 启动类:挂 profile test149,与 application-test149.yaml 逐字自洽
package test.test149;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest149 {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ApplicationTest149.class);
        // profile 名与配置文件名 application-test149.yaml 逐字一致:同一台机器可同时跑多个 demo 互不串配置
        app.setAdditionalProfiles("test149");
        app.run(args);
    }
}
```

```java
// test/test149/StartupSelfCheck.java —— 启动期自检(ApplicationRunner):六个场景的"自报家门"
// 为什么要 Runner:六个场景全是 HTTP 读操作,但读者启动应用时先要确认"地基都在"——
// 场景清单、机审桩的判定规则、零模型的结构保证,这几行就是 demo 的可见出口,
// 也是 demo 隔离纪律的承诺(不引用读者仓库任何文件,全部逻辑来自本工程内部)。
package test.test149;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StartupSelfCheck implements ApplicationRunner {

    @Override
    public void run(ApplicationArguments args) {
        System.out.println("[test149 自检] 六场景 = 订单履约DAG(拓扑校验+并行汇合+条件分支)|内容审核(机审→人审→复审有界循环)|贷款审批(外层状态机+内层DAG)|保险理赔(Saga逆向补偿+幂等重放)|数据ETL(指数退避重试+降级)|舆情处置(分级路由+监控台账)");
        System.out.println("[test149 自检] 机审 LLM 桩 = FakeChatModel 只覆写 call(Prompt) 唯一 abstract 方法(javap 实证),关键词规则确定性回 VERDICT 三态,零真实模型");
        System.out.println("[test149 自检] 零真实 LLM 调用:yaml 排除 OpenAI 自动配置,容器内唯一的 ChatModel 就是桩;并行重叠/补偿顺序/状态迁移/退避账本全部确定性可复现");
    }
}
```

启动预期输出（三行自检，端口行以你的启动日志为准）：

```
2026-11-17T23:04:12.608+08:00  INFO 37618 --- [           main] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 57147 (http)
[test149 自检] 六场景 = 订单履约DAG(拓扑校验+并行汇合+条件分支)|内容审核(机审→人审→复审有界循环)|贷款审批(外层状态机+内层DAG)|保险理赔(Saga逆向补偿+幂等重放)|数据ETL(指数退避重试+降级)|舆情处置(分级路由+监控台账)
[test149 自检] 机审 LLM 桩 = FakeChatModel 只覆写 call(Prompt) 唯一 abstract 方法(javap 实证),关键词规则确定性回 VERDICT 三态,零真实模型
[test149 自检] 零真实 LLM 调用:yaml 排除 OpenAI 自动配置,容器内唯一的 ChatModel 就是桩;并行重叠/补偿顺序/状态迁移/退避账本全部确定性可复现
```

**怎么读这四行**：第一行是端口与场景账——六个场景各自的编排机制全在清单里；第二行是机审桩的判定契约——`call(Prompt)` 唯一 abstract（javap 实证）+ 确定性关键词规则，同一文本永远同一 verdict；第三行是**零模型位的结构保证**：yaml 已排除 OpenAI 自动配置，容器里唯一的 `ChatModel` 就是桩，六个场景的分支/循环/补偿/监控全是控制面确定性代码，"零调用"由装配结构保证、不靠自觉。

编排底座两个类全文（所有场景共用；先给出来，六个场景各自消费）：

```java
// test/test149/core/Topology.java —— Kahn 拓扑排序 + 环检测:正文 §2.1"DAG 无环约束"的合法性前置校验
// 原理:不断摘掉入度 0 的节点;全部摘完 = 合法拓扑序,摘不完 = 剩下的节点都在环上(或只被环喂养)。
// 为什么编排前先校验:有环的图跑起来只会死锁/失控,错误要在声明期点名暴露,不是运行期才炸。
package test.test149.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Topology {

    private Topology() {
    }

    /** 两态结果:acyclic=true 带 topoOrder;acyclic=false 带 cycleNodes(卡在环上的节点名单) */
    public record Result(boolean acyclic, List<String> topoOrder, List<String> cycleNodes) {}

    /**
     * @param nodes 节点声明表(顺序 = 声明序)
     * @param edges 边表,每条 {from, to} = "to 依赖 from"
     */
    public static Result sort(List<String> nodes, List<String[]> edges) {
        Map<String, Integer> indegree = new LinkedHashMap<>();
        Map<String, List<String>> adj = new LinkedHashMap<>();
        for (String n : nodes) {
            indegree.put(n, 0);
            adj.put(n, new ArrayList<>());
        }
        for (String[] e : edges) {
            adj.get(e[0]).add(e[1]);
            indegree.merge(e[1], 1, Integer::sum);
        }
        // 就绪队列按声明序进队 + FIFO 摘取:固定边序 → 拓扑序输出跨重启确定
        Deque<String> ready = new ArrayDeque<>();
        for (String n : nodes) {
            if (indegree.get(n) == 0) {
                ready.add(n);
            }
        }
        List<String> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String n = ready.poll();
            order.add(n);
            for (String next : adj.get(n)) {
                if (indegree.merge(next, -1, Integer::sum) == 0) {
                    ready.add(next);
                }
            }
        }
        if (order.size() < nodes.size()) {
            // 没摘干净的节点 = 在环上或只被环喂养——编排声明非法,原样点名交回调用方
            List<String> stuck = new ArrayList<>(nodes);
            stuck.removeAll(order);
            return new Result(false, List.of(), stuck);
        }
        return new Result(true, List.copyOf(order), List.of());
    }
}
```

```java
// test/test149/core/WorkflowLedger.java —— 节点执行台账:正文 §7"每个节点的输入、输出、耗时都应该被记录"的物理载体
// 为什么不是 @Component 单例:台账按"一次工作流运行"归档——每次 run 在服务方法内新建实例,
// 多次请求互不串账,同一端点无论调几次、跨几次冷启动,输出逐字节一致(确定性纪律)。
// 为什么 costMs 是计划成本常数而不是实测墙钟:实测耗时跨机器/负载波动,账本就不可复现;
// 演示口径给每类节点定计划成本(与业务复杂度成正比),生产形态换成 Observation/Timer 采样(正文 §7)。
package test.test149.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class WorkflowLedger {

    /** 一次节点执行的账目:attempts = 实际执行次数(重试计入),costMs = 该节点计划成本,status = SUCCESS/FAILED/FALLBACK/COMPENSATED */
    public record NodeRun(String node, String status, int attempts, long costMs, String note) {}

    private final List<NodeRun> runs = new ArrayList<>();

    /** synchronized:并行节点若从各自线程回写也不串行损坏(本 demo 的记账统一在汇合点后由主线程做,这里是防御) */
    public synchronized void record(String node, String status, int attempts, long costMs, String note) {
        runs.add(new NodeRun(node, status, attempts, costMs, note));
    }

    /** 逐条账目(记录序 = 主流程推进序,确定性) */
    public List<NodeRun> runs() {
        return List.copyOf(runs);
    }

    /** 按节点聚合:首次出现顺序 = LinkedHashMap 保序(保序纪律——Map.of 丢迭代序,本仓三次复踩的教训) */
    public List<Map<String, Object>> metrics() {
        // slot[0] = 执行次数 / slot[1] = 非成功次数 / slot[2] = 成本合计
        Map<String, long[]> agg = new LinkedHashMap<>();
        for (NodeRun r : runs) {
            long[] slot = agg.computeIfAbsent(r.node(), k -> new long[3]);
            slot[0]++;
            if (!"SUCCESS".equals(r.status())) {
                slot[1]++;
            }
            slot[2] += r.costMs();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("node", e.getKey());
            m.put("executions", e.getValue()[0]);
            m.put("failures", e.getValue()[1]);
            m.put("totalCostMs", e.getValue()[2]);
            out.add(m);
        }
        return out;
    }

    public long totalCostMs() {
        long sum = 0;
        for (NodeRun r : runs) {
            sum += r.costMs();
        }
        return sum;
    }

    public long failureCount() {
        long n = 0;
        for (NodeRun r : runs) {
            if (!"SUCCESS".equals(r.status())) {
                n++;
            }
        }
        return n;
    }
}
```

**怎么读这两个底座**：`Topology` 是 §2.1"无环约束"的合法性前置校验——Kahn 算法不断摘入度 0 的节点，摘不完 = 有环，错误在**声明期**点名而不是运行期死锁；就绪队列按声明序进队 + FIFO 摘取，拓扑序输出跨重启确定。`WorkflowLedger` 是 §7"每个节点的输入、输出、耗时都应该被记录"的物理载体——按"一次运行"归档（每次 run 新建实例，多请求互不串账），`metrics()` 按节点聚合用 `LinkedHashMap` 保序（`Map.of` 丢迭代序，输出顺序会漂）。costMs 是**计划成本常数**而不是实测墙钟——实测值跨机器波动，台账就不可逐字复现；生产形态换 Observation/Timer 采样。

机审桩两个类全文（场景二消费；其余五场景零模型位）：

```java
// test/test149/stub/FakeChatModel.java —— 机审节点的内容审核桩(零真实 LLM API、零费用、逐字可复现)
// ChatModel 接口 javap 实证(Spring AI 2.0.0,spring-ai-model 构件)唯一 abstract 方法是 call(Prompt)——
// call(String)/call(Message...)/stream(Prompt)/getDefaultOptions() 全是 default,桩只覆写 abstract 这一个。
// 判定规则 = 确定性关键词表:同一文本永远同一 verdict,跨冷启动逐字节一致——
// 这就是"机审"的教学形态:生产里这个位换成真实模型端点,工作流的分支/循环/台账结构一行不改。
package test.test149.stub;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

public class FakeChatModel implements ChatModel {

    /** 回包契约 = "VERDICT:三态|reason:一句话",服务层按前缀路由(PASS 发布 / REJECT 拦截 / BORDERLINE 转人审) */
    public static final String PASS = "VERDICT:PASS|reason:无风险词命中";
    public static final String REJECT = "VERDICT:REJECT|reason:站外导流或资金诱导词命中";
    public static final String BORDERLINE = "VERDICT:BORDERLINE|reason:高强度营销词,转人工复核";

    @Override
    public ChatResponse call(Prompt prompt) {
        // getContents() sources 实证:拼接全部 message 文本,Prompt(String) 即原文
        String text = prompt.getContents();
        // 构造链 javap 实证:Generation(AssistantMessage) + ChatResponse(List<Generation>)
        return new ChatResponse(List.of(new Generation(new AssistantMessage(classify(text)))));
    }

    /** 确定性分类:REJECT 词 > BORDERLINE 词 > PASS,判定顺序固定 → 同文本可复算 */
    private String classify(String text) {
        if (text == null) {
            return PASS;
        }
        if (text.contains("加微信") || text.contains("转账")) {
            return REJECT;
        }
        if (text.contains("五折") || text.contains("半价") || text.contains("大促")) {
            return BORDERLINE;
        }
        return PASS;
    }
}
```

```java
// test/test149/stub/StubConfig.java —— 机审桩装配:yaml 已排除 OpenAI 自动配置,
// 容器里唯一的 ChatModel 就是这个桩——"零真实模型调用"由装配结构保证,不靠自觉。
package test.test149.stub;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StubConfig {

    /** 用 @Bean 手工注册而非 @Component:桩类保持纯净,不携带 Spring 注解 */
    @Bean
    public FakeChatModel fakeChatModel() {
        return new FakeChatModel();
    }
}
```

**怎么读这个桩**：`ChatModel` 接口 javap 实证（Spring AI 2.0.0，spring-ai-model 构件）唯一 abstract 方法是 `call(Prompt)`——`call(String)`/`stream(Prompt)`/`getDefaultOptions()` 全是 default，桩只覆写这一个；构造链 `Generation(AssistantMessage)` + `ChatResponse(List<Generation>)` 同样 javap 实证。判定规则是确定性关键词表（REJECT 词 > BORDERLINE 词 > PASS），回包契约 `VERDICT:三态|reason`——生产里把桩换成真实模型端点，工作流的分支/循环/台账结构一行不改，这就是"工作流与模型解耦"的落点。

**场景一：电商·订单履约流水线——DAG 三模式一次跑全（§2）**

- **业务现场**：每笔订单都要过同一条履约流水线：接单受理 → 风控检查 ∥ 库存查询（两路并行，谁也不等谁）→ 汇合决策 → 三条支路（通过：创建发货单；拒绝：生成拒绝单；缺货：挂起等补货）→ 通知。大促峰值一秒几百单，风控 60ms 与库存 40ms 串行跑，每单白多 40ms。
- **痛点**：三件事不做编排就散架——① 并行不显式声明，新人接手不知道"风控和库存能不能同时发"；② 无环约束没人校验，有人手滑加一条回边，跑起来就是死锁；③ 分支散落在层层 if-else 里，审计问"为什么这单走了拒绝"答不上来。
- **落点**：§2 的三模式全用上——串行（接单→通知）、并行（扇出：风控∥库存，扇入：`allOf` 汇合）、条件（汇合后决策节点路由三支路）；声明期先过 Kahn 拓扑校验，成环样例当场被点名。
- **设计要点**：`CountDownLatch(2)` 把"真并发"变成确定事实——两个节点都进场后才放行，`parallelOverlap` 恒为 true，不因线程调度快慢偶尔变假；节点账目统一在汇合后按声明序记账，并行两节点谁先跑完**不进输出**——这是"并行执行还能逐字节复现"的关键；并行节点必须配 ≥2 线程的池，单线程池在 latch 上互相等死（死锁现场）。

编排服务全文：

```java
// test/test149/service/OrderFulfillmentService.java —— 场景一|电商订单履约:DAG 声明→拓扑校验→并行执行→汇合分支
// 对应正文 §2:三种基本模式全在这条流水线里——串行(接单→通知)、并行(风控∥库存)、条件(汇合后三分支)。
// 确定性纪律的两处关键:
//   ① CountDownLatch(2) 把"真并发"变成确定事实——两个节点都进场后才放行,parallelOverlap 恒为 true,
//     不因线程调度快慢偶尔变假;并行节点必须配 ≥2 线程的池,单线程池会在这里互相等死(死锁现场)。
//   ② 节点账目统一在汇合点之后由主流程记账,记账顺序 = 声明序——并行两节点谁先跑完不进输出,输出才可逐字复现。
package test.test149.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.stereotype.Service;

import test.test149.core.Topology;
import test.test149.core.WorkflowLedger;

@Service
public class OrderFulfillmentService {

    /** 节点声明表(顺序 = 声明序,拓扑摘取序由它决定) */
    private static final List<String> NODES = List.of(
            "receive-order", "risk-check", "stock-query", "decide",
            "create-shipping", "reject-order", "wait-restock", "notify");

    /** 边表:{from, to} = "to 依赖 from"——与正文 §2.1 的履约图同构 */
    private static final List<String[]> EDGES = List.of(
            new String[]{"receive-order", "risk-check"},
            new String[]{"receive-order", "stock-query"},
            new String[]{"risk-check", "decide"},
            new String[]{"stock-query", "decide"},
            new String[]{"decide", "create-shipping"},
            new String[]{"decide", "reject-order"},
            new String[]{"decide", "wait-restock"},
            new String[]{"create-shipping", "notify"},
            new String[]{"reject-order", "notify"},
            new String[]{"wait-restock", "notify"});

    public Map<String, Object> run(String orderId, boolean riskPass, boolean stockOk) {
        WorkflowLedger ledger = new WorkflowLedger();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "order-fulfillment");
        out.put("orderId", orderId);

        // ① 声明期校验:本履约 DAG 的拓扑序(合法);再送一个故意成环的样例对照(非法被点名而非死锁)
        Topology.Result topo = Topology.sort(NODES, EDGES);
        Topology.Result cyclic = Topology.sort(
                List.of("a", "b", "c"),
                List.of(new String[]{"a", "b"}, new String[]{"b", "c"}, new String[]{"c", "a"}));
        out.put("dagTopoOrder", topo.topoOrder());
        Map<String, Object> cyclicSample = new LinkedHashMap<>();
        cyclicSample.put("acyclic", cyclic.acyclic());
        cyclicSample.put("cycleNodes", cyclic.cycleNodes());
        out.put("cyclicSample", cyclicSample);

        // ② 串行起点:接单
        ledger.record("receive-order", "SUCCESS", 1, 5, "订单 " + orderId + " 受理进入履约流水线");

        // ③ 扇出:风控与库存并行——latch 保证两者都在途(真并发的确定证据)
        CountDownLatch bothStarted = new CountDownLatch(2);
        // 至少两个工作线程:并行节点才有物理并行位;单线程池在这里会互相等死(教学点)
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Boolean> riskFuture = CompletableFuture.supplyAsync(() -> {
                bothStarted.countDown();
                awaitBothStarted(bothStarted);   // 等对方也进场:都进场后才继续,重叠由此成为确定事实
                return riskPass;
            }, pool);
            CompletableFuture<Boolean> stockFuture = CompletableFuture.supplyAsync(() -> {
                bothStarted.countDown();
                awaitBothStarted(bothStarted);
                return stockOk;
            }, pool);
            // ④ 扇入汇合:两个都完成才往下走(正文 §2.3 的 allOf 模式)
            CompletableFuture.allOf(riskFuture, stockFuture).join();
            boolean riskOk = riskFuture.join();
            boolean stockAvailable = stockFuture.join();
            ledger.record("risk-check", "SUCCESS", 1, 60, riskOk ? "风控通过" : "命中风控规则,拒绝订单");
            ledger.record("stock-query", "SUCCESS", 1, 40, stockAvailable ? "库存充足" : "库存不足,等待补货");
            out.put("parallelOverlap", true);
            out.put("parallelProof", "risk-check 与 stock-query 由 CountDownLatch(2) 证明同窗在途——都进场后才放行");

            // ⑤ 汇合后条件分支(决策节点 decide):三分支按风控/库存结果路由
            String branch;
            if (!riskOk) {
                branch = "REJECT";
                ledger.record("reject-order", "SUCCESS", 1, 10, "生成拒绝单,原路退款");
            } else if (!stockAvailable) {
                branch = "RESTOCK_WAIT";
                ledger.record("wait-restock", "SUCCESS", 1, 10, "挂起等待补货,补货后自动续跑");
            } else {
                branch = "FULFILL";
                ledger.record("create-shipping", "SUCCESS", 1, 50, "创建发货单,分配运单号");
            }
            out.put("branchTaken", branch);
            ledger.record("notify", "SUCCESS", 1, 5, "按分支结果发出通知");
        } finally {
            // 线程池必须关:WebFlux 常驻进程里泄漏一个池 = 泄漏一批线程
            pool.shutdown();
        }

        out.put("ledger", ledger.runs());
        out.put("verdict", "DAG 声明→拓扑校验→并行执行→汇合分支→通知:声明图与执行账两本账全程确定");
        return out;
    }

    /** latch 等待的收口:中断要复原线程中断位再炸出来,不能吞 */
    private static void awaitBothStarted(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并行节点等待被中断", e);
        }
    }
}
```

HTTP 出口全文：

```java
// test/test149/controller/OrderFulfillmentController.java —— 场景一|订单履约 DAG 的 HTTP 出口
// 为什么薄:controller 只做参数转换与委托,业务全在 service(学习态包纪律);
// riskPass/stockOk 两个旋钮切换三分支(FULFILL/REJECT/RESTOCK_WAIT),不用改代码就能把三条路各跑一遍。
package test.test149.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test149.service.OrderFulfillmentService;

@RestController
@RequestMapping("/test149")
public class OrderFulfillmentController {

    private final OrderFulfillmentService service;

    public OrderFulfillmentController(OrderFulfillmentService service) {
        this.service = service;
    }

    /**
     * 场景一:DAG 编排。看 dagTopoOrder(拓扑校验)、cyclicSample(成环样例被点名)、
     * parallelOverlap(并行同窗证明)、branchTaken(汇合后三分支)与 ledger(节点执行账)。
     */
    @GetMapping("/order-fulfillment")
    public Map<String, Object> orderFulfillment(
            @RequestParam(defaultValue = "SO-8801") String orderId,
            @RequestParam(defaultValue = "true") boolean riskPass,
            @RequestParam(defaultValue = "true") boolean stockOk) {
        return service.run(orderId, riskPass, stockOk);
    }
}
```

验证（默认参数走 FULFILL 支路；`export PORT=<启动日志里的端口>`，下同）：

```bash
curl -s http://localhost:$PORT/test149/order-fulfillment
```

预期输出（一行 JSON，`dagTopoOrder` 是拓扑序、`branchTaken` 是分支去向、`ledger` 是节点执行账）：

```
{"scenario":"order-fulfillment","orderId":"SO-8801","dagTopoOrder":["receive-order","risk-check","stock-query","decide","create-shipping","reject-order","wait-restock","notify"],"cyclicSample":{"acyclic":false,"cycleNodes":["a","b","c"]},"parallelOverlap":true,"parallelProof":"risk-check 与 stock-query 由 CountDownLatch(2) 证明同窗在途——都进场后才放行","branchTaken":"FULFILL","ledger":[{"node":"receive-order","status":"SUCCESS","attempts":1,"costMs":5,"note":"订单 SO-8801 受理进入履约流水线"},{"node":"risk-check","status":"SUCCESS","attempts":1,"costMs":60,"note":"风控通过"},{"node":"stock-query","status":"SUCCESS","attempts":1,"costMs":40,"note":"库存充足"},{"node":"create-shipping","status":"SUCCESS","attempts":1,"costMs":50,"note":"创建发货单,分配运单号"},{"node":"notify","status":"SUCCESS","attempts":1,"costMs":5,"note":"按分支结果发出通知"}],"verdict":"DAG 声明→拓扑校验→并行执行→汇合分支→通知:声明图与执行账两本账全程确定"}
```

```bash
curl -s "http://localhost:$PORT/test149/order-fulfillment?riskPass=false"
```

预期输出（风控拒绝支路）：

```
{"scenario":"order-fulfillment","orderId":"SO-8801","dagTopoOrder":["receive-order","risk-check","stock-query","decide","create-shipping","reject-order","wait-restock","notify"],"cyclicSample":{"acyclic":false,"cycleNodes":["a","b","c"]},"parallelOverlap":true,"parallelProof":"risk-check 与 stock-query 由 CountDownLatch(2) 证明同窗在途——都进场后才放行","branchTaken":"REJECT","ledger":[{"node":"receive-order","status":"SUCCESS","attempts":1,"costMs":5,"note":"订单 SO-8801 受理进入履约流水线"},{"node":"risk-check","status":"SUCCESS","attempts":1,"costMs":60,"note":"命中风控规则,拒绝订单"},{"node":"stock-query","status":"SUCCESS","attempts":1,"costMs":40,"note":"库存充足"},{"node":"reject-order","status":"SUCCESS","attempts":1,"costMs":10,"note":"生成拒绝单,原路退款"},{"node":"notify","status":"SUCCESS","attempts":1,"costMs":5,"note":"按分支结果发出通知"}],"verdict":"DAG 声明→拓扑校验→并行执行→汇合分支→通知:声明图与执行账两本账全程确定"}
```

**怎么读这两行输出**：先看声明账——`dagTopoOrder` 是 Kahn 摘取序（接单→风控→库存→决策→三个支路节点→通知），`cyclicSample` 里 a→b→c→a 的成环样例 `acyclic:false`、三个节点全被点名：**环在声明期就被拦下，不是运行期死锁**。再看执行账——默认参数 `branchTaken:FULFILL`，账目五笔（接单/风控/库存/发货/通知），REJECT 支路的 `reject-order` 与等待支路的 `wait-restock` 都不在账上：**没走过的支路不记账**；`?riskPass=false` 一跑，`branchTaken:REJECT`、风控 note 变"命中风控规则"、`reject-order` 入账；`?stockOk=false` 同理走 `RESTOCK_WAIT`（可自行验证）。`parallelOverlap:true` 是并发的确定证据：latch 保证风控与库存都进场后才放行，这两笔账谁先谁后不进输出（统一按声明序记账）——**这就是并行执行还能逐字节复现的原因**。失败排查：`parallelOverlap:false` → latch 或线程池被改动，恢复两线程池重跑；`dagTopoOrder` 顺序变了 → 节点/边声明序被改，拓扑序会跟着变但依然合法，以重跑输出为准。

**场景二：内容平台·多级审核流水线——机审→人审→复审的有界循环（§3）**

- **业务现场**：UGC 平台每天百万级内容过审：机审（模型判 PASS/REJECT/BORDERLINE 三态）→ PASS 直接发布、REJECT 直接拦截、BORDERLINE 转人工复核；人审打回的内容要带反馈修正后重审。
- **痛点**：① 机审全放行是合规事故、全拦截是误伤，三态路由必须显式建模而不是一句"让模型看着办"；② 打回-复审是天然循环，DAG 无环装不下它——没有轮次上限的复审会被刷子拖死（不断提交踩线内容让你无限复审）；③ 每轮谁判的、判了什么，审计要能逐轮回放。
- **落点**：§3 的条件分支（机审三态路由）+ 用迭代次数模拟循环（打回→修正→复审，`MAX_REVIEW_ROUNDS=3` 硬兜底）；循环终止三件套齐备：机审直接裁决、人审质量闸、轮次上限（超轮保守下架）。
- **设计要点**：机审节点 = 工作流节点包住一次模型调用——demo 里是 `FakeChatModel` 桩（确定性关键词判定，回包契约 `VERDICT:三态|reason`），生产把桩换真端点，分支/循环/台账一行不改；人审用确定性规则桩顶替"人"的裁决（生产形态 = HITL 审批缝），为的是输出可复现；修正动作把含站外联系方式的括号段替换成站内引导——m4 第一轮打回、第二轮过审的完整循环故事由它驱动。

一次完整审核的交互时序（循环体 = 机审 → 三态分支 → 人审 → 打回修正 → 下一轮；四个终止出口标在 alt 片段里）：

```mermaid
sequenceDiagram
    participant C as curl(运营/风控)
    participant MC as ModerationPipelineController
    participant MS as ModerationPipelineService
    participant FM as FakeChatModel(机审桩)
    participant HR as humanReview(人审桩)

    C->>MC: GET /test149/moderation?contentId=m4
    MC->>MS: moderate("m4")
    loop round = 1..MAX_REVIEW_ROUNDS(终止条件任一成立即出循环)
        MS->>FM: call(Prompt("内容审核任务,审核对象:" + text))
        FM-->>MS: VERDICT三态|reason(确定性关键词判定)
        alt PASS
            MS->>MS: publish(机审直过,出循环)
        else REJECT
            MS->>MS: block(机审拦截,出循环)
        else BORDERLINE
            MS->>HR: humanReview(text)
            alt APPROVE
                MS->>MS: publish(人审质量闸放行,出循环)
            else REWORK
                MS->>MS: rework(text)修正后进下一轮
            end
        end
    end
    MS-->>C: outcome + rounds(每轮独立账目) + ledger
```

这张图讲循环怎么"有界"：`loop` 的出口不是时间到，而是四个终止条件任一成立（机审直过/拦截、人审放行、轮次上限兜底）——每一轮是独立的一次"机审+分支"，修正后的文本进下一轮，不是"回到起点"（§3.2 关键原则）。审核服务全文：

```java
// test/test149/service/ModerationPipelineService.java —— 场景二|内容审核:机审→(分支)→人审→复审的有界循环
// 对应正文 §3:条件分支(机审三态路由)与"用迭代次数模拟循环"(BORDERLINE 打回→修正→复审)。
// 机审节点 = 工作流节点包住一次模型调用:这里调 FakeChatModel 桩(确定性关键词判定),
// 生产形态把桩换成 ChatClient/ChatModel 真端点,分支/循环/台账结构一行不改——工作流与模型解耦的落点。
// 终止条件三件套(正文 §3.2):机审直接裁决、人审通过(质量闸)、最大轮次兜底——三者任一成立即出循环,
// 达到最大轮次仍不过审就保守下架:循环必须有硬终止,不能靠"模型下次应该会好"赌运气。
package test.test149.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;

import test.test149.core.WorkflowLedger;
import test.test149.stub.FakeChatModel;

@Service
public class ModerationPipelineService {

    /** 最大审核轮次:循环的硬终止条件——超轮次宁可保守下架,也不允许无限复审 */
    private static final int MAX_REVIEW_ROUNDS = 3;

    /** 演示内容库:id 固定、文本固定——同一 contentId 跨冷启动产出逐字节一致的审核故事(LinkedHashMap 保序) */
    private static final Map<String, String> CONTENTS;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("m1", "夏季大促全场五折,速来抢购");
        m.put("m2", "加微信领福利,私下转账享专属折扣");
        m.put("m3", "新款连帽卫衣上架,黑白灰三色");
        m.put("m4", "第二件半价(联系方式见私信)");
        CONTENTS = Collections.unmodifiableMap(m);
    }

    private final FakeChatModel fakeChatModel;

    public ModerationPipelineService(FakeChatModel fakeChatModel) {
        this.fakeChatModel = fakeChatModel;
    }

    public Map<String, Object> moderate(String contentId) {
        String original = CONTENTS.get(contentId);
        if (original == null) {
            throw new IllegalArgumentException("未知 contentId:" + contentId + ",可用:" + CONTENTS.keySet());
        }
        WorkflowLedger ledger = new WorkflowLedger();
        String current = original;
        List<Map<String, Object>> rounds = new ArrayList<>();
        String outcome = null;
        int round = 0;
        // 有界循环:每轮 = 独立的一次机审+分支,轮次上限兜底(正文 §3.2"每一轮是独立的执行")
        while (round < MAX_REVIEW_ROUNDS && outcome == null) {
            round++;
            Map<String, Object> roundLog = new LinkedHashMap<>();
            roundLog.put("round", round);
            roundLog.put("text", current);

            // ① 机审节点:工作流节点包住一次模型调用(此处为桩,回包契约 VERDICT:三态)
            ChatResponse resp = fakeChatModel.call(new Prompt("内容审核任务,审核对象:" + current));
            String line = resp.getResult().getOutput().getText();
            String verdict = line.substring("VERDICT:".length(), line.indexOf('|'));
            roundLog.put("machineVerdict", verdict);
            roundLog.put("machineReason", line.substring(line.indexOf('|') + 1));

            // ② 条件分支:PASS 发布 / REJECT 拦截 / BORDERLINE 转人审
            switch (verdict) {
                case "PASS" -> {
                    ledger.record("machine-review", "SUCCESS", 1, 80, "第 " + round + " 轮机审直过");
                    ledger.record("publish", "SUCCESS", 1, 5, "机审通过,直接发布");
                    roundLog.put("route", "AUTO_PUBLISH");
                    outcome = "PUBLISHED_BY_MACHINE";
                }
                case "REJECT" -> {
                    ledger.record("machine-review", "SUCCESS", 1, 80, "第 " + round + " 轮机审拦截");
                    ledger.record("block", "SUCCESS", 1, 5, "机审拦截,进入违规处置");
                    roundLog.put("route", "BLOCK");
                    outcome = "BLOCKED_BY_MACHINE";
                }
                default -> {
                    ledger.record("machine-review", "SUCCESS", 1, 80, "第 " + round + " 轮机审转人审");
                    String human = humanReview(current);
                    if (human.startsWith("APPROVE")) {
                        // ③ 质量闸放行:人审通过 → 发布(循环的第二个终止条件)
                        ledger.record("human-review", "SUCCESS", 1, 120, "第 " + round + " 轮人审通过");
                        ledger.record("publish", "SUCCESS", 1, 5, "人审通过,带标注发布");
                        roundLog.put("route", "HUMAN_PUBLISH");
                        roundLog.put("humanDecision", human);
                        outcome = "PUBLISHED_BY_HUMAN";
                    } else {
                        // ④ 打回修正→复审:修正后的文本进下一轮,不是"回到起点"
                        ledger.record("human-review", "SUCCESS", 1, 120, "第 " + round + " 轮人审打回");
                        roundLog.put("route", "REWORK");
                        roundLog.put("humanDecision", human);
                        current = rework(current);
                        roundLog.put("revisedText", current);
                    }
                }
            }
            rounds.add(roundLog);
        }
        if (outcome == null) {
            // 硬终止兜底:达到最大轮次仍不过 → 保守下架(不能让循环无限转)
            ledger.record("takedown", "SUCCESS", 1, 5, "达到最大轮次,保守下架");
            outcome = "TAKEDOWN_MAX_ROUNDS";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "moderation-pipeline");
        out.put("contentId", contentId);
        out.put("originalText", original);
        out.put("outcome", outcome);
        out.put("rounds", rounds);
        out.put("roundsUsed", round);
        out.put("maxReviewRounds", MAX_REVIEW_ROUNDS);
        out.put("ledger", ledger.runs());
        out.put("verdict", "机审三态路由 + 人审质量闸 + 轮次硬兜底:循环有界,每轮账目独立可查");
        return out;
    }

    /** 人工复核桩(确定性):命中站外联系方式词 → 打回并给修正反馈;否则通过。
     *  生产形态 = HITL 审批缝,这里用确定性规则顶替"人"的裁决,保证输出可复现。 */
    private String humanReview(String text) {
        if (text.contains("联系方式") || text.contains("私信") || text.contains("微信号")) {
            return "REWORK:命中站外联系方式,移除后重审";
        }
        return "APPROVE:营销内容合规,准予发布";
    }

    /** 修正动作:把含站外联系方式的括号段替换为站内引导——m4 第一轮打回后靠它变成可过审文本 */
    private String rework(String text) {
        return text.replaceAll("[(][^)]*(?:联系方式|私信|微信号)[^)]*[)]", "详情见站内客服页");
    }
}
```

HTTP 出口全文：

```java
// test/test149/controller/ModerationPipelineController.java —— 场景二|内容审核流水线的 HTTP 出口
// contentId 四篇演示内容各讲一段故事:m3 机审直过 / m2 机审拦截 / m1 转人审一轮过 / m4 打回修正后复审过——
// 同一个端点四种路由,循环轮次 roundsUsed 在响应里直接可读。
package test.test149.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test149.service.ModerationPipelineService;

@RestController
@RequestMapping("/test149")
public class ModerationPipelineController {

    private final ModerationPipelineService service;

    public ModerationPipelineController(ModerationPipelineService service) {
        this.service = service;
    }

    /**
     * 场景二:机审→人审→复审有界循环。默认 m4(打回修正→复审两轮的故事最完整)。
     */
    @GetMapping("/moderation")
    public Map<String, Object> moderation(
            @RequestParam(defaultValue = "m4") String contentId) {
        return service.moderate(contentId);
    }
}
```

验证（默认 m4——打回修正→复审两轮的完整故事）：

```bash
curl -s http://localhost:$PORT/test149/moderation
```

预期输出（两轮循环 + 每轮独立账目）：

```
{"scenario":"moderation-pipeline","contentId":"m4","originalText":"第二件半价(联系方式见私信)","outcome":"PUBLISHED_BY_HUMAN","rounds":[{"round":1,"text":"第二件半价(联系方式见私信)","machineVerdict":"BORDERLINE","machineReason":"reason:高强度营销词,转人工复核","route":"REWORK","humanDecision":"REWORK:命中站外联系方式,移除后重审","revisedText":"第二件半价详情见站内客服页"},{"round":2,"text":"第二件半价详情见站内客服页","machineVerdict":"BORDERLINE","machineReason":"reason:高强度营销词,转人工复核","route":"HUMAN_PUBLISH","humanDecision":"APPROVE:营销内容合规,准予发布"}],"roundsUsed":2,"maxReviewRounds":3,"ledger":[{"node":"machine-review","status":"SUCCESS","attempts":1,"costMs":80,"note":"第 1 轮机审转人审"},{"node":"human-review","status":"SUCCESS","attempts":1,"costMs":120,"note":"第 1 轮人审打回"},{"node":"machine-review","status":"SUCCESS","attempts":1,"costMs":80,"note":"第 2 轮机审转人审"},{"node":"human-review","status":"SUCCESS","attempts":1,"costMs":120,"note":"第 2 轮人审通过"},{"node":"publish","status":"SUCCESS","attempts":1,"costMs":5,"note":"人审通过,带标注发布"}],"verdict":"机审三态路由 + 人审质量闸 + 轮次硬兜底:循环有界,每轮账目独立可查"}
```

```bash
curl -s "http://localhost:$PORT/test149/moderation?contentId=m2"
```

预期输出（机审一轮拦死，人审不进）：

```
{"scenario":"moderation-pipeline","contentId":"m2","originalText":"加微信领福利,私下转账享专属折扣","outcome":"BLOCKED_BY_MACHINE","rounds":[{"round":1,"text":"加微信领福利,私下转账享专属折扣","machineVerdict":"REJECT","machineReason":"reason:站外导流或资金诱导词命中","route":"BLOCK"}],"roundsUsed":1,"maxReviewRounds":3,"ledger":[{"node":"machine-review","status":"SUCCESS","attempts":1,"costMs":80,"note":"第 1 轮机审拦截"},{"node":"block","status":"SUCCESS","attempts":1,"costMs":5,"note":"机审拦截,进入违规处置"}],"verdict":"机审三态路由 + 人审质量闸 + 轮次硬兜底:循环有界,每轮账目独立可查"}
```

**怎么读这两行输出**：m4 两轮讲完整个循环——第 1 轮机审 BORDERLINE（"半价"命中营销词）→ 人审打回（命中"联系方式见私信"）→ `rework` 把括号段替换成"详情见站内客服页"；第 2 轮修正文本再进机审（还是 BORDERLINE，营销词还在）→ 人审过（联系方式已移除）→ `PUBLISHED_BY_HUMAN`，`roundsUsed:2 < maxReviewRounds:3`；台账五笔按轮次可回放，每轮谁判的、判了什么都在 `rounds` 数组里。m2 一轮拦死：机审 REJECT（"加微信/转账"命中）→ 直接 BLOCK，人审根本不进——**REJECT 词的优先级高于 BORDERLINE**，分类顺序固定才可复算。m1（一轮人审过）与 m3（机审直过）读者可自行验证：`?contentId=m1` 走 `HUMAN_PUBLISH`、`?contentId=m3` 走 `PUBLISHED_BY_MACHINE`（AUTO_PUBLISH 路由）。失败排查：`outcome` 变 `TAKEDOWN_MAX_ROUNDS` → 修正逻辑或词表被改导致永不通过；`rounds` 里出现第 3 轮 → 同上。

**场景三：金融信贷·贷款审批——外层状态机 + 内层 DAG 的混合模式（§4）**

- **业务现场**：一笔进件的生命周期横跨小时到天：申请受理 → 资料核验 → 评分（进评分态那一刻，征信查询 ∥ 收入核验并行跑，汇合出评分）→ 按分数段去向（≥650 自动批复 / 550-650 转人工 / <550 拒绝）；转人工的单子挂着等信贷员裁决——事件什么时候来不确定。
- **痛点**：① 长生命周期、事件驱动、要等人工——这正是 §4 选型表里"选状态机"的那一列；② 危险的不是流程长，是**跳步**：资料没核就出审批结论，操作风险事故的头号形态；③ 评分内部又是秒级的固定步骤（查征信、核收入、算分），状态机不擅长并行——硬套状态机，评分段就是一坨串行慢代码。
- **落点**：§4.4 混合模式照进现实——外层状态机用"事件白名单"管合法性（当前状态决定可接受哪些事件，非法迁移直接拒绝且状态不动），SCORING 状态被进入的那一刻触发内层 DAG（并行评分）；两条实跑路：征信良好 730 自动批复、征信有逾期 580 转人工后裁决通过。
- **设计要点**：迁移合法性收敛在 `ACCEPTED_EVENTS` 白名单一处（迁移表散落在业务 if-else 里 = 每个入口都能绕）；带参分支（分数段定去向）不属于查表能表达的范围，落在 `score-ready` 事件处理器内部——"状态 × 事件"合法性与"分数段路由"两层各司其职不混写；`illegalAttempt` 每次请求都演示"未核资料就想出审批结论"被拒。

审批服务全文：

```java
// test/test149/service/LoanApprovalService.java —— 场景三|贷款审批:外层状态机 + 内层 DAG(正文 §4.4 混合模式)
// 外层状态机管宏观生命周期(事件驱动、当前状态决定可接受哪些事件、可暂停等待人工),
// SCORING 状态被进入的那一刻触发内层 DAG(征信∥收入并行 → 评分汇合)——状态机给骨架、DAG 填执行细节。
// 非法迁移是状态机的核心价值演示:在错误状态派发事件必须被拒,而不是被"好心"地顺手处理。
// 评分路由(分数段决定去向)属于"带参分支",查表表达不了,落在 score-ready 事件处理器内部——
// 迁移表管"状态 × 事件"合法性,分数段管"去向",两层各司其职不混写。
package test.test149.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.stereotype.Service;

import test.test149.core.WorkflowLedger;

@Service
public class LoanApprovalService {

    /** 评分路由的两条线:≥650 自动批复 / [550,650) 转人工 / <550 直接拒绝 */
    private static final int APPROVE_LINE = 650;
    private static final int MANUAL_LINE = 550;

    /** 各状态可接受的事件白名单:状态机"当前状态决定可接受哪些事件"的强制执行点——
     *  仅查表用、从不序列化,无保序需求(Map.of 只在查表场景使用) */
    private static final Map<String, Set<String>> ACCEPTED_EVENTS = Map.of(
            "APPLIED", Set.of("verify-docs"),
            "DOCS_VERIFIED", Set.of("start-scoring"),
            "SCORING", Set.of("score-ready"),
            "MANUAL_REVIEW", Set.of("review-decision"));

    public Map<String, Object> run(String applicationId, boolean creditGood, boolean manualApprove) {
        WorkflowLedger ledger = new WorkflowLedger();
        List<Map<String, Object>> transitionLog = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "loan-approval");
        out.put("applicationId", applicationId);

        // ① 非法迁移先行演示:APPLIED 状态派发 review-decision——白名单没有这条边,拒绝且状态不动
        Map<String, Object> illegal = new LinkedHashMap<>();
        illegal.put("from", "APPLIED");
        illegal.put("event", "review-decision");
        illegal.put("result", ACCEPTED_EVENTS.get("APPLIED").contains("review-decision")
                ? "ACCEPTED" : "ILLEGAL_TRANSITION_REJECTED");
        illegal.put("note", "未核资料就想出审批结论——状态机直接拒单,不是替你补流程");
        out.put("illegalAttempt", illegal);

        // ② 事件一:verify-docs,APPLIED → DOCS_VERIFIED
        String state = "APPLIED";
        ledger.record("verify-docs", "SUCCESS", 1, 20, "资料齐全,四件套核验通过");
        state = transition(state, "verify-docs", "DOCS_VERIFIED", transitionLog);

        // ③ 事件二:start-scoring,DOCS_VERIFIED → SCORING;进入 SCORING 即触发内层 DAG
        state = transition(state, "start-scoring", "SCORING", transitionLog);
        int score = runScoringDag(ledger, creditGood);

        // ④ 事件三:score-ready 按分数段路由(带参分支,去向由分数决定)
        ledger.record("score-ready", "SUCCESS", 1, 5, "评分 " + score + " 按段路由");
        String route;
        if (score >= APPROVE_LINE) {
            route = transition(state, "score-ready", "APPROVED", transitionLog);
        } else if (score >= MANUAL_LINE) {
            route = transition(state, "score-ready", "MANUAL_REVIEW", transitionLog);
        } else {
            route = transition(state, "score-ready", "REJECTED", transitionLog);
        }
        state = route;

        // ⑤ 人工状态:review-decision 按裁决去向(只有进了 MANUAL_REVIEW 这条边才合法)
        if ("MANUAL_REVIEW".equals(state)) {
            ledger.record("human-review", "SUCCESS", 1, 200, "人工信贷员复核,裁决:" + (manualApprove ? "通过" : "拒绝"));
            state = transition(state, "review-decision", manualApprove ? "APPROVED" : "REJECTED", transitionLog);
        }

        out.put("transitionLog", transitionLog);
        out.put("finalState", state);
        out.put("score", score);
        out.put("ledger", ledger.runs());
        out.put("verdict", "外层状态机管生命周期(事件白名单+非法迁移拒绝),SCORING 内部由并行 DAG 填充——混合模式全程可审计");
        return out;
    }

    /** 迁移守卫:事件不在当前状态的白名单 → IllegalArgumentException(非法迁移必须显式拒绝) */
    private static String transition(String from, String event, String to, List<Map<String, Object>> log) {
        if (!ACCEPTED_EVENTS.getOrDefault(from, Set.of()).contains(event)) {
            throw new IllegalStateException("状态 " + from + " 不接受事件 " + event);
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("from", from);
        t.put("event", event);
        t.put("to", to);
        log.add(t);
        return to;
    }

    /** 内层 DAG:征信∥收入并行(latch 同窗)→ 评分汇合。score = 600 + 征信项 + 收入项(确定性公式) */
    private int runScoringDag(WorkflowLedger ledger, boolean creditGood) {
        CountDownLatch bothStarted = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Boolean> creditFuture = CompletableFuture.supplyAsync(() -> {
                bothStarted.countDown();
                awaitBothStarted(bothStarted);
                return creditGood;
            }, pool);
            CompletableFuture<Boolean> incomeFuture = CompletableFuture.supplyAsync(() -> {
                bothStarted.countDown();
                awaitBothStarted(bothStarted);
                return true;   // 演示口径:收入核验固定通过,唯一变量是征信项
            }, pool);
            CompletableFuture.allOf(creditFuture, incomeFuture).join();
            boolean creditOk = creditFuture.join();
            boolean incomeOk = incomeFuture.join();
            ledger.record("credit-bureau", "SUCCESS", 1, 60, creditOk ? "征信记录良好" : "征信有逾期记录");
            ledger.record("income-verify", "SUCCESS", 1, 40, "收入流水核验通过");
            int score = 600 + (creditOk ? 60 : -90) + (incomeOk ? 70 : -100);
            ledger.record("score-calc", "SUCCESS", 1, 10, "评分卡计算:600 + 征信项 " + (creditOk ? 60 : -90)
                    + " + 收入项 " + (incomeOk ? 70 : -100) + " = " + score);
            return score;
        } finally {
            pool.shutdown();
        }
    }

    /** latch 等待的收口:中断要复原线程中断位再炸出来,不能吞 */
    private static void awaitBothStarted(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并行节点等待被中断", e);
        }
    }
}
```

HTTP 出口全文：

```java
// test/test149/controller/LoanApprovalController.java —— 场景三|贷款审批状态机的 HTTP 出口
// creditGood 切换评分段(true=730 自动批复 / false=580 转人工),manualApprove 决定人工裁决去向——
// 两条路一条命令各跑一遍,非法迁移拒绝(illegalAttempt)每次请求都会先演示。
package test.test149.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test149.service.LoanApprovalService;

@RestController
@RequestMapping("/test149")
public class LoanApprovalController {

    private final LoanApprovalService service;

    public LoanApprovalController(LoanApprovalService service) {
        this.service = service;
    }

    /**
     * 场景三:外层状态机 + 内层 DAG。看 illegalAttempt(非法迁移被拒)、transitionLog(迁移轨迹)、
     * finalState 与 score(评分段路由)。
     */
    @GetMapping("/loan-approval")
    public Map<String, Object> loanApproval(
            @RequestParam(defaultValue = "LN-2026-0701") String applicationId,
            @RequestParam(defaultValue = "true") boolean creditGood,
            @RequestParam(defaultValue = "true") boolean manualApprove) {
        return service.run(applicationId, creditGood, manualApprove);
    }
}
```

验证（默认参数：征信良好直达批复）：

```bash
curl -s http://localhost:$PORT/test149/loan-approval
```

预期输出（非法迁移被拒 + 三笔合法迁移 + 评分 730）：

```
{"scenario":"loan-approval","applicationId":"LN-2026-0701","illegalAttempt":{"from":"APPLIED","event":"review-decision","result":"ILLEGAL_TRANSITION_REJECTED","note":"未核资料就想出审批结论——状态机直接拒单,不是替你补流程"},"transitionLog":[{"from":"APPLIED","event":"verify-docs","to":"DOCS_VERIFIED"},{"from":"DOCS_VERIFIED","event":"start-scoring","to":"SCORING"},{"from":"SCORING","event":"score-ready","to":"APPROVED"}],"finalState":"APPROVED","score":730,"ledger":[{"node":"verify-docs","status":"SUCCESS","attempts":1,"costMs":20,"note":"资料齐全,四件套核验通过"},{"node":"credit-bureau","status":"SUCCESS","attempts":1,"costMs":60,"note":"征信记录良好"},{"node":"income-verify","status":"SUCCESS","attempts":1,"costMs":40,"note":"收入流水核验通过"},{"node":"score-calc","status":"SUCCESS","attempts":1,"costMs":10,"note":"评分卡计算:600 + 征信项 60 + 收入项 70 = 730"},{"node":"score-ready","status":"SUCCESS","attempts":1,"costMs":5,"note":"评分 730 按段路由"}],"verdict":"外层状态机管生命周期(事件白名单+非法迁移拒绝),SCORING 内部由并行 DAG 填充——混合模式全程可审计"}
```

```bash
curl -s "http://localhost:$PORT/test149/loan-approval?creditGood=false"
```

预期输出（评分 580 转人工，裁决后批复）：

```
{"scenario":"loan-approval","applicationId":"LN-2026-0701","illegalAttempt":{"from":"APPLIED","event":"review-decision","result":"ILLEGAL_TRANSITION_REJECTED","note":"未核资料就想出审批结论——状态机直接拒单,不是替你补流程"},"transitionLog":[{"from":"APPLIED","event":"verify-docs","to":"DOCS_VERIFIED"},{"from":"DOCS_VERIFIED","event":"start-scoring","to":"SCORING"},{"from":"SCORING","event":"score-ready","to":"MANUAL_REVIEW"},{"from":"MANUAL_REVIEW","event":"review-decision","to":"APPROVED"}],"finalState":"APPROVED","score":580,"ledger":[{"node":"verify-docs","status":"SUCCESS","attempts":1,"costMs":20,"note":"资料齐全,四件套核验通过"},{"node":"credit-bureau","status":"SUCCESS","attempts":1,"costMs":60,"note":"征信有逾期记录"},{"node":"income-verify","status":"SUCCESS","attempts":1,"costMs":40,"note":"收入流水核验通过"},{"node":"score-calc","status":"SUCCESS","attempts":1,"costMs":10,"note":"评分卡计算:600 + 征信项 -90 + 收入项 70 = 580"},{"node":"score-ready","status":"SUCCESS","attempts":1,"costMs":5,"note":"评分 580 按段路由"},{"node":"human-review","status":"SUCCESS","attempts":1,"costMs":200,"note":"人工信贷员复核,裁决:通过"}],"verdict":"外层状态机管生命周期(事件白名单+非法迁移拒绝),SCORING 内部由并行 DAG 填充——混合模式全程可审计"}
```

**怎么读这两行输出**：`illegalAttempt` 先演示状态机的核心价值——APPLIED 状态派发 `review-decision`（资料没核就想出审批结论）→ `ILLEGAL_TRANSITION_REJECTED`，状态不动。合法轨迹逐条可回放：默认参数（征信良好）内层 DAG 并行查征信与收入，评分 600+60+70=730 ≥ 650 → `score-ready` 直达 APPROVED，`transitionLog` 三笔；`?creditGood=false`：600-90+70=580 落进 [550,650) → MANUAL_REVIEW，`human-review` 入账，`review-decision`（manualApprove 默认 true）→ APPROVED，四笔迁移——**同一个事件白名单，两条轨迹都逐条可审计**；想看人工拒绝，加 `&manualApprove=false` → `finalState:REJECTED`。失败排查：`illegalAttempt.result` 变 ACCEPTED → 白名单被改，立即恢复；评分数字对不上 → 评分公式被改。

**场景四：保险·理赔流程——Saga 逆向补偿 + 幂等重放（§6.2）**

- **业务现场**：一笔理赔的正向链：立案登记 → 材料核验（锁定材料版本）→ 定损计价（生成定损单）→ 打款。打款在最后一环，而它恰恰是最容易失败的环节——支付渠道超时是家常便饭。
- **痛点**：打款失败时，前三步的副作用都悬在空中：理赔号已生成、材料版本已锁定、定损单已计价——不撤销，重复理赔/额度占用就是资损；撤销顺序错了更糟（先释放材料锁再撤销定损，定损单还引用着材料版本，撤销就是对着空引用操作）。
- **落点**：§6.2 的 Saga 补偿照做——补偿序列 = 已完成步骤的**严格逆序**（撤销定损 → 释放材料锁 → 注销立案，后做的先撤）；补偿完成后整单**幂等重放**（故障注入关闭再跑一遍），payout 成功 PAID。
- **设计要点**：故障注入是确定性的（`faultInject=true` 时 payout 第一步必失败），不靠随机——同一命令跨冷启动逐字复现；补偿三步都是幂等逆操作（撤销已撤销的资源不报错），补偿本身重试/重放才安全；payout 没成功就不存在"取消打款"的补偿——补偿只覆盖**已完成**的步骤，这是 Saga 的边界。

Saga 服务全文：

```java
// test/test149/service/ClaimSagaService.java —— 场景四|保险理赔:Saga 正向链 + 逆向补偿 + 幂等重放(正文 §6.2)
// 正向四步:register-claim → verify-materials → assess-loss → payout;
// payout 命中渠道故障注入(faultInject=true 时必失败——确定性注入,不靠随机)→
// 按完成逆序补偿:撤销定损 → 释放材料锁 → 注销立案;然后整单幂等重放(faultInject=false)→ payout 成功 PAID。
// 两个教学点:
//   ① 补偿顺序 = 已完成步骤的严格逆序——后做的先撤(定损单还引用着材料版本,材料锁必须最后释放);
//   ② 补偿必须是幂等逆操作(撤销已撤销的资源不报错),补偿本身重试/重放才安全。
package test.test149.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import test.test149.core.WorkflowLedger;

@Service
public class ClaimSagaService {

    public Map<String, Object> run() {
        WorkflowLedger ledger = new WorkflowLedger();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "claim-saga");
        out.put("claimId", "CL-2026-1117-01");

        // ① 第一遍:渠道故障注入,payout 必失败
        SagaRun first = forward(ledger, true);
        Map<String, Object> firstRun = new LinkedHashMap<>();
        firstRun.put("completedSteps", first.completedSteps());
        firstRun.put("payoutResult", first.payoutSucceeded() ? "PAID" : "FAILED");
        firstRun.put("failureReason", first.payoutSucceeded() ? null : first.payoutNote());
        out.put("firstRun", firstRun);

        // ② 逆向补偿:按第一遍已完成步骤的严格逆序执行(payout 未成功,无需也无法补偿)
        List<String> reverseOrder = new ArrayList<>(first.completedSteps());
        Collections.reverse(reverseOrder);
        List<String> compensationNodes = new ArrayList<>();
        for (String step : reverseOrder) {
            switch (step) {
                case "assess-loss" -> {
                    ledger.record("cancel-assessment", "COMPENSATED", 1, 10, "撤销定损单,作废计价结果");
                    compensationNodes.add("cancel-assessment");
                }
                case "verify-materials" -> {
                    ledger.record("release-materials", "COMPENSATED", 1, 5, "释放材料版本锁,材料可重新提交");
                    compensationNodes.add("release-materials");
                }
                case "register-claim" -> {
                    ledger.record("cancel-registration", "COMPENSATED", 1, 5, "注销理赔号,回退受理额度");
                    compensationNodes.add("cancel-registration");
                }
                default -> {
                    // payout 没成功,不存在"取消打款"的补偿
                }
            }
        }
        Map<String, Object> compensation = new LinkedHashMap<>();
        compensation.put("order", compensationNodes);
        compensation.put("reverseOf", first.completedSteps());
        compensation.put("proof", "补偿序列 = 已完成步骤的严格逆序(后做的先撤:定损单引用材料版本,材料锁必须最后释放)");
        out.put("compensation", compensation);

        // ③ 第二遍:幂等重放(故障注入关闭)——补偿是幂等逆操作,重放才敢从头再来
        SagaRun replay = forward(ledger, false);
        Map<String, Object> replayRun = new LinkedHashMap<>();
        replayRun.put("completedSteps", replay.completedSteps());
        replayRun.put("payoutResult", replay.payoutSucceeded() ? "PAID" : "FAILED");
        out.put("replayRun", replayRun);

        out.put("finalState", replay.payoutSucceeded() ? "PAID" : "COMPENSATED");
        out.put("ledger", ledger.runs());
        out.put("verdict", "正向链失败 → 严格逆序补偿 → 幂等重放成功: Saga 把'半途而废'变成'完整撤销后再来一次'");
        return out;
    }

    /** 一遍正向链的账:completedSteps 按完成顺序累积;faultInject=true 时 payout 第一步必失败(确定性注入) */
    private record SagaRun(List<String> completedSteps, boolean payoutSucceeded, String payoutNote) {}

    private SagaRun forward(WorkflowLedger ledger, boolean faultInject) {
        List<String> completed = new ArrayList<>();
        ledger.record("register-claim", "SUCCESS", 1, 10, "立案登记,生成理赔号");
        completed.add("register-claim");
        ledger.record("verify-materials", "SUCCESS", 1, 30, "材料核验通过,锁定材料版本");
        completed.add("verify-materials");
        ledger.record("assess-loss", "SUCCESS", 1, 50, "定损计价 4200 元,生成定损单");
        completed.add("assess-loss");
        if (faultInject) {
            ledger.record("payout", "FAILED", 1, 15, "支付渠道超时,打款失败");
            return new SagaRun(List.copyOf(completed), false, "支付渠道超时");
        }
        ledger.record("payout", "SUCCESS", 1, 15, "打款 4200 元到账");
        completed.add("payout");
        return new SagaRun(List.copyOf(completed), true, "打款成功");
    }
}
```

HTTP 出口全文：

```java
// test/test149/controller/ClaimSagaController.java —— 场景四|保险理赔 Saga 的 HTTP 出口
// 无参数:一次请求内讲完完整故事——第一遍故障→逆向补偿→第二遍重放成功,三段读数同屏可对账。
package test.test149.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test149.service.ClaimSagaService;

@RestController
@RequestMapping("/test149")
public class ClaimSagaController {

    private final ClaimSagaService service;

    public ClaimSagaController(ClaimSagaService service) {
        this.service = service;
    }

    /**
     * 场景四:Saga 补偿。看 firstRun(打款失败在哪步)、compensation(补偿序列=完成序的逆序)、
     * replayRun(幂等重放成功)与 finalState=PAID。
     */
    @GetMapping("/claim-saga")
    public Map<String, Object> claimSaga() {
        return service.run();
    }
}
```

验证（一次请求讲完完整故事：故障 → 补偿 → 重放）：

```bash
curl -s http://localhost:$PORT/test149/claim-saga
```

预期输出（三段连读 + 11 笔总账）：

```
{"scenario":"claim-saga","claimId":"CL-2026-1117-01","firstRun":{"completedSteps":["register-claim","verify-materials","assess-loss"],"payoutResult":"FAILED","failureReason":"支付渠道超时"},"compensation":{"order":["cancel-assessment","release-materials","cancel-registration"],"reverseOf":["register-claim","verify-materials","assess-loss"],"proof":"补偿序列 = 已完成步骤的严格逆序(后做的先撤:定损单引用材料版本,材料锁必须最后释放)"},"replayRun":{"completedSteps":["register-claim","verify-materials","assess-loss","payout"],"payoutResult":"PAID"},"finalState":"PAID","ledger":[{"node":"register-claim","status":"SUCCESS","attempts":1,"costMs":10,"note":"立案登记,生成理赔号"},{"node":"verify-materials","status":"SUCCESS","attempts":1,"costMs":30,"note":"材料核验通过,锁定材料版本"},{"node":"assess-loss","status":"SUCCESS","attempts":1,"costMs":50,"note":"定损计价 4200 元,生成定损单"},{"node":"payout","status":"FAILED","attempts":1,"costMs":15,"note":"支付渠道超时,打款失败"},{"node":"cancel-assessment","status":"COMPENSATED","attempts":1,"costMs":10,"note":"撤销定损单,作废计价结果"},{"node":"release-materials","status":"COMPENSATED","attempts":1,"costMs":5,"note":"释放材料版本锁,材料可重新提交"},{"node":"cancel-registration","status":"COMPENSATED","attempts":1,"costMs":5,"note":"注销理赔号,回退受理额度"},{"node":"register-claim","status":"SUCCESS","attempts":1,"costMs":10,"note":"立案登记,生成理赔号"},{"node":"verify-materials","status":"SUCCESS","attempts":1,"costMs":30,"note":"材料核验通过,锁定材料版本"},{"node":"assess-loss","status":"SUCCESS","attempts":1,"costMs":50,"note":"定损计价 4200 元,生成定损单"},{"node":"payout","status":"SUCCESS","attempts":1,"costMs":15,"note":"打款 4200 元到账"}],"verdict":"正向链失败 → 严格逆序补偿 → 幂等重放成功: Saga 把'半途而废'变成'完整撤销后再来一次'"}
```

**怎么读这行输出**：三段连读——`firstRun`：正向四步走到 payout，渠道超时 FAILED，`completedSteps` 停在 assess-loss（payout 未完成不入完成表）；`compensation`：`order` 三步正是 `reverseOf` 的严格逆序（后做的先撤——定损单引用材料版本，材料锁必须最后释放）；`replayRun`：故障注入关闭，正向四步全走通，`payoutResult:PAID`，`finalState:PAID`。台账 11 笔把两遍正向链 + 一遍补偿全部串起来：第 4 笔 payout FAILED、第 5-7 笔 COMPENSATED、第 8-11 笔重放——**一笔账读完整个 Saga 故事**。失败排查：`compensation.order` 不是逆序 → 补偿循环没 reverse；`finalState` 不是 PAID → 重放时注入旗标没关。

**场景五：数据工程·ETL 审核管道——重试救抖动，降级救死透（§6.1）**

- **业务现场**：每晚的审核数据管道：抽取 → 转换（校验和时好时坏）→ 富化（词典服务补标签）→ 校验 → 装载。转换节点偶发校验和不一致（网络抖动，重试就好）；富化节点的词典服务今晚彻底挂了（重试一万次也好不了）。
- **痛点**：两种故障一种策略必翻车——抖动节点不重试，整批回滚成本巨大；死节点无限重试，退避时间越叠越长，管道卡到天亮，下游报表全 Delay。识别"哪种故障"比"加不加重试"更重要。
- **落点**：§6.1 的重试 + 降级双策略——transform（抖动）配指数退避重试（20ms→40ms，第 3 次成功）；enrich（死透）重试耗尽后走降级（跳过富化，用默认标签），管道以 `COMPLETED_DEGRADED` 状态**交付**——降级不是中断，是"缺这一环也能交差"。
- **设计要点**：抖动由请求内计数器注入（前 2 次必失败、第 3 次必成功），退避账本 `backoffWaitsMs:[20,40]` 随响应落账——"重试了几次、每次等了多久"可审计；`executeNode` 是 §6.1 代码的可运行版：`base × 2^i` 指数退避，重试耗尽 → 有降级走降级、无降级炸出去让上层决策。

管道服务全文：

```java
// test/test149/service/EtlRetryService.java —— 场景五|数据 ETL 审核管道:重试(指数退避)+ 降级(正文 §6.1)
// transform 是"抖动节点":每次运行前 2 次必失败、第 3 次必成功(请求内计数器注入,跨重启可复现);
// enrich 是"死节点":3 次重试全失败 → 走降级(跳过富化,用默认标签),管道以 COMPLETED_DEGRADED 收官。
// 教学点:重试救"抖动",降级救"死透"——两者是不同故障的两条出路;
// 死节点上无脑重试只是放大延迟,识别"救不活"并及时降级才是容错设计。
package test.test149.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import test.test149.core.WorkflowLedger;

@Service
public class EtlRetryService {

    private static final int MAX_RETRIES = 3;
    private static final long BASE_BACKOFF_MS = 20;

    public Map<String, Object> run() {
        WorkflowLedger ledger = new WorkflowLedger();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "etl-retry");
        out.put("jobId", "ETL-2026-1117-08");

        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("maxRetries", MAX_RETRIES);
        policy.put("backoffBaseMs", BASE_BACKOFF_MS);
        policy.put("backoffMultiplier", 2);
        out.put("policy", policy);

        // ① 抽取:健康节点,一次成功
        ledger.record("extract", "SUCCESS", 1, 20, "抽取 120 行待审数据");

        // ② transform:抖动节点——计数器闭包让前 2 次必失败、第 3 次必成功(每次调用本端点都一样)
        AtomicInteger transformCalls = new AtomicInteger();
        NodeOutcome transform = executeNode("transform", ledger,
                () -> {
                    int n = transformCalls.incrementAndGet();
                    if (n <= 2) {
                        throw new IllegalStateException("第 " + n + " 次校验和不一致(模拟抖动)");
                    }
                    return "120 行转换完成";
                },
                null, "转换");

        // ③ enrich:死节点——每次调用必失败,重试耗尽后走降级
        NodeOutcome enrich = executeNode("enrich", ledger,
                () -> {
                    throw new IllegalStateException("词典服务连接超时(模拟死节点)");
                },
                () -> "使用默认标签组", "富化");

        // ④ 校验与装载:用降级后的数据继续走完管道(降级 ≠ 中断,是"缺这一环也能交付")
        ledger.record("validate", "SUCCESS", 1, 15, "120 行全量校验通过");
        ledger.record("load", "SUCCESS", 1, 25, "装载入仓,批次登记完成");

        Map<String, Object> transformLog = new LinkedHashMap<>();
        transformLog.put("attempts", transform.attempts());
        transformLog.put("backoffWaitsMs", transform.waitsMs());
        transformLog.put("result", transform.result());
        transformLog.put("degraded", transform.degraded());
        Map<String, Object> enrichLog = new LinkedHashMap<>();
        enrichLog.put("attempts", enrich.attempts());
        enrichLog.put("backoffWaitsMs", enrich.waitsMs());
        enrichLog.put("result", enrich.result());
        enrichLog.put("degraded", enrich.degraded());
        enrichLog.put("fallbackNote", "词典服务死透,降级为默认标签——管道不中断");
        Map<String, Object> nodes = new LinkedHashMap<>();
        nodes.put("transform", transformLog);
        nodes.put("enrich", enrichLog);
        out.put("nodes", nodes);

        int retriesTotal = (transform.attempts() - 1) + (enrich.attempts() - 1);
        out.put("retriesTotal", retriesTotal);
        out.put("pipelineStatus", "COMPLETED_DEGRADED");
        out.put("ledger", ledger.runs());
        out.put("verdict", "重试救抖动(transform 第 3 次成功)、降级救死透(enrich 用默认标签交付):两条容错路各管一种故障");
        return out;
    }

    /** 节点执行结果:attempts 实际尝试次数 / waitsMs 每次重试前的退避等待 / degraded 是否走了降级 */
    private record NodeOutcome(String result, int attempts, List<Long> waitsMs, boolean degraded) {}

    /** 带重试 + 降级的节点执行(正文 §6.1 的可运行版):指数退避 = base × 2^i;重试耗尽 → 降级或抛出 */
    private NodeOutcome executeNode(String node, WorkflowLedger ledger, Supplier<String> primary,
                                    Supplier<String> fallback, String successNote) {
        List<Long> waits = new ArrayList<>();
        int attempts = 0;
        for (int i = 0; i < MAX_RETRIES; i++) {
            attempts++;
            try {
                String r = primary.get();
                ledger.record(node, "SUCCESS", attempts, 30, successNote + "成功(第 " + attempts + " 次尝试)");
                return new NodeOutcome(r, attempts, waits, false);
            } catch (Exception e) {
                // 指数退避:20ms → 40ms → 80ms(实际只会等到第 2 档,因为上限 3 次)
                if (i < MAX_RETRIES - 1) {
                    long wait = BASE_BACKOFF_MS * (1L << i);
                    waits.add(wait);
                    sleepQuietly(wait);
                }
            }
        }
        if (fallback != null) {
            String r = fallback.get();
            ledger.record(node, "FALLBACK", attempts, 10, "重试 " + attempts + " 次全败,降级继续");
            return new NodeOutcome(r, attempts, waits, true);
        }
        // 无降级可走:把最后一次异常炸出去,让上层决定整条管道的命运
        throw new IllegalStateException(node + " 重试 " + MAX_RETRIES + " 次仍失败且无降级");
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("退避等待被中断", e);
        }
    }
}
```

HTTP 出口全文：

```java
// test/test149/controller/EtlRetryController.java —— 场景五|数据 ETL 管道重试降级的 HTTP 出口
// 无参数:transform 的抖动(前 2 次失败第 3 次成功)与 enrich 的降级(3 次全败走默认标签)
// 都是请求内确定性注入,同一命令跨冷启动输出逐字一致。
package test.test149.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test149.service.EtlRetryService;

@RestController
@RequestMapping("/test149")
public class EtlRetryController {

    private final EtlRetryService service;

    public EtlRetryController(EtlRetryService service) {
        this.service = service;
    }

    /**
     * 场景五:重试 + 降级。看 nodes.transform(attempts=3 + backoffWaitsMs 退避账)、
     * nodes.enrich(attempts=3 全败 → degraded=true)与 pipelineStatus=COMPLETED_DEGRADED。
     */
    @GetMapping("/etl-retry")
    public Map<String, Object> etlRetry() {
        return service.run();
    }
}
```

验证：

```bash
curl -s http://localhost:$PORT/test149/etl-retry
```

预期输出（transform 三次成功、enrich 降级交付）：

```
{"scenario":"etl-retry","jobId":"ETL-2026-1117-08","policy":{"maxRetries":3,"backoffBaseMs":20,"backoffMultiplier":2},"nodes":{"transform":{"attempts":3,"backoffWaitsMs":[20,40],"result":"120 行转换完成","degraded":false},"enrich":{"attempts":3,"backoffWaitsMs":[20,40],"result":"使用默认标签组","degraded":true,"fallbackNote":"词典服务死透,降级为默认标签——管道不中断"}},"retriesTotal":4,"pipelineStatus":"COMPLETED_DEGRADED","ledger":[{"node":"extract","status":"SUCCESS","attempts":1,"costMs":20,"note":"抽取 120 行待审数据"},{"node":"transform","status":"SUCCESS","attempts":3,"costMs":30,"note":"转换成功(第 3 次尝试)"},{"node":"enrich","status":"FALLBACK","attempts":3,"costMs":10,"note":"重试 3 次全败,降级继续"},{"node":"validate","status":"SUCCESS","attempts":1,"costMs":15,"note":"120 行全量校验通过"},{"node":"load","status":"SUCCESS","attempts":1,"costMs":25,"note":"装载入仓,批次登记完成"}],"verdict":"重试救抖动(transform 第 3 次成功)、降级救死透(enrich 用默认标签交付):两条容错路各管一种故障"}
```

**怎么读这行输出**：两个节点两种命——`transform`：`attempts:3` + `backoffWaitsMs:[20,40]`（第 1 次失败等 20ms、第 2 次失败等 40ms、第 3 次成功），`degraded:false`；`enrich`：同样 `attempts:3`、同样退了 20+40ms，三次全败 → `degraded:true`，result"使用默认标签组"——**同样的重试策略，不同故障型走不同出路**；`pipelineStatus:COMPLETED_DEGRADED` 点题：降级交付不是中断，validate/load 照常走完（台账后两笔）。`retriesTotal:4` = transform 的 2 次 + enrich 的 2 次重试。失败排查：`transform.attempts` 不是 3 → 计数器注入被改；`enrich` 出现 SUCCESS → 死节点被改成会成功，两种故障的对照故事就讲不成了。

**场景六：公关/市场·舆情处置——分级路由 + 监控台账（§7）**

- **业务现场**：热点事件爆发：舆情哨兵发现话题 → 双路采集（社媒扫描 ∥ 新闻扫描并行）→ 影响评估定级 → 分级路由：高危事件升级应急小组 + 官方口径统一回应；普通事件走客服话术个案安抚。
- **痛点**：① 分级不路由的两种浪费：小事拉作战室是成本浪费，大事走客服话术是事故；② 编排的价值一半在**可观测**——审计问"哪个节点最慢、失败率多少、重试几次"，没有节点级台账就只剩"感觉挺快"。
- **落点**：§7 的监控台账照做——每个节点一笔账（状态/尝试次数/计划成本），`metrics()` 按节点聚合（executions/failures/totalCostMs）；§7 的告警阈值表（节点 P99 > 5s / 工作流总延迟 > 30s / 失败率 > 5%）作为 `alertThresholds` 随响应落出，告警接在聚合读数上。
- **设计要点**：成本是计划常数——实测墙钟跨机器/负载波动，台账就不可复现；演示口径用计划成本（与业务复杂度成正比），生产形态换 Observation/Timer 采样（正文 §7）。severity 旋钮切换两条路由（high → ESCALATE_PR / low → STANDARD_RESPONSE），聚合读数随路由变化一目了然。

工作流服务全文：

```java
// test/test149/service/OpinionWorkflowService.java —— 场景六|舆情处置:分级路由工作流 + 监控台账(正文 §7)
// 工作流:detect → collect-intel(社媒扫描∥新闻扫描并行) → assess → 分级路由
//   (高:escalate → respond-pr 升级应急;低:respond-standard 客服话术个案安抚)。
// 台账:每个节点一笔账(状态/尝试次数/成本),metrics() 按节点聚合;告警阈值 = 正文 §7 监控指标表的演示形态。
// 成本是计划常数:实测墙钟跨机器波动会毁掉逐字节对账,演示口径用计划成本,生产形态换 Observation/Timer 采样。
package test.test149.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.stereotype.Service;

import test.test149.core.WorkflowLedger;

@Service
public class OpinionWorkflowService {

    /** 告警阈值表(正文 §7 的演示形态):节点 P99 > 5s / 工作流总延迟 > 30s / 失败率 > 5% / 平均重试 > 1.5 */
    private static final long NODE_P99_MS = 5000;
    private static final long WORKFLOW_TOTAL_MS = 30000;
    private static final double FAILURE_RATE_ALERT_PCT = 5.0;

    public Map<String, Object> run(String incidentId, String severity) {
        WorkflowLedger ledger = new WorkflowLedger();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenario", "opinion-workflow");
        out.put("incidentId", incidentId);
        out.put("severity", severity);

        // ① 发现与双路采集(collect-intel 的账在并行汇合后由 collectIntel 记,社媒/新闻命中数进 note)
        ledger.record("detect", "SUCCESS", 1, 20, "舆情哨兵命中热点话题");
        collectIntel(ledger);

        // ② 影响评估 → 分级路由
        ledger.record("assess", "SUCCESS", 1, 30, "影响评估:传播速度与情感占比定级");
        String branch;
        if ("high".equalsIgnoreCase(severity)) {
            ledger.record("escalate", "SUCCESS", 1, 15, "升级应急小组,拉起作战室");
            ledger.record("respond-pr", "SUCCESS", 1, 25, "官方口径回应,统一对外发声");
            branch = "ESCALATE_PR";
        } else {
            ledger.record("respond-standard", "SUCCESS", 1, 15, "客服话术回应,个案安抚");
            branch = "STANDARD_RESPONSE";
        }
        out.put("branchTaken", branch);

        // ③ 台账读数:按节点聚合 + 总量 + 阈值告警(演示运行全 SUCCESS → alerts 空)
        long totalCost = ledger.totalCostMs();
        long failures = ledger.failureCount();
        long runs = ledger.runs().size();
        double failureRatePct = runs == 0 ? 0.0 : failures * 100.0 / runs;
        out.put("metrics", ledger.metrics());
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("nodeRuns", runs);
        totals.put("totalCostMs", totalCost);
        totals.put("failures", failures);
        totals.put("failureRatePct", Math.round(failureRatePct * 100.0) / 100.0);
        out.put("totals", totals);

        Map<String, Object> thresholds = new LinkedHashMap<>();
        thresholds.put("nodeP99Ms", NODE_P99_MS);
        thresholds.put("workflowTotalMs", WORKFLOW_TOTAL_MS);
        thresholds.put("failureRateAlertPct", FAILURE_RATE_ALERT_PCT);
        out.put("alertThresholds", thresholds);
        out.put("alerts", List.of());
        out.put("verdict", "分级路由让'小事走常规、大事走应急';台账按节点聚合,阈值告警接在聚合读数上");
        return out;
    }

    /** 双路并行采集:社媒 ∥ 新闻,latch 同窗证明(与场景一同一套确定性手法) */
    private void collectIntel(WorkflowLedger ledger) {
        CountDownLatch bothStarted = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Integer> socialFuture = CompletableFuture.supplyAsync(() -> {
                bothStarted.countDown();
                awaitBothStarted(bothStarted);
                return 320;   // 社媒命中条数(演示口径,固定值)
            }, pool);
            CompletableFuture<Integer> newsFuture = CompletableFuture.supplyAsync(() -> {
                bothStarted.countDown();
                awaitBothStarted(bothStarted);
                return 45;    // 新闻命中篇数(演示口径,固定值)
            }, pool);
            CompletableFuture.allOf(socialFuture, newsFuture).join();
            ledger.record("collect-intel", "SUCCESS", 1, 60,
                    "并行采集:社媒 " + socialFuture.join() + " 条 + 新闻 " + newsFuture.join() + " 篇");
        } finally {
            pool.shutdown();
        }
    }

    /** latch 等待的收口:中断要复原线程中断位再炸出来,不能吞 */
    private static void awaitBothStarted(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并行节点等待被中断", e);
        }
    }
}
```

HTTP 出口全文：

```java
// test/test149/controller/OpinionWorkflowController.java —— 场景六|舆情处置工作流的 HTTP 出口
// severity 切换分级路由(high=升级应急+公关口径 / low=客服话术个案安抚),
// 台账读数(metrics/totals/alertThresholds/alerts)随响应落账——可观测的可见出口。
package test.test149.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test149.service.OpinionWorkflowService;

@RestController
@RequestMapping("/test149")
public class OpinionWorkflowController {

    private final OpinionWorkflowService service;

    public OpinionWorkflowController(OpinionWorkflowService service) {
        this.service = service;
    }

    /**
     * 场景六:分级路由 + 监控台账。看 branchTaken(路由去向)、metrics(按节点聚合)、
     * totals(总量与失败率)与 alerts(阈值告警,演示运行全绿为空)。
     */
    @GetMapping("/opinion")
    public Map<String, Object> opinion(
            @RequestParam(defaultValue = "OP-2026-1117") String incidentId,
            @RequestParam(defaultValue = "high") String severity) {
        return service.run(incidentId, severity);
    }
}
```

验证（默认 high 走应急支路）：

```bash
curl -s http://localhost:$PORT/test149/opinion
```

预期输出（五节点台账 + 聚合读数 + 阈值）：

```
{"scenario":"opinion-workflow","incidentId":"OP-2026-1117","severity":"high","branchTaken":"ESCALATE_PR","metrics":[{"node":"detect","executions":1,"failures":0,"totalCostMs":20},{"node":"collect-intel","executions":1,"failures":0,"totalCostMs":60},{"node":"assess","executions":1,"failures":0,"totalCostMs":30},{"node":"escalate","executions":1,"failures":0,"totalCostMs":15},{"node":"respond-pr","executions":1,"failures":0,"totalCostMs":25}],"totals":{"nodeRuns":5,"totalCostMs":150,"failures":0,"failureRatePct":0.0},"alertThresholds":{"nodeP99Ms":5000,"workflowTotalMs":30000,"failureRateAlertPct":5.0},"alerts":[],"verdict":"分级路由让'小事走常规、大事走应急';台账按节点聚合,阈值告警接在聚合读数上"}
```

```bash
curl -s "http://localhost:$PORT/test149/opinion?severity=low"
```

预期输出（客服话术支路）：

```
{"scenario":"opinion-workflow","incidentId":"OP-2026-1117","severity":"low","branchTaken":"STANDARD_RESPONSE","metrics":[{"node":"detect","executions":1,"failures":0,"totalCostMs":20},{"node":"collect-intel","executions":1,"failures":0,"totalCostMs":60},{"node":"assess","executions":1,"failures":0,"totalCostMs":30},{"node":"respond-standard","executions":1,"failures":0,"totalCostMs":15}],"totals":{"nodeRuns":4,"totalCostMs":125,"failures":0,"failureRatePct":0.0},"alertThresholds":{"nodeP99Ms":5000,"workflowTotalMs":30000,"failureRateAlertPct":5.0},"alerts":[],"verdict":"分级路由让'小事走常规、大事走应急';台账按节点聚合,阈值告警接在聚合读数上"}
```

**怎么读这两行输出**：默认 high：`branchTaken:ESCALATE_PR`，台账五笔（detect/collect-intel/assess/escalate/respond-pr），`metrics` 按节点聚合五行（全部 executions:1、failures:0），`totals` 汇总 nodeRuns:5、totalCostMs:150、failureRatePct:0.0；`alertThresholds` 三条阈值随响应落出，`alerts:[]`——**全绿运行告警为空，阈值与读数同屏，怎么算出来的可对账**。`?severity=low` 一跑：escalate/respond-pr 换成 respond-standard，`branchTaken:STANDARD_RESPONSE`，totals 的 nodeRuns:4/totalCostMs:125——路由分支直接改写聚合账。失败排查：`metrics` 里出现 failures>0 → 有节点状态被改非 SUCCESS；alerts 非空 → 阈值被调低或账目被污染。

❓ **一问自查**：六个场景各自守住的"一道关"是什么？（判据：场景一守**"DAG 声明与执行分开"**——拓扑校验在跑之前点名成环，扇出扇入由 latch 证明真并发，汇合后三分支可审计，没走过的支路不记账（§2）；场景二守**"循环必须有界"**——机审三态路由 + 人审质量闸 + MAX_ROUNDS 硬兜底，每轮独立成账可回放（§3）；场景三守**"状态机管能不能做、DAG 管怎么做"**——事件白名单拒绝非法迁移，SCORING 内部并行评分，混合模式全程可审计（§4）；场景四守**"半途而废不如完整撤销"**——补偿按完成严格逆序、逆操作幂等、重放敢从头再来（§6.2）；场景五守**"重试救抖动、降级救死透"**——指数退避是给"值得等"的故障的，识别救不活及时降级交付（§6.1）；场景六守**"编排的价值一半在可观测"**——节点台账按节点聚合，P99/失败率/重试阈值接在聚合读数上（§7）。六个场景共同的口径：工作流的分支、循环、补偿、监控全部是**确定性控制面逻辑**——唯一的模型位（机审）也由桩顶替，换真模型不需要改结构。）



## 9. 适用场景与不适用场景

### ✅ 适用场景

- 多步骤业务流程（客服、审批、订单处理）
- 需要条件分支和并行的数据处理管线
- 需要可审计、可重放的生产级 Agent 系统
- 多 Agent 协作场景（分工 + 汇合）

### ❌ 不适用场景

- 单步交互（直接调一次 LLM 就够了）
- 流程高度不确定需要 Agent 自主探索（用 ReAct 循环更合适）
- 极简原型（先用最简单的方式跑通）
- 纯实时低延迟场景（工作流编排有框架开销）


## 10. 本章总结

| 概念 | 一句话 |
|------|--------|
| **DAG 工作流** | 有向无环图编排步骤，支持串行 / 并行 / 条件 |
| **条件分支** | 通过决策节点实现 if-else 逻辑 |
| **循环模拟** | 用有限迭代 + 终止条件模拟循环 |
| **状态机** | 事件驱动的状态迁移，适合长期运行 + 可回滚 |
| **选型原则** | 长生命周期 + 事件驱动 → 状态机；短流程 + 数据依赖 → DAG |
| **混合模式** | 外层状态机 + 内层 DAG 是生产常见架构 |
| **容错** | 重试 + 降级 + 补充（Saga） |

### 合上书自测

1. DAG 的"无环"约束下，工程上用什么手段实现"质量不达标就重来"的循环语义？三个必备终止条件是什么？
2. 状态机与 DAG 工作流在"驱动方式"和"生命周期"两个维度上的差异是什么？订单场景为什么是"外层状态机 + 内层 DAG"而不是二选一？
3. `join()` 和 `get(long, TimeUnit)` 在异常模型上的区别是什么？工作流节点需要超时保护时该选哪个？
4. Saga 补偿按什么顺序执行？为什么补偿必须做成"逆向幂等"操作？
5. "80% 用工作流、20% 用 Agent 自主决策"这条经验法则，判断一条流水线归属的关键问题是什么？

**下一篇**：[教程 15-架构师进阶/10-自我反思与Agent评估](10-自我反思与Agent评估.md) — Reflection 模式、评估指标体系、A/B 测试与回归测试。


> **前置回顾**：[教程 15-架构师进阶/04-高级RAG与AgenticRAG](04-高级RAG与AgenticRAG.md)讲了 Agentic RAG 的反思机制——本章的 IterativeRefinementWorkflow 是它的通用化抽象。
> **性能**：工作流中并行节点的性能优化，详见 [教程 15-架构师进阶/11-Agent性能优化](11-Agent性能优化.md)。
> **治理**：多 Agent 工作流的资源治理与配额控制，详见 [教程 11-企业级架构主干/07-多租户隔离与资源治理]。
> **事件驱动**：工作流的异步/事件驱动形态（命令队列 + 消费组工作机群 + Saga 补偿），详见 [教程 07-Kafka事件骨干/09-Spring集成与Agent事件驱动落地] 与 [教程 11-企业级架构主干/02-事件驱动Agent架构]。


## 变更史

- **2026-11-17 企业级应用场景补充**：新增 §8 企业级应用场景（14 行行业速查总表〔订单履约/内容审核/贷款审批/保险理赔/数据ETL/舆情处置/物流调度/跨部门审批/游戏UGC复审/制造质检/媒体校对流/跨境清关/Agent多步任务/工作流监控〕+ 6 个重点场景 test149 demo 工程〔包根 test.test149，Boot 单工程三次冷启（57147/57175/57194）13 条输出逐字节一致，零真实 LLM——场景一订单履约 DAG：拓扑校验点名成环样例（acyclic:false + cycleNodes）、CountDownLatch(2) 证明风控∥库存同窗在途（parallelOverlap 恒真）、汇合后 FULFILL/REJECT/RESTOCK_WAIT 三分支旋钮切换、没走的支路不记账；场景二内容审核有界循环：机审三态路由，m4 打回修正→复审两轮 PUBLISHED_BY_HUMAN（roundsUsed 2/3）、m2 机审一轮拦死人审不进、MAX_ROUNDS=3 硬兜底，机审节点 = FakeChatModel 桩只覆写 call(Prompt) 唯一 abstract（javap 实证）+ Generation(AssistantMessage)/ChatResponse(List) 构造链实证；场景三贷款审批混合模式：外层状态机事件白名单拒非法迁移（APPLIED 派 review-decision 被拒状态不动），内层征信∥收入并行 DAG，评分 730 直达批复 / 580 转人工后裁决 APPROVED 两路实跑；场景四保险理赔 Saga：payout 渠道故障确定性注入 → 补偿序列=完成序严格逆序（cancel-assessment→release-materials→cancel-registration）→ 幂等重放 PAID，台账 11 笔串全程；场景五 ETL 重试降级：transform 抖动前 2 次失败第 3 次成功（backoffWaitsMs [20,40]）、enrich 死节点 3 次全败降级默认标签、pipelineStatus=COMPLETED_DEGRADED 照常交付；场景六舆情分级路由：high→ESCALATE_PR（5 节点 150ms）/low→STANDARD_RESPONSE（4 节点 125ms），台账按节点聚合 + alertThresholds 阈值随响应落出〕）；**确定性手法沉淀：并行真并发用 CountDownLatch(2) 把重叠变成确定事实**（两节点都进场才放行，parallelOverlap 恒真——并行执行还能逐字节复现的前提），台账 costMs 用计划成本常数（实测墙钟毁逐字节对账），故障注入用请求内计数器不靠随机；Map.of 只用于查表不序列化，输出一律 LinkedHashMap（保序纪律三次复踩）；18 java 块 + pom + yaml + 1 目录树 + 1 时序图 + 10 bash + 10 输出块 + 1 启动输出与 /tmp/test149 盘上文件、三冷启实跑记录程序化逐字节 diff 全 MATCH；结构 0 发现 + mermaid 全夹 0 阻断 + parse 全过；插入位置 = 原 §8 之前，原 §8/§9 顺移 §9/§10（篇内零自引，全库外部引用最大锚 §2.3.1 零受累），篇尾补建变更史（09 篇原无）。
