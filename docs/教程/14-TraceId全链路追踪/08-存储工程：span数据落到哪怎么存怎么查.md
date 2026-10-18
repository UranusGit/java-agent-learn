# 存储工程：span 数据落到哪、怎么存、怎么查

> **定位**：回答工业级三问的第一个——**怎么落地、怎么存储**。span 从应用吐出来只是开始：走什么管道（直发 vs Collector 汇聚）、落到什么后端（Zipkin 内存/ES/ClickHouse/Tempo）、存储建模为什么决定查询能力（traceId 点查 vs 标签组合查）、TTL 与体积怎么管。本关是选型+建模+容量的架构师课，代码给"应用侧导出配置"（零改码）与"查询路径"两段真实可跑的部分，后端安装遵循零额外安装偏好——只给坐标与配置，装不装由你决定。
>
> **读者画像**：完成 00-07 关，要把 span 从"demo 日志里的号"变成"可运营的存储资产"。
>
> **前置阅读**：[教程 14-TraceId全链路追踪/07-管控分离微服务落地：traceId架构 §7.3]（分级采样——存储体量的第一道闸）。


## 8.1 全景：span 从产生到可查的四级流水线

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 应用侧
        A["Agent 服务<br/>（span 产生）"] --> B["内存批量缓冲<br/>max-queue-size=2048<br/>max-batch-size=512"]
    end
    B -->|"导出协议<br/>（Zipkin JSON / OTLP）"| C{"路径选型"}
    C -->|"小规模：直连"| D["存储后端<br/>（ES/ClickHouse/内存）"]
    C -->|"中大规模：经 Collector"| E["OTel Collector<br/>（_tail 采样/脱敏/改流/多路分发_）"]
    E --> D
    D --> F["查询面<br/>（UI/API/告警）"]
```

四级各自回答一个问题：

| 级 | 问题 | 工业答案 |
|----|------|---------|
| 缓冲 | 应用别被慢后端拖死 | Boot 自带批量+超时（8.2 实证键） |
| 传输 | 谁来送 | 小规模直发；规模上来必加 Collector（8.3） |
| 存储 | 存哪、怎么建模 | 8.4 选型矩阵 |
| 查询 | 谁查、查多快 | 8.5 查询路径 |

## 8.2 应用侧导出：全部是配置，零改码（配置元数据实证）

### 路线 A：Zipkin 协议（本系列主线，简单直接）

> **需在 pom.xml 中添加依赖**（00 关两坐标之上追加；`spring-boot-starter-zipkin` 内部已含 bridge-brave 与 zipkin 模块，加了它前两关的 ② 可被覆盖，但显式保留无害）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-zipkin</artifactId>
</dependency>
```

```yaml
# application-observation.yml（追加段；Boot 4.1 配置元数据实证的键与默认值）
management:
  tracing:
    sampling:
      probability: 1.0          # 学习期全采；生产回到 07 关分级策略
    export:                     # ★ 键名修正：zipkin 四键 3.2.0 起 error 级废弃，现挂 export 下（旧 management.zipkin.tracing.* 在 4.1.0 不再绑定，自定义值会静默失效）
      zipkin:
        endpoint: http://localhost:9411/api/v2/spans   # 默认值即此（实证）
        connect-timeout: 1s       # 默认 1s
        read-timeout: 10s         # 默认 10s
        encoding: json            # 默认 json
```

> **路线 A 配置键规格**：这张表回答"五个键各是什么类型、默认多少、什么时候要动它"（spring-boot-zipkin 4.1.0 / spring-boot-micrometer-tracing 4.1.0 配置元数据逐键实证）。
>
> | 配置键 | 类型 | 默认值 | 作用 |
> |---|---|---|---|
> | `management.tracing.sampling.probability` | Float | `0.1` | 头部采样率，0.0~1.0；学习期写 1.0 全采 |
> | `management.tracing.export.zipkin.endpoint` | String | `http://localhost:9411/api/v2/spans` | Zipkin 上报地址（v2 JSON API） |
> | `management.tracing.export.zipkin.connect-timeout` | Duration | `1s` | 建连超时——后端不可达时每次上报最多拖 1s |
> | `management.tracing.export.zipkin.read-timeout` | Duration | `10s` | 读超时 |
> | `management.tracing.export.zipkin.encoding` | Encoding 枚举 | `json` | 上报体编码，取值仅 `json` / `proto3` |
>
> 历史键辨析：`management.zipkin.tracing.*` 四键自 3.2.0 起 **error 级废弃**（replacement 即上表 export 路径）——4.1.0 中旧键不再绑定，写旧键不报错但**自定义值静默失效**（本组恰好默认值相同才看不出异常）；上面 yaml 的 ★ 注释即此修正。

### 路线 B：OTLP 协议（已定 OTel 栈/要用 Collector 时选）

> **需在 pom.xml 中添加依赖**（OTel 桥；需引入后按 8.2 键核对——以下键已从 `spring-boot-micrometer-tracing-opentelemetry` 4.1.0 配置元数据实证）：

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-tracing-bridge-otel</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-micrometer-tracing-opentelemetry</artifactId>
</dependency>
```

> 坐标注：`micrometer-tracing-bridge-otel` 已由 micrometer-tracing-bom 1.7.0 管理版本（坐标真实，但本机未下载该 jar，桥接类需引入依赖后 javap 实证）；`spring-boot-micrometer-tracing-opentelemetry` 4.1.0 的传递依赖为 `spring-boot-opentelemetry`（OTel SDK 1.62.0）+ `spring-boot-micrometer-tracing`（pom 实证）。

```yaml
management:
  opentelemetry:
    tracing:
      export:
        otlp:
          endpoint: http://localhost:4318/v1/traces    # OTLP HTTP
          compression: gzip                            # 默认 none，跨网段建议 gzip
        max-queue-size: 2048      # 默认（实证）：应用侧缓冲上限
        max-batch-size: 512       # 默认（实证）
        schedule-delay: 5s        # 默认（实证）：批量刷出周期
      limits:
        max-attributes: 128       # 默认（实证）：单 span 属性上限——防脏 span 撑爆存储
      sampler: parent-based-trace-id-ratio   # 默认（实证）：继承上游采样决策
```

> **路线 B 配置键规格**：这张表回答"OTLP 路线七个键的类型、默认值与相互约束"（spring-boot-micrometer-tracing-opentelemetry 4.1.0 配置元数据逐键实证）。
>
> | 配置键 | 类型 | 默认值 | 作用 |
> |---|---|---|---|
> | `management.opentelemetry.tracing.export.otlp.endpoint` | String | 无默认（**必填**） | OTel Collector 的 HTTP API 地址 |
> | `management.opentelemetry.tracing.export.otlp.compression` | Compression 枚举 | `none` | 载荷压缩（可 `gzip`，跨网段建议开） |
> | `management.opentelemetry.tracing.export.max-queue-size` | Integer | `2048` | 应用侧待导出 span 队列上限，满了即丢 |
> | `management.opentelemetry.tracing.export.max-batch-size` | Integer | `512` | 每批导出的上限，**须 ≤ max-queue-size** |
> | `management.opentelemetry.tracing.export.schedule-delay` | Duration | `5s` | 两次导出之间的间隔 |
> | `management.opentelemetry.tracing.limits.max-attributes` | Integer | `128` | 单 span 属性条数上限——防脏 span 撑爆存储 |
> | `management.opentelemetry.tracing.sampler` | Sampler 枚举 | `parent-based-trace-id-ratio` | 六个取值之一（ALWAYS_ON / ALWAYS_OFF / TRACE_ID_RATIO / PARENT_BASED_* 三变体） |
>
> 同族相邻键（同一元数据源，按需再取）：`...otlp.connect-timeout`、`...otlp.timeout`（均默认 10s）、`...export.timeout`（30s，超时取消整批）、`...export.include-unsampled`（false）、`...limits.max-events`（128）、`...limits.max-attribute-value-length`（无默认）。注意 4.0.0 起旧前缀 `management.otlp.tracing.*` 与 `management.tracing.opentelemetry.export.*` 均为 error 级废弃（replacement 即本表现名）。

> 路线 A/B 二选一：brave 桥与 otel 桥不要同时上（两个 Tracer 实现打架）。

**落地动作**：加依赖+配置后重启，`curl -X POST http://localhost:8080/chat -d "message=现在几点了"`，span 即开始批量外发——应用侧的"落地"就这么多，剩下的都是存储侧的事。

## 8.3 为什么中大规模要加 Collector（管道架构）

先算应用直连后端的三笔账：**每加一个观测后端就要改一次应用、每条遥测重复发送 N 份、无统一清洗**。再叠加直连模式的三个死穴，Collector 一并解决：

1. **尾部采样需要"看到整条链再决策"**——应用侧头采样（07 关 7.3 图上半）在链路开头就决定了，错误链可能恰好没被采样。Collector 把多个服务发来的 span 按 traceId 聚齐后**尾部决策**（取舍细则见下方块）。
2. **脱敏/改流**集中一处：PII/Prompt 内容在进存储前剥掉（不用七个服务各改一遍），03/04 关红线在这里有唯一执行点。
3. **多路分发**：同一份 span 既进 APM 又进数据湖（09 关飞轮用），Collector 的 pipeline 一次配置。

Collector 的管道骨架是固定三段——**receivers 接收 → processors 处理 → exporters 导出**。Agent 场景每段的组件与关键能力：

| 段 | 组件（典型） | Agent 场景关键能力 |
|----|----|-------------------|
| receivers | `otlp` | OTLP 接收（gRPC/HTTP），多服务统一入口 |
| processors | `batch` / `attributes` / `redaction` / `tail_sampling` | **batch**（攒批提吞吐）、**attributes**（补租户/业务线标签）、**redaction**（Prompt/PII 脱敏——遥测里的敏感内容在进存储前统一清洗）、**tail_sampling**（取舍见下） |
| exporters | Prometheus / Tempo / Jaeger / Langfuse 各一 | 指标→Prometheus、Trace→Tempo/Jaeger、LLM 专用→Langfuse，多路分发一次配置 |

**尾部采样的取舍**（Agent 遥测的采样决策全在本块；07 关 7.3 的分级策略总表指向这里）：

- **错误/DEGRADED 的 trace 必留**——排障证据，一条不能丢。
- **慢调用必留**——落在 P99 之外的链就是你要排障的对象。
- **正常快调用按比例采样**（如 5%）——成本与覆盖的平衡点。
- **成本相关指标（usage）不走采样**——指标是预聚合的，不受 trace 采样影响：采样率压到 5%，Token 计量（07 关）与成本归因（09 关）依然全额可用。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A1["网关"] & A2["编排"] & A3["Agent 执行"] & A4["工具服务"] --> C["OTel Collector"]
    C --> P1{"尾部采样策略"}
    P1 -->|"错误/慢链"| S1["APM 存储<br/>（Tempo/ClickHouse）"]
    P1 -->|"正常链 5%"| S1
    C --> P2["脱敏 processor"]
    C --> S2["数据湖副本<br/>（09 关评估飞轮）"]
```

（三段组件的能力定位见上表；组件的**具体配置语法**属 OTel 项目而非 Spring SDK，按需查阅 [OTel Collector 文档](https://opentelemetry.io/docs/collector/)，本文不编造配置细节。）

## 8.4 存储选型矩阵：建模决定查询能力

先立**存储建模的核心矛盾**：span 查询只有两种形态——

- **点查**：已知 traceId，取整条链（排障 SOP 第 3 步）。
- **组合查**：按标签+时间窗找 trace 列表（"plant-b 租户最近 1 小时的错误链"）。

后端选型本质是选这两种查询的实现方式：

| 后端 | 建模方式 | 点查 | 组合查 | 运维成本 | 适用 |
|------|---------|------|--------|---------|------|
| Zipkin 内存 | `Map<traceId, spans>` | 极快 | 弱 | 零 | 学习/demo |
| Zipkin + ES | traceId 做路由键的文档 | 快 | 强（倒排） | 中（ES 集群） | 中小规模通用 |
| ClickHouse | 大宽表（span 一行） | 中（需 traceId 索引列） | 极强（列存聚合） | 中高 | 重分析/自建平台 |
| Grafana Tempo | 对象存储（S3）+ traceId 哈希分片 | 快 | 弱（靠 exemplar/派生指标） | 低（对象存储便宜） | 海量+低成本，"只点查"哲学 |
| 商用 APM | 厂商托管 | 快 | 强 | 花钱 | 不想自建 |

选型三问（ADR 风格，[教程 21-架构决策与工程方法论]）：

1. **排障入口是"报障号点查"还是"主动巡检组合查"？** 只前者 → Tempo 的"廉价点查"足够；要后者 → ES/ClickHouse。
2. **span 量级？** 粗算：`日请求数 × 平均 span/请求 × 平均 span 字节数 × 采样率`。10 万日请求 × 40 span × 1KB × 5% ≈ 200MB/日——对象存储随便放；100% 采样 × 100 倍流量就要 ClickHouse 分区表+TTL 硬扛。
3. **要不要把 span 当分析资产？**（09 关成本归因/飞轮）要 → 列存（ClickHouse）优势放大。

ClickHouse 建模示例（span 宽表，教学示意 DDL）：

```sql
-- 概念 DDL（教学示意；列名对齐 OTel span 语义约定，非任何 SDK API）
CREATE TABLE spans
(
    trace_id    String,            -- ★ 点查主键第一列
    span_id     String,
    parent_id   String,
    name        LowCardinality(String),   -- ★ 低基数列：span 名（不是用户输入！）
    kind        LowCardinality(String),
    tenant_id   LowCardinality(String),   -- ★ 03/07 关 baggage tag 进列——组合查的钥匙
    is_error    UInt8,
    duration_ms UInt32,
    start_time  DateTime,
    attributes  Map(String, String)       -- 高基数杂项收进 Map，不建索引
)
ENGINE = MergeTree
PARTITION BY toDate(start_time)           -- ★ 按天分区：TTL 删除=整分区落盘即走
ORDER BY (trace_id, start_time)           -- ★ 点查主键
TTL start_time + INTERVAL 14 DAY;         -- ★ 04 关留存红线在存储层的落地
```

三个建模铁律（任何后端通用）：

- **低基数列显式声明、高基数塞非索引区**——`tenant_id`（有限枚举）可索引，`work-order-id`（近似无限）只留 attributes，跟 03 关 tag-fields 一个道理。
- **TTL 与分区对齐**：删除靠整分区过期，不做行级 delete。
- **traceId 永远是第一索引列**：全部分析路径的第一步都是"按号取链"。

## 8.5 查询路径：怎么查（含可直接跑的 API）

### Zipkin 查询 API（工具公开 REST 契约，[Zipkin API 文档](https://zipkin.io/zipkin-api/)）

```bash
# ① 点查：按 traceId 取整条链（排障 SOP 第 3 步的机械化）
curl -s http://localhost:9411/api/v2/trace/64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c | python3 -m json.tool | head -30

# ② 组合查：近 1 小时、服务名 = demo01、有错误的 trace 列表
curl -s "http://localhost:9411/api/v2/traces?serviceName=demo01&lookback=3600000&limit=10"
```

### 自建查询面（与 04 关档案打通）

工业平台通常不让所有人直连 APM——在控制面封一个只读查询端点，校验权限后代理后端。骨架（完整文件，Zipkin 后端版；零新依赖，WebClient 已有）：

```java
// src/main/java/demo/demo01/controller/TraceQueryController.java（本关完整版）
package demo.demo01.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/trace-api")
public class TraceQueryController {

    private final WebClient zipkin;   // ★ 复用 05 关自动装配 Builder；baseUrl 指向存储后端

    @Autowired
    public TraceQueryController(WebClient.Builder builder) {
        this.zipkin = builder.baseUrl("http://localhost:9411").build();
    }

    // 点查：GET /trace-api/{traceId} —— 排障 SOP 第 3 步的内部封装
    @GetMapping(value = "/{traceId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> byTraceId(@PathVariable String traceId) {
        return zipkin.get().uri("/api/v2/trace/{id}", traceId)
                .retrieve()
                .bodyToMono(String.class);   // ★ 原样转发 JSON；生产在此叠加权限校验与字段脱敏
    }
}
```

验证（先完成 8.2 路线 A 且 Zipkin 已在 9411 端口跑起来，否则此步跳过——零安装偏好下它是可选项）：

```bash
TID=$(curl -si -X POST http://localhost:8080/chat -d "message=现在几点了" | grep -i '^x-trace-id' | tr -d '\r' | awk '{print $2}')
curl -s "http://localhost:8080/trace-api/$TID" | python3 -m json.tool | head -20
```

## 8.6 容量与留存：把 04 关红线落到存储层

| 层 | 动作 | 对应 |
|----|------|------|
| 产生 | 分级采样（错误链必留；usage 走指标，不受采样影响） | 07 关 7.3 → 8.3 |
| 管道 | Collector 脱敏 + max-attributes=128 限属性 | 8.2/8.3 |
| 语义 | LLM/工具/检索 Span 按 gen_ai 约定命名（自定义扩展用自有前缀避免冲突） | [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §11.5] |
| 存储 | 分区+TTL（span 14 天 / 日志 7~30 天 / 档案 90 天+） | 04 关红线表 |
| 查询 | 控制面代理+鉴权+脱敏 | 8.5 |
| 冷数据 | 超留存期归档对象存储（合规要长留时只归档"档案"不归档 span） | [教程 19-AI治理与合规] |

一条架构师经验：**留存预算谈不下来时，先砍 span 采样率、再砍 span 留存、最后才动档案**——档案是审计底线，span 是排障奢侈品，优先级天然分明。

适用场景：任何 span 要出 demo 的系统；多服务+多团队（Collector 脱敏统一执行点）；有"按租户查链路"运营需求的 SaaS（低基数租户列是钥匙）。

不适用场景：单体+单人（Zipkin 内存都嫌重，日志 grep 足够）；只看指标不看 Trace 的纯指标监控（tail_sampling 与 gen_ai Span 语义都用不上）；已有成熟 APM 且不涉 LLM 的传统微服务（gen_ai 约定只服务 AI 链路）；合规禁止 span 含 prompt 内容的行业——先上脱敏管道再谈存储（`spring.ai.chat.observations.log-prompt` 保持关闭，[教程 05-SpringAI核心机制/10-MCP协议]）。

## 8.7 常见误区

- **两个桥同时上**（brave+otel）：Tracer 冲突，随机出现"半条链"。路线 A/B 二选一。
- **拿组合查需求选了 Tempo**：Tempo 哲学是"廉价点查+派生指标"，组合查要靠 TraceQL/生成器补——选型时没问 8.4 三问就会踩。
- **Collector 当万能保险箱**：应用侧不控基数（tag 塞 userId），Collector 脱敏是**字段级**补救，救不了基数爆炸——基数治理必须在源头（03 关 tag-fields 白名单）。
- **TTL 只在存储设、管道无限缓冲**：Collector/队列的磁盘同样会满，缓冲层要有丢弃策略（丢最旧的，保错误链）。

## 8.8 本关交付与下一关

| 交付 | 验证 |
|------|------|
| 导出配置（A/B 路线） | 重启后后端收到 span |
| 选型三问+建模铁律 | 过一次 ADR（[教程 12-Agent安全深度]） |
| 点查/组合查路径 | /trace-api/{traceId} 返回整链 JSON |

### 合上书自测

1. 路线 A 的四个 zipkin 键现在的完整前缀是什么？继续写旧前缀 `management.zipkin.tracing.*` 会有什么后果？
2. `max-batch-size` 与 `max-queue-size` 之间有什么硬约束？队列满时 span 的下场是什么？
3. `management.opentelemetry.tracing.sampler` 的默认值是哪个采样器？它如何对待"上游已决定不采样"的链路？
4. span 查询只有哪两种形态？这个二分法如何把 Tempo 和 ES/ClickHouse 排进不同的格子？
5. ClickHouse 宽表里 `tenant_id` 用 LowCardinality、`work-order-id` 只能住 attributes——判据是哪一条建模铁律？
6. 尾部采样的四条取舍规则是什么？为什么采样率压到 5% 时 Token 用量统计依然准确？（错误/DEGRADED 必留、慢于 P99 必留、正常按比采样、usage 走指标——指标预聚合，不受 trace 采样影响）

下一关 [教程 14-TraceId全链路追踪/09-使用运营：从排障到告警成本与飞轮]：**使用运营**——存起来的 traceId 怎么"用出价值"：告警（SLO/错误预算）、容量规划、按租户成本归因、评估飞轮与治理看板。


**实证基线**：路线 A 四键按 4.1.0 现名 `management.tracing.export.zipkin.{endpoint,connect-timeout,read-timeout,encoding}` 实证（`spring-boot-zipkin` 4.1.0 配置元数据；旧名 `management.zipkin.tracing.*` 系 3.2.0 起 error 级废弃，yaml 已随 ★ 注释修正）；`management.opentelemetry.tracing.export.{otlp.endpoint,otlp.compression,max-queue-size,max-batch-size,schedule-delay,timeout}`、`...limits.max-attributes`、`...sampler`（默认 parent-based-trace-id-ratio）出自 `spring-boot-micrometer-tracing-opentelemetry` 4.1.0 配置元数据（旧 `management.otlp.tracing.*` / `management.tracing.opentelemetry.export.*` 前缀均为 4.0.0 起 error 级废弃）；`micrometer-tracing-bridge-otel` 坐标经 micrometer-tracing-bom 1.7.0 核实、本机未下载 jar（需引入依赖后 javap 实证）；Zipkin REST `/api/v2/trace/{id}`、`/api/v2/traces` 为该工具公开 API 契约；ClickHouse DDL 与 Collector 配置显式标注教学示意/查阅官方文档。
