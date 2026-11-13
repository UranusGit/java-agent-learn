# Spring 集成与 Agent 事件驱动落地

> **定位**：Kafka 主题收官篇——spring-kafka 4.x 的正确姿势（监听容器/错误处理/死信/重试/事务/虚拟线程）、reactor-kafka 与 WebFlux 铁律、Micrometer 可观测打通，最后把 9 篇机制总装成一张「事件驱动 Agent 平台」架构蓝图，锚定 [项目 13-事件溯源Agent运行时平台]。
>
> **读者画像**：读完 [教程 00-Agent基础与核心/00-Agent核心概念]、要在 Spring Boot 4.1 + WebFlux 技术栈里真正落地事件驱动 Agent 服务的工程师。
>
> **前置阅读**：[教程 07-Kafka事件骨干/02-消费者与消费组 §6]（长调用防线）；[教程 07-Kafka事件骨干/03-投递语义与事务 §5-6]（幂等/Outbox）；[教程 11-企业级架构主干/02-事件驱动Agent架构]（架构模式层——本文是其工程实现层）。
>
> **版本基准**：spring-kafka 4.x（随 Spring Boot 4.1 BOM，`mvn dependency:tree` 实证解析为 spring-kafka 4.1.0 / kafka-clients 4.2.1）；reactor-kafka 1.3.23——**Spring Boot 4.1 BOM 未管理 reactor-kafka（spring-boot-dependencies 4.1.0 pom 全文零命中，实证），必须显式指定版本**。**需在 pom.xml 中添加依赖**：

```xml
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
</dependency>
<!-- Boot 4 起自动配置按模块拆分：KafkaTemplate/@KafkaListener/事务管理器等自动装配在这里——
     只引 spring-kafka 不激活 KafkaAutoConfiguration，启动即报 required a bean 'KafkaTemplate'（本批 /tmp 实测） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-kafka</artifactId>
</dependency>
<!-- 可选：响应式客户端（WebFlux 深度集成时）——BOM 未管理，版本必须显式写（1.3.23 本地 jar 实证存在） -->
<dependency>
    <groupId>io.projectreactor.kafka</groupId>
    <artifactId>reactor-kafka</artifactId>
    <version>1.3.23</version>
</dependency>
```


## 1. spring-kafka 心智模型：容器是核心

`@KafkaListener` 背后是**监听容器**（`ConcurrentMessageListenerContainer`，每容器一个消费者线程 × `concurrency`）。理解容器，就能预测所有行为：

| AckMode | 提交时机 | 语义对照 |
|---------|---------|---------|
| RECORD | 每条处理完 | 精细 at-least-once，单条代价高 |
| BATCH（默认） | 每批 poll 处理完 | at-least-once，批量提交 |
| TIME/COUNT/COUNT_TIME | 定时/定量 | 低提交延迟 |
| MANUAL / MANUAL_IMMEDIATE | 代码里 `Acknowledgment.acknowledge()` | **Agent 服务推荐**：与业务结果显式对齐（[教程 07-Kafka事件骨干/02-消费者与消费组 §3]） |

**规格参考（本地实证）**——这张表回答"AckMode 到底是哪个类型、TIME/COUNT 两档由什么参数驱动"；javap 自本地 spring-kafka 4.1.0：

| 元素 | 实测规格 | 说明 |
|------|---------|------|
| 枚举全名 | `ContainerProperties$AckMode`（嵌套于 ContainerProperties） | 共 7 值：RECORD / BATCH / TIME / COUNT / COUNT_TIME / MANUAL / MANUAL_IMMEDIATE（与上表一一对应） |
| `ackTime` | 默认 `5000`（ms） | TIME / COUNT_TIME 的提交间隔（DEFAULT_ACK_TIME） |
| `ackCount` | 默认 `1` | COUNT / COUNT_TIME 的提交条数——不改默认时 COUNT ≈ 每条提交 |
| 提交入口 | `ContainerProperties.setAckMode(AckMode)` | 经 `factory.getContainerProperties()` 获取 |

`concurrency` ≠ 消费者数上限以外的魔法：容器创建 N 个消费者瓜分分区，**N ≤ 分区数**才有意义。

**基础案例（最小监听器）**——默认容器工厂 + 默认 BATCH 提交，跑通"消费即处理"的最小闭环；@KafkaListener 规格表见下：

```java
@KafkaListener(topics = "agent.commands", groupId = "agent-workers")
public void onCommand(AgentCommand cmd) {
    handle(cmd);
}
```

**规格参考（@KafkaListener 全属性，本地实证）**——这张表回答"注解的全部 21 个属性是什么类型、缺省是多少"；javap + sources 自 spring-kafka 4.1.0（缺省 `""`/`{}` 多数表示"未设置，走容器工厂或全局默认"）：

| 属性 | 类型 | 默认值（实测） | 作用 |
|------|------|--------------|------|
| `topics` | String[] | `{}` | 监听的主题名（支持占位符/SpEL）；与 topicPattern / topicPartitions 三选一互斥 |
| `topicPattern` | String | `""` | 主题正则，周期性匹配动态新主题 |
| `topicPartitions` | TopicPartition[] | `{}` | 手动指派分区（脱离消费组分配） |
| `groupId` | String | `""` | 覆盖 consumer factory 的 group.id（仅本监听器） |
| `id` | String | `""` | 容器唯一标识（缺省自动生成）；可作 registry 检索键 |
| `idIsGroup` | boolean | `true` | groupId 未提供时，id 兼作 group.id |
| `containerFactory` | String | `""` | 容器工厂 bean 名；缺省用 `kafkaListenerContainerFactory` |
| `containerGroup` | String | `""` | 容器分组（ContainerGroup），便于批量启停 |
| `errorHandler` | String | `""` | KafkaListenerErrorHandler bean 名 |
| `clientIdPrefix` | String | `""` | 消费者 client.id 前缀 |
| `beanRef` | String | `"__listener"` | 监听器 bean 在表达式中的变量名 |
| `concurrency` | String | `""` | 并发数（支持占位符/SpEL） |
| `autoStartup` | String | `""` | 自动启停（支持占位符/SpEL） |
| `properties` | String[] | `{}` | 逐容器覆盖任意 consumer 配置（`key=value` 形式） |
| `batch` | String | `""` | 批量监听开关（按 Boolean.parseBoolean 解析） |
| `splitIterables` | boolean | `true` | 回复为 Iterable 时是否拆成多条记录 |
| `contentTypeConverter` | String | `""` | SmartMessageConverter 实例或 bean 名 |
| `filter` | String | `""` | RecordFilterStrategy 实例或 bean 名 |
| `info` | String | `""` | 写入 `KafkaHeaders.LISTENER_INFO` 头的静态信息（供拦截器/监听器读取） |
| `containerPostProcessor` | String | `""` | ContainerPostProcessor bean 名（仅作用于本容器，晚于 customizer） |
| `ackMode` | String | `""` | 直接在注解上设 AckMode（4.1 新增，支持占位符/SpEL） |

## 2. 错误处理：可重试/不可重试的分流

Agent 消费者的错误现实：LLM 网关 429（可重试，退避）、事件 schema 破损（不可重试，跳过+死信）、下游 DB 闪断（可重试）。`DefaultErrorHandler` 的正确姿势：

```java
@Bean
ConcurrentKafkaListenerContainerFactory<String, AgentEvent> kafkaListenerContainerFactory(
        KafkaTemplate<String, Object> template,
        ConsumerFactory<String, AgentEvent> cf) {
    var factory = new ConcurrentKafkaListenerContainerFactory<String, AgentEvent>();
    factory.setConsumerFactory(cf);
    factory.setConcurrency(6);                       // ≤ 分区数
    factory.getContainerProperties().setAckMode(AckMode.MANUAL_IMMEDIATE);

    // 死信发布器：失败记录连同异常头投递到 <topic>.dlt
    var recoverer = new DeadLetterPublishingRecoverer(template);
    // 指数退避：1s 起，最多 3 次；429/超时类可重试
    var errorHandler = new DefaultErrorHandler(
        recoverer, new ExponentialBackOffWithMaxRetries(3));
    // 不可重试清单：直接进 DLT，别占着分区空转
    errorHandler.addNotRetryableExceptions(
        DeserializationException.class, EventSchemaException.class);
    factory.setCommonErrorHandler(errorHandler);
    return factory;
}

@KafkaListener(topics = "agent.commands", groupId = "agent-workers")
public void onCommand(AgentCommand cmd, Acknowledgment ack) {
    commandHandler.handle(cmd)                       // 返回 Mono<Void>
        .doOnSuccess(v -> ack.acknowledge())
        .onErrorResume(e -> Mono.fromRunnable(() ->
            ack.acknowledge()))                      // 错误已由 errorHandler 接管（重试/DLT）
        .subscribe();                                // 容器线程订阅即返回，不阻塞 poll
}
```

**规格参考（错误处理件，本地实证）**——这张表回答"上面代码块里 new 的几个类各自怎么构造、默认行为是什么"；javap + sources 自 spring-kafka 4.1.0 / spring-core 7.0.8：

| 类 / 方法 | 实测签名与默认 | 行为要点 |
|-----------|--------------|---------|
| `DefaultErrorHandler()` | 无参构造 | 默认 recoverer=仅记录日志；默认 BackOff=**9 次重试、无延迟**，耗尽后跳过（SeekUtils.DEFAULT_MAX_FAILURES=10） |
| `DefaultErrorHandler(ConsumerRecordRecoverer, BackOff)` | 常用构造 | recoverer 定耗尽后的去向（如死信），BackOff 定重试节奏 |
| `addNotRetryableExceptions(Class<? extends Exception>...)` | `ExceptionClassifier` 上的 final 方法（DefaultErrorHandler 经 FailedRecordProcessor 继承获得） | 追加不可重试清单；另有 `addRetryableExceptions(...)` 反向放宽 |
| `DeadLetterPublishingRecoverer(KafkaOperations)` | 单参构造 | 默认目标解析器 → `<topic>-dlt`（见下方实证警示） |
| `DeadLetterPublishingRecoverer(KafkaOperations, BiFunction<ConsumerRecord<?,?>, Exception, TopicPartition>)` | 双参构造 | 自定义死信目标（主题/分区） |
| `ExponentialBackOffWithMaxRetries(int maxRetries)` | 唯一构造 | 由 maxRetries 推导 maxElapsedTime；父类默认 initial=**2000ms**、×1.5、上限 30s（spring-core 7.0.8 实测）——上文代码注释"1s 起"为示意，以实测默认为准 |
| `Acknowledgment` | `acknowledge()` / `acknowledge(int)` / `nack(Duration)` / `nack(int, Duration)` / `isOutOfOrderCommit()` | MANUAL/MANUAL_IMMEDIATE 下的手动确认接口（4.1.0 实测 5 方法） |

默认不可重试清单（`ExceptionClassifier.defaultFatalExceptionsList()` 实测）：`DeserializationException`、`MessageConversionException`、`ConversionException`、`MethodArgumentResolutionException`、`NoSuchMethodException`、`ClassCastException`。

> **⚠ 实证警示（DLT 主题命名）**：上文代码注释写的 `<topic>.dlt`（点号）与 spring-kafka 4.1.0 实测不符——`DeadLetterPublishingRecoverer.DEFAULT_DESTINATION_RESOLVER` 源码为 `cr.topic() + "-dlt"`（**中划线**，沿用原分区），@RetryableTopic 侧默认后缀常量同为 `-dlt`。正确写法：默认行为即发往 `<topic>-dlt`；要改目标，用带 `BiFunction` 的双参构造器。另请对照 §9 反模式 2："反序列化错误无限重试"的表述与实测有出入——`addNotRetryableExceptions` 的价值在补充默认清单之外的异常，默认行为是 9 次重试后跳过而非无限。

两条路线的抉择：**DefaultErrorHandler = 同分区阻塞重试**（重试期间该分区消息堆积，顺序保持）；**@RetryableTopic = 非阻塞重试**（失败记录转投 `topic-retry-1/2/3`，主分区继续流动，@DltHandler 兜底）。Agent 场景判据：**同一会话的命令必须保序 → 阻塞重试**；遥测/投影类乱序无害 → @RetryableTopic 换吞吐。

**规格参考（@RetryableTopic 全属性 / @DltHandler，本地实证）**——这张表回答"非阻塞重试路线的注解全部属性与默认值"；`@DltHandler` 为标记注解（**零属性**，标在 DLT 处理方法上）。javap + sources 自 spring-kafka 4.1.0；`backOff` 属性的类型是 **spring-kafka 4.x 自带的 `org.springframework.kafka.annotation.BackOff` 注解**（spring-retry 已从 spring-kafka 4.x 的依赖中移除——4.1.0 pom 零命中，实证），属性集 value/delay/delayString/maxDelay/maxDelayString/multiplier/multiplierString/jitter/jitterString（javap 实证九属性），DEFAULT_DELAY=1000、只设 delay 时即固定间隔 FixedBackOff：

| 属性 | 类型 | 默认值（实测） | 作用 |
|------|------|--------------|------|
| `attempts` | String | `"3"` | 重试次数 |
| `backOff` | @BackOff（spring-kafka 自带注解） | 只设 `delay=1000` → 固定间隔 1s（DEFAULT_DELAY 实证）；多档退避配 `multiplier` | 退避策略 |
| `retryTopicSuffix` | String | `"-retry"` | 重试主题后缀（DEFAULT_RETRY_SUFFIX） |
| `dltTopicSuffix` | String | `"-dlt"` | 死信主题后缀（DEFAULT_DLT_SUFFIX） |
| `topicSuffixingStrategy` | 枚举 | `SUFFIX_WITH_DELAY_VALUE` | 后缀中携带延迟值 |
| `sameIntervalTopicReuseStrategy` | 枚举 | `SINGLE_TOPIC` | 同间隔重试复用单主题 |
| `dltStrategy` | 枚举 | `ALWAYS_RETRY_ON_ERROR` | 进 DLT 后是否继续重试 |
| `autoCreateTopics` | String | `"true"` | 自动创建重试/死信主题 |
| `numPartitions` | String | `"1"` | 自动建主题的分区数 |
| `replicationFactor` | String | `"-1"`（跟随 broker 默认） | 自动建主题的副本因子 |
| `include` / `exclude` | Class<? extends Throwable>[] | `{}` | 可重试异常的白/黑名单 |
| `includeNames` / `excludeNames` | String[] | `{}` | 按异常类名过滤 |
| `traversingCauses` | String | `""` | 匹配时沿 cause 链下溯 |
| `timeout` | String | `""` | 重试总时限 |
| `kafkaTemplate` | String | `""` | 指定发送用 KafkaTemplate bean |
| `listenerContainerFactory` | String | `""` | 指定容器工厂 |
| `concurrency` | String | `""` | 重试容器并发 |
| `autoStartDltHandler` | String | `""` | DLT 处理器是否随容器自启 |
| `exceptionBasedDltRouting` | ExceptionBasedDltDestination[] | `{}` | 按异常类型路由到专用 DLT |

## 3. 事务：consume-transform-produce 的 Spring 形态

```yaml
spring:
  kafka:
    producer:
      transaction-id-prefix: agent-tx-   # spring-kafka 自动加实例后缀，杜绝 fencing 冲突
```

```java
@Transactional("kafkaTransactionManager")   // KafkaTransactionManager 由 Boot 自动装配
@KafkaListener(topics = "agent.session.events", groupId = "session-projection")
public void project(AgentEvent event, ConsumerRecord<String, AgentEvent> rec) {
    var state = replayOrLoad(event.sessionId());
    snapshotStore.put(event.sessionId(), apply(state, event));
    kafkaTemplate.send("agent.session.snapshots", event.sessionId(), state);
    // 位移提交由容器在事务内完成——输出与进度原子化（[教程 07-Kafka事件骨干/03-投递语义与事务 §4]）
}
```

注意边界：事务只保证 Kafka 内原子；`snapshotStore` 若是外部 DB，事务包不住它——**DB + Kafka 双写仍走 Outbox**（[教程 07-Kafka事件骨干/03-投递语义与事务 §6]），事务版投影适合"纯 Kafka 输入→纯 Kafka 输出"的管道。

**规格参考（事务装配点，本地实证）**——这张表回答"yaml 键落在哪个类、`@Transactional` 的 qualifier 指向谁"；javap + sources 自 spring-boot-kafka 4.1.0 / spring-kafka 4.1.0：

| 元素 | 实测规格 | 说明 |
|------|---------|------|
| `spring.kafka.producer.transaction-id-prefix` | `KafkaProperties$Producer.transactionIdPrefix`（String，setter/getter 实测存在） | Boot 配置键，开启生产者事务的前缀 |
| `KafkaTransactionManager` | 构造器 `(ProducerFactory<K, V>)`，实现 `KafkaAwareTransactionManager` | Spring 事务管理器实现（org.springframework.kafka.transaction） |
| bean 名 `kafkaTransactionManager` | `KafkaAutoConfiguration`：`@Bean @ConditionalOnProperty("spring.kafka.producer.transaction-id-prefix") @ConditionalOnMissingBean kafkaTransactionManager(ProducerFactory)`（源码级核对） | 前缀配了才装配；`@Transactional("kafkaTransactionManager")` 的 qualifier 即指它 |
| **Boot 自动织入默认容器工厂** | `ConcurrentKafkaListenerContainerFactoryConfigurer.configureContainer` 末行 `map.from(this.transactionManager).to(container::setKafkaAwareTransactionManager)`（spring-boot-kafka 4.1.0 sources 实证） | **配了 transaction-id-prefix 即整库监听容器逐条事务化**——默认容器工厂的每次消费都在 Kafka 事务里，位移提交并入事务；本节场景五 demo 的投影即此形态 |

## 4. reactor-kafka：WebFlux 栈的响应式消费

```java
@Bean
KafkaReceiver<String, AgentEvent> agentEventReceiver() {
    var options = ReceiverOptions.<String, AgentEvent>create(Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, servers,
            ConsumerConfig.GROUP_ID_CONFIG, "audit-pipeline",
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false"))
        .subscription(List.of("agent.tool.audit"))
        .withKeyDeserializer(new StringDeserializer())
        .withValueDeserializer(jsonDeserializer());
    return KafkaReceiver.create(options);
}

// 消费链：poll 线程发射 → boundedElastic 承接重处理 → 手动确认
Flux<ReceiverRecord<String, AgentEvent>> auditFlux =
    KafkaReceiver.create(options).receive()
        .publishOn(Schedulers.boundedElastic())   // 铁律：重活离开 poll 通道
        .concatMap(rec -> auditPipeline.process(rec.value())
            .thenReturn(rec))
        .onErrorResume(DeserializationException.class,
            e -> Mono.empty());                    // 毒消息跳过，防卡流

auditFlux.subscribe(rec ->
    kafkaTemplate.send("audit.enriched", rec.key(), enrich(rec.value()))
        .whenComplete((r, ex) -> { if (ex == null) rec.receiverOffset().commit(); }));
```

**必须刻进肌肉的三条铁律**（WebFlux 语境，呼应 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门] 与 [教程 15-架构师进阶/16-响应式错误处理]）：

1. **reactor-kafka 的发射线程就是它自己的 poll 线程**——`doOnNext` 里做阻塞工作等于在 poll 线程里做阻塞工作（`max.poll.interval.ms` 危机重演）。重活一律 `publishOn(boundedElastic)` 或虚拟线程池承接。
2. **接收器不是每请求一个**——`KafkaReceiver` 建立在长生命周期订阅上，与 Spring 单例 Bean 同生命周期；流断了用 `Flux.defer(() -> receiver.receive())` 包装重启（重试语义参考 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测 §3] 的 retryWhen 纪律）。
3. **虚拟线程的定位**：`spring.threads.virtual.enabled=true` 让 `@KafkaListener` 的阻塞式工具执行（JDBC 工具、遗留 SDK）跑在虚拟线程上——百万级廉价阻塞是它和 boundedElastic 的分工：**事件流管线用 reactor-kafka，事件内的阻塞工具用虚拟线程**，两不误。

> **实证状态（已升格）**：reactor-kafka **1.3.23 jar 已入本地仓库**（含 sources），上方代码关键 API 已 javap 实证——`KafkaReceiver.create(ReceiverOptions)` 与 `receive()`、`ReceiverOptions.create(Map)` / `subscription(Collection)` / `withKeyDeserializer` / `withValueDeserializer`、`ReceiverRecord.receiverOffset()`、`ReceiverOffset.acknowledge()` / `commit():Mono<Void>` 均真实存在（本节 §7 场景为 spring-kafka 容器形态的端到端实跑；reactor-kafka 响应式消费连本地 broker 的实跑不在本批，运行时行为以官方参考为准 [reactor-kafka 官方文档](https://projectreactor.io/docs/kafka/release/reference/)）。代码引用的 `ConsumerConfig` 常量（BOOTSTRAP_SERVERS_CONFIG / GROUP_ID_CONFIG / ENABLE_AUTO_COMMIT_CONFIG）为 kafka-clients 4.2.1 实证存在。

## 5. 可观测：让 Trace 穿过 Kafka

[教程 11-企业级架构主干/03-全链路可观测性] 的 Trace 要跨服务、跨事件继续有效，靠三件事：

1. **客户端指标**：spring-kafka 的 `MicrometerProducerListener` / `MicrometerConsumerListener` 把 kafka-clients JMX 指标桥进 Micrometer——`records-lag-max` 等指标与应用指标同面板。
2. **Observation API**：`KafkaTemplate` 与监听容器开启 observation 后，send/ consume 产生 Span，**trace 上下文经 `DefaultKafkaHeaderMapper` 写入消息 headers（W3C traceparent）**——消费端取出继续父 Span，LLM 调用 → 事件发布 → 下游投影的链路在一个 Trace 里闭环（这正是 [教程 11-企业级架构主干/03-全链路可观测性] gen_ai 语义约定在事件链上的延伸）。
3. **业务语义指标**：DLT 速率、重试耗尽率、每主题 lag 换算的"审计落后分钟数"——第三层 SLO 指标（[教程 07-Kafka事件骨干/08-运维监控与安全 §3]）。

**规格参考（观测装配点，本地实证）**——这张表回答"三件事各自挂在哪个类、哪个配置键上"；javap 自 spring-kafka 4.1.0 / spring-boot-kafka 4.1.0：

| 元素 | 实测规格 | 作用 |
|------|---------|------|
| `MicrometerProducerListener` / `MicrometerConsumerListener` | 构造器 `(MeterRegistry)`，另有带 `List<Tag>` / `TaskScheduler` 的重载（各 4 个） | kafka-clients 指标桥进 Micrometer |
| `ContainerProperties.setObservationEnabled(boolean)` | void | 容器侧开 Observation |
| `spring.kafka.listener.observation-enabled` | `KafkaProperties$Listener.observationEnabled`（boolean） | Boot 配置键（监听容器） |
| `spring.kafka.template.observation-enabled` | `KafkaProperties$Template.observationEnabled`（boolean） | Boot 配置键（KafkaTemplate/send） |
| `DefaultKafkaHeaderMapper` | `org.springframework.kafka.support` 包（jar 内确认存在） | headers 映射（trace 上下文的承载通道） |

## 6. 总装：事件驱动 Agent 平台蓝图

先看数据面组件怎么挂到事件骨干上——每个组件只读写主题：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    GW["SSE 网关<br/>会话接入"] -->|"Outbox 同事务落库→CDC"| T1["agent.commands"]
    T1 --> ORCH["会话编排器<br/>（消费组 agent-workers）"]
    ORCH --> T2["agent.session.events"]
    LLM["LLM 网关"] --> T3["agent.llm.telemetry"]
    TOOL["工具服务<br/>HITL 审批挂起"] --> T4["agent.tool.audit"]
```

再看事件骨干上长出来的衍生消费——投影、快照、计量、归档：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    T2b["agent.session.events"] --> PROJ["投影/审计管道"]
    T2b -.->|"consume-transform-produce 事务"| T6["agent.session.snapshots (compact)"]
    T3b["agent.llm.telemetry"] --> COST["成本计量（Streams 聚合）"]
    T4b["agent.tool.audit"] -->|"分层存储 长留存"| AUD[("审计归档 S3")]
    T5["kb.change.events"] --> VS["向量库同步 Worker"]
```

最后看控制面怎么影响数据面——只通过配置变更事件：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    CP["控制面：策略/配额/租户配置<br/>工具与模型注册表（CDC 分发）"] -.->|"配置变更事件"| DP["数据面各组件<br/>（呼应教程 05-SpringAI核心机制/10-MCP协议）"]
```

三图合看就是总装蓝图的核心断言：**组件之间两两不见面、只认识主题名**（前两图），控制面也只经事件影响数据面（第三图）——解耦到这个程度，平台才具备独立扩缩与灰度能力。

一次任务的旅程（对照 [项目 13] 迭代结构）：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户(SSE)
    participant GW as 会话网关
    participant K as Kafka
    participant O as 编排器(组)
    participant L as LLM网关
    participant T as 工具服务
    participant A as 审计管道

    U->>GW: 发送消息
    GW->>GW: 业务库写会话+命令(同事务)
    Note over GW,K: CDC（Debezium）发布
    GW->>K: agent.commands(key=sessionId)
    K->>O: poll(组内某编排器领取)
    O->>L: 推理请求(观测: traceparent 沿 headers)
    L-->>K: agent.llm.telemetry(成本事件)
    O->>T: 工具执行(经审批:HITL挂起恢复)
    T-->>K: agent.tool.audit(审计事件)
    O->>K: agent.session.events(状态事件)
    K->>A: 投影管道(事务:事件→快照→位移)
    A-->>U: 经快照/T6 支撑的回放与恢复
    Note over O,K: 任意环节崩溃:位移未提交→重放(幂等 eventId)
```

这张蓝图把九篇机制各就各位：网关侧 Outbox 保"库与事件一致"（§6 of 03）；编排器是消费组（§2 of 02），长 LLM 靠分发-处理分离（§6 of 02）；投影管道用事务（§4 of 03）；快照主题压实（§2 of 04）；成本计量是 Streams 窗口聚合（§4 of 06）；知识库同步走 CDC（§3 of 07）；配额与 ACL 在骨干层兜底（§2 of 08）；trace 穿 headers 全链贯通（§5）。**它同时是 [教程 11-企业级架构主干/02-事件驱动Agent架构] 各模式（Event Sourcing/Saga/CQRS）的物理实现**。

## 7. 企业级应用场景

> **本节做什么**：正文回答了"spring-kafka 的容器、AckMode、错误处理、死信、重试、事务、可观测各自怎么配、为什么"；本节回答"真实企业里谁在为这些机制买单、卡在哪、demo 跑起来什么样子"。八个重点场景覆盖本篇全部主技术点——`@KafkaListener`/AckMode、`DefaultErrorHandler` + DLT、`@RetryableTopic`、事务、并发扩容、毒消息、可观测——全部在本机真实 broker 上实跑取证。读完你应该能对任何一条业务流脱口说出：它该配哪种 AckMode、失败走阻塞重试还是非阻塞重试、要不要上事务、trace 怎么穿过去。

> **demo 前置**：本节 demo 直连本地 Kafka broker——`localhost:9092`（Docker 单节点 KRaft：容器名 `kafka`，镜像 `confluentinc/cp-kafka:7.7.1`，无 SASL）。下面所有 curl、控制台与命令行输出都是在这台 broker 上实跑取证的原文（取证实跑时端口临时挂 18085，文档统一写 8081 口径，行为无差别）；offset/分区分配/指标计数等动态值标注「以实测为准」。

### 7.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI Agent 平台·会话命令入口 | 用户消息经 REST 网关进入口，转投编排器消费组异步处理 | 同步调 LLM 把请求线程挂满，峰值一来全站雪崩 | `@KafkaListener` 最小闭环：REST 只管投递、消费组接管处理（§1/场景一） |
| 电商·订单事件管线 | 下单事件驱动发货/积分/通知等多个下游 | 下游一故障就把上游下单链路拖死 | 消费组解耦 + 阻塞重试耗尽进死信（场景三）；保序要求走同分区（§2 抉择） |
| 金融风控·决策事件投影 | 风控结论事件物化到决策读模型 | 位移与输出不对齐，投影回跳或漏记 | consume-transform-produce 容器托管事务（场景五）；出 Kafka 边界仍走 Outbox（[教程 07-Kafka事件骨干/03-投递语义与事务 §6]） |
| LLM 网关·遥测计量管道 | token 计量事件实时聚合成账单 | 一条坏遥测让消费者循环失败，整条计量管道停摆 | 毒消息零重试直达 DLT（场景七）+ 计量事件乱序无害走非阻塞重试（场景四） |
| 物流·轨迹追踪事件 | 扫描枪事件驱动运单轨迹更新 | 扫码密集、处理慢，单线程追不上 | 容器并发扩容：`concurrency ≤ 分区数` 瓜分分区（场景六） |
| 内容平台·审核流水 | 审核结论事件供风控/统计/归档多方消费 | 审核服务发版重启，"消息谁负责"说不清 | 消费组独立位移 + AckMode 语义对照表（§1），发版期间不丢不重 |
| 游戏·玩家行为流水 | 行为事件进风控与活动统计 | 回补历史数据时重复消费 | `auto-offset-reset` 档位选择 + 消费端幂等闸（[教程 07-Kafka事件骨干/03-投递语义与事务 §5]） |
| 政务/医疗·归档合规 | 处方/档案变更事件留存审计 | 审计一条不能丢，失败还必须有案发记录 | 死信留存 + `kafka_dlt-*` 案发头（场景三实证的异常类名/原主题/消费组头） |
| 车联网·控车指令下发 | 控车指令经事件骨干到车端网关 | 指令失败无声丢失 = 安全事故 | 手动确认：业务成功才 `acknowledge()`，失败 seek 重投（场景二） |
| IM/协同·状态同步事件 | 已读/在线状态高频扇出 | 为可丢状态做重试是过度设计，占住处理资源 | AckMode 语义对照：可丢流用默认 BATCH 低成本档（§1 表） |
| 微服务 SaaS·租户配置分发 | 控制面配置变更事件分发到数据面各组件 | 配置必须到达，但重试不能阻塞配置分发主链路 | `@RetryableTopic` 非阻塞重试：主分区不阻塞（场景四） |
| 运营商·计费流水聚合 | 话单事件实时聚合出账 | 计费错一分钱都是事故，输出与进度必须一致 | 事务原子多消息 + 位移并入事务（场景五） |
| 零售·库存快照投影 | 门店库存事件物化实时快照 | "事件谁发的、消费到没有"全链路说不清 | observation 打通 send/consume 两侧指标（场景八） |
| AI Agent 平台·工具审计链路 | 工具调用审计事件要求 Trace 穿过 Kafka 不断 | LLM 调用 → 事件发布 → 投影的 Span 断链 | `observation-enabled` + trace 上下文经 headers 穿透（§5/场景八） |

> **共同判据一眼看穿**：上表全部落点共享同一条决策链——**先问"这条流要的是吞吐还是确定性"**：要吞吐（遥测/状态/统计）→ 默认容器工厂 + 默认 BATCH，失败走 `@RetryableTopic` 非阻塞（场景四）；要确定性（指令/计费/审计）→ MANUAL_IMMEDIATE 手动确认（场景二）+ 死信兜底（场景三）+ 事务（场景五）。再叠加两条：**并发扩容的收益封顶在分区数**（场景六）；**毒消息必须有零重试出口**，否则阻塞重试路线的分区会被它卡死（场景七）。

### 7.2 重点场景 × 基础 demo：照抄就能跑

八个场景覆盖本篇全部主技术点——每个场景配一个**基础 demo**：一个 controller（+ 必要的监听器/容器工厂）+ 几条 curl，全部跑在同一个最小工程上。demo 是**自包含**的：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test66`、启动类 `ApplicationTest66`、路由前缀 `/test66/**`、profile 名与配置文件名 `application-test66.yaml` 逐字一致；工程号本身可以换（本篇 = **test66**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。前置：本地 Kafka broker（`localhost:9092`，见上方 demo 前置）。

**工程依赖（需在 pom.xml 中添加**——版本由 Boot 4.1.0 BOM 托管，`mvn dependency:tree` 实证解析为 spring-kafka 4.1.0 / kafka-clients 4.2.1）：

```xml
<!-- HTTP 出口：REST 触发发送/查询（MVC 请求线程上 join 等回执，阻塞落在请求线程） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
</dependency>
<!-- spring-kafka 本体：容器/注解/错误处理/事务 -->
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
</dependency>
<!-- Boot 4 起自动配置按模块拆分：KafkaTemplate/@KafkaListener/事务管理器等自动装配在这里——
     只引 spring-kafka 不激活 KafkaAutoConfiguration，启动报 required a bean 'KafkaTemplate' -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-kafka</artifactId>
</dependency>
<!-- 场景八：actuator 指标出口（连带 micrometer-core，Kafka 客户端指标自动桥进来） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<!-- 场景七：spring-kafka 4.1.0 的 JsonDeserializer 仍是 Jackson 2（fasterxml）实现且该依赖标记
     optional——用到它必须显式声明（2.21.4 = spring-kafka 4.1.0 构建所用版本，pom 实证） -->
<dependency>
    <groupId>com.fasterxml.jackson.core</groupId>
    <artifactId>jackson-databind</artifactId>
    <version>2.21.4</version>
</dependency>
```

demo 骨架目录树（八个场景共用这一个工程，骨架在下文建好，场景里只加各自的 controller / listener / config）：

```text
src/main/java/test/test66/
├── ApplicationTest66.java          # 启动类：挂 profile test66（下文给出全文）
├── model/
│   └── OrderPayload.java           # 场景七：JSON 载荷目标类型（场景七全文）
├── support/
│   ├── DemoTopics.java             # 主题名常量：test66- 前缀集中一处（下文给出全文）
│   ├── TopicConfig.java            # 显式建全部主题（含死信主题；下文给出全文）
│   └── ProcessAttempts.java        # 按业务键的重试台账（场景二/三/五共用；下文给出全文）
├── config/
│   ├── DltContainerConfig.java     # 场景三：死信容器工厂（场景三全文）
│   ├── TxContainerConfig.java      # 场景五：事务容器工厂（场景五全文）
│   └── PoisonContainerConfig.java  # 场景七：毒消息容器工厂 + 专用死信模板（场景七全文）
├── listener/
│   ├── LoopListener.java           # 场景一：最小闭环（场景一全文）
│   ├── ManualAckListener.java      # 场景二：手动确认重投序列（场景二全文）
│   ├── DltListener.java            # 场景三：死信工作监听器（场景三全文）
│   ├── RetryableListener.java      # 场景四：非阻塞重试 + @DltHandler（场景四全文）
│   ├── TxProjectorListener.java    # 场景五：事务投影（场景五全文）
│   ├── ScaleListener.java          # 场景六：并发扩容双线程（场景六全文）
│   ├── PoisonListener.java         # 场景七：毒消息监听器（场景七全文）
│   └── ObsListener.java            # 场景八：观测监听器（场景八全文）
└── controller/
    ├── LoopController.java         # 场景一：REST 触发发送（场景一全文）
    ├── ManualAckController.java    # 场景二：投递任务并清台账（场景二全文）
    ├── DltController.java          # 场景三：投毒丸订单（场景三全文）
    ├── RetryController.java        # 场景四：投遥测事件（场景四全文）
    ├── TxController.java           # 场景五：事务原子多消息 + 投影输入（场景五全文）
    ├── ScaleController.java        # 场景六：突发 n 条工单（场景六全文）
    ├── PoisonController.java       # 场景七：原始文本透传（场景七全文）
    └── ObsController.java          # 场景八：发送并指路指标出口（场景八全文）
src/main/resources/
└── application-test66.yaml         # profile 配置（下文给出全文）
```

启动类全文：

```java
// test/test66/ApplicationTest66.java —— profile 与配置文件名逐字自洽
package test.test66;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 07 夹 09 篇·企业级场景基础 demo（Spring 集成与 Agent 事件驱动落地）
 * 场景一 最小闭环 / 场景二 手动确认 / 场景三 阻塞重试死信 / 场景四 非阻塞重试
 * 场景五 事务 / 场景六 并发扩容 / 场景七 毒消息 / 场景八 可观测
 */
@SpringBootApplication
public class ApplicationTest66 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest66.class);
        application.setAdditionalProfiles("test66");   // 挂上 application-test66.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test66.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——Kafka 自动装配刻意**不在**排除清单里，本 demo 就运行在 Kafka 之上；事务前缀与观测开关都是后文场景要用到的键）：

```yaml
server:
  port: 8081
spring:
  application:
    name: test66
  kafka:
    bootstrap-servers: localhost:9092      # 本地 Docker 单节点 KRaft broker（容器名 kafka）
    consumer:
      auto-offset-reset: latest            # 只吃本 demo 启动后新进的消息，不吃 broker 历史
    producer:
      transaction-id-prefix: test66-tx-    # 场景五：事务模板前缀；Boot 同时自动装配 kafkaTransactionManager 并织入默认容器工厂（§3 规格表）
    template:
      allow-non-transactional: true        # 其余场景的普通 send 走非事务通道——不配这行，事务模板外裸 send 抛 IllegalStateException（[教程 07-Kafka事件骨干/03-投递语义与事务 §3.4] 实证的坑）
      observation-enabled: true            # 场景八：send 产生 Observation
    listener:
      observation-enabled: true            # 场景八：consume 产生 Observation
  autoconfigure:
    exclude:
      # Kafka 自动装配刻意不在排除清单里——本 demo 就运行在 Kafka 之上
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
management:
  endpoints:
    web:
      exposure:
        include: metrics,health            # 场景八：暴露 actuator 指标出口
```

`support/DemoTopics.java`（全文；`test66-` 前缀避免与 broker 上其他主题串线，清理 demo 痕迹时按前缀 `kafka-topics --delete` 即可）：

```java
// test/test66/support/DemoTopics.java —— 新文件，照抄即用
package test.test66.support;

/**
 * demo 全部主题名集中一处：test66- 前缀避免与 broker 上其他主题串线，
 * 清理 demo 痕迹 = 按前缀 kafka-topics --delete 一条命令的事
 */
public final class DemoTopics {
    private DemoTopics() {
    }

    public static final String LOOP = "test66-loop";            // 场景一：最小闭环
    public static final String MANUAL = "test66-manual";        // 场景二：手动确认
    public static final String DLT_WORK = "test66-dlt-work";    // 场景三：死信工作主题
    public static final String DLT_PARK = "test66-dlt-work-dlt";// 场景三：死信主题（中划线命名，显式建——框架不替你建）
    public static final String RETRY = "test66-retry";          // 场景四：非阻塞重试（retry/dlt 主题由框架自动建）
    public static final String TX_ATOM = "test66-tx-atom";      // 场景五：事务原子多消息
    public static final String TX_IN = "test66-tx-in";          // 场景五：投影输入
    public static final String TX_AUDIT = "test66-tx-audit";    // 场景五：投影输出（审计流）
    public static final String TX_IN_DLT = "test66-tx-in-dlt";  // 场景五：投影死信
    public static final String SCALE = "test66-scale";          // 场景六：并发扩容（2 分区）
    public static final String POISON = "test66-poison";        // 场景七：毒消息工作主题
    public static final String POISON_DLT = "test66-poison-dlt";// 场景七：毒消息死信
    public static final String OBS = "test66-obs";              // 场景八：可观测
}
```

`support/TopicConfig.java`（全文；显式建主题——**死信主题必须自己建**，`DeadLetterPublishingRecoverer` 不会替你建 `<topic>-dlt`，死信目标不存在时发布失败、毒丸卡分区，[教程 07-Kafka事件骨干/03-投递语义与事务 §7 场景六] 实证过这个坑）：

```java
// test/test66/support/TopicConfig.java —— 新文件，照抄即用
package test.test66.support;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 显式建主题：KafkaAdmin 由 Boot 自动装配，启动时创建这里声明的全部 NewTopic。
 * 死信主题必须自己建——DeadLetterPublishingRecoverer 不会替你建 <topic>-dlt
 * （死信目标不存在时发布失败、毒丸卡分区，03 篇实证过这个坑）。
 */
@Configuration
public class TopicConfig {

    @Bean public NewTopic loopTopic()   { return new NewTopic(DemoTopics.LOOP, 1, (short) 1); }
    @Bean public NewTopic manualTopic() { return new NewTopic(DemoTopics.MANUAL, 1, (short) 1); }
    @Bean public NewTopic dltWorkTopic(){ return new NewTopic(DemoTopics.DLT_WORK, 1, (short) 1); }
    @Bean public NewTopic dltParkTopic(){ return new NewTopic(DemoTopics.DLT_PARK, 1, (short) 1); }
    @Bean public NewTopic retryTopic()  { return new NewTopic(DemoTopics.RETRY, 1, (short) 1); }
    @Bean public NewTopic txAtomTopic() { return new NewTopic(DemoTopics.TX_ATOM, 1, (short) 1); }
    @Bean public NewTopic txInTopic()   { return new NewTopic(DemoTopics.TX_IN, 1, (short) 1); }
    @Bean public NewTopic txAuditTopic(){ return new NewTopic(DemoTopics.TX_AUDIT, 1, (short) 1); }
    @Bean public NewTopic txInDltTopic(){ return new NewTopic(DemoTopics.TX_IN_DLT, 1, (short) 1); }
    @Bean public NewTopic scaleTopic()  { return new NewTopic(DemoTopics.SCALE, 2, (short) 1); } // 2 分区给 concurrency=2 瓜分
    @Bean public NewTopic poisonTopic() { return new NewTopic(DemoTopics.POISON, 1, (short) 1); }
    @Bean public NewTopic poisonDlt()   { return new NewTopic(DemoTopics.POISON_DLT, 1, (short) 1); }
    @Bean public NewTopic obsTopic()    { return new NewTopic(DemoTopics.OBS, 1, (short) 1); }
}
```

`support/ProcessAttempts.java`（全文；场景二/三/五共用的"处理到第几次"台账——demo 用它构造**可复现的失败序列**，否则演示"第几次失败"只能靠运气）：

```java
// test/test66/support/ProcessAttempts.java —— 新文件，照抄即用
package test.test66.support;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * 按业务键累计"处理到第几次"的内存台账——demo 用它构造"前两次失败、第三次成功"的可观测序列。
 * 生产里的等价物是 Redis/DB 里的重试计数，或框架自己的重试簿记（如场景三 DefaultErrorHandler 的失败计数）。
 */
@Component
public class ProcessAttempts {

    private final Map<String, AtomicInteger> ledger = new ConcurrentHashMap<>();

    public int nextAttempt(String key) {
        return ledger.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
    }

    public void reset(String key) {
        ledger.remove(key);
    }
}
```

**场景一：AI Agent 平台·会话命令最小闭环——REST 只管投递，消费组接管处理**

- **业务现场**：用户消息先进 REST 网关，网关把命令投到 Kafka，编排器消费组异步取用调 LLM。
- **痛点**：同步链路里请求线程被 LLM 调用挂满，峰值一来全站雪崩；命令的接收与处理必须解耦。
- **落点**：§1 的最小监听器形态——`@KafkaListener` + `KafkaTemplate` 的最小闭环；demo 用 4.1 新增的注解属性 `ackMode = "RECORD"`（一行规格：`@KafkaListener.ackMode():String`，javap 实证存在，直接在注解上设 AckMode，经 `ContainerProperties.setAckMode` 生效——正文 §1 规格表）逐条验证"处理完即提交"。

`controller/LoopController.java` 全文：

```java
// test/test66/controller/LoopController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;

/** 场景一：REST 入口 → KafkaTemplate 发送 → 监听器消费的最小闭环 */
@RestController
@RequestMapping("/test66/loop")
public class LoopController {

    private final KafkaTemplate<String, String> template;

    public LoopController(KafkaTemplate<String, String> template) {
        this.template = template;
    }

    @PostMapping("/order")
    public Map<String, Object> order(@RequestParam String orderId, @RequestParam double amount) {
        template.send(DemoTopics.LOOP, orderId, "订单:" + orderId + ",金额:" + amount).join();
        return Map.of("已发送", "topic=" + DemoTopics.LOOP + ", key=" + orderId,
                "提示", "控制台看监听器输出");
    }
}
```

`listener/LoopListener.java` 全文：

```java
// test/test66/listener/LoopListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;

/**
 * 场景一：最小闭环。ackMode = "RECORD" 直接写在注解上（spring-kafka 4.1 新增的注解属性，
 * 正文 §1 规格表）——每条处理完即提交位移。
 */
@Component
public class LoopListener {

    @KafkaListener(id = "test66Loop", topics = DemoTopics.LOOP, groupId = "test66-workers",
            ackMode = "RECORD")
    public void onOrder(ConsumerRecord<String, String> record) {
        System.out.println("[最小闭环] 收到订单: key=" + record.key() + " payload=" + record.value()
                + " partition=" + record.partition() + " offset=" + record.offset());
    }
}
```

✅ **跑一下**（应用启动后 curl 一发，控制台即见消费输出）：

```bash
curl -X POST "http://localhost:8081/test66/loop/order?orderId=ORD-1001&amount=299.5"
```

curl 预期输出（JSON 键序以实测为准，字段结构确定）：

```
{"提示":"控制台看监听器输出","已发送":"topic=test66-loop, key=ORD-1001"}
```

控制台预期输出（offset/partition 为动态值，以实测为准）：

```
[最小闭环] 收到订单: key=ORD-1001 payload=订单:ORD-1001,金额:299.5 partition=0 offset=0
```

curl 返回时发送回执已拿到（`.join()` 等到了 broker ack），控制台随即出现监听器输出——**REST 线程只负责投递、处理交给消费组**的解耦形态在你眼前成立。把这条 curl 连打十次，控制台出十行、请求全部毫秒级返回——LLM 调用（重活）在监听器里做，不占请求线程。

**场景二：工单平台·手动确认——确认时机与业务结果对齐**

- **业务现场**：工单处理要调下游系统（设备工单派发、库存锁定），失败必须重投而不是丢。
- **痛点**：默认 BATCH 档"poll 一批就提交"——处理失败的那条也被提交了，等于静默丢失；`MANUAL_IMMEDIATE` 下确认动作必须和业务结果显式对齐（§1 表："Agent 服务推荐"档）。
- **落点**：§1/§2 的手动确认语义——业务成功才 `acknowledge()`；失败抛异常让容器 seek 重投。demo 用台账构造"前两次失败、第三次成功"，让**重投序列**肉眼可见。

`controller/ManualAckController.java` 全文：

```java
// test/test66/controller/ManualAckController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/** 场景二：投递任务前清台账，让"前两次失败、第三次成功"序列可复现 */
@RestController
@RequestMapping("/test66/manual")
public class ManualAckController {

    private final KafkaTemplate<String, String> template;
    private final ProcessAttempts attempts;

    public ManualAckController(KafkaTemplate<String, String> template, ProcessAttempts attempts) {
        this.template = template;
        this.attempts = attempts;
    }

    @PostMapping("/task")
    public Map<String, Object> task(@RequestParam String taskId) {
        attempts.reset("manual:" + taskId);
        template.send(DemoTopics.MANUAL, taskId, "任务:" + taskId).join();
        return Map.of("已投递", taskId, "提示", "前两次处理会失败，观察控制台重投序列");
    }
}
```

`listener/ManualAckListener.java` 全文：

```java
// test/test66/listener/ManualAckListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/**
 * 场景二：手动确认。MANUAL_IMMEDIATE + Acknowledgment——确认时机由业务结果决定：
 * 前两次抛异常（模拟下游闪断）→ 容器 seek 重投；第三次成功才 acknowledge()。
 */
@Component
public class ManualAckListener {

    private final ProcessAttempts attempts;

    public ManualAckListener(ProcessAttempts attempts) {
        this.attempts = attempts;
    }

    @KafkaListener(id = "test66Manual", topics = DemoTopics.MANUAL, groupId = "test66-workers",
            ackMode = "MANUAL_IMMEDIATE")
    public void onTask(ConsumerRecord<String, String> record, Acknowledgment ack) {
        int attempt = attempts.nextAttempt("manual:" + record.key());
        if (attempt < 3) {
            System.out.println("[手动确认] 第" + attempt + "次处理 " + record.value()
                    + " -> 失败(下游闪断)，不确认位移");
            throw new IllegalStateException("模拟下游闪断：attempt=" + attempt);
        }
        System.out.println("[手动确认] 第" + attempt + "次处理 " + record.value()
                + " -> 成功，acknowledge() 确认位移");
        ack.acknowledge();
    }
}
```

✅ **跑一下**：

```bash
curl -X POST "http://localhost:8081/test66/manual/task?taskId=T-2001"
```

curl 预期输出：

```
{"已投递":"T-2001","提示":"前两次处理会失败，观察控制台重投序列"}
```

控制台预期输出（**一条消息三次投递的全序列**——这就是"失败不确认位移"的实相）：

```
[手动确认] 第1次处理 任务:T-2001 -> 失败(下游闪断)，不确认位移
[手动确认] 第2次处理 任务:T-2001 -> 失败(下游闪断)，不确认位移
[手动确认] 第3次处理 任务:T-2001 -> 成功，acknowledge() 确认位移
```

三次输出对应**同一条 Kafka 记录的三次投递**：前两次监听器抛异常、`acknowledge()` 没执行，容器把位移 seek 回去原消息重投；第三次业务成功才确认。对照 §1 表想一层：如果这里是默认 BATCH，第一次失败时位移照样随批提交——这条工单就静默丢了。这正是"确认时机与业务结果对齐"的全部含义。

**场景三：电商·毒丸订单死信分流——阻塞重试耗尽，案发信息随死信留档**

- **业务现场**：订单事件下游订了发货/积分/通知三个消费组，其中一条 schema 破损的"毒丸"混了进来。
- **痛点**：毒丸怎么重试都过不去——没有死信分流，它把分区卡死，后面的正常订单全部堆在后面出不来。
- **落点**：§2 的 `DefaultErrorHandler` + `DeadLetterPublishingRecoverer`——可重试的失败按退避重试，**耗尽后原载荷连同 `kafka_dlt-*` 案发头投进 `<topic>-dlt`**，位移推进过毒丸，分区继续流动。

一行规格（支撑知识点）：`FixedBackOff(long interval, long maxAttempts)`（`org.springframework.util.backoff`，spring-core 7.0.8 javap 实证）：失败后固定 `interval` 毫秒再试，最多重试 `maxAttempts` 次。demo 选它是为了**把重试序列压进 1 秒内可肉眼看完**；生产常用 §2 规格表的 `ExponentialBackOffWithMaxRetries`（指数退避）。

`config/DltContainerConfig.java` 全文：

```java
// test/test66/config/DltContainerConfig.java —— 新文件，照抄即用
package test.test66.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 场景三的容器工厂：同分区阻塞重试 + 死信。
 * FixedBackOff(200, 2) = 失败后等 200ms 再试，最多重试 2 次（demo 加速版；
 * 生产常用 ExponentialBackOffWithMaxRetries 做指数退避，见正文 §2 规格表）。
 * 重试耗尽 → DeadLetterPublishingRecoverer 把原载荷连同 DLT_* 异常头投递到 <topic>-dlt。
 */
@Configuration
public class DltContainerConfig {

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> dltFactory(
            ConsumerFactory<String, String> consumerFactory,
            KafkaTemplate<String, String> template) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumerFactory);
        var recoverer = new DeadLetterPublishingRecoverer(template); // 默认目标解析器：<topic>-dlt（中划线）
        factory.setCommonErrorHandler(new DefaultErrorHandler(recoverer, new FixedBackOff(200, 2)));
        return factory;
    }
}
```

`controller/DltController.java` 全文：

```java
// test/test66/controller/DltController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/** 场景三：投一条永远失败的消息，观察"3 次尝试 → 死信落盘" */
@RestController
@RequestMapping("/test66/dlt")
public class DltController {

    private final KafkaTemplate<String, String> template;
    private final ProcessAttempts attempts;

    public DltController(KafkaTemplate<String, String> template, ProcessAttempts attempts) {
        this.template = template;
        this.attempts = attempts;
    }

    @PostMapping("/poison")
    public Map<String, Object> poison(@RequestParam String orderId) {
        attempts.reset("dlt:" + orderId);
        template.send(DemoTopics.DLT_WORK, orderId, "毒丸订单:" + orderId + ":fail").join();
        return Map.of("已投递", DemoTopics.DLT_WORK,
                "死信去向", DemoTopics.DLT_PARK + "（用 kafka-console-consumer 验证落盘）");
    }
}
```

`listener/DltListener.java` 全文：

```java
// test/test66/listener/DltListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/**
 * 场景三：阻塞重试耗尽 → 死信。含 "fail" 的载荷永远处理失败，
 * 耗尽（FixedBackOff(200,2) 后共 3 次尝试）后被 recoverer 投入 test66-dlt-work-dlt。
 */
@Component
public class DltListener {

    private final ProcessAttempts attempts;

    public DltListener(ProcessAttempts attempts) {
        this.attempts = attempts;
    }

    @KafkaListener(id = "test66Dlt", topics = DemoTopics.DLT_WORK, groupId = "test66-workers",
            containerFactory = "dltFactory")
    public void onEvent(ConsumerRecord<String, String> record) {
        int attempt = attempts.nextAttempt("dlt:" + record.key());
        if (record.value().contains("fail")) {
            System.out.println("[死信] 第" + attempt + "次处理 " + record.value() + " -> 失败，退避后重试");
            throw new IllegalArgumentException("该消息永远处理失败（模拟 schema 破损）");
        }
        System.out.println("[死信] " + record.value() + " 处理成功");
    }
}
```

✅ **跑一下**（curl 触发，然后命令行出口验证死信落盘——死信主题的读法见 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念 §2] 的 console-consumer 用法）：

```bash
curl -X POST "http://localhost:8081/test66/dlt/poison?orderId=PO-1"
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-dlt-work-dlt --from-beginning --timeout-ms 6000
```

curl 预期输出：

```
{"死信去向":"test66-dlt-work-dlt（用 kafka-console-consumer 验证落盘）","已投递":"test66-dlt-work"}
```

控制台预期输出（共 3 次 = 首次 + FixedBackOff(200,2) 的 2 次重试）：

```
[死信] 第1次处理 毒丸订单:PO-1:fail -> 失败，退避后重试
[死信] 第2次处理 毒丸订单:PO-1:fail -> 失败，退避后重试
[死信] 第3次处理 毒丸订单:PO-1:fail -> 失败，退避后重试
```

命令行出口——死信主题里的原载荷（与正文 §2 实证警示对照：目标确实是**中划线**的 `test66-dlt-work-dlt`）：

```
毒丸订单:PO-1:fail
```

再加一个 `--property print.headers=true` 看死信头——**案发信息全在头上**（实跑输出很长，下面是截取的确定性字段，stacktrace 头省略，以实测为准）：

```
kafka_dlt-exception-fqcn:org.springframework.kafka.listener.ListenerExecutionFailedException,kafka_dlt-exception-cause-fqcn:java.lang.IllegalArgumentException,kafka_dlt-exception-message:...该消息永远处理失败（模拟 schema 破损）,kafka_dlt-original-topic:test66-dlt-work,kafka_dlt-original-consumer-group:test66-workers	毒丸订单:PO-1:fail
```

三个出口合起来读：监听器侧看到"重试 3 次全部失败"，死信主题侧看到"原载荷一字不差落盘"，死信头侧看到"哪个异常、哪条消息、哪个消费组办的案"——运维接手死信处置需要的三样证据一次齐活。分区没有被毒丸卡住：位移已推进，后续订单正常流动。

**场景四：内容平台·租户配置分发·非阻塞重试——主分区不阻塞，@DltHandler 兜底**

- **业务现场**：遥测/配置分发类事件——失败要重试，但**主分区不能停**（同一条事件反复试，后面的事件全堵住，SaaS 配置变更就发不出去）。
- **痛点**：场景三的阻塞重试期间该分区消息堆积、顺序是保住了，但遥测/配置类**乱序无害**——为它们牺牲吞吐不值。
- **落点**：§2 的 `@RetryableTopic` 非阻塞重试——失败记录转投重试主题，主分区继续流动，耗尽后 `@DltHandler` 兜底。

`controller/RetryController.java` 全文：

```java
// test/test66/controller/RetryController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/** 场景四：投一条遥测事件，观察"主分区不阻塞，重试主题流转，@DltHandler 兜底" */
@RestController
@RequestMapping("/test66/retry")
public class RetryController {

    private final KafkaTemplate<String, String> template;
    private final ProcessAttempts attempts;

    public RetryController(KafkaTemplate<String, String> template, ProcessAttempts attempts) {
        this.template = template;
        this.attempts = attempts;
    }

    @PostMapping("/telemetry")
    public Map<String, Object> telemetry(@RequestParam String event) {
        attempts.reset("retry:" + event);
        template.send(DemoTopics.RETRY, event, "遥测:" + event).join();
        return Map.of("已投递", DemoTopics.RETRY,
                "提示", "curl 立即返回——主分区不阻塞；控制台看重试主题流转与 @DltHandler 兜底");
    }
}
```

`listener/RetryableListener.java` 全文（`@RetryableTopic` 与 `@KafkaListener` 叠在同一个方法上，`@DltHandler` 单独标在兜底方法上）：

```java
// test/test66/listener/RetryableListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.BackOff;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.retrytopic.SameIntervalTopicReuseStrategy;
import org.springframework.kafka.retrytopic.TopicSuffixingStrategy;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/**
 * 场景四：非阻塞重试。attempts=3 + @BackOff(delay=200) 固定间隔 →
 * 两次重试共用一个重试主题（同间隔复用单主题），耗尽后 @DltHandler 兜底——主分区不阻塞。
 */
@Component
public class RetryableListener {

    private final ProcessAttempts attempts;

    public RetryableListener(ProcessAttempts attempts) {
        this.attempts = attempts;
    }

    @RetryableTopic(
            attempts = "3",
            backOff = @BackOff(delay = 200),
            topicSuffixingStrategy = TopicSuffixingStrategy.SUFFIX_WITH_DELAY_VALUE,
            sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC)
    @KafkaListener(id = "test66Retry", topics = DemoTopics.RETRY, groupId = "test66-workers")
    public void onTelemetry(ConsumerRecord<String, String> record) {
        int attempt = attempts.nextAttempt("retry:" + record.key());
        System.out.println("[非阻塞重试] 第" + attempt + "次处理 " + record.value() + " -> 失败，转投重试主题");
        throw new IllegalStateException("模拟持续失败（下游故障中）");
    }

    @DltHandler
    public void onDlt(ConsumerRecord<String, String> record) {
        System.out.println("[非阻塞重试] 重试耗尽，@DltHandler 兜底: " + record.value());
    }
}
```

✅ **跑一下**（先看框架自动建的重试/死信主题，再触发流转）：

```bash
docker exec kafka kafka-topics --bootstrap-server localhost:9092 --list | grep test66-retry
curl -X POST "http://localhost:8081/test66/retry/telemetry?event=tel-1"
```

kafka-topics 预期输出（`@RetryableTopic` 的 `autoCreateTopics` 默认 true——框架启动时经 KafkaAdmin 建好重试/死信主题；**单延迟档下主题名实测不带延迟数字**）：

```
test66-retry
test66-retry-dlt
test66-retry-retry
```

curl 预期输出（**立即返回**——这就是"非阻塞"：失败重投发生在后台的重试主题之间，不占主分区）：

```
{"已投递":"test66-retry","提示":"curl 立即返回——主分区不阻塞；控制台看重试主题流转与 @DltHandler 兜底"}
```

控制台预期输出（3 次处理发生在"主主题 → 重试主题"的两次转投之后，间隔 200ms）：

```
[非阻塞重试] 第1次处理 遥测:tel-1 -> 失败，转投重试主题
[非阻塞重试] 第2次处理 遥测:tel-1 -> 失败，转投重试主题
[非阻塞重试] 第3次处理 遥测:tel-1 -> 失败，转投重试主题
[非阻塞重试] 重试耗尽，@DltHandler 兜底: 遥测:tel-1
```

把 demo 的 `@BackOff(delay = 200)` 换成多延迟档 `@BackOff(delay = 200, multiplier = 2.0)`（attempts 不变）再跑一次，kafka-topics 名单实测变为 `test66-retry2-retry-200` + `test66-retry2-retry-400`——**延迟数字出现在主题名里**（这正是 §2 表里 `topicSuffixingStrategy = SUFFIX_WITH_DELAY_VALUE` 的实相：单一延迟档复用单主题、多延迟档一档一个主题）。与场景三对照记忆：**顺序敏感选阻塞重试（同分区），吞吐敏感选非阻塞重试（换主题）**。

**场景五：运营商计费/金融投影·事务——多条消息同生共死，位移并入事务**

- **业务现场**：话单/会话事件消费后要"同时"产出多条下游消息（扣减 + 发货、事件 + 快照），且消费进度必须与产出对齐。
- **痛点**：两条消息第一条发出成功、第二条中途崩溃——下游状态永久劈叉；位移先提交、输出后失败——重启后这批事件永久丢失。
- **落点**：§3 的事务形态——demo 分两半：`executeInTransaction` 验证**生产侧原子多消息**；`txFactory`（`setKafkaAwareTransactionManager`，javap 实证存在，§3 规格表补行）验证 **consume-transform-produce**：位移提交、审计输出、死信发布三者并入同一事务。

`config/TxContainerConfig.java` 全文：

```java
// test/test66/config/TxContainerConfig.java —— 新文件，照抄即用
package test.test66.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.transaction.KafkaAwareTransactionManager;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 场景五的容器工厂：容器托管事务（consume-transform-produce）。
 * setKafkaAwareTransactionManager = 每条记录一个 Kafka 事务，位移提交并入事务——
 * "消费进度 + 投影输出 + 死信发布"三者要么一起可见、要么一起不可见。
 * （Boot 对默认容器工厂会自动做同一件事：yaml 配了 transaction-id-prefix 时，
 * ConcurrentKafkaListenerContainerFactoryConfigurer 源码级织入，见正文 §3 规格表。）
 */
@Configuration
public class TxContainerConfig {

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> txFactory(
            ConsumerFactory<String, String> consumerFactory,
            KafkaTemplate<String, String> template,
            KafkaAwareTransactionManager<?, ?> kafkaTransactionManager) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumerFactory);
        factory.getContainerProperties().setKafkaAwareTransactionManager(kafkaTransactionManager);
        // 事务内错误处理：重试 1 次后耗尽 → DLT 发布发生在同一事务里，与位移一起原子提交
        factory.setCommonErrorHandler(new DefaultErrorHandler(
                new DeadLetterPublishingRecoverer(template), new FixedBackOff(200, 1)));
        return factory;
    }
}
```

`controller/TxController.java` 全文：

```java
// test/test66/controller/TxController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;

/**
 * 场景五：executeInTransaction 演示"多条消息同生共死"；
 * /event 则喂投影监听器演示 consume-transform-produce。
 */
@RestController
@RequestMapping("/test66/tx")
public class TxController {

    private final KafkaTemplate<String, String> template;

    public TxController(KafkaTemplate<String, String> template) {
        this.template = template;
    }

    /** 原子多消息：两条 send 在同一事务里，fail=true 时第二条之前抛异常 → 两条全体回滚 */
    @PostMapping("/produce")
    public Map<String, Object> produce(@RequestParam(defaultValue = "false") boolean fail) {
        try {
            return template.executeInTransaction(ops -> {
                ops.send(DemoTopics.TX_ATOM, "e1", "第一步:扣减 e1").join();
                ops.send(DemoTopics.TX_ATOM, "e2", "第二步:发货 e2").join();
                if (fail) {
                    throw new IllegalStateException("模拟发货失败，事务回滚");
                }
                return Map.of("结果", "两条事件已同事务提交", "验证", "console-consumer 加 --isolation-level read_committed");
            });
        } catch (Exception e) {
            return Map.of("结果", "事务已回滚：两条消息全体不可见", "原因", String.valueOf(e.getMessage()));
        }
    }

    /** 喂投影监听器：sid=bad 开头的负载会处理失败（走死信），其余正常投影 */
    @PostMapping("/event")
    public Map<String, Object> event(@RequestParam String sid) {
        template.send(DemoTopics.TX_IN, sid, sid + ":会话事件").join();
        return Map.of("已投递", DemoTopics.TX_IN, "sid", sid);
    }
}
```

`listener/TxProjectorListener.java` 全文：

```java
// test/test66/listener/TxProjectorListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;
import test.test66.support.ProcessAttempts;

/**
 * 场景五：consume-transform-produce 投影。容器托管事务（txFactory）下：
 * 正常事件 → send 审计 + 位移提交同事务；坏事件 → 重试耗尽 → DLT 发布与位移同事务原子提交，
 * 输出主题（test66-tx-audit）零污染。
 */
@Component
public class TxProjectorListener {

    private final KafkaTemplate<String, String> template;
    private final ProcessAttempts attempts;

    public TxProjectorListener(KafkaTemplate<String, String> template, ProcessAttempts attempts) {
        this.template = template;
        this.attempts = attempts;
    }

    @KafkaListener(id = "test66TxProjector", topics = DemoTopics.TX_IN, groupId = "test66-tx-projector",
            containerFactory = "txFactory")
    public void project(ConsumerRecord<String, String> record) {
        if (record.value().startsWith("bad")) {
            int attempt = attempts.nextAttempt("tx:" + record.key());
            System.out.println("[投影] 第" + attempt + "次处理 " + record.value() + " -> 失败，退避后重试");
            throw new IllegalStateException("模拟投影失败（坏事件无法物化）");
        }
        template.send(DemoTopics.TX_AUDIT, record.key(), "审计:" + record.value()).join();
        System.out.println("[投影] 已在事务内提交审计: " + record.value());
    }
}
```

✅ **跑一下**（abort 与 commit 两个分支 + 两种隔离级别的可见性对照）：

```bash
# ① abort 分支：第二条 send 之后抛异常 → 两条全体回滚
curl -X POST "http://localhost:8081/test66/tx/produce?fail=true"
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-tx-atom --from-beginning --isolation-level read_committed --timeout-ms 6000
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-tx-atom --from-beginning --timeout-ms 6000
# ② commit 分支：不抛异常 → 两条全体可见
curl -X POST "http://localhost:8081/test66/tx/produce"
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-tx-atom --from-beginning --isolation-level read_committed --timeout-ms 6000
```

① abort 分支 curl 预期输出，其后 read_committed **空**（回滚的消息提交方看不见）、read_uncommitted **有**（物理写在日志里，只是回滚标记挡住了提交方视角）：

```
{"原因":"模拟发货失败，事务回滚","结果":"事务已回滚：两条消息全体不可见"}
第一步:扣减 e1
第二步:发货 e2
```

② commit 分支 curl 预期输出，其后 read_committed 全量 2 条：

```
{"结果":"两条事件已同事务提交","验证":"console-consumer 加 --isolation-level read_committed"}
第一步:扣减 e1
第二步:发货 e2
```

再跑 consume-transform-produce（好事件投影、坏事件进死信）：

```bash
curl -X POST "http://localhost:8081/test66/tx/event?sid=s5"
curl -X POST "http://localhost:8081/test66/tx/event?sid=bad-s4"
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-tx-audit --from-beginning --isolation-level read_committed --timeout-ms 6000
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-tx-in-dlt --from-beginning --timeout-ms 6000
```

控制台预期输出（坏事件 2 次尝试 = 首次 + FixedBackOff(200,1) 的 1 次重试，然后进死信、位移提交、不再重投）：

```
[投影] 已在事务内提交审计: s5:会话事件
[投影] 第1次处理 bad-s4:会话事件 -> 失败，退避后重试
[投影] 第2次处理 bad-s4:会话事件 -> 失败，退避后重试
```

两个主题的命令行出口——审计流只有好事件（坏事件**零污染**），死信只有坏事件：

```
审计:s5:会话事件
```

```
bad-s4:会话事件
```

三个证据合起来读：abort 分支里 read_committed 与 read_uncommitted 的差集就是"事务回滚"的物理实相；投影侧"审计流干净 + 死信有案 + 控制台不再重投"说明位移与死信发布在同一事务里原子提交了。对照 §3 的边界提醒：这里全链都在 Kafka 内——`snapshotStore` 若换成了外部 DB，事务就包不住它了，双写仍走 Outbox（[教程 07-Kafka事件骨干/03-投递语义与事务 §6]）。

**场景六：物流·消费组并发扩容——concurrency=2 双线程瓜分 2 分区**

- **业务现场**：扫码枪事件密集上报，单消费者追不上生产速率，lag 持续上涨。
- **痛点**：盲目调大 `concurrency` 没有效果——**并发消费单元数封顶在分区数**，超过的线程空转（§1：`concurrency ≠ 消费者数上限以外的魔法`）。
- **落点**：主题建 2 分区（TopicConfig 的 `scaleTopic`），监听器 `concurrency = "2"`——容器起 2 个消费者线程各领一个分区。

`controller/ScaleController.java` 全文：

```java
// test/test66/controller/ScaleController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;

/** 场景六：突发 n 条不同 key 的消息 → 2 分区 → 2 个容器线程瓜分 */
@RestController
@RequestMapping("/test66/scale")
public class ScaleController {

    private final KafkaTemplate<String, String> template;

    public ScaleController(KafkaTemplate<String, String> template) {
        this.template = template;
    }

    @PostMapping("/burst")
    public List<Map<String, Object>> burst(@RequestParam(defaultValue = "6") int n) {
        var receipts = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= n; i++) {
            String key = "k" + i;   // 不同 key → 按分区器散到不同分区 → 两个线程都有活干
            var meta = template.send(DemoTopics.SCALE, key, "工单:" + key).join().getRecordMetadata();
            receipts.add(Map.of("key", key, "partition", meta.partition()));
        }
        return receipts;
    }
}
```

`listener/ScaleListener.java` 全文：

```java
// test/test66/listener/ScaleListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;

/**
 * 场景六：并发扩容。concurrency="2" → 容器起 2 个消费者线程瓜分 2 个分区，
 * 控制台能看到两个线程名各自处理自己分区的消息。
 */
@Component
public class ScaleListener {

    @KafkaListener(id = "test66Scale", topics = DemoTopics.SCALE, groupId = "test66-workers",
            concurrency = "2")
    public void onWork(ConsumerRecord<String, String> record) {
        System.out.println("[并发扩容] 线程=" + Thread.currentThread().getName() + " 处理 " + record.value());
    }
}
```

✅ **跑一下**：

```bash
curl -X POST "http://localhost:8081/test66/scale/burst?n=6"
```

curl 预期输出（每条消息落哪个分区是按 key 哈希的动态值，样本如下，以实测为准）：

```
[{"partition":1,"key":"k1"},{"partition":1,"key":"k2"},{"partition":0,"key":"k3"},{"partition":0,"key":"k4"},{"partition":0,"key":"k5"},{"partition":1,"key":"k6"}]
```

控制台预期输出（两个线程名 = 容器 id + 子容器序号 + `-C-1`；谁处理哪条跟着分区走，以实测为准）：

```
[并发扩容] 线程=test66Scale-1-C-1 处理 工单:k1
[并发扩容] 线程=test66Scale-0-C-1 处理 工单:k3
[并发扩容] 线程=test66Scale-1-C-1 处理 工单:k2
[并发扩容] 线程=test66Scale-0-C-1 处理 工单:k4
[并发扩容] 线程=test66Scale-1-C-1 处理 工单:k6
[并发扩容] 线程=test66Scale-0-C-1 处理 工单:k5
```

对着 curl 回执和线程名读：落 partition=1 的 k1/k2/k6 全由 `test66Scale-1-C-1` 处理、落 partition=0 的 k3/k4/k5 全由 `test66Scale-0-C-1` 处理——**一个消费者线程领一个分区、分区内顺序不乱**的分配语义肉眼可见。多实例水平扩容是同一件事的进程级版本：实例数 ≤ 分区数才有收益，超出的实例空手而归（再平衡语义见 [教程 07-Kafka事件骨干/02-消费者与消费组 §2]）。

**场景七：LLM 网关·毒消息直达死信——反序列化失败零重试**

- **业务现场**：网关消费事件流做计量归因，上游某天发布了个残缺报文（半截 JSON）——下游所有人都开始循环失败。
- **痛点**：毒丸**怎么重试都过不去**（它是数据坏、不是服务抖）——阻塞重试耗尽前它白占 9 次机会；正确姿势是让框架在**反序列化阶段**就识别出"这是毒丸"，零重试直达死信。
- **落点**：§2 默认不可重试清单的实战——`ErrorHandlingDeserializer` 把解析失败包装成 `DeserializationException`（清单成员，§2 规格表），`DefaultErrorHandler` 不重试直接交给 recoverer。demo 还带一个**必答的工程细节**：毒消息死信的载荷是原始字节，死信模板必须配 `ByteArraySerializer`。

`model/OrderPayload.java` 全文：

```java
// test/test66/model/OrderPayload.java —— 新文件，照抄即用
package test.test66.model;

/** 场景七的目标类型：JsonDeserializer 把合法载荷反序列化成它（Jackson 2.21 原生支持 record） */
public record OrderPayload(String orderId, double amount) {
}
```

`config/PoisonContainerConfig.java` 全文：

```java
// test/test66/config/PoisonContainerConfig.java —— 新文件，照抄即用
package test.test66.config;

import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;

/**
 * 场景七的容器工厂 + 专用死信模板。
 * 毒消息死信的载荷是"原始字节"（反序列化失败时 recoverer 投递 DeserializationException.getData()），
 * 共享模板的 StringSerializer 序列化不了 byte[] —— 死信发布必须配 ByteArraySerializer 的专用模板。
 * DeserializationException 在默认不可重试清单里（正文 §2）——毒消息零重试，一次直达死信。
 */
@Configuration
public class PoisonContainerConfig {

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> poisonFactory(
            ConsumerFactory<String, String> consumerFactory,
            @Value("${spring.kafka.bootstrap-servers}") String servers) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumerFactory);
        // 专用死信模板在方法内构造、不注册成 Bean——Boot 的自动模板带
        // @ConditionalOnMissingBean(KafkaTemplate.class)：容器里出现任何 KafkaTemplate Bean
        // 都会把默认模板顶掉，全工程的 KafkaTemplate<String,String> 注入点集体断粮
        var dltTemplate = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(Map.<String, Object>of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, servers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class)));
        factory.setCommonErrorHandler(new DefaultErrorHandler(new DeadLetterPublishingRecoverer(dltTemplate)));
        return factory;
    }
}
```

`controller/PoisonController.java` 全文：

```java
// test/test66/controller/PoisonController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;

/** 场景七：payload 原样透传——合法 JSON 一条、破损 JSON 一条，对照"正常进方法 / 毒的直达死信" */
@RestController
@RequestMapping("/test66/poison")
public class PoisonController {

    private final KafkaTemplate<String, String> template;

    public PoisonController(KafkaTemplate<String, String> template) {
        this.template = template;
    }

    @PostMapping("/send")
    public Map<String, Object> send(@RequestParam String payload) {
        template.send(DemoTopics.POISON, "p" + (System.currentTimeMillis() % 1000), payload).join();
        return Map.of("已投递原始文本", payload, "提示", "破损 JSON 不会出现在监听器输出——它直达 test66-poison-dlt");
    }
}
```

`listener/PoisonListener.java` 全文（`properties` 属性逐容器覆盖值反序列化器——§1 规格表的 `properties` 行；一行规格：`spring.deserializer.value.delegate.class` = ErrorHandlingDeserializer 的委托键（常量 `VALUE_DESERIALIZER_CLASS`，sources 实证），`spring.json.value.default.type` / `spring.json.trusted.packages` = JsonDeserializer 的默认类型与信任包键（常量 `VALUE_DEFAULT_TYPE` / `TRUSTED_PACKAGES`，sources 实证））：

```java
// test/test66/listener/PoisonListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import test.test66.model.OrderPayload;
import test.test66.support.DemoTopics;

/**
 * 场景七：毒消息。properties 属性逐容器覆盖值反序列化器 = ErrorHandlingDeserializer(JsonDeserializer)。
 * 破损 JSON → DeserializationException（默认不可重试清单）→ 零重试直达 test66-poison-dlt，
 * 监听器方法根本不会被调用；合法 JSON 正常进方法。
 */
@Component
public class PoisonListener {

    @KafkaListener(id = "test66Poison", topics = DemoTopics.POISON, groupId = "test66-workers",
            containerFactory = "poisonFactory",
            properties = {
                    "value.deserializer=org.springframework.kafka.support.serializer.ErrorHandlingDeserializer",
                    "spring.deserializer.value.delegate.class=org.springframework.kafka.support.serializer.JsonDeserializer",
                    "spring.json.value.default.type=test.test66.model.OrderPayload",
                    "spring.json.trusted.packages=test.test66"
            })
    public void onOrder(OrderPayload payload) {
        System.out.println("[毒消息] 合法载荷处理成功: " + payload);
    }
}
```

✅ **跑一下**（合法与破损各来一条，对照两个出口）：

```bash
curl -X POST "http://localhost:8081/test66/poison/send" --data-urlencode 'payload={"orderId":"OK-1","amount":10}'
curl -X POST "http://localhost:8081/test66/poison/send" --data-urlencode 'payload={broken json'
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic test66-poison-dlt --from-beginning --timeout-ms 6000
```

两条 curl 预期输出：

```
{"提示":"破损 JSON 不会出现在监听器输出——它直达 test66-poison-dlt","已投递原始文本":"{\"orderId\":\"OK-1\",\"amount\":10}"}
{"提示":"破损 JSON 不会出现在监听器输出——它直达 test66-poison-dlt","已投递原始文本":"{broken json"}
```

控制台预期输出（**只有合法那一条**——破损的监听器方法根本没被调用，也没有任何重试序列）：

```
[毒消息] 合法载荷处理成功: OrderPayload[orderId=OK-1, amount=10.0]
```

命令行出口——死信主题里的**原始字节原样落盘**（修复数据就靠它，转义以实测为准）：

```
{broken json
```

两件事在眼前成立：① `DeserializationException` 在默认不可重试清单里——破损报文**零重试**直达死信，计量管道毫发无损（对照 §9 反模式 2 的"默认配置直接上生产"）；② 死信里躺着的是原始字节——这就是专用死信模板配 `ByteArraySerializer` 的原因，共享模板的 String 序列化器处理不了 byte[]。顺带记住那个 Bean 陷阱：死信模板如果注册成 `@Bean`，Boot 自动模板的 `@ConditionalOnMissingBean(KafkaTemplate.class)` 会让位——全工程的 `KafkaTemplate<String,String>` 注入点集体断粮（/tmp 实测启动失败原文：`required a bean of type 'KafkaTemplate' that could not be found`），所以它在工厂方法内构造、不进容器。

**场景八：全链路可观测——send/consume 两侧 Observation 与客户端指标的落地形态**

- **业务现场**：零售库存投影要求"事件谁发的、消费到没有"说得清；审计链路要求 Trace 从 LLM 调用穿过 Kafka 不断（§5）。
- **痛点**：指标开没开、Observation 走没走，配置写上去看不见摸不着——得有一个**不打追踪后端也能看的出口**。
- **落点**：§5 的三件事里先用**指标形态**落地：yaml 双开关（template/listener 的 `observation-enabled`）+ actuator 指标出口。Boot 自动装配已把 kafka-clients 指标桥进 Micrometer（`KafkaMetricsAutoConfiguration`：`DefaultKafkaProducerFactoryCustomizer`/`DefaultKafkaConsumerFactoryCustomizer` 内挂 `MicrometerProducerListener`/`MicrometerConsumerListener`，spring-boot-kafka 4.1.0 sources 实证——不用手写 §5 表里的那两个 Listener，Bean 给了就行）。

`controller/ObsController.java` 全文：

```java
// test/test66/controller/ObsController.java —— 新文件，照抄即用
package test.test66.controller;

import java.util.Map;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test66.support.DemoTopics;

/** 场景八：send 产生 Observation（yaml 已开 template.observation-enabled），指标出口验证 */
@RestController
@RequestMapping("/test66/obs")
public class ObsController {

    private final KafkaTemplate<String, String> template;

    public ObsController(KafkaTemplate<String, String> template) {
        this.template = template;
    }

    @PostMapping("/send")
    public Map<String, Object> send(@RequestParam String msg) {
        template.send(DemoTopics.OBS, "obs", msg).join();
        return Map.of("已发送", msg,
                "看指标", "GET /actuator/metrics/spring.kafka.template 与 /actuator/metrics/kafka.producer.record.send.total");
    }
}
```

`listener/ObsListener.java` 全文：

```java
// test/test66/listener/ObsListener.java —— 新文件，照抄即用
package test.test66.listener;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import test.test66.support.DemoTopics;

/** 场景八：observation-enabled=true 后 consume 侧产生 Observation（见 actuator 指标出口） */
@Component
public class ObsListener {

    @KafkaListener(id = "test66Obs", topics = DemoTopics.OBS, groupId = "test66-workers")
    public void onEvent(String msg) {
        System.out.println("[观测] 收到 " + msg);
    }
}
```

✅ **跑一下**（发一条消息，然后依次看三个指标出口）：

```bash
curl -X POST "http://localhost:8081/test66/obs/send?msg=hello-obs"
curl -s "http://localhost:8081/actuator/metrics/spring.kafka.template"
curl -s "http://localhost:8081/actuator/metrics/spring.kafka.listener"
curl -s "http://localhost:8081/actuator/metrics/kafka.producer.record.send.total"
```

控制台预期输出：

```
[观测] 收到 hello-obs
```

`spring.kafka.template` 预期输出（Observation 经 DefaultMeterObservationHandler 落成同名 Timer；COUNT 等动态值以实测为准，tag 结构确定）：

```
{"availableTags":[{"tag":"messaging.system","values":["kafka"]},{"tag":"spring.kafka.template.name","values":["kafkaTemplate"]},{"tag":"messaging.destination.kind","values":["topic"]},{"tag":"error","values":["none"]},{"tag":"messaging.operation","values":["publish"]},{"tag":"messaging.destination.name","values":["test66-obs",...]}],"baseUnit":"seconds","measurements":[{"statistic":"COUNT","value":11.0},{"statistic":"TOTAL_TIME","value":0.115...},{"statistic":"MAX","value":0.025...}],"name":"spring.kafka.template"}
```

`spring.kafka.listener` 预期输出（注意 `exception` tag 的取值里躺着 **DeserializationException**——场景七那条毒消息的失败也被观测记账了；COUNT/messaging.source.name 以实测为准）：

```
{"availableTags":[{"tag":"result","values":["success","failure"]},{"tag":"exception","values":["DeserializationException","none"]},{"tag":"messaging.system","values":["kafka"]},{"tag":"messaging.source.name","values":["test66-obs","test66-scale",...]},{"tag":"messaging.kafka.consumer.group","values":["test66-workers",...]}],"baseUnit":"seconds","measurements":[{"statistic":"COUNT","value":10.0},...],"name":"spring.kafka.listener"}
```

`kafka.producer.record.send.total` 预期输出（kafka-clients 客户端指标自动桥进 Micrometer——94 个 `kafka.producer.*` / `kafka.consumer.*` 指标同面板；带 client.id/kafka.version 标签）：

```
{"availableTags":[{"tag":"spring.id","values":["kafkaProducerFactory.test66-producer-2","kafkaProducerFactory.test66-producer-3","kafkaProducerFactory.test66-producer-1"]},{"tag":"kafka.version","values":["4.2.1"]},{"tag":"client.id","values":["test66-producer-3",...]}],"measurements":[{"statistic":"COUNT","value":...}],"name":"kafka.producer.record.send.total"}
```

**支撑知识点（观测指标的两层机制，源码级实证）**：spring-kafka 4.1.0 的容器侧指标有两条通道——① `ContainerProperties.setObservationEnabled(true)`（yaml 的 `spring.kafka.listener.observation-enabled`）→ Observation API → Boot 的 DefaultMeterObservationHandler 落成 Timer；② `ContainerProperties.setMicrometerEnabled`（**默认 true**）+ micrometer-core 在类路径 + ①未开启时 → 走 `MicrometerHolder` 遗留定时器，**指标名同为 `spring.kafka.listener`**（KafkaMessageListenerContainer sources `obtainMicrometerHolder()` 实证）。两条通道都会出"同名指标"，区别是①才承接 Trace 上下文（traceparent 头穿透，§5 第 2 条）——只配了 micrometer-core、没配 tracing 桥的环境里，span 不会出现，指标照常可看。

指标出口回答了"开没开、通没通"：`messaging.destination.name` 标签里有你发过的每个主题、`exception=DeserializationException` 把毒消息失败记了账、客户端侧 94 个 kafka.* 指标与应用指标同面板。把场景八扩展成完整 Trace（span 与 traceparent 穿透）需要 tracing 后端（§5 第 2 条），本 demo 刻意止步于"零后端可看"的指标形态——这正是 [教程 11-企业级架构主干/03-全链路可观测性] 三层指标里第一层、第二层的分界。

❓ **一问自查**：① 场景二里，前两次失败的记录如果应用此时崩溃重启，那条消息还会再来吗？（会——位移没确认，重启后从上次提交处重新拉取，at-least-once；这正是"确认时机与业务结果对齐"的代价面：重投由你兜。）② 场景三的死信头里没有的字段是哪个：异常类名、原始主题、原始分区、消费组？（都**有**——`kafka_dlt-exception-fqcn`/`kafka_dlt-original-topic`/`kafka_dlt-original-partition`/`kafka_dlt-original-consumer-group` 实跑全在；死信头就是案发卷宗。）③ 场景四改成 `@BackOff(delay=200, multiplier=2.0)` 后重试主题名会怎样？（一档一个主题、名字带延迟值：`test66-retry-retry-200`、`test66-retry-retry-400`——SUFFIX_WITH_DELAY_VALUE 的实相；单延迟档才复用单主题。）④ 场景五的 abort 分支里，read_uncommitted 为什么看得见那两条消息？（它们物理写进了分区日志，只是事务标记为已回滚——LSO 不推进，read_committed 视角被挡住；日志里在、提交视角外。）⑤ 场景七里毒消息为什么一次都不重试？（`DeserializationException` 在默认不可重试清单里，§2 规格表——数据坏不是服务抖，重试只会白烧 9 次。）⑥ 场景八里没配 tracing 后端，`spring.kafka.template` 指标为什么照样有？（Observation 经 DefaultMeterObservationHandler 落成 Timer 不需要 tracing；Trace/span 才需要 tracing 桥——§5 第 2 条的分工。）

## 8. 适用场景与不适用场景

### 适用场景

- 多实例 Agent 服务（网关/编排/工具/投影）以事件骨干解耦，水平扩缩容
- 需要审计留存、状态回放、评估数据集复用的事件化会话（与 [项目 13] 直接对位）
- LLM 遥测→成本实时聚合、工具审计→合规归档的观测型管道

### 不适用场景

- 单体/低流量原型：事件骨干的复杂度（幂等/最终一致/排障）要在真的有第二类消费者时才回本——先用 DB + 直接调用，**在架构上留好"事件边界"（Outbox 表）再演进**
- 同步交互链路（SSE 响应本身仍走 WebFlux 直连）：Kafka 管异步与解耦，不管请求-响应
- 团队还没吃透 WebFlux 就叠事件驱动：两条响应式/异步范式叠加的排障难度是乘法关系

## 9. 常见误区与反模式

1. **监听器里同步调 LLM/DB 且无 subscribeOn/虚拟线程**——[教程 07-Kafka事件骨干/02-消费者与消费组 §6] 的踢组事故在 Spring 里的形态。
2. **DefaultErrorHandler 默认配置直接上生产**——反序列化错误无限重试卡死分区；`addNotRetryableExceptions` 是必答题。
3. **DLT 只建不用**——DLT 堆积无告警、无人工处置流程，等于把错误埋进第 11 层地下室；DLT 速率是第一层业务告警。
4. **@Transactional(Kafka) 里混外部 DB 写入**——事务边界骗不了物理世界（§3 边界）。
5. **reactor-kafka 的 Flux 被多次订阅**——receive() 是单订阅资源，多消费者建多个 Receiver；用错表现为重复消费与提交错乱。

## 10. 总结

Spring 集成层的口诀：**容器 AckMode 对齐业务语义、错误分流"可重试退避/不可重试死信"、事务包 Kafka 内原子、Outbox 包跨系统一致、reactor-kafka 记住"发射线程即 poll 线程"、trace 沿 headers 穿针引线**。到此，Kafka 主题 10 篇从全景概念到平台蓝图闭环——它与 [教程 11-企业级架构主干/02-事件驱动Agent架构]（模式层）、[项目 13-事件溯源Agent运行时平台]（项目实战层）构成"机制—模式—实战"三点连线。

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. `@KafkaListener` 的 `id`、`groupId`、`idIsGroup` 三者如何联动？`id` 缺省时容器叫什么？（§1 规格表）
2. AckMode 的 TIME / COUNT 两档由哪两个参数驱动、默认各是多少？`ackCount` 默认 1 意味着什么？（§1 规格表）
3. `DefaultErrorHandler` 无参构造的默认行为是什么？默认不可重试清单里哪一类与"毒消息"直接相关？（§2 规格表）
4. 死信主题默认命名是 `<topic>.dlt` 还是 `<topic>-dlt`？要自定义死信目标用哪个构造器？（§2 实证警示 / 规格表）
5. `@RetryableTopic` 默认重试几次、退避节奏是什么、两个默认后缀常量是什么？（§2 规格表）

**外部来源**：[Spring Kafka Reference](https://docs.spring.io/spring-kafka/reference/) · [reactor-kafka](https://projectreactor.io/docs/kafka/release/reference/) · [Spring Boot Kafka 配置属性](https://docs.spring.io/spring-boot/docs/current/reference/htmlsingle/#application-properties.integration)
