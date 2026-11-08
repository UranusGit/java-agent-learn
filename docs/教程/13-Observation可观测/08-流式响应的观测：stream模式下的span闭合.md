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

## 8.7 适用场景与不适用场景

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

## 8.8 本章总结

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
