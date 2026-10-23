# 前端展示：用 SSE 把观测事件推给页面

> **定位**：你要的第三层——**展示到前端**。这一关把 03 关的事件收集升级为**实时推送**：`AgentEventCollector` 写入时同步发到 Sinks（进程内广播），新增 SSE 端点 `/demo01/observe/stream`，前端（React）订阅后渲染成"Agent 执行时间线"。工业价值：运维大屏上，工程师实时看到巡检 Agent 正在查哪台设备、等哪个 LLM 响应。
>
> **前置阅读**：[教程 00-Agent基础与核心/03-工具调用]、[教程 05-SpringAI核心机制/08-SSE流式通信]、[教程 10-React前端与AgenticUI/02-React与SSE流式UI]。


## 5.1 架构：从"拉"到"推"的最小改动

03 关是**拉模式**（前端轮询 `/events`）。推模式只需在收集器里加一个 `Sinks.Many`：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 服务端
        R["ObservationRegistry"] --> C["AgentEventCollector<br/>onStop 抽取"]
        C --> S["Sinks.many().replay().limit(64)<br/>进程内广播（近期回放）"]
        C --> B["内存buffer<br/>(保留，兜底/审计)"]
        S --> E["GET /demo01/observe/stream<br/>SSE 端点"]
    end
    E -->|text/event-stream| F["React 页面<br/>EventSource + 时间线UI"]
```

设计决策：

- **`replay().limit(N)` 而非 `multicast()`**：新订阅者先收到最近 N 条（进页面即可见"刚发生过什么"），之后实时推。工控大屏断线重连（EventSource 自动重连）后不丢上下文——呼应 [教程 11-企业级架构主干/05-多页面流式响应与会话管理] 的断线重连主题。
- **buffer 保留不删**：SSE 是"看"，buffer 是"查/审计"——两种消费形态并存，别为了推把存砍了。

一条完整的订阅-推送-重连时序（回放分支 + 实时循环 + 断线重连分支，对应 5.5 测试的步骤 1/3/4）：

```mermaid
sequenceDiagram
    participant B as 浏览器(EventSource)
    participant S as SSE端点
    participant K as Sinks(replay 64)
    participant C as AgentEventCollector
    B->>S: GET /demo01/observe/stream
    S->>K: 订阅 sink.asFlux()
    alt 进程内已有历史事件
        K-->>B: 先回放最近 64 条以内（replay 语义）
    else 刚启动无历史
        K-->>B: 无回放，直接等实时
    end
    loop 巡检请求进行中
        C->>K: accept() 内 tryEmitNext(AgentEvent)
        K-->>B: event: agent-event（实时推）
    end
    opt 断线（关页面/网络闪断）
        B->>S: EventSource 自动重连
        S->>K: 重新订阅
        K-->>B: 再回放近期事件（上下文不丢）
    end
```

## 5.2 服务端代码：`AgentEventCollector` v2 完整文件

本关只改一个类——在 03 关 `accept()` 入口处接入 Sinks 广播（`AgentEvent`、其余 Handler 均不动）。**注意一个搬包动作**：从本关起观测类从 `demo.demo01.config` 迁入 `demo.demo01.obs` 包（config 包只留配置类，观测组件独立成包——03 关的 `AgentEventCollector.java` 文件要移动到新路径 `src/main/java/demo/demo01/obs/` 并改包声明），代码逻辑不变：

```java
// src/main/java/demo/demo01/obs/AgentEventCollector.java（本关完整版 v2）
package demo.demo01.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AgentEventCollector implements ObservationHandler<Observation.Context> {

    private final ConcurrentHashMap<String, List<AgentEvent>> buffer = new ConcurrentHashMap<>();

    /** SSE 广播通道：新订阅者先回放最近 64 条，再实时推（断线重连不丢上下文） */
    private final Sinks.Many<AgentEvent> sink = Sinks.many().replay().limit(64);

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof ChatClientObservationContext) {
            accept(new AgentEvent("CHAT_CLIENT", "chat-client", "请求参数已送入", Instant.now()));
        } else if (context instanceof ChatModelObservationContext cm) {
            String prompt = cm.getRequest().getContents();
            accept(new AgentEvent("LLM", "chat-model", "prompt摘要: " + prompt.substring(0, Math.min(80, prompt.length())), Instant.now()));
        } else if (context instanceof ToolCallingObservationContext tc) {
            accept(new AgentEvent("TOOL", tc.getToolDefinition().name(),
                    "参数=" + tc.getToolCallArguments() + " 结果=" + brief(tc.getToolCallResult()), Instant.now()));
        }
    }

    @Override
    public void onError(Observation.Context context) {
        accept(new AgentEvent("ERROR", "error", String.valueOf(context.getError()), Instant.now()));
    }

    /** 事件唯一入口：入 buffer（留查/审计）+ 发 SSE（实时看）——03 关埋的口，本关长出血肉 */
    public void accept(AgentEvent event) {
        buffer.computeIfAbsent(currentGroup(), k -> new CopyOnWriteArrayList<>()).add(event);
        sink.tryEmitNext(event);   // 单请求内回调串行，无并发抢占；多请求并发的坑见下方注记
    }

    private String brief(String result) {
        if (result == null) return "null";
        return result.length() > 100 ? result.substring(0, 100) + "..." : result;
    }

    private String currentGroup() { return "default"; }

    public List<AgentEvent> drain(String group) { return buffer.getOrDefault(group, List.of()); }

    public List<AgentEvent> drain() { return drain("default"); }

    public Flux<AgentEvent> stream() { return sink.asFlux(); }
}
```

> 注意：`tryEmitNext` 在**多线程并发写**时会返回失败（`FAIL_NON_SERIALIZED`）。demo 单实例低并发下回调近似串行；若多请求并发明显，改用 `Sinks.many().multicast().onBackpressureBuffer()` 并对 emit 结果做 `EmitResult` 判断重试，或用 `sink.asFlux().publishOn(scheduler)` 收敛写入侧——这是 Reactor 的经典坑，工业落地时按实际并发模型选型。

规格卡：`Sinks.Many` 方法面（javap 实证，reactor-core 3.8.6）——这张表回答"广播通道的三个方法各管什么、并发抢占时能拿到什么"：

| 方法 | 签名 | 返回值 | 说明 |
|---|---|---|---|
| tryEmitNext | `tryEmitNext(T)` | `Sinks.EmitResult` | 非阻塞投递一条数据；不抛异常，成败看返回值——并发写时返回 `FAIL_NON_SERIALIZED` |
| emitNext | `emitNext(T, EmitFailureHandler)` | void | 投递并让失败策略交给 `EmitFailureHandler` 回调决定（重试/终止/兜底） |
| asFlux | `asFlux()` | `Flux<T>` | 取出订阅视图——SSE 端点返回的就是它 |

`EmitResult` 常量（javap 实证）：`OK`、`FAIL_NON_SERIALIZED`（并发抢占）、`FAIL_OVERFLOW`（背压溢出）、`FAIL_ZERO_SUBSCRIBER`、`FAIL_CANCELLED`、`FAIL_TERMINATED`。`Sinks.many().replay().limit(64)` 的语义：新订阅者先回放最近 ≤64 条再接实时，上限滚动淘汰——"断线重连不丢上下文"就是靠它实现的。

## 5.3 SSE 端点：`ChatController` v3 完整文件

```java
// src/main/java/demo/demo01/controller/ChatController.java（本关完整版 v3）
package demo.demo01.controller;

import demo.demo01.obs.AgentEvent;
import demo.demo01.obs.AgentEventCollector;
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
}
```

规格卡：`ServerSentEvent`（javap 实证，spring-web 7.0.8）——这张表回答"Builder 能配哪几个 SSE 帧字段、各自进报文的哪一行"：

| Builder 方法 | 签名 | 对应 SSE 帧字段 | 说明 |
|---|---|---|---|
| data | `data(T)` | `data:` 行 | 事件载荷，本关放 AgentEvent 序列化结果 |
| event | `event(String)` | `event:` 行 | 事件类型名——前端 `addEventListener` 按它分流（`agent-event`/`delta`/`done`） |
| id | `id(String)` | `id:` 行 | 帧序号，配合请求头 `Last-Event-ID` 可做精确续传 |
| retry | `retry(Duration)` | `retry:` 行 | 告知浏览器断线后的重连等待间隔 |
| comment | `comment(String)` | `:` 开头注释行 | 常作心跳保活，防中间代理掐空闲连接 |

静态工厂两个重载：`builder()`（空帧）与 `builder(T data)`（带载荷，本关用法）；构建产物只读，帧字段经 `id()/event()/retry()/comment()/data()` 访问器读出。版本差异：Spring Framework 6.x 此类在 spring-webflux jar，7.0 起挪入 spring-web jar——包名 `org.springframework.http.codec` 不变，import 与代码零改动。

## 5.4 前端（React 19，讲解用，源码你手写）

```jsx
// ObserveTimeline.jsx —— 核心 20 行
import { useEffect, useState } from "react";

export default function ObserveTimeline() {
  const [events, setEvents] = useState([]);
  useEffect(() => {
    const es = new EventSource("/demo01/observe/stream");
    es.addEventListener("agent-event", (msg) => {
      setEvents((prev) => [...prev, JSON.parse(msg.data)].slice(-100));
    });
    return () => es.close();          // 组件卸载断连
  }, []);
  return (
    <ul>
      {events.map((e, i) => (
        <li key={i}>[{e.phase}] {e.name} — {e.detail}</li>
      ))}
    </ul>
  );
}
```

> 「React 工程化与 SSE UI 细节 → [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §工程化]、[教程 10-React前端与AgenticUI/02-React与SSE流式UI]」

## 5.5 测试：Postman 原生支持 SSE

| 步骤 | 操作 | 现象 |
|---|---|---|
| 1 建订阅 | Postman 新建请求 `GET http://localhost:8081/demo01/observe/stream`，点 **Send**（Postman 会识别 event-stream 并保持连接） | Body 面板进入等待，可能先收到最近的历史事件回放（`replay().limit(64)`） |
| 2 触发业务 | **另开一个请求标签页**：`GET http://localhost:8081/demo01/chat?prompt=现在几点？当前是什么班次？给交接记录写一句总结` | 返回正常结论 |
| 3 看推送 | 回到步骤 1 的标签页 | 逐条实时出现 `event: agent-event`，`data` 为 AgentEvent JSON，顺序 `CHAT_CLIENT → LLM → TOOL(getCurrentTime) → TOOL(getCurrentShift) → LLM` |
| 4 断线重连 | 手动断开再重发步骤 1 请求 | 先回放最近若干条再继续实时——验证 replay 语义 |
| 5 脱敏回归 | 检查 TOOL 事件的 detail | `temp` 字段为 `***`（04 关 Filter 在 SSE 链路同样生效——**一次加工处处安全**的实证） |

curl 等价：`curl -N "http://localhost:8081/demo01/observe/stream"`（`-N` 关闭缓冲）。

## 5.6 工业落地提醒（何时该超越本关方案）

| 场景 | 本关方案的问题 | 工业演进 |
|---|---|---|
| 多实例部署 | Sinks 是进程内的，连到 B 实例看不到 A 的事件 | Handler 里发 Redis Pub/Sub，SSE 端点订阅聚合 |
| 大屏 + 审计双受众 | 单一事件流无权限分级 | 观测事件按受众分 topic（脱敏版/完整版）|
| 长时间巡检任务 | replay(64) 不够回放 | 加会话维度分组 + 按时间段查询（buffer 升级为存储） |

事件量级与节流判据：高频 Agent（多工具轮次 + 流式）**单请求可产生数百个观测事件**，逐条推送对人是刷屏、对前端是 DOM 渲染压力。推送侧建议 `bufferTimeout` 合帧——200～500ms 窗口攒一批合并推送（人眼对 200ms 内的合并无感，渲染压力降一个量级）。**丢弃率是节流的红灯**：「缓冲满丢弃率」>0 即消费端跟不上生产端——先调大缓冲或拉长合帧窗口，仍满就降事件粒度（采样、只推关键阶段），不要让队列无限堆积。

架构不变的点：**Handler → 广播通道 → SSE** 这三层解耦。换 Redis 不改 Handler，加大屏不改 SSE 协议——这就是"代码简约、架构可落地"的含义。

## 5.7 本关沉淀

- 推送三件套：收集器内嵌 Sinks → SSE 端点（`text/event-stream`）→ 前端 EventSource；
- `replay().limit(N)` 兼顾实时与断线重连；`tryEmitNext` 的串行化前提要清楚；
- 观测数据出前端前的合规链路：Filter 脱敏 → Handler 抽取 → SSE 推送，层层收口。

**下一关**：把所有观测用 traceId 串成一条跨阶段链路。→ [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]

## 5.8 适用场景与不适用场景

**✅ 适用场景**：

- 运维大屏实时展示 Agent 执行过程——EventSource 订阅 `/demo01/observe/stream`，时间线随事件逐条点亮；
- 断线重连不能丢上下文——`replay().limit(64)` 让新订阅者（含 EventSource 自动重连）先回放近期事件再接实时；
- "实时看"与"事后查"双受众并存——SSE 推送 + buffer 兜底审计，两种消费形态互不替代；
- 观测事件要合规出前端——Filter 脱敏 → Handler 抽取 → SSE 推送层层收口（04 关加工在 SSE 链路同样生效）；
- 单实例低并发的进程内广播——Handler 回调近似串行，`tryEmitNext` 足够。

**❌ 不适用场景**：

- 多实例部署——Sinks 是进程内的，连到 B 实例看不到 A 实例的事件，需 Redis Pub/Sub 聚合（5.6）；
- 高并发写入——`tryEmitNext` 并发时返回 `FAIL_NON_SERIALIZED`，需 multicast + EmitResult 重试或 publishOn 收敛写入侧；
- 长时间巡检任务的完整回放——`replay(64)` 不够，需会话维度分组 + 按时间段查询（buffer 升级为存储）；
- 受众需要权限分级——单一事件流无脱敏版/完整版之分，需按受众分 topic；
- 为每个 token 发观测事件——内容流与观测流必须分离推送（08 关）。

## 5.9 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| 推送三件套 | 收集器内嵌 Sinks → SSE 端点（text/event-stream）→ 前端 EventSource |
| replay().limit(64) | 新订阅者先回放最近 N 条再实时推——断线重连不丢上下文 |
| tryEmitNext 串行前提 | 并发写返回 FAIL_NON_SERIALIZED；单实例低并发近似串行，高并发换 multicast + 重试 |
| accept() 双写 | 同一入口：入 buffer（留查/审计）+ 发 sink（实时看） |
| 两条流分离 | /observe/stream 推观测事件，/chat/stream 推内容 token，绝不为每 token 发观测 |
| 合规链路 | Filter 脱敏 → Handler 抽取 → SSE 推送，出前端前层层收口 |
| 三层解耦不变式 | Handler → 广播通道 → SSE；换 Redis 不改 Handler，加大屏不改 SSE 协议 |

### 合上书自测（先答再回正文核对）

1. `replay().limit(64)` 与 `multicast()` 的差异是什么？大屏断线重连场景为什么选前者？
2. 两个线程同时调 `tryEmitNext`，失败的那个拿到什么返回值？注记里给的两条工业出路分别是什么？
3. `ServerSentEvent.builder(e)` 与 `ServerSentEvent.builder()` 各在什么场景用？Builder 共能配几个帧字段？
4. 前端 `addEventListener("agent-event", ...)` 是靠 SSE 帧里哪个字段对上的？`produces = "text/event-stream"` 删掉会怎样？
5. "实时看"与"事后查"双受众为什么要求 sink 与 buffer 并存？只留 sink，审计时损失了什么？

## 5.10 架构师深水区 I：推送策略三档——全量、增量、快照+delta 与续传的保留窗口

> 从本节起是给架构师的深水区增补（§5.10~5.13）——通关主线到 §5.9 即毕业。实证口径同 02 关 §2.10：javap = 本地 jar 签名核对；"/tmp 实测" = 本机 JDK 21 + reactor-core 3.8.6 最小程序复现。

5.1 的 `replay().limit(64)` 只是三档推送策略里的一档。"断线重连后，时间线怎么续"的完整答案分两层：**协议层给续传坐标，数据层给保留窗口**——两层都对上才续得成。先摆三档策略：

| 策略 | 做法 | 断线重连后的时间线 | 代价 |
|---|---|---|---|
| 全量推送 | 每次连接（含重连）从头推整条时间线 | 永远完整 | 事件越积越多，重连成本随历史线性涨 |
| 增量推送 | 只推订阅之后的新事件 | 一段空白（旧事前端没看到） | 最省，但"重连即失忆" |
| 快照+delta | 重连先发一份当前状态快照（snapshot：各阶段最新状态的聚合定格），再补 delta | 状态对、细粒度历史缺 | 服务端要维护快照聚合逻辑 |

**协议层的坐标：`Last-Event-ID`。** SSE 协议里每帧可带 `id:` 行，浏览器 EventSource **自动重连时会把最后收到的 id 放进 `Last-Event-ID` 请求头**发回服务端（协议机制与前端语义正本在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.2/§3.3]）。服务端读取就是普通注解（spring-web 7.0.8 javap 实证 `@RequestHeader` 四属性 `value/name/required/defaultValue`——`required = false` 是关键，首次连接没有这个头）。**但注意：5.3 的端点代码一帧 id 都没配**——浏览器没收到过 id，重连时自然一个字都不带。精确续传的第一步是给每帧配 `id`（单调递增号即可，`AtomicLong` 足够）。

**数据层的窗口：服务端"还能给什么"，由 Sink 的保留形态决定。** 5.2 规格卡之外，`replay()` 族还有时长形态（reactor-core 3.8.6 javap 实证 `limit(int)` / `limit(Duration)` / `limit(int, Duration)` 三种上限），行为差异 /tmp 实测：

```text
A  limit(3)：发 5 条、等 300ms 再订阅      → 回放 e3 e4 e5（只看条数，不管多旧）
B  limit(200ms)：发 2 条、等 400ms 再订阅   → 回放为空（旧于窗口 = 拿不到）
C  同一 sink 再发 1 条、50ms 后第二人订阅   → 回放 fresh1（窗口内 = 给）
```

这就是**保留窗口**（retention window：服务端愿意为新订阅者保留多久/多少历史）的两种语义：**条数窗口**保"最近 N 条"（旧也保留，被新事件滚出去才丢）；**时长窗口**保"最近 T 时间内"（再新的事件过了一样丢）。重连后时间线缺一段的根源就在时长窗口——事件还没被谁消费，仅仅因为"老了"就没了。类比：条数窗口像电梯口的**循环新闻屏**（永远最近 N 条，不管多旧）；时长窗口像**牛奶保质期**（过窗即弃，哪怕没人喝过）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    RC["EventSource 自动重连<br/>带 Last-Event-ID（配过 id 才有）"] --> Q1{"服务端有按 id<br/>查事件的存储吗？"}
    Q1 -->|"有（环形缓冲/外排）"| A["按 id 补齐缺口<br/>→ 精确续传"]
    Q1 -->|"无，只有 Sink 回放"| Q2{"断线期间事件<br/>还在保留窗口里吗？"}
    Q2 -->|"条数窗口：≤N 条"| B["replay 兜住<br/>→ 可能重复，前端按 id 去重"]
    Q2 -->|"时长窗口已滚走 / 事件 >N"| C["空洞<br/>→ 明示折叠 N 条或转 /events 拉全量"]
```

**判据**：大屏"看个热闹"——条数窗口够（断线几秒内自动重连，replay 兜得住）；审计取向的 UI（时间线要当证据用）——**必须**单调 id + 事件存储（13/03 §3.11 的环形缓冲或外排形态），收到 `Last-Event-ID` 后按 id 从存储补齐——Sink 本身不支持"从某 id 续传"，这一段要自己拼。三种续传结局（能给全/只能给部分/给不了）的协商语义在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.4]——那篇讲前端怎么问，本篇的答案是：**后端拿什么回答，取决于你在存储层留了什么**。

> **一问自查**：把 5.2 的 `replay().limit(64)` 换成 `replay().limit(Duration.ofMinutes(5))`，大屏断线 10 分钟后重连，时间线会怎样？（前 5 分钟之外全空——时长窗口滚掉了全部旧事件，实测 B 的放大版；高频巡检下窗口内也早被滚走，空洞更大。要完整请走 id + 存储。）

## 5.11 架构师深水区 II：什么观测事件值得推前端——取舍表与合帧的渲染预算

**先取舍，再节流。**"观测事件"不等于"前端事件"——`accept()` 出口只有一个，但事件的去向该有四档：

| 去向 | 什么事件 | 判据 |
|---|---|---|
| 推前端 | 阶段边界类：CHAT_CLIENT / LLM / TOOL / RETRIEVAL / ADVISOR / ERROR | 状态翻转事件——时间线的骨架，丢一条语义缺一段 |
| 只留 buffer（后端查） | 高频细节：每轮 Advisor order、embedding 子阶段、同阶段重复 span | 人眼不需要逐条；`/events` 按需拉（5.3 保留） |
| 只进指标/trace | 聚合量（topK/命中数/token——[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]）；细节关联量进高基数 span 属性 | 前端要"发生了什么"，不要"多少、多快"的原始数 |
| 根本不产生 | prompt/completion/工具结果全文 | 源头开关默认 false（[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.11] 层 0 防线） |

取舍判据一句话：**前端时间线按"状态机事件"取，按"数据明细"舍**——与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.6] 的合帧纪律同一条根：状态事件丢粒度丢的是正确性，明细丢的是"顺便"。**注意配置开关管不到你的 Handler**（同篇 §4.11 的管辖边界实证：开关只管官方注入组件，自定义 Handler 直接读 `getToolCallResult()` 就绕过了）——所以"什么不推前端"必须在 `accept()` 出口前决定。这也是 03 关"唯一入口"纪律的又一个理由：**出口唯一，取舍才收得住口**。

**渲染预算：合帧（把高频小事件攒成批再发）的 API 规格。** 5.6 给了方向（200~500ms 窗口），这里把 API 钉死（javap 实证，reactor-core 3.8.6；/tmp 实测确认触发时机）：

| 重载 | 签名 | 语义（实测） |
|---|---|---|
| 最常用 | `bufferTimeout(int maxSize, Duration maxTime)` | 返回 `Flux<List<T>>`——攒满 maxSize 条**或**到 maxTime，**谁先到谁触发一批**：60ms 间隔发 8 条、上限 5/200ms → 两批各 4 条（窗口先到）；瞬时发 20 条 → 四批各 5 条（容量先到） |
| 指定容器 | `bufferTimeout(int, Duration, Supplier<C>)` | 自定义集合容器（如批内要排序时给 sorted 容器） |
| 其余变体 | Scheduler / boolean 形态 | 换发射调度器等，见 javap 完整重载 |

合帧之上的**合并**是应用层一步：批内把连续同 phase 的事件折叠成一条（"LLM span ×2"）——拿到 `List<AgentEvent>` 之后、map 成 SSE 帧之前做，纯 Java 判断，没有新 API。两层叠加的账：单请求数百观测事件（5.6 的量级）→ 合帧先降一个量级 → 批内合并再折掉重复 phase。**省出来的预算归谁要分清**：后端合帧省的是网络帧开销与前端解析次数，前端 rAF 省的是渲染——16.7ms 帧预算的三本账（频率/规模/合帧净贡献）正本在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §4.2/§4.6] 与 [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.7]；两层都做不冲突，是生产标配组合。

> **一问自查**：合帧窗口从 200ms 调到 2s，渲染压力更小——为什么不这么干？（窗口每加大一档，TOOL/ERROR 事件上屏就晚一档，时间线的"活着感"与状态事件延迟是直接代价；窗口是测出来的极值点，不是越大越好——10/04 §4.7 的同图对比法。）

## 5.12 架构师深水区 III：生产事故反查三例——"观测→前端"一段的专属盲区

（承接 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.10 的反查风格，聚焦本篇这一段；每例按症状→根因→第一动作→防复发。）

**事故① 大屏一开，业务接口跟着变慢（观测吞吐 > 推送吞吐）**

- **症状**：SSE 大屏接入后 `/chat` p95 爬升；订阅者越多越明显；极端时出现内存爬坡。
- **根因**：背压（backpressure：下游消费不过来时，上下游对"怎么办"的约定）没拍板。三处高频失守点：① 逐条推送无合帧——帧数=事件数，网络与前端解析被打爆；② sink 选了无界缓冲形态（[教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.11] 表第一行的 List/无界 onBackpressureBuffer）——消费端慢，积压全堆在进程内，慢动作 OOM；③ 合帧/序列化做在了 accept() 所在的请求线程上——onStop 在请求路径同步执行（同篇 §3.10 坑② 的机制），推送侧越重，业务请求陪绑越重。
- **第一动作**：止血——推送链加 `bufferTimeout` 合帧、sink 换 `directBestEffort`（慢订阅者丢自己的，不拖请求线程）；再看丢弃率——缓冲满丢弃率 >0 即生产 > 消费，按 5.6 判据降事件粒度。
- **防复发**：上线前跑一遍 13/03 §3.11 的形态决策图，把"慢了丢谁"写成显式答案；事件生产率（事件/秒）与推送吞吐（帧/秒）各留一个指标，剪刀差即告警。

**事故② 大屏出现明文敏感参数（脱敏层缺失）**

- **症状**：安全巡检从 SSE 端点抓到手机号/工艺配方明文；或现场人员在大屏看到不该看的工具参数。
- **根因**：脱敏收口错层——只在"某一个 Handler"里截断（比如只改了调试用的打印 Handler），而 `AgentEventCollector` 直接读原始字段；且指望 `spring.ai.tools.observations.include-content=false` 兜底——开关管不到直接读字段的 Handler（[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.11] 管辖边界）。
- **第一动作**：止血——下线该 SSE 端点或摘掉对应 Handler Bean；根治——脱敏挪到 Filter 层（04 关 §4.3 范式）：Filter 在所有 Handler 消费前执行，一次改写，SSE/console/审计拿到的都是脱敏后内容。
- **防复发**：SSE 端点按"消费面"登记进脱敏回归测试（[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.1]——正常样本断言不变、敏感样本断言已脱）；新增 Handler 必须声明"读哪些字段、过没过 Filter"。对照：5.5 步骤 5 的"脱敏回归"正是这件事——Filter 加工对 SSE 链路生效是**测出来的**，不是设计出来的。

**事故③ 断线重连后时间线重复或空洞**

- **症状**：网络闪断自动重连后，同一段事件出现两遍；或时间线中间缺一块，前后对不上。
- **根因二选一**：**重复** = 前端把 replay 回放与本地已有事件直接 append——replay 不认识"你已经收过哪些"，没有 id 就没有去重依据；**空洞** = 事件早于保留窗口（§5.10 实测 B 的放大版）——时长窗口滚走、或条数窗口被高频事件挤出，服务端"想补也补不出"。
- **第一动作**：重复按 id 幂等去重（前端 UI 状态恢复正道在 [教程 10-React前端与AgenticUI/02-React与SSE流式UI §3.5]）；空洞先按 §3.4 的三种续传结局与服务端协商——给不了就让前端明示"已折叠 N 条历史"，或转 `/events` 拉全量（5.3 本来就是双通道）。
- **防复发**：事件带单调 id（§5.10 第一步）；把"保留窗口多大、断多久会空洞"写进端点文档——那是 SLA 承诺，不是实现细节。

> **一问自查**：三例的共同结构是什么？（提示：都是"生产侧/存储侧的默认行为"与"消费侧的假设"没对齐——背压没约定、脱敏没收口、窗口没承诺；三份对齐动作分别在 13/03 §3.11、13/04 §4.11、本篇 §5.10。）

## 5.13 架构师深水区 IV：分工地图——本篇管"观测怎么出门"

| 要深挖 | 正本 | 分工边界 |
|---|---|---|
| EventSource 写法 / rAF 合帧 / Last-Event-ID 前端代码 | [教程 10-React前端与AgenticUI/02-React与SSE流式UI] | 前端实现层；本篇管服务端推送策略与保留窗口 |
| 事件协议 / 帧粒度 / 合帧量化账 | [教程 10-React前端与AgenticUI/04-流式工具调用与事件协议 §4.6-4.7] | 协议层（业务事件 Thought/Tool/Token）；本篇管**观测**事件的取舍 |
| 时间线与打字机并轨的 UI 设计 | [教程 10-React前端与AgenticUI/03-Agentic-UI设计] | 双流体验设计；本篇供它数据形状 |
| 收集形态与背压丢失语义 | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §3.11] | 形态决策正本；本篇是"选完形态之后，推送侧怎么落" |
| 脱敏三层防线与开关管辖边界 | [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §4.11] | 脱敏纪律正本；本篇管"前端这一层消费面"的落地 |
| 多实例事件聚合与开销总账 | [教程 13-Observation可观测/12-综合实战：工业巡检Agent可观测闭环] §12.10-12.11 | 收官视角的正本；5.6 表只是路标 |

**下一篇**：[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]——把所有观测用 traceId 串成一条跨阶段链路。
