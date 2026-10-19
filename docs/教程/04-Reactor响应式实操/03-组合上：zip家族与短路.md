# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 03-组合上：zip家族与短路

> **定位**：你是在 [教程 06-RedisReactive技术/14-综合实战：迷你状态后端] 里遇到 `Mono.zip(d0, d1, d2)` 才来学这个系列的——本篇就把这行代码的**全部语义**一次讲透：并发对齐、三种重载形态、以最慢者为准、以及最安静的坑——**任一源是空 Mono，整体直接变空**（不报错、不给默认值、`block()` 得 null）。外加前值驱动的 `zipWhen`/`zipWith`。概念原理见 [教程 03-WebFlux与响应式编程/01-Reactor核心] §3。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**；建议先读 [教程 04-Reactor响应式实操/01-创建与惰性求值]（"空 Mono 的 block 是 null"是本篇实验的钥匙）、[教程 04-Reactor响应式实操/02-变换与flatMap三兄弟]（zip 是 flatMap 的"N 流对齐"对照组）。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证；`zip` 的 Tuple2-Tuple8 重载、`Iterable`+Function、varargs+Function 版全部实证存在）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/controller/Test03.java`，方法 `test01`-`test07`。


## 1. 从零说起：回到你在教程 06-RedisReactive技术 遇到的那行代码

```java
Boolean row = Mono.zip(d0, d1, d2)              // d0/d1/d2 是三天的签到位（三个 Mono<Boolean>）
        .map(t -> t.getT1() && t.getT2() && t.getT3())
        .block();
```

当时它"看起来能懂"：三个源打包成一个三元组。但写生产代码前必须答出的四个问题——

1. 三个源**串行还是并发**？（并发：总耗时 ≈ 最慢源，这是 zip 存在的意义）
2. 某个源**没有值**（空 Mono）会怎样？（**整体变空**——本篇实验七）
3. 某个源**报错**会怎样？（整体立刻失败——本篇 test07）
4. 想拿前一步的值**再发起**下一步、最后两个结果都要，怎么写？（`zipWhen`——本篇实验九的伏笔）

先记住 zip 的形态学全景（签名 javap 实证自 3.8.6）：

| 重载 | 签名（节选） | 用法 |
|------|-------------|------|
| Tuple 版 ×7 | `zip(Mono, Mono)` … `zip(Mono×8)` | 各源按位置装进 `Tuple2`…`Tuple8`，用 `getT1()`/`getT2()`… 取 |
| 组合函数版 | `zip(Mono, Mono, BiFunction)` | 两源直接合成最终值，免拆 Tuple |
| varargs 版 | `zip(Function<Object[],R>, Mono<?>...)` | 多源值收进 `Object[]`（按源序），函数里自由组装 |
| Iterable 版 | `zip(Iterable<? extends Mono<?>>, Function)` | 源数量运行时才知时用 |

## 2. 基本形态与组合函数（test01 / test02）

本篇完整测试类如下：

```java
// src/test/java/test/test25/controller/Test03.java
package test.test25.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Mono;

import java.time.Duration;

// 前置：00 底座 + 01 篇"空 Mono 的 block 是 null" + 02 篇 flatMap（zip 是它的"N 流对齐"对照组）。
@SpringBootTest
@ActiveProfiles("test25")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test03 {

    /**
     * Mono.zip 基本形态：两源 Tuple2 / 三源 Tuple3——附录20 里 Mono.zip(d0,d1,d2) 的原型
     * 看点：getT1/getT2/getT3 按源的位置取值；三个源是并发跑的
     */
    @Test
    void test01() {
        Mono<String> d0 = Mono.just("用户信息");
        Mono<String> d1 = Mono.just("订单列表");
        Mono<String> d2 = Mono.just("风控评分");

        // 两源：Tuple2
        var pair = Mono.zip(d0, d1).block();
        System.out.println("两源 zip = " + pair.getT1() + " + " + pair.getT2());

        // 三源：Tuple3（你在教程 06-RedisReactive技术 综合实战里遇到的那行就是它）
        var triple = Mono.zip(d0, d1, d2).block();
        System.out.println("三源 zip = " + triple.getT1() + " / " + triple.getT2() + " / " + triple.getT3());
    }

    /**
     * zip 的组合函数版：不等 Tuple 手拆，直接把各源值合成最终结果（varargs 版收 Object[]）
     */
    @Test
    void test02() {
        // 两源 + BiFunction：常见形态
        String page = Mono.zip(
                Mono.just("商品详情"),
                Mono.just("库存数"),
                (detail, stock) -> detail + "（" + stock + "）"
        ).block();
        System.out.println("组合函数版 = " + page);

        // 多源 varargs + Function：各源值收进 Object[]，按源序排列
        String summary = Mono.zip(
                parts -> "汇总: " + String.join(" | ", parts[0] + "", parts[1] + "", parts[2] + ""),
                Mono.just("A"), Mono.just("B"), Mono.just("C")
        ).block();
        System.out.println("varargs 版 = " + summary);
    }

    /**
     * 【反直觉实验 7】zip 任一源空 → 整体空！不报错、不给默认值、block 得 null
     * 看点：三源里 d2 是空的——整体安静地变成空 Mono；defaultIfEmpty 是唯一补救
     */
    @Test
    void test03() {
        Mono<String> d0 = Mono.just("有值A");
        Mono<String> d1 = Mono.just("有值B");
        Mono<String> d2 = Mono.empty();          // 风控评分查不到（合法的"没有"）

        String result = Mono.zip(d0, d1, d2)
                .map(t -> t.getT1() + " / " + t.getT2() + " / " + t.getT3())
                .block();

        System.out.println("d2 为空时 zip 的结果 = " + result + "（注意：不是报错，是 null！）");

        // 补救姿势：defaultIfEmpty 给空短路兜底
        String safe = Mono.zip(d0, d1, d2.defaultIfEmpty("无评分"))
                .map(t -> t.getT1() + " / " + t.getT2() + " / " + t.getT3())
                .block();
        System.out.println("给 d2 兜底后 = " + safe);
    }

    /**
     * 【反直觉实验 8】zip 对齐以最慢者为准——快源的结果要等慢源
     * 看点：总耗时 ≈ 最慢源（300ms），不是先完成先返回
     */
    @Test
    void test04() {
        long t = System.currentTimeMillis();
        var result = Mono.zip(
                Mono.fromCallable(() -> "快源(10ms)").delayElement(Duration.ofMillis(10)),
                Mono.fromCallable(() -> "慢源(300ms)").delayElement(Duration.ofMillis(300)),
                Mono.fromCallable(() -> "中源(100ms)").delayElement(Duration.ofMillis(100))
        ).block();
        System.out.println("拿到 = " + result.getT2() + "，总耗时 = " + (System.currentTimeMillis() - t) + "ms（≈最慢源）");
    }

    /**
     * zipWhen：前值驱动的链式组合——拿到前一步的值才能发起下一步
     * 看点：与 zip 的差异——zipWhen 的第二个流是"看前值现造的"
     */
    @Test
    void test05() {
        // 先查用户，再拿用户 id 查订单，两个结果都要
        var both = Mono.just("user-42")
                .zipWhen(userId -> Mono.just("订单5张（属于 " + userId + "）"))
                .block();
        System.out.println("zipWhen = 前值[" + both.getT1() + "] + 后值[" + both.getT2() + "]");

        // zipWith：与 zipWhen 同族，只是第二个流不依赖前值（两个已知的 Mono 直接配对）
        var paired = Mono.just("左").zipWith(Mono.just("右")).block();
        System.out.println("zipWith = " + paired.getT1() + " 配 " + paired.getT2());
    }

    /**
     * 【反直觉实验 9】zipWhen 前值空 → 后路永不触发！查库分支不执行且无报错
     * 看点：缓存 miss（空 Mono）后面的"回源查库"一行都没跑，也没有任何异常
     */
    @Test
    void test06() {
        // zipWhen 的返回类型是 Mono<Tuple2<前值,后值>>——不是后值本身（编译器会替你记住这点）
        Mono<String> cacheMiss = Mono.empty();   // 缓存没有

        var chain = cacheMiss.zipWhen(v -> {
            System.out.println("回源查库执行了！（如果这行没打印，说明后路没触发）");
            return Mono.just("库里的值");
        });

        System.out.println("zipWhen 前值为空的结果 = " + chain.block() + "（null，且上面没打印任何回源日志）");
    }

    /**
     * zip 一个源报错 → 整体立刻失败：error 优先于其他源的正常完成
     */
    @Test
    void test07() {
        try {
            Mono.zip(
                    Mono.just("正常源"),
                    Mono.error(new IllegalStateException("风控接口超时")),
                    Mono.just("另一个正常源")
            ).block();
        } catch (IllegalStateException e) {
            System.out.println("zip 整体失败，异常 = " + e.getMessage());
        }
    }
}
```

**✅ 立即验证**：跑 `test01`、`test02`。预期控制台输出（逐字）：

```
两源 zip = 用户信息 + 订单列表
三源 zip = 用户信息 / 订单列表 / 风控评分
组合函数版 = 商品详情（库存数）
varargs 版 = 汇总: A | B | C
```

失败排查：`getT3()` 编译不过 → 你用了两源版（Tuple2 只有 T1/T2），源数决定 Tuple 数；varargs 版的 `parts[i]` 是 `Object` → 直接 `String.join` 会编译错，要 `parts[i] + ""` 或强转（Object[] 是 varargs 版的代价，两源时优先组合函数版）。

## 3. 实验七：任一源空 → 整体空——本系列最安静的一个坑（test03）

**✅ 立即验证**：跑 `test03`。预期控制台输出（逐字）：

```
d2 为空时 zip 的结果 = null（注意：不是报错，是 null！）
给 d2 兜底后 = 有值A / 有值B / 无评分
```

失败排查：结果不是 null 而是正常拼串 → 你不小心给 `d2` 加了 `defaultIfEmpty`；测试红屏 NPE → 你在 `.map(t -> ...)` 之外又对结果做了 `.length()` 之类操作（null 下游没防护）。

为什么这样设计：zip 的语义是"**等所有源各出**一个值，配成一组"——空 Mono 的完成信号没有值可配，三元组永远凑不齐，zip 只能放弃配对直接完成。它**不是 bug，是语义**；但"查不到评分"这种**合法的空**混进来，结果就是整页数据消失。两条工程纪律：

1. 参与 zip 的每个源，**想清楚空值语义**：合法的空 → 先 `defaultIfEmpty(兜底值)` 再进 zip；"空就是异常" → 先 `switchIfEmpty(Mono.error(...))`（06 篇）；
2. 响应式链的出口处对"null"保持警惕——`block()` 得 null 而没报错，八成是哪层空短路了。

`defaultIfEmpty` 的完整规格（javap 实证自 3.8.6）——它是"空值兜底"的最小工具，规格里有一条容易误判的边界：

| 项 | 内容 |
|----|------|
| 签名 | `public final Mono<T> defaultIfEmpty(T defaultValue)`（单重载，final） |
| 返回值 | `Mono<T>`：有值时原样发射各值；**仅当上游空完成（直接 onComplete）时**发射 `defaultValue` 后完成 |
| 不生效场景 | **对 error 信号不生效**——错误照常沿链传播，不会被换成兜底值（兜错误是 06 篇 `onErrorReturn`/`onErrorResume` 的职责） |
| 与 zip 的配合 | 兜底值加在**进 zip 之前的源上**（实验那样写 `d2.defaultIfEmpty("无评分")`），加在 zip 结果上救不了空短路——zip 已经整体空了 |

## 4. 实验八：以最慢者为准（test04）

**✅ 立即验证**：跑 `test04`。预期控制台输出（毫秒数你的机器会不同，判据是 ≈300 不是 ≈410）：

```
拿到 = 慢源(300ms)，总耗时 = 302ms（≈最慢源）
```

失败排查：总耗时接近 410ms → 三段是**串行**了——检查是不是把 zip 写成了 `zipWith` 串在链上多次（`a.zipWith(b).zipWith(c)` 依然是并发的，真正串行的是 02 篇 `concatMap` 那种逐个订阅）。

对比 02 篇的 flatMap：flatMap 是"发者不等待，到货即输出"（多值流，无配对语义）；zip 是"等齐再走"（对齐语义）。**并发拿多份数据、一令都不能少、最后合成一个响应**——这就是 zip 的岗位。

## 5. zipWhen / zipWith：前值驱动的组合（test05）

**✅ 立即验证**：跑 `test05`。预期控制台输出（逐字）：

```
zipWhen = 前值[user-42] + 后值[订单5张（属于 user-42）]
zipWith = 左 配 右
```

失败排查：`zipWhen` 的 Lambda 拿不到前值 → 检查函数签名是 `Function<T, Mono<? extends T2>>`（入参是前值、返回 Mono）；想要"只留后值不要前值" → 那是 `flatMap` 的活（02 篇），zipWhen 的特征恰恰是**两个都留**。

三兄弟分工：**zip = 已知的 N 个流对齐**；**zipWhen = 看到前值才能造下一个流，但两个结果都留**；**flatMap = 看到前值造下一个流，只留新流**。`zipWhen` 返回 `Mono<Tuple2<前值,后值>>`——这不是后值本身，类型系统会替你记住（写错直接编译不过）。

`zipWhen` / `zipWith` 的完整规格（javap 实证自 3.8.6，各两个重载）：

| 操作符 | 实证签名（节选） | 返回值 | 空值行为 |
|--------|-----------------|--------|---------|
| `zipWhen` | `zipWhen(Function<T, Mono<? extends T2>>)`；`zipWhen(fn, BiFunction<T, T2, O>)` | 单参版 `Mono<Tuple2<T, T2>>`；双参版 `Mono<O>` | **前值空 → 后路永不触发**，整体空完成（实验九） |
| `zipWith` | `zipWith(Mono<? extends T2>)`；`zipWith(Mono, BiFunction<T, T2, O>)` | 同上 | 任一源空 → 整体空（与 `Mono.zip` 同一语义） |

双参重载的 `BiFunction` 让你免拆 Tuple 直接把两值合成最终值——与 zip 的组合函数版同理；前值可能为空的场景先 `defaultIfEmpty`（§3）再 zipWhen，或者换成 `switchIfEmpty` 分支（§6 的"缓存回源"正解）。

## 6. 实验九：zipWhen 前值空 → 后路永不触发（test06）

**✅ 立即验证**：跑 `test06`。预期控制台输出（逐字）：

```
zipWhen 前值为空的结果 = null（null，且上面没打印任何回源日志）
```

失败排查：打印了"回源查库执行了" → 你的 `cacheMiss` 不是空 Mono（改成 `Mono.empty()` 再跑）；编译不过 `Mono<String> chain = ...` → 正是 §5 说的返回类型问题，用 `var` 或显式 `Mono<Tuple2<String,String>>`。

和实验七同根同源：**空值沿链传播，短路一切下游**。"缓存没有就回源"的直觉写法在响应式里是错的——`zipWhen` 不会替你触发"else 分支"，正确的缓存兜底形态是 `cacheHit.switchIfEmpty(Mono.defer(() -> loadFromDb(id)))`（`switchIfEmpty` 是"空值else"，06 篇展开）。

## 7. 一个源报错：整体立刻失败（test07）

**✅ 立即验证**：跑 `test07`。预期控制台输出（逐字）：

```
zip 整体失败，异常 = 风控接口超时
```

失败排查：没抛异常拿到了 Tuple → `Mono.error` 写成了 `Mono.just(new IllegalStateException(...))`（那只是"值为一个异常对象"，不是错误信号）。

三态齐了，zip 的完整行为表：

| 源的状态 | zip 整体 |
|---------|---------|
| 全部有值 | Tuple（等最慢者） |
| 任一源空 | **整体空**（安静） |
| 任一源报错 | **整体失败**（第一个 error 传播） |

## 8. 在 Spring AI Agent 系统里的落点

| 操作符 | Agent 链上的岗位 |
|--------|-----------------|
| `zip` | 并发调多个模型/多个检索源/多天数据（[教程 06-RedisReactive技术/14-综合实战：迷你状态后端] 的签到判定、多路召回合成一个上下文窗口） |
| `zip` + `defaultIfEmpty` | 任一源可能合法为空时的标准防短路姿势 |
| `zipWhen` | "先鉴权拿到用户，再并行拿它的配置与配额，三个都要"的前值驱动编排 |
| error 传播 | 任一供应商失败即整体失败的快速失败语义；要"部分成功"请用 06 篇 onErrorResume 包单个源 |
| `zip` 的等待哲学 | **并行的"等"**——等闸门结果与等请求体是两段独立等待，`Mono.zip(gateCheck, body)` 让它们同时跑，总耗时 = max 而非相加（00 篇"剧本与以后"的并行章）；对照 02 篇三病例：串行等只能住在链上，`String body` 版连并行的资格都没有 |

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | `Mono.zip(d0,d1,d2)` 四问答得全 | 并发跑 / 等最慢者 / 任一空→整体空 / 任一错→整体失败（§1、§4、§3、§7） |
| 2 | zip 的四种重载形态说得清 | Tuple 版 ×7 / 组合函数版 / varargs 版 / Iterable 版（§1 表） |
| 3 | zip、zipWhen、flatMap 的分工 | 已知 N 流对齐 / 前值驱动两值都留 / 前值驱动只留新流（§5） |
| 4 | 空短路的两条工程纪律 | 合法空先 defaultIfEmpty；"空即异常"先 switchIfEmpty（§3） |
| 5 | zipWhen 的返回类型 | `Mono<Tuple2<前值,后值>>`，不是后值（§5、§6） |
| 6 | "缓存 miss 回源"的正确写法 | `switchIfEmpty(Mono.defer(() -> loadFromDb(id)))`，不是 zipWhen（§6） |

**生产态提示**：zip 的各源是并发订阅的，某源内部跑在阻塞 IO 上时（08 篇）它会拖住整体——zip 前先给阻塞源 `subscribeOn(boundedElastic)`；varargs 版拿 `Object[]` 丢类型，源数固定时永远优先 Tuple 版或组合函数版。



**适用 / 不适用**（本实验场边界）：**适用**：多源按位配对（zip 家族）、任一完成即短路（firstWithSignal）、聚合前的组合选型。**不适用**：需要「全 A 后全 B」顺序保证（那是 concat，→ 04 篇）；背压策略深水（→ 03 夹 02 篇）。

### 合上书自测

1. zip 的三态行为表：全部有值 / 任一源空 / 任一源报错，整体各是什么？（判据：§7 表）
2. "缓存 miss 就回源"为什么不能用 `zipWhen` 写？正确的响应式写法长什么样？（判据：§6——前值空后路永不触发；`switchIfEmpty(Mono.defer(...))`）
3. `zipWhen` 的返回类型是什么？"只要后值不要前值"该换成哪个操作符？（判据：§5——`Mono<Tuple2<前值,后值>>`；flatMap）
4. `defaultIfEmpty` 对 error 信号生效吗？"合法的空"与"空就是异常"分别用什么操作符兜？（判据：§3 规格表——不生效；`defaultIfEmpty` vs `switchIfEmpty(Mono.error(...))`）
5. varargs 版 zip 里 `parts[i]` 是什么类型、要额外做什么才能 `String.join`？源数量在编译期已知时优先哪种重载？（判据：§2 失败排查 + §1 表）

**延伸阅读（可选，非前置）**：多流合流的另一半（merge/concat/combineLatest） → [教程 04-Reactor响应式实操/04-组合下：merge·concat·combineLatest]；空与错误的完整处理家族 → [教程 04-Reactor响应式实操/06-错误处理家族]；Redis 语境的 zip 实战 → [教程 06-RedisReactive技术/14-综合实战：迷你状态后端]。
