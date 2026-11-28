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

## 2.7 企业级应用场景

> **本节做什么**：§2.1-§2.6 把 Tracer 编程模型讲透了——API 全景与三兄弟分工（§2.1）、最小手动 span（§2.2）、tag/event/error 三支笔与属性落位（§2.3）、忘关 scope 翻车（§2.4）、nextSpan 跨线程（§2.5）、该不该开与开多细的决策（§2.6）。这些是**机制**；本节把它们装进真实企业的业务现场：**决定手动开 span 之后，各行业开在哪、怎么开、开完拿什么验收**——风控子段三支笔、批任务分段计时、异步三态对照、消费入口补空白、洪水评审门、scope 泄漏回归门，六个 demo 全部照抄即可独立运行。与 §2.6 的分工：那边回答"该不该手动开 span、开多细"的选型判断题，本节回答"决定开之后，各行业现场怎么落"的行业现场题。
>
> **零 LLM 声明 + 随机值口径**：六个场景**零 LLM 依赖、零桩模型**——手动 span 长在业务/工具层，demo 里没有任何 ChatModel；全部逻辑是确定性内存代码，输出可复现。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（关联段 `[traceId-spanId]` 形态、span 名、tag 键值、event 名、JSON 键名、布尔判定、量化账数字）写原文。本批两次冷启动（端口 50674/50779）已对账：结构字段逐字一致、随机号各不相同。

### 2.7.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 支付平台·风控放行链路 | 单子被拒要答"拒在哪个子段、什么档位、凭什么" | 一行"已拒绝"日志既不能按档位过滤，也说不清拒在哪一步 | startScopedSpan + tag 档位/裁决 + error 标红（§2.2/§2.3，场景一） |
| 财务共享·夜间对账批 | 慢批要拆段归因：拉取、核对、报告谁拖慢了 | 整批一行日志，段耗时全靠掐表，里程碑无从谈起 | 分段 startScopedSpan + event 里程碑（§2.2/§2.3，场景二） |
| 电商·订单异步通知 | 自建线程池里的通知日志空号或新号，与下单主链路对不上 | ThreadLocal 不跨线程池，自动埋点止步于提交线程 | nextSpan(parent)+withSpan+end 范式（§2.5，场景三） |
| 零售/仓储·库存同步消费 | 消费回调没有 HTTP 自动 span，毒丸重试分不清段 | 非 HTTP 入口是自动埋点空白区，出事只能全量翻日志 | 回调内 startScopedSpan + error 笔（§2.6 适用场景，场景四） |
| 平台工程·埋点方案评审 | 研发方案"每请求埋 50 个 span"，上线前要拦 | 口头评审拍脑袋，洪水账没人真算 | 量化账接口化成评审门（§2.6.1，场景五） |
| 全行业·观测回归门 | 忘关 scope 的串号事故 code review 拦不住 | 泄漏是运行时行为，编译器与 review 都看不见 | 泄漏探针机器判定（§2.4，场景六） |
| 医疗·检验报告生成 | 报告慢，要归因"数据装配"还是"模板渲染" | 两段混在整体耗时里拆不开 | 业务子段 span（§2.6.1 判据 1-3） |
| 教育·作业批改流水 | 批改流水线三段，"出分慢"投诉要定位段 | 无分段计时，只能全流程猜 | 分段计时 + event（同场景二形态） |
| 物流·运单状态机 | 状态迁移时刻要在链路时间轴上可读 | 迁移点混在日志流里靠肉眼抠 | event 打点语义（§2.3 表第 2 行） |
| 游戏·结算批任务 | 结算慢查要按批次分段看 | 一个大 span 罩全批，内部全黑 | 分段 startScopedSpan（§2.2） |
| 出行·风控子段 SLO | 风控段要独立 SLO 盯时长 | 没有独立 span 就没有 SLO 主体 | 独立失败模式段开 span（§2.6.1 判据 2） |
| 政企·批任务操作审计 | 审计要"这一批动作同在一条链上" | 批任务无请求入口，各段无共同身份 | 批入口开根 span、段挂同一树（§2.2） |
| 内容平台·发布流水线 | 审核/转码/分发三段各自计时与标红 | 单段失败拖累整体定位速度 | 三判据筛段（§2.6.1） |
| 金融·异步补单 | 线程池补单与下单主链路对不上号 | 断号日志让排障两眼一抹黑 | nextSpan 范式（§2.5） |
| 全行业·span 属性合规 | 排查要按档位/裁决过滤，又怕高基数拖垮存储 | 单号进 tag 就是基数事故 | §2.3.1 落位判据：可枚举档位进 tag，单号留日志 |

### 2.7.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一两条 curl（再加一条异常分支共三条）、场景二/三各一条、场景四两条（成功/毒丸）、场景五两条（洪水/克制）、场景六两条（安全/翻车）——全部走 HTTP，一个 Boot 应用一次冷启全跑完。验证出口有两种：**JSON 响应体**（curl 直接对账）与**控制台日志行**（看关联段 spanId 分层），两边互为证据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test175`、启动类 `ApplicationTest175`、路由前缀 `/test175/**`、profile 名与配置文件名 `application-test175.yaml` 逐字一致；工程号本身可以换（本篇 = **test175**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 50674 (http)` 后执行 `export PORT=50674`，下文 curl 统一用 `http://localhost:$PORT/...`（50674 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：traceId 是运行时随机 32 位 hex、spanId 是 16 位 hex，本节预期输出里的所有 id 值都是**样本值**——你的实跑必然不同，判据是「形态逐字一致 + id 是 32/16 位 hex」，不是逐字节相等；并发场景的 worker 日志行先后顺序也会漂（判据看每行自己的关联段形态，不看行序）。本批两次冷启动（端口 50674/50779）已对账：结构字段逐字一致、随机号各不相同。

骨架目录树（六个场景共用这一个工程）：

```text
test175/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test175/
    │   ├── ApplicationTest175.java                    # 启动类:挂 profile test175 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   ├── TraceTags.java                         # 场景一:span 属性登记的代码形态(2.3.1 登记表的代码化)
    │   │   └── DemoPoolsConfig.java                   # 场景三/四:两个演示用自建线程池(线程名进日志列)
    │   ├── controller/
    │   │   ├── RiskDecideController.java              # 场景一:风控裁决入口(三条确定性分支)
    │   │   ├── ReconcileBatchController.java          # 场景二:对账批入口
    │   │   ├── AsyncDispatchController.java           # 场景三:异步通知入口(boundedElastic 上等任务)
    │   │   ├── MqDeliverController.java               # 场景四:模拟 broker 投递入口
    │   │   ├── SpanBudgetAuditController.java         # 场景五:span 洪水评审门
    │   │   └── ScopeLeakProbeController.java          # 场景六:泄漏探针双端点
    │   └── service/
    │       ├── RiskDecisionService.java               # 场景一:风控子段——startScopedSpan + 三支笔
    │       ├── ReconcileBatchService.java             # 场景二:分段计时 + event 里程碑
    │       ├── NotifyDispatchService.java             # 场景三:nextSpan 三态对照
    │       ├── InventoryConsumer.java                 # 场景四:消费者回调形态
    │       └── ScopeLeakProbeService.java             # 场景六:泄漏回归门
    └── resources/
        └── application-test175.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test175</artifactId>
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
    </properties>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC);server span 由 WebFlux 观测自动装配挂上 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:自动装配 ObservationRegistry 与 tracing 家族(2.1 全景里那支 Tracer Bean 从这条链来) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥:提供 Tracer/Span/ScopedSpan 接口的 Brave 实现(2.1 API 全景的真身) -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出的 tracing 自动装配模块(BraveAutoConfiguration):Tracer Bean 由它补齐 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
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

profile 配置全文（本工程 pom 极简——没有数据库/Redis/模型供应商在 classpath 上；exclude 清单是给"把本 demo 拷进全家桶 pom"的读者的，不在 classpath 上的类 Boot 静默忽略、不报错）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    # 应用名独立占一个方括号出现在每行日志里(Boot 4.1 默认 console 形态)
    name: test175
  autoconfigure:
    exclude:
      # 本 demo 的 pom 极简,下面这些类不在 classpath 上,Boot 对 exclude 静默忽略、不报错;
      # 这份清单是给"把本 demo 拷进全家桶 pom"的读者的——拷过去后无关自动配置照样被关掉,
      # 而上下文里真正要的 tracing 自动装配(BraveAutoConfiguration 等)一个都不在清单里
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration

management:
  tracing:
    sampling:
      # 学习期全采:采样只决定 span 有没有资格进后端(2.6.2),不影响 traceId 生成与日志关联段
      probability: 1.0
```

启动类全文：

```java
// test/test175/ApplicationTest175.java —— 启动类:挂 profile test175,与 application-test175.yaml 逐字自洽
package test.test175;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test175 全部子包:config/controller/service 全被收进来
public class ApplicationTest175 {

    public static void main(String[] args) {
        // WebFlux 必配(00 关 §0.5 的隐藏前提):不开它,server span 不会随 Reactor Context 传到业务方法,
        // 业务日志关联段为空、tracer.currentSpan() 返回 null——本篇六场景全都依赖"请求线程上有 span"
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest175.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test175");
        app.run(args);
    }
}
```

构建与启动（后续场景都从这条命令出发）：

```bash
cd test175
mvn clean package -DskipTests
java -jar target/test175-1.0-SNAPSHOT.jar 2>&1 | tee test175-run.log
```

预期输出（启动一行，时间戳/pid/端口以实测为准）：

```text
2026-11-28T10:21:02.526+08:00  INFO 26032 --- [test175] [           main] [                                                 ] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 50674 (http)
```

启动线程上没有活跃 span，行尾关联段渲染成定宽空白——这就是"插槽在、号不在"的形态，后文场景里它会被填上。

再给两个场景共用的装配类：span 属性登记表（§2.3.1 的代码形态）与两个演示线程池：

```java
// test/test175/config/TraceTags.java —— span 属性登记的代码形态(2.3.1):键集中定义,禁止裸字符串散落各处
// 每个键一行登记:键名 / 值域(基数) / 落位判据——照 2.3.1 的自查三问逐条过的结果
package test.test175.config;

public final class TraceTags {

    private TraceTags() {
    }

    /** 业务模块。值域=模块数(有限可枚举)→ 可做 tag,后端按它 group by(2.3.1 落位判据第 1 行)。 */
    public static final String BIZ_MODULE = "biz.module";

    /** 风险档位。值域={HIGH, LOW}(低基数)→ tag,后端按档位过滤"高风险单子的全链路"。 */
    public static final String RISK_LEVEL = "biz.risk.level";

    /** 业务裁决。值域={PASS, DENY, CONSUMED, RETRY_SCHEDULED}(低基数)→ tag,通过率/拒绝率统计的分组键。 */
    public static final String OUTCOME = "biz.outcome";

    /** 消息主题。值域=topic 数(有限)→ tag;消息体内容禁止进 tag(2.3.1 红线)。 */
    public static final String TOPIC = "biz.topic";

    /** 批任务阶段。值域={fetch, check, report}(低基数)→ tag,慢批按段归因的过滤键。 */
    public static final String BATCH_STAGE = "biz.batch.stage";
}
```

```java
// test/test175/config/DemoPoolsConfig.java —— 两个演示用自建线程池:线程名进日志第二列,现场谁在干活一眼可读
package test.test175.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DemoPoolsConfig {

    /** 场景三用:自建通知线程池——2.5 的现场就是"span 不会自动跟过自建线程池" */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService notifyPool() {
        return Executors.newFixedThreadPool(4, named("notify-worker"));
    }

    /** 场景四用:消息消费线程池——模拟"broker 拉取线程":plain 线程,天然没有 HTTP 上下文 */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService mqWorkerPool() {
        return Executors.newFixedThreadPool(2, named("mq-worker"));
    }

    /** 线程命名工厂:自增序号防同名;daemon 不挡 JVM 退出 */
    private ThreadFactory named(String prefix) {
        AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
```

**场景一：支付平台·风控放行链路——业务子段 span，三支笔各写各的**

**业务现场**：风控裁决是订单放行链路里的一段独立子段——单子被拒，风控运营要回答三个问题：拒在哪个子段、什么风险档位、凭什么拒绝。**痛点**：一行"已拒绝"的日志既不能按档位过滤（后端查"今天所有 HIGH 被拒的单"无从下手），也说不清拒绝发生在哪一步；把订单号写进 span 属性又是基数事故（§2.3.1）。**落点**：§2.2 的 `startScopedSpan` + §2.3 的三支笔——span 名 `risk.decide`；tag 带可枚举档位与裁决；event 打评估起止；真异常走 error 笔标红。**设计要点**：档位/裁决低基数（HIGH/LOW、PASS/DENY）进 tag，订单号高基数只留日志与响应体——正好演示 §2.3.1 的落位判据；收尾用 try/finally + `end()`（§2.2 实证警示的可编译形态）。

先看子段服务的全文（三支笔全在这一段里）：

```java
// test/test175/service/RiskDecisionService.java —— 场景一:风控裁决子段——startScopedSpan + 三支笔
// 业务子段独立开 span 的判据(2.6.1):跨边界段之下、有独立失败模式(规则引擎挂了≠订单服务挂了)、
// 时长有独立被看的价值(风控 SLO 单独盯)——三条全中,才配这个 span
package test.test175.service;

import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import test.test175.config.TraceTags;

@Service
public class RiskDecisionService {

    private static final Logger log = LoggerFactory.getLogger(RiskDecisionService.class);

    /** 阈值是演示口径:单笔 ≥ 5000 判 HIGH 并拒绝,其余放行——确定性,重启即复现 */
    private static final long HIGH_RISK_AMOUNT = 5000;

    private final Tracer tracer;

    public RiskDecisionService(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 风控裁决:同步代码块计时(2.1 三兄弟分工表第 1 行:startScopedSpan 开 span+进 scope 一步到位,最常用) */
    public RiskDecision decide(String orderNo, long amount) {
        // try/finally + end() 是 ScopedSpan 的唯一可编译收尾(2.2 实证警示:接口未实现 AutoCloseable)
        ScopedSpan scoped = tracer.startScopedSpan("risk.decide");
        try {
            scoped.tag(TraceTags.BIZ_MODULE, "risk");          // tag:全程属性,后端按模块过滤
            scoped.event("risk.evaluate.begin");               // event:时间轴打点"开始评估"
            if (orderNo.startsWith("ERR-")) {
                // 真异常走 error 笔(2.3):span 标红、异常摘要随 span 出域——单号故意以 ERR- 开头触发
                throw new IllegalStateException("风控规则引擎加载失败");
            }
            String level = amount >= HIGH_RISK_AMOUNT ? "HIGH" : "LOW";
            String outcome = amount >= HIGH_RISK_AMOUNT ? "DENY" : "PASS";
            // tag 带可枚举档位(2.3.1 落位判据):查"今天所有 HIGH 被拒的单"靠它过滤;
            // 订单号高基数,不进 tag——它留在日志行与响应体里,链路上不占索引
            scoped.tag(TraceTags.RISK_LEVEL, level);
            scoped.tag(TraceTags.OUTCOME, outcome);
            scoped.event("risk.decide.done");                  // event:裁决完成里程碑
            log.info("风控裁决完成：单号 = {}，档位 = {}，裁决 = {}", orderNo, level, outcome);
            return new RiskDecision(orderNo, level, outcome, scoped.context().traceId());
        } catch (RuntimeException e) {
            scoped.error(e);                                   // error:catch 块里打,链路图上这一段变红
            throw e;
        } finally {
            scoped.end();                                      // 收尾责任在本方:span+scope 一起收(2.1 规格表)
        }
    }

    /** 裁决结果契约:traceId 回传给调用方,出事时凭号进链路图定位到 risk.decide 这一段 */
    public record RiskDecision(String orderNo, String riskLevel, String outcome, String traceId) {
    }
}
```

入口控制器（三条分支全由入参决定，异常分支转 503 并给出可读错误体）：

```java
// test/test175/controller/RiskDecideController.java —— 场景一:风控裁决入口(三条确定性分支全由入参决定)
package test.test175.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test175.service.RiskDecisionService;
import test.test175.service.RiskDecisionService.RiskDecision;

@RestController
@RequestMapping("/test175")
public class RiskDecideController {

    private static final Logger log = LoggerFactory.getLogger(RiskDecideController.class);

    private final RiskDecisionService service;
    private final Tracer tracer;

    public RiskDecideController(RiskDecisionService service, Tracer tracer) {
        this.service = service;
        this.tracer = tracer;
    }

    /**
     * 分支判据:amount≥5000 → HIGH/DENY;amount<5000 → LOW/PASS;
     * 单号 ERR- 开头 → 引擎异常:span 已在 service 里 error() 标红,业务侧转 503
     */
    @GetMapping("/risk/decide")
    public ResponseEntity<Map<String, Object>> decide(@RequestParam String orderNo, @RequestParam long amount) {
        try {
            RiskDecision d = service.decide(orderNo, amount);
            // LinkedHashMap 保序:JSON 键序即写入序,跨冷启动不漂移
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("orderNo", d.orderNo());
            body.put("riskLevel", d.riskLevel());
            body.put("outcome", d.outcome());
            body.put("traceId", d.traceId());
            return ResponseEntity.ok(body);
        } catch (RuntimeException e) {
            // 引擎异常兜底:503 + 可读错误体;traceId 从当前 span 读(子段已 end,scope 回到 server span,同一条链)
            log.error("风控引擎异常已兜底：单号 = {}", orderNo, e);
            Span span = tracer.currentSpan();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("orderNo", orderNo);
            body.put("outcome", "ENGINE_ERROR");
            body.put("errorClass", e.getClass().getSimpleName());
            body.put("traceId", span != null ? span.context().traceId() : null);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
    }
}
```

三条分支各打一枪（应用已在跑，另开一个终端）：

```bash
export PORT=50674
curl -s "http://localhost:$PORT/test175/risk/decide?orderNo=ORD-20261128-001&amount=9900"
curl -s "http://localhost:$PORT/test175/risk/decide?orderNo=ORD-20261128-002&amount=990"
curl -s -w "\nHTTP_STATUS=%{http_code}" "http://localhost:$PORT/test175/risk/decide?orderNo=ERR-20261128-003&amount=990"
```

预期输出（三行 JSON 原文；traceId 是样本值，以实测为准；第三条 HTTP 状态码 503 结构性确定）：

```
{"orderNo":"ORD-20261128-001","riskLevel":"HIGH","outcome":"DENY","traceId":"6b0a3a9d3756f4a7d7379c0ee975cf4e"}
{"orderNo":"ORD-20261128-002","riskLevel":"LOW","outcome":"PASS","traceId":"6b0a3a9d4f271624e3bff3bc08057618"}
{"orderNo":"ERR-20261128-003","outcome":"ENGINE_ERROR","errorClass":"IllegalStateException","traceId":"6b0a3a9d6886d1863abcec322160ed62"}
HTTP_STATUS=503
```

同一时刻应用控制台打出的三行（关联段才是主角，时间戳/pid 以实测为准）：

```text
2026-11-28T10:21:17.746+08:00  INFO 26032 --- [test175] [ctor-http-nio-2] [6b0a3a9d3756f4a7d7379c0ee975cf4e-e6990d7ce1e3f65f] t.test175.service.RiskDecisionService    : 风控裁决完成：单号 = ORD-20261128-001，档位 = HIGH，裁决 = DENY
2026-11-28T10:21:17.770+08:00  INFO 26032 --- [test175] [ctor-http-nio-3] [6b0a3a9d4f271624e3bff3bc08057618-fec55487e57a8c9d] t.test175.service.RiskDecisionService    : 风控裁决完成：单号 = ORD-20261128-002，档位 = LOW，裁决 = PASS
2026-11-28T10:21:17.779+08:00 ERROR 26032 --- [test175] [ctor-http-nio-4] [6b0a3a9d6886d1863abcec322160ed62-3abcec322160ed62] t.t.controller.RiskDecideController      : 风控引擎异常已兜底：单号 = ERR-20261128-003
（其后跟随 IllegalStateException 的完整堆栈——链路证据在方括号关联段里，不在堆栈里）
```

**怎么读**：① 每行的 spanId 都不同（`e6990d7c…`/`fec55487…`/`3abcec32…`）——这是 `risk.decide` 子段自己的 spanId，不是 server span 的；② 关联段里的 traceId 与响应体里的逐字相同——凭响应体里的号就能 grep 回这条日志；③ 第三条 ERROR 行也带号——异常分支的 traceId 没有因为 503 而丢，span 已被 error() 标红，导出后链路图上 `risk.decide` 这段是红的；④ 档位/裁决在 tag 里（导出后才见），订单号只在日志与 JSON 里——§2.3.1 落位判据的实跑印证。

失败排查：三条 curl 全部 404 → 路由前缀或包扫描没生效，看启动类是否在 `test.test175` 包根；日志关联段全是定宽空白 → 启动类的 `Hooks.enableAutomaticContextPropagation()` 没配。

**场景二：财务共享·夜间对账批——分段计时，event 打里程碑**

**业务现场**：夜间对账批（拉取流水 → 逐笔核对 → 出差异报告）出慢了，值班要回答"哪一段拖慢了"。**痛点**：整批一行日志，段耗时全靠掐表；里程碑（拉了多少笔、差异几笔）混在日志流里，导出后时间轴上什么都点不出来。**落点**：§2.2 的分段 `startScopedSpan`（每段独立失败模式：拉取挂了查上游、核对挂了查规则、报告挂了查存储）+ §2.3 的 event 里程碑。**设计要点**：段内单笔循环不开 span（纯 CPU，log 足矣——§2.6.1 三判据全不沾）；阶段名做低基数 tag 供后端按段过滤。

批任务服务全文（三段三个 span，段段收尾）：

```java
// test/test175/service/ReconcileBatchService.java —— 场景二:夜间对账批——分段计时 + event 里程碑
// 分段依据(2.6.1 三判据):每段独立失败模式(拉取挂了查上游、核对挂了查规则、报告挂了查存储),
// 段时长单独被看(慢批归因)——配三个 span;段内的单笔循环不开 span(纯 CPU,log 足矣)
package test.test175.service;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import test.test175.config.TraceTags;

@Service
public class ReconcileBatchService {

    private static final Logger log = LoggerFactory.getLogger(ReconcileBatchService.class);

    private final Tracer tracer;

    public ReconcileBatchService(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 一次对账批:三段各自 startScopedSpan——控制台看三段 spanId 分层,导出后看三段时长条与里程碑 */
    public Map<String, Object> runBatch(String batchNo) {
        // 段一:拉取——event 打里程碑,导出后时间轴上"拉取完成"是可点的一个点(2.3 表第 2 行)
        ScopedSpan fetch = tracer.startScopedSpan("reconcile.fetch");
        int fetched;
        try {
            fetched = 5;                                        // 演示数据:固定拉到 5 笔流水
            fetch.tag(TraceTags.BATCH_STAGE, "fetch");
            fetch.event("reconcile.fetch.done");
            log.info("对账段[拉取]：拉到 {} 笔流水", fetched);
        } finally {
            fetch.end();
        }
        // 段二:逐笔核对——批任务的关键段,慢批排查先看它(耗时占比通常最大)
        ScopedSpan check = tracer.startScopedSpan("reconcile.check");
        int mismatched;
        try {
            check.tag(TraceTags.BATCH_STAGE, "check");
            check.event("reconcile.check.done");
            mismatched = 1;                                     // 演示数据:固定 1 笔差异
            log.info("对账段[核对]：{} 笔核对完成，差异 {} 笔", fetched, mismatched);
        } finally {
            check.end();
        }
        // 段三:出差异报告——独立失败模式(报告写坏存储,与核对无关)
        ScopedSpan report = tracer.startScopedSpan("reconcile.report");
        try {
            report.tag(TraceTags.BATCH_STAGE, "report");
            report.event("reconcile.report.done");
            log.info("对账段[报告]：差异报告已生成");
        } finally {
            report.end();
        }
        // traceId 从当前 span 读:此刻三段都已 end,scope 回到 server span,同一条链
        Span current = tracer.currentSpan();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batchNo", batchNo);
        body.put("stages", "fetch→check→report");
        body.put("fetched", fetched);
        body.put("mismatched", mismatched);
        body.put("traceId", current != null ? current.context().traceId() : null);
        return body;
    }
}
```

```java
// test/test175/controller/ReconcileBatchController.java —— 场景二:对账批入口(批任务本体是纯内存逻辑,EventLoop 直接跑)
package test.test175.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test175.service.ReconcileBatchService;

@RestController
@RequestMapping("/test175")
public class ReconcileBatchController {

    private final ReconcileBatchService service;

    public ReconcileBatchController(ReconcileBatchService service) {
        this.service = service;
    }

    /** demo 把批任务挂在一个 HTTP 出口上触发——真实系统里入口是定时器/MQ,同样的手动 span 手法原样适用 */
    @GetMapping("/batch/reconcile")
    public Map<String, Object> runBatch(@RequestParam String batchNo) {
        return service.runBatch(batchNo);
    }
}
```

跑一次批：

```bash
curl -s "http://localhost:$PORT/test175/batch/reconcile?batchNo=BATCH-20261128-01"
```

预期输出（单行 JSON 原文；traceId 样本值以实测为准）：

```
{"batchNo":"BATCH-20261128-01","stages":"fetch→check→report","fetched":5,"mismatched":1,"traceId":"6b0a3aa1e89e3ccdd1746c6e42fef7f2"}
```

控制台三行（同一条链、三个不同的 spanId——分段计时的可见证据）：

```text
2026-11-28T10:21:21.174+08:00  INFO 26032 --- [test175] [ctor-http-nio-5] [6b0a3aa1e89e3ccdd1746c6e42fef7f2-730b39ad42cf4e99] t.test175.service.ReconcileBatchService  : 对账段[拉取]：拉到 5 笔流水
2026-11-28T10:21:21.174+08:00  INFO 26032 --- [test175] [ctor-http-nio-5] [6b0a3aa1e89e3ccdd1746c6e42fef7f2-485726c286b47553] t.test175.service.ReconcileBatchService  : 对账段[核对]：5 笔核对完成，差异 1 笔
2026-11-28T10:21:21.174+08:00  INFO 26032 --- [test175] [ctor-http-nio-5] [6b0a3aa1e89e3ccdd1746c6e42fef7f2-711a071f96f2078b] t.test175.service.ReconcileBatchService  : 对账段[报告]：差异报告已生成
```

**怎么读**：① 三行**同 traceId、三 spanId**——`reconcile.fetch`/`reconcile.check`/`reconcile.report` 各自的段，树上是 server span 下并排三段；② 三个 `reconcile.*.done` event 与三段时长只在导出后可见（tag/event 不进控制台，04 关起有导出）——控制台此刻能亲眼看的是 spanId 分层，它证明"段真的切开了"；③ 真实批任务里三段耗时差异大（核对占大头），慢批归因就看三段时长条的占比。

**场景三：电商·订单异步通知——nextSpan 跨线程的三态对照**

**业务现场**：下单接口提交异步通知（短信/Push）到自建线程池；排障时发现通知任务的日志要么空号要么陌生号，与下单请求对不上——§2.5 的现场原样出现。**痛点**：ThreadLocal 不跨线程池，自动埋点止步于提交线程；出了客诉，"这条通知是哪笔单触发的"答不出来。**落点**：§2.5 范式——提交前抓 `currentSpan()`、任务内 `nextSpan(parent)` + `withSpan` + 手动 `end()`；两个易错点各给一个反例任务。**设计要点**：三个对照任务同池提交、一次响应给全三态判定（同树/新根/空白）——正例反例同屏，范式为什么必要不用背，看一遍就懂。

先看这次对照的完整结构（三种去向，一条链 vs 断号 vs 空白）：

```mermaid
sequenceDiagram
    participant FE as 下单请求（curl）
    participant BE as boundedElastic（等任务跑完）
    participant NP as notify-pool（自建线程池）
    FE->>BE: GET /test175/async/dispatch
    Note over BE: 提交前抓 parent = currentSpan()（server span）
    BE->>NP: 任务一 submit（带着 parent）
    Note over NP: child = nextSpan(parent) → withSpan<br/>日志同号新段 → end
    BE->>NP: 任务二 submit（不带 parent）
    Note over NP: nextSpan() 无父 → 新根<br/>日志带陌生号（断号现场）
    BE->>NP: 任务三 submit（什么都不带）
    Note over NP: 无 span → 关联段空白
    NP-->>BE: 三个 Future 各自带回本任务 traceId
    BE-->>FE: JSON 三态判定（smsSameTree / orphanIsNewRoot / blank=null）
```

这张图讲一件事：同一个线程池里并排跑三个任务，差别只在"提交时带没带父 span"——带 parent 的与主链路同号，不带的各奔东西。三态判定就是三个 Future 带回的 traceId 与主链路号的等值比较。

服务全文（范式 + 两个反例）：

```java
// test/test175/service/NotifyDispatchService.java —— 场景三:异步通知三态对照——同树/新根/空白
// 2.5 范式的完整现场:提交前抓 parent;任务内 nextSpan(parent)+withSpan+手动 end;
// 两个易错点各给一个反例(裸 nextSpan=断号新根;什么都不带=关联段空白)
package test.test175.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class NotifyDispatchService {

    private static final Logger log = LoggerFactory.getLogger(NotifyDispatchService.class);

    private final Tracer tracer;
    private final ExecutorService notifyPool;

    public NotifyDispatchService(Tracer tracer, ExecutorService notifyPool) {
        this.tracer = tracer;
        this.notifyPool = notifyPool;
    }

    /** 提交三个对照任务并等齐(调用方已在 boundedElastic 上,这里 get 阻塞合法):同一次响应给出三态判定 */
    public Map<String, Object> dispatch(String orderNo) throws Exception {
        // ★ 提交线程抓父 span(2.5 第一步):此刻在 server span 内,parent 非空
        Span parent = tracer.currentSpan();
        String requestTraceId = parent != null ? parent.context().traceId() : null;
        log.info("下单主链路：提交异步通知任务（提交前抓父 span）");
        // 任务一(范式):nextSpan(parent) 以 parent 为父——子段与主链路同一 traceId、新 spanId
        Future<String> smsFuture = notifyPool.submit(() -> {
            Span child = tracer.nextSpan(parent);
            child.name("notify.sms").start();                   // 裸 Span:起名、start 都自己调(2.1 规格表)
            try (var scope = tracer.withSpan(child)) {          // SpanInScope implements Closeable→try-with-resources(2.2)
                log.info("范式通知：短信已提交（同号不同段）");
                return child.context().traceId();
            } finally {
                child.end();                                    // ★ 裸 Span 必须手动 end——scope 管日志,end 管记录闭合
            }
        });
        // 任务二(反例):裸 nextSpan()——worker 线程上没有当前 span,造出来的是新根(断号现场)
        Future<String> orphanFuture = notifyPool.submit(() -> {
            Span orphan = tracer.nextSpan();
            orphan.name("notify.orphan").start();
            try (var scope = tracer.withSpan(orphan)) {
                log.info("裸任务：与下单链路无关的新根 span（断号现场）");
                return orphan.context().traceId();
            } finally {
                orphan.end();
            }
        });
        // 任务三(反例):什么都不带——自动埋点止步于提交线程,worker 线程日志关联段空白
        Future<String> blankFuture = notifyPool.submit(() -> {
            Span seen = tracer.currentSpan();
            log.info("裸奔任务：没带任何 span（关联段空白）");
            return seen != null ? seen.context().traceId() : "";
        });
        // 三个任务都是纯内存+日志,2 秒超时只是兜底——等齐才能在同一次响应里给出三态判定
        String smsTraceId = smsFuture.get(2, TimeUnit.SECONDS);
        String orphanTraceId = orphanFuture.get(2, TimeUnit.SECONDS);
        String blankTraceId = blankFuture.get(2, TimeUnit.SECONDS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderNo", orderNo);
        body.put("requestTraceId", requestTraceId);
        body.put("smsTraceId", smsTraceId);
        body.put("smsSameTree", smsTraceId.equals(requestTraceId));            // 结构性判定,恒 true
        body.put("orphanTraceId", orphanTraceId);
        body.put("orphanIsNewRoot", !orphanTraceId.equals(requestTraceId));    // 恒 true:新根 ≠ 主链路号
        body.put("blankTaskTraceId", blankTraceId.isEmpty() ? null : blankTraceId);
        return body;
    }
}
```

```java
// test/test175/controller/AsyncDispatchController.java —— 场景三:异步通知入口
// Future.get() 是阻塞调用——WebFlux 铁律禁止在 EventLoop 上 block,
// 用 fromCallable+subscribeOn 挪到 boundedElastic(阻塞专用线程池)上执行
package test.test175.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test175.service.NotifyDispatchService;

@RestController
@RequestMapping("/test175")
public class AsyncDispatchController {

    private final NotifyDispatchService service;

    public AsyncDispatchController(NotifyDispatchService service) {
        this.service = service;
    }

    /**
     * 本节新 API 一行规格(reactor-core 3.8.6 javap 实证):
     * Mono.fromCallable(Callable)——静态工厂,订阅时才执行 Callable 并把结果装进 Mono;
     * Mono.subscribeOn(Scheduler)——指定订阅与执行发生在哪个线程池;
     * Schedulers.boundedElastic()——Reactor 内置的阻塞专用线程池。
     */
    @GetMapping("/async/dispatch")
    public Mono<Map<String, Object>> dispatch(@RequestParam String orderNo) {
        return Mono.fromCallable(() -> service.dispatch(orderNo))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

跑一次：

```bash
curl -s "http://localhost:$PORT/test175/async/dispatch?orderNo=ORD-20261128-100"
```

预期输出（单行 JSON 原文；id 样本值以实测为准；三个布尔/空值判定结构性确定）：

```
{"orderNo":"ORD-20261128-100","requestTraceId":"6b0a3aa4400e61c19883b614c5c50cbc","smsTraceId":"6b0a3aa4400e61c19883b614c5c50cbc","smsSameTree":true,"orphanTraceId":"6b0a3aa471016f4d730d6bf7fc96614b","orphanIsNewRoot":true,"blankTaskTraceId":null}
```

控制台四行（主链路 + 三个 worker 任务；worker 行先后顺序并发下会漂，判据看每行自己的关联段）：

```text
2026-11-28T10:21:24.711+08:00  INFO 26032 --- [test175] [oundedElastic-1] [6b0a3aa4400e61c19883b614c5c50cbc-9883b614c5c50cbc] t.test175.service.NotifyDispatchService  : 下单主链路：提交异步通知任务（提交前抓父 span）
2026-11-28T10:21:24.711+08:00  INFO 26032 --- [test175] [notify-worker-1] [6b0a3aa4400e61c19883b614c5c50cbc-033145d88cd7e1db] t.test175.service.NotifyDispatchService  : 范式通知：短信已提交（同号不同段）
2026-11-28T10:21:24.711+08:00  INFO 26032 --- [test175] [notify-worker-2] [6b0a3aa471016f4d730d6bf7fc96614b-730d6bf7fc96614b] t.test175.service.NotifyDispatchService  : 裸任务：与下单链路无关的新根 span（断号现场）
2026-11-28T10:21:24.711+08:00  INFO 26032 --- [test175] [notify-worker-3] [                                                 ] t.test175.service.NotifyDispatchService  : 裸奔任务：没带任何 span（关联段空白）
```

**怎么读**：① 主链路与范式任务的 traceId **逐字相同**（`6b0a3aa4400e…`），spanId 不同（`9883b614…` vs `033145d8…`）——`notify.sms` 挂在主链路树上，这就是 §2.5 范式的成果；② 裸任务的 traceId 是**另一个号**——`nextSpan()` 在没有当前 span 的线程上只能造新根，这就是断号现场；③ 裸奔任务关联段整段空白——什么 span 都不带，自动埋点的空白区；④ 注意主链路日志打在 `boundedElastic-1` 线程上、关联段照常带号——`Hooks` 开着，span 随 Reactor Context 搬运线程（00 关前提），`Future.get()` 在这里是合法阻塞（EventLoop 铁律只禁 EventLoop 上的 block）。

失败排查：`requestTraceId` 是 null → 启动类 `Hooks.enableAutomaticContextPropagation()` 没配；三个任务全空白 → `notifyPool` 没被注入（Bean 名与方法参数名要一致：`notifyPool`）。

**场景四：零售/仓储·库存同步消费——非 HTTP 入口补上手动 span**

**业务现场**：库存同步靠消息驱动——消费回调没有 HTTP 入口，自动埋点在这里是空白区；毒丸消息反复重试，值班要分清"哪一次消费尝试、失败在哪段"。**痛点**：空白区出事只能全量翻日志；失败原因与重试安排没有结构化落点。**落点**：§2.6 适用场景第 1 名——消息消费者入口手动开 span；§2.3 的 error 笔标红毒丸。**设计要点**：回调第一件事 `startScopedSpan`；topic 名（可枚举）进 tag、消息体内容不进 span（§2.3.1 红线）；毒丸分支 `error(e)` 后**不外抛**——真实消费框架的常见形态是异常交回容器安排重试，demo 用结果 record 表达。跨进程把上下游拼回一棵树归 05 关的 `Propagator`，本 demo 只覆盖"消息已拉到本地线程"之后的处理段。

消费者回调全文（成功/毒丸两分支都收尾）：

```java
// test/test175/service/InventoryConsumer.java —— 场景四:消费者回调——非 HTTP 入口手动开 span
// 2.6 适用场景第 1 名:消息消费者入口没有 HTTP 自动 span;回调内第一件事 startScopedSpan。
// 跨进程 header 接回(整棵树拼起来)归 05 关——本 demo 模拟"消息已被拉到本地线程"之后的处理段
package test.test175.service;

import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import test.test175.config.TraceTags;

@Component
public class InventoryConsumer {

    private static final Logger log = LoggerFactory.getLogger(InventoryConsumer.class);

    private final Tracer tracer;

    public InventoryConsumer(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 消费回调形态:真实框架里这个方法由容器在拉取线程上调用——demo 由 controller 直调 */
    public ConsumeResult onMessage(String msgId, String sku, int delta) {
        // 回调第一件事:手动开 span(此线程上什么上下文都没有,不开就是观测空白)
        ScopedSpan scoped = tracer.startScopedSpan("inventory.consume");
        try {
            scoped.tag(TraceTags.TOPIC, "inventory-sync");      // topic 可枚举 → tag 合法(2.3.1)
            scoped.tag(TraceTags.BIZ_MODULE, "inventory");
            scoped.event("consume.begin");
            if (msgId.startsWith("POISON-")) {
                // 毒丸消息:快照校验失败——error 笔标红,异常摘要进 span(2.3 表第 3 行)
                throw new IllegalStateException("库存快照校验失败：sku = " + sku);
            }
            scoped.tag(TraceTags.OUTCOME, "CONSUMED");
            scoped.event("consume.done");
            log.info("消费成功：sku = {}，库存变化 = {}", sku, delta);
            return new ConsumeResult(msgId, "CONSUMED", null, scoped.context().traceId());
        } catch (RuntimeException e) {
            scoped.error(e);                                    // 毒丸标红:链路图上这段是红的
            scoped.tag(TraceTags.OUTCOME, "RETRY_SCHEDULED");   // 重试安排也是业务结果,用低基数 tag 表达
            // 真实消费框架的常见形态:异常交回容器安排重试,回调内不外抛——demo 用结果 record 表达
            log.warn("消费失败已标记重试：{}", e.getMessage());
            return new ConsumeResult(msgId, "RETRY_SCHEDULED", e.getClass().getSimpleName(), scoped.context().traceId());
        } finally {
            scoped.end();                                       // 成功失败都要收尾:泄漏即串号(2.4)
        }
    }

    /** 消费结果契约:errorClass 只带类名(短值)——异常堆栈与消息原文不进 span(2.3.1 红线) */
    public record ConsumeResult(String msgId, String outcome, String errorClass, String traceId) {
    }
}
```

```java
// test/test175/controller/MqDeliverController.java —— 场景四:模拟 broker 投递入口
// "拉到消息"这行日志打在消费线程上(此刻无任何 span,关联段空白)——自动埋点空白的实证;
// 之后才进回调,回调内手动开的 span 让后续日志带号
package test.test175.controller;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test175.service.InventoryConsumer;
import test.test175.service.InventoryConsumer.ConsumeResult;

@RestController
@RequestMapping("/test175")
public class MqDeliverController {

    private static final Logger log = LoggerFactory.getLogger(MqDeliverController.class);

    private final InventoryConsumer consumer;
    private final ExecutorService mqWorkerPool;
    private final Tracer tracer;

    public MqDeliverController(InventoryConsumer consumer, ExecutorService mqWorkerPool, Tracer tracer) {
        this.consumer = consumer;
        this.mqWorkerPool = mqWorkerPool;
        this.tracer = tracer;
    }

    /** fromCallable+subscribeOn:boundedElastic 上等消费线程跑完(规格见 AsyncDispatchController) */
    @GetMapping("/mq/deliver")
    public Mono<Map<String, Object>> deliver(@RequestParam String msgId,
                                             @RequestParam String sku,
                                             @RequestParam int delta) {
        return Mono.fromCallable(() -> doDeliver(msgId, sku, delta))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 在 boundedElastic 上等齐:三行证据(空白行/带号行/结果 JSON)一次交付 */
    private Map<String, Object> doDeliver(String msgId, String sku, int delta) throws Exception {
        // 消费线程任务:先打"拉到消息"(无上下文→空白关联段),再进回调(回调内手动开 span)
        Future<ConsumeResult> future = mqWorkerPool.submit(() -> {
            log.info("消费线程拉到消息（此刻没有 HTTP 上下文，关联段应为空白）");
            return consumer.onMessage(msgId, sku, delta);
        });
        ConsumeResult result = future.get(2, TimeUnit.SECONDS);
        // 消费段自己开的根与请求链"必不同号":模拟投递没带跨进程上下文——
        // 真实系统靠 05 关的 Propagator.extract 接回同一棵树,本 demo 留着这对差异作 05 关的钩子
        Span current = tracer.currentSpan();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msgId", result.msgId());
        body.put("outcome", result.outcome());
        body.put("errorClass", result.errorClass());
        body.put("consumeTraceId", result.traceId());
        body.put("requestTraceId", current != null ? current.context().traceId() : null);
        return body;
    }
}
```

两条各打一枪（成功 + 毒丸）：

```bash
curl -s "http://localhost:$PORT/test175/mq/deliver?msgId=MSG-20261128-001&sku=SKU-88&delta=-1"
curl -s "http://localhost:$PORT/test175/mq/deliver?msgId=POISON-20261128-002&sku=SKU-99&delta=3"
```

预期输出（两行 JSON 原文；id 样本值以实测为准；`consumeTraceId ≠ requestTraceId` 结构性确定）：

```
{"msgId":"MSG-20261128-001","outcome":"CONSUMED","errorClass":null,"consumeTraceId":"6b0a3aaab841c3a8bce043eb42fa6cfe","requestTraceId":"6b0a3aaa3951aabf695db5daf37f898c"}
{"msgId":"POISON-20261128-002","outcome":"RETRY_SCHEDULED","errorClass":"IllegalStateException","consumeTraceId":"6b0a3aaa8f7f17882b46b588d41d5b50","requestTraceId":"6b0a3aaae56388b22e8b4eea03ada28a"}
```

控制台四行（每个分支两行：空白行在前、带号行在后）：

```text
2026-11-28T10:21:30.446+08:00  INFO 26032 --- [test175] [    mq-worker-1] [                                                 ] t.t.controller.MqDeliverController       : 消费线程拉到消息（此刻没有 HTTP 上下文，关联段应为空白）
2026-11-28T10:21:30.446+08:00  INFO 26032 --- [test175] [    mq-worker-1] [6b0a3aaab841c3a8bce043eb42fa6cfe-bce043eb42fa6cfe] test.test175.service.InventoryConsumer   : 消费成功：sku = SKU-88，库存变化 = -1
2026-11-28T10:21:30.457+08:00  INFO 26032 --- [test175] [    mq-worker-2] [                                                 ] t.t.controller.MqDeliverController       : 消费线程拉到消息（此刻没有 HTTP 上下文，关联段应为空白）
2026-11-28T10:21:30.457+08:00  WARN 26032 --- [test175] [    mq-worker-2] [6b0a3aaa8f7f17882b46b588d41d5b50-2b46b588d41d5b50] test.test175.service.InventoryConsumer   : 消费失败已标记重试：库存快照校验失败：sku = SKU-99
```

**怎么读**：① 每个分支的"拉到消息"行关联段**空白**、回调内那行**带号**——同一根线程前后两行，手动 span 开关一次的空白区实证；② 毒丸分支的 WARN 也带号且 span 已标红——失败尝试在链路上留的是"红色的一段 + RETRY_SCHEDULED 的 tag"，不是一行裸日志；③ `consumeTraceId ≠ requestTraceId`——消费段自己开的根：模拟投递没带跨进程上下文；真实系统里 05 关的 `Propagator.inject/extract` 会把两端拼回一棵树（§2.5.1 边界二），这是留给下一关的钩子。

**场景五：平台工程·埋点方案评审门——span 洪水量化账接口化**

**业务现场**：埋点方案评审——研发方案里写"每请求手动埋 50 个业务 span"，上线前要有人拦住。**痛点**：口头评审拍脑袋；§2.6.1 的量化账（请求数 × 平均 span 数 × 单条字节）没人真的去算，账单炸了才发现。**落点**：§2.6.1 的 span 洪水量化账 + 症状反查表，接口化成机器可判的评审门。**设计要点**：评审要的三个数（QPS、每请求 span 数、单条字节）全做参数；对照组固定"克制方案 5 span/请求"——粒度差几倍、账单差几倍，一眼对出。

一个纯计算控制器全文（确定性数学，零依赖）：

```java
// test/test175/controller/SpanBudgetAuditController.java —— 场景五:span 洪水评审门
// 把 2.6.1 的量化账(请求数 × 平均 span 数 × 单条字节)做成机器可判的评审端点:
// 埋点方案上线前跑一次,超线就按症状反查表回砍——评审从拍脑袋变成对数
package test.test175.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test175")
public class SpanBudgetAuditController {

    /** 2.6.1 症状反查表第 1 行的量化线:一条 trace 树超过 30 个 span,主干看不清 */
    private static final int TREE_DEPTH_GUIDE = 30;

    @GetMapping("/audit/span-budget")
    public Map<String, Object> audit(@RequestParam double qps,
                                     @RequestParam int spansPerRequest,
                                     @RequestParam int bytesPerSpan) {
        // 量化账(2.6.1 原公式):日 span 条数 = QPS × 每请求 span 数 × 86400 秒
        long dailySpans = (long) (qps * spansPerRequest * 86400);
        long monthlySpans = dailySpans * 30;
        // 出口按 KB 量级/条(2.6.1),按字节入账换算 GB——月账单的体感数字
        double monthlyGB = round2(monthlySpans * (double) bytesPerSpan / (1024L * 1024 * 1024));
        // 对照组:克制方案(每请求 5 个 span,2.6.1 那笔 4320 万的账)——粒度差几倍,账单差几倍
        long leanDailySpans = (long) (qps * 5 * 86400);
        double leanMonthlyGB = round2(leanDailySpans * 30L * (double) bytesPerSpan / (1024L * 1024 * 1024));
        // 症状反查:机器能判的两条先判,判不出的(埋点位置选错)留给评审人对照 2.6.1 表
        List<String> findings = new ArrayList<>();
        if (spansPerRequest > TREE_DEPTH_GUIDE) {
            findings.add("症状一：每请求 " + spansPerRequest + " 个 span 已超 30 的主干线——碎片 span 淹没跨边界段，"
                    + "处方：砍到只剩跨边界层 + 独立失败模式段（2.6.1）");
        }
        if (dailySpans >= 100_000_000L) {
            findings.add("账单：日增 " + dailySpans + " 条——克制方案(5 span/请求)只要 " + leanDailySpans
                    + " 条，粒度差 " + round2((double) spansPerRequest / 5) + " 倍账单差同倍，排障速度未必快 10%（2.6.1）");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("qps", qps);
        body.put("spansPerRequest", spansPerRequest);
        body.put("bytesPerSpan", bytesPerSpan);
        body.put("dailySpans", dailySpans);
        body.put("monthlySpans", monthlySpans);
        body.put("monthlyGB", monthlyGB);
        body.put("leanPlanDailySpans", leanDailySpans);
        body.put("leanPlanMonthlyGB", leanMonthlyGB);
        body.put("findings", findings);
        body.put("verdict", findings.isEmpty() ? "PASS——粒度与预算在克制线内" : "REVIEW——按处方回砍后再上会");
        return body;
    }

    /** 两位小数:账单数字可读即可,评审要的是量级不是厘 */
    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
```

两枪对照（洪水方案 vs 克制方案）：

```bash
curl -s "http://localhost:$PORT/test175/audit/span-budget?qps=100&spansPerRequest=50&bytesPerSpan=512"
curl -s "http://localhost:$PORT/test175/audit/span-budget?qps=100&spansPerRequest=5&bytesPerSpan=512"
```

预期输出（两行 JSON 原文；全部数字确定性可复现，与冷启动无关）：

```
{"qps":100.0,"spansPerRequest":50,"bytesPerSpan":512,"dailySpans":432000000,"monthlySpans":12960000000,"monthlyGB":6179.81,"leanPlanDailySpans":43200000,"leanPlanMonthlyGB":617.98,"findings":["症状一：每请求 50 个 span 已超 30 的主干线——碎片 span 淹没跨边界段，处方：砍到只剩跨边界层 + 独立失败模式段（2.6.1）","账单：日增 432000000 条——克制方案(5 span/请求)只要 43200000 条，粒度差 10.0 倍账单差同倍，排障速度未必快 10%（2.6.1）"],"verdict":"REVIEW——按处方回砍后再上会"}
{"qps":100.0,"spansPerRequest":5,"bytesPerSpan":512,"dailySpans":43200000,"monthlySpans":1296000000,"monthlyGB":617.98,"leanPlanDailySpans":43200000,"leanPlanMonthlyGB":617.98,"findings":[],"verdict":"PASS——粒度与预算在克制线内"}
```

**怎么读**：① 洪水方案的 `dailySpans=432000000` 正是 §2.6.1 里那笔"4.32 亿条/天"的账——接口把它算成了机器可判的评审结论；② 对照组 `leanPlanDailySpans=43200000`（4320 万）就是 §2.6.1 那句"只埋 5 个是 4320 万"——**粒度差 10 倍，账单差 10 倍**在这里是两个 JSON 数字的差，不是一句口号；③ `verdict` 只有 PASS/REVIEW 两态——评审门的价值在"方案没过线就别上会"，把 §2.6.1 的三判据前置到立项时刻。

**场景六：全行业·scope 卫生回归门——忘关 scope 的机器判定**

**业务现场**：§2.4 那次"忘关 scope"的串号事故，code review 拦不住——泄漏是运行时行为。观测组要一道**回归门**：每次发版前跑一次探针，机器判定"这版代码里还有没有会泄漏的 scope"。**痛点**：泄漏的后果（串号）要到生产并发下才偶现；测试环境单请求单线程，永远复现不出来。**落点**：§2.4 翻车现场 + §2.2 的收尾纪律——专用线程上跑"泄漏任务 + 受害者任务"，受害者读到谁的号就是机器判定。**设计要点**：探针线程是一次性单线程池（跑完即销毁，泄漏的 ThreadLocal 随线程消失）——翻车现场被隔离在演示容器里，绝不污染 EventLoop 与其他线程；安全版即收尾纪律的回归断言。

先看两种结局的完整对照（同一根线程，任务 A 的收尾纪律决定任务 B 读到什么）：

```mermaid
sequenceDiagram
    participant C as 评审人（curl）
    participant W as probe-worker（一次性线程）
    alt 安全版 /test175/scope/safe
        C->>W: 任务A：startScopedSpan → end()
        W->>W: scope 收尾，线程恢复干净
        C->>W: 任务B（受害者）：currentSpan()
        W-->>C: null → polluted=false（PASS）
    else 翻车版 /test175/scope/leaky
        C->>W: 任务A：startScopedSpan，不 end()
        W->>W: scope 泄漏在线程上
        C->>W: 任务B（受害者）：currentSpan()
        W-->>C: 读到泄漏号 → polluted=true（FAIL，串号实证）
    end
```

这张图讲一件事：受害者任务与泄漏任务**无冤无仇**，串它的号只因为"同一根线程 + 上一个任务没收尾"——§2.4 说的"该线程之后处理的别的请求"在这里被具象成任务 B。

探针服务全文（泄漏/规范两形态，一次判定）：

```java
// test/test175/service/ScopeLeakProbeService.java —— 场景六:scope 泄漏回归门
// 2.4 翻车现场的机器判定:一次性单线程池上跑"泄漏任务 + 受害者任务",
// 受害者读到的 traceId 若等于泄漏任务的,即串号实证——回归门判 polluted=true 拦下
package test.test175.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ScopeLeakProbeService {

    private static final Logger log = LoggerFactory.getLogger(ScopeLeakProbeService.class);

    private final Tracer tracer;

    public ScopeLeakProbeService(Tracer tracer) {
        this.tracer = tracer;
    }

    /** leaky=true 演示翻车(忘 end);false 演示正确形态(收尾纪律)——返回机器判定 */
    public Map<String, Object> probe(boolean leaky) throws Exception {
        // 演示隔离:每次调用建一次性单线程池,跑完即 shutdown——泄漏的 ThreadLocal 只活在这条
        // 即将销毁的线程上,绝不污染 EventLoop 与其他线程(生产代码绝不允许写这种泄漏)
        ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "probe-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            // 任务 A:开 span;leaky=true 故意不 end(2.4 的翻车写法),false 则按收尾纪律 end
            Future<String> leakedFuture = worker.submit(() -> {
                ScopedSpan scoped = tracer.startScopedSpan("audit.probe");
                String traceId = scoped.context().traceId();    // 号先取出来:对比用
                if (leaky) {
                    log.info("泄漏任务：故意不调 end()（demo 专用线程上演示翻车）");
                    return traceId;                             // scope 留在线程上——泄漏点
                }
                log.info("规范任务：try/finally 语义，离开子段必 end");
                scoped.end();                                   // ★ span+scope 一起收(2.1 规格表收尾责任)
                return traceId;
            });
            String leakedTraceId = leakedFuture.get(2, TimeUnit.SECONDS);
            // 任务 B(受害者):同一根线程上的下一个任务——真实事故里它就是"别人的请求"
            Future<String> victimFuture = worker.submit(() -> {
                Span seen = tracer.currentSpan();
                log.info("受害者任务：本该与上一个任务无关，currentSpan 读到 = {}",
                        seen == null ? "null(干净)" : seen.context().traceId() + "(串号!)");
                return seen != null ? seen.context().traceId() : null;
            });
            String victimSawTraceId = victimFuture.get(2, TimeUnit.SECONDS);
            boolean polluted = victimSawTraceId != null && victimSawTraceId.equals(leakedTraceId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("mode", leaky ? "leaky" : "safe");
            body.put("leakedTaskTraceId", leakedTraceId);
            body.put("victimSawTraceId", victimSawTraceId);
            body.put("polluted", polluted);                     // 机器判定:true=串号实证,false=收尾合格
            body.put("verdict", polluted
                    ? "FAIL——scope 泄漏:同一根线程的下一个任务继承了上一个任务的号(2.4 翻车现场复现)"
                    : "PASS——收尾合格:受害者读到干净现场");
            return body;
        } finally {
            worker.shutdownNow();                               // 泄漏的线程就此销毁,ThreadLocal 随之消失
        }
    }
}
```

```java
// test/test175/controller/ScopeLeakProbeController.java —— 场景六:两个对照端点(安全版=回归门,翻车版=复现 2.4)
package test.test175.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test175.service.ScopeLeakProbeService;

@RestController
@RequestMapping("/test175")
public class ScopeLeakProbeController {

    private final ScopeLeakProbeService service;

    public ScopeLeakProbeController(ScopeLeakProbeService service) {
        this.service = service;
    }

    /** 安全版:收尾纪律的回归门——任何时候跑都该 PASS(放进 CI 就是 scope 卫生回归) */
    @GetMapping("/scope/safe")
    public Mono<Map<String, Object>> safe() {
        return Mono.fromCallable(() -> service.probe(false))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 翻车版:故意复现 2.4——运行在一次性专用线程上,只做演示与判定,不污染其他线程 */
    @GetMapping("/scope/leaky")
    public Mono<Map<String, Object>> leaky() {
        return Mono.fromCallable(() -> service.probe(true))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

两枪对照（先安全后翻车）：

```bash
curl -s "http://localhost:$PORT/test175/scope/safe"
curl -s "http://localhost:$PORT/test175/scope/leaky"
```

预期输出（两行 JSON 原文；id 样本值以实测为准；polluted 布尔结构性确定）：

```
{"mode":"safe","leakedTaskTraceId":"6b0a3abf1b711485e941654250a6a541","victimSawTraceId":null,"polluted":false,"verdict":"PASS——收尾合格:受害者读到干净现场"}
{"mode":"leaky","leakedTaskTraceId":"6b0a3abf78021de6c3b2e989b406f8a2","victimSawTraceId":"6b0a3abf78021de6c3b2e989b406f8a2","polluted":true,"verdict":"FAIL——scope 泄漏:同一根线程的下一个任务继承了上一个任务的号(2.4 翻车现场复现)"}
```

控制台四行（安全版两行在前、翻车版两行在后）：

```text
2026-11-28T10:21:51.971+08:00  INFO 26032 --- [test175] [   probe-worker] [6b0a3abf1b711485e941654250a6a541-e941654250a6a541] t.test175.service.ScopeLeakProbeService  : 规范任务：try/finally 语义，离开子段必 end
2026-11-28T10:21:51.971+08:00  INFO 26032 --- [test175] [   probe-worker] [                                                 ] t.test175.service.ScopeLeakProbeService  : 受害者任务：本该与上一个任务无关，currentSpan 读到 = null(干净)
2026-11-28T10:21:51.984+08:00  INFO 26032 --- [test175] [   probe-worker] [6b0a3abf78021de6c3b2e989b406f8a2-c3b2e989b406f8a2] t.test175.service.ScopeLeakProbeService  : 泄漏任务：故意不调 end()（demo 专用线程上演示翻车）
2026-11-28T10:21:51.984+08:00  INFO 26032 --- [test175] [   probe-worker] [6b0a3abf78021de6c3b2e989b406f8a2-c3b2e989b406f8a2] t.test175.service.ScopeLeakProbeService  : 受害者任务：本该与上一个任务无关，currentSpan 读到 = 6b0a3abf78021de6c3b2e989b406f8a2(串号!)
```

**怎么读**：① 翻车版的**受害者日志行自己也带上了泄漏任务的号**（第三、四行关联段逐字相同）——§2.4 的"日志串号、两条链路证据互相污染"在这里肉眼可见；② `polluted` 是等值比较的机器判定——把安全版探针放进发版流水线，哪次改动引入了不收尾的 `startScopedSpan`，哪次流水线就红；③ 探针线程是一次性的——翻车演示只在即将销毁的线程上发生，这就是"演示可以翻车、生产不能翻车"的隔离边界。

❓ **一问自查**：六个场景分别在"手动开 span"的哪条机制上拿到可断言的证据——子段三支笔（场景一）、分段计时（场景二）、三态对照（场景三）、空白补位（场景四）、洪水账（场景五）、泄漏判定（场景六）——各自靠什么形态的输出断言？（判据：三支笔 → 控制台 spanId 换段 + 503 分支带 `errorClass`，档位/裁决是 tag、订单号留日志（§2.2/§2.3.1）；分段计时 → 三行日志同 traceId 三 spanId，里程碑 event 导出后才上时间轴（§2.2/§2.3）；三态对照 → `smsSameTree=true`/`orphanIsNewRoot=true`/`blankTaskTraceId=null` 三个布尔与空值（§2.5）；空白补位 → 消费线程两行对照：开 span 前空白、开后带号，毒丸 WARN 标红（§2.6/§2.3）；洪水账 → `dailySpans=432000000` vs 克制版 `43200000` 的 10 倍差 + verdict 两态（§2.6.1）；泄漏判定 → 受害者 `currentSpan()` 读到谁的号 + `polluted` 布尔（§2.4）。）

## 2.8 本关交付与下一关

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

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §2.7 企业级应用场景（15 行行业速查总表 + 6 个重点场景 × test175 自包含 demo 工程〔包根 test.test175，Boot 4.1 单工程零 LLM 零桩模型——手动 span 长在业务层，全部确定性内存逻辑：①支付风控子段——startScopedSpan + 三支笔（档位/裁决低基数进 tag、订单号高基数留日志的 §2.3.1 落位实证 + error 分支 503 带 errorClass）；②财务夜间对账批——三段 startScopedSpan 分段计时（三行日志同 traceId 三 spanId 实跑）+ event 里程碑；③电商异步通知——nextSpan 三态对照（smsSameTree=true/orphanIsNewRoot=true/blankTaskTraceId=null 三布尔机器判定 + 四行日志同号新段/陌生新根/空白三形态实跑；Future.get 阻塞按 WebFlux 铁律挪 boundedElastic——**Mono.fromCallable(Callable)/subscribeOn(Scheduler)/Schedulers.boundedElastic() reactor-core 3.8.6 javap 补证**，boundedElastic 上 Hooks 自动传播 span 关联段照常带号实证）；④零售库存消息消费——非 HTTP 入口空白区补手动 span（消费线程"拉到消息"行关联段空白 + 回调行带号同线程前后对照 + 毒丸 error() 标红不外抛；consumeTraceId≠requestTraceId 留作 05 关 Propagator 钩子）；⑤平台工程埋点评审门——§2.6.1 量化账接口化（qps=100/spans=50/bytes=512 → dailySpans=432000000 正对 §2.6.1 那笔 4.32 亿的账，克制版 43200000 十倍差 + PASS/REVIEW 两态判定，纯确定性数学）；⑥全行业 scope 卫生回归门——§2.4 翻车机器判定（一次性单线程池"泄漏任务+受害者任务"，受害者 currentSpan 读到泄漏号 → polluted=true，受害者日志行自己也带泄漏号＝串号实证；探针线程一次性销毁隔离翻车现场）〕；2 张新时序图（场景三三态去向、场景六 alt 双结局）全部 mermaid.parse 实测通过；原 §2.7「本关交付与下一关」顺移 §2.8（篇内零 §2.7 自引，grep 实证；跨篇引用面 grep——01 篇引本篇为全篇级链接无 § 锚、07/09 篇引 §2.5/§2.5.1/§2.6.1 均在插入点前零受累）；两次冷启动（端口 50674/50779）结构字段逐字一致、随机号各不同；14 个源码块与 /tmp/test175 盘上文件逐字节一致；篇尾补建变更史（本篇原无）。
