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

最小实现——Echo 服务 + 打断语义（`stop` 消息终止连接）。**两个关键点**：`WebSocketMessage` 必须由持有连接的 `session` 创建（`session.textMessage(...)`）；入站消息通过**每连接一个**的 unicast sink 桥入响应式世界（Sinks 的第 1 定位，见 [教程 03-WebFlux与响应式编程/03-Sinks详解 §1]）：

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
Flux<T> onBackpressureBuffer(int maxSize);                       // 有界：满即 error
Flux<T> onBackpressureBuffer(int, Consumer<? super T>);          // 满时回调（记录丢弃物）
Flux<T> onBackpressureBuffer(int, Consumer<? super T>, BufferOverflowStrategy);
// BufferOverflowStrategy 枚举：DROP_OLDEST / DROP_LATEST / ERROR
Flux<T> onBackpressureDrop();                                    // 直接丢
Flux<T> onBackpressureDrop(Consumer<? super T>);                 // 丢时回调
Flux<T> onBackpressureLatest();                                  // 只留最新，中间全丢
```

**规格参考**（reactor-core 3.8.6 javap 实证）——这张表回答：每个重载传什么参数、溢出时到底发生什么：

| 重载 | 关键参数 | 溢出/丢弃行为（源码实证） |
|---|---|---|
| `onBackpressureBuffer()` | — | 全缓冲无上限（OOM 风险自负） |
| `onBackpressureBuffer(int maxSize)` | `maxSize`：缓冲容量 | 满即 `onError(IllegalStateException)`（`Exceptions.failWithOverflow()`） |
| `onBackpressureBuffer(int, Consumer<? super T>)` | `+ onOverflow`：溢出先逐个回调被丢元素（监控/落盘），随后同样 error | 同上 |
| `onBackpressureBuffer(int, Consumer, BufferOverflowStrategy)` | `+ strategy`：满后按策略处理而非报错 | `DROP_OLDEST`/`DROP_LATEST` 丢元素继续；`ERROR` 同上报错 |
| `onBackpressureBuffer(int, BufferOverflowStrategy)` | 上一行的无回调精简版 | 同上 |
| `onBackpressureBuffer(Duration, int, Consumer[, Scheduler])` | `+ maxDuration`：缓冲时限 | 超时/满即回调丢弃并 error |
| `onBackpressureDrop()` / `drop(Consumer)` | 回调版在丢弃瞬间逐个通知 | 丢新到者，永不报错 |
| `onBackpressureLatest()` | — | 只保留最新值覆盖旧值，永不报错 |

「哪个场景选哪个策略」的决策树与四种常见误区在 [教程 03-WebFlux与响应式编程/02-背压与流量控制 §3.5-§3.6]，本篇不重复；下面直接给两个 Agent 高频场景的代码落法。

进度推送的典型选择——`onBackpressureLatest()`：用户页面卡了 3 秒，恢复时直接看 78%，而不是补播 5%、23%、57%：

```java
progressSink.asFlux()
        .onBackpressureLatest()      // 慢消费者只收最新进度
        .map(p -> sse("progress: " + p));
```

经典案例变体（企业级审计管道）：审计流"一条不能丢"但也不能无界吃内存——三参 `buffer` 给出受保护形态。为什么不选 `DROP_LATEST`：审计要保住**最新**上下文（出事时最近发生了什么才关键），旧事件价值随时间衰减；也不选无界 `buffer()`：过载时宁可丢最老也要守住内存红线。

```java
auditSink.asFlux()
        .onBackpressureBuffer(
                10_000,                                  // 有界：最多暂存 1 万条
                dropped -> auditDroppedCounter.increment(), // 溢出回调：被丢元素过这里（先计数告警）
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


## 7. 适用场景与不适用场景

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


## 8. 总结

- **Context 是 ThreadLocal 的响应式替代**：不可变、随订阅向上游传播；`contextWrite` 写、`deferContextual` 读；管道内禁止 block 式读取
- **WebSocket 用于双向**（打断/协作），SSE 用于服务器单向推送——Agent 默认 SSE，需要打断才升级 WS；每连接一个 unicast sink
- **消费侧背压四策略**：无界 buffer（审计）、有界 buffer+丢弃策略（受保护队列）、drop（指标）、latest（进度条）
- **弹性三件套**：`timeout`（间隔）/`take(Duration)`（总时长）/`retryWhen(backoff+jitter+filter)`（谨慎重试副作用流）
- **取消传播是免费红利**：客户端断开 → 全链路取消 → LLM 请求中断止损；自定义清理挂 `doFinally`

### 合上书自测（先答再翻，规格细节优先从 §1.2/§3/§4 的规格表里找）

1. `contextWrite` 写在管道**靠下游**的代码位置，为什么更上游的 `deferContextual` 反而读得到？
2. `ContextView.get(key)` 在键不存在时抛什么异常？想兜底默认值该换哪个方法？
3. WebSocket 的 `WebSocketMessage` 为什么必须由 `session.textMessage(...)` 创建，不能自己 `new`？
4. `onBackpressureBuffer(10_000, callback, BufferOverflowStrategy.DROP_OLDEST)` 三个参数各在什么时机生效？不传 `strategy` 满了会怎样？
5. `timeout(Duration)` 与 `take(Duration)` 谁报错、谁正常结束？"LLM 总响应时长上限 2 分钟"该用哪个？
6. `Retry.backoff(3, Duration.ofMillis(500))` 的默认抖动系数、默认退避上限、耗尽时抛什么？
7. 客户端断开 SSE 后，哪些清理 Reactor 不会替你做？`doOnCancel` 和 `doFinally` 各在什么时机触发？2.0.0 下"用户关页面"会立即停止上游 LLM 计费吗？
8. `HttpClient.responseTimeout(Duration)` 的实证口径里到底限制什么？"LLM 总回答时长上限 90 秒"该配在哪一层、哪个 API？
9. 流中途 error、响应写出前抛错、编解码错误——三个错误各被哪个出口接住？为什么流中途错误的"修法"改不了状态码？

至此本篇四个硬骨头（Context/WebSocket/背压策略/弹性）讲完，但"这条管道到底跑在哪个线程、怎么测、怎么调优"还没打开——继续 [教程 03-WebFlux与响应式编程/06-线程模型与调度器] 与 [教程 03-WebFlux与响应式编程/07-WebFlux测试与性能调优]。
