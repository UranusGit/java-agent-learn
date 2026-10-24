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

## 1.10 本关交付与下一关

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
