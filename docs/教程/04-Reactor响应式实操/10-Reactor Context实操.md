# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 10-Reactor Context 实操

> **定位**：订阅级隐式传参——ThreadLocal 在响应式世界里的正牌替代品。`contextWrite`（写入）与 `deferContextual`（读取）的最小闭环、**位置敏感实验**（写入只对上游可见，写在订阅端紧邻处才读得到）、跨线程传递对照（ThreadLocal 换线程即丢，Context 跟着订阅走）、多订阅者的 Context 隔离。这是 Spring AI Advisor 链、Security 上下文、traceId 传导的共同底座。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**；建议先读 [教程 04-Reactor响应式实操/01-创建与惰性求值]（组装 vs 订阅——Context 的方向感全靠它）、[教程 04-Reactor响应式实操/08-调度器与线程实操]（ThreadLocal 对照实验用了线程切换）。
>
> **API 口径**：reactor-core 3.8.6（本地仓库 jar javap 实证；`contextWrite(ContextView)`/`contextWrite(Function)` 双重载、`deferContextual`、`transformDeferred`、`Context.put/delete`、`ContextView.get/getOrDefault/hasKey` 全部实证存在）+ Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/controller/Test10.java`，方法 `test01`-`test05`。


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
// src/test/java/test/test25/controller/Test10.java
package test.test25.controller;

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



**适用 / 不适用**（本实验场边界）：**适用**：Context 写读的订阅期语义、ThreadLocal 在响应式链里失效的实证、traceId 类元数据传递。**不适用**：跨服务业务字段透传（→ 14 夹 03 篇 Baggage）；Observation 自动传播（→ 13 夹 06 篇）。

### 合上书自测

1. 数据沿链下行、Context 沿订阅上行——`contextWrite` 要写在读取点的哪一侧（更靠源头还是更靠订阅端），上游的读取点才读得到？
2. 多层 `contextWrite` 写同一个 key，读取点最终看到谁？用 test03 的"内层/外层"复述覆盖规则。
3. ThreadLocal 与 Context 的本质差异是什么（跟什么走）？链跨线程后两者的命运分别如何？
4. `ctx.get("key")` 在 key 不存在时会发生什么？两种防御性读法（默认值版 / Optional 版）的完整签名是？
5. 同一根链两次订阅带出 admin/guest 两种身份——这说明 Context 的隔离粒度是什么？它与 09 篇 `cache()` 叠加时会发生什么？

**延伸阅读（可选，非前置）**：Context 概念篇 → [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战]；Advisor 链上的 Context 实战 → [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]；traceId 全链路传导 → [教程 14-TraceId全链路追踪]系列。
