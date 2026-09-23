# 附录 20：Redis Reactive 技术 — 02-Stream 事件流（Agent 对话事件的重放底座）

> **定位**：从零讲透 Redis **Stream**——它是什么、ID 为什么天然单调、写/读/裁剪三组原语、消费者组的生产语义，并落成你在 test20 里**真正需要的那个场景**：Agent 流式对话（Spring AI 2.0 的 `ChatClient` 逐 token 吐字）的事件留底与断线重放。**工程底座（本篇自带，零外部依赖）**：`test20` 文件夹建 Spring Boot 4.1 工程（包根 `demo.test20`、端口 8081、单 profile `test20`），pom 依赖 = `spring-boot-starter-webflux` + `spring-boot-starter-data-redis-reactive`（+ 场景需要的 `spring-ai-starter-model-openai`，配 `spring-ai-bom:2.0.0`）；yaml 配 `spring.data.redis.host/port` 指向本机 `redis-lab` 容器（`docker run -d --name redis-lab -p 6379:6379 redis:7`）。Redis 模板直接注入自动装配的 `ReactiveStringRedisTemplate`（键值全字符串，`redis-cli` 眼见即所得）。
>
> **API 口径**：spring-data-redis 4.1.0，javap 实证处逐条标注；Spring AI 2.0 只出现在场景语境（事件从哪来），其 API 以 [附录 05-SpringAI2-API基准] 为准。

---

## 1. 从零说起：为什么"重放"需要一个专门的队列结构

**场景**：Agent 的一轮对话是一串事件（开始 → 逐 token → 结束），以 SSE 推给前端。前端网络一抖断线 30 秒——**断线期间的 token 去哪了**？三个候选：

| 结构 | 断线补发 | 一票否决项 |
|------|---------|-----------|
| 内存 List | 要自己记账 + 进程重启全丢 | 无单调 ID、无落地 |
| Pub/Sub | ❌ 即发即失，断线期间消息永久丢失 | 广播场景一票否决 |
| **Stream** | ✓ 落地日志流 + **ID 天然单调** + 区间读原生支持 | ——本篇主角 |

**Stream 的本体（一句话）**：一个 key 之下按 **ID 严格单调**排列的条目序列；每个 entry = **一个 ID + 一组 field-value 对**（Hash 形态）。ID 由 Redis 自动生成，格式 `毫秒时间戳-序号`（如 `1767620600000-0`），同毫秒内用序号保证**全序严格递增**。

```mermaid
flowchart TB
    subgraph K["key：test20:stream:chat:{sessionId}（一个会话一条流）"]
        direction TB
        E1["entry 1767620600000-0<br/>data = 事件JSON(round_start)"]
        E2["entry 1767620600001-0<br/>data = 事件JSON(token, 你)"]
        E3["entry 1767620600002-0<br/>data = 事件JSON(token, 好)"]
        E1 -->|"ID 严格递增<br/>（毫秒-序号，Redis 保证）"| E2 --> E3
    end
    W["XADD 追加<br/>只进队尾"] --> E3
    R1["XRANGE 正序区间读<br/>（重放/追赶）"] -.-> K
    R2["XREVRANGE 倒序读<br/>（取最新一条）"] -.-> K
    T["XTRIM / MAXLEN / TTL<br/>有界回收"] -.-> K
```

**这个"天然单调"就是重放的全部秘密**："把断点之后补给我" = 一次区间读；"这个会话处理到哪了" = 最新一条的 ID。不需要自己发明游标。

## 2. 写：XADD（四个 add 变体 + 有界选项）

javap 实证签名（`ReactiveStreamOperations<K,HK,HV>`，HK/HV 是 entry 字段对的泛型）：

```java
// 实证签名：
// Mono<RecordId> add(K key, Map<HK,HV> map)                     ← 最常用：key + 字段对，ID 自动生成
// Mono<RecordId> add(MapRecord<K,HK,HV> record)                 ← 带记录对象（可自定义 ID）
// Mono<RecordId> add(K key, Map<HK,HV> map, XAddOptions opts)   ← 带选项
// Flux<RecordId> add(K key, Publisher<Map<HK,HV>>)              ← 批量：上游 Publisher 逐条 XADD

// XAddOptions（javap 实证）：maxlen(long) / trim(TrimOptions) / makeNoStream() —— 写入侧顺手裁剪（有界流）
```

**两个关键认知**：① **返回 `Mono<RecordId>` 不是 `Mono<Void>`**——RecordId 是"已写入"的回执（`getValue()` = `"毫秒-序号"` 字符串），你靠它编链"**写成功才通知下游**"：事件先落流（真相源），再推给前端；② **保序责任在调用方**——`add` 单条无序问题，但"逐事件写流"若用 `flatMap` 并发订阅，写入顺序就乱；保序用 `concatMap`（见 §5 纪律）。

## 3. 读：XRANGE / XREVRANGE 与元信息

javap 实证签名：

```java
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>)            ← 正序区间读
// Flux<MapRecord<K,HK,HV>> range(K key, Range<String>, Limit)     ← 带 count 上限
// Flux<MapRecord<K,HK,HV>> reverseRange(K key, Range<String>)     ← 倒序（最新在前）
// Flux<MapRecord<K,HK,HV>> reverseRange(K key, Range<String>, Limit)
// Mono<Long> size(K key)                ← XLEN 条目数
// Mono<XInfoStream> info(K key)         ← XINFO STREAM 诊断
// Mono<Long> trim(K key, long maxlen)   ← XTRIM 裁剪
// Mono<Long> delete(K key, RecordId...) ← XDEL（注意：打删除标记，内存回收靠 trim/TTL）

// Range：org.springframework.data.domain.Range —— unbounded() 全量 / just(id) 精确起点 / closed(a,b) 区间
// Limit：org.springframework.data.redis.connection.Limit —— Limit.limit().count(n)

// MapRecord 实证：implements Record<K, Map<HK,HV>> —— getId() 拿 RecordId、getValue() 拿字段对
// RecordId 实证：getTimestamp()/getSequence()/getValue()
```

**两个语义要点**：① 区间参数是 **Stream ID 坐标**（`"0"` 到 `"+"` 全量，也可传精确 ID）——量大后"断点之后"传精确起点直扫，不全量过滤；② `reverseRange + next()` 是"取最新一条"惯用句式。

## 4. 完整可运行示例：对话事件流（写入 → 重放 → 恢复坐标）

**场景闭环**：`ChatService` 在 Agent 每轮对话中，把**每个事件**（round/token/end…）先 XADD 进该会话的流、再推给前端；前端断线重连时带上"最后收到的 ID"，服务端区间读补发。事件 JSON 本体由 record + `JsonMapper`（Boot 4.1 自动装配 `tools.jackson.databind.json.JsonMapper`，javap 实证）序列化。

```java
// test20/src/main/java/demo/test20/store/ChatEventStream.java
package demo.test20.store;

import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
        // Map.of 组装演示事件：真实场景由事件 record + JsonMapper 序列化（禁手写 JSON 字符串）

/**
 * 会话事件流门面：写 / 补发 / 最新坐标 三动作。
 * key：test20:stream:chat:{sessionId}（一会话一条流）；载荷单列：field "data" = 事件 JSON。
 */
@Service
public class ChatEventStream {

    // 24h 无写入整键过期：流是"热近期对话"的底座，冷会话自然回收（免定时清理；持久真相在数据库）
    private static final Duration STREAM_TTL = Duration.ofHours(24);

    private final ReactiveStringRedisTemplate redis;
    // JsonMapper 由 Boot 自动装配（Jackson 3）：事件对象 → JSON 字符串的唯一出口
    private final JsonMapper jsonMapper;

    public ChatEventStream(ReactiveStringRedisTemplate redis, JsonMapper jsonMapper) {
        // 两个依赖两种职责：redis 管流读写、jsonMapper 管事件序列化——门面把两者封在三个方法后面
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    private String key(String sessionId) {
        // 一会话一条流：流粒度 = 重放粒度（全塞一条大流会让各会话的补发互相干扰）
        return "test20:stream:chat:" + sessionId;
    }

    /**
     * 落一个事件（通用：事件对象先序列化成 JSON 再进流；type 字段等由你自己的事件 record 承载）。
     * 返回 RecordId 回执：调用方编链"写成功才推给前端"。
     */
    public Mono<RecordId> append(String sessionId, Object eventRecord) {
        // 参数收 Object（事件 record）：门面不关心事件类型，只负责对象→JSON→单列 data
        String json = jsonMapper.writeValueAsString(eventRecord);   // Jackson 3 未受检异常，无需 try
        return redis.opsForStream()
                .add(key(sessionId), Map.of("data", json))
                // 写成功才续 TTL：失败不续（下次写再补）
                .flatMap(id -> redis.expire(key(sessionId), STREAM_TTL).thenReturn(id));
    }

    /**
     * 断线补发：只回"位置之后"的事件。afterEventId 是业务侧游标
     * （推荐直接用 Stream ID：调用方把 append 返回的 RecordId.getValue() 记下来，重连时传回）。
     */
    public Flux<String> replayAfter(String sessionId, String afterStreamId) {
        // 返回 Flux<String>（JSON 原文而非对象）：反序列化职责留在消费侧，门面只管搬字节
        // 精确起点语义：afterStreamId 为 null = 全量；否则从该 ID 之后直扫（Redis 原生区间，无需全量过滤）
        Range<String> range = afterStreamId == null
                ? Range.unbounded()
                : Range.just(afterStreamId);    // just = 从这个 ID 起（配合业务端"严格大于"语义按需调整开闭）
        return redis.opsForStream()
                .<String, String>range(key(sessionId), range)
                // getValue() 拿字段对（Record 接口实证），data 列即事件 JSON
                .map(r -> r.getValue().get("data"));
    }

    /** 该会话流的最新 Stream ID（重连端初始化游标 / 运维核对用）。 */
    public Mono<String> latestId(String sessionId) {
        return redis.opsForStream()
                .<String, String>reverseRange(key(sessionId), Range.unbounded())
                .next()                                  // 倒序第一条 = 最新一条
                .map(r -> r.getId().getValue())          // RecordId.getValue() = "毫秒-序号"
                .defaultIfEmpty("");                     // 空流显式接住（key 不存在不报错，返回空 Mono）
    }

    /** 流长度（冒烟对账：应等于已推送给前端的事件帧数）。 */
    public Mono<Long> size(String sessionId) {
        // XLEN 是 O(1)：Stream 头部记着长度，不像 List 要遍历——对账可以放心高频调
        return redis.opsForStream().size(key(sessionId));
    }
}
```

```java
// test20/src/main/java/demo/test20/controller/ChatEventController.java —— curl 即验（不调模型也能走通全流程）
package demo.test20.controller;

import demo.test20.store.ChatEventStream;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/** 对话事件流验证端点：手动制造事件 → 补发 → 最新坐标。 */
@RestController
@RequestMapping("/test20/chat-events")
public class ChatEventController {

    private final ChatEventStream stream;
    // 字段名收短为 stream：调用处读作"事件流.append(...)"

    public ChatEventController(ChatEventStream stream) {
        // 构造器注入：壳对 Redis 零依赖（stream 摸模板，壳只摸 stream）
        // 构造器注入：final 字段不可变、可替换（响应式门面在 store 层，壳只转发）
        this.stream = stream;
    }

    // 手动落一个事件（模拟 Agent 产出；真实场景在 ChatService 的事件链上逐帧调用 append）
    // 三个 defaultValue 参数：不带参也能 POST——冒烟脚本最短路径
    @PostMapping("/{sessionId}")
    public Mono<String> append(@PathVariable String sessionId,
                               @RequestParam(defaultValue = "token") String type,
                               @RequestParam(defaultValue = "hello") String content) {
        return stream.append(sessionId, Map.of("type", type, "content", content, "at", System.currentTimeMillis()))
                .map(id -> "appended: " + id.getValue());
    }

    // 断线补发：after 传上次最后看到的 Stream ID（不传 = 全量）
    // after 可选：不传 = 全量回放（新设备首次进入），传 = 断点补发——两种模式共用一个端点
    @GetMapping("/{sessionId}")
    public Flux<String> replay(@PathVariable String sessionId,
                               @RequestParam(required = false) String after) {
        return stream.replayAfter(sessionId, after);
    }

    // latest 是重连端初始化游标的来源："我从最新开始听，历史另拉"——两段式同步的第一段
    @GetMapping("/{sessionId}/latest")
    public Mono<String> latest(@PathVariable String sessionId) {
        // 空流返回空串：前端拿空串即知"从零开始听"
        return stream.latestId(sessionId);
    }

    // size 与 redis-cli XLEN 同源：对账出口（帧数对不上 = 写流链路有丢）
    @GetMapping("/{sessionId}/size")
    public Mono<Long> size(@PathVariable String sessionId) {
        return stream.size(sessionId);
    }
}
```

**验证**（五步走完写/补发/坐标/对账）：

```bash
# ① 写三个事件（模拟一轮对话的三帧）
curl -s -X POST "localhost:8081/test20/chat-events/s-1?type=round&content=start"
curl -s -X POST "localhost:8081/test20/chat-events/s-1?type=token&content=你好"
curl -s -X POST "localhost:8081/test20/chat-events/s-1?type=round&content=end"
# 各次预期输出：appended: 1767xxxxxxxx-x（Stream ID，毫秒-序号）

# ② 全量回放
curl -s "localhost:8081/test20/chat-events/s-1"
# 预期输出：三条事件 JSON 按写入顺序排出

# ③ 断点补发：把 ① 输出的第二个 ID 传给 after → 只回它之后的事件
curl -s "localhost:8081/test20/chat-events/s-1?after=<第二个ID>"
# 预期输出：只有第三条（round,end）

# ④ 最新坐标 + 长度对账
curl -s "localhost:8081/test20/chat-events/s-1/latest"   # 预期：第三条的 ID
curl -s "localhost:8081/test20/chat-events/s-1/size"     # 预期：3
docker exec redis-lab redis-cli XLEN test20:stream:chat:s-1
# 预期输出：3（redis-cli 与 size() 同源对账）

# ⑤ 重启应用再 ③④——结果不变（真相在 Redis 不在 JVM，这就是"重启可重放"）
```

失败排查：补发把边界事件也回了 → `Range.just(id)` 是**含起点**的区间（业务要"严格大于"时改传下一条 ID，或读后在业务侧过滤）；`latest` 空 → 流没数据（先 ①）；写入乱序 → 真实事件链上用了 `flatMap` 并发 add（§5 纪律 1）。

**接入真实对话**：在 Spring AI 的流式链上逐帧落流——`client.prompt().stream().content()` 产出的每个增量 `concatMap` 进 `append` 后再下发（"写成功才推"），`round_end` 后 `latestId` 存为该会话游标。事件 record 与流式编排的完整形态见你的 test20 工程实践（本篇刻意保持不依赖 Spring AI 的 API 细节）。

## 5. 响应式纪律三条（Stream 场景特有）

1. **保序用 `concatMap` 不用 `flatMap`**——"XADD 落流 → 推给前端"必须按序：`flatMap` 并发订阅会乱序；`concatMap` 逐个订阅、上一个完成才下一个。
2. **不旁路订阅**——`doOnNext(x -> stream.append(...).subscribe())` 是 fire-and-forget：写失败你不知道、时序无保证。"写成功才算数"就把 Mono **编进链**；"失败不影响主流程"（缓存预热类）才允许独立 `.subscribe()` 且带 `doOnError`。
3. **空流显式接住**——对不存在的 key，`range/reverseRange` 返回**空 Flux**（不报错）：`latestId` 用 `defaultIfEmpty("")` 把"没建过流"翻译成明确语义。

## 6. 消费者组：先会选型，再学用法

**Stream 与 List 的分水岭是消费者组（Consumer Group）**：组内消费带 **pending 列表（PEL）**——消息投给组内某消费者后进 pending，`XACK` 确认才算消费完成；消费者宕机，pending 消息可 `XAUTOCLAIM` 转移。这是"**至少一次投递 + 显式确认**"，代价是业务必须幂等。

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

**SSE 重放场景刻意不用消费者组**：每帧"写成功就推给当前连接"，重放走 XRANGE 按坐标补——没有"消费确认"的业务语义，引入 PEL 只添复杂度。**什么时候你会需要它**：后台任务分发（多 worker 领任务、失败重投）——javap 实证的响应式 API 全套在 `ReactiveStreamOperations`：`createGroup(K, ReadOffset, String)` / `read(Consumer, StreamOffset...)` / `acknowledge(K, String, RecordId...)` / `pending(K, String, Range, long)` / `claim(...)` / `destroyGroup`。场景真落到那一步再回来拼装。想深入 BLOCK 阻塞读的实现机制、与 Pub/Sub 的正面对决、多实例广播扇出 → [附录 20/04-Stream阻塞消费与多实例扇出]。

## 7. 生产态升级（预埋路径）

| 升级项 | 本篇现状 | 做法 | 触发时机 |
|--------|---------|------|---------|
| 精确起点重放 | `Range.just`（已具备） | 调用方持久化每次的 RecordId 字符串做游标 | 默认就该这样做 |
| 有界流 | TTL 24h 整键过期 | `add(..., XAddOptions.maxlen(10_000))` 写入侧裁剪 | 长会话控内存 |
| 消费者组 | 未用 | §6 API 拼装 + pending 告警 | 任务分发场景 |
| 托管/Cluster | 本机 docker 单机 | 云托管；Cluster 用 hash tag `{sessionId}` 保同槽 | 生产部署 |

## 8. 适用与不适用

**适用**：事件/日志的追加写 + 按位置重放（SSE 断线补发、审计流水、增量同步）；跨进程共享的时序状态。
**不适用**：按任意字段过滤的查询（Stream 只有时间序——用数据库）；即发即失广播（Pub/Sub 更轻）；强事务（台账真相放关系库）；单条 MB 级大消息（先落对象存储，流里放引用）。

## 9. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 三兄弟选型一票否决项说得出口 | Pub/Sub 丢消息 / 内存 List 无落地（§1 表） |
| 2 | Stream entry 两要素与 ID 形态 | ID（毫秒-序号，严格单调）+ field-value 对（§1） |
| 3 | XADD 四变体与 RecordId 的意义 | "已写入"回执 → 写成功才通知（§2） |
| 4 | 补发示例五步 curl 全过 | §4 验证（含重启不变） |
| 5 | 消费者组选型判断 | SSE 重放不用组；任务分发才用（§6） |
| 6 | 响应式纪律三条 | concatMap 保序 / 不旁路订阅 / 空流接住（§5） |

**延伸阅读（可选，非前置）**：事件协议如何设计 → [附录 05-SpringAI2-API基准] 与 [教程 01-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]。
