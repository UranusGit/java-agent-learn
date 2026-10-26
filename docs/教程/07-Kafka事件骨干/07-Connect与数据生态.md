# Connect 与数据生态

> **定位**：本文讲数据如何进出 Kafka 生态——Connect 框架模型、Debezium CDC（含 Agent 平台最重要的落地：业务库变更 → 知识库重嵌入 → 向量库同步）、Schema Registry 与契约演化、MirrorMaker 2 跨集群。读完你能回答"文档知识库怎么自动跟业务库保持一致""事件契约怎么演化而不炸下游"。
>
> **读者画像**：读完 [教程 00-Agent基础与核心/00-Agent核心概念]、正在为 RAG 知识库设计同步链路、或为多区域 Agent 平台设计数据复制的工程师与架构师。
>
> **前置阅读**：[教程 07-Kafka事件骨干/03-投递语义与事务 §6]（Outbox 模式——CDC 是其实现通道）；[教程 00-Agent基础与核心/05-RAG检索增强生成]（知识库 ETL）；[教程 11-企业级架构主干/06-历史记录持久化与合规]（数据复制与合规语境）。
>
> **版本基准**：Kafka Connect 随 Kafka 4.1；Debezium 3.x（独立项目，按版本矩阵与 Kafka 4.x 搭配）。


## 1. Connect：把"数据进出 Kafka"标准化

Connect 是 Kafka 自带的**数据搬运框架**——把"连接外部系统"这件事从业务代码里抽走，变成配置驱动的连接器：

先看 Source 方向——外部数据进 Kafka：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    DB[("业务库 MySQL/PG")] -->|"Debezium 任务"| W1["Worker 1"]
    S3[("对象存储")] -->|"S3 Source 任务"| W2["Worker 2"]
    W1 --> KAFKA[("Kafka Topic")]
    KAFKA --> W1
```

Source 连接器把"监听业务库变更 / 扫对象存储"变成声明式配置——数据自动流入 Topic，W1 也消费 Topic（CDC 回环场景）。

再看 Sink 方向——Kafka 数据出外部：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    K2[("Kafka Topic")] --> W2b["Worker 2"] --> ES[("Elasticsearch")]
    K2 --> W1b["Worker 1"] --> JVM[("向量库 / 数仓")]
```

Sink 连接器把"写搜索索引 / 同步向量库"同样变成配置——Topic 里的数据自动落到各个外部系统。

连接 Worker 之间靠什么协调？答案还是 Kafka 自己：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    W1c["Worker 1"] -.-> CONF["__connect-offsets / -status / -config<br/>（连接器状态与进度本身存 Kafka）"]
    W2c["Worker 2"] -.-> CONF
```

三图合看：Connect 集群独立于 Broker 部署（也可单机 standalone），但它的全部协调状态都存在 Kafka 主题里——连运维状态都自带容错，这是 Connect 与自写同步程序的 defenses 差距。

核心概念四件：**Connector**（声明"怎么连"，配置 JSON）定义作业；**Task**（作业的并行分片，source 按表/分区切、sink 按 topic 分区切）执行搬运；**Converter**（key/value 的字节格式，JSON/Avro/Protobuf）决定线格式；**SMT**（Single Message Transform，管道上的轻量变换，如重命名/过滤字段）。管理走 REST API（`PUT /connectors`），运行状态与位移持久化在 Kafka 内部主题——**Connect 自己也是事件驱动的**，Worker 挂了任务自动迁移（又是消费组逻辑的复用）。

**规格参考**——这张表回答"上面说的 REST 管理面到底有哪些端点、各自干什么"。Connect 运行时与 connect-api 模块**本地 Maven 仓库无 jar**，下表**未 javap 实证**，以 [Kafka 官方 Connect 文档](https://kafka.apache.org/documentation/#connect_rest) 为准，部署后可用 `GET /` 自描述端点核对：

| 端点 | 作用 |
|------|------|
| `GET /connectors` | 列出全部连接器 |
| `POST /connectors` | 新建连接器（body 含 name 与 config） |
| `GET /connectors/{name}` | 查看连接器配置 |
| `GET /connectors/{name}/status` | 运行状态（CONNECTOR/TASK 各自的 RUNNING/FAILED） |
| `PUT /connectors/{name}/config` | 更新已有连接器的配置 |
| `POST /connectors/{name}/restart` | 重启连接器 |
| `DELETE /connectors/{name}` | 删除连接器 |

选型直觉：一次性/简单搬运用 Kafka MirrorMaker 或自写消费者；**持续性、多表、需要断点续传的集成**用 Connect——它替你处理了位移管理、并行、失败恢复这三个最烦的部分。

**基础案例（内置 demo 连接器）**——用 Kafka 自带的 FileStreamSource 把一个文件搬进主题：声明 → POST → 看状态。该连接器随发行版提供、仅用于教学验证（生产连接器走 Confluent Hub / Debezium 等）：

```bash
# 1) 声明并创建连接器（Connect 默认 REST 端口 8083）
curl -X POST http://localhost:8083/connectors \
  -H "Content-Type: application/json" \
  -d '{"name":"local-file-source",
       "config":{"connector.class":"org.apache.kafka.connect.file.FileStreamSource",
                 "file":"/tmp/input.txt","topic":"connect-demo"}}'

# 2) 观察运行状态（期望 CONNECTOR 与 TASK 均 RUNNING）
curl http://localhost:8083/connectors/local-file-source/status
```

> **实证状态**：Connect 运行时不在本地 Maven 仓库，上述端点与配置键**未 javap 实证**，以 [官方 Connect 文档](https://kafka.apache.org/documentation/#connect_rest) 为准。

### 新手三坑（官方口径证据）

引文均为 Kafka 4.1 官方文档原文（附中文转译）。Connect 运行时与 connect-api 本地 Maven 仓库无 jar、未 javap，口径与 §1 上文实证状态一致；涉及 Confluent/Debezium 文档的业界口径处均已显式归因。

#### 坑一：位移存哪、什么时候推进——"重启续传"的保证与它的边界

**白话定位**：Connect 的续传能力 = 连接器的**进度账本存在 Kafka 里**，不在 Connect 机器上。类比：快递员的签收登记本不揣在快递员兜里，锁在站点的柜子里——人可以换、机器可以换，本子在，就能接着上一单送。官方对存储位置的原话（offset 位移——连接器的消费/生产进度坐标）：

> "In the distributed mode, Kafka Connect stores the offsets, configs and task statuses in Kafka topics."
> "offset.storage.topic (default connect-offsets) - topic to use for storing offsets; this topic should have many partitions, be replicated, and be configured for compaction"
> —— [Kafka 4.1 Connect User Guide](https://kafka.apache.org/41/kafka-connect/user-guide/)

（三个内部主题同节还有规格：`config.storage.topic` 要求**单分区**、`status.storage.topic` 可多分区，共同前提都是压实 + 副本——"自动 offset 管理"是官方宣传的 Connect 特性："Kafka Connect can manage the offset commit process automatically so connector developers do not need to worry about this error prone part of connector development"。）

**source 侧：位移什么时候推进？** 官方口径是"定期提交"，且原话直接承认了重复的可能：

> "The framework uses this to commit offsets periodically so that in the case of a failure, the task can recover and minimize the number of events that are reprocessed and **possibly duplicated**."
> —— [Kafka 4.1 Connector Development Guide: Resuming from Previous Offsets](https://kafka.apache.org/41/kafka-connect/connector-development-guide/)

**sink 侧：写完才算数。** 官方对 `flush()` 的定义把推进时机钉死了：

> "The flush() method is used during the offset commit process, which allows tasks to recover from failures and resume from a safe point such that no events will be missed. The method should push any outstanding data to the destination system and then block until the write has been acknowledged."
> —— [Kafka 4.1 Connector Development Guide: Sink Tasks](https://kafka.apache.org/41/kafka-connect/connector-development-guide/)

中文转译（这条是坑的核心）：sink 位移在"下游确认写完"**之后**才推进——写到一半崩溃，重启从上次提交点重读，下游就会收到重复。**位移账本只保证"不丢"，默认不保证"不重"**（语义分水岭的通版原理见 [教程 07-Kafka事件骨干/03-投递语义与事务 §1]）。

**边界与人工干预口子**：精确一次不是默认，官方还明确说了取决于连接器本身——

> "Kafka Connect is capable of providing exactly-once semantics for sink connectors (as of version 0.11.0) and source connectors (as of version 3.3.0)."
> "support for exactly-once semantics is highly dependent on the type of connector you run... if a connector is not designed to, or cannot take advantage of the capabilities of the Kafka Connect framework, exactly-once may not be possible."
> —— [Kafka 4.1 Connect User Guide: Exactly-once support](https://kafka.apache.org/41/kafka-connect/user-guide/)（source 侧框架开关 `exactly.once.source.support`，仅 distributed 模式有效，KIP-618）

另外官方给了**手动改账本**的运维口子（KIP-875）：`GET / PATCH / DELETE /connectors/{name}/offsets`——但原话钉了前提："the offsets for a connector can be only modified via the offsets management endpoints if it is in the stopped state"（必须先 stop 再动账本，防止运行中改出竞争）。

> 自查：source 连接器崩溃重启后为什么会有一小段重复？这段重复的规模上界由什么决定？

#### 坑二：Converter 与 SMT 是两层——把格式问题塞进变换链，治理就断了

**官方对两层的定义**（注意第一段的关键短语 "independent of connectors"）：

> "Converter class used to convert between Kafka Connect format and the serialized form that is written to Kafka... since this is independent of connectors it allows any connector to work with any serialization format."
> "Connectors can be configured with transformations to make lightweight message-at-a-time modifications. They can be convenient for data massaging and event routing."
> —— [Kafka 4.1 Connect User Guide](https://kafka.apache.org/41/kafka-connect/user-guide/)

**白话分工 + 类比**：Converter（格式转换器——Connect 内部结构化格式与线上字节的互转）管"语言"，全局一份、连接器无关，像海关的**官方翻译**；SMT（Single Message Transform，单条消息轻量变换——重命名/过滤/路由）管"轻加工"，像分拣线上的**贴标机**。坑在于让贴标机兼职翻译：一旦在 SMT 里修线格式，换连接器或换序列化格式时整条链路都要重查，而且这些"格式补丁"不进任何 schema 治理流程——连接器集群变成隐形的格式服务。

**无 Schema Registry 时的 JSON 坑**（业界口径，归因 Confluent 文档；官方 quickstart 只示范了开关本身）：JsonConverter 有 `key/value.converter.schemas.enable` 开关——官方示例原话 "we changed the following two lines in connect-standalone.properties from true to false"：

- **开（默认）**：每条消息负载内嵌 Connect Schema——自描述，消费者拿到数据就懂结构；代价是每条消息都背着结构说明，体积冗余。
- **关（schemaless 模式）**：纯数据、体积小；但结构信息归零——字段增删改没有任何记录，演化全靠消费者自觉。

两种模式都**没有兼容性拦截**：结构一变，事故发生在消费者的生产日志里，而不是写入时。落地选型：暂不部署 Registry → JSON + `schemas.enable=true` 保自描述，再拿 §4 的字段演化纪律兜底；决定治理 → Avro/Protobuf + Registry 序列化器（价值论证见 §4 与本节末深水段，不重讲）。另有一个容易被漏的共存机制：converter 可按连接器覆盖 worker 默认（官方："(optional) Override the default key converter set by the worker."）——同一个 Connect 集群里 CDC 走 Avro、日志采集走 JSON，各走各的线格式。

> 自查：为什么说"在 SMT 里做字段格式修补"会让 schema 治理流程形同虚设？

#### 坑三：tasks.max 拉满 ≠ 并行度拉满——上限是申请，实际看分配

**官方原文**（一句话点破误区）：

> "tasks.max - The maximum number of tasks that should be created for this connector. The connector **may create fewer tasks** if it cannot achieve this level of parallelism."
> "Connectors do not perform any data copying themselves... the Connector is responsible for breaking that job into a set of Tasks that can be distributed to workers."
> —— [Kafka 4.1 Connect User Guide / Connector Development Guide](https://kafka.apache.org/41/kafka-connect/connector-development-guide/)

**白话 + 类比**：tasks.max 是**招聘上限**，不是保证编制——上限定 10 人，活儿只有 3 条分拣线，多招的只能站着。source 侧并行度 = 连接器把数据源切成的份数（表集合怎么拆、文件怎么分组，由连接器实现自己决定）；sink 侧并行度 = 订阅主题的**总分区数**——分区才是任务的分配单位，tasks.max 超过总分区数时多出的任务分不到分区（业界通行口径，归因 Confluent 连接器文档，本仓未实证）。Debezium 这类日志 CDC 连接器单线程读 WAL，`tasks.max > 1` 也不会并行（Debezium 官方文档口径）。

| 侧 | 并行度真实上限 | 上限由谁决定 |
|----|--------------|-------------|
| source | 数据源可切分的份数（表/文件/分片） | 连接器实现的切分逻辑 |
| sink | 订阅主题的总分区数 | 分区分配机制 |

落地句：先数分区、再定 tasks.max——分区数本身的推导见 [教程 07-Kafka事件骨干/05-性能调优与容量规划 §2]。

> 自查：sink 连接器订阅 4 个各 3 分区的主题、tasks.max=16，实际几个任务在干活？多出来的呢？

### 深水：数据搬运的四个座次——Connect / 自写消费者 / Streams / 外部 ETL

§1 的"选型直觉"一句话只给了两个选项；展开成完整的四座次判定，第一问永远是**位移与恢复想不想托管**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    Q1{"搬运是持续性的吗？"}
    Q1 -->|"一次性/临时"| SCRIPT["脚本 + console-producer<br/>搬完即弃"]
    Q1 -->|"持续在线"| Q2{"转换逻辑轻吗？<br/>（格式/路由级）"}
    Q2 -->|"轻"| CONNECT["Connect 托管管道<br/>位移·并行·失败恢复框架代管"]
    Q2 -->|"重（业务逻辑）"| Q3{"要做有状态计算吗？<br/>（聚合/窗口/join）"}
    Q3 -->|"要"| STREAMS["Streams / 流引擎<br/>计算平台，不是搬运工"]
    Q3 -->|"不要，但每条都要精细处理"| CONSUMER["自写消费者<br/>业务服务，完全掌控副作用"]

    style CONNECT fill:#c8e6c9
    style CONSUMER fill:#c8e6c9
    style STREAMS fill:#fff9c4
    style SCRIPT fill:#fff9c4
```

四座次一句话定位：

- **Connect**：进出 Kafka 的**托管管道**——位移、并行、失败恢复这三件最烦的事框架代管（§1 坑一/坑三），你只出"连什么 + 轻变换"两份配置。审计/遥测入 ES、CDC 入主题，都是它的甜区。
- **自写消费者**：每条消息都要业务判断时——知识库同步 Worker 就是（contentHash 比对跳过重嵌入，§3 已示范）；代价是 02 篇那套位移提交、再平衡、长任务问题全部自己扛（[教程 07-Kafka事件骨干/02-消费者与消费组 §3]、[教程 07-Kafka事件骨干/02-消费者与消费组 §6]）。
- **Streams**：两端都在 Kafka、还要**持续计算**时——注意它已经不是"搬运"而是"加工"（[教程 07-Kafka事件骨干/06-KafkaStreams流处理 §1]）。
- **外部 ETL/批引擎**：一次性重算、跨源对账、T+1 报表——别让在线管道兼职离线批量，两条链路的失败模型完全不同。

判定收束：这不是"谁更强"的排序，而是"恢复语义归谁管"的分权——交给框架（Connect）换省心，留在自己手里（自写消费者）换控制力；[教程 07-Kafka事件骨干/03-投递语义与事务 §5] 的幂等要求两边都跑不掉。

> 自查：把 §3 的知识库 Worker 改成"SMT + Connect Sink"实现，哪一步会被卡死？

## 2. Debezium CDC：变更数据的正源

轮询 vs 日志 CDC 的本质差异：

| 方案 | 机制 | 缺陷 |
|------|------|------|
| 轮询查询 | 定时 `SELECT * WHERE updated_at > ?` | 打不出删除；时间戳不可靠；大表扫描压垮业务库；延迟=轮询间隔 |
| 双写 | 业务代码同时写 DB 和 Kafka | 一致性无解（[教程 07-Kafka事件骨干/03-投递语义与事务 §6] 反模式） |
| **日志 CDC** | 读 DB 的 WAL/binlog | 无侵入、捕获删除（tombstone）、顺序保真、毫秒级延迟 |

Debezium 事件结构（PG 例）：`before`（变更前）、`after`（变更后）、`source`（位点：lsn/xid/ts）、`op`（c/u/d/r——r 为初始快照读）。三个工程要点：

1. **快照 + 增量**：首次启动先一致性快照（`snapshot.mode=initial`），再追日志；重启从 `__connect-offsets` 记录的位点续读——**全程 at-least-once，下游必须幂等**。
2. **Schema History**：表结构变更与日志位点绑定存储（DDL 历史主题），避免"用新 schema 解旧数据"的漂移。
3. **每表一主题**（默认 `server.schema.table`）+ 按主键分区 → 同行变更有序，天然契合压实（changelog 语义）。

**规格注记（Debezium 配置键）**——Debezium 是独立项目、本地 Maven 仓库无 jar：正文使用的 `snapshot.mode=initial` 与主题命名模式 `server.schema.table` 的完整取值域/键名清单，以 [Debezium 官方文档](https://debezium.io/documentation/) 各连接器的配置参考为准（含快照模式各取值的语义差异），引入依赖后实证。

## 3. Agent 平台杀手级落地：知识库自动同步

**问题**：[教程 00-Agent基础与核心/05-RAG检索增强生成] 的知识库是快照式的——业务库（商品、文档、工单知识）变了，向量库不会自己变；手工重嵌入既滞后又易漏。

**方案**（把 [教程 07-Kafka事件骨干/03-投递语义与事务 §6] Outbox 与 RAG ETL 串成一条流水线）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph SRC["业务侧（同事务）"]
        APP["文档服务"] --> DB[("业务库<br/>documents 表")]
        APP --> OB[("outbox 表<br/>DocChangedEvent")]
    end
    OB -->|"Debezium +<br/>Outbox Event Router SMT"| K1{"Kafka<br/>kb.change.events"}
    K1 --> EMB["嵌入 Worker<br/>（消费组）<br/>deleted → 删向量<br/>changed → 重嵌入"]
    EMB --> VDB[("向量库<br/>Milvus/PgVector")]
    EMB -.->|"幂等：docId + contentHash<br/>hash 未变跳过重嵌入（省成本）"| K1

    style SRC fill:#c8e6c9
    style K1 fill:#e1bee7
```

设计细节四条：

1. **去重键下推**：事件带 `contentHash`，Worker 比对"当前向量库该 docId 的 hash"——内容没变就不调 embedding（embedding 是真实成本，[教程 10-React前端与AgenticUI/03-Agentic-UI设计] 的口径里要算）。
2. **删除传播**：业务删除 → CDC tombstone → Worker 删向量——**向量库与业务库最终一致的完整生命周期**（含 GDPR 删除权，[教程 10-React前端与AgenticUI/01-React状态管理 §6]）。
3. **顺序按 docId 分区**（key=docId）：同一文档的变更有序，避免旧版覆盖新版。
4. **工具注册表同理**：MCP 工具元数据变更 → CDC → 网关缓存失效事件——同一模式复用于"配置变更的实时分发"（[教程 11-企业级架构主干/00-管控分离架构] 数据面缓存一致性的一条实现路径）。

## 4. Schema Registry：事件契约的治理

事件结构演化是事件驱动平台的长期税。Schema Registry 的解法：**生产端注册 schema → 消费端拉取校验 → 兼容性策略拦截破坏性变更**。

- **线格式**：Avro/Protobuf 消息头 5 字节（magic + 4 字节 schema id），payload 不内嵌结构——加字段不再需要"重新发布所有消费者"。
- **Subject 命名策略**：默认 `TopicNameStrategy`（`topic-value` 一个 subject）；事件种类多时用 `RecordNameStrategy`（每事件类型一个 subject）——Agent 事件体系（TaskCreated/ToolExecuted/...）选后者。
- **兼容级别**：`BACKWARD`（新 schema 能读旧数据：可加带默认值的字段、可删字段）最常用；`FORWARD/FULL` 更严格；**TRANSITIVE** 校验对全部历史版本。平台立场：**BACKWARD_TRANSITIVE** 起步。
- **字段演化纪律**（不依赖注册中心的版本号兜底）：只加不删、新字段带默认、不改字段语义——与 [教程 11-企业级架构主干/02-事件驱动Agent架构 §2.2] 事件结构的 `version` 字段配合使用。

实现选型：Confluent Schema Registry（事实标准）或 Apicurio（开源、无 Confluent 依赖）。**JSON 事件也应注册**（JSON Schema 同样可校验），注册中心的价值是流程治理而不只是二进制编码。

### 深水：Registry 的真正价值——把结构事故从运行时挪到写入时

§4 开头说注册中心的价值"是流程治理而不只是二进制编码"，展开就是**失败时机的位移**：没有它，契约是口头约定——JSON schemaless 模式下（§1 坑二）第一条破坏性变更在**消费者的生产日志**里被发现，而此时生产端可能已经写了几百万条坏数据；有了它，schema 在注册/写入时就被兼容策略拦截，破坏性变更死在**生产端写入前**，消费端无感。再往前一步是把注册动作挂进 CI/CD——schema 兼容检查成为构建门槛，契约从"纪律"变成"闸门"。Avro 线格式省下的那点字节只是甜头，**拦截时点前移**才是本体；这也是 §7 误区 4"设 NONE 等于白买"的机制解释。

> 自查：同样是"字段类型改错了"这个事故，没有 Registry 与有 Registry 两种世界里，它分别第一个在哪儿被看见？

## 5. MirrorMaker 2：跨集群复制

MM2 是 Connect 框架上的内置应用，做**集群间主题复制**：

| 拓扑 | 用途 | Agent 场景 |
|------|------|-----------|
| active → passive | 灾备（DR） | 主区域 Agent 平台 → 备区域热备，故障时 RPO≈0、RTO=切换时间 |
| active ↔ active | 双活 | 跨区域事件的就近读写（注意：**双向复制必须配防环**——MM2 用 replication flag 标记已复制记录） |

三条机制级认知：复制也是普通生产消费（MM2 = source connector + 内部消费组），复制延迟就看那个消费组的 lag；**位移翻译**（checkpoint 连接器）把源集群消费位移映射到目标集群——DR 切换后消费组能从"等价位置"继续；topic/config/ACL 同步策略按前缀白名单控制，**不要无脑 `.*`**（内部主题与心跳主题要排除）。

**与"多区域数据驻留"的关系**（[项目 07-跨国多租户SaaS-Agent平台]）：驻留要求事件**不出域**时，MM2 反而是禁用项——按租户分区数据面、每区域独立集群 + 显式跨境同步策略，才是合规正解。

## 6. 适用场景与不适用场景

### 适用场景

- 知识库/工具注册表与业务库的最终一致同步（CDC + 幂等 Worker）
- 审计/遥测事件入数仓或 ES（Sink 连接器，省自写消费者）
- 事件契约治理（Schema Registry 强制兼容）
- DR/多区域（MM2 或分区域自治）

### 不适用场景

- 单向一次性搬迁（脚本 + `kafka-console-producer` 更直接）
- 强同步语义（CDC 是异步最终一致；要求读写同步走业务库本体）
- 复杂 per-message 业务逻辑（那是普通消费者/Streams 的职责——Connect 的 SMT 只做轻量变换）
- 无治理意愿的 JSON 自由演化（Schema Registry 半途引入的改造税很重，要么早要么明确不启用）

## 7. 常见误区与反模式

1. **用双写代替 CDC**——一致性无解（[教程 07-Kafka事件骨干/03-投递语义与事务 §6]），见 Outbox。
2. **CDC 直接连接业务库主实例**——逻辑解码/位点读取有开销，接**副本实例**并给独立账号最小权限。
3. **SMT 里写业务逻辑**——Connect 集群变成隐形的业务服务，无法测试无法治理；SMT 只做格式变换。
4. **兼容性策略设 NONE 还装作有治理**——注册中心的价值全在策略执行；NONE 等于付费买了序列化器。
5. **MM2 复制一切**——内部主题与跨域敏感审计一起复制，事故+合规双输；按前缀白名单收口。

## 8. 总结

Connect/Debezium/Schema Registry/MM2 四件套把 Kafka 从"消息管道"升级为"数据平台"：CDC 给了事件驱动**可靠的数据正源**（Outbox 的实现通道），Agent 平台用它打通知识库→向量库的自动同步；注册中心把事件契约从口头约定变成 CI 级强制；MM2 承载 DR 与多区域。下一篇转向运维面——部署拓扑、安全（SASL/ACL/配额）、监控与故障处置：[教程 07-Kafka事件骨干/08-运维监控与安全]。

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. Connect 四件套（Connector/Task/Converter/SMT）各管什么？Task 的并行分片在 source 与 sink 两侧分别怎么切？（§1）
2. 轮询、双写、日志 CDC 三方案各自的致命缺陷是什么？CDC 的 tombstone 解决了哪类事件的传播？（§2）
3. 知识库同步方案里 `contentHash` 比对省下的是什么成本？删除传播从业务库到向量库走的是哪条链？（§3）
4. `BACKWARD` 兼容允许什么、拦截什么？平台立场建议的起步级别是哪个？（§4）
5. MM2 的位移翻译（checkpoint）解决什么问题？数据驻留要求下为什么反而禁用 MM2？（§5）
6. Connect 的 source 与 sink 位移各在什么时机推进？为什么默认语义是 at-least-once？（§1 坑一）
7. tasks.max=16、订阅 4 个各 3 分区的主题，实际几个 sink 任务在干活？Debezium 加大 tasks.max 能并行吗？（§1 坑三）
8. "破坏性 schema 变更"在无 Registry 与有 Registry 两种世界里，分别第一个在哪儿被看见？（§4 深水）

**外部来源**：[Debezium Documentation](https://debezium.io/documentation/) · [Kafka Connect Guide](https://kafka.apache.org/documentation/#connect) · [Confluent Schema Registry 兼容性](https://docs.confluent.io/platform/current/schema-registry/avro.html) · [MirrorMaker 2](https://kafka.apache.org/documentation/#georeplication)
