# Agentic 工作流编排

> **定位**：本篇进入 beta 线的 `langchain4j-agentic` 模块——`@Agent` 声明、`AgenticScope` 共享状态、顺序/并行/循环/条件四种确定性工作流、supervisor 监工模式，以及这一切底下的 PlannerLoop 执行引擎。读者画像：已完成 03-11 篇、要编排多智能体的架构师。前置阅读：[教程 27-LangChain4j框架/03-AiServices声明式智能体] 与 [教程 27-LangChain4j框架/04-工具调用全解]。所有签名以本地 `langchain4j-agentic:1.22.0-beta32` jar javap 与源码实证为准。**模块整体标 @Experimental**（官方文档原话：整模块视为实验性、未来版本可能变更），生产引入守双轨纪律。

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

## 6. 原理速览：PlannerLoop 执行循环

一切工作流的执行都落在 `PlannerBasedInvocationHandler.PlannerLoop`，五个要点（源码逐行核对）：

1. **Action 四态**：Planner 每步返回 `call(agents...)` / `noOp()`（让出，等并行支路）/ `done([result])` / `suspend()`（挂起，13 篇）——单 agent 的 call 串行同线程，多 agent 的 call 自动并行；
2. **决策串行化**：每个 agent 完成后，`nextAction` 决策被 `ReentrantLock` 串行保护（并行支路的回调安全汇入），与未消费 action 做 `composeActions` 合并；
3. **scope 与代理的绑定**：每个 scope 为每个子 agent 实例化一份"绑定该 scope 的代理"——**不靠 ThreadLocal 跨线程传 scope**；`LangChain4jManaged`（core 的 plain ThreadLocal）只在 planner 内部调 LLM 时短暂设置。推论：**Reactor/虚拟线程下不跨线程手持代理直调就安全；但在 EventLoop 上同步调根代理会阻塞**——WebFlux 项目要么包 `boundedElastic`，要么视 agentic 为阻塞域（教程 03 夹 WebFlux 铁律在此的落点）；
4. **checkpoint**：每步决策后 `saveExecutionState()`（键 `__planner_state_<agentId>`）+ scope checkpoint——崩溃恢复只补未完成的 agent（13 篇）；
5. **退出兜底**：循环退出条件 = `done` / `suspend`；scope 里存在未完成挂起响应时强制转 suspend。

## 7. 场景边界与架构师坑位

**适用场景**：确定性多步流水（抽取→分析→汇总）；质量驱动的迭代优化（loop + 评分退出）；专家团评审（parallel + 聚合）；任务多变的开放式委派（supervisor）。

**不适用场景**：单步任务（AiServices 就够，别为编排而编排）；需要生产级管控（权限三态/HITL 确认流/沙箱）的重型多智能体平台——那是 AgentScope Java 的领地（对照见 13 篇 §9）；对 API 稳定性零容忍的场景（beta 线纪律）。

坑位清单：

1. **experimental + 已见漂移**：文档与 jar 的监听器签名已对不上（13 篇 §3）——锁死 beta32、自家门面层封装 `AgenticServices` 与 `AgentListener`，升级时重新 javap；
2. **ThreadLocal 与 WebFlux**：见 §6 第 3 条；
3. **并行映射禁 ChatMemory**：`parallelMapperBuilder` 的子 agent 配记忆直接 `AgenticSystemConfigurationException`（同一实例被并发复用，持记忆必串话）；
4. **supervisor 成本面**：每步决策一次 LLM 调用 + `maxAgentsInvocations` 默认偏大——显式收口 + 成本监控（教程 11 夹主题在此的落点）；
5. **REGISTERED scope 无 TTL**：常驻内存只有显式 evict——配生命周期钩子；
6. **流式传播的隐性规则**：Loop/Parallel/Supervisor **永不透传 TokenStream**（机制见 13 篇 §5）。

## 8. 规格参考：本篇用到的全部 API

**`@Agent` 九属性**：见 §2 表。**`AgenticServices` 高频静态工厂**（25 个成员精选）：

| 工厂 | 返回 | 说明 |
|---|---|---|
| `agentBuilder(Class<T>)` | `AgentBuilder<T,...>` | 类型化单 agent（46 方法：模型/记忆/工具/RAG/守卫/提示词/agentic 元数据七组） |
| `sequenceBuilder / parallelBuilder / parallelMapperBuilder / loopBuilder / conditionalBuilder` | 各 Service | 四模式 + 映射（公共面 + §4 表增量） |
| `supervisorBuilder(Class<T>)` | `SupervisorAgentService` | 自成一族：chatModel/requestGenerator/contextGenerationStrategy/responseStrategy/maxAgentsInvocations |
| `plannerBuilder(Class<T>)` | `PlannerBasedService` | `.planner(Supplier<Planner>)` 必填（13 篇） |
| `a2aBuilder(url[,tenant][,Class])` | `A2AClientBuilder` | 13 篇子模块 |
| `createAgenticSystem(Class[,ChatModel][,Configurator])` | `T` | 声明式装配入口 |
| `humanInTheLoopBuilder()` | HITL builder | 13 篇 |

**`AgenticScope` 高频方法**：`writeState/readState`（String 与 TypedKey 双形态）、`hasState`、`agentInvocations()`、`contextAsConversation(...)`、`memoryId()`、`completePendingResponse(...)`。

## 9. 适用与不适用

**适用场景**：文档处理流水线、内容生产评审环、多专家并行分析、开放式研究任务（supervisor）——凡是"多个 AI 步骤要按某种结构协作"的场景。

**不适用场景**：单智能体能完成的任务（编排是净开销）；强管控企业平台（对照 AgentScope）；把 supervisor 当通用任务规划器滥用（决策成本与不确定性双重放大）。

## 10. 小结

金句收束：**调度用 Java，干活用 LLM——确定性工作流与 LLM 监工共享同一个 Planner 引擎，编排的自由度和确定性不再二选一。**

合上书自测：

1. "builder API 就是编排 API 本体"反证了什么传言？
2. `@Agent` 的哪三个属性决定它在系统里的"身份卡"？
3. AgenticScope 的异步透明读写是怎么工作的？
4. loop 的成本上限怎么估？`testExitAtLoopEnd` 两种取值的取舍是什么？
5. supervisor 的卡片协议长什么样？两个策略旋钮各管什么？
6. 为什么说"每个 scope 一份代理"规避了 ThreadLocal 的跨线程问题？WebFlux 下的正确姿势是什么？

下一钩子：编排能跑了，但崩溃怎么办、人审怎么插、流式何时断——下一篇下到 Planner SPI 层：自定义执行计划、HITL 双语义挂起恢复、每步 checkpoint、跨 agent Saga 补偿，以及 a2a/mcp/patterns 三个子模块。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-agentic 1.22.0-beta32 jar javap + 约 150 个源码文件通读；`AgentWorkflow` 不存在、"并行映射禁 ChatMemory"、声明式默认值三处均为源码级结论）。
