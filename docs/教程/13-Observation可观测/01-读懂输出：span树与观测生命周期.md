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

> ★ 一致性核对（实证来源）：micrometer-observation 1.17.0 sources 中 `observe(Supplier)` 的完整序列是 **start → openScope → 执行 →（异常时 error）→ stop**——上表速记省略了中间的 openScope。这不是无关紧要的细节：一步式用法**同样会把观测压进父子栈**（javadoc 五步原话），所以"推荐一步式"的红利有两条——省 try/finally，且**父子关系自动建立**（对照 §1.14 的孤儿陷阱）。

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

## 1.8 企业级应用场景

> **本节做什么**：前文 §1.1-1.7 给了两样工具——**读树的眼睛**（span 树、时间轴、低高基数、行为指纹）和**观测的一生**（start → openScope → error → stop 生命周期）。这些是**机制**；本节把它们装进真实企业的业务现场：**读懂输出反查事故**——生产环境里你先看到的往往不是健康的树，而是"变慢的请求、多出来的 span、永不闭合的悬线、爬坡的监控内存"，本节六个 demo 演练"从树长相与事件流水倒推根因"的完整动作。三重分工说清楚：与 §1.9 的分工——那边回答"什么时候该用 span 树读输出"的选型判断题，本节回答"决定用了之后，各行业怎么从输出反查事故"的行业现场题；与 00 关场景节的分工——00 关是"接入第一天的**看见**"（装上收音机、拿到输出），本节是"看见之后的**读懂**"（从树形与生命周期反查根因），两个场景节的速查表行业组合零重复。
>
> **零真实 LLM 声明**：六个场景的"模型行为"由剧本化桩模型扮演（剧本 = 控制器预先塞给桩的响应队列，桩按队列逐轮消费；桩外的 ChatClient、advisor 链、工具循环、观测总线全是框架真件），观测打点、树形指纹、基数分诊、生命周期判定全是确定性逻辑——每个 demo 照抄即可独立运行，输出可逐字复现（本批两次冷启动 + 同进程重跑比对逐字节一致）。

### 1.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：要反查的事故 | 卡点：为什么"翻日志肉眼找"不够 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 电商·大促夜客服 | 大促夜回复从秒级掉到近十秒，工单量翻倍 | 只知道"总耗时 8 秒"，慢在工具还是模型说不清，改哪都像玄学 | span 时间轴分段测量（§1.1.2，场景一） |
| 在线教育·直播课堂答疑 | 课上答疑偶发"一问跑三次模型"，运营当 bug 报障 | 两个模型 span 是不是 bug 肉眼说不清，一轮报障来回十几分钟 | 树形指纹判读表（§1.2，场景二） |
| 出行·调度 ETA Agent | 算法升级后乘客反馈"回答行为变了"，新旧版本互相甩锅 | 改版前后没有机读行为凭据，灰度评审拍不了板 | 指纹对照实验（§1.6，场景三） |
| 制造·设备巡检 Agent | 8000 台设备编号塞进指标维度，监控内存两周爬坡 | 低/高基数判据口口相传，评审没有代码闸 | 基数分诊器 + 序列数账（§1.3，场景四） |
| 保险·理赔审核管线 | 自研管线偶发"观测有名字没时长"，审计缺笔 | 漏 stop 靠人翻日志猜，追责无从谈起 | 生命周期三姿势对照（§1.4/§1.5，场景五） |
| 政务·热线工单 Agent | 合规要求"受理/派单每阶段独立留痕" | 业务阶段不是 @Tool，框架不会自动埋 | 手动埋点混排进框架树（§1.5，场景六） |
| 银行·风控审批 | 审批被质疑"凭什么比别人的慢" | 只有总时长举不出各段证据，解释权在对方手里 | 分段耗时举证（§1.1.2，场景一同款） |
| 医疗·互联网医院复诊 | 换了追踪后端，解读经验要整个重训 | 标签口径各家一个写法，人走的经验带不走 | gen_ai 语义约定统一解读（§1.2） |
| 能源·场站告警解读 | "工具开始执行"与"第 3 次重试触发"混为一谈 | 有时长的操作与瞬时事件粒度混淆，告警分级失真 | Trace/Span/Event 三兄弟（§1.1.4） |
| 法律·合同审查 Agent | 审计 Handler 写在哪个回调拿不全信息 | 写在 onStart 拿不到结果，留痕缺半截 | onStop 信息最全时机（§1.4） |
| 物流·干线调度 | 接入期想"先关观测量性能基线" | 不知道观测本身花不花资源，不敢关也不敢开 | NOOP 档 ≈ 免费的开关底气（§1.4 规格表） |
| 证券·行情问答 | 手动埋点叠在框架埋点上，一次操作记两遍 | 重叠 span 肉眼难辨，用量翻倍无人察觉 | 与框架观测点名对表 + 判重（§1.2；深水区 §1.11） |
| 游戏·结算争议回放 | 玩家申诉要精确到"哪一步卡了几秒" | 聊天记录没有起止时间戳，只能各执一词 | span 四要素之起止时间戳（§1.1.1） |
| 全行业·指标标签设计评审 | 新业务接指标，标签收口还是放开没人拍板 | 判据没有落成评审清单，每次现吵 | 判据一句话代码化（§1.3，场景四同款） |
| 全行业·值班判读手册 | 值班看到"多出来的模型 span"一律当故障 | 缺"树长相 → 定性"的固定动作，误报真报分不清 | 指纹判读表（§1.2，场景二判读表复用） |

### 1.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景六各一条 curl（场景一两条，peak/normal 各一次），全部走 HTTP、一个 Boot 应用一次冷启全跑完。全部场景**零真实 LLM 调用**：观测打点、指纹推导、基数分诊、生命周期判定是纯确定性逻辑，输出可逐字复现；"模型行为"由剧本化桩模型扮演，桩外的客户端栈（advisor 链、消息封装、工具循环）全是真的。六个场景的响应全部取自**快照差值**（问一次前记账本下标、问完取增量）：不依赖请求顺序与冷启动次数，重启即复现、重跑顺序不影响输出。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test161`、启动类 `ApplicationTest161`、路由前缀 `/test161/**`、profile 名与配置文件名 `application-test161.yaml` 逐字一致；工程号本身可以换（本篇 = **test161**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 52100 (http)` 后，执行 `export PORT=52100`，下文 curl 统一用 `http://localhost:$PORT/...`（52100 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test161/
├── pom.xml                                            # 公共件给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat
└── src/main/
    ├── java/test/test161/
    │   ├── ApplicationTest161.java                    # 启动类:挂 profile test161(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + ChatClient(真 Registry + 真工具循环 + 四工具)
    │   │   └── LedgerRadioConfig.java                 # 公共件:认领一切的收音机——事件流水 Handler
    │   ├── controller/
    │   │   ├── LatencyDiagController.java             # 场景一:耗时解剖——分段档位 + slowest 点名
    │   │   ├── TreeShapeController.java               # 场景二:树形指纹判读——直答/工具轮/两轮工具
    │   │   ├── ContrastController.java                # 场景三:新旧版对照——行为漂移布尔断言
    │   │   ├── CardinalityDiagController.java         # 场景四:基数分诊——判据代码化 + 序列数账
    │   │   ├── LifecycleDiagController.java           # 场景五:生命周期三姿势——悬线机器判定
    │   │   └── BizTreeController.java                 # 场景六:业务阶段混排树 + 包含断言
    │   ├── service/
    │   │   ├── ObservationLedger.java                 # 公共件:事件流水账本(Handler 写入,快照读出)
    │   │   ├── ScenarioAskService.java                # 公共件:「问一次」执行器(快照差值取本请求)
    │   │   ├── DiagSupport.java                       # 公共件:指纹/树/分段/判档纯函数工具箱
    │   │   └── RiskReviewService.java                 # 场景五:三种埋点姿势的被观测对象
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(零真实 LLM,观测行为与真模型同构)
    │   └── tool/
    │       ├── OrderQueryTool.java                    # 公共件:物流查询(可切"大促夜/平时"延迟档)
    │       ├── CoursewareTool.java                    # 公共件:课件知识点查询(场景二认领)
    │       ├── EtaTool.java                           # 公共件:到达时间估算(场景三认领)
    │       └── HotlineTool.java                       # 公共件:政务受理(内埋业务阶段观测,场景六认领)
    └── resources/
        └── application-test161.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 全家桶版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test161</artifactId>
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
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,事件流水 Handler 才有真总线可听 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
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

profile 配置全文（无关自动配置全部关掉，上下文才起得来；exclude 的类不在 classpath 时 Boot 静默忽略，不报错）：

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
```

启动类全文：

```java
// test/test161/ApplicationTest161.java —— 启动类:挂 profile test161,与 application-test161.yaml 逐字自洽
package test.test161;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test161 全部子包:config/controller/service/stub/tool 全被收进来
public class ApplicationTest161 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test161 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest161.class);
        app.setAdditionalProfiles("test161");
        app.run(args);
    }
}
```

**公共件（七个，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜事件流水账本：`test161/service/ObservationLedger.java`**。00 关挂的是"四类 Context 各一个类型化 Handler"；反查视角换成**一个认领一切的通用 Handler + 分类函数**——先要全量事件流（谁也不许漏），再按 Context 类型定角色。分类是"§1.4 Context 是状态袋，Handler 用类型认领"的直接落地：框架三类各有专名，Advisor 层带 `advisor:` 前缀（指纹与树都不吃它），其余一律 `biz:` + 观测名（场景五/六的手动埋点从这里认出自己）。

```java
// test/test161/service/ObservationLedger.java —— 观测事件流水账本:一个 Handler 往里写,各场景快照式读出
// 与 00 关的多 Handler 分工不同,这里只挂"一个认领一切"的通用 Handler:反查事故要的是完整事件流,
// 分类工作交给 classify(按 Context 类型定角色)——单一事实源,指纹/树/耗时三份分析吃同一份流水
package test.test161.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

import io.micrometer.observation.Observation;

@Component
public class ObservationLedger {

    /** 事件流水:start/error/stop 逐条追加,带纳秒时间戳——场景一的耗时解剖按它算分段时长 */
    public final List<ObsEvent> events = new CopyOnWriteArrayList<>();

    /**
     * 一条观测事件:role 是分类后的角色(chatClient/chatModel/tool:名/advisor:名/biz:名),
     * phase 是生命周期事件(start/error/stop),nanos 是记账时刻的 System.nanoTime()。
     * 纳秒只做差值算时长,绝不落成绝对时间进输出——绝对值会漂,差值档位才可复现
     */
    public record ObsEvent(String role, String phase, long nanos) {
        public String text() {
            return role + ":" + phase;
        }
    }

    /**
     * 角色分类:instanceof 认领(§1.4 的"Context 是状态袋,Handler 用类型认领"落地)。
     * 框架三类各有专名;Advisor 层带 advisor: 前缀(指纹与树渲染都不吃它,它是 00 关顺序账的主题);
     * 其余一律 biz: + 观测名——场景五/六的手动埋点从这里认出自己
     */
    public static String classify(Observation.Context context) {
        if (context instanceof ChatClientObservationContext) {
            return "chatClient";
        }
        if (context instanceof ChatModelObservationContext) {
            return "chatModel";
        }
        // 工具观测拼上工具名:树形指纹里 "T" 不够,反查要知道是哪个工具出的面
        if (context instanceof ToolCallingObservationContext tool) {
            return "tool:" + tool.getToolDefinition().name();
        }
        if (context instanceof AdvisorObservationContext advisor) {
            return "advisor:" + advisor.getAdvisorName();
        }
        return "biz:" + context.getName();
    }

    /** Handler 回调入口:append-only,顺序即真相,永不去重排序 */
    public void append(String role, String phase) {
        events.add(new ObsEvent(role, phase, System.nanoTime()));
    }

    /** 快照下标:ask 前记一笔,ask 后 since(base) 只取本请求增量——与冷启动次数、请求顺序彻底无关 */
    public int mark() {
        return events.size();
    }

    /** 取增量切片并固化:List.copyOf 不可变快照,账本后续再追加不影响已取出的报告 */
    public List<ObsEvent> since(int base) {
        return List.copyOf(events.subList(base, events.size()));
    }
}
```

**件 2｜认领一切的收音机：`test161/config/LedgerRadioConfig.java`**。Handler Bean 一旦挂上就会被 Boot 自动收进 ObservationRegistry——之后框架观测与手动埋点的全部事件都流进账本。注意 `onError` 也是可覆写的回调（micrometer-observation 1.17.0 javap 实证：`ObservationHandler` 的 `onStart/onError/onStop` 都是 default 方法，只有 `supportsContext` 是 abstract）——场景五的悬线判定全靠它。

```java
// test/test161/config/LedgerRadioConfig.java —— 「收音机」:一个认领一切的通用 Handler Bean
// 与 00 关的四类型化 Handler 对照:这边是反查视角——先要全量事件流,再按 classify 定角色。
// 泛型写 Observation.Context = 什么观测都收(支持判定恒真);Boot 会把这个 Bean 自动挂进
// ObservationRegistry(§0.5),之后框架与手动埋点的全部事件都流进账本
package test.test161.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test161.service.ObservationLedger;

@Configuration
public class LedgerRadioConfig {

    /**
     * 唯一的 Handler:start/error/stop 三个回调各记一笔账本,不往 console 打任何东西——
     * console 是人看的出口,这里专供机器断言;场景五的 error 事件也是从这个回调进账本的
     */
    @Bean
    public ObservationHandler<Observation.Context> ledgerHandler(ObservationLedger ledger) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                // 认领一切:反查事故不允许"某类观测没进流水"的盲区
                return true;
            }

            @Override
            public void onStart(Observation.Context context) {
                ledger.append(ObservationLedger.classify(context), "start");
            }

            @Override
            public void onError(Observation.Context context) {
                // onError 独立于 onStop(§1.4):场景五靠它证明"buggy 姿势记了错却没闭合"
                ledger.append(ObservationLedger.classify(context), "error");
            }

            @Override
            public void onStop(Observation.Context context) {
                ledger.append(ObservationLedger.classify(context), "stop");
            }
        };
    }
}
```

**件 3｜剧本化桩模型：`test161/stub/FakeChatModel.java`**。与 00 关按"话里带什么"判轮次不同，这边是**队列剧本**：控制器按场景把整份响应队列塞进来，桩按队列逐轮消费——"直答 / 一轮工具 / 两轮工具"三种树形都演得出来，反查才凑得齐对照面。观测包裹与 OpenAiChatModel 2.0.0 同构：每轮 `call` 都包一层 ChatModel 观测（`CHAT_MODEL_OPERATION.observation` + `setResponse`），几轮往返产生几个观测由真实调用次数决定。

```java
// test/test161/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 与 00 关按"话里带什么"判轮次不同,这边是队列剧本:控制器按场景把整份 ChatResponse 队列塞进来,
// 桉入队顺序逐轮消费——"直答 / 一轮工具 / 两轮工具"三种树形都演得出来,反查场景才能凑齐对照面。
// 观测层面与真模型完全同构:每轮 call 都包一层 ChatModel 观测,事件名同为 gen_ai.client.operation
package test.test161.stub;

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

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,事件流水 Handler 才收得到 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用) */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的反查面里(那是 00 关场景四的主题),metadata 留空、Handler 侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个 tool_calls 决定——替模型做"该调这个工具"的动作,工具名由剧本指定 */
    public ChatResponse toolCall(String toolName) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                "call_" + String.format("%04d", callSeq.incrementAndGet()), "FUNCTION", toolName,
                argumentsJson());
        AssistantMessage decision = AssistantMessage.builder()
                .content("")                       // 工具轮 content 是空串:协议层的正常表现(00 关实测)
                .toolCalls(List.of(call))
                .build();
        return new ChatResponse(List.of(new Generation(decision)), ChatResponseMetadata.builder().build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel 同构 */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参传 null = 不挂自定义 Convention,走 DefaultChatModelObservationConvention(框架默认口径)
                .observation(null, new DefaultChatModelObservationConvention(), () -> obsContext, this.registry)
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

    /** 工具入参 JSON:由 record 经映射器序列化产出(线格式字段生成方式=record+Jackson,不手写字面量) */
    private String argumentsJson() {
        return mapper.writeValueAsString(new EmptyArgs());
    }

    /** 工具入参契约 record:本篇四个工具都是零参工具,序列化产物就是空对象线格式 */
    public record EmptyArgs() {
    }
}
```

**件 4｜行业工具四件套**。四个 @Tool 一次给全（每个十余行、零参零业务逻辑），装配一次到位——四个场景各自只消费其中一个：场景一 `queryOrder`（可切延迟档）、场景二 `queryCoursework`、场景三 `computeEta`、场景六 `acceptCase`（注意它要显式拿 registry——正文 §1.5 "new 出来的工具也要观测"的同款纪律）。

```java
// test/test161/tool/OrderQueryTool.java —— 场景一:物流查询工具,"大促夜下游慢"由可调延迟模拟
// 不挂 @Component:工具对象经 ToolCallbacks.from(...) 注册进 ChatClient 的 defaultTools
package test.test161.tool;

import org.springframework.ai.tool.annotation.Tool;

public class OrderQueryTool {

    /** 下游耗时档位:大促夜 300ms / 平时 20ms,由控制器按 traffic 参数切换(本 demo 单线程假设) */
    private volatile int delayMillis = 20;

    /** 切档入口:场景一的端点在问之前设档,延迟发生在工具内部——慢的是"下游",不是模型 */
    public void setDelayMillis(int delayMillis) {
        this.delayMillis = delayMillis;
    }

    /**
     * 零参工具:与正文 TimeTool.getCurrentTime 同款——工具决策复杂度留给桩剧本,工具只管"执行慢不慢"。
     * 返回值是固定文案:工具的"执行结果"由 demo 定死,确定性才谈得上逐字对照
     */
    @Tool(description = "按订单号查询物流轨迹")
    public String queryOrder() {
        try {
            // 模拟查物流下游(真实场景是 REST 到物流服务):sleep 是"下游变慢"的舞台道具
            Thread.sleep(delayMillis);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // 恢复中断位再走异常路径,吞中断是并发大忌
            throw new IllegalStateException("物流查询被中断", e);
        }
        return "订单 A1001 已送达小区驿站，等待取件";
    }
}
```

```java
// test/test161/tool/CoursewareTool.java —— 场景二:课件知识点查询,直播课堂答疑 Agent 的"行动"环节
// 不挂 @Component:工具对象经 ToolCallbacks.from(...) 注册进 ChatClient 的 defaultTools
package test.test161.tool;

import org.springframework.ai.tool.annotation.Tool;

public class CoursewareTool {

    /**
     * 零参固定返回:答疑是否"真查了课件"由树形指纹 T 的有无判定,工具返回内容本身不参与判定——
     * 这正是反查的要点:先看链路长相,再看内容对错
     */
    @Tool(description = "查询本讲课件的知识点摘要")
    public String queryCoursework() {
        return "本讲重点：span 的四要素（name/起止/KeyValues/parentId）与一次观测的生命周期";
    }
}
```

```java
// test/test161/tool/EtaTool.java —— 场景三:到达时间估算,出行调度 Agent 新版才接入的"行动"环节
// 不挂 @Component:工具对象经 ToolCallbacks.from(...) 注册进 ChatClient 的 defaultTools
package test.test161.tool;

import org.springframework.ai.tool.annotation.Tool;

public class EtaTool {

    /**
     * 零参固定返回:新旧两版的行为差异不体现在返回文案上,而体现在"链路上有没有这个工具节点"——
     * 场景三的指纹对照正是冲着这一点去的:行为漂移先看树长相,再谈回答质量
     */
    @Tool(description = "估算从上车点到目的地的预计到达时间")
    public String computeEta() {
        return "滨江到机场预计 42 分钟，当前路况畅通";
    }
}
```

```java
// test/test161/tool/HotlineTool.java —— 场景六:政务热线受理工具,内部手动埋"业务阶段"观测
// 与正文 §1.5 的 TimeTool.getCurrentShift 同款手法:new 出来的工具也要观测——registry 由装配方
// 在 new 的那一刻通过构造器显式传入(默认不会被 Spring 处理 @Autowired,教材不说、生产必踩)
package test.test161.tool;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.annotation.Tool;

public class HotlineTool {

    /** registry 由 AgentStackConfig 在 new 时传入:工具内手动埋的业务观测才有真总线可发 */
    private final ObservationRegistry registry;

    public HotlineTool(ObservationRegistry registry) {
        this.registry = registry;
    }

    /**
     * 受理一条政务咨询:框架只认识"调了 acceptCase 这个工具",业务要求的"受理阶段独立留痕"
     * 靠手动埋点补上——业务观测名 case.accept 与框架观测混排进同一棵树(§1.5 四步走)
     */
    @Tool(description = "受理一条政务咨询并生成工单号")
    public String acceptCase() {
        // 手动埋"业务阶段"观测:start() + openScope() + error() + stop() 四步走完整个生命周期
        Observation obs = Observation.start("case.accept", Observation.Context::new, registry);
        try (Observation.Scope scope = obs.openScope()) {
            // 模拟受理落簿(真实场景是写工单系统):工单号是剧本定死的确定性演示数据,不取当前时间
            String caseNo = "RW-20261121-088";
            return "受理成功：咨询件 " + caseNo + " 进入派单队列";
        }
        catch (Exception e) {
            obs.error(e);          // 出错：onError 回调（先于 stop）
            throw e;
        }
        finally {
            obs.stop();            // 恰好 stop 一次：try 正常/异常都收口
        }
    }
}
```

**件 5｜Agent 装配：`test161/config/AgentStackConfig.java`**。与 00 关同构：桩是容器里唯一的 ChatModel Bean（yaml 已排除 OpenAI 自动配置，"零真实 LLM"是结构保证不是自觉）；ChatClient 用五参 builder 显式传入真 Registry 与观测版 ToolCallingManager——ChatClient/ChatModel/Tool 三层观测走同一条真总线，反查所依据的树形指纹才有同一事实源。

```java
// test/test161/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient + 工具四件套
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演:
// ChatClient 用五参 builder 显式传入容器 ObservationRegistry 与观测版 ToolCallingManager,
// 保证 ChatClient/ChatModel/Tool 三层观测走同一条真总线——反查所依据的树形指纹才有同一事实源。
// 四个工具此刻一次注册到位(每个场景只消费其中一个):装配必须一次编译通过,这是单工程多场景的折中
package test.test161.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test161.stub.FakeChatModel;
import test.test161.tool.CoursewareTool;
import test.test161.tool.EtaTool;
import test.test161.tool.HotlineTool;
import test.test161.tool.OrderQueryTool;

@Configuration
public class AgentStackConfig {

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉。手工 @Bean 注册,桩类保持在 stub 包纯净 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry) {
        return new FakeChatModel(registry);
    }

    /** 物流查询工具做成 Bean:场景一的端点要拿到实例切换"大促夜/平时"延迟档,其余三个工具内联注册 */
    @Bean
    public OrderQueryTool orderQueryTool() {
        return new OrderQueryTool();
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿它执行 @Tool 并发工具观测 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, OrderQueryTool orderTool, ObservationRegistry registry) {
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测(spring.ai.tool)从这里发进真总线
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                // 四件套一次挂齐:场景一 queryOrder / 场景二 queryCoursework / 场景三 computeEta /
                // 场景六 acceptCase——HotlineTool 按正文 §1.5 的纪律显式传入 registry
                .defaultTools(ToolCallbacks.from(orderTool, new CoursewareTool(), new EtaTool(),
                        new HotlineTool(registry)))
                .build();
    }
}
```

**件 6｜「问一次」执行器：`test161/service/ScenarioAskService.java`**。快照差值三步（记下标 → 问一次 → 取增量）只写一次，六个端点才不会各抄一份时序敏感代码。

```java
// test/test161/service/ScenarioAskService.java —— 六个场景共用的「问一次」执行器
// 职责:ask 前给账本记 base 下标,执行一次 ChatClient 调用,ask 后取增量切片拼出 AskReport——
// 报告里的每条观测事件都属于本请求,重复调用、乱序调用都不影响逐字复现。
// 为什么是服务层而不是各控制器自己做:快照差值只写一次,六个端点才不会各抄一份时序敏感代码
package test.test161.service;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import test.test161.service.ObservationLedger.ObsEvent;

@Service
public class ScenarioAskService {

    // 问法收拢成常量:各端点用同一份问题,输出才可跨场景对账;散在各控制器里迟早改漂
    public static final String ORDER_QUESTION = "我的订单 A1001 发货到哪了？";
    public static final String COURSE_QUESTION = "这门课的重点是什么？";
    public static final String ETA_QUESTION = "从滨江到机场要多久？";
    public static final String HOTLINE_QUESTION = "帮我受理一件关于落户政策的咨询";

    private final ChatClient client;
    private final ObservationLedger ledger;

    /** 构造注入:ChatClient 由 AgentStackConfig 装配,账本是唯一的观测读取通道 */
    public ScenarioAskService(ChatClient client, ObservationLedger ledger) {
        this.client = client;
        this.ledger = ledger;
    }

    /** 问一次:返回答案 + 本请求的全部观测事件(含 advisor 层,分析侧各自按角色取用) */
    public AskReport ask(String question) {
        // 快照差值两连:ask 前记下标——账本是累加的,切片只取本请求新增的那段
        int base = ledger.mark();
        // 真实的客户端栈:advisor 链(含自动注册的工具循环顾问)→ ChatModel → 工具,只有模型是桩
        String answer = client.prompt().user(question).call().content();
        return new AskReport(question, answer, ledger.since(base));
    }

    /** 一次问答的完整观测报告:六个场景各自投影其中一部分(指纹/树/耗时/生命周期) */
    public record AskReport(String question, String answer, List<ObsEvent> events) {
    }
}
```

**件 7｜反查分析工具箱：`test161/service/DiagSupport.java`**。指纹、树渲染、分段耗时、桶级判档全部是"事件流水进、判定结果出"的纯函数——输入一样输出就一样，这是"输出可逐字复现"的结构保证，不是靠运气不漂。

```java
// test/test161/service/DiagSupport.java —— 反查分析的纯函数工具箱:指纹/树渲染/分段耗时/桶级判档
// 全部是"事件流水进、判定结果出"的静态方法,不碰任何 Spring 类型——确定性分析就该是纯函数,
// 输入一样输出就一样,这是"输出可逐字复现"的结构保证(不是靠运气不漂)
package test.test161.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import test.test161.service.ObservationLedger.ObsEvent;

public final class DiagSupport {

    private DiagSupport() {
    }

    /**
     * 树形指纹:只取 start 事件,chatClient→C / chatModel→M / tool:→T,advisor 与 biz 不参与。
     * 为什么用 start 不用全量:指纹表达的是"树上长了哪些节点",闭合顺序是另一维(00 关场景六)
     */
    public static String fingerprint(List<ObsEvent> events) {
        StringBuilder sb = new StringBuilder();
        for (ObsEvent e : events) {
            if (!"start".equals(e.phase())) {
                continue;
            }
            String role = e.role();
            if ("chatClient".equals(role)) {
                sb.append("C ");
            }
            else if ("chatModel".equals(role)) {
                sb.append("M ");
            }
            else if (role.startsWith("tool:")) {
                sb.append("T ");
            }
            // advisor: 与 biz: 不参与指纹——前者是 00 关顺序账的主题,后者是业务阶段,不属于链路骨架
        }
        // 去掉尾空格:C M T M
        return sb.toString().strip();
    }

    /** 指纹判读表:生产上把它落成配置或代码闸,新形状没进表就不该放行上线 */
    public static String verdict(String fingerprint) {
        return switch (fingerprint) {
            case "C M" -> "直答：单轮模型，零工具";
            case "C M T M" -> "正常工具轮：两轮模型夹一轮工具";
            case "C M T M T M" -> "超预期：工具轮×2——先对照产品预期轮次再定性，多轮未必是 bug";
            default -> "未收录形状——先把它加进判读表，再谈放行";
        };
    }

    /** 一段有起止的操作:label 是展示名,ms 是纳秒差换算的毫秒(只用于内部比较,不进输出) */
    public record Timed(String label, long ms) {
    }

    /**
     * 分段耗时:用栈把 start/stop 配成对,算每段的毫秒数。
     * chatClient 是总时长不进分段表(totalMs 单独算);chatModel 多轮时按出现顺序编轮次。
     * advisor 层不进分段表:它是包住整段循环的外壳(00 关场景六的主题),
     * 混进来会把"最慢段"抢走——反查要看的是模型/工具这些业务分段
     */
    public static List<Timed> timedSegments(List<ObsEvent> events) {
        List<Timed> out = new ArrayList<>();
        Deque<ObsEvent> open = new ArrayDeque<>();
        int modelRound = 0;
        for (ObsEvent e : events) {
            if (e.role().startsWith("advisor:")) {
                continue;
            }
            if ("start".equals(e.phase())) {
                open.push(e);
            }
            else if ("stop".equals(e.phase()) && !open.isEmpty()) {
                ObsEvent opened = open.pop();
                if ("chatClient".equals(opened.role())) {
                    continue;    // 总时长单独算:分段表只看"内层谁最慢"
                }
                long ms = (e.nanos() - opened.nanos()) / 1_000_000;
                String label = "chatModel".equals(opened.role())
                        ? "chatModel 第" + (++modelRound) + "轮"
                        : opened.role();
                out.add(new Timed(label, ms));
            }
        }
        return out;
    }

    /** 总时长:chatClient 一对的纳秒差——反查的"总账"与分段表分开看,先看总账再追分段的纪律 */
    public static long totalMs(List<ObsEvent> events) {
        long startNanos = 0;
        long stopNanos = 0;
        for (ObsEvent e : events) {
            if ("chatClient".equals(e.role()) && "start".equals(e.phase())) {
                startNanos = e.nanos();
            }
            if ("chatClient".equals(e.role()) && "stop".equals(e.phase())) {
                stopNanos = e.nanos();
            }
        }
        return (stopNanos - startNanos) / 1_000_000;
    }

    /**
     * 桶级判档:Thread.sleep 的实际耗时每次会漂几毫秒,绝对值不可复现;
     * 档位边界离 sleep 预算足够远(预算 20ms 与 300ms,档位 5/50/1000),判定才逐字稳定。
     * 这也是反查纪律:看相对大小,不是抠绝对值
     */
    public static String bucket(long ms) {
        if (ms < 5) {
            return "<5ms";
        }
        if (ms < 50) {
            return "5-50ms";
        }
        if (ms < 1000) {
            return "50-1000ms";
        }
        return "1s+";
    }

    /**
     * 树渲染:按 start 入层/stop 退层缩进,advisor 层不参与(00 关场景六已给它的顺序账)。
     * 同线程串行下"区间嵌套"与 scope 栈一致,所以纯事件流水就能重建树的形状
     */
    public static List<String> renderTree(List<ObsEvent> events) {
        List<String> lines = new ArrayList<>();
        int depth = 0;
        for (ObsEvent e : events) {
            if (e.role().startsWith("advisor:")) {
                continue;
            }
            if ("start".equals(e.phase())) {
                lines.add("  ".repeat(depth) + e.role());
                depth++;
            }
            else if ("stop".equals(e.phase())) {
                depth--;
            }
        }
        return lines;
    }

    /**
     * 区间包含判定:inner 的全部事件是否都落在 outer 的 start 与 stop 之间。
     * 场景六用它证明"手动埋的业务观测是工具观测的孩子"——混排不是巧合,是 openScope 的结构结果
     */
    public static boolean nestedWithin(List<ObsEvent> events, String outerPrefix, String innerPrefix) {
        int outerStartIdx = -1;
        int outerStopIdx = events.size();
        int innerFirstIdx = -1;
        int innerLastIdx = -1;
        for (int i = 0; i < events.size(); i++) {
            ObsEvent e = events.get(i);
            boolean isStart = "start".equals(e.phase());
            boolean isStop = "stop".equals(e.phase());
            if (e.role().startsWith(outerPrefix)) {
                if (isStart && outerStartIdx < 0) {
                    outerStartIdx = i;
                }
                if (isStop) {
                    outerStopIdx = i;
                }
            }
            if (e.role().startsWith(innerPrefix)) {
                if (isStart && innerFirstIdx < 0) {
                    innerFirstIdx = i;
                }
                if (isStop) {
                    innerLastIdx = i;
                }
            }
        }
        return outerStartIdx >= 0 && innerFirstIdx > outerStartIdx && innerLastIdx >= 0
                && innerLastIdx < outerStopIdx;
    }
}
```

**场景一：电商大促·客服 Agent 夜间变慢——span 时间轴把"慢在哪一段"变成测量**

**业务现场**：大促夜客服 Agent 回复从秒级掉到近十秒，工单量翻倍，值班同学只知道"总耗时 8 秒"。**痛点**：慢在物流查询工具还是模型往返说不清——改哪都像玄学，改完还可能白改。**落点**：§1.1.2 的 span 时间轴视角——各段起止时间戳算出分段耗时，"慢在哪一步"从猜测变成测量。**设计要点**：工具内 sleep 模拟"大促夜下游慢"（300ms）与"平时"（20ms）两档；输出给**档位**不给毫秒绝对值（sleep 实际耗时每次漂几毫秒，档位边界 5/50/1000 离预算足够远，判定才逐字可复现——反查看相对大小，不是抠绝对值）；量之前先预热一发（JVM 首次调用带类加载/JIT 抖动，能把 `<5ms` 档顶穿）。

先看这次反查的完整交互：

```mermaid
sequenceDiagram
    participant U as 值班/验收同学
    participant C as LatencyDiagController
    participant S as ScenarioAskService
    participant M as FakeChatModel（桩）
    participant T as OrderQueryTool
    participant L as ObservationLedger
    U->>C: GET /test161/diag/latency?mode=peak
    C->>C: orderTool.setDelayMillis(300)（切"大促夜"档）
    C->>S: ask（预热一发，不进报告）
    S->>M: prompt
    M-->>S: 直答（烧热 JVM）
    C->>S: ask（正式测量，先记账本下标）
    S->>M: 第 1 轮 prompt
    M-->>S: tool_calls（决定调 queryOrder）
    S->>T: 执行 queryOrder（sleep 300ms，下游慢）
    T-->>S: 物流结果
    S->>M: 第 2 轮 prompt
    M-->>S: 汇总文字
    S->>L: since(base) 取本请求事件流水
    S-->>C: AskReport（answer + events）
    C->>C: 分段配对算耗时 → 桶级判档 → 点名 slowest
    C-->>U: JSON：slowest = tool:queryOrder
```

这张图读完应得出：测量的不是"感觉慢"，而是事件流水里每段的起止差；桩的瞬时响应反衬出工具段的真实占比——slowest 是算出来的，不是猜出来的。

场景一的端点全文：

```java
// test/test161/controller/LatencyDiagController.java —— 场景一:大促夜变慢反查,span 分段耗时解剖
// 输出设计成"档位"而非毫秒绝对值:sleep 实际耗时每次漂几毫秒,档位边界(5/50/1000)离预算
// (20/300)足够远,判定才逐字可复现——反查看相对大小,不是抠绝对值
package test.test161.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test161.service.DiagSupport;
import test.test161.service.DiagSupport.Timed;
import test.test161.service.ScenarioAskService;
import test.test161.service.ScenarioAskService.AskReport;
import test.test161.stub.FakeChatModel;
import test.test161.tool.OrderQueryTool;

@RestController
@RequestMapping("/test161")
public class LatencyDiagController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;
    private final OrderQueryTool orderTool;

    public LatencyDiagController(ScenarioAskService askService, FakeChatModel model, OrderQueryTool orderTool) {
        this.askService = askService;
        this.model = model;
        this.orderTool = orderTool;
    }

    @GetMapping("/diag/latency")
    public Map<String, Object> latency(@RequestParam(defaultValue = "peak") String mode) {
        // 档位:大促夜 300ms(下游物流查询慢),平时 20ms——慢的是工具,模型仍是桩的瞬时响应
        int delayMillis = "normal".equals(mode) ? 20 : 300;
        orderTool.setDelayMillis(delayMillis);

        // 预热一次再量:JVM 首次调用带类加载/JIT 抖动,能把 <5ms 的档位顶穿——
        // 预热纪律与 Kafka/观测同学的经验同源:先烧热,再测量
        model.script(List.of(model.text("预热完成")));
        askService.ask("预热一下");

        // 正式测量:一轮工具的完整剧本(第 1 轮发 tool_calls,工具执行,第 2 轮汇总)
        model.script(List.of(
                model.toolCall("queryOrder"),
                model.text("已为您查到：订单 A1001 已送达小区驿站，等待取件")));
        AskReport report = askService.ask(ScenarioAskService.ORDER_QUESTION);

        // 分段表:内层各段按档位给档;最慢段直接点名——反查的第一落点
        List<Timed> segments = DiagSupport.timedSegments(report.events());
        List<Map<String, String>> segmentRows = new ArrayList<>();
        for (Timed timed : segments) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("segment", timed.label());
            row.put("bucket", DiagSupport.bucket(timed.ms()));
            segmentRows.add(row);
        }
        String slowest = segments.stream()
                .max((a, b) -> Long.compare(a.ms(), b.ms()))
                .map(Timed::label)
                .orElse("（无分段）");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode);
        body.put("segments", segmentRows);
        body.put("totalBucket", DiagSupport.bucket(DiagSupport.totalMs(report.events())));
        body.put("slowest", slowest);
        body.put("answer", report.answer());
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test161/diag/latency?mode=peak"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"mode":"peak","segments":[{"segment":"chatModel 第1轮","bucket":"<5ms"},{"segment":"tool:queryOrder","bucket":"50-1000ms"},{"segment":"chatModel 第2轮","bucket":"<5ms"}],"totalBucket":"50-1000ms","slowest":"tool:queryOrder","answer":"已为您查到：订单 A1001 已送达小区驿站，等待取件"}
```

```bash
curl -s "http://localhost:$PORT/test161/diag/latency?mode=normal"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"mode":"normal","segments":[{"segment":"chatModel 第1轮","bucket":"<5ms"},{"segment":"tool:queryOrder","bucket":"5-50ms"},{"segment":"chatModel 第2轮","bucket":"<5ms"}],"totalBucket":"5-50ms","slowest":"tool:queryOrder","answer":"已为您查到：订单 A1001 已送达小区驿站，等待取件"}
```

两档对照的判读：

1. **两档的 slowest 都是 `tool:queryOrder`**——模型往返是桩的瞬时响应，慢的源头在工具内部；大促夜的反查第一落点从"模型"排除到"工具"，只花了一次 curl；
2. **档位随档变脸**：`50-1000ms` → `5-50ms`，`totalBucket` 同步降档——把 §1.1.2 那句"耗时从猜测变成测量"落成了机器可断言的字段；
3. **advisor 层观测不进分段表**——它是包住整段循环的外壳，混进来会把"最慢段"抢走（本批实跑的教训：不过滤时 slowest 会被外层 Tool Calling Advisor 占走，反查就失焦了）；
4. 真实场景的下一步是把该工具的下游（物流服务）再拆观测——树会再长一层，反查顺着最慢段往下钻，直到钻到可行动的那一层。

**场景二：在线教育·直播课堂答疑——两个模型 span 是不是 bug，指纹说了算**

**业务现场**：直播课堂答疑 Agent，运营报障"有时候一问跑三次模型，是不是死循环了"。**痛点**：§1.2 说过"一轮工具调用 = 两次 LLM 调用不是 bug"，但"两轮工具三次模型"正不正常没人说得清——肉眼数 span 数得心慌，报障一来回十几分钟。**落点**：§1.2 的树结构 + §1.6 的"树形差异"——把树长相压缩成**指纹字符串**（`C M` / `C M T M` / `C M T M T M`），配一张判读表，值班照表定性。**设计要点**：三份剧本演三种形态（直答/一轮工具/两轮工具）；指纹只取 start 事件的 C/M/T 三类角色（advisor 与业务观测不参与）；判读表落成代码——`default` 分支的措辞就是纪律："未收录形状先加表再谈放行"。

场景二的端点全文：

```java
// test/test161/controller/TreeShapeController.java —— 场景二:直播课堂答疑反查,树形指纹判读
// 两个模型 span 是不是 bug、多出来的工具轮正不正常——肉眼说不清,指纹字符串说得清:
// 树形指纹从事件流水机械推导,判读表一张,值班同学照表定性,不再"看起来有问题就报障"
package test.test161.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test161.service.DiagSupport;
import test.test161.service.ScenarioAskService;
import test.test161.service.ScenarioAskService.AskReport;
import test.test161.stub.FakeChatModel;

@RestController
@RequestMapping("/test161")
public class TreeShapeController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;

    public TreeShapeController(ScenarioAskService askService, FakeChatModel model) {
        this.askService = askService;
        this.model = model;
    }

    @GetMapping("/diag/treeshape")
    public Map<String, Object> treeshape(@RequestParam String scenario) {
        // 三份剧本 = 三种课堂答疑形态:直答 / 一轮工具(产品预期) / 两轮工具(运营口中"跑了好几次")
        switch (scenario) {
            case "direct" -> model.script(List.of(model.text("本讲重点是 span 的四要素与一次观测的生命周期")));
            case "tool" -> model.script(List.of(
                    model.toolCall("queryCoursework"),
                    model.text("结合课件：本讲重点是 span 四要素与生命周期三阶段")));
            case "double" -> model.script(List.of(
                    model.toolCall("queryCoursework"),
                    model.toolCall("queryCoursework"),
                    model.text("再次核对课件后：重点是 span 四要素、生命周期与低高基数")));
            default -> throw new IllegalArgumentException("未知 scenario：" + scenario);
        }
        AskReport report = askService.ask(ScenarioAskService.COURSE_QUESTION);

        // 指纹 + 判读 + 树渲染三件一起给:字符串指纹是机读凭据,树渲染是人读的同一事实
        String fingerprint = DiagSupport.fingerprint(report.events());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scenario", scenario);
        body.put("fingerprint", fingerprint);
        body.put("verdict", DiagSupport.verdict(fingerprint));
        body.put("tree", DiagSupport.renderTree(report.events()));
        return body;
    }
}
```

三次判读连跑（直答 / 一轮工具 / 两轮工具）：

```bash
curl -s "http://localhost:$PORT/test161/diag/treeshape?scenario=direct"
curl -s "http://localhost:$PORT/test161/diag/treeshape?scenario=tool"
curl -s "http://localhost:$PORT/test161/diag/treeshape?scenario=double"
```

预期输出（三行 JSON 原文，逐字对照）：

```
{"scenario":"direct","fingerprint":"C M","verdict":"直答：单轮模型，零工具","tree":["chatClient","  chatModel"]}
{"scenario":"tool","fingerprint":"C M T M","verdict":"正常工具轮：两轮模型夹一轮工具","tree":["chatClient","  chatModel","  tool:queryCoursework","  chatModel"]}
{"scenario":"double","fingerprint":"C M T M T M","verdict":"超预期：工具轮×2——先对照产品预期轮次再定性，多轮未必是 bug","tree":["chatClient","  chatModel","  tool:queryCoursework","  chatModel","  tool:queryCoursework","  chatModel"]}
```

判读要点：

1. **指纹是机械推导的**——从事件流水的 start 事件压出 C/M/T，零主观判断；报障单里贴上指纹字符串，值班与运营说的是同一种话；
2. **`C M T M` 不是 bug**——§1.2 的"一轮工具调用 = 两次 LLM 调用"在指纹上就是 `C M T M`；运营口中"跑了好几次"的 `C M T M T M` 也不必然是死循环——判读表把它标成"超预期"而不是"异常"，定性要对照产品预期轮次；
3. **树渲染与指纹同源**——`tree` 数组是同一份流水的缩进渲染，人眼复核与机器判定不会各说各话；
4. 真实落法：判读表进值班手册或网关代码闸，新 Agent 上线先把"产品预期指纹"登记进表。

**场景三：出行调度·ETA Agent 改版对照——行为漂移是布尔值不是感觉**

**业务现场**：调度算法升级灰度期，乘客反馈"回答行为变了"，新旧版本的工程师各执一词。**痛点**：改版前后没有机读行为凭据——回答文本本来就有随机性，比文本等于比玄学。**落点**：§1.6 的对照实验——同一问法在旧版/新版两份剧本下各跑一次，树形指纹一比对，`drifted` 是布尔值。**设计要点**：漂移判定只看链路结构不看回答文本（文本会漂，结构不会）；`detail` 只描述结构差异，不评价答案好坏——评价是评估的事，反查只对"行为变没变"负责。

场景三的端点全文：

```java
// test/test161/controller/ContrastController.java —— 场景三:调度 Agent 改版对照,行为漂移检测
// 同一问法跑"旧版/新版"两份剧本:旧版直答,新版多一轮 ETA 工具——指纹一比对,
// 漂移与否是布尔值不是感觉;灰度评审拿这份凭据说话,不靠"我觉得回答变了"
package test.test161.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test161.service.DiagSupport;
import test.test161.service.ScenarioAskService;
import test.test161.service.ScenarioAskService.AskReport;
import test.test161.stub.FakeChatModel;

@RestController
@RequestMapping("/test161")
public class ContrastController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;

    public ContrastController(ScenarioAskService askService, FakeChatModel model) {
        this.askService = askService;
        this.model = model;
    }

    @GetMapping("/diag/contrast")
    public Map<String, Object> contrast() {
        // 旧版剧本:直答——升级前的行为基线
        model.script(List.of(model.text("滨江到机场约 50 分钟，走主城大道")));
        AskReport oldRun = askService.ask(ScenarioAskService.ETA_QUESTION);

        // 新版剧本:接入 ETA 工具再汇总——升级后的行为,链路上多出 T 节点与一轮模型
        model.script(List.of(
                model.toolCall("computeEta"),
                model.text("滨江到机场预计 42 分钟，当前路况畅通")));
        AskReport newRun = askService.ask(ScenarioAskService.ETA_QUESTION);

        // 指纹对照:drifted 是布尔断言,不看回答文本只看链路长相——文本会漂,结构不会
        String oldFingerprint = DiagSupport.fingerprint(oldRun.events());
        String newFingerprint = DiagSupport.fingerprint(newRun.events());
        boolean drifted = !oldFingerprint.equals(newFingerprint);

        Map<String, Object> oldBody = new LinkedHashMap<>();
        oldBody.put("fingerprint", oldFingerprint);
        oldBody.put("answer", oldRun.answer());
        Map<String, Object> newBody = new LinkedHashMap<>();
        newBody.put("fingerprint", newFingerprint);
        newBody.put("answer", newRun.answer());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", ScenarioAskService.ETA_QUESTION);
        body.put("old", oldBody);
        body.put("new", newBody);
        body.put("drifted", drifted);
        // 细节只描述结构差异,不评价答案好坏——评价是评估的事,反查只对"行为变没变"负责
        body.put("detail", drifted
                ? "新版链路多出一轮工具 computeEta 与一次模型往返——行为漂移成立，灰度需评估"
                : "两版链路指纹一致——结构无漂移");
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test161/diag/contrast"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"question":"从滨江到机场要多久？","old":{"fingerprint":"C M","answer":"滨江到机场约 50 分钟，走主城大道"},"new":{"fingerprint":"C M T M","answer":"滨江到机场预计 42 分钟，当前路况畅通"},"drifted":true,"detail":"新版链路多出一轮工具 computeEta 与一次模型往返——行为漂移成立，灰度需评估"}
```

判读要点：

1. **`drifted=true` 一票定性**——升级引入了一轮工具往返，这本身就是用户可感知的行为变化（多一次工具耗时、回答口径从"背出来的"变"现算的"）；灰度评审要不要放行，证据链已经齐了；
2. **与场景二分工**：场景二判"这一次请求长该不该长这样"（对产品预期），场景三判"新版本和旧版本长得一样不一样"（对基线）——一张指纹两种用法；
3. **换模型供应商同理**：§1.2 说过 gen_ai 标签语义约定跨后端统一——供应商切换的灰度期，同一套指纹对照照样成立。

**场景四：制造·设备巡检——低/高基数判据落成代码闸，序列数账当场算清**

**业务现场**：巡检 Agent 接入 8000 台设备，有人把 `deviceId` 塞进了指标维度，两周后 Prometheus 内存爬坡、查询变慢。**痛点**：§1.3 的判据"取值可枚举且总数 < 数百"只活在口头，评审没有代码闸——每个新业务接指标都现吵一遍。**落点**：§1.3 判据一句话代码化：分诊器对候选标签逐个判 low/high，并顺手算一笔**序列数账**（序列数 ≈ 各标签取值数连乘）——"监控变慢"的病根当场算清。**设计要点**：候选清单是 demo 数据（估计值由业务评审给出）；`distinct=-1` 表示"不可枚举/每请求唯一"，天然高基数，连估计都不必估。

场景四的端点全文：

```java
// test/test161/controller/CardinalityDiagController.java —— 场景四:巡检 Agent 标签基数分诊
// §1.3 的判据一句话代码化:估计取值数 < 500 且可枚举 → 低基数可进指标;否则只进 trace/日志。
// 再算一笔序列数账:低基数组合相乘是安全区,混进万级编号直接万倍——"监控变慢"的病根当场算清
package test.test161.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test161")
public class CardinalityDiagController {

    /** 判据阈值:§1.3 的"总数 < 数百"落成常量——评审标准进代码,不再口口相传 */
    private static final long LOW_CARDINALITY_LIMIT = 500;

    /**
     * 候选标签清单(demo 数据,估计值由业务评审给出):
     * distinct=-1 表示"不可枚举/每请求唯一",天然高基数,连估计都不必估
     */
    private record LabelSpec(String key, String sample, long distinct, String distinctDisplay) {
    }

    private static final List<LabelSpec> CANDIDATES = List.of(
            new LabelSpec("spring.ai.tool.definition.name", "inspectMachine", 6, "6"),
            new LabelSpec("gen_ai.operation.name", "chat", 2, "2"),
            new LabelSpec("gen_ai.system", "deepseek", 1, "1"),
            new LabelSpec("custom.deviceId", "DEV-0000～DEV-7999", 8000, "8000（万级设备编号）"),
            new LabelSpec("custom.traceId", "4bf92f3577b34da6…", -1, "每请求一个，不可枚举"),
            new LabelSpec("custom.errorDetail", "自由文本报错描述", -1, "自由文本，不可枚举"));

    @GetMapping("/diag/cardinality")
    public Map<String, Object> cardinality() {
        List<Map<String, String>> rows = new ArrayList<>();
        // 序列数账:低基数各键取值数相乘 = 安全区的序列总数;高基数键一混入就乘炸
        long lowOnlySeries = 1;
        for (LabelSpec spec : CANDIDATES) {
            boolean low = spec.distinct() >= 0 && spec.distinct() < LOW_CARDINALITY_LIMIT;
            Map<String, String> row = new LinkedHashMap<>();
            row.put("key", spec.key());
            row.put("sample", spec.sample());
            row.put("distinct", spec.distinctDisplay());
            row.put("verdict", low ? "low" : "high");
            row.put("destination", low ? "指标+trace 双通道" : "只进 trace/日志");
            rows.add(row);
            if (low) {
                lowOnlySeries *= spec.distinct();
            }
        }
        // deviceId 的账:8000 台设备编号混进维度 = 序列数连乘万倍(§1.3 的数学依据)
        long withDeviceId = lowOnlySeries * 8000;

        Map<String, Object> account = new LinkedHashMap<>();
        account.put("lowOnlySeries", lowOnlySeries);
        account.put("withDeviceIdSeries", withDeviceId);
        account.put("verdict", "低基数组合 " + lowOnlySeries + " 条是安全区；混入万级编号 = 万倍序列，内存爬坡的病根");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("labels", rows);
        body.put("account", account);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test161/diag/cardinality"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"labels":[{"key":"spring.ai.tool.definition.name","sample":"inspectMachine","distinct":"6","verdict":"low","destination":"指标+trace 双通道"},{"key":"gen_ai.operation.name","sample":"chat","distinct":"2","verdict":"low","destination":"指标+trace 双通道"},{"key":"gen_ai.system","sample":"deepseek","distinct":"1","verdict":"low","destination":"指标+trace 双通道"},{"key":"custom.deviceId","sample":"DEV-0000～DEV-7999","distinct":"8000（万级设备编号）","verdict":"high","destination":"只进 trace/日志"},{"key":"custom.traceId","sample":"4bf92f3577b34da6…","distinct":"每请求一个，不可枚举","verdict":"high","destination":"只进 trace/日志"},{"key":"custom.errorDetail","sample":"自由文本报错描述","distinct":"自由文本，不可枚举","verdict":"high","destination":"只进 trace/日志"}],"account":{"lowOnlySeries":12,"withDeviceIdSeries":96000,"verdict":"低基数组合 12 条是安全区；混入万级编号 = 万倍序列，内存爬坡的病根"}}
```

判读要点：

1. **三个框架键全判 low**——`spring.ai.tool.definition.name`/`gen_ai.operation.name`/`gen_ai.system` 的取值天然可枚举（§1.3 的表），这就是"框架默认标签安全"的代码化验证；
2. **序列数账是连乘不是连加**——`6 × 2 × 1 = 12` 条是安全区；`deviceId` 一混入就是 `12 × 8000 = 96000` 条，万倍序列——§1.3"工业编号一律高基数"的数学依据当场算清（熔断保险丝在 07 关）；
3. **`traceId` 与自由文本是"天然 high"**——不可枚举连估都不用估，`distinct=-1` 直接收高基数通道；
4. 真实落法：把候选清单换成你们业务的候选标签表，评审会直接 curl 这个端点过闸——判据落成代码，吵架变跑分。

**场景五：保险理赔·审核管线悬线——三种埋点姿势，漏 stop 当场现形**

**业务现场**：自研理赔审核管线手动埋了观测，偶发"追踪系统里有名字没时长的悬线"、审计缺笔。**痛点**：漏 stop 是异常路径的结构问题，靠人翻日志猜不出哪段代码漏的——§1.4 说过 `stop()` 漏调 = 永不闭合，但"怎么漏的"要用事件流水摆出来才有说服力。**落点**：§1.4 生命周期 + §1.5 四步走——三种埋点姿势（四步走/一步式 observe/反面 buggy）跑同一个业务，账本切片直接给出各自的事件流水，`stopCount=0` 就是悬线的机器判定。**设计要点**：三种姿势跑同一个 `doReview`，坏单（`claimId=C-404`）抛异常走 error 路径——姿势间唯一的差别就是埋点结构，事件流水一对照，"漏 stop 是结构问题不是运气问题"当场实证。

场景五的被观测对象全文：

```java
// test/test161/service/RiskReviewService.java —— 场景五的被观测对象:理赔审核管线(手动埋点的三种姿势)
// 三种姿势跑同一个 doReview:正常单走 start→stop,坏单(claimId=C-404)抛异常走 error 路径——
// 三种姿势在账本里留下的事件流水各不相同,这正是"漏 stop 是结构问题,不是运气问题"的实证
package test.test161.service;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.stereotype.Service;

@Service
public class RiskReviewService {

    private final ObservationRegistry registry;

    /** registry 注入:框架观测有框架埋,自研管线的观测必须自己埋——这是 §1.5 的主题 */
    public RiskReviewService(ObservationRegistry registry) {
        this.registry = registry;
    }

    /**
     * 姿势一(正解):四步走 start/openScope/error/stop——try/finally 结构保证
     * "异常与正常都恰好 stop 一次",不靠查询状态(Observation 没有 isStopped(),§1.5 javap 注记)
     */
    public String reviewFourStep(String claimId) {
        Observation obs = Observation.start("riskReview", Observation.Context::new, registry);
        try (Observation.Scope scope = obs.openScope()) {
            return doReview(claimId);
        }
        catch (RuntimeException e) {
            obs.error(e);          // 出错：先记 error 再上抛——onError 回调发生在 onStop 之前(§1.4)
            throw e;
        }
        finally {
            obs.stop();            // 收口：正常/异常两条路都必然走到，悬线无处生长
        }
    }

    /** 姿势二(推荐日常用):一步式 observe——start/error/stop 全自动,异常原样上抛,两行顶一坨 try/finally */
    public String reviewOneStep(String claimId) {
        return Observation.createNotStarted("riskReview", Observation.Context::new, registry)
                .observe(() -> doReview(claimId));
    }

    /**
     * 姿势三(反面教材):记了 error 却漏了 stop——与姿势一唯一的差别是少一个 finally。
     * 追踪系统里它是永不闭合的悬线;收集类 Handler 少记一笔、指标少计一次,审计凭空缺一段
     */
    public String reviewBuggy(String claimId) {
        Observation obs = Observation.start("riskReview", Observation.Context::new, registry);
        try {
            return doReview(claimId);
        }
        catch (RuntimeException e) {
            obs.error(e);          // 记了错，却忘了收口——悬线就是这么长出来的
            throw e;
        }
        // ← 这里少了 finally { obs.stop(); }
    }

    /** 真实业务:理赔件不存在就抛——异常路径是场景五的主角,不是边缘情况 */
    private String doReview(String claimId) {
        if ("C-404".equals(claimId)) {
            throw new IllegalStateException("理赔件 " + claimId + " 不存在");
        }
        return "理赔件 " + claimId + " 审核通过：材料齐全，转入打款队列";
    }
}
```

场景五的端点全文：

```java
// test/test161/controller/LifecycleDiagController.java —— 场景五:理赔审核悬线反查,生命周期三姿势对照
// 三种埋点姿势跑同一个业务(正常单/坏单),账本切片直接给出事件流水:
// stopCount=0 就是悬线的机器判定——"观测有名字没时长"不用再靠人翻日志猜
package test.test161.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test161.service.ObservationLedger;
import test.test161.service.ObservationLedger.ObsEvent;
import test.test161.service.RiskReviewService;

@RestController
@RequestMapping("/test161")
public class LifecycleDiagController {

    private final RiskReviewService reviewService;
    private final ObservationLedger ledger;

    public LifecycleDiagController(RiskReviewService reviewService, ObservationLedger ledger) {
        this.reviewService = reviewService;
        this.ledger = ledger;
    }

    @GetMapping("/diag/lifecycle")
    public Map<String, Object> lifecycle(@RequestParam String mode, @RequestParam String claim) {
        // 快照差值:只取本次审核产生的观测事件,前序请求的流水不掺和
        int base = ledger.mark();
        String outcome;
        try {
            outcome = switch (mode) {
                case "fourStep" -> reviewService.reviewFourStep(claim);
                case "oneStep" -> reviewService.reviewOneStep(claim);
                case "buggy" -> reviewService.reviewBuggy(claim);
                default -> throw new IllegalArgumentException("未知 mode：" + mode);
            };
        }
        catch (RuntimeException e) {
            // 业务异常在这里收口:端点要交出的是"事件流水长什么样",不是 500 错误页
            outcome = "审核失败：" + e.getMessage();
        }
        List<ObsEvent> events = ledger.since(base);

        // 机器判定:stopCount 与 errorCount 是悬线/闭合的唯一凭据
        long stopCount = events.stream().filter(e -> "stop".equals(e.phase())).count();
        long errorCount = events.stream().filter(e -> "error".equals(e.phase())).count();
        String verdict;
        if (stopCount == 0) {
            verdict = "悬线：有 start 没有 stop——观测永不闭合，指标少计一笔，审计缺一段";
        }
        else if (errorCount > 0) {
            verdict = "异常也闭合：error 之后仍然 stop——审计拿得到完整一生";
        }
        else {
            verdict = "正常闭合：start 与 stop 成对——onStop 是信息最全的时机";
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode);
        body.put("claim", claim);
        body.put("events", events.stream().map(ObsEvent::text).toList());
        body.put("stopCount", stopCount);
        body.put("errorCount", errorCount);
        body.put("verdict", verdict);
        body.put("outcome", outcome);
        return body;
    }
}
```

三姿势连跑（正解×正常单 / 一步式×坏单 / 反面×坏单）：

```bash
curl -s "http://localhost:$PORT/test161/diag/lifecycle?mode=fourStep&claim=C-2001"
curl -s "http://localhost:$PORT/test161/diag/lifecycle?mode=oneStep&claim=C-404"
curl -s "http://localhost:$PORT/test161/diag/lifecycle?mode=buggy&claim=C-404"
```

预期输出（三行 JSON 原文，逐字对照）：

```
{"mode":"fourStep","claim":"C-2001","events":["biz:riskReview:start","biz:riskReview:stop"],"stopCount":1,"errorCount":0,"verdict":"正常闭合：start 与 stop 成对——onStop 是信息最全的时机","outcome":"理赔件 C-2001 审核通过：材料齐全，转入打款队列"}
{"mode":"oneStep","claim":"C-404","events":["biz:riskReview:start","biz:riskReview:error","biz:riskReview:stop"],"stopCount":1,"errorCount":1,"verdict":"异常也闭合：error 之后仍然 stop——审计拿得到完整一生","outcome":"审核失败：理赔件 C-404 不存在"}
{"mode":"buggy","claim":"C-404","events":["biz:riskReview:start","biz:riskReview:error"],"stopCount":0,"errorCount":1,"verdict":"悬线：有 start 没有 stop——观测永不闭合，指标少计一笔，审计缺一段","outcome":"审核失败：理赔件 C-404 不存在"}
```

三行流水的对照判读：

1. **四步走 × 正常单**：`[start, stop]` 成对——`finally` 保证正常路收口；
2. **一步式 × 坏单**：`[start, error, stop]`——`observe()` 自动补 error 与 stop（§1.4 那张一致性核对说的五步序列），异常原样上抛但观测完整闭合，审计拿得到"失败发生在哪一步"；
3. **buggy × 坏单**：`[start, error]`、`stopCount=0`——悬线当场现形：记了 error 却没闭合，§1.4 说的"不调 = 永不闭合（无 stop 事件、无指标计数）"逐字兑现；
4. **反查的打法**：生产上发现悬线，第一动作不是猜代码，而是 grep 自家 `Observation.start`/`createNotStarted` 调用点对照本场景三条流水——少 `finally` 的那个就是嫌疑犯（深水区 §1.11 有完整的悬线/孤儿症状学）。

**场景六：政务热线·业务阶段留痕——手动埋点混排进框架树**

**业务现场**：热线 Agent 上合规条款要求"受理、派单每个业务阶段有独立留痕"，可业务阶段不是 `@Tool`，框架不会替你埋。**痛点**：在工具方法体里随手加 println 留痕与请求无关联，回放时认不出"这次受理属于哪次问答"。**落点**：§1.5 手动埋"业务阶段"观测（四步走 + openScope）——业务观测与框架观测混排进同一棵树，回放时父子关系就是业务阶段的归属凭据。**设计要点**：`HotlineTool` 按 §1.5 的纪律在 `new` 时显式拿 registry；端点交出树渲染与**包含判定**（biz 的全部事件是否落在 tool 的 start 与 stop 之间）——"业务观测是工具观测的孩子"是布尔断言，不是画图巧合。

场景六的端点全文：

```java
// test/test161/controller/BizTreeController.java —— 场景六:政务热线业务阶段留痕,手动观测混排进框架树
// 框架只认识"调了 acceptCase 工具",合规要的"受理阶段独立留痕"由工具内手动埋点补上——
// 端点交出树渲染与包含判定:业务观测是不是工具观测的孩子,是布尔断言不是感觉
package test.test161.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test161.service.DiagSupport;
import test.test161.service.ScenarioAskService;
import test.test161.service.ScenarioAskService.AskReport;
import test.test161.stub.FakeChatModel;

@RestController
@RequestMapping("/test161")
public class BizTreeController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;

    public BizTreeController(ScenarioAskService askService, FakeChatModel model) {
        this.askService = askService;
        this.model = model;
    }

    @GetMapping("/diag/biztree")
    public Map<String, Object> biztree() {
        // 剧本:第 1 轮决定调受理工具,工具内手动埋 case.accept,第 2 轮汇总答复
        model.script(java.util.List.of(
                model.toolCall("acceptCase"),
                model.text("受理完成：咨询件 RW-20261121-088 进入派单队列")));
        AskReport report = askService.ask(ScenarioAskService.HOTLINE_QUESTION);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", report.question());
        // 树渲染:biz:case.accept 出现在 tool:acceptCase 的下一层——手动观测混排进框架树的直观证据
        body.put("tree", DiagSupport.renderTree(report.events()));
        // 包含判定:biz 全部事件落在 tool 的 start 与 stop 之间——"孩子"是结构事实,不是画图巧合
        body.put("bizUnderTool", DiagSupport.nestedWithin(report.events(), "tool:", "biz:case.accept"));
        body.put("answer", report.answer());
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test161/diag/biztree"
```

预期输出（单行 JSON 原文，逐字对照）：

```
{"question":"帮我受理一件关于落户政策的咨询","tree":["chatClient","  chatModel","  tool:acceptCase","    biz:case.accept","  chatModel"],"bizUnderTool":true,"answer":"受理完成：咨询件 RW-20261121-088 进入派单队列"}
```

判读要点：

1. **树长相即合规凭据**——`biz:case.accept` 缩进在 `tool:acceptCase` 下一层：框架观测与业务观测混排成一棵树（§1.5 预期现象 1 的机器版），回放时"这次受理属于哪次问答"由父子关系直接回答；
2. **`bizUnderTool=true` 是结构事实**——包含判定基于事件流水的区间嵌套，同线程串行下与 scope 栈一致；哪天有人把手动埋点挪出了工具方法体（比如挪到线程池），这个布尔值第一个翻脸——比合规抽查早很多步报警；
3. **两轮模型夹一轮业务**——树里 `chatModel` 出现两次、业务阶段一次，正是"一轮工具调用 = 两次 LLM 调用"（§1.2）加一层业务观测的完整形态；
4. 与场景五合起来看：§1.5 的四步走既能"埋得全"（场景六的树），也能"漏得惨"（场景五的悬线）——结构决定命运。

❓ **一问自查**：六个场景分别消费了本篇的哪个机制来反查事故？为什么耗时反查给"档位"不给毫秒绝对值、而指纹可以逐字比对？场景五 buggy 姿势在追踪系统与指标侧各损失了什么？（判据：场景一 → §1.1.2 时间轴，用事件流水纳秒差算分段耗时，配桶级判档（§1.4 规格表的 start/stop 语义）——sleep 实际耗时每跑必漂，绝对值不可复现而档位边界离预算足够远，指纹则是离散字符拼装天然逐字稳定；场景二 → §1.2 树结构 + §1.6 树形差异，start 事件压成 C/M/T 指纹配判读表；场景三 → 同一指纹做新旧基线对照，`drifted` 是布尔断言；场景四 → §1.3 判据代码化 + 序列数连乘账；场景五 → §1.4 生命周期 + §1.5 恰好 stop 一次，`stopCount=0` 即悬线机器判定，损失 = 追踪侧一条永不闭合的悬线、指标侧少计一笔、审计缺一段；场景六 → §1.5 手动埋业务观测 + openScope 混排进树，包含判定证明父子是结构事实。）

## 1.9 适用场景与不适用场景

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

## 1.10 本章总结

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

## 1.11 架构师深水区 I：生产事故反查——span 树长相倒推根因

> 前九节是本章通关主线（§1.10 自测达标即可进下一关）；§1.11~1.14 四节是给架构师的深水区增补——生产环境里你先看到的往往不是"健康的树"，而是异常的树，倒推根因才是日常。每条结论都标了实证来源（"/tmp 实测" = 本机 JDK 21 + micrometer-observation 1.17.0 最小程序复现，验证程序思路见 §1.12）。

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

> **一问自查**：判定孤儿 span 只看"有没有父节点"够吗？（不够——还要问"父观测当时是否 openScope、子观测在哪个线程上创建"，两者都断才谈恢复，§1.14 收网。）

## 1.12 架构师深水区 II：观测自身的量化账——一次观测多少钱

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

## 1.13 架构师深水区 III：采样决策——记什么、丢什么、谁来拍板

采样（sampling，决定哪些 trace 值得留存）的机制层先实证：Brave 采样器是 `brave.sampler.Sampler`，决策方法 `isSampled(long traceId)`（javap 实证；Boot 实际接的概率实现 `ProbabilityBasedSampler` 在 bridge-brave jar）——**输入只有 traceId，调用发生在 span 出生那一刻**。这就是**头部采样**（head sampling，白话：进门安检时一次性决定要不要登记你）——`ALWAYS_SAMPLE`／`NEVER_SAMPLE`／`Sampler.create(比例)` 三档；Boot 档位键 `management.tracing.sampling.probability` 默认 0.1（元数据实证），且 `Tracing.Builder.sampler(...)` 在 build 时固化（javap）——**改档位 = 改配置重启，不能热调**。

由此立刻推出一个硬结论：**"只记出错的"在头部采样做不到**——出生那一刻还不知道成败。等整条链走完、拿完整数据回看再决定留谁的，是**尾部采样**（tail sampling，白话：阅卷后择优保留试卷），要在导出链路（如 OTel Collector）层面做，概念口径按官方文档（[OpenTelemetry 采样](https://opentelemetry.io/docs/concepts/sampling/)）。

| 档位 | 丢掉的洞察 | 适配场景 |
|---|---|---|
| 100% 记录 | 不丢洞察，丢钱（存储与导出带宽随 QPS 线性涨） | 开发／预发；Agent 主链（单请求价值高，06 关 §6.6 已裁定） |
| 比例采样 | **长尾罕见路径**——恰恰是最想复盘的故障样本 | 生产外围高 QPS 服务（0.05~0.2 常规档） |
| 仅 ERROR（必须尾部采样） | 成功路径的耗时分布没了——P99／SLO 无从谈起 | 高 QPS 且成功共性已稳定、只为故障取证的服务 |

三环境档位建议（衔接 06 关的 Agent 高采样裁定，只补环境维度）：**开发 1.0**——看得见才学得会；**预发 1.0 或 0.5**——压测必须看得见长尾，否则容量结论失真；**生产分层**——Agent 主链 0.5+，外围服务 0.05~0.2，关键故障取证用尾部采样兜底。配置步骤与 `probability=0` 的形态实验不在此重复 → [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志 §6.2]。

> **一问自查**：为什么不能把 `Sampler` 写成"出错时返回 true"来实现仅 ERROR？（`isSampled` 只拿到 traceId、在 span 出生前调用——错误信息此刻还不存在；只能尾部采样回看。）

## 1.14 架构师深水区 IV：生命周期边角——流式 stop、跨线程父子、@Async 与虚拟线程

**① 流式响应：stop 时机在"流终态"，不在"响应返回"。** SSE 场景响应头先回去、流持续吐字，Observation 要等流走到终态（complete／error／cancel）才闭合——所以流式 LLM span 在 gantt（§1.1.2）上天然比同步版长一大截，**流式下的"长 span"不是病**；反过来，流没走完则 usage 不齐（§1.11 事故 4）。中断逐帧形态 → [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合 §8.3]。

**② 跨线程父子：scope 是 ThreadLocal，换线程即断，保护网有两层。** /tmp 实测把规则钉死：父 openScope 内创建子 → 有父；父只 start 没 openScope → 子是孤儿（**start ≠ 入栈，openScope 才把观测压进"当前观测"栈**——sources 原话：默认注册表用 static ThreadLocal 存 Scope）；主线程 scoped、子线程 start → 孤儿。WebFlux 正道是 Reactor Context：Boot 4.1 的 `ReactorAutoConfiguration` 已自动调用 `Hooks.enableAutomaticContextPropagation()`（字节码实证），机制是给 Schedulers 挂调度钩子——任务被派往别的线程时把 ThreadLocal 恢复回来（类比：每层楼有各自的白板，搬运工负责把白板内容抄到新楼层）。键 `spring.reactor.context-propagation` 默认 `limited`（元数据实证；AUTO／LIMITED 档位语义按官方文档）。**网只罩走 Schedulers 的切换**——自建线程池／裸 new Thread 要么 `parentObservation(...)` 显式认父，要么 `ContextSnapshot` 带上下文过河。调度器本体 → [教程 03-WebFlux与响应式编程/06-线程模型与调度器]。

**③ @Async 与虚拟线程：装饰器决定生死。** Boot 的任务执行器自动装配里准备了 `ContextPropagatingTaskDecorator`（spring-core 7.0.8 javap 实证，构造器可注入 `ContextSnapshotFactory`）——走 Boot 装配的应用级 executor，@Async 方法里的观测父子自动续上；**自建 `ThreadPoolTaskExecutor` 没这层**，须自己配 decorator。虚拟线程上 ThreadLocal 机制照常成立（每根虚拟线程独立一份），但"线程便宜"≠"上下文免费"——传播仍靠 decorator／Reactor 那两层网，坑位表 → [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.4]。

> **一问自查**：`parentObservation.start()` 之后立刻 `Observation.start(...)` 一个子观测，子会有父吗？（不会——start 只开回调不入栈，父子靠 openScope 建立，即 §1.11 事故 1 实测第 [3] 条。）

## 1.15 学完本篇的下钻地图

本篇只负责"看懂输出与生命周期"；每个方向的深水区都有正本，按需取用、一条线走到底：

| 想深入 | 正本 | 分工声明（本篇不抢的内容） |
|---|---|---|
| traceId 贯穿 HTTP／LLM／工具／日志、采样配置步骤 | [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] | §1.13 只讲决策机制；配置步骤与 Agent 高采样裁定在 06 关 |
| 指标出口、SLO 分桶、基数熔断落地 | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] | §1.12 只算"为什么会爆"的账；保险丝在 07 关 §7.5 |
| 流式观测与中断逐帧形态 | [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合] | §1.11 事故 4 只给症状判别；§8.3 有完整事件流 |
| Handler／Convention／Filter 的插拔点 | [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作] | 生命周期回调"由谁在哪个环节调"在 02 关展开 |
| @Async／线程池传播实操 | [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.4 | §1.14 只给机制边界；坑位表在 10 关 |
| Schedulers 调度器本体 | [教程 03-WebFlux与响应式编程/06-线程模型与调度器] | publishOn／subscribeOn 机制与阻塞铁律 |
| gen_ai 语义约定全景 | [教程 11-企业级架构主干/03-全链路可观测性] | §1.2 只点了一个标签子集 |
| 真实项目里这套观测的全量落地 | [项目 05-对话机器人平台/09-核心代码讲解] | 流式执行链源码视角的总览复盘 |

**下一篇**：[教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作]——看懂系统内部怎么转，知道该在哪个环节插自己的代码。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §1.8 企业级应用场景（15 行行业速查总表〔电商大促夜客服变慢/在线教育直播课堂答疑/出行调度 ETA/制造设备巡检/保险理赔审核管线/政务热线工单/银行风控审批/医疗互联网医院/能源场站告警/法律合同审查/物流干线调度/证券行情问答/游戏结算争议/全行业标签评审/全行业值班判读——行业+落点组合与 00 关场景节零重复〕+ 6 场景 × test161 单 Boot 工程一次冷启 11 条 curl 全 HTTP：①电商大促夜耗时解剖——事件流水纳秒差分段 + 桶级判档（峰值 tool 档 50-1000ms / 平时 5-50ms，slowest 均点名 tool:queryOrder；advisor 层外壳不进分段表——实跑教训：混入会被外层 Tool Calling Advisor 抢走最慢段）+ 预热纪律（JVM 首调抖动能顶穿 <5ms 档）；②直播课堂答疑树形指纹判读——start 事件压 C/M/T 指纹（C M=直答 / C M T M=正常工具轮 / C M T M T M=超预期对照产品轮次定性）+ 树渲染同源人机双出口；③出行 ETA 改版对照——新旧两剧本同一问法，drifted 布尔断言（C M vs C M T M），漂移只看链路结构不看回答文本；④制造巡检基数分诊——§1.3 判据代码化（阈值 500，distinct=-1 天然 high）+ 序列数连乘账 12 → 96000（万倍）当场算清；⑤保险理赔生命周期三姿势对照——四步走×正常单 [start,stop] / 一步式×坏单 [start,error,stop]（observe 自动收口、异常原样上抛）/ buggy×坏单 [start,error] stopCount=0 悬线机器判定（漏 finally 的结构缺陷当场现形）；⑥政务热线业务阶段留痕——HotlineTool 内 §1.5 四步走手动埋 case.accept 混排进框架树（biz:case.accept 缩进在 tool:acceptCase 下一层）+ 包含判定 bizUnderTool=true（区间嵌套=结构事实）〕；FakeChatModel 桩改队列剧本制（控制器整份塞入按序消费——直答/一轮工具/两轮工具三种树形都可演），只覆写 call(Prompt) 唯一 abstract（javap 实证）+ getOptions() 返回 DefaultToolCallingChatOptions，观测包裹与 OpenAiChatModel 2.0.0 同构；全部零真实 LLM、输出可逐字复现实跑取证：两次冷启动（52100/52167）+ 同进程重跑 11 条 curl 输出逐字节一致（DiagSupport 一次「以文档为准回写磁盘」修正后追加第三次冷启 52324 复验仍逐字一致），pom/yaml/启动类/7 公共件+6 场景件共 18 个 java 代码块与 /tmp/test161 盘上文件程序化逐字节 diff 全 MATCH；铁律 0 javap 补证：ObservationHandler 的 onStart/onError/onStop 均 default 仅 supportsContext abstract、Observation.Context.getName()（micrometer-observation 1.17.0）——通用认领 Handler 与 biz: 角色分类的成立前提；原 §1.8-1.14 顺移 §1.9-1.15（篇内自引 11 处同步：§1.13×3/§1.12/§1.11×2/§1.10~1.13 range/§1.10×3/§1.9（range 先行替换防波纹号尾漏换），插入前降序执行防级联；全库对本篇引用逐处核实后同步 6 个他篇 11 处：02 篇 §1.4/§1.10-1.13、03 篇 §1.12、04 篇 §1.11/§1.10/§1.10-1.13、05 篇 §1.10、09 篇 §1.11/§1.10/§1.10-1.13、12 篇 §1.12/§1.10-1.13（知识地图行——首轮 grep 样式漏检、全库残留扫描补抓）——均指深水区与量化账，改后语义逐处复核）；结构自检 0 发现 + mermaid audit 1 块 0 阻断 + parse 全过（本节新增 1 时序图））
