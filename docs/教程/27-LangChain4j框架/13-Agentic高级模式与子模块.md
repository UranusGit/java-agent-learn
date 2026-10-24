# Agentic 高级模式与子模块

> **定位**：本篇下到 agentic 模块的机制层与生态层——`Planner` SPI 为什么能把确定性与自主性统一、HITL 的两种挂起语义、每步 checkpoint 的可恢复机制、跨 agent 的 Saga 补偿、可观测三件套，以及 a2a / mcp / patterns 三个子模块的能力边界；并把上下文隔离、checkpoint 写入量与各模式的模型调用上限算成可校准的账。读者画像：已掌握 12 篇编排用法的架构师。前置阅读：[教程 27-LangChain4j框架/12-Agentic工作流编排]。所有签名以本地 `langchain4j-agentic(-a2a/-mcp/-patterns):1.22.0-beta32` jar javap 与源码实证为准。

## 1. 地图：一个接口统一三个世界

12 篇见过五种工作流与 supervisor，本篇开头把底牌翻开：**它们全部是同一个 `Planner` 接口的实现**——确定性（五模式）、自主（supervisor）、计划性（patterns 子模块的 GOAP/BDI 等）三个世界被一个约 12 个方法的 SPI 统一。这是本模块最大的架构亮点，也是它区别于"硬编码工作流引擎"（步骤写死在框架里）的根本。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 320, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    P["Planner SPI<br/>nextAction → Action"]
    P --> D["确定性极<br/>Sequential / Parallel /<br/>Loop / Conditional Planner"]
    P --> A["自主极<br/>SupervisorPlanner<br/>（LLM 决策）"]
    P --> G["计划极（patterns）<br/>GOAP / P2P / Blackboard /<br/>Voting / Debate / BDI / DecisionRouter"]
    P --> Y["你的 Planner<br/>plannerBuilder().planner(Supplier)"]
    D & A & G & Y --> LOOP["PlannerLoop 引擎<br/>checkpoint / 挂起 / 流式判定"]
```

**先立核心转念**：直觉认为"工作流引擎的模式是框架规定的"，但 agentic 的世界观是"**模式只是 Planner 的预设**"——`Planner` 每步回答一个问题"下一个 Action 是什么"，五模式不过是五种现成答案。任何你能画成状态图的调度策略，都能落成自定义 Planner 拿到全套引擎能力（checkpoint、挂起、并行、流式判定）。口诀：**"模式即预设，计划即接口。"**

## 2. Planner SPI 全貌与自定义

接口全貌（javap 逐字，文档站只列了三分之一）：

| 方法 | 默认 | 说明 |
|---|---|---|
| `nextAction(PlanningContext)` | **抽象（唯一必实现）** | 每步决策：上下文带 scope 与上一次调用记录 |
| `init(InitPlanningContext)` | 空实现 | 每次调用新实例，注入 scope 与子代理清单 |
| `firstAction(ctx)` | 转发 nextAction | 起始步 |
| `call(agents...)` / `noOp()` / `done([result])` / `suspend()` | Action 工厂 | 四态动作（12 篇 §6） |
| `terminated()` | **false** | 流式传播闸门（本篇 §9 坑位 3） |
| `executionState() / restoreExecutionState(Map)` | 空 Map | 可恢复契约（本篇 §4） |
| `topology()` | `SEQUENCE` | 报告用拓扑声明（`AgenticSystemTopology` 八值：SEQUENCE/PARALLEL/LOOP/ROUTER/STAR/…） |
| `as(Class, AgentInstance)` | — | 向 planner 专属视图转型（Loop/Conditional 用） |

自定义案例——一个"分析后按分数路由"的最小 Planner（比 conditional builder 多的是：路由逻辑是纯 Java 可测试的）：

```java
// LangChain4j 1.22.0-beta32：自定义 Planner 最小样
public class ScoreGatePlanner implements Planner {
    private int step = 0;

    @Override
    public Action nextAction(PlanningContext ctx) {
        return switch (step++) {
            case 0 -> call(analyzer);                       // 第一步：分析 agent
            case 1 -> scoreOk(ctx) ? done() : call(fixer);  // 第二步：分数达标收工，否则修复
            default -> done();
        };
    }

    private boolean scoreOk(PlanningContext ctx) {
        Object score = ctx.agenticScope().readState("score");  // scope 即黑板：纯 Java 读分数
        return score instanceof Integer i && i >= 8;
    }
}
// 装配：AgenticServices.plannerBuilder(Desk.class).planner(ScoreGatePlanner::new)
//        .subAgents(analyzer, fixer).build()   —— planner 必须给，缺失抛 IllegalArgumentException
```

这个骨架演示了全部要点：决策读 scope、返回 Action、实例字段当游标（**每次调用全新实例**，所以字段安全）。要参与可恢复就把游标写进 `executionState()` 并在 `restoreExecutionState` 读回——Loop/Sequential/Supervisor 等内置 Planner 都实现了这对方法。

### 2.1 上下文隔离：共享、摘要、独立三档

多 agent 最容易出的问题不是调度，是**上下文串味**：所有 agent 把同一份 scope 和全部历史当上下文，既贵又容易互相污染。LangChain4j 给了三档隔离，按"谁能看见什么"选：

| 档位 | 机制（javap 实证） | 谁看见什么 | token 成本 | 典型场景 |
|---|---|---|---|---|
| 共享 scope | 同一根调用下所有子 agent 绑定同一个 `AgenticScope` | 所有 agent 的输入/输出都可被后续 agent 读取 | **只有显式注入提示词的部分计费**；scope 本身不自动进 prompt | 流水线中后步依赖前步结果 |
| 摘要上下文 | `@Agent(summarizedContext="a,b")` / `AgentBuilder.summarizedContext(String...)` | 只把指定 agent 的输出摘要进上下文 | 比全量历史低一个量级 | 长链路、只关心上文结论 |
| 独立 scope | 不同 `memoryId` 或不同根调用 | 各自一份 scope，互不可见 | 各自付各自的输入 | 租户隔离、并行子任务 |

还有一个常被忽略的中间形态：`AgentBuilder.context(Function<AgenticScope,String>)`——**每步现算一段上下文**，而不是把整个 scope 倒给模型。它和 `systemMessageProvider` 同属"运行时按状态生成提示词"的思路，适合"只摘当前任务需要的三个变量"这种精细控制。

三条边界：① **隔离的是 prompt 上下文，不是 Java 对象**——同一 scope 里的 agent 仍能 `readState` 任意键，想真正隔离就换 memoryId/换根调用；② 跨进程 A2A 子 agent **拿不到 Java scope**，上下文只能通过 `inputKeys` 显式传参、输出按 `outputKey` 回写（§7）；③ 摘要不是免费的——`Context.createSummarizer(ChatModel)` 要求传入 ChatModel（javap 实证，模型摘要），框架用 `CachedSummarizer` 缓存结果，但首次/失效后的摘要仍是一次 LLM 调用，链路越长越要把摘要成本算进预算。

## 3. HITL：两种挂起语义与链式恢复

人审的载体是 `humanInTheLoopBuilder()`（编程式）或 `@HumanInTheLoop` static 方法（声明式），本质是一个特殊的"审稿 agent"。关键设计是**两种等待语义**（responseProvider 的返回类型决定）：

| 返回类型 | 语义 | 线程 |
|---|---|---|
| 普通值 | 同步审批（provider 内部直接决定） | 阻塞在 agent 调用里 |
| `PendingResponse<T>` | **阻塞等待**：内部 `CompletableFuture`，别处 `complete()` 解锁 | 挂调用线程 |
| `SuspendedResponse<T>` | **挂起整个系统**：checkpoint → 释放线程 →（推荐）返回挂起态结果或抛 `AgenticSystemSuspendedException` | 释放 |

推荐姿势是方法返回 `ResultWithAgenticScope<T>`——挂起不抛异常而是返回 `suspended()==true` 的结果对象，避免异常控制流；它还自带**链式恢复**：`result.completePendingResponse(value)` 返回新的结果对象（内部惰性重跑原方法），多道审批闸门自然串联。恢复的唯一姿势：`scope.completePendingResponse(id, value)` 后**用同参数、同 memoryId 重新调用根方法**——planner 从 checkpoint 续跑，不会重做已完成步骤。**带错 memoryId 会造出全新临时 scope，checkpoint 找不回**——这是 HITL 第一坑。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant C as 调用方
    participant S as 系统根代理
    participant H as HITL 审稿 agent
    participant R as 人工审批

    C->>S: 提交任务（memoryId=m1）
    S->>S: 前序 agent 执行 + checkpoint
    S->>H: 步进到 HITL
    H->>H: checkpoint + 记 PendingResponse
    S-->>C: 返回 suspended=true 的结果（线程已释放）
    C->>R: 展示方案，等待人工裁决
    R-->>C: 批准
    C->>S: completePendingResponse(id, 批准值)<br/>+ 同参数同 memoryId 重调
    S->>S: 读 checkpoint 续跑（不重做已完成步骤）
    S-->>C: 最终结果
```

## 4. 持久化恢复与序列化白名单

可恢复是"状态 + 计划位置"的**双 checkpoint**：scope 状态走 `AgenticScopeStore` SPI（`save/load/delete/getAllKeys`，键 = `(根代理接口全名, memoryId)`），计划位置走 planner 的 `executionState()`（键 `__planner_state_<agentId>`）+ `__completedAgents` 已完成清单——**并行块崩溃后只补跑未完成的 agent**。配 PERSISTENT scope（构建 `AgenticScopeStore` 实现并注册）即得崩溃恢复与长任务跨进程续跑。

序列化侧有一条与本仓库血泪教训同构的防线（CLAUDE.md"多态对象不可直接 JSON 序列化"+"读写两端都验证"）：**JSON 反序列化走白名单**——默认只放行框架自身的几个类型；业务自定义状态类必须先 `AgenticScopeSerializer.allowDeserializationType(Class)` 或 `allowDeserializationPackagePrefix(String)` 登记。**白名单是运行期炸弹：写时无校验、读时才炸**（第二次加载才暴露）——部署前用真实 scope 数据做一次 round-trip 验证。

### 4.1 checkpoint 的写入账与恢复目标

可恢复不是免费的，先算清"每一步写多少"：

```text
每会话持久化字节 ≈ 步数 × 单次快照字节（全量快照语义）
```

举例：20 步任务、每步 scope 序列化 30 KB，则单会话约 **600 KB**；1 万个活跃会话就是 **6 GB**，还不含 planner state。这不是说别用持久化，而是说**存储必须带 TTL 与压缩**，且要按"任务完成后立刻 delete"清理——`AgenticScopeStore` 只给了 `save/load/delete/getAllKeys` 四个方法（javap），**没有任何内置实现**（jar tf 无实现类），生命周期完全由你负责。

两个可恢复指标可以直接写进架构文档：

| 指标 | 定义 | 由什么决定 |
|---|---|---|
| RPO（丢多少） | 最近一次成功 checkpoint 之后的工作 | checkpoint 频率（每步 vs 每 agent） |
| RTO（多久恢复） | 读回 scope + 重放未完成 agent 的时间 | scope 大小 + 未完成 agent 的模型调用时长 |

并行块是这套机制的高光场景：崩溃后 `__completedAgents` 清单让恢复只补**未完成的 agent**，已完成的并行分支不重跑——这直接决定了"扇出 10 路、挂 1 路"时恢复成本是 1/10 而不是全量。反过来，**顺序块没有这个红利**：靠前的 agent 重跑与否取决于它是否已进完成清单，设计长链路时要把"贵且幂等"的步骤尽量前置，或拆成可标记完成的独立 agent。

## 5. 错误处理与跨 agent Saga 补偿

工作流层的错误钩子：`errorHandler(Function<ErrorContext, ErrorRecoveryResult>)`（builder 或 `@ErrorHandler` static 方法，存在 scope 里）。`ErrorRecoveryResult` 三工厂：`throwException()`（默认，往上抛）/ `retry()`（可在 handler 里先 `writeState` 补参再重试）/ `result(Object)`（吞错给兜底值）。`ErrorContext` 带 agentName + scope + 异常，`MissingArgumentException.argumentName()` 可精确定位缺哪个参。

更进一步的 **跨 agent 补偿**是本模块的稀缺能力：`compensateOnError(true)`（agent 级/工作流级都有此开关）+ 工具类上 `@CompensateFor("工具名")` 标补偿方法（04 篇 Saga 的编排级放大）。机制：每次带补偿的工具调用登记进 **scope 的补偿账本**；任一 agent 失败 → 逆序执行全部已登记补偿（best-effort，单条失败仅 WARN 继续）；补偿跨层级聚合（子 agent 失败一路传到父）。这是"Saga 模式进智能体编排"的少见的框架内建范例——教程 11 夹"分布式一致性"主题的最小可用形态。

## 6. 可观测三件套

- **`AgentListener`**（接口，9 个 default 方法）：调用前后/出错/scope 创建销毁/系统挂起/工具执行前后。**文档漂移警告**：官方文档写的 `beforeToolExecution/afterToolExecution` 在 jar 里实际是 `beforeAgentToolExecution(BeforeAgentToolExecution)` / `afterAgentToolExecution(AfterAgentToolExecution)`——照文档抄编译不过（beta32 javap 实证）；`inheritedBySubagents()` 返回 true 时监听器沿父→子继承（去重组合）。数据载体 `AgentResponse` 带 `chatRequest()/chatResponse()` 原始对象——token 计量与审计的抓手；
- **`AgentMonitor`**（自带 `inheritedBySubagents=true` 的现成监听器）：内存树记录起止/时长/tokens/输入输出；`setMaxRetainedSessions(int)` 默认 100 会话超限逐出最老（0 = 只回调不保存）；typed 接口 `extends MonitoredAgent` 后实例上直接取 monitor；
- **`HtmlReportGenerator`**：`generateTopology`（只画拓扑）/ `generateReport`（拓扑+执行）/ `generateExecution`（只画执行），写文件或返回 String 两态——排障与评审的好道具。

观测层的定位要说清：agentic 层是**应用级回调**（Listener/Monitor），没有 Micrometer/OTel 桥接（对照 Spring AI 的 Observation 体系与 14 篇的指标模块）——生产监控建议"底层 ChatModelListener + Micrometer 指标（稳定档）打底，AgentListener 做业务语义增强"。

### 6.1 AgentMonitor 的 token 口径：节点账不是整树账

`AgentMonitor` 的每个节点是 `observability.AgentInvocation`，字段面（javap）：`startTime/finishTime/duration`、`tokenUsage()/totalTokenCount()`、`iterationIndex()`、`nestedInvocations()`、`toolExecutions()`、`inputs()/output()`。两个行为决定了怎么正确记账：

1. **`tokenUsage()` 只返回本节点**——字节码显示它直接取 `this.agentResponse.chatResponse().tokenUsage()`，**不递归聚合子节点**；所以"整棵树的 token"必须自己遍历 `nestedInvocations()` 求和。
2. **节点未完成时读取会抛异常**——`tokenUsage()` 先检查 `done()`，未完成抛 `IllegalStateException("Agent call is not finished yet")`；做实时面板时要用 `done()` 守卫，不能对进行中的节点直接取数。

记账公式：

```text
会话总 token = Σ(根节点 + 所有 nestedInvocations 节点) 的 tokenUsage
```

最容易犯的错是"根节点 + 子节点混加"：若某层实现将来做了父节点汇总，这个公式就会翻倍——所以**先跑一个两层 agent 的最小样例，打印根节点与子节点的 token 数核对一次**，再固化仪表盘口径。另外 `setMaxRetainedSessions(int)` 默认只留 100 个会话（0 = 只回调不保存），内存开销 ≈ 会话数 × 树节点数 × 节点对象；它是排障工具，不是长期指标存储，长期账本仍应写进你的 listener/指标系统。

## 7. 三个子模块：a2a、mcp、patterns

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    SYS["你的 agentic 系统"] --> A2A["agentic-a2a<br/>远程 agent 当本地 sub-agent<br/>（a2a-java SDK 1.4.0）"]
    SYS --> MCP["agentic-mcp<br/>MCP 工具包成非 AI agent<br/>（零 LLM 直执行）"]
    SYS --> PAT["agentic-patterns<br/>7 个预置 Planner<br/>（仅依赖 agentic）"]
    A2A -.多轮/租户/HITL.-> R["远端 A2A server"]
    MCP -.McpClient.-> S["MCP 服务器"]
```

**agentic-a2a**（8 类）：`AgenticServices.a2aBuilder(url[,tenant][,Class])` 把远程 A2A server agent 变成本地 sub-agent，能力描述自动取自 agent card。三个企业特性：**多轮续聊**（`@A2AContextId` 参数 + server 分配的 contextId 自动回写 scope——跨调用带上下文）；**三级租户解析**（card URL 路径 < 注解/builder 静态值 < `@A2ATenantId` 参数动态值，参数值从不回写 scope）；**A2A HITL**（远端任务进入 input-required/auth-required → 客户端存 `SuspendedResponse` 挂起，恢复 = `completePendingResponse` 后原参数重调；standalone 直调则抛 `A2ATaskInterruptedException`——同一事件两种表现，封装层要统一）。注意：**server 侧没有官方 LangChain4j 模块**（a2a-java SDK 自带 server 能力）。

**agentic-mcp**（6 类，依赖 11 篇的 `langchain4j-mcp`）：`McpAgent.builder(mcpClient[, Class])` 把**单个 MCP 工具包成非 AI agent**——工具直执行、零 LLM 参与（与 11 篇 `McpToolProvider` 的差异：Provider 把工具交给 LLM 选，McpAgent 把工具当编排里的确定性步骤）；参数类型可从工具 JSON Schema 自动推导。声明式形态 `@McpClientAgent(toolName=...)` + `@McpClientSupplier` static 方法供 client（缺 supplier 直接 IllegalArgumentException）。

**agentic-patterns**（15 类，仅依赖 agentic 本体）：7 个预置 Planner，经 `plannerBuilder().planner(XxxPlanner::new)` 使用——

| 模式 | 机制一句话 | 关键配置 |
|---|---|---|
| GOAP 目标导向 | 以目标 outputKey 建依赖图求最短 agent 路径（结构无环，可嵌 loop 补足） | 无 |
| P2P 对等 | 输入齐备即触发、变量变化可重触发、静止即终止 | 退出谓词；ChatModel 变体 LLM 提变量 |
| Blackboard 黑板 | 每步只放行一个 agent 写黑板 | `ConflictResolutionStrategy`（声明序/按类型/按名） |
| Voting 投票 | 并行派发收票后聚合（拓扑声明为 STAR） | `VotingStrategy`：majority/average/highest |
| Debate 辩论 | 前 n-1 个辩手并行、最后一个当裁判 | `maxRounds`（默认 3）/ `ConvergenceStrategy` |
| BDI 信念-愿望-意图 | 愿望优先级驱动：满意度→再审议、高优可达→抢占 | `Desire` 列表 + maxInvocations |
| DecisionRouter | 用 02 篇决策模型路由：无阈值取最可能者；有阈值并行激活达标者 | `DecisionModel` + threshold |

### 7.1 子模块与模式的调用账

选子模块/模式前先问"它一次任务要发多少次模型调用"——这张表把上限按 jar 实证的默认值列出来（`C` = 单次子 agent 模型调用成本）：

| 对象 | 模型调用上限 | 关键默认/约束（javap） | 成本直觉 |
|---|---|---|---|
| A2A 远程 agent | 远端 agent 自身的调用（本地不付模型钱） | 多轮续聊靠 contextId；无本地并发上限 | 成本在远端 + 网络 RTT；跨区延迟是主项 |
| `McpAgent` | **0**（工具直执行） | 单个工具包成非 AI agent | 只付工具延迟；适合把 MCP 工具当确定性步骤 |
| Voting | `k`（k 个投票 agent）+ 本地聚合 | `VotingStrategy`：majority/average/highest | 线性于投票人数，聚合不花模型钱 |
| Debate | `≈ maxRounds × n`（n-1 辩手 + 1 裁判） | **默认 maxRounds=3、默认收敛 `unanimous()`、agent 数 <3 直接 `IllegalArgumentException`** | 最贵模式；n=3、3 轮约 9 次调用 |
| Blackboard | 激活次数（每步一个 agent） | `ConflictResolutionStrategy` 默认声明序 | 串行写，无并行加速；成本=激活数 |
| GOAP | 路径长度 × 每 agent 调用 | 规划本身是本地图搜索 | 规划零模型钱，执行按路径 |
| P2P | 变量驱动的重触发次数 | 退出谓词决定终止 | 触发逻辑写不好会反复重跑 |
| BDI | `maxInvocations` 封顶 | `Desire` 优先级 | 用上限兜底，防愿望循环 |
| DecisionRouter | 1 次决策 + 命中分支 | `DecisionModel` + threshold | 路由本身一次调用；阈值低会多分支并行 |

**判据一句话**：确定性优先选 GOAP/Blackboard/DecisionRouter（规划成本低），需要仲裁质量选 Voting/Debate（调用数换可靠性），跨进程协作选 A2A（本地零模型成本、网络与远端成本换隔离）。Debate 的 `unanimous()` 默认收敛意味着"全员同意才停"，最坏会跑满 3 轮——把它当"质量保险"，不要当默认评审器。

## 8. 三方对照与成熟度定位

把 agentic 放进你已有的三方参照系（对照 00 篇）：

| 能力 | LangChain4j agentic（beta32） | Spring AI 2.0 | AgentScope Java 2.0.3 |
|---|---|---|---|
| 确定性编排 | 五 builder + Planner SPI | 无内置（自建/组合） | 内核级子 Agent 编排 |
| LLM 自主编排 | supervisor（卡片协议/策略旋钮） | 无 | planner 委派 |
| 共享状态 | AgenticScope（变量+调用史+对话史） | 无内置 | Session/State |
| HITL | 双语义挂起 + 链式恢复 | ToolCallingManager 装饰器落点 | 一等公民（三态权限+确认流） |
| 持久化恢复 | 状态+计划双 checkpoint | 仅消息持久化 | AgentState 快照级 |
| 生产管控 | 无（权限/沙箱/配额自建） | 生态自建 | Harness 层全内置 |
| 成熟度 | **experimental**（文档已漂移） | 稳定（但无编排层） | GA（2.0.3，生产验证） |
| 核心构件直接编译依赖数（本机 POM 实测） | agentic **1**（仅主模块；主模块另 7） | spring-ai-model **11** | agentscope-core **19** |
| 核心 jar 类数量级（本机 jar 实测） | agentic **199** 类（主模块 224 / core 623） | spring-ai-model **359** 类 | agentscope-core **441** 类 |
| 升级节奏 | beta 线随主仓月更，破坏性变更无承诺 | 稳定线月更 | 2.0.x 语义化版本 |

后三行只用于判断"依赖面与学习面"，不代表能力高低——类少不等于能力弱（agentic 把大量能力留给编排层之外的生态），类多也不等于好用。它们的真实用途是估算：**团队要读多少代码、升级时要回归多大面**。

架构师定位判据：**学机制，agentic 的 Planner/Scope/补偿/HITL 是最好的思想参照系；上生产，要么锁版本+门面层+灰度（接受 beta 风险换轻依赖），要么对照 AgentScope 的 Harness 层补管控**。三者的编排思想互为镜像——学完本篇你已有能力做这个选型（15 篇收官给完整决策树）。

## 9. 场景边界与架构师坑位

**适用场景**：需要人审闸门的业务流（发布审批/下单确认）；长任务崩溃恢复（PERSISTENT scope）；跨 agent 补偿型事务；多智能体拓扑的快速原型（patterns 七模式开箱）。

**不适用场景**：对 API 稳定性零容忍的核心链路（beta 纪律）；需要权限三态/沙箱的全套管控（AgentScope 领地）；高频低延迟路径（supervisor 每步一次 LLM 决策）。

坑位清单：

1. **HITL 恢复必须同 memoryId**：带错 id = 新临时 scope = checkpoint 丢失；
2. **JSON 白名单读时才炸**：部署前 round-trip 验证（§4）；
3. **流式传播隐性规则**：`terminated()` 默认 false——**Loop/Parallel/Supervisor 的 Planner 不覆写它，这三种系统永不透传 TokenStream**；想要端到端流式只能把流式 agent 放 sequence 末位（或自写 Planner 覆写 `terminated()=true`）；
4. **A2A 异常双形态**：standalone 抛异常、系统内返回挂起结果——统一封装；
5. **REGISTERED scope 无 TTL**：常驻内存只有显式 evict——生命周期钩子必备；
6. **监听器签名漂移**：以 jar javap 为准（§6），不照文档抄；
7. **token 账只算根节点**：`totalTokenCount()` 只含本节点（§6.1），整树要遍历 `nestedInvocations` 求和，否则少算子 agent 成本；
8. **Debate 的隐藏门槛**：辩手少于 3 个直接 `IllegalArgumentException`，默认收敛是 `unanimous()`、默认 3 轮——当"质量保险"用，别当默认评审器（§7.1）。

## 10. 规格参考：本篇用到的全部 API

| API | 关键签名/要点 |
|---|---|
| `Planner` | `nextAction` 唯一抽象；`init/firstAction/terminated/executionState/restoreExecutionState/topology/as` 默认；Action 工厂四件 |
| `PlanningContext / InitPlanningContext` | record（scope + 上次调用）/（scope + plannerAgent + 子代理） |
| `AgenticSystemTopology` | AI_AGENT / NON_AI_AGENT / HUMAN_IN_THE_LOOP / SEQUENCE / PARALLEL / LOOP / ROUTER / STAR |
| `humanInTheLoopBuilder()` | `responseProvider(Supplier\|Function<AgenticScope,?>)` / `outputKey`（默认 "response"）/ `async / inputs / listener` |
| `PendingResponse<T> / SuspendedResponse<T>` | 共父 `DeferredResponse`：`responseId/isDone/blockingGet/complete/completeExceptionally` |
| `ResultWithAgenticScope<T>` | `agenticScope()/result()/suspended()` + 链式 `completePendingResponse(value[, id, value])` |
| `AgenticScopeStore` | `save/load/delete/getAllKeys`；键 `(agentId, memoryId)`；SPI 文件或 `AgenticScopePersister.INSTANCE.setStore` |
| `AgenticScopeSerializer` | `allowDeserializationType(Class)` / `allowDeserializationPackagePrefix(String)` |
| `ErrorRecoveryResult` | `throwException() / retry() / result(Object)` |
| `AgentListener`（jar 实名） | 9 方法含 `before/AfterAgentToolExecution`；`inheritedBySubagents()` |
| `AgentMonitor / HtmlReportGenerator` | `setMaxRetainedSessions(默认 100)`；`generateTopology/Report/Execution` |
| `observability.AgentInvocation` | `duration()` / `tokenUsage()`（**仅本节点**，未完成抛 `IllegalStateException`）/ `totalTokenCount()` / `iterationIndex()` / `nestedInvocations()` / `toolExecutions()` |
| `AgentBuilder.context(Function<AgenticScope,String>)` / `summarizedContext(String...)` | 每步现算上下文 / 只摘要指定 agent 输出（§2.1） |
| Debate 默认值 | `maxRounds=3`、`ConvergenceStrategy.unanimous()`、辩手数 <3 抛 `IllegalArgumentException` |
| `a2aBuilder(url[,tenant][,Class])` | `inputKeys/outputKey/async/listener/clientCustomizer/streamingClientListener/tenant` |
| `McpAgent.builder(client[,Class])` | `toolName/inputKeys/outputKey/async/listener` |
| patterns 七 Planner | 见 §7 表 |

## 11. 小结

金句收束：**模式即预设，计划即接口——Planner 一个抽象收编确定性、自主与计划三极；挂起即检查点，审批即重入，补偿即账本。**

合上书自测：

1. Planner 接口的唯一抽象方法是哪个？"每次调用全新实例"对自定义 Planner 意味着什么？
2. `PendingResponse` 与 `SuspendedResponse` 的线程语义差异是什么？推荐的返回类型为什么是 `ResultWithAgenticScope`？
3. 可恢复为什么是"双 checkpoint"？并行块崩溃后补跑的判据是什么？
4. 序列化白名单为什么是"读时才炸"？部署前该做什么验证？
5. 哪三种工作流永不透传流式？机制根因是什么？
6. agentic-mcp 的"MCP 工具当 agent"与 11 篇的"McpToolProvider"分工差异是什么？
7. 三方框架的编排成熟度你怎么排序？什么条件下值得吃 beta 风险？
8. 上下文隔离三档各隔离了什么、没隔离什么？摘要上下文为什么不是免费的？
9. checkpoint 的写入量怎么估？为什么并行块的恢复成本是"未完成分支"而不是全量？
10. `AgentMonitor` 的 token 为什么不能只读根节点？怎么避免父子重复计数？

下一钩子：框架的每个环节都该留下痕迹——下一篇讲可观测、守卫与测试：`ChatModelListener` 四层观测、gen_ai 指标、Guardrails 双向闸门，以及 langchain4j-test 的真实形态。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-agentic 及三子模块 1.22.0-beta32 jar javap + 源码通读；AgentListener 签名漂移、GOAP 归属 patterns 子模块、 terminated() 默认 false 三处为源码级结论）；2026-10-24 深化（补上下文隔离三档、checkpoint 写入/恢复指标、AgentMonitor 节点级 token 口径、子模块调用账与 Debate 默认值；三方矩阵新增依赖数/类数/节奏三行，均为本机 POM 与 jar 实测；修正本篇两处节号引用）。
