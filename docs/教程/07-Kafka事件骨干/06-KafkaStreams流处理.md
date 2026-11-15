# Kafka Streams 流处理

> **定位**：本文讲解 Kafka Streams 的完整模型——KStream/KTable 语义、任务与状态存储、窗口与连接、交互式查询、EOS，以及与 Flink 的选型分界。对 Agent 架构师，它回答"会话分析、成本聚合、异常检测这类**持续计算**应该用什么承载"。
>
> **读者画像**：读完 [教程 00-Agent基础与核心/00-Agent核心概念] 的工程师；要为平台建实时看板（活跃会话/分钟级成本）或对工具观测事件做实时异常检测的架构师。
>
> **前置阅读**：[教程 07-Kafka事件骨干/02-消费者与消费组 §2]（消费组即扩缩容器）；[教程 11-企业级架构主干/03-全链路可观测性]（Streams 产物是可观测管道的计算层）；[教程 15-架构师进阶/15-数据飞轮与持续改进]（离线评估与在线计算的分工）。
>
> **版本基准**：kafka-streams 4.2.1（Boot 4.1.0 BOM 的 `kafka.version=4.2.1` 托管，spring-boot-dependencies pom 实证）。**需在 pom.xml 中添加依赖**：

```xml
<!-- 版本由 Boot 4.1.0 BOM 托管（kafka.version=4.2.1）；连带拉入 rocksdbjni 10.1.3（本地状态存储引擎） -->
<dependency>
    <groupId>org.apache.kafka</groupId>
    <artifactId>kafka-streams</artifactId>
</dependency>
<!-- Spring 侧集成（KafkaStreamsBuilderFactoryBean 等） -->
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
</dependency>
<!-- Boot 4 起自动配置按模块拆分：KafkaTemplate 与 spring.kafka.* 配置键在这里 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-kafka</artifactId>
</dependency>
```


## 1. 定位：库，不是集群

Kafka Streams 是**嵌在你应用进程里的流处理库**——没有独立的 compute 集群、没有独立的资源面板。这与 Flink"独立集群 + 作业提交"是根本差异：

| 维度 | Kafka Streams | Flink |
|------|---------------|-------|
| 形态 | JVM 库（随你的 Spring Boot 服务部署） | 独立集群 + JobManager/TaskManager |
| 数据源 | Kafka（专属优化） | 多源多汇（Kafka/JDBC/CDC/Pulsar…） |
| 状态 | 本地 RocksDB + changelog 恢复 | RocksDB 后端 + checkpoint/savepoint |
| 时间语义 | 事件时间/处理时间，按流推进 | 完整 watermark 模型，乱序处理更强 |
| 运维面 | 就是微服务运维 | 多一套集群（master/HA/checkpoint 存储） |
| 适用 | Kafka 内的持续聚合/连接/会话化 | 跨源、超大状态、精确事件时间窗口 |

**选型结论**：Agent 平台的流计算几乎总是"Kafka 进、Kafka/DB 出"——用 Streams 省掉一整个 Flink 集群的运维（呼应 [教程 15-架构师进阶/18-多模型协作与供应策略] 的自建成本账）；只有当存在多源异构、超大状态（TB 级）或复杂事件时间语义时才引入 Flink。

### 深水：三档承载怎么选——普通消费组 / Streams / Flink

§1 开头的表只比了 Streams 与 Flink 两档；但架构评审里最先被问到的往往是第三档——"用普通消费者写个循环不就行了？"（[教程 07-Kafka事件骨干/02-消费者与消费组 §2]）。三档各自的甜区用三条判据切分，判据的顺序就是判断的顺序：

| 维度 | 普通消费组应用 | Kafka Streams | Flink |
|------|--------------|---------------|-------|
| 形态 | 你的微服务本体 | 内嵌库（随服务部署） | 独立集群 |
| 状态 | 自己管（DB/Redis/内存）；框架只记"读到哪"（位移，[教程 07-Kafka事件骨干/02-消费者与消费组 §3]） | 本地 RocksDB + changelog 自愈（§3） | checkpoint/savepoint + RocksDB，TB 级状态 |
| 窗口/时间语义 | 没有，要自己写 | 四种窗口 + grace + suppress 内建 | 完整 watermark 乱序模型 |
| 典型场景 | 无状态转发、每条独立处理 | Kafka 进、Kafka/DB 出的持续聚合/连接 | 多源多汇、复杂事件时间 |

三条判据（按序问，命中即停）：

1. **轻量内嵌判据——要不要"状态跟着任务走"？** 普通消费组的位移只记"读到哪"，不记"算到哪"：实例挂了，新实例从上次位移重算，聚合结果得自己保证可重算（幂等落库）。Streams 的 changelog + standby 整套机制（§10 坑一）就是为"状态跟着任务迁移"存在的；反过来，官方给 Streams 的定位本身就是轻的——"Kafka Streams has a low barrier to entry: You can quickly write and run a small-scale proof-of-concept on a single machine"（[Kafka 4.1 Streams Core Concepts](https://kafka.apache.org/41/streams/core-concepts/)）。业务若根本无状态，后两档全是负资产，普通消费组就是正解。
2. **状态复杂度判据——状态多大、要不要 join？** 单实例 GB 级以内、join 双方都在 Kafka → Streams；TB 级状态或跨源（Kafka 之外）join → Flink（Flink 能力口径出自其官方文档，属业界通行的选型分界，非本仓实证）。
3. **窗口语义判据——乱序有多乱？** "每分钟聚合 + 少量迟到" → Streams 的 grace 机制够用（§4）；要求严格的事件时间乱序重排、复杂 watermark 语义 → Flink。

还有一笔工程账：普通消费组想把"消费-变换-生产"拼成原子，得自己上生产者事务 + read_committed（[教程 07-Kafka事件骨干/03-投递语义与事务 §3.3]）；Streams 把这件事框架化成一个 `processing.guarantee`（§7）——这就是"框架税"买到的东西。

> 自查：一个"每条事件独立写 ES"的无状态转发服务，错配了 Streams，多付的是什么成本？

**外部来源**：[Kafka Streams Core Concepts（low barrier to entry）](https://kafka.apache.org/41/streams/core-concepts/) · [Flink Documentation（对比基准）](https://nightlies.apache.org/flink/flink-docs-stable/)

## 2. KStream / KTable：两种世界观

先看 KStream——事实流，每条都是新事实：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    S1["sessionId=1 事件A"] --> S2["sessionId=1 事件B"] --> S3["sessionId=2 事件C"]
```

流的世界观里三条记录互不相干、逐条流过——你关心的是"发生了什么"。

再看 KTable——状态表，同 key 后值覆盖前值：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    T1["sessionId=1 → 状态v1"] -->|"事件B 到达"| T2["sessionId=1 → 状态v2"]
```

表的世界观里同 key 只留最新——事件 B 到达把 v1 顶成 v2，你关心的是"现在是什么"。

两者的相互转化：流按 key 聚合（count/sum/aggregate）能长出表；表回放变更日志（`toStream`）又能变回流。同一份数据选哪种世界观，取决于业务关心"过程"还是"现状"。

- **KStream**：每条记录都是**追加的事实**（"发生了 X"）。会话事件、工具调用记录天然是 KStream。
- **KTable**：记录是 **upsert**（"现在状态是 Y"）；key 相同即覆盖。压实主题读进来就是 KTable。
- **对偶性**：聚合 KStream 得 KTable；KTable 的变更日志 toStream 又回到 KStream——同一数据的两种视图。**会话快照主题（compact）读为 KTable，就是全平台实时会话状态表**（[教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2] 的设计在此闭环）。
- **GlobalKTable**：不做 co-partitioning、每个实例持有全量副本——专用于**点查式连接**（如事件流 join 租户配置表：`sessionId → 租户限流规则`），代价是每实例全量存储与广播流量。

## 3. 任务、状态与弹性

先看任务怎么切——按输入分区数切 Task：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    IN["输入主题 agent.tool.audit<br/>（6 分区）"] --> T0["Task 0（分区0,3）"]
    IN --> T1["Task 1（分区1,4）"]
    IN --> T2["Task 2（分区2,5）"]
```

6 个输入分区切成 3 个 Task、每个 Task 固定管 2 个分区——并行度跟着分区数走。

再看状态怎么活——每个 Task 自带本地状态与保险：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    R0["RocksDB 目录<br/>state.dir（本地状态）"] --> CL["changelog 主题（compact）<br/>崩溃后从这里重建状态"]
```

本地 RocksDB 读写快但不持久，changelog 主题（压实）是它的完整镜像——实例崩溃后新实例从 changelog 回放重建 RocksDB，弹性不丢状态。两图合看：任务切分定并行度，状态机制定可靠性。

三条结构性规则：

1. **任务数 = 输入主题分区数**（同组任务分给不同实例）——Streams 的并行度还是分区数，扩容上限依旧受分区数约束（[教程 07-Kafka事件骨干/02-消费者与消费组 §2] 同一逻辑）。
2. **状态是本地的**：聚合/连接中间状态存本地 RocksDB，**每次状态变更同时写 changelog 主题**（自动创建、压实）。实例崩溃 → 任务迁移 → 新实例**回放 changelog 重建 RocksDB**——恢复时间与状态量成正比。`num.standby.replicas=1` 让备用实例预热状态，故障切换从"分钟级重放"降到"秒级接管"。
3. **连接的 co-partitioning 铁律**：KStream-KTable join 要求两边**分区数相同且 key 同源**——不满足时 DSL 会自动产生**重分区主题**（intermediate topic，代价是一次额外写放大）。规划主题分区时就要为 join 做准备（[教程 07-Kafka事件骨干/05-性能调优与容量规划 §2]）。

## 4. 窗口：有状态计算的时间边界

| 窗口 | 语义 | Agent 用例 |
|------|------|-----------|
| Tumbling（滚动） | 固定长度、不重叠 | 每分钟每租户 Token 消耗 |
| Hopping（跳跃） | 固定长度、按步长重叠（一事件可属多窗口） | 5 分钟窗口每 1 分钟滑动——平滑的实时成本曲线 |
| Session（会话） | 活动间隔 gap 切分，窗口不定长 | 用户交互会话切分（事件间隔 >30min 开新窗） |
| Sliding（滑动，2.7+） | 事件时间定界、随事件滑动 | 每事件前后 10 分钟内的工具调用计数（局部异常检测） |

**迟到与宽限**：窗口在"流时间"（该任务见到的最大事件时间戳）推进 `grace.ms` 后关闭；迟到超过宽限的事件被丢弃并计数（`late-record-drop` 指标）。`suppress(Suppressed.untilWindowCloses(...))` 用于"窗口关闭时只发最终值"——实时看板上"每分钟成本"的最终精确值就靠它，避免中间值闪烁。多输入流乱序时 `max.task.idle.ms` 控制是否等待缓冲中的数据再推进时间——默认 0 会放大乱序副作用，调到几百 ms 是常见权衡。

**规格与实证状态**——这张表列出本节与 §5 代码用到的窗口/抑制 API 入口。kafka-streams 4.2.1 jar 已在本地 Maven 仓库（2026-11-12 补拉，含 sources），以下全部 javap 实证（签名逐条核对）：

| API（正文使用处） | 实测签名（javap 4.2.1） | 实证状态 |
|------------------|------------------------|---------|
| `TimeWindows.ofSizeAndGrace(size, grace)` | `static TimeWindows ofSizeAndGrace(Duration, Duration)` | 已实证 |
| `TimeWindows.ofSizeWithNoGrace(size)` | `static TimeWindows ofSizeWithNoGrace(Duration)` | 已实证——**`ofSize(size)` 这个工厂不存在**（4.2.1 只有"带宽限/无宽限"两个入口，§5 经典案例的旧写法已按此修正） |
| `TimeWindows.advanceBy(step)` | `TimeWindows advanceBy(Duration)`（跳跃窗步长） | 已实证 |
| `Suppressed.untilWindowCloses(...)` | `static Suppressed<Windowed<?>> untilWindowCloses(Suppressed$StrictBufferConfig)`，配 `Suppressed.BufferConfig.unbounded()` | 已实证 |
| `SessionWindows` / `SlidingWindows` | `KGroupedStream.windowedBy(...)` 三重载分别收 `Windows<W>` / `SlidingWindows` / `SessionWindows` | 已实证（类与重载齐） |
| `max.task.idle.ms`（StreamsConfig 键） | `StreamsConfig.MAX_TASK_IDLE_MS_CONFIG = "max.task.idle.ms"` | 已实证（另见 §7 实证状态） |

## 5. DSL 速览（Spring 集成形态）

**基础案例（词频统计）**——最小可独立运行的拓扑：进一条流、按词分组、计数、写回主题。这段 DSL 用到的每个方法（`stream` / `flatMapValues` / `groupBy` / `count` / `toStream` / `to`）都已 javap 过 4.2.1 真实签名，并与 §8 场景一同款拓扑在本机 broker 实跑跑通：

```java
KStream<String, String> words = builder.stream("words");
words.flatMapValues((k, line) -> List.of(line.split(" ")))
     .groupBy((k, word) -> word)
     .count()
     .toStream()
     .to("words-count");
```

**经典案例（企业级：双管道拓扑）**——同一事件源挂两条计算管道，窗口聚合 + 交互式查询 + 异常检测：

```java
@Configuration
@EnableKafkaStreams
class StreamsConfig {

    @Bean
    KStream<String, ToolAuditEvent> toolCostPipeline(StreamsBuilder builder) {
        KStream<String, ToolAuditEvent> audits =
                builder.stream("agent.tool.audit",
                    Consumed.with(Serdes.String(), jsonSerde(ToolAuditEvent.class)));

        // 实时看板：每租户每分钟 Token 成本 → 会话快照式 KTable → 查询服务
        audits.groupByKey()
              .windowedBy(TimeWindows.ofSizeAndGrace(Duration.ofMinutes(1), Duration.ofSeconds(5)))
              .aggregate(TenantMinuteCost::new,
                  (key, event, agg) -> agg.accumulate(event),
                  Materialized.as("tenant-minute-cost"))
              .toStream()
              .to("agent.cost.realtime",
                  Produced.with(windowedKeySerde(), jsonSerde(TenantMinuteCost.class)));

        // 异常检测：5 分钟内同租户错误率超阈值 → 告警主题
        audits.filter((k, e) -> !e.success())
              .groupByKey()
              // ★ 实证修正：4.2.1 无 ofSize 工厂（只有 ofSizeAndGrace/ofSizeWithNoGrace），grace 给迟到留 1 分钟
              .windowedBy(TimeWindows.ofSizeAndGrace(Duration.ofMinutes(5), Duration.ofMinutes(1)).advanceBy(Duration.ofMinutes(1)))
              .count()
              .filter((wk, cnt) -> cnt > 20)
              .toStream()
              .map((wk, cnt) -> KeyValue.pair(wk.key(),
                  new AnomalyAlert(wk.key(), cnt, wk.window().start())))
              .to("agent.anomaly.alerts");

        return audits;
    }
}
```

要点：`Materialized.as(...)` 命名的状态存储可用于交互式查询；拓扑里每个有状态算子都要**显式想到恢复成本**（changelog 重放）。

**规格参考（Spring 侧，本地实证）**——这张表回答"上面代码块的 Spring 集成点各是什么、由谁装配"；逐项 javap 自本地 spring-kafka 4.1.0 / spring-boot-kafka 4.1.0：

| 元素 | 实测规格 | 作用 |
|------|---------|------|
| `@EnableKafkaStreams` | 标记注解，**零属性**，`@Import(KafkaStreamsDefaultConfiguration.class)` | 开启 Streams 默认装配 |
| `KafkaStreamsConfiguration` | 构造器 `(Map<String, Object>)`，`asProperties()` 转 Properties | Streams 配置的 Spring 载体 |
| `StreamsBuilderFactoryBean` | `org.springframework.kafka.config` 包 | 工厂 Bean，托管 KafkaStreams 生命周期 |
| `spring.kafka.streams.application-id` | `KafkaProperties$Streams.applicationId`，String | 拓扑应用 ID（承担消费组语义） |
| `spring.kafka.streams.bootstrap-servers` | List\<String\> | 集群地址 |
| `spring.kafka.streams.replication-factor` | Integer | 内部主题副本因子 |
| `spring.kafka.streams.state-dir` | String | RocksDB 状态目录 |

实证来源：spring-kafka-4.1.0.jar 反编译（EnableKafkaStreams / KafkaStreamsConfiguration / StreamsBuilderFactoryBean）+ spring-boot-kafka-4.1.0.jar（KafkaProperties$Streams）。

## 6. 交互式查询（IQ）：把状态直接暴露成查询服务

Streams 的状态不只为聚合服务——它可以是**查询接口背后的存储**：`KafkaStreams.store(StoreQueryParameters.fromNameAndType("tenant-minute-cost", QueryableStoreTypes.keyValueStore()))` 直接点查任意 key 的当前值。多实例时，某 key 的权威状态可能落在别的实例——通过 `metadataForAllStreamsClients()` 定位持有者，RPC 转发到目标实例。**效果：免 DB 的轻量实时查询服务**（活跃会话状态、分钟级成本），落盘长表仍交给投影服务。

## 7. exactly_once_v2：流处理的 EOS

`processing.guarantee=exactly_once_v2`（2.5+，v2 基于 KIP-447）：框架自动把"消费位移 + 状态 changelog 写入 + 输出消息"包进事务——崩溃恢复后状态与进度一致，**下游看不到重复输出**（机制即 [教程 07-Kafka事件骨干/03-投递语义与事务 §4] 的 consume-transform-produce，框架化）。代价：吞吐约降 10~30%（commit 间隔内缓存 + 事务开销）、`commit.interval.ms` 在 EOS 语义下默认 100ms~（有状态任务）——对成本聚合/异常检测这类场景通常值得；对无状态纯转发拓扑不必开。

> **实证状态（javap 4.2.1，2026-11-12）**：`processing.guarantee`（`StreamsConfig.PROCESSING_GUARANTEE_CONFIG`，取值常量 `AT_LEAST_ONCE` / `EXACTLY_ONCE_V2`）、`commit.interval.ms`、`num.standby.replicas`、`state.dir`、`max.task.idle.ms` 均为 `StreamsConfig` 配置键，键字符串值与常量逐条核对；"EOS 下 commit 间隔默认 100ms"实证自源码常量 `EOS_DEFAULT_COMMIT_INTERVAL_MS = 100L`（非 EOS 默认 `DEFAULT_COMMIT_INTERVAL_MS = 30000L`）。权威清单见 [Kafka 官方配置文档](https://kafka.apache.org/documentation/)。本节配置在 §8 场景 demo 上全部实跑。

## 8. 企业级应用场景

> **本节做什么**：正文回答了"持续计算该怎么建模（KStream/KTable）、任务与状态放在哪、窗口怎么切、怎么精确一次"；本节回答"真实企业里谁在为这件事买单、卡在哪、靠本篇哪个技术点接住"。每个重点场景配一个自包含基础 demo（全部在本机真实 broker 上实跑取证——包括 Streams 4.2.1 客户端连老版本 broker 的兼容性，也是先跑最小拓扑探针确认跑得通才敢落笔），读完你应该能对任何一个"持续计算"需求脱口说出"它该不该用 Streams、拓扑怎么搭、状态怎么暴露、语义怎么保"。

> **demo 前置**：本节 demo 直连本地 Kafka broker——`localhost:9092`（Docker 单节点 KRaft：容器名 `kafka`，镜像 `confluentinc/cp-kafka:7.7.1`，无 SASL）。**兼容性实测口径**：kafka-streams **4.2.1** 客户端库连这台 broker（7.7.1 = Kafka 3.7/3.8 线，classic 协议）——最小拓扑（filter/mapValues/groupBy/count/to）先探针实跑跑通，本节 6 个拓扑实例同进程各自运行，聚合、窗口、连接、分流、EOS 的输出全部实跑取证。下面所有 curl、控制台与命令行输出都是在这台 broker 上实跑取证的原文；offset/时间戳/窗口起点 epoch 毫秒类动态值标注「以实测为准」。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI Agent 平台·工具调用实时统计 | 运营大盘要"每个工具被调用多少次"秒级可见，调优工具描述靠它 | 批处理 T+1 满足不了线上调优节奏；自己攒内存计数重启即清零 | KStream groupBy+count + 命名状态存储（本节场景一）；输出主题喂看板 |
| AI Agent 平台·成本监控大盘 | 每租户每分钟 Token 成本滚动刷新 | 窗口未关就发中间值，大盘数字闪烁；事后批算又太慢 | TimeWindows 窗口聚合 + suppress 只发最终值（本节场景二，§4） |
| 内容/电商·事件流实时富化 | 事件分发前要拼上用户画像（套餐/等级），下游不想自己查画像库 | 逐事件点查 DB 打垮库；自建缓存又怕画像更新后旧值残留 | compact 维表主题读为 KTable + join（本节场景三，§2） |
| SaaS 平台·免 DB 活跃度查询 | "这个会话调用过几次"这类点查高频出现 | 高频点查打到 DB；状态散在各实例内存里对不上账 | 聚合进状态存储 + IQ 暴露成查询服务（本节场景四，§6） |
| 运维/AIOps·告警分级分流 | ERROR/WARN/INFO 各有各的值班群和处理 SLA | 单主题多消费组各自过滤 = 全量流量拷三份；改级别要全链路重发 | split() 按级别分流三个主题（本节场景五） |
| 金融/平台工程·拓扑结构评审 | 流处理上线前评审"数据到底怎么流"，出事故要快速定位算子 | 拓扑结构靠口口相传，翻日志猜结构 | Topology.describe() 自检出口（本节场景六） |
| 支付/审计·统计结果精确一次 | 崩溃恢复后聚合结果不能重复输出、不能回跳 | 手拼"位移 + 状态 + 输出"三段事务极易出错 | processing.guarantee=exactly_once_v2（本节场景七，§7） |
| 物联网/IoT·设备遥测窗口统计 | 每分钟每区域上报量要实时阈值告警 | 设备时钟乱序，窗口边界难对齐、迟到数据算不算 | TimeWindows + grace 迟到容忍（§4） |
| 安全风控·滑动窗口异常检测 | "每个 key 最近 5 分钟失败次数"局部计数 | 手写滑动计数器复杂且难测试 | SlidingWindows（§4 窗口表） |
| 客服/IM·会话级指标 | 用户交互间隔超阈值就算新会话，要统计会话时长/轮次 | 间隔不定长，固定窗口切不开 | SessionWindows 按 gap 切分（§4 窗口表） |
| LLM 网关·多租户限流计数 | 每租户每分钟调用数要准实时扣减与告警 | Redis 再添一套存储；普通消费组位移只记"读到哪"不记"算到哪"（[教程 07-Kafka事件骨干/02-消费者与消费组 §2]） | 窗口聚合 + 状态存储即限流计数器（§1 三档判据 2） |
| 游戏·行为漏斗实时化 | 注册→活跃→首充漏斗分钟级刷新 | 多条流关联，join 双方分区数对不齐 | KStream-KTable / KStream-KStream join + co-partitioning 规划（§3） |
| 银行/合规·审计聚合回放 | 聚合结果要求"崩溃后重算结果一字不差" | 手写幂等重算逻辑复杂、恢复窗口不可控 | changelog + standby 弹性（§10 坑一）+ EOS（§7） |
| 电商·大促实时战报 | GMV/QPS 实时滚动大屏，峰值查询不能打爆主库 | 查询压力全在 DB；实例挂了看板跟着瞎 | 状态本地化 + IQ 查询服务（本节场景四）+ standby 弹性（§3） |

> **共同判据一眼看穿**：上表全部落点共享同一条决策链——**先问"这是不是持续计算"**（事件到了独立处理一次就完事的 → 普通消费者，[教程 07-Kafka事件骨干/02-消费者与消费组 §2]）；**再问"数据进出是不是都在 Kafka"**（跨源 → Flink 或先接 Connect，§1）；**最后问"状态多大、join 分区数能不能对齐"**（GB 级内 → Streams 状态存储；TB 级 → Flink，§1/§3）。三条都过才落 Streams；窗口时间语义看 §4，投递语义看 §7。

### 8.2 重点场景 × 基础 demo：照抄就能跑

七个场景覆盖本篇全部主技术点——每个场景配一个**基础 demo**：一个拓扑类 + 一个 controller + 几条 curl/命令行，全部跑在同一个最小工程上。demo 是**自包含**的：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test63`、启动类 `ApplicationTest63`、路由前缀 `/test63/**`、profile 名与配置文件名 `application-test63.yaml` 逐字一致；工程号本身可以换（本篇 = **test63**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

三条规格（支撑知识点，场景代码里反复用到，先摆在这里）：

- **Streams 客户端 API 是阻塞式**——`KafkaStreams.start()`、`store()` 点查都是同步调用，所以 demo 选 MVC 容器（Tomcat）让阻塞落在请求线程上（与 [教程 07-Kafka事件骨干/03-投递语义与事务 §7] 同一判据）；若你的工程是 WebFlux，这些调用要包 `Mono.fromCallable(...).subscribeOn(boundedElastic)`（→ [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §8.1]）。
- **Boot 4 的 Streams 自动装配是"单应用"形态**——`KafkaStreamsAnnotationDrivenConfiguration`（spring-boot-kafka 模块，jar javap 实证存在）只在 `@EnableKafkaStreams` 时才激活（`@ConditionalOnBean(defaultKafkaStreamsBuilder)`），且一套装配只挂一个 `application.id`。本 demo 七个场景各要一个独立应用 ID（应用 ID = 消费组 ID，§5 规格表），所以不走默认装配：`StreamsEngine` 统一 `new KafkaStreams(topology, props)` 自管 6 个实例——这行代码本身就是"Streams 是库不是集群"（§1）的注脚。
- **聚合产生的状态存储一律是 timestamped 形态**——`count()/aggregate()` 内部给每个值包一层"值 + 时间戳"（`ValueAndTimestamp`），IQ 读它要用 `QueryableStoreTypes.timestampedKeyValueStore()` 再取 `.value()`；用 `keyValueStore()` 读聚合存储拿到的是包裹对象不是裸值。这是 IQ 第一个最容易踩的签名坑（本节场景四实证）。

**工程依赖（需在 pom.xml 中添加**——版本由 Boot 4.1.0 BOM 托管（`kafka.version=4.2.1`），`mvn dependency:tree` 实证解析为 kafka-streams 4.2.1 / kafka-clients 4.2.1 / spring-kafka 4.1.0；kafka-streams 连带拉入 rocksdbjni 10.1.3——本地状态存储引擎，本地 Maven 仓库已在）：

```xml
<!-- HTTP 出口：Streams 客户端 API 是阻塞式（store 点查同步等待），用 MVC（Tomcat）让阻塞落在请求线程上 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
</dependency>
<!-- 生产侧 KafkaTemplate；版本由 Boot 4.1.0 BOM 托管：spring-kafka 4.1.0 / kafka-clients 4.2.1 -->
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
</dependency>
<!-- Boot 4 起自动配置按模块拆分：Kafka 自动装配（KafkaTemplate）在这里 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-kafka</artifactId>
</dependency>
<!-- Kafka Streams 库本体；版本由 Boot 4.1.0 BOM 托管（kafka.version=4.2.1），
     连带拉入 rocksdbjni 10.1.3（本地状态存储引擎） -->
<dependency>
    <groupId>org.apache.kafka</groupId>
    <artifactId>kafka-streams</artifactId>
</dependency>
```

demo 骨架目录树（七个场景共用这一个工程，骨架在下文建好，场景里只加拓扑类与 controller）：

```text
src/main/java/test/test63/
├── ApplicationTest63.java              # 启动类：挂 profile test63（下文给出全文）
├── support/
│   ├── DemoTopics.java                 # 主题名常量：test63. 前缀集中一处（下文给出全文）
│   ├── TopicInitializer.java           # @Order(0)：启动先建全部主题（下文给出全文）
│   ├── StreamsEngine.java              # Streams 装配器：登记拓扑 + 统一配置（下文给出全文）
│   └── StreamsStarter.java             # @Order(1)：主题建好后统一启动拓扑（下文给出全文）
├── streams/
│   ├── ToolCountTopology.java          # 场景一：工具调用计数拓扑（场景一全文）
│   ├── TrafficWindowTopology.java      # 场景二：滚动窗口 + suppress（场景二全文）
│   ├── ProfileJoinTopology.java        # 场景三：画像维表 join（场景三全文）
│   ├── SessionIqTopology.java          # 场景四：会话活跃度状态表（场景四全文）
│   ├── AlertBranchTopology.java        # 场景五：告警分级分流（场景五全文）
│   └── EosCountTopology.java           # 场景七：exactly_once_v2 拓扑（场景七全文）
└── controller/
    ├── ToolCountController.java        # 场景一：注入事件 + IQ 点查（场景一全文）
    ├── TrafficWindowController.java    # 场景二：流量打点（场景二全文）
    ├── ProfileJoinController.java      # 场景三：维表维护 + 事件注入（场景三全文）
    ├── SessionIqController.java        # 场景四：点查/全表/元数据三出口（场景四全文）
    ├── AlertBranchController.java      # 场景五：告警注入（场景五全文）
    ├── TopologyController.java         # 场景六：拓扑自检出口（场景六全文）
    └── EosController.java              # 场景七：EOS 事件注入（场景七全文）
src/main/resources/
└── application-test63.yaml             # profile 配置（下文给出全文）
```

启动类全文：

```java
// test/test63/ApplicationTest63.java —— profile 与配置文件名逐字自洽
package test.test63;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 07 夹 06 篇·企业级场景基础 demo（Kafka Streams 流处理）
 * 场景一 工具调用计数 / 场景二 分钟窗调用量 / 场景三 画像维表 join / 场景四 状态 IQ 查询
 * 场景五 告警分级分流 / 场景六 拓扑自检 / 场景七 exactly_once_v2
 */
@SpringBootApplication
public class ApplicationTest63 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest63.class);
        application.setAdditionalProfiles("test63");   // 挂上 application-test63.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test63.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 Web + Kafka 就能启动；Kafka 自动装配刻意**不在**排除清单里——本 demo 就运行在 Kafka 之上）：

```yaml
server:
  port: 8081
spring:
  kafka:
    bootstrap-servers: localhost:9092   # 本地 Docker 单节点 KRaft broker（容器名 kafka，无 SASL）；Streams 侧由 StreamsEngine 读同一个值
  autoconfigure:
    exclude:
      # Kafka 自动装配刻意不在排除清单里——本 demo 就运行在 Kafka 之上
      # （spring-boot-kafka 的 KafkaStreamsAnnotationDrivenConfiguration 只在 @EnableKafkaStreams 时激活；
      #  本 demo 自管 6 个 KafkaStreams 实例、各带独立 application.id，故不启用默认装配）
      # 下面排除的是"全家桶 pom 里有依赖、但本 demo 用不到"的自动配置
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

主题名常量 `support/DemoTopics.java`（全文；`test63.` 前缀避免与 broker 上其他主题串线，清理 demo 痕迹时按前缀 `kafka-topics --delete` 即可；Streams 自动建的 repartition/changelog 内部主题按 `test63-<应用 ID>` 前缀落盘，应用关闭时不动它们，见 §10 坑二）：

```java
// test/test63/support/DemoTopics.java —— 新文件，照抄即用
package test.test63.support;

import java.util.List;

/**
 * demo 全部业务主题名集中一处：test63. 前缀避免与 broker 上其他主题串线，
 * 也让清理 demo 痕迹变成逐条 kafka-topics --delete 的事（内部 repartition/changelog
 * 主题由 Streams 按 application.id 前缀自动建、应用关闭时不动它们，见正文 §10 坑二）
 */
public final class DemoTopics {
    private DemoTopics() {
    }

    public static final String TOOL_CALLS = "test63.tool-calls";            // 场景一：工具调用事件流
    public static final String TOOL_COUNTS = "test63.tool-counts";          // 场景一：计数变更流（拓扑输出）
    public static final String TRAFFIC = "test63.traffic";                  // 场景二：入口流量事件
    public static final String TRAFFIC_PER_WINDOW = "test63.traffic-per-window"; // 场景二：窗口关闭后的最终计数
    public static final String PROFILES = "test63.profiles";                // 场景三：用户画像维表（compact）
    public static final String PROFILE_EVENTS = "test63.profile-events";    // 场景三：待富化事件流
    public static final String PROFILE_ENRICHED = "test63.profile-enriched";// 场景三：富化输出
    public static final String SESSION_EVENTS = "test63.session-events";    // 场景四：会话事件（IQ 场景输入）
    public static final String ALERTS = "test63.alerts";                    // 场景五：告警混合流
    public static final String ALERTS_CRITICAL = "test63.alerts-critical";  // 场景五：ERROR 级分流
    public static final String ALERTS_WARN = "test63.alerts-warn";          // 场景五：WARN 级分流
    public static final String ALERTS_INFO = "test63.alerts-info";          // 场景五：其余级别分流
    public static final String EOS_CALLS = "test63.eos-calls";              // 场景七：EOS 拓扑输入
    public static final String EOS_COUNTS = "test63.eos-counts";            // 场景七：EOS 拓扑输出

    /** 全部业务主题；启动时由 TopicInitializer 显式创建（PROFILES 是 compact 主题，单独建） */
    public static List<String> all() {
        return List.of(TOOL_CALLS, TOOL_COUNTS, TRAFFIC, TRAFFIC_PER_WINDOW,
                PROFILE_EVENTS, PROFILE_ENRICHED, SESSION_EVENTS,
                ALERTS, ALERTS_CRITICAL, ALERTS_WARN, ALERTS_INFO,
                EOS_CALLS, EOS_COUNTS);
    }
}
```

建主题 `support/TopicInitializer.java`（全文）——注意它跑在 `@Order(0)`：**先建主题、再启拓扑**（拓扑启动闸门 StreamsStarter 在 `@Order(1)`），避免"Streams 线程对着不存在的源主题空转重试"的启动竞态：

```java
// test/test63/support/TopicInitializer.java —— 新文件，照抄即用
package test.test63.support;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.errors.TopicExistsException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 启动即显式建全部业务主题：Streams 的输入/输出主题不能指望 broker 自动建兜底——
 * 自动建出来的分区数不受你控（broker 默认 1，生产集群可能是别的值），而
 * KStream-KTable join 的 co-partitioning 铁律（正文 §3）要求"分区数规划在先"
 */
@Component
@Order(0)
public class TopicInitializer implements ApplicationRunner {

    @Override
    public void run(ApplicationArguments args) throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of(
                "bootstrap.servers", "localhost:9092"))) {
            // 全部业务主题：单分区单副本（单节点 KRaft 的 RF 上限就是 1，正文实证）
            // 收进可变 List：下一步还要追加 compact 维表主题（stream().toList() 是不可变 List，add 会 UOE）
            List<NewTopic> topics = new ArrayList<>(DemoTopics.all().stream()
                    .map(name -> new NewTopic(name, 1, (short) 1))
                    .toList());
            // 画像维表主题单独带 compact 配置：同 key 只留最新值，重启后 KTable 视图还在
            topics.add(new NewTopic(DemoTopics.PROFILES, 1, (short) 1)
                    .configs(Map.of("cleanup.policy", "compact")));
            for (NewTopic topic : topics) {
                try {
                    admin.createTopics(List.of(topic)).all().get();
                } catch (Exception e) {
                    // 已存在不算错（demo 反复重启常见）；包一层避免 TopicExistsException 中断初始化
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw e;
                    }
                }
            }
            System.out.println("test63 topics ready: " + DemoTopics.all().size() + " 个业务主题 + 1 个 compact 维表");
        }
    }
}
```

Streams 装配器 `support/StreamsEngine.java`（全文）——demo 的核心支撑件。六个拓扑共用它拿配置（bootstrap、状态目录、副本因子……），每个拓扑按自己的应用 ID 起一个实例；IQ 点查与拓扑自检也都从它取实例：

```java
// test/test63/support/StreamsEngine.java —— 新文件，照抄即用
package test.test63.support;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.StoreQueryParameters;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.state.QueryableStoreType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * demo 的 Streams 装配器：Boot 4 的 Streams 自动装配默认只有"一个 application.id"的形态
 * （KafkaStreamsAnnotationDrivenConfiguration 在 @EnableKafkaStreams 时才激活，见 yaml 注释）；
 * 本 demo 七个场景各要一个独立应用 ID（消费组语义隔离，正文 §5 规格表），
 * 所以不走默认装配，在这里统一 new KafkaStreams(topology, props) 并登记生命周期。
 * 配置键全部用 StreamsConfig 常量而非裸字符串——键名写错编译期就暴露
 */
@Component
public class StreamsEngine {

    private final String bootstrap;

    /** 已启动实例与拓扑的登记表：IQ 点查（场景四）与拓扑自检（场景六）都从这里取 */
    private final Map<String, KafkaStreams> instances = new ConcurrentHashMap<>();
    private final Map<String, Topology> topologies = new ConcurrentHashMap<>();
    /** 注册表：拓扑在 Bean 构造期只"登记"不连接；startRegistered() 由 StreamsStarter 在主题建好后统一启动 */
    private record Pending(String applicationId, Topology topology, Map<String, Object> extra) {
    }
    private final List<Pending> pending = new CopyOnWriteArrayList<>();

    public StreamsEngine(@Value("${spring.kafka.bootstrap-servers}") String bootstrap) {
        this.bootstrap = bootstrap;
    }

    /** 以公共配置启动一个拓扑实例；extra 供个别场景覆盖（如场景七的 processing.guarantee） */
    public KafkaStreams start(String applicationId, Topology topology, Map<String, Object> extra) {
        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, applicationId);   // 应用 ID = 消费组 ID：拓扑扩缩容/位移都挂在这套语义下
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class.getName());
        props.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.StringSerde.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"); // 无位移时从头读——demo 主题随时重建，输入不丢
        props.put(StreamsConfig.REPLICATION_FACTOR_CONFIG, 1);          // 单节点 KRaft 的副本上限就是 1
        // 自报对外端点：metadataForAllStreamsClients()/IQ 远程转发都靠它定位实例
        // （不配的话元数据列表是空的——实测踩坑；多实例部署时各实例配自己的对外地址）
        props.put(StreamsConfig.APPLICATION_SERVER_CONFIG, "localhost:8081");
        props.put(StreamsConfig.STATE_DIR_CONFIG, "/tmp/test63-streams/" + applicationId); // 每个应用 ID 独立 RocksDB 目录
        // demo 全局关状态缓存：默认 10MB 缓存会把"同 key 连续更新"折叠到提交间隔才落盘，
        // 输出主题就看不到每条输入一条变更了（正文场景一验证的确定性靠它）
        props.put(StreamsConfig.STATESTORE_CACHE_MAX_BYTES_CONFIG, 0);
        extra.forEach(props::put);

        KafkaStreams streams = new KafkaStreams(topology, props);
        streams.setStateListener((now, before) ->
                System.out.println("[streams:" + applicationId + "] " + before + " -> " + now));
        streams.start();
        instances.put(applicationId, streams);
        topologies.put(applicationId, topology);
        System.out.println("[streams:" + applicationId + "] started");
        return streams;
    }

    public KafkaStreams start(String applicationId, Topology topology) {
        return start(applicationId, topology, Map.of());
    }

    /**
     * 登记一个拓扑（Bean 构造期调用，零 Kafka I/O——build() 只是离线组装节点图）。
     * 真正的 start() 推迟到 StreamsStarter（ApplicationRunner @Order(1)）：
     * 那时 TopicInitializer（@Order(0)）已把输入/输出主题建好，
     * 避免"Streams 线程先跑、源主题后建"的启动竞态
     */
    public void register(String applicationId, Topology topology, Map<String, Object> extra) {
        pending.add(new Pending(applicationId, topology, extra));
    }

    public void register(String applicationId, Topology topology) {
        register(applicationId, topology, Map.of());
    }

    /** StreamsStarter 调用：按登记顺序逐个启动 */
    public void startRegistered() {
        for (Pending p : pending) {
            start(p.applicationId(), p.topology(), p.extra());
        }
    }

    /** IQ 点查入口：store(StoreQueryParameters.fromNameAndType(...))，正文 §6 的形态 */
    public <T> T queryStore(String applicationId, String storeName, QueryableStoreType<T> type) {
        KafkaStreams streams = instances.get(applicationId);
        if (streams == null) {
            throw new IllegalStateException("no streams instance named " + applicationId);
        }
        // 再平衡期间点查会抛 InvalidStateStoreException（store 还在重建）——controller 层负责翻译成可重试提示
        return streams.store(StoreQueryParameters.fromNameAndType(storeName, type));
    }

    /** 场景六：拓扑自检——describe() 的文本就是评审与告警排查的第一手材料 */
    public String describe(String applicationId) {
        Topology topology = topologies.get(applicationId);
        if (topology == null) {
            throw new IllegalStateException("no topology named " + applicationId);
        }
        return topology.describe().toString();
    }

    /** 场景四：全部实例的元数据（单机 demo 只有一个成员；多实例部署时靠它定位 key 在谁手里） */
    public Collection<KafkaStreams> all() {
        return instances.values();
    }
}
```

拓扑启动闸门 `support/StreamsStarter.java`（全文）：

```java
// test/test63/support/StreamsStarter.java —— 新文件，照抄即用
package test.test63.support;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 拓扑启动闸门：@Order(1) 让它跑在 TopicInitializer（@Order(0)）之后——
 * "先建主题、再启拓扑"是生产姿态，避免 Streams 线程对着不存在的源主题空转重试
 */
@Component
@Order(1)
public class StreamsStarter implements ApplicationRunner {

    private final StreamsEngine engine;

    StreamsStarter(StreamsEngine engine) {
        this.engine = engine;
    }

    @Override
    public void run(ApplicationArguments args) {
        engine.startRegistered();
        System.out.println("test63 全部 Streams 拓扑已启动（6 个应用 ID）");
    }
}
```

启动成功的控制台标志（六个实例各自的 `CREATED → REBALANCING → RUNNING` 状态迁移，控制台实捕原文）：

```text
test63 topics ready: 13 个业务主题 + 1 个 compact 维表
[streams:test63-tool-count] CREATED -> REBALANCING
[streams:test63-tool-count] REBALANCING -> RUNNING
[streams:test63-tool-count] started
...（其余 5 个应用 ID 同样三行，略）
test63 全部 Streams 拓扑已启动（6 个应用 ID）
```

**输入事件去哪了**：本工程把"往 Kafka 注入事件"与"看计算结果"分成两条通道——注入走 controller 的 curl（KafkaTemplate 同步发送），结果要么在输出主题上（`docker exec kafka kafka-console-consumer` 读），要么在状态存储里（IQ 点查端点读）。这正是 Streams 应用最常见的形态：它不直接回 HTTP 响应，它是持续算的。

**场景一：Agent 平台工具调用实时统计——一次输入一条变更，状态就在本地**

- **业务现场**：Agent 平台每次工具调用发一条事件，运营大盘要"每个工具被调用多少次"实时可见；同时"调用排行榜"还要供其他服务消费（比如低频工具下线评估）。
- **痛点**：批处理 T+1 跟不上线上调优节奏；自己写内存计数，重启清零、多实例对不上账；普通消费组方案要自己解决"计数存哪、崩了怎么办"（位移只记"读到哪"不记"算到哪"，§1 三档判据 1）。
- **落点**：KStream `groupBy → count` + `Materialized.as` 命名状态存储（§5）——计数活在本地 RocksDB、changelog 保险自动生成；`toStream().to(...)` 把每次计数变更写成输出主题记录，看板/下游照常消费。
- **设计要点**：① `groupBy` 改了 key，拓扑会自动插一个 repartition 主题（§10 坑二）——代价提前心里有数；② demo 把 `statestore.cache.max.bytes` 配成 0 关掉状态缓存——默认 10MB 缓存会把"同 key 连续更新"折叠到提交间隔才落盘，你会在输出主题看到 `search=2` 而不是先 `search=1` 再 `search=2`；生产开缓存（默认值）换吞吐，观测类拓扑关缓存换逐条可见。

```java
// test/test63/streams/ToolCountTopology.java —— 新文件，照抄即用（场景一）
package test.test63.streams;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Materialized;
import org.apache.kafka.streams.kstream.Produced;
import org.springframework.stereotype.Component;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

/**
 * 场景一：工具调用次数实时统计——本篇 §5"词频统计"最小拓扑的企业级落点。
 * 事件流按工具名分组计数，两路出口：
 * ① Materialized.as("tool-counts") 命名状态存储 → 场景四同款 IQ 点查；
 * ② toStream().to(...) 计数变更流 → 下游（看板/归档）照常消费主题
 */
@Component
public class ToolCountTopology {

    public static final String APP_ID = "test63-tool-count";
    public static final String COUNTS_STORE = "tool-counts";

    ToolCountTopology(StreamsEngine engine) {
        StreamsBuilder builder = new StreamsBuilder();
        KStream<String, String> calls =
                builder.stream(DemoTopics.TOOL_CALLS, Consumed.with(Serdes.String(), Serdes.String()));

        calls.filter((key, tool) -> tool != null && !tool.isBlank())  // 脏数据不进聚合（毒丸防护）
             .groupBy((key, tool) -> tool.trim())                     // groupBy 改了 key → 自动插 repartition 主题（正文 §10 坑二）
             .count(Materialized.as(COUNTS_STORE))                    // 命名状态存储：显式命名避免自动名漂移
             .toStream()                                              // KTable 变更日志转回流（正文 §2 对偶性）
             .to(DemoTopics.TOOL_COUNTS, Produced.with(Serdes.String(), Serdes.Long()));

        engine.register(APP_ID, builder.build());
    }
}
```

```java
// test/test63/controller/ToolCountController.java —— 新文件，照抄即用（场景一）
package test.test63.controller;

import org.apache.kafka.streams.errors.InvalidStateStoreException;
import org.apache.kafka.streams.state.QueryableStoreTypes;
import org.apache.kafka.streams.state.ReadOnlyKeyValueStore;
import org.apache.kafka.streams.state.ValueAndTimestamp;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test63.streams.ToolCountTopology;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 场景一：POST 发工具调用事件 → Streams 计数 → GET 走 IQ 点查计数存储。
 * KafkaTemplate 是自动装配的（spring-boot-kafka 模块，Boot 4 拆分后的形态）
 */
@RestController
@RequestMapping("/test63/tool-count")
public class ToolCountController {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final StreamsEngine engine;

    ToolCountController(KafkaTemplate<String, String> kafkaTemplate, StreamsEngine engine) {
        this.kafkaTemplate = kafkaTemplate;
        this.engine = engine;
    }

    /** 模拟 N 次工具调用：key/value 都是工具名（key 同源让 groupBy 前的分区规则稳定） */
    @PostMapping("/calls")
    public Map<String, Object> calls(@RequestParam String tool, @RequestParam(defaultValue = "1") int n) {
        for (int i = 0; i < n; i++) {
            kafkaTemplate.send(DemoTopics.TOOL_CALLS, tool, tool);
        }
        return Map.of("sent", n, "tool", tool);
    }

    /** IQ 点查：聚合存储是 timestamped 形态（count 内部带时间戳包裹），读出 ValueAndTimestamp 后取 .value() */
    @GetMapping("/{tool}")
    public Map<String, Object> count(@PathVariable String tool) {
        try {
            ReadOnlyKeyValueStore<String, ValueAndTimestamp<Long>> store = engine.queryStore(
                    ToolCountTopology.APP_ID, ToolCountTopology.COUNTS_STORE,
                    QueryableStoreTypes.timestampedKeyValueStore());
            ValueAndTimestamp<Long> vt = store.get(tool);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tool", tool);
            result.put("count", vt == null ? 0L : vt.value());   // 没调用过 = 计数 0（存储无此 key）
            if (vt != null) {
                result.put("updatedAt", vt.timestamp());         // ValueAndTimestamp 附带最后一次更新的事件时间
            }
            return result;
        } catch (InvalidStateStoreException e) {
            // 再平衡/恢复期间状态存储不可点查——生产代码这里应该重试或转发到持有该 key 的实例（正文 §6）
            return Map.of("state", "store not queryable (rebalancing?), retry shortly");
        }
    }
}
```

✅ **跑一下**：注入 2 次 search、1 次 codegen，然后两个出口各看一遍（输出主题值是 Long，console-consumer 要指定 Long 反序列化器，否则打出乱码空行）：

```bash
curl -X POST "http://localhost:8081/test63/tool-count/calls?tool=search&n=2"
curl -X POST "http://localhost:8081/test63/tool-count/calls?tool=codegen&n=1"
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.tool-counts --from-beginning --timeout-ms 6000 \
  --property print.key=true \
  --value-deserializer org.apache.kafka.common.serialization.LongDeserializer
curl http://localhost:8081/test63/tool-count/search
curl http://localhost:8081/test63/tool-count/nonexistent
```

输出主题上的计数变更流（每条输入触发一条变更——cache=0 的口径；默认缓存下你会只看到 `search 2` 一条，以实测为准）：

```text
search	1
search	2
codegen	1
```

IQ 点查出口（updatedAt 是事件时间戳，以实测为准；查没调过的工具返回 count 0）：

```text
{"tool":"search","count":2,"updatedAt":1794497713422}
{"tool":"nonexistent","count":0}
```

两个出口看的是同一个状态：输出主题是"变更历史"（replay 得回任何时刻的快照），状态存储是"现在值"（点查免回放）。顺手验证一下 §10 坑一的状态弹性——**杀掉进程重启工程再查一次**：第一次 GET 可能返回 `{"state":"store not queryable (rebalancing?), retry shortly"}`（changelog 回放中），几秒后恢复为同样的 `{"tool":"search","count":2,...}`——计数没丢，它是从 changelog 主题重放回来的（实测确认）。

**场景二：调用量分钟窗监控大盘——suppress 让窗口只在关闭时发一次精确值**

- **业务现场**：网关/Agent 平台要"每分钟每路由调用量"滚动大盘；告警系统在"1 分钟超 50 次"时触发。
- **痛点**：不关窗就发中间值，大盘数字每条事件抖一次还永远比真实值小；等窗口关了再人工批量算，实时性又没了。
- **落点**：`TimeWindows` 滚动窗口 + `suppress(untilWindowCloses)`（§4）——窗口关闭时只发最终值；grace 给乱序留缓冲。
- **设计要点**：① demo 用 10 秒窗 + 2 秒宽限换验证速度，生产口径是 1 分钟窗 + 1~5 分钟宽限；② **窗口关闭由流时间驱动，流时间由事件推进**——demo 流程里最后那条"12 秒后的触发事件"就是关窗钥匙，没有它 suppress 会一直等下去（这是事件时间语义最容易踩的认知坑，§4"迟到与宽限"）；③ 不用 suppress 的对照形态 = 删掉那一行，输出主题立刻变成"每条输入一条中间值"。

```java
// test/test63/streams/TrafficWindowTopology.java —— 新文件，照抄即用（场景二）
package test.test63.streams;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.kstream.Suppressed;
import org.apache.kafka.streams.kstream.TimeWindows;
import org.springframework.stereotype.Component;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

import java.time.Duration;

/**
 * 场景二：调用量窗口统计（监控大盘）——滚动窗口 + suppress 只发最终值。
 * demo 用 10 秒窗 + 2 秒宽限换验证速度；生产口径是 1 分钟窗 + 1~5 分钟宽限（正文 §4 表）。
 * suppress(untilWindowCloses) 让"每条输入一条中间值闪烁"变成"窗口关闭只发一次精确值"
 */
@Component
public class TrafficWindowTopology {

    public static final String APP_ID = "test63-traffic-window";

    TrafficWindowTopology(StreamsEngine engine) {
        StreamsBuilder builder = new StreamsBuilder();
        // 流量事件 key = 路由路径（生产侧按 key 发，groupByKey 不触发 repartition）
        builder.stream(DemoTopics.TRAFFIC, Consumed.with(Serdes.String(), Serdes.String()))
               .groupByKey()
               .windowedBy(TimeWindows.ofSizeAndGrace(Duration.ofSeconds(10), Duration.ofSeconds(2)))
               .count()                                                          // 窗口内计数
               .suppress(Suppressed.untilWindowCloses(Suppressed.BufferConfig.unbounded())) // 窗口关闭才放行最终值
               .toStream()
               .map((windowedRoute, count) -> KeyValue.pair(
                       // Windowed<String> key 展平成可读字符串：路由@窗口起点 epoch 毫秒
                       windowedRoute.key() + "@" + windowedRoute.window().startTime().toEpochMilli(),
                       count))
               .to(DemoTopics.TRAFFIC_PER_WINDOW, Produced.with(Serdes.String(), Serdes.Long()));
        engine.register(APP_ID, builder.build());
    }
}
```

```java
// test/test63/controller/TrafficWindowController.java —— 新文件，照抄即用（场景二）
package test.test63.controller;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test63.support.DemoTopics;

import java.util.Map;

/**
 * 场景二：打点入口——POST 注入 N 条某路由的访问事件，窗口聚合结果在
 * test63.traffic-per-window 主题上（窗口关闭约 12 秒后才能看到，验证命令见正文）
 */
@RestController
@RequestMapping("/test63/traffic")
public class TrafficWindowController {

    private final KafkaTemplate<String, String> kafkaTemplate;

    TrafficWindowController(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @PostMapping
    public Map<String, Object> hit(@RequestParam String route, @RequestParam(defaultValue = "1") int n) {
        for (int i = 0; i < n; i++) {
            // key = 路由路径：groupByKey 不改 key，不触发 repartition（与场景一 groupBy 的代价对比是教学点）
            kafkaTemplate.send(DemoTopics.TRAFFIC, route, "hit");
        }
        return Map.of("sent", n, "route", route,
                "note", "窗口关闭（10s 窗 + 2s 宽限）后约 12 秒，结果出现在 " + DemoTopics.TRAFFIC_PER_WINDOW);
    }
}
```

✅ **跑一下**：先打 3 次 /chat、1 次 /summarize，**等 16 秒**（窗口名义上该关了），先看一眼输出主题——什么都没有；再打一条 /health（推进流时间的"关窗钥匙"），几秒后结果出现：

```bash
curl -X POST "http://localhost:8081/test63/traffic?route=/chat&n=3"
curl -X POST "http://localhost:8081/test63/traffic?route=/summarize&n=1"
sleep 16
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.traffic-per-window --from-beginning --timeout-ms 6000 \
  --property print.key=true \
  --value-deserializer org.apache.kafka.common.serialization.LongDeserializer
# 上一条命令此刻没有任何输出——窗口还没关：流时间停在最后一条事件的时刻
curl -X POST "http://localhost:8081/test63/traffic?route=/health&n=1"
sleep 6
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.traffic-per-window --from-beginning --timeout-ms 6000 \
  --property print.key=true \
  --value-deserializer org.apache.kafka.common.serialization.LongDeserializer
```

第二次消费的输出（窗口起点 1794497760000 = 对齐到 10 秒整的 epoch 毫秒，以实测为准；suppress 生效的直接证据：/chat 的中间值 1、2 一次都没出现，只有最终值 3）：

```text
/chat@1794497760000	3
/summarize@1794497760000	1
```

这个"等 16 秒没输出"不是 bug，是事件时间语义的现场教学：**窗口关闭的判据是"流时间 ≥ 窗口终点 + 宽限"，而流时间只会被新事件推进**——监控大盘场景里流量几乎不断，窗口会按墙钟节奏正常关；低流量时段就要面对这个"没人触发关窗"的形态（对策：保底事件/墙钟 punctuation，属于进阶话题）。

**场景三：事件流 × 用户画像维表 join——compact 主题读成 KTable，富化不用查库**

- **业务现场**：内容平台/电商把"用户行为事件"分发前拼上画像（套餐档位、等级），下游按画像分流营销策略。
- **痛点**：逐事件点查画像库，QPS 一高 DB 先倒；各服务自建画像缓存，画像改了旧值散落各处。
- **落点**：compact 主题读为 KTable（§2"压实主题读进来就是 KTable"）+ KStream-KTable join——画像更新走 upsert，join 永远拿到当前值；KTable 物化就在本地状态存储里，零外查。
- **设计要点**：① 维表主题必须 compact（`cleanup.policy=compact`），同 key 只留最新画像，重启后 KTable 视图完整还在；② **co-partitioning 铁律**（§3）：两边分区数必须相同且 key 同源（都是 userId）——demo 都是单分区；③ `join` 是内连接——画像还没到的用户事件**静默丢弃**（demo 里 uid99 的事件没出现在输出上），要保留就换 `leftJoin`（javap 实证：KStream 上 `leftJoin(KTable, ValueJoiner)` 同样存在）。

```java
// test/test63/streams/ProfileJoinTopology.java —— 新文件，照抄即用（场景三）
package test.test63.streams;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.KTable;
import org.apache.kafka.streams.kstream.Produced;
import org.springframework.stereotype.Component;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

/**
 * 场景三：事件流 × 用户画像维表 join——compact 主题读为 KTable（正文 §2"会话快照主题
 * 读为 KTable 就是全平台实时状态表"的企业级落点）。
 * co-partitioning 铁律：两边主题分区数必须相同（demo 都是 1）且 key 同源（都是 userId）
 */
@Component
public class ProfileJoinTopology {

    public static final String APP_ID = "test63-profile-join";

    ProfileJoinTopology(StreamsEngine engine) {
        StreamsBuilder builder = new StreamsBuilder();
        // compact 主题 → KTable：同 key 后值覆盖前值，"现在画像是什么"的世界观
        KTable<String, String> profiles =
                builder.table(DemoTopics.PROFILES, Consumed.with(Serdes.String(), Serdes.String()));
        // 事件流 → KStream：每条都是"发生了什么"
        KStream<String, String> events =
                builder.stream(DemoTopics.PROFILE_EVENTS, Consumed.with(Serdes.String(), Serdes.String()));

        events.join(profiles,
                    (event, plan) -> event + "@" + plan)   // ValueJoiner：事件值 + 画像值拼富化结果
             .to(DemoTopics.PROFILE_ENRICHED, Produced.with(Serdes.String(), Serdes.String()));
        engine.register(APP_ID, builder.build());
    }
}
```

```java
// test/test63/controller/ProfileJoinController.java —— 新文件，照抄即用（场景三）
package test.test63.controller;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test63.support.DemoTopics;

import java.util.Map;

/**
 * 场景三：画像维表维护 + 事件富化触发——两个入口对应 KTable/KStream 两路输入
 */
@RestController
@RequestMapping("/test63/profile-join")
public class ProfileJoinController {

    private final KafkaTemplate<String, String> kafkaTemplate;

    ProfileJoinController(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    /** 维表 upsert：key=userId，value=套餐档位；compact 主题压实后只留每人最新画像 */
    @PostMapping("/profiles")
    public Map<String, Object> profile(@RequestParam String user, @RequestParam String plan) {
        kafkaTemplate.send(DemoTopics.PROFILES, user, plan);
        return Map.of("upserted", user, "plan", plan,
                "note", "等 KTable 物化（约 1-2 秒）再发事件，否则 join 不到画像");
    }

    /** 事件流入口：key=userId（join 的 key 同源铁律），value=事件名 */
    @PostMapping("/events")
    public Map<String, Object> event(@RequestParam String user, @RequestParam String event) {
        kafkaTemplate.send(DemoTopics.PROFILE_EVENTS, user, event);
        return Map.of("sent", event, "user", user,
                "note", "富化结果在 " + DemoTopics.PROFILE_ENRICHED + " 主题上");
    }
}
```

✅ **跑一下**：先发画像、等 3 秒（KTable 物化），再发两条事件（uid99 没画像——内连接预期丢弃），消费富化主题；然后**改画像重发事件**验证 upsert 生效：

```bash
curl -X POST "http://localhost:8081/test63/profile-join/profiles?user=uid01&plan=pro"
sleep 3
curl -X POST "http://localhost:8081/test63/profile-join/events?user=uid01&event=search"
curl -X POST "http://localhost:8081/test63/profile-join/events?user=uid99&event=ask"
sleep 4
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.profile-enriched --from-beginning --timeout-ms 6000 --property print.key=true
# 改画像（upsert）后再发一条事件
curl -X POST "http://localhost:8081/test63/profile-join/profiles?user=uid01&plan=enterprise"
sleep 3
curl -X POST "http://localhost:8081/test63/profile-join/events?user=uid01&event=summarize"
sleep 4
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.profile-enriched --from-beginning --timeout-ms 6000 --property print.key=true
```

第一次消费（uid99 没画像，内连接直接丢弃——一条记录都没有）：

```text
uid01	search@pro
```

第二次消费（画像 upsert 后新事件立即用上新画像——KTable 的覆盖语义，§2）：

```text
uid01	search@pro
uid01	summarize@enterprise
```

**场景四：状态存储暴露成查询服务——免 DB 的活跃度点查（IQ）**

- **业务现场**：SaaS 平台运营/客服高频问"这个会话调用了几次"；大促看板要全量会话活跃度快照。
- **痛点**：点查打到 DB；自建内存计数又是"重启清零、多实例对不上账"的老故事。
- **落点**：拓扑只聚合**不出主题**（没有 `to()`），命名状态存储即查询服务；`KafkaStreams.store(StoreQueryParameters...)` 点查（§6）。
- **设计要点**：① 聚合存储是 timestamped 形态——读出 `ValueAndTimestamp` 后取 `.value()`（本节规格第 3 条的实证现场）；② 再平衡/恢复期间点查抛 `InvalidStateStoreException`——controller 翻译成"重试"提示而不是 500（多实例下正确姿势是转发到持有者，靠 `metadataForAllStreamsClients()` 定位）；③ 全表 `store.all()` 只适合小状态——规模大了换"投影落库"（§6 结尾的边界）。

```java
// test/test63/streams/SessionIqTopology.java —— 新文件，照抄即用（场景四）
package test.test63.streams;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Materialized;
import org.springframework.stereotype.Component;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

/**
 * 场景四：会话活跃度状态表——注意这个拓扑**没有 to()**：
 * 聚合结果只活在命名状态存储（本地 RocksDB 工作副本 + changelog 保险，正文 §3），
 * 消费方不读输出主题，而是走 IQ 点查把它当查询服务用（正文 §6）
 */
@Component
public class SessionIqTopology {

    public static final String APP_ID = "test63-session-iq";
    public static final String ACTIVITY_STORE = "session-activity";

    SessionIqTopology(StreamsEngine engine) {
        StreamsBuilder builder = new StreamsBuilder();
        builder.stream(DemoTopics.SESSION_EVENTS, Consumed.with(Serdes.String(), Serdes.String()))
               .groupBy((key, event) -> key)                      // 按消息 key（sessionId）分组
               .count(Materialized.as(ACTIVITY_STORE));           // 只进状态存储，不出主题
        engine.register(APP_ID, builder.build());
    }
}
```

```java
// test/test63/controller/SessionIqController.java —— 新文件，照抄即用（场景四）
package test.test63.controller;

import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsMetadata;
import org.apache.kafka.streams.errors.InvalidStateStoreException;
import org.apache.kafka.streams.state.KeyValueIterator;
import org.apache.kafka.streams.state.QueryableStoreTypes;
import org.apache.kafka.streams.state.ReadOnlyKeyValueStore;
import org.apache.kafka.streams.state.ValueAndTimestamp;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test63.streams.SessionIqTopology;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景四：把 Streams 状态存储暴露成查询服务——点查 / 全表 / 实例元数据三个出口
 */
@RestController
@RequestMapping("/test63/session-iq")
public class SessionIqController {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final StreamsEngine engine;

    SessionIqController(KafkaTemplate<String, String> kafkaTemplate, StreamsEngine engine) {
        this.kafkaTemplate = kafkaTemplate;
        this.engine = engine;
    }

    @PostMapping("/events")
    public Map<String, Object> events(@RequestParam String session, @RequestParam(defaultValue = "1") int n) {
        for (int i = 0; i < n; i++) {
            kafkaTemplate.send(DemoTopics.SESSION_EVENTS, session, "call");
        }
        return Map.of("sent", n, "session", session);
    }

    /** 点查单个会话的活跃度——IQ 点查形态（正文 §6 的 store(StoreQueryParameters...)） */
    @GetMapping("/sessions/{session}")
    public Map<String, Object> session(@PathVariable String session) {
        try {
            ReadOnlyKeyValueStore<String, ValueAndTimestamp<Long>> store = engine.queryStore(
                    SessionIqTopology.APP_ID, SessionIqTopology.ACTIVITY_STORE,
                    QueryableStoreTypes.timestampedKeyValueStore());
            ValueAndTimestamp<Long> vt = store.get(session);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("session", session);
            result.put("calls", vt == null ? 0L : vt.value());
            return result;
        } catch (InvalidStateStoreException e) {
            return Map.of("state", "store not queryable (rebalancing?), retry shortly");
        }
    }

    /** 全表扫描：store.all()——状态存储还在 RocksDB 里，规模大了要换投影落库（正文 §6 结尾的边界） */
    @GetMapping("/sessions")
    public Object sessions() {
        try {
            ReadOnlyKeyValueStore<String, ValueAndTimestamp<Long>> store = engine.queryStore(
                    SessionIqTopology.APP_ID, SessionIqTopology.ACTIVITY_STORE,
                    QueryableStoreTypes.timestampedKeyValueStore());
            List<Map<String, Object>> rows = new ArrayList<>();
            try (KeyValueIterator<String, ValueAndTimestamp<Long>> it = store.all()) {
                while (it.hasNext()) {
                    // KeyValueIterator.next() 给的是 KeyValue（key/value 两个字段的轻量载体）
                    KeyValue<String, ValueAndTimestamp<Long>> kv = it.next();
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("session", kv.key);
                    row.put("calls", kv.value.value());
                    rows.add(row);
                }
            }
            return rows;
        } catch (InvalidStateStoreException e) {
            return Map.of("state", "store not queryable (rebalancing?), retry shortly");
        }
    }

    /** 实例元数据：多实例部署时用 metadataForAllStreamsClients() 定位 key 持有者（正文 §6） */
    @GetMapping("/metadata")
    public Object metadata() {
        List<Map<String, Object>> members = new ArrayList<>();
        for (KafkaStreams streams : engine.all()) {
            for (StreamsMetadata m : streams.metadataForAllStreamsClients()) {
                Map<String, Object> member = new LinkedHashMap<>();
                member.put("host", m.host());
                member.put("port", m.port());
                member.put("stateStores", m.stateStoreNames());
                members.add(member);
            }
        }
        return members;
    }
}
```

✅ **跑一下**：注入两个会话的事件，三个出口各看一遍：

```bash
curl -X POST "http://localhost:8081/test63/session-iq/events?session=s-100&n=3"
curl -X POST "http://localhost:8081/test63/session-iq/events?session=s-200&n=1"
sleep 4
curl http://localhost:8081/test63/session-iq/sessions/s-100
curl http://localhost:8081/test63/session-iq/sessions/s-999
curl http://localhost:8081/test63/session-iq/sessions
curl http://localhost:8081/test63/session-iq/metadata
```

点查与全表（未知会话返回 0 而不是 404——"没调用过"是合法状态）：

```text
{"session":"s-100","calls":3}
{"session":"s-999","calls":0}
[{"session":"s-100","calls":3},{"session":"s-200","calls":1}]
```

元数据出口（**前提**：实例配置了 `application.server` 自报端点——StreamsEngine 里那行实测踩坑注释；不配它这个列表永远是空的，实捕确认。下面是本 demo 六实例同进程的形态，端口 8081 是 `application.server` 自报值；host/port 列表随实例数变化，以实测为准）：

```text
[{"host":"localhost","port":8081,"stateStores":["session-activity"]},
 {"host":"localhost","port":8081,"stateStores":["tool-counts"]},
 {"host":"localhost","port":8081,"stateStores":[]},
 {"host":"localhost","port":8081,"stateStores":["eos-counts"]},
 {"host":"localhost","port":8081,"stateStores":["KTABLE-SUPPRESS-STATE-STORE-0000000004","KSTREAM-AGGREGATE-STATE-STORE-0000000001"]},
 {"host":"localhost","port":8081,"stateStores":["test63.profiles-STATE-STORE-0000000000"]}]
```

最后那条空 `stateStores` 是场景五的无状态分流拓扑——`metadataForAllStreamsClients()` 顺带成了"哪些实例有状态、哪些纯转发"的巡检出口。注意倒数第二条里的 `KSTREAM-AGGREGATE-STATE-STORE-0000000001`：没起名的状态存储就长这样（自动名，§10 坑二的自保动作——显式命名——就是冲着它去的）。

**场景五：告警分级分流——一条混合流按级别劈三路，下游各用各的消费组**

- **业务现场**：运维/AIOps 平台的告警事件全部落一个主题，但 ERROR 找 on-call（分钟级 SLA）、WARN 进日报、INFO 只归档——三个下游消费节奏完全不同。
- **痛点**：三个下游都订阅同一个主题各自过滤 = 全量流量拷三份，网络与 broker 读放大 ×3；改一次分级规则要把上游重发一遍。
- **落点**：`split()`/`BranchedKStream`（首条记录只进**第一个**命中的分支，按序短路）分流到三个主题（§2 KStream 的事实流形态 + 无状态算子零状态成本）。
- **设计要点**：① **`split()` 必须显式给 `Named` 前缀**——返回 Map 的键 = split 前缀 + 每个 branch 的名字；不给前缀时键是 `KSTREAM-BRANCH-0000000000critical` 这类自动名拼接，`branches.get("critical")` 直接 NPE（本机实捕：`NullPointerException ... the return value of "java.util.Map.get(Object)" is null`——4.x split() API 最容易踩的签名坑，官方 BranchedKStream javadoc "Rules of forming the resulting Map" 一节有原文规则）；② 分流是**无状态**算子——拓扑里没有状态存储、没有 changelog，挂了直接迁移，恢复成本为零（对比场景一/四的有状态拓扑）；③ 每条告警只进一个支路（first-match 短路）——要"同时进两个支路"的广播语义得挂两条独立管道（`merge`/多源订阅）。

```java
// test/test63/streams/AlertBranchTopology.java —— 新文件，照抄即用（场景五）
package test.test63.streams;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Branched;
import org.apache.kafka.streams.kstream.BranchedKStream;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Named;
import org.apache.kafka.streams.kstream.Produced;
import org.springframework.stereotype.Component;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

import java.util.Map;

/**
 * 场景五：告警分级分流——一条告警混合流按级别劈成三路，下游各自独立消费组。
 * split()/BranchedKStream 是 2.x 旧 branch() 的替代形态（实证：4.2.1 无 branch()，
 * 只有 split() 返回 BranchedKStream）
 */
@Component
public class AlertBranchTopology {

    public static final String APP_ID = "test63-alert-branch";
    public static final String BRANCH_CRITICAL = "critical";
    public static final String BRANCH_WARN = "warn";
    public static final String BRANCH_REST = "rest";

    /** 返回 Map 的键规则：split 的 Named 前缀 + 各 branch 名（本例 = "alert-critical" 等） */
    public static String branchKey(String branchName) {
        return "alert-" + branchName;
    }

    AlertBranchTopology(StreamsEngine engine) {
        StreamsBuilder builder = new StreamsBuilder();
        // 告警行格式约定：级别:内容（如 "ERROR:OOM detected"）——按值前缀分级
        // split 必须显式给 Named 前缀"alert-"：不给时 Map 键是"KSTREAM-BRANCH-0000000000critical"
        // 这类自动名拼接，branches.get("critical") 直接 NPE（实测踩坑）
        BranchedKStream<String, String> splitter =
                builder.stream(DemoTopics.ALERTS, Consumed.with(Serdes.String(), Serdes.String()))
                       .split(Named.as("alert-"));

        Map<String, KStream<String, String>> branches = splitter
                .branch((key, line) -> line.startsWith("ERROR"), Branched.as(BRANCH_CRITICAL))
                .branch((key, line) -> line.startsWith("WARN"), Branched.as(BRANCH_WARN))
                .defaultBranch(Branched.as(BRANCH_REST));   // 兜底支路：剩余级别全进 info

        branches.get(branchKey(BRANCH_CRITICAL)).to(DemoTopics.ALERTS_CRITICAL, Produced.with(Serdes.String(), Serdes.String()));
        branches.get(branchKey(BRANCH_WARN)).to(DemoTopics.ALERTS_WARN, Produced.with(Serdes.String(), Serdes.String()));
        branches.get(branchKey(BRANCH_REST)).to(DemoTopics.ALERTS_INFO, Produced.with(Serdes.String(), Serdes.String()));
        engine.register(APP_ID, builder.build());
    }
}
```

```java
// test/test63/controller/AlertBranchController.java —— 新文件，照抄即用（场景五）
package test.test63.controller;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test63.support.DemoTopics;

import java.util.Map;

/**
 * 场景五：告警注入口——行格式"级别:内容"，拓扑按前缀 split 分流到三个主题
 */
@RestController
@RequestMapping("/test63/alerts")
public class AlertBranchController {

    private final KafkaTemplate<String, String> kafkaTemplate;

    AlertBranchController(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @PostMapping
    public Map<String, Object> alert(@RequestParam String level, @RequestParam String msg) {
        kafkaTemplate.send(DemoTopics.ALERTS, level, level + ":" + msg);
        return Map.of("sent", level + ":" + msg,
                "note", "分流目标按级别：ERROR→alerts-critical / WARN→alerts-warn / 其余→alerts-info");
    }
}
```

✅ **跑一下**：注入三级各一条，三个主题各消费一遍：

```bash
curl -X POST --url-query 'msg=OOM detected' "http://localhost:8081/test63/alerts?level=ERROR"
curl -X POST --url-query 'msg=lag spike' "http://localhost:8081/test63/alerts?level=WARN"
curl -X POST --url-query 'msg=deploy done' "http://localhost:8081/test63/alerts?level=INFO"
sleep 4
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 --topic test63.alerts-critical --from-beginning --timeout-ms 6000 --property print.key=true
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 --topic test63.alerts-warn --from-beginning --timeout-ms 6000 --property print.key=true
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 --topic test63.alerts-info --from-beginning --timeout-ms 6000 --property print.key=true
```

三个输出主题各一条（每条告警只进自己的支路，key 原样带过）：

```text
# test63.alerts-critical
ERROR	ERROR:OOM detected
# test63.alerts-warn
WARN	WARN:lag spike
# test63.alerts-info
INFO	INFO:deploy done
```

**场景六：拓扑结构评审——describe() 把"数据怎么流"变成一眼可读的文本**

- **业务现场**：流处理上线前的架构评审要确认"事件到底经过哪些算子、状态存哪、分了几个子拓扑"；线上告警时快速定位是哪个算子的锅。
- **痛点**：拓扑结构靠口口相传；DSL 链看着短，落成物理拓扑可能劈成多个子拓扑（自动 repartition）、多出几个状态存储——不看物理结构根本不知道恢复成本在哪。
- **落点**：`Topology.describe()`（§6 IQ 同源的官方自检出口）——demo 把它直接暴露成 REST 端点。
- **设计要点**：① describe() 的文本里 **sub-topology 边界 = repartition 边界**——场景一拓扑劈成两段，正是因为 groupBy 改了 key；② 文本里的 `stores: [...]` 直接告诉你哪些算子背状态存储（=背 changelog 恢复成本）；③ describe 显示的内部主题名不带应用 ID 前缀，物理主题名是 `<应用 ID>-<名字>`——`kafka-topics --list` 一对照就分清了（实测：describe 写 `tool-counts-repartition`，物理主题是 `test63-tool-count-tool-counts-repartition`）。

```java
// test/test63/controller/TopologyController.java —— 新文件，照抄即用（场景六）
package test.test63.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test63.support.StreamsEngine;

/**
 * 场景六：拓扑自检出口——describe() 文本直接回给调用方：
 * 评审时贴它对结构、告警时贴它认子拓扑，比重启看日志快得多
 */
@RestController
@RequestMapping("/test63/topology")
public class TopologyController {

    private final StreamsEngine engine;

    TopologyController(StreamsEngine engine) {
        this.engine = engine;
    }

    /** GET /test63/topology/{applicationId} → Topology.describe() 原文（text/plain） */
    @GetMapping(value = "/{applicationId}", produces = "text/plain;charset=UTF-8")
    public String topology(@PathVariable String applicationId) {
        return engine.describe(applicationId);
    }
}
```

✅ **跑一下**：把场景一（有状态、带 repartition）与场景五（无状态、带分支）的拓扑各拉一遍：

```bash
curl http://localhost:8081/test63/topology/test63-tool-count
curl http://localhost:8081/test63/topology/test63-alert-branch
```

场景一拓扑原文（两个子拓扑——第 0 段止于 `tool-counts-repartition-sink`，第 1 段从 `tool-counts-repartition-source` 接手：这就是 §10 坑二"改 key 自动插 repartition"的物理形态；`KSTREAM-AGGREGATE-0000000003 (stores: [tool-counts])` 就是状态存储所在）：

```text
Topologies:
   Sub-topology: 0
    Source: KSTREAM-SOURCE-0000000000 (topics: [test63.tool-calls])
      --> KSTREAM-FILTER-0000000001
    Processor: KSTREAM-FILTER-0000000001 (stores: [])
      --> KSTREAM-KEY-SELECT-0000000002
      <-- KSTREAM-SOURCE-0000000000
    Processor: KSTREAM-KEY-SELECT-0000000002 (stores: [])
      --> tool-counts-repartition-filter
      <-- KSTREAM-FILTER-0000000001
    Processor: tool-counts-repartition-filter (stores: [])
      --> tool-counts-repartition-sink
      <-- KSTREAM-KEY-SELECT-0000000002
    Sink: tool-counts-repartition-sink (topic: tool-counts-repartition)
      <-- tool-counts-repartition-filter

  Sub-topology: 1
    Source: tool-counts-repartition-source (topics: [tool-counts-repartition])
      --> KSTREAM-AGGREGATE-0000000003
    Processor: KSTREAM-AGGREGATE-0000000003 (stores: [tool-counts])
      --> KTABLE-TOSTREAM-0000000007
      <-- tool-counts-repartition-source
    Processor: KTABLE-TOSTREAM-0000000007 (stores: [])
      --> KSTREAM-SINK-0000000008
      <-- KSTREAM-AGGREGATE-0000000003
    Sink: KSTREAM-SINK-0000000008 (topic: test63.tool-counts)
      <-- KTABLE-TOSTREAM-0000000007
```

场景五拓扑原文（单子拓扑、全节点 `stores: []`——无状态分流，一条劈三路；`alert-` 节点是 split 本体，三个分支名清晰可见）：

```text
Topologies:
   Sub-topology: 0
    Source: KSTREAM-SOURCE-0000000000 (topics: [test63.alerts])
      --> alert-
    Processor: alert- (stores: [])
      --> alert-critical, alert-rest, alert-warn
      <-- KSTREAM-SOURCE-0000000000
    Processor: alert-critical (stores: [])
      --> KSTREAM-SINK-0000000005
      <-- alert-
    Processor: alert-rest (stores: [])
      --> KSTREAM-SINK-0000000007
      <-- alert-
    Processor: alert-warn (stores: [])
      --> KSTREAM-SINK-0000000006
      <-- alert-
    Sink: KSTREAM-SINK-0000000005 (topic: test63.alerts-critical)
      <-- alert-critical
    Sink: KSTREAM-SINK-0000000006 (topic: test63.alerts-warn)
      <-- alert-warn
    Sink: KSTREAM-SINK-0000000007 (topic: test63.alerts-info)
      <-- alert-rest
```

**场景七：统计结果精确一次——exactly_once_v2 的配置形态与读侧纪律**

- **业务现场**：支付/审计类聚合（每工具/每租户计数要进结算）不允许"崩溃恢复后同一笔统计出现两次"。
- **痛点**：手拼"消费位移 + 状态 changelog + 输出主题"三段事务（[教程 07-Kafka事件骨干/03-投递语义与事务 §4]）极易出错——Streams 把它框架化成一个配置键。
- **落点**：`processing.guarantee=exactly_once_v2`（§7，KIP-447）——三件事在同一事务里原子提交；代价是吞吐税与 `commit.interval.ms` 默认从 30 秒变 100 毫秒（StreamsConfig 源码实证：`DEFAULT_COMMIT_INTERVAL_MS = 30000`、`EOS_DEFAULT_COMMIT_INTERVAL_MS = 100`）。
- **设计要点**：① 拓扑结构与场景一同型——**差别只在启动配置的两个键**，这就是"框架税买到的东西"最直观的对照；② 读侧纪律：消费 EOS 输出必须 `--isolation-level read_committed`（事务未提交/已中止的记录不可见）——demo 里没有中止事务所以两种隔离级别读起来一样，但**纪律必须先立**（生产里 abort 的时刻你说了不算）；③ EOS 只画在 Kafka 圈内——拓扑外的 HTTP/DB 副作用不豁免（§10 坑三）。

```java
// test/test63/streams/EosCountTopology.java —— 新文件，照抄即用（场景七）
package test.test63.streams;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Materialized;
import org.apache.kafka.streams.kstream.Produced;
import org.springframework.stereotype.Component;
import test.test63.support.DemoTopics;
import test.test63.support.StreamsEngine;

import java.util.Map;

/**
 * 场景七：exactly_once_v2 配置形态——拓扑结构与场景一同型（分组计数），
 * 差别只有 register() 的 extra 两个键：processing.guarantee 与 commit.interval.ms。
 * EOS 原子绑定的三件事（位移提交/状态更新/输出写入）见正文 §7 与 §10 坑三
 */
@Component
public class EosCountTopology {

    public static final String APP_ID = "test63-eos-count";
    public static final String COUNTS_STORE = "eos-counts";

    EosCountTopology(StreamsEngine engine) {
        StreamsBuilder builder = new StreamsBuilder();
        builder.stream(DemoTopics.EOS_CALLS, Consumed.with(Serdes.String(), Serdes.String()))
               .groupBy((key, tool) -> tool)
               .count(Materialized.as(COUNTS_STORE))
               .toStream()
               .to(DemoTopics.EOS_COUNTS, Produced.with(Serdes.String(), Serdes.Long()));

        engine.register(APP_ID, builder.build(), Map.of(
                // exactly_once_v2：框架把"消费位移 + changelog + 输出主题"包进同一事务（2.5+，KIP-447）
                StreamsConfig.PROCESSING_GUARANTEE_CONFIG, StreamsConfig.EXACTLY_ONCE_V2,
                // EOS 下有状态任务的默认提交间隔约 100ms（正文 §7）——demo 显式写出留档
                StreamsConfig.COMMIT_INTERVAL_MS_CONFIG, 100));
    }
}
```

```java
// test/test63/controller/EosController.java —— 新文件，照抄即用（场景七）
package test.test63.controller;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test63.support.DemoTopics;

import java.util.Map;

/**
 * 场景七：EOS 拓扑的事件注入口——输出主题用 --isolation-level read_committed 消费
 * 才是"事务性应用"的正确读法（正文场景七的验证命令演示了这点）
 */
@RestController
@RequestMapping("/test63/eos")
public class EosController {

    private final KafkaTemplate<String, String> kafkaTemplate;

    EosController(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @PostMapping("/calls")
    public Map<String, Object> calls(@RequestParam String tool, @RequestParam(defaultValue = "1") int n) {
        for (int i = 0; i < n; i++) {
            kafkaTemplate.send(DemoTopics.EOS_CALLS, tool, tool);
        }
        return Map.of("sent", n, "tool", tool);
    }
}
```

✅ **跑一下**：注入 2 次 search、1 次 codegen，用 `read_committed` 消费输出；再用默认的 `read_uncommitted` 对照一遍：

```bash
curl -X POST "http://localhost:8081/test63/eos/calls?tool=search&n=2"
curl -X POST "http://localhost:8081/test63/eos/calls?tool=codegen&n=1"
sleep 5
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.eos-counts --from-beginning --timeout-ms 6000 \
  --isolation-level read_committed \
  --property print.key=true \
  --value-deserializer org.apache.kafka.common.serialization.LongDeserializer
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test63.eos-counts --from-beginning --timeout-ms 6000 \
  --property print.key=true \
  --value-deserializer org.apache.kafka.common.serialization.LongDeserializer
```

`read_committed`（事务性消费的正确读法）：

```text
search	1
search	2
codegen	1
```

`read_uncommitted`（默认；demo 没有中止事务，两档一致——生产里 abort 的时刻不由你决定，读侧纪律必须常开）：

```text
search	1
search	2
codegen	1
```

两个口径一眼看穿这个场景的教学点：**拓扑代码与场景一同型（同一条"分组计数"链），"精确一次"是配置出来的不是写出来的**——这正是 §1"框架税"的实物形态。同时记得 §10 坑三的边界：如果这个拓扑里再塞一个"每次计数超阈值就发 HTTP 告警"的 processor，EOS 帮不了它——故障重放时那条 HTTP 会再发一遍，圈外出口要自己幂等。

### 8.3 一问自查

不看正文，口头回答（答不上来就翻回对应小节）：

1. 场景一为什么把 `statestore.cache.max.bytes` 配成 0？默认缓存下输出主题会变成什么样？
2. 场景二里"等 16 秒窗口没关、再打一条事件才关"——关窗的判据链是什么？（流时间 → 事件推进 → 窗口终点 + 宽限，§4）
3. 场景三里 uid99 的事件为什么没出现在富化输出上？要保留它该换哪个 API？
4. 场景四 IQ 点查为什么要用 `timestampedKeyValueStore()`？`application.server` 不配会发生什么？
5. 场景五 `branches.get("critical")` 为什么会 NPE？返回 Map 的键由哪两段拼成？
6. 场景七的拓扑代码与场景一逐字相同，"精确一次"从哪来？读侧要配什么？

> 自查：把上面七个场景在你自己的业务里各找一个对应物，说出它"卡在哪一条"——卡点说不出来的，说明场景还没真落到你的系统里。

## 9. 适用场景与不适用场景

### 适用场景

- 实时可观测聚合：每租户/每模型分钟级 Token 与成本（[教程 11-企业级架构主干/08-成本治理与Token计量] 的在线侧）
- 会话实时状态表与活跃度看板（KTable + IQ）
- 流式异常检测：错误率/延迟突增告警（[项目 09-智能运维AIOps平台] 的实时层）
- 评估数据集的持续物化（在线样本流 → 离线评估集主题，[教程 15-架构师进阶/15-数据飞轮与持续改进]）

### 不适用场景

- 单条事件的处理逻辑（就是普通消费者，不需要拓扑）
- 需要跨源 join（Kafka 之外）或 TB 级状态/复杂 watermark → Flink
- 强依赖外部系统事务性的处理（EOS 不覆盖外部副作用，[教程 07-Kafka事件骨干/03-投递语义与事务] §3.3]）
- 低延迟同步查询接口（IQ 是辅助；高频点查用专门的存储）

## 10. 常见误区与反模式

1. **有状态算子不限窗口**——状态无限增长直到 RocksDB/磁盘打爆；每个聚合都问"这个状态的生命周期是什么"。
2. **join 两边分区数不同且以为没有代价**——重分区主题的写放大与延迟默默发生；规划期对齐。
3. **GlobalKTable 当万能解**——全量广播随上游线性增长，大表 + 多实例 = 广播风暴。
4. **忘了 standby**——实例重启全量重放 changelog，恢复窗口内该任务分区消费停滞（表现为 lag 尖刺）。
5. **在拓扑里调外部服务做阻塞调用**——Streams 线程被外部 RTT 拖住，背压传导到 poll 间隔；外部调用走独立异步通道或改为查本地状态。

### 新手三坑（官方口径证据）

下面三坑按"事故现场 → 官方口径 → 自保动作"展开。引文均为 Kafka 4.1 官方文档**原文**（附中文转译）；涉及的配置键与 API 已全部 javap 过本地 4.2.1 jar（§4/§7 实证状态表），坑二另附 4.2.1 内部主题命名实测补记（本批 §8 场景 demo 的取证）。

#### 坑一：状态到底在哪？"在 Kafka 里"是错的——本地 RocksDB 是工作副本，changelog 只是保险

**事故现场**：以为聚合状态像普通消息一样存放在集群里，清了实例磁盘上的 `state.dir` 目录（或换机器部署）后，以为"接着算就行"——实际是该任务名下所有分区的消费停摆，进入一段与状态量成正比的恢复窗口。

**白话机制 + 类比**：工作副本永远是本地的 RocksDB（读快、写路径短）；changelog（变更日志主题——状态每一次更新的追加流水，自动压实）是它的保险。类比：柜员手上的**活期余额本**是工作副本，**交易流水账**是保险——余额本丢了不可怕，按流水从头重演一遍就能回到断点。官方对恢复时序的原话（注意"先……再……"）：

> "If tasks run on a machine that fails and are restarted on another machine, Kafka Streams guarantees to restore their associated state stores to the content before the failure by replaying the corresponding changelog topics **prior to resuming** the processing on the newly started tasks."
> —— [Kafka 4.1 Streams Architecture](https://kafka.apache.org/41/streams/architecture/)

中文转译：任务迁移后，新实例**先回放 changelog 重建状态、再恢复处理**——恢复不是后台慢慢补的，恢复期内该分区的消费就是停滞的，表现即 [教程 07-Kafka事件骨干/02-消费者与消费组 §5] 的 lag 尖刺。官方紧接着承认了这个成本，并给出减震器 standby（热备副本——在其他实例上持续追平的影子状态）：

> "Note that the cost of task (re)initialization typically depends primarily on the time for restoring the state by replaying the state stores' associated changelog topics."
> "Standby replicas are shadow copies of local state stores... A task that was previously running on a failed instance is preferred to restart on an instance that has standby replicas so that the local state store restoration process from its changelog can be minimized."
> "Starting in 2.6, Kafka Streams will guarantee that a task is only ever assigned to an instance with a fully caught-up local copy of the state, if such an instance exists."
> —— [Kafka 4.1 Streams Architecture / Configs（num.standby.replicas）](https://kafka.apache.org/41/streams/developer-guide/config-streams/)

**自保动作**：① 把"恢复时长 ≈ changelog 回放量"写进容量预估——GB 级状态就是分钟级恢复窗口；② `num.standby.replicas=1` 让故障切换从"全量重放"降为"热备接管"（2.6+ 还有"优先派给已追平实例"的保证）；③ changelog 是 compact 压实主题（[教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2]），但压实不能替代容量规划；④ 恢复进行中不给该实例路由流量，盯恢复进度而非假设"秒级切换"。

> 自查：任务迁移后，新实例是"边算边补状态"还是"补完才算"？这个差别在生产监控上表现为哪个指标？

#### 坑二：改了 key，集群里悄悄多出一个内部主题——repartition

**事故现场**：上线两周，运维发现集群多出一批 `<app-id>-xxx-repartition` 主题，没人建过、删又不敢删，磁盘占用持续上涨。

**白话机制 + 类比**：聚合/连接要求同 key 落同分区；当 DSL 链上有算子**改了 key**（`groupBy`/`selectKey`/`map` 之后接聚合），前后两段的分区规则对不上，Streams 自动插一次"按新 key 重新分发"——实现载体就是一个内部主题。类比：分拣线中途换成"按新编号分拣"的规则，前后两段的格口对不上，只能先把包裹倒进一个**临时中转筐**重新贴标再进下一段——这个筐就是 repartition 主题，而且它不打招呼。官方对来源的原话：

> "A single DSL operator may compile down to multiple Processors and State Stores, and if required repartition topics."
> —— [Kafka 4.1 Streams Developer Guide: Naming Operators](https://kafka.apache.org/41/streams/developer-guide/dsl-topology-naming/)

**三个要命的细节（官方口径）**：

> "The internal topics follow the naming convention `<application.id>-<operatorName>-<suffix>`, but this convention is not guaranteed for future releases."
> "For internal repartition topics, the compaction policy is delete and the retention time is -1 (infinite)."
> —— [Kafka 4.1 Streams Developer Guide: Managing Topics](https://kafka.apache.org/41/streams/developer-guide/manage-topics/)

中文转译：① 自动生成的名字内嵌算子序号，**拓扑里增删一个算子名字就漂移**——老 repartition/状态主题沦为无人认领的孤儿；② repartition 主题 retention 是**无限**——已消费记录按 `repartition.purge.interval.ms`（默认 30 秒）被清理，但主题本身常驻，不清理它就永远在；③ 内部主题由应用自动创建，broker 开了安全时还得给 Streams 客户端建主题的 admin 权限（官方 Managing Topics 安全注记）。

**自保动作**：① 生产拓扑给有状态算子**显式命名**——官方命名速查表：聚合 repartition 用 `Grouped`、KStream-KStream join 用 `StreamJoined`、KStream-KTable join 用 `Joined`、状态存储用 `Materialized`；② 上 `ensure.explicit.internal.resource.naming=true`——官方口径是"the application will refuse to start if any internal resource has an auto-generated name"（拒绝启动永远比线上名字漂移便宜）；③ 想清理历史 repartition/孤儿内部主题，官方路径是**停全部实例 + Application Reset Tool**，不是手动删主题；④ 把内部主题纳入磁盘与告警视野——它们是应用"替你建的"，也得"替你看着"。

**4.2.1 实测补记**：本批在本地 broker 上实建拓扑取证（§8 场景）——**显式命名**的状态存储（`Materialized.as("tool-counts")`）产出的内部主题叫 `test63-tool-count-tool-counts-repartition` / `test63-tool-count-tool-counts-changelog`（`<应用 ID>-<存储名>-<后缀>`，名字里不再有 KSTREAM-AGGREGATE 序号）；**没起名**的存储仍走自动名（实测 `test63-traffic-window-KSTREAM-AGGREGATE-STATE-STORE-0000000001-changelog`、suppress 自带的 `KTABLE-SUPPRESS-STATE-STORE-0000000004-changelog`）。"显式命名"这条自保动作在 4.2.1 的效果，就是把"无意义的自动序号名"换成"你的业务名"——名字仍会随拓扑改动漂移（重命名存储 = 换主题），但至少可读、可追溯到业务。

> 自查：`<app-id>-KSTREAM-AGGREGATE-STATE-STORE-0000000002-changelog` 这样的自动生成名字，为什么对"拓扑还会继续改"的系统是定时炸弹？

#### 坑三：exactly_once_v2 的"精确一次"只画在 Kafka 圈内——外部副作用不豁免

**事故现场**：开了 `exactly_once_v2`，输出主题确实无重复；但拓扑里某个 processor 顺带往告警系统发 HTTP——故障重放后同一告警发了三次。开发者一脸懵："我不是精确一次了吗？"

**官方口径**（这段话同时给出了保障的定义与边界）：

> "it guarantees that for any record read from the source Kafka topics, its processing results will be reflected exactly once in the output Kafka topic as well as in the state stores for stateful operations... Kafka Streams tightly integrates with the underlying Kafka storage system and ensure that commits on the input topic offsets, updates on the state stores, and writes to the output topics will be completed atomically instead of treating Kafka as an external system that may have side-effects."
> —— [Kafka 4.1 Streams Core Concepts: Processing Guarantees](https://kafka.apache.org/41/streams/core-concepts/)

中文转译：保障圈 = **消费位移提交 + 状态存储更新 + 输出主题写入**三件事原子完成。官方措辞反着读就是边界——"不把 Kafka 当成可能有副作用的外部系统"：圈内之所以精确一次，是因为这三样全在 Kafka 里；**圈外的一切（DB 写入、HTTP 调用、告警发送）都是"可能有副作用的外部系统"**，不在保障内。

先看保障圈内——`exactly_once_v2` 原子绑定的三件事：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    OFFSET["消费位移提交"]
    STATE["状态更新<br/>（changelog 主题）"]
    OUT["输出主题写入"]
```

这三者在同一事务里提交——要么全成、要么全不发生，Streams 重放时它们不会再重复。

再看保障圈外——副作用自担的三个出口：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    DB[("业务库写入")]
    HTTP["外部 HTTP 调用<br/>（告警/工单/回调）"]
    THIRD[("任意第三方系统")]
```

这三类在 Kafka 事务边界之外——重放时它们会**再来一遍**，没有任何机制替你挡。

两图合看的结论：**圈内的"精确一次"是 Kafka 圈内的精确一次**——每条圈外出口（输出主题写完之后的下游动作）都必须自带幂等键，这是"精确一次"最常见的误读点。

类比：这是物流的"仓库到仓库保价"条款——干线（Kafka 内部）丢了照赔；出了库门到你家门口（外部系统）那一段，要么自己买保险（幂等设计），要么自担损失。机制上这与普通消费者的 EOS 拼图完全同构（[教程 07-Kafka事件骨干/03-投递语义与事务 §4]）——Streams 只是替你把圈内那段拼好了。

**自保动作**：① 盘点拓扑里每一个圈外出口，逐个幂等化（[教程 07-Kafka事件骨干/03-投递语义与事务 §5]）；② 事务语义自身的边界与代价见 [教程 07-Kafka事件骨干/03-投递语义与事务 §3.3]；③ 无状态纯转发拓扑不必开 EOS——付了吞吐税（§7），买的保障也覆盖不到你唯一的那类出口。

> 自查：`exactly_once_v2` 原子提交的三样东西是什么？你的拓扑里有哪些东西不在其中？

## 11. 总结

Kafka Streams 用"库"的形态给了你一套**与分区同构并行、本地状态 + changelog 自愈、可 EOS** 的持续计算能力——Agent 平台的实时成本、会话状态、异常检测这三类计算刚好落在它的甜区。数据如何进出 Kafka 生态（CDC、Schema 演化、跨集群）是下一篇的主题：[教程 07-Kafka事件骨干/07-Connect与数据生态]。

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. KStream 与 KTable 的对偶性：聚合 KStream 得到什么？KTable 的变更日志 toStream 回到什么？（§2）
2. `@EnableKafkaStreams` 有几个属性、靠什么机制生效？`spring.kafka.streams.application-id` 承担了哪套既有语义？（§5 规格表）
3. join 触发自动重分区主题的条件是什么？代价出现在哪条链路上？（§3）
4. `exactly_once_v2` 的代价是什么、什么拓扑不必开？（§7）
5. 窗口的 `grace.ms` 与 `Suppressed.untilWindowCloses` 各管什么？迟到超宽限的事件去哪了？（§4）
6. 任务迁移后状态怎么回来？`num.standby.replicas` 改变的是恢复的哪种形态？（§10 坑一）
7. 集群里冒出的 `<app-id>-…-repartition` 主题从哪来、为什么 retention 是无限的？防名字漂移的正确姿势是什么？（§10 坑二）
8. `exactly_once_v2` 原子提交的三样东西是什么？圈外出口靠什么兜底？（§10 坑三）

**外部来源**：[Kafka Streams Developer Guide](https://kafka.apache.org/documentation/streams/) · [KIP-447: EOS v2](https://cwiki.apache.org/confluence/display/KAFKA/KIP-447%3A+Producer+scalability+for+exactly_once_semantics) · [Flink 官网（对比基准）](https://nightlies.apache.org/flink/flink-docs-stable/)
