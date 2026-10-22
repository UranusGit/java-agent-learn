# 读懂输出：span 树、gen_ai 标签与一次观测的一生

> **定位**：00 关你看到了一堆 console 输出，但"看不懂"等于没看见。这一关教你**逐行解读**：每段输出是一个 span（观测单元），span 之间的父子关系构成一棵树；再拆开 `observe()` 的生命周期，讲清 Handler 在什么时机被回调——这是后面自定义 Handler/Convention 的地基。
>
> **前置阅读**：[教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]（工程已能打印观测）。


## 1.1 span 到底是什么：一个概念的正名

00 关到本关反复出现"span"这个词，现在把它讲透——**它是整个可观测体系里最核心的概念单元**。

### 1.1.1 一句话定义

**span = 一次"有时间跨度的操作"的完整记录**。它至少回答四个问题：

| 组成部分 | 回答的问题 | demo01 里的例子 |
|---|---|---|
| **name（名称）** | 干了什么？ | `spring.ai.tool`、`shift.resolve` |
| **start / end（起止时间戳）** | 什么时候开始、耗时多久？ | 第 2 次 LLM 调用从 10:00:01.200 到 10:00:03.850 |
| **attributes / KeyValues（属性）** | 上下文是什么？ | `spring.ai.tool.definition.name='getCurrentTime'` |
| **parentId（父指针）** | 它是谁的一部分？ | 工具 span 的 parent 是 ChatClient span |

来源：span 这个术语源自 Google 的分布式追踪论文 [Dapper](https://research.google/pubs/pub36356/)，后被 [OpenTelemetry](https://opentelemetry.io/docs/specs/otel/trace/api/#span) 定为行业标准。**一个 Trace（链路）= 从同一个根 span 出发、靠 parentId 串起来的一棵 span 树**。所以"traceId 贯穿全链路"（06 关）的意思是：同一次请求产生的所有 span 共享一个 traceId，但各有不同的 spanId。

### 1.1.2 用时间轴看一次请求：span 树的另一种画法

1.2 节的树形图表达"谁包含谁"，但 span 本质是**时间区间**——时间轴视角更能体现"耗时"这个核心价值：

```mermaid
gantt
    title 一次 chat 请求的 span 时间轴（同一 traceId）
    dateFormat HH:mm:ss.SSS
    axisFormat %H:%M:%S
    section http.server.requests
    HTTP 入口（根 span）           :a1, 10:00:01.000, 10:00:04.200
    section spring.ai.chat.client
    ChatClient 编排               :a2, 10:00:01.100, 10:00:04.100
    section gen_ai.client.operation 第1次
    LLM 决策"该调 getCurrentTime"  :a3, 10:00:01.150, 10:00:02.100
    section spring.ai.tool
    getCurrentTime 执行           :a4, 10:00:02.150, 10:00:02.300
    section gen_ai.client.operation 第2次
    LLM 拿到时间做总结            :a5, 10:00:02.350, 10:00:03.850
```

一眼能读出三件树形图给不了的信息：**第 2 次 LLM 调用占了大头（1.5s）、工具执行只花 150ms、HTTP 入口与内部观测几乎同时开始**——这就是 span 的价值：把"慢在哪一步"从猜测变成测量。

### 1.1.3 Micrometer Observation 与 span 的关系（重要澄清）

严格说，你在 Spring AI 里手写的是 `Observation`（Micrometer 的观测抽象），**span 是 Observation 在 tracing 后端里的投影**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    A["你的代码<br/>Observation.start(...)<br/>ObservationRegistry"] --> B{Registry 里注册了<br/>TracingObservationHandler?}
    B -->|是| C["Observation → OTel Span<br/>spanId/parentId/起止时间落库<br/>可导出到 Jaeger/Tempo"]
    B -->|否（00 关现状）| D["Observation → 事件流<br/>console 打印 / MeterRegistry 指标<br/>没有 spanId，但生命周期相同"]
```

也就是说：

- **00~05 关**没装 tracing，console 打印的每"段"输出，本质是 Observation 生命周期事件（start/stop/error + KeyValues）——没有真正的 spanId，但**逻辑上就是 span**（有名字、有起止、有属性、有嵌套）；
- **06 关起**接上 Tracer（Brave/OpenTelemetry），同一个 Observation 会额外获得 spanId/traceId，变成标准 span 可导出；
- **代码不用改**——这正是 Micrometer Observation 作为"观测门面"（facade）的设计意图：一次埋点，指标、日志、trace 三处受益。

> javap 实证注记：`Observation` 上不存在 `getSpanId()`/`getTraceId()` 之类方法（见 CLAUDE.md「Observation 基准」）——traceId 要通过 `Tracer.currentSpan()` 取，这正是 06 关的主题。

### 1.1.4 span 三兄弟：Trace / Span / Event 的层级

| 概念 | 粒度 | demo01 例子 | 数量关系 |
|---|---|---|---|
| **Trace** | 一次完整请求 | GET /demo01/chat | 1 个 |
| **Span** | 请求内的一段操作 | ChatClient、gen_ai.client.operation、tool | 1 个 Trace = N 个 Span |
| **Event** | span 内的瞬时事件点（无时长） | `onError` 时刻 | 1 个 Span = 0..N 个 Event |

区分口诀：**有起点和终点的是 span，只有一个时间点的是 event**。"工具开始执行"是 span；"第 3 次重试在第 1.2 秒触发"是 event。

## 1.2 span 树：一次 inspect 请求的真实结构

把 00 关的 console 输出按"谁包含谁"重排，你会得到一棵树：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    A["http.server.requests<br/>GET /demo01/chat"] --> B["spring.ai.chat.client<br/>ChatClient 层观测"]
    B --> C["gen_ai.client.operation<br/>第1次 LLM 调用（决策）"]
    B --> D["spring.ai.tool<br/>getCurrentTime 执行"]
    B --> E["gen_ai.client.operation<br/>第2次 LLM 调用（总结）"]
```

三件事值得体会：

1. **观测是嵌套的，不是并列的**——工具观测是 ChatClient 观测的"孩子"。Micrometer 靠"当前观测入栈/出栈"（scope）自动建立父子；同线程内嵌套调用天然成树。
2. **一轮工具调用 = 两次 LLM 调用**——第 1 次模型决定调工具，第 2 次拿到工具结果后生成答案。console 里看到两个 `gen_ai.client.operation` span 是正常的，不是 bug。
3. **每段输出都带 KeyValues**——形如 `gen_ai.operation.name='chat'`、`gen_ai.system='deepseek'`、`spring.ai.tool.definition.name='getCurrentTime'`。这是 Spring AI 遵循的 **gen_ai 语义约定**（OpenTelemetry GenAI Semantic Conventions），换成任何遵循该约定的后端（Jaeger/Grafana/LangSmith 类）都能统一解读。

> 「想深入 gen_ai 语义约定全景？→ [教程 11-企业级架构主干/03-全链路可观测性 §3]」

## 1.3 低基数与高基数：工业系统的第一条纪律

console 里标签分两类（javap 实证 `DefaultToolCallingObservationConvention` 的方法划分）：

| 类别 | 例子 | 能否进指标（Prometheus） | 工业含义 |
|---|---|---|---|
| LowCardinality | `spring.ai.tool.definition.name`、`gen_ai.operation.name`、`shift`（04 关加） | 能 | 按"工具名"聚合：getCurrentTime 平均耗时多少 |
| HighCardinality | `spring.ai.tool.call.arguments`、`spring.ai.tool.call.id`、`spring.ai.tool.call.result` | **不能**（基数爆炸） | 只进 trace/日志：这次调用返回的具体时间戳 |

判据一句话：**取值可枚举且总数 < 数百 → 低基数；含业务流水号/自由文本 → 高基数**。工业场景设备编号动辄上万，`deviceId` 一律当高基数处理——这是 07 关基数熔断的伏笔。

## 1.4 拆开 observe()：一次观测的一生

你手写的第一个观测（00 关 controller 里如果有 `Observation.createNotStarted(...).observe(...)`）和框架内部埋点走的是同一条生命周期：

```mermaid
stateDiagram-v2
    [*] --> createNotStarted: Observation.createNotStarted(name, ctxFactory, registry)
    createNotStarted --> start: observation.start()<br/>→ Handler.onStart(ctx)
    start --> running: observation.openScope()<br/>→ 父子关系入栈
    running --> error: 抛异常<br/>→ Handler.onError(ctx)
    running --> stop: observation.stop()<br/>→ Handler.onStop(ctx)【唯一必回调】
    error --> stop
    stop --> [*]
```

关键结论（决定你怎么写 Handler）：

- **onStop 是信息最全的时机**——此时 Context 里 response/result 都已 `set` 进来。审计/收集类 Handler 都写在 `onStop`。
- **onError 独立于 onStop**——出错时先 `onError` 再 `onStop`，异常对象通过 `ctx.getError()` 可取。
- **Context 是"状态袋"**——`Observation.Context` 本质是个线程安全的 Map + 领域字段。Spring AI 的五类观测点各把自己的领域字段放进去（如 `ToolCallingObservationContext.getToolCallArguments()`），Handler 用 `supportsContext()` 认领。

生命周期落到 API 上的方法规格如下（micrometer-observation 1.17.0 javap 实证——这张表回答"1.5 代码里每个方法的真实签名、返回什么、漏调/错序会怎样"）：

| 方法 | 签名 | 返回值 | 语义 / 边界 |
|---|---|---|---|
| start（静态工厂·带 Context 供给） | `static <T extends Observation.Context> Observation start(String name, Supplier<T> contextSupplier, ObservationRegistry registry)` | Observation（**已开启**） | 字节码实证等价于 `createNotStarted(...).start()`；registry 为 NOOP 或该观测被 Predicate 掐掉时返回 Noop 观测（零开销） |
| createNotStarted（静态工厂） | `static <T extends Observation.Context> Observation createNotStarted(String name, Supplier<T> contextSupplier, ObservationRegistry registry)` | Observation（**未开启**） | 创建但不开启：Supplier 在创建时执行、父观测此时已绑定，何时 `start()` 由你控制 |
| start（实例） | `Observation start()` | 自身（链式） | 开启观测并回调 Handler.onStart |
| openScope | `Observation.Scope openScope()` | Scope（`AutoCloseable`） | 当前观测入栈建立父子；try-with-resources 自动 `close()` 出栈并恢复上一个观测 |
| error | `Observation error(Throwable error)` | 自身（链式） | 记录异常并触发 Handler.onError；`Context.getError()` 可取，无错误时为 `null` |
| stop | `void stop()` | `void` | 闭合观测触发 onStop；**不调 = 永不闭合**（无 stop 事件、无指标计数） |
| getContext | `Observation.Context getContext()` | 创建时的 Context 实例 | 拿回 Supplier 产出的那个对象做回填（03 关范式） |
| observe（一步式） | `default <T> T observe(Supplier<T> action)` / `default void observe(Runnable action)` | Supplier 的返回值 / `void` | 自动 start → 执行 →（异常时 error）→ stop，替代手写 try/finally |
| lowCardinalityKeyValue / highCardinalityKeyValue | `Observation lowCardinalityKeyValue(String key, String value)`（另有 `KeyValue` 单参重载，互为便捷形式） | 自身（链式） | 埋点侧直接追加键值；低基数可进指标维度，高基数只进 trace（§1.3 分界） |
| contextualName | `Observation contextualName(String contextualName)` | 自身（链式） | 在 name 之外补一个"业务语境名" |

注：还有一族显式传 `ObservationConvention` 的 `start(...)` / `createNotStarted(...)` 重载（javap 同列，含全局+局部双 Convention 变体），本系列手动埋点用不到，不展开。

> ★ 一致性核对（实证来源）：micrometer-observation 1.17.0 sources 中 `observe(Supplier)` 的完整序列是 **start → openScope → 执行 →（异常时 error）→ stop**——上表速记省略了中间的 openScope。这不是无关紧要的细节：一步式用法**同样会把观测压进父子栈**（javadoc 五步原话），所以"推荐一步式"的红利有两条——省 try/finally，且**父子关系自动建立**（对照 §1.13 的孤儿陷阱）。

## 1.5 实践：手动埋一个"业务阶段"观测

框架观测点只知道"有个工具被调了"，不知道你的业务阶段语义（如"班次判定要走排班表"）。给 `TimeTool` 长出第二个方法 `getCurrentShift`（当前班次），并给它的内部业务逻辑手动埋观测。本关后 `TimeTool` 的**完整文件**如下（v2：新增 `ObservationRegistry` 注入 + `getCurrentShift`）：

```java
// src/main/java/demo/demo01/tool/TimeTool.java（本关完整版 v2）
package demo.demo01.tool;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class TimeTool {

    private final ObservationRegistry registry;   // ★ 由 ChatConfig 在 new 时通过构造器显式传入（见下方装配说明）

    public TimeTool(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    @Tool(description = "获取当前班次（morning/afternoon/night），用于巡检排班和交接记录")
    public String getCurrentShift() {
        // 手动埋"业务阶段"观测：start() + openScope() + error() + stop() 四步走完整个生命周期
        Observation obs = Observation.start("shift.resolve", Observation.Context::new, registry);
        try (Observation.Scope scope = obs.openScope()) {
            // 模拟查排班表（真实场景是 REST 到排班服务，耗时不可忽略——值得观测）
            int hour = LocalDateTime.now().getHour();
            String shift = hour < 8 ? "morning" : hour < 16 ? "afternoon" : "night";
            return "{\"shift\":\"" + shift + "\",\"hour\":" + hour + "}";
        } catch (Exception e) {
            obs.error(e);          // 出错：onError 回调（先于 stop）
            throw e;
        } finally {
            obs.stop();            // 恰好 stop 一次：try 正常/异常都收口
        }
    }
}
```

> 装配说明（demo01 习惯的关键一环）：`new TimeTool()` 出来的对象默认**不会**被 Spring 处理 `@Autowired`——所以本关起 `ChatConfig` 先字段注入容器里的 `ObservationRegistry`，再在 `new TimeTool(registry)` 时通过构造器显式传入（registry 字段才生效）：
>
> ```java
> // src/main/java/demo/demo01/config/ChatConfig.java（本关完整版 v2）
> package demo.demo01.config;
>
> import demo.demo01.tool.TimeTool;
> import io.micrometer.observation.ObservationRegistry;
> import org.springframework.ai.chat.client.ChatClient;
> import org.springframework.beans.factory.annotation.Autowired;
> import org.springframework.context.annotation.Bean;
> import org.springframework.context.annotation.Configuration;
>
> @Configuration
> public class ChatConfig {
>
>     @Autowired
>     private ObservationRegistry registry;   // Boot 自动装配的注册表（demo01 习惯：字段注入）
>
>     @Bean
>     public ChatClient chatClient(ChatClient.Builder builder) {
>         return builder
>                 .defaultTools(new TimeTool(registry))   // ★ new 出来的工具在创建那一刻就拿到 registry
>                 .build();
>     }
> }
> ```
>
> **这是"new 出来的工具也要观测"的工程细节，教材不说、生产必踩。**

> javap 实证注记：`Observation` 上有实例方法 `error(Throwable)`/`stop()`/`openScope()`，静态方法 `start(String, Supplier<Context>, ObservationRegistry)`——**没有** `isStopped()`，也没有静态 `Observation.error(e, registry)`。所以"恰好 stop 一次"靠 try/finally 结构保证，不靠查询状态。日常业务更推荐一步式：`Observation.createNotStarted("shift.resolve", Observation.Context::new, registry).observe(() -> doResolve())`——`observe()` 自动 start/stop；上面走四步是为了让你亲眼对应 1.4 的生命周期。

## 1.6 Postman 测试

| 项 | 内容 |
|---|---|
| 方法 | `GET` |
| URL | `http://localhost:8081/demo01/chat?prompt=现在几点？当前是什么班次？给交接记录写一句总结` |

**预期现象**：

1. console 中出现两个 tool span（`getCurrentTime` + `getCurrentShift`），且 `getCurrentShift` 之内**嵌套着你手动埋的业务观测** `name='shift.resolve'`——框架观测与业务观测混排成一棵树；
2. 对比两次调用（一次只问时间、一次问时间+班次），观察 span 树差异：**span 树就是 Agent 行为的指纹**；
3. 人为在班次逻辑里抛 `RuntimeException`，再调一次：console 出现 `error='java.lang.RuntimeException...'` 字段，验证 `onError` 时机。

## 1.7 本关沉淀

- span = 有起止时间的操作记录（name/起止/KeyValues/parentId），Trace = 同 traceId 的 span 树，event = 无时长的时间点；
- Micrometer Observation 是观测门面：接 tracing 后投影为标准 span，不接也走同一生命周期——一次埋点三处受益；
- span 树 = 请求的行为指纹；一轮工具调用 = 两次 LLM 调用；
- 低/高基数分流是指标与 trace 的分水岭，工业编号一律高基数；
- 生命周期 `start → openScope → (error) → stop`，`onStop` 信息最全，是 Handler 的主战场。

**下一关**：Registry 如何把观测事件分发给 Handler？Convention 在哪个环节注入标签？→ [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作]

## 1.8 适用场景与不适用场景

**✅ 适用场景**：

- 排障第一步"慢在哪一步"——span 时间轴（gantt 视角）把 HTTP/编排/LLM/工具各段耗时从猜测变成测量；
- 判断 Agent 行为是否符合预期——span 树是行为指纹，"一轮工具调用 = 两次 LLM 调用"在树上一眼可辨、不是 bug；
- 给框架不认识的手动埋业务阶段观测——start + openScope + (error) + stop 四步，try/finally 保证恰好 stop 一次；
- 设计指标标签前做基数分诊——取值可枚举且总数有限进低基数；业务流水号/自由文本/设备编号一律高基数；
- 决定 Handler 代码写在哪个回调——onStop 信息最全（响应侧已 set），是审计/收集 Handler 的主战场。

**❌ 不适用场景**：

- 没接 tracing 时想拿真实 spanId/traceId——Observation 只是"span 的投影源"，链路身份要等 06 关 Tracer；
- 把高基数字段当指标维度——完整时间戳/设备编号进 Prometheus 是基数灾难（07 关熔断的伏笔）；
- 在 Reactor 链上跨线程手玩 scope——scope 基于 ThreadLocal，WebFlux 下必断（02 关铁律）；
- 给"无时长的瞬时点"建 span——那是 event 的职责（onError 时刻、第 3 次重试触发点）；
- 用 Observation 替代日志或指标——它是"一次埋点三处受益"的门面，不是其中任何一种的替代品。

## 1.9 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| span | 有起止时间的操作记录：name / 起止时间戳 / KeyValues / parentId 四要素 |
| Trace / Span / Event | 1 Trace = N Span（同 traceId 的树）；1 Span = 0..N Event（无时长瞬时点） |
| Observation 门面 | 接 tracing 投影为标准 span，不接也走同一生命周期——一次埋点三处受益 |
| 生命周期 | start → openScope → (error) → stop；onStop 信息最全，onError 先于 onStop |
| scope | openScope 入栈建立父子关系；同线程嵌套天然成树，跨线程靠 Reactor Context |
| 低/高基数分界 | 可枚举且总数有限 → 低基数可进指标；流水号/自由文本 → 高基数只进 trace/日志 |
| 行为指纹 | span 树 = 一次请求的行为指纹；对照实验（问/不问班次）验证观测不撒谎 |
| 恰好 stop 一次 | try/catch + finally 结构保证，不靠查询状态（Observation 无 isStopped()） |

**合上书自测**（卡住再回对应小节，规格细节优先自查）：

1. span 的四要素是什么？Trace / Span / Event 的数量关系？（§1.1）
2. `Observation.start(String, Supplier, Registry)` 静态工厂返回的观测是已开启还是未开启？与 `createNotStarted` 的差别一句话说清。（§1.4 规格表）
3. `openScope()` 返回的对象为什么推荐 try-with-resources？`Scope` 实现了哪个接口、`close()` 做什么？（§1.4/§1.5）
4. `stop()` 漏调的后果是什么？"恰好 stop 一次"为什么不能靠查询状态保证？（§1.4/§1.5）
5. `deviceId`（上万取值）该进低基数还是高基数通道？判据一句话。（§1.3）

## 1.10 架构师深水区 I：生产事故反查——span 树长相倒推根因

> 前九节是本章通关主线（§1.9 自测达标即可进下一关）；§1.10~1.13 四节是给架构师的深水区增补——生产环境里你先看到的往往不是"健康的树"，而是异常的树，倒推根因才是日常。每条结论都标了实证来源（"/tmp 实测" = 本机 JDK 21 + micrometer-observation 1.17.0 最小程序复现，验证程序思路见 §1.11）。

| # | 症状（树／数据的长相） | 根因（机制） | 第一动作 |
|---|---|---|---|
| 1 | TOOL span **没有父节点**——trace 树断成两截，出现成片**孤儿 span**（没有父亲的 span） | 父指针在**观测创建那一刻**从"当前线程的观测栈顶"取（sources 实证：`Context.setParentFromCurrentObservation`）；创建落在没有父 scope 的线程上，父就是 null——/tmp 实测三连：父只 start 未 openScope → 子 parent=null；父在主线程 scoped、子在线程池 start → parent=null | 查那条链上有没有**自建线程池／裸 new Thread／第三方回调**——Boot 4.1 已自动给 Reactor Schedulers 挂上下文恢复钩子（字节码实证），自建线程不在保护网内；过渡方案：`parentObservation(...)` 显式认父，或用 context-propagation 的 `ContextSnapshot` 带上下文过河（javap 实证 `captureAll`／`setAllThreadLocalsFrom`） |
| 2 | span **有名字没有时长**——追踪系统里挂着一条永不闭合的悬线，或整条 trace 直接消失 | 异常路径漏 `stop()`：onStop 不回调 → `DefaultTracingObservationHandler.onStop`（javap 实证）不执行 → endSpan 不发生；未走完生命周期的 span 不被导出（按官方文档，[OpenTelemetry span 生命周期](https://opentelemetry.io/docs/specs/otel/trace/api/#span-lifecycle)）——/tmp 实测：start 不 stop，onStop 回调 0 次 | 手动埋点一律 try/finally 或一步式 `observe()`；框架观测点内部已 finally 收口，**先怀疑自己手写的那几行** |
| 3 | 同一段代码出现**两个几乎等长的重叠 span**，或一次操作被记两遍 | 手动埋点与框架埋点叠了（方法体上又手动 `observe()` 一层）；或 `stop()` 被调两次——`SimpleObservation.stop` 无防重入守卫（sources），/tmp 实测双 stop → onStop 回调 2 次，收集类 Handler 双写 | grep 自己代码里的 `Observation.start`／`createNotStarted`，与 §1.2 那棵树的框架观测点名对表；自定义 Handler 写入前按 Context 判重 |
| 4 | LLM span **缺 usage 属性**——`gen_ai.usage.input_tokens`／`output_tokens` 缺失（属性名经 spring-ai-commons 2.0.0 实测打印确认） | 流式路径客户端提前断开、流没走完 → 聚合不完成 → usage 高基数属性没 set 进 Context；token 指标同样从 Usage 生成（`ModelUsageMetricsGenerator.generate(Usage, Context, MeterRegistry)` javap 实证）——Usage 不全则指标也不产出 | 与客户端断连时段对齐：是"如实记录的中断"还是聚合 bug；中断形态逐帧分析 → [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合 §8.3] |
| 5 | **日志里有 traceId，追踪系统查不到**这条 trace | 三选一：①头部采样把整条 trace 扔了——日志 MDC（日志框架按线程贴的上下文标签）里的 traceId 是"生下来就有"的身份号，采不采样它都在；②Tracer／导出器没配，span 只在内存生灭；③跨服务传播格式不匹配（Boot 4.1 元数据实证：produce 默认 `['W3C']`、consume 默认 `['W3C','B3','B3_MULTI']`，对端只发不认的格式父上下文就接不上） | 按下面的判别树走一遍；先看 `management.tracing.sampling.probability`（默认 0.1，Boot 4.1 元数据实证） |
| 6 | 指标越攒越慢、Prometheus 内存爬坡 | 高基数标签混进了指标——每个新标签取值 = 一条新时间序列（series，按标签组合区分的一条条计数线），序列数按取值数**连乘**（概念口径，[Prometheus label 实践](https://prometheus.io/docs/practices/naming/#labels)） | 按 §1.3 判据做基数分诊；熔断保险丝 → [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断 §7.5] |

事故 5 值得单独一张判别树——它是排除法决策，不是直线流程：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    S["症状：日志有 traceId，<br/>追踪系统查不到这条 trace"] --> Q1{"sampling.probability<br/>配了多少？"}
    Q1 -->|"没配或小于 1（默认 0.1）"| R1["头部采样丢的：<br/>10 次丢 9 次是正常现象，调档位"]
    Q1 -->|"设了 1.0 还查不到"| Q2{"Tracer 与导出器<br/>都在吗？"}
    Q2 -->|"没装 bridge／导出依赖"| R2["span 只在内存生灭：<br/>补 tracing bridge 与导出配置"]
    Q2 -->|"都装了"| Q3{"跨服务边界吗？"}
    Q3 -->|"是"| R3["传播格式对表：produce 默认 W3C，<br/>对端不认就接不上父上下文"]
    Q3 -->|"否"| R4["查导出开关与网络：<br/>management.tracing.export 家族"]
```

事故 5 的根因①有个反直觉点，值得一个类比：**traceId 像出生证明号，采样像医院决定要不要给你建病历**——号在出生那一刻就印在所有日志上，但病历（trace）没建，拿着号也查不到档案。

> **一问自查**：判定孤儿 span 只看"有没有父节点"够吗？（不够——还要问"父观测当时是否 openScope、子观测在哪个线程上创建"，两者都断才谈恢复，§1.13 收网。）

## 1.11 架构师深水区 II：观测自身的量化账——一次观测多少钱

"观测零成本"是幻觉，"观测很贵"也是幻觉。把账算实（/tmp 微基准：JDK 21.0.11、micrometer-observation 1.17.0、单个空 Handler、简单循环实测——非 JMH 严谨基准，数字看数量级不看个位）：

| 场景 | 实测开销 | 说明 |
|---|---|---|
| NOOP 注册表 start+stop | ≈ 0 ns（实测被 JIT 折叠进循环骨架） | registry 为 NOOP 或被 Predicate 掐掉时返回 `NoopButScopeHandlingObservation`（实测 `isNoop()=true`）——**观测开关关掉 ≈ 免费**，这是把开关设计成随时可关的底气 |
| 真实注册表 start+stop | ≈ 35 ns/次 | Context 分配 + Handler onStart/onStop 回调的地板价 |
| 真实注册表 start+openScope+stop | ≈ 56 ns/次 | 加上 ThreadLocal 观测栈的入栈／出栈 |

换算成产能：56 ns/次 × 100 万次/秒 ≈ 单核 5.6%——**单次观测的成本可忽略，观测的次数才需要管**。真实链上还有 Convention、多个 Handler、tracing 桥和指标生成叠在上面（Spring AI 一轮工具调用起步就是 4~5 个观测点），但都在同一数量级。类比：埋点像超市小票打印机，打一张纸几乎不要钱；真正烧钱的是给每张小票建"姓名+购买清单"档案柜——那是下面的基数账。

**基数爆炸的账**：Prometheus 按"标签组合"存时间序列，序列数 ≈ 各标签取值数的**乘积**——工具名（个位数）× 状态码（5）× 实例数（10）≈ 几百条，安全；混进一个上万取值的 `deviceId` 就是**万倍序列**。这就是 §1.3"工业编号一律高基数"的数学依据，保险丝装在 07 关。

怎么自测：① 微基准法——本文的做法复制即得（classpath 只需 micrometer-observation + micrometer-commons 两个 jar，`ObservationRegistry.create()` 挂一个计数 Handler 循环计时）；② 生产自检——预发压测在"观测开／关"两态下对比容器 CPU，差值即观测全链（含 Handler／桥／导出）的真实价格。

> **一问自查**：NOOP 档为什么能 ≈ 0 ns？（短路发生在创建之前——`createNotStarted` 源码第一步就判断 registry 是否 noop，根本不走 Context 分配与 Handler 回调。）

## 1.12 架构师深水区 III：采样决策——记什么、丢什么、谁来拍板

采样（sampling，决定哪些 trace 值得留存）的机制层先实证：Brave 采样器是 `brave.sampler.Sampler`，决策方法 `isSampled(long traceId)`（javap 实证；Boot 实际接的概率实现 `ProbabilityBasedSampler` 在 bridge-brave jar）——**输入只有 traceId，调用发生在 span 出生那一刻**。这就是**头部采样**（head sampling，白话：进门安检时一次性决定要不要登记你）——`ALWAYS_SAMPLE`／`NEVER_SAMPLE`／`Sampler.create(比例)` 三档；Boot 档位键 `management.tracing.sampling.probability` 默认 0.1（元数据实证），且 `Tracing.Builder.sampler(...)` 在 build 时固化（javap）——**改档位 = 改配置重启，不能热调**。

由此立刻推出一个硬结论：**"只记出错的"在头部采样做不到**——出生那一刻还不知道成败。等整条链走完、拿完整数据回看再决定留谁的，是**尾部采样**（tail sampling，白话：阅卷后择优保留试卷），要在导出链路（如 OTel Collector）层面做，概念口径按官方文档（[OpenTelemetry 采样](https://opentelemetry.io/docs/concepts/sampling/)）。

| 档位 | 丢掉的洞察 | 适配场景 |
|---|---|---|
| 100% 记录 | 不丢洞察，丢钱（存储与导出带宽随 QPS 线性涨） | 开发／预发；Agent 主链（单请求价值高，06 关 §6.6 已裁定） |
| 比例采样 | **长尾罕见路径**——恰恰是最想复盘的故障样本 | 生产外围高 QPS 服务（0.05~0.2 常规档） |
| 仅 ERROR（必须尾部采样） | 成功路径的耗时分布没了——P99／SLO 无从谈起 | 高 QPS 且成功共性已稳定、只为故障取证的服务 |

三环境档位建议（衔接 06 关的 Agent 高采样裁定，只补环境维度）：**开发 1.0**——看得见才学得会；**预发 1.0 或 0.5**——压测必须看得见长尾，否则容量结论失真；**生产分层**——Agent 主链 0.5+，外围服务 0.05~0.2，关键故障取证用尾部采样兜底。配置步骤与 `probability=0` 的形态实验不在此重复 → [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志 §6.2]。

> **一问自查**：为什么不能把 `Sampler` 写成"出错时返回 true"来实现仅 ERROR？（`isSampled` 只拿到 traceId、在 span 出生前调用——错误信息此刻还不存在；只能尾部采样回看。）

## 1.13 架构师深水区 IV：生命周期边角——流式 stop、跨线程父子、@Async 与虚拟线程

**① 流式响应：stop 时机在"流终态"，不在"响应返回"。** SSE 场景响应头先回去、流持续吐字，Observation 要等流走到终态（complete／error／cancel）才闭合——所以流式 LLM span 在 gantt（§1.1.2）上天然比同步版长一大截，**流式下的"长 span"不是病**；反过来，流没走完则 usage 不齐（§1.10 事故 4）。中断逐帧形态 → [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合 §8.3]。

**② 跨线程父子：scope 是 ThreadLocal，换线程即断，保护网有两层。** /tmp 实测把规则钉死：父 openScope 内创建子 → 有父；父只 start 没 openScope → 子是孤儿（**start ≠ 入栈，openScope 才把观测压进"当前观测"栈**——sources 原话：默认注册表用 static ThreadLocal 存 Scope）；主线程 scoped、子线程 start → 孤儿。WebFlux 正道是 Reactor Context：Boot 4.1 的 `ReactorAutoConfiguration` 已自动调用 `Hooks.enableAutomaticContextPropagation()`（字节码实证），机制是给 Schedulers 挂调度钩子——任务被派往别的线程时把 ThreadLocal 恢复回来（类比：每层楼有各自的白板，搬运工负责把白板内容抄到新楼层）。键 `spring.reactor.context-propagation` 默认 `limited`（元数据实证；AUTO／LIMITED 档位语义按官方文档）。**网只罩走 Schedulers 的切换**——自建线程池／裸 new Thread 要么 `parentObservation(...)` 显式认父，要么 `ContextSnapshot` 带上下文过河。调度器本体 → [教程 03-WebFlux与响应式编程/06-线程模型与调度器]。

**③ @Async 与虚拟线程：装饰器决定生死。** Boot 的任务执行器自动装配里准备了 `ContextPropagatingTaskDecorator`（spring-core 7.0.8 javap 实证，构造器可注入 `ContextSnapshotFactory`）——走 Boot 装配的应用级 executor，@Async 方法里的观测父子自动续上；**自建 `ThreadPoolTaskExecutor` 没这层**，须自己配 decorator。虚拟线程上 ThreadLocal 机制照常成立（每根虚拟线程独立一份），但"线程便宜"≠"上下文免费"——传播仍靠 decorator／Reactor 那两层网，坑位表 → [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.4]。

> **一问自查**：`parentObservation.start()` 之后立刻 `Observation.start(...)` 一个子观测，子会有父吗？（不会——start 只开回调不入栈，父子靠 openScope 建立，即 §1.10 事故 1 实测第 [3] 条。）

## 1.14 学完本篇的下钻地图

本篇只负责"看懂输出与生命周期"；每个方向的深水区都有正本，按需取用、一条线走到底：

| 想深入 | 正本 | 分工声明（本篇不抢的内容） |
|---|---|---|
| traceId 贯穿 HTTP／LLM／工具／日志、采样配置步骤 | [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] | §1.12 只讲决策机制；配置步骤与 Agent 高采样裁定在 06 关 |
| 指标出口、SLO 分桶、基数熔断落地 | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] | §1.11 只算"为什么会爆"的账；保险丝在 07 关 §7.5 |
| 流式观测与中断逐帧形态 | [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合] | §1.10 事故 4 只给症状判别；§8.3 有完整事件流 |
| Handler／Convention／Filter 的插拔点 | [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] | 生命周期回调"由谁在哪个环节调"在 02 关展开 |
| @Async／线程池传播实操 | [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.4 | §1.13 只给机制边界；坑位表在 10 关 |
| Schedulers 调度器本体 | [教程 03-WebFlux与响应式编程/06-线程模型与调度器] | publishOn／subscribeOn 机制与阻塞铁律 |
| gen_ai 语义约定全景 | [教程 11-企业级架构主干/03-全链路可观测性] | §1.2 只点了一个标签子集 |
| 真实项目里这套观测的全量落地 | [项目 05-对话机器人平台/09-核心代码讲解] | 流式执行链源码视角的总览复盘 |

**下一篇**：[教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作]——看懂系统内部怎么转，知道该在哪个环节插自己的代码。
