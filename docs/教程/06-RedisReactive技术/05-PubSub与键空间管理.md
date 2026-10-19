# 教程 06-RedisReactive技术：Redis Reactive 技术 — 05-PubSub与键空间管理

> **定位**：四件事——Pub/Sub 广播（`listenToChannel` 常驻订阅 / `convertAndSend` 发布）、TTL 三条纪律与"永生 key"自检、SCAN 渐进扫键（替代 `KEYS` 的正确姿势）、Lua 脚本把"判+加"两步合成原子（02 篇去重竞态的终点方案）。 **前置**：[00-总览与环境搭建]、[02-五种数据类型操作]（Set 去重的竞态现场）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注。
> **demo**：新建 `test`（test01-test03）。


## 1. 从零说起：Pub/Sub 是"广播电台"，不是"队列"

**场景**：应用部署 3 个实例，你改了一个配置（比如"工具调用超时 30s → 60s"）——怎么让**三个实例同时知道**？每个实例自己轮询？慢且浪费。Pub/Sub 是教科书答案：实例各自**订阅**一个频道，改配置的一方向频道**发布**，所有订阅者瞬间收到。

**Pub/Sub 的本性（一句话）**：即发即失的广播——消息不落地、不排队，**订阅端不在线就永远收不到**；发出去之后 Redis 不留任何痕迹。

| 特性 | Pub/Sub | Stream（04 篇） | 你的判断依据 |
|------|---------|---------|-------------|
| 消息落地 | ❌ 不落地 | ✓ 落地可重放 | 断线期间的消息要不要补？要 → Stream |
| 投递模型 | 广播（每个订阅者都收到） | 组间广播/组内分摊 | 所有实例都要感知 → Pub/Sub |
| 失败重投 | 无 | 消费者组 pending | 任务不能丢 → Stream |
| 典型场景 | 配置刷新、缓存失效通知 | 事件留底、任务分发 | —— |

**配置广播恰好是 Pub/Sub 的甜区**：新配置丢了没关系（实例还有旧配置在跑），且每个实例都要收到（广播语义）。

## 2. 订阅端：`listenToChannel` 常驻订阅（三个坑先亮出来）

javap 实证签名（`ReactiveRedisOperations`，4.1.0）：

```java
// Flux<? extends ReactiveSubscription.Message<String,V>> listenToChannel(String... channels)
//     // default 方法：订阅一个或多个频道，返回持续不断的消息流
// Mono<Flux<...>> listenToChannelLater(String...)   // 订阅确认完成后再拿到消息流（要"确认已订阅"语义时用）
// Message<String,V> 实证：getChannel() 频道名、getMessage() 载荷（String 模板下载荷就是字符串原文）
```

**坑 1——订阅流是"热流"**：返回的 Flux 与普通冷流不同——订阅连接是**活的资源**，`.subscribe()` 后常驻监听，不会"消费完就结束"。不要对它做重订阅类操作（重试/重复订阅会叠出多条订阅）。

**坑 2——专用连接**：订阅独占一条 Redis 连接（订阅模式下连接不能跑普通命令）。Lettuce 自动分配专用连接，但你**别在订阅回调里再发起大量 Redis 命令**阻塞这条连接的调度。

**坑 3——必须带 `doOnError`**：常驻流一旦出错（网络抖动断连）会**静默死掉**——广播从此收不到，没有任何报错。至少 `doOnError` 记日志让故障可见；生产态接重连策略。

## 3. 动手：订阅 + 发布闭环

发布端签名（`ReactiveRedisTemplate` 上直接有）：`Mono<Long> convertAndSend(String destination, V message)`——**返回的 Long 是本条消息送达的订阅者个数**，它是"广播真的发出去了"的现成观测出口（3 实例在线回 3；回 0 = 没人订阅）。

```java
// src/test/java/test/test20/controller/Test05.java
package test.test20.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.Disposable;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test05 {
    private final ReactiveStringRedisTemplate redis;

    public Test05(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    // 频道名收口在常量：发布端引用同一个常量——写错一个字符 = 广播静默失效，编译期查不出来
    private static final String CHANNEL = "test20:chan:config";

    // ★ 订阅 + 发布闭环：本进程自听自说；真多实例时各进程各订一份，发布端看送达个数
    @Test
    void test01() throws InterruptedException {
        List<ReactiveSubscription.Message<String, String>> received = new CopyOnWriteArrayList<>();
        Disposable sub = redis.listenToChannel(CHANNEL)       // 常驻订阅（坑 1：热流，订阅一次活到 dispose）
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(received::add)                       // 收到就记下——真实场景：刷新本地配置缓存
                .doOnError(e -> System.err.println("订阅断了：" + e))   // 坑 3：不带它，断连是静默的
                .subscribe();
        Thread.sleep(300);                                     // 等订阅在服务端生效（SUBSCRIBE 一次往返）
        Long subs = redis.convertAndSend(CHANNEL, "timeout=60000").block();   // 发布：载荷演示用 k=v 字符串，
        Thread.sleep(300);                                     // 真实配置走 record + JsonMapper（禁手写 JSON）
        sub.dispose();                                         // 学习态收尾；真实常驻订阅不 dispose，活到进程结束
        System.out.println("送达订阅者数 = " + subs);
        System.out.println("收到消息 = " + received);
        String nothing = redis.opsForValue().get(CHANNEL).block();   // 印证"不落地"：把频道名当 key 查——
        System.out.println("GET 频道名 = " + nothing);                // nil！消息发完即焚，Redis 里无痕
    }
```

**验证**：跑 test01，预期 `送达订阅者数 = 1`、`收到消息 = [timeout=60000]`、`GET 频道名 = null`。

**真实常驻形态**：生产/服务里订阅挂在进程生命周期上——`@PostConstruct` 里 `listenToChannel(...)...subscribe()`（订阅一次活到进程结束，方法立即返回）。为什么必须在启动时订：挂在请求路径上才订阅的话，第一个请求之前的广播全收不到。

失败排查：`收到消息 = []` → 发布早于订阅生效（sleep 不够或没等 SUBSCRIBE 往返；要严格确认用 `listenToChannelLater`）；`送达 0` → 频道名不一致或订阅流已死（看 doOnError 日志）。

## 4. 键空间管理之一：TTL 三条纪律 + "永生 key" 自检

Redis 是内存库——没有过期时间的 key 是**潜在内存泄漏**。三条纪律：

1. **凡是临时数据，写入时就想 TTL**——`set(K, V, Duration)` 带时长写入，或 `expire(K, Duration)` 对已写入的 key 补（Hash/Set 这类多步写入的结构，写完在链上补 expire）；
2. **"周期性归零"用"日期进 key + 过期自然归零"替代定时任务**——配额 key 拼 `yyyymmdd`（02 篇 test06），跨天新 key 自然从零开始，旧 key 过期自动回收；
3. **永生 key 只留给"真真相源"**——需要永久保存的数据，真相在数据库，Redis 里只放带 TTL 的缓存副本；Redis 里一个永生 key 都没有，才是健康形态。

纪律 1 举手的那三个 TTL 方法，完整规格在此备查（`ReactiveRedisOperations`，javap + sources javadoc 实证）：

| 方法签名 | 返回类型 | 语义与边界 |
|---|---|---|
| `expire(K, Duration)` | `Mono<Boolean>` | 对**已存在**的 key 设相对过期；key 不存在 = false（02 篇 §4 排查"先 add 再 expire"即此） |
| `expireAt(K, Instant)` | `Mono<Boolean>` | 绝对时间点过期（"当天 23:59 失效"类需求） |
| `getExpire(K)` | `Mono<Duration>` | 查剩余 TTL；**无 TTL = `Duration.ZERO`、key 不存在 = 空 Mono**（javadoc 实证）——注意不是数字秒，转换用 `map(Duration::toSeconds)` |

**"永生 key" 自检**（线上巡检命令，逐个盘问：这个 key 凭什么永生？）：

```bash
docker exec redis redis-cli -a root --scan | while read k; do
  ttl=$(docker exec redis redis-cli -a root TTL "$k")
  if [ "$ttl" = "-1" ]; then echo "NO-TTL: $k"; fi
done
# 预期输出：业务 key 一行都不该出现（出现 = 违反纪律 1，回去补 TTL）
```

## 5. 键空间管理之二：SCAN 渐进扫键（`KEYS` 为什么禁）

**为什么禁 `KEYS *`**：一次遍历**全部** key 空间——百万级 key 时这条命令**阻塞 Redis 单线程数秒**，期间所有请求全部排队。生产环境跑一次 `KEYS *` 就是一次事故。

**SCAN 的解法**：游标分批——每次只扫一小批（默认约 10 个），返回"新游标 + 本批 key"，游标回到 0 表示扫完；任意两次调用之间 Redis 都正常服务。

```java
// 实证签名（ReactiveRedisTemplate）：
// Flux<K> scan(ScanOptions)   // 模板直接扫 key
// ScanOptions.scanOptions().match("pattern").count(batchSize).build()
```

响应式版的好消息：同步版要自己写"游标 ≠ 0 就继续"的 while 循环，**响应式版把翻页循环封装成了 Flux**——拿到的是全部 key 的流，内部自动翻页。

```java
// src/test/java/test/test20/controller/Test05.java —— 类体内新增
    // ★ SCAN 按 test20: 前缀扫 key：渐进遍历不阻塞 Redis（KEYS 的禁用原因见 §5）
    @Test
    void test02() {
        redis.scan(ScanOptions.scanOptions()
                        .match("test20:*")     // glob 语法：本应用全部 key
                        .count(100)            // 每批扫多少（提示值非硬约束）
                        .build())
                .doOnNext(k -> System.out.println("key: " + k))
                .blockLast();
    }
```

**验证**：先跑过前面几篇的测试方法（让 Redis 里有 key），再跑 test02——预期逐行列出 `test20:` 开头的全部 key。对账：`docker exec redis redis-cli -a root --scan --pattern 'test20:*'` 输出集合一致。

失败排查：扫出来是空的 → key 是二进制（非 String 模板写入），String 模板的 scan 解码不了。

## 6. Lua 脚本：把"判+加"两步合成原子（并发竞态的终点方案）

**问题回收**：02 篇去重闸门"先 `isMember` 判、再 `add` 登记"是**两步**——并发两次同 id 重发，两步都判到"没见过"、都放行。竞态根源：**判与加之间隔了一次网络往返，别的请求插得进来**。

**Lua 的解法**：Redis 单线程执行 Lua 脚本——**脚本内多条命令一口气跑完，中间不可能插入其他命令**。javap 实证签名：

```java
// <T> Flux<T> execute(RedisScript<T> script, List<K> keys, Object... args)   // 常用：键 + 参数
// RedisScript.of(String lua, Class<T> resultType)   // 脚本 + 结果类型定型（脚本经 SHA1 缓存，执行只传 SHA1）
```

```java
// src/test/java/test/test20/controller/Test05.java —— 类体内新增
    // 脚本静态定型一次：RedisScript 不可变，SHA1 缓存后每次执行只传摘要不传全文
    private static final RedisScript<Long> SADD_UNLESS_EXISTS = RedisScript.of("""
            -- SADD 返回新增个数：1=首次登记、0=已存在——判定与登记在同一命令内，无竞态窗口
            return redis.call('SADD', KEYS[1], ARGV[1])
            """, Long.class);

    // ★ Lua 原子去重：并发 10 次同一 id，恰好放行一次
    @Test
    void test03() {
        String key = "test20:seen:atomic:messages";
        List<Boolean> results = Flux.range(0, 10)        // 并发 10 个"请求"（flatMap 无序并发，模拟真实并发）
                .flatMap(i -> redis.execute(SADD_UNLESS_EXISTS, List.of(key), "c-100")
                        .next()                           // execute 返回 Flux（脚本可返回多值）：单值脚本取唯一结果
                        .map(added -> added == 1L))
                .collectList().block();
        long first = results.stream().filter(Boolean::booleanValue).count();
        System.out.println("10 个并发里放行 " + first + " 个（必须恰好 1）");
        // 登记成功才补 TTL：整个 Set 24h 滚动——Set 不过期就是内存泄漏（纪律 1）
        redis.expire(key, Duration.ofHours(24)).block();
    }
```

**验证**：连跑 test03 多遍，每遍预期 `放行 1 个（必须恰好 1）`——注意第二遍起 key 里已有 `c-100`，会变成 `放行 0 个`（它已被登记过）。想重复看到"恰好 1"，先 `DEL test20:seen:atomic:messages` 再跑。

失败排查：多次 true → 你在 Lua 里写了 SISMEMBER+SADD 两步（和 Java 两步一样有竞态——竞态靠"单命令/单脚本"消除，不靠换语言）；结果类型报错 → `RedisScript.of` 第二个参数漏了 `Long.class`。

**什么时候必须上 Lua**：两个操作之间的**一致性必须瞬时成立**且并发可见（限流"判+加"、去重"判+登"、分布式锁"判+占"——06 篇）。代价：脚本难调试难测试——**能用单条命令（SADD/SETNX/INCR）达成的原子性，优先单条命令**，Lua 是单条命令表达不了时的收口手段。

## 7. Pub/Sub 的岗位：传令兵，不是运输队

这一节回答一个高频误区：**"能不能让对话内容（chunk）从频道里流向前端？"** 看一眼频道消息的内容就能判定：

| 频道里跑什么 | 判定 | 原因 |
|---|---|---|
| **信号**（sessionId、"有新帧了"、"配置变了"）——数据各自回源 | **及格**（工业界标配） | 信号丢了只损失一点实时性，数据本体在落地通道里毫发无损 |
| **业务载荷**（chunk 原文直接在频道里跑） | **demo 形态** | 不落地的通道承载"必须交付的数据"——丢了就真丢了 |

**载荷走 Pub/Sub 的三条结构性硬伤**（协议天性，不是写法问题）：① **不落地**——订阅端晚一拍（连接建立中/重连中/实例重启中），消息永久蒸发；② **无确认无背压**——fire-and-forget 给不了"至少一次"；③ **连接模型脆弱**——每条订阅独占连接、断线即静默死亡。**核心不变式一句话：通知可丢，数据不可丢——数据只走落地通道（Stream/DB），Pub/Sub 只负责加速感知。**

补一个"快照+直播拼接必漏帧"的机理（为什么读路径不能 `range` 拼 `listenToChannel` 了事）：两源交接存在 `(快照定格, 订阅生效)` 窗口（订阅生效是一次网络往返），窗口内发布的帧两头接不到、Pub/Sub 无处可补——所以读侧补发走 Stream 的游标区间读（04 篇），频道只当"叫醒"信号。

**状态归宿铁标准**（多实例下什么能放哪）：会话事件 → Stream/DB（唯一真相源，不允许丢）；设备进度（收到第几帧）→ Redis + TTL（可丢，重放即可）；连接注册表 → 内存（连接是进程资源，天生可丢）。判据：**实例重启后用户会不会察觉**。三条推送路线的完整落地 → [教程 03-WebFlux与响应式编程]。

## 8. 适用与不适用

**Pub/Sub 适用**：配置刷新广播、缓存失效通知、多实例"有事喊一嗓子"——消息可丢、全员要听。
**Pub/Sub 不适用**：事件留底与断线补发（不落地 → 04 篇 Stream）、任务分发（无确认 → 消费者组）、点对点消息（广播模型不匹配）。
**Lua 适用**：多命令原子一致性（竞态消除）；**不适用**：长时间运算（阻塞单线程——脚本必须毫秒级完成）、复杂业务逻辑（Redis 不是计算引擎）。

**生产态提示（≤3 行）**：订阅断线的自动重连要在 `doOnError` 之外显式接重试（Lettuce 重连后订阅需重建）；SCAN 的 `count` 只是提示值，大批量 key 按业务前缀分片扫；Lua 脚本生命周期（EVALSHA 缓存/NOSCRIPT/预热）→ 15 篇深化专题。

## 9. 在 Spring AI Agent 系统里的落点

Pub/Sub 在 Agent 系统里的岗位是**跨实例信号**：配置/策略变更的"叫醒"广播（04 篇 Stream 主通道的加速器）、缓存失效通知、多实例会话事件的信号触发（教程 03-WebFlux与响应式编程 的路线二）。Lua 原子闸门则是 Agent 限流（09 篇令牌桶）与分布式锁（06 篇）的技术底座。Agent 侧架构 → [教程 05-SpringAI核心机制]、[项目 05-对话机器人平台]。

## 10. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 能说出 Pub/Sub 与 Stream 的分水岭 | 落地与否（§1 表）；`GET 频道名` 返回 null 印证（§3 test01） |
| 2 | 订阅端三个坑可复述 | 热流 / 专用连接 / doOnError 必带（§2） |
| 3 | `convertAndSend` 返回值的意义 | 订阅者个数 = 广播可观测出口（§3） |
| 4 | TTL 三条纪律 + 永生 key 自检命令 | §4；自检 shell 能跑通 |
| 5 | KEYS 为何禁、SCAN 为何安全 | 单线程阻塞 vs 游标分批（§5） |
| 6 | Lua 消除竞态的原理与代价边界 | 单线程执行无插入窗口；并发恰好一个 true；能用单命令优先单命令（§6） |
| 7 | "传令兵 vs 运输队"判定与不变式 | 载荷 = demo、信号 = 及格；通知可丢数据不可丢（§7） |

**延伸阅读**：事件留底与断线补发 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组]；Lua 脚本治理（EVALSHA 缓存/预热）→ [教程 06-RedisReactive技术/15-深化专题（选读）：连接·脚本·信号量]；三条推送路线最小 Demo → [教程 03-WebFlux与响应式编程]。

## 11. 合上书自测

1. Pub/Sub 的 fire-and-forget 意味着什么——订阅者断线 10 秒，这 10 秒的消息去哪了？什么场景这不可接受（→ §2）？
2. 键空间通知默认开吗？要收到 `expired` 事件需要先做什么——为什么不推荐靠它做精确定时（→ §5）？
3. `psubscribe` 的模式匹配在多订阅者广播时性能如何——`notify-keyspace-events` 的 E/Egx 类标志位怎么选（→ §4/§5）？
