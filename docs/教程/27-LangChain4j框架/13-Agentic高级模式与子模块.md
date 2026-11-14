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
| `terminated()` | **false** | 流式传播闸门（本篇 §10 坑位 3） |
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

## 9. 企业级应用场景

前八节讲的是机制；这一节把机制接到六个行业现场——每个场景先用四句话讲清业务，再配一个**自包含 demo**（纯 Java 小工程，照抄即可跑）。六个场景共用一个工程 `test96`（§9.2 一次给全），全部锚定本篇已讲过的机制、零新 API（两个首次登场的辅助类型在首现处给了一行规格）。

> **验证口径（为什么六个场景都能逐字照抄）**：六个场景代码路径里**零真实模型调用、零网络、零 API Key**——岗位要么是 `nonAiAgentBuilder` 纯 Java 函数，要么挂 **stub ChatModel**（覆写 `doChat` 返回预置文本与预置 token 数，12 篇场景五同款技法：1.22.0 的 `ChatModel` 方法全 default，覆写 `doChat` 即拦全部调用）；HITL 的挂起/恢复、Saga 补偿、检查点恢复、白名单校验都是框架纯 Java 原语。预期输出由代码与框架行为决定，可逐字照抄（下文原文均为 /tmp 实跑取证）。stub 的预置文本与 token 数是 demo 代码的一部分，不是编造的模型输出；真实接入模型后，生成文本不可预测，届时改按形态档口径（判据见 03 篇 §7 的两档说明）。

### 9.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 金融与保险 | 支付扣账成功后清算系统崩溃，资金必须"零净变更" | 冲正散在各服务的 catch 块里，漏一路就是资金差错 | §5 `compensateOnError` + `@CompensateFor`（场景一） |
| 金融与保险 | 大额转账挂人工复核，调用线程不能干等审批 | 审批期间线程池被挂满；恢复还要防重做前序步骤 | §3 `SuspendedResponse` 挂起 + 同 memoryId 重调（场景二同型） |
| 金融与保险 | 风控结论随会话状态长期归档，系统升级后要能读回 | 自定义状态类没登记白名单，恢复加载即炸 | §4 `allowDeserializationType` + round-trip 体检（场景四） |
| 电商与零售 | 大促多渠道分发并行扇出，单渠道网关崩溃 | 全量重跑=已完成渠道重复推送，白白再烧一遍 | §4 双 checkpoint + 并行块只补未完成（场景三） |
| 电商与零售 | 整单成功后临时重跑同一批任务对账 | 不知道"再调一次"会不会跳过已完成步骤 | §4 检查点生命周期：成功即清空，再调=全新执行（场景三阶段三） |
| 电商与零售 | 分发任务的检查点文件越积越多 | 活跃会话无人清理，存储被吃穿 | §4.1 `AgenticScopeStore.delete` 收尾清理（场景三收尾） |
| SaaS 与企业服务 | 多 agent 会话成本按租户归因出账 | 只读根节点 token，少算全部子 agent | §6.1 整树求和公式（场景五） |
| SaaS 与企业服务 | 成本仪表盘上线前要核对统计口径 | 根/子节点混加会把账翻倍 | §6.1 先跑两层最小样核对再固化（场景五） |
| SaaS 与企业服务 | 平台要把"哪些步骤过审"做成可审计轨迹 | 审批走旁路系统，编排里没痕迹 | §3 `agentInvocations` 调用史（场景二） |
| 内容与媒体 | 发布流挂主编终审，几小时后才恢复发布 | 挂起占线程、恢复重做已完成步骤 | §3 两种挂起语义与链式恢复（场景二） |
| 内容与媒体 | 内容复盘按分数决定是否进修复岗 | 路由规则散在 conditional 注解里，不可单测 | §2 自定义 Planner 纯 Java 决策（场景六） |
| IT 运维 | 长任务跨进程重启续跑 | 状态在内存里，重启全丢 | §4 PERSISTENT scope + `AgenticScopeStore` SPI（场景三同型） |
| IT 运维 | 网关抖动类故障要求"补跑未完成"而非"全部重来" | 已完成/未完成的边界算不清 | §4.1 `__completedAgents` 完成清单（场景三） |
| 政务与企业内 | 审批留痕要精确到"哪道闸、闸门 ID、批了什么" | 挂起恢复后轨迹散在各系统日志里 | §3 `pendingResponseIds` + `agentInvocations`（场景二） |
| 政务与企业内 | 业务规则驱动的调度，决策不许烧模型钱 | supervisor 每步一次 LLM 决策，成本与不确定性双放大 | §2 自定义 Planner vs §7.1 决策账（场景六同型） |

### 9.2 demo 工程：test96（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（本夹正文惯例形态，非 Boot），逐场景一个 main 类。全部 demo **自包含**：agent 装配、stub 模型、main 都在类内，不引用本篇正文任何类，照抄即可独立运行。

```
test96/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test96/
    ├── Scene01PaymentSaga.java               # 场景一：跨渠道扣账的 Saga 自动冲正（stub 模型·实跑）
    ├── Scene02PublishHITL.java               # 场景二：发布流主编终审挂起与恢复（确定性·实跑）
    ├── Scene03FanoutRecovery.java            # 场景三：多渠道分发的崩溃恢复（确定性·实跑）
    ├── Scene04WhitelistGate.java             # 场景四：序列化白名单部署前体检台（确定性·实跑）
    ├── Scene05TokenLedger.java               # 场景五：AgentMonitor 整树 token 账（stub 模型·实跑）
    └── Scene06RiskGatePlanner.java           # 场景六：自定义 Planner 的可测试闸门（确定性·实跑）
```

pom.xml 全文（坐标与版本与本夹 01 篇 §2 的 BOM 锁版口径逐字一致）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：BOM 锁全家桶版本；jackson-databind 由 agentic 传递引入，无需单列 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test96</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <!-- 保留反射参数实名：@V 缺省参数名依赖它（本夹 03 篇坑位 1 同款） -->
        <maven.compiler.parameters>true</maven.compiler.parameters>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test96.Scene01PaymentSaga</exec.mainClass>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version> <!-- BOM 锁版本：agentic 解析到 beta 线 1.22.0-beta32 -->
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- agentic 本体：本篇主角（Planner/Scope/HITL/补偿/恢复全在这）；依赖面只有主模块一个 -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-agentic</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test96.Scene01PaymentSaga -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test96/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test96.Scene01PaymentSaga
```

环境与输出两句话：`MODEL_API_KEY` 不设也能跑（六个场景代码路径里零模型 HTTP，1.22.0 装配也不校验 Key）；预期输出里的三行 `SLF4J(W)` 是纯 Java 工程没引日志实现的 stderr 无害提示（03 篇 §7.2 同款），出现位置在"首个框架日志器诞生处"、逐场景不同，下文按实跑原文收录；场景三/四恢复加载路径会多打一行 Jackson 对 `DefaultAgenticScope` final 字段反射写入的 `WARNING`（stderr，框架恢复机制的伴生提示，第三行里的 `@哈希` 是 JVM 匿名模块的随机标识、每次运行不同，其余逐字稳定）。

### 9.3 重点场景

#### 场景一：金融支付——跨渠道扣账的 Saga 自动冲正（确定性·实跑）

- **业务现场**：支付平台的扣账流水是两级编排——账务系统先扣账、清算系统再入网清算；清算系统半夜抖动是常态。
- **痛点**：扣了钱清算失败 = 资金差错；冲正逻辑散在各服务的 catch 块里，漏一路就是一次人工对账。
- **落点**：§5 跨 agent 补偿——`compensateOnError(true)` 开关 + 工具类上 `@CompensateFor("ledger_debit")` 登记补偿方法；带补偿的工具调用进 scope 的补偿账本，任一环节失败即逆序冲正。
- **设计要点**：扣账 agent 用 stub 模型发起**真实的**工具调用（工具调用必须真实走过框架，补偿才会登记进账本）；清算 agent 是必炸的纯 Java 函数；验收判据 = 终态余额回到 50000（零净变更）。编排异常被 `AgentInvocationException` 包装，排障走根因链。

```java
// src/main/java/test/test96/Scene01PaymentSaga.java
package test.test96;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景一：金融支付——跨渠道扣账的 Saga 自动冲正。
 * 编排两级：扣账 agent（stub 模型发起真实工具调用）→ 清算 agent（纯 Java，模拟清算系统宕机）。
 * compensateOnError(true) + @CompensateFor 把"扣了账但清算失败"自动回滚成冲正——
 * 任一环节失败 → 逆序执行全部已登记补偿。stub 模型零网络零额度。
 */
public class Scene01PaymentSaga {

    /** 工具入参 record：线格式 JSON 由 Jackson 从 record 生成，不手写字符串 */
    public record DebitArgs(String accountId, long amountCents) {}

    /** 账务台账：内存 Map 模拟核心系统账户余额（单位：分） */
    static final Map<String, Long> LEDGER = new ConcurrentHashMap<>(Map.of("acct-A", 50000L));

    /** 账务工具宿主：debit 是正向操作，undoDebit 是它的补偿方法 */
    public static class LedgerTools {
        @Tool(name = "ledger_debit")
        public long debit(String accountId, long amountCents) {
            LEDGER.put(accountId, LEDGER.get(accountId) - amountCents);
            System.out.println("[落账] 借记 " + accountId + " -" + amountCents
                    + " 分，余额 " + LEDGER.get(accountId));
            return LEDGER.get(accountId);
        }

        // @CompensateFor 指向正向工具名：失败时框架按登记的逆序调用它冲正
        @CompensateFor("ledger_debit")
        public long undoDebit(String accountId, long amountCents) {
            LEDGER.put(accountId, LEDGER.get(accountId) + amountCents);
            System.out.println("[补偿] 冲正 " + accountId + " +" + amountCents
                    + " 分，余额 " + LEDGER.get(accountId));
            return LEDGER.get(accountId);
        }
    }

    /** stub 模型：第 1 轮发工具调用请求（扣账），第 2 轮收尾——零网络零额度 */
    static class DebitStubModel implements ChatModel {
        private static final ObjectMapper JSON = new ObjectMapper();
        private int round = 0;

        @Override
        public ChatResponse doChat(ChatRequest request) {
            round++;
            if (round == 1) {
                try {
                    String args = JSON.writeValueAsString(new DebitArgs("acct-A", 50000L));
                    return ChatResponse.builder()
                            .aiMessage(new AiMessage("", List.of(ToolExecutionRequest.builder()
                                    .id("call-1").name("ledger_debit").arguments(args).build())))
                            .finishReason(FinishReason.TOOL_EXECUTION)
                            .build();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return ChatResponse.builder()
                    .aiMessage(new AiMessage("扣账指令已执行"))
                    .finishReason(FinishReason.STOP)
                    .build();
        }
    }

    /** 扣账 agent 契约：stub 模型 + 账务工具 */
    public interface TellerAgent {
        @Agent(description = "柜台扣账", outputKey = "debit_done")
        @UserMessage("为账户 {{accountId}} 办理 {{amountCents}} 分的借记")
        String debit(@V("accountId") String accountId, @V("amountCents") long amountCents);
    }

    /** 支付工作台：扣账 → 清算，两步串行 */
    public interface PaymentDesk {
        String pay(@V("accountId") String accountId, @V("amountCents") long amountCents,
                   @MemoryId String txId);
    }

    public static void main(String[] args) {
        var teller = AgenticServices.agentBuilder(TellerAgent.class)
                .chatModel(new DebitStubModel())
                .tools(new LedgerTools())
                .build();

        // 清算 agent：纯 Java 函数模拟清算系统不可用——第一步扣账成功，第二步必炸
        var clearing = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    throw new IllegalStateException("清算系统不可用(CLP-503)");
                })
                .name("clearing")
                .outputKey("clear_result")
                .build();

        PaymentDesk desk = AgenticServices.sequenceBuilder(PaymentDesk.class)
                .subAgents(teller, clearing)
                .compensateOnError(true) // Saga 开关：失败即逆序冲正全部已登记补偿
                .build();

        System.out.println("== 支付 tx-1：扣账成功，清算崩溃 ==");
        try {
            desk.pay("acct-A", 50000L, "tx-1");
            System.out.println("支付成功？不应走到这里！");
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            System.out.println("[失败] 根因 " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        System.out.println("[终态] acct-A 余额 = " + LEDGER.get("acct-A") + "（冲正后回到 50000 = 零净变更）");
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 支付 tx-1：扣账成功，清算崩溃 ==
[落账] 借记 acct-A -50000 分，余额 0
[补偿] 冲正 acct-A +50000 分，余额 50000
[失败] 根因 IllegalStateException: 清算系统不可用(CLP-503)
[终态] acct-A 余额 = 50000（冲正后回到 50000 = 零净变更）
```

读法：`[落账]` 在 `[补偿]` 之前 = 补偿只冲"已执行"的；`[失败]` 打的是根因不是编排包装异常 = 排障时要拆 `AgentInvocationException` 的 cause 链；终态余额 = 初始值 = 这笔支付的净变更为零，Saga 的验收判据就这一行。这是教程 11 夹"分布式一致性"主题在编排层的最小可用形态——不需要消息中间件、不需要事务管理器，补偿账本由框架挂在 scope 上。

#### 场景二：内容平台——发布流的主编终审挂起与恢复（确定性·实跑）

- **业务现场**：内容发布流三步串行：预审（程序）→ 主编终审（人）→ 发布（程序）；主编不是程序，终审可能几小时后才批。
- **痛点**：审批期间调用线程不能挂着等（线程池会被挂满）；恢复续跑不能重做已完成的预审；memoryId 错一个字就找不回检查点（§10 坑位 1）。
- **落点**：§3 第二种挂起语义——`responseProvider` 返回 `SuspendedResponse` → checkpoint 后释放线程；恢复 = `completePendingResponse` + **同参数同 memoryId** 重新调用根方法，planner 从检查点续跑。
- **设计要点**：根方法返回 `ResultWithAgenticScope<String>` 才拿得到挂起态与 scope；`new SuspendedResponse<>(...)` 的构造参数是 **responseId**（自选的业务闸门名，审批时按它定位）；恢复判据 = editor 执行计数仍是 1；调用史里 HITL 审稿 agent 的默认名是 `askUser`（`HumanInTheLoop` 的方法名），审批轨迹靠它认领。

```java
// src/main/java/test/test96/Scene02PublishHITL.java
package test.test96;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 场景二：内容平台——发布流的主编终审挂起与恢复。
 * 三步串行：预审（纯 Java）→ 主编终审（HITL 挂起）→ 发布。第一次调用挂起释放线程；
 * 人工批准后 completePendingResponse + 同参数同 memoryId 重调，从检查点续跑——
 * 预审不重做（编辑计数仍是 1）。恢复的铁律：memoryId 错一个字 = 全新临时 scope = 检查点丢失。
 */
public class Scene02PublishHITL {

    /** 发布工作台：返回 ResultWithAgenticScope 才能拿到挂起态与链式恢复 */
    public interface PublishDesk {
        ResultWithAgenticScope<String> publish(@V("doc") String doc, @MemoryId String sessionId);
    }

    public static void main(String[] args) {
        AtomicInteger editorRuns = new AtomicInteger();

        // 预审 agent：纯 Java 函数，把预审结论写进 scope
        var editor = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    editorRuns.incrementAndGet();
                    String doc = scope.readState("doc", "");
                    scope.writeState("reviewed", doc + "(预审通过)");
                    return "OK";
                })
                .name("editor")
                .outputKey("edit_result")
                .build();

        // HITL 审稿：responseProvider 返回 SuspendedResponse → 挂起整个系统
        // 构造参数是 responseId——自选的业务闸门名，审批时按它完成
        HumanInTheLoop review = AgenticServices.humanInTheLoopBuilder()
                .description("主编终审")
                .responseProvider(scope -> new SuspendedResponse<>("chief-editor-gate"))
                .outputKey("approval")
                .build();

        // 发布 agent：挂在 HITL 之后，恢复续跑时才执行
        var publisher = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    String approval = String.valueOf(scope.readState("approval", ""));
                    String reviewed = String.valueOf(scope.readState("reviewed", ""));
                    scope.writeState("published", reviewed + "(审批=" + approval + ")");
                    return "published";
                })
                .name("publisher")
                .outputKey("publish_result")
                .build();

        PublishDesk desk = AgenticServices.sequenceBuilder(PublishDesk.class)
                .subAgents(editor, review, publisher)
                .output(scope -> String.valueOf(scope.readState("published", "")))
                .build();

        System.out.println("== 第一次调用：预审完成，挂在主编终审 ==");
        ResultWithAgenticScope<String> r1 = desk.publish("年报初稿", "doc-77");
        System.out.println("suspended=" + r1.suspended());
        System.out.println("pendingResponseIds=" + r1.agenticScope().pendingResponseIds());
        System.out.println("editor 已执行次数 = " + editorRuns.get());

        System.out.println("== 人工批准：complete + 同参数同 memoryId 重调 ==");
        r1.agenticScope().completePendingResponse("批准发布");
        ResultWithAgenticScope<String> r2 = desk.publish("年报初稿", "doc-77");
        System.out.println("suspended=" + r2.suspended());
        System.out.println("result=" + r2.result());
        System.out.println("editor 已执行次数 = " + editorRuns.get() + "（恢复后仍为 1 = 已完成步骤没重做）");
        System.out.println("全程步骤轨迹：");
        r2.agenticScope().agentInvocations()
                .forEach(i -> System.out.println("  - " + i.agentName()));
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 第一次调用：预审完成，挂在主编终审 ==
suspended=true
pendingResponseIds=[chief-editor-gate]
editor 已执行次数 = 1
== 人工批准：complete + 同参数同 memoryId 重调 ==
suspended=false
result=年报初稿(预审通过)(审批=批准发布)
editor 已执行次数 = 1（恢复后仍为 1 = 已完成步骤没重做）
全程步骤轨迹：
  - editor
  - askUser
  - publisher
```

读法：`pendingResponseIds` 打的是自选的闸门名 `chief-editor-gate`——审批系统的待办列表就用它做业务键；`editor 已执行次数` 前后都是 1，是"续跑不重做"的实证（多道审批闸门串成的链式恢复见 §3，本场景是最简单闸）；轨迹里的 `askUser` 是 HITL 审稿在调用史中的默认名，审计留痕要按它过滤审批步骤。

#### 场景三：电商大促——多渠道分发的崩溃恢复（确定性·实跑）

- **业务现场**：大促的分发任务把商品并行扇出到 app/小程序两渠道；小程序网关抖动崩溃；运维重启进程后要接着跑，不能整批重来（app 渠道已推完，重推=重复触达）。
- **痛点**：重启后哪些渠道已完成算不清；全量重跑既烧钱又可能重复推送；任务完成后检查点文件没人清。
- **落点**：§4 双 checkpoint——scope 状态走 `AgenticScopeStore`（PERSISTENT scope），计划位置走 planner 的 `__completedAgents` 完成清单；并行块崩溃后只补未完成分支（§4.1）。
- **设计要点**：`AgenticScopePersister.INSTANCE.setStore(store)` 一行接上持久化；"进程重启"在本 demo 里 = 重新 build 一套系统实例（store 是同一份）——恢复语义与真跨进程完全一致；三阶段对照把 §4 的两条恢复纪律都钉死：崩溃恢复只补未完成、**成功后检查点清空、再调 = 全新执行**（本次 /tmp 实证补强的口径：planner 检查点在整单成功后从 scope 摘除，复用 memoryId 的第二次调用是新任务不是续跑）。

```java
// src/main/java/test/test96/Scene03FanoutRecovery.java
package test.test96;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 场景三：电商大促——多渠道分发的崩溃恢复（双 checkpoint）。
 * 并行扇出 app/web 两渠道：web 渠道首次必崩。配 PERSISTENT scope 后，
 * "进程重启"（新系统实例 + 同一 store）恢复时只补未完成的 web 渠道、已完成的 app 不重跑；
 * 而整单成功后的再次调用是全新执行（planner 检查点在成功完成后清空）。
 */
public class Scene03FanoutRecovery {

    /** 内存 store：save 时走框架序列化器落 JSON——真实检查点的最小形态 */
    static class CheckpointStore implements AgenticScopeStore {
        // AgenticScopeKey 是 record（agentId + memoryId），自带 equals/hashCode，可直接当 map 键
        final Map<AgenticScopeKey, String> blob = new HashMap<>();
        @Override public boolean save(AgenticScopeKey key, DefaultAgenticScope scope) {
            blob.put(key, AgenticScopeSerializer.toJson(scope));
            return true;
        }
        @Override public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            String json = blob.get(key);
            return json == null ? Optional.empty() : Optional.of(AgenticScopeSerializer.fromJson(json));
        }
        @Override public boolean delete(AgenticScopeKey key) {
            return blob.remove(key) != null;
        }
        @Override public Set<AgenticScopeKey> getAllKeys() {
            return Set.copyOf(blob.keySet());
        }
    }

    /** 分发工作台：两渠道并行扇出 */
    public interface DispatchDesk {
        String dispatch(@V("item") String item, @MemoryId String batchId);
    }

    public static void main(String[] args) {
        CheckpointStore store = new CheckpointStore();
        AgenticScopePersister.INSTANCE.setStore(store);

        AtomicInteger appRuns = new AtomicInteger();
        AtomicInteger webRuns = new AtomicInteger();

        System.out.println("== 阶段一：首次分发，web 渠道崩溃 ==");
        DispatchDesk desk1 = buildDesk(appRuns, webRuns);
        try {
            desk1.dispatch("iPhone 17", "batch-9");
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            System.out.println("[异常] " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        System.out.println("[小结] appRuns=" + appRuns.get() + " webRuns=" + webRuns.get()
                + " 检查点=" + store.blob.size() + " 份");

        System.out.println("== 阶段二：进程重启（新系统实例 + 同 store），恢复 ==");
        DispatchDesk desk2 = buildDesk(appRuns, webRuns);
        String r2 = desk2.dispatch("iPhone 17", "batch-9");
        System.out.println("r2=" + r2);
        System.out.println("[小结] appRuns=" + appRuns.get() + " webRuns=" + webRuns.get()
                + "（app 未重跑 = 只补未完成的 web 渠道）");

        System.out.println("== 阶段三：整单成功后同 memoryId 再调一次 ==");
        String r3 = desk2.dispatch("iPhone 17", "batch-9");
        System.out.println("r3=" + r3);
        System.out.println("[小结] appRuns=" + appRuns.get() + " webRuns=" + webRuns.get()
                + "（双双 +1 = 全新执行：成功后检查点清空，再调不跳步）");

        System.out.println("== 收尾：任务完成即 delete 清理检查点 ==");
        store.getAllKeys().forEach(k -> {
            store.delete(k);
            System.out.println("已清理: " + k);
        });
    }

    /** 每次构建都是"一个新进程里的系统"——agent 是新实例，store 是同一份 */
    static DispatchDesk buildDesk(AtomicInteger appRuns, AtomicInteger webRuns) {
        var appChannel = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    appRuns.incrementAndGet();
                    scope.writeState("app_done", "ok");
                    return "ok";
                })
                .name("appChannel")
                .outputKey("app_result")
                .build();

        var webChannel = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    if (webRuns.incrementAndGet() == 1) {
                        throw new IllegalStateException("小程序网关崩溃(GW-500)");
                    }
                    scope.writeState("web_done", "ok");
                    return "ok";
                })
                .name("webChannel")
                .outputKey("web_result")
                .build();

        return AgenticServices.parallelBuilder(DispatchDesk.class)
                .subAgents(appChannel, webChannel)
                .output(scope -> "done")
                .build();
    }
}
```

预期输出（**确定性·实跑原文**；连跑 5 遍三阶段计数逐字一致——并行失败路径等全部支路落定后才抛，"app 完成 + web 崩"的崩溃形态是确定的）：

```text
== 阶段一：首次分发，web 渠道崩溃 ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
[异常] IllegalStateException: 小程序网关崩溃(GW-500)
[小结] appRuns=1 webRuns=1 检查点=1 份
== 阶段二：进程重启（新系统实例 + 同 store），恢复 ==
WARNING: Final field state in class dev.langchain4j.agentic.scope.DefaultAgenticScope has been mutated reflectively by class com.fasterxml.jackson.databind.deser.impl.FieldProperty in unnamed module @7e8095eb (file:/Volumes/data/software/maven/repository/com/fasterxml/jackson/core/jackson-databind/2.22.1/jackson-databind-2.22.1.jar)
WARNING: Use --enable-final-field-mutation=ALL-UNNAMED to avoid a warning
WARNING: Mutating final fields will be blocked in a future release unless final field mutation is enabled
r2=done
[小结] appRuns=1 webRuns=2（app 未重跑 = 只补未完成的 web 渠道）
== 阶段三：整单成功后同 memoryId 再调一次 ==
r3=done
[小结] appRuns=2 webRuns=3（双双 +1 = 全新执行：成功后检查点清空，再调不跳步）
== 收尾：任务完成即 delete 清理检查点 ==
已清理: AgenticScopeKey[agentId=test.test96.Scene03FanoutRecovery$DispatchDesk, memoryId=batch-9]
```

读法三段：阶段一的 `webRuns=1` 是"进了但崩了"，检查点已有 1 份（scope 在 PERSISTENT 注册时即落一份）；阶段二 `appRuns` 不变、`webRuns` 加一 = §4.1 的"扇出 10 路、挂 1 路，恢复成本是 1/10 不是全量"的实证；阶段三双双加一 = **memoryId 复用的第二次调用是全新执行**——想要"跳过已完成"的效果，靠的是崩溃后的检查点，不是成功后的记忆。收尾的 `delete` 是 §4.1 生命周期纪律：`AgenticScopeStore` 没有任何内置实现与 TTL，清理完全由你负责。

#### 场景四：合规归档——序列化白名单部署前体检台（确定性·实跑）

- **业务现场**：归档服务把风控结论（自定义 record）写进会话状态长期保存；系统升级重启后按 memoryId 恢复加载。
- **痛点**：§4 的红线——白名单是"读时才炸"的运行期炸弹：写检查点时无校验，恢复加载时才被拒；拖到上线后第一次恢复才爆，排障在凌晨。
- **落点**：§4 `AgenticScopeSerializer.allowDeserializationType(Class)`；部署前用真实 scope 数据做一次 round-trip——本场景就是那个体检台的活体。
- **设计要点**：①自定义状态写进 scope 的键**不要与 `outputKey` 同名**（本次 /tmp 实证：agent 跑完后框架会用返回值覆盖同名键，覆盖后自定义类型就不在检查点里了）；②用 `writeStateIfAbsent` 写一个只写一次的标记，恢复续跑时读它 = 读的是**从 JSON 还原的实例**，类型还原才算验证过；③爆炸的真实形态是 Jackson 的 `InvalidTypeIdException`（文案点名 `AllowlistTypeValidator denied resolution`），不是 jar 里的 `UnserializableAgenticScopeException`（那个类包装的是另一条分支，state 值这条路走 Jackson 校验器直接拒绝）。

```java
// src/main/java/test/test96/Scene04WhitelistGate.java
package test.test96;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 场景四：合规归档——序列化白名单的部署前 round-trip 体检台。
 * 业务状态类（风控结论 record）写进 scope 后，JSON 反序列化默认只放行框架自身类型；
 * 白名单是"读时才炸"的运行期炸弹：写时无校验，新实例恢复加载时才被
 * Jackson 的 AllowlistTypeValidator 拒绝。体检台在部署前把这条路径逼出来：
 * 未登记 → 复现爆炸 → 登记 → 恢复加载成功且类型还原（AuditTag 读回即证）。
 */
public class Scene04WhitelistGate {

    /** 业务状态类：风控结论（每次复核都会重写） */
    public record RiskStat(String level, int score) {}

    /** 业务状态类：归档标记（writeStateIfAbsent 只在首次写入——恢复后读回它 = 读的是 JSON 还原的实例） */
    public record AuditTag(String severity, String tag) {}

    /** 内存 store：save 落 JSON（写时无校验），load 反序列化（读时才校验白名单） */
    static class ArchiveStore implements AgenticScopeStore {
        // AgenticScopeKey 是 record（agentId + memoryId），自带 equals/hashCode，可直接当 map 键
        final Map<AgenticScopeKey, String> blob = new HashMap<>();
        String lastJson = "";
        @Override public boolean save(AgenticScopeKey key, DefaultAgenticScope scope) {
            lastJson = AgenticScopeSerializer.toJson(scope);
            blob.put(key, lastJson);
            return true;
        }
        @Override public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            String json = blob.get(key);
            return json == null ? Optional.empty() : Optional.of(AgenticScopeSerializer.fromJson(json));
        }
        @Override public boolean delete(AgenticScopeKey key) {
            return blob.remove(key) != null;
        }
        @Override public Set<AgenticScopeKey> getAllKeys() {
            return Set.copyOf(blob.keySet());
        }
    }

    /** 归档工作台：写风控结论 → 归档（首次必崩，模拟归档服务宕机） */
    public interface ArchiveDesk {
        String archive(@V("case") String caseNo, @MemoryId String batchId);
    }

    public static void main(String[] args) {
        ArchiveStore store = new ArchiveStore();
        AgenticScopePersister.INSTANCE.setStore(store);
        AtomicInteger archiverEntries = new AtomicInteger();

        System.out.println("== 阶段一：写入风控结论，归档崩溃（写时无校验） ==");
        ArchiveDesk desk1 = buildDesk(archiverEntries);
        try {
            desk1.archive("CASE-2026-081", "batch-4");
            System.out.println("归档成功？不应走到这里！");
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            System.out.println("[异常] " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        int at = store.lastJson.indexOf("audit_tag");
        System.out.println("[检查点 JSON 片段] ..." + store.lastJson.substring(at, Math.min(at + 130, store.lastJson.length())) + "...");

        System.out.println("== 阶段二：新实例恢复，白名单未登记——读时才炸 ==");
        ArchiveDesk desk2 = buildDesk(archiverEntries);
        try {
            desk2.archive("CASE-2026-081", "batch-4");
            System.out.println("恢复成功？不应走到这里！");
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            String msg = String.valueOf(root.getMessage()).split(" at \\[Source")[0].strip();
            System.out.println("[爆炸] 根因 " + root.getClass().getName());
            System.out.println("[爆炸] message = " + msg);
        }

        System.out.println("== 阶段三：登记白名单后重建实例——恢复加载成功、类型还原 ==");
        AgenticScopeSerializer.allowDeserializationType(RiskStat.class);
        AgenticScopeSerializer.allowDeserializationType(AuditTag.class);
        ArchiveDesk desk3 = buildDesk(archiverEntries);
        String r = desk3.archive("CASE-2026-081", "batch-4");
        System.out.println("r=" + r);
        Object tag = AgenticScopeAccess.class.cast(desk3)
                .getAgenticScope("batch-4").readState("audit_tag");
        System.out.println("audit_tag 类型 = " + tag.getClass().getName());
        System.out.println("audit_tag 值 = " + tag + "（本次未被重写 = 从检查点 JSON 还原的实例）");
    }

    static ArchiveDesk buildDesk(AtomicInteger archiverEntries) {
        var writer = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    // 写进 scope 的键故意不用 outputKey 名——自定义类型才能真正留在检查点里
                    scope.writeState("risk_stat", new RiskStat("high", 87));
                    // 归档标记只写一次：恢复续跑时 readState 读到的就是 JSON 还原的实例
                    scope.writeStateIfAbsent("audit_tag", new AuditTag("sev-H", "arc-001"));
                    return "ok";
                })
                .name("riskWriter")
                .outputKey("w")
                .build();

        var archiver = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    if (archiverEntries.incrementAndGet() == 1) {
                        throw new IllegalStateException("归档服务宕机(ARC-503)");
                    }
                    return "archived";
                })
                .name("archiver")
                .outputKey("f")
                .build();

        return AgenticServices.sequenceBuilder(ArchiveDesk.class)
                .subAgents(writer, archiver)
                .output(scope -> String.valueOf(scope.readState("f", "")))
                .build();
    }
}
```

> 首现规格两行：`AgenticScopeAccess`（agentic jar 实证）= 工作台代理实现的辅助接口，`getAgenticScope(memoryId)` 按会话号取 scope、`evictAgenticScope(memoryId)` 显式逐出（§10 坑位 5 的"REGISTERED scope 只有显式 evict"用的就是它）；`writeStateIfAbsent` 已在 12 篇规格参考收录（键存在则不写）。

预期输出（**确定性·实跑原文**）：

```text
== 阶段一：写入风控结论，归档崩溃（写时无校验） ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
[异常] IllegalStateException: 归档服务宕机(ARC-503)
[检查点 JSON 片段] ...audit_tag":["test.test96.Scene04WhitelistGate$AuditTag",{"severity":"sev-H","tag":"arc-001"}],"w":"ok","__planner_state_Sequential...
== 阶段二：新实例恢复，白名单未登记——读时才炸 ==
[爆炸] 根因 com.fasterxml.jackson.databind.exc.InvalidTypeIdException
[爆炸] message = Could not resolve type id 'test.test96.Scene04WhitelistGate$AuditTag' as a subtype of `java.lang.Object`: Configured `PolymorphicTypeValidator` (of type `dev.langchain4j.internal.JacksonStateJsonCodec$AllowlistTypeValidator`) denied resolution
== 阶段三：登记白名单后重建实例——恢复加载成功、类型还原 ==
WARNING: Final field state in class dev.langchain4j.agentic.scope.DefaultAgenticScope has been mutated reflectively by class com.fasterxml.jackson.databind.deser.impl.FieldProperty in unnamed module @5e091793 (file:/Volumes/data/software/maven/repository/com/fasterxml/jackson/core/jackson-databind/2.22.1/jackson-databind-2.22.1.jar)
WARNING: Use --enable-final-field-mutation=ALL-UNNAMED to avoid a warning
WARNING: Mutating final fields will be blocked in a future release unless final field mutation is enabled
r=archived
audit_tag 类型 = test.test96.Scene04WhitelistGate$AuditTag
audit_tag 值 = AuditTag[severity=sev-H, tag=arc-001]（本次未被重写 = 从检查点 JSON 还原的实例）
```

读法三段：阶段一的 JSON 片段里 `audit_tag` 是 `["全类名", {...}]` 的带类型标签形态——写进去的就是这个形态，**写时无校验**；阶段二的报错文案点名了拒绝者（`AllowlistTypeValidator`），排障时看到它就该查白名单登记，而不是怀疑数据；阶段三读回的类型是 `Scene04WhitelistGate$AuditTag` 本尊、值是首次写入的那份（`writeStateIfAbsent` 没被重写）——"读时才炸"的三段体检台，直接进部署流水线。另注意片段尾部的 `__planner_state_Sequential`：**顺序编排同样写 planner 检查点**，"双 checkpoint"不是并行块专属。

#### 场景五：成本治理——AgentMonitor 的整树 token 账（确定性·实跑）

- **业务现场**：多 agent 会话的成本要按会话归因出账，成本仪表盘要的是"整棵执行树烧了多少 token"，不是某一个节点的。
- **痛点**：§6.1 的两个口径坑——`tokenUsage()` 只返回本节点不递归聚合，只读根节点会少算全部子 agent；混加父子又可能翻倍。
- **落点**：§6.1 记账公式：会话总 token = Σ(根节点 + 所有 `nestedInvocations` 节点) 的 `tokenUsage`；未完成节点先用 `done()` 守卫再取数。
- **设计要点**：上线前**先跑一个两层最小样核对口径**（本场景就是这个最小样）：两个 stub agent 预置不同的 token 数（120+30 / 80+20），树求和必须等于 250；root 节点（`Sequential`）本身不调模型、token 为空——公式里的"根节点"对它恒贡献 0。

```java
// src/main/java/test/test96/Scene05TokenLedger.java
package test.test96;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.observability.AgentInvocation;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.MonitoredExecution;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

import java.util.List;
import java.util.Optional;

/**
 * 场景五：成本治理——AgentMonitor 的整树 token 账（先核对口径，再固化仪表盘）。
 * 两个 AI agent（stub 模型每次调用固定 120 输入 + 30 输出 token）挂进序列，
 * 监听器接 AgentMonitor，跑完遍历执行树求和。两个口径实证：
 * ① 节点 tokenUsage 只含本节点，整树必须自己遍历 nestedInvocations；
 * ② 求和公式 = Σ(根节点 + 所有嵌套节点)——先跑最小样例核对，防止口径翻倍。
 */
public class Scene05TokenLedger {

    /** stub 模型：固定回复 + 固定 token 账（120 入 + 30 出 = 150/次），零网络零额度 */
    record FixedTokenStub(int input, int output) implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            return ChatResponse.builder()
                    .aiMessage(new AiMessage("（stub 固定回复）"))
                    .tokenUsage(new TokenUsage(input, output))
                    .finishReason(FinishReason.STOP)
                    .build();
        }
    }

    /** 分析 agent 契约 */
    public interface MarketAnalyzer {
        @Agent(description = "行情分析", outputKey = "analysis")
        @UserMessage("分析 {{ticker}} 的近期走势")
        String analyze(@V("ticker") String ticker);
    }

    /** 复核 agent 契约 */
    public interface RiskReviewer {
        @Agent(description = "风险复核", outputKey = "review")
        @UserMessage("对结论 {{analysis}} 做风险复核")
        String review(@V("analysis") String analysis);
    }

    /** 复盘工作台：分析 → 复核 两步串行 */
    public interface ReviewDesk {
        String review(@V("ticker") String ticker, @MemoryId String sessionId);
    }

    public static void main(String[] args) {
        AgentMonitor monitor = new AgentMonitor();

        var analyzer = AgenticServices.agentBuilder(MarketAnalyzer.class)
                .chatModel(new FixedTokenStub(120, 30))
                .build();
        var reviewer = AgenticServices.agentBuilder(RiskReviewer.class)
                .chatModel(new FixedTokenStub(80, 20))
                .build();

        ReviewDesk desk = AgenticServices.sequenceBuilder(ReviewDesk.class)
                .subAgents(analyzer, reviewer)
                .output(scope -> String.valueOf(scope.readState("review", "")))
                .listener(monitor) // 监听器挂在工作台上，收集整棵执行树
                .build();

        String r = desk.review("600519", "ledger-1");
        System.out.println("result=" + r);

        MonitoredExecution exec = monitor.successfulExecutionsFor("ledger-1").get(0);
        AgentInvocation root = exec.topLevelInvocations();
        System.out.println("== 执行树（递归打印） ==");
        printTree(root, "  ");
        System.out.println("== 口径核对 ==");
        long treeSum = sumTree(root);
        System.out.println("树求和（Σ 根+嵌套）= " + treeSum);
        System.out.println("期望值（120+30 + 80+20）= 250");
        System.out.println("口径一致 = " + (treeSum == 250));
    }

    /** 递归打印节点：名称 / 是否完成 / 本节点 token */
    static void printTree(AgentInvocation node, String indent) {
        Optional<TokenUsage> usage = node.done() ? node.tokenUsage() : Optional.empty();
        System.out.println(indent + node.agent().name()
                + " done=" + node.done()
                + " 本节点token=" + usage.map(u -> "in=" + u.inputTokenCount() + " out=" + u.outputTokenCount()
                        + " total=" + u.totalTokenCount()).orElse("未完成不读数"));
        for (AgentInvocation child : node.nestedInvocations()) {
            printTree(child, indent + "  ");
        }
    }

    /** 整树求和：本节点 + 全部嵌套节点（§6.1 记账公式） */
    static long sumTree(AgentInvocation node) {
        long sum = node.done()
                ? node.tokenUsage().map(TokenUsage::totalTokenCount).orElse(0)
                : 0;
        for (AgentInvocation child : node.nestedInvocations()) {
            sum += sumTree(child);
        }
        return sum;
    }
}
```

> 首现规格一行：`MonitoredExecution`（agentic jar 实证）= `AgentMonitor` 里一次执行的记忆单元，`successfulExecutionsFor(memoryId)` 按会话取列表、`topLevelInvocations()` 取树的根节点、`hasError()/error()` 取失败信息——`AgentMonitor` 是 §6 表里的监听器本体，本类型是它对外的查询面。

预期输出（**确定性·实跑原文**；token 数是 stub 预置的 demo 代码，非真实模型计量）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
result=（stub 固定回复）
== 执行树（递归打印） ==
  Sequential done=true 本节点token=未完成不读数
    analyze done=true 本节点token=in=120 out=30 total=150
    review done=true 本节点token=in=80 out=20 total=100
== 口径核对 ==
树求和（Σ 根+嵌套）= 250
期望值（120+30 + 80+20）= 250
口径一致 = true
```

读法：执行树两层的形状就是 §6.1 说的"节点账不是整树账"——`Sequential` 根节点没有自己的 token（`done()` 为 true 但 `tokenUsage` 是空 Optional，本样例用"未完成不读数"同一守卫兜住），子节点各自只报自己那次模型调用；树求和 250 = 期望值，仪表盘的统计口径按这个最小样核对后再固化，防止将来某层实现改成父节点汇总时账目翻倍。

#### 场景六：内容风控——自定义 Planner 的可测试闸门（确定性·实跑）

- **业务现场**：内容复盘流程是"分析 → 按分数决定是否进修复岗 → 收工"；闸门规则（分数线、走哪条路）是业务规则，会被产品反复改。
- **痛点**：conditional builder 的谓词散在装配注解里，闸门逻辑本身不可单测；用 supervisor 又要为每步决策烧一次 LLM（§7.1 决策账）。
- **落点**：§2 Planner SPI——自定义 Planner 实现 `nextAction(PlanningContext)`，决策读 scope（纯 Java）、返回 `call(...)`/`done()` Action；经 `plannerBuilder(Desk.class).planner(Supplier)` 装配（缺失抛 `IllegalArgumentException`）。
- **设计要点**：`init(InitPlanningContext)` 里拿子代理清单（`subagents()` 按装配顺序排列）；Planner **每次调用全新实例**（Supplier 供给），实例字段当步进游标是安全的；两条 memoryId 两条轨迹对照——达标文档 `[analyzer]` 即收工、问题文档 `[analyzer, fixer]` 走修复，闸门行为一眼可断言。

```java
// src/main/java/test/test96/Scene06RiskGatePlanner.java
package test.test96;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;

import java.util.List;

/**
 * 场景六：内容风控——自定义 Planner 的"分析→分数闸门→修复"可测试路由。
 * 路由决策是纯 Java（读 scope 分数、返回 Action），不烧一次模型决策——
 * 比 conditional builder 多的是：闸门逻辑本身可以被单元测试。
 * Planner 每次调用全新实例（Supplier 供给），实例字段当步进游标是安全的。
 */
public class Scene06RiskGatePlanner {

    /** 复盘工作台：planner 驱动，路由逻辑全在 ScoreGatePlanner */
    public interface AuditDesk {
        ResultWithAgenticScope<String> audit(@V("doc") String doc, @MemoryId String sessionId);
    }

    /** 自定义 Planner：第 0 步分析；第 1 步按分数决定收工或修复；之后收工 */
    static class ScoreGatePlanner implements Planner {
        private List<AgentInstance> subAgents;
        private int step = 0;

        @Override
        public void init(InitPlanningContext ctx) {
            this.subAgents = ctx.subagents(); // init 每次调用新实例时注入子代理清单
        }

        @Override
        public Action nextAction(PlanningContext ctx) {
            return switch (step++) {
                case 0 -> call(subAgents.get(0)); // analyzer
                case 1 -> {
                    Integer score = (Integer) ctx.agenticScope().readState("score");
                    yield score >= 8 ? done() : call(subAgents.get(1)); // 闸门：不达标 → 修复
                }
                default -> done();
            };
        }
    }

    public static void main(String[] args) {
        // 分析 agent：按文档关键词打分（纯 Java，零模型调用）
        var analyzer = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    String doc = scope.readState("doc", "");
                    int score = doc.contains("合规") ? 9 : 4;
                    scope.writeState("score", score);
                    return "analyzed";
                })
                .name("analyzer")
                .outputKey("analysis_done")
                .build();

        // 修复 agent：分数拔高到达标线（模拟修订）
        var fixer = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
                    int score = Math.min(9, (Integer) scope.readState("score") + 5);
                    scope.writeState("score", score);
                    scope.writeState("fixed", true);
                    return "fixed";
                })
                .name("fixer")
                .outputKey("fix_done")
                .build();

        AuditDesk desk = AgenticServices.plannerBuilder(AuditDesk.class)
                .planner(ScoreGatePlanner::new) // 必须给，缺失抛 IllegalArgumentException
                .subAgents(analyzer, fixer)
                .output(scope -> "score=" + scope.readState("score")
                        + " fixed=" + scope.readState("fixed", false))
                .build();

        System.out.println("== 复盘一：达标文档（走分析即收工） ==");
        ResultWithAgenticScope<String> r1 = desk.audit("一份合规达标报告", "gate-good");
        System.out.println("r1=" + r1.result());
        System.out.println("步骤轨迹：" + r1.agenticScope().agentInvocations().stream()
                .map(i -> i.agentName()).toList());

        System.out.println("== 复盘二：问题文档（闸门拦截 → 修复 → 收工） ==");
        ResultWithAgenticScope<String> r2 = desk.audit("一份问题报告", "gate-bad");
        System.out.println("r2=" + r2.result());
        System.out.println("步骤轨迹：" + r2.agenticScope().agentInvocations().stream()
                .map(i -> i.agentName()).toList());
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 复盘一：达标文档（走分析即收工） ==
r1=score=9 fixed=false
步骤轨迹：[analyzer]
== 复盘二：问题文档（闸门拦截 → 修复 → 收工） ==
r2=score=9 fixed=true
步骤轨迹：[analyzer, fixer]
```

读法：两条轨迹就是闸门的两组断言用例——`[analyzer]` 与 `[analyzer, fixer]`，闸门规则改成"分数线 7 分"只动 `ScoreGatePlanner` 一个纯 Java 类，单测直接跑 `nextAction`；第二次调用拿到的仍是完整轨迹 = "每次调用全新实例"在真实工作台里的表现（游标没串台）。这也是 §1 "模式即预设"的落点：你这个 Planner 与内置五模式拿到的是同一套引擎能力（scope、Action 循环、调用史）。

❓ 一问自查：为什么这六个场景的预期输出能逐字照抄？（答案：六个场景的代码路径里零真实模型调用——岗位是纯 Java 函数或 stub ChatModel 预置文本，挂起/恢复/补偿/检查点/白名单校验都是框架纯 Java 原语，输出由代码与框架行为决定；仅有的两个不稳定 token 都已注明——`SLF4J(W)` 的出现位置随"首个框架日志器诞生处"漂移，Jackson WARNING 第三行的 JVM 匿名模块哈希每次运行不同，其余逐字稳定。）

## 10. 场景边界与架构师坑位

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

## 11. 规格参考：本篇用到的全部 API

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

## 12. 小结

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

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-agentic 及三子模块 1.22.0-beta32 jar javap + 源码通读；AgentListener 签名漂移、GOAP 归属 patterns 子模块、 terminated() 默认 false 三处为源码级结论）；2026-10-24 深化（补上下文隔离三档、checkpoint 写入/恢复指标、AgentMonitor 节点级 token 口径、子模块调用账与 Debate 默认值；三方矩阵新增依赖数/类数/节奏三行，均为本机 POM 与 jar 实测；修正本篇两处节号引用）；2026-11-14 企业级场景补充（新 §9 企业级应用场景：15 行六行业速查总表 + 6 个重点场景 test96 纯 Java demo 工程〔依赖面 = agentic 本体一项，jackson-databind 传递引入 dependency:tree 复证〕，六场景全部确定性实跑——岗位 nonAiAgentBuilder 纯函数、模型调用走 stub ChatModel 覆写 doChat 预置〔12 篇场景五同款〕、挂起/恢复/补偿/检查点/白名单全为框架纯 Java 原语，零真实模型调用零网络零 API Key，/tmp/test96 六 main 编译全过、stdout 原文逐字入文〔SLF4J stderr 提示 + Jackson final 字段反射 WARNING 如实收录，后者匿名模块哈希注明每次运行不同；场景三连跑 5 遍三阶段计数逐字一致〕；实跑沉淀五条：①恢复语义精确定位〔逐阶段计数器〕——并行块崩溃恢复只补未完成属实、**成功完成后 planner 检查点从 scope 摘除、同 memoryId 再调 = 全新执行**〔§4.1 口径补强，场景三阶段三〕；②白名单爆炸真实形态 = Jackson `InvalidTypeIdException`（文案点名 `AllowlistTypeValidator denied resolution`）而非 jar 内 `UnserializableAgenticScopeException`〔后者包装的是 JsonTypeNotAllowedException 分支，state 值这条路走 Jackson 校验器直接拒绝〕；③**outputKey 在 agent 跑完后用返回值覆盖同名 writeState**——自定义类型落检查点必须避开 outputKey 键名〔场景四设计要点〕；④`SuspendedResponse(String)` 构造参数即 responseId、HITL 审稿 agent 在调用史中默认名 `askUser`〔场景二〕；⑤顺序编排同样写 `__planner_state_Sequential`——双 checkpoint 非并行块专属〔场景四 JSON 片段〕；`AgenticScopeAccess`/`MonitoredExecution` 两辅助类型首现处一行规格；原 §9/§10/§11 顺移为 §10/§11/§12，篇内受累引用 1 处〔Planner 表 terminated 行 §9 坑位 3 → §10 坑位 3〕+ 夹内受累引用 1 处〔12 篇坑位清单 §9 坑位 3 → §10，逐条读语境核实〕，其余外部引用全为篇级或 §8 以前零受累；结构自检与 mermaid audit 0 发现，本节零新增 mermaid）。
