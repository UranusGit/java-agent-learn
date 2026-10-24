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
| Tracer.currentSpan | `currentSpan()` | `Span` | **无当前 span（未采样/无观测）时返回 null**——必须判空 |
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
| 采样验证 | `probability` 改 0.0 重启再调 | 事件流 traceId 变 `no-trace`（无当前 span），日志占位为空——理解采样对观测面的影响 |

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

## 6.8 适用场景与不适用场景

**✅ 适用场景**：

- 报障时"从日志一行定位全链路"——Boot 4.1 的 `%correlationId` 关联段让日志自动带链路号，零代码接入；
- 跨阶段因果归因——CHAT_CLIENT/LLM/TOOL 事件与 Zipkin span 树用同一 traceId 串成"一条请求的一生"；
- 审计反查——巡检记录表/审计表存 traceId，出质量问题（如 LLM 给错结论误导交接）可反查当时完整链路与 prompt；
- 制定 Agent 服务的采样策略——单请求价值高 → 全采样/高采样（0.5+），与传统高 QPS 微服务 0.05 思路相反；
- 既存观测管线的零改动升级——TracingObservationHandler 只是 Registry 上又一个消费者，事件流/Convention/Filter 原样工作。

**❌ 不适用场景**：

- 从 `Observation.Context` 取 traceId——铁律：Context 无此方法，只从 `Tracer.currentSpan().context()` 取；
- `sampling.probability=0` 的容量演练——无当前 span 时事件流变 `no-trace`，链路面整体消失（观测与采样强耦合）；
- Brave 桥与 OTel 桥混用——两套 bridge 并存没有意义，按既有监控栈二选一；
- 高 QPS 通用微服务照搬全采样——非 Agent 服务仍适用 0.05~0.2 常规采样率；
- Reactor 链不开 `Hooks.enableAutomaticContextPropagation()` 就指望跨线程串联——桥接不开，切换线程即断链。

## 6.9 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| Trace = 特殊 Handler | TracingObservationHandler 挂进 Registry，观测事件投影为 span 树——不是另一套体系 |
| micrometer-tracing-bridge-brave | Brave 桥依赖：引入即自动装配，既有 Handler/Convention/Filter 零改动受益 |
| Hooks.enableAutomaticContextPropagation() | Reactor Context ↔ ThreadLocal 桥接，WebFlux 跨线程链路不断的关键开关 |
| Tracer.currentSpan() | 取 traceId 的唯一正道：span.context().traceId()；无 span 时为 null → no-trace |
| %correlationId 关联段 | Boot 4.1 默认 `logging.pattern.correlation=%correlationId`，渲染为 `[traceId-spanId]`；自定义 pattern 须保留 `${LOG_CORRELATION_PATTERN:-}` |
| 采样率策略 | Agent 服务高采样（单请求价值高）；生产常规 0.05~0.2；0.0 → 全部 no-trace |
| traceId 落库 | 巡检/审计记录存 traceId——质量问题时反查链路与 prompt 的钥匙（合规刚需） |

### 合上书自测（先答再回正文核对）

1. `tracer.currentSpan()` 什么时候返回 null？`currentGroup()` 里如果不判空，采样关闭时会在哪一行出什么问题？
2. 为什么"从 `Observation.Context` 拿 traceId"是死路？正确的三层调用链是什么？
3. `management.tracing.sampling.probability` 不配时默认多少？设成 0.0 后事件流与日志各自变成什么样？
4. `Hooks.enableAutomaticContextPropagation()` 为什么必须放 main 第一行？放到第一个请求进来之后才调用会怎样？
5. Brave 桥与 OTel 桥的选型判据是什么？为什么两套混用没有意义？

**下一篇**：[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]——观测变指标，补上聚合视角。
