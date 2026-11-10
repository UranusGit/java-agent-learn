# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 03-组合上：zip家族与短路

> **定位**：你是在 [教程 06-RedisReactive技术/14-综合实战：迷你状态后端] 里遇到 `Mono.zip(d0, d1, d2)` 才来学这个系列的——本篇就把这行代码的**全部语义**一次讲透：并发对齐、三种重载形态、以最慢者为准、以及最安静的坑——**任一源是空 Mono，整体直接变空**（不报错、不给默认值、`block()` 得 null）。外加前值驱动的 `zipWhen`/`zipWith`。概念原理见 [教程 03-WebFlux与响应式编程/01-Reactor核心] §3。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**；建议先读 [教程 04-Reactor响应式实操/01-创建与惰性求值]（"空 Mono 的 block 是 null"是本篇实验的钥匙）、[教程 04-Reactor响应式实操/02-变换与flatMap三兄弟]（zip 是 flatMap 的"N 流对齐"对照组）。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证；`zip` 的 Tuple2-Tuple8 重载、`Iterable`+Function、varargs+Function 版全部实证存在）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/test/Test03.java`，方法 `test01`-`test07`。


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
// src/test/java/test/test25/test/Test03.java
package test.test25.test;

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

```mermaid
sequenceDiagram
    participant C as 前值源（缓存）
    participant Z as zipWhen
    participant L as 后路 lambda（回源查库）
    Note over C,L: 前值有值：两条流都留
    C-->>Z: 发出前值 user-42
    Z->>L: 用前值构造后路流
    L-->>Z: 发出后值
    Note over Z: 合成 Tuple2⟨前值, 后值⟩
    Note over C,L: 前值空（缓存 miss）：整体空，后路永不触发
    C-->>Z: 只发 onComplete，没有值
    Note over Z,L: zipWhen 直接空完成——lambda 一次都没执行，也无报错
```

读图引导：这张时序图回答"缓存 miss 时回源分支为什么一行都没跑"——zipWhen 必须先拿到前值才能构造后路流；前值空完成会让它直接空收场，后路 lambda 根本没有被调用的时机。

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

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Z["Mono.zip(d0, d1, d2)：并发订阅，等各源各出一个值"] --> E{"先到的是哪种信号？"}
    E -->|"任一源报错"| ERR["整体立刻失败<br/>第一个 error 向外传播"]
    E -->|"任一源空完成"| EMPTY["整体空完成（静默）<br/>无值、无错误、block 得 null"]
    E -->|"三个源都出值"| OK["按源位置装进 Tuple3<br/>总耗时 ≈ 最慢源"]
    EMPTY --> FIX1["合法空：进 zip 前 defaultIfEmpty(兜底值)"]
    EMPTY --> FIX2["空即异常：进 zip 前 switchIfEmpty(Mono.error(...))"]
    ERR --> FIX3["单源 onErrorResume 包住这一路<br/>整体才不被一路拖垮"]
```

读图引导：这张图把 zip 的三种信号结局和各自的补救动作放在同一条决策线上——读者最容易混淆的"空"与"错"在这里分叉，而且两条补救都要发生在**进 zip 之前**。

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

## 10. 深水区：zip 家族新手坑三连（test08 - test10，/tmp 实跑取证）

> **读法导览**：§2-§7 把 zip 的主行为表立住了（等齐配对 / 以最慢者为准 / 任一空整体空 / 任一错整体失败），本节把最容易摔的三跤各做成一个 `@Test`（接续编号 test08-test10），每条结论先在 /tmp 单文件小程序（reactor-core 3.8.6）上实跑取证再落文档。方法接在 §2 的 `Test03` 类里，需补一条 import：`reactor.core.publisher.Flux`（§2 类头只有 Mono）；类尾随 test09 补两个小工具 `intAt`/`strAt`（test10 复用）。

### 10.1 坑①：任一路 empty → 整体 empty 静默完成——多值流的 zipWith 同款（test08）

§3 的实验七用 `Mono.zip` 证过"整体变空"，这里补上两块拼图：**信号级证据**（到底有没有报错）与 **Flux 多值流的同款语义**。zip 的配对像舞会开席——每路至少来一个人，这桌才开得了席；任一队伍缺席，整桌不是"吵起来"（报错），是**安静散场**（空完成）。

```java
    /**
     * 【增补坑①】zip 任一路 empty → 整体 empty 静默完成：没有值、没有异常，只有一声 onComplete
     * 看点：信号级证据——errored 标志全程 false；Flux 多值流的 zipWith 同款语义
     */
    @Test
    void test08() {
        var zipped = Mono.zip(Mono.just("有值A"), Mono.<String>empty());

        StringBuilder got = new StringBuilder();
        boolean[] errored = {false};
        zipped.subscribe(got::append, e -> errored[0] = true);   // 旁听信号：来的是值还是错

        System.out.println("值 = [" + got + "]，报错 = " + errored[0] + "，block() = " + zipped.block());

        // 多值流同款：Flux.zipWith 一个空源——整体空收场，同样无异常
        var fromFlux = Flux.just("a", "b").zipWith(Mono.<String>empty())
                .collectList()
                .block();
        System.out.println("Flux zipWith(empty) = " + fromFlux);
    }
```

**✅ 立即验证**：跑 `test08`。预期控制台输出（逐字）：

```
值 = []，报错 = false，block() = null
Flux zipWith(empty) = []
```

失败排查：`errored` 变成了 true → 你的"空源"写成了 `Mono.error`（空与错是两种信号，§1 四问答卷的第 2/4 问就是它们的分界）；编译不过 `Flux` → import 没补。

判读：三样全空——`got` 没值、`errored` 没翻、`block()` 得 null，全程只有一声 onComplete。这就是"静默"的实锤：只在出口 `block()` 拿值不判 null，空短路就**无声地**吃掉整条链。Flux 多值流同款：`zipWith(空源)` = 0 对配对、空列表、无异常——any-source-empty 不是 `Mono.zip` 的特例，是 zip 家族的通用语义（与 §3 实验七、§6 实验九的 zipWhen 前值空同根）。

### 10.2 坑②：元素个数对不齐——以最短流收口，长流剩余元素的两种下场（test09）

zip 是"齐步走"：最短的流走完，整体收口。长流多出来的元素去哪了？实测两种下场——**慢生产的**被取消（根本没被生产出来）；**已生产的**留在配对缓冲里被丢弃（生产了也没人配）。像接龙凑对：短队走光，长队排着的号全部作废，已经发到手的号同样作废。

```java
    /**
     * 【增补坑②】zip 以最短流收口：慢生产的剩余元素"从未出生"（取消在发射前生效），
     *             已生产的剩余元素"生产了也没配对"（丢弃）
     */
    @Test
    void test09() {
        // ① 慢生产的长流：剩余元素根本没被生产
        Flux<Integer> long5 = Flux.concat(
                intAt(1, 0), intAt(2, 100), intAt(3, 200), intAt(4, 300), intAt(5, 400));
        Flux<String> short2 = Flux.concat(strAt("a", 50), strAt("b", 150));

        long5.zipWith(short2)
                .doOnNext(p -> System.out.println("配对 -> " + p))
                .doOnComplete(() -> System.out.println("zip 完成——短流走光，配对结束"))
                .blockLast();
        System.out.println("① 长流的 3/4/5：零生产日志（被取消，没发射过）");

        // ② 即时生产的长流：全部生产了，只配对到短流的长度
        Flux<Integer> instant5 = Flux.range(1, 5)
                .doOnNext(v -> System.out.println("  长流生产 -> " + v));
        var pairs = instant5.zipWith(Flux.concat(strAt("a", 50), strAt("b", 150)))
                .collectList()
                .block();
        System.out.println("② 生产了 5 个，配对只有 = " + pairs);
    }

    private Mono<Integer> intAt(int v, long delayMillis) {
        return Mono.just(v).delayElement(Duration.ofMillis(delayMillis));
    }

    private Mono<String> strAt(String v, long delayMillis) {
        return Mono.just(v).delayElement(Duration.ofMillis(delayMillis));
    }
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（逐字）：

```
配对 -> [1,a]
配对 -> [2,b]
zip 完成——短流走光，配对结束
① 长流的 3/4/5：零生产日志（被取消，没发射过）
  长流生产 -> 1
  长流生产 -> 2
  长流生产 -> 3
  长流生产 -> 4
  长流生产 -> 5
② 生产了 5 个，配对只有 = [[1,a], [2,b]]
```

失败排查：①里打印了 3 → 长流没被取消（你把 `zipWith` 写成了先 `collectList` 长流再配——那就不是 zip 了）；②里配对多于 2 对 → 短流不止 2 个值。

判读：①的"零生产日志"是取消语义的铁证——短流 onComplete 的瞬间 zip 整体完成并**取消**长流，200ms 后才该出生的 3/4/5 再也没机会发射；②的 5 行生产日志说明元素**全部生产了**（被 zip 的预取缓冲接住），但配对只出到短流长度——多生产的被丢弃。工程推论：zip 不是"全量对齐"是"齐步走"——两边数量天然不对齐时（一路分页全量、一路增量），先想清楚**截断语义**再上 zip。

### 10.3 坑③：一路报错——默认"即刻清场" vs `zipDelayError`"收完再错"（test10）

§7 立过"任一源报错 → 整体立刻失败"，"立刻"二字值得单独验一次：默认 zip 的 error 是**即刻清场**——哪怕另一路的值马上就到，也一个都出不了场。要让没炸的源"把话说完"，换 `zipDelayError`。**但注意它的家族边界（javap 实证 3.8.6）**：`zipDelayError` 是 **Mono 独有**（Tuple2-Tuple8 + Iterable + varargs 共 9 个重载）；`Flux` 上**不存在** `zipDelayError`（javap 零命中），`zipWith` 的 4 个重载也**都没有 delayError 参数**——Flux 多值流要这个语义只能改用 04 篇的 `mergeDelayError`，或先把单路错误翻译成正常值再进 zip。默认版像"一颗雷响了立刻清场"，delayError 版像"等全场撤完再引爆"。

```java
    /**
     * 【增补坑③】默认 zip：error 即刻清场（慢源的值全部陪葬）；
     *             Mono.zipDelayError：等所有源终止才报错；两路都错 → CompositeException
     */
    @Test
    void test10() {
        // ① 默认：B 路 ~100ms 炸——A 路的值（200/400/600ms）一个都没出场
        Flux<Integer> slowVals = Flux.concat(intAt(1, 200), intAt(2, 400), intAt(3, 600));
        Flux<Integer> bombs = Flux.concat(
                intAt(9, 50),
                Mono.<Integer>error(new IllegalStateException("B 路炸了"))
                        .delaySubscription(Duration.ofMillis(50)));
        long t = System.currentTimeMillis();
        try {
            slowVals.zipWith(bombs)
                    .doOnNext(p -> System.out.println("配对 -> " + p))
                    .blockLast();
        } catch (RuntimeException e) {
            System.out.println("@" + (System.currentTimeMillis() - t) + "ms 整体失败 = " + e.getMessage());
        }

        // ② Mono.zipDelayError：等所有源终止才报错（Mono 独有 API）
        Mono<String> slowM = Mono.just("慢源的值").delayElement(Duration.ofMillis(300));
        Mono<String> errM = Mono.<String>error(new IllegalStateException("快源炸了"))
                .delaySubscription(Duration.ofMillis(50));
        t = System.currentTimeMillis();
        try {
            System.out.println("zipDelayError 结果 = " + Mono.zipDelayError(slowM, errM).block());
        } catch (RuntimeException e) {
            System.out.println("@" + (System.currentTimeMillis() - t) + "ms 才报错 = " + e.getMessage());
        }

        // ③ 两路都错：合并成 CompositeException（多路错误的合并包装，逐路装在 suppressed 里）
        Mono<String> e1 = Mono.<String>error(new IllegalStateException("第一路炸"))
                .delaySubscription(Duration.ofMillis(100));
        Mono<String> e2 = Mono.<String>error(new IllegalStateException("第二路炸"))
                .delaySubscription(Duration.ofMillis(200));
        try {
            Mono.zipDelayError(e1, e2).block();
        } catch (RuntimeException ex) {
            System.out.println("异常类型 = " + ex.getClass().getSimpleName());
            for (Throwable s : ex.getSuppressed()) {
                System.out.println("  携带 -> " + s.getMessage());
            }
        }
    }
```

**✅ 立即验证**：跑 `test10`。预期控制台输出（毫秒数有波动；判据：①失败时间戳在 ~100ms 级而非慢源的 200ms+，且没有任何配对行；②报错时间戳 ≈300ms——等慢源终止后才炸）：

```
@113ms 整体失败 = B 路炸了
@306ms 才报错 = 快源炸了
异常类型 = CompositeException
  携带 -> 第一路炸
  携带 -> 第二路炸
  携带 -> #block terminated with an error
```

失败排查：①有配对行 → B 路的雷没装上（`Mono.error` 写成了 `Mono.just`）；②在 ~50ms 就报错 → 你用的还是默认 `zip`（换成 `zipDelayError`）；③只看到一条错误 → `getSuppressed()` 忘了遍历（CompositeException 的各路错误装在 suppressed 里）。

判读三拍：①默认版 error @~100ms 出场——即刻清场，慢源的 1/2/3 全部陪葬；②`zipDelayError` 等到 @~300ms（慢源终止）才报错——收完再错，且单路错误**不包壳**（直接是原异常）；③两路都错合并成 `CompositeException`，逐路错误从 `getSuppressed()` 取——第三条 `#block terminated with an error` 不是源错误，是 `block()` 自己补的调用点注脚（Reactor 给每个从 block 抛出的异常附加一条出处标记，帮你认出"这一炸是从 block 出去的"）。

与错误排布的衔接：delayError 只管"错误**何时**出场"，不管"错误**在哪**接"——接错位置的排布铁律见 [教程 04-Reactor响应式实操/06-错误处理家族] §11（onErrorResume 的捕获范围 = 它的上游，放错位置接不住）。"多路各自可能挂、哪路挂了兜哪路"的正确排布 = **进 zip 之前**给单路挂 `onErrorResume`，整体 delayError 只做收尾。

### 本节速查与自查

| 场景 | 行为 | 实证 |
|------|------|------|
| 任一路 empty | 整体 empty，静默（无值无错，只有 onComplete） | test08 |
| 个数对不齐 | 以最短流收口；剩余 = 取消（没生产）或丢弃（生产了没配对） | test09 |
| 一路报错（默认） | 即刻清场——另一路的值全部陪葬 | test10① |
| 一路报错（`zipDelayError`，仅 Mono） | 等所有源终止才报错；多路错误合成 `CompositeException` | test10②③ |
| Flux 要 delayError | zip 家族没有——`mergeDelayError`（04 篇）或单路先 `onErrorResume` | javap 零命中 |

**本节自查**：一条 Agent 链要并发拿"用户画像 + 订单 + 风控评分"，评分**合法可为空**、且评分接口挂了不许拖垮整页——三连坑各威胁哪个需求，标准防坑写法是哪两步？（判据：评分源进 zip 前 `defaultIfEmpty`（坑①/§3）+ 单路 `onErrorResume` 在进 zip 前挂好（坑③衔接段）。）



## 11. 企业级应用场景（test11 - test13 增补）

> **读法导览**：zip 家族在企业里的三大岗位——**多路前置检查并发判门**（组合函数版免拆 Tuple）、**可选数据源的空短路事故与修复**（varargs 版 + `defaultIfEmpty` 进 zip 前）、**前值驱动的租户配额门**（`zipWhen` 双留）。三个场景 demo 追加在 §2 的 `Test03` 类里（`test11`-`test13`，无需新增 import——`Mono`/`Flux`/`Duration` 类头已有），IDE 绿三角或 `mvn test -Dtest=Test03` 跑，控制台对预期输出。

### 11.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 运维发布 | 发布前 DB 迁移 + 缓存预热双检查 | 串行检查浪费一半时间 | `zip` 组合函数版（本节 test11） |
| 报表 | 可选渠道今天没数据，整页报表消失 | 空源裸进 zip 整体静默变空 | varargs 版 + `defaultIfEmpty`（本节 test12） |
| SaaS | 租户配额门要先查租户再查配额 | 前值驱动且两个值都要 | `zipWhen`（本节 test13） |
| 网关 | 聚合页三下游并发取数 | 任一下游合法为空 → 整页丢 | 进 zip 前 `defaultIfEmpty`（§3） |
| 金融 | 多供应商报价对齐成一单 | 以最慢者为准的耗时账 | `zip` 等最慢者（实验八） |
| AI 平台 | 多路召回合成上下文窗口 | 每路各出一个值才能合成 | `zip` 对齐语义（§1） |
| 缓存 | "缓存 miss 就回源"不生效 | zipWhen 前值空后路不触发 | `switchIfEmpty`（§6） |
| 健康巡检 | 双下游并发探测聚合判定 | 一路失败拖垮整次巡检 | 单路 `onErrorResume`（坑③衔接段） |
| 考勤 | 多天签到位按位与判定 | 任一天空 → 判定整体空 | 06 夹同款 `zip` + `defaultIfEmpty`（§3） |
| 支付 | 三表（账户/订单/风控）齐才放行 | 一表查无此人静默丢全部 | 空即异常 `switchIfEmpty(Mono.error)`（§3） |
| 灰度 | 多实例状态齐备才切流 | "齐"的对齐语义 | `zip` 等齐配对（§7 表） |
| 审计 | 多源事件按位置配对成审计行 | 源数固定时 varargs 丢类型 | Tuple 版优先（§1 表） |

### 11.2 场景一：发布前置检查——两路并发，组合函数直接出判定

**业务现场**：发布流水线的最后闸门：DB 迁移完成 + 缓存预热完成，**两路都就绪才放行**。两路检查是独立慢操作（100ms/200ms），串行检查白花 100ms。

**痛点**：先 `block()` 两个检查再 if 判断——串行；`zip` 的 Tuple 版拿完还要手动拆、手动与——样板多。

**落点**：`zip(Mono, Mono, BiFunction)` 组合函数版（test02 已验形态）——两路并发（总耗时 ≈ 最慢者），判定函数直接产出最终结论，不经过 Tuple。

```java
// src/test/java/test/test25/test/Test03.java —— 追加方法（接在 test10 之后）
/**
 * 发布前置检查：DB 迁移 + 缓存预热两路并发，组合函数直接出"放行/阻止"判定
 * 看点：耗时 ≈ 最慢者（200ms）；第二段"缓存未就绪"给 false 也能进判定
 */
@Test
void test11() {
    long t = System.currentTimeMillis();
    String verdict = Mono.zip(
            check(100),                                  // DB 迁移检查：100ms 后就绪
            check(200),                                  // 缓存预热检查：200ms 后就绪
            (db, cache) -> db && cache ? "放行发布" : "阻止发布")   // 组合函数：免拆 Tuple 直接判
        .block();
    System.out.println("结论 = " + verdict + "，耗时=" + (System.currentTimeMillis() - t) + "ms（≈200 最慢者）");

    // 缓存侧未就绪：同样并发，判定函数给出阻止
    String blocked = Mono.zip(
            check(100),
            Mono.just(false).delayElement(Duration.ofMillis(150)),   // 缓存侧回报未就绪
            (db, cache) -> db && cache ? "放行发布" : "阻止发布")
        .block();
    System.out.println("缓存未就绪 → " + blocked);
}

/** 模拟一次前置检查：指定毫秒后回报"就绪" */
private Mono<Boolean> check(long millis) {
    return Mono.just(true).delayElement(Duration.ofMillis(millis));
}
```

**✅ 立即验证**：跑 `test11`。预期控制台输出（毫秒数以实测为准，判据 ≈200 而非 300）：

```
结论 = 放行发布，耗时=212ms（≈200 最慢者）
缓存未就绪 → 阻止发布
```

失败排查：耗时 ≈300ms → 两个检查串行了（写成了 `check(100).flatMap(v -> check(200)...)`——串行等是 flatMap 的形态，并发等是 zip 的形态）；第二段没判"阻止" → false 被你写成了 `Mono.empty()`（空进 zip 是整体空，不是 false——空与 false 是两种信号）。

### 11.3 场景二：日报表的可选渠道——空短路把整页吃了，兜底要加在源上

**业务现场**：日报表由三路数据拼成：国内、合作方必有值；**海外渠道是可选源**——今天没海外数据时它返回空 Mono。某天报表整页消失，无报错、无告警。

**痛点**：可选源的"合法的空"裸进 zip → 三元组永远凑不齐 → **整体静默变空**（§3 实验七）。修复的关键位置：`defaultIfEmpty` 加在**进 zip 之前的源上**——加在 zip 结果上救不了已经空掉的整体。

**落点**：varargs 版 `zip(Function, Mono...)`（§1 表）拼日报 + 可选源前置 `defaultIfEmpty`。

```java
// src/test/java/test/test25/test/Test03.java —— 追加方法
/**
 * 可选渠道空短路：海外源没数据 → 整页静默变空；修复 = 进 zip 前 defaultIfEmpty
 * 看点：无兜底 block 得 null（整页丢失）；兜底后三路齐全
 */
@Test
void test12() {
    Mono<String> domestic = Mono.just("国内=1200");          // 国内：必有值
    Mono<String> partner  = Mono.just("合作方=300");          // 合作方：必有值
    Mono<String> oversea  = Mono.empty();                    // 海外：可选源——今天没有数据（合法的空）

    // 事故形态：可选源裸进 zip → 三元组凑不齐 → 整体静默变空
    String broken = Mono.zip(parts -> "日报: " + String.join(" | ", parts[0] + "", parts[1] + "", parts[2] + ""),
            domestic, partner, oversea).block();
    System.out.println("无兜底 → " + broken + "——整页静默丢失");

    // 修复形态：兜底值加在"进 zip 之前"的源上——空源变成有值源，配对照常成立
    String safe = Mono.zip(parts -> "日报: " + String.join(" | ", parts[0] + "", parts[1] + "", parts[2] + ""),
            domestic, partner, oversea.defaultIfEmpty("海外=0（今日无数据）")).block();
    System.out.println("兜底后 → " + safe);
}
```

**✅ 立即验证**：跑 `test12`。预期控制台输出（逐字）：

```
无兜底 → null——整页静默丢失
兜底后 → 日报: 国内=1200 | 合作方=300 | 海外=0（今日无数据）
```

失败排查：无兜底版没得 null 而是拼出了日报 → 你的 `oversea` 不是空 Mono（改成 `Mono.empty()` 再跑）；兜底版仍是 null → `defaultIfEmpty` 加在了 zip **结果**上（§3 的位置纪律：救整体没用，兜底要落在源上）；`parts[i]` 直接 `String.join` 编译不过 → varargs 版的 `Object[]` 代价（§2 排查同款），要 `parts[i] + ""`。

### 11.4 场景三：租户配额门——先查租户再查配额，两个值都要

**业务现场**：SaaS 网关的配额门：请求进来先解析租户 ID，**拿着租户 ID 查该租户的配额**——之后定级（高等级直通 / 普通排队限速）同时需要"租户是谁"与"配额多少"两个值。

**痛点**：`flatMap` 链查完配额只剩配额值，租户 ID 得另传变量；`zip` 又不是前值驱动（配额查询依赖租户值，没法两个独立源先组好）。

**落点**：`zipWhen`——前值驱动、**前后两个值都留**（返回 `Tuple2`，§5 三兄弟分工里"看到前值才能造下一个流，但两个结果都留"的那一个）。

```java
// src/test/java/test/test25/test/Test03.java —— 追加方法
/**
 * 租户配额门：zipWhen 前值驱动查配额——前值（租户）与后值（配额）双留，定级两样都要
 * 看点：both.getT1() = 租户、getT2() = 配额——Tuple2 双留是 zipWhen 的形态特征
 */
@Test
void test13() {
    var both = Mono.just("tenant-a")
            .zipWhen(tid -> quotaOf(tid))                // 前值驱动：看到租户才发起配额查询
            .block();
    System.out.println("租户 = " + both.getT1() + "，配额 = " + both.getT2());

    boolean high = Integer.parseInt(both.getT2()) >= 500;
    System.out.println("定级 = " + (high ? "高等级（直通）" : "普通（排队限速）") + "（前值+后值齐了才能定级——zipWhen 双留的形态）");
}

/** 模拟配额服务：拿着租户 ID 查配额（一次网络调用） */
private Mono<String> quotaOf(String tenantId) {
    return Mono.just("600").delayElement(Duration.ofMillis(50));
}
```

**✅ 立即验证**：跑 `test13`。预期控制台输出（逐字）：

```
租户 = tenant-a，配额 = 600
定级 = 高等级（直通）（前值+后值齐了才能定级——zipWhen 双留的形态）
```

失败排查：编译报错拿不到 `getT2` → 你写成了 `flatMap`（只留新流，没有 Tuple——要"两个都留"是 zipWhen 的存在理由）；配额查询没执行且结果为 null → 租户 Mono 是空的（§6 实验九：zipWhen 前值空后路永不触发——配额门的前置是"租户必须解析成功"，用 `switchIfEmpty(Mono.error)` 守门）。

**一问自查**：发布检查要"并发出判定"、日报要"可选渠道兜底"、配额门要"前值驱动双留"——三个诉求各配 zip 家族的哪个形态？（判据：并发 + 直接合成 = 组合函数版 `zip(a, b, fn)`；可选源 = 进 zip 前 `defaultIfEmpty`；前值驱动两值都留 = `zipWhen`——三者都是"等齐配对"语义的不同投影。）

### 合上书自测

1. zip 的三态行为表：全部有值 / 任一源空 / 任一源报错，整体各是什么？（判据：§7 表）
2. "缓存 miss 就回源"为什么不能用 `zipWhen` 写？正确的响应式写法长什么样？（判据：§6——前值空后路永不触发；`switchIfEmpty(Mono.defer(...))`）
3. `zipWhen` 的返回类型是什么？"只要后值不要前值"该换成哪个操作符？（判据：§5——`Mono<Tuple2<前值,后值>>`；flatMap）
4. `defaultIfEmpty` 对 error 信号生效吗？"合法的空"与"空就是异常"分别用什么操作符兜？（判据：§3 规格表——不生效；`defaultIfEmpty` vs `switchIfEmpty(Mono.error(...))`）
5. varargs 版 zip 里 `parts[i]` 是什么类型、要额外做什么才能 `String.join`？源数量在编译期已知时优先哪种重载？（判据：§2 失败排查 + §1 表）

**延伸阅读（可选，非前置）**：多流合流的另一半（merge/concat/combineLatest） → [教程 04-Reactor响应式实操/04-组合下：merge·concat·combineLatest]；空与错误的完整处理家族 → [教程 04-Reactor响应式实操/06-错误处理家族]；Redis 语境的 zip 实战 → [教程 06-RedisReactive技术/14-综合实战：迷你状态后端]。
