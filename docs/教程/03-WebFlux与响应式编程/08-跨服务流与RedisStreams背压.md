# 跨服务流与 Redis Streams 背压：Sinks 的边界之外

> **定位**：本系列第 08 篇（教程 03-WebFlux与响应式编程/08-跨服务流与RedisStreams背压）（前置：[教程 03-WebFlux与响应式编程/03-Sinks详解]、[教程 03-WebFlux与响应式编程/02-背压与流量控制]）。前三篇的 Sinks 方案有一个隐含前提——**生产者与消费者在同一个 JVM 里**。本文讲清这个边界在哪里、跨出去之后怎么办：粘性路由 vs 跨实例广播的架构抉择、流式推送三路线的最小实现递进实战、Redis Streams 的 Consumer Group 模型、**"Redis 里怎么做背压"的三档实现**、以及与 EventBus/Kafka/RSocket 的横向对照。API：spring-data-redis 4.1.0 的 `ReactiveStreamOperations` 已本地 jar 实证。


## 1. Sinks 的边界：多实例部署的第一道裂缝

[13-Sinks详解 §7] 的"每会话一个 sink + `ConcurrentHashMap`"在单实例下完美工作。但上 K8s 后：

先看 Pod A 侧——提问与生产循环落在这里：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    LB1["负载均衡器"] -->|"提问 POST 落到 A"| L["LLM 生产循环<br/>（Pod A）"]
    L --> M1["sessionSinks Map<br/>u1 的 sink 在这里（Pod A）"]
```

再看 Pod B 侧——u1 的 SSE 连接落在这里，但 Map 里没有 u1：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    LB2["负载均衡器"] -->|"SSE GET 落到 B"| S["SSE 连接：u1 的页面<br/>（Pod B）"]
    S -.->|"asFlux() 订阅的是 B 的 Map：空流"| M2["sessionSinks Map<br/>没有 u1（Pod B）"]
```

两张图合看：token 发进 A 的内存，B 上的订阅者收到的只有空流——两条路径在各自 Pod 内闭环、彼此永远碰不上。裂缝不在代码（两边都"正确"），在"一份 Map 管不了两个进程"。解法只有两条路：

| 方案 | 原理 | 代价 | 适用 |
|---|---|---|---|
| **粘性路由**（Session Affinity） | 负载均衡按 `sessionId` 哈希，同一会话的所有请求固定打到同一 Pod，Sinks 方案原样有效 | Pod 扩缩容/宕机时会话重连；单 Pod 承载其哈希段全部会话 | **默认首选**：零新增组件、零额外延迟 |
| **跨实例广播** | 消息经外部 broker（Redis Streams/Pub-Sub）中转，任意 Pod 可消费 | 一跳网络延迟 + broker 运维 + 序列化 | 无状态多实例、SSE 断线重连跨 Pod 补偿、多团队消费同一事件流 |

**架构师默认决策**：先粘性路由跑通，只在两个明确信号出现时升级广播——①扩缩容频繁导致会话大面积重连；②同一事件流需要**多实例/多团队**消费（如"LLM 输出流"同时喂 SSE 网关 + 审计服务 + 评估采样器）。

这两条架构抉择落到实现层，就是 §7 实战的三条**路线**——按规模递进，每条路线都有"能写出来的最小编码 + curl 验证"：

| 路线 | 思想 | 对应上面的抉择 | 升级信号（换下一路线的时机） |
|---|---|---|---|
| **路线一：进程内直推 + 落地日志兜底** | 实时帧由写路径在进程内直接推给连接，每一帧同时落地日志（Stream），断线/迟到的人从日志补拉 | 粘性路由下的标准形态 | 多实例部署：写请求与连接落在不同实例，直推够不着 |
| **路线二：落地日志 + 跨实例信号** | 帧落地日志，Pub/Sub 只发零载荷信号，每个实例常驻听信号、本地有连接才读日志增量推 | 跨实例广播的 Redis 最小实现 | 业务发布频率与连接规模互相拖累（业务实例兼着连接职责） |
| **路线三：业务与连接层分离** | 业务只管投队列，连接网关只管消费+推连接，两组件唯一接口是队列 | 广播的组织解耦终态（生产态 = 业务集群 + Kafka + 推送网关集群） | ——（终态形态） |

三条路线的共同底座是**落地日志**：路线一"先落地后推送"、路线二"帧只从日志流出"、路线三"队列即日志"——不管走到哪条路线，帧都有真相源，断线/迟到/重启都能补。§2 起先讲清这个底座为什么选 Redis Streams，§7 按路线一→二→三各配最小实现。

## 2. 为什么是 Redis Streams 而不是 Pub/Sub

Redis 有两个"发布订阅"能力，语义差异正好对应 Sinks 家族的两个成员：

| Redis 能力 | 语义 | ≈ Sinks 的谁 |
|---|---|---|
| **Pub/Sub**（SUBSCRIBE/PUBLISH） | 发了就没了：无订阅者=丢，断线=丢，无重放 | `multicast().directBestEffort()`（无 replay 版） |
| **Streams**（XADD/XREADGROUP） | 持久日志：消费组各自有游标，没 ACK 的进 PEL 可重投，可回溯历史 | `replay().limit(n)` + 消费组 + 确认机制 |

Agent 场景的基本盘是 Streams（断线重连要补历史、消费要可确认），Pub/Sub 只适合"丢了无所谓"的心跳/通知。一个重要的例外用法见 §7.2 路线二：Pub/Sub 可以**降级为传令兵**——频道里只发"有新帧了"的零载荷信号，业务内容永远从 Stream 读，"发了就没了"的短处只伤实时性、不伤数据。

## 3. Consumer Group：Streams 的核心模型

实证 API（spring-data-redis 4.1.0，`org.springframework.data.redis.core.ReactiveStreamOperations`，经 `ReactiveRedisTemplate.opsForStream()` 获得）：

```java
// 读：消费组 + 拉取语义
public Flux<MapRecord<K, HK, HV>> read(Consumer, StreamReadOptions, StreamOffset<K>...);
// 写：XADD，永不阻塞（可带 MAXLEN 裁剪选项）
public Mono<RecordId> add(K key, Map<? extends HK, ? extends HV> body, XAddOptions);
public Flux<RecordId> add(K key, Publisher<? extends Map> bodyPublisher);   // Flux 直灌
// 确认与重投
public Mono<Long> acknowledge(K key, String group, String... recordIds);
public Flux<MapRecord<K, HK, HV>> claim(K key, String group, String consumer,
                                        Duration minIdleTime, RecordId... ids);   // 认领僵尸消息
```

**规格参考**（spring-data-redis 4.1.0 javap 实证）——这张表回答：核心五方法各传什么参数、返回什么、Redis 命令是什么：

| 方法 | 参数 | 返回值 | 对应命令/语义 |
|---|---|---|---|
| `read(Consumer, StreamReadOptions, StreamOffset<K>...)` | 消费者（组名+消费者名）/ 读选项 / 流+起始偏移（可多流） | `Flux<MapRecord<K,HK,HV>>` | XREADGROUP 消费组拉取；另有 7 个重载（无选项版/独立消费版/`ObjectRecord` 映射版） |
| `add(K, Map<HK,HV>, XAddOptions)` | 流 key / 字段体 / 追加选项 | `Mono<RecordId>` | XADD；无选项版 `add(K, Map)`；批量直灌 `add(K, Publisher<Map>)` 返回 `Flux<RecordId>` |
| `acknowledge(K, String group, String... recordIds)` | 流 / 组 / 记录 id（另有 `RecordId...` 变体） | `Mono<Long>`（确认条数） | XACK：从 PEL 移除 |
| `claim(K, String group, String consumer, Duration minIdleTime, RecordId...)` | 组 / 接手消费者 / 闲置阈值 / 目标记录 | `Flux<MapRecord<K,HK,HV>>` | 认领闲置超时的 pending 消息（另有 `XClaimOptions` 变体） |
| `size(K)` | 流 key | `Mono<Long>` | XLEN |

消费组管理同接口已实证：`createGroup(K, String)` / `createGroup(K, ReadOffset, String)` / `destroyGroup(K, String)`（返回 `Mono<String>`）、`pending(...)` 四重载查 PEL。

辅助类型速查（同批 javap 实证）：

| 类型 | 工厂/链式方法 | 说明 |
|---|---|---|
| `StreamReadOptions` | `.empty()` 起步 → `.count(long)` / `.block(Duration)` / `.noack()` / `.autoAcknowledge()` | `count`=单次拉取量；`noack`=读完不进 PEL（丢失确认语义，慎用） |
| `StreamOffset` | `.create(K, ReadOffset)`；快捷 `.latest(K)` / `.fromStart(K)` | "流 + 从哪读"定位 |
| `ReadOffset` | `.lastConsumed()` / `.latest()` / `.from(String)` / `.from(RecordId)` | `lastConsumed()`=消费组场景"只读未投递过的新消息" |
| `Consumer` | `.from(String group, String consumerName)` | 消费组 + 组内消费者名 |
| `XAddOptions` | `.maxlen(long)` / `.approximateTrimming(boolean)` / `.nomkstream(boolean)` | 追加选项；`approximateTrimming`=近似裁剪（不精确到 n 但省去全扫描，更快） |
| `MapRecord` | `.getId()` → `RecordId`、`.getValue()` → `Map<HK,HV>` | 单条记录的字段访问（继承自 `Record` 接口） |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    P["生产者 Pod A<br/>XADD"] --> R[("Redis Stream<br/>agent:events<br/>持久日志")]
    R -- "XREADGROUP COUNT n" --> C1["消费组 agents<br/>消费者 pod-1"]
    R -- "独立游标" --> C2["消费组 auditors<br/>消费者 audit-1"]
    C1 -- "处理完成 XACK" --> R
    C1 -. "没 ACK → PEL 待 claim 重投" .-> R
```

关键性质：**每个消费组独立游标**（agents 组和审计组各自消费全量、互不干扰——一个"广播"两个"单播"语义兼得）；**组内消费者分摊**（水平扩容消费能力）；**PEL（Pending Entries List）**记录已分发未 ACK 的消息，Pod 崩溃后由其他消费者 `claim` 认领——这三样是 Sinks 完全给不了的消息队列能力。

## 4. 核心问题：Redis Streams 有背压吗？

精确答案分三层——**消费端有"拉模型"，生产端零背压反馈，协议层不存在 request(n) 传播**：

| 层 | Redis Streams 行为 | 对照 Reactor |
|---|---|---|
| 生产端 | `XADD` 永不阻塞，写多快收多快，Stream 无限增长 | 没有 `FAIL_OVERFLOW`；需 `XADD MAXLEN ~` 手工裁剪 ≈ `onBackpressureBuffer(n, DROP_OLDEST)` |
| 消费端 | `XREADGROUP COUNT n BLOCK ms`：**一次拉 n 条，处理完再拉** | `COUNT` 就是**手工版 request(n)**；拉模型保证慢消费者天然不被打爆（对比 EventBus 的推模型） |
| 确认端 | 处理完 `XACK`；未 ACK 进 PEL 可重投 | Reactor 无对应——这是 at-least-once 语义，消息队列特有 |

Reactive Streams 的 `request(n)` 会**一路传播到生产者让它停**；Redis Streams 的生产者永远不知道下游积压了。所以"要不要在 Redis 上做背压"是一个**按数据性质决策**的问题：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    S["Redis Streams 背压决策"] --> Q1{"数据可丢?"}
    Q1 -->|"是：token/进度/状态"| A1["不做背压<br/>MAXLEN 裁剪 + 消费端只看最新"]
    Q1 -->|"否：审计/计费/审批"| Q2{"消费会持续慢于生产?"}
    Q2 -->|"否（如 LLM token 级速率）"| A2["仅加滞后监控<br/>XLEN vs PEL 告警"]
    Q2 -->|"会"| A3["档位1：有界并发 + ACK 驱动"]
    A3 --> Q3{"生产者必须被反压?"}
    Q3 -->|"否"| D["完成（90% 场景到此）"]
    Q3 -->|"是：不可丢且不可裁剪"| A4["档位3：信用计数器<br/>或评估 RSocket"]
```

Agent 场景的真实画像：LLM 生产 token 是"人打字级"速度，Redis 又是持久缓冲——**大多数 Agent 项目只需要档位 1（消费端背压）**，生产端给 `MAXLEN` 保护即可。别过度设计。

## 5. 背压三档实现（全实证 API）

### 档位 1：消费端背压——有界并发 + ACK 驱动（90% 场景）

核心思想：**"在飞的最多 n 条，ACK 完才继续拉"**——这就是消息队列世界的 `request(n)`：

```java
// Spring Boot 4.1.0 + spring-data-redis 4.1.0（需添加 spring-boot-starter-data-redis 依赖）
var ops = reactiveRedisTemplate.opsForStream();

ops.read(Consumer.from("agents", "pod-1"),
         StreamReadOptions.empty().count(16),              // 每批最多 16 条 ≈ request(16)
         StreamOffset.create("agent:events", ReadOffset.lastConsumed()))
   .flatMap(rec -> handle(rec)                             // 业务处理（非阻塞 Mono）
           .then(ops.acknowledge("agent:events", "agents", rec.getId()))
           .onErrorResume(e -> Mono.empty()),              // 失败不 ACK → 留 PEL 待重投
       8)                                                  // ← 在飞上限 8：背压的阀门
   .subscribe();
```

三个旋钮构成全部背压：`COUNT`（批大小）、`flatMap` 第二参（并发阀门，呼应 [教程 03-WebFlux与响应式编程/06-线程模型与调度器 §4] 的并发编排——**同一套心智在消息队列里复用**）、ACK（完成语义）。要 `request(1)` 语义就换 `concatMap`。

僵尸消息兜底（Pod 崩溃后没人 ACK 的消息）：

```java
ops.claim("agent:events", "agents", "pod-1",
          Duration.ofMinutes(5))      // 认领闲置超 5 分钟的 pending 消息
   .flatMap(rec -> handle(rec).then(ops.acknowledge(...)));
```

### 档位 2：生产端保护——防打爆 Redis，而非真背压

```java
// 写入侧：MAXLEN 有界裁剪（approximate 裁剪更快）
ops.add("agent:events",
        Map.of("sid", sessionId, "type", "token", "v", token),
        RedisStreamCommands.XAddOptions.maxlen(10_000).approximateTrimming(true));

// 滞后监控：流长度 vs 消费组 pending 数，持续增长 → 告警/业务降级
ops.size("agent:events");
```

消费滞后时的正确动作是**业务降级**（砍流式粒度、换便宜模型），而不是试图让生产者等——跨进程通知不到它，除非上档位 3。

### 档位 3：真·端到端背压——生产者必须被反压时

- **信用计数器（手工版 request(n)）**：消费方处理完往 `agent:credit` 计数器 `INCR`；生产方每次 `XADD` 前 Lua 原子 `DECR`，到 0 就挂起。能做，但竞态/原子性全自己管——**只有"不可丢且不可裁剪的强契约"场景才值得**
- **换协议**：协议级背压传播只有 **RSocket**（把 `request(n)` 写进网络协议的主流技术）。Agent 推流为它做整体改造通常不划算，优先重新审视是否真的需要端到端背压

## 6. 横向对照：EventBus / Kafka / RSocket

把本系列出现过的所有"通知/流"机制放进一张表（EventBus 是从传统 Java 带过来的常见问题）：

| 维度 | EventBus（Guava/Spring 事件） | Sinks（进程内） | Redis Streams | Kafka | RSocket |
|---|---|---|---|---|---|
| 跨进程 | ✗ | ✗ | ✓ | ✓ | ✓ |
| 消费模型 | **推**（回调） | 拉+背压协议 | 拉模型（COUNT 手工合成） | 拉+有界预取 | **拉+协议级背压** |
| 慢消费者保护 | 无（同步阻塞发布者 / 异步无界堆积） | 四策略显式选择 | COUNT+并发阀门 | fetch/max.poll 限流 | request(n) 原生 |
| 重放/断线补偿 | ✗ | replay 系可补 | 持久日志+游标回溯 | 持久日志+offset 回溯 | 应用层自建 |
| at-least-once 确认 | ✗ | ✗ | PEL+XACK | offset 提交 | 应用层 |
| 组合能力（flatMap/timeout） | ✗（回调即终点） | ✓ 全套算子 | ✓（reactive API 返回 Flux） | ✓（reactive-kafka） | ✓ |

**EventBus 为什么不够**：它是"通知机制"——推模型无背压（慢 listener 拖垮发布者或无界堆积）、异常被框架吞掉、无终态语义、无法组合。**Sinks 是"通知 + 流量契约 + 组合能力"**。而跨出进程后，"流量契约"就要像 §5 那样手工合成——这就是本篇存在的理由。「Kafka 深水区？→ [教程 07-Kafka事件骨干/00-Kafka全景与核心概念]（00-09 全 10 篇）」

## 7. 实战：流式推送三路线递进

三条路线各配"能写出来的最小编码 + curl 验证"，按规模递进走一遍。工程口径：以下示例沿用一个独立的最小实操工程（包根 `demo.test20`、端口 8081/8082，pom = `spring-boot-starter-webflux` + `spring-boot-starter-data-redis-reactive`，本机 `docker run -d --name redis-lab -p 6379:6379 redis:7`）——读者抄的是类与逻辑，包名与路由前缀按自己工程调整。

### 7.1 路线一：进程内直推 + 落地日志兜底

#### 7.1.1 思想（先看图再写码）

**路线一**：**实时帧由写路径在进程内直接推给连接，每一帧同时落地到日志（Redis Stream），断线/迟到的人从日志补拉**。一个类文件 + 三条 curl 就能跑通，不依赖 LLM API Key（用 HTTP 端点模拟事件源）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P["事件产生<br/>（本 demo：POST /produce）"] -->|"① XADD 落地"| LOG[("Redis Stream<br/>真相源")]
    P -->|"② 落地成功后<br/>顺手推本进程"| HUB["连接注册表<br/>（内存 Map）"]
    HUB -->|"③ 直写"| C1["SSE 连接 1"]
    HUB --> C2["SSE 连接 2"]
    LOG -.->|"断线/迟到的人<br/>从日志补拉"| C2
```

三个不变式：① **先落地后推送**（帧与日志记录一一对应，推送只是日志的加速视图）；② **推送走进程内存**（不经过任何中间件——单实例时 Pub/Sub/Kafka 都不需要）；③ **日志兜底**（连接不在、断线、晚来，都从 Stream 补，帧不会因为"没赶上直播"而丢）。

#### 7.1.2 最小实现（一个类，三个端点）

```java
// demo/test20/route1/RouteOneDemo.java —— 路线一全部骨架：注册表 + 落地 + 直推 + 补拉
package demo.test20.route1;

import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 路线一最小 demo：单进程内的"落地日志 + 进程内直推"。
 * 路由统一前缀 /test20/r1（REST 路由纪律）。
 */
@RestController
@RequestMapping("/test20/r1")
public class RouteOneDemo {

    // 落地日志 = 唯一真相源：路线一的三条不变式全挂在它身上（先落地后推/直推走内存/迟到补拉）
    private static final String STREAM = "test20:r1:events";

    // 注入自动装配的 String 版模板：键值全字符串，redis-cli 眼见即所得
    private final ReactiveStringRedisTemplate redis;

    // 连接注册表：本 demo 单会话简化成一个列表；真实工程按 sessionId 分桶
    // CopyOnWriteArrayList：注册/断开与遍历推送并发发生，写时复制避免遍历时被改
    private final CopyOnWriteArrayList<FluxSink<String>> connections = new CopyOnWriteArrayList<>();

    public RouteOneDemo(ReactiveStringRedisTemplate redis) {
        // 壳（本类兼壳与业务）只注入模板：连接全在内存、落地全在 Redis，无第三方依赖
        this.redis = redis;
    }

    /** SSE 端点：连接建立先看日志补历史，再挂进注册表接直播——先补后播，无缝衔接。 */
    @GetMapping(value = "/watch", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch() {
        return Flux.<String>create(sink -> {
            connections.add(sink);
            sink.onDispose(() -> connections.remove(sink));   // 断开摘除：防泄漏 + 防往死连接推帧
        }).startWith(redis.opsForStream()                      // startWith = 订阅时先发"日志里已有的"
                .range(STREAM, Range.unbounded())
                .map(r -> r.getValue().get("data")));
    }

    /** 事件源（模拟任何生产方）：① 先 XADD 落地，② 落地成功才顺手推给本进程连接。 */
    @PostMapping("/produce")
    public String produce(@RequestParam String msg) {
        redis.opsForStream()
                .add(STREAM, Map.of("data", msg))
                // concatMap 式顺序：写成功（拿到回执）才执行推送——帧与日志记录严格对应
                .doOnSuccess(id -> connections.forEach(s -> s.next(msg)))
                // demo 里用阻塞等待简化；真实工程这条链直接作为返回值编进响应（不 block）
                .block();
        return "produced & pushed to " + connections.size() + " connection(s)";
    }
}
```

代码里 Redis 侧 API 的完整规格（spring-data-redis 4.1.0 javap 实证）：

| 成员 | 签名 | 返回值/空值 | 含义 |
|------|------|-------------|------|
| `ReactiveStreamOperations.add(K key, Map<K,V> payload)` | 键 + 载荷 map | `Mono<RecordId>`（`RecordId.getValue()` → String 回执） | 即 XADD；**Mono 发布 = Redis 写入成功**，`doOnSuccess` 挂在它之后就是"先落地后推送"的顺序保证 |
| `add(K, Map, XAddOptions)` | + 选项 | 同上 | 带 XADD 选项的重载（如 MAXLEN 截断，本 demo 未用） |
| `range(K key, Range<String> r)` | 键 + 区间 | `Flux<MapRecord<K,K,V>>` | 即 XRANGE；`r.getValue()` 返回载荷 map（`get("data")` 取字段） |
| `range(K, Range<String>, Limit)` | + 限量 | 同上 | 带 LIMIT 的重载（本 demo 未用） |
| `Range.unbounded()` | 静态方法（spring-data-commons） | `Range<T>` 全开区间 | `- +` 全量区间；配套 `closed(a,b)` / `open(a,b)` 做精确区间 |
| `startWith(Publisher)` | Flux 实例方法（reactor-core） | `Flux<T>` | 订阅时**先**发指定 Publisher 的元素、**再**接原流——"先补历史后接直播"的交接缝就在这一个操作符里 |

**异常/边界**：`add` 的 Mono 若为空或出错，`doOnSuccess` 不会执行——推送天然被跳过，帧不会出现"日志没有、连接却有"的幽灵态；`range` 在 Stream 不存在时返回**空 Flux 而非报错**（XRANGE 对不存在 key 的 Redis 语义），所以首个观众连接时无历史也正常走通。

#### 7.1.3 验证（三条 curl 看完思想）

```bash
# ① 连接 1 先看直播（连着别关）
curl -N "localhost:8081/test20/r1/watch"

# ② 另一个终端产生事件：先落地、后推送
curl -s -X POST "localhost:8081/test20/r1/produce?msg=hello-1"
# 预期输出：produced & pushed to 1 connection(s)；连接 1 立刻打印 hello-1

# ③ 新开连接 2（迟到的人）：startWith 先把日志里已有的 hello-1 补给它，再接直播
curl -N "localhost:8081/test20/r1/watch"
# 预期输出：先收到 hello-1（从 Redis Stream 补的），之后的事件与连接 1 同步到达

# 对账：日志里也确实有这帧（推送与落地一一对应的证据）
docker exec redis-lab redis-cli XRANGE test20:r1:events - +
```

失败排查：连接 2 收不到历史 → `startWith` 的 range 链断了或 key 不一致（STREAM 常量两处引用要同源）；事件推送了但日志查不到 → 把推送写在了 add 之前（顺序反了，违反不变式 ①）。

#### 7.1.4 这一趟你该记住的

1. **"顺手推"是写路径的一部分**——落库成功后同一时刻、同一进程内直写连接，实时性零中间件开销；
2. **迟到的人不靠直播**——日志（Stream）的 `startWith` 补历史，直播与补拉在一条 Flux 里无缝衔接；
3. **路线一的边界**：所有东西在一个进程里——多实例时"连接挂在别的实例上，直推够不着"，那就需要路线二（跨实例信号）。

**合上书自测**

1. 路线一的三个不变式分别是什么？"先落地后推送"由代码里哪个操作保证顺序？
2. 迟到的人为什么不需要"赶直播"？`startWith` 在订阅时做了什么？
3. 事件推送了但日志里查不到——这违反了哪个不变式？代码顺序错在哪？
4. 什么局面下路线一失效？失效的具体动作是"推不到谁的连接"？
5. `add` 返回的 `Mono<RecordId>` 在这条管线里除了"写成功信号"还有什么用？（提示：对账。）

**延伸阅读（可选，非前置）**：多实例下的扇出见 §7.2（路线二）；业务与连接层彻底分离见 §7.3（路线三）；落地日志侧的完整机制（Redis Stream 写读/断点补发）→ [教程 06-RedisReactive技术/04-Stream事件流与消费者组]。

### 7.2 路线二：落地日志 + 跨实例信号（Pub/Sub 只当传令兵）

Pub/Sub 与 Streams 的选型对照见 §2——本路线不推翻那个结论，而是把 Pub/Sub **降级为传令兵**：连接和事件落在**不同实例**上时，实时帧不再直推（够不着），改为——**帧落地日志 → 发一条零载荷信号（Pub/Sub）→ 每个实例常驻听信号，本地有连接才从日志读增量推**。两个进程（8081/8082）跑同一个 jar 即可验证，不依赖 LLM API Key。

#### 7.2.1 思想（先看图再写码）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    P["实例 A：POST /produce<br/>① XADD 落地"] --> LOG[("Redis Stream<br/>真相源")]
    P -->|"② 落地后吼一声<br/>只发会话名，零载荷"| CH["Pub/Sub 频道<br/>test20:chan:r2"]
    CH -->|"常驻订阅"| A["实例 A：本地没连接<br/>→ 忽略（成本≈0）"]
    CH -->|"常驻订阅"| B["实例 B：本地有连接<br/>→ ③ 从日志读增量推"]
    LOG -->|"③ XRANGE 增量"| B
    B --> C["挂在实例 B 的 SSE 连接"]
```

三个不变式：① **频道里没有业务载荷**（只有"有新帧了"这个信号——信号丢了只损失实时性，不损失数据）；② **帧永远从日志读出来再推**（每帧下行可溯源到落地记录）；③ **每个实例启动时常驻订阅一次**（不是每个请求订一条——那是 Pub/Sub 用法的经典事故）。

#### 7.2.2 最小实现（一个类，三个端点 + 一个常驻订阅者）

```java
// demo/test20/route2/RouteTwoDemo.java —— 路线二全部骨架：落地 + 信号 + 常驻订阅 + 增量读
package demo.test20.route2;

import jakarta.annotation.PostConstruct;
// PostConstruct 做常驻订阅的启动钩子；Range 用于从日志读增量区间
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.Map;
// ConcurrentHashMap 预留给多会话分桶；CopyOnWriteArrayList 撑连接注册的并发读写
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 路线二最小 demo：同一个类跑在两个实例上（8081/8082），靠 Redis 信号协同。
 * 关键认知：写请求落在 A，连接挂在 B——A 推不到 B 的连接，只能靠"吼一声 + B 自己来读"。
 */
@RestController
@RequestMapping("/test20/r2")
public class RouteTwoDemo {

    // 落地日志（唯一数据来源）：路线二里帧只从这里流出——信号频道上永远没有业务内容
    private static final String STREAM = "test20:r2:events";
    // 信号频道（零载荷）：消息体是"有新帧了"这个事实本身，丢了只损实时性不损数据
    private static final String CHANNEL = "test20:chan:r2";

    private final ReactiveStringRedisTemplate redis;

    // 本实例的连接注册表：跨实例看不到它，这正是路线二要解决的核心问题
    private final CopyOnWriteArrayList<FluxSink<String>> connections = new CopyOnWriteArrayList<>();

    // 记录已推送的帧数（demo 单会话简化；真实工程按连接维度、用帧 ID 做精确游标）
    // 非 volatile：demo 中只在订阅回调线程读写；生产态要跨线程则需原子引用
    private long delivered = 0;

    public RouteTwoDemo(ReactiveStringRedisTemplate redis) {
        // 两个实例跑同一个类：本实例是"写端"还是"读端"完全由请求落在哪决定，类本身对称
        this.redis = redis;
    }

    /** 常驻订阅：进程启动一次活到结束——收到信号 = "日志有新帧了"，本地有连接才去读。 */
    @PostConstruct
    void subscribe() {
        redis.listenToChannel(CHANNEL)
                .doOnNext(sig -> pushIncrement())            // 信号不带载荷：收到只说明"该去读了"
                .doOnError(e -> System.err.println("signal channel broken: " + e))
                .subscribe();
    }

    /** 从日志读"本连接没看过的部分"推下去——帧永远从真相源流出，不从信号流出。 */
    private void pushIncrement() {
        if (connections.isEmpty()) {
            return;   // 本地过滤 O(1)：连接在别的实例上，这台机器什么都不用做
        }
        redis.opsForStream()
                // demo 简化为全量读 + 计数跳过；生产按帧 ID（RecordId）做游标精确续读
                .range(STREAM, Range.unbounded())
                .map(r -> r.getValue().get("data"))
                .collectList()
                .doOnNext(frames -> {
                    // 同一帧可能被连续信号触发两次读：已读计数跳过重复（生产按帧 ID 去重更精确）
                    frames.stream().skip(delivered)
                            .forEach(f -> connections.forEach(s -> s.next(f)));
                    delivered = frames.size();
                })
                .subscribe();
    }

    /** SSE 端点：挂注册表接直播（历史由下一次信号/增量读自然补齐——本 demo 不做 startWith 补历史）。 */
    @GetMapping(value = "/watch", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch() {
        return Flux.create(sink -> {
            connections.add(sink);                          // 连接建立 = 登记进本实例注册表
            sink.onDispose(() -> connections.remove(sink)); // 断开 = 摘除（防泄漏 + 防往死连接推）
        });
    }

    /** 事件源（可在任一实例上调用）：① XADD 落地 → ② 落地成功吼一声（只带频道名不带内容）。 */
    @PostMapping("/produce")
    public String produce(@RequestParam String msg) {
        // 顺序铁律：先落地、落地成功才发信号——信号早于落地会让消费端读到空增量
        redis.opsForStream()
                .add(STREAM, Map.of("data", msg))
                .flatMap(id -> redis.convertAndSend(CHANNEL, "new-frame"))
                .block();   // demo 用阻塞等待简化；真实工程该链直接作为响应返回（不 block）
        return "landed & signaled";
    }
}
```

代码里 Pub/Sub 两侧 API 的完整规格（spring-data-redis 4.1.0 javap 实证）：

| 成员 | 签名 | 返回值/空值 | 含义 |
|------|------|-------------|------|
| `listenToChannel(String... channels)` | 频道名变长参数 | `Flux<ReactiveSubscription.Message<String, V>>` | **常驻订阅入口**：订阅建在底层专用连接上，Flux 存活多久订阅就活多久（每条消息 = 一个 Message 元素） |
| `convertAndSend(String channel, V message)` | 频道名 + 消息体 | `Mono<Long>`（收到消息的实例数，可为 0） | 即 PUBLISH；**返回 0 = 没有任何实例在听**（信号丢了只损实时性，不损数据——本路线的容错根基） |
| `Message.getChannel()` | 无参 | String 频道名 | 读消息来自哪个频道（pattern 订阅时区分来源用） |
| `Message.getMessage()` | 无参 | V 消息体 | 读载荷——本路线刻意**不读**它（信号零载荷，收到即"该去读了"） |

**异常/边界**：`listenToChannel` 的订阅连接断开时 Flux 以 error 终止（代码里 `doOnError` 打的 `signal channel broken` 就是它）——终止后**不会自动重连**，生产态要挂 `retryWhen` 或重建订阅；`convertAndSend` 是 fire-and-forget 语义，Mono 完成只代表"Redis 已接受"，不代表任何消费者收到。

#### 7.2.3 验证（两个实例 = 多实例部署的最小复现）

```bash
# 同一个 jar 起两个实例（多实例的最小复现）
java -jar target/test20.jar --server.port=8081 &
java -jar target/test20.jar --server.port=8082 &

# 连接挂在实例 2 上（连着别关）
curl -N "localhost:8082/test20/r2/watch"

# 事件却在实例 1 上产生（写请求落在 A、连接挂在 B——路线二的典型局面）
curl -s -X POST "localhost:8081/test20/r2/produce?msg=hello-cross"
# 预期输出：landed & signaled；**实例 2 的连接打印 hello-cross**——
# 它跨过实例边界收到了帧：信号唤醒 → 从日志读增量 → 本地推（帧没经过信号频道）
```

失败排查：8082 的连接收不到帧 → 常驻订阅没建立（看 `signal channel broken` 日志）或 `pushIncrement` 里 STREAM key 两实例不一致；同一帧收到两次 → 连续信号触发的重复读没去重（生产按帧 ID 去重，本 demo 的 size 对账是简化）。

#### 7.2.4 这一趟你该记住的

1. **Pub/Sub 在这里的全部职责是"叫人"**——它不知道也不需要知道帧的内容；把它换成 Kafka/NATS 通知，思想不变；
2. **数据永远只从落地日志流出**——"快照+直播拼一条流"的交接缝问题在这条路线上不存在（读的永远只有日志一个来源）；
3. **常驻订阅 + 本地过滤**是多实例扇出的标准姿势：广播成本 O(实例数)，每台机器的过滤成本 O(1)。

**合上书自测**

1. 路线二的三个不变式是什么？为什么频道里坚决不放业务载荷？
2. "写请求落在实例 A、连接挂在实例 B"——帧从产生到 B 的连接打印，完整经过哪三步？
3. 信号丢了会损失什么、不会损失什么？这个容错性质由哪个不变式保证？
4. 为什么是"每个实例启动时订阅一次"而不是"每个请求订一条"？后者是什么经典事故？
5. `convertAndSend` 返回 0 意味着什么？这在本路线里算故障吗？
6. 同一帧被推两次的 bug 出在哪？生产态的精确解法用什么做游标？

**延伸阅读（可选，非前置）**：单实例的更简形态见 §7.1（路线一）；业务与连接层的组织分离见 §7.3（路线三）；Pub/Sub 三坑与 TTL/SCAN → [教程 06-RedisReactive技术/05-PubSub与键空间管理]。

### 7.3 路线三：业务与连接层分离（网关形态的种子）

路线一/二里，"产生事件的代码"和"持有连接的代码"在**同一个组件**里；规模再大一步，两者必须**彻底分离**——因为它们的扩容曲线完全不同：业务实例要频繁发布（不能让百万长连接跟着断线重连），连接层要独立横向扩（连接成本 ≠ 计算成本）。**业务集群与连接层是两个互不相识的组件**——业务方只管"往队列里投事件"，连接网关只管"从队列消费、推给自己持有的连接"。本节在**一个进程里用两个包 + 只经 Redis 通信**（包间零 Java 依赖，跨包只走 Redis Stream）复现这个组织形态；生产态它就是"业务集群 + Kafka + 推送网关集群"。

#### 7.3.1 思想（先看图再写码）

先看业务侧——它对连接一无所知：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P["业务包 business：POST /produce<br/>（生产态：独立集群）"] -->|"XADD：只管投事件"| Q[("队列：Redis Stream<br/>两包之间唯一的接口")]
```

再看连接侧——队列的唯一消费者与扇出：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q2[("Redis Stream")] -->|"XREADGROUP：唯一消费者"| C["网关包 gateway 消费者<br/>（生产态：独立连接网关集群）"]
    C --> H["本地连接注册表"]
    H --> SSE["SSE 连接（前端）"]
    Q2 -.->|"断线重连/迟到者：按游标从日志补拉"| H
```

两张图合看：橙色（业务包）与蓝色（网关包）之间只有队列一根管道、依赖为零；补拉虚线是队列的第二个用途——连接层重启、前端断线重连都不需要业务方配合。三个不变式（业务零认知 / 队列唯一接口 / 连接层唯一消费者）逐条锚定在图上。这张图保留为管道图而非表格，因为它要表达的是**组织边界与唯一接口**。

三个不变式：① **业务对连接零认知**（业务代码里没有 connection/sink 字样——它只投队列）；② **两包之间唯一的接口是队列**（包间零 Java 依赖：gateway 不 import business 的任何类，反之亦然）；③ **连接层是队列的唯一消费者**（连接的多寡、断连重连，业务完全无感）。

#### 7.3.2 最小实现（两个包，一个队列，零交叉依赖）

```java
// demo/test20/route3/business/RouteThreeBusiness.java —— 业务包：只知道"投队列"
package demo.test20.route3.business;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 业务侧：本 demo 是一个 HTTP 端点，生产态是 Agent/订单/任何事件源。
 * 注意它 import 的东西：只有 Redis 模板——没有任何连接/SSE 相关的类型。
 */
@RestController
@RequestMapping("/test20/r3/business")
public class RouteThreeBusiness {

    // 队列名是两包的"契约"：业务与网关只共享这个字符串约定（生产态 = topic 名）
    public static final String QUEUE = "test20:r3:events";

    private final ReactiveStringRedisTemplate redis;

    public RouteThreeBusiness(ReactiveStringRedisTemplate redis) {
        // 业务侧唯一依赖：投递动作 = 一次 XADD——对下游的消费方式零假设
        this.redis = redis;
    }

    /** 业务事件：XADD 投队列即完成职责——有没有连接、几个连接，业务一概不知也不需要知道。 */
    @PostMapping("/emit")
    public Mono<String> emit(@RequestParam String msg) {
        // 载荷用 Map 单字段承载（demo 简化）：生产态是事件 record + JsonMapper 序列化
        return redis.opsForStream()
                .add(QUEUE, Map.of("data", msg))
                // 返回的 RecordId 就是这次投递的回执（幂等/对账的抓手）
                .map(id -> "emitted: " + id.getValue());
    }
}
```

```java
// demo/test20/route3/gateway/RouteThreeGateway.java —— 网关包：只管"消费队列 + 推连接"
package demo.test20.route3.gateway;

import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.concurrent.CopyOnWriteArrayList;
// FluxSink = 推送句柄：网关持有它，队列来的帧经它写进各条 SSE 连接

/**
 * 连接网关：持有全部 SSE 连接，从队列消费帧推下去。
 * 注意它 import 的东西：只有 Redis 模板 + Web 注解——没有任何 business 包的类型（零 Java 依赖）。
 */
@RestController
@RequestMapping("/test20/r3/gateway")
public class RouteThreeGateway {

    // 与业务包的唯一耦合点：队列名字符串约定（两包各写一份、保持一致——生产态 = topic 配置下发；
    // 刻意不 import 业务包的常量类：包间零 Java 依赖，跨包只经 Redis 通信）
    private static final String QUEUE = "test20:r3:events";

    private final ReactiveStringRedisTemplate redis;
    // 网关的本职：连接注册表（生产态网关集群里，这张表按节点分片持百万连接）
    private final CopyOnWriteArrayList<FluxSink<String>> connections = new CopyOnWriteArrayList<>();
    // 已消费到的帧数（demo 简化计数；生产态由消费位移/消费者组管理）
    private long consumed = 0;

    public RouteThreeGateway(ReactiveStringRedisTemplate redis) {
        // 网关侧唯一依赖：连接在内存、帧从 Redis 队列来——它同样不 import 任何业务类型
        this.redis = redis;
    }

    /** SSE 端点：网关对外的唯一接口——前端只认识网关，不认识业务。 */
    @GetMapping(value = "/watch", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> watch() {
        return Flux.create(sink -> {
            connections.add(sink);
            sink.onDispose(() -> connections.remove(sink));
        });
    }

    /** 消费循环：网关启动即开始从队列拉帧——拉到就推给本地连接（有没有业务调用方，无感）。 */
    public void start() {
        Flux.interval(java.time.Duration.ofMillis(200))    // demo 用轮询；生产态是常驻消费/消费者组
                .flatMap(tick -> redis.opsForStream()
                        .range(QUEUE, Range.unbounded())
                        .map(r -> r.getValue().get("data"))
                        .collectList())
                .doOnNext(frames -> {
                    // 消费计数跳过已推送的帧：拉到新帧才推（顺序 = 队列顺序）
                    frames.stream().skip(consumed)
                            .forEach(f -> connections.forEach(s -> s.next(f)));
                    consumed = frames.size();
                })
                .doOnError(e -> System.err.println("gateway consume broken: " + e))
                .subscribe();
    }
}
```

```java
// demo/test20/route3/GatewayBootstrap.java —— 让网关的消费循环随应用启动（装配收口在独立配置类）
package demo.test20.route3;

import demo.test20.route3.gateway.RouteThreeGateway;
// 启动类只 import 网关与 Runner：装配层认识两边，业务与网关仍互不相识
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 启动钩子：网关的消费循环随进程启动常驻（装配代码与业务/网关两类都分开，便于看清边界）。 */
@Configuration
public class GatewayBootstrap {

    @Bean
    ApplicationRunner startGateway(RouteThreeGateway gateway) {
        // ApplicationRunner：进程就绪后执行一次——网关从这里开始永续消费
        return args -> gateway.start();
    }
}
```

启动钩子与消费循环两个 API 的完整规格（javap 实证，Spring Boot 4.1.0 / reactor-core 3.8.6）：

| 成员 | 签名 | 返回值/空值 | 含义 |
|------|------|-------------|------|
| `ApplicationRunner`（接口） | `run(ApplicationArguments) throws Exception`，继承 `Runner` | void | Spring Boot 收集所有 `ApplicationRunner` Bean，在进程**就绪后**各执行一次——常驻后台任务的启动挂点；`ApplicationArguments` 可读命令行参数（本 demo 不用） |
| `Flux.interval(Duration period)` | 周期 Duration | `Flux<Long>`（从 0 递增的 tick 序号） | 定时产数源：**默认在 parallel 调度器上触发**，每个 tick 是一个元素 |
| `interval(Duration delay, Duration period)` | 首延迟 + 周期 | 同上 | 首个 tick 延后 delay 的重载（本 demo 未用） |

**异常/边界**：`interval` 的 tick 若被下游处理慢拖住，**不会堆积**——下一个 tick 触发时上一个还没被消费就丢弃（丢 tick 保节奏），所以 demo 的 200ms 轮询天然不会因消费慢而积压；`flatMap(tick -> ...)` 里每个 tick 独立发一次读请求，上一轮读还没回来下一轮 tick 会再发（demo 用计数跳过防重复推，生产态用消费者组解决）。`ApplicationRunner` 抛异常会中断应用启动——网关启动失败应当快速失败，这在本 demo 反而是正确行为。

#### 7.3.3 验证（体会"业务不认识连接"）

```bash
# ① 连接挂在网关上（连着别关）
curl -N "localhost:8081/test20/r3/gateway/watch"

# ② 业务侧投事件——注意响应里只有"投递回执"，它不知道也不关心有几个人在看
curl -s -X POST "localhost:8081/test20/r3/business/emit?msg=hello-via-queue"
# 预期输出：emitted: 1767xxxxxxxx-x（Stream ID 回执）
# 网关侧：连接在 200ms 轮询周期内打印 hello-via-queue

# ③ 没有连接时业务照样投（业务与连接彻底解耦的证据）
curl -s -X POST "localhost:8081/test20/r3/business/emit?msg=nobody-watching"
# 预期输出：正常拿到回执——业务不因"没人看"失败；帧躺在队列里等网关消费
```

失败排查：连接收不到帧 → 网关消费循环没启动（GatewayBootstrap 的 Bean 没生效）或两包的 QUEUE 常量不一致；帧重复推 → 消费计数在网关重启后清零（demo 简化——生产态用消费者组/位移持久化解决）。

#### 7.3.4 这一趟你该记住的

1. **分离的判定标准不是"几个进程"，而是"两块代码之间隔了什么"**——本 demo 同进程，但两包之间只隔一条 Redis Stream（零 Java 依赖），把它搬成两个集群就是生产形态，思想一行不改；
2. **队列是契约，不是实现细节**——业务与网关共享的只有队列名和帧格式；这也是为什么生产态换 Kafka 只动"队列那一层"；
3. **连接层的职责边界**：持有连接、消费队列、推送、断连重连——业务发的版再频繁，连接层不动，百万长连接不断；
4. **为什么大规模才需要它**：路线一/二的"业务顺手推/业务实例听信号"里，业务实例兼着连接职责；当连接规模和发布频率大到互相拖累时，才值得为分离付出多一跳队列的成本。

**合上书自测**

1. "业务与连接层分离"的判定标准是什么？为什么说本 demo 同进程也算真分离？
2. 业务包与网关包之间隔着的唯一接口是什么？两包各自 import 了什么、刻意不 import 什么？
3. 没有连接时业务投递会失败吗？帧此刻在哪、谁会在什么时机消费它？
4. 业务实例频繁发布时，为什么"百万长连接"可以不断线？这条性质哪个路线一/二做不到？
5. 网关重启后 `consumed` 计数清零会导致什么 bug？生产态的正确机制是什么？
6. 生产态把 Redis Stream 换成 Kafka 时，改动被限制在哪一层？业务包和网关包各要动几行？

**延伸阅读（可选，非前置）**：单实例与多实例的更简形态见 §7.1/§7.2（路线一/二）；队列的生产态选型（Redis Stream 消费者组 vs Kafka）→ [教程 07-Kafka事件骨干/00-Kafka全景与核心概念]（00-09 全 10 篇）。

#### 7.3.5 生产态骨架：从轮询 demo 到消费者组

demo 的 200ms 轮询是能跑通思想的最简形态；生产态把轮询换成 **§5 档位 1 的消费者组 + ACK 驱动**，就得到"Pod B 上的 SSE 端点消费 Pod A 生产的事件流"的完整骨架：

```java
// Spring Boot 4.1.0 + spring-data-redis 4.1.0
@RestController
class CrossPodSseController {

    private final ReactiveStringRedisTemplate redis;   // CLAUDE.md 铁律：响应式场景用 Reactive 模板

    CrossPodSseController(ReactiveStringRedisTemplate redis) { this.redis = redis; }

    /** SSE 端点：从消费组拉流转发给页面（任意 Pod 都能服务任意会话） */
    @GetMapping(value = "/session/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<String> watch(@PathVariable String id) {
        var ops = redis.opsForStream();
        return ops.read(Consumer.from("sse-gateway", id),              // 每会话一个消费者
                       StreamReadOptions.empty().count(8),
                       StreamOffset.create("session:" + id + ":events",
                               ReadOffset.lastConsumed()))
                .concatMap(rec -> ops.acknowledge("session:" + id + ":events",
                                                  "sse-gateway", rec.getId())
                        .thenReturn(String.valueOf(rec.getValue().get("v"))))
                .onBackpressureLatest()                                 // 页面慢：只推最新（05 §3）
                .doFinally(sig -> log.info("SSE 结束: {}, 应触发会话消费组清理", id)); // 见下方"消费组生命周期"标注
    }
}
```

（标注：消费组生命周期管理按会话创建/销毁是简化示意——生产实现应在会话建立时 `XGROUP CREATE`（`ReactiveStreamOperations.createGroup(K, ReadOffset, String)`，spring-data-redis 4.1.0 已 javap 实证），结束时 `XGROUP DESTROY`（`destroyGroup(K, String)`，同批实证），并配合 TTL 兜底清理。）

**适用场景**：无状态多实例部署、SSE 连接与生产 Pod 天然分离、事件流需多组消费（SSE 网关 + 审计 + 评估采样）。
**不适用场景**：单实例或粘性路由已解决——多一跳 Redis 纯属增加延迟与故障面；超大流量事件（token 级 × 万级会话）应评估 Kafka（分区并行、磁盘顺序写）而非 Redis（内存成本、单节点吞吐上限）。

## 8. 企业级应用场景

> **本节做什么**：前文讲透了跨进程流的机制与三路线；本节把 Streams/消费组装进真实企业的业务现场——谁在为什么问题用消费组、demo 跑起来什么效果。与 §9 陷阱清单的分工：那边是"做错了什么样"，本节是"企业里怎么把它用对"。本节三个 demo 需要一个本地 Redis（`docker run -d --name redis-lab -p 6379:6379 redis:7`）。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪一招接住 |
|---|---|---|---|
| 多实例 AI 客服·K8s 部署 | 提问 POST 与 SSE 连接被负载均衡落到不同 Pod | 进程内 Sinks 的 Map 跨不过 Pod 边界（§1 裂缝） | 粘性路由默认首选；扩缩容痛/多组消费才升级广播（§1 决策） |
| Agent 平台·断线重连补帧 | 用户断网 30 秒回来，要看到错过的回答 | 内存热流对断开的连接已丢帧 | 落地日志兜底：`startWith` 补历史 + 游标续读（§7.1 不变式 ③） |
| 审计/评估采样·多组消费 | LLM 输出流同时喂 SSE 网关、审计、评估采样器 | 三方速率不同、各自断线重连互不拖累 | 消费组独立游标：各组全量消费互不干扰（§3/§8.2 场景一） |
| 订单/交易平台·崩溃恢复 | 处理到一半 Pod 崩溃，消息卡在 PEL 没人管 | 消息"已投递未确认"永久滞留 | `claim(minIdleTime)` 认领重投 + 成功才 ACK（§3/§8.2 场景二） |
| IoT 遥测·Redis 内存保护 | 几十万设备高频上报，历史帧无限堆积 | 内存型 Redis 被历史撑爆 | `XAddOptions.maxlen(n)` + 滞后告警（§5 档位 2/§8.2 场景三） |
| 高并发任务队列·慢消费者 | 任务生产快、处理慢（OCR/转码/批量推理） | 全并发消费打爆下游 | 档位 1：`COUNT + flatMap(fn, n) + ACK 驱动`（§5 档位 1） |
| 内容审核流水·at-least-once | 审核动作一条不能丢、失败要能重试 | 失败也确认 = 消息静默丢失 | 失败不 ACK 留 PEL + 重投 + 幂等消费（§9 陷阱表第 3 行） |
| IM/推送平台·独立发布 | 业务代码天天发版，百万长连接不能跟着断 | 业务实例兼连接职责时互相拖累 | 路线三业务连接分离：队列是唯一契约（§7.3） |
| 微服务事件骨干·迁移路径 | 流量涨到 Redis 单节点吞吐上限 | 直接换组件是大手术 | 三路线换 Kafka 只动"队列那一层"（§7.3.4/§6 对照表） |
| 实时协作·扇出成本控制 | 广播到全实例，多数实例没有该会话连接 | 全量扇出浪费带宽与 CPU | 常驻订阅 + 本地过滤 O(1)（§7.2 三个不变式） |
| 弹幕/直播间·可丢数据流 | token/进度帧丢了不影响正确性 | 为可丢数据做背压是过度设计 | 决策树第一分支：不做背压，裁剪 + 只看最新（§4） |
| 跨服务强契约·协议背压 | 不可丢且必须反压生产者（审批流/计费） | Redis 通知不到生产者停下 | 档位 3 信用计数器或评估 RSocket（§5 档位 3） |

### 8.2 重点场景 × 基础 demo：照抄就能跑

三个落地形态，每个配一个**自包含**基础 demo；本篇 demo 需要本地 Redis 与一个额外依赖，骨架在场景一建好。

> **demo 工程约定（四处逐字自洽）**：包根 `test.testNN`、启动类 `ApplicationTestNN`、路由前缀 `/testNN/**`、profile 名与配置文件名 `application-testNN.yaml` 逐字一致；工程号本身可以换（本篇 = **test39**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。前置：本地 Redis（`docker run -d --name redis-lab -p 6379:6379 redis:7`）。

**需在 pom.xml 添加依赖**（Redis 响应式访问；版本由 Boot 4.1.0 parent 管理）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
</dependency>
```

骨架目录树（三个场景共用这一个工程，骨架在场景一建好）：

```text
src/main/java/test/test39/
├── ApplicationTest39.java          # 启动类：挂 profile test39（场景一给出全文）
└── controller/
    ├── DualGroupController.java    # 场景一：双消费组独立游标（场景一全文）
    ├── ClaimRecoverController.java # 场景二：僵尸消息 claim 认领重投（场景二全文）
    └── TrimGuardController.java    # 场景三：MAXLEN 裁剪保护（场景三全文）
src/main/resources/
└── application-test39.yaml         # profile 配置（场景一给出全文——注意本篇不排除 Redis 自动配置）
```

**场景一：审计 + 网关·双消费组独立游标——同一事件流喂两方，互不拖累**

- **业务现场**：AI 回答事件流同时要喂两个下游——SSE 网关（推用户）与审计服务（落合规档案），两边速率、停启时间完全不同。
- **痛点**：单消费者共游标——审计一停，网关的游标跟着丢帧；一方断线重连扯动另一方。
- **落点**：§3 消费组的核心性质——**每个消费组独立游标**：两组各自消费全量，`lastConsumed()` 只看自己组读到哪。

**骨架三件套（先建好，后面两个场景直接加类）**——启动类全文：

```java
// test/test39/ApplicationTest39.java —— 启动类：profile 与配置文件名逐字自洽
package test.test39;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 03 夹 08 篇·企业级场景基础 demo（需本地 Redis：docker run -d -p 6379:6379 redis:7）
 * 场景一 双消费组独立游标 / 场景二 僵尸消息 claim 重投 / 场景三 MAXLEN 裁剪保护
 */
@SpringBootApplication
public class ApplicationTest39 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest39.class);
        application.setAdditionalProfiles("test39");   // 挂上 application-test39.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test39.yaml`（全文照抄；**本篇与前几篇不同：Redis 自动配置必须保留**——demo 就靠它注入 ReactiveStringRedisTemplate；exclude 清单只剩 DataSource 与 OpenAI 族）：

```yaml
server:
  port: 8081
spring:
  data:
    redis:
      host: localhost
      port: 6379
  autoconfigure:
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

场景一 controller 全文（`createGroup` 用 `ReadOffset.from("0")`——从流头建组，已存在时吞掉 BUSYGROUP 报错重跑不炸）：

```java
// test/test39/controller/DualGroupController.java —— 新文件，照抄即用
package test.test39.controller;

import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.util.Map;

/**
 * 场景一：双消费组独立游标——gateway 组与 audit 组各自消费全量，互不拖累
 */
@RestController
@RequestMapping("/test39/dual")
public class DualGroupController {

    private static final String STREAM = "test39:dual:events";

    private final ReactiveStringRedisTemplate redis;

    public DualGroupController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        // 建两个消费组（从流头开始读）；组已存在时 Redis 报 BUSYGROUP——demo 吞掉它保证重启不炸
        redis.opsForStream().createGroup(STREAM, ReadOffset.from("0"), "gateway")
                .onErrorResume(e -> Mono.empty()).subscribe();
        redis.opsForStream().createGroup(STREAM, ReadOffset.from("0"), "audit")
                .onErrorResume(e -> Mono.empty()).subscribe();
    }

    /** 事件产生端：AI 回答的一帧事件（真实场景 = LLM token/业务事件） */
    @PostMapping("/emit")
    public Mono<String> emit(@org.springframework.web.bind.annotation.RequestParam String msg) {
        return redis.opsForStream()
                .add(STREAM, Map.of("data", msg))
                .map(id -> "emitted: " + id.getValue());
    }

    /** 消费端：任一消费组各拉各的（lastConsumed = 本组游标），读完即确认 */
    @GetMapping(value = "/drain/{group}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> drain(@PathVariable String group) {
        var ops = redis.opsForStream();
        return ops.read(Consumer.from(group, "worker-1"),
                        StreamReadOptions.empty().count(10),
                        StreamOffset.create(STREAM, ReadOffset.lastConsumed()))
                .concatMap(rec -> ops.acknowledge(STREAM, group, rec.getId())
                        .map(ok -> "[" + group + "] " + rec.getValue().get("data")));
    }
}
```

✅ **跑一下**（先产生 3 条事件，两组各消费一次，再回看游标独立性）：

```bash
curl -X POST "http://localhost:8081/test39/dual/emit?msg=帧1"
curl -X POST "http://localhost:8081/test39/dual/emit?msg=帧2"
curl -X POST "http://localhost:8081/test39/dual/emit?msg=帧3"

curl -N "http://localhost:8081/test39/dual/drain/gateway"    # 网关组消费
curl -N "http://localhost:8081/test39/dual/drain/audit"      # 审计组消费——同一批帧它照样全量拿到
curl -N "http://localhost:8081/test39/dual/drain/gateway"    # 网关组再消费——空（它的游标已走完）
```

预期输出：

```
emitted: 1762xxxxxxx-0
emitted: 1762xxxxxxx-1
emitted: 1762xxxxxxx-2

[gateway] 帧1
[gateway] 帧2
[gateway] 帧3

[audit] 帧1      # 审计组的游标独立——网关消费过不影响它，全量 3 帧照样拿到
[audit] 帧2
[audit] 帧3
                  # gateway 再 drain：无输出——lastConsumed 只认本组已读位置
```

看到 audit 组在 gateway 消费后仍拿到全量 3 帧 = **独立游标**实证；看到第三次 drain 为空 = 组内游标前进语义。多组消费的价值就在这：审计停一天、网关正常跑，谁也不拖谁——补拉时各自从各自游标续读。

**场景二：订单/任务平台·僵尸消息认领重投——崩溃的消息有人管**

- **业务现场**：任务消费者处理到一半崩溃，消息已投递但没确认——卡在 PEL（待确认列表）里无人认领。
- **痛点**：没有认领机制，这条任务永远停在"已投递未完成"；业务侧以为做完了，实际丢了。
- **落点**：§3 的 `claim`——认领闲置超时的 pending 消息重投处理，成功后补 ACK。demo 用"粗心工人不确认 + 收尾工人认领"复现全程。

**基础 demo**（`RecordId` 回执是认领的抓手——`RecordId.of(String)` 与 `claim(K, group, consumer, Duration, RecordId...)` 均经 javap 实证）：

```java
// test/test39/controller/ClaimRecoverController.java —— 新文件，照抄即用
package test.test39.controller;

import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.Map;

/**
 * 场景二：僵尸消息认领——粗心工人读了不确认（消息卡 PEL），收尾工人按闲置时长认领重投
 */
@RestController
@RequestMapping("/test39/claim")
public class ClaimRecoverController {

    private static final String STREAM = "test39:claim:events";
    private static final String GROUP = "workers";

    private final ReactiveStringRedisTemplate redis;

    public ClaimRecoverController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        redis.opsForStream().createGroup(STREAM, ReadOffset.from("0"), GROUP)
                .onErrorResume(e -> Mono.empty()).subscribe();
    }

    /** 投递任务：返回的 RecordId 是对账与认领的抓手（生产态要持久化这个回执） */
    @PostMapping("/task")
    public Mono<String> task(@org.springframework.web.bind.annotation.RequestParam String name) {
        return redis.opsForStream()
                .add(STREAM, Map.of("data", "任务:" + name))
                .map(id -> "task id = " + id.getValue());
    }

    /** 粗心工人：读了、处理了，但没有 ACK——消息留在 PEL（真实场景 = 处理到一半进程崩溃） */
    @GetMapping(value = "/sloppy", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> sloppy() {
        return redis.opsForStream()
                .read(Consumer.from(GROUP, "sloppy-worker"),
                        StreamReadOptions.empty().count(5),
                        StreamOffset.create(STREAM, ReadOffset.lastConsumed()))
                .map(rec -> "处理过但没确认: " + rec.getValue().get("data"));
        // 刻意不调用 acknowledge——这条消息从此躺在 PEL 里等认领
    }

    /** 收尾工人：认领闲置超 2 秒的 pending 消息 → 重投处理 → 这次补上 ACK */
    @PostMapping("/recover")
    public Mono<String> recover(@org.springframework.web.bind.annotation.RequestParam String recordId) {
        var ops = redis.opsForStream();
        return ops.claim(STREAM, GROUP, "recover-worker",
                        Duration.ofSeconds(2),           // minIdleTime：闲置超 2 秒才认领
                        RecordId.of(recordId))            // 认领的目标：POST /task 返回的那个回执
                .next()                                   // 取认领到的第一条
                .map(rec -> "已认领重投: " + rec.getValue().get("data"))
                .defaultIfEmpty("未认领到（闲置时长不够或已确认）")
                .flatMap(msg -> ops.acknowledge(STREAM, GROUP, RecordId.of(recordId))
                        .map(ok -> msg + " → 已确认（XACK）"));
    }
}
```

✅ **跑一下**（四个动作连起来——投递、粗心消费、等闲置、认领重投）：

```bash
curl -X POST "http://localhost:8081/test39/claim/task?name=生成发票"
# 记下返回的 task id，后面要用

curl -N "http://localhost:8081/test39/claim/sloppy"    # 粗心工人读了不确认

# 等 2 秒以上（claim 的 minIdleTime 条件）
sleep 3
curl -X POST "http://localhost:8081/test39/claim/recover?recordId=<上一步的task id>"
```

预期输出：

```
task id = 1762xxxxxxx-0
处理过但没确认: 任务:生成发票
已认领重投: 任务:生成发票 → 已确认（XACK）
```

看到"已认领重投 → 已确认" = PEL 里的僵尸消息被救回来了。对照试验：把 `sleep 3` 改成 `sleep 1` 再跑——认领结果是"未认领到（闲置时长不够）"：`minIdleTime` 是防误伤的闸门（正在处理中的消息不能被抢走）。生产纪律（§9 陷阱表）：定时任务周期性 `claim` + 重投次数上限（超限进死信），认领重投的消费逻辑必须**幂等**（同一条消息可能被处理多次）。

**场景三：IoT 遥测·MAXLEN 裁剪保护——历史帧自动淘汰，内存恒定**

- **业务现场**：设备遥测帧只关心"最近的"，历史价值随时间衰减——流要自动淘汰旧帧。
- **痛点**：XADD 永不阻塞、Stream 无限增长——内存型 Redis 迟早被历史撑爆（§5 档位 2 的现场）。
- **落点**：`XAddOptions.maxlen(n)`——写入时顺手裁剪，长度恒有上界；`approximateTrimming(true)` 换更快但按块修剪。

**基础 demo**（裁剪上限设 5：连投 8 帧后，流里只留最新 5 帧——旧帧自动消失）：

```java
// test/test39/controller/TrimGuardController.java —— 新文件，照抄即用
package test.test39.controller;

import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.util.Map;

/**
 * 场景三：MAXLEN 裁剪保护——可丢数据流的内存上界，写入时顺手修剪
 */
@RestController
@RequestMapping("/test39/trim")
public class TrimGuardController {

    private static final String STREAM = "test39:trim:events";
    private static final long MAX_LEN = 5;   // 只留最近 5 帧（遥测/坐标类数据的典型需求）

    private final ReactiveStringRedisTemplate redis;

    public TrimGuardController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 遥测上报：每次 XADD 带 MAXLEN——写入与裁剪一条命令完成（§5 档位 2） */
    @PostMapping("/report")
    public Mono<String> report(@org.springframework.web.bind.annotation.RequestParam String value) {
        return redis.opsForStream()
                .add(STREAM, Map.of("data", value),
                        RedisStreamCommands.XAddOptions.maxlen(MAX_LEN))   // 精确裁剪：恒留 ≤5 条
                .map(id -> "已上报: " + id.getValue());   // 回执 = Stream ID；流长度在 size 端点看
    }

    /** 内存对账出口：流长度（XLEN）——容量告警就看它（§4 决策树 A1 分支的滞后监控） */
    @GetMapping("/size")
    public Mono<String> size() {
        return redis.opsForStream().size(STREAM)
                .map(n -> "当前流长度: " + n + "（上限 " + MAX_LEN + "）");
    }
}
```

✅ **跑一下**（连投 8 帧，看长度恒为 5）：

```bash
for i in 1 2 3 4 5 6 7 8; do curl -s -X POST "http://localhost:8081/test39/trim/report?value=遥测$i"; done
echo
curl http://localhost:8081/test39/trim/size
```

预期输出（前 8 行是各帧回执；第 9 行 size 显示长度恒为 5——前 3 帧已被自动淘汰）：

```
已上报: 1762xxxxxxx-0
已上报: 1762xxxxxxx-1
...
已上报: 1762xxxxxxx-7
当前流长度: 5（上限 5）
```

看到长度恒 5 = `MAXLEN` 裁剪生效。两个生产注意点：① `approximateTrimming(true)` 让裁剪更快（Redis 按整块修剪不逐条数），但短流上不精确——遥测类"宁多留一条"的场景选它，硬上限场景选精确版；② 裁剪是**全局**的——如果同一流还有消费组要读历史，先想清楚"裁掉的帧下游还没消费"的后果（不可丢的流不能裁，回 §4 决策树第一问）。

❓ **一问自查**：场景一里如果 audit 组停了一天再回来，它能补齐这一天的帧吗？条件是什么？（能——前提是流里历史还在（没被 `MAXLEN` 裁掉）且它从自己的游标续读；这正是"多组消费"与"裁剪保护"的组合约束：**可丢数据的流才能裁，多组消费的流裁剪前要想清每组的历史需求**。）

## 9. 陷阱清单

| 陷阱 | 现象 | 修复 |
|---|---|---|
| 以为 `read()` 返回的 Flux 自带协议背压 | 消费端 backlog 无限涨 | 背压= `count + flatMap(fn, n)` + ACK 驱动，阀门全是自己设 |
| Stream 无 MAXLEN | 内存型 Redis 被历史撑爆 | `XAddOptions.maxlen(n).approximateTrimming(true)` + 滞后告警 |
| 失败也 ACK | at-least-once 变成 at-most-once，消息丢 | 只有成功路径 `acknowledge`；失败留 PEL + 重投 + 幂等消费 |
| 忘了 claim 僵尸消息 | Pod 崩溃后其 pending 消息永远卡住 | 定时 `claim(minIdleTime)` 认领重投 |
| 每会话建消费组但不销毁 | 消费组无限累积 | 会话结束 `XGROUP DESTROY` + TTL 兜底 |
| 在 Redis 上硬做端到端背压 | 信用计数器竞态 bug 频出 | 先问数据是否真的"不可丢且不可裁剪"；多数该降级或换 Kafka/RSocket |
| 多实例部署仍用进程内 Sinks 且无粘性路由 | 随机丢流（token 进了 A 的内存） | 粘性路由 或 本篇广播方案，二选一必须有 |
| Pub/Sub 被当数据通道（每请求订一条） | 订阅连接暴涨 + 断线窗口丢数据 | Pub/Sub 只当零载荷传令兵（§7.2），数据永远走 Stream |

## 10. 总结

- Sinks 是 JVM 内结构；多实例下"Map 在不同 Pod"是必然裂缝——默认粘性路由，出现扩缩容痛或多组消费需求才上广播
- 流式推送三路线：一路"直推+落地"（单实例）、二路"信号+增量"（Pub/Sub 只当传令兵）、三路"业务连接分离"（队列即契约）——升级信号：直推够不着别的实例的连接→二；业务与连接互相拖累→三
- Redis Streams ≈ `replay + 消费组 + ACK 确认`，Pub/Sub ≈ 无 replay 的 multicast；Agent 场景基本盘是 Streams
- "Redis 的背压"不是配置项而是**消费模式**：`COUNT + 有界 flatMap + ACK 驱动` 三件套就是手工版 `request(n)`；生产端用 `MAXLEN` + 滞后告警；端到端背压（信用计数器/RSocket）多数场景属于"能做但不该做"
- 决策主线始终是数据性质：可丢→裁剪+最新值；不可丢→档位 1；不可丢且必须反压生产者→档位 3 或换协议
- 横向口诀：EventBus=通知，Sinks=通知+契约+组合（进程内），Streams/Kafka=跨进程持久流（背压手工合成），RSocket=唯一协议级背压

### 合上书自测（先答再翻，规格细节优先从 §3 的规格表里找）

1. 多实例部署下进程内 Sinks 的裂缝是什么？粘性路由与跨实例广播各自的代价、升级信号是什么？
2. `read(Consumer, StreamReadOptions, StreamOffset...)` 三个参数各决定什么？`ReadOffset.lastConsumed()` 在消费组场景读的是哪些消息？
3. "Redis 的背压"三件套是哪三个旋钮？各自对应 Reactor 的什么概念？
4. 为什么失败路径不能 ACK？不 ACK 的消息去了哪里、由谁在什么时机认领？
5. `XAddOptions.maxlen(10_000).approximateTrimming(true)` 两个设置各防什么？生产端为什么不靠"让 Redis 反压生产者"？
6. 路线一的三个不变式是什么？"先落地后推送"由代码里哪个操作保证顺序？
7. 路线二里信号丢了会损失什么、不会损失什么？`convertAndSend` 返回 0 算故障吗？
8. "业务与连接层分离"的判定标准是什么？为什么同进程的两个包也算真分离？

本系列 00-08 九篇至此收官：从单进程的"会用（00-01）、会控（02-03）、会选（04）、会调（05-07）"，到跨进程的"会扩（08）"——响应式流的完整能力地图闭合。
