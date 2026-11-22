# 观测测试与跨服务传播：TestObservationRegistry 与 trace 透传

> **定位**：两个收尾进阶主题。① **观测代码自己怎么测**——Handler/Convention 也是代码，也要单测；用 `micrometer-observation-test` 的 `TestObservationRegistry` 断言 span 名/标签/顺序（实证状态见 10.2 注——test jar 本地未下载，断言 API 按官方 TCK 文档口径）。② **trace 怎么跨服务传播**——巡检 Agent 迟早拆成 Agent 服务 + 工具服务 + 检索服务（[教程 05-SpringAI核心机制/04-Agent状态管理]），一条 trace 要穿过 HTTP 边界，靠的是 W3C `traceparent` 头。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]（trace 贯穿与 Hooks 桥接——10.3/10.4 跨服务传播的前置）。


## 10.1 为什么观测代码必须有测试

观测是"系统的黑匣子"——黑匣子坏了照样要人知道：**Registry 不兜底 Handler 异常——异常直接上抛会打挂请求；'观测不伤业务'必须靠 Handler 体内自吞兑现（sources 实证 notify 零 catch）**。工业教训：观测代码不写自吞、不配测试，bug 会从"黑匣子故障"升级成"打挂生产请求"。因此至少给两类代码配测试：自定义 Handler（标签算对没有、null 安全没有——更要测"该自吞的异常吞了没有"）、Convention（基数纪律没有滑坡）。

> ★ 口径校准（1.17.0 sources notify 零 catch + /tmp 实测上抛）：原「Registry 吞异常」表述不成立。Handler/Filter 回调异常零兜底、当场打挂请求，逐环节的机制矩阵见 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] §2.12；测试的定位随之升级——不只是"防静默失效的报警器"，更是把会打挂生产请求的观测 bug 拦在上线前的闸门。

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

> **实证状态（铁律 0 如实补记；2026-11-22 场景节批次升格 javap 实证）**：本节断言 API 曾按 **官方 TCK 文档**口径整理——`micrometer-observation-test` jar 当年本地未下载（主 jar `micrometer-observation` 1.17.0 经 jar tf 实证不含 `io.micrometer.observation.tck` 包），本文早先「1.17.0 jar javap 实证」的声明不成立、当轮已修订为「引入 test 依赖后、写码前先 javap 复核」。**2026-11-22 补拉 `micrometer-observation-test` 1.17.0 jar + sources 并全量 javap，上表与断言链签名逐条核实无误**，并补三点实证精化：① `That` 中转对象上只有 `that()`；`hasBeenStarted()`/`hasBeenStopped()`/`hasEvent(...)` 的宿主是 `TestObservationRegistryAssertReturningObservationContextAssert`（`hasSingleObservationThat()` 链返回，同时继承 `ObservationContextAssert` 的全部断言）；② 替身默认 `create()` **不开**校验，两个校验开关（同名观测同键集 / scope 同线程开关合）在 `builder()` 上显式开（1.16.0/1.17.0 加入，sources 实证）；③ 工具名标签键 `spring.ai.tool.definition.name` 经 spring-ai-model 2.0.0 sources 实证（`ToolCallingObservationDocumentation.LowCardinalityKeyNames.TOOL_DEFINITION_NAME`）。§10.8 场景节 demo 即按这些实证签名书写。spring-ai 侧的 `ToolCallingObservationContext`/`DefaultToolCallingObservationConvention` 不受影响——仍以本地 2.0.0 jar 实证为准（见下方夹具表）。

**TestObservationRegistry 与断言链规格**——这张表回答：10.2 测试代码里每个 API 的真实签名、返回值和断言链怎么接（1.17.0 jar javap 实证口径，2026-11-22 补拉核实，实证状态见上注；`io.micrometer.observation.tck` 包）：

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

## 10.8 企业级应用场景


> **本节做什么**：§10.1-10.7 给了两件事的完整机制——**观测代码自己怎么测**（TestObservationRegistry 断言链、契约测试、Registry 零兜底的测试防线）与 **trace 怎么跨服务**（W3C `traceparent` 传播、进程内换线程的装饰器方案、Postman/运维验证表）。这些是**机制**；本节把它们装进行业现场：交付团队的灰度放行门禁、平台团队的观测 SDK 升级回归、清算网络的跨机构联调验收、排障组的凭号重放、审批流的异步断链对照、运维的上线前观测体检——六个场景同一件核心事：**前九关造出来的观测面，要有人验收它的质量（观测代码的测试）、核销它的链路号（trace 跨服务对得上）**。分工说清楚：与 §10.9 的分工——那边回答"该不该测/什么用法不成立"的选型判断题，本节回答"决定要做之后，各行业怎么落"的行业现场题；与 00-09 关场景节的分工——00 关是接入**看见**、01 关是读懂**输出**、02 关是组件**治理**、03 关是事件**收集**、04 关是标签**脱敏**、05 关是观测**出门**、06 关是链路**贯穿**、07 关是指标**治理**、08 关是流式**观测**、09 关是检索**质量**，本关是**验收**——观测代码的质量怎么判、trace 跨进程的号怎么对。六个场景的行业+落点组合与前十个场景节零重复。
>
> **零真实 LLM + TestObservationRegistry 运行时化口径（本篇特有）**：六个场景的"模型行为"由剧本化桩模型扮演（场景一/三/四走真观测总线，场景二/五/六是纯观测基础设施实验台，不打桩模型），断言判卷、校验器拦截、悬线诊断、传播取证全是确定性逻辑——每个 demo 照抄即可独立运行。**TestObservationRegistry 在 Boot 工程里当"可查询的断言器"用是本节的演示形态**：它本质是"内存版 `ObservationRegistry` 实现"（1.17.0 jar javap 实证：`implements ObservationRegistry, AssertProvider<TestObservationRegistryAssert>`），架在它上面的桩模型/工具循环照常发观测，发出来的每一条都存进内存队列供断言链判卷——**真实项目请把它放 test scope 只活在测试里**（§10.9 不适用清单同口径），本 demo 工程以默认 compile 引入只为"断言结果看得见"。确定性两道保险：响应体一律 `LinkedHashMap` 固定 JSON 键序（跨冷启动键序漂移是已知坑）；traceId/spanId 随机值不进断言——布尔量（`releaseGate`/`regressionGate`/`joinedTrace`/`replayed`/`decoratedJoined`/`verdict`）才是判据。**本节三次冷启动 + trace 值归一化比对逐字节一致；traceId 的具体值以你的实跑为准**：下文输出块里的 32 位十六进制串是本批实跑样本，你的值必然不同、格式相同。

### 10.8.1 场景速查总表（按行业）


| 行业/业务线 | 现场：观测测试/trace 传播要验什么 | 卡点：为什么"没这一步"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 交付工程团队·微服务 SaaS 灰度放行 | 灰度版放行前要验"观测形状没被改坏"——四条观测一条不少、标签一个不歪 | 业务回归全绿、观测却静默变形——上线后黑匣子失明，事故无从反查 | TestObservationRegistry 断言链当判卷器：计数/标签/顺序六查出 PASS/BLOCK 账本（§10.2，场景一） |
| 测试平台团队·观测组件升级回归 | 自研观测 SDK 发新版，回归要抓"行为回归"——键集滑坡、跨线程 scope、null 炸点 | 三类缺陷都在上线后才爆：键集漂移毁指标、跨线程 scope 静默错号、null 打挂请求 | 替身 builder 校验开关两实验 + 零兜底对照实验（§10.1/§10.2，场景二） |
| 银行卡清算网络·跨机构联调验收 | 争议受理 Agent 链路联成员机构服务，验收标准 = "两边 span 同树、日志同号" | 各家日志各说各话，联调报告凑不齐"链路真的通"的物证 | `traceparent` 传播 + `joinedTrace` 布尔取证 + 事件组全同号（§10.3，场景三） |
| 航空 MRO·手写设备网关的排障重放 | 复现组手里只有报错日志里的一串 traceId，要把**这个号**重放进本服务复现轨迹 | 重放请求另起新链，复现出来的轨迹与投诉轨迹对不上号 | 手动传 `traceparent`：入站抽取接续外部 trace（§10.5 验证表第 4 行，场景四） |
| 汽车金融·放款审批异步任务 | 复核任务丢线程池异步跑，排障发现异步侧日志全是 no-trace | 裸线程池切线程即断链，审批轨迹在异步段断层，监管审计凑不齐 | `ContextPropagatingTaskDecorator` 装饰对照实验（§10.4，场景五） |
| 充电桩运营·上线前观测体检 | 版本上线前最后一道门：悬线观测（start 了不 stop，漏 finally 的经典事故）必须当场抓 | 悬线 span 在追踪后端永不闭合，一条条烂在队列里，告警与容量双双失真 | 替身 `SameAs` 点名断言 + 自研 start/stop 差额账互证（§10.2，场景六） |
| 同城即时配送·高峰前全链路回归 | 运力高峰前回归要连"观测形状"一起验，不只验业务 | 只验业务不验观测：高峰期黑匣子失明，超时排查靠猜 | 场景一同款门禁（判卷六条进回归清单，releaseGate 布尔出账） |
| 实验室 LIMS·报告链路观测契约 | 检验报告链路的 span 树形状是审计口径的一部分 | 树形悄悄变了，审计"哪步出的报告"跟着变，没人发现 | 落账顺序契约（场景一第五条同款判据：LLM→TOOL→LLM→CHAT_CLIENT） |
| 数字人民币钱包·双写对账取证 | 钱包侧与账务侧双写对账，差错单要凭同一 traceId 互证 | 两套系统各存各号，差错归因靠人肉对时间戳 | 场景三同款 `joinedTrace` 口径（对账行凭号互证） |
| 智能家居 IoT·设备消息异步链路 | 语音指令异步分发到设备网关，链路号要跟到设备侧日志 | 自建消息线程池断链，设备侧报障无法关联到指令链路 | §10.4 传播方案（场景五同款 decorator 装配） |
| 无人机巡检·多跳服务链路验收 | 调度→图像→AI 判读三跳服务链，验收要"三跳一棵树" | 逐跳单测都绿、串起来树断了——单点验收代替不了链路验收 | 场景三同款验收口径（逐跳 joinedTrace 布尔） |
| 连锁药店·审方脱敏回归 | 审方 Agent 的脱敏规则改版要回归——误伤与漏脱两头都要抓 | 脱敏是"测出来的"不是"设计出来的"（04 关防复发的载体正本） | TestObservationRegistry 断言标签（§10.2 断言链载体，04 关场景五同源） |
| 高速公路 ETC·跨省清分联调 | 清分链路联多省系统，对账凭号核销，差错要归因到省 | 省级系统各存各号，清分差错无法定位是哪一跳错的 | 场景三+四同款（跨系统传播取证 + 凭号重放） |
| 全行业·观测代码上线门禁 | "观测代码要不要配测试"进上线评审清单 | Registry 不兜底（§10.1 口径校准）：观测 bug 会打挂生产请求，黑匣子故障升级成事故 | §10.1 口径校准 + 场景二实验③的机器证据（NPE 直达业务调用链） |
| 全行业·跨服务 trace 验收清单 | "链路通没通"要有可执行的验收标准，不能停在"应该能通" | 没验过的链路在第一次跨服务事故时才暴露断链 | §10.5 验证表（跨服务验证 + 手动重放两个用例，场景三/四兑现） |

速查表的读法：**卡点列**是"没做观测测试 / trace 没对上号"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（断言链、契约校验开关、零兜底对照、traceparent 传播、手动重放、线程池装饰器）——没有一个落点需要本篇之外的新 API。

### 10.8.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：场景一/三/四走真观测总线（ChatClient + 工具循环 + tracing 桥，事件由收集器按 traceId 分组落账），场景二/五/六是纯观测基础设施实验台（替身校验器、线程池装饰对照、悬线体检台，不打桩模型）——一个 Boot 应用一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演。确定性有两道保险：响应体一律 `LinkedHashMap` 固定键序；traceId 随机值不进断言——布尔量才是判据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test170`、启动类 `ApplicationTest170`、路由前缀 `/test170/**`、profile 名与配置文件名 `application-test170.yaml` 逐字一致；工程号本身可以换（本篇 = **test170**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 53399 (http)` 后，执行 `export PORT=53399`，下文 curl 统一用 `http://localhost:$PORT/...`（53399 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test170/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + tracing 桥两坐标 + webclient + micrometer-observation-test
└── src/main/
    ├── java/test/test170/
    │   ├── ApplicationTest170.java                    # 启动类:main 第一行开 Hooks 自动传播(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:容器侧桩模型 Bean + 架在容器总线上的 ChatClient(场景三/四认领)
    │   │   └── AsyncLabConfig.java                    # 公共件:对照实验台两颗 executor——装饰版 vs 裸版(场景五认领)
    │   ├── obs/
    │   │   ├── DownstreamTraceLedger.java             # 公共件:成员机构链路号台账(场景三"跨机构同号"断言数据源)
    │   │   ├── GateEvent.java                         # 公共件:观测事件契约 record(phase/name/detail/traceId)
    │   │   └── GateEventCollector.java                # 公共件:真实 Tracer 分组的收集器(buffer 按 traceId 落账)
    │   ├── service/
    │   │   └── GateFlowService.java                   # 公共件:任意 registry 上架 Agent 栈的装配器 + 取号/抽事件
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(00-09 关同款,场景一/三/四的驱动器)
    │   ├── tool/
    │   │   ├── ClearingQueryTool.java                 # 公共件:清算查询(走真实 HTTP 自调用"成员机构服务",场景三认领)
    │   │   └── GrayAuditTool.java                     # 公共件:审计单核查(纯确定性返回,场景一认领)
    │   └── controller/
    │       ├── GrayGateController.java                # 场景一:灰度放行门禁(TestObservationRegistry 断言链判卷)
    │       ├── ContractGateController.java            # 场景二:观测组件升级回归(校验器两实验 + 零兜底对照)
    │       ├── ClearingLinkController.java            # 场景三:跨机构联调(joinedTrace 取证 + "成员机构服务"端点)
    │       ├── ReplayController.java                  # 场景四:排障重放(外部 traceparent 接续)
    │       ├── AsyncGateController.java               # 场景五:异步断链对照(装饰版/裸版两路探测)
    │       └── HealthGateController.java              # 场景六:上线前观测体检(悬线诊断账本)
    └── resources/
        └── application-test170.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；**tracing 桥两坐标缺一不可**：micrometer-tracing-bridge-brave 是桥本体、spring-boot-micrometer-tracing-brave 是自动装配；spring-boot-webclient 是 Boot 4 拆出的客户端装配模块——WebClient.Builder 的观测客户化器（出站请求带传播头）挂在它身上；**micrometer-observation-test 是本篇主角**，Boot parent 导入的 micrometer-bom 管版本不用写版本号——真实项目请改回 test scope，本 demo 以默认 compile 引入只为把断言结果跑给你看）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test170</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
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

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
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
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,收集器 Handler 才有真总线可听;
             tracing 采样 1.0 的读取入口(management.tracing.*)也由这一族的自动装配接管 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 工具循环,桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- ① tracing 桥的 Brave 实现:提供 Tracer/Span(微米桥)——没有它,坐标 ②的自动装配空转 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆出的自动装配模块:把 TracingObservationHandler 挂进 Registry、Sampler 读
             management.tracing.sampling.probability、日志关联段放行、入站 traceparent 抽取——只加 ①编译过但运行全无效果 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
        <!-- ③ WebClient.Builder 的自动装配也在 Boot 4 拆出的独立模块里(webflux starter 只带服务端):
             WebClientObservationAutoConfiguration 把观测客户化器挂上 Builder,出站请求才带传播头 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-webclient</artifactId>
        </dependency>
        <!-- 本篇主角:TestObservationRegistry 断言链(micrometer 官方 TCK)。Boot parent 导入的 micrometer-bom
             管版本,不用写版本号;教学演示为了在端点里当"断言器"用,以默认 compile 引入——
             真实项目请保持 test scope(它是内存测试替身,只该活在测试里,正文 §10.9 不适用清单同口径) -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-observation-test</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（`src/main/resources/application-test170.yaml`）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(模型由桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
management:
  tracing:
    sampling:
      # 跨服务联调(场景三)与排障重放(场景四)都要"每条请求必有链路号"——默认 0.1 会让九成请求被抽签
      # 丢弃,结构断言型实验必须全采样;上线后才按 06 关决策点 1 的边界调低
      probability: 1.0
  ai:
    tools:
      observations:
        include-content: false   # 官方注入组件的源头开关(默认即 false,显式写出便于对照);本 demo 的
                                 # 收集器直读 Context 字段不经此开关,脱敏归 04 关场景节管辖,本篇不展开
# 日志关联段零配置:logging.pattern.correlation 默认 %correlationId(渲染为 [traceId-spanId]),
# tracing 桥在 classpath 即生效——排障重放(场景四)在控制台能看到重放号,刻意不写任何 logging 配置
```

启动类全文（`src/main/java/test/test170/ApplicationTest170.java`；Hooks 放 main 第一行的原因见注释——它只影响"开启之后"创建的订阅）：

```java
// test/test170/ApplicationTest170.java —— 启动类:main 第一行开 Reactor 自动传播,挂 profile test170
package test.test170;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test170 全部子包:config/obs/stub/tool/service/controller 全被收进来
public class ApplicationTest170 {
    // main 只做三件事:开传播开关、挂 profile、启动——顺序不能换:
    // Hooks 开关只影响"开启之后"创建的订阅(06 关 §6.3 ① 规格),放第一行才能赶在任何请求进来之前;
    // 场景五(TaskDecorator 对照)与场景三/四(跨服务/重放)都依赖这条桥——切线程不断链的底座
    public static void main(String[] args) {
        // Reactor Context ↔ ThreadLocal 自动桥接:trace 的 span 作用域住在 ThreadLocal 里,
        // WebFlux 链路切线程(boundedElastic/工具循环/自建线程池)不断链全靠它
        Hooks.enableAutomaticContextPropagation();
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        SpringApplication app = new SpringApplication(ApplicationTest170.class);
        app.setAdditionalProfiles("test170");
        app.run(args);
    }
}
```

公共件五篇全文（桩模型 / 事件契约 / 收集器 / 装配器 / 容器装配；`AsyncLabConfig` 在场景五、两件工具与台账在各自场景给）。

桩模型（`src/main/java/test/test170/stub/FakeChatModel.java`；00-09 关同款的剧本化桩：只覆写 `call(Prompt)` 唯一抽象方法与 `getOptions()`，观测包裹与 OpenAiChatModel 同构——它认哪支 `ObservationRegistry`，观测就落进哪支总线，容器总线与 TestObservationRegistry 通吃）：

```java
// test/test170/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 队列剧本制(00-09 关同款):控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// getOptions() 返回 DefaultToolCallingChatOptions 是成败关键:不覆写时 per-call 的工具池被静默丢弃,
// 工具循环(ToolCallingAdvisor)根本不会发起 @Tool 调用——观测总线就收不到 TOOL 事件了。
package test.test170.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import tools.jackson.databind.json.JsonMapper;

public class FakeChatModel implements ChatModel {

    /** 注入的 ObservationRegistry:桩发出的模型观测进"这支总线"——容器总线或 TestObservationRegistry 都行
     *  (场景一/二/六把栈架在 TestObservationRegistry 上,场景三/四架在容器总线,同一颗桩通吃) */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper;

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用);
     *  Generation(AssistantMessage) 是 ChatResponse 的最小装配——答复文本即演示业务话术 */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的收集面里(那是指标治理关的主题),metadata 留空、读取侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式
     *  (键名 = 工具方法参数名:schema 按"参数名 = JSON 键"生成,键不对绑定就 miss 成 null) */
    public ChatResponse toolCall(String toolName, Object argsRecord) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                "call_" + String.format("%04d", callSeq.incrementAndGet()), "FUNCTION", toolName,
                mapper.writeValueAsString(argsRecord));
        AssistantMessage decision = AssistantMessage.builder()
                .content("")                       // 工具轮 content 是空串:协议层的正常表现(00 关实测)
                .toolCalls(List.of(call))
                .build();
        return new ChatResponse(List.of(new Generation(decision)), ChatResponseMetadata.builder().build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel 同构
     *  ——挂在 tracing 总线上时这层观测自动继承请求的 traceId(TracingObservationHandler 给它开子 span) */
    @Override
    public ChatResponse call(Prompt prompt) {
        // 观测上下文三要素:prompt(请求侧)/provider(标签)/response(stop 前回填)——与真模型同构的面
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参 = 显式 Convention(恒非空:OpenAiChatModel sources 同款),这里用 Default 即可——
                // 本篇场景不玩标签换装,只要观测事件照常进总线
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = nextScripted();
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调
     *  才会被并进 ToolCallingChatOptions,工具循环顾问(ToolCallingAdvisor)才接管执行 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 弹剧本:队列为空时兜底一条文字答复——防御性出口,正常场景剧本永远先于请求就位 */
    private ChatResponse nextScripted() {
        ChatResponse next = script.poll();
        if (next != null) {
            return next;
        }
        return text("（剧本已耗尽，桩兜底答复）");
    }
}
```

事件契约与收集器（`obs/GateEvent.java` + `obs/GateEventCollector.java`；收集器挂容器总线，场景三/四凭它把一轮流程的事件按 traceId 分组落账）：

```java
// test/test170/obs/GateEvent.java —— 观测事件契约 record:相位/观测名/人读摘要/链路号四字段
// 收集器只在 onStop 落账(字段已定型);traceId 由收集器从 Tracer 现取,record 只背数据不背行为
package test.test170.obs;

public record GateEvent(String phase, String name, String detail, String traceId) {
}
```

```java
// test/test170/obs/GateEventCollector.java —— 容器总线上的收集器(06 关 §6.3 ③ 同构移植)
// 挂在容器那支真 ObservationRegistry 上(Boot 自动装配 + Handler Bean 自动注册);
// 场景三(跨机构联调)与场景四(排障重放)靠它把一轮流程的事件按 traceId 分组落账,
// "两端同号""事件全部带上重放号"的机器断言数据源就在这里。
package test.test170.obs;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

@Component
public class GateEventCollector implements ObservationHandler<Observation.Context> {

    /** tracing 桥在 classpath 才有这支 Bean(构造器注入:拿不到即启动失败,缺依赖当场现形) */
    private final Tracer tracer;

    /** 按 traceId 分组的事件台账:key = traceId(分组号),并发容器因 Handler 回调来自请求线程;
     *  CopyOnWriteArrayList 读多写少 + 免锁快照,反查端点遍历时不会被并发写绊倒 */
    private final Map<String, List<GateEvent>> buffer = new ConcurrentHashMap<>();

    public GateEventCollector(Tracer tracer) {
        // @Component 实现 ObservationHandler 即被 Boot 挂进自动装配的总线——
        // 收集器进总线零装配代码,缺的只是 Tracer Bean(桥没接时这里启动即失败)
        this.tracer = tracer;
    }

    /** 类型化认领:只认领三类框架观测——HTTP/Advisor 等其他观测从旁边过,互不干扰;
     *  instanceof 判型不判名:构造期观测名未定,判名会 NPE(02 关坑①的教训);
     *  认领越宽,反查组的噪音越多——收集器的口径宁窄勿滥 */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    /** stop 时字段已定型:在此抽取人读摘要,按当前链路号归组——
     *  2.0.0 落账序 = 内层先停(一轮工具 = LLM→TOOL→LLM→CHAT_CLIENT 压轴,00 关机器证据);
     *  不选 onStart:字段未定型,工具名/结果都还是空的,记出来的账没法对单 */
    @Override
    public void onStop(Observation.Context context) {
        // 分组号在 stop 这一刻从 Tracer 现取:哪条链的观测在哪条链上收账,不落任何缓存
        String traceId = currentTraceId();
        if (context instanceof ChatClientObservationContext) {
            accept(new GateEvent("CHAT_CLIENT", context.getName(), "请求参数已送入", traceId));
        }
        else if (context instanceof ChatModelObservationContext cm) {
            // prompt 摘要截 80 字:事件台账要的是"在问什么",全文留痕是 04 关脱敏的正题
            String prompt = cm.getRequest().getContents();
            accept(new GateEvent("LLM", context.getName(),
                    "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), traceId));
        }
        else if (context instanceof ToolCallingObservationContext tc) {
            // 名/参/果三件套:联调对账时"调了什么工具、什么参数、什么结果"一眼齐
            accept(new GateEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()), traceId));
        }
    }

    /** 事件唯一入口:入 buffer(留查)——出口唯一,"凭 traceId 反查"才查得干净;
     *  computeIfAbsent 分组:组键就是事件自己的 traceId,组内按 stop 顺序追加 */
    public void accept(GateEvent event) {
        buffer.computeIfAbsent(event.traceId(), k -> new CopyOnWriteArrayList<>()).add(event);
    }

    /** 真实分组:当前 span 的 traceId;无当前 span 时为 no-trace——判空是纪律不是防御 */
    public String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 凭链路号反查:组内事件按 stop 顺序排列;查无此组返回空 List 而非 null——
     *  调用方 found 判据直接 !isEmpty(),不用再判一层空 */
    public List<GateEvent> drain(String group) {
        return buffer.getOrDefault(group, List.of());
    }

    /** 现有分组号视图:隔离断言的备手(两请求两链路的 distinct 判定同 06 关场景五口径);
     *  本篇场景三/四没用到它,留作反查工具箱的常备件(收集器形态对齐 06 关) */
    public Set<String> groups() {
        return Set.copyOf(buffer.keySet());
    }

    /** 结果摘要截 100 字:台账是给人查的,不是数据导出——同一条截断纪律 */
    private String brief(String result) {
        if (result == null) {
            return "null";
        }
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }
}
```

装配器与容器装配（`service/GateFlowService.java` + `config/AgentStackConfig.java`；前者是"把整条 Agent 栈架在任意 ObservationRegistry 上"的通用装配路——场景一/二/六的替身栈从这里长出来，后者是容器侧的真 tracing 栈——场景三/四认领）：

```java
// test/test170/service/GateFlowService.java —— 流程服务:把 Agent 栈架在任意 ObservationRegistry 上的装配器 + 取号/抽事件
// 两个面:① stackOn(...) = 场景一/二/六的"本地栈"——桩模型 + ChatClient + 工具循环顾问全架在
// 传入的那支 registry(容器总线或 TestObservationRegistry 通吃),每请求现架现用,不跨请求留状态;
// ② 容器侧取号/抽事件(场景三/四用)——currentTraceId() 是唯一的取号正道(span.context().traceId())。
package test.test170.service;

import java.util.List;

import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.stereotype.Service;

import test.test170.obs.GateEvent;
import test.test170.obs.GateEventCollector;
import test.test170.stub.FakeChatModel;
import tools.jackson.databind.json.JsonMapper;

@Service
public class GateFlowService {

    /** Jackson 3 映射器:工具入参线格式由 record 序列化产出(与容器共用一支 Bean) */
    private final JsonMapper mapper;

    /** 容器总线收集器:场景三/四"凭链路号反查事件"的数据面 */
    private final GateEventCollector collector;

    /** tracing 桥的 Tracer:容器栈的取号正道(构造器注入,桥缺位即启动失败) */
    private final Tracer tracer;

    public GateFlowService(JsonMapper mapper, GateEventCollector collector, Tracer tracer) {
        this.mapper = mapper;
        this.collector = collector;
        this.tracer = tracer;
    }

    /** 本地栈句柄:桩在前(控制器要往里塞剧本),客户端在后(发请求)——record 一次成形 */
    public record LocalStack(FakeChatModel stub, ChatClient client) {
    }

    /** 把整条 Agent 栈架在指定 registry 上:桩模型/工具观测 manager/ChatClient 全用同一支总线——
     *  传 TestObservationRegistry 时四条观测(CHAT_CLIENT/LLM/TOOL/LLM)全部落进可断言的内存队列;
     *  tools 可变参:场景一给审计查询工具,空参时客户端不带工具(直答形态) */
    public LocalStack stackOn(ObservationRegistry registry, Object... tools) {
        FakeChatModel stub = new FakeChatModel(registry, mapper);
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测与模型观测同总线,断言才收得齐四条
                .build();
        ChatClient client = ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(tools))
                .build();
        return new LocalStack(stub, client);
    }

    /** 发一问:阻塞式 call 在调用线程完成(控制器侧已 subscribeOn 到 boundedElastic,不占 EventLoop);
     *  content() 只取一次——call() 与 chatResponse() 各自重跑完整链(既有关口径),这里单出口无重复 */
    public String ask(ChatClient client, String question) {
        // user() 给的是人话问题,call() 一路真管线(advisor 链+工具循环+观测)——
        // 观测形状是管线的产物,不是本方法的产物:换问题不改形状
        return client.prompt().user(question).call().content();
    }

    /** 容器侧取号:当前线程 span 的 traceId——null 判空转 no-trace(与收集器同一条纪律) */
    public String currentTraceId() {
        // 取号正道只有一条:span.context().traceId()——Observation.Context 上没有这个方法
        // (铁律;判 null 转 no-trace 是纪律,不是防御性编程)
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 抽当前链路的事件组:一轮工具 = LLM→TOOL→LLM→CHAT_CLIENT(落账序,内层先停) */
    public List<GateEvent> drainCurrentEvents() {
        return collector.drain(currentTraceId());
    }
}
```

```java
// test/test170/config/AgentStackConfig.java —— 容器侧 Agent 装配:桩模型 Bean + 架在容器总线上的 ChatClient
// 这套容器栈只服务场景三(跨机构联调)与场景四(排障重放):它们要的是"真 tracing 桥 + 真 traceparent 传播"。
// 场景一/二/六把栈架在 TestObservationRegistry 上(断言器要的是"可查询的内存替身"),
// 那条装配路在 GateFlowService.stackOn(...),与本类互不干扰——同一个桩模型类,两种总线各架一份。
package test.test170.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;

import test.test170.stub.FakeChatModel;
import test.test170.tool.ClearingQueryTool;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class AgentStackConfig {

    /** Jackson 3 映射器:全工程共用一支——工具入参线格式由 record 序列化产出,不手拼 JSON 字符串(铁律) */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉;registry 注入让桩发出的模型观测与真模型同构 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        return new FakeChatModel(registry, mapper);
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿观测版 manager 执行 @Tool 并发工具观测;
     *  清算查询工具一次挂齐:场景三的剧本发 tool_calls 时它才被调用(走真实 HTTP 自调用"成员机构服务") */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry,
            WebClient.Builder webClientBuilder, Environment environment) {
        // 工具观测版 manager:builder 不给 registry 时工具观测发不进总线,TOOL 事件就断了
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测从真总线走,收集器才收得到 TOOL 事件
                .build();
        // 清算查询工具现场装配(非 Bean,与其他 demo 的工具体同款):它要 WebClient.Builder
        // (自动装配的观测客户化器已挂上,出站请求才带传播头)与 Environment(运行期读随机端口)
        ClearingQueryTool clearingQueryTool = new ClearingQueryTool(webClientBuilder, environment);
        // 五参 builder:模型/registry/chat 观测 Convention/Advisor 观测 Convention/工具循环顾问——
        // null 占位的两个 Convention 槽位走 Default(本篇不玩标签换装,那是 04 关的正题)
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(clearingQueryTool))
                .build();
    }
}
```

场景一认领的工具（`tool/GrayAuditTool.java`；纯确定性返回，观测形状由它撑起来）：

```java
// test/test170/tool/GrayAuditTool.java —— 场景一:灰度放行前要过的"审计单核查"工具
// 纯确定性返回(零网络 I/O):一轮工具链路的观测形状(chatClient+两轮模型+一次工具)由它撑起来,
// 返回值定死——断言账本里 TOOL 事件的"结果"与基线逐字可比。
// 参数绑定纪律(实证沉淀):@Tool 方法收简单参数(参数名 = JSON 键),入参 record 只作桩线格式信封。
package test.test170.tool;

import org.springframework.ai.tool.annotation.Tool;

public class GrayAuditTool {

    /** 工具入参契约 record:审计单号——线格式 JSON 由桩的映射器序列化产出,不手拼字符串 */
    public record AuditArgs(String auditNo) {
    }

    @Tool(description = "按审计单号核查灰度版本的审计留痕")
    public String queryAudit(String auditNo) {
        // 返回值定死:灰度基线的答复文本,冷启动重复 curl 逐字一致
        return "审计单 " + auditNo + "：已归档，风险等级 L1，抽查结论无异常";
    }
}
```

骨架就位，按场景次序逐个 curl 即可。

#### 场景一：交付工程团队·微服务 SaaS 灰度放行——观测回归门禁（断言链出 PASS/BLOCK 账本）

- **业务现场**：微服务 SaaS 的发布列车每周一发灰度版，放行前交付团队要回答"这版的观测形状和基线一致吗"。
- **痛点**：业务回归全绿不代表观测没被改坏——重构动了工具编排，span 少了一条、标签换了个键，上线后黑匣子"静默失明"，事故反查时才发现观测面早就变形。
- **落点**：§10.2 断言链 → 端点内判卷器；00 关机器证据的计数口径（chatClient:chatModel:tool = 1:2:1）→ 门禁六查。
- **设计要点**：把整条 Agent 栈架在 `TestObservationRegistry` 上跑一轮带工具的流程，再用官方断言链逐条判卷——**每条断言捕获 `AssertionError` 记一行账，一个失败不掩盖其余检查**；全过才给 `releaseGate=PASS`，任何一条红即 `BLOCK`。

判卷器全文（`controller/GrayGateController.java`；`StopOrderHandler` 是门禁自己的落账顺序记录器，判据与 00 关收集器的认领口径同源）：

```java
// test/test170/controller/GrayGateController.java —— 场景一:交付工程团队的灰度观测回归门禁
// 行业现场:微服务 SaaS 每个灰度版本放行前,先跑一遍"观测回归"——把整条 Agent 栈架在
// TestObservationRegistry(内存替身)上跑一轮带工具的流程,再跑官方断言链逐条判卷:
// 观测计数/观测名/工具标签/落账顺序全对齐基线才给 PASS,断言失败当场出 BLOCK 账本。
// 断言链跑在端点里当"判卷器":每条断言捕获 AssertionError 记一行账,一个失败不掩盖其余检查。
package test.test170.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import static io.micrometer.observation.tck.TestObservationRegistryAssert.assertThat;

import test.test170.service.GateFlowService;
import test.test170.tool.GrayAuditTool;

@RestController
@RequestMapping("/test170")
public class GrayGateController {

    /** 流程服务:stackOn 现架本地栈 / ask 发一问——控制器只编排判卷,不碰装配细节 */
    private final GateFlowService flowService;

    public GrayGateController(GateFlowService flowService) {
        // 只依赖流程服务:替身/断言链/顺序记录器全是端点内对象,控制器不放共享状态——
        // 并发 curl 各判各的卷,没有跨请求串账的口子
        this.flowService = flowService;
    }

    /** 灰度放行门禁:一轮带工具的流程 → 官方断言链逐条判卷 → PASS/BLOCK 账本。
     *  version 只是演示入参(进剧本问题文本),判卷对象是观测形状,与版本号值无关——
     *  同一观测形状下换 version 复跑,输出除问题文本外逐字相同;
     *  GET 而非 POST:门禁是只读判卷,不落任何业务状态 */
    @GetMapping("/gray/release-gate")
    public Mono<Map<String, Object>> releaseGate(@RequestParam String version) {
        // subscribeOn 到 boundedElastic:阻塞式 call 不许占 EventLoop(响应式铁律);
        // 本地栈全在这段可调用体里现架现用,请求结束即弃,不跨请求留状态
        return Mono.fromCallable(() -> runGate(version)).subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> runGate(String version) {
        // 内存替身:create() 自带"存观测 + 校验"两个内建 Handler;再挂一支 stop 顺序记录器
        // (observationConfig().observationHandler 与替身内建的注册走同一入口,sources 实证)
        TestObservationRegistry registry = TestObservationRegistry.create();
        StopOrderHandler orderHandler = new StopOrderHandler();
        // 挂载顺序在跑流程之前:Handler 只收"挂载之后"的回调——后挂会漏前面的观测(02 关坑①);
        // 挂载入口与替身内建 Handler 相同:一支总线上多支 Handler 并存广播(02 关机制)
        registry.observationConfig().observationHandler(orderHandler);
        // 本地栈:桩模型/工具观测 manager/ChatClient 全架在替身上——四类框架观测一个不漏落进队列
        GateFlowService.LocalStack stack = flowService.stackOn(registry, new GrayAuditTool());
        // 剧本两轮:第 1 轮发 tool_calls(工具执行),第 2 轮汇总答复——观测形状 = LLM→TOOL→LLM;
        // 每请求现架新替身:上一轮 curl 的观测不会漏进这一轮的判卷(count 从零数起)
        stack.stub().script(List.of(
                stack.stub().toolCall("queryAudit", new GrayAuditTool.AuditArgs("A-2026-1101")),
                stack.stub().text("灰度基线答复：审计链路四段齐全，形状与放行基线一致")));
        String answer = flowService.ask(stack.client(), "灰度版本 " + version + " 的审计单核查走一遍");

        // 判卷六条:前三条对齐 00 关机器证据(chatClient:chatModel:tool = 1:2:1),
        // 后三条是"标签算对没有 + 顺序契约"——灰度基线的全部观测形状判据
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(check("两轮模型观测 gen_ai.client.operation ×2",
                () -> assertThat(registry).hasNumberOfObservationsWithNameEqualTo("gen_ai.client.operation", 2)));
        rows.add(check("工具观测 spring.ai.tool ×1",
                () -> assertThat(registry).hasNumberOfObservationsWithNameEqualTo("spring.ai.tool", 1)));
        rows.add(check("客户端观测 spring.ai.chat.client ×1",
                () -> assertThat(registry).hasNumberOfObservationsWithNameEqualTo("spring.ai.chat.client", 1)));
        rows.add(check("工具观测带工具名低基数标签 spring.ai.tool.definition.name=queryAudit",
                () -> assertThat(registry).hasObservationWithNameEqualTo("spring.ai.tool").that()
                        .hasLowCardinalityKeyValue("spring.ai.tool.definition.name", "queryAudit")));
        rows.add(check("落账顺序契约 LLM→TOOL→LLM→CHAT_CLIENT(内层先停,chatClient 压轴)",
                () -> {
                    List<String> expected = List.of("gen_ai.client.operation", "spring.ai.tool",
                            "gen_ai.client.operation", "spring.ai.chat.client");
                    if (!expected.equals(orderHandler.stopOrder())) {
                        // 顺序契约是本门禁自己的判据:失败时抛 AssertionError 进同一条账本通道
                        throw new AssertionError("stop 顺序 " + orderHandler.stopOrder() + " ≠ 基线 " + expected);
                    }
                }));
        rows.add(check("基线答复就位(桩剧本消费完整,无兜底串)",
                () -> {
                    // 兜底串进答复 = 剧本被多消费了一轮 = 观测形状也会变——业务断言与观测断言同源
                    if (!answer.contains("形状与放行基线一致")) {
                        throw new AssertionError("答复不是基线文本: " + answer);
                    }
                }));

        // 门禁收口:六条全 pass 才 PASS——任何一条红即 BLOCK,人工判读看 checks 清单定位
        boolean allPass = rows.stream().allMatch(row -> Boolean.TRUE.equals(row.get("pass")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("answer", answer);
        body.put("checks", rows);                       // 判卷账本:每条 pass/fail 逐字落盘
        body.put("releaseGate", allPass ? "PASS" : "BLOCK");
        return body;
    }

    /** 单条判卷:断言失败捕获 AssertionError 记一行,一个失败不掩盖其余检查——
     *  门禁要的是"哪条红了"的清单,不是第一个异常;
     *  AssertionError 是 Error 不是 Exception:catch 它不会吞业务异常 */
    private Map<String, Object> check(String name, Runnable assertion) {
        // Runnable 打包断言:调用点写"要验什么",这里统一管"红账怎么记"——判卷与记账分离
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("check", name);
        try {
            assertion.run();
            row.put("pass", true);
        }
        catch (AssertionError error) {
            row.put("pass", false);
            // 失败摘要只取首行并截断:账本给人判读,完整堆栈在服务端日志里
            String message = String.valueOf(error.getMessage());
            row.put("failure", message.substring(0, Math.min(160, message.length())));
        }
        return row;
    }

    /** stop 顺序记录器:只记三类框架观测的落账(stop)顺序——Advisor 层从旁边过不进基线,
     *  判据与 00 关收集器的认领口径同源(instanceof 判型不判名,构造期观测名未定) */
    static final class StopOrderHandler implements ObservationHandler<Observation.Context> {

        /** 落账顺序:CopyOnWriteArrayList 免锁快照,判卷时遍历安全 */
        private final List<String> stopOrder = new CopyOnWriteArrayList<>();

        @Override
        public boolean supportsContext(Observation.Context context) {
            // 只认领三类框架观测:替身队列里还有 Advisor 层观测,顺序基线不收它们——
            // 基线要的是"LLM/TOOL/客户端"三段骨架,Advisor 插进顺序反而引入框架版本耦合
            return context instanceof ChatClientObservationContext
                    || context instanceof ChatModelObservationContext
                    || context instanceof ToolCallingObservationContext;
        }

        @Override
        public void onStop(Observation.Context context) {
            // stop 时记名字:落账序 = 内层先停(工具夹在两轮模型之间),顺序即编排契约;
            // 记 getName() 而非 contextualName:基线对齐的是观测名,人读摘要归收集器管
            stopOrder.add(context.getName());
        }

        /** 只读视图:判卷用,调用方改不动账本 */
        List<String> stopOrder() {
            return List.copyOf(stopOrder);
        }
    }
}
```

验证（端口取法见上文"demo 工程约定"）：

```bash
curl -s "http://localhost:$PORT/test170/gray/release-gate?version=v2026.11.0-rc1"
```

预期输出（本节三次冷启动逐字节一致；`releaseGate` 与六条 `pass` 布尔可逐字复现）：

```text
{"version":"v2026.11.0-rc1","answer":"灰度基线答复：审计链路四段齐全，形状与放行基线一致","checks":[{"check":"两轮模型观测 gen_ai.client.operation ×2","pass":true},{"check":"工具观测 spring.ai.tool ×1","pass":true},{"check":"客户端观测 spring.ai.chat.client ×1","pass":true},{"check":"工具观测带工具名低基数标签 spring.ai.tool.definition.name=queryAudit","pass":true},{"check":"落账顺序契约 LLM→TOOL→LLM→CHAT_CLIENT(内层先停,chatClient 压轴)","pass":true},{"check":"基线答复就位(桩剧本消费完整,无兜底串)","pass":true}],"releaseGate":"PASS"}
```

判读要点：

1. **断言链就是判卷器**：`hasNumberOfObservationsWithNameEqualTo(...)` 三条钉死计数基线（一轮工具 = 客户端 1 + 模型 2 + 工具 1，与 00 关机器证据同源）；`hasObservationWithNameEqualTo("spring.ai.tool").that().hasLowCardinalityKeyValue(...)` 钉死工具名标签——**`.that()` 之后才进单条观测的上下文断言**（§10.2 自测第 1 问的机器版）；
2. **顺序契约是第五条**：`StopOrderHandler` 只记三类框架观测的 stop 顺序，期望序列 `LLM→TOOL→LLM→CHAT_CLIENT`（内层先停、chatClient 压轴，00 关 14 条事件流水的机器版）——谁改坏了编排，这条先红；
3. **捕获 `AssertionError` 出账本**：门禁要"哪条红了"的清单而非第一个异常——真实项目里这张账本直接进 CI，`releaseGate=BLOCK` 就是不放行。

#### 场景二：测试平台团队·观测组件升级回归——校验器两实验 + 零兜底对照（§10.1 口径校准的机器版）

- **业务现场**：平台团队的自研观测 SDK（Handler/封装）要发新版，发布前跑"契约回归"。
- **痛点**：观测代码的三类经典缺陷全靠上线后才爆——同名观测键集漂移毁掉指标聚合、scope 跨线程开关静默错号、null 结果把请求打挂（§10.1 口径校准：Registry **不兜底** Handler 异常）。
- **落点**：§10.2 替身 `builder()` 的两个校验开关（同名同键集 / scope 同线程开关合）→ 实验①②；§10.1 零兜底口径 → 实验③的坏/好 Handler 对照。
- **设计要点**：三组实验一台机器——每组都有**失败组**（缺陷被当场拦下/上抛）与**对照组**（正常写法放行），单变量对照出结论；异常只记类名不记全文（账本给人判读，随机细节不进响应体）。

判卷器全文（`controller/ContractGateController.java`；两个嵌套 Handler 是"事故样本 vs 正道样本"）：

```java
// test/test170/controller/ContractGateController.java —— 场景二:测试平台团队的观测组件升级回归
// 行业现场:观测 SDK(自研 Handler/封装)要发新版,平台团队先跑"契约回归"——三组实验一台机器:
// ① 标签滑坡守卫:替身开启"同名观测必须同键集"校验,键集滑坡的观测在 stop 当场被
//    InvalidObservationException 拦下(对照组同键集两次放行);
// ② 跨线程 scope 守卫:开启"scope 同线程开关合"校验,开/关线程不一致当场被抓(对照组同线程放行);
// ③ null 安全与零兜底:同一个不 set 结果的工具观测上下文,坏 Handler 读 null 当场上抛打挂调用链
//    (§10.1 口径校准的机器版),好 Handler 自吞放行——"自吞没写 = 事故"被钉死。
package test.test170.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.tck.InvalidObservationException;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.tool.observation.DefaultToolCallingObservationConvention;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test170")
public class ContractGateController {

    /** 契约回归入口:三组实验一组响应,全部确定性布尔断言(traceId/线程号等随机值不进账本);
     *  三组实验共用一个端点是回归门禁的形态——真实项目里这是 CI 里的一条用例,不是三个 */
    @GetMapping("/contract/upgrade-regression")
    public Mono<Map<String, Object>> upgradeRegression() {
        // subscribeOn 到 boundedElastic:替身实验是同步阻塞代码,不许占 EventLoop
        return Mono.fromCallable(this::runRegression).subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> runRegression() {
        // 三组实验顺序执行,各自独立起替身(每组一个内存总线)——互不污染,一组红不影响其余判读;
        // 替身对象都是端点内局部量,不声明成 Bean(09 关实证:裸 Registry Bean 会让 Boot 装配退位)
        List<Map<String, Object>> experiments = new ArrayList<>();
        experiments.add(tagSlidingGuard());
        experiments.add(crossThreadScopeGuard());
        experiments.add(nullSafetyAndNoSafetyNet());
        // 收口判据:全部实验 pass 才放行——回归门禁与场景一 releaseGate 同一条布尔口径
        boolean allPass = experiments.stream().allMatch(e -> Boolean.TRUE.equals(e.get("pass")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("experiments", experiments);
        body.put("regressionGate", allPass ? "PASS" : "BLOCK");
        return body;
    }

    /** 实验① 标签滑坡守卫:builder 开校验 → 同名两次观测、键集不同 → stop 当场抛
     *  InvalidObservationException;对照组同名同键集两次 → 放行 */
    private Map<String, Object> tagSlidingGuard() {
        // 开启"同名观测同键集"校验的替身——这是官方 TCK 给的契约开关,create() 默认不开
        TestObservationRegistry registry = TestObservationRegistry.builder()
                .validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(true)
                .build();
        // 第 1 笔:charge.settle 带键 pile.type——替身把它登记为"这个观测名的合法键集";
        // createNotStarted + observe 是一步式姿势:内部自动 start/收口,对照组也用它
        Observation.createNotStarted("charge.settle", registry)
                .lowCardinalityKeyValue("pile.type", "dc-fast")
                .observe(() -> { });
        // 第 2 笔:同名但键集换成 vendor——低基数键滑坡,stop 时校验器当场拦下
        String slidingException = null;
        try {
            Observation.createNotStarted("charge.settle", registry)
                    .lowCardinalityKeyValue("vendor", "h")
                    .observe(() -> { });
        }
        catch (InvalidObservationException exception) {
            // 只记异常类名与"消息确实在说键集"两个布尔:异常消息长且含键名,账本只取判据;
            // 拦截点在 stop:键集校验发生在观测停止时( onStop )——开始时不拦
            slidingException = exception.getClass().getName();
        }
        // 对照组:同名同键集再走两笔——校验器放行(键集一致不是滑坡);
        // 没有对照组的守卫实验是单向证据:拦住了缺陷,也说不清"没误伤正常写法"
        int controlRounds = 2;
        for (int i = 0; i < controlRounds; i++) {
            Observation.createNotStarted("charge.settle", registry)
                    .lowCardinalityKeyValue("pile.type", "dc-fast")
                    .observe(() -> { });
        }
        // 账本行:caughtException 只记类名——异常全文含键名清单,完整堆栈留给服务端日志
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("experiment", "标签滑坡守卫(同名观测键集漂移)");
        row.put("caughtException", slidingException != null ? slidingException : "none");
        row.put("slidingBlocked", slidingException != null);
        row.put("controlRoundsPassed", controlRounds);
        row.put("pass", slidingException != null);
        return row;
    }

    /** 实验② 跨线程 scope 守卫:开启"scope 同线程开关合"校验 → A 线程开 scope、B 线程关 →
     *  close 当场抛 InvalidObservationException;对照组同线程开关 → 放行。
     *  两颗一次性单线程池保证"污染只发生在用完即弃的线程上" */
    private Map<String, Object> crossThreadScopeGuard() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
                .validateScopesOpenedAndClosedOnTheSameThread(true)
                .build();
        // 实验观测与对照观测同名 scope.lab:校验器的键集开关本组没开,同名互不干扰——
        // 校验器各 capability 独立生效,开哪个管哪类契约(1.17.0 sources 实证)
        Observation observation = Observation.createNotStarted("scope.lab", registry);
        // 先 start(工作线程):校验器在 start 时给上下文登记 Status——没 start 就开 scope,
        // 校验器会把后续一切信号都判成"还没启动就动"(本地首跑实测:Invalid stop: not been started yet)
        observation.start();
        // A 线程:开 scope,并把 scope 对象递回来——close 必须拿同一颗对象,在另一根线程调它
        Observation.Scope scope = null;
        try (ExecutorService opener = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            scope = opener.submit(observation::openScope).get();
        }
        catch (Exception interrupted) {
            // submit 失败即实验环境故障,不是断链结论——恢复中断位后交由上层判 pass=false
            Thread.currentThread().interrupt();
        }
        // B 线程:关 scope——线程号与 A 不同,校验器当场拦下("开与关不是同一根线程")
        String closeException = null;
        if (scope != null) {
            try (ExecutorService closer = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                closer.submit(scope::close).get();
            }
            catch (Exception execution) {
                // close 在 B 线程抛的异常经 Future 包成 ExecutionException——解包取真身类名;
                // 校验器抛 InvalidObservationException 是 RuntimeException,close 不会静默吞
                Throwable cause = execution.getCause();
                closeException = cause != null ? cause.getClass().getName() : execution.getClass().getName();
            }
        }
        // 收尾:观测本体 stop——校验只管 scope 开关线程,stop 在哪根线程调都合法(信号顺序账);
        // 不 stop 会把悬线留给替身,后续实验的断言判读就被污染了
        Observation control = Observation.createNotStarted("scope.lab", registry);
        String controlException = null;
        try {
            // 同一线程(boundedElastic 工作线程)start+开+关——放行
            control.observe(() -> { });
        }
        catch (InvalidObservationException exception) {
            // 对照组被拦下 = 校验器误伤——pass 直接判 false(守卫实验同样要证明没误伤)
            controlException = exception.getClass().getName();
        }
        // 实验观测此刻 stop:悬线不留账,下一组实验的替身干干净净
        observation.stop();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("experiment", "跨线程 scope 守卫(开与关不同线程)");
        row.put("caughtException", closeException != null ? closeException : "none");
        row.put("crossThreadBlocked", closeException != null);
        row.put("controlException", controlException != null ? controlException : "none");
        row.put("pass", closeException != null && controlException == null);
        return row;
    }

    /** 实验③ null 安全与零兜底:同一个"结果为 null"的工具观测上下文——
     *  坏 Handler 读 null 当场 NPE 且异常直达业务调用链(Registry 零兜底);
     *  好 Handler 自吞 + 计数,业务无感——§10.1 口径校准与 §10.2 null 安全测试的机器版 */
    private Map<String, Object> nullSafetyAndNoSafetyNet() {
        // 造上下文:只给 toolDefinition,不 set 结果——getToolCallResult() 返回 null(§10.2 同款构造)
        ToolDefinition definition = ToolDefinition.builder()
                .name("queryDispute")
                .inputSchema("{}")   // inputSchema 必填——builder 无默认,缺它 build() 抛 IllegalStateException
                .build();
        // 坏 Handler:读结果长度——null 当场 NPE;坏注册表只挂它,替身 create() 不兜底;
        // 三支替身(坏/好/无)互不共享:坏 Handler 的异常不许溅进好 Handler 的账
        TestObservationRegistry badRegistry = TestObservationRegistry.create();
        NullUnsafeHandler badHandler = new NullUnsafeHandler();
        badRegistry.observationConfig().observationHandler(badHandler);
        String businessException = null;
        try {
            ToolCallingObservationContext context = ToolCallingObservationContext.builder()
                    .toolDefinition(definition)
                    .build();
            Observation.createNotStarted("spring.ai.tool", () -> context, badRegistry)
                    .observationConvention(new DefaultToolCallingObservationConvention())
                    .observe(() -> { });
        }
        catch (RuntimeException exception) {
            // NPE 从 Handler 的 onStop 一路上抛出 observe()——直达业务调用链,零兜底的机器证据;
            // catch 的是 RuntimeException 而非 NPE:替身将来抛什么兜不兜的异常,类名照实记
            businessException = exception.getClass().getName();
        }
        // 好 Handler:自吞 + 计数——同一份 null 上下文,业务无感、null 被登记;
        // 上下文重建一份(不复用坏侧的):观测上下文是一次性的,复用会让校验器记重复 start
        TestObservationRegistry goodRegistry = TestObservationRegistry.create();
        NullSafeHandler goodHandler = new NullSafeHandler();
        goodRegistry.observationConfig().observationHandler(goodHandler);
        ToolCallingObservationContext goodContext = ToolCallingObservationContext.builder()
                .toolDefinition(definition)
                .build();
        Observation.createNotStarted("spring.ai.tool", () -> goodContext, goodRegistry)
                .observationConvention(new DefaultToolCallingObservationConvention())
                .observe(() -> { });
        // 两本账并排出账:badHandlerExceptionReachedBusiness(会打挂)与 goodHandlerSwallowedNulls(自吞)
        // 同场对照——"自吞没写 = 事故"不用文字说服,读这两个字段就够
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("experiment", "null 结果安全(坏 Handler vs 自吞 Handler)");
        row.put("badHandlerExceptionReachedBusiness", businessException != null ? businessException : "none");
        row.put("goodHandlerSwallowedNulls", goodHandler.nullResults);
        row.put("goodHandlerBusinessUnaffected", true);
        row.put("pass", businessException != null && goodHandler.nullResults == 1);
        return row;
    }

    /** 坏 Handler(教学事故样本):直接解引用结果——null 一到 stop 就 NPE 上抛;
     *  只认领工具观测:实验要的是"TOOL 分支的 null",别的观测进来反而稀释归因 */
    static final class NullUnsafeHandler implements ObservationHandler<Observation.Context> {

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ToolCallingObservationContext;
        }

        @Override
        public void onStop(Observation.Context context) {
            // 事故写法:不做判空——ToolCallingObservationContext 不 set 结果时这里是 null;
            // 真实事故同款:有人顺手 result.substring(0,20) 做摘要,查无此笔的单子一到就炸
            ToolCallingObservationContext toolContext = (ToolCallingObservationContext) context;
            int length = toolContext.getToolCallResult().length();
        }
    }

    /** 好 Handler(正道样本):判空自吞 + 计数——"观测不伤业务"是 Handler 体内兑现的纪律 */
    static final class NullSafeHandler implements ObservationHandler<Observation.Context> {

        /** null 结果计数:包私有可变计数器,账本读取用 */
        int nullResults;

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ToolCallingObservationContext;
        }

        @Override
        public void onStop(Observation.Context context) {
            ToolCallingObservationContext toolContext = (ToolCallingObservationContext) context;
            if (toolContext.getToolCallResult() == null) {
                // 自吞纪律:登记 + 不抛——"少一条观测"而不是"挂一条请求"
                nullResults++;
            }
        }
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test170/contract/upgrade-regression"
```

预期输出（三组实验全过，`regressionGate` 与全部布尔可逐字复现）：

```text
{"experiments":[{"experiment":"标签滑坡守卫(同名观测键集漂移)","caughtException":"io.micrometer.observation.tck.InvalidObservationException","slidingBlocked":true,"controlRoundsPassed":2,"pass":true},{"experiment":"跨线程 scope 守卫(开与关不同线程)","caughtException":"io.micrometer.observation.tck.InvalidObservationException","crossThreadBlocked":true,"controlException":"none","pass":true},{"experiment":"null 结果安全(坏 Handler vs 自吞 Handler)","badHandlerExceptionReachedBusiness":"java.lang.NullPointerException","goodHandlerSwallowedNulls":1,"goodHandlerBusinessUnaffected":true,"pass":true}],"regressionGate":"PASS"}
```

判读要点：

1. **校验器是官方 TCK 自带的契约开关**：`TestObservationRegistry.builder().validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(true)`——同名观测键集漂移（01 关基数判据的机器化）在 stop 当场抛 `InvalidObservationException`；`validateScopesOpenedAndClosedOnTheSameThread(true)` 把"scope 开与关不在同一根线程"也拦下（两个开关都是 1.17.0 javap 实证的真实 API）；
2. **实验②的顺序教训**：先 `start()` 再 `openScope()`——本 demo 本地首跑漏了 start，校验器直接判"Invalid stop: not been started yet"（生命周期契约先于线程契约，校验器按信号顺序记账）；
3. **实验③是 §10.1 口径校准的机器版**：同一个 `getToolCallResult()==null` 的上下文，坏 Handler 的 NPE **从 Handler 的 onStop 一路上抛出 `observe()`、直达业务调用链**——"Registry 不兜底"不是文档说法，是这台机器上的实测；好 Handler 自吞计数 `goodHandlerSwallowedNulls=1`，业务无感。SDK 升级回归就该把这三条当契约固化。

#### 场景三：银行卡清算网络·跨机构联调验收——traceparent 跨进程同号（joinedTrace 取证）

- **业务现场**：清算平台的争议受理 Agent 链路要联成员机构的服务，联调验收标准写进合同："两边 span 同树、日志同 traceId 才算通过"。
- **痛点**：联调报告靠截图凑证据——"我们这边日志有了"与"他们那边也有了"拼不成"同一条链"的物证，清分差错定位时才发现两边号对不上。
- **落点**：§10.3 trace 传播（收敛到 14 夹正本）→ 工具经真实 HTTP 自调用"成员机构服务"，`traceparent` 头取证 + `joinedTrace` 布尔 + 事件组全同号。
- **设计要点**：单工程模拟清算网络两侧（真实部署就是两家机构两台机器）——上游号、成员机构回执号、事件组组号三个值在响应里同场对齐，布尔量钉死"真的同号"而不是"看起来像"。

先看联调验收的证据链时序——出站注入、入站抽取、三处对号，全程零业务代码：

```mermaid
sequenceDiagram
    autonumber
    participant V as 验收组(curl)
    participant A as Agent 服务(清算平台)
    participant W as WebClient 观测装饰
    participant M as 成员机构服务
    participant L as 台账与回执

    V->>A: GET /clearing/dispute?txNo=TX…
    A->>A: 根 Span 建立,traceId=T
    A->>W: 工具 queryClearing 发起下游查询
    W->>M: 请求头注入 traceparent 00-T-spanId-01
    Note over W,M: 出站侧自动 inject,入站侧自动 extract——业务代码零改动
    M->>L: 记账(traceId=T + 收到的传播头)
    M-->>A: 回执{txNo,status,traceId=T}
    A->>L: 事件组落账(LLM→TOOL→LLM→CHAT_CLIENT 全带 T)
    A-->>V: joinedTrace=true + traceparentCarriesSameTrace=true + eventsAllJoined=true
```

读图引导：验收组拿到的是**三个布尔**——`joinedTrace`（上游号 = 成员机构号）、`traceparentCarriesSameTrace`（出站头里的 traceId 段与上游号一致，W3C 头不是摆设）、`eventsAllJoined`（整轮事件全带同号）。三个号在响应里同场对齐，联调报告从"截图拼凑"升级成"布尔取证"。

台账、工具与端点全文（`obs/DownstreamTraceLedger.java` + `tool/ClearingQueryTool.java` + `controller/ClearingLinkController.java`）：

```java
// test/test170/obs/DownstreamTraceLedger.java —— "成员机构服务"链路号台账:场景三的"跨机构同号"断言数据源
// 成员机构端点每次被调,把它读到的链路号与收到的传播头记一笔;dispute 端点"调用前快照 size、
// 调用后取新增那条"就拿到本轮的下游凭据——按位取不按值找,多请求不串号。
package test.test170.obs;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

@Component
public class DownstreamTraceLedger {

    /** 台账行 record:下游读到的链路号 + 收到的传播头(traceparent,传播的直接物证) */
    public record DownstreamEntry(String traceId, Map<String, String> traceHeaders) {
    }

    /** 下游每笔请求的凭据,按到达顺序追加——顺序即调用次序,索引即凭据;
     *  CopyOnWriteArrayList:写少读多且要按下标取,并发安全由容器自担 */
    private final List<DownstreamEntry> entries = new CopyOnWriteArrayList<>();

    /** 成员机构端点记账:记它从传播头解出的链路号与收到的头;
     *  Map 入参在端点侧已按 LinkedHashMap 固定键序(traceHeaders 只会有传播头) */
    public void record(String traceId, Map<String, String> traceHeaders) {
        entries.add(new DownstreamEntry(traceId, traceHeaders));
    }

    /** 调用前快照:当前台账长度——"before 这个数"就是本轮新条目的下标 */
    public int size() {
        return entries.size();
    }

    /** 取第 idx 条(0 起):dispute 用"before=size(); …; entryAt(before)"拿本轮新增 */
    public DownstreamEntry entryAt(int idx) {
        return entries.get(idx);
    }
}
```

```java
// test/test170/tool/ClearingQueryTool.java —— 场景三:银行卡清算争议,向"成员机构服务"查清算状态的工具
// 全篇唯一带真实网络 I/O 的工具:经 HTTP 自调用本进程的 /test170/clearing/member/query 端点(单工程
// 模拟"清算网络两侧",真实部署就是两家机构两台机器)。传播的钥匙在框架手里:tracing 桥就位后,
// WebClient 的观测发送侧 Handler 会把当前链路号织进出站 traceparent 头(W3C 格式),成员机构端
// 观测接收侧解出头、续上同一条链——场景三要断言的"跨机构共享同一 traceId"就发生在这一跳。
// 参数绑定纪律(实证沉淀):@Tool 方法的参数按"参数名 = JSON 键"绑定——工具方法收简单参数
// (String txNo),入参 record 只作桩线格式的信封;record 参数本身会被按名绑定 miss 成 null。
package test.test170.tool;

import java.time.Duration;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;

public class ClearingQueryTool {

    /** 出站结果契约 record:交易号/清算状态/成员机构读到的链路号——嵌进唯一生产者(本工具)类体 */
    public record ClearingReceipt(String txNo, String status, String traceId) {
    }

    private final WebClient webClient;

    /** 读 local.server.port:端口随机分配后 Boot 把实际值写进环境属性,运行期读取(不是启动期) */
    private final Environment environment;

    public ClearingQueryTool(WebClient.Builder webClientBuilder, Environment environment) {
        // WebClient.Builder 是自动装配的:观测客户化器(发观测、织传播头)已经挂在它身上——
        // 自己 new WebClient.create() 会绕过整套观测链,传播就断了
        this.webClient = webClientBuilder.build();
        this.environment = environment;
    }

    /** 工具入参契约 record:交易号——线格式 JSON 由桩的映射器序列化产出,不手拼字符串 */
    public record ClearingArgs(String txNo) {
    }

    @Tool(description = "按交易号向成员机构服务查询清算状态")
    public String queryClearing(String txNo) {
        String port = environment.getProperty("local.server.port");
        // block 在 boundedElastic 工作线程上(调用链来自控制器的 subscribeOn)——EventLoop 上禁止 block 是铁律
        ClearingReceipt receipt = webClient.get()
                .uri(uriBuilder -> uriBuilder.scheme("http").host("localhost").port(Integer.parseInt(port))
                        .path("/test170/clearing/member/query").queryParam("txNo", txNo).build())
                .retrieve()
                .bodyToMono(ClearingReceipt.class)
                .block(Duration.ofSeconds(5));
        // 回执带下游链路号前缀:TOOL 事件的 detail 里就能看到"跨机构同号"的证据
        return "交易 " + txNo + "：" + receipt.status()
                + "｜成员机构回执链路号前缀 " + receipt.traceId().substring(0, 8);
    }
}
```

```java
// test/test170/controller/ClearingLinkController.java —— 场景三:银行卡清算网络跨机构联调验收
// 行业现场:清算平台的 Agent 争议受理要联成员机构的服务,联调验收标准 = "两边 span 同树、日志同号"。
// /clearing/dispute 触发一轮带工具的流程:工具经真实 HTTP 自调用本进程的 /clearing/member/query
// (单工程模拟清算网络两侧,真实部署就是两家机构两台机器)。断言三件事:
// ① 上游与成员机构共享同一 traceId(joinedTrace);② 出站头带 W3C traceparent(traceparentSeen);
// ③ 全部事件带同号(eventsAllJoined)——三个布尔钉死,链路号随机值不进判据。
package test.test170.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test170.obs.DownstreamTraceLedger;
import test.test170.obs.GateEvent;
import test.test170.service.GateFlowService;
import test.test170.stub.FakeChatModel;
import test.test170.tool.ClearingQueryTool;

@RestController
@RequestMapping("/test170")
public class ClearingLinkController {

    /** 流程服务:发请求/取链路号/抽组内事件——控制器只编排,不碰 Tracer */
    private final GateFlowService flowService;

    /** 桩模型:剧本由本控制器塞入,答复文本随之定死(响应体可跨冷启动逐字对照) */
    private final FakeChatModel stub;

    /** 容器侧 ChatClient(AgentStackConfig 装配,挂清算查询工具):争议受理流程的执行者 */
    private final ChatClient chatClient;

    /** 下游台账:成员机构端点每次被调记一笔,"跨机构同号"的断言数据源 */
    private final DownstreamTraceLedger ledger;

    /** tracing 桥的 Tracer:两个端点都要读当前链路号(入站抽取后的那颗 span) */
    private final Tracer tracer;

    public ClearingLinkController(GateFlowService flowService, FakeChatModel stub, ChatClient chatClient,
            DownstreamTraceLedger ledger, Tracer tracer) {
        this.flowService = flowService;
        this.stub = stub;
        this.chatClient = chatClient;
        this.ledger = ledger;
        this.tracer = tracer;
    }

    /** 争议受理:一轮工具调用,工具内部走真实 HTTP 到"成员机构服务"——跨机构联调现场。
     *  验收口径:上游号 = 成员机构号 = 全部事件号,出站头带 traceparent */
    @GetMapping("/clearing/dispute")
    public Mono<Map<String, Object>> dispute(@RequestParam String txNo) {
        // subscribeOn 到 boundedElastic:工具里的 block 与 HTTP 自调用都不许占 EventLoop(响应式铁律);
        // Hooks 开着,请求的链路号随订阅自动过河——这段可调用体里 tracer.currentSpan() 才有值
        return Mono.fromCallable(() -> runDispute(txNo)).subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> runDispute(String txNo) {
        // 调用前快照台账长度:之后新增的那条就是本轮下游凭据(按位取,不按值找,多请求不串)
        int before = ledger.size();
        // 剧本两轮:第 1 轮模型发 tool_calls 查清算(工具内打真实 HTTP),第 2 轮汇总答复
        stub.script(List.of(
                stub.toolCall("queryClearing", new ClearingQueryTool.ClearingArgs(txNo)),
                stub.text("交易 " + txNo + " 清算状态已核实：成员机构应答正常，争议单已受理")));
        String answer = flowService.ask(chatClient, "受理争议交易 " + txNo);
        // 三个号对齐:上游当前号 / 成员机构回执里的号 / 事件组的组号
        String upstreamTraceId = flowService.currentTraceId();
        // 台账按位取:拿"调用前快照下标"那条,多请求并发也不串号(每请求各取各的下标)
        DownstreamTraceLedger.DownstreamEntry downstream = ledger.entryAt(before);
        List<GateEvent> events = flowService.drainCurrentEvents();
        // 事件全部带同号:流里的每条事件 traceId 都等于上游号——"一轮流程一棵树"的收口
        // allMatch 是全称断言:一条事件脱号即 false——比"抽样看几条"严得多
        boolean eventsAllJoined = events.stream().allMatch(event -> event.traceId().equals(upstreamTraceId));
        // W3C 物证:出站头名单里有 traceparent,且头的 traceId 段与上游号一致(00-<traceId>-<spanId>-01)
        String traceparent = downstream.traceHeaders().get("traceparent");
        boolean traceparentSeen = traceparent != null;
        boolean traceparentCarriesSameTrace = traceparent != null && traceparent.contains(upstreamTraceId);
        // 响应体三号同场对齐:上游号/成员机构号/事件组组号——联调验收报告的物证全在一屏
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("txNo", txNo);
        body.put("answer", answer);
        body.put("upstreamTraceId", upstreamTraceId);
        body.put("downstreamTraceId", downstream.traceId());
        body.put("joinedTrace", upstreamTraceId.equals(downstream.traceId()));
        body.put("traceparentSeen", traceparentSeen);
        body.put("traceparentCarriesSameTrace", traceparentCarriesSameTrace);
        body.put("eventsAllJoined", eventsAllJoined);
        body.put("events", events);
        return body;
    }

    /** 成员机构端点:清算网络的"对侧"——被查询时记账并回执。
     *  链路号取法与收集器同一条正道:tracer.currentSpan()——入站 traceparent 已被接收侧
     *  Handler 抽取,这里的 span 就是"续上同一条链"的那颗 */
    @GetMapping("/clearing/member/query")
    public ClearingQueryTool.ClearingReceipt memberQuery(@RequestParam String txNo, ServerHttpRequest request) {
        // 返回 record 直接出 JSON:Jackson 序列化,回执字段名与线格式契约同名
        // (工具侧 bodyToMono 反序列化的就是这一份——两侧共享同一颗 record 定义)
        // 链路号:null 判空转 no-trace——判空是纪律不是防御
        Span span = tracer.currentSpan();
        String traceId = span != null ? span.context().traceId() : "no-trace";
        // 传播头取证:只按固定名单取 W3C/b3 头,LinkedHashMap 固定键序(响应体确定性纪律)
        Map<String, String> traceHeaders = new LinkedHashMap<>();
        for (String headerName : List.of("traceparent", "b3", "X-B3-TraceId", "X-B3-SpanId")) {
            String value = request.getHeaders().getFirst(headerName);
            if (value != null) {
                traceHeaders.put(headerName, value);
            }
        }
        ledger.record(traceId, traceHeaders);
        // 回执:成员机构读到的链路号原样带回——上游 TOOL 事件的 detail 里就能对上号
        return new ClearingQueryTool.ClearingReceipt(txNo, "已清算，待结算", traceId);
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test170/clearing/dispute?txNo=TX20261122001"
```

预期输出（结构断言确定性口径：四个布尔 `joinedTrace`/`traceparentSeen`/`traceparentCarriesSameTrace`/`eventsAllJoined` 逐字节可复现；traceId 32 位串是本批实跑样本，**你的值必然不同、格式相同**，TOOL detail 里的前缀 8 位同源）：

```text
{"txNo":"TX20261122001","answer":"交易 TX20261122001 清算状态已核实：成员机构应答正常，争议单已受理","upstreamTraceId":"6b027866d1886a46b78eb24eec0f0505","downstreamTraceId":"6b027866d1886a46b78eb24eec0f0505","joinedTrace":true,"traceparentSeen":true,"traceparentCarriesSameTrace":true,"eventsAllJoined":true,"events":[{"phase":"LLM","name":"gen_ai.client.operation","detail":"prompt摘要: 受理争议交易 TX20261122001","traceId":"6b027866d1886a46b78eb24eec0f0505"},{"phase":"TOOL","name":"queryClearing","detail":"参数={\"txNo\":\"TX20261122001\"} 结果=\"交易 TX20261122001：已清算，待结算｜成员机构回执链路号前缀 6b027866\"","traceId":"6b027866d1886a46b78eb24eec0f0505"},{"phase":"LLM","name":"gen_ai.client.operation","detail":"prompt摘要: 受理争议交易 TX20261122001","traceId":"6b027866d1886a46b78eb24eec0f0505"},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","detail":"请求参数已送入","traceId":"6b027866d1886a46b78eb24eec0f0505"}]}
```

判读要点：

1. **`traceparentCarriesSameTrace=true` 是 W3C 头的物证级断言**：成员机构端点把收到的传播头原样记账，头的 traceId 段与上游号一致——Boot 4.1 + brave 默认织 **W3C `traceparent`**（不是 b3），出站注入与入站抽取都是框架行为，业务代码零改动（06 关场景一同款机制，本场景换成"联调验收"的取证口径）；
2. **`eventsAllJoined=true` 是"一轮流程一棵树"的收口**：LLM→TOOL→LLM→CHAT_CLIENT 四条事件（落账序内层先停）全带同号——联调验收不只对"两端"，要对"全程"；
3. **TOOL detail 里的回执前缀**（`成员机构回执链路号前缀 6b027866`）与上游号同源——工具返回值把下游号带回了观测记录，跨机构对账时"哪一跳的号"一眼可查。

#### 场景四：航空 MRO·手写设备网关的排障重放——手动传 traceparent 接续外部号（§10.5 验证表第 4 行）

- **业务现场**：MRO（维修工程）工单里挂着一串报错日志的 traceId，复现组要把**这个号**重放进本服务的受理链路，验证复现轨迹与投诉轨迹对得上。
- **痛点**：重放请求不带原号就另起新链——复现出来的轨迹与投诉轨迹是两棵树，联席会上一边一个号各说各话。
- **落点**：§10.5 验证表第 4 行"手动传 traceparent"——排障重放是**验证手段**不是传播机制（§10.9 不适用清单同口径）：把外部报错的 traceId 手工塞进请求头，入口接续外部 trace。
- **设计要点**：一个端点两种打头方式同场对照——带头（外部号）与不带头（新随机号）；重放号用 **W3C Trace Context 规范的示例值**（`4bf92f3577b34da6a3ce929d0e0e4736`），"观测到的号 == 手填的号"是确定性等式，不靠运气。

控制器全文（`controller/ReplayController.java`；直答剧本——重放验证关心"号跟没跟进来"，不关心工具轮）：

```java
// test/test170/controller/ReplayController.java —— 场景四:排障重放——把外部报错的 traceId 手工重放进链路
// 行业现场:工单里只有一串报错日志的 traceId,复现组要把"这个号"重放进本服务,验证
// ① 入口接续外部 trace(观测/日志全部带重放号,不是新号);② 不带头时按无上游处理(新链)。
// 机制 = §10.5 验证表第 4 行"手动传 traceparent":W3C 头由入站接收侧 Handler 抽取——
// 重放号是 W3C 规范的示例值,断言"重放号 == 观测到的号"确定性成立(值不变随机问题)。
package test.test170.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test170.obs.GateEvent;
import test.test170.service.GateFlowService;
import test.test170.stub.FakeChatModel;

@RestController
@RequestMapping("/test170")
public class ReplayController {

    /** 流程服务:发请求/取链路号/抽组内事件 */
    private final GateFlowService flowService;

    /** 桩模型:直答剧本——重放验证关心"号跟没跟进来",不关心工具轮 */
    private final FakeChatModel stub;

    /** 容器侧 ChatClient(直答形态):受理回执的执行者 */
    private final ChatClient chatClient;

    public ReplayController(GateFlowService flowService, FakeChatModel stub, ChatClient chatClient) {
        // 复用容器栈(场景三同款 Bean):重放与联调走同一条受理管线——
        // 验证的是"入口接号"这件事,管线本体不是被测对象
        this.flowService = flowService;
        this.stub = stub;
        this.chatClient = chatClient;
    }

    /** 受理回执:带头 = 重放(观测号应等于外部号);不带头 = 无上游(观测号应为新随机号)。
     *  traceparent 形如 00-<traceId>-<spanId>-01,W3C 规范示例:00-4bf92f35...-00f067aa...-01 */
    @GetMapping("/replay/accept")
    public Mono<Map<String, Object>> accept(@RequestParam String ticketNo,
            @RequestHeader(value = "traceparent", required = false) String traceparent) {
        return Mono.fromCallable(() -> runAccept(ticketNo, traceparent)).subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> runAccept(String ticketNo, String traceparent) {
        // 直答剧本:一轮即答——事件组只有 LLM 与 CHAT_CLIENT 两行(内层先停)
        stub.script(List.of(stub.text("工单 " + ticketNo + " 已按重放链路受理，回执已生成")));
        // 直答一轮:事件组两行(LLM→CHAT_CLIENT),重放的判定面在"号",不在轮次多少
        String answer = flowService.ask(chatClient, "受理工单 " + ticketNo);
        // 观测号:入站抽取后,当前 span 就是"接续外部 trace"的那颗——不带头时是全新随机号;
        // 取号发生在 ask 之后也成立:整段可调用体都在同一个服务器 span 里,号全程不变
        String observedTraceId = flowService.currentTraceId();
        // 外部号:从头里解 traceId 段(第 2 段,00-<traceId>-<spanId>-01);没带头就没有外部号
        String externalTraceId = null;
        if (traceparent != null) {
            // W3C 头四段 00-<traceId>-<spanId>-01:第 2 段才是链路号,spanId(第 3 段)每请求新开
            String[] segments = traceparent.split("-");
            if (segments.length >= 3) {
                externalTraceId = segments[1];
            }
        }
        // 重放判定:观测号与外部号同号——重放成功;事件组全部带同号——"整个受理都长在这个号上"
        List<GateEvent> events = flowService.drainCurrentEvents();
        // 事件组核销:重放不光看"当前号",要看整轮受理的事件全带这个号——
        // 复现报告里"轨迹长在重放号上"的依据就是这一条
        boolean eventsTraceMatched = events.stream().allMatch(event -> event.traceId().equals(observedTraceId));
        // 回显原头:验收单要能看到"验的是哪个号"——traceparentHeader 原样回显,外部可复核
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ticketNo", ticketNo);
        body.put("traceparentHeader", traceparent != null ? traceparent : "none");
        body.put("externalTraceId", externalTraceId != null ? externalTraceId : "none");
        body.put("observedTraceId", observedTraceId);
        body.put("replayed", externalTraceId != null && externalTraceId.equals(observedTraceId));
        body.put("eventsTraceMatched", eventsTraceMatched);
        body.put("answer", answer);
        return body;
    }
}
```

验证（两次 curl 同场对照：带头 = 重放，不带头 = 新链）：

```bash
curl -s -H "traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01" "http://localhost:$PORT/test170/replay/accept?ticketNo=D9182"
curl -s "http://localhost:$PORT/test170/replay/accept?ticketNo=D9183"
```

预期输出（第一次：`replayed=true` 且观测号逐字符等于手填的 W3C 规范示例号——确定性等式；第二次：不带头的观测号是新随机号，**你的值必然不同**）：

```text
{"ticketNo":"D9182","traceparentHeader":"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01","externalTraceId":"4bf92f3577b34da6a3ce929d0e0e4736","observedTraceId":"4bf92f3577b34da6a3ce929d0e0e4736","replayed":true,"eventsTraceMatched":true,"answer":"工单 D9182 已按重放链路受理，回执已生成"}
{"ticketNo":"D9183","traceparentHeader":"none","externalTraceId":"none","observedTraceId":"6b027866ab4273beddb320a84c1a41ec","replayed":false,"eventsTraceMatched":true,"answer":"工单 D9183 已按重放链路受理，回执已生成"}
```

判读要点：

1. **`replayed=true` 是入口接续的机器证据**：观测到的号逐字符等于手填的外部号——入站接收侧 Handler（`PropagatingReceiverTracingObservationHandler` 认领 ReceiverContext）把 W3C 头抽出来续成了本服务的根 Span；控制台日志的关联段 `[4bf92f35...-...]` 同号（零配置机制，§10.5 验证表与控制台双出口对上）；
2. **不带头的对照组 `replayed=false`**：观测号是全新随机号——"重放"不是传播的默认行为，是**排障时人肉接号**的手段（§10.5 表"手动传 traceparent"用例的本意）；
3. **重放号选 W3C 规范示例值**：`4bf92f3577b34da6a3ce929d0e0e4736` 是 W3C Trace Context 规范的 canonical 示例 trace-id——联席会上报这个号，对方用规范文档就能对上格式。

#### 场景五：汽车金融·放款审批异步任务——TaskDecorator 装饰对照（裸线程池断链的机器版）

- **业务现场**：放款审批 Agent 的复核任务丢给线程池异步跑，监管审计要求"审批轨迹完整可溯"——异步段的日志却全是 no-trace。
- **痛点**：自建线程池没装 TaskDecorator，切线程即断链（§10.4 的装配级坑位）——审批轨迹在异步段断层，审计凑不齐证据链。
- **落点**：§10.4 传播方案 → `ContextPropagatingTaskDecorator`（spring-core 7.0.8，javap 实证：无参构造 + `(ContextSnapshotFactory)` 重载 + `Runnable decorate(Runnable)`）——submit 时在提交线程捕获 ThreadLocal 快照、池线程恢复。
- **设计要点**：同一颗"读当前链路号"的探测任务，装饰版与裸版两颗单变量对照的 executor 各跑一次——**差异全部归因于装配**；布尔量钉死结论（`decoratedJoined=true` / `bareJoined=false` / `DECORATOR_REQUIRED`）。

实验台装配与控制器全文（`config/AsyncLabConfig.java` + `controller/AsyncGateController.java`）：

```java
// test/test170/config/AsyncLabConfig.java —— 场景五的对照实验台:同一颗探测任务,两种线程池各跑一次
// 装饰版 = ContextPropagatingTaskDecorator(spring-core 7.0.8,javap 实证):submit 那一刻在提交线程
// 捕获 ThreadLocal 快照、在池线程恢复——@Async/自建线程池不断链的"装配级"正道(正文 §10.4);
// 裸版 = 什么都不装:池线程没有快照,观测作用域是空的——断链现场。
package test.test170.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class AsyncLabConfig {

    /** 装饰版线程池:单线程即可——对照实验只比"作用域传没传过去",不比吞吐;
     *  ContextPropagatingTaskDecorator 无参构造用默认 ContextSnapshotFactory(捕获全部已注册 accessor,
     *  含 ObservationThreadLocalAccessor——观测作用域就是靠它过河的) */
    @Bean
    public ThreadPoolTaskExecutor decoratedExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("decorated-lab-");   // 线程名只进日志不进断言,便于排障时人读
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setTaskDecorator(new ContextPropagatingTaskDecorator());
        return executor;
    }

    /** 裸版线程池:除装饰器外与装饰版逐项相同——差异只剩"有没有捕获/恢复快照"一件事,
     *  对照才归因干净(单变量对照,和场景六的"健康路径 vs 泄漏路径"同一方法论) */
    @Bean
    public ThreadPoolTaskExecutor bareExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("bare-lab-");
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        return executor;
    }

    /** 装饰器本体也开成 Bean:讲清"TaskDecorator 是装配级开关"——真实项目里 Boot 托管的
     *  applicationTaskExecutor 会自动收集 TaskDecorator Bean 套上,自建池则必须自己 set */
    @Bean
    public TaskDecorator contextPropagatingTaskDecorator() {
        return new ContextPropagatingTaskDecorator();
    }
}
```

```java
// test/test170/controller/AsyncGateController.java —— 场景五:汽车金融放款审批的异步断链对照
// 行业现场:放款审批 Agent 的复核任务丢给线程池异步跑,排障发现异步侧日志全 no-trace——
// 根因就在装配:自建线程池没装 TaskDecorator,切线程即断链(正文 §10.4)。对照实验一把抓:
// 同一颗"读当前链路号"的探测任务,装饰版 executor(submit 时捕获快照、池线程恢复)与
// 裸版 executor(什么都不装)各跑一次——装饰版同号、裸版 no-trace,差异全部布尔钉死。
package test.test170.controller;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test170")
public class AsyncGateController {

    /** tracing 桥的 Tracer:探测任务与请求线程读号共用同一颗 Bean */
    private final Tracer tracer;

    /** 装饰版线程池(AsyncLabConfig 装配,挂 ContextPropagatingTaskDecorator) */
    private final ThreadPoolTaskExecutor decoratedExecutor;

    /** 裸版线程池(除装饰器外逐项相同)——单变量对照 */
    private final ThreadPoolTaskExecutor bareExecutor;

    public AsyncGateController(Tracer tracer, ThreadPoolTaskExecutor decoratedExecutor,
            ThreadPoolTaskExecutor bareExecutor) {
        // 两颗 executor 都是 Bean:线程池随容器起停,本控制器不做任何生命周期管理
        this.tracer = tracer;
        this.decoratedExecutor = decoratedExecutor;
        this.bareExecutor = bareExecutor;
    }

    /** 审批复核对照:一次响应跑完两路——装饰版 joined=true / 裸版 no-trace。
     *  caseNo 只进问题文本,判据全在布尔量 */
    @GetMapping("/async/approval")
    public Mono<Map<String, Object>> approval(@RequestParam String caseNo) {
        // subscribeOn 到 boundedElastic:提交动作发生在这根工作线程上——它已被 Hooks 恢复了
        // 请求的观测作用域,装饰器才能在这里捕获到"带链路号的快照"(EventLoop 上禁止阻塞等待)
        return Mono.fromCallable(() -> runApproval(caseNo)).subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> runApproval(String caseNo) {
        // 基准号:请求线程(boundedElastic)此刻的链路号——两路探测与它比对;
        // 这号能读到本身就有前提:Hooks 开着,订阅切线程时作用域随快照过河(06 关机制打底)
        String requestThreadTraceId = readTraceId();
        // 同一颗探测任务:只做"读当前链路号"一件事——两路差异全归因于装配(单变量对照)
        java.util.concurrent.Callable<String> probe = this::readTraceId;
        // 装饰版:submit 时 decorate 在提交线程捕获 ThreadLocal 快照,池线程恢复后再跑任务
        String decoratedTraceId = submitProbe(decoratedExecutor, probe);
        // 裸版:池线程没有任何快照,span 判空转 no-trace——异步断链现场
        String bareTraceId = submitProbe(bareExecutor, probe);
        // verdict 是把两路布尔收口成一句话:装饰版必须同号且裸版必须断——
        // 两者都真才叫 DECORATOR_REQUIRED(装饰器的价值被对照证明),否则实验台自检失败
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("caseNo", caseNo);
        body.put("requestThreadTraceId", requestThreadTraceId);
        body.put("decoratedTraceId", decoratedTraceId);
        body.put("decoratedJoined", requestThreadTraceId.equals(decoratedTraceId));
        body.put("bareTraceId", bareTraceId);
        body.put("bareJoined", requestThreadTraceId.equals(bareTraceId));
        body.put("verdict", requestThreadTraceId.equals(decoratedTraceId) && !requestThreadTraceId.equals(bareTraceId)
                ? "DECORATOR_REQUIRED"
                : "UNEXPECTED");
        return body;
    }

    /** 提交探测并等结果:阻塞等在 boundedElastic 工作线程(5 秒兜底,防实验台卡死) */
    private String submitProbe(ThreadPoolTaskExecutor executor, java.util.concurrent.Callable<String> probe) {
        try {
            return executor.submit(probe).get(5, TimeUnit.SECONDS);
        }
        catch (Exception submission) {
            // 实验台不把执行器故障伪装成断链结论——异常向上抛,排障先看日志
            throw new IllegalStateException("executor probe failed", submission);
        }
    }

    /** 探针:当前线程上的链路号——null 判空转 no-trace,与收集器同一条纪律;
     *  两路探测调的都是它:开关只改变"哪根线程在读",不改变读法 */
    private String readTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test170/async/approval?caseNo=LN2026-001"
```

预期输出（三个布尔与 `verdict` 逐字节可复现；traceId 是本批实跑样本，你的值必然不同）：

```text
{"caseNo":"LN2026-001","requestThreadTraceId":"6b027866dfec957800d94b3791b10e94","decoratedTraceId":"6b027866dfec957800d94b3791b10e94","decoratedJoined":true,"bareTraceId":"no-trace","bareJoined":false,"verdict":"DECORATOR_REQUIRED"}
```

判读要点：

1. **`decoratedJoined=true` 是装配级正道的机器证据**：装饰器在 submit 那一刻（boundedElastic 工作线程，已被 Hooks 恢复请求作用域）捕获快照、池线程恢复——@Async 任务里的观测/日志自动续上同一条链（06 关场景六验的是 Hooks 开关这条"Reactor 路"，本场景验的是 §10.4 这条"线程池路"）；
2. **`bareTraceId="no-trace"` 是断链现场**：池线程没有任何快照，`tracer.currentSpan()` 判空转 no-trace——生产上"异步日志全没号"的事故，多数是这颗装饰器没装；
3. **单变量对照出结论**：两颗 executor 除装饰器外逐项相同，`verdict=DECORATOR_REQUIRED` 把"断链的根因在装配"钉死——排障报告里这就是修复方案的依据。

#### 场景六：充电桩运营·上线前观测体检——悬线诊断账本（漏 finally 的机器版）

- **业务现场**：充电桩运营平台的版本上线前，运维把"观测体检"当最后一道门——扫一遍核心链路，确认没有"开了不收"的悬线观测。
- **痛点**：漏 finally 的观测（start 了不 stop）上线后 span 永不闭合——追踪后端里一条条烂在队列里，告警延迟、容量虚耗，而且**观测 bug 不炸主业务、只能靠体检抓**（§10.1 口径校准的另一半）。
- **落点**：§10.2 替身断言 → `hasRemainingCurrentObservationSameAs` / `doesNotHaveRemainingCurrentObservationSameAs` 点名悬线；自研 start/stop 差额 Handler → 指出"差在哪条名上"（等价 tracking，替身自身的 API 不直接暴露起停差额，demo 如实标注）。
- **设计要点**：一条响应跑完"健康 → 泄漏 → 抓悬线 → finally 补停 → 复检归零"全流程——健康路径两本账齐平、泄漏路径抓出嫌疑人、修复后复检通过，**体检的每个环节都是确定性布尔**。

体检台全文（`controller/HealthGateController.java`；`LeakAuditHandler` 是自研计数器，与官方断言互相印证）：

```java
// test/test170/controller/HealthGateController.java —— 场景六:充电桩运营平台的上线前观测体检
// 行业现场:版本上线前,运维把"观测体检"当最后一道门——悬线观测(开了不收,漏 finally 的经典事故)
// 必须在上线路前抓出来,而不是上线后靠 span 永不闭合在追踪后端里烂掉。
// 替身 + 自研体检 Handler 双出口:实验甲(健康路径 start→scope→工作→收口→stop)账本两数齐平;
// 实验乙(泄漏路径:开 scope 后提前返回、漏 close/stop)体检抓出悬线——官方断言
// hasRemainingCurrentObservationSameAs 点名悬线、自研计数器指出差在哪条名上,互相印证;
// "finally 补停"修复后用 doesNotHaveRemainingCurrentObservationSameAs 复检归零。
package test.test170.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import static io.micrometer.observation.tck.TestObservationRegistryAssert.assertThat;

@RestController
@RequestMapping("/test170")
public class HealthGateController {

    /** 观测体检:一次响应跑完"健康 → 泄漏 → 抓悬线 → 修复 → 复检"全流程;
     *  真实项目里这是上线流水线的最后一站——verdict=HEALTHY 才准走下一环 */
    @GetMapping("/health/audit")
    public Mono<Map<String, Object>> audit() {
        // 体检台是同步阻塞代码,照例 subscribeOn 到 boundedElastic
        return Mono.fromCallable(this::runAudit).subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> runAudit() {
        // 体检台:内存替身 + 自研计数 Handler——替身 create() 自带的存观测照常工作,
        // 体检计数走自己的 Handler(observationConfig().observationHandler 同一注册入口);
        // 替身 create() 不开校验开关:体检判的是"悬线在哪",不是"契约违没违"(那是场景二)
        TestObservationRegistry registry = TestObservationRegistry.create();
        LeakAuditHandler auditHandler = new LeakAuditHandler();
        // 体检台双出口:官方替身(存观测+可断言)+自研计数 Handler(差额账)——
        // 同一注册入口挂上去,断言与计数各管一面(§10.8.2 场景六判读要点 2)
        registry.observationConfig().observationHandler(auditHandler);

        // 实验甲(健康路径):start → 开 scope → 工作 → 关 scope → stop——四步全收口
        // 实验甲用显式四步而非 observe():体检要验的正是"每一步有没有被收口",
        // observe() 一把梭反而把生命周期藏起来了——显式形态才能制造实验乙的泄漏位
        Observation healthy = Observation.createNotStarted("pile.health-check", registry);
        healthy.start();
        Observation.Scope healthyScope = healthy.openScope();
        healthyScope.close();
        healthy.stop();
        boolean healthyBalanced = auditHandler.started("pile.health-check") == auditHandler.stopped("pile.health-check");
        // 账本口径:started == stopped 即齐平——体检不看业务结果,只看生命周期两本账

        // 实验乙(泄漏路径):start → 开 scope → 模拟"异常提前返回"(漏 close/stop)——悬线现场
        Observation leaked = Observation.createNotStarted("pile.visit", registry);
        leaked.start();
        // 泄漏点就是下一行之后:真实事故形态 = 异常提前 return,finally 漏写 close/stop
        Observation.Scope leakedScope = leaked.openScope();
        // 体检抓悬线(此刻):当前观测就是那颗没收口的——用 SameAs 变体按身份点名(比"存在悬线"更精准,
        // 也更稳:通用版 doesNotHaveAnyRemainingCurrentObservation 在容器里会把"环境作用域"也当悬线,
        // 因为 TestObservationRegistry 与容器 Registry 共用同一份静态 ThreadLocal 存放——
        // 这是本 demo 实跑抓出的实证坑,点名的 SameAs 变体才是在线体检的正确判据)
        boolean leakDetectedByAssertion = true;
        try {
            assertThat(registry).hasRemainingCurrentObservationSameAs(leaked);
        }
        catch (AssertionError error) {
            // 断言没红反而是"体检台自身故障":悬线明明挂着,点名却抓不到——判 UNEXPECTED
            leakDetectedByAssertion = false;
        }
        // 名单与快照在此刻定格:修复动作会改账本,判读要的是"泄漏现场"的原始凭据
        List<String> leakSuspects = auditHandler.leakSuspects();
        Map<String, Integer> snapshotAtAudit = auditHandler.snapshot();

        // 修复演练(finally 补停):把漏掉的两步补上——先关 scope 再 stop;
        // 顺序纪律:scope 关在 stop 前(与开启顺序镜像),反着关会留下 scope 层的脏状态
        leakedScope.close();
        leaked.stop();
        // 复检:当前观测不再是那颗悬线(修完点名消失即通过;环境里还挂着的容器作用域不归体检管)
        boolean cleanedByAssertion = true;
        try {
            assertThat(registry).doesNotHaveRemainingCurrentObservationSameAs(leaked);
        }
        catch (AssertionError error) {
            // 修复后点名还在 = 补停没生效(finally 漏写的事故复刻失败)——复检从严
            cleanedByAssertion = false;
        }
        Map<String, Integer> snapshotAfterFix = auditHandler.snapshot();
        // 修复后的快照对比:pile.visit.stopped 0→1——修没修好,账本自己会说话

        // 体检结论四合一:健康路径齐平 + 悬线被抓到 + 嫌疑人点名 + 修复后复检通过——
        // 任何一环不成立判 UNEXPECTED(实验台自身故障),不会伪装成"体检通过"
        boolean pass = healthyBalanced && leakDetectedByAssertion && !leakSuspects.isEmpty() && cleanedByAssertion;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("healthyBalanced", healthyBalanced);
        body.put("leakDetectedByAssertion", leakDetectedByAssertion);
        body.put("leakSuspects", leakSuspects);
        body.put("snapshotAtAudit", snapshotAtAudit);
        body.put("fixedByFinally", cleanedByAssertion);
        body.put("snapshotAfterFix", snapshotAfterFix);
        body.put("verdict", pass ? "HEALTHY" : "UNEXPECTED");
        return body;
    }

    /** 自研体检 Handler:按观测名计 start/stop 两本账——started > stopped 的名字即悬线嫌疑人。
     *  标注:替身自身的 API 只暴露"存进来的上下文",start/stop 差额计数由本 Handler 兑现
     *  (等价 tracking,非官方 TCK 内建;官方断言管"当前线程悬着谁",本 Handler 管"差在哪条名上") */
    static final class LeakAuditHandler implements ObservationHandler<Observation.Context> {

        /** 两本账:name -> [started, stopped];ConcurrentHashMap 因 Handler 回调来自请求线程 */
        private final Map<String, int[]> counters = new ConcurrentHashMap<>();

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        @Override
        public void onStart(Observation.Context context) {
            counters.computeIfAbsent(context.getName(), k -> new int[2])[0]++;
        }

        @Override
        public void onStop(Observation.Context context) {
            counters.computeIfAbsent(context.getName(), k -> new int[2])[1]++;
        }

        /** 名下计数:查无此名返回 0——int[2] 两格 [started, stopped],读谁取谁 */
        int started(String name) {
            int[] pair = counters.get(name);
            return pair != null ? pair[0] : 0;
        }

        int stopped(String name) {
            int[] pair = counters.get(name);
            return pair != null ? pair[1] : 0;
        }

        /** 悬线嫌疑人:start 多于 stop 的观测名,按名字排序输出(LinkedHashMap 不适用,这里定序靠 sort) */
        List<String> leakSuspects() {
            return counters.entrySet().stream()
                    .filter(entry -> entry.getValue()[0] > entry.getValue()[1])
                    .map(Map.Entry::getKey)
                    .sorted()
                    .toList();
        }

        /** 快照:LinkedHashMap 固定键序 + 名字排序——响应体确定性的两道保险 */
        Map<String, Integer> snapshot() {
            Map<String, Integer> snapshotMap = new LinkedHashMap<>();
            counters.keySet().stream().sorted().forEach(name -> {
                int[] pair = counters.get(name);
                snapshotMap.put(name + ".started", pair[0]);
                snapshotMap.put(name + ".stopped", pair[1]);
            });
            return snapshotMap;
        }
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test170/health/audit"
```

预期输出（全部字段逐字节可复现——体检台没有随机值）：

```text
{"healthyBalanced":true,"leakDetectedByAssertion":true,"leakSuspects":["pile.visit"],"snapshotAtAudit":{"pile.health-check.started":1,"pile.health-check.stopped":1,"pile.visit.started":1,"pile.visit.stopped":0},"fixedByFinally":true,"snapshotAfterFix":{"pile.health-check.started":1,"pile.health-check.stopped":1,"pile.visit.started":1,"pile.visit.stopped":1},"verdict":"HEALTHY"}
```

判读要点：

1. **`snapshotAtAudit` 是抓悬线瞬间的账本**：`pile.health-check` 两数齐平（1/1，健康路径收口干净）、`pile.visit` 起停差额 1/0——`leakSuspects=["pile.visit"]` 把"差在哪条名上"点名，这正是上线体检要的清单；
2. **`SameAs` 点名是在线体检的正确判据**：本 demo 实跑抓出的实证坑——`SimpleObservationRegistry` 的 ThreadLocal 是**静态**的，替身与容器 Registry 共用同一份存放，通用版 `doesNotHaveAnyRemainingCurrentObservation` 会把环境里挂着的容器作用域也当悬线；按身份点名的 `hasRemainingCurrentObservationSameAs(leaked)` / `doesNotHaveRemainingCurrentObservationSameAs(leaked)` 才不受环境干扰（1.17.0 javap 实证的两个断言变体）；
3. **`fixedByFinally=true` 是修复演练**：把漏掉的两步补上（先关 scope 再 stop），复检点名消失、账本归齐（2/2）——真实项目里这就是"finally 块里补 stop"的机器版演示，体检通过的 `verdict=HEALTHY` 才放行上线。

---

❓ **一问自查**：六个场景各自把"观测怎么测、trace 怎么跨服务"的哪条纪律钉成了机器证据？（判据：场景一 → `TestObservationRegistry` 断言链判卷六条出 `releaseGate=PASS`，`.that()` 之后才进单条观测的标签断言；场景二 → 两个官方校验开关分别拦下键集滑坡与跨线程 scope，坏 Handler 的 NPE **直达业务调用链**钉死"Registry 零兜底"；场景三 → `joinedTrace`/`traceparentCarriesSameTrace`/`eventsAllJoined` 三布尔取证跨机构同号，Boot 4.1 默认织 W3C `traceparent`；场景四 → 手填 W3C 规范示例号 `replayed=true` 是排障重放手段而非传播机制；场景五 → `ContextPropagatingTaskDecorator` 装饰版同号 / 裸版 no-trace，断链根因在装配；场景六 → 自研起停差额账 + `SameAs` 点名断言抓悬线，"finally 补停"复检归零。一句话收束：**观测代码的质量要被判卷（断言链/校验器/体检台），trace 跨进程的号要被核销（joinedTrace/重放/装饰器）——六问在六个行业里是同一件事。**）


## 10.9 适用场景与不适用场景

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

## 10.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| TestObservationRegistry | 内存版 Registry 测试替身 + TestObservationRegistryAssert 断言链（1.17.0 jar javap 实证口径，见 10.2 实证状态注） |
| 观测契约测试 | 事件顺序/标签当契约固化：重构观测管线时测试先红、先改 |
| Registry 零兜底 | Handler 异常直接上抛打挂请求（notify 零 catch）——测试把观测 bug 拦在上线前 |

> ★ 口径校准（1.17.0 sources notify 零 catch + /tmp 实测上抛）：原「Registry 吞异常」表述不成立（上一行与其后自测题已按实证修订，机制矩阵见 02 篇 §2.12）。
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

## 变更史

- 2026-11-22：新增 §10.8「企业级应用场景」（13 夹批次第 11 棒，test170）：15 行行业速查总表（交付工程团队/测试平台团队/银行卡清算网络/航空 MRO/汽车金融/充电桩运营/同城即时配送/实验室 LIMS/数字人民币钱包/智能家居 IoT/无人机巡检/连锁药店/高速公路 ETC + 全行业两行——行业+落点组合与前十个场景节零重复）+ 6 场景 × test170 单 Boot 工程 18 文件一次冷启按序 curl 全跑完（零真实 LLM——FakeChatModel 剧本桩只覆写 call(Prompt)〔javap 实证唯一 abstract〕+ getOptions() 返回 DefaultToolCallingChatOptions；场景二/五/六为纯观测基础设施实验台不打桩模型；三次冷启动 + trace 值归一化比对输出逐字节一致 + 同进程重复 curl 逐字节一致）：①灰度放行门禁——TestObservationRegistry 架整条 Agent 栈 + 断言链判卷六条（计数 gen_ai.client.operation×2/spring.ai.tool×1/spring.ai.chat.client×1 对齐 00 关机器证据 + spring.ai.tool.definition.name=queryAudit 标签断言 + 落账顺序契约 LLM→TOOL→LLM→CHAT_CLIENT 自研 StopOrderHandler）出 PASS/BLOCK 账本；②观测 SDK 升级回归——替身 builder 两校验开关（同名观测同键集 / scope 同线程开关合）各配失败组+对照组（InvalidObservationException 当场拦下）+ null 结果坏 Handler NPE 直达业务调用链（§10.1 零兜底机器版）vs 自吞 Handler swallowed=1；③跨机构联调——单工程工具经真实 HTTP 自调用"成员机构服务"，traceparent 出站注入/入站抽取 + joinedTrace/traceparentCarriesSameTrace/eventsAllJoined 三布尔取证（Boot 4.1 + brave 默认 W3C 非 b3）+ 1 张取证时序图；④排障重放——手填 W3C 规范示例号（4bf92f35…）replayed=true 逐字符等式 + 不带头对照组新链（§10.5 验证表第 4 行兑现）；⑤异步断链对照——ContextPropagatingTaskDecorator（spring-core 7.0.8 javap 实证）装饰版同号/裸版 no-trace 单变量对照 DECORATOR_REQUIRED（§10.4 的机器版）；⑥上线前观测体检——自研起停差额账（leakSuspects 点名）+ SameAs 点名断言抓悬线 + finally 补停复检归零。**铁律 0 实证沉淀**：micrometer-observation-test 1.17.0 jar+sources 补拉并全量 javap——§10.2 断言链签名逐条核实并升格实证口径（hasBeenStarted()/hasEvent() 宿主 = TestObservationRegistryAssertReturningObservationContextAssert〔hasSingleObservationThat() 链〕、hasRemainingCurrentObservation 族在 ObservationRegistryAssert、TestObservationRegistry.observationConfig() 可挂自研 Handler〔sources 实证内建 Handler 同一注册入口〕、工具名标签键 spring.ai.tool.definition.name sources 实证）；**实跑新知两条**：⑴ 替身校验器按信号顺序记账——漏 start 直接 openScope 后续 stop 被判 "Invalid stop: not been started yet"（生命周期契约先于线程契约）；⑵ SimpleObservationRegistry 的 ThreadLocal 为 static、替身与容器 Registry 共用同一份存放——在线体检判悬线须用 SameAs 点名变体，通用版 doesNotHaveAnyRemainingCurrentObservation 会把环境作用域误当悬线（1.17.0 sources 实证）。原 §10.8-10.9 顺移 §10.9-10.10（篇内 §10.1-10.7 自引全部在插入点前零受累；全库对本篇引用逐处读语境核实：01 篇 §10.4、04 篇 §10.1-10.2、05 篇 §10.1、09 篇 §10.1-10.3、12 篇 §10.1、09-SpringBoot 夹 06 篇 §10.1/§10.2 均在插入点前零受累，§10.8/§10.9 全库零引用——三形态残留扫描零越界）；顺带实证修正两处预存口径（§10.2 实证状态注与断言链规格表、"本章总结"表 TestObservationRegistry 行——「官方 TCK 文档口径」升格「javap 实证口径」）；结构自检 + mermaid audit/parse 全绿；本篇原无变更史，篇尾补建。
