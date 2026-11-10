# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 10-Reactor Context 实操

> **定位**：订阅级隐式传参——ThreadLocal 在响应式世界里的正牌替代品。`contextWrite`（写入）与 `deferContextual`（读取）的最小闭环、**位置敏感实验**（写入只对上游可见，写在订阅端紧邻处才读得到）、跨线程传递对照（ThreadLocal 换线程即丢，Context 跟着订阅走）、多订阅者的 Context 隔离。这是 Spring AI Advisor 链、Security 上下文、traceId 传导的共同底座。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**；建议先读 [教程 04-Reactor响应式实操/01-创建与惰性求值]（组装 vs 订阅——Context 的方向感全靠它）、[教程 04-Reactor响应式实操/08-调度器与线程实操]（ThreadLocal 对照实验用了线程切换）。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证；`contextWrite(ContextView)`/`contextWrite(Function)` 双重载、`deferContextual`、`transformDeferred`、`Context.put/delete`、`ContextView.get/getOrDefault/hasKey` 全部实证存在）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/test/Test10.java`，方法 `test01`-`test05`。


## 1. 从零说起：链切了线程，"当前用户"放在哪

命令式代码里，请求上下文（当前用户、traceId、租户）放 `ThreadLocal`——同一条线程上随手可读。响应式链**天生多线程**（08 篇：订阅在 EventLoop、阻塞在 boundedElastic、计算在 parallel），ThreadLocal 一切线程就丢了。Reactor 的答案是把上下文**绑在订阅上**而不是线程上：同一个 key，链上任何环节都能读，跨线程不丢。

两条方向感规则（本篇实验的钥匙）：

- **数据沿链下行**：`just("业务")` 的值从源流向订阅端；
- **Context 沿订阅上行**：`contextWrite` 的写入从订阅端流向源——所以**写必须发生在读取点的"下游侧"**（更靠订阅端），上游的读取点才看得见。

签名速览（javap 实证自 3.8.6）：

| API | 实证签名（节选） | 角色 |
|-----|-----------------|------|
| `contextWrite(Function)` | `contextWrite(Function<Context, Context>)` | 写入：对上游可见的变换 |
| `contextWrite(ContextView)` | `contextWrite(ContextView)` | 写入：直接放一个现成 Context |
| `deferContextual` | `static Mono/Flux.deferContextual(Function<ContextView, Publisher>)` | 读取：订阅时拿到 ContextView 再建流 |
| `Context` | `Context.empty()/of(k,v,…)`、`put/delete` | 不可变键值容器（写=生成新 Context） |
| `ContextView` | `get(key)` / `getOrDefault` / `hasKey` | 只读视图（读取点拿到的是它） |

读写两侧的完整规格（javap 实证自 reactor-core 3.8.6；`Context` 是**不可变容器**——每个"写"都生成新实例）：

**写入侧**：

| API | 完整签名 | 约束 |
|-----|---------|------|
| `contextWrite` | `contextWrite(ContextView)` / `contextWrite(Function<Context, Context>)` | Function 版对累积中的 Context 做变换，**必须返回新 Context**（对入参 `put` 后返回即可） |
| `Context` 静态工厂 | `empty()`；`of(k, v)` 到 5 对键值共 5 个重载；`of(Map)` / `of(ContextView)` | 超过 5 对改用 `of(Map)` |
| `Context` 写方法 | `put(k, v)` / `putNonNull(k, v)` / `delete(k)` / `putAll(ContextView)` | 全部返回新 Context；`putNonNull` 在值为 null 时原样返回不写入 |

**读取侧**（读取点拿到的是只读 `ContextView`）：

| 方法 | 完整签名 | key 不存在时 |
|------|---------|-------------|
| `get` | `<T> T get(Object key)`；另有按类型版 `get(Class<T>)` | 抛 `NoSuchElementException`（§3 失败排查的坑） |
| `getOrDefault` | `<T> T getOrDefault(Object key, T defaultValue)` | 返回默认值 |
| `getOrEmpty` | `<T> Optional<T> getOrEmpty(Object key)` | 返回 `Optional.empty()` |
| `hasKey` / `isEmpty` / `size` | `boolean hasKey(Object)` / `isEmpty()` / `size()` | —（防御性检查用） |

## 2. 完整测试类

```java
// src/test/java/test/test25/test/Test10.java
package test.test25.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

// 前置：00 底座 + 01 篇（组装 vs 订阅的执行模型）+ 08 篇（ThreadLocal 对照实验用到了线程切换）。
@SpringBootTest
@ActiveProfiles("test25")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test10 {

    /**
     * contextWrite 写入 + deferContextual 读取：订阅级隐式传参的最小闭环
     */
    @Test
    void test01() {
        String result = Mono.just("业务处理")
                .flatMap(v -> Mono.deferContextual(ctx ->
                        Mono.just(v + "（traceId=" + ctx.get("traceId") + "）")))
                .contextWrite(ctx -> ctx.put("traceId", "t-1001"))   // 写入 Context
                .block();
        System.out.println(result);
    }

    /**
     * 【反直觉实验 20】位置敏感：contextWrite 只对"上游"可见——写在订阅端紧邻处读得到，挪到读点之后就读不到
     * 看点：数据沿链下行，Context 沿订阅上行——方向相反
     */
    @Test
    void test02() {
        // 位置 A：contextWrite 在读取点之后（更靠订阅端）→ 上游的读取点读得到
        String ok = Mono.just("业务")
                .flatMap(v -> Mono.deferContextual(ctx ->
                        Mono.just(v + " 读到 traceId=" + ctx.getOrDefault("traceId", "没有"))))
                .contextWrite(ctx -> ctx.put("traceId", "t-OK"))
                .block();
        System.out.println("写在读取点之后（上游）→ " + ok);

        // 位置 B：contextWrite 在读取点之前（更靠源头）→ 下游的读取点读不到（Context 只向上游流）
        String miss = Mono.just("业务")
                .contextWrite(ctx -> ctx.put("traceId", "t-MISS"))   // 写在读取点的下游
                .flatMap(v -> Mono.deferContextual(ctx ->
                        Mono.just(v + " 读到 traceId=" + ctx.getOrDefault("traceId", "没有"))))
                .block();
        System.out.println("写在读取点之前（源头侧）→ " + miss);
    }

    /**
     * 多层写入：上游读到的永远是"离它最近的下游写入"——内层覆盖外层
     */
    @Test
    void test03() {
        String result = Mono.just("核心")
                .flatMap(v -> Mono.deferContextual(ctx ->
                        Mono.just("读取点看到的 key = " + ctx.getOrDefault("who", "没有"))))
                .contextWrite(ctx -> ctx.put("who", "外层写入"))      // 先放（更靠订阅端）
                .contextWrite(ctx -> ctx.put("who", "内层写入"))      // 再放（更靠近读取点）
                .block();
        System.out.println(result + "（离读取点更近的下游写入胜出）");
    }

    /**
     * ThreadLocal 对照：线程切换后 ThreadLocal 丢失，Context 沿订阅完整传递
     * 看点：TL 值在 boundedElastic 上读不到；Context 值完好——这正是 WebFlux 禁 ThreadLocal 的原因
     */
    @Test
    void test04() {
        ThreadLocal<String> tl = new ThreadLocal<>();
        tl.set("主线程的 TL 值");

        // 注意 fromCallable 的坑：TL.get() 返回 null → 变空 Mono → flatMap 全被跳过（03 篇实验九同款）！
        // String.valueOf 把 null 变 "null" 字符串，保住链继续走
        String result = Mono.fromCallable(() -> String.valueOf(tl.get()))   // 在 boundedElastic 线程上读 ThreadLocal
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(tlValue -> Mono.deferContextual(ctx ->
                        Mono.just("boundedElastic 上：TL=" + tlValue + "，Context.traceId=" + ctx.get("traceId"))))
                .contextWrite(ctx -> ctx.put("traceId", "t-cross"))
                .block();
        System.out.println(result);
        System.out.println("(TL=null：线程换了它就跟丢了；Context 完好：它跟着订阅走)");
    }

    /**
     * 多订阅者的 Context 隔离：同一根链，不同订阅各自带自己的 Context
     * 看点：deferContextual 在订阅时才读取——每个订阅者看到自己的 Context
     */
    @Test
    void test05() {
        Mono<String> template = Mono.deferContextual(ctx ->
                Mono.just("以 " + ctx.get("user") + " 的身份执行"));

        String asAdmin = template.contextWrite(ctx -> ctx.put("user", "admin")).block();
        String asGuest = template.contextWrite(ctx -> ctx.put("user", "guest")).block();

        System.out.println("订阅1 → " + asAdmin);
        System.out.println("订阅2 → " + asGuest + "（同一根链，各自的订阅各带各的 Context）");
    }
}
```

## 3. 实验二十：位置敏感——写入只对上游可见（test01 / test02 / test03）

**✅ 立即验证**：跑 `test01`、`test02`、`test03`。预期控制台输出（逐字）：

```
业务处理（traceId=t-1001）
写在读取点之后（上游）→ 业务 读到 traceId=t-OK
写在读取点之前（源头侧）→ 业务 读到 traceId=没有
读取点看到的 key = 外层写入（离读取点更近的下游写入胜出）
```

失败排查：位置 B 也读到了 → 你的 `contextWrite` 实际写在了读取点之后（对照两条链的操作符顺序）；`ctx.get` 抛 `NoSuchElementException` → key 不存在时 `get` 直接炸，防御性读取用 `getOrDefault`/`getOrEmpty`；多层写入读到"内层写入"以外 → 检查两个 contextWrite 的先后（**链上更靠订阅端的写入离读取点更近**……不对，更靠订阅端的写入是"外层"？记忆口诀见下）。

方向感记忆口诀：把链想成一条河，**数据顺流而下（源→订阅），Context 逆流而上（订阅→源）**。读取点像河边的取水口，只能接到**从下游方向（订阅端）流上来**的水——所以 contextWrite 写在读取点的"更靠订阅端一侧"才有效。多层写入时，"离读取点更近"（更靠下游）的写入最后到达读取点，把先来的覆盖——test03 里"内层写入"胜出（它写在更靠读取点的位置）。

先看位置 A——contextWrite 写在读取点的订阅端一侧，读得到：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph OK["✓ 位置 A：写在订阅端一侧——读得到"]
        direction LR
        OK1["源头"] --> OK2["读取点"] --> OK3["contextWrite"] --> OK4["订阅端"]
        OK3 -.->|"Context 逆流上行，途经读取点"| OK2
    end
```

再看位置 B——contextWrite 写在读取点的源头一侧，白写：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph MISS["✗ 位置 B：写在源头一侧——白写"]
        direction LR
        M1["源头"] --> M2["contextWrite"] --> M3["读取点"] --> M4["订阅端"]
        M2 -.->|"Context 继续向源头流，越过了读取点"| M1
    end
```

读图引导：两张图回答"contextWrite 该放在读取点的哪一侧"——数据向右流、Context 向左流，两个方向相反；位置 A 的虚线恰好途经读取点（读得到），位置 B 的虚线越过读取点继续向源头走（白写）。

## 4. ThreadLocal 对照：跨线程的生死局（test04）

**✅ 立即验证**：跑 `test04`。预期控制台输出（逐字）：

```
boundedElastic 上：TL=null，Context.traceId=t-cross
(TL=null：线程换了它就跟丢了；Context 完好：它跟着订阅走)
```

失败排查：TL 读到了值 → `subscribeOn` 没生效（阻塞体还在 main 上跑，那当然读得到）——检查 `subscribeOn` 是否挂在 `fromCallable` 之后；整条链返回 null → `fromCallable` 的返回值是 null 变空 Mono、flatMap 全被跳过（03 篇实验九同款短路！代码里 `String.valueOf` 就是防它）。

这一对照就是 CLAUDE.md「WebFlux 铁律：禁止 ThreadLocal 传递请求上下文」的实验证明。**Context 跟着订阅走**：哪怕链跨了线程（main → boundedElastic），写入的 traceId 原样出现在 boundedElastic 的读取点——因为 Context 是订阅对象的一部分，不是线程的附属品。

顺带一个本实验撞出来的实战坑：`fromCallable` 里返回 null = 空 Mono = 后续 flatMap 全静默跳过。TL 读不到值返回 null 是常态，包一层 `String.valueOf`/`Optional` 是标准防御。

## 5. 多订阅者的 Context 隔离（test05）

**✅ 立即验证**：跑 `test05`。预期控制台输出（逐字）：

```
订阅1 → 以 admin 的身份执行
订阅2 → 以 guest 的身份执行（同一根链，各自的订阅各带各的 Context）
```

失败排查：两次订阅结果相同 → `template` 在两次订阅之间被 `cache()` 了（09 篇：cache 连结果带 Context 一起冻住）；`ctx.get("user")` 抛异常 → 没写就读（template 裸订阅时无 user key，生产模板要 `getOrDefault` 防御）。

Context 的隔离粒度是**订阅**：同一根链组装一次，每个订阅者带着自己的 Context 走自己的执行。这与 09 篇的冷流多订阅、01 篇的"订阅时才执行"拼成完整图景——**响应式的一切执行时状态都跟着订阅走**（数据、上下文、副作用），组装只是图纸。

## 6. 在 Spring AI Agent 系统里的落点

| 机制 | Agent 链上的岗位 |
|------|-----------------|
| `contextWrite(traceId)` + `deferContextual` | 全链路 traceId 传导：从 controller 写入，Advisor/工具/检索各环节读取打日志 |
| Context + `ToolCallingManager` 装饰器 | 工具执行层拿到调用方身份做权限校验（ThreadLocal 做不到——工具跑在别的线程池） |
| 多租户 key 隔离 | 租户 ID 写进 Context，检索/记忆环节读取做数据隔离 |
| 订阅级隔离 | 同一 Prompt 模板链，不同用户订阅带各自的会话上下文 |
| 与 Micrometer/OTel 的关系 | 框架层的 trace 传播走同类机制（Reactor Context + micrometer-context-propagation） |

## 7. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | Context 的方向感 | 数据下行、Context 上行；写在读取点的订阅端一侧才有效（§3） |
| 2 | 多层写入谁胜出 | 离读取点更近（更靠下游）的写入覆盖先来的（§3） |
| 3 | Context 与 ThreadLocal 的本质差异 | 跟订阅 vs 跟线程；跨线程时只有 Context 幸存（§4） |
| 4 | `fromCallable` 返回 null 的后果 | 空 Mono → 下游全静默跳过；用 `String.valueOf` 防御（§4） |
| 5 | Context 的隔离粒度 | 订阅——同一根链每个订阅各带各的（§5） |
| 6 | key 不存在的防御读取 | `getOrDefault`/`getOrEmpty`，裸 `get` 抛 NoSuchElementException（§3 排查） |

**生产态提示**：Context 的 key 用专用常量类收口（散落的字符串 key 是拼写事故温床）；value 放不可变小对象（Context 每层写入都是复制，放大对象有开销）；Spring 的 `micrometer-context-propagation` 能把 Context 桥接到线程池场景——自研链先用纯 Reactor Context 建立心智，再上桥接。

## 8. 增补：新手坑三连（test06 - test08，/tmp 实跑取证）

> **读法导览**：§3-§5 讲"方向感与隔离"，本节讲"方向感对了还摔的三跤"——每坑一个 `@Test` 方法（接续编号 test06-test08），每条结论先在 /tmp 单文件小程序（reactor-core 3.8.6）上实跑取证再落文档。本节方法接在 §2 的 `Test10` 类里，需补三条 import：`reactor.core.publisher.Flux`、`reactor.util.context.Context`、`java.util.concurrent.atomic.AtomicInteger`（其余类型 §2 已有）。

### 8.1 坑① 写进了兄弟内链——外层读不到：写只覆盖"自己那条链的上游"

§3 的位置实验已经立了规则：写在读取点的**订阅端一侧**才有效。这里补它的最高发变体（08 夹 06 篇把这类通称"写读取点上游白写"，见 §8.4 互锚）：**写进了某个 `flatMap` 的内链**。河边倒墨水的比喻接着用：你往**支流**里倒墨水，只有那条支流的上游被染了色——**干流（外层公共链）和兄弟支流闻都闻不到**。

test06 两形状对照（/tmp 实测）：

```java
    /**
     * 【增补坑①】contextWrite 写进第一个 flatMap 的内链——兄弟链（第二个 flatMap）读不到；
     *             正解 = 写在两个读点的订阅端一侧（外层公共链上），兄弟内链才都读得到
     */
    @Test
    void test06() {
        // 形状一：写进第一步的内链——只覆盖自己内链的上游，兄弟链是另一条订阅
        String r1 = Mono.just("step")
            .flatMap(v1 -> Mono.deferContextual(ctx1 -> {
                    System.out.println("第一步内链读到 k = " + ctx1.getOrDefault("k", "无"));
                    return Mono.just(v1);
                })
                .contextWrite(c -> c.put("k", "第一步内链写入")))       // 写：只染这条支流
            .flatMap(v2 -> Mono.deferContextual(ctx2 ->
                Mono.just("第二步读到 k = " + ctx2.getOrDefault("k", "无"))))
            .block();
        System.out.println("兄弟链结果 = " + r1);

        // 形状二：写在两个读点的订阅端一侧（外层公共链）——兄弟内链都读得到
        String r2 = Mono.just("step")
            .flatMap(v1 -> Mono.deferContextual(ctx1 ->
                Mono.just("内链①读到 " + ctx1.getOrDefault("k", "无"))))
            .flatMap(v2 -> Mono.deferContextual(ctx2 ->
                Mono.just(v2 + "；内链②读到 " + ctx2.getOrDefault("k", "无"))))
            .contextWrite(c -> c.put("k", "外层公共链写入"))
            .block();
        System.out.println("外层公共链 = " + r2);
    }
```

**✅ 立即验证**：跑 `test06`。预期控制台输出（逐字）：

```
第一步内链读到 k = 第一步内链写入
兄弟链结果 = 第二步读到 k = 无
外层公共链 = 内链①读到 外层公共链写入；内链②读到 外层公共链写入
```

失败排查：形状一的第二步也读到了 → 你的 `contextWrite` 实际挂在了两个 flatMap **之后**（对照操作符顺序——挂在链尾，两个读点都在它的上游）；形状二的兄弟内链也读不到 → `contextWrite` 挪到了 `flatMap` **之前**（那写在了读点的源头侧——§3 位置 B 同款白写，本节实验第一版就栽在这）。

覆盖范围一图收口：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    W["contextWrite 的写入"] --> UP["只向上游覆盖：写入点到读取点之间的那一段"]
    UP --> R1["同链读点（在写入点上游）→ 读得到"]
    UP --> R2["兄弟内链（另一条订阅）→ 读不到"]
    UP --> R3["写在读点的源头侧 → 白写"]
    W --> SAME["大前提：写和读必须在同一条订阅链上"]
    style R1 fill:#c8e6c9
    style R2 fill:#ffcdd2
    style R3 fill:#ffcdd2
```

### 8.2 坑② deferContextual 只包住自己那一段——出了 defer 就没了

新手心智模型：`deferContextual` 一包，整条链就"有 Context"了。**实测真相**：它只把 `ContextView` 作为参数交给**自己 lambda 的返回流**——同链后面的算子（`doOnNext`/`map`）**没有 ctx 参数可读**。值可以把 Context 的信息**带出去**（在 defer 里拼进值），Context 本身带不出去。VIP 通道比喻：deferContextual 是一段临时铺的通道，只通到你返回的那条流为止；想让整段上游都站在通道里，用 `transformDeferredContextual`——它在**订阅期**把整段上游整体包起来。

test07 两件事一起验（包裹范围 + 订阅期执行次数）：

```java
    /**
     * 【增补坑②】deferContextual 只包住自己返回的那段——出了 defer 就没有 ctx 参数；
     *             整段包裹用 transformDeferredContextual：订阅期每订阅跑一次，不是每元素一次
     */
    @Test
    void test07() {
        // ① defer 内读得到；同链后面的 doOnNext 只有值、没有 ctx 参数
        Mono.just("数据")
            .flatMap(v -> Mono.deferContextual(ctx -> Mono.just(v + "（读点=" + ctx.getOrDefault("k", "无") + "）")))
            .doOnNext(v -> System.out.println("defer 外的 doOnNext 只有值 = " + v))
            .contextWrite(c -> c.put("k", "t-1"))
            .block();

        // ② 整段包裹：transformDeferredContextual——订阅期执行、每订阅一次、覆盖整段上游
        AtomicInteger builds = new AtomicInteger();
        Flux<Integer> f = Flux.just(1, 2, 3)
            .transformDeferredContextual((flux, ctx) -> {
                System.out.println("订阅期包装函数执行，读到 k = " + ctx.getOrDefault("k", "无")
                    + "（第 " + builds.incrementAndGet() + " 次订阅）");
                return flux;
            })
            .contextWrite(c -> c.put("k", "t-1"));
        System.out.println("组装完毕，尚未订阅：上面一行都没打印");
        f.subscribe(v -> { });
        f.subscribe(v -> { });
        System.out.println("两次订阅跑 2 次；3 个元素流过时它一次都没再跑");
    }
```

**✅ 立即验证**：跑 `test07`。预期控制台输出（逐字）：

```
defer 外的 doOnNext 只有值 = 数据（读点=t-1）
组装完毕，尚未订阅：上面一行都没打印
订阅期包装函数执行，读到 k = t-1（第 1 次订阅）
订阅期包装函数执行，读到 k = t-1（第 2 次订阅）
两次订阅跑 2 次；3 个元素流过时它一次都没再跑
```

失败排查：包装函数在**每个元素**流过时都打印 → 你把它和 `map`/`doOnNext` 记混了——它是**订阅期**（订阅那一刻）的包装，不是数据期（元素流过）的回调；读点打印了 `k = 无` → 整段包裹里读不到 → `contextWrite` 挂在了包裹**上游**（写入也要在读取点的订阅端一侧——坑① 与 §3 的规则对整段包裹同样成立）。

整段包裹两兄弟的规格（javap 实证自 3.8.6，Mono/Flux 各有一份）：

| 方法 | 完整签名 | 差异 |
|------|---------|------|
| `transformDeferred` | `transformDeferred(Function<Mono/Flux<T>, Publisher<V>>)` | 订阅期对整段上游做变换，**无** Context |
| `transformDeferredContextual` | `transformDeferredContextual(BiFunction<Mono/Flux<T>, ContextView, Publisher<V>>)` | 同上，函数**多拿一个 ContextView**——§3 的 deferContextual 是"单点读"，这个是"整段读" |

### 8.3 坑③ Context 不可变——丢弃 put 的返回值 = 写静默无效

§1 的规格表写过"`Context` 是不可变容器（写=生成新 Context）"，坑在这里的具体形状：**`put`/`delete` 都返回新 Context，返回值被丢弃，写入就无声无息地没了——连异常都不给**。复印件比喻：`ctx.put(...)` 是"复印一份、在复印件上改"；你改完随手把复印件扔了、把原件递出去（`return ctx`），所有人看到的还是旧件。

test08 裸容器与链上各验一遍：

```java
    /**
     * 【增补坑③】Context 不可变：put 返回新对象；lambda 里 put 但 return 旧 ctx = 写静默丢失
     */
    @Test
    void test08() {
        // ① 裸容器：put 造新对象，原对象纹丝不动
        Context c = Context.empty();
        Context returned = c.put("k", "v");
        System.out.println("原 c.hasKey(k) = " + c.hasKey("k")
            + "；接住返回值的新 Context.hasKey(k) = " + returned.hasKey("k")
            + "；同一对象吗 = " + (c == returned));

        // ② 链上同款事故：lambda 里 put 了，但 return 的是旧 ctx——静默无效
        String r1 = Mono.just("x")
            .flatMap(v -> Mono.deferContextual(ctx -> Mono.just("读到 k = " + ctx.getOrDefault("k", "无"))))
            .contextWrite(ctx -> {
                ctx.put("k", "被丢弃的写入");           // ★ 写在新 Context 上，但没人接
                return ctx;                              // 返回旧 ctx——写入静默丢失
            })
            .block();
        System.out.println("丢弃返回值形态 = " + r1);

        // ③ 正确形态：return ctx.put(...)——或用 lambda 体时接住返回值再 return
        String r2 = Mono.just("x")
            .flatMap(v -> Mono.deferContextual(ctx -> Mono.just("读到 k = " + ctx.getOrDefault("k", "无"))))
            .contextWrite(ctx -> ctx.put("k", "链上写入"))
            .block();
        System.out.println("正确形态 = " + r2);
    }
```

**✅ 立即验证**：跑 `test08`。预期控制台输出（逐字）：

```
原 c.hasKey(k) = false；接住返回值的新 Context.hasKey(k) = true；同一对象吗 = false
丢弃返回值形态 = 读到 k = 无
正确形态 = 读到 k = 链上写入
```

失败排查：`hasKey(k)` 两个都是 true → 你实验用的是 `put` 的**返回值**而不是原对象（对照 `c == returned` 那行：两个不同对象）；链上读到"链上写入"而不是"无" → 你的多行 lambda 实际 return 了 put 的结果（多语句 lambda 里**最后一行必须是 return 新 Context**，逐行核对）。多键写入的标准形态：`ctx.put(k1, v1).put(k2, v2)`（链式，每环都是新对象，最后一环作为返回值交出去）。

### 8.4 深水：两大框架怎么用 Context（互锚，不重讲）

本篇的读写规则不是教学玩具——Spring Security 与 Observation 两大框架的上下文传递就压在这套机制上（各看一眼官方用法，细节回锚点读）：

| 框架 | 官方用法一句话 | 锚点 |
|------|---------------|------|
| Spring Security Reactive | 官方入口 `ReactiveSecurityContextHolder.withAuthentication(auth)` **返回的就是 Context**——链末 `.contextWrite(...)` 注入、下游 `getContext()` 读出；写错链（认证链 ≠ 业务链）的四形态实跑对照 | [教程 08-SpringSecurity工程/08-安全上下文与自定义认证 §5.2 与「坑①」] |
| Observation / Micrometer | 父子 span 跨线程"认亲"靠 Reactor Context；Boot 4.1 已自动给 Reactor Schedulers 挂上下文恢复钩子，**自建线程池不在保护网内**（过渡：`parentObservation(...)` 显式认父 / `ContextSnapshot` 带上下文过河） | [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]（scope 行 + 实测三连）、[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志] |
| 多租户（业务自制） | 租户 ID 写 Context、读取点 fail-closed；三个丢失点全景（写在读点上游 / cache 焊死第一个订阅者的 Context / 自起新链无可继承） | [教程 08-SpringSecurity工程/06-多租户隔离：tenantId与fail-closed §3.5] |

### 8.5 本节小结与自查

三坑一句话：**写只染自己那条链的上游**（兄弟内链是另一条订阅，外层公共链才是正解）；**deferContextual 只包自己返回的那段**（整段包裹用 transformDeferredContextual，订阅期每订阅一次）；**不可变容器的写靠返回值交接**（丢弃 put 的返回值 = 静默无效）。

**一问自查**：`flatMap` 内链里的 `contextWrite`、挂在链尾的 `contextWrite`、挂在链首（读点上游）的 `contextWrite`——三者各自能被谁读到？用"支流倒墨水"各复述一遍。（答不上 → 回看 §8.1 的覆盖范围图与 §3 位置实验。）

## 9. 企业级应用场景（test09 - test11 增补）

> **读法导览**：Context 在企业里的三大岗位——**审计行的多键身份包**（入口一次写 {traceId/租户/审批人}，链深处一次读齐拼行，方法签名零污染）、**特性开关的双读点贯穿**（同一订阅里相隔再远的读点值一致；订阅级隔离 = 租户各订各的开关值）、**韧性链上的身份不丢**（retryWhen 重订阅后 Context 完好——它是订阅的一部分）。三个场景 demo 追加在 §2 的 `Test10` 类里（`test09`/`test10` 无需新增 import；`test11` 需补两条：`reactor.util.retry.Retry`、`java.time.Duration`），IDE 绿三角或 `mvn test -Dtest=Test10` 跑，控制台对预期输出。

### 9.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 审计合规 | 审计行要带 traceId/租户/审批人三键 | 逐层传参污染每个方法签名 | 多键 `contextWrite` + `deferContextual`（本节 test09） |
| AI 平台 | 特性开关贯穿生成链的多个环节 | 开关值在链深处拿不到 | 双读点一致（本节 test10） |
| SaaS 多租户 | 同一条链不同租户开关值不同 | 链复用后上下文串租户 | 订阅级隔离（test05/本节 test10） |
| 韧性链 | 重试后身份/traceId 丢失 | 重订阅是否带着 Context | retry 后 Context 完好（本节 test11） |
| 网关 | traceId 全链路传导 | ThreadLocal 跨线程即丢 | Context 跟订阅走（§4） |
| 检索 | 链深处要读租户做数据隔离 | 读取点的方向感 | 写在读取点订阅端一侧（§3） |
| 工具层 | 工具执行要拿调用方身份做校验 | 工具跑在别的线程池 | Context 跨线程（§4） |
| 框架集成 | Security/Observation 的上下文桥 | 自研链先建心智再上桥接 | §8.4 两大框架用法（互锚） |
| 排障 | 兄弟内链读不到写入 | 写只覆盖自己那条链的上游 | 坑①（外层公共链） |
| 整段埋点 | 每订阅一次的整段包装 | defer 只包自己那段 | `transformDeferredContextual`（坑②） |
| 写入丢失 | put 了但没生效 | 不可变容器靠返回值交接 | 坑③（return ctx.put） |
| 防御读取 | key 不存在直接炸 | 裸 get 抛 NoSuchElementException | `getOrDefault`/`getOrEmpty`（§1 表） |

### 9.2 场景一：审计行的多键身份包——入口写一次，深处读齐

**业务现场**：合规要求每条工具执行审计行带三键：`traceId`（排障）、`tenantId`（租户归属）、`approver`（审批人——HITL 放行人）。三键在入口已知，审计行在链深处的工具环节拼。

**痛点**：逐层传参——三键要穿过每一层方法签名，签名全被污染；ThreadLocal——链跨线程（工具跑在 boundedElastic）就丢。

**落点**：入口一次 `contextWrite` 写三键（链式 `put`：每环新 Context，最后一环交出去——坑③的正确形态），链深处 `deferContextual` 一次读齐。

```java
// src/test/java/test/test25/test/Test10.java —— 追加方法（接在 test08 之后）
/**
 * 多键身份包：入口一次写三键，链深处一次读齐拼审计行——方法签名零污染
 * 看点：三个键一次写入、深处读齐——每个键都隔着跨线程环节依然完好
 */
@Test
void test09() {
    String auditLine = Mono.just("退款工具执行")
            .flatMap(op -> Mono.deferContextual(ctx -> Mono.just(
                    "[" + ctx.get("traceId") + "][" + ctx.get("tenantId") + "][审批人=" + ctx.get("approver") + "] "
                            + op + " 已放行")))
            .contextWrite(ctx -> ctx.put("traceId", "t-9001")     // 链式 put：每环新 Context
                    .put("tenantId", "tp-7")
                    .put("approver", "王工"))                      // 最后一环交出去——坑③的正解形态
            .block();
    System.out.println(auditLine);
    System.out.println("（三个键一次写入、深处读齐——方法签名全程没有多传一个参数）");
}
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（逐字）：

```
[t-9001][tp-7][审批人=王工] 退款工具执行 已放行
（三个键一次写入、深处读齐——方法签名全程没有多传一个参数）
```

失败排查：某键读到抛 `NoSuchElementException` → 链式 put 断了某一环（`ctx.put(a, x);` 忘了 `.put(b, y)` 接住返回值——坑③的静默丢失形态）；审计行 `[null]` → 读取点写在了写入点的源头侧（§3 位置 B——白写）。

### 9.3 场景二：特性开关双读点贯穿 + 订阅级隔离

**业务现场**：生成流水线两个环节都要读同一个特性开关 `smartEdit`：智能润色环节（开了才润色）与敏感词扫描环节（开了走增强模式）。两环节相隔一段链，但**同一订阅里读到的值必须一致**；不同租户订阅同一条流水线，各带各的开关值。

**痛点**：把开关值当参数传——又是签名污染；把开关值存成员变量——多租户串值（§5 订阅级隔离存在的理由）。

**落点**：开关写入订阅端（每订阅各写各的），两个读点都 `deferContextual` 读——订阅级隔离让"同链不同值"成立。

```java
// src/test/java/test/test25/test/Test10.java —— 追加方法
/**
 * 特性开关：入口写一次，链上两个读点一致；不同订阅各带各的开关值（订阅级隔离）
 * 看点：租户A 开=两个环节都增强；租户B 关=两个环节都基础——同一条链两种行为
 */
@Test
void test10() {
    Mono<String> pipeline = Mono.just("起草")
            .flatMap(v -> Mono.deferContextual(ctx -> Mono.just(
                    v + " → 智能润色" + (ctx.getOrDefault("smartEdit", "off").equals("on") ? "（已开启）" : "（跳过）"))))
            .flatMap(v -> Mono.deferContextual(ctx -> Mono.just(
                    v + " → 敏感词扫描" + (ctx.getOrDefault("smartEdit", "off").equals("on") ? "（增强模式）" : "（基础模式）"))));

    System.out.println("租户A 开关开 → " + pipeline.contextWrite(ctx -> ctx.put("smartEdit", "on")).block());
    System.out.println("租户B 开关关 → " + pipeline.contextWrite(ctx -> ctx.put("smartEdit", "off")).block());
}
```

**✅ 立即验证**：跑 `test10`。预期控制台输出（逐字）：

```
租户A 开关开 → 起草 → 智能润色（已开启） → 敏感词扫描（增强模式）
租户B 开关关 → 起草 → 智能润色（跳过） → 敏感词扫描（基础模式）
```

失败排查：租户B 也显示"已开启" → B 的 `contextWrite` 写在了 A 的**上游**（离读取点更近的写入胜出——§3 test03 的覆盖规则；两次订阅各挂在链尾，各管各的订阅）；租户A 某一环节显示"跳过" → 该环节的 `deferContextual` 写进了某个兄弟内链（坑①——写要在两个读点共同的订阅端一侧）。

### 9.4 场景三：韧性链上身份不丢——重试后 Context 完好

**业务现场**：生成链带重试（`retryWhen`）：源第一次调用抖动失败，重试成功。排障要求：**重试后的成功响应依然能读到入口写入的 traceId**——否则重试链路的日志全成"无名尸"。

**痛点**：直觉担心"重订阅 = 全新执行，Context 会不会丢？"——Context 是**订阅的一部分**（绑在订阅上不是绑在执行轮次上），重订阅发生在同一订阅链内部，Context 原样随行。

**落点**：`deferContextual` 读点 + `retryWhen`（需补 import `Retry`/`Duration`）+ 链尾 `contextWrite`——重试后再读，值还在。

```java
// src/test/java/test/test25/test/Test10.java —— 追加方法
// 需补两条 import：reactor.util.retry.Retry、java.time.Duration
/**
 * 重试不丢身份：源第一次失败 → retryWhen 重订阅 → 读取点照样读到同一个 traceId
 * 看点：源执行 2 次但两次都带着同一个 Context——Context 绑在订阅上，不绑在执行轮次上
 */
@Test
void test11() {
    AtomicInteger attempts = new AtomicInteger();
    String out = Mono.<String>deferContextual(ctx -> {
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    return Mono.error(new IllegalStateException("首次调用抖动"));   // 第一次必失败
                }
                return Mono.just("第 " + n + " 次成功，traceId=" + ctx.getOrDefault("traceId", "无"));
            })
            .retryWhen(Retry.backoff(1, Duration.ofMillis(10)))     // 给一次重试机会
            .contextWrite(ctx -> ctx.put("traceId", "t-retry-77"))  // 入口写（订阅端一侧）
            .block();
    System.out.println(out + "，源执行 " + attempts.get() + " 次（重订阅带着同一个 Context）");
}
```

**✅ 立即验证**：跑 `test11`。预期控制台输出（逐字）：

```
第 2 次成功，traceId=t-retry-77，源执行 2 次（重订阅带着同一个 Context）
```

失败排查：traceId=无 → `contextWrite` 写在了读取点的源头侧（§3 位置 B——retry 也救不了写错位置）；源只执行 1 次 → `retryWhen` 没生效（import 缺失编译不过，或 filter 把错误滤掉了）；重试打印了两条成功 → 失败条件没写对（判据：第一次必炸、第二次成功，attempts=2）。

**一问自查**：审计三键、特性开关、重试身份——三个场景分别依赖 Context 的哪条本源性质？（判据：三键 = 一次写多处读（写入只染自己链的上游）；开关 = 订阅级隔离（同链各订各带各值）；重试身份 = Context 绑在订阅上不绑在执行轮次上——三条性质合起来就是"一切执行时状态跟着订阅走"。）

### 合上书自测

1. 数据沿链下行、Context 沿订阅上行——`contextWrite` 要写在读取点的哪一侧（更靠源头还是更靠订阅端），上游的读取点才读得到？
2. 多层 `contextWrite` 写同一个 key，读取点最终看到谁？用 test03 的"内层/外层"复述覆盖规则。
3. ThreadLocal 与 Context 的本质差异是什么（跟什么走）？链跨线程后两者的命运分别如何？
4. `ctx.get("key")` 在 key 不存在时会发生什么？两种防御性读法（默认值版 / Optional 版）的完整签名是？
5. 同一根链两次订阅带出 admin/guest 两种身份——这说明 Context 的隔离粒度是什么？它与 09 篇 `cache()` 叠加时会发生什么？

**延伸阅读（可选，非前置）**：Context 概念篇 → [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战]；Advisor 链上的 Context 实战 → [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]；traceId 全链路传导 → [教程 14-TraceId全链路追踪]系列。
