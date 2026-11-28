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

> **订阅期读点的形态实测（2026-11-28 /tmp 复核）**：`createBaggageInScope` 的 close 会把值**恢复为写入前的旧值**（brave 桥 `BraveBaggageInScope.close()` 字节码实证）。Boot 4.1 + WebFlux 的过滤链是 defer 式的——下游过滤器、controller、工具层都在过滤方法 return **之后**才执行，上面 try-with-resources 形态的"return 即关"到读点时值已被恢复：订阅期的 `getBaggage` 读回 `null`、MDC 槽位渲染为空。所以读点在订阅期的链路（controller/工具/出站注入），作用域要活到响应收尾——把作用域句柄挂到 `chain.filter(exchange).doFinally(...)` 里收口（**3.7 demo 的 TenantBaggageFilter 就是这个形态**，下文验证的预期输出以该形态为准）。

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

> **转印时机实测（2026-11-28 /tmp 复核，brave 桥 1.7.0）**：转印不是"每个新 span 自动带"——brave 桥把转印做在**写入瞬间、落点是当时在场的 span**（`BraveBaggageInScope.tagSpanIfOnTagList()` javap + 实测：入口写入后 server span 的 tag 面有 tenant-id，写入之后才开的子 span tag 面为空）。多服务形态下"每个服务的 span 都带租户 tag"的落地方式：**每个服务的入口用行李值覆写一次**（写一次落一次），完整机器证据在 3.7 场景二/四。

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

## 3.7 企业级应用场景

> **本节做什么**：前文把"业务属性随链路传播"的地基建成了——三组字段键各管什么（§3.2）、写入/读取的作用域 API（§3.3）、行李转印成 span tag（§3.4）、代价与安全三道防线（§3.5）。本节把这些机制装进真实企业的业务现场：**行李的六种变现方式**——租户归因、灰度标签、用户级审计、PII 出境管控、入口防线、异步逃逸恢复，六个 demo 全部照抄即可独立运行。与 §3.8 的分工：那边回答"这一关学到什么、下一关去哪"，本节回答"这套机制在各行业的现场怎么落"。
>
> **零 LLM 声明**：本篇 demo **零 LLM 依赖、零桩模型**——baggage 长在 HTTP 头、日志与 span 层，工程里没有 ChatModel，租户/灰度/审计六条链路全是确定性内存逻辑，不需要模型扮演任何角色。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（行李键值对、出门头名单、span tag 集合、判定布尔值）写原文。

### 3.7.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 多租户 SaaS·计费归因 | 按租户出账、按租户查慢链，财务与运维都要租户维度 | 业务方法签名层层加租户参数，全部接口为观测买单 | 行李写入一次、任意层读（§3.3 作用域 API，场景一） |
| 平台工程·灰度发布 | 金丝雀版本的流量要能按版本对比时延与错误 | 版本号靠前端/网关各传各的，到了 span 上就断 | gray-flag 进 baggage + tag-fields 落 span tag（§3.4，场景二） |
| 金融·用户操作审计 | 合规要"精确到人"的操作回放 | user-id 进 tag 或指标 tag，序列爆炸、成本失控 | correlation.fields 进日志、tag-fields 刻意排除（§3.4.2 红线，场景三） |
| 互联网医疗·数据出境 | 患者标识不允许出信任边界 | PII 随行李头出网给第三方（LLM 供应商第一个看到） | local-fields 不出网关 + remote-fields 白名单（§3.2/§3.5，场景四） |
| 电商·大促值班 | 按店铺/租户拉大促慢链路，十万个 span 翻不完 | 没有租户维度，全量 span 只能人肉筛 | tenant-id 进 tag-fields，导出端按租户过滤（§3.4） |
| 出行平台·派单审计 | "这一单为什么派给他"要跨服务回放 | 订单号散在各服务日志里对不上号 | order-id 类行李 + correlation 进日志（§3.2/§3.3） |
| 政务·一网通办 | 办件在多部门系统流转，要归因到受理窗口 | 部门间身份头各写各的，流转一次丢一次 | W3C 同名头随行 + 下游提取保留（§3.2 remote-fields，场景四下游角色） |
| 在线教育·多校区 | 按校区拆费用、按校区看延迟 | 校区维度进不了观测系统，账算不细 | tenant-id=校区 进 tag-fields + 指标 tag（§3.4.1/§3.4.2） |
| 游戏·多渠道服 | 渠道包对账要渠道维度耗时与错误 | 渠道号可枚举能进 tag，玩家 id 高基数不能——没人分得清 | 三条通道三档口径（§3.4.2 红线表逐行对号） |
| 能源·场站运维 | 按场站对比启停链路耗时 | 场站维度没随链路走，跨站对比靠猜 | tenant-id=场站 行李 + span tag（§3.4） |
| 物流·干线运单 | 运单跨网点系统流转，运单号要全程随行 | 网点系统不传业务号，单号接力断在第一棒 | remote-fields 白名单随头出门（§3.2，场景四的出门形态） |
| 内容平台·A/B 实验 | 实验组要看到链路级时延差异，不只看页面指标 | 实验组标记只活在业务参数里，观测侧看不见 | gray-flag=实验组 低基数行李进 tag（§3.4.2） |
| 保险·理赔工单 | 理赔工单跨受理/审核/支付三段系统 | 工单号进 tag 序列爆炸，不进又查不到单 | 工单号进日志（correlation）、不进 tag-fields（§3.4.2 红线表 work-order-id 行） |
| 银行·渠道运营 | 手机银行/柜面/ATM 渠道维度耗时对比 | 渠道标只在入口日志里，链路侧看不见 | channel-id 类行李 + tag-fields（§3.4） |
| 全行业·行李治理评审 | 评审"新行李字段该不该加" | 每字段一个头的出门税、每字段的基数账没人算 | 容量账（§3.5.4）+ 合规上限（§3.5.3）+ 三通道口径（§3.4.2） |

### 3.7.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景六共九条 curl，全部走 HTTP、一个 Boot 应用一次冷启全跑完。全部场景**零 LLM 依赖**：行李的写入、读取、转印、传播、防线全是确定性逻辑，输出可逐字复现。验证出口有三种：**JSON 响应体**（curl 直接对账）、**控制台日志行**（看行李 MDC 槽位与关联段）、**导出端替身**（闭合 span 的 tag 面），三边互为证据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test176`、启动类 `ApplicationTest176`、路由前缀 `/test176/**`、profile 名与配置文件名 `application-test176.yaml` 逐字一致；工程号本身可以换（本篇 = **test176**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 51453 (http)` 后执行 `export PORT=51453`，下文 curl 统一用 `http://localhost:$PORT/...`（51453 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：traceId 是运行时随机 32 位 hex、spanId 是 16 位 hex，本节预期输出里的所有 id 值都是**样本值**——你的实跑必然不同，判据是「形态逐字一致 + id 是 32/16 位 hex」，不是逐字节相等；行李键值对（tenant-id=plant-a 等）、出门头名单、span tag 集合、判定布尔值全是**确定性**的，写原文。本批两次冷启动（端口 51453/51495）已对账：结构字段逐字一致、随机号各不相同。

骨架目录树（六个场景共用这一个工程）：

```text
test176/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + webclient + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test176/
    │   ├── ApplicationTest176.java                    # 启动类:挂 profile test176 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   ├── TenantBaggageFilter.java               # 全场景入口:四字段行李上车站(覆写式写入+格式闸门+哨兵)
    │   │   └── FinishedSpanCollector.java             # 场景二/三:brave SpanHandler——闭合 span 的 tag 面收集器
    │   ├── controller/
    │   │   ├── TenantAttributionController.java       # 场景一:租户归因两层读取
    │   │   ├── CanarySpanTagController.java           # 场景二:金丝雀标签转印验证
    │   │   ├── SpanDumpController.java                # 场景二:闭合 span tag 面查询出口
    │   │   ├── UserAuditController.java               # 场景三:user-id 进日志不进 tag
    │   │   ├── EgressWhitelistController.java         # 场景四:出发端(自调用接收端并对账)
    │   │   ├── EgressReceiverController.java          # 场景四:接收端(下游角色,回显名单)
    │   │   ├── EntryGuardController.java              # 场景五:伪造覆写/非法降级哨兵
    │   │   └── AsyncSnapshotController.java           # 场景六:裸线程池 vs 快照外套
    │   ├── service/
    │   │   └── GradingToolService.java                # 场景一:工具层(签名零租户参数,行李自己跟上来)
    │   └── resources/
    │       └── application-test176.yaml               # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test176</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
    </properties>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Boot 4 拆模块:WebClient.Builder 的自动装配与观测定制器(traceparent/行李头注入靠它)不在 webflux starter 里,
             不加这一条场景四启动直接报 "WebClient$Builder Bean not found"(Boot 4 自动装配拆模块,必须单列) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-webclient</artifactId>
        </dependency>
        <!-- Actuator:观测栈的钥匙(ObservationRegistry 经 starter 传递),tracing 自动装配挂在它下面 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):Tracer/Baggage 接口的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出来的 tracing 自动装配模块:BraveAutoConfiguration + baggage 三组字段键 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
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

profile 配置全文（本工程 pom 极简——没有数据库/Redis/模型供应商在 classpath 上，所以**不需要** `autoconfigure.exclude` 清单；exclude 纪律针对的是"全家桶 pom"的工程，无关自动配置只有那种工程里才存在）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    name: test176

logging:
  pattern:
    # 自定义 console pattern:把四个 correlation.fields 的 MDC 槽位渲染进行首——
    # 默认 pattern 只渲染 [traceId-spanId],行李值进了 MDC 也不显示;要不要上屏由 pattern 决定
    console: "%d{HH:mm:ss.SSS} %-5level [%X{traceId:-}/%X{spanId:-}] %logger{36} {tenant=%X{tenant-id:-}, user=%X{user-id:-}, gray=%X{gray-flag:-}, debug=%X{internal-debug-flag:-}} %msg%n"

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 上报面,不影响 traceId 生成与日志关联段
      probability: 1.0
    baggage:
      # baggage 能力总开关(默认 true,显式写出便于照抄)
      enabled: true
      # 跨服务白名单:列出的字段才随 HTTP 头出门(场景四实测出门名单)
      remote-fields:
        - tenant-id
        - gray-flag
        - user-id
      # 仅本服务内流动、不出网关的字段(场景四实测"出不了门")
      local-fields:
        - internal-debug-flag
      correlation:
        # baggage ↔ MDC 关联总开关(默认 true)
        enabled: true
        # 哪些字段进 MDC(= 进日志 pattern 槽位):user-id 只进日志、不进 tag(场景三红线)
        fields:
          - tenant-id
          - gray-flag
          - user-id
          - internal-debug-flag
      # 哪些字段同时作为 tag 落到 span 上:user-id / internal-debug-flag 刻意不在列(场景二/三)
      tag-fields:
        - tenant-id
        - gray-flag
```

启动类全文：

```java
// test/test176/ApplicationTest176.java —— 启动类:挂 profile test176,与 application-test176.yaml 逐字自洽
package test.test176;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test176 全部子包:config/controller/service 全被收进来
public class ApplicationTest176 {

    public static void main(String[] args) {
        // WebFlux 必配:ThreadLocal ↔ Reactor Context 桥。不开它,行李作用域跨算子/换线程就断——
        // 场景六"偶发 UNATTRIBUTED"的第一大来源
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest176.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test176");
        app.run(args);
    }
}
```

全场景共用的入口过滤器（行李上车站——所有场景的第一跳都在这里，四字段一次写满）：

```java
// test/test176/config/TenantBaggageFilter.java —— 全场景共用的"行李上车站":覆写式写入 + 格式校验 + 固定哨兵
// 与正文 3.3 的 TenantBaggageFilter 同一职责,两处形态差异都来自实测(见下方形态说明):
// ① 作用域跨请求存活:写入后挂到整条响应链上,响应收尾(doFinally)才关——本栈里下游过滤器/控制器
//    都在过滤方法 return 之后才执行,try-with-resources 那种"return 即关"的作用域到读点时值已被恢复;
// ② 双角色取值:网关覆写(显式身份头)与下游信任行李(只带行李头)合一——单进程演两个身份
package test.test176.config;

import java.util.regex.Pattern;

import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

@Component
@Order(-200)   // 早于业务过滤器执行:行李要先上车(晚于框架的 tracing 过滤器,入站行李已提取在场)
public class TenantBaggageFilter implements WebFilter {

    /**
     * 兜底哨兵:输入非法/缺失时的固定常量——不是垃圾值,是"行李没跟上"的可查询证据(3.4.2)。
     * 必须固定:动态值每来一个新值就长一条时间序列,兜底值自己变成基数事故
     */
    public static final String UNATTRIBUTED = "UNATTRIBUTED";

    /** 值格式闸门(3.5.3):小写字母/数字/连字符、1-32 位——拦格式注入,不过就降级哨兵,绝不原样透传 */
    private static final Pattern SAFE_TOKEN = Pattern.compile("^[a-z0-9-]{1,32}$");

    private final Tracer tracer;

    public TenantBaggageFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 四字段逐个定值:显式身份头 → 校验后覆写;没带头 → 保留提取的行李;都没有 → 固定兜底值
        String tenant = resolve(exchange, "X-Tenant-Id", "tenant-id", UNATTRIBUTED);
        String gray = resolve(exchange, "X-Gray-Flag", "gray-flag", "stable");
        String user = resolve(exchange, "X-User-Id", "user-id", "anonymous");
        String debug = resolve(exchange, "X-Debug-Flag", "internal-debug-flag", "off");

        // ★ createBaggageInScope(name, value):写入并当场生效(3.3 规格表)。四条作用域句柄先不关——
        //   挂到响应链 doFinally 上统一收口:complete/error/cancel 三种信号都执行,客户端断连也不漏关
        var tenantScope = tracer.createBaggageInScope("tenant-id", tenant);
        var grayScope = tracer.createBaggageInScope("gray-flag", gray);
        var userScope = tracer.createBaggageInScope("user-id", user);
        var debugScope = tracer.createBaggageInScope("internal-debug-flag", debug);
        return chain.filter(exchange)
                .doFinally(signal -> {
                    // 逆序关(后开先关,与 try-with-resources 嵌套同序):作用域链恢复原样
                    debugScope.close();
                    userScope.close();
                    grayScope.close();
                    tenantScope.close();
                });
    }

    /**
     * 双角色取值:请求头显式带了 → 当作鉴权结果(替身)走校验覆写;没带 → 读当前行李(下游信任行李);
     * 都没有 → 调用方给的固定兜底值(哨兵/默认档),绝不把 null 或动态值写进行李
     */
    private String resolve(ServerWebExchange exchange, String headerName, String baggageName, String fallback) {
        String raw = exchange.getRequest().getHeaders().getFirst(headerName);
        if (raw != null) {
            // 闸门:不过格式校验的输入降级为固定哨兵,不原样透传(3.5.3 防线三)
            return SAFE_TOKEN.matcher(raw).matches() ? raw : fallback;
        }
        // 两级判空(3.3 规格表):字段不存在返回 null;字段在但无值 get() 也为 null
        var existing = tracer.getBaggage(baggageName);
        String extracted = existing == null ? null : existing.get();
        return extracted == null || extracted.isBlank() ? fallback : extracted;
    }
}
```

> **作用域形态实测（为什么不是 try-with-resources）**：`createBaggageInScope` 的 close 会把该字段的值**恢复为写入前的旧值**（brave 桥 `BraveBaggageInScope.close()` 字节码实证：updateValue(context, previousBaggage)）。Boot 4.1 + WebFlux 的过滤链是 defer 式的——下游过滤器、控制器都在过滤方法 return **之后**才执行，"return 即关"的 try-with-resources 形态到读点时值已被恢复：订阅期的 `getBaggage` 读回 `null`、MDC 槽位渲染为空（/tmp 实测两形态对照）。所以读点在订阅期（控制器/工具层/出站注入）的链路，作用域必须活到响应收尾——doFinally 收口就是 3.5.1"保持面"的工程化落地。本 demo 六个场景全用这个形态，下文所有预期输出都以它为准。

构建与启动（后续场景都从这条命令出发）：

```bash
cd test176
mvn clean package -DskipTests
java -jar target/test176-1.0-SNAPSHOT.jar 2>&1 | tee test176-run.log
```

预期输出（启动一行，时间戳/pid/端口以实测为准；行尾四个 MDC 槽位启动期为空，请求进来后才有值）：

```text
10:28:37.636 INFO  [/] o.s.b.reactor.netty.NettyWebServer {tenant=, user=, gray=, debug=} Netty started on port 51453 (http)
```

**场景一：多租户 SaaS·租户归因贯穿两层——行李写入一次，任意层可读**

**业务现场**：SaaS 平台按租户出账、按租户查慢链——财务问"plant-a 这个租户昨天烧了多少"，运维问"plant-a 的请求为什么慢"。**痛点**：租户 id 走方法参数，controller、service、tool、mapper 每层签名都要加一个 `tenantId`——全部业务接口为观测买单；走 `ThreadLocal` 又撞 WebFlux 禁令（EventLoop 上换线程就丢）。**落点**：§3.3 的作用域 API——入口写入一次，下游任何层 `tracer.getBaggage("tenant-id")` 读，**零业务参数**。**设计要点**：controller 与工具层各读一次行李，两次读值必须一致（写入一次处处可读的机器证据）；工具层日志的 MDC 槽位出现 `{tenant=plant-a}`（correlation.fields 的机器证据）。

第一步，工具层——签名里没有任何租户参数，行李自己跟上来：

```java
// test/test176/service/GradingToolService.java —— 场景一的"工具层":零业务参数,行李自己跟上来了
// 教学点(3.1):tenantId 是"整条链路的行李"——下游任何 span 随时读,无需重新传参;
// 这个类的方法签名里没有任何租户参数,靠 tracer.getBaggage 读到,就是"不用加参数"的机器证据
package test.test176.service;

import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;

@Service
public class GradingToolService {

    private static final Logger log = LoggerFactory.getLogger(GradingToolService.class);

    private final Tracer tracer;

    public GradingToolService(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 读行李的标准防御写法(3.4.1 同款):两级判空——字段不存在返回 null,字段在但无值 get() 也为 null */
    public String currentTenant() {
        var baggage = tracer.getBaggage("tenant-id");
        String value = baggage == null ? null : baggage.get();
        return value == null || value.isBlank() ? "(no-baggage)" : value;
    }

    /** 工具层干一点"活"再打一行日志:日志行首 MDC 槽位里应出现 tenant=plant-a(correlation 的机器证据) */
    public String grade(String product) {
        String tenant = currentTenant();
        log.info("工具层执行评级:产品={}, 租户(行李读出)={}", product, tenant);
        return "产品 " + product + " 在租户 " + tenant + " 的评级为 A";
    }
}
```

第二步，controller 层——自己也读一次，跟工具层的读值对账：

```java
// test/test176/controller/TenantAttributionController.java —— 场景一:多租户 SaaS 的租户归因贯穿两层
// 判定出口 = JSON 响应体(两层各自读行李的值)+ 控制台日志(MDC 槽位里的 tenant=...),两边互为证据
package test.test176.controller;

import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import test.test176.config.TenantBaggageFilter;
import test.test176.service.GradingToolService;

@RestController
@RequestMapping("/test176/tenant")
public class TenantAttributionController {

    private static final Logger log = LoggerFactory.getLogger(TenantAttributionController.class);

    private final Tracer tracer;
    private final GradingToolService gradingTool;

    public TenantAttributionController(Tracer tracer, GradingToolService gradingTool) {
        this.tracer = tracer;
        this.gradingTool = gradingTool;
    }

    /**
     * controller 层读一次行李、工具层(签名里零租户参数)再读一次——两次读到的值必须一致:
     * 这就是"写入一次、处处可读"的机器证据;换 X-Tenant-Id 重试,值跟着变
     */
    @GetMapping("/attribution")
    public Mono<AttributionReport> attribute(
            @RequestHeader(value = "X-Tenant-Id", required = false) String submitted) {
        // 防御读法(两级判空): baggage == null → 降级哨兵;值空 → 同样降级,响应里能看出"行李没跟上"
        var baggage = tracer.getBaggage("tenant-id");
        String controllerLayer = baggage == null ? null : baggage.get();
        String controllerTenant = controllerTenant(controllerLayer);
        // 工具层内部再读一次行李并打日志(签名里没有租户参数)——归因横切关注点不污染业务签名
        String toolLayerResult = gradingTool.grade("sku-8891");
        log.info("controller 层归因:提交头={}, controller 读={}, 工具层结果={}", submitted, controllerTenant, toolLayerResult);
        // record 字段顺序 = JSON 字段顺序:确定性输出,可逐字对照
        return Mono.just(new AttributionReport(submitted, controllerTenant, gradingTool.currentTenant(), toolLayerResult));
    }

    private String controllerTenant(String value) {
        return value == null || value.isBlank() ? TenantBaggageFilter.UNATTRIBUTED : value;
    }

    /** 响应契约:四个字段全确定性——提交头原文/两层读出的租户/工具层结果 */
    public record AttributionReport(String submittedHeader, String controllerLayerTenant,
                                    String toolLayerTenant, String toolLayerResult) {
    }
}
```

✅ 立即验证（想考考它：不给任何业务方法加参数，两层能不能都说出自己是哪个租户？看到 `controllerLayerTenant` 与 `toolLayerTenant` 都是 plant-a = 行李贯穿成立；看到 `(no-baggage)` = 去查过滤器有没有生效、`Hooks` 开没开）：

```bash
curl -s "http://localhost:$PORT/test176/tenant/attribution" -H "X-Tenant-Id: plant-a"
```

预期输出（JSON，全确定性，两次冷启动逐字一致）：

```json
{"submittedHeader":"plant-a","controllerLayerTenant":"plant-a","toolLayerTenant":"plant-a","toolLayerResult":"产品 sku-8891 在租户 plant-a 的评级为 A"}
```

预期日志（两行；行首方括号是关联段 `[traceId-spanId]`（id 为样本值，以实测为准），花括号是四个 MDC 槽位——两行槽位全同、值随请求头变）：

```text
10:28:54.604 INFO  [6b0a3c669fb6be781d218c1b162850fb/1d218c1b162850fb] t.test176.service.GradingToolService {tenant=plant-a, user=anonymous, gray=stable, debug=off} 工具层执行评级:产品=sku-8891, 租户(行李读出)=plant-a
10:28:54.604 INFO  [6b0a3c669fb6be781d218c1b162850fb/1d218c1b162850fb] t.t.c.TenantAttributionController {tenant=plant-a, user=anonymous, gray=stable, debug=off} controller 层归因:提交头=plant-a, controller 读=plant-a, 工具层结果=产品 sku-8891 在租户 plant-a 的评级为 A
```

换 `-H "X-Tenant-Id: plant-b"` 重试，JSON 两层与两行日志的租户全部跟着变——**全链路没给任何业务方法加参数**。

**场景二：金丝雀灰度·流量标签落 span tag——转印挂在写入瞬间**

**业务现场**：平台工程发金丝雀版本，要把 `gray-flag=canary` 流量的时延/错误和稳定版分开看——不只看入口指标，要看**链路级**差异。**痛点**：版本号在网关有、进了服务就丢——下游 span 上没有灰度标，导出端没法按版本过滤（07 关 A/B 切分依赖这条）。**落点**：§3.4 的 `tag-fields`——灰度标进行李，转印成 span tag。**设计要点**：判定出口用"导出端替身"——一个 brave `SpanHandler` Bean 收走每条闭合 span 的 tag 面（micrometer 的 `Span` 接口只有写 tag 的方法、没有读 tag 的方法（javap 实证），要看导出端就得站到导出链上；`SpanHandler.end(TraceContext, MutableSpan, Cause)` 是 brave 6.3.1 的闭合回调，`MutableSpan.tags()` 返回该 span 的全部 tag——Boot 的 `BraveAutoConfiguration` 收集 `List<SpanHandler>` Bean 全部挂进 Tracing）。

第一步，导出端替身——闭合 span 的 tag 面收集器：

```java
// test/test176/config/FinishedSpanCollector.java —— "导出端替身":收走每条闭合 span 的 tag 面
// 场景二/三的判定出口:micrometer 的 Span 接口只有写 tag 的方法、没有读 tag 的方法(javap 实证),
// 要在"导出端"看到 tag 落没落,就得站到导出链上——brave 的 SpanHandler 正是导出链的入口,
// Boot 的 BraveAutoConfiguration 收集 List<brave.handler.SpanHandler> Bean 全部挂进 Tracing(javap 实证)
package test.test176.config;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;

import org.springframework.stereotype.Component;

@Component
public class FinishedSpanCollector extends SpanHandler {

    /** 一条闭合 span 的观测快照:spanId(随机样本值)/名字/tag 键值面(TreeMap 保序,输出可逐字对照) */
    public record SpanSnapshot(String spanId, String name, Map<String, String> tags) {
    }

    /** 已闭合 span 的流水:场景端点按 span 名取对应快照做断言 */
    private final List<SpanSnapshot> snapshots = new CopyOnWriteArrayList<>();

    @Override
    public boolean end(TraceContext traceContext, MutableSpan mutableSpan, Cause cause) {
        // ★ TreeMap 包装再存:MutableSpan.tags() 返回的 Map 迭代序未定义,不排序则输出顺序漂移、逐字对照必挂
        Map<String, String> tags = new TreeMap<>(mutableSpan.tags());
        snapshots.add(new SpanSnapshot(mutableSpan.id(), mutableSpan.name(), tags));
        // 返回 true = 继续走导出链后续处理;返回 false 等于把这条 span 从导出里丢掉
        return true;
    }

    /** 按 span 名精确取快照(场景断言用);找不到返回 null——调用方判空 */
    public SpanSnapshot byName(String spanName) {
        return snapshots.stream()
                .filter(s -> spanName.equals(s.name()))
                .reduce((first, second) -> second)   // 取最新一条:同名 span 每次请求都会追加
                .orElse(null);
    }

    /** 全量流水(可按子串过滤):dump 端点的取数出口;nameContains 空串 = 不过滤 */
    public List<SpanSnapshot> filtered(String nameContains) {
        return snapshots.stream()
                .filter(s -> nameContains == null || nameContains.isEmpty()
                        || (s.name() != null && s.name().contains(nameContains)))
                .toList();
    }
}
```

第二步，灰度路由端点——手动开一条子 span（02 关 nextSpan 形态），全程一个 tag 都不打：

```java
// test/test176/controller/CanarySpanTagController.java —— 场景二:金丝雀版本的流量标签落到 span(tag-fields)
// 手动开一条子 span 模拟"内部处理段",全程一个 tag 都不打:
// 闭合后到 FinishedSpanCollector 看它的 tag 面——转印的时机与落点当场现形
package test.test176.controller;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import java.util.Map;

import test.test176.config.FinishedSpanCollector;

@RestController
@RequestMapping("/test176/canary")
public class CanarySpanTagController {

    /** 手动子 span 的名字:场景断言按它去闭合流水里取快照 */
    public static final String ROUTING_SPAN_NAME = "canary-routing";

    private static final Logger log = LoggerFactory.getLogger(CanarySpanTagController.class);

    private final Tracer tracer;
    private final FinishedSpanCollector collector;

    public CanarySpanTagController(Tracer tracer, FinishedSpanCollector collector) {
        this.tracer = tracer;
        this.collector = collector;
    }

    @GetMapping("/span-tags")
    public Mono<CanaryReport> routing() {
        // ★ nextSpan():以当前上下文(过滤链已开的 server span)为父开子 span——02 关编程模型
        Span span = tracer.nextSpan().name(ROUTING_SPAN_NAME).start();
        String grayInCode;
        try (var scope = tracer.withSpan(span)) {
            // span 生效期里读一次行李:灰度判定就是拿它做路由依据的消费方(07 关 A/B 切分同款)
            var baggage = tracer.getBaggage("gray-flag");
            grayInCode = baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
            log.info("灰度路由判定:gray-flag(行李读出)={}, 不打任何 tag 纯执行", grayInCode);
        } finally {
            span.end();   // 手动 span 必须手动闭合:闭合才走 end 链路进 collector
        }
        // 闭合后从 collector 取这条 span 的 tag 面:看 tag-fields 的转印结果
        FinishedSpanCollector.SpanSnapshot snapshot = collector.byName(ROUTING_SPAN_NAME);
        return Mono.just(new CanaryReport(grayInCode,
                snapshot == null ? Map.of() : snapshot.tags(),
                snapshot == null ? null : snapshot.spanId()));
    }

    /** 响应契约:代码里读到的灰度标 / 新开 span 的 tag 面 / 新开 span 的 spanId(随机样本值) */
    public record CanaryReport(String grayFlagReadInCode, Map<String, String> newSpanTags,
                               String newSpanId) {
    }
}
```

第三步，导出端查询窗口——把闭合 span 的 tag 面开放成 HTTP 出口（场景二第二条 curl 与场景四第二证的取数点）：

```java
// test/test176/controller/SpanDumpController.java —— 场景二的"导出端窗口":按名字模糊查已闭合 span 的 tag 面
// 用它看 server span(框架自动开的入站 span)的 tag 面:连它都自动带 tenant-id/gray-flag——"转印落点"的实证出口
package test.test176.controller;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import test.test176.config.FinishedSpanCollector;

@RestController
@RequestMapping("/test176/spans")
public class SpanDumpController {

    private final FinishedSpanCollector collector;

    public SpanDumpController(FinishedSpanCollector collector) {
        this.collector = collector;
    }

    /** nameContains 缺省 "":返回全部;传子串(如 span-tags)只看对应那几条 */
    @GetMapping("/dump")
    public Mono<DumpReport> dump(
            @RequestParam(value = "nameContains", defaultValue = "") String nameContains) {
        List<FinishedSpanCollector.SpanSnapshot> matched = collector.filtered(nameContains);
        return Mono.just(new DumpReport(matched.size(), matched));
    }

    /** 响应契约:命中条数 + 快照明细(spanId/名字/tag 面) */
    public record DumpReport(int matched, List<FinishedSpanCollector.SpanSnapshot> spans) {
    }
}
```

✅ 立即验证（想考考它：什么 tag 都不打的新开 span，tag 面上会不会自己长出灰度标？看到 `newSpanTags` 为空 = 转印另有时机；再看 server span 的 tag 面，才能看到转印真正的落点）：

```bash
curl -s "http://localhost:$PORT/test176/canary/span-tags" -H "X-Gray-Flag: canary" -H "X-Tenant-Id: plant-a"
curl -s "http://localhost:$PORT/test176/spans/dump?nameContains=span-tags"
```

预期输出（第一条；`newSpanId` 是随机样本值以实测为准，其余全确定性）：

```json
{"grayFlagReadInCode":"canary","newSpanTags":{},"newSpanId":"453c24c09a6d2214"}
```

预期输出（第二条：导出端替眼里那条 server span 的 tag 面；`spanId` 样本值，tag 键值面确定性）：

```json
{"matched":1,"spans":[{"spanId":"c124d682e3cf85c9","name":"http get /test176/canary/span-tags","tags":{"exception":"none","gray-flag":"canary","http.url":"/test176/canary/span-tags","method":"GET","outcome":"SUCCESS","status":"200","tenant-id":"plant-a","uri":"/test176/canary/span-tags"}}]}
```

**判读**：这两条输出合起来讲清转印的真实时机——`gray-flag`/`tenant-id` 出现在 **server span**（入口过滤器写入行李时"当时在场"的那条 span）的 tag 面上，而写入**之后**才开的 `canary-routing` 子 span tag 面为空。brave 桥的转印机制（`BraveBaggageInScope.tagSpanIfOnTagList()`，javap 实证）是**写入瞬间、把值 tag 到当时在场的 span 上**，不是"每个新 span 自动带"。所以多服务形态下"每个服务的 span 都带租户 tag"的落地方式是：**每个服务的入口用行李值覆写一次**（本 demo 过滤器的下游角色就是这么写的）——写一次落一次。场景四的第二张 dump 会给出下游角色的实证。

**场景三：用户级审计·user-id 进日志、不进 tag——三条通道三档口径的机器版**

**业务现场**：金融/政务系统的合规审计要"精确到人"的操作回放——海量日志里按 user-id 一键召回某用户的全部操作行。**痛点**：图省事把 user-id 同时塞进 tag-fields——每用户一个值 × 每请求若干 span，导出存储与索引成本随用户数线性膨胀；进指标 tag 更是直接序列爆炸（3.4.2 红线）。**落点**：三组字段键分档——user-id 进 `remote-fields`（跨服务随行）+ `correlation.fields`（进日志），**刻意不进 `tag-fields`**（不落 span tag）。**设计要点**：一条 curl 同时拿到两个机器判定——行李里读得到 user-id（随行成立）、新开 span 的 tag 面上没有 user-id（红线成立）；日志槽位 `{user=user-1024}` 是第三条通道（MDC 日志）的实证。

```java
// test/test176/controller/UserAuditController.java —— 场景三:用户级操作审计——user-id 进日志、不进 span tag
// 红线表的机器版(3.4.2):user-id 走 MDC 日志通道(逐行检索,不占常驻内存),
// 但 user-id 刻意不在 tag-fields 白名单里——新开 span 的 tag 面上找不到它,就是"不进 span tag"的机器证据
package test.test176.controller;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import java.util.Map;

import test.test176.config.FinishedSpanCollector;

@RestController
@RequestMapping("/test176/audit")
public class UserAuditController {

    /** 审计子 span 的名字:与场景二的 canary-routing 区分开,两条流水互不干扰 */
    public static final String AUDIT_SPAN_NAME = "user-action";

    private static final Logger log = LoggerFactory.getLogger(UserAuditController.class);

    private final Tracer tracer;
    private final FinishedSpanCollector collector;

    public UserAuditController(Tracer tracer, FinishedSpanCollector collector) {
        this.tracer = tracer;
        this.collector = collector;
    }

    @GetMapping("/user-line")
    public Mono<UserAuditReport> audit(
            @RequestHeader(value = "X-User-Id", required = false) String submitted) {
        // 审计动作本体:打一行带 user-id 的操作日志——user-id 经 correlation.fields 进了 MDC,
        // 日志槽位里应出现 user=user-1024;海量日志里 grep 这个号即可召回该用户的操作行
        var baggage = tracer.getBaggage("user-id");
        String userInBaggage = baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
        log.info("用户操作审计:user-id(行李读出)={}, 动作=查询订单列表", userInBaggage);
        // 新开一条子 span 并闭合:tag 面上应有 tenant-id/gray-flag(tag-fields 在列)、没有 user-id(不在列)
        Span span = tracer.nextSpan().name(AUDIT_SPAN_NAME).start();
        try (var scope = tracer.withSpan(span)) {
            log.info("审计子 span 生存期:什么 tag 都不打,行李只按 tag-fields 白名单自动转印");
        } finally {
            span.end();
        }
        FinishedSpanCollector.SpanSnapshot snapshot = collector.byName(AUDIT_SPAN_NAME);
        Map<String, String> tags = snapshot == null ? Map.of() : snapshot.tags();
        boolean userIdInTags = tags.containsKey("user-id");
        boolean userIdInLogs = true;   // 上一行 log.info 已带 MDC——槽位是否真出现看控制台 grep(响应体外证据)
        return Mono.just(new UserAuditReport(submitted, userInBaggage, tags, userIdInTags, userIdInLogs));
    }

    /** 响应契约:提交头原文/行李读出的 user-id/子 span tag 面/两个布尔判定 */
    public record UserAuditReport(String submittedHeader, String userIdInBaggage,
                                  Map<String, String> newSpanTags,
                                  boolean userIdInSpanTags, boolean userIdInMdcLogs) {
    }
}
```

✅ 立即验证（想考考它：同一个 user-id，为什么日志里找得到、span tag 里找不到？看到 `userIdInSpanTags:false` + `userIdInBaggage:user-1024` = 三通道分档成立；看到日志槽位 `user=user-1024` = 日志通道在场）：

```bash
curl -s "http://localhost:$PORT/test176/audit/user-line" -H "X-User-Id: user-1024" -H "X-Tenant-Id: plant-a"
```

预期输出（JSON，全确定性）：

```json
{"submittedHeader":"user-1024","userIdInBaggage":"user-1024","newSpanTags":{},"userIdInSpanTags":false,"userIdInMdcLogs":true}
```

预期日志（两行；注意 user-id 在行李里、在日志槽位里，但不在任何 span 的 tag 面上——三条通道各走各的门）：

```text
10:28:54.660 INFO  [6b0a3c6680f81a4812149c95ca12c3f3/12149c95ca12c3f3] t.t.controller.UserAuditController {tenant=plant-a, user=user-1024, gray=stable, debug=off} 用户操作审计:user-id(行李读出)=user-1024, 动作=查询订单列表
10:28:54.661 INFO  [6b0a3c6680f81a4812149c95ca12c3f3/6060dcfb75154486] t.t.controller.UserAuditController {tenant=plant-a, user=user-1024, gray=stable, debug=off} 审计子 span 生存期:什么 tag 都不打,行李只按 tag-fields 白名单自动转印
```

**判读**：第二行的 spanId（样本值 `6060dcfb...`）与第一行不同——它打在 `user-action` 子 span 的生存期里，但这条子 span 的 tag 面上没有 user-id（响应体 `newSpanTags:{}` 实证）。用户级归因的完整路径：日志按 user-id 检索 → 拿到 traceId → 去 trace 存储按号拉链路（08 关宽表、09 关 §9.4 SQL 的消费形态）——**三条通道各司其职，谁也不越界**。

**场景四：白名单治理·internal-debug-flag 出不了网关——出门名单与到达名单对账**

**业务现场**：互联网医疗/金融的合规红线——内部调试标记、患者标识这类字段**不允许出信任边界**（行李头会随请求出网，LLM 供应商第一个看到，3.5.3）。**痛点**：白名单形同虚设时没人知道——"配了 local-fields"和"实测出不了门"是两回事，合规评审要的是对账单。**落点**：`local-fields`（仅本服务流动）+ `remote-fields`（出门白名单）——demo 里 WebClient 自调用接收端（单进程演"跨服务"，05 关的完整传播形态在这里预演），把**出门名单**（接收端看到的头）和**到达名单**（接收端读到的行李）原样带回对账。**设计要点**：出门名单里必须有 traceparent 与行李头、必须有 `internal-debug-flag` 的**缺席**；到达名单里 tenant-id 等在、debug 降级为默认值——两头一起才是完整证据。

```java
// test/test176/controller/EgressWhitelistController.java —— 场景四:白名单治理——local-fields 出不了网关(PII 防泄漏出口实测)
// 出发端:先读一次本地行李(internal-debug-flag 在,证明它进过行李),再 WebClient 自调用接收端,
// 把"接收端看到的行李头 + 接收端读到的行李"原样带回——出门名单与到达名单当场对账
package test.test176.controller;

import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@RequestMapping("/test176/egress")
public class EgressWhitelistController {

    private static final Logger log = LoggerFactory.getLogger(EgressWhitelistController.class);

    private final Tracer tracer;
    private final WebClient.Builder webClientBuilder;
    private final WebServerApplicationContext serverContext;

    public EgressWhitelistController(Tracer tracer, WebClient.Builder webClientBuilder,
                                     WebServerApplicationContext serverContext) {
        this.tracer = tracer;
        this.webClientBuilder = webClientBuilder;
        this.serverContext = serverContext;
    }

    /** Boot 注入的 WebClient.Builder 已带观测定制器(traceparent + 行李头的注入由它驱动) */
    @GetMapping("/check")
    public Mono<EgressReport> check() {
        // 第一步:出发端读本地行李——internal-debug-flag 是 local-fields,在本端应读得到
        var debug = tracer.getBaggage("internal-debug-flag");
        String localDebug = debug == null || debug.get() == null ? "(no-baggage)" : debug.get();
        // 第二步:自调用接收端(server.port: 0 → 运行期从 WebServer 取实际端口;
        // javap 规格:org.springframework.boot.web.server.context.WebServerApplicationContext.getWebServer()
        // → org.springframework.boot.web.server.WebServer.getPort(),Boot 4.1 包路径已从 web.context 迁至 web.server.context)
        WebServer webServer = serverContext.getWebServer();
        String url = "http://localhost:" + webServer.getPort() + "/test176/egress/receiver";
        log.info("出发端:本地行李 internal-debug-flag={}, 即将出门调 {}", localDebug, url);
        // 第三步:接收端回执拿全(出门名单/到达名单),与本端读值拼成对账报告
        return webClientBuilder.build().get()
                .uri(url)
                .retrieve()
                .bodyToMono(ReceiverView.class)
                .map(receiver -> new EgressReport(localDebug, receiver.receivedHeaders(),
                        receiver.baggageReads()));
    }

    /** 响应契约:本端读值 / 接收端收到的相关头(出门名单) / 接收端读到的行李(到达名单) */
    public record EgressReport(String localDebugFlag,
                               Map<String, String> receiverSawHeaders,
                               Map<String, String> receiverBaggageReads) {
    }

    /** 接收端回执结构(与 EgressReceiverController 的响应同构,record 契约跨"服务"传递) */
    public record ReceiverView(Map<String, String> receivedHeaders, Map<String, String> baggageReads) {
    }
}
```

```java
// test/test176/controller/EgressReceiverController.java —— 场景四的"下游服务":回显收到的行李头 + 自己读到的行李
// 单进程演下游:框架 tracing 过滤器先按 remote-fields 提取入站行李头,再轮到本工程的 TenantBaggageFilter
// (下游角色:没带显式身份头 → 保留提取值)。两个回显 = 白名单治理的对账单
package test.test176.controller;

import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.TreeMap;

@RestController
@RequestMapping("/test176/egress")
public class EgressReceiverController {

    /** 出门名单关注的名字:traceparent(链路号) + 全部行李形态头(无论拆头还是单头形态,名字里都带线索) */
    private static final String[] WATCHED = {
            "traceparent", "baggage", "tenant-id", "gray-flag", "user-id", "internal-debug-flag"
    };

    private static final Logger log = LoggerFactory.getLogger(EgressReceiverController.class);

    private final Tracer tracer;

    public EgressReceiverController(Tracer tracer) {
        this.tracer = tracer;
    }

    /** ServerWebExchange 作方法参数:WebFlux 原生支持,拿请求头不用额外工具类 */
    @GetMapping("/receiver")
    public Mono<ReceiverView> receive(ServerWebExchange exchange) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        Map<String, String> seen = headersSeen(headers);
        Map<String, String> reads = baggageReads();
        log.info("接收端:看到的行李相关头={}, 自己读到的行李={}", seen, reads);
        return Mono.just(new ReceiverView(seen, reads));
    }

    /** 出门名单对账:头名(小写归一)里含关注词的才算,值原样——接收端"看到了什么"的原文 */
    private Map<String, String> headersSeen(HttpHeaders headers) {
        Map<String, String> seen = new TreeMap<>();
        for (String name : headers.headerNames()) {
            String lower = name.toLowerCase();
            for (String watched : WATCHED) {
                if (lower.contains(watched)) {
                    seen.put(lower, String.join(",", headers.getOrEmpty(name)));
                    break;
                }
            }
        }
        return seen;
    }

    /** 自己读到的行李:四字段逐个读,TreeMap 排序输出才可逐字对照 */
    private Map<String, String> baggageReads() {
        Map<String, String> reads = new TreeMap<>();
        reads.put("tenant-id", readOrNoBaggage("tenant-id"));
        reads.put("gray-flag", readOrNoBaggage("gray-flag"));
        reads.put("user-id", readOrNoBaggage("user-id"));
        reads.put("internal-debug-flag", readOrNoBaggage("internal-debug-flag"));
        return reads;
    }

    /** 两级判空的标准读法(3.3 规格表):没字段/没值统一降级,响应里直读"行李没跟上" */
    private String readOrNoBaggage(String name) {
        var baggage = tracer.getBaggage(name);
        String value = baggage == null ? null : baggage.get();
        return value == null || value.isBlank() ? "(no-baggage)" : value;
    }

    /** 响应契约:看到的行李相关头 / 自己读到的行李四字段 */
    public record ReceiverView(Map<String, String> receivedHeaders, Map<String, String> baggageReads) {
    }
}
```

先看这次"过境"的完整旅程（谁出门、谁被拦下、谁到达）：

```mermaid
sequenceDiagram
    participant U as 合规评审（curl）
    participant W as 出发端过滤器+controller
    participant WIRE as HTTP 线上行李头
    participant R as 接收端（下游角色）
    U->>W: GET /test176/egress/check（X-Debug-Flag: verbose）
    Note over W: 四字段行李写入<br/>internal-debug-flag 本端可读 = verbose
    W->>WIRE: WebClient 自调用 receiver
    Note over WIRE: 出门名单：traceparent + 单 baggage 头<br/>+ tenant-id/gray-flag/user-id 字段名头<br/>internal-debug-flag 不在名单（local-fields 闸门）
    WIRE->>R: GET /test176/egress/receiver
    Note over R: tracing 过滤器提取 remote-fields<br/>下游角色保留行李：tenant-id=plant-a 在<br/>internal-debug-flag 读不到 → 默认 off
    R-->>W: 回执（出门名单 + 到达名单）
    W-->>U: 对账报告 JSON
```

这张图讲一遍行李的过境法则：出发端四字段都进行李（本端读值齐全），但**出门**走 `remote-fields` 白名单——`internal-debug-flag` 是 local-fields，闸门直接拦下；接收端只提取到白名单里的三个字段，debug 降到默认值 `off`。**PII/内部字段防泄漏不是靠"记得别放"，是靠字段键分组在传输层的物理隔离**。

✅ 立即验证（想考考它：出发端自己读得到的 debug 标，接收端为什么读不到？看到 `localDebugFlag:verbose` + 出门名单无 debug 头 + 到达名单 `internal-debug-flag:off` = 闸门成立）：

```bash
curl -s "http://localhost:$PORT/test176/egress/check" -H "X-Tenant-Id: plant-a" -H "X-Gray-Flag: canary" -H "X-User-Id: user-1024" -H "X-Debug-Flag: verbose"
```

预期输出（JSON；`traceparent` 里的号是随机样本值以实测为准，其余全确定性）：

```json
{"localDebugFlag":"verbose","receiverSawHeaders":{"baggage":"tenant-id=plant-a,gray-flag=canary,user-id=user-1024","gray-flag":"canary","tenant-id":"plant-a","traceparent":"00-6b0a3c66399adf0eeab529a369eb98d0-137b7cd70075fe45-01","user-id":"user-1024"},"receiverBaggageReads":{"gray-flag":"canary","internal-debug-flag":"off","tenant-id":"plant-a","user-id":"user-1024"}}
```

**判读**（出门名单的实测形态值得逐项读）：① `traceparent` 同号随行——出发端与接收端的日志行共享同一个 traceId（下方日志可见），链路跨"服务"延续（05 关的正题）；② 行李头是**双形态**出门——W3C 单头 `baggage: tenant-id=plant-a,gray-flag=canary,user-id=user-1024`（成员逗号分隔）**加**按字段名拆的独立头（`tenant-id: plant-a` 等三根，brave 桥 BaggagePropagation 的注入形态），两形态同量级，3.5.3 的按头限长要两份都算；③ 出门名单里**没有** `internal-debug-flag`——local-fields 闸门在传输层物理拦下；④ 到达名单里 debug=`off`——不是漏读，是接收端入口的默认档兜底（下游角色保留提取值、提取不到走兜底）。预期日志两行（同号跨"服务"的实证）：

```text
10:28:54.671 INFO  [6b0a3c66399adf0eeab529a369eb98d0/eab529a369eb98d0] t.t.c.EgressWhitelistController {tenant=plant-a, user=user-1024, gray=canary, debug=verbose} 出发端:本地行李 internal-debug-flag=verbose, 即将出门调 http://localhost:51453/test176/egress/receiver
10:28:54.711 INFO  [6b0a3c66399adf0eeab529a369eb98d0/04ad6a2ac93a36ba] t.t.c.EgressReceiverController {tenant=plant-a, user=user-1024, gray=canary, debug=off} 接收端:看到的行李相关头={baggage=tenant-id=plant-a,gray-flag=canary,user-id=user-1024, gray-flag=canary, tenant-id=plant-a, traceparent=00-6b0a3c66399adf0eeab529a369eb98d0-137b7cd70075fe45-01, user-id=user-1024}, 自己读到的行李={gray-flag=canary, internal-debug-flag=off, tenant-id=plant-a, user-id=user-1024}
```

顺手取场景二"转印跟写入走"的第二证——接收端（下游角色）入口也覆写了一次行李，它的 server span 也该带上 tag：

```bash
curl -s "http://localhost:$PORT/test176/spans/dump?nameContains=egress/receiver"
```

预期输出（`spanId` 样本值，tag 键值面确定性——`tenant-id`/`gray-flag` 在列，`user-id` 不在列（不在 tag-fields））：

```json
{"matched":1,"spans":[{"spanId":"04ad6a2ac93a36ba","name":"http get /test176/egress/receiver","tags":{"exception":"none","gray-flag":"canary","http.url":"/test176/egress/receiver","method":"GET","outcome":"SUCCESS","status":"200","tenant-id":"plant-a","uri":"/test176/egress/receiver"}}]}
```

**场景五：输入头防线·伪造被覆写、非法降级哨兵——客户端可控输入的机器版**

**业务现场**：行李头（和 `X-Tenant-Id` 一样）是**任何客户端都能写**的请求头（3.5.3）——伪造 `tenant-id` 让账单算到别人头上、蹭别人配额；塞一段超长或带特殊字符的值攻击下游解析。**痛点**：透传式写法（读到什么写什么）让伪造值直接进行李——归因污染、注入攻击全开。**落点**：入口过滤器的**覆写式写入**（从鉴权结果取值，客户端同名头一律视为不可信输入）+ **格式闸门**（不过校验降级固定哨兵）。**设计要点**：两个 curl 两类攻击——伪造头（合法显式身份 + 伪造行李头同车）与非法格式（大写+特殊符号），判定字段直接给出机器结论。

```java
// test/test176/controller/EntryGuardController.java —— 场景五:输入头防线——伪造被覆写、非法格式降级哨兵
// 两个 curl 打同一端点,靠头组合区分:
// ① 伪造:带合法 X-Tenant-Id + 伪造的行李形态头 → 覆写赢,响应里是合法值;
// ② 非法:X-Tenant-Id 带大写与特殊符号 → 格式闸门拦下,行李里写入固定哨兵 UNATTRIBUTED
package test.test176.controller;

import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/test176/security")
public class EntryGuardController {

    private static final Logger log = LoggerFactory.getLogger(EntryGuardController.class);

    private final Tracer tracer;

    public EntryGuardController(Tracer tracer) {
        this.tracer = tracer;
    }

    @GetMapping("/entry-guard")
    public Mono<EntryGuardReport> guard(
            @RequestHeader(value = "X-Tenant-Id", required = false) String submitted,
            @RequestHeader(value = "baggage-tenant-id", required = false) String forgedBaggageHeader) {
        // 此刻行李已被过滤器按"鉴权结果覆写"写过:伪造头(若被提取)与非法输入都活不过那道覆写
        var baggage = tracer.getBaggage("tenant-id");
        String finalTenant = baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
        // 判定:最终行李 = 提交的合法头 → 覆写赢;= 哨兵 → 格式闸门拦下;其他情况打印实际值供对账
        String verdict = EntryGuardReport.verdictOf(submitted, finalTenant);
        log.info("入口防线:提交头={}, 伪造行李头={}, 最终行李={}, 判定={}",
                submitted, forgedBaggageHeader, finalTenant, verdict);
        return Mono.just(new EntryGuardReport(submitted, forgedBaggageHeader, finalTenant, verdict));
    }

    /** 响应契约:提交头原文 / 伪造行李头原文 / 最终行李值 / 机器判定(与正文三道防线一一对应) */
    public record EntryGuardReport(String submittedHeader, String forgedBaggageHeader,
                                   String finalTenantInBaggage, String verdict) {

        /** 判定表:伪造输给覆写(防线一)、非法输给格式闸门(防线三),输出可逐字对照 */
        static String verdictOf(String submitted, String finalTenant) {
            if (submitted != null && submitted.equals(finalTenant)) {
                return "OVERWRITE-WINS: 伪造/提取值被鉴权结果替换(防线一:写入权只在服务端入口)";
            }
            if ("UNATTRIBUTED".equals(finalTenant)) {
                return "SENTINEL-DEGRADED: 输入未过格式闸门,降级为固定哨兵(防线三:格式校验)";
            }
            return "OTHER: 提交头=" + submitted + ", 最终行李=" + finalTenant + "(读实测对账)";
        }
    }
}
```

✅ 立即验证（想考考它：伪造的行李头和非法格式的身份头，各自死在哪道防线上？看到 `OVERWRITE-WINS` = 防线一覆写赢；看到 `SENTINEL-DEGRADED` = 防线三闸门拦下）：

```bash
curl -s "http://localhost:$PORT/test176/security/entry-guard" -H "X-Tenant-Id: plant-a" -H "baggage-tenant-id: someone-else"
curl -s "http://localhost:$PORT/test176/security/entry-guard" -H "X-Tenant-Id: PLANT_A!"
```

预期输出（两条，全确定性、两次冷启动逐字一致）：

```json
{"submittedHeader":"plant-a","forgedBaggageHeader":"someone-else","finalTenantInBaggage":"plant-a","verdict":"OVERWRITE-WINS: 伪造/提取值被鉴权结果替换(防线一:写入权只在服务端入口)"}
{"submittedHeader":"PLANT_A!","forgedBaggageHeader":null,"finalTenantInBaggage":"UNATTRIBUTED","verdict":"SENTINEL-DEGRADED: 输入未过格式闸门,降级为固定哨兵(防线三:格式校验)"}
```

预期日志（两行；注意第二条日志槽位 `tenant=UNATTRIBUTED`——哨兵进了行李，所以也进了日志和指标 tag，这正是"固定常量才能当兜底值"的意义：告警可以直接写 `tag=tenant:UNATTRIBUTED`）：

```text
10:28:54.756 INFO  [6b0a3c668757ee849090c4042135e6d9/9090c4042135e6d9] t.t.controller.EntryGuardController {tenant=plant-a, user=anonymous, gray=stable, debug=off} 入口防线:提交头=plant-a, 伪造行李头=someone-else, 最终行李=plant-a, 判定=OVERWRITE-WINS: 伪造/提取值被鉴权结果替换(防线一:写入权只在服务端入口)
10:28:54.775 INFO  [6b0a3c66c16cd3fe1019405788f7355a/1019405788f7355a] t.t.controller.EntryGuardController {tenant=UNATTRIBUTED, user=anonymous, gray=stable, debug=off} 入口防线:提交头=PLANT_A!, 伪造行李头=null, 最终行李=UNATTRIBUTED, 判定=SENTINEL-DEGRADED: 输入未过格式闸门,降级为固定哨兵(防线三:格式校验)
```

**判读**：防线二（`server.max-http-request-header-size` 整请求头总闸，默认 8KB）是传输层配置闸，本 demo 不单演——要复现就发一根 9KB 的垃圾头看连接被拒，工程上配一次就忘。两条攻击的共同点：**行李的最终值由服务端入口决定，不由客户端决定**。还有一层要读出来：识别为 remote-field 的字段名形态头（`tenant-id:` 等）同样是客户端可造的——内部服务"信任行李"的前提是**网关收口**（入口校验覆写一次，07 关 §7.3 的最小一致集），不能把"信任行李"理解成"免校验"。

**场景六：异步逃逸·裸线程池丢行李、快照外套救回——丢失点③的机器版**

**业务现场**：Agent 的工具执行、批量计算、外部系统回调常要交到自建线程池——偶发地，这些请求的指标里冒出 `tenant=UNATTRIBUTED`（3.5.1 丢失点③），必现排查又查不出配置问题。**痛点**：行李靠 ThreadLocal 跟人走，裸线程池的线程不继承任何上下文——不报错、只丢维度（静默失效），偶发特征让它成了最难缠的一类丢失。**落点**：`ContextSnapshot.captureAll()`（从当前线程捕获快照，3.5.1 规格表）+ `snapshot.wrap(task)`（执行前装、执行后卸的外套）。**设计要点**：同一份读行李的任务两种交法各跑一次——裸交 vs 快照外套，控制台两行输出按交法自报家门，结果差就是丢失点③的机器证据。

```java
// test/test176/controller/AsyncSnapshotController.java —— 场景六:异步逃逸——裸线程池丢行李、快照外套救回(丢失点③)
// 正文 3.5.1 的机器版:同一个任务丢进裸线程池,不包外套读不到行李(偶发 UNATTRIBUTED 的根因),
// 用 ContextSnapshot.captureAll + wrap 包上"执行前装、执行后卸"的外套再交出去,行李跟人走
package test.test176.controller;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.micrometer.context.ContextSnapshot;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test176/async")
public class AsyncSnapshotController {

    private static final Logger log = LoggerFactory.getLogger(AsyncSnapshotController.class);

    /** 场景专用裸线程池:不走 Reactor,ThreadLocal 不跟人走——这就是丢失点③的现场(守护线程,不挡 JVM 退出) */
    private final ExecutorService escapePool = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "escape-pool");
        thread.setDaemon(true);
        return thread;
    });

    private final Tracer tracer;

    public AsyncSnapshotController(Tracer tracer) {
        this.tracer = tracer;
    }

    /**
     * 阻塞等线程池结果 → 挪到 boundedElastic 上做(禁止在事件循环上 block);
     * 自动传播已开(Hooks),boundedElastic 上仍处在行李作用域里,快照从这里拍才拍得到行李
     */
    @GetMapping("/snapshot")
    public Mono<SnapshotReport> snapshot() {
        return Mono.fromCallable(this::runBothTasks)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 同一份读行李的任务,两种交法各跑一次:裸交 vs 快照外套——结果差就是丢失点③的证据 */
    private SnapshotReport runBothTasks() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(2);
        // 交法一:裸交——执行线程上没有上下文,行李读不到(偶发 UNATTRIBUTED 就是这么来的)
        escapePool.execute(readTask("裸交", latch));
        // 交法二:在上下文还活着的当前线程拍快照,把任务包上外套再交出去——执行前装、执行后卸
        ContextSnapshot snapshot = ContextSnapshot.captureAll();
        escapePool.execute(snapshot.wrap(readTask("快照外套", latch)));
        // 两个任务都跑完才出报告(限时 5 秒兜底,防死锁拖垮响应)
        if (!latch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("线程池任务 5 秒内未完成");
        }
        // 回执读一次本线程(boundedElastic)的行李:自动传播开着的对照面
        var baggage = tracer.getBaggage("tenant-id");
        String callerTenant = baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
        return new SnapshotReport(callerTenant,
                "控制台两行 [线程 escape-pool] 输出按交法自报家门:裸交=(no-baggage),快照外套=租户值");
    }

    /** 读行李的任务体:两级判空,读不到统一降级为 "(no-baggage)" 占位;行首自报交法——两任务并行,完成序不定,靠标签对号 */
    private Runnable readTask(String label, CountDownLatch latch) {
        return () -> {
            var baggage = tracer.getBaggage("tenant-id");
            String value = baggage == null ? null : baggage.get();
            System.out.println("[线程 " + Thread.currentThread().getName() + "][" + label + "] 读行李 tenant-id = "
                    + (value == null || value.isBlank() ? "(no-baggage)" : value));
            latch.countDown();
        };
    }

    /** 响应契约:boundedElastic 对照面读值 / 线程池两行输出的判读指引(判读对象在控制台) */
    public record SnapshotReport(String callerTenantOnBoundedElastic, String poolTasksVerdict) {
    }
}
```

再看一遍这次"逃逸与救援"的时序（谁丢了行李、外套怎么把它送过去）：

```mermaid
sequenceDiagram
    participant U as 值班（curl）
    participant BE as boundedElastic 线程
    participant P as escape-pool 裸线程池
    U->>BE: GET /test176/async/snapshot（X-Tenant-Id: plant-a）
    Note over BE: 自动传播(Hooks)把行李带过算子边界<br/>本线程读行李 = plant-a
    BE->>P: execute(readTask) 裸交
    Note over P: 执行线程无任何上下文<br/>读行李 = (no-baggage)
    BE->>BE: ContextSnapshot.captureAll() 拍快照
    BE->>P: execute(snapshot.wrap(readTask)) 快照外套
    Note over P: 执行前装 ThreadLocal、执行后卸<br/>读行李 = plant-a
    BE-->>U: SnapshotReport JSON
```

这张图讲一遍丢失点③的病理与处方：行李活在 ThreadLocal 里，裸线程池的线程"不跟人走"——裸交的任务读行李得到空；快照外套在**上下文还活着**的线程里把状态拍成不可变对象，任务执行前装、执行后卸。**治本用 `wrapExecutor`（池级，池里现在和将来的任务全兜住），治点用 `wrap`（任务级）**——3.5.1 的判据原话。

✅ 立即验证（想考考它：同一个线程池、同一份任务，包不包外套差多少？看到裸交行 `(no-baggage)`、快照外套行 `plant-a` = 丢失点③成立且可恢复）：

```bash
curl -s "http://localhost:$PORT/test176/async/snapshot" -H "X-Tenant-Id: plant-a"
```

预期输出（JSON，全确定性）：

```json
{"callerTenantOnBoundedElastic":"plant-a","poolTasksVerdict":"控制台两行 [线程 escape-pool] 输出按交法自报家门:裸交=(no-baggage),快照外套=租户值"}
```

预期控制台输出（两行；两个任务并行执行，**两行的先后可能互换**——按方括号里的交法标签对号，行的内容确定性）：

```text
[线程 escape-pool][快照外套] 读行李 tenant-id = plant-a
[线程 escape-pool][裸交] 读行李 tenant-id = (no-baggage)
```

**判读**：`callerTenantOnBoundedElastic:plant-a` 这一面也别漏看——boundedElastic 是 Reactor 的调度器，`Hooks.enableAutomaticContextPropagation()` 开着时行李**自动**跟过算子边界；只有**逃出 Reactor 体系**的裸线程池才需要手动快照。所以 3.5.1 丢失点③的恢复判据可以再精确一档：**先问线程归谁管**——Reactor 管的（boundedElastic/parallel）开 Hook 即可，Reactor 不管的自建池才上 `wrapExecutor`。

❓ **一问自查**：六个场景各自把"行李的哪条机制"变成了机器可判定的凭据？（判据：场景一 → 写入一次、任意层读（§3.3 作用域 API + doFinally 收口形态）；场景二 → tag-fields 转印挂在写入瞬间、落点是当时在场的 span（§3.4 + `tagSpanIfOnTagList` 实测）；场景三 → user-id 三通道分档——remote-fields 随行、correlation 进日志、tag-fields 排除（§3.4.2 红线）；场景四 → local-fields 传输层物理隔离 + remote-fields 白名单出门 + 单 baggage 头与字段名头双形态（§3.2/§3.5）；场景五 → 覆写式写入挡伪造、格式闸门降级固定哨兵（§3.5.3 防线一/三）；场景六 → 逃出 Reactor 的裸线程池靠 `ContextSnapshot.wrap` 救回、Reactor 自家调度器靠 Hook 自动传播（§3.5.1 丢失点③）。）

## 3.8 本关交付与下一关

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

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §3.7 企业级应用场景（15 行行业速查总表〔多租户 SaaS 计费归因/平台工程灰度发布/金融用户操作审计/互联网医疗数据出境/电商大促租户慢链/出行派单审计/政务一网通办/在线教育多校区/游戏多渠道服/能源场站运维/物流干线运单/内容平台 A/B 实验/保险理赔工单/银行渠道运营/全行业行李治理评审——行业+落点组合与 13 夹各篇场景节零重复，视角 = 行李的六种行业变现：归因/灰度/审计/出境/防线/逃逸〕+ 6 场景 × test176 自包含 demo 工程〔包根 test.test176，Boot 4.1 单工程零 LLM 零桩模型——baggage 长在 HTTP/日志/span 层，9 条 curl 一次冷启全跑完：①租户归因贯穿两层——签名零租户参数、controller+工具层双读值一致 + 日志 MDC 槽位 `tenant=plant-a`；②金丝雀标签转印——"导出端替身"brave SpanHandler 收闭合 span tag 面，机器断言转印时机 = 写入瞬间、落点 = 当时在场的 span（server span 带 tenant-id/gray-flag、写入后新开的子 span tag 面为空）+ 1 时序图；③user-id 三通道分档——remote-fields 随行 + correlation 进日志 + tag-fields 排除，`userIdInSpanTags:false` 机器版红线表；④白名单治理对账——WebClient 自调用接收端（单进程演跨服务），出门名单（单 `baggage` 头 + 按字段名拆头双形态 + traceparent 同号，`internal-debug-flag` 被 local-fields 闸门物理拦下）与到达名单（tenant-id 在、debug 降级默认值）两头对账 + 1 时序图 + 下游角色 server span 也落 tag 的第二证；⑤输入头防线两连——伪造行李头 `OVERWRITE-WINS`（覆写赢）、非法格式 `SENTINEL-DEGRADED`（降级固定哨兵进日志/指标 tag 可告警）；⑥异步逃逸——裸线程池裸交 `(no-baggage)` vs `ContextSnapshot.wrap` 快照外套 `plant-a`（丢失点③机器版，Reactor 自家调度器开 Hook 自动传播、自建池才需外套的判据精化）〕；**实证新知三条**：① `createBaggageInScope` 的 close 恢复旧值语义（`BraveBaggageInScope.close()` 字节码 updateValue(context, previousBaggage) + 两形态对照实测）——Boot 4.1 + WebFlux 过滤链 defer 式、下游过滤器/控制器在过滤方法 return 之后执行，try-with-resources"return 即关"形态下订阅期读点全部读空，读点在订阅期的链路必须用 doFinally 收口形态（场景过滤器 + 正文 §3.3 补"订阅期读点的形态实测"注记）；② 转印时机 = 写入瞬间对当时在场的 span（`tagSpanIfOnTagList()` javap + dump 实测，正文 §3.4 补"转印时机实测"注记修正"每个 span 自动带"直觉）；③ **出门行李头双形态实测**——W3C 单头 `baggage`（成员逗号分隔）+ 按字段名拆的独立头（`tenant-id:`/`gray-flag:`/`user-id:`，brave BaggagePropagation 注入）同车出门，05 关"baggage-<字段名> 独立头"的抓包口径在本栈（Boot 4.1 + micrometer-tracing-bridge-brave 1.7.0）复测为"字段名即头名"（预存口径候选，登记夹级 master 裁决）；铁律 0 javap 补证：micrometer-tracing 1.7.0 `Span` 接口只有写 tag 无读 tag、`Tracer.nextSpan()/withSpan(Span)` 返回 `SpanInScope`、`BaggageInScope extends Closeable`；brave 6.3.1 `SpanHandler.end(TraceContext,MutableSpan,Cause)`（返回 false = 从导出链丢弃该 span）+ `MutableSpan.tags()` 返回迭代序未定义 Map（TreeMap 排序兜底）；Boot 4.1 `BraveAutoConfiguration.braveTracing` 收集 `List<brave.handler.SpanHandler>` Bean、`WebServerApplicationContext.getWebServer().getPort()`（包路径 4.1 已迁 `org.springframework.boot.web.server.context`）、`BravePropagationConfigurations$PropagationWithBaggage` 走 brave `BaggagePropagation.FactoryBuilder` + `CorrelationScopeDecorator`（MDC）；**Boot 4 拆模块教训复现**：`spring-boot-webclient` 必须单列——WebClient.Builder 自动装配与观测定制器不在 webflux starter 里，缺它启动直接报 Bean not found；零 LLM 零网络出网（WebClient 回环自调用）、零真实模型调用；全部 /tmp/test176 实跑取证（A 冷启 51453 全序列 9 curl / A2 二次冷启 51495 同序列，结构字段逐字一致、随机号各不同；场景六两行控制台输出两轮交法先后互换，按标签对号口径注明）；原 §3.7「本关交付与下一关」顺移 §3.8（篇内 §3.7 零自引；跨篇引用面 grep 全过——05 篇引 03 关 3.2、07/08/09 篇引 03 关机制名、02 篇引 03 关、01 篇引 03 关，全部无 §3.7 节号锚，零受累）；篇尾补建变更史（本篇原无）
