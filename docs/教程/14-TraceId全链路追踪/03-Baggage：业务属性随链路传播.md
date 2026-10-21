# Baggage：业务属性随链路传播

> **定位**：traceId 把"链路"串起来了，但排查多租户问题时你还会问："这条链路是**哪个租户/哪个工单/哪个用户**的？"——把业务属性挂在链路上随 traceId 一起流动，就是 Baggage。本关讲透：remote/local 两类字段、MDC 关联（属性进日志）、Baggage 与 tag 的本质区别、以及"Baggage 会被带到下游每一个请求"带来的安全与体积代价。
>
> **读者画像**：完成 00-02 关，准备进入多租户/跨服务场景前的最后一块单机地基。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]。


## 3.1 为什么 tag 不够：tag 与 Baggage 的本质区别

| | tag（02 关） | Baggage |
|--|------------|---------|
| 归属 | **单个 span** 的属性 | **整条 trace** 的属性 |
| 流动 | 不流动，只留在打的那个 span 上 | 随 `traceparent` 之后的专用头**跨 span、跨服务**流动 |
| 落点 | 每个想有的 span 都得自己打 | 下游任何 span 随时读，无需重新传参 |
| 典型用途 | 状态/结果（`tool.result=ok`） | 身份/上下文（`tenant-id`、`order-id`） |

一句话：**tag 是"这个 span 的备忘"，Baggage 是"整条链路的行李"**。你要在工具里知道 tenantId、又不想给每个方法加参数一路透传——Baggage 就是干这个的。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 一次链路
        A["HTTP 入口<br/>放进 baggage: tenant=plant-a"] --> B["ChatClient span"]
        B --> C["LLM span<br/>读取 baggage ✓"]
        B --> D["Tool span<br/>读取 baggage ✓<br/>tag 写 tenant 也行"]
    end
    A -.->|"跨服务后（05关）<br/>baggage 头继续随行"| E["下游服务 span<br/>读取 baggage ✓"]
```

## 3.2 配置：三组字段键（配置元数据实证）

Boot 4.1（`spring-boot-micrometer-tracing` 模块）的 baggage 配置键（含默认值）：

```yaml
# application-observation.yml（本关完整配置；接 01 关的 sampling 段）
management:
  tracing:
    sampling:
      probability: 1.0
    baggage:
      remote-fields:      # ★ 跨服务随 header 流动的行李（W3C 下同名 header）
        - tenant-id
        - work-order-id
      local-fields:       # ★ 只在本服务内流动、不出网关的行李
        - internal-debug-flag
      correlation:
        enabled: true     # 默认即 true：baggage 进 MDC
        fields:           # ★ 哪些字段进 MDC（= 进日志方括号后面）
          - tenant-id
```

**baggage 配置键规格**（spring-boot-micrometer-tracing 4.1.0 配置元数据实证；表中 `…` 前缀均为 `management.tracing`）——这张表回答"五个 baggage 键各管什么、默认开还是关"：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `…baggage.enabled` | `Boolean` | `true` | baggage 能力总开关 |
| `…baggage.remote-fields` | `List<String>` | 空 | 跨服务白名单：列出的字段才随 HTTP header 出门 |
| `…baggage.local-fields` | `List<String>` | 空 | 仅本服务内流动、不出网关的字段 |
| `…baggage.correlation.enabled` | `Boolean` | `true` | baggage ↔ MDC 关联总开关（进日志的前提） |
| `…baggage.correlation.fields` | `List<String>` | 空 | 哪些字段写入 MDC（进日志） |
| `…baggage.tag-fields` | `List<String>` | 空 | 哪些字段同时作为 tag 落到每个 span 上（3.4 展开） |

三个易错点：

- **`correlation.fields` 不配则日志里看不见**：`correlation.enabled=true` 只是总开关，哪些字段进 MDC 由 `fields` 枚举。想"处处可见"就显式列出。
- **remote-fields 是白名单不是声明**：没列进来的字段不随请求头出门——这是安全边界（3.5）。
- **字段名规范**：W3C 传播要求 header 名合法（小写连字符），`tenant-id` 合规，`tenantId` 不合规。

配好 `tenant-id` 进 MDC 后，日志变成：

```text
INFO [demo01,64f8a1c2...,aa11...] d.d.tools.TimeTool - 开始调用工具  {tenant-id=plant-a}
```

## 3.3 代码：写入、读取、作用域

Baggage API 在 `Tracer`（继承 `BaggageManager`，javap 实证）：`createBaggage(name)`、`createBaggageInScope(name, value)`（default 方法）、`getBaggage(name)`。写入时机 = 链路入口（这里用一个 WebFilter 模拟网关放行李；生产里就是网关/鉴权过滤器干这事）：

```java
// src/main/java/demo/demo01/obs/TenantBaggageFilter.java（本关完整版，新建 obs 包）
package demo.demo01.obs;

import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(-200)   // ★ 早于业务过滤器执行：行李要先上车
public class TenantBaggageFilter implements WebFilter {

    private final Tracer tracer;

    public TenantBaggageFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // ★ 模拟鉴权后得到租户；生产从 token/租户解析器获取
        String tenant = exchange.getRequest().getHeaders().getFirst("X-Tenant-Id");
        if (tenant == null) {
            tenant = "plant-a";
        }
        // ★ createBaggageInScope(name, value)：写入并使其在当前作用域可读
        //   WebFlux 下配合 Hooks.enableAutomaticContextPropagation 跨算子保持
        try (var baggage = tracer.createBaggageInScope("tenant-id", tenant)) {
            return chain.filter(exchange);
        }
    }
}
```

**Baggage API 规格**（javap 实证，micrometer-tracing 1.7.0；`Tracer extends BaggageManager`，所以 tracer 直接就是行李管理员）——这张表回答"写入/读取方法的真实签名、返回类型、什么时候是 `null`"：

| 方法签名 | 返回值 | 空值/作用域语义 |
|---------|--------|---------------|
| `createBaggageInScope(String name, String value)` | `BaggageInScope`（**`implements Closeable`**，所以 try-with-resources 能包住它） | 写入并当场生效于当前作用域，离开 scope 前可读 |
| `getBaggage(String name)` | `Baggage` | **字段不存在时返回 `null`**——读取前必须判空（下面 TimeTool 的读法正是这个形态） |
| `BaggageView.get()` | `String` | 字段在但没有值时为 `null` |
| `BaggageView.name()` | `String` | 字段名回读 |
| `Baggage.set(String value)` | `Baggage`（可链式） | 对已存在的 baggage 字段改值 |

下游任意位置读取（TimeTool 里加读法；完整文件 = 02 关 2.2 版本 + 下面这行日志）：

```java
            // ★ 读取 baggage：getBaggage(name).get()；无值时为 null（javap 实证 BaggageView.get()）
            String tenant = tracer.getBaggage("tenant-id") == null
                    ? "(no-baggage)" : tracer.getBaggage("tenant-id").get();
            log.info("本工具执行于租户 {}", tenant);
```

ApplicationDemo01 需要 Reactor 自动传播（教程 13-Observation可观测/06-Trace链路 同款，完整文件）：

```java
// src/main/java/demo/demo01/ApplicationDemo01.java（本关完整版）
package demo.demo01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication
public class ApplicationDemo01 {

    static void main(String[] args) {
        Hooks.enableAutomaticContextPropagation();   // ★ Reactor Context ↔ ThreadLocal 桥，baggage 跨算子不断
        SpringApplication.run(ApplicationDemo01.class, args);
    }
}
```

### 验证（curl）

```bash
curl -X POST "http://localhost:8080/chat" \
  -H "X-Tenant-Id: plant-b" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "message=现在几点了"
```

预期：① 日志尾部 `{tenant-id=plant-b}`；② 工具日志打出"本工具执行于租户 plant-b"；③ 换 `plant-a` 重试，值跟着变——**全链路没给任何业务方法加参数**。

## 3.4 进 span：让下游每个 span 都带 tenant tag

Baggage 默认只进 MDC/日志，不自动变 tag。想让**每个 span** 都带 `tenant-id` tag（导出端能按租户过滤，07 关多租户治理依赖它），用 `tag-fields`：

```yaml
management:
  tracing:
    baggage:
      tag-fields:        # ★ 这些 baggage 字段同时作为 tag 落到 span 上
        - tenant-id
```

（配置元数据实证：`management.tracing.baggage.tag-fields` 真实存在。）`work-order-id` 就**不要**进 tag-fields——工单号近乎无限枚举，进 tag 就是基数爆炸（[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] 基数熔断同理）。

### 3.4.1 多租户归因实战：把租户维度打进指标

`tag-fields` 解决的是 **trace/存储侧**的按租户过滤（每个导出 span 带 tenant tag，08 关宽表、09 关归因 SQL 消费）。但**指标侧是另一个世界**：Micrometer 指标不读 span tag——`/actuator/metrics` 里查不到"按租户拆分的延迟"，除非你自己把行李的值打成指标 tag。这正是 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] 立下的分工：内置指标维度是模型/供应商（"哪个模型烧了多少"），**业务归因维度要自己写**（"哪个租户烧了多少、慢在哪"）。

最小实现是一个新 WebFilter：入口读一次行李、出口打成指标 tag——不改任何业务代码，归因维度立刻可查。

```java
// src/main/java/demo/demo01/obs/TenantLatencyFilter.java（本节新增，与 TenantBaggageFilter 同包）
package demo.demo01.obs;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.Baggage;
import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * 按租户归因的请求计时器：入口读一次行李，出口打成指标 tag。
 * 为什么用过滤器而不是改 controller：归因是横切关注点——业务代码不为"可观测"买单，
 * 可观测组件自己挂在过滤器链上，跟 TenantBaggageFilter 一个挂法。
 */
@Component
@Order(-100)   // ★ 晚于 TenantBaggageFilter(-200)：行李先上车，本过滤器才读得到
public class TenantLatencyFilter implements WebFilter {

    /** 兜底哨兵：读不到行李时的固定值——不是垃圾值，是"行李没跟上"的可查询证据（3.5.1） */
    public static final String UNATTRIBUTED = "UNATTRIBUTED";

    private final Tracer tracer;
    private final MeterRegistry registry;

    public TenantLatencyFilter(Tracer tracer, MeterRegistry registry) {
        this.tracer = tracer;
        this.registry = registry;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // ★ 入口读一次攥进局部变量：此刻还在 TenantBaggageFilter 画的作用域里，必读得到。
        //   不要等 doFinally 再读——那时线程/作用域都可能换了（3.5.1 丢失面），
        //   "指标里租户偶发 UNATTRIBUTED"的第一大来源就是出口重读
        String tenant = currentTenantOrFallback();
        Timer.Sample sample = Timer.start(registry);   // javap 实证：Timer.start(registry) 返回 Timer.Sample
        return chain.filter(exchange)
                .doFinally(signal -> {
                    // doFinally 在 complete/error/cancel 三种信号下都执行——客户端中途断连（cancel）也计得进
                    sample.stop(Timer.builder("agent.chat.latency")
                            .description("按租户归因的对话请求耗时")
                            .tag("tenant", tenant)
                            .register(registry));      // Registry 按 name+tags 幂等去重，重复 register 不会重复建序列
                });
    }

    /** 读行李的标准防御写法：两级判空（字段不存在 → null；字段在但无值 → get() 也为 null，见 3.3 规格表） */
    private String currentTenantOrFallback() {
        Baggage baggage = tracer.getBaggage("tenant-id");
        String value = baggage == null ? null : baggage.get();
        return value == null || value.isBlank() ? UNATTRIBUTED : value;
    }
}
```

一个与 13/07 的形态差异值得点破：13/07 的 `agent.tool.latency` 是"**启动时预建一个 Timer 存字段**"（tag 固定，builder 链只跑一回）；本节是"**每请求动态 tag**"（租户值随请求变，只能每次 `builder→register`，靠 Registry 的幂等去重兜住）。**判据：tag 是静态的→预建；tag 是动态的→每请求 builder→register，但动态值的值域必须低基数（下一节红线）**。

### 验证（curl）

```bash
curl -X POST "http://localhost:8080/chat" \
  -H "X-Tenant-Id: plant-b" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "message=现在几点了"

curl -s "http://localhost:8080/actuator/metrics/agent.chat.latency?tag=tenant:plant-b"
```

预期（数值每次不同，**判据是 `availableTags` 出现 tenant 维度、COUNT 随请求增长**）：

```json
{
  "name": "agent.chat.latency",
  "description": "按租户归因的对话请求耗时",
  "baseUnit": "seconds",
  "measurements": [
    { "statistic": "COUNT", "value": 2.0 },
    { "statistic": "TOTAL_TIME", "value": 5.31 },
    { "statistic": "MAX", "value": 3.02 }
  ],
  "availableTags": [ { "tag": "tenant", "values": ["plant-b"] } ]
}
```

换 `plant-a` 再调一次、再**拔掉 X-Tenant-Id 头**调一次，`GET /actuator/metrics/agent.chat.latency`（不带 tag 参数）的 `availableTags` 应列出 `plant-a`、`plant-b`、`UNATTRIBUTED` 三个值——三类流量各占一条时间序列，互不串账。至此 13/07 的三件归因拼图凑齐：`agent.token.cost`（成本）、`agent.tool.latency`（工具延迟）、`agent.chat.latency`（租户对话延迟）。

### 3.4.2 基数红线：三类行李 × 三条通道，谁准进谁禁进

行李字段有三条消费通道——MDC 日志、span tag（`tag-fields`）、指标 tag。**三条通道对基数的容忍度完全不同**：

| 行李字段 | 值域特征 | MDC 日志 | span tag | 指标 tag | 判据 |
|---------|---------|:-------:|:--------:|:--------:|------|
| `tenant-id` | 可枚举，≤几十 | ✓ | ✓ | ✓ | 值域是**业务常数**（租户数有上限），组合数封顶 |
| `experiment-group` | 可枚举，几个 | ✓ | ✓ | ✓ | 灰度实验组天然低基数（07 关 A/B 切分用它） |
| `work-order-id` | 无界（每工单一个） | ✓ | ✗ | ✗ | 近乎无限枚举——13/07 基数熔断要 deny 的典型 |
| `user-id` | 无界（每用户一个） | ✓ | ✗ | ✗ | 用户级归因走日志检索/trace 后聚合（08 关宽表加列、09 关 §9.4 SQL），**不走指标** |

红线一句话：**指标 tag 组合数 = 时间序列条数 = 指标系统的常驻内存与存储**。租户级/实验组级是"计划内的有限组合"；用户级/工单级是"计划外的无限组合"——一万用户 × 每天新增工单，序列数无顶。日志最宽容（逐行检索，不占常驻内存）；span tag 居中（随 span 量线性落盘，08 关存储工程）；指标 tag 最苛刻（常驻聚合，动一发而动全身）。

`UNATTRIBUTED` 的设计语义同样在这条红线上：兜底值必须是**固定常量**——不要把 null 或动态值（时间戳、请求原文）递进 tag。固定常量才能在告警里写 `tag=tenant:UNATTRIBUTED`（3.5.2 把它的占比做成健康指标）；动态值则每来一个新值就长一条新序列，兜底值自己变成基数事故。

规约挡手滑，熔断挡漏网——给本节的新指标也挂上 13/07 §7.5 同款保险丝（本系列 14 夹还没建过治理配置类，这里新建，与 obs 包同住）：

```java
// src/main/java/demo/demo01/obs/ObsGovernanceConfig.java（本节新增：租户维度的基数保险丝）
package demo.demo01.obs;

import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 指标基数保险丝：3.4.2 红线表是编码规约（第一层），MeterFilter 是登记兜底（第二层）——
 * 规约挡不住所有手滑，两级缺一不可（[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5）。
 */
@Configuration
public class ObsGovernanceConfig {

    /** tenant 维度组合数超业务上限（当前 16 个租户封顶）后，新组合一律拒绝——未知租户打不爆序列 */
    @Bean
    MeterFilter tenantLatencyCeiling() {
        // (指标名前缀, tag 键, 组合数上限, 超限处置)——javap 实证 micrometer-core 1.17.0 真实签名
        // 第 4 参传 deny() 拒掉新序列；传 allow() 则放行只告警（口径差异见 13/07 §7.5 规格卡）
        return MeterFilter.maximumAllowableTags("agent.chat.latency", "tenant", 16, MeterFilter.deny());
    }
}
```

## 3.5 代价与安全：Baggage 不是越多越好

- **体积**：每个 remote-field 都会变成随行 header，下游**每一个**出站请求都背着它。字段多了就是给所有流量加税。
- **安全**：remote-fields 是**信任边界**——外部请求伪造 `tenant-id` 头直接进你的 baggage！正确姿势：入口过滤器**覆写**而非透传（3.3 代码从鉴权结果取值、忽略请求头的做法就是覆写；若直接透传头则必须白名单+格式校验）。绝不能把 `internal-debug-flag` 这类放 remote——它会泄漏到第三方 API（包括你的 LLM 供应商）。
- **敏感数据**：Baggage 会出网。用户姓名、token 禁入；只放 id 类。

### 3.5.1 传播边界：行李在哪会丢——从"偶发 UNATTRIBUTED"查起

指标里 `tenant=UNATTRIBUTED` 不是错误码，是**行李在某处没跟上**的哨兵。行李全程要过三道面：**写入面**（入口有人放）、**保持面**（进程内跨算子/跨线程不丢）、**接住面**（跨进程有人接）。任何一面漏了，baggage 都**静默失效**——不报错、只是读不到，这正是它最难缠的地方。

| # | 丢失点 | 症状特征 | 恢复点 |
|---|-------|---------|--------|
| 1 | 入口没人写入（过滤器没生效/顺序错） | **必现** UNATTRIBUTED | 3.3 `TenantBaggageFilter` 形态；`@Order` 早于业务过滤器 |
| 2 | Reactor 算子间换线程，没开自动传播 | 开了就好、关了就丢，**全量**丢 | `Hooks.enableAutomaticContextPropagation()`（3.3 启动类已开）——ThreadLocal ↔ Reactor Context 桥 |
| 3 | 逃出 Reactor 的自定义线程池 / `CompletableFuture` | 只走那条路径的请求丢，**偶发** | 手动快照 wrap（下面 `ContextSnapshot` 形态） |
| 4 | MQ / 定时任务入口 | 消费侧永远 UNATTRIBUTED | 生产侧把属性放进消息头，消费入口 `createBaggageInScope` 重建行李（与 05 关跨进程同理：**跨进程没有自动，只有显式**） |
| 5 | 跨服务下游 | 只在下游服务里 UNATTRIBUTED | 下游也要配 `remote-fields` 白名单（05 关 §5.5 断链排障表） |

**判据先行：必现查写入面，全量查保持面开关，偶发查逃逸路径**——症状特征直接缩小排查半径：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["指标里出现<br/>tenant = UNATTRIBUTED"] --> B{"单机 curl 带头直打<br/>能复现吗？"}
    B -->|"必现"| C{"工具日志里<br/>占位行李 {tenant-id=…} 有值吗？"}
    C -->|"无值"| C1["丢失点①：入口没写入<br/>查过滤器顺序/写入代码"]
    C -->|"有值"| C2["丢失点②：读的位置<br/>在作用域外/换了线程"]
    B -->|"偶发"| D{"丢的是哪类请求？"}
    D -->|"走自定义线程池"| D1["丢失点③：ThreadLocal 不跟人走<br/>手动快照 wrap"]
    D -->|"走 MQ/定时入口"| D2["丢失点④：新链路无人放行李<br/>消费入口重建"]
    D -->|"走跨服务"| D3["丢失点⑤：下游白名单<br/>05 关断链排障表"]
```

丢失点③的恢复点给可直接抄的形态（签名 javap 实证，context-propagation 1.2.1）——**在上下文还活着的线程里拍快照，把任务包上"执行前装、执行后卸"的外套再交出去**：

```java
// 概念代码（逃出 Reactor 的线程要手动快照；真实签名 javap 实证：context-propagation 1.2.1）
// 在"上下文还活着"的线程里拍：当前线程全部已注册 ThreadLocalAccessor 的状态（trace/baggage/MDC）装进不可变对象
ContextSnapshot snapshot = ContextSnapshot.captureAll();
// wrap 返回的任务自带恢复点：目标线程执行前 setThreadLocals、执行后恢复原值
executor.execute(snapshot.wrap(() ->
        log.info("线程池里还能读到租户 {}", tracer.getBaggage("tenant-id").get())));
```

**ContextSnapshot API 规格**（javap 实证，context-propagation 1.2.1）——这张表回答"手动恢复点的每条路各装什么"：

| 方法 | 返回值 | 语义 |
|------|--------|------|
| `ContextSnapshot.captureAll(Object… keys)` | `ContextSnapshot` | 从**当前线程**捕获上下文快照（trace/baggage/MDC 等 ThreadLocalAccessor 注册项） |
| `snapshot.wrap(Runnable/Callable/Consumer)` | 包装后的同型对象 | 任务级恢复点：目标线程执行前装 ThreadLocal、执行后恢复 |
| `snapshot.wrapExecutor(Executor)` | `Executor` | 池级恢复点：整个执行器的每个任务统一包外套 |
| `ContextSnapshot.setThreadLocalsFrom(Object ctx, String… keys)` | `Scope`（`extends AutoCloseable`） | 从 Reactor Context 读视图恢复 ThreadLocal，try-with-resources 包住、出块即卸 |

**判据：新代码一律用 `wrapExecutor`（池级，治本——池里现在和将来的任务全兜住）；存量单点漏网再 `wrap` 补（任务级，治点）。**

### 3.5.2 显式透传 vs 自动传播：架构师取舍

"丢行李"的根因复盘到最后都是一个选型问题：这个值走哪条通道？三条通道各有明确的生态位：

| 通道 | 语义 | 侵入性 | 归因可靠性 | 该装什么 |
|------|------|--------|-----------|---------|
| 方法参数 | 编译器强制，丢不了 | 高（层层签名污染） | 100% | 业务计算**真要用**的值（租户配额判断、路由依据） |
| Reactor Context | 算子链内随流，`deferContextual` 显式读 | 中 | 高（不依赖 ThreadLocal，纯订阅期传递） | 链路内的请求级上下文（鉴权信息、租户对象） |
| Baggage + 自动传播 | 写一次、处处可读、跨服务随行 | 低 | **中**——依赖 hook/池/白名单三环节 | 观测伴随属性（id 类），供日志/span tag/指标 tag 三处消费 |

**判据：消费方决定通道**。业务逻辑消费 → 方法参数（最硬，丢不了）；链路内框架消费 → Reactor Context；观测系统消费（日志方括号、span tag、指标 tag 三处）→ Baggage。两个反方向都走不通：把业务值塞 Baggage 图省事 = 调用关系隐式化（3.6 已立为反模式）；把观测值走方法参数 = 全链路签名为日志买单。

还有一条架构师级防线：**传播是"静默失效"型故障**——hook 没开、池没包、白名单漏配，全都不报错，只丢维度。所以 UNATTRIBUTED 占比本身要被观测：把 `agent.chat.latency?tag=tenant:UNATTRIBUTED` 的 COUNT 占比做成健康指标，超阈值（如 >1%）告警（09 关指标侧告警同款最小实现）。**观测系统自己的健康也要被观测**——这是可观测系统的元规则。

### 3.5.3 恶意构造的 baggage：它是客户端可控的输入头

别忘了 baggage 头（和 `X-Tenant-Id` 一样）是**任何客户端都能写**的请求头。W3C 规范安全条款原话："Systems relying on the baggage headers should also follow all best practices for parsing potentially malicious data, including checking for header length and content of header values"（[W3C Baggage 规范](https://www.w3.org/TR/baggage/) §4 Security Considerations）。三类攻击面，三道防线：

1. **归因污染**——伪造 `X-Tenant-Id: someone-else` 让账单算到别人头上、或蹭别人的配额。第一道闸就是 3.3 的**覆写式写法**：从鉴权结果取值，客户端同名头一律视为不可信输入——**行李写入权只在服务端入口**，这是红线不是建议。
2. **超大头打资源**——header 要进内存解析。传输层总闸：`server.max-http-request-header-size`（spring-boot-web-server 4.1.0 配置元数据实证：类型 `DataSize`，**默认 8KB**），整请求头超限直接拒绝；网关层再按 baggage 头单独限长（如 512B）更精准。
3. **格式注入**——值里塞换行/非法字符攻击下游解析。值过格式校验（如 `^[a-z0-9-]{1,32}$`），不过 → 拒绝（400）或降级为 `UNATTRIBUTED`，**绝不原样透传**。

合规上限（W3C 规范 §3.3.2 原文）：单头格式下 baggage-string ≤ **64 个成员**、总大小 ≤ **8192 字节**，超限应丢成员直至合规，且禁止传播半个成员。注意格式口径：规范定义的是单头 `baggage`（成员逗号分隔）；本系列 Brave 桥实测按字段拆成 `baggage-<字段名>` 独立头（05 关抓包口径）——拆头形态按同量级自设上限。**这些是互操作底线，不能指望传播库的上限当你的安全边界。**

PII 红线在此升级为完整的信任边界判断：baggage 会随请求头出网（LLM 供应商第一个看到）。W3C 隐私条款同段的要求是二选一——要么确保不存机密，要么确保不出信任边界。工程落地取前者：只放 id 类（3.5 已立）；真值与明文的治理路径（脱敏 Advisor + 映射表键分离，真值永不进链路上下文）→ [教程 15-架构师进阶/17-Agent治理与合规框架 §4.4]。跨服务出网时只带必要字段——05 关"调用不可信第三方不透传全部 baggage"是同一判据的另一面。

### 3.5.4 容量账：行李的每一克都要过秤

- **每请求头开销**：一个 remote-field ≈ 头名 + 值 + 分隔符 ≈ 30–40 字节/每出站请求。对话类应用请求数少、body KB 级，可忽略；**长循环 Agent**（一次任务几十上百次工具出站调用）要把这笔账乘出来——这就是 remote-fields 白名单必须"按需最小"的量化理由。
- **每 span 导出开销**：`tag-fields` 每个字段 = 每个导出 span 多一个注解（≈ 20–30 字节）。100% 采样 × 每链路 10 span × QPS 的乘法与 09 关 §9.3 容量规划同款。字段加进 `tag-fields` 前先问一句：**导出端真的会按它过滤吗**——不会就别带，`remote-fields`（管传播）和 `tag-fields`（管落盘）是两份独立计费的成本。
- **进程内开销**：行李读写是 ThreadLocal/Context 操作，纳秒到微秒级——从来不是瓶颈。真正的成本在**组合数**（3.4.2 基数）与**带宽**（上面两条）。

判据一句话：**传播成本随请求数线性走，落盘成本随 span 数线性走，基数成本随组合数爆炸走**——三类账分开算，别拿一句"baggage 很轻"糊弄容量评审。

## 3.6 常见误区

- **在无 span 的线程上 createBaggage**：Brave 的 baggage 依附 TraceContext，无上下文时写入会得到 NOOP——先有 span（自动或 02 关手动）再放行李。
- **以为 correlation.fields 会自动等于 remote-fields**：两组独立，想"日志可见+跨服务"两个都要写。
- **Baggage 当参数传递替代品**：跨层业务参数该走方法签名/Reactor Context；Baggage 只放**伴随观测**的身份属性，塞业务负载会让调用关系隐式化，架构腐化。
- **把 UNATTRIBUTED 当 bug 修**：它是哨兵值不是错误——要修的是它背后的丢失点（3.5.1 五个面），并把它的占比做成告警指标（3.5.2），而不是在读行李处加 try-catch 掩盖。
- **给指标 tag 直接喂行李里的高基数字段**：`user-id`/`work-order-id` 进指标 tag = 时间序列无界增长——3.4.2 红线表是第一层，[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5 的 MeterFilter 熔断是第二层，两层缺一不可。

适用场景：多租户 id、灰度标（07 关 A/B 流量切分）、工单/会话号（08 关巡检工单关联）——一切"排障时必须知道，但不参与业务计算"的伴随属性。

不适用场景：大 payload（放对象/JSON）、高基数值（时间戳、用户输入原文）、机密（key、PII 明文）。

## 3.7 本关交付与下一关

| 交付 | 验证 |
|------|------|
| baggage 进日志 | `{tenant-id=plant-b}` 出现 |
| 任意层读 baggage | 工具日志打印租户 |
| tenant-id 进每个 span | `tag-fields` 后导出可见（04 关导出后复查） |

下一关 [教程 14-TraceId全链路追踪/04-记录：traceId落日志、响应头与链路档案]：**记录与持久化**——traceId 回写响应头（前端报警有号可查）、结构化日志、以及把"链路档案"落库做审计——展示与记录的存储侧。

### 合上书自测

1. `createBaggageInScope` 的返回类型是什么？它为什么能被 try-with-resources 包住？
2. `tracer.getBaggage("xxx")` 在字段不存在时返回什么？不判空直接 `.get()` 会发生什么？
3. `remote-fields`、`correlation.fields`、`tag-fields` 三组各管什么？只想"日志可见但不跨服务"该配哪组？
4. tag 与 Baggage 的本质区别是什么？"每个 span 都要打 tenant" 这种需求该用谁？
5. 哪三类数据绝不能放进 Baggage？`internal-debug-flag` 为什么不能进 `remote-fields`？
6. 想按租户拆延迟指标：`tenant-id` 能进指标 tag 吗？`user-id` 呢？判据各是什么？`UNATTRIBUTED` 兜底值为什么必须是固定常量？
7. 指标里 `tenant=UNATTRIBUTED` **偶发**出现（不是必现）：列出至少三个可能的丢失点，以及各自对应的恢复手段。哪类丢失点该用 `wrapExecutor` 而不是单点 `wrap`？
8. 客户端伪造 `X-Tenant-Id: another-tenant` 会造成什么业务后果？三道防线分别挡哪类攻击？W3C 规范给出的 baggage 合规上限是多少？


**实证基线**（javap，micrometer-tracing 1.7.0）：`BaggageManager.createBaggage(String)/getBaggage(String)/createBaggageInScope(String,String)`（default）、`BaggageView.get()`；配置键 `management.tracing.baggage.{remote-fields,local-fields,correlation.enabled,correlation.fields,tag-fields}`（spring-boot-micrometer-tracing 4.1.0 配置元数据）。

**增量实证基线**（2026-10-21 本轮深化）：`Timer.start(MeterRegistry)` → `Timer.Sample.stop(Timer)`、`Timer.Builder.tag(String,String)`/`description(String)`/`register(MeterRegistry)`、`MeterFilter.maximumAllowableTags(String,String,int,MeterFilter)`/`deny()`（javap，micrometer-core 1.17.0）；`ContextSnapshot.captureAll(Object…)`/`wrap(Runnable)`/`wrapExecutor(Executor)`/`setThreadLocalsFrom(Object,String…)` 返回 `Scope extends AutoCloseable`（javap，context-propagation 1.2.1）；`server.max-http-request-header-size`（`DataSize`，默认 8KB，spring-boot-web-server 4.1.0 配置元数据）；W3C baggage 头名 `baggage`、上限 64 成员/8192 字节（[w3.org/TR/baggage](https://www.w3.org/TR/baggage/) §3.1/§3.3.2/§4/§5.1 原文 + opentelemetry-api 1.61.0 字节码 `ldc "baggage"` 双实证）。
