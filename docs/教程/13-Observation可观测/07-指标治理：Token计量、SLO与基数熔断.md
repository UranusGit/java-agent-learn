# 指标治理：Token 计量、SLO 与基数熔断（零安装版）

> **定位**：console、事件流、trace 都是"单次视角"。这一关补上"聚合视角"：用 Micrometer 把观测转成指标——**Token 成本计量**、工具耗时分桶（SLO）、以及工业系统必备的**基数熔断**（防一个标签打爆指标系统）。**本系列以学会知识点为第一目的，不装 Prometheus/Grafana**——全部指标用 Actuator 自带的 `/actuator/metrics` 端点直接看：知识点（MeterRegistry/Timer/基数纪律）一个不少，后端只是替换项，将来接 Prometheus 只需加一个依赖。
>
> **前置阅读**：[教程 13-Observation可观测/01-读懂输出：span树与观测生命周期 §1.3]（低高基数）、[教程 11-企业级架构主干/08-成本治理与Token计量]。


## 7.1 关键认知：指标的本体是 MeterRegistry，不是 Prometheus

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    H["你的 Handler<br/>meters.counter(...)"] --> M["MeterRegistry<br/>(指标本体：注册/聚合)"]
    M --> A["/actuator/metrics<br/>(本系列用：HTTP直查，零安装)"]
    M -.将来生产.-> P["Prometheus<br/>(加 micrometer-registry-prometheus<br/>+ /actuator/prometheus)"]
    M -.-> O["OTel/Datadog/..."]
```

Micrometer 是"指标的 SLF4J"：业务代码只面对 `MeterRegistry` 接口，导出后端（Prometheus/OTel/云厂商）是可插拔实现。**所以本关写的一切代码，将来接 Prometheus 时一行都不用改**——这正是先学本体、后装后端的正确顺序。

## 7.2 你已经免费拥有的：ChatModelMeterObservationHandler

javap 实证：`org.springframework.ai.chat.observation.ChatModelMeterObservationHandler` 构造器接 `MeterRegistry`，在 `onStop` 里把 ChatResponse 的 usage/耗时转成 Micrometer 指标。只要 actuator 依赖在（demo01 已在 pom 直接引入 `spring-boot-starter-actuator`），它就自动装配——**不用写一行代码**，`/actuator/metrics` 里即可查到 LLM 相关指标（按 `gen_ai.*` 低基数标签分维度）。

**内置指标名规格**（查 `/actuator/metrics/<名>` 时按此对号——名字常量类 `org.springframework.ai.observation.conventions.AiObservationMetricNames`，javap 实证）：

| 指标名 | 类型 | 标签 | 语义 |
|--------|------|------|------|
| `gen_ai.client.token.usage` | Counter（框架以 Counter 注册——无分布语义，要看 P95 需自建 DistributionSummary） | `gen_ai.token.type=input/output/total` | Token 用量——§7.3 成本台账的数据源 |
| `gen_ai.client.operation` | Timer（Boot 4.1 以观测名为指标名自动转表——另有 `.active` 活动任务 meter） | `gen_ai.system`、`gen_ai.operation.name` 等 | 模型调用耗时——P95 延迟 SLO 的数据源。注意 `gen_ai.client.operation.duration` 在 2.0.0 **无注册方**（常量残留，实测 `/actuator/metrics/gen_ai.client.operation.duration` 返回 404） |

查法与预期：`curl /actuator/metrics/gen_ai.client.token.usage` 返回 `{"name":"gen_ai.client.token.usage","measurements":[{"statistic":"COUNT","value":<累计 token 数>},…],"availableTags":[…]}`——`availableTags` 实测共五组：`gen_ai.token.type`（values 实测顺序 ["output","input","total"]）之外还有 `gen_ai.operation.name=chat`、`gen_ai.system`（供应商）、`gen_ai.request.model`/`gen_ai.response.model`（未带档位时值为 "none"）；字段名 `gen_ai.token.type` 就是 §7.3 按维度拆分的依据。

**§7.2 内置已有、§7.3 为何还自写 `agent.token.cost`**：内置指标的维度是**模型/供应商**（回答"哪个模型烧了多少 token"）；自写指标的维度是**业务归因**（回答"哪个租户/机器人/会话烧了多少钱"）——同一个 usage 数字，两种打标两个消费者，§7.8 决策表按归因需求选。

```yaml
# application-demo01.yaml（业务配置统一进 demo01 profile 文件）
management:
  endpoints:
    web:
      exposure:
        include: health,metrics    # Actuator 自带，无需任何新依赖
```

## 7.3 自己动手：Token 成本归因计数器

内置指标给"耗时分布"，成本归因（每天烧多少 token、按类型分摊）要自己写一个 Handler——这次用 Micrometer 计数器而非内存 AtomicLong（02 关埋的坑：进程内计数多实例各自为政，指标必须走 MeterRegistry 才是"一处注册处处可查"）：

```java
// src/main/java/demo/demo01/obs/TokenCostHandler.java（完整文件）
package demo.demo01.obs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TokenCostHandler implements ObservationHandler<ChatModelObservationContext> {

    @Autowired
    private MeterRegistry meters;   // ★ demo01 习惯：字段注入

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatModelObservationContext;
    }

    @Override
    public void onStop(ChatModelObservationContext ctx) {
        if (ctx.getResponse() == null || ctx.getResponse().getMetadata() == null
                || ctx.getResponse().getMetadata().getUsage() == null) {
            return;   // 出错/流式中断时 usage 可能缺失，观测代码不许崩
        }
        var usage = ctx.getResponse().getMetadata().getUsage();
        // 逐字段判空（对齐框架 ModelUsageMetricsGenerator 的写法）——getPromptTokens()/getCompletionTokens()
        // 均可为 null，increment(null) 拆箱即 NPE；上面的三层外层判空挡不住字段级缺失
        if (usage.getPromptTokens() != null) {
            meters.counter("agent.token.cost", "type", "prompt").increment(usage.getPromptTokens());
        }
        if (usage.getCompletionTokens() != null) {
            meters.counter("agent.token.cost", "type", "completion").increment(usage.getCompletionTokens());
        }
    }
}
```

规格卡：`MeterRegistry.counter` 与 `Counter`（javap 实证，micrometer-core 1.17.0）——这张表回答"`counter(...)` 有几种配标签的方式、increment 累加的是什么"：

| 方法 | 签名 | 返回值 | 说明 |
|---|---|---|---|
| counter | `counter(String name, String... tags)` | `Counter` | 键值对平铺（本关 `"type","prompt"` 形态）；同名同标签组合复用同一 Meter，不会重复注册 |
| counter | `counter(String name, Iterable<Tag> tags)` | `Counter` | 标签多时用 `Tag.of(k, v)` 列表形态 |
| increment | `increment()` | void | 计数 +1 |
| increment | `increment(double v)` | void | 累加任意量——token 数、字节数这类"非次数"的量都用它 |
| count | `count()` | double | 读当前累计值 |

取数侧 `Usage`（javap 实证，spring-ai-model 2.0.0）：`getPromptTokens()` / `getCompletionTokens()` 均返回 `Integer`（**可 null**——上面代码先判空正是为此）；另有 `getTotalTokens()` 与缓存命中专用 `getCacheReadInputTokens()` / `getCacheWriteInputTokens()`（返回 `Long`）。

要点：`type=prompt/completion` 是**低基数**标签（两种取值）；按班次归因时用 04 关的 `shift`（3 值可枚举）也安全——**但绝不能把完整时间戳/设备编号当标签**，引出 7.5。

## 7.4 SLO 分桶：给工具耗时定达标线

新增两个文件：`ToolLatencyHandler`（记耗时）与 `ObsGovernanceConfig`（Timer + 两级熔断）。

```java
// src/main/java/demo/demo01/obs/ToolLatencyHandler.java（完整文件）
package demo.demo01.obs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class ToolLatencyHandler implements ObservationHandler<ToolCallingObservationContext> {

    /** Context 无 getDuration()（铁律）：onStart 放计时起点，onStop 取出差值 */
    private static final String START_NANOS = ToolLatencyHandler.class.getName() + ".startNanos";

    @Autowired
    private MeterRegistry meters;

    private Timer toolTimer;

    /** @Autowired 字段注入后初始化 Timer（@Bean 方式注册 Handler 时可省此步） */
    @jakarta.annotation.PostConstruct
    void initTimer() {
        this.toolTimer = Timer.builder("agent.tool.latency")
                .publishPercentileHistogram()                       // 发布直方图桶，可算分位数
                .serviceLevelObjectives(Duration.ofMillis(500),
                                        Duration.ofSeconds(2))      // 巡检工具 2s 达标线
                .register(meters);
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStart(ToolCallingObservationContext context) {
        context.put(START_NANOS, System.nanoTime());
    }

    @Override
    public void onStop(ToolCallingObservationContext context) {
        Long start = context.get(START_NANOS);
        if (start != null) {
            toolTimer.record(Duration.ofNanos(System.nanoTime() - start));
        }
    }
}
```

规格卡：`Timer.Builder` 方法面（javap 实证，micrometer-core 1.17.0）——这张表回答"SLO 计时器这条 builder 链的每环各发布了什么、register 为什么只能跑一回"：

| 方法 | 签名 | 说明 |
|---|---|---|
| publishPercentileHistogram | `publishPercentileHistogram()` | 发布直方图桶，`/actuator/metrics` 里才能看到分桶计数（可算近似分位数）；另有 `publishPercentileHistogram(Boolean)` 显式开关形态 |
| serviceLevelObjectives | `serviceLevelObjectives(Duration... slos)` | 按 SLO 阈值插桶（本关 0.5s / 2s 两档），"达标线内/外"计数一眼可查 |
| minimumExpectedValue / maximumExpectedValue | `(Duration)` | 直方图统计范围的预期两端，影响桶精度 |
| tag | `tag(String k, String v)` | 建 Timer 时预置低基数标签（还有 `tags` 批量形态） |
| register | `register(MeterRegistry)` | 完成注册——同名+同标签组合**幂等复用**同一 Meter（不抛错）；同名但**标签集不同**才抛错（内存 Registry 当场 IllegalArgumentException，Prometheus 等后端报 meter 冲突），所以放 `@PostConstruct` 只执行一回 |

记录与读取侧（javap 实证）：`record(Duration)`（本关用法）、`record(long, TimeUnit)`、`record(Runnable)` / `record(Supplier<T>)`（包住一段代码自动计时）、`recordCallable(Callable)`（可抛异常版）；读取用 `count()` / `totalTime(TimeUnit)`。

（`getCurrentTime` 这类快工具天然落在 `le=0.5` 桶内——时间工具成了天然的"对照组"。）

SLO 的意义不在看数字，在**把质量要求变成可告警的契约**：P99 超 2s → 告警；达标率 < 95% → 触发排查。这一步在本系列用 `/actuator/metrics` 肉眼验证即可，生产配 Grafana 告警规则——同样的指标，不同的展示端。

> 告警契约签了之后，"拉响时怎么办"？→ [教程 18-调优实战与方法论/01-AI事件响应工程 §5]——AI 特有告警源、指标底座与防疲劳分层，事件分级 P0-P3。

## 7.5 基数熔断：工业系统的保险丝

反例：新手把设备号放进指标标签——1 万台设备 × N 类工具 = 指标系统（无论 Prometheus 还是别的）被高基数标签打爆。防线有两层，同放 `ObsGovernanceConfig`：

```java
// src/main/java/demo/demo01/obs/ObsGovernanceConfig.java（完整文件）
package demo.demo01.obs;

import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ObsGovernanceConfig {

    /** 第一层：观测产生处就掐掉（省 CPU）——Boot 自动收集所有 ObservationPredicate Bean */
    @Bean
    public ObservationPredicate noiseFilter() {
        return (name, context) -> !name.startsWith("spring.security");   // 噪声观测不进管线
    }

    /** 第二层之一：同名指标 tag 组合数超限 → 之后的新组合一律拒绝（基数天花板） */
    @Bean
    public MeterFilter cardinalityCeiling() {
        return MeterFilter.maximumAllowableTags("agent.token.cost", "type", 5, MeterFilter.deny());
    }

    /** 第二层之二：任何想带 device.id 进指标的 meter 一律 deny（编号是高基数禁区） */
    @Bean
    public MeterFilter denyDeviceIdTag() {
        return MeterFilter.deny(id -> id.getTag("device.id") != null);
    }
}
```

规格卡：`MeterFilter` 与 `ObservationPredicate`（javap 实证，micrometer-core 1.17.0 / micrometer-observation 1.17.0）——这张表回答"两层保险丝各自的入参形态与挂载方式"：

| 方法 | 签名 | 说明 |
|---|---|---|
| maximumAllowableTags | `maximumAllowableTags(String meterNamePrefix, String tagKey, int maximumTagValues, MeterFilter onMaxReached)` | 同名指标下某标签取值数超上限后，新组合交给第 4 参处置——传 `deny()` 拒掉、传 `allow()` 放行（放行 = 只告警不拦截） |
| deny | `deny()` | 无条件拒绝的现成过滤器，作 `onMaxReached` 用 |
| deny | `deny(Predicate<Meter.Id> p)` | 条件拒绝——本关 `id.getTag("device.id") != null` 即"见高基数标签就掐" |
| ObservationPredicate | `test(String name, Observation.Context context)` | 函数式接口（继承 `BiPredicate<String, Context>`），返回 false = 该观测从源头不产生；Boot 自动收集所有 `ObservationPredicate` Bean |

两层分工：**Predicate 掐源头（编码规约挡不住所有手滑）**，**MeterFilter 兜登记（基数爆炸的最后防线）**。工业系统两级都要。

## 7.6 观测数据的四条出口（全系列管线终局图）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    R["ObservationRegistry"] --> C["Console<br/>(00关 TextPublisher)"]
    R --> E["事件流/前端<br/>(03/05关 Collector→SSE)"]
    R --> T["Trace<br/>(06关 traceId/Zipkin)"]
    R --> M["指标<br/>(本关 MeterRegistry)"]
    M --> A["/actuator/metrics<br/>本系列：HTTP直查零安装"]
    M -.生产再装.-> P["Prometheus+Grafana"]
```

四条出口各司其职：console 看单次、事件流看实时过程、trace 查因果、指标做治理——同一套 Handler 机制上的四种投影。

## 7.7 Postman 测试（零安装，全部走 /actuator/metrics）

| 用例 | 操作 | 现象 |
|---|---|---|
| 指标清单 | `GET http://localhost:8081/actuator/metrics` | names 列表含 `agent.token.cost`、`agent.tool.latency` 及 Spring AI 内置 chat 指标 |
| Token 增长 | 调 2 次 `/demo01/chat`（一次带工具一次闲聊），再查 `GET /actuator/metrics/agent.token.cost` | `measurements` 里 **COUNT 单项**明显增长（Counter 在 actuator 只回 COUNT 一项）；`availableTags` 有 `type: prompt/completion` |
| 分维度查 | `GET /actuator/metrics/agent.token.cost?tag=type:prompt` | 只返回 prompt 侧 token 累计——成本归因成立 |
| SLO 桶 | 多调几次后查 `GET /actuator/metrics/agent.tool.latency.histogram` | histogram 分桶计数挂在这支独立 meter 上（`le` 标签 0.5/2，实测直查）；Timer 本体只有 COUNT/TOTAL_TIME/MAX——`?tag=le:0.5` 打在 Timer 本体上返回 404 |
| 熔断演练 | 临时写 `meters.counter("test.cardinality","tool.timestamp","2026-08-24 14:03:22")` 调一次 | `/actuator/metrics` 里**没有** `test.cardinality`——deny 生效且不抛错 |
| 噪声观测验证 | `GET /actuator/health` | 事件流/SSE 里不出现 security 类噪声观测 |

## 7.8 什么时候自定义指标——决策表

| 需求 | 方案 |
|---|---|
| LLM 耗时/基础 token | 不写代码，内置 `ChatModelMeterObservationHandler` + `/actuator/metrics` 直查 |
| 成本归因到业务维度（类型/产线） | 自定义 Handler + 低基数标签计数器（7.3） |
| 延迟达标率 | Timer + SLO buckets（7.4） |
| 防基数爆炸 | Predicate + MeterFilter 双层（7.5） |

**将来接 Prometheus 只差两步**（记住即可，本系列不做）：pom 加 `micrometer-registry-prometheus`，`management.endpoints.web.exposure.include` 加 `prometheus`——业务代码零改动，这就是先学本体的红利。

## 7.9 本关沉淀

- 指标本体是 `MeterRegistry`，`/actuator/metrics` 是零安装的查看端，Prometheus 只是可插拔后端；
- 成本归因标签只允许可枚举值，`deviceId` 类编号是高基数禁区；
- Predicate 掐源头 + MeterFilter 兜登记 = 两级基数保险丝；
- 四条观测出口（console/事件流/trace/指标）共用一套 Handler 机制。

**下一关**：前端要打字机效果——流式模式下观测怎么闭合？→ [教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合]

## 7.10 企业级应用场景


> **本节做什么**：§7.1-7.9 给了指标治理三件套的完整机制——MeterRegistry 本体、免费内置的 Token 指标、自写成本归因计数器、SLO 分桶、两级基数保险丝、四条出口。这些是**机制**；本节把它们装进 **Token 成本归因与 SLO 治理的行业现场**：模型网关的计费台账、电商大促的工具压测、多租户 SaaS 的成本分摊、平台运维的基数熔断演练、值班达标率的告警契约、平台工程的方案评审——六个场景同一件核心事：**让"烧了多少 token、工具快不达标没有、指标系统会不会被塞爆"从感觉变成可直查、可对账、可熔断的数**。分工说清楚：与 §7.11 的分工——那边回答"该不该自建指标、什么标签不成立"的选型判断题，本节回答"决定要治理之后，各行业怎么落"的行业现场题；与 00-06 关场景节的分工——00 关是接入**看见**、01 关是看见之后的**读懂**、02 关是读懂之上的**治理**、03 关是治理之下的**存证**、04 关是存证之侧的**合规**、05 关是合规之后的**出门**、06 关是出门之外的**贯穿**，本关是贯穿之上的**入账**——观测数据最终变成聚合指标，进账本、对契约、上保险丝。六个场景的行业+落点组合与前七关零重复。
>
> **零真实 LLM + 指标值确定性口径（本篇特化）**：六个场景的"模型行为"由剧本化桩模型扮演，**usage 数字由桩定死**（剧本件 `textWithUsage` 用 `DefaultUsage` 两参构造，prompt/completion tokens 是桩定数字，totalTokens 由构造器按和补齐）——`/actuator/metrics` 出口的 token 指标值因此**确定性可逐字对账**；SLO 分桶计数与基数熔断 deny 全是确定性逻辑。全部读数用"调用前快照 → 调用后取差值"的台账纪律（Counter 是累计语义，差值口径才可复现），**桶边界与整数值逐字对账，Timer 的 TOTAL_TIME/MAX 等非整数值写样本值 +「以实测为准」**。响应体一律 `LinkedHashMap` 固定 JSON 键序（跨冷启动键序漂移是已知坑），每个 demo 照抄即可独立运行。

### 7.10.1 场景速查总表（按行业）


| 行业/业务线 | 现场：指标治理要解决什么 | 卡点：为什么"没治理"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 模型网关·LLM 中台计费 | 每天要出"今天烧了多少 token"的台账，财务按它开账 | 答复文本里没人报 token 数，事后从日志逐条捞数不现实 | 内置 `gen_ai.client.token.usage` + 自写归因计数器双出口对账（§7.2/§7.3，场景一） |
| 电商大促·容量保障 | 大促前要摸清巡检类工具的耗时分布，定"多少比例达标" | 压测只看"没报错"，慢工具混在平均数里看不出来 | Timer + `serviceLevelObjectives` 分桶，直方图桶计数直查（§7.4，场景二） |
| 多租户 SaaS·成本分摊 | 按租户出 AI 账单，谁烧的多谁多摊 | 租户号直接进标签会把指标系统塞爆（基数无上界） | 归因维度选**档位**（低基数可枚举），租户号明细走台账（§7.3/§7.5，场景三） |
| 平台运维·指标系统预算 | 评审"谁能往指标系统里塞标签"，防一条标签打爆 TSDB | 没有保险丝，一个手滑的 device.id 标签 = 万倍时间序列 | ObservationPredicate 掐源头 + MeterFilter 兜登记演练台（§7.5，场景四） |
| 金融 AI 客服·服务等级契约 | 与业务方签了"巡检类工具达标率 ≥95%"，要能机器判读 | 达标率靠人肉拼 Excel，值班时判不出来 | 桶计数差值 → 达标率 → 契约线 PASS/ALERT 判定（§7.4 告警契约，场景五） |
| 平台工程·治理方案评审 | 新需求来了先裁"要不要写指标代码、写哪种" | 各说各话，同一个需求有人内置直查有人狂写 Handler | §7.8 决策表代码化成评审器，方案/落点/红线一次出卡（§7.8，场景六） |
| 游戏 AI 助手·算力成本核算 | 每个 NPC 对话的 token 消耗要进成本报表 | 内置指标零代码就够，写代码反而是浪费 | 不写代码：内置 Handler + `/actuator/metrics` 直查（§7.2/§7.8 决策表第一行） |
| 智能客服外包·按坐席结算 | 甲乙方按"提问 token/答复 token"分开结算 | 只记总数分不开输入输出，结算口径谈不拢 | `type=prompt/completion` 低基数分维度累计（§7.3，场景一同款机制） |
| 保险智能核保·时效承诺 | 对渠道承诺"核保工具调用 P99 ≤2s"，超时要赔 | 承诺没变成可查指标，赔不赔各执一词 | Timer 契约线（0.5s/2s 桶），超线桶计数当凭证（§7.4，场景二同款机制） |
| 医院智能随访·预算科目 | 每个随访项目各自有 AI 预算科目，要按科目归因 | 科目编码若直接进标签，新科目开一个基数涨一截 | 科目映射成可枚举档位标签再进 counter（§7.3 低基数纪律，场景三同款机制） |
| 制造 MES 智能问答·值班自动化 | 值班系统要按桶计数自动判达标，不能靠人盯曲线 | 直查对象找错（Timer 本体没有桶），值班读数恒为零 | 分桶直查 `agent.tool.latency.histogram`（`le` 标签，场景二实证的坑） |
| 法律科技·按查询计费 | 每次合同检索按 token 计费，要"非次数"的累计量 | `increment()` 只能 +1，计 token 用错方法账就错 | `increment(double v)` 累加任意量（§7.3 规格卡，场景一每笔都在用） |
| 车联网语音助手·多供应商对账 | 同一份 usage 要按供应商分开对账 | 供应商写死在代码里，换供应商标签就错 | `gen_ai.system` 标签来自观测上下文（本 demo 桩如实叫 `fake`，场景一直查可见） |
| 政务智能问数·预算红线 | 每科目设预算红线，超线自动出降档建议 | 红线没有联动读数，超支后置发现 | 档位 counter 读数 → 金额换算 → 红线布尔 + 处置建议（场景三红线判定的变体） |
| 全行业·接 Prometheus 评审 | 评审"现在要不要上 Prometheus+Grafana" | 以为不上后端就没法学指标，被安装成本吓退 | 本体先行：`MeterRegistry` + 直查出口，接后端只加依赖的两步迁移（§7.1/§7.8） |

速查表的读法：**卡点列**是"没有指标治理"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（内置 Handler、自写计数器、Timer 分桶、两级保险丝、决策表）——没有一个落点需要本篇之外的新 API。

### 7.10.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：场景一/二/三/五走真观测总线（ChatClient + 工具循环 + 指标 Handler 三件），场景四是纯熔断演练台（Predicate 与 MeterFilter 的现场验证，不走 LLM 链路），场景六是纯逻辑评审器——一个 Boot 应用一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演，usage 数字桩定，指标值逐字可对账。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test167`、启动类 `ApplicationTest167`、路由前缀 `/test167/**`、profile 名与配置文件名 `application-test167.yaml` 逐字一致；工程号本身可以换（本篇 = **test167**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 59351 (http)` 后，执行 `export PORT=59351`，下文 curl 统一用 `http://localhost:$PORT/...`（59351 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程；obs 四件 Handler 与控制器按场景在正文给出全文）：

```text
test167/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + 指标观测自动装配件
└── src/main/
    ├── java/test/test167/
    │   ├── ApplicationTest167.java                    # 启动类:挂 profile test167(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + 架在桩上的 ChatClient(挂压测探针)
    │   │   └── GovernanceConfig.java                  # 场景四认领:两级基数保险丝(Predicate 掐源头 + MeterFilter 兜登记)
    │   ├── obs/
    │   │   ├── TokenCostHandler.java                  # 场景一认领:agent.token.cost 计数器(§7.3 机器版)
    │   │   ├── TenantTierCostHandler.java             # 场景三认领:gateway.tenant.tokens 档位归因
    │   │   ├── ToolLatencyHandler.java                # 场景二/五共用:agent.tool.latency Timer(§7.4 机器版)
    │   │   └── RehearsalWatchHandler.java             # 场景四认领:观察哨(登记到达管线的演练观测名)
    │   ├── service/
    │   │   └── AgentFlowService.java                  # 公共件:发请求入口(带档位/不带档位两个姿势)
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(textWithUsage 件把 usage 桩定)
    │   ├── tool/
    │   │   └── PressureProbeTool.java                 # 公共件:受控延时探针(场景二/五的延迟源)
    │   └── controller/
    │       ├── BillingController.java                 # 场景一:网关计费台账(双出口对账)
    │       ├── CapacityController.java                # 场景二:大促压测(SLO 分桶差值读数)
    │       ├── TenantBillController.java              # 场景三:档位路由 + 账单 + 红线
    │       ├── FuseLabController.java                 # 场景四:基数熔断演练台
    │       ├── SlaAlertController.java                # 场景五:达标率契约判定
    │       └── ReviewController.java                  # 场景六:决策表评审器
    └── resources/
        └── application-test167.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；**指标观测自动装配件是本工程的关键一着**——`ChatModelMeterObservationHandler` Bean 从它来，demo01 主工程走 openai starter 连带它，零供应商依赖就单引这一件）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test167</artifactId>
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
        <!-- Actuator:双钥匙——自动装配 ObservationRegistry(Handler 们才有真总线可听)与 MeterRegistry
             (指标本体);/actuator/metrics 直查端点也随这个 starter 就位(零安装看指标的关键) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 工具循环,桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- 指标观测的自动装配模块:ChatModelMeterObservationHandler Bean 从这里来(§7.2 免费指标的正身)
             ——条件装配双闸:Class 条件 ChatModel 在 classpath(上面已给) + Bean 条件 MeterRegistry
             (actuator 已给),两闸都过它才生效;demo01 主工程走 openai starter 连带它,本工程零供应商依赖
             就单引这一件 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-chat-observation</artifactId>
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

profile 配置全文（无关自动配置全部关掉，上下文才起得来；`metrics` 端点是本篇全部直查出口的门）：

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
  endpoints:
    web:
      exposure:
        # 指标治理的 HTTP 出口:指标清单(/actuator/metrics)与单指标直查(/actuator/metrics/<名>)
        # 全走这两个端点——篇 §7.2 的查法在本工程原样可用
        include: health,metrics
```

启动类全文：

```java
// test/test167/ApplicationTest167.java —— 启动类:挂 profile test167(与配置文件名逐字自洽)
// 包根 test.test167:组件扫描覆盖 config/obs/service/stub/tool/controller 全部子包——
// 指标 Handler(obs/)与治理配置(config/)都是普通 Bean,Boot 自动收集挂进观测与指标管线。
package test.test167;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest167 {

    public static void main(String[] args) {
        // main 只做两件事:挂 profile + 启动——观测与指标的装配全交给自动配置(本篇知识点的本体),
        // 启动类里不放任何一行业务/观测代码,这是本工程与 demo01 主工程一致的纪律
        // setAdditionalProfiles:profile 名与 application-test167.yaml 逐字一致,四处自洽纪律之一
        SpringApplication app = new SpringApplication(ApplicationTest167.class);
        app.setAdditionalProfiles("test167");
        app.run(args);
    }
}
```

桩模型全文（13 夹 00-06 关同款的剧本桩 + 本篇特化的**带用量剧本件**）：

```java
// test/test167/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 队列剧本制(13 夹 00-06 关同款):控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// 本篇(指标治理)在剧本件里加了带用量(textWithUsage)的一种:Usage 数字由桩定死——
// /actuator/metrics 出口的 token 指标值因此确定性可逐字对账(篇内口径:Token 数可桩定)。
// getOptions() 返回 DefaultToolCallingChatOptions 是成败关键:不覆写时 per-call 的工具池被静默丢弃,
// 工具循环(ToolCallingAdvisor)根本不会发起 @Tool 调用——压测场景就收不到 TOOL 观测了。
package test.test167.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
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

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,指标 Handler 才有数可记 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper;

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(无用量的轮次——压测/演练场景用它,token 计数器零增量);
     *  Generation(AssistantMessage) 是 ChatResponse 的最小装配——答复文本即演示业务话术 */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // metadata 留空 → usage 缺失:两个 token Handler 的判空纪律会直接跳过(观测代码不许崩)
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:带桩定用量的文字答复(计费场景用它)——DefaultUsage 两参构造(prompt/completion),
     *  totalTokens 由构造器按和补齐(javap 实证):prompt=120/completion=80 → total=200,
     *  内置指标的 total 维度因此也是桩定数字,三档(input/output/total)全部可逐字对账 */
    public ChatResponse textWithUsage(String content, int promptTokens, int completionTokens) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量挂在 metadata.usage 上:ChatModelMeterObservationHandler 的 onStop 就从这里取数
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder()
                .usage(new DefaultUsage(promptTokens, completionTokens))
                .build());
    }

    /** 剧本件③:发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式;
     *  工具轮不带 usage(metadata 留空):压测场景的 N 轮模型观测对 token 计数器零贡献 */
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

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel
     *  同构——ChatModelObservationContext 由它创建,setResponse 在 stop 前回填响应侧信息,
     *  指标 Handler(内置 + 自写)的 onStop 都从这里读 usage 与响应 */
    @Override
    public ChatResponse call(Prompt prompt) {
        // 观测上下文三要素:prompt(请求侧)/provider(标签)/response(stop 前回填)——与真模型同构的面
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参 = 显式 Convention(恒非空:OpenAiChatModel sources 同款),这里用 Default 即可——
                // per-call options 里的 model=档位会被 Default 约定读走,变成 gen_ai.request.model 标签
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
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
}
```

Agent 装配全文（桩模型 Bean + 架在桩上的 ChatClient；观测版 `ToolCallingManager` 让工具观测发进真总线，`ToolLatencyHandler` 的计时才有着落）：

```java
// test/test167/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient(挂压测探针)
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演。
// 观测版 ToolCallingManager 显式装配:工具观测(spring.ai.tool)从这里发进真总线——
// ToolLatencyHandler 的计时才有着落。探针工具单实例:Bean 装配,控制器注入同一支(计划塞进它)。
package test.test167.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test167.stub.FakeChatModel;
import test.test167.tool.PressureProbeTool;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class AgentStackConfig {

    /** Jackson 3 映射器:全工程共用一支——工具入参线格式由 record 序列化产出,不手拼 JSON 字符串(铁律);
     *  单独声明成 Bean 而非 new 在桩里,是因为桩与控制器(响应体组装)要共享同一套序列化行为,
     *  线格式与展示格式同源,排查序列化问题时只有一处要查 */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉;registry 注入让桩发出的模型观测与真模型同构 */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        return new FakeChatModel(registry, mapper);
    }

    /** 探针工具单实例:ChatClient 的工具货架与场景控制器的"塞计划"必须指向同一个对象——
     *  计划塞在没挂上货架的实例上,探针就只会走 50ms 兜底档(经典接线事故,装配成单例杜绝它) */
    @Bean
    public PressureProbeTool pressureProbeTool() {
        return new PressureProbeTool();
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿观测版 manager 执行 @Tool 并发工具观测;
     *  工具货架只挂探针一件:每轮实际调谁由剧本的 tool_calls 决定 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry, PressureProbeTool probe) {
        // 工具观测版 manager:builder 不给 registry 时工具观测发不进总线,Timer 就收不到耗时
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测从真总线走,计时 Handler 才有数可记
                .build();
        // 五参 builder:模型/registry/观察定制器们/工具循环顾问——null 占位的是 ObservationConvention 槽位
        // (显式传 null 时框架回退 Default 约定;本篇场景不玩标签换装,那是 02/04 关的课题)
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(probe))   // 工具货架:只挂探针一件,调谁由剧本 tool_calls 决定
                .build();
    }
}
```

受控延时探针工具全文（工具的真实耗时由延时计划钉死，Timer 桶归属因此确定性可判）：

```java
// test/test167/tool/PressureProbeTool.java —— 受控延时探针工具:场景二大促压测/场景五达标率演练的延迟源
// 工具的真实耗时由延时计划钉死(50ms 快档/800ms 中档/2500ms 慢档),Timer 桶归属因此确定性可判——
// "指标值确定性"的口径在工具耗时侧的落法:桶边界逐字对账,真实耗时值本身以实测为准。
package test.test167.tool;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import org.springframework.ai.tool.annotation.Tool;

public class PressureProbeTool {

    /** 延时计划(ms):控制器每次演练前 setPlan——探针按序弹出,同计划重复演练桶计数逐字可复现 */
    private final Deque<Long> sleepPlan = new ArrayDeque<>();

    /** 设延时计划:整份替换(先清再入队)——与桩剧本同一纪律,控制器管"演什么",工具管"怎么演";
     *  计划与剧本必须配套(5 个 tool_calls 对 5 个延时),少配一个探针就落 50ms 兜底档,
     *  桶计数当场与预期对不上——这是接线错误,不是指标 bug */
    public void setPlan(List<Long> millisPlan) {
        sleepPlan.clear();
        sleepPlan.addAll(millisPlan);
    }

    /** 探针本体:按计划延时后返回一句回执——零参工具(@Tool 方法不收参数,避开"参数名=JSON 键"
     *  绑定面);工具返回 String 经 DefaultToolCallResultConverter 序列化,带引号回进下一轮模型 */
    // 零参方法刻意不收参数:@Tool 方法参数按"参数名=JSON 键"绑定(06 关实证),
    // 不收参就没有绑定面,排障时少一个变量
    @Tool(name = "pressure_probe", description = "大促容量压测探针：按计划延时返回一次巡检回执，用于工具耗时 SLO 分桶演练")
    public String pressureProbe() {
        Long ms = sleepPlan.poll();          // 按序弹出;计划耗尽时兜底 50ms 快档(防御,正常剧本先就位)
        long delay = (ms != null) ? ms : 50L;
        try {
            // 受控延时:Thread.sleep 在工具线程上执行(advisor 链跑在 boundedElastic),EventLoop 不背锅
            Thread.sleep(delay);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // 恢复中断位:工具被掐时如实上报,不吞状态
            return "探针被中断";
        }
        return "巡检项完成（延时档位 " + delay + "ms）";
    }

    /** 工具入参信封:零字段 record——序列化即 "{}"(线格式由 Jackson 产出,不手拼 JSON 字符串) */
    public record ProbeArgs() {
    }
}
```

流程服务全文（发请求入口；带档位姿势是场景三的计费通道）：

```java
// test/test167/service/AgentFlowService.java —— Agent 流程服务:一轮"桩剧本 + 工具循环"的统一入口
// 走 Agent 链路的场景(一/二/三/五)都从这里过:剧本由控制器先塞进桩,本服务只负责"发请求 → 拿答复"。
// 带档位的入口(场景三)在 per-call options 上只给 model=档位——gen_ai.request.model 标签随之定,
// 自写归因指标与内置免费指标共享这一个维度。
package test.test167.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Service;

@Service
public class AgentFlowService {

    /** 客户端正身:桩模型 + 工具循环的完整链(装配见 AgentStackConfig) */
    private final ChatClient chatClient;

    public AgentFlowService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 一轮直答/压测流程:调用方先给桩塞好剧本(工具场景连探针计划一起塞)。
     *  阻塞式 call:调用方已把本流程放到 boundedElastic(控制器 subscribeOn),EventLoop 不背锅;
     *  剧本与触发分离(控制器管"演什么",服务管"怎么跑")让重复 curl 的观测量逐字可复现 */
    public String run(String userText) {
        return chatClient.prompt()
                .user(userText)
                .call()
                .content();
    }

    /** 一轮带档位的流程(场景三):per-call options 收 Builder 不收成品(篇内铁律,带 .build() 编译不过),
     *  只给 model=档位——merged 进 prompt 后 DefaultChatModelObservationConvention 读它作标签;
     *  档位只出现在 options 一处:业务侧路由一次,观测侧标签、自写归因、账单三处跟着同源 */
    public String runWithTier(String userText, String tier) {
        return chatClient.prompt()
                .user(userText)
                .options(ChatOptions.builder().model(tier))
                .call()
                .content();
    }
}
```

#### 场景一：模型网关·Token 计费台账——免费内置与自写归因的双出口对账

**业务现场**：LLM 网关每天要给财务出"今天烧了多少 token"的台账，按输入/输出分开计价；值班还要能直查供应商维度的用量。
**痛点**：答复文本里没人报 token 数，靠日志逐条捞数不现实；只记一个总数，输入/输出分开计价的口径就谈不拢。
**落点**：§7.2 的**免费内置指标**（`ChatModelMeterObservationHandler` 自动装配，零代码）与 §7.3 的**自写归因计数器**（`type=prompt/completion` 低基数分维度）**双出口对账同一份 usage**——同一个数字，两种打标两个消费者，谁也不替谁。
**设计要点**：读数用"调用前快照 → 调用后取差值"（Counter 累计语义，差值口径才可复现）；两笔计费调用的 usage 由桩定死（120/80 与 200/150），内外出口的差值必须各自相等——对不上就是接线事故。

场景一的双出口时序（一次计费调用，usage 走两条独立管线，对照正文 §7.2/§7.3）：

```mermaid
sequenceDiagram
    participant G as 网关值班(curl)
    participant B as BillingController
    participant A as AgentFlowService
    participant S as FakeChatModel(桩)
    participant H as 观测stop(三路Handler)
    G->>B: GET /test167/billing/chat
    B->>B: 快照BEFORE(四个计数读数)
    B->>A: run(咨询文本)
    A->>S: call(Prompt)
    Note over S: 观测包裹与真模型同构<br/>setResponse(带桩定usage的ChatResponse)
    S->>H: observation stop(usage=120/80)
    H->>H: 内置Handler→gen_ai.client.token.usage<br/>自写Handler→agent.token.cost
    A-->>B: 答复文本
    B->>B: 快照AFTER→差值(320/230)
    B-->>G: 双出口读数+doubleExitMatch布尔
```

这张图看完应得出：**一份 usage、两条独立管线、两个指标名**——内置的 `gen_ai.client.token.usage` 零代码就有，自写的 `agent.token.cost` 回答业务归因；对账布尔是把两条管线钉在一起的机器证据。

自写计数 Handler 全文（§7.3 的原版纪律，判空逐字段）：

```java
// test/test167/obs/TokenCostHandler.java —— 成本归因计数器(篇 §7.3 的机器版):usage 进 MeterRegistry
// 内置指标回答"哪个模型烧了多少 token"(维度=模型/供应商);本 Handler 回答"业务侧烧了多少"(维度=type)。
// 与内置 ChatModelMeterObservationHandler 并存互不干扰:两者都认领 ChatModelObservationContext,
// 各自把同一份 usage 投影成自己名下的指标——"一处观测,两种打标两个消费者"(篇 §7.2 决策表的机制底座)。
package test.test167.obs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TokenCostHandler implements ObservationHandler<ChatModelObservationContext> {

    @Autowired
    private MeterRegistry meters;   // 指标本体:counter 在这里注册,HTTP 直查端点读的也是它
    // 为什么走 MeterRegistry 而不是 AtomicLong:02 关埋的坑——进程内计数多实例各自为政,
    // 指标必须"一处注册处处可查",/actuator/metrics 读到的与 Handler 记的必须是同一份

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatModelObservationContext;
    }

    @Override
    public void onStop(ChatModelObservationContext ctx) {
        if (ctx.getResponse() == null || ctx.getResponse().getMetadata() == null
                || ctx.getResponse().getMetadata().getUsage() == null) {
            return;   // usage 缺失(压测剧本不带用量/流式中断)直接跳过——观测代码不许崩(篇 §7.3 纪律)
        }
        // 走到这里 usage 外壳已非空;字段级仍要逐个判 null——Integer 拆箱 increment 时才炸,
        // 出错前先挡在 if 里,这就是"观测代码不许崩"的完整落法
        var usage = ctx.getResponse().getMetadata().getUsage();
        // 逐字段判空(getPromptTokens()/getCompletionTokens() 均可 null,拆箱即 NPE)——外层三层判空
        // 挡不住字段级缺失,这是篇 §7.3 的原版纪律,场景二会拿"6 轮零 usage"当判空的机器证据
        if (usage.getPromptTokens() != null) {
            meters.counter("agent.token.cost", "type", "prompt").increment(usage.getPromptTokens());
        }
        if (usage.getCompletionTokens() != null) {
            meters.counter("agent.token.cost", "type", "completion").increment(usage.getCompletionTokens());
        }
        // 为什么分两个标签而不是一个总数:输入/输出单价不同,账单要分开算——
        // ?tag=type:prompt 直查收口一个维度,这正是 §7.3"按维度拆分"的落点
    }
}
```

控制器全文：

```java
// test/test167/controller/BillingController.java —— 场景一:模型网关计费——免费内置指标 + 自写归因计数器
// 业务现场:LLM 网关每天要出"今天烧了多少 token"的台账。本端点一轮触发两笔计费调用
// (usage 由桩定死:120/80 与 200/150),读数用"调用前快照 → 调用后取差值"的台账纪律——
// 重复 curl 输出逐字相同(计数器是累计语义,差值口径才可复现;绝对值语义见篇 §7.7 Postman 表)。
package test.test167.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test167.service.AgentFlowService;
import test.test167.stub.FakeChatModel;

@RestController
@RequestMapping("/test167")
public class BillingController {

    /** 流程服务:发请求——控制器只编排,不碰观测管线 */
    private final AgentFlowService flowService;

    /** 桩模型:剧本由本控制器塞入,usage 数字随之定死(响应体可跨冷启动逐字对照) */
    private final FakeChatModel stub;

    /** 指标本体:读数出口——免费内置指标与自写计数器都在这一支上查;
     *  注入的是 Boot 自动装配的那支 CompositeMeterRegistry:Handler 记账与这里读数同源,
     *  "同一支表"是对账布尔成立的前提——任何一方另起 SimpleMeterRegistry,对账恒 false */
    private final MeterRegistry meters;

    public BillingController(AgentFlowService flowService, FakeChatModel stub, MeterRegistry meters) {
        this.flowService = flowService;
        this.stub = stub;
        this.meters = meters;
    }

    /** 网关计费台账:两笔计费调用 + 双出口读数(自写 agent.token.cost / 内置 gen_ai.client.token.usage) */
    @GetMapping("/billing/chat")
    public Mono<Map<String, Object>> billing(String topic) {
        return Mono.fromCallable(() -> {
            // 读数前快照:差值 = 本轮两笔调用的新增(Counter 累计语义的抵消项);
            // 五个维度一次取齐(prompt/completion + input/output/total)——快照要成组,
            // 只快照一半,中途错位时差值对不上号
            double promptBefore = meters.counter("agent.token.cost", "type", "prompt").count();
            double completionBefore = meters.counter("agent.token.cost", "type", "completion").count();
            double inputBefore = builtinUsage("input");
            double outputBefore = builtinUsage("output");
            double totalBefore = builtinUsage("total");
            // 剧本两笔:第一笔普通咨询(120/80),第二笔重咨询(200/150)——桩定数字,内置指标的
            // total 维度由 DefaultUsage 按 prompt+completion 补齐(200 与 350),三档全确定;
            // 两笔数字刻意不同(120≠200):相等的话"差值对账"就验不出"哪笔记错了维度"
            stub.script(List.of(
                    stub.textWithUsage("DeepSeek 已收到咨询，答复 1：账单口径以本笔 120/80 为准。",
                            120, 80),
                    stub.textWithUsage("DeepSeek 已收到咨询，答复 2：重咨询按本笔 200/150 计量。",
                            200, 150)));
            // 同一轮触发两笔调用(两条直答,无工具)——网关台账里的"两笔"
            // 两笔调用顺序消费剧本队列:直答无工具,一轮一弹——重复 curl 时队列整份重置,
            // 两次的观测量恒等,这是差值口径能逐字复现的前提
            String answer1 = flowService.run("网关咨询 1：今天的账单怎么算？");
            String answer2 = flowService.run("网关咨询 2：这笔重咨询也记我账上。");
            // 差值读数:long 化都是整数(token 计数天然整数),JSON 无浮点噪音
            long promptDelta = (long) (meters.counter("agent.token.cost", "type", "prompt").count() - promptBefore);
            long completionDelta = (long) (meters.counter("agent.token.cost", "type", "completion").count()
                    - completionBefore);
            long inputDelta = (long) (builtinUsage("input") - inputBefore);
            long outputDelta = (long) (builtinUsage("output") - outputBefore);
            long totalDelta = (long) (builtinUsage("total") - totalBefore);
            // 双出口对账断言:自写计数器与内置指标三档各自相等——同一份 usage 两种打标的机器证据;
            // total 一档用"和式"判(input+output==total)而不是硬编码 550:换剧本数字断言依然成立,
            // 断言盯"关系"不盯"数值"——这正是本节"指标值确定性"口径里可迁移的那一半
            boolean builtInMatchesSelf = inputDelta == promptDelta && outputDelta == completionDelta
                    && totalDelta == promptDelta + completionDelta;
            Map<String, Object> body = new LinkedHashMap<>();
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            body.put("topic", topic);
            body.put("calls", 2);
            body.put("answers", List.of(answer1, answer2));
            // 嵌套读数块同样保序(Map.of 键序未定义,是本批反复实翻的坑,一律 LinkedHashMap)
            Map<String, Object> selfCost = new LinkedHashMap<>();
            selfCost.put("prompt", promptDelta);
            selfCost.put("completion", completionDelta);
            body.put("agentTokenCost", selfCost);
            Map<String, Object> builtin = new LinkedHashMap<>();
            builtin.put("input", inputDelta);
            builtin.put("output", outputDelta);
            builtin.put("total", totalDelta);
            body.put("builtinTokenUsage", builtin);
            body.put("builtinMeterPresent", inputDelta > 0);
            body.put("doubleExitMatch", builtInMatchesSelf);
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 内置指标单维度读数:按 gen_ai.token.type 过滤后求和——不能 find+tag+counter() 单发取数:
     *  同名 meter 一旦出现多套标签组合(场景三给档位打标后),单发取数判定"歧义"返回 null,
     *  读数会静默归零(本 demo 首跑实抓)——按维度过滤再求和才是稳妥读法;
     *  求和口径对场景一也成立:多套标签组合里只有"本轮写入的那套"在涨,其余恒定,
     *  差值照样只含本轮增量——读法与场景解耦 */
    private double builtinUsage(String tokenType) {
        return meters.find("gen_ai.client.token.usage").counters().stream()
                .filter(c -> tokenType.equals(c.getId().getTag("gen_ai.token.type")))
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }
}
```

验证（触发两笔计费调用）：

```bash
curl -s "http://localhost:$PORT/test167/billing/chat?topic=gw-daily"
```

预期输出（token 数字桩定，逐字节可复现）：

```text
{"topic":"gw-daily","calls":2,"answers":["DeepSeek 已收到咨询，答复 1：账单口径以本笔 120/80 为准。","DeepSeek 已收到咨询，答复 2：重咨询按本笔 200/150 计量。"],"agentTokenCost":{"prompt":320,"completion":230},"builtinTokenUsage":{"input":320,"output":230,"total":550},"builtinMeterPresent":true,"doubleExitMatch":true}
```

内置指标直查（免费出口——**零代码就有的那支**）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/gen_ai.client.token.usage"
```

预期输出（`availableTags` 五组是实跑原文——标签远不止 token.type 一组；COUNT=1100 是三档之和 320+230+550，"按本节演示次序跑"即可复现）：

```text
{"availableTags":[{"tag":"gen_ai.operation.name","values":["chat"]},{"tag":"gen_ai.response.model","values":["none"]},{"tag":"gen_ai.request.model","values":["none"]},{"tag":"gen_ai.token.type","values":["output","input","total"]},{"tag":"gen_ai.system","values":["fake"]}],"description":"Measures number of input and output tokens used","measurements":[{"statistic":"COUNT","value":1100.0}],"name":"gen_ai.client.token.usage"}
```

自写计数器直查（分维度收口——成本归因成立）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/agent.token.cost?tag=type:prompt"
```

预期输出（COUNT=320 正是两笔 prompt 之和 120+200）：

```text
{"availableTags":[],"measurements":[{"statistic":"COUNT","value":320.0}],"name":"agent.token.cost"}
```

判读要点：

1. **`doubleExitMatch=true` 是"同一份 usage 两种打标"的机器证据**：自写出口的 prompt/completion 与内置出口的 input/output 三档差值各自相等、total=input+output——接线错一处这个布尔当场翻 false；
2. **`availableTags` 的五组标签来自观测上下文的低基数键值**（§7.2 的直查实测）：`gen_ai.operation.name=chat`、`gen_ai.system=fake`（桩的供应商位）、`gen_ai.request.model/response.model`（未带档位时值为 `none`）、`gen_ai.token.type` 三档——内置指标的维度天然带供应商，对账多供应商时这就是现成分组；
3. **`type=prompt/completion` 是自写计数器的分维度依据**：`?tag=type:prompt` 收口只返回 prompt 侧，输入/输出分开计价的口径落在这一个标签上；
4. **读数必须差值口径**：Counter 是累计语义，直接读绝对值在重复 curl 时数字翻倍——场景一控制器的快照差值让响应体逐字节可复现（绝对值的增长语义见正文 §7.7 Postman 表）；
5. **实跑抓出的取数坑**：同一名下出现多套标签组合后（场景三给档位打标就会发生），`find(...).tag(...).counter()` 单发取数只回**第一条**（迭代序未定义），读数会随漂移静默错数——按 `gen_ai.token.type` **过滤后求和**（`Search.counters()` 流式）才是稳妥读法，控制器里的 `builtinUsage` 就是这么写的。

---

#### 场景二：电商大促·工具压测的 SLO 分桶——达标线从口号变成桶计数

**业务现场**：大促前把巡检类工具的耗时分布摸清——"多少比例在 0.5s 内、多少超 2s"要是一个可直查的数。
**痛点**：压测只看"没报错"，慢工具混在平均数里看不出来；等大促当天用户报"卡"，定位已经晚了。
**落点**：§7.4 的机器版——Timer + `publishPercentileHistogram` + `serviceLevelObjectives(0.5s, 2s)`，探针工具的延时由计划钉死（100ms×3 / 800ms / 2500ms），**桶归属被计划钉死**：le_0.5s 桶 3 笔、le_2s 桶累计 4 笔、超线 1 笔。
**设计要点**：桶计数读 `Timer.histogramCountAtValue(long)`（javap 实证 micrometer-core 1.17.0：默认方法，返回 ≤ 该值的累计计数，Timer 基准单位纳秒）——它是"≤ 边界"的**累计口径**，超线数 = 总数 − le_2s；直查端口的分桶不在 Timer 本体上，在 `agent.tool.latency.histogram`（见下方直查，这是实跑抓出的坑）。

计时 Handler 全文（§7.4 的原版纪律：Context 无 `getDuration()`，onStart/onStop 计时范式）：

```java
// test/test167/obs/ToolLatencyHandler.java —— 工具耗时 Timer(篇 §7.4 的机器版):SLO 分桶的数据源
// 场景二(大促压测看桶分布)与场景五(达标率对契约线)共用这一支计时器。
package test.test167.obs;

import java.time.Duration;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

@Component
public class ToolLatencyHandler implements ObservationHandler<ToolCallingObservationContext> {

    /** Context 无 getDuration()(铁律):onStart 放计时起点,onStop 取出差值 */
    // 键名带类名前缀是刻意的:Context 是跨 Handler 共享的数据袋,裸键名("startNanos")容易
    // 与别的 Handler 撞键——前缀化把键的作用域钉在本 Handler,与包名的道理相同
    private static final String START_NANOS = ToolLatencyHandler.class.getName() + ".startNanos";

    @Autowired
    private MeterRegistry meters;   // 指标本体:Timer 的注册处,直查端点读的也是它

    private Timer toolTimer;   // 成员持有@register 返回值:onStop 高频路径避免每次 find 查表

    /** Timer 只建一回:同名但标签集不同才抛错,放 @PostConstruct 是篇 §7.4 的原版纪律 */
    @PostConstruct
    void initTimer() {
        // 两行 builder 各管一件事:publishPercentileHistogram 管"桶存在",serviceLevelObjectives 管
        // "桶在哪"(0.5s/2s 两档达标线)——只配前者桶边界随机,只配后者没有桶可发布
        this.toolTimer = Timer.builder("agent.tool.latency")
                .publishPercentileHistogram()                       // 发布直方图桶,/actuator/metrics 才有分桶可查
                .serviceLevelObjectives(Duration.ofMillis(500),
                                        Duration.ofSeconds(2))      // 巡检工具 0.5s/2s 两档达标线
                .register(meters);   // 基准单位秒;分桶实测挂在独立 meter <名>.histogram 上(场景二直查)
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStart(ToolCallingObservationContext context) {
        // 为什么放 Context 不放成员变量:同一时刻可能有多个请求的工具观测并发开闭,
        // 成员变量是"全 Handler 一格"——并发下互相覆盖算错账;Context 每观测一份,天然隔离
        context.put(START_NANOS, System.nanoTime());
    }

    @Override
    public void onStop(ToolCallingObservationContext context) {
        // 判 null 不是多余防御:onStart 与 onStop 之间可能被别的 Filter/Handler 清过状态袋,
        // 拿不到起点就放弃这一笔计时——丢一笔样本远好于用错的起点污染整张分布
        Long start = context.get(START_NANOS);
        if (start != null) {
            // 真实耗时进桶:压测探针的受控延时决定桶归属(100ms→0.5s 桶,2500ms→超 2s)
            toolTimer.record(Duration.ofNanos(System.nanoTime() - start));
        }
    }
}
```

控制器全文：

```java
// test/test167/controller/CapacityController.java —— 场景二:大促容量保障——工具压测的 SLO 分桶读数
// 业务现场:大促前要把巡检类工具的耗时分布摸清,"多少比例在达标线内"得是可查的数不是感觉。
// 本端点一轮触发 5 次探针工具(受控延时 100/100/100/800/2500ms),读数用快照差值——
// 桶计数是累计语义,差值口径才可复现;桶边界(0.5s/2s)逐字对账,真实耗时本身以实测为准。
package test.test167.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test167.service.AgentFlowService;
import test.test167.stub.FakeChatModel;
import test.test167.tool.PressureProbeTool;

@RestController
@RequestMapping("/test167")
public class CapacityController {

    private final AgentFlowService flowService;

    private final FakeChatModel stub;

    private final MeterRegistry meters;

    /** 压测探针单实例:与 ChatClient 工具货架上的是同一支(装配纪律,见 AgentStackConfig);
     *  若这里 new 一个新实例,塞计划就塞不到货架上的那支——探针永远走 50ms 兜底档,
     *  桶计数与计划对不上且零报错,这类"静默错配"只能靠装配纪律预防 */
    private final PressureProbeTool probe;

    public CapacityController(AgentFlowService flowService, FakeChatModel stub, MeterRegistry meters,
            PressureProbeTool probe) {
        this.flowService = flowService;
        this.stub = stub;
        this.meters = meters;
        this.probe = probe;
    }

    /** 大促压测:5 次探针工具(延时计划 100/100/100/800/2500ms) + SLO 桶差值读数;
     *  端点只起一轮 5 连击:压测"画像"靠桶分布不靠次数——想要更大样本,
     *  复发同一端点即可,差值口径让每一轮都独立可读 */
    @GetMapping("/camp/pressure")
    public Mono<Map<String, Object>> pressure() {
        return Mono.fromCallable(() -> {
            // 延时计划与桩剧本配套:5 轮 tool_calls + 1 轮汇总——探针按序弹出,桶归属被计划钉死;
            // 三档取值刻意各落一桶(100ms→0.5s 桶内 / 800ms→0.5~2s 档 / 2500ms→超线),
            // 计划里每个数都是断言的一部分,改一个数就改预期输出
            List<Long> plan = List.of(100L, 100L, 100L, 800L, 2500L);
            probe.setPlan(plan);
            // 快照 BEFORE:Timer 在 ToolLatencyHandler 的 @PostConstruct 就已注册,直接可读;
            // find(...).timer() 单发取数在这里安全——本 meter 只有"无标签"一套组合,不存在歧义
            Timer timer = meters.find("agent.tool.latency").timer();
            long totalBefore = timer.count();
            long fastBefore = (long) timer.histogramCountAtValue(TimeUnit.MILLISECONDS.toNanos(500));
            long withinBefore = (long) timer.histogramCountAtValue(TimeUnit.SECONDS.toNanos(2));
            double tokenBefore = meters.counter("agent.token.cost", "type", "prompt").count();
            // 剧本 6 轮:5 轮发 tool_calls(每轮探针执行一次真实延时)+ 1 轮汇总;工具轮不带 usage
            List<org.springframework.ai.chat.model.ChatResponse> script = new ArrayList<>();
            for (int i = 1; i <= 5; i++) {
                script.add(stub.toolCall("pressure_probe", new PressureProbeTool.ProbeArgs()));
            }
            script.add(stub.text("大促压测完成：5 项巡检全部回执，最慢档为 2500ms 探针。"));
            stub.script(script);
            String answer = flowService.run("大促前容量压测：请连续巡检 5 项并汇总。");
            // call() 返回时 6 轮观测全部闭合(chat-client 压轴),此刻读差值不会漏计最后一笔
            // 快照 AFTER → 差值:桶是"≤ 边界"的累计口径——le_2s=4 包含 le_0.5s 的 3 笔,超线=总-4
            long callsDelta = timer.count() - totalBefore;
            long fastDelta = (long) timer.histogramCountAtValue(TimeUnit.MILLISECONDS.toNanos(500)) - fastBefore;
            long withinDelta = (long) timer.histogramCountAtValue(TimeUnit.SECONDS.toNanos(2)) - withinBefore;
            long overDelta = callsDelta - withinDelta;
            long tokenDelta = (long) (meters.counter("agent.token.cost", "type", "prompt").count() - tokenBefore);
            // 2500ms 的那一笔超线,但整体耗时 ≈3.6s 远低于 curl 超时:受控延时的总量也要算——
            // 计划加档前先估总时长,别让演示请求自己先超时
            Map<String, Object> body = new LinkedHashMap<>();
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            // 不放 TOTAL_TIME/MAX:真实耗时值非确定,响应体只留"桶计数"这类确定量——
            // 非确定值看 /actuator/metrics 直查(样本值+以实测为准)
            body.put("planMs", plan);
            body.put("callsDelta", callsDelta);
            body.put("bucketFast", fastDelta);          // le 0.5s 桶:3 笔(100ms×3)
            body.put("bucketWithinSlo", withinDelta);   // le 2s 桶累计:4 笔(+800ms 一笔)
            body.put("bucketOverSlo", overDelta);       // 超 2s:1 笔(2500ms)
            body.put("tokenUsageDelta", tokenDelta);    // 工具轮不带 usage → 计数器零增量(判空纪律的机器版)
            body.put("tokenZeroDelta", tokenDelta == 0);
            body.put("answer", answer);
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证（5 次探针，总延时约 3.6s，curl 会等它跑完）：

```bash
curl -s "http://localhost:$PORT/test167/camp/pressure"
```

预期输出（桶计数桩定，逐字节可复现）：

```text
{"planMs":[100,100,100,800,2500],"callsDelta":5,"bucketFast":3,"bucketWithinSlo":4,"bucketOverSlo":1,"tokenUsageDelta":0,"tokenZeroDelta":true,"answer":"大促压测完成：5 项巡检全部回执，最慢档为 2500ms 探针。"}
```

分桶直查（**注意指标名是 `agent.tool.latency.histogram`，不是 Timer 本体**——`le` 标签挂在这支独立 meter 上，值 0.5/2 与 SLO 配置的两档一致）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/agent.tool.latency.histogram?tag=le:0.5"
curl -s "http://localhost:$PORT/actuator/metrics/agent.tool.latency.histogram?tag=le:2"
```

预期输出（le_0.5s=3、le_2s=4，累计口径与响应体差值一致）：

```text
{"availableTags":[],"measurements":[{"statistic":"VALUE","value":3.0}],"name":"agent.tool.latency.histogram"}
```

```text
{"availableTags":[],"measurements":[{"statistic":"VALUE","value":4.0}],"name":"agent.tool.latency.histogram"}
```

Timer 本体直查（COUNT 精确；TOTAL_TIME/MAX 是真实耗时，**以实测为准**）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/agent.tool.latency"
```

预期输出（COUNT=5 与响应体 callsDelta 一致；TOTAL_TIME/MAX 样本值来自本批实跑，你的值必然不同）：

```text
{"availableTags":[],"baseUnit":"seconds","measurements":[{"statistic":"COUNT","value":5.0},{"statistic":"TOTAL_TIME","value":3.645078627},{"statistic":"MAX","value":2.502023334}],"name":"agent.tool.latency"}
```

判读要点：

1. **`bucketFast=3 / bucketWithinSlo=4 / bucketOverSlo=1` 是压测的达标画像**：延时计划 [100,100,100,800,2500] 被三个桶精准切开——0.5s 内 3 笔、0.5~2s 1 笔（4−3）、超线 1 笔；大促前的容量结论就从这三个数出；
2. **`tokenZeroDelta=true` 是判空纪律的机器证据**：压测剧本 6 轮模型观测都不带 usage（工具轮 metadata 留空），两个 token 计数器零增量——§7.3"usage 缺失时观测代码不许崩也不许瞎记"的现场版；
3. **直查别找错门**：Timer 本体（`agent.tool.latency`）只有 COUNT/TOTAL_TIME/MAX 三项，分桶在 `agent.tool.latency.histogram`（`le` 标签 0.5/2）——这是本批实跑抓出的直查出口真值，`?tag=le:0.5` 打在 Timer 本体上是 404；
4. **`histogramCountAtValue` 是"≤"累计口径**：超线数用总数减 le_2s 得到，别拿它当"恰好在桶内"的区间数用；
5. **真实耗时不受桩控制**：桶归属由延时计划钉死（确定性），TOTAL_TIME/MAX 的具体值是真实系统时间——这就是本篇"整数值与桶边界逐字对账、非整数值以实测为准"口径的落点。

---

#### 场景三：多租户 SaaS·成本分摊账单——归因维度选档位不选租户号

**业务现场**：SaaS 平台按租户出 AI 账单，还要对每个租户设预算红线，超线自动出降档建议。
**痛点**：租户号直接进指标标签 = 基数无上界（每开一个户新增一组时间序列）；账单金额用浮点算会出分位数噪音。
**落点**：§7.3 归因计数器的**租户变体** + §7.5 的低基数纪律——归因维度选**档位**（tier-std/tier-pro，可枚举），租户→档位映射放在网关路由层，落点是 per-call options 的 `model` 字段：`gen_ai.request.model` 标签与自写 `gateway.tenant.tokens` 的 `tier` 标签**同源**（§7.2"两种打标"的维度复用）。未登记租户失败关闭（400），不路由不记账。
**设计要点**：账单金额全程 long 分单位整数运算（tokens 取整千）；档位从观测上下文的请求侧 options 读（`ctx.getRequest().getOptions().getModel()`），不带档位的调用不归因——网关只记有档位路由的流量。

档位归因 Handler 全文（与场景一的 TokenCostHandler 并存互不干扰）：

```java
// test/test167/obs/TenantTierCostHandler.java —— 多租户成本分摊(场景三):按"档位"低基数标签归因
// 归因维度选"档位"而非"租户号"是刻意的治理决策:租户号随开户新增(基数无上界,§7.5 的禁区),
// 档位(tier-std/tier-pro)可枚举(低基数安全)——生产里租户号明细走台账落库,指标只进档位维度。
// 档位的来源 = per-call options 的 model 字段(网关路由层的落点):模型观测一发生,
// DefaultChatModelObservationConvention 就把它读成 gen_ai.request.model 标签——
// 自写指标与内置指标因此同享一个维度,双出口对账同一份 usage(§7.2"两种打标"的机器版)。
package test.test167.obs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TenantTierCostHandler implements ObservationHandler<ChatModelObservationContext> {

    @Autowired
    private MeterRegistry meters;

    @Override
    public boolean supportsContext(Observation.Context context) {
        // 与 TokenCostHandler 同一认领面:两者并存是刻意的——同一份 usage 两个消费者,
        // 各自投影自己的指标名,互不覆盖(广播机制:Registry 把事件给每个认领的 Handler)
        return context instanceof ChatModelObservationContext;
    }

    @Override
    public void onStop(ChatModelObservationContext ctx) {
        if (ctx.getResponse() == null || ctx.getResponse().getMetadata() == null
                || ctx.getResponse().getMetadata().getUsage() == null) {
            return;   // usage 缺失直接跳过——与 TokenCostHandler 同一条判空纪律
        }
        var usage = ctx.getResponse().getMetadata().getUsage();
        // 档位从请求侧 options 读(网关路由写进去的):per-call options 没带 model 的调用不归因——
        // 网关只记有档位路由的流量;这个提前 return 让场景一/二的直答调用在本指标里零痕迹
        ChatOptions options = ctx.getRequest().getOptions();
        if (options == null || options.getModel() == null) {
            return;
        }
        String tier = options.getModel();
        // 为什么标签值用 tier 而不是 tenant:租户号随开户新增(基数无上界),档位可枚举(2 个取值)——
        // 标签进指标前先过"取值数有没有上界"这一问,是 §7.5 基数纪律在归因维度的落地
        // 同名 meter 不同标签组合 = 不同 Meter(§7.3 规格卡的"同名同标签组合复用"的反面:
        // tier=tier-std 与 tier=tier-pro 各自一条,互不复用也不冲突)
        if (usage.getPromptTokens() != null) {
            meters.counter("gateway.tenant.tokens", "tier", tier, "type", "prompt").increment(usage.getPromptTokens());
        }
        if (usage.getCompletionTokens() != null) {
            meters.counter("gateway.tenant.tokens", "tier", tier, "type", "completion")
                    .increment(usage.getCompletionTokens());
        }
    }
}
```

控制器全文：

```java
// test/test167/controller/TenantBillController.java —— 场景三:多租户成本分摊——档位归因 + 月账单 + 成本红线
// 业务现场:SaaS 平台按租户出 AI 账单。归因维度选"档位"不选"租户号"(低基数纪律,§7.3/§7.5):
// 租户→档位的映射在网关路由层,per-call options 的 model 字段是它的落点——标签随观测自动到位。
// 账单金额全程 long 分单位整数运算(tokens 取整千),无浮点噪音;快照差值读数,重复 curl 逐字可复现。
package test.test167.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test167.service.AgentFlowService;
import test.test167.stub.FakeChatModel;

@RestController
@RequestMapping("/test167")
public class TenantBillController {

    /** 档位价目表(分/千 token):LinkedHashMap 保登记序——价目表枚举进响应体,键序不能漂;
     *  价目与档位同处一个常量:新增档位=加一行价目+路由一处映射,
     *  价目表另放配置中心是生产形态,演示先立"表在代码里也能长"的直觉 */
    private static final Map<String, TierPrice> PRICES = new LinkedHashMap<>();

    static {
        PRICES.put("tier-std", new TierPrice(1L, 4L));     // 标准档:输入 1 分/千,输出 4 分/千
        PRICES.put("tier-pro", new TierPrice(3L, 12L));    // 专业档:输入 3 分/千,输出 12 分/千
    }

    /** 成本红线(分/租户/日,演示值):超过即触发降档建议——台账红线要在读数侧可判;
     *  红线挂在"档位笔"的粒度:演示只跑一笔,生产里按日累计(日 counter 读数对同一红线) */
    private static final long RED_LINE_CENTS = 100L;

    private final AgentFlowService flowService;

    private final FakeChatModel stub;

    private final MeterRegistry meters;

    public TenantBillController(AgentFlowService flowService, FakeChatModel stub, MeterRegistry meters) {
        // 三件依赖各司其职:发请求/定剧本/读账——账单控制器不碰观测管线,
        // 归因发生在 Handler(观测面),这里只消费它的读数
        this.flowService = flowService;
        this.stub = stub;
        this.meters = meters;
    }

    /** 按租户咨询一次:租户→档位路由 → 计费调用 → 档位归因读数 → 账单与红线判定 */
    @GetMapping("/tenant/ask")
    public Mono<Map<String, Object>> ask(@RequestParam String tenant) {
        return Mono.fromCallable(() -> {
            // 租户→档位映射(生产里在网关路由层):未登记租户失败关闭,不路由不记账(400);
            // switch 不可达分支就是 default 抛 400——映射表闭合并拦住陌生租户,
            // "新租户上线先登记路由"由此变成硬约束而非口头约定
            String tier = switch (tenant) {
                case "acme" -> "tier-std";
                case "globex" -> "tier-pro";
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "未登记租户：" + tenant + "——失败关闭，不路由不记账");
            };
            // usage 由桩定死:acme 一笔 3000/1000,globex 一笔 12000/6000——tokens 取整千,分摊整数除尽;
            // 两租户用量刻意差 4 倍:红线判定(7 分 vs 108 分)要拉开差距,同一档位跑不出"一过线一没过"
            boolean isPro = "tier-pro".equals(tier);
            int promptTokens = isPro ? 12000 : 3000;
            int completionTokens = isPro ? 6000 : 1000;
            // 快照 BEFORE:档位维度 meter 只会被本场景调用碰过,差值 = 本笔;
            // prompt/completion 两个维度都要快照——账单两段计价,漏一段差值就有一段是错的
            double promptBefore = tierCounter(tier, "prompt").count();
            double completionBefore = tierCounter(tier, "completion").count();
            stub.script(List.of(stub.textWithUsage(
                    "（" + tenant + " · " + tier + "）已按档位答复：本笔用量 " + promptTokens + "/" + completionTokens + "。",
                    promptTokens, completionTokens)));
            // 计费调用:per-call options 只给 model=档位——gen_ai.request.model 标签与自写归因同源
            String answer = flowService.runWithTier("（" + tenant + "）请出本笔账。", tier);
            long promptDelta = (long) (tierCounter(tier, "prompt").count() - promptBefore);
            long completionDelta = (long) (tierCounter(tier, "completion").count() - completionBefore);
            // 账单:long 分单位整数运算(千位除法),金额无浮点噪音——账单要逐字对账,浮点是第一个敌人
            // (tokens×分/千 都是整数,除法只在千位上做一次,不存在 0.1+0.2 类误差)
            TierPrice price = PRICES.get(tier);
            long promptCents = promptTokens * price.promptCentsPerK() / 1000;
            long completionCents = completionTokens * price.completionCentsPerK() / 1000;
            long totalCents = promptCents + completionCents;
            // 内置免费指标是否也带上了档位标签:逐个 gen_ai 计数器的标签键里找 gen_ai.request.model
            // (不用 find().counter() 单发取数——同名 meter 多套标签组合时它只回第一条,按流判更稳)
            boolean builtinCarriesTier = meters.find("gen_ai.client.token.usage").counters().stream()
                    .anyMatch(c -> c.getId().getTags().stream().anyMatch(t -> t.getKey().equals("gen_ai.request.model")));
            // 红线判定用 > 不用 >=:合同口径"恰好 100 分不算超"与达标线"95% 含"相反——
            // 边界含不含必须写进代码,两处口径各自成文才不会互相"顺手对齐"
            boolean redLine = totalCents > RED_LINE_CENTS;
            Map<String, Object> body = new LinkedHashMap<>();
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            body.put("tenant", tenant);
            body.put("tier", tier);
            // 嵌套读数块逐键 put 保序(Map.of/ofEntries 键序未定义,是本批反复实翻的坑,一律 LinkedHashMap)
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt", (long) promptTokens);
            usage.put("completion", (long) completionTokens);
            body.put("usage", usage);
            Map<String, Object> billCents = new LinkedHashMap<>();
            billCents.put("prompt", promptCents);
            billCents.put("completion", completionCents);
            billCents.put("total", totalCents);
            body.put("billCents", billCents);
            body.put("redLineCents", RED_LINE_CENTS);
            body.put("redLineExceeded", redLine);
            body.put("advice", redLine ? "本笔已过红线：建议下一笔降档 tier-std 或转批处理通道" : "账单正常，无需处置");
            body.put("builtinCarriesTier", builtinCarriesTier);
            body.put("answer", answer);
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 档位维度读数:同名 meter 不同标签组合 = 不同 Meter——tier+type 两个键共同定位唯一条目,
     *  组合键唯一所以 find+tag+counter() 单发取数在这里安全(对比场景一 builtinUsage 的求和读法:
     *  那里同名多套组合且只需单维度,过滤求和才稳)——两种读法各自的适用边界 */
    private io.micrometer.core.instrument.Counter tierCounter(String tier, String type) {
        io.micrometer.core.instrument.Counter c = meters.find("gateway.tenant.tokens")
                .tag("tier", tier).tag("type", type).counter();
        return c != null ? c : meters.counter("gateway.tenant.tokens", "tier", tier, "type", type);
    }

    /** 档位价目 record(分/千 token):嵌入载荷,唯一生产者本控制器 */
    private record TierPrice(long promptCentsPerK, long completionCentsPerK) {
    }
}
```

验证（两笔计费 + 一笔未登记租户）：

```bash
curl -s "http://localhost:$PORT/test167/tenant/ask?tenant=acme"
curl -s "http://localhost:$PORT/test167/tenant/ask?tenant=globex"
curl -s "http://localhost:$PORT/test167/tenant/ask?tenant=unknown"
```

预期输出（acme 标准档 7 分未触线；globex 专业档 108 分过红线 100 分；unknown 失败关闭 400——body 里 timestamp/requestId 以实测为准）：

```text
{"tenant":"acme","tier":"tier-std","usage":{"prompt":3000,"completion":1000},"billCents":{"prompt":3,"completion":4,"total":7},"redLineCents":100,"redLineExceeded":false,"advice":"账单正常，无需处置","builtinCarriesTier":true,"answer":"（acme · tier-std）已按档位答复：本笔用量 3000/1000。"}
```

```text
{"tenant":"globex","tier":"tier-pro","usage":{"prompt":12000,"completion":6000},"billCents":{"prompt":36,"completion":72,"total":108},"redLineCents":100,"redLineExceeded":true,"advice":"本笔已过红线：建议下一笔降档 tier-std 或转批处理通道","builtinCarriesTier":true,"answer":"（globex · tier-pro）已按档位答复：本笔用量 12000/6000。"}
```

```text
{"timestamp":"2026-11-21T13:28:20.092Z","path":"/test167/tenant/ask","status":400,"error":"Bad Request","requestId":"e8d96eaa-14"}HTTP=400
```

档位维度直查（分维度收口 + 免费指标的档位标签取证）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics/gateway.tenant.tokens?tag=tier:tier-pro"
curl -s "http://localhost:$PORT/actuator/metrics/gen_ai.client.token.usage"
```

预期输出（tier-pro 维度 COUNT=18000=12000+6000；免费指标的 `gen_ai.request.model` 可取值已长出 tier-std/tier-pro——档位标签免费跟上）：

```text
{"availableTags":[{"tag":"type","values":["prompt","completion"]}],"measurements":[{"statistic":"COUNT","value":18000.0}],"name":"gateway.tenant.tokens"}
```

```text
{"availableTags":[{"tag":"gen_ai.operation.name","values":["chat"]},{"tag":"gen_ai.response.model","values":["none"]},{"tag":"gen_ai.request.model","values":["tier-std","tier-pro","none"]},{"tag":"gen_ai.token.type","values":["output","input","total"]},{"tag":"gen_ai.system","values":["fake"]}],"description":"Measures number of input and output tokens used","measurements":[{"statistic":"COUNT","value":45100.0}],"name":"gen_ai.client.token.usage"}
```

判读要点：

1. **`redLineExceeded=true` 与处置建议是"红线联动读数"的机器版**：108 分 > 红线 100 分当场翻布尔、当场给降档建议——预算红线要在读数侧可判，不是报表月末才看到；
2. **`builtinCarriesTier=true` 是"免费指标跟上档位"的取证**：per-call options 的 model 字段被 DefaultChatModelObservationConvention 读成 `gen_ai.request.model` 标签，免费指标与自写归因**共享一个维度**——同一个 usage 数字两种打标两个消费者（正文 §7.2 决策表宣言的机制底座）；
3. **租户号不进标签是治理决策不是功能缺失**：租户→档位映射在网关路由层，档位（2 个取值）进指标，租户号明细走台账落库——想按"哪个租户"追账，凭台账行 + 档位维度二段定位；
4. **金额整数运算**：tokens 取整千 + 价目按分/千 token，long 乘除零浮点噪音——账单要逐字对账，浮点是第一个敌人；
5. **未登记租户 400 是失败关闭**：不路由、不记账、不编档位——计费面的"不认识的输入"宁可拒绝也不猜测（响应体 timestamp/requestId 是框架错误页字段，以实测为准）。

---

#### 场景四：平台运维·基数熔断演练台——两级保险丝的现场取证

**业务现场**：平台运维评审"谁能往指标系统里塞标签"——需要一个能演示"塞爆之前保险丝先跳"的演练台。
**痛点**：保险丝装了没人验证过，等真出基数事故才发现配置没生效；deny 静默不抛错，错配了对面毫无感知。
**落点**：§7.5 的机器版三层实验一回合跑完：① `ObservationPredicate` 掐源头（噪声观测名进不了管线，观察哨说了算）；② `maximumAllowableTags` 基数天花板（第 4 个取值被拒）；③ `device.id` 高基数禁区一票 deny（对照名正常注册证明 registry 本身没坏）。
**设计要点**：观察哨只登记 `*rehearsal` 结尾的演练名（其余场景的观测不进名单，输出不受污染）；全部断言是"存在性布尔"与"名单内容"，不依赖计数绝对值——重复 curl 逐字可复现。

观察哨全文（`Observation.createNotStarted(名字, registry).observe(Supplier)` 是手动开观测的正道，javap 实证 micrometer-observation 1.17.0——02 关同一 API，此处给一行规格）：

```java
// test/test167/obs/RehearsalWatchHandler.java —— 场景四的观察哨:记录"到达管线的演练观测名"
// ObservationPredicate 掐源头的效果需要一只哨兵来证:演练观测名(spring.security.rehearsal /
// fuse.biz.rehearsal)只有真进了管线,本 Handler 的 onStart 才会被叫到——
// 哨兵名单里少了谁,谁就是被 Predicate 掐掉的(场景四的 securityBlocked 布尔由此断言)。
package test.test167.obs;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.stereotype.Component;

@Component
public class RehearsalWatchHandler implements ObservationHandler<Observation.Context> {

    /** 到达管线的演练观测名:只登记 *rehearsal 结尾的名字,其余场景的观测不进名单(输出不受污染) */
    // 为什么用 Deque 不用 List:演练量大时从队头淘汰(CAP 防御),队尾追加——
    // 快照按登记序输出,顺序本身就是证据("谁先到管线")
    private final Deque<String> watched = new ArrayDeque<>();

    /** 上限防御:演练名单最多留 16 条,满了丢最旧——观测代码不许被自己撑爆 */
    private static final int CAP = 16;

    @Override
    public boolean supportsContext(Observation.Context context) {
        return true;   // 认领一切:观察哨要看见"所有"到达管线的观测,过滤只针对登记名单
    }

    @Override
    public void onStart(Observation.Context context) {
        // onStart 才登记(不用 onStop):Predicate 掐掉的观测连 start 都到不了——
        // 哨兵要证的是"到了管线没有",start 信号比 stop 更贴近"管线入口"
        // getName() 是 Observation.Context 的实证方法(01 关规格):观测一出生名字就在
        if (context.getName().endsWith("rehearsal") && watched.size() >= CAP) {
            watched.pollFirst();   // 满员先让位再登记,演练量小基本走不到这
        }
        if (context.getName().endsWith("rehearsal")) {
            watched.addLast(context.getName());
        }
    }

    /** 哨兵名单快照:场景四据此断言"谁到了管线、谁被掐在源头" */
    public List<String> snapshot() {
        return List.copyOf(watched);
    }

    /** 每次演练前清名单:重复 curl 同一端点输出逐字相同(名单只反映本轮) */
    public void reset() {
        watched.clear();
    }
}
```

两级保险丝配置全文（GovernanceConfig——§7.5 的原版三 Bean）：

```java
// test/test167/config/GovernanceConfig.java —— 两级基数保险丝(篇 §7.5 的机器版,场景四演练对象)
// 第一层 ObservationPredicate:观测产生处就掐掉(省 CPU);第二层 MeterFilter:登记时兜底(基数天花板
// + 高基数禁区标签一票 deny)。两层分工与篇 §7.5 一致:Predicate 掐源头,MeterFilter 兜登记,工业系统两级都要。
package test.test167.config;

import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class GovernanceConfig {

    /** 第一层:名字带 spring.security 前缀的观测从源头不产生(NOOP,Handler 回调 0 次)——
     *  场景四 Part A 用观察哨断言"掐掉的名单里没有它" */
    @Bean
    public ObservationPredicate noiseFilter() {
        return (name, context) -> !name.startsWith("spring.security");   // 噪声观测不进管线
    }

    /** 第二层之一:同名指标 tag 组合数超限 → 之后的新组合一律拒绝(基数天花板)——
     *  演练名 fuse.tenant.tokens 的 tenant 标签限 3 个取值:场景四 Part B 第 4 个(t4)被拒 */
    @Bean
    public MeterFilter fuseCeiling() {
        return MeterFilter.maximumAllowableTags("fuse.tenant.tokens", "tenant", 3, MeterFilter.deny());
    }

    /** 第二层之二:任何想带 device.id 进指标的 meter 一律 deny(编号是高基数禁区)——
     *  场景四 Part C 的 device.id 演练走这条;与 maximumAllowableTags 独立生效,谁先命中都拦得住 */
    @Bean
    public MeterFilter denyDeviceIdTag() {
        return MeterFilter.deny(id -> id.getTag("device.id") != null);
    }
}
```

控制器全文：

```java
// test/test167/controller/FuseLabController.java —— 场景四:基数熔断演练台——两级保险丝的现场验证
// 业务现场:运维评审"谁能往指标系统里塞标签"。本端点一回合演三件事:
// ① ObservationPredicate 掐源头(演练观测名进没进管线,观察哨说了算);
// ② maximumAllowableTags 基数天花板(第 4 个取值被拒);
// ③ device.id 高基数禁区一票 deny(对照名正常注册)。
// 全部断言是"存在性布尔"与"名单内容",不依赖计数绝对值——重复 curl 输出逐字相同。
package test.test167.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test167.obs.RehearsalWatchHandler;

@RestController
@RequestMapping("/test167")
public class FuseLabController {

    private final MeterRegistry meters;

    private final ObservationRegistry observations;

    /** 观察哨:记录到达管线的演练观测名——Predicate 掐没掐,名单说了算 */
    private final RehearsalWatchHandler watch;

    public FuseLabController(MeterRegistry meters, ObservationRegistry observations, RehearsalWatchHandler watch) {
        this.meters = meters;
        this.observations = observations;
        this.watch = watch;
    }

    /** 基数熔断演练:三层实验一回合跑完,布尔断言逐项给结论 */
    @GetMapping("/fuse/rehearse")
    public Mono<Map<String, Object>> rehearse() {
        return Mono.fromCallable(() -> {
            // ── Part A:Predicate 掐源头——先清哨兵名单,两条演练观测一真一"噪声" ──
            // 先 reset 再观测:名单只反映本轮,重复 curl 输出逐字相同的保险在这里
            // createNotStarted(name, registry) 两参形态(02 关同款):手动开观测的正道,
            // observe(Supplier) 包住业务负载自动 start/stop——演练观测与真观测同一条管线
            String bizPayload = Observation.createNotStarted("fuse.biz.rehearsal", observations)
                    .observe(() -> "业务演练负载");                 // 正常业务名:照常进管线,哨兵登记它
            Observation.createNotStarted("spring.security.rehearsal", observations)
                    .observe(() -> "噪声演练负载");                 // spring.security 前缀:Predicate 判 false → NOOP
            List<String> watchedNames = watch.snapshot();
            // 两个布尔分开设:bizObserved 证"哨兵在工作"(否则名单空也算 blocked 通过——假阴性),
            // securityBlocked 才是"掐源头"的结论——单看一个布尔,演练台自己就是坏的
            boolean bizObserved = watchedNames.contains("fuse.biz.rehearsal");
            boolean securityBlocked = watchedNames.stream().noneMatch(n -> n.startsWith("spring.security"));
            // ── Part B:基数天花板——fuse.tenant.tokens 的 tenant 标签限 3 个取值(GovernanceConfig) ──
            // t1..t4 用 LinkedHashMap 记:登记序就是演练序,"前 3 放行第 4 拒"读起来才顺
            // (HashMap 迭代序未定义,结论一样但讲述乱了)
            Map<String, Boolean> tenantRegistered = new LinkedHashMap<>();
            for (String t : List.of("t1", "t2", "t3", "t4")) {
                // 超限后的新组合交给 deny:counter() 静默返回 noop,Meter 不进 registry(不抛错)
                meters.counter("fuse.tenant.tokens", "tenant", t).increment(1);
                tenantRegistered.put(t, meters.find("fuse.tenant.tokens").tag("tenant", t).counter() != null);
            }
            boolean ceilingHeld = !tenantRegistered.get("t4") && tenantRegistered.get("t3");
            // ── Part C:高基数禁区——带 device.id 的 meter 一票 deny;对照名(无禁区标签)正常注册 ──
            // Part C 的对照结构:先证"带 device.id 的被拒",再证"无禁区标签的正常注册"——
            // 只有前者可能是 registry 坏了,两个布尔合起来才坐实"专掐 device.id"
            meters.counter("fuse.device.demo", "device.id", "SN-20260801").increment(1);
            boolean deviceDenied = meters.find("fuse.device.demo").meter() == null;
            meters.counter("fuse.clean.demo").increment(1);
            boolean cleanRegistered = meters.find("fuse.clean.demo").meter() != null;
            Map<String, Object> body = new LinkedHashMap<>();
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            body.put("watchedNames", watchedNames);
            body.put("bizObserved", bizObserved);
            body.put("securityBlocked", securityBlocked);
            body.put("tenantRegistered", tenantRegistered);
            body.put("ceilingHeld", ceilingHeld);
            body.put("deviceDenied", deviceDenied);
            body.put("cleanRegistered", cleanRegistered);
            body.put("bizPayload", bizPayload);
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证（一回合三层实验）：

```bash
curl -s "http://localhost:$PORT/test167/fuse/rehearse"
```

预期输出（布尔与名单逐字节可复现）：

```text
{"watchedNames":["fuse.biz.rehearsal"],"bizObserved":true,"securityBlocked":true,"tenantRegistered":{"t1":true,"t2":true,"t3":true,"t4":false},"ceilingHeld":true,"deviceDenied":true,"cleanRegistered":true,"bizPayload":"业务演练负载"}
```

指标清单比对（被拒的 meter 不在清单里——deny 静默，靠清单取证）：

```bash
curl -s "http://localhost:$PORT/actuator/metrics" | tr ',' '\n' | grep -E '"(fuse|gen_ai|agent\.)'
```

预期输出（有 `fuse.tenant.tokens`/`fuse.clean.demo`/`fuse.biz.rehearsal`，**没有** `fuse.device.demo`——高基数禁区一票 deny 生效且不抛错）：

```text
{"names":["agent.token.cost"
"agent.tool.latency"
"agent.tool.latency.histogram"
"fuse.biz.rehearsal"
"fuse.biz.rehearsal.active"
"fuse.clean.demo"
"fuse.tenant.tokens"
"gen_ai.client.operation"
"gen_ai.client.operation.active"
"gen_ai.client.token.usage"
```

判读要点：

1. **`watchedNames` 只有 `fuse.biz.rehearsal` 是"掐源头"的机器证据**：`spring.security.rehearsal` 被 Predicate 判 false → NOOP 观测，Handler 回调 0 次——哨兵名单里少了它，就是省 CPU 的第一层在工作；
2. **`tenantRegistered` 的 t1/t2/t3=true、t4=false 是基数天花板的现场**：前 3 个取值放行、第 4 个交给 deny——`maximumAllowableTags` 的第 4 参换成 `allow()` 时这里会变 4 个 true（只告警不拦截的对照，正文 §7.5 规格卡）；
3. **`deviceDenied=true` + `cleanRegistered=true` 合起来才构成证据**：只证前者可能是 registry 坏了，对照名正常注册才坐实"专掐 device.id"；
4. **deny 静默是双刃剑**：不抛错意味着业务无感（可用性优先），但也意味着错配零告警——工业系统的落法是配上线后跑一次本场景的清单比对，把"保险丝真的在"变成验收项；
5. **演练名是刻意起的**：`spring.security.rehearsal` 踩的是 Predicate 的前缀规则，`fuse.biz.rehearsal` 是正常业务名形态——名字本身就是实验变量。

---

#### 场景五：值班达标率·告警契约的执行判据——95% 踩线 PASS 与破线 ALERT

**业务现场**：与业务方签了"巡检类工具达标率 ≥95%，破线转排查"的契约，值班系统要按它自动判读。
**痛点**：达标率靠人肉拼 Excel 判，值班夜里判不出来；判定口径含不含 95% 本身都有歧义。
**落点**：§7.4"SLO 的意义不在看数字，在把质量要求变成可告警的契约"的可执行形态——固定批次演练（快档 50ms×19 + 慢档 2500ms×1 → 95.0% 踩线 PASS；strict 档 18+2 → 90.0% 破线 ALERT），桶计数快照差值 → 达标率 → 契约线判定，**契约线含边界**（`rate >= CONTRACT_RATE`，踩线算达标不误报）。
**设计要点**：与场景二共用同一支 Timer（累计语义），读数必须差值口径才可复现；19/20 与 18/20 都能整除成一位小数（95.0/90.0），无浮点噪音。

控制器全文：

```java
// test/test167/controller/SlaAlertController.java —— 场景五:SLO 达标率告警台账——把"达标率<95% 告警"变成可执行判据
// 业务现场:值班自动化要按契约线判 PASS/ALERT。本端点自己发起一轮固定批次演练(快档×N+慢档×M),
// 用快照差值取本批达标数,算达标率对契约线(95% 含)——normal 档 19/20=95.0% 踩线 PASS,
// strict 档 18/20=90.0% 破线 ALERT;比率两处都能整除,无浮点噪音。
package test.test167.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test167.service.AgentFlowService;
import test.test167.stub.FakeChatModel;
import test.test167.tool.PressureProbeTool;

@RestController
@RequestMapping("/test167")
public class SlaAlertController {

    /** 告警契约线:达标率 95%(含)为达标——篇 §7.4"达标率<95% 触发排查"的可执行形态;
     *  常量单点:契约改了只动这一行,判定布尔/advice/响应体三处跟着走——
     *  契约数字散在判定逻辑里,是告警口径漂移的第一来源 */
    private static final double CONTRACT_RATE = 95.0;

    private final AgentFlowService flowService;

    private final FakeChatModel stub;

    private final MeterRegistry meters;

    private final PressureProbeTool probe;

    public SlaAlertController(AgentFlowService flowService, FakeChatModel stub, MeterRegistry meters,
            PressureProbeTool probe) {
        this.flowService = flowService;
        this.stub = stub;
        this.meters = meters;
        this.probe = probe;
    }

    /** 达标率演练:normal=19 快档+1 慢档(踩线 PASS)/strict=18 快档+2 慢档(破线 ALERT) */
    @GetMapping("/sla/check")
    public Mono<Map<String, Object>> check(@RequestParam(defaultValue = "normal") String mode) {
        return Mono.fromCallable(() -> {
            // 批次计划:20 次探针——strict 档多一枚慢探针,达标率 90% vs 95%,契约判定当场变脸;
            // 批次规模取 20 是刻意的:19/20 与 18/20 都能整除成一位小数(95.0/90.0),
            // 既有"踩线过"又有"明确破"两种教学结果,响应体还没有浮点尾巴
            boolean strict = "strict".equals(mode);
            int slowCount = strict ? 2 : 1;
            List<Long> plan = new ArrayList<>();
            // 计划按"快档在前慢档在后"拼装:与桩剧本(20 轮 tool_calls)按序配对,
            // 顺序无所谓对错但两份清单的长度必须相等——差值口径的隐含契约
            for (int i = 0; i < 20 - slowCount; i++) {
                plan.add(50L);       // 快档 50ms:稳落 le_0.5s 桶
            }
            for (int i = 0; i < slowCount; i++) {
                plan.add(2500L);     // 慢档 2500ms:稳落"超 2s"区
            }
            probe.setPlan(plan);
            // 快照 BEFORE → 差值口径:同一支 Timer 被场景二/五共用,累计值不可直接比,差值才是本批;
            // 直查历史不影响判定(第一次跑也是差值),这是"同一支表多场景共用"的唯一安全读法
            Timer timer = meters.find("agent.tool.latency").timer();
            long totalBefore = timer.count();
            long withinBefore = (long) timer.histogramCountAtValue(TimeUnit.SECONDS.toNanos(2));
            // 剧本 21 轮:20 轮 tool_calls + 1 轮汇总
            List<ChatResponse> script = new ArrayList<>();
            for (int i = 1; i <= 20; i++) {
                script.add(stub.toolCall("pressure_probe", new PressureProbeTool.ProbeArgs()));
            }
            script.add(stub.text("达标率演练完成：20 项巡检回执齐。"));   // 第 21 轮:汇总直答
            stub.script(script);
            // 21 个剧本件一次入队:20 轮工具决定 + 1 轮汇总——多一轮少一轮都会让
            // 最后的兜底答复漏出来,演练结果就混进"剧本耗尽"的噪音
            flowService.run("值班达标率演练：连续巡检 20 项。");
            long batchCalls = timer.count() - totalBefore;
            long batchWithin = (long) timer.histogramCountAtValue(TimeUnit.SECONDS.toNanos(2)) - withinBefore;
            // 达标率:19/20 与 18/20 都能整除成一位小数——95.0 与 90.0,无浮点噪音
            // 先乘 100 再除:batchWithin*100 对 int 精确,除完恰是一位小数——运算顺序错一位
            // 就可能出 94.99999... 这类浮点尾巴,判定布尔跟着翻
            double rate = batchWithin * 100.0 / batchCalls;
            boolean pass = rate >= CONTRACT_RATE;   // 契约线含边界:踩线算达标,告警不误报
            Map<String, Object> body = new LinkedHashMap<>();
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            body.put("mode", mode);
            body.put("batchCalls", batchCalls);
            body.put("batchWithinSlo", batchWithin);
            body.put("ratePercent", rate);
            body.put("contractRate", CONTRACT_RATE);
            body.put("verdict", pass ? "PASS" : "ALERT");
            // advice 与 verdict 联动:ALERT 的排查方向(超线桶)指向场景二的桶计数——
            // 告警契约的闭环是"判得出 + 指得了去哪看",不是只喊一声
            body.put("advice", pass ? "达标线守住了，台账记一笔即可" : "达标率破线：按预案转排查——先看超线桶里的慢探针档位");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证（两档演练，每档约 3.5s）：

```bash
curl -s "http://localhost:$PORT/test167/sla/check"
curl -s "http://localhost:$PORT/test167/sla/check?mode=strict"
```

预期输出（95.0 踩线 PASS / 90.0 破线 ALERT，逐字节可复现）：

```text
{"mode":"normal","batchCalls":20,"batchWithinSlo":19,"ratePercent":95.0,"contractRate":95.0,"verdict":"PASS","advice":"达标线守住了，台账记一笔即可"}
```

```text
{"mode":"strict","batchCalls":20,"batchWithinSlo":18,"ratePercent":90.0,"contractRate":95.0,"verdict":"ALERT","advice":"达标率破线：按预案转排查——先看超线桶里的慢探针档位"}
```

判读要点：

1. **`ratePercent=95.0, verdict=PASS` 把"含不含边界"钉死了**：`rate >= CONTRACT_RATE` 让踩线算达标——告警误报是值班疲劳的第一来源，边界口径必须写进代码而不是写进 PPT；
2. **`verdict=ALERT` 的 advice 给的是排查方向不是空话**："先看超线桶里的慢探针档位"——桶计数（场景二）直接回答"超线的都是谁"，这就是 §7.6 四条出口里"指标做治理"的闭环形态；
3. **差值口径让场景二/五共用 Timer 不串账**：同一支 `agent.tool.latency` 被两个场景累计，绝对值谁比谁都错——快照差值把"本批"从累计里干净地切出来；
4. **契约线是签出来的不是算出来的**：95% 是合同数字，代码只是执行它——改契约线只改 `CONTRACT_RATE` 一处，判定/建议/台账全跟着走；
5. **与 11 夹 19 篇（高可用）的分工**：那边讲 RTO/RPO 与灾备演练，这边讲"工具耗时达标率"这一个 SLI 的判读自动化——SLO 的 S（指标）在本篇，L（链路）在 06 关，O（目标）在合同。

---

#### 场景六：平台工程·治理方案评审器——决策表的代码化

**业务现场**：平台工程团队每周收到"要不要写指标代码"的评审请求，每个需求都要裁"内置直查还是自建、哪种指标、红线是什么"。
**痛点**：同一个需求有人内置直查有人狂写 Handler，评审变成各说各话；红线散在聊天记录里，新人抄不全。
**落点**：§7.8 决策表的**逐行代码化**——场景码进、方案卡出（方案/本篇落点/直查出口/红线清单），未知码失败关闭（提示支持的取值，不瞎编方案）。
**设计要点**：纯逻辑零观测零模型——评审器自己不产生任何指标（评审工具要是对指标系统有副作用，演示本身就违反了它宣讲的纪律）；`List.of` 保登记序（`Set.of` 迭代序未定义，提示文案会跨冷启动变脸）。

控制器全文：

```java
// test/test167/controller/ReviewController.java —— 场景六:指标治理方案评审器——§7.8 决策表的代码化
// 业务现场:新需求来了"要不要写指标代码、写哪种"。评审器把决策表装进 switch:
// 输入场景码 → 方案路由(不写代码/自写计数器/Timer+SLU/两层熔断) + 本篇落点 + 各自红线。
// 纯逻辑零观测零模型,LinkedHashMap 保卡片键序——重复 curl 输出逐字相同。
package test.test167.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test167")
public class ReviewController {

    /** 支持的场景码清单:未知码失败关闭(提示支持的取值,不瞎编方案)——
     *  List 保登记序(Set.of 迭代序未定义,提示文案会跨冷启动变脸);
     *  登记序对齐 §7.8 决策表的行序:内置→自写→Timer→租户变体→熔断,
     *  表的顺序就是评审的推荐顺序 */
    private static final List<String> SUPPORTED = List.of(
            "free_built_in", "gateway_billing", "capacity_slo", "tenant_bill", "cardinality_guard");

    /** 评审入口:GET 即查表——评审器是只读服务,对指标系统零副作用 */
    @GetMapping("/review/check")
    public Mono<Map<String, Object>> check(@RequestParam String scenario) {
        // 纯查表也走 boundedElastic:出口统一是"返回 Mono"——评审器保持与其它场景同一的
        // 响应式形态,读者从 curl 到代码看到的管线形状不变
        return Mono.fromCallable(() -> this.review(scenario)).subscribeOn(Schedulers.boundedElastic());
    }

    /** 决策表查表:场景码 → 方案卡(方案/本篇落点/出口/红线)——§7.8 表格的逐行代码化;
     *  switch 而非 Map<码,卡>:每个 case 里可以现算(拼支持清单),纯查表结构装不下这个 */
    private Map<String, Object> review(String scenario) {
        Map<String, Object> card = new LinkedHashMap<>();
        // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
        // 卡片自述三件套(方案/落点/红线)都在 case 里填——本方法只统一铺 matched 与场景码
        card.put("scenario", scenario);
        // matched 先行:未知码的卡里只有 matched=false + 支持清单,没有方案字段——
        // "失败关闭"不只是返回错误,连"半张方案卡"都不给(半对半错的卡最害人)
        boolean matched = SUPPORTED.contains(scenario);
        card.put("matched", matched);
        switch (scenario) {
            case "free_built_in" -> {
                // 决策表第一行:LLM 耗时/基础 token——不写代码
                card.put("plan", "不写代码：ChatModelMeterObservationHandler 自动装配 + /actuator/metrics 直查");
                card.put("anchor", "§7.2");
                card.put("exit", "GET /actuator/metrics/gen_ai.client.token.usage");
                card.put("redLines", List.of("内置维度是模型/供应商——业务归因要另写计数器", "usage 缺失的轮次内置指标静默零增量"));
            }
            case "gateway_billing" -> {
                // 决策表第二行:成本归因到业务维度
                card.put("plan", "自定义 Handler + 低基数标签计数器（agent.token.cost 形态）");
                card.put("anchor", "§7.3");
                card.put("exit", "GET /actuator/metrics/agent.token.cost?tag=type:prompt");
                card.put("redLines", List.of("标签只允许可枚举值——时间戳/设备编号是高基数禁区", "getPromptTokens() 可 null，先判空再 increment"));
            }
            case "capacity_slo" -> {
                // 决策表第三行:延迟达标率——exit 指到 .histogram(场景二实证的分桶直查口径)
                card.put("plan", "Timer + serviceLevelObjectives + publishPercentileHistogram");
                card.put("anchor", "§7.4");
                card.put("exit", "GET /actuator/metrics/agent.tool.latency（分桶计数）");
                card.put("redLines", List.of("Timer 建一次就够——@PostConstruct 注册，别在请求路径上反复 build", "Context 无 getDuration()——onStart/onStop 计时范式"));
            }
            case "tenant_bill" -> {
                // 决策表第二行的租户变体:归因维度选档位——anchor 双落点(§7.3 归因 + §7.5 基数纪律)
                card.put("plan", "归因维度选档位（tier）不选租户号——租户号明细走台账落库不进指标标签");
                card.put("anchor", "§7.3 + §7.5");
                card.put("exit", "GET /actuator/metrics/gateway.tenant.tokens?tag=tier:tier-pro");
                card.put("redLines", List.of("租户号随开户新增=基数无上界", "未登记租户失败关闭，不路由不记账"));
            }
            case "cardinality_guard" -> {
                // 决策表第四行:防基数爆炸
                card.put("plan", "ObservationPredicate 掐源头 + MeterFilter 兜登记（maximumAllowableTags + deny 禁区标签）");
                card.put("anchor", "§7.5");
                card.put("exit", "演练端点 + /actuator/metrics 清单比对（被拒的 meter 不在清单里）");
                card.put("redLines", List.of("两层缺一不可——Predicate 省 CPU，MeterFilter 是最后防线", "deny 静默不抛错——靠清单与布尔断言验证"));
            }
            // default 失败关闭:评审器自己先守"不编造"——未知码宁可返回支持清单也不猜一个方案
            default -> card.put("advice", "未支持的场景码——支持的取值：" + SUPPORTED);
        }
        return card;
    }
}
```

验证（四个代表场景码 + 一个未知码）：

```bash
curl -s "http://localhost:$PORT/test167/review/check?scenario=free_built_in"
curl -s "http://localhost:$PORT/test167/review/check?scenario=gateway_billing"
curl -s "http://localhost:$PORT/test167/review/check?scenario=nope"
```

预期输出（方案卡逐字节可复现）：

```text
{"scenario":"free_built_in","matched":true,"plan":"不写代码：ChatModelMeterObservationHandler 自动装配 + /actuator/metrics 直查","anchor":"§7.2","exit":"GET /actuator/metrics/gen_ai.client.token.usage","redLines":["内置维度是模型/供应商——业务归因要另写计数器","usage 缺失的轮次内置指标静默零增量"]}
```

```text
{"scenario":"gateway_billing","matched":true,"plan":"自定义 Handler + 低基数标签计数器（agent.token.cost 形态）","anchor":"§7.3","exit":"GET /actuator/metrics/agent.token.cost?tag=type:prompt","redLines":["标签只允许可枚举值——时间戳/设备编号是高基数禁区","getPromptTokens() 可 null，先判空再 increment"]}
```

```text
{"scenario":"nope","matched":false,"advice":"未支持的场景码——支持的取值：[free_built_in, gateway_billing, capacity_slo, tenant_bill, cardinality_guard]"}
```

判读要点：

1. **`anchor` 字段把方案钉回正文**：评审结论不是"信我"，是"§7.2/§7.3/§7.4/§7.5 的哪一行"——决策表代码化的价值在**可追溯**，不在自动化本身；
2. **`redLines` 是每条方案自带的禁区清单**：内置直查的红线是"业务归因不够用"，自写计数器的红线是"标签只允许可枚举值"——红线跟方案走，不跟团队记忆走；
3. **`matched=false` 是失败关闭**：未知码返回支持清单而非猜一个方案——评审工具自己先守"不编造"的纪律；
4. **五个场景码恰好是 §7.8 决策表的四行 + 租户变体**：需求变了先改表再改代码——评审器的维护成本就是一张表的维护成本。

---

❓ **一问自查**：六个场景各自把指标治理的哪条纪律钉成了机器证据？（判据：场景一 → 双出口对账 `doubleExitMatch=true`，同一份 usage 内置/自写两管线各自成立，`type=prompt/completion` 分维度收口；场景二 → 桶计数被延时计划钉死 3/4/1，直查走 `agent.tool.latency.histogram` 的 `le` 标签而非 Timer 本体；场景三 → 归因维度选档位不选租户号，`builtinCarriesTier=true` 证免费指标免费跟上，未登记租户 400 失败关闭；场景四 → 哨兵名单缺 `spring.security.rehearsal` = Predicate 掐源头，t4=false = 基数天花板，`deviceDenied` + `cleanRegistered` 合证专用 deny；场景五 → 95.0 踩线 PASS / 90.0 破线 ALERT，契约线含边界写进代码；场景六 → 决策表逐行代码化，方案卡带落点与红线，未知码失败关闭。一句话收束：**Token 数可桩定、桶边界可对账、保险丝可演练——指标治理的全部结论都要能在 `/actuator/metrics` 里当面取证。**）

## 7.11 适用场景与不适用场景

**✅ 适用场景**：

- Token 成本归因——自定义 Handler 把 usage 按 `type=prompt/completion` 低基数标签进 counter，`/actuator/metrics` 直查、按维度分摊；
- 工具耗时定达标线——Timer + `serviceLevelObjectives` + 直方图分桶，"P99 超 2s 告警、达标率 < 95% 排查"从口号变成可查指标；
- 防高基数标签打爆指标系统——ObservationPredicate 掐源头 + MeterFilter 兜登记，两级保险丝缺一不可；
- 零安装学指标本体——MeterRegistry + `/actuator/metrics` HTTP 直查，将来接 Prometheus 业务代码零改动；
- 写计时类 Handler——Context 无 `getDuration()`（铁律），onStart 放 nanoTime、onStop 取差值的正确姿势。

**❌ 不适用场景**：

- 把设备编号/完整时间戳当指标标签——1 万台设备 × N 类工具 = 基数爆炸，deny 兜底之前先在源头遵守纪律；
- 排查单次请求的因果细节——指标是聚合视角，单次排障走 console/事件流/trace 四出口中的另外三条；
- usage 缺失时强行计量——流式中断/出错时 usage 可能为 null，观测代码必须先判空（不许崩）；
- 用进程内 AtomicLong 做生产计数——多实例各自为政，"一处注册处处可查"必须走 MeterRegistry；
- 本阶段强上 Prometheus+Grafana——零安装路线知识点一个不少，后端只是加一个 registry 依赖的可插拔替换。

## 7.12 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| MeterRegistry | 指标本体：注册/聚合/导出，"指标的 SLF4J"，后端可插拔 |
| ChatModelMeterObservationHandler | 免费内置：actuator 在即自动装配 LLM token/耗时指标，零代码 |
| agent.token.cost | 成本归因计数器：type=prompt/completion 低基数分维度累计 |
| Timer + SLO | 耗时达标线契约：publishPercentileHistogram + serviceLevelObjectives(0.5s, 2s) |
| ObservationPredicate | 第一层熔断：观测产生处掐噪声（省 CPU），Boot 自动收集所有 Predicate Bean |
| MeterFilter | 第二层熔断：maximumAllowableTags 基数天花板 + deny 高基数 meter |
| Context 计时范式 | ctx.put(START_NANOS) / ctx.get() 差值——Context 无 getDuration()（铁律） |
| 四条出口 | console 看单次、事件流看过程、trace 查因果、指标做治理——同一套 Handler 机制的四种投影 |

### 合上书自测（先答再回正文核对）

1. `meters.counter("agent.token.cost", "type", "prompt")` 连调两次，会注册两个 Meter 还是一个？判断依据是什么？
2. `serviceLevelObjectives` 与 `publishPercentileHistogram` 各自解决什么问题？只配前者，`/actuator/metrics` 里还能看到分桶吗？
3. `maximumAllowableTags` 的四个参数各是什么？第 4 参传 `deny()` 与传 `allow()` 的行为差异？
4. 计时为什么用 `ctx.put(START_NANOS, ...)` 而不是在 Handler 里存成员变量？多请求并发时成员变量会出什么事？
5. `ObservationPredicate` 与 `MeterFilter` 都能"掐"——省 CPU 的是哪层？为什么工业系统两层都要？

**下一篇**：[教程 13-Observation可观测/08-流式响应的观测：stream模式下的span闭合]——前端要打字机效果，流式下观测怎么闭合。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §7.10 企业级应用场景（15 行行业速查总表〔模型网关 LLM 中台计费/电商大促容量保障/多租户 SaaS 成本分摊/平台运维指标系统预算/金融 AI 客服服务等级契约/平台工程治理方案评审/游戏 AI 助手算力成本核算/智能客服外包按坐席结算/保险智能核保时效承诺/医院智能随访预算科目/制造 MES 智能问答值班自动化/法律科技按查询计费/车联网语音助手多供应商对账/政务智能问数预算红线/全行业接 Prometheus 评审——行业+落点组合与 00-06 关场景节零重复，视角 = 指标治理三件套（Token 成本归因/SLO 达标线/基数熔断）的行业映射〕+ 6 场景 × test167 单 Boot 工程一次冷启按序 curl 全跑完：①模型网关 Token 计费台账——免费内置 `gen_ai.client.token.usage` 与自写 `agent.token.cost` 双出口对账，usage 桩定（DefaultUsage 两参构造 total 按和补齐，javap 实证），差值口径 320/230 与 input/output/total 三档 550 逐字对账 + 1 张双出口时序图；②电商大促工具压测——Timer+serviceLevelObjectives(0.5s,2s) 桶计数被延时计划 [100,100,100,800,2500] 钉死 3/4/1，tokenZeroDelta=true 是判空纪律机器版；③多租户 SaaS 成本分摊——归因维度选档位不选租户号（低基数纪律），per-call options 的 model 字段经 DefaultChatModelObservationConvention 读成 gen_ai.request.model 标签（builtinCarriesTier=true 证免费指标免费跟上），账单 long 分整数运算 + 红线 100 分超线给降档建议 + 未登记租户 400 失败关闭；④平台运维基数熔断演练台——三层实验一回合：ObservationPredicate 掐源头（哨兵名单缺 spring.security.rehearsal）、maximumAllowableTags 第 4 取值被拒（t4=false）、device.id 一票 deny（cleanRegistered=true 对照坐实专用 deny），清单比对取证 fuse.device.demo 不在 /actuator/metrics；⑤值班达标率告警契约——95.0 踩线 PASS/90.0 破线 ALERT，契约线含边界写进代码（rate >= CONTRACT_RATE），与场景二共用 Timer 靠快照差值不串账；⑥平台工程方案评审器——§7.8 决策表逐行代码化，方案卡带 anchor 落点与 redLines，未知码失败关闭；零真实 LLM——FakeChatModel 剧本桩只覆写 call(Prompt) 唯一 abstract〔javap 实证〕+ getOptions() 返回 DefaultToolCallingChatOptions，观测包裹与 OpenAiChatModel 同构；实跑取证：五次冷启动（59213/59295/59351/59431/59756——末次为注释充实后复验，行为零变化），两次完整走查全部 JSON 输出逐字节一致 + 同进程重复 curl（含场景三污染后回打场景一）逐字节一致；18 个源码块（pom/yaml/16 java）与 /tmp/test167 盘上文件、19 个输出块与实跑捕获程序化逐字节 diff 全 MATCH；铁律 0 javap/sources 补证：DefaultUsage(Integer,Integer) total 派生、ChatModelMeterObservationHandler.onStop→ModelUsageMetricsGenerator（input/output/total 三 Counter + 低基数键值全带上）、ChatObservationAutoConfiguration 双条件装配（@ConditionalOnClass(ChatModel)+@ConditionalOnBean(MeterRegistry)）、Timer.histogramCountAtValue(long) 累计口径、Search.counters()/counter() 语义、ChatOptions.builder().model + prompt().options(Builder)、Observation.createNotStarted(String,registry).observe(Supplier)、Prompt.getOptions()；**实证新知两条**：⑴ Boot 4.1/actuator 下 publishPercentileHistogram 的分桶挂独立 meter `agent.tool.latency.histogram`（`le` 标签 0.5/2），Timer 本体只有 COUNT/TOTAL_TIME/MAX——`?tag=le:0.5` 打在 Timer 本体 404；⑵ 同名 meter 多套标签组合后 `find().tag().counter()` 单发取数只回第一条（迭代序未定义），读数随漂移静默错数（首跑实抓场景一读数漂移），按维度过滤 `Search.counters()` 再求和才是稳妥读法；**顺带实证修正 4 处预存口径**（多轮实测 + 11 夹 03 篇同源结论）：§7.2 表 `gen_ai.client.operation.duration` 行改 `gen_ai.client.operation`（2.0.0 无 duration 注册方，常量残留，实测 404；Boot 4.1 以观测名自动转 Timer + `.active` meter）、§7.2 查法与预期补 availableTags 实测五组真值、同句预存锚 §7.4→§7.3（按维度拆分实为 §7.3 的 type 标签课题）、§7.7 SLO 桶行直查对象改 `agent.tool.latency.histogram`；原 §7.10-7.11 顺移 §7.11-7.12（篇内自引与全库外部引用三形态残留扫描零越界：§7.10/§7.11/§7.12 全库零引用，对 07 篇的全部 § 锚——01/04/09/11 篇与 09-SpringBoot 夹的 §7.3/§7.5、12 篇两处缩写形 §7.5——均在插入点前）；响应体一律 LinkedHashMap 固定 JSON 键序、提示清单用 List.of（Set.of 迭代序未定义）；篇尾补建变更史（本篇原无）
