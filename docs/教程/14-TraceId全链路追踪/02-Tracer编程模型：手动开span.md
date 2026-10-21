# Tracer 编程模型：手动开 span

> **定位**：自动埋点覆盖不到的角落（自建线程池里的任务、非 HTTP 入口的消息消费、一段你想单独计时的业务逻辑），需要你**手动开 span**。本关把 `Tracer` 的编程模型讲透：`startScopedSpan` 与 `withSpan` 的区别、`SpanInScope` 的 try-with-resources 铁律、tag/event/error 的工业语义、以及"忘关 scope"这个最经典的翻车现场。
>
> **读者画像**：读过 00/01 关，能读 traceId，现在要在自己代码里造 span。
>
> **前置阅读**：[教程 00-Agent基础与核心/01-Spring-AI框架入门]。


## 2.1 API 全景（全部 javap 实证，micrometer-tracing 1.7.0）

```mermaid
classDiagram
    class Tracer {
        <<interface>>
        +nextSpan() Span
        +nextSpan(Span parent) Span
        +startScopedSpan(String name) ScopedSpan
        +withSpan(Span span) SpanInScope
        +spanBuilder() Span$Builder
        +currentSpan() Span
        +currentSpanCustomizer() SpanCustomizer
        +currentTraceContext() CurrentTraceContext
    }
    class Span {
        <<interface>>
        +start() Span
        +name(String) Span
        +tag(String, String) Span
        +event(String) Span
        +error(Throwable) Span
        +remoteServiceName(String) Span
        +end() void
        +context() TraceContext
    }
    class ScopedSpan {
        +tag(String, String) ScopedSpan
        +event(String) ScopedSpan
        +error(Throwable) ScopedSpan
        +end() void
    }
    class SpanInScope {
        <<interface Closeable>>
        +close() void
    }
    Tracer ..> Span
    Tracer ..> ScopedSpan
    Tracer ..> SpanInScope
```

三兄弟一句话分工：

| API | 返回 | 适用 |
|-----|------|------|
| `startScopedSpan(name)` | `ScopedSpan` | **同步代码块计时**：开 span + 进 scope 一步到位，`end()` 同时收 span 和 scope。最常用。 |
| `tracer.nextSpan()` + `span.start()` | `Span` | 只想要 span 对象、暂不占 scope（如跨线程携带，本关 2.5） |
| `tracer.withSpan(span)` | `SpanInScope` | 把一个已 start 的 span 设为当前（配合 nextSpan 用）；**必须 close** |

**方法级规格**（javap 实证，micrometer-tracing 1.7.0）——这张表回答"三兄弟各自收什么参数、吐什么回来、谁来收尾"：

| 方法签名 | 参数 | 返回值 | 收尾责任 |
|---------|------|--------|---------|
| `startScopedSpan(String name)` | `name`：span 名，小写点分层级（如 `time.format`） | `ScopedSpan`（独立接口，**不是** `Span` 的子类型） | 调 `end()` 收尾（同时收 span 与 scope）；**接口未实现 `AutoCloseable`**（见 2.2 实证警示） |
| `nextSpan()` | 无参：自动以当前 span 为父 | `Span` | `start()`/`end()` 都由你调 |
| `nextSpan(Span parent)` | `parent`：显式指定的父 span（跨线程传父，2.5） | `Span` | 同上 |
| `withSpan(Span span)` | `span`：已 start 的 span | `SpanInScope`（**`implements Closeable`**，唯一方法 `close()`） | `close()` 必须调——try-with-resources 天然适配 |
| `spanBuilder()` | 无参 | `Span.Builder`（`setParent`/`setNoParent`/`kind`/`remoteServiceName` 等细粒度定制后 `start()`） | 同裸 `Span` |

**scope 是什么**：span 是"记录"，scope 是"当前线程/Reactor 链上谁在场"。MDC 里的 traceId 来自 scope，不是来自 span 对象本身——所以**没进 scope 的 span 不会让日志带号**。

## 2.2 最小手动 span：给 TimeTool 记一次"业务子段"

场景：`getCurrentTime` 里的格式化逻辑（代表任何你想单独观测的业务子段）想有自己的 span。完整文件：

```java
// src/main/java/demo/demo01/tools/TimeTool.java（本关完整版）
package demo.demo01.tools;

import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Slf4j
public class TimeTool {

    private final Tracer tracer;

    public TimeTool(Tracer tracer) {
        this.tracer = tracer;
    }

    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        log.info("开始调用工具");
        // ★ try-with-resources 是铁律：漏 close scope 会污染后续日志的 traceId（2.4 翻车现场）
        try (var ignored = tracer.startScopedSpan("time.format")) {
            // 从这里开始：span=time.format，MDC 的 spanId 变成它的
            log.info("进入业务子段 time.format");
            return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        }   // ★ try 块退出即关 scope：恢复父级、日志 spanId 回到 spring.ai.tool
        // 注意：ScopedSpan 无需手动 end——close 时自动 end（与裸 Span 不同）
    }
}
```

> **⚠ 实证警示（铁律 0，javac 对 micrometer-tracing 1.7.0 实测）**：`ScopedSpan` 接口**未实现 `AutoCloseable`**（javac 报错：`ScopedSpan无法转换为AutoCloseable`），上面代码块的 try-with-resources 写法**在当前锁定版本编译不过**。可编译的等价形态是 try/finally + `end()`——"离开这段必须收尾"的纪律不变：

```java
        ScopedSpan scoped = tracer.startScopedSpan("time.format");
        try {
            log.info("进入业务子段 time.format");
            return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } finally {
            scoped.end();   // ★ 离开子段必须调：闭合 span 记录 + 恢复父级 scope（MDC 的 spanId 回到 spring.ai.tool）
        }
```

> 真正能塞进 try-with-resources 的是 `withSpan` 返回的 `SpanInScope`（`implements Closeable`，2.5 范式）——`ScopedSpan.end()` 与 `SpanInScope.close()` 是两类收尾，别混用。

**✅ 立即验证**：跑起来后请求一次时间接口（`curl "http://localhost:8080/ask?q=now"` 或沿用 00 关的入口），控制台预期（时间戳与 id 值每次不同，**判据是 spanId 三段变化**）：

```text
INFO [demo01,a1b2c3d4e5f6a7b8,98ab12cd34ef56ab] ... : 开始调用工具        ← spanId=98ab...（spring.ai.tool 的 span）
INFO [demo01,a1b2c3d4e5f6a7b8,77fe01ba99cc12de] ... : 进入业务子段 time.format ← spanId 变了（time.format 的 span，traceId 不变）
INFO [demo01,a1b2c3d4e5f6a7b8,98ab12cd34ef56ab] ... : （工具返回后的后续日志）  ← spanId 复原（end() 生效）
```

三段判据：第 1 行与第 3 行 spanId 相同（父级）、第 2 行不同（子段）、三行 traceId 一致——这就是"手动 span 开关一次"的完整可见证据；族谱上 `time.format` 挂在 `spring.ai.tool` 下面（01 关的树多了一层）。

**写法选择（与上方实证警示对齐）**：`startScopedSpan` 在锁定的 micrometer-tracing 1.7.0 编译不过 try-with-resources，用 try/finally + `end()`；要 try-with-resources 的"忘了也安全"，用 §2.5 的 `withSpan` + `SpanInScope`（`implements Closeable`）——两条路都能过编译，**选一条全工程统一**。

## 2.3 tag / event / error：span 的三支笔

| 方法 | 语义 | 工业用法 |
|------|------|---------|
| `tag(k, v)` | span 全程有效的键值对 | 业务属性：`tenant=plant-a`（注意基数！值必须有限可枚举，[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] 基数熔断同理） |
| `event(name)` | 时间轴上的**点**事件 | 状态迁移：`llm-first-token`（首 token 到达时刻，流式场景定位 TTFT） |
| `error(t)` | 异常标记 | catch 块里打，span 变红、异常摘要进 tag |

给 ScopedSpan 版本补上三支笔（只列方法体，其余同 2.2 完整文件，直接替换 try 块）：

```java
        try (var scoped = tracer.startScopedSpan("time.format")) {
            scoped.tag("biz.module", "time");            // ★ tag：全程属性
            scoped.event("format.begin");                // ★ event：时间轴打点
            try {
                return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            } catch (RuntimeException e) {
                scoped.error(e);                         // ★ error：异常进 span，链路图上标红
                throw e;
            }
        }
```

（`ScopedSpan.tag/event/error` 均为接口真实方法，javap 实证。）

### 2.3.1 属性设计规范：什么信息配写进 span

三支笔到手，架构师的问题立刻变成"**往哪支笔里写什么**"——写错落位，轻则查不到，重则把后端索引和合规一起拖下水。总判据一句话：**tag 是给后端"按条件查"用的，event 是给人"沿时间轴看"用的**。

落位判据（写每个属性前过这张表）：

| 你要记的信息 | 判据问题 | 落位 |
|------|------|------|
| `biz.tenant=plant-a`、`model=deepseek-chat`、`outcome=ok` | 值可枚举、种类有限（低基数）？ | **tag**——后端组合查询（08 关"plant-b 最近 1 小时的错误链"）就靠 tag 过滤 |
| `userId`、`sessionId`、`orderId` 这类几乎每次不同的值 | 值空间近似无限（高基数）？ | **tag 慎用**——存储端按 tag 建索引，高基数 tag 与指标的高基数 label 是同一笔账（[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] 的基数熔断同一机理）；确需定位到用户，走 03 关 Baggage 或日志 |
| 首个 token 到达、缓存命中、重试触发 | "某一刻发生的事"？ | **event**——时间轴打点，不参与查询过滤 |
| 异常 | 失败？ | **error** + 异常类型再以 tag 形式留个可过滤的短值 |
| 请求原文、生成文本、证件号、密钥 | 大对象或敏感信息？ | **都不进**——见下方红线 |

**红线（合规级，不是风格偏好）**：tag/event 会**随 span 出域**——本进程 → 导出器 → 网关 → 第三方 APM/存储，一路畅行（08 关 Collector 的 redaction processor 是最后一道闸，不是第一道）。所以用户原始 Prompt、生成文本、PII、凭证**一律不进 span 属性**；需要"这条链涉敏"这个事实，用布尔语义的短 tag（`biz.sensitive=true`）标记 + 详情落档案（04 关）；进正文前的脱敏 Advisor 见 [教程 15-架构师进阶/17-Agent治理与合规框架 §4.4]。

命名与体量约定（团队先统一，代码才不吵架）：

- 键用点分命名空间：自定义业务属性统一 `biz.*` 前缀（2.3 的 `biz.module` 即此风格）；框架自动埋点产出的属性族（`gen_ai.*` 等）命名权归框架，别抢（13 夹各关）。
- 值截短：span 属性不是垃圾桶，超长内容写"摘要 + 档案指针"（如 `biz.doc=doc#4711(2.3MB)`），原文在档案。
- 每个工程维护**属性登记表**（键名 / 基数 / 落位 / 负责人），落成代码就是集中常量类——可直接抄的形态：

```java
// demo/demo01/tools/TraceTags.java（属性登记的代码形态：键集中定义，禁止裸字符串散落各处）
package demo.demo01.tools;

public final class TraceTags {

    private TraceTags() {
    }

    /** 租户。基数=租户数（有限可枚举）→ 可做 tag，后端按它 group by。 */
    public static final String TENANT = "biz.tenant";

    /** 业务模块。基数=模块数（有限）→ tag。 */
    public static final String MODULE = "biz.module";

    /** 是否涉敏。值只有 "true"/"false" → tag；敏感内容本身禁止出现（上方红线）。 */
    public static final String SENSITIVE = "biz.sensitive";
}
```

（对照反例：裸字符串写 `scoped.tag("tenant", ...)`，十个类十种拼法，后端按 `biz.tenant` 过滤时一条都查不中——集中常量不是洁癖，是查询可用性的地基。）

自查三问（每条属性默念一遍）：① 排查时会拿它**过滤**吗？会 → tag；② 它是"某刻发生的"吗？是 → event；③ 它出现在第三方 APM 上有没有合规风险？有 → 撤，改布尔标记 + 档案。

## 2.4 翻车现场：忘关 scope

把 2.2 的 try-with-resources 故意写成手动版且**不 close**：

```java
ScopedSpan scoped = tracer.startScopedSpan("time.format");
// ... 业务逻辑后忘记处理，方法返回
```

后果：该线程（WebFlux 下是该 EventLoop）之后处理的**别的请求**，日志里 spanId 仍是 `time.format`，甚至 traceId 是**上一次请求**的——日志串号，排障时两条链路证据互相污染。这就是"scope 必须配对关闭"的铁律来源，也解释了为什么本文一律 try-with-resources。

## 2.5 跨线程带 span：nextSpan 的真正用途

自建线程池/`Mono.fromFuture` 场景，span 不会自动跟过去。范式：**在提交前捕获当前 span，在任务内 withSpan 包住执行**：

```java
// 概念片段（嵌入任何需要异步执行的方法；完整可编译示例见 05 关跨服务传播）
Span parent = tracer.currentSpan();                 // 提交线程：抓当前 span（可能为 null）
executorService.submit(() -> {
    Span child = tracer.nextSpan(parent);           // ★ nextSpan(Span)：以 parent 为父造子 span
    child.name("async.task").start();               // 起名并 start
    try (var scope = tracer.withSpan(child)) {      // 子线程内让 child 在场
        log.info("异步任务日志带新 spanId");         // MDC = child 的 id
    } finally {
        child.end();                                // ★ 裸 Span 必须手动 end（与 ScopedSpan 不同）
    }
});
```

两个易错点：① `withSpan` 与 `end` **是两件事**——scope 管日志，end 管记录闭合，缺一个就漏一半；② WebFlux 主链路里**优先用** `Hooks.enableAutomaticContextPropagation()` + Reactor Context（[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]），手抓 span 只用于"逃出 Reactor 世界"的边界（如legacy 线程池）。

### 2.5.1 更深的两个异步边界：Reactor 链内断号与消息队列跨进程

2.5 的手抓范式管"自建线程池"。还有两个边界更隐蔽，各给一组判据。

**边界一：Reactor 链内切线程后日志"断号"**。症状：同一条 `Mono` 链，过了某个切线程的算子（如 `.subscribeOn(Schedulers.boundedElastic())`），日志方括号从 `[demo01,a1b2...,98ab...]` 变成 `[demo01,,,]`——根因：**手抓 span 的 scope 是 ThreadLocal 语义**，Reactor 链换线程执行时没人帮你搬 ThreadLocal（[教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §1] 的铁律：响应式世界的上下文走 Reactor Context，不走 ThreadLocal）。修复路径三层（全部 javap 实证）：

1. **开总闸**：`Hooks.enableAutomaticContextPropagation()`（规格与"为什么放 main 第一行"见 06 关；注意它**必须自己调**——本机 spring-boot-micrometer-tracing / spring-boot-micrometer-observation / spring-boot-reactor 三个 4.1.0 jar 反汇编全文检索均无此调用，Boot 不会替你开）；
2. **桥是谁**：micrometer-tracing 1.7.0 的 `io.micrometer.tracing.contextpropagation.ObservationAwareSpanThreadLocalAccessor implements io.micrometer.context.ThreadLocalAccessor<Span>`（javap 实证）——它把"当前 span"注册进 context-propagation 库，Reactor Context 与 ThreadLocal 之间的自动搬运就是它扛的；
3. **手动落地点**：真要在"跳回旧世界"的边界恢复现场时，用 context-propagation 1.2.1 的 `ContextSnapshot`（javap 实证）：`ContextSnapshot.captureFrom(contextView)` 从 Reactor Context 抓快照 → `snapshot.setThreadLocals()` 落成 ThreadLocal scope。

判据一句话：**Reactor 链内绝不手抓 span（总闸 + Reactor Context 管到底）；手抓只许发生在"逃出 Reactor 世界"的方法边界上**（即 2.5 的 legacy 线程池）。

**边界二：消息队列跨进程——span 树在 broker 处必然断成两截**。HTTP 跨进程 05 关已通（traceparent 坐 header 过河）；MQ 有两个本质差异：① 消息从发送到被消费可能隔秒级甚至小时级，**生产者的那次请求早已结束**；② 消费者不是"收到请求即处理"，而是监听线程从 broker 拉——新线程新进程，上下文天然为空。恢复形态固定两段：**生产端 inject 进消息 header，消费端 extract 接回**：

```mermaid
sequenceDiagram
    participant P as 生产者服务A
    participant K as Kafka（carrier=消息header）
    participant C as 消费者服务B
    note over P: span=order.send（kind=PRODUCER）
    P->>K: Propagator.inject(当前上下文, 消息header, setter)<br/>traceparent 写进 header 随消息落盘
    P->>P: producer span end（发送完成即闭合）
    K-->>C: 消费线程拉到消息（上下文为空，树在此"断裂"）
    C->>C: Propagator.extract(header, getter)<br/>→ Span.Builder 已带 setParent（父=order.send）
    C->>C: consumer span（kind=CONSUMER）start→处理→end
    note over P,C: 两服务的 span 重新拼成一棵树<br/>（同一 traceId；瀑布图中间的空档=消息在 broker 的停留）
```

API 三件全在 1.7.0 jar javap 实证：`Propagator.inject(TraceContext, C, Propagator.Setter<C>)`（把当前上下文写进 carrier——MQ 场景 carrier 就是消息 header 容器）、`Propagator.extract(C, Propagator.Getter<C>)` 返回 `Span.Builder`（父上下文已接好，`start()` 后即消费子 span）、`Span.Kind` 枚举（SERVER/CLIENT/PRODUCER/CONSUMER）经 `Span.Builder.kind(...)` 给两端 span 标角色——瀑布图才能画出"发送 →（broker 停留）→ 消费"的空档。Kafka 侧的 Setter/Getter 是对消息 header 读写的一对 lambda（概念片段——本工程 pom 未引 Kafka 客户端，落地时需在 pom.xml 添加依赖；骨架与 05 关 §5.3.1 同型，header 机制见 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念]）。

判据收口：**跨进程必断、断了不可怕、header 必须带走上下文**——traceparent 报文格式 05 关 §5.1 已拆过，MQ 只是换了 carrier 容器。

## 2.6 该不该手动开 span：决策指南

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    Q{"想观测的代码段"} --> A{"已有自动观测点覆盖？<br/>HTTP/ChatClient/ChatModel/Tool"}
    A -->|"是"| R["不要手动开<br/>用 Convention 加 tag（教程 13-Observation可观测/04-自定义Convention与Filter）"]
    A -->|"否"| B{"在请求主链路上？"}
    B -->|"是"| C["startScopedSpan<br/>try-with-resources"]
    B -->|"否（异步/消息/批处理）"| D["nextSpan + withSpan + 手动 end<br/>（2.5 范式）"]
```

适用场景：消息消费者入口（Kafka 监听器内没有 HTTP 自动 span，[教程 07-Kafka事件骨干/00-Kafka全景与核心概念] 场景）、老代码线程池迁移期、任何"业务子段"计时。

不适用场景：给已有的自动观测点包一层"外壳 span"（如包住整个 ChatClient 调用）——树会多一层无信息节点，正确做法是让自动 span 之间自然成树；需要"把属性传给下游所有 span"时用 03 关 Baggage，不要层层手动 tag。

### 2.6.1 粒度判据：什么才配是一个 span

2.6 的决策树答"该不该开"，本节答"**开多细**"——span 不是越多越好。一个 span 是一段**有独立归因价值的时间**，判据三条（占得越多越值得开）：

1. **跨边界**：跨进程/网络（HTTP、LLM API、DB、MQ）或跨"你的代码与框架代码"的边界——跨界段的时长大头在别人手里，你需要单独看它。自动埋点已覆盖的（HTTP/ChatClient/ChatModel/Tool）不再重复开。
2. **独立失败模式**：这段失败时的排障路径与其他段不同（格式化失败改代码、下游超时查网络）——失败需要独立归因的单元才配独立 span。
3. **时长有独立被看的价值**：有 SLO 盯着它，或它常出现在慢链 top 里。

三条全不沾的代码段（纯 CPU 的字符串拼接、内存 Map 读写）→ **log 足矣，不开 span**。按此判据回看 2.2：`time.format` 是教学示例——手法真实、可编译、可见，但产线里亚毫秒的纯格式化不值得一个 span；练手与产线判据分开。

**span 洪水的量化账**：每个 span 有固定开销（id、时间戳、tag 序列化、网络传输，出口按 KB 量级/条），总量 = 请求数 × 平均 span 数 × 单条字节，正好喂进 09 关 §9.3 的存储公式。算一笔：100 QPS 的服务若每次请求埋 50 个 span，一天就是 4.32 亿条；只埋 5 个是 4320 万条——**粒度差 10 倍，账单差 10 倍，排障速度未必快 10%**。

过度埋点的症状反查表（出了这些症状再回头砍）：

| 症状 | 病因 | 处方 |
|------|------|------|
| 一条 trace 树超过 30 个 span，主干看不清 | 碎片 span 淹没跨边界段 | 砍到只剩跨边界层 + 独立失败模式段 |
| 大量 <1ms 的 span 挂在树上 | 给纯 CPU 子段开了 span | 换 log；只留判据 1-3 全中的段 |
| 后端账单涨了，排障没变快 | 属性噪音 + span 冗余 | 按 2.3.1 登记表清属性，按本节判据砍 span |
| 慢链 top 全是同一类碎片 span | 埋点位置选错（没埋在真实瓶颈边界） | span 对齐真实边界（网络/进程/线程池） |

### 2.6.2 采样治理：开出来的 span，谁决定它进系统

还有一个常被漏掉的环节：2.6 答了"开不开"、2.6.1 答了"开多细"，**采样决定"开出来的 span 有没有资格进后端"**。头采样在请求入口就对整条 trace 拍板，之后所有子 span（含你手动开的）只是继承判决——`TraceContext.sampled()` 返回 `Boolean`（javap 实证）就是那道已定的判决。

头采样与尾采样的机理对比（07 关 §7.3 给过分级策略总表、08 关 §8.3 给过尾部细则，本表补"为什么这么选"的机理账）：

| 维度 | 头采样（服务侧） | 尾采样（Collector 侧） |
|------|------|------|
| 决策点与依据 | 入口建根 span 时按概率拍板，子 span 全盘继承 | 按 traceId 聚齐整条链后拍板（看错误/时长/属性） |
| 省了什么 | 应用侧零缓存零等待，导出量按比例直砍 | — |
| 丢了什么 | **错误链可能恰好没被采到**（概率不看结果） | — |
| 花了什么 | 错误链召回率下降（09 关"采样有效性"指标盯这个） | **决策窗口内缓存全量 span** 的内存与延迟——吞吐越大窗口越贵 |
| 典型落点 | `management.tracing.sampling.probability`（Float，默认 0.1，08 关配置表） | OTel Collector 的 tail_sampling processor（08 关） |

LLM 应用的采样判据（两条叠加）：① 稳态期按比例头采样压成本（16 夹 Langfuse 集成的 10-20% 口径）；② **负反馈/低分会话必须 100% 保留**（[教程 16-评估与可观测生态/00-Langfuse与Ragas集成] 的联动判据——评估集最值钱的是负样本，而头采样恰好会丢它们，所以要靠"反馈标记 + 尾采样强制保留"兜底）。

手动 span 的联动落点（本关 API 直接可用）：造**贵的遥测**（大 payload 摘要、细粒度 event）前先看判决——没被采样的链不花这份力气。概念片段（嵌在 2.3 的 try 块内，`docRef` 为已就绪的摘要指针变量）：

```java
        Boolean sampled = tracer.currentSpan() == null
                ? Boolean.FALSE
                : tracer.currentSpan().context().sampled();   // ★ javap 实证：TraceContext.sampled() → Boolean
        if (Boolean.TRUE.equals(sampled)) {
            scoped.event("llm-first-token");                  // 贵遥测只给会被导出的样本
            scoped.tag("biz.doc", docRef);                    // 摘要指针（doc#4711(2.3MB) 式），原文在档案
        }
        // sampled=false 时 span 照常 start/end（scope 与日志行为不变），只是省掉贵属性——
        // 采样只影响导出，不影响 traceId 生成与 MDC（07 关 §7.3 关键认知，下面可亲手验证）
```

**✅ 立即验证**（看见"采样只管导出、不管日志"）：把 `management.tracing.sampling.probability` 临时改成 `0.0`（键与 Float 默认值见 08 关配置表，对应 `TracingProperties$Sampling.setProbability(float)`，javap 实证；想彻底自定义可声明自己的 `brave.sampler.Sampler` Bean——`BraveAutoConfiguration.braveSampler()` 带 `@ConditionalOnMissingBean`，字节码实证其默认实现就是 `Sampler.create(配置的概率)`），重启后照常请求时间接口：

```text
INFO [demo01,d9c1e5f2a3b44701,77fe01ba99cc12de] ... : 进入业务子段 time.format   ← 采样关了，日志 traceId/spanId 照常
```

判据：日志方括号**照常三段**（MDC 不受采样影响）——但导出端（04 关起的 APM/后端）收不到 span。验证完把概率改回 `1.0`（学习态全采，00 关口径）。头采样的真实实现层 = `brave.sampler.Sampler` 家族（`create(float)` 概率采样、`ALWAYS_SAMPLE`/`NEVER_SAMPLE` 两极，brave 6.3.1 javap 实证）。

## 2.7 本关交付与下一关

| 交付 | 验证 |
|------|------|
| `time.format` 子 span 出现在族谱 | 日志 spanId 变化 + 01 关拼树法 |
| tag/event/error 三支笔 | 导出后看 span 详情（04 关起有导出） |
| 跨线程范式 | 2.5 概念片段 + 05 关完整落地 |

下一关 [教程 14-TraceId全链路追踪/03-Baggage：业务属性随链路传播]：**Baggage**——tenantId 这类业务属性如何挂在 traceId 上、随整条链路（含跨服务）自动流动、并进 MDC 与日志同行——这是多租户架构（07 关）的关键地基。

### 合上书自测

1. `startScopedSpan` 与 `nextSpan + withSpan` 各适合什么场景？两者的收尾动作分别是什么？
2. `ScopedSpan` 和 `Tracer.SpanInScope` 哪个实现了 `Closeable`？try-with-resources 只能套住哪一个？
3. 忘记收尾 scope 的后果是什么？为什么 WebFlux 下后果更重（想想 EventLoop 上跑着谁的请求）？
4. tag、event、error 三支笔各自的工业语义是什么？给"首 token 到达时刻"打点该用哪支？
5. `nextSpan(Span parent)` 的 `parent` 从哪来？为什么提交任务前要先抓 `currentSpan()`？
6. 判断一条信息进 tag 还是 event，总判据是什么？用户身份证号能进 tag 吗？不能的话用什么替代（提示：布尔标记 + 04 关的哪个设施）？
7. 粒度判据三条里，"纯 CPU 的字符串拼接"占了几条？100 QPS × 50 span/请求 × 86400 秒是多少条 span/天，比 5 span/请求多几倍？
8. 头采样为什么可能丢错误链？尾采样为"错误链必留"付出了什么成本？LLM 应用里哪类会话必须 100% 保留？
9. Kafka 消费者为什么和 05 关的 HTTP 服务 B 一样能接回同一棵树？两端各调 `Propagator` 的哪个方法、span kind 各标什么？


**实证基线**（javap，micrometer-tracing 1.7.0）：`ScopedSpan` 为独立接口（`io.micrometer.tracing.ScopedSpan`），方法 `tag(String,String)/event(String)/error(Throwable)/end()`；`SpanInScope implements Closeable`；`Tracer.nextSpan(Span)` 存在；`Span.name(String)` 返回 `Span` 可链式。

**本关增量实证基线**（javap / 字节码，本地仓库补拉 jar：micrometer-tracing 1.7.0 / micrometer-tracing-bridge-brave 1.7.0 / brave 6.3.1 / context-propagation 1.2.1 / spring-boot-micrometer-tracing{,-brave} 4.1.0）：`Span.Builder` 的 `setParent(TraceContext)/setNoParent()/name/tag/error/kind(Span$Kind)/start()`；`Span.Kind` 枚举（SERVER/CLIENT/PRODUCER/CONSUMER）；`TraceContext.sampled()` 返回 `Boolean`；`Propagator.inject(TraceContext,C,Propagator$Setter<C>)/extract(C,Propagator$Getter<C>)/fields()`；`brave.sampler.Sampler.create(float)/isSampled(long)` 与 `ALWAYS_SAMPLE/NEVER_SAMPLE`；`ObservationAwareSpanThreadLocalAccessor implements ThreadLocalAccessor<Span>`；`ContextSnapshot.captureFrom(Object)/setThreadLocals()`；`Hooks.enableAutomaticContextPropagation()`（reactor-core）；`BraveAutoConfiguration.braveSampler()` 带 `@ConditionalOnMissingBean`、默认实现 `Sampler.create(TracingProperties 概率)`（字节码实证）；spring-boot-micrometer-tracing / -observation / -reactor 三个 4.1.0 jar 全文检索均无 `enableAutomaticContextPropagation` 调用（实测，Boot 不代开）。
