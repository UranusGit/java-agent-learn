# 教程 06-RedisReactive技术：Redis Reactive 技术 — 04-Stream事件流与消费者组

> **定位**：Redis **Stream** 全套——为什么"重放"需要它、写读裁剪三组原语、事件留底与断线重放的最小落地、消费者组的至少一次投递语义（组间广播/组内分摊）、**无组直读（XREAD BLOCK）**的实时消费、**配置下发完整闭环**（策略快照 + 双写 + 回源收敛）、BLOCK 阻塞消费为什么是"毫秒级"、以及与 Pub/Sub 的正面对决。合并了旧版"02-Stream事件流"与"04-阻塞消费与多实例扇出"两篇。 **前置**：[00-总览与环境搭建]、[02-五种数据类型操作]。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注；Redis 服务端机制引官方文档原文（[XREAD 命令页](https://redis.io/docs/latest/commands/xread/)、[Streams 教程](https://redis.io/docs/latest/develop/data-types/streams/)），不冒充实测。
> **demo**：新建 `test`（test01-test08）。


## 1. 从零说起：为什么"重放"需要一个专门的队列结构

**场景**：一轮对话是一串事件（开始 → 逐帧内容 → 结束），推给前端。前端网络一抖断线 30 秒——**断线期间的帧去哪了**？三个候选：

| 结构 | 断线补发 | 一票否决项 |
|------|---------|-----------|
| 内存 List | 要自己记账 + 进程重启全丢 | 无单调 ID、无落地 |
| Pub/Sub | ❌ 即发即失，断线期间消息永久丢失 | 广播场景一票否决 |
| **Stream** | ✓ 落地日志流 + **ID 天然单调** + 区间读原生支持 | ——本篇主角 |

**Stream 的本体（一句话）**：一个 key 之下按 **ID 严格单调**排列的条目序列；每个 entry = **一个 ID + 一组 field-value 对**（Hash 形态）。ID 由 Redis 自动生成，格式 `毫秒时间戳-序号`（如 `1767620600000-0`），同毫秒内用序号保证**全序严格递增**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph K["key：test20:stream:chat:s-1（一个会话一条流）"]
        direction TB
        E1["entry 1767620600000-0<br/>type=round, content=start"]
        E2["entry 1767620600001-0<br/>type=token, content=你好"]
        E3["entry 1767620600002-0<br/>type=round, content=end"]
        E1 -->|"ID 严格递增<br/>（毫秒-序号，Redis 保证）"| E2 --> E3
    end
    W["XADD 追加<br/>只进队尾"] --> E3
    R1["XRANGE 正序区间读<br/>（重放/追赶）"] -.-> K
    R2["XREVRANGE 倒序读<br/>（取最新一条）"] -.-> K
    T["XTRIM / MAXLEN / TTL<br/>有界回收"] -.-> K
```

**"天然单调"就是重放的全部秘密**："把断点之后补给我" = 一次区间读；"处理到哪了" = 最新一条的 ID。不需要自己发明游标。

## 2. 写：XADD 的完整旅程（Java → 线协议 → 单调 ID）

javap 实证签名（`ReactiveStreamOperations<K,HK,HV>`）：

```java
// 实证签名：
// Mono<RecordId> add(K key, Map<HK,HV> map)                     // 最常用：key + 字段对，ID 自动生成
// Mono<RecordId> add(MapRecord<K,HK,HV> record)                 // 带记录对象（可自定义 ID）
// Mono<RecordId> add(K key, Map<HK,HV> map, XAddOptions opts)   // 带选项
// Flux<RecordId> add(K key, Publisher<Map<HK,HV>>)              // 批量：上游逐条 XADD
// XAddOptions（javap 实证）：
// maxlen(long)                  —— 便捷形态（4.1.0 内部即 TrimOptions.maxLen(n)），默认【精确】裁剪
// trim(TrimOptions)             —— 正路：TrimOptions.maxLen(n).approximate() = MAXLEN ~ n（近似裁剪）
// makeNoStream()                —— key 不存在时不建流
// approximateTrimming(boolean)  —— 【@Deprecated since 4.0】只切近似/精确开关、不定策略，勿用（见下坑点）
```

一行 `add` 背后是四步：① **组装**——Lettuce 翻译成 RESP 线协议 `XADD <key> * field value...`，第二个参数 `*` 告诉 Redis "ID 由你生成"；② **传输**——命令字节经 TCP 长连接写出；③ **执行**——Redis 追加条目并生成 `毫秒-序号` ID，**全流严格单调**（官方文档：Every new ID will be monotonically increasing；时钟回拨时用前一条的时间戳兜底）；④ **回执**——`Mono<RecordId>` 发射，`getValue()` 就是写成功的凭证。

**两个关键认知**：① 返回 `Mono<RecordId>` **不是 `Mono<Void>`**——你靠它编链"**写成功才通知下游**"（事件先落流，再推给前端）；② **保序责任在调用方**——"逐事件写流"若用 `flatMap` 并发订阅，写入顺序就乱；保序用 `concatMap`（§9 纪律）。另外事件字段是**扁平 field-value 对**，不要塞嵌套大 JSON 进单个字段——字段对是 Stream 原生形态，`redis-cli` 眼见即所得。

### 2.1 写入侧裁剪：TrimOptions 与 ~ 的懒惰语义

流"落地可重放"的代价是**内存自己管**——Redis 对条目没有任何 entry 级过期（TTL 只能整 key），你不裁它就只增不减。裁剪 API 在 spring-data-redis 4.x 已全面迁到 `TrimOptions`（javap 实证）：

```java
// 实证签名（RedisStreamCommands，4.1.0）：
// XAddOptions.trim(TrimOptions)                            // 推荐入口：裁剪策略 + 开关一体
// TrimOptions.maxLen(long) / TrimOptions.minId(RecordId)   // 策略：按条数裁 / 按"起点 ID 之前"裁
//          .approximate() / .exact()                       // 开关：~ 宁多勿少懒裁 / = 逐条精裁
//          .limit(long) / .deletionPolicy(...)             // 另有裁剪步长与删除策略（进阶，用到再 javap）
// 已废弃：XAddOptions.approximateTrimming(boolean) —— @Deprecated(since = "4.0")，javadoc 理由：
// "callers must specify a concrete trim strategy (MAXLEN or MINID) via TrimOptions;
//  do not use this method to only toggle approximate/exact"
```

生产形态——test01 的 `add` 换成带选项的三参形态，写入顺手把流裁到约 1 万条：

```java
// src/test/java/test/test20/test/Test04.java —— test01 的 add 换成三参形态
import org.springframework.data.redis.connection.RedisStreamCommands;   // ★ TrimOptions 是它的嵌套类

RecordId id = redis.<String, String>opsForStream()
        .add(KEY, Map.of("type", e[0], "content", e[1]),
             // maxLen(10000) 定策略，approximate() 开 ~：按节点粒度懒裁，写入侧近乎 O(1)
             RedisStreamCommands.XAddOptions.trim(
                     RedisStreamCommands.TrimOptions.maxLen(10000).approximate()))
        .block();
```

**一个实测过的坑（Redis 8.8.0 活体案例）**：拿 `maxLen(1).approximate()` 连写 8 条——`XLEN = 8`、`XINFO STREAM` 显示 `max-deleted-entry-id = 0-0`（**一次都没裁**）、`radix-tree-keys = 1`（8 条全住在同一个节点）。机理：`~` 是"按节点粒度批量裁、允许结果略超上限"的懒惰语义（官方口径），上限 1 远小于一个节点的容量时，"删整节点 = 裁过头"永不成立——它**正确地**一条不裁。由此两条纪律：**验证裁剪用 `exact()`**（XLEN 精确等于上限，立刻见效）；**生产用 `approximate()` + 远大于节点容量的业务值**（几千几万），节点粒度的锯齿相对可忽略。上限写 1 是实验设计错误，不是 API 失效。

**有界化工具箱**（防"只增不减"的完整手段）：① 写入侧 `maxLen/minId`（首选，上面）；② 独立 `trim(key, maxlen)`（§3 已实证，写入方不配合时）；③ **会话流整 key 过期/归档删除**——"一个会话一条流"的流粒度 = 生命周期粒度，会话死流死，"只增不减"真正威胁的是全局一条的长命流（配置事件、审计流水）；④ 大消息外移（§10）。收尾记住**可重放窗口**：裁剪只删数据、不动组状态——位移指向已裁区间的落后消费者读不到那些条目，可重放 ≠ 永远可重放，窗口就是你的 maxlen/时间窗。低频流算笔账就安心：配置事件流 `maxLen(10000)` 的内存上界只有几百 KB。

## 3. 读：XRANGE / XREVRANGE 与元信息

```java
// 实证签名：
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>)            // 正序区间读
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>, Limit)     // 带 count 上限
// Flux<MapRecord<K,HK,HV>> reverseRange(K key, Range<String>)     // 倒序（最新在前）
// Mono<Long> size(K key)                // XLEN 条目数（头部记长度，O(1)，对账可放心高频调）
// Mono<XInfoStream> info(K key)         // XINFO STREAM 诊断
// Mono<Long> trim(K key, long maxlen)   // XTRIM 裁剪
// Mono<Long> delete(K key, RecordId...) // XDEL（打删除标记，内存回收靠 trim/TTL）

// Range：org.springframework.data.domain.Range —— unbounded() 全量 / just(id) 精确起点（含起点！）
// Limit：org.springframework.data.redis.connection.Limit —— Limit.limit().count(n)
// MapRecord 实证：implements Record<K, Map<HK,HV>> —— getId() 拿 RecordId、getValue() 拿字段对
```

**两个语义要点**：① 区间参数是 **Stream ID 坐标**（`"0"` 到 `"+"` 全量，也可传精确 ID）——量大后"断点之后"传精确起点直扫，不全量过滤；② `reverseRange + next()` 是"取最新一条"惯用句式。

## 4. 动手：事件留底与断线重放

最小闭环三动作：**写**（每个事件先落流）→ **补发**（断线重连按游标区间读）→ **坐标**（最新 ID 初始化游标）。真实系统里事件由 record + `JsonMapper`（Boot 4.1 自动装配 `tools.jackson.databind.json.JsonMapper`）序列化；学习态用 `Map.of` 造事件，不影响机制演示。

```java
// src/test/java/test/test20/test/Test04.java
package test.test20.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import java.util.List;
import java.util.Map;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test04 {
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;   // StreamReceiver 只收工厂：自管连接做阻塞读（test05）

    public Test04(ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.redis = redis;
        this.factory = factory;
    }

    private static final String KEY = "test20:stream:chat:s-1";   // 一个会话一条流：流粒度 = 重放粒度

    // ★ 写：XADD——ID 自动生成，返回 RecordId 回执（"已写入"的凭证，不是 Void）
    @Test
    void test01() {
        for (String[] e : new String[][]{{"round", "start"}, {"token", "你好"}, {"round", "end"}}) {
            RecordId id = redis.<String, String>opsForStream()
                    .add(KEY, Map.of("type", e[0], "content", e[1])).block();
            System.out.println("写入回执 ID = " + id.getValue());   // 形如 1767xxxxxxxx-0（毫秒-序号，严格递增）
        }
    }

    // ★ 读：全量回放 + 断点补发——"把断点之后补给我" = 一次区间读
    @Test
    void test02() {
        System.out.println("—— 全量回放（新设备首次进入）——");
        redis.<String, String>opsForStream().range(KEY, Range.unbounded())
                .doOnNext(r -> System.out.println(r.getId().getValue() + " " + r.getValue()))
                .blockLast();
        // 断点补发：游标 = 前端"最后收到的 ID"。演示现场取第二条当游标
        List<MapRecord<String, String, String>> all = redis.<String, String>opsForStream()
                .range(KEY, Range.unbounded()).collectList().block();
        String cursor = all.get(1).getId().getValue();
        System.out.println("—— Range.just(" + cursor + ") 之后的补发 ——");
        redis.<String, String>opsForStream().range(KEY, Range.just(cursor))
                .doOnNext(r -> System.out.println(r.getId().getValue() + " " + r.getValue()))
                .blockLast();
        // 注意：just 是【含起点】区间——第二条会再出现一次。业务要"严格大于"时，
        // 传下一条的 ID（append 返回的 RecordId 逐帧记下来）或在业务侧过滤
    }

    // ★ 元信息：最新 ID（重连游标初始化）+ XLEN 对账
    @Test
    void test03() {
        String latest = redis.<String, String>opsForStream()
                .reverseRange(KEY, Range.unbounded())   // 倒序：最新在前
                .next()                                  // 取第一条即最新——"取最新一条"惯用句式
                .map(r -> r.getId().getValue())
                .defaultIfEmpty("")                      // 空流显式接住：key 不存在不报错，返回空 Mono
                .block();
        Long len = redis.<String, String>opsForStream().size(KEY).block();   // XLEN：与 redis-cli 同源对账
        System.out.println("最新 ID = " + latest + "，流长度 = " + len);
    }
}
```

**验证**：依次跑 test01 → test02 → test03。test01 预期三行递增 ID；test02 预期全量三帧 + 补发两帧（游标含起点，活体演示这个坑）；test03 预期 `最新 ID = <第三条>`、`流长度 = 3`。对账：`docker exec redis redis-cli -a root XLEN test20:stream:chat:s-1`。**重启应用再跑 test02/test03——结果不变**（真相在 Redis 不在 JVM，这就是"重启可重放"）。

失败排查：补发把游标那条也回了 → `Range.just` 含起点（代码内注释的处理法）；`latest` 空 → 流没数据（先跑 test01）；写入乱序 → 真实事件链上用了 `flatMap` 并发 add（§9 纪律 1）。

## 5. 消费者组：至少一次投递（组间广播，组内分摊）

**Stream 与 List 的分水岭是消费者组（Consumer Group）**：消息投给组内某消费者后进 **pending 列表（PEL）**，`XACK` 确认才算消费完成；消费者宕机，pending 消息可 `XAUTOCLAIM` 转移。这是"**至少一次投递 + 显式确认**"，代价是业务必须幂等。

```mermaid
stateDiagram-v2
    [*] --> in_stream : XADD（新事件落流）
    in_stream --> delivered : XREADGROUP<br/>（组内某消费者领取）
    delivered --> acked : XACK（业务处理成功）
    acked --> [*]
    delivered --> claimed : 消费者宕机/超时<br/>XAUTOCLAIM 转移
    claimed --> delivered : 新消费者重新处理
    note right of delivered
        卡在 delivered 的 = pending
        至少一次投递 → 业务必须幂等
    end note
```

**多实例的两层语义**（官方教程原文：each entry is delivered to **all the stream's consumer groups**; within each consumer group, consumers handle a portion of the entries collaboratively）——一句话记牢：**组间是广播，组内是负载均衡**。

| 场景 | 语义需求 | 正确拓扑 | 用错的后果 |
|---|---|---|---|
| **配置/策略下发** | 每个实例都要**全量**收到（广播） | **每个实例一个专属组**（组名带实例标识 `g-gw1`/`g-gw2`） | 共用一个组 → 每条变更只有 1/N 实例消费到——"时灵时不灵" |
| **计量/审计上行** | 每条消息只需**一个**处理者（分摊） | 所有 worker **共用一个组**，组内多消费者领任务 | 每实例一个组 → 同一条被处理 N 遍，账目翻倍 |

**配套细节**：① 消费者名是组内身份，断线重连报同名即恢复原身份与 Pending（官方：the stream consumer group retains all the state）；② 崩溃恢复靠 `XAUTOCLAIM` 把死消费者的 Pending 转移（Redis 6.2+，`claim` 系列在 `ReactiveStreamOperations` 在册）；③ 缩容 `XGROUP DESTROY` 清死组（`destroyGroup`）；④ `XREADGROUP` 是**写命令**（副作用是推进组位移、写 Pending），只能打到主节点。

**SSE 重放场景刻意不用消费者组**：每帧"写成功就推给当前连接"，重放走 XRANGE 按坐标补——没有"消费确认"的业务语义，引入 PEL 只添复杂度。**需要它的时刻**：任务分发（多 worker 领任务、失败重投）。

javap 实证的组 API 全套（`ReactiveStreamOperations`）：`createGroup(K, ReadOffset, String)` / `read(Consumer, StreamReadOptions, StreamOffset...)` / `acknowledge(K, String, RecordId...)` / `pending(K, String, Range, long)` / `claim(...)` / `destroyGroup(K, String)`。

**组名与消费者名的稳定性（两个名字都禁止随机）**：组位移与 PEL 都**挂在组上**——每次重启随机换组名，等于每次都是一个失忆的新组，三个后果：① 未 ACK 的消息成**死账**（躺在旧组 PEL，`XAUTOCLAIM` 是组内操作，别的组永远够不到）；② **僵尸组堆积**（旧组不会自动消失，`XINFO GROUPS` 一次重启多一行，需显式 `destroyGroup` 清理）；③ **位移丢失**（新组用 `from("0")` 建组 = 全量重放靠幂等硬挡；用 `$` = 停机期间的变更全部跳过）。正解：组名 = 前缀 + **实例固有标识**（hostname / K8s POD_NAME / 配置编号，如 `g-${HOSTNAME}`）——**稳定且互不相同**，重启同名续读、旧账能继续还。分摊拓扑的消费者名同理：各实例 `c-<实例标识>`——全实例报同一个消费者名会共享一个 PEL 视角，无法按实例定位死账、`XAUTOCLAIM` 也转移不出去。

### 5.1 新手第一坑三则（每坑给复现与观察证据）

三个坑共享同一个根源：**把消费组当成"全自动的队列服务"，低估了它留给你的三份责任**——签收（ACK）、游标（读哪个 ID）、容量（裁剪）。类比：消费组把消息递到你手上，像餐厅把菜端到桌边——但**要不要签收、从哪桌继续上菜、桌面多大**都得你自己管，不管就出下面三件事。服务端行为均引官方命令页口径（本机无 Redis 服务未实跑；每条观察命令都给出，有 Redis 时可逐条复现）。

**坑一：消费组不 ACK，消息永远挂在 PEL——重启即"重放风暴"**

PEL（Pending Entries List，"已投递未签收"台账）是消费组的账本：`XREADGROUP` 每投递一条就记账，`XACK` 才销账。忘了 ACK，账永远挂着，两个失败面会**交替出现**：

- **吞消息面**：重启后消费者报同名、用 `>`（`ReadOffset.lastConsumed()`）继续读——`>` 只投"从未投递给组内任何消费者"的新消息，PEL 里的旧账对 `>` **不可见**。消息没丢（Redis 记着账），业务却永远不会再处理它。
- **重放风暴面**：有人发现"消息被吞"，改成启动时从 `0` 读一遍历史"补漏"——于是每次重启把整本未销账重放一遍，幂等没做好的下游被同一条消息打 N 遍；PEL 越积越多，风暴越来越大。

复现与观察（redis-cli 口径；delivery-count 语义见官方 [XREADGROUP](https://redis.io/docs/latest/commands/xreadgroup/) 页）：

```
XADD s * k v                                  # 造 3 条
XREADGROUP GROUP g c1 COUNT 10 STREAMS s >    # 读出 3 条，故意不 ACK
XPENDING s g                                  # → count=3：三条 idle 持续增长、delivery-count=1
XREADGROUP GROUP g c1 STREAMS s >             # "重启"后再读 → 0 条（吞消息面：PEL 对 > 不可见）
XREADGROUP GROUP g c1 STREAMS s 0             # → 3 条全回来（重放面），且 XPENDING 里
                                              #   delivery-count 变 2——历史读也计一次投递
```

破法一句话：**PEL 是台账不是缓存**——`>` 取新、定期查账销账（判据与节奏见 §5.2）；**处理成功才 ACK**（§9 生产五条 4）。

**坑二：`>` 与 `0` 的语义混淆——同一个 ID 参数位置，两种语境两套含义**

`XREAD` 与 `XREADGROUP` 共用 ID 参数位置，但语义表完全不同——"换个调用方式就翻车"的高发地：

| ID 参数 | 组语境（XREADGROUP） | 非组语境（XREAD） |
|---|---|---|
| `>`（`ReadOffset.lastConsumed()`） | 只投**从未投递给组内任何消费者**的新消息 | **非法**——服务端拒绝（§6.1 末一致性核对：spring-data-redis 两条路径，一条归一一条透传） |
| `0` / 具体 ID（`ReadOffset.from("0")`） | 只回**该消费者自己名下** pending 的历史——不含组内其他消费者的、不含已 ACK 的 | 从该 ID 起的**全部条目**区间读（§4 断线重放的正路） |
| `$`（`ReadOffset.latest()`） | 无此用法 | 只收**BLOCK 挂上之后**新写入的消息 |

两个高频误用都源于这张表没记牢：① 拿"某消费者读 `0`"当"组级重放开关"——它只回**自己名下**的未销账，别的消费者名下的死账永远轮不到；② 把组语境的 `0` 当成 `XREAD` 的"从头翻流水账"——范围悄悄缩水成"我的未签收"，历史条目一条都翻不出来。

**坑三：MAXLEN 不设，Stream 无界增长**

`XADD` 默认**不裁剪**（官方 [Streams 教程](https://redis.io/docs/latest/develop/data-types/streams/)口径：maxlen 是可选参数，不给就只增不减）——"事件留底"的默认形态是**永续膨胀**，SSE 帧流这类高频写入场景尤其危险。观察证据（§2.1 已演示裁剪 API 的活体行为，这里补"不裁会怎样"的对账命令）：

```
XLEN test20:stream:chat:s-1          # 只增不减的计数器——每写一条 +1
MEMORY USAGE test20:stream:chat:s-1  # 内存占用随 XLEN 线性上涨
XINFO STREAM test20:stream:chat:s-1  # length 看条目数、radix-tree-keys 看结构规模
```

裁剪正路（`XAddOptions.trim(TrimOptions.maxLen(n).approximate())`）§2.1 已全量展开，此处只补一条判据：**流的生命周期要在建流时决定**——"一个会话一条流"靠整 key 过期兜底（§2.1 工具箱③），"全局一条的长命流"必须写入侧 maxLen 滚动窗口，二选一；两个都不设 = 坑三本人。

（三坑自查：它们的共同预防动作是什么？——建流即定容量、投递即定 ACK 责任、写读参数前先问 `>`/`0`/`$` 此刻在哪条语境。）

### 5.2 深水：PEL 积压的治理（认领死消费者消息的判据与节奏）

消费组上了生产，PEL 就需要一个**回收循环**：监控积压 → 按判据认领死账 → 毒消息止损。先给监控与认领的 API 真身（javap 实证，`ReactiveStreamOperations` 4.1.0）：

```java
// 实证签名（ReactiveStreamOperations）：
// Mono<PendingMessagesSummary> pending(K key, String group)                       // XPENDING key group 概要
// Mono<PendingMessages> pending(K key, String group, Range<?>, long count)        // 逐条明细
// Flux<MapRecord<K,HK,HV>> claim(K, String group, String newOwner, Duration minIdle, RecordId...)  // XCLAIM
// Summary 实证：getTotalPendingMessages() / getPendingMessagesPerConsumer()（Map<消费者名,条数>）
//               / minMessageId()·maxMessageId()（未签收账目的时间跨度——积压有多"老"一眼可见）
// PendingMessage 实证（明细行）：getConsumerName() / getElapsedTimeSinceLastDelivery() / getTotalDeliveryCount()
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["低频定时（如每 30s）<br/>pending(key, group) 概要"] --> B{"积压超阈值？<br/>或某消费者条数异常？"}
    B -->|否| A
    B -->|是| C["拉明细 pending(key, group, Range, count)"]
    C --> D{"逐条判据"}
    D -->|"idle 达 min-idle<br/>且投递次数未达上限"| E["claim 认领 → 原处理管道<br/>（幂等闸门已就位）"]
    D -->|"投递次数达上限<br/>（毒消息：怎么执行都失败）"| F["停投：告警 + 死信留证"]
    D -->|"其余（账还新鲜）"| A
```

**认领判据（两个字段合订，缺一误伤）**：`getElapsedTimeSinceLastDelivery() ≥ min-idle`（多久没动静——超过阈值说明领它的消费者大概率死了）＋ `getTotalDeliveryCount()`（已被投递几次——超过上限的**毒消息**（poison message，怎么执行都失败的消息）转告警/死信，不再无脑重投）。只看 idle 会把"慢但活着"的消费者手里的消息抢走，只看次数会让真死账永远够不到上限——两个一起看。

**认领节奏**：治理循环是**低频定时任务**，不是每条消息的伴随动作；min-idle 要显著大于正常处理耗时（如正常处理 1s、min-idle 给 60s），一轮认领量用 `pending(..., count)` 限流，认领到的消息进**原处理管道**——幂等闸门（§9 生产五条 2）必须先就位，因为原消费者可能只是慢、并未死，同一消息会被处理两次。

> ★ 一致性核对（实证来源：`jar tf spring-data-redis-4.1.0.jar | grep -i autoclaim` = **0 处**；`LettuceReactiveStreamCommands` 源码 `xClaim` 调 Lettuce `cmd.xclaim` = **XCLAIM** 命令）：Redis 服务端的 **XAUTOCLAIM**（6.2+，SCAN 式扫 PEL、min-idle 过滤、游标回传可迭代到底，7.0 起回执第三段是"已被裁剪条目"的 ID 清单——官方 [XAUTOCLAIM](https://redis.io/docs/latest/commands/xautoclaim/) 页）在本版 spring-data-redis **没有对应 API**。上文 §5 的"`claim` 系列在 `ReactiveStreamOperations` 在册"应读作：`claim(...)` 映射的是 **XCLAIM**——它不会自己找死账，要你**指名道姓**（目标消费者 + 具体 RecordId 列表）。本版的两步走配方：
>
> ```java
> // 步骤① 查账：拉本组 pending 明细（= XPENDING key group - + 100）
> PendingMessages pm = redis.<String, String>opsForStream()
>         .pending(KEY, GROUP, Range.unbounded(), 100).block();
> // 步骤② 过滤 + 认领（= XCLAIM）：idle 超阈值且未超毒消息上限的，转给回收消费者
> List<RecordId> stale = pm.stream()
>         .filter(m -> m.getElapsedTimeSinceLastDelivery().compareTo(Duration.ofSeconds(60)) >= 0)
>         .filter(m -> m.getTotalDeliveryCount() < 5)
>         .map(PendingMessage::getId).toList();
> if (!stale.isEmpty()) {
>     redis.<String, String>opsForStream()
>             .claim(KEY, GROUP, "c-reaper", Duration.ofSeconds(60),
>                    stale.toArray(RecordId[]::new))
>             .subscribe(this::handle);   // 认领即转投原处理管道——XCLAIM 默认递增投递计数
> }
> ```
>
> 两步走的代价：查与认领之间 PEL 可能已变化（非原子）；XAUTOCLAIM 一步原子且带游标，但本版 API 未覆盖——学习态两步走足够，要一等公民方案需经模板之外的原生连接执行服务端命令，或跟进 spring-data-redis 新版本（引入前先 javap 核对该版是否已新增 autoclaim 入口）。

类比收束：XPENDING + XCLAIM 两步走是**人工对账后点名划拨**，XAUTOCLAIM 是**外卖超时自动转单**——前者每一步可见可控，后者一次往返全自动；本版 Java 工具箱只有前者，但判据（idle + 次数合订）与节奏（低频定时）两种方案通用。

### 5.3 分工对照：Stream 消费者组 vs Kafka 消费组（什么时候 Stream 够用，什么时候上 Kafka）

两套消费组**概念同构**——组内分摊、组间广播、进度（位移）持久化——但四个工程维度上不是一个量级（Kafka 侧详见 [教程 07-Kafka事件骨干/02-消费者与消费组 §2/§3/§4]，此处只对照不展开）：

| 维度 | Redis Stream 消费者组 | Kafka 消费组 |
|---|---|---|
| **位移模型** | 组位移 = 服务端记录的"已投递到哪"（last-delivered-id）+ PEL 未销账；重放 = `from("0")` 建组或逐 ID `XCLAIM` | 每分区一个 offset，提交进 `__consumer_offsets` 内部主题；重放 = 位移重置/`seek()`（07/02 §10） |
| **再平衡** | **没有再平衡协议**——没有分区归属，谁挂 BLOCK 谁领；扩缩容零协调，也没有"全组暂停"的代价（代价是没有弹性编排的能力） | 分区-消费者绑定由 broker 协调，扩缩容触发再平衡（07/02 §4：从全体罢工到增量协作） |
| **持久化与容量** | 内存数据结构，容量靠 MAXLEN/TTL——重放窗口受内存预算约束 | 磁盘日志段 + 副本，保留按时间/大小（天级到永久），重放窗口以磁盘计 |
| **运维成本** | 零新增组件（Redis 已在栈内）；组治理 = XPENDING/XINFO 几条命令 | 独立集群：broker、分区规划、副本与容量运维（07 夹全篇） |

选型判据一句话：**重放窗口内存装得下、投递语义简单（分摊或广播二选一）、不想新增组件 → Stream 够用**（配置下发、会话事件留底、轻量任务分发）；**事件量到磁盘级、要多种消费形态各留长窗口、依赖再平衡做弹性扩缩、或事件本身就是业务主数据不能随内存蒸发 → 上 Kafka**。两者是量级关系不是替代关系——Agent 事件骨干的完整 Kafka 形态 → [教程 07-Kafka事件骨干/09-Spring集成与Agent事件驱动落地]。比消费组更轻的一档（连确认都不要的纯通知）回看 §8 一句话判据与岗位分工：[教程 06-RedisReactive技术/05-PubSub与键空间管理] §9。

> **§5 一问自查**：重启后消费者用 `>` 读到 0 条，消息去哪了？（→ §5.1 坑一：PEL 台账未销、`>` 不可见；查账销账按 §5.2 判据与节奏走两步走配方。）

## 6. 动手：组消费三步 + BLOCK 的"挂住-唤醒"

```java
// src/test/java/test/test20/test/Test04.java —— 类体内新增
import org.springframework.data.redis.connection.stream.StreamReadOptions;   // ★ 新增 import
import reactor.core.Disposable;                                              // ★ 新增 import：test05/test06 订阅收尾
import java.util.concurrent.atomic.AtomicLong;

    // ★ 消费者组：建组 → 组内读（推进位移、进 Pending）→ ACK 签收
    @Test
    void test04() {
        String group = "g-demo";
        // 建组：ReadOffset.from("0") = 组位移从流首，历史消息也收；组已存在报 BUSYGROUP——幂等忽略
        redis.<String, String>opsForStream()
                .createGroup(KEY, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty())
                .block();
        // 组内读：count(10) 一次最多取 10 条；ReadOffset.lastConsumed = 从"组已消费到的位置"继续
        List<MapRecord<String, String, String>> batch = redis.<String, String>opsForStream()
                .read(Consumer.from(group, "c1"),
                      StreamReadOptions.empty().count(10),
                      StreamOffset.create(KEY, ReadOffset.lastConsumed()))
                .collectList().block();
        for (MapRecord<String, String, String> r : batch) {
            System.out.println("消费并签收 " + r.getId().getValue());
            redis.<String, String>opsForStream().acknowledge(KEY, group, r.getId()).block();  // 处理成功才 ACK
        }
        System.out.println("本次组消费 " + batch.size() + " 条；再跑一次本方法：0 条——"
                + "位移在组上，已 ACK 的不重放（对比 test02 的 range 全量）");
    }

    // ★ BLOCK 的"挂住-唤醒"：先挂一条 BLOCK 读，1 秒后 XADD——看它立即醒来（非轮询）
    @Test
    void test05() throws InterruptedException {
        String key = "test20:stream:block-demo";
        String group = "g-block";
        redis.<String, String>opsForStream()
                .createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty()).block();
        // StreamReceiver = 永续"读到即再挂下一条"的循环；它自管专属连接——
        // 千万别用 opsForStream().read(BLOCK) 做这件事：BLOCK 会卡死 Lettuce 共享连接上的其他命令（15 篇伏笔）
        Flux<MapRecord<String, String, String>> flux = StreamReceiver.create(factory)
                .receive(Consumer.from(group, "c1"),
                         StreamOffset.create(key, ReadOffset.lastConsumed()));
        Disposable sub = flux.doOnNext(r -> System.out.println("BLOCK 读醒来：" + r.getId().getValue()))
                .subscribe();
        Thread.sleep(500);                        // 让 BLOCK 命令先在服务端挂上（悬而未决）
        long t0 = System.currentTimeMillis();
        redis.<String, String>opsForStream().add(key, Map.of("ping", "1")).block();   // XADD：服务端写时唤醒
        Thread.sleep(300);                        // 等消费回调打印
        sub.dispose();                            // 学习态收尾：取消订阅（生产形态见下）
        System.out.println("从 XADD 到醒来的墙钟 ≈ " + (System.currentTimeMillis() - t0)
                + " ms（含 300ms 人为等待）——感知就是'挂住的命令收到响应'，没有第二个机制");
    }
```

**验证**：跑 test04 预期"消费并签收"三行 + 最后一句"再跑一次：0 条"（**再真跑一次验证它**——位移在组上，这就是"已 ACK 不重放"的活体证据）；跑 test05 预期先 `BLOCK 读醒来：...` 再 `墙钟 ≈ 800 ms（含人为等待）`——真正的服务端唤醒是毫秒级（官方多生产者-多消费者压测：**99.9% 的消息从 XADD 到消费者拿到 ≤ 2 毫秒**）。对账：`docker exec redis redis-cli -a root XINFO GROUPS <key>` 能看到组与位移。

**生产形态组件（讲解代码，学习态不必落盘）**——把 test05 的一次性读扩成永续循环，补上幂等与兜底：

```java
// src/test/java/test/test20/config/PolicyEventConsumer.java（生产形态讲解：永续循环 + 幂等 + ACK + 启动回源）
package test.test20.config;

import org.springframework.boot.context.event.ApplicationReadyEvent;      // ★ 以下 import 略举关键
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/** 变更事件消费循环：进程即"一个实例"，组名带实例标识（多实例广播铁律：每实例一个组）。 */
@Component
public class PolicyEventConsumer {

    private static final String KEY = "test20:stream:policy-events";
    private static final String GROUP = "g-test20";      // 生产多实例：g- + 实例 ID，组间广播
    private static final String CONSUMER = "c1";         // 组内身份：重启报同名即恢复 Pending

    private final ReactiveRedisConnectionFactory factory;
    private final ReactiveStringRedisTemplate redis;
    private final AtomicLong appliedVersion = new AtomicLong(0);   // 幂等闸门的比对坐标

    public PolicyEventConsumer(ReactiveRedisConnectionFactory factory, ReactiveStringRedisTemplate redis) {
        this.factory = factory;   // 工厂给 StreamReceiver（自管连接做 BLOCK），模板管建组与 ACK
        this.redis = redis;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        // 启动回源（防"重启归零"）：先从权威快照拉一次全量，再进循环收增量——已 ACK 的消息不会重放
        redis.opsForValue().get("test20:policy:route")
                .doOnNext(v -> appliedVersion.set(Long.parseLong(v)))
                .then(redis.<String, String>opsForStream()
                        // 建组幂等：二次启动组已存在，BUSYGROUP 忽略即可
                        .createGroup(KEY, ReadOffset.from("0"), GROUP))
                .onErrorResume(e -> Mono.empty())
                .then(Mono.fromRunnable(this::loop))
                .subscribe();
    }

    private void loop() {
        Disposable d = StreamReceiver.create(factory)
                .receive(Consumer.from(GROUP, CONSUMER),
                         StreamOffset.create(KEY, ReadOffset.lastConsumed()))
                .subscribe(this::handle);
        Runtime.getRuntime().addShutdownHook(new Thread(d::dispose));   // 优雅停机：取消订阅
    }

    /** 每条事件四步：解析 → 版本比对（幂等闸门）→ 替换本地缓存 → ACK 签收。 */
    private void handle(MapRecord<String, String, String> record) {
        // getOrDefault 兜底为 0：字段缺失按"最旧"丢弃，而不是让异常炸掉整个消费循环（循环死 = 感知死）
        long incoming = Long.parseLong(record.getValue().getOrDefault("version", "0"));
        if (incoming <= appliedVersion.get()) {   // 旧消息/重复投递：至少一次投递的代价由幂等挡掉
            ack(record);
            return;
        }
        appliedVersion.set(incoming);             // 真实系统此处：回源 Store 拉全量快照，原子整体替换本地缓存
        ack(record);                              // 位置就是纪律：替换完成才签收（先 ACK 后处理 = 孤儿消息）
    }

    private void ack(MapRecord<String, String, String> record) {
        redis.<String, String>opsForStream().acknowledge(KEY, GROUP, record.getId()).subscribe();
    }
}
```

**一个诚实的边界（活教材）**：如果组件只做"内存版本号"而不做启动回源，重启后一切归零——已 ACK 的消息不会重放（组位移已前移），内存变量重启即丢。这正是上面 `start()` 里"**先回源权威快照、再进循环收增量**"存在的意义：权威在 Store（value），Stream 只承载变更事件；Push 求快、Pull 求稳，双通道互为保险。

### 6.1 无组直读：不用消费者的实时收新数据

BLOCK 挂住-唤醒**不是组的专利**。无 Consumer 的两个重载（javap 实证）走 `XREAD` 直读，同样支持 BLOCK：

```java
// 实证签名（ReactiveStreamOperations，4.1.0）：
// Flux<MapRecord<K,HK,HV>> read(StreamReadOptions, StreamOffset<K>...)   // 无 Consumer：XREAD 直读，可带 block
// 实证签名（StreamReceiver）：
// Flux<V> receive(StreamOffset<K>)                                       // 无 Consumer：XREAD 版永续循环
// Flux<V> receiveAutoAck(Consumer, StreamOffset<K>)                      // 组读但读了即 ACK——要位移不要 PEL 的中间形态
```

直读与组读的分水岭：**XREAD 是纯旁观者**——不建组、不推进位移、不写 PEL。两个直接后果：

- **多实例广播天然成立**：N 个实例各挂各的 BLOCK 读，每条新消息**每个实例都被独立唤醒、都拿到全量**——不需要"每实例一个组"的拓扑配置（组的组内互斥在广播场景反而是要绕开的东西）。
- **组的两样东西要自己管**：位移（服务端持久化）→ 你内存里的 `lastId` 游标；PEL（未确认记账）→ 没有了。实例重启游标归零，三种初始化策略：
  1. `ReadOffset.from("0")`——从流首全量重放，幂等挡重复；
  2. `ReadOffset.lastConsumed()`（非组语境 = `$`，只收挂上之后的新消息）+ **启动回源**——停机期间的变更靠回源权威 Store 补（上面组件 `start()` 的思想原样适用）；
  3. 游标持久化到 DB/Redis——最重，一般用不上。

对照实验——test05 的直读版：

```java
// src/test/java/test/test20/test/Test04.java —— 类体内新增
    // ★ 非组直读：无 Consumer 的 receive = XREAD 版挂住-唤醒——无建组、无 ACK、旁观者广播
    @Test
    void test06() throws InterruptedException {
        String key = "test20:stream:direct-demo";
        Disposable sub = StreamReceiver.create(factory)
                .receive(StreamOffset.create(key, ReadOffset.from("0")))   // 无 Consumer 重载：直读，从流首收
                .doOnNext(r -> System.out.println("直读醒来：" + r.getId().getValue()))
                .subscribe();
        Thread.sleep(500);                        // 等直读在服务端挂上（悬而未决）
        redis.<String, String>opsForStream().add(key, Map.of("ping", "1")).block();
        Thread.sleep(300);
        sub.dispose();                            // 学习态收尾
        System.out.println("与 test05 的组版表现一致——挂住-唤醒在连接层，组只管记账");
    }
```

**选型判据**：

| | 无组直读（XREAD BLOCK） | 每实例专属组（XREADGROUP） |
|---|---|---|
| 停机期间的变更 | 会跳过 → **必须配启动回源** | 组位移在服务端，续读不漏 |
| 处理失败 | 无重投 → 靠幂等 + 回源自愈 | PEL + XAUTOCLAIM 自动转移 |
| 拓扑管理 | 零配置 | 建组 / BUSYGROUP / 僵尸组清理 |
| 适用判据 | **可回源、可幂等**（配置下发、缓存失效） | **不可丢、必须有人接**（任务分发） |

一句话：配置下发这类"可回源 + 可幂等"场景，无组直读 + 启动回源完全成立（连接层最简，没有组生命周期负担）；任务分发那种"处理失败必须有人接"的才必须上组。**热流吞吐细节**：`StreamReadOptions.empty().block(d).count(n)` 一次批量取 n 条再续挂，写入密集时减少往返。**连接纪律与 test05 相同**：永续消费必须 `StreamReceiver`（自管专属连接）——一次性 `read(BLOCK)` 卡 Lettuce 共享连接（15 篇展开），只用于学习态单步。

> ★ 一致性核对（实证来源：spring-data-redis 4.1.0 sources——`ReadOffset.lastConsumed()` 的真实值是 `">"`、`latest()` 是 `"$"`、`from(id)` 是字面值；`ReadOffsetStrategy.LastConsumed.getFirst`：**无 Consumer 时归一为 `ReadOffset.latest()`**、后续轮次退化为"上一条消息 ID"；`LettuceReactiveStreamCommands.doRead`：无 Consumer 走 `cmd.xread(...)` 且 `toStreamOffsets` **原样透传** offset 字符串）：上面策略表里"`ReadOffset.lastConsumed()`（非组语境 = `$`）"这句要精确化——它只对 **StreamReceiver 路径**成立（test08 恰好走这条路，`ReadOffsetStrategy` 内部把 `>` 归一成 `$`，所以代码正确）。**`opsForStream().read(...)` 直读路径没有这层归一化**：`>` 会原样发给服务端，XREAD 收到 `>` 直接报错（`>` 是组语境专用 ID，官方 XREADGROUP 页口径）。非组 BLOCK 直读要"只收挂上之后的新消息"，请用 **`ReadOffset.latest()`（`$`）**；`lastConsumed()` 留给组语境。三个工厂 × 两条路径，共六格，写读参数前先对格。

### 6.2 综合闭环：配置下发（策略快照 + 双写 + 回源收敛）

前面把"读流"的三条路都走通了（range 旁观 / 组消费 / 直读），本节把一个完整的生产场景从头搭到尾：**控制面改一笔策略（路由/配额/开关），所有数据面实例毫秒级收敛到最新版**——§6 组件的消费侧加上本节的发布侧，就是 Agent 中台管控分离的最小模型。

**策略怎么组织：一份快照 + 单调版本号。** 三类配置的组织核心是**一个 record 承载整份快照，序列化成单个 value**——§6 组件里 `get("test20:policy:route")` 那个 value 的真身就是它：

```java
// src/test/java/test/test20/test/Test04.java —— 类体内新增
    /** 一份"当前生效策略"快照：三类配置同框，version 单调递增（record 即契约，内嵌 private 不跨包）。 */
    private record PolicySnapshot(
            long version,
            Map<String, String> routes,      // 路由：业务线 -> 模型标识
            Map<String, Long> quotas,        // 配额：租户 -> 每日调用上限（设定值）
            Map<String, Boolean> switches    // 开关：功能名 -> 开/关
    ) {}
```

三个决策各有为什么：① **整份快照、整体替换**——改一个开关也是"version+1、发布整份新快照"，消费方整体原子替换本地缓存，**永不出现"路由是新的、开关是旧的"半新半旧中间态**（按字段 patch，两次写之间崩溃就留下混合态）；② **version 内嵌快照**——回源一次 GET 拿到"全量 + 版本"，没有"GET 配置 + GET 版本"的对齐问题；③ **变更历史不进这个 key**——`test20:policy:current` 永远只有"现在生效什么"，历史审计归数据库（§10 强事务台账口径），Stream 只跑轻信号。两个边界辨析：**配额**在配置里是"额度设定值"（tenant-a → 1000），运行时逐次扣减是另一条线（02 篇 increment 台账、09 篇限流——设定与扣减两套结构两个岗位）；**三类同框**是因为它们同属"控制面下发给数据面的策略集"，变更节奏一致、消费方同一套收敛逻辑。序列化用 Boot 4.1 自动装配的 `JsonMapper`（§4 开场口径：禁手写 JSON，record + JsonMapper），测试类构造器追加注入 `private final JsonMapper jsonMapper;`。

**发布方：双写——value 的修改不会通知任何人。** `SET` 改掉一个 value，Redis 改完就完（§7"从来没有服务端主动推"对 value 同样成立）——所以发布方必须在同一业务动作里写两笔，顺序不能反（§9 生产纪律 1）：

```java
// src/test/java/test/test20/test/Test04.java —— 类体内新增
import static org.springframework.data.redis.connection.RedisStreamCommands.TrimOptions;   // ★ 新增 import
import static org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;   // ★ 新增 import

    private static final String POLICY_KEY = "test20:policy:current";           // 权威：永远只有最新一份快照
    private static final String POLICY_STREAM = "test20:stream:policy-events";  // 事件：只跑轻信号 version

    // ★ 控制面发布：改策略 = 版本+1 → 先写权威（SET 整份覆盖）→ 后发事件（轻信号 + 写入侧裁剪）
    @Test
    void test07() throws Exception {
        PolicySnapshot v1 = new PolicySnapshot(1,
                Map.of("da", "deepseek-chat", "cs", "qwen-max"),
                Map.of("tenant-a", 1000L),
                Map.of("llm-fallback", true));
        // 只改一个开关，但仍然"整份"发布——整体原子替换是这套组织方式的灵魂
        PolicySnapshot v2 = new PolicySnapshot(2, v1.routes(), v1.quotas(), Map.of("llm-fallback", false));

        for (PolicySnapshot p : List.of(v1, v2)) {
            // ① 先权威：回源方一次 GET 拿到"最新全量 + 版本"，不依赖事件流
            redis.opsForValue().set(POLICY_KEY, jsonMapper.writeValueAsString(p)).block();
            // ② 后事件：载荷只有 version（数据在权威里）；写入侧顺手裁剪（§2.1 正路形态）——旧事件滚出窗口
            redis.<String, String>opsForStream()
                    .add(POLICY_STREAM, Map.of("version", String.valueOf(p.version())),
                            XAddOptions.trim(TrimOptions.maxLen(10000).approximate()))
                    .block();
            System.out.println("已发布 v" + p.version());
        }
    }
```

事件载荷刻意**只带 version（轻信号）**：数据本体在权威 value 里，事件只当"叫醒"——事件可丢可裁，顶多延迟到回源收敛；把全量配置压进事件 = 制造第二份真相，两份真相必然漂移。

**实例侧：回源收敛闭环（回源 → 收增量 → 比对 → 替换）。** 消费路线用 §6.1 的无组直读（可回源可幂等场景的正选）：

```java
// src/test/java/test/test20/test/Test04.java —— 类体内新增
import tools.jackson.databind.json.JsonMapper;                        // ★ 新增 import（构造器注入，Boot 自动装配）
import java.util.concurrent.atomic.AtomicReference;                   // ★ 新增 import

    // ★ 实例侧收敛：回源拿最新 → 挂 BLOCK 收增量 → 版本比对 → 整体替换 → 旧版拒绝
    @Test
    void test08() throws InterruptedException {
        AtomicLong appliedVersion = new AtomicLong(0);                    // 已应用到的版本（幂等闸门坐标）
        AtomicReference<PolicySnapshot> local = new AtomicReference<>();  // 本地策略缓存（lambda 内改，用引用容器）

        // ① 启动回源：GET 权威——一次往返拿到最新终态，历史事件一条不用重放
        PolicySnapshot latest = jsonMapper.readValue(
                redis.opsForValue().get(POLICY_KEY).block(), PolicySnapshot.class);
        local.set(latest);
        appliedVersion.set(latest.version());
        System.out.println("回源完成：本地 = v" + appliedVersion.get()
                + "，开关 llm-fallback = " + local.get().switches().get("llm-fallback"));

        // ② 无组直读（§6.1）：从"现在"开始只收新事件——XREAD 旁观者，多实例各挂各的互不干扰
        Disposable sub = StreamReceiver.create(factory)
                .receive(StreamOffset.create(POLICY_STREAM, ReadOffset.lastConsumed()))
                .subscribe(event -> {
                    long incoming = Long.parseLong(event.getValue().getOrDefault("version", "0"));
                    if (incoming <= appliedVersion.get()) {   // 旧版/重复投递：幂等闸门拒绝
                        System.out.println("事件 v" + incoming + " ≤ 本地 v" + appliedVersion.get() + "，跳过");
                        return;
                    }
                    // 事件只是"版本变了"的叫醒——应用前回源拉权威全量，整体替换（Push 告知、Pull 取数）
                    PolicySnapshot p = jsonMapper.readValue(
                            redis.opsForValue().get(POLICY_KEY).block(), PolicySnapshot.class);
                    local.set(p);
                    appliedVersion.set(p.version());
                    System.out.println("已应用 v" + p.version() + "，开关 llm-fallback = "
                            + p.switches().get("llm-fallback"));
                });
        Thread.sleep(500);   // 等 BLOCK 在服务端挂上（悬而未决）

        // ③ 控制面再发 v3 + 故意补发旧版 v2（模拟乱序/重复投递）——看"新版被应用、旧版被拒"
        PolicySnapshot v3 = new PolicySnapshot(3, latest.routes(), latest.quotas(), Map.of("llm-fallback", true));
        redis.opsForValue().set(POLICY_KEY, jsonMapper.writeValueAsString(v3)).block();
        redis.<String, String>opsForStream().add(POLICY_STREAM, Map.of("version", "3")).block();
        redis.<String, String>opsForStream().add(POLICY_STREAM, Map.of("version", "2")).block();
        Thread.sleep(500);   // 等消费回调打印
        sub.dispose();       // 学习态收尾
    }
```

**验证**：先跑 test07 再跑 test08，预期输出：

```
已发布 v1
已发布 v2
——
回源完成：本地 = v2，开关 llm-fallback = false
已应用 v3，开关 llm-fallback = true
事件 v2 ≤ 本地 v3，跳过
```

三行输出三个知识点：回源拿到的是**最新终态**（不是从 v1 重放）；新事件**应用前回源取数**（事件只当叫醒——Push 告知、Pull 取数）；旧版事件被**幂等闸门拒绝**（至少一次投递的重复由版本比对挡掉）。失败排查：回源显示 v3 而非 v2 → 已跑过一遍 test08（权威被 v3 覆盖），再跑时回源 v3、后续事件全部"跳过"——不是错，恰是幂等闸门第二次上岗；收不到事件 → 发布早于 BLOCK 挂上（加大 sleep）；`readValue` 报错 → record 字段类型与写入不一致（quotas 写成 int 而非 Long）。

**版本越堆越多怎么办：分账。** 三样东西只有一样在堆积：配置本体（权威 value）**永不堆积**——每次变更覆盖式 SET，永远只有最新一份；版本号只是递增的 long 计数器；真正堆积的是事件条目——§2.1 的写入侧裁剪收口（滚动窗口），裁掉旧事件不影响正确性：消费方实时收实时应用，重放窗口只服务"短暂落后"，落后的极限兜底是回源不是重放。**重启恢复 = 回源，不是重放**：test08 第 ① 步 GET 已把终态拿在手上，第 ② 步游标从"现在"起——历史事件无论"还在"还是"被裁了"，对正确性零影响。技术上可从头重放（`from("0")` + 幂等挡），但全面劣于回源：贵（流越长越慢 vs 一次往返拿终态）、脆（依赖流没被裁）、绕（逐条应用 N 版终点一样）。全量重放只属于"事件即真相、没有权威快照"的场景（审计回放/事件溯源）。

**通知 vs 状态复制：本篇与 05 篇的分水岭概念。** 通知（notification）只传"有事"这个事实，丢了由回源兜底；状态复制（state replication）要求本地状态逐条追平权威，必须落地通道。配置下发是状态复制，正统形态是三件套（Pub/Sub 只是可选的第四件加速）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    CP["控制面<br/>改路由/配额/开关"] -->|"① 权威先落地<br/>SET 整份快照"| Store["Store（权威 value）<br/>唯一真相源·只存最新"]
    CP -->|"② Stream 发轻信号<br/>Push 求快"| DP["数据面各实例<br/>BLOCK 收增量 + 幂等替换"]
    DP -.->|"③ 启动回源/版本比对<br/>Pull 求稳（兜底）"| Store
    CP -.->|"④ 可选：Pub/Sub 叫醒<br/>只加速感知·可丢"| DP
```

一句话判据（可迁移到一切通道选型）：**这条消息丢了，正在进行的请求会失败吗？** 会（状态复制：配置必须收敛、预算硬扣、封禁执法）→ 落地通道 + 回源兜底；不会（纯通知：缓存失效、有事喊一嗓子）→ Pub/Sub 随便选，越异步越好。05 篇 §1"配置广播是 Pub/Sub 甜区"的隐含前提正是"丢了有旧配置顶着 + 重启会重读"——满足即是合法的纯通知档；管控分离的正统答案是本节三件套（Pub/Sub 的岗位分工 → [教程 06-RedisReactive技术/05-PubSub与键空间管理] §9）。

## 7. BLOCK 为什么是"毫秒级"（机制小节）

先立一个反直觉的事实：**Redis 从来没有"服务端主动推"**——纯请求-响应协议，所有数据都是对某条命令的回应。所谓"实时"，是客户端**把一条读命令挂在服务端不放手**，新数据到达时 Redis 把答案写回这条挂着的命令。三层拆开：

1. **客户端层**：`StreamReadOptions.empty().block(Duration.ofSeconds(30))` 生成协议层 `BLOCK 30000` 参数。命令发出后 Flux 处于"悬而未决"状态——**没有任何线程被阻塞**（发起命令的 EventLoop 早已去处理别的请求），所以一个进程可以同时挂几十条读而零线程成本。
2. **服务端层**（官方文档 "How serving blocked consumers works" 模型）：有新消息就直接返回（与不带 BLOCK 一样）；没有就把客户端登记进"等待该 key 的列表"，**命令不返回、事件循环继续处理下一条命令**；之后某条 `XADD` 执行时 `signalKeyAsReady()` 标记 key，在本轮循环收尾前（beforeSleep 阶段）把新消息写进等待者输出缓冲刷出。
3. **超时语义**：`BLOCK 30000` 到期无消息返回 **nil**（空流）——消费循环立刻发起下一条 BLOCK，**无缝续挂**。稳态：空闲成本 = 每 30 秒一次往返，有消息毫秒级醒来。

```mermaid
sequenceDiagram
    participant P as 发布方 add()
    participant R as Redis 事件循环（单线程）
    participant C as 消费循环（StreamReceiver）
    C->>R: XREADGROUP BLOCK 30000（无新消息）
    R->>R: 登记进 key 的等待者列表<br/>事件循环继续处理其他命令
    P->>R: XADD * ...（写条目 + 单调 ID）
    R->>R: signalKeyAsReady → beforeSleep 阶段
    R-->>C: 新消息写回等待中客户端的输出缓冲
    C->>C: Flux 发射，handle 执行
    Note over C: 感知完成——挂住的命令收到响应
```

## 8. 与 Pub/Sub 的分界（最容易混淆的一对）

**`XREAD BLOCK` 确定不是 Pub/Sub 吗？**——确定。但它们"看起来像"有原因：**连接层用了同一个"挂住-回写"设施**（Redis 从 `BLPOP` 就有的通用阻塞机制：登记等待者、写时唤醒）。**连接层同源，数据层与语义层完全分家**——这是混淆的根源，也是分辨的钥匙。

| 层面 | Pub/Sub（SUBSCRIBE/PUBLISH） | Stream BLOCK 消费 |
|---|---|---|
| **协议层** | `SUBSCRIBE` 进入**持久订阅模式**，命令不"结束" | `XREAD BLOCK` 是**普通读命令带参数**；超时回 nil、命令正常结束、续发下一条 |
| **数据层** | 消息**不落在任何数据结构**——PUBLISH 遍历订阅者连接直接写帧，发完即焚 | 消息是 `XADD` 写入的**真实条目**，读不改数据、读后仍在 |
| **送达语义** | fire-and-forget：断连期间**永久丢失**，无确认、无位移 | 断线重连从**组位移续读**一条不漏；未确认消息躺在 Pending，`XACK` 签收、`XAUTOCLAIM` 转移 |
| **典型失手** | "用 Pub/Sub 下发策略，实例重启 10 秒，期间的变更全丢了" | 至少一次投递 → 业务必须**幂等**（§6 组件） |

**一句话分辨**：Pub/Sub 是**大厅广播**——人不在场那句就永远错过，也没人记录广播过什么；Stream BLOCK 是**取餐叫号**——有你的号、有记录（位移 + Pending），没听见可以按号补拿。

**往通知通道上放东西前的一句话判据**：**这条消息丢了，正在进行的请求会失败吗？** 会（预算硬扣/封禁执法）→ 不走通知通道，同步找权威源；不会 → 通知通道随便选，越异步越好。Pub/Sub 的正确岗位：丢失可接受的纯通知（05 篇展开用法）。

## 9. 纪律合辑（响应式三条 + 生产五条）

**响应式三条（Stream 场景特有）**：
1. **保序用 `concatMap` 不用 `flatMap`**——"落流 → 推前端"必须按序，`flatMap` 并发订阅会乱序。
2. **不旁路订阅**——`doOnNext(x -> add(...).subscribe())` 是 fire-and-forget：写失败你不知道。"写成功才算数"就把 Mono **编进链**；只有"失败不影响主流程"才允许独立 `.subscribe()` 且带 `doOnError`。
3. **空流显式接住**——对不存在的 key，`range/reverseRange` 返回**空 Flux**（不报错）：用 `defaultIfEmpty` 把"没建过流"翻译成明确语义。

**生产五条（变更分发场景）**：
1. **先写权威源，再发事件**——事件只是"加速通知"，权威真相永远在 Store；顺序颠倒 = 消费方拿到 Store 里不存在的版本。
2. **幂等是入场券**——至少一次投递意味着重复与乱序必然出现；版本比对（只收比自己新的）是最小实现。
3. **事件可丢，请求不可丢**——发布失败记日志降级，因为消费侧有定期比对权威版本的 Pull 兜底；Push 求快、Pull 求稳。
4. **处理成功才 ACK**——先 ACK 后处理 = 处理中途崩溃的消息成"已签收未处理"的孤儿，任何恢复机制都救不回。
5. **不要用 Redis 管理启动期静态配置**——`server.port` 这类配置在 Redis 连接建立**之前**就装配完了，改 Redis 同名键毫无效果；"启动时先读 Redis 再起服务"是死锁式设计。下发通道只承载**运行时可变**参数（开关/阈值/路由表）。

## 10. 适用与不适用

**适用**：事件/日志的追加写 + 按位置重放（SSE 断线补发、审计流水、增量同步）；需要"毫秒级感知变更 + 断线不丢 + 可确认"的分发场景（配置下发、任务分发、事件总线）。
**不适用**：按任意字段过滤的查询（Stream 只有时间序——用数据库）；即发即失广播（Pub/Sub 更轻）；强事务台账（真相放关系库）；单条 MB 级大消息（先落对象存储，流里放引用）。

**生产态提示**：流长控内存用写入侧裁剪 `XAddOptions.trim(TrimOptions.maxLen(n).approximate())`（§2.1 正路形态，阈值给业务级数值——`~` 对小阈值失灵）；重放游标（RecordId 字符串）由调用方持久化；Cluster 部署时流 key 用 hash tag `{sessionId}` 保同槽。

## 11. 在 Spring AI Agent 系统里的落点

本篇是 Agent 系统两件大事的地基：**对话事件留底与断线重放**——SSE 逐帧推送的每一帧先落流，前端断线按游标补发（写成功才推 = `append` 编链）；**配置/策略毫秒级生效**——Agent 中台的管控分离里，控制面改路由/配额，各网关实例靠"每实例独立组 + BLOCK 循环 + 幂等替换"实时收敛（完整架构 → [项目 05-对话机器人平台]；SSE 推送形态 → [教程 03-WebFlux与响应式编程]系列）。

> **名词澄清（javap 复核，防误读）**：上句的 `append` 是本夹**旧版 demo 的门面方法名**（见篇末核对表"ChatEventStream 三动作 append/replayAfter/latestId"），**不是 SDK 方法**——`ReactiveStreamOperations` 上没有 append，写流入口就是 `add(...)` 全家（§2 实证的 7 个重载）。另注意 `ReactiveValueOperations.append(K, String)` 是另一回事：String 的 APPEND 尾部追加命令（02 篇规格表），与 Stream 无关、勿混。

## 12. 企业级应用场景

> **本节做什么**：前文把 Stream 的写读裁剪三组原语、消费者组与 PEL 治理、BLOCK 挂住-唤醒、配置下发闭环逐层讲透了；本节把这些机制装进行业现场——每家公司在做什么、卡在哪里、靠本篇哪个机制接住、demo 跑起来控制台长什么样。与 §10「适用与不适用」的分工：那边是**选型判断题**（该不该用 Stream），本节是**行业现场题**（落在哪个现场、怎么用才对）——读完应该能对着任何一条业务流水线说出"哪一段该归 Stream 管"。
>
> **demo 口径（本节八条 `@Test` 全适用）**：方法 = 本篇文档内 `Test04` 类体追加 `test09`-`test16`（方法号接续既有 test01-test08）；Redis key 一律 `demo.redis:scn:` 前缀；每方法开头 `redis.delete(key)` 清场——javap 实证规格：`ReactiveRedisOperations.delete(K... keys) → Mono<Long>`（DEL 命令，返回实际删除的 key 数量；**流 key 一删，组与 PEL 状态一并消失**），因此每个 demo 自包含、可独立重复跑、输出一致。追加方法前补齐 import（§4/§6 既有清单之外，一次列全）：

```java
import java.time.Duration;                                                        // 认领判据的 idle 阈值（test13 起）
import org.springframework.data.redis.connection.stream.Consumer;                // 消费者身份：Consumer.from(group, name)
import org.springframework.data.redis.connection.stream.PendingMessage;          // PEL 明细行：idle/投递次数/归属（test13 起）
import org.springframework.data.redis.connection.stream.PendingMessages;         // PEL 明细集合：Streamable，可 .stream()（test13 起）
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;  // PEL 概要：总量 + 每消费者分布（test12）
import org.springframework.data.redis.connection.stream.ReadOffset;              // 读位移：from("0") / lastConsumed()（>）
import org.springframework.data.redis.connection.stream.RecordId;                // 消息 ID 值对象：getValue() 即毫秒-序号
import org.springframework.data.redis.connection.stream.StreamOffset;            // 读目标：key + 位移
import reactor.core.publisher.Flux;                                              // 事件源 concatMap 与认领结果
import reactor.core.publisher.Mono;                                              // 建组幂等 onErrorResume(e -> Mono.empty())
```

### 12.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 电商交易·订单事件留底 | 下单/支付/发货逐事件落流，库存、积分、通知按事件驱动 | 内存队列重启全丢；Pub/Sub 即发即失，断线期间事件永久丢失 | XADD 落流 + RecordId 回执编链（§2，test09） |
| 即时配送·骑手任务分派 | 配送任务进任务池，N 台调度 worker 谁空闲谁领单 | 两台 worker 领同一单 = 重复配送；宕机后没人知道哪单悬空 | 共用组组内分摊 + XREADGROUP + ACK（§5 表分摊行，test10） |
| 物流仓储·包裹状态订阅 | 同一包裹事件流，轨迹/客服/BI 三个系统都要全量 | 共用一个组每条只被 1 个系统消费到，"时灵时不灵" | 多消费组独立游标，组间广播（§5，test11） |
| 金融支付·对账积压巡检 | 支付回调事件由结算组处理，夜里 worker 僵死积压悄悄涨 | 沉默故障：PEL 的账对 `>` 不可见（§5.1 坑一） | XLEN 对账 + XPENDING 概要巡检（§3/§5.2，test12） |
| 出行网约车·死单转派 | 司机端网关假死，接了的单卡在 pending 无人管 | 死账要按判据转移；盲目全量重投会误伤"慢而活"的消费者 | XPENDING 明细 + XCLAIM 两步走（§5.2，test13） |
| IoT 智造·设备遥测落流 | 几千台设备遥测高频落流，供故障前后十分钟回放 | Stream 无条目级过期，不裁 = 内存只增不减（§5.1 坑三） | 写入侧 TrimOptions.maxLen 滚动窗口（§2.1，test14） |
| 营销发放·防重复发券 | 大促发券事件驱动发放，重投/认领后同一事件可能到两次 | 至少一次投递 = 投递可重复，发放副作用只能一次（重复 = 资损） | 幂等闸门：SADD 判重台账（§9 生产五条 2，test15） |
| 电商履约·毒消息止损 | 坏地址订单怎么执行都失败，无限重投烧资源堵死正常单 | 毒消息（poison message）需要止损出口，不能永远占着 PEL | 投递次数上限 + 死信转移流（§5.2 判据，test16） |
| SaaS 平台·策略配额下发 | 控制面改一笔路由/配额，全部网关实例毫秒级收敛 | 广播拓扑用错成"时灵时不灵"；下发要"可回源可幂等" | 每实例专属组 + 双写 + 回源收敛（§5/§6.2） |
| 直播互动·弹幕帧留底 | 弹幕逐帧落流，观众断线重连按游标补帧 | 断线期间的帧不能丢、重连也不能重复刷屏 | XRANGE 断点补发（§4）；实时扇出无组直读（§6.1） |
| 客服工单·坐席分摊 | 工单进流，N 个坐席端共用组分摊领取 | 没人 ACK 的工单沉底，要有人兜底接手 | 组内分摊 + 认领判据（§5/§5.2） |
| 游戏·对局奖励结算 | 对局结束事件结算奖励，结算服务滚动发布不丢账 | 发布窗口内的任务不能丢、失败要有人接 | 组位移在服务端续读 + 处理成功才 ACK（§9 生产五条 4） |
| 内容平台·审核任务重投 | 稿件审核任务分发，worker 崩溃后任务卡 pending | 没人接的账永远沉底；重投必须配幂等 | XCLAIM 认领 + 幂等闸门先就位（§5.2 节奏） |
| 医疗检验·报告生成任务 | 检验完成事件驱动报告生成，多 worker 领任务 | 报告漏生成是医疗事故级丢失，必须至少一次 | 消费者组至少一次投递语义（§5 状态机） |

### 12.2 重点场景 × 基础 demo（test09-test16）

八个落地形态按"生产 → 消费拓扑 → PEL 治理闭环 → 容量与幂等"排布：场景一写入侧；场景二/三消费拓扑；场景四/五/八合起来是一条 PEL 治理闭环（巡检 → 认领 → 止损）；场景六容量保护；场景七幂等闸门。每条 demo 照口径块追加即可独立运行。

**场景一：电商交易·订单事件留底——XADD 回执编链（test09）**

- **业务现场**：电商平台的订单服务，一笔订单走"创建 → 支付 → 发货"多个事件；库存、积分、通知三个下游都按事件驱动。平台要求每个事件**先落地留底、再通知下游**——大促期间下游抖一下，事件不能凭空消失。
- **痛点**：内存队列重启全丢（§1 一票否决）、Pub/Sub 即发即失；而且下游要等"写成功"的凭证才敢继续——没有回执，"通知"和"落库"谁先谁后就是一笔糊涂账。
- **技术落点**：`add(key, map)` 返回 `Mono<RecordId>` 回执（§2）——靠它编链"写成功才通知下游"；事件链保序用 `concatMap`（§9 纪律 1，`flatMap` 并发订阅会乱序）；`size(key)`（XLEN）对账（§3）。
- **设计要点**：
  - **回执即凭证**：`Mono<RecordId>` 不是 `Mono<Void>`——`doOnNext` 拿到 ID 才算"这条事件落了地"，下游通知挂在回执链后面；
  - **保序在调用方**：事件按业务顺序产生就用 `concatMap` 串行写，写入顺序 = 业务顺序；
  - **对账随手做**：XLEN 是头部计数 O(1)，写入链尾部顺手打一行，与回执行数互相印证；
  - **key 规划在建流时**：一单一流还是全局一条流，建流时就定（§2.1 工具箱③——生命周期粒度 = 流粒度）。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 订单事件留底：事件先落流拿回执，再谈通知下游——"写成功才算数"
    @Test
    void test09() {
        String key = "demo.redis:scn:order-events";
        redis.delete(key).block();            // 清场：流 key 一删，组与 PEL 状态一并消失，demo 可重复跑
        // 三笔订单事件按业务顺序产生——保序写流用 concatMap（§9 纪律 1），flatMap 并发会乱序
        Flux.just(Map.of("order", "sn-1", "event", "CREATED"),
                  Map.of("order", "sn-1", "event", "PAID"),
                  Map.of("order", "sn-1", "event", "SHIPPED"))
                .concatMap(e -> redis.<String, String>opsForStream()
                        .add(key, e)          // XADD：ID 由服务端生成，返回 Mono<RecordId> 回执（§2）
                        .doOnNext(id -> System.out.println("事件落流回执 ID = " + id.getValue()
                                + " ← " + e.get("event"))))   // 回执在手，"写成功才通知下游"从这里编链
                .blockLast();
        Long len = redis.<String, String>opsForStream().size(key).block();   // XLEN 对账：头部计数 O(1)
        System.out.println("流长度 = " + len + "（回执 3 行 ↔ 落流 3 条，一一对应）");
    }
```

预期控制台输出（ID = 形如 `17xxxxxxxxxx-0` 的时间序 ID，三行严格递增，具体数值以实测为准）：

```
事件落流回执 ID = 17xxxxxxxxxx-0 ← CREATED
事件落流回执 ID = 17xxxxxxxxxx-0 ← PAID
事件落流回执 ID = 17xxxxxxxxxx-0 ← SHIPPED
流长度 = 3（回执 3 行 ↔ 落流 3 条，一一对应）
```

**场景二：即时配送·骑手任务分派——组内分摊 + ACK（test10）**

- **业务现场**：即时配送平台的调度中心，新订单进"待接单"任务池；N 台调度 worker 共用一个消费者组，谁空闲谁领单，派送完成后签收（ACK）销账。
- **痛点**：两台 worker 各读各的就会领到同一单（重复配送）；没有签收机制，worker 崩溃后没人知道哪单悬在半空——任务分发要的是"分摊 + 确认"双语义。
- **技术落点**：消费者组**组内分摊**拓扑（§5 表分摊行：所有 worker 共用一个组）；`createGroup`（BUSYGROUP 幂等忽略）、`read(Consumer, StreamReadOptions, StreamOffset)` 组内读（§5 API 全套）、`acknowledge` 处理成功才签收（§9 生产五条 4）。
- **设计要点**：
  - **拓扑选对**：任务分发 = 分摊 → 共用一个组；每 worker 一个组就成广播，同一单被 N 台重复处理（§5 表"用错的后果"列）；
  - **组读 `>` 只投新账**：`ReadOffset.lastConsumed()`（线协议 `>`）只投"从未投递给本组"的消息——已 ACK 的天然不重放（§5.1 语义表）；
  - **消费者名稳定**：`c1` 是组内身份，重启报同名即恢复原 PEL 视角（§5 配套细节①）；
  - **签收位置**：先处理、成功才 ACK——先 ACK 后处理 = 崩溃后"已签收未处理"的孤儿，任何恢复机制救不回（§9 生产五条 4）。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 任务分派：worker 共用一组（组内分摊）→ 领单 → 处理成功才 ACK——"已 ACK 不重放"活体证据
    @Test
    void test10() {
        String key = "demo.redis:scn:task-dispatch";
        String group = "g-rider";
        redis.delete(key).block();            // 清场
        Flux.just("order-a", "order-b", "order-c")            // 三笔配送任务入池
                .concatMap(t -> redis.<String, String>opsForStream().add(key, Map.of("task", t)))
                .blockLast();
        // 建组：from("0") 从流首起（历史任务也领）；组已存在报 BUSYGROUP——幂等忽略（test04 同款）
        redis.<String, String>opsForStream()
                .createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty()).block();
        // 组内领单：lastConsumed（>）只投"从未投递给本组"的新消息；count(10) 一次最多领 10 条
        List<MapRecord<String, String, String>> batch = redis.<String, String>opsForStream()
                .read(Consumer.from(group, "c1"),             // 消费者名 = 组内身份：重启报同名恢复 PEL
                      StreamReadOptions.empty().count(10),
                      StreamOffset.create(key, ReadOffset.lastConsumed()))
                .collectList().block();
        for (MapRecord<String, String, String> r : batch) {
            System.out.println("worker 领单 " + r.getValue().get("task")
                    + "（ID = " + r.getId().getValue() + "）处理完成 → ACK");
            redis.<String, String>opsForStream()
                    .acknowledge(key, group, r.getId()).block();   // 处理成功才签收（§9 生产五条 4）
        }
        Long again = redis.<String, String>opsForStream()
                .read(Consumer.from(group, "c1"), StreamReadOptions.empty().count(10),
                      StreamOffset.create(key, ReadOffset.lastConsumed()))
                .count().block();
        System.out.println("再领一次 = " + again + " 条——位移在组上，已 ACK 不重放");
    }
```

预期控制台输出（ID = 形如 `17xxxxxxxxxx-0` 的时间序 ID，具体数值以实测为准）：

```
worker 领单 order-a（ID = 17xxxxxxxxxx-0）处理完成 → ACK
worker 领单 order-b（ID = 17xxxxxxxxxx-0）处理完成 → ACK
worker 领单 order-c（ID = 17xxxxxxxxxx-0）处理完成 → ACK
再领一次 = 0 条——位移在组上，已 ACK 不重放
```

**场景三：物流仓储·包裹事件多系统订阅——多消费组独立游标（test11）**

- **业务现场**：物流平台的包裹状态流：揽收、中转、派送每个事件落流一次；轨迹查询系统、客服工单系统、BI 报表三个下游**都要全量**消费这条流，但消费进度互不相干——BI 每小时跑批，客服要实时。
- **痛点**：三个下游共用一个组，每条事件只会被组内某一个消费者领走——轨迹有、客服没有，"时灵时不灵"（§5 表"用错的后果"列）。
- **技术落点**：**组间广播**语义（§5 官方口径：每条 entry 投给该流的所有消费组）：同一条流上 `createGroup` 两次，各组独立位移、各读各的。
- **设计要点**：
  - **一个下游一个组**：组名带下游标识（`g-audit`/`g-push`），组位移挂在组上、天然隔离；
  - **进度互不拖累**：慢下游拖自己的组，快下游不等它——可重放窗口内随时 `from("0")` 追平；
  - **组名禁止随机**：随机组名 = 死账 + 僵尸组 + 位移丢失三坑（§5 组名稳定性段）；
  - **窗口要想清**：流被裁后（§2.1），落后超过窗口的组读不到已裁条目——可重放 ≠ 永远可重放。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 组间广播：同一事件流，审计组与推送组各建各的组——组位移独立，全量各收各的
    @Test
    void test11() {
        String key = "demo.redis:scn:order-fanout";
        redis.delete(key).block();            // 清场
        Flux.just("evt-1", "evt-2")           // 两条包裹事件
                .concatMap(e -> redis.<String, String>opsForStream().add(key, Map.of("event", e)))
                .blockLast();
        for (String group : List.of("g-audit", "g-push")) {   // 一个下游一个专属组（§5 广播拓扑）
            redis.<String, String>opsForStream()
                    .createGroup(key, ReadOffset.from("0"), group)
                    .onErrorResume(e -> Mono.empty()).block();
            Long n = redis.<String, String>opsForStream()
                    .read(Consumer.from(group, "c-main"), StreamReadOptions.empty().count(10),
                          StreamOffset.create(key, ReadOffset.lastConsumed()))
                    .count().block();
            System.out.println("组 " + group + " 消费 " + n + " 条（组位移独立）");
        }
        System.out.println("两组各自拿到全量 2 条——组间广播；共用一组则每条只有 1 个下游收到（§5 表）");
    }
```

预期控制台输出：

```
组 g-audit 消费 2 条（组位移独立）
组 g-push 消费 2 条（组位移独立）
两组各自拿到全量 2 条——组间广播；共用一组则每条只有 1 个下游收到（§5 表）
```

**场景四：金融支付·对账积压巡检——XLEN + XPENDING 概要（test12）**

- **业务现场**：支付平台的回调处理：回调事件进流，结算消费组逐笔签收。夜里某台 worker 进程僵死（不崩也不干活），积压悄悄堆积——没人巡检就到早高峰用户投诉"到账慢"才发现。
- **痛点**：积压是**沉默故障**：更糟的是 PEL 的账对 `>` 不可见（§5.1 坑一"吞消息面"），重启也看不见——必须主动查账。
- **技术落点**：`size(key)`（XLEN，头部计数 O(1)，对账可放心高频调，§3）看流水规模；`pending(key, group)` 概要 `PendingMessagesSummary`（§5.2 实证：`getTotalPendingMessages()` 总量 / `getPendingMessagesPerConsumer()` 每消费者分布 / `minMessageId()` 最老一笔 ID）看"未签收账目"。
- **设计要点**：
  - **巡检是低频定时任务**（§5.2 节奏），不是每条消息的伴随动作；
  - **概要先行**：总量与每消费者分布一屏看完，超阈值才拉明细（明细 + 认领 = 场景五）；
  - **看"最老一笔"**：`minMessageId()` 离现在越远说明积压越老、越要告警——比只看条数更有信息量；
  - **告警判据合订**：积压条数 + 增长速率一起看——只看绝对值，大促基线本来就高会误报。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 积压巡检：XLEN 看流水规模 + XPENDING 概要看"未签收账目"——沉默故障的例行体检
    @Test
    void test12() {
        String key = "demo.redis:scn:pay-events";
        String group = "g-settle";
        redis.delete(key).block();
        // 造积压现场：三笔回调入流，消费者领走后"僵死"不 ACK（§5.1 坑一的真实形态）
        Flux.just("pay-1", "pay-2", "pay-3")
                .concatMap(p -> redis.<String, String>opsForStream().add(key, Map.of("callback", p)))
                .blockLast();
        redis.<String, String>opsForStream().createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty()).block();
        redis.<String, String>opsForStream()
                .read(Consumer.from(group, "c1"), StreamReadOptions.empty().count(10),
                      StreamOffset.create(key, ReadOffset.lastConsumed()))
                .blockLast();                 // 故意不 ACK——积压就此产生

        // ——以下就是巡检定时任务的正文：概要先行，一屏看完总量、分布、账龄——
        Long streamLen = redis.<String, String>opsForStream().size(key).block();   // XLEN：O(1)
        PendingMessagesSummary sum = redis.<String, String>opsForStream()
                .pending(key, group).block();            // XPENDING key group 概要（§5.2）
        System.out.println("巡检 " + key + "：");
        System.out.println("  流长度（XLEN）= " + streamLen);
        System.out.println("  未签收积压 = " + sum.getTotalPendingMessages() + " 条");
        System.out.println("  各消费者名下 = " + sum.getPendingMessagesPerConsumer());
        System.out.println("  最老一笔 ID = " + sum.minMessageId() + "（离现在越远越要告警）");
    }
```

预期控制台输出（ID = 形如 `17xxxxxxxxxx-0` 的时间序 ID，具体数值以实测为准）：

```
巡检 demo.redis:scn:pay-events：
  流长度（XLEN）= 3
  未签收积压 = 3 条
  各消费者名下 = {c1=3}
  最老一笔 ID = 17xxxxxxxxxx-0（离现在越远越要告警）
```

**场景五：出行网约车·死单转派——XPENDING 明细 + XCLAIM 认领（test13）**

- **业务现场**：网约车平台的派单流：订单任务由司机端网关消费者领取。某台网关假死，接了的单卡在 PEL——调度器要按**判据**把死账点名转派给健康消费者，而不是全量重放。
- **痛点**：死账对 `>` 不可见（场景四查出来的），盲目重投又会误伤"慢而活"的消费者手里的账；投递计数没有上限的账则会被无限重试（毒消息，场景八）。
- **技术落点**：§5.2 两步走配方：`pending(key, group, Range, count)` 拉明细 → 按 **idle + 投递次数合订判据**过滤 → `claim(key, group, newOwner, minIdle, RecordId...)` 点名转派（XCLAIM，默认递增投递计数）。
- **设计要点**：
  - **两字段合订**：idle 达阈值（大概率死了）＋ 投递次数未超上限（还不是毒消息）才认领——只看 idle 会抢走慢者的账、只看次数会让真死账永远够不到上限（§5.2 判据）；
  - **认领到的账进原处理管道**：幂等闸门先就位——原消费者可能只是慢、并未死，同一单会被处理两次（幂等闸门 = 场景七）；
  - **学习态阈值压小**：demo 里 idle 阈值给 1ms 让认领当场发生；生产给 60s 量级（显著大于正常处理耗时，§5.2 节奏）；
  - **转派可观测**：认领后再查一次 PEL，打"账在谁名下、投了几次"——死账转移全程有据可查。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 死单转派：PEL 明细按判据过滤 → XCLAIM 点名转给回收消费者——投递计数递增可观测
    @Test
    void test13() {
        String key = "demo.redis:scn:dispatch-tasks";
        String group = "g-dispatch";
        redis.delete(key).block();
        Flux.just("ride-1", "ride-2")         // 两笔派单任务
                .concatMap(t -> redis.<String, String>opsForStream().add(key, Map.of("task", t)))
                .blockLast();
        redis.<String, String>opsForStream().createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty()).block();
        redis.<String, String>opsForStream()
                .read(Consumer.from(group, "c1"), StreamReadOptions.empty().count(10),
                      StreamOffset.create(key, ReadOffset.lastConsumed()))
                .blockLast();                 // c1 领走后"假死"：不 ACK，账挂 PEL（对 > 不可见）

        // 步骤① 查账：拉明细。学习态 idle 阈值压到 1ms 让认领当场发生；生产给 60s 量级（§5.2 节奏）
        PendingMessages pm = redis.<String, String>opsForStream()
                .pending(key, group, Range.unbounded(), 100).block();
        List<RecordId> stale = pm.stream()
                .filter(m -> m.getElapsedTimeSinceLastDelivery().compareTo(Duration.ofMillis(1)) >= 0)
                .filter(m -> m.getTotalDeliveryCount() < 5)   // 未达毒消息上限的才重投（超限的归场景八管）
                .map(PendingMessage::getId).toList();
        // 步骤② 认领：XCLAIM 点名转移——默认递增投递计数；认领到的进原处理管道（幂等闸门先就位）
        redis.<String, String>opsForStream()
                .claim(key, group, "c-reaper", Duration.ZERO, stale.toArray(RecordId[]::new))
                .doOnNext(r -> System.out.println("认领重投 " + r.getValue().get("task")
                        + " → c-reaper（ID = " + r.getId().getValue() + "）"))
                .blockLast();
        // 复核：转派后 PEL 现状——账在谁名下、投了几次，全程有据可查
        redis.<String, String>opsForStream().pending(key, group, Range.unbounded(), 100).block()
                .stream().forEach(m -> System.out.println("PEL 现状：" + m.getId().getValue()
                        + " 在 " + m.getConsumerName() + " 名下，投递次数 = " + m.getTotalDeliveryCount()));
    }
```

预期控制台输出（ID = 形如 `17xxxxxxxxxx-0` 的时间序 ID、同一批内严格递增；具体数值与 idle 毫秒数以实测为准）：

```
认领重投 ride-1 → c-reaper（ID = 17xxxxxxxxxx-0）
认领重投 ride-2 → c-reaper（ID = 17xxxxxxxxxx-0）
PEL 现状：17xxxxxxxxxx-0 在 c-reaper 名下，投递次数 = 2
PEL 现状：17xxxxxxxxxx-0 在 c-reaper 名下，投递次数 = 2
```

**场景六：IoT 智造·遥测流滚动窗口——MAXLEN 裁剪（test14）**

- **业务现场**：工厂两千台设备遥测逐条落流，供工程师"故障前后十分钟回放"。遥测只关心最近窗口——三个月前的温度曲线没人看，但内存账单每天都在涨。
- **痛点**：Redis 对条目**没有 entry 级过期**（TTL 只能整 key，§2.1），不裁 = 只增不减（§5.1 坑三）——遥测流是"全局一条长命流"的典型，必须滚动窗口。
- **技术落点**：写入侧裁剪 `XAddOptions.trim(TrimOptions.maxLen(n).exact())`（§2.1 正路形态）——验证用 `exact()` 立刻见效；生产换 `approximate()` + 业务大值（几千几万，`~` 对小阈值失灵）；`size()` 对账。
- **设计要点**：
  - **窗口在写入侧定**：每个写入自带裁剪策略，读侧零配合——写入方不配合才用独立 `trim(key, maxlen)`（§3）；
  - **exact 用于验证、approximate 用于生产**：exact 逐条精裁立刻到位；approximate 按节点懒裁近乎 O(1)，上限必须给业务级数值（§2.1 活体坑）；
  - **窗口 = 可重放窗口**：裁掉的条目不许再被读到——回放页面"最早可回放到哪"要有兜底提示（XINFO 的 `max-deleted-entry-id`）；
  - **内存上界先算账**：maxLen × 条目大小的乘积就是预算上界——配置类低频流 maxLen(10000) 不过几百 KB，可以安心（§2.1 收尾）。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 遥测流滚动窗口：写入侧 maxLen 裁剪——流长有上界，内存不吃惊
    @Test
    void test14() {
        String key = "demo.redis:scn:telemetry";
        redis.delete(key).block();
        // 5 条遥测带着"最多留 3 条"的裁剪策略写入——exact 精裁当场见效（§2.1：验证用 exact）
        Flux.just("t1", "t2", "t3", "t4", "t5")
                .concatMap(t -> redis.<String, String>opsForStream()
                        .add(key, Map.of("dev", t),
                             XAddOptions.trim(TrimOptions.maxLen(3).exact()))   // = 逐条精裁
                        .doOnNext(id -> System.out.println("遥测落流 ID = " + id.getValue())))
                .blockLast();
        Long len = redis.<String, String>opsForStream().size(key).block();
        System.out.println("写入 5 条后 XLEN = " + len + "（exact 裁剪立即到位，旧条目滚出窗口）");
    }
```

预期控制台输出（ID = 形如 `17xxxxxxxxxx-0` 的时间序 ID，五行严格递增，具体数值以实测为准）：

```
遥测落流 ID = 17xxxxxxxxxx-0
遥测落流 ID = 17xxxxxxxxxx-0
遥测落流 ID = 17xxxxxxxxxx-0
遥测落流 ID = 17xxxxxxxxxx-0
遥测落流 ID = 17xxxxxxxxxx-0
写入 5 条后 XLEN = 3（exact 裁剪立即到位，旧条目滚出窗口）
```

**场景七：营销发放·防重复发券——SADD 判重台账（test15）**

- **业务现场**：大促发券：发券事件进流，发放消费组处理。至少一次投递（§5）意味着同一事件可能被处理两次——处理完没来得及 ACK 就崩溃、认领重投（场景五）、补漏重放，都会把同一条再送来一遍。发放是资金相邻动作，重复执行 = 资损。
- **痛点**：投递侧注定重复，**副作用侧只能一次**——"处理前先判断来没来过"若是两步（先查后记），两台消费者并发时双双通过判断，照样重复发放。
- **技术落点**：幂等闸门 = Redis Set 判重台账（本篇首次用到的支撑 API，javap 实证 spring-data-redis 4.1.0）：`ReactiveSetOperations<K,V>.add(K key, V... values) → Mono<Long>`——SADD 命令，返回**实际新加入的成员数**（已存在的成员不计入）：1 = 首次到达、0 = 已来过。**一次往返的原子判重**：返回 0 直接跳过，没有"查与记之间被插队"的窗口（§9 生产五条 2"幂等是入场券"的最小实现）。
- **设计要点**：
  - **台账 key 单独规划**：`...:seen` 与事件流 key 分开——台账是"判重账本"不是事件数据，生命周期分开管；
  - **台账要治理**：按天分 key（`seen:20261111`）或对台账 key 设 TTL，防台账本身永续增长（TTL 用法 → [教程 06-RedisReactive技术/02-五种数据类型操作]）；
  - **判重键选业务唯一键**：demo 用消息 ID（RecordId 值），真实发放建议业务幂等键（券码 + 用户），换消息通道也稳；
  - **与 ACK 的位置**：判重通过 → 处理 → ACK；重复消息跳过副作用但**也要 ACK**——否则它在 PEL 永远挂着，被认领循环反复捞出（§5.1 坑一）。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 幂等闸门：SADD 判重台账——返回 1 = 首次（执行副作用），返回 0 = 重复（跳过）。
    //   一次往返原子判重，投递侧的重复进不了副作用侧（§9 生产五条 2）
    @Test
    void test15() {
        String streamKey = "demo.redis:scn:coupon-grant";
        String seenKey = "demo.redis:scn:coupon-grant:seen";   // 判重台账：与事件流 key 分开规划
        redis.delete(streamKey).block();
        redis.delete(seenKey).block();
        redis.<String, String>opsForStream().createGroup(streamKey, ReadOffset.from("0"), "g-grant")
                .onErrorResume(e -> Mono.empty()).block();
        RecordId eventId = redis.<String, String>opsForStream()
                .add(streamKey, Map.of("user", "u-1001", "prize", "coupon-50")).block();
        // 第一次消费：SADD 返回 1 = 首次到达 → 执行发放并 ACK
        Long first = redis.opsForSet().add(seenKey, eventId.getValue()).block();
        if (first == 1) {
            System.out.println("SADD = 1 → 首次到达，执行发放（u-1001 ← coupon-50）");
            redis.<String, String>opsForStream().acknowledge(streamKey, "g-grant", eventId).block();
        }
        // 第二次消费：模拟认领重投把同一条又送来——SADD 返回 0 = 重复 → 跳过副作用但仍 ACK（防账挂 PEL）
        Long again = redis.opsForSet().add(seenKey, eventId.getValue()).block();
        if (again == 1) {
            System.out.println("SADD = 1 → 首次到达，执行发放（u-1001 ← coupon-50）");
        } else {
            System.out.println("SADD = 0 → 重复投递，跳过发放（幂等闸门拦下）");
            redis.<String, String>opsForStream().acknowledge(streamKey, "g-grant", eventId).block();
        }
    }
```

预期控制台输出：

```
SADD = 1 → 首次到达，执行发放（u-1001 ← coupon-50）
SADD = 0 → 重复投递，跳过发放（幂等闸门拦下）
```

**场景八：电商履约·毒消息死信转移（test16）**

- **业务现场**：履约平台按订单事件驱动出库。一条历史脏数据"收货地址为空"进了流——怎么执行都失败（毒消息，poison message）。没有止损出口的话，认领循环会把它反复捞出重试：烧资源、堵在 PEL 里、投递计数一路膨胀。
- **痛点**：投递次数达上限的账**不能再无脑重投**（§5.2 判据的另一半）——要的是"留证 + 告警 + 让人接手"，且不能拖累正常账目的处理。
- **技术落点**：`pending` 明细的 `getTotalDeliveryCount()`（§5.2 实证，返回 long）达上限判毒 → 原字段转移到**死信流**（`add` 到独立 key，留证可查）→ `acknowledge` 销掉原账（PEL 清空，不再被认领循环骚扰）。
- **设计要点**：
  - **判据走明细行不靠猜**：投递次数从 `PendingMessage` 读出；demo 上限 = 2（领 1 次 + 认领 1 次），生产按业务定（如 5，§5.2 配方同款）；
  - **死信是流不是日志文件**：进 `:dead` 流，享受同样的留底与区间读能力，人工或补偿消费者按 ID 对账；
  - **死信载荷原样保留**：原字段原样写入死信流（不加工），修完数据可回灌重放；
  - **销账必须 ACK**：转完死信立刻 ACK 原账——否则它还在 PEL，下一轮巡检又被捞出来；
  - **告警是另一条通道**：真实系统在死信转移处挂告警——"通知人"走纯通知通道即可（→ [教程 06-RedisReactive技术/05-PubSub与键空间管理] §9 岗位分工）。

```java
// src/test/java/test/test20/test/Test04.java —— 类体内追加
    // ★ 毒消息止损：投递次数达上限 → 原字段转移死信流留证 + ACK 销原账——不再无脑重投
    @Test
    void test16() {
        String key = "demo.redis:scn:fulfill";
        String deadKey = "demo.redis:scn:fulfill:dead";       // 死信流：同形态留底，供人工对账
        String group = "g-fulfill";
        int DELIVERY_LIMIT = 2;               // 学习态上限 = 2（领 1 次 + 认领 1 次）；生产按业务定（如 5）
        redis.delete(key).block();
        redis.delete(deadKey).block();
        redis.<String, String>opsForStream().add(key, Map.of("order", "sn-bad", "addr", "")).block();
        redis.<String, String>opsForStream().createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty()).block();
        // 第一次投递：worker 执行失败（地址为空），不 ACK——账挂 PEL，投递计数 = 1
        redis.<String, String>opsForStream()
                .read(Consumer.from(group, "c1"), StreamReadOptions.empty().count(10),
                      StreamOffset.create(key, ReadOffset.lastConsumed())).blockLast();
        // 认领重投一次（学习态 idle 阈值压 0；生产 60s 量级）——仍失败，XCLAIM 递增投递计数 1 → 2
        List<MapRecord<String, String, String>> reclaimed = redis.<String, String>opsForStream()
                .claim(key, group, "c-reaper", Duration.ZERO,
                       redis.<String, String>opsForStream()
                               .pending(key, group, Range.unbounded(), 100).block()
                               .stream().map(PendingMessage::getId).toArray(RecordId[]::new))
                .collectList().block();
        // 巡检判据（§5.2 止损半边）：投递次数达上限 → 不再重投：转死信流留证 + ACK 销原账
        PendingMessages pm = redis.<String, String>opsForStream()
                .pending(key, group, Range.unbounded(), 100).block();
        for (MapRecord<String, String, String> r : reclaimed) {
            long count = pm.stream()
                    .filter(m -> m.getIdAsString().equals(r.getId().getValue()))
                    .findFirst().map(PendingMessage::getTotalDeliveryCount).orElse(0L);
            if (count >= DELIVERY_LIMIT) {    // 达上限：止损，不进重投循环
                RecordId receipt = redis.<String, String>opsForStream()
                        .add(deadKey, r.getValue()).block();               // 原字段原样留证
                redis.<String, String>opsForStream()
                        .acknowledge(key, group, r.getId()).block();       // 销原账：PEL 清空
                System.out.println("毒消息 " + r.getValue().get("order") + " 投递 " + count
                        + " 次仍失败 → 死信流回执 ID = " + receipt.getValue() + "，原账已 ACK");
            }
        }
        Long left = redis.<String, String>opsForStream().pending(key, group).block().getTotalPendingMessages();
        System.out.println("原流 PEL 残留 = " + left + "——止损完成，正常账目不再被堵");
    }
```

预期控制台输出（死信回执 ID = 形如 `17xxxxxxxxxx-0` 的时间序 ID，具体数值以实测为准）：

```
毒消息 sn-bad 投递 2 次仍失败 → 死信流回执 ID = 17xxxxxxxxxx-0，原账已 ACK
原流 PEL 残留 = 0——止损完成，正常账目不再被堵
```

> **§12 一问自查**：场景五把死单认领重投给 c-reaper，处理成功后要走过哪两步才算闭环？漏了第二步会发生什么？（→ ① 执行副作用前先过幂等闸门（场景七 SADD 台账——原消费者可能只是慢、并未死，同一单会被处理两次）；② 处理成功才 `acknowledge` 销账（§9 生产五条 4）。漏了②，这笔账永远挂在 PEL：巡检（场景四）与认领循环（场景五）会一遍遍把它捞出来，直到投递计数撞上毒消息上限被送进死信流（场景八）——三场景合起来正是一条完整的 PEL 治理闭环。）

## 13. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三兄弟选型一票否决项 | Pub/Sub 丢消息 / 内存 List 无落地（§1 表） |
| 2 | XADD 四变体、`*` 参数与 RecordId 意义 | ID = 消费坐标；回执编链"写成功才通知"（§2） |
| 3 | `Range.just` 含不含起点 | 含——补发游标要"严格大于"时的两个处理法（§4 test02） |
| 4 | 组间广播与组内分摊各自用在哪 | 下发每实例一组；计量共享组分摊（§5 表） |
| 5 | "已 ACK 不重放"亲眼验证过 | test04 连跑两次第二次 0 条（§6） |
| 6 | BLOCK 三层行为 + 为什么不用 opsForStream 做 BLOCK 消费 | 悬而未决不占线程 / 登记-唤醒 / nil 续挂；BLOCK 卡共享连接 → StreamReceiver（§6/§7） |
| 7 | 与 Pub/Sub 四层差异 + 一句话分辨 | 广播 vs 取餐叫号；连接层同源（§8） |
| 8 | 响应式三条 + 生产五条可复述 | §9 |
| 9 | 重启归零的原因与补法 | 已 ACK 不重放 + 内存归零 → 启动先回源 Store（§6 组件） |
| 10 | ~ 与 = 的语义分界 + 为什么 `~ 1` 一条不裁 | 宁多勿少按节点懒裁 vs 逐条精裁；上限小于节点容量永不触发——验证用 exact、生产 approximate + 业务大值（§2.1） |
| 11 | 组名/消费者名的稳定性 | 前缀 + 实例固有标识（`g-${HOSTNAME}`）；随机三坑 = 死账/僵尸组/位移丢失（§5） |
| 12 | 无组直读的两个重载与选型判据 | `read(StreamReadOptions, StreamOffset...)` / `receive(StreamOffset)`；可回源可幂等 → 无组 + 回源，必须重投 → 组（§6.1） |
| 13 | 配置下发的组织方式与闭环三动作 | 快照 record + 单调版本（整份原子替换）；先权威后事件双写；回源 → 收增量 → 比对 → 替换（§6.2 test07/test08） |
| 14 | 通知 vs 状态复制的判据与三件套 | 丢了请求会失败吗；Store 权威 + Stream Push + 回源 Pull，Pub/Sub 可选加速（§6.2） |

## 14. 合上书自测

1. Stream 与 Pub/Sub 的分界一句话：谁的消息会因消费者离线而丢失（→ §2 与 05 篇对照）？
2. `XADD` 不裁剪会怎样？`MAXLEN ~ n` 的 `~` 为什么对小阈值失灵——精确与性能怎么换（→ §2.1 生产态提示）？
3. BLOCK 消费为什么独占连接？三个解法各自的代价（→ §6 与 16 篇分工）？
4. 消费组重启后从哪继续？`RecordId` 持久化的责任在框架还是在你（→ §4 位移语义）？

## 附：旧→新知识点落点核对表（合并篇对账）

来源：旧 02-Stream事件流、旧 04-Stream阻塞消费与多实例扇出。

| 旧篇知识点 | 新落点 |
|---|---|
| 旧02 三兄弟选型表 / Stream 本体 / 结构图 | §1 |
| 旧02 XADD 四变体 + XAddOptions / RecordId 回执 / 保序 | §2 / §9 |
| 旧02 XRANGE 族签名 / Range-Limit-MapRecord 实证 / reverseRange+next | §3 / §4 test03 |
| 旧02 ChatEventStream 三动作（append/replayAfter/latestId） | §4 test01-03（门面拆为测试方法） |
| 旧02 五步验证（含重启不变） | §4 验证 + test04 再跑验证 |
| 旧02 响应式纪律三条 | §9 响应式三条 |
| 旧02 消费者组概念 / PEL 状态机图 / SSE 不用组 / 组 API 全套 | §5 |
| 旧02 JsonMapper（Boot 4.1 自动装配） | §4 开场说明 |
| 旧04 实时生效三线（变更/请求/兜底） | §6 组件 + §9 生产五条 1/3 |
| 旧04 XADD 完整旅程（RESP/`*`/单调 ID/回执） | §2 |
| 旧04 BLOCK 三层 / beforeSleep 模型 / 99.9%≤2ms / nil 续挂 / 时序图 | §7 |
| 旧04 与 Pub/Sub 四层对决 / 广播 vs 叫号 / 连接层同源 | §8 |
| 旧04 组间广播组内分摊 / 拓扑铁律表 / 消费者名恢复 / XAUTOCLAIM / DESTROY / XREADGROUP 写命令 | §5 |
| 旧04 发布门面"先权威后事件" / 幂等比对 / 处理成功才 ACK | §6 组件 + §9 生产五条 |
| 旧04 重启归零活教材 / 启动回源 | §6 组件 start() + 活教材段 |
| 旧04 五条生产纪律（含启动期静态配置红线） | §9 生产五条 |
| 旧04 一句话判据（丢了会出事吗） | §8 收尾 |
| 旧04 §10 四方案对比表 / 分级组合 / 决策树 / 降级条件 | **裁撤**（产品化选型内容：RESP3 Tracking/Nacos/Kafka）；判据一句保留 §8 |
| 旧04 demo 独立组件三件套（publisher/consumer/controller + curl） | §6 测试 demo + 生产形态组件（curl 验证改测试验证） |

**延伸阅读**：Pub/Sub 用法与 TTL/SCAN/Lua → [教程 06-RedisReactive技术/05-PubSub与键空间管理]；BLOCK 消费的连接独占问题与独立工厂 → [教程 06-RedisReactive技术/15-深化专题（选读）：连接·脚本·信号量]；跨服务流与背压 → [教程 03-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]；Redis 官方语义原文 → [XREAD 命令页](https://redis.io/docs/latest/commands/xread/) 与 [Redis Streams 教程](https://redis.io/docs/latest/develop/data-types/streams/)。
