# Agentic 工作流编排

> **定位**：本篇进入 beta 线的 `langchain4j-agentic` 模块——`@Agent` 声明、`AgenticScope` 共享状态、顺序/并行/循环/条件四种确定性工作流、supervisor 监工模式，以及这一切底下的 PlannerLoop 执行引擎；最后把编排的成本上限、默认并发执行器和"必须自研的能力"算成一张边界表。读者画像：已完成 03-11 篇、要编排多智能体的架构师。前置阅读：[教程 27-LangChain4j框架/03-AiServices声明式智能体] 与 [教程 27-LangChain4j框架/04-工具调用全解]。所有签名以本地 `langchain4j-agentic:1.22.0-beta32` jar javap 与源码实证为准。**模块整体标 @Experimental**（官方文档原话：整模块视为实验性、未来版本可能变更），生产引入守双轨纪律。

## 1. 地图：一个声明、五个 builder、一个引擎

**先立三个第一印象事实**：① 依赖极浅——`langchain4j-agentic` 编译期只依赖 `langchain4j` 主模块（pom 实证），与 core 1.22.0 同日锁版；② **builder API 就是官方编排 API 本体**——不存在独立的"AgentWorkflow"新 DSL，`workflow/` 包只是五个 builder 的实现层（jar 反证）；③ 一切执行都经 JDK 动态代理——单 agent 是 `AgentInvocationHandler`，工作流是 `PlannerBasedInvocationHandler` 内的 PlannerLoop 循环。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    subgraph decl["声明层"]
        A["@Agent 注解<br/>接口方法即智能体"]
        DN["@SequenceAgent 等<br/>声明式模式注解"]
    end
    subgraph build["装配层"]
        B["AgenticServices 静态工厂<br/>agent/sequence/parallel/loop/<br/>conditional/supervisor/planner Builder"]
    end
    subgraph eng["执行引擎（internal）"]
        C["AgentInvocationHandler<br/>单 agent 代理"]
        D["PlannerBasedInvocationHandler<br/>PlannerLoop 执行循环"]
        E["Planner<br/>Action: call/noOp/done/suspend"]
    end
    subgraph st["状态层"]
        F["AgenticScope<br/>状态 + 调用史 + 对话史"]
        G["AgenticScopeStore SPI<br/>（可选持久化）"]
    end
    decl --> build
    build --> eng
    eng --> st
```

**先立核心转念**：直觉认为"多智能体 = 多个 LLM 互相调用"，但 agentic 的世界观是"**编排是纯 Java 决策，LLM 只是可调用的执行单元**"——五种确定性工作流的调度零 LLM 参与（游标/谓词决定下一步），supervisor 才让 LLM 进决策环。这个分层让"确定性流程"与"自主决策"在同一套 Planner 抽象下统一。口诀：**"调度用 Java，干活用 LLM，决策升级才请模型。"**

## 2. @Agent 声明：一个方法即一个智能体

`@Agent`（`dev.langchain4j.agentic.Agent`）只能标方法，全部九个属性（javap 逐字）：

| 属性 | 默认 | 语义 |
|---|---|---|
| `name` | `""`（取方法名） | 系统内唯一标识（supervisor 按它派工） |
| `value` / `description` | `""` | 能力描述（value 是 description 的别名）；supervisor/路由都读它 |
| `outputKey` | `""` | 结果写入 scope 的变量名 |
| `typedOutputKey` | 无 | 类型化输出键（`TypedKey` 接口，§3） |
| `async` | `false` | 异步执行：立即返回，scope 存延迟结果，被读时才等 |
| `optional` | `false` | 入参缺失时静默跳过（否则抛 `MissingArgumentException`） |
| `compensateOnError` | `false` | 失败时触发跨 agent 补偿（13 篇） |
| `summarizedContext` | `{}` | 声明"我的上下文来自哪些 agent 输出的摘要" |

基础案例——声明一个带工具的 AI agent 并单跑：

```java
// src/main/java/demo/l4j/agentic/SingleAgentDemo.java
package demo.l4j.agentic;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.model.openai.OpenAiChatModel;

public class SingleAgentDemo {

    // 一个"只有一个 @Agent 方法"的接口 = 一个 agent；AgentBuilder 是 AiServices.builder 的超集
    interface StoryWriter {
        @Agent(description = "按主题写一个三句话小故事", outputKey = "story")
        String write(@dev.langchain4j.service.V("topic") String topic);
    }

    public static void main(String[] args) {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        StoryWriter writer = AgenticServices.agentBuilder(StoryWriter.class)
                .chatModel(model)                    // 工具/RAG/守卫/记忆的挂载方法与 AiServices 一致
                .outputKey("story")                  // 输出落 scope 的键（与注解重复时以 builder 为准的语义）
                .build();

        System.out.println(writer.write("一只会编程的猫"));   // standalone 直调可用，但见下文红线
    }
}
```

**✅ 立即验证**：预期输出一个三句话故事。控制台可能有一条 WARN："Improper invocation of a standalone agent outside of an agentic system"——**standalone 直调（不经工作流、无系统上下文）会临时造一个临时 scope**，官方建议单 agent 场景直接用 AiServices（03 篇），agentic 的主场是编排。失败排查：`MissingArgumentException`——参数没 `@V` 且开了 `-parameters` 之外的名字不匹配（`-parameters` 编译标志下 `@V` 可省）。

### 2.1 AgentBuilder 与 AiServices 的规格差集

`AgentBuilder` javap 共 50 个 public 成员（含构造器与 `build`），`AiServices` 是 60 个——两者**不是谁包含谁**：`AgentBuilder` 复刻了 AiServices 的模型/记忆/工具/RAG/守卫/提示词六组装配面，又长出一组 agentic 专属旋钮。差集如下（javap 逐字）：

| AgentBuilder 专属方法 | 语义 | 与注解属性的关系 |
|---|---|---|
| `outputKey(String)` / `outputKey(Class<? extends TypedKey<?>>)` | 结果写 scope 的键 | 覆盖 `@Agent(outputKey/typedOutputKey)` |
| `async(boolean)` | 立即返回、按需取值 | 覆盖 `@Agent(async)` |
| `optional(boolean)` | 入参缺失时跳过 | 覆盖 `@Agent(optional)` |
| `compensateOnError(boolean)` | 失败触发跨 agent 补偿（13 篇） | 覆盖 `@Agent(compensateOnError)` |
| `context(Function<AgenticScope,String>)` | 由 scope 现算一段上下文注入提示词 | 无注解等价物 |
| `summarizedContext(String...)` | 只把指定 agent 的输出摘要进上下文 | 覆盖 `@Agent(summarizedContext)` |
| `defaultKeyValue(k, v)` | scope 缺键时的默认值 | 无注解等价物 |
| `agentInstanceFactory(...)` | 自定义 agent 实例的构造（门面层包装用） | 内部扩展点 |
| `listener(AgentListener)` | 挂业务监听（13 篇 §6） | 无注解等价物 |

判据：**注解负责"这个 agent 是什么"，builder 负责"这次装配怎么接"**——同一接口在多处复用时，用 builder 覆盖而不是复制接口。另注意 `AgentBuilder.chatModel(Function<AgenticScope, ChatModel>)` 这个重载：模型可以**按 scope 动态选**（同 09 篇选路思想在 agent 内的落点），这让"便宜任务用便宜模型"不必再造一层路由网关。

## 3. AgenticScope：多智能体的共享黑板

`AgenticScope` 是编排的灵魂——**变量仓 + 调用史 + 对话史**三合一。核心方法面（javap）：

| 能力 | 方法 | 说明 |
|---|---|---|
| 写/读状态 | `writeState(key, value)` / `readState(key[, 默认值])` | String 键或 `TypedKey` 类型键 |
| 判存/批量 | `hasState(key)` / `writeStates(Map)` / `state()` | — |
| 调用史 | `agentInvocations()` | `AgentInvocation(agentType, agentName, input, output)` 列表 |
| 对话史 | `contextAsConversation(agentNames...)` | 把各 agent 的输入输出拼成对话文本 |
| HITL | `completePendingResponse(id, value)` | 13 篇 |
| 身份 | `memoryId()` | 有 `@MemoryId` 则按 id 分 scope，否则临时 scope |

读写的黑科技是**异步透明**：`async(true)` 的 agent 结果在 scope 里是延迟对象，后续 agent 真正读那个键时才阻塞取值——"发射后不管，按需等待"的并行编排基石。类型化键是防字符串拼错的正解：

```java
// TypedKey：类型化 scope 变量——类名即变量名（可覆写 name()）
class Story implements dev.langchain4j.agentic.scope.TypedKey<String> {}

// 写：@Agent(typedOutputKey = Story.class) 或 scope.writeState(Story.class, text)
// 读：String s = scope.readState(Story.class);  // 零强转
```

scope 的三种存在形态（Kind）：`EPHEMERAL`（无 memoryId，根调用结束即回收）、`REGISTERED`（有 memoryId、常驻内存 registry——**无 TTL**，只有显式 evict）、`PERSISTENT`（配 `AgenticScopeStore` SPI → 每步 checkpoint 落盘，13 篇）。

## 4. 四种确定性工作流与 supervisor

四个 builder + 一个监工，机制与增量方法面：

| builder | 增量方法 | 调度机制（源码级） |
|---|---|---|
| `sequenceBuilder()` | 无（纯公共面） | 游标顺序推进 |
| `parallelBuilder()` | `executor(Executor)` | 一次 call 全量并行，`CompletableFuture` 扇出 |
| `parallelMapperBuilder()` | `executor` + `itemsProvider(String)` | 一个 agent 对集合扇出映射 |
| `loopBuilder()` | `maxIterations(int)` / `exitCondition(谓词[,描述])` / `testExitAtLoopEnd(boolean)` | 每完成一个 agent 判退出条件（默认尽早退省 token；`testExitAtLoopEnd(true)` 强制跑满一圈）；declarative 默认 `maxIterations=10` |
| `conditionalBuilder()` | `subAgents(谓词, agents...)` | 满足谓词的分支**一次 call**（多个满足则并行都跑） |
| `supervisorBuilder()` | 见 §5 | LLM 每步决策派工 |

公共面（全部 builder 继承）：`subAgents(Object...)`、`beforeCall(Consumer<AgenticScope>)`、`output(Function<AgenticScope,Object>)`、`errorHandler(...)`、`name/description/outputKey`、`listener(AgentListener)`。**组合律**：任何模式产出的都是普通 agent，可以再作其他模式的 sub-agent——模式可任意嵌套。

一张图看五种拓扑（同图五格，每格一种调度形状）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 280, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart LR
    subgraph seq["sequence 顺序"]
        s1["A"] --> s2["B"] --> s3["C"]
    end
    subgraph par["parallel 并行"]
        p0["输入"] --> p1["A"]
        p0 --> p2["B"]
    end
    subgraph lp["loop 循环"]
        l1["A"] --> l2{"exitCondition?"}
        l2 -->|"未满足"| l1
        l2 -->|"满足"| l3["出循环"]
    end
    subgraph cond["conditional 条件"]
        c0{"谓词路由"} -->|"p1"| c1["A"]
        c0 -->|"p2"| c2["B"]
    end
    subgraph sup["supervisor 监工"]
        sp0["LLM 监工"] -.派工.-> sp1["A"]
        sp0 -.派工.-> sp2["B"]
        sp0 -.收工.-> sp3["done"]
    end
```

### 4.1 五种拓扑的成本上限公式

调度零 LLM 参与 ≠ 零成本——每个子 agent 背后仍是一次或多次模型调用。上线前先用下面这张表把最坏情况算出来（`Cᵢ` = 第 i 个子 agent 的模型调用成本，`D` = 决策次数）：

| 拓扑 | 模型调用次数上限 | 墙钟时间 | 成本随什么线性增长 |
|---|---|---|---|
| sequence | `Σ Cᵢ` | `Σ Tᵢ` | 子 agent 数（严格串行） |
| parallel | `Σ Cᵢ` | `max(Tᵢ) + 调度开销` | 子 agent 数（token 总额），但时间不叠加 |
| parallelMapper | `n × C`（每个元素一次；并发度只影响墙钟） | `⌈n / 并发度⌉ × T` | 集合大小 n |
| loop | `maxIterations × Σ Cᵢ`（默认 10 圈） | 同比放大 | 迭代上限 × 每圈子 agent 数 |
| conditional | `Σ 命中分支 Cᵢ` | `max(命中分支 Tᵢ)` | **命中分支数**（不是全部分支） |
| supervisor | `D + Σ 被派工 agent 的 Cᵢ`，`D ≤ maxAgentsInvocations` | 决策与执行交替 | 决策次数（默认上限 10） |

三个最容易算错的点：① **loop 的 `testExitAtLoopEnd(false)`（默认）允许在一圈中途提前退**，而 `true` 强制跑满整圈再判——同样的 `maxIterations`，后者最坏多付接近一整圈；② **conditional 是"所有命中分支都跑"**，不是"第一个命中就停"，谓词写宽了成本按命中数线性涨；③ **supervisor 的决策本身是一次完整 LLM 调用**，`maxAgentsInvocations` 默认 10（`SupervisorAgentServiceImpl` 构造器字节码 `bipush 10` 实证），意味着最坏 10 次决策调用 + 全部子 agent 成本（循环计数器每次决策自增、到上限强制 done——`SupervisorPlanner.nextAction` 字节码实证）——这是它比其他拓扑贵一个量级的根因。

### 4.2 并发默认值：虚拟线程从哪来

`parallelBuilder()` 不传 `executor` 时，`PlannerLoop.parallelExecution` 调 `DefaultExecutorProvider.getDefaultExecutor()`（字节码实证）：

- Java 21 环境 → `VirtualThreadUtils.createVirtualThreadExecutor(...)`，即**每个任务一条虚拟线程**；
- 虚拟线程不可用 → 回退到 `ThreadPoolExecutor(0, Integer.MAX_VALUE, 1s, SynchronousQueue)` 的**无界缓存线程池**。

这解释了两件事：① 并行扇出的默认并发度 ≈ 分支数，不需要手调线程池；② **虚拟线程解决的是"线程等待便宜"，不是"CPU 便宜"**——并行分支里若做重计算，仍会争抢载体线程；若并行分支共享一个有锁/有状态的组件（ChatMemory 是典型），虚拟线程只会让竞争更早暴露（所以 12 篇 §7 坑位 3 的 `parallelMapper` 禁记忆不是保守，是必然）。要控并发，显式 `.executor(Executors.newFixedThreadPool(n))`；要观测，自己给 executor 起名并在指标里按名聚合。

经典案例——"写作 → 评审循环"（sequence 内嵌 loop，exitCondition 靠评审分）：

```java
// src/main/java/demo/l4j/agentic/EditorialDemo.java
package demo.l4j.agentic;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.model.openai.OpenAiChatModel;

public class EditorialDemo {

    interface StoryWriter {
        @Agent(description = "按主题写一个三句话故事", outputKey = "story")
        String write(@dev.langchain4j.service.V("topic") String topic);
    }

    interface Editor {
        @Agent(description = "评审故事，score 为 0-10 整数分", outputKey = "score")
        int score(@dev.langchain4j.service.V("story") String story);
    }

    // 组合接口：外层方法即整个系统的入口
    interface EditorialDesk {
        @dev.langchain4j.agentic.declarative.LoopAgent(
                outputKey = "final_story", maxIterations = 3,
                subAgents = {StoryWriter.class, Editor.class})
        @dev.langchain4j.agentic.declarative.ExitCondition(
                description = "评审分达到 8 分即收稿")
        static boolean done(@dev.langchain4j.service.V("score") int score) {
            return score >= 8;                       // 退出条件 = 一个静态方法
        }

        String final_story();                        // 声明式系统的取值出口
    }

    public static void main(String[] args) {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        StoryWriter writer = AgenticServices.agentBuilder(StoryWriter.class).chatModel(model).build();
        Editor editor = AgenticServices.agentBuilder(Editor.class).chatModel(model).build();

        var desk = AgenticServices.sequenceBuilder()  // 演示用：声明式等价见下方说明
                .subAgents(writer, editor)
                .build();
        System.out.println("编排就绪");                // 真实运行见"先猜后验"
    }
}
```

> **💡 提示**：声明式的完整形态是 `AgenticServices.createAgenticSystem(EditorialDesk.class, model)`——装配优先级：接口方法上的模式注解（`@LoopAgent` 等）→ builder 递归实例化子 agent（消费 `@ChatModelSupplier` 等 static 方法注解）。上例为控制篇幅用 builder 等价演示结构，声明式跑法把 `main` 换成 `createAgenticSystem` 一行即可。**先猜后验**：跑前猜一下——`maxIterations=3` 时最多发生几次 LLM 调用？（答案：每圈写+评各一次，最多 6 次模型调用；提前达标更少。）这就是 loop 的成本上限公式。

## 5. Supervisor：把 LLM 请进决策环

`supervisorBuilder()` 让 LLM 当监工：内部有一个隐藏的 PlannerAgent，按 **`{'name','description',[arg: type]}` 卡片格式**列出子 agent（读的就是 `@Agent.description`），每步产出一次结构化决策（调谁、传什么参数）；没有更多调用时返回 `agentName="done"` + 总结。两个策略旋钮（javap 实证枚举）：

- **响应策略 `SupervisorResponseStrategy`**：`LAST`（默认，最后被调 agent 的输出）/ `SUMMARY`（done 总结）/ `SCORED`（内置打分 agent 对"最后输出 vs 总结"评分取高者）；
- **上下文策略 `SupervisorContextStrategy`**：`CHAT_MEMORY`（默认，20 条窗口）/ `SUMMARIZATION`（2 条 + 对话摘要——省 token）/ 两者混合。

两个硬约束：`maxAgentsInvocations(int)` 兜底防失控（declarative 默认 10——**生产必须显式收口**，每步决策都是一次真金白银的 LLM 调用）；`supervisorContext(...)` 给监工注入约束/政策/偏好（构建期与调用期 `@V("supervisorContext")` 双通道，调用期覆盖）。还有防御细节值得知道：LLM 生成的非结构化参数不会被写去覆盖 scope 里已有的结构化状态（类型不兼容则跳过写入）。

### 5.1 监工的决策账：一次任务到底花几次模型调用

supervisor 的成本可以写成一行：

```text
总模型调用 ≈ D + Σ(被派工子 agent 内部的模型调用)
D ≤ maxAgentsInvocations            // 决策计数器到上限即强制 done（默认 10）
```

`D` 的每一次都带上两类输入：**子 agent 卡片**（每张 = name + description + 参数类型，`SupervisorPlanner.toCard` 源码形态）和**监工上下文**（由 `SupervisorContextStrategy` 决定）。三种策略的窗口在 javap 常量里是硬编码的：

| 策略 | 上下文构成 | 决策输入体量 | 适用 |
|---|---|---|---|
| `CHAT_MEMORY`（默认） | 最近 **20** 条对话 | 随轮数增长，10 步后接近窗口上限 | 短任务、需要完整历史 |
| `SUMMARIZATION` | 最近 **2** 条 + 对话摘要 | 近似恒定 | 长任务、成本敏感 |
| `CHAT_MEMORY_AND_SUMMARIZATION` | 2 条 + 摘要 + 20 条窗口的组合 | 最大 | 诊断/复盘，不建议常态 |

于是单次任务的 token 估算式是：

```text
决策侧 ≈ D × (卡片 token + 上下文窗口 token + 决策输出 token)
子 agent 侧 ≈ Σ 各自的输入/输出
```

举例（估算口径）：5 个子 agent、每张卡片约 200 token、窗口 4,000 token、输出 200 token、D=6，则决策侧约 `6 × (1,000 + 4,000 + 200) ≈ 31.2k token`，还没算子 agent 自己。**这就是"supervisor 只适合开放式委派、不适合确定性流水"的量化依据**：确定性流程用 sequence，同样的任务只有子 agent 成本，没有 31k 的决策税。

## 6. 原理速览：PlannerLoop 执行循环

一切工作流的执行都落在 `PlannerBasedInvocationHandler.PlannerLoop`，五个要点（源码逐行核对）：

1. **Action 四态**：Planner 每步返回 `call(agents...)` / `noOp()`（让出，等并行支路）/ `done([result])` / `suspend()`（挂起，13 篇）——单 agent 的 call 串行同线程，多 agent 的 call 自动并行；
2. **决策串行化**：每个 agent 完成后，`nextAction` 决策被 `ReentrantLock` 串行保护（并行支路的回调安全汇入），与未消费 action 做 `composeActions` 合并；
3. **scope 与代理的绑定**：每个 scope 为每个子 agent 实例化一份"绑定该 scope 的代理"——**不靠 ThreadLocal 跨线程传 scope**；`LangChain4jManaged`（core 的 plain ThreadLocal）只在 planner 内部调 LLM 时短暂设置。推论：**Reactor/虚拟线程下不跨线程手持代理直调就安全；但在 EventLoop 上同步调根代理会阻塞**——WebFlux 项目要么包 `boundedElastic`，要么视 agentic 为阻塞域（教程 03 夹 WebFlux 铁律在此的落点）；
4. **checkpoint**：每步决策后 `saveExecutionState()`（键 `__planner_state_<agentId>`）+ scope checkpoint——崩溃恢复只补未完成的 agent（13 篇）；
5. **退出兜底**：循环退出条件 = `done` / `suspend`；scope 里存在未完成挂起响应时强制转 suspend。

## 7. 场景边界与架构师坑位

**适用场景**：确定性多步流水（抽取→分析→汇总）；质量驱动的迭代优化（loop + 评分退出）；专家团评审（parallel + 聚合）；任务多变的开放式委派（supervisor）。

**不适用场景**：单步任务（AiServices 就够，别为编排而编排）；需要生产级管控（权限三态/HITL 确认流/沙箱）的重型多智能体平台——那是 AgentScope Java 的领地（对照见 13 篇 §8）；对 API 稳定性零容忍的场景（beta 线纪律）。另：supervisor 不是通用任务规划器——滥用会双重放大决策成本与不确定性；单智能体能完成的任务，编排是净开销。

坑位清单：

1. **experimental + 已见漂移**：文档与 jar 的监听器签名已对不上（13 篇 §6）——锁死 beta32、自家门面层封装 `AgenticServices` 与 `AgentListener`，升级时重新 javap；
2. **ThreadLocal 与 WebFlux**：见 §6 第 3 条；
3. **并行映射禁 ChatMemory**：`parallelMapperBuilder` 的子 agent 配记忆直接 `AgenticSystemConfigurationException`（同一实例被并发复用，持记忆必串话）；
4. **supervisor 成本面**：每步决策一次 LLM 调用 + `maxAgentsInvocations` 默认偏大——显式收口 + 成本监控（教程 11 夹主题在此的落点）；
5. **REGISTERED scope 无 TTL**：常驻内存只有显式 evict——配生命周期钩子；
6. **流式传播的隐性规则**：Loop/Parallel/Supervisor **永不透传 TokenStream**（机制见 13 篇 §9 坑位 3）。

## 8. 规格参考：本篇用到的全部 API

**`@Agent` 九属性**：见 §2 表。**`AgenticServices` 高频静态工厂**（25 个成员精选）：

| 工厂 | 返回 | 说明 |
|---|---|---|
| `agentBuilder(Class<T>)` | `AgentBuilder<T,...>` | 类型化单 agent（javap 50 个 public 成员，含构造器与 `build`；模型/记忆/工具/RAG/守卫/提示词/agentic 元数据七组） |
| `sequenceBuilder / parallelBuilder / parallelMapperBuilder / loopBuilder / conditionalBuilder` | 各 Service | 四模式 + 映射（公共面 + §4 表增量） |
| `supervisorBuilder(Class<T>)` | `SupervisorAgentService` | 自成一族：chatModel/requestGenerator/contextGenerationStrategy/responseStrategy/maxAgentsInvocations/supervisorContext |
| `plannerBuilder(Class<T>)` | `PlannerBasedService` | `.planner(Supplier<Planner>)` 必填（13 篇） |
| `a2aBuilder(url[,tenant][,Class])` | `A2AClientBuilder` | 13 篇子模块 |
| `createAgenticSystem(Class[,ChatModel][,Configurator])` | `T` | 声明式装配入口 |
| `humanInTheLoopBuilder()` | HITL builder | 13 篇 |
| `nonAiAgentBuilder(Function<AgenticScope,T>)` | NonAiAgentBuilder | 零 LLM 的纯函数步骤（确定性计算/校验） |

**`AgenticScope` 高频方法**：`writeState/readState`（String 与 TypedKey 双形态）、`writeStateIfAbsent`、`hasState`、`state()`、`agentInvocations([name|type])`、`contextAsConversation(...)`、`memoryId()`、`completePendingResponse(...)`、`pendingResponseIds()`。

**各 builder 默认值（javap 实证）**：`LoopAgent.maxIterations=10`；`SupervisorAgentServiceImpl` 的 `maxAgentsInvocations=10`、`contextStrategy=CHAT_MEMORY`、`responseStrategy=LAST`；监工上下文窗口 `CHAT_MEMORY=20` 条、`SUMMARIZATION=2` 条 + 摘要；并行默认执行器 = 虚拟线程（不可用时无界缓存平台线程池）。

## 9. 量化账与能力边界：哪些必须自研

把本篇的默认值与 jar 里的类清单放在一起，agentic 的真实定位就清楚了——它是**编排引擎**，不是**智能体平台**：

| 能力 | 框架内现状（jar 实证） | 生产要补什么 |
|---|---|---|
| 持久化 | 只有 `AgenticScopeStore` SPI，**无任何内置实现**（jar tf 无 store 实现类） | 自写 JDBC/Redis 存储；定义键 `(根代理接口全名, memoryId)` 的清理策略 |
| 指标 | 只有 `AgentListener`/`AgentMonitor` 应用级回调，**无 Micrometer/OTel 桥** | 自建 listener → 指标适配；token 从 `observability.AgentInvocation.tokenUsage()` 取 |
| 配额 | 无 | 门面层按 tenant/memoryId 记账 + 拒绝；supervisor 显式 `maxAgentsInvocations` |
| 权限/沙箱 | 无 | 工具层拦截/审批（18 篇三级权限思路） |
| HITL 界面 | 只有挂起/恢复原语 | 待办列表、超时、审计；恢复必须同 memoryId（13 篇） |
| 追踪传播 | 无自动 traceparent 注入 | 在 agent 调用/工具执行处手工埋点（11 篇 `metaSupplier` 是 MCP 段的参照） |

**决策判据**：上表六项里，若你的项目需要补 **≥3 项**且团队没有平台组，agentic 的"轻依赖"优势会被自研成本吃掉——此时优先 AgentScope（Harness 内置）或 Spring AI + 自建编排。若只需补 1~2 项（常见是持久化 + 指标），agentic 的 Planner 抽象与五工作流仍是性价比最高的原型层。

**三个必设的上限**（缺一个就可能账单失控）：`loop.maxIterations`（默认 10）、`supervisor.maxAgentsInvocations`（默认 10）、以及外层每任务的 token 预算（框架无此概念，必须在门面层加）。三者相乘才是最坏成本：`10 圈 × 10 次决策 × 每次上下文 token`——不设上限的 demo 和生产之间，差的就是这条乘法。

## 10. 小结

金句收束：**调度用 Java，干活用 LLM——确定性工作流与 LLM 监工共享同一个 Planner 引擎，编排的自由度和确定性不再二选一；而持久化、指标、配额这些平台能力，框架留给你自己补。**

合上书自测：

1. "builder API 就是编排 API 本体"反证了什么传言？
2. `@Agent` 的哪三个属性决定它在系统里的"身份卡"？AgentBuilder 又比注解多出哪些装配旋钮？
3. AgenticScope 的异步透明读写是怎么工作的？
4. loop 的成本上限怎么估？`testExitAtLoopEnd` 两种取值的取舍是什么？conditional 为什么可能跑多个分支？
5. supervisor 的卡片协议长什么样？两个策略旋钮各管什么？决策账怎么估？
6. 为什么说"每个 scope 一份代理"规避了 ThreadLocal 的跨线程问题？WebFlux 下的正确姿势是什么？
7. 并行默认执行器是什么？为什么虚拟线程不能解决 ChatMemory 的并发问题？
8. agentic 缺哪六项平台能力？你的项目要补几项、该不该换 AgentScope？

下一钩子：编排能跑了，但崩溃怎么办、人审怎么插、流式何时断——下一篇下到 Planner SPI 层：自定义执行计划、HITL 双语义挂起恢复、每步 checkpoint、跨 agent Saga 补偿，以及 a2a/mcp/patterns 三个子模块。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-agentic 1.22.0-beta32 jar javap + 约 150 个源码文件通读；`AgentWorkflow` 不存在、"并行映射禁 ChatMemory"、声明式默认值三处均为源码级结论）；2026-10-24 深化（补 AgentBuilder 差集、五种拓扑成本上限、`DefaultExecutorProvider` 虚拟线程默认执行器、supervisor 决策账与六项平台能力边界；默认值 10/10/20/2 均为 javap 常量或构造器字节码实证；修正三处跨篇节号引用）。
