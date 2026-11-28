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

## 6.7 企业级应用场景

> **本节做什么**：§6.1-§6.6 把"trace 时间线推到前端"讲透了——目标形态（§6.1）、事件契约补耗时刻度（§6.2）、唯一设施当时间线用（§6.3）、SSE 端点与心跳（§6.4）、前端消费两决策（§6.5）、三个误区（§6.6）。这些是**机制**；本节把它们装进真实企业的业务现场：**时间线已经能推了，各行业推给谁看、怎么用、拿什么验收**——值班大屏并发分组、坐席阶段条帧序判读、SLA 分段标红、合规回放补帧、课堂演示保活、多坐席隔离，六个 demo 全部照抄即可独立运行。与 §6.8 的分工：那边回答"这一关交付了什么、下一关去哪"，本节回答"这套机制在各行业的现场怎么落"。
>
> **零 LLM 声明 + 帧序实证**：六个场景**零真实 LLM 调用、零编造模型回复**——"模型行为"由剧本化桩模型扮演（只覆写 `call(Prompt)` 唯一抽象方法，观测包裹与真实模型同构），观测打点、SSE 帧序、计时、心跳、回放是纯确定性逻辑，输出可复现。帧序有一条**先实证后结论**的判读纪律：帧到达序 = **段闭合序**（实测 LLM→TOOL→LLM→CHAT_CLIENT，内层观测先闭合、chatClient 压轴），不是业务顺序——§6.4 样例按时间线业务序呈现（CHAT_CLIENT 在首），真实流里它是最后一帧；"给用户看的翻译"（§6.2 结论：展示语义交给前端渲染层）正是把闭合序翻译回业务序的活，场景二把它做成可断言的判读。

### 6.7.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 电商·大促智能客服 | 值班大屏要一眼看到哪个会话"卡住了、卡在哪段" | 日志聚合分钟级延迟，赶不上大促现场节奏 | SSE 全局广播 + 按 traceId 分组判读（§6.4/§6.3，场景一） |
| 云客服 SaaS·坐席工作台 | 坐席要看到"正在规划→正在调工具→正在生成"的阶段条 | 进度接口轮询有延迟，阶段态对不上 | SSE 帧流即阶段态源，帧序=段闭合序的判读（§6.1/§6.2，场景二） |
| 制造·设备报修智能派单 | 派单偶发超时，要定位是工具慢还是模型慢 | 只有总耗时指标，段耗时拆不开 | elapsedMillis 分段刻度 + 阈值标红（§6.2/§6.3，场景三） |
| 银行·智能外呼合规回放 | 监管抽查要回放"这通外呼 Agent 每步干了什么" | 事后只有结果文本，过程不可回放 | replay(64) 重连回放 + traceId 归档（§6.3 规格表，场景四） |
| 在线教育·答疑 Agent 课堂演示 | 老师课堂演示"AI 助教在想什么"，页面一直挂着 | 演示中途流被网关空闲超时掐断 | 15s PING 心跳保活（§6.4，场景五） |
| 保险·智能核保助手 | 多个核保员共用一块屏，时间线互相串台 | 全局广播"互相看见"在这里是合规事故 | 按 traceId 过滤（§6.5，场景六） |
| 政务·一网通办智能审批 | 办事人要看到"材料核验→规则校验→出具意见"的进度 | 进度查询轮询延迟大、粗粒度状态对不上阶段 | 阶段事件流映射业务节点（§6.2 phase 语义，同场景二形态） |
| 医疗互联网医院·预问诊 | 调用药学知识库慢，患者以为页面死了 | 白屏无反馈诱发重复提交 | 每阶段条目 + 耗时可见（§6.1，同场景二渲染形态） |
| 物流·异常件智能客服 | 大促高峰多会话并发，值班要找"最慢会话" | 大屏混流时分不清哪帧属于谁 | traceId 分组 + elapsedMillis 排序（§6.3，同场景一形态） |
| 证券·投研问答终端 | 合规要"AI 结论的生成过程可追溯到终端" | 过程数据躺在 APM 里，业务终端看不到 | 时间线带 traceId 一键报号（§6.1 排障入口前移） |
| 电信·智能投诉处理 | 用户催单要答"到哪一步了" | 工单系统只有粗粒度状态 | 阶段事件流映射业务节点（§6.2，同场景二形态） |
| 航旅·退改签助手 | 断网重连后页面时间线错乱 | 普通流断线即丢已发生阶段 | replay 回放补时间线（§6.3 规格表，同场景四机制） |
| 游戏·GM 智能工单 | 客服要答出"Agent 调了哪些核查工具" | 工具调用对客服不可见 | TOOL 事件带参数/结果摘要（§6.3 三分派） |
| 汽车·车机语音助手远程排障 | 车主报"助手没反应"，工程师要远程定位 | 车主不会 grep 日志 | 复制 traceId 报障入口（§6.1 价值主张） |
| 全行业·时间线上线评审 | "要不要把观测推给前端"拍脑袋决定 | 推多了刷屏、推少了没感知，无判据 | 时间线≠trace 全量的取舍 + 过滤/心跳/回放三件配套（§6.5） |

### 6.7.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一两条触发加一条订阅、场景二一条触发加一次过滤判读、场景三两档触发加两次判定、场景四五步（订阅→触发→断线→盲发→重连）、场景五一条长订阅、场景六两条触发加一条过滤订阅——全部走 HTTP，一个 Boot 应用一次冷启全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演，观测打点、帧序、计时、心跳、回放是纯确定性逻辑。验证出口有三种：**JSON 响应体**（curl 直接对账）、**SSE 帧**（curl -N 抓帧序列）与**运行日志关联段**（tee 的日志 grep），三边互为证据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test179`、启动类 `ApplicationTest179`、路由前缀 `/test179/**`、profile 名与配置文件名 `application-test179.yaml` 逐字一致；工程号本身可以换（本篇 = **test179**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 52269 (http)` 后执行 `export PORT=52269`，下文 curl 统一用 `http://localhost:$PORT/...`（52269 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：traceId 是运行时随机 32 位 hex，帧内 elapsedMillis 与 time 是运行时即时值——本节预期输出里的这些值都是**样本值**，你的实跑必然不同；判据是「形态逐字一致 + id 是 32 位 hex + 耗时量级相当（LLM 段桩即时返回常为 0，TOOL 快档 0-9ms、慢档 ≥250，CHAT_CLIENT ≈ 全程）」，不是逐字节相等。结构性确定的部分（SSE 帧结构 `data:` 冒号后无空格、phase 序列、JSON 字段名与键序、pushed 计数、SLA 判定布尔、PING 帧形态、过滤 distinct 计数）写原文。本批两次冷启动（端口 52269/52384）已对账：结构字段逐字一致、随机号与即时值各不相同、SLA 两布尔跨冷启不变（252/256 均超线、快档恒 0）。
>
> **两个实测口径（首跑实抓，照抄注意）**：① 触发端点走**查询串**而非表单体——WebFlux 的 `@RequestParam` 实测只绑查询参数（`-d` 表单体绑不上，prompt 落 null）；中文参数用 `curl -G --data-urlencode` 编码，裸中文直排请求行会被 reactor-netty 拒 400。② 阻塞的 ChatClient 调用一律 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 挪离事件循环（WebFlux 铁律）；启动类先开 `Hooks.enableAutomaticContextPropagation()`，span 随 Reactor Context 传到 boundedElastic——日志关联段在 `boundedElastic-1` 线程上照常带号（本批实跑证据）。

骨架目录树（六个场景共用这一个工程）：

```text
test179/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + 两个 tracing 坐标
└── src/main/
    ├── java/test/test179/
    │   ├── ApplicationTest179.java                    # 启动类:挂 profile test179 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + 架在桩上的 ChatClient(挂工单工具)
    │   │   └── ObservationConfig.java                 # 公共件:ObservationPredicate 全放行(§6.3 注册形态)
    │   ├── controller/
    │   │   ├── PatrolChatController.java              # 场景一/二/四:触发端点(工具流 + 直答流)
    │   │   ├── SlaMonitorController.java              # 场景三:慢/快两档触发 + 凭号判定端点
    │   │   └── TraceStreamController.java             # 全场景 SSE 出口:全量/会话过滤/心跳三形态
    │   ├── obs/
    │   │   ├── AgentEvent.java                        # 公共件:事件契约 v3(带 elapsedMillis/traceId/time)
    │   │   └── AgentEventCollector.java               # 公共件:收集器 v3(计时 + 按号分组 + replay(64))
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(观测包裹与真实模型同构)
    │   └── tool/
    │       └── TicketTool.java                        # 公共件:工单进度查询工具(slow 档固定 250ms)
    └── resources/
        └── application-test179.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent 与 Spring AI BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test179</artifactId>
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
        <!-- WebFlux 栈:SSE 端点与触发端点全在这一个容器里(响应式栈,非 MVC);server span 由 WebFlux 观测自动装配挂上 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry(收集器 Handler 才有真总线可听),
             同时传递引入 micrometer-observation 模块 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 工具循环,桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理 1.7.0):提供 Tracer/Span 接口的 Brave 实现,
             收集器的 currentGroup() 取 traceId 走的就是它 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出的 tracing 自动装配模块:BraveAutoConfiguration 补齐 Tracer Bean -->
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
    name: test179
  autoconfigure:
    exclude:
      # 本 demo 的 pom 极简,下面这些类不在 classpath 上,Boot 对 exclude 静默忽略、不报错;
      # 这份清单是给"把本 demo 拷进全家桶 pom"的读者的——拷过去后无关自动配置照样被关掉,
      # 而上下文里真正要的自动装配(ObservationRegistry/BraveAutoConfiguration)一个都不在清单里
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
      # 学习期全采:采样只决定 span 有没有资格进后端,不影响 traceId 生成与事件流(00 关 §0.6 第 2 行)
      probability: 1.0
```

启动类全文：

```java
// test/test179/ApplicationTest179.java —— 启动类:挂 profile test179,与 application-test179.yaml 逐字自洽
package test.test179;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test179 全部子包:config/controller/obs/stub/tool 全被收进来
public class ApplicationTest179 {

    public static void main(String[] args) {
        // traceId 关必配(00 关 §0.5 的隐藏前提):不开它,server span 不会随 Reactor Context 传到业务线程,
        // Mono.fromCallable 切到 boundedElastic 后链路号断链——收集器全收 no-trace,SSE 帧就没号可分组了
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest179.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test179");
        app.run(args);
    }
}
```

**公共件（六组，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜事件契约 v3：`test179/obs/AgentEvent.java`**。与正文 §6.2 完全同形：进 SSE 管道与进 buffer 的是同一份载体，elapsedMillis/traceId 两个时间线关键字段都在契约上。

```java
// test/test179/obs/AgentEvent.java —— Agent 阶段事件的稳定契约(v3):进 SSE 管道与进 buffer 的是同一份载体
// 与正文 §6.2 完全同形:phase = 阶段类型,name = span 名或工具名,detail = 人读摘要,
// elapsedMillis = 该观测段自身耗时(Handler onStart→onStop 掐表),traceId = 链路号,time = 事件时间戳
package test.test179.obs;

import java.time.Instant;

/** Agent 阶段事件的稳定契约：阶段类型 + 摘要 + 耗时 + 链路号 + 时间戳 */
public record AgentEvent(
        String phase,        // CHAT_CLIENT / LLM / TOOL / ERROR（PING 等展示事件由端点层自定）
        String name,         // span 名或工具名
        String detail,       // 摘要（prompt片段/参数/结果）
        long elapsedMillis,  // 该观测段自身耗时（Handler onStart→onStop 掐表的毫秒数）
        String traceId,      // 链路号（无当前 span 时为 no-trace）
        Instant time) {
}
```

**件 2｜收集器 v3：`test179/obs/AgentEventCollector.java`**。正文 §6.3 增量后的完整版同构移植：`supportsContext` 认领三段观测、`startNanos` 掐表出 elapsedMillis、`currentGroup()` 取 traceId、buffer 按 traceId 分组（SLA 判定/审计回放凭号点查）、`replay(64)` 广播兜断线重连。六个场景的全部事件都出自它。

```java
// test/test179/obs/AgentEventCollector.java —— 唯一设施当 trace 时间线用:三段观测分派 + 计时 + 按号分组 + replay(64) 广播
// 与正文 §6.3 增量后的 v3 同构:supportsContext 只认领 ChatClient/ChatModel/Tool 三段,其余观测从旁边过;
// onStart 掐表记起点、onStop 取回起点算 elapsedMillis(Observation.Context 无 getDuration,铁律——只能自己掐);
// buffer 按 traceId 分组(断线补偿/事后审计凭号点查),sink replay(64) 兜 SSE 断线重连的回放。
package test.test179.obs;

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
    private Tracer tracer;   // 引入 tracing bridge 后自动装配(BraveAutoConfiguration):链路号唯一取法

    /** buffer:按 traceId 分组的留查面——SSE 是"看",buffer 是"凭号回查"(SLA 判定/审计回放走它) */
    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    /** SSE 广播通道:新订阅者先回放最近 64 条再接实时——断线重连的时间线不丢(场景四的补帧靠它) */
    private final Sinks.Many<AgentEvent> sink = Sinks.many().replay().limit(64);

    /** 计时表:每条观测的开始时刻——key 用对象身份哈希,同名观测不互相覆盖 */
    private final ConcurrentHashMap<String, Long> startNanos = new ConcurrentHashMap<>();

    /** 类型化认领:只放行 ChatClient/ChatModel/Tool 三段,Advisor/HTTP 等观测不进时间线 */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    /** 记起点:每条被认领的观测 start 时掐一次表 */
    @Override
    public void onStart(Observation.Context context) {
        startNanos.put(key(context), System.nanoTime());
    }

    /** 观测正常结束:取出起点算耗时,按三段观测分派成事件——事件流即时间线的原始数据 */
    @Override
    public void onStop(Observation.Context context) {
        // 起点缺失(如 Handler 挂载晚于观测启动)按 0 兜底,不让观测炸主链路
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

    /** 观测以异常收场:发 ERROR 事件(错误无计时意义,传 0) */
    @Override
    public void onError(Observation.Context context) {
        accept(new AgentEvent("ERROR", "error", String.valueOf(context.getError()), 0, currentGroup(), Instant.now()));
    }

    /** 事件唯一入口:入 buffer(凭号可查) + 发 sink(实时推)——出口唯一,两种消费形态才不打架 */
    public void accept(AgentEvent event) {
        buffer.computeIfAbsent(event.traceId(), k -> new CopyOnWriteArrayList<>()).add(event);
        // 返回值未判:失败即静默丢一条(FAIL_OVERFLOW 等),断线更早事件的补偿走 buffer 凭号回查
        sink.tryEmitNext(event);
    }

    /** 结果摘要截 100 字:帧是给人看的,不是数据导出 */
    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }

    /** 真实分组:当前 span 的 traceId;采样关闭/无链路时为 no-trace */
    private String currentGroup() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 计时键:Observation.Context 实例身份哈希(每条观测一个 Context 对象,天然唯一) */
    private String key(Observation.Context context) {
        return System.identityHashCode(context) + "";
    }

    /** 凭号回查出口:某条链路的全部事件(SLA 判定/审计回放用) */
    public List<AgentEvent> drain(String group) { return buffer.getOrDefault(group, List.of()); }

    /** 全量出口:所有链路拼接视图(demo 判读用) */
    public List<AgentEvent> drain() {
        return buffer.values().stream().flatMap(List::stream).toList();
    }

    /** SSE 端点要的就是它:订阅视图(回放 + 实时) */
    public Flux<AgentEvent> stream() { return sink.asFlux(); }
}
```

**件 3｜剧本化桩模型：`test179/stub/FakeChatModel.java`**。只覆写 `ChatModel` 唯一抽象方法 `call(Prompt)`（javap 实证）与 `getOptions()`，每轮 call 包一层 ChatModel 观测——观测包裹与真实模型同构，桩发出的 LLM 事件才进真总线。`getOptions()` 返回 `DefaultToolCallingChatOptions` 是成败关键：不覆写时 per-call 工具池被静默丢弃，工具循环根本不会发起 `@Tool` 调用，总线就收不到 TOOL 事件。

```java
// test/test179/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 队列剧本制:控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// getOptions() 返回 DefaultToolCallingChatOptions 是成败关键:不覆写时 per-call 的工具池被静默丢弃,
// 工具循环(ToolCallingAdvisor)根本不会发起 @Tool 调用——观测总线就收不到 TOOL 事件了。
package test.test179.stub;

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

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,共享收集器才收得到 LLM 事件 */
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

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用) */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的收集面里(那是指标治理关的主题),metadata 留空、读取侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式 */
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

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与真实模型同构 */
    @Override
    public ChatResponse call(Prompt prompt) {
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
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真实模型行为一致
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

**件 4｜工单工具：`test179/tool/TicketTool.java`**。slow 档固定睡 250ms——TOOL 观测的 elapsedMillis 拿到一个"≥250 必超线"的确定性下界，SLA 判定不靠运气。工具方法收**简单参数**：`@Tool` 方法参数按"参数名=JSON 键"绑定（13 夹 06 篇实证），record 只作线格式信封（桩序列化它产出 arguments JSON），不进方法签名。

```java
// test/test179/tool/TicketTool.java —— 工单进度查询工具:slow 档固定 250ms,SLA 分段判定的确定性刻度
// 工具方法收简单参数(String):@Tool 方法参数按"参数名=JSON 键"绑定(13 夹 06 篇实证)——
// record 参数会被按名 miss 成 null;record 只作线格式信封(桩序列化它产出 arguments JSON),不进方法签名。
package test.test179.tool;

import org.springframework.ai.tool.annotation.Tool;

public class TicketTool {

    /** 工具入参契约 record(线格式信封):字段名=JSON 键,与方法简单参数逐字对应 */
    public record TicketArgs(String ticketNo, String mode) {
    }

    /** 工单进度查询:mode=slow 走 250ms 慢档——TOOL 观测的 elapsedMillis 下界确定,阈值判定可复现 */
    @Tool(description = "按工单号查询工单处理进度；mode=slow 模拟慢查询（SLA 演示）")
    public String ticketProgress(String ticketNo, String mode) {
        if ("slow".equals(mode)) {
            try {
                // 慢档固定睡 250ms:elapsedMillis ≥ 250 就是"超阈值"的确定性下界,不靠运气
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();   // 恢复中断位:工具被取消时不吞中断
            }
        }
        // 演示数据定死;真实系统这串来自工单系统的查询结果
        return "工单 " + ticketNo + " 当前节点=处理中，处理人=值守组 A，已用时 2 天";
    }
}
```

**件 5｜Agent 装配：`test179/config/AgentStackConfig.java`**。观测版 ToolCallingManager 显式装配：工具观测（`spring.ai.tool`）从这里发进真总线——收集器收到的 TOOL 事件（带 elapsedMillis 耗时）都出自这一支。

```java
// test/test179/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient(挂工单工具)
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演。
// 观测版 ToolCallingManager 显式装配:工具观测(spring.ai.tool)从这里发进真总线——
// 收集器收到的 TOOL 事件(带 elapsedMillis 耗时)都出自这一支。
package test.test179.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test179.stub.FakeChatModel;
import test.test179.tool.TicketTool;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class AgentStackConfig {

    /** Jackson 3 映射器:全工程共用一支——工具入参 JSON 由 record 经它序列化产出(线格式不手拼) */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        return new FakeChatModel(registry, mapper);
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿观测版 manager 执行 @Tool 并发工具观测。
     *  五参 builder(javap 实证 2.0.0):第 3/4 参传 null = 不换装客户端/Advisor 层 Convention,用默认 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry) {
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测从真总线走,收集器才收得到 TOOL 事件
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(new TicketTool()))   // 工具货架:每轮实际调谁由剧本的 tool_calls 决定
                .build();
    }
}
```

**件 6｜谓词注册：`test179/config/ObservationConfig.java`**。正文 §6.3 的注册形态：`ObservationPredicate` 全放行（生产在这里收紧，时间线的"采谁"一处定）。

```java
// test/test179/config/ObservationConfig.java —— 谓词注册:演示期全放行,与正文 §6.3 同款
// ObservationPredicate 是 extends BiPredicate<String, Observation.Context> 的空壳接口,
// lambda 实现的就是继承来的 test——生产用谓词降噪(只采本租户/采样命中的链路),演示期全放行。
package test.test179.config;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ObservationConfig {

    @Bean
    public ObservationPredicate traceEventPredicate() {
        // 演示:全放行;生产收紧(如只放行带租户标签的观测),时间线的"采谁"就在这一处定
        return (name, context) -> true;
    }
}
```

**控制器三件（各场景的出口——触发面与 SSE 面分家，订阅和触发互不阻塞）**

```java
// test/test179/controller/PatrolChatController.java —— 场景一/二/四:触发端点(工具流 + 直答流)
// 阻塞的 ChatClient 调用挪 boundedElastic(WebFlux 铁律:事件循环禁止阻塞)——
// Mono.fromCallable + subscribeOn,Hooks 已在启动类开启,span 随 Reactor Context 传过去,链路号不断。
package test.test179.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test179.obs.AgentEventCollector;
import test.test179.stub.FakeChatModel;
import test.test179.tool.TicketTool;

@RestController
@RequestMapping("/test179/patrol")
public class PatrolChatController {

    private static final Logger log = LoggerFactory.getLogger(PatrolChatController.class);

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;
    private final Tracer tracer;

    public PatrolChatController(ChatClient client, FakeChatModel model,
            AgentEventCollector collector, Tracer tracer) {
        this.client = client;
        this.model = model;
        this.collector = collector;
        this.tracer = tracer;
    }

    /** 带一轮工具调用的巡检查询(fast 档):时间线 4 帧——LLM→TOOL→LLM→CHAT_CLIENT(段闭合序)。
     *  走查询串而非表单体:WebFlux 的 @RequestParam 只绑查询参数(实测表单体绑不上),
     *  中文用 curl -G --data-urlencode 编码(裸中文直排请求行会被 reactor-netty 拒 400) */
    @GetMapping("/tool")
    public Mono<Map<String, Object>> toolChat(String prompt) {
        return Mono.fromCallable(() -> runOnce(prompt, "fast")).subscribeOn(Schedulers.boundedElastic());
    }

    /** 直答会话对照(无工具轮):时间线只有 LLM + CHAT_CLIENT 两帧——组长不同,大屏分组判读一眼可辨 */
    @GetMapping("/direct")
    public Mono<Map<String, Object>> directChat(String prompt) {
        return Mono.fromCallable(() -> runDirect(prompt)).subscribeOn(Schedulers.boundedElastic());
    }

    /** 一轮工具流:剧本两件(先发 tool_calls 再汇总),调用后按号点查 buffer 里的本链路事件数 */
    private Map<String, Object> runOnce(String prompt, String mode) {
        model.script(List.of(
                model.toolCall("ticketProgress", new TicketTool.TicketArgs("T-1024", mode)),
                model.text("工单 T-1024 处理中：值守组 A 已接手，预计今天内闭环。")));
        String traceId = currentTraceId();   // 在 callable 内取:boundedElastic 上 span 已随 Context 传过来
        String answer = client.prompt().user(prompt).call().content();
        // 业务日志一行:日志关联段与响应体 traceId 同号——时间线之外的第三条互证通道
        log.info("巡检查询完成：prompt = {}，traceId = {}", prompt, traceId);
        return body(answer, traceId, "4 条阶段事件已进 replay(64)——订阅 /test179/trace/events 先回放再实时");
    }

    /** 直答流:剧本一件(纯文字),无工具轮——2 帧(CHAT_CLIENT 压轴) */
    private Map<String, Object> runDirect(String prompt) {
        model.script(List.of(model.text("直答：无需调工具，直接回复。")));
        String traceId = currentTraceId();
        String answer = client.prompt().user(prompt).call().content();
        log.info("直答完成：prompt = {}，traceId = {}", prompt, traceId);
        return body(answer, traceId, "2 条阶段事件（LLM + CHAT_CLIENT）已进 replay(64)");
    }

    /** 当前链路号:server span 的 traceId(无观测时 no-trace——与收集器 currentGroup 同一条纪律) */
    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span != null ? span.context().traceId() : "no-trace";
    }

    /** 响应体统一形态:LinkedHashMap 保序(键序跨冷启动漂移是已知坑),answer/traceId/事件数/判读提示 */
    private Map<String, Object> body(String answer, String traceId, String lesson) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", answer);
        body.put("traceId", traceId);
        // pushed = 本链路已落 buffer 的事件数:call 返回时观测已闭合,凭号点查即得
        body.put("pushed", collector.drain(traceId).size());
        body.put("lesson", lesson);
        return body;
    }
}
```

```java
// test/test179/controller/SlaMonitorController.java —— 场景三:SLA 分段判定——慢/快两档触发 + 凭号点查判红
// 阈值判定读的是收集器 buffer 里 TOOL 事件的 elapsedMillis(Handler 掐表的真值),
// 不是估算:慢档 Thread.sleep(250) 给出"≥250 必超线"的确定性下界,判定结果跨冷启动可复现。
package test.test179.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test179.obs.AgentEvent;
import test.test179.obs.AgentEventCollector;
import test.test179.stub.FakeChatModel;
import test.test179.tool.TicketTool;

@RestController
@RequestMapping("/test179/sla")
public class SlaMonitorController {

    /** 演示阈值:工具段 200ms 红线——生产里这个数来自 SLO 承诺(工具段 < 200ms) */
    private static final long TOOL_SLA_MILLIS = 200;

    private final ChatClient client;
    private final FakeChatModel model;
    private final AgentEventCollector collector;
    private final Tracer tracer;

    public SlaMonitorController(ChatClient client, FakeChatModel model,
            AgentEventCollector collector, Tracer tracer) {
        this.client = client;
        this.model = model;
        this.collector = collector;
        this.tracer = tracer;
    }

    /** 触发一次工单查询:mode=slow|fast 由查询参数决定工具档位(慢档固定 250ms) */
    @GetMapping("/chat")
    public Mono<Map<String, Object>> slaChat(String mode) {
        return Mono.fromCallable(() -> {
            model.script(List.of(
                    model.toolCall("ticketProgress", new TicketTool.TicketArgs("T-1024", mode)),
                    model.text("工单 T-1024 处理中。")));
            Span span = tracer.currentSpan();
            String traceId = span != null ? span.context().traceId() : "no-trace";
            String answer = client.prompt().user("查工单 T-1024 进度（mode=" + mode + "）").call().content();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("answer", answer);
            body.put("traceId", traceId);
            // lesson 提示下一步:拿 traceId 去 /sla/judge 凭号判定——判定读的是观测真值不是估算
            body.put("lesson", "拿 traceId 调 GET /test179/sla/judge?traceId=... 做分段判定");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 分段判定:按号取本链路事件,找 TOOL 段的 elapsedMillis 对阈值——机器判定不靠肉眼 */
    @GetMapping("/judge")
    public Map<String, Object> judge(String traceId) {
        List<AgentEvent> events = collector.drain(traceId);
        // 找 TOOL 段耗时:一条链路一次工具轮只有一个 TOOL 事件,取不到(-1)说明该链路无工具轮
        long toolElapsed = events.stream()
                .filter(e -> "TOOL".equals(e.phase()))
                .mapToLong(AgentEvent::elapsedMillis)
                .findFirst()
                .orElse(-1);
        boolean over = toolElapsed > TOOL_SLA_MILLIS;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", traceId);
        body.put("toolElapsedMillis", toolElapsed);
        body.put("thresholdMillis", TOOL_SLA_MILLIS);
        body.put("overThreshold", over);
        // verdict 两态是判红口径的机器版:true 标红告警,false 达标放行
        body.put("verdict", over ? "标红：工具段超 SLO" : "达标：工具段在承诺内");
        return body;
    }
}
```

```java
// test/test179/controller/TraceStreamController.java —— 场景一/二/五/六:SSE 端点三形态(全量/会话过滤/心跳)
// 与正文 §6.4 同款:collector.stream() + 15s 心跳合流;mine 是 §6.5 "按 traceId 过滤"的端点参数化版——
// 过滤写在 mergeWith 之后,心跳(PING, traceId=no-trace)必须放行,否则过滤会顺手把保活也滤死。
package test.test179.controller;

import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test179.obs.AgentEvent;
import test.test179.obs.AgentEventCollector;

@RestController
@RequestMapping("/test179/trace")
public class TraceStreamController {

    @Autowired
    private AgentEventCollector collector;

    /** 全量时间线:全局广播(replay 缓冲最近 64 条先回放)——值班大屏要的就是"所有人都能看见" */
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> events() {
        return collector.stream().mergeWith(heartbeat());
    }

    /** 会话过滤:只推匹配 traceId 的事件——坐席工作台不看见别人会话(§6.5 过滤判读的端点版) */
    @GetMapping(value = "/mine", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> mine(String traceId) {
        return collector.stream().mergeWith(heartbeat())
                // 过滤放行两类:目标链路的事件 + PING 心跳(否则 15s 保活被顺手滤死,网关空闲超时掐流)
                .filter(e -> "PING".equals(e.phase()) || traceId.equals(e.traceId()));
    }

    /** 心跳:15s 一拍(与正文 §6.4 同间隔)——端点层自造展示事件的口子,无观测语义所以 traceId=no-trace */
    private Flux<AgentEvent> heartbeat() {
        return Flux.interval(Duration.ofSeconds(15))
                .map(i -> new AgentEvent("PING", "keepalive", "心跳保活", 0, "no-trace", Instant.now()));
    }
}
```

构建与启动（后续场景都从这条命令出发）：

```bash
cd test179
mvn clean package -DskipTests
java -jar target/test179-1.0-SNAPSHOT.jar 2>&1 | tee test179-run.log
```

预期输出（启动一行，时间戳/pid/端口以实测为准；行尾关联段是定宽空白——main 线程上没有活跃 span，"插槽在、号不在"，请求进来后才会被填上）：

```text
2026-11-28T10:38:15.523+08:00  INFO 30443 --- [test179] [           main] [                                                 ] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 52269 (http)
```

**场景一：电商·大促智能客服值班大屏——多会话并发，按 traceId 各成一条时间线**

**业务现场**：大促夜班几十个会话同时进，值班大屏要"哪个会话卡住了、卡在哪段"抬头可见。**痛点**：日志聚合是分钟级延迟，赶不上现场节奏；按会话轮询进度接口则几十路轮询先把自己打挂。**落点**：§6.4 SSE 端点全局广播——所有会话的事件都进同一支 `replay(64)`，大屏一条订阅收全部；§6.3 的 elapsedMillis 让"卡住"有数字可排。**设计要点**：工具流与直答流是两组形态（4 帧 vs 2 帧），按 traceId 分组后组长一眼可辨；demo 顺序触发保持帧序可判读，真实并发下组间交错以实测为准（组内序不变——同一请求的观测闭合在单线程上严格有序）。

一条双会话广播分组的时序（帧的分组是判读核心）：

```mermaid
sequenceDiagram
    autonumber
    participant A as 会话 A（工具流）
    participant B as 会话 B（直答流）
    participant H as AgentEventCollector
    participant S as Sinks replay(64)
    participant D as 值班大屏（curl -N）
    A->>H: 四段观测依次闭合（onStop 分派）
    B->>H: 两段观测依次闭合
    H->>S: tryEmitNext（事件带 traceId 与 elapsedMillis）
    S-->>D: 广播全部帧（A 组 4 帧、B 组 2 帧）
    Note over D: 按 traceId 分组渲染——<br/>A 组一条时间线、B 组另一条，组长一眼可辨
```

读图引导：两个会话没有任何"会话路由"——事件全靠帧里的 traceId 自报家门，大屏分组是**消费侧的判读动作**，广播侧不需要为多会话做任何改造。

验证（先触发两个会话，再订阅全量端点）：

```bash
curl -s -G "http://localhost:$PORT/test179/patrol/tool" --data-urlencode "prompt=查一下工单 T-1024 的处理进度"
curl -s -G "http://localhost:$PORT/test179/patrol/direct" --data-urlencode "prompt=随便聊聊今天的天气"
curl -sN --max-time 4 "http://localhost:$PORT/test179/trace/events" > s1-capture.txt; cat s1-capture.txt
```

触发侧预期（两条 JSON，traceId 各不同、pushed 4/2）：

```text
{"answer":"工单 T-1024 处理中：值守组 A 已接手，预计今天内闭环。","traceId":"6b0a3eabb6c255c7cb886ad685795f96","pushed":4,"lesson":"4 条阶段事件已进 replay(64)——订阅 /test179/trace/events 先回放再实时"}
{"answer":"直答：无需调工具，直接回复。","traceId":"6b0a3ead70b82ed19149cc488fd9a229","pushed":2,"lesson":"2 条阶段事件（LLM + CHAT_CLIENT）已进 replay(64)"}
```

SSE 侧预期（6 帧，A 组在前——顺序触发时回放序与触发序一致；每帧间有空行，`data:` 冒号后无空格）：

```text
data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 查一下工单 T-1024 的处理进度","elapsedMillis":0,"traceId":"6b0a3eabb6c255c7cb886ad685795f96","time":"2026-11-28T02:38:36.000097Z"}

data:{"phase":"TOOL","name":"ticketProgress","detail":"参数={\"ticketNo\":\"T-1024\",\"mode\":\"fast\"} 结果=\"工单 T-1024 当前节点=处理中，处理人=值守组 A，已用时 2 天\"","elapsedMillis":9,"traceId":"6b0a3eabb6c255c7cb886ad685795f96","time":"2026-11-28T02:38:36.013406Z"}

data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 查一下工单 T-1024 的处理进度","elapsedMillis":0,"traceId":"6b0a3eabb6c255c7cb886ad685795f96","time":"2026-11-28T02:38:36.014415Z"}

data:{"phase":"CHAT_CLIENT","name":"chat-client","detail":"请求参数已送入","elapsedMillis":18,"traceId":"6b0a3eabb6c255c7cb886ad685795f96","time":"2026-11-28T02:38:36.014815Z"}

data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 随便聊聊今天的天气","elapsedMillis":0,"traceId":"6b0a3ead70b82ed19149cc488fd9a229","time":"2026-11-28T02:38:37.052451Z"}

data:{"phase":"CHAT_CLIENT","name":"chat-client","detail":"请求参数已送入","elapsedMillis":0,"traceId":"6b0a3ead70b82ed19149cc488fd9a229","time":"2026-11-28T02:38:37.053002Z"}
```

**判读关键**：`grep -o '"traceId":"[^"]*"' s1-capture.txt | sort -u` 恰好 2 个号；A 组 4 帧（LLM→TOOL→LLM→CHAT_CLIENT）、B 组 2 帧（LLM→CHAT_CLIENT），组长不同就是"工具流/直答流"的形态指纹——值班大屏按号分组、按 elapsedMillis 排"最慢会话"，多会话卡顿一目了然。

**场景二：云客服 SaaS·坐席工作台——帧到达序=段闭合序，渲染层翻译成业务序**

**业务现场**：坐席发问后界面长出阶段条——"正在规划→正在调用工具→正在生成→完成"。**痛点**：如果前端拿到帧就按到达顺序直接渲染，"完成"（CHAT_CLIENT 压轴帧）画不对位置；轮询进度接口又有延迟。**落点**：§6.1/§6.2 事件流即阶段态源；§6.2 结论"给用户看的翻译交给前端渲染层"——翻译的输入端就是**帧到达序 = 段闭合序**这条实证纪律。**设计要点**：前端按 traceId 聚合帧、按 phase 映射业务节点排序渲染，不按到达序摆位；CHAT_CLIENT 帧永远压轴且 elapsedMillis ≈ 全程，正好当"完成"条的总时长。

验证（触发一轮工具流，订阅后按号过滤出本请求的帧）：

```bash
curl -s -G "http://localhost:$PORT/test179/patrol/tool" --data-urlencode "prompt=协助排查 3 号产线告警"
curl -sN --max-time 3 "http://localhost:$PORT/test179/trace/events" > s2-capture.txt
grep '"traceId":"<上一步响应里的 traceId>"' s2-capture.txt | sed -E 's/.*"phase":"([A-Z_]+)".*/\1/'
```

触发侧预期（traceId 为样本值）：

```text
{"answer":"工单 T-1024 处理中：值守组 A 已接手，预计今天内闭环。","traceId":"6b0a3eb9b52d123eb89ad94ed5855171","pushed":4,"lesson":"4 条阶段事件已进 replay(64)——订阅 /test179/trace/events 先回放再实时"}
```

过滤后的帧 phase 序列预期（**结构性确定，写原文**）：

```text
LLM
TOOL
LLM
CHAT_CLIENT
```

对应 4 帧原文（traceId/elapsedMillis/time 为样本值）：

```text
data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 协助排查 3 号产线告警","elapsedMillis":0,"traceId":"6b0a3eb9b52d123eb89ad94ed5855171","time":"2026-11-28T02:38:49.654320Z"}

data:{"phase":"TOOL","name":"ticketProgress","detail":"参数={\"ticketNo\":\"T-1024\",\"mode\":\"fast\"} 结果=\"工单 T-1024 当前节点=处理中，处理人=值守组 A，已用时 2 天\"","elapsedMillis":0,"traceId":"6b0a3eb9b52d123eb89ad94ed5855171","time":"2026-11-28T02:38:49.655002Z"}

data:{"phase":"LLM","name":"chat-model","detail":"prompt摘要: 协助排查 3 号产线告警","elapsedMillis":0,"traceId":"6b0a3eb9b52d123eb89ad94ed5855171","time":"2026-11-28T02:38:49.655498Z"}

data:{"phase":"CHAT_CLIENT","name":"chat-client","detail":"请求参数已送入","elapsedMillis":2,"traceId":"6b0a3eb9b52d123eb89ad94ed5855171","time":"2026-11-28T02:38:49.655914Z"}
```

**判读关键**：帧到达序 LLM→TOOL→LLM→CHAT_CLIENT 就是段闭合序——两轮模型观测与工具观测是嵌套关系，**内层先闭合先发帧**，外层 chatClient 压轴（它的 elapsedMillis ≈ 全程，当"完成"条的总时长）。坐席阶段条的渲染映射：第 1 帧 LLM=正在规划、TOOL=正在调用工具、第 2 帧 LLM=正在生成、CHAT_CLIENT=完成。再取第三条互证通道——运行日志里同号的关联段行（`grep "协助排查" test179-run.log`）：

```text
2026-11-28T10:38:49.655+08:00  INFO 30443 --- [test179] [oundedElastic-1] [6b0a3eb9b52d123eb89ad94ed5855171-b89ad94ed5855171] t.t.controller.PatrolChatController      : 巡检查询完成：prompt = 协助排查 3 号产线告警，traceId = 6b0a3eb9b52d123eb89ad94ed5855171
```

SSE 帧、响应体、日志关联段三处同号——时间线没说谎的机器证据。另注意这行日志的线程列是 `boundedElastic-1`：阻塞调用被挪离事件循环后，Hooks 把 span 传了过去，链路号一路不断。

**场景三：制造·设备报修智能派单——TOOL 段超阈值标红的机器判定**

**业务现场**：派单 Agent 对工具段有 SLO 承诺（< 200ms），超了要在监控里标红。**痛点**：只有"总耗时"指标看不出哪段超——总时长达标不代表工具段没拖后腿。**落点**：§6.2 的 elapsedMillis 分段刻度 + §6.3 的 Handler 掐表——每段有自己的数字，判定读观测真值不是估算。**设计要点**：工具 slow 档固定睡 250ms，给出"≥250 必超线"的确定性下界（快档 0-9ms），判定布尔跨冷启可复现；`judge` 端点按 traceId 凭号点查 buffer——这就是"时间线当数据用"的机器版。

验证（慢档触发→判定，快档触发→判定，一对照）：

```bash
curl -s "http://localhost:$PORT/test179/sla/chat?mode=slow"
curl -s "http://localhost:$PORT/test179/sla/judge?traceId=<慢档响应里的 traceId>"
curl -s "http://localhost:$PORT/test179/sla/chat?mode=fast"
curl -s "http://localhost:$PORT/test179/sla/judge?traceId=<快档响应里的 traceId>"
```

慢档预期（toolElapsedMillis 为样本值，布尔与 verdict 是确定性结论）：

```text
{"answer":"工单 T-1024 处理中。","traceId":"6b0a3ebd612d068ccd33cebe41cc02db","lesson":"拿 traceId 调 GET /test179/sla/judge?traceId=... 做分段判定"}
{"traceId":"6b0a3ebd612d068ccd33cebe41cc02db","toolElapsedMillis":252,"thresholdMillis":200,"overThreshold":true,"verdict":"标红：工具段超 SLO"}
```

快档预期：

```text
{"answer":"工单 T-1024 处理中。","traceId":"6b0a3ebf41d0b9669bacf1e779ddf8d2","lesson":"拿 traceId 调 GET /test179/sla/judge?traceId=... 做分段判定"}
{"traceId":"6b0a3ebf41d0b9669bacf1e779ddf8d2","toolElapsedMillis":0,"thresholdMillis":200,"overThreshold":false,"verdict":"达标：工具段在承诺内"}
```

**判读关键**：慢档 252 > 200 → `overThreshold=true`（标红），快档 0 → `false`（达标）——两次冷启动实测 252/256 均超线、快档恒 0，判定跨冷启不变。生产里把 `judge` 换成告警规则（elapsedMillis 分段指标 + 阈值），"哪段拖垮了承诺"从第一秒就有答案。

**场景四：银行·智能外呼合规回放——断线重连后时间线补帧**

**业务现场**：监管抽查要回放"这通外呼 Agent 每步干了什么、各花多久"；值班屏幕网络闪断是常态。**痛点**：普通流断线即丢——断线窗口里发生的阶段永远缺帧，回放不可用。**落点**：§6.3 规格速查的 `replay()` 家族——**新订阅者先回放最近 64 条再接实时**，断线窗口的帧只要还在窗口内就补得回来。**设计要点**：五步序列制造真断线（订阅→触发→掐断→盲发→重连），用"断线捕获里有没有 T7 帧"做双布尔机器判定；边界同样要记牢——**64 条窗口之外的更早事件仍要按 traceId 走档案**（§6.6 误区二）。

一条断线-盲发-重连补帧的时序：

```mermaid
sequenceDiagram
    autonumber
    participant D as 回放终端（curl -N）
    participant E as GET /test179/trace/events
    participant S as Sinks replay(64)
    participant H as AgentEventCollector
    D->>E: ① 订阅
    E->>S: asFlux 订阅
    Note over D,H: 连着时——请求一（T6）的帧实时送达并被收下
    H->>S: T6 的 4 条事件 tryEmitNext
    S-->>D: 实时 4 帧
    D->>D: ③ 连接被掐（网络闪断）
    Note over S: 断线窗口——请求二（T7）事件到达，<br/>订阅者已不在，帧只进 replay 缓冲、不丢
    H->>S: T7 的 4 条事件 tryEmitNext
    D->>E: ⑤ 重连订阅
    E->>S: 再次订阅
    S-->>D: 先回放缓冲（T7 的 4 帧在内）再接实时
    Note over D: 断线窗口的帧补齐——更早事件仍受 64 条窗口约束（§6.6 误区二）
```

读图引导：补帧不是端点层的特判逻辑——`replay(64)` 的"新订阅者先回放"语义天然覆盖断线重连，端点一行代码都没为它写。

验证（五步，`$!`/`kill` 制造真断线）：

```bash
(curl -sN --max-time 30 "http://localhost:$PORT/test179/trace/events" > s4-capture1.txt) &
SUB=$!
sleep 1
curl -s -G "http://localhost:$PORT/test179/patrol/tool" --data-urlencode "prompt=断线前的巡检"
sleep 1
kill $SUB; sleep 1
curl -s -G "http://localhost:$PORT/test179/patrol/tool" --data-urlencode "prompt=断线期间的巡检"
sleep 1
curl -sN --max-time 3 "http://localhost:$PORT/test179/trace/events" > s4-capture2.txt
grep -c '"traceId":"<请求二的 traceId>"' s4-capture1.txt
grep -c '"traceId":"<请求二的 traceId>"' s4-capture2.txt
grep '"traceId":"<请求二的 traceId>"' s4-capture2.txt | sed -E 's/.*"phase":"([A-Z_]+)".*/\1/'
```

预期（两个数字就是双布尔判定；T7=请求二 traceId 样本值）：

```text
0
4
LLM
TOOL
LLM
CHAT_CLIENT
```

**判读关键**：断线捕获里请求二（样本号 `6b0a3eca642a8085fc62196c52e9c5ba`）的帧数 = **0**——帧确实发到了"没有订阅者"的流上；重连捕获里同号帧数 = **4** 且 phase 序完整——断线窗口的帧被 replay 补齐。注意重连捕获是**全史回放**（窗口内所有历史帧都在），判读一律按号过滤——这正是场景二那套 grep 动作。窗口外的更早事件（>64 条）才需要按 traceId 走 04 关档案兜底。

**场景五：在线教育·答疑 Agent 课堂演示——15s 心跳保活**

**业务现场**：课堂上"AI 助教"页面一直挂着等人提问，前面还隔着 Nginx/网关。**痛点**：网关空闲超时（常见 60s）会把闲置 SSE 掐断——演示中途流死了，页面"假死"，课堂节奏全毁。**落点**：§6.4 的心跳合流 `mergeWith(Flux.interval 15s)`——PING 是端点层自造的展示事件（无观测语义，traceId=no-trace），每一拍都在向中间链路声明"这条连接活着"。**设计要点**：心跳间隔必须**小于**链路上最短的空闲超时；PING 帧形态固定（elapsedMillis=0、no-trace），前端按 phase=PING 忽略渲染即可。

验证（订阅挂 17 秒，抓一拍心跳）：

```bash
curl -sN --max-time 17 "http://localhost:$PORT/test179/trace/events" | grep PING
```

预期（1 拍；time 为样本值，拍点间隔 15s 以实测为准）：

```text
data:{"phase":"PING","name":"keepalive","detail":"心跳保活","elapsedMillis":0,"traceId":"no-trace","time":"2026-11-28T02:39:32.751665Z"}
```

**判读关键**：17s 窗口恰好 1 拍（15s 时发第一帧）——帧在、traceId=no-trace、elapsedMillis=0 三形态与 §6.4 的端点层自造事件口径逐字吻合。对照教材正文的心跳间隔：把 `Duration.ofSeconds(15)` 改大过网关空闲超时，这条 curl 就抓不到 PING——保活失效的现场就是这么静默发生的。

**场景六：保险·智能核保助手多坐席隔离——按 traceId 的端点过滤**

**业务现场**：多个核保员共用一块监控屏，时间线互相看见别人会话——在保险场景这不是体验瑕疵，是**合规事故**（跨单可见）。**痛点**：全局广播"互相看见"（§6.5 第一决策的现场），前端过滤是正文推荐，但带宽上不划算时要把过滤前置到端点。**落点**：§6.5 过滤判读的端点参数化版——`/mine?traceId=` 只推匹配事件；过滤写在 `mergeWith` 之后且**放行 PING**（否则保活被顺手滤死，15s 后连接被网关掐掉——场景五刚讲过的坑在过滤器里的变体）。**设计要点**：正文推荐"前端只渲染匹配"（逻辑简单不动 sink 结构），端点版把过滤前置省带宽——两形态按"带宽 vs 前端复杂度"取舍，合规底线都是"他号一帧都不渲染"。

验证（触发两会话，订阅 mine 只看 8 号会话）：

```bash
curl -s -G "http://localhost:$PORT/test179/patrol/tool" --data-urlencode "prompt=8 号会话的核保查询"
curl -s -G "http://localhost:$PORT/test179/patrol/direct" --data-urlencode "prompt=9 号会话的闲聊"
curl -sN --max-time 3 "http://localhost:$PORT/test179/trace/mine?traceId=<8 号响应里的 traceId>" > s6-capture.txt
grep -c '"traceId":"<8 号响应里的 traceId>"' s6-capture.txt
grep -c '"traceId":"<9 号响应里的 traceId>"' s6-capture.txt
grep -o '"traceId":"[^"]*"' s6-capture.txt | sort -u
```

预期（触发两条 JSON 略——形态同场景一；三个判定数字是核心）：

```text
4
0
"traceId":"6b0a3ee6c47d313d37d80ab42a897f06"
```

**判读关键**：8 号会话 4 帧全在（replay 穿过滤到达）、9 号会话 0 帧、distinct traceId 恰 1 个——他号一帧都不出端点，隔离在服务端收口。真实并发下再触发他号请求，mine 订阅仍只见目标号——过滤是流的属性，不随时间漂移。

❓ **一问自查**：六个场景分别在本篇哪条机制上拿到可断言的证据——并发分组（场景一）、帧序判读（场景二）、SLA 标红（场景三）、断线补帧（场景四）、心跳保活（场景五）、会话隔离（场景六）——各自靠什么形态的输出断言？（判据：并发分组 → distinct traceId=2、组内 phase 序 + 组长 4/2 帧可辨（§6.3/§6.4）；帧序判读 → 帧到达序=段闭合序 LLM→TOOL→LLM→CHAT_CLIENT，CHAT_CLIENT 帧压轴且 elapsedMillis≈全程（§6.2/§6.3）；SLA 标红 → judge 端点两布尔：慢档 252>200=true、快档 0≤200=false（§6.3 计时）；断线补帧 → 双布尔：断线捕获里盲发请求帧=0、重连捕获同号帧=4 且 phase 序完整（§6.3 规格表 replay 家族）；心跳保活 → 17s 窗口 1 拍 PING，帧 traceId=no-trace（§6.4）；会话隔离 → mine 过滤后 distinct traceId=1、他号 0 帧，PING 放行不掉保活（§6.5）。）

## 6.8 本关交付与下一关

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

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §6.7 企业级应用场景（15 行行业速查总表〔电商大促智能客服/云客服 SaaS 坐席工作台/制造设备报修派单/银行智能外呼合规回放/在线教育课堂演示/保险智能核保/政务一网通办审批/医疗互联网医院预问诊/物流异常件智能客服/证券投研问答终端/电信智能投诉处理/航旅退改签助手/游戏 GM 智能工单/汽车车机语音助手远程排障/全行业时间线上线评审——行业+落点组合与 13 夹各篇及本夹 00/02 篇速查表零重复，视角 = trace 时间线推给谁看怎么用〕+ 6 场景 × test179 自包含 demo 工程〔包根 test.test179，Boot 4.1 + spring-ai-client-chat 桩模型 + 双 tracing 坐标，零 LLM——FakeChatModel 剧本桩只覆写 call(Prompt) 唯一 abstract + getOptions() 返回 DefaultToolCallingChatOptions，观测包裹与真实模型同构：①运维值班大屏——双会话（工具流 4 帧/直答流 2 帧）并发广播按 traceId 分组，distinct=2 + 组长可辨 + 1 张广播分组时序图；②坐席工作台帧序判读——**实证沉淀：帧到达序=段闭合序 LLM→TOOL→LLM→CHAT_CLIENT（内层先闭合、chatClient 压轴且 elapsedMillis≈全程），与 §6.4 样例时间线业务序的张力如实标注**，前端按号聚合翻译业务序 + 日志关联段第三通道互证（boundedElastic 线程带号）；③SLA 分段标红——工具 slow 档固定 250ms 给确定性下界，judge 端点凭号点查 buffer 两布尔（252>200=true/快档 0=false），两次冷启（52269/52384）布尔不变；④断线重连补帧——五步真断线（订阅→触发→kill→盲发→重连）双布尔机器判定（断线捕获 0 帧/重连捕获 4 帧 phase 序完整）+ 1 张补帧时序图 + replay(64) 窗口边界回指 §6.6 误区二；⑤课堂演示心跳保活——17s 窗口抓 1 拍 PING（traceId=no-trace/elapsedMillis=0 帧形态原文）+ 网关空闲超时对照；⑥核保多坐席隔离——mine?traceId= 端点过滤版（distinct=1/他号 0 帧）+ 过滤放行 PING 不掉保活的坑〕）；三次冷启动（52186/52269/52384）结构字段逐字一致、随机号与即时值各不同；10 个源码块（pom/yaml/启动类/公共件 6 组/控制器 3 件）与 /tmp/test179 盘上文件程序化逐字节 diff 全 MATCH；SSE 帧结构实证（`data:` 冒号后无空格 od 取证、每帧间空行分隔、JSON 字段序=record 声明序、time 为 ISO-8601）；**首跑实抓两条新知**：WebFlux @RequestParam 实测只绑查询串（-d 表单体绑不上 prompt 落 null）、中文参数须 curl -G --data-urlencode（沿用 13 夹沉淀）；铁律 0 javap 补证：ChatClient.builder 五参重载、ToolCallingAdvisor.Builder.toolCallingManager、DefaultToolCallingManager.Builder.observationRegistry、ToolCallbacks.from、ChatModelObservationContext.builder().prompt().provider + getRequest()（继承自 ModelObservationContext）、AssistantMessage(String)/builder/ToolCall 四参 record、ChatResponse 双参构造、Generation(AssistantMessage)、ChatResponseMetadata.builder、DefaultToolCallingChatOptions.builder、JsonMapper.builder().build/writeValueAsString（tools.jackson 3.1.4）、@Tool 四属性、Mono.fromCallable/subscribeOn + Schedulers.boundedElastic + Flux.filter（reactor-core 3.8.6）——Hooks 开启时 boundedElastic 线程 span 随 Reactor Context 传播再证（14 夹 02 篇口径复现，日志关联段 [traceId-spanId] 在 boundedElastic-1 上照常带号）；原 §6.7 本关交付与下一关顺移 §6.8（篇内零 §6.7 自引；全库对 06 篇引用三形态 grep——README 与 05 篇全篇级链接、10 篇引 §6.3/§6.4/§6.6 均在插入点前，零受累）；篇尾补建变更史（本篇原无）。
