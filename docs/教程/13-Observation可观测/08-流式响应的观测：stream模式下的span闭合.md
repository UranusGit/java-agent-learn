# 流式响应的观测：stream() 模式下的 span 闭合与部分结果

> **定位**：真实工业 Agent 的前端几乎都是流式的（打字机效果，呼应 [教程 05-SpringAI核心机制/08-SSE流式通信]）。流式给观测带来三个新问题：**span 何时闭合？中断了怎么办？事件流和内容流怎么并行推送？** 这一关把巡检 Agent 升级为 `.stream()`，让观测体系跟上流式时代。
>
> **前置阅读**：[教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]~[05-前端展示：SSE推送观测时间线]。


## 8.1 流式观测与同步观测的差异

javap 实证：`ChatModelObservationContext` 有 `isStreaming()` 方法——框架埋点自己区分了流式。关键行为差异：

| 维度 | `.call()` | `.stream()` |
|---|---|---|
| ChatModel span 的 stop 时机 | 拿到完整 ChatResponse 后 | **流终止（完成/取消/错误）后** |
| `log-completion` 内容 | 完整回复 | 聚合后的完整文本（框架在流结束时聚合） |
| usage（token） | response 携带 | 流末 chunk 携带，中断则缺失 |
| 中断场景 | 少（同步） | 常见：前端关页面、网络断 |

`isStreaming()` 规格（javap 实证，spring-ai-model 2.0.0）：`public boolean isStreaming()`——无参，返回该次 ChatModel 调用是否处于流式模式；框架埋点用它区分 `.call()` / `.stream()` 两形态，你的 Handler 也能在 `supportsContext` 判型后向下转型调用它分流（比如流式跳过 token 计量，中断/完成照常记录）。

```mermaid
sequenceDiagram
    participant C as 前端/Postman
    participant S as 服务(Flux)
    participant L as LLM
    C->>S: GET /chat/stream (SSE)
    S->>L: 发起流式请求
    loop 每个 token 块
        L-->>S: chunk
        S-->>C: data: {token...}（内容流）
        Note over S: 观测 span 仍 open<br/>不产出中间事件
    end
    L-->>S: [DONE] 流结束
    S->>S: ChatModel span onStop（此刻才有完整 completion/usage）
    S-->>C: agent-event 观测事件（事件流）
```

**认知要点**：观测是"段落级"的，token 是"字符级"的——**不要试图为每个 token 发观测事件**（那会把观测系统变成第二倍的流量），内容流与观测流分开推。

**流式 usage 的捕获工程：默认已开、显式有坑、中断要补**（承接上表第三行；usage 蹲在哪根块、什么时刻落成指标是 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §5.1 盲区一] 的事，这里讲观测侧怎么接、缺了怎么补）。

**① 默认已开——缺计量先查自己，别先怪流式。** 1.x"流式丢 token 计量"的直觉在 2.0.0 已翻案：OpenAI 模块对流式请求**默认发末块 usage**（`internalStream` 源码 L841：`includeUsage(true) // Include usage by default for streaming`，spring-ai-openai-2.0.0-sources 实证）；末块 usage 随 `MessageAggregator` 折叠进 ChatModel 观测上下文，span stop 时由 07 关 §7.2 的内置 Meter Handler 落成指标。所以流式下 `agent.token.cost` 不涨，排查顺序是：自己 Handler 的判空逻辑（07 关 §7.3）→ 配置覆盖（见②）→ 最后才轮到怀疑框架。

**② 显式配置是整体接管，不是合并——漏写即关。** 一旦配了 `streamOptions`，默认值作废、逐字段映射（源码 L826：`includeUsage(ops.includeUsage() != null && ops.includeUsage())`——null 一律映射为 **false**）：

| 配置形态 | 真实签名（javap 实证，spring-ai-openai 2.0.0） | 行为 |
|---|---|---|
| 不配 streamOptions（默认） | — | 流末带 usage，正常完成的流式计量是齐的 |
| `.streamUsage(true)` | `OpenAiChatOptions.AbstractBuilder.streamUsage(boolean)`；sources L955-958 实证内部 = `StreamOptions.builder().from(旧值).includeUsage(v).build()` | 速记且安全，**推荐** |
| `.streamOptions(StreamOptions.builder().includeUsage(true).build())` | `StreamOptions` 为 record：`includeUsage()` / `includeObfuscation()` / `additionalProperties()`，Builder 有同名赋值方法 | 完整形态——要带 `includeObfuscation` 等原生参数时用 |
| `.streamOptions(...)` 里漏 includeUsage | `AbstractBuilder.streamOptions(StreamOptions)` | **坑**：includeUsage 映射为 false，等于亲手关掉流式计量 |

请求级写法（放进 `doStream` 的 `.options(...)`；`prompt().options()` 收 Builder 不收成品——[教程 23-SpringAI2-API基准]）：

```java
// Spring AI 2.0.0 —— import org.springframework.ai.openai.OpenAiChatOptions;
.options(OpenAiChatOptions.builder()
        .streamUsage(true))   // 速记形态；等价 streamOptions(StreamOptions.builder().includeUsage(true).build())
                              // 链尾不调 .build()——prompt().options() 收 Builder 本身
```

**③ 中断流的 usage 缺失，用对账口径兜底，不用代码填平。** 中断/出错的流聚合没跑完，该轮 usage 恒为缺（07 关 §7.3 的判空 return 保证 Handler 不崩、也不记零账），但账单照出——**指标 < 账单是流式成本的常态**，要管的是让缺口可估算：

- 缺口估算 ≈ **异常终止流数 × 完成流单流均价**。两个乘数都有现成数据源：异常终止流数 = 终止分桶计数器（8.3 的 `agent.stream.termination`，signal=ON_ERROR 与 CANCEL 之和）；单流均价 = `agent.token.cost` 累计 ÷ ON_COMPLETE 流数（分子按轮累计、分母按流计数，与账单"每流多轮合计"的口径自洽）。
- 告警盯**缺口占比**（缺口 ÷（指标 + 缺口））而非绝对值，超阈值（比如 5%）触发排查——[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断 §7.4] "把达标线变成可告警契约"的同一手法。
- **纪律：禁止在 Handler 里伪造 usage 补平缺口**——伪造的数会混进 `gen_ai` 标签体系污染 SLO 与归因；对账是报表层的乘法，不是埋点层的加法。想"在 `doOnNext` 里抢救末块 usage"的也请省下：中断路径上末块根本不会来，抢救逻辑救不了它要救的场景。

## 8.2 代码：流式巡检接口（`ChatController` v4 完整文件）

```java
// src/main/java/demo/demo01/controller/ChatController.java（本关完整版 v4）
package demo.demo01.controller;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

@RestController
@RequestMapping("/demo01")
public class ChatController {

    @Autowired
    private ChatClient client;

    @Autowired
    private AgentEventCollector eventCollector;

    @Autowired
    private ObservationRegistry registry;    // ★ 08 关起：手动埋"中断观测"用

    @GetMapping("/chat")
    public String chat(String prompt) {
        return client.prompt()
                .user(prompt)
                .call()
                .content();
    }

    @GetMapping("/events")
    public List<AgentEvent> events() {
        return eventCollector.drain();
    }

    @GetMapping(value = "/observe/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<AgentEvent>> observeStream() {
        return eventCollector.stream()
                .map(e -> ServerSentEvent.<AgentEvent>builder(e).event("agent-event").build());
    }

    @GetMapping(value = "/chat/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<String>> chatStream(String prompt) {
        String reqId = String.valueOf(System.nanoTime());   // demo 关联号；生产用 06 关 traceId
        return doStream(prompt)
                .doOnCancel(() -> Observation
                        .createNotStarted("agent.stream.cancelled", Observation.Context::new, registry)
                        .highCardinalityKeyValue("stream.req", reqId)
                        .observe(() -> { }))                 // 立即 start+stop 的事件观测
                .doOnError(e -> Observation
                        .createNotStarted("agent.stream.error", Observation.Context::new, registry)
                        .lowCardinalityKeyValue("phase", "stream")
                        .error(e)                            // 实例方法：记录异常（javap 实证，无静态 error(e, registry)）
                        .observe(() -> { }));
    }

    /** 内容流本体：同一套工具/观测埋点，换成 stream() */
    private Flux<ServerSentEvent<String>> doStream(String prompt) {
        return client.prompt()
                .system("你是工厂现场巡检与交接助手。")
                .user(prompt)
                .stream()
                .content()
                .map(token -> ServerSentEvent.<String>builder(token).event("delta").build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder("[完成]").event("done").build()));
    }
}
```

规格卡：`Observation.createNotStarted` 与链式配置（javap 实证，micrometer-observation 1.17.0）——这张表回答"中断观测这条链每环的签名、返回值，以及为什么传 `Context::new`"：

| 方法 | 签名 | 返回值 | 说明 |
|---|---|---|---|
| createNotStarted | `createNotStarted(String name, Supplier<Context> ctxSupplier, ObservationRegistry registry)` | `Observation` | 创建**但不 start** 的观测——start 时机交给 `observe()`；`Observation.Context::new` 给它一个裸 Context 工厂 |
| createNotStarted | `createNotStarted(String name, ObservationRegistry registry)` | `Observation` | 两参简版，Context 固定为 `Observation.Context`；重载共 5 个（含 Convention 变体） |
| lowCardinalityKeyValue | `lowCardinalityKeyValue(String k, String v)` | `Observation`（链式） | 低基数键值，进指标标签——只放可枚举值（07 关纪律） |
| highCardinalityKeyValue | `highCardinalityKeyValue(String k, String v)` | `Observation`（链式） | 高基数键值，只进 trace/事件流——`stream.req` 流水号放这里 |
| error | `error(Throwable)` | `Observation`（链式） | **实例方法**，把异常记进 Context——Handler 的 `onError` 回调才收得到（无 `error(e, registry)` 静态形态） |
| observe | `observe(Runnable)` | void | 立即 start → 执行 → stop；本关传空体 `() -> { }`，要的就是"开了马上关"的事件型 span |

原来的 `AgentEventCollector`、04 关 Convention/Filter、07 关指标 Handler **全部零改动**——这就是 02 关"生产者不认识消费者"架构的红利：埋点从 call 换 stream，消费侧原样工作。

## 8.3 中断与部分结果：观测的"如实记录"

WebFlux 铁律场景：客户端断开 → 上游取消 → Flux 终止。上面 `chatStream` 里的 `doOnCancel`/`doOnError` 就是观测的正确姿势——**记录中断本身**，而不是假装没发生。三个设计说明：

1. `doOnCancel`/`doOnError` 是 Reactor 的生命周期钩子（[教程 15-架构师进阶/16-响应式错误处理]），在此处埋"中断 span"最贴切——它标记的是**流的死亡方式**，业务上区分"用户主动取消"（cancel）与"系统异常"（error）。
2. `stream.req` 用高基数——它是流水号，只进 trace/事件流。
3. **部分结果的价值**：中断前已生成的 token 前端已经看到了，但 ChatModel span 的 stop 可能拿不到完整 completion。工业落地的思路：前端把已收到的 delta 上报回服务端存"部分结果"（断点续看的基础，[教程 11-企业级架构主干/05-多页面流式响应与会话管理]），观测侧记录中断原因即可，两者在审计层用 traceId 拼回完整现场。

**span 闭合时机的治理：把"流怎么死的"变成低基数指标。** 8.2 的 `doOnCancel`/`doOnError` 是**事件补记**——事后知道"死过一次"；聚合视角还缺一块账面：**每一种死法的比例与趋势**。答案挂在 `doFinally` 的终止信号上——框架自己就是这么闭合 span 的（spring-ai-openai-2.0.0-sources 实证，`internalStream` L346-L348）：

```java
// 框架原形（源码摘录，Spring AI 2.0.0）：错误记账 + 三值统一闭合 + 观测写回 Reactor Context
Flux<ChatResponse> observedResponses = chatResponses.doOnError(observation::error)
    .doFinally(s -> observation.stop())        // stop 挂 doFinally：ON_COMPLETE/ON_ERROR/CANCEL 三值都走到
    .contextWrite(ctx -> ctx.put(ObservationThreadLocalAccessor.KEY, observation));
```

`SignalType`（reactor-core 3.8.6 javap 实证）终止相关就三值——`ON_COMPLETE` / `ON_ERROR` / `CANCEL`，这正是 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2] 取消传播链在观测侧的收口：链上每一层 `doFinally` 都按这三个值分检。照抄成分桶计数器——在 8.2 的 `doStream` 上追加（既有行逐字未动，只在末尾加一环；另在类里新增一个字段）：

```java
    // ★ 本步新增：import io.micrometer.core.instrument.MeterRegistry;
    @Autowired
    private MeterRegistry meters;               // 终止分桶计数器用
```

```java
    /** 内容流本体：8.2 v4 基础上追加终止信号分桶（整方法替换形态） */
    private Flux<ServerSentEvent<String>> doStream(String prompt) {
        return client.prompt()
                .system("你是工厂现场巡检与交接助手。")
                .user(prompt)
                .stream()
                .content()
                .map(token -> ServerSentEvent.<String>builder(token).event("delta").build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder("[完成]").event("done").build()))
                // ★ 本步新增：终止信号三值分桶——signal 标签 3 个可枚举取值，07 关基数纪律内安全
                .doFinally(signal -> meters.counter("agent.stream.termination",
                        "signal", signal.name()).increment());
    }
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    T["流终止<br/>doFinally 收到 SignalType"] --> D{"signal = ?"}
    D -->|ON_COMPLETE| K1["完成桶<br/>span 带完整 completion/usage 闭合<br/>usage 落成 token 指标"]
    D -->|ON_ERROR| K2["错误桶<br/>span 记 error 后闭合<br/>completion/usage 双缺"]
    D -->|CANCEL| K3["取消桶<br/>span 照常 stop 但数据残缺<br/>补记：cancelled 事件 + 前端上报部分结果"]
    K1 --> M["agent.stream.termination<br/>signal 标签三值分账"]
    K2 --> M
    K3 --> M
```

**取消桶的补记纪律**：CANCEL 时 span 也 stop 了（`doFinally` 照跑，取消不跳过收尾），但它带的 completion/usage 是残缺的——残缺 span **不许删、也不许伪造数据填平**。审计拼现场按三件套关联：残缺的 ChatModel span（traceId）+ `agent.stream.cancelled` 事件观测（8.2 已埋）+ 前端上报的部分结果（本节第 3 点）——三者对上，中断现场才完整。

**工具观测孤儿 span：断链的检测与修复。** [教程 05-SpringAI核心机制/09-流式执行链源码解析 §5.1 盲区二] 讲了断链机制（工具观测的父链挂在 `ToolCallReactiveContextHolder`，holder 的 Context 来自流式链路的 Reactor Context——`ToolCallingAdvisor` 在 `deferContextual` 里装配 L309、`DefaultToolCallingManager` 源码取 KEY 当父观测，两处均实证）。本篇补观测侧的两件事：**断没断怎么第一时间知道，断了往哪儿接**。

检测——**无父 span 告警**（完整文件，07 关 Handler 同款写法：supportsContext 判型 + 单一职责）：

```java
// src/main/java/demo/demo01/obs/ToolOrphanWatchHandler.java（完整文件）
package demo.demo01.obs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 无父 span 告警：工具观测的显式父链一断，这里第一时间知道 */
@Component
public class ToolOrphanWatchHandler implements ObservationHandler<ToolCallingObservationContext> {

    @Autowired
    private MeterRegistry meters;   // demo01 习惯：字段注入

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStart(ToolCallingObservationContext context) {
        // 显式父链为空 = 管理器没拿到父观测（DefaultToolCallingManager 源码同款判据：
        // holder 的 ContextView 里没有 ObservationThreadLocalAccessor.KEY）→ TOOL span 即将成孤儿
        if (context.getParentObservation() == null) {
            meters.counter("agent.tool.orphan").increment();
            // 工具名/工具 callId 这类高基数细节只进日志与事件流，不进指标标签（07 关基数纪律）
        }
    }
}
```

`getParentObservation()`（javap 实证，micrometer-observation 1.17.0）：`public ObservationView getParentObservation()`——返回该观测的显式父；管理器拿不到父时传的就是 null，Handler 侧看到 null 即孤儿。

**基线校准（判据，别跳过）**：2.0.0 sources 实证——`ToolCallReactiveContextHolder.setContext` 全框架只有**流式** `ToolCallingAdvisor` 一处调用（L309）；同步 `.call()` 路径的 holder 无人装配，工具观测的显式父链天生为 null。所以 `agent.tool.orphan` 的健康基线 = 同步工具调用的累计增速，**告警判据：只压流式流量（只打 `/demo01/chat/stream`、不发 `/demo01/chat`）时该计数仍增长 = Context 断链实锤**。

修复——**Context 透传核对清单**（断链的真凶都是"订阅链断了"，不是"线程换了"；Context 语义正本 [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §1.2]，桥接开关实证 [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]）：

1. **总闸先查**：`Hooks.enableAutomaticContextPropagation()` 在不在（06 关挂在 main 第一行）——它管 ThreadLocal 侧（日志 MDC、旧式 ThreadLocal 代码）的桥接；span 孤儿多半不是它造成的，但排查先把总闸查了，两类断链一起排；
2. **链上禁裸 `subscribe()`**：在 StreamAdvisor 的 `doOnNext` 里手动 `flux.subscribe()` 旁路消费 = 开新订阅链，Context 不随行——旁路消费改用 `deferContextual` 取住 Context 再显式传；
3. **Sinks/HOT 流是断点**：工具结果经 `Sinks` 转发（[教程 03-WebFlux与响应式编程/03-Sinks详解] 形态）时，Context 停在订阅侧、到不了发射侧——入口取出 KEY、出口写回（形态见下）；
4. **`publishOn`/`subscribeOn` 不背锅**：只换线程不丢 Context——Context 随订阅走、不随线程走，别把切线程误当断链原因。

断点修复的通用形态（概念骨架：`detouredChain` 为你绕出主链的子链；真实 API 见 [教程 23-SpringAI2-API基准]）：

```java
// 概念代码 —— reactor-core 3.8.6 / micrometer-observation 1.17.0
Flux.deferContextual(entrance -> {                    // 入口：断点前 Context 还在，先把 KEY 取住
        Object parentObs = entrance.getOrDefault(ObservationThreadLocalAccessor.KEY, null);
        return detouredChain
                // 出口：写回 KEY——绕行后接回内层的 deferContextual 才读得到父观测
                .contextWrite(ctx -> parentObs != null
                        ? ctx.put(ObservationThreadLocalAccessor.KEY, parentObs) : ctx);
    })
```

## 8.4 事件流与内容流的并轨（前端时间线升级）

05 关的 `/observe/stream` 推观测事件，本关的 `/chat/stream` 推内容。前端两条 EventSource 并联：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 服务端
        I["/chat/stream<br/>内容流 delta/done"]
        O["/observe/stream<br/>观测流 agent-event"]
    end
    I -->|EventSource A| F["React 页面<br/>左：时间线 右：打字机"]
    O -->|EventSource B| F
```

前端体验：打字机逐字输出的同时，右侧时间线依次点亮 `CHAT_CLIENT → LLM → TOOL → LLM`——**用户第一次"看见 Agent 思考"**。这也是 Agentic UI 的核心手法之一（[教程 10-React前端与AgenticUI/03-Agentic-UI设计]）。

## 8.5 Postman 测试

| 用例 | 操作 | 现象 |
|---|---|---|
| 流式巡检 | `GET http://localhost:8081/demo01/chat/stream?prompt=现在几点？当前什么班次？给交接记录写一句总结` | Postman 逐条收到 `event: delta` 的 token，最后 `event: done` |
| 观测滞后性验证 | 同时订阅 `/observe/stream`，再发上面请求 | LLM 相关观测事件在**流结束后**才出现（span 在流终止时 stop）——与 8.1 时序图一致 |
| 中断观测 | 发起流式请求后，立即在 Postman 点 Cancel | console 出现 `agent.stream.cancelled` 观测；无 ERROR 事件（cancel 不是 error） |
| 工具照常 | 流式 prompt 里要求查两台设备 | 内容流里能观察到"卡顿-恢复"节奏（工具执行时不吐 token），时间线出现 TOOL 事件——用户可感知的工具等待 |
| 事件流对照 | `GET /demo01/events` | 与同步模式结构一致（CHAT_CLIENT/LLM/TOOL），验证消费侧零改动 |
| 终止分桶 | 打两次流式请求：正常完成 1 次、中途 Cancel 1 次，再查 `GET /actuator/metrics/agent.stream.termination` | `availableTags` 出现 `signal`，values 含 `ON_COMPLETE` 与 `CANCEL`，各自 COUNT ≥1 |
| 孤儿基线校准 | 只压流式：连打数次带工具的 `/demo01/chat/stream`，查 `GET /actuator/metrics/agent.tool.orphan` | 健康链路下计数**不涨**；若上涨 = Context 断链实锤，按 8.3 核对清单逐条查 |

## 8.6 本关沉淀

- 流式下 span 在**流终止时**才闭合，usage/completion 此刻才完整；中断则如实记录；
- 内容流与观测流分离推送，绝不为每 token 发观测；
- `doOnCancel`/`doOnError` 是中断观测的正确挂点；cancel ≠ error，业务含义不同；
- 埋点从 call 换 stream，Handler/Convention/Filter 零改动——架构红利的直接验证。
- 流式 usage 2.0.0 默认已开（末块携带）；显式 `streamOptions` 整体接管、漏 `includeUsage` 即关——缺计量先查配置再查 Handler。
- 中断流的 usage 缺失用对账口径兜底（异常终止流数 × 完成流单流均价），禁止在 Handler 伪造补平。
- `doFinally` 的 SignalType 三值分桶把"流怎么死的"变成低基数指标——事件补记回答"哪一次"，指标口径回答"比例与趋势"。
- 工具 span 成孤儿先查 Context 断链：无父告警计数 + 透传核对清单，修复 = 入口取出 KEY、出口 contextWrite 写回。

**下一关**：Advisor 链与 RAG 检索的观测。→ [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测]

## 8.7 企业级应用场景


> **本节做什么**：§8.1-8.6 给了流式观测的完整机制——`isStreaming()` 的模式自区分、span 在流终止时才闭合、`doOnCancel`/`doOnError` 的事件补记、`doFinally` 三值分桶、双流并轨。这些是**机制**；本节把它们装进**流式观测的行业现场**：流式客服的中断如实记录、直播审核的错误终止分账、行情问答的滞后取证、智能外呼的确定性取消演练、长视频的 usage 缺口对账、有声书的审计拼图——六个场景同一件核心事：**让"流怎么死的、死了留下什么、缺口有多少"从感觉变成可取证、可对账、可拼回的数**。分工说清楚：与 §8.8 的分工——那边回答"什么场景该上流式观测、哪些坑别踩"的选型判断题，本节回答"决定要做之后，各行业怎么落"的行业现场题；与 00-07 关场景节的分工——00 关是接入**看见**、01 关是**读懂**、02 关是**治理**、03 关是**存证**、04 关是**合规**、05 关是**出门**、06 关是**贯穿**、07 关是**入账**，本关是**流式账**——span 闭合时机跟着流的生死走，中断与部分结果都要如实入账。六个场景的行业+落点组合与前八关零重复。
>
> **零真实 LLM + 流式桩口径（本篇特化）**：六个场景的"模型行为"由流式剧本桩扮演——`FakeStreamChatModel` 覆写 `stream(Prompt)`（javap 实证，spring-ai-model 2.0.0：它是 default 方法，函数体只有一句 `throw new UnsupportedOperationException("streaming is not supported")`，**不覆写它，流式场景直接炸**——这是流式桩与 07 关同步桩〔只覆写 `call(Prompt)`〕的本质差别）；桩内观测包裹与 `OpenAiChatModel.internalStream` sources 逐行同构（`.streaming(true)`、`doOnError(observation::error)`/`doFinally(s -> observation.stop())`/`contextWrite` 三件套、`MessageAggregator` 聚合回填）。usage 数字由桩定死——`/actuator/metrics` 出口的 token 指标值确定性可逐字对账。取消路径有两条：**真断连**（curl `--max-time` 限时掐断，触发与生产同一条取消传播链）与**确定性截断**（`cancelAfter` 参数走 `Flux.take`，服务端演练开关）——真断连的断开时机受时序影响，受它影响的帧数以实测为准（本批三次冷启动 34 份输出逐字节一致，含帧样本）。`/events` 出账按固定分组序（LLM→CHAT_CLIENT→STREAM_LIFECYCLE）且不带行号——LLM 与 CHAT_CLIENT 的 stop 在不同线程收尾，落账先后受调度影响，分组定序后才谈得上跨冷启动逐字对账。每个 demo 照抄即可独立运行。

### 8.7.1 场景速查总表（按行业）


| 行业/业务线 | 现场：流式观测要解决什么 | 卡点：为什么"没治理"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 在线客服·流式客服会话 | 用户问到一半直接关页面，会话在日志里"失踪" | 中断没有记录，客诉回放只能靠猜 | 真断连触发 `doOnCancel` 事件补记，取消观测带 `stream.req` 关联号（§8.2，场景一） |
| 智能外呼·呼叫中心 | 用户挂断电话，外呼流要立即停止且留痕 | 挂断后模型还在烧 token，账单与通话时长对不上 | `cancelAfter` 确定性截断 + termination 的 CANCEL 桶差值对账（§8.3 分桶，场景四） |
| 适老服务·语音问答终端 | 老人中途打断是常态，会话完成率天然低 | 拿完成率当唯一 KPI，"打断多"被误判成服务质量差 | ON_COMPLETE/CANCEL 分桶比例当真实 KPI（§8.3，场景四同款机制） |
| 网络视听平台·直播弹幕审核 | 审核流因上游异常中断，那一段弹幕无人把关 | 错误终止与用户取消混进同一类"没跑完"，复盘分不清 | `doOnError` 事件观测带异常类名 + ON_ERROR 桶与 CANCEL 分账（§8.2/§8.3，场景二） |
| 长视频平台·AI 剧情问答 | 大流量问答按 token 对账，中断流却没进指标 | 指标 < 账单被当成"计量 bug"，其实是流式常态 | 完成流末块 usage 入账、取消流恒缺 + 缺口公式对账（§8.1 usage 工程，场景五） |
| 有声书平台·AI 问书助手 | 通勤听书网络抖动频繁，断点续听是刚需 | "断在哪"没有证据，续播位置靠猜 | 残缺 span + 取消事件 + 部分结果三件套拼现场（§8.3 第 3 点，场景六） |
| 体育直播·赛况问答 | 进球瞬间问答洪峰，用户刷到一半就换页面 | 观测只有完成流，洪峰期的真实流失看不见 | termination 三桶计数当全量会话账，CANCEL 占比当流失信号（§8.3，场景四同款机制） |
| MCN 直播运营·提词助手 | 主播端弱网环境，提词流中断率高 | 每个中断都当 ERROR 告警，值班被骚扰 | cancel 与 error 分流：取消不进错误告警（§8.3 设计说明 1，场景一/二对照） |
| 期货公司·盘中行情问答 | 交易时段延迟敏感，观测数据"什么时候能查"没人说得清 | 查账查得太早，LLM 行还没落，误判"观测丢了" | span 流终止才闭合：流中途查账为空是预期（§8.1 时序图，场景三） |
| 基金投顾·净值问答 | 每次问答都有预算，要按完成流归因 | 中断流把预算账搅乱，归因口径对不齐 | 完成流 usage 桩定入账、CANCEL 流零贡献（§8.1 ③，场景五同款机制） |
| 地图导航·途中语音问答 | 高速场景网络切换频繁，流中断率高 | 只统计完成流会话量，漏掉大半真实使用 | 三桶计数之和 = 全量会话账（§8.3，场景四同款机制） |
| 远洋航运·卫星窄带问答 | 卫星链路抖动，中断是常态而非异常 | 指标缺口巨大又不敢补数，报表没人敢签 | 缺口估算（异常终止流数 × 完成流均价）+ 占比告警（§8.1 ③，场景五同款机制） |
| 视频会议·实时纪要助手 | 会议中途掉线，纪要生成流中断 | 断掉的那段纪要没有留底，补录靠人工 | 部分结果上报回存 + 审计端点拼完整现场（§8.3 第 3 点，场景六同款机制） |
| 全行业·流式观测改造评审 | 评审"存量流式接口要不要补中断观测" | 各说各话，有人狂埋 `doOnNext` 有人什么都不加 | 事件补记 + 三值分桶 + 部分结果三层齐备才够（§8.2/§8.3，本节六场景汇总） |
| 全行业·双流并轨成本评审 | 评审"观测事件会不会把内容流挤爆" | 担心第二倍流量，观测改造被整体否决 | 段落级观测 vs 字符级 token：事件只在流终止时发（§8.1 认知要点，场景三实证） |

速查表的读法：**卡点列**是"没有流式观测"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（中断事件补记、三值分桶、usage 对账口径、部分结果三件套、双流并轨）——没有一个落点需要本篇之外的新 API。

### 8.7.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：一个流式剧本桩 + 一本事件账本 + 一个流式控制器，一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由流式剧本桩扮演，usage 数字桩定，指标值逐字可对账。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test168`、启动类 `ApplicationTest168`、路由前缀 `/test168/**`、profile 名与配置文件名 `application-test168.yaml` 逐字一致；工程号本身可以换（本篇 = **test168**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 60609 (http)` 后，执行 `export PORT=60609`，下文 curl 统一用 `http://localhost:$PORT/...`（60609 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。**中文查询参数一律用 `curl -G --data-urlencode` 代劳编码**——把 UTF-8 原始字节直接排进请求行是协议违规，reactor-netty 会直接 400（本批首跑实抓：ASCII 参数通、中文参数全 400，改 `-G --data-urlencode` 后全通）。请求关联号 `reqId` 用自增号（`req-1`、`req-2`…）——正文 §8.2 示例用的 `nanoTime` 在真实工程里没问题，但 demo 输出要跨冷启动逐字对账，自增号才可复现；生产换 06 关 traceId。

骨架目录树（六个场景共用这一个工程；桩/账本/控制器三件是全部场景的公共底座）：

```text
test168/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + 聊天观测自动装配件
└── src/main/
    ├── java/test/test168/
    │   ├── ApplicationTest168.java                    # 启动类:挂 profile test168(骨架节给出全文)
    │   ├── config/
    │   │   └── AgentStackConfig.java                  # 公共件:流式桩 Bean + 架在桩上的 ChatClient
    │   ├── stub/
    │   │   └── FakeStreamChatModel.java               # 公共件:流式剧本桩(stream() 观测包裹与真模型同构)
    │   ├── obs/
    │   │   └── AgentEventCollector.java               # 公共件:事件账本 Handler(/events 与 /observe/stream 双出口)
    │   └── controller/
    │       └── StreamObservationController.java       # 六场景共用端点:内容流/观测流/账本/部分结果/审计
    └── resources/
        └── application-test168.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；**聊天观测自动装配件是本工程的关键一着**——内置 token 指标 Handler Bean 从它来，取消流"usage 恒缺"的可观测行为靠它取证，场景五的对账证据就在它的判空分支上）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test168</artifactId>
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
        <!-- WebFlux 栈:流式 SSE 出口与 /actuator 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:双钥匙——自动装配 ObservationRegistry(桩与 Handler 才有真总线可挂)与 MeterRegistry
             (终止分桶计数器与内置 token 指标的本体);/actuator/metrics 直查端点也随它就位 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链(含流式 DefaultStreamResponseSpec),桩模型所在
             ChatModel SPI,BOM 管版本;本工程零工具场景,不引 tool 自动装配也不受影响 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- 聊天观测自动装配模块:内置 ChatModelMeterObservationHandler Bean 从这里来——
             取消流的 usage 缺口要靠它"只记完成流"的可观测行为来取证(场景五的对账证据) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-chat-observation</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 全场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（`server.port: 0` 随机端口 + 排除无关自动配置 + 放开指标端点）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(模型由流式桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
management:
  endpoints:
    web:
      exposure:
        # 流式观测的 HTTP 出口:/actuator/metrics 查终止分桶(agent.stream.termination 的 signal 标签)
        # 与内置 token 指标(gen_ai.client.token.usage 的缺口对账),全走这一个端点
        include: health,metrics
```

启动类全文：

```java
// test/test168/ApplicationTest168.java —— 启动类:挂 profile test168(与配置文件名逐字自洽)
// 包根 test.test168:组件扫描覆盖 config/stub/obs/controller 全部子包——
// 流式桩(stub/)、事件账本(obs/)与流式控制器(controller/)都是普通 Bean,Boot 自动收集挂进管线。
package test.test168;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest168 {

    public static void main(String[] args) {
        // main 只做两件事:挂 profile + 启动——观测装配全交给自动配置(本篇知识点的本体),
        // 启动类里不放任何一行业务/观测代码,这是与 demo01 主工程一致的纪律
        // setAdditionalProfiles:profile 名与 application-test168.yaml 逐字一致,四处自洽纪律之一
        SpringApplication app = new SpringApplication(ApplicationTest168.class);
        app.setAdditionalProfiles("test168");
        app.run(args);
    }
}
```

Agent 装配全文（流式桩 Bean + 架在桩上的 ChatClient；客户端栈全是真的，只有"模型行为"由桩扮演）：

```java
// test/test168/config/AgentStackConfig.java —— Agent 装配:流式桩 Bean + 架在桩上的 ChatClient。
// 客户端栈(流式 DefaultStreamResponseSpec、advisor 链、观测壳)全是真的,只有"模型行为"由桩扮演——
// 这正是 §8.2 埋点换 stream() 后 Handler/Convention/Filter 零改动的结构前提。
package test.test168.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test168.stub.FakeStreamChatModel;

@Configuration
public class AgentStackConfig {

    /** 流式桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉;registry 注入让桩发出的模型观测与真模型同构 */
    @Bean
    public FakeStreamChatModel fakeStreamChatModel(ObservationRegistry registry) {
        return new FakeStreamChatModel(registry);
    }

    /** ChatClient 架在桩上:四参 builder(模型/registry/两个 Convention 槽位传 null 回退 Default 约定)——
     *  尾部工具循环顾问 Builder 不传(本工程零工具场景),builder 对 null 兜底创建默认 ToolCallingAdvisor
     *  (DefaultChatClientBuilder sources 实证 requireNonNullElse 分支),链上照常有一条空转的工具顾问 */
    @Bean
    public ChatClient chatClient(FakeStreamChatModel stub, ObservationRegistry registry) {
        return ChatClient.builder(stub, registry, null, null).build();
    }
}
```

**流式剧本桩全文（本 demo 的正文——与 07 关同步桩的三处本质差别全在这一个文件里）**：

```java
// test/test168/stub/FakeStreamChatModel.java —— 流式剧本桩:替身替我们固定"模型行为",桩外全是真的。
// 铁律 0 实证(spring-ai-model 2.0.0):ChatModel.stream(Prompt) 是 default 方法,函数体只有一句
// throw new UnsupportedOperationException("streaming is not supported")——不覆写它,流式场景直接炸,
// 这是流式桩与同步桩(07 关 FakeChatModel 只覆写 call)的本质差别。
// stream() 内部的观测包裹与 OpenAiChatModel.internalStream sources 逐行同构:
// ChatModelObservationContext.builder().streaming(true) 对应 isStreaming()=true、
// doOnError(observation::error) + doFinally(s -> observation.stop()) + contextWrite 写回 KEY、
// MessageAggregator.aggregate(..., observationContext::setResponse) 在流终止时聚合回填响应——
// 取消/出错时聚合不完成,setResponse 不发生,usage 对观测侧恒缺(场景五对账的机制根源)。
package test.test168.stub;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import reactor.core.publisher.Flux;

public class FakeStreamChatModel implements ChatModel {

    /** 块节奏:每块间隔 600ms——给"流中途"留出可探测的时间窗(场景三的滞后取证靠它),也让
     *  真断连(curl --max-time)能稳定落在"已收到若干块"的区间;只影响节奏不影响内容与顺序 */
    static final Duration PACING = Duration.ofMillis(600);

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,内置 token 指标 Handler 才有数可记 */
    private final ObservationRegistry registry;

    /** 一份流式剧本 = 块序列 + 可选的终止错误:error 非 null 时块吐完接着 error(场景二的 ON_ERROR 路径) */
    private record StreamScript(List<ChatResponse> chunks, Throwable error) {
    }

    /** 流式剧本队列:控制器每发一次请求前 pushScript 整份塞入,stream() 每被订阅一次弹一份(按序消费) */
    private final Deque<StreamScript> scripts = new ArrayDeque<>();

    public FakeStreamChatModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 塞剧本:整份追加(带可选终止错误)——每场景自带完整剧本,重复 curl 同端点输出逐字相同 */
    public void pushScript(List<ChatResponse> chunks, Throwable error) {
        scripts.addLast(new StreamScript(chunks, error));
    }

    /** 剧本件:纯文字块(不带 usage 的中间块)——AssistantMessage 直接包 Generation,流式协议的一块 */
    public ChatResponse chunk(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))),
                ChatResponseMetadata.builder().build());
    }

    /** 剧本件:末块(带桩定 usage,对应真供应商 include_usage 的末块行为)——DefaultUsage 两参构造,
     *  totalTokens 由构造器按和补齐;MessageAggregator 聚合时从 metadata.usage 取数回填观测上下文 */
    public ChatResponse lastChunk(String content, int promptTokens, int completionTokens) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))),
                ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(promptTokens, completionTokens))
                        .build());
    }

    /** 同步路径(ChatModel 唯一 abstract,必须实现):本篇场景全走流式,这里给 07 关同款的最小观测包裹,
     *  供"同步 vs 流式"的对照——观测上下文不传 streaming(true),isStreaming() 即 false */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")
                .build();                              // 不调 .streaming(true):同步形态,isStreaming()=false
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
                .observe(() -> obsContext.setResponse(chunk("（同步兜底答复）")));
        return obsContext.getResponse();
    }

    /** 流式路径:观测包裹与 OpenAiChatModel.internalStream sources 同构——这是本桩的正文 */
    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        // deferContextual:父观测从订阅链的 Reactor Context 里取(与真模型同款)——没有显式父时是 null
        return Flux.deferContextual(contextView -> {
            // 观测上下文三要素:prompt(请求侧)/provider(标签)/streaming(true)——isStreaming() 由此为 true,
            // 账本 Handler 在流式行里把它原样打出(场景三的机器证据之一)
            ChatModelObservationContext observationContext = ChatModelObservationContext.builder()
                    .prompt(prompt)
                    .provider("fake")
                    .streaming(true)
                    .build();
            Observation observation = ChatModelObservationDocumentation.CHAT_MODEL_OPERATION.observation(
                    new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                    () -> observationContext, this.registry);
            Observation parentObservation = contextView.getOrDefault(ObservationThreadLocalAccessor.KEY, null);
            observation.parentObservation(parentObservation);
            // 显式 start(与真模型同款):在父观测的短暂 scope 里启动——观测名(gen_ai.client.operation)在
            // start 时才由 Convention 写进 Context;漏了它 Handler 只收得到 stop,观测名永远是空(实测踩坑)
            try (Observation.Scope ignored = parentObservation != null ? parentObservation.openScope()
                    : Observation.Scope.NOOP) {
                observation.start();
            }
            // 弹剧本:队列为空时兜底一份完成剧本——防御性出口,正常场景剧本永远先于订阅就位
            StreamScript script = scripts.poll();
            if (script == null) {
                script = new StreamScript(List.of(chunk("（剧本已耗尽，"), lastChunk("桩兜底答复。", 5, 4)), null);
            }
            // 块流:固定节奏逐块吐;error 非 null 时块吐完接 error——终止信号由此分出 ON_ERROR 与 ON_COMPLETE
            Flux<ChatResponse> chatResponses = emit(script);
            // 三件套与真模型逐字同构:错误记账 → 三值统一闭合(doFinally:完成/错误/取消都走到) →
            // 观测写回 Reactor Context(下游 deferContextual 才读得到父观测)
            Flux<ChatResponse> observedResponses = chatResponses
                    .doOnError(observation::error)
                    .doFinally(s -> observation.stop())
                    .contextWrite(ctx -> ctx.put(ObservationThreadLocalAccessor.KEY, observation));
            // 聚合回填:流正常走完才聚合出完整响应(setResponse)——取消/出错则不发生,completion/usage 恒缺
            return new MessageAggregator().aggregate(observedResponses, observationContext::setResponse);
        });
    }

    /** 返回可装工具的选项基座:不覆写时 per-call options 与工具池被静默丢弃(13 夹批次沉淀的双静默坑)——
     *  本工程虽零工具场景,纪律照守:基座统一 DefaultToolCallingChatOptions */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 块流组装:固定节奏逐块吐;error 非 null 时块吐完接 error——终止信号由此分出 ON_ERROR 与 ON_COMPLETE */
    private Flux<ChatResponse> emit(StreamScript script) {
        Flux<ChatResponse> paced = Flux.fromIterable(script.chunks()).delayElements(PACING);
        return script.error() != null ? paced.concatWith(Flux.error(script.error())) : paced;
    }
}
```

对照读桩（三处差别，都 javap/sources 实证）：

| 差别点 | 同步桩（07 关 FakeChatModel） | 流式桩（本篇 FakeStreamChatModel） |
|---|---|---|
| 覆写入口 | 只覆写 `call(Prompt)`（唯一 abstract） | **必须再覆写 `stream(Prompt)`**——default 方法默认抛 UnsupportedOperationException |
| 观测上下文 | `builder()` 不传 streaming，`isStreaming()`=false | `.streaming(true)`——`isStreaming()` 由此为 true（§8.1 规格的写入侧） |
| 响应回填时机 | `observe()` 内同步 `setResponse` | `MessageAggregator` 在**流终止时**聚合回填——取消/出错则不发生 |

事件账本全文（认领面收窄版 + 双出口 + 分组定序出账）：

```java
// test/test168/obs/AgentEventCollector.java —— 事件账本 Handler:认领三类观测上下文,在终止面落一行账。
// 认领面(02 关"认领一切"账本 Handler 的收窄版):聊天客户端观测 + 聊天模型观测 + 本篇自埋的两颗
// 中断生命周期观测(agent.stream.*)——HTTP 服务器观测等其他上下文一概不认,账本才只剩 Agent 相关行。
// 落账时机只选终止面(onStop/onError):流式 span 在流终止时才闭合,所以"流中途查账必然为空"——
// 这正是 §8.1 时序图"观测滞后性"的机制本体,场景三拿它做滞后取证。
// 双出口:drain() 给 /events(JSON 快照),stream() 给 /observe/stream(SSE 并轨出口,§8.4 双流之一)。
package test.test168.obs;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Sinks;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    /** 一行账:seq 全局递增(审计按区间取行的坐标);streamReq 是 §8.2 埋的中断关联号(高基数只进事件流);
     *  streaming/responsePresent/usagePresent 三旗只在 LLM/CHAT_CLIENT 行有意义,生命周期行填 null */
    public record EventRow(long seq, String phase, String name, String streamReq, Boolean streaming,
                           Boolean responsePresent, Boolean usagePresent, String errorClass) {
    }

    /** 出账行(无 seq):LLM 与 CHAT_CLIENT 的 stop 在不同线程收尾,落账先后受调度影响——
     *  对外出账按固定分组序(LLM→CHAT_CLIENT→STREAM_LIFECYCLE)且不带 seq,跨冷启动逐字可对账 */
    public record EventLine(String phase, String name, String streamReq, Boolean streaming,
                            Boolean responsePresent, Boolean usagePresent, String errorClass) {
    }

    /** 账本本体:并发队列——Handler 回调来自 Reactor 的多个调度线程,必须并发安全 */
    private final Deque<EventRow> rows = new ConcurrentLinkedDeque<>();

    /** 全局行号:跨请求单调递增,审计端点按"请求起点之后的行"切区间 */
    private final AtomicLong seq = new AtomicLong();

    /** SSE 出口:replay().all() 全量重放——迟到的订阅者能看到此前全部落账事件(晚订 curl 也能取帧) */
    private final Sinks.Many<EventRow> sink = Sinks.many().replay().all();

    /** 当前全局行号(下一位):控制器在请求开头取它当审计区间起点 */
    public long currentSeq() {
        return seq.get();
    }

    /** 认领面:两类框架观测 + agent.stream.* 生命周期观测;supportsContext 判型(01 关纪律,判名会踩 NPE) */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || (context.getName() != null && context.getName().startsWith("agent.stream."));
    }

    @Override
    public void onStart(Observation.Context context) {
        // 有意不落账:流式观测的看点在"终止面长什么样",start 行只会让账本在流中途就有内容——
        // 那反而遮住"观测滞后"这个本篇主角(场景三的机器证据就是流中途查账为空)
    }

    @Override
    public void onStop(Observation.Context context) {
        record(rowOf(context, null));
    }

    @Override
    public void onError(Observation.Context context) {
        // 先 error 后 stop 是观测生命周期的固定次序(01 关场景五 [start, error, stop])——
        // 错误行与终止行都会出现,错误行带异常简名,终止行看三旗
        Throwable error = context.getError();
        record(rowOf(context, error != null ? error.getClass().getSimpleName() : "Unknown"));
    }

    /** 三类上下文分流:判型 instanceof(不判名)——ChatModelObservationContext 上还能读 isStreaming(),
     *  §8.1"框架埋点自区分流式"在此变成账本里的一个布尔列 */
    private EventRow rowOf(Observation.Context context, String errorClass) {
        String phase;
        Boolean streaming = null;
        Boolean responsePresent = null;
        Boolean usagePresent = null;
        if (context instanceof ChatModelObservationContext model) {
            phase = "LLM";
            streaming = model.isStreaming();          // javap 实证:框架埋点自带的流式旗标
            ChatResponse response = model.getResponse();   // 取消/出错时聚合未发生 → null
            responsePresent = response != null;
            usagePresent = response != null && response.getMetadata() != null
                    && response.getMetadata().getUsage() != null;   // 与内置 token Handler 同款判空口径
        } else if (context instanceof ChatClientObservationContext client) {
            phase = "CHAT_CLIENT";
            responsePresent = client.getResponse() != null;   // 流终止形态同步看客户端侧聚合
        } else {
            phase = "STREAM_LIFECYCLE";               // agent.stream.cancelled / agent.stream.error
        }
        // 中断关联号:§8.2 的 highCardinalityKeyValue("stream.req", reqId) 在这里被读出来——
        // 高基数只进事件流/trace,不进指标标签(07 关基数纪律)
        KeyValue req = context.getHighCardinalityKeyValue("stream.req");
        String streamReq = req != null ? req.getValue() : null;
        String name = context.getName() != null ? context.getName() : "unknown";
        return new EventRow(seq.incrementAndGet(), phase, name, streamReq, streaming,
                responsePresent, usagePresent, errorClass);
    }

    /** 落账:账本与 SSE 出口同时投递;tryEmitNext 的失败结果忽略(demo 单流串行,实际不会撞) */
    private void record(EventRow row) {
        rows.addLast(row);
        sink.tryEmitNext(row);
    }

    /** /events 出口:整本快照并清空——"流中途查账为空"的滞后取证走这里(场景三);
     *  出账按分组序排定(LLM→CHAT_CLIENT→STREAM_LIFECYCLE,组内按落账序),行序稳定才谈得上逐字对账 */
    public List<EventLine> drain() {
        List<EventRow> snapshot = new ArrayList<>(rows);
        rows.clear();
        return snapshot.stream()
                .sorted(java.util.Comparator.comparingInt(this::groupOrder).thenComparingLong(EventRow::seq))
                .map(r -> new EventLine(r.phase(), r.name(), r.streamReq(), r.streaming(),
                        r.responsePresent(), r.usagePresent(), r.errorClass()))
                .toList();
    }

    /** 分组序:LLM(模型侧先闭合语义上最贴近"span 何时闭合"的答案)→CHAT_CLIENT→生命周期补记 */
    private int groupOrder(EventRow row) {
        return switch (row.phase()) {
            case "LLM" -> 0;
            case "CHAT_CLIENT" -> 1;
            default -> 2;
        };
    }

    /** 审计区间取行:行号 >= marker 的快照(不清账)——场景六"三件套拼图"按请求起点切出自家现场 */
    public List<EventRow> rowsSince(long marker) {
        return rows.stream().filter(r -> r.seq() > marker).toList();
    }

    /** /observe/stream 出口:账本行的 SSE 并轨出口(§8.4 双流之一);sinceSeq 让截图能按场景切段 */
    public Sinks.Many<EventRow> sink() {
        return sink;
    }
}
```

流式控制器全文（六场景共用端点全在这一个文件：`doOnCancel`/`doOnError` 事件补记、`doFinally` 三值分桶、`cancelAfter` 确定性截断、部分结果仓与审计拼图）：

```java
// test/test168/controller/StreamObservationController.java —— 流式观测全端点:内容流 + 观测流 + 账本 + 审计。
// 本文件是 §8.2 ChatController v4 的 testNN 形态:doOnCancel/doOnError 埋中断生命周期观测(事件补记)、
// doFinally 挂终止三值分桶(指标口径)、cancelAfter 参数给"打断"一个确定性开关(take 截断=上游收到 cancel,
// 与真断连触发的是同一条取消传播链,区别只是触发源在服务端还是客户端)。
// reqId 用自增号(demo 关联号;生产换 06 关 traceId)——自增号让输出跨冷启动逐字可复现。
package test.test168.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import test.test168.obs.AgentEventCollector;
import test.test168.obs.AgentEventCollector.EventLine;
import test.test168.obs.AgentEventCollector.EventRow;
import test.test168.stub.FakeStreamChatModel;

@RestController
@RequestMapping("/test168")
public class StreamObservationController {

    @Autowired
    private ChatClient client;                   // 架在流式桩上的真客户端:advisor 链/观测壳全是真的

    @Autowired
    private FakeStreamChatModel stub;            // 剧本入口:每次请求前塞整份流式剧本

    @Autowired
    private AgentEventCollector collector;       // 事件账本:/events 与 /observe/stream 的双出口

    @Autowired
    private ObservationRegistry registry;        // 手动埋中断生命周期观测(§8.2 的 createNotStarted 链)

    @Autowired
    private MeterRegistry meters;                // 终止三值分桶计数器(§8.3 的 doFinally 分桶)

    /** 请求序号:reqId = req-<N>,自增号跨冷启动逐字可复现(nanoTime 版本输出会漂,审计没法对) */
    private final AtomicLong reqSeq = new AtomicLong();

    /** 请求起点登记:reqId → 起点(全局行号)——审计端点按区间切出"这一单的观测现场" */
    private final Map<String, Long> requestMarkers = new ConcurrentHashMap<>();

    /** 部分结果仓:reqId → 前端上报回来的已收文本(§8.3 第 3 点"前端上报回存"的服务端落地) */
    private final Map<String, String> partialResults = new ConcurrentHashMap<>();

    /** 内容流端点:prompt 必带;scene 选剧本;fail=true 走错误剧本;cancelAfter=N 服务端确定性截断 */
    @GetMapping(value = "/chat/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<String>> chatStream(
            String prompt,
            @RequestParam(defaultValue = "cs") String scene,
            @RequestParam(defaultValue = "false") boolean fail,
            @RequestParam(required = false) Long cancelAfter) {
        String reqId = "req-" + reqSeq.incrementAndGet();      // demo 关联号;生产用 06 关 traceId
        requestMarkers.put(reqId, collector.currentSeq());     // 登记审计区间起点(此后落账的行都算这一单)
        stub.pushScript(scriptFor(scene),
                fail ? new IllegalStateException("上游审核模型连接中断") : null);
        Flux<ServerSentEvent<String>> base = doStream(prompt)
                // 事件补记①:cancel 不是 error——单独的取消观测,关联号放高基数(§8.2 规格卡的用法)
                .doOnCancel(() -> Observation
                        .createNotStarted("agent.stream.cancelled", Observation.Context::new, registry)
                        .highCardinalityKeyValue("stream.req", reqId)
                        .observe(() -> { }))                   // 立即 start+stop 的事件型观测
                // 事件补记②:系统异常走这里,error(e) 实例方法把异常记进 Context(§8.2 规格卡)
                .doOnError(e -> Observation
                        .createNotStarted("agent.stream.error", Observation.Context::new, registry)
                        .lowCardinalityKeyValue("phase", "stream")
                        .error(e)
                        .observe(() -> { }));
        // 确定性截断:take(N) 在第 N 块后 onComplete 下游、向上下游 cancel——取消传播链与真断连同一条,
        // 只是触发源从"客户端关连接"换成了"服务端演练开关"(Flux.take(long),reactor-core 3.8.6 javap 实证)
        return cancelAfter != null ? base.take(cancelAfter) : base;
    }

    /** 内容流本体:§8.2 v4 + §8.3 分桶——doFinally 的 SignalType 三值进低基数标签 signal */
    private Flux<ServerSentEvent<String>> doStream(String prompt) {
        return client.prompt()
                .user(prompt)
                .stream()
                .content()
                .map(token -> ServerSentEvent.<String>builder(token).event("delta").build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder("[完成]").event("done").build()))
                .doFinally(signal -> meters.counter("agent.stream.termination",
                        "signal", signal.name()).increment());
    }

    /** 观测流端点:§8.4 双流并轨的观测侧——账本行的 SSE;sinceSeq 让截图按场景切段 */
    @GetMapping(value = "/observe/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<EventRow>> observeStream(@RequestParam(defaultValue = "0") long sinceSeq) {
        return collector.sink().asFlux()
                .filter(row -> row.seq() > sinceSeq)
                .map(row -> ServerSentEvent.<EventRow>builder(row)
                        .id(String.valueOf(row.seq()))
                        .event("agent-event")
                        .build());
    }

    /** 账本端点:整本快照并清空——"流中途查账为空"的滞后取证走这里(场景三) */
    @GetMapping("/events")
    public List<EventLine> events() {
        return collector.drain();
    }

    /** 部分结果上报:前端把已收到的 delta 拼文回存(§8.3 第 3 点;demo 里由 curl 代扮演前端) */
    @PostMapping("/partial/{reqId}")
    public Map<String, Object> reportPartial(@PathVariable String reqId,
            @RequestParam(required = false) String received) {
        partialResults.put(reqId, received == null ? "" : received);
        Map<String, Object> out = new LinkedHashMap<>();       // LinkedHashMap:响应键序固定,跨冷启动可对
        out.put("stored", true);
        out.put("reqId", reqId);
        out.put("chars", received == null ? 0 : received.length());
        return out;
    }

    /** 审计拼图:残缺 span(LLM 行 usage/响应双缺)+ 取消事件(带 reqId)+ 上报的部分结果——三件对上才 complete */
    @GetMapping("/audit/{reqId}")
    public Map<String, Object> audit(@PathVariable String reqId) {
        Long marker = requestMarkers.get(reqId);
        List<EventRow> sceneRows = marker == null ? List.of() : collector.rowsSince(marker);
        boolean llmResidual = sceneRows.stream()
                .anyMatch(r -> "LLM".equals(r.phase()) && Boolean.FALSE.equals(r.responsePresent()));
        boolean cancelledEvent = sceneRows.stream()
                .anyMatch(r -> "agent.stream.cancelled".equals(r.name()) && reqId.equals(r.streamReq()));
        String partial = partialResults.get(reqId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reqId", reqId);
        out.put("llmResidualSpan", llmResidual);               // 拼图件①:残缺的 ChatModel span 在账
        out.put("cancelledEventWithReqId", cancelledEvent);    // 拼图件②:取消事件带同一关联号
        out.put("partialResult", partial);                     // 拼图件③:前端上报的部分结果
        out.put("complete", llmResidual && cancelledEvent && partial != null);
        return out;
    }

    /** 剧本装配:按 scene 给整份块序列;末块带桩定 usage(完成流),其余块不带——usage 缺口的对照组 */
    private List<ChatResponse> scriptFor(String scene) {
        return switch (scene) {
            case "cs" -> List.of(
                    stub.chunk("您好，"),
                    stub.chunk("查询到您的订单 88 号"),
                    stub.chunk("已在派送途中，"),
                    stub.lastChunk("预计今天 18 点前送达。", 12, 8));
            case "audit" -> List.of(
                    stub.chunk("弹幕内容「限时秒杀」"),
                    stub.lastChunk("判定：正常带货，放行。", 9, 5));
            case "quote" -> List.of(
                    stub.chunk("铁矿主力合约涨 2.1%，"),
                    stub.chunk("港口库存连续三周下降，"),
                    stub.lastChunk("短线偏多思路，注意止损。", 15, 9));
            case "ivr" -> List.of(
                    stub.chunk("这边帮您核对，"),
                    stub.chunk("尾号 6222 的账单"),
                    stub.lastChunk("本期应还 320 元。", 10, 7));
            case "vod" -> List.of(
                    stub.chunk("这一集的反转在结尾，"),
                    stub.lastChunk("凶手是园丁。", 11, 9));
            case "audio" -> List.of(
                    stub.chunk("下一章讲到，"),
                    stub.chunk("主角长途跋涉，"),
                    stub.lastChunk("终于抵达山神庙。", 8, 6));
            default -> List.of(stub.lastChunk("（未知场景，兜底答复）", 4, 3));
        };
    }
}
```

#### 场景一：在线客服·流式客服会话的中断如实记录——cancel 不是 error，三出口取证


- **业务现场**：客服 SaaS 的会话页是流式的，用户问到一半直接关页面是日常。没有中断观测时，这场会话在日志里"失踪"——客诉来了回放不出现场。
- **卡点**：中断不是异常，`@ExceptionHandler` 之类的错误通道根本不触发；不加埋点它就静默消失。
- **落点**：§8.2 的 `doOnCancel` 事件补记 + `stream.req` 高基数关联号；取消后三出口当场取证——**账本**（残缺 LLM 行 + 取消事件）、**指标**（termination 的 CANCEL 桶）、**内容流**（已收 delta 帧如实停在断点前）。
- **设计要点**：真断连用 curl `--max-time 1` 制造——限时掐断触发的是与生产同一条取消传播链（连接关闭 → WebFlux cancel → 上游逐层传播）。断开时机受时序影响：收到几个 delta 帧以实测为准（本批三次冷启动均为 1 帧——首块在 600ms、限时 1s、次块在 1.2s，掐在两块之间）。

中断全链路的时序（谁先谁后、每一跳留下什么）：

```mermaid
sequenceDiagram
    participant U as 用户(客服页面)
    participant S as 服务端 chatStream
    participant M as 流式桩 stream()
    participant B as 观测总线(Handler 们)
    U->>S: GET /test168/chat/stream (SSE)
    S->>M: 订阅流式剧本
    M->>B: model 观测 start（名 gen_ai.client.operation，streaming=true）
    M-->>S: chunk「您好，」
    S-->>U: delta 帧
    U->>U: 关页面（curl --max-time 1 掐断）
    Note over S,M: 取消传播链：content 层 → advisor 链 → 桩流（下游先知道）
    S->>B: agent.stream.cancelled 事件观测（stream.req=req-1）
    S->>S: doFinally(CANCEL)→termination CANCEL 桶 +1
    M->>B: model 观测 stop（残缺：response/usage 双缺）
    S->>B: chatClient 观测 stop（同样残缺）
    Note over B: 账本三行：残缺 LLM 行 + 残缺 CHAT_CLIENT 行 + 取消事件
```

验证第一步——发起真断连（收到 1 帧 delta 后被限时掐断）：

```bash
curl -s -N --max-time 1 -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=我的订单到哪了" --data-urlencode "scene=cs"
```

预期输出原文（curl 退出码 28 = `--max-time` 限时到，传输被客户端掐断）：

```text
event:delta
data:您好，
```

（末行 `exit=28` 为演示脚本记录的退出码。）验证第二步——3 秒后查账本：

```bash
curl -s "http://localhost:$PORT/test168/events"
```

预期输出原文：

```json
[{"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":false,"usagePresent":false,"errorClass":null},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":false,"usagePresent":null,"errorClass":null},{"phase":"STREAM_LIFECYCLE","name":"agent.stream.cancelled","streamReq":"req-1","streaming":null,"responsePresent":null,"usagePresent":null,"errorClass":null}]
```

判读（三行账各答一问）：**流死了吗？** 死于 cancel——第三行 `STREAM_LIFECYCLE`/`agent.stream.cancelled`，关联号 `stream.req=req-1` 与请求对上；**span 闭合了吗？** 闭合了——LLM 行与 CHAT_CLIENT 行都在（§8.3 取消桶补记纪律：CANCEL 时 span 也 stop）；**留了什么？** 残缺——`responsePresent=false`、`usagePresent=false`（聚合没跑完），而 `streaming=true` 证明框架埋点自区分了流式（§8.1 的 `isStreaming()` 在账本里变成一个布尔列）。**没有一行 errorClass、没有 `agent.stream.error`**——cancel 不是 error，这一单不进错误告警。

#### 场景二：网络视听平台·直播弹幕审核流的错误终止分账——ON_ERROR 与 CANCEL 的分流机器证据


- **业务现场**：直播平台的弹幕审核 Agent 走流式（弹幕洪峰逐条判），上游审核模型连接中断时审核流跟着死，那一段弹幕无人把关。
- **卡点**：把"没跑完"一概记成同类，复盘分不清哪些是用户走了（cancel）、哪些是系统病了（error）——值班治理与容量规划要的是两本账。
- **落点**：§8.2 的 `doOnError` 事件观测（`error(e)` 实例方法把异常记进 Context）+ §8.3 的 ON_ERROR 分桶；与场景一的取消账并排，就是 cancel/error 分流的机器证据。
- **设计要点**：`fail=true` 参数让剧本桩在吐完两块后发 `IllegalStateException`——错误来自上游（模型侧），与真供应商断连同构；错误终止的 curl 退出码是 18（传输在收尾前被对端关闭），与场景一的 28（客户端主动掐）一眼可辨。

验证——发起错误终止的审核流：

```bash
curl -s -N --max-time 6 -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=审核这条弹幕" --data-urlencode "scene=audit" --data-urlencode "fail=true"
```

预期输出原文（两块 delta 后流被错误终止，curl 退出码 18）：

```text
event:delta
data:弹幕内容「限时秒杀」

event:delta
data:判定：正常带货，放行。
```

3 秒后查账本：

```bash
curl -s "http://localhost:$PORT/test168/events"
```

预期输出原文：

```json
[{"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":false,"usagePresent":false,"errorClass":"IllegalStateException"},{"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":false,"usagePresent":false,"errorClass":null},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":false,"usagePresent":null,"errorClass":"IllegalStateException"},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":false,"usagePresent":null,"errorClass":null},{"phase":"STREAM_LIFECYCLE","name":"agent.stream.error","streamReq":null,"streaming":null,"responsePresent":null,"usagePresent":null,"errorClass":"IllegalStateException"},{"phase":"STREAM_LIFECYCLE","name":"agent.stream.error","streamReq":null,"streaming":null,"responsePresent":null,"usagePresent":null,"errorClass":null}]
```

判读：**错误记账走的是 `[error, stop]` 双拍**——LLM 组第一行带 `errorClass=IllegalStateException`（`doOnError(observation::error)` 的落点），第二行是 stop（01 关场景五的 `[start, error, stop]` 三拍在流式下的样子；START 不落账，本账本只记终止面）。**三程都留了痕**：LLM 双拍 + CHAT_CLIENT 双拍 + 生命周期 `agent.stream.error` 双拍——第三程的双拍里，第一行带异常类名、第二行不带（异常在 error 通知后即被观测框架清出 Context，两行落账序固定）。**与取消账的差异一眼可辨**：场景一的账里是 `agent.stream.cancelled` 且零 errorClass，这一账里是 `agent.stream.error` 且 errorClass 齐全——cancel 与 error 从此在机器证据层就分家。

§8.4 双流并轨的观测侧出口（`/test168/observe/stream`）在同一时刻的帧捕获——上面六行账以 SSE 帧的形态并轨出门（`sinceSeq=3` 从第 4 行起截取本场景窗口；帧的 `id` 是全局落账序，取决于此前场景已落的 3 行）：

```bash
curl -s -N --max-time 2 "http://localhost:$PORT/test168/observe/stream?sinceSeq=3"
```

预期输出原文（2 秒后限时退出属预期；帧行序 `id`→`event`→`data`）：

```text
id:4
event:agent-event
data:{"seq":4,"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":false,"usagePresent":false,"errorClass":"IllegalStateException"}

id:5
event:agent-event
data:{"seq":5,"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":false,"usagePresent":false,"errorClass":null}

id:6
event:agent-event
data:{"seq":6,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":false,"usagePresent":null,"errorClass":"IllegalStateException"}

id:7
event:agent-event
data:{"seq":7,"phase":"STREAM_LIFECYCLE","name":"agent.stream.error","streamReq":null,"streaming":null,"responsePresent":null,"usagePresent":null,"errorClass":"IllegalStateException"}

id:8
event:agent-event
data:{"seq":8,"phase":"STREAM_LIFECYCLE","name":"agent.stream.error","streamReq":null,"streaming":null,"responsePresent":null,"usagePresent":null,"errorClass":null}

id:9
event:agent-event
data:{"seq":9,"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":false,"usagePresent":null,"errorClass":null}
```

#### 场景三：期货公司·盘中行情问答的观测滞后取证——span 在流终止时才闭合


- **业务现场**：交易时段的行情问答延迟敏感，值班盯着观测看板，经常有人问"请求都回完了怎么 LLM 行还没出现"——观测数据什么时候能查，要有机器答案。
- **卡点**：拿同步调用"请求回来即有 span"的直觉套流式，流中途查账查不到就误判"观测丢了"，白排查一场。
- **落点**：§8.1 时序图的机制本体——span 在流终止时才 stop，账本只在终止面落账；**流中途查账为空是预期，不是故障**。
- **设计要点**：后台起流 + 0.4 秒中途查账（首块在 600ms 才来，查询稳稳落在流中途）→ `[]`；流自然走完后复读，两行俱全且三旗全真——一前一后就是"滞后性"的机器证据。

验证第一步——后台起流，0.4 秒后中途查账（内容流顺手落到文件里，等会儿验第二步用）：

```bash
curl -s -N --max-time 6 -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=铁矿今天怎么看" --data-urlencode "scene=quote" > /tmp/quote-stream.txt &
sleep 0.4
curl -s "http://localhost:$PORT/test168/events"
```

预期输出原文（流还在吐块，账本为空——滞后性的直接证据）：

```json
[]
```

验证第二步——等后台流走完，看它的完整帧序，再复读账本：

```bash
wait
cat /tmp/quote-stream.txt
sleep 1
curl -s "http://localhost:$PORT/test168/events"
```

预期输出原文（内容流：三块 delta + done 帧）：

```text
event:delta
data:铁矿主力合约涨 2.1%，

event:delta
data:港口库存连续三周下降，

event:delta
data:短线偏多思路，注意止损。

event:done
data:[完成]
```

预期输出原文（账本：`[DONE]` 之后两行才落账，三旗全真）：

```json
[{"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":true,"usagePresent":true,"errorClass":null},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":true,"usagePresent":null,"errorClass":null}]
```

判读：**同一份机制的两个面**——中途 `[]` 与完成后双行，合起来才是 §8.1 时序图的完整实证：观测是"段落级"的，span 在 `ON_COMPLETE` 时才闭合，usage 此刻才随末块折叠进 Context（`usagePresent=true`——桩把 usage 定在末块，`MessageAggregator` 聚合时取到）。顺带验证终止分桶：这是本冷启动第一条完成流，`ON_COMPLETE` 桶从 0 涨到 1：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/agent.stream.termination?tag=signal:ON_COMPLETE"
```

预期输出原文：

```json
{"availableTags":[],"measurements":[{"statistic":"COUNT","value":1.0}],"name":"agent.stream.termination"}
```

#### 场景四：智能外呼·挂断即取消的确定性演练——终止分桶计数差值对账


- **业务现场**：智能外呼机器人流式合成话术，用户"喂？"完就挂断——挂断即取消，取消要留痕更要入桶：值班看的是"今天多少通挂断"，不是一条条事件。
- **卡点**：真断连的断开时机受时序影响，做不了回归用例——"打断"需要**确定性开关**才能进演练与告警契约。
- **落点**：§8.3 的 `doFinally` 三值分桶 + 服务端 `cancelAfter` 参数（`Flux.take(long)` 截断——取前 N 块后对下游 onComplete、对上游 cancel，**取消传播链与真断连同一条，只是触发源换到服务端**；reactor-core 3.8.6 javap 实证签名 `take(long n)`）。
- **设计要点**：同一剧本跑两遍——第一遍 `cancelAfter=2`（截断），第二遍放行到底（完成）；前后各拍一次分桶读数，差值就是演练结论。

验证——先拍快照，再跑"取消 + 完成"各一遍，复读分桶：

```bash
for t in ON_COMPLETE ON_ERROR CANCEL; do
  curl -s "http://localhost:$PORT/actuator/metrics/agent.stream.termination?tag=signal:$t"
done
curl -s -N -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=帮我核对账单" --data-urlencode "scene=ivr" --data-urlencode "cancelAfter=2"
sleep 1
curl -s -N -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=帮我核对账单" --data-urlencode "scene=ivr"
sleep 1
curl -s "http://localhost:$PORT/test168/events"
for t in ON_COMPLETE ON_ERROR CANCEL; do
  curl -s "http://localhost:$PORT/actuator/metrics/agent.stream.termination?tag=signal:$t"
done
```

预期输出原文——快照（前三行是三个桶的 JSON，此处按 tag 归纳为 COUNT 读数；此时 CANCEL=1 来自场景一，ON_ERROR=1 来自场景二，ON_COMPLETE=1 来自场景三）：

```text
ON_COMPLETE → COUNT 1.0
ON_ERROR    → COUNT 1.0
CANCEL      → COUNT 1.0
```

取消流的输出原文（两块 delta 后干净收尾——`take` 对下游是正常 onComplete，curl 退出码 0、无 done 帧）：

```text
event:delta
data:这边帮您核对，

event:delta
data:尾号 6222 的账单
```

完成流的输出原文（三块 delta + done 帧）：

```text
event:delta
data:这边帮您核对，

event:delta
data:尾号 6222 的账单

event:delta
data:本期应还 320 元。

event:done
data:[完成]
```

两单合并的账本原文（取消单与完成单各留三旗可辨的行）：

```json
[{"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":false,"usagePresent":false,"errorClass":null},{"phase":"LLM","name":"gen_ai.client.operation","streamReq":null,"streaming":true,"responsePresent":true,"usagePresent":true,"errorClass":null},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":false,"usagePresent":null,"errorClass":null},{"phase":"CHAT_CLIENT","name":"spring.ai.chat.client","streamReq":null,"streaming":null,"responsePresent":true,"usagePresent":null,"errorClass":null},{"phase":"STREAM_LIFECYCLE","name":"agent.stream.cancelled","streamReq":"req-4","streaming":null,"responsePresent":null,"usagePresent":null,"errorClass":null}]
```

复读分桶的预期输出原文（CANCEL 1→2、ON_COMPLETE 1→2、ON_ERROR 不动——各桶各归各的死法）：

```text
ON_COMPLETE → COUNT 2.0
ON_ERROR    → COUNT 1.0
CANCEL      → COUNT 2.0
```

判读：**账本列与桶列互为印证**——账本第 1 行（LLM，双缺）与第 5 行（cancelled，req-4）是取消单，第 2 行（LLM，双真）是完成单；分桶差值把"两单两死法"聚合成两条可告警的计数。**这就是"事件补记回答哪一次、指标口径回答比例与趋势"的分工实例**（§8.6 沉淀）：值班大盘只吃右边的桶，排查个案才回左边翻账本。

#### 场景五：长视频平台·流式 usage 缺口对账——指标只记完成流，缺口公式机器版


- **业务现场**：长视频平台的 AI 剧情问答流量大、按 token 与供应商对账；用户看到一半退出是常态——中断流**根本没有 usage**（§8.1：聚合没跑完，末块不会来），指标天然小于账单。
- **卡点**：缺口被当成"计量 bug"排查，或者更糟——有人在 Handler 里伪造 usage 补平（§8.1 纪律明令禁止：伪造的数会污染 SLO 与归因）。
- **落点**：内置 token 指标（`gen_ai.client.token.usage`）的判空纪律——取消流零入账；对账口径 = **指标 + 缺口估算（异常终止流数 × 完成流单流均价）= 账单**（§8.1 ③ 的公式在本 demo 逐字算得出来）。
- **设计要点**：同一剧本（末块带桩定 usage：prompt=11、completion=9，total=20）跑两遍完成 + 一遍取消——快照差值应恰好等于两条完成流的贡献，取消流零贡献当场坐实。

验证——拍快照，跑"两完成 + 一取消"，复读三档读数：

```bash
for t in input output total; do
  curl -s "http://localhost:$PORT/actuator/metrics/gen_ai.client.token.usage?tag=gen_ai.token.type:$t"
done
curl -s -N -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=这集结局是什么" --data-urlencode "scene=vod" > /dev/null
sleep 1
curl -s -N -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=这集结局是什么" --data-urlencode "scene=vod" > /dev/null
sleep 1
curl -s -N -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=这集结局是什么" --data-urlencode "scene=vod" --data-urlencode "cancelAfter=1" > /dev/null
sleep 1
for t in input output total; do
  curl -s "http://localhost:$PORT/actuator/metrics/gen_ai.client.token.usage?tag=gen_ai.token.type:$t"
done
```

预期输出原文——快照（归纳为 COUNT 读数；input 25/output 16/total 41 是此前完成流的累计——quote 的 15+9 与 ivr 的 10+7，取消流零贡献）：

```text
input  → COUNT 25.0
output → COUNT 16.0
total  → COUNT 41.0
```

复读的预期输出原文（差值 +22/+18/+40 = 两条完成流 ×（11+9），取消流零贡献）：

```text
input  → COUNT 47.0
output → COUNT 34.0
total  → COUNT 81.0
```

完整 meter 视图（五组 availableTags 与三档之和的真身——`gen_ai.system=fake` 是桩如实自报，`values` 排序是枚举序，跨冷启动稳定）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/gen_ai.client.token.usage"
```

预期输出原文：

```json
{"availableTags":[{"tag":"gen_ai.operation.name","values":["chat"]},{"tag":"gen_ai.response.model","values":["none"]},{"tag":"gen_ai.request.model","values":["none"]},{"tag":"gen_ai.token.type","values":["output","input","total"]},{"tag":"gen_ai.system","values":["fake"]}],"description":"Measures number of input and output tokens used","measurements":[{"statistic":"COUNT","value":162.0}],"name":"gen_ai.client.token.usage"}
```

判读（对账算式逐字成立）：指标只记完成流——`total` 差值 40 = 2 × 20；模拟供应商账单按**全部三条流**计费（demo 里取桩定常数 60 = 3 × 20）；**缺口 = 异常终止流数 × 完成流单流均价 = 1 × 20 = 20**；指标 40 + 缺口 20 = 60 = 账单，对平。缺口占比 = 缺口 ÷（指标 + 缺口）= 20 ÷ 60 ≈ **33%**——远超 §8.1 建议的 5% 排查线，说明这一档业务里"中断流不可入账"不是边角料而是主账目，报表必须带着缺口列签发。

#### 场景六：有声书平台·断点续看的审计拼图——残缺 span + 取消事件 + 部分结果三件套


- **业务现场**：通勤听书的 AI 问书助手走流式，地铁过隧道断连是日常；用户回来要"从断的地方接着讲"——断点续看的基础，是"断在哪、为什么断、已讲了什么"三问都有据可查（§8.3 第 3 点：前端把已收 delta 上报回存，观测侧记录中断原因，审计层拼回完整现场）。
- **卡点**：三份证据散在三处（观测后端、事件流、业务存储），不拼起来各自都残缺——残缺 span 没有"讲了什么"，部分结果没有"为什么断"。
- **落点**：本工程把 §8.3 第 3 点落成两个端点——`POST /test168/partial/{reqId}`（前端上报已收文本，demo 里由 curl 代扮演前端）+ `GET /test168/audit/{reqId}`（按请求起点切区间，三件对上才 `complete=true`）。
- **设计要点**：`cancelAfter=2` 截断两块后，客户端把**已收到的两块拼接**上报——上报文本就是断点坐标；审计端点的 `llmResidualSpan`（残缺 LLM 行在账）与 `cancelledEventWithReqId`（取消事件带同一关联号）直接从账本区间里判。

验证——截断、上报、拼图三连：

```bash
curl -s -N -G "http://localhost:$PORT/test168/chat/stream" \
  --data-urlencode "prompt=下一章讲什么" --data-urlencode "scene=audio" --data-urlencode "cancelAfter=2"
sleep 1
curl -s -X POST -G "http://localhost:$PORT/test168/partial/req-9" \
  --data-urlencode "received=下一章讲到，主角长途跋涉，"
curl -s "http://localhost:$PORT/test168/audit/req-9"
```

截断流的预期输出原文（两块 delta 后干净收尾，curl 退出码 0）：

```text
event:delta
data:下一章讲到，

event:delta
data:主角长途跋涉，
```

上报与审计的预期输出原文（`chars=13` 与上报文本长度一致；三件全对上，`complete=true`）：

```json
{"stored":true,"reqId":"req-9","chars":13}
```

```json
{"reqId":"req-9","llmResidualSpan":true,"cancelledEventWithReqId":true,"partialResult":"下一章讲到，主角长途跋涉，","complete":true}
```

拼图三件套的关联时序（谁提供哪一块、审计端点怎么判"齐"）：

```mermaid
sequenceDiagram
    participant C as 前端(听书 App)
    participant S as 服务端(流式+审计)
    participant B as 观测总线(账本)
    C->>S: GET /chat/stream（下一章讲什么，req-9）
    S-->>C: delta「下一章讲到，」
    S-->>C: delta「主角长途跋涉，」
    C->>C: 第 2 块后断开（cancelAfter=2 演练）
    S->>B: 残缺 LLM span 行（response/usage 双缺）
    S->>B: cancelled 事件行（stream.req=req-9）
    C->>S: POST /partial/req-9（已收两块拼接上报）
    S->>S: 部分结果仓：req-9 → 文本
    C->>S: GET /audit/req-9
    S->>B: rowsSince(请求起点) 切区间
    B-->>S: 三件在区间内逐一判定
    S-->>C: llmResidualSpan=true + cancelledEventWithReqId=true + partialResult 在 → complete=true
```

判读：**三件各补各的缺**——残缺 span 说"这单是流式且没跑完"（双缺旗标），取消事件说"死因是 cancel 且带关联号"（`stream.req=req-9`），部分结果说"用户听到了哪一句"（`chars=13`）。`complete=true` 的判据是三者同时成立，缺任何一件审计端点都如实给 false——断点续看由此有了可续播的坐标（从第 13 字符之后接着讲），审计侧也有了可回放的完整现场。

❓ **一问自查**：六个场景各自把流式观测的哪条纪律钉成了机器证据？（判据：场景一 → 真断连三出口取证，残缺 span 双缺旗标 + `agent.stream.cancelled` 带 `stream.req`，零 errorClass 证 cancel 不是 error；场景二 → `[error, stop]` 双拍三程留痕，`errorClass=IllegalStateException` 与取消账一眼分流；场景三 → 流中途查账 `[]`、完成后双行三旗全真——"span 流终止才闭合"的两个面；场景四 → `cancelAfter` 确定性截断 + 分桶差值 CANCEL 1→2 / ON_COMPLETE 1→2 / ON_ERROR 不动，事件补记与指标口径的分工；场景五 → 快照差值 +22/+18/+40 恰等于两条完成流、取消流零贡献，缺口公式 指标 40 + 缺口 20 = 账单 60 对平；场景六 → 三件套逐一判齐 `complete=true`，断点坐标 13 字符。一句话收束：**流的生死有三本账——事件答"哪一次"、分桶答"什么比例"、部分结果答"讲到哪"，三本账拼起来才是流式观测的完整答卷。**）

## 8.8 适用场景与不适用场景

**✅ 适用场景**：

- 流式 Agent 的观测补齐——`isStreaming()` 区分模式后，span 在流终止（完成/取消/错误）时才闭合，usage/completion 此刻才完整；
- 中断的如实记录——`doOnCancel`/`doOnError` 埋"中断 span"，区分用户主动取消（cancel）与系统异常（error），cancel 不产生 ERROR 事件；
- 断点续看的基础——前端把已收到的 delta 上报存"部分结果"，审计层用 traceId 拼回完整现场；
- 双流并轨的前端体验——内容流（打字机）+ 观测流（时间线）两条 EventSource 并联，用户第一次"看见 Agent 思考"；
- 验证架构红利——埋点从 `call()` 换 `stream()`，Handler/Convention/Filter 消费侧零改动。

**❌ 不适用场景**：

- 为每个 token 发观测事件——观测是段落级、token 是字符级，会造出第二倍流量；
- 指望流式中途产出完整 completion/usage——span 未闭合前二者都不完整，中断则缺失；
- 把 cancel 当 error 处理——业务含义不同（用户主动 vs 系统异常），事件流里混记会污染错误告警；
- 同步 `call()` 场景套用流式结论——stop 时机、中断频率、聚合行为完全不同；
- 在 `doOnNext` 里手动开 scope 传上下文——WebFlux 铁律禁止，跨线程上下文走 Reactor Context。

## 8.9 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| isStreaming() | 框架埋点自区分流式：ChatModelObservationContext 真实方法（javap 实证） |
| 流终止才闭合 | stream 模式下 span stop 在完成/取消/错误时；usage 挂流末 chunk，中断则缺失 |
| doOnCancel / doOnError | 中断观测的正确挂点：标记"流的死亡方式"，cancel 与 error 分开记 |
| stream.req 高基数 | 中断观测的流水号只进 trace/事件流，不进指标 |
| 部分结果 | 中断前已见 token 由前端上报回存，审计层 traceId 拼回完整现场（断点续看基础） |
| 双 EventSource 并联 | /chat/stream 推 delta/done，/observe/stream 推 agent-event，时间线与打字机并轨 |
| 消费侧零改动 | 换 stream() 后 Handler/Convention/Filter 原样工作——"生产者不认识消费者"的直接验证 |
| 末块 usage 接法 | 2.0.0 默认 include_usage(true)（源码 L841）；显式 streamOptions 整体接管、漏 includeUsage 即关（L826 null→false） |
| usage 对账口径 | 指标 + 缺口估算（异常终止流数 × 完成流单流均价）对账单；伪造 usage 填平 = 禁止 |
| 终止三值分桶 | doFinally(SignalType) 计 agent.stream.termination，signal 取 ON_COMPLETE/ON_ERROR/CANCEL——"流怎么死的"进可聚合指标 |
| 孤儿 span 防法 | ToolOrphanWatchHandler 无父告警 + Context 透传核对清单；修复 = 入口取出 KEY、出口 contextWrite 写回 |

### 合上书自测（先答再回正文核对）

1. stream 模式下 ChatModel span 的 stop 时机是什么？usage 与 completion 为什么在中断时缺失？
2. `Observation.createNotStarted` 创建后为什么不会自动产生 span？`observe(() -> { })` 在这里扮演什么角色？
3. `highCardinalityKeyValue("stream.req", reqId)` 为什么不能放进指标标签？放了的后果对应 07 关哪条纪律？
4. cancel 与 error 在业务语义、事件流表现上各有什么不同？混记为什么会污染错误告警？
5. `error(e)` 为什么必须是实例方法链上调用——异常是从哪条路径到达 Handler 的 `onError` 的？
6. 流式请求的 usage 在 2.0.0 默认开还是关？显式配 `streamOptions` 时漏写 `includeUsage(true)` 会发生什么——依据源码哪一行？
7. `agent.stream.termination` 的 `signal` 标签为什么只允许三个取值？`doFinally` 分桶与 `doOnCancel`/`doOnError` 事件补记各回答什么问题？
8. 只压流式流量时 `agent.tool.orphan` 计数仍增长说明什么？核对清单四条里，哪条只是"换线程"（换线程为什么丢不了 Context）？

**下一篇**：[教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测]——把 Advisor 链与向量检索纳入观测面。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §8.7 企业级应用场景（15 行行业速查总表〔在线客服·流式客服会话/智能外呼·呼叫中心/适老服务·语音问答终端/网络视听平台·直播弹幕审核/长视频平台·AI 剧情问答/有声书平台·AI 问书助手/体育直播·赛况问答/MCN 直播运营·提词助手/期货公司·盘中行情问答/基金投顾·净值问答/地图导航·途中语音问答/远洋航运·卫星窄带问答/视频会议·实时纪要助手/全行业·流式观测改造评审/全行业·双流并轨成本评审——行业+落点组合与 00-07 关场景节零重复，视角 = 流式观测（span 闭合时机/中断如实记录/双流并轨）的行业落账〕+ 6 场景 × test168 单 Boot 工程一次冷启按序 curl 全跑完：①在线客服真断连三出口取证——curl `--max-time 1` 掐断后账本三行（残缺 LLM 行 streaming=true/responsePresent=false/usagePresent=false + 残缺 CHAT_CLIENT 行 + `agent.stream.cancelled` 带 stream.req=req-1），零 errorClass 证 cancel 不是 error + 1 张中断时序图；②网络视听错误终止分账——`fail=true` 剧本桩吐两块后 IllegalStateException，[error, stop] 双拍三程留痕（LLM/CHAT_CLIENT/生命周期各两行，errorClass 只在 error 行——异常在 error 通知后即被观测框架清出 Context 的实测注记），curl 退出码 18 vs 场景一 28 的客户端侧辨析 + §8.4 双流并轨 SSE 帧样本（id→event→data 行序、replay 全量重放、sinceSeq 切窗）；③期货滞后取证——后台起流 0.4s 中途查账 `[]` → 完成后双行三旗全真（usagePresent=true = 末块 usage 聚合回填），"span 流终止才闭合"的两个面 + ON_COMPLETE 桶首涨 1.0；④智能外呼确定性取消——`cancelAfter=2` 走 `Flux.take(long)`（javap 实证）服务端截断、与真断连同一条取消传播链，分桶差值 CANCEL 1→2 / ON_COMPLETE 1→2 / ON_ERROR 不动，取消单与完成单账本五行三旗互证；⑤长视频 usage 缺口对账——快照差值 input+22/output+18/total+40 恰等于两条完成流×(11+9)、取消流零贡献（内置 ChatModelMeterObservationHandler 判空纪律 sources 实证），缺口公式 指标 40 + 缺口 20 = 账单 60 对平、缺口占比 33%；⑥有声书审计拼图——POST partial 上报 13 字符 + GET audit 三件判定 complete=true（llmResidualSpan/cancelledEventWithReqId/partialResult），rowsSince(请求起点) 切区间 + 1 张拼图时序图）；零真实 LLM——流式剧本桩 `FakeStreamChatModel` 覆写 `stream(Prompt)`〔javap 实证它是 default 方法且默认抛 UnsupportedOperationException("streaming is not supported")——不覆写流式直接炸，与 07 关同步桩的本质差别〕+ `getOptions()` 返回 DefaultToolCallingChatOptions，观测包裹与 `OpenAiChatModel.internalStream` sources 逐行同构（`.streaming(true)` + doOnError/doFinally/contextWrite 三件套 + MessageAggregator 聚合回填；父观测从 Reactor Context 取——`ObservationThreadLocalAccessor` 全限定名 io.micrometer.observation.contextpropagation，javap 实证不在 io.micrometer.observation 直下）；实跑取证：三次冷启动（60609/60668/60726）34 份输出逐字节一致（含 SSE 帧样本）；**实证新知三条**：⑴ 首跑实抓中文查询参数直排请求行 = 协议违规、reactor-netty 400（ASCII 参数通、中文参数全 400）——中文参数一律 `curl -G --data-urlencode` 代劳编码；⑵ 桩漏 `observation.start()` 则 Handler 只收得到 stop、观测名恒空（gen_ai.client.operation 由 Convention 在 start 时写进 Context——SimpleObservation sources 实证"名在 start 时才落"）；⑶ 服务端确定性取消（take 截断）当剧本块数 ≤ 截断数时会与自然完成撞车（聚合已完成 → 取消单 responsePresent 反而为 true、token 指标被误计）——剧本块数必须长于 cancelAfter；`/events` 出账分组定序（LLM→CHAT_CLIENT→STREAM_LIFECYCLE）且不带行号——LLM 与 CHAT_CLIENT 的 stop 跨线程落账、先后受调度影响（首跑实抓同进程三连跑行序相反），分组定序后才可逐字对账；7 个源码块（pom/yaml/5 java）+ 16 个输出块（含 SSE 帧样本）+ 4 个归纳读数块与 /tmp/test168 盘上文件、实跑捕获程序化逐字节 diff 全 MATCH；原 §8.7-8.8 顺移 §8.8-8.9（篇内全部 §8.x 自引在插入点前零受累；全库对本篇引用三形态残留扫描：§8.1/§8.3×2/§8.4 缩写形均在插入点前零受累，§8.7/§8.8 全库零引用）；篇尾补建变更史（本篇原无）
