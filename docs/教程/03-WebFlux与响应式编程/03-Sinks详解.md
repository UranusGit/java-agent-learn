# Sinks 详解：命令式世界与响应式世界的桥梁

> **定位**：本文面向已理解 Mono/Flux 基础（前置：[教程 03-WebFlux与响应式编程/00-WebFlux从零入门]、[教程 03-WebFlux与响应式编程/01-Reactor核心]）但从未用过 Sinks 的开发者。讲透 Sinks 是什么、四种形态怎么选、emit/tryEmit/EmitResult 的完整语义、多线程发射的坑，以及 Agent 场景（进度推送、可中断回答、多页面共享 LLM 流、多端直播间）的实战。API 版本：reactor-core **3.8.6**（Boot 4.1.0 → reactor-bom 2025.0.6），全部签名经本地 jar `javap` 实证。


## 1. 为什么需要 Sinks：一个真实的困境

学完 Reactor 操作符你会发现一个盲区——**所有创建型 API 都是"框架在推数据"**：

```java
Flux.just(1, 2, 3);                          // 数据写死
Flux.fromIterable(list);                      // 集合已存在
Flux.create(sink -> ...);                     // 一次性把发射逻辑交给框架
webClient.get()...bodyToFlux(String.class);   // 数据来自 I/O
```

但企业场景经常是反过来的：**你的普通 Java 代码（回调、监听器、后台任务）拿到了数据，想把它"塞进"一条响应式管道**。典型例子：

- Agent 执行一个 10 步任务，每完成一步想在 SSE 上推送一条进度——但任务代码是普通命令式的，跑在别的线程上
- LLM 流式输出到达一个页面，同一会话的另一个页面（用户切换了浏览器标签）也要看到同样的流
- 第三方 SDK 只提供阻塞回调式接口 `onMessage(String s)`，你要把它包装成 `Flux<String>`

不过先立一个参照：**一条普通的流式回答，其实不需要 Sink**。你已经会写的标准形态——`chatClient.prompt().user(message).stream().content()` 直达 SSE——能运转的前提是三个"恰好"：

- **数据源自流**：模型自己在逐 token 吐字，不需要外部灌入
- **接收者只有一个**：就是这一条 SSE 连接
- **生命周期同步**：请求进、响应出，一条道走到黑

三个恰好全成立时，声明式直达就是最好的写法（对照代码见 §10.2.1 的标杆）。Sink 出场的时机，是"恰好"被打破的需求：

| # | 需求 | 哪个"恰好"破了 | 需要的机制 |
|---|------|---------------|-----------|
| 1 | 用户中途关页面，把还在烧钱的模型调用**停掉** | 反向控制：前端断开是外部事件，要往上游传 | FluxSink 的取消挂钩（§10.2） |
| 2 | 一场 AI 回答，PC/手机/投屏**多端同时看** | 单接收者破了：一份模型流要灌 N 个端 | Sinks.Many 广播（§4.2、§10.3） |
| 3 | 长任务（多轮工具调用）进度推给前端 | 产出时机破了：后台线程任意时刻产帧 | 外部灌入（§7、§10.2.3） |

**Sink 就是这三类需求的共同答案**：它一半是 `Flux`（下游照常订阅），一半是**可编程写入端**（`next(v)`/`complete()`/`error(e)`）——任何线程、任何回调、任何时机，拿到写入端就能往响应式管道里灌数据。

其中"多端同看"最值得先展开一句，因为**冷流做不到它**：最直觉的写法是每个端都自己调一次模型（每个 SSE 订阅都触发一次 `chatClient` 调用），而冷流"每个订阅者独立跑一遍上游"的语义在 HTTP 一问一答时正合适，在"同看一场"时是灾难——三个症状：**内容不同步**（三个模型调用采样各不相同）、**成本翻倍**（3 个端 = 3 份 token 费）、**"投屏加入时回答已过半"根本表达不了**。解法一句话：**把"模型调用次数"和"观看人数"解耦**——模型流只订阅一次灌进阀门，N 个端订阅阀门（§4.2 的 multicast、§10.3 的直播间）。

`Flux.create` 其实能做到第一件事，但它**每个订阅者都会触发一次 create lambda 重放**（冷流语义），且多订阅者会收到多份重复发射。Sinks 就是为"**外部主动推送 + 热流语义 + 独立于订阅**"而生的正式 API：

> **Sinks = 一个你可以随时调方法塞数据的"入口"，同时它把塞进来的数据以 Flux/Mono 形式暴露给任意订阅者。**

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P1["后台任务线程"] -->|"emitNext(t)"| S["Sinks.Many⟨T⟩<br/>（阀门）"]
    P2["第三方回调"] -->|"emitNext(t)"| S
    P3["LLM 消费循环"] -->|"emitNext(t)"| S
    S -->|"asFlux()"| F1["SSE 页面 A"]
    S -->|"asFlux()"| F2["SSE 页面 B"]
    S -->|"asFlux()"| F3["日志管道"]
    style P1 fill:#fff3e0
    style P2 fill:#fff3e0
    style P3 fill:#fff3e0
    style F1 fill:#e3f2fd
    style F2 fill:#e3f2fd
    style F3 fill:#e3f2fd
```

读图要点：橙色节点全是**普通 Java 代码**（命令式世界），蓝色全是**订阅者**（响应式世界）——Sink 就是中间那个阀门：左边任意线程随时 `emitNext`，右边任意数量订阅者各拿一个 `asFlux()`。两边的世界互相不知道对方存在，这是"解耦"二字的图形化。

`★ 核心心智模型`：Sinks 是**热源**——数据不存储、不重放（replay 系列除外），塞进来的瞬间就流向当时的订阅者；订阅之前的发射，后来者拿不到。

`★ 一句话记忆`：**Flux 管"怎么流"，Sink 管"从外面灌进来"。**


## 2. Sinks 家族全景（全部 javap 实证）

reactor-core 3.8.6 中 `reactor.core.publisher.Sinks` 的工厂方法只有 4 个：

```java
public final class Sinks {
    public static <T> Sinks.Empty<T> empty();   // 只能终止，不发射数据
    public static <T> Sinks.One<T>   one();     // 单值
    public static Sinks.ManySpec     many();    // 多值（默认线程安全/串行化）
    public static Sinks.RootSpec     unsafe();  // 多值（跳过串行化，性能优先）
}
```

| 形态 | 输出类型 | 能发几个数据 | 语义 |
|---|---|---|---|
| `Sinks.Empty<T>` | `Mono<T>` | 0 个（只能 complete/error） | "任务结束了"信号 |
| `Sinks.One<T>` | `Mono<T>` | 恰好 1 个 | 异步单值（CompletableFuture 的响应式版） |
| `Sinks.Many<T>`（线程安全版） | `Flux<T>` | 0..N 个 | 主力，多线程可安全调用 |
| `Sinks.Many<T>`（unsafe 版） | `Flux<T>` | 0..N 个 | 性能更高，要求调用方自己保证串行 |

注意：**没有 `Sinks.Many<T>` 的直接工厂**，必须通过 `many()` 返回的 `ManySpec` 二次选择策略（见 §4）。这一点和很多旧教程写的 `Sinks.many().multicast().onBackpressureBuffer()` 一致——该调用链在 3.8.6 实证存在。


## 3. 先从最简单的两个：Empty 与 One

### 3.1 Sinks.One：异步单值

`Sinks.One<T>` 实证签名：

```java
public interface Sinks.One<T> extends Sinks.Empty<T> {
    public Sinks.EmitResult tryEmitValue(T value)// 非抛出版
    public void emitValue(T value, Sinks.EmitFailureHandler handler)// 可重试版
}
// 继承自 Empty：tryEmitEmpty()/tryEmitError()/emitEmpty()/emitError()/currentSubscriberCount()/asMono()
```

最小示例——把一个阻塞计算的结果交给响应式世界：

```java
// reactor-core 3.8.6
Sinks.One<String> sink = Sinks.one();
Mono<String> mono = sink.asMono();

mono.subscribe(v -> System.out.println("收到: " + v));

// 别的线程、别的地方，命令式地完成它
sink.emitValue("结果", Sinks.EmitFailureHandler.FAIL_FAST);
// 输出：收到: 结果
```

`Sinks.One` 语义上是"一次性"的：第二次 `emitValue` 会返回/抛出 `FAIL_TERMINATED`（tryEmitValue 版返回 `EmitResult.FAIL_TERMINATED`，emitValue 版在 FAIL_FAST 下抛 `EmitException`）。它是 `CompletableFuture` 的响应式等价物，但没有内置线程池——**何时算完成完全由你控制**。

### 3.2 Sinks.Empty：只要"结束"信号

不能发数据，只能 `emitEmpty()`（正常结束）或 `emitError(t)`。适合"取消信号""关闭信号"这类只需要到达与否、不携带负载的场景。

```java
Sinks.Empty<Void> shutdown = Sinks.empty();
Mono<Void> shutdownSignal = shutdown.asMono();

shutdownSignal.subscribe(v -> System.out.println("优雅关闭流程启动"));

// 某处触发关闭
shutdown.emitEmpty(Sinks.EmitFailureHandler.FAIL_FAST);
```

一个实证边界顺带记下：`Sinks.Many` 接口上**没有** `tryEmitEmpty()`——"只发完成信号"的 `tryEmitEmpty()`/`emitEmpty()` 长在 `Sinks.Empty` 接口上（`Sinks.One` 继承 `Empty` 再加 `tryEmitValue(T)`）。想在 Many 上"推一个空"是 API 检索时的常见错觉。


## 4. Sinks.Many：主力形态与四种策略

`Sinks.many()` 返回 `ManySpec`，实证签名分三条路线：

```java
public interface ManySpec {
    UnicastSpec        unicast();    // 单订阅者
    MulticastSpec      multicast();  // 多订阅者
    MulticastReplaySpec replay();    // 多订阅者 + 重放历史
}
```

### 4.1 Unicast：只允许一个订阅者

实证签名（`UnicastSpec`）：

```java
Sinks.Many<T> onBackpressureBuffer();                                  // 无界缓冲
Sinks.Many<T> onBackpressureBuffer(Queue<T> queue);                    // 自定义队列
Sinks.Many<T> onBackpressureBuffer(Queue<T> queue, Disposable onCancel);
Sinks.Many<T> onBackpressureError();                                   // 不缓冲，订阅者跟不上直接报错
```

重载参数语义：`Queue<T> queue` 让你自选队列实现——把无界默认换成 `ArrayBlockingQueue` 就在这一步做有界化；`Disposable onCancel` 在订阅被取消时触发（清资源钩子）。`onBackpressureError()` 不缓冲：订阅者没 request 的数据直接让流报错，适合"跟不上就失败"的强一致消费。这一支的整体语义是**单订阅者**（第二个订阅者直接被拒）、自带缓冲且可换自定义队列。

第二个订阅者订阅 `asFlux()` 会立刻收到 `ErrorCallbackNotImplemented` 式的 `IllegalStateException`（"Unicast Sinks allow only a single Subscriber"）。**用途**：把一个回调式 SDK 包装成 Flux 且明确只有一个消费者。

```java
Sinks.Many<String> sdkBridge = Sinks.many().unicast().onBackpressureBuffer();

// 第三方 SDK 的阻塞回调，命令式塞入
someSdk.setMessageListener(msg -> sdkBridge.emitNext(msg,
        Sinks.EmitFailureHandler.FAIL_FAST));

// 唯一消费者
Flux<String> messages = sdkBridge.asFlux();
```

### 4.2 Multicast：多订阅者，三种背压口味

实证签名（`MulticastSpec`）：

```java
Sinks.Many<T> onBackpressureBuffer();                       // 慢订阅者：无限缓冲
Sinks.Many<T> onBackpressureBuffer(int bufferSize);         // 慢订阅者：有界缓冲
Sinks.Many<T> onBackpressureBuffer(int bufferSize, boolean autoCancel);
Sinks.Many<T> directAllOrNothing();   // 只要有任一订阅者跟不上 → 全体收不到该元素
Sinks.Many<T> directBestEffort();     // 跟得上的收，跟不上者静默丢（不报错，仅丢弃）
```

两个容易漏掉的规格细节（sources jar javadoc 实证）：

- **`autoCancel` 参数**：`onBackpressureBuffer(int bufferSize, boolean autoCancel)` 的 `autoCancel` 指**最后一个订阅者取消时，sink 是否随之整体关闭**（不再接受发布）——true = 走光即关；无参重载等价 false = 订阅者走光后 sink 仍存活，可继续 emit 等新订阅者。这与 `replay()` 系列形成对照：replay 系列没有此参数，天然"订阅者走光也不终止"（§7 的一行改版正依赖这个语义）。
- **warm-up 支持**：`onBackpressureBuffer()` 系列**记得住第一个订阅者注册之前的发射**（最多 bufferSize 条）；而 `directAllOrNothing()/directBestEffort()` 没有 warm-up——无订阅者时 emit 直接 `FAIL_ZERO_SUBSCRIBER`（§5.1 表中该结果码只挂在 direct 系列的原因）。

> **★ 一致性核对（实证来源：reactor-core 3.8.6 sources jar `SinksSpecs.java` + /tmp 行为实测）**：上一条 "无参重载等价 false" **不成立**——sources 实证 `multicast().onBackpressureBuffer()` 与 `onBackpressureBuffer(int)` 内部都传 `new SinkManyEmitterProcessor<>(true, ...)`，即无参与 `(int)` 重载等价 **`autoCancel=true`（走光即关）**；行为实测：无参版最后一个订阅者 cancel 后 `tryEmitNext` 返回 `FAIL_CANCELLED`，显式 `onBackpressureBuffer(16, false)` 才返回 `OK`（sink 存活）。要"订阅者走光后还能继续 emit 等新订阅者"，必须**显式** `(n, false)`——无参/单参重载给不了。

三者的决策要点（这是 Sinks 最重要的选型表）：

| 策略 | 慢订阅者的数据 | 是否可能 OOM | 典型场景 |
|---|---|---|---|
| `onBackpressureBuffer()` | 全部缓存，之后加速追 | **会**（无界） | 不可丢的关键事件（订单、审计） |
| `onBackpressureBuffer(n)` | 缓存 n 条，溢出即收到 `FAIL_OVERFLOW` 终止 | 不会 | 有界的内存保护 |
| `directAllOrNothing()` | 一人跟不上 → **所有人**一起丢这条（全场一致失败） | 不会 | 所有端步调必须一致（协同标注、同价行情类） |
| `directBestEffort()` | 跟得上的收，跟不上的**只丢它自己的**，别人照常 | 不会 | token 流、日志推送；**多端直播首选**（慢手机不拖垮 PC/投屏） |

**`bufferSize` 取值估算**（选 `onBackpressureBuffer(n)` 时 n 怎么定）：起点公式 = **峰值发射速率 × 下游可容忍延迟**（如 1000 事件/秒 × 2 秒 = 2000 起步）。过小的症状是 `FAIL_OVERFLOW` 频发（缓冲连正常速率抖动都没扛住）；过大的症状是内存占用抬高 + **延迟被掩盖**——下游慢的问题被大缓冲藏住，故障晚发现。判据：缓冲只该吸收"速率抖动"，不该吸收"持续的速率差"——后者要靠扩容下游或对上游限流解决，加缓冲只是推迟爆炸。

**Agent 流式输出的标准答案**：`Sinks.many().multicast().directBestEffort()`——LLM token 流本身允许丢帧（丢了重问），绝不能为一个慢页面无限堆内存。

读懂选型表后，先用与业务无关的三步把广播机制跑通（可直接贴进任意 main/测试方法观察输出）：

```java
// reactor-core 3.8.6 —— 最小广播：建阀门 → 订阅两次 → 灌帧
Sinks.Many<String> sink = Sinks.many().multicast().directBestEffort();   // ① 造阀门
sink.asFlux().subscribe(v -> System.out.println("A 收到: " + v));        // ② 观众 A 上线
sink.asFlux().subscribe(v -> System.out.println("B 收到: " + v));        // ② 观众 B 上线
sink.tryEmitNext("hello");                                               // ③ 灌一帧：A、B 同时收到
System.out.println(sink.tryEmitNext("world"));                           // 再灌一帧并看结果码：打印 OK
System.out.println(sink.currentSubscriberCount());                       // 在线观众数：打印 2
```

把这个基础案例改两处就能看到失败语义：先 `tryEmitComplete()` 再 `tryEmitNext("x")` 会返回 `FAIL_TERMINATED`；把 `directBestEffort()` 换成 `replay().all()` 再加一个迟到的第三订阅者，它会先收到 hello/world 再接直播——§10.3 的直播间就是这套机制套上 Agent 语境。

### 4.3 Replay：迟到者也能看回放

实证签名（`MulticastReplaySpec`）：

```java
Sinks.Many<T> all();                    // 重放全部历史
Sinks.Many<T> all(int maxSize);         // 全部历史，但最多 maxSize 条
Sinks.Many<T> latest();                 // 只重放最后一条
Sinks.Many<T> latestOrDefault(T value); // 没有历史时重放默认值
Sinks.Many<T> limit(int n);                          // 重放最近 n 条
Sinks.Many<T> limit(Duration ttl);                   // 重放 TTL 内的历史
Sinks.Many<T> limit(Duration ttl, Scheduler clock);
Sinks.Many<T> limit(int n, Duration ttl);            // 数量 + 时间双限
Sinks.Many<T> limit(int n, Duration ttl, Scheduler clock);
```

这一支的语义 = **广播 + 新订阅者先回放历史再接直播**，缓存上限由重载指定。用途：**用户刷新页面后要看到本会话之前的输出**。`replay().limit(100)` 让新订阅者补最近 100 条，之后进入实时流——"历史回放 + 实时追加"一条 API 搞定。

```mermaid
sequenceDiagram
    participant P as 发射端 Sinks.Many
    participant S1 as 订阅者1
    participant S2 as 订阅者2

    P->>S1: t1 emit("A") → 收到 A
    P->>S1: t2 emit("B") → 收到 B
    P->>S1: t3 emit("C") → 收到 C
    S2->>P: t4 订阅（replay().limit(2)）
    P-->>S2: 回放最近 2 条 → S2 收到 B、C
    Note over S1,S2: 此后 S2 与 S1 同步收流
    P->>S1: t5 emit("D")
    P->>S2: t5 emit("D")
    Note over S1,S2: 两边均收到 D
```


## 5. 发射 API 的完整语义：emit vs tryEmit vs EmitResult

`Sinks.Many<T>` 实证签名：

```java
public interface Sinks.Many<T> extends Scannable {
    Sinks.EmitResult tryEmitNext(T t)
    Sinks.EmitResult tryEmitComplete();
    Sinks.EmitResult tryEmitError(Throwable e)
    void emitNext(T t, Sinks.EmitFailureHandler handler)
    void emitComplete(Sinks.EmitFailureHandler handler)
    void emitError(Throwable e, Sinks.EmitFailureHandler handler)
    int  currentSubscriberCount();
    Flux<T> asFlux();
}
```

两套发射方式的关系：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    E["emitNext(t, handler)"] -->|"内部循环调用"| T["tryEmitNext(t)"]
    T --> R{"EmitResult"}
    R -->|OK| OK["成功，返回"]
    R -->|失败| H["交给 handler.onEmitFailure(signal, result)"]
    H -->|"返回 true"| T
    H -->|"返回 false"| X["抛出 EmissionException"]
```

### 5.1 EmitResult 六种取值（实证枚举）

| EmitResult | 含义 | 常见诱因 | 处理建议 |
|---|---|---|---|
| `OK` | 发射成功 | — | — |
| `FAIL_OVERFLOW` | 缓冲满/背压拒绝 | `onBackpressureBuffer(n)` 撑爆；direct 系列订阅者跟不上 | 降级、丢弃或告警，**不要无限重试** |
| `FAIL_TERMINATED` | 流已 complete/error | 完成后又 emit；One 重复 emitValue | 多为 bug，检查生命周期 |
| `FAIL_CANCELLED` | 所有订阅者已取消 | SSE 客户端断开后继续 emit | 正常现象，可安全忽略（页面关了就别推了） |
| `FAIL_NON_SERIALIZED` | 并发调用未串行化 | 两个线程同时 emit 到"安全版" sink | 用 `unsafe()` + 自己加锁，或回环重试（见 §6） |
| `FAIL_ZERO_SUBSCRIBER` | direct 系列且当前无订阅者 | 无人监听时 emit | 视业务：可忽略或先缓存 |

`EmitResult` 除这六个枚举常量外还有四个实证成员：`isSuccess()` / `isFailure()` / `orThrow()` / `orThrowWithCause(Throwable)`——后两个把"判码-抛错"一步做掉（§7 实战用的正是 `isFailure()` + `orThrow()` 组合），逐个判断的场景可直接用。

**为什么 FAIL_NON_SERIALIZED 会出现在"线程安全版"上？** `Sinks.many()` 的"安全"指的是**多线程 emit 时用 CAS 忙等保证串行**，忙等失败即返回 `FAIL_NON_SERIALIZED`——官方期望你配合 `busyLooping` 处理器重试。`EmitFailureHandler` 实证签名：

```java
public interface Sinks.EmitFailureHandler {
    public static final Sinks.EmitFailureHandler FAIL_FAST;      // 失败立刻抛 EmissionException
    public static Sinks.EmitFailureHandler busyLooping(Duration timeout)// 忙等重试直至超时
    public boolean onEmitFailure(SignalType signal, EmitResult result)// 自定义：返回 true 继续重试
}
```

两个现成实现的真身（sources jar 实证）：`FAIL_FAST` 就是 `(signalType, emission) -> false`——任何失败立即返回不重试，触发 `emit*` 抛 `EmissionException`；`busyLooping(Duration)` 则对 `FAIL_NON_SERIALIZED` 忙等重试到截止时间。

推荐的自定义 handler（重试可恢复错误、放弃永久错误）：

```java
// reactor-core 3.8.6
Sinks.EmitFailureHandler handler = (signal, result) ->
        result == Sinks.EmitResult.FAIL_NON_SERIALIZED;  // 仅对并发冲突重试
// FAIL_TERMINATED / FAIL_OVERFLOW / FAIL_CANCELLED 直接放弃 → 抛 EmissionException
```

### 5.2 emit 三件套的选择口诀

- **tryEmitXxx**：想要返回值自己分支处理（函数式风格，无异常控制流）
- **emitXxx + FAIL_FAST**：确定不会失败，失败即 bug（快速失败最干净）
- **emitXxx + busyLooping / 自定义 handler**：高并发 emit 场景（多线程回调源）

两条配套纪律：**大多数业务场景用 `emitNext + FAIL_FAST`**——失败可见好过静默吞；反过来，`tryEmit*` 的返回码**要么逐个判断、要么换 `emit*(handler)`**——拿回来不看的 tryEmit 等于把失败埋雷。只在"失败是正常业务分支"（如直播对零观众推帧）时才用 tryEmit 逐个判断。


## 6. 多线程发射：安全版 vs unsafe()

`Sinks.unsafe()` 返回的 spec 与 `many()` 相同，但**跳过并发防护**。选择依据：

| 场景 | 选择 |
|---|---|
| 多线程回调源（SDK 回调来自线程池、多个生产者） | `Sinks.many()`（安全版）+ `busyLooping` 或自定义重试 handler |
| 单线程或已有外部串行保证（如自己加锁、单 EventLoop 内） | `Sinks.unsafe()`（省去 CAS 开销，吞吐更高） |
| 并发调用 unsafe 版 | **未定义行为**：数据交错、`IllegalStateException`，绝对禁止 |

> **★ 一致性核对（实证来源：reactor-core 3.8.6 javap + /tmp 行为实测）**：上文"`unsafe()` 返回的 spec 与 `many()` 相同"按 javap 精确化——`Sinks.unsafe()` 返回的是 **`Sinks.RootSpec`**（四方法：`empty()`/`one()`/`many()`/`manyWithUpstream()`），比 `Sinks.many()` 直接返回的 `ManySpec`（unicast/multicast/replay 三方法）**高一层且多出 `manyWithUpstream()`**（javap：返回 `Sinks.ManyWithUpstream<T> extends Sinks.Many<T>`，新增 `Disposable subscribeTo(Publisher<? extends T>)`——一行把上游 Publisher 接进 sink 的"带上游"unsafe 多播形态，普通 `many()` 路线没有）。unsafe 造 Many 的完整链是 `Sinks.unsafe().many().multicast()...`，本表内"并发调用未定义行为"的结论不变；行为实测补一条：`unsafe().many().multicast().directBestEffort()` 双线程各 20 万次并发 emit **全程零异常**——违约是静默的（两条线程的 onNext 交错送达订阅者，Reactive Streams 规则 1.3 被无声打破），"绝对禁止"反而更要紧：你连报错都收不到。

一个常见误区：`Flux.create` 也可以多线程发射且从不报 `FAIL_NON_SERIALIZED`——因为它是冷流，每个订阅者对应独立发射上下文；代价是你无法把"同一份数据"广播给多个订阅者。**广播需求一旦出现，就该从 create 迁移到 Sinks。**


## 7. 实战：Agent 进度推送 + 多页面共享 LLM 流

把前面全部知识串成一个企业级最小实现：**后台 Agent 任务逐步上报进度，任意数量的 SSE 页面实时观看**。

```java
// Spring Boot 4.1.0 + Spring AI 2.0.0 + reactor-core 3.8.6
package demo.demo01.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;

@RestController
class AgentProgressController {

    // 多订阅者 + 慢页面丢帧不堆内存（directBestEffort）
    private final Sinks.Many<String> progress =
            Sinks.many().multicast().directBestEffort();

    // 重试策略：只重试并发冲突，其余失败快速抛出
    private final Sinks.EmitFailureHandler retryOnRace =
            (signal, result) -> result == Sinks.EmitResult.FAIL_NON_SERIALIZED;

    // 页面 A、页面 B、第 N 个页面都订阅这条流
    @GetMapping(value = "/agent/progress", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<String> watch() {
        return progress.asFlux();
    }

    // 触发一次任务（演示用；生产中由任务调度器触发）
    @PostMapping("/agent/run")
    Flux<String> run() {
        return Flux.range(1, 5)
                .delayElements(Duration.ofSeconds(1))               // 模拟每步耗时
                // 阻塞/耗时逻辑隔离到 boundedElastic，不占 EventLoop
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(step -> {
                    Sinks.EmitResult r = progress.tryEmitNext(
                            "step " + step + "/5 done");
                    if (r.isFailure() && r != Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER
                                      && r != Sinks.EmitResult.FAIL_CANCELLED) {
                        r.orThrow();   // EmitResult 实证方法：失败即抛 EmissionException
                    }
                    // ZERO_SUBSCRIBER / CANCELLED：没人看就没人看，不算错误
                })
                .doOnComplete(() -> progress.tryEmitComplete())
                .map(i -> "task step " + i + " executed");
    }
}
```

验证（开两个终端模拟两个页面）：

```bash
# 终端1、终端2 都先挂上 SSE
curl -N http://localhost:8080/agent/progress
# 终端3：触发任务
curl -X POST http://localhost:8080/agent/run
# 终端1、2 同时看到 step 1/5 done ... step 5/5 done
```

若把需求改成"**中途打开页面也要看到之前进度**"，只改一行：

```java
private final Sinks.Many<String> progress =
        Sinks.many().replay().limit(10);   // 实证 API：MulticastReplaySpec.limit(int)
```

（`replay()` 系列返回的 spec 实证只有 `all()/latest()/limit()` 等方法——replay 系列本身就是"订阅者走光也不自动终止"的语义，无需也无 `autoCancel` 参数，对照 §4.2 的 `autoCancel` 规格。）

若改成"**LLM token 流共享**"：把 `tryEmitNext("step...")` 换成消费 `chatClient.prompt().stream()` 的每个 token 即可——生产者是 Flux 消费循环（天然串行），可以用 `Sinks.unsafe().multicast().directBestEffort()` 拿更高吞吐。

### 7.1 每请求一个 sink vs 全局单 sink

上例是**全局单 sink**（广播给所有人，适合演示/公告类）。企业级更常见的是**每会话一个 sink，用 Map 管理**：

```java
// 会话 -> 该会话的 token 流；读多写少，ConcurrentHashMap 足够
java.util.Map<String, Sinks.Many<String>> sessionSinks = new java.util.concurrent.ConcurrentHashMap<>();

Sinks.Many<String> sinkFor(String sessionId) {
    return sessionSinks.computeIfAbsent(sessionId,
            id -> Sinks.many().multicast().directBestEffort());
}
// 会话结束清理（SSE onDispose 回调里 remove）：
// subscription dispose 时 sessionSinks.remove(sessionId)
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    L["LLM 网关<br/>stream() token 循环"] -->|"tryEmitNext(token, u1)"| M["sessionSinks<br/>ConcurrentHashMap 路由"]
    L -->|"tryEmitNext(token, u2)"| M
    M -->|"u1 的 sink.asFlux()"| S1["页面 A<br/>sessionId=u1"]
    M -->|"u1 的 sink.asFlux()"| S2["页面 B<br/>u1（同会话共享）"]
    M -->|"u2 的 sink.asFlux()"| S3["页面 C<br/>u2（隔离）"]
    style M fill:#fff9c4
```

读图要点：路由的全部秘密在 Map 的 key——**同 sessionId 的页面拿到同一个 sink**（A、B 共享 u1 的流），**不同 sessionId 拿到不同 sink**（C 与 u1 互不可见）。生产侧只管"按 sessionId 灌"，消费侧只管"按 sessionId 订阅"，广播与隔离都由这一个数据结构承载。

这正是"多页面流式响应"企业级要求的最小内核。「跨页面/断线重连的完整方案？→ [教程 03-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]（§10.3 末的分工铁律是它的引子）」


## 8. 动手前自查与常见陷阱

### 8.1 动手前先过这六问

**Sink 是"逃生口"不是"常规武器"**——每一段 Sink 代码都是一个"声明式链条上的手工接口"，能不用就不用。写之前过一遍：

| # | 检查项 | 通过标准 |
|---|--------|---------|
| 1 | 数据源真的不自流吗？ | ChatClient/WebClient/R2DBC 的流直接用，**别包一层 Sink 画蛇添足** |
| 2 | 真的需要一对多吗？ | 单接收者用 FluxSink 就够；引 Sinks.Many 是为广播语义，不是"看起来高级" |
| 3 | 推送失败的语义想清楚了吗？ | 丢帧可接受（进度）/ 必须失败可见（内容帧）——决定用哪个 emit API 与背压策略 |
| 4 | 取消语义定义了吗？ | 前端断开 = 停任务还是只断推送？挂不挂 onCancel 是两个不同的产品行为（§10.2.4） |
| 5 | 写入端会不会被多线程并发调？ | 会 → 用 `Flux.create`（内部串行化）或 `Sinks.many().multicast()`（safe 版）；明确单线程才用 push/unsafe |
| 6 | 数据的生命周期超过本进程吗？ | 超过（断线补发/跨实例/重启恢复）→ Sink 帮不了你，真相要落外部日志（§10.3 末的分工铁律、教程 08 篇） |

六问全过，才动手写 Sink 代码。

### 8.2 常见陷阱（按翻车频率排序）

1. **先 emit 后订阅（非 replay），数据凭空消失。** multicast 的 sink 是热的，没有订阅者时 emit 的数据（directBestEffort 下）直接丢弃且返回 `FAIL_ZERO_SUBSCRIBER`。需要"后到者补看"就必须用 `replay()`。
2. **把 `Sinks.One` 当 `Many` 反复 emit。** 第二次必然 `FAIL_TERMINATED`。单值语义用 One，多值用 Many，别混。
3. **无界 `onBackpressureBuffer()` 打爆内存。** 生产慢、消费更慢时无界缓冲线性增长，最终 OOM。token/日志类一律 directBestEffort；关键事件用有界缓冲并处理 `FAIL_OVERFLOW`。
4. **忽略 `FAIL_CANCELLED` 导致刷异常日志。** 页面一关，订阅取消，之后每个 emit 都失败——这是正常生命周期，应在 handler 中静默放过。
5. **高并发 emit 用 FAIL_FAST。** 多线程生产者场景下偶发 `FAIL_NON_SERIALIZED` 直接抛 `EmissionException`。改用 `busyLooping(Duration.ofSeconds(1))` 或自定义只重试 NON_SERIALIZED 的 handler。
6. **在 EventLoop 里 emit 触发昂贵下游。** emit 本身极轻，但它同步触发订阅者管道；若订阅管道里有重逻辑，用 `publishOn(boundedElastic)` 隔离，避免拖慢 emit 线程。
7. **用 `Flux.create` 想做广播。** create 是冷流：N 个订阅者 = lambda 执行 N 次 = 生产 N 份。广播需求请直接上 Sinks。
8. **写 `Flux.create` 前没回答"前端断开时，上游该死还是该活"。** 挂不挂 `onCancel` 是产品决策不是技术细节：该停的没停（模型继续烧钱）、该跑完的被掐（结果丢失），两种翻车都源于这一个决定没做（§10.2.4）。

### 8.3 上线前自查十问

| # | 自查项 | 不合格的后果 |
|---|--------|-------------|
| 1 | 数据源真的需要 Sink 吗 | 声明式可达却包了 Sink = 多余脱钩点（新泄漏面） |
| 2 | 每个 Disposable 都有去处吗 | 无主订阅 = 资源泄漏 + 断开后任务烧钱 |
| 3 | 取消语义定了吗（onCancel 挂不挂） | 产品行为不明：该停的没停 / 该跑完的被掐 |
| 4 | 背压策略与下游特征匹配吗 | 无界 BUFFER → OOM；LATEST 用在要全量的场景 → 丢内容帧 |
| 5 | tryEmit 的结果码都处理了吗 | 静默失败埋雷 |
| 6 | Sinks 终止后的复用路径堵了吗 | FAIL_TERMINATED 运行时炸（清房/重建，§10.3 直播间） |
| 7 | 写入端的多线程来源理清了吗 | FAIL_NON_SERIALIZED 或竞态（create/safe 版兜底） |
| 8 | 帧先落地再扇出了吗 | 只 Sink 不落地 → 断线/重启内容蒸发（§10.3 末） |
| 9 | 零订阅者/弱端拒收是正常分支吗 | 把直播语义当故障告警（噪音） |
| 10 | Sink 里没有阻塞调用吧 | EventLoop 被卡 = 本线程全部请求排队 |


## 9. 总结

- Sinks 解决的是**命令式 → 响应式的数据入口**问题：任何线程、任何回调，一行 `emitNext` 就能进入响应式世界
- 四形态速记：`Empty`=只要结束信号，`One`=单值一次性，`Many`=多值主力，`unsafe()`=去掉并发防护的性能版
- Many 三策略速记：`unicast` 单订阅者桥接 SDK；`multicast` 多订阅者（背压口味四选一，Agent token 流选 `directBestEffort`）；`replay` 给迟到者补历史
- 发射 API 速记：`tryEmit` 拿 `EmitResult` 自己处理；`emit` + `FAIL_FAST` 快速失败；并发生产者配 `busyLooping` 或只重试 `FAIL_NON_SERIALIZED`
- 六种 EmitResult 中，`ZERO_SUBSCRIBER` 与 `CANCELLED` 是正常生命周期，`OVERFLOW`/`TERMINATED` 是设计问题，`NON_SERIALIZED` 是并发提示
- 企业级落点：每会话一个 `multicast().directBestEffort()` sink + `ConcurrentHashMap` 路由 = 多页面共享 LLM 流的最小内核
- Sink 是"逃生口"不是"常规武器"：动手前过六问（§8.1）、上线前过十问（§8.3）；数据生命周期超过本进程的，Sink 帮不了你


## 10. 进阶篇

> **读法导览**：§9 已给出入门速记总结——赶进度的读者到此即可；从本节起是进阶增补（Sinks 家族对比、FluxSink 连接级语义、多端广播与 replay 回放），做流式基础设施时再回来细读。

### 10.1 Sinks vs Flux.create vs Flux.push：一次说清

三者都能"命令式塞数据"，但语义截然不同：

| 维度 | `Flux.create` | `Flux.push` | `Sinks.Many` |
|---|---|---|---|
| 冷/热 | **冷**：每个订阅者重新执行 lambda | 冷 | **热**：数据与订阅解耦 |
| 多订阅者 | N 订阅 = N 次生产（重复副作用） | 同左 | N 订阅共享同一数据流 |
| 多线程 emit | 允许（内部有串行化保护） | **不允许**（单线程假设） | 安全版允许 / unsafe 需自证串行 |
| 订阅后才 emit | lambda 只在订阅时执行 | 同左 | 随时 emit，无订阅者时按策略处理 |
| 广播能力 | 无（除非算子转热） | 无 | multicast/replay 原生支持 |

`FluxSink` 与 `Sinks.Many` 的本质区别一句话：**FluxSink 是"把写入端给你"**（create 的 lambda 里你拿住它），**Sinks.Many 是"造一个可共享的阀门"**（存在字段里，任何代码任何时机调 emitNext）。

**决策口诀**：副作用只能发生一次（如真正调 LLM）→ `create/push` + `share()/cache()`；多个生产入口、多个消费者、生命周期跨请求 → Sinks。

### 10.2 FluxSink：一对一写入端与取消语义

§10.1 对比表里 `Flux.create`/`Flux.push` 两列的写入端就是本节的主角 **FluxSink**——reactor-core 的"一对一"写入端。两个场景实战：① 用户中途关页面，把还在烧钱的模型调用停掉（反向控制）；② 长任务进度推给前端（外部线程灌数据）。

> **口径说明**：本节实操沿一个独立的最小工程形态（包根 `demo.test20`、端口 8081、pom = `spring-boot-starter-webflux` + `spring-ai-starter-model-openai`，yaml 配 `spring.ai.openai.base-url: https://api.deepseek.com`、`api-key: ${MODEL_API_KEY}`、`chat.model: deepseek-chat`）——与前文示例的 `demo.demo01` 包不同源，不影响照抄：读者抄的是类与逻辑，包名与路由前缀按自己工程调整。

#### 10.2.1 先立标杆：推一条 AI 回答不需要 Sink

最常见的误区是"流式 = 要用 Sink"。先看你已经会写的标准形态，作为本节的对照基线：

```java
// demo/test20/controller/ChatController.java —— 不用 Sink 的标准形态
package demo.test20.controller;

// 只 import 场景用到的两族类：AI 客户端 + Web 层注解，别的不碰
import org.springframework.ai.chat.client.ChatClient;
        // Spring AI 2.0 的流式入口（ChatClient）与 Web 层注解——只 import 用得上的
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
public class ChatController {

    private final ChatClient chatClient;

    public ChatController(ChatClient.Builder builder) {
        // Builder 由 Spring AI 自动装配（OpenAI 兼容端点），build 出线程安全的 ChatClient
        this.chatClient = builder.build();
    }

    /** 流式回答：ChatClient 的 Flux 直接作为 SSE 响应体——零 Sink、零多余机制。 */
    @GetMapping(value = "/test20/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String message) {
        // 全链声明式：订阅（SSE 连接建立）触发模型调用，取消（断开）自动向上传播
        // 前端断开 = WebFlux 取消整条链 = 模型调用停止——自动取消传播在无脱钩时是完好的
        return chatClient.prompt()
                .user(message)
                .stream()
                .content()          // Flux<String>：模型逐 token 吐出的增量文本
                .doOnNext(System.out::println);
    }
}
```

**为什么不需要**：§1 的三个"恰好"全成立（数据源自流、单接收者、生命周期同步）——声明式链全覆盖，且前端断开时 WebFlux 会自动取消整条链（取消传播内建）。**FluxSink 出场的时机是：链上出现了"手工接口"**——你要接住外部事件、或让链外的代码往里灌数据。下面两节就是。

#### 10.2.2 场景一：用户关页面 → 停掉模型调用（反向控制，省真金白银）

**问题**：模型流式回答到一半，用户关了页面。如果这条链的取消传播是完好的，WebFlux 断开连接会自动 cancel 上游（模型调用停止）。**但当链中间有任何"脱钩"环节**——你自己 `subscribe()` 拆链、转发进缓存、跨线程接力——取消就传不过去了，模型继续吐字 = 继续**按 token 计费**，产出无人消费。

**FluxSink 的解法**：`Flux.create` 把写入端交给你的代码——你亲手把模型流接进写入端，同时拿到 `Disposable`（模型订阅的取消句柄）和 `sink.onCancel`（前端断开的回调挂钩），把两边**焊在一起**。

javap 实证（reactor-core 3.8.6）：

```java
// Flux.create(Consumer<? super FluxSink<T>>)                       ← 入口：写入端交给你的代码
// Flux.create(Consumer, FluxSink.OverflowStrategy)                 ← 带背压策略
// Flux.push(Consumer[, OverflowStrategy])                          ← 单线程产数版（省串行化开销）
// FluxSink<T> 实证成员：
//   FluxSink<T> next(T) / void complete() / void error(Throwable)  ← 写入端三件套
//   boolean isCancelled()            ← 下游已断开（SSE 客户端关页面）
//   FluxSink<T> onCancel(Disposable) ← 下游"取消"时触发的挂钩（挂 dispose 句柄）
//   FluxSink<T> onDispose(Disposable) ← 终止（取消/完成/出错）时回调（清资源）
//   long requestedFromDownstream()   ← 下游还要多少（背压感知）
```

```java
// demo/test20/controller/ChatCancellableController.java —— 可中断的 AI 流式回答
package demo.test20.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.Disposable;    // ★ 注意包位置：在 reactor.core 根包，不在 publisher 子包
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

@RestController
public class ChatCancellableController {

    private final ChatClient chatClient;

    public ChatCancellableController(ChatClient.Builder builder) {
        // Builder 由 Spring AI 自动装配：连接池/鉴权全在 yaml，这里只 build 出线程安全的客户端
        // 与 §10.2.1 标杆唯一的区别在方法体——本类存在意义就是那个"手工焊点"（见 chat 方法）
        this.chatClient = builder.build();
    }

    /**
     * 可中断版：前端断开 → onCancel 触发 → dispose 模型订阅 → 上游停止产出（停止烧钱）。
     * 适用场景：链上存在脱钩环节（如同时落库、转发缓存），自动取消传播不可靠时的手工焊点。
     */
    @GetMapping(value = "/test20/chat-cancel", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String message) {
        return Flux.create(sink -> {
            // 亲手订阅模型流（脱钩动作本身）：拿到取消句柄 Disposable，逐帧灌进写入端
            Disposable modelSub = chatClient.prompt()
                    .user(message)
                    .stream()
                    .content()
                    .subscribe(
                            sink::next,        // 模型每吐一帧 → 写入端推给前端
                            sink::error,       // 模型出错 → 原样传给前端（错误不吞）
                            sink::complete);   // 模型答完 → 前端流正常收尾
            // 焊点：前端断开（onCancel）→ dispose 模型订阅——把"外部事件"翻译成"上游取消"
            // 这一行就是 §10.2.1 标杆里"自动取消传播"的手工等价物：链脱钩后要靠它重新接上
            sink.onCancel(modelSub::dispose);
        }, FluxSink.OverflowStrategy.BUFFER);  // 前端消费慢时缓冲；本场景帧小量少，BUFFER 安全
    }
}
```

> **⚠ 实证警示（常见坑）**：这个类最常见的照抄错误是把 import 写成 `reactor.core.publisher.Disposable`——照抄编译不过。本地仓库实证（reactor-core 3.8.6 `jar tf` 确认）：`Disposable` 的唯一真实位置是 **`reactor.core.Disposable`**（接口，成员 `dispose()` / `isDisposed()`），`reactor.core.publisher` 包下不存在此类。上面代码已用正确 import——首次手写时 IDE 自动补全很容易补到 publisher 子包去，报"找不到符号"时先查这里。

**为什么这里是 `create` 不是 `push`**：`create` 允许多线程并发调写入端（内部做串行化，模型回调线程/WebFlux 线程都可能触达）；`push` 声明"只有一个线程产数"更轻量，但你的 subscribe 回调来自 reactor 的调度体系，**拿不准线程归属时一律 `create`**（安全优先）。

**验证**（观察日志烧钱停止）：

```bash
curl -N "localhost:8081/test20/chat-cancel?message=写一篇长文" --max-time 3
# --max-time 3：3 秒后 curl 主动断开（模拟用户关页面）
# 应用日志：3 秒后 doOnNext/subscribe 的 next 不再打印——模型订阅已被 dispose（钱停了）
```

失败排查：断开后日志还在吐 token → `onCancel` 挂钩漏挂（Disposable 没接住，取消无人执行）；`Disposable` 泄漏告警 → subscribe 返回值既没存也没挂（这是 Sink 场景最常见的资源泄漏）。

**OverflowStrategy 五档**（下游消费不过来时怎么办，javap 实证枚举 `FluxSink.OverflowStrategy`）：

| 策略 | 行为 | 你的场景对应 |
|------|------|-------------|
| `BUFFER`（默认） | 无界缓存 | 聊天回答（帧小量少）安全；**长输出慎用**（无界 = 潜在 OOM） |
| `ERROR` | 抛 `OverflowException` | 一帧都不能丢 → 宁可整场失败 |
| `DROP` | 丢新帧 | 进度条类（丢几帧无所谓） |
| `LATEST` | 只留最新一帧 | 进度百分比（只要最新值）→ §10.2.3 场景用它 |
| `IGNORE` | 不处理继续推 | 不推荐（等于赌下游永不慢） |

#### 10.2.3 场景二：长任务进度推送（后台线程灌数据，取消语义自己定）

**问题**：Agent 跑长任务（多轮工具调用/批量文档分析），前端要进度条。任务在后台线程推进，进度帧在**任意时机**产生——数据源不自流、时机不受链控制。同时这里引出第二个设计决策：**前端断开，任务要不要跟着停？**（进度流断了，但后台分析也许还该跑完存库。）FluxSink 把这个选择权显式交给你：挂不挂 `onCancel` 就是两种不同的产品行为。

```java
// demo/test20/controller/TaskProgressController.java —— 长任务进度流
package demo.test20.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

@RestController
public class TaskProgressController {

    /** 长任务进度流：任务在 boundedElastic 推进，进度帧经 sink 灌给 SSE。 */
    @GetMapping(value = "/test20/task-progress", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> progress() {
        // 场景契约先说清：前端断开 = 任务照跑（结果会落库），断的只是"看"的那条流——
        // 所以这里刻意不挂 onCancel（要"断开即取消"照 §10.2.2 的焊点模式挂上即可）
        return Flux.create(sink -> {
            // 任务调度到 boundedElastic（模拟阻塞型后台工作：工具调用/文档解析都属此类）——
            // EventLoop 上绝不跑阻塞活，调度出去是为了不卡其他请求
            Schedulers.boundedElastic().schedule(() -> {
                try {
                    for (int step = 1; step <= 5; step++) {
                        Thread.sleep(500);                       // 模拟每步真实耗时
                        sink.next("step " + step + "/5");        // 任意时机灌帧——这就是"外部插入口"
                    }
                    sink.complete();                             // 任务跑完 → 前端流收尾
                } catch (InterruptedException e) {
                    // 中断必须复位标志位（线程池礼仪），再把异常翻译给前端流（不静默）
                    Thread.currentThread().interrupt();
                    sink.error(e);
                }
            });
            // 刻意不挂 onCancel：前端断开任务照跑（进度没人看而已，结果会落库）——
            // 若要"断开即取消任务"，把任务包成 Disposable 照 §10.2.2 的 onCancel(modelSub::dispose) 挂上
        }, FluxSink.OverflowStrategy.LATEST);  // 进度条只要"现在到哪了"：积压旧进度无意义，LATEST 最合适
    }
}
```

**验证**：

```bash
curl -N "localhost:8081/test20/task-progress"
# 预期输出：step 1/5 → step 5/5 逐条推出，最后流结束（间隔约 0.5s/条）

curl -N "localhost:8081/test20/task-progress" --max-time 1
# 1 秒断开再立刻重连一条新的：新连接从头 step 1 开始（每次请求是独立任务实例）
```

失败排查：进度条卡住不更新 → 后台线程抛异常被吞（schedule 里的 try-catch 缺了，`sink.error` 没人调）；EventLoop 警告 block → 任务没调度到 boundedElastic、直接在 create 的 lambda 里干了阻塞活；断开后任务还在跑（本节语义下这是**正常的**——取消语义由你定）。

#### 10.2.4 取消语义：挂不挂 onCancel 是产品决策，不是技术细节

Sink 链路里有两个方向的数据流，取消是**反向**的那个：前端断开（外部事件）→ 沿链往上游传播。`FluxSink` 给你的挂钩决定了这个反向传播通不通：

| 挂法 | 前端断开时的行为 | 你的场景对应 |
|------|----------------|-------------|
| 不挂任何 onCancel | 模型流/后台任务**继续跑**（产出被丢弃或进缓冲） | 长任务要跑完落库——断的只是进度流 |
| `sink.onCancel(taskSub::dispose)` | 任务/模型订阅被掐断 | 流式回答省 token 钱——没人看就别烧 |
| `sink.onDispose(...)` | 终止（取消/完成/出错都算）时清理资源 | 摘连接注册表、关文件句柄 |

**纪律三条**：① 写 `Flux.create` 前先回答"前端断开时，上游该死还是该活"——答案不同，代码差一个挂钩；② 凡 `subscribe()` 出来的 `Disposable` 必须有去处（存起来供取消，或挂上 onCancel）——**无主的 Disposable 是 Sink 场景第一大资源泄漏**；③ `onDispose` 是清理的兜底位置（取消/完成/出错都触发），比 `onCancel` 覆盖面广。

```java
// 取消语义的三种落法（javap 实证成员：onCancel(Disposable) / onDispose(Disposable) / isCancelled()）
Flux.<String>create(sink -> {
    Disposable task = doTaskAsync(chunk -> sink.next(chunk));   // 后台任务产帧（示意方法）
    sink.onCancel(task::dispose);     // 选择 A：断开 = 任务死（流式回答省钱）
    // sink.onDispose(() -> registry.remove(sink));   // 选择 B 的叠加：无论如何终止都清注册表
    // 不挂 = 选择 C：断开 = 任务活（跑完落库）
});
```

#### 10.2.5 背压全景：一张表选对策略（FluxSink 与 Sinks.Many 对照）

背压 = 下游消费速度跟不上上游产出时的对策。两个家族的参数不同但思路同构，收成一张全景表（与 §4.2 选型表、§10.2.2 五档表互为索引）：

| 下游特征 | FluxSink（一对一） | Sinks.Many（一对多） | 你的场景 |
|---------|-------------------|---------------------|---------|
| 全都要，能等 | `BUFFER`（默认，**无界慎用**） | `multicast().onBackpressureBuffer()`；接得住就 `(n, false)` 要"有界且走光不关"（注意 `n` 是预取批次不是硬上限，见本表下方警示） | 聊天回答（帧小量少） |
| 一帧都不能丢 | `ERROR`（宁可失败） | `directAllOrNothing()` | 协同场景全员一致 |
| 只要最新值 | `LATEST` | `replay().latest()` | 进度百分比 |
| 丢几帧无所谓 | `DROP` | `directBestEffort()`（弱端只丢自己） | 进度条 / 多端直播 |
| 看历史也算数 | ——（无回放能力） | `replay().all()/limit(n)` | 半路加入补看 |

**两条硬纪律**：① **BUFFER 默认值不是安全默认值**——聊天回答这种"帧小、总量有界（一次回答几百帧封顶）"的场景才安全；长直播/无界输出接 BUFFER 就是定时 OOM；② **多端场景永远想一遍"最慢的端拖不拖别人"**——`directBestEffort` 让慢端只丢自己的帧，这是多端直播的默认选择；选了 `directAllOrNothing` 就等于把全场可用性押在最弱的一端上。

**⚠️ `multicast().onBackpressureBuffer(int)` 那个 `n` 不是"最多暂存 n 条"的硬上限**（reactor-core 3.8.6 sources + /tmp 实跑取证）：它是预取批次（`Queues.get(prefetch)`）。消费者跟得上时灌 10 万条一条不丢、一次不溢出；跟不上时第 18 条就开始 `tryEmitNext → FAIL_OVERFLOW`，**且不回调、不丢最老**——`multicast` 家族根本没有 `(int, Consumer, BufferOverflowStrategy)` 重载（那是 `Flux` 操作符）。想要"满后丢最老 + 丢弃计数"，挂到 `asFlux()` 之后用 `Flux.onBackpressureBuffer(n, cb, DROP_OLDEST)`；想要"订阅者走光也不关阀门"，显式写 `(n, false)`（见 §4.2 一致性核对）。完整落法样板 = [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §7.2 场景二]。

#### 10.2.6 FluxSink 适用与不适用

**FluxSink 适用**：外部事件接进管道（断开通知/回调/后台线程产数）、需要**手工控制取消传播**的链路、一对一连接级推送。
**FluxSink 不适用**：数据源自流且链无脱钩（§10.2.1 直达就好，包 Sink 是画蛇添足）；一份数据多个接收者（那是 Sinks.Many 的活，§10.3）；需要回放历史/跨进程（内存级机制做不到）。

### 10.3 桥接 Spring AI stream：每会话流与每轮直播间

把 §7 的会话路由升级为"LLM 网关侧生产、SSE 侧消费"的完整双向闭环。本节给两种生产形态：**形态一：每会话一个流**（长会话，多页面共享同一条 token 流）；**形态二：每轮一个直播间**（一场提问多端同看，答完清房）。

**形态一：每会话一个 sink**——工程口径即 §10.2 开头的说明（`demo.demo01` 包示例如下，可直接对照）：

```java
// Spring Boot 4.1.0 + Spring AI 2.0.0 + reactor-core 3.8.6
package demo.demo01.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class SessionStreamService {

    private final ChatClient chatClient;

    // 会话 -> token 流出口
    private final Map<String, Sinks.Many<String>> sinks = new ConcurrentHashMap<>();

    public SessionStreamService(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    /** SSE 消费端：页面挂上就拿到该会话的流（订阅与生产完全解耦） */
    public Flux<String> streamOf(String sessionId) {
        return sink(sessionId).asFlux();
    }

    /** LLM 生产端：把模型输出逐 token 灌进会话 sink */
    public void generate(String sessionId, String question) {
        chatClient.prompt().user(question)
                .stream()
                .chatResponse()
                .map(r -> r.getResult().getOutput().getText())
                // token 可能为 null（如结束帧），过滤掉
                .flatMap(t -> t == null ? Flux.empty() : Flux.just(t))
                .subscribe(
                        token -> sink(sessionId).tryEmitNext(token),
                        err   -> sink(sessionId).tryEmitError(err),
                        ()    -> sink(sessionId).tryEmitComplete());
    }

    /** 会话结束（SSE onDispose 回调触发）：complete + 摘除，防止 Map 泄漏 */
    public void close(String sessionId) {
        Sinks.Many<String> s = sinks.remove(sessionId);
        if (s != null) s.tryEmitComplete();
    }

    private Sinks.Many<String> sink(String sessionId) {
        return sinks.computeIfAbsent(sessionId,
                id -> Sinks.many().multicast().directBestEffort());
    }
}
```

```java
@RestController
class SessionSseController {

    private final SessionStreamService service;

    SessionSseController(SessionStreamService service) { this.service = service; }

    @GetMapping(value = "/session/{id}/stream", produces = "text/event-stream")
    Flux<String> watch(@PathVariable String id) {
        return service.streamOf(id)
                // 页面断开时清理会话 sink——防止 ConcurrentHashMap 无限增长
                .doOnCancel(() -> service.close(id));
    }

    @PostMapping("/session/{id}/ask")
    Mono<Void> ask(@PathVariable String id, @RequestBody String q) {
        return Mono.fromRunnable(() -> service.generate(id, q));
    }
}
```

要点逐条对应前文知识点：`directBestEffort`（§4.2）应对慢页面；`tryEmitNext`（§5.1）零异常控制流；`doOnCancel + remove`（§8 陷阱 4/内存泄漏）处理页面关闭。这就是"多页面流式响应"企业级要求的可运行最小内核——**生产在 POST 触发，消费在 GET 挂载，两条时间线通过 Sinks 解耦**：

```mermaid
sequenceDiagram
    participant P as 前端页面
    participant C as Controller
    participant S as SessionStreamService
    participant L as LLM(DeepSeek)
    P->>C: GET /session/u1/stream
    C->>S: streamOf(u1)
    S-->>P: 挂上 u1 的 sink.asFlux()（SSE）
    P->>C: POST /session/u1/ask
    C->>S: generate(u1, q)
    S->>L: stream() 发起推理
    loop 每个生成 token
        L-->>S: token
        S-->>P: tryEmitNext(token) → SSE data 帧
    end
    L-->>S: [DONE]
    S-->>P: tryEmitComplete() → SSE 正常关闭
    P->>C: （页面中途关闭时）doOnCancel
    C->>S: close(u1) remove + complete
```

**形态二：每轮一个直播间**——形态一按会话长期持有 sink；若需求是**每一轮提问开一场、多端凭 roundId 同看一场**（PC 发问、手机接着看、会议投屏全组看），形态上更贴近"直播间"：每轮一个 Sinks.Many，模型流只订阅**一次**灌入阀门，N 个端订阅阀门的 `asFlux()`，答完清房（Sinks 终止后不可复用——新提问开新房）。工程口径同 §10.2 开头说明：

```java
// demo/test20/push/AgentRoomBroadcaster.java —— 一场回答多端同看
package demo.test20.push;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 直播间：每个提问轮次开一场（一个 Sinks.Many），模型流只订阅一次灌入阀门，多端订阅同一场。
 * 契约：轮次回答完 complete 并清房（Sinks 终止后不可复用——新提问开新房）。
 */
@Component
public class AgentRoomBroadcaster {

    private final ChatClient chatClient;

    // roundId → 本轮广播器。ConcurrentHashMap：ask/watch 来自不同请求线程
    private final Map<String, Sinks.Many<String>> rooms = new ConcurrentHashMap<>();

    public AgentRoomBroadcaster(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    /** 发起提问：开新房 + 模型流灌入（只订阅一次），返回 roundId 给各端订阅。 */
    public String ask(String message) {
        String roundId = "r-" + System.currentTimeMillis();
        // directBestEffort：多端直播首选——慢端丢帧只影响它自己，不拖累其他端
        Sinks.Many<String> sink = Sinks.many().multicast().directBestEffort();
        rooms.put(roundId, sink);
        chatClient.prompt().user(message).stream().content()
                .subscribe(
                        // tryEmitNext：弱端拒收（结果码非 OK）也不影响模型流继续——直播语义
                        chunk -> sink.tryEmitNext(chunk),
                        err -> { sink.tryEmitError(err); rooms.remove(roundId); },
                        () -> { sink.tryEmitComplete(); rooms.remove(roundId); });  // 答完收房
        return roundId;
    }

    /** 任意端看直播。半路加入想看已播内容 → 建房改用 Sinks.many().replay().all()（见下）。 */
    public Flux<String> watch(String roundId) {
        return Optional.ofNullable(rooms.get(roundId))
                .map(Sinks.Many::asFlux)
                // 房已散（答完清房）：给前端明确信号而不是空流悬挂——空流会让前端一直转圈
                .orElse(Flux.just("[round ended]"));
    }

    /** 在线端数：监控/对账出口（投屏前先看一眼有几个观众）。 */
    public int viewers(String roundId) {
        return Optional.ofNullable(rooms.get(roundId))
                .map(Sinks.Many::currentSubscriberCount).orElse(0);
    }
}
```

```java
// demo/test20/controller/AgentRoomController.java —— curl 即验
package demo.test20.controller;

import demo.test20.push.AgentRoomBroadcaster;
// 只 import 被调用的业务类与 Web 层注解：壳对 Reactor 广播细节零依赖
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/test20/agent-room")
public class AgentRoomController {

    private final AgentRoomBroadcaster broadcaster;

    public AgentRoomController(AgentRoomBroadcaster broadcaster) {
        // 壳只做参数转换：提问与广播逻辑全在 Broadcaster
        this.broadcaster = broadcaster;
    }

    /** 发起提问：立刻返回 roundId（模型流在后台跑，不阻塞这次 HTTP 响应）。 */
    @PostMapping("/ask")
    public String ask(@RequestParam String message) {
        // ask 与 watch 是两个端点：发起者拿到 roundId 后（转发给其他端），大家再各自订阅同一场
        return broadcaster.ask(message);
    }

    /** 任意端看直播：多端各 curl 一份 = 同时看同一场模型输出。 */
    @GetMapping(value = "/{roundId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch(@PathVariable String roundId) {
        // asFlux() 出来的 Flux 直接作为 SSE 响应体：这条连接就是阀门的一个订阅者，广播时自动收到帧
        return broadcaster.watch(roundId);
    }
}
```

**验证**（双终端同看一场）：

```bash
# 终端 3：发起提问（立刻拿到 roundId）
curl -s -X POST "localhost:8081/test20/agent-room/ask?message=介绍下RedisStream"
# 预期输出：r-1726489200000（立刻返回——回答在后台流式进行中）

# 终端 1/2：趁模型还在吐字时订阅（模拟 PC + 手机）
curl -N "localhost:8081/test20/agent-room/r-1726489200000" &
curl -N "localhost:8081/test20/agent-room/r-1726489200000" &
# 预期输出：两个终端逐字相同、进度同步——模型只被调用了一次（对比冷流省 2 份钱）
```

失败排查：两个端内容不同步 → 某处又直连了一次 ChatClient（**广播的铁前提：模型流只 subscribe 一次**，全部帧只从 Sinks 阀门出去）；`watch` 立刻收到 `[round ended]` → 房已答完清房（半路加入场景看下面的 replay 变体）；推帧报 `FAIL_TERMINATED` → 对已 complete 的 Sinks 再推（终止后不可复用，代码要保证清房后不再持有写入路径）。

**半路加入：replay 变体（"我从中间开始看"）**——`directBestEffort` 不回放，加入之前灌入的帧新订阅者收不到。要"半路加入看已播内容"，建房时换 `replay()` 族：

```java
// 建房处的唯一改动：multicast().directBestEffort() → replay().all()
// replay = 广播 + 新订阅者先回放历史再接直播（进程内实现，全在内存）
Sinks.Many<String> sink = Sinks.many().replay().all();
// 变体（javap 实证）：all() 全量回放 / latest() 只回最后一帧 /
//   latestOrDefault(v) 无历史给默认值 / limit(n) 只回最近 n 帧 / limit(Duration) 只回时间窗内的
```

**选型判断**：聊天回答类内容一帧几个字，半路加入从中间看没有意义——**用户体验上更好的是"直接从头看"**，`replay().all()` 恰好免费提供（回放 = 逐帧补齐）。而 `limit(200)` 这类窗口变体适合"历史只保最近 N 条防内存膨胀"的长直播。

#### 最重的边界：Sink 是进程内存级——与落地日志的分工

Sink 的全部能力（广播、回放、取消）都活在**单进程的内存**里。三条它做不到的事，对应 Agent 三个真实需求：

| 需求 | Sink 为什么做不到 | 正确机制 |
|------|------------------|---------|
| 断线补发（用户断网 30 秒后回来） | 内存帧对断开的连接已丢（direct 变体直接拒收） | 帧落地（Redis Stream/DB）→ 重连按位置补拉 |
| 实例重启/发布后回放 | 进程死了 Sinks 全没了 | 真相在落地日志，重启后照常可读 |
| 多实例部署（连接在 A 实例、回答在 B 实例） | Sinks 只在本进程可见 | 落地日志 + 跨实例信号（Pub/Sub 只发信号不带载荷） |

**分工铁律一句话**：**Sink 管"此刻在线的端看直播"，落地日志管"谁断线了/谁迟到了/谁重启了回去补"**——两者互补不替代。落到工程形态：AI 回答的每一帧先落 Redis Stream（真相源），本进程内的 Sinks.Many（或 FluxSink 注册表）负责实时扇出给当前连接；断线/迟到/换设备的端从 Stream 补。这是"实时性机制"与"正确性机制"的分层——前者可以丢（只损体验），后者不能丢（损正确性）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    M["ChatClient 模型流"] -->|"每帧"| LOG[("落地日志<br/>Redis Stream / DB<br/>（正确性：可补发）")]
    M -->|"逐帧灌入"| S["Sink 阀门<br/>（实时性：本进程扇出）"]
    S --> A["在线端看直播"]
    LOG -->|"断线/迟到/换设备"| B["补拉端追平"]
    A -.->|"断线重连后"| B
```

这条分工是 §8.1 六问第 6 问的展开，也是下一站的入口：**落地日志侧的完整机制（Redis Stream 写读、断点补拉、多实例形态）正是 [教程 03-WebFlux与响应式编程/08-跨服务流与RedisStreams背压] 的全部内容**——Sinks 的边界之外，从那里继续。

### 10.4 用 StepVerifier 给 Sinks 写单测

Sinks 的行为最适合单测验证（emit 时序、EmitResult 分支）。需在 pom.xml 添加依赖（本地仓库暂无 reactor-test jar，坐标经 reactor-bom 2025.0.6 管理，scope 用 test）：

```xml
<dependency>
    <groupId>io.projectreactor</groupId>
    <artifactId>reactor-test</artifactId>
    <scope>test</scope>
</dependency>
```

```java
// reactor-test（scope: test）
StepVerifier.create(sink.asFlux())
        .then(() -> sink.emitValue("a", Sinks.EmitFailureHandler.FAIL_FAST))
        .expectNext("a")
        .then(() -> sink.tryEmitComplete())
        .verifyComplete();

// EmitResult 分支也可直接断言（无需订阅）
Sinks.EmitResult second = one.tryEmitValue("b");
assert second == Sinks.EmitResult.FAIL_TERMINATED;   // One 只能发一次（§3.1）
```

### 10.5 内存泄漏排查清单

Sinks 相关 OOM/泄漏，按顺序检查四项：

1. **会话 Map 只增不减**：每个 `computeIfAbsent` 必须有对应的 `remove`（SSE `doOnCancel`/超时兜底双保险）
2. **`onBackpressureBuffer()` 无界 + 慢消费者**：改有界或 direct 系（§4.2 选型表）
3. **replay().all() 长会话**：历史无限增长，改 `limit(n)` 或 `limit(Duration)`
4. **忘记 complete**：流不终止，下游 `doFinally` 清理逻辑永远不执行——生产端务必在成功/失败两条路径都终止流

### 10.6 Sinks vs Processor：3.x 为什么废弃了 Processor 家族

读旧代码/旧教程必然撞见 `EmitterProcessor`、`ReplayProcessor` 这批类——它们是 Sinks 的"前身"。一句话定位：**Processor（处理器）= 既当 Subscriber（收上游）又当 Publisher（发下游）的两栖接口**——既能被订阅，又能手工调 `onNext()` 往外发；水龙头和水管焊在同一台机器上。

3.8.6 jar 实证状态（`jar tf` 确认存在 + sources jar `@Deprecated` 标记计数）：

| Processor（jar 内仍在） | 对应的 Sinks 替代 | 废弃状态 |
|---|---|---|
| `DirectProcessor` | `multicast().directBestEffort()` | `@Deprecated` |
| `EmitterProcessor` | `multicast().onBackpressureBuffer(...)`（含全部 `create` 重载） | `@Deprecated` |
| `ReplayProcessor` | `replay().all()/limit()/latest()` | `@Deprecated` |
| `UnicastProcessor` | `unicast().onBackpressureBuffer(...)` | `@Deprecated` |

（`BehaviorProcessor`/`TopicProcessor`/`WorkQueueProcessor` 在 3.8.6 jar 中**已不存在**——"只留最新值"的需求今天由 `replay().latest()/latestOrDefault(v)` 承接。）

**为什么废弃**——把两栖身份拆开是根本动因，逐条对着 §5/§6 的 Sinks 语义看：

1. Processor 把 `onNext/onError/onComplete` 这组 **Subscriber 内部协议方法**直接当写入端暴露给业务代码——串行化、终止后不可再发、背压记账三条 Reactive Streams 规则全靠调用方自觉；Sinks 收窄成 `tryEmit*/emit*`，终止后再发返回 `FAIL_TERMINATED`（§5.1）而不是无声违约
2. Processor 的发射失败靠**抛异常或什么都不发生**表达；Sinks 给结构化判码 `EmitResult`，成功失败都有返回值可分支
3. 订阅端与写入端**不可分离传递**——想把"可发射的能力"交给另一个类只能把整个 Processor 递出去，订阅状态一并泄漏；Sinks 的 `asFlux()` 只递订阅端，写入端留在字段里（§10.1 的"可共享阀门"）

类比：**Processor 像麦克风和调音台焊死的机器——想喊话先学调音；Sinks 把话筒（写入端）和音箱（订阅端）拆成两个部件，接线的人只递音箱**。

**并发发射实测**（reactor-core 3.8.6，/tmp 双线程各 20 万次 emitNext，§5.1/§6 结论的硬证据）：

```text
[K safe + tryEmitNext          ] OK=239513  FAIL_NON_SERIALIZED=160487  other=0
[G safe + emitNext/FAIL_FAST   ] ok=393348  exception=6652  → EmissionException: Spec. Rule 1.3 ... MUST be signaled serially.
[H safe + busyLooping(2s)      ] ok=400000  exception=0
[I safe + 自定义只重试 NON_SERIALIZED] ok=400000  exception=0
[J unsafe + 并发 emit           ] ok=400000  exception=0  ← 静默交错，连报错都没有
```

读法三行：① 高并发下 `FAIL_NON_SERIALIZED` 是**常态而非异常**——K 行 40% 竞争失败率（`directBestEffort` 的发射同步触发下游 onNext，串行槽被占住时另一线程立即放弃）；② FAIL_FAST 把每次竞争失败升级成异常（G 行 1.7%），busyLooping/自定义重试则消化为零失败（H/I 行）——§5.2 口诀"并发生产者配 busyLooping"的实证版；③ J 行是最危险的一档：**unsafe 并发不报错也不自救**，交错违约静默发生，订阅者一带状态聚合就出现难复现的错误。

**节末自查**：旧代码里的 `EmitterProcessor.create()` 应替换成哪条 Sinks 工厂链？替换后"发射失败"从什么形态变成了什么形态？

### 10.7 replay 策略选型：内存代价维度

§4.3 给了 replay 全家族签名、§10.3 给了直播间用法，本节补选型的**内存账**——replay 的本质是"每个 sink 常驻一份历史缓冲"，选错档位等于给每个会话发一盘无上限的录像带。类比先行：`all()` 是"从开播起全程录像的直播"——迟到的观众入场从头看，录像带在 sink 存活期间一直压在内存里；`latest()` 是门口的公告牌，只写当前一句；`limit(n)` 是只留最近 N 页的滚动留言板。

| 档位 | 常驻内存 | 释放时机 | 适用 |
|---|---|---|---|
| `all()` | **无上界**：全部历史 × sink 存活时长 | 仅 sink 被 GC（长会话 ≈ 永不失放） | 短生命周期对象（§10.3 单轮直播间：答完清房） |
| `all(maxSize)` | ≤ maxSize 条 | 超限挤掉最老 | 已知内容上限的回答类 |
| `latest()` / `latestOrDefault(v)` | 恒 1 条 | 新帧替换旧帧 | "当前进度值"类 |
| `limit(n)` | ≤ n 条 | 滚动窗口 | 长会话补看（§10.5 泄漏清单第 3 条的正解） |
| `limit(Duration)` | 时间窗内**全部条数不可控** | 过窗即弃 | 有时间语义场景；**高速率下照样膨胀** |
| `limit(n, Duration)` | 双上限取交集 | 任一超限即弃 | 生产默认档：数量兜底 + 时间语义 |

两条纪律：① **`limit(Duration)` 不是内存保险**——它限"多老"不限"多少条"，1000 帧/秒 × 60 秒窗 = 6 万条常驻（这笔账与 [教程 06-RedisReactive技术/09-限流器三算法 §3] 的滑动窗口 ZSet 是同一个形状：按"窗口内请求/帧数"线性吃内存）；② 每会话 replay sink 的总内存 = **会话数 × 单 sink 缓冲上限**，容量预算按乘积算，不按单 sink 算。

与冷热流转热的关系：若需求只是"订阅晚了一点、别丢开头几帧"，`share()/cache(ttl)` 比 replay 轻——cache 是"订阅期间共享上游"，不另建历史缓冲；**必须 replay 的判据是"生产与消费完全异步解耦"**（生产在 POST、消费在任意时刻的 GET，§10.3 形态）。「冷热流完整判据与转热三档位？→ [教程 04-Reactor响应式实操/09-冷热流与多订阅者]、[教程 03-WebFlux与响应式编程/01-Reactor核心 §6]」

**节末自查**：长会话 + 用户随时刷新页面补看最近输出，选哪个档位？若选了 `limit(Duration.ofMinutes(30))`，高峰期还有什么风险？


## 11. 总结（进阶增补）

- `create/push` 是冷流、Sinks 是热流：副作用唯一性选前者，广播与解耦选后者
- FluxSink 焊点三件套：`subscribe` 拿 `Disposable`、`next/error/complete` 灌帧、`onCancel` 挂 dispose——前端断开任务该死该活决定挂不挂；无主 Disposable 是第一大资源泄漏
- 每会话 sink + `ConcurrentHashMap` + `doOnCancel` 清理 = Spring AI stream 桥接 SSE 的标准三件套；每轮直播间再加一条：答完清房，Sinks 终止后不可复用
- StepVerifier 验证时序与 EmitResult 分支；内存泄漏四查：Map 无 remove、无界缓冲、无界 replay、漏 complete

「Sinks 排队的元素如何被下游按需拉取？→ [教程 03-WebFlux与响应式编程/02-背压与流量控制]」


## 12. 企业级应用场景

> **本节做什么**：前文讲透了 Sinks 的机制（四形态、emit 语义、每会话路由、直播间）；本节把阀门装进真实企业的业务现场——每个行业"什么需求打破了冷流的恰好"、用哪个形态接住、demo 跑起来什么效果。与 §13「适用/不适用」的分工：那边是选型判断题，本节是行业现场题。

### 12.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么需求打破了"恰好" | 卡点：为什么常规管道做不到 | 落点：本篇哪个形态接住 |
|---|---|---|---|
| AI 会议/协作产品·多端同看 | PC 发问、手机接着看、投屏全组看同一场回答 | 冷流多订阅=多次调用（不同步+成本翻倍） | 每轮直播间 `directBestEffort`（§10.3 形态二） |
| 客服工作台·多标签页同会话 | 用户开着多个页面看同一会话的流 | 一份 token 流要灌 N 个页面 | 每会话 sink + `ConcurrentHashMap` 路由（§7.1/§10.3 形态一） |
| 会议投屏/移动端·半路加入 | 观众中途进来，要求"从开头看" | 直播 sink 不回放，加入前的帧收不到 | `replay().limit(n)` 历史回放+实时追加（§4.3/§10.7 选内存档） |
| 批处理/导出平台·进度条 | 后台线程任意时机产帧，前端要看进度 | 数据不自流、时机不受链控制 | FluxSink `LATEST` 外部灌入（§10.2.3） |
| 协同编辑/白板·全员一致 | 一人跟不上就全场丢帧，保证步调一致 | 各端独立收发会各画各的 | `directAllOrNothing`（§4.2：全场一致失败） |
| 金融交易·关键事件不丢 | 订单/成交事件一条不能丢 | 弱消费者不能丢帧，也不能无限堆内存 | 有界 `onBackpressureBuffer(n)` + `FAIL_OVERFLOW` 处置（§4.2 选型表） |
| 发布系统/长任务·远程指令 | 运维远程发一条"中止/确认"指令，执行方等着收 | HTTP 一问一答表达不了"等着收" | `Sinks.One` 单值等待（§3.1）；纯信号用 `Sinks.Empty`（§3.2） |
| 第三方 SDK 接入·回调桥接 | 支付网关/MQTT SDK 只给 `onMessage` 回调 | 命令式回调要进响应式管道 | `unicast` 单订阅者桥（§4.1） |
| 监控大屏/收银台·当前状态值 | 大屏任何时候挂上，立刻显示"现在的状态" | 空流悬挂转圈，或要等下一次更新 | `replay().latestOrDefault(v)`（§10.7） |
| 设备定位/网约车·实时坐标 | 司机坐标恒取最新，历史无意义 | 旧坐标堆积浪费带宽 | `replay().latest()`（§10.7） |
| 高吞吐扇出·单线程保证 | 单 EventLoop 内已有串行保证的行情扇出 | 安全版 CAS 有开销 | `unsafe()` 省串行化开销（§6；并发调用=静默违约） |
| IM/直播·长会话防内存膨胀 | 会话存活几小时、观众随时刷新补看 | `replay().all()` 历史无上界 | `limit(n)`/`limit(n, Duration)` 滚动窗口（§10.7 双上限档） |

### 12.2 重点场景 × 基础 demo：照抄就能跑

四个落地形态，每个配一个**自包含**基础 demo——一个启动类 + 几个小类 + 两条 curl 的最小实践件（本篇多个场景要开两个终端对照，验证步里会写明），不依赖文档之外任何已有工程。

> **demo 工程约定（四处逐字自洽）**：包根 `test.testNN`、启动类 `ApplicationTestNN`、路由前缀 `/testNN/**`、profile 名与配置文件名 `application-testNN.yaml` 逐字一致；工程号本身可以换（本篇 = **test34**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

骨架目录树（四个场景共用这一个工程，骨架在场景一建好）：

```text
src/main/java/test/test34/
├── ApplicationTest34.java          # 启动类：挂 profile test34（场景一给出全文）
└── controller/
    ├── ReplayRoomController.java   # 场景一：半路加入看回放（replay 对照 bestEffort）
    ├── SdkBridgeController.java    # 场景二：第三方回调 SDK 桥接（unicast）
    ├── CommandController.java      # 场景三：远程单值指令（Sinks.One 长轮询）
    └── StatusScreenController.java # 场景四：大屏当前状态值（latestOrDefault）
src/main/resources/
└── application-test34.yaml         # profile 配置（场景一给出全文）
```

**场景一：会议投屏/移动端·半路加入看回放——replay 与 bestEffort 的体感对照**

- **业务现场**：一场 AI 回答正在直播（投屏给全组），会议中途有人加入，要求"从头看"。
- **痛点**：直播 sink（`directBestEffort`）不回放——加入前的帧永久收不到，半路加入者看到的是"半截回答"。
- **落点**：建房时换 `replay().limit(n)`——新订阅者先回放最近 n 帧、再无缝接直播（§4.3）；内存代价按 §10.7 的档位表选。

**骨架三件套（先建好，后面三个场景直接加类）**——启动类全文：

```java
// test/test34/ApplicationTest34.java —— 启动类：profile 与配置文件名逐字自洽
package test.test34;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 03 夹 03 篇·企业级场景基础 demo
 * 场景一 半路加入看回放 / 场景二 SDK 回调桥接 / 场景三 远程单值指令 / 场景四 大屏状态值
 */
@SpringBootApplication
public class ApplicationTest34 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest34.class);
        application.setAdditionalProfiles("test34");   // 挂上 application-test34.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test34.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 WebFlux 就能启动；不带这些依赖的极简工程排除项不生效也无害）：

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

场景一 controller 全文（两个建房端点：回放房 vs 纯直播房，同一 watch 入口）：

```java
// test/test34/controller/ReplayRoomController.java —— 新文件，照抄即用
package test.test34.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景一：投屏/移动端半路加入——replay 房补历史再接直播，bestEffort 房只看后续
 */
@RestController
@RequestMapping("/test34/replay")
public class ReplayRoomController {

    // roomId -> 直播房间；ConcurrentHashMap：begin 与 watch 来自不同请求线程
    private final Map<String, Sinks.Many<String>> rooms = new ConcurrentHashMap<>();

    /** 开"回放房"：replay().limit(20)——半路加入者先补最近 20 帧再接直播 */
    @PostMapping("/begin/{roomId}")
    public Mono<String> beginReplay(@PathVariable String roomId) {
        return openRoom(roomId, Sinks.many().replay().limit(20));
    }

    /** 开"纯直播房"：directBestEffort——加入前的帧收不到（对照用） */
    @PostMapping("/begin-live/{roomId}")
    public Mono<String> beginLive(@PathVariable String roomId) {
        return openRoom(roomId, Sinks.many().multicast().directBestEffort());
    }

    /** 两个建房入口共用的开播逻辑：5 帧、每 300ms 一帧（真实场景 = 一次 AI 回答的 token 流） */
    private Mono<String> openRoom(String roomId, Sinks.Many<String> sink) {
        rooms.put(roomId, sink);
        Flux.interval(Duration.ofMillis(300))
                .take(5)
                .doOnNext(i -> sink.tryEmitNext("帧 " + (i + 1)))
                .doOnComplete(() -> {
                    sink.tryEmitComplete();
                    rooms.remove(roomId);   // 答完清房：Sinks 终止后不可复用（§10.3）
                })
                .subscribe();   // demo 级忽略返回码；生产按 §5.2 口诀处理 EmitResult
        return Mono.just("房间 " + roomId + " 已开播");
    }

    /** 任意端看直播：拿到房间的订阅端（asFlux），房已散给明确信号而不是空流悬挂 */
    @GetMapping(value = "/watch/{roomId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch(@PathVariable String roomId) {
        Sinks.Many<String> room = rooms.get(roomId);
        return room != null ? room.asFlux() : Flux.just("[room ended]");
    }
}
```

✅ **跑一下**（开两个终端——回放房的体感）：

```bash
# 终端 1：开播
curl -X POST http://localhost:8081/test34/replay/begin/meeting1
# 终端 2：约 0.8 秒后（第 2~3 帧之间）才加入
sleep 0.8 && curl -N http://localhost:8081/test34/replay/watch/meeting1
```

终端 2 预期输出（迟到 2 帧，但**从头看完**——前 3 帧是回放补的，后 2 帧是直播）：

```
data:帧 1
data:帧 2
data:帧 3
data:帧 4
data:帧 5
```

再跑纯直播房对照（换 roomId，同样 sleep 0.8 后加入）：

```bash
curl -X POST http://localhost:8081/test34/replay/begin-live/meeting2
sleep 0.8 && curl -N http://localhost:8081/test34/replay/watch/meeting2
```

终端 2 预期输出（只收到加入之后的帧 4、5——前 3 帧永久收不到）：

```
data:帧 4
data:帧 5
```

看到两种收帧序列的差异 = `replay` 的"迟到者补看"语义；业务判据：**内容帧一帧几个字的对话类，"从头看"体验最好（replay 免费提供）**；纯进度/坐标类则不需要回放（bestEffort 足够且零内存代价）。

**场景二：第三方 SDK 接入·回调桥接——命令式 onMessage 变响应式流**

- **业务现场**：支付网关/MQTT/串口设备 SDK 只提供回调式接口 `onMessage(String)`——消息到达时机完全由外部控制。
- **痛点**：回调是命令式的，下游却想要响应式流（SSE 推送/操作符加工/背压管理）——两个世界接不上。
- **落点**：`unicast().onBackpressureBuffer()` 单订阅者桥（§4.1）——sink 写入端注册为 SDK 的监听器，`asFlux()` 给唯一消费者。

**流程长什么样**（先看全貌再抄代码）：一张图把三个 POST 触发、一次 SSE 连接和"晚订阅不丢帧"串起来——参与者只有四个：你（curl）、`SdkBridgeController`、桥 sink、SDK 回调线程（demo 里由 `/fire` 请求线程扮演）。

```mermaid
sequenceDiagram
    autonumber
    participant U as 你（curl）
    participant C as SdkBridgeController
    participant B as 桥 sink<br/>unicast·onBackpressureBuffer
    participant S as SDK 回调线程<br/>（demo 中为 /fire 请求线程）

    Note over C,B: 构造期：把 sink 写入端焊进监听器槽位
    C->>S: listener.set(msg -> bridge.emitNext(msg, FAIL_FAST))
    Note over B: 此刻还没有订阅者<br/>unicast 的 buffer 先兜着

    U->>C: POST /test34/sdk/fire/order-paid
    C->>S: listener.get().accept("SDK消息[order-paid]@…")
    S->>B: bridge.emitNext(msg, FAIL_FAST)
    B-->>B: 无订阅者 → 进缓冲队列（不丢、也不报错）
    C-->>U: 200 "已回调: order-paid"

    U->>C: POST /test34/sdk/fire/refund-request
    C->>S: 回调再次触发
    S->>B: bridge.emitNext(msg, FAIL_FAST)
    B-->>B: 继续入缓冲
    C-->>U: 200 "已回调: refund-request"

    U->>C: GET /test34/sdk/events（SSE，唯一订阅者）
    C->>B: bridge.asFlux() 订阅
    B-->>U: data:SDK消息[order-paid]@…（补发缓冲里的旧帧）
    B-->>U: data:SDK消息[refund-request]@…（补发完、切成直播）
    Note over B: 缓冲清空，此后每帧即时直推

    S->>B: bridge.emitNext("SDK消息[ship-confirmed]@…")
    B-->>U: data:SDK消息[ship-confirmed]@…（在线后即发即达）
```

读图抓三个点：① **焊点只有构造期那一行**——`listener.set(...)` 把命令式回调的落点改成了 `bridge.emitNext`，之后 SDK 世界里每来一条消息，响应式世界里就多一帧；② **订阅前与订阅后是同一根管道**——`onBackpressureBuffer` 让"先来消息、后接消费者"成为合法顺序（图中前两次 fire 其实发生在还没有 SSE 连接时），订阅那一刻先补完缓冲再无缝切直播；③ **恢复曲线是单向的**——unicast 只认第一个订阅者，第二个 `GET /events` 会被直接拒绝，这也是为什么图里只画了一个 `U`。

**基础 demo**：

```java
// test/test34/controller/SdkBridgeController.java —— 新文件，照抄即用
package test.test34.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 场景二：回调式 SDK → 响应式流——unicast 桥（写入端=SDK 监听器，订阅端=这条 SSE）
 */
@RestController
@RequestMapping("/test34/sdk")
public class SdkBridgeController {

    // 桥本体：unicast——明确只有一个消费者（这条 SSE）；onBackpressureBuffer 缓冲回调先于订阅到达的帧
    private final Sinks.Many<String> bridge = Sinks.many().unicast().onBackpressureBuffer();

    // 模拟 SDK 的回调监听器槽位（真实场景：sdk.setMessageListener(...) 注册的就是它）
    private final AtomicReference<Consumer<String>> listener =
            new AtomicReference<>(msg -> { /* SDK 未就绪时收到的消息丢弃 */ });

    /** 构造期把 sink 写入端注册为"SDK 监听器"——命令式→响应式的焊点 */
    public SdkBridgeController() {
        listener.set(msg -> bridge.emitNext(msg, Sinks.EmitFailureHandler.FAIL_FAST));
    }

    /** 消费端：SDK 的消息以响应式流形式到达（唯一订阅者——第二个订阅者会被 unicast 拒绝） */
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> events() {
        return bridge.asFlux();
    }

    /** 触发端：模拟 SDK 收到外部消息 → 回调触发（真实场景这一步发生在 SDK 自己的线程里） */
    @PostMapping("/fire/{msg}")
    public Mono<String> fire(@PathVariable String msg) {
        listener.get().accept("SDK消息[" + msg + "]@" + System.currentTimeMillis());
        return Mono.just("已回调: " + msg);
    }
}
```

✅ **跑一下**（两个终端——先挂消费者、再触发回调）：

```bash
# 终端 1：挂上消费端（会一直挂着等消息）
curl -N http://localhost:8081/test34/sdk/events
# 终端 2：模拟 SDK 收到三条外部消息
curl -X POST http://localhost:8081/test34/sdk/fire/order-paid
curl -X POST http://localhost:8081/test34/sdk/fire/refund-request
```

终端 1 预期输出（每条 fire 立刻变成一帧——回调世界与响应式世界接通了）：

```
data:SDK消息[order-paid]@1762...
data:SDK消息[refund-request]@1762...
```

看到帧到达 = 桥接成立。两个业务注意点：① unicast 只许一个订阅者——再开一个终端挂 `/events` 会直接报"Unicast Sinks allow only a single Subscriber"，需要多方订阅就换 multicast（§4.2）；② 回调先于订阅到达的帧不会丢（`onBackpressureBuffer` 缓冲住了）——订阅晚一点也收得到，这是 unicast+buffer 组合对"SDK 比消费者先启动"的天然兼容。

**场景三：发布系统/长任务·远程单值指令——Sinks.One 做"等着收"的长轮询**

- **业务现场**：发布系统正在灰度，运维随时可能发一条"中止"指令；执行方挂在那里等指令，收到才继续。
- **痛点**：HTTP 一问一答表达不了"我在这等着，指令来了立刻告诉我"；轮询既慢又费请求。
- **落点**：`Sinks.One` 单值等待（§3.1）——CompletableFuture 的响应式版；指令到达即完成，等待方立刻醒。纯信号（不带载荷）的同类需求用 `Sinks.Empty`（§3.2）。

**基础 demo**：

```java
// test/test34/controller/CommandController.java —— 新文件，照抄即用
package test.test34.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 场景三：远程单值指令——等待方挂 SSE 长轮询，发令方一条 POST 唤醒
 */
@RestController
@RequestMapping("/test34/command")
public class CommandController {

    // "待收指令"槽位：volatile——send（写）与 wait（读）来自不同请求线程
    private volatile Sinks.One<String> pending = Sinks.one();

    /** 等待端：挂着直到指令到达（SSE 输出；真实场景 = 发布流程阻塞在"等确认"这一步） */
    @GetMapping(value = "/wait", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> waitCommand() {
        return pending.asMono()
                // 单值到达（或流终止）才往下走——等待期间这条连接什么都不发
                .flatMapMany(cmd -> Flux.just("收到指令: " + cmd));
    }

    /** 发令端：发出指令并唤醒等待方；再换一个新 Sinks.One 等下一轮（One 用完即弃） */
    @PostMapping("/send/{cmd}")
    public Mono<String> send(@PathVariable String cmd) {
        Sinks.One<String> current = pending;
        current.emitValue(cmd, Sinks.EmitFailureHandler.FAIL_FAST);
        pending = Sinks.one();   // 一次性语义：本轮指令已消费，下一轮等待要新槽位
        return Mono.just("已发出: " + cmd);
    }
}
```

✅ **跑一下**（两个终端——指令到达瞬间，等待端立刻醒）：

```bash
# 终端 1：挂上等待端（挂着不动，像在等审批）
curl -N http://localhost:8081/test34/command/wait
# 终端 2：几秒后发出中止指令
curl -X POST http://localhost:8081/test34/command/send/STOP-DEPLOY
```

终端 1 预期输出（POST 发出的瞬间到达，然后流正常结束）：

```
data:收到指令: STOP-DEPLOY
```

看到等待端"挂起→瞬间唤醒→收尾" = 单值等待语义跑通。再次 `POST /send` 之前要先重挂 `/wait`（旧槽位已消费、新槽位已换）——这正是 `Sinks.One` "恰好 1 个值"的一次性语义（§3.1 的 FAIL_TERMINATED 纪律）；失败排查：等待端永远不醒 → send 打到了旧槽位（先 wait 后 send 的顺序反了）。

**场景四：监控大屏·当前状态值——大屏任何时候挂上，立刻显示"现在"**

- **业务现场**：运维大屏显示系统当前状态（正常/高峰/降级），值班员随时打开页面。
- **痛点**：用空直播流，大屏挂上后要干等下一次状态更新才显示东西（一直转圈）；用 replay 全量，打开时先刷一屏过时状态。
- **落点**：`replay().latestOrDefault(v)`（§10.7）——恒只重放最后一条；没历史时给默认值，大屏打开即有内容。

**基础 demo**：

```java
// test/test34/controller/StatusScreenController.java —— 新文件，照抄即用
package test.test34.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 场景四：大屏当前状态值——latestOrDefault 恒重放最后一条，打开即见"现在"
 */
@RestController
@RequestMapping("/test34/screen")
public class StatusScreenController {

    // 状态阀门：latestOrDefault——没更新过给默认值，更新过永远只重放最新一条（内存恒 1 条）
    private final Sinks.Many<String> status =
            Sinks.many().replay().latestOrDefault("状态: 系统初始化");

    /** 状态更新端：运维动作/健康检查触发（真实场景 = 定时健康检查的结果写入） */
    @PostMapping("/update/{state}")
    public Mono<String> update(@PathVariable String state) {
        status.tryEmitNext("状态: " + state);
        return Mono.just("已更新: " + state);
    }

    /** 大屏端：任何时候挂上，立刻拿到"当前状态值"，之后随更新实时刷新 */
    @GetMapping(value = "/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> live() {
        return status.asFlux();
    }
}
```

✅ **跑一下**（先连续更新三次状态，再"打开大屏"）：

```bash
curl -X POST http://localhost:8081/test34/screen/update/正常
curl -X POST http://localhost:8081/test34/screen/update/高峰
curl -X POST http://localhost:8081/test34/screen/update/降级
# 然后新终端挂大屏（模拟值班员这时候才打开页面）
curl -N http://localhost:8081/test34/screen/live
```

大屏端预期输出（只有一条——最新的"降级"，不是三条历史）：

```
data:状态: 降级
```

之后再 POST 一次 `/update/恢复`，大屏立刻追加 `data:状态: 恢复`——"打开即见现在 + 持续刷新"两个需求一条 API 满足。对照试验：把建房处换成 `replay().all()`，大屏会先把"正常/高峰/降级"三条旧状态全刷一遍——对大屏是误导（过时状态也是状态）。内存账：`latestOrDefault` 恒 1 条（§10.7 档位表），一万个大屏会话也不膨胀。

❓ **一问自查**：场景一与场景四都用了 replay 族，为什么前者选 `limit(n)` 后者选 `latestOrDefault(v)`？（前者要"补看最近 n 帧"——滚动窗口；后者只要"当前一个值"——恒 1 条。选型依据是 §10.7 的内存档位表：补看深度决定缓冲上限，而大屏的历史状态本身没有业务价值。）

## 13. 适用场景与不适用场景

### 适用场景 ✅

- **命令式世界的数据入口**：第三方 SDK 回调（`onMessage`）、后台任务线程要把数据塞进响应式管道——unicast 桥接单消费者（§1、§4.1）
- **一个生产者、多个消费者**：同一会话的 LLM token 流广播给多个页面——multicast + 每会话 sink 的 `ConcurrentHashMap` 路由（§7、§10.3）；一场提问多端同看——每轮直播间（§10.3 形态二）
- **迟到者补看历史**：刷新页面后要看到之前的输出，`replay().limit(n)` 一条 API 完成"历史回放 + 实时追加"（§4.3、§10.3 半路加入）
- **连接级反向控制**：链上有脱钩环节（同时落库/转发缓存）时，`FluxSink.onCancel` 手工焊接取消传播，前端断开停掉模型调用（§10.2.2）
- **纯信号控制**：优雅关闭、取消信号只需"到达与否"不携带负载，`Sinks.Empty` 表达（§3.2）
- **生产与消费生命周期跨请求解耦**：POST 触发生产、GET 随时挂载消费，两条时间线通过 sink 解耦（§10.3 时序图）

### 不适用场景 ❌

- **副作用必须随订阅发生且生产可表达为订阅驱动管道**：用 `Flux.create/push + share()/cache()` 更声明式，生命周期自动管理（§10.1 决策口诀）
- **跨 JVM/跨实例广播**：Sinks 是单进程内存热源，多实例要 Kafka/Redis Pub-Sub 这类外部事件通道
- **需要持久化与断线完整恢复**：replay 只在内存里存历史，进程重启即失——持久化回放走会话日志/事件溯源（§10.3 末的分工铁律）
- **可靠投递场景**：Sinks 无确认语义，弱端拒收就是拒收——要可靠走落地日志 + 补拉
- **单消费者顺序消费且无需热语义**：直接操作符链即可，引入 sink 是多余的一跳外加一处泄漏点（§10.5 的 Map 清理负担）


### 合上书自测

1. `multicast().directBestEffort()` 与 `multicast().onBackpressureBuffer()` 在慢订阅者场景下行为差在哪？LLM token 流选哪个，为什么？
2. `tryEmitNext` 返回 `FAIL_ZERO_SUBSCRIBER` 和 `FAIL_CANCELLED` 该当错误抛出吗？两者在生命周期上差在哪？
3. "线程安全版" sink 在两个线程同时 emit 时为什么仍可能返回 `FAIL_NON_SERIALIZED`？标准处理是什么？
4. 用户刷新页面要看到之前的输出，一行改动是什么？为什么 replay 系列不需要 `autoCancel`？
5. 每会话 sink 的 `ConcurrentHashMap` 要防哪几类泄漏？各自的清理钩子挂在哪里？
6. 可中断回答的"焊点"由哪三件东西组成？漏掉 `sink.onCancel(modelSub::dispose)` 会出现什么后果（提示：和钱有关）？
7. "帧先落地再扇出"防的是哪三类事故？这对应 §8.1 六问里的第几问？
