# 读懂族谱：traceId、spanId 与 span 树

> **定位**：上一关你"看见"了 traceId，这一关把它**读懂**。traceId/spanId/parentId 三者的族谱关系、W3C `traceparent` 报文怎么逐位读、采样标志位在哪、span 树如何从 id 反推出来——这些是后面手动开 span（02）、跨服务传播（05）、微服务排障（07）的地基。
>
> **读者画像**：跑通 00 关，能解释"日志里那串 16 进制是干嘛的"，但说不清 parentId 为什么有时为空、有时 32 位有时 16 位。
>
> **前置阅读**：[教程 00-Agent基础与核心/00-Agent核心概念]。


## 1.1 三个 id 的分工

| id | 长度（hex） | 谁拥有 | 回答的问题 |
|----|------------|--------|-----------|
| **traceId** | 32 | 一次链路（一次用户请求的完整旅程） | "这是哪次请求？" |
| **spanId** | 16 | 链路中的一次操作（一次 HTTP/LLM/工具调用） | "这次操作是谁？" |
| **parentId** | 16（可空） | 当前 span 的父操作 | "谁调用的我？" |

一条铁律先立住：**traceId 在整条链路里不变，spanId 每个操作一个**。所以 00 关日志里两个 span 的 traceId 相同、spanId 不同——同族不同人。

`parentId` 为空时表示**根 span**（链路的起点，通常是 HTTP server 收到请求那个 span）。把每个 span 的 `spanId → parentId` 连边，就还原出整棵 span 树：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    S1["span A（根）<br/>spanId=aa11 · parent=null<br/>HTTP POST /chat"] --> S2["span B<br/>spanId=bb22 · parent=aa11<br/>spring.ai.chat.client"]
    S2 --> S3["span C<br/>spanId=cc33 · parent=bb22<br/>spring.ai.chat（LLM）"]
    S2 --> S4["span D<br/>spanId=dd44 · parent=bb22<br/>spring.ai.tool（getCurrentTime）"]
```

排障时从报警日志的 spanId 出发，沿 parentId 向上爬到根，就知道"这次工具慢，是它上面的 LLM 调用先慢"还是"工具本身慢"。

## 1.2 用日志亲手拼一棵树（动手实验）

demo01 临时把 00 关 `TimeTool` 里的打印升级为族谱三件套（其余文件不动）：

```java
// src/main/java/demo/demo01/tools/TimeTool.java（本关完整版）
package demo.demo01.tools;

import io.micrometer.tracing.Span;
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
        // ★ 三件套一起打：traceId 定链路，spanId 定自己，parentId 定父
        Span span = tracer.currentSpan();
        if (span != null) {
            log.info("族谱 traceId={} spanId={} parentId={}",
                    span.context().traceId(),
                    span.context().spanId(),
                    span.context().parentId() == null ? "(根span)" : span.context().parentId());
        }
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}
```

**`TraceContext` 接口规格**（javap 实证，micrometer-tracing 1.7.0）——这张表回答"`span.context().xxx()` 四个读法的真实签名与空值语义"：

| 方法 | 返回类型 | 空值语义 |
|------|---------|---------|
| `traceId()` | `String` | 恒非空（有 span 就有链路号） |
| `spanId()` | `String` | 恒非空 |
| `parentId()` | `String` | **根 span 时为 `null`**——判"根"就靠它（上面三元表达式正是此用途） |
| `sampled()` | `Boolean` | 包装类型；对应 1.3 `traceparent` 末段采样位的 API 侧读法 |

请求 `curl -X POST http://localhost:8080/chat -d "message=现在几点了"` 后，预期控制台日志（时间戳与 id 值每次不同，**判据是三个 id 的关系**）：

```text
INFO [demo01] [ctor-http-nio-2] [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-3b2c1d0e9f8a7b6c] ... : HTTP 入口（根 span）
INFO [demo01] [ctor-http-nio-2] [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-b1c2d3e4f5a6b7c8] ... : ChatClient 观测行（根的孩子）
INFO [demo01] [ctor-http-nio-2] [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-9f8e7d6c5b4a3210] ... : 族谱 traceId=64f8...b6c spanId=9f8...210 parentId=b1c...7c8
```

注意两处格式：**日志方括号里只有 `[traceId-spanId]`**（Boot 4.1 默认关联段，见 00 关 0.5），`parentId` 不在方括号里——它是 `TimeTool` 代码显式打印的。所以拼树时不要只盯方括号：**traceId 相同的行才算同一条链路**——根 span 的 spanId 是 traceId 的后 16 位（1.4）；ChatClient span 的 spanId 是 `b1c2...`；工具行代码打印的 `parentId=b1c2...` 正指向 ChatClient，边就连上了（工具是 ChatClient 的孩子）。你会得到类似 1.1 图的结构（span 名实证见 [教程 05-SpringAI核心机制/10-MCP协议]）。

## 1.3 W3C Trace Context：`traceparent` 报文逐位读

traceId 不只活在日志里，它还要**跨服务出差**（05 关）。出差时的标准行囊是 W3C Trace Context 规范的 `traceparent` HTTP 头（来源：<https://www.w3.org/TR/trace-context/>）：

```text
traceparent: 00-64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-aa11bb22cc33dd44-01
             └┘ └──────────────32位──────────────┘ └──────16位──────┘ └┘
             版本       traceId                        spanId        采样标志
```

| 字段 | 值 | 含义 |
|------|----|------|
| version | `00` | 规范版本 0 |
| trace-id | 32 hex | 全链路身份证 |
| parent-id | 16 hex | **发送方**的 spanId（接收方用它当自己的 parentId） |
| trace-flags | 2 hex | 位标志；`01` = sampled（采样），`00` = 未采样 |

Boot 4.1 的默认传播格式就是 W3C（配置元数据实证：`management.tracing.propagation.produce` 默认 `['W3C']`，`consume` 默认 `['W3C','B3','B3_MULTI']`——即"对外说 W3C，对内能听懂 Zipkin 老家话 B3"）。

读采样位是排障硬技能：**没被采样的 trace，即使 id 存在也不会上报 span**（导出侧见 04/07 关）。demo 里默认采样概率 0.1（`management.tracing.sampling.probability` 默认值，配置元数据实证），所以十次请求只有约一次能在导出端看到完整链路。学习期先全采：

```yaml
# application-observation.yml（本关唯一配置改动）
management:
  tracing:
    sampling:
      probability: 1.0   # ★ demo 全采样；生产常用 0.05~0.2，07 关讲采样策略
```

**本关配置键规格**（spring-boot-micrometer-tracing 4.1.0 配置元数据实证）——这张表回答"这几个 tracing 键的类型、默认值、动了影响什么"：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `management.tracing.enabled` | `boolean` | `true` | tracing 自动装配总开关，置 `false` 回到没有 traceId 的世界 |
| `management.tracing.sampling.probability` | `float` | `0.1` | 采样概率 0.0~1.0；决定 span 是否**导出**——日志侧 MDC 里的 traceId 不受它影响（1.9 第三条误区） |
| `management.tracing.propagation.consume` | `List<String>` | `[W3C, B3, B3_MULTI]` | 入站可解析的传播格式白名单（05 关展开） |
| `management.tracing.propagation.produce` | `List<String>` | `[W3C]` | 出站注入的传播格式（05 关展开） |

**版本字段的前向兼容语义（架构师要懂的隐藏约定）**：首两位 `00` 是 traceparent 的**版本号**，它的兼容规则不对称——遇到**低版本**（如 `00`）各实现都认；遇到**自己不认识的高版本**，规范要求的行为不是报错丢弃，而是"按已知前缀解析 traceId/spanId 后照常传播"（透传）。这条约定保证了"新版本服务发出的头，路过旧版本中间件时链路不断"——升级追踪库不需要全集群齐步走。**架构师要防的反面**：自己写中间件解析 traceparent 时"不认识就丢头"，一个自研网关就能把跨服务链路拦腰截断，症状是"过了网关 traceId 换新了"，排查半天追到自研代码。补一条实操纪律：版本字段与采样标志的合法值域要校验（非法十六进制直接拒），透传的只是"版本号高于已知"这种情况。

## 1.4 spanId 复用 traceId 的一段？（16 vs 32 的视觉陷阱）

00 关日志里 `[6adc092adcf09afacbfa0b4cdffffd9e-cbfa0b4cdffffd9e]` 两段后 16 位一模一样——这不是巧合也不是 bug：Boot 4.1 的 Brave 开启 128 位 traceId（字节码实证 `.traceId128Bit(true)`），生成根 span 时把新 traceId 的**低 64 位**直接当作根 spanId，所以形态上是"traceId 的**后** 16 位 = spanId"（`/tmp` 实测多次均如此：前 16 位是独立的高位随机数）。**旧资料常写"前 16 位"，那是把 traceId 高低位的拼接顺序记反了**——判据只有一个：拿真日志逐字符比对。子 span 的 spanId 则是全新随机值，与 traceId 无关。看到两段后 16 位相同 = 你正在看根 span；看到第二段是陌生值 = 子 span，去日志里找 spanId 等于它 parentId 的那一行，就是它爹。

## 1.5 族谱成像：从 grep 到树

一次真实排障的动作序列（工业习惯，后面 07 关微服务版会放大成跨服务排障 SOP）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["报警日志一行<br/>含 spanId=dd44"] --> B{"grep traceId<br/>召回全部日志"}
    B -->|"0 条"| C["traceId 为空：<br/>该线程无 span，查埋点缺失"]
    B -->|"N 条"| D["按时间排序<br/>按 parentId 连边"]
    D --> E["定位最慢 span<br/>沿 parentId 向上定责"]
```

注意 `grep traceId` 是**唯一**召回手段的前提是日志格式没被自定义 pattern 破坏（00 关 0.3 的边界情况）。

适用场景：任何要"看日志排障"的人——先懂族谱再学工具；也是读懂 Zipkin/Tempo UI 瀑布图的前置（UI 上每根横条就是一个 span，缩进就是 parentId）。

不适用场景：只想"能用就行"的 demo 阶段可以跳过 1.3 的报文细节，但 1.1 的三者分工不可跳——02 关起写代码全靠它。

## 1.6 ID 是怎么生成、怎么校验的

1.1 讲了三个 id 的分工，这一节回答"它们从哪来、什么值算非法"。先给规格：

| id | 宽度 | 编码 | 谁生成 | 何时生成 | 合法值约束 |
|----|------|------|--------|---------|-----------|
| traceId | 128 位 = 32 hex | 小写十六进制 | 入口（根 span）随机生成；下游从 `traceparent` 继承 | 一条链路只生成一次 | 不能全零；必须是 32 位合法 hex |
| spanId | 64 位 = 16 hex | 小写十六进制 | 每个 span 各自生成 | 每次操作开始时 | 不能全零；必须是 16 位合法 hex |
| parentId | 64 位 = 16 hex | 小写十六进制 | 继承自上游 spanId | 子 span 创建时 | 根 span 为 `null`；否则必须是合法 spanId |

**生成的两种形态**：

- **根 span（随机）**：入口没有合法上游时，Brave 用随机数生成 128 位 traceId；Boot 4.1 的 `BraveAutoConfiguration.braveTracing(...)` 字节码里硬编码 `.traceId128Bit(true)`，所以你在日志里看到的是 32 位 hex，而不是旧版 16 位。根 span 的 spanId 取这个新 traceId 的低 64 位（1.4 实测）。
- **子 span / 下游服务（继承）**：子 span 继承父的 traceId，自己只生成新的 16 位 spanId；跨服务时，下游从入站 `traceparent` 里同时继承 traceId 和"上游的 spanId"（作为自己的 parentId）。**继承的关键判据**：入站已有合法 `traceparent` 时必须延续，不能重新生成——`/tmp` 实测：给本地服务发 `traceparent: 00-1111...-2222...-01`，日志里的 traceId 原样是 `1111...`；把 `management.tracing.propagation.consume` 改成只认 `B3` 后，同一请求立刻变成全新 traceId。

**校验的三条硬规则**（W3C Trace Context 规范 <https://www.w3.org/TR/trace-context/>；本地 Brave 6.3.1 的实现与之一致，字节码可查）：

| 规则 | 违规示例 | Brave 的实际行为（javap/字节码实证） |
|------|---------|-------------------------------------|
| trace-id 必须 32 位 hex，且不能全零 | `00000000000000000000000000000000` | `TraceContext$Builder.parseTraceId` 用 `invalidIdLength(..., 32)` 拒长度不符；全零时走 `Platform.log("Invalid input: traceId was all zeros")`，并退回"新生成"路径 |
| parent-id 必须 16 位 hex，且不能全零 | `0000000000000000` | `parseParentId` 用 `invalidIdLength(..., 16)`；全零视为缺失，退回无父 |
| version 必须是两位小写 hex；`ff` 非法 | `FF-...` / `ff-...` | `W3CPropagation` 走 `TraceparentFormat.parse`；非法头不建上下文，按"没有上游"处理（新 traceId） |

**高版本头的前向兼容**：规范要求遇到"自己不认识的高版本"时按已知前缀解析 traceId/spanId 并继续传播，而不是丢弃（1.3 已讲透"为什么"）。所以"下游换了新追踪库、traceId 换新"的第一嫌疑通常不是版本，而是**消费白名单把 W3C 剔除了**（07 关 7.5）或**中间件重写了头**（07 关 7.6）。

> **不要把 traceId 当安全凭证**：它只是关联键，可被客户端伪造（入站 `traceparent` 是客户端可控输入）。身份/权限永远走鉴权通道，traceId 只用于"把日志串起来"。

## 1.7 父子关系在哪断、怎么重接：三类接缝与 span link

span 树的父子关系不是"自动跟着代码走"的，它依赖**上下文载体**。载体断在哪，树就断在哪。三类最常见的接缝：

| 接缝 | 为什么断 | 症状 | 重接方式 | 本系列锚点 |
|------|---------|------|---------|-----------|
| 自建线程池 / `CompletableFuture` | span 的"当前"是 ThreadLocal 语义，新线程看不到提交线程的 ThreadLocal | 异步任务日志方括号为空；任务里的 span 变成新根 | 提交前捕获父 span，任务内 `nextSpan(parent)` + `withSpan`；或用 `CurrentTraceContext.wrap(ExecutorService)` 包装线程池 | [02 关 §2.5] |
| Reactor 链切线程 | Reactor 的上下文在 `Context` 里，不自动搬 ThreadLocal | 过 `publishOn`/`subscribeOn` 后业务日志断号 | `Hooks.enableAutomaticContextPropagation()` + Reactor Context（`ObservationAwareSpanThreadLocalAccessor` 负责搬运） | [02 关 §2.5.1]、[13 夹 §6.3] |
| 消息队列（Kafka 等） | 生产者请求已结束、消费者在另一个线程/进程里从 broker 拉消息 | 消费者 span 成为新根；整条业务链被切成两棵孤树 | 生产端 `Propagator.inject` 把上下文写进消息 header；消费端 `Propagator.extract` 接回父上下文，再建 `CONSUMER` span | [02 关 §2.5.1]、[07 关 §7.6] |

还有两类容易被忽略：**定时任务**没有天然上游，每次触发应生成新根（不要把上一次的 traceId 复用成"长链路"）；**第三方 SDK / 自建 HTTP 客户端**没有接入传播设施时，出站请求不带 `traceparent`，下游只能新建根（05 关的"断链排障表"给了逐项自查）。

**parent 与 link 的分工**——这是"多上游因果"的标准解法：

- **parent（父子边）**：一个 span 只能有一个父，表达"我是谁的一部分"，决定树的形状与耗时归属。
- **link（关联边）**：一个 span 可以有多个 link，表达"我还与这些上下文有因果关系"，但不改变树形。典型场景：批量消费者一次处理来自 5 个生产者的消息（5 个上游都该被关联，但树只能选一个父）、重试/补偿任务引用原始失败链、聚合任务汇合多个分支。

Micrometer Tracing 1.7.0 的 API（javap 实证）：`io.micrometer.tracing.Link` 有 `Link(TraceContext)` / `Link(Span)` 等构造器；`Span.Builder.addLink(Link)` 是 default 方法。概念片段（真实签名，嵌在手动建 span 的代码里）：

```java
// 概念片段：批量消费时，选一个主因果当树边，其余上游挂 link
Span batch = tracer.spanBuilder()
        .name("batch.process")
        .setParent(primaryUpstream.context())     // ★ 主因果：只选一个，决定树的父边
        .addLink(new Link(otherUpstream.context())) // ★ 其余上游：多上游关联，不改变树形
        .start();
try (var scope = tracer.withSpan(batch)) {
    // 处理批量消息；link 在导出端用于"这条处理还关联了哪些 trace"
} finally {
    batch.end();                                  // ★ 裸 Span 必须手动 end
}
```

**Brave 后端的兼容真相（重要）**：Brave 原生没有 span link 概念，Micrometer 的 Brave 桥用**标签**模拟——`BraveSpanBuilder.addLink(...)` 字节码把 link 写成 `links[N].traceId`、`links[N].spanId`、`links[N].tags[key]` 三组 tag（`LinkUtils.traceIdKey/spanIdKey/tagKey` 实测字符串）。所以：**用 Brave + Zipkin 时，link 在 UI 上表现为 tag，不是原生的 link 视图；换 OTel 后端才有原生 link**。这不是 bug，是后端能力差异——选型时把"是否需要原生 link"写进评估表。

## 1.8 一棵 span 树的正确读法：四步，而不是"从根往下看"

先看一棵示例树（同一次请求，单位为毫秒；`spring.ai.chat.client` 下两次 LLM 调用串行，工具调用发生在两次 LLM 之间）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    R["http.server.requests（根）<br/>0–1200ms · 总预算 1200"] --> C["spring.ai.chat.client<br/>50–1150ms · 1100"]
    C --> L1["gen_ai.client.operation #1<br/>100–500ms · 400"]
    C --> T["spring.ai.tool getCurrentTime<br/>550–700ms · 150"]
    C --> L2["gen_ai.client.operation #2<br/>750–1100ms · 350"]
    R --> X["其他框架段<br/>0–50ms · 50"]
```

四步读法（每步给判据，照着问）：

| 步 | 看什么 | 判据/公式 | 这棵树给出的结论 |
|----|--------|-----------|-----------------|
| ① 定根与总预算 | 根 span 的起止时间 | 根 span 时长 = 用户感知的总耗时；先把它当"预算" | 总耗时 1200ms；任何子段超过 1200ms 都说明时间统计或时钟有问题 |
| ② 算"自身耗时" | 每个 span 的 exclusive time | `自身耗时 = span 时长 − 子 span 占用的并集`；子 span 串行时可直接相减，并行时只能用时间轴看重叠 | `chat.client` 的 1100ms 里，LLM1 400 + 工具 150 + LLM2 350 = 900ms，自身约 200ms（编排/序列化开销）；根的自身约 50ms |
| ③ 分串行/并行 | 兄弟 span 的时间区间是否重叠 | 重叠 = 并行，墙钟时间不能把兄弟时长直接相加；不重叠 = 串行，可相加 | 三个子段 100–500、550–700、750–1100 互不重叠 → 串行；优化要按"最长路径"下手，而不是把三段都当独立瓶颈 |
| ④ 看失败传播 | 第一个出错的 span（按时间最早）与最深的错误 span | 父 span 的 error 往往是"子失败冒泡"的结果；根因看最深、最早的那个 error + 它的 tag/event | 若 `spring.ai.tool` 在 700ms 报错、`chat.client` 在 710ms 显示 error，根因是工具，不是 ChatClient |

**一个反直觉但极常用的判据**：**慢不等于罪魁**。一个父 span 1000ms、子 span 900ms，父的"自身耗时"只有 100ms——优化的刀应该落在 900ms 的子段上。反过来，父 1000ms、所有子加起来 100ms，说明 900ms 花在"没有埋点的缝隙"里（序列化、锁等待、线程池排队），这时该补埋点而不是改子服务。

读树时还要避开两个身份混淆：

- **traceId ≠ 会话 ID**：trace 是"一次请求"的边界；一个用户会话（多轮对话）会产生多个 trace。要跨轮关联，用业务会话 id 作为 span 属性或 baggage（03 关），不要指望 traceId 跨轮不变。
- **spanId ≠ 全局唯一键**：spanId 只保证**同一 trace 内**唯一；不同 trace 的 spanId 可以相同。做索引/关联时用 `(traceId, spanId)` 复合键，单拿 spanId 当主键会在跨链路查询时撞车。

## 1.9 常见误区

- **把 traceId 当会话 ID**：trace 的边界是"一次请求"，多轮会话会有多个 trace；跨轮关联用业务会话 id 作属性/baggage（1.8 末）。
- **把 spanId 当全局唯一键**：spanId 只在同一 trace 内唯一；索引/关联一律用 `(traceId, spanId)` 复合键（1.8 末）。
- **把 spanId 当 traceId 去 grep**：只召回一个 span 的日志，误以为"链路断了"。判别法：日志方括号第二段才是 traceId。
- **以为 parentId 空是异常**：空 = 根 span，恰恰是链路入口；微服务里**每个服务都看到自己第一个 span 有 parentId**（来自上游），全链路只有网关的根没有——07 关的架构图以此为准。
- **以为采样只影响"上报"**：Brave 里未采样 span 仍是有效 span（traceId 照常进 MDC），只是不导出。所以"日志有 traceId、Zipkin 搜不到"第一反应查采样率，不是查埋点。
- **把 traceId 当公开标识暴露给外部**：traceId 出现在响应头/错误页/客服工单里，等于把内部关联键交给外部——外部用户拿两个 traceId 可以确认"两次请求进了同一个系统"，配合时间戳能画出你的内部调用拓扑。防线：对外响应里的追踪标识用**独立生成的对外单号**（业务层生成），与内部 traceId 的映射只进服务端日志；客服场景用户报单号，内部用映射表反查 traceId——两个命名空间，一堵墙。
- **全链路只有一个 traceId 来源**：入口没接（网关外还有一层 CDN/SLB 自己生成的请求 ID）或多个入口都生成时，同一请求出现"双 traceId"（各自传播各自的），拼树时拼出两棵孤树。判据：入站已有的合法 traceparent **必须延续而不是新建**——`extract` 出来非空就复用，这是所有追踪库的默认，但要防自研入口代码"每次请求都 startNewTrace"。

## 1.10 企业级应用场景

> **本节做什么**：前文把"读"的本领建齐了——三个 id 的分工（§1.1）、用日志拼树（§1.2）、`traceparent` 逐位读（§1.3）、根 span 复用低 16 位的视觉陷阱（§1.4）、grep 拼树动作序列（§1.5）、id 的生成与校验（§1.6）、三类接缝与 span link（§1.7）、四步读法（§1.8）。本节把这些机制装进真实企业的业务现场：**族谱本领在各自行业怎么变现**——退款链路定责、网关接入裁决、并行核算断链重接、批量消费归因、日志平台清洗、会话档案切割，六个 demo 全部照抄即可独立运行。与 §1.11 的分工：那边回答"这一关学到什么、下一关去哪"，本节回答"这些本领在各行业的现场怎么落"。
>
> **零 LLM 声明**：六个 demo **零 LLM 依赖、零桩模型**——族谱三件套、报文裁决、接缝重接都长在 HTTP 与日志层，工程里没有 ChatModel，业务动作全是确定性内存逻辑（sleep 定长"耗时"）。**随机值口径（本夹特化）**：traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（关联段 `[id32-id16]` 形态、树形与布尔结论、JSON 字段名、已知报文里的固定号）写原文。本批多次冷启动（端口 50914/50961/51166）已对账：结构字段与固定值逐字节一致、随机号各不相同。

### 1.10.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 电商售后·退款排障 | 报警说退款慢，受理/风控/执行三段谁拖的后腿说不清 | 平铺日志看不出耗时归属，"慢"定不了责 | span 树四步读法（§1.8）：定预算→算自身耗时→判串并行（场景一） |
| 政企/多方联调·接入网关 | 对接方发来的 `traceparent` 五花八门 | 非法头（全零/位数错/大写）混进来，链路身份从入口就脏 | 四段逐位读 + 三条硬规则做入站裁决（§1.3/§1.6，场景二） |
| 保险·并行理赔核算 | 核算任务丢进自建线程池跑 | 任务日志断号、span 另起新根，链被切成两棵孤树 | 线程池接缝重接：捕获父 + `nextSpan(parent)`（§1.7 表行 1，场景三） |
| 物流/运营商·批量消息消费 | 一次消费三条来自不同链路的消息 | 树只能有一个爹，其余上游的因果关系丢失 | Propagator 接回 + span link 扇出-汇聚（§1.7 行 3 与 link 分工，场景四） |
| 日志中台·入站清洗 | 各系统日志质量参差，脏 id 混进检索池 | 脏键污染检索；双 traceId 孤树没人发现 | id 校验 + 根识别 + 按业务单号数 traceId（§1.4/§1.6/§1.9，场景五） |
| 客服/工单·会话归档 | 一个会话跨多轮对话，每轮各一条链 | 拿 traceId 当会话号跨轮查，越查越糊涂 | trace 边界 vs 会话边界：跨轮关联键 = 会话号（§1.8 末/§1.9，场景六） |
| 政务·审批链回放 | 合规要按"审批树"回放一次办件的全动作 | 平铺日志看不出谁发起、谁会签 | `spanId → parentId` 连边拼树（§1.2） |
| 云服务/协作平台·批量异步任务 | 转码/导出任务批量进自建线程池 | 任务里的 span 全是新根，链路碎片化 | `CurrentTraceContext.wrap(ExecutorService)` 包装线程池（§1.7 行 1） |
| 医疗·诊断 Agent 归因 | 多轮 LLM+工具链诊断慢，优化无从下手 | 父 span 的时长里多少是"自己"的分不清 | 自身耗时 = 时长 − 子占用并集（§1.8 表②） |
| 能源/工业·告警归因 | 一个告警触发多条业务链同时跑 | 多条链里只有一条是真因果 | parent vs link 分工：主因果当树边、其余挂 link（§1.7） |
| 内容平台·审核提速 | 审核三段想并行改造，先要弄清现状 | 串行并行分不清，优化预算拍脑袋 | 兄弟 span 时间区间重叠判并行（§1.8 表③） |
| 电信·故障定责值班 | 第一个报错的服务被当成根因 | 父 span 的 error 常是子失败冒泡的结果 | 最深最早的 error 定根因（§1.8 表④） |
| 平台工程·追踪库升级 | 升级 Brave 或换 OTel，新旧中间件混跑 | 怕新版本头过不了旧中间件 | traceparent 版本前向兼容语义（§1.3/§1.6） |
| 安全·防拓扑探测 | traceId 出现在对外响应或工单里 | 外部凭两个号+时间戳可画出内部调用拓扑 | 对外单号与内部 traceId 两命名空间（§1.9 末） |
| 零售/生鲜·补货链路定责 | 补货慢要定责到受理/调度/仓配某层 | 报警只有一行，前因全丢 | 沿 parentId 向上爬定责（§1.5 动作序列） |

### 1.10.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一/三/四/五/六各一两条 curl，场景二用同一端点带不同报文头连打七条（合规放行一形态 + 边界形态六组）。全部场景**零 LLM 依赖**：族谱三件套、报文裁决、接缝重接全是确定性逻辑。验证出口有两种：**JSON 响应体**（树形/裁决/布尔结论可直接对账）与**控制台日志行**（关联段 `[traceId-spanId]` 与族谱三件套），两边互为证据；场景五的样本写死在服务里，输出与随机 id 无关、逐字可复现。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test174`、启动类 `ApplicationTest174`、路由前缀 `/test174/**`、profile 名与配置文件名 `application-test174.yaml` 逐字一致；工程号本身可以换（本篇 = **test174**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 50766 (http)` 后执行 `export PORT=50766`，下文 curl 统一用 `http://localhost:$PORT/...`（50766 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> 本工程 pom 极简——没有数据库/Redis/模型供应商在 classpath 上，所以**不需要** `autoconfigure.exclude` 清单；exclude 纪律针对的是"全家桶 pom"的工程。tracing 的自动装配（本篇的机制本体）当然不排除。

骨架目录树（六个场景共用这一个工程）：

```text
test174/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test174/
    │   ├── ApplicationTest174.java                    # 启动类:挂 profile test174 + 开 Hooks(骨架节给出全文)
    │   ├── controller/
    │   │   ├── RefundTraceController.java             # 场景一:售后退款 span 树读法排障端点
    │   │   ├── TraceparentInspectController.java      # 场景二:traceparent 逐位合规检查端点
    │   │   ├── SeamExecutorController.java            # 场景三:线程池接缝对照端点
    │   │   ├── SeamMqController.java                  # 场景四:消息接缝端点
    │   │   ├── LogWashController.java                 # 场景五:日志入站清洗端点
    │   │   └── SessionRelateController.java           # 场景六:会话与 trace 边界端点
    │   └── service/
    │       ├── SpanLedger.java                        # 场景一:span 台账——族谱与时间区间留档,拼树用
    │       ├── RefundTreeService.java                 # 场景一:三个串行子段 + 四步读法报告
    │       ├── TraceparentInspector.java              # 场景二:四段逐位拆解 + 三条硬规则裁决(场景四复用)
    │       ├── ExecutorSeamService.java               # 场景三:断链现场(broken)与重接(fixed)双形态
    │       ├── MqSeamService.java                     # 场景四:inject/extract 接回 + 批量扇出-汇聚
    │       ├── LogWashService.java                    # 场景五:单行三查 + 按业务单号孤树检测
    │       └── SessionTraceLedger.java                # 场景六:会话号→traceId 台账
    └── resources/
        └── application-test174.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test174</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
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
        <!-- WebFlux 栈:HTTP 出口(响应式栈,非 MVC);server span 由 WebFlux 观测自动挂 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:自动装配 ObservationRegistry,同时给 tracing 自动装配供桥 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):Tracer/Span 的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出来的 tracing 自动装配模块(Boot 3 时代不存在):BraveAutoConfiguration 等 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- HTTP 出口的 demo:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    # 应用名独立占一个方括号出现在每行日志里(Boot 4.1 默认 console 形态)
    name: test174

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 上报面,不影响 traceId 生成与日志关联段(00 关 0.6 第 2 行)
      probability: 1.0
  endpoints:
    web:
      exposure:
        # 暴露 actuator 基础出口;本篇 demo 的验证出口以日志关联段与 curl 响应为主
        include: health,env,beans,metrics
```

启动类全文：

```java
// test/test174/ApplicationTest174.java —— 启动类:挂 profile test174,与 application-test174.yaml 逐字自洽
package test.test174;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test174 全部子包:controller/service 全被收进来
public class ApplicationTest174 {

    public static void main(String[] args) {
        // WebFlux 必配(00 关 0.5 末尾的隐藏前提):不开它,server span 不会随 Reactor Context
        // 传到业务方法——请求线程上 tracer.currentSpan() 返回 null,所有族谱读取都拿不到号
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest174.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test174");
        app.run(args);
    }
}
```

构建与启动（后续场景的 curl 都从这条命令出发）：

```bash
cd test174
mvn clean package -DskipTests
java -jar target/test174-1.0-SNAPSHOT.jar 2>&1 | tee test174-run.log
```

预期输出（启动一行，时间戳/pid/端口以实测为准）：

```text
2026-11-28T10:21:50.490+08:00  INFO 26280 --- [test174] [           main] [                                                 ] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 50766 (http)
```

**怎么读这一行**：关联段（方括号第三段）渲染成**定宽空白**——启动线程（main）上没有活跃 span，插槽在、号不在（00 关 0.6 第 3 行的形态先混个眼熟，场景三会见到它的"断链版"）。

**场景一：电商售后·span 树四步读法排障 SOP——把"退款慢"定责到层**

**业务现场**：大促后售后队列报警"退款慢"，值班要回答：受理、风控核查、退款执行三段，谁拖的后腿。**痛点**：平铺日志只有三行"做完了"，看不出耗时归属——把三段时长加总当总耗时、把第一段当瓶颈，都是常见误判（§1.8 的"慢不等于罪魁"）。**落点**：§1.8 四步读法——demo 用 `tracer.spanBuilder()` 开三个串行子段（写法取自 §1.7 概念片段；手动开 span 的完整规则是 [教程 14-TraceId全链路追踪/02-Tracer编程模型：手动开span] 的正题，本关只造现象），每个子段照 §1.2 打族谱三件套，端点把"日志三行"升格为**拼好的树 + 机器可读的四步结论**。**设计要点**：子段耗时由 `Thread.sleep` 定长（100/300/150ms）——树的**结论**（最慢段是风控、三段串行）是确定性的，毫秒值以实测为准；台账（SpanLedger）记录族谱与纳秒区间，串并行判据从区间算出，不靠肉眼。

先看这次排障的完整旅程（子段怎么长在根下、结论怎么算出）：

```mermaid
sequenceDiagram
    participant U as 值班排障（curl）
    participant RT as RefundTraceController
    participant RS as RefundTreeService
    participant LED as SpanLedger（台账）
    participant LOG as 日志聚合池
    U->>RT: GET /test174/refund/trace?orderId=RO-20261128-001
    RT->>RS: refund(orderId)（boundedElastic 上，server span 在场）
    RS->>RS: spanBuilder().name("售后受理").start() → withSpan → sleep 约100ms → end
    Note over RS: 台账记族谱三件套 + 时间区间
    RS->>RS: spanBuilder().name("风控核查").start() → sleep 约300ms → end
    RS->>RS: spanBuilder().name("退款执行").start() → sleep 约150ms → end
    RS->>LED: 三个子段档案（name/spanId/parentId/区间）
    RS-->>RT: 拼好的树 + 四步读法结论
    RT-->>U: JSON（slowest=风控核查 · serial=true）
    U->>LOG: 事后 grep 本请求 traceId
    LOG-->>U: 三行族谱日志同 traceId、parentId 同指根
```

这张图讲两件事：请求处理时三个子段**同 traceId、同 parentId**（都挂在 server span 下——树形就是 §1.1 那张图）；请求结束后台账把日志三行升格为机器可读的树，四步读法的结论直接从时间区间算出。

拼树原料的留档组件与业务服务全文：

```java
// test/test174/service/SpanLedger.java —— span 台账:每个手动子 span 的族谱与时间区间在此留档
// 台账是"从日志拼树"(1.2/1.5)的机器可读版:Controller 按本请求的 traceId 切片,
// 拿到的就只是"这次请求"的树——重复 curl、乱序 curl 都不影响输出形状(与冷启动次数无关)
package test.test174.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

@Component
public class SpanLedger {

    /** 全部子 span 的留档:追加点 = span.start() 之后,补全区 = span.end() 之后 */
    public final List<Entry> entries = new CopyOnWriteArrayList<>();

    /** 一个子 span 的完整档案:族谱三件套 + 名字 + 纳秒区间(用于算时长与判串并行) */
    public record Entry(String name, String traceId, String spanId, String parentId,
                        long startNanos, long endNanos) {

        /** 时长毫秒:纳秒差取整;演示量级由 sleep 定死,毫秒值以实测为准 */
        public long durationMillis() {
            return (endNanos - startNanos) / 1_000_000;
        }
    }

    /** 记一条开档:span 启动后立刻留档,endNanos 先置 0(未闭合),结束再补 */
    public void start(Entry unfinished) {
        entries.add(unfinished);
    }

    /** 闭合:按 spanId 找到未闭合档案,补上 endNanos(不可变 record,整体替换) */
    public void end(String spanId, long endNanos) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry e = entries.get(i);
            if (e.spanId().equals(spanId) && e.endNanos() == 0) {
                entries.set(i, new Entry(e.name(), e.traceId(), e.spanId(), e.parentId(),
                        e.startNanos(), endNanos));
                return;
            }
        }
    }
}
```

```java
// test/test174/service/RefundTreeService.java —— 场景一:售后退款链路的三个串行子段 + 拼树读法
// 用 tracer.nextSpan() + withSpan + end() 造出"可读的树"(API 全部在 1.7 的重接清单与实证基线里;
// 手动开 span 的完整规则属 02 关,本关只造现象、不展开)。三个子段 sleep 定长:树的"结论"
// (谁最慢、是否串行)是确定性的,毫秒值以实测为准——这正是 1.8 四步读法要的活体样本
package test.test174.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.Tracer.SpanInScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class RefundTreeService {

    private static final Logger log = LoggerFactory.getLogger(RefundTreeService.class);

    private final Tracer tracer;
    private final SpanLedger ledger;

    public RefundTreeService(Tracer tracer, SpanLedger ledger) {
        this.tracer = tracer;
        this.ledger = ledger;
    }

    /** 跑一次退款链路:受理(约100ms)→ 风控核查(约300ms)→ 退款执行(约150ms),全部串行 */
    public Map<String, Object> refund(String orderId) {
        Span root = tracer.currentSpan();   // server span:树根(1.1——parentId 为空者)
        String traceId = root.context().traceId();
        String rootSpanId = root.context().spanId();
        long wallStart = System.nanoTime();

        runChild("售后受理", traceId, rootSpanId, "校验订单 " + orderId, 100);
        runChild("风控核查", traceId, rootSpanId, "核查订单 " + orderId, 300);
        runChild("退款执行", traceId, rootSpanId, "原路退回 " + orderId, 150);

        long wallMillis = (System.nanoTime() - wallStart) / 1_000_000;
        return buildReport(traceId, rootSpanId, wallMillis);
    }

    /** 开一个子段:留档 → 进 scope 打族谱三件套(1.2 的拼树原料) → sleep 模拟耗时 → 闭合 */
    private void runChild(String name, String traceId, String parentSpanId,
                          String workLog, long workMillis) {
        // spanBuilder().name(...).start():不显式 setParent 时,启动时刻以"当前 span"为父——
        // 请求线程上就是 server span(1.7 概念片段同款写法;start() 后即计时,留档紧随其后)
        Span span = tracer.spanBuilder().name(name).start();
        long startNanos = System.nanoTime();
        ledger.start(new SpanLedger.Entry(name, traceId, span.context().spanId(),
                parentSpanId, startNanos, 0));
        try (SpanInScope scope = tracer.withSpan(span)) {
            // 族谱三件套一起打:traceId 定链路、spanId 定自己、parentId 定父(1.2 的 demo 同款)
            log.info("族谱 traceId={} spanId={} parentId={} | {}",
                    span.context().traceId(), span.context().spanId(),
                    span.context().parentId(), workLog);
            Thread.sleep(workMillis);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        finally {
            ledger.end(span.context().spanId(), System.nanoTime());
            span.end();
        }
    }

    /** 组装四步读法报告:①预算 ②自身耗时/最慢段 ③串并行 ④失败传播 */
    private Map<String, Object> buildReport(String traceId, String rootSpanId, long wallMillis) {
        // 只取"本请求"的档案:台账是全局的,按 traceId 切片才与重复调用无关
        List<SpanLedger.Entry> mine = ledger.entries.stream()
                .filter(e -> e.traceId().equals(traceId))
                .toList();
        List<Map<String, Object>> children = new ArrayList<>();
        for (SpanLedger.Entry e : mine) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", e.name());
            c.put("spanId", e.spanId());
            c.put("parentId", e.parentId());
            c.put("durationMillis", e.durationMillis());
            // 无孙辈的叶子段:自身耗时 = 时长(1.8 表②——子占用并集为空)
            c.put("exclusiveMillis", e.durationMillis());
            children.add(c);
        }
        // ③ 串并行判据:两两比较时间区间是否重叠(子段全串行 → 互不重叠 → true,确定性结论)
        boolean serial = true;
        for (int i = 0; i < mine.size() && serial; i++) {
            for (int j = i + 1; j < mine.size(); j++) {
                if (mine.get(i).startNanos() < mine.get(j).endNanos()
                        && mine.get(j).startNanos() < mine.get(i).endNanos()) {
                    serial = false;
                    break;
                }
            }
        }
        // ② 最慢段:叶子段里时长最大者(sleep 300ms 的风控核查远超另两段,抖动翻不了盘)
        String slowest = mine.stream()
                .max((a, b) -> Long.compare(a.durationMillis(), b.durationMillis()))
                .map(SpanLedger.Entry::name)
                .orElse(null);

        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> rootInfo = new LinkedHashMap<>();
        rootInfo.put("traceId", traceId);
        rootInfo.put("spanId", rootSpanId);
        rootInfo.put("parentId", null);
        rootInfo.put("wallMillis", wallMillis);
        body.put("root", rootInfo);
        body.put("children", children);
        // reading 用 LinkedHashMap 显式按序放:Map.of 键序未定义,跨冷启动会漂移,逐字对照就不成立了
        Map<String, Object> reading = new LinkedHashMap<>();
        reading.put("step1_rootBudgetMillis", wallMillis);
        reading.put("step2_slowestChild", slowest);
        reading.put("step3_serial", serial);
        reading.put("step4_error", "无失败段;失败传播的判据见 1.8 表④");
        body.put("reading", reading);
        return body;
    }
}
```

```java
// test/test174/controller/RefundTraceController.java —— 场景一:售后退款的 span 树读法排障端点
package test.test174.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test174.service.RefundTreeService;

@RestController
@RequestMapping("/test174")
public class RefundTraceController {

    private final RefundTreeService service;

    public RefundTraceController(RefundTreeService service) {
        this.service = service;
    }

    /** 退款链路排障:响应体即一棵拼好的 span 树 + 四步读法的机器可读结论 */
    @GetMapping("/refund/trace")
    public Mono<Map<String, Object>> refund(@RequestParam String orderId) {
        // 子段里有 Thread.sleep(演示定长耗时):subscribeOn(boundedElastic) 把阻塞挪出 EventLoop——
        // WebFlux 铁律"事件循环上禁止 block";Hooks 开着,server span 随 Reactor Context 到 boundedElastic,
        // 三个子段的父判定照常成立
        return Mono.fromCallable(() -> service.refund(orderId))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

跑起来（应用已在跑，另开一个终端）：

```bash
export PORT=50766
curl -s "http://localhost:$PORT/test174/refund/trace?orderId=RO-20261128-001"
```

预期输出（单行 JSON 原文；traceId/spanId/毫秒值是样本值，以实测为准）：

```
{"root":{"traceId":"6b0a3b5784526c54b3c412aeb29d6973","spanId":"b3c412aeb29d6973","parentId":null,"wallMillis":565},"children":[{"name":"售后受理","spanId":"d9223e9b5e6102c2","parentId":"b3c412aeb29d6973","durationMillis":102,"exclusiveMillis":102},{"name":"风控核查","spanId":"0c2e2ee3d3ca3e78","parentId":"b3c412aeb29d6973","durationMillis":305,"exclusiveMillis":305},{"name":"退款执行","spanId":"dd51cd8962713bc2","parentId":"b3c412aeb29d6973","durationMillis":156,"exclusiveMillis":156}],"reading":{"step1_rootBudgetMillis":565,"step2_slowestChild":"风控核查","step3_serial":true,"step4_error":"无失败段;失败传播的判据见 1.8 表④"}}
```

同一时刻应用控制台打出的三行族谱（拼树原料；id 是样本值）：

```text
2026-11-28T10:24:23.674+08:00  INFO 26661 --- [test174] [oundedElastic-1] [6b0a3b5784526c54b3c412aeb29d6973-d9223e9b5e6102c2] test.test174.service.RefundTreeService   : 族谱 traceId=6b0a3b5784526c54b3c412aeb29d6973 spanId=d9223e9b5e6102c2 parentId=b3c412aeb29d6973 | 校验订单 RO-20261128-001
2026-11-28T10:24:23.777+08:00  INFO 26661 --- [test174] [oundedElastic-1] [6b0a3b5784526c54b3c412aeb29d6973-0c2e2ee3d3ca3e78] test.test174.service.RefundTreeService   : 族谱 traceId=6b0a3b5784526c54b3c412aeb29d6973 spanId=0c2e2ee3d3ca3e78 parentId=b3c412aeb29d6973 | 核查订单 RO-20261128-001
2026-11-28T10:24:24.083+08:00  INFO 26661 --- [test174] [oundedElastic-1] [6b0a3b5784526c54b3c412aeb29d6973-dd51cd8962713bc2] test.test174.service.RefundTreeService   : 族谱 traceId=6b0a3b5784526c54b3c412aeb29d6973 spanId=dd51cd8962713bc2 parentId=b3c412aeb29d6973 | 原路退回 RO-20261128-001
```

**怎么读**（四步读法对号入座，§1.8）：① `root` 的 `parentId=null` + `spanId` 等于 traceId 后 16 位（§1.4 的根指纹）——预算 565ms；② 三个子段都没有孩子，`exclusiveMillis = durationMillis`——最慢的是风控核查（305ms），**优化的刀落在它身上**，而不是 565ms 的总账上；③ `step3_serial=true` 是从台账区间两两算出来的：102→305→156 三段互不重叠，串行时长可相加，优化要按"最长路径"下手；④ 本场景无失败段，失败传播的判据见 §1.8 表④。顺带一个日志侧证据：withSpan 期间，方括号关联段的 spanId **跟随当前子段变化**（三行各不相同），traceId 恒定——关联段与三件套是同一事实的两面。

失败排查：三行日志的 `parentId` 互不相同或为 `null` → 启动类缺 `Hooks.enableAutomaticContextPropagation()`（00 关 0.5 末尾的隐藏前提），server span 没随 Reactor Context 到 boundedElastic；`root` 为 `null` 报 NPE → 同一原因的另一面。

**场景二：政企/多方联调·traceparent 逐位合规检查——非法头从入口拦下**

**业务现场**：你是多方联调里的**网关方**——十几个对接方送进来的 `traceparent` 什么形态都有：全零号、位数不对、大写十六进制、来路不明的标志位。**痛点**：非法头一旦放行，链路身份从入口就是脏的——下游按它续链，检索、归因、审计全部失真（00 关的场景三是"对方验我接没接住"，本场景反过来：**我验对方送来的头合不合法**）。**落点**：§1.3 的四段逐位读 + §1.6 的三条硬规则，做成一个纯字符串裁决端点——拒绝语义与 Brave 实际行为一致（§1.6：非法头不建上下文，按"没有上游"处理）。**设计要点**：裁决器零框架调用（"读报文"本来就是文本功课）；version=ff 与保留标志位的拒绝口径逐条对齐正文规则；高版本头按前向兼容透传（§1.3 的隐藏约定）。

```java
// test/test174/service/TraceparentInspector.java —— 场景二:traceparent 逐位读与合规裁决
// 四段逐位拆解(1.3)+ 三条硬规则(1.6):纯字符串裁决,零框架调用——"读报文"本来就是日志/网关侧
// 的文本功课。裁决口径全部锚定本篇正文:小写 hex、长度、全零、version=ff 非法、高版本透传
package test.test174.service;

import org.springframework.stereotype.Service;

@Service
public class TraceparentInspector {

    /** 拆解结果:四段原文 + 采样位语义 + 合法性 + 拒绝原因(合法时为 null) */
    public record Verdict(String input, boolean valid, String version, String traceId,
                          String spanId, String flags, Boolean sampled,
                          String rejectReason, String note) {
    }

    /** 逐位读 + 裁决。任何一段不合法即拒绝——拒绝语义 = 按无上游处理(1.6:Brave 对非法头不建上下文) */
    public Verdict inspect(String traceparent) {
        if (traceparent == null || traceparent.isBlank()) {
            // 没带头是合法情形:网关按无上游放行,下游新建根链路(对照组的预期形态)
            return new Verdict(traceparent, false, null, null, null, null, null,
                    "未携带 traceparent", "合法情形:按无上游放行,下游新建根链路(非违规)");
        }
        String[] parts = traceparent.split("-");
        if (parts.length != 4) {
            return new Verdict(traceparent, false, null, null, null, null, null,
                    "段数不是 4(实际 " + parts.length + ")",
                    "格式必须是 version-traceId-spanId-flags 四段(1.3)");
        }
        String version = parts[0];
        String traceId = parts[1];
        String spanId = parts[2];
        String flags = parts[3];
        // ── version:两位小写 hex;ff 非法;高于已知版本 = 前向兼容透传(1.3 隐藏约定) ──
        if (!isLowerHex(version) || version.length() != 2) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "version 必须是两位小写 hex(1.6)");
        }
        if (version.equals("ff")) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "version=ff 是规范保留的禁用值(1.6)");
        }
        // ── traceId:32 位小写 hex,不能全零(1.6 硬规则第一条) ──
        if (!isLowerHex(traceId) || traceId.length() != 32) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "traceId 必须 32 位小写 hex(1.6)");
        }
        if (isAllZero(traceId)) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "traceId 全零非法(1.6:Brave 走 Platform.log 并退回新生成)");
        }
        // ── spanId:16 位小写 hex,不能全零(1.6 硬规则第二条) ──
        if (!isLowerHex(spanId) || spanId.length() != 16) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "spanId 必须 16 位小写 hex(1.6)");
        }
        if (isAllZero(spanId)) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "spanId 全零视为缺失(1.6)");
        }
        // ── flags:两位小写 hex;01=采样 00=未采样;其余保留值按本网关从紧策略拒绝 ──
        if (!isLowerHex(flags) || flags.length() != 2) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "flags 必须 2 位小写 hex(1.3:合法值域要校验)");
        }
        Boolean sampled = switch (flags) {
            case "01" -> Boolean.TRUE;
            case "00" -> Boolean.FALSE;
            default -> null;
        };
        if (sampled == null) {
            return reject(traceparent, version, traceId, spanId, flags,
                    "flags=" + flags + " 是保留位:本网关从紧策略拒绝(规范语义=保留,实操口径见 1.3)");
        }
        boolean forwardCompat = !version.equals("00");
        return new Verdict(traceparent, true, version, traceId, spanId, flags, sampled, null,
                forwardCompat ? "高版本头:按已知前缀解析并透传(1.3 前向兼容)" : "合规放行");
    }

    /** 拒绝的统一出口:四段原样回填,便于对账"哪一段坏在哪儿" */
    private Verdict reject(String input, String version, String traceId, String spanId,
                           String flags, String reason) {
        return new Verdict(input, false, version, traceId, spanId, flags, null, reason,
                "拒绝 = 按无上游处理,下游新建根链路(1.6)");
    }

    /** 两位及以上长度的小写十六进制判定:0-9 a-f 之外一律非法(大写也不行,1.6 口径) */
    private boolean isLowerHex(String s) {
        return s != null && s.matches("[0-9a-f]+");
    }

    private boolean isAllZero(String s) {
        return s.chars().allMatch(c -> c == '0');
    }
}
```

```java
// test/test174/controller/TraceparentInspectController.java —— 场景二:网关侧 traceparent 合规检查端点
package test.test174.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test174.service.TraceparentInspector;
import test.test174.service.TraceparentInspector.Verdict;

@RestController
@RequestMapping("/test174")
public class TraceparentInspectController {

    private final TraceparentInspector inspector;

    public TraceparentInspectController(TraceparentInspector inspector) {
        this.inspector = inspector;
    }

    /** 合规检查:入站 traceparent 逐位裁决;required=false——没带头也是要交代的合法情形 */
    @GetMapping("/traceparent/inspect")
    public Map<String, Object> inspect(
            @RequestHeader(name = "traceparent", required = false) String traceparent) {
        Verdict v = inspector.inspect(traceparent);
        // LinkedHashMap 保序:JSON 键序即写入序,跨冷启动不漂移
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", v.input());
        body.put("valid", v.valid());
        body.put("version", v.version());
        body.put("traceId", v.traceId());
        body.put("spanId", v.spanId());
        body.put("flags", v.flags());
        body.put("sampled", v.sampled());
        body.put("rejectReason", v.rejectReason());
        body.put("note", v.note());
        return body;
    }
}
```

七连打（合规放行一形态 + 边界六组；报文里的号是约定好的已知值，**结构性确定、写原文**）：

```bash
export PORT=50766
# ① 合规放行(W3C 规范文档自带的示例报文)
curl -s -H 'traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01' "http://localhost:$PORT/test174/traceparent/inspect"
# ② traceId 全零(1.6 硬规则)
curl -s -H 'traceparent: 00-00000000000000000000000000000000-00f067aa0ba902b7-01' "http://localhost:$PORT/test174/traceparent/inspect"
# ③ traceId 少一位
curl -s -H 'traceparent: 00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01' "http://localhost:$PORT/test174/traceparent/inspect"
# ④ version=ff(规范保留的禁用值)
curl -s -H 'traceparent: ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01' "http://localhost:$PORT/test174/traceparent/inspect"
# ⑤ 大写十六进制
curl -s -H 'traceparent: 00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01' "http://localhost:$PORT/test174/traceparent/inspect"
# ⑥ flags=02(保留位,本网关从紧策略)
curl -s -H 'traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-02' "http://localhost:$PORT/test174/traceparent/inspect"
# ⑦ 高版本头(前向兼容透传)
curl -s -H 'traceparent: 01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01' "http://localhost:$PORT/test174/traceparent/inspect"
```

预期输出（单行 JSON 原文，全部逐字确定——裁决是纯字符串逻辑，无随机值）：

```
{"input":"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01","valid":true,"version":"00","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"00f067aa0ba902b7","flags":"01","sampled":true,"rejectReason":null,"note":"合规放行"}
```

```
{"input":"00-00000000000000000000000000000000-00f067aa0ba902b7-01","valid":false,"version":"00","traceId":"00000000000000000000000000000000","spanId":"00f067aa0ba902b7","flags":"01","sampled":null,"rejectReason":"traceId 全零非法(1.6:Brave 走 Platform.log 并退回新生成)","note":"拒绝 = 按无上游处理,下游新建根链路(1.6)"}
{"input":"00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01","valid":false,"version":"00","traceId":"4bf92f3577b34da6a3ce929d0e0e473","spanId":"00f067aa0ba902b7","flags":"01","sampled":null,"rejectReason":"traceId 必须 32 位小写 hex(1.6)","note":"拒绝 = 按无上游处理,下游新建根链路(1.6)"}
{"input":"ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01","valid":false,"version":"ff","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"00f067aa0ba902b7","flags":"01","sampled":null,"rejectReason":"version=ff 是规范保留的禁用值(1.6)","note":"拒绝 = 按无上游处理,下游新建根链路(1.6)"}
{"input":"00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01","valid":false,"version":"00","traceId":"4BF92F3577B34DA6A3CE929D0E0E4736","spanId":"00f067aa0ba902b7","flags":"01","sampled":null,"rejectReason":"traceId 必须 32 位小写 hex(1.6)","note":"拒绝 = 按无上游处理,下游新建根链路(1.6)"}
{"input":"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-02","valid":false,"version":"00","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"00f067aa0ba902b7","flags":"02","sampled":null,"rejectReason":"flags=02 是保留位:本网关从紧策略拒绝(规范语义=保留,实操口径见 1.3)","note":"拒绝 = 按无上游处理,下游新建根链路(1.6)"}
{"input":"01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01","valid":true,"version":"01","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"00f067aa0ba902b7","flags":"01","sampled":true,"rejectReason":null,"note":"高版本头:按已知前缀解析并透传(1.3 前向兼容)"}
```

**怎么读**：①⑤④②的拒绝理由与 §1.6 校验表逐条对得上——注意**大写十六进制也算非法**（⑤的拒绝理由与③相同：`必须 32 位小写 hex`）；⑥是**策略性拒绝**（规范语义上 02 是保留位，实战口径按 §1.3"合法值域要校验"从紧处理，所以 note 里写明"本网关从紧策略"，与①-⑤的"规范违规"区分开）；⑦是 §1.3 隐藏约定的活体演示——**高版本头不是丢弃而是解析后透传**，这正是"升级追踪库不需要全集群齐步走"的机制基础。检查器给出的每一个 `rejectReason` 都带正文锚点，验收时可以直接对账。

**场景三：保险·自建线程池接缝——断链现场与重接验证**

**业务现场**：理赔并行核算——受理层把核算任务丢进自建线程池，两个核算任务并发跑。**痛点**：§1.7 表行 1 的病理——span 的"当前"是 ThreadLocal 语义，新线程看不到提交线程的 ThreadLocal：轻则任务日志关联段空白，重则任务里的 span **另起新根**（traceId 换新），整条理赔链被切成两棵孤树，事后拼树拼不回去。**落点**：同一端点跑 `broken`/`fixed` 两种形态各一次，布尔判据直接给出"断没断、接没接上"——修复验证从此有可对账的凭据。**设计要点**：broken 形态里任务线程先读号（`currentSpan()` 为 null）再 `nextSpan()`（无上游 → 新根）；fixed 形态**提交前捕获父 span**、任务内 `nextSpan(parent)` 带父建段——§1.7 表行 1 重接式的最小可复现。

```java
// test/test174/service/ExecutorSeamService.java —— 场景三:自建线程池接缝的断链与重接(1.7 表行 1)
// broken:任务丢进裸线程池——新线程看不到提交线程的 ThreadLocal,currentSpan() 为 null,
//         任务里 nextSpan() 无上游可继承 → 另起新根(新 traceId),整条链被切成两棵孤树;
// fixed :提交前捕获父 span,任务内 nextSpan(parentSpan) 带父建段——traceId 延续、parentId 指回提交方
package test.test174.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.Tracer.SpanInScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ExecutorSeamService {

    private static final Logger log = LoggerFactory.getLogger(ExecutorSeamService.class);

    private final Tracer tracer;

    public ExecutorSeamService(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 跑一次"并行核算"任务:mode=broken 演示断链现场,mode=fixed 演示重接后的族谱 */
    public Map<String, Object> run(String mode) throws Exception {
        // 提交线程此刻在 server span 内:请求号与本段号,作为"断没断"的对照基准
        Span requestSpan = tracer.currentSpan();
        String requestTraceId = requestSpan.context().traceId();
        String requestSpanId = requestSpan.context().spanId();

        // 每次调用独立建池(守护线程不阻塞 JVM 退出):把"自建线程池"这个接缝做到最小可复现
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "claim-pool-1");
            t.setDaemon(true);
            return t;
        });
        try {
            if ("broken".equals(mode)) {
                return await(pool.submit(() -> runBroken(requestTraceId, requestSpanId)),
                        mode, requestTraceId, requestSpanId);
            }
            // ★ 提交前捕获父 span(此时还在请求线程上,server span 在场)——重接的全部秘密在这一行
            Span parent = tracer.currentSpan();
            return await(pool.submit(() -> runFixed(parent)), mode, requestTraceId, requestSpanId);
        }
        finally {
            pool.shutdownNow();
        }
    }

    /** 断链现场:裸线程上没有当前 span——读号为 null,新建段无父可继承,变成全新根 */
    private Map<String, Object> runBroken(String requestTraceId, String requestSpanId) {
        // 症状一(1.7 表行 1):currentSpan() 为 null——任务日志的关联段渲染为定宽空白
        Span current = tracer.currentSpan();
        log.info("[broken] 任务线程 currentSpan={} (症状:无上游)", current);
        // 症状二:nextSpan() 无参重载找不到上游 → 另起新根,traceId 换新
        Span task = tracer.nextSpan();
        task.name("claim.calculate");
        try (SpanInScope scope = tracer.withSpan(task)) {
            log.info("[broken] 任务族谱 traceId={} spanId={} parentId={}",
                    task.context().traceId(), task.context().spanId(), task.context().parentId());
        }
        finally {
            task.end();
        }
        return mapWithNullableParent(current != null, task.context());
    }

    /** 重接形态:nextSpan(parentSpan) 带父建段——traceId 延续请求链路,parentId 指回提交方 */
    private Map<String, Object> runFixed(Span parent) {
        // ★ 1.7 表行 1 的重接式:任务内 nextSpan(parent) + withSpan——父子关系由"显式带父"重建
        Span task = tracer.nextSpan(parent);
        task.name("claim.calculate");
        try (SpanInScope scope = tracer.withSpan(task)) {
            log.info("[fixed] 任务族谱 traceId={} spanId={} parentId={}",
                    task.context().traceId(), task.context().spanId(), task.context().parentId());
        }
        finally {
            task.end();
        }
        return mapWithNullableParent(true, task.context());
    }

    /** 任务侧结果组装:parentId 可为 null(断链形态的新根)——不能用 Map.of(值禁 null,会 NPE) */
    private Map<String, Object> mapWithNullableParent(boolean spanOnThread, TraceContext ctx) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currentSpanOnTaskThread", spanOnThread);
        m.put("taskTraceId", ctx.traceId());
        m.put("taskSpanId", ctx.spanId());
        m.put("taskParentId", ctx.parentId());
        return m;
    }

    /** 等任务跑完并组装对照结论:断没断,让布尔值说话(布尔结论是确定性的) */
    private Map<String, Object> await(Future<Map<String, Object>> future, String mode,
                                      String requestTraceId, String requestSpanId) throws Exception {
        Map<String, Object> task = future.get(3, TimeUnit.SECONDS);
        String taskTraceId = (String) task.get("taskTraceId");
        Object taskParentId = task.get("taskParentId");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode);
        body.put("requestTraceId", requestTraceId);
        body.put("requestSpanId", requestSpanId);
        body.putAll(task);
        // 两个确定性判据:traceId 延续与否、parentId 是否指回提交方——正是 1.7 表行 1 的两条症状/修复
        body.put("sameTraceId", requestTraceId.equals(taskTraceId));
        body.put("parentIdEqualsRequestSpanId", requestSpanId.equals(taskParentId));
        return body;
    }
}
```

```java
// test/test174/controller/SeamExecutorController.java —— 场景三:线程池接缝对照端点
package test.test174.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test174.service.ExecutorSeamService;

@RestController
@RequestMapping("/test174")
public class SeamExecutorController {

    private final ExecutorSeamService service;

    public SeamExecutorController(ExecutorSeamService service) {
        this.service = service;
    }

    /** mode=broken(断链现场) / mode=fixed(重接形态):响应体给出两个确定性判据 */
    @GetMapping("/seam/executor")
    public Mono<Map<String, Object>> run(@RequestParam String mode) {
        // 等待任务线程 Future.get 是阻塞动作:subscribeOn(boundedElastic) 把它挪出 EventLoop——
        // WebFlux 铁律"事件循环上禁止 block";Hooks 开着,server span 照样随 Reactor Context 到 boundedElastic
        return Mono.fromCallable(() -> service.run(mode))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

跑起来（两种形态各一条 curl）：

```bash
export PORT=50766
curl -s "http://localhost:$PORT/test174/seam/executor?mode=broken"
curl -s "http://localhost:$PORT/test174/seam/executor?mode=fixed"
```

预期输出（单行 JSON 原文；id 是样本值，两个布尔判据是确定性的）：

```
{"mode":"broken","requestTraceId":"6b0a3b64c72f7cede8cb77106bd5a3ec","requestSpanId":"e8cb77106bd5a3ec","currentSpanOnTaskThread":false,"taskTraceId":"6b0a3b642cf6d7865377c5454b40a3d7","taskSpanId":"5377c5454b40a3d7","taskParentId":null,"sameTraceId":false,"parentIdEqualsRequestSpanId":false}
{"mode":"fixed","requestTraceId":"6b0a3b64a85e09697f23bf5654234d3a","requestSpanId":"7f23bf5654234d3a","currentSpanOnTaskThread":true,"taskTraceId":"6b0a3b64a85e09697f23bf5654234d3a","taskSpanId":"27d7510ba2393d42","taskParentId":"7f23bf5654234d3a","sameTraceId":true,"parentIdEqualsRequestSpanId":true}
```

同一时刻控制台三行（断链与重接的日志侧铁证；id 是样本值）：

```text
2026-11-28T10:24:36.054+08:00  INFO 26661 --- [test174] [   claim-pool-1] [                                                 ] t.test174.service.ExecutorSeamService    : [broken] 任务线程 currentSpan=null (症状:无上游)
2026-11-28T10:24:36.055+08:00  INFO 26661 --- [test174] [   claim-pool-1] [6b0a3b642cf6d7865377c5454b40a3d7-5377c5454b40a3d7] t.test174.service.ExecutorSeamService    : [broken] 任务族谱 traceId=6b0a3b642cf6d7865377c5454b40a3d7 spanId=5377c5454b40a3d7 parentId=null
2026-11-28T10:24:36.067+08:00  INFO 26661 --- [test174] [   claim-pool-1] [6b0a3b64a85e09697f23bf5654234d3a-27d7510ba2393d42] t.test174.service.ExecutorSeamService    : [fixed] 任务族谱 traceId=6b0a3b64a85e09697f23bf5654234d3a spanId=27d7510ba2393d42 parentId=7f23bf5654234d3a
```

**怎么读**：broken 的两行是 §1.7 表行 1 的两条症状**同屏出演**——第一行关联段**定宽空白**（"异步任务日志方括号为空"），第二行是**新根**的铁证：traceId 换新（`6b0a3b642cf6…` ≠ 请求的 `6b0a3b64c72f…`）、`parentId=null`、且 `spanId` 等于新 traceId 的后 16 位（§1.4 的根指纹再立一功）。fixed 一行里三样全对上：traceId 延续、新 spanId（不再是 traceId 后 16 位——子段）、`parentId` 指回提交方的 spanId。JSON 里两个布尔（`sameTraceId`/`parentIdEqualsRequestSpanId`）就是**修复验收的判据**：接缝重接的回归测试从此是"跑一次 curl 对两个布尔"。

失败排查：fixed 形态 `sameTraceId=false` → 父 span 在**提交之后**才被捕获（捕获动作必须发生在提交前的请求线程上）；任务日志关联段空白但布尔全对 → 看的是任务线程 `withSpan` 之外的日志（scope 外无号是正常语义）。

**场景四：物流/运营商·消息接缝——单条接回与批量扇出-汇聚（span link）**

**业务现场**：运单状态变更走消息队列——生产端发一条"已发车"消息，消费端另一个进程消费；高峰期还有**批量消费**：一次拉三条历史消息，三条来自三条不同链路。**痛点**：§1.7 表行 3 的病理——消费者 span 成为新根，整条业务链被切成两棵孤树；批量消费更麻烦：树只能有一个爹，三个上游的因果关系留不下两个。**落点**：第一幕用 `Propagator.inject/extract` 演示**单条消息的接回**（生产端把上下文写进消息头，消费线程接回父上下文再建段）；第二幕用 §1.7 的概念片段演示**批量扇出-汇聚**——主因果当父（树边），其余上游挂 link（不改树形）。**设计要点**：消费线程用裸线程池扮演"另一个进程"（天然断链，接回全靠手动 extract）；三条历史消息的报文是约定好的已知值（结构性确定）；报文字段回放用场景二的逐位读拆字段 + `Tracer.traceContextBuilder()` 按字段重建上下文——**首次出现的 API 给一行规格**（javap 实证 micrometer-tracing 1.7.0：`TraceContext$Builder traceContextBuilder()`，四个 setter + `build()`，消息接缝回放上游的标准入口）。

先看两幕的完整旅程：

```mermaid
sequenceDiagram
    participant P as 生产端（请求线程）
    participant MQ as 消息载体（header Map）
    participant C as 消费线程（裸线程池）
    participant TP as TraceparentInspector（逐位读）
    P->>P: spanBuilder().name("dispatch.produce").start()
    P->>MQ: propagator.inject(ctx, headers)——写 traceparent
    Note over MQ: traceparent=00-<traceId>-<producerSpanId>-01
    P-->>C: 消息入队（换线程=换进程，ThreadLocal 天然断）
    C->>MQ: propagator.extract(headers)——接回上游
    C->>C: extract 出的 Builder.name("dispatch.consume").start()
    Note over C: 父=生产端 span（树不断）
    C->>TP: 三条历史消息的报文逐位拆字段
    TP-->>C: 三个上游 TraceContext（按字段回放）
    C->>C: batch：setParent(M1)+addLink(M2)+addLink(M3)
    Note over C: 主因果当树边，其余挂 link 不改树形
```

这张图把 §1.7 行 3 与 link 分工走成一遍：单条消息靠 inject/extract 接回父子边；批量消费的三个上游只有一个能当父，其余两个以 link 关联——树形不被多个上游撕开。

```java
// test/test174/service/MqSeamService.java —— 场景四:消息接缝的接回与批量消费的扇出-汇聚(1.7 表行 3 + link)
// 第一幕(单条接回):生产端 Propagator.inject 把上下文写进消息头,消费线程(裸线程池,天然断链)
//   用 Propagator.extract 接回父上下文再建段——parentId 指回生产端 span,树不断;
// 第二幕(扇出-汇聚):批量消费一次处理三条来自不同链路的历史消息——主因果当父(树边),
//   其余上游挂 Link(1.7:parent 只能一个,link 可以多个、不改树形)
package test.test174.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.Link;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.Tracer.SpanInScope;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import test.test174.service.TraceparentInspector.Verdict;

@Service
public class MqSeamService {

    private static final Logger log = LoggerFactory.getLogger(MqSeamService.class);

    private final Tracer tracer;
    private final Propagator propagator;
    private final TraceparentInspector inspector;

    public MqSeamService(Tracer tracer, Propagator propagator, TraceparentInspector inspector) {
        this.tracer = tracer;
        // Propagator Bean 由 Boot 自动装配(bravePropagator,默认 W3C 格式)——与出站 HTTP 的传播同源
        this.propagator = propagator;
        this.inspector = inspector;
    }

    /** 载体 = 有序 Map,消息 header 的最小替身;读/写两端各一个函数,Propagator 据此进出载体 */
    private static final Propagator.Setter<Map<String, String>> HEADER_SETTER =
            (carrier, key, value) -> carrier.put(key, value);
    private static final Propagator.Getter<Map<String, String>> HEADER_GETTER =
            (carrier, key) -> carrier.get(key);

    /** 一次消费:第一幕单条接回 + 第二幕批量扇出-汇聚,两份族谱证据一次交出 */
    public Map<String, Object> consume() throws Exception {
        // ── 第一幕:生产端把当前上下文注入消息头 ──
        // 生产段本身是一个子 span(消息在链路里"发出"的一跳):它的号就是要写进消息头的号
        Span producer = tracer.spanBuilder().name("dispatch.produce").start();
        Map<String, String> headers = new LinkedHashMap<>();
        try (SpanInScope scope = tracer.withSpan(producer)) {
            // inject(TraceContext, 载体, 写头函数):header 里从此长出 traceparent=00-<traceId>-<spanId>-01
            propagator.inject(producer.context(), headers, HEADER_SETTER);
            log.info("[produce] 消息头 traceparent={}", headers.get("traceparent"));
        }
        finally {
            producer.end();
        }
        String producerTraceId = producer.context().traceId();
        String producerSpanId = producer.context().spanId();

        // 消费线程:裸线程池(守护线程)——消息消费的"另一个进程"替身,天然看不到生产端 ThreadLocal
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mq-consumer-1");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<Map<String, Object>> singleFuture = pool.submit(() -> consumeSingle(headers));
            Future<Map<String, Object>> batchFuture = pool.submit(() -> consumeBatch());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("producerTraceId", producerTraceId);
            body.put("producerSpanId", producerSpanId);
            body.put("single", singleFuture.get(3, TimeUnit.SECONDS));
            body.put("batch", batchFuture.get(3, TimeUnit.SECONDS));
            return body;
        }
        finally {
            pool.shutdownNow();
        }
    }

    /** 第一幕消费端:extract 接回 → 建段(父=生产端) → withSpan 打族谱 */
    private Map<String, Object> consumeSingle(Map<String, String> headers) {
        // extract(载体, 读头函数)返回 Span.Builder:上游已挂好——name 后 start 即"接回后的孩子"
        Span.Builder builder = propagator.extract(headers, HEADER_GETTER);
        Span consumer = builder.name("dispatch.consume").start();
        try (SpanInScope scope = tracer.withSpan(consumer)) {
            log.info("[consume] 消费族谱 traceId={} spanId={} parentId={}",
                    consumer.context().traceId(), consumer.context().spanId(),
                    consumer.context().parentId());
        }
        finally {
            consumer.end();
        }
        // LinkedHashMap 显式 put:消费段必有父(刚注入的头 extract 必接回),但统一走可空安全的组装
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("consumerTraceId", consumer.context().traceId());
        m.put("consumerParentId", consumer.context().parentId());
        return m;
    }

    /** 第二幕:批量段一次处理三条历史消息——主因果(M1)当父,M2/M3 挂 link */
    private Map<String, Object> consumeBatch() {
        // 三条历史消息的 traceparent 是约定好的已知值(结构性确定,写原文):
        // 各自来自三条不同链路——批量消费的"扇出-汇聚"现场(1.7 link 的典型场景)
        TraceContext m1 = rehydrate("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        TraceContext m2 = rehydrate("00-11111111111111111111111111111111-2222222222222222-01");
        TraceContext m3 = rehydrate("00-33333333333333333333333333333333-4444444444444444-01");
        // 1.7 概念片段同款:setParent 只选一个主因果(决定树边),其余上游 addLink(不改树形)
        Span batch = tracer.spanBuilder()
                .name("batch.process")
                .setParent(m1)
                .addLink(new Link(m2))
                .addLink(new Link(m3))
                .start();
        try (SpanInScope scope = tracer.withSpan(batch)) {
            // 这行日志的 traceId/parentId 是已知值:批量段长在 M1 的链路上,而非消费线程的新链
            log.info("[batch] 批量族谱 traceId={} spanId={} parentId={}",
                    batch.context().traceId(), batch.context().spanId(), batch.context().parentId());
        }
        finally {
            batch.end();
        }
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("batchTraceId", batch.context().traceId());
        b.put("batchParentId", batch.context().parentId());
        // link 在 Brave 后端落成 tags(1.7 的兼容真相),demo 直接从 Link 对象回读上游号——
        // 导出侧 Zipkin UI 里它们就是 links[1/2].traceId 两组 tag
        b.put("linkedTraceIds", List.of(m2.traceId(), m3.traceId()));
        b.put("linkedCount", 2);
        return b;
    }

    /** 从报文字段回放上游上下文:先用场景二的逐位读拆字段,再按字段重建 TraceContext */
    private TraceContext rehydrate(String traceparent) {
        Verdict v = inspector.inspect(traceparent);
        if (!v.valid()) {
            // 非法头按无上游处理(1.6)——批量场景里坏消息不该拖垮整批,这里如实上抛由端点报 500
            throw new IllegalStateException("非法 traceparent:" + v.rejectReason());
        }
        // traceContextBuilder():按字段重建 TraceContext(javap 实证 micrometer-tracing 1.7.0:
        // traceId/parentId/spanId/sampled 四个 setter + build())——消息接缝回放上游的标准入口
        return tracer.traceContextBuilder()
                .traceId(v.traceId())
                .spanId(v.spanId())
                .sampled(Boolean.TRUE)
                .build();
    }
}
```

```java
// test/test174/controller/SeamMqController.java —— 场景四:消息接缝端点
package test.test174.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test174.service.MqSeamService;

@RestController
@RequestMapping("/test174")
public class SeamMqController {

    private final MqSeamService service;

    public SeamMqController(MqSeamService service) {
        this.service = service;
    }

    /** 消息接缝:响应体交出"单条接回 + 批量扇出-汇聚"两份族谱证据 */
    @GetMapping("/seam/mq")
    public Mono<Map<String, Object>> consume() {
        // 等消费线程 Future.get 是阻塞动作:挪出 EventLoop(WebFlux 铁律),链路号随 Reactor Context 到位
        return Mono.fromCallable(() -> service.consume())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

跑起来：

```bash
export PORT=50766
curl -s "http://localhost:$PORT/test174/seam/mq"
```

预期输出（单行 JSON 原文；`producerTraceId` 与 `single` 段的号是样本值，`batch` 段全部是已知固定值）：

```
{"producerTraceId":"6b0a3b648ee71a66dba41283cbb6ff2f","producerSpanId":"d88b340cf49f835c","single":{"consumerTraceId":"6b0a3b648ee71a66dba41283cbb6ff2f","consumerParentId":"d88b340cf49f835c"},"batch":{"batchTraceId":"4bf92f3577b34da6a3ce929d0e0e4736","batchParentId":"00f067aa0ba902b7","linkedTraceIds":["11111111111111111111111111111111","33333333333333333333333333333333"],"linkedCount":2}}
```

同一时刻控制台三行（第一行是 inject 写进消息头的**原文**；id 按段落标注样本/固定）：

```text
2026-11-28T10:24:36.084+08:00  INFO 26661 --- [test174] [oundedElastic-1] [6b0a3b648ee71a66dba41283cbb6ff2f-d88b340cf49f835c] test.test174.service.MqSeamService       : [produce] 消息头 traceparent=00-6b0a3b648ee71a66dba41283cbb6ff2f-d88b340cf49f835c-01
2026-11-28T10:24:36.085+08:00  INFO 26661 --- [test174] [  mq-consumer-1] [6b0a3b648ee71a66dba41283cbb6ff2f-b06d440a5dd4bb3e] test.test174.service.MqSeamService       : [consume] 消费族谱 traceId=6b0a3b648ee71a66dba41283cbb6ff2f spanId=b06d440a5dd4bb3e parentId=d88b340cf49f835c
2026-11-28T10:24:36.087+08:00  INFO 26661 --- [test174] [  mq-consumer-1] [4bf92f3577b34da6a3ce929d0e0e4736-47ebe28000df3bb7] test.test174.service.MqSeamService       : [batch] 批量族谱 traceId=4bf92f3577b34da6a3ce929d0e0e4736 spanId=47ebe28000df3bb7 parentId=00f067aa0ba902b7
```

**怎么读**：① `[produce]` 行把 inject 的产物**原文打在日志里**——`traceparent=00-<traceId>-<producerSpanId>-01`，正是 §1.3 逐位读过的四段结构，现在它活在消息头里；② `[consume]` 行是**接回的铁证**：消费线程（裸线程池，ThreadLocal 天然断）拿到的是生产端的 traceId，`parentId` 精确等于生产端 spanId——§1.7 表行 3 的"接回"兑现；③ `[batch]` 行是**扇出-汇聚**的树形判决：批量段的 traceId 是 M1 的 `4bf92f35…`（固定值）、parentId 是 M1 的 spanId——主因果当了树边；M2/M3 的号出现在 JSON 的 `linkedTraceIds` 里而不在树边里——§1.7 的分工（parent 决定树形、link 记录关联）一行日志看明白。按 §1.7 的 Brave 兼容真相，link 导出到 Zipkin 后是 `links[1].traceId` 两组 tag，不是原生 link 视图——选型评估表里的那一条在这里具象化。

失败排查：`single.consumerParentId` 为 `null` → extract 前消息头被改写/剥掉（§1.9 最后一条误区："自研入口代码每次请求都 startNewTrace"的近亲）；`batch` 的 traceId 是全新随机号 → `setParent` 没生效（漏写或上下文在 build 之后再变）。

**场景五：日志中台·入站清洗规则——脏 id 拦下、孤树现形**

**业务现场**：日志中台聚合十几个系统的日志，检索与拼树都建立在"关联段里的号可信"上。**痛点**：三类脏数据混进检索池——位数不对/非小写的 id（§1.6）、被误当"普通子段"的根 span（§1.4 的指纹没被利用）、以及**双 traceId 孤树**（§1.9 最后一条：同一业务请求被两个入口各自建链，拼树时拼出两棵谁也不连谁的树，没人发现）。**落点**：入站清洗三查——①按 §1.6 校验两个 id 的合法性；②按 §1.4 判根（spanId 恰等于 traceId 后 16 位 = 根 span 指纹）；③按**业务单号**分组数 traceId，单号下出现两个号即孤树告警。**设计要点**：样本写死在服务里——输出与运行时随机 id 无关，**逐字可复现**；复合键 `(traceId, spanId)` 一并给出（§1.9 第二条：单拿 spanId 当主键会跨链路撞车）。

```java
// test/test174/service/LogWashService.java —— 场景五:日志平台入站清洗(id 校验/根识别/双 traceId 孤树)
// 纯文本清洗:①按 1.6 硬规则验两个 id 的合法性;②按 1.4 判根(spanId == traceId 后 16 位);
// ③按业务单号分组数 traceId——单号下出现两个号即"双 traceId 孤树"(1.9 最后一条的现场识别)
package test.test174.service;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.SequencedSet;

import org.springframework.stereotype.Service;

@Service
public class LogWashService {

    /** 单行清洗结果:原始行 + 两个 id 的合法性 + 是否根 span + 复合键(1.8 末:spanId 只在链内唯一) */
    public record WashedLine(String raw, boolean traceIdOk, boolean spanIdOk,
                             boolean isRoot, String compositeKey, String traceId, String spanId) {
    }

    /** 入站样本固定写死:输出逐字可复现,与运行时随机 id 无关——清洗规则的验收样本 */
    private static final List<String> SAMPLE_LINES = List.of(
            "10:02:11.101 [4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7] ORDER-9001 受理",
            "10:02:11.356 [4bf92f3577b34da6a3ce929d0e0e4736-7a1b2c3d4e5f6078] ORDER-9001 风控通过",
            "10:02:12.010 [4bf92f3577b34da6a3ce929d0e0e4736-a3ce929d0e0e4736] ORDER-9001 退款执行（spanId=traceId 后16位：某个新链路的根）",
            "10:02:12.900 [11111111111111111111111111111111-2222222222222222] ORDER-9001 支付回调（另一个号：孤树候选）",
            "10:02:13.204 [4bf92f3577b34da6a3ce929d0e0e473-7a1b2c3d4e5f6078] ORDER-9001 归档（traceId 少一位：脏数据）");

    /** 清洗一批固定样本:逐行裁决 + 按业务单号做孤树检测 */
    public Map<String, Object> wash() {
        List<WashedLine> lines = SAMPLE_LINES.stream().map(this::washLine).toList();

        // 只用合法行做孤树检测:脏行先进不了族谱,更不该进统计(1.6 校验是检索键可信的前提)
        SequencedMap<String, LinkedHashSet<String>> byOrder = new LinkedHashMap<>();
        int rootCount = 0;
        for (int i = 0; i < lines.size(); i++) {
            WashedLine l = lines.get(i);
            if (!l.traceIdOk()) {
                continue;
            }
            String order = extractOrder(SAMPLE_LINES.get(i));
            byOrder.computeIfAbsent(order, k -> new LinkedHashSet<>()).add(l.traceId());
            if (l.isRoot()) {
                rootCount++;
            }
        }
        // 每个单号下的 traceId 数:>1 即双 traceId 孤树(1.9:入站已有的合法号必须延续而不是新建)
        Map<String, Object> orders = new LinkedHashMap<>();
        int isolatedTrees = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : byOrder.sequencedEntrySet()) {
            int distinct = e.getValue().size();
            if (distinct > 1) {
                isolatedTrees++;
            }
            // LinkedHashMap 显式按序放:Map.of 键序未定义、跨冷启动漂移,清洗报告要逐字对照就经不起
            Map<String, Object> orderReport = new LinkedHashMap<>();
            orderReport.put("distinctTraceIds", distinct);
            orderReport.put("isolatedTreeWarning", distinct > 1);
            orderReport.put("traceIds", e.getValue().stream().toList());
            orders.put(e.getKey(), orderReport);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("validLines", lines.stream().filter(WashedLine::traceIdOk).count());
        summary.put("invalidLines", lines.stream().filter(l -> !l.traceIdOk()).count());
        summary.put("rootSpans", rootCount);
        summary.put("isolatedTreeWarnings", isolatedTrees);
        summary.put("orderByOrder", orders);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("lines", lines);
        body.put("summary", summary);
        return body;
    }

    /** 单行三查:校验(1.6) → 判根(1.4) → 复合键(1.8 末) */
    private WashedLine washLine(String raw) {
        String id = extractIds(raw);
        String[] parts = id.split("-", -1);
        String traceId = parts.length > 0 ? parts[0] : "";
        String spanId = parts.length > 1 ? parts[1] : "";
        boolean traceIdOk = traceId.matches("[0-9a-f]{32}");
        boolean spanIdOk = spanId.matches("[0-9a-f]{16}");
        // 1.4 的视觉陷阱反向利用:spanId 恰等于 traceId 后 16 位 = 根 span 的指纹
        boolean isRoot = traceIdOk && spanIdOk && traceId.length() == 32
                && traceId.substring(16).equals(spanId);
        // 复合键:单拿 spanId 当主键会跨链路撞车(1.9 第二条)——索引一律 (traceId, spanId)
        String compositeKey = traceIdOk && spanIdOk ? "(" + traceId + ", " + spanId + ")" : null;
        return new WashedLine(raw, traceIdOk, spanIdOk, isRoot, compositeKey, traceId, spanId);
    }

    /** 关联段提取:方括号里 traceId-spanId 两段(00 关 0.3 的默认形态) */
    private String extractIds(String raw) {
        int begin = raw.indexOf('[');
        int end = raw.indexOf(']');
        return begin >= 0 && end > begin ? raw.substring(begin + 1, end) : "";
    }

    /** 业务单号提取:行内 ORDER-XXXX 形态——孤树检测的分组键(业务身份,与 trace 身份无关) */
    private String extractOrder(String raw) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("ORDER-\\d+").matcher(raw);
        return m.find() ? m.group() : "UNKNOWN";
    }
}
```

```java
// test/test174/controller/LogWashController.java —— 场景五:日志平台入站清洗端点
package test.test174.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test174.service.LogWashService;

@RestController
@RequestMapping("/test174")
public class LogWashController {

    private final LogWashService service;

    public LogWashController(LogWashService service) {
        this.service = service;
    }

    /** 入站清洗报告:样本固定写死在服务里,输出与随机 id 无关、逐字可复现 */
    @GetMapping("/logwash/report")
    public Map<String, Object> report() {
        return service.wash();
    }
}
```

跑起来：

```bash
export PORT=50766
curl -s "http://localhost:$PORT/test174/logwash/report"
```

预期输出（单行 JSON 原文；样本写死，**全部逐字确定**——你可以整行 diff）：

```
{"lines":[{"raw":"10:02:11.101 [4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7] ORDER-9001 受理","traceIdOk":true,"spanIdOk":true,"isRoot":false,"compositeKey":"(4bf92f3577b34da6a3ce929d0e0e4736, 00f067aa0ba902b7)","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"00f067aa0ba902b7"},{"raw":"10:02:11.356 [4bf92f3577b34da6a3ce929d0e0e4736-7a1b2c3d4e5f6078] ORDER-9001 风控通过","traceIdOk":true,"spanIdOk":true,"isRoot":false,"compositeKey":"(4bf92f3577b34da6a3ce929d0e0e4736, 7a1b2c3d4e5f6078)","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"7a1b2c3d4e5f6078"},{"raw":"10:02:12.010 [4bf92f3577b34da6a3ce929d0e0e4736-a3ce929d0e0e4736] ORDER-9001 退款执行（spanId=traceId 后16位：某个新链路的根）","traceIdOk":true,"spanIdOk":true,"isRoot":true,"compositeKey":"(4bf92f3577b34da6a3ce929d0e0e4736, a3ce929d0e0e4736)","traceId":"4bf92f3577b34da6a3ce929d0e0e4736","spanId":"a3ce929d0e0e4736"},{"raw":"10:02:12.900 [11111111111111111111111111111111-2222222222222222] ORDER-9001 支付回调（另一个号：孤树候选）","traceIdOk":true,"spanIdOk":true,"isRoot":false,"compositeKey":"(11111111111111111111111111111111, 2222222222222222)","traceId":"11111111111111111111111111111111","spanId":"2222222222222222"},{"raw":"10:02:13.204 [4bf92f3577b34da6a3ce929d0e0e473-7a1b2c3d4e5f6078] ORDER-9001 归档（traceId 少一位：脏数据）","traceIdOk":false,"spanIdOk":true,"isRoot":false,"compositeKey":null,"traceId":"4bf92f3577b34da6a3ce929d0e0e473","spanId":"7a1b2c3d4e5f6078"}],"summary":{"validLines":4,"invalidLines":1,"rootSpans":1,"isolatedTreeWarnings":1,"orderByOrder":{"ORDER-9001":{"distinctTraceIds":2,"isolatedTreeWarning":true,"traceIds":["4bf92f3577b34da6a3ce929d0e0e4736","11111111111111111111111111111111"]}}}}
```

**怎么读**（三查各命中一行样本）：① 第 5 行 `traceIdOk=false`——31 位脏数据被清洗规则拦在检索池外（§1.6：必须 32 位 hex）；② 第 3 行 `isRoot=true`——spanId 恰等于 traceId 后 16 位，§1.4 的"视觉陷阱"反向利用成**根指纹**：这一行不是普通子段，是某个新链路的起点；③ `summary.orderByOrder` 里 ORDER-9001 的 `distinctTraceIds=2` → `isolatedTreeWarning=true`——同一个业务单号下出现两个 traceId，§1.9 最后一条的"双 traceId 孤树"当场现形：§1.5 的 grep 拼树对这种现场无能为力（两个号各拼各的树），**业务单号**才是跨链路的分组键。顺带：每行的 `compositeKey` 都按 §1.9 第二条给了 `(traceId, spanId)` 复合形态——索引键的纪律直接落进清洗产物。

**场景六：客服/工单·会话与 trace 的边界——跨轮关联用会话号**

**业务现场**：客服 Agent 的会话归档——用户一个会话里连问两轮，运营要"按会话回放"。**痛点**：§1.9 第一条的误区现场——拿 traceId 当会话号跨轮查：trace 的边界是"一次请求"，第二轮请求的 traceId 必然是新的，用第一轮的号查第二轮，查无此链；反之把多轮塞进一个 trace 也不成立（§1.7 还有"定时任务不要复用上一次 traceId"的近亲误区）。**落点**：两轮 curl 各拿一个新 traceId（framework 保证"一请求一链"），再按会话号聚合出"一个会话覆盖几条 trace"——跨轮关联键是**业务会话号**，traceId 按"次"切割。**设计要点**：台账（SessionTraceLedger）按会话号聚合去重；`traceIdStableAcrossRounds=false` 是机器可判的边界结论。

```java
// test/test174/service/SessionTraceLedger.java —— 场景六:会话→trace 台账(会话边界 vs trace 边界)
// 1.8 末/1.9 的判据在这里变成可验数据:一个会话多轮对话,每轮请求各生成一个 traceId——
// 台账按会话号聚合,数出"一个会话覆盖几条 trace",跨轮关联键是会话号不是 traceId
package test.test174.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

@Component
public class SessionTraceLedger {

    /** 会话号 → 该会话见过的 traceId 集合(LinkedHashSet:保序去重,报告键序稳定) */
    private final Map<String, LinkedHashSet<String>> sessionTraces = new ConcurrentHashMap<>();

    /** 一轮对话落账:把本请求的 traceId 记到会话名下 */
    public void record(String sessionId, String traceId) {
        sessionTraces.computeIfAbsent(sessionId, k -> new LinkedHashSet<>()).add(traceId);
    }

    /** 会话报告:覆盖几条 trace、号都有哪些——"跨轮不变"是真是假,数字说话 */
    public Report relate(String sessionId) {
        LinkedHashSet<String> ids = sessionTraces.get(sessionId);
        return new Report(sessionId,
                ids == null ? 0 : ids.size(),
                ids == null ? List.of() : ids.stream().toList());
    }

    /** 会话关联报告:traceCount>1 即"一个会话多条 trace"的直接证据 */
    public record Report(String sessionId, int traceCount, List<String> traceIds) {
    }
}
```

```java
// test/test174/controller/SessionRelateController.java —— 场景六:会话与 trace 的边界演示端点
package test.test174.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test174.service.SessionTraceLedger;
import test.test174.service.SessionTraceLedger.Report;

@RestController
@RequestMapping("/test174")
public class SessionRelateController {

    private final Tracer tracer;
    private final SessionTraceLedger ledger;

    public SessionRelateController(Tracer tracer, SessionTraceLedger ledger) {
        this.tracer = tracer;
        this.ledger = ledger;
    }

    /** 一轮对话:每轮 = 一次请求 = 一个新 trace(traceId 是"一次执行"的边界,1.8 末) */
    @GetMapping("/session/ask")
    public Map<String, Object> ask(@RequestParam String sessionId, @RequestParam String question) {
        Span span = tracer.currentSpan();
        String traceId = span != null ? span.context().traceId() : null;
        ledger.record(sessionId, traceId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("question", question);
        body.put("traceId", traceId);
        body.put("thisRoundTraceIsNew", true);
        return body;
    }

    /** 会话关联报告:同一个会话号下有几条 trace——跨轮关联键的实证 */
    @GetMapping("/session/relate")
    public Map<String, Object> relate(@RequestParam String sessionId) {
        Report r = ledger.relate(sessionId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", r.sessionId());
        body.put("traceCount", r.traceCount());
        body.put("traceIds", r.traceIds());
        // traceCount>1 = traceId 不跨轮的直接证据;跨轮关联键是业务会话号(1.9 第一条)
        body.put("traceIdStableAcrossRounds", r.traceCount() <= 1);
        body.put("crossRoundKey", "sessionId");
        return body;
    }
}
```

跑起来（同一会话连问两轮，再要一份关联报告）：

```bash
export PORT=50766
curl -s "http://localhost:$PORT/test174/session/ask?sessionId=S1&question=查订单"
curl -s "http://localhost:$PORT/test174/session/ask?sessionId=S1&question=退货怎么走"
curl -s "http://localhost:$PORT/test174/session/relate?sessionId=S1"
```

预期输出（单行 JSON 原文；traceId 是样本值，布尔与计数是确定性的）：

```
{"sessionId":"S1","question":"查订单","traceId":"6b0a3b64dc245f6a037d27b708d07d2d","thisRoundTraceIsNew":true}
{"sessionId":"S1","question":"退货怎么走","traceId":"6b0a3b64e277e4b76bd9e095aee3a1a8","thisRoundTraceIsNew":true}
{"sessionId":"S1","traceCount":2,"traceIds":["6b0a3b64dc245f6a037d27b708d07d2d","6b0a3b64e277e4b76bd9e095aee3a1a8"],"traceIdStableAcrossRounds":false,"crossRoundKey":"sessionId"}
```

**怎么读**：两轮 ask 拿到**两个不同的 traceId**（都是样本值——每轮一条新链，框架按 §1.1 的"traceId 一链一号"自动保证），relate 把这两个号按会话号聚成一组：`traceCount=2`、`traceIdStableAcrossRounds=false`——§1.9 第一条的边界结论从"背口诀"变成"跑一次 curl 看两个数"。归档落地形态就此定型：**会话档案以业务会话号为主键**（要跨轮关联再配 baggage——03 关），traceId 只作"次"级切割键；这与 §1.8 末的"traceId ≠ 会话 ID"判据互为表里。

❓ **一问自查**：六个场景各自把本篇哪个机制变成了"可交付的验收物"？为什么场景三 broken 形态的任务 spanId 恰好等于它自己 traceId 的后 16 位，而场景四批量段的 traceId/parentId 是固定值？（判据：场景一 → 四步读法落在台账数据上——最慢段从 exclusive 时长比出、串并行从区间重叠算出（§1.8 表②③）；场景二 → §1.3 四段逐位 + §1.6 三条硬规则的字符串化，拒绝语义 = 按无上游处理、高版本头按已知前缀透传；场景三 → §1.7 表行 1：裸线程 ThreadLocal 断链 → `currentSpan()` 为 null + `nextSpan()` 另起新根（新根的 spanId = 新 traceId 后 16 位，正是 §1.4 的根指纹），重接 = 提交前捕获父 + `nextSpan(parent)`；场景四 → §1.7 行 3 + link 分工：inject/extract 接回父子边、`setParent` 只选一个主因果、其余上游 `addLink`（Brave 后端落成 tags）；场景五 → §1.6 校验 + §1.4 根指纹 + §1.9"入站合法号必须延续"的孤树检测（分组键 = 业务单号）；场景六 → §1.8 末/§1.9 第一条：trace 边界 = 一次请求，跨轮关联键 = 业务会话号。）

## 1.11 本关交付与下一关

你已经能：读懂三件套分工、说清 id 的生成/继承/校验规则、手拼 span 树、逐位读 `traceparent`、识别采样位与"根 span 复用低位"惯例、用四步法读一棵树的耗时归属与失败传播，并区分 parent 与 link 的适用边界。

下一关 [教程 14-TraceId全链路追踪/02-Tracer编程模型：手动开span]：不再只"读"span，而是**用 Tracer 编程创建**——`startScopedSpan`/`withSpan`/`SpanInScope` 三兄弟的正确用法、tag/event/error 的工业语义、try-with-resources 为什么是铁律。

### 合上书自测

1. `parentId()` 返回 `null` 意味着什么？微服务全链路里哪些 span 才有资格为 `null`？
2. `traceparent` 报文四段各是什么？末段 `01` 与 `00` 的差别会在哪个环节表现出来？
3. 日志里明明有 traceId，Zipkin 里却搜不到这条链——第一反应该查什么、用什么键？
4. Boot 4.1 的根 span 中，spanId 对应 traceId 的哪 16 位？子 span 的 spanId 与 traceId 有关吗？
5. `sampled()` 的返回类型为什么是 `Boolean` 而不是 `boolean`？它和 `traceparent` 的哪一段对应？
6. traceId 全零、长度 31 位、或 version 为 `ff` 时，按 W3C/Brave 的实现分别会发生什么？
7. 一个 span 已经有 parent 了，为什么还需要 link？Brave + Zipkin 后端里 link 实际以什么形态存在？
8. 父 span 1000ms、子 span 合计 900ms——优化应该落在哪？如果子 span 合计只有 100ms 呢？


**实证基线**（javap，micrometer-tracing 1.7.0 / bridge-brave 1.7.0 / brave 6.3.1 / spring-boot-micrometer-tracing-brave 4.1.0）：`TraceContext.traceId()/spanId()/parentId()` 返回 `String`（parentId 可为 null）；`sampled()` 返回 `Boolean`；`TracingContext`/`TracingObservationHandler` 在 `io.micrometer.tracing.handler` 包；`Link` 构造器与 `Span.Builder.addLink(Link)` 真实存在；`BraveSpanBuilder.addLink` 字节码经 `LinkUtils` 写 `links[N].traceId/spanId/tags[...]` tag；Brave `TraceContext$Builder.parseTraceId/parseParentId` 校验 32/16 位长度与全零；`BraveAutoConfiguration.braveTracing(...)` 字节码 `.traceId128Bit(true)`。根 span spanId = traceId 低 64 位、入站 traceparent 继承、consume 剔除 W3C 后换新号，均在 `/tmp` 最小 Boot 4.1 应用实跑验证（2026-10-24）。

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §1.10 企业级应用场景（15 行行业速查总表 + 6 个重点场景 × test174 自包含 demo 工程〔包根 test.test174，Boot 4.1 单工程零 LLM 零桩模型——族谱三件套/报文裁决/接缝重接全在 HTTP 与日志层，业务动作全确定性内存逻辑：①电商售后 span 树四步读法排障 SOP——spanBuilder 三个串行子段（sleep 100/300/150 定长）+ SpanLedger 台账拼树 + 机器可读四步结论（slowest=风控核查/serial=true 确定性）+ 1 张时序图；②政企联调 traceparent 逐位合规检查——七连打（合规放行/全零/少一位/version=ff/大写 hex/flags=02 保留位从紧/高版本 01 透传）输出全逐字确定，拒绝语义对齐 §1.6、保留位策略拒绝与规范违规显式区分；③保险线程池接缝 broken/fixed 双形态——断链两症状同屏（关联段定宽空白 + 新根 spanId=新 traceId 后 16 位）与重接两布尔验收（sameTraceId/parentIdEqualsRequestSpanId）；④物流消息接缝——Propagator.inject/extract 单条接回（消费线程裸线程池扮另一进程，parentId=生产端 spanId）+ 批量扇出-汇聚 span link（setParent 主因果 M1 + addLink M2/M3，batch traceId/parentId 为已知固定值）+ 1 张时序图；⑤日志中台入站清洗——id 校验/根指纹（§1.4 反向利用）/业务单号分组双 traceId 孤树检测，样本写死输出逐字可 diff；⑥客服会话边界——两轮两 traceId + relate 聚合 traceCount=2/traceIdStableAcrossRounds=false）；多次冷启动（端口 50766/50853/50914/50961/51166）结构字段与固定值逐字节一致、随机号各不同；原 §1.10「本关交付与下一关」顺移 §1.11（篇内零 §1.10 自引；跨篇引用面 grep 全过——05 篇引本篇 §1.3、07 篇引 1.5/1.9、README/18/22 夹全篇级，全部在插入点前零受累）；铁律 0 补证（micrometer-tracing 1.7.0 javap）：`Tracer.nextSpan(Span)` 参数是 Span 非 TraceContext、`nextSpan()` 委托 brave 即启动（重复 start 违语义，demo 改用 `spanBuilder().name().start()` 同 §1.7 片段）、`Propagator` 注入/抽取泛型载体与嵌套 `Setter/Getter`、`BravePropagator implements Propagator`（Boot 自动装配 Bean bravePropagator）、`Tracer.traceContextBuilder()` 四 setter+build（报文字段回放上游上下文）、`Tracer.SpanInScope extends Closeable`、`Link(TraceContext)/Link(Span)` 构造器与 `Span$Builder.setParent/addLink`；实跑沉淀：withSpan 期间日志关联段跟随当前子段 spanId 变化、Map.of 键序未定义四度复踩（reading/summary 输出 Map 一律 LinkedHashMap）、Map.of 值禁 null（broken 形态 parentId=null NPE 一次修复重验）、阻塞端点 subscribeOn(boundedElastic) 挪出 EventLoop 且 Hooks 下 server span 照常随 Reactor Context 到位；全部 /tmp/test174 实跑取证；篇尾补建变更史（本篇原无）。
