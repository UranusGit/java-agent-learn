# 组件与交互：Registry、Handler、Convention、Filter 如何协作

> **定位**：01 关你看懂了输出。这一关回答"系统内部怎么转"：一次观测从产生到被消费，中间经过哪些组件、每个组件的职责边界、为什么这样设计。**这是自定义扩展（03-04 关）的原理地基**——看懂这张交互图，你就知道该在哪个环节插自己的代码。
>
> **前置阅读**：[教程 00-Agent基础与核心/01-Spring-AI框架入门]。


## 2.1 五大组件总览

| 组件 | 职责 | 工业类比 |
|---|---|---|
| `ObservationRegistry` | 全局唯一登记处：持有所有 Handler/Filter，观测事件的总线 | 产线中控室的"事件总线" |
| `Observation`（含 Context） | 一次观测单元 + 状态袋 | 一条工单 |
| `ObservationHandler` | **消费方**：在生命周期回调里拿到 Context 做事（打印/审计/推送/出指标） | 安全员/记录员 |
| `ObservationConvention` | **命名与打标签方**：决定 span 叫什么、带什么 KeyValues | 工单模板（统一字段） |
| `ObservationFilter` | **收尾加工方**：stop 前最后修改 Context（脱敏/补全/删除） | 出厂前质检 |

五个组件的职责分工可以浓缩成"一个事件、三种改法、N 种消费"——消费前想改什么，决定了你该实现哪个扩展点（什么都不改就直接写 Handler）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    E["一次观测事件<br/>Observation.Context + 事件名"] --> Q{"消费前要改什么？"}
    Q -->|"名字/标签（格式）"| CV["Convention<br/>getContextualName 定名<br/>低/高基数 KeyValues 分流"]
    Q -->|"Context 内容（主线）"| F["Filter<br/>stop 前最后加工<br/>脱敏/审计标记"]
    Q -->|"什么都不改，直接拿数据"| H["Handler<br/>onStart / onError / onStop"]
    CV -->|"标签定型"| H2["全部 Handler 消费"]
    F -->|"内容定型"| H2
    E -->|"旁路直达"| H2
    H2 --> O1["console 打印"]
    H2 --> O2["事件流/前端"]
    H2 --> O3["指标 MeterRegistry"]
    H2 --> O4["trace span 树"]
```

## 2.2 一次观测的完整旅程（核心图）

```mermaid
sequenceDiagram
    participant B as 业务代码/框架埋点
    participant O as Observation
    participant R as ObservationRegistry
    participant CV as Convention(Default*可替换)
    participant H as Handler(ObservationTextPublisher/自定义)
    participant F as Filter(可多个)

    B->>O: createNotStarted(name, context, registry)
    O->>CV: getContextualName(ctx) + KeyValues
    O->>R: observationFilter注册的Predicate检查是否放行
    O->>H: onStart(ctx)
    Note over O: openScope() 父子入栈
    Note over O: stop() 阶段——顺序：Convention 重放 → Filter → onStop
    O->>CV: stop 开头重放 KeyValues（覆盖 onStart 期标签）
    O->>F: Filter 链做最后加工（注册正序，仅一次）
    O->>H: onStop(ctx)（注册逆序，拿到加工后终值；若异常先 onError）
```

设计要点（为什么这么设计）：

1. **生产者不认识消费者**——Spring AI 埋点只管 `Observation.createNotStarted(...)` 发事件，谁消费（console？Prometheus？你的前端？）它不知道也不关心。这就是"一行观测代码不改，就能加一种消费方式"的开闭基础。
2. **Convention 与 Handler 分离**——"叫什么名、打什么标签"（格式）与"拿它干什么"（用途）解耦：换标签不动 Handler，换 Handler 不动标签。
3. **Filter 排在 Handler 的 stop 回调之前**——所以脱敏必须放 Filter，放 Handler 里就晚了（文本 Handler 已经拿到原始内容）。

## 2.3 Spring AI 的"全家桶"实证

本地 2.0.0 jar javap 实证的真实扩展点（你都可以替换/参考）：

```text
org.springframework.ai.chat.observation.ChatModelObservationConvention          // 接口
org.springframework.ai.chat.observation.DefaultChatModelObservationConvention   // 默认实现
org.springframework.ai.chat.observation.ChatModelMeterObservationHandler        // 出token指标
org.springframework.ai.chat.observation.ChatModelPromptContentObservationHandler// 打prompt内容
org.springframework.ai.chat.observation.ChatModelCompletionObservationHandler   // 打completion
org.springframework.ai.tool.observation.ToolCallingObservationConvention / Default...
org.springframework.ai.tool.observation.ToolCallingContentObservationFilter     // 工具内容脱敏/注入的Filter
org.springframework.ai.model.observation.ErrorLoggingObservationHandler         // 统一错误日志
```

`DefaultToolCallingObservationConvention` 的真实方法布局（javap 摘录）能直接指导你写自定义 Convention——它把低基数方法（`toolType/aiOperationType/springAiKind/toolDefinitionName`）与高基数方法（`toolDefinitionDescription/toolDefinitionSchema/toolCallId`）**分开放**，你继承它时只需覆写关心的方法：

```java
// 继承默认实现，只增强，不推翻 —— 工业级推荐姿势
public class IndustrialToolConvention extends DefaultToolCallingObservationConvention {
    @Override
    protected KeyValue toolDefinitionName(ToolCallingObservationContext ctx) {
        // 例如把工具名统一加产线前缀，聚合时按产线分维度
        return KeyValue.of("spring.ai.tool.definition.name", "lineA:" + ctx.getToolDefinition().name());
    }
}
```

`DefaultToolCallingObservationConvention` 完整方法布局规格（spring-ai-model 2.0.0 javap 实证——这张表回答"继承它时每个方法长什么样、可见性如何、覆写哪个影响哪类标签"）：

| 方法 | 可见性 | 签名形态（2.0.0 实测） | 职责 |
|---|---|---|---|
| getName | public | `String getName()` | 事件名（常量池实证：`spring.ai.tool`） |
| getContextualName | public | `String getContextualName(ToolCallingObservationContext ctx)` | 语境名 |
| getLowCardinalityKeyValues | public | `KeyValues getLowCardinalityKeyValues(ToolCallingObservationContext ctx)` | 汇总低基数标签，内部逐个调下列 protected 方法 |
| toolType / aiOperationType / aiProvider / springAiKind / toolDefinitionName | protected | `KeyValue 方法名(ToolCallingObservationContext ctx)`（单参，上例覆写的形态） | 工具类型 / 操作类型 / 供应商 / spring.ai.kind / 工具名 |
| getHighCardinalityKeyValues | public | `KeyValues getHighCardinalityKeyValues(ToolCallingObservationContext ctx)` | 汇总高基数标签 |
| toolDefinitionDescription / toolDefinitionSchema / toolCallId | protected | `KeyValues 方法名(KeyValues existing, ToolCallingObservationContext ctx)`（**双参"往已有 KeyValues 追加"形态**，2.0.0 实测） | 工具描述 / Schema / 调用 id |

覆写守则一行：覆写 public 汇总方法要 `super` 开头再追加（04 关姿势）；覆写 protected 单件方法（单参）直接替换返回值即可——上例就是后者的最小形态。

> **注册方式**：`@Bean` 即可。Boot 的 `ObservationAutoConfiguration` 会把容器里所有 `ObservationHandler`/`ObservationFilter`/`GlobalObservationConvention` 自动挂到 Registry——这就是 00 关你只声明一个 Bean 就生效的原因。

把"注册方式"再往下钻一层：Registry 侧的手工注册入口与 Boot 自动装配的实证如下（micrometer-observation 1.17.0 / spring-boot-micrometer-observation 4.1.0 javap 实证——这张表回答"不靠 Boot 自动装配、手工挂扩展点该调什么"）：

| 注册入口（`registry.observationConfig()` 返回的配置对象） | 签名 | 挂载的扩展点 |
|---|---|---|
| observationHandler | `ObservationConfig observationHandler(ObservationHandler<?> handler)` | 消费方 Handler（可多个，广播） |
| observationFilter | `ObservationConfig observationFilter(ObservationFilter filter)` | 收尾加工 Filter（可多个） |
| observationConvention | `ObservationConfig observationConvention(GlobalObservationConvention<?> convention)` | 全局命名约定——**参数类型是 Global 子接口**，普通 `ObservationConvention` 收不进 |
| observationPredicate | `ObservationConfig observationPredicate(ObservationPredicate predicate)` | 放行/掐断判定（`ObservationPredicate extends BiPredicate<String, Observation.Context>`，SAM 即 `test(String name, Observation.Context)`） |

每个方法返回 `ObservationConfig` 自身（链式）。Boot 4.1 的自动装配类在 `org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration`（Boot 4 模块化后的新家，已不在 actuator 包下）——其工厂方法签名（javap 摘录）显示它收集容器里全部 `ObservationPredicate` / `GlobalObservationConvention<?>` / `ObservationHandler<?>` / `ObservationFilter` Bean，经 `ObservationRegistryPostProcessor` 挂进 Registry：比 2.1 的四组件多收一类 **`ObservationPredicate`**，正对应 §2.10 总结表里的"降噪方"。

纯配置侧的开关（`management.observations.*`，spring-boot-micrometer-observation 4.1.0 的 spring-configuration-metadata.json 实证——这张表回答"不动代码、纯配置能对观测做什么"）：

| 配置键 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `management.observations.key-values` | Map<String,String> | 无 | 给**所有**观测统一追加公共 KeyValues（如 `env=prod`）——Convention 之外的全局标签通道 |
| `management.observations.enable` | Map<String,Boolean> | 无 | 按观测名开关（如把 `http.server.requests` 置 `false` 即源头掐掉该观测）——内置 `PropertiesObservationFilterPredicate` 消费 |
| `management.observations.http.server.requests.name` | String | `http.server.requests` | HTTP 服务端入口观测的事件名 |
| `management.observations.http.client.requests.name` | String | `http.client.requests` | HTTP 客户端观测的事件名 |
| `management.observations.annotations.enabled` | Boolean | `false` | 启用 `@Observed` 注解式观测支撑 |

## 2.4 WebFlux 下的特殊性（工业落地必读）

本项目是 WebFlux（响应式），有两个铁律（呼应 [教程 15-架构师进阶/16-响应式错误处理]）：

1. **禁止 ThreadLocal 传递业务上下文**——Micrometer 的 scope 基于 ThreadLocal，在 Reactor 链上跨线程会断。**不要**试图在 `doOnNext` 里手动开 scope；正确姿势是让框架埋点自己工作（Spring AI 内部已处理），业务观测在单段同步代码里完成，或用 06 关的 trace 方案。
2. **Span 父子关系在线程切换处由 Reactor Context 传播**——引入 tracing 后用 `Hooks.enableAutomaticContextPropagation()`（06 关实操）。

## 2.5 实践：写一个"数次数"的 Handler 热身

03 关才写完整的事件收集，这里先热身——写一个最小自定义 Handler，体会 `supportsContext` 认领机制：

```java
// src/main/java/demo/demo01/config/ToolCountHandler.java（完整文件）
package demo.demo01.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Configuration   // demo01 习惯：Handler 以 @Bean 形式挂到 Registry，无需手工注册
public class ToolCountHandler {

    private final AtomicLong count = new AtomicLong();

    @Bean
    public ObservationHandler<ToolCallingObservationContext> toolCountObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;   // 只认工具观测
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                log.info("工具调用第 {} 次，工具名称：{}，工具参数：{}",
                        count.incrementAndGet(),
                        context.getToolDefinition().name(),   // 真实 API：ToolDefinition#name()
                        context.getToolCallArguments());
            }
        };
    }
}
```

`supportsContext` 是**类型化认领**：Registry 把每个事件广播给所有 Handler，各自判断是不是自己的菜。这就是为什么 `ObservationTextPublisher` 什么都打、而你这个只打工具——互不干扰。

## 2.6 Postman 测试

| 项 | 内容 |
|---|---|
| 方法 | `GET` |
| URL | `http://localhost:8081/demo01/chat?prompt=现在几点？当前是什么班次？` |

**预期现象**：

1. 若临时注册了调试原型 `ObservationTextPublisher`（00 关提过、工程正式代码不采用），console 在它的整段输出之外，还会多出本关 Handler 的两行 `工具调用第 1 次，工具名称：getCurrentTime，工具参数：null`、`工具调用第 2 次，工具名称：getCurrentShift，工具参数：null`——**两个 Handler 同时消费同一事件流**，验证广播机制（两个工具均无参数，参数为 null 属实）；
2. 连续调用三次接口，计数持续增长（进程内状态）——同时体会：Handler 里放内存状态在多实例部署下会各自为政，生产要用 Micrometer 计数器（07 关）；
3. 问一个不触发工具的问题（`prompt=你好`），确认无该输出。

## 2.7 本关沉淀

- 五组件职责边界：Registry 总线 / Handler 消费 / Convention 命名打标 / Filter 收尾加工；
- `@Bean`/`@Component` 即自动挂载——扩展零侵入；
- 类型化认领用 `supportsContext`；自定义 Convention 继承 `Default*Convention` 只覆写关心的方法；
- WebFlux 下不要手玩 scope/ThreadLocal。

**下一关**：正式做你要的第二层——把 Agent 各阶段输出**收集成结构化事件流**。→ [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流]

## 2.8 企业级应用场景

> **本节做什么**：§2.1-2.7 给了四组件的职责地图与协作时序——Registry 是总线、Handler 是消费方、Convention 是命名打标方、Filter 是收尾加工方（外加 Predicate 降噪方）。这些是**机制**；本节把它们装进**平台团队观测治理**的真实业务现场：十几条业务线共用一套观测底座时，标签口径、脱敏红线、掐流开关、认领纪律、兜底纪律怎么在"业务代码零改动"的前提下立起来。三重分工说清楚：与 §2.9 的分工——那边回答"什么时候该动哪个组件"的选型判断题，本节回答"决定动了之后，各行业怎么落"的行业现场题；与 00 关场景节的分工——00 关是"接入第一天的**看见**"，本节是"看见之后的**治理**"；与 01 关场景节的分工——01 关从输出反查事故（事后定位），本节在事前把底座规则立住（少出事故）。三个场景节的速查表行业组合零重复。
>
> **零真实 LLM 声明**：六个场景的"模型行为"由剧本化桩模型扮演（剧本 = 控制器预先塞给桩的响应队列，桩按队列逐轮消费；桩外的 ChatClient、advisor 链、工具循环、观测总线全是框架真件），观测打点、标签换装、脱敏加工、开关判定、回调时序、异常传播全是确定性逻辑——每个 demo 照抄即可独立运行，输出可逐字复现（本批两次冷启动 + 同进程重跑比对逐字节一致）。

### 2.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：平台团队要治理的事 | 卡点：为什么"逐条业务线改代码"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 云平台·Agent 网关团队 | 十几条业务线共用一套底座，各线工具名标签口径漂移，聚合告警对不上 | 标签口径是"格式"不是"用途"，改在 Handler 里 = 白改（到 Handler 时已定型） | Convention 换装：继承 Default* 只覆写关心的方法（§2.3，场景一） |
| 支付机构·对账审计平台 | 审计红线："工具参数先进脱敏，审计方只看脱敏后终值" | 审计 Handler 自己脱敏 = 每个消费方各脱一遍还可能漏；Handler 拿到时原文已在字段上 | Filter 停前加工 + Handler 只读终值（§2.2 设计要点 3，场景二） |
| 医疗影像·辅助诊断平台 | 合规审查期要求含 PHI 的内容观测整体停发，审查结束再恢复 | 改代码式开关要重新发版；"源头掐掉"与"消费侧过滤"差一个合规等级 | 纯配置开关：`management.observations.enable` 按观测名掐（§2.3 配置表，场景三） |
| 车联网·车队运营 Agent | 平台组要"模型往返数"、业务线要"工具调用明细"，塞一个 Handler 里互相踩 | 广播语义下没有独占注册；认领写错类型不是漏收就是全收 | supportsContext 类型化认领 + 多 Handler 并存（§2.5/§2.6，场景四） |
| 零售·供应链中台 | 启动期跑的数据自检任务怎么都观测不到，Handler 明明注册了 | 名单在观测创建那一刻快照定型，晚到的 Handler 赶不上这一单 | 快照机制 + ObservationConfig 手工注册时序（§2.3/§2.11 坑①，场景五） |
| 工业互联网·设备云平台 | 观测 Handler 连不上存储时，把设备指令请求一并打挂 | "观测永不伤业务"不是框架送的承诺，回调异常零兜底（1.17.0 实测上抛） | 异常矩阵 + 自吞异常纪律（§2.12，场景六） |
| 政务·数据共享交换平台 | 各委办局自带 Handler 接进同一总线，一个写得烂全总线遭殃 | 生产者不认识消费者是开闭基础，但"消费者质量"没人把关 | 自吞包装统一兜底（§2.12，场景六同款机制） |
| 汽车·智能座舱语音 | 座舱端与云端都接观测，公共维度（车型/系统版本）没人统一发 | 每个服务自己打公共标签必漂移；全局公共标签有专用通道 | `management.observations.key-values` 全局标签通道（§2.3 配置表，场景一同款） |
| 传媒·内容风控平台 | 脱敏逻辑误放进 Handler onStart，stop 之后拿到的还是原文 | onStart 与 stop 重放的时间线不读源码不知道 | 标签覆盖与出厂重放时间线（§2.11 坑②） |
| 酒店·预订联盟平台 | 按 Servlet Filter 的直觉把加工写成"进出双向"，第二次加工毁数据 | Filter 是单程、正序、只跑一次；Handler 才是栈式 | 三坑之③：单程 Filter（§2.11 坑③） |
| 半导体·MES Agent 网关 | 评审自定义 Convention 时"覆写哪个方法影响哪类标签"没人说得清 | 低/高基数方法分开放的方法布局没有对照表 | Default*Convention 方法布局规格表（§2.3） |
| 航空·里程兑换平台 | 审计、计次、前端推送都想改标签，职责互相越界 | 改标签找谁、拿数据找谁、改内容找谁没有分工判据 | 五组件分工表（§2.1） |
| 电力交易·辅助决策平台 | WebFlux 团队想手动 openScope 传租户上下文进观测 | ThreadLocal 跨线程必断，Reactor 链上必断 | WebFlux 两条铁律（§2.4） |
| 全行业·平台底座选型评审 | 业务团队报"观测代码写好了但不生效"，平台组逐个环节猜 | 四组件职责不清时排查没有入口 | 组件职责总表 + ObservationConfig 注册规格（§2.1/§2.3） |
| 全行业·自定义扩展前置评审 | 团队想加一种消费方式（推送/审计/出指标）就改一轮埋点代码 | 生产者不认识消费者没落实，开闭原则空转 | 一行埋点不改换消费端（§2.2 设计要点 1） |

### 2.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景四各一条 curl 走容器真总线，场景五/六各一条 curl 打到裸 Registry 实验台，一个 Boot 应用一次冷启全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演，观测打点、标签换装、脱敏加工、开关判定、回调时序、异常传播是纯确定性逻辑，输出可逐字复现；账本/审计/认领三条缓冲全部走**快照差值**（动作前记下标、动作后取增量），不依赖请求顺序与冷启动次数。场景五/六另起 `ObservationRegistry.create()` 的独立小总线做机制实验——与 §2.12 的"/tmp 实测"同一方法论：裸 Registry 与 Boot 装配的 Registry 用同一套 SimpleObservation 机制，机制结论两边同时成立，且不污染容器里的其他场景。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test162`、启动类 `ApplicationTest162`、路由前缀 `/test162/**`、profile 名与配置文件名 `application-test162.yaml` 逐字一致；工程号本身可以换（本篇 = **test162**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 52984 (http)` 后，执行 `export PORT=52984`，下文 curl 统一用 `http://localhost:$PORT/...`（52984 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test162/
├── pom.xml                                            # 公共件给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat
└── src/main/
    ├── java/test/test162/
    │   ├── ApplicationTest162.java                    # 启动类:挂 profile test162(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + ChatClient + 场景一的 Convention 换装接线
    │   │   ├── PlatformToolConvention.java            # 公共件:平台产线 Convention(场景一认领)
    │   │   └── GovRadioConfig.java                    # 公共件:五个治理 Bean(账本/脱敏 Filter/审计/甲乙认领)
    │   ├── controller/
    │   │   ├── PlatformTagsController.java            # 场景一:产线标签换装 + 全局标签通道验证
    │   │   ├── AuditTrailController.java              # 场景二:脱敏在 Filter、审计在 Handler
    │   │   ├── PhiGateController.java                 # 场景三:合规开关源头掐流(纯配置)
    │   │   ├── MultiHandlerController.java            # 场景四:多业务线 Handler 并存广播
    │   │   └── GovLabController.java                  # 场景五/六:裸 Registry 实验台两出口
    │   ├── service/
    │   │   ├── ObservationLedger.java                 # 公共件:事件流水账本(带标签快照)
    │   │   ├── AuditTrail.java                        # 公共件:审计留痕缓冲(场景二认领)
    │   │   ├── LineWatch.java                         # 公共件:业务线认领缓冲(场景四认领)
    │   │   ├── GovExperimentsService.java             # 公共件:裸 Registry 实验台(场景五/六认领)
    │   │   └── ScenarioAskService.java                # 公共件:「问一次」执行器
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(零真实 LLM,观测行为与真模型同构)
    │   └── tool/
    │       └── OrderLookupTool.java                   # 公共件:对账查询工具(场景一/二/四认领)
    └── resources/
        └── application-test162.yaml                   # profile 配置:平台治理两个纯配置键在这里(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 全家桶版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test162</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,平台治理 Bean 才有真总线可挂 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（无关自动配置全部关掉，上下文才起得来；exclude 的类不在 classpath 时 Boot 静默忽略，不报错。末尾两件是本篇的平台治理纯配置键——**不动任何代码就能生效**的治理面，场景一/三各自验证其中一件）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(模型由桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
management:
  observations:
    # 平台治理纯配置两件套(不动任何代码就能生效,§2.3 配置表的两个键)——
    key-values:
      env: prod                         # 公共标签通道:给所有观测统一追加;走 Filter 通道在 stop 中段落值,
                                        # onStart 时还没有、stop 终值起可见(场景一用一对 start/stop 行验证)
    enable:
      '[platform.phi.capture]': false   # 合规开关:按观测名源头掐掉。键名带点必须方括号包住(Boot 的 Map 绑定
                                        # 规则,不带方括号点号会被当成嵌套层级)——场景三靠它验证"0 回调"
```

启动类全文：

```java
// test/test162/ApplicationTest162.java —— 启动类:挂 profile test162,与 application-test162.yaml 逐字自洽
package test.test162;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test162 全部子包:config/controller/service/stub/tool 全被收进来
public class ApplicationTest162 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test162 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest162.class);
        app.setAdditionalProfiles("test162");
        app.run(args);
    }
}
```

**公共件（十个，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜剧本化桩模型：`test162/stub/FakeChatModel.java`**。与 00/01 关同款：只覆写 ChatModel 唯一抽象方法 `call(Prompt)`（javap 实证）与 `getOptions()`，每轮 call 包一层 ChatModel 观测——观测层面与真模型完全同构，平台治理 Bean 消费的才是一份"真总线"上的事件。比前两篇多一个带参剧本件：场景二靠它把"像卡号的 19 位长数字"放进工具入参，脱敏 Filter 才有真东西可加工。

```java
// test/test162/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 与 01 关的队列剧本同款:控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// 观测层面与真模型完全同构:每轮 call 都包一层 ChatModel 观测,首参传 null = 全局 Convention
// 通道参与获选(micrometer 实证:显式传 convention 时全局通道被跳过,本桩走默认口径)
package test.test162.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import tools.jackson.databind.json.JsonMapper;

public class FakeChatModel implements ChatModel {

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,平台治理 Bean 才收得到 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper = JsonMapper.builder().build();

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用) */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的治理面里(那是 00/01 关的主题),metadata 留空、读取侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个零参 tool_calls 决定(参数线格式 = 空对象,由 record 序列化产出) */
    public ChatResponse toolCall(String toolName) {
        return toolCall(toolName, new EmptyArgs());
    }

    /**
     * 剧本件②':发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式。
     * 场景二靠它把"像卡号的长数字"放进工具入参,脱敏 Filter 才有真东西可加工
     */
    public ChatResponse toolCall(String toolName, Object argsRecord) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                "call_" + String.format("%04d", callSeq.incrementAndGet()), "FUNCTION", toolName,
                mapper.writeValueAsString(argsRecord));
        AssistantMessage decision = AssistantMessage.builder()
                .content("")                       // 工具轮 content 是空串:协议层的正常表现(00 关实测)
                .toolCalls(List.of(call))
                .build();
        return new ChatResponse(List.of(new Generation(decision)), ChatResponseMetadata.builder().build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel 同构 */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参传 null = 不挂调用级 Convention,走全局通道/默认口径(micrometer 选型规则)
                .observation(null, new DefaultChatModelObservationConvention(), () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = nextScripted();
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调
     *  才会被并进 ToolCallingChatOptions,工具循环顾问(ToolCallingAdvisor)才接管执行 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 弹剧本:队列为空时兜底一条文字答复——防御性出口,正常场景剧本永远先于请求就位 */
    private ChatResponse nextScripted() {
        ChatResponse next = script.poll();
        if (next != null) {
            return next;
        }
        return text("（剧本已耗尽，桩兜底答复）");
    }

    /** 零参工具的入参契约 record:序列化产物就是空对象线格式 */
    public record EmptyArgs() {
    }
}
```

**件 2｜Agent 装配：`test162/config/AgentStackConfig.java`**。桩 Bean + 架在桩上的 ChatClient + 对账工具，一条真总线（registry 同时挂进客户端观测与工具观测）。场景一的换装接线就在这里：`ToolCallingManager` 手工构建后调 `setObservationConvention(...)`——这与 Spring AI 官方自动装配完全同机制（`spring-ai-autoconfigure-model-tool` 的 `ToolCallingAutoConfiguration` 收集 `ToolCallingObservationConvention` Bean 后调的就是这个 setter，sources 实证；Builder 没有 convention 槽位，javap 实证）。**为什么 Convention 声明成 Bean 却不走"@Bean 即生效"**：`ToolCallingObservationConvention` 不继承 `GlobalObservationConvention`，Boot 收集全局 Convention 的那张网收不到它——它的官方入口就是 manager 的 setter。

```java
// test/test162/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient + 对账工具
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演:
// ChatClient 用五参 builder 显式传入容器 ObservationRegistry 与观测版 ToolCallingManager,
// 保证 ChatClient/ChatModel/Tool 三层观测走同一条真总线——平台治理 Bean 们消费的才是同一份事件。
// 平台产线 Convention 在这里换装进 ToolCallingManager:场景一"换标签不动 Handler"的接线点
package test.test162.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.observation.ToolCallingObservationConvention;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test162.stub.FakeChatModel;
import test.test162.tool.OrderLookupTool;

@Configuration
public class AgentStackConfig {

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉。手工 @Bean 注册,桩类保持在 stub 包纯净 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry) {
        return new FakeChatModel(registry);
    }

    /** 对账查询工具做成 Bean:三个场景共用这一个工具,装配一次编译通过 */
    @Bean
    public OrderLookupTool orderLookupTool() {
        return new OrderLookupTool();
    }

    /** 平台产线 Convention 声明成 Bean:类型是 ToolCallingObservationConvention——
     *  它不继承 GlobalObservationConvention,Boot 的全局收集收不到它;官方换装路径是
     *  ToolCallingManager 的 setter,下面的 manager Bean 里显式调用(javap/sources 双实证) */
    @Bean
    public ToolCallingObservationConvention platformToolConvention() {
        return new PlatformToolConvention();
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿换装后的 manager 执行 @Tool */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, OrderLookupTool lookupTool, ObservationRegistry registry,
            ToolCallingObservationConvention platformConvention) {
        // build() 的返回类型就是具体类 DefaultToolCallingManager(javap 实证),setter 才换得进 Convention
        DefaultToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测(spring.ai.tool)从这里发进真总线
                .build();
        // 换装:此后工具观测的工具名标签 = gw:前缀(§2.3 的"继承 Default 只覆写关心的方法"落地)
        manager.setObservationConvention(platformConvention);
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(lookupTool))
                .build();
    }
}
```

**件 3｜平台产线 Convention：`test162/config/PlatformToolConvention.java`**。§2.3 那段 `IndustrialToolConvention` 的工业形态落成可跑的代码：继承 `DefaultToolCallingObservationConvention` 只覆写关心的 protected 单参方法。只换"观察视角"（标签值加 `gw:` 前缀），不换"执行身份"（`ToolDefinition.name()` 原样）——标签是聚合维度，不是调用契约。

```java
// test/test162/config/PlatformToolConvention.java —— 平台产线标签 Convention(场景一主角)
// 工业姿势与正文 §2.3 的 IndustrialToolConvention 同款:继承 Default 实现只覆写关心的 protected
// 单参方法,直接替换返回值。换装路径 = ToolCallingManager 的 setObservationConvention
// (Spring AI 自动装配同机制:spring-ai-autoconfigure-model-tool 收集 ToolCallingObservationConvention
// Bean 后调同一 setter,sources 实证;Builder 无 convention 槽位,javap 实证)。
// 只换"观察视角"(标签值),不换"执行身份"(ToolDefinition.name() 原样)——标签是聚合维度,不是调用契约
package test.test162.config;

import io.micrometer.common.KeyValue;
import org.springframework.ai.tool.observation.DefaultToolCallingObservationConvention;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

public class PlatformToolConvention extends DefaultToolCallingObservationConvention {

    /** 产线前缀:底座属于"Agent 网关(gw)"团队,所有业务线的工具标签统一加这个视角前缀 */
    public static final String LINE_PREFIX = "gw:";

    @Override
    protected KeyValue toolDefinitionName(ToolCallingObservationContext ctx) {
        // 标签名沿用框架同一个 key(start 注入与 stop 重放都用它)——同名标签是"覆盖"不是"并存"(§2.11 坑②),
        // 这里覆盖的正是 Default 实现写进去的那个值,聚合告警从此按产线分维度
        return KeyValue.of("spring.ai.tool.definition.name", LINE_PREFIX + ctx.getToolDefinition().name());
    }
}
```

**件 4｜治理 Bean 装配：`test162/config/GovRadioConfig.java`**。五个治理 Bean 一次给全：账本 Handler（认领一切）、脱敏 Filter、审计 Handler（只认工具观测）、甲/乙两条业务线的认领 Handler。全部声明成容器 Bean 由 Boot 自动挂进 Registry（§2.3 自动装配）——这就是"平台底座只发 Bean，业务线零改动"的落点。

```java
// test/test162/config/GovRadioConfig.java —— 平台治理 Bean 装配:一个账本 Handler + 脱敏 Filter + 审计/认领 Handler
// 五个治理 Bean 全部声明成容器 Bean,由 Boot 自动挂进 ObservationRegistry(§2.3 自动装配)——
// 这就是"平台底座只发 Bean,业务线零改动"的落点;每个 Bean 只认领自己的菜(supportsContext 类型化认领)
package test.test162.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.regex.Pattern;

import test.test162.service.AuditTrail;
import test.test162.service.LineWatch;
import test.test162.service.ObservationLedger;

@Configuration
public class GovRadioConfig {

    /** 脱敏产物在 Context 状态袋里的键:Filter 写、审计 Handler 读——一次加工处处可见(§2.10 总结表) */
    public static final String MASKED_ARGS_KEY = "gov.masked.arguments";

    /**
     * 件①|账本 Handler:认领一切,三个生命周期回调各记一笔——保住全量事件流的单一事实源。
     * start 行也定格当时的低基数标签:场景一靠"start 行无 env、stop 行有 env"钉死全局标签通道的落值时机
     */
    @Bean
    public ObservationHandler<Observation.Context> ledgerHandler(ObservationLedger ledger) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;   // 认领一切:治理视角不允许"某类观测没进流水"的盲区
            }

            @Override
            public void onStart(Observation.Context context) {
                ledger.append(context, "start");
            }

            @Override
            public void onError(Observation.Context context) {
                ledger.append(context, "error");
            }

            @Override
            public void onStop(Observation.Context context) {
                ledger.append(context, "stop");
            }
        };
    }

    /**
     * 件②|脱敏 Filter(场景二主角):工具参数进审计留痕前先过这里——§2.2 设计要点 3 的"脱敏必须放
     * Filter"落地。写法守 §2.11 坑③的正道:原地改(put 进状态袋)+ 返回同一实例,不换新对象。
     * 过滤器对非工具观测原样放行:全局 Bean 会对每个观测跑一次,类型分诊写在自己体内
     */
    @Bean
    public ObservationFilter maskArgumentsFilter() {
        return context -> {
            if (context instanceof ToolCallingObservationContext tool) {
                // 原文一直在 Context 字段上(工具执行也要用它,观测层动不得);脱敏只加工"观测出口"的副本
                String raw = tool.getToolCallArguments();
                tool.put(MASKED_ARGS_KEY, Masker.mask(raw));
            }
            return context;   // 同一实例:换新实例会让两条读取路径看到不同对象(§2.11 坑③实测)
        };
    }

    /**
     * 件③|审计 Handler(场景二):只认工具观测。onStart 记"脱敏产物未就位"的事实,
     * onStop 读 Filter 加工后的终值——两个回调的差别就是 Filter 时序的机器证据
     */
    @Bean
    public ObservationHandler<Observation.Context> auditTrailHandler(AuditTrail trail) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;   // 审计只吃工具观测
            }

            @Override
            public void onStart(Observation.Context context) {
                trail.appendStart(Masker.head(((ToolCallingObservationContext) context).getToolCallArguments()));
            }

            @Override
            public void onStop(Observation.Context context) {
                ToolCallingObservationContext tool = (ToolCallingObservationContext) context;
                // masked 从状态袋取(Filter 写入的脱敏产物);raw 如实记原文,警示"绕过脱敏读字段"的反模式
                trail.appendStop((String) tool.get(MASKED_ARGS_KEY),
                        Masker.head(tool.getToolCallArguments()));
            }
        };
    }

    /**
     * 件④|业务线甲 Handler(场景四):只认模型观测,onStop 记"完成一轮往返"——
     * 往返数是甲业务的 SLA 指标,别的它不看
     */
    @Bean
    public ObservationHandler<Observation.Context> modelRoundHandler(LineWatch watch) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatModelObservationContext;
            }

            @Override
            public void onStop(Observation.Context context) {
                watch.modelRound();
            }
        };
    }

    /**
     * 件⑤|业务线乙 Handler(场景四):只认工具观测,onStop 记工具名——
     * 同一条总线广播,三个 Handler 各认各的菜互不干扰
     */
    @Bean
    public ObservationHandler<Observation.Context> toolWatchHandler(LineWatch watch) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStop(Observation.Context context) {
                watch.toolCall(((ToolCallingObservationContext) context).getToolDefinition().name());
            }
        };
    }

    /** 脱敏规则:把 8 位以上的连续数字段替换成"****N位"——正则替换逐字符确定,输出可复现。
     *  独立成静态工具类:脱敏口径收敛在一处,后续新增消费方(报表/推送)也走同一份规则不分叉 */
    static final class Masker {

        private Masker() {
        }

        /** 脱敏:连续数字 ≥8 位视为敏感段,整段替换为 ****+位数(位数保留,审计还能核对长度一致性)。
         *  带函数的替换走 Matcher.replaceAll(Function)(String.replaceAll 只收字面替换串,编译实证) */
        static String mask(String raw) {
            return Pattern.compile("\\d{8,}").matcher(raw)
                    .replaceAll(m -> "****" + m.group().length() + "位");
        }

        /** 原文截断:审计行里保留原文的前 40 字符作"原文在场"的事实证据,避免整段长文刷屏 */
        static String head(String raw) {
            return raw == null ? "null" : (raw.length() <= 40 ? raw : raw.substring(0, 40) + "…");
        }
    }
}
```

**件 5｜事件流水账本：`test162/service/ObservationLedger.java`**。一个"认领一切"的通用 Handler + 角色分类，与 01 关同构；本篇的差异在第三个字段——每条事件把**回调时刻的低基数标签**定格成文本（排序后拼接：标签存储是 ConcurrentHashMap，§2.11 坑②，迭代序不确定，排序才保冷启动逐字一致）。场景一靠"start 行无 env、stop 行有 env"钉死全局标签通道的落值时机。

```java
// test/test162/service/ObservationLedger.java —— 观测事件流水账本:一个 Handler 往里写,各场景快照式读出
// 治理视角与 01 关反查视角同构:一个"认领一切"的通用 Handler 保住全量事件流,分类交给 classify。
// 与 01 关的差异在第三个字段:stop/start 行同时把当时的低基数标签定格成文本——
// 场景一靠"同一观测 start 行无 env、stop 行有 env"验证全局标签通道走 Filter 通道(§2.3 配置表)
package test.test162.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

import io.micrometer.observation.Observation;

@Component
public class ObservationLedger {

    /** 事件流水:start/error/stop 逐条追加——治理 Bean 们各取所需,账本只管如实记账 */
    public final List<ObsEvent> events = new CopyOnWriteArrayList<>();

    /**
     * 一条观测事件:role 是分类后的角色,phase 是生命周期事件,tags 是回调时刻的低基数标签快照。
     * 标签存储是 ConcurrentHashMap(§2.11 坑②),迭代序不确定——拼进输出前必须排序,冷启动才逐字一致
     */
    public record ObsEvent(String role, String phase, String tags) {
        /** 带标签的行文本:{"k=v, k=v"} 形态,无标签时退化为 role:phase */
        public String text() {
            return tags.isEmpty() ? role + ":" + phase : role + " " + phase + " {" + tags + "}";
        }
    }

    /**
     * 角色分类:instanceof 认领(§2.5 的 supportsContext 同款思路,这里是账本自己的分诊)。
     * 工具观测拼上 ToolDefinition.name()——注意这是"执行身份",与 Convention 换过的"标签视角"
     * (gw:前缀)是两回事,场景一的对照全靠这个差别说话
     */
    public static String classify(Observation.Context context) {
        if (context instanceof ChatClientObservationContext) {
            return "chatClient";
        }
        if (context instanceof ChatModelObservationContext) {
            return "chatModel";
        }
        if (context instanceof ToolCallingObservationContext tool) {
            return "tool:" + tool.getToolDefinition().name();
        }
        if (context instanceof AdvisorObservationContext advisor) {
            return "advisor:" + advisor.getAdvisorName();
        }
        return "biz:" + context.getName();
    }

    /** Handler 回调入口:append-only,顺序即真相;tags 是此刻的低基数标签排序拼接(无标签为空串) */
    public void append(Observation.Context context, String phase) {
        String tags = StreamSupport.stream(context.getLowCardinalityKeyValues().spliterator(), false)
                .map(kv -> kv.getKey() + "=" + kv.getValue())
                .sorted()                                 // 排序 kills ConcurrentHashMap 的迭代序漂移
                .collect(Collectors.joining(", "));
        events.add(new ObsEvent(classify(context), phase, tags));
    }

    /** 快照下标:动作前记一笔,动作后 since(base) 只取本次增量——与冷启动次数、请求顺序彻底无关 */
    public int mark() {
        return events.size();
    }

    /** 取增量切片并固化:List.copyOf 不可变快照,账本后续再追加不影响已取出的报告 */
    public List<ObsEvent> since(int base) {
        return List.copyOf(events.subList(base, events.size()));
    }
}
```

**件 6｜审计留痕缓冲：`test162/service/AuditTrail.java`**。场景二的数据面：审计 Handler 在 onStart/onStop 各留一行，两行对照就是"Filter 停前加工、Handler 只读终值"的机器证据。

```java
// test/test162/service/AuditTrail.java —— 审计留痕缓冲(场景二):审计 Handler 往里写,端点快照式读出
// 每行回答"审计方在两个回调时刻各看到了什么":onStart 时脱敏产物还没有(Filter 只在 stop 中段跑,
// §2.2 时序),onStop 时拿到的是 Filter 加工后的终值——"脱敏必须放 Filter"的机器证据就在这两行里
package test.test162.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

@Component
public class AuditTrail {

    /** 审计行缓冲:append-only,读取走快照差值(与请求顺序、冷启动次数无关) */
    public final List<AuditRow> rows = new CopyOnWriteArrayList<>();

    /**
     * 一行审计:at=回调名;maskedReady=脱敏产物是否已就位;masked=脱敏后的参数终值(onStart 时为占位);
     * raw=Context 字段里的原始参数——如实保留"原文一直在字段上"的事实,平台纪律是"审计方只许读脱敏产物"
     */
    public record AuditRow(String at, boolean maskedReady, String masked, String raw) {
    }

    /** onStart 视角:脱敏产物还没出生(Filter 未跑),原文已在字段上 */
    public void appendStart(String raw) {
        rows.add(new AuditRow("onStart", false, "（尚无——Filter 在 stop 中段才跑）", raw));
    }

    /** onStop 视角:Filter 已加工,审计方读到的 masked 是终值 */
    public void appendStop(String masked, String raw) {
        rows.add(new AuditRow("onStop", true, masked, raw));
    }

    /** 快照下标:问之前记一笔 */
    public int mark() {
        return rows.size();
    }

    /** 取增量切片并固化 */
    public List<AuditRow> since(int base) {
        return List.copyOf(rows.subList(base, rows.size()));
    }
}
```

**件 7｜业务线认领缓冲：`test162/service/LineWatch.java`**。场景四的数据面：甲只收模型观测、乙只收工具观测，行文本不带全局序号——与"这条线今天被几个场景先跑过"彻底无关，冷启动/乱序请求输出都逐字一致。

```java
// test/test162/service/LineWatch.java —— 两条业务线的认领缓冲(场景四):各自 Handler 往里写
// 业务线甲只关心"模型往返了几轮"、业务线乙只关心"工具被调了几次"——supportsContext 各认各的菜,
// 广播语义下互不干扰(§2.5/§2.6)。行文本不带全局序号:端点输出靠列表内容与条数说话,
// 与"这条线今天被几个场景先跑过"彻底无关,冷启动/乱序请求输出都逐字一致
package test.test162.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

@Component
public class LineWatch {

    /** 业务线甲的缓冲:模型观测的 onStop 一轮记一行 */
    public final List<String> modelRounds = new CopyOnWriteArrayList<>();

    /** 业务线乙的缓冲:工具观测的 onStop 一次记一行 */
    public final List<String> toolCalls = new CopyOnWriteArrayList<>();

    /** 业务线甲的认领动作:onStop 才记——"完成一轮"是闭合后的事实,onStart 只是开始 */
    public void modelRound() {
        modelRounds.add("模型往返完成");
    }

    /** 业务线乙的认领动作:行里带上工具名,聚合时按工具分维度 */
    public void toolCall(String toolName) {
        toolCalls.add("工具 " + toolName + " 完成");
    }

    /** 快照下标:问之前各记一笔 */
    public int markModels() {
        return modelRounds.size();
    }

    public int markTools() {
        return toolCalls.size();
    }

    /** 取增量切片并固化 */
    public List<String> modelsSince(int base) {
        return List.copyOf(modelRounds.subList(base, modelRounds.size()));
    }

    public List<String> toolsSince(int base) {
        return List.copyOf(toolCalls.subList(base, toolCalls.size()));
    }
}
```

**件 8｜裸 Registry 实验台：`test162/service/GovExperimentsService.java`**。场景五/六的机制实验：每条实验各自 `ObservationRegistry.create()` 起一套独立小总线——平台团队排查机制问题时的隔离姿势，与 §2.12 的"/tmp 实测"同一方法论。

```java
// test/test162/service/GovExperimentsService.java —— 裸 Registry 实验台(场景五/六)
// 两个机制实验不碰容器总线,每条实验各自 ObservationRegistry.create() 起一套独立小总线——
// 与正文 §2.12 的"/tmp 实测"同一方法论:裸 Registry 与 Boot 装配的 Registry 用同一套 SimpleObservation
// 机制,机制结论在裸实现上成立,在容器里同样成立,且互不污染其他场景的输出
package test.test162.service;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.stereotype.Service;

@Service
public class GovExperimentsService {

    /**
     * 场景五:名单快照时序实验。实验甲在观测创建之后才挂 Handler(名单已在构造器里快照定型);
     * 实验乙先挂 Handler 再创建观测(对照组)——两个 start+stop 走完,回调数 0 : 2 就是坑①的机器版
     */
    public Map<String, Object> snapshotTiming() {
        Map<String, Object> result = new LinkedHashMap<>();

        // 实验甲:先创建观测(此刻名单快照),后挂 Handler——晚到者赶不上这一单
        ObservationRegistry lateRegistry = ObservationRegistry.create();
        Observation lateObs = Observation.createNotStarted("lab.snapshot", lateRegistry);   // 快照定格在这一刻
        int[] lateCount = { 0, 0 };
        lateRegistry.observationConfig().observationHandler(countingHandler(lateCount));
        lateObs.start();
        lateObs.stop();

        // 实验乙(对照组):先挂 Handler,再创建观测——名单里有它,回调齐全
        ObservationRegistry earlyRegistry = ObservationRegistry.create();
        int[] earlyCount = { 0, 0 };
        earlyRegistry.observationConfig().observationHandler(countingHandler(earlyCount));
        Observation earlyObs = Observation.createNotStarted("lab.snapshot", earlyRegistry);
        earlyObs.start();
        earlyObs.stop();

        // 回调总数 = onStart + onStop 两档相加:晚到者 0,对照组 2——与 verdict 文案逐字对齐
        result.put("lateRegisterCallbacks", lateCount[0] + lateCount[1]);
        result.put("earlyRegisterCallbacks", earlyCount[0] + earlyCount[1]);
        result.put("verdict", "名单在观测创建那一刻快照定型——创建后才挂的 Handler 回调 0 次，创建前挂的对照组 2 次全收");
        return result;
    }

    /**
     * 场景六:异常矩阵实验(§2.12 的机器版)。三块各一套独立裸 Registry:
     * 甲=坏 Handler onStart 抛(异常原样上抛到业务,"请求被打挂"的直接证据);
     * 乙=同一颗坏 Handler 套自吞包装(观测故障降级为少一条观测,业务无感);
     * 丙=Filter 在 stop 中段抛(后面所有 Filter 与全体 onStop 不再执行——span 不闭合,整条丢)
     */
    public Map<String, Object> exceptionMatrix() {
        Map<String, Object> result = new LinkedHashMap<>();

        // 实验甲:坏 Handler( onStart 一进就抛"审计存储挂了")——不 catch 的话这条 HTTP 请求当场 500
        ObservationRegistry badRegistry = ObservationRegistry.create();
        badRegistry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStart(Observation.Context context) {
                throw new IllegalStateException("审计存储连接失败");
            }
        });
        String thrownByBad = "无";
        try {
            Observation.createNotStarted("lab.audit", badRegistry).start().stop();
        }
        catch (Exception ex) {
            // 演示性 catch:这里捕获本身就是"异常从观测层传到了业务层"的直接证据(§2.12 零兜底实测)
            thrownByBad = ex.getClass().getSimpleName() + "：" + ex.getMessage();
        }
        result.put("badHandlerThrown", thrownByBad);

        // 实验乙:同一颗坏 Handler 套上"自吞异常"包装——回调里的故障被吞掉并计数,业务照常走完
        ObservationRegistry wrappedRegistry = ObservationRegistry.create();
        int[] swallowed = { 0 };
        wrappedRegistry.observationConfig().observationHandler(selfSwallow(breakingHandler(), swallowed));
        String thrownByWrapped = "无";
        try {
            Observation.createNotStarted("lab.audit", wrappedRegistry).start().stop();
        }
        catch (Exception ex) {
            thrownByWrapped = ex.getClass().getSimpleName() + "：" + ex.getMessage();
        }
        result.put("swallowThrown", thrownByWrapped);
        result.put("swallowedCount", swallowed[0]);

        // 实验丙:Filter 在 map() 里抛——stop() 中段上抛,排在后面的全部加工与全体 onStop 不再执行
        ObservationRegistry filterRegistry = ObservationRegistry.create();
        int[] handlerCounts = { 0, 0 };
        filterRegistry.observationConfig().observationHandler(countingHandler(handlerCounts));
        // 计数 Handler 里的 onStart=下标0、onStop=下标1;Filter 在观测创建前注册(变量隔离:只考 Filter 抛)
        filterRegistry.observationConfig()
                .observationFilter(context -> {
                    throw new IllegalStateException("脱敏过滤器配置错误");
                });
        String thrownByFilter = "无";
        try {
            Observation filterObs = Observation.createNotStarted("lab.span", filterRegistry);
            filterObs.start();               // start 不经过 Filter:onStart 回调照常执行
            filterObs.stop();                // stop 中段 Filter 抛——异常从这里冒出来
        }
        catch (Exception ex) {
            thrownByFilter = ex.getClass().getSimpleName() + "：" + ex.getMessage();
        }
        result.put("filterThrown", thrownByFilter);
        result.put("handlerOnStart", handlerCounts[0]);
        result.put("handlerOnStop", handlerCounts[1]);
        result.put("verdict", "自吞异常是平台纪律不是框架承诺——回调体自吞+计数，让观测故障只降级为少一条观测；Filter 一抛 span 不闭合，指标与 trace 整条丢");
        return result;
    }

    /** 计数 Handler:onStart 计入 [0],onStop 计入 [1]——快照/时序实验的"回调到底来没来"探针 */
    private ObservationHandler<Observation.Context> countingHandler(int[] counts) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStart(Observation.Context context) {
                counts[0]++;
            }

            @Override
            public void onStop(Observation.Context context) {
                counts[1]++;
            }
        };
    }

    /** 那颗会抛的坏 Handler:甲实验直接挂,乙实验被自吞包装裹着挂——同一故障,两种命运 */
    private ObservationHandler<Observation.Context> breakingHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStart(Observation.Context context) {
                throw new IllegalStateException("审计存储连接失败");
            }
        };
    }

    /**
     * 自吞包装:平台底座给所有 Handler 的统一保险——委托体的每个回调 try-catch 兜住,
     * 故障计数进 failures;§2.12 的工程结论"自吞异常这层保险要自己写"的成品形态
     */
    private ObservationHandler<Observation.Context> selfSwallow(ObservationHandler<Observation.Context> delegate,
            int[] failures) {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                // supportsContext 在创建期快照阶段被调,抛了会把观测整个弄死(§2.12 矩阵第一行)——原样透传不吞
                return delegate.supportsContext(context);
            }

            @Override
            public void onStart(Observation.Context context) {
                try {
                    delegate.onStart(context);
                }
                catch (Exception ex) {
                    failures[0]++;   // 吞掉+计数:观测故障只降级为"少这一笔",不打挂业务
                }
            }

            @Override
            public void onStop(Observation.Context context) {
                try {
                    delegate.onStop(context);
                }
                catch (Exception ex) {
                    failures[0]++;
                }
            }

            @Override
            public void onError(Observation.Context context) {
                try {
                    delegate.onError(context);
                }
                catch (Exception ex) {
                    failures[0]++;
                }
            }
        };
    }
}
```

**件 9｜「问一次」执行器：`test162/service/ScenarioAskService.java`**。三个 HTTP 场景共用同一份问法与同一次客户端调用——问法收拢成常量，输出才可跨场景对账。

```java
// test/test162/service/ScenarioAskService.java —— HTTP 场景共用的「问一次」执行器(场景一/二/四)
// 职责:执行一次 ChatClient 调用返回答案——快照差值由各端点在自己的缓冲上做
// (账本/审计/认领三条线各有各的 mark/since,收拢到一个执行器里反而要传三份下标,不如各管各的)
package test.test162.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class ScenarioAskService {

    /** 问法收拢成常量:各端点用同一份问题,输出才可跨场景对账;散在各控制器里迟早改漂 */
    public static final String PAY_QUESTION = "PAY-6222021234567890123 这笔的对账状态如何？";

    private final ChatClient client;

    /** 构造注入:ChatClient 由 AgentStackConfig 装配(含换装后的工具观测 Convention) */
    public ScenarioAskService(ChatClient client) {
        this.client = client;
    }

    /** 问一次:真实客户端栈(advisor 链→桩模型→工具循环),返回固定答复——只有模型行为是剧本 */
    public String ask(String question) {
        return client.prompt().user(question).call().content();
    }
}
```

**件 10｜对账查询工具：`test162/tool/OrderLookupTool.java`**。场景一/二/四共认领的唯一工具；单参方法靠编译器 `-parameters` 开关进字节码（Boot parent 已开），schema 才带字段名——剧本端的入参 record 与它共用同一份字段约定。

```java
// test/test162/tool/OrderLookupTool.java —— 三个 HTTP 场景共用的对账查询工具(场景一/二/四认领)
// 不挂 @Component:工具对象经 ToolCallbacks.from(...) 注册进 ChatClient 的 defaultTools。
// 单参方法:参数名靠编译器 -parameters 开关进字节码(Boot parent 已开,javap 实证),schema 才带字段名
package test.test162.tool;

import org.springframework.ai.tool.annotation.Tool;

public class OrderLookupTool {

    /**
     * 查询对账状态:返回值是固定文案,工具的"执行结果"由 demo 定死,确定性才谈得上逐字对照。
     * 入参 paymentRef 是"支付参考号"——场景二让剧本塞一个带 19 位长数字的参考号进去,
     * 平台脱敏 Filter 才有真东西可加工(工具执行拿到的永远是原文,脱敏只动观测出口)
     */
    @Tool(description = "按支付参考号查询对账状态")
    public String lookupOrder(String paymentRef) {
        return "参考号 " + paymentRef + " 的对账状态为已核销";
    }

    /** 工具入参契约 record:剧本端与工具端共用同一份字段约定,序列化/反序列化不漂移 */
    public record LookupArgs(String paymentRef) {
    }
}
```

**场景一：云平台 Agent 网关团队——标签口径在 Convention 一处立住，业务线零改动**

**业务现场**：十几条业务线共用一套观测底座，各线工具名标签口径漂移，聚合告警按工具名分组对不上账。**痛点**：标签口径是"格式"不是"用途"——去 Handler 里改是白改（KeyValues 到 Handler 时已定型，§2.1）；逐条业务线发版统一命名更不现实。**落点**：Convention 换装（§2.3）——底座声明一个继承 `Default*` 的 Convention，只覆写工具名一个 protected 方法，所有业务线的工具标签统一加上产线前缀。**设计要点**：换的是"观察视角"不是"执行身份"；另用 `management.observations.key-values` 给**所有**观测统一补 `env=prod` 公共标签——两条标签通道（Convention 分域、全局通道普惠）各验各的。

```java
// test/test162/controller/PlatformTagsController.java —— 场景一:产线标签换装 + 全局标签通道的验证出口
// 剧本一轮工具调用,从账本切片里取 chatModel 与 tool 两类角色的 start/stop 行(带当时的低基数标签快照):
// 标签里的 gw: 前缀证明 Convention 换装生效;env=prod 只出现在 stop 行证明全局标签通道走 Filter 通道
package test.test162.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test162.service.ObservationLedger;
import test.test162.service.ObservationLedger.ObsEvent;
import test.test162.service.ScenarioAskService;
import test.test162.stub.FakeChatModel;
import test.test162.tool.OrderLookupTool;

@RestController
@RequestMapping("/test162")
public class PlatformTagsController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;
    private final ObservationLedger ledger;

    public PlatformTagsController(ScenarioAskService askService, FakeChatModel model, ObservationLedger ledger) {
        this.askService = askService;
        this.model = model;
        this.ledger = ledger;
    }

    @GetMapping("/gov/platform-tags")
    public Map<String, Object> platformTags() {
        // 剧本:第 1 轮决定调对账工具(带"支付参考号"参数),第 2 轮汇总答复——一轮工具调用的标准树形
        model.script(List.of(
                model.toolCall("lookupOrder", new OrderLookupTool.LookupArgs("PAY-6222021234567890123")),
                model.text("对账状态：已核销（固定答复）")));

        int base = ledger.mark();
        String answer = askService.ask(ScenarioAskService.PAY_QUESTION);

        // 只取 chatModel 与 tool 两类角色:平台标签治理的验证面就是这两类;advisor/chatClient 行不进输出
        List<String> rows = ledger.since(base).stream()
                .filter(e -> e.role().equals("chatModel") || e.role().startsWith("tool:"))
                .map(ObsEvent::text)
                .toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", ScenarioAskService.PAY_QUESTION);
        body.put("rows", rows);
        body.put("answer", answer);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test162/gov/platform-tags"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"question":"PAY-6222021234567890123 这笔的对账状态如何？","rows":["chatModel start {gen_ai.operation.name=chat, gen_ai.request.model=none, gen_ai.response.model=none, gen_ai.system=fake}","chatModel stop {env=prod, gen_ai.operation.name=chat, gen_ai.request.model=none, gen_ai.response.model=none, gen_ai.system=fake}","tool:lookupOrder start {gen_ai.operation.name=execute_tool, gen_ai.system=spring_ai, spring.ai.kind=tool_call, spring.ai.tool.definition.name=gw:lookupOrder, spring.ai.tool.type=FUNCTION}","tool:lookupOrder stop {env=prod, gen_ai.operation.name=execute_tool, gen_ai.system=spring_ai, spring.ai.kind=tool_call, spring.ai.tool.definition.name=gw:lookupOrder, spring.ai.tool.type=FUNCTION}","chatModel start {gen_ai.operation.name=chat, gen_ai.request.model=none, gen_ai.response.model=none, gen_ai.system=fake}","chatModel stop {env=prod, gen_ai.operation.name=chat, gen_ai.request.model=none, gen_ai.response.model=none, gen_ai.system=fake}"],"answer":"对账状态：已核销（固定答复）"}
```

判读要点：

1. **role 还是 `tool:lookupOrder`，标签里却是 `gw:lookupOrder`**——账本分类读的是 `ToolDefinition.name()`（执行身份），Convention 换的是 `spring.ai.tool.definition.name` 这个标签（观察视角）。标签同名覆盖（§2.11 坑②：一张 Map 谁后写谁说了算）在这里被正向利用：平台 Convention 用同一个 key 覆掉 Default 实现写的值，聚合告警从此按产线分维度；
2. **`env=prod` 只出现在 stop 行**——全局标签通道走的是 Filter 通道（Boot 4.1 sources 实证：`PropertiesObservationFilterPredicate` 实现了 `ObservationFilter.map`，在 stop 中段 `addLowCardinalityKeyValues`），onStart 视角看不到、onStop 终值起可见。这正是 §2.2 设计要点 3"Filter 排在 Handler 的 stop 回调之前"的机器版；
3. **chatModel 行同样带 `env=prod` 但没有工具名标签**——全局通道对**所有**观测普惠生效；Convention 换装只对工具观测生效（`ToolCallingObservationConvention` 只认领工具 Context）。两条通道分域清楚，谁也不越界；
4. **业务线零改动**——工具照常 `@Tool`、埋点照常一行不写："一行埋点不改，换一种标签口径"（§2.2 设计要点 1 的镜像）。

**场景二：支付机构对账审计平台——脱敏收口在 Filter，审计方只读终值**

**业务现场**：合规审计要求工具参数先进脱敏，审计留痕里只许出现脱敏后终值。**痛点**：审计 Handler 自己脱敏 = 每个消费方各脱一遍还可能漏；而 Handler 在 onStart 拿到参数时，原文已经在 Context 字段上了（§2.2：文本 Handler 在 Filter 加工前就拿到原始内容）。**落点**：脱敏收口在 Filter（§2.3 全家桶里 `ToolCallingContentObservationFilter` 的同款角色，平台自建实现）——Filter 在 stop 中段把脱敏产物写进 Context 状态袋（`put`），审计 Handler 在 onStop 只读这份产物。**设计要点**：脱敏只动观测出口、不动工具执行（工具照常按原文核销）；Filter 原地改 + 返回同一实例（§2.11 坑③ 的正道）；原文截断保留"原文在场"的事实，警示"绕过脱敏直接读字段"的反模式。

```java
// test/test162/controller/AuditTrailController.java —— 场景二:脱敏在 Filter、审计在 Handler 的分工验证出口
// 同一轮工具调用,审计 Handler 在 onStart/onStop 各留一行:两行对照就是"Filter 停前加工、
// Handler 只读终值"的机器证据——审计方若直接读 Context 字段拿到的永远是原文(反模式现场)
package test.test162.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test162.service.AuditTrail;
import test.test162.service.AuditTrail.AuditRow;
import test.test162.service.ScenarioAskService;
import test.test162.stub.FakeChatModel;
import test.test162.tool.OrderLookupTool;

@RestController
@RequestMapping("/test162")
public class AuditTrailController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;
    private final AuditTrail trail;

    public AuditTrailController(ScenarioAskService askService, FakeChatModel model, AuditTrail trail) {
        this.askService = askService;
        this.model = model;
        this.trail = trail;
    }

    @GetMapping("/gov/audit-trail")
    public Map<String, Object> auditTrail() {
        // 剧本:与场景一同一轮工具调用——参考号里带 19 位长数字,脱敏 Filter 才有真东西可加工
        model.script(List.of(
                model.toolCall("lookupOrder", new OrderLookupTool.LookupArgs("PAY-6222021234567890123")),
                model.text("对账状态：已核销（固定答复）")));

        int base = trail.mark();
        String answer = askService.ask(ScenarioAskService.PAY_QUESTION);

        // 快照差值取本请求的审计行:onStart 一行 + onStop 一行
        List<AuditRow> rows = trail.since(base);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", ScenarioAskService.PAY_QUESTION);
        body.put("rows", rows);
        body.put("answer", answer);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test162/gov/audit-trail"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"question":"PAY-6222021234567890123 这笔的对账状态如何？","rows":[{"at":"onStart","maskedReady":false,"masked":"（尚无——Filter 在 stop 中段才跑）","raw":"{\"paymentRef\":\"PAY-6222021234567890123\"}"},{"at":"onStop","maskedReady":true,"masked":"{\"paymentRef\":\"PAY-****19位\"}","raw":"{\"paymentRef\":\"PAY-6222021234567890123\"}"}],"answer":"对账状态：已核销（固定答复）"}
```

判读要点：

1. **onStart 行 `maskedReady=false`**——Filter 只在 stop() 中段跑一次（§2.11 坑③：单程、正序），onStart 时刻脱敏产物还没出生；想在 onStart 拿脱敏值是结构性不可能，不是实现疏漏；
2. **onStop 行 `masked="{"paymentRef":"PAY-****19位"}"`**——19 位长数字整段替换、位数保留（审计还能核对长度一致性）；
3. **raw 字段如实保留原文**——原文一直在 Context 字段上（工具执行要用它，观测层动不得）；平台纪律是"审计方只许读脱敏产物"，谁直接读字段谁就是反模式现场；
4. **一次加工处处可见**（§2.10 总结表 ObservationFilter 行）——计次、推送等其他 Handler 若也要参数，读同一个 `put` 键即可，脱敏规则只在 Filter 一处维护；
5. **工具执行不受影响**——answer 照常按原文核销：脱敏是观测出口的加工，不是业务数据的改写。

把场景一与场景二拼回同一次观测——两类标签来源与脱敏产物的**落值时序**（框架真件实测口径）：

```mermaid
sequenceDiagram
    participant B as 工具循环（埋点方）
    participant O as Observation
    participant CV as Convention（平台换装：gw: 前缀）
    participant F as Filter 链（全局标签通道 + 平台脱敏）
    participant H as Handler（账本 / 审计 / 甲 / 乙）

    B->>O: createNotStarted（名单此刻快照，§2.11 坑①）
    O->>CV: start()：注入工具名标签 gw:lookupOrder（换装生效）
    O->>H: onStart（注册正序）：账本行无 env；审计行"脱敏未就位"
    Note over O: 工具执行（原文参数照常参与执行，观测层动不得）
    O->>CV: stop() 开头：Convention 标签重放（终值稳定）
    O->>F: stop() 中段：全局通道补 env=prod；脱敏 Filter 写入脱敏产物（各跑一次，正序）
    O->>H: onStop（注册逆序）：账本行 env=prod 在场；审计行读到脱敏终值
```

这张图读完应得出：标签的两个来源**落值时机不同**——Convention 的标签 start 就有、stop 重放保终值稳定；全局公共标签与脱敏产物都走 Filter 通道、只在 stop 中段出现。Handler 的 onStart 视角"看不到后到的东西"，onStop 才是信息最全的主战场（§2.2 设计要点 3 + §2.11 坑③ 的机器版）。

**场景三：医疗影像辅助诊断平台——合规审查期源头掐流，纯配置**

**业务现场**：合规审查期要求"含受保护健康信息（PHI）的内容观测"整体停发，审查结束再恢复。**痛点**：改代码式开关要重新发版；"消费侧过滤"（数据生成了再丢）与"源头掐掉"（观测根本不出生）差一个合规等级。**落点**：`management.observations.enable` 按观测名掐流（§2.3 配置表——纯配置侧的开关，"不动代码、纯配置能对观测做什么"的题眼）；yaml 里一行，审查期结束改回即恢复。**设计要点**：业务代码两个分支完全同构（掐不掐是平台配置说了算，业务只管照常埋点）；用 `isNoop()` 机器验证"没出生"，用账本切片机器验证"回调 0 次"。

```java
// test/test162/controller/PhiGateController.java —— 场景三:合规开关源头掐流的验证出口
// 两个手动业务观测对照:platform.phi.capture 被 yaml 的 management.observations.enable 掐掉
// (createNotStarted 直接返回 NOOP,回调 0 次);platform.normal.capture 不受影响,完整生命周期。
// 业务代码两侧完全同构——掐不掐是平台配置说了算,业务只管照常埋点
package test.test162.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test162.service.ObservationLedger;

@RestController
@RequestMapping("/test162")
public class PhiGateController {

    private final ObservationRegistry registry;
    private final ObservationLedger ledger;

    public PhiGateController(ObservationRegistry registry, ObservationLedger ledger) {
        this.registry = registry;
        this.ledger = ledger;
    }

    @GetMapping("/gov/phi-gate")
    public Map<String, Object> phiGate() {
        int base = ledger.mark();

        // PHI 观测:合规审查期把"含受保护健康信息的内容观测"整体停发——开关在 yaml,不在代码里
        Observation phi = Observation.createNotStarted("platform.phi.capture", registry);
        boolean phiNoop = phi.isNoop();
        phi.start();
        try {
            // 业务照常执行(此处用一次内存计算代表真实的内容扫描):观测被掐,回调一个不来
            phi.lowCardinalityKeyValue("scan.target", "session-content");
        }
        finally {
            phi.stop();
        }

        // 对照组:普通业务观测不在合规名单上——完整生命周期,账本里 start/stop 两行俱全
        Observation normal = Observation.createNotStarted("platform.normal.capture", registry);
        boolean normalNoop = normal.isNoop();
        normal.start();
        try {
            normal.lowCardinalityKeyValue("scan.target", "metadata-only");
        }
        finally {
            normal.stop();
        }

        List<String> rows = ledger.since(base).stream().map(e -> e.role() + ":" + e.phase()).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phiIsNoop", phiNoop);
        body.put("normalIsNoop", normalNoop);
        body.put("ledgerRows", rows);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test162/gov/phi-gate"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"phiIsNoop":true,"normalIsNoop":false,"ledgerRows":["biz:platform.normal.capture:start","biz:platform.normal.capture:stop"]}
```

判读要点：

1. **`phiIsNoop=true`**——掐流发生在 `createNotStarted` 内部（micrometer sources：`isObservationEnabled` 不通过直接返回 NOOP 单例），观测根本没出生：不建 Context、不进 Handler 名单、回调 0 次——"源头"二字的字面义；
2. **`ledgerRows` 里只有 normal 两行**——被掐的观测在账本里零痕迹，未被掐的对照组 start/stop 两行俱全（§2.10 总结表里"降噪方"的位置：观测产生处直接掐掉）；
3. **业务代码两个分支完全同构**——`lowCardinalityKeyValue(...)` 这类埋点写法被掐时也无害（NOOP 上调用是安全空转）；审查期结束把 yaml 改回，无需发版；
4. **yaml 键名带点必须方括号**：`'[platform.phi.capture]': false`——Boot 的 Map 绑定规则，不带方括号点号会被当成嵌套层级，开关静默失灵且无报错。这是本配置最常见的第一个坑。

**场景四：车联网车队运营 Agent——多业务线 Handler 并存，认领互不干扰**

**业务现场**：平台组要"模型往返数"（甲业务的 SLA 指标）、业务线乙要"工具调用明细"（按工具分维度），两份统计曾塞在同一个 Handler 里互相踩。**痛点**：广播语义下没有独占注册——谁都能收到全部事件，靠"约定各自只处理自己的"靠不住；认领写错类型不是漏收就是全收。**落点**：`supportsContext` 类型化认领（§2.5）——两个业务线 Handler 各认各的菜，加上认领一切的账本 Handler，三个消费者同时挂在同一条总线上互不干扰（§2.6）。**设计要点**：认领判定写 `instanceof` 各自的类型；行文本不带全局序号（与请求顺序、冷启动次数彻底无关）。

```java
// test/test162/controller/MultiHandlerController.java —— 场景四:多业务线 Handler 并存广播的验证出口
// 一轮工具调用同时喂饱三条认领线:甲(只认模型观测)记 2 行、乙(只认工具观测)记 1 行、
// 账本(认领一切)记全程——supportsContext 各认各的菜,广播语义下互不干扰(§2.5/§2.6)
package test.test162.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test162.service.LineWatch;
import test.test162.service.ScenarioAskService;
import test.test162.stub.FakeChatModel;
import test.test162.tool.OrderLookupTool;

@RestController
@RequestMapping("/test162")
public class MultiHandlerController {

    private final ScenarioAskService askService;
    private final FakeChatModel model;
    private final LineWatch watch;

    public MultiHandlerController(ScenarioAskService askService, FakeChatModel model, LineWatch watch) {
        this.askService = askService;
        this.model = model;
        this.watch = watch;
    }

    @GetMapping("/gov/multi-handler")
    public Map<String, Object> multiHandler() {
        // 剧本:一轮工具调用 = 两次模型往返 + 一次工具执行——甲应记 2 行、乙应记 1 行
        model.script(List.of(
                model.toolCall("lookupOrder", new OrderLookupTool.LookupArgs("PAY-6222021234567890123")),
                model.text("对账状态：已核销（固定答复）")));

        // 两条缓冲各自记快照下标:互不干扰的另一个含义是"各自的读取通道也互不串味"
        int m = watch.markModels();
        int t = watch.markTools();
        String answer = askService.ask(ScenarioAskService.PAY_QUESTION);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", ScenarioAskService.PAY_QUESTION);
        body.put("modelRounds", watch.modelsSince(m));
        body.put("toolCalls", watch.toolsSince(t));
        body.put("answer", answer);
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test162/gov/multi-handler"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"question":"PAY-6222021234567890123 这笔的对账状态如何？","modelRounds":["模型往返完成","模型往返完成"],"toolCalls":["工具 lookupOrder 完成"],"answer":"对账状态：已核销（固定答复）"}
```

判读要点：

1. **同一轮调用喂饱两条线**：一轮工具调用 = 两次模型往返 + 一次工具执行（§1.2 的树形常识）——甲记 2 行、乙记 1 行，各自缓冲各自读，谁也不串味；
2. **广播不是抢占**——三个 Handler 同时消费同一事件流（§2.6 的验证在真总线上的复现）：账本（认领一切）、甲（只认 `ChatModelObservationContext`）、乙（只认 `ToolCallingObservationContext`）；
3. **认领是唯一过滤点**——Registry 不做任何独占/路由，`supportsContext` 返回什么就消费什么；"给单个观测点配全局唯一 Handler"是反模式（§2.9 适用场景）；
4. **平台组与业务线互不侵入**——甲/乙 Handler 都是底座发的 Bean，业务代码零感知：开闭原则在观测层的又一次落地（§2.2 设计要点 1）。

**场景五：零售供应链中台——"启动期自检观测不到"事故反查（名单快照）**

**业务现场**：中台启动时跑一轮数据自检任务（连库验配置、预热缓存），团队给这条链挂了观测 Handler，但自检的观测怎么都收不到——Handler 代码没毛病、`@Bean` 也生效了。**痛点**：症状与"注册失败/观测没开"一模一样，人肉排查没有入口；真正的机制是**名单在观测创建那一刻快照定型**（§2.11 坑①）——启动期埋点早于 Handler Bean 初始化时，观测创建那一刻的名单是空的。**落点**：裸 Registry 上把时序摆出来对照：创建之后才挂 Handler = 回调 0 次，创建前挂 = 回调 2 次；手工注册入口就是 §2.3 的 `ObservationConfig` 四方法（本实验用的正是 `observationHandler(...)`）。**设计要点**：机制实验用 `ObservationRegistry.create()` 的独立小总线，不污染容器；对照组设计排除"Handler 写错了"的假线索。

```java
// test/test162/controller/GovLabController.java —— 场景五/六的出口:裸 Registry 实验台的两个端点
// 两个端点各自转调 GovExperimentsService 的一条实验;实验体全部用 ObservationRegistry.create()
// 的独立小总线,不碰容器总线——平台团队排查机制问题时的"隔离实验"形态
package test.test162.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test162.service.GovExperimentsService;

@RestController
@RequestMapping("/test162")
public class GovLabController {

    private final GovExperimentsService lab;

    public GovLabController(GovExperimentsService lab) {
        this.lab = lab;
    }

    /** 场景五:名单快照时序——创建后才挂 Handler = 回调 0 次,创建前挂 = 2 次 */
    @GetMapping("/gov/snapshot-timing")
    public Map<String, Object> snapshotTiming() {
        return lab.snapshotTiming();
    }

    /** 场景六:异常矩阵——坏 Handler 打挂请求 / 自吞包装降级 / Filter 抛致 span 不闭合 */
    @GetMapping("/gov/exception-matrix")
    public Map<String, Object> exceptionMatrix() {
        return lab.exceptionMatrix();
    }
}
```

```bash
curl -s "http://localhost:$PORT/test162/gov/snapshot-timing"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"lateRegisterCallbacks":0,"earlyRegisterCallbacks":2,"verdict":"名单在观测创建那一刻快照定型——创建后才挂的 Handler 回调 0 次，创建前挂的对照组 2 次全收"}
```

判读要点：

1. **`lateRegisterCallbacks=0`**——`SimpleObservation` 构造器里把 Handler 名单从 Registry 抄成快照，之后 Registry 再进新 Handler 与它无关（§2.11 坑①：点名册在开工那一刻打印）；
2. **`earlyRegisterCallbacks=2`**——对照组 onStart+onStop 全收：排除"Handler 写错了"的假线索，变量只剩**注册时机**；
3. **高发形态不在请求期**——Boot 的 `@Bean` 在容器启动期就挂好了，请求期观测不受影响；出事的是**顺序敏感的代码**：启动期自检任务（本场景）、测试先 observe 再挂 Handler、`@Lazy` 让 Handler 迟到；
4. **连带纪律**——快照那一刻的 Context 还没 start，`supportsContext` 只能按类型认领、按标签认领会全部落空（§2.11 坑① 连带条）：启动期埋点的观测，Handler 认领它靠类型，不靠任何 start 后才有的标签。

**场景六：工业互联网设备云平台——观测故障不打挂业务（自吞异常纪律的机器验证）**

**业务现场**：设备云的指令链路上挂了审计 Handler，某夜存储抖动 Handler 一连抛异常——设备指令请求被连带打挂，事故等级从"观测故障"升到"产线故障"。**痛点**："观测永远不伤业务"不是框架送的承诺——1.17.0 裸 Registry 对回调异常零兜底（notify 系列无一处 try-catch，§2.12 实测口径），回调一抛当场打到业务代码。**落点**：§2.12 异常矩阵的机器版——三块实验各起一套裸 Registry：坏 Handler 直接挂（异常原样上抛）、同一颗坏 Handler 套自吞包装（故障降级为少一条观测）、Filter 在 stop 中段抛（onStop 整体不执行，span 不闭合）。**设计要点**：自吞包装就是平台底座给所有 Handler 的统一保险的成品形态；`supportsContext` 例外透传不吞（它抛会把观测整个弄死）。

```bash
curl -s "http://localhost:$PORT/test162/gov/exception-matrix"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"badHandlerThrown":"IllegalStateException：审计存储连接失败","swallowThrown":"无","swallowedCount":1,"filterThrown":"IllegalStateException：脱敏过滤器配置错误","handlerOnStart":1,"handlerOnStop":0,"verdict":"自吞异常是平台纪律不是框架承诺——回调体自吞+计数，让观测故障只降级为少一条观测；Filter 一抛 span 不闭合，指标与 trace 整条丢"}
```

判读要点：

1. **`badHandlerThrown` 带着异常类名与消息**——异常从观测层原样传到业务层（本端点里那层演示性 try-catch，本身就是"会被打挂"的直接证据：没有它这条 HTTP 请求当场 500）；
2. **`swallowedCount=1` 且 `swallowThrown="无"`**——同一颗坏 Handler 套上自吞包装后业务无感：`selfSwallow` 包装器就是 §2.12"自吞异常这层保险要自己写"的成品形态——每个回调 try-catch 兜住 + 故障计数，观测故障只降级为"少一条观测"；
3. **`handlerOnStart=1`、`handlerOnStop=0`**——Filter 在 stop() 中段一抛，排在后面的全部加工与全体 onStop 不再执行：span 不闭合，这条观测的指标与 trace 整条丢。比"Handler 抛"更重（§2.12 矩阵的波及面列：全链最重）——所以脱敏/加工类 Filter 的异常纪律要比 Handler 更严一格；
4. **三块实验各起独立裸 Registry**——机制实验不污染容器总线（容器里的治理 Bean 们完全不受这三个实验影响），这正是 §2.12 的"/tmp 实测"方法论在 HTTP 出口上的复现。

❓ **一问自查**：六个场景分别落在四组件的哪个扩展点上？为什么场景一的 `env=prod` 与场景二的脱敏产物在 onStart 行都"看不到"？（判据：场景一 → Convention 换装（§2.3，标签视角）+ `management.observations.key-values` 全局标签通道（§2.3 配置表）；场景二 → Filter 停前加工 + Handler 只读终值（§2.2 设计要点 3）；场景三 → `management.observations.enable` 源头掐流（§2.3 配置表，§2.10 总结表"降噪方"）；场景四 → supportsContext 认领 + 广播互不干扰（§2.5/§2.6）；场景五 → 名单快照（§2.11 坑①）+ ObservationConfig 手工注册（§2.3 规格表）；场景六 → 异常矩阵 + 自吞纪律（§2.12）。两者"看不到"同源：公共标签通道与脱敏 Filter 都只在 stop() 中段跑一次（§2.11 坑③），onStart 视角天然二者皆无——时序是结构事实，不是实现细节。）

## 2.9 适用场景与不适用场景

**✅ 适用场景**：

- 动手自定义之前先定位组件——改标签找 Convention、拿数据找 Handler、改内容找 Filter、砍流量找 Predicate，职责不混；
- 验证多 Handler 并存互不干扰——广播机制下 `ObservationTextPublisher` 与自定义 Handler 同时消费同一事件流（2.6 实测）；
- 零侵入扩展观测能力——`@Bean` 即自动挂 Registry，框架埋点零改动，这是开闭原则在观测层的形态；
- 写自定义 Convention 前校准姿势——继承 `Default*Convention` 只覆写关心的方法，低/高基数方法分开实现；
- WebFlux 工程的观测方案评审——识别"手玩 scope / ThreadLocal 传上下文"类反模式。

**❌ 不适用场景**：

- 想在 Handler 里改 span 名/标签——KeyValues 到 Handler 时已定型，那是 Convention 的职责；
- 想在 Handler 里做脱敏——文本类 Handler 在 Filter 加工前已拿到原始内容，脱敏必须在 Filter（stop 前最后一道）；
- 在 Reactor 链上手动 openScope 传业务上下文——ThreadLocal 跨线程必断，走 Reactor Context + Hooks；
- 用 Handler 内 AtomicLong 做生产计数——多实例各自为政，指标必须走 MeterRegistry（07 关）；
- 给单个观测点配"全局唯一 Handler"——Registry 是广播语义，过滤靠 supportsContext 而非独占注册。

## 2.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| ObservationRegistry | 全局唯一事件总线：持有 Handler/Filter/Convention，生产者只依赖它 |
| ObservationHandler | 消费方：supportsContext 类型化认领，onStop 是信息最全的主战场 |
| ObservationConvention | 命名与打标方：决定 span 名与 KeyValues，继承 Default* 增量覆写 |
| ObservationFilter | 收尾加工方：stop 前最后改 Context，一次加工处处可见 |
| ObservationPredicate | 降噪方：观测产生处直接掐掉（07 关基数防线第一层） |
| 广播机制 | 事件广播给所有 Handler，各自 supportsContext 判断认领，互不干扰 |
| 自动装配 | Boot 收集容器里所有 Handler/Filter/GlobalConvention Bean 挂进 Registry，@Bean 即生效 |
| 生产者不认识消费者 | 埋点只管发事件，消费方式可插拔——一行埋点不改换消费端 |

**合上书自测**（卡住再回对应小节，规格细节优先自查）：

1. 改标签、拿数据、改内容、掐流量——分别该找哪个组件？（§2.1）
2. Registry 手工注册的四个 `observationXxx(...)` 方法各挂什么？为什么全局 Convention 的参数类型是 `GlobalObservationConvention`？（§2.3 规格表）
3. Boot 自动装配比手工注册多收集哪类 Bean？它对应总结表里的哪个角色？（§2.3）
4. `management.observations.key-values` 与 `management.observations.enable` 各管什么？哪个是"加标签"、哪个是"掐观测"？（§2.3）
5. 脱敏为什么必须放 Filter 而不能放 Handler？用时序回答。（§2.2）

## 2.11 新手第一坑：三个"代码看着对、行为不按直觉走"的语义

> 从本节起是给架构师的深水区增补（§2.11~2.13）——前九节是通关主线，§2.10 自测达标即可进下一关。三坑每条结论都标了实证来源："sources" = 本地 micrometer-observation 1.17.0 的 sources jar；"/tmp 实测" = 本机 JDK 21 + 同版本 jar 的最小程序复现（classpath 只需 micrometer-observation + micrometer-commons 两个 jar）。

**坑① Handler 挂晚了：名单在"创建那一刻"就快照定型。** 现象是 Handler 代码没毛病、`@Bean` 也生效了，某些观测却一次回调都收不到——连 onStop 都没有。机制（sources 实证）：`SimpleObservation` 在**构造器**里就把"本观测的 Handler 名单"从 Registry 抄成一份**快照**（snapshot：那一刻拍下的名单，此后 Registry 再进新 Handler 与它无关）——`getHandlersFromConfig` 只在创建时执行一次。/tmp 实测：`createNotStarted` 之后、`start` 之前才注册的 Handler，start+stop 走完**回调 0 次**；创建前注册的对照组，两次回调都在。类比：点名册在**开工那一刻打印**——名单印完才入职的人，这一单赶不上，下一单（下一个新观测创建）才有他。高发形态不在请求期（Boot 的 `@Bean` 在容器启动期就挂好了），而在**顺序敏感的代码里**：测试先 `observe` 再 `observationHandler`、`@Lazy`/条件装配让 Handler 迟到、启动期埋点（ApplicationRunner 里的观测早于 Handler Bean 初始化）。连带纪律：快照那一刻的 Context **还没 start**——类型已定（领域 Context 在 builder 里就建好了），但 Convention 的标签要等 `start()` 才注入（sources）。所以 `supportsContext` **只能按类型认领**；按标签认领会全部落空。

**坑② 同名标签互相覆盖：一张 Map、谁后写谁说了算，外加一次"出厂重放"。** 标签存储是 `ConcurrentHashMap<String, KeyValue>`（sources：`Observation.Context` 内部以标签名为 key）——同名标签直接覆盖，不报错、不并存。写入时间线（sources 逐行核对 + /tmp 实测）：

| 阶段 | 谁在写 | 同名冲突结果 |
|---|---|---|
| 创建之后、start 之前 | 业务代码 `lowCardinalityKeyValue(...)` | 首写 |
| `start()` | Convention 低/高基数标签 | **覆盖业务同名值** |
| onStart | Handler（注册正序） | 可以再覆盖 |
| `stop()` 开头 | Convention **重放**一遍 | **把 Handler onStart 的改动盖回去** |
| `stop()` 中段 | Filter 链（注册正序） | 可以再覆盖 |
| `stop()` 末段 | onStop（注册**逆序**） | 只读终值 |

两个反直觉点：① Handler 在 onStart 改了 Convention 的同名标签，onStop 时读到的是**旧值**——不是谁偷改，是 `stop()` 出厂前**按模板重放一遍 Convention**（sources：stop() 开头重复执行标签注入与语境名覆盖）；② 标签永不重复（/tmp 实测同名 key 恒为 1 个），覆盖**静默发生**——排查只能靠读源码/做实验，异常不会帮你。工程结论：想改标签走 Convention 覆写（04 关姿势）；Handler 对标签**只读不写**——写了会在 stop() 被重放盖掉，白改还留一个排查坑。

**坑③ Filter 不是"进出双向闸"：单程、正序、只跑一次。** 按 Servlet Filter 的直觉（进去 A→B、出来 B→A 各跑一次）排序会全错。机制（sources + /tmp 实测）：Filter 只在 `stop()` 中段跑**一次**，顺序 = **注册顺序**（F1 → F2）；Handler 才是**栈式**（stack：先进后出）——onStart 注册正序、onStop 注册逆序（sources 注释原话：1,2,3 开、3,2,1 关）。/tmp 实测完整顺序：`[hnd:start] [F1] [F2] [hnd:stop]`。类比：Handler 像电梯——进楼 A 先上、下楼 A 最后出；Filter 像机场安检的串行工位——行李从第一台 X 光机走到最后一台，**只走一遍**。还有一个隐藏语义（/tmp 实测）：Filter 可以返回**新的 Context 实例**——此时 onStop 收到的是新实例，但 `observation.getContext()` 返回的仍是**旧实例**（两条读取路径从此看到不同对象）。所以 Filter 正道 = **原地改 + 返回同一实例**（04 关 `toolAuditFilter` 的写法）；换新实例只用于整体替换载荷。

> **一问自查**：Handler 在 onStart 把 Convention 提供的某个标签改成了自己想要的样子，onStop 时还能读到改后的值吗？（不能——`stop()` 开头 Convention 重放会盖回去，坑②时间线；想改标签请去 Convention。）

## 2.12 深水：一次观测的四组件全链时序与异常矩阵

先看谁先谁后——四个扩展点在同一观测上的完整时序（sources + /tmp 实测合成）：

```mermaid
sequenceDiagram
    participant B as 业务代码/框架埋点
    participant O as Observation
    participant CV as Convention(唯一获选)
    participant F as Filter链(注册正序)
    participant H as Handler栈(名单快照)

    B->>O: createNotStarted(名, registry)
    Note over O,H: 创建期定型：supportsContext 快照 Handler 名单<br/>Convention 按注册序取第一个支持的
    O->>CV: start()：低/高基数标签注入（覆盖业务同名）
    O->>H: onStart（注册正序）
    O->>O: openScope 入栈（业务逻辑在 scope 内执行）
    Note over O: 业务异常时先 error() 再 stop（onError 先于 onStop，01 关）
    O->>CV: stop()：Convention 标签重放 + 语境名覆盖
    O->>F: map() × N（注册正序，全程仅此一次）
    O->>H: onStop（注册逆序，拿到 Filter 加工后的终值）
```

再看异常矩阵——每个环节出事时，裸 Registry（`ObservationRegistry.create()` 的原生实现，Boot 装配的 Registry 用的也是同一套 SimpleObservation 机制）的真实行为：

| 出事环节 | 裸 Registry 行为（1.17.0 sources + /tmp 实测） | 波及面 |
|---|---|---|
| supportsContext 抛 | 创建期直接**上抛**（异常原样传给调用方），观测根本没出生 | 业务拿到异常 |
| Convention 取名/取标签抛 | start()/stop() 直接上抛 | 业务炸 |
| Handler.onStart 抛 | 上抛 start()；**排他**——排在后面的 Handler 本次 onStart 全部不再执行（实测：h1 抛，h2 的 onStart 0 次） | 业务炸 + 其他 Handler 缺回调 |
| Handler.onStop 抛 | 上抛 stop()；逆序中先跑的（**后注册的**）抛出后，其余 Handler 的 onStop 不再执行（实测） | 同上，指标与 trace 双丢 |
| Handler.onError 抛 | error() 调用处上抛（与其他回调同一套 notify 实现，零 catch——sources） | 业务本就异常，雪上加霜 |
| Filter.map 抛 | stop() 中段上抛；**后面所有 Filter 与全体 onStop 不再执行**——span 不闭合，这条 trace/指标整条丢 | 全链最重 |
| 业务自身异常 | 与观测无关：error() 先行，onStop 照常走完（01 关生命周期） | 无 |

一句话总结：**1.17.0 的裸 Registry 对回调异常零兜底**——notify 系列方法没有一处 try-catch（sources），实测异常直接打到业务代码。"观测永远不伤业务"不是框架送的承诺，是**你自己 try-catch 兑现的纪律**：Handler/Filter 体内自吞异常 + 错误计数日志，让观测故障只降级为"少一条观测"，而不是把请求打挂。顺带校准一个流传说法：有的资料讲"Registry 会吞 Handler 异常、观测 bug 静默失效"——裸 1.17.0 实测口径相反（当场打挂请求）。无论按哪种口径，10 关"观测代码必须配测试"的结论都成立 → [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传 §10.1]；本篇补的是：**自吞异常这层保险要自己写**。

> **一问自查**：为什么"Filter 里抛异常"比"Handler 里抛异常"后果更重？（Filter 卡在 stop() 中段——它一抛，onStop 整体不执行，span 不闭合，这条观测的指标与 trace 全丢；Handler 抛只丢自己之后的回调。）

## 2.13 分工地图：本篇与 01/03/04/07 各管一段

| 要深挖 | 正本 | 分工边界 |
|---|---|---|
| 生命周期细节（start/error/stop、scope、孤儿 span、采样决策） | [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.4/§1.11-1.14 | 01 管"一次观测的一生"；本篇管四组件**在协作时的语义**（快照/重放/顺序/异常） |
| Handler 完整实战（事件收集器、自造领域 Context） | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流] | 03 给成品代码；本篇给"Handler 什么时候收不到回调、怎么不被覆盖"的机制 |
| Convention/Filter 完整实战与选型决策地图 | [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏] | 04 给成品与选型；本篇给底层的覆盖/重放/顺序语义 |
| 指标出口、SLO、基数熔断机制 | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5 | 本篇异常矩阵管"怎么不把请求打挂"；治理机制正本在 07 |

**下一篇**：[教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流]——正式把各阶段输出收集成结构化事件流。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §2.8 企业级应用场景（15 行行业速查总表〔云平台 Agent 网关团队/支付机构对账审计/医疗影像辅助诊断/车联网车队运营/零售供应链中台/工业互联网设备云/政务数据共享交换/汽车智能座舱语音/传媒内容风控/酒店预订联盟/半导体 MES 网关/航空里程兑换/电力交易辅助决策/全行业平台底座选型评审/全行业自定义扩展前置评审——行业+落点组合与 00/01 关场景节零重复，视角 = 平台团队观测治理：多业务线共用底座/金融审计红线/医疗合规掐流〕+ 6 场景 × test162 单 Boot 工程一次冷启 6 条 curl 全 HTTP：①云平台产线标签换装——PlatformToolConvention 继承 DefaultToolCallingObservationConvention 只覆写 protected toolDefinitionName（gw: 前缀），换装走 ToolCallingManager.setObservationConvention（与官方自动装配同机制，sources 实证 ToolCallingAutoConfiguration 收集 ToolCallingObservationConvention Bean 后调同一 setter；Builder 无 convention 槽位 javap 实证），机器证据 = role 仍是 tool:lookupOrder（执行身份）而标签变 gw:lookupOrder（观察视角）+ management.observations.key-values 的 env=prod 只在 stop 行出现（Boot sources 实证 PropertiesObservationFilterPredicate 实现 ObservationFilter.map 在 stop 中段落值——全局标签通道走 Filter 通道）；②支付对账审计——脱敏收口自建 ObservationFilter（stop 中段 put 脱敏产物、原地改+返回同一实例守 §2.11 坑③正道），审计 Handler onStart 行 maskedReady=false / onStop 行读到 PAY-****19位 终值——"Filter 停前加工、Handler 只读终值"（§2.2 设计要点 3）的机器证据，原文截断如实保留"原文一直在字段上"的反模式警示；③医疗影像合规掐流——management.observations.enable 纯配置按观测名源头掐掉（micrometer sources 实证 createNotStarted 内 isObservationEnabled 不过即返回 NOOP 单例，回调 0 次），phiIsNoop=true / 账本零痕迹 / 对照组 start+stop 两行俱全，带点键名方括号绑定规则（'[platform.phi.capture]': false）；④车联网多业务线认领——账本（认领一切）+甲（只认 ChatModelObservationContext，2 行）+乙（只认 ToolCallingObservationContext，1 行）三 Handler 并存广播互不干扰；⑤零售启动期自检事故反查——裸 Registry 快照时序对照（创建后挂 Handler 回调 0 次 / 创建前挂对照组 2 次全收，§2.11 坑①机器版）+ ObservationConfig 手工注册入口（§2.3 规格表落地）；⑥工业互联网自吞异常纪律——异常矩阵机器版三块实验（坏 Handler 上抛带异常类名到业务层 / 同一颗坏 Handler 套自吞包装 swallowedCount=1 业务无感 / Filter 中段抛 handlerOnStop=0 span 不闭合），三块各起 ObservationRegistry.create() 独立小总线不污染容器）；本节新增 1 张时序图（场景一+二合流的标签/脱敏落值时序——start 注入 vs stop 中段 Filter 通道）；全部零真实 LLM——FakeChatModel 剧本桩（只覆写 call(Prompt) 唯一 abstract〔javap 实证〕+ getOptions() 返回 DefaultToolCallingChatOptions，新增带参剧本件 toolCall(name, record) 走 record+Jackson 序列化线格式），输出实跑取证：最终态两次冷启动（52984/52997）+ 同进程重跑 6 条 curl 逐字节一致（此前 3 次冷启动 52865/52896/52925 亦全一致），18 个代码块（pom/yaml/启动类/10 公共件+5 场景控制器）与 /tmp/test162 盘上文件程序化逐字节 diff 全 MATCH，输出块与 curl 实存原文逐字节一致；标签拼接排序抗 ConcurrentHashMap 迭代序漂移（坑②复用），缓冲全走快照差值抗请求顺序；铁律 0 javap 补证：Observation.Context.put/get(Object,T)、getLowCardinalityKeyValues()、ObservationFilter.map(Context)、ObservationPredicate extends BiPredicate、ObservationRegistry.create()/observationConfig() 四注册方法、ToolCallingObservationContext 无 setToolCallArguments 仅 Builder 注入且缺省 "{}"、GlobalObservationConvention 不被 ToolCallingObservationConvention 继承（Boot 全局收集收不到它）——均先 javap 后入文；原 §2.8-2.12 顺移 §2.9-2.13（篇内自引 3 处同步：§2.9 总结表×1、§2.10~2.12 range×1、§2.9 自测×1；全库对本篇 §2.1x 引用逐处读语境后同步 5 个他篇 9 处：03 篇 §2.10×2〔深水区口径/坑③〕、04 篇 §2.10×1〔实证口径〕、05 篇 §2.10×1〔实证口径〕、10 篇 §2.11×2〔异常矩阵，首部口径块+尾部口径校准〕、12 篇 §2.10-2.12 知识地图 range 锚×1 + §2.11 异常矩阵×1 + 同上 §2.10 坑①×1〔自检 12 问表——快照扫描补抓，master 预研仅列其一行〕）；结构自检 + mermaid audit/parse 见本批检查记录）
