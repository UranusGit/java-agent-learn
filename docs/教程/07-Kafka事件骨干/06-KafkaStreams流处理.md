# Kafka Streams 流处理

> **定位**：本文讲解 Kafka Streams 的完整模型——KStream/KTable 语义、任务与状态存储、窗口与连接、交互式查询、EOS，以及与 Flink 的选型分界。对 Agent 架构师，它回答"会话分析、成本聚合、异常检测这类**持续计算**应该用什么承载"。
>
> **读者画像**：读完 [教程 00-Agent基础与核心/00-Agent核心概念] 的工程师；要为平台建实时看板（活跃会话/分钟级成本）或对工具观测事件做实时异常检测的架构师。
>
> **前置阅读**：[教程 07-Kafka事件骨干/02-消费者与消费组 §2]（消费组即扩缩容器）；[教程 11-企业级架构主干/03-全链路可观测性]（Streams 产物是可观测管道的计算层）；[教程 15-架构师进阶/15-数据飞轮与持续改进]（离线评估与在线计算的分工）。
>
> **版本基准**：kafka-streams 4.1.x。**需在 pom.xml 中添加依赖**（版本须与 spring-kafka 拉入的 kafka-clients 对齐，用 `mvn dependency:tree` 核对）：

```xml
<dependency>
    <groupId>org.apache.kafka</groupId>
    <artifactId>kafka-streams</artifactId>
    <version>4.1.0</version>
</dependency>
<!-- Spring 侧集成（KafkaStreamsBuilderFactoryBean 等） -->
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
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

1. **轻量内嵌判据——要不要"状态跟着任务走"？** 普通消费组的位移只记"读到哪"，不记"算到哪"：实例挂了，新实例从上次位移重算，聚合结果得自己保证可重算（幂等落库）。Streams 的 changelog + standby 整套机制（§9 坑一）就是为"状态跟着任务迁移"存在的；反过来，官方给 Streams 的定位本身就是轻的——"Kafka Streams has a low barrier to entry: You can quickly write and run a small-scale proof-of-concept on a single machine"（[Kafka 4.1 Streams Core Concepts](https://kafka.apache.org/41/streams/core-concepts/)）。业务若根本无状态，后两档全是负资产，普通消费组就是正解。
2. **状态复杂度判据——状态多大、要不要 join？** 单实例 GB 级以内、join 双方都在 Kafka → Streams；TB 级状态或跨源（Kafka 之外）join → Flink（Flink 能力口径出自其官方文档，属业界通行的选型分界，非本仓实证）。
3. **窗口语义判据——乱序有多乱？** "每分钟聚合 + 少量迟到" → Streams 的 grace 机制够用（§4）；要求严格的事件时间乱序重排、复杂 watermark 语义 → Flink。

还有一笔工程账：普通消费组想把"消费-变换-生产"拼成原子，得自己上生产者事务 + read_committed（[教程 07-Kafka事件骨干/03-投递语义与事务 §3.3]）；Streams 把这件事框架化成一个 `processing.guarantee`（§7）——这就是"框架税"买到的东西。

> 自查：一个"每条事件独立写 ES"的无状态转发服务，错配了 Streams，多付的是什么成本？

**外部来源**：[Kafka Streams Core Concepts（low barrier to entry）](https://kafka.apache.org/41/streams/core-concepts/) · [Flink Documentation（对比基准）](https://nightlies.apache.org/flink/flink-docs-stable/)

## 2. KStream / KTable：两种世界观

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    S1["KStream：事实流<br/>sessionId=1 事件A"] --> S2["sessionId=1 事件B"]
    S2 --> S3["sessionId=2 事件C"]
    T1["KTable：状态表<br/>sessionId=1 → 状态v1"] -->|"事件B 到达"| T2["sessionId=1 → 状态v2"]
    S2 -->|"按 key 聚合<br/>（count/sum/aggregate）"| T2
    T2 -->|"变更日志<br/>（toStream）"| S2
    style S1 fill:#e3f2fd
    style S2 fill:#e3f2fd
    style S3 fill:#e3f2fd
    style T1 fill:#c8e6c9
    style T2 fill:#c8e6c9
```

读图要点：蓝色 KStream 把每条记录当新事实（三条互不相干），绿色 KTable 按键覆盖（同 key 后值顶前值）——两条双向边是两者的相互转化：流聚合能长出表、表回放变更日志又能变回流；同一份数据选哪种世界观，取决于你关心"过程"还是"现状"。

- **KStream**：每条记录都是**追加的事实**（"发生了 X"）。会话事件、工具调用记录天然是 KStream。
- **KTable**：记录是 **upsert**（"现在状态是 Y"）；key 相同即覆盖。压实主题读进来就是 KTable。
- **对偶性**：聚合 KStream 得 KTable；KTable 的变更日志 toStream 又回到 KStream——同一数据的两种视图。**会话快照主题（compact）读为 KTable，就是全平台实时会话状态表**（[教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2] 的设计在此闭环）。
- **GlobalKTable**：不做 co-partitioning、每个实例持有全量副本——专用于**点查式连接**（如事件流 join 租户配置表：`sessionId → 租户限流规则`），代价是每实例全量存储与广播流量。

## 3. 任务、状态与弹性

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    IN["输入主题 agent.tool.audit (6 分区)"] --> T0["Task 0（分区0,3）"]
    IN --> T1["Task 1（分区1,4）"]
    IN --> T2["Task 2（分区2,5）"]
    T0 --> R0["每个 Task 自带：RocksDB 目录<br/>state.dir（本地状态）"]
    T1 --> R0
    T2 --> R0
    R0 --> CL["changelog 主题（compact）<br/>崩溃后从这里重建状态"]
    style IN fill:#e3f2fd
    style T0 fill:#e3f2fd
    style T1 fill:#e3f2fd
    style T2 fill:#e3f2fd
    style R0 fill:#fff9c4
    style CL fill:#fff9c4
```

读图要点：蓝色是"任务怎么切"（按输入分区数切 Task，6 分区切 3 个 Task 各管 2 个），黄色是"状态怎么活"（本地 RocksDB 快、changelog 主题保险）——实例崩溃后新实例从 changelog 回放重建 RocksDB，弹性不丢状态。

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

**规格与实证状态**——这张表列出本节与 §5 代码用到的窗口/抑制 API 入口。kafka-streams 运行时 jar 本地 Maven 仓库缺失（仅有 kafka-clients），以下**均未 javap 实证**，签名以官方 [Streams 开发文档](https://kafka.apache.org/documentation/streams/) 为准，引入依赖后复核：

| API（正文使用处） | 正文用法 | 实证状态 |
|------------------|---------|---------|
| `TimeWindows.ofSizeAndGrace(size, grace)` | §5 分钟级成本窗口 | 未实证——官方 javadoc 为准 |
| `TimeWindows.ofSize(size).advanceBy(step)` | §5 滑动错误率窗口 | 未实证——同上 |
| `Suppressed.untilWindowCloses(...)` | 窗口关闭只发最终值 | 未实证——同上 |
| `SessionWindows` / `SlidingWindows` | §4 窗口表的两类窗口 | 未实证——同上 |
| `max.task.idle.ms`（StreamsConfig 键） | 多输入乱序等待决策 | 未实证——另见 §7 实证状态 |

## 5. DSL 速览（Spring 集成形态）

**基础案例（词频统计）**——最小可独立运行的拓扑：进一条流、按词分组、计数、写回主题。kafka-streams 本地无 jar，本例为**概念代码**（展示 DSL 最小骨架，未 javap 实证；引入依赖后以真实签名核对）：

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
              .windowedBy(TimeWindows.ofSize(Duration.ofMinutes(5)).advanceBy(Duration.ofMinutes(1)))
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

> **实证状态**：`processing.guarantee`、`commit.interval.ms`、`num.standby.replicas`、`state.dir`、`max.task.idle.ms` 均为 kafka-streams 的 `StreamsConfig` 配置键——本地 Maven 仓库无 kafka-streams jar，**无法 javap 实证**，正文取值需引入依赖后复核。权威清单见 [Kafka 官方配置文档](https://kafka.apache.org/documentation/)。

## 8. 适用场景与不适用场景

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

## 9. 常见误区与反模式

1. **有状态算子不限窗口**——状态无限增长直到 RocksDB/磁盘打爆；每个聚合都问"这个状态的生命周期是什么"。
2. **join 两边分区数不同且以为没有代价**——重分区主题的写放大与延迟默默发生；规划期对齐。
3. **GlobalKTable 当万能解**——全量广播随上游线性增长，大表 + 多实例 = 广播风暴。
4. **忘了 standby**——实例重启全量重放 changelog，恢复窗口内该任务分区消费停滞（表现为 lag 尖刺）。
5. **在拓扑里调外部服务做阻塞调用**——Streams 线程被外部 RTT 拖住，背压传导到 poll 间隔；外部调用走独立异步通道或改为查本地状态。

### 新手三坑（官方口径证据）

下面三坑按"事故现场 → 官方口径 → 自保动作"展开。引文均为 Kafka 4.1 官方文档**原文**（附中文转译）；本地 Maven 仓库无 kafka-streams jar、未 javap，口径与 §4/§7 的实证状态声明一致。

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

> 自查：`<app-id>-KSTREAM-AGGREGATE-STATE-STORE-0000000002-changelog` 这样的自动生成名字，为什么对"拓扑还会继续改"的系统是定时炸弹？

#### 坑三：exactly_once_v2 的"精确一次"只画在 Kafka 圈内——外部副作用不豁免

**事故现场**：开了 `exactly_once_v2`，输出主题确实无重复；但拓扑里某个 processor 顺带往告警系统发 HTTP——故障重放后同一告警发了三次。开发者一脸懵："我不是精确一次了吗？"

**官方口径**（这段话同时给出了保障的定义与边界）：

> "it guarantees that for any record read from the source Kafka topics, its processing results will be reflected exactly once in the output Kafka topic as well as in the state stores for stateful operations... Kafka Streams tightly integrates with the underlying Kafka storage system and ensure that commits on the input topic offsets, updates on the state stores, and writes to the output topics will be completed atomically instead of treating Kafka as an external system that may have side-effects."
> —— [Kafka 4.1 Streams Core Concepts: Processing Guarantees](https://kafka.apache.org/41/streams/core-concepts/)

中文转译：保障圈 = **消费位移提交 + 状态存储更新 + 输出主题写入**三件事原子完成。官方措辞反着读就是边界——"不把 Kafka 当成可能有副作用的外部系统"：圈内之所以精确一次，是因为这三样全在 Kafka 里；**圈外的一切（DB 写入、HTTP 调用、告警发送）都是"可能有副作用的外部系统"**，不在保障内。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    OFFSET["保障圈内：消费位移提交"]
    STATE["保障圈内：状态更新<br/>（changelog 主题）"]
    OUT["保障圈内：输出主题写入"]
    DB[("保障圈外：业务库写入<br/>重放会再来一遍")]
    HTTP["保障圈外：外部 HTTP 调用<br/>（告警/工单/回调）"]
    THIRD[("保障圈外：任意第三方系统")]
    OUT -.->|"圈外出口：每条都要自己幂等"| DB
    OUT -.->|"同上"| HTTP
    OUT -.->|"同上"| THIRD
    style OFFSET fill:#c8e6c9
    style STATE fill:#c8e6c9
    style OUT fill:#c8e6c9
    style DB fill:#fff9c4
    style HTTP fill:#fff9c4
    style THIRD fill:#fff9c4
```

读图要点：`exactly_once_v2` 把三件事原子绑定（位移 + 状态 + 输出，绿色圈内的全部家当）；但一切圈外副作用（黄色）不在保障范围——Streams 重放时它们会再来一遍，所以每个圈外出口都必须自带幂等键。

类比：这是物流的"仓库到仓库保价"条款——干线（Kafka 内部）丢了照赔；出了库门到你家门口（外部系统）那一段，要么自己买保险（幂等设计），要么自担损失。机制上这与普通消费者的 EOS 拼图完全同构（[教程 07-Kafka事件骨干/03-投递语义与事务 §4]）——Streams 只是替你把圈内那段拼好了。

**自保动作**：① 盘点拓扑里每一个圈外出口，逐个幂等化（[教程 07-Kafka事件骨干/03-投递语义与事务 §5]）；② 事务语义自身的边界与代价见 [教程 07-Kafka事件骨干/03-投递语义与事务 §3.3]；③ 无状态纯转发拓扑不必开 EOS——付了吞吐税（§7），买的保障也覆盖不到你唯一的那类出口。

> 自查：`exactly_once_v2` 原子提交的三样东西是什么？你的拓扑里有哪些东西不在其中？

## 10. 总结

Kafka Streams 用"库"的形态给了你一套**与分区同构并行、本地状态 + changelog 自愈、可 EOS** 的持续计算能力——Agent 平台的实时成本、会话状态、异常检测这三类计算刚好落在它的甜区。数据如何进出 Kafka 生态（CDC、Schema 演化、跨集群）是下一篇的主题：[教程 07-Kafka事件骨干/07-Connect与数据生态]。

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. KStream 与 KTable 的对偶性：聚合 KStream 得到什么？KTable 的变更日志 toStream 回到什么？（§2）
2. `@EnableKafkaStreams` 有几个属性、靠什么机制生效？`spring.kafka.streams.application-id` 承担了哪套既有语义？（§5 规格表）
3. join 触发自动重分区主题的条件是什么？代价出现在哪条链路上？（§3）
4. `exactly_once_v2` 的代价是什么、什么拓扑不必开？（§7）
5. 窗口的 `grace.ms` 与 `Suppressed.untilWindowCloses` 各管什么？迟到超宽限的事件去哪了？（§4）
6. 任务迁移后状态怎么回来？`num.standby.replicas` 改变的是恢复的哪种形态？（§9 坑一）
7. 集群里冒出的 `<app-id>-…-repartition` 主题从哪来、为什么 retention 是无限的？防名字漂移的正确姿势是什么？（§9 坑二）
8. `exactly_once_v2` 原子提交的三样东西是什么？圈外出口靠什么兜底？（§9 坑三）

**外部来源**：[Kafka Streams Developer Guide](https://kafka.apache.org/documentation/streams/) · [KIP-447: EOS v2](https://cwiki.apache.org/confluence/display/KAFKA/KIP-447%3A+Producer+scalability+for+exactly_once_semantics) · [Flink 官网（对比基准）](https://nightlies.apache.org/flink/flink-docs-stable/)
