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

## 8.8 企业级应用场景

> **本节做什么**：前文把存储工程建成——span 从应用到可查的四级流水线（§8.1）、应用侧导出全部是配置（§8.2）、中大规模的 Collector 管道（§8.3）、建模决定查询能力的选型矩阵（§8.4）、点查/组合查两条查询路径（§8.5）、容量与留存的红线（§8.6）。这些都是**机制**；本节把它们装进真实企业的业务现场：**值班第 N 天、评审会当天、合规检查当天，存储工程各自怎么变现**——报障号点查 SOP 机械化、慢链与"无感失败"的组合查巡检、容量账评审门、选型三问机器化、导出分级灰度、冷热分层成本账，六个 demo 全部照抄即可独立运行。与 §8.9 的分工：那边回答"这一关交付什么、下一关去哪"，本节回答"这套机制在各行业的现场怎么落"。
>
> **降级口径（本篇特化，对齐 07 夹 Kafka"环境不具备组件"的降级惯例）**：本篇是存储工程——真实场景的后端是 Zipkin/Jaeger/ES/ClickHouse/Tempo 与 OTel Collector，本机一个都没装。demo 走**确定性逻辑模拟**，三段各自交代：① **导出出口降级为进程内替身**——`brave.handler.SpanHandler` Bean（javap 实证：`end(TraceContext, MutableSpan, Cause)` 返回 boolean；Boot 4.1 的 `BraveAutoConfiguration.braveTracing` 收集 `List<brave.handler.SpanHandler>` Bean 进导出链）充当"存储后端"，每个 span 闭合即落一行宽表；② **查询语义机器判定**——点查/组合查按 §8.5 的语义在内存宽表上实现，输入样本 span、输出查询结果；③ **容量账/选型评审/冷热分层是纯确定性算术**，接口化直接跑。降级只影响"往哪送"，不影响"送什么"（span 数据字段）、"送多少"（采样决策）与"怎么查"（查询语义）——三件事全部按真实机制走。路线 A 五键的绑定实证以 §8.2 表格为准：本机连 `spring-boot-zipkin` 模块都不在本地仓库，场景五的探针端点会当场把这件事验给你看。
>
> **零 LLM 声明与随机值口径**：本篇 demo **零 LLM 依赖、零桩模型**——span 数据长在 HTTP 层：一次下单恰好三段 span（受理 server → 出站 client → 支付通道 server），一棵树、全确定性逻辑。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（span 行字段名、查询结果结构、容量账数字、判定带文案）写原文。

### 8.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| SaaS 平台·租户链路运营 | 运营要"plant-b 租户最近 1 小时的错误链"，手里却只有个只会点查的后端 | 组合查需求撞上只支持点查的选型——§8.4 三问没问过 | §8.4 组合查建模（ES/ClickHouse）+ §8.5② 组合查（场景二/四） |
| 电商/游戏·大促值班 | 报障单里只有一个 traceId，要在几分钟内给出整条链的答案 | 号在手边、链在别处，逐行翻日志大海捞针 | §8.5① 点查 + §8.4 traceId 第一索引列（场景一） |
| 金融科技·上线评审 | 评审要 span 存储成本账，没人答得出"一天多少 GB" | §8.4 三问②公式躺在文档里，没人按计算器 | §8.4 三问② 容量公式（场景三） |
| 云平台/中台·后端选型 | Zipkin+ES / ClickHouse / Tempo 五个格子拍脑袋选 | 拿组合查需求选了 Tempo，半年后返工 | §8.4 选型矩阵 + 三问机器化（场景四） |
| 平台工程·发布分级 | 开发要全采、生产要抽样，两套配置各是什么没有样板 | 配置改了生效没生效看不见，分级靠口头承诺 | §8.2 sampling probability + §8.1 产生级分流（场景五） |
| 医疗影像/金融合规·留存期 | 监管要 90 天，预算只批 7 天热存 | 全热扛不住，乱砍档案踩审计红线 | §8.6 冷热分层 + "先砍采样→再砍 span→不动档案"（场景六） |
| 游戏公司·多后端分发 | trace 既进 APM 又要喂数据湖做复盘 | 每接一个观测后端改一次应用 | §8.3 Collector 多路分发（exporters 一次配置） |
| 出行平台·跨境合规脱敏 | prompt/PII 不能进境外存储 | 七个服务各改一遍脱敏，总有漏网 | §8.3 redaction processor 唯一执行点 |
| 内容社区·脏 span 治理 | 自由 tag 把 userId 全塞进标签，查询越来越慢 | 基数爆炸发生在应用侧，后端救不回来 | §8.2 max-attributes=128 + §8.4 低/高基数铁律 |
| IoT 平台·高频心跳 | 设备心跳每秒打 span，业务链被淹没 | 全量入库成本失控 | §8.3 尾部采样（正常快调用按比采样） |
| 政企内网·无法出网 | 公有云 APM 连不通，观测眼看要"停摆" | 出不了网 ≠ 没有后端可选 | §8.4 矩阵自建列（ClickHouse / Tempo+对象存储） |
| 在线教育·课堂演示 | 学生要亲眼看"span 落库长什么样" | ES/ClickHouse 课堂装不动 | §8.4 矩阵第一行 Zipkin 内存建模（场景一替身出口同构） |
| 运营商·历史链路回查 | 三个月前的链路被点名复盘 | 默认 TTL 早已删除，只能吃哑巴亏 | §8.6 TTL 与留存表 + 冷归档行 |
| 直播平台·突发洪峰 | 队列打满后 span 乱丢，错误链也跟着丢 | 丢弃策略没有保底顺序 | §8.1 缓冲 max-queue-size + §8.7"丢最旧保错误链" |
| 全行业·导出配置键迁移 | Boot 3 → 4.1 升级后 zipkin 上报"静默停摆"没人报错 | 旧前缀 `management.zipkin.tracing.*` 在 4.1.0 不再绑定 | §8.2 历史键辨析表（★ 键名修正） |

### 8.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景五各一到两条 curl（场景五多一次变体冷启动），场景六复用场景三的端点换一组参数。全部场景**零 LLM 依赖**：span 数据长在 HTTP 层，工程里没有 ChatModel——"下单→支付"两层全是确定性内存逻辑，一次 `mode=fast|slow|fail` 恰好产出三段 span（受理 server span → 出站 client span → 支付通道 server span），一棵树、三种形态（正常链/慢链/错误链），查询面与容量账全部机器判定。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test181`、启动类 `ApplicationTest181`、路由前缀 `/test181/**`、profile 名与配置文件名 `application-test181.yaml` 逐字一致；工程号本身可以换（本篇 = **test181**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 52877 (http)` 后执行 `export PORT=52877`，下文 curl 统一用 `http://localhost:$PORT/...`（52877 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：traceId 是运行时随机 32 位 hex、spanId 是 16 位 hex；span 时长（durationMs/offsetMs）随 JVM 预热与调度有毫秒级抖动，首次请求偏大属正常预热形态。本节预期输出里的这些值都是**样本值**——判据是「结构逐字一致 + id 是 32/16 位 hex + 时长量级正确」，不是逐字节相等；结构性确定的部分（字段名/结构/容量账数字/判定文案）写原文。本批四次冷启动（端口 52789/52877/52957/52942）已对账：结构字段逐字一致、随机号各不相同、容量账数字逐字节相同；补注释重建后的两次冒烟复验（端口 53359/53719）确认结构不变、容量账 JSON 逐字节复现（md5 一致）。

构建与启动（后续场景的变体都从这条命令出发）：

```bash
cd test181
mvn clean package -DskipTests
java -jar target/test181-1.0-SNAPSHOT.jar > runA.log 2>&1 &
# 启动日志出现 "Netty started on port <端口>" 后:
export PORT=<端口>
```

骨架目录树（六个场景共用这一个工程）：

```text
test181/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + webclient + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test181/
    │   ├── ApplicationTest181.java                    # 启动类:挂 profile test181 + 开 Hooks(骨架节给出全文)
    │   ├── controller/
    │   │   ├── WorkflowController.java                # 场景一/二:受理入口 + 支付通道端点(fast/slow/fail 三形态)
    │   │   ├── TraceQueryController.java              # 场景一/二:点查 /trace/{id} + 组合查 /traces + 宽表 /store/dump
    │   │   ├── CapacityController.java                # 场景三/六:容量账 /capacity(含冷热分层参数)
    │   │   ├── StorageReviewController.java           # 场景四:选型评审 /storage-review(三问机器化)
    │   │   └── ExportProbeController.java             # 场景五:导出探针 /export-config(配置生效验证)
    │   ├── service/
    │   │   └── WorkflowService.java                   # 场景一:回环自调用制造"三段一棵树"(WebClient 自动传播)
    │   └── store/
    │       └── InMemorySpanStore.java                 # 全场景:SpanHandler 替身出口 + 宽表行 + 点查/组合查
    └── resources/
        └── application-test181.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test181</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,全部场景共用这一个工程 -->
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
        <!-- WebFlux 栈:全部端点的 HTTP 出口(响应式,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Boot 4 拆模块:WebClient.Builder 的自动装配不在 webflux starter 里,缺它启动直接报 Bean not found -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-webclient</artifactId>
        </dependency>
        <!-- Actuator:自动装配 ObservationRegistry(经 starter-micrometer-metrics 传递 micrometer-observation 模块) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):Tracer/Span 的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆出来的 tracing 自动装配模块(Boot 3 时代不存在):BraveAutoConfiguration 等;
             本工程刻意不引 zipkin 上报模块——导出出口由 InMemorySpanStore(SpanHandler 替身)扮演 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- HTTP 出口的 demo:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（本工程 pom 极简——没有数据库/Redis/模型供应商在 classpath 上，不存在"无关自动配置"，所以**不需要** `spring.autoconfigure.exclude` 清单；exclude 纪律针对的是"全家桶 pom"的工程）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    # 应用名:span 的 localServiceName 列取的就是它——§8.4 建模里"低基数列"的演示样本
    name: test181

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 出口(导出面),不影响 traceId 生成/日志关联段/业务行为
      probability: 1.0
```

启动类全文：

```java
// test/test181/ApplicationTest181.java —— 启动类:挂 profile test181,与 application-test181.yaml 逐字自洽
package test.test181;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test181 全部子包:controller/service/store 全被收进来
public class ApplicationTest181 {

    public static void main(String[] args) {
        // WebFlux 必配(与 00 关同款):不开它,span 不会随 Reactor Context 传到业务方法,
        // WebClient 出站的自动注入、业务层 tracer.currentSpan() 都会失灵——整棵树就散了
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest181.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test181");
        app.run(args);
    }
}
```

替身出口全文——本篇 demo 的地基（`brave.handler.SpanHandler` 是 brave 6.3.1 的导出端 SPI，javap 实证 `end(TraceContext, MutableSpan, Cause)` 返回 boolean、`Cause` 枚举取值 FINISHED/FLUSHED/ORPHANED/ABANDONED；Boot 4.1 `BraveAutoConfiguration.braveTracing` 的第二个参数就是 `List<brave.handler.SpanHandler>`——声明成 Bean 即被收进导出链，**声明即接线**）：

```java
// test/test181/store/InMemorySpanStore.java —— 进程内 span 存储替身:§8.1 四级流水线"存储级"的演示出口
// 本机没有 Zipkin/ES/ClickHouse/Collector(存储工程篇的降级口径):真实的最后一跳(HTTP 上报外部后端)
// 降级为进程内替身——Boot 的 BraveAutoConfiguration.braveTracing 会把容器里所有 brave.handler.SpanHandler
// Bean 收进导出链(javap 实证:braveTracing(Environment, List<brave.handler.SpanHandler>, ...)),
// 每个 span 闭合时 end() 被调用——这就是"导出端"。本类把每个出口 span 建模成一行宽表(§8.4 的 ClickHouse
// 建模列),装进内存 Map,点查/组合查都在它身上做(§8.5 的查询语义)。
// 返回 true = 放行,继续走导出链的下一棒(这里没有下一棒,替身即终点)
package test.test181.store;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import org.springframework.stereotype.Component;

@Component   // SpanHandler Bean:被 BraveAutoConfiguration 收进导出链——声明即接线,零手工注册
public class InMemorySpanStore extends SpanHandler {

    /** 写入顺序即落库顺序(CopyOnWriteArrayList:导出在后台线程发生,查询在 EventLoop 线程,要线程安全) */
    private final List<SpanRow> rows = new CopyOnWriteArrayList<>();

    /**
     * 导出端回调:每个采样 span 闭合时触发一次。cause 是导出死因——
     * FINISHED=正常闭合后导出;FLUSHED=应用关停时冲刷;ORPHANED=span 泄漏被回收(病理形态);
     * ABANDONED=放弃(handlesAbandoned() 默认 false,这个死因默认不进本方法)
     */
    @Override
    public boolean end(TraceContext context, MutableSpan span, SpanHandler.Cause cause) {
        rows.add(toRow(span, cause));
        return true;   // true = 本替身不吞 span,后续导出链照常(有真上报器时它接着送)
    }

    /**
     * span → 宽表行:列名对齐正文 §8.4 的 ClickHouse 建模示例
     * (trace_id/span_id/parent_id/name/kind/is_error/duration_ms/start_time/tags)——
     * 内存替身与真后端"一行一个 span"的建模完全同构,换后端只换存储引擎不换建模。
     * tags 用 TreeMap:MutableSpan.tags() 的迭代序未定义(03 关实证),排序后才可逐字对账
     */
    private SpanRow toRow(MutableSpan span, SpanHandler.Cause cause) {
        // is_error 两来源取或:brave 的 error() 挂的是异常对象,HTTP 状态错误则落成 "error" 标签
        boolean isError = span.error() != null || span.tag("error") != null;
        // duration_ms 由闭合时刻-开始时刻换算:MutableSpan 存微秒,宽表列统一毫秒
        long durationMs = (span.finishTimestamp() - span.startTimestamp()) / 1000;
        // kind 可能为 null(手动 span 没标 kind 时):宽表列存 "UNKNOWN",查询面不用判空
        String kind = span.kind() == null ? "UNKNOWN" : span.kind().name();
        return new SpanRow(
                span.traceId(), span.id(), span.parentId(),
                span.name(), kind, span.localServiceName(),
                isError, durationMs, span.startTimestamp(),
                new TreeMap<>(span.tags()),   // TreeMap:标签字典序稳定,预期输出才能逐字对账
                cause.name());
    }

    /** 点查(§8.5①):按 traceId 取整条链——排障 SOP 第 3 步的机械化,按开始时间排成时间线 */
    public List<SpanRow> chain(String traceId) {
        return rows.stream()
                .filter(r -> r.traceId().equals(traceId))
                .sorted(Comparator.comparingLong(SpanRow::startEpochMicros))
                .collect(Collectors.toList());
    }

    /** 组合查(§8.5②):serviceName + 最小时长 + 是否含错 + 时间窗,返回 trace 级聚合 */
    public List<TraceSummary> comboQuery(String serviceName, Long minDurationMs,
                                         Boolean errored, long lookbackMinutes, int limit) {
        // 时间窗下界:最近 lookbackMinutes 分钟(微秒时间戳)——组合查的第一道闸
        long windowStartMicros = System.currentTimeMillis() * 1000 - lookbackMinutes * 60L * 1_000_000;
        // 按 traceId 分组,每组算一遍聚合判定——组合查的语义单位是 trace 不是 span
        Map<String, List<SpanRow>> byTrace = rows.stream()
                .filter(r -> r.startEpochMicros() >= windowStartMicros)
                .collect(Collectors.groupingBy(SpanRow::traceId,
                        LinkedHashMap::new, Collectors.toList()));
        List<TraceSummary> matched = new ArrayList<>();
        for (List<SpanRow> spans : byTrace.values()) {
            // serviceName 判定:链上只要有一个 span 属于该服务即命中(Zipkin 组合查同语义)
            if (serviceName != null && spans.stream().noneMatch(r -> r.serviceName().equals(serviceName))) {
                continue;
            }
            // 最慢 span 决定 trace 时长档位:minDurationMs 过滤的是"链上最慢的一段"
            long maxDuration = spans.stream().mapToLong(SpanRow::durationMs).max().orElse(0);
            if (minDurationMs != null && maxDuration < minDurationMs) {
                continue;
            }
            // 是否含错判定:链上任意一个 span 带 error 即算错误链(排障"错误必留"的查询面)
            boolean hasError = spans.stream().anyMatch(SpanRow::isError);
            if (errored != null && hasError != errored) {
                continue;
            }
            SpanRow slowest = spans.stream()
                    .max(Comparator.comparingLong(SpanRow::durationMs)).orElseThrow();
            matched.add(new TraceSummary(spans.get(0).traceId(), spans.size(),
                    maxDuration, hasError, slowest.name(), slowest.durationMs()));
        }
        return matched.stream().limit(limit).collect(Collectors.toList());
    }

    /** 宽表全量(§8.4 建模视图):一行一个 span,写入顺序——读者直接看"落库长什么样" */
    public List<SpanRow> dump() {
        return new ArrayList<>(rows);
    }

    /** 探针用:自启动以来落库总行数(导出配置生效验证的计量面) */
    public int rowCount() {
        return rows.size();
    }

    /**
     * 宽表行:字段名对齐 §8.4 ClickHouse 建模示例的列
     * (record 即"一行";JSON 序列化后字段名就是查询面看到的列名)
     */
    public record SpanRow(
            String traceId,        // ★ 点查主键第一列:全部分析路径的第一步都是"按号取链"
            String spanId,         // 本段身份
            String parentId,       // 父段:根 span 为 null——拼树/拼瀑布的依据
            String name,           // 低基数列:span 名(不是用户输入!)
            String kind,           // CLIENT/SERVER/UNKNOWN
            String serviceName,    // 低基数列:来自 spring.application.name——组合查的钥匙列
            boolean isError,       // 链路错误标记:组合查"错误必留"的查询条件
            long durationMs,       // 慢链判定:组合查 minDurationMs 的查询条件
            long startEpochMicros, // start_time:时间窗与排序的唯一真源
            Map<String, String> tags, // 高基数杂项收进 Map,不建索引(§8.4 建模铁律)
            String exportCause) {  // 导出死因:FINISHED/FLUSHED/ORPHANED——"怎么死的"也入列
    }

    /** 组合查的返回单位:trace 级聚合(§8.5② 返回的是"trace 列表"不是 span 列表) */
    public record TraceSummary(
            String traceId,
            int spanCount,
            long maxDurationMs,
            boolean hasError,
            String slowestSpan,
            long slowestDurationMs) {
    }
}
```

业务三件（下单受理 + 支付通道 + 回环自调用）：

```java
// test/test181/service/WorkflowService.java —— 下单受理的编排层:回环自调用制造"一棵树三段 span"
// 为什么自调用:存储工程的查询演示需要一条"多段"链路做样本——受理层(server span)→ 出站调用
// (client span)→ 支付通道(server span)三段同 traceId 父子相扣;本机不拆真进程,
// 用 WebClient 回环打自己(与 05 关同款),传播由自动装配完成,零手工搬号。
package test.test181.service;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

@Service
public class WorkflowService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowService.class);

    private final WebClient webClient;   // 自动装配 Builder 造的传播版客户端:出站自动注入 traceparent
    private final Tracer tracer;         // 读当前链路号:响应体回传 traceId 给值班(报障号通道)
    private final Environment env;       // local.server.port:server.port=0 时真实端口只有运行期知道

    public WorkflowService(WebClient.Builder builder, Tracer tracer, Environment env) {
        this.webClient = builder.build();
        this.tracer = tracer;
        this.env = env;
    }

    /**
     * 下单受理:本层 server span 由 HTTP 观测自动开闭;出站调用自动产生 client span,
     * 支付通道端点再自动产生第二个 server span——一次 run 恰好三段,一棵树。
     * mode=fast 正常扣款 / slow 支付通道故意慢 300ms(慢链样本) / fail 支付通道 500(错误链样本)
     */
    public Mono<Map<String, Object>> place(String mode) {
        // 受理层业务日志:关联段 [traceId-spanId] 由 Boot 自动渲染——变体运行时凭它证"号面照旧"
        log.info("受理层：订单 SO-20261128-001 收单，mode={}，转发支付通道", mode);
        String base = "http://localhost:" + env.getProperty("local.server.port", Integer.class);
        return webClient.get()
                .uri(base + "/test181/inner/charge?mode=" + mode)
                .retrieve()
                .bodyToMono(Map.class)
                // 通道 500 在这里兜住:受理层降级返回 200,错误只发生在"链内的支付段"——
                // 恰好制造"局部失败的链":组合查按 error 标签照样能把它捞出来
                .onErrorResume(WebClientResponseException.class, e -> {
                    // 只记异常类名与状态码,不记响应体原文(Boot 默认错误体含时间戳/requestId,不可逐字对账)
                    log.info("受理层：支付通道异常，降级受理完成 errorClass={} status={}",
                            e.getClass().getSimpleName(), e.getStatusCode().value());
                    Map<String, Object> degraded = new LinkedHashMap<>();
                    degraded.put("chargeResult", "DEGRADED");
                    degraded.put("channelStatus", e.getStatusCode().value());
                    return Mono.just(degraded);
                })
                .map(charge -> {
                    Span span = tracer.currentSpan();   // 当前活跃 span:受理层自己的 server span
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("orderNo", "SO-20261128-001");
                    body.put("mode", mode);
                    // traceId 回传:值班拿到报障号,下一跳就去找存储点查(§8.5① 的入口动作)
                    body.put("traceId", span != null ? span.context().traceId() : null);
                    body.put("chargeResult", charge.get("chargeResult"));
                    body.put("channelStatus", charge.get("channelStatus"));
                    return body;
                });
    }
}
```

```java
// test/test181/controller/WorkflowController.java —— 业务入口(受理层)+ 支付通道端点
// 受理层 /workflow/run 是"值班模拟一次下单"的入口;支付通道 /inner/charge 扮演下游服务——
// 三个 mode 制造三种链路形态:fast 正常链(全部快)、slow 慢链(通道段 300ms)、fail 错误链(通道段 500)
package test.test181.controller;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test181.service.WorkflowService;

@RestController
@RequestMapping("/test181")
public class WorkflowController {

    private static final Logger log = LoggerFactory.getLogger(WorkflowController.class);

    private final WorkflowService service;

    public WorkflowController(WorkflowService service) {
        this.service = service;
    }

    /** 受理入口:三次 curl 各制造一条链(fast/slow/fail),响应带 traceId 供点查用 */
    @GetMapping("/workflow/run")
    public Mono<Map<String, Object>> run(@RequestParam(defaultValue = "fast") String mode) {
        // 编排交给 service:controller 只做参数转换(引用 service),树的三段在 service 与本类的通道端点间生长
        return service.place(mode);
    }

    /**
     * 支付通道端点(扮演下游服务):server span 由入站观测自动开闭,traceparent 自动延续上游链。
     * slow 用 Mono.delay 计时——WebFlux 铁律:EventLoop 上禁止 Thread.sleep,延时只能走异步时钟
     */
    @GetMapping("/inner/charge")
    public Mono<Map<String, Object>> charge(@RequestParam(defaultValue = "fast") String mode) {
        if ("fail".equals(mode)) {
            // 错误链样本:抛出后 WebFlux 错误处理回 500,支付段 server span 记错误,受理层兜底降级
            // (先落日志再失败:控制台的关联段与存储里的错误行同号互证)
            log.info("支付通道：余额校验失败，回 500");
            return Mono.error(new IllegalStateException("支付通道余额校验失败"));
        }
        if ("slow".equals(mode)) {
            // 慢链样本:通道处理恰好 300ms——组合查 minDurationMs=100 就是为了捞出它
            // Mono.delay 不占 EventLoop:计时器到点后才在事件循环上继续,期间线程照常服务别的请求
            log.info("支付通道：处理中(通道慢 300ms)……");
            return Mono.delay(Duration.ofMillis(300))
                    .map(t -> chargeOk());
        }
        // 正常链样本:立即成功——作为慢链/错误链的"对照组"留在库里
        log.info("支付通道：扣款成功");
        return Mono.just(chargeOk());
    }

    /** 成功形态的固定载荷:字段与取值都定死,预期输出才能逐字对账 */
    private Map<String, Object> chargeOk() {
        // LinkedHashMap:JSON 字段序稳定(map 键序未定义的教训,输出 Map 一律 LinkedHashMap)
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chargeResult", "SUCCESS");
        body.put("channelStatus", 200);
        return body;
    }
}
```

查询面（点查/组合查/宽表三个只读端点）：

```java
// test/test181/controller/TraceQueryController.java —— 查询面(§8.5):点查/组合查/宽表三个只读端点
// 三个端点对应正文三条查询路径:① 点查 = 按 traceId 取整链并拼出父子树(SOP 第 3 步机械化);
// ② 组合查 = 服务名+时长+错误+时间窗找 trace 列表(运营巡检);③ 宽表 = 建模视图(落库长什么样)。
// 全部从 InMemorySpanStore 读——查询面与存储建模分离,换后端只换 store 不换 controller 逻辑:
// 这正是 §8.4 的选型自由度——后端从内存换到 ES/ClickHouse,查询语义不变,变的只是 store 的实现。
// 三个端点全是只读:查询动作自己也产生 span(观测查询面),但不写存储业务行——读路径零副作用。
package test.test181.controller;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test181.store.InMemorySpanStore;
import test.test181.store.InMemorySpanStore.SpanRow;

@RestController
@RequestMapping("/test181")
public class TraceQueryController {

    private final InMemorySpanStore store;

    public TraceQueryController(InMemorySpanStore store) {
        this.store = store;
    }

    /**
     * 点查:GET /trace/{traceId} —— 对齐正文 §8.5 Zipkin 查询 API 的 ① 号形态。
     * 返回:整链 span 行(按开始时间排)+ 父子树(按 parentId 拼)+ 最慢段(值班先看哪一段)
     */
    @GetMapping("/trace/{traceId}")
    public Map<String, Object> byTraceId(@PathVariable String traceId) {
        // 点查只认一把钥匙:traceId 等值过滤(§8.4"traceId 永远是第一索引列")
        List<SpanRow> chain = store.chain(traceId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", traceId);
        body.put("rowFound", chain.size());   // 0 行 = 存储里没有这条链:号写错或已被 TTL 删掉
        if (chain.isEmpty()) {
            return body;   // 点查空结果的形态也是契约:值班一眼看出"没查到"而不是报错
        }
        // 根 span = parentId 为 null 的那行;每段偏移量以根段开始时刻为 0 点(避免绝对时间戳进输出)
        // 兜底 orElse(0 号位):极端形态下(根段被 TTL 先删)树照拼,不因缺根而 500
        long rootStart = chain.stream()
                .filter(r -> r.parentId() == null)
                .findFirst()
                .orElse(chain.get(0))
                .startEpochMicros();
        // 最慢段:整链取回后值班第一个要看的就是它——"SOP 第 3 步"的落脚点
        SpanRow slowest = chain.stream()
                .max(Comparator.comparingLong(SpanRow::durationMs)).orElseThrow();
        List<Map<String, Object>> tree = new ArrayList<>();
        for (SpanRow r : chain) {
            Map<String, Object> row = new LinkedHashMap<>();
            // 行内只放查询面需要的列:id/父子/名字/类型/偏移/时长/错误——原始微秒时间戳不出口
            row.put("spanId", r.spanId());
            row.put("parentId", r.parentId());
            row.put("name", r.name());
            row.put("kind", r.kind());
            row.put("offsetMs", (r.startEpochMicros() - rootStart) / 1000);
            row.put("durationMs", r.durationMs());
            row.put("isError", r.isError());
            tree.add(row);
        }
        body.put("rootSpanId", chain.stream()
                .filter(r -> r.parentId() == null).findFirst()
                .map(SpanRow::spanId).orElse(null));
        body.put("tree", tree);   // 树按开始时间序给:瀑布还原(谁先谁后、谁等谁)直接可读
        Map<String, Object> slowestRow = new LinkedHashMap<>();
        slowestRow.put("name", slowest.name());
        slowestRow.put("durationMs", slowest.durationMs());
        body.put("slowest", slowestRow);   // 值班 SOP 的落脚点:整链取回后先看最慢段
        return body;
    }

    /**
     * 组合查:GET /traces —— 对齐正文 §8.5 Zipkin 查询 API 的 ② 号形态。
     * 与点查的本质分野:点查"先有号",组合查"没有号才查"——巡检/审计/运营全靠它;
     * 这也是 §8.4 选型三问①的由来:只会点查的后端(Tempo 哲学)撑不起巡检现场。
     */
    @GetMapping("/traces")
    public Map<String, Object> listTraces(
            // 四个条件全可省:组合查的本体就是"条件任意组合+时间窗"(§8.5② Zipkin 同语义)
            @RequestParam(required = false) String serviceName,
            @RequestParam(required = false) Long minDurationMs,
            @RequestParam(required = false) Boolean errored,
            // lookback/limit 有默认:巡检最常用的形态是"最近 1 小时、前 20 条"
            @RequestParam(defaultValue = "60") long lookbackMinutes,
            @RequestParam(defaultValue = "20") int limit) {
        // 判定下沉到 store:controller 只收参数、回显条件与装配结果——查询语义集中一处,后端可换
        List<InMemorySpanStore.TraceSummary> matched =
                store.comboQuery(serviceName, minDurationMs, errored, lookbackMinutes, limit);
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> query = new LinkedHashMap<>();
        // 查询条件原样回显:巡检结果可复现、可审计——"你当时查的是什么"不靠回忆
        query.put("serviceName", serviceName);
        query.put("minDurationMs", minDurationMs);
        query.put("errored", errored);
        query.put("lookbackMinutes", lookbackMinutes);
        query.put("limit", limit);
        body.put("query", query);
        body.put("matchedTraces", matched.size());
        body.put("traces", matched);   // 组合查返回 trace 级聚合,不是 span 级——巡检先定位链再点查取链
        return body;
    }

    /** 宽表:GET /store/dump —— 建模视图:一行一个 span,写入顺序,标签字典序(tags 是 TreeMap) */
    @GetMapping("/store/dump")
    public Map<String, Object> dump() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SpanRow r : store.dump()) {
            Map<String, Object> row = new LinkedHashMap<>();
            // 全列出口:宽表"落库长什么样"直接可见,包括高基数的 tags 与导出死因
            row.put("traceId", r.traceId());
            row.put("spanId", r.spanId());
            row.put("parentId", r.parentId());
            row.put("name", r.name());
            row.put("kind", r.kind());
            row.put("serviceName", r.serviceName());
            row.put("isError", r.isError());
            row.put("durationMs", r.durationMs());
            row.put("tags", r.tags());        // 真实标签面:哪些 tag 进了存储,一眼看清基数风险
            row.put("exportCause", r.exportCause());
            rows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rowCount", rows.size());
        body.put("rows", rows);
        return body;
    }
}
```

算账三件（容量账 + 选型评审 + 导出探针）：

```java
// test/test181/controller/CapacityController.java —— 容量账机器化(§8.4 三问② + §8.6 留存红线)
// 正文给过公式:日请求数 × 平均 span/请求 × 平均 span 字节数 × 采样率;本端点把公式接口化——
// 上线评审会现场当着所有人按一次计算器,存储成本账从"感觉放得下"变成四个数字。
// hotDays/archiveDays 两个参数把冷热分层(§8.6 冷数据行)也算进同一笔账。
// 判定带是本 demo 的演示阈值(教学口径),不是行业权威标准——评审时按你司预算调整。
package test.test181.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test181")
public class CapacityController {

    /** 容量账:GET /capacity —— 输入四个业务量+两个留存参数,输出 span 数、字节数与判定带 */
    @GetMapping("/capacity")
    public Map<String, Object> capacity(
            @RequestParam(defaultValue = "100000") long dailyRequests,   // 日请求数
            @RequestParam(defaultValue = "40") long spansPerReq,         // 平均每请求 span 数
            @RequestParam(defaultValue = "1024") long bytesPerSpan,      // 平均每 span 字节数(1KB 是常用粗估值)
            @RequestParam(defaultValue = "0.05") double sampleRate,      // 采样率:存储体量的第一道闸(07 关)
            @RequestParam(defaultValue = "14") long hotDays,             // 热留存天:可点查窗口(TTL 的演示值)
            @RequestParam(defaultValue = "0") long archiveDays) {        // 冷归档天:合规要长留时的归档窗口
        // 第一道闸先收口:采样率把日请求数折成"真正落库的请求数"——§8.6"先砍采样"的数字依据
        // Math.round 收敛 double 误差:100000×0.05 的浮点积是 5000.000…005,账面上必须还是 5000
        long sampledRequests = Math.round(dailyRequests * sampleRate);
        long dailySpans = sampledRequests * spansPerReq;
        long dailyBytes = dailySpans * bytesPerSpan;
        long hotBytes = dailyBytes * hotDays;
        // 冷归档只收"热窗之外"的量:热 7 天 + 归档 90 天 = 归档 83 天的量,不是 90 天
        long archivedBytes = archiveDays > hotDays ? dailyBytes * (archiveDays - hotDays) : 0;

        Map<String, Object> body = new LinkedHashMap<>();
        // inputs 原样回显:评审会上"这账是怎么算出来的"一步可溯
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("dailyRequests", dailyRequests);
        inputs.put("spansPerReq", spansPerReq);
        inputs.put("bytesPerSpan", bytesPerSpan);
        inputs.put("sampleRate", sampleRate);
        inputs.put("hotDays", hotDays);
        inputs.put("archiveDays", archiveDays);
        body.put("inputs", inputs);

        body.put("sampledRequests", sampledRequests);
        body.put("dailySpans", dailySpans);
        body.put("dailyBytes", dailyBytes);
        body.put("dailyBytesHuman", human(dailyBytes));
        Map<String, Object> hot = new LinkedHashMap<>();
        hot.put("days", hotDays);
        hot.put("bytes", hotBytes);
        hot.put("human", human(hotBytes));
        body.put("hotRetention", hot);
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("days", archiveDays);
        archive.put("bytes", archivedBytes);
        archive.put("human", human(archivedBytes));
        // 热占比只在归档场景有意义:热 7 天占全期 90 天的几成——降本论证的数字;
        // 无归档时置 null(JSON 字段仍在,形态契约稳定)
        archive.put("hotSharePercent", archivedBytes > 0
                ? Math.round(hotBytes * 1000.0 / (hotBytes + archivedBytes)) / 10.0 : null);
        body.put("archive", archive);
        // 留存红线旗标:span 要留 30 天以上时,§8.6 的优先级线(先砍采样→再砍 span→不动档案)必须先过一遍
        body.put("longRetentionFlag", archiveDays >= 30);
        body.put("verdict", verdict(dailyBytes));
        return body;
    }

    /** 判定带(演示阈值):日增量决定后端档次——与 §8.4 选型矩阵、§8.4 三问② 直接对表 */
    private String verdict(long dailyBytes) {
        // 三档判据用 GiB 对齐 §8.4 的叙述尺度:"对象存储随便放"是低档,"分区表+TTL 硬扛"是中高档
        double gibPerDay = dailyBytes / 1073741824.0;
        if (gibPerDay < 1.0) {
            return "低成本档：日增不足 1 GiB，对象存储/普通引擎轻松扛（§8.4：对象存储随便放）";
        }
        if (gibPerDay < 100.0) {
            return "中量档：日增 1~100 GiB，上 ES（倒排组合查）或 ClickHouse（列存聚合），分区表+TTL 硬扛";
        }
        return "海量档：日增超 100 GiB，先压采样率再谈扩容（§8.4 三问②），列存分区+TTL 是底线";
    }

    /** 字节数人性化:MiB/GiB 两档,保留一位/两位小数——输出可逐字对账 */
    private String human(long bytes) {
        // 1 MiB = 1048576 字节(MB 与 MiB 不混用:这里是二进制档位,数字确定才可 diff)
        double mib = bytes / 1048576.0;
        if (mib >= 1024) {
            return String.format("%.2f GiB", mib / 1024);
        }
        return String.format("%.1f MiB", mib);
    }
}
```

```java
// test/test181/controller/StorageReviewController.java —— 存储选型评审机器化(§8.4 矩阵 + 选型三问)
// 正文的三问是 ADR 风格的问答题;本端点把三问做成输入、把矩阵做成判定,评审会现场
// 输入三个答案就出结论——选型从"拍脑袋"变成"填表即得结论,理由随结论一起出"。
// 输出结构刻意把 backend 与 reasons 分开:结论进 ADR"决策"字段,理由进"上下文/理由"字段。
// 判定线(百万日请求量级)是本 demo 的演示阈值,评审时按团队实际口径调整。
package test.test181.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test181")
public class StorageReviewController {

    /** 选型评审:GET /storage-review —— 三问的答案进查询串,结论与理由一起回来 */
    @GetMapping("/storage-review")
    public Map<String, Object> review(
            // 三问各自独立可答,答案组合起来才定格子——评审会口头争论的正是这三问的组合
            @RequestParam String queryMode,                     // 三问①:point 只点查 / combo 要组合查——第一问直接决定矩阵的大格子
            @RequestParam(defaultValue = "100000") long dailyRequests,  // 三问②:span 量级的原始输入(容量账见 /capacity)
            @RequestParam(defaultValue = "false") boolean analyzeAsset) { // 三问③:span 当不当分析资产——combo 格子里 ES/CH 的分格判据
        List<String> reasons = new ArrayList<>();
        String backend;
        if ("point".equals(queryMode)) {
            // 只点查:§8.4 的哲学是"廉价点查"——Tempo 用对象存储+traceId 哈希分片,把组合查能力让出去换成本;
            // 量级分档只是在同一格子里挑"最省"的形态,矩阵格子本身没变
            backend = dailyRequests >= 1_000_000
                    ? "Grafana Tempo（对象存储 + traceId 哈希分片）"
                    : "Zipkin 内存（学习/demo）或 Grafana Tempo 廉价点查";
            reasons.add("三问① 排障入口=报障号点查：Tempo 的廉价点查哲学正好够用，组合查能力让出去不心疼");
            reasons.add("三问② 日请求 " + dailyRequests + "："
                    + (dailyRequests >= 1_000_000
                       ? "上到百万级，对象存储的低成本优势被放大"
                       : "量级不大，学习期连内存后端都够"));
            reasons.add("三问③ 分析资产=否：列存的聚合优势用不上，不为用不上的能力付运维成本");
        } else if ("combo".equals(queryMode)) {
            // 要组合查:Tempo 出局(§8.7 点名的返工病),剩下 ES(倒排)与 ClickHouse(列存)两个格子——
            // 分格判据是三问③:span 当不当分析资产(成本归因/评估飞轮要按标签切片 → 列存)
            if (analyzeAsset) {
                // 组合查+分析资产:§8.4 矩阵里 ClickHouse 的格子——列存聚合+宽表,低基数列建索引
                backend = "ClickHouse（span 大宽表 + 列存聚合）";
                reasons.add("三问① 排障入口=主动巡检组合查：需要倒排/列存聚合，Tempo 的弱组合查直接出局");
            } else {
                backend = "Zipkin + Elasticsearch（traceId 路由键文档 + 倒排）";
                reasons.add("三问① 排障入口=组合查：ES 倒排组合查是成熟答案");
            }
            reasons.add("三问② 日请求 " + dailyRequests + "：组合查引擎按这个量级配分区与副本");
            if (analyzeAsset) {
                reasons.add("三问③ span 当分析资产：成本归因/评估飞轮要按租户按标签切片，列存优势放大");
            } else {
                // §8.4 矩阵里"运维成本"列是这么用的:付不付 ClickHouse 的中高运维成本,看分析资产要不用得上
                reasons.add("三问③ 分析资产=否：不需要列存的聚合深度，不必为 ClickHouse 付中高运维成本");
            }
        } else {
            // 非法输入也是契约:查询形态二分法(§8.4)没有第三种,当场纠正而不是静默兜底——
            // 选型评审工具自己先要"拒绝含糊输入",否则评审会又滑回拍脑袋
            backend = null;
            reasons.add("queryMode 只认 point / combo——查询形态二分法(§8.4)没有第三种");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        // inputs 原样回显 + reasons 与 backend 同级:ADR 卡的"决策/理由"两个字段从响应里直接抄
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("queryMode", queryMode);
        inputs.put("dailyRequests", dailyRequests);
        inputs.put("analyzeAsset", analyzeAsset);
        body.put("inputs", inputs);
        body.put("backend", backend);
        body.put("reasons", reasons);
        return body;
    }
}
```

```java
// test/test181/controller/ExportProbeController.java —— 导出配置生效验证(§8.1 缓冲/采样 + §8.2 键组降级说明)
// 应用侧导出"全部是配置"(§8.2)——本端点把两件事机器化:
// ① 采样概率的绑定值 + 替身出口的落库行数:配置改了,导出面立刻看得见(变体运行对照全量 vs 关停);
// ② 路线 A 键组的探针:新/旧前缀在 Environment 里在不在、zipkin 上报模块在不在 classpath——
//    本工程刻意不引 zipkin 模块(存储工程篇的降级口径),键组的绑定验证以正文 §8.2 表格为准。
package test.test181.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Tracer;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test181.store.InMemorySpanStore;

@RestController
@RequestMapping("/test181")
public class ExportProbeController {

    private final InMemorySpanStore store;
    private final Tracer tracer;
    private final Environment env;

    public ExportProbeController(InMemorySpanStore store, Tracer tracer, Environment env) {
        this.store = store;
        this.tracer = tracer;
        this.env = env;
    }

    /** 导出探针:GET /export-config —— 配置值、落库行数、键组存在性一次交出 */
    @GetMapping("/export-config")
    public Map<String, Object> probe() {
        Map<String, Object> body = new LinkedHashMap<>();
        // 桥接身份:BraveTracer = brave 桥接真在;Tracer$1/NOOP = 桥没接上(00 关病理)
        body.put("tracerImpl", tracer.getClass().getSimpleName());
        // 采样概率的绑定值:变体运行(--management.tracing.sampling.probability=0.0)时这里变 0.0
        body.put("samplingProbability", env.getProperty("management.tracing.sampling.probability", Float.class));
        // 替身出口的落库行数:全采时随请求数累加;0.0 变体恒为 0(未采样 span 不进导出链)
        body.put("storeRowsSinceStartup", store.rowCount());
        Map<String, Object> routeA = new LinkedHashMap<>();
        // 新前缀在不在 Environment:写没写过这个键(写了才有绑定可谈)
        routeA.put("newKeySetInEnv", env.containsProperty("management.tracing.export.zipkin.endpoint"));
        // 旧前缀在不在 Environment:3.2.0 起 error 级废弃的 management.zipkin.tracing.*
        routeA.put("oldKeySetInEnv", env.containsProperty("management.zipkin.tracing.endpoint"));
        // zipkin 上报模块在不在 classpath:不在 = 路线 A 键组在本工程不进绑定面(降级口径)——
        // ClassUtils.isPresent 只探类名不加载,零副作用;探的是 Boot 4.1 zipkin 装配真正依赖的报告器类
        routeA.put("zipkinReporterOnClasspath",
                ClassUtils.isPresent("zipkin2.reporter.brave.AsyncZipkinSpanHandler",
                        ExportProbeController.class.getClassLoader()));
        routeA.put("note", "本工程 classpath 无 zipkin 上报模块：路线 A 五键的绑定实证见正文 §8.2 表格；"
                + "本 demo 的导出出口 = InMemorySpanStore 替身（SpanHandler）");
        body.put("routeAProbe", routeA);
        return body;
    }
}
```

**场景一：电商/游戏大促值班·报障号点查 SOP——一个号，一分钟，整条链**

**业务现场**：大促值班，报障单里只有一句"下单转圈"和一个 traceId。排障 SOP 的第 3 步是"按号取链"。**痛点**：号在手边、链在别处——日志里 grep 到的只有零散几行，前因后果拼不出来；值班最怕的不是没有数据，是数据散在三处。**落点**：§8.5① 点查 + §8.4"traceId 永远是第一索引列"——一个 curl 拿回整条链：三段 span、父子关系、每段时长，最慢段直接给出。**设计要点**：替身出口在每个 span 闭合时落一行宽表；"取号"与"查号"是两条独立 curl（真实 SOP 本来就是两步）；响应体回传 traceId（00 关的报障号通道），值班抄号即查。

先看"三段 span 怎么落库、报障号怎么变整链"的完整旅程：

```mermaid
sequenceDiagram
    participant D as 值班（curl）
    participant WF as 受理层 controller
    participant CH as 支付通道端点
    participant ST as 替身出口 SpanHandler
    participant Q as 查询面 controller
    D->>WF: GET /test181/workflow/run?mode=fast
    Note over WF: server span 开（根：parentId=null）
    WF->>CH: WebClient 回环（自动注入 traceparent）
    Note over WF: client span 开（受理段的出站）
    CH-->>WF: SUCCESS
    Note over CH: 通道 server span 闭合 → 替身出口落库
    Note over WF: client span 闭合 → 替身出口落库
    WF-->>D: JSON（traceId 回传 = 报障号）
    Note over WF: 根 server span 闭合 → 替身出口落库
    D->>Q: GET /test181/trace/{报障号}
    Q->>ST: 按 traceId 取行（第一索引列）
    ST-->>Q: 3 行宽表（一棵树）
    Q-->>D: 整链 + 父子树 + 最慢段
```

这张图讲一遍 span 的"产生→落库→被查"三级：三段 span 各自在闭合时进替身出口（§8.1 流水线的缓冲与传输两级在单工程里由 brave 内部承担），查询面只认 traceId 一把钥匙。值班的两步操作对齐这张图的首尾。

第一步，制造一次下单（正常链），响应体回传报障号：

```bash
curl -s "http://localhost:$PORT/test181/workflow/run?mode=fast"
```

预期输出（traceId 是样本值，以实测为准）：

```json
{"orderNo":"SO-20261128-001","mode":"fast","traceId":"6b0a40917dd6570b4fc3bad6547ca06a","chargeResult":"SUCCESS","channelStatus":200}
```

同一时刻的控制台（关联段 `[traceId-spanId]` 由 Boot 自动渲染）：

```text
INFO 32244 --- [test181] [ctor-http-nio-6] [6b0a40917dd6570b4fc3bad6547ca06a-4fc3bad6547ca06a] t.test181.service.WorkflowService  : 受理层：订单 SO-20261128-001 收单，mode=fast，转发支付通道
INFO 32244 --- [test181] [ctor-http-nio-5] [6b0a40917dd6570b4fc3bad6547ca06a-42a2dd86a8fc8d1e] t.test181.controller.WorkflowController : 支付通道：扣款成功
```

两行日志同一个 traceId、两个 spanId——业务动作被观测的同时，号已经进了替身出口。

第二步，拿报障号点查（SOP 第 3 步的机械化）：

```bash
curl -s "http://localhost:$PORT/test181/trace/6b0a40917dd6570b4fc3bad6547ca06a"
```

预期输出（id 为样本值，时长/偏移毫秒级抖动以实测为准）：

```json
{"traceId":"6b0a40917dd6570b4fc3bad6547ca06a","rowFound":3,"rootSpanId":"4fc3bad6547ca06a","tree":[{"spanId":"4fc3bad6547ca06a","parentId":null,"name":"http get /test181/workflow/run","kind":"SERVER","offsetMs":0,"durationMs":5,"isError":false},{"spanId":"ca35b6cb08f650af","parentId":"4fc3bad6547ca06a","name":"http get","kind":"CLIENT","offsetMs":1,"durationMs":3,"isError":false},{"spanId":"42a2dd86a8fc8d1e","parentId":"ca35b6cb08f650af","name":"http get /test181/inner/charge","kind":"SERVER","offsetMs":2,"durationMs":1,"isError":false}],"slowest":{"name":"http get /test181/workflow/run","durationMs":5}}
```

逐条判读：

- **rowFound: 3**——三段 span 全召回、一个不少：宽表一行一个 span，点查按第一索引列取整链（§8.4）。
- **根段的两个指纹**：`parentId: null` 是"这条链从这里开始"的标记；根段 spanId `4fc3bad6547ca06a` 恰是 traceId 的**后 16 位**——01 关族谱的"根 spanId = traceId 低 64 位"在存储行里再证一次。
- **父子链**：受理 server → client → 通道 server，`parentId` 逐段相扣——链路瀑布不用画图工具，从 JSON 里直接可读。
- **slowest**：整链取回后值班先看哪一段？查询面直接给出——这就是"排障 SOP 第 3 步机械化"的落脚点。
- 一个容易被忽略的细节：这次点查请求**自己也有一个 server span**（宽表里 `name=http get /test181/trace/{traceId}` 那行）——查询面也被观测，"谁在什么时候查过这条链"本身就是审计数据（§8.6 查询行：控制面代理+鉴权）。

**场景二：SaaS 多租户运营·组合查巡检——慢链与"用户无感的失败"**

**业务现场**：SaaS 平台的运营每周巡检："哪些租户的链路慢了？哪些链路藏着没爆出来的错？"**痛点**：点查要"先有号"——巡检恰恰是没有号的时候：你不知道哪条链有问题，才要查；只会点查的后端（Tempo 哲学）在这里失灵。**落点**：§8.5② 组合查（服务名+条件+时间窗找 trace 列表）+ §8.4 的组合查建模（倒排/列存）；§8.3 尾部采样"错误必留、慢必留"在查询面的镜像——巡检查的就是这两类。**设计要点**：两条 curl 制造两种问题链——`mode=slow` 通道段恰好 300ms（慢链）、`mode=fail` 通道段 500 但受理层兜底降级 200（"用户无感的失败"）；组合查按 `minDurationMs` 与 `errored` 各查一次，机器判定不靠肉眼。

制造两条问题链（慢链 + 错误链；输出里 traceId 为样本值）：

```bash
curl -s "http://localhost:$PORT/test181/workflow/run?mode=slow"
curl -s "http://localhost:$PORT/test181/workflow/run?mode=fail"
```

预期输出（两条都成功返回——fail 那条受理层兜底成了 DEGRADED，对用户仍是"业务成功"形态）：

```json
{"orderNo":"SO-20261128-001","mode":"slow","traceId":"6b0a4091266282fc23e09611150ff6e0","chargeResult":"SUCCESS","channelStatus":200}
{"orderNo":"SO-20261128-001","mode":"fail","traceId":"6b0a4092071398d18e2ed9ef72424619","chargeResult":"DEGRADED","channelStatus":500}
```

巡检第一查：慢链（时长门槛 100ms、时间窗 1 小时）：

```bash
curl -s "http://localhost:$PORT/test181/traces?serviceName=test181&minDurationMs=100&lookbackMinutes=60"
```

预期输出（时长为样本值；fast 链只有 5ms 档，全部被 100ms 门槛排除）：

```json
{"query":{"serviceName":"test181","minDurationMs":100,"errored":null,"lookbackMinutes":60,"limit":20},"matchedTraces":1,"traces":[{"traceId":"6b0a4091266282fc23e09611150ff6e0","spanCount":3,"maxDurationMs":309,"hasError":false,"slowestSpan":"http get /test181/workflow/run","slowestDurationMs":309}]}
```

巡检第二查：错误链（链上任意 span 含错）：

```bash
curl -s "http://localhost:$PORT/test181/traces?serviceName=test181&errored=true&lookbackMinutes=60"
```

预期输出：

```json
{"query":{"serviceName":"test181","minDurationMs":null,"errored":true,"lookbackMinutes":60,"limit":20},"matchedTraces":1,"traces":[{"traceId":"6b0a4092071398d18e2ed9ef72424619","spanCount":3,"maxDurationMs":23,"hasError":true,"slowestSpan":"http get /test181/workflow/run","slowestDurationMs":23}]}
```

逐条判读：

- **慢链查询 matchedTraces=1**：全库只有慢链过 100ms 门槛——fast 链（约 5ms）与历次查询请求自己的 span（1~3ms）全被排除；§8.3"慢调用必留"的查询面，巡检先查慢的。
- **错误链查询 matchedTraces=1，但对用户是 200**：fail 链的受理层兜底降级了——业务成功率 100% 的假象下，只有存储里的 error 标签能证明这次失败发生过。**组合查是发现"无感失败"的唯一入口**——这就是运营要组合查能力、选型时不能只问点查的现场理由（§8.4 三问①）。
- **实证新知（本桥接组合实测）**：500 的错误证据只落在被调方 server span；**调用方 client span 收到 500 不挂 error 标签**（`outcome=SERVER_ERROR`、`status=500` 在，但 `isError=false`）。组合查按"链上任意 span 含错"判定，整链照样召回——定位时要看链内哪一段真挂了红。

把错误链那一行宽表摊开看（`GET /test181/store/dump` 返回全量行，这里是其中错误的一行）：

| 字段 | 值（样本） | 读出什么 |
|---|---|---|
| `name` / `kind` | `http get /test181/inner/charge` / `SERVER` | 错误落在**支付通道段**（被调方），不是受理段也不是出站段 |
| `isError` | `true` | 组合查 `errored=true` 的判定来源 |
| `durationMs` | `14` | 通道段 15ms 档就失败了——错误链不等于慢链，两查分开 |
| `exportCause` | `FINISHED` | 正常闭合后导出（不是 ORPHANED 泄漏、不是 FLUSHED 关停冲刷） |

这一行的 `tags` 标签面（§8.2 max-attributes 与 §8.4 高基数杂项的现场样本）：

| 标签 | 值（样本） | 读出什么 |
|---|---|---|
| `error` | `支付通道余额校验失败` | brave 把异常消息落成 error 标签——`is_error` 列的来源之一 |
| `exception` | `IllegalStateException` | 异常类名，机器可分组统计 |
| `outcome` / `status` | `SERVER_ERROR` / `500` | 交互结果档位与 HTTP 状态 |
| `method` / `uri` | `GET` / `/test181/inner/charge` | **低基数**（路由模板）——可进索引列 |
| `http.url` | `/test181/inner/charge` | 带查询串的原始 URL——**高基数风险**，只能住 tags（attributes） |

**场景三：金融/中台·容量账评审门——上线前把账算给人看**

**业务现场**：上线评审会，架构师要拍"span 存到哪、花多少钱"，被追问"一天多少 GB"。**痛点**：§8.4 三问②的公式——`日请求数 × 平均 span/请求 × 平均 span 字节数 × 采样率`——躺在文档里，评审会上没人真的按一遍计算器；"感觉放得下"不是验收语言。**落点**：§8.4 三问② + §8.6 留存红线——把公式接口化，输入四个业务量与留存参数，输出日增 span 数、字节数（人性化单位）、热留存总量与判定带。**设计要点**：判定带是 demo 的演示阈值（教学口径），评审按你司预算调；正文那笔"10 万日请求 × 40 span × 1KB × 5% ≈ 200MB/日"的账在这里逐字重现。

```bash
curl -s "http://localhost:$PORT/test181/capacity?dailyRequests=100000&spansPerReq=40&bytesPerSpan=1024&sampleRate=0.05&hotDays=14&archiveDays=0"
```

预期输出（**纯确定性算术，逐字节可复现**）：

```json
{"inputs":{"dailyRequests":100000,"spansPerReq":40,"bytesPerSpan":1024,"sampleRate":0.05,"hotDays":14,"archiveDays":0},"sampledRequests":5000,"dailySpans":200000,"dailyBytes":204800000,"dailyBytesHuman":"195.3 MiB","hotRetention":{"days":14,"bytes":2867200000,"human":"2.67 GiB"},"archive":{"days":0,"bytes":0,"human":"0.0 MiB","hotSharePercent":null},"longRetentionFlag":false,"verdict":"低成本档：日增不足 1 GiB，对象存储/普通引擎轻松扛（§8.4：对象存储随便放）"}
```

逐条判读：

- **dailyBytes=204800000 ≈ 195.3 MiB**——正文 §8.4 那笔"≈200MB/日"的账，接口化后逐字对上：采样率收口（10 万 → 5000）在先、span 数（×40）与字节数（×1KB）在后，公式每一项都有对应字段。
- **hotRetention=2.67 GiB（14 天）**——TTL 留存窗口在容量上的形状：§8.6"span 14 天"红线乘上日增量，就是热存储要扛的总量。
- **verdict 低成本档**——这个量级对象存储随便放（§8.4）；要不要组合查能力，交给场景四的三问。

**场景四：架构评审会·选型矩阵机器化——三问填空即出结论**

**业务现场**：评审会第二个议题：后端选 Zipkin+ES、ClickHouse 还是 Tempo。**痛点**：矩阵是死的、会上的输入是活的——排障入口、量级、要不要分析资产，每次评审三问的答案都不一样；拍脑袋选错格子（拿组合查需求选了 Tempo）是 §8.7 点名的返工病。**落点**：§8.4 选型三问机器化——`queryMode`/`dailyRequests`/`analyzeAsset` 三个输入进查询串，结论与三问理由一起回。**设计要点**：判定线（百万日请求量级）是演示阈值；`reasons` 逐条回指三问——ADR 里"为什么"字段直接抄。

两组输入对照（同一公式，两个格子）：

```bash
curl -s "http://localhost:$PORT/test181/storage-review?queryMode=point&dailyRequests=100000&analyzeAsset=false"
curl -s "http://localhost:$PORT/test181/storage-review?queryMode=combo&dailyRequests=1000000&analyzeAsset=true"
```

预期输出（**纯确定性，逐字节可复现**）：

```json
{"inputs":{"queryMode":"point","dailyRequests":100000,"analyzeAsset":false},"backend":"Zipkin 内存（学习/demo）或 Grafana Tempo 廉价点查","reasons":["三问① 排障入口=报障号点查：Tempo 的廉价点查哲学正好够用，组合查能力让出去不心疼","三问② 日请求 100000：量级不大，学习期连内存后端都够","三问③ 分析资产=否：列存的聚合优势用不上，不为用不上的能力付运维成本"]}
{"inputs":{"queryMode":"combo","dailyRequests":1000000,"analyzeAsset":true},"backend":"ClickHouse（span 大宽表 + 列存聚合）","reasons":["三问① 排障入口=主动巡检组合查：需要倒排/列存聚合，Tempo 的弱组合查直接出局","三问② 日请求 1000000：组合查引擎按这个量级配分区与副本","三问③ span 当分析资产：成本归因/评估飞轮要按租户按标签切片，列存优势放大"]}
```

并排判读：结论变的是**格子**（廉价点查 → 列存宽表），不变的是**三问的推理链**——§8.4 的矩阵由"判据表"变成"可执行判定"，评审会现场输入即得结论，理由随结论一起进 ADR。

**场景五：平台工程·导出配置分级灰度——开发全采/生产抽样两环境对照**

**业务现场**：平台工程给发布分级：开发环境全采（排障样本一个不漏），生产抽样（成本）。§8.2 的 `probability` 一个键管这事，但"配置改了到底生效没有"要机器可验。**痛点**：采样配置的生效面看不见——改了 probability，界面上什么都没变；"到底少发了多少 span"没有数字，分级灰度变成口头承诺。**落点**：§8.2 sampling probability + §8.1 采样在第一级（产生）就分流——探针端点交出绑定值与替身出口行数；变体冷启动跑两极对照。**设计要点**：探针同时交出路线 A 键组的"存在性体检"（新/旧前缀在 Environment 里在不在、zipkin 上报模块在不在 classpath）——本工程不引 zipkin 模块（降级口径），键组绑定以 §8.2 实证表格为准，这件事当场可验。

先看全采（默认 1.0）一侧的探针：

```bash
curl -s "http://localhost:$PORT/test181/export-config"
```

预期输出（storeRowsSinceStartup 随你跑过的请求数累加，此处为本批序列的实跑值——4 次 run×3 段 + 7 次查询×1 段；以实测为准）：

```json
{"tracerImpl":"BraveTracer","samplingProbability":1.0,"storeRowsSinceStartup":19,"routeAProbe":{"newKeySetInEnv":false,"oldKeySetInEnv":false,"zipkinReporterOnClasspath":false,"note":"本工程 classpath 无 zipkin 上报模块：路线 A 五键的绑定实证见正文 §8.2 表格；本 demo 的导出出口 = InMemorySpanStore 替身（SpanHandler）"}}
```

再跑关停一侧的**变体冷启动**（一个命令行参数，零改码——§8.2"全部是配置"的现场演示）：

```bash
pkill -f test181-1.0-SNAPSHOT.jar; sleep 1
cd test181
java -jar target/test181-1.0-SNAPSHOT.jar --management.tracing.sampling.probability=0.0 > runB.log 2>&1 &
# 启动日志取新端口后:
export PORT=<新端口>
curl -s "http://localhost:$PORT/test181/workflow/run?mode=fast"
curl -s "http://localhost:$PORT/test181/export-config"
curl -s "http://localhost:$PORT/test181/trace/6b0a40abce46cec7ef8c0e42180d109c"
```

预期输出（三步一次跑完；traceId 为样本值）：

```json
{"orderNo":"SO-20261128-001","mode":"fast","traceId":"6b0a40abce46cec7ef8c0e42180d109c","chargeResult":"SUCCESS","channelStatus":200}
{"tracerImpl":"BraveTracer","samplingProbability":0.0,"storeRowsSinceStartup":0,"routeAProbe":{"newKeySetInEnv":false,"oldKeySetInEnv":false,"zipkinReporterOnClasspath":false,"note":"本工程 classpath 无 zipkin 上报模块：路线 A 五键的绑定实证见正文 §8.2 表格；本 demo 的导出出口 = InMemorySpanStore 替身（SpanHandler）"}}
{"traceId":"6b0a40abce46cec7ef8c0e42180d109c","rowFound":0}
```

同一时刻的控制台（变体运行）：

```text
INFO 32507 --- [test181] [ctor-http-nio-2] [6b0a40abce46cec7ef8c0e42180d109c-ef8c0e42180d109c] t.test181.service.WorkflowService  : 受理层：订单 SO-20261128-001 收单，mode=fast，转发支付通道
INFO 32507 --- [test181] [ctor-http-nio-5] [6b0a40abce46cec7ef8c0e42180d109c-0d5a61f10bbb43ee] t.test181.controller.WorkflowController : 支付通道：扣款成功
```

两极对照判读表：

| 证据 | 全采（1.0） | 关停（0.0） | 说明 |
|---|---|---|---|
| 业务行为 | `SUCCESS` 200 | `SUCCESS` 200 | 采样不碰业务 |
| 响应体 traceId | 32 位号在 | 32 位号在 | 号面照旧 |
| 日志关联段 | `[id32-id16]` 完整 | `[id32-id16]` 完整 | 日志照旧（00 关场景四同款结论） |
| 替身出口 storeRows | 19（随请求累加） | **0** | 采样只关导出面：未采样 span 根本不进导出链 |
| 点查 | `rowFound: 3` | **`rowFound: 0`** | 存储里没有——号还能读，但**当不了排障证据** |

```mermaid
sequenceDiagram
    participant OPS as 平台工程（运维）
    participant APP as Boot 应用
    participant SINK as 替身出口 SpanHandler
    alt 开发环境：probability=1.0 全采
        OPS->>APP: GET /workflow/run（一次下单）
        APP->>SINK: 3 段 span 逐个闭合落库
        SINK-->>OPS: storeRows 随请求累加（点查 rowFound=3）
    else 生产环境：probability=0.05 抽样（demo 取 0.0 两极实跑）
        OPS->>APP: GET /workflow/run（同一动作）
        Note over APP: 采样决策 sampled=false（产生级分流，§8.1）
        APP->>SINK: 0 段 span——不进导出链
        SINK-->>OPS: storeRows=0（点查 rowFound=0）
    end
```

这张图讲清分级灰度的本质：**同一个业务动作，出口行数由第一级的采样决策决定**——业务层与号面在两个分支里完全相同，变的只有替身出口收到的行数。生产配 5% 而不是 0%（demo 取两极是为了确定性）：错误链由 §8.3 的尾部采样在 Collector 兜底必留，这就是 §8.2 的"学习期全采、生产回到 07 关分级策略"。

两环境配置对照表（分级灰度的样板）：

| 环境 | `management.tracing.sampling.probability` | 目的 | 出口效果 |
|---|---|---|---|
| 开发/学习 | `1.0`（全采） | 排障样本一个不漏 | 出口行数 = 请求数 × 3 段 |
| 生产常态 | `0.05`（5% 抽样） | 成本与覆盖的平衡 | 出口量降约 20 倍；错误/慢链由尾部采样兜底（§8.3） |
| 事故追查期 | 临时调回 `1.0`（动态刷新或滚动重启） | 取证窗口 | 出口量瞬时放大；TTL 到期自动回收（§8.6） |

**场景六：医疗影像/金融合规·冷热分层成本账——热窗 7 天 + 冷归档 90 天**

**业务现场**：合规检查：监管要求链路数据留存 90 天，预算只批了 7 天热存储——§8.6 留存表里"span 14 天 / 档案 90 天+"两行在会上撞车。**痛点**：全热 90 天的存储账没人算，拍脑袋"那就全删到 7 天"踩审计红线；§8.6 的经验（先砍采样→再砍 span→最后才动档案）需要一个能当场按的算器。**落点**：§8.6 冷数据行 + 留存红线——`/capacity` 的 `hotDays`/`archiveDays` 两个参数把冷热分层算进同一笔账：热窗总量、归档总量、热占比，外加"span 留存过 30 天线"的机器旗标。**设计要点**：归档只收"热窗之外"的量（热 7 天 + 归档 90 天 = 归档 83 天）；`hotSharePercent` 是降本论证的核心数字——热存储压力降到全热的几成。

```bash
curl -s "http://localhost:$PORT/test181/capacity?dailyRequests=50000&spansPerReq=40&bytesPerSpan=1024&sampleRate=0.05&hotDays=7&archiveDays=90"
```

预期输出（**纯确定性算术，逐字节可复现**）：

```json
{"inputs":{"dailyRequests":50000,"spansPerReq":40,"bytesPerSpan":1024,"sampleRate":0.05,"hotDays":7,"archiveDays":90},"sampledRequests":2500,"dailySpans":100000,"dailyBytes":102400000,"dailyBytesHuman":"97.7 MiB","hotRetention":{"days":7,"bytes":716800000,"human":"683.6 MiB"},"archive":{"days":90,"bytes":8499200000,"human":"7.92 GiB","hotSharePercent":7.8},"longRetentionFlag":true,"verdict":"低成本档：日增不足 1 GiB，对象存储/普通引擎轻松扛（§8.4：对象存储随便放）"}
```

逐条判读：

- **热 683.6 MiB（7 天）vs 归档 7.92 GiB（83 天）**——同一笔日增账被时间维度的两段窗口分开扛：热存储只扛可点查窗口，超窗的量归档对象存储（§8.6 冷数据行）。
- **hotSharePercent=7.8**——"合规 90 天 + 预算 7 天"不撞车的算术：热存储压力降到全热 90 天的 **7.8%**，降本论证会上就用这个数字。
- **longRetentionFlag=true**——span 留存过 30 天线，触发 §8.6 优先级线：**先砍 span 采样率、再砍 span 留存、最后才动档案**——档案是审计底线（不在 span 账里另算），span 是排障奢侈品；这条线在 ADR 里必须过一遍。

❓ **一问自查**：六个场景各自把本篇哪个机制变成了"可交付的验收物"？为什么场景二的"无感失败"只有组合查能发现、接口成功率反而看不见？场景五 `probability=0.0` 时响应体 traceId 与日志关联段为什么还在、点查却 `rowFound=0`？（判据：场景一 → 点查 = 排障 SOP 第 3 步机械化（§8.5①/§8.4 第一索引列），根段 spanId = traceId 后 16 位再证族谱；场景二 → 巡检是"没有号"的查询（§8.5②），受理层兜底 200 让失败只剩存储里的 error 标签能证明——错误证据只落被调方 server span、client span 收 500 不挂 error 标签（本桥接组合实测）；场景三 → §8.4 三问②公式接口化，195.3 MiB 对正文 ≈200MB/日；场景四 → 矩阵 + 三问可执行化（§8.4）；场景五 → 采样只关导出面（§8.1 产生级分流，00 关场景四同款）——业务/号面/日志三照旧，出口为零、点查落空；场景六 → 冷热分层把合规留存与预算热窗分开算，热占比 7.8% 是降本论证数字、longRetentionFlag 触发 §8.6 优先级线。）

## 8.9 本关交付与下一关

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

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §8.8 企业级应用场景（15 行行业速查总表〔SaaS 租户链路运营/电商大促值班/金融上线评审/云平台后端选型/平台工程发布分级/医疗金融合规留存/游戏多后端分发/出行跨境脱敏/内容社区脏 span/IoT 高频心跳/政企内网无法出网/教育课堂演示/运营商历史回查/直播洪峰丢弃策略/全行业导出配置键迁移——行业+落点组合与 00-03 篇及 13 夹速查表零重复，视角 = 存储工程的行业变现：点查 SOP/组合查巡检/容量账/选型/分级灰度/冷热分层〕+ 6 场景 × test181 自包含 demo 工程〔包根 test.test181，Boot 4.1 单工程零 LLM 零桩模型——**存储工程篇降级口径**：本机无 Zipkin/ES/ClickHouse/Collector，导出出口降级为进程内替身 `brave.handler.SpanHandler`（javap 实证 `end(TraceContext,MutableSpan,Cause)` 返回 boolean + Cause 枚举四值；Boot 4.1 `BraveAutoConfiguration.braveTracing` 第二参收集 `List<brave.handler.SpanHandler>` Bean 进导出链——声明即接线），查询语义用内存宽表过滤器机器判定，容量账/选型评审/冷热分层纯确定性算术接口化；WebClient 回环自调用一次 run 恰好三段 span（受理 server→出站 client→通道 server）一棵树三形态：①电商大促值班点查 SOP——报障号一个 curl 召回整链 + 父子树 + slowest 慢段 + 根 spanId=traceId 后 16 位族谱再证 + 1 时序图；②SaaS 组合查巡检——minDurationMs=100 只召回 300ms 慢链 + errored=true 只召回错误链，**实证新知**：500 的 error/exception/outcome 三标签只落被调方 server span、调用方 client span 收 500 不挂 error 标签（outcome=SERVER_ERROR 而 isError=false），受理层兜底降级 200 使"无感失败"只有存储 error 标签能证明——组合查价值的现场论证；③容量账评审门——10 万日请求×40 span×1KB×5% = dailyBytes 204800000（195.3 MiB）逐字对上正文 §8.4 那笔 ≈200MB/日；④选型矩阵机器化——point-only→Tempo 廉价点查 vs combo+资产→ClickHouse 两格子对照；⑤导出分级灰度——探针端点（tracerImpl/samplingProbability/storeRows/routeAProbe 新旧键存在性+zipkin 模块 classpath 体检）+ `--management.tracing.sampling.probability=0.0` 变体冷启动两极对照：业务 SUCCESS/响应体 traceId/日志关联段三照旧，替身出口 storeRows=0、点查 rowFound=0（采样只关导出面）+ 1 alt 时序图 + 两环境配置对照表；⑥冷热分层成本账——热 7 天 683.6 MiB vs 归档 83 天 7.92 GiB、hotSharePercent=7.8%（合规 90 天预算 7 天不撞车的算术）+ longRetentionFlag 触发 §8.6 优先级线〕；四次冷启动（端口 52789/52877/52957/52942，含 0.0 变体 52942）结构字段逐字一致、随机号各不同、容量账数字逐字节相同；原 §8.8「本关交付与下一关」顺移 §8.9（篇内零 §8.8 自引；跨篇引用面 grep 三形态全过——07 篇 §8.3×2、02 篇 §8.3、13 夹 06 篇与 09 篇全篇级、项目 27 篇 §2-§5 均在插入点前零受累）；铁律 0 新增实证：brave 6.3.1 SpanHandler.end/MutableSpan 全访问器面（traceId()/id()/parentId()/name()/startTimestamp()/finishTimestamp()/kind()/localServiceName()/error()/tags() 迭代序未定义→TreeMap 兜底）/TraceContext 三 String 访问器、Boot 4.1 `ZipkinWithBraveTracingAutoConfiguration`（在 spring-boot-micrometer-tracing-brave 内、依赖 zipkin-reporter 类不在本 demo classpath 不激活——spring-boot-zipkin 模块不在本地仓库）；本机 spring-boot-zipkin 未入库 → 路线 A 键组绑定以 §8.2 表格为准（探针 routeAProbe 当场可验）；10 个源码块（pom+yaml+启动类+7 java）与 /tmp/test181 盘上文件逐字节一致，8 个 java 块注释密度 25.0%~38.8% 全部 ≥25%；六次冷启动取证（52789/52877/52957/52942 + 补注释冒烟 53359/53719），容量账 JSON 在第 6 次冷启动逐字节复现（md5 一致）；自检三件套全绿——结构自检 0 发现、mermaid audit 0 阻断、mermaid.parse 新增 2 块全过；篇尾补建变更史（本篇原无）。