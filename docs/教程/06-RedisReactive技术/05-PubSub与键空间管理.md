# 教程 06-RedisReactive技术：Redis Reactive 技术 — 05-PubSub与键空间管理

> **定位**：四件事——Pub/Sub 广播（`listenToChannel` 常驻订阅 / `convertAndSend` 发布）、TTL 三条纪律与"永生 key"自检、SCAN 渐进扫键（替代 `KEYS` 的正确姿势）、Lua 脚本把"判+加"两步合成原子（02 篇去重竞态的终点方案）。 **前置**：[00-总览与环境搭建]、[02-五种数据类型操作]（Set 去重的竞态现场）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注。
> **demo**：新建 `test`（test01-test03；§10 企业级场景追加 test04-test10）。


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

```bash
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

## 10. 企业级应用场景

本篇三件工具在企业系统里的岗位各不相同：**Pub/Sub 是跨实例广播**——配置刷新、会话踢出、缓存失效这类"喊一嗓子"（喊给所有在场的人听）；**Lua 是原子闸门**——判与加必须一口气完成的地方（§6 的竞态终点方案）；**TTL + SCAN 是键空间治理**——内存库的卫生制度（§4/§5）。本节先给 15 个行业现场速查表，再展开 7 个重点场景，每个场景配一个完整 `@Test` 方法。

**demo 追加口径**：所有场景方法追加到 §3 的 `Test05` 类内，方法号接续既有 test01-test03（test04 编到 test10），**互不依赖、可单独跑**；新 import 只有两个——`java.util.Map`、`java.util.concurrent.ConcurrentHashMap`，其余复用本篇既有 import（`ReactiveSubscription`、`Disposable`、`List`、`CopyOnWriteArrayList`、`Flux`、`Duration`、`ScanOptions`、`RedisScript`）。跑法与 §3 相同：IDE 绿三角，或 `mvn test -Dtest='test.test20.test.Test05#test04'`（方法号换成对应场景）。

### 10.1 场景速查总表：15 个行业现场

| 行业 | 现场 | 卡点 | 落点（锚本篇） |
|---|---|---|---|
| 电商·大促 | 限购阈值/类目开关热更新，几十个实例即时生效 | 改配置要滚动重启，窗口期内新老配置并存 | 频道广播 + 实例订阅刷新（§1/§3/场景一） |
| 电商·交易 | 同一订单回调重试的幂等去重 | "判+加"两步并发下双双放行（02 篇竞态） | Lua 单脚本原子（§6，与场景四同族） |
| 金融·交易 | 交易接口每用户秒级限流 | INCR 与 EXPIRE 两步间宕机 → 永生计数 key | Lua INCR+PEXPIRE 原子（§4/§6/场景四） |
| 金融·风控 | 规则/额度参数热切换 | 规则是各实例内存副本，改一处要全员知道 | 配置广播 + 回权威源拉新（§1/§7.1） |
| IM/社交 | 多端登录踢出旧设备会话 | 会话注册表在各实例内存，踢出要跨实例喊话 | 踢出信号广播 + 各实例自查登记表（§2/§7/场景二） |
| IM/社交 | 全局公告横幅（在线者即时可见） | 离线者无需补看——补看反成打扰 | Pub/Sub 纯通知档（§7.1 三问全"不会"） |
| 在线教育 | 直播教室参数切换（教室服务多副本） | 教室状态散在各副本，参数要全员同步 | 频道广播（§1） |
| 游戏 | 赛季开关/紧急维护公告跨服推送 | 可丢、全员要听、高频短小 | 广播甜区（§1/§8） |
| 出行·网约车 | 价格策略热更 + 附近订单缓存失效 | 策略是多实例内存副本；缓存失效要通知所有副本 | 广播 + 失效通知读时回源（§7.1/场景三） |
| SaaS | 租户级配置按租户广播 | 全局频道订阅面过大，扇出成本失控 | 频道粒度收敛 + 订阅面控制（§7.1 第四问） |
| IoT/制造 | 边缘网关配置下发（设备影子更新） | 网关离线不能丢配置 | 信号广播 + 影子落地回源（§7 状态归宿铁标准） |
| 内容/媒体 | 编辑下架文章，各实例缓存副本失效 | 副本散在各实例内存 | 失效通知 + 读时回源自愈（§7.1 白名单/场景三） |
| 医疗·挂号 | 放号瞬间叫醒排队实例 | 号源本体在 DB，叫号丢了下轮轮询兜底 | 信号档（§7 传令兵） |
| 物流·配送 | 骑手端接单上限/配送范围热更 | 参数副本跨实例 | 配置广播（§1/§3） |
| 平台运维 | 永生 key 巡检台账（谁没设 TTL） | `KEYS *` 阻塞生产 Redis；shell 自检进不了调度系统 | SCAN 渐进扫 + getExpire 三态分类（§4/§5/场景七） |

读表引导：落点列的"场景 N"指 §10.2-§10.8 的重点场景展开；标了两个 § 号的行 = 广播类（走 Pub/Sub 三节）与原子类（走 §6）的组合现场，分开读各自的小节即可。

### 10.2 场景一：集群配置广播——发布到多订阅者同收（test04）

**业务现场**：应用 3 个实例，运营把"工具调用超时 30s"改成 60s。配置的中心副本在权威源（DB/配置中心），但每个实例启动时都拉了一份进内存——改完之后要让**三个实例同时知道**，且不能滚动重启（重启窗口期内外卖订单还在进来）。

**痛点**：每实例轮询权威源？秒级延迟 + 无效请求刷爆配置服务；只改一个实例？三份内存副本出现分叉，同一请求落在不同实例行为不同。

**技术落点**：`listenToChannel` 常驻订阅（§2，实例启动时各订一份）+ `convertAndSend` 发布（§3，改配置的一方喊一嗓子）——§1"配置广播恰好是 Pub/Sub 的甜区"的完整落地：广播语义（每个实例都要收到）+ 丢失兜底（实例还有旧配置在跑）。

**设计要点**：
1. **订阅先于发布**——订阅挂在进程启动时（§3"真实常驻形态"），改配置的一方只管发布；demo 在方法内先 subscribe、等订阅生效、再 publish，同一个顺序
2. **载荷是信号不是本体**——demo 用 `toolTimeout=60s` 演示；真实系统通知里只带"哪个配置变了"，各实例回权威源拉新快照（§7.1 正统三件套），频道里跑的永远是短小信号
3. **返回值当观测出口**——`convertAndSend` 回 N = N 个实例当场收到；连续回 0 = 订阅面故障接告警（§3.1 坑三）；但集群形态下它只统计同节点订阅者，别当全量投递凭证
4. **doOnError 必带**——常驻流静默死亡是配置广播的头号故障形态（§2 坑 3）
5. **汇总后打印**——两条订阅的到达先后不确定，demo 把收到的消息收集到 dispose 之后统一输出，预期输出才可复现

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增
    // ★ 场景一 集群配置广播：两个订阅者各收一份全量消息，返回值 2 = 在线订阅面全数送达
    @Test
    void test04() throws InterruptedException {
        String channel = "demo.redis:scn:cfg:broadcast";       // 频道名 = 对象+用途（§3 常量收口纪律的方法内版）
        List<String> gotA = new CopyOnWriteArrayList<>();      // 实例 A 收到的配置变更（收到即刷新本地副本）
        List<String> gotB = new CopyOnWriteArrayList<>();      // 实例 B 同上——两个订阅模拟两个实例
        Disposable subA = redis.listenToChannel(channel)       // 常驻订阅（坑 1：热流，活到 dispose）
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(gotA::add)                           // 真实场景：此处刷新本地配置缓存
                .doOnError(e -> System.err.println("实例 A 订阅断了：" + e))   // 坑 3：断连必须可见
                .subscribe();
        Disposable subB = redis.listenToChannel(channel)       // 实例 B 的独立订阅连接（坑 2：各占一条）
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(gotB::add)
                .doOnError(e -> System.err.println("实例 B 订阅断了：" + e))
                .subscribe();
        Thread.sleep(300);                                     // 等两条订阅都在服务端生效（§3 同款）
        Long subs = redis.convertAndSend(channel, "toolTimeout=60s").block();   // 改配置的一方广播信号
        Thread.sleep(300);
        subA.dispose();
        subB.dispose();                                        // 学习态收尾；真实常驻订阅活到进程结束
        System.out.println("实例 A 收到 = " + gotA);           // 汇总放 dispose 之后打印——
        System.out.println("实例 B 收到 = " + gotB);           // 到达先后不确定，不进回调抢输出位
        System.out.println("送达订阅者数 = " + subs);           // §3 坑三：返回值 = 送达个数，广播观测出口
    }
```

**预期控制台输出**（实测原文）：

```
实例 A 收到 = [toolTimeout=60s]
实例 B 收到 = [toolTimeout=60s]
送达订阅者数 = 2
```

### 10.3 场景二：多实例会话踢出广播（test05）

**业务现场**：账号在手机 B 登录，手机 A 上的旧会话必须立刻失效（多端互踢）。会话注册表是**每个实例各自的内存 Map**——旧设备的连接挂在实例 A 上，登录动作发生在实例 B 上：B 必须跨实例喊话，A 才会把自己那份 user-42 的会话清掉。

**痛点**：只在登录实例上删会话 → 其他实例还认旧 token，"踢出"形同虚设；把会话本体放进广播载荷？断了就丢（§7：会话事件本体走落地通道）。

**技术落点**：`listenToChannel`（§2）广播"踢谁"的 userId 信号；每个实例收到后**只查自己的本地注册表**——§7 传令兵口径的标准应用：信号可丢（漏掉的旧会话下次请求回权威源校验兜底）、数据不走频道。

**设计要点**：
1. **广播的是信号（userId）不是会话数据**——"本实例挂着哪些会话"只有本实例自己知道，各实例收到信号自查登记表
2. **踢出回调零 Redis 命令**——回调里只操作本地 Map（§2 坑 2：订阅专用连接别塞命令）
3. **送达个数 = 在线实例数**——踢出覆盖面的现成观测口；某实例断线漏掉踢出信号的兜底 = 旧 token 下次请求时回权威源校验（§7.1 三问②的"信号 + 回源对账"混合档）
4. **注册表天生可丢**——实例重启注册表清空，广播无需为它补发（§7 状态归宿铁标准：连接是进程资源）

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增（import：java.util.Map、java.util.concurrent.ConcurrentHashMap）
    // ★ 场景二 多实例会话踢出：广播"踢谁"信号，各实例只清自己的本地注册表
    @Test
    void test05() throws InterruptedException {
        String channel = "demo.redis:scn:session:kick";
        Map<String, String> registryA = new ConcurrentHashMap<>();   // 实例 A 的会话注册表（内存，进程私有）
        Map<String, String> registryB = new ConcurrentHashMap<>();   // 实例 B 同上
        registryA.put("user-42", "手机A-session");
        registryA.put("user-43", "平板A-session");
        registryB.put("user-42", "手机B-session");
        List<String> kickedA = new CopyOnWriteArrayList<>();
        List<String> kickedB = new CopyOnWriteArrayList<>();
        Disposable subA = redis.listenToChannel(channel)
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(uid -> { registryA.remove(uid); kickedA.add(uid); })   // 只清自己副本，不回源（§7 信号档）
                .doOnError(e -> System.err.println("实例 A 订阅断了：" + e))
                .subscribe();
        Disposable subB = redis.listenToChannel(channel)
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(uid -> { registryB.remove(uid); kickedB.add(uid); })
                .doOnError(e -> System.err.println("实例 B 订阅断了：" + e))
                .subscribe();
        Thread.sleep(300);
        Long subs = redis.convertAndSend(channel, "user-42").block();   // 登录服务发现多端登录 → 广播踢出信号
        Thread.sleep(300);
        subA.dispose();
        subB.dispose();
        System.out.println("送达订阅者数 = " + subs);                   // 2 = 两个实例都在场收到
        System.out.println("实例 A 踢出 " + kickedA + "（注册表剩 " + registryA.size() + " 个会话）");
        System.out.println("实例 B 踢出 " + kickedB + "（注册表剩 " + registryB.size() + " 个会话）");
    }
```

**预期控制台输出**（实测原文）：

```
送达订阅者数 = 2
实例 A 踢出 [user-42]（注册表剩 1 个会话）
实例 B 踢出 [user-42]（注册表剩 0 个会话）
```

### 10.4 场景三：本地缓存失效通知——传令兵模式（test06）

**业务现场**：商品价格在 Redis 是权威源，各实例启动时拉进本地 Map 加速读。运营改价后，所有实例的本地副本必须失效——改价的实例广播失效信号，其他实例删掉本地副本。

**痛点**：等 TTL 自然过期？改价要立刻生效，等不起；让实例轮询权威源？价格这种热点 key 会被轮询打爆；把新价格塞进广播？载荷丢了实例就永久停在旧价（数据本体不进频道——§7 铁律）。

**技术落点**：§7.1 甜区白名单第一条"**广播热更新（缓存失效通知——丢一条，读时回源自愈）**"的完整闭环：`listenToChannel`（§2）收失效信号 → 删本地副本 → 下次读 miss 时回源权威源重建（cache-aside 的读路径）+ `set(K, V, Duration)`（§4 纪律 1）给权威源副本带 TTL 双保险。

**设计要点**：
1. **通知只做失效，回填在读路径**——miss 时回源重建；通知丢一条的代价只是多读一次权威源，自愈
2. **失效回调只删本地副本**——不发 Redis 命令（坑 2）；demo 的回源 get 在 dispose 之后的读路径里做
3. **本地副本自己也带 TTL**——广播万一全断，TTL 到期自然回源：双保险（§4 纪律 1）
4. **频道按对象分类**——`demo.redis:scn:sku:invalid` 只跑商品失效，价格与库存分频道，订阅面各取所需（§7.1 第四问的降粒度）

demo 末尾清理用的 `delete(K...)` 是本篇首次出现——javap 实证签名 `Mono<Long> delete(K... keys)`：按 key 删除，返回实际删除的个数；不删也行（1 小时 TTL 自然回收），显式删是为了重复跑能复现同一现场。

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增（import：java.util.Map、java.util.concurrent.ConcurrentHashMap）
    // ★ 场景三 本地缓存失效通知：广播只做失效，回填发生在下次读 miss 时（cache-aside + 失效广播）
    @Test
    void test06() throws InterruptedException {
        String channel = "demo.redis:scn:sku:invalid";         // 失效信号专用频道（按对象分类，不混跑）
        String sourceKey = "demo.redis:scn:sku:1001";
        redis.opsForValue().set(sourceKey, "¥79（新价）", Duration.ofHours(1)).block();   // 权威源更新（带 TTL，纪律 1）
        Map<String, String> localCache = new ConcurrentHashMap<>();   // 实例 B 的本地缓存（进程内副本）
        localCache.put("sku:1001", "¥99（旧价）");
        System.out.println("失效前本地读 = " + localCache.get("sku:1001"));
        Disposable sub = redis.listenToChannel(channel)
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(key -> {
                    localCache.remove(key);                    // 只删不回源——坑 2：订阅回调里不发 Redis 命令
                    System.out.println("实例 B：收到失效通知 → 本地删 " + key);
                })
                .doOnError(e -> System.err.println("订阅断了：" + e))
                .subscribe();
        Thread.sleep(300);
        redis.convertAndSend(channel, "sku:1001").block();     // 改价的实例广播失效信号
        Thread.sleep(300);
        sub.dispose();
        String local = localCache.get("sku:1001");             // 下一次读：本地 miss
        if (local == null) {
            local = redis.opsForValue().get(sourceKey).block();   // 读路径 miss → 回源权威源（丢通知的自愈点）
            localCache.put("sku:1001", local);                 // 回源后重建本地副本
        }
        System.out.println("下次读本地 miss → 回源重建 = " + local);
        redis.delete(sourceKey).block();                       // demo 清理（delete 规格：返回删除个数）
    }
```

**预期控制台输出**（实测原文）：

```
失效前本地读 = ¥99（旧价）
实例 B：收到失效通知 → 本地删 sku:1001
下次读本地 miss → 回源重建 = ¥79（新价）
```

### 10.5 场景四：Lua 原子限流——"判+加"的场景化（test07）

**业务现场**：模型调用网关按"每用户每 60 秒最多 3 次"限流——供应商按调用量计费，超量既烧钱又可能触发对方限流。每个请求进来都要过这道闸：数一数该用户窗口内已经放行几次。

**痛点**：Java 侧"先查次数、再决定放行、然后计数 +1"是三步，步与步之间都插得进并发请求（§6 的竞态原样重演）；即使把 INCR 和 EXPIRE 连着发，两条命令之间宕机一次，计数 key 就成了没有过期的永生 key（§4 纪律 1 违例）——第二天窗口永远关不死。

**技术落点**：§6 的收口手段——**INCR 的返回值本身就是"判"**（第几次计数它自己知道，无需先 GET），**PEXPIRE 只在 hits==1 时补**（首触设窗）——判与加在同一个脚本内一口气完成，Lua 单线程执行保证无插入窗口。

**设计要点**：
1. **INCR 的返回值就是"判"**——不需要先 GET 再判：判与加天然同命令，无竞态窗口
2. **首触才 PEXPIRE**——hits==1 时补窗口 TTL，窗口从首个请求起算自然滚动；脚本内两命令原子，宕机也留不下永生计数 key
3. **判决一脚本轮完成**——超限回 0、放行回 1，没有第二次往返；并发到达的 5 个请求被单线程串行化，**放行 3 / 拒绝 2 与到达顺序无关**
4. **生产形态把脚本上移类级常量**——§6 定型纪律（RedisScript 不可变、SHA1 缓存）；demo 为自包含写在方法内，真实项目按场景五的缓存链路上移
5. **demo 前后都 DEL**——自包含、可重复跑

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增
    // ★ 场景四 Lua 原子限流：INCR 的返回值就是"判"，PEXPIRE 只在首触补——判与加同一脚本零竞态
    @Test
    void test07() {
        String key = "demo.redis:scn:ratelimit:user-9";
        RedisScript<Long> LIMIT_SCRIPT = RedisScript.of("""
                -- 固定窗口：INCR 计数，hits==1 时补窗口 TTL；超上限回 0（拒绝），否则回 1（放行）
                local hits = redis.call('INCR', KEYS[1])
                if hits == 1 then
                  redis.call('PEXPIRE', KEYS[1], ARGV[2])
                end
                if hits > tonumber(ARGV[1]) then
                  return 0
                end
                return 1
                """, Long.class);
        redis.delete(key).block();                             // 跑前清场：自包含可重跑
        List<Long> verdicts = Flux.range(1, 5)                 // 并发 5 个请求（§6 同款 flatMap 并发）
                .flatMap(i -> redis.execute(LIMIT_SCRIPT, List.of(key), "3", "60000").next())
                .collectList().block();                        // 每个请求拿到 1=放行 / 0=拒绝
        long allowed = verdicts.stream().filter(v -> v == 1L).count();
        long rejected = verdicts.stream().filter(v -> v == 0L).count();
        System.out.println("放行 " + allowed + " / 拒绝 " + rejected + "（限 3 次 / 窗口 60000ms）");
        boolean ttlOk = redis.getExpire(key).map(d -> !d.isZero() && d.toSeconds() <= 60).block();
        System.out.println("计数 key 的 TTL 在窗口内 = " + ttlOk);   // 纪律 1：窗口 key 必带 TTL，永生即泄漏
        redis.delete(key).block();                             // 跑后清场
    }
```

**预期控制台输出**（实测原文）：

```
放行 3 / 拒绝 2（限 3 次 / 窗口 60000ms）
计数 key 的 TTL 在窗口内 = true
```

### 10.6 场景五：EVALSHA 脚本缓存与 NOSCRIPT 降级链（test08）

**业务现场**：场景四的限流脚本在高峰期每秒被调几百次。每次调用都传整个脚本文本（EVAL 全文）？带宽和解析开销全是浪费——Redis 对脚本的优化手段就是**服务端脚本缓存**：第一次把全文缓存起来，之后只传 SHA1 摘要（EVALSHA）。

**痛点**：只传摘要有一个前置问题——服务端缓存不是永远的：Redis 重启、`SCRIPT FLUSH` 都会把缓存清空，此后对空缓存发 EVALSHA 会报 NOSCRIPT 错。谁来兜底？业务代码要不要自己写"先试 EVALSHA、失败换 EVAL"？

**技术落点**：§6 已讲"脚本经 SHA1 缓存，执行只传 SHA1"——本场景把这条链做成**可观测 demo**。框架侧行为源码实证（spring-data-redis 4.1.0 sources，`DefaultReactiveScriptExecutor.eval()` 行 107-115）：模板 `execute(RedisScript…)` 每次先发 `evalSha(script.getSha1(), …)`，`onErrorResume` 内检测 NOSCRIPT（`ScriptUtils.exceptionContainsNoScriptError`，行 111）命中则改发全文 `eval`——类 javadoc 原话："attempting to execute script first using EVALSHA, then falling back to EVAL if Redis has not yet cached the script"（行 39）。**业务代码只写 execute()，降级链框架已包办。**

本场景新引入的 API 全部 javap 实证（spring-data-redis 4.1.0）：

| API | 签名 | 语义 |
|---|---|---|
| `RedisScript.getSha1()` | `String getSha1()` | 脚本 SHA1 摘要；首次调用计算一次并缓存（DefaultRedisScript sources 实证），同一脚本全文恒得同一摘要 |
| `ReactiveRedisConnection.scriptingCommands()` | `ReactiveScriptingCommands scriptingCommands()` | 连接层脚本命令入口 |
| `ReactiveScriptingCommands.scriptFlush()` | `Mono<String> scriptFlush()` | SCRIPT FLUSH：清空服务端**全部**脚本缓存，回 OK——全库动作，生产慎用 |
| `ReactiveScriptingCommands.scriptExists(String)` | `Mono<Boolean> scriptExists(String sha1)` | 摘要是否已在服务端缓存（预热验收口） |
| `ReactiveRedisTemplate.execute(ReactiveRedisCallback)` | `Flux<T> execute(ReactiveRedisCallback<T> action)` | 拿到原生连接的逃生口（03 篇 §2.2 同款）——本节用它观测脚本缓存 |

**设计要点**：
1. **全文不变 → 摘要恒定**——RedisScript 定型一次后 getSha1() 永远同一个值，服务端缓存的键就是它
2. **降级链对调用方透明**——Redis 重启或 SCRIPT FLUSH 后的前几条 execute 走一次降级（EVAL 全文顺带完成缓存），属正常自愈不是故障
3. **scriptExists 是预热验收口**——部署时预热脚本（先 execute 一次），上线前查一次 scriptExists 即知缓存就位
4. **SCRIPT FLUSH 是全库动作**——清掉的是整台服务器的脚本缓存，共享环境下别的脚本下一次 execute 会各自走一次降级重建；排障专用，别写进例行脚本
5. **带宽账**——限流脚本每秒几百次调用时，EVALSHA 每次只传 40 字符摘要；全文 EVAL 只发生在缓存 miss 后的第一条

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增
    // 脚本类级静态定型一次：全文不变 → SHA1 摘要恒定（§6 的定型纪律，本场景的缓存主体）
    private static final RedisScript<Long> PING_ONE = RedisScript.of("""
            return 1
            """, Long.class);

    // ★ 场景五 EVALSHA 脚本缓存与 NOSCRIPT 降级链：模板 execute 内部已实现，demo 把整条链做成可观测
    @Test
    void test08() {
        String sha = PING_ONE.getSha1();                       // 脚本 SHA1 摘要（首次调用算一次并缓存）
        System.out.println("脚本 SHA1 = " + sha);
        System.out.println("SCRIPT FLUSH = " + redis.execute(conn -> conn.scriptingCommands().scriptFlush()).next().block());   // 制造"缓存空"现场（全库动作，生产慎用）
        Boolean before = redis.execute(conn -> conn.scriptingCommands().scriptExists(sha)).next().block();
        System.out.println("清缓存后缓存命中 = " + before);     // false：服务端还没有这个摘要
        Long first = redis.execute(PING_ONE, List.of()).next().block();
        System.out.println("首次执行（NOSCRIPT 降级 EVAL）返回 = " + first);
        Boolean after = redis.execute(conn -> conn.scriptingCommands().scriptExists(sha)).next().block();
        System.out.println("执行后缓存命中 = " + after);        // true：EVAL 全文顺带在服务端完成缓存
        Long second = redis.execute(PING_ONE, List.of()).next().block();
        System.out.println("二次执行（EVALSHA 直命中）返回 = " + second);
    }
```

**预期控制台输出**（实测原文——SHA1 由脚本全文唯一决定，换脚本文字则摘要随之变化）：

```
脚本 SHA1 = 48df9b519ca145c867b895f740b37bd891e887af
SCRIPT FLUSH = OK
清缓存后缓存命中 = false
首次执行（NOSCRIPT 降级 EVAL）返回 = 1
执行后缓存命中 = true
二次执行（EVALSHA 直命中）返回 = 1
```

### 10.7 场景六：Pub/Sub 不可靠边界取证与选型对照（test09）

**业务现场**：评审会上两个需求撞在一起——①"用户预算扣减"任务想走 Pub/Sub 派发；②"封禁名单刷新"通知想走 Pub/Sub 广播。反对者说"Pub/Sub 会丢消息"，支持者说"配置广播不也在用"。争论停在"感觉上能不能丢"，缺一个让 fire-and-forget **看得见**的现场。

**痛点**：§3.1 坑一/坑三讲了"不落地""返回 0"，但都是文字——没人亲眼见过"发出去的消息蒸发 + 返回值 0"长什么样，选型就永远凭感觉。

**技术落点**：§7 传令兵不变式 + §7.1 三问定档——demo 用同一频道两阶段对照直接取证：**订阅不在场 = 消息蒸发 + 送达 0；在场 = 送达 1 且收到**。选型判据不在 demo 里，在三问表（§7.1）。

**设计要点**：
1. **先取证再选型**——阶段一让"无人订阅"可见：送达 0 + `GET 频道名` null，fire-and-forget 不再是文档概念
2. **同一频道两阶段对照**——唯一变量是"订阅在场与否"，送达 0→1 的差异全部来自它
3. **判据交给三问**——丢了正在进行的请求会失败吗（预算扣减答"会"→ 离开 Pub/Sub）；断线窗口要补吗（#001 要补 → 退 04 篇 Stream 或回源对账）；要逐条确认吗（§7.1）
4. **降档不是否决**——封禁刷新这种"执法类"载荷走的是混合档：广播只做提醒刷新，**判决时回权威源查证**——广播加速感知，权威源负责正确

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增
    // ★ 场景六 不可靠边界取证：同一频道，订阅不在场 = 消息蒸发 + 送达 0；在场 = 送达 1
    @Test
    void test09() throws InterruptedException {
        String channel = "demo.redis:scn:sel:audit";
        // 阶段一：无人在场——"预算扣减"类任务如果走广播，这就是它的下场
        Long subs0 = redis.convertAndSend(channel, "预算扣减#001").block();
        String landed = redis.opsForValue().get(channel).block();   // 频道不落地（§3 test01 同款印证）
        System.out.println("无人订阅时送达 = " + subs0);
        System.out.println("消息落地 = " + landed);
        // 阶段二：订阅在场——"封禁名单刷新"类通知，这个形态就够用
        List<String> got = new CopyOnWriteArrayList<>();
        Disposable sub = redis.listenToChannel(channel)
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(got::add)
                .doOnError(e -> System.err.println("订阅断了：" + e))
                .subscribe();
        Thread.sleep(300);
        Long subs1 = redis.convertAndSend(channel, "封禁刷新#002").block();
        Thread.sleep(300);
        sub.dispose();
        System.out.println("订阅后送达 = " + subs1);
        System.out.println("在线订阅者收到 = " + got);
        System.out.println("#001 的补发入口 = " + (subs0 == 0 && landed == null
                ? "没有（fire-and-forget：要补读退 04 篇 Stream 或回源对账）"
                : "有"));
    }
```

**预期控制台输出**（实测原文）：

```
无人订阅时送达 = 0
消息落地 = null
订阅后送达 = 1
在线订阅者收到 = [封禁刷新#002]
#001 的补发入口 = 没有（fire-and-forget：要补读退 04 篇 Stream 或回源对账）
```

失败排查：`无人订阅时送达` 不为 0 → 上一次运行失败残留了未 dispose 的订阅（订阅连接还活着）；重启 Redis 或换频道名再跑。

### 10.8 场景七：TTL 纪律巡检台账——SCAN + getExpire 组合（test10）

**业务现场**：平台组每月巡检"哪些业务 key 没设 TTL"（§4 的 shell 自检版），现在要做成**程序化台账**：自动出违例清单、接告警、进调度系统定时跑。巡检对象是全库（几十万 key），绝不能在营业时间阻塞 Redis。

**痛点**：`KEYS *` 一次遍历全库，百万 key 阻塞单线程数秒（§5 禁令）；shell 自检脚本进不了调度与告警体系，跑完也没有结构化清单。

**技术落点**：§5 SCAN 渐进扫（响应式 Flux 自动翻页，游标回 0 才算扫完）+ §4 `getExpire` 三态（正 TTL=有期、`Duration.ZERO`=无 TTL、空 Mono=key 不存在）——扫描负责"找到谁"，getExpire 负责"盘问它"，合成巡检台账。

**设计要点**：
1. **先收齐再逐个查**——SCAN 的流元素在 Lettuce 事件循环线程上发出，流内嵌套 `block()` 会互等死锁（本节写作时实测挂死）；`collectList()` 收口回主线程再逐 key 查，与坑 2 是同一条纪律（不在流/回调里发阻塞命令）
2. **三态分类**——正 TTL=副本合规、`Duration.ZERO`=永生嫌疑入台账、空 Mono=巡检途中消失（SCAN 无快照语义 §5.1，属正常不告警）
3. **MATCH 收窄输出面**——省的是网络与客户端内存，服务端照旧全库遍历（§5.1 MATCH 真相）；巡检任务 count 调小给生产让路
4. **台账自身守纪律**——demo 结束删掉模拟件：巡检脚本不给库里添永生 key（纪律 1 自我适用）

```java
// src/test/java/test/test20/test/Test05.java —— 类体内新增
    // ★ 场景七 TTL 纪律巡检台账：SCAN 渐进扫全前缀 + getExpire 三态分类——程序化出"永生 key 嫌疑清单"
    @Test
    void test10() {
        redis.opsForValue().set("demo.redis:scn:audit:cache:hero", "英雄卡缓存副本（带 TTL 合规）", Duration.ofMinutes(30)).block();
        redis.opsForValue().set("demo.redis:scn:audit:truth:user-7", "违规写入的永生 key 模拟件").block();
        // 先收齐再逐个查：SCAN 流内嵌套 block() 会死锁（设计要点 1），collectList 收口后回主线程才安全
        List<String> keys = redis.scan(ScanOptions.scanOptions()
                        .match("demo.redis:scn:audit:*")       // 巡检范围：本应用业务前缀
                        .count(100)                            // 巡检任务调小让路（§5.1：提示值非硬约束）
                        .build())
                .collectList().block();
        List<String> violators = new CopyOnWriteArrayList<>();
        for (String k : keys) {
            Duration ttl = redis.getExpire(k).block();         // 主线程逐 key 盘问：§4 三态（无 TTL=ZERO、不存在=空）
            if (ttl == null) {
                System.out.println("巡检途中消失：" + k + "（SCAN 无快照语义，正常）");
            } else if (ttl.isZero()) {
                violators.add(k);                              // 无 TTL = 永生嫌疑，进台账
                System.out.println("巡检违例：" + k + "（无 TTL，永生嫌疑）");
            } else {
                System.out.println("巡检 OK-TTL：" + k + "（副本合规）");
            }
        }
        System.out.println("违例台账 = " + violators);
        redis.scan(ScanOptions.scanOptions().match("demo.redis:scn:audit:*").count(100).build())
                .flatMap(k -> redis.delete(k))                 // 台账自己不留数据（纪律 1 自我适用）
                .blockLast();
    }
```

**预期控制台输出**（实测原文；前两行的先后取决于 SCAN 批内顺序，以实测为准）：

```
巡检违例：demo.redis:scn:audit:truth:user-7（无 TTL，永生嫌疑）
巡检 OK-TTL：demo.redis:scn:audit:cache:hero（副本合规）
违例台账 = [demo.redis:scn:audit:truth:user-7]
```

> **一问自查**：场景六里"预算扣减#001"发出去的瞬间订阅端恰好重启，这条消息去了哪里？凭什么场景六的判定是"预算扣减不能走广播、封禁刷新可以走"？——消息无处可去、永久蒸发（§3.1 坑一）；分水岭是 §7.1 三问第一问："丢了，正在进行的请求会失败吗？"预算扣减答"会"→ 离开 Pub/Sub；封禁刷新答"不会"（下次登录回权威源查证兜底）→ 可留。

## 11. 回归验证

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

## 12. 合上书自测

1. Pub/Sub 的 fire-and-forget 意味着什么——订阅者断线 10 秒，这 10 秒的消息去哪了？什么场景这不可接受（→ §2）？
2. 键空间通知默认开吗？要收到 `expired` 事件需要先做什么——为什么不推荐靠它做精确定时（→ §5）？
3. `psubscribe` 的模式匹配在多订阅者广播时性能如何——`notify-keyspace-events` 的 E/Egx 类标志位怎么选（→ §4/§5）？
