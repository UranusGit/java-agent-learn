# WebFlux 进阶实战：Context 传递、WebSocket 与弹性模式

> **定位**：本文是 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门] 的进阶续篇，面向已能独立写注解式 Controller + SSE 流的读者。覆盖四个企业级硬骨头：**Reactor Context**（响应式世界替代 ThreadLocal 的唯一正解）、**WebSocket**（双向实时通道）、**消费侧背压策略**（`onBackpressureXxx` 家族）、**弹性模式**（retry/timeout/取消传播）。技术栈：Spring Boot 4.1.0（Spring Framework 7.0.8）+ reactor-core 3.8.6，关键 API 均经本地 jar `javap` 实证。


## 1. Reactor Context：为什么 ThreadLocal 在 WebFlux 里会失灵

> 消费 SSE 流时的 Reactor Context 传递（ThreadLocal 替代）在 [教程 04-Reactor响应式实操/10-Reactor%20Context实操] 有逐操作符实验——本文讲「怎么用」，那边讲「亲手跑一遍会看到什么」。

### 1.1 问题现场

MVC 里你一定写过这种代码：拦截器把 traceId 塞进 `ThreadLocal`，后续任意层直接取。同一个请求在两种框架里的命运：

先看 MVC——全流程一条线程走到底，ThreadLocal 一直有效：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    subgraph MVC["✓ MVC：一线程一请求"]
        M1["请求开始<br/>ThreadLocal.set(traceId)"] --> M2["Service / DAO / 工具层<br/>全在同一条 Tomcat 线程"]
        M2 --> M3{"任何位置<br/>ThreadLocal.get()"}
        M3 -->|"线程没换过，必是自己刚 set 的值"| OK["拿到 traceId ✓"]
    end
```

再看 WebFlux——一条管道的各段在不同线程间迁移，ThreadLocal 跟不上：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    subgraph WF["✗ WebFlux：请求在少量线程间迁移"]
        W1["请求开始：EventLoop-1<br/>（框架没给你 set 的时机）"] -->|"flatMap 切换"| W2["boundedElastic-3"]
        W2 -->|"继续下游"| W3["EventLoop-2"]
        W3 --> W4{"ThreadLocal.get()"}
        W4 -->|"线程换了，取到 null<br/>或别的请求塞的值"| FAIL["traceId 丢失 ✗"]
    end
```

两图对照的根因一句话：**一条响应式管道的各段可能在不同线程执行，而 ThreadLocal 绑定线程**。CLAUDE.md 的 WebFlux 铁律"禁止 ThreadLocal 传递请求上下文（用 Reactor Context）"说的就是这件事。

### 1.2 Context 是什么：随流传播的不可变背包

Reactor Context 是**随订阅沿管道向上游传播的只读键值对**（实现 `ContextView`），随流的执行自动带到每一站，与线程无关。实证签名（reactor-core 3.8.6，`Flux` 上）：

```java
public Flux<T> contextWrite(ContextView);                              // 写入/合并
public Flux<T> contextWrite(Function<Context, Context>);              // 基于现有改造
public static Flux<T> deferContextual(Function<ContextView, ? extends Publisher<T>>);  // 读取
```

最小可运行示例（可直接放主方法验证）：

```java
// reactor-core 3.8.6
Flux.just("data")
        // 1. 写：沿管道声明键值（不可变，每次返回新 Context）
        .contextWrite(reactor.util.context.Context.of("traceId", "t-abc-123"))
        // 2. 读：deferContextual 拿到上游传来的 ContextView
        .flatMap(d -> reactor.core.publisher.Flux.deferContextual(ctx -> {
            System.out.println(ctx.get("traceId"));   // t-abc-123
            return Flux.just(d);
        }))
        .subscribe(System.out::println);
```

**规格参考**（reactor-core 3.8.6 javap 实证）——这张表回答：三个方法各传什么参数、返回什么、键不存在时会发生什么：

| 方法 | 参数 | 返回值 | 异常/空值 |
|---|---|---|---|
| `Flux#contextWrite(ContextView)` | `contextToAppend`：待合并的上下文（通常由 `Context.of(...)` 构造） | 新 `Flux<T>`（原流不变） | — |
| `Flux#contextWrite(Function<Context, Context>)` | `contextModifier`：接收当前 `Context`，返回改造后的新 `Context` | 新 `Flux<T>` | modifier 返回 `null` 立即失败（`NullPointerException`） |
| `Flux#deferContextual(Function<ContextView, ? extends Publisher<T>>)`（静态） | `contextAccessor`：接收只读 `ContextView`，返回续接的 Publisher | `Flux<T>`（`Mono` 同名方法返回 `Mono<T>`） | — |
| `Context.of(k1, v1, ...)` | 键值成对出现；javap 实证 7 个重载：2/4/6/8/10 参 + `Map` 变体 + `ContextView` 变体 | 不可变 `Context` | — |

`ContextView` 读取侧（javap 实证）：

| 方法 | 返回值 | 键不存在时 |
|---|---|---|
| `get(Object key)` | `T` | 抛 `NoSuchElementException`（源码 javadoc 实证） |
| `getOrDefault(Object key, T fallback)` | `T` | 返回 `fallback` |
| `getOrEmpty(Object key)` | `Optional<T>` | 空 `Optional` |
| `hasKey(Object key)` | `boolean` | 返回 `false` |

**关键反直觉点：Context 是从下游往上游传播的**（订阅信号从下往上走，Context 搭便车），所以 `contextWrite` 写在代码"下面"（靠近订阅端），代码"上面"（靠近数据源）的 `deferContextual` 反而读得到：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph BT
    A["数据源 Flux.just(data)"] -->|"上游能读到 traceId ✓"| B["deferContextual(ctx.get)"]
    B --> C["contextWrite(traceId)"]
    C -->|"订阅信号向上传播<br/>Context 随之向上携带"| D["subscribe()"]
    style C fill:#e8f5e9
    style D fill:#e8f5e9
```

### 1.3 企业级落点：全链路 traceId（Agent 服务）

把 WebFilter → Service → Tool 全链路的 traceId 打通：

```java
// Spring Boot 4.1.0 + reactor-core 3.8.6
package demo.demo01.config;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(-100)
class TraceIdFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String traceId = exchange.getRequest().getHeaders()
                .getFirst("X-Trace-Id");
        if (traceId == null) traceId = java.util.UUID.randomUUID().toString();
        return chain.filter(exchange)
                // 在最靠近订阅端写入，全管道（含下游.flatMap 内）都能读到
                .contextWrite(reactor.util.context.Context.of("traceId", traceId));
    }
}
```

任意深层 Service 读取（无需层层传参）：

```java
Mono<String> answer(String q) {
    return chatCall(q)
            .doOnNext(resp -> log.info("[{}] answer len={}",
                    reactor.core.publisher.Mono.deferContextual(ctx ->
                            Mono.just(ctx.getOrDefault("traceId", "-")))
                            .block(),          // 仅示意：请勿在管道内 block！
                    resp.length()))
            ...
}
```

**注意**：上面 `.block()` 是刻意的反例标注——管道内读取 Context 的正确姿势是 `deferContextual` 接进管道本身：

```java
Mono<String> answer(String q) {
    return Mono.deferContextual(ctx -> {
        String traceId = ctx.getOrDefault("traceId", "-");
        return chatCall(q).doOnNext(r -> log.info("[{}] len={}", traceId, r.length()));
    });
}
```

「TraceId 与 Observation 的关系？→ [教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]（Micrometer 的 Tracing 本身就是用类似机制桥接的）」


## 2. WebSocket：双向实时通道

SSE 是单向的（服务器→客户端）；Agent 场景若要**客户端随时插话、打断当前生成**（双向），就要 WebSocket。核心三个类（已 jar tf 实证位于 spring-webflux 7.0.8）：

- `org.springframework.web.reactive.socket.WebSocketHandler`
- `org.springframework.web.reactive.socket.WebSocketSession`
- `org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter`

最小实现——Echo 服务 + 打断语义（`stop` 消息终止连接）。**两个关键点**：`WebSocketMessage` 必须由持有连接的 `session` 创建（`session.textMessage(...)`）；入站消息通过**每连接一个**的 unicast sink 桥入响应式世界（unicast 的实证与"为什么只能一个订阅者"见 [教程 03-WebFlux与响应式编程/03-Sinks详解 §4.1]；"为什么需要 Sinks"的故事见同篇 §1）：

```java
// Spring Boot 4.1.0
package demo.demo01.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import java.util.Map;

@Configuration
class WebSocketConfig {

    @Bean
    WebSocketHandlerAdapter webSocketHandlerAdapter() {
        return new WebSocketHandlerAdapter();
    }

    @Bean
    HandlerMapping chatWebSocketMapping() {
        return new SimpleUrlHandlerMapping(
                Map.of("/ws/chat", (WebSocketHandler) WebSocketConfig::handle), 1);
    }

    /** WebSocketHandler 函数式接口：入参 session，返回 Mono<Void>（会话生命周期） */
    private static Mono<Void> handle(WebSocketSession session) {
        // 每连接一个 sink：客户端→服务端消息桥（多连接共用会串台，见 §6 陷阱表）
        Sinks.Many<String> inbound = Sinks.many().unicast().onBackpressureBuffer();

        Flux<org.springframework.web.reactive.socket.WebSocketMessage> outbound =
                inbound.asFlux()
                        // 打断语义：收到 "stop" 时终止出站流 → WebSocket 关闭
                        .takeUntil("stop"::equals)
                        .map(t -> session.textMessage("echo: " + t))
                        .doFinally(sig -> inbound.tryEmitComplete());

        return session.send(outbound)
                .and(session.receive()
                    .map(msg -> msg.getPayloadAsText())
                    .doOnNext(t -> inbound.tryEmitNext(t))
                    .then());
}
```

**规格参考**（spring-webflux 7.0.8 javap 实证）——这张表回答：`WebSocketHandler`/`WebSocketSession` 接口里每个方法传什么、返回什么：

| 方法 | 参数 | 返回值 | 说明 |
|---|---|---|---|
| `WebSocketHandler.handle(session)` | 每连接一个 `WebSocketSession` | `Mono<Void>`（会话生命周期） | 函数式接口唯一抽象方法；Mono 完成即连接关闭 |
| `session.send(Publisher<WebSocketMessage>)` | 出站消息流 | `Mono<Void>` | Publisher 完成时发送关闭帧 |
| `session.receive()` | — | `Flux<WebSocketMessage>` | 入站消息流 |
| `session.textMessage(String)` | 文本载荷 | `WebSocketMessage` | 消息对象**只能**由持有连接的 session 工厂方法创建（`binaryMessage`/`pingMessage`/`pongMessage` 同族） |
| `session.close()` / `close(CloseStatus)` | 状态码可选 | `Mono<Void>` | 服务端主动关闭 |
| `session.isOpen()` / `session.getId()` | — | `boolean` / `String` | 连接状态与标识 |
| `msg.getPayloadAsText()` | 无参（默认 UTF-8）/ `Charset`（重载） | `String` | 入站消息解码 |

接线层（同批实证）：`SimpleUrlHandlerMapping(Map<String,?> urlMap, int order)` 两参构造器（url→handler 映射 + 排序）；`WebSocketHandlerAdapter` 有无参与 `(WebSocketService)` 两个构造器，注册为 Bean 后负责把 handler 适配进 WebFlux 分发体系。

测试：`wscat -c ws://localhost:8080/ws/chat`，输入任意文本收到 `echo: ...`，输入 `stop` 连接关闭。

**SSE vs WebSocket 选型**：

| 维度 | SSE | WebSocket |
|---|---|---|
| 方向 | 单向（服务器→客户端） | 双向 |
| 协议 | 纯 HTTP | 升级协议 |
| 断线重连 | 浏览器 EventSource 原生自动重连 | 需自实现 |
| 代理/防火墙友好度 | 高（就是 HTTP） | 中（部分代理不支持 Upgrade） |
| Agent 场景 | **默认选它**：token 推送 | 需要客户端打断/协作编辑时 |

### 2.1 生产形态：POST + SSE 的返回类型选择与 event/data 双维度

上表裁定 Agent 默认 SSE；[教程 05-SpringAI核心机制/08-SSE流式通信 §6.2] 给了 POST + SSE 的最小形态（返回 `Flux<String>`）。生产上要往前多答一问：**一帧里除了文本，还要不要带"这一帧是什么"**——这就是返回类型的选择判据：

| 返回形态 | 帧里有什么 | 选它的判据 |
|---|---|---|
| `Flux<String>` | 只有 `data:` 纯文本 | 原型/内部工具：前端只做文本拼接，终态靠内容猜（08 §6.2 的形态） |
| `Flux<ServerSentEvent<String>>` | `event:`（语义类型）+ `data:`（载荷）双维度 | **生产默认**：一帧一语义（token 增量/工具进度/终态/错误），前端按 `event` 路由、按 `data` 取值 |

`event` 维度生产上刚需的场景：前端要区分"增量 token"与"终态信号"——纯 `data:` 只能靠内容猜；有了 `event:`，前端 `addEventListener("done", ...)` 直接结构化路由。`id` 维度则是断线续传的前提（EventSource 重连自动回传 `Last-Event-ID`，服务端不填 `.id(...)` 续传就无从谈起——回放与缓冲见 [教程 05-SpringAI核心机制/08-SSE流式通信 §7]）。`ServerSentEvent` Builder 的完整规格表在 [教程 05-SpringAI核心机制/08-SSE流式通信 §4.3]，此处不重复，直接给生产形态：

```java
// Spring Boot 4.1.0 + spring-web 7.0.8 —— POST + SSE 的生产返回形态
package demo.demo01.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
class ChatStreamController {

    private final ObjectMapper objectMapper;

    ChatStreamController(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** data 载荷契约：type 语义类型 + payload 业务数据——线格式由 record + Jackson 序列化产出 */
    record ChunkEvent(String type, String payload) {}

    /** 请求体：EventSource 只支持 GET，POST 通道的前端对接见 [教程 05-SpringAI核心机制/08-SSE流式通信 §6.2] */
    record ChatRequest(String query) {}

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<String>> stream(@RequestBody ChatRequest req) {
        return chatClient.prompt().user(req.query())     // chatClient 注入字段同 §5，构造略
                .stream()
                .content()
                .map(token -> sse("token", token))       // 增量帧：event=token
                .concatWith(Flux.just(sse("done", ""))); // 终态帧：前端靠 event=done 收尾，不再猜内容
    }

    private ServerSentEvent<String> sse(String type, String payload) {
        try {
            return ServerSentEvent.<String>builder()
                    .event(type)                         // event 维度：前端路由依据
                    .data(objectMapper.writeValueAsString(new ChunkEvent(type, payload)))
                    .build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("SSE 事件序列化失败", e);
        }
    }
}
```

断连后的资源清理不在返回类型里解决——它挂取消钩子，见 §4.4。


## 3. 消费侧背压策略：onBackpressureXxx 家族

[教程 03-WebFlux与响应式编程/02-背压与流量控制] 讲了"什么是背压"；这里补齐**当消费侧来不及、又没有 Sinks 帮你兜底时**的 Flux 算子层策略（全部 javap 实证，reactor-core 3.8.6）：

```java
// 无界缓冲（慢消费者：无限排队，OOM 风险）
Flux<T> onBackpressureBuffer();
// ---- 终止型：满即 onError(reactor.core.Exceptions$OverflowException)，流断 ----
Flux<T> onBackpressureBuffer(int maxSize);
Flux<T> onBackpressureBuffer(int, Consumer<? super T>);            // 溢出那一刻回调一次（不外抛被丢元素，不逐条通知）
// ---- 丢弃型：满后按策略丢元素、流继续（ERROR 策略除外） ----
Flux<T> onBackpressureBuffer(int, BufferOverflowStrategy);         // 策略：DROP_OLDEST / DROP_LATEST / ERROR
Flux<T> onBackpressureBuffer(int, Consumer<? super T>, BufferOverflowStrategy);  // 每个被丢元素过一次回调
// ---- 时限型：窗口内没被消费就丢 ----
Flux<T> onBackpressureBuffer(Duration, int, Consumer<? super T>[, Scheduler]);
Flux<T> onBackpressureDrop();                                      // 丢新到者
Flux<T> onBackpressureDrop(Consumer<? super T>);                   // 每个被丢元素都通知
Flux<T> onBackpressureLatest();                                    // 只留最新，中间全丢
```

**规格参考**（reactor-core 3.8.6 javap + sources + /tmp 实跑三重实证）——这张表回答：每个重载传什么参数、溢出时到底发生什么。

**先记住分族判决线**：这张表不是"一组同类重载"，而是**两个语义完全相反的族**——带 `strategy` 的丢元素、流继续；不带 `strategy` 的满即终止。把两族混读是这段最容易翻车的地方。

| 族 | 重载 | 底层类 | 溢出那一刻发生什么 |
|---|---|---|---|
| **终止型** | `onBackpressureBuffer(int)` | `FluxOnBackpressureBuffer` | 满即 `onError`，流断 |
| **终止型** | `onBackpressureBuffer(int, Consumer<? super T>)` | `FluxOnBackpressureBuffer` | 同上，**外加回调一次**（收本次被拒绝的那一个元素），然后 `onError` |
| **丢弃型** | `onBackpressureBuffer(int, BufferOverflowStrategy)` | `FluxOnBackpressureBufferStrategy` | 满后按策略丢元素、**流继续**（`ERROR` 策略除外，见下） |
| **丢弃型** | `onBackpressureBuffer(int, Consumer, BufferOverflowStrategy)` | `FluxOnBackpressureBufferStrategy` | 同上，且每个被丢元素过一次回调 |
| — | `onBackpressureBuffer()` | `FluxOnBackpressureBuffer` | 无上限，永不溢出（OOM 风险自负） |

**六个细节（全部实跑取证，容易凭直觉写错）**：

| # | 事实 | 实证 |
|---|---|---|
| 1 | **回调不是"逐个回调被丢元素"**——终止型只在溢出那一刻回调**一次**（收最后一个被拒绝的元素），随后的溢出不再回调，因为没有"随后"了 | `buffer(3, cb)` 下游慢发 10 个 → `cb=[cb:6]`，error 界面上是 `OverflowException` |
| 2 | **异常的真实类名是 `reactor.core.Exceptions$OverflowException`**（`IllegalStateException` 的私有子类）——写 `onErrorResume(IllegalStateException.class, …)` 能兜住，写 `OverflowException.class` 编译不过（私有类） | `Exceptions.failWithOverflow()` 第 238 行 `new OverflowException(...)`；实跑打印 `reactor.core.Exceptions$OverflowException` |
| 3 | **丢弃型的回调收到谁，由策略决定**——`DROP_OLDEST` 收**被挤出的老元素**，`DROP_LATEST` 收的元素 sources 明说"**可能不同于源刚发出的最新值**" | `buffer(3, cb, DROP_OLDEST)` → `cb=[3,4,5,6,7]`，留存的是 `[1,2,8,9,10]` |
| 4 | **`ERROR` 策略的报错会延迟到积压消费完才发**（回调仍立即调用） | sources `Flux.java:6937` 原文 `the overflow error will be delayed after the current backlog is consumed`；实跑 `[1,2,3,4,5,ERR]` + `cb=[6]` |
| 5 | **下游完全不请求时，丢弃型缓冲区塞满后静默停摆**——既不丢也不报，直到下游 `request` 才恢复 | 下游 `onSubscribe` 里一个都不 request：`log=[] cb=[]`（不丢）；下游先 request(2) 后：丢弃正常发生 |
| 6 | **`Duration` 重载是"到时限才丢"**：元素在窗口内被消费则正常发出，过时限的才回调丢弃、流继续 | `Duration(500ms), 3, cb` + 下游停 2 秒 → `next:1 next:2 complete`，`cb=[3..10]`（不报错） |

其余三个重载（语义直白、这里只列结论）：

| 重载 | 溢出行为 |
|---|---|
| `onBackpressureBuffer(Duration, int, Consumer[, Scheduler])` | 元素在 `maxDuration` 内没被消费就回调丢弃；Scheduler 决定超时检查跑在哪个线程 |
| `onBackpressureDrop()` / `drop(Consumer)` | 丢**新到达**的元素，永不报错；回调版每个被丢元素都通知（与 buffer 系的"回调一次"不同）；下游完全不请求时也照常丢（实测 `drop=[1,2,3,4,5]`） |
| `onBackpressureLatest()` | 只保留最新值覆盖旧值，永不报错 |

「哪个场景选哪个策略」的决策树与四种常见误区在 [教程 03-WebFlux与响应式编程/02-背压与流量控制 §3.5-§3.6]，本篇不重复；下面直接给两个 Agent 高频场景的代码落法。

进度推送的典型选择——`onBackpressureLatest()`：用户页面卡了 3 秒，恢复时直接看 78%，而不是补播 5%、23%、57%：

```java
progressSink.asFlux()
        .onBackpressureLatest()      // 慢消费者只收最新进度
        .map(p -> sse("progress: " + p));
```

经典案例变体（企业级审计管道）：审计流"一条不能丢"但也不能无界吃内存——三参 `buffer` 给出受保护形态。为什么不选 `DROP_LATEST`：审计要保住**最新**上下文（出事时最近发生了什么才关键），旧事件价值随时间衰减；也不选无界 `buffer()`：过载时宁可丢最老也要守住内存红线。

> ⚠️ **这段代码有三个必须知道的前提**：① 它属于**丢弃型**（带 `strategy`），所以溢出时**不会报错、流继续**——"一条不能丢"靠的是 `auditDroppedCounter` 计数告警 + 事后对账，而不是靠流中断拦住问题；② 如果下游 `concatMap` 落库太慢、消费者**完全没有请求**，缓冲满后会**静默停摆**（实测：既不丢也不报，等下游恢复请求才继续）——所以这个审计管道必须配**输入侧限流/背压**（§4 的 `timeout` + 上游 `limitRate`），不能指望这个 buffer 独自兜住；③ 它保护的是**下游落库慢**造成的积压，**管不了上游写入侧**——业务线程会一直往 `auditSink` 里塞，那一段的容量与丢弃计数得在 sink 那一侧另算，双层阀门的完整落法见 §7.2 场景二。

```java
// auditSink 由上层创建，写法见 §7.2 场景二；此处只演示消费侧的阀门
auditSink.asFlux()
        .onBackpressureBuffer(
                10_000,                                  // 有界：最多暂存 1 万条
                dropped -> auditDroppedCounter.increment(), // 溢出回调：每个被丢元素过一次（计数 + 告警）
                BufferOverflowStrategy.DROP_OLDEST)      // 满后丢最老、保最新
        .concatMap(auditService::persist);               // 串行落库：依赖顺序、不可并发写
```

「背压请求语义 request(n)/Subscription 细节？→ [教程 03-WebFlux与响应式编程/02-背压与流量控制]」


## 4. 弹性模式：timeout / retry / 取消传播

### 4.1 timeout：给每段 I/O 上闹钟

```java
chatClient.prompt().user(q).stream()
        .chatResponse()
        .timeout(Duration.ofSeconds(30))                       // 总超时
        .onErrorMap(java.util.concurrent.TimeoutException.class,
                    e -> new AgentException("LLM 响应超时", e));
```

流式场景的一个细节：`timeout` 作用于**两个信号之间的间隔**，不是总时长。要"总时长上限"需 `take(Duration)`：

```java
Flux<String> capped = tokenFlux.take(Duration.ofMinutes(2));   // 2 分钟后自动 complete
```

**规格参考**（reactor-core 3.8.6 javap 实证）——这张表回答：`timeout`/`take` 各有哪几个重载、超时后发生的是 error 还是 complete：

| 方法（已实证重载） | 超时/到时行为 |
|---|---|
| `Flux#timeout(Duration)` | 两个信号间隔超时 → `onError(TimeoutException)`（源码实证：直接发射 `java.util.concurrent.TimeoutException`） |
| `timeout(Duration, Publisher<? extends T> fallback)` | 超时**不报错**，切换订阅 fallback |
| `timeout(Duration, Scheduler)` / `timeout(Duration, Publisher, Scheduler)` | 定时器跑在指定 Scheduler，其余同上 |
| `timeout(Publisher<U>)` 及 `(Publisher, Function)` / `(Publisher, Function, Publisher)` 变体 | 每个元素的闹钟由 Publisher 动态给出 |
| `Flux#take(Duration)` / `take(Duration, Scheduler)` | 到时**正常 complete 并取消上游**（不是 error） |
| `take(long n)` / `take(long n, boolean limitRequest)` | 数量上限；`limitRequest=true` 时只向上游请求 n 个 |

### 4.2 retryWhen：指数退避 + 谨慎重试

```java
tokenFlux
        .retryWhen(reactor.util.retry.Retry
                .backoff(3, Duration.ofMillis(500))            // 0.5s, 1s, 2s 指数退避
                .maxBackoff(Duration.ofSeconds(10))            // 退避上限
                .jitter(0.5)                                    // 抖动防雪崩
                .filter(e -> e instanceof java.io.IOException)) // 只重试可恢复错误
```

**规格参考**（reactor-core 3.8.6 javap + 源码实证）——这张表回答：`Retry.backoff` 工厂与 builder 每个环节的默认值是什么：

| 环节 | API | 默认值（源码实证） |
|---|---|---|
| 工厂 | `Retry.backoff(long maxAttempts, Duration minBackoff)` | 指数因子固定 2；退避从 `minBackoff` 起步 |
| 退避上限 | `.maxBackoff(Duration)` | 无上限（`Duration.ofMillis(Long.MAX_VALUE)`） |
| 抖动 | `.jitter(double)` | `0.5` |
| 过滤 | `.filter(Predicate<Throwable>)` | 全部重试（`t -> true`） |
| 瞬时错误 | `.transientErrors(boolean)` | `false`（开启后连击失败计数按"一阵"算） |
| 耗尽异常 | `.onRetryExhaustedThrow(BiFunction)` | `Exceptions.retryExhausted`（消息 `Retries exhausted: n/max`，cause 为最后一次失败） |
| 兄弟工厂 | `Retry.fixedDelay(maxAttempts, Duration)` | 退避=固定间隔、无抖动 |

**铁律：带副作用的流不要盲目重试。** 若上游已消费了 500 个 token，retry 会**重新订阅整条流**（LLM 重新计费）。LLM 调用重试只适合：请求尚未发出、或幂等且业务允许。

### 4.3 取消传播：WebFlux 的隐式资源回收

客户端断开 SSE 时，Netty 感知连接关闭 → Spring 取消订阅 → **取消信号沿管道向上游传播**，`flatMap` 内正在飞行的每个内部流都会被取消，上游 WebClient 连接也会中断。这条链路的保障让你不必手写"客户端断开清理"——但自定义资源要自己挂 `doOnCancel/doFinally`：

```java
Flux.using(
        resourceSupplier,      // 创建资源（如临时文件句柄）
        r -> streamFrom(r),
        r -> r.close())        // 正常、错误、取消三种结束都执行
// 等价的手写版：
stream.doFinally(sig -> System.out.println("结束原因: " + sig)); // SignalType: ON_COMPLETE/ON_ERROR/CANCEL
```

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant N as Netty
    participant P as 管道(flatMap/token流)
    participant L as LLM
    B->>N: 断开 SSE（关标签页）
    N-->>P: cancel 信号
    par 取消向上传播
        P-->>P: 各算子停止
    and
        P-->>L: 中断 HTTP 请求（连接关闭）
    end
    P->>P: doFinally(CANCEL) 触发自定义清理
```

**这是 WebFlux 最被低估的红利**：MVC 里客户端断开，服务器往往还在傻算；WebFlux 的取消传播让"用户已走、立即止损"成为默认行为——对按 token 计费的 LLM 调用直接省钱。

### 4.4 生产补课：断连清理的 doOnCancel 钩子与 2.0.0 的取消边界

§4.3 说"取消传播让你不必手写客户端断开清理"——它只对**流本身**成立。生产上每条流通常还带着流外资源：会话注册表条目、每用户并发计数、每连接一个的 sink、部分结果落盘。这些不在 Reactor 管道里，取消信号不会替你回收——必须自己挂钩子。三个钩子的分工判据：

| 钩子 | 触发时机 | 用它做什么 |
|---|---|---|
| `doOnCancel` | **仅**订阅被取消（客户端断连/关页） | 只与"中途走人"相关的清理：注册表摘条目、并发计数归还 |
| `doFinally` | `ON_COMPLETE`/`ON_ERROR`/`CANCEL` 三种结局都触发 | 无论怎么结束都要做的：指标、临时资源（SignalType 见 §4.3） |
| `doOnComplete` | 仅正常完成 | 只在成功时的动作：完整结果入库（记忆写入的三窗口见 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §4]） |

```java
// 形态示意（registry / archiveService 为自定义组件；Reactor API 均为 reactor-core 3.8.6 实证方法）
Flux<ServerSentEvent<String>> guardedStream(String sessionId) {
    registry.register(sessionId);                        // 流外资源：登记本条流（不挂清理就是泄漏）
    return buildStream(sessionId)
            .doOnCancel(() -> {                          // 只在用户中途走人时触发
                registry.remove(sessionId);              // 摘条目：防注册表只增不减
                Mono.fromRunnable(() -> archiveService.savePartial(sessionId))
                        .subscribeOn(Schedulers.boundedElastic())   // 落盘是阻塞 I/O：挪离 EventLoop
                        .subscribe();                    // 线程纪律见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]
            })
            .doFinally(sig -> log.info("流结束: {} {}", sessionId, sig));   // 三种结局都会跑
}
```

**2.0.0 的取消边界（实证修正，用 §4.3 结论前必读）**：取消传播到**订阅链**为止——断连后各层 `doFinally`/`doOnCancel` 照常执行；但 2.0.0 OpenAI 模块的 ChatModel 桥（`Flux.create` 未挂取消钩子）**不向上游传停止信号**，客户端关页后 LLM 仍生成、仍计费、直到本轮自然完成，后续 chunk 被静默丢弃（源码级推演见 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2]）。生产含义两条：① 成本模型按"**关页面 ≠ 停止计费**"设计；② 真止损不靠 Reactor cancel，靠流式寿命治理——管道 `timeout`/`take`（§4.1/§4.5）+ 每用户并发流上限（[教程 05-SpringAI核心机制/08-SSE流式通信 §10.5]）+ 发布时 drain 窗口（[教程 05-SpringAI核心机制/08-SSE流式通信 §10.6]）。

### 4.5 超时的端到端对齐：三层旋钮与错配症状

§4.1 给了单点旋钮；生产事故大多不是"没配超时"，而是**三层的超时各配各的、互相打架**。一次 SSE 推理链路上有三层放弃点，每层管的东西不一样（WebClient 侧的连接池与排队超时在 [教程 03-WebFlux与响应式编程/07-WebFlux测试与性能调优 §5]，此处只谈超时语义）：

| 层 | 旋钮 | 实证口径 | 对齐判据 |
|---|---|---|---|
| 上游（WebClient→LLM） | `HttpClient.responseTimeout(Duration)` | **帧间读空闲上限**——sources javadoc 实证："the maximum duration allowed between each network-level read operation while reading a given response"，请求发出后挂 `ReadTimeoutHandler`、响应收完即摘 | **最紧**：大于最坏帧间静默（长工具执行段），小于服务端总时长上限 |
| 服务端（WebFlux） | 管道 `take(Duration)`（§4.1）＝总时长上限；`server.netty.idle-timeout`＝channel 空闲（[教程 03-WebFlux与响应式编程/07-WebFlux测试与性能调优 §6]） | `take` 到时正常 complete；idle-timeout 管"连接上没消息" | 居中：`take` 小于客户端放弃点；idle-timeout 大于链路上最激进的中间件空闲超时 |
| 客户端 | fetch 的 `AbortController`（EventSource 无显式超时，靠服务端心跳保活：[教程 05-SpringAI核心机制/08-SSE流式通信 §10.3]） | 用户侧放弃点 | **最松**：大于服务端总时长上限，否则用户已走、服务端照算 |

总判据一句话：**越靠近故障源的层越紧（先响、可控报错），越靠近用户的层越松（兜底）**——上游层先于服务端层报错，服务端层先于客户端放弃。

错配症状表（排障时按症状对号入座）：

| 错配 | 症状 | 修法 |
|---|---|---|
| `responseTimeout` < 长工具执行的静默段 | 流在工具执行处"莫名"中断——以为是 bug，实为读空闲被掐 | 调大帧间空闲；或长工具期间发心跳/进度帧（[教程 05-SpringAI核心机制/08-SSE流式通信 §10.3]） |
| 服务端 `take(120s)` > 客户端放弃点（如 60s） | 客户端 60s 走人，服务端照算到 120s——纯烧 token | 让服务端上限小于客户端放弃点（成本边界见 §4.4） |
| `server.netty.idle-timeout` < LB/Nginx 空闲超时 | 连接先被中间件掐断，服务端毫不知情 | 07 §6 判据：本值 > 链路最激进中间件（常见默认 60s，本值取 90-300s） |
| 上游层完全不配超时 | LLM 挂死→连接与并发被占满，全体请求排队 | 上游至少配 `responseTimeout`；推理层（vLLM 排队/Prefill 静默期）的对齐见 [教程 20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成] |

```java
// reactor-netty-http 1.3.6 —— 超时旋钮的真实语义（sources javadoc + javap 实证）
var httpClient = reactor.netty.http.client.HttpClient.create(provider)
        .responseTimeout(Duration.ofSeconds(30));   // 帧间读空闲：护"静默间隔"，不是总时长——总时长归 §4.1 的 take
// 单请求覆盖客户端默认（javap 实证：HttpClientRequest#responseTimeout；WebClient 侧经 httpRequest 拿原生请求）：
// webClient.post().uri(u)
//          .httpRequest(req -> ((reactor.netty.http.client.HttpClientRequest) req.getNativeRequest())
//                  .responseTimeout(Duration.ofSeconds(60)))
```

（`getNativeRequest()` 桥接实证：spring-web 7.0.8 的 `ReactorClientHttpRequest` 持有 `HttpClientRequest`，`ClientHttpRequest#getNativeRequest()` 返回它。）


## 5. 组装：一个进阶 Agent 推理端点

把本文四个知识点（Context/弹性/取消/背压）组装成一个"像样"的流式端点：

```java
// Spring Boot 4.1.0 + Spring AI 2.0.0 + reactor-core 3.8.6
@GetMapping(value = "/chat/advanced", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
Flux<String> advancedChat(@RequestParam String q) {
    return chatClient.prompt().user(q)
            .stream()
            .chatResponse()
            .map(r -> r.getResult().getOutput().getText())
            .flatMap(t -> t == null ? Flux.<String>empty() : Flux.just(t))
            .take(Duration.ofMinutes(2))                        // §4.1 总时长上限
            .onBackpressureLatest()                             // §3 慢客户端只要最新
            .onErrorMap(java.util.concurrent.TimeoutException.class,
                        e -> new AgentException("推理超时", e))
            .doFinally(sig -> log.info("会话结束: {}", sig))     // §4.3 资源回收钩子
            .transform(f -> Mono.deferContextual(ctx -> {        // §1 Context 读取
                String traceId = ctx.getOrDefault("traceId", "-");
                return f.doOnNext(t -> log.debug("[{}] {}", traceId, t));
            }).flatMapMany(x -> x))
            .onErrorResume(e -> Flux.just("[降级] " + e.getMessage()));
}
```

（`transform + deferContextual + flatMapMany` 的组合是"在管道中段读取 Context"的标准惯用法：deferContextual 产出 Mono 再展开回流。）

### 5.1 错误的全局出口：分工、统一错误体与异常卫生

§5 的管道用 `onErrorResume` 收尾——那是**流内降级**，只是错误的三个出口之一。出口按"错误发生在响应生命周期的哪一段"分工（[教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §6.2] 给了 `@ExceptionHandler` 的基本形态，§6.3 说明了流已发出部分后收不回——这里补生产形态）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    E["异常发生"] --> Q1{"响应已开始写出？headers 发出了吗"}
    Q1 -->|"否：入口/管道开始前"| H["@ExceptionHandler 全局 Advice<br/>能换状态码，返回统一错误体"]
    Q1 -->|"是：流中途 error"| P["只能管道内 onErrorResume/onErrorMap<br/>发 error 帧，改不了已发出的 200"]
    H -->|"注解模型兜不住的错误<br/>编解码 / 过滤器链 / 未映射路径"| W["WebExceptionHandler 底层出口<br/>Boot 默认挂 DefaultErrorWebExceptionHandler"]
```

| 出口 | 接得住 | 接不住 | 生产用途 |
|---|---|---|---|
| 管道内 `onErrorResume`/`onErrorMap` | 流中途的错误（200 已发出） | ——改不了状态码 | 发 `error` 事件帧 + 降级帧（§5、[教程 05-SpringAI核心机制/08-SSE流式通信 §4.4]） |
| `@ExceptionHandler` / `@RestControllerAdvice` | 响应写出前的错误：参数校验、限流、鉴权后抛出 | 流开始后的中途错误 | 统一错误体 + 状态码（本节代码） |
| `WebExceptionHandler`（Boot 的 `ErrorWebExceptionHandler` 继承它，Boot 4.1 实证） | 注解模型之外的：编解码错误、过滤器链错误、未映射路径 | ——最外层兜底 | 定制错误渲染时替换/排序 Boot 默认实现 |

`@ExceptionHandler` 属性规格（spring-web 7.0.8 javap 实证）：`value()` / `exception()`（`Class<? extends Throwable>[]`，匹配的异常类型；方法参数已声明异常类型时可省）与 `produces()`（`String[]`，响应媒体类型）。

**统一错误体 + 异常卫生**（生产上最常翻车的是后三条）：

- 错误体只放三样：**稳定错误码**（前端据此分支，不解析文案）+ **脱敏 detail**（面向用户的行动指引）+ **traceId**（排障钥匙）；
- **不能带原始 `e.getMessage()`/cause**——`WebClientResponseException` 把上游响应体整个携带在异常里（`getResponseBodyAsString()`，javap 实证），直接透传等于把上游内部报错转发给互联网；
- **不能带堆栈**——类名/包名/行号暴露实现细节；全量堆栈只进日志，用 traceId 关联；
- **不能带上游地址与内部拓扑**——LLM 网关链路的上游报错常内嵌内部端点，错误响应是攻击者的侦察源。

```java
// Spring Boot 4.1.0 + spring-web 7.0.8 —— 全局异常出口的生产形态
package demo.demo01.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import reactor.core.publisher.Mono;

@RestControllerAdvice
class GlobalErrorHandler {

    /** 业务异常：可预期——稳定码 + 脱敏文案 + traceId（RFC 9457 ProblemDetail 承载） */
    @ExceptionHandler(AgentException.class)
    Mono<ResponseEntity<ProblemDetail>> handle(AgentException e) {
        return Mono.deferContextual(ctx -> {   // §1.3 WebFilter 写入的 traceId：异常出口与主链同一条订阅，
                                               // Context 照常读得到（§1.2 的搭便车机制在这里依然成立）
            ProblemDetail body = ProblemDetail.forStatusAndDetail(
                    HttpStatus.SERVICE_UNAVAILABLE, "推理服务暂不可用，请稍后重试");   // 脱敏：不回 e.getMessage()
            body.setProperty("code", "AGENT_UNAVAILABLE");   // 稳定错误码：前端/调用方据此分支
            body.setProperty("traceId", ctx.getOrDefault("traceId", "-"));
            return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body));
        });
    }

    /** 兜底异常：不可预期——500 泛化，零内部信息，全量只进日志 */
    @ExceptionHandler(Exception.class)
    Mono<ResponseEntity<ProblemDetail>> fallback(Exception e) {
        return Mono.deferContextual(ctx -> {
            log.error("[{}] 未预期异常", ctx.getOrDefault("traceId", "-"), e);   // 堆栈进日志，traceId 关联
            ProblemDetail body = ProblemDetail.forStatusAndDetail(
                    HttpStatus.INTERNAL_SERVER_ERROR, "服务内部错误");   // 响应体零内部信息
            return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body));
        });
    }
}
```

（错误体用标准 `ProblemDetail`（RFC 9457：`forStatusAndDetail(HttpStatusCode, String)` + `setProperty`，javap 实证）而非自造 record——跨服务错误响应有标准就别发明方言；就地抛"带状态的错误"则用 `ResponseStatusException(HttpStatusCode, String, Throwable)`（构造器 javap 实证），省一层自定义异常类。）


## 6. 常见进阶陷阱

| 陷阱 | 后果 | 修复 |
|---|---|---|
| `contextWrite` 写在管道末端之上，以为"上游代码顺序在前先执行所以读不到" | 误删正确代码 | 记住传播方向：**从订阅端向上**，代码顺序与读写无关 |
| 在 `map`/`doOnNext` 里调 `deferContextual(...).block()` | EventLoop 死锁/报错 | 用 `deferContextual`/`transform` 编入管道 |
| WebSocket 里给所有连接共用一个 multicast sink | 用户 A 的打断信号发给了用户 B | 每连接一个 `unicast` sink（§2 示例） |
| 对 LLM 流无脑 `retryWhen(3)` | 重复计费、重复回答 | 加 `filter` 只重试发送前失败；或改幂等设计 |
| 以为客户端断开后流自动结束"什么也不用做" | 自定义资源（文件/锁/会话条目）泄漏 | 取消传播只管流本身，自定义资源必须 `doFinally/doOnCancel` |
| `take(Duration)` 与 `timeout(Duration)` 混用 | 总时长超时变成了"间隔超时" | 总上限用 `take`，间隔上限用 `timeout` |
| 把 `WebClient` 的 `responseTimeout` 当"整个响应的总时长上限" | 流跑了 3 分钟没被掐，以为配了超时——实际它只护帧间空闲 | `responseTimeout` 是读间隔上限（§4.5 sources 实证）；总时长上限用 `take(Duration)` |
| 把 `e.getMessage()`/堆栈直接塞进错误响应体或降级帧 | 上游响应体、内部类名、端点泄露给前端 | 全量只进日志（traceId 关联）；响应体只放稳定码+脱敏文案+traceId（§5.1） |


## 7. 企业级应用场景

> **本节做什么**：前文讲了四个硬骨头的机制与规格；本节把它们放进真实企业的业务现场——每个行业卡在哪、用哪个机制接住、demo 跑起来什么效果。与 §8「适用/不适用」的分工：那边是抽象条件清单，本节是行业现场对号入座。

### 7.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 微服务电商/金融·全链路追踪 | traceId 要贯穿网关→服务→工具层，排障时一条链串起来 | ThreadLocal 在线程迁移的管道里失灵（§1.1） | Reactor Context：WebFilter 写 + `deferContextual` 读（§1.3） |
| 多租户 SaaS·租户上下文 | 租户 ID/权限等级要在管道每一段可用且不可串 | 线程切换后 ThreadLocal 取到别的租户 | Context 背包随流传播（§1.2） |
| 在线协作/协同编辑 | 多人同时编辑，客户端要插话、要双向 | SSE 单向表达不了"客户端→服务端" | WebSocket + 每连接 unicast sink（§2） |
| 互动课堂/AI 讲师 | 学生举手"停一下"，AI 讲解立刻打断 | 双向打断语义 + 连接级隔离 | WebSocket `takeUntil("stop")`（§2 示例） |
| 车联网·司机端推送 | 弱网司机端恢复后只要"现在的进度" | 旧进度补播是浪费且滞后 | `onBackpressureLatest`（§3） |
| 审计/合规·审计流水落库 | 一条不能丢、内存要有红线、落库不可并发乱序 | 无界 buffer 会 OOM，直接丢是合规事故 | 写入侧**单写者收口** + 消费侧 Flux `buffer(n, cb, DROP_OLDEST)` + `concatMap` 串行（§3 经典变体 + §7.2 场景二） |
| 支付/第三方渠道调用 | 渠道接口偶发抖动，重试不能雪上加霜 | 无退避的重试在故障期放大流量 | `retryWhen(Retry.backoff + jitter + filter)`（§4.2） |
| AI 客服·成本止损 | 用户关页面，按 token 计费的调用要尽快止损 | 取消传播只管流本身，注册表/计数要自己清 | `doOnCancel` 摘条目 + `doFinally` 必达审计（§4.4） |
| 网关平台·超时治理 | 上游/服务端/客户端三层的放弃点互相打架 | 各配各的超时=用户已走服务端照算 | 三层旋钮对齐：`responseTimeout`/`take`/`idle-timeout`（§4.5） |
| 开放平台·对外错误出口 | 上游报错不能透传给外部（泄露内部拓扑） | 流中途错误改不了状态码，响应体要脱敏 | 三出口分工 + ProblemDetail 统一错误体（§5.1） |
| 会话平台·断连清理 | 万级长连接，断开的连接要立刻摘除 | 注册表只增不减=慢性泄漏 | `doOnCancel` 钩子 + Map.remove（§4.4） |
| Agent 平台·流式帧语义路由 | 前端要区分"增量 token/终态/错误"三类帧 | 纯 data: 文本只能靠内容猜 | `ServerSentEvent` 的 event 维度（§2.1） |

### 7.2 重点场景 × 基础 demo：照抄就能跑

四个落地形态，每个配一个**自包含**基础 demo——一个启动类 + 几个小类 + 一条 curl 的最小实践件，不依赖文档之外任何已有工程。

> **demo 工程约定（四处逐字自洽）**：包根 `test.testNN`、启动类 `ApplicationTestNN`、路由前缀 `/testNN/**`、profile 名与配置文件名 `application-testNN.yaml` 逐字一致；工程号本身可以换（本篇 = **test36**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

骨架目录树（四个场景共用这一个工程，骨架在场景一建好）：

```text
src/main/java/test/test36/
├── ApplicationTest36.java          # 启动类：挂 profile test36（场景一给出全文）
├── config/
│   └── TenantContextFilter.java    # 场景一：租户上下文 WebFilter（场景一全文）
└── controller/
    ├── TenantController.java       # 场景一：Context 读取端点（场景一全文）
    ├── AuditController.java        # 场景二：审计受保护落库（场景二全文）
    ├── CostGuardController.java    # 场景三：断连止损与取消清理（场景三全文）
    ├── PayApiController.java        # 场景四：对外 API + 稳定错误码（场景四全文）
    └── GlobalErrorHandler.java     # 场景四：统一错误出口（场景四全文）
src/main/resources/
└── application-test36.yaml         # profile 配置（场景一给出全文）
```

**场景一：多租户 SaaS·租户上下文贯穿——Context 替代 ThreadLocal 跑一遍就懂**

- **业务现场**：SaaS 平台几百个企业租户，每个请求带 `X-Tenant-Id` 头，管道各段（业务、审计、错误出口）都要拿到当前租户。
- **痛点**：MVC 的 ThreadLocal 拦截器写法在 WebFlux 里会串租户——线程切换后取到的是别的请求塞的值（§1.1 失灵现场）。
- **落点**：WebFilter 在最靠近订阅端 `contextWrite` 写入，任意层 `deferContextual` 读取（§1.2 规格表）；键不存在用 `getOrDefault` 兜底。

**骨架三件套（先建好，后面三个场景直接加类）**——启动类全文：

```java
// test/test36/ApplicationTest36.java —— 启动类：profile 与配置文件名逐字自洽
package test.test36;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 03 夹 05 篇·企业级场景基础 demo
 * 场景一 租户上下文贯穿 / 场景二 审计受保护落库 / 场景三 断连止损 / 场景四 统一错误出口
 */
@SpringBootApplication
public class ApplicationTest36 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest36.class);
        application.setAdditionalProfiles("test36");   // 挂上 application-test36.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test36.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 WebFlux 就能启动；不带这些依赖的极简工程排除项不生效也无害）：

```yaml
server:
  port: 8081
spring:
  autoconfigure:
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

场景一两个类全文（过滤器写入 + 端点读取）：

```java
// test/test36/config/TenantContextFilter.java —— 新文件，照抄即用
package test.test36.config;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * 场景一：租户上下文过滤器——在最靠近订阅端写入，全管道（含异常出口）都能读到（§1.3 形态）
 */
@Component
@Order(-100)
public class TenantContextFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant-Id");
        if (tenantId == null) {
            tenantId = "guest";   // 匿名租户：内部工具/未登录形态
        }
        return chain.filter(exchange)
                // contextWrite 写在链末端：Context 搭订阅信号向上游传播（§1.2 反直觉点）
                .contextWrite(Context.of("tenantId", tenantId));
    }
}
```

```java
// test/test36/controller/TenantController.java —— 新文件，照抄即用
package test.test36.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 场景一：任意深层端点读租户——不传参、不 ThreadLocal，Context 随流自带
 */
@RestController
@RequestMapping("/test36/tenant")
public class TenantController {

    @GetMapping("/data")
    public Mono<String> data() {
        // deferContextual：从随流传播的 ContextView 里读租户（§1.2 规格表）
        return Mono.deferContextual(ctx ->
                Mono.just("租户 " + ctx.getOrDefault("tenantId", "guest") + " 的数据"));
    }
}
```

✅ **跑一下**（带与不带租户头各来一次）：

```bash
curl -H "X-Tenant-Id: acme" http://localhost:8081/test36/tenant/data
curl http://localhost:8081/test36/tenant/data
```

预期输出：

```
租户 acme 的数据
租户 guest 的数据
```

看到两种回显 = Context 的"写入一次、全链可读"跑通；换别的租户头值再试，回显永远跟着当前请求走、绝不串——这就是替代 ThreadLocal 的验证。失败排查：永远回显 guest → `@Order(-100)` 或 `@Component` 漏了（过滤器没挂进链，Context 从未写入）。

**场景二：审计/合规·审计流水受保护落库——多线程并发写入的正确喂法**

- **业务现场**：合规要求每笔业务动作都留审计；审计流水落库不可并发乱序，且高峰期不能把内存吃穿。真实形态是**多个业务线程同时产生审计事件**（下单、退款、审批各自一处），不是一个人按顺序调接口。
- **痛点**：① 每个业务线程都直接往同一个 `Sinks` 里塞 → `tryEmitNext` 的"单写者"约束被打破，**绝大部分写入直接失败**（实测 50 线程直写：1 成功、49 个 `FAIL_NON_SERIALIZED`）；② 无界缓冲在消费变慢时 OOM；③ 并发写库顺序乱掉对不上账。
- **落点**：**三条纪律一起上**——① **写入侧单写者收口**：所有业务线程的事件先汇到一个单线程调度器，由它串行调用 `tryEmitNext`（实测同样 50 线程：50 成功、0 失败）；② **消费侧有界丢弃**：`Flux.onBackpressureBuffer(容量, 溢出回调, DROP_OLDEST)` 守住下游落库慢时的内存红线；③ **失败分三类计数**：并发冲突（应为 0，>0 说明收口被绕过）、写入侧队列满、消费侧溢出丢弃。

**先说清楚为什么必须收口**：`Sinks.Many` 的安全版内部有一把"只许一个线程写"的锁，第二个线程进来时**不等待、直接返回 `FAIL_NON_SERIALIZED`**——这跟队列满不满无关，是 `Reactive Streams` 规范 1.3 条（信号必须串行投递）的实现代价。所以并发写入的正确姿势不是"多试几次"，而是**从源头保证只有一个写者**。

**基础 demo**（落库用 20ms 延迟模拟；`/fire` 端点故意用多线程并发打，你可以亲眼看到收口前后的差别）：

```java
// test/test36/controller/AuditController.java —— 新文件，照抄即用
package test.test36.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.BufferOverflowStrategy;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 场景二：审计流水——单写者收口 + 有界接收 + 消费侧丢最老 + 三类计数 + concatMap 串行落库
 */
@RestController
@RequestMapping("/test36/audit")
public class AuditController {

    private final AtomicInteger persisted = new AtomicInteger(0);      // 已落库条数
    private final AtomicInteger enqueued = new AtomicInteger(0);       // 成功进入 sink 的条数
    private final AtomicInteger collision = new AtomicInteger(0);      // 并发冲突（正确收口后应恒为 0）
    private final AtomicInteger rejected = new AtomicInteger(0);       // 写入侧队列满，发射被拒
    private final AtomicInteger dropped = new AtomicInteger(0);        // 消费侧缓冲满，被 DROP_OLDEST 挤掉

    // 单写者：所有业务线程的事件都排到这一个线程上，由它串行调用 tryEmitNext
    private final Scheduler auditWriter = Schedulers.newSingle("audit-writer");

    // 有界接收队列：400 条足够吸收正常突发；false = 消费端短暂重连也不关阀门
    private final Sinks.Many<String> auditSink =
            Sinks.many().multicast().onBackpressureBuffer(400, false);

    /** 常驻消费：先按策略丢最老、再串行落库（依赖顺序、不可并发写） */
    public AuditController() {
        auditSink.asFlux()
                // 消费侧阀门：缓冲满了丢最老（保住最近发生的事），每个被丢元素过一次回调计数
                .onBackpressureBuffer(10_000,
                        d -> dropped.incrementAndGet(),
                        BufferOverflowStrategy.DROP_OLDEST)
                .concatMap(evt -> Mono.delay(Duration.ofMillis(20))
                        .map(i -> evt))   // 模拟一次落库耗时 20ms
                .subscribe(evt -> {
                    persisted.incrementAndGet();
                    System.out.println("[审计落库] " + evt);
                });
    }

    /** 业务动作产生审计：这里是"任意线程"调用（真实场景 = 下单/退款/审批各自的业务线程） */
    @PostMapping("/{event}")
    public Mono<String> record(@PathVariable String event) {
        String msg = "event=" + event + "@" + System.currentTimeMillis();
        // 关键一步：不在这里直接 emit，而是投递给单写者线程——返回的 Disposable 本 demo 不跟踪
        auditWriter.schedule(() -> emit(msg));
        return Mono.just("已受理");
    }

    /** 真正的写入点：只会在 audit-writer 这一个线程上执行 */
    private void emit(String msg) {
        Sinks.EmitResult result = auditSink.tryEmitNext(msg);
        if (result == Sinks.EmitResult.FAIL_OVERFLOW || result == Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER) {
            rejected.incrementAndGet();          // 队列真满了：要扩消费能力，不是调大缓冲
        } else if (result == Sinks.EmitResult.FAIL_NON_SERIALIZED) {
            collision.incrementAndGet();         // 收口被绕过（有人直接调了 emit）——这是代码缺陷信号
        } else if (result.isSuccess()) {
            enqueued.incrementAndGet();
        }
    }

    /** 审计对账出口：四类计数分开看——`并发冲突` 恒为 0 才说明收口生效 */
    @GetMapping("/stats")
    public Mono<String> stats() {
        return Mono.just("入队 " + enqueued.get() + " 条，已落库 " + persisted.get()
                + " 条，并发冲突 " + collision.get() + " 条，队列满被拒 " + rejected.get()
                + " 条，消费侧溢出丢弃 " + dropped.get() + " 条");
    }
}
```

✅ **跑一下**（**关键在并发打**——串行打是看不出问题的）：

```bash
# 终端 1：20 个并发请求同时打进去（真实业务就是这种形态）
seq 1 20 | xargs -P 20 -I{} curl -s -X POST "http://localhost:8081/test36/audit/order-{}" -o /dev/null
# 等 1 秒让落库跟上
sleep 1
curl -s http://localhost:8081/test36/audit/stats
```

预期输出（控制台按**到达顺序**落库；`并发冲突` 必须为 0）：

```
[审计落库] event=order-1@1762...
[审计落库] event=order-3@1762...
...
入队 20 条，已落库 20 条，并发冲突 0 条，队列满被拒 0 条，消费侧溢出丢弃 0 条
```

**对照实验：把收口拆掉会怎样**——把 `record` 里的 `auditWriter.schedule(() -> emit(msg))` 改成 `emit(msg)` 直接调用，再打一次同样的并发（实测 20 并发）：

```
[收口]  入队 20，已落库 20，并发冲突 0，队列满被拒 0，消费侧溢出丢弃 0
[直写]  入队 16，已落库 16，并发冲突 4，队列满被拒 0，消费侧溢出丢弃 0
```

直写版有 4 条审计**永久丢失**，而 HTTP 全部返回 200「已受理」——这就是为什么必须收口，以及为什么 `并发冲突` 必须单独计数告警。（冲突条数随并发度和时序波动；实测 50 线程同时起跑时直写版能到 49/50 冲突，高竞争下接近"只成功一个"。）

**五个计数分别代表什么（全部实跑取证）**：

| 计数 | 含义 | 什么时候会涨 | 该怎么处理 |
|---|---|---|---|
| `入队` | 成功放进 sink 的条数 | 正常增长 | 与落库数对照，差值 = 还在积压 |
| `已落库` | 消费侧完成持久化的条数 | 正常增长 | — |
| `并发冲突` | `FAIL_NON_SERIALIZED`：有第二个线程同时写 | **正确收口后恒为 0** | 恒不为 0 = 收口被绕过，是代码缺陷，立即修 |
| `队列满被拒` | `FAIL_OVERFLOW` / `FAIL_ZERO_SUBSCRIBER`：写入侧 400 条队列满了 | 写入速率**长期**高于落库速率 | 扩消费并行度，不是调大缓冲 |
| `消费侧溢出丢弃` | `DROP_OLDEST` 挤掉的老事件 | 消费侧 1 万条积压满了 | 同上；这是"保最新"的合规取舍，必须报警留痕 |

**为什么这样写才对（四条，都是本节的实质结论）**：

1. **收口不是"多点重试"，是消除竞争**：实测 50 线程直写 sink = 1 成功 / 49 冲突；经单写者收口 = 50 成功 / 0 冲突。重试（`busyLooping`）也能提高成功率，但它是在**请求线程上自旋**，写入量大时会占住 WebFlux 的事件循环——收口把等待成本转移到专用线程，更干净。
2. **`Sinks` 侧没有 `DROP_OLDEST`**：`multicast().onBackpressureBuffer(...)` 只有 `()`、`(int)`、`(int, boolean)` 三个重载；`(int, Consumer, DROP_OLDEST)` 是 `Flux` 操作符上的重载，写到 `Sinks` 上直接编译不过。所以"丢最老 + 溢出回调"必须挂在 `asFlux()` 之后。
3. **`(int)` 参数不是硬上限**：它是预取批次。消费者跟得上时灌 10 万条一条不丢；跟不上时第 18 条就 `FAIL_OVERFLOW`。真正的容量保护靠消费侧那个 1 万条的 `onBackpressureBuffer`。
4. **默认 `autoCancel=true` 会让阀门停摆**：最后一个订阅者离开后 sink 终止，后续全部 `FAIL_CANCELLED`——审计管道必须写 `(int, false)`。

**生产态升级（超出本篇内存 demo，但真实审计管道必须回答）**：

| 缺口 | 生产做法 |
|---|---|
| 进程重启丢内存中的未落库事件 | 事件先进 MQ（Kafka/RocketMQ），消费端落库后才提交位点 |
| 单实例的 sink 承载不了量 | 每个实例一个 sink + 各自落库；跨实例顺序靠业务键分区 |
| 重复投递（MQ 至少一次） | 落库表建**幂等键**（事件 id）唯一索引 |
| 审计计数要能告警 | 把五个计数导成 Micrometer 指标，`并发冲突 > 0` 与 `消费侧溢出丢弃` 上升都触发告警 |

高峰期计数持续非零时，正解是扩消费并行度（改 `concatMap` 为带并发度的落库），不是调大缓冲——缓冲只吸收抖动，不吸收持续的速率差（02 篇 §11 的判据）。

**场景三：AI 客服·断连止损——用户关页面，注册表立刻摘除**

- **业务现场**：万级长连接的会话平台，每条流在注册表登记；用户随时关页面。
- **痛点**：断开的连接不摘条目 = 注册表只增不减（慢性泄漏）；断连后流还在白烧生产资源。
- **落点**：§4.4——取消传播免费管流本身，流外资源（注册表条目）挂 `doOnCancel` 清理；`doFinally` 做必达审计。

**基础 demo**（`--max-time 1` 故意只拉 1 秒就断开，模拟用户关页面）：

```java
// test/test36/controller/CostGuardController.java —— 新文件，照抄即用
package test.test36.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景三：断连止损——doOnCancel 摘注册条目（流外资源），doFinally 必达审计
 */
@RestController
@RequestMapping("/test36/guard")
public class CostGuardController {

    // 会话注册表（流外资源：取消传播不会替你清它，§4.4）
    private final Map<String, Boolean> registry = new ConcurrentHashMap<>();

    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String sessionId) {
        registry.put(sessionId, true);   // 登记本条流——不挂清理就是泄漏
        System.out.println("[注册] " + sessionId + "，当前在线 " + registry.size());
        return Flux.interval(Duration.ofMillis(300))
                .take(20)   // 正常形态最多 20 帧（真实场景 = LLM 回答流）
                .map(i -> "回答片段 " + (i + 1))
                // 只在用户中途走人时触发：摘条目 + 止损（真实场景这里同时停计费调用）
                .doOnCancel(() -> {
                    registry.remove(sessionId);
                    System.out.println("[止损] " + sessionId + " 断开：注册条目已摘除，剩余在线 "
                            + registry.size());
                })
                // 三种结局（完成/出错/取消）都必达：审计只信它（§4.4 钩子分工表）
                .doFinally(sig -> System.out.println("[审计] 流结束: " + sig));
    }
}
```

✅ **跑一下**：

```bash
curl -N --max-time 1 "http://localhost:8081/test36/guard/chat?sessionId=u1"
```

预期输出（响应体收 2-3 帧后断开；看控制台）：

```
[注册] u1，当前在线 1
[止损] u1 断开：注册条目已摘除，剩余在线 0
[审计] 流结束: CANCEL
```

控制台三行连起来读 = 完整的断连生命周期：登记 → 1 秒后客户端断开 → 条目摘除（`doOnCancel`，只有取消才触发）→ 审计记录 `CANCEL`（`doFinally`，三种结局必达）。对照试验：等满 20 帧（6 秒）不掐断——控制台是 `[审计] 流结束: ON_COMPLETE` 且没有"止损"行：`doOnCancel` 不触发，这就是两个钩子分工的体感版。

**场景四：开放平台·统一错误出口——稳定错误码 + 脱敏 + 关联键，一个不少**

- **业务现场**：开放平台对外暴露 API，上游（渠道/推理层）报错时不能把内部信息透传给调用方。
- **痛点**：直接回 `e.getMessage()` 会泄露上游响应体、内部端点、类名堆栈——错误响应是攻击者的侦察源（§5.1 异常卫生三条）。
- **落点**：§5.1 生产形态——`@RestControllerAdvice` + ProblemDetail（RFC 9457 标准错误体）：稳定错误码、脱敏 detail、Context 里的关联键；全量堆栈只进日志。

**基础 demo**（骨架用场景一的 `TenantContextFilter`——错误出口与主链同一条订阅，Context 照常读得到）：

```java
// test/test36/controller/PayApiController.java —— 新文件，照抄即用
package test.test36.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 场景四：对外 API——业务校验失败抛领域异常，出口统一在 GlobalErrorHandler
 */
@RestController
@RequestMapping("/test36/api")
public class PayApiController {

    /** 领域异常：包私有即可（只在本模块内抛接，不跨包共享） */
    static class QuotaExceededException extends RuntimeException {
        QuotaExceededException(String message) { super(message); }
    }

    @GetMapping("/pay")
    public Mono<String> pay() {
        // 模拟配额校验失败（真实场景 = 渠道限流/余额不足等可预期业务错误）
        return Mono.error(new QuotaExceededException("本月调用配额已用尽"));
    }
}
```

```java
// test/test36/controller/GlobalErrorHandler.java —— 新文件，照抄即用
package test.test36.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import reactor.core.publisher.Mono;

/**
 * 场景四：统一错误出口——稳定码 + 脱敏 detail + 租户关联键；原始异常只进日志
 */
@RestControllerAdvice
public class GlobalErrorHandler {

    @ExceptionHandler(PayApiController.QuotaExceededException.class)
    public Mono<ResponseEntity<ProblemDetail>> handleQuota(PayApiController.QuotaExceededException e) {
        // Context 在异常出口照样读得到（§5.1：出口与主链同一条订阅）
        return Mono.deferContextual(ctx -> {
            // 脱敏：响应体不回 e.getMessage() 的原始渠道报错，只给行动指引
            ProblemDetail body = ProblemDetail.forStatusAndDetail(
                    HttpStatus.TOO_MANY_REQUESTS, "本月配额已用尽，请升级套餐或下月再试");
            body.setProperty("code", "QUOTA_EXCEEDED");          // 稳定错误码：调用方据此分支
            body.setProperty("tenantId", ctx.getOrDefault("tenantId", "-"));   // 关联键：排障对账
            return Mono.just(ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body));
        });
    }
}
```

✅ **跑一下**（带租户头打一个必错端点）：

```bash
curl -H "X-Tenant-Id: acme" http://localhost:8081/test36/api/pay
```

预期输出（HTTP 429 + 结构化错误体——三样东西各就各位）：

```json
{"type":"about:blank","title":"Too Many Requests","status":429,"detail":"本月配额已用尽，请升级套餐或下月再试","properties":{"code":"QUOTA_EXCEEDED","tenantId":"acme"}}
```

对照看三样：`code`（调用方程序化分支靠它，不解析文案）、`detail`（脱敏行动指引——原始异常消息"本月调用配额已用尽"的渠道细节没有透传）、`tenantId`（排障时用它在日志里定位这一笔）。真正的红线试金石：把 `handleQuota` 里改成 `body.setProperty("detail", e.getMessage())` 之外的任何"透传原始异常"写法——上游报错（含内部端点）就进了对外响应，这就是 §5.1 异常卫生要拦的事。

❓ **一问自查**：场景三里 `doOnCancel` 与 `doFinally` 都挂了清理，为什么不能只留 `doFinally` 一个？（注册表摘除只在"用户中途走人"才有意义——`doFinally` 虽然三种结局都触发，但正常完成时条目本来就该保留到流结束才摘；两个钩子的分工 = §4.4 表：`doOnCancel` 管中途走人的专项清理，`doFinally` 管无论如何都要做的审计。）

## 8. 适用场景与不适用场景

### 适用场景 ✅

- **请求上下文跨线程切换贯穿全链路**：traceId / 租户 ID 从 WebFilter 到深层 Service——用 Reactor Context 替代失灵的 ThreadLocal（§1.3）
- **客户端要打断生成 / 双向交互**：WebSocket + `stop` 消息终止出站流；纯服务器单向推送保 SSE（§2 选型表）
- **消费速率不可控且中间状态无意义**：进度推送用 `onBackpressureLatest`——页面恢复时直接看 78%，不补播 5%/23%/57%（§3）
- **给 LLM 流上弹性护栏**：`timeout` 管间隔上限、`take(Duration)` 管总时长上限、`retryWhen` 只重试发送前失败（§4.1、§4.2）
- **长连接的资源止损**：依赖取消传播中断已按 token 计费的 LLM 调用，自定义资源挂 `doFinally`（§4.3）

### 不适用场景 ❌

- **MVC 一请求一线程**：上下文传 ThreadLocal / 拦截器即可，§1.1 的失灵根因根本不存在
- **单向推送硬上 WebSocket**：要自实现断线重连 + 代理兼容成本——Agent 默认 SSE，需要打断才升级（§2 选型表）
- **审计流套用 latest/drop**：一条不能丢的流只能无界 buffer + 监控（§3 策略表——选错策略就是丢数据）
- **对已产出 token 的流盲目 retry**：重新订阅 = LLM 重新计费，重试只允许作用于"发送前失败"（§4.2 铁律）


## 9. 总结

- **Context 是 ThreadLocal 的响应式替代**：不可变、随订阅向上游传播；`contextWrite` 写、`deferContextual` 读；管道内禁止 block 式读取
- **WebSocket 用于双向**（打断/协作），SSE 用于服务器单向推送——Agent 默认 SSE，需要打断才升级 WS；每连接一个 unicast sink
- **消费侧背压四策略**：无界 buffer（审计）、有界 buffer+丢弃策略（受保护队列）、drop（指标）、latest（进度条）
- **弹性三件套**：`timeout`（间隔）/`take(Duration)`（总时长）/`retryWhen(backoff+jitter+filter)`（谨慎重试副作用流）
- **取消传播是免费红利**：客户端断开 → 全链路取消 → LLM 请求中断止损；自定义清理挂 `doFinally`

### 合上书自测（先答再翻，规格细节优先从 §1.2/§3/§4 的规格表里找）

1. `contextWrite` 写在管道**靠下游**的代码位置，为什么更上游的 `deferContextual` 反而读得到？
2. `ContextView.get(key)` 在键不存在时抛什么异常？想兜底默认值该换哪个方法？
3. WebSocket 的 `WebSocketMessage` 为什么必须由 `session.textMessage(...)` 创建，不能自己 `new`？
4. `onBackpressureBuffer(10_000, callback, BufferOverflowStrategy.DROP_OLDEST)` 三个参数各在什么时机生效？不传 `strategy` 满了会怎样？这个重载能不能直接写 `Sinks.many().multicast().onBackpressureBuffer(...)` 上？
5. `timeout(Duration)` 与 `take(Duration)` 谁报错、谁正常结束？"LLM 总响应时长上限 2 分钟"该用哪个？
6. `Retry.backoff(3, Duration.ofMillis(500))` 的默认抖动系数、默认退避上限、耗尽时抛什么？
7. 客户端断开 SSE 后，哪些清理 Reactor 不会替你做？`doOnCancel` 和 `doFinally` 各在什么时机触发？2.0.0 下"用户关页面"会立即停止上游 LLM 计费吗？
8. `HttpClient.responseTimeout(Duration)` 的实证口径里到底限制什么？"LLM 总回答时长上限 90 秒"该配在哪一层、哪个 API？
9. 流中途 error、响应写出前抛错、编解码错误——三个错误各被哪个出口接住？为什么流中途错误的"修法"改不了状态码？

至此本篇四个硬骨头（Context/WebSocket/背压策略/弹性）讲完，但"这条管道到底跑在哪个线程、怎么测、怎么调优"还没打开——继续 [教程 03-WebFlux与响应式编程/06-线程模型与调度器] 与 [教程 03-WebFlux与响应式编程/07-WebFlux测试与性能调优]。
