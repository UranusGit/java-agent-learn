# Kafka 全景与核心概念

> **定位**：本文是 Kafka 主题的第 0 篇——建立 Kafka 的完整心智模型：它为什么存在、核心抽象（Topic/Partition/Offset/Replica）如何协作、与 RabbitMQ/RocketMQ/Pulsar 的选型分界，以及它在 Java Agent 系统中扮演的「事件骨干」角色。后续 9 篇（生产者/消费者/语义/存储/调优/Streams/Connect/运维/Spring 落地）都建立在这些概念之上。
>
> **读者画像**：能熟练使用 Spring Boot 开发 Web 服务、读过 [教程 11-企业级架构主干/01-微服务拆分与Agent部署] 的中高级 Java 开发者；对 Kafka 可能零基础，或用过但说不清分区/位移/ISR 的原理。
>
> **前置阅读**：[教程 05-SpringAI核心机制/04-Agent状态管理]（理解会话状态为什么需要事件化）；[教程 11-企业级架构主干/02-事件驱动Agent架构]（本文在中间件层为其"下钻"）。
>
> **版本基准**：Kafka 4.1（2025-08，KRaft-only 架构的稳定版）；spring-kafka 4.x（随 Spring Boot 4.1 BOM 管理）。涉及历史版本差异处会显式标注。


## 1. 为什么 Agent 系统需要 Kafka

### 1.1 同步 Agent 的三个结构性瓶颈

[教程 11-企业级架构主干/02-事件驱动Agent架构 §1] 已经从架构层论证了同步调用的瓶颈。这里从中间件视角补上量化的一面：

| 瓶颈 | 同步架构的表现 | 事件骨干（Kafka）的作用 |
|------|--------------|----------------------|
| **长耗时任务占资源** | 一次 ReAct 循环 = 多轮 LLM 调用 + 工具执行，30s~5min；WebFlux 事件循环虽不被阻塞，但任务状态散落在内存中，重启即丢 | 任务变成事件流，消费进度持久化为**位移（Offset）**，进程崩溃后从上次位移继续（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复]） |
| **上下游速率失配** | LLM 网关 200 QPS，工具执行 20 QPS，评估管道每天批量跑——直接调用必然互相拖垮 | Kafka 是**持久化缓冲区**：生产者速率与消费者速率彻底解耦，削峰填谷是结构属性而非附加功能 |
| **审计与回放缺失** | 可观测事件写日志文件，无法回放、无法重算 | 事件按保留策略持久存储，**可以重新消费**——审计、评估数据集回放、投影重建都依赖这一点（呼应 [教程 11-企业级架构主干/06-历史记录持久化与合规]、[教程 15-架构师进阶/15-数据飞轮与持续改进]） |

### 1.2 一句话定位

**Kafka 是一个分布式、分区、多副本的提交日志**——不是"消息队列"。它本质上是把"磁盘上的追加写日志"这个最廉价的写模型，通过网络暴露成流式读写服务。理解了"日志"二字，后面所有设计（顺序写、分区、位移、压实、ISR）都会变得自然。

先看"提交日志"视角——每个分区是一条只追加的日志：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    W["写入端<br/>Producer 只追加写活跃段"] --> P0["Partition 0: 0 1 2 3 4 5 6 7 ..."]
    P0 --> R0["读取端<br/>Consumer 按位移拉取<br/>可回退重放"]
```

这条链是日志形态的全部：写永远追加、读带位移可回放——事件溯源要的"完整事件序列"就是它。

再看"数据库表"视角——压实后是每键最新值：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    C["cleanup.policy=compact"] --> T["sessionId-001 → 最新快照<br/>sessionId-002 → 最新快照"]
```

同一个分区，把保留策略换成压实，日志就"折叠"成表——每键只留最新值，会话快照要的"当前状态"就是它。

两种视角的分界开关就是日志保留策略：同一条日志，不压实是事件流、压实了是状态表——Agent 平台两种需求（事件溯源 + 会话快照）用不同 `cleanup.policy` 的主题各取所需（详见 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2]）。

这个双重身份对 Agent 架构极其重要：**事件溯源需要日志形态（完整事件序列），会话快照需要表形态（每会话最新状态）**——同一个 Kafka 集群用不同的 `cleanup.policy` 就能同时服务两种需求（详见 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2]）。


## 2. 核心概念全景

### 2.1 逻辑层：Topic / Partition / Offset / Record

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    T["Topic: agent.session.events<br/>（逻辑上的事件类别）"]
    T --> P0["Partition 0<br/>offset: 0 1 2 3 4 ..."]
    T --> P1["Partition 1<br/>offset: 0 1 2 3 4 ..."]
    T --> P2["Partition 2<br/>offset: 0 1 2 3 4 ..."]

    subgraph REC["每条 Record"]
        K["key（可选）<br/>决定分区与压实"]
        V["value（事件 JSON/Avro）"]
        TS["timestamp（创建/追加时间）"]
        HD["headers（traceparent 等元数据）"]
    end
    P0 --> REC

    style T fill:#e1bee7
    style REC fill:#fff9c4
```

- **Topic**：事件的逻辑分类。Agent 系统的典型划分不是按"字段"而是按**保留策略与消费模式**（命令类/事件类/审计类的保留期、密钥、权限都不同，见 §5.2）。
- **Partition**：**并行与顺序的最小单元**。Kafka 只保证分区内有序。用 `sessionId` 做 key，同一会话的事件进同一分区 → 会话内因果序被保留；不同会话并行消费。
- **Offset**：消费者在分区内的游标。**由消费者提交、由消费组管理**（`__consumer_offsets` 内部主题），Broker 不维护"谁读到哪"的应用语义——这是 Kafka 与传统 MQ 最大的心智差异之一。
- **Record**：key + value + timestamp + headers。headers 常用来透传 W3C `traceparent`（全链路追踪穿透 Kafka，见 [教程 07-Kafka事件骨干/09-Spring集成与Agent事件驱动落地 §6]）。

### 2.2 物理层：Broker / Replica / ISR / Controller

先看控制面——KRaft 三控制器仲裁（无 ZooKeeper）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    C1["Controller 1<br/>（Leader）"] <--> C2["Controller 2"]
    C1 <--> C3["Controller 3"]
    C2 <--> C3
```

三个控制器两两互连，通过元数据日志（`__cluster_metadata`）选举与仲裁——集群的"谁管什么"都记在这里。

再看数据面——Broker 与分区副本分布（RF=3）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    B1["Broker 1"] --> L0["P0-Leader @B1"]
    B2["Broker 2"] --> F0a["P0-Follower @B2"]
    B3["Broker 3"] --> F0b["P0-Follower @B3"]
    L0 -.->|"ISR 同步"| F0a
    L0 -.->|"ISR 同步"| F0b
```

P0 的三个副本摊在三个 Broker 上：一个 Leader 承接读写、两个 Follower 靠 ISR 保持同步——任何一台 Broker 挂掉，副本还在。

两张网的关系一句话：控制面（元数据仲裁）指挥数据面（Broker 扛数据）——控制器决定"哪个副本当 Leader"，Broker 负责"日志真的读写"。看懂分层，后面所有运维话题（谁的指标、谁的重启顺序）都有了归属。

- **Broker**：一台 Kafka 服务进程。分区是**分布式的最小单元**：每个分区有 1 个 Leader 副本（承担全部读写）+ N-1 个 Follower 副本（被动拉取同步）。
- **ISR（In-Sync Replicas）**：与 Leader 保持同步的副本集合。`acks=all` 的含义是"消息进入 ISR 中所有副本才算成功"——这是 Kafka 可靠性语义的基石（[教程 07-Kafka事件骨干/03-投递语义与事务 §2]）。
- **Controller**：负责 Leader 选举与元数据管理。Kafka 4.x 只有 **KRaft 模式**（ZooKeeper 已在 4.0 移除）：控制器自己组成 Raft 仲裁，元数据本身就是一条 Raft 日志（`__cluster_metadata`），故障切换从"分钟级"降到"毫秒~秒级"（演进细节见 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §4]）。
- **Consumer Group / Coordinator**：同组消费者瓜分一个订阅主题的全部分区；Group Coordinator（Broker 侧）管理成员与位移。这是"Agent 工作机群横向扩缩容"的机制来源（[教程 07-Kafka事件骨干/02-消费者与消费组]）。

### 2.3 一条消息的完整旅程

```mermaid
sequenceDiagram
    autonumber
    participant P as Agent 服务（Producer）
    participant L as Partition Leader（Broker 1）
    participant F as Follower（Broker 2）
    participant C as Agent Worker（Consumer Group）

    P->>L: send(event) 路由到分区（key=sessionId）
    L->>L: 追加写活跃段日志
    L-->>F: Follower 持续 Fetch 拉取复制
    F-->>L: 同步完成，滞留 ISR 内
    L-->>P: acks=all 应答（ISR 全部落盘）
    Note over L: 推进 HW（高水位）<br/>仅暴露已复制消息给消费者
    C->>L: poll() 拉取（最多到 HW）
    C->>C: 处理事件（调 LLM/执行工具）
    C->>L: commit offset=5
    Note over C: 崩溃后其他成员<br/>从 5 继续消费
```

记住三个关键点：① 生产者推、消费者**拉**（pull 模型 = 天然背压，消费不过来就少 poll，见 [教程 03-WebFlux与响应式编程/02-背压与流量控制]）；② 高水位（HW）之前的数据才对消费者可见；③ **位移提交发生在消费之后**，这决定了 at-least-once 语义与重复处理问题（[教程 07-Kafka事件骨干/03-投递语义与事务]）。


## 3. Kafka vs 其他消息系统：选型分界

架构师面试与真实选型中最常见的比较。**没有最好的中间件，只有语义匹配**：

| 维度 | Kafka | RabbitMQ | RocketMQ | Pulsar |
|------|-------|----------|----------|--------|
| 模型 | 分区日志（pull） | 队列/交换机（push，消费后删除） | 队列 + 消费日志 | 分区日志（分层，BookKeeper 存储） |
| 吞吐 | 极高（顺序写+零拷贝，百 MB/s/实例） | 中（万~十万 msg/s） | 高 | 高 |
| 消息保留 | 默认 7 天，可无限期/按大小/压实 | 消费即删（可持久化队列但非流） | 可保留、可重置 | 可保留，原生分层 |
| **回放** | 天然支持（按位移/时间戳重置） | 弱 | 支持 | 支持 |
| 顺序 | 分区内有序 | 单队列有序 | 队列有序 | 分区有序 |
| 延迟消息 | 不原生（需时间轮重投，慎用） | 不原生（插件） | **原生支持** | 原生 |
| 事务消息 | 跨分区事务（EOS） | 无 | 半消息事务（最终一致） | 无跨主题事务（2.11+ 部分支持） |
| 生态 | **王者**：Connect/Streams/Debezium/CDC/全部大数据引擎 | AMQP 生态 | 阿里系生态 | Functions/Functions-worker，生态较新 |
| 多租户 | 弱（靠 ACL+配额，见 [教程 07-Kafka事件骨干/08-运维监控与安全]） | 好（vhost） | 一般 | **原生多租户** |
| 运维复杂度 | 中（KRaft 后降低） | 低 | 中 | 高（三层架构） |

**Agent 系统的选型结论**（呼应 [教程 15-架构师进阶/18-多模型协作与供应策略] 的决策框架）：

- 默认选 **Kafka**：当你需要事件溯源、审计回放、流式分析、CDC、与大数据/评估管道衔接——这些是 Agent 平台的刚需，而它们全部依赖"日志可回放"这个语义。
- 选 **RabbitMQ**：内部低延迟任务队列、复杂路由、消息量不大且不需要回放——比如"单个工具执行的临时指令队列"。
- 选 **RocketMQ**：强依赖延迟消息/事务消息语义、团队已有阿里系栈。
- 选 **Pulsar**：多租户 SaaS 且不想自己建配额体系、跨地域复制优先——对应 [项目 07-跨国多租户SaaS-Agent平台] 的场景，但要评估运维成本与生态缺口。

> **想深入？→ [教程 21-架构决策与工程方法论/00-ADR架构决策记录]**：把上述选型写成 ADR（决策上下文/备选方案/取舍理由），而不是口头拍板。


## 4. KRaft 与 Kafka 4.x 的架构演进

版本演进路线用表格表达——线性编年本就是表格的主场（timeline 图型已全体系禁用：多数阅读工具解析不了）：

| 年份 | 版本与事件 | 架构意义 |
|---|---|---|
| 2011 | LinkedIn 开源，0.7 时代 | 靠 Scala 队列起家 |
| 2014 | 0.8 引入副本机制与 ISR | 成为"高可用"的分水岭 |
| 2016 | 0.10 | Kafka Streams / Exactly-Once 蓝图 |
| 2017 | 0.11 幂等生产者与事务 | EOS v1 |
| 2021 | KIP-500（KRaft）提案 | ZooKeeper 进入倒计时 |
| 2023 | 3.5-3.6 | KRaft 生产可用，分层存储 EA |
| 2024 | 4.0 移除 ZooKeeper | KIP-848 新再平衡协议 GA；KIP-932 队列语义 EA |
| 2025 | 4.1 | 稳定 KRaft-only 时代，分层存储与共享组持续完善 |

对架构师的两点直接影响：

1. **新集群一律 KRaft**（`process.roles=broker,controller`，无 ZK 依赖）。网上大量 2.x/3.x 时代的 ZK 部署教程已经过时——元数据、ACL、SCRAM 凭证全部改由 `__cluster_metadata` 与 Broker 内部主题承载。

   这里用到的 `process.roles` 是 Broker 侧配置键，规格如下：

   **这张表回答的问题**：声明一台 Kafka 节点扮演什么角色，KRaft 时代部署的第一行配置。

   | 配置键 | 作用域 | 类型与取值 | 含义 |
   |--------|--------|-----------|------|
   | `process.roles` | Broker 级（服务端配置） | STRING 列表，合法值 `broker` / `controller`（可组合，逗号分隔） | 声明该节点角色：组合值 = 同进程混合部署；只写 `broker` = 数据节点；只写 `controller` = 纯仲裁节点 |

   > 该键属服务端配置，本机 Maven 仓库无 Kafka server jar，**类型与取值需引入 server 依赖后 javap 实证**；取值以官方文档为准：[KRaft 文档](https://kafka.apache.org/documentation/#kraft)。
2. **KIP-848（4.0 GA）改变了再平衡的心智模型**：Broker 侧 Group Coordinator 直接管理成员心跳与分配，移除了经典协议的"全体停止-重新入组"屏障。对频繁发布的 Agent 服务来说，滚动重启的抖动大幅降低（机制详见 [教程 07-Kafka事件骨干/02-消费者与消费组 §4]）。


## 5. Agent 系统的主题设计初探

### 5.1 按域与保留策略划分，而不是按字段

| 主题 | Key | 保留策略 | 消费者 |
|------|-----|---------|--------|
| `agent.session.events` | sessionId | delete, 30d | 状态投影 / 审计 / 评估 |
| `agent.session.snapshots` | sessionId | **compact** | 崩溃恢复（快照即"每键最新值"） |
| `agent.llm.telemetry` | requestId | delete, 7d | 成本计量、延迟监控（→ [教程 10-React前端与AgenticUI/03-Agentic-UI设计]） |
| `agent.tool.audit` | sessionId | delete, 400d + 分层存储 | 合规审计（→ [教程 11-企业级架构主干/04-工具执行可观测与审计]、[教程 11-企业级架构主干/06-历史记录持久化与合规]） |
| `agent.commands` | agentId | delete, 3d | Agent 工作机群（消费组） |
| `kb.change.events`（CDC） | docId | compact | 知识库→向量库同步（→ [教程 07-Kafka事件骨干/07-Connect与数据生态 §3]） |

上表"保留策略"一列对应的是主题级配置键，规格如下（键名经本地 kafka-clients jar 内 `TopicConfig` 实证）：

**这张表回答的问题**：建主题时怎么把 §5.1 表里的"保留策略"落到真实配置。

| 配置键 | 类型与取值 | 含义 |
|--------|-----------|------|
| `cleanup.policy` | STRING，合法值 `delete` / `compact`（可组合 `delete,compact`；空串=无限保留） | 日志清理策略；javadoc 实证 `delete` 为默认；`compact` 即"每 key 保留最新值" |
| `retention.ms` | LONG，`-1` 表示不限时 | `delete` 策略下老段的保留时长上限；表中的 `30d`/`3d` 即落到此键 |
| `retention.bytes` | LONG，`-1` 表示不限大小 | 分区容量的保留上限，超限删老段；与 `retention.ms` 任一触发即删 |

> 这三个键的**数字默认值**（如 `retention.ms` 默认 7 天）由 Broker 侧决定，本机无 server jar 未实证，以官方文档为准：[Topic Configs](https://kafka.apache.org/documentation/#topicconfigs)。压实侧的配套键（`min.cleanable.dirty.ratio` 等）在 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2] 展开。

### 5.2 设计原则

1. **保留策略决定主题边界**：审计 400 天与指令 3 天混在一个主题，只能按最长保留付存储成本。
2. **Key 决定一切**：key = 顺序边界（分区内有序）+ 压实边界（每键最新值）。选 `sessionId` 而不是 `tenantId`（租户热键倾斜，见 [教程 07-Kafka事件骨干/01-生产者机制与调优 §4]）。
3. **事件粒度宁可粗**：一个"工具执行完成"事件携带完整结果，而不是 5 个细碎事件——事件溯源的回放成本随事件数线性增长。
4. **契约显式化**：事件结构带 `version` 字段或走 Schema Registry（[教程 07-Kafka事件骨干/07-Connect与数据生态 §4]）。


## 6. 企业级应用场景

> **本节做什么**：§1-§5 回答了"Kafka 是什么、Agent 系统的主题怎么设计"；本节回答"真实企业里谁在用这套概念、卡在哪、靠本篇哪个技术点接住"。§6.1 是看图题（14 个行业的现场长什么样），§6.2 是动手题（六个最高频的集群运维与主题设计动作，每个配一个照抄即跑的基础 demo）。demo 只用本篇已讲过的概念（Topic/Partition/Offset/Broker 拓扑/KRaft/主题设计），代码形态用**裸 kafka-clients 的 AdminClient/KafkaProducer**——本篇是概念篇，操作对象是"集群本身"（主题/分区/位移/拓扑），生产与消费两侧的应用代码分别在 01/02/09 篇展开；demo 用到的全部 API 均经本地 kafka-clients 4.2.1 jar javap 实证（首现处给一行规格）。与本篇 §7「适用场景与不适用场景」的分工：**那边是"该不该用 Kafka"的选型判断题，本节是"已经在用，现场怎么落"的行业实操题**。

### 6.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI 对话产品/Agent 平台 | 会话事件、工具审计、遥测三类事件都要进 Kafka | 全塞进一个 topic——审计要留 400 天、遥测只要 7 天，按最长保留白付存储 | 按保留策略划分主题（§5.1）：`cleanup.policy` + `retention.ms` 定边界，事件/快照/审计各建各的 |
| 金融/合规审计 | 交易与 Agent 决策事件要求可回放、可追溯多年 | 事后监管问"当时模型为什么这么判"，日志文件早被轮转掉了 | 日志语义（§1.2）：事件按保留策略留存，位移可回退重放（§2.1 Offset） |
| 电商大促 | 秒杀洪峰的订单/履约事件涌进来，下游库存、风控、分析各有节奏 | 洪峰直接打挂下游，丢一单赔一单 | 持久化缓冲（§1.1）：生产与消费速率彻底解耦，削峰填谷是结构属性 |
| 车联网/IoT | 百万台设备遥测持续上报，后台按设备查历史 | 单机写不进；按设备查历史全表扫 | 分区 = 并行单元（§2.1）：按设备 ID 做 key 分区分摊写入，消费组并行消费 |
| 游戏 | 玩家行为事件流做关卡难度与流失分析 | 分析模型改一版要重算历史，数据早删了 | 保留策略 + 回放（§1.2）：历史还在日志里，新分析从最早位移重读 |
| 政务/医疗 | 患者数据事件与普通运营事件同平台流转 | 隐私级数据混在公共主题里，权限一放全放 | 按域与隐私级拆主题（§5.1）：主题即权限边界，ACL 挂主题级（[教程 07-Kafka事件骨干/08-运维监控与安全 §2]） |
| 直播/互动娱乐 | 弹幕、礼物、进出房间的海量高吞吐事件 | 高峰写入变随机 IO，延迟飙升、磁盘叫救命 | 顺序写日志（§1.2）：追加写 + 分区分摊，磁盘只干最擅长的顺序活 |
| 出行/物流 | 车辆轨迹、运单状态按单流转、按车回溯 | 同一运单的状态更新乱序到达，终态先于中间态 | key 定序（§2.1/§5.2）：同 key 同分区 = 分区内因果序，实测见场景三 |
| 制造/工业 IoT | 数万设备的状态"每台只关心最新值" | 全量历史堆在存储里，查最新状态要扫全表 | 压实主题（§1.2）：`cleanup.policy=compact` 折叠成表，每设备只剩最新快照 |
| SaaS 多租户 | 几百租户共用一套事件骨干 | 主题命名随手起，谁也说不清哪个主题属于哪个域 | 命名规范治理（§5.2）：`域.实体.事件` 三段式 + 白名单审计，实测见场景一 |
| 内容平台/知识库 | 文档增删改要实时同步进向量库做 RAG | 全量重嵌入成本高，增量同步靠人肉脚本 | CDC 事件流（§5.1）：`kb.change.events` 按 docId key 压实，下游按位移增量消费（[教程 07-Kafka事件骨干/07-Connect与数据生态 §3]） |
| 运维/SRE | 巡检要确认集群活着、控制器有主、磁盘有账 | 故障时连"哪台 broker 在线、controller 在哪"都答不上 | broker 拓扑与 KRaft（§2.2/§4）：`describeCluster` + 元数据仲裁状态，实测见场景五 |
| 数据平台/数仓 | 接 Kafka 数据前要做容量与成本评审 | 拍脑袋给留存天数，半年后磁盘打满才知道 | 容量初估账（§5.1）：留存 × 速率 × 副本 × 分区，实测见场景六 |
| 支付 | 支付指令与对账事件要求不丢、可重放对账 | 队列消费完就删，事后对账没有原始数据 | 提交日志语义（§1.2）：事件留存 + 位移自持，重放 = 重置位移（[教程 07-Kafka事件骨干/02-消费者与消费组 §11]） |

> 共同判据一眼看穿：上表每一行落点都是同一套决策链——**先问"这批事件要不要留、留多久、按什么排序"（保留策略 × key 设计），再问"集群撑不撑得住"（分区 × 副本 × 容量账）**。本篇给的是设计层的判断依据；写入与读取两侧的参数级调优在 01/02 篇展开，容量账的精算版在 [教程 07-Kafka事件骨干/05-性能调优与容量规划 §7.1]。

### 6.2 重点场景 × 基础 demo：照抄就能跑

六个最常见（也最容易做错）的落地动作，每个场景配一个**基础 demo**——不是项目级代码，是"一个启动类 + 一个装配类 + 六个小 Controller + 一条 curl（或一条容器管理命令）"的最小实践件。六个场景共用一个**自包含小工程**，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test57`、启动类 `ApplicationTest57`、路由前缀 `/test57/**`、profile 名与配置文件名 `application-test57.yaml` 逐字一致；工程号本身可以换，自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。**broker 前置**：demo 需要 `localhost:9092` 有一个可连的 Kafka（本夹配套环境 = Docker 单节点 KRaft，容器名 `kafka`，镜像 `confluentinc/cp-kafka:7.7.1`），broker 没起时场景一的 curl 会报 `TimeoutException`——先查 broker，再排查代码。

demo 需要 Kafka 客户端依赖——**需在 pom.xml 中添加依赖**（Boot 4.1.0 parent 的 BOM 已管理版本；一个坐标传递带入 spring-kafka 4.1.0 与 kafka-clients 4.2.1）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-kafka</artifactId>  <!-- Boot 的 Kafka 自动装配模块：传递带入 spring-kafka 与 kafka-clients -->
</dependency>
```

demo 骨架目录树（六个场景共用这一个工程）：

```text
src/main/java/test/test57/
├── ApplicationTest57.java                # 启动类：挂 profile test57（下文给全文）
├── config/
│   └── KafkaAdminConfig.java             # 共享 AdminClient Bean：场景一/二/四/五共用（下文给全文）
└── controller/
    ├── TopicInventoryController.java     # 场景一：主题台账巡检 + 命名审计（场景一全文）
    ├── TopicProvisionController.java     # 场景二：按保留策略分类建主题（场景二全文）
    ├── KeyOrderController.java           # 场景三：同 key 同分区定序实测（场景三全文）
    ├── OffsetProbeController.java        # 场景四：分区日志头尾位移摸底（场景四全文）
    ├── ClusterHealthController.java      # 场景五：broker 探活与 KRaft 巡检（场景五全文）
    └── CapacityController.java           # 场景六：容量初估账（场景六全文）
src/main/resources/
└── application-test57.yaml               # profile 配置：broker 地址 + exclude 清单（下文给全文）
```

**骨架三件套（先建好，六个场景直接加 Controller）**——启动类全文：

```java
// test/test57/ApplicationTest57.java —— 启动类：profile 与配置文件名逐字自洽
package test.test57;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 07 夹 00 篇·企业级场景基础 demo
 * 场景一 主题台账审计 / 场景二 分类建主题 / 场景三 key 定序 / 场景四 头尾位移 / 场景五 集群探活 / 场景六 容量初估
 */
@SpringBootApplication
public class ApplicationTest57 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest57.class);
        application.setAdditionalProfiles("test57");   // 挂上 application-test57.yaml
        application.run(args);
    }
}
```

装配类全文（场景一/二/四/五共用这一个 AdminClient Bean）。`AdminClient.create(Map<String,Object>)` 一行规格（javap 自本地 kafka-clients 4.2.1）：静态工厂，入参为客户端配置 Map（`bootstrap.servers` 必填），返回带连接池与后台 IO 线程的管理客户端——**重量级对象，全应用共享一个，随容器关闭统一 close**：

```java
// test/test57/config/KafkaAdminConfig.java —— 共享 AdminClient：全应用只有一个（重量级对象，建一次到处用）
package test.test57.config;

import java.util.Map;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 共享 AdminClient Bean：场景一/二/四/五共用这一个实例。
 * AdminClient 是带连接池与后台 IO 线程的重量级对象——每次请求都 new 一个
 * 会把连接与线程建满，正确姿势是全应用共享一个、随容器关闭统一 close。
 * 连接地址不写死，读自动装配消费的同一个键 spring.kafka.bootstrap-servers。
 * （类名起 KafkaAdminConfig 而不是 AdminClientConfig——与 kafka-clients 自己的
 * AdminClientConfig 常量类重名会让 import 打架，命名避开是最低成本的化解。）
 */
@Configuration
public class KafkaAdminConfig {

    @Bean(destroyMethod = "close")                       // 容器关停时归还连接与线程
    public AdminClient adminClient(
            @Value("${spring.kafka.bootstrap-servers}") String bootstrapServers) {
        return AdminClient.create(Map.of(
                // 连接地址：与 application-test57.yaml 的 spring.kafka.bootstrap-servers 同源
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                // 单次管理请求的超时：巡检类请求要"快速失败"，不能无限等
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, "10000"
        ));
    }
}
```

`src/main/resources/application-test57.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/安全/AI 等依赖，要么上下文起不来、要么所有端点被 401 拦截；**Kafka 自动装配特意不在清单里**，因为 demo 本身要用 Kafka，`KafkaAutoConfiguration` 必须活着。不带这些依赖的极简工程，多余排除项不生效也无害）：

```yaml
server:
  port: 8081                                    # 单机同时只跑一个 demo 工程
spring:
  kafka:
    bootstrap-servers: localhost:9092           # broker 地址：自动装配与本 demo 的共享 AdminClient 同源
  autoconfigure:
    exclude:
      # —— 数据访问族：demo 不落库，关掉后上下文不因缺数据源配置而启动失败 ——
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # —— 安全族：不排除则所有 /test57/** 端点被 401 拦截，curl 全部打不进来 ——
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      # —— OpenAI 模块族：本 demo 不调大模型，chat 在内的全部自动配置一并关闭 ——
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # —— MCP 族：本 demo 不接 MCP，客户端与服务端自动配置一并关闭 ——
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
      # —— Kafka 自动装配特意不在清单里：demo 用 Kafka，KafkaAutoConfiguration 必须活着 ——
```

**场景一：主题台账巡检与命名规范审计——接手集群的第一件事**

- **业务现场**：SaaS 多租户平台的事件骨干跑了两年，主题从 6 个涨到 60 个，新接手的工程师要在一周内摸清"哪些主题属于哪个域、分区副本配得对不对、命名有没有跑偏"，并给治理改造列出清单。
- **痛点**：命名随手起（`test01`、`hello-topic`、`OrderEvents` 大小写混杂），谁也说不清主题归属；台账靠翻聊天记录和口口相传，巡检无从下手。
- **落点**：`AdminClient.listTopics()` + `describeTopics()` 把 §2.1 的 Topic/Partition 变成可读的台账；§5.2 设计原则的命名约定（`域.实体.事件` 三段式、全小写）落成正则白名单，逐主题给"合规/违规"判定。
- **设计要点**：巡检要看到全貌——`listTopics(new ListTopicsOptions().listInternal(true))`（一行规格：javap 自 kafka-clients 4.2.1，默认 `listTopics()` 不含内部主题，传 `true` 把 `__consumer_offsets` 这类内部主题也列进来）；内部主题进豁免清单不参与命名审计；`describeTopics(...).allTopicNames()` 返回 `KafkaFuture<Map<String, TopicDescription>>`（`TopicDescription` 的 `name()/partitions()/isInternal()` 三个读数，副本因子看第 0 分区 `replicas().size()`——`TopicPartitionInfo` 有 `partition()/leader()/replicas()/isr()` 四个读数）。

场景一 Controller 全文：

```java
// test/test57/controller/TopicInventoryController.java —— 场景一：主题规划台账巡检 + 命名规范审计
package test.test57.controller;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.TopicDescription;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景一：接手任何集群的第一件事是"摸清现状"——多少主题、每个主题几个分区几个副本、
 * 命名是否符合规范。台账巡检把 §2.1 的 Topic/Partition 与 §5.2 的设计原则变成可执行的体检项。
 */
@RestController
@RequestMapping("/test57/topics")
public class TopicInventoryController {

    // 命名规范：域.实体.事件 三段式、全小写、每段以小写字母开头（治理口径见场景一正文）
    private static final Pattern NAME_RULE = Pattern.compile("^[a-z][a-z0-9-]*\\.[a-z][a-z0-9-]*\\.[a-z][a-z0-9-]*$");

    private final AdminClient admin;
    private final List<String> whitelistedExceptions;   // 命名豁免清单：内部主题等

    public TopicInventoryController(AdminClient admin,
                                    @Value("${test57.naming.exceptions:__consumer_offsets,__cluster_metadata}")
                                    List<String> whitelistedExceptions) {
        this.admin = admin;
        this.whitelistedExceptions = whitelistedExceptions;
    }

    @GetMapping
    public Mono<String> inventory() {
        // KafkaFuture.get() 是阻塞调用——必须挪出 WebFlux 事件循环，挂 boundedElastic 线程池执行
        return Mono.fromCallable(this::scan).subscribeOn(Schedulers.boundedElastic());
    }

    private String scan() throws Exception {
        StringBuilder out = new StringBuilder();
        // listInternal(true)：把 __consumer_offsets 等内部主题也列进来——巡检要看到全貌
        Set<String> names = admin.listTopics(new ListTopicsOptions().listInternal(true)).names().get();
        out.append("主题总数 = ").append(names.size()).append("\n");

        List<TopicDescription> descriptions =
                new ArrayList<>(admin.describeTopics(names).allTopicNames().get().values());
        descriptions.sort(Comparator.comparing(d -> d.name()));   // 按名字排序，台账输出稳定可对比

        int violations = 0;
        for (TopicDescription d : descriptions) {
            int partitions = d.partitions().size();               // 分区数：并行与顺序的单元
            int replicationFactor = d.partitions().get(0).replicas().size();  // 副本因子看第 0 分区的副本数
            boolean internal = d.isInternal();
            boolean nameOk = internal || whitelistedExceptions.contains(d.name())
                    || NAME_RULE.matcher(d.name()).matches();
            if (!nameOk) violations++;
            out.append(String.format("%s | 分区=%d 副本=%d %s | 命名=%s%n",
                    d.name(), partitions, replicationFactor,
                    internal ? "[内部]" : "        ",
                    nameOk ? "合规" : "违规"));
        }
        out.append("命名违规数 = ").append(violations).append("（豁免清单 ").append(whitelistedExceptions.size()).append(" 项）");
        return out.toString();
    }
}
```

✅ 立即验证——启动应用后打台账端点：

```bash
curl --max-time 20 http://localhost:8081/test57/topics
```

预期输出（结构 = 原文；主题清单是 broker 动态状态，下面是本机当时的实测样本，**你的清单必然不同，以实测为准**——列格式与"合规/违规"判定语义相同）：

```text
主题总数 = 17
__consumer_offsets | 分区=50 副本=1 [内部] | 命名=合规
ai-chunks | 分区=1 副本=1          | 命名=违规
hello-topic | 分区=1 副本=1          | 命名=违规
probe-topic-1794492215531 | 分区=1 副本=1          | 命名=违规
t61-compact | 分区=1 副本=1          | 命名=违规
t61-retention | 分区=1 副本=1          | 命名=违规
test-topic | 分区=1 副本=1          | 命名=违规
test01 | 分区=6 副本=1          | 命名=违规
test58-bigmsg | 分区=1 副本=1          | 命名=违规
test58-callback | 分区=3 副本=1          | 命名=违规
test58-comp-gzip | 分区=1 副本=1          | 命名=违规
test58-comp-lz4 | 分区=1 副本=1          | 命名=违规
test58-comp-none | 分区=1 副本=1          | 命名=违规
test58-events | 分区=3 副本=1          | 命名=违规
test58-idem | 分区=1 副本=1          | 命名=违规
test58-order | 分区=3 副本=1          | 命名=违规
test58-timeout | 分区=3 副本=1          | 命名=违规
命名违规数 = 16（豁免清单 2 项）
```

两个一眼可见的实录信息：`__consumer_offsets` 有 **50 个分区**（内部主题默认值，消费组的位移账本，§2.3 旅程里"提交 offset=5"就记在这里）且走豁免清单；存量主题命名全违规——这份清单就是治理改造的输入。失败排查：curl 超时/报 `TimeoutException` = broker 没起或 `bootstrap-servers` 配错。

管理命令出口对照（巡检脚本的第二双眼睛——同一事实的命令行视角）：

```bash
docker exec kafka kafka-topics --bootstrap-server localhost:9092 --list
docker exec kafka kafka-topics --bootstrap-server localhost:9092 --describe
```

预期输出形态（清单样本以实测为准）：`--list` 一行一个主题名（含 `__consumer_offsets`、`__transaction_state` 等内部主题）；`--describe` 每个主题一行头部 + 每分区一行：

```text
Topic: hello-topic	TopicId: 6NqUnMZ5Qg6Jm-2bevemxA	PartitionCount: 1	ReplicationFactor: 1	Configs:
	Topic: hello-topic	Partition: 0	Leader: 1	Replicas: 1	Isr: 1
```

`Leader/Replicas/Isr` 三列都是 `1` = 单节点集群里 broker-1 一人身兼三职；生产集群这里应是三台不同 broker（§2.2 的副本分布）。

**场景二：事件分类落主题——按保留策略建主题（可重复执行）**

- **业务现场**：Agent 平台要把 §5.1 规划表的前两行落进集群——会话事件流（delete 策略，留一段就滚掉）与会话快照流（compact 策略，每会话只留最新快照），建主题这件事要进基础设施代码库随服务部署自动执行。
- **痛点**：手工命令行建主题，环境一多就漂移（这个环境有 compact、那个环境忘了配）；服务重复部署时"主题已存在"把启动流程炸掉。
- **落点**：`AdminClient.createTopics(Collection<NewTopic>)`（一行规格：javap 自 kafka-clients 4.2.1——`NewTopic(name, numPartitions, replicationFactor)` 是建主题的"图纸"，`.configs(Map)` 放主题级配置键，即 §5.1 规格表的 `cleanup.policy`/`retention.ms` 落点；`CreateTopicsResult.all()` 是 `KafkaFuture<Void>`，等全部主题建完才算成功）+ `TopicExistsException` 幂等处理。
- **设计要点**：副本因子 1 是**单节点集群的物理上限**（只有一台 broker，副本没处放）——生产集群按 §8 最佳实践配 RF=3 + minISR=2；demo 的留存用 1 小时是为了"等得起"，生产按 30 天换算 `retention.ms=2592000000`。

场景二 Controller 全文：

```java
// test/test57/controller/TopicProvisionController.java —— 场景二：事件分类落主题（按保留策略建主题）
package test.test57.controller;

import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.CreateTopicsResult;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.errors.TopicExistsException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景二：§5.1 的主题规划表落到集群——会话事件走 delete 策略留 1 小时（demo 短留存，
 * 生产 30 天），会话快照走 compact 策略（每 key 最新值）。重复执行必须幂等：
 * 主题已存在不是错误，是"上次已经建过"。
 */
@RestController
@RequestMapping("/test57/provision")
public class TopicProvisionController {

    private final AdminClient admin;

    public TopicProvisionController(AdminClient admin) {
        this.admin = admin;
    }

    @PostMapping
    public Mono<String> provision() {
        return Mono.fromCallable(this::create).subscribeOn(Schedulers.boundedElastic());
    }

    private String create() {
        // 事件主题：delete 策略 + 1 小时留存（retention.ms 毫秒值）——§5.1 规格表的三个键在这里落地
        NewTopic events = new NewTopic("test57.session.events", 3, (short) 1)
                .configs(Map.of(
                        "cleanup.policy", "delete",
                        "retention.ms", "3600000"));          // 1 小时：demo 里等得起，生产按 30d 换算
        // 快照主题：compact 策略——同一 sessionId 只留最新快照（§1.2 的"表形态"）
        NewTopic snapshots = new NewTopic("test57.session.snapshots", 3, (short) 1)
                .configs(Map.of("cleanup.policy", "compact"));

        StringBuilder out = new StringBuilder();
        try {
            CreateTopicsResult result = admin.createTopics(List.of(events, snapshots));
            result.all().get();                               // 等全部主题创建完成才算成功
            out.append("创建完成：\n")
               .append("  test57.session.events   | 分区=3 副本=1 | delete + retention.ms=3600000\n")
               .append("  test57.session.snapshots | 分区=3 副本=1 | compact\n");
        } catch (Exception e) {
            // 幂等：并发部署/重复执行会撞 TopicExistsException——这是"已建过"，按成功处理
            if (rootCause(e) instanceof TopicExistsException) {
                out.append("主题已存在（幂等通过）：本次执行零副作用，视为成功\n");
            } else {
                out.append("创建失败：").append(rootCause(e).getClass().getSimpleName())
                   .append(" - ").append(rootCause(e).getMessage()).append("\n");
            }
        }
        return out.toString();
    }

    // createTopics 抛出的 ExecutionException 包着真实原因——拆开才能拿到 TopicExistsException
    private Throwable rootCause(Throwable e) {
        while (e.getCause() != null) e = e.getCause();
        return e;
    }
}
```

✅ 立即验证——建主题，然后立刻重跑一次看幂等：

```bash
curl --max-time 20 -X POST http://localhost:8081/test57/provision
curl --max-time 20 -X POST http://localhost:8081/test57/provision
```

预期输出（原文——第一次执行；异常类型名 `TopicExistsException` 是确定性事实）：

```text
创建完成：
  test57.session.events   | 分区=3 副本=1 | delete + retention.ms=3600000
  test57.session.snapshots | 分区=3 副本=1 | compact
```

第二次执行（幂等路径——重复部署零副作用，本机实测原文）：

```text
主题已存在（幂等通过）：本次执行零副作用，视为成功
```

管理命令出口对照——配置真的落到 broker 了吗：

```bash
docker exec kafka kafka-topics --bootstrap-server localhost:9092 --describe --topic test57.session.events
docker exec kafka kafka-configs --bootstrap-server localhost:9092 --describe --topic test57.session.events
docker exec kafka kafka-configs --bootstrap-server localhost:9092 --describe --topic test57.session.snapshots
```

预期输出（`TopicId` 是 broker 分配的样本值，以实测为准；分区行三列 = 场景一同款）：

```text
Topic: test57.session.events	TopicId: qRr7xHZDQGSVYuVhVQW7tA	PartitionCount: 3	ReplicationFactor: 1	Configs: cleanup.policy=delete,retention.ms=3600000
	Topic: test57.session.events	Partition: 0	Leader: 1	Replicas: 1	Isr: 1
	Topic: test57.session.events	Partition: 1	Leader: 1	Replicas: 1	Isr: 1
	Topic: test57.session.events	Partition: 2	Leader: 1	Replicas: 1	Isr: 1
```

`kafka-configs` 的两段实测原文（结构 = 原文）：

```text
Dynamic configs for topic test57.session.events are:
  cleanup.policy=delete sensitive=false synonyms={DYNAMIC_TOPIC_CONFIG:cleanup.policy=delete, DEFAULT_CONFIG:log.cleanup.policy=delete}
  retention.ms=3600000 sensitive=false synonyms={DYNAMIC_TOPIC_CONFIG:retention.ms=3600000}
Dynamic configs for topic test57.session.snapshots are:
  cleanup.policy=compact sensitive=false synonyms={DYNAMIC_TOPIC_CONFIG:cleanup.policy=compact, DEFAULT_CONFIG:log.cleanup.policy=delete}
```

`synonyms` 列显示覆盖链：主题级配置（`DYNAMIC_TOPIC_CONFIG`）盖住 broker 默认（`DEFAULT_CONFIG:log.cleanup.policy=delete`）——§5.1 表里的主题级配置键，落点就在这里。快照主题只配了 `compact` 一项，delete 侧没有覆盖，读数干净。

**场景三：分区与 key 定序实测——"同 key 同分区"不是文档承诺，是实测结论**

- **业务现场**：出行平台按运单号流转状态事件（接单→取货→签收），同一运单的状态必须按业务顺序被下游处理；客服系统的同一会话消息必须保持因果序。
- **痛点**：有人觉得"我先发的一定先被处理"——key 一缺或乱换，消息均匀散到各分区，下游看到乱序，"看起来有序"只是运气（§8 误区 4）。
- **落点**：`KafkaProducer` 按 key 的哈希路由——同 key 恒进同一分区（§2.1"分区内有序"的机制来源）。本 demo 对同一主题发 2 个 key × 3 条，逐条打印落点，亲眼验证。
- **设计要点**：`new KafkaProducer<String,String>(Map)`（一行规格：javap 自 kafka-clients 4.2.1——Map 形态构造器，`key/value` 序列化器必配；4.x 默认已开幂等 `enable.idempotence=true`）；`send(record)` 返回 `Future<RecordMetadata>`（`partition()/offset()/topic()/timestamp()` 四个读数），demo 用 `get()` 同步等确认是为了逐条拿到落点，常驻服务用回调异步收（[教程 07-Kafka事件骨干/01-生产者机制与调优 §6]）；生产者同样是重量级对象，本 demo 是一次性短命用法（try-with-resources 用完即关），常驻服务里共享单例。

场景三 Controller 全文：

```java
// test/test57/controller/KeyOrderController.java —— 场景三：分区与 key 定序实测（同 key 同分区）
package test.test57.controller;

import java.util.Map;
import java.util.concurrent.Future;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景三：§2.1 的"分区内有序"靠 key 路由兑现——同一 sessionId 的事件必须进同一分区，
 * 会话内的因果序才不会被打散。本端点对同一主题发 6 条消息（2 个 key × 3 条），
 * 逐条打印落点，亲眼验证"同 key 同分区、不同 key 各自分布"。
 */
@RestController
@RequestMapping("/test57/order")
public class KeyOrderController {

    private final String bootstrapServers;

    public KeyOrderController(@Value("${spring.kafka.bootstrap-servers}") String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    @GetMapping
    public Mono<String> order(@RequestParam(defaultValue = "test57.session.events") String topic) {
        return Mono.fromCallable(() -> send(topic)).subscribeOn(Schedulers.boundedElastic());
    }

    // 生产者是短命 demo 用法：一次性发完即关。常驻服务里生产者同样是共享单例（见 01 篇）
    private String send(String topic) throws Exception {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
                // 演示语义选 acks=all：确认"ISR 全部落盘"再报成功（可靠性组合见 01 篇 §3）
                ProducerConfig.ACKS_CONFIG, "all"
        ))) {
            StringBuilder out = new StringBuilder();
            out.append("topic = ").append(topic).append("\n");
            for (int round = 1; round <= 3; round++) {
                for (String sessionId : new String[]{"session-A", "session-B"}) {
                    ProducerRecord<String, String> record =
                            new ProducerRecord<>(topic, sessionId, "round-" + round + " 事件");
                    // send().get() 同步等确认：demo 要逐条拿到落点，常驻服务用回调异步收（01 篇 §6）
                    Future<RecordMetadata> future = producer.send(record);
                    RecordMetadata meta = future.get();
                    out.append(String.format("key=%s value=%s -> partition=%d offset=%d%n",
                            sessionId, "round-" + round, meta.partition(), meta.offset()));
                }
            }
            out.append("结论：同 key 恒进同一分区（分区内有序成立），不同 key 各自路由、互不排队");
            return out.toString();
        }
    }
}
```

✅ 立即验证（先跑场景二建主题，否则报 `UnknownTopicOrPartitionException`）：

```bash
curl --max-time 30 "http://localhost:8081/test57/order"
```

预期输出（结构与结论行 = 原文；**分区号随 key 哈希与分区数而定、offset 随写入历史而定，下面是本机实测样本，以实测为准**——但"同 key 三条同分区、offset 严格递增"这个关系是确定性的，你跑出来必然成立）：

```text
topic = test57.session.events
key=session-A value=round-1 -> partition=1 offset=0
key=session-B value=round-1 -> partition=0 offset=0
key=session-A value=round-2 -> partition=1 offset=1
key=session-B value=round-2 -> partition=0 offset=1
key=session-A value=round-3 -> partition=1 offset=2
key=session-B value=round-3 -> partition=0 offset=2
结论：同 key 恒进同一分区（分区内有序成立），不同 key 各自路由、互不排队
```

读法：`session-A` 三条全在 partition=1 且 offset 0→1→2（分区内因果序成立）；`session-B` 在 partition=0 平行推进、互不排队；partition=2 一条没进（两个 key 的哈希恰好没落在它头上——这就是热 key 倾斜的雏形，key 设计见 [教程 07-Kafka事件骨干/01-生产者机制与调优 §4]）。管理命令出口：场景四的 `kafka-get-offsets` 就是这 6 条消息的分区账。

**场景四：分区日志头尾位移摸底——lag 告警的原料账**

- **业务现场**：SRE 要给消费延迟搭告警：下游消费组卡了多久、积压了多少条，都得有数。
- **痛点**：lag = "分区最新写入位置 − 消费组已提交位置"，但"最新写入位置"是什么、怎么看，很多人答不上；压实主题的"头尾差"还常被误当成消息数。
- **落点**：`AdminClient.listOffsets(Map<TopicPartition, OffsetSpec>)`（一行规格：javap 自 kafka-clients 4.2.1——一次请求问一批分区的位移，`OffsetSpec.earliest()` 问日志头（最老存活位移）、`OffsetSpec.latest()` 问日志尾（下一条将写入的位移）；结果 `ListOffsetsResultInfo`（嵌套类 `ListOffsetsResult$ListOffsetsResultInfo`）带 `offset()/timestamp()/leaderEpoch()` 三个读数）。头尾差 = 分区现存消息数；消费组的已提交位移在 [教程 07-Kafka事件骨干/02-消费者与消费组 §3] 展开，两者相减才是 lag。
- **设计要点**：earliest ≠ 0 是常态——delete 策略滚掉老段后日志头前移；**compact 主题头尾差 ≠ 现存消息数**（墓碑与被压掉的旧值仍占位移），这是场景速查表"制造/工业 IoT"行的隐藏考点。

场景四 Controller 全文：

```java
// test/test57/controller/OffsetProbeController.java —— 场景四：分区日志头尾位移摸底（lag 计算的原料）
package test.test57.controller;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.TopicPartition;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景四：位移是消费者在分区日志里的游标（§2.1）——巡检"日志头尾"就是问每个分区
 * earliest（最老还留着的位移）与 latest（下一条将写入的位移）。头尾差 = 分区现存消息数；
 * 消费组 lag = latest − 已提交位移（提交位移在 02 篇展开），本端点给出 lag 公式的前一项。
 */
@RestController
@RequestMapping("/test57/offsets")
public class OffsetProbeController {

    private final AdminClient admin;

    public OffsetProbeController(AdminClient admin) {
        this.admin = admin;
    }

    @GetMapping
    public Mono<String> probe(@RequestParam(defaultValue = "test57.session.events") String topic) {
        return Mono.fromCallable(() -> probeSync(topic)).subscribeOn(Schedulers.boundedElastic());
    }

    private String probeSync(String topic) throws Exception {
        TopicDescription description =
                admin.describeTopics(List.of(topic)).allTopicNames().get().get(topic);
        int partitions = description.partitions().size();

        // 一次请求同时问全部分区的 earliest 与 latest——两次 ListOffsets 各带一张"分区 → 问什么"的表
        Map<TopicPartition, OffsetSpec> earliestReq = new HashMap<>();
        Map<TopicPartition, OffsetSpec> latestReq = new HashMap<>();
        for (int p = 0; p < partitions; p++) {
            earliestReq.put(new TopicPartition(topic, p), OffsetSpec.earliest());
            latestReq.put(new TopicPartition(topic, p), OffsetSpec.latest());
        }
        ListOffsetsResult earliest = admin.listOffsets(earliestReq);
        ListOffsetsResult latest = admin.listOffsets(latestReq);

        StringBuilder out = new StringBuilder();
        out.append("topic = ").append(topic).append(" | 分区数 = ").append(partitions).append("\n");
        long total = 0;
        for (int p = 0; p < partitions; p++) {
            TopicPartition tp = new TopicPartition(topic, p);
            long head = earliest.partitionResult(tp).get().offset();   // 日志头：最老存活位移
            long tail = latest.partitionResult(tp).get().offset();     // 日志尾：下一条将写入的位移
            total += tail - head;
            out.append(String.format("partition=%d earliest=%d latest=%d 现存消息数=%d%n",
                    p, head, tail, tail - head));
        }
        out.append("主题现存消息合计 = ").append(total)
           .append("（delete 策略下差值≈现存消息数；compact 主题差值≠消息数，墓碑与旧值仍占位移）");
        return out.toString();
    }
}
```

✅ 立即验证（场景三刚写入 6 条，头尾差应该能对上账）：

```bash
curl --max-time 20 "http://localhost:8081/test57/offsets"
```

预期输出（结构与注记 = 原文；位移数字是本机实测样本，以实测为准）：

```text
topic = test57.session.events | 分区数 = 3
partition=0 earliest=0 latest=3 现存消息数=3
partition=1 earliest=0 latest=3 现存消息数=3
partition=2 earliest=0 latest=0 现存消息数=0
主题现存消息合计 = 6（delete 策略下差值≈现存消息数；compact 主题差值≠消息数，墓碑与旧值仍占位移）
```

对账点：场景三里 `session-B` 的三条落在 partition=0（offset 0-2）、`session-A` 三条落在 partition=1（offset 0-2）——这里的 latest=3/3/0 正好对上；partition=2 没进过消息，头尾都是 0。管理命令出口对照：

```bash
docker exec kafka kafka-get-offsets --bootstrap-server localhost:9092 --topic test57.session.events --time -1   # -1 = latest
docker exec kafka kafka-get-offsets --bootstrap-server localhost:9092 --topic test57.session.events --time -2   # -2 = earliest
```

预期输出（`topic:partition:offset` 三段式，本机实测样本，以实测为准——数字与 AdminClient 读数一致）：

```text
test57.session.events:0:3
test57.session.events:1:3
test57.session.events:2:0

test57.session.events:0:0
test57.session.events:1:0
test57.session.events:2:0
```

**场景五：broker 探活与 KRaft 巡检——"集群活着"要拿出证据**

- **业务现场**：巡检平台每分钟探一次 Kafka：集群在线、控制器有主、仲裁健康，任一不满足就告警——这是故障响应的第一道传感器。
- **痛点**："服务没报错"不等于"集群正常"——broker 掉了一台、控制器空窗（KRaft 选举中），应用侧可能静默重试，等业务报障已经晚了。
- **落点**：`admin.describeCluster()`（一行规格：javap 自 kafka-clients 4.2.1——`DescribeClusterResult` 的 `nodes()` 返回 `KafkaFuture<Collection<Node>>` 在线 broker 清单、`controller()` 返回当前控制器所在 broker、`clusterId()` 返回集群身份指纹；`Node` 有 `id()/host()/port()` 三个读数）——三样凑齐就是"控制面有主、数据面在线"的证据。
- **设计要点**：`clusterId` 写进部署台账，巡检时核对——对不上号说明连错集群（把测试流量打进生产的事故就是这么来的）；单节点 KRaft 集群里 broker-1 同时是数据节点与控制器（`process.roles=broker,controller` 混合角色，§4），生产多节点集群控制器由三个成员的元数据 Raft 仲裁选出。

场景五 Controller 全文：

```java
// test/test57/controller/ClusterHealthController.java —— 场景五：broker 探活与 KRaft 巡检
package test.test57.controller;

import java.util.Collection;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.DescribeClusterResult;
import org.apache.kafka.common.Node;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景五：巡检的"第一声心跳"——问集群要三样东西：clusterId（这次部署的身份指纹，
 * 对不上号说明连错了集群）、在线 broker 列表、controller 在哪台（§2.2：控制器是
 * "谁当 Leader"的裁判，KRaft 模式下它由元数据 Raft 仲裁选出）。
 */
@RestController
@RequestMapping("/test57/cluster")
public class ClusterHealthController {

    private final AdminClient admin;

    public ClusterHealthController(AdminClient admin) {
        this.admin = admin;
    }

    @GetMapping
    public Mono<String> health() {
        return Mono.fromCallable(this::probe).subscribeOn(Schedulers.boundedElastic());
    }

    private String probe() throws Exception {
        DescribeClusterResult cluster = admin.describeCluster();
        String clusterId = cluster.clusterId().get();                 // 集群指纹：部署即生成，终身不变
        Collection<Node> nodes = cluster.nodes().get();               // 在线 broker 清单（能应答才算在线）
        Node controller = cluster.controller().get();                 // 当前控制器所在 broker

        StringBuilder out = new StringBuilder();
        out.append("clusterId = ").append(clusterId)
           .append("（与部署台账核对，对不上 = 连错集群/环境串了）\n");
        out.append("在线 broker 数 = ").append(nodes.size()).append("（预期 1 台：KRaft 单节点）\n");
        for (Node n : nodes) {
            out.append("  broker-").append(n.id()).append(" @ ").append(n.host()).append(":").append(n.port()).append("\n");
        }
        out.append("controller = broker-").append(controller.id())
           .append("（单节点集群 broker-1 既是数据节点也是控制器：process.roles=broker,controller 混合角色）\n");
        out.append("巡检结论：控制面有主、数据面在线，探活通过");
        return out.toString();
    }
}
```

✅ 立即验证：

```bash
curl --max-time 20 "http://localhost:8081/test57/cluster"
```

预期输出（结构与结论行 = 原文；`clusterId`/broker 编号是环境样本值，以实测为准）：

```text
clusterId = MkU3OEVBNTcwNTJENDM2Qk（与部署台账核对，对不上 = 连错集群/环境串了）
在线 broker 数 = 1（预期 1 台：KRaft 单节点）
  broker-1 @ localhost:9092
controller = broker-1（单节点集群 broker-1 既是数据节点也是控制器：process.roles=broker,controller 混合角色）
巡检结论：控制面有主、数据面在线，探活通过
```

管理命令出口对照——控制面仲裁状态的命令行视角（KRaft 元数据仲裁的自我陈述，`LeaderEpoch`/`HighWatermark` 是动态值以实测为准）：

```bash
docker exec kafka kafka-metadata-quorum --bootstrap-server localhost:9092 describe --status
```

本机实测样本：

```text
ClusterId:              MkU3OEVBNTcwNTJENDM2Qk
LeaderId:               1
LeaderEpoch:            14
HighWatermark:          6183474
MaxFollowerLag:         0
MaxFollowerLagTimeMs:   0
CurrentVoters:          [1]
CurrentObservers:       []
```

读法：`ClusterId` 与 curl 读数一致（同一集群的两个出口）；`LeaderId: 1` = 元数据仲裁的 Leader 是 broker-1；`CurrentVoters: [1]` = 单节点仲裁的唯一投票者就是自己——生产集群这里是三个投票者，`MaxFollowerLag` 盯的就是 §2.2 控制面那张图的同步健康。

**场景六：容量初估账——留存 × 速率 × 副本 × 分区**

- **业务现场**：数据平台接 Kafka 事件流前过容量评审：这个主题按 30 天留存、每天 10 万条、平均 1 KB，要给它多少磁盘？审计主题按 400 天留呢？
- **痛点**：留存天数拍脑袋，半年后磁盘打满触发 `retention.bytes` 删老段，评估管道要回放时数据已经没了（§8 坑一"传送带心智"的第二种死法）。
- **落点**：§5.1 的 `retention.ms`/`retention.bytes` 与 RF、分区数换算成磁盘账——日增量（单副本）× 留存天数 × RF ÷ 分区数 = 单分区磁盘账。估算值再拿 `kafka-log-dirs` 实测读数对照，两栏账一起摆是容量评审的标准姿势。
- **设计要点**：这是理论下限——段滚动未写满的尾段、compact 的脏区、分层存储的本地缓存都会加码；精算版（含段滚动与压实的修正项）在 [教程 07-Kafka事件骨干/05-性能调优与容量规划 §7.1]。

场景六 Controller 全文：

```java
// test/test57/controller/CapacityController.java —— 场景六：容量初估账（留存 × 速率 × 副本 × 分区）
package test.test57.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景六：主题上线前的"磁盘账"——留存天数 × 日消息量 × 平均体积 × 副本因子，
 * 就是这个主题要占的磁盘下限（精确账含段滚动与压实的修正，见 05 篇 §7.1）。
 * 估算值再拿 kafka-log-dirs 实测数对照，两栏账一起摆是容量评审的标准姿势。
 */
@RestController
@RequestMapping("/test57/capacity")
public class CapacityController {

    @GetMapping
    public Mono<String> estimate(
            @RequestParam(defaultValue = "30") int retentionDays,
            @RequestParam(defaultValue = "100000") long eventsPerDay,
            @RequestParam(defaultValue = "1024") int avgBytes,
            @RequestParam(defaultValue = "6") int partitions,
            @RequestParam(defaultValue = "3") short replicationFactor) {
        return Mono.fromCallable(() -> compute(retentionDays, eventsPerDay, avgBytes, partitions, replicationFactor))
                .subscribeOn(Schedulers.boundedElastic());   // 纯计算也照规矩挂线程池，端点形态统一
    }

    private String compute(int retentionDays, long eventsPerDay, int avgBytes,
                           int partitions, short replicationFactor) {
        long bytesPerDay = eventsPerDay * avgBytes;              // 单副本的日增量
        long totalBytes = bytesPerDay * retentionDays * replicationFactor;  // 留存全期 × 副本
        long perPartition = totalBytes / partitions;             // 摊到每个分区副本头上的量

        StringBuilder out = new StringBuilder();
        out.append("输入：retentionDays=").append(retentionDays)
           .append(" eventsPerDay=").append(eventsPerDay)
           .append(" avgBytes=").append(avgBytes)
           .append(" partitions=").append(partitions)
           .append(" replicationFactor=").append(replicationFactor).append("\n");
        out.append(String.format("日增量（单副本） = %d 条 × %d B = %s%n", eventsPerDay, avgBytes, human(bytesPerDay)));
        out.append(String.format("留存全期磁盘账（×%d 天 × RF %d） = %s%n", retentionDays, replicationFactor, human(totalBytes)));
        out.append(String.format("单分区磁盘账 = %s%n", human(perPartition)));
        out.append("注意：这是理论下限——段滚动未写满的尾段、compact 的脏区、\n")
           .append("分层存储的本地缓存都会加码，真实读数以 kafka-log-dirs 实测为准");
        return out.toString();
    }

    // 字节数换成可读单位：账要"看得见"才有评审说服力
    private static String human(long bytes) {
        if (bytes >= 1L << 30) return String.format("%.2f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format("%.2f MB", bytes / (double) (1L << 20));
        if (bytes >= 1L << 10) return String.format("%.2f KB", bytes / (double) (1L << 10));
        return bytes + " B";
    }
}
```

✅ 立即验证——默认参数（30 天 × 10 万条/天 × 1 KB × 6 分区 × RF 3）与自定义参数（审计主题 400 天档，呼应 §5.1 表的 `agent.tool.audit` 行）各跑一次：

```bash
curl --max-time 20 "http://localhost:8081/test57/capacity"
curl --max-time 20 "http://localhost:8081/test57/capacity?retentionDays=400&eventsPerDay=500000&avgBytes=2048&partitions=12&replicationFactor=3"
```

预期输出（纯算术，确定性原文）：

```text
输入：retentionDays=30 eventsPerDay=100000 avgBytes=1024 partitions=6 replicationFactor=3
日增量（单副本） = 100000 条 × 1024 B = 97.66 MB
留存全期磁盘账（×30 天 × RF 3） = 8.58 GB
单分区磁盘账 = 1.43 GB
注意：这是理论下限——段滚动未写满的尾段、compact 的脏区、
分层存储的本地缓存都会加码，真实读数以 kafka-log-dirs 实测为准
```

400 天档（审计留存是合规硬指标，磁盘账直接进预算）：

```text
输入：retentionDays=400 eventsPerDay=500000 avgBytes=2048 partitions=12 replicationFactor=3
日增量（单副本） = 500000 条 × 2048 B = 976.56 MB
留存全期磁盘账（×400 天 × RF 3） = 1144.41 GB
单分区磁盘账 = 95.37 GB
注意：这是理论下限——段滚动未写满的尾段、compact 的脏区、
分层存储的本地缓存都会加码，真实读数以 kafka-log-dirs 实测为准
```

管理命令出口对照——真实磁盘读数对账（在场景二建的主题上，日志目录每个分区实际占多少字节）：

```bash
docker exec kafka kafka-log-dirs --bootstrap-server localhost:9092 --describe --topic-list test57.session.events
```

预期输出形态（JSON，`size` 是动态实测值以实测为准；本机场景三写入后实测样本——partition 0/1 各存了 3 条小消息、partition 2 为空）：

```json
{"brokers":[{"broker":1,"logDirs":[{"partitions":[{"partition":"test57.session.events-1","size":273,"offsetLag":0,"isFuture":false},{"partition":"test57.session.events-2","size":0,"offsetLag":0,"isFuture":false},{"partition":"test57.session.events-0","size":273,"offsetLag":0,"isFuture":false}],"error":null,"logDir":"/var/lib/kafka/data"}]}],"version":1}
```

两栏账的读法：估算栏（场景六公式）回答"该给多少"，实测栏（`kafka-log-dirs` 的 `size`）回答"实际占了"——评审桌上先有估算栏，上线后有实测栏，偏差就是"段滚动/压实的修正项"在起作用。

> 一问自查：新接手一个 6 分区、RF=3、日增量 2 GB（单副本）的主题，合规要求留存 90 天——按场景六的账它要多少磁盘、单分区摊多少？如果场景一的审计发现这个主题命名是 `OrderEvents`，治理动作该落在建主题之前还是之后？

六个场景跑完回头看，它们其实是同一条巡检链：**场景一摸现状 → 场景二落规划 → 场景三验 key → 场景四看位移 → 场景五探集群 → 场景六算容量**——新集群上手走一遍，§1-§5 的概念就都过了一遍手。要不要用 Kafka 回到 §7 的选型判断；确定用了之后的参数级写入调优与消费语义，进 01 篇与 02 篇。


## 7. 适用场景与不适用场景

### 适用场景

- 事件溯源的会话日志 / 审计流 / 可回放的评估数据集（Agent 平台刚需）
- 异步长任务的命令队列 + 消费组工作机群（天然横向扩缩容）
- 可观测性事件管道（Token/延迟/错误 → Prometheus/Langfuse 汇聚）
- CDC：业务库变更 → 知识库重嵌入 → 向量库同步
- 多 Agent 异步协作的事件总线（呼应 [教程 00-Agent基础与核心/09-多Agent协作] 的松耦合需求）
- 削峰：LLM 网关与上游请求洪峰之间的持久缓冲

### 不适用场景

- **请求-响应（RPC）语义**：Kafka 没有内建 reply 通道，硬做请求响应要自建关联主题，复杂且延迟高——同步调用继续用 WebClient/HTTP
- **单条消息必须精确路由到动态目标**（如按用户分发的复杂路由树）——RabbitMQ 的 exchange 模型更合适
- **消息量极小且不需要回放**（每天几千条的内部指令）：运维 Kafka 集群的成本远大于收益，考虑 Redis Stream 或 RabbitMQ
- **强依赖延迟消息**（下单 30 分钟后取消）：Kafka 无原生延迟语义，需要自建时间轮重投——RocketMQ 原生支持
- **把 Kafka 当数据库用**：按 key 点查/范围查请用真正的存储（压实主题的"表形态"是为流消费服务的，不是为在线查询服务的，见 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §7]）


## 8. 常见误区与最佳实践

### 误区

1. **"Kafka 保证消息不丢"**——错。默认配置下生产者 `acks` 语义、Broker 落盘时机（OS page cache）、消费者先提交后处理，三个环节都能丢。可靠性是**配置出来的**，见 [教程 07-Kafka事件骨干/03-投递语义与事务]。
2. **"分区越多越好"**——错。分区是并行度，也是 Leader 选举、再平衡、打开文件句柄、端到端延迟的成本单元。按目标吞吐规划（[教程 07-Kafka事件骨干/05-性能调优与容量规划 §2]）。
3. **"消费组就是队列，一条消息只被一个消费者处理"**——半个错。这是**组内**语义；不同组各自独立消费全量。多租户场景要防止"新组误订阅全量审计流"（ACL 治理见 [教程 07-Kafka事件骨干/08-运维监控与安全 §4]）。
4. **"顺序我有"**——只在分区内成立。key 缺失时消息均匀散到各分区，"看起来有序"是巧合。

### 最佳实践

1. 生产环境 RF=3 + `min.insync.replicas=2` + 生产者 `acks=all` + `enable.idempotence=true`（4.x 幂等默认开启）。
2. 每个主题显式设置保留策略与 key 语义，写入基础设施代码库而非手工命令行。
3. 事件结构从第一天就带 `eventId`（UUID）与 `version`——幂等消费与演化都靠它。
4. 容量与分区规划在上线前用 `kafka-producer-perf-test.sh` 实测，不要拍脑袋（[教程 07-Kafka事件骨干/05-性能调优与容量规划 §6]）。

### 新手坑深剖 ×2（官方口径精读）

这两个坑是初学者最高频的心智错位：坑一错在"它是什么"，坑二错在"它有多可靠"。本节逐条引官方 4.1 文档原文，先立正、再拆错。

#### 坑一：「Kafka 只是一个消息队列」——三大件让它同时是存储与流平台

官方在 [Design 文档](https://kafka.apache.org/41/design/design/) 开篇就把定位挑明了：*"Supporting these uses led us to a design with a number of unique elements, more akin to a database log than a traditional messaging system."*——**更像数据库日志，而不是传统消息系统**。支撑这一定位的是三大件，件件有官方口径（引文均出自官方 4.1 [Design](https://kafka.apache.org/41/design/design/) 页）：

1. **分段日志 + 保留策略**：*"instead of attempting to delete messages as soon as they are consumed, we can retain messages for a relatively long period (say a week)"*——消息消费后**不消失**，按策略留存。这是审计回放、评估数据集重放、状态投影重建的地基。
2. **消费位移自持**：*"A consumer can deliberately rewind back to an old offset and re-consume data. This violates the common contract of a queue, but turns out to be an essential feature for many consumers."*——读到哪是**消费者自己的账本**，可重置、可回退；官方原话自己承认这"违反了队列的契约"（机制展开见 [教程 07-Kafka事件骨干/02-消费者与消费组 §11]）。
3. **日志压实**：*"Log compaction ensures that Kafka will always retain at least the last known value for each message key within the log"*——日志里长出"每键最新值"的表，会话快照靠它（[教程 07-Kafka事件骨干/04-日志存储与高可用复制 §2]）。

**与 MQ 的本质差异表**——"日志 vs 队列"的差异落到每个工程问题上分别是：

| 工程问题 | 传统 MQ（队列语义） | Kafka（日志语义） |
|---|---|---|
| 消费完的消息去哪了 | 删除（消费即焚） | 留存，由保留策略/压实决定生死 |
| 谁记"读到哪" | Broker 记账，ack 后销毁 | 消费者提交位移，Broker 不管应用语义 |
| 读位置能回退吗 | 不能，ack 即终点 | 任意重置到任意位移/时间戳 |
| "消费不过来"的表现 | 消息堆积在 Broker，常见自动丢弃或拒绝 | lag 持续可观测，消费者按自己节奏追 |
| 重放历史 | 不支持（数据已删） | 天然能力——本教程多处把"重放"当设计前提 |

类比：**传统 MQ 是传送带**——货到即取、取走即无，全部职责是"把货从 A 搬到 B"；**Kafka 是图书馆书库**——书不因为被借阅过就销毁，任何人可以按书架坐标（位移）重新借阅，还能新辟一个"每本书只留最新版"的陈列架（压实主题）。带着传送带心智用 Kafka，会连续做错三件事：按"消费即焚"写消费逻辑（不留幂等键，回放时副作用全量重做）；把保留期压到最短（评估管道要回放时数据已经没了）；拒绝压实主题（会话快照被迫另建一套存储）。三件事的共同根因只有一个：没接受"日志才是第一公民"。

> 实证注记：三条引文出自官方 4.1 [Design](https://kafka.apache.org/41/design/design/) 页原文；本机 Maven 仓库无 kafka jar，零 javap，一律以官方文档为准。

> 一问自查：审计流被要求"重放三天前的某会话，逐事件核对当时的 LLM 输出"——按传送带心智写的那套消费逻辑，重放会发生什么？

#### 坑二：RF=3 ≠ acks=all 三个副本都写——`min.insync.replicas` 组合误解

最常见的自我安慰：「副本因子 3（replication factor，每个分区存几份的配置）+ `acks=all` = 三副本都落了，稳」。官方在 [Design 文档](https://kafka.apache.org/41/design/design/) 里直接否认前半句：*"Note that 'acknowledgement by all replicas' does not guarantee that the full set of assigned replicas have received the message. By default, when acks=all, acknowledgement happens as soon as all the current in-sync replicas have received the message."*——**"all" 的真实含义是"ISR 中的所有"，不是"已分配的所有"**。ISR 是动态的：故障收缩到只剩 Leader 时，acks=all 静默退化成 acks=1。官方还给了最直白的两副本例子：*"if a topic is configured with only two replicas and one fails (i.e., only one in sync replica remains), then writes that specify acks=all will succeed. However, these writes could be lost if the remaining replica also fails."*

补洞的闸门是 `min.insync.replicas`（"至少几个同步副本在场才许写"）——[Topic Configs](https://kafka.apache.org/41/configuration/topic-configs/) 官方语义：ISR 跌破它时 acks=all 写入直接抛 `NotEnoughReplicas`/`NotEnoughReplicasAfterAppend` 异常；**默认值是 1——不显式配置时闸门形同虚设**。三种组合的实际持久性：

| 组合 | 故障时行为 | 实际持久性 |
|---|---|---|
| RF=3 + acks=all + minISR=**1**（默认） | ISR 只剩 Leader 仍可写；这台再挂，未复制出去的**全丢** | 看似三副本，故障窗口=单副本 |
| RF=3 + acks=all + minISR=**2**（官方推荐） | ISR<2 立即拒写；写入至少落 2 副本 | 官方口径：*"a majority of replicas must persist a write before it's considered successful"* |
| RF=3 + acks=all + minISR=**3** | 三副本全确认才写 | 持久最强、可用最差：挂一台即停写 |

类比：RF=3 是**保险柜配了三把锁**，minISR 是"至少几把钥匙同时到场才确认开柜"——minISR=1 时只剩一个保管员在场也照样"确认存款"，而这位保管员的抽屉失火，刚确认的钱就没影了。三件套（RF=3 + minISR=2 + acks=all）为什么缺一不可，[教程 07-Kafka事件骨干/01-生产者机制与调优 §3] 有完整推导；拒写闸门在线上的运行时表现与处置见 [教程 07-Kafka事件骨干/05-性能调优与容量规划 §9.1] 事故二。

> 实证注记：引文出自官方 4.1 [Design](https://kafka.apache.org/41/design/design/) 与 [Topic Configs](https://kafka.apache.org/41/configuration/topic-configs/)（minISR 默认 1）；本机无 kafka jar 未 javap，以官方文档为准。

> 一问自查：RF=3、minISR=2、acks=all——此刻 ISR 只剩 1 个副本，生产端的 send 会拿到成功还是异常？这个窗口里消息"丢了吗"？


## 9. 本主题学习地图

| 篇目 | 内容 |
|---|---|
| 第 0 篇 | 本文：全景与核心概念 |
| 第 1-2 篇 | 生产者机制 / 消费者与消费组——写入与读取两条主干 |
| 第 3-4 篇 | 投递语义与事务 / 日志存储与高可用复制——可靠性与存储底层 |
| 第 5 篇 | 性能调优与容量规划 |
| 第 6-7 篇 | KafkaStreams / Connect 与数据生态——流处理与数据进出 |
| 第 8 篇 | 运维监控与安全 |
| 第 9 篇 | Spring 集成与 Agent 事件驱动落地（总装，呼应项目 13） |

### 9.1 全夹十篇知识地图：一句话学什么，卡住跳哪里

上表是学习顺序，本表是**按需检索的地图**——线上排错先看"卡住先跳"列，面试与容量评审前只过"深水区"列。本夹 10 篇中 8 篇已完成深化整改（各落深水区/新手坑/事故反查节），深水节号可直接跳：

| 篇 | 一句话学什么 | 卡住先跳 | 深水区（已深化节） |
|---|---|---|---|
| 00 全景与核心概念（本文） | 建立"提交日志"心智模型：分区/位移/ISR/KRaft 与选型分界 | §2 核心概念全景 | §6 企业级应用场景；§8 新手坑深剖 ×2；§9.1 本表 |
| 01 生产者机制与调优 | 写入主干：发送路径双线程、分区路由、acks 数学、批量压缩、幂等、spring-kafka 正确用法 | §3 可靠性语义：acks 的数学 | §3.1 acks=1 丢消息窗口；§4.4 批量压缩吞吐账；§5.1 max.in.flight 卡 5 的乱序过程；§6.3 回调静默失败 |
| 02 消费者与消费组 | 读取主干：poll 循环、消费组与再平衡演进、位移提交、消费延迟、位移重置回放 | §3 位移提交：语义的分水岭 | §4 再平衡演进三节（协作式/KIP-848/静态成员）；§6 长 LLM 调用三解法；§10 位移重置与回放 |
| 03 投递语义与事务 | 三种语义、故障注入矩阵、事务机制、业务幂等、Outbox | §1 三种语义：先看清故障注入点 | §2 生产端可靠性核对清单；§3.4 事务前缀坑；§6 Outbox 模式 |
| 04 日志存储与高可用复制 | 存储底座与复制协议：段/索引、保留压实、HW/leader epoch、KRaft、分层存储 | §3 复制协议：LEO/HW/leader epoch | §1.1 段文件三件套与稀疏索引；§3.1 HW 截断丢数据与 leader epoch；§3.2 机架感知；§7.1 存储层事故反查 |
| 05 性能调优与容量规划 | 把机制换算成数字：分区数公式链、三层参数速查、延迟预算、容量估算 | §2 分区数：最重要的架构决策 | §2.1 分区数推导公式链；§7.1 保留×日增量磁盘账；§9.1 三个容量病事故反查 |
| 06 KafkaStreams 流处理 | 持续计算的正本：KStream/KTable、任务与状态弹性、窗口、EOS、与 Flink 选型 | §2 KStream/KTable：两种世界观 | （概念正本，未扩展深水节） |
| 07 Connect 与数据生态 | 数据进出生态：Connect 框架、Debezium CDC、Schema Registry、MirrorMaker 2 | §3 知识库自动同步 | （场景正本，未扩展深水节） |
| 08 运维监控与安全 | 生产化治理：拓扑、多租户（ACL/配额/SASL）、监控指标、runbook、DR | §3 监控指标体系 | §2 多租户三节（命名 ACL/配额/SASL）；§5 故障处置 runbook |
| 09 Spring 集成与 Agent 落地 | 总装：容器心智、错误分流、事务、reactor-kafka、Trace 穿透、平台蓝图 | §1 spring-kafka 心智模型：容器是核心 | §6 事件驱动 Agent 平台蓝图 |

两条检索路径：① **排错**——先查 [教程 07-Kafka事件骨干/08-运维监控与安全 §5] 的 runbook 与三份事故反查（[教程 07-Kafka事件骨干/05-性能调优与容量规划 §9.1] 容量病、[教程 07-Kafka事件骨干/04-日志存储与高可用复制 §8.1] 存储层），再顺"卡住先跳"回到机制正本；② **评审**——容量评审读 05（配 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §3.2] 机架感知的部署约束），安全与治理评审读 08。

> 一问自查：线上"消费延迟告警"响了——按本表，你的前三站分别是哪三节？

**外部来源**：[Apache Kafka 官方文档 – Introduction](https://kafka.apache.org/documentation/#introduction) · [KIP-848: 新消费者再平衡协议](https://cwiki.apache.org/confluence/display/KAFKA/KIP-848%3A+Next-Generation+Consumer+Rebalance+Protocol) · [KIP-500: KRaft](https://cwiki.apache.org/confluence/display/KAFKA/KIP-500%3A+Replace+ZooKeeper+with+a+Self-Managed+Metadata+Quorum) · [Kafka 4.0 发布公告](https://kafka.apache.org/downloads#4.0.0)

## 10. 总结

Kafka 的心智模型是**提交日志**，不是队列：分区是并行与顺序的单元，位移是消费者的游标，ISR 是可靠性的地基，回放是它区别于一切传统 MQ 的灵魂属性。对 Agent 架构师而言，Kafka 是事件驱动架构的物理载体——[教程 11-企业级架构主干/02-事件驱动Agent架构] 讲的 Event Sourcing/Saga/CQRS 落到生产，最终都要回答"事件怎么可靠地流动与留存"，本主题 10 篇就是对这个问题的完整回答。下一篇进入第一条主干：[教程 07-Kafka事件骨干/01-生产者机制与调优]。

### 合上书自测

1. `cleanup.policy` 有哪些合法取值？`agent.session.snapshots`（崩溃恢复快照）该配哪个值，为什么它要求记录必须有 key？
2. "Kafka 保证消息不丢"错在哪三个环节？`acks=all` 的"all"指的是所有副本还是特定集合？
3. Offset 由谁生产、由谁存储？为什么说 Broker 不维护"谁读到哪"的应用语义？
4. 会话快照要"每键最新值"、审计流要"完整事件序列"——同一集群靠什么配置同时服务这两种形态？
5. KIP-848 改变了再平衡的什么心智模型？它解决"处理太慢被踢出组"的问题吗？
