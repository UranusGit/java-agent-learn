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

```mermaid
sequenceDiagram
    participant P as 发布端
    participant R as Redis 频道
    participant A as 订阅者 A（在线）
    participant B as 订阅者 B（断线中）
    P->>R: PUBLISH 配置变更
    R-->>A: 立即收到（广播，每个订阅者一份）
    Note over B: 断线期间不在场——消息不落地，永久蒸发
    Note over P,R: 换成 Stream：消息落地、按组位移续读，断线重连能补
```

读图引导：这张时序图回答"消息去哪了"——Pub/Sub 的投递只发生在发布的那一刻，断线者不在场就永久错过；这正是它与 Stream 的分水岭（是否落地、能否补读）。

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
// src/test/java/test/test20/test/Test05.java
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

### 3.1 新手第一坑三则（每坑给复现与观察证据）

三个坑共享同一个根源：**把"广播"当成了"投递"——默认发出去的消息有人管、有回执、能补发**。类比：Pub/Sub 是**广场大喇叭**，不是快递——喇叭喊出去的那一刻，Redis 的责任就结束了；谁在场谁听见，不在场的没人替你记。服务端行为均引 Redis 官方命令页/键空间通知页口径（本机未实跑；每条观察命令都给出，有 Redis 时可逐条复现）。

**坑一：消息不持久——订阅者断线期间的广播永久丢失**

Redis 官方键空间通知页对这一特性有一句一锤定音的原话：

> Redis Pub/Sub is *fire and forget*; that is, if your Pub/Sub client disconnects, and reconnects later, all the events delivered during the time the client was disconnected are lost.（Pub/Sub 即发即失：客户端断线又重连，断线期间投递的事件全部丢失。）

这和 04 篇 Stream 的消费者组是**本质差异**，不是程度差异——Stream 断线重连从组位移续读一条不漏（漏签收的还在 PEL 里等认领），Pub/Sub 连"账"都没有。完整对照表与"取餐叫号"类比 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组] §8。复现与观察（redis-cli 口径）：

```
# 终端 A：先订阅
SUBSCRIBE test20:pit1
# 终端 B：等 A 订阅生效后，把 A 关掉（Ctrl-C）→ 发布 → 再把订阅拉起来
PUBLISH test20:pit1 hello
# 终端 A'（重新 SUBSCRIBE test20:pit1）：hello 永远不会回来——没有"补看"入口，
# 连"断线期间发过几条"都无从得知（PUBLISH 发完即焚，服务端零留痕）
```

破法一句话：**发布前先问"订阅端断线 10 秒会丢什么"**——丢的只是实时性（配置刷新、缓存失效，旧值还在顶）→ Pub/Sub 随便用；丢的是任务或事件本体 → 回 04 篇 Stream，别硬上。

**坑二：连接断了不会"自己好"——重订阅纪律**

§2 坑 3 说过订阅流出错会静默死，"记日志"只是让死亡可见，**不等于会复活**。框架侧行为源码实证（spring-data-redis 4.1.0 sources jar，`ReactiveRedisTemplate.listenTo`，行 292-300）：模板每次订阅都新建一个 `ReactiveRedisMessageListenerContainer`，并在消息流的**任意终止信号**上把它销毁——`doFinally(signalType -> container.destroyLater().subscribe())`。完整链条：连接一断 → 底层消息流以 onError 终止 → 容器销毁、专用订阅连接释放；即便 Lettuce 随后自动重连恢复了 TCP 连接，**恢复的也只是连接，不是订阅**——没有任何人替你在新连接上重发 SUBSCRIBE，频道继续广播，你这边永久哑火。而这条终止错误若没有消费者，Reactor 把它交给默认的 onErrorDropped（框架级一行日志，不在你的业务日志里，更没有重试语义）——对业务而言就是静默不再收消息。

重订阅纪律（骨架示意，接 §3 test01 的学习态写法升级为常驻形态）：

```java
// 生产态常驻订阅骨架：defer 包住"订阅"动作本身——每次重试都是一次全新订阅
Mono.defer(() -> redis.listenToChannelLater(CHANNEL))    // Later 版给"确认已订阅"时机点，重订阅用它避免复现盲区
        .flatMapMany(f -> f)                             // listenToChannelLater 返回 Mono<Flux>——摊平成消息流
        .doOnNext(this::applyConfig)                     // 业务处理（如刷新本地配置缓存）
        .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))   // 指数退避：只在流终止后重订阅重建
                .maxBackoff(Duration.ofSeconds(30))
                .jitter(0.5))                            // 抖动：防多实例同一秒集体重连打爆 Redis
        .subscribe();
```

三个易错点：① **retry 与叠订的分界**——`retryWhen` 只在流终止后重订阅（旧订阅已死，重建不叠订）；真正的叠订是原订阅还活着时又 `.subscribe()` 一次（§2 坑 1 说的就是它），两条订阅各自建连接、各收一份全量消息。② **重建是全新订阅**——断线窗口内的消息已经丢了（坑一），重连成功后要**回源对账一次**把丢掉的变化补齐（回源收敛 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组] §6.2）。③ 退避要带 `jitter` 且封顶——裸退避会让所有实例同节拍重连。Lettuce 连接模型与专用连接 → [教程 06-RedisReactive技术/15-深化专题（选读）：连接·脚本·信号量] §1.1。

**坑三：publish 返回 0 也算"成功"——返回值是"送达个数"，不是"投递成功"**

`convertAndSend` 的 `Mono<Long>` 在 §3 亮过身份：**本条消息送达的订阅者个数**。Redis 官方 PUBLISH 页原话：

> Integer reply: the number of clients that the message was sent to. Note that in a Redis Cluster, only clients that are connected to the same node as the publishing client are included in the count.（返回值 = 消息送达的客户端个数；集群下只统计与发布者同节点的客户端。）

两层误用都从"把 0 当成功"开始：① **回 0 = 没人在听**——频道名拼错、订阅流已死（坑二）、订阅还没生效，全都安静地回 0，不报任何错。它其实是模板层现成的送达观测出口（连续回 0 = 订阅面故障，接告警），被当成可有可无的返回值丢掉最可惜。② **集群下返回值会低估**——其他节点上的订阅者不计入（官方引文如上），拿它做"所有实例都收到了"的断言在集群形态不成立。真要查"现在有几个订阅者"，redis-cli 有 `PUBSUB NUMSUB <频道>`；响应式模板层没有对应现成入口（`ReactiveServerCommands` javap 无此方法，实证）。判据一句话：**fire-and-forget 的返回值只能当告警信号，不能当投递凭证**。

（三坑自查：坑一是协议本性、坑二是连接生命周期、坑三是返回值语义——它们共同指向哪句不变式？——**通知可丢、数据不可丢**（§7）；凡是"丢了会出事"的载荷，从源头就不该进 Pub/Sub。）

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
// src/test/java/test/test20/test/Test05.java —— 类体内新增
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

### 5.1 深水：SCAN 家族的保证清单与 MATCH 的过滤真相

§5 讲了"SCAN 为什么安全"，深水回答两个追问：**它到底保证什么**？**MATCH 是不是性能优化**？官方 SCAN 页把保证写在明面上（以下引 [SCAN](https://redis.io/docs/latest/commands/scan/) 页口径）：

| # | 保证/行为 | 官方口径（意译） | 对你的业务意味着 |
|---|---|---|---|
| 1 | 完整遍历保证 | 遍历开始时就存在、且一直留到遍历结束的元素，**一定**会被返回 | 巡检类任务（§4 永生 key 自检、10 篇补偿扫描）以"遍历结束"为准——游标回 0 才算扫完，中途停 = 没扫完 |
| 2 | 可能重复返回 | 同一元素可能被返回多次，应用自己兜住重复（官方建议：只对返回元素做重复安全的操作） | 扫到重复 key 别当 bug——对扫描结果做删除/统计时先去重或保证幂等 |
| 3 | 无快照语义 | 遍历期间"不是全程在场"的元素，返回与否**未定义** | 扫描不是备份：一遍 SCAN 不等价于某一瞬间的全库快照，别拿它做审计级对账 |
| 4 | 每批数量无承诺 | 单次调用返回 0 条也合法，**游标回 0 是唯一终止判据**；count 只是给实现的提示（默认 10） | 按"每批条数"写终止条件必错；响应式版（§5 的 Flux）已替你按游标翻到底 |

MATCH 的真相是本节最值钱的一句——**它不是性能开关**。官方原话：MATCH 过滤器在元素**被取出之后**、返回客户端**之前**应用。也就是说 `SCAN 0 MATCH test20:* COUNT 100` 的服务端仍然逐桶遍历**全库**，MATCH 只是省网络传输和客户端内存，**服务端的遍历成本一分没省**。类比：MATCH 是**出口检票**，不是人流分流——检票口只放行持票者，但全场人流（服务端遍历）一个没少走。推论：拿 MATCH 收窄 1% 的前缀，遍历成本还是 100%；真要省服务端，靠**业务前缀分 db/分实例**（不同前缀落不同库），不是靠 MATCH。"MATCH 挂上就快了"与"KEYS 当诊断命令"（→ [教程 06-RedisReactive技术/13-大key与慢查询诊断] §3.5）是同款的服务端成本误判，只是症状温和得多。

同族备查两行：`SSCAN`/`HSCAN`/`ZSCAN` 对 Set/Hash/ZSet 的内部元素用同一套游标协议（小集合编码下第一批可能全量返回——官方口径）；COUNT 每轮可变（官方明说无需每轮相同，游标续上即可），大集合激进调大、巡检任务调小让路都是合法用法。

> **一问自查**：`SCAN 0 MATCH order:* COUNT 100` 在百万 key 的库上扫一遍，服务端遍历了多少 key？（答"匹配 order: 的那部分"→ 回读本节 MATCH 真相：**全库**，MATCH 只在返回前过滤。）

## 6. Lua 脚本：把"判+加"两步合成原子（并发竞态的终点方案）

**问题回收**：02 篇去重闸门"先 `isMember` 判、再 `add` 登记"是**两步**——并发两次同 id 重发，两步都判到"没见过"、都放行。竞态根源：**判与加之间隔了一次网络往返，别的请求插得进来**。

**Lua 的解法**：Redis 单线程执行 Lua 脚本——**脚本内多条命令一口气跑完，中间不可能插入其他命令**。javap 实证签名：

```java
// <T> Flux<T> execute(RedisScript<T> script, List<K> keys, Object... args)   // 常用：键 + 参数
// RedisScript.of(String lua, Class<T> resultType)   // 脚本 + 结果类型定型（脚本经 SHA1 缓存，执行只传 SHA1）
```

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增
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

```mermaid
sequenceDiagram
    participant C1 as 请求 A
    participant C2 as 请求 B
    participant R as Redis
    Note over C1,R: 两步写法：判与加之间隔了一次网络往返
    C1->>R: SISMEMBER c-100 → 0（没见过）
    C2->>R: SISMEMBER c-100 → 0（也没见过）
    C1->>R: SADD c-100 → 1
    C2->>R: SADD c-100 → 1（同一 id 放行两次）
    Note over C1,R: Lua 写法：判定与登记在脚本内一口气完成
    C1->>R: EVALSHA：SADD c-100 → 1（放行）
    C2->>R: EVALSHA：SADD c-100 → 0（拒绝）
    Note over C1,R: 脚本执行期间不插入其他命令——并发 10 次恰好放行 1 个
```

读图引导：这张时序图回答"两步去重为什么会有竞态、Lua 消除了其中的哪一段时间窗"——两步写法在 SISMEMBER 与 SADD 之间留了一次往返，两个请求都能看到"没见过"；Lua 把判与加压进同一段不可插入的执行区间。

## 7. Pub/Sub 的岗位：传令兵，不是运输队

这一节回答一个高频误区：**"能不能让对话内容（chunk）从频道里流向前端？"** 看一眼频道消息的内容就能判定：

| 频道里跑什么 | 判定 | 原因 |
|---|---|---|
| **信号**（sessionId、"有新帧了"、"配置变了"）——数据各自回源 | **及格**（工业界标配） | 信号丢了只损失一点实时性，数据本体在落地通道里毫发无损 |
| **业务载荷**（chunk 原文直接在频道里跑） | **demo 形态** | 不落地的通道承载"必须交付的数据"——丢了就真丢了 |

**载荷走 Pub/Sub 的三条结构性硬伤**（协议天性，不是写法问题）：① **不落地**——订阅端晚一拍（连接建立中/重连中/实例重启中），消息永久蒸发；② **无确认无背压**——fire-and-forget 给不了"至少一次"；③ **连接模型脆弱**——每条订阅独占连接、断线即静默死亡。**核心不变式一句话：通知可丢，数据不可丢——数据只走落地通道（Stream/DB），Pub/Sub 只负责加速感知。**

补一个"快照+直播拼接必漏帧"的机理（为什么读路径不能 `range` 拼 `listenToChannel` 了事）：两源交接存在 `(快照定格, 订阅生效)` 窗口（订阅生效是一次网络往返），窗口内发布的帧两头接不到、Pub/Sub 无处可补——所以读侧补发走 Stream 的游标区间读（04 篇），频道只当"叫醒"信号。

**状态归宿铁标准**（多实例下什么能放哪）：会话事件 → Stream/DB（唯一真相源，不允许丢）；设备进度（收到第几帧）→ Redis + TTL（可丢，重放即可）；连接注册表 → 内存（连接是进程资源，天生可丢）。判据：**实例重启后用户会不会察觉**。三条推送路线的完整落地 → [教程 03-WebFlux与响应式编程]。

### 7.1 深水：适用面收窄判据——三问定档

§7 的"信号 vs 载荷"给了定性判定，深水给一套可执行的**三问定档**——像分诊台：不是所有"通知需求"都进同一间诊室。拿到任何"想走 Pub/Sub"的需求，三问之后档位自现：

| 问 | 答"会 / 要" | 答"不会 / 不要" |
|---|---|---|
| ① 这条消息丢了，正在进行的请求会失败吗？ | 降档——离开 Pub/Sub（状态复制/任务类需求） | 可留 Pub/Sub |
| ② 订阅端断线/重启窗口内的消息，需要补吗？（坑一） | 降档——退 Stream（组位移续读）或"Pub/Sub 信号 + 回源对账" | 可留 Pub/Sub |
| ③ 消费方要逐条确认/失败重投吗？ | 降档——退 Stream 消费者组（ACK + PEL） | 可留 Pub/Sub |

三问全"不会/不要" → **纯通知档**，Pub/Sub 的甜区。甜区场景的三条特征自检：广播语义天然匹配（全员同收正好是需求）、丢失有旧值兜底（旧配置继续跑、缓存下一条读时自愈）、消息高频短小（信号不是数据）。典型白名单：**广播热更新**（缓存失效通知——丢一条，读时回源自愈）、**配置失效通知**（"配置变了"喊一嗓子，各实例回权威源拉新快照——正统三件套与"通知 vs 状态复制"的分水岭 → [教程 06-RedisReactive技术/04-Stream事件流与消费者组] §6.2）。任何一问答"会/要" → 至少退到"Pub/Sub 信号 + 落地通道数据"的混合档；三问全是 → 整体退 Stream。

一个容易漏掉的**第四问：订阅面有多大**？传统 Pub/Sub 的发布成本是 O(N+M)（N = 该频道的订阅者数，M = 全库订阅模式总数——官方 PUBLISH 页复杂度口径），每条消息扇出到**所有**订阅连接。"一个 key 的变更通知"这类高 QPS 广播，订阅面本身就是瓶颈（§3 坑三的返回值在高扇出下持续偏大也是信号）。Redis 7 的分片 Pub/Sub（`SSUBSCRIBE`/`SPUBLISH`，按 slot 收敛广播面）是服务端解法，但 **spring-data-redis 4.1.0 模板层没有对应 API**（`jar tf` 无 shard 相关类、`ReactivePubSubCommands` javap 无 SSUBSCRIBE 入口，实证）——学习态遇到订阅面压力先降粒度（合并频道、按前缀收敛订阅面），生产态要用分片 Pub/Sub 需经原生 Lettuce 连接执行。

> **一问自查**：预算硬扣（"扣到了才放行"）该走哪一档？（① 答"会"——直接出局：同步问权威源，或退落地通道 + 幂等重投；判据同 04 篇 §6.2 的一句话版。）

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
