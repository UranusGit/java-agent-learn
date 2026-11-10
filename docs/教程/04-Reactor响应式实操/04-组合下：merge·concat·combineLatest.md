# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 04-组合下：merge·concat·combineLatest

> **定位**：多流合流的三种世界观——`merge`（**到货序**：谁先到发谁）、`concat`（**点名序**：全 A 后全 B）、`combineLatest`（**最新值配对**：任一源来新值就重算）。外加 `mergeSequential`（保序且不牺牲并发）与 `startWith`/`firstWithValue`。与 03 篇 zip 的"等齐配对"互为对照。概念原理见 [教程 03-WebFlux与响应式编程/01-Reactor核心] §3。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**；建议先读 [教程 04-Reactor响应式实操/03-组合上：zip家族与短路]。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/test/Test04.java`，方法 `test01`-`test07`。


## 1. 从零说起：合流前先回答"顺序归谁管"

zip 把 N 个 Mono 等齐配对，但生产里更多场景是**多值流合流**：多个检索源的结果汇成一个列表、多个事件流汇入同一条处理管道。这时第一个决策就是**输出顺序**：

| 操作符 | 输出顺序 | 执行方式 | 总耗时 | 一句话场景 |
|--------|---------|---------|--------|-----------|
| `merge` | **到货序**（时间混流） | 并发 | ≈ 最慢流 | 结果融合，先后无所谓 |
| `mergeSequential` | 源序（全 A 后全 B） | **并发** | ≈ 最慢流 | 要分组顺序又不想牺牲并发 |
| `concat` | 源序（全 A 后全 B） | **串行** | **各流之和** | 严格的先后依赖（分页拉取、顺序重放） |
| `combineLatest` | 最新值配对 | 并发 | — | 联动状态（任一方更新就重算） |

一个易踩的认知陷阱先排掉：即时值（无延迟）的 `merge(a, b)` 输出恰好等于 `[A1, A2, B1, B2]`——看起来"保序"，其实只是"订阅与发射快到没有时间差"。**延迟场景才见真章**，这正是本篇全部实验都带 `delayElement` 的原因。

四个合流操作符的重载规格（javap 实证自 3.8.6；各重载里的 `int` 参数是并发/预取控制，`DelayError` 变体的语义在 06 篇错误处理家族）：

| 操作符 | 公开重载（3.8.6） | 一句话形态 |
|--------|-------------------|-----------|
| `merge` | `merge(Publisher...)` / `merge(int, Publisher...)` / `merge(Iterable)` / `merge(Publisher<? extends Publisher>)` 及 `(int)`、`(int, int)` 变体 / `mergeDelayError(int, Publisher...)` | 静态方法 6 个主形态 + 1 个 delayError；实例方法版是 `flux.mergeWith(other)` |
| `mergeSequential` | `mergeSequential(Publisher...)` / `mergeSequential(int, Publisher...)` / `mergeSequential(Iterable)` / `mergeSequential(Publisher<? extends Publisher>)` 及 `(int, int)`、`mergeSequential(Iterable, int, int)` 变体 / `mergeSequentialDelayError` 3 个 | 重载数量与 merge 同构，全部多 3 个 DelayError 变体 |
| `concat` | `concat(Publisher...)` / `concat(Iterable)` / `concat(Publisher<? extends Publisher<T>>)` / `concat(Publisher<? extends Publisher<T>>, int)` | 实例方法版是 `flux.concatWith(other)`（单参，与 `startWith` 对偶） |
| `combineLatest` | `combineLatest(a, b, BiFunction)` / `combineLatest(Function<Object[],V>, Publisher...)` 及带 `int` 版 / Tuple3-Tuple6 版（`Function<Object[],V>`）/ `combineLatest(Iterable, Function)` 及带 `int` 版 | 共 10 个公开重载；组合函数要么 `BiFunction`（两源）要么收 `Object[]`（多源，同 zip varargs 版的代价） |

顺带一个版本差异注记：3.8.x 在 `merge` 家族里新增了 `mergePriority` / `mergeComparing` / `mergeOrdered` 三组操作符（javap 实证存在于 3.8.6——"到货序"与"点名序"之外的第三条路：按值比较排序合流），本系列实验不涉及，知道有即可。

## 2. 完整测试类

```java
// src/test/java/test/test25/test/Test04.java
package test.test25.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;

// 前置：00 底座 + 03 篇 zip（对齐语义）；本篇讲的是"不对齐"的合流——到货序/点名序/最新值配对。
@SpringBootTest
@ActiveProfiles("test25")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test04 {

    private Duration ms(long n) {
        return Duration.ofMillis(n);
    }

    /**
     * merge 基本形态：两个流合成一个，"到什么发什么"（即时值场景下与源序一致，别被迷惑）
     */
    @Test
    void test01() {
        Flux<String> a = Flux.just("A1", "A2");
        Flux<String> b = Flux.just("B1", "B2");

        Flux.merge(a, b)
                .collectList()
                .doOnNext(l -> System.out.println("merge 即时值 = " + l + "（此时像源序——延迟场景才见真章）"))
                .block();
    }

    /**
     * merge 真面目：到货序交错——两流各自按自己的节奏发，merge 按时间混流
     * 看点：输出 A1,B1,A2,B2 交错（非全 A 后全 B）
     */
    @Test
    void test02() {
        // A 每 100ms 发一个（相对前项完成后延迟），B 每 150ms 发一个
        Flux<String> a = Flux.concat(justAt("A1", 100), justAt("A2", 100));   // @100, @200
        Flux<String> b = Flux.concat(justAt("B1", 150), justAt("B2", 150));   // @150, @300

        Flux.merge(a, b)
                .doOnNext(v -> System.out.println("@到货 -> " + v))
                .blockLast();
    }

    private Mono<String> justAt(String v, long delayMillis) {
        return Mono.just(v).delayElement(ms(delayMillis));
    }

    /**
     * concat 严格排队：全 A 后全 B——无论谁快谁慢
     */
    @Test
    void test03() {
        Flux<String> a = Flux.concat(justAt("A1", 100), justAt("A2", 100));
        Flux<String> b = Flux.concat(justAt("B1", 50), justAt("B2", 50));

        Flux.concat(a, b)
                .doOnNext(v -> System.out.println("排队 -> " + v))
                .blockLast();
    }

    /**
     * 【反直觉实验 10】concat 饿死尾流：头流慢 500ms，即时就绪的尾流只能干等
     * 看点：快1 的时间戳 ≈ 500ms（头流全部完成之后）——concat 的"点名"是等前一个点名完
     */
    @Test
    void test04() {
        Flux<String> slowHead = Flux.just("慢1", "慢2").delayElements(ms(250));   // @250, @500
        Flux<String> fastTail = Flux.just("快1", "快2");                          // 即时就绪

        long t = System.currentTimeMillis();
        Flux.concat(slowHead, fastTail)
                .doOnNext(v -> System.out.println(v + " @ " + (System.currentTimeMillis() - t) + "ms"))
                .blockLast();
    }

    /**
     * mergeSequential：保序但并发——输出全 A 后全 B（像 concat），耗时 ≈ 最慢流（像 merge）
     * 看点：B 即时就绪但输出排在 A 后；总耗时却只有 ~250ms（B 没有被饿死，它在并发跑+排队出场）
     */
    @Test
    void test05() {
        Flux<String> a = Flux.concat(justAt("A1", 200), justAt("A2", 50));   // @200, @250
        Flux<String> b = Flux.just("B1", "B2");                              // 即时

        long t = System.currentTimeMillis();
        Flux.mergeSequential(a, b)
                .doOnNext(v -> System.out.println(v + " @ " + (System.currentTimeMillis() - t) + "ms"))
                .blockLast();
        System.out.println("（输出全 A 后全 B，但总耗时 ≈ 250ms——A 的节奏，B 并发完成后排队出场）");
    }

    /**
     * 【反直觉实验 11】combineLatest 滚动配对：任一源来新值就用"各源最新值"重算
     * 看点：配对时间线 [1,x][2,x][2,y][3,y]——(1,y) 和 (3,x) 这类组合永远不会出现
     */
    @Test
    void test06() {
        // A @100=1, @200=2, @400=3；B @150=x, @300=y
        Flux<Integer> a = Flux.concat(numAt(1, 100), numAt(2, 100), numAt(3, 200));
        Flux<String> b = Flux.concat(justAt("x", 150), justAt("y", 150));

        Flux.combineLatest(a, b, (i, s) -> "[" + i + "," + s + "]")
                .doOnNext(p -> System.out.println("配对 -> " + p))
                .blockLast();
    }

    private Mono<Integer> numAt(int v, long delayMillis) {
        return Mono.just(v).delayElement(ms(delayMillis));
    }

    /**
     * startWith 与 firstWithValue：前置值与赛跑
     */
    @Test
    void test07() {
        // startWith：给流加"开头白"（日志头、初始化帧）
        Flux.just("正文1", "正文2")
                .startWith("【会话开始】")
                .doOnNext(v -> System.out.println("startWith -> " + v))
                .blockLast();

        // firstWithValue：赛跑——多个源谁先出值用谁（缓存 vs 回源、主源 vs 备源）
        String winner = Mono.firstWithValue(
                Mono.just("缓存命中").delayElement(ms(100)),
                Mono.just("回源太慢")
        ).block();
        System.out.println("firstWithValue 赢家 = " + winner);
    }
}
```

## 3. 实验十：merge 到货交错、concat 严格排队、concat 饿死尾流（test02 / test03 / test04）

**✅ 立即验证**：跑 `test01`、`test02`、`test03`。预期控制台输出（逐字）：

```
merge 即时值 = [A1, A2, B1, B2]（此时像源序——延迟场景才见真章）
@到货 -> A1
@到货 -> B1
@到货 -> A2
@到货 -> B2
排队 -> A1
排队 -> A2
排队 -> B1
排队 -> B2
```

判据读法：`test01` 首行 `[A1, A2, B1, B2]` = 两个 `just` 流都是即时发射，订阅序即完成序——这正是它「看起来像源序」的迷惑点（对照 test02 的交错才是 merge 真面目）。

失败排查：merge 输出变成了全 A 后全 B → 你的两个源没拉开节奏（A、B 的延迟要错开，如 100ms 与 150ms）；concat 输出交错 → 你写成了 `merge`（两者的差异只在**是否等前一个流完成**）。

失败排查：merge 输出变成了全 A 后全 B → 你的两个源没拉开节奏（A、B 的延迟要错开，如 100ms 与 150ms）；concat 输出交错 → 你写成了 `merge`（两者的差异只在**是否等前一个流完成**）。

**✅ 立即验证**：跑 `test04`（实验十核心：饿死尾流）。预期控制台输出（毫秒数有 ±几十ms 波动，判据是快1 出现的时机）：

```
慢1 @ 265ms
慢2 @ 525ms
快1 @ 526ms
快2 @ 526ms
```

失败排查：快1 出现在 0ms 附近 → 你写成了 `merge`（merge 不等，到货即发）；快流压根没出现 → 头流没完成（concat 会一直等）。

看数字：快流**即时就绪**，却被压到 526ms 才出场——`concat` 的串行是"**订阅**的串行"：前一个流不发 onComplete，后一个流连订阅都轮不上。这就是"饿死"：头流慢，尾流的一切准备全部作废。**分页拉取**（第 N 页不回来就不能问 N+1）是 concat 的正当场景；**独立的三个检索源**用 concat 就是白白串行 500ms。

```mermaid
sequenceDiagram
    participant A as 流 A（慢头）
    participant B as 流 B（快尾）
    participant M as merge 输出
    participant C as concat 输出
    A-->>M: A1 @100ms
    B-->>M: B1 @150ms（即时就绪也不等）
    A-->>M: A2 @200ms
    B-->>M: B2 @300ms
    Note over A,C: 同一对源换成 concat：订阅是串行的
    A-->>C: A1 / A2 全部完成 @300ms
    C-->>C: 此刻才订阅 B
    B-->>C: B1 / B2 在 A 完成后才出场
```

读图引导：这张图回答"同一对源为什么一个交错、一个排队"——merge 对两路同时订阅、到货即发；concat 的串行发生在**订阅动作**上，B 在 A 未完成前连订阅都轮不上（饿死尾流的根源）。

## 4. mergeSequential：保序但不牺牲并发（test05）

**✅ 立即验证**：跑 `test05`。预期控制台输出（毫秒数有波动，判据是：顺序全 A 后全 B，且 B1 的时间戳 ≈ A 的完成时刻、总耗时 ≈ 250ms 而非 300ms+）：

```
A1 @ 213ms
A2 @ 274ms
B1 @ 275ms
B2 @ 275ms
（输出全 A 后全 B，但总耗时 ≈ 250ms——A 的节奏，B 并发完成后排队出场）
```

失败排查：B1 出现在 ~250ms 但输出是 B1,B2,A1,A2 → 写成了 `merge`；总耗时接近 450ms（A+B 之和）→ 写成了 `concat`（B 被饿死到 A 全部完成才订阅）。

三者一线看清：**merge**（B1 最先出场，因为即时）→ **mergeSequential**（B 并发跑完、等到 A 结束才出场）→ **concat**（B 到 ~300ms 才**开始**执行）。mergeSequential 的内部行为是"并发订阅 + 按源序重放出队"——与 02 篇 `flatMapSequential` 对单元素子流做的事完全同构。

## 5. 实验十一：combineLatest 滚动配对（test06）

**✅ 立即验证**：跑 `test06`。预期控制台输出（逐字，延迟时间线决定了这是确定性的）：

```
配对 -> [1,x]
配对 -> [2,x]
配对 -> [2,y]
配对 -> [3,y]
```

失败排查：配对只有一组 → 你把两源写成了 `zip`（zip 每源只取**一个**值配一次，combineLatest 是多值流持续配对）；出现了 [1,y] → 不可能（y@300 时 A 的最新值已是 2——若出现说明时间线变了，重算你的 delay）。

对照时间线读输出：A@100=1、B@150=x → 第一组 [1,x]；A@200=2 → 用最新值重算 [2,x]；B@300=y → [2,y]；A@400=3 → [3,y]。**组合 [1,y] 与 [3,x] 永不存在**——每个源"当前时刻的最新值"才参与配对，历史值被滚动覆盖。这是"联动重算"的语义（表单联动校验、指标面板任一数据源刷新即重算），不是全组合遍历——要全组合那是另一套笛卡尔积逻辑（生产里很少真要全组合）。

```mermaid
sequenceDiagram
    participant A as 源 A（数字）
    participant B as 源 B（字母）
    participant O as combineLatest 输出
    A-->>O: @100 发出 1
    Note over O: B 尚无值——还开不了工
    B-->>O: @150 发出 x
    Note over O: 首发 [1,x]（各源都有了最新值）
    A-->>O: @200 发出 2
    Note over O: [2,x]——用 B 的旧值 x 重算
    B-->>O: @300 发出 y
    Note over O: [2,y]——用 A 当前的 2 重算
    A-->>O: @400 发出 3
    Note over O: [3,y]
    Note over A,O: [1,y] 与 [3,x] 不会出现——历史值已被最新值覆盖
```

读图引导：这张时序图回答"为什么只出现四组配对、而不是全组合"——每次来新值只和对方**当前最新值**配对，历史值被滚动覆盖；顺着时间线逐拍读，还能看到"任一路空完成则整体空收场"的触发点。

## 6. startWith 与 firstWithValue（test07）

**✅ 立即验证**：跑 `test07`。预期控制台输出（逐字）：

```
startWith -> 【会话开始】
startWith -> 正文1
startWith -> 正文2
firstWithValue 赢家 = 回源太慢
```

失败排查：`firstWithValue` 拿到"缓存命中" → 你的延迟没生效（100ms 的源反而慢了，检查 `delayElement` 挂对源）；`startWith` 顺序反了 → `startWith` 是**前置**（加在头部），要尾部追加是 `concatWith`/`endWith`。

`firstWithValue` 是"赛跑"：第一个出值的源赢，其余被取消——**缓存竞速**（缓存与回源同时起跑，谁快用谁）与**多供应商冗余**（主源 3 秒没吐字就切备源）的标准写法。注意语义边界：它比的是"**第一个值**"不是"完成"——多值流场景用 `takeUntilOther` 组合或 07 篇的 `timeout` 更贴切。

三个头尾修饰 / 赛跑操作符的规格（javap 实证自 3.8.6）：

| 操作符 | 实证签名 | 返回值 | 语义 |
|--------|---------|--------|------|
| `startWith` | `startWith(T...)` / `startWith(Iterable<? extends T>)` / `startWith(Publisher<? extends T>)` | `Flux<T>` | 三重载：把常量 / 集合 / **另一条流**插到头部先发——第三个重载意味着 startWith 本身就是"前插版 concat" |
| `concatWith` | `concatWith(Publisher<? extends T>)` | `Flux<T>` | 把另一条流接在尾部（与 `startWith` 对偶；Flux 上**没有** `endWith`——见下方实证警示） |
| `Mono.firstWithValue` | `firstWithValue(Mono<? extends T>, Mono<? extends T>...)` / `firstWithValue(Iterable<? extends Mono<? extends T>>)` | `Mono<T>` | 赛跑：第一个出值的源赢，其余被取消；varargs 版首参之外任意多个源，Iterable 版源数量运行时才知 |

> **⚠ 实证警示（3.8.6 javap）**：本节失败排查顺带提到的 `endWith` 在 reactor-core 3.8.6 的 `Flux` / `Mono` 上**并不存在**（`javap` 全表零命中）——尾部追加只有 `concatWith(Publisher)` 一个形态，尾部接常量要先包成流：`flux.concatWith(Flux.just("尾值"))`。写代码时以 `concatWith` 为准。

实验里写 `startWith("【会话开始】")` 用的是 varargs 单值便利形态，它与传 `Publisher` 的重载共享同一语义。

## 7. 在 Spring AI Agent 系统里的落点

| 操作符 | Agent 链上的岗位 |
|--------|-----------------|
| `merge` | 多路召回结果融合（先后无意义，求并发总耗时最短）；SSE 事件流与心跳流混发 |
| `concat` | 分页全量拉取（第 N 页完成才拉 N+1）、会话事件按序重放、限流下的逐个执行 |
| `mergeSequential` | 多模型并行生成 + 按供应商顺序分段呈现（不浪费并发、不失分组序） |
| `combineLatest` | 流式 UI 联动状态（生成中的 token 数 × 已用时长 × 费用单价，任一更新即刷新面板） |
| `firstWithValue` | 缓存竞速、多供应商冗余故障转移的轻量版（带超时的完整版见 07 篇） |
| `startWith` | SSE 流的"起始帧"（会话元信息先于正文 token 下发） |

## 8. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四个合流操作符的"顺序×执行"矩阵 | §1 表（merge 到货序/mergeSequential 源序并发/concat 源序串行/combineLatest 滚动配对） |
| 2 | concat 饿死尾流的机理 | 订阅串行——前流不 onComplete 后流不订阅（§3） |
| 3 | mergeSequential 与 concat 的耗时差异 | ≈最慢流 vs 各流之和（§4） |
| 4 | combineLatest 哪些组合不会出现 | 非各源最新值的历史组合（§5 的 [1,y]/[3,x]） |
| 5 | firstWithValue 比的是什么 | 第一个**值**，不是完成（§6） |
| 6 | 即时值 merge "像保序"的迷惑点 | 只是没时间差，延迟场景必交错（§1） |

**生产态提示**：`merge` 的并发订阅数没有默认上限（多少源同时订阅），源多且重时改用 `merge(n)` 限流版；`concat` 串在长链尾部的重 IO 流会整体拖长尾延迟——压测时单独盯 concat 的位置。

## 9. 深水区：合流家族新手坑三连 + 选型速查（test08 - test10，/tmp 实跑取证）

> **读法导览**：§3-§6 把四个合流操作符的主行为立住了，本节补三跤（接续编号 test08-test10；每条结论先在 /tmp 单文件小程序 reactor-core 3.8.6 上实跑取证）加一张选型速查。方法接在 §2 的 `Test04` 类里，复用 §2 已有的 `justAt`/`numAt` 小工具，需补一条 import：`reactor.util.concurrent.Queues`（坑②打印窗口常量）。

### 9.1 坑①：merge 是"交错"不是"打乱"——对照 concat 的串行代价（test08）

新手对 merge 的两大误读一次排掉：**"合流 = 洗牌"**——怕它把每条流内部的先后也打乱，实测流内顺序毫发无损（merge 只是多条传送带汇入一条总带，同一条带上的箱子先后不乱）；**"保序 ≈ 免费"**——concat 的全 A 后全 B 是用串行换的，b1 要等 a3 完成后才**起跑**，总耗时 ≈ 两流之和。

```java
    /**
     * 【增补坑①】同一对节奏源各跑一遍：merge 到货序交错（流内顺序不乱），
     *             concat 全 A 后全 B（b 在 a 全部完成后才起跑，总耗时 ≈ 两流之和）
     */
    @Test
    void test08() {
        long t1 = System.currentTimeMillis();
        Flux.merge(
                Flux.concat(justAt("a1", 100), justAt("a2", 200), justAt("a3", 300)),
                Flux.concat(justAt("b1", 150), justAt("b2", 250)))
                .doOnNext(v -> System.out.println("merge  -> " + v + " @" + (System.currentTimeMillis() - t1) + "ms"))
                .blockLast();
        System.out.println("merge 总耗时 ≈ " + (System.currentTimeMillis() - t1) + "ms");

        long t2 = System.currentTimeMillis();   // 同一对节奏，换成 concat 再跑一遍
        Flux.concat(
                Flux.concat(justAt("a1", 100), justAt("a2", 200), justAt("a3", 300)),
                Flux.concat(justAt("b1", 150), justAt("b2", 250)))
                .doOnNext(v -> System.out.println("concat -> " + v + " @" + (System.currentTimeMillis() - t2) + "ms"))
                .blockLast();
        System.out.println("concat 总耗时 ≈ " + (System.currentTimeMillis() - t2) + "ms");
    }
```

**✅ 立即验证**：跑 `test08`。预期控制台输出（毫秒数有波动——`delayElement` 计时粒度 + 机器负载；判据是**模式**不是绝对值）：

```
merge  -> a1 @143ms
merge  -> b1 @193ms
merge  -> a2 @351ms
merge  -> b2 @449ms
merge  -> a3 @657ms
merge 总耗时 ≈ 657ms
concat -> a1 @106ms
concat -> a2 @311ms
concat -> a3 @615ms
concat -> b1 @768ms
concat -> b2 @1024ms
concat 总耗时 ≈ 1024ms
```

判据读法：merge 段 b1 夹在 a1、a2 之间——到货序交错；但 a1→a2→a3、b1→b2 **严格递增**，流内顺序毫发无损。concat 段 b1 的时间戳 > a3——它是等 a 全部完成后才被**订阅**起跑的；两总耗时之比接近标称 300 : 550 ≈ 1 : 1.8（本机这次 657 : 1024，计时抖动压扁了比值）。失败排查：merge 段全 A 后全 B → 两条源没拉开节奏（100/150 要错开，§3 同款排查）；concat 段 b1 在 a3 之前 → 写成了 merge。

### 9.2 坑②：merge 的 prefetch = 每条内路的预取窗口——默认是 32，不是 flatMap 那个 256（test09）

`merge(int prefetch, Publisher...)` 的 int 是**背压窗口**（merge 替每条内路一次向上游预订多少个元素的配额——像每个进货口一次叫几箱货）。凭记忆容易答 256——那是 flatMap 的 maxConcurrency（[教程 04-Reactor响应式实操/02-变换与flatMap三兄弟] §10 坑二）；**实测 merge 的默认窗口 = `Queues.XS_BUFFER_SIZE` = 32**：sources jar 实证 `merge(Publisher...)` 直接转调 `merge(Queues.XS_BUFFER_SIZE, sources)`，运行时 `doOnRequest` 抓到的 `request(32)` 同证。窗口压到 1，request 信号一个一个蹦——背压从名词变成肉眼可见的行为。

```java
    /**
     * 【增补坑②】merge 的 prefetch = 每条内路的预取窗口：默认 request(32)，
     *             merge(1, ...) 压到 1——request 一个一个来，背压窗口肉眼可见
     */
    @Test
    void test09() {
        Flux<Integer> logged = Flux.range(1, 3)
                .doOnRequest(n -> System.out.println("  上游收到 request(" + n + ")"));

        System.out.println("--- 默认 merge ---");
        Flux.merge(logged, logged).collectList().block();

        System.out.println("--- merge(1, ...) 窗口压到 1 ---");
        Flux.merge(1, logged, logged).collectList().block();

        System.out.println("Queues.SMALL_BUFFER_SIZE = " + Queues.SMALL_BUFFER_SIZE
                + "，Queues.XS_BUFFER_SIZE = " + Queues.XS_BUFFER_SIZE);
    }
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（窗口=1 的 request(1) 行数随排放节奏在 6-10 行浮动，判据是"默认版每路一行 32、压窗版全是 1"）：

```
--- 默认 merge ---
  上游收到 request(32)
  上游收到 request(32)
--- merge(1, ...) 窗口压到 1 ---
  上游收到 request(1)
  上游收到 request(1)
  上游收到 request(1)
  上游收到 request(1)
  上游收到 request(1)
  上游收到 request(1)
  上游收到 request(1)
  上游收到 request(1)
Queues.SMALL_BUFFER_SIZE = 256，Queues.XS_BUFFER_SIZE = 32
```

失败排查：看不到 request 行 → `doOnRequest` 挂到了 merge **之后**（它只能观测贴在它上游的 request 信号，挂到 merge 后面看到的是下游的无界请求）；默认版打出 request(256) → flatMap 的默认值串门了——merge 的窗口实测是 32，256 是 flatMap 的 maxConcurrency。

工程口径：源快下游慢时，窗口 = 每路在途缓冲的上限——多源且内存敏感的场景显式 `merge(n, ...)` 压窗口；窗口过小会增加 request 往返（吞吐换内存的常规旋钮，与 02 篇 `flatMap(fn, maxConcurrency, prefetch)` 的 prefetch 同族）。

### 9.3 坑③：combineLatest 要"各路至少有一个值"才开工——任一路空完成，整体空收场（test10）

combineLatest 是仪表盘联动：每块表先有读数，指针才能联动重算。**任一路空完成 = 那块表永远没有读数** → 整体空收场，且收口时机 = 空源完成的那一刻——空源拖 300ms 就等到 300ms 才收，空源立即完成就立刻收。顺带一个构造上的小坑：想要"空但慢"的源要用 `delaySubscription`——`Mono.empty().delayElement(300)` 是**立即完成**的（delayElement 只延迟 onNext 不延迟 onComplete，/tmp 实测 @1ms 就完成了）。

```java
    /**
     * 【增补坑③】combineLatest 至少各一路有一个元素才发射；任一路空完成 → 整体空收场
     * 看点：收口时机 = 空源完成时刻（空而慢 → 等到 300ms 才收；空且立即 → 立刻收）
     */
    @Test
    void test10() {
        long t1 = System.currentTimeMillis();

        // ① B 路"空但延迟 300ms 完成"——等它完成才收口，全程零发射
        Flux<Integer> a = Flux.concat(numAt(1, 100), numAt(2, 200));
        Mono<String> emptyButSlow = Mono.<String>empty().delaySubscription(Duration.ofMillis(300));
        System.out.println("空但慢(300ms) -> " + Flux.combineLatest(a, emptyButSlow, (i, s) -> "[" + i + s + "]")
                .collectList().block()
                + "，耗时 " + (System.currentTimeMillis() - t1) + "ms");

        // ② 对照：B 路有一个值——配对立即开工
        long t2 = System.currentTimeMillis();
        Flux<String> b = Flux.concat(justAt("x", 150));
        System.out.println("B 有值        -> " + Flux.combineLatest(a, b, (i, s) -> "[" + i + s + "]")
                .collectList().block()
                + "，耗时 " + (System.currentTimeMillis() - t2) + "ms");

        // ③ B 路空且立即完成——整体立刻空收场
        long t3 = System.currentTimeMillis();
        System.out.println("空且立即完成  -> " + Flux.combineLatest(a, Mono.<String>empty(), (i, s) -> "x")
                .collectList().block()
                + "，耗时 " + (System.currentTimeMillis() - t3) + "ms");
    }
```

**✅ 立即验证**：跑 `test10`。预期控制台输出（毫秒数有波动；判据：①耗时 ≈300 且列表为空——等到空源完成才收口，全程零发射；③耗时 ≈0——空源秒完成整体秒收场）：

```
空但慢(300ms) -> []，耗时 319ms
B 有值        -> [[1x], [2x]]，耗时 309ms
空且立即完成  -> []，耗时 1ms
```

失败排查：①耗时 ≈0 → 空源写成了 `delayElement`（只延迟值不延迟完成——换 `delaySubscription`）；②也是空列表 → 你的 b 其实也是空的；③耗时 ≈300 → 检查是否误把即时空源也加了延迟。

家族互锚：zip 任一路 empty → 整体 empty（[教程 04-Reactor响应式实操/03-组合上：zip家族与短路] §10 坑①）、combineLatest 任一路 empty → 整体 empty（本节）——**any-source-empty 是合流家族的通用根语义**：合流的本质是"每路都得出料"，一路断料，整锅不出。

### 9.4 选型速查：七个意图，一眼定位

| 意图 | 操作符 | 一句话判据 |
|------|--------|-----------|
| 要**全齐**（每路各出一值配对） | `Mono.zip` / `Flux.zip` / `zipWith` | 等最慢者；任一路 empty 静默整体空（03 篇 §10） |
| 要**并发**、先后无所谓 | `merge` / `mergeWith` | 到货序、流内不乱（坑①）；预取窗口默认 32（坑②） |
| 要**并发**又按源分组出场 | `mergeSequential` / `flatMapSequential`（02 篇） | 并发订阅、源序出队，总耗时 ≈ 最慢流（§4） |
| 要**严格先后**（A 完才 B） | `concat` / `concatWith` / `concatMap`（02 篇） | 订阅串行、总耗时 = 各流之和；独立检索源别用（§3/坑①） |
| 要**最新值联动**重算 | `combineLatest` | 各路至少一值才开工；任一路 empty 整体空（坑③） |
| 要**赛跑**（第一个值赢） | `Mono.firstWithValue` | 比第一个值，不比完成（§6） |
| 要**收完再错** | `mergeDelayError` / `mergeSequentialDelayError`（Flux）；`zipDelayError`（**仅 Mono**） | delayError 变体把错误延后到各源终止；`combineLatest` **没有** delayError 变体（javap 3.8.6 零命中）——一路出错即整体出错 |

**本节自查**：三个检索源要并发跑、结果按"第 1 源全组 → 第 2 源全组"分段下发、第 3 源挂了不许立刻炸整单——你占了速查表里哪三个意图？各配什么操作符、容错放在哪一层？（判据：并发+分组 = `mergeSequential`；容错 = 单路 `onErrorResume` 或 `mergeSequentialDelayError`；若误选 `concat`，串行代价见坑①。）



## 10. 企业级应用场景（test11 - test13 增补）

> **读法导览**：合流家族在企业里的三大岗位——**SSE 会话的三段帧协议**（`startWith` 前置元信息帧 + `concatWith` 尾帧）、**三供应商行情分段呈现**（`mergeSequential`：并发跑、按供应商分组出场）、**对账分页全量拉取**（`concat`：页间有真依赖，串行是账不是浪费）。三个场景 demo 追加在 §2 的 `Test04` 类里（`test11`-`test13`，无需新增 import——`Flux`/`Mono`/`Duration`/`Queues` 类头已有，`justAt`/`ms` 小工具 §2 已有），IDE 绿三角或 `mvn test -Dtest=Test04` 跑，控制台对预期输出。

### 10.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 直播/会话 | SSE 会话元信息帧必须先发 | 元信息要插在正文流头部 | `startWith`（本节 test11） |
| 行情 | 三供应商并发拉取按供应商分段呈现 | 并发跑但分组序不能乱 | `mergeSequential`（本节 test12） |
| 对账 | 全量对账分页拉取 | 第 N 页没回不能问 N+1 | `concat`（本节 test13） |
| 事件平台 | 双机房事件汇成统一流 | 到货序可接受、流内序不能乱 | `merge`（坑①） |
| 实时大盘 | 价格 × 汇率任一更新即重算 | 最新值联动不是全组合 | `combineLatest`（实验十一） |
| 消息补发 | 补发历史消息再接实时 | 头部插入 | `startWith(Publisher)`（§6 表） |
| 优先级 | 头流慢尾流饿死 | concat 的订阅串行代价 | 饿死反例（实验十） |
| 灰度 | 多实例信号到齐才开始 | 凑齐再开 | `autoConnect`（09 篇同语义） |
| 群发 | 结束帧要追加在尾部 | Flux 无 `endWith`（§6 警示） | `concatWith`（本节 test11） |
| 主备 | 主源慢就切备源赛跑 | 比的是第一个值 | `firstWithValue`（§6） |
| 审计 | 事件分组下发不混流 | 分组序 vs 并发 | `mergeSequential`（§4） |
| 物流 | 各仓批次逐仓串行处理 | 严格先后依赖 | `concat`/`concatMap`（§3） |

### 10.2 场景一：SSE 会话的三段帧协议——元信息先发、尾帧收尾

**业务现场**：SSE 会话协议：先下发**元信息帧**（会话 ID——前端拿到才能开始渲染），然后是正文 token 逐帧，最后**结束帧**收尾。元信息与结束帧不属于"生成流"本身，却必须与正文在同一条流上按序出现。

**痛点**：把元信息帧手写进正文流的第一帧、结束帧手写进最后一帧——生成逻辑与协议骨架搅在一起；以后想换元信息（如改会话 ID 来源）要动生成代码。

**落点**：`startWith`（前置——把流插到头部先发）+ `concatWith`（尾部追加——Flux 上**没有** `endWith`，§6 实证警示：尾帧接常量要先包成 `Flux.just`）。

```java
// src/test/java/test/test25/test/Test04.java —— 追加方法（接在 test10 之后）
/**
 * SSE 三段帧协议：startWith 前置元信息帧 + 正文 token + concatWith 尾帧
 * 看点：元信息帧第一个出、结束帧最后一个出——协议骨架与生成逻辑解耦
 */
@Test
void test11() {
    Flux<String> session = Flux.just("你", "好", "，", "世", "界")
            .startWith("【会话 s-42 已建立】")            // 前置帧：插在头部先发
            .concatWith(Flux.just("【会话结束】"));       // 尾帧：尾部追加（endWith 在 3.8.6 不存在——§6 警示）
    session.doOnNext(frame -> System.out.println("下发帧 -> " + frame)).blockLast();
}
```

**✅ 立即验证**：跑 `test11`。预期控制台输出（逐字）：

```
下发帧 -> 【会话 s-42 已建立】
下发帧 -> 你
下发帧 -> 好
下发帧 -> ，
下发帧 -> 世
下发帧 -> 界
下发帧 -> 【会话结束】
```

失败排查：结束帧出现在正文前 → `concatWith` 写成了 `startWith`（一个前置一个后置，方向相反）；尾帧编译不过 `endWith` → 用了不存在的方法（§6 实证警示——尾部追加只有 `concatWith`，常量先包成流）。

### 10.3 场景二：三供应商行情聚合——并发拉取，按供应商分段出场

**业务现场**：行情聚合服务同时拉三家供应商的报价，前端要求**按供应商分组呈现**（A 的全部报价 → B 的 → C 的），但三家必须**并发拉**——分组序不能牺牲并发。

**痛点**：`concat` 保分组序但串行（各流之和）；`merge` 并发但完全到货序混流（B 的报价插进 A 中间）。

**落点**：`mergeSequential`——并发订阅 + 按源序重放出队（§4：像 concat 的序、像 merge 的耗时；与 02 篇 `flatMapSequential` 对单元素子流做的事同构）。

```java
// src/test/java/test/test25/test/Test04.java —— 追加方法
/**
 * 三供应商行情：mergeSequential 并发拉取 + 按供应商分段出场
 * 看点：输出全 A 后全 B 后全 C；总耗时 ≈300ms（C 即时就绪也要排队到自己的分段）
 */
@Test
void test12() {
    long t = System.currentTimeMillis();
    Flux<String> vendorA = Flux.concat(justAt("A-报价1", 100), justAt("A-报价2", 100));   // @100, @200
    Flux<String> vendorB = Flux.concat(justAt("B-报价1", 150), justAt("B-报价2", 150));   // @150, @300
    Flux<String> vendorC = Flux.just("C-报价1", "C-报价2");                               // 即时就绪

    Flux.mergeSequential(vendorA, vendorB, vendorC)
            .doOnNext(v -> System.out.println(v + " @" + (System.currentTimeMillis() - t) + "ms"))
            .blockLast();
    System.out.println("（输出全 A 后全 B 后全 C，总耗时 ≈300ms——C 即时就绪也要排队到自己的分段出场）");
}
```

**✅ 立即验证**：跑 `test12`。预期控制台输出（毫秒数以实测为准，判据是分段序 + 总耗时 ≈300 而非 450）：

```
A-报价1 @123ms
A-报价2 @235ms
B-报价1 @235ms
B-报价2 @327ms
C-报价1 @327ms
C-报价2 @327ms
（输出全 A 后全 B 后全 C，总耗时 ≈300ms——C 即时就绪也要排队到自己的分段出场）
```

失败排查：C 的两条最先出 → 写成了 `merge`（到货序；C 即时就绪最先进场）；耗时 ≈450ms（A+B+C 各流之和）→ 写成了 `concat`（C 被订阅串行饿到 A、B 全部完成后才开始执行——mergeSequential 里 C 是并发跑完排队的）。

### 10.4 场景三：对账全量分页拉取——concat 的正当场景

**业务现场**：每日全量对账：按页拉取（每页 200 条）。翻页游标依赖上一页返回的 `next` 值——**第 N 页没回来，根本没法问 N+1**。这是页间有真依赖的串行场景。

**痛点**：一看到"串行慢"就条件反射换 `merge`——独立数据源确实该并发，但**页间有依赖的串行是账不是浪费**：并发翻页本来就 impossible。

**落点**：`concat`（§3：订阅串行——前流不 onComplete 后流不订阅）。判据一句话：**依赖关系决定串并行，不是性能直觉**。

```java
// src/test/java/test/test25/test/Test04.java —— 追加方法
/**
 * 对账分页：页间有真依赖（N+1 页要等 N 页的游标）——concat 串行是账不是浪费
 * 看点：三页严格按序出现，总耗时 ≈ 各页之和
 */
@Test
void test13() {
    long t = System.currentTimeMillis();
    Flux<String> pages = Flux.concat(pageAt(1), pageAt(2), pageAt(3));
    pages.doOnNext(p -> System.out.println(p + " @" + (System.currentTimeMillis() - t) + "ms"))
         .blockLast();
    System.out.println("总耗时 ≈ " + (System.currentTimeMillis() - t) + "ms（各页之和——页间有真依赖，串行是账不是浪费）");
}

/** 模拟一页对账数据的拉取：页号越大越慢（数据量累积） */
private Flux<String> pageAt(int n) {
    return Mono.just("第" + n + "页(200条)").delayElement(ms(100 * n)).flux();
}
```

**✅ 立即验证**：跑 `test13`。预期控制台输出（毫秒数以实测为准，判据是三页严格递增、总耗时 ≈600 = 100+200+300）：

```
第1页(200条) @187ms
第2页(200条) @400ms
第3页(200条) @708ms
总耗时 ≈ 709ms（各页之和——页间有真依赖，串行是账不是浪费）
```

失败排查：三页同时出现 → 写成了 `merge`（页间依赖被抹掉，N+1 拿不到 N 的游标——业务直接错）；总耗时 ≈300ms → 三页延迟没拉开（`pageAt` 的 `100 * n` 改成常量了）。

**一问自查**：SSE 帧、供应商分段、对账翻页——三个场景各用了哪个合流原语？判据分别是什么？（判据：协议骨架插入用 `startWith`/`concatWith`（位置语义）；并发 + 分组序用 `mergeSequential`（序像 concat、耗时像 merge）；页间真依赖用 `concat`（订阅串行，依赖使然）——合流选型先问"顺序归谁管"，再问"依赖存不存在"。）

### 合上书自测

1. 四个合流操作符的"顺序 × 执行方式"矩阵：merge / mergeSequential / concat / combineLatest 各自输出什么序、并发还是串行？（判据：§1 矩阵表）
2. concat 饿死尾流的机理是什么？"独立的三个检索源"为什么不该用它？（判据：§3——订阅串行，前流不 onComplete 后流不订阅）
3. mergeSequential 的内部行为与 02 篇哪个操作符完全同构？它和 concat 的总耗时差异是？（判据：§4——并发订阅+按源序重放出队；≈最慢流 vs 各流之和）
4. combineLatest 的配对时间线里哪类组合永远不会出现？它是"全组合遍历"吗？（判据：§5——非各源最新值的历史组合）
5. `firstWithValue` 比的是"第一个值"还是"先完成"？`startWith` 插在头部还是尾部、尾部接流该用什么？（判据：§6 规格表——concatWith；注意 `endWith` 不存在）

**延伸阅读（可选，非前置）**：合流后的收口（collectList/reduce/scan/buffer/window） → [教程 04-Reactor响应式实操/05-聚合与规约]；zip 家族 → [教程 04-Reactor响应式实操/03-组合上：zip家族与短路]；操作符概念全解 → [教程 03-WebFlux与响应式编程/01-Reactor核心] §3。
