# 附录 20：Redis Reactive 与 Stream 技术 — 00-ReactiveRedisTemplate 与 Stream 操作

> **定位**：把 spring-data-redis 的**响应式客户端**（`ReactiveRedisTemplate`）与 **Redis Stream 能力**（`ReactiveStreamOperations`）单独拎出来讲透——为什么它天然不阻塞 EventLoop、序列化器怎么决定可观测性、Stream 的 ID 单调性与五组读写操作、消费者组的生产语义、以及项目 04 的三个落地方法是怎么从这些原语长出来的。**本文是附录（下钻层）**：教程主线见 [教程 01-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]；项目落地见 [项目 04-React-Agent控制台/04-断线恢复配额与预取]。
>
> **API 口径**：spring-data-redis **4.1.0**（本地仓库 jar javap 实证，每处签名标 `// 实证`）；Boot 4.1 + Lettuce 客户端。想查其他方法：`javap -classpath ~/.m2/repository/org/springframework/data/spring-data-redis/4.1.0/spring-data-redis-4.1.0.jar org.springframework.data.redis.core.ReactiveStreamOperations`。

---

## 1. ReactiveRedisTemplate：为什么它"天然不阻塞"

**它的干什么的**：spring-data-redis 的统一门面——所有 Redis 命令都从它出发（`opsForValue()` / `opsForStream()` / `expire()` …）。**为什么此刻（WebFlux 里）必须用它**：普通 `RedisTemplate` 的每个调用是一次**同步网络往返**——在 EventLoop 线程上调用它，一次 Redis 慢查询就把整个进程所有请求的调度卡住；`ReactiveRedisTemplate` 的全部 API 返回 `Mono/Flux`，命令经 Lettuce 的异步连接发出、结果以事件回调续接——**等待发生在 Reactor 的调度体系里，不占线程**。

**为什么不阻塞（两层机制，一句话各一条）**：① **连接层**——Lettuce 用单条多路复用连接跑全部命令（Netty 异步），命令发出即返回 future；② **API 层**——spring-data 把 future 包成 Publisher，你写的链是**声明**，订阅时才执行，执行期间的 IO 等待由事件驱动续接。**这条链上任何一处 `.block()`、任何一处混入同步调用，上面的机制就全部作废**——这就是项目 04 把"只用 Reactive 版"列为违纪项的原因。

**序列化器是第一件要定制的事**：`RedisSerializationContext` 管四类序列化（key / value / hashKey / hashValue）。Boot 默认装配的模板用 JDK 序列化——`redis-cli` 里看到的是二进制乱码，排查全靠猜。项目 04 的定制只做一件事：**键值全换 `StringRedisSerializer`**（javap 实证：`StringRedisSerializer implements RedisSerializer<String>`，另有 US_ASCII/ISO_8859_1 两个静态实例），换来 `redis-cli` 眼见即所得：

```java
// demo/demo04/config/RedisConfig.java（项目 04 终态，可独立复用）
package demo.demo04.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * String 版响应式模板：key/value 都走字符串序列化。
 * 为什么定制：默认 JDK 序列化让 redis-cli 里全是二进制——学习/排查期"眼见即所得"是刚需。
 */
@Configuration
public class RedisConfig {

    @Bean
    public ReactiveRedisTemplate<String, String> redisTemplate(RedisConnectionFactory factory) {
        // factory 由 Boot 自动装配注入（连接信息来自 spring.data.redis.host/port）
        // SerializationContext 决定四类序列化（key/value/hashKey/hashValue）——builder 不设置的项用默认
        RedisSerializationContext<String, String> context = RedisSerializationContext
                .<String, String>newSerializationContext(new StringRedisSerializer())
                .build();
        // 泛型 <String,String> 与 opsForStream/opsForValue 调用端的类型见证要一致
        return new ReactiveRedisTemplate<>(factory, context);
    }
}
```

> **口径提醒**：value 是字符串意味着**复杂对象由写入方负责序列化**——项目 04 的事件 JSON 用 Boot 自动装配的 `tools.jackson.databind.json.JsonMapper`（Jackson 3，本地 jar 实证 bean 方法 `jacksonJsonMapper`）在 `SessionStreamStore` 内完成，Redis 只存字符串。这不是缺陷：**"Redis 存什么格式"由业务门面单点决定**，比框架替你隐式序列化（换语言/换客户端就读不回来）更可控。

## 2. 五大 operations 速览（本项目用前两个 + expire）

| operations | 典型命令 | 项目 04 用法 | 实证签名（spring-data-redis 4.1.0） |
|-----------|---------|-------------|-----------------------------------|
| `opsForValue()` | GET/SET/INCR | 配额热计数 `demo04:control:quota:me`、工具/历史缓存 | `increment(K)` / `increment(K, long)` → `Mono<Long>`；`get(K)`；`set(K, V, Duration)`（第三参即 TTL） |
| `opsForStream()` | XADD/XRANGE/… | 事件流全部 | 见 §3/§4（`ReactiveStreamOperations` 全集） |
| `opsForHash()` | HSET/HGET | （未用——生产态审批挂起迁 Redis Hash 时用） | — |
| `opsForList()` | LPUSH/BRPOP | （未用——简单队列场景被 Stream 取代） | — |
| `expire(K, Duration)` | EXPIRE | 事件流每次 append 续 24h | `expire(K, Duration)` → `Mono<Boolean>`（javap 实证 `ReactiveRedisTemplate`） |

> **项目 04 的 key 纪律回顾**（[00-需求分析与生产态架构 §3.1]）：控制面 `demo04:control:*`（配额计数）、数据面 `demo04:chat:*`（stream / cache）——模板是同一个，**纪律在 key 前缀上**，不在 Bean 上拆。

## 3. Redis Stream 数据结构本体

**一条 Stream 是什么**：一个 key 之下按**ID 严格单调**排列的条目（entry）序列；每个 entry = **一个 ID + 一组 field-value 对**（Hash 形态）。ID 由 Redis 生成，格式 `毫秒时间戳-序号`（如 `1767620600000-0`）——同毫秒内用序号保证严格递增。**这个"天然单调"就是项目 04 免费拿到的东西**：断线重放坐标不需要自己发明，"给我某点之后的全部"就是 XRANGE 的原生语义。

```mermaid
flowchart TB
    subgraph K["key：demo04:chat:stream:s-mem（一条 Stream）"]
        direction TB
        E1["entry 1767620600000-0<br/>data = 事件JSON(round_start)"]
        E2["entry 1767620600001-0<br/>data = 事件JSON(thought_start)"]
        E3["entry 1767620600002-0<br/>data = 事件JSON(token)"]
        E1 -->|"ID 严格递增<br/>（毫秒-序号，Redis 保证）"| E2 --> E3
    end
    W["XADD 追加<br/>只进队尾"] --> E3
    R1["XRANGE 正序读<br/>（全量/区间）"] -.-> K
    R2["XREVRANGE 倒序读<br/>（取最新一条恢复计数）"] -.-> K
    T["XTRIM / MAXLEN<br/>有界裁剪"] -.-> K
```

**三个兄弟怎么选**（一句话各一条，选型细节在 [教程 01-WebFlux与响应式编程/08-跨服务流与RedisStreams背压 §3]）：

| 结构 | 一句话本质 | 为什么本项目不用 |
|------|-----------|----------------|
| List | 纯 FIFO/LIFO 队列，读走即无 | 无游标语义、无 ID 单调、断线重放要自己记账 |
| Pub/Sub | 即发即失（不落地） | 断线期间的消息永久丢失——重放场景一票否决 |
| **Stream** | 落地的日志流 + ID 单调 + 消费者组 | ✓ 本项目事件流的选型 |

## 4. ReactiveStreamOperations：五组核心操作（全部 javap 实证）

以下签名全部来自 spring-data-redis 4.1.0 的 `org.springframework.data.redis.core.ReactiveStreamOperations<K, HK, HV>`（`HK/HV` 是 field/value 的泛型——本项目都是 `String`）。**先记一个类型关系**：读出来的每条是 `MapRecord<K, HK, HV>`，它 `implements Record<K, Map<HK,HV>>`——`getId()` 拿 Stream ID（`RecordId`）、`getValue()` 拿 field-value 对（javap 实证 `Record` 接口的这两个抽象方法）。

### 4.1 写：XADD（四个 add 变体）

```java
// 实证签名（javap，spring-data-redis 4.1.0）：
// Mono<RecordId> add(K key, Map<HK,HV> map)                     ← 最常用：key + 字段对，ID 自动生成
// Mono<RecordId> add(MapRecord<K,HK,HV>)                        ← 带自定义 ID/记录对象
// Mono<RecordId> add(K key, Map<HK,HV> map, XAddOptions opts)   ← 带选项（MAXLEN 裁剪等）
// Flux<RecordId> add(K key, Publisher<Map<HK,HV>>)              ← 批量：上游 Publisher 逐条 XADD

// XAddOptions（javap 实证）：maxlen(long) / trim(TrimOptions) / makeNoStream() —— 生产有界流的常用组合
```

**项目 04 的用法**（载荷单列约定——Stream 字段是 Hash 形态，业务数据收成 `data` 一列）：

```java
// demo/demo04/store/SessionStreamStore.java（节选，全码见 [项目 04/11-全景默写手册 §6.6]）
public Mono<RecordId> append(String sessionId, AgentEvent event) {
    String json = jsonMapper.writeValueAsString(event);        // Jackson 3 未受检异常，无需 try
    return redis.opsForStream()
            .add(key(sessionId), Map.of("data", json))         // XADD：ID 自动生成（单调免费拿）
            // expire 续期编在 flatMap 里：写成功才续 TTL，失败不续（下次写再补）
            .flatMap(recordId -> redis.expire(key(sessionId), STREAM_TTL).thenReturn(recordId));
}
```

**为什么返回 `Mono<RecordId>` 而不是 `Mono<Void>`**：RecordId 是"已写入"的回执——调用方可以编链"**写成功才下发**"（项目 04 的 `concatMap(sse -> store.append(...).thenReturn(sse))`：真相源先落账，再通知客户端）。这是 Stream 作为"真相源"（而非即发即失通道）的用法分水岭。

### 4.2 读：XRANGE / XREVRANGE（range / reverseRange）

```java
// 实证签名：
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>)                        ← 正序区间读
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>, Limit)                 ← 带 count 上限
// Flux<MapRecord<K,HK,HV>> reverseRange(K key, Range<String>)                 ← 倒序（最新在前）
// Flux<MapRecord<K,HK,HV>> reverseRange(K key, Range<String>, Limit)
//   （另有 range(Class<V>, ...) / reverseRange(Class<V>, ...) 的 ObjectRecord 变体：直接反序列化为对象）

// Range 来自 org.springframework.data.domain：Range.unbounded() 全量 / Range.closed("a","b") 按区间
// Limit 来自 org.springframework.data.redis.connection：Limit.limit().count(n) 截条数
```

**两个语义要点**：① `range` 的区间参数是 **Stream ID 坐标**（字符串形态，如 `"1767620600000-0"`，也接受 `"0"` / `"+"` 这类开闭端点）——生产态"只取某点之后"应传**精确起点**而不是全量扫；学习态事件量小，项目 04 用 `Range.unbounded()` 全量 + 事件 id 过滤（教学优先）。② `reverseRange + next()` 是"取最新一条"的惯用句式——项目 04 的 `currentSeq` 靠它实现**重启后从 Stream 真相恢复会话级计数**。

```java
// SessionStreamStore 的读侧两方法（节选）
public Flux<AgentEvent> replayAfter(String sessionId, long fromEventId) {
    // 读侧不需要 TTL：只读不改——range 出来的 MapRecord 逐条转事件再过滤（学习态全量扫，生产换精确起点）
    return redis.opsForStream()
            // Range.unbounded()：从最老到最新全读（学习态量小）；第二参可传 Limit 截条数
            .<String, String>range(key(sessionId), Range.unbounded())
            // getValue() 拿 field-value 对（Record 接口实证），data 列即事件 JSON
            .map(record -> record.getValue().get("data"))               // 载荷单列约定：data 列即事件 JSON
            .map(json -> jsonMapper.readValue(json, AgentEvent.class))
            .filter(e -> e.id() > fromEventId);                          // 严格大于：断线前收到 N，从 N+1 起
}

public Mono<Long> currentSeq(String sessionId) {
    return redis.opsForStream()
            // 倒序读不用 Limit：只要一条，next() 取第一个元素即止（底层仍会传 LIMIT 1 语义由驱动优化）
            .<String, String>reverseRange(key(sessionId), Range.unbounded())
            .next()                                                      // 倒序第一条 = 最新一条（跳过全量遍历）
            .map(record -> record.getValue().get("data"))
            .map(json -> jsonMapper.readValue(json, AgentEvent.class).id())
            .defaultIfEmpty(0L);                                         // 空流从 0 起发号：不存在的 key 返回空 Flux 而非报错
}
```

### 4.3 元信息与裁剪：size / info / trim / delete

```java
// 实证签名：
// Mono<Long> size(K key)                       ← XLEN：条目数（冒烟验证的好帮手）
// Mono<XInfoStream> info(K key)                ← XINFO STREAM：首尾 ID/长度/组信息（诊断用）
// Mono<Long> trim(K key, long maxlen)          ← XTRIM：裁到最多 maxlen 条（有界流）
// Mono<Long> trim(K key, long maxlen, boolean approximate)
// Mono<Long> delete(K key, RecordId... ids)    ← XDEL：按 ID 删条目（Stream 是"删洞不缩日志"——见下方注意）
```

> **注意（常见误区）**：`XDEL` 只是给条目打删除标记，**日志的磁盘占用要靠 XTRIM/MAXLEN 回收**——"删干净"用 `DEL key` 整键删除。项目 04 用的是"**TTL 24h 自然过期**"（每次 append 续期）：最近活跃会话活得最久，冷会话整键消失，免定时清理。

### 4.4 冒烟验证（redis-cli 对账——验证三出口之外的第四种快乐）

```bash
# 事件是否全落流：XLEN 应等于 SSE 帧数
docker exec demo04-redis redis-cli XLEN demo04:chat:stream:s-mem
# 眼见即所得（String 序列化的红利）：读最新一条
docker exec demo04-redis redis-cli XREVRANGE demo04:chat:stream:s-mem + - COUNT 1
# 全部 key 过一遍纪律审计（只应见到 00 §3.1 表中的模式）
docker exec demo04-redis redis-cli --scan --pattern 'demo04:*'
```

### 4.5 响应式纪律三条（Stream 场景的特有形态）

1. **保序用 `concatMap` 不用 `flatMap`**——事件流的"写入真相源 → 通知客户端"必须按序：`flatMap` 并发订阅会乱序；`concatMap` 逐个订阅、上一个完成才下一个（代价是吞吐，换确定性，流场景值得）。
2. **不旁路订阅**——`doOnNext(x -> store.append(...).subscribe())` 是 fire-and-forget：写入失败你不知道、时序没保证。要"写成功才算数"就把 Mono **编进链**（`concatMap`/`then`），要"失败不影响主流程"（如预取预热）才允许 `.subscribe()` 且必须 `doOnError` 记日志（项目 04 PrefetchService 的 warmUp 是受控范例）。
3. **空流用 `defaultIfEmpty` 显式接住**——`reverseRange` 对不存在的 key 返回空 Flux（不报错），`.next()` 后接 `defaultIfEmpty(0L)` 让"没建过会话"与"从 0 发号"语义合一。

## 5. 消费者组：生产语义（本项目未用，概念级掌握）

Stream 与 List 的分水岭是**消费者组**（Consumer Group）：组内消费带 **pending 列表**（PEL）——消息投递给组内某个消费者后进入 pending，直到 `XACK` 确认；消费者宕机，它的 pending 消息可被 `XAUTOCLAIM` 转移给别的消费者。这是"至少一次投递 + 显式确认"的标准形态（对比 List 的"读走即无"）。**项目 04 的 SSE 事件流刻意不用消费者组**：每帧要"写成功就推给当前连接"，重放/追赶走 XRANGE 按事件 id 过滤——没有"消费确认"的业务语义，引入 PEL 只会增加复杂度。

```mermaid
stateDiagram-v2
    [*] --> pending_list : XADD（新消息）
    pending_list --> delivered : XREADGROUP（组内某消费者领取）
    delivered --> acked : XACK（业务处理成功）
    acked --> [*]
    delivered --> claimed : 消费者宕机/超时<br/>XAUTOCLAIM 转移
    claimed --> delivered : 新消费者重新处理
    note right of delivered
        卡在 delivered 的消息 = pending
        XPending 查看 / XAutoClaim 转移
        ——"至少一次"的代价是
        业务侧必须幂等
    end note
```

spring-data-redis 的响应式 API 对上述全部有对应方法（javap 实证，`ReactiveStreamOperations`）：`createGroup(K, ReadOffset, String)` / `read(Consumer, StreamOffset...)` / `acknowledge(K, String, RecordId...)` / `pending(K, String, Range, long)`（PEL 查询）/ `claim(...)` / `deleteConsumer` / `destroyGroup` / `groups(K)` / `consumers(K, String)`。什么时候你会用到它们：**后台任务分发**（多个 worker 从同一 Stream 领任务、失败重投）——那是长任务异步化（[教程 09-前沿专题/05-超长任务与分布式工作流引擎]）的基建，不是 SSE 重放的场景。

## 6. 项目 04 落地对照：三个方法从原语长出来的路径

| SessionStreamStore 方法 | 用到的原语 | 解决的问题 |
|------------------------|-----------|-----------|
| `append(sid, event)` | `add(key, Map.of("data", json))` + `expire` | 事件持久化 + "写成功才下发"的回执（RecordId）+ 冷会话回收 |
| `replayAfter(sid, from)` | `range(unbounded)` + `filter(id > from)` | 断点重放与多端追赶共用（严格大于语义） |
| `currentSeq(sid)` | `reverseRange(unbounded)` + `next` + `defaultIfEmpty(0)` | 重启后会话级计数从 Stream 真相恢复（状态外置的兑现） |

**设计总原则一句话**：Stream 只被 store 门面摸到——`SessionStreamStore` 是唯一 import `ReactiveStreamOperations` 的业务类，换实现（数据库事件表/精确起点 XRANGE）只动这一个类。

## 7. 生产态升级（本项目学习态未做，路径预埋）

| 升级项 | 现状 | 做法 | 何时触发 |
|--------|------|------|---------|
| 精确起点重放 | 全量 XRANGE + 事件 id 过滤 | 事件 id ↔ Stream ID 做映射（事件 JSON 里多存一列 `recordId`），`range(key, Range.just(startId))` 从断点直扫 | 单会话事件 > 1k |
| 有界流 | TTL 24h 过期 | `add(key, map, XAddOptions.maxlen(10_000).trim(...))`——写入时顺手裁剪 | 长会话成本敏感 |
| 发号全局化 | 进程内 AtomicLong（单实例） | `opsForValue().increment("demo04:chat:seq:{sid}")` 逐事件 INCR | 多实例部署 |
| 消费者组 | 未用 | 见 §5；配 pending 告警 | 后台任务分发场景 |
| 托管 Redis / Cluster | 本机 docker 单机 | 云托管实例 + Cluster 模式（key tag `{sid}` 保证 Stream key 落同槽） | 生产部署 |

## 8. 适用场景与不适用场景

**适用**：① 事件/日志类数据的追加写 + 按序重放（SSE 断线恢复、审计流水、变更流）；② 需要跨进程共享的热状态（计数、缓存，配 TTL）；③ 响应式栈（WebFlux）里的一切 Redis 读写。
**不适用**：① 需要任意字段过滤/二级索引的查询（Stream 只有时间序——那是 DB 的事）；② 即发即失的广播（Pub/Sub 更轻）；③ 强事务语义（Redis 无跨 key 事务回滚，台账真相放 DB——项目 04 配额双层记账正是为此）；④ 单条消息超大（>1MB，Stream 条目膨胀直接拖垮 XRANGE）。

## 9. 回归验证（读完自测）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 能说出 ReactiveRedisTemplate 不阻塞的两层机制 | Lettuce 多路复用 + Publisher 声明式订阅 |
| 2 | 能默写 String 序列化模板的定制代码 | §1 的 Bean（四类序列化中 key/value 两类是本项目关键） |
| 3 | 能说出 Stream entry 的两要素与 ID 形态 | ID（毫秒-序号，严格单调）+ field-value 对 |
| 4 | 五组操作各举一个项目 04 落点 | add→写流回执 / range→replayAfter / reverseRange→currentSeq / size→XLEN 冒烟 / expire→24h 续期 |
| 5 | 能说出消费者组与 SSE 重放的选型分界 | pending 确认语义 vs "写成功就推"（本项目后者） |
| 6 | 响应式纪律三条可复述 | concatMap 保序 / 不旁路订阅 / defaultIfEmpty 接空流 |

**下一步深挖**：Stream 的集群分片与内存治理 → [15-AIInfra与推理部署]（部署侧）；事件流的协议演进与版本化 → [教程 01-WebFlux与响应式编程/08-跨服务流与RedisStreams背压 §6]；项目内全部落地代码 → [项目 04/11-全景默写手册 §6.6]。
