# 附录 25：Reactor 响应式实操 — 04-组合下：merge·concat·combineLatest

> **定位**：多流合流的三种世界观——`merge`（**到货序**：谁先到发谁）、`concat`（**点名序**：全 A 后全 B）、`combineLatest`（**最新值配对**：任一源来新值就重算）。外加 `mergeSequential`（保序且不牺牲并发）与 `startWith`/`firstWithValue`。与 03 篇 zip 的"等齐配对"互为对照。概念原理见 [教程 01-WebFlux与响应式编程/01-Reactor核心] §3。**前置：[附录 25/00-总览与环境搭建]**；建议先读 [附录 25/03-组合上：zip家族与短路]。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/controller/Test04.java`，方法 `test01`-`test07`。

---

## 1. 从零说起：合流前先回答"顺序归谁管"

zip 把 N 个 Mono 等齐配对，但生产里更多场景是**多值流合流**：多个检索源的结果汇成一个列表、多个事件流汇入同一条处理管道。这时第一个决策就是**输出顺序**：

| 操作符 | 输出顺序 | 执行方式 | 总耗时 | 一句话场景 |
|--------|---------|---------|--------|-----------|
| `merge` | **到货序**（时间混流） | 并发 | ≈ 最慢流 | 结果融合，先后无所谓 |
| `mergeSequential` | 源序（全 A 后全 B） | **并发** | ≈ 最慢流 | 要分组顺序又不想牺牲并发 |
| `concat` | 源序（全 A 后全 B） | **串行** | **各流之和** | 严格的先后依赖（分页拉取、顺序重放） |
| `combineLatest` | 最新值配对 | 并发 | — | 联动状态（任一方更新就重算） |

一个易踩的认知陷阱先排掉：即时值（无延迟）的 `merge(a, b)` 输出恰好等于 `[A1, A2, B1, B2]`——看起来"保序"，其实只是"订阅与发射快到没有时间差"。**延迟场景才见真章**，这正是本篇全部实验都带 `delayElement` 的原因。

## 2. 完整测试类

```java
// src/test/java/test/test25/controller/Test04.java
package test.test25.controller;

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

**✅ 立即验证**：跑 `test02`、`test03`。预期控制台输出（逐字）：

```
@到货 -> A1
@到货 -> B1
@到货 -> A2
@到货 -> B2
排队 -> A1
排队 -> A2
排队 -> B1
排队 -> B2
```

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

**延伸阅读（可选，非前置）**：合流后的收口（collectList/reduce/scan/buffer/window） → [附录 25/05-聚合与规约]；zip 家族 → [附录 25/03-组合上：zip家族与短路]；操作符概念全解 → [教程 01-WebFlux与响应式编程/01-Reactor核心] §3。
