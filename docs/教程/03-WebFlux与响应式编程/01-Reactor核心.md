# Reactor 核心：Mono / Flux 操作符全解

> 「本文是对 [教程 00-Agent基础与核心/01-Spring-AI框架入门 §3] 和 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §2-§4] 的深入展开」

> **定位**：系统讲解 Reactor 的核心抽象 `Mono` 和 `Flux`，覆盖创建、变换、过滤、组合、错误处理、时间操作、背压等全部操作符类别，以及在 Spring AI 流式输出场景中的实战。
>
> **读者画像**：已读完 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门]（跑通了最小工程与 SSE），需要系统补全 Reactor 操作符体系的开发者。


## 1. Reactor 是什么

Reactor 是 Spring 全家桶的响应式编程基础库，也是 Spring WebFlux 和 Spring AI 2.0 的流式 API 基石。它实现了 Reactive Streams 规范（四个接口都在 `org.reactivestreams` 包：`Publisher`/`Subscriber`/`Subscription`/`Processor`，本地 reactive-streams 1.0.4 jar javap 实证），提供两个核心类型：

| 类型 | 元素数量 | 完成信号 | 对标 |
|------|---------|---------|------|
| `Mono<T>` | 0 或 1 | `onComplete` / `onError` | CompletableFuture |
| `Flux<T>` | 0 到 N | `onComplete` / `onError` | RxJava Observable |

关键理念：**Reactor 是声明式的**——你用操作符链描述数据流"应该怎么处理"，在 `subscribe()` 之前不会执行任何操作。

```java
// 声明式——此时什么都不会发生
Flux<String> pipeline = Flux.fromIterable(List.of("a", "b", "c"))
    .map(String::toUpperCase)
    .filter(s -> s.length() == 1)
    .doOnNext(s -> System.out.println("Processing: " + s));

// 订阅——此时开始执行
pipeline.subscribe();
```


## 2. Mono 操作符全解

### 2.1 创建 Mono

```java
// 1. 从已有值创建
Mono<String> m1 = Mono.just("Hello");

// 2. 空 Mono
Mono<Object> m2 = Mono.empty();

// 3. 错误 Mono
Mono<String> m3 = Mono.error(new RuntimeException("失败"));

// 4. 从 Supplier 延迟创建（订阅时才执行）
Mono<String> m4 = Mono.fromSupplier(() -> expensiveOperation());

// 5. 从 Callable
Mono<String> m5 = Mono.fromCallable(() -> blockingDbCall());

// 6. 从 Future
Mono<String> m6 = Mono.fromFuture(CompletableFuture.supplyAsync(() -> "result"));

// 7. 从另一个 Publisher
Mono<String> m7 = Mono.from(flux);  // 取 Flux 的第一个元素
```

**Mono 创建方法规格**（reactor-core 3.8.6，javap 实证）：

| 方法 | 参数 | 返回值 | 语义与陷阱 |
|---|---|---|---|
| `Mono.just(T data)` | data：要发射的值 | `Mono<T>` | **组装期立即捕获值**——`just(expensiveCall())` 在组装行就执行了昂贵调用；延迟计算用 `fromSupplier/fromCallable` |
| `Mono.empty()` | — | `Mono<T>` | 只发完成信号不带值；下游拿到"空完成"而非 null |
| `Mono.error(Throwable)` | 异常实例或 `Supplier<Throwable>`（延迟构造） | `Mono<T>` | 订阅时发射 error 信号 |
| `Mono.fromSupplier(Supplier<? extends T>)` | supplier：订阅时执行 | `Mono<T>` | 订阅才执行；supplier 返回 null = 空完成 |
| `Mono.fromCallable(Callable<? extends T>)` | callable：订阅时执行 | `Mono<T>` | 订阅才执行；**包阻塞调用的正解**（配 `subscribeOn(boundedElastic)`） |
| `Mono.fromFuture(CompletableFuture<? extends T>)` | future；另有 `Supplier<CompletableFuture>` 延迟版与 boolean 取消开关重载 | `Mono<T>` | 桥接 Future 世界；future 完成即发射 |
| `Mono.from(Publisher<? extends T>)` | 任意 Publisher | `Mono<T>` | 取第一个元素转 Mono，多元素 Publisher 只收 1 个 |
| `Mono.zip(Mono, Mono)` | 2~8 个 Mono 或 `Iterable` + 组装函数 | `Mono<Tuple2<T1,T2>>` 等 | 并行等待全部就绪后组元组；**任一源空完成则整体空完成** |

### 2.2 Spring AI 中的 Mono

Spring AI 的 `ChatClient` 有两条路，返回类型完全不同（spring-ai-client-chat 2.0.0 javap 实证）：**`call()` 路同步直取**——`content()` 返回普通 `String`、`chatResponse()` 返回普通 `ChatResponse`；**`stream()` 路才进响应式**——`content()` 返回 `Flux<String>`、`chatResponse()` 返回 `Flux<ChatResponse>`（§3.2）：

```java
// call() 是同步直取：content() 返回 String，不是 Mono<String>（★ 一致性修正，原注释"返回 Mono<String>"）
String response = chatClient.prompt()
    .user("你好")
    .call()
    .content();   // 该方法在当前线程同步完成 LLM 调用

// 确实需要 Mono<String>（单值异步）时，用 fromCallable 把同步调用桥进响应式（§4.1 同款范式）
Mono<String> responseMono = Mono.fromCallable(() ->
    chatClient.prompt().user("你好").call().content()
);
```

<!-- ★ 一致性修正（2026-10-22 javap 实证）：原两段代码 `Mono<String> ...call().content()` 与 `Mono<ChatResponse> ...call().chatResponse()` 均编译不过——CallResponseSpec.content() 返回 String、chatResponse() 返回 ChatResponse，返回 Publisher 的是 StreamResponseSpec 一侧。 -->

### 2.3 Mono 变换操作符

```java
// map：同步变换
Mono<Integer> length = Mono.just("Hello")
    .map(String::length);  // 5

// flatMap：异步变换（返回另一个 Mono）
Mono<String> enhanced = Mono.just("用户问题")
    .flatMap(question -> Mono.fromCallable(() ->  // ★ 一致性修正：原直接 .call().content()——返回 String，flatMap 要求 Publisher，须桥一层
        chatClient.prompt()
            .user(question)
            .call()
            .content()
    ));  // fromCallable 把同步取值变成订阅时才执行的 Mono<String>

// handle：带条件的同步+异步混合
Mono<String> filtered = Mono.just("test")
    .handle((value, sink) -> {
        if (value.length() > 3) {
            sink.next(value.toUpperCase());
        } else {
            sink.complete();
        }
    });
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    IN["同一个输入<br/>Mono⟨String⟩「用户问题」"] -->|"map：mapper 返回普通值"| M["Mono⟨Integer⟩<br/>同步变换，仍在原流上"]
    IN -->|"flatMap：mapper 返回 Mono/Publisher"| F["Mono⟨String⟩<br/>异步展开子流（LLM 回复）"]
```

读图要点：分叉点就是"`mapper` 返回什么"这一条规则——返回普通值走 map，返回 Publisher 走 flatMap；走错门（map 里返回 Mono）会得到"Mono 里套 Mono"的嵌套错误（规格见下表）。

**变换三件套规格**（javap 实证，Mono/Flux 同名同签名）：

| 方法 | 签名 | 返回类型约束 | 语义 |
|---|---|---|---|
| `map` | `map(Function<? super T, ? extends V>)` | mapper 返回**普通值** | 逐元素同步变换；在 mapper 里返回 Mono 会得到"Mono 里套 Mono"的嵌套错误 |
| `flatMap` | Flux 版 `flatMap(Function<? super T, ? extends Publisher<? extends R>>)` / Mono 版 `flatMap(Function<? super T, ? extends Mono<? extends R>>)` | mapper 返回 **Publisher/Mono** | 逐元素展开异步子流；Flux 版默认并发 256、**无序**，另有 `(Function, int concurrency)`、`(Function, int, int prefetch)` 重载 |
| `handle` | `handle(BiConsumer<? super T, SynchronousSink<R>>)` | 经 sink 发 0~1 个值 | 同步 map+filter 合体：`sink.next(v)` 发、不发即过滤、`sink.error(e)` 可中止 |

`flatMap` 的并发度参数就是 §3.3 三个"兄弟"的调度旋钮：`concatMap` 串行（内部并发 1）、`flatMapSequential` 并发但按原顺序重排输出。

### 2.4 Mono 错误处理

```java
Mono<String> safe = Mono.fromCallable(() ->       // ★ 一致性修正：原直接 .call().content()（String）挂响应式操作符——先桥成 Mono
        chatClient.prompt().user("你好").call().content())
    // 超时
    .timeout(Duration.ofSeconds(30))
    // 出错时返回默认值
    .onErrorReturn("服务暂时不可用")
    // 出错时降级到备用 Mono
    .onErrorResume(e -> {
        if (e instanceof TimeoutException) {
            return fallbackService.call();  // 返回 Mono<String>
        }
        return Mono.error(e);  // 重新抛出其他错误
    })
    // 出错时重试
    .retryWhen(Retry.backoff(3, Duration.ofSeconds(1))
        .maxBackoff(Duration.ofSeconds(10))
        .jitter(0.5)
    )
    // 最终兜底
    .doOnError(e -> log.error("LLM调用失败", e))
    .doFinally(signal -> log.info("请求结束: {}", signal));
```

**错误处理操作符规格**（javap 实证，Mono/Flux 同名同签名；重载变体一律含 `Class<E>` 按类型 / `Predicate<Throwable>` 按条件两个过滤版）：

| 方法 | 签名要点 | 触发时机 | 语义 |
|---|---|---|---|
| `timeout` | `timeout(Duration)`；另有 `(Duration, Publisher fallback)` 超时换备用流、`(Duration, Scheduler)` 换计时器 | 任意两信号间隔超时 | 抛 `TimeoutException` 使流转 error——**是间隔超时不是总时长** |
| `onErrorReturn` | `(T fallbackValue)` | error 时 | 固定值完成，异常被消费——先 `doOnError` 记录再降级 |
| `onErrorResume` | `(Function<Throwable, ? extends Publisher<T>>)` | error 时 | 切备用流；`(Class<E>, Function<E,...>)` 版只对特定异常降级，其余继续传播 |
| `retryWhen` | `(reactor.util.retry.Retry)` | error 时 | **重新订阅整段上游**，不是只重做出错元素 |

`Retry.backoff(long maxAttempts, Duration minBackoff)` → `RetryBackoffSpec`，链式微调（javap 实证）：`minBackoff/maxBackoff(Duration)`、`jitter(double)`（0~1，默认 0.5）、`transientErrors(boolean)`、`filter(Predicate<Throwable>)`。重试耗尽抛 `Exceptions.retryExhausted` 产物（`isRetryExhausted(Throwable)` 可判）。


## 3. Flux 操作符全解

### 3.1 创建 Flux

```java
// 1. 从已知元素
Flux<Integer> f1 = Flux.just(1, 2, 3);
Flux<Integer> f2 = Flux.range(1, 100);         // 1 到 100
Flux<String> f3 = Flux.fromIterable(List.of("a", "b", "c"));
Flux<String> f4 = Flux.fromArray(new String[]{"x", "y", "z"});

// 2. 间隔创建
Flux<Long> f5 = Flux.interval(Duration.ofSeconds(1));  // 0, 1, 2, ... 每秒一个

// 3. 空 Flux
Flux<Object> f6 = Flux.empty();

// 4. 从 Supplier
Flux<String> f7 = Flux.generate(
    () -> 0,                                           // 初始状态
    (state, sink) -> {
        sink.next("Value " + state);                   // 发送元素
        if (state == 10) sink.complete();
        return state + 1;                              // 新状态
    }
);

// 5. 从 Stream
Flux<String> f8 = Flux.fromStream(() -> Files.lines(Path.of("file.txt")));

// 6. 合并多个源
Flux<String> f9 = Flux.concat(mono1, mono2);  // 顺序连接
```

**Flux 创建方法规格**（reactor-core 3.8.6，javap 实证）：

| 方法 | 参数 | 返回值 | 语义与陷阱 |
|---|---|---|---|
| `Flux.just(T...)` | 可变参数值 | `Flux<T>` | 同 `Mono.just`：组装期已捕获全部值 |
| `Flux.range(int start, int count)` | 起始值与个数 | `Flux<Integer>` | 同步产生 count 个递增整数 |
| `Flux.fromIterable(Iterable)` / `fromArray(T[])` | 已有集合/数组 | `Flux<T>` | 订阅后逐个发射 |
| `Flux.interval(Duration period)` | 间隔；另有 `(initialDelay, period)`、`(…, Scheduler)` 重载 | `Flux<Long>` | 订阅时起每 period 发 0,1,2…**无限流**，跑在 parallel 调度器 |
| `Flux.fromStream(Stream)` / `fromStream(Supplier<Stream>)` | 流或流工厂 | `Flux<T>` | Stream 只能消费一次——**多订阅场景必须用 Supplier 版** |
| `Flux.generate(Callable<S>, BiFunction<S, SynchronousSink<T>, S>)` | 初始状态 + `(state, sink) -> newState` | `Flux<T>` | 同步逐个生成，每轮只许 `sink.next` 一次；另有单 Consumer 简版 |
| `Flux.empty()` | — | `Flux<T>` | 空完成 |
| `Flux.concat(Publisher...)` | 多个源 | `Flux<T>` | 顺序连接：等前一个 complete 才订下一个 |

### 3.2 Spring AI 中的 Flux

Spring AI 的 `ChatClient.stream()` 返回 `Flux`——LLM 流式输出的每个 token 作为一个元素：

```java
Flux<String> tokenStream = chatClient.prompt()
    .user("写一首关于春天的诗")
    .stream()
    .content();
// Flux<String>：每个元素是 LLM 生成的一个 chunk
// 例如：["春", "风", "又", "绿", "江", "南", "岸", ...]
```

### 3.3 Flux 变换操作符

```java
// === 基本变换 ===

// map：逐元素同步变换
Flux<Integer> lengths = Flux.just("hello", "world", "ai")
    .map(String::length);  // [5, 5, 2]

// flatMap：逐元素异步变换（无序）
Flux<String> results = Flux.just("q1", "q2", "q3")
    .flatMap(query -> callLlmAsync(query)  // 返回 Mono<String>
        .subscribeOn(Schedulers.parallel()),
        2  // 并发度：同时最多 2 个
    );

// concatMap：逐元素异步变换（有序，等待前一个完成）
Flux<String> ordered = Flux.just("q1", "q2", "q3")
    .concatMap(query -> callLlmAsync(query));

// flatMapSequential：异步但最终有序
Flux<String> fastOrdered = Flux.just("q1", "q2", "q3")
    .flatMapSequential(query -> callLlmAsync(query));
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    IN["输入 A, B, C<br/>（每个都要调 LLM）"] --> FM["flatMap<br/>3 路并发"]
    IN --> CM["concatMap<br/>串行等待"]
    IN --> FMS["flatMapSequential<br/>3 路并发 + 缓冲重排"]
    FM -->|"谁先完成谁先发"| OUT1["输出：B A C（顺序不定，最快）"]
    CM -->|"A 完成才发 B"| OUT2["输出：A B C（严格有序，最慢）"]
    FMS -->|"完成进缓冲，按原序发"| OUT3["输出：A B C（有序且快）"]
```

| 操作符 | 并发 | 输出顺序 | 速度 |
|--------|------|---------|------|
| `flatMap` | 并发（默认 256） | **无序** | 最快 |
| `concatMap` | 串行（内部并发 1） | 有序 | 最慢（慢源阻塞后续） |
| `flatMapSequential` | 并发 | 有序（缓冲重排） | 快 |

读图要点：三者对同一输入的"分发策略"不同——要不要并发、要不要等顺序。Agent 批量调 LLM 时，`flatMap` 用于"谁快用谁"，`flatMapSequential` 用于"要快但结果必须按问题顺序回填"，`concatMap` 用于"下游扛不住并发/必须严格串行"（如限流场景）。

### 3.4 Flux 过滤操作符

```java
// filter：条件过滤
Flux<Integer> evens = Flux.range(1, 10)
    .filter(n -> n % 2 == 0);  // [2, 4, 6, 8, 10]

// distinct：去重
Flux<String> unique = Flux.just("a", "b", "a", "c", "b")
    .distinct();  // ["a", "b", "c"]

// take：取前 N 个
Flux<Integer> first3 = Flux.range(1, 100)
    .take(3);  // [1, 2, 3]

// takeUntil：取到条件满足
Flux<Integer> taken = Flux.range(1, 100)
    .takeUntil(n -> n > 5);  // [1, 2, 3, 4, 5, 6]

// skip：跳过前 N 个
Flux<Integer> after2 = Flux.range(1, 10)
    .skip(2);  // [3, 4, 5, 6, 7, 8, 9, 10]

// next：只取第一个
Mono<Integer> first = Flux.range(1, 10)
    .next();  // Mono(1)

// last：只取最后一个
Mono<Integer> end = Flux.range(1, 10)
    .last();  // Mono(10)
```

**过滤操作符规格**（javap 实证）：

| 方法 | 签名要点 | 返回值 | 语义与陷阱 |
|---|---|---|---|
| `filter` | `filter(Predicate<? super T>)` | `Flux<T>` | 谓词不过关的元素被丢弃，流继续 |
| `distinct` | `distinct()`；另有 `(Function keyExtractor)` 按键去重 | `Flux<T>` | 内部缓存见过的 key——**无限流会内存膨胀** |
| `take` | `take(long n)`；另有 `(long, boolean limitRequest)` 控上游请求量、`(Duration)` 时间窗版 | `Flux<T>` | 取够即向上游 cancel；boolean=true 向上游只请求 n（取够连请求带生产一起停），false=向上游要无限量、发出 n 个才取消——与谓词无关 |
| `takeUntil` | `takeUntil(Predicate)` | `Flux<T>` | **谓词首次为真的那个元素包含在内**，之后全弃 |
| `takeUntilOther` | `takeUntilOther(Publisher<?>)` | `Flux<T>` | 另一源发来首个信号（含完成）即停——§3.6 用它接完成信号 |
| `skip` | `skip(long n)`；另有 `(Duration)` 时间版 | `Flux<T>` | 跳过前 n 个 |
| `next` / `last` | 无参（`last(T defaultValue)` 空流兜底版） | `Mono<T>` | `next` 取首元素后取消上游；`last` 必须等流完才能给值 |

<!-- ★ 一致性修正（2026-10-22 sources jar 实证）：上表 take 行原写"(long, boolean) 取到谓词前/后"系误读——sources javadoc 中第二参为 limitRequest（限上游请求量开关），与谓词无关。 -->

### 3.5 Flux 组合操作符

```java
// merge：合并多个 Flux（交错，按时间顺序）
Flux<String> merged = Flux.merge(
    Flux.just("A1", "A2").delayElements(Duration.ofMillis(100)),
    Flux.just("B1", "B2").delayElements(Duration.ofMillis(50))
);
// 输出可能: B1, A1, B2, A2（按到达顺序）

// concat：顺序连接（等前一个完成）
Flux<String> concatenated = Flux.concat(
    Flux.just("A1", "A2"),
    Flux.just("B1", "B2")
);
// 输出: A1, A2, B1, B2

// zip：按位置配对
Flux<String> zipped = Flux.zip(
    Flux.just("A", "B", "C"),
    Flux.just("1", "2", "3"),
    (letter, number) -> letter + number
);
// 输出: A1, B2, C3

// combineLatest：任一更新就组合
Flux<String> latest = Flux.combineLatest(
    Flux.interval(Duration.ofMillis(100)).take(3),  // 0, 1, 2
    Flux.interval(Duration.ofMillis(150)).take(2),  // 0, 1
    (a, b) -> "a=" + a + ",b=" + b
);
// 每当任一源发出，就组合最新的值
```

**组合操作符规格**（javap 实证）：

| 方法 | 签名要点 | 输出顺序 | 关键差异 |
|---|---|---|---|
| `merge` | `merge(Publisher...)`；另有 `(int concurrency, Publisher...)` | **交错**，按实际到达顺序 | 各源同时被订阅并发生产；`(Publisher<Publisher>, int, int)` 版可控并发与预取 |
| `concat` | `concat(Publisher...)` / `(Iterable)` / `(Publisher<Publisher<T>>)` | 严格按源顺序 | 等前一个 complete 才订下一个——**慢源会阻塞后面的源** |
| `zip` | `zip(Publisher, Publisher[, BiFunction])`；8 元封顶 | 按位置一一配对 | **最短的源耗尽即整体完成**（空短路），多余元素被丢 |
| `combineLatest` | `(Publisher, Publisher, BiFunction)`；另有数组/预取重载 | 任一源更新就发一次 | 每次用**各源最新值**组合；任一源空完成则整体空完成 |
| 实例版 `mergeWith` / `concatWith` | `(Publisher<? extends T>)` | 同 merge/concat | 在已有管线上追加源，等价于静态版二元形式 |

§3.6 会用到的 `takeUntilOther(Publisher<?>)` 也属组合家族：完成信号源发来首个信号即终止主流。

### 3.6 SSE 流式输出中的组合实战

```java
// Agent 场景：合并 LLM 输出流 + 心跳流，保证连接不超时
@GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> streamWithHeartbeat(@RequestParam String query) {

    // LLM 输出流
    Flux<ServerSentEvent<String>> dataStream = chatClient.prompt()
        .user(query)
        .stream()
        .content()
        .map(chunk -> ServerSentEvent.<String>builder()
            .event("data")
            .data(chunk)
            .build());

    // 心跳流：每 15 秒发一个心跳
    Flux<ServerSentEvent<String>> heartbeat = Flux.interval(Duration.ofSeconds(15))
        .map(i -> ServerSentEvent.<String>builder()
            .event("heartbeat")
            .data("ping")
            .build());

    // 合并两个流
    return Flux.merge(dataStream, heartbeat)
        .takeUntilOther(completionSignal);  // 完成信号到来时停止
}
```


## 4. 时间与调度操作符

### 4.1 调度器（Scheduler）

```java
// Schedulers.parallel()：CPU 密集型，线程数 = CPU 核心数
// Schedulers.boundedElastic()：I/O 密集型，适合阻塞调用
// Schedulers.single()：单线程
// Schedulers.immediate()：当前线程

// publishOn：改变后续操作符的执行线程
Flux.range(1, 10)
    .publishOn(Schedulers.parallel())  // 后面的 map 在 parallel 线程执行
    .map(n -> transform(n))
    .publishOn(Schedulers.boundedElastic())  // 后面的操作在 boundedElastic
    .map(n -> blockingCall(n));

// subscribeOn：改变源的数据生产线程
Flux.fromCallable(() -> blockingDbCall())
    .subscribeOn(Schedulers.boundedElastic())  // 从源头就切换线程
    .map(result -> process(result));  // 也在 boundedElastic

// 在 Spring AI 中，LLM 调用通常是 I/O 操作
Mono<String> llmCall = Mono.fromCallable(() ->
        chatClient.prompt().user("query").call().content()
    )
    .subscribeOn(Schedulers.boundedElastic());
```

**调度器与切换操作符规格**（reactor-core 3.8.6，javap 实证）：

| 工厂（`Schedulers` 静态方法） | 线程画像 | 典型用途 |
|---|---|---|
| `parallel()` | CPU 核数条常驻（`DEFAULT_POOL_SIZE` 实测 = 核数） | 纯计算变换 |
| `boundedElastic()` | 上限 10 × CPU 核数、队列 100k（实测常量），默认平台线程 | **隔离阻塞调用** |
| `single()` | 全局单线程复用（另有 `single(Scheduler)` 包装版） | 严格串行 |
| `immediate()` | 不切线程，当前线程直跑 | 测试/关闭切换 |
| `fromExecutorService(ExecutorService)` | 包装自建池 | 对接遗留线程池 |

| 切换操作符 | 签名 | 影响范围 |
|---|---|---|
| `subscribeOn` | `(Scheduler)`；另有 `(Scheduler, boolean)` | 源头发射线程；放链条任意位置效果相同，多次出现时**最靠近源头者生效** |
| `publishOn` | `(Scheduler)`；另有 `(Scheduler, int prefetch)` | 它之后所有操作符的线程；`prefetch` = 下游向上游预取量，默认 256 |

### 4.2 时间操作符

```java
// delayElements：每个元素延迟
Flux<String> delayed = Flux.just("A", "B", "C")
    .delayElements(Duration.ofSeconds(1));  // 每个元素延迟 1 秒

// interval：固定速率产生
Flux<Long> ticker = Flux.interval(Duration.ofSeconds(5));  // 每 5 秒产生一个

// timeout：超时
Mono<String> withTimeout = chatClient.prompt()
    .user("query")
    .call()
    .content()
    .timeout(Duration.ofSeconds(30))
    .onErrorResume(TimeoutException.class, e ->
        Mono.just("LLM 响应超时")
    );

// elapsed：附带时间戳
Flux<String> withTime = Flux.just("A", "B", "C")
    .elapsed()  // 变成 Flux<Tuple2<Long, String>>，Long 是距上一元素的毫秒数
    .map(t -> t.getT2() + " (+" + t.getT1() + "ms)");
```

**时间操作符规格**（javap 实证）：

| 方法 | 签名要点 | 语义 |
|---|---|---|
| `delayElements` | `delayElements(Duration)`；另有 `(Duration, Scheduler)` | 每元素延迟后发射——天然限速器，跑在 parallel 调度器的定时器上 |
| `interval` | `interval(Duration)`；另有初始延迟版 | 固定速率无限流（§3.1 已列） |
| `timeout` | `timeout(Duration)`；另有 `(Duration, Publisher fallback)` 超时换备用流 | 信号间隔超限即 error（`TimeoutException`），是间隔不是总时长 |
| `elapsed` | `elapsed()`；另有 `(Scheduler)` | `Flux<Tuple2<Long, T>>`：`getT1()` = 距上一元素的毫秒数 |


## 5. 副作用操作符（Side Effects）

副作用操作符不改变数据流，用于"旁路"执行日志、缓存、指标等：

```java
Flux<String> pipeline = chatClient.prompt()
    .user("query")
    .stream()
    .content()
    // 每个元素到达时执行
    .doOnNext(chunk -> {
        log.debug("收到 chunk: {}", chunk);
        metricsCounter.increment();
    })
    // 流完成时执行
    .doOnComplete(() -> {
        log.info("LLM 输出完成");
    })
    // 流出错时执行
    .doOnError(e -> {
        log.error("LLM 输出错误", e);
        errorCounter.increment();
    })
    // 订阅时执行
    .doOnSubscribe(subscription -> {
        log.info("开始订阅 LLM 输出");
    })
    // 最终（无论成功失败）执行
    .doFinally(signal -> {
        log.info("流结束: {}", signal);  // ON_COMPLETE, ON_ERROR, CANCEL
        requestTimer.record(System.nanoTime() - startTime, TimeUnit.NANOSECONDS);
    });
```

```mermaid
sequenceDiagram
    autonumber
    participant F as 框架（订阅者）
    participant P as 管道（LLM 流）

    F->>P: subscribe()
    Note over P: doOnSubscribe 触发
    loop 每个 chunk
        P-->>F: onNext(chunk)
        Note over P: doOnNext 触发（日志/计数）
    end
    alt 正常完成
        P-->>F: onComplete
        Note over P: doOnComplete 触发
    else 出错
        P-->>F: onError(e)
        Note over P: doOnError 触发
    end
    Note over P,F: doFinally 必达（含 CANCEL），记耗时/清理在这
```

读图要点：副作用钩子挂在信号通道上，不改变数据——订阅一次、每元素一次、终止一次、`doFinally` 无论走哪条路（成功/失败/取消）都必达，所以耗时统计和资源清理只信它。

**副作用操作符规格**（javap 实证，Mono/Flux 同名同签名；都返回原流、不改数据）：

| 方法 | 签名要点 | 触发时机 |
|---|---|---|
| `doOnSubscribe` | `(Consumer<? super Subscription>)` | 订阅建立时 |
| `doOnRequest` | `(LongConsumer)` | 下游每次 `request(n)`——**观察背压供需差的唯一钩子**（n 是本次请求量） |
| `doOnNext` | `(Consumer<? super T>)` | 每个元素到达时 |
| `doOnComplete` | `(Runnable)` | 正常完成时 |
| `doOnError` | `(Consumer<? super Throwable>)`；另有 `(Class<E>, Consumer<E>)` 按类型版 | 出错时 |
| `doOnCancel` | `(Runnable)` | 被取消时（页面关闭、`take` 取够） |
| `doFinally` | `(Consumer<SignalType>)` | 终止后（含取消），无论成败必达 |

`SignalType` 全部取值（javap 实证）：`SUBSCRIBE / REQUEST / CANCEL / ON_SUBSCRIBE / ON_NEXT / ON_ERROR / ON_COMPLETE / AFTER_TERMINATE / CURRENT_CONTEXT / ON_CONTEXT`——`doFinally` 常见收到的是后六者中的终止类信号。


## 6. 冷流与热流：publish / share / cache 家族

### 6.1 一条数据的旅程差异

同一个 `Flux`，冷热之差决定"第二次订阅会发生什么"。先看冷流——每个订阅者各触发一次完整生产：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph cold["冷流：N 次订阅 = N 次生产"]
        C0["chatClient.stream()<br/>冷源"] -->|"订阅 1 → 触发生产"| C1["订阅者1<br/>（LLM 调用 ①）"]
        C0 -->|"订阅 2 → 再次生产"| C2["订阅者2<br/>（LLM 调用 ②）"]
    end
```

热流则把生产与订阅解耦——数据独立存在，订阅只是"接喇叭"：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph hot["热流：单次生产，多方共享"]
        H0["单次生产<br/>（LLM 调用 ①，仅一次）"] -->|"广播同一份"| H1["订阅者1"]
        H0 -->|"广播同一份"| H2["订阅者2"]
    end
```

两图对照：`just/fromIterable/create/WebClient 调用`都是冷的——两次订阅 = **两次真实副作用**（两次 LLM 调用、两次计费）；`Sinks` 的 `asFlux()`、`Flux.share()` 之后都是热的——错过就错过（replay 系除外）。

**Agent 场景的典型翻车**：一个会话里两个组件都订阅了 `chatClient.stream()` 的返回值 → 模型被调了两次、两个组件收到**不同**的回答。副作用唯一性是冷热流问题的第一动因。

### 6.2 把冷流转热：三个档位（全部 javap 实证，reactor-core 3.8.6）

```java
// Flux 上的入口
public ConnectableFlux<T> publish();            // 挂起订阅，等 connect()
public ConnectableFlux<T> replay();             // publish + 重放全部历史
public ConnectableFlux<T> replay(int history);  // 重放最近 n 条
public ConnectableFlux<T> replay(Duration ttl); // 重放 TTL 内历史
public Flux<T> share();                         // publish().refCount(1)：最常用
public Flux<T> cache();                         // 订阅前预取并缓存全部
public Flux<T> cache(int history);
public Flux<T> cache(Duration ttl);

// ConnectableFlux 上的控制（实证）
public Disposable connect();                    // 手动点火：从此刻开始，后来的订阅者只能收到之后的数据
public Flux<T> autoConnect(int n);              // 第 n 个订阅者到达时自动点火
public Flux<T> refCount();                      // 订阅者归零 → 断开上游；再来 → 重新订阅（重新生产！）
public Flux<T> refCount(int n, Duration grace); // 归零后宽限期内不断开
```

三档选型：

| 手段 | 语义 | 什么时候用 |
|---|---|---|
| `share()` | `publish().refCount()`：**有订阅才生产，订阅归零就停**；每个订阅周期重放一次生产 | 一个请求内多个观察者共享同一次 LLM 调用（日志、SSE、缓存三个消费者） |
| `replay(n)` + `connect()` | 热广播 + 迟到者补看 n 条 | 直播型：先启动生产，页面随到随看（与 [教程 03-WebFlux与响应式编程/03-Sinks详解 §4.3] `replay().limit()` 相对——Sinks 版数据从命令式世界来） |
| `cache(ttl)` | 首次订阅触发生产，结果缓存 ttl，后来的直接回放 | **LLM 结果短时缓存**：10 秒内同 prompt 的重复请求不再打模型 |

```java
// share()：一次 LLM 调用，三方共享
Flux<String> shared = chatClient.prompt().user(q).stream()
        .chatResponse()
        .map(r -> r.getResult().getOutput().getText())
        .share();                       // 在 share 之后的分叉才共享
shared.subscribe(sseSink::tryEmitNext);  // 触发真实调用
shared.subscribe(log::debug);            // 同一份数据，不重复调用

// cache(ttl)：10 秒同题免打模型
Flux<String> cached = askLlm(q).cache(Duration.ofSeconds(10));
cached.subscribe();   // 真调用
cached.subscribe();   // 命中缓存回放，0 成本
```

### 6.3 share/cache 与 Sinks 的分界线

两者都能"多订阅者共享一份数据"，分界在**生产的触发方式**（呼应 [教程 03-WebFlux与响应式编程/03-Sinks详解 §10.1] 的对比表）：

- 生产能表达为"订阅驱动的管道"（副作用随订阅起止）→ `share/cache`，声明式、自动管理生命周期
- 生产来自**管道外部**（回调、别的线程、别的请求）→ Sinks，热源独立于任何订阅存在

「Sinks 全家族与更细的对比？→ [教程 03-WebFlux与响应式编程/03-Sinks详解]」


## 7. 背压（Backpressure）基础

Flux 的消费者可以通过 `request(n)` 控制上游的生产速率——这就是背压：

```java
// 自定义订阅者控制拉取速率
tokenStream.subscribe(new BaseSubscriber<String>() {
    @Override
    protected void hookOnSubscribe(Subscription subscription) {
        request(10);  // 初始请求 10 个
    }

    @Override
    protected void hookOnNext(String value) {
        process(value);
        request(5);  // 处理完一批再请求 5 个
    }
});

// onBackpressureBuffer：缓冲
Flux.range(1, 1000000)
    .onBackpressureBuffer(1000)  // 缓冲 1000 个
    .subscribe(i -> { if (i % 100000 == 0) System.out.println("已发射(缓冲): " + i); });

// onBackpressureDrop：丢弃
Flux.interval(Duration.ofMillis(1))
    .onBackpressureDrop(dropped -> log.warn("丢弃: {}", dropped))
    .subscribe(i -> System.out.println("背压丢弃策略收到: " + i));

// onBackpressureLatest：只保留最新
Flux.interval(Duration.ofMillis(10))
    .onBackpressureLatest()
    .subscribe(i -> System.out.println("Latest 保留最新值: " + i));
```

> 背压的深入讨论见 [02-背压与流量控制](02-背压与流量控制.md)。


## 8. 完整实战：Agent 流式推理管线

把所有操作符组合起来，构建一个生产级的 Agent 流式推理管线：

```java
@Service
public class AgentStreamingService {

    private final ChatClient chatClient;
    private final MeterRegistry meters;
    private final ChatMemory chatMemory;

    public Flux<ServerSentEvent<String>> stream(String sessionId, String userQuery) {
        long startTime = System.nanoTime();

        return chatClient.prompt()
            .system("你是一个专业的 AI 助手。")
            .user(userQuery)
            .advisors(a -> a.param("chatId", sessionId))  // 记忆 Advisor
            .stream()
            .content()
            // 副作用：日志 + 指标
            .doOnSubscribe(sub -> log.info("[{}] 开始流式推理", sessionId))
            .doOnNext(chunk -> meters.counter("agent.stream.tokens").increment())
            .doOnError(e -> {
                log.error("[{}] 流式推理失败", sessionId, e);
                meters.counter("agent.stream.errors").increment();
            })
            .doFinally(signal -> {
                long elapsed = System.nanoTime() - startTime;
                meters.timer("agent.stream.duration").record(elapsed, TimeUnit.NANOSECONDS);
                log.info("[{}] 流式推理结束: {} in {}ms", sessionId, signal,
                    elapsed / 1_000_000);
            })
            // 超时保护
            .timeout(Duration.ofSeconds(60))
            // 错误降级
            .onErrorResume(e -> Flux.just(
                "[错误] 推理过程出现问题，请重试: " + e.getMessage()
            ))
            // 合并心跳（防止代理超时断开）
            .mergeWith(
                Flux.interval(Duration.ofSeconds(15))
                    .map(i -> "❤")  // 心跳标记
                    .takeUntilOther(
                        Mono.delay(Duration.ofSeconds(60))  // 心跳最长发 60 秒
                    )
            )
            // 转为 SSE 格式
            .map(chunk -> {
                if ("❤".equals(chunk)) {
                    return ServerSentEvent.<String>builder()
                        .event("heartbeat")
                        .data("ping")
                        .build();
                } else {
                    return ServerSentEvent.<String>builder()
                        .event("data")
                        .data(chunk)
                        .build();
                }
            })
            // 完成事件
            .concatWith(
                Mono.just(ServerSentEvent.<String>builder()
                    .event("done")
                    .data("[DONE]")
                    .build())
            );
    }
}
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    S1["stream() 取 content<br/>Flux<String> 原始 chunk"] -->|"逐 chunk 旁路观测，流形态不变"| S2["弹性层<br/>timeout(60s) + onErrorResume 降级"]
    S2 -->|"Flux<String>（存活保证）"| S3["mergeWith 心跳流<br/>每 15s 一个 ❤"]
    S3 -->|"混合流：chunk / ❤"| S4["map → SSE 格式<br/>按内容分派 data/heartbeat"]
    S4 -->|"Flux<SSE>"| S5["concatWith done<br/>结束标记收尾"]
```

读图要点：这张图是**数据管道**——每条边标注的是该段之后"流里装的是什么形态"，这是表格表达不了的（表格列得出操作符清单，列不出形态在哪一步变了）。§8 代码从上到下正对着这五个阶段。


## 9. 常见陷阱

### 9.1 忘记 subscribe

```java
// 问题：声明了但没订阅，什么都不会发生
chatClient.prompt()
    .user("你好")
    .call()
    .content()
    .doOnNext(r -> log.info("收到: {}", r));
// 没有任何输出！需要 .subscribe()

// 修复：在 WebFlux Controller 中返回 Mono/Flux 即可，框架会自动订阅
@GetMapping("/ask")
public Mono<String> ask() {
    return chatClient.prompt()  // 框架负责 subscribe
        .user("你好")
        .call()
        .content();
}
```

### 9.2 在 flatMap 中调用 block()

```java
// 问题：在 reactive 链中调用 block() 会阻塞 Event Loop 线程
Flux.range(1, 10)
    .flatMap(n -> {
        String result = blockingCall(n);  // 阻塞调用
        return Mono.just(result);         // 包成 Mono 仍然阻塞
    });

// 修复：用 fromCallable + subscribeOn
Flux.range(1, 10)
    .flatMap(n -> Mono.fromCallable(() -> blockingCall(n))
        .subscribeOn(Schedulers.boundedElastic())  // 在专用线程池阻塞
    );
```

### 9.3 错误被吞没

```java
// 问题：onErrorReturn 会吞没所有错误信息
chatClient.prompt().user("你好").stream().content()  // ★ 一致性修正：原 call().content() 返回 String 挂不了操作符，改 stream() 路（Flux<String>）
    .onErrorReturn("默认值");  // 你永远不知道为什么失败

// 修复：先记录再降级
chatClient.prompt().user("你好").stream().content()  // ★ 同上
    .doOnError(e -> log.error("调用失败", e))  // 记录错误
    .onErrorReturn("默认值");                   // 再降级
```

### 9.4 在 EventLoop 上 block()：fail-fast 异常与真死锁

§9.2 讲的是"链中混进阻塞 IO"，这一坑是它的孪生兄弟：**链末端直接 `.block()`**——在 WebFlux 的 controller（或任何跑在 EventLoop 线程上的代码；EventLoop 就是 Netty 专职"给上千个连接跑回调"的那条事件线程）里，把异步流"同步等出结果"：

```java
// 问题：controller 里对流调用 blockLast()，线程是 reactor-http-nio-*（EventLoop）
@GetMapping("/ask")
public String ask() {
    String answer = chatClient.prompt()
        .user("你好")
        .stream()
        .content()
        .blockLast();  // ★ 坑：在 EventLoop 线程上同步等异步结果
    return answer;
}
```

真实行为（reactor-core 3.8.6 实测复现）：Reactor **fail-fast（快速失败）**——当场抛 `IllegalStateException`，报错原文一字不差是 `block()/blockFirst()/blockLast() are blocking, which is not supported in thread reactor-http-nio-1`。判定点在源码 `BlockingSingleSubscriber.blockingGet()` 首行：`Schedulers.isInNonBlockingThread()` 为真即抛，判据是"线程 implements 了 `NonBlocking` 接口，或被 `registerNonBlockingThreadPredicate` 注册过"——Netty 的全部 EventLoop 线程都在名单上。它拦你，是因为不拦的下场更糟：线程被 block 挂起等信号，而产出信号的网络回调排的正是**同一条** EventLoop 的任务队——等的人正是干活的人，**信号永远来不了，死锁**。

三个实测细节，别踩第二次：

- `Mono.just(x)` 这类**同步就绪**的源在 EventLoop 上 block() **不抛**——值已在手，实现（`MonoJust` 是 `ScalarCallable`，block() 被覆写为直接返回字段）根本不进入等待路径。这不是豁免通道：真实业务 block 的是网络流，一测就炸。
- 在**自建普通线程**上 block() 不抛（不在 NonBlocking 名单）——它会真阻塞，这正是隐蔽死锁的温床：上游恰好依赖这条线程生产，你把它 block 住 → 永远等不到。
- 修法不是"换个线程 block"，是**别在响应式代码里 block**：流返回给框架订阅；真要同步结果的合法场所只有 `main` 方法与 JUnit 测试（你本来就是同步调用方）。

```java
// 修复：把流交给框架订阅（WebFlux 看到 Flux 返回值即自动订阅、逐帧推给客户端）
@GetMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> ask() {
    return chatClient.prompt().user("你好").stream().content();
}
```

链中"等待"语义的正确载体是 `timeout(Duration)`（等太久就 error）与 flatMap/map 的续接，不是 block。线程模型与 EventLoop 铁律全貌 → [教程 03-WebFlux与响应式编程/06-线程模型与调度器]。

### 9.5 lambda 里 try-catch 吞异常：onError 通道被拦腰截断

Reactor 的数据走**两条通道**：`onNext` 送数据、`onError` 送错误——§2.4 那条弹性链（`onErrorResume`/`retryWhen`/`doOnError`）全部只活在 onError 通道上。本坑是在 `map` 的 lambda 里用命令式 try-catch"处理"异常：

```java
// 问题：异常被 catch 吞进日志，永远进不了 onError 通道
Flux<String> chunks = tokenStream
    .map(chunk -> {
        try {
            return parse(chunk);
        } catch (Exception e) {
            log.error("解析失败", e);  // 吞了——链继续跑
            return "";                 // 占位值当真数据往下游送
        }
    })
    .onErrorResume(e -> Flux.just("[降级]"))               // 永不触发：异常没到过 onError
    .retryWhen(Retry.backoff(3, Duration.ofSeconds(1)));   // 永不触发
```

看起来"稳"，实际后果相反：下游的降级、重试、错误指标**全部失灵**，脏占位值混着真数据继续流。3.8.6 实测复现：map 里吞掉异常 → `onErrorResume` 收不到任何东西；同样代码让异常往外抛 → `onErrorResume` 立刻接住。再补一个细节：catch 里返回 `null` 也躲不掉——Reactor 会把"mapper 返回了 null"本身转成 `NullPointerException` 错误信号（消息原文 `The mapper [...] returned a null value.`）照样进 onError——null 在 Reactor 里不是合法元素。

先看吞掉异常时的命运——异常死在数据通道里，弹性链全程失明：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph swallow["❌ try-catch 吞掉：异常死在数据通道"]
        A1["map lambda 抛出 RuntimeException"] --> A2["被 catch 捕获"]
        A2 --> A2a["打日志（仅此而已）"]
        A2 --> A2b["返回空串占位"]
        A2b --> A3["空串混进 onNext 数据通道流向下游"]
        A3 -.->|"错误信号从未发出"| A4["onErrorResume / retryWhen 全部失灵"]
    end

    style swallow fill:#ffebee
```

再看让异常往外抛时——Reactor 把它转成 onError 信号，弹性链全线接得住：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph correct["✅ 往外抛：异常切入 onError 通道"]
        B1["map lambda 抛出 RuntimeException"] --> B2["Reactor 接住并转为 onError 信号"]
        B2 --> B3["onError 通道"]
        B3 --> B3a["onErrorResume 降级"]
        B3 --> B3b["retryWhen 重试"]
        B3 --> B3c["doOnError 记录"]
    end

    style correct fill:#e8f5e9
```

两图对照就是"两条通道"心智模型：`onNext` 送数据、`onError` 送错误——§2.4 那条弹性链全部只活在 onError 通道上；try-catch 把异常截留在数据通道里，弹性链自然全体失灵。

修复按意图二选一：

```java
// 修法一：想整链降级/重试——就让它抛，Reactor 自动把 lambda 内异常转为 onError 信号
Flux<String> chunks = tokenStream
    .map(this::parse)                                  // 抛异常 = 切入 onError 通道
    .onErrorResume(e -> Flux.just("[降级]"));          // 这次接得住了

// 修法二：想"处理了继续走"——用 handle，把降级变成显式决定而非掩盖
Flux<String> chunks = tokenStream
    .handle((chunk, sink) -> {
        try {
            sink.next(parse(chunk));                   // 正常：发变换值（每轮至多一次 next）
        } catch (Exception e) {
            log.error("单 chunk 解析失败，跳过", e);     // 记了日志，也不瞒下游
            sink.next("[此段不可读]");                  // 占位是明说的决定
        }
    });
```

判据一句话：lambda 里 try-catch 只在"**处理完继续跑**"（坏一个 chunk 不影响其余）时合法；要整链降级/重试，就让异常飞进 onError 通道。WebFlux 全链异常传播、流中断后的部分结果处理 → [教程 15-架构师进阶/16-响应式错误处理]。

### 9.6 框架不替你订阅的死角：§9.1 的另一半

§9.1 的修法是"返回给 WebFlux 框架，它替你订阅"。本坑是同一枚硬币的反面：**代码不在 controller 返回值位置时，没人替你订阅**——Mono/Flux 是惰性的，声明只是把流水线装好，`subscribe()` 才是电闸。三个高频死角：

```java
// 死角 1：@PostConstruct 预热——方法会被调用，但没人订阅
@PostConstruct
public void warmUp() {
    chatClient.prompt().user("预热一下")
        .call()
        .content()
        .doOnNext(s -> log.info("预热完成: {}", s));  // ★ 少了 .subscribe()——预热永远不会发生，且无报错
}

// 死角 2：普通 service 方法，调它的是非响应式代码——流在交接处消失
public void saveSummary(String sessionId, String summary) {
    auditClient.log(sessionId, summary)          // 假设返回 Mono<Void>
        .doOnSuccess(v -> log.info("已记录"));   // 声明了链，既没 return 也没 subscribe——审计不会发生
}

// 死角 3：赋值给变量"待会用"——变量自己也不会跑
Mono<String> pending = askLlm("你好");  // 此刻流水线零动静（这不是 bug）
pending.doOnNext(s -> log.info(s));     // 依然零动静
// 必须 pending.subscribe() 或把它 return 上交；而且每次订阅都触发一次真实调用（冷流语义，§6.1）
```

一条判据随身带：**写完每条链问一句"谁订阅"**——返回给 WebFlux 框架，它订阅；交给非响应式调用方，订阅点就断了，要么一路 return 上交，要么自己 `subscribe()`（需要处理结果/错误就给 `subscribe(v -> ..., err -> ...)` 两参版）。另注意组装期与订阅期的分界：`Mono.just(expensive())` 在声明行就执行了 `expensive()`（§2.1 规格表首行），含 `fromSupplier`/`fromCallable` 的链要订阅才执行——"什么没跑"与"什么已经跑了"在不同时间线上。

亲手把这个坑跑出来？→ [教程 04-Reactor响应式实操/01-创建与惰性求值]（IDE 绿三角即跑，控制台见真实输出）。



## 10. 企业级应用场景

> **本节做什么**：前文把操作符当"零件"逐个讲清了规格；本节把零件装进真实企业的"机器"里——每个行业现场卡在哪里、靠哪个操作符接住、demo 跑起来长什么样。与 §11「适用/不适用」的分工：那边是选型判断题，本节是行业现场题——读完你应该能对着任何业务流水线说出"哪一段该用哪个操作符"。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个操作符接住 |
|---|---|---|---|
| 金融风控·贷前审批 | 一次审批并行查征信、黑名单、限额三路外部服务，客户在页面干等 | 串行查延迟求和；报告又要求按固定顺序生成 | `flatMap` 并发查（谁快用谁）；报告按原序回填 → `flatMapSequential`（§3.3） |
| 客服平台·批量工单 AI 摘要 | 几百条历史工单逐条调 LLM 生成摘要 | 下游限并发，全量并发会被打爆限流 | `flatMap(mapper, 并发度)` 旋钮拧小；必须严格串行 → `concatMap`（§3.3） |
| 监控告警·值班大屏汇聚 | 主机/网络/应用三路告警实时汇入同一条值班流 | 三源节奏不同，处理要求"到一条处理一条" | `merge` 交错合并（§3.5） |
| 行情/IoT·双传感器配对存档 | 温度与湿度两路数据要按位置配对写库 | 两路速率不同步，逐条手工对齐易错 | `zip` 按位配对——最短源耗尽整体完成（§3.5） |
| 监控大屏·多指标联动面板 | 任一指标刷新就要重算组合视图（如"错误率×QPS"） | 手写"等两个都更新"的并发逻辑复杂 | `combineLatest`：任一源更新即用各源最新值组合（§3.5） |
| API 网关·下游抖动治理 | 下游服务偶发超时、网络抖动，错误不能直接甩给用户 | 重试要退避不能雪上加霜，超时要兜底 | `timeout` + `retryWhen(Retry.backoff)` + `onErrorResume` 弹性链（§2.4） |
| LLM 平台·同题短时缓存 | 热点问题（如"退货政策"）短时间被反复提问 | 每次都打模型，成本翻倍 | `cache(ttl)`：10 秒内同题回放，不打模型（§6.2） |
| Agent 平台·一次调用多方共享 | 同一次 LLM 流要同时进 SSE、审计日志、缓存三个消费者 | 冷流语义下多方订阅=多次真实调用=多次计费 | 先做冷热判断再 `share()`（§6.1/§6.2） |
| 支付/审计·结果必达落账 | 每笔处理的成败都必须留痕，包括中途被取消的 | try-catch 覆盖不了取消路径 | `doFinally`：成功/失败/取消三路必达（§5） |
| 内容审核·坏段跳过 | 批量文本逐段过审，一段解析失败不能中断整批 | try-catch 吞异常会让降级重试全体失灵（§9.5） | `handle`：显式决定"跳过/占位/中止"（§2.3） |
| 数据管道·大文件逐行处理 | 几个 G 的日志文件逐行解析入库 | Stream 只能消费一次，重跑就炸 | `Flux.fromStream(Supplier)` 工厂版（§3.1 规格表陷阱列） |
| 车联网·指令下发限速 | 平台向设备下发指令，设备端扛不住高频 | 既要逐台下发又要压节奏 | `delayElements` 天然限速器（§4.2） |
| 电商·下单编排分步走 | 先查活动配置、再查库存、最后下单，前一步失败后一步不许跑 | 手写回调嵌套深 | `concat` 顺序连接：等前一个完成才订下一个（§3.5） |

### 10.2 重点场景 × 基础 demo：照抄就能跑

四个落地形态，每个配一个**自包含**基础 demo——一个启动类 + 几个小类 + 一条 curl 的最小实践件，不依赖文档之外任何已有工程。

> **demo 工程约定（四处逐字自洽）**：包根 `test.testNN`、启动类 `ApplicationTestNN`、路由前缀 `/testNN/**`、profile 名与配置文件名 `application-testNN.yaml` 逐字一致；工程号本身可以换（本篇 = **test32**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

骨架目录树（四个场景共用这一个工程，骨架在场景一建好）：

```text
src/main/java/test/test32/
├── ApplicationTest32.java          # 启动类：挂 profile test32（场景一给出全文）
└── controller/
    ├── RiskController.java         # 场景一：flatMap 三兄弟并行查数（场景一全文）
    ├── ResilienceController.java   # 场景二：timeout/重试/降级弹性链（场景二全文）
    ├── AlertStreamController.java  # 场景三：merge 多源告警汇聚（场景三全文）
    └── CachedAskController.java    # 场景四：cache(ttl) 同题缓存（场景四全文）
src/main/resources/
└── application-test32.yaml         # profile 配置（场景一给出全文）
```

**场景一：金融风控·贷前审批并行查数——flatMap 三兄弟的差异跑一遍就懂**

- **业务现场**：客户提交贷款申请，后端要并行查征信、黑名单、限额三路外部服务，查完出审批报告。
- **痛点**：三路延迟不同（征信最慢）；串行查客户干等求和的 600ms；直接并发查，报告条目顺序又不稳定。
- **落点**：`flatMap`（并发、无序）→ `concatMap`（串行、天然有序）→ `flatMapSequential`（并发、缓冲重排有序）三档按需选（§3.3 对照表）。

**骨架三件套（先建好，后面三个场景直接加类）**——启动类全文：

```java
// test/test32/ApplicationTest32.java —— 启动类：profile 与配置文件名逐字自洽
package test.test32;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 03 夹 01 篇·企业级场景基础 demo
 * 场景一 并行查数三兄弟 / 场景二 抖动弹性链 / 场景三 多源告警汇聚 / 场景四 同题缓存
 */
@SpringBootApplication
public class ApplicationTest32 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest32.class);
        application.setAdditionalProfiles("test32");   // 挂上 application-test32.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test32.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 WebFlux 就能启动；不带这些依赖的极简工程排除项不生效也无害）：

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

场景一 controller 全文（`collectList()` 本篇首次用到，规格先行：javap 实证 `Flux.collectList()` → `Mono<List<T>>`——全流完成后把元素攒成一份列表，对照"完成顺序"最直观）：

```java
// test/test32/controller/RiskController.java —— 新文件，照抄即用
package test.test32.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.time.Duration;

/**
 * 场景一：贷前审批并行查数——flatMap 三兄弟的并发与顺序语义
 * 三路外部服务：征信 300ms / 黑名单 100ms / 限额 200ms（Mono.delay 模拟下游延迟）
 */
@RestController
@RequestMapping("/test32/risk")
public class RiskController {

    // 三路外部查询：延迟各不相同——征信最慢、黑名单最快
    private Mono<String> credit() {
        return Mono.delay(Duration.ofMillis(300)).map(i -> "征信");
    }

    private Mono<String> blacklist() {
        return Mono.delay(Duration.ofMillis(100)).map(i -> "黑名单");
    }

    private Mono<String> quota() {
        return Mono.delay(Duration.ofMillis(200)).map(i -> "限额");
    }

    /** 策略一：并发但不保序——谁先回来谁先进结果（报告顺序不稳定） */
    @GetMapping("/flat")
    public Mono<String> flat() {
        return Flux.just(credit(), blacklist(), quota())
                .flatMap(m -> m)            // 三路同时订阅并发执行
                .collectList()              // 全部完成后按到达顺序攒表
                .map(list -> "完成顺序: " + list);
    }

    /** 策略二：严格串行——上一个回来才发下一个（有序但总耗时=求和） */
    @GetMapping("/concat")
    public Mono<String> concat() {
        return Flux.just(credit(), blacklist(), quota())
                .concatMap(m -> m)          // 并发度=1：订阅完一个才订下一个
                .collectList()              // 顺序=订阅顺序，天然稳定
                .map(list -> "完成顺序: " + list);
    }

    /** 策略三：并发且保序——三路同时发，结果按发起顺序缓冲重排（快且有序） */
    @GetMapping("/seq")
    public Mono<String> seq() {
        return Flux.just(credit(), blacklist(), quota())
                .flatMapSequential(m -> m)  // 并发 + 缓冲重排
                .collectList()
                .map(list -> "完成顺序: " + list);
    }
}
```

✅ **跑一下**（先起 `ApplicationTest32`，控制台见 `Netty started on port 8081` 即成功），三个端点各来一次，用 `time` 看总耗时：

```bash
time curl http://localhost:8081/test32/risk/flat
time curl http://localhost:8081/test32/risk/concat
time curl http://localhost:8081/test32/risk/seq
```

预期输出（顺序与耗时同时对照——差异全部来自"分发策略"）：

```
完成顺序: [黑名单, 限额, 征信]        # flat：到达序，real ≈ 0.3s（最慢一路）
完成顺序: [征信, 黑名单, 限额]        # concat：订阅序，real ≈ 0.6s（求和）
完成顺序: [征信, 黑名单, 限额]        # seq：发起序重排，real ≈ 0.3s（最慢一路）
```

看到 flat 与 seq 的 real 都是 ~0.3s 而 concat 是 ~0.6s = "并发的收益"；看到 flat 顺序漂移、seq/concat 顺序稳定 = "两种有序的来源不同"——重排出来的有序 vs 串行换来的有序。要快又要报告有序，答案就是 `flatMapSequential`。

**场景二：API 网关·下游抖动治理——弹性链四件套一次配齐**

- **业务现场**：网关转发下游服务，下游偶发网络抖动（第一次调用失败）、偶发变慢（响应超时）。
- **痛点**：抖动直接把 500 甩给用户是事故；无脑重试又会放大故障；审计还要求每笔的最终结局留痕。
- **落点**：`retryWhen(Retry.backoff)` 治抖动、`timeout` + `onErrorResume` 治慢下游、`doFinally` 治审计（§2.4/§5）——四件套各管一段。

**基础 demo**（抖动状态放在方法内——每次 curl 都独立复现"第一次失败、重试成功"）：

```java
// test/test32/controller/ResilienceController.java —— 新文件，照抄即用
package test.test32.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 场景二：下游抖动治理——retryWhen 退避重试 + timeout 超时 + onErrorResume 降级 + doFinally 审计
 */
@RestController
@RequestMapping("/test32/resilience")
public class ResilienceController {

    /** 端点 A：抖动下游——第一次必失败，退避后重试成功 */
    @GetMapping("/retry")
    public Mono<String> retry() {
        AtomicBoolean firstAttempt = new AtomicBoolean(true);  // 每次请求独立的"抖动"状态
        AtomicInteger attempts = new AtomicInteger(0);         // 记录真实尝试次数
        return Mono.fromCallable(() -> {
                    attempts.incrementAndGet();
                    // 第一次调用抛异常（compareAndSet：只在第一次置 false 时抛）
                    if (firstAttempt.compareAndSet(true, false)) {
                        throw new RuntimeException("下游抖动，第一次调用失败");
                    }
                    return "下游数据";
                })
                // 指数退避：首次 200ms，最多重试 2 次——重试的是"整段上游"（§2.4 规格表）
                .retryWhen(Retry.backoff(2, Duration.ofMillis(200)))
                // doFinally 无论成败必达——审计落账只信它（§5）
                .doFinally(signal -> System.out.println("[审计] 本次请求结束: " + signal
                        + "，共尝试 " + attempts.get() + " 次"));
    }

    /** 端点 B：慢下游——500ms 内不回就超时，降级兜底，不把错误甩给用户 */
    @GetMapping("/timeout")
    public Mono<String> timeout() {
        return Mono.delay(Duration.ofSeconds(2))            // 模拟 2 秒才响应的慢下游
                .map(i -> "慢下游数据")
                .timeout(Duration.ofMillis(500))            // 只等 500ms——间隔超限即 error
                .onErrorResume(TimeoutException.class, e -> // 只对超时降级，其他错误继续传播
                        Mono.just("[降级] 下游超时，请稍后重试"));
    }
}
```

✅ **跑一下**：

```bash
curl http://localhost:8081/test32/resilience/retry
curl http://localhost:8081/test32/resilience/timeout
```

预期输出（响应体 + 控制台各看一半）：

```
下游数据                                   # retry 端点响应体（约 200ms 后返回）
[审计] 本次请求结束: ON_COMPLETE，共尝试 2 次   # retry 端点控制台——重试真实发生了

[降级] 下游超时，请稍后重试                    # timeout 端点响应体（约 500ms 后返回）
```

看到"共尝试 2 次" = 退避重试真实工作；看到降级文案而不是报错堆栈 = 用户侧无感。把 `Retry.backoff` 第一个参数改成 0 再跑 `/retry`——重试耗尽直接抛错，控制台的 signal 变 `ON_ERROR`，这就是"重试预算"的体感。

**场景三：监控告警·值班大屏多源汇聚——merge 的交错语义看得见**

- **业务现场**：值班大屏一条流里同时滚动主机、网络、应用三路告警，到一条处理一条。
- **痛点**：三源节奏不同，手写"轮流拉取"既丢实时性又复杂；`concat` 会让慢源阻塞后面的源（§3.5 规格表）。
- **落点**：`merge` 交错合并——三源同时订阅，谁先到谁先发。

**基础 demo**：

```java
// test/test32/controller/AlertStreamController.java —— 新文件，照抄即用
package test.test32.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import java.time.Duration;

/**
 * 场景三：值班大屏多源告警汇聚——merge 交错合并（按到达顺序，互不等待）
 */
@RestController
@RequestMapping("/test32/alert")
public class AlertStreamController {

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream() {
        // 三路告警源，节奏各不相同（真实项目里换成 Kafka/监控系统的消费流）
        Flux<String> host = Flux.interval(Duration.ofMillis(800))
                .map(i -> "主机告警 #" + (i + 1));
        Flux<String> net = Flux.interval(Duration.ofMillis(1300))
                .map(i -> "网络告警 #" + (i + 1));
        Flux<String> app = Flux.interval(Duration.ofMillis(2100))
                .map(i -> "应用告警 #" + (i + 1));

        // merge：三源同时订阅，谁先到谁先发；take(8) 收满即向上游发取消、三源定时器一起停
        return Flux.merge(host, net, app)
                .take(8);
    }
}
```

✅ **跑一下**（`curl -N` 禁缓冲）：

```bash
curl -N http://localhost:8081/test32/alert/stream
```

预期输出（8 帧 SSE，交错顺序由三路节奏决定——主机 800ms、网络 1300ms、应用 2100ms）：

```
data:主机告警 #1
data:主机告警 #2
data:网络告警 #1
data:主机告警 #3
data:应用告警 #1
data:主机告警 #4
data:网络告警 #2
data:主机告警 #5
```

看到三种告警交错到达 = `merge` 的"按到达顺序"语义；把 `merge` 换成 `concat` 再跑一遍做对照——应用告警要等前两路源 complete 才出现（而 interval 是无限流，根本等不到）——这就是规格表里"慢源阻塞后面源"的现场版。

**场景四：LLM 平台·同题短时缓存——cache(ttl) 省的是真金白银**

- **业务现场**：热点问题（"退货政策是什么"）短时间内被大量用户重复提问。
- **痛点**：每问一次打一次模型——同题回答完全一样，纯烧钱。
- **落点**：`cache(ttl)`：首次订阅触发真实调用，ttl 内的重复订阅直接回放（§6.2 三档选型表的第三档）；按 prompt 维度缓存 = `computeIfAbsent` 挂缓存池。

**基础 demo**（模型调用用延迟模拟，控制台打印"真实调用发生"——缓存命中与否一眼可见）：

```java
// test/test32/controller/CachedAskController.java —— 新文件，照抄即用
package test.test32.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景四：LLM 平台同题短时缓存——cache(ttl) 让 ttl 内的同题请求不再打模型
 */
@RestController
@RequestMapping("/test32/cache")
public class CachedAskController {

    // 缓存池：key=问题原文（真实项目里做归一化/trim/小写），value=缓存的 Mono
    private final ConcurrentHashMap<String, Mono<String>> cachePool = new ConcurrentHashMap<>();

    private Mono<String> askModel(String question) {
        // 模拟一次昂贵的模型调用：1 秒后出结果（真实项目里换成 ChatClient 调用）
        return Mono.delay(Duration.ofSeconds(1))
                .map(i -> "答案(" + question + ")")
                .doOnSubscribe(s -> System.out.println("[模型] 真实调用发生: " + question));
    }

    @GetMapping("/ask")
    public Mono<String> ask(@RequestParam String q) {
        // computeIfAbsent：同题只在第一次组装并放入缓存池；cache(10s) 让后续订阅直接回放
        return cachePool.computeIfAbsent(q,
                key -> askModel(key).cache(Duration.ofSeconds(10)));
    }
}
```

✅ **跑一下**（前两次连续快速执行，第三次等 10 秒后再来）：

```bash
time curl "http://localhost:8081/test32/cache/ask?q=退货政策"
time curl "http://localhost:8081/test32/cache/ask?q=退货政策"
# 等 10 秒以上再执行一次同命令
time curl "http://localhost:8081/test32/cache/ask?q=退货政策"
```

预期输出：

```
real 0m1.0xxs     # 第一次：真实调用（控制台同时打印 [模型] 真实调用发生: 退货政策）
答案(退货政策)
real 0m0.0xxs     # 第二次：ttl 内命中回放，控制台安静——模型没被打
答案(退货政策)
real 0m1.0xxs     # 第三次：ttl 已过，重新触发真实调用（控制台再次打印）
答案(退货政策)
```

看到第二次的 real 掉到接近 0 且控制台无新打印 = 缓存生效；看到 10 秒后控制台再次出现"真实调用发生" = ttl 到期重新生产——`cache(ttl)` 的"短时缓存"语义完整跑通。

❓ **一问自查**：场景一的三个端点返回顺序为什么不同？`flatMapSequential` 与 `concatMap` 都有序，总耗时差在哪？（前者并发执行、按发起顺序**重排**，耗时≈最慢一路 300ms；后者**串行**执行、顺序是天然副作用，耗时=求和 600ms——"有序"的来源不同，成本也不同。）

## 11. 适用场景与不适用场景

### 适用场景 ✅

- **LLM 流式输出的消费与加工**：`ChatClient.stream()` 返回的 `Flux<String>` 需要 map/filter/merge/concat 等操作符逐 chunk 处理（§3.2、§3.6 的心跳合并管线）
- **单次异步调用需要弹性链**：LLM 调用要同时挂超时、降级、指数退避重试——§2.4 的 `timeout + onErrorResume + retryWhen` 组合是标准形态
- **一次副作用多方共享**：同一次 LLM 调用要同时进 SSE、日志、缓存三个消费者——先做 §6.1 的冷热流判断，再选 `share()/cache(ttl)`（§6.2）
- **管线中织入横切逻辑**：token 计数、耗时记录、结束原因审计，用 `doOnNext/doFinally` 旁路完成而不污染主流程（§5）
- **阻塞调用混入响应式链路**：JDBC/阻塞 SDK 用 `Mono.fromCallable + subscribeOn(boundedElastic)` 隔离，不拖垮 EventLoop（§4.1、§9.2）

### 不适用场景 ❌

- **简单一次性请求**：无组合、无流式的单次调用直接返回值即可，包成 Mono 只增加心智负担
- **纯 CPU 密集的小数据集同步变换**：Java Stream 更直观，Flux 的异步/背压语义没有增益
- **需要外部世界主动塞数据并广播**：操作符链是"框架推数据"，命令式入口该用 Sinks——§6.3 的分界线（→ [教程 03-WebFlux与响应式编程/03-Sinks详解]）
- **需要精细消费速率治理**：本篇只铺垫了背压基础（§7），策略选型与限流要 → [教程 03-WebFlux与响应式编程/02-背压与流量控制]
- **团队尚无响应式经验的生产项目**：§9 的三大陷阱（忘订阅、EventLoop 内阻塞、错误被吞）在无演练的团队是事故源，先补训练再上生产


## 12. 总结

Reactor 是 Spring WebFlux 和 Spring AI 流式 API 的基石。掌握 Mono / Flux 的操作符体系，是开发高性能 Agent 应用的前提：

1. **Mono（0/1）**：用于单次 LLM 调用、数据获取
2. **Flux（0/N）**：用于 SSE 流式输出、批量处理、实时推送
3. **变换**：map（同步）、flatMap（异步无序）、concatMap（异步有序）
4. **组合**：merge（交错）、concat（顺序）、zip（配对）
5. **错误处理**：onErrorResume、retryWhen、timeout 组合使用
6. **副作用**：doOnNext/doOnComplete/doFinally 用于日志和指标
7. **调度器**：publishOn 切换下游线程，subscribeOn 切换上游线程

Spring AI 2.0 的 `ChatClient.stream()` 返回 `Flux<String>`，所有流式 Agent 交互——SSE 推送、多 Agent 并行、工具流式调用——都建立在这些操作符之上。

**配套实操（2026-09-25 新增）**：本篇全部操作符的真代码实验场 → [教程 04-Reactor响应式实操]（每篇一个测试类跑真实输出，含 zip 空短路/flatMap 三兄弟计时/block 死锁等反直觉实验）。

**进阶衔接地图**——本篇各能力域的下一站，按"读到哪、卡在哪"取用：

| 去向 | 一句话分工 |
|---|---|
| [教程 03-WebFlux与响应式编程/02-背压与流量控制] | §7 只开了背压的门：request(n) 供需协议、四种 onBackpressure 策略选型与限速落地在 02 篇 |
| [教程 03-WebFlux与响应式编程/03-Sinks详解] | §6 之外的另一半热源：数据从管道外（回调/别的线程/别的请求）塞进来并广播，用 Sinks 家族——分界线见 §6.3 |
| [教程 03-WebFlux与响应式编程/06-线程模型与调度器] | §4.1 只是速查表：Netty EventLoop 分工、publishOn/subscribeOn 机制细节与阻塞铁律在 06 篇（坑 §9.4 的深水区） |
| [教程 04-Reactor响应式实操] | 本篇每个操作符的动手实验场：JUnit 绿三角即跑，§9 三坑都能在 01/08 篇亲手复现 |
| [教程 15-架构师进阶/16-响应式错误处理] | §2.4 的操作符只是零件：WebFlux 全链异常传播、流中断后的部分结果处理、工程化重试在 16 篇（坑 §9.5 的深水区） |

### 合上书自测

1. `flatMap` 与 `map` 的返回类型约束差在哪？什么时候 map 会产出"Mono 里套 Mono"的嵌套错误？
2. `Flux.zip` 两个源长度不等时输出几个元素？`merge` 与 `concat` 的输出顺序差异背后，订阅时机差在哪？
3. `retryWhen(Retry.backoff(3, ...))` 重试时重新执行的是"出错的那个元素"还是"整段上游"？对非幂等的 LLM 计费调用意味着什么？
4. `publishOn` 与 `subscribeOn` 同时出现在一条链上，各影响哪一段？多个 `subscribeOn` 谁说了算？
5. 同一次 LLM 调用要给 SSE、日志、缓存三个消费者共享：`share()`、`replay(n)+connect()`、`cache(ttl)` 三档各适合什么场景？判断依据是什么？
6. controller 里"把流 return 给框架"与"对流 `.blockLast()`"都能拿到数据，差在哪？Reactor 对 EventLoop 线程上 block() 的真实行为是什么（3.8.6 实测）？哪类线程上它不抛、反而更危险？
7. 在 `map` 的 lambda 里 try-catch 打日志后返回 `""`，下游 `onErrorResume` 和 `retryWhen` 为什么永远不触发？"整链降级"与"坏一处跳一处"分别该怎么写？
