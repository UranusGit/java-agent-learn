# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 02-变换与flatMap三兄弟

> **定位**：单流内的值加工（`map`/`mapNotNull`/`cast`/`filter`/`take`/`distinct`）与"1 变 N"展开（`flatMap` 家族）。flatMap 三兄弟——**无序并发 / 保序串行 / 保序并发**——是本篇核心实验，它决定了"并发调 N 个工具"时输出顺序与总耗时的全部行为。本篇还承载全系列最关键的一个心智模型：**flatMap 的 lambda 是你代码里唯一合法的"以后"**——并用三病例（`Mono.just` 包成品 / `block` 罚站 / `flatMap` 续过程）把它钉死。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**、[教程 04-Reactor响应式实操/01-创建与惰性求值]（计时实验建立在"订阅时执行"之上，三病例建立在"信号时序"之上）。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/test/Test02.java`，方法 `test01`-`test07`。


## 1. 从零说起：变换的两类问题

值流过链时的加工问题分两类，脾气完全不同：

- **1 → 1 加工**（`map` 族）：一个值进、一个值出，同步、无并发——几乎零心智负担；
- **1 → N 展开**（`flatMap` 族）：一个值展开成一条**子流**，多条子流怎么合并？**顺序谁说了算？耗时怎么算？**——这三个问题是响应式事故的高发区。

先看 1→1（无坑），再进入 flatMap 三兄弟（坑王），最后用三病例把 flatMap 的真实身份钉死。

**1→1 加工族规格**（javap 实证自 3.8.6；`map`/`mapNotNull`/`cast`/`filter` 在 Mono 上有同签名版本，以 Flux 视角列）：

| 操作符 | 实证签名（节选） | 返回值 | 关键语义 |
|--------|-----------------|--------|---------|
| `map` | `map(Function<? super T, ? extends V>)` | `Flux<V>` / `Mono<V>` | 1→1 同步加工；**Lambda 返回 null → NPE 炸链**（实验一） |
| `mapNotNull` | `mapNotNull(Function<? super T, ? extends V>)` | 同上 | 签名与 map 全同，唯一差异：**返回 null → 转成空信号**（1→0，实验一） |
| `cast` | `cast(Class<E>)` | `Flux<E>` / `Mono<E>` | 等价于 `map(v -> (E) v)`，类型不符在流过时抛 `ClassCastException` |
| `filter` | `filter(Predicate<? super T>)` | `Flux<T>` | 谓词 false 即丢弃（1→0）；**谓词里抛的异常转 error 信号**（Reactor 对所有 Lambda 的统一行为） |
| `take` | `take(long)` / `take(long, boolean)` / `take(Duration)` / `take(Duration, Scheduler)` | `Flux<T>` | 取前 N 个 / 限时取；`take(n)` ≡ `take(n, true)`，布尔位 `limitRequest=false` 时对上游发完成但**不取消**（让上游自然跑完） |
| `distinct` | `distinct()` / `distinct(keyFn)` 等 4 重载 | `Flux<T>` | 按元素本身或提取键去重，保留首次出现序 |

**flatMap 三兄弟规格**（javap 实证自 3.8.6；重载中的两个 `int` 参数控制并发与预取，默认值取自字节码实证）：

| 操作符 | 公开重载 | 关键参数 | 执行语义（对应实验） |
|--------|---------|---------|---------------------|
| `flatMap` | `flatMap(fn)` / `flatMap(fn, maxConcurrency)` / `flatMap(fn, maxConcurrency, prefetch)` / `flatMap(fn, onErrorFn, onCompleteSupplier)` | `maxConcurrency` 默认 `Queues.SMALL_BUFFER_SIZE`=256（系统属性 `reactor.bufferSize.small` 可调）；`prefetch` 默认 `Queues.XS_BUFFER_SIZE`=32 | 全部并发订阅子流，输出**完成序**（实验四） |
| `concatMap` | `concatMap(fn)` / `concatMap(fn, prefetch)` | 单参版实现为 `FluxConcatMapNoPrefetch`（无预取） | **串行**：前一个子流完成后才订阅下一个（实验五） |
| `flatMapSequential` | `flatMapSequential(fn)` / `(fn, maxConcurrency)` / `(fn, maxConcurrency, prefetch)` | 默认值与 flatMap 相同（256/32） | 并发执行 + **按源序重放出队**（实验五） |

**prefetch 调节判据**（prefetch = 向上游一次请求多少的预取批量）：上游逐批卡顿（每批之间有明显等待）→ prefetch 过小，上调——批量太小导致上游频繁停下来等下一次 request；内存占用高且下游并不快 → prefetch 过大，下调——预取的元素全堆在内部队列里没人消费。默认 32 覆盖绝大多数场景，先测再调。

Mono 侧的 `flatMap(fn)` 只有单参版（唯一元素只展开一条子流，无并发可言）——"并发调 N 个"是 Flux.flatMap 的世界。

## 2. 1→1 加工与过滤（test01 / test02 / test03）

本篇完整测试类如下：

```java
// src/test/java/test/test25/test/Test02.java
package test.test25.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

// 前置：00 底座 + 01 篇的"订阅时执行"语义（本篇计时实验全部建立在它之上）。
@SpringBootTest
@ActiveProfiles("test25")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test02 {

    /**
     * map / mapNotNull / cast：map 收到 null 直接 NPE，mapNotNull 把 null 转成空 Mono——一对最易混的兄弟
     */
    @Test
    void test01() {
        // mapNotNull 实验用例：查询"返回 null"在链上的两种命运
        System.out.println("map       收到 null →");
        try {
            Mono.just("k").map(v -> (String) null).block();
        } catch (NullPointerException e) {
            System.out.println("            NullPointerException（map 视 null 为 bug）");
        }
        System.out.println("mapNotNull 收到 null → " + Mono.just("k").mapNotNull(v -> (String) null).block() + "（变成空 Mono，安静）");
        System.out.println("cast       类型不匹配 →");
        try {
            Mono.just("字符串").cast(Integer.class).block();
        } catch (ClassCastException e) {
            System.out.println("            ClassCastException");
        }
    }

    /**
     * Flux 过滤三件套：filter / take / distinct
     */
    @Test
    void test02() {
        Flux<Integer> src = Flux.fromIterable(List.of(1, 2, 3, 2, 4, 5, 1));

        src.filter(n -> n % 2 == 1)                    // 谓词过滤：只留奇数
                .collectList()
                .doOnNext(l -> System.out.println("filter 留奇数   = " + l))
                .block();

        src.take(3)                                    // 只取前 3 个（还有 take(Duration)：限时取）
                .collectList()
                .doOnNext(l -> System.out.println("take(3)        = " + l))
                .block();

        src.distinct()                                 // 去重（保留首次出现序）
                .collectList()
                .doOnNext(l -> System.out.println("distinct       = " + l))
                .block();
    }

    /**
     * flatMap 的"1 变 N"展开：一个元素展开成一条子流，所有子流并成一条输出流
     */
    @Test
    void test03() {
        // 每个字母展开成"自己重复两遍"的子流：a→aa, b→bb
        Flux.fromIterable(List.of("a", "b"))
                .flatMap(s -> Flux.just(s + s))
                .doOnNext(v -> System.out.println("展开流过 -> " + v))
                .blockLast();

        // Mono 侧：flatMapMany 把单值 Mono 展开成多值 Flux（"查到订单后拉出所有明细"的形态）
        Flux<String> items = Mono.just("order-1")
                .flatMapMany(orderId -> Flux.just(orderId + ":item-A", orderId + ":item-B"));
        System.out.println("flatMapMany 展开 = " + items.collectList().block());
    }

    /**
     * 【反直觉实验 4】flatMap 并发无序——完成序 ≠ 源序
     * 看点：源是 a(快) b(慢) c(中)，输出按"谁先完成谁先出"
     */
    @Test
    void test04() {
        Flux.fromIterable(List.of("a", "b", "c"))
                .flatMap(s -> Mono.fromCallable(() -> s)
                        .delayElement(delayOf(s)))       // 人为延迟：a=10ms b=300ms c=100ms
                .doOnNext(v -> System.out.println("完成 -> " + v))
                .blockLast();
        System.out.println("（源序是 a,b,c——输出却按完成序）");
    }

    private Duration delayOf(String s) {
        return switch (s) {
            case "a" -> Duration.ofMillis(10);
            case "b" -> Duration.ofMillis(300);
            default -> Duration.ofMillis(100);
        };
    }

    /**
     * 【反直觉实验 5】保序三兄弟对比：flatMap 无序并发 / concatMap 保序但串行 / flatMapSequential 保序且并发
     * 看点：输出序与总耗时两个维度一起看
     */
    @Test
    void test05() {
        // flatMap：并发、无序 —— 耗时 ≈ 最慢的那个（300ms），输出按完成序
        long t1 = System.currentTimeMillis();
        List<String> r1 = timedFlux().flatMap(s -> delayed(s)).collectList().block();
        System.out.println("flatMap          序=" + r1 + " 耗时=" + (System.currentTimeMillis() - t1) + "ms");

        // concatMap：保序、串行 —— 耗时 = 各段之和（410ms），必须等前一个订阅完才轮到下一个
        long t2 = System.currentTimeMillis();
        List<String> r2 = timedFlux().concatMap(s -> delayed(s)).collectList().block();
        System.out.println("concatMap        序=" + r2 + " 耗时=" + (System.currentTimeMillis() - t2) + "ms");

        // flatMapSequential：保序、并发 —— 耗时 ≈ 最慢（300ms），输出按源序重排
        long t3 = System.currentTimeMillis();
        List<String> r3 = timedFlux().flatMapSequential(s -> delayed(s)).collectList().block();
        System.out.println("flatMapSequential 序=" + r3 + " 耗时=" + (System.currentTimeMillis() - t3) + "ms");
    }

    private Flux<String> timedFlux() {
        return Flux.fromIterable(List.of("a", "b", "c"));
    }

    private Mono<String> delayed(String s) {
        return Mono.fromCallable(() -> s).delayElement(delayOf(s));
    }

    /**
     * 【反直觉实验 6】flatMap 里返回空 Mono → 该元素在输出里"消失"（1→0 展开）
     * 看点：5 个源进去，只有奇数出来——偶数被展开成了空流
     */
    @Test
    void test06() {
        List<Integer> out = Flux.range(1, 5)
                .flatMap(i -> i % 2 == 0 ? Mono.empty() : Mono.just(i))
                .collectList()
                .block();
        System.out.println("1..5 只留奇数 = " + out);
    }

    /**
     * Flux.create / push：多值版的手动发射——sink.next 可多次调用
     * 看点：create 与 push 的差异是"多线程发射是否安全"（create 允许多线程，push 只许单线程）
     */
    @Test
    void test07() {
        Flux<String> flux = Flux.create(sink -> {
            sink.next("第1个");          // next 可反复调用——与 MonoSink.success 只能一次相对
            sink.next("第2个");
            sink.complete();             // 手动宣告流结束
        });

        flux.doOnNext(v -> System.out.println("create 流过 -> " + v)).blockLast();

        // push：同样的用法，只是约定"发射只来自单一线程"（换来更低的内部开销）
        // 忘了 complete() 流就永不结束——刚才这一版真的把测试挂死了，complete 是手动发射的收尾责任
        Flux.push(s -> {
            s.next("push 也行");
            s.complete();
        }).doOnNext(v -> System.out.println(v)).blockLast();
    }
}
```

**✅ 立即验证**：跑 `test01`、`test02`、`test03`。预期控制台输出（逐字）：

```
map       收到 null →
            NullPointerException（map 视 null 为 bug）
mapNotNull 收到 null → null（变成空 Mono，安静）
cast       类型不匹配 →
            ClassCastException
filter 留奇数   = [1, 3, 5, 1]
take(3)        = [1, 2, 3]
distinct       = [1, 2, 3, 4, 5]
展开流过 -> aa
展开流过 -> bb
flatMapMany 展开 = [order-1:item-A, order-1:item-B]
```

失败排查：`map` 的 NPE 没被 catch 住测试直接红 → Reactor 把 Lambda 内抛的异常转成 error 信号在 `block()` 处重抛，catch 要包住 `block()` 那行；`distinct` 结果带了重复 → 你把 `src` 换成了会重复发射的热流（09 篇）；`flatMapMany` 输出为 null → `collectList` 前面是空 Flux（05 篇专门讲空流聚合）。

记两条硬结论：**`map` 里返回 null = 炸链**（Reactor 视为编程 bug；"合法的没有"请用 `mapNotNull` 变空 Mono 或直接 `flatMap` 返回 `Mono.empty()`）；**`flatMap` 的展开语义是 1→N**，包括 1→0——这正是实验六的伏笔。

## 3. 实验四：flatMap 并发无序（test04）

**✅ 立即验证**：跑 `test04`。预期控制台输出（**顺序是判据，多次跑可能微变**）：

```
完成 -> a
完成 -> c
完成 -> b
（源序是 a,b,c——输出却按完成序）
```

失败排查：输出恒为 a,b,c → 你的延迟没生效（比如 `delayElement` 写在了 `flatMap` 外面，或延迟全是相同值）；测试红屏 `Timeout on blocking read` → 检查 `delayOf` 的 switch 有没有漏 default。

关键理解：`flatMap` 对每个源元素**并发订阅**其子流，输出流按"子流发射的先后"混排——快者先出。所以 **flatMap 的输出序不可依赖**，需要顺序时用三兄弟里的另外两个。

## 4. 实验五：保序三兄弟计时对比——本篇核心（test05）

| 操作符 | 子流执行方式 | 输出顺序 | 总耗时（3 段 10/300/100ms） |
|--------|-------------|---------|---------------------------|
| `flatMap` | 全部并发 | **完成序**（无序） | ≈ 最慢段（~300ms） |
| `concatMap` | **逐个串行**（前一个完成才订阅下一个） | 源序 | **各段之和**（~410ms） |
| `flatMapSequential` | 全部并发，**结果按源序重排** | 源序 | ≈ 最慢段（~300ms） |

**✅ 立即验证**：跑 `test05`。预期控制台输出（**毫秒数你的机器会不同，判据是量级关系**）：

```
flatMap          序=[a, c, b] 耗时=306ms
concatMap        序=[a, b, c] 耗时=422ms
flatMapSequential 序=[a, b, c] 耗时=307ms
```

失败排查：concatMap 耗时也是 ~300ms → 你的三段延迟没拉开（410 = 10+300+100，串行是加法）；flatMapSequential 输出 [a,c,b] → 写成了 `flatMap`（sequential 的本质就是"并发执行 + 有序重排"，两个特征缺一不可）。

选型口诀：**要快且不在乎顺序 → flatMap；要顺序且能接受慢 → concatMap；又要快又要顺序 → flatMapSequential**。对应到 Agent：并发调三个检索源做结果融合（顺序无意义）用 flatMap；逐条写审计日志（必须按事件序、且后一条依赖前一条的落库）用 concatMap；并发调三个模型做集成对比、最终按 prompt 序呈现用 flatMapSequential。

## 5. 实验六：空 Mono 展开 = 元素消失（test06）

**✅ 立即验证**：跑 `test06`。预期控制台输出：

```
1..5 只留奇数 = [1, 3, 5]
```

失败排查：结果里出现偶数 → 你写的不是 `Mono.empty()` 而是返回了 null（null 在 flatMap 的 Lambda 里直接 NPE，见 §2 结论）；输出为 null → `collectList` 挂在空 Flux 上不会发生（它返回空 List，05 篇实验十二）——若真得到 null 说明 flatMap 整个报错了，看异常栈。

这是 flatMap 的隐藏身份：**它是天然的过滤器**。1→0 展开等价于"不产出"——比 `filter` 更强的表达能力（能不能留下，可以由**异步判断**决定，比如"先查权限再决定要不要这条数据"）。

## 6. Flux.create / push：多值手动发射与一次真实的挂死（test07）

`FluxSink`（javap 实证 3.8.6：`next(T)` / `complete()` / `error(Throwable)` / `currentContext()`）与 01 篇 `MonoSink` 的关键差异：`next` 可反复调用。但**手动发射的收尾责任在你**——本篇 test07 的初版曾只 `next` 不 `complete`，`blockLast()` 永远等不到完成信号，**测试挂死到超时**（这是真实踩坑，特此保留教训）。完整方法面（javap 实证自 3.8.6，接口共 11 个成员）：

| 角色 | 方法 | 签名与语义 |
|------|------|-----------|
| 发值 | `next(T)` | 发射一个值，**可反复调用**（返回 `FluxSink<T>` 可链式）——与 `MonoSink.success` 只能一次相对 |
| 收尾 | `complete()` / `error(Throwable)` | 宣告流正常结束 / 以错误终止——二选一，**不发收尾流永不结束**（上面那次挂死的根源） |
| 读状态 | `currentContext()` / `contextView()` | 读订阅级 Reactor Context（10 篇） |
| 读状态 | `requestedFromDownstream()` / `isCancelled()` | 下游已请求量 / 是否已被取消（背压感知，08-09 篇的世界） |
| 挂回调 | `onRequest(LongConsumer)` / `onCancel(Disposable)` / `onDispose(Disposable)` | 需求/取消/销毁三个时机的挂钩，返回 `FluxSink<T>` 可链式 |

`create` 与 `push` 各有第二个重载 `create(Consumer<FluxSink>, OverflowStrategy)`——溢出策略枚举 `IGNORE / ERROR / DROP / LATEST / BUFFER` 五值（javap 实证），管的是"生产快过消费时未请求的发射怎么办"；单参版等价于默认 `OverflowStrategy.BUFFER`（字节码实证：`create(fn)` 直接转发 `create(fn, BUFFER)`）。

**✅ 立即验证**：跑 `test07`。预期控制台输出：

```
create 流过 -> 第1个
create 流过 -> 第2个
push 也行
```

失败排查：测试挂住不结束 → 你的 sink 只 `next` 没 `complete`（或没 `error`）——流永不结束，`blockLast` 永远等；`push` 版报 ` IllegalStateException`（`operator called on multiple threads`）→ 你在多线程里调 `next`——多线程发射用 `create`，`push` 的契约是单线程发射。

## 7. 三病例：`Mono.just` 包成品、`block` 罚站、`flatMap` 续过程——本系列的心脏

01 篇立了信号与惰性，现在用它们解剖一个真实的架构问题（它来自本仓库 demo05 网关，是三个真实写法的对照）。同一个转发接口，三种写法：

```java
// 病例一：Mono.just 包成品——能跑，但链当场断掉
public Mono<ResponseEntity<Flux<DataBuffer>>> chat(String sessionId, String body) {
    return Mono.just(ResponseEntity.ok()
            .contentType(MediaType.TEXT_EVENT_STREAM)
            .body(service.chat(sessionId, body)));
    // service.chat() 在方法被调用的那一刻就执行完了：Mono.just 的参数是"已经算完的成品"，
    // Mono 只是装它的盒子。盒子里焊死了 200——此后闸门说不、上游挂了，没有任何一行你的代码在场。
}

// 病例二：block 罚站——在请求线程上根本跑不起来
public Mono<ResponseEntity<Flux<DataBuffer>>> chat(String sessionId, Mono<String> body) {
    return Mono.just(ResponseEntity.ok()
            .contentType(MediaType.TEXT_EVENT_STREAM)
            .body(service.chat(sessionId, body.block())));
    // body.block() 在 reactor-http-nio 线程上被 Reactor 守卫当场拦下（08 篇给 jar 级实证）：
    // IllegalStateException: block() ... is not supported in thread reactor-http-nio-2
    // 即使挪到允许阻塞的线程：等待由"一个具体线程的停摆"承担，并发上限 = 线程数。
}

// 正解：flatMap 续过程——lambda 是你代码里合法的"以后"
public Mono<ResponseEntity<Flux<DataBuffer>>> chat(String sessionId, Mono<String> body) {
    return body.flatMap(requestBody ->                       // body 到齐，这段才执行
            Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(service.chat(sessionId, requestBody))));
    // 方法 return 的是一份剧本：body 到 → lambda 醒来、手里有值、决定转发；
    // 上游回应 → 链上的后续环节醒来，正常 200 透传，失败还来得及换成 502（06 篇）。
}
```

三个判据，全部用 01 篇的信号语言说得清：

| 病例 | 等待由谁承担 | "以后"还在吗 | 判词 |
|------|-------------|-------------|------|
| `Mono.just(同步结果)` | 没有（同步算完） | **无**——方法 return 后无代码在场 | 合法但断链：状态码在无知中定死，分支无处安放 |
| `body.block()` | **一个具体线程的停摆** | 有，但用错误的方式等——把链拆回线程 | 请求线程上被守卫当场拦下；允许阻塞的线程上并发塌成线程数 |
| `body.flatMap(lambda)` | 异步机制（线程不等人，值到了才继续） | **有**——lambda 预约在信号到达的时刻执行 | 正解：lambda 内部照样是自上而下的命令式代码，只是"等"交还给框架调度 |

一张时序图把病例一与正解的差异摊开：

```mermaid
sequenceDiagram
    participant Fw as 框架
    participant My as 你的方法体
    participant Ev as 异步事件（body/上游）

    Note over Fw,Ev: 病例一：代码死于 return
    Fw->>My: 调用方法
    My-->>Fw: return 盒子（200 已在无知中焊死）
    Note over My: 方法体全部退场
    Ev-->>My: 闸门结果/上游回应此后才到
    Note over Ev,My: 无人接收——429/502 无处可写

    Note over Fw,Ev: 正解：lambda 在每个事件到达处醒来
    Fw->>My: 调用方法（return 一份剧本）
    Ev-->>My: body 到 → lambda 醒，手里有值
    My->>Ev: 构造带 body 的转发
    Ev-->>My: 上游回应到 → 后续环节醒
    My-->>Fw: 正常 200 透传 / 失败换 502
```

顺手回答一个高频连带疑问——**controller 参数写 `String` 还是 `Mono<String>`**：两者都不阻塞线程（`String` 版框架也是异步读完整才调你），差别是"等 body"归谁：`String` 版等待被框架藏起来（方法体运行在链外，后续异步依赖只能 block）；`Mono<String>` 版把等待变成你链上的一环，闸门与 body 还能 `Mono.zip` 并行等（03 篇）。判据一句话：**这条接口后面有没有异步依赖链要组——网关转发有，用 `Mono<String>`；普通 CRUD 没有，别为了"看起来响应式"把参数全改 Mono。**

## 8. 在 Spring AI Agent 系统里的落点

| 操作符 | Agent 链上的岗位 |
|--------|-----------------|
| `flatMap` | 并发调多个工具/多个检索源/多个模型（顺序无意义，求最快总耗时）；[教程 06-RedisReactive技术/12-响应式批量与管道] 的批量编链主力；**也是"等值到了再继续"的唯一合法形态**（§7 三病例） |
| `concatMap` | 顺序敏感的链式操作：逐条写审计、按序重放会话事件、依赖前一步结果的逐步推理 |
| `flatMapSequential` | 并发执行 + 按原始顺序呈现（多模型集成对比、多路召回按 query 序融合） |
| `mapNotNull` | "查得到就带上、查不到就安静跳过"的可选增强字段 |
| `Flux.create` | LLM 流式 SDK 的回调接口接进 Reactor（推送场景首选 Sinks——[教程 03-WebFlux与响应式编程]） |

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | `map` 与 `mapNotNull` 对 null 的不同命运 | map→NPE 炸链；mapNotNull→空 Mono（§2） |
| 2 | flatMap 三兄弟的"顺序×并发"矩阵 | flatMap 并发无序 / concatMap 串行保序 / flatMapSequential 并发保序（§4 表） |
| 3 | 三者的总耗时公式 | flatMap/flatSeq≈最慢段；concatMap=各段之和（§4） |
| 4 | flatMap 里返回空 Mono 的效果 | 该元素消失（1→0 展开，§5） |
| 5 | 手动发射的收尾责任 | `next` 之后必须 `complete`/`error`，否则流永不结束（§6） |
| 6 | create 与 push 的一条差异 | 多线程发射用 create；push 限单线程（§6） |
| 7 | 三病例各自"等"的承担者 | 没人等（成品）/线程罚站（block）/异步机制（flatMap）（§7 表） |

**生产态提示**：flatMap 默认并发度 = 256（`Queues.SMALL_BUFFER_SIZE`），并发打满下游时用 `flatMap(fn, n)` 显式限流；concatMap 的"串行"包含前序的**全部信号**（onComplete 之后才轮到下一个），慢前序会拖死整链——这两点在压测前先想清楚。

## 10. 深水区：flatMap 并发的三个新手坑（test08 - test09）

§3-§4 讲了"谁先出"，本节往下钻一层：**子流内部怎么混、同时跑多少个、阻塞调用怎么算**——三个坑全部实测取证。方法追加在 Test02 类已有方法之后（`test08`-`test09`）；需要新增 import `reactor.core.scheduler.Schedulers`、`reactor.util.concurrent.Queues` 与 `java.util.concurrent.atomic.AtomicInteger`。

### 坑一：交错发生在 onNext 粒度——子流内部的多个值也会"插队"

实验四已经实测了"输出顺序 ≠ 源顺序"（a=10ms、b=300ms、c=100ms 输出 a,c,b），本坑把它推到更细的粒度：把每个子流加厚到三个值（a 每 50ms 一个、b 每 70ms 一个），实到序是**每个 onNext 按到达时刻各插各的队**，不是"放完 a 子流再放 b 子流"。类比：高速路汇流口——不是 A 车队全部过完再放 B 车队，而是谁先到谁先汇。实测（`Flux.just("a","b").flatMap(子流三值).collectList()`）：

```
flatMap 实到序 = [a1, b1, a2, b2, a3, b3]
flatMapSequential 重排后 = [a1, a2, a3, b1, b2, b3]
```

推论落到 Agent 场景：并发调三个工具、每个工具流式吐多段结果，**下游 `doOnNext` 收到的顺序完全不可依赖**——按序消费要么换 `flatMapSequential`（它的"重放"是把先到的暂存起来按源序吐，§4），要么自己带序号字段在出口重排。

### 坑二：默认并发度 256——不设上限的"同时在途"会一次性打满下游（test08）

§9 生产态提示那句"默认 256"，本实验给出实测版。**in-flight**（在途任务——已经开始还没返回的）峰值是最诚实的并发度指标：默认 `flatMap` 对 8 个元素放行 8 个同时在途（上限 256 只是没够到而已，源有 1000 个元素峰值就顶到 256）；`flatMap(fn, 2)` 把峰值压到 2、总耗时变成三倍多。类比：银行 256 个窗口全开——来多少人同时接多少，柜台后面的金库和数据库直接被打爆；`flatMap(fn, n)` 是只开 n 个窗口叫号。

```java
// src/test/java/test/test25/test/Test02.java —— 追加方法
/**
 * 【新手坑实验】flatMap 默认并发度 256——同时"在做"的任务数没有显式上限就是放行到底
 * 看点：默认 8 个任务峰值 8 个同时在途；flatMap(fn, 2) 峰值压到 2、耗时变成三倍多
 */
@Test
void test08() {
    System.out.println("Queues.SMALL_BUFFER_SIZE = " + Queues.SMALL_BUFFER_SIZE
            + "，Queues.XS_BUFFER_SIZE = " + Queues.XS_BUFFER_SIZE);   // 256 / 32，运行时自证 §1 规格表

    AtomicInteger inFlight1 = new AtomicInteger();
    AtomicInteger max1 = new AtomicInteger();
    long t1 = System.currentTimeMillis();
    Flux.range(1, 8)
            .flatMap(i -> task(inFlight1, max1, i))            // 默认 maxConcurrency = 256
            .blockLast();
    System.out.println("flatMap 默认    → in-flight 峰值=" + max1.get()
            + "，总耗时=" + (System.currentTimeMillis() - t1) + "ms（每任务 150ms）");

    AtomicInteger inFlight2 = new AtomicInteger();
    AtomicInteger max2 = new AtomicInteger();
    long t2 = System.currentTimeMillis();
    Flux.range(1, 8)
            .flatMap(i -> task(inFlight2, max2, i), 2)         // maxConcurrency = 2
            .blockLast();
    System.out.println("flatMap(fn, 2) → in-flight 峰值=" + max2.get()
            + "，总耗时=" + (System.currentTimeMillis() - t2) + "ms（每任务 150ms）");
}

/** 计一次"在途"：进门登记 → 记峰值 → 模拟 150ms 的下游调用 → 出门销号 */
private Mono<Integer> task(AtomicInteger inFlight, AtomicInteger max, int i) {
    return Mono.fromCallable(() -> {
        int cur = inFlight.incrementAndGet();
        max.accumulateAndGet(cur, Math::max);
        Thread.sleep(150);
        inFlight.decrementAndGet();
        return i;
    }).subscribeOn(Schedulers.boundedElastic());   // 真异步执行（坑三讲为什么必须有这行）
}
```

**✅ 立即验证**：跑 `test08`。预期控制台输出（毫秒数你的机器会不同，判据是峰值与耗时的量级）：

```
Queues.SMALL_BUFFER_SIZE = 256，Queues.XS_BUFFER_SIZE = 32
flatMap 默认    → in-flight 峰值=8，总耗时=199ms（每任务 150ms）
flatMap(fn, 2) → in-flight 峰值=2，总耗时=618ms（每任务 150ms）
```

失败排查：两段峰值都是 2 → 你的 `task` 少了 `subscribeOn`（阻塞任务全挤在订阅线程上串行，坑三正是它）；两段峰值都是 8 → 第二段写成了单参 `flatMap`（限流参数没传）；峰值抖动 8→7 → 最后一批任务与销号竞态，属正常测量噪声，判据看"是否到达上限"。

推论：`flatMap` 并发打满的不是自己，是**下游**——并发调 256 个工具端点、数据库连接池只有 20，结果是 236 个任务在连接池排队到超时。并发度 = min(元素数, `maxConcurrency`)，这个 min 的第二项要按下游容量显式给出。

### 坑三：map 里阻塞 = 全链串行；flatMap 不换线程 = 假并发（test09）

最贵的一个坑。实测三段对比：`map` 里 sleep 是**纯串行**（5×200ms ≈ 1000ms）；把同样的阻塞体塞进 `flatMap` **不会变快**——flatMap 只负责"合并子流"，不负责"换线程"，没有异步源它就是把订阅线程挨个用满的**假并发**；只有给子流 `subscribeOn(boundedElastic)` 才是真并发（≈200ms）。类比：一个人假装同时接五个电话——挨个说"稍等"，总时长还是五通；真并发是五个接线员各接一通。

```java
// src/test/java/test/test25/test/Test02.java —— 追加方法
/**
 * 【新手坑实验】阻塞调用实测——map 纯串行；flatMap 不换线程是假并发；boundedElastic 才真并发
 * 看点：A/B 段都在 main 线程上 ≈1000ms；C 段在 boundedElastic 各线程 ≈200ms 且完成序乱
 */
@Test
void test09() {
    long t1 = System.currentTimeMillis();
    List<String> a = Flux.range(1, 5)
            .map(i -> { sleep(200); return "map#" + i + "@" + Thread.currentThread().getName(); })
            .collectList().block();
    System.out.println("A map + sleep      → " + a + "，总耗时=" + (System.currentTimeMillis() - t1) + "ms（5×200 纯串行）");

    long t2 = System.currentTimeMillis();
    List<String> b = Flux.range(1, 5).flatMap(i -> blockTask("flat#", i, false)).collectList().block();
    System.out.println("B flatMap 无 subscribeOn → " + b + "，总耗时=" + (System.currentTimeMillis() - t2) + "ms（假并发：还是串行）");

    long t3 = System.currentTimeMillis();
    List<String> c = Flux.range(1, 5).flatMap(i -> blockTask("real#", i, true)).collectList().block();
    System.out.println("C flatMap + boundedElastic → " + c + "，总耗时=" + (System.currentTimeMillis() - t3) + "ms（真并发）");
}

/** 200ms 阻塞任务：onElastic=true 时 subscribeOn 换到 boundedElastic——真并发的唯一开关 */
private Mono<String> blockTask(String tag, int i, boolean onElastic) {
    Mono<String> m = Mono.fromCallable(() -> {
        sleep(200);
        return tag + i + "@" + Thread.currentThread().getName();
    });
    return onElastic ? m.subscribeOn(Schedulers.boundedElastic()) : m;
}

private void sleep(long ms) {
    try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
}
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（毫秒数你的机器会不同；C 段元素顺序每次会变——真并发的完成序本就不可依赖）：

```
A map + sleep      → [map#1@main, map#2@main, map#3@main, map#4@main, map#5@main]，总耗时=1026ms（5×200 纯串行）
B flatMap 无 subscribeOn → [flat#1@main, flat#2@main, flat#3@main, flat#4@main, flat#5@main]，总耗时=1025ms（假并发：还是串行）
C flatMap + boundedElastic → [real#2@boundedElastic-3, real#3@boundedElastic-1, real#1@boundedElastic-8, real#4@boundedElastic-7, real#5@boundedElastic-2]，总耗时=206ms（真并发）
```

失败排查：B 段也变快了 → 你的阻塞体里其实有异步调用（不是真阻塞）；A 段线程名不是 main → 你在 JUnit 里跑时框架换线程了，判据看"A、B 两段同线程 + 耗时 ≈ 各段之和"；C 段报线程池拒绝 → 自定义了过小的 boundedElastic 上限（默认 `10 × CPU 核数`，够本实验）。

判据一句话：**并发只来自"把工作交给别的线程的异步源"，flatMap 本身只合并不换线程**。落到 WebFlux 生产：main 的位置站的是 reactor-http-nio 事件循环——同样的串行阻塞，代价是整条事件循环被卡住、这台实例上所有请求一起排队，这正是 03 夹"禁止在 EventLoop 上 block/Thread.sleep"铁律的实测版：阻塞在 map/flatMap 的 lambda 里一样致命，换汤不换药（[教程 03-WebFlux与响应式编程/06-线程模型与调度器] §5）。

先看 A 段——阻塞体放在 map 里：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A1["5 个任务<br/>map 里阻塞"] -->|"全部挤在订阅线程 main<br/>5 × 200ms 逐个执行"| AR["总耗时 ≈1026ms<br/>纯串行"]
    style AR fill:#ffcdd2
```

再看 B 段——阻塞体塞进 flatMap、但没有 subscribeOn：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    B1["5 条子流<br/>flatMap 里阻塞"] -->|"flatMap 只合并子流、不换线程<br/>仍在 main 上逐个订阅执行"| BR["总耗时 ≈1025ms<br/>假并发"]
    style BR fill:#ffcdd2
```

最后看 C 段——flatMap + subscribeOn(boundedElastic)：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    C1["5 条子流<br/>每条交给弹性池一条线程"] -->|"5 条线程各跑 200ms<br/>完成序不再按源序"| CR["总耗时 ≈206ms<br/>真并发"]
    style CR fill:#c8e6c9
```

三张图对照回答"为什么把阻塞体塞进 flatMap 不会变快"：A、B 两段红色的耗时几乎一样——flatMap 自己只合并、不换线程；并发只由异步源（`subscribeOn` 换线程）提供，这就是 B 与 C 那 800ms 差距的全部来源。

节末自查：把 `map(v -> 阻塞调用)` 换成 `flatMap(v -> Mono.fromCallable(阻塞调用))`，吞吐会变吗？差的那一行该写什么？（判据：test09 B/C 段——不会变，缺的是子流上的 `subscribeOn(Schedulers.boundedElastic())`，没有异步源就没有并发）



## 11. 企业级应用场景（test10 - test12 增补）

> **读法导览**：flatMap 三兄弟在企业里的三大岗位——**多路数据并发组装页面**（要快又要槽位序）、**用 1→0 展开做异步过滤器**（能不能留下由一次异步判断决定）、**可选增强字段**（查得到就带上、查不到安静跳过）。三个场景 demo 追加在 §2 的 `Test02` 类里（`test10`-`test12`；`test10` 复用 §10 已增补的 `Schedulers` import），IDE 绿三角或 `mvn test -Dtest=Test02` 跑，控制台对预期输出。

### 11.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 电商 | 详情页三路数据组装 | 并发要快、分区还要按槽位序 | `flatMapSequential`（本节 test10） |
| 风控 | 下单名单异步过滤黑名单 | "能不能过"要先问一次风控服务 | `flatMap` 1→0 展开（本节 test11） |
| 会员 | 用户卡片挂积分增强 | 积分服务可能查无此人 | `mapNotNull`（本节 test12） |
| 检索 | 多源召回结果融合 | 顺序无意义、求最快 | `flatMap`（§4 选型口诀） |
| 审计 | 逐条日志按事件序落库 | 后一条依赖前一条落库完成 | `concatMap`（§4） |
| AI 平台 | 多模型对比按 prompt 序呈现 | 并发跑但按源序出队 | `flatMapSequential`（§4） |
| 物流 | 订单展开成 N 个包裹任务 | 1 变 N 展开 | `flatMap`/`flatMapMany`（test03） |
| 支付 | 批量提现并发打爆渠道 | 并发度没有显式上限 | `flatMap(fn, n)`（§10 坑二） |
| 数据迁移 | 阻塞 DAO 批量搬数 | flatMap 不换线程是假并发 | `subscribeOn`（§10 坑三） |
| 消息 | 同内容消息重复投递 | 输出流有重复元素 | `distinct()`（test02） |
| 采样 | 只取流的前 N 条试跑 | 全量跑太贵 | `take(n)`（test02） |
| 网关 | 响应字段映射可能映射出 null | map 收 null 直接炸链 | `mapNotNull`（实验一） |

### 11.2 场景一：商品详情页组装——并发要快，分区还要按槽位序

**业务现场**：详情页由三个分区组成——推荐位、库存、评价。三路数据并发拉（各耗时不同），但前端渲染要求分区按**槽位序**出现（推荐位永远第一块），不能"谁先回来谁在前"。

**痛点**：`flatMap` 并发最快但输出按完成序（§3 实验四）——库存先回来页面就"库存开头"；`concatMap` 保序但串行（耗时 = 各段之和）——慢库存拖死整页。

**落点**：`flatMapSequential`——并发执行 + 按源序重放出队（§4 的选型口诀"又要快又要顺序"），收口 `collectList`。

```java
// src/test/java/test/test25/test/Test02.java —— 追加方法（接在 test09 之后）
/**
 * 详情页组装：三路并发拉取 + 槽位序呈现——flatMapSequential 的企业形态
 * 看点：总耗时 ≈ 最慢者（300ms）；输出序按槽位（推荐/库存/评价），不是完成序
 */
@Test
void test10() {
    long t = System.currentTimeMillis();
    List<String> sections = Flux.just(
                    fetch("推荐位", 50),                 // 推荐：50ms
                    fetch("库存", 300),                  // 库存：300ms（最慢）
                    fetch("评价", 150))                  // 评价：150ms
            .flatMapSequential(Mono::from)               // 并发执行；输出按源序（槽位序）重放出队
            .collectList()
            .block();
    System.out.println("页面分区序 = " + sections + "，总耗时=" + (System.currentTimeMillis() - t) + "ms（≈300 最慢者）");
}

/** 模拟一次下游数据拉取：阻塞体跑在 boundedElastic（真并发的开关，§10 坑三） */
private Mono<String> fetch(String name, long millis) {
    return Mono.fromCallable(() -> {
                Thread.sleep(millis);
                return name + "数据就绪";
            })
            .subscribeOn(Schedulers.boundedElastic());
}
```

**✅ 立即验证**：跑 `test10`。预期控制台输出（毫秒数以实测为准，判据是顺序 = 槽位序、耗时 ≈300 而非 500）：

```
页面分区序 = [推荐位数据就绪, 库存数据就绪, 评价数据就绪]，总耗时=378ms（≈300 最慢者）
```

失败排查：顺序变成"推荐/评价/库存" → 写成了 `flatMap`（完成序；评价 150ms 比库存 300ms 先完成）；耗时 ≈500ms → 写成了 `concatMap`（串行是加法 50+300+150）。

### 11.3 场景二：下单名单异步过滤——"能不能过"先问一次风控

**业务现场**：一批下单请求要过风控：每个用户先异步查一次风控服务，命中黑名单的**不发消息直接剔除**。过滤条件不是同步谓词——"能不能留下"要等一次网络调用才有答案。

**痛点**：`filter` 的谓词必须是同步的；先 `flatMap` 查风控再 `filter` 结果，两步并一步的正确姿势是：**在 flatMap 的展开函数里返回空 Mono**——命中的元素展开成 0 个值，天然消失（§5 实验六的"1→0"过滤器形态，判断换成异步版）。

**落点**：`flatMap` + `Mono.fromCallable` 返回 null → 空 Mono（01 篇的 null 语义在这里变成过滤语义）。

```java
// src/test/java/test/test25/test/Test02.java —— 追加方法
/**
 * 异步过滤：风控命中黑名单的用户展开成空 Mono——元素从输出里消失（1→0）
 * 看点：5 个进，3 个出——过滤判断本身是一次异步服务调用
 */
@Test
void test11() {
    List<String> passed = Flux.just("u-1", "u-2(黑)", "u-3", "u-4(黑)", "u-5")
            .flatMap(u -> riskCheck(u))                  // 每个用户异步问一次风控
            .collectList()
            .block();
    System.out.println("放行名单 = " + passed);
}

/** 模拟风控服务：命中黑名单返回 null → fromCallable 变空 Mono → 该元素消失 */
private Mono<String> riskCheck(String user) {
    return Mono.fromCallable(() -> {
        Thread.sleep(20);                                // 一次风控网络调用
        return user.contains("黑") ? null : user;        // null = "此人被剔除"（合法的没有）
    });
}
```

**✅ 立即验证**：跑 `test11`。预期控制台输出（逐字）：

```
放行名单 = [u-1, u-3, u-5]
```

失败排查：名单里混进"(黑)"用户 → null 判断写反了（`contains("黑") ? user : null`）；测试 NPE → 你把 null 直接 return 在了 `map` 里（map 收 null 是炸链，§2 实验一——flatMap + fromCallable 的 null 语义才是"变空"）。

### 11.4 场景三：用户卡片可选增强——查得到就带上，查不到安静跳过

**业务现场**：用户卡片列表要挂"积分"增强字段，但不是所有用户都开通了积分体系——未开通的**不报错、不占位**，卡片列表里安静缺席，其余卡片带积分正常出。

**痛点**：增强是"锦上添花"不是"必须成功"：查不到时既不能炸链（影响主列表）也不能出空占位（污染前端）。

**落点**：`mapNotNull`（§1 规格表：签名与 map 全同，唯一差异是返回 null → 转成空信号）——可选增强的最小工具。

```java
// src/test/java/test/test25/test/Test02.java —— 追加方法
/**
 * 可选增强：积分服务查不到的安静缺席——mapNotNull 的企业形态
 * 看点：u-2 没有积分体系 → 卡片缺席且无报错；u-1/u-3 正常带积分
 */
@Test
void test12() {
    List<String> cards = Flux.just("u-1", "u-2", "u-3")
            .mapNotNull(u -> {
                Integer points = pointsService(u);       // 可能返回 null（未开通积分体系）
                return points == null ? null : u + "(积分" + points + ")";
            })
            .collectList()
            .block();
    System.out.println("增强卡片 = " + cards + "（u-2 没积分体系，安静缺席）");
}

/** 模拟积分服务：u-2 未开通 → null（其余返回固定积分便于对账） */
private Integer pointsService(String user) {
    return user.equals("u-2") ? null : (user.equals("u-1") ? 120 : 320);
}
```

**✅ 立即验证**：跑 `test12`。预期控制台输出（逐字）：

```
增强卡片 = [u-1(积分120), u-3(积分320)]（u-2 没积分体系，安静缺席）
```

失败排查：列表里出现 `u-2(积分null)` → 你在 lambda 里做了字符串拼接（null 已经被拼成"null"字面量——判断要发生在拼字符串**之前**）；测试 NPE → 写成了 `map`（§2 实验一：map 收 null 炸链，可选语义必须 `mapNotNull`）。

**一问自查**：详情页要"快"、审计流要"序"、卡片增强要"可选"——三个诉求各配三兄弟里的谁？（判据：快 + 槽位序 = `flatMapSequential`；严格事件序 = `concatMap`（串行是序的代价）；可选 = `mapNotNull`（1→0 的静默缺席）。）

### 合上书自测

1. 并发调三个检索源做结果融合、逐条写审计日志、并发调三个模型再按 query 序呈现——三个场景各选三兄弟中的哪一个？（判据：§4 选型口诀）
2. 三病例对照：`Mono.just(service.xxx())`、`body.block()`、`body.flatMap(...)` 三者的"等"分别由谁承担？"以后"（return 之后的代码位置）各自还有没有？（判据：§7 表）
3. controller 参数 `String body` 与 `Mono<String> body` 哪个阻塞线程？两者的真实差别用"链外/链内"怎么说？（判据：§7 末段——都不阻塞；差别是等待在链外被框架藏起 vs 成为链上一环）
4. `map` 与 `mapNotNull` 的签名完全相同，返回 null 时各自的结局是什么？（判据：§1 规格表 + 实验一）
5. `Flux.create` 的 sink 只 `next` 不 `complete`，`blockLast()` 会怎样？`create` 与 `push` 的唯一契约差异是什么？（判据：§6——永不结束；多线程 vs 单线程发射）
6. 00 篇检验题第 2 题现在能答了吗？`Mono.just(service.chat(v))` 与 `body.flatMap(v -> service.chat(v))` 的执行时刻差在哪？（判据：§7——前者组装时立刻执行完；后者等 v 到达才执行）

**延伸阅读（可选，非前置）**：操作符概念全解 → [教程 03-WebFlux与响应式编程/01-Reactor核心] §3；并发调度细节 → [教程 03-WebFlux与响应式编程/06-线程模型与调度器]；批量编链实战 → [教程 06-RedisReactive技术/12-响应式批量与管道]；三病例的网关终审 → [教程 04-Reactor响应式实操/11-综合实战：迷你工具编排] §6。
