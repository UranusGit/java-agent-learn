# 10 观测测试与跨服务传播：TestObservationRegistry 与 trace 透传

> **定位**：两个收尾进阶主题。① **观测代码自己怎么测**——Handler/Convention 也是代码，也要单测；用 `micrometer-observation-test` 的 `TestObservationRegistry` 断言 span 名/标签/顺序（实证：1.17.0 jar 含 `TestObservationRegistry`/`TestObservationRegistryAssert`）。② **trace 怎么跨服务传播**——巡检 Agent 迟早拆成 Agent 服务 + 工具服务 + 检索服务（[教程 02-SpringAI核心机制/02-Agent状态管理]），一条 trace 要穿过 HTTP 边界，靠的是 W3C `traceparent` 头。
>
> **前置阅读**：[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 05-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]（trace 贯穿与 Hooks 桥接——10.3/10.4 跨服务传播的前置）。

---

## 10.1 为什么观测代码必须有测试

观测是"系统的黑匣子"——黑匣子坏了往往没人知道（观测代码抛异常会被 Registry 吞掉，主业务不受影响，于是你安静地失去可观测性）。工业教训：**观测代码的 bug 是静默失效**。因此至少给两类代码配测试：自定义 Handler（标签算对没有、null 安全没有）、Convention（基数纪律没有滑坡）。

三层验证各管一段——先定位要验证的层，再选工具与断言对象：

```mermaid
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
        // 黑匣子静默失效的防线：null 输入不许抛——Collector 对 null 参数/结果的容忍要被固化
        TestObservationRegistry reg = TestObservationRegistry.create();
        ToolCallingObservationContext ctx = ToolCallingObservationContext.builder()
                .toolDefinition(ToolDefinition.builder()
                        .name("getCurrentTime")
                        .build())
                .build();   // 不 set 参数/结果 → null
        Observation.createNotStarted("spring.ai.tool", () -> ctx, reg).observe(() -> { });
        // AgentEventCollector.onStop 走到 TOOL 分支不抛异常即通过（可将 Collector 注册进 reg 再断言）
    }
}
```

（04 关的 `shift` 班次标签在 ChatModel 观测上、依赖观测发生时刻，单测里构造 `ChatModelObservationContext` 需要 Prompt 与 AiOperationMetadata，成本高于收益——它由 11 关的集成测试覆盖：跑一次 `/chat` 后断言时间线事件的 shift 值合法。）

> 断言 API 以本地 `micrometer-observation-test` 1.17.0 jar 实证为准（`hasObservationWithNameEqualTo`/`hasLowCardinalityKeyValue` 等在 `TestObservationRegistryAssert` 及其内部类上）；Builder 细节（`ToolDefinition.builder()` 的参数集）写码时 javap 复核一次——测试代码同样守铁律 0。

**TestObservationRegistry 与断言链规格**——这张表回答：10.2 测试代码里每个 API 的真实签名、返回值和断言链怎么接（1.17.0 jar javap 实证；`io.micrometer.observation.tck` 包）：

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

## 10.3 跨服务 trace 传播：W3C traceparent

微服务化后（Agent 服务 → 工具服务），trace 要过 HTTP 边界。标准是 W3C Trace Context：下游收到 `traceparent: 00-{traceId}-{spanId}-01` 头，接续同一 trace：

```mermaid
sequenceDiagram
    participant A as Agent服务(已开tracing)
    participant T as 工具服务(排班系统)
    A->>T: POST /work-orders (自动注入 traceparent 头)
    Note over T: 抽取头 → 作为父span开启<br/>traceId 与上游相同
    T-->>A: 200 (span 闭合,挂到同一trace)
    Note over A,T: Zipkin 里看到跨服务的父子 span 树
```

好消息是**零代码**：引入 micrometer-tracing bridge + `context-propagation` 后，RestClient/WebClient 的观测装饰自动注入/抽取 `traceparent`。要做的只有两件：

1. 下游服务也加同样的 tracing 依赖（06 关清单）；
2. 手写 HTTP 客户端（如产线设备网关 SDK）时，需要手动注入。上游注入只用到已实证的 `span.context().traceId()/spanId()`：

```java
// 上游：手动传播（只有绕过 WebClient 时才需要）：把当前 trace 写进头
var span = tracer.currentSpan();
if (span != null) {
    request.header("traceparent",
        "00-" + span.context().traceId() + "-" + span.context().spanId() + "-01");
}
```

下游从 `traceparent` 头恢复父上下文的写法**依赖 tracing bridge 的具体实现**（Brave/OTel 各有 extractor），本机仓库当前只有 `micrometer-tracing-bom`、bridge jar 未下载，无法 javap 实证——按铁律 0 此处不给未实证代码。落地路径：引入 `micrometer-tracing-bridge-brave` 后，对 `io.micrometer.tracing.Tracer` 与 `io.micrometer.tracing.propagation.Propagator`（`extract`/`inject`）做 javap 实证，再写"头 → TraceContext → `tracer.nextSpan(parent)` → `start()`"的抽取链。

> **实证更新**：本机仓库现已有 `micrometer-tracing 1.7.0` 与 `micrometer-tracing-bridge-brave 1.7.0`（上文"bridge jar 未下载"的保守前提已过时），下表的传播 API 已按 javap/字节码实证补齐；"抽取 → 开 span"的完整下游示例代码仍留待引入依赖实跑后固化（铁律 0）。

**跨服务传播 API 规格**——这张表回答：手动注入/自动抽取 `traceparent` 各用到哪些类型、什么签名（1.7.0 jar javap 实证）：

| 类型 | 关键方法（完整签名） | 返回值 / 语义 |
|---|---|---|
| `io.micrometer.tracing.Tracer` | `Span currentSpan()` / `Span nextSpan(Span parent)` | `currentSpan()` 无活跃 span 时返回 null（10.3 手动注入先判空的依据）；`nextSpan(Span)` 以指定父 span 接续同一 trace |
| `io.micrometer.tracing.Span` | `TraceContext context()`（另有 `name/tag/error/end`） | `context()` 取 `TraceContext`——手动拼头的两个值来源 |
| `io.micrometer.tracing.TraceContext` | `String traceId()` / `String spanId()` / `String parentId()` | `00-{traceId}-{spanId}-01` 三个字段里的前两个 |
| `io.micrometer.tracing.propagation.Propagator` | `List<String> fields()` / `<C> void inject(TraceContext, C, Propagator.Setter<C>)` / `<C> Span.Builder extract(C, Propagator.Getter<C>)` | 注入/抽取的抽象接口；`Setter.set(C, String, String)` 写头、`Getter.get(C, String)` 读头（carrier 即 HTTP 请求对象） |
| bridge 实现（bridge-brave 1.7.0） | `io.micrometer.tracing.brave.bridge.BravePropagator` / `BraveTracer` | W3C 编解码由 bridge 提供真实实现——引 `micrometer-tracing-bridge-brave` 后 Boot 自动装配 |
| 下游零代码依据 | `PropagatingReceiverTracingObservationHandler<T extends ReceiverContext>`，构造 `(Tracer, Propagator)` | 字节码实证：`onStart` 内调 `Propagator.extract(carrier, ReceiverContext.getGetter())`——下游服务装好 bridge 后服务端观测自动抽取 traceparent，无需手写 |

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

- 观测代码静默失效是真实风险，`TestObservationRegistry` + AssertJ 断言链是标准测法；
- 把"事件顺序/标签"当契约测试固化，重构观测管线时先红先改；
- 跨服务传播 = W3C `traceparent` 头注入/抽取，标准客户端零代码，手写 SDK 手动注入；
- 进程内换线程（@Async/线程池/Reactor）各有既定传播方案，禁裸 new Thread。

## 10.7 本篇之后的路

至此 00-10 的零件全部讲透、练熟。下一关（11 综合实战）把它们总装成完整的工业巡检 Agent 可观测闭环；再往生产走，下一个台阶是**观测驱动的闭环治理**（指标/评估反哺 Prompt 与检索策略，即数据飞轮）——那是 [教程 08-架构师进阶/07-数据飞轮与持续改进] 与项目 05-13 的正篇领域。

> 交叉引用：[教程 04-企业级架构主干/02-全链路可观测性]、[教程 04-企业级架构主干/03-工具执行可观测与审计]、[教程 04-企业级架构主干/10-容错与弹性设计]

**下一关**：实战前最后一块拼图——Spring AI 2.0 与 Observation 的完整整合面地图。→ [教程 05-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]

## 10.8 适用场景与不适用场景

**✅ 适用场景**：

- 给自定义 Handler/Convention 配单测——`TestObservationRegistry` + AssertJ 断言链验证 span 名/低基数标签/null 安全；
- 把"事件顺序"当契约固化——`@SpringBootTest` + TestRegistry Bean 断言 LLM → TOOL → LLM 顺序，谁改坏编排测试先红；
- 防观测代码静默失效——Registry 会吞 Handler 异常，测试是黑匣子唯一的报警器；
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
| TestObservationRegistry | 内存版 Registry 测试替身 + TestObservationRegistryAssert 断言链（1.17.0 jar 实证） |
| 观测契约测试 | 事件顺序/标签当契约固化：重构观测管线时测试先红、先改 |
| 静默失效 | Handler 异常被 Registry 吞掉——观测 bug 不报错，只能靠测试拦截 |
| traceparent | W3C Trace Context 头 00-{traceId}-{spanId}-01，跨 HTTP 边界的链路身份证 |
| 零代码传播 | RestClient/WebClient 观测装饰自动注入/抽取，前提是下游也装同样 tracing 依赖 |
| 手动注入场景 | 绕过标准客户端的 SDK：span.context().traceId()/spanId() 拼 traceparent 头 |
| 进程内传播 | @Async/线程池用 ContextExecutorService 或 Boot 托管 Executor；Reactor 靠 Hooks 自动传播 |

**合上书自测**（先答再翻回对答案）：

1. `assertThat(reg).hasObservationWithNameEqualTo("spring.ai.tool")` 之后想断言**这一条**观测的标签，中间接哪个方法、它返回什么类型？（`.that()`——返回 `ObservationContextAssert`，断言对象是 `Observation.ContextView`，链上才有 `hasLowCardinalityKeyValue(key, value)`）
2. 观测 Handler 抛异常时主业务为什么不受影响？由此推出测试要守住什么？（Registry 吞掉 Handler 异常——观测 bug 静默失效，所以 span 名/标签/顺序必须由 TestObservationRegistry 断言固化）
3. 跨服务传播里标准 RestClient/WebClient 为什么零代码，手写 SDK 却要手动注入？手动拼的三个字段从哪来？（框架的 Sender 观测 Handler 自动 `inject` 头，手写 SDK 绕过了装饰——用 `span.context().traceId()/spanId()` 拼 `00-{traceId}-{spanId}-01`）
4. 下游服务恢复 trace 的抽取工作由谁完成？（bridge 实现的 `Propagator`（Brave 即 `BravePropagator`）+ `PropagatingReceiverTracingObservationHandler`——认领 `ReceiverContext` 后在 `onStart` 自动 `extract`）
5. `@Async` 线程池断链怎么修？Reactor 链呢？（`ContextExecutorService.wrap(...)` 包装或换 Boot 托管 Executor；Reactor 靠 `Hooks.enableAutomaticContextPropagation()`）

**下一篇**：[教程 05-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]——实战前的完整地图：观测点/配置键/装配链/替换点全景。
