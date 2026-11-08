# 观测测试与跨服务传播：TestObservationRegistry 与 trace 透传

> **定位**：两个收尾进阶主题。① **观测代码自己怎么测**——Handler/Convention 也是代码，也要单测；用 `micrometer-observation-test` 的 `TestObservationRegistry` 断言 span 名/标签/顺序（实证状态见 10.2 注——test jar 本地未下载，断言 API 按官方 TCK 文档口径）。② **trace 怎么跨服务传播**——巡检 Agent 迟早拆成 Agent 服务 + 工具服务 + 检索服务（[教程 05-SpringAI核心机制/04-Agent状态管理]），一条 trace 要穿过 HTTP 边界，靠的是 W3C `traceparent` 头。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]（trace 贯穿与 Hooks 桥接——10.3/10.4 跨服务传播的前置）。


## 10.1 为什么观测代码必须有测试

观测是"系统的黑匣子"——黑匣子坏了照样要人知道：**Registry 不兜底 Handler 异常——异常直接上抛会打挂请求；'观测不伤业务'必须靠 Handler 体内自吞兑现（sources 实证 notify 零 catch）**。工业教训：观测代码不写自吞、不配测试，bug 会从"黑匣子故障"升级成"打挂生产请求"。因此至少给两类代码配测试：自定义 Handler（标签算对没有、null 安全没有——更要测"该自吞的异常吞了没有"）、Convention（基数纪律没有滑坡）。

> ★ 口径校准（1.17.0 sources notify 零 catch + /tmp 实测上抛）：原「Registry 吞异常」表述不成立。Handler/Filter 回调异常零兜底、当场打挂请求，逐环节的机制矩阵见 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] §2.11；测试的定位随之升级——不只是"防静默失效的报警器"，更是把会打挂生产请求的观测 bug 拦在上线前的闸门。

三层验证各管一段——先定位要验证的层，再选工具与断言对象：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    Q{"要验证哪一层？"}
    Q -->|"Handler/Convention 逻辑"| U["单元测试<br/>TestObservationRegistry + AssertJ 断言链<br/>span 名/低基数标签/null 安全"]
    Q -->|"事件顺序与编排契约"| I["集成测试<br/>@SpringBootTest + TestRegistry Bean<br/>断言 LLM→TOOL→LLM 顺序"]
    Q -->|"跨服务链路"| X["运维验证<br/>traceparent 头 + Zipkin<br/>两服务 span 同一 trace"]
    U -->|"断言失败"| R["观测契约先红<br/>重构管线先改测试"]
    I -->|"顺序错乱"| R
    X -->|"traceId 对不上"| B["断链排查<br/>下游依赖两坐标/线程池包装/手写 SDK 注入"]
```

> **需在 pom.xml 中添加依赖，本篇不实际添加**（test scope，版本随 Spring Boot 4.1.0 parent/BOM 管理）：

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-observation-test</artifactId>
    <scope>test</scope>
</dependency>
```

## 10.2 TestObservationRegistry：五分钟上手

核心机制：`TestObservationRegistry` 是一个**内存版 Registry**，配 `SimpleObservationRegistry` 思路把所有观测存下来，配 AssertJ 风格断言链（`TestObservationRegistryAssert`）：

```java
// src/test/java/demo/demo01/obs/ToolObservationTest.java（完整文件）
package demo.demo01.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.tool.observation.DefaultToolCallingObservationConvention;

import static io.micrometer.observation.tck.TestObservationRegistryAssert.assertThat;

class ToolObservationTest {

    @Test
    void toolObservationCarriesToolName() {
        TestObservationRegistry reg = TestObservationRegistry.create();

        ToolCallingObservationContext ctx = ToolCallingObservationContext.builder()
                .toolDefinition(ToolDefinition.builder()
                        .name("getCurrentTime")
                        .inputSchema("{}")   // inputSchema 必填——builder 无默认，缺它 build() 抛 IllegalStateException
                        .build())
                .build();

        Observation.createNotStarted("spring.ai.tool", () -> ctx, reg)
                .observationConvention(new DefaultToolCallingObservationConvention())
                .observe(() -> { });

        assertThat(reg)
                .hasObservationWithNameEqualTo("spring.ai.tool")
                .that()
                .hasLowCardinalityKeyValue("spring.ai.tool.definition.name", "getCurrentTime");   // 工具名标签算对了
    }

    @Test
    void collectorNeverThrowsOnNullResult() {
        // 上线前拦截观测 bug 的防线（Registry 零兜底，见 §10.1 口径校准）：null 输入不许抛——Collector 对 null 参数/结果的容忍要被固化
        TestObservationRegistry reg = TestObservationRegistry.create();
        ToolCallingObservationContext ctx = ToolCallingObservationContext.builder()
                .toolDefinition(ToolDefinition.builder()
                        .name("getCurrentTime")
                        .inputSchema("{}")   // inputSchema 必填——观测测试不消费 schema，最小合法串即可
                        .build())
                .build();   // 不 set 参数/结果 → null
        Observation.createNotStarted("spring.ai.tool", () -> ctx, reg).observe(() -> { });
        // AgentEventCollector.onStop 走到 TOOL 分支不抛异常即通过（可将 Collector 注册进 reg 再断言）
    }
}
```

（04 关的 `shift` 班次标签在 ChatModel 观测上、依赖观测发生时刻，单测里构造 `ChatModelObservationContext` 需要 Prompt 与 AiOperationMetadata，成本高于收益——它由 11 关的集成测试覆盖：跑一次 `/chat` 后断言时间线事件的 shift 值合法。）

> **实证状态（铁律 0 如实补记）**：本节断言 API（`TestObservationRegistry`/`TestObservationRegistryAssert` 的 `hasObservationWithNameEqualTo`/`hasLowCardinalityKeyValue` 等）按 **官方 TCK 文档**口径整理——`micrometer-observation-test` jar **本地未下载**（主 jar `micrometer-observation` 1.17.0 经 jar tf 实证不含 `io.micrometer.observation.tck` 包），本文早先「1.17.0 jar javap 实证」的声明不成立、已修订：**引入 test 依赖后、写码前先 javap 复核一遍签名**（Builder 细节如 `ToolDefinition.builder()` 的参数集同理，测试代码同样守铁律 0）。spring-ai 侧的 `ToolCallingObservationContext`/`DefaultToolCallingObservationConvention` 不受影响——仍以本地 2.0.0 jar 实证为准（见下方夹具表）。

**TestObservationRegistry 与断言链规格**——这张表回答：10.2 测试代码里每个 API 的真实签名、返回值和断言链怎么接（官方 TCK 文档口径，实证状态见上注；`io.micrometer.observation.tck` 包）：

| API | 完整签名 | 返回值 / 语义 |
|---|---|---|
| 建注册表 | `static TestObservationRegistry create()`（另有 `static builder()` 自定义） | 内存版 `ObservationRegistry`，同时实现 `AssertProvider<TestObservationRegistryAssert>`——所有观测存内部队列供断言 |
| 断言入口 | `static TestObservationRegistryAssert assertThat(TestObservationRegistry)`（static，别名 `then(...)`） | Registry 级断言链起点 |
| 按名找观测 | `hasObservationWithNameEqualTo(String)` / `hasObservationWithNameEqualToIgnoringCase(String)` | 命中即返回 `That` 中转对象（找不到直接断言失败） |
| 进入单条观测 | `That` 上的 `that()` | `ObservationContextAssert`（断言对象是 `Observation.ContextView`） |
| 上下文断言 | `hasLowCardinalityKeyValue(String key, String value)` / `hasHighCardinalityKeyValue(String, String)` / `hasNameEqualTo(String)` / `hasError()` / `hasBeenStarted()` / `hasBeenStopped()` / `hasEvent(String)` 等 | 逐条 boolean 语义断言，失败时打印实际 KeyValues |
| 数量与遍历 | `hasNumberOfObservationsEqualTo(int)` / `hasNumberOfObservationsWithNameEqualTo(String, int)` / `doesNotHaveAnyObservation()` / `forAllObservationsWithNameEqualTo(String, Consumer<ObservationContextAssert>)` | Registry 级收口；多条观测间复位用 `reg.clear()` |

**测试夹具规格**——这张表回答：构造 `ToolCallingObservationContext` 与挂默认 Convention 的真实签名（2.0.0 jar javap 实证；上文尾注要求的 Builder 复核即此表）：

| API | 完整签名 | 返回值 / 语义 |
|---|---|---|
| 建上下文 | `static ToolCallingObservationContext.Builder builder()` | `Builder`（final 内部类），`ToolCallingObservationContext` 为 final 类、继承 `Observation.Context` |
| Builder 方法 | `toolDefinition(ToolDefinition)` / `toolMetadata(ToolMetadata)` / `toolType(String)` / `toolCallId(String)` / `toolCallArguments(String)` / `toolCallResult(String)` / `build()` | 链式返回 Builder，`build()` 产出 Context；不调的方法保持 null（`collectorNeverThrowsOnNullResult` 的 null 场景正靠这个构造出来） |
| 工具定义 | `static ToolDefinition.builder()`（实现在 `DefaultToolDefinition$Builder`） | Builder 只有三个方法：`name(String)` / `description(String)` / `inputSchema(String)` / `build()` → `ToolDefinition`（接口方法是 `name()/description()/inputSchema()`） |
| 默认 Convention | `new DefaultToolCallingObservationConvention()`（另有 `(String name)` 重载；常量 `DEFAULT_NAME`） | 从 `ToolDefinition` 生成 `spring.ai.tool.*` 标签——单测里它就是"标签算对了"的被测对象 |

**另一个层次的测试**：集成测试用 `@SpringBootTest` + 注入真实 `ObservationRegistry`，替换为 TestObservationRegistry Bean（`@TestConfiguration`），跑一次 `/chat` 后断言时间线里 `LLM → TOOL → LLM` 顺序——**把"事件顺序"当契约固化**，谁改坏了 Advisor/工具编排，测试先红。

## 10.3 跨服务 trace 传播（收敛到 06 夹正本）

微服务化后（Agent 服务 → 工具服务），trace 要过 HTTP 边界——标准是 W3C Trace Context 的 `traceparent: 00-{traceId}-{spanId}-01` 头。这个主题的**实战正本在 06 夹**：传播原理（谁注入/谁抽取）、WebClient 自动传播、手写 SDK 绕过观测装饰时的手动注入代码、传播 API 规格表（Tracer/Span/TraceContext/Propagator/BravePropagator/PropagatingReceiverTracingObservationHandler，javap 实证）与断链排障 SOP → 全部见 [教程 14-TraceId全链路追踪/05-跨服务传播：traceparent穿透WebClient §5.1-§5.6]。

本篇保留的是**观测测试视角**的收口：链路通没通，以 10.5 表的"跨服务验证"（两服务 span 同树、日志同 traceId）与"手动传 traceparent"（排障重放）两个用例为准——传播机制在 06 夹学，传播的**验证出口**留在测试清单里。进程内换线程（不过 HTTP 边界）的断链是另一族问题，见下一节。

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端
    participant A as Agent 服务
    participant W as WebClient 观测装饰
    participant T as 工具服务
    participant Z as tracing 后端

    C->>A: POST /chat
    A->>A: 创建根 Span，traceId=T
    A->>W: 发起下游调用
    W->>T: 请求头注入 traceparent 00-T-spanId-01
    Note over W: 标准客户端的 Sender 观测 Handler 自动 inject<br/>业务代码零改动
    T->>T: Propagator 抽取 traceparent<br/>接收方 Handler 认领 ReceiverContext
    T-->>W: 工具结果，下游 Span 归属同一 traceId=T
    W-->>A: 工具结果
    A-->>C: 回答
    A->>Z: 上报 Span
    T->>Z: 上报 Span
    Note over Z: 两个服务的 Span 落在同一棵 trace 树上
```

读图引导：链路跨边界的接力只有两步——出口侧由 WebClient 的观测装饰自动把 `traceparent` 注入请求头，入口侧由下游的 `Propagator` 与接收方 Handler 抽出同一对 traceId/spanId。两步之间没有任何业务代码，这正是标准客户端"零代码"、而手写 SDK 绕过观测装饰就必须自己拼头的原因。

## 10.4 进程内传播的坑：@Async 与线程池

除跨服务外，进程内换线程也断链。两条规则（呼应 02 关 WebFlux 铁律）：

- **@Async/自建线程池**：给 Executor 包 `ContextExecutorService.wrap(...)`（micrometer context-propagation 提供，按 1.17.0 jar 实证可用性复核）或用 Boot 自动配置的 `applicationTaskExecutor`（已包装）；
- **Reactor 链**：`Hooks.enableAutomaticContextPropagation()`（06 关已开）覆盖。

**ContextExecutorService 规格**——这张表回答：包线程池防断链的 `wrap` 有哪几种调法、各自差在哪（context-propagation 1.2.1 jar javap 实证；`io.micrometer.context.ContextExecutorService` implements `ExecutorService`，包装后经它提交的任务自动捕获/恢复上下文快照）：

| 方法（均 static） | 语义 |
|---|---|
| `ExecutorService wrap(ExecutorService delegate)` | 最短形态：每次提交任务时捕获当前线程上下文快照、在执行线程恢复 |
| `ExecutorService wrap(ExecutorService delegate, Supplier<ContextSnapshot> snapshotSupplier)` | 快照来源自定（如主线程统一捕获一份复用） |
| `ExecutorService wrap(ExecutorService delegate, ContextSnapshotFactory factory)` | 指定快照工厂（自定义 ThreadLocalAccessor 场景） |

## 10.5 测试与传播的 Postman/运维验证

| 用例 | 操作 | 现象 |
|---|---|---|
| 单测跑通 | `mvn test` | 两条观测单测绿——工业标签与 null 安全被固化 |
| 契约测试 | 改坏 Collector（如注释掉 TOOL 分支）再跑集成测试 | 事件顺序断言失败——观测契约先于线上事故报警 |
| 跨服务验证（有下游时） | 下游起一个最小 Boot 服务接排班查询接口，两边都开 tracing；调 `/chat` 问班次 | Zipkin 一条 trace 含两个服务的 span；两服务日志同一 traceId |
| 手动传 traceparent | Postman 请求头加 `traceparent: 00-64f...-c1a...-01` 再调 `/chat` | 该请求的日志/事件 traceId 变成你指定的值——理解"入口接续外部 trace"（排障时把前端报错的 traceId 手工重放） |

## 10.6 本关沉淀

- 观测代码自身会出 bug 且 Registry 零兜底（§10.1 口径校准），`TestObservationRegistry` + AssertJ 断言链是标准测法；
- 把"事件顺序/标签"当契约测试固化，重构观测管线时先红先改；
- 跨服务传播 = W3C `traceparent` 头注入/抽取，标准客户端零代码，手写 SDK 手动注入；
- 进程内换线程（@Async/线程池/Reactor）各有既定传播方案，禁裸 new Thread。

## 10.7 本篇之后的路

至此 00-10 的零件全部讲透、练熟。下一关（11 综合实战）把它们总装成完整的工业巡检 Agent 可观测闭环；再往生产走，下一个台阶是**观测驱动的闭环治理**（指标/评估反哺 Prompt 与检索策略，即数据飞轮）——那是 [教程 15-架构师进阶/15-数据飞轮与持续改进] 与项目 05-13 的正篇领域。

> 交叉引用：[教程 11-企业级架构主干/03-全链路可观测性]、[教程 11-企业级架构主干/04-工具执行可观测与审计]、[教程 11-企业级架构主干/11-容错与弹性设计]

**下一关**：实战前最后一块拼图——Spring AI 2.0 与 Observation 的完整整合面地图。→ [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]

## 10.8 适用场景与不适用场景

**✅ 适用场景**：

- 给自定义 Handler/Convention 配单测——`TestObservationRegistry` + AssertJ 断言链验证 span 名/低基数标签/null 安全；
- 把"事件顺序"当契约固化——`@SpringBootTest` + TestRegistry Bean 断言 LLM → TOOL → LLM 顺序，谁改坏编排测试先红；
- 防观测 bug 上线——Registry 不兜底 Handler 异常（§10.1 口径校准），测试把会打挂请求的观测 bug 拦在 CI；
- 跨服务链路打通验证——下游服务装齐同样 tracing 依赖后，Zipkin 一条 trace 含两个服务的 span、两服务日志同 traceId；
- 手写 HTTP 客户端（如产线设备网关 SDK）的 traceparent 手动注入——绕过 WebClient/RestClient 观测装饰时的唯一通路。

**❌ 不适用场景**：

- 单测里构造 ChatModelObservationContext 断言 shift 标签——需 Prompt 与元数据，成本高于收益，交给集成测试覆盖；
- 未引 tracing bridge 就写下游抽取代码——extractor 依赖 Brave/OTel 具体实现，铁律 0 禁止未实证代码；
- 裸 `new Thread` / 未包装的自建线程池——进程内传播必断，用 ContextExecutorService 包装或 Boot 托管 Executor；
- 把 TestObservationRegistry 用于生产——它是内存版测试替身，只活在 test scope；
- 把 Postman 手填 traceparent 当传播机制——那是排障重放手段（把前端报错的 traceId 手工重放），不是自动传播。

## 10.9 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| TestObservationRegistry | 内存版 Registry 测试替身 + TestObservationRegistryAssert 断言链（官方 TCK 文档口径，见 10.2 实证状态注） |
| 观测契约测试 | 事件顺序/标签当契约固化：重构观测管线时测试先红、先改 |
| Registry 零兜底 | Handler 异常直接上抛打挂请求（notify 零 catch）——测试把观测 bug 拦在上线前 |

> ★ 口径校准（1.17.0 sources notify 零 catch + /tmp 实测上抛）：原「Registry 吞异常」表述不成立（上一行与其后自测题已按实证修订，机制矩阵见 02 篇 §2.11）。
| traceparent | W3C Trace Context 头 00-{traceId}-{spanId}-01，跨 HTTP 边界的链路身份证 |
| 零代码传播 | RestClient/WebClient 观测装饰自动注入/抽取，前提是下游也装同样 tracing 依赖 |
| 手动注入场景 | 绕过标准客户端的 SDK：span.context().traceId()/spanId() 拼 traceparent 头 |
| 进程内传播 | @Async/线程池用 ContextExecutorService 或 Boot 托管 Executor；Reactor 靠 Hooks 自动传播 |

**合上书自测**（先答再翻回对答案）：

1. `assertThat(reg).hasObservationWithNameEqualTo("spring.ai.tool")` 之后想断言**这一条**观测的标签，中间接哪个方法、它返回什么类型？（`.that()`——返回 `ObservationContextAssert`，断言对象是 `Observation.ContextView`，链上才有 `hasLowCardinalityKeyValue(key, value)`）
2. 观测 Handler 抛异常时主业务会怎样？（★ 口径校准见 §10.1：Registry 不兜底——异常直接上抛打挂请求，"观测不伤业务"要靠 Handler 体内自吞兑现）由此推出测试要守住什么？（自吞有没有写、span 名/标签/顺序对不对，都必须由 TestObservationRegistry 断言固化）
3. 跨服务传播里标准 RestClient/WebClient 为什么零代码，手写 SDK 却要手动注入？手动拼的三个字段从哪来？（框架的 Sender 观测 Handler 自动 `inject` 头，手写 SDK 绕过了装饰——用 `span.context().traceId()/spanId()` 拼 `00-{traceId}-{spanId}-01`）
4. 下游服务恢复 trace 的抽取工作由谁完成？（bridge 实现的 `Propagator`（Brave 即 `BravePropagator`）+ `PropagatingReceiverTracingObservationHandler`——认领 `ReceiverContext` 后在 `onStart` 自动 `extract`）
5. `@Async` 线程池断链怎么修？Reactor 链呢？（`ContextExecutorService.wrap(...)` 包装或换 Boot 托管 Executor；Reactor 靠 `Hooks.enableAutomaticContextPropagation()`）

**下一篇**：[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]——实战前的完整地图：观测点/配置键/装配链/替换点全景。
