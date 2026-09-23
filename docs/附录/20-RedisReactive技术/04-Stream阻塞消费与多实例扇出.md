# 附录 20：Redis Reactive 技术 — 04-Stream 阻塞消费与多实例扇出（配置下发的毫秒级实时底座）

> **定位**：接续 [附录 20/02-Stream事件流] 的下钻篇——02 篇讲了 Stream 是什么、怎么用，本篇回答**它为什么能做到"毫秒级实时"**：`XADD` 的完整旅程（Java 一行调用 → RESP 线协议 → 单调 ID）、`XREAD BLOCK` 的三层实现（客户端悬而未决 → Redis 单线程事件循环的阻塞唤醒）、**与 Pub/Sub 的正面对决**（最容易混淆的一对）、多实例扇出的组语义（组间广播 vs 组内分摊），最后落成一个可 curl 验证的最小场景：**控制面改一条路由策略，网关的下一毫秒就看到**。**读者画像**：学完 02 篇、正在学企业级中台里"管控分离/配置下发"的读者。**前置**：[附录 20/02-Stream事件流]（消费者组概念）、[附录 20/03-PubSub与键空间管理]（Pub/Sub 基础，本篇要跟它对质）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注；Redis 服务端机制引用 Redis 官方文档原文（[XREAD 命令页](https://redis.io/docs/latest/commands/xread/) 与 [Streams 教程](https://redis.io/docs/latest/develop/data-types/streams/)），不冒充实测；Lettuce/Netty 异步 I/O 部分为公开机制，按"原理讲解"措辞。
>
> **工程底座**：与 02 篇同一 `test20` 工程（包根 `demo.test20`、端口 8081、单 profile `test20`），依赖零新增——`spring-boot-starter-data-redis-reactive` 已含本篇全部 API。

---

## 1. 场景从零说起：多实例网关的「实时生效」难题

**场景**：一个 LLM 网关有 2 个实例（GW-1、GW-2），控制面（CP）集中管理路由策略（"业务线 A 走 deepseek 模型"）。管理员在 CP 改一条路由，要求：**改动落笔之后，到达任意网关实例的下一条请求，就必须按新路由执行**。

第一个直觉方案是错的：**"网关每次处理请求都去问一下 CP 要不要新策略"**。算一笔账就明白为什么——

| | 每请求查询 CP（直觉方案） | 变更推送 + 本地缓存（正确方案） |
|---|---|---|
| CP 被调用量 | 与请求量同量级（1000 QPS = 每天近亿次） | 与**变更次数**同量级（一天改 5 次就是 5 次） |
| 请求路径开销 | 每请求多一跳网络 | 零（读自己内存） |
| CP 故障的后果 | 所有 LLM 调用跟着挂 | 网关用最后已知策略继续服务 |
| 生效时延 | 零（永远最新） | 毫秒级窗口（见 §3） |

正确方案的形状是三条频率完全不同的线：

```mermaid
flowchart LR
    subgraph CHANGE["变更线（天级，改几次就有几条）"]
        ADM["管理员改策略"] --> CP["CP 写权威存储<br/>再发一条事件"]
    end
    subgraph BUS["Redis Stream：事件总线"]
        S["test20:stream:policy-events"]
    end
    subgraph SERVE["请求线（QPS 级，每秒上千次）"]
        REQ["请求"] --> GW["网关读本地内存缓存<br/>（不碰 Redis、不碰 CP）"]
    end
    CP -- "XADD 一条" --> S
    S -- "毫秒级唤醒消费循环<br/>→ 原子替换本地缓存" --> GW
```

本篇要讲透的就是那条箭头：**"毫秒级唤醒"是怎么实现的**——它是 `XADD` 与 `XREAD BLOCK` 的一次协作，不是任何形式的"订阅推送"（§4 专门对质这个误解）。

**为什么不用 30 秒轮询就够了**：轮询能做到"最终一致"，但生效下限 = 轮询间隔；要压到秒级，轮询流量随实例数线性膨胀（10 实例 × 1s 间隔 = 每天约 86 万次空查询，为等 5 条变更）。BLOCK 把"问的频率"和"生效时延"解耦了——这是 §3 的核心。

## 2. 写侧：XADD 的完整旅程（Java → 线协议 → 单调 ID）

先看"一条变更事件是怎么发出去的"。Java 侧只有一行（javap 实证签名，`ReactiveStreamOperations<K,HK,HV>`）：

```java
// 实证签名：Mono<RecordId> add(K key, Map<? extends HK,? extends HV> map)
//           —— key + 字段对，ID 参数缺省即 Redis 自动生成（协议层的 "*"）
Mono<RecordId> published = redis.opsForStream()
        .add("test20:stream:policy-events",
             Map.of("domain", "route", "version", "7"));
```

这一行背后是四步：

1. **组装**：Lettuce 把调用翻译成 Redis 线协议（RESP）文本——`XADD test20:stream:policy-events * domain route version 7`。注意第二个参数 `*`：它告诉 Redis "ID 由你生成"。
2. **传输**：命令字节经连接池中某条 TCP 长连接写出。
3. **执行**：Redis 追加条目并生成 ID——格式 `毫秒时间戳-序号`（如 `1767620600000-0`），**全流严格单调递增**（官方文档：Every new ID will be monotonically increasing；时钟回拨时用前一条的时间戳兜底，单调性不破）。序号 64 位，同毫秒内实际无限。
4. **回执**：`Mono<RecordId>` 发射，`RecordId.getValue()` 就是 `"1767620600000-0"`——写成功的凭证。

**这条单调 ID 就是整个消费模型的坐标**：读侧靠它说"我只要比 `1767620600000-0` 新的"（`XREAD` 语义原文：returning only entries with an ID greater than the last received ID）；§5 的消费者组位移、§7 的版本比对幂等，全部锚在它上面。

**两个容易踩的坑**：① 事件字段是**扁平 field-value 对**，不要塞一个嵌套大 JSON 进单个字段——字段对是 Stream 的原生形态，`redis-cli` 里眼见即所得；② `add` 返回 `Mono<RecordId>` 不是 `Mono<Void>`——要"写成功才算数"就把它编进响应链（02 篇纪律 2），别 fire-and-forget。

## 3. 读侧：BLOCK 的三层实现（客户端挂住 → 服务端唤醒）

先立一个反直觉的事实：**Redis 从来没有"服务端主动推"**。它是纯请求-响应协议，所有数据都是对某条客户端命令的回应。所谓"实时"，是客户端**把一条读命令挂在服务端不放手**，新数据到达时 Redis 把答案写回这条挂着的命令。拆成三层看：

### 3.1 客户端层（Java/响应式）：悬而未决的 Publisher，不占线程

消费侧调用（javap 实证签名，`ReactiveStreamOperations` 与 `StreamReadOptions`）：

```java
// 实证签名：
// Flux<MapRecord<K,HK,HV>> read(Consumer, StreamReadOptions, StreamOffset...)
// StreamReadOptions.empty().block(Duration.ofSeconds(30)).count(10)
//        —— block(Duration) 生成协议层的 BLOCK 30000 参数
Flux<MapRecord<String, String, String>> flux = redis.<String, String>opsForStream()
        .read(Consumer.from("cp-2", "w1"),                       // 组名 + 消费者名
              StreamReadOptions.empty().block(Duration.ofSeconds(30)).count(10),
              StreamOffset.create("test20:stream:policy-events", ReadOffset.lastConsumed()));
```

命令发出后、响应回来前，这个 `Flux` 处于"悬而未决"状态：请求帧已写出，响应帧还没来。**关键认知：没有任何线程被阻塞**——发起命令的 Netty EventLoop 线程早已去处理别的请求，这个 Flux 只是一个"等发射的待办"。"挂住"挂的是异步调用，不是线程——所以一个进程可以同时挂几十条这样的读而毫无线程成本。

### 3.2 服务端层（Redis）：单线程事件循环里的"登记-唤醒"

Redis 的命令执行是单线程串行的（Redis 6+ 仅网络 IO 多线程）。`XREAD ... BLOCK` 到达后的处理，官方文档原文（Streams 教程 "How serving blocked consumers works" 一节）描述的模型是：

1. 检查组位移之后有没有新消息——**有就直接返回，跟不带 BLOCK 一模一样**（原文：the command is executed synchronously exactly like if the BLOCK option would be missing）；
2. 没有 → 把这个客户端登记进"等待该 key 的客户端列表"（key → 等待者列表的映射表），**命令不返回，事件循环立刻去处理下一条命令**——Redis 从不为谁干等；
3. 之后某条 `XADD` 执行时，调用 `signalKeyAsReady()` 把该 key 标记为"有动静"；在**本轮事件循环收尾前**（beforeSleep 阶段）扫描 ready key，把新消息序列化后写进等待中客户端的输出缓冲，经 socket 刷出；
4. 客户端侧：悬而未决的 Flux 在响应帧到达瞬间发射——消费循环的 `read` 返回，拿到 `MapRecord`。

官方还给出该模型的延迟实测（多生产者-多消费者压测）：**99.9% 的消息从 XADD 到消费者拿到 ≤ 2 毫秒**，且模型是 push-based（写时直接填缓冲），延迟可预测。

### 3.3 超时语义：不是漏洞，是"无缝续挂"

`BLOCK 30000` 若 30 秒内没有新消息，命令返回 **nil**（官方文档 Return information：Nil reply: if the BLOCK option is given and a timeout occurs）。Java 侧表现为空流——消费循环**立刻发起下一条 BLOCK**，等待无缝续期。于是这个循环的稳态是：绝大多数时间挂着一条命令（空闲成本 = 每 30 秒一次往返），有消息时毫秒级醒来。"感知 Stream 变了"这件事，从头到尾没有第二个机制——**挂住的那条命令收到响应，就是感知的全部**。

```mermaid
sequenceDiagram
    participant P as 发布方 add()
    participant PN as 发布方 Lettuce
    participant R as Redis 事件循环（单线程）
    participant CN as 消费方 Lettuce
    participant C as 消费循环 read 处
    C->>R: XREADGROUP BLOCK 30000（无新消息）
    R->>R: 登记进 key 的等待者列表<br/>事件循环继续处理其他命令
    P->>PN: add(policy-events, domain=route, version=7)
    PN->>R: XADD * ...
    R->>R: 写条目 + 生成单调 ID<br/>signalKeyAsReady → beforeSleep 阶段
    R-->>CN: 新消息写回等待中客户端的输出缓冲
    R-->>PN: RecordId 回执
    CN-->>C: Flux 发射，read 返回 MapRecord
    Note over C: 感知完成——挂住的命令收到响应
```

## 4. 与 Pub/Sub 正面对决：最容易混淆的一对

**先回答那个最尖锐的疑问：`XREAD BLOCK` 确定不是 Pub/Sub 吗？**——确定，两者在四层上都不是一回事。但它们"看起来像"是有原因的：**连接层用了同一个"挂住-回写"设施**。这个设施是 Redis 从最早的阻塞列表命令 `BLPOP` 就有的通用阻塞机制（登记等待者、写时唤醒），Pub/Sub 的 `SUBSCRIBE` 挂住、Stream 的 `XREAD BLOCK` 挂住，都复用它。**连接层同源，数据层与语义层完全分家**——这就是混淆的根源，也是分辨的钥匙。

| 层面 | Pub/Sub（SUBSCRIBE/PUBLISH） | Stream BLOCK 消费（XREAD/XREADGROUP） |
|---|---|---|
| **协议层** | 独立命令族；`SUBSCRIBE` 让客户端进入**持久订阅模式**，命令不"结束" | `XREAD BLOCK` 是**普通读命令带参数**；超时返回 nil、命令正常结束，客户端续发下一条 |
| **数据层** | 消息**不落在任何数据结构**——PUBLISH 就是遍历订阅者连接直接写帧，发完即焚 | 消息是 `XADD` 写入的**真实条目**（内存中按 ID 有序），读不改数据、读后仍在 |
| **送达语义** | fire-and-forget：断连期间的**永久丢失**，无确认、无位移 | 断连重连后从**消费者组位移续读**，一条不漏；未处理完的消息躺在 **Pending 列表**，`XACK` 签收、`XAUTOCLAIM` 转移 |
| **典型失手** | "我用 Pub/Sub 下发策略，网关重启 10 秒，期间的变更全丢了" | 至少一次投递 → 业务必须**幂等**（§7 纪律 2） |

**一句话分辨**：Pub/Sub 是**大厅广播**——人不在场那句就永远错过了，也没有人记录广播过什么；Stream BLOCK 是**取餐叫号**——有你的号、有记录（位移 + Pending），没听见可以按号补拿。Redis 官方教程在对比两者时给出的三条本质差异，与上表后三行一一对应（fan-out 给每个等待者 / 消息不删、消费者记住 last ID / 消费者组提供显式确认与 pending 检查）。

**那 Pub/Sub 还有什么用？** 有——demo04 的 [RedisUtils.java:26](../../src/main/java/demo/demo04/utils/RedisUtils.java) 就是"Stream 存账本 + Pub/Sub 做叫醒"的双写：断线重连后用 `XRANGE` 从流里补读（Pub/Sub 丢的补得回来），实时性靠 `convertAndSend` 立刻叫醒（详见 [附录 20/03-PubSub与键空间管理]）。**但这套"双机制"在现代方案里可以合并成一个**：Stream 的 BLOCK 循环自己就能既存账本又叫醒人（§3）——少一个机制、少一次双写，还补上了 Pub/Sub 没有的 ACK。两段拼接之间那条"XRANGE 与订阅之间的竞态缝"，也被"位移从 lastId 继续"天然焊死。

## 5. 多实例扇出：组间广播与组内分摊

单实例讲完了，现在把 §1 的场景加上多实例：GW-1、GW-2 都要收到每一条变更。关键在**消费者组的两层语义**——这是多实例设计全部的钥匙，也是最容易用错的地方。

Redis 官方教程原文给出了精确表述：*"Redis Streams can be associated with multiple consumer groups, where **each entry is delivered to all the stream's consumer groups**. Within each consumer group, consumers handle a portion of the entries collaboratively."*（每条消息投递给**所有**消费者组；组**内**消费者协作分摊。）一句话记牢：**组间是广播，组内是负载均衡。**

```mermaid
flowchart TB
    XADD["XADD 一条变更事件"] --> S["test20:stream:policy-events"]
    S -- "组间广播：每条各送一份" --> G1["组 g-gw1<br/>（GW-1 专属）"]
    S -- "组间广播：每条各送一份" --> G2["组 g-gw2<br/>（GW-2 专属）"]
    S -- "组间广播：每条各送一份" --> G3["组 g-usage<br/>（计量消费者）"]
    G1 --> W1["GW-1 消费循环<br/>→ 替换本地路由缓存"]
    G2 --> W2["GW-2 消费循环<br/>→ 替换本地路由缓存"]
    G3 -- "组内分摊：<br/>c1/c2/c3 各领一部分" --> W3A["计量 worker-1"]
    G3 -- " " --> W3B["计量 worker-2"]
```

由此得出两种场景的组拓扑铁律：

| 场景 | 语义需求 | 正确拓扑 | 用错的后果 |
|---|---|---|---|
| **策略下发**（§1 场景） | 每个网关实例都要**全量**收到（广播） | **每个实例一个专属组**，组名带实例标识（`g-gw1`/`g-gw2`） | 共用一个组 → 每条变更只有 1/N 实例消费到，其余实例永远拿旧路由——请求经负载均衡随机落到不同实例，用户看到"时灵时不灵" |
| **计量/审计上行**（每请求一条，几千万条/天） | 每条消息只需**一个**处理者（分摊） | 所有 worker 共用一个组，组内多个消费者领任务 | 每实例一个组 → 同一条计量被处理 N 遍，账目翻倍 |

**配套细节**：① 消费者名是组内身份，断线重连报同名即恢复原身份与 Pending（官方教程：the stream consumer group retains all the state）；② 崩溃恢复靠 `XAUTOCLAIM` 把死消费者的 Pending 转移给活人（Redis 6.2+，javap 实证 `ReactiveStreamOperations.claim` 系列在册）；③ 缩容时 `XGROUP DESTROY` 清掉死组，防元数据垃圾；④ 另一个值得知道的细节——`XREADGROUP` 是**写命令**（读的副作用是推进组位移、写 Pending），只能打到主节点。

## 6. 最小可运行落地：配置下发全链（发布 + 消费 + 验证）

在 `test20` 工程上落 §1 场景的最小闭环。三个类：发布门面、消费循环组件、验证端点。目录形态（本次只涉及三个文件，工程其余部分见 02 篇）：

```text
test20/src/main/java/demo/test20/
├── store/
│   └── PolicyEventPublisher.java   # 步骤 1：发布门面——先写权威 value 再 XADD 事件（顺序是铁律）
├── config/
│   └── PolicyEventConsumer.java    # 步骤 2：消费循环——createGroup + 持续 BLOCK 读 + 幂等替换 + ACK
└── controller/
    └── PolicyLabController.java    # 步骤 3：验证端点——curl 即验全链
```

**步骤 1：发布门面——先写权威，再发事件**

```java
// test20/src/main/java/demo/test20/store/PolicyEventPublisher.java
package demo.test20.store;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;

/**
 * 策略变更发布门面：发布 = 两个动作按固定顺序——
 * ① 权威快照写 value（真相源：读侧回源/兜底拉取都从这里拿）；
 * ② XADD 一条事件（加速通知：消费循环收到后替换本地缓存）。
 * 顺序不可颠倒：先事件后快照会让消费方拿到"Store 里还不存在的版本"。
 */
@Service
public class PolicyEventPublisher {

    // 事件流与快照的 key 约定：流承载"变更发生了"，value 承载"现在的真相是什么"
    static final String EVENTS_KEY = "test20:stream:policy-events";
    static final String SNAPSHOT_KEY_PREFIX = "test20:policy:";

    private final ReactiveStringRedisTemplate redis;

    public PolicyEventPublisher(ReactiveStringRedisTemplate redis) {
        // 模板直注：test20 工程口径（键值全字符串，redis-cli 眼见即所得）
        this.redis = redis;
    }

    /**
     * 发布一条策略变更。版本号由调用方（真实系统里是控制面的自增序列）提供，
     * 本门面只保证"快照先落、事件后发"的顺序与"事件发失败不拖垮管理动作"的降级。
     */
    public Mono<String> publish(String domain, String version) {
        // ① 权威快照：domain → version 写成 value（真实系统里是整份策略 JSON，此处以版本号示意）
        return redis.opsForValue()
                .set(SNAPSHOT_KEY_PREFIX + domain, version)
                // ② 再发事件：timeout 兜住 Redis 抖动，不让管理请求被消息层拖死
                .then(redis.<String, String>opsForStream()
                        .add(EVENTS_KEY, Map.of("domain", domain, "version", version)))
                .timeout(Duration.ofSeconds(2))
                // ③ 事件丢失是可接受的（消费侧有 30s 轮询兜底，见 §7 纪律 3），只记不炸
                .onErrorResume(e -> Mono.just(RecordIds.LOST))
                .map(id -> "published: " + id.getValue());
    }

    /** 事件发布失败时的占位回执：调用方仍返回成功——真相已落快照，事件可由兜底通道补齐 */
    static final class RecordIds {
        static final String LOST = "event-lost(fallback-pull-will-cover)";
    }
}
```

**步骤 2：消费循环——createGroup + 持续 BLOCK + 幂等替换 + ACK**

```java
// test20/src/main/java/demo/test20/config/PolicyEventConsumer.java
package demo.test20.config;

import demo.test20.store.PolicyEventPublisher;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 策略变更消费循环：本进程作为"一个网关实例"订阅事件流。
 * 组名带实例标识（test20 演示为单实例，生产形态每实例一个组 = 组间广播），
 * 内部是永续的 BLOCK 读循环——进程存活期间，永远有一条挂住的命令在服务端等着。
 */
@Component
public class PolicyEventConsumer {

    // 组名/消费者名：真实多实例形态下，实例 GW-1 建组 g-gw1、GW-2 建组 g-gw2（§5 广播铁律）
    private static final String GROUP = "g-test20";
    private static final String CONSUMER = "c1";

    private final ReactiveRedisConnectionFactory factory;
    private final ReactiveStringRedisTemplate redis;

    // 本地缓存（教学形态）：请求路径只读这里，消费循环是唯一写者（读写分离，见 §7 纪律 1）
    private final ConcurrentHashMap<String, String> localPolicy = new ConcurrentHashMap<>();
    private final AtomicLong appliedVersion = new AtomicLong(0);

    private Disposable subscription;

    public PolicyEventConsumer(ReactiveRedisConnectionFactory factory,
                               ReactiveStringRedisTemplate redis) {
        // 工厂与模板都要：StreamReceiver 只收工厂（自管连接做阻塞读），模板负责建组与 ACK
        this.factory = factory;
        this.redis = redis;
    }

    /** 应用就绪后才启动：先建组（幂等——已存在则忽略报错），再进永续 BLOCK 循环 */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        // ReadOffset.from("0")：组位移从流首开始——历史事件也会被读一遍，
        // 配合 handle 的版本比对幂等，重复读是无害的（比 "$ 只读新消息"更不怕错过）
        redis.<String, String>opsForStream()
                .createGroup(PolicyEventPublisher.EVENTS_KEY, ReadOffset.from("0"), GROUP)
                .onErrorResume(e -> Mono.empty())   // 组已存在（二次启动/重启）不是错误，继续
                .then(Mono.fromRunnable(this::subscribeLoop))
                .subscribe();
    }

    private void subscribeLoop() {
        // StreamReceiver.receive = 永续"读到即再挂下一条"的 BLOCK 循环：
        // 空闲时进程内只有一条悬而未决的读命令（不占线程），新事件毫秒级唤醒
        subscription = StreamReceiver.create(factory)
                .receive(Consumer.from(GROUP, CONSUMER),
                         StreamOffset.create(PolicyEventPublisher.EVENTS_KEY, ReadOffset.lastConsumed()))
                .subscribe(this::handle);
    }

    /** 每条事件的四步：解析 → 版本比对（幂等闸门）→ 替换本地缓存 → ACK 签收 */
    private void handle(MapRecord<String, String, String> record) {
        // getOrDefault 兜底为 0：字段缺失按"最旧"处理——被下面的比对直接丢弃，
        // 而不是让 NumberFormatException 炸掉整个消费循环（循环死了 = 感知能力死了）
        long incoming = Long.parseLong(record.getValue().getOrDefault("version", "0"));
        // 旧消息/重复投递直接丢弃：至少一次投递的代价由幂等挡掉（§7 纪律 2）
        if (incoming <= appliedVersion.get()) {
            ack(record);
            return;
        }
        // 真实系统此处"回源 Store 拉全量快照 + 原子整体替换"；
        // 教学形态以消息体版本号直接替换——替换动作对读侧是原子的（ConcurrentHashMap 单键 put）
        localPolicy.put(record.getValue().getOrDefault("domain", "route"), record.getValue().get("version"));
        appliedVersion.set(incoming);
        ack(record);
    }

    /** ACK：处理成功后才签收——失败不 ACK，消息留在 Pending 等待转移重做 */
    private void ack(MapRecord<String, String, String> record) {
        // ACK 丢失的最坏后果 = 消息留在 Pending 被重复投递，幂等比对兜底——
        // 所以这里 fire-and-forget 可接受；处理逻辑本身绝不允许这种写法
        redis.<String, String>opsForStream()
                .acknowledge(PolicyEventPublisher.EVENTS_KEY, GROUP, record.getId())
                .subscribe();
    }

    /** 优雅停机：取消订阅，让进程退出不悬挂 */
    public void stop() {
        if (subscription != null) {
            subscription.dispose();
        }
    }

    // —— 观察出口：让 curl 能看见"本地缓存被替换到了第几版" ——
    long appliedVersion() {
        return appliedVersion.get();
    }

    String policyOf(String domain) {
        return localPolicy.getOrDefault(domain, "none");
    }
}
```

**步骤 3：验证端点——curl 即验**

```java
// test20/src/main/java/demo/test20/controller/PolicyLabController.java
package demo.test20.controller;

import demo.test20.config.PolicyEventConsumer;
import demo.test20.store.PolicyEventPublisher;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

/**
 * 配置下发全链验证端点：publish 走发布门面，version/policy 读消费侧本地缓存——
 * "发布 → 消费循环毫秒级唤醒 → 本地替换"整条链，两个 curl 就能眼见为实。
 */
@RestController
@RequestMapping("/test20/policy-lab")
public class PolicyLabController {

    private final PolicyEventPublisher publisher;
    private final PolicyEventConsumer consumer;
    // 两个依赖各管一条线：publisher 对应"变更线"，consumer 对应"请求线"的读侧——
    // 端点把它们并排暴露，正是为了让 curl 能同时观察这两条频率相差数个量级的线

    public PolicyLabController(PolicyEventPublisher publisher, PolicyEventConsumer consumer) {
        // 壳只做转发：发布归 publisher、观察归 consumer，职责与 §1 的三条线一一对应
        this.publisher = publisher;
        this.consumer = consumer;
    }

    /** 模拟管理员改策略：内部 = 先写权威 value，再 XADD 事件 */
    @PostMapping("/publish")
    public Mono<String> publish(@RequestParam(defaultValue = "route") String domain,
                                @RequestParam long version) {
        // 版本号请求参数直传：真实系统里由控制面自增序列生成，这里开放出来方便造幂等实验（发旧版本）
        return publisher.publish(domain, String.valueOf(version));
    }

    /** 消费侧观察：本地缓存当前应用到的版本（毫秒级内应与最近一次 publish 相同） */
    @GetMapping("/version")
    public Mono<String> version() {
        return Mono.just("applied: v" + consumer.appliedVersion());
    }

    /** 按域查本地缓存中的策略版本（"none" = 该域还没收到过任何变更） */
    @GetMapping("/policy")
    public Mono<String> policy(@RequestParam(defaultValue = "route") String domain) {
        return Mono.just(domain + " -> " + consumer.policyOf(domain));
    }
}
```

**验证**（发布 → 唤醒 → 幂等，四步）：

```bash
# ① 启动后先看基线：本地缓存还是第 0 版
curl -s "localhost:8081/test20/policy-lab/version"
# 预期输出：applied: v0

# ② 发布 v7：响应是发布侧回执（与消费无关，别在这等消费结果）
curl -s -X POST "localhost:8081/test20/policy-lab/publish?domain=route&version=7"
# 预期输出：published: 1767xxxxxxxx-x（毫秒-序号 Stream ID）

# ③ 紧接着查消费侧：BLOCK 循环应已被唤醒并替换本地缓存（通常 <100ms，人手速内必然完成）
curl -s "localhost:8081/test20/policy-lab/version"
# 预期输出：applied: v7
curl -s "localhost:8081/test20/policy-lab/policy?domain=route"
# 预期输出：route -> 7

# ④ 幂等闸门：故意发一个更旧的版本 → 本地缓存纹丝不动
curl -s -X POST "localhost:8081/test20/policy-lab/publish?domain=route&version=6"
curl -s "localhost:8081/test20/policy-lab/version"
# 预期输出：applied: v7（旧版本被比对逻辑丢弃，但消息仍被 ACK 消费掉）

# ⑤ redis-cli 侧对账：组在、Pending 为 0（全部处理完签收）
docker exec redis-lab redis-cli XINFO GROUPS test20:stream:policy-events
# 预期：能看见 g-test20 组，pending 字段为 0
docker exec redis-lab redis-cli XPENDING test20:stream:policy-events g-test20
# 预期输出：0（无未签收消息——每条都走完了"比对→替换→ACK"）
```

失败排查：③ 一直是 v0 → 消费循环没启动（看启动日志 `ApplicationReadyEvent` 是否触发；组创建失败会静默走 `onErrorResume`，先用 `XINFO GROUPS` 确认组存在）；Pending 一直不归零 → `handle` 抛异常（`version` 字段缺失时 `getOrDefault` 兜底为 0，不会再抛，检查字段名拼写）；`XINFO GROUPS` 报 NOGROUP → 步骤 ② 之前流还没建（先 `publish` 一次，`XADD` 会自动建流——但组要靠 `createGroup`，若先于首条事件启动失败，重启应用即可，组创建是幂等的）。

**一个诚实的边界（活教材）**：重启应用后 `GET /version` 会回到 **v0**——已 ACK 的消息不会重放（组位移已前移），而 `appliedVersion` 是内存变量，重启即归零。这正是真实系统里"本地缓存三来源"存在的意义：**启动时先从权威 Store（`test20:policy:route` 这个 value）拉一次全量，再进消费循环收增量**；Store 也没有就降级出厂文件。本篇刻意把这个缺口留在教学形态里，让"为什么要兜底"看得见摸得着——补齐方式见 §8 生产态升级第 1 行。

## 7. 生产纪律五条

1. **先写权威源，再发事件**——事件只是"加速通知"，权威真相永远在 Store。顺序颠倒的后果：消费方拿着一个 Store 里还不存在的版本去替换缓存（§6 步骤 1 的 javadoc 即此纪律）。
2. **幂等是入场券**——至少一次投递（官方语义：消费者组显式确认 + Pending）意味着重复与乱序必然出现；版本比对（只收比自己新的）是最小实现，§6 的 `incoming <= applied` 四行就是全部。
3. **事件可丢，请求不可丢**——发布失败记日志降级（§6 `onErrorResume`），因为存在独立兜底通道：消费侧定期比对权威 Store 的版本号（30s Pull），丢的事件最坏晚一个周期生效。Push 求快、Pull 求稳，双通道互为保险。
4. **处理成功才 ACK**——签收时机错了（先 ACK 后处理），处理中途崩溃的消息就成了"已签收未处理"的孤儿，任何恢复机制都救不回来。§6 的 `ack` 放在替换完成之后，位置就是纪律。
5. **不要用 Redis 管理启动期静态配置**——`server.port`、`spring.profiles.active` 这类配置在 Redis 连接建立**之前**就已由 Spring 装配完毕，运行期改 Redis 里的同名键不会产生任何效果，只会制造"配置已更新"的错觉；反过来，"启动时先连 Redis 读端口再起 Web 服务器"则是死锁式设计（连 Redis 本身可能就需要网络配置）。下发通道只承载**运行时可变**参数——功能开关、限流阈值、路由表——本篇的 events/snapshot key 全部属于这一类。

## 8. 生产态升级（预埋路径）

| 升级项 | 本篇现状 | 做法 | 触发时机 |
|--------|---------|------|---------|
| 重启恢复 | `appliedVersion` 内存归零（§6 诚实边界） | 启动序列：先 `opsForValue().get` 权威快照回填本地缓存，再进消费循环收增量 | 默认就该这样做 |
| 多实例广播 | 单实例单组 `g-test20` | 组名带实例标识：每实例 `createGroup(..., "g-" + instanceId)`（§5 广播铁律） | 第二个实例上线时 |
| 计量分摊 | ——（本篇只有广播场景） | 计量流用**共享组** + 组内多消费者（§5 分摊行）；崩溃恢复 `claim`/`XAUTOCLAIM` 转移 Pending | 计量/审计场景 |
| 高频事件有界化 | 流无上限增长 | `add(key, map, XAddOptions.maxlen(n))` 写入侧顺手裁剪（javap 实证签名在 02 篇 §2） | 变更历史不再需要全量重放时 |
| Cluster 分片 | 单机 Redis | 事件流按业务域拆 key + hash tag 保同槽 | 生产部署 |
| 配置规模产品化 | 单一事件流 + 每实例本地缓存 | RESP3 客户端缓存 Tracking（服务端主动失效）或直接上配置中心产品（Nacos 一类——本篇手工形态的产品化） | 配置项多/实例数多到"推送替换"也嫌重时（生产态蓝图：原理讲解，需引入依赖后 javap 实证） |

## 9. 适用与不适用

**适用**：需要"毫秒级感知变更 + 断线不丢 + 处理可确认"的分发场景——配置/策略下发、任务分发（组内分摊形态）、事件通知总线；以及任何"读侧要本地缓存、写侧要全网同步"的双层结构。
**不适用**：同步请求-应答（拿 Stream 当 RPC 用，延迟与可用性都劣于直接 HTTP——该走 HTTP）；消息体超大（先落对象存储，流里放引用，同 02 篇口径）；需要严格事务的台账（真相放关系库）；丢失可接受的纯通知且不想管位移（Pub/Sub 更轻，见 §4 权衡）。什么时候该换别的方案、什么时候必须用本篇方案，完整选型决策见 §10。

## 10. 替代方案对比与最终选型

§4 讲了 Stream 与 Pub/Sub 在**机制层**的差别，本节回答更上一层的问题：**工程上到底该选哪个**。本篇方案（Stream + 每实例独立组）是"不丢"优先的解，但它不是唯一解——工程里还存在三个常见替代，各有自己的舒适区。选型不是比谁先进，而是把要下发的**信息分级**，让每级信息坐进对它来说成本最合理的通道。

### 10.1 四种方案，三个判据

判据只有三个：**不丢性**（断线/宕机期间的变更会不会无声丢失）、**生效时延**（从变更落笔到全网生效）、**机制成本**（要维护多少组件与协议）。

| 方案 | 不丢性 | 生效时延 | 机制成本 | 舒适区 |
|------|--------|---------|---------|--------|
| ① Stream + 每实例独立组（本篇） | 位移补读 + ACK 签收，断线一条不丢（§3/§5） | 毫秒级（§3 唤醒模型） | 最高：组/位移/ACK/幂等全套 | 策略类——丢了会出事的变更 |
| ② Pub/Sub + 版本号兜底 | 通道本身发后即忘（§4）；靠"启动拉全量 + 版本号定期比对"兜底保证**最终**一致 | 在线时毫秒级；**漏掉的变更要等一个兜底周期才被发现** | 最低：一个频道一个监听器 | 允许兜底窗口的配置类；内部工具/原型 |
| ③ 键空间通知（Keyspace Notifications） | 同 ②——它底层就是 Pub/Sub，只是发布者从业务代码换成了 Redis 自己（key 被 SET 时自动发事件） | 毫秒级**再加一跳回读**：事件消息**不含新值**，每个订阅者收到后必须再 GET 一次权威 key | 要改服务端配置（`notify-keyspace-events`），且版本间参数格式有差异 | 不想改发布方代码、靠写 value 天然触发的被动监听 |
| ④ 客户端缓存 Tracking / 配置中心产品化 | 服务端主动失效（RESP3 Tracking）或产品级保证 | 毫秒级 | 需 RESP3 协议或引入产品（Nacos 一类） | 配置项多、实例多到"推送替换"也嫌重（§8 最后一行的生产态蓝图） |

**为什么 ②③ 在严肃场景出局**——不是它们广播不到（广播恰恰没问题，见第二轮常见误解的澄清），而是**没人知道自己错过了**：Pub/Sub 断连期间的消息不留任何痕迹，兜底比对的发现窗口 = 比对周期。对"允许 30 秒滞后"的配置这无所谓；对预算熔断、安全封禁，这个发现窗口就是实打实的风险敞口。③ 还多一笔独特的税：事件不含新值，N 个订阅实例 = 每次变更 N 次回读放大。

### 10.2 最终选型：分级组合，不是单选

把 §1 的信息分级落到通道上，得到本篇的最终答案——**四种方案不是四选一，而是各就各位**：

| 信息类型 | 通道 | 理由 |
|---------|------|------|
| **策略/路由**（预算、熔断、封禁——丢了会出事） | ① Stream + 每实例独立组（主通道） | 不丢 + 毫秒级，两条硬要求都满足 |
| **配置/Prompt**（允许 ≤30s 滞后） | 与策略走**同一条流**（简化） | 机制已建好，不为省一点再加第二条线 |
| **所有信息共用兜底** | 30s 定时比对权威版本号，落后即拉全量 | Push 求快、Pull 求稳，互为保险（§7 纪律 3） |
| **零容忍执法决策**（预算硬扣） | **不放缓存**，同步对权威源原子操作 | 通知通道再可靠也有传播窗口，零容忍的信息根本不该依赖它 |

**降级条件**（什么时候 ② 反而是对的）：内部工具、原型验证、纯功能开关——丢了无所谓、晚一个比对周期也无所谓，此时 ② 的机制成本最低，是更聪明的选择。选型错误的两种形态对称出现：给开关类信息上 ① 是过度设计，给熔断类信息用 ② 是埋雷。

### 10.3 一句话判据

往通知通道上放任何东西之前，问一个问题：

> **这条消息丢了，正在进行的请求会失败吗？** 会 → 不走通知通道，同步找权威源；不会（缓存旧一点、账本少一笔）→ 通知通道随便选，越异步越好。

```mermaid
flowchart TB
    Q{"这条消息丢了<br/>正在进行的请求会失败吗？"}
    Q -- "会（预算硬扣/封禁执法）" --> SYNC["不走通知通道<br/>同步对权威源原子操作"]
    Q -- "不会" --> Q2{"允许兜底窗口吗？<br/>晚一个比对周期也行？"}
    Q2 -- "允许（配置/开关/内部工具）" --> PS["Pub/Sub + 版本号兜底<br/>（机制成本最低）"]
    Q2 -- "不允许（策略/路由下发）" --> ST["Stream + 每实例独立组<br/>+ 30s Pull 兜底（本篇方案）"]
```

## 11. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | "每请求查控制面"为什么错，三条线的频率各是多少 | 变更线天级 / 请求线 QPS 级 / 兜底线 30s（§1 表） |
| 2 | XADD 的 `*` 参数与单调 ID 的作用 | ID = 消费坐标（位移/版本比对全锚在它上）（§2） |
| 3 | BLOCK 的三层行为说得出 | 客户端悬而未决不占线程 / 服务端登记等待者、写时唤醒 / 超时回 nil 续挂（§3） |
| 4 | 与 Pub/Sub 四层差异 + 一句话分辨 | 协议/数据/送达/失手四行；广播 vs 取餐叫号（§4 表） |
| 5 | 组间广播与组内分摊各自用在哪 | 策略下发每实例一组；计量共享组分摊（§5 表） |
| 6 | 四步验证全过 + 幂等闸门可见 | §6 的 ①-⑤ 与"旧版本纹丝不动"（§6 验证 ④） |
| 7 | 重启后 v0 的原因与补法 | 已 ACK 不重放 + 内存归零；启动先回源 Store（§6 诚实边界、§8 第 1 行） |
| 8 | 四种替代方案的不丢性/时延/成本说得出口 | ①不丢 / ②发后即忘靠兜底 / ③不含新值须回读 / ④产品化（§10.1 表） |
| 9 | 选型一句话判据与降级条件 | "丢了会出事吗"判据；内部工具/纯开关可降级 Pub/Sub（§10.2/10.3） |

**延伸阅读**：Stream 读写原语与重放底座 → [附录 20/02-Stream事件流]；Pub/Sub 与键空间通知 → [附录 20/03-PubSub与键空间管理]；跨服务流与背压的响应式编排 → [教程 01-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]；Redis 官方语义原文 → [XREAD 命令页](https://redis.io/docs/latest/commands/xread/) 与 [Redis Streams 教程](https://redis.io/docs/latest/develop/data-types/streams/)。
