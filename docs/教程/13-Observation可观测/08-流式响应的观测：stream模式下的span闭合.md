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

## 8.6 本关沉淀

- 流式下 span 在**流终止时**才闭合，usage/completion 此刻才完整；中断则如实记录；
- 内容流与观测流分离推送，绝不为每 token 发观测；
- `doOnCancel`/`doOnError` 是中断观测的正确挂点；cancel ≠ error，业务含义不同；
- 埋点从 call 换 stream，Handler/Convention/Filter 零改动——架构红利的直接验证。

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

### 合上书自测（先答再回正文核对）

1. stream 模式下 ChatModel span 的 stop 时机是什么？usage 与 completion 为什么在中断时缺失？
2. `Observation.createNotStarted` 创建后为什么不会自动产生 span？`observe(() -> { })` 在这里扮演什么角色？
3. `highCardinalityKeyValue("stream.req", reqId)` 为什么不能放进指标标签？放了的后果对应 07 关哪条纪律？
4. cancel 与 error 在业务语义、事件流表现上各有什么不同？混记为什么会污染错误告警？
5. `error(e)` 为什么必须是实例方法链上调用——异常是从哪条路径到达 Handler 的 `onError` 的？

**下一篇**：[教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测]——把 Advisor 链与向量检索纳入观测面。
