# Agentic 工作流编排

> **定位**：本篇进入 beta 线的 `langchain4j-agentic` 模块——`@Agent` 声明、`AgenticScope` 共享状态、顺序/并行/循环/条件四种确定性工作流、supervisor 监工模式，以及这一切底下的 PlannerLoop 执行引擎；最后把编排的成本上限、默认并发执行器和"必须自研的能力"算成一张边界表。读者画像：已完成 03-11 篇、要编排多智能体的架构师。前置阅读：[教程 27-LangChain4j框架/03-AiServices声明式智能体] 与 [教程 27-LangChain4j框架/04-工具调用全解]。所有签名以本地 `langchain4j-agentic:1.22.0-beta32` jar javap 与源码实证为准。**模块整体标 @Experimental**（官方文档原话：整模块视为实验性、未来版本可能变更），生产引入守双轨纪律。

## 1. 地图：一个声明、五个 builder、一个引擎

**先立三个第一印象事实**：① 依赖极浅——`langchain4j-agentic` 编译期只依赖 `langchain4j` 主模块（pom 实证），与 core 1.22.0 同日锁版；② **builder API 就是官方编排 API 本体**——不存在独立的"AgentWorkflow"新 DSL，`workflow/` 包只是五个 builder 的实现层（jar 反证）；③ 一切执行都经 JDK 动态代理——单 agent 是 `AgentInvocationHandler`，工作流是 `PlannerBasedInvocationHandler` 内的 PlannerLoop 循环。

Agentic 模块的四层结构：

| 层 | 组成 |
|----|------|
| **声明层** | `@Agent` 注解（接口方法即智能体）、`@SequenceAgent` 等声明式模式注解 |
| **装配层** | AgenticServices 静态工厂：agent / sequence / parallel / loop / conditional / supervisor / planner 七种 Builder |
| **执行引擎**（internal） | AgentInvocationHandler（单 agent 代理）、PlannerBasedInvocationHandler（PlannerLoop 执行循环）、Planner（Action: call/noOp/done/suspend） |
| **状态层** | AgenticScope（状态 + 调用史 + 对话史）、AgenticScopeStore SPI（可选持久化） |

依赖方向自上而下：注解与 Builder 只是声明，真正干活的是 internal 包里的两个 InvocationHandler 与 Planner；所有执行的可变状态都收口在 AgenticScope——想持久化就挂 Store SPI，不想持久化就是纯内存。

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
                .apiKey(System.getenv("MODEL_API_KEY"))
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
| 对话史 | `contextAsConversation(agentNames...)` | 把各 agent 的输入输出拼成对话文本（实跑实证：只回放经 ChatModel 的 AI 岗位，纯函数岗只在 agentInvocations() 账上——§7.3 场景六） |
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

五种工作流模式的执行形态：

| 模式 | 执行形态 |
|------|---------|
| **sequence 顺序** | A → B → C 依次执行，前一智能体的输出作为后一智能体的输入 |
| **parallel 并行** | 同一输入分发给 A、B 并发执行，结果合并后返回 |
| **loop 循环** | A 执行后检查 exitCondition——未满足回到 A 再来一轮，满足才出循环 |
| **conditional 条件** | 谓词路由：谓词 p1 成立走 A、p2 成立走 B，同一输入不同去向 |
| **supervisor 监工** | LLM 监工动态决定把子任务派给 A 还是 B（虚线派工），子智能体收工后由监工判定 done |

五种形态覆盖了工作流结构空间的五个基向量：顺序（串行依赖）、并行（无依赖分发）、循环（不确定轮次）、条件（不确定路径）、监工（不确定派工）——更复杂的结构都是这五种的组合嵌套。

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

这解释了两件事：① 并行扇出的默认并发度 ≈ 分支数，不需要手调线程池；② **虚拟线程解决的是"线程等待便宜"，不是"CPU 便宜"**——并行分支里若做重计算，仍会争抢载体线程；若并行分支共享一个有锁/有状态的组件（ChatMemory 是典型），虚拟线程只会让竞争更早暴露（所以 12 篇 §8 坑位 3 的 `parallelMapper` 禁记忆不是保守，是必然）。要控并发，显式 `.executor(Executors.newFixedThreadPool(n))`；要观测，自己给 executor 起名并在指标里按名聚合。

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
                .apiKey(System.getenv("MODEL_API_KEY"))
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

## 7. 企业级应用场景

前六节讲的是机制——`@Agent` 把方法声明成智能体、`AgenticScope` 当共享黑板、四种确定性工作流与 supervisor 接管调度。这一节把机制接到六个行业现场：每个场景先用四句话讲清业务，再配一个**自包含 demo**（纯 Java 小工程，照抄即可跑）。六个场景共用一个工程 `test95`（§7.2 一次给全），全部锚定本篇已讲过的机制、零新 API 主张（个别本篇正文没细讲的方法，首现处就地给一行规格）。

> **验证口径（为什么六个场景都能逐字照抄）**：六个场景代码路径里**零真实模型调用、零网络**——岗位是 `nonAiAgentBuilder` 纯 Java 函数，loop 的退出条件与 conditional 的谓词是纯函数，supervisor 的决策模型是 **stub ChatModel**（预置文本，完整代码在场景五/六），`MODEL_API_KEY` 不设也能跑。stub 的预置文本是 demo 代码的一部分（场景五的决策串是 §5 的 `{agentName, arguments}` 协议线格式，等价于"录制好的模型回复"），不是编造的模型输出；真实接入模型后，派工序列与生成文本不可预测，届时改按形态档口径（判据见 03 篇 §7 的两档说明）。预期输出里的三行 `SLF4J(W)` 是纯 Java 工程没引日志实现的 **stderr 无害提示**（03 篇 §7.2 同款），六个场景都在第一条框架代码初始化日志器时打出、故均出现在输出开头，下文按实跑原文收录。

### 7.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 金融与保险 | 信贷审批三级流水：初审定风险→核额定额度→出审批函 | 岗位间传参靠方法调用串死，插一个岗位要改整条链 | §4 sequence + §3 outputKey/readState（场景一） |
| 金融与保险 | 理赔报案：先受理还是先定损要看报案内容，岗位清单还会扩 | 确定性 workflow 写不出"看情况派工" | §5 supervisor + §5.1 决策账（场景五） |
| 金融与保险 | 合规要求"每个智能体谁被谁调过、传了什么回了什么"可回放 | 多智能体散跑，调用史散在各服务日志拼不回来 | §3 agentInvocations / contextAsConversation（场景六） |
| 电商与零售 | 客诉工单按严重度分级：高危单专线催办、普通单标准登记 | if-else 散在业务代码里，加一级要全局搜 | §4 conditional 谓词路由（场景二） |
| 电商与零售 | 大促巡检：库存/价格/评价三路并行扫描后汇总 | 互不依赖的检查排队串行，总耗时是各路之和 | §4 parallel + §4.2 默认执行器（场景四同型） |
| 电商与零售 | 订单履约流水：接单→审单→出库通知逐站交接 | 各站各自落库再互查，状态口径漂移 | §4 sequence（场景一同型） |
| IT 运维 | 一笔可疑交易黑名单/额度/合规三路核查 | 核查项无依赖却排队执行，风控时效打折 | §4 parallel（场景四） |
| IT 运维 | 告警按级别路由：P1 走值班升级链、其余走工单链 | 分支逻辑写死，加级别要改代码 | §4 conditional（场景二同型） |
| 内容与媒体 | 营销文案质检：修到无问题标记才收稿 | 不知道要修几轮，写死轮数要么不够要么空转烧预算 | §4 loop + maxIterations/exitCondition（场景三） |
| 内容与媒体 | 一稿多平台分发后汇总发布台账 | 分发互不依赖却串行执行 | §4 parallel（场景四同型） |
| SaaS 与企业服务 | 平台把多租户任务流水沉淀为可复用编排 | 各租户各写一条流水，口径漂移 | §4 组合律（模式产出可再作 sub-agent） |
| SaaS 与企业服务 | 编排产物要交给下游系统继续处理 | 中间状态散在各方法局部变量里，下游取不到 | §3 scope 落位抽查（场景一同型） |
| SaaS 与企业服务 | supervisor 任务的账单要可控 | 决策每步都是一次 LLM 调用，默认上限偏大 | §5 maxAgentsInvocations + §5.1 决策账（场景五） |
| 政务与企业内 | 审批函等结论性文书要求逐字确定、可过审 | 模型自由生成无法过审 | §4 确定性调度 + nonAiAgentBuilder 纯函数岗（场景一/五） |
| 在线教育 | 作业批改循环：改到评分达标为止 | 改几轮要靠猜，串行改稿浪费轮次 | §4 loop exitCondition（场景三同型） |

### 7.2 demo 工程：test95（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（本夹正文惯例形态，非 Boot），逐场景一个 main 类。全部 demo **自包含**：岗位函数、stub 决策模型、main 都在类内，不引用本篇正文任何类，照抄即可独立运行。依赖只有两件——`langchain4j-agentic`（本篇主角）+ `langchain4j` 主模块（`ChatModel` 抽象与消息家族，stub 决策模型用），正是 §1 说的"依赖极浅"：连 openai 模块都不需要，因为没有真实模型端点要连。

```
test95/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test95/
    ├── Scene01CreditPipeline.java            # 场景一：信贷三级审批流水线（sequence·实跑）
    ├── Scene02TicketTriage.java              # 场景二：客诉工单分级路由（conditional·实跑）
    ├── Scene03CopyPolishLoop.java            # 场景三：文案质检循环（loop·实跑）
    ├── Scene04ParallelInspection.java        # 场景四：可疑交易三路并行巡检（parallel·实跑）
    ├── Scene05ClaimSupervisor.java           # 场景五：理赔报案开放式委派（supervisor·stub·实跑）
    └── Scene06InvocationLedger.java          # 场景六：调用史台账与对话化回放（scope 审计面·实跑）
```

pom.xml 全文（坐标与本夹 01 篇 §2 的 BOM 锁版口径逐字一致；agentic 是 beta 线构件，版本由 BOM 内部属性锁到 1.22.0-beta32）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：坐标与本夹 01 篇 §2 的 BOM 口径逐字一致 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test95</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.release>21</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test95.Scene01CreditPipeline</exec.mainClass>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version> <!-- BOM 锁全家桶版本（01 篇 §2 口径；beta 线由 BOM 内部属性锁到 1.22.0-beta32） -->
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- agentic 编排模块（本篇主角）：@Agent / AgenticScope / 四种工作流 / supervisor -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-agentic</artifactId> <!-- 版本由 BOM 管理（beta 线 1.22.0-beta32） -->
        </dependency>
        <!-- 主模块：ChatModel 抽象与消息家族（stub 决策模型实现 ChatModel 接口用） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test95.Scene01CreditPipeline -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test95/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test95.Scene01CreditPipeline
```

（后五个场景把主类换成 `Scene02TicketTriage` / `Scene03CopyPolishLoop` / `Scene04ParallelInspection` / `Scene05ClaimSupervisor` / `Scene06InvocationLedger`。）

**确定性口径一句话**：六个场景的编排代码路径里零真实模型调用、零网络——`MODEL_API_KEY` 不设也能跑。要让任一场景"接上真模型"，只需把纯函数岗换成 `agentBuilder` AI 岗、把 stub 换回真实 `ChatModel`，编排层代码零改动——这正是本篇"调度用 Java、干活用 LLM"分层的好处：**演示/回归环境跑确定性骨架，生产环境换执行单元**。

### 7.3 重点场景

#### 场景一：金融信贷——三级审批流水线（确定性·实跑）

- **业务现场**：消费贷进件后走三级岗位——初审岗评定风险等级、核额岗按等级核定额度、结论岗出具审批函；岗位由不同团队维护，经常插岗、调序。
- **痛点**：岗位间传参靠方法调用串死，插一个岗位要改前后两处调用代码；中间结果散在各方法局部变量里，编排结束后下游系统取不到。
- **落点**：§4 sequence 游标顺序推进 + §3 AgenticScope 状态交接——岗位只声明"读哪个键、写哪个键"，插岗调序只动 `subAgents(...)` 一行；岗位本体是 `nonAiAgentBuilder` 纯函数（§9 规格表"零 LLM 的纯函数步骤"），审批函逐字确定、过得了审。
- **设计要点**：三把输出键构成接力链（riskLevel → creditLimit → decisionLetter）；入参 `Map` 的键直接写进 scope（application 键被初审岗读到）；编排结束用返回壳抽查 scope 落位——这就是"产物交接下游"的标准形态。

```java
// src/main/java/test/test95/Scene01CreditPipeline.java
package test.test95;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;

import java.util.Map;

/**
 * 场景一：金融信贷——三级审批流水线（sequence 顺序编排，确定性·实跑）。
 * 每个岗位是一个 nonAiAgentBuilder 纯 Java 函数步骤（零 LLM、零网络）：
 * 初审岗定风险等级 → 核额岗按等级定额度 → 结论岗出具审批函。
 * 状态交接全部经 AgenticScope：上一步 outputKey 写入、下一步 readState 读取。
 */
public class Scene01CreditPipeline {

    public static void main(String[] args) {
        // 初审岗：读申请材料（invoke 传入的 Map 写进 scope），产出风险等级
        var triage = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String application = (String) scope.readState("application");
            // 演示级规则：材料含"已有房贷"字样从紧、否则从宽——真实系统这里是模型/规则引擎
            String riskLevel = application.contains("已有房贷") ? "HIGH" : "MEDIUM";
            System.out.println("  [初审岗] 材料受理，评定风险=" + riskLevel);
            return riskLevel;
        }).name("triage").description("初审：评估申请材料风险等级").outputKey("riskLevel").build();

        // 核额岗：读上一步写入的 riskLevel，映射额度
        var quoter = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String riskLevel = (String) scope.readState("riskLevel");
            String limit = switch (riskLevel) { // 等级→额度映射（演示级）
                case "LOW" -> "50000";
                case "MEDIUM" -> "30000";
                default -> "10000";
            };
            System.out.println("  [核额岗] 风险=" + riskLevel + " → 额度=" + limit);
            return limit;
        }).name("quoter").description("核额：按风险等级核定额度").outputKey("creditLimit").build();

        // 结论岗：汇总前两步状态，出具审批函（顺序编排保证它最后跑、读得到前两步的键）
        var decider = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String limit = (String) scope.readState("creditLimit");
            String letter = "审批函：核定额度 " + limit + " 元，即时生效。";
            System.out.println("  [结论岗] " + letter);
            return letter;
        }).name("decider").description("结论：汇总出具审批函").outputKey("decisionLetter").build();

        // sequence 编排：游标按登记顺序推进 triage → quoter → decider
        var pipeline = AgenticServices.sequenceBuilder()
                .subAgents(triage, quoter, decider)
                .output(scope -> scope.readState("decisionLetter")) // 复合 agent 的取值出口
                .build();

        // 入参 Map 的键会写进 scope——与第一个岗位声明的读取键对应
        ResultWithAgenticScope<String> result =
                pipeline.invokeWithAgenticScope(Map.of("application", "张三申请消费贷，月收入两万，已有房贷"));
        System.out.println("== 流水线输出 ==");
        System.out.println(result.result());

        // 台账抽查：scope 里三把键全部落位（编排结束可读，供后续系统对接）
        System.out.println("== scope 落位抽查 ==");
        System.out.println("riskLevel = " + result.agenticScope().readState("riskLevel"));
        System.out.println("creditLimit = " + result.agenticScope().readState("creditLimit"));
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
  [初审岗] 材料受理，评定风险=HIGH
  [核额岗] 风险=HIGH → 额度=10000
  [结论岗] 审批函：核定额度 10000 元，即时生效。
== 流水线输出 ==
审批函：核定额度 10000 元，即时生效。
== scope 落位抽查 ==
riskLevel = HIGH
creditLimit = 10000
```

三个读点：

- **首现一行规格——`invokeWithAgenticScope(Map)` 与 `ResultWithAgenticScope`**：编排 agent 除 `invoke(...)` 外都带这组取值出口（javap 实证），返回壳 `ResultWithAgenticScope<T>` 的 `result()` 取输出、`agenticScope()` 取黑板——编排结束仍可按键读中间状态，供台账与下游对接（§10 量化账"必须自研"的交接形态在这里已经有了落点）；
- 三个岗位互相**不知道彼此存在**：初审岗只写 riskLevel、核额岗只读 riskLevel 写 creditLimit——§3"共享黑板"的实跑形态，插岗 = 改一行 `subAgents` + 声明读写键；
- 台账抽查输出 `riskLevel = HIGH` 印证规则判定的传递链：材料含"已有房贷"→ HIGH → 额度 10000，每一步都是纯函数，链条可单测可回归。

#### 场景二：电商售后——客诉工单分级路由（确定性·实跑）

- **业务现场**：售后工单进来先按严重度分级——高危（化冻/安全类）走催办补发专线、普通走 48 小时标准登记；分级口径由客服运营定，时常调整。
- **痛点**：if-else 分支散在业务代码里，加一级要全局搜；两条分支的处理岗被调用串在一起，"这次到底调了谁"无从核对。
- **落点**：§4 conditional `subAgents(谓词, agents...)`——谓词是 `Predicate<AgenticScope>` 纯函数，路由发生在编排层、零模型参与；命中分支数才计成本（§4.1 表 conditional 行）。
- **设计要点**：`isHigh.negate()` 复用同一条业务判据，两分支判定互斥、永不双跑；同一编排两次 invoke 的 scope 各自独立——调用史按 scope 分账，`agentInvocations().size()` 直接核对路由结果。

```java
// src/main/java/test/test95/Scene02TicketTriage.java
package test.test95;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;

import java.util.Map;
import java.util.function.Predicate;

/**
 * 场景二：电商售后——客诉工单分级路由（conditional 条件编排，确定性·实跑）。
 * 谓词读 scope 里的 severity 决定派给哪个岗：HIGH 走催办补发岗、非 HIGH 走标准登记岗。
 * 同一张工单只命中一个谓词 = 只跑一个分支（§4：命中分支数才计入成本）。
 */
public class Scene02TicketTriage {

    public static void main(String[] args) {
        // 催办补发岗：高危工单的处理动作
        var express = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String ticket = (String) scope.readState("ticket");
            return "催办补发岗处理【" + ticket + "】：已触发补发并同步专线跟进。";
        }).name("express").description("催办补发：高危客诉的紧急处理").outputKey("handling").build();

        // 标准登记岗：普通工单的处理动作
        var standard = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String ticket = (String) scope.readState("ticket");
            return "标准登记岗处理【" + ticket + "】：已建工单，48 小时内回复。";
        }).name("standard").description("标准登记：普通客诉的常规处理").outputKey("handling").build();

        // 谓词分诊：两条规则都挂在同一个复合 agent 上，按 severity 各自判断
        Predicate<AgenticScope> isHigh = scope -> "HIGH".equals(scope.readState("severity"));
        var desk = AgenticServices.conditionalBuilder()
                .subAgents(isHigh, express)                                    // HIGH → 催办补发岗
                .subAgents(isHigh.negate(), standard)                          // 非 HIGH → 标准登记岗
                .output(scope -> scope.readState("handling"))
                .build();

        // 同一编排，两张不同严重度的工单——路由结果不同，处理岗不串线
        ResultWithAgenticScope<String> high =
                desk.invokeWithAgenticScope(Map.of("ticket", "生鲜收到的全是化冻品", "severity", "HIGH"));
        ResultWithAgenticScope<String> low =
                desk.invokeWithAgenticScope(Map.of("ticket", "想改一下收货地址", "severity", "LOW"));

        System.out.println("== 工单一（HIGH） ==");
        System.out.println(high.result());
        System.out.println("== 工单二（LOW） ==");
        System.out.println(low.result());

        // 调用史核对：每个 scope 各自只记录了被路由到的那一个岗位（分支互不污染）
        System.out.println("== 调用史核对 ==");
        System.out.println("HIGH 工单被调岗位数 = " + high.agenticScope().agentInvocations().size());
        System.out.println("LOW 工单被调岗位数 = " + low.agenticScope().agentInvocations().size());
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 工单一（HIGH） ==
催办补发岗处理【生鲜收到的全是化冻品】：已触发补发并同步专线跟进。
== 工单二（LOW） ==
标准登记岗处理【想改一下收货地址】：已建工单，48 小时内回复。
== 调用史核对 ==
HIGH 工单被调岗位数 = 1
LOW 工单被调岗位数 = 1
```

三个读点：

- 两张工单走**同一个 builder** 造出的编排，路由结果不同——conditional 的路由单位是"这次调用的 scope"，不是 builder 装配（对比 09 篇的路由网关：那层选模型，这层选岗位）；
- 两次调用的 `agentInvocations().size()` 都是 1——§4.1"命中分支数才计入成本"的实跑验证：没命中的分支零调用、零成本；
- 分级口径变更只改谓词一处（比如"HIGH"升级为多级枚举）——处理岗与路由逻辑解耦，正是速查表"卡点"列说的那类痛处的解法。

#### 场景三：内容媒体——文案质检循环（确定性·实跑）

- **业务现场**：营销稿件发布前要过质检：语句不通、卖点不清、缺行动号召等问题逐条修复，直到质检干净才收稿。
- **痛点**：不知道要修几轮——写死轮数要么修不完、要么无病空转烧预算；收敛判定散在调用方代码里，每条业务线各判各的。
- **落点**：§4 loop `maxIterations` + `exitCondition`——默认每完成一轮判一次退出条件，达标即刻出循环（尽早退省 token）；`maxIterations` 是钱包闸门，退出条件永不满足也不会无限循环（§4.1 loop 行上限公式）。
- **设计要点**：润色岗每轮把修好的草稿经 `outputKey("draft")` 写回**同一个键**（自我迭代键是 loop 的标准形态）；轮数与问题数对账——`agentInvocations("refiner").size()` 给出真实迭代轮数。

```java
// src/main/java/test/test95/Scene03CopyPolishLoop.java
package test.test95;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;

import java.util.Map;

/**
 * 场景三：内容媒体——文案质检循环（loop 循环编排，确定性·实跑）。
 * 润色岗每轮修掉草稿里的一处【问题】标记并把结果写回同一个键；
 * 退出条件 = 草稿不再含任何【问题】标记（每完成一轮判一次，默认尽早退）；
 * maxIterations(5) 是兜底上限——退出条件永不满足时也不会无限循环烧预算。
 */
public class Scene03CopyPolishLoop {

    public static void main(String[] args) {
        // 润色岗：读 draft → 修掉第一个【问题】标记 → 经 outputKey 写回 draft（自我迭代键）
        var refiner = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String draft = (String) scope.readState("draft");
            int head = draft.indexOf("【问题");
            int tail = draft.indexOf('】', head);                 // 本轮要修掉的标记区间
            String fixed = draft.substring(0, head) + "已润色" + draft.substring(tail + 1);
            System.out.println("  [润色岗] 本轮修复：" + draft.substring(head, tail + 1));
            return fixed;
        }).name("refiner").description("润色：每轮修复草稿中的一处质检问题").outputKey("draft").build();

        // 循环编排：exitCondition 每 完成一轮就判一次——达标即刻出循环（§4 默认尽早退省 token）
        var loop = AgenticServices.loopBuilder()
                .subAgents(refiner)
                .maxIterations(5)                                // 兜底上限：真实场景 = 钱包闸门
                .exitCondition(scope -> !((String) scope.readState("draft")).contains("【问题"))
                .output(scope -> scope.readState("draft"))
                .build();

        // 草稿带 3 处质检标记进入循环——预期恰好跑 3 轮，第 3 轮后判退
        ResultWithAgenticScope<String> result = loop.invokeWithAgenticScope(
                Map.of("draft", "【问题语句不通】新品上架，【问题卖点不清】限时五折，【问题缺行动号召】欢迎选购。"));

        System.out.println("== 收敛后的终稿 ==");
        System.out.println(result.result());
        // 调用史给出迭代轮数——与标记数对账（轮数 = 3，而非 maxIterations 的 5）
        System.out.println("润色岗被调轮数 = " + result.agenticScope().agentInvocations("refiner").size());
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
  [润色岗] 本轮修复：【问题语句不通】
  [润色岗] 本轮修复：【问题卖点不清】
  [润色岗] 本轮修复：【问题缺行动号召】
== 收敛后的终稿 ==
已润色新品上架，已润色限时五折，已润色欢迎选购。
润色岗被调轮数 = 3
```

三个读点：

- 草稿带 3 处标记进循环，`润色岗被调轮数 = 3`——不是 `maxIterations` 的 5：默认"每完成一轮就判、达标即退"（§4 表 loop 行的 `testExitAtLoopEnd(false)` 语义）在这里的实跑形态；
- 润色岗的输出键与输入键同名（draft）——每轮覆盖上轮草稿，scope 里永远只有最新版：对照场景一的"多键接力"，loop 的状态是"原地收敛"；
- 真实系统里润色岗是 AI 岗、质检判据是模型打分——把纯函数换成 `agentBuilder` 岗、退出条件换成"评分 ≥ 8"，骨架零改动（§4 经典案例 EditorialDemo 同型）。

#### 场景四：IT 运维——可疑交易三路并行巡检（确定性·实跑）

- **业务现场**：风控引擎对可疑交易发起三路核查——黑名单比对、额度校验、合规筛查；三路无依赖，都要在秒级风控窗口内完成。
- **痛点**：三路核查排队串行，总耗时是各路之和，风控时效打折；并行之后输出顺序随线程调度漂移，台账没法进审计。
- **落点**：§4 parallel 一次 call 全量扇出（`CompletableFuture`），默认执行器 = 虚拟线程（§4.2）——并发度 ≈ 分支数，无需手调线程池。
- **设计要点**：三路各写独立键（blacklistResult/quotaResult/complianceResult）；**分支内零打印**，台账只在 output 合并函数里按固定顺序读键——输出与线程调度顺序无关，这是并行 demo 保持确定性的纪律。

```java
// src/main/java/test/test95/Scene04ParallelInspection.java
package test.test95;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;

import java.util.Map;

/**
 * 场景四：IT 运维——一笔可疑交易三路并行巡检（parallel 并行编排，确定性·实跑）。
 * 黑名单/额度/合规三路无依赖，parallel 一次 call 全量扇出（默认执行器 = 虚拟线程）；
 * 台账汇总只放在 output 合并函数里按固定顺序读键——分支内零打印，输出与线程调度顺序无关。
 */
public class Scene04ParallelInspection {

    public static void main(String[] args) {
        // 三路巡检岗：各自读交易号，各自写独立的键——互不依赖才适合并行
        var blacklist = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String txn = (String) scope.readState("transaction");
            return txn + ": 黑名单比对通过";
        }).name("blacklist").description("黑名单比对").outputKey("blacklistResult").build();

        var quota = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String txn = (String) scope.readState("transaction");
            return txn + ": 单笔限额内";
        }).name("quota").description("额度校验").outputKey("quotaResult").build();

        var compliance = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String txn = (String) scope.readState("transaction");
            return txn + ": 收款方为境内对公账户，无制裁名单命中";
        }).name("compliance").description("合规筛查").outputKey("complianceResult").build();

        // 并行编排 + 合并出口：所有分支落位后才读键，按固定顺序拼台账
        var inspection = AgenticServices.parallelBuilder()
                .subAgents(blacklist, quota, compliance)
                .output(scope -> "巡检台账[" + scope.readState("blacklistResult")
                        + " | " + scope.readState("quotaResult")
                        + " | " + scope.readState("complianceResult") + "]")
                .build();

        ResultWithAgenticScope<String> result =
                inspection.invokeWithAgenticScope(Map.of("transaction", "TX-2026-0001"));
        System.out.println("== 三路并行巡检完成 ==");
        System.out.println(result.result());
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 三路并行巡检完成 ==
巡检台账[TX-2026-0001: 黑名单比对通过 | TX-2026-0001: 单笔限额内 | TX-2026-0001: 收款方为境内对公账户，无制裁名单命中]
```

两个读点：

- 台账行序固定为黑名单 | 额度 | 合规——**合并顺序由 output 函数的读键顺序决定，与三路谁先跑完无关**：并行编排的输出要进审计，就用这个"分支不打印、出口处按序拼装"的形态（对照 03 篇场景六的"按 Future 逐路取"，同一纪律的两个框架落点）；
- 三路互不依赖、各写各的键，正中 §4.2 的并行判据——若某路要共享带锁/带状态的组件（ChatMemory 是典型），虚拟线程只会让竞争更早暴露，那时才需要显式 `.executor(...)` 收口。

#### 场景五：保险理赔——报案受理的开放式委派（确定性·实跑）

- **业务现场**：客户报案进来，下一步派谁要看报案内容——车险先受理再定损、健康险可能直接进医疗审核；岗位清单还在扩。
- **痛点**：确定性 workflow 写不出"看情况派工"；而监工每步决策都是一次真实 LLM 调用，成本与行为都不可预测，演示/回归环境没法稳定复现。
- **落点**：§5 supervisor `supervisorBuilder()`——监工按 `{agentName, arguments}` 协议逐步决策派工；demo 用 **stub ChatModel** 把决策替换成预置序列（派受理 → 派定损 → done），岗位本体仍是纯函数——整条链路零真实模型、零网络，输出全由预置决策决定。
- **设计要点**：`maxAgentsInvocations(3)` 显式收口（默认 10 偏大，§5 硬约束）；`responseStrategy(SUMMARY)` 取 done 总结为对外口径（默认 LAST 取最后被调岗位的输出）；决策账 D 直接从 stub 计数器读出——§5.1 公式 `D + Σ子 agent` 在"子 agent 全纯函数"时收敛为 D。

```java
// src/main/java/test/test95/Scene05ClaimSupervisor.java
package test.test95;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.util.List;

/**
 * 场景五：保险理赔——报案受理的开放式委派（supervisor 监工模式，stub 决策·确定性实跑）。
 * 监工每步做一次"决策调用"（LLM 输出 {agentName, arguments} 结构化决策），本 demo 用
 * stub ChatModel 返回预置决策 JSON：第一步派受理岗、第二步派定损岗、第三步 done 总结。
 * 岗位本身仍是纯 Java 函数——整条链路零真实模型调用、零网络，输出全由预置决策决定。
 */
public class Scene05ClaimSupervisor {

    /** stub 决策模型：按调用次序吐预置决策 JSON（PlannerAgent 的返回类型是 AgentInvocation POJO） */
    static class CannedDecisionModel implements ChatModel {
        private final List<String> cannedReplies; // 预置决策序列
        private int cursor = 0;                   // 决策计数器 = §5.1 决策账的 D

        CannedDecisionModel(List<String> cannedReplies) {
            this.cannedReplies = cannedReplies;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            // 忽略请求内容，按次序返回预置决策——真实系统这里才是真模型
            String reply = cannedReplies.get(Math.min(cursor, cannedReplies.size() - 1));
            cursor++;
            return ChatResponse.builder().aiMessage(new AiMessage(reply)).build();
        }

        int decisions() {
            return cursor; // 决策次数：成本核算 §5.1 总模型调用 ≈ D + Σ子 agent（子 agent 全 nonAI = 0）
        }
    }

    public static void main(String[] args) {
        // 受理岗：监工派工后执行——读 scope 里的报案原文，登记报案
        var intake = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String request = (String) scope.readState("request", "");
            System.out.println("  [受理岗] 报案已登记：" + request);
            return "报案已受理，生成理赔号 L-2026-0001";
        }).name("intake").description("受理：登记客户报案并生成理赔号").outputKey("intakeResult").build();

        // 定损岗：读受理岗写入的结论，给出定损意见
        var assess = AgenticServices.nonAiAgentBuilder((AgenticScope scope) -> {
            String intakeResult = (String) scope.readState("intakeResult", "");
            System.out.println("  [定损岗] 依据「" + intakeResult + "」完成定损");
            return "定损完成：风挡玻璃属玻璃单独破碎险责，预估赔付 2,800 元";
        }).name("assess").description("定损：评估损失并给出赔付意见").outputKey("assessResult").build();

        // 监工：预置决策 = 派受理 → 派定损 → done 总结；显式收口 maxAgentsInvocations（§5 硬约束）
        var supervisorModel = new CannedDecisionModel(List.of(
                "{\"agentName\": \"intake\", \"arguments\": {}}",
                "{\"agentName\": \"assess\", \"arguments\": {}}",
                "{\"agentName\": \"done\", \"arguments\": {\"response\": \"理赔流程完成：已受理（L-2026-0001）并定损，预估赔付 2,800 元。\"}}"));
        var supervisor = AgenticServices.supervisorBuilder()
                .chatModel(supervisorModel)
                .subAgents(intake, assess)
                .maxAgentsInvocations(3)                     // 决策上限显式收口——默认 10 偏大
                .responseStrategy(SupervisorResponseStrategy.SUMMARY) // 取 done 总结为最终输出（默认 LAST）
                .build();

        System.out.println("== 监工派工过程 ==");
        String finalOutput = supervisor.invoke("客户报案：行驶中飞石击碎前风挡，申请理赔");
        System.out.println("== 最终输出（SUMMARY=done 总结） ==");
        System.out.println(finalOutput);
        System.out.println("== 决策账 ==");
        System.out.println("监工决策调用次数 D = " + supervisorModel.decisions()
                + "（子 agent 全为纯函数，模型调用 0 次）");
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 监工派工过程 ==
  [受理岗] 报案已登记：客户报案：行驶中飞石击碎前风挡，申请理赔
  [定损岗] 依据「报案已受理，生成理赔号 L-2026-0001」完成定损
== 最终输出（SUMMARY=done 总结） ==
理赔流程完成：已受理（L-2026-0001）并定损，预估赔付 2,800 元。
== 决策账 ==
监工决策调用次数 D = 3（子 agent 全为纯函数，模型调用 0 次）
```

三个读点：

- **stub 的唯一必改点是 `doChat(ChatRequest)`**（首现一行规格：1.22.0 的 `ChatModel` 方法面全 default，`doChat` 默认体直接抛 `Not implemented`——覆写它即接管全部同步决策调用）；预置决策串是 §5 的协议线格式（与 curl 命令里的 JSON 字面量同地位，不是应用代码的数据结构），真实系统换回真模型即可、编排代码零改动；
- 决策账实跑读数 `D = 3`：派受理、派定损、done 各一次决策——对账 §5.1 估算式，子 agent 全为纯函数 ⇒ Σ = 0，总模型调用恰为 D；`maxAgentsInvocations(3)` 与任务步数一致，多一步派工就会被强制 done（上限闸门的兜底语义）；
- **LAST 与 SUMMARY 的差别本例可直接对比**：最后被调岗位是定损岗（输出"定损完成：预估赔付 2,800 元"），SUMMARY 取的是 done 总结（"理赔流程完成：已受理并定损…"）——对外口径选哪个策略是产品决策：给客户的结论用 SUMMARY，给内部工序流转载荷用 LAST。

#### 场景六：金融合规——调用史台账与对话化回放（确定性·实跑）

- **业务现场**：合规审计要求多智能体系统可回放：每个智能体谁被调过、传了什么、回了什么，逐笔入审计底稿；AI 岗位还要能以"对话体"呈报给非技术审计员。
- **痛点**：多智能体散跑，调用记录散在各服务日志里，格式不一、拼不回一次完整编排；AI 岗位的"问了什么、答了什么"与纯函数岗的"算了什么"混在一起分不清。
- **落点**：§3 AgenticScope 的两个审计出口——`agentInvocations()`（调用史，两类岗位都在账）与 `contextAsConversation(...)`（对话化回放）；合规抽查两动作 `hasState` 判存 + `readState` 取值。
- **设计要点**：审查岗是挂 stub ChatModel 的 AI agent（`agentBuilder` + `@Agent` 方法，结论文本预置）——与纯函数岗同编排对照，恰好验证"两个审计出口记的岗位集合不同"；岗位名以 `@Agent` 方法名（check）为准，不是接口名。

```java
// src/main/java/test/test95/Scene06InvocationLedger.java
package test.test95;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.V;

import java.util.Map;

/**
 * 场景六：金融合规——多智能体调用史台账（AgenticScope 审计面，确定性·实跑）。
 * 合规要求"每个智能体谁被谁调过、传了什么、回了什么"可回放——scope 的两个审计出口：
 * agentInvocations()（调用史：两类岗位都记）与 contextAsConversation(...)（对话化回放：只记 AI 岗位）。
 * 审查岗是挂 stub ChatModel 的 AI agent（回固定结论文本，零网络零费用），与纯函数岗形成对照。
 */
public class Scene06InvocationLedger {

    /**
     * 合规审查契约：AI agent——参数经 @V 从 scope 绑定，结论文本由 stub 固定返回。
     * 两个易踩点（实跑取证）：① 嵌套接口必须 public——引擎经反射 invoke 方法，
     * 包私有的在调用期抛 IllegalAccessException；② @V 只绑定模板变量、不提供消息模板，
     * 没有 @UserMessage 调用期抛 "The method 'check' does not have a user message defined."。
     */
    public interface ComplianceChecker {
        @Agent(description = "合规审查：给出放行或转人工结论")
        @dev.langchain4j.service.UserMessage("审查以下申请要素并给出结论：{{profile}}")
        String check(@V("profile") String profile);
    }

    /** stub 审查模型：忽略请求、回预置结论文本（真实系统这里才是模型） */
    static class CannedVerdictModel implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            return ChatResponse.builder()
                    .aiMessage(new AiMessage("结论：要素齐备，抽样通过，进入自动审批"))
                    .build();
        }
    }

    public static void main(String[] args) {
        // 资料收集岗：纯函数步骤——从申请里摘出要素
        var collector = AgenticServices.nonAiAgentBuilder(scope -> {
            String application = (String) scope.readState("application");
            String profile = "申请人=" + application.substring(0, application.indexOf('，'))
                    + "，月收入=" + application.substring(application.indexOf("月收入") + 3);
            return profile;
        }).name("collector").description("资料收集：摘录申请要素").outputKey("profile").build();

        // 合规审查岗：AI agent——profile 经 @V 从 scope 注入，回复来自 stub
        var checker = AgenticServices.agentBuilder(ComplianceChecker.class)
                .chatModel(new CannedVerdictModel())
                .outputKey("verdict")
                .build();

        var flow = AgenticServices.sequenceBuilder()
                .subAgents(collector, checker)
                .output(scope -> scope.readState("verdict"))
                .build();

        ResultWithAgenticScope<String> result =
                flow.invokeWithAgenticScope(Map.of("application", "李四，月收入三万，已有房贷"));

        System.out.println("== 流程结论 ==");
        System.out.println(result.result());

        // 审计出口一：调用史逐条回放——纯函数岗与 AI 岗都在账上（record 字段：agentType/agentName/agentId/input/output）
        System.out.println("== 调用史台账（agentInvocations） ==");
        int line = 1;
        for (AgentInvocation inv : result.agenticScope().agentInvocations()) {
            System.out.println("第 " + line + " 笔 | 岗位=" + inv.agentName()
                    + " | 入参=" + inv.input() + " | 产出=" + inv.output());
            line++;
        }

        // 审计出口二：对话化回放——把指定岗位的输入输出拼成对话文本，直接进审计底稿
        // 注意：岗位名 = @Agent 方法名（check，非接口名）；对话史只记 AI 岗位（纯函数岗 collector 不在回放里）
        System.out.println("== 对话化回放（contextAsConversation） ==");
        System.out.println(result.agenticScope().contextAsConversation("collector", "check"));

        // 审计抽查：hasState 判存 + readState 取值（合规抽检的两个标准动作）
        System.out.println("== 抽查 ==");
        System.out.println("hasState(profile) = " + result.agenticScope().hasState("profile"));
        System.out.println("verdict = " + result.agenticScope().readState("verdict"));
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
== 流程结论 ==
结论：要素齐备，抽样通过，进入自动审批
== 调用史台账（agentInvocations） ==
第 1 笔 | 岗位=collector | 入参={} | 产出=申请人=李四，月收入=三万，已有房贷
第 2 笔 | 岗位=check | 入参={profile=申请人=李四，月收入=三万，已有房贷} | 产出=结论：要素齐备，抽样通过，进入自动审批
== 对话化回放（contextAsConversation） ==
User: "审查以下申请要素并给出结论：申请人=李四，月收入=三万，已有房贷"
check agent: "结论：要素齐备，抽样通过，进入自动审批"

== 抽查 ==
hasState(profile) = true
verdict = 结论：要素齐备，抽样通过，进入自动审批
```

四个读点：

- **两个审计出口的分工（实跑实证）**：`agentInvocations()` 两笔都在账——纯函数岗 collector 的入参快照是 `{}`（非 AI 岗没有 `@V` 声明的入参，它的"输入"在 scope 键上、不在调用参数里），AI 岗 check 的入参是 `{profile=…}`；而 `contextAsConversation("collector", "check")` 只回放出 check——DefaultAgenticScope 字节码实证：对话史只由 UserMessage/AiMessage 组成，纯函数岗不在 context 列表里（§3 表"对话史"行已按此补准）；
- **嵌套契约接口必须 `public`**：引擎经反射 invoke 方法，包私有的**编译期不报错、调用期抛 IllegalAccessException**（本夹 03 篇的契约接口同理——接口嵌在类里时忘写 public，炸点在运行期且 IDE 无提示）；
- `@UserMessage` 首现一行规格：消息模板注解（模板变量体系见 03 篇 §3），AI agent 方法没有它则调用期抛 `The method 'check' does not have a user message defined.`——`@V` 只绑定模板变量、不提供消息模板（实跑取证，报错文案逐字）；
- 审计底稿的取材顺序：调用史（agentInvocations）进"逐笔账"，对话化回放（contextAsConversation）进"呈报体"，`hasState`/`readState` 做抽检复核——三个出口各管一段，合规台账一次编排便齐了。

❓ 一问自查：为什么六个场景的预期输出都能逐字照抄？真实接入模型后，哪两处会最先"变脸"？（答案：确定性来自"调度与决策全在 Java"——岗位方法体、谓词、退出条件都是纯函数，supervisor 的决策被 stub 拦截；真实接入后最先变脸的是**场景五的派工序列与 done 总结**（决策内容随模型波动）和**场景六的审查结论**（AI 岗位生成文本不可预测）——届时预期输出只能写结构形态、以实际返回为准。）

## 8. 场景边界与架构师坑位

**适用场景**：确定性多步流水（抽取→分析→汇总）；质量驱动的迭代优化（loop + 评分退出）；专家团评审（parallel + 聚合）；任务多变的开放式委派（supervisor）。

**不适用场景**：单步任务（AiServices 就够，别为编排而编排）；需要生产级管控（权限三态/HITL 确认流/沙箱）的重型多智能体平台——那是 AgentScope Java 的领地（对照见 13 篇 §8）；对 API 稳定性零容忍的场景（beta 线纪律）。另：supervisor 不是通用任务规划器——滥用会双重放大决策成本与不确定性；单智能体能完成的任务，编排是净开销。

坑位清单：

1. **experimental + 已见漂移**：文档与 jar 的监听器签名已对不上（13 篇 §6）——锁死 beta32、自家门面层封装 `AgenticServices` 与 `AgentListener`，升级时重新 javap；
2. **ThreadLocal 与 WebFlux**：见 §6 第 3 条；
3. **并行映射禁 ChatMemory**：`parallelMapperBuilder` 的子 agent 配记忆直接 `AgenticSystemConfigurationException`（同一实例被并发复用，持记忆必串话）；
4. **supervisor 成本面**：每步决策一次 LLM 调用 + `maxAgentsInvocations` 默认偏大——显式收口 + 成本监控（教程 11 夹主题在此的落点）；
5. **REGISTERED scope 无 TTL**：常驻内存只有显式 evict——配生命周期钩子；
6. **流式传播的隐性规则**：Loop/Parallel/Supervisor **永不透传 TokenStream**（机制见 13 篇 §10 坑位 3）。

## 9. 规格参考：本篇用到的全部 API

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

## 10. 量化账与能力边界：哪些必须自研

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

## 11. 小结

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

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-agentic 1.22.0-beta32 jar javap + 约 150 个源码文件通读；`AgentWorkflow` 不存在、"并行映射禁 ChatMemory"、声明式默认值三处均为源码级结论）；2026-10-24 深化（补 AgentBuilder 差集、五种拓扑成本上限、`DefaultExecutorProvider` 虚拟线程默认执行器、supervisor 决策账与六项平台能力边界；默认值 10/10/20/2 均为 javap 常量或构造器字节码实证；修正三处跨篇节号引用）；2026-11-14 企业级场景补充（新 §7 企业级应用场景：15 行六行业速查总表 + 6 个重点场景 test95 纯 Java demo 工程，六个场景全部确定性实跑——岗位 nonAiAgentBuilder 纯函数、谓词/退出条件纯函数、supervisor 决策 stub ChatModel 预置，零真实模型调用零网络零 API Key，/tmp/test95 六 main 编译全过、stdout 原文逐字入文〔含 SLF4J stderr 提示如实收录〕；实证沉淀：contextAsConversation 只回放 AI 岗位〔DefaultAgenticScope 字节码实证，§3 表按此补准〕、嵌套契约接口须 public〔调用期反射 IllegalAccessException〕、@V 不带 @UserMessage 调用期抛错文案逐字、stub ChatModel 唯一必改点 doChat〔default 兜底抛 Not implemented〕、ResultWithAgenticScope result()/agenticScope() 双出口；原 §7-§10 顺移为 §8-§11，篇内唯一受累引用 §4.2「12 篇 §7 坑位 3」改 §8，夹内他篇对本篇引用全篇级或 §6 零受累，全库外部引用零 § 锚命中）。
