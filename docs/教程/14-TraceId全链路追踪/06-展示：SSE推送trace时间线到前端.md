# 展示：SSE 推送 trace 时间线到前端

> **定位**：traceId 至此都在后端（日志/响应头/档案）。本关把它**推到用户眼前**：SSE 流里每个 Agent 阶段事件都带 traceId，前端渲染成时间线——"看得见的 Agent"是工业产品的标配体验，也是本系列综合实战关的展示层。技术主线：**不新建收集器**——把 [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流] 建体、05 关加 SSE、06 关接 Tracer 的 `AgentEventCollector`（唯一设施，[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] 终态）直接当 **trace 时间线**用，本关只补"耗时"这个时间线刻度（elapsedMillis 计时）+ trace 事件的展示语义，再挂一个独立 SSE 端点。
>
> **读者画像**：完成 00-05 关；**须先读过**教程 13-Observation可观测 的 03/05 两篇（本关直接复用其唯一设施 AgentEventCollector 与 SSE 推送机制，无设施细节讲解——跳读会导致代码看不懂）。
>
> **前置阅读**：[教程 13-Observation可观测/05-前端展示：SSE推送观测时间线]（设施与 SSE 机制）、[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]（traceId 字段与 Tracer 接入）、[教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流]。


## 6.1 目标形态

用户在页面发问后，右侧实时长出时间线（每条含阶段/耗时/traceId）：

```text
● HTTP 请求进入        traceId=64f8a1c2...
● Agent 规划中         +0.3s
● 🔧 工具 getCurrentTime  +1.2s  ✓
● 远程服务 backend/time   +0.4s  ✓   （05 关的下游调用也进时间线）
● ✍ 生成回答中         +2.0s
✓ 完成                  共 3.9s   [复制 traceId]
```

价值：用户遇到"答错/超慢"时点【复制 traceId】报障——**排障入口从"工程师 grep 日志"前移到"用户一键报号"**（04 关 X-Trace-Id 的流式版）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 后端
        O["Observation 生命周期"] --> H["AgentEventCollector<br/>（Handler，05夹03关建）"]
        H --> S["Sinks.many 聚合<br/>replay(64) 广播"]
        S --> E["GET /trace/events<br/>SSE 端点"]
    end
    E -->|"data: 阶段事件+traceId"| F["前端 EventSource<br/>渲染时间线"]
```

## 6.2 事件契约：AgentEvent 补上时间线刻度（elapsedMillis）

事件契约同样不另建——`AgentEvent`（05 夹 03 关 v1 建契约、06 关 v2 加 traceId）已是贯穿观测流与 SSE 的唯一事件载体。时间线比观测流多一个诉求：**每条要显示"这一步花了多久"**。给契约增量补上耗时字段（v2 → v3，完整文件）：

```java
// src/main/java/demo/demo01/obs/AgentEvent.java（本关完整版 v3）
package demo.demo01.obs;

import java.time.Instant;

/** Agent 阶段事件的稳定契约：阶段类型 + 摘要 + 耗时 + 链路号 + 时间戳 */
public record AgentEvent(
        String phase,        // CHAT_CLIENT / LLM / TOOL / ERROR（PING 等展示事件由端点层自定）
        String name,         // span 名或工具名
        String detail,       // 摘要（prompt片段/参数/结果）
        long elapsedMillis,  // ★ 本步新增：该观测段自身耗时（Handler onStart→onStop 掐表的毫秒数）
        String traceId,      // 链路号（无当前 span 时为 no-trace）
        Instant time) {
}
```

**trace 事件语义差异：时间线视角 ≠ 观测流视角**。本关当初若从零设计，会造一个面向展示的 `TraceEvent` 契约（phase 取值 `REQUEST / AGENT / TOOL / REMOTE / STREAM / ERROR / DONE`）——把它与唯一设施的实际产出对照，能看清"给人看的时间线"与"给机器消费的观测流"差在哪：

| 展示视角的 phase（概念设计） | 唯一设施的实际产出 | 说明 |
|---|---|---|
| `REQUEST`（HTTP 请求进入） | `CHAT_CLIENT` | 入口条目：设施认领的是 ChatClient 观测（不含 HTTP server 段），时间线首条即它 |
| `AGENT` / `STREAM`（规划中/生成中） | `LLM` | LLM 推理闭合 = "生成回答中"条目 |
| `TOOL` | `TOOL` | 一致，name 直接用工具名 |
| `REMOTE`（远程服务） | 无独立事件 | 设施只认领三段观测；下游调用要进时间线，让对应观测进分派即可（05 夹 09 关 RAG Handler 走 `accept()` 复用口的同款路数） |
| `DONE`（完成）/ `ERROR` | `ERROR` 有；`DONE` 无 | ERROR 是 Handler 一等事件（`onError`）；DONE 由流闭合表达，不需要事件——端点层的心跳 `PING` 则演示了"Handler 之外造事件"的口子 |

结论：**展示语义不必另造契约**——phase 取值随观测点命名（观测流语义），"给用户看"的翻译交给前端渲染层；端点层还能用 `accept()`/`mergeWith` 喂自己的展示事件（PING）。一套契约，两种消费。

## 6.3 唯一设施当 trace 时间线用：补计时增量

收集器不重写——05 夹 06 关终态的 `AgentEventCollector` v3 已具备本关需要的全部骨架：`supportsContext` 认领 ChatClient/ChatModel/Tool 三段、`onStop` 三分派抽取、`Tracer.currentSpan()` 取 traceId（null → no-trace）、`Sinks` 广播 + `stream()` 订阅口（→ 完整代码见 [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] §6.3，此处不重印）。本关对它做**增量演化**：契约换 v3（上节）后，三处代码同步适配，并补上计时。

**① 字段区（整段替换）**——新增计时表：

```java
// src/main/java/demo/demo01/obs/AgentEventCollector.java——字段区（整段替换 05 夹 06 关终态 v3 的同名区）
@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    @Autowired
    private Tracer tracer;   // 引入 tracing bridge 后自动装配（demo01 习惯：字段注入）

    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    private final Sinks.Many<AgentEvent> sink = Sinks.many().replay().limit(64);

    // ★ 本步新增：每条观测的开始时刻——Observation.Context 无 getDuration()（铁律），
    //   耗时只能 Handler 自己掐表；key 用对象身份哈希，同名观测不互相覆盖
    private final ConcurrentHashMap<String, Long> startNanos = new ConcurrentHashMap<>();
```

**② onStart 新增 + onStop 整方法替换 + key 辅助**——计时三件套：

```java
// src/main/java/demo/demo01/obs/AgentEventCollector.java——计时方法（新增 onStart/key，整方法替换 onStop）

    // ★ 本步新增：记起点——每条被认领的观测 start 时掐一次表
    @Override
    public void onStart(Observation.Context context) {
        startNanos.put(key(context), System.nanoTime());
    }

    // ★ 本步修改：整方法替换——三分支的 AgentEvent 构造补 elapsedMillis 实参（上为无耗时版）
    @Override
    public void onStop(Observation.Context context) {
        // ★ 本步新增：取出起点算耗时；起点缺失（如 Handler 挂载晚于观测启动）按 0 兜底，不让观测炸主链路
        Long start = startNanos.remove(key(context));
        long elapsed = start == null ? 0 : (System.nanoTime() - start) / 1_000_000;
        String traceId = currentGroup();
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入", elapsed, traceId, Instant.now()));
        } else if (context instanceof ChatModelObservationContext cm) {
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model",
                    "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), elapsed, traceId, Instant.now()));
        } else if (context instanceof ToolCallingObservationContext tc) {
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()), elapsed, traceId, Instant.now()));
        }
    }

    // ★ 本步新增：计时键——Observation.Context 实例身份哈希（每条观测一个 Context 对象，天然唯一）
    private String key(Observation.Context context) {
        return System.identityHashCode(context) + "";
    }
```

**③ onError 整方法替换**——构造签名适配（错误事件无计时意义，传 0）：

```java
// src/main/java/demo/demo01/obs/AgentEventCollector.java——onError（整方法替换）

    // ★ 本步修改：整方法替换——AgentEvent 构造补 elapsedMillis 实参
    @Override
    public void onError(Observation.Context context) {
        accept(new AgentEvent("ERROR", "error", String.valueOf(context.getError()), 0, currentGroup(), Instant.now()));
    }
```

其余成员（`accept()`/`brief()`/`currentGroup()`/`drain`/`stream()`）与 v3 逐字一致，不重印。计时取耗时的备选方案（`ctx.put/get` 范式）见 6.6 误区一。

> **规格速查（本关涉及的两组 API，就地给全）**：这张表回答两个问题——实现 `ObservationHandler` 时每个回调什么时候被调、哪个必须写；把事件挤进 SSE 管道的 `Sinks` 与心跳 `Flux` 各自的签名、返回值与陷阱（micrometer-observation 1.17.0 / reactor-core 3.8.6，javap 与源码实证）。
>
> **`io.micrometer.observation.ObservationHandler<T extends Observation.Context>`**——八个回调，七个是 `default` 空实现，`supportsContext` 是唯一抽象方法（不写编译不过）：
>
> | 方法签名 | 触发时机 | 本关用法 |
> |---|---|---|
> | `boolean supportsContext(Observation.Context)` | 每个 Observation 启动前判定一次，返回 false 则后续回调一概不达 | 只放行 ChatClient/ChatModel/Tool 三段 |
> | `void onStart(T)` | Observation 启动 | 记 `startNanos` 起点 |
> | `void onStop(T)` | Observation 正常结束 | 算耗时、发 `AgentEvent` |
> | `void onError(T)` | Observation 以异常收场 | 发 `ERROR` 事件 |
> | `void onEvent(Observation.Event, T)` | 生命周期中任意命名事件点 | 未覆写 |
> | `void onScopeOpened(T)` / `onScopeClosed(T)` / `onScopeReset(T)` | scope 开 / 关 / 重置 | 未覆写 |
>
> `ObservationPredicate` 则是 `extends BiPredicate<String, Observation.Context>` 的空壳接口（无自有抽象方法）——下面 `ObservationConfig` 里的 lambda `(name, context) -> true` 实现的就是继承来的 `test`。
>
> **`reactor.core.publisher.Sinks` 事件管道**——`Sinks.many()` 进 `ManySpec`，`.multicast()` 进 `MulticastSpec`，`.replay()` 进 `ReplaySpec`，`limit(int)` / `onBackpressureBuffer(int)` 均落地为 `Many<AgentEvent>`：
>
> | 签名 | 返回值 | 要点 |
> |---|---|---|
> | `MulticastSpec.onBackpressureBuffer()` / `(int bufferSize)` / `(int, boolean autoCancel)` | `Sinks.Many<T>` | 多播；`bufferSize` 即缓冲上限；首订阅者到达前是 **warm-up** 语义：先缓冲至多 `bufferSize` 条不丢；`autoCancel` 控制"最后一个订阅者取消后 sink 是否整体关闭" |
> | `Many<T>.tryEmitNext(T)` | `Sinks.EmitResult` | **永不抛异常**，成功 `OK`；失败枚举：`FAIL_OVERFLOW`（缓冲满且有订阅者）、`FAIL_ZERO_SUBSCRIBER`（缓冲满且零订阅）、`FAIL_CANCELLED`、`FAIL_TERMINATED`、`FAIL_NON_SERIALIZED`（并发写冲突）。本关代码未判返回值——失败即**静默丢一条**（6.6"断线后事件丢失"的底层机制） |
> | `Many<T>.asFlux()` | `Flux<T>` | 把 sink 接回响应式流（`stream()` 方法体就这一行） |
> | `Flux.interval(Duration)` | `Flux<Long>` | 无限递增计数序列——15s 心跳的载体（另有 `(+initialDelay)`、`(+Scheduler)` 变体，共四个重载） |
> | `Flux.mergeWith(Publisher)` | `Flux<T>` | 把心跳流与事件流合流（6.4 端点里使用） |
>
> 要"订阅者补看加入之前的事件"时用 `Sinks.many().replay()` 家族——本关设施（05 夹 05 关起的 `replay().limit(64)`）正是这一族：新订阅者先回放最近 64 条再接实时；断线期间更早事件的补偿仍走档案（6.6）。

`bufferSize` 的取值判据（本体系即 `replay().limit(64)` 的 64）：**≥ 单请求峰值事件数**——大任务（多工具轮次 + 流式）单请求可产生数百个观测事件，64 只是演示档；低于峰值，断线重连的回放就天然缺头。**溢出丢弃率 >0 即告警**，不必等用户反馈：缓冲丢掉的恰恰是故障排查最需要的头部事件——"第一跳永远缺失"比"整段缺失"更误导排障。

注册 Handler（完整文件）：

```java
// src/main/java/demo/demo01/config/ObservationConfig.java（本关完整版）
package demo.demo01.config;

import demo.demo01.obs.AgentEventCollector;
import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ObservationConfig {

    @Bean
    public ObservationPredicate traceEventPredicate() {
        // ★ 演示：全放行；生产用谓词降噪（只采本租户/采样命中的链路）
        return (name, context) -> true;
    }
}
```

> Handler 挂载说明：`AgentEventCollector` 标了 `@Component` 且实现 `ObservationHandler`，Boot 的 `ObservationRegistryCustomizer` 体系会把容器里所有 `ObservationHandler` Bean 自动挂进 `ObservationRegistry`（教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 同机制，无需手写注册）。

## 6.4 SSE 端点（完整文件）

```java
// src/main/java/demo/demo01/controller/TraceEventController.java（本关完整版）
package demo.demo01.controller;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;

@RestController
@RequestMapping("/trace")
public class TraceEventController {

    @Autowired
    private AgentEventCollector collector;

    // SSE：时间线事件流 + 15s 心跳保活
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> events() {
        return collector.stream().mergeWith(
                Flux.interval(Duration.ofSeconds(15)).map(i -> new AgentEvent("PING", "keepalive", "心跳保活", 0, "no-trace", java.time.Instant.now())));
    }
}
```

```mermaid
sequenceDiagram
    autonumber
    participant O as Observation 生命周期
    participant H as AgentEventCollector
    participant K as startNanos 计时表
    participant S as Sinks replay 64
    participant E as GET /trace/events
    participant F as 前端 EventSource

    F->>E: 订阅 SSE
    E->>S: asFlux 订阅
    S-->>E: 回放最近 64 条
    E-->>F: 先补历史再转实时
    Note over O: 一次 Agent 请求开始
    O->>H: supportsContext 放行后回调 onStart
    H->>K: 按 Context 身份哈希记起点
    O->>H: 观测结束回调 onStop
    H->>K: 取出起点并算出 elapsedMillis
    Note over H: 按三段观测分派<br/>CHAT_CLIENT / LLM / TOOL<br/>事件带 traceId 与耗时
    H->>S: tryEmitNext 发送事件
    Note over H,S: 返回值未判，失败即静默丢一条<br/>断线补偿只能回档案拉快照
    S-->>E: 广播给所有订阅者
    E-->>F: data 阶段事件
    loop 每 15 秒
        E-->>F: PING 心跳
    end
```

读图引导：时间线的事件不是前端去问来的，而是观测生命周期自己"长"出来的——`onStart` 在计时表记起点，`onStop` 取回起点算 `elapsedMillis` 并按三段观测分派成事件，经 `Sinks` 广播给 SSE 端点，再由 `EventSource` 渲染；新订阅者先收到 replay 缓冲的最近 64 条，之后才接实时流与 15 秒心跳。

### 验证（curl 消费 SSE）

```bash
curl -N "http://localhost:8080/trace/events" &
sleep 1
curl -si -X POST http://localhost:8080/chat -H "X-Tenant-Id: plant-b" -d "message=现在几点了" | grep -i x-trace-id
```

SSE 侧预期（依次）：

```text
data:{"phase":"CHAT_CLIENT","name":"chat-client","detail":"请求参数已送入","elapsedMillis":3120,"traceId":"64f8a1c2...","time":"..."}
data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: ...","elapsedMillis":2900,"traceId":"64f8a1c2...","time":"..."}
data:{"phase":"TOOL","name":"getCurrentTime","detail":"参数={} 结果=...","elapsedMillis":450,"traceId":"64f8a1c2...","time":"..."}
```

**判读关键**：所有事件 traceId 与 X-Trace-Id 响应头一致、与日志方括号一致——三通道（日志/响应头/时间线）+ SSE 四处同号，展示闭环完成。

## 6.5 前端消费（讲解，不生成前端源码文件）

`EventSource('/trace/events')` 监听 message，按 `phase` 选图标、`elapsedMillis` 渲染时长、traceId 放"复制"按钮。两个体验决策：

- **按 traceId 过滤**：当前演示是全局广播（replay 缓冲最近 64 条），页面同时多人用会互相看见事件；生产在端点上加会话过滤（从认证态拿当前 traceId/会话 id，只推属于它的），或前端只渲染与本次请求 X-Trace-Id 匹配的事件——**推荐后者**，逻辑简单且不动 sink 结构。
- **时间线 ≠ trace 全量**：SSE 推的是精选阶段（业务可读），完整 span 树仍在导出端（04/07 关）；时间线给人看，瀑布图给工程师看，别混。

适用场景：Chat 类产品（生成过程可见）、长任务 Agent（进度条 + 断线重连）、HITL 审批（等待人工时时间线停在审批节点）。

不适用场景：高频内部 RPC 的观测（人看不过来，走 APM）；对延迟极度敏感的端点（事件序列化有微小开销，可用谓词关闭）。

## 6.6 常见误区

- **在 `onStop` 里拿不到 span（traceId=no-trace）**：stop 回调时 scope 可能已切换。稳妥法：`onStart` 时抓 traceId 存进 `context.put("traceId", id)`，`onStop` 从 `context.get` 取——与教程 13-Observation可观测/07-指标治理 计时同款 `ctx.put/get` 范式（铁律：`Observation.Context` 无 getDuration）。本关计时的独立 `startNanos` 表与它是同一思想的两种落法。
- **SSE 断线后事件丢失**：`replay().limit(64)` 只兜最近 64 条的回放，断线期间的更早事件仍需业务层补偿（按 traceId 从 04 关档案拉快照）。工业断线重连方案见 [教程 11-企业级架构主干/05-多页面流式响应与会话管理]。
- **把 traceId 暴露当风险**：traceId 是随机 id、不含业务语义，可给前端；但**档案查询接口必须鉴权**（04 关 /archive/list 不能裸奔到公网）。

## 6.7 本关交付与下一关

| 交付 | 验证 |
|------|------|
| SSE 事件带 traceId | curl -N 四处同号 |
| 阶段时间线 | CHAT_CLIENT/LLM/TOOL 顺序事件 |
| 心跳保活 | 15s PING |

### 合上书自测

1. `supportsContext` 返回 false 时，后续回调还会来吗？完全不实现它行不行？
2. `tryEmitNext` 为什么从不抛异常？"缓冲已满且一个订阅者都没有"对应哪个失败枚举？
3. `replay().limit(64)` 的 64 是什么的上限？断线重连后的新订阅者先收到什么？
4. `Observation.Context` 上取不到现成的耗时（缺哪个方法），本关靠什么补出 `elapsedMillis`？
5. `Flux.interval(Duration.ofSeconds(15))` 发射的是什么类型的什么序列？靠哪个操作符与事件流合并？

下一关 [教程 14-TraceId全链路追踪/07-管控分离微服务落地：traceId架构]：**管控分离微服务落地**——网关/控制面/数据面三角色下的 traceId 架构、采样与留存策略、跨服务排障 SOP——进入架构师主战场。


**实证基线**：`ObservationHandler`/`ObservationPredicate` 自动挂载机制与三 ObservationContext 类型（教程 13-Observation可观测 系列 javap 实证沿用）；`Sinks.many().replay().limit(int)` 与 `Sinks.many().multicast().onBackpressureBuffer(int)`（Reactor 3.x 真实 API）；本关无未实证 API。本关规格块逐条复核：`ObservationHandler` 八回调与 `supportsContext` 唯一抽象（micrometer-observation 1.17.0 javap）、`Sinks.EmitResult` 六枚举与 warm-up/`FAIL_ZERO_SUBSCRIBER` 语义（reactor-core 3.8.6 javap + 源码）、`Flux.interval(Duration)` 四重载（同上）、`MediaType.TEXT_EVENT_STREAM_VALUE` 常量（spring-web 7.0.8 javap）。
