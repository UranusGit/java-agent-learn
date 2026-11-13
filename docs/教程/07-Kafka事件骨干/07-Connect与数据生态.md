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

**规格参考**——这张表回答"上面说的 REST 管理面到底有哪些端点、各自干什么"。Connect 运行时（REST 端点所在，connect-runtime）**本地 Maven 仓库无 jar**，下表**未 javap 实证**，以 [Kafka 官方 Connect 文档](https://kafka.apache.org/documentation/#connect_rest) 为准，部署后可用 `GET /` 自描述端点核对。**实证状态更新（2026-11-12）**：`connect-api` 4.2.1 与 `connect-transforms` 4.2.1 已入库（`mvn dependency:get`）——连接器**框架类**（Connector/SourceTask/SinkTask/SourceRecord/SinkRecord/Transformation 及内置 SMT 全清单）的真实签名已 javap 实证，见 §6 场景层的规格表；本表 REST 端点属运行时，仍以官方文档口径为准：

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

> **实证状态**：Connect 运行时不在本地 Maven 仓库，上述端点与配置键**未 javap 实证**，以 [官方 Connect 文档](https://kafka.apache.org/documentation/#connect_rest) 为准（connect-api / connect-transforms 4.2.1 已于 2026-11-12 入库，框架类已 javap——见 §6 场景层规格表）。

### 新手三坑（官方口径证据）

引文均为 Kafka 4.1 官方文档原文（附中文转译）。Connect 运行时本地 Maven 仓库无 jar、REST 口径未 javap（connect-api 4.2.1 已入库、框架类已 javap——见 §6 场景层），口径与 §1 上文实证状态一致；涉及 Confluent/Debezium 文档的业界口径处均已显式归因。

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

§4 开头说注册中心的价值"是流程治理而不只是二进制编码"，展开就是**失败时机的位移**：没有它，契约是口头约定——JSON schemaless 模式下（§1 坑二）第一条破坏性变更在**消费者的生产日志**里被发现，而此时生产端可能已经写了几百万条坏数据；有了它，schema 在注册/写入时就被兼容策略拦截，破坏性变更死在**生产端写入前**，消费端无感。再往前一步是把注册动作挂进 CI/CD——schema 兼容检查成为构建门槛，契约从"纪律"变成"闸门"。Avro 线格式省下的那点字节只是甜头，**拦截时点前移**才是本体；这也是 §8 误区 4"设 NONE 等于白买"的机制解释。

> 自查：同样是"字段类型改错了"这个事故，没有 Registry 与有 Registry 两种世界里，它分别第一个在哪儿被看见？

## 5. MirrorMaker 2：跨集群复制

MM2 是 Connect 框架上的内置应用，做**集群间主题复制**：

| 拓扑 | 用途 | Agent 场景 |
|------|------|-----------|
| active → passive | 灾备（DR） | 主区域 Agent 平台 → 备区域热备，故障时 RPO≈0、RTO=切换时间 |
| active ↔ active | 双活 | 跨区域事件的就近读写（注意：**双向复制必须配防环**——MM2 用 replication flag 标记已复制记录） |

三条机制级认知：复制也是普通生产消费（MM2 = source connector + 内部消费组），复制延迟就看那个消费组的 lag；**位移翻译**（checkpoint 连接器）把源集群消费位移映射到目标集群——DR 切换后消费组能从"等价位置"继续；topic/config/ACL 同步策略按前缀白名单控制，**不要无脑 `.*`**（内部主题与心跳主题要排除）。

**与"多区域数据驻留"的关系**（[项目 07-跨国多租户SaaS-Agent平台]）：驻留要求事件**不出域**时，MM2 反而是禁用项——按租户分区数据面、每区域独立集群 + 显式跨境同步策略，才是合规正解。

## 6. 企业级应用场景

> **本节做什么**：正文回答了"数据怎么进出 Kafka 这张数据平台"——Connect 框架、Debezium CDC、Schema Registry、MirrorMaker 2；本节回答"真实企业里谁在为这件事买单、卡在哪、靠本篇哪个技术点接住"。每个重点场景配一个自包含基础 demo（全部在本机真实 broker 上实跑取证），读完你应该能对任何一条"系统 A 的数据要进系统 B"的需求脱口说出"它该走四座次里的哪一座、变换放哪一层、契约演化怎么兜底"。

> **demo 前置与降级口径（先讲清楚，免得照抄时找不到组件）**：本节 demo 直连本地 Kafka broker——`localhost:9092`（Docker 单节点 KRaft：容器名 `kafka`，镜像 `confluentinc/cp-kafka:7.7.1`，无 SASL）。但**本环境的 Connect 集群、Debezium、Schema Registry、MM2 均未部署**——所以六个场景全部走「**Java 层等价语义演示**」：用 kafka-clients 在请求线程里跑出与框架相同的语义骨架（source 的 poll→produce、sink 的写完才推进账本、SMT 的单条变换、header 版本分发、复制的转发+防环+位移翻译），涉及组件框架概念处标「**概念演示**」。下面所有 curl、控制台与命令行输出都是在这台 broker 上实跑取证的原文；offset/时间戳类动态值标注「以实测为准」。

### 6.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI Agent 平台·RAG 知识库同步 | 业务库（商品/文档/工单知识）变更自动重嵌入向量库 | 全量重嵌入是真金白银的 embedding 成本；删除传播靠人肉必漏 | CDC + contentHash 幂等 Worker（§3）；本节场景一 + 场景六 |
| AI Agent 平台·工具注册表缓存失效 | MCP 工具元数据变更实时分发给网关 | 网关缓存 stale：工具下线了模型还能看到 | 同一 CDC 模式复用（§3 设计要点 4）；本节场景一的包络形态 |
| 电商·商品库→搜索索引 | 商品增删改实时进 ES | 双写不一致、轮询压垮业务库 | CDC 事件流 + sink 托管管道（§1/§2）；本节场景二 |
| 内容平台·审核事件归档数仓 | 审计/遥测事件批量落湖落仓 | 自写消费者的位移/并行/恢复三件全自扛 | §1 深水四座次"托管管道"判定（本节场景二） |
| 金融·数据出域合规 | 内部明细给第三方/监管报送 | 证件号/薪资等敏感字段不许出域 | SMT 单条变换（§1 坑二的"贴标机"分界）；本节场景三 |
| 医疗·跨院区科研库同步 | 病历同步做科研分析 | PHI（受保护健康信息）最小化硬要求 | SMT MaskField 脱敏链（本节场景三） |
| SaaS/平台工程·事件契约演化 | 事件加字段、发新版本 | schemaless JSON 没有任何拦截，破坏性变更炸在生产日志里 | §4 Registry 兼容级别 + header 版本分发兜底；本节场景四 |
| 跨国企业·DR 灾备 | 主区域 Agent 平台→备区域热备 | RPO 靠复制、切换后消费组从哪继续 | MM2 active→passive + 位移翻译（§5）；本节场景五 |
| 双活多区域·就近读写 | 两地集群互为备份、就近读写 | 双向复制乒乓回环，事件无限增殖 | MM2 replication flag 防环（§5）；本节场景五防环段 |
| 政务/驻留合规·数据不出域 | 事件不许跨境/出域 | 这时 MM2 反而是禁用项 | §5 驻留段：分区域自治 + 显式跨境策略 |
| 物联网/IoT·设备影子同步 | 设备注销后云端影子必须消失 | 轮询同步打不出"删除" | CDC tombstone 删除传播（§2）；本节场景一 |
| 银行·核心账务→数据平台 T+0 | 账务变更喂风控/实时报表 | 双写一致性无解（[教程 07-Kafka事件骨干/03-投递语义与事务 §6]） | 日志 CDC（§2 对比表）+ Outbox |
| 游戏·玩家档案→推荐特征库 | 档案变更增量喂特征库 | 全量重算贵、乱序覆盖新档 | 按主键分区的增量管道（§2 要点 3）；本节场景六链路 |
| 物流·WMS→TMS 联动 | 库存变更实时调整运输计划 | 两套系统最终一致 + 各自要幂等 | CDC + sink + 幂等消费（本节场景一/二组合） |

> **共同判据一眼看穿**：上表全部落点共享同一条决策链——**先问"搬运的恢复语义归谁管"**（§1 深水四座次的第一问）：持续性 + 轻变换 → Connect 托管管道；每条都要业务判断 → 自写消费者（场景二/六就是它的骨架）；数据出域前动一动 → SMT 变换链（场景三）；契约变化谁先看见 → Registry 把拦截前移到写入时（§4 深水）；跨集群复制永远带防环审视 + 数据驻留审视（场景五、§5 末段）。

### 6.2 重点场景 × 基础 demo：照抄就能跑

六个场景覆盖本篇全部主技术点——每个场景配一个**基础 demo**：一个 controller + 几条 curl，全部跑在同一个最小工程上。demo 是**自包含**的：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test64`、启动类 `ApplicationTest64`、路由前缀 `/test64/**`、profile 名与配置文件名 `application-test64.yaml` 逐字一致；工程号本身可以换（本篇 = **test64**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

两行规格（支撑知识点，铁律 0 javap 实证）：

- **demo 为什么选 MVC 容器**：kafka-clients 的 `KafkaProducer`/`KafkaConsumer`/`AdminClient` 都是**阻塞式** API——demo 把"一轮消费"折叠进请求线程里跑，所以选 Tomcat（spring-boot-starter-web）让阻塞落在请求线程上；若你的工程是 WebFlux，这些调用要包 `Mono.fromCallable(...).subscribeOn(boundedElastic)`（→ [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §8.1]）。spring-kafka 的封装形态在 [教程 07-Kafka事件骨干/09-Spring集成与Agent事件驱动落地 §2-3]。
- **ObjectMapper 来自 Jackson 3**：Boot 4.1 的 JSON 默认栈是 Jackson 3.1.4（BOM 托管），包名从 Jackson 2 的 `com.fasterxml.jackson.databind` 迁到 **`tools.jackson.databind`**——import 写错包名编译不过；且 Jackson 3 的 `JacksonException` 是 **RuntimeException**（非受检，javap 实证），方法签名不再 `throws JsonProcessingException`。

**场景层用到的 Connect 框架 API 规格（connect-api 4.2.1，2026-11-12 `mvn dependency:get` 后 javap 实证）**——§1 讲框架概念时这些类"无 jar 未实证"；现在框架 API 本体已入库，demo 的等价语义以这张表为对照：

| 类（全在 `org.apache.kafka.connect` 包） | 关键成员（javap 真实签名摘要） | 在框架里的角色 |
|---|---|---|
| `connector.Connector`（抽象类） | `start(Map<String,String>)` / `stop()` / `taskClass()` / `taskConfigs(int)` / `config()` | 声明"怎么连"并把作业切成 Task 配置 |
| `source.SourceConnector` | `exactlyOnceSupport(Map)` / `canDefineTransactionBoundaries(Map)` | source 侧精确一次能力声明（KIP-618 配套） |
| `source.SourceTask` | `List<SourceRecord> poll() throws InterruptedException` / `commit()` / `commitRecord(SourceRecord, RecordMetadata)` | 只管拉数据；**produce 由框架代管**（§6.2 场景一等价物） |
| `sink.SinkTask` | `void put(Collection<SinkRecord>)` / `void flush(Map<TopicPartition, OffsetAndMetadata>)` / `preCommit(Map)` | 框架喂消息、任务写下游；**flush 后位移才提交**（场景二等价物） |
| `source.SourceRecord` | `sourcePartition()` / `sourceOffset()` / `newRecord(...)` | 源头坐标——位移账本的 key/value |
| `sink.SinkRecord` | `kafkaOffset()` / `originalTopic()` / `originalKafkaPartition()` | 已落到 Kafka 的坐标 |
| `transforms.Transformation<R extends ConnectRecord<R>>` | `R apply(R)` + `ConfigDef config()` + `close()` | SMT 接口：单条消息进、单条消息出（场景三等价物） |

**工程依赖（需在 pom.xml 中添加**——本仓 pom 未声明 Kafka 相关依赖；版本由 Boot 4.1.0 BOM 托管，`mvn dependency:tree` 实证解析为 spring-kafka 4.1.0 / kafka-clients 4.2.1）：

```xml
<!-- HTTP 出口：Kafka 客户端是阻塞 API，用 MVC（Tomcat）让阻塞落在请求线程上 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
</dependency>
<!-- 版本由 Boot 4.1.0 BOM 托管：spring-kafka 4.1.0 / kafka-clients 4.2.1 -->
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
</dependency>
<!-- Boot 4 起自动配置按模块拆分：Kafka 自动装配（KafkaAutoConfiguration）在这里 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-kafka</artifactId>
</dependency>
```

demo 骨架目录树（六个场景共用这一个工程，骨架在下文建好，场景里只加 controller）：

```text
src/main/java/test/test64/
├── ApplicationTest64.java              # 启动类：挂 profile test64（下文给出全文）
├── support/
│   ├── DemoTopics.java                 # 主题名常量：test64- 前缀集中一处（下文给出全文）
│   ├── KafkaSupport.java               # 生产者/消费者配置卡（下文给出全文）
│   └── TopicInitializer.java           # 启动即显式建全部主题（下文给出全文）
└── controller/
    ├── CdcSourceController.java        # 场景一：CDC source 等价 + 包络 + tombstone（场景一全文）
    ├── SinkWorkerController.java       # 场景二：sink 等价，写完才推进账本（场景二全文）
    ├── SmtTransformController.java     # 场景三：SMT 单条变换链（场景三全文）
    ├── ContractHeaderController.java   # 场景四：header 版本分发（场景四全文）
    ├── MirrorDemoController.java       # 场景五：MM2 转发/防环/位移翻译（场景五全文）
    └── PipelineController.java         # 场景六：知识库同步全链（场景六全文）
src/main/resources/
└── application-test64.yaml             # profile 配置（下文给出全文）
```

启动类全文：

```java
// test/test64/ApplicationTest64.java —— profile 与配置文件名逐字自洽
package test.test64;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 07 夹 07 篇·企业级场景基础 demo（Connect 与数据生态）
 * 场景一 CDC source 等价 / 场景二 sink 等价 / 场景三 SMT 等价 / 场景四 契约 header 版本演进
 * 场景五 MM2 等价 / 场景六 知识库同步全链
 */
@SpringBootApplication
public class ApplicationTest64 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest64.class);
        application.setAdditionalProfiles("test64");   // 挂上 application-test64.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test64.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 Web + Kafka 就能启动；Kafka 自动装配刻意**不在**排除清单里——本 demo 就运行在 Kafka 之上）：

```yaml
server:
  port: 8081
spring:
  kafka:
    bootstrap-servers: localhost:9092   # 本地 Docker 单节点 KRaft broker（场景层直接用 kafka-clients 原生 API，此键供自动装配的 KafkaTemplate 对齐同一 broker）
  autoconfigure:
    exclude:
      # Kafka 自动装配刻意不在排除清单里——本 demo 就运行在 Kafka 之上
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

主题名常量 `support/DemoTopics.java`（全文；`test64-` 前缀避免与 broker 上其他主题串线，清理 demo 痕迹时按前缀 `kafka-topics --delete` 即可）：

```java
// test/test64/support/DemoTopics.java —— 新文件，照抄即用
package test.test64.support;

import java.util.List;

/**
 * demo 全部主题名集中一处：test64- 前缀避免与 broker 上其他主题串线，
 * 也让清理 demo 痕迹变成一条 kafka-topics --delete 命令的事
 */
public final class DemoTopics {
    private DemoTopics() {
    }

    public static final String CDC = "test64-cdc-documents";        // 场景一：CDC 变更事件流出（压实主题）
    public static final String SINK_SOURCE = "test64-audit-raw";    // 场景二：待写入"外部系统"的审计事件
    public static final String SMT_OUT = "test64-smt-out";          // 场景三：变换后的出域数据
    public static final String CONTRACT = "test64-contract";        // 场景四：契约 v1/v2 共存的事件主题
    public static final String MM2_PRIMARY = "test64-mm2-primary";  // 场景五："主集群"主题
    public static final String MM2_REPLICA = "test64-mm2-replica";  // 场景五："备集群"主题
    public static final String PIPELINE = "test64-pipeline";        // 场景六：知识库同步管道决策留痕

    /** 全部业务主题；启动时由 TopicInitializer 显式创建 */
    public static List<String> all() {
        return List.of(CDC, SINK_SOURCE, SMT_OUT, CONTRACT, MM2_PRIMARY, MM2_REPLICA, PIPELINE);
    }
}
```

配置卡 `support/KafkaSupport.java`（全文）：

```java
// test/test64/support/KafkaSupport.java —— 新文件，照抄即用
package test.test64.support;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.util.HashMap;
import java.util.Map;

/**
 * 两张配置卡：生产者/消费者各一份骨架，场景里按需覆盖个别键。
 * 用 ProducerConfig/ConsumerConfig 常量而非裸字符串——键名写错编译期就暴露
 */
public final class KafkaSupport {
    private KafkaSupport() {
    }

    /** 本地单节点 KRaft broker（Docker 容器 kafka，无 SASL） */
    public static final String BOOTSTRAP = "localhost:9092";

    /** 普通生产者骨架（String 键值——demo 的负载是 ObjectMapper 序列化出的 JSON 字符串） */
    public static Map<String, Object> producerProps() {
        Map<String, Object> m = new HashMap<>();
        m.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP);
        // 序列化器只认 String——场景里 payload 一律先经 ObjectMapper 序列化成 JSON 字符串再进来
        m.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        m.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        // 不在这里配 acks/幂等键——那是 03 篇（投递语义）的场景主线，本篇 demo 的主角是"搬运与治理"
        return m;
    }

    /** 消费者骨架：手动提交位移（Connect sink 语义 = "写完才推进账本"，自动提交会把这两步解耦出事故） */
    public static Map<String, Object> consumerProps(String groupId) {
        Map<String, Object> m = new HashMap<>();
        m.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP);
        m.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        m.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        m.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        m.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        m.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");   // 无位移记录时从头读：读取端要看到全量历史
        return m;
    }
}
```

建主题 `support/TopicInitializer.java`（全文）——注意 CDC 与 PIPELINE 两个主题**带压实**创建：§2 要点 3 的 changelog 语义（每个 key 只留最新值、tombstone 删除靠压实兑现）建立在 `cleanup.policy=compact` 之上，demo 把它做成启动动作而不是靠人记：

```java
// test/test64/support/TopicInitializer.java —— 新文件，照抄即用
package test.test64.support;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.common.errors.TopicExistsException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;

/**
 * 启动即显式建主题：全部单分区单副本（本机单节点 broker，副本数物理上限就是 1）。
 * 显式创建而不是指望 broker 的自动建主题兜底——demo 的七个主题各有角色，
 * 其中 CDC 与 PIPELINE 是压实主题的候选（删除传播/changelog 语义都建立在压实之上）
 */
@Component
public class TopicInitializer implements ApplicationRunner {

    @Override
    public void run(ApplicationArguments args) throws Exception {
        try (AdminClient admin = AdminClient.create(
                Map.of(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, KafkaSupport.BOOTSTRAP))) {
            for (String name : DemoTopics.all()) {
                // CDC 与 PIPELINE 是 changelog 型主题：带压实（每个 key 只留最新值、
                // tombstone 删除靠压实兑现——正文 §2 要点 3）；其余主题普通删除策略即可
                boolean compact = DemoTopics.CDC.equals(name) || DemoTopics.PIPELINE.equals(name);
                create(admin, compact
                        ? new NewTopic(name, 1, (short) 1).configs(Map.of("cleanup.policy", "compact"))
                        : new NewTopic(name, 1, (short) 1));
            }
        }
    }

    /**
     * 建单主题并等它就绪。用 all().get() 同步等——后续场景第一次 produce 时主题必须已存在，
     * 否则就退化成"指望 broker 自动建主题兜底"，分区数/压实配置全脱手
     */
    private void create(AdminClient admin, NewTopic topic) throws InterruptedException, ExecutionException {
        try {
            admin.createTopics(List.of(topic)).all().get();   // 等建主题完成再继续
            // 注意 configs() 未设置时返回 null 而非空 Map——判空要带 null
            Map<String, String> cfgs = topic.configs();
            System.out.println("[test64] 主题已创建: " + topic.name()
                    + (cfgs == null || cfgs.isEmpty() ? "" : " " + cfgs));
        } catch (ExecutionException e) {
            // 幂等重启：demo 反复起停时"已存在"不是错误——只跳过、不打断启动
            if (e.getCause() instanceof TopicExistsException) {
                System.out.println("[test64] 主题已存在，跳过: " + topic.name());
            } else {
                throw e;
            }
        }
    }
}
```

✅ **跑一下**（起 `ApplicationTest64`，控制台见 `Tomcat started on port 8081` 与下面 7 行主题日志即成功；第二次启动全部显示"已存在，跳过"属正常）：

```
[test64] 主题已创建: test64-cdc-documents {cleanup.policy=compact}
[test64] 主题已创建: test64-audit-raw
[test64] 主题已创建: test64-smt-out
[test64] 主题已创建: test64-contract
[test64] 主题已创建: test64-mm2-primary
[test64] 主题已创建: test64-mm2-replica
[test64] 主题已创建: test64-pipeline {cleanup.policy=compact}
```

（实测注记：压实配置在启动日志里直接可见；想从 broker 侧复核，`docker exec kafka kafka-topics --bootstrap-server localhost:9092 --describe --topic test64-cdc-documents` 的 Configs 列同显示 `cleanup.policy=compact`。）

**场景一：知识库/数仓的 CDC 上游——source-connector 等价语义演示（Debezium 包络 + 快照 + tombstone）**

- **业务现场**：任何"业务库变更要可靠变成事件"的上游——知识库同步（§3）、搜索索引、数仓 T+0、设备影子。它们的共同起点是一条 **CDC 事件流**。
- **痛点**：双写一致性无解（§2 对比表）；轮询打不出删除、压垮业务库；而 Debezium/Connect 在本环境没部署，"想先摸清 CDC 的事件形态再决定要不要上组件"没有抓手。
- **落点**：source-connector 的语义骨架 = **轮询变更日志 → 逐条 produce**。demo 用内存"业务表 + WAL"等价物把它跑出来；事件包络 `{op, before, after, source}` 与 §2 的 Debezium 结构一字对齐，`op=c/u/d/r`、`source.lsn` 位点、tombstone 一个不少。
- **设计要点**：key=docId（主键分区）——同一行的变更在分区内天然有序（§2 要点 3）；poll 一轮把日志搬空 = "位移推进到最新"的简化形态，真实 Connect 由框架定期把 sourceOffset 提交进 `__connect-offsets`（§1 坑一：定期提交 → 崩溃重放有一小段重复）。

```java
// test/test64/controller/CdcSourceController.java —— 新文件，照抄即用
package test.test64.controller;

import tools.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test64.support.DemoTopics;
import test.test64.support.KafkaSupport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * 场景一：CDC source-connector 的 Java 层等价语义演示（kafka-clients 实跑，无需部署 Connect/Debezium）。
 * 对应关系（正文 §1/§2）：
 *   内存"业务表" table    ←→ Debezium 背后的业务库 documents 表
 *   变更日志 wal          ←→ 数据库的 WAL/binlog（先落日志、连接器读日志，不碰业务表）
 *   /cdc/poll 拉日志→发主题 ←→ SourceTask.poll()（connect-api 4.2.1 真实签名：
 *       List&lt;SourceRecord&gt; poll() throws InterruptedException——连接器只管拉，produce 由框架代管）
 *   自增 seq              ←→ sourceOffset（日志位点——"读到了哪"，重启从这里续读）
 *   key=docId             ←→ 按主键分区：同一行的变更在分区内天然有序（正文 §2 要点 3）
 */
@RestController
@RequestMapping("/test64/cdc")
public class CdcSourceController {

    /** 业务"表"：docId → 行数据；TreeMap 让 GET 出来按 docId 有序 */
    private final Map<String, Map<String, Object>> table = new TreeMap<>();
    /** 变更"日志"：connector 要轮询的 WAL 等价物——每次变更按发生顺序追加进这里 */
    private final List<Map<String, Object>> wal = new ArrayList<>();
    /** 变更序列号：等价于 CDC 的 sourceOffset/lsn——"读日志读到了哪"的账本坐标 */
    private long seq = 0;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 模拟业务写库：UPSERT（首次 c 新增 / 已存在 u 更新）。
     * 真实系统里这一步是一条 INSERT/UPDATE SQL，变更被记进 binlog；demo 显式追加进 wal
     */
    @PostMapping("/upsert")
    public synchronized Map<String, Object> upsert(@RequestParam String docId,
                                                   @RequestParam String title,
                                                   @RequestParam String email) {
        Map<String, Object> before = table.get(docId);
        String op = before == null ? "c" : "u";   // Debezium 的 op：c=create，u=update
        table.put(docId, row(title, email));
        appendWal(op, before, table.get(docId), docId);
        return Map.of("op", op, "docId", docId,
                "当前表行数", table.size(), "日志待 poll 条数", wal.size());
    }

    /**
     * 模拟业务删库：DELETE。轮询查询打不出删除（正文 §2 对比表），日志 CDC 能——
     * 这里除了 d 事件再补一条 tombstone（value=null），压实主题靠它把 key 的旧值删干净
     */
    @PostMapping("/delete")
    public synchronized Map<String, Object> delete(@RequestParam String docId) {
        Map<String, Object> before = table.remove(docId);
        if (before == null) {
            return Map.of("error", "docId 不存在：" + docId);
        }
        appendWal("d", before, null, docId);
        appendWal("tombstone", null, null, docId);   // 压实主题删除标记：key 在、value=null
        return Map.of("op", "d+tombstone", "docId", docId,
                "当前表行数", table.size(), "日志待 poll 条数", wal.size());
    }

    /**
     * 快照（snapshot.mode=initial 的等价）：把当前全表读成 r 事件追加进日志。
     * 真实 Debezium 首次启动先一致性快照再追日志；demo 里"先 snapshot 再 upsert 再 poll"
     * 就能看到 r 与 c/u 同框
     */
    @PostMapping("/snapshot")
    public synchronized Map<String, Object> snapshot() {
        for (Map.Entry<String, Map<String, Object>> e : table.entrySet()) {
            appendWal("r", null, e.getValue(), e.getKey());   // r=snapshot read
        }
        return Map.of("op", "r×" + table.size(),
                "当前表行数", table.size(), "日志待 poll 条数", wal.size());
    }

    /**
     * connector 的"一轮 poll"：把 wal 里积累的变更逐条 produce 进主题。
     * 这就是 SourceTask.poll() 的等价动作——真实 Connect 里框架还会替你把 sourceOffset
     * 定期提交进 __connect-offsets（正文 §1 坑一：定期提交 → 崩溃重放有一小段重复）
     */
    @PostMapping("/poll")
    public List<String> poll() throws Exception {
        List<String> report = new ArrayList<>();
        List<Map<String, Object>> batch;
        synchronized (this) {
            batch = new ArrayList<>(wal);
            wal.clear();   // 读走即清——等价于"位移推进到最新"（demo 简化：一轮全拉完）
        }
        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            for (Map<String, Object> event : batch) {
                // docId 在包络的 source.pk 里（与真实 Debezium 的 key 由主键列而来一致）
                String docId = String.valueOf(((Map<?, ?>) event.get("source")).get("pk"));
                boolean tombstone = "tombstone".equals(event.get("op"));
                // tombstone：key 在、value=null——kafka 日志压实靠它删旧值（正文 §2 要点 3 changelog 语义）
                ProducerRecord<String, String> rec = new ProducerRecord<>(DemoTopics.CDC, docId,
                        tombstone ? null : mapper.writeValueAsString(event));
                RecordMetadata md = producer.send(rec).get(5, TimeUnit.SECONDS);
                report.add(docId + " op=" + event.get("op")
                        + " → " + md.topic() + "-分区" + md.partition() + "@offset" + md.offset());
            }
        }
        if (report.isEmpty()) {
            report.add("本轮无变更（wal 为空——先 upsert/delete/snapshot 攒点变更）");
        }
        return report;
    }

    /** 看一眼"业务库"当前状态（表 + 待 poll 日志 + 位点） */
    @GetMapping("/table")
    public synchronized Map<String, Object> table() {
        return Map.of("表", table, "日志待 poll 条数", wal.size(), "序列号 seq", seq);
    }

    /* ---------- 内部：把一次变更按 Debezium 包络 {op, before, after, source} 记进日志 ---------- */

    private Map<String, Object> row(String title, String email) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("email", email);
        return m;
    }

    /**
     * 追加一条变更进日志。envelope 结构对照正文 §2：op（c/u/d/r）+ before + after + source（位点）。
     * 这就是 Debezium 事件包络的 Java 形态（概念演示——真实 Debezium 的 source 里还有 lsn/xid/ts_ms 等字段）
     */
    private void appendWal(String op, Map<String, Object> before, Map<String, Object> after, String docId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("table", "documents");   // sourcePartition 等价：哪张表
        source.put("pk", docId);            // 主键
        source.put("lsn", ++seq);           // sourceOffset 等价：日志位点（demo 用自增序列号）
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("op", op);
        event.put("before", before);        // 变更前整行（d 事件全靠它才知道删的是什么）
        event.put("after", after);          // 变更后整行（tombstone 为 null）
        event.put("source", source);
        wal.add(event);
    }
}
```

✅ **跑一下**：两笔 upsert（第二笔是同 key 的 u）+ 一笔删库，然后 poll 一轮：

```bash
curl -G -X POST "http://localhost:8081/test64/cdc/upsert" --data-urlencode "docId=kb-1001" --data-urlencode "title=退款政策V1" --data-urlencode "email=alice@corp.com"
curl -G -X POST "http://localhost:8081/test64/cdc/upsert" --data-urlencode "docId=kb-1001" --data-urlencode "title=退款政策V2" --data-urlencode "email=alice@corp.com"
curl -G -X POST "http://localhost:8081/test64/cdc/upsert" --data-urlencode "docId=kb-1002" --data-urlencode "title=运费说明" --data-urlencode "email=bob@corp.com"
curl -G -X POST "http://localhost:8081/test64/cdc/delete" --data-urlencode "docId=kb-1002"
curl -X POST http://localhost:8081/test64/cdc/poll
```

前两笔 upsert 与删库的预期输出（op 由"key 是否已存在"自动判定；中文参数走 `--data-urlencode`，裸中文 query 会被 Tomcat 400 拒收）：

```
{"日志待 poll 条数":1,"docId":"kb-1001","当前表行数":1,"op":"c"}
{"日志待 poll 条数":2,"docId":"kb-1001","当前表行数":1,"op":"u"}
{"日志待 poll 条数":3,"docId":"kb-1002","当前表行数":2,"op":"c"}
{"日志待 poll 条数":5,"docId":"kb-1002","当前表行数":1,"op":"d+tombstone"}
```

poll 的预期输出（一条 delete 产生 **d + tombstone 两条**记录；offset 是全新主题上的值，以实测为准）：

```
["kb-1001 op=c → test64-cdc-documents-分区0@offset0","kb-1001 op=u → test64-cdc-documents-分区0@offset1","kb-1002 op=c → test64-cdc-documents-分区0@offset2","kb-1002 op=d → test64-cdc-documents-分区0@offset3","kb-1002 op=tombstone → test64-cdc-documents-分区0@offset4"]
```

命令行出口——消费主题看包络原文（`print.key=true` 让 key 显示在行首；最后那行 `kb-1002` 后面**没有值**就是 tombstone）：

```bash
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test64-cdc-documents --from-beginning --timeout-ms 8000 --property print.key=true
```

预期输出（包络逐字段对照 §2：op / before / after / source；lsn 就是 demo 的自增序列号）：

```
kb-1001	{"op":"c","before":null,"after":{"title":"退款政策V1","email":"alice@corp.com"},"source":{"table":"documents","pk":"kb-1001","lsn":1}}
kb-1001	{"op":"u","before":{"title":"退款政策V1","email":"alice@corp.com"},"after":{"title":"退款政策V2","email":"alice@corp.com"},"source":{"table":"documents","pk":"kb-1001","lsn":2}}
kb-1002	{"op":"c","before":null,"after":{"title":"运费说明","email":"bob@corp.com"},"source":{"table":"documents","pk":"kb-1002","lsn":3}}
kb-1002	{"op":"d","before":{"title":"运费说明","email":"bob@corp.com"},"after":null,"source":{"table":"documents","pk":"kb-1002","lsn":4}}
kb-1002	null
```

一个精确口径值得记住：**d 事件和 tombstone 是两条记录、两种角色**——d 事件（有 value）是给下游"执行删除"的**业务指令**（删向量、删索引靠它）；tombstone（value=null）是给压实看的**存储指令**（§2 要点 3 的 changelog 靠它把旧值收走）。下游 Worker 消费时要对 null value **判空跳过**，否则序列化器一碰 null 就炸——这是 CDC 消费端第一新手坑。

**场景二：审计/遥测入"外部系统"——sink-connector 等价语义演示（写完才推进账本）**

- **业务现场**：审计事件流进 ES/数仓/向量库（§1 两张 sink 图里的全部箭头）。Connect 的甜区正是这里——位移、并行、恢复框架代管（§1 深水四座次）。
- **痛点**：sink 的语义核心一句话：**写完才算数**（§1 坑一官方 flush 定义）。下游写失败时位移绝不能推进；而"推了位移下游才失败"和"下游成功位移没推"两种事故在自动提交下都悄无声息。
- **落点**：demo 把 SinkTask 的骨架跑出来——subscribe → poll → 逐条写"外部系统"（内存索引）→ 全部写完才 `commitSync`；再用 `failNth` 参数模拟下游拒写，亲眼看"重读 → 重复写"（at-least-once 的现场，§1 坑一）。
- **设计要点**：消费者用**同一个 group id** 跨请求复用——账本（`__consumer_offsets`）挂在组上，"任务崩溃换新任务接着干"就是"同一组新开一个消费者"；重复检测用 `key@offset`——同一条消息第二次到达才计重复，正常的多条事件不算。

```java
// test/test64/controller/SinkWorkerController.java —— 新文件，照抄即用
package test.test64.controller;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test64.support.DemoTopics;
import test.test64.support.KafkaSupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 场景二：sink-connector 的 Java 层等价语义演示（kafka-clients 实跑，无需部署 Connect）。
 * 对应关系（正文 §1/§1 坑一）：
 *   subscribe → poll → 逐条"写外部系统" ←→ SinkTask.put()（connect-api 4.2.1 真实签名：
 *       void put(Collection&lt;SinkRecord&gt;)——框架把消息喂给任务）
 *   写完 → commitSync 推进账本 ←→ flush() 后位移才提交（官方定义：flush 应把未落的数据
 *       全部推到下游并阻塞到确认——"写完才算数"）
 *   failNth 模拟下游写失败      ←→ 下游没确认 → 位移不推进 → 重启从上次提交点重读 → 重复写
 *   同 group 多次 run           ←→ sink 任务崩溃换新任务接着干（账本在 Kafka 里，人换本子在）
 */
@RestController
@RequestMapping("/test64/sink")
public class SinkWorkerController {

    /** "外部系统"：ES 索引/数仓表的内存形态——key 是事件 id，value 是事件负载（重复写=覆盖同值，业务无感） */
    private final Map<String, String> index = new HashMap<>();
    /** 已写过哪些"key@offset"——判的是"同一条消息"（传输坐标），与场景六按内容 hash 判"同一份内容"分层 */
    private final Set<String> seen = new HashSet<>();
    /** 累计写入：真正落到"外部系统"的次数（含重读造成的重写） */
    private long writtenTotal = 0;
    /** 累计重复：重读后第二次到达的次数——sink at-least-once 的直接观测点 */
    private long duplicateTotal = 0;

    /** 模拟"上游事件进主题"——真实场景里这步是 source connector/业务生产者干的，这里直接 produce */
    @PostMapping("/produce")
    public Map<String, Object> produce(@RequestParam String event, @RequestParam String payload) throws Exception {
        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            producer.send(new ProducerRecord<>(DemoTopics.SINK_SOURCE, event, payload)).get();   // 同步等确认，保证 run 一定能读到
        }
        return Map.of("produced", event + "=" + payload);
    }

    /**
     * sink worker 的一轮"搬运"：subscribe → poll → 写"外部系统" → 全部写完才 commitSync。
     * failNth>0 时第 failNth 条模拟下游写失败——return 时不 commit，位移停在原处，
     * 下一轮 run 会从上次提交点重读（重复当场可见）
     */
    @PostMapping("/run")
    public Map<String, Object> run(@RequestParam(defaultValue = "0") int failNth) {
        List<String> actions = new ArrayList<>();
        int n = 0;              // 本轮已处理到第几条——failNth 的靶子
        boolean failed = false; // 一旦下游拒写：立即停轮、绝不 commit
        Map<String, Object> ledger = new HashMap<>();

        Map<String, Object> c = KafkaSupport.consumerProps("test64-sink-worker");   // 同一组 = 同一账本（位移挂组不挂消费者实例）
        // read_committed：上游若有事务输出，sink 只搬已提交部分（与 03 篇口径一致）
        c.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(c)) {
            consumer.subscribe(List.of(DemoTopics.SINK_SOURCE));
            // 第一轮 poll 换回分区分配——它返回的记录也要处理（首轮就可能带数据，丢轮=丢事件）
            ConsumerRecords<String, String> rs = consumer.poll(Duration.ofSeconds(1));
            long deadline = System.currentTimeMillis() + 3000;
            boolean fetched = false;
            outer:
            while (System.currentTimeMillis() < deadline) {
                if (!rs.isEmpty()) {
                    fetched = true;
                    for (ConsumerRecord<String, String> r : rs) {
                        n++;
                        // ---- 第一步：写外部系统（SinkTask.put 的等价动作）----
                        // 顺序处理、逐条写：真实 sink 任务也是批量拿到、逐条落下游
                        if (failNth > 0 && n == failNth) {
                            // 模拟 ES/数仓拒写：这一条没写成功——绝对不能 commit（写了才推进账本）
                            failed = true;
                            actions.add(r.key() + " → 下游写失败（模拟），位移不推进");
                            break outer;
                        }
                        String token = r.key() + "@" + r.offset();
                        if (seen.add(token)) {
                            writtenTotal++;   // 第一次见到的消息：真正写入下游
                            index.put(r.key(), r.value());
                            actions.add(r.key() + " → 写入外部系统（offset" + r.offset() + "，累计 " + writtenTotal + " 条）");
                        } else {
                            duplicateTotal++;   // 同一条消息又到了：重读造成的重复（下游要扛得住）
                            actions.add(r.key() + " → 重复到达，重写一次（at-least-once 的现场）");
                        }
                    }
                } else if (fetched) {
                    break;   // 拉到过且本轮空 → 读到头了
                }
                // 300ms 一轮：空轮也在计时——3 秒窗口兜底组重平衡等慢启动
                rs = consumer.poll(Duration.ofMillis(300));
            }
            if (!failed) {
                // ---- 第二步：全部写完才推进账本（flush 语义）——位移提交进 __consumer_offsets ----
                consumer.commitSync();
                consumer.assignment().forEach(tp -> {
                    OffsetAndMetadata om = consumer.committed(Set.of(tp)).get(tp);
                    ledger.put(tp.topic() + "-分区" + tp.partition(),
                            om == null ? "未提交" : "提交到 " + om.offset() + "（下一轮从这条接着读）");
                });
            }
        }
        // verdict 把这一轮的语义结论随响应带出——读者不用对照正文也能读出"账本动了没"
        String verdict = failed
                ? "下游失败 → 位移没推进：下一轮 run 会从上次提交点重读，已写过的会再写一遍"
                : "全部写完 → 位移才推进（sink 的'写完才算数'）";
        return Map.of("本轮动作", actions, "位移账本", ledger, "结论", verdict);
    }

    /**
     * 看一眼"外部系统"（ES 索引）当前状态。两个计数的差值就是"重复写了多少"——
     * 索引最终一致（key 覆盖）、累计写入只增不减、累计重复暴露重读，三个数合看语义就齐了
     */
    @GetMapping("/index")
    public Map<String, Object> index() {
        return Map.of("索引", index,
                "累计写入", writtenTotal, "累计重复(重写)", duplicateTotal);
    }
}
```

✅ **跑一下**：进三条审计事件；第一轮 run 带 `failNth=2`（第二条"拒写"），第二轮正常 run（从上次提交点重读）：

```bash
curl -G -X POST "http://localhost:8081/test64/sink/produce" --data-urlencode "event=audit-1" --data-urlencode "payload=工具调用 sql-query 成功"
curl -G -X POST "http://localhost:8081/test64/sink/produce" --data-urlencode "event=audit-2" --data-urlencode "payload=工具调用 refund 失败"
curl -G -X POST "http://localhost:8081/test64/sink/produce" --data-urlencode "event=audit-3" --data-urlencode "payload=会话 sess-9 归档"
curl -G -X POST "http://localhost:8081/test64/sink/run" --data-urlencode "failNth=2"
curl -X POST http://localhost:8081/test64/sink/run
```

第一轮（failNth=2）的预期输出——audit-1 已写入、audit-2 拒写、**位移账本为空（没提交）**：

```
{"结论":"下游失败 → 位移没推进：下一轮 run 会从上次提交点重读，已写过的会再写一遍","位移账本":{},"本轮动作":["audit-1 → 写入外部系统（offset0，累计 1 条）","audit-2 → 下游写失败（模拟），位移不推进"]}
```

第二轮（正常）的预期输出——**audit-1 重复到达被重写**（at-least-once 的现场）、然后补齐 audit-2/3、全部写完才提交到 3：

```
{"结论":"全部写完 → 位移才推进（sink 的'写完才算数'）","位移账本":{"test64-audit-raw-分区0":"提交到 3（下一轮从这条接着读）"},"本轮动作":["audit-1 → 重复到达，重写一次（at-least-once 的现场）","audit-2 → 写入外部系统（offset1，累计 2 条）","audit-3 → 写入外部系统（offset2，累计 3 条）"]}
```

`GET /test64/sink/index` 预期输出（累计写入 3 = 去重前真正落了 3 条；累计重复 1 = 重读造成的那一次重写）：

```
{"索引":{"audit-2":"工具调用 refund 失败","audit-3":"会话 sess-9 归档","audit-1":"工具调用 sql-query 成功"},"累计重复(重写)":1,"累计写入":3}
```

一个精确口径值得记住：**这个重复不是 bug，是语义**——sink 连接器"不丢"的代价就是"可能重"（§1 坑一：位移只在下游确认后推进）。真实 ES/数仓 sink 的对策与场景六同一手艺：下游按主键 upsert 或带幂等键，重复写一次 = 覆盖一次同样的值，业务无感。

**场景三：数据出域合规——SMT 单条变换的等价演示（脱敏 + 字段裁剪）**

- **业务现场**：内部明细数据要给第三方/监管/跨院区科研——合规要求敏感字段（邮箱、证件号、PHI）出域前脱敏、内部备注整键消失。
- **痛点**：这类变换放业务代码里就散落各处、漏一处就是合规事故；放 SMT 里它就是管道上的**贴标机**（§1 坑二：只动内容、不动格式，且禁止写业务逻辑——§8 反模式 3）。
- **落点**：demo 把"transforms=mask,drop 链"落在生产端——`List<命名变换>` 顺序执行，单条消息进、单条消息出，与 `Transformation.apply(R)`（connect-api 4.2.1 javap：`R apply(R)` + `ConfigDef config()`）同构。
- **设计要点**：变换**无状态**（Single Message 的本义：一次只看一条，看不到上下游消息）；链上每步一个职责——真实内置 SMT 也是这么切的（见下方实证清单）。

**内置 SMT 真实类名清单**（connect-transforms 4.2.1，`jar tf` 实证；写 connector 配置时类名从这里取，禁止凭记忆造。注意两族形态：**字段型** SMT 带 `$Value`/`$Key` 变体（修饰消息的值还是键）；**记录型**（头部/路由/过滤）直接用类名、无变体）：

| 用途 | 内置 SMT 类（`org.apache.kafka.connect.transforms` 包，实证形态） |
|---|---|
| 字段值脱敏/掩码 | `MaskField$Value`、`ReplaceField$Value`（按 include/exclude 选字段；字段型均有 `$Key` 变体） |
| 结构变换 | `ExtractField$Value` / `HoistField$Value` / `Flatten$Value` / `ValueToKey` / `Cast$Value` |
| 路由与元数据 | `RegexRouter`（主题重命名，记录级）、`SetSchemaMetadata$Value`、`TimestampConverter$Value` |
| 头部操作（记录级，无变体） | `InsertHeader` / `DropHeaders` / `HeaderFrom$Value`（场景五的防环 header 就可用它注入） |
| 过滤与条件（记录级） | `Filter` + 谓词（`predicates` 包，均无变体）：`HasHeaderKey` / `RecordIsTombstone` / `TopicNameMatches` |

```java
// test/test64/controller/SmtTransformController.java —— 新文件，照抄即用
package test.test64.controller;

import tools.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test64.support.DemoTopics;
import test.test64.support.KafkaSupport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 场景三：SMT（Single Message Transform）思想的 Java 层等价演示（真实可跑）。
 * 真实 SMT 挂在 Connect 管道上、按 transforms=a,b 链式生效；demo 把同一思想落在生产端：
 * 数据"出域"（离开可信区）之前，逐条过变换链——内置 SMT 的真实类名
 * （connect-transforms 4.2.1 实证）：MaskField/ReplaceField/InsertHeader/RegexRouter…
 * 对应关系（正文 §1 坑二）：
 *   变换链 List<命名变换>   ←→ connector 配置的 transforms=mask,drop 链
 *   maskEmail（脱敏）        ←→ MaskField/ReplaceField 的业务定制版
 *   dropInternal（裁字段）   ←→ ReplaceField$（include 反选）/ Drop 相关内置变换
 *   只动内容、不动 JSON 结构 ←→ SMT 是"贴标机"：Converter 才是管线格式的"官方翻译"
 */
@RestController
@RequestMapping("/test64/smt")
public class SmtTransformController {

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 命名变换链——顺序执行，这就是 SMT 配置里 transforms=mask,drop 的 Java 形态。
     * 每条变换吃一条消息、吐一条消息（Single Message 的本义：一次只看一条、无状态）
     */
    private final List<Map.Entry<String, UnaryOperator<Map<String, Object>>>> chain = List.of(
            Map.entry("mask-email", this::maskEmail),     // 脱敏：邮箱出域前打码（合规）
            Map.entry("drop-internal", this::dropInternal) // 裁剪：内部备注字段不许出域（最小化）
    );

    /**
     * 模拟"数据出域"：内部明细 → 变换链 → 变换后才进主题（给下游/第三方消费）。
     * 返回变换前后对照——SMT 是逐条消息的加工，与"业务逻辑"的分界就是正文 §8 反模式 3
     */
    @PostMapping("/produce")
    public Map<String, Object> produce(@RequestParam String docId,
                                       @RequestParam String email,
                                       @RequestParam String internalNote) throws Exception {
        // 变换前：原始负载（真实世界里它来自业务库/上游管道）
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("docId", docId);
        raw.put("email", email);
        raw.put("internalNote", internalNote);   // 敏感：只该在内网流转

        Map<String, Object> current = new LinkedHashMap<>(raw);
        List<String> applied = new ArrayList<>();
        for (Map.Entry<String, UnaryOperator<Map<String, Object>>> step : chain) {
            current = step.getValue().apply(current);   // 逐条过链——SMT 的单一职责：一次一步
            applied.add(step.getKey());
        }
        String transformed = mapper.writeValueAsString(current);

        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            producer.send(new ProducerRecord<>(DemoTopics.SMT_OUT, docId, transformed)).get();
        }
        return Map.of("变换链", applied, "变换前", raw, "变换后", mapper.readValue(transformed, Map.class));
    }

    /** 脱敏变换：本地部分留首字符，域名保留——zhang@corp.com → z***@corp.com */
    private Map<String, Object> maskEmail(Map<String, Object> m) {
        Object email = m.get("email");
        if (email instanceof String s && s.contains("@")) {
            String[] parts = s.split("@", 2);
            m.put("email", parts[0].charAt(0) + "***@" + parts[1]);
        }
        return m;
    }

    /** 裁剪变换：内部字段整键删除——下游根本不该知道这个键存在过 */
    private Map<String, Object> dropInternal(Map<String, Object> m) {
        m.remove("internalNote");
        return m;
    }
}
```

✅ **跑一下**：

```bash
curl -G -X POST "http://localhost:8081/test64/smt/produce" --data-urlencode "docId=kb-1001" --data-urlencode "email=zhangsan@corp.com" --data-urlencode "internalNote=薪资基准-内网专用"
```

预期输出（变换链顺序生效：email 打码、internalNote 整键消失）：

```
{"变换链":["mask-email","drop-internal"],"变换前":{"docId":"kb-1001","email":"zhangsan@corp.com","internalNote":"薪资基准-内网专用"},"变换后":{"docId":"kb-1001","email":"z***@corp.com"}}
```

命令行出口——主题里落的就是变换**后**的负载（`internalNote` 从未离开过可信区）：

```bash
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test64-smt-out --from-beginning --timeout-ms 6000 --property print.key=true
```

```
kb-1001	{"docId":"kb-1001","email":"z***@corp.com"}
```

一个精确口径值得记住：变换发生在**生产前**，所以下游拿到的从来就没有敏感原文——事后"从下游删敏感数据"永远慢一步（下游可能已经复制/缓存）。合规的红线是**出域前变一变**，这正是 SMT 在管道上的位置。

**场景四：事件契约平滑演化——header 版本分发（Schema Registry 的轻量替代，差异必须知道）**

- **业务现场**：事件契约要加字段（v1 `{docId,title}` → v2 加 `tags`）；新旧生产者共存、新旧消费者共存，谁都不能因为对面发了新版本就崩。
- **痛点**：schemaless JSON 没有任何拦截（§1 坑二）——破坏性变更炸在消费端生产日志里；而 Schema Registry 未部署，治理流程暂时立不起来。
- **落点**：**header 存 schema-version + 消费端按版本分发 normalize**（真实可跑）。这是 §4"字段演化纪律"（只加不删、新字段带默认）的应用层兜底：读取端把"老形状"翻译成统一视图，新消费者上线只需新增一个分支。
- **设计要点与差异（必读）**：header 里的版本号 = §4 兼容策略的**朴素替身**。它**没有**集中校验、**没有**兼容性拦截——生产端写一条破坏性变更（比如删掉 title）不会被挡，事故仍然发生在消费端。§4 深水的"SR 本体价值 = 拦截时点前移到写入时"，轻量替代**没有**这一步——它是过渡方案，不是等价物。

一行规格（支撑知识点，kafka-clients 4.2.1 javap 实证）：`ProducerRecord.headers()` 返回 `org.apache.kafka.common.header.Headers`（可变，发送前 `add(String, byte[])`）；消费侧 `ConsumerRecord.headers()` 的 `lastHeader(String)` 取该 key 最后一个 header，`Header` 接口只有 `key()` 与 `byte[] value()` 两个方法。header 不进消息体——负载形状与契约版本分离，演化时不必改负载。

```java
// test/test64/controller/ContractHeaderController.java —— 新文件，照抄即用
package test.test64.controller;

import tools.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test64.support.DemoTopics;
import test.test64.support.KafkaSupport;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景四：消息契约 header 版本演进的等价语义演示（真实可跑，无需部署 Schema Registry）。
 * 对应关系（正文 §4）：
 *   header schema-version=v1/v2  ←→ 事件结构的 version 字段纪律（§4 字段演化纪律）/ SR 的 schema id
 *   v1 加 tags 升到 v2           ←→ BACKWARD 兼容允许的"加字段"演化（新 schema 读旧数据）
 *   /consume 按版本分发 normalize ←→ 消费端"按版本转换"的应用层兜底
 * 与真 Schema Registry 的差异（必须知道）：
 *   这里没有集中校验、没有兼容性拦截——生产端写入一条破坏性变更不会被挡，
 *   事故仍然发生在消费端（§4 深水：SR 的本体价值是"拦截时点前移到写入时"，轻量替代没有这一步）
 */
@RestController
@RequestMapping("/test64/contract")
public class ContractHeaderController {

    private final ObjectMapper mapper = new ObjectMapper();

    /** v1 版事件：{docId,title}——契约的初始版。负载里没有版本字段：版本住 header（见 send） */
    @PostMapping("/produce/v1")
    public Map<String, Object> produceV1(@RequestParam String docId, @RequestParam String title) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("docId", docId);
        payload.put("title", title);
        return Map.of("produced", send(docId, payload, "v1"));
    }

    /** v2 版事件：加 tags 字段（带"默认值语义"的加字段=BACKWARD 兼容——§4） */
    @PostMapping("/produce/v2")
    public Map<String, Object> produceV2(@RequestParam String docId,
                                         @RequestParam String title,
                                         @RequestParam String tags) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("docId", docId);
        payload.put("title", title);
        payload.put("tags", Arrays.asList(tags.split(",")));   // 逗号分隔 → 数组
        return Map.of("produced", send(docId, payload, "v2"));
    }

    /**
     * 消费端：poll 全部事件 → 读 header 里的 schema-version → 按版本分发到各自的
     * normalizer，统一成 v2 视图。新版本上线时只需新增一个分支，老消费者不动
     */
    @PostMapping("/consume")
    public List<String> consume() throws Exception {
        // report 的每一行 = "到达版本 → 统一视图"——版本分发的结果直接可见
        List<String> report = new ArrayList<>();
        Map<String, Object> c = KafkaSupport.consumerProps("test64-contract-reader");
        c.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(c)) {
            consumer.subscribe(List.of(DemoTopics.CONTRACT));
            // 第一轮 poll 换回分区分配——它返回的记录也要处理（首轮就可能带数据，丢轮=丢事件）
            ConsumerRecords<String, String> rs = consumer.poll(Duration.ofSeconds(1));
            // 3 秒读尽窗口 + fetched 哨兵：拉到过且本轮空 = 读到头（首次空轮只是组重平衡还没完成）
            long deadline = System.currentTimeMillis() + 3000;
            boolean fetched = false;
            while (System.currentTimeMillis() < deadline) {
                if (!rs.isEmpty()) {
                    fetched = true;
                    for (ConsumerRecord<String, String> r : rs) {
                        // ---- 读契约版本：header 里的 schema-version（5 字节 schema id 的朴素替身）----
                        var h = r.headers().lastHeader("schema-version");
                        // 没有 header 的记录按 unknown 走 default 分支——版本缺失本身也是要看见的事
                        String version = h == null ? "unknown" : new String(h.value(), StandardCharsets.UTF_8);
                        Map<String, Object> payload = mapper.readValue(r.value(), Map.class);
                        Map<String, Object> unified = switch (version) {
                            case "v1" -> normalizeV1(payload);   // 老事件：补默认 tags
                            case "v2" -> normalizeV2(payload);   // 新事件：直接用
                            default -> payload;                  // 未登记的版本：原样透传（生产里应告警）
                        };
                        report.add(r.key() + " 到达版本=" + version
                                + " → 统一视图=" + mapper.writeValueAsString(unified));
                    }
                    consumer.commitSync();
                } else if (fetched) {
                    break;   // 拉到过且本轮空 → 读到头了
                }
                rs = consumer.poll(Duration.ofMillis(300));
            }
        }
        if (report.isEmpty()) {
            report.add("本轮无事件（主题为空——先 produce/v1 或 produce/v2）");
        }
        return report;
    }

    /* ---------- 内部：每个版本一个 normalizer——版本分发是消费端的 if/switch，不是玄学 ---------- */

    /**
     * v1 → v2 视图：tags 缺省为空数组（"新字段带默认"的演化纪律落到读取端）。
     * putIfAbsent 而非 put：万一负载里真有 tags 也不覆盖——normalizer 只补缺、不改写
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeV1(Map<String, Object> payload) {
        Map<String, Object> m = new LinkedHashMap<>(payload);
        m.putIfAbsent("tags", List.of());
        return m;
    }

    /** v2 → v2 视图：直通（留一个分支位——将来 v3 在这里再加一层） */
    private Map<String, Object> normalizeV2(Map<String, Object> payload) {
        return payload;
    }

    /**
     * 生产：负载用 ObjectMapper 序列化，版本号放 header——两者分离是这套手艺的关键：
     * 演化时加字段只改"新版生产者 + 新分支 normalizer"，老负载的形状一个字节都不动
     */
    private String send(String key, Map<String, Object> payload, String version) throws Exception {
        ProducerRecord<String, String> rec =
                new ProducerRecord<>(DemoTopics.CONTRACT, key, mapper.writeValueAsString(payload));
        // header 值是 byte[]：字符串要显式给字符集（默认平台字符集在跨机器时是坑）
        rec.headers().add("schema-version", version.getBytes(StandardCharsets.UTF_8));
        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            producer.send(rec).get();   // 同步等确认：curl 返回时消息必须已可被 consume 读到
        }
        return version + " 事件已入主题（header schema-version=" + version + "）";
    }
}
```

✅ **跑一下**：一条 v1、一条 v2、然后消费（第二轮 consume 空手而归 = 位移已提交，**没有重复消费**——和场景二对照着看）：

```bash
curl -G -X POST "http://localhost:8081/test64/contract/produce/v1" --data-urlencode "docId=kb-2001" --data-urlencode "title=报销制度"
curl -G -X POST "http://localhost:8081/test64/contract/produce/v2" --data-urlencode "docId=kb-2002" --data-urlencode "title=出差制度" --data-urlencode "tags=差旅,财务,2026新版"
curl -X POST http://localhost:8081/test64/contract/consume
curl -X POST http://localhost:8081/test64/contract/consume
```

第一次 consume 的预期输出（v1 事件的 tags 被补成空数组——"新字段带默认"落到读取端；第二次 consume 返回 `["本轮无事件（主题为空——先 produce/v1 或 produce/v2）"]`）：

```
["kb-2001 到达版本=v1 → 统一视图={\"docId\":\"kb-2001\",\"title\":\"报销制度\",\"tags\":[]}","kb-2002 到达版本=v2 → 统一视图={\"docId\":\"kb-2002\",\"title\":\"出差制度\",\"tags\":[\"差旅\",\"财务\",\"2026新版\"]}"]
```

命令行出口——`print.headers=true` 把 header 打在行首，肉眼确认"负载与版本分离"：

```bash
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test64-contract --from-beginning --timeout-ms 6000 \
  --property print.headers=true --property print.key=true
```

```
schema-version:v1	kb-2001	{"docId":"kb-2001","title":"报销制度"}
schema-version:v2	kb-2002	{"docId":"kb-2002","title":"出差制度","tags":["差旅","财务","2026新版"]}
```

一个精确口径值得记住：这套 header 分发**管不了破坏性变更**——删字段、改字段类型，消费端照样会炸，只是炸的时候你能从 header 看出"它自称 v 几"。真 Schema Registry 的 `BACKWARD` 策略会在**写入时**把这种变更拦下来（§4 深水）；过渡期靠"只加不删 + 新字段带默认"的纪律硬扛，治理上线后这段 switch 就是读取端的最终一致性翻译层，不浪费。

**场景五：DR 与双活的复制语义——MM2 等价演示（转发 + 防环 + 位移翻译；概念演示档）**

- **业务现场**：主区域→备区域热备（active→passive）、两地双活（active↔active）——§5 的两张拓扑表。
- **痛点**：复制也是普通生产消费（§5 机制认知），但三个细节决定生死——目标集群的记录要**标防环**（双活不标就是乒乓增殖）、切换后消费组要从**等价位置**续读（位移翻译）、复制延迟要可观测（复制组的 lag）。
- **落点**：demo 用同 broker 的第二主题充当"备集群"（真实部署把 REPLICA 换成另一套 bootstrap 地址即是跨集群形态；真实 MM2 的目标主题名带 alias 前缀如 `primary.test64-mm2-primary`——demo 用固定名 `test64-mm2-replica` 替代）。转发、防环、位移翻译三个动作全在请求线程里跑出来。
- **设计要点**：防环 header `replicated-from=<源 alias>` 对应 MM2 的 replication flag；位移翻译表对应 checkpoint 连接器写进目标集群的 checkpoint 主题（§5）——**概念演示**：demo 是内存表，真 MM2 是持久化主题，DR 切换后消费组按它从等价位移续读。

```java
// test/test64/controller/MirrorDemoController.java —— 新文件，照抄即用
package test.test64.controller;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test64.support.DemoTopics;
import test.test64.support.KafkaSupport;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景五：MirrorMaker 2 复制语义的 Java 层等价演示（真实可跑；"备集群"用同 broker 的第二主题替代，
 * 真实部署时把 REPLICA 换成另一个 broker 地址即是跨集群形态——概念演示）。
 * 对应关系（正文 §5）：
 *   /replicate 的"消费→转发" ←→ MM2 = source connector + 内部消费组（复制也是普通生产消费）
 *   header replicated-from    ←→ MM2 防环的 replication flag（active↔active 双向复制的命门）
 *   checkpoints 表            ←→ 位移翻译（checkpoint 连接器把源消费位移映射到目标集群——
 *       真实 MM2 写进目标集群的 <alias>.checkpoint 主题，DR 切换后消费组从"等价位置"续读）
 *   目标主题名 test64-mm2-replica ←→ 真实 MM2 的 <alias>.<topic> 命名（primary.test64-... 形态）
 */
@RestController
@RequestMapping("/test64/mm2")
public class MirrorDemoController {

    /** 防环标记：带这个 header 的记录已经复制过一轮，不再二次复制（MM2 replication flag 的等价） */
    private static final String REPLICATED_FROM = "replicated-from";
    /** 源集群 alias（真实 MM2 里目标主题名 = alias + "." + 源主题名） */
    private static final String SOURCE_ALIAS = "primary";

    /** 位移翻译表：源集群位置 → 备集群位置。真实 MM2 由 checkpoint 连接器周期性写入目标集群 */
    private final List<Map<String, String>> checkpoints = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * 业务侧正常往"主集群"写事件——这条记录**不带**防环 header：
     * 它是"原生产"，唯一合法的流向是被复制器搬去备集群
     */
    @PostMapping("/produce")
    public Map<String, Object> produce(@RequestParam String event, @RequestParam String payload) throws Exception {
        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            producer.send(new ProducerRecord<>(DemoTopics.MM2_PRIMARY, event, payload)).get();
        }
        return Map.of("produced", event + "=" + payload + " → 主集群");
    }

    /**
     * 模拟"对端集群的复制器"写入：active↔active 双活时，对端的 MM2 也会往这边写——
     * 它写的每条记录都自带 replicated-from 头。这条记录再被本地复制器搬回去就是乒乓回环
     */
    @PostMapping("/produce-remote")
    public Map<String, Object> produceRemote(@RequestParam String event, @RequestParam String payload) throws Exception {
        ProducerRecord<String, String> rec = new ProducerRecord<>(DemoTopics.MM2_PRIMARY, event, payload);
        rec.headers().add(REPLICATED_FROM, "replica".getBytes(StandardCharsets.UTF_8));   // 对端 alias
        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            producer.send(rec).get();
        }
        return Map.of("produced", event + "=" + payload + " → 主集群（header replicated-from=replica，模拟对端写入）");
    }

    /**
     * 复制器的一轮搬运：消费主集群 → 逐条转发到备集群。
     * 带防环检查（header 已标记的跳过）+ 记录位移翻译——复制完才 commitSync（复制组的位移推进，
     * 复制延迟就看这个组的 lag——正文 §5 机制认知第 1 条）
     */
    @PostMapping("/replicate")
    public Map<String, Object> replicate() throws Exception {
        List<String> forwarded = new ArrayList<>();
        List<String> loopGuarded = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                KafkaSupport.consumerProps("test64-mm2-replicator"))) {
            consumer.subscribe(List.of(DemoTopics.MM2_PRIMARY));
            // 第一轮 poll 换回分区分配——它返回的记录也要处理（首轮就可能带数据，丢轮=丢事件）
            ConsumerRecords<String, String> rs = consumer.poll(Duration.ofSeconds(1));
            long deadline = System.currentTimeMillis() + 3000;
            boolean fetched = false;
            outer:
            while (System.currentTimeMillis() < deadline) {
                if (!rs.isEmpty()) {
                    fetched = true;
                    try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
                        for (ConsumerRecord<String, String> r : rs) {
                            // ---- 防环检查：已带复制标记的记录跳过（active↔active 没有这一步就是乒乓灾难）----
                            if (r.headers().lastHeader(REPLICATED_FROM) != null) {
                                loopGuarded.add(r.key() + "@offset" + r.offset() + " 已是复制件，防环跳过");
                                continue;
                            }
                            ProducerRecord<String, String> rec =
                                    new ProducerRecord<>(DemoTopics.MM2_REPLICA, r.key(), r.value());
                            rec.headers().add(REPLICATED_FROM, SOURCE_ALIAS.getBytes(StandardCharsets.UTF_8));
                            var md = producer.send(rec).get();
                            // ---- 位移翻译记账：源位置 → 目标位置（checkpoint 连接器的等价动作）----
                            Map<String, String> cp = new LinkedHashMap<>();
                            cp.put("源", r.topic() + "-p" + r.partition() + "@offset" + r.offset());
                            cp.put("备", md.topic() + "-p" + md.partition() + "@offset" + md.offset());
                            checkpoints.add(cp);
                            forwarded.add(r.key() + "：源 offset" + r.offset() + " → 备 offset" + md.offset()
                                    + "（+header " + REPLICATED_FROM + "=" + SOURCE_ALIAS + "）");
                        }
                    }
                    consumer.commitSync();   // 复制进度推进——这就是"复制延迟 = 该组 lag"的那个组
                } else if (fetched) {
                    break;   // 拉到过且本轮空 → 读到头了
                }
                rs = consumer.poll(Duration.ofMillis(300));
            }
        }
        return Map.of("本轮转发", forwarded, "防环拦截", loopGuarded,
                "位移翻译表", Map.of("条数", checkpoints.size()));
    }

    /**
     * 看一眼位移翻译表（DR 演练：切换后消费组按这张表从"等价位置"续读）。
     * 概念演示：真 MM2 由 checkpoint 连接器把这张表**持久化**进目标集群的 checkpoint 主题，
     * demo 是内存态——重启即空，语义骨架不变
     */
    @GetMapping("/checkpoints")
    public List<Map<String, String>> checkpoints() {
        return checkpoints;
    }
}
```

✅ **跑一下**：主集群进三条事件 → replicate 一轮 → 再模拟"对端集群写进来一条"→ replicate 一轮看防环：

```bash
curl -G -X POST "http://localhost:8081/test64/mm2/produce" --data-urlencode "event=evt-1" --data-urlencode "payload=工单 wo-1 创建"
curl -G -X POST "http://localhost:8081/test64/mm2/produce" --data-urlencode "event=evt-2" --data-urlencode "payload=工单 wo-2 关闭"
curl -G -X POST "http://localhost:8081/test64/mm2/produce" --data-urlencode "event=evt-3" --data-urlencode "payload=审批 ap-9 通过"
curl -X POST http://localhost:8081/test64/mm2/replicate
curl -G -X POST "http://localhost:8081/test64/mm2/produce-remote" --data-urlencode "event=evt-4" --data-urlencode "payload=对端集群 originate 的事件"
curl -X POST http://localhost:8081/test64/mm2/replicate
```

第一轮 replicate 的预期输出（三条全部转发、每条带防环 header、翻译表记账 3 条）：

```
{"位移翻译表":{"条数":3},"防环拦截":[],"本轮转发":["evt-1：源 offset0 → 备 offset0（+header replicated-from=primary）","evt-2：源 offset1 → 备 offset1（+header replicated-from=primary）","evt-3：源 offset2 → 备 offset2（+header replicated-from=primary）"]}
```

第二轮 replicate 的预期输出——**evt-4 自带 `replicated-from=replica`，防环拦截生效、翻译表零新增**：

```
{"位移翻译表":{"条数":3},"防环拦截":["evt-4@offset3 已是复制件，防环跳过"],"本轮转发":[]}
```

命令行出口——备集群主题里每条记录都带着复制来源标记（行首 header）：

```bash
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test64-mm2-replica --from-beginning --timeout-ms 6000 \
  --property print.headers=true --property print.key=true
```

```
replicated-from:primary	evt-1	工单 wo-1 创建
replicated-from:primary	evt-2	工单 wo-2 关闭
replicated-from:primary	evt-3	审批 ap-9 通过
```

`GET /test64/mm2/checkpoints` 预期输出（位移翻译表——概念演示形态；真实 MM2 把它持久化在目标集群的 checkpoint 主题里，DR 切换后消费组照它续读）：

```
[{"源":"test64-mm2-primary-p0@offset0","备":"test64-mm2-replica-p0@offset0"},{"源":"test64-mm2-primary-p0@offset1","备":"test64-mm2-replica-p0@offset1"},{"源":"test64-mm2-primary-p0@offset2","备":"test64-mm2-replica-p0@offset2"}]
```

一个精确口径值得记住：防环 header 拦的是"**复制件再被复制**"，不是"业务重复"——evt-4 在对端是正经业务事件，但它在本地集群的身份是"复制件"，二次复制没有意义还制造无限增殖。判断依据永远来自 header 标记，这正是 §5"双向复制必须配防环"的机制本体。

**场景六：知识库自动同步全链——§3 的 runnable 版（变更→变换→hash 闸→入库）**

- **业务现场**：§3 的杀手级落地——业务库文档变更 → 自动重嵌入向量库。这是全篇唯一"六个场景串成一条链"的收官 demo：场景一的 CDC 事件 + 场景三的脱敏变换 + contentHash 幂等闸 + 删除传播。
- **痛点**：embedding 是真实成本（§3 设计要点 1）——内容没变就重嵌入是烧钱；文档删除若传播不到向量库，RAG 会持续引用已下架内容（合规还涉及 GDPR 删除权）。
- **落点**：contentHash = 变换后负载的 SHA-256；向量库（内存 Map）按 hash 决策——新文档嵌入 / hash 未变跳过 / 变了重嵌入 / 删除摘除向量。决策事件同时 produce 进 PIPELINE 主题留痕（生产形态里这是审计与成本归因的抓手）。
- **设计要点**：key=docId 单分区顺序消费（§2 要点 3 + §3 设计要点 3）——同一文档的两次变更在 demo 里就是两条顺序处理的事件，"旧版覆盖新版"的乱序风险在多分区部署下才出现，对策同 §3：按主键分区。向量库是内存 Map 示意，Milvus/PgVector 的形态在 [教程 00-Agent基础与核心/06-向量数据库选型]。

```java
// test/test64/controller/PipelineController.java —— 新文件，照抄即用
package test.test64.controller;

import tools.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test64.support.DemoTopics;
import test.test64.support.KafkaSupport;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * 场景六：知识库自动同步管道的迷你全链演示（正文 §3 的 runnable 版，真实可跑）。
 * 链路 = CDC 事件（场景一包络）→ SMT 变换（场景三脱敏）→ contentHash 幂等闸 → "向量库"入库。
 * 对应关系（正文 §3 设计要点）：
 *   vectorStore Map<docId, 状态>  ←→ Milvus/PgVector（demo 用内存表示意）
 *   contentHash 比对跳过重嵌入     ←→ 设计要点 1：embedding 是真实成本，内容没变就不调
 *   key=docId 单分区顺序消费       ←→ 设计要点 3：同一文档变更有序，旧版不覆盖新版
 *   DELETE → 删向量 + tombstone    ←→ 设计要点 2：删除传播的完整生命周期（GDPR 删除权）
 * 生产形态说明：Worker 是常驻消费组；demo 把"一轮消费"折叠进请求线程里跑，链路语义不变
 */
@RestController
@RequestMapping("/test64/pipeline")
public class PipelineController {

    /**
     * "向量库"：docId → 状态（hash/嵌入次数/存活）。TreeMap 让 GET 出来按 docId 有序。
     * hash 是幂等闸的判据、embeddedTimes 是成本账——生产里分别对应向量库记录与计量系统
     */
    private final Map<String, Map<String, Object>> vectorStore = new TreeMap<>();
    /** 累计计数：真实嵌入次数 / hash 未变跳过次数 / 删除传播次数 */
    private long embedTotal = 0;
    private long skipTotal = 0;
    private long deleteTotal = 0;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 文档变更入口：一条 curl = 业务库 upsert 的 CDC 事件跑完全链。
     * 返回"决策"——embed / skip，以及为什么；决策事件同时 produce 进 PIPELINE 留痕
     * （生产形态里留痕就是审计/对账的抓手）
     */
    @PostMapping("/doc")
    public Map<String, Object> doc(@RequestParam String docId,
                                   @RequestParam String title,
                                   @RequestParam String email) throws Exception {
        // ---- 第一站：SMT 等价变换（进管道前先脱敏——向量库里不该存敏感原文）----
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("docId", docId);
        payload.put("title", title);
        payload.put("email", maskEmail(email));
        String contentHash = sha256(mapper.writeValueAsString(payload));

        // ---- 第二站：contentHash 幂等闸（§3 设计要点 1——hash 没变就不烧 embedding）----
        Map<String, Object> prev = vectorStore.get(docId);
        String prevHash = prev == null ? null : String.valueOf(prev.get("hash"));
        String decision;
        if (prevHash == null) {
            decision = "embed（新文档，首次嵌入）";
            embedTotal++;
            vectorStore.put(docId, state(contentHash, 1, "EMBEDDED"));
        } else if (prevHash.equals(contentHash)) {
            decision = "skip（内容没变，跳过重嵌入——省一次 embedding 成本）";
            skipTotal++;
        } else {
            decision = "embed（内容变更，重嵌入覆盖旧向量）";
            embedTotal++;
            vectorStore.put(docId, state(contentHash,
                    ((Number) prev.get("embeddedTimes")).intValue() + 1, "EMBEDDED"));
        }
        produceTrace(docId, "upsert", decision, contentHash);
        return Map.of("docId", docId, "决策", decision, "contentHash前8位", contentHash.substring(0, 8));
    }

    /**
     * 删除入口：业务库删了 → CDC d 事件 → 向量库删向量（§3 设计要点 2 的完整传播）。
     * 生产形态里还要补 tombstone 让压实把 key 清掉——见场景一 /cdc/delete
     */
    @DeleteMapping("/doc")
    public Map<String, Object> delete(@RequestParam String docId) throws Exception {
        Map<String, Object> prev = vectorStore.remove(docId);
        if (prev == null) {
            return Map.of("error", "向量库中不存在：" + docId);
        }
        deleteTotal++;
        produceTrace(docId, "delete", "delete（删除传播：向量已摘除）", null);
        return Map.of("docId", docId, "决策", "delete（删除传播：向量已摘除）",
                "被删状态", prev);
    }

    /** 看一眼"向量库"与全链计数——就是这条管道的可观测出口 */
    @GetMapping("/vectorstore")
    public synchronized Map<String, Object> vectorStore() {
        return Map.of("向量库", vectorStore,
                "真实嵌入次数", embedTotal, "hash未变跳过", skipTotal, "删除传播", deleteTotal,
                "省下的嵌入次数", skipTotal);
    }

    /* ---------- 内部：变换 / hash / 留痕 ---------- */

    private Map<String, Object> state(String hash, int embeddedTimes, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hash", hash);
        m.put("embeddedTimes", embeddedTimes);   // 同一 docId 被嵌入了几次（成本账本）
        m.put("status", status);
        return m;
    }

    /** email 脱敏（与场景三同一手艺：出域前的单条消息变换） */
    private String maskEmail(String email) {
        if (email.contains("@")) {
            String[] parts = email.split("@", 2);
            return parts[0].charAt(0) + "***@" + parts[1];
        }
        return email;
    }

    /**
     * contentHash = 变换后负载的 SHA-256——"内容变了没有"的唯一判据。
     * 为什么不用 docId 判：docId 相同只说明"同一篇"，内容是否变过必须看内容本身的指纹；
     * 为什么算在变换后：见场景六末尾的精确口径——先归一化、再判等
     */
    private String sha256(String s) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    /** 决策事件留痕进主题（生产形态：审计/对账/成本归因都从这条流出） */
    private void produceTrace(String docId, String op, String decision, String hash) throws Exception {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("docId", docId);
        trace.put("op", op);
        trace.put("decision", decision);
        trace.put("hash8", hash == null ? null : hash.substring(0, 8));
        try (Producer<String, String> producer = new KafkaProducer<>(KafkaSupport.producerProps())) {
            // .get() 等 broker 确认：curl 返回时留痕已可见（console-consumer 立刻能消费到）
            producer.send(new ProducerRecord<>(DemoTopics.PIPELINE, docId,
                    mapper.writeValueAsString(trace))).get(5, TimeUnit.SECONDS);
        }
    }
}
```

✅ **跑一下**：五步把决策矩阵走全——首次提交、同内容重交、改标题、新文档、删除：

```bash
curl -G -X POST "http://localhost:8081/test64/pipeline/doc" --data-urlencode "docId=kb-3001" --data-urlencode "title=报销制度V1" --data-urlencode "email=owner1@corp.com"
curl -G -X POST "http://localhost:8081/test64/pipeline/doc" --data-urlencode "docId=kb-3001" --data-urlencode "title=报销制度V1" --data-urlencode "email=owner1@corp.com"
curl -G -X POST "http://localhost:8081/test64/pipeline/doc" --data-urlencode "docId=kb-3001" --data-urlencode "title=报销制度V2" --data-urlencode "email=owner1@corp.com"
curl -G -X POST "http://localhost:8081/test64/pipeline/doc" --data-urlencode "docId=kb-3002" --data-urlencode "title=出差制度" --data-urlencode "email=owner2@corp.com"
curl -G -X DELETE "http://localhost:8081/test64/pipeline/doc" --data-urlencode "docId=kb-3002"
```

五步的预期输出（hash 前缀是 SHA-256 实算值，内容相同则相同——第二步的 `eca2ea57` 与第一步一致就是"内容没变"的物证）：

```
{"docId":"kb-3001","contentHash前8位":"eca2ea57","决策":"embed（新文档，首次嵌入）"}
{"docId":"kb-3001","contentHash前8位":"eca2ea57","决策":"skip（内容没变，跳过重嵌入——省一次 embedding 成本）"}
{"docId":"kb-3001","contentHash前8位":"2e20357b","决策":"embed（内容变更，重嵌入覆盖旧向量）"}
{"docId":"kb-3002","contentHash前8位":"bf5ca62a","决策":"embed（新文档，首次嵌入）"}
{"docId":"kb-3002","决策":"delete（删除传播：向量已摘除）","被删状态":{"hash":"bf5ca62a553dc50318a50debd04ee6c1ec0baab68654bb381bf3aa71069c06f9","embeddedTimes":1,"status":"EMBEDDED"}}
```

`GET /test64/pipeline/vectorstore` 预期输出——**四次 upsert 只真实嵌入 3 次**（kb-3001 被嵌 2 次记录在案），省下 1 次就是场景二说的那种"重复写一次覆盖同样的值"的成本版：

```
{"向量库":{"kb-3001":{"hash":"2e20357b02008069006a9e67b3156584f3a04e1a891567842d6cf0126b840120","embeddedTimes":2,"status":"EMBEDDED"}},"hash未变跳过":1,"真实嵌入次数":3,"删除传播":1,"省下的嵌入次数":1}
```

命令行出口——PIPELINE 主题里的决策留痕（生产形态：成本归因从这条流走；`hash8:null` 是删除事件，它没有内容可比）：

```bash
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test64-pipeline --from-beginning --timeout-ms 6000 --property print.key=true
```

```
kb-3001	{"docId":"kb-3001","op":"upsert","decision":"embed（新文档，首次嵌入）","hash8":"eca2ea57"}
kb-3001	{"docId":"kb-3001","op":"upsert","decision":"skip（内容没变，跳过重嵌入——省一次 embedding 成本）","hash8":"eca2ea57"}
kb-3001	{"docId":"kb-3001","op":"upsert","decision":"embed（内容变更，重嵌入覆盖旧向量）","hash8":"2e20357b"}
kb-3002	{"docId":"kb-3002","op":"upsert","decision":"embed（新文档，首次嵌入）","hash8":"bf5ca62a"}
kb-3002	{"docId":"kb-3002","op":"delete","decision":"delete（删除传播：向量已摘除）","hash8":null}
```

一个精确口径值得记住：**hash 必须算在"变换后"的负载上**（demo 的脱敏后形态）——算在原始负载上，"只是邮箱打码方式变了"也会触发重嵌入，白烧钱。这也是 §3 流水线里"SMT 在 hash 闸之前"这个顺序的工程含义：**先归一化、再判等**。

> 自查：六个场景各对应正文哪一节的哪个技术点？场景二的"重复"与场景六的"skip"都是"不重复处理"——两者判重依据的本质差别是什么？（前者按传输坐标 key@offset 判"同一条消息"，后者按内容 hash 判"同一份内容"——对应 §1 坑一传输层 at-least-once 与 §3 业务层幂等的分层。）

## 7. 适用场景与不适用场景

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

## 8. 常见误区与反模式

1. **用双写代替 CDC**——一致性无解（[教程 07-Kafka事件骨干/03-投递语义与事务 §6]），见 Outbox。
2. **CDC 直接连接业务库主实例**——逻辑解码/位点读取有开销，接**副本实例**并给独立账号最小权限。
3. **SMT 里写业务逻辑**——Connect 集群变成隐形的业务服务，无法测试无法治理；SMT 只做格式变换。
4. **兼容性策略设 NONE 还装作有治理**——注册中心的价值全在策略执行；NONE 等于付费买了序列化器。
5. **MM2 复制一切**——内部主题与跨域敏感审计一起复制，事故+合规双输；按前缀白名单收口。

## 9. 总结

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
