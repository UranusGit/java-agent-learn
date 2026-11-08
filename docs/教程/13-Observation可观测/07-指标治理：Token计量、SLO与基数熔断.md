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
| `gen_ai.client.operation.duration` | Timer | `gen_ai.system`、`gen_ai.operation.name` 等 | 模型调用耗时——P95 延迟 SLO 的数据源 |

查法与预期：`curl /actuator/metrics/gen_ai.client.token.usage` 返回 `{"name":"gen_ai.client.token.usage","measurements":[{"statistic":"COUNT","value":<累计 token 数>}],"availableTags":[{"tag":"gen_ai.token.type","values":["input","output","total"]}]}`——字段名 `gen_ai.token.type` 就是 §7.4 按维度拆分的依据。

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
| SLO 桶 | 多调几次后查 `GET /actuator/metrics/agent.tool.latency` | histogram 分桶计数（`getCurrentTime` 落 0.5s 桶内） |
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

## 7.10 适用场景与不适用场景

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

## 7.11 本章总结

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
