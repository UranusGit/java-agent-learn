# 附录 21：Reactor Sink 技术 — 00-Sink 与流式推送（把"命令式世界"的数据塞进响应式管道）

> **定位**：从零讲清 Reactor 的 **Sink**——当数据不是从 `Flux.just`/`map` 这类声明式链里"流出来"，而是从**外部世界的事件**（一条 TCP 连接收到消息、一个回调线程吐帧、一个定时器触发）推进响应式管道时，你需要一个"管道的入口"——这就是 Sink。**本篇完全自洽**：不依赖本体系任何其他篇目，代码场景取自 test20 工程（包根 `demo.test20`、端口 8081、WebFlux + Boot 4.1），重点打穿**流式推送（SSE/多端广播）**这个 Agent 应用最常用的 Sink 场景。
>
> **API 口径**：reactor-core **3.7.0**（Boot 4.1.0 所带，本地仓库 javap 实证处逐条标注）。

---

## 1. 从零说起：为什么需要 Sink——声明式管道缺一个"外部入口"

Reactor 的常规写法是**声明式**：`Flux.fromIterable(list).map(...)`——数据从哪来、怎么变，链上写清楚，订阅后自动流动。但有一类场景数据源**不在链上**：

| 场景 | 数据从哪来 | 为什么声明式表达不了 |
|------|-----------|---------------------|
| SSE 推送 | 用户 HTTP 连接建立后，**别处**的代码要往这条连接里塞数据 | 连接的生命周期与数据产生完全解耦 |
| 事件桥接 | 第三方 SDK 的回调（listener.onMessage）里吐事件 | 回调是命令式世界，你控制不了它"返回 Flux" |
| 广播 | 一份数据同时给 N 个订阅者（多端看同一场直播） | 冷流每订阅者重放一份，不是广播 |

**Sink 就是管道的"插入口"**：它一半是 `Flux`（下游正常订阅），一半是一个**可编程的写入端**（`next(v)`/`complete()`/`error(e)`）——任何线程、任何回调、任何时机拿到写入端，就能把数据推进管道。一句话：**Flux 管"怎么流"，Sink 管"从外面灌进来"。**

```mermaid
flowchart LR
    subgraph Imp["命令式世界（任意线程/回调）"]
        CB["SDK 回调 / 连接事件 / 写线程"]
    end
    S["Sink 写入端<br/>next(v) / complete()"]
    subgraph Dec["声明式世界（响应式管道）"]
        F["Flux（下游订阅）"] --> OP["map / filter ..."]
    end
    CB -->|"拿到写入端塞数据"| S --> F
```

## 2. FluxSink：连接级推送（一条连接一个 Sink，SSE 的标准形态）

javap 实证（reactor-core 3.7.0）：

```java
// Flux.create(Consumer<? super FluxSink<T>>)                    ← 入口：把写入端交给你的代码
// Flux.create(Consumer, FluxSink.OverflowStrategy)              ← 带背压策略
// Flux.push(Consumer[, OverflowStrategy])                       ← 单线程产数版（串行保证更轻量）
// FluxSink<T> 实证成员：
//   FluxSink<T> next(T)             ← 推一帧数据（返回自身，可链式）
//   void complete() / error(Throwable)
//   long requestedFromDownstream()  ← 下游还要多少（背压感知）
//   boolean isCancelled()           ← 下游已断开（SSE 客户端断连）
//   FluxSink<T> onDispose(Disposable) ← 断开时回调（摘注册表、清资源）
```

**`create` 与 `push` 的分工**：`create` 允许多线程并发调用写入端（内部做串行化）；`push` 声明"只有一个线程产数"（如单线程回调），省掉串行化开销。**拿不准就用 `create`**（安全），明确单线程再换 `push`。

**OverflowStrategy 五档**（下游消费不过来时怎么办，javap 实证枚举）：

| 策略 | 行为 | 适用 |
|------|------|------|
| `BUFFER`（默认） | 无界缓存 | 数据量可控；**慎用**（无界 = 潜在 OOM） |
| `ERROR` | 抛 `OverflowException` | 一帧都不能丢也不能等 → 宁可失败 |
| `DROP` | 丢新帧 | 只要"有数据就行"（心跳/进度条） |
| `LATEST` | 只留最新一帧 | 下游只需最新状态（行情/坐标） |
| `IGNORE` | 不处理继续推 | 完全信任下游（不推荐） |

### 2.1 test20 场景：聊天 SSE 端点（连接建立 → 别处往里推 → 断开摘除）

```java
// demo/test20/push/ChatConnection.java
package demo.test20.push;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话连接注册表 + SSE 端点：每条前端连接一个 FluxSink，挂在 Map 上等"别处"推帧。
 * 这是 §03 篇 LocalConnectionHub 的"连接从哪来"那一半——Flux.create 的标准用法。
 */
@RestController
@RequestMapping("/test20/sse")
public class ChatConnection {

    // sessionId → 该会话的所有连接写入句柄（多端各持一个 sink）
    private final Map<String, java.util.List<FluxSink<String>>> hub = new ConcurrentHashMap<>();

    /** SSE 端点：前端连上即登记；create 把写入端交给注册表，链上只留"产出逻辑"。 */
    @GetMapping(value = "/{sessionId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> connect(@PathVariable String sessionId) {
        // create 的 lambda 在订阅时执行：登记写入端后，Flux 的数据全部来自别处 next() 的推进
        return Flux.<String>create(sink -> {
            hub.computeIfAbsent(sessionId, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                    .add(sink);
            // 断开时摘除：不摘 = 内存泄漏 + 往死连接里推数据（isCancelled 判断只是兜底）
            sink.onDispose(() -> hub.getOrDefault(sessionId, java.util.List.of()).remove(sink));
        }, FluxSink.OverflowStrategy.BUFFER);   // 学习态用默认 BUFFER；帧率高的场景按 §2 表换策略
    }

    /** 给"别处"用：往该会话的所有连接推一帧（写路径落库成功后调用）。 */
    public void push(String sessionId, String chunk) {
        for (FluxSink<String> sink : hub.getOrDefault(sessionId, java.util.List.of())) {
            // 已取消的连接跳过：往死 sink 推虽不报错，但会积压在 BUFFER 里（泄漏的另一种形态）
            if (!sink.isCancelled()) {
                sink.next(chunk);
            }
        }
    }
}
```

失败排查：前端收不到帧 → 推送发生在连接登记**之前**（先推后连，帧无处落——先连后推是时序前提）；连接越积越多 → `onDispose` 摘除逻辑漏了；推了但前端卡住 → 下游消费不动触发 BUFFER 积压（换 DROP/LATEST 或排查前端）。

**FluxSink 的一句话定位**：**它是一对一的**——一个 sink 对应一条订阅（一条连接）。想"一份数据灌给多个订阅者"，它也能凑合（你遍历 N 个 sink 各推一次，上面 `push` 就是这么干的），但 Reactor 为这个场景准备了更正规的形态——`Sinks.Many`。

## 3. Sinks.Many：共享级广播（一份数据，N 个订阅者）

javap 实证（reactor-core 3.7.0）：

```java
// Sinks.many() → Sinks.ManySpec，三条分支：
//   multicast()  → onBackpressureBuffer() / directAllOrNothing() / directBestEffort()
//   replay()     → all() / latest() / latestOrDefault(v) / limit(n) / limit(Duration) ...
// Sinks.Many<T> 实证成员：
//   EmitResult tryEmitNext(T)        ← 非阻塞尝试推：返回结果码，成败自己判
//   void emitNext(T, EmitFailureHandler)  ← 推 + 失败处理策略（推荐入口）
//   EmitResult tryEmitComplete() / tryEmitError(Throwable)
//   int currentSubscriberCount()     ← 当前订阅者数（广播场景的健康指标）
//   Flux<T> asFlux()                 ← 拿下游订阅端（订阅几次就有几个接收者）
// EmitFailureHandler 实证：FAIL_FAST（静态常量）/ busyLooping(Duration)
// EmitResult 实证：OK / FAIL_TERMINATED / FAIL_OVERFLOW / FAIL_CANCELLED / FAIL_NON_SERIALIZED / FAIL_ZERO_SUBSCRIBER
```

**multicast 两个 direct 变体的分界**：

| 变体 | 行为 | 适用 |
|------|------|------|
| `directBestEffort()` | 某订阅者消费不动 → **只丢它的**，别的订阅者照常 | 多端直播（弱客户端不拖垮强客户端）——**多端推送首选** |
| `directAllOrNothing()` | 任一订阅者消费不动 → 全体一起失败 | 所有端必须步调一致（金融行情同价） |

**replay 变体**：新订阅者加入时**回放历史**——`replay().all()` 全量、`latest()` 最新一帧、`limit(n)`/`limit(Duration)` 窗口回放。这就是"半路加入也能看到之前内容"的内存级实现。

### 3.1 test20 场景：会话直播间（Sinks.Many 替代手动遍历 sink）

```java
// demo/test20/push/ChatRoomBroadcaster.java
package demo.test20.push;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话直播间：每会话一个 Sinks.Many，写入端推进一帧、所有订阅端（多端连接）同时收到。
 * 对比 FluxSink 版：不用自己维护 Map<会话, List<sink>> 遍历——广播由 Sinks 内建。
 */
@Component
public class ChatRoomBroadcaster {

    // 每会话一个广播器：directBestEffort = 弱消费端只丢自己那份，不拖累其他端
    private final java.util.concurrent.ConcurrentHashMap<String, Sinks.Many<String>> rooms =
            new ConcurrentHashMap<>();

    /** 拿会话的广播器（没有就建）：directBestEffort() 是多端推送的首选策略。 */
    private Sinks.Many<String> room(String sessionId) {
        return rooms.computeIfAbsent(sessionId, k -> Sinks.many().multicast().directBestEffort());
    }

    /** 前端订阅端：asFlux() 出来直接给 SSE 端点用。 */
    public Flux<String> subscribe(String sessionId) {
        return room(sessionId).asFlux();
    }

    /** 写路径推帧：emitNext + FAIL_FAST——失败当场抛（如会话已终止），不静默吞。 */
    public void broadcast(String sessionId, String chunk) {
        room(sessionId).emitNext(chunk, Sinks.EmitFailureHandler.FAIL_FAST);
    }

    /** 健康出口：该会话当前几个端在线（对账/监控用）。 */
    public int viewers(String sessionId) {
        return room(sessionId).currentSubscriberCount();
    }
}
```

```java
// demo/test20/controller/ChatRoomController.java —— curl 即验
@RestController
@RequestMapping("/test20/room")
public class ChatRoomController {

    private final ChatRoomBroadcaster broadcaster;

    public ChatRoomController(ChatRoomBroadcaster broadcaster) {
        // 壳只做参数转换：广播逻辑全在 Broadcaster（分层在构造器上看得见）
        this.broadcaster = broadcaster;
    }

    /** 端点 A：前端订阅直播间（多端各自 curl 一份 = 多端同时在线）。 */
    @GetMapping(value = "/{sessionId}", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch(@PathVariable String sessionId) {
        // asFlux() 出来的 Flux 直接作为 SSE 响应体：这个连接就是一个订阅者，广播时自动收到帧
        return broadcaster.subscribe(sessionId);
    }

    /** 端点 B：模拟写路径推帧——所有在线订阅端同时收到（返回值里带在线数，广播可观测）。 */
    @PostMapping("/{sessionId}/push")
    public String push(@PathVariable String sessionId, @RequestParam String msg) {
        // 推送是同步方法调用（emitNext 非阻塞）：调完立即返回，帧已进各订阅端的缓冲
        broadcaster.broadcast(sessionId, msg);
        // viewers 是 Sinks 的内建订阅者计数：curl 返回里直接看到"几个端收到了"
        return "pushed to " + broadcaster.viewers(sessionId) + " viewer(s)";
    }
}
```

**验证**：

```bash
# 终端 1/2（两个"端"同时订阅——模拟多端）
curl -N "localhost:8081/test20/room/s-1" &
curl -N "localhost:8081/test20/room/s-1" &
# 终端 3：推一帧
curl -s -X POST "localhost:8081/test20/room/s-1/push?msg=hello"
# 预期输出：pushed to 2 viewer(s)
# 同时终端 1/2 各打印一帧 hello——一份数据，两个订阅者同时收到（广播成立）
```

失败排查：viewer 0 且订阅端收不到 → 订阅端点与推送端点不是同一个进程内 Broadcaster（Bean 不是单例？）；第二次推报错 `FAIL_TERMINATED` → 之前有人 `tryEmitComplete` 终止了这个 Sinks——**Sinks 终止后不可复用**，按会话重建。

## 4. FluxSink vs Sinks.Many：选型一张表

| 维度 | FluxSink（create/push） | Sinks.Many |
|---|---|---|
| 数据流形态 | **一对一**：一个 sink 一条订阅 | **一对多**：一个 sink N 个订阅者 |
| 广播 | 自己维护集合遍历（易错：摘除/并发） | 内建（multicast），含弱端隔离策略 |
| 回放 | 无 | replay() 系列（新订阅者看历史） |
| 背压表达 | OverflowStrategy 五档 | onBackpressureBuffer / direct 策略 |
| 推送失败语义 | next 无返回值（失败难感知） | EmitResult 结果码 / EmitFailureHandler 显式处理 |
| 典型场景 | **每连接独立推送**（连接注册表形态） | **进程内多端广播**（直播间形态） |

**Agent 应用的组合拳**：连接层用 FluxSink（每端一个 sink、断开可感知），进程内广播用 Sinks.Many replay（新加入的端先看回放再看直播）——但注意 **Sinks 是内存级**，进程重启全丢；跨实例/断线补发的真相源永远是落地日志（Redis Stream/DB），Sink 只承担"本进程内的实时分发"。

## 5. 适用与不适用

**Sink 适用**：外部事件桥接进响应式管道（回调/连接/定时器）、SSE/WS 推送的连接端、进程内多端广播。
**Sink 不适用**：数据本来就有响应式来源（直接用那个 Flux，别多此一举接 Sink）；跨进程/跨实例分发（Sink 只在单进程内存内——那是消息中间件的活）；需要可靠投递的场景（Sink 无确认语义，失败即失败）。

## 6. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 能说出 Sink 存在的理由 | 外部世界的数据需要一个管道入口（§1 表） |
| 2 | create vs push 分工 | 多线程产数 create / 单线程 push（§2） |
| 3 | OverflowStrategy 五档说得出取舍 | BUFFER 无界慎用 / DROP 心跳类 / LATEST 最新值类（§2 表） |
| 4 | FluxSink 的连接生命周期三件套 | 登记 / isCancelled 兜底 / onDispose 摘除（§2.1） |
| 5 | directBestEffort vs directAllOrNothing | 弱端只丢自己 vs 全体一致（§3 表） |
| 6 | tryEmitNext vs emitNext | 结果码自查 vs 失败处理策略（推荐后者+FAIL_FAST）（§3） |
| 7 | 两者选型与 Agent 应用组合 | §4 表 + "Sink 只管进程内实时分发，真相在落地日志" |

**延伸阅读（可选，非前置）**：SSE 端点跨实例分发与事件落地是一个独立专题（Redis Stream + Pub/Sub 信号桥）；Reactor 背压全景见 WebFlux 教程系列。
