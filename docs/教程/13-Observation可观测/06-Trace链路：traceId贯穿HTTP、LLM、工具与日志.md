# Trace 链路：traceId 贯穿 HTTP、LLM、工具与日志

> **定位**：你判断得对——Trace 与 Observation **天生一体**：Micrometer Tracing 就是一组特殊的 `ObservationHandler`（`TracingObservationHandler`），观测事件流转为 span 并织成链路。这一关引入 tracing bridge，让一次巡检请求拥有同一 `traceId`，并让日志带上看得见的 traceId——"报警时从日志一行定位全链路"正是工业运维的刚需。
>
> **前置阅读**：[教程 00-Agent基础与核心/01-Spring-AI框架入门]。


## 6.1 Trace 与 Observation 的关系（先破除神秘感）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    R["ObservationRegistry"] --> H1["ObservationContextHandler<br/>→ console"]
    R --> H2["AgentEventCollector<br/>→ 事件流/前端"]
    R --> H3["TracingObservationHandler<br/>（micrometer-tracing 提供）<br/>→ TraceContext入栈/span树"]
    H3 --> BR["TracingBridge(Brave/OTel)<br/>→ exporter(Zipkin/OTLP)"]
    H3 --> MDC["日志 MDC<br/>traceId/spanId 自动进日志"]
```

核心认知：**你不需要"再学一套 Trace API"**——02 关那套 Registry/Handler 机制就是 Trace 的载具。引入 `micrometer-tracing-bridge-brave` 后，自动装配把 tracing Handler 挂进 Registry，既有的一切（事件流、Convention、Filter）原样工作，只是多了一条"span 树"输出。

→ 桥接引入的**完整讲解以 06 夹为正本**：Boot 4 模块拆分辨析、TracingObservationHandler 把观测 start/stop 翻译为 span 入栈/出栈并把 traceId 写进 MDC 的原理、"零配置日志长出 traceId"的机制，见 [教程 14-TraceId全链路追踪/00-最小闭环：日志里长出traceId §0.2-0.4]；本关只讲 05 夹主线的 Observation 侧增量。

WebFlux 关键一环：跨线程的 Reactor 链要开启上下文自动传播（06.3）。

## 6.2 依赖与配置

**tracing 桥接依赖**：让 traceId 贯穿的桥接坐标——`micrometer-tracing-bridge-brave`（提供 Tracer/Span 的 Brave 实现）+ Boot 4 拆出的自动装配模块 `spring-boot-micrometer-tracing-brave`（**缺一不可**：只加前者能编译，但自动装配不在，运行全无效果）——完整依赖表与逐条辨析以 06 夹正本为准，不再重印 → 见 [教程 14-TraceId全链路追踪/00-最小闭环：日志里长出traceId §0.2]（坐标经本地仓库 BOM 实证：Boot 4.1.0 管理 micrometer-tracing-bom 1.7.0 / brave 6.3.1 / zipkin-reporter-bom 3.5.3，jar 版本一律交 BOM）。

> **需在 pom.xml 中添加依赖**（demo01 的 pom 无 profile 机制，直接加到 `<dependencies>` 内，与 actuator 等依赖同级；加上正本两坐标，本关合计四个坐标）：

```xml
<!-- ③ Zipkin 上报：span 从 Brave 桥发往 Zipkin Server（正本两坐标之外的本关增量——本关要查 Zipkin UI 的 span 树） -->
<dependency>
    <groupId>io.zipkin.reporter2</groupId>
    <artifactId>zipkin-reporter-brave</artifactId>
</dependency>
<!-- ④ 零额外依赖的 HTTP 上报通道（坐标经 zipkin-reporter-bom 3.5.3 实证管理；不上报后端时 ③④ 都可省） -->
<dependency>
    <groupId>io.zipkin.reporter2</groupId>
    <artifactId>zipkin-sender-urlconnection</artifactId>
</dependency>
```

（OTel 桥 `micrometer-tracing-bridge-otel` 同理可选——工业里若已定 OTel 栈就整套换 OTel，别混用两套 bridge。）

```yaml
# application-demo01.yaml 追加（业务配置统一进 demo01 profile 文件，application.yaml 只留 .env import 与 profiles.active）
management:
  tracing:
    sampling:
      probability: 1.0        # demo 全采样；生产 0.05~0.2
    export:                   # ★ zipkin 四键挂 export 下（3.2.0 起旧键 management.zipkin.tracing.* error 级废弃，4.1.0 旧键不再绑定、自定义值静默失效——键名修正以 06-TraceId 夹 08 篇实证为准）
      zipkin:
        endpoint: http://localhost:9411/api/v2/spans   # 需本地起 Zipkin（可选）
  endpoints:
    web:
      exposure:
        include: health,metrics,traces   # metrics 给 07 关用（Actuator 自带，零额外安装）
```

配置键表（Boot 4.1.0 javap 实证：默认值取自属性类构造器字节码）——这张表回答"这几个键不配时框架的默认行为是什么、为什么本关必须显式配"：

| 配置键 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `management.tracing.sampling.probability` | float | `0.1` | 采样率 0.0~1.0；默认只采 10%——demo 要全链路可见，必须显式设 1.0 |
| `management.tracing.export.zipkin.endpoint` | String | `http://localhost:9411/api/v2/spans` | span 上报地址；默认值恰好指向本地 Zipkin，不配也能上报 |
| `management.endpoints.web.exposure.include` | Set\<String> | 仅 health | 暴露哪些 actuator 端点：`traces` 给本关、`metrics` 给 07 关 |
| `logging.pattern.correlation` | String | `%correlationId`（渲染为 `[traceId-spanId]`） | Boot 4.1 的关联段配置键；自定义 console/file pattern 时须保留 `${LOG_CORRELATION_PATTERN:-}`（见 6.3 ④；Boot 3 的 `logging.pattern.level` + `%X{traceId:-}` 已不是默认路径） |

（Boot 4.1 起前两个属性的类在 `spring-boot-micrometer-tracing` / `spring-boot-zipkin` 模块；zipkin 四键 3.2.0 起挂 `management.tracing.export.zipkin.*`——旧前缀 `management.zipkin.tracing.*` 在 4.1.0 不再绑定，逐键辨析见 [教程 14-TraceId全链路追踪/08-存储工程：span数据落到哪怎么存怎么查]。）

## 6.3 代码改动：三个 Java 文件 + 一段 yaml

**① `ApplicationDemo01`**（完整文件：main 里加一行 Reactor 自动传播，WebFlux 铁律的正解，02 关埋的伏笔）：

```java
// src/main/java/demo/demo01/ApplicationDemo01.java（本关完整版）
package demo.demo01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication
public class ApplicationDemo01 {

    static void main(String[] args) {
        Hooks.enableAutomaticContextPropagation();   // Reactor Context ↔ ThreadLocal 自动桥接（trace 跨线程不断）
        SpringApplication.run(ApplicationDemo01.class, args);
    }
}
```

`Hooks.enableAutomaticContextPropagation()` 规格（javap 实证，reactor-core 3.8.6）：`public static void enableAutomaticContextPropagation()`——无参无返回的全局开关，让 Reactor 在算子间切换时自动把 Reactor Context ↔ ThreadLocal（trace 的 MDC 就住在 ThreadLocal 里）互相搬运；配对关闭方法 `disableAutomaticContextPropagation()`。开关只影响**开启之后**创建的订阅，所以必须放 main 第一行、赶在任何请求进来之前。

**② `AgentEvent` 加 traceId 字段**（完整文件 v2）：

```java
// src/main/java/demo/demo01/obs/AgentEvent.java（本关完整版 v2）
package demo.demo01.obs;

import java.time.Instant;

/** Agent 阶段事件的稳定契约：阶段类型 + 摘要 + 链路号 + 时间戳 */
public record AgentEvent(
        String phase,      // CHAT_CLIENT / LLM / TOOL / ERROR / ADVISOR / RETRIEVAL
        String name,       // span 名或工具名
        String detail,     // 摘要（prompt片段/参数/结果）
        String traceId,    // 06 关起：链路号（无当前 span 时为 no-trace）
        Instant time) {
}
```

**③ `AgentEventCollector` 换真实 Tracer 分组**（完整文件 v3）：

```java
// src/main/java/demo/demo01/obs/AgentEventCollector.java（本关完整版 v3）
package demo.demo01.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    @Autowired
    private Tracer tracer;   // ★ 引入 tracing bridge 后自动装配（demo01 习惯：字段注入）

    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    private final Sinks.Many<AgentEvent> sink = Sinks.many().replay().limit(64);

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStop(Observation.Context context) {
        String traceId = currentGroup();
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入", traceId, Instant.now()));
        } else if (context instanceof ChatModelObservationContext cm) {
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model",
                    "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), traceId, Instant.now()));
        } else if (context instanceof ToolCallingObservationContext tc) {
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()),
                    traceId, Instant.now()));
        }
    }

    @Override
    public void onError(Observation.Context context) {
        accept(new AgentEvent("ERROR", "error", String.valueOf(context.getError()), currentGroup(), Instant.now()));
    }

    public void accept(AgentEvent event) {
        buffer.computeIfAbsent(event.traceId(), k -> new CopyOnWriteArrayList<>()).add(event);
        sink.tryEmitNext(event);
    }

    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }

    /** 真实分组：当前 span 的 traceId；采样关闭/无链路时为 no-trace */
    private String currentGroup() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    public List<AgentEvent> drain(String group) { return buffer.getOrDefault(group, List.of()); }

    /** 无参 drain 兼容旧测试：返回全部事件的拼接视图 */
    public List<AgentEvent> drain() {
        return buffer.values().stream().flatMap(List::stream).toList();
    }

    public Flux<AgentEvent> stream() { return sink.asFlux(); }
}
```

> javap 实证补充：`Tracer.currentSpan()` 返回 `io.micrometer.tracing.Span`，`span.context().traceId()` 真实存在。**不要**试图从 `Observation.Context` 取 traceId——CLAUDE.md 铁律：`Observation.Context` 没有这个方法，链路身份只从 Tracer 取。

规格卡：Tracing 三件套（javap 实证，micrometer-tracing 1.7.0）——这张表回答"取链路号这条调用链每一环长什么样、哪一环可能为 null"：

| 方法 | 签名 | 返回值 | 空值/边界 |
|---|---|---|---|
| Tracer.currentSpan | `currentSpan()` | `Span` | **无当前 span（无观测）时返回 null**——必须判空；未采样时拿到的是 noop span（非 null，`isNoop()`=true，2026-11-21 实测修正） |
| Span.context | `context()` | `TraceContext` | 当前 span 的上下文句柄 |
| TraceContext.traceId | `traceId()` | `String` | 链路号；同一条链路的所有 span 共享同一个值 |
| TraceContext.spanId | `spanId()` | `String` | 当前 span 号，一链路内逐 span 不同 |
| Span.isNoop | `isNoop()` | `boolean` | 采样关闭时拿到可能是 noop span——不抛错但数据不落任何后端 |

`Tracer` 的其余能力（本关只用 `currentSpan()` 读）：`nextSpan()` 从当前 span 派生子 span、`withSpan(Span)` 返回 `SpanInScope`（try-with-resources 把 span 挂进当前作用域）、`startScopedSpan(String)` 一步开带作用域的 span。

**④ 日志带 traceId**（零代码，application-demo01.yaml 追加；与 6.2 的 management 段同文件）：

```yaml
# application-demo01.yaml（logging 段）——Boot 4.1 一般无需配置：
# 默认关联段 = [traceId-spanId]（%correlationId）；仅当你需要自定义时才写：
logging:
  pattern:
    correlation: "[%correlationId]"
```

（口径注（2026-10 按 Boot 4.1 实测修订）：Boot 4.1 的关联段挂在 `logging.pattern.correlation`（默认 `%correlationId`，由 `CorrelationIdFormatter.DEFAULT` 渲染成 `[traceId-spanId]`），`LogCorrelationEnvironmentPostProcessor` 检测到 tracing 在 classpath 后允许这个默认值生效——什么都不配日志也会长出关联号。若你自定义了 console/file pattern，必须保留 `${LOG_CORRELATION_PATTERN:-}`，否则关联段被覆盖丢失。**Boot 3 的「追加到 `logging.pattern.level` + `%X{traceId:-}`」写法在 4.1 已不是默认路径**。装配链正本见 [教程 14-TraceId全链路追踪/00-最小闭环：日志里长出traceId §0.5]。）

## 6.4 一次请求的完整链路（引入后）

```mermaid
sequenceDiagram
    participant C as Postman/前端
    participant S as WebFlux 服务
    participant L as LLM(DeepSeek)
    C->>S: GET /chat (开启span: http.server.requests, traceId=T1)
    S->>S: chat-client span(T1)
    S->>L: chat-model span(T1) 第1次推理
    S->>S: tool span(T1) getCurrentTime/getCurrentShift
    S->>L: chat-model span(T1) 第2次推理
    S-->>C: 结论 + 事件流均带 traceId=T1
    Note over S: 全程日志行含 [T1-spanId]
```

## 6.5 Postman 测试

| 用例 | 操作 | 现象 |
|---|---|---|
| traceId 生成 | `GET /demo01/chat?prompt=现在几点？当前是什么班次？` | ① `/demo01/events`（或 SSE 流）里所有事件携带**同一个** traceId；② console 日志行出现 `[64f…-c1a…]` 样式关联段（应用名在独立方括号，Boot 4.1 形态）；③ 若起了 Zipkin（`docker run -p 9411:9411 openzipkin/zipkin`），打开 `http://localhost:9411` 能查到这条 trace 的 span 树 |
| 跨阶段贯穿验证 | 对比同一请求内 CHAT_CLIENT/LLM/TOOL 事件 | traceId 完全一致——"一条请求的一生"被串起来了 |
| 日志定位演练 | 在 `getCurrentShift` 打一条 `log.info("解析班次完成")` | 该行日志自动带 traceId，用它去 Zipkin/事件流反查整条链路 |
| 采样验证 | `probability` 改 0.0 重启再调 | 事件流与日志的 traceId **仍在**（2026-11-21 实测：采样关闭 = noop span，`isNoop=true`/`sampled=false` 但随机号照常流动，日志关联段照常渲染）——消失的是**上报面**（span 数据不落任何后端），不是号面——理解采样对观测面的影响 |

## 6.6 工业落地的三个决策点

1. **采样率**：LLM 调用成本高、频次相对低，**Agent 服务可全采样或高采样（0.5+）**——这与传统高 QPS 微服务 0.05 思路相反，因为这里的单请求价值高（一次巡检决策）。
2. **桥的选择**：已有 Zipkin/Jaeger 栈 → Brave 桥；全站 OTel 统一 → OTel 桥 + OTLP exporter。别混用两套。
3. **traceId 落库**：巡检记录表、审计表存 traceId——出质量问题（如 LLM 给错结论误导了交接）时可反查当时的完整链路与 prompt（合规审计刚需，呼应 [教程 11-企业级架构主干/06-历史记录持久化与合规]）。

## 6.7 本关沉淀

- Trace 是"特殊的 Handler"，不是另一套体系；引入 bridge 后既有观测管线零改动受益；
- WebFlux 下 `Hooks.enableAutomaticContextPropagation()` 是跨线程串联的关键开关；
- traceId 只从 `Tracer.currentSpan().context()` 取；日志关联段由 Boot 4.1 的 `%correlationId` 默认提供（自定义 pattern 时保留 `${LOG_CORRELATION_PATTERN:-}`），零代码接入；
- Agent 服务采样策略与传统微服务相反：单请求价值高 → 高采样。

**下一关**：观测变指标——Token 计量、SLO 与基数熔断。→ [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]

## 6.8 企业级应用场景


> **本节做什么**：§6.1-6.7 给了"一次请求拥有同一 traceId"的完整机制——tracing 桥两坐标、Hooks 跨线程传播、`Tracer.currentSpan()` 取号、关联段进日志、采样开关。这些是**机制**；本节把它们装进 **traceId 跨服务贯穿的行业现场**：电商订单履约链路一次投诉串起两个服务、支付风控申诉凭号调证、运营商值班从一行日志拉出整条链、道路救援的采样演练台、供应链多级采购按号归单、楼宇群控的跨线程断链对照——六个场景同一件核心事：**让"一次请求的一生"有一个可以随口报出来、随手查到底的号**。七重分工说清楚：与 §6.9 的分工——那边回答"该不该接 trace、什么用法不成立"的选型判断题，本节回答"决定要接之后，各行业怎么落"的行业现场题；与 00-05 关场景节的分工——00 关是接入**看见**、01 关是看见之后的**读懂**、02 关是读懂之上的**治理**、03 关是治理之下的**存证**、04 关是存证之侧的**合规**、05 关是合规之后的**出门**，本关是出门之外的**贯穿**——观测数据带上同一个号，跨阶段、跨线程、跨 HTTP 服务不断。六个场景的行业+落点组合与前六关零重复。
>
> **零真实 LLM + 结构断言口径（本篇特有）**：六个场景的"模型行为"由剧本化桩模型扮演（只有场景一/二/三/五走真观测总线，场景四/六是纯 trace 基础设施实验台），观测打点、跨服务传播、关联段渲染、采样判定、开关对照全是确定性逻辑——每个 demo 照抄即可独立运行。**traceId/spanId 的值每次请求随机生成，验证口径是"结构断言确定性"**：同一请求内三段事件与下游服务共享同一 traceId（`joinedTrace`/`allEventsSameTrace` 布尔量钉死）、两次请求 traceId 必不同、工具 detail 的回执前缀与全链号一致——断言字段逐字节可复现（本节三次冷启动 + trace 值归一化比对逐字节一致），**traceId 的具体值以你的实跑为准**：下文输出块里的 32 位十六进制串是本批实跑样本，你的值必然不同、格式相同；时间戳与 PID 同属"以实测为准"。

### 6.8.1 场景速查总表（按行业）


| 行业/业务线 | 现场：traceId 要贯穿什么 | 卡点：为什么"没这个号"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 跨境电商·订单履约链路 | 投诉来了要串起客服 Agent 与订单/库存服务的完整轨迹 | 各服务日志各说各话，没有公共号可查 | 桥接依赖 + HTTP 传播：下游解 traceparent 续上同一条链（§6.2/§6.4，场景一） |
| 支付机构·风控申诉取证 | 监管申诉要还原"当时模型为何拦截这笔交易" | 受理记录没存链路号，事后无法反查 prompt 与工具结果 | 决策点 3 traceId 落库：台账行与事件组同号互证（§6.6，场景二） |
| 通信运营商·投诉工单值班 | 值班员要从一行报错日志拉出整条链路 | 日志里没有链路号，靠时间戳人肉对齐 | `logging.pattern.correlation` 关联段 `[traceId-spanId]` 零代码进日志（§6.3 ④，场景三） |
| 道路救援·派单平台 | 每单救援请求价值极高，漏一条链就少一份复盘证据 | 按通用微服务 0.05~0.1 采样率配，抽签丢弃九成链路 | 决策点 1 Agent 高采样（probability=1.0）+ 采样机制演练台（§6.2/§6.6，场景四） |
| 供应链·多级采购协同 | 同一平台每单采购一条链，投诉要反查到具体哪一单 | 事件全混一锅，凭 traceId 才分得清组与组 | `AgentEvent` traceId 字段 + 收集器按号分组（§6.3 ②③，场景五） |
| 智慧楼宇·冷机群控 | WebFlux 链路切到工作线程后 traceId 蒸发 | 桥接开关不开，跨线程即断链 | `Hooks.enableAutomaticContextPropagation()` 开关对照（§6.3 ①，场景六） |
| 货运代理·订舱问答 | 订舱问答链路要进公司既有全链路追踪栈 | 已有 Zipkin 栈却引了 OTel 桥，数据两头不靠 | 决策点 2：桥按既有监控栈二选一，Brave/OTel 不混用（§6.6） |
| 企业 HR 共享服务·政策问答 | 员工咨询链路要与 HR 工单系统事件同树 | 上游没透传播头，下游另起新链 | traceparent 传播：有链时自动下发，下游自动续（§6.4，场景一同款机制） |
| 客服外包 BPO·质检对账 | 甲乙方质检要逐条对应"当时到底怎么答的" | 观测证据没有链路号，质检样本对不上号 | 事件契约的 traceId 字段随质检工单落库（§6.3 ②，场景二同款台账） |
| 铁路货运·请车审批问答 | 审批链路合规抽查要求证据链完整 | 采样 0.05 让审计链路随机缺失 | 决策点 1：合规审计线全采样/高采样兜底（§6.6） |
| 网约车·安全专线 | 安全事件要"一行日志拉出全部服务轨迹" | 多服务各自生成链路号，对不上 | HTTP 传播 + 关联段双出口：同号贯穿 + 日志可查（§6.3 ④/§6.4） |
| 城市燃气·抢修工单问答 | 抢修 Agent 链路要与工单系统事件对时 | Agent 链路号与工控事件号两套体系互不相认 | traceId 落库当"两套体系的翻译键"（决策点 3 变体，§6.6） |
| 医药流通·GSP 冷链问答 | 药监飞检要提供"哪次咨询用了哪个数据版本" | 链路号没进合规档案，飞检时凑不齐证据 | 事件 + traceId 归档（场景二同款台账，§6.3 ②） |
| 演出票务·开售咨询 Bot | 开售期全采样把观测后端打爆 | 全采样 ≠ 无上限：高采样也要成本护栏 | 采样策略边界：高采样配保留窗口与后端容量评估（§6.6 决策点 1 的边界） |
| 全行业·trace 接入评审 | 评审"要不要接 tracing、接哪套桥、采样多少" | 没有判据单，评审变成各说各话 | 三决策点（采样率/桥选择/落库）+「0.0 采样 = 链路面整体消失」进评审清单（§6.6/§6.9） |

速查表的读法：**卡点列**是"没有 traceId 贯穿"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（桥接坐标、Hooks 开关、取号正道、关联段、采样、三决策点）——没有一个落点需要本篇之外的新 API。

### 6.8.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：场景一/二/三/五走真观测总线（ChatClient + 工具循环 + 真观测总线 + tracing 桥，事件由收集器按 traceId 分组落账），场景四/六是纯 trace 基础设施实验台（采样演练台与 Hooks 开关对照，不走 LLM 链路）——一个 Boot 应用一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演。确定性有两道保险：响应体一律 `LinkedHashMap` 固定 JSON 键序（跨冷启动键序漂移是已知坑）；traceId 随机值不进断言——布尔量（joinedTrace/allEventsSameTrace/found/distinct/restored）才是判据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test166`、启动类 `ApplicationTest166`、路由前缀 `/test166/**`、profile 名与配置文件名 `application-test166.yaml` 逐字一致；工程号本身可以换（本篇 = **test166**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 58617 (http)` 后，执行 `export PORT=58617`，下文 curl 统一用 `http://localhost:$PORT/...`（58617 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test166/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + tracing 桥两坐标 + webclient 模块
└── src/main/
    ├── java/test/test166/
    │   ├── ApplicationTest166.java                    # 启动类:main 第一行开 Hooks 自动传播(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + 架在桩上的 ChatClient(挂四件行业工具)
    │   │   └── TraceKitConfig.java                    # 公共件:采样演练台(程序化两支 Brave Tracing,场景四认领)
    │   ├── obs/
    │   │   ├── AgentEvent.java                        # 公共件:观测事件契约 record(phase/name/detail/traceId)
    │   │   ├── AgentEventCollector.java               # 公共件:真实 Tracer 分组的收集器(buffer 按 traceId 落账)
    │   │   └── DownstreamTraceLedger.java             # 公共件:下游链路号台账(场景一"跨服务同号"断言数据源)
    │   ├── service/
    │   │   └── AgentFlowService.java                  # 公共件:Agent 流程服务(发请求/取链路号/抽组内事件)
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(00-05 关同款,场景一/二/三/五的驱动器)
    │   ├── tool/
    │   │   ├── OrderQueryTool.java                    # 公共件:查履约状态(走真实 HTTP 自调用"订单服务",场景一认领)
    │   │   ├── RiskDecisionTool.java                  # 公共件:查当时拦截结论(场景二认领)
    │   │   ├── TicketLogTool.java                     # 公共件:受理工单(业务日志带关联段,场景三认领)
    │   │   └── PurchaseCheckTool.java                 # 公共件:供应商复核(场景五认领)
    │   └── controller/
    │       ├── CrossServiceController.java            # 场景一:履约链路 + "订单服务"端点(跨服务贯穿)
    │       ├── AppealAuditController.java             # 场景二:申诉受理落台账 + 凭号调证
    │       ├── TicketCorrelationController.java       # 场景三:工单受理(验证出口=控制台日志关联段)
    │       ├── SamplingLabController.java             # 场景四:采样演练台(四档一响应)
    │       ├── ProcureGroupController.java            # 场景五:单双采购受理 + 凭号反查
    │       └── HooksLabController.java                # 场景六:Hooks 开关对照(三步探针)
    └── resources/
        └── application-test166.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；**tracing 桥两坐标缺一不可**：③⑤是桥本体与自动装配，⑥是 WebClient.Builder 的自动装配模块——Boot 4 拆模块后 webflux starter 不带它）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test166</artifactId>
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
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,收集器 Handler 才有真总线可听 -->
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
             management.tracing.sampling.probability、日志关联段放行——只加 ①编译过但运行全无效果(缺一不可) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
        <!-- ③ WebClient.Builder 的自动装配也在 Boot 4 拆出的独立模块里(webflux starter 只带服务端,
             不带客户端装配——WebClientAutoConfiguration/WebClientObservationAutoConfiguration 都在
             这个 jar 里,后者把观测客户化器挂上 Builder:出站请求才带传播头) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-webclient</artifactId>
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

profile 配置全文（无关自动配置全部关掉，上下文才起得来；采样全采是确定性实验的前提——默认 0.1 会抽签丢九成链路）：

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
      # 篇 §6.2 的 demo 全采样裁定:默认 0.1 会让九成请求被抽签丢弃(链路时有时无=不确定性),
      # 结构断言型实验必须全采样;Agent 服务单请求价值高,高采样正是本篇决策点 1 的结论
      probability: 1.0
  ai:
    tools:
      observations:
        include-content: false   # 官方注入组件的源头开关(默认即 false,显式写出便于对照);本 demo 的
                                 # 收集器直读 Context 字段不经此开关,脱敏归 04 关场景节管辖,本篇不展开
# 日志关联段零配置:logging.pattern.correlation 默认 %correlationId(渲染为 [traceId-spanId]),
# tracing 桥在 classpath 即生效——场景三的验证出口,刻意不写任何 logging 配置(篇 §6.3 ④ 口径)
```

启动类全文（`Hooks.enableAutomaticContextPropagation()` 放 main 第一行——开关只影响"开启之后"创建的订阅，§6.3 ① 的纪律）：

```java
// test/test166/ApplicationTest166.java —— 启动类:main 第一行开 Reactor 自动传播,挂 profile test166
package test.test166;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test166 全部子包:config/obs/stub/tool/service/controller 全被收进来
public class ApplicationTest166 {
    // main 只做三件事:开传播开关、挂 profile、启动——顺序不能换:
    // Hooks 开关只影响"开启之后"创建的订阅(篇 §6.3 ① 规格),放第一行才能赶在任何请求进来之前
    public static void main(String[] args) {
        // Reactor Context ↔ ThreadLocal 自动桥接:trace 的 MDC/span 作用域住在 ThreadLocal 里,
        // WebFlux 链路切线程(boundedElastic/工具循环)不断链全靠它——场景六有它的开关对照实验
        Hooks.enableAutomaticContextPropagation();
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        SpringApplication app = new SpringApplication(ApplicationTest166.class);
        app.setAdditionalProfiles("test166");
        app.run(args);
    }
}
```

**公共件（十一件，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜观测事件契约：`test166/obs/AgentEvent.java`**。§6.3 ② 契约 v2 的同构落地：traceId 进契约，"一次请求的一生"在数据面上有号可查。与正文相比略去 `Instant` 时间戳字段——响应体要跨冷启动逐字对照，时间戳逐次运行必然不同；事件先后次序由台账追加顺序承载，生产版请把时间戳加回来。

```java
// test/test166/obs/AgentEvent.java —— 观测事件契约:带 traceId 字段(篇 §6.3 ② 契约 v2 的 demo 落地)
// 与正文 §6.3 ② 同形但略去 Instant 时间戳字段:响应体要跨冷启动逐字对照,时间戳逐次运行必然不同;
// 事件的先后次序由 buffer 的追加顺序承载(事件入账是顺序确定的)。生产版请把时间戳加回来。
package test.test166.obs;

/** phase = 阶段边界(CHAT_CLIENT/LLM/TOOL/ERROR),name = span 名或工具名,detail = 摘要,traceId = 链路号 */
public record AgentEvent(String phase, String name, String detail, String traceId) {
}
```

**件 2｜真实 Tracer 分组的收集器：`test166/obs/AgentEventCollector.java`**。§6.3 ③ v3 的同构移植：`Tracer.currentSpan()` 取号判空、buffer 按 traceId 分组；略去 Sinks 广播通道——本篇场景的出口是 HTTP 响应与控制台日志，没有前端时间线，不需要 SSE。

```java
// test/test166/obs/AgentEventCollector.java —— 真实 Tracer 分组的收集器(篇 §6.3 ③ v3 的同构移植)
// 与正文 §6.3 ③ v3 同构:Tracer.currentSpan() 取链路号(null 判空→no-trace)、buffer 按 traceId 分组;
// 略去 Sinks 广播通道——本篇场景的出口是 HTTP 响应与控制台日志,没有前端时间线,不需要 SSE。
// traceId 的取法只有一个正道:span.context().traceId()(铁律:Observation.Context 上没有这个方法)。
package test.test166.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    /** tracing 桥在 classpath 才有这支 Bean(构造器注入:拿不到即启动失败,缺依赖当场现形) */
    private final Tracer tracer;

    /** 按 traceId 分组的事件台账:场景二/五"凭链路号反查"的数据面;
     *  key = traceId(分组号),并发容器因 Handler 回调来自请求线程,不能假设单线程 */
    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    // 构造器注入而非字段注入:Tracer 缺位时启动即失败(字段注入会拖到首次请求才炸)
    public AgentEventCollector(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 类型化认领:只认领三类框架观测——HTTP/Advisor 等其他观测从旁边过,互不干扰;
     *  instanceof 判型不判名:构造期观测名未定,判名会 NPE(02 关坑①的教训) */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    /** stop 时字段已定型:在此抽取人读摘要;分组号在 stop 这一刻从 Tracer 取,不落任何缓存——
     *  stop 回调发生在各观测自己的线程上,Hooks 传播保证"哪条链的观测在哪条链上收账" */
    @Override
    public void onStop(Observation.Context context) {
        String traceId = currentGroup();
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入", traceId));
        } else if (context instanceof ChatModelObservationContext cm) {
            // prompt 摘要截 80 字:事件台账要的是"在问什么",全文留痕是 04 关脱敏的正题
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model",
                    "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), traceId));
        } else if (context instanceof ToolCallingObservationContext tc) {
            // 名/参/果三件套:反查时"调了什么工具、什么参数、什么结果"一眼齐
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()), traceId));
        }
    }

    /** 事件唯一入口:入 buffer(留查)——出口唯一,"凭 traceId 反查"才查得干净;
     *  采样关闭(noop span)时 currentGroup() 返回的是 span 自带的随机号而非 no-trace,
     *  "no-trace" 只属于"无观测"——两回事别混(场景四演练台的实验结论) */
    public void accept(AgentEvent event) {
        // computeIfAbsent 分组:组键就是事件自己的 traceId,组内按 stop 顺序追加;
        // CopyOnWriteArrayList 取"读多写少 + 免锁快照":反查端点遍历时不会被并发写绊倒
        buffer.computeIfAbsent(event.traceId(), k -> new CopyOnWriteArrayList<>()).add(event);
    }

    /** 真实分组:当前 span 的 traceId;无当前 span(无观测/判空命中)时为 no-trace——判空是纪律不是防御 */
    private String currentGroup() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 凭链路号反查:组内事件按 stop 顺序排列(一轮工具 = LLM→TOOL→LLM→CHAT_CLIENT 压轴);
     *  查无此组返回空 List 而非 null:调用方 found 判据直接 !isEmpty(),不用再判空 */
    public List<AgentEvent> drain(String group) {
        return buffer.getOrDefault(group, List.of());
    }

    /** 现有分组号视图:场景五"两请求两链路"的隔离断言数据源 */
    public Set<String> groups() {
        return Set.copyOf(buffer.keySet());
    }

    /** 结果摘要截 100 字:与正文 §6.3 ③ 同一条截断纪律——台账是给人查的,不是数据导出 */
    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }
}
```

**件 3｜剧本化桩模型：`test166/stub/FakeChatModel.java`**。00-05 关同款：只覆写 ChatModel 唯一抽象方法 `call(Prompt)`（javap 实证）与 `getOptions()`，每轮 call 包一层 ChatModel 观测——观测包裹与 OpenAiChatModel 同构，桩发出的 LLM 事件才进真总线并挂上当前链路。

```java
// test/test166/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 队列剧本制(00-05 关同款):控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// getOptions() 返回 DefaultToolCallingChatOptions 是成败关键:不覆写时 per-call 的工具池被静默丢弃,
// 工具循环(ToolCallingAdvisor)根本不会发起 @Tool 调用——观测总线就收不到 TOOL 事件了。
package test.test166.stub;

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

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,收集器才收得到 LLM 事件 */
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
     *  ——Trace 链路下这层观测自动继承请求的 traceId(TracingObservationHandler 给它开子 span) */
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

**件 4｜Agent 装配：`test166/config/AgentStackConfig.java`**。观测版 ToolCallingManager 显式装配：工具观测（`spring.ai.tool`）从这里发进真总线。四件工具一次挂齐当"货架"，每轮实际调谁由剧本的 tool_calls 决定。

```java
// test/test166/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient(挂四件行业工具)
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演。
// 观测版 ToolCallingManager 显式装配:工具观测(spring.ai.tool)从这里发进真总线——
// 收集器收到的 TOOL 事件都出自这一支。四件工具一次挂齐,每轮实际调谁由剧本的 tool_calls 决定,
// 工具池只是"货架";traceId 贯穿的三段观测(CHAT_CLIENT/LLM/TOOL)全部从这条装配链发出。
package test.test166.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;

import test.test166.stub.FakeChatModel;
import test.test166.tool.OrderQueryTool;
import test.test166.tool.PurchaseCheckTool;
import test.test166.tool.RiskDecisionTool;
import test.test166.tool.TicketLogTool;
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
     *  四件工具一次挂齐:场景一 queryOrder(走真实 HTTP 自调用下游) / 场景二 queryRiskDecision /
     *  场景三 acceptTicket(业务日志带关联段) / 场景五 checkSupplier;每轮实际调谁由剧本决定 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry,
            WebClient.Builder webClientBuilder, Environment environment) {
        // 工具观测版 manager:builder 不给 registry 时工具观测发不进总线,TOOL 事件就断了
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测从真总线走,收集器才收得到 TOOL 事件
                .build();
        // 五参 builder:模型/registry/观察定制器们/工具循环顾问——null 占位的是 ObservationConvention 槽位
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                // defaultTools 一次挂四件:它们只在桩发 tool_calls 时才被调用,挂齐不等于全用
                .defaultTools(ToolCallbacks.from(
                        new OrderQueryTool(webClientBuilder, environment),
                        new RiskDecisionTool(),
                        new TicketLogTool(),
                        new PurchaseCheckTool()))
                .build();
    }
}
```

**件 5｜Agent 流程服务：`test166/service/AgentFlowService.java`**。"发请求 → 拿答复 → 取链路号 → 抽组内事件"四步收在一处：全工程的"读链路号"都走 `currentTraceId()` 这一处，判空纪律只写一遍。

```java
// test/test166/service/AgentFlowService.java —— Agent 流程服务:一轮"桩剧本 + 工具循环"的统一入口
// 六个场景里走 Agent 链路的四个(一/二/三/五)都从这里过:剧本由控制器先塞进桩,本服务只负责
// "发请求 → 拿答复 → 取链路号 → 抽组内事件"。链路号在服务线程上读(boundedElastic)——能读到,
// 本身就是 Hooks.enableAutomaticContextPropagation() 跨线程传播在工作(场景六的开关对照是它的反证)。
package test.test166.service;

import java.util.List;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import test.test166.obs.AgentEvent;
import test.test166.obs.AgentEventCollector;

@Service
public class AgentFlowService {

    /** 客户端正身:桩模型 + 工具循环的完整链(装配见 AgentStackConfig) */
    private final ChatClient chatClient;

    /** 链路号唯一取数的 tracer:自动装配支,与收集器、日志关联段同源 */
    private final Tracer tracer;

    /** 收集器:run 结束后凭 traceId 拉组内事件——"同请求同号"在响应体里自证 */
    private final AgentEventCollector collector;

    public AgentFlowService(ChatClient chatClient, Tracer tracer, AgentEventCollector collector) {
        this.chatClient = chatClient;
        this.tracer = tracer;
        this.collector = collector;
    }

    /** 一轮流程:调用方先给桩塞好剧本。返回链路号 + 桩的答复 + 该链路号的组内事件(全带同号);
     *  剧本塞入与触发分离:控制器管"演什么",服务管"怎么跑"——重复触发也逐字可复现 */
    public FlowResult run(String userText) {
        // 阻塞式 call:调用方已把本流程放到 boundedElastic(控制器 subscribeOn),EventLoop 不背锅
        String answer = chatClient.prompt()
                .user(userText)
                .call()
                .content();
        String traceId = currentTraceId();
        // call() 返回后 chat-client 观测已压轴入账(2.0.0 闭合顺序),组内事件此刻已齐——
        // 先取号再拉组,两步用的是同一个 traceId,组与号天然对得上
        return new FlowResult(traceId, answer, collector.drain(traceId));
    }

    /** 链路号唯一正道(篇 §6.3 ③):Tracer.currentSpan() → context().traceId(),判空→no-trace;
     *  全工程的"读链路号"都走这一处——判空纪律只写一遍 */
    public String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 流程结果契约:事件列表逐条带 traceId 字段——"同请求同号"在响应体里自证 */
    public record FlowResult(String traceId, String answer, List<AgentEvent> events) {
    }
}
```

**件 6｜采样演练台：`test166/config/TraceKitConfig.java`**。程序化两支 Brave Tracing（全采样/不采样）——`management.tracing.sampling.probability` 只管自动装配那一支，演练台要并排摆出两种行为只能自建；刻意不声明为 `Tracer` 类型 Bean，避免与自动装配正身让位。

```java
// test/test166/config/TraceKitConfig.java —— 采样演练台:两支独立 Brave Tracing(全采样/不采样)
// 场景四的实验件:management.tracing.sampling.probability 只管 Boot 自动装配那一支(app 的采样率),
// 演练台要在同一进程里并排摆出"全采样 vs 不采样"两种行为,只能程序化自建两支 brave.Tracing。
// 刻意不声明为 io.micrometer.tracing.Tracer 类型 Bean:容器里已有自动装配的同类型 Bean(应用正身),
// 同类型多 Bean 会让按类型注入处处歧义——演练台装进自建的 TraceLab record 里,注入点拿 TraceLab。
package test.test166.config;

import brave.sampler.Sampler;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class TraceKitConfig {

    /** 演练台载体:always = 全采样支 Sampler.ALWAYS_SAMPLE,never = 不采样支 Sampler.NEVER_SAMPLE */
    public record TraceLab(Tracer always, Tracer never) {
    }

    @Bean
    public TraceLab traceLab() {
        return new TraceLab(build(Sampler.ALWAYS_SAMPLE, "lab-always"), build(Sampler.NEVER_SAMPLE, "lab-never"));
    }

    /** 程序化建一支 Brave 桥:localServiceName 只影响 span 标签,演练数据不进任何后端(没配 exporter);
     *  装配面 = BraveTracer(brave.Tracer, io.micrometer.tracing.CurrentTraceContext) 两参构造(javap
     *  实证)——brave 的 CurrentTraceContext 经 BraveCurrentTraceContext.fromBrave 桥成微米侧类型,
     *  应用正身的 Bean 也出自同一构造(自动装配 braveTracerBridge(brave.Tracer, CurrentTraceContext)) */
    private static Tracer build(Sampler sampler, String name) {
        brave.Tracing tracing = brave.Tracing.newBuilder()
                .localServiceName(name)        // 演练支的服务名:与 app 正身区分,纯标签
                .sampler(sampler)              // 采样器:property 管不到程序化这支,这是它的下层机制本体
                .traceId128Bit(true)           // 与 app 正身同宽:实测程序化 Tracing 默认 64 位(16 hex)traceId,
                                               // Boot 自动装配正身默认 128 位(32 hex)——不设它演练台会"变窄"
                .build();
        return new BraveTracer(tracing.tracer(),
                BraveCurrentTraceContext.fromBrave(tracing.currentTraceContext()));
    }
}
```

**件 7｜下游链路号台账：`test166/obs/DownstreamTraceLedger.java`**。场景一"跨服务同号"断言的数据源：订单服务端点每次被调记一笔，fulfil 端点"调用前快照 size、调用后取新增那条"拿到本轮下游凭据。

```java
// test/test166/obs/DownstreamTraceLedger.java —— 下游链路号台账:场景一的"跨服务同号"断言数据源
// 订单服务端点每次被调,把它读到的链路号与收到的传播头记一笔;fulfil 端点"调用前快照 size、
// 调用后取新增那条"就拿到本轮的下游凭据——按位取不按值找,多请求不串号。
package test.test166.obs;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

@Component
public class DownstreamTraceLedger {

    /** 台账行 record:下游读到的链路号 + 收到的传播头(b3/traceparent,传播的直接物证) */
    public record DownstreamEntry(String traceId, Map<String, String> traceHeaders) {
    }

    /** 下游每笔请求的凭据,按到达顺序追加——顺序即调用次序,索引即凭据;
     *  CopyOnWriteArrayList:写少读多且要按下标取,并发安全由容器自担 */
    private final List<DownstreamEntry> entries = new CopyOnWriteArrayList<>();

    /** 订单服务端点记账:记它从传播头解出的链路号与收到的头;
     *  Map 入参在端点侧已按 LinkedHashMap 固定键序(traceHeaders 只会有传播头) */
    public void record(String traceId, Map<String, String> traceHeaders) {
        entries.add(new DownstreamEntry(traceId, traceHeaders));
    }

    /** 调用前快照:当前台账长度——"before 这个数"就是本轮新条目的下标 */
    public int size() {
        return entries.size();
    }

    /** 取第 idx 条(0 起):fulfil 用"before=size(); …; entryAt(before)"拿本轮新增 */
    public DownstreamEntry entryAt(int idx) {
        return entries.get(idx);
    }
}
```

**件 8｜履约查询工具：`test166/tool/OrderQueryTool.java`**。全篇唯一带真实网络 I/O 的工具：经 HTTP 自调用本进程的"订单服务"端点（单工程模拟两个服务）。**参数绑定纪律（本批实证沉淀）**：`@Tool` 方法的参数按"参数名 = JSON 键"绑定——工具方法收简单参数，入参 record 只作桩线格式的信封；record 参数本身会被按名绑定 miss 成 null。

```java
// test/test166/tool/OrderQueryTool.java —— 场景一:跨境电商订单履约,向"订单服务"查履约状态的工具
// 这是全篇唯一带真实网络 I/O 的工具:经 HTTP 自调用本进程的 /test166/order-svc/query 端点(单工程
// 模拟"两个服务",真实部署就是两台机器)。传播的钥匙在框架手里:tracing 桥就位后,观测发送侧 Handler
// 会把当前链路号织进出站请求头(b3/traceparent),下游观测接收侧解出头、续上同一条链——
// 场景一要断言的"跨服务共享同一 traceId"就发生在这一跳。
// 参数绑定纪律(实证沉淀):@Tool 方法的参数按"参数名 = JSON 键"绑定——工具方法收简单参数
// (String orderNo),入参 record 只作桩线格式的信封;record 参数本身会被按名绑定 miss 成 null。
package test.test166.tool;

import java.time.Duration;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;

public class OrderQueryTool {

    /** 出站结果契约 record:订单号/履约状态/下游链路号——嵌进唯一生产者(本工具)类体 */
    public record OrderReceipt(String orderNo, String status, String traceId) {
    }

    private final WebClient webClient;

    /** 读 local.server.port:端口随机分配后 Boot 把实际值写进环境属性,运行期读取(不是启动期) */
    private final Environment environment;

    public OrderQueryTool(WebClient.Builder webClientBuilder, Environment environment) {
        // WebClient.Builder 是自动装配的:观测客户化器(发观测、织传播头)已经挂在它身上——
        // 自己 new WebClient.create() 会绕过整套观测链,传播就断了
        this.webClient = webClientBuilder.build();
        this.environment = environment;
    }

    /** 工具入参契约 record:订单号——线格式 JSON 由桩的映射器序列化产出,不手拼字符串 */
    public record OrderArgs(String orderNo) {
    }

    @Tool(description = "按订单号向订单服务查询履约状态")
    public String queryOrder(String orderNo) {
        String port = environment.getProperty("local.server.port");
        // block 在 boundedElastic 工作线程上(调用链来自控制器的 subscribeOn)——EventLoop 上禁止 block 是铁律
        OrderReceipt receipt = webClient.get()
                .uri(uriBuilder -> uriBuilder.scheme("http").host("localhost").port(Integer.parseInt(port))
                        .path("/test166/order-svc/query").queryParam("orderNo", orderNo).build())
                .retrieve()
                .bodyToMono(OrderReceipt.class)
                .block(Duration.ofSeconds(5));
        // 回执带下游链路号前缀:TOOL 事件的 detail 里就能看到"跨服务同号"的证据
        return "订单 " + orderNo + "：" + receipt.status()
                + "｜订单服务回执链路号前缀 " + receipt.traceId().substring(0, 8);
    }
}
```

**件 9｜拦截结论工具：`test166/tool/RiskDecisionTool.java`**（场景二认领）。纯文本结果：观测台账里 TOOL 事件的 detail 原样落这串话——申诉取证时它就是"模型当时依据什么"的证据行。

```java
// test/test166/tool/RiskDecisionTool.java —— 场景二:支付风控申诉取证,查"当时的拦截结论"的工具
// 纯文本结果:观测台账里 TOOL 事件的 detail 原样落这串话——申诉取证时它就是"模型当时依据什么"
// 的证据行。演示数据定死,重复触发逐字一致。
package test.test166.tool;

import org.springframework.ai.tool.annotation.Tool;

public class RiskDecisionTool {

    /** 入参线格式信封 record:申诉编号——桩剧本用它经映射器序列化出 JSON,不手拼字符串 */
    public record AppealArgs(String complaintNo) {
    }

    @Tool(description = "按申诉编号查询当时的风控拦截结论")
    public String queryRiskDecision(String complaintNo) {
        // 演示数据定死:真实系统这串来自风控决策库的快照
        return "原拦截结论：CODE-4029 高风险设备指纹（规则 R-114），维持拦截、转人工复核";
    }
}
```

**件 10｜工单受理工具：`test166/tool/TicketLogTool.java`**（场景三认领）。本工具的全部戏份在两行业务日志：tracing 桥就位后关联段自动进每一行——值班员从一行日志拉出整条链路的现场就靠它。

```java
// test/test166/tool/TicketLogTool.java —— 场景三:通信运营商投诉工单,受理并派单的工具
// 本工具的全部戏份在两行业务日志:tracing 桥就位后 Boot 4.1 的关联段([traceId-spanId])自动
// 进每一行日志(零代码、零配置)——值班员从一行日志就能拉出整条链路,这正是本篇 §6.5"日志定位
// 演练"的行业现场。日志行的时间戳/线程名逐次不同,逐字对照的是行结构与关联段格式。
package test.test166.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;

public class TicketLogTool {

    private static final Logger log = LoggerFactory.getLogger(TicketLogTool.class);

    /** 入参线格式信封 record:工单号——桩剧本用它经映射器序列化出 JSON,不手拼字符串 */
    public record TicketArgs(String ticketNo) {
    }

    @Tool(description = "受理投诉工单并派单到维护组")
    public String acceptTicket(String ticketNo) {
        // 关联段验证点 1:业务日志自动带链路号——这一行就是"值班员看到的日志"
        log.info("工单受理完成：{}", ticketNo);
        // 关联段验证点 2:同一请求内再打一行,两行的 traceId 必须一致
        log.info("已派单至骨干网维护组，预计 30 分钟内到场");
        return "工单 " + ticketNo + " 已受理并派单";
    }
}
```

**件 11｜供应商复核工具：`test166/tool/PurchaseCheckTool.java`**（场景五认领）。入参带采购单号：TOOL 事件的 detail 因此能区分"哪一单"——按号归单的凭据。

```java
// test/test166/tool/PurchaseCheckTool.java —— 场景五:供应链多级采购,复核供应商资质的工具
// 入参带采购单号:TOOL 事件的 detail 因此能区分"哪一单"——两单并发时,凭事件 detail 与 traceId
// 的双重绑定,组间串台与否可以直接机器断言(场景五的 crossContamination 判据)。
package test.test166.tool;

import org.springframework.ai.tool.annotation.Tool;

public class PurchaseCheckTool {

    /** 入参线格式信封 record:采购单号——桩剧本用它经映射器序列化出 JSON,不手拼字符串 */
    public record PoArgs(String poNo) {
    }

    @Tool(description = "按采购单号复核供应商资质")
    public String checkSupplier(String poNo) {
        // 演示数据定死:detail 里带单号,组间串台检查才有"走错门"的痕迹可查
        return "采购单 " + poNo + "：供应商 SQ-214 资质复核通过，允许下单";
    }
}
```

---

#### 场景一：跨境电商·订单履约链路——一次投诉一个号串起全部服务

**业务现场**：买家投诉"订单 SO-7788 到底到哪一步了"，客服坐席按下单触发一次履约查询——客服 Agent 查一次履约状态，工具经 HTTP 调"订单服务"，订单服务在自己那边记日志、留凭据。
**痛点**：两个服务各有各的日志与事件号，投诉定责要人工对时间戳；Agent 的 LLM 调用、工具调用与订单服务的处理在观测上互不相认。
**落点**：tracing 桥就位后，工具的出站请求自动织入 `traceparent` 头，订单服务的接收观测解出头、续上同一条链——**一次投诉，一个 traceId 拉通两个服务**（§6.4 时序图的机器版）。
**设计要点**：断言用布尔量钉死（traceId 值随机）；下游凭据走"调用前快照 size、调用后取新增条目"的按位台账，不按值找；工具里必须用自动装配的 `WebClient.Builder`（观测客户化器挂在它身上，自己 `new WebClient.create()` 传播就断了）。

场景一的时序（一次请求的跨服务贯穿，对照正文 §6.4）：

```mermaid
sequenceDiagram
    participant C as 客服坐席
    participant A as Agent服务(/fulfil)
    participant L as LLM(桩)
    participant T as queryOrder工具
    participant O as 订单服务(/order-svc)
    C->>A: GET /fulfil?order=SO-7788
    Note over A: http.server.requests span 开链:traceId=T1
    A->>L: 第1轮推理(span T1)
    L-->>A: tool_calls queryOrder(SO-7788)
    A->>T: 工具执行(span T1)
    T->>O: GET /order-svc/query<br/>出站自动织头:traceparent=00-T1-...-01
    Note over O: 接收侧解出头:span 续上 T1
    O-->>T: 回执(traceId=T1)
    T-->>A: 状态文本+回执链路号前缀
    A->>L: 第2轮推理(span T1)
    L-->>A: 汇总答复
    A-->>C: 响应体 traceId=T1+事件组全带T1
    Note over C,O: 全程日志行含 [T1-spanId]:一个号串起两个服务
```

这张图看完应得出：**从坐席请求到订单服务回执，每个参与方都在 T1 这条链上**——工具的出站请求织头、下游解头续链、回执把号带回来，三段事件与下游凭据同号是"投诉一个号查到底"的全部机制基础。

控制器全文（含"订单服务"端点——场景一的下游正身）：

```java
// test/test166/controller/CrossServiceController.java —— 场景一:跨境电商订单履约链路(旗舰场景)
// /fulfil 触发一轮 Agent 流程(工具经 HTTP 自调用"订单服务"),断言三件事:
// ① 一次请求内 LLM/TOOL/CHAT_CLIENT 三段事件共享同一 traceId;② 下游"订单服务"读到的链路号
// 与上游一致(跨 HTTP 跳续链);③ 下游收到的传播头原样回传(链路号"坐头等舱"的直接物证)。
// traceId 值随机,断言用布尔量钉死——这正是本节"结构断言确定性"的验证口径。
package test.test166.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test166.obs.DownstreamTraceLedger;
import test.test166.service.AgentFlowService;
import test.test166.stub.FakeChatModel;
import test.test166.tool.OrderQueryTool;

@RestController
@RequestMapping("/test166")
public class CrossServiceController {

    /** 流程服务:发请求/取链路号/抽组内事件——控制器只编排,不碰 Tracer */
    private final AgentFlowService flowService;

    /** 桩模型:剧本由本控制器塞入,答复文本随之定死(响应体可跨冷启动逐字对照) */
    private final FakeChatModel stub;

    /** 下游台账:订单服务端点每次被调记一笔,"跨服务同号"的断言数据源 */
    private final DownstreamTraceLedger ledger;

    public CrossServiceController(AgentFlowService flowService, FakeChatModel stub, DownstreamTraceLedger ledger) {
        this.flowService = flowService;
        this.stub = stub;
        this.ledger = ledger;
    }

    /** 履约链路:一轮工具调用,工具内部走真实 HTTP 到"订单服务"——跨服务贯穿的现场。
     *  投诉现场的问法"这单到底卡在谁那儿",答案就在这一条响应里 */
    @GetMapping("/fulfil")
    public Mono<Map<String, Object>> fulfil(String order) {
        // subscribeOn 到 boundedElastic:工具里的 block 与 HTTP 自调用都不许占 EventLoop(响应式铁律);
        // Hooks 开着,请求的链路号随订阅自动过河——这段可调用体里 tracer.currentSpan() 才有值
        return Mono.fromCallable(() -> {
            // 调用前快照台账长度:之后新增的那条就是本轮下游凭据(按位取,不按值找,多请求不串)
            int before = ledger.size();
            // 剧本两轮:第 1 轮模型发 tool_calls 查订单(工具内打真实 HTTP),第 2 轮汇总答复
            stub.script(List.of(
                    stub.toolCall("queryOrder", new OrderQueryTool.OrderArgs(order)),
                    stub.text("订单 " + order + " 已出库，承运顺丰 SF1352，预计 48 小时内送达——履约链路完整可追溯")));
            AgentFlowService.FlowResult flow = flowService.run("订单 " + order + " 到哪一步了？");
            // call() 已返回 → 组内事件已齐(CHAT_CLIENT 压轴),此时读台账新条目正是本轮下游凭据
            DownstreamTraceLedger.DownstreamEntry downstream = ledger.entryAt(before);
            // 结构断言 1:三段事件全带同号——traceId 值随机,"全相等"这个关系是确定的
            boolean allEventsSameTrace = flow.events().stream().allMatch(e -> e.traceId().equals(flow.traceId()));
            Map<String, Object> body = new LinkedHashMap<>();
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            body.put("agentTraceId", flow.traceId());
            // 结构断言 2:下游同号(joinedTrace)——跨 HTTP 跳续链的机器证据
            body.put("orderSvcTraceId", downstream.traceId());
            body.put("joinedTrace", downstream.traceId().equals(flow.traceId()));
            // 传播头原样回传:traceparent 的 32 hex 段就是 traceId,读者肉眼可对
            body.put("orderSvcTraceHeaders", downstream.traceHeaders());
            body.put("allEventsSameTrace", allEventsSameTrace);
            body.put("eventCount", flow.events().size());
            // 事件全量内联:每条的 traceId 字段肉眼可见地同号——"同请求同号"不用信,看着信
            body.put("events", flow.events());
            body.put("answer", flow.answer());
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** "订单服务"端点:读自己这条请求的链路号(从上游传播头解出)并记账——它是场景一的下游正身;
     *  生产里这是另一个进程:单工程用"另一个路由段"模拟,机制(传播头进出)一分不差 */
    @GetMapping("/order-svc/query")
    public Mono<Map<String, Object>> orderQuery(String orderNo, ServerHttpRequest request) {
        return Mono.fromCallable(() -> {
            // 下游读链路号与上游同一正道:Tracer.currentSpan()——接收侧观测已把传播头解出的
            // span 挂进作用域,这里读到的就是"上游那条链"
            String traceId = flowService.currentTraceId();
            // 传播头取证:收到哪些 trace 头、值是什么——上游是谁、链路续没续上,看这里
            Map<String, String> traceHeaders = new LinkedHashMap<>();
            request.getHeaders().forEach((name, values) -> {
                // 只留 trace 族头(b3/traceparent/x-b3-*):其余请求头不进台账
                String lower = name.toLowerCase();
                if (lower.equals("b3") || lower.equals("traceparent") || lower.startsWith("x-b3-")) {
                    traceHeaders.put(lower, values.getFirst());
                }
            });
            ledger.record(traceId, traceHeaders);
            // 记账在回传之前:fulfil 那头 call() 返回后就来读,先记后传次序不能反
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("orderNo", orderNo);
            body.put("status", "已出库，承运顺丰 SF1352，预计 48 小时内送达");
            body.put("traceId", traceId);
            body.put("traceHeaders", traceHeaders);
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证（先触发履约链路）：

```bash
curl -s "http://localhost:$PORT/test166/fulfil?order=SO-7788"
```

预期输出（traceId/spanId 为实跑样本值，**以实测为准**；布尔量与结构逐字节可复现）：

```text
{"agentTraceId":"6b0193998e5469447c16ffcef458d2dd","orderSvcTraceId":"6b0193998e5469447c16ffcef458d2dd","joinedTrace":true,"orderSvcTraceHeaders":{"traceparent":"00-6b0193998e5469447c16ffcef458d2dd-7c5a0c29c2d4b083-01"},"allEventsSameTrace":true,"eventCount":4,"events":[{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 订单 SO-7788 到哪一步了？","traceId":"6b0193998e5469447c16ffcef458d2dd"},{"phase":"TOOL","name":"queryOrder","detail":"参数={\"orderNo\":\"SO-7788\"} 结果=\"订单 SO-7788：已出库，承运顺丰 SF1352，预计 48 小时内送达｜订单服务回执链路号前缀 6b019399\"","traceId":"6b0193998e5469447c16ffcef458d2dd"},{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 订单 SO-7788 到哪一步了？","traceId":"6b0193998e5469447c16ffcef458d2dd"},{"phase":"CHAT_CLIENT","name":"chat-client","detail":"请求参数已送入","traceId":"6b0193998e5469447c16ffcef458d2dd"}],"answer":"订单 SO-7788 已出库，承运顺丰 SF1352，预计 48 小时内送达——履约链路完整可追溯"}
```

判读要点：

1. **`joinedTrace=true` 是"跨服务续链"的机器证据**：订单服务从传播头解出的 traceId 与上游完全一致——投诉来了，客服 Agent 与订单服务的全部轨迹用同一个号拉通；
2. **`orderSvcTraceHeaders.traceparent` 是"链路号坐头等舱"的直接物证**：`00-<traceId>-<spanId>-01` 的第二段就是 traceId 本身（读者肉眼可对）；同时实证 Boot 4.1 + brave 6.3.1 默认织 **W3C traceparent 格式，不是 b3**——格式以你的实测为准，机制与格式无关；
3. **三段事件 `LLM→TOOL→LLM→CHAT_CLIENT` 全带同号**（`allEventsSameTrace=true`，2.0.0 工具循环在 advisor 层、chat-client 压轴——与 05 关帧序同源）；TOOL 事件 detail 里的"回执链路号前缀"与全链号前缀一致——下游凭据顺着工具结果回流到事件台账；
4. **最容易翻车的接线**：`WebClient.Builder` 必须注入自动装配的（`spring-boot-webclient` 模块的观测客户化器挂在它身上）——自己 `WebClient.create()` 出站请求不带传播头，`joinedTrace` 立刻变 false。

---

#### 场景二：支付机构·风控申诉取证——traceId 落库的台账形态

**业务现场**：监管申诉工单 AP-2101 要求还原"当时模型为何拦截这笔交易"。合规专员在申诉受理系统里发起调证。
**痛点**：受理记录只存了业务字段，没存链路号——事后想反查当时的 prompt、工具结果与完整链路，无从下手。
**落点**：§6.6 决策点 3 的机器版：**受理动作把 traceId 写进审计台账**（demo 形态 = 内存台账，生产形态 = 审计表 traceId 列），事后凭号反查，台账行与事件组同号互证。
**设计要点**：台账以 traceId 为 key（反查一次 `Map.get` 到行）；`found:false` 是查无此链的失败关闭口径——调证接口不编造证据。

控制器全文：

```java
// test/test166/controller/AppealAuditController.java —— 场景二:支付风控申诉取证(traceId 落库)
// 篇 §6.6 决策点 3 的机器版:申诉受理时把 traceId 写进审计台账(落库的 demo 形态),事后凭
// traceId 反查整条链——"台账一行 ↔ 链路一组"互证。found:false 是查无此链的失败关闭口径。
package test.test166.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test166.obs.AgentEvent;
import test.test166.obs.AgentEventCollector;
import test.test166.service.AgentFlowService;
import test.test166.stub.FakeChatModel;
import test.test166.tool.RiskDecisionTool;

// 为什么不用 LinkedHashMap 做台账:recall 是按 traceId 点查,HashMap 语义正合适;
// 展示序(登记序)由 recordNo 自带,不依赖容器迭代序——跨冷启动漂移的坑就绕开了
@RestController
@RequestMapping("/test166")
public class AppealAuditController {

    /** 审计台账行 record:登记号/申诉号/链路号——真实落库时这就是表的三列(traceId 列是钥匙) */
    public record AuditRow(String recordNo, String complaintNo, String traceId) {
    }

    /** 流程服务:跑"查当时拦截结论"的一轮 Agent 链,顺手取链路号 */
    private final AgentFlowService flowService;

    /** 桩模型:剧本由本控制器塞入——拦截结论是业务数据,答复文本随之定死 */
    private final FakeChatModel stub;

    /** 共享收集器:recall 凭 traceId 从这里拉组内事件——台账与事件同号互证 */
    private final AgentEventCollector collector;

    /** 台账:traceId → 台账行。key 是链路号:反查时一次 Map.get 就到行,比按申诉号扫表更快;
     *  生产形态是审计表的一列(决策点 3):traceId 列有索引,调证从 O(全表扫) 降为 O(1) */
    private final ConcurrentHashMap<String, AuditRow> ledger = new ConcurrentHashMap<>();

    /** 登记号计数:每次冷启动从 AR-0001 重新起编(demo 口径;生产由数据库序列管) */
    private final AtomicInteger seq = new AtomicInteger();

        // 构造器注入(实践课形态口径):依赖在签名上一眼齐,字段不必 @Autowired
    public AppealAuditController(AgentFlowService flowService, FakeChatModel stub, AgentEventCollector collector) {
        this.flowService = flowService;
        this.stub = stub;
        this.collector = collector;
    }

    /** 受理申诉:跑一轮"查当时拦截结论"的 Agent 流程,把链路号写进台账——取证凭据就此钉死 */
    @GetMapping("/appeal")
    public Mono<Map<String, Object>> appeal(String complaint) {
        return Mono.fromCallable(() -> {
            // 剧本:第 1 轮模型调 queryRiskDecision 调取拦截结论,第 2 轮汇总——结论文本定死可对照
            stub.script(List.of(
                    stub.toolCall("queryRiskDecision", new RiskDecisionTool.AppealArgs(complaint)),
                    stub.text("申诉 " + complaint + " 复核完成：原拦截依据已调取（CODE-4029），进入人工复核队列")));
            AgentFlowService.FlowResult flow = flowService.run("申诉 " + complaint + " 请调取当时的拦截依据");
            // flow.traceId() 是本请求的链路号:受理动作与链路号在同一个方法里完成,"忘了落"不可能发生
            // 落库动作:台账行带着链路号——这就是决策点 3"巡检/审计记录存 traceId"的 demo 形态
            AuditRow row = new AuditRow("AR-%04d".formatted(seq.incrementAndGet()), complaint, flow.traceId());
            // recordNo 只是台账的行号凭证:反查的钥匙是 traceId,行号给人看(工单回执上印的就是它)
            ledger.put(flow.traceId(), row);
            // 同号即同键:同一请求重复受理也只是覆盖自己那行——幂等来自 key 的选择
            Map<String, Object> body = new LinkedHashMap<>();
            // 响应五键:登记号/申诉号/链路号是台账面,ledgerSize/eventCount 是"凭据入库了"的旁证
            body.put("recordNo", row.recordNo());
            body.put("complaintNo", row.complaintNo());
            body.put("traceId", row.traceId());
            body.put("ledgerSize", ledger.size());
            body.put("eventCount", flow.events().size());
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 凭链路号反查:台账行(登记号/申诉号) + 组内事件阶段序列——申诉调证接口的 demo 形态;
     *  参数名 traceId 就是 API 契约:工单系统存了链路号,这里就能一键调证 */
    @GetMapping("/appeal/recall")
    public Map<String, Object> recall(String traceId) {
        // 台账与事件两路都按同一个 traceId 取:行在、组也在才算"证据链完整"
        AuditRow row = ledger.get(traceId);
        List<AgentEvent> events = collector.drain(traceId);
        // 阶段序列按入账顺序排列:LLM→TOOL→LLM→CHAT_CLIENT(一轮工具的标准形状)
        List<String> phases = new ArrayList<>();
        events.forEach(e -> phases.add(e.phase()));
        Map<String, Object> body = new LinkedHashMap<>();
        // recordNo/complaintNo 缺查时为 null:调用方(工单系统)按 found 分流,null 不参与判读
        // found 是失败关闭口径:查无此行或组空,都如实报 false,不编造"大致当时"的证据
        body.put("found", row != null && !events.isEmpty());
        body.put("recordNo", row == null ? null : row.recordNo());
        body.put("complaintNo", row == null ? null : row.complaintNo());
        body.put("eventCount", events.size());
        body.put("phases", phases);
        return body;
    }
}
```

验证（受理申诉 → 凭返回的 traceId 调证）：

```bash
curl -s "http://localhost:$PORT/test166/appeal?complaint=AP-2101"
T2=$(curl -s "http://localhost:$PORT/test166/appeal?complaint=AP-2101" | python3 -c "import json,sys;print(json.load(sys.stdin)['traceId'])")
curl -s "http://localhost:$PORT/test166/appeal/recall?traceId=$T2"
```

第一段预期输出（受理落账；traceId 以实测为准）：

```text
{"recordNo":"AR-0001","complaintNo":"AP-2101","traceId":"6b019399d509cb5556d434ba1f7e6427","ledgerSize":1,"eventCount":4}
```

第二段预期输出（凭号调证）：

```text
{"found":true,"recordNo":"AR-0001","complaintNo":"AP-2101","eventCount":4,"phases":["LLM","TOOL","LLM","CHAT_CLIENT"]}
```

判读要点：

1. **台账行三列 `recordNo/complaintNo/traceId` 就是"审计表存 traceId"的 demo 形态**：受理动作与落号在同一方法里完成——"忘了落"在结构上不可能发生；
2. **recall 是"行与组同号互证"**：台账行（登记号/申诉号）与收集器组内事件阶段序列（LLM→TOOL→LLM→CHAT_CLIENT）按同一个 traceId 取——"登记了"与"链路在"两件事都验到；
3. **`found:false` 是失败关闭口径**：查无此行或组空都如实报 false——调证接口宁缺毋假；
4. **生产形态**：审计表 `traceId` 列 + 索引，调证从全表扫降为点查——巡检记录表、合规审计表同理（§6.6 决策点 3）。

---

#### 场景三：通信运营商·投诉工单值班——一行日志拉出整条链

**业务现场**：值班员夜里处理工单 TT-20261121-003（用户投诉断网）。工单受理 Agent 的工具在受理时打业务日志，值班员从日志平台看到告警行。
**痛点**：日志里没有链路号，"这行日志对应的完整处理过程是什么"只能靠时间戳人肉对齐。
**落点**：§6.3 ④ 的零代码关联段——`logging.pattern.correlation` 默认 `%correlationId`（渲染为 `[traceId-spanId]`），tracing 桥在 classpath 即生效，一行 yaml 都不用写。
**设计要点**：验证出口是控制台日志；响应体回传 traceId 供与日志行逐字比对——同号即闭环。

控制器全文：

```java
// test/test166/controller/TicketCorrelationController.java —— 场景三:通信运营商投诉工单(日志关联段)
// 本端点的验证出口是控制台日志:工具受理工单时打两行业务日志,Boot 4.1 的关联段
// ([traceId-spanId])零代码自动进每一行——响应体回传的 traceId 与日志行关联段的 traceId
// 同号,读者肉眼即可对上"从一行日志拉出整条链路"的值班场景。
package test.test166.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test166.service.AgentFlowService;
import test.test166.stub.FakeChatModel;
import test.test166.tool.TicketLogTool;

@RestController
@RequestMapping("/test166")
public class TicketCorrelationController {

    /** 流程服务:跑"受理工单"的一轮 Agent 链——工具内部的两行日志才是本场景的验证出口 */
    private final AgentFlowService flowService;

    /** 桩模型:剧本由本控制器塞入,答复文本定死(控制台日志行的链路号与响应体对得上的前提) */
    private final FakeChatModel stub;

    // 本控制器不注入收集器:场景三的出口是控制台日志与响应体,不需要反查端点
    public TicketCorrelationController(AgentFlowService flowService, FakeChatModel stub) {
        this.flowService = flowService;
        this.stub = stub;
    }

    /** 受理工单:工具内两行 log.info 是验证点;响应体回传 traceId 供与控制台逐行比对。
     *  值班现场的闭环:告警日志一行 → 关联段里的 traceId → 全链路 span 树/事件组 */
    @GetMapping("/ticket")
    public Mono<Map<String, Object>> ticket(String no) {
        return Mono.fromCallable(() -> {
            // 剧本:第 1 轮模型发 tool_calls 受理工单(TicketLogTool 打两行业务日志),第 2 轮汇总
            // 剧本两轮:第 1 轮受理(打日志),第 2 轮汇总——两轮的观测都挂在同一 traceId 下
            stub.script(List.of(
                    stub.toolCall("acceptTicket", new TicketLogTool.TicketArgs(no)),
                    stub.text("工单 " + no + " 已受理：骨干网告警已派单，预计 30 分钟内恢复")));
            AgentFlowService.FlowResult flow = flowService.run("工单 " + no + " 用户投诉断网，请受理并派单");
            // 工具内的日志行此刻已落在控制台(工具执行在 call() 内同步完成),关联段同号
            Map<String, Object> body = new LinkedHashMap<>();
            // eventCount=4 也在响应里:值班员顺手就能核对"一轮工具的标准形状"(LLM/TOOL/LLM/CHAT_CLIENT)
            // 链路号回传:拿它与控制台日志行的关联段 [traceId-spanId] 逐字比对——同号即闭环
            body.put("traceId", flow.traceId());
            body.put("eventCount", flow.events().size());
            body.put("answer", flow.answer());
            // 验证指引写进响应体:读者不用回文档翻步骤,响应自己说清楚怎么验证
            body.put("howToVerify", "对照控制台两行『工单受理完成/已派单』日志的关联段与本 traceId 同号");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test166/ticket?no=TT-20261121-003"
```

预期输出（响应体；traceId 以实测为准）：

```text
{"traceId":"6b01939908bb665842bd3790995b1951","eventCount":4,"answer":"工单 TT-20261121-003 已受理：骨干网告警已派单，预计 30 分钟内恢复","howToVerify":"对照控制台两行『工单受理完成/已派单』日志的关联段与本 traceId 同号"}
```

同一时刻控制台出现两行业务日志（时间戳/PID/线程名以实测为准，行结构与关联段格式逐字对照）：

```text
2026-11-21T20:50:33.938+08:00  INFO 78108 --- [oundedElastic-1] [6b01939908bb665842bd3790995b1951-546cf8f38a72a6c3] test.test166.tool.TicketLogTool          : 工单受理完成：TT-20261121-003
2026-11-21T20:50:33.938+08:00  INFO 78108 --- [oundedElastic-1] [6b01939908bb665842bd3790995b1951-546cf8f38a72a6c3] test.test166.tool.TicketLogTool          : 已派单至骨干网维护组，预计 30 分钟内到场
```

判读要点：

1. **两行日志的关联段 `[6b019399…-546cf8f3…]` 与响应体 traceId 同号**——零代码零配置，这就是 §6.5"日志定位演练"的行业现场；
2. **两行日志的 spanId 相同**：都打在工具 span 作用域内——同请求同 span 上下文的直接表现；工具在 boundedElastic 上执行，日志仍带链路号——Hooks 传播在打日志这刻仍然生效；
3. **值班闭环三步**：告警日志一行 → 关联段取 traceId → 事件组/span 树全拉出——"从一行日志定位全链路"的完整动作链，三个出口（日志行、响应体、收集器组）同号互认。

---

#### 场景四：道路救援·派单平台——采样演练台（高采样裁定与"no-trace"的边界）

**业务现场**：道路救援平台每单派单请求价值极高（一次拖车调度），漏一条链路就少一份复盘证据——平台按决策点 1 配全采样 `probability=1.0`。
**痛点**：采样开关配错（或抄了通用微服务的 0.05）会抽签丢链路；而"采样关闭之后到底丢了什么"，多数团队答不清。
**落点**：§6.2 的采样配置 + 一个四档演练台把采样机制的三种面貌一次看完：正身（全采样）、程序化全采样支、程序化不采样支、无观测现场。
**设计要点**：演练台程序化自建 `brave.Tracing`（property 管不到程序化这支——这正是 property 的下层机制本体）；`traceId128Bit(true)` 与正身同宽。

控制器全文：

```java
// test/test166/controller/SamplingLabController.java —— 场景四:道路救援派单平台的采样演练台
// 三档并排对照,一端点看完采样机制的三种面貌:
// app 档 = 自动装配正身(probability=1.0,当前 HTTP 请求的 span);
// labAlways 档 = 程序化全采样支(Sampler.ALWAYS_SAMPLE——property 的下层机制本体);
// labNever 档 = 程序化不采样支(Sampler.NEVER_SAMPLE):span 还在但 isNoop=true、sampled=false;
// noSpanCase 档 = 无观测现场:currentSpan() 返回 null,收集器只能记 no-trace(判空纪律的出处)。
package test.test166.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test166.config.TraceKitConfig;

@RestController
@RequestMapping("/test166")
public class SamplingLabController {

    /** app 正身的 tracer:自动装配支,采样率来自 management.tracing.sampling.probability */
    private final Tracer tracer;

    /** 演练台:两支程序化 Brave Tracing(全采样/不采样)——TraceLab record 载体,不是 Tracer 类型 Bean */
    private final TraceKitConfig.TraceLab lab;

    public SamplingLabController(Tracer tracer, TraceKitConfig.TraceLab lab) {
        this.tracer = tracer;
        this.lab = lab;
    }

    /** 演练端点:四档一响应,采样机制的三种面貌(正身/全采/不采/无 span)一次看完;
     *  道路救援现场:每单救援价值极高,漏一条链都影响复盘——app 档全采样就是它的裁定 */
    @GetMapping("/sampling/lab")
    public Mono<Map<String, Object>> lab() {
        return Mono.fromCallable(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            // app 档:请求正身的 span(全采样生效的直接证据——traceId 真实且非 noop)
            body.put("app", probeCurrent(tracer));
            // 两支演练档:同一套探针,只有采样器不同——行为差异就是采样机制的差异
            body.put("labAlways", probeWithSpan(lab.always()));
            body.put("labNever", probeWithSpan(lab.never()));
            // 无观测档:演练台不挂任何 span 作用域时,currentSpan() 是 null → 收集器记 no-trace
            // 演练台此刻没有自己的现役 span(作用域只在 probeWithSpan 内短暂存在):
            // 这一档是"无观测"的本来面目——收集器的 no-trace 分支为它而设
            Map<String, Object> noSpan = new LinkedHashMap<>();
            // 判空先于取值:currentSpan() 的 null 是"无观测"的信号,不是异常——按纪律转 no-trace
            noSpan.put("currentSpanNull", lab.always().currentSpan() == null);
            noSpan.put("collectorWouldRecord", lab.always().currentSpan() == null ? "no-trace" : "（有 span）");
            body.put("noSpanCase", noSpan);
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 探针①:读"当前这支 tracer"的现役 span(app 档用)——判空后取 traceId 与 isNoop */
    private Map<String, Object> probeCurrent(Tracer which) {
        Span span = which.currentSpan();
        Map<String, Object> view = new LinkedHashMap<>();
        // 判空纪律(篇 §6.3 规格卡):无当前 span 时返回 null,直接 .context() 就是 NPE 现场
        view.put("traceId", span == null ? "no-trace" : span.context().traceId());
        view.put("isNoop", span != null && span.isNoop());
        return view;
    }

    /** 探针②:开一支新 span 挂进作用域再读(lab 两档用)——withSpan 是 javap 实证的作用域入口 */
    private Map<String, Object> probeWithSpan(Tracer which) {
        // nextSpan 从当前上下文派生(演练台此刻无上下文 → 根 span);start 后才有"当前"可言
        Span span = which.nextSpan().name("lab-probe");
        span.start();
        try (Tracer.SpanInScope scope = which.withSpan(span)) {
            Span current = which.currentSpan();
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("traceId", current.context().traceId());
            // isNoop 与 sampled 是采样决策的两个侧面:noop=数据不落任何后端,sampled=决策布尔
            view.put("isNoop", current.isNoop());
            view.put("sampled", current.context().sampled());
            return view;
        } finally {
            span.end();   // scope 管挂载,end 管闭合——漏一个就漏一半(14 夹正本的纪律)
        }
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test166/sampling/lab"
```

预期输出（traceId 值以实测为准；isNoop/sampled/currentSpanNull 布尔量逐字节可复现）：

```text
{"app":{"traceId":"6b0193994689f0444e22e2940ced38a1","isNoop":false},"labAlways":{"traceId":"6b01939929622475e4c99f30d0ee830d","isNoop":false,"sampled":true},"labNever":{"traceId":"6b019399fdf8d659aca91cb0290a201a","isNoop":true,"sampled":false},"noSpanCase":{"currentSpanNull":true,"collectorWouldRecord":"no-trace"}}
```

判读要点：

1. **app 档 `isNoop:false` 且 traceId 真实**——`probability=1.0` 生效，每条请求都留下链路（道路救援的裁定：单请求价值高 → 高采样，与传统高 QPS 微服务 0.05 思路相反）；
2. **labNever 档是本节最重要的实证**：`NEVER_SAMPLE` 下 span **仍在**——`isNoop:true`、`sampled:false`、traceId 仍是随机串。**采样关闭 ≠ traceId 变 no-trace**：noop 的含义是"数据不落任何后端"，不是"没有号"；`"no-trace"` 只属于**无观测**现场（`noSpanCase` 档 `currentSpanNull:true`——收集器判空分支的出处）；
3. **演练台为什么程序化**：`management.tracing.sampling.probability` 只管自动装配那一支；`brave.Tracing.newBuilder().sampler(...)` 就是 property 背后发生的事——演示它等于把配置键翻到了机制层；
4. **宽度陷阱（本批实测）**：程序化 `Tracing` 默认 64 位 traceId（16 位 hex）、Boot 自动装配正身默认 128 位（32 位 hex）——演练台不设 `traceId128Bit(true)` 会"变窄"，与正身对不上格式。

---

#### 场景五：供应链·多级采购协同——按号归单与两请求隔离

**业务现场**：供应链平台同一天处理多单采购复核。每单受理走一次 Agent 流程（供应商资质复核），单据回执上印着链路号；后来采购方投诉 PO-9101 这单，拿着回执上的号来调证。
**痛点**：多单事件全混一锅——没有"按单归组"的机制，反查要靠翻日志猜。
**落点**：`AgentEvent` 的 traceId 字段 + 收集器按号分组（§6.3 ②③）：一单一请求 → 一条链 → 一组事件；隔离的边界是 **HTTP 请求**。
**设计要点**：TOOL 事件 detail 带单号——查到的组属于哪一单，detail 就是凭据；两请求的 distinct 断言由两份响应一比即知。

控制器全文：

```java
// test/test166/controller/ProcureGroupController.java —— 场景五:供应链多级采购协同(分组与隔离)
// 一单一请求:每次 /procure 是一条独立的 HTTP 请求 → 独立链路号(隔离的边界是请求,不是流程——
// 同一请求里连跑两单会共享一条链,那是链路定义的另一面)。投诉来了,凭单据上的链路号反查,
// recall 把本单的阶段序列与 TOOL 事件摘要带回来——"反查到具体哪一单"的数据面。
package test.test166.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test166.obs.AgentEvent;
import test.test166.obs.AgentEventCollector;
import test.test166.service.AgentFlowService;
import test.test166.stub.FakeChatModel;
import test.test166.tool.PurchaseCheckTool;

@RestController
@RequestMapping("/test166")
public class ProcureGroupController {

    /** 流程服务:跑"供应商复核"的一轮 Agent 链,顺手取本单的链路号 */
    private final AgentFlowService flowService;

    /** 桩模型:剧本由本控制器按单塞入——TOOL 事件 detail 里的单号由此而来 */
    private final FakeChatModel stub;

    /** 共享收集器:buffer 按 traceId 分组——反查端点的数据面(篇 §6.3 ③ 的分组纪律) */
    private final AgentEventCollector collector;

    public ProcureGroupController(AgentFlowService flowService, FakeChatModel stub, AgentEventCollector collector) {
        this.flowService = flowService;
        this.stub = stub;
        this.collector = collector;
    }

    /** 单单受理:一条请求一条链——traceId 就是这单采购在观测世界的身份证;
     *  隔离判据(两请求 distinct)由文档判读承担:两份响应的 traceId 一比即知。
     *  注意边界:同一 HTTP 请求里连跑两单,两单会共享一条链——隔离的单位是请求 */
    @GetMapping("/procure")
    public Mono<Map<String, Object>> procure(String po) {
        return Mono.fromCallable(() -> {
            // 剧本按单生成:toolCall 参数带单号 → TOOL 事件 detail 落单号;汇总轮文本也带单号
            stub.script(List.of(
                    stub.toolCall("checkSupplier", new PurchaseCheckTool.PoArgs(po)),
                    stub.text("采购单 " + po + " 供应商复核通过，允许下单；整单轨迹可凭链路号回溯")));
            AgentFlowService.FlowResult flow = flowService.run("采购单 " + po + " 请复核供应商资质");
            // 本请求的组此刻已在收集器里,key = flow.traceId():谁反查都查得回,组间互不可见
            // (run 内部先取号再拉组,两步同一 traceId——组与号在服务里就钉死,控制器不用再对)
            Map<String, Object> body = new LinkedHashMap<>();
            // 单号与链路号成对回传:业务面(po)与观测面(traceId)在这一口钉在一起
            body.put("po", po);
            // 链路号回传给业务方:打印在单据/回执上,投诉反查时就是凭据(决策点 3 的业务面)
            body.put("traceId", flow.traceId());
            body.put("eventCount", flow.events().size());
            // answer 是业务答复:采购方先看结论,traceId 留给"事后要查"的时刻
            body.put("answer", flow.answer());
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 凭链路号反查某一单:阶段序列 + TOOL 事件摘要(detail 带单号)——串台与否看这里;
     *  供应链投诉现场:采购方拿着单据上的 traceId 来问,这一口就是调证接口 */
    @GetMapping("/procure/recall")
    public Map<String, Object> recall(String traceId) {
        // 组内事件按入账顺序:LLM→TOOL→LLM→CHAT_CLIENT(一轮工具的标准形状)
        List<AgentEvent> events = collector.drain(traceId);
        // drain 是点查:给错号返回空列表(found:false),给对号只回本单——组间隔离由分组机制兜住
        // phases 按入账顺序:LLM→TOOL→LLM→CHAT_CLIENT 与 fulfil/appeal 的组同形(同一条装配链)
        List<String> phases = new ArrayList<>();
        events.forEach(e -> phases.add(e.phase()));
        // TOOL 事件摘要:detail 里带着采购单号——查到的组属于哪一单,它就是凭据
        String toolDetail = events.stream()
                .filter(e -> "TOOL".equals(e.phase()))
                .findFirst()
                .map(AgentEvent::detail)
                .orElse("");   // 一轮工具恰一个 TOOL 事件:findFirst 语义与形状互为印证
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("found", !events.isEmpty());
        body.put("count", events.size());
        body.put("phases", phases);
        body.put("toolDetail", toolDetail);
        return body;
    }
}
```

验证（两单各一次请求 → 各自凭号反查）：

```bash
curl -s "http://localhost:$PORT/test166/procure?po=PO-9101"
curl -s "http://localhost:$PORT/test166/procure?po=PO-9102"
curl -s "http://localhost:$PORT/test166/procure/recall?traceId=<PO-9101响应里的traceId>"
curl -s "http://localhost:$PORT/test166/procure/recall?traceId=<PO-9102响应里的traceId>"
```

PO-9101 预期输出（traceId 以实测为准）：

```text
{"po":"PO-9101","traceId":"6b019399b6b79b4b2ee11165203ec9e4","eventCount":4,"answer":"采购单 PO-9101 供应商复核通过，允许下单；整单轨迹可凭链路号回溯"}
```

PO-9102 预期输出（traceId 以实测为准）：

```text
{"po":"PO-9102","traceId":"6b019399dbc0eb54c27b79d620f39a5d","eventCount":4,"answer":"采购单 PO-9102 供应商复核通过，允许下单；整单轨迹可凭链路号回溯"}
```

PO-9101 的反查预期输出（traceId 传的是 PO-9101 那条）：

```text
{"found":true,"count":4,"phases":["LLM","TOOL","LLM","CHAT_CLIENT"],"toolDetail":"参数={\"poNo\":\"PO-9101\"} 结果=\"采购单 PO-9101：供应商 SQ-214 资质复核通过，允许下单\""}
```

PO-9102 的反查预期输出（traceId 传的是 PO-9102 那条）：

```text
{"found":true,"count":4,"phases":["LLM","TOOL","LLM","CHAT_CLIENT"],"toolDetail":"参数={\"poNo\":\"PO-9102\"} 结果=\"采购单 PO-9102：供应商 SQ-214 资质复核通过，允许下单\""}
```

判读要点：

1. **两请求两链路**：两份受理响应的 traceId 不同（`6b019399b6b7…` vs `6b019399dbc0…`，以你的实测为准）——隔离的边界是 HTTP 请求；同一请求里连跑两单会共享一条链，那是链路的定义、不是串台；
2. **反查凭 detail 验归属**：`toolDetail` 带着单号——查到的组属于哪一单，它就是凭据；给错号（或没跑过的号）`found:false`，组间互不可见；
3. **组内形状与场景一同形**（LLM→TOOL→LLM→CHAT_CLIENT）：同一条装配链发出的观测，形状天然一致——形状异动即装配异动；
4. **单据上印 traceId 是决策点 3 的业务面**：链路号回传给业务方，"投诉反查到具体哪一单"才有钥匙。

---

#### 场景六：智慧楼宇·冷机群控——Hooks 开关的断链对照

**业务现场**：楼宇冷机群控的问答链路跑在 WebFlux 上，编排层把推理步骤切到 boundedElastic 工作线程执行（仿真实群里"调度线程 + 执行线程"的分工）。
**痛点**：切线程之后链路号蒸发——下游事件与日志各记各的号，"哪次群控决策用了哪条推理"串不起来。**桥接开关不开，切换线程即断链**（§6.9 不适用场景最后一条的现场版）。
**落点**：§6.3 ① 的开关实验：同一个"切线程读链路号"的探针，开着 Hooks 与关掉 Hooks 各跑一次——差异就是开关的价值。
**设计要点**：三步探针用同一个 `readTraceId()`（开关只改变"哪个线程在读"，不改变读法）；无传播探针跑一次性虚拟线程避免复用残留；全局开关"正常路径在 map 里先复原、异常路径 doFinally 兜底"。

控制器全文：

```java
// test/test166/controller/HooksLabController.java —— 场景六:智慧楼宇冷机群控(Hooks 开关对照)
// 篇 §6.3 ① 的开关实验:同一个"切到别的线程读链路号"的探针,开着 Hooks 能读到本请求的
// traceId(不断链),关掉 Hooks 再切即读空(no-trace)——断链现场一览无余。开关是全局的,
// 正常路径在 map 里"先复原再读状态"、异常路径靠 doFinally 兜底复原;无传播探针跑在
// 一次性虚拟线程上,避免工作线程复用残留干扰断言。
package test.test166.controller;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test166")
public class HooksLabController {

    /** 自动装配正身 tracer:读的就是本请求那条链——三步探针用的都是它;
     *  刻意不用演练台的两支:场景六要证明的是"本应用自己的链跨不跨线程" */
    private final Tracer tracer;

    public HooksLabController(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 开关对照:同一条"切线程读链路号"的探针,Hooks 开/关各跑一次,断言差异就是开关的价值 */
    @GetMapping("/hooks/probe")
    public Mono<Map<String, Object>> probe() {
        // 第 0 步:请求线程(EventLoop)此刻的链路号——与跨线程探针比对,"同号"断言才有基准
        String requestThreadTraceId = readTraceId();
        // 第 1 步:开着 Hooks(Hooks 是 main 第一行开的)切到 boundedElastic 读链路号——不断链;
        // 订阅发生在请求作用域内,ThreadLocal 快照随订阅过河(micrometer ObservationThreadLocalAccessor)
        Mono<String> withPropagation = Mono.fromCallable(this::readTraceId)
                .subscribeOn(Schedulers.boundedElastic());
        return withPropagation.flatMap(crossThread -> {
            // 第 2 步:全局关掉 Hooks,再切到一次性虚拟线程读——预期 no-trace(断链现场);
            // 关掉之后的新订阅不带快照,新线程上 ThreadLocal 是空的 → 判空纪律转 no-trace
            Hooks.disableAutomaticContextPropagation();
            ExecutorService virtualThreads = Executors.newVirtualThreadPerTaskExecutor();
            Mono<String> withoutPropagation = Mono.fromCallable(this::readTraceId)
                    .subscribeOn(Schedulers.fromExecutorService(virtualThreads))
                    // 线程回收与异常兜底复原放 doFinally;正常路径的复原在下面 map 里先做——
                    // doFinally 在 map 之后才跑,"先复原再读状态"只能在 map 里完成
                    .doFinally(signal -> {
                        virtualThreads.shutdownNow();
                        Hooks.enableAutomaticContextPropagation();
                    });
            return withoutPropagation.map(afterOff -> {
                // 复原全局开关:后续场景还在同一进程里跑(复原是幂等的,重复 enable 无害)
                Hooks.enableAutomaticContextPropagation();
                Map<String, Object> body = new LinkedHashMap<>();
                // 结构断言 1:请求线程与 boundedElastic 读到同一条链(传播生效)——值随机,相等确定
                body.put("requestThreadTraceId", requestThreadTraceId);
                body.put("crossThreadTraceId", crossThread);
                body.put("joinedTrace", requestThreadTraceId.equals(crossThread));
                // 结构断言 2:关掉 Hooks 再切线程 = no-trace(断链现场)
                body.put("afterDisable", afterOff);
                body.put("restored", Hooks.isAutomaticContextPropagationEnabled());
                return body;
            });
        });
    }

    /** 探针:当前线程上的链路号——null 判空→no-trace,与收集器的 currentGroup 同一条纪律;
     *  三步探针调的都是它:开关只改变"哪个线程在读",不改变读法 */
    private String readTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test166/hooks/probe"
```

预期输出（traceId 值以实测为准；joinedTrace/afterDisable/restored 逐字节可复现）：

```text
{"requestThreadTraceId":"6b01939a16d5bc82723b949bf17a63a0","crossThreadTraceId":"6b01939a16d5bc82723b949bf17a63a0","joinedTrace":true,"afterDisable":"no-trace","restored":true}
```

判读要点：

1. **`joinedTrace=true`**：请求线程（EventLoop）与 boundedElastic 读到**同一条链**——`Hooks.enableAutomaticContextPropagation()` 在 main 第一行开启后，ThreadLocal 快照随订阅过河；
2. **`afterDisable:"no-trace"` 是断链现场**：全局关掉 Hooks 后，新订阅不带快照，一次性虚拟线程上 ThreadLocal 是空的——`tracer.currentSpan()` 返回 null，判空纪律转 no-trace。WebFlux 链路"切线程就断号"的事故，多数是这颗开关没开；
3. **`restored:true` 是全局开关的复原纪律**：Hooks 是进程级全局状态——正常路径在 map 里"先复原再读状态"（`doFinally` 在 map 之后才跑），异常路径由 `doFinally` 兜底复原；
4. **一次 curl 三步探针**：第 0 步读请求线程、第 1 步开态切 boundedElastic、第 2 步关态切一次性虚拟线程——同一支探针对比出开关的全部价值。

---

❓ **一问自查**：六个场景各自把 traceId 贯穿的哪条纪律钉成了机器证据？（判据：场景一 → 跨服务 `joinedTrace=true` + `traceparent` 头取证，Boot 4.1 默认 W3C 格式不是 b3；场景二 → 台账行与事件组同号互证，`found:false` 失败关闭；场景三 → 关联段 `[traceId-spanId]` 零代码进日志，两行同号同 spanId；场景四 → `NEVER_SAMPLE` 是 `isNoop=true` 的 noop span 而非 no-trace，"no-trace" 只属于无观测；场景五 → 两请求两链路 distinct，recall 凭号点查 `toolDetail` 带单号；场景六 → Hooks 开关对照：开着跨线程同号、关掉 no-trace、`restored=true` 复原。一句话收束：**traceId 的值永远随机，纪律永远确定——同请求同号、跨服务续链、跨线程不断、采样关了号还在、落库才有钥匙——这五问在六个行业里是同一件事。**）

## 6.9 适用场景与不适用场景

**✅ 适用场景**：

- 报障时"从日志一行定位全链路"——Boot 4.1 的 `%correlationId` 关联段让日志自动带链路号，零代码接入；
- 跨阶段因果归因——CHAT_CLIENT/LLM/TOOL 事件与 Zipkin span 树用同一 traceId 串成"一条请求的一生"；
- 审计反查——巡检记录表/审计表存 traceId，出质量问题（如 LLM 给错结论误导交接）可反查当时完整链路与 prompt；
- 制定 Agent 服务的采样策略——单请求价值高 → 全采样/高采样（0.5+），与传统高 QPS 微服务 0.05 思路相反；
- 既存观测管线的零改动升级——TracingObservationHandler 只是 Registry 上又一个消费者，事件流/Convention/Filter 原样工作。

**❌ 不适用场景**：

- 从 `Observation.Context` 取 traceId——铁律：Context 无此方法，只从 `Tracer.currentSpan().context()` 取；
- 把"sampling.probability=0 演练"当成"号会变 `no-trace`"来教——实测：0.0 是 noop span，号面仍在（随机 traceId 照常进事件流与日志），消失的是上报面（数据不落任何后端）；容量演练按 `isNoop`/`sampled` 两布尔判读；
- Brave 桥与 OTel 桥混用——两套 bridge 并存没有意义，按既有监控栈二选一；
- 高 QPS 通用微服务照搬全采样——非 Agent 服务仍适用 0.05~0.2 常规采样率；
- Reactor 链不开 `Hooks.enableAutomaticContextPropagation()` 就指望跨线程串联——桥接不开，切换线程即断链。

## 6.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| Trace = 特殊 Handler | TracingObservationHandler 挂进 Registry，观测事件投影为 span 树——不是另一套体系 |
| micrometer-tracing-bridge-brave | Brave 桥依赖：引入即自动装配，既有 Handler/Convention/Filter 零改动受益 |
| Hooks.enableAutomaticContextPropagation() | Reactor Context ↔ ThreadLocal 桥接，WebFlux 跨线程链路不断的关键开关 |
| Tracer.currentSpan() | 取 traceId 的唯一正道：span.context().traceId()；无 span 时为 null → no-trace |
| %correlationId 关联段 | Boot 4.1 默认 `logging.pattern.correlation=%correlationId`，渲染为 `[traceId-spanId]`；自定义 pattern 须保留 `${LOG_CORRELATION_PATTERN:-}` |
| 采样率策略 | Agent 服务高采样（单请求价值高）；生产常规 0.05~0.2；0.0 → 全部 noop（号还在，数据不落任何后端） |
| traceId 落库 | 巡检/审计记录存 traceId——质量问题时反查链路与 prompt 的钥匙（合规刚需） |

### 合上书自测（先答再回正文核对）

1. `tracer.currentSpan()` 什么时候返回 null？`currentGroup()` 里如果不判空，采样关闭时会在哪一行出什么问题？
2. 为什么"从 `Observation.Context` 拿 traceId"是死路？正确的三层调用链是什么？
3. `management.tracing.sampling.probability` 不配时默认多少？设成 0.0 后事件流与日志各自变成什么样？
4. `Hooks.enableAutomaticContextPropagation()` 为什么必须放 main 第一行？放到第一个请求进来之后才调用会怎样？
5. Brave 桥与 OTel 桥的选型判据是什么？为什么两套混用没有意义？

**下一篇**：[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]——观测变指标，补上聚合视角。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §6.8 企业级应用场景（15 行行业速查总表〔跨境电商订单履约链路/支付风控申诉取证/通信运营商投诉工单值班/道路救援派单平台/供应链多级采购协同/智慧楼宇冷机群控/货运代理订舱问答/企业 HR 共享服务政策问答/客服外包 BPO 质检对账/铁路货运请车审批问答/网约车安全专线/城市燃气抢修工单问答/医药流通 GSP 冷链问答/演出票务开售咨询 Bot/全行业 trace 接入评审——行业+落点组合与 00-05 关场景节零重复，视角 = traceId 跨服务贯穿的行业现场〕+ 6 场景 × test166 单 Boot 工程一次冷启按序 curl 全跑完：①跨境电商订单履约——工具经真实 HTTP 自调用"订单服务"端点，joinedTrace=true + traceparent 头取证（**Boot 4.1 + brave 6.3.1 默认织 W3C traceparent 非 b3**），三段事件 LLM→TOOL→LLM→CHAT_CLIENT 全带同号 allEventsSameTrace=true + 1 张跨服务贯穿时序图；②支付风控申诉取证——决策点 3 落库的台账形态：受理即落 traceId（recordNo/complaintNo/traceId 三列），recall 凭号点查台账行+事件组互证，found:false 失败关闭；③通信运营商值班——logging.pattern.correlation 关联段零代码进日志，两行业务日志 [traceId-spanId] 与响应体 traceId 同号同 spanId；④道路救援采样演练台——四档一响应（app 正身/程序化 ALWAYS/程序化 NEVER/无观测），实证 **NEVER_SAMPLE 下 span 仍在（isNoop=true、sampled=false、traceId 仍是随机串）——采样关闭 ≠ no-trace，no-trace 只属于无观测**（currentSpanNull=true），另实证程序化 Tracing 默认 64 位 traceId、Boot 正身默认 128 位（traceId128Bit(true) 对齐）；⑤供应链多级采购——一单一请求一条链，两请求 traceId distinct，recall 凭号点查 toolDetail 带单号（隔离边界=HTTP 请求）；⑥智慧楼宇 Hooks 开关对照——同支探针三步：请求线程与 boundedElastic 同号（joinedTrace=true）/关掉后一次性虚拟线程 no-trace（断链现场）/restored=true（map 内先复原再读状态 + doFinally 兜底）；零真实 LLM——FakeChatModel 剧本桩只覆写 call(Prompt) 唯一 abstract〔javap 实证〕+ getOptions() 返回 DefaultToolCallingChatOptions；实跑取证：五次冷启动（58220/58304/58571/58593/58617）+ trace 值归一化后 11 份输出（10 JSON+1 日志段）逐字节一致；19 个源码块（pom/yaml/18 java）与 /tmp/test166 盘上文件程序化逐字节 diff 全 MATCH；铁律 0 javap/sources 补证：brave.Tracing.newBuilder().sampler/traceId128Bit、brave.sampler.Sampler.ALWAYS_SAMPLE/NEVER_SAMPLE、BraveTracer 两参构造（brave.Tracer + BraveCurrentTraceContext.fromBrave）、BraveAutoConfiguration.braveSampler/braveTracerBridge 装配面、Hooks.isAutomaticContextPropagationEnabled、Span.isNoop/context().sampled()、JsonSchemaGenerator.generateForMethodInput 按"参数名=JSON 键"生成 schema + MethodToolCallback.buildMethodArguments 按参数名提取（**实证新知：@Tool 方法参数按"参数名=JSON 键"绑定——record 参数会被按名 miss 成 null，工具方法须收简单参数、record 只作线格式信封；00-05 关工具体均不读参数故未触发**）；Boot 4.1 拆模块实证两条：WebClient.Builder 自动装配在 spring-boot-webclient 模块（webflux starter 不带）、ServerPortInfoApplicationContextInitializer 在 spring-boot-web-server 模块自动注册（local.server.port 运行期可读）；原 §6.8-6.9 顺移 §6.9-6.10（篇内自引零受累——本篇 §6.x 自引仅 §6.2/§6.3/§6.4/§6.6 形态且均在插入点前；全库对本篇引用三形态残留扫描零越界：01 篇 §6.2、03 篇 §6.4、12 篇 §6.6、14 夹 06 篇 §6.3 均在插入点前，§6.8/§6.9 全库零引用）；**顺带实证修正 4 处预存口径**（probability=0 双路实测——property 路径重启实测 + 演练台 Sampler 路径，两路一致）：§6.3 规格卡 currentSpan 行「未采样→返回 null」改为「未采样→noop span 非 null」（消除与同卡 isNoop 行的自相矛盾）、§6.5 采样验证行「事件流变 no-trace/日志占位为空」改为「号面仍在（noop span 随机号照常流动、关联段照常渲染），消失的是上报面」、§6.9 不适用第二条同步改判读口径（isNoop/sampled 两布尔）、§6.10 采样率策略行「0.0→全部 no-trace」改「0.0→全部 noop」；篇尾补建变更史（本篇原无）
