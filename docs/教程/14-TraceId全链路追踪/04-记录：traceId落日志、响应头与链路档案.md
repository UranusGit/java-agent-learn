# 记录：traceId 落日志、响应头与链路档案

> **定位**：traceId 生成之后，工业系统要回答三个"记录"问题：**给用户看**（响应头回写 traceId，报错时用户报号）、**给机器看**（结构化日志进 ES/Loki）、**给审计看**（每次 Agent 交互的链路档案落库可查）。本关把三条记录通道一次做齐，并给出留存周期与隐私的红线。
>
> **读者画像**：完成 00-03 关，要把自己练手的 trace 能力变成"可查、可审计、可交差"的记录体系。
>
> **前置阅读**：[教程 00-Agent基础与核心/03-工具调用]。


## 4.1 通道一：traceId 回写响应头

工业惯例：API 出错时响应头带 `X-Trace-Id`，客服/用户报这个号，运维 `grep` 一下直达现场。实现是一个 WebFilter（与 03 关 TenantBaggageFilter 并列，`@Order` 稍后执行保证拿到最终 traceId）：

```java
// src/main/java/demo/demo01/obs/TraceIdResponseFilter.java（本关完整版）
package demo.demo01.obs;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(-100)   // ★ 晚于 TenantBaggageFilter(-200)：行李先上车，再发身份证
public class TraceIdResponseFilter implements WebFilter {

    private final Tracer tracer;

    public TraceIdResponseFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return chain.filter(exchange)
                .transformDeferred(call -> Mono.deferContextual(ctx -> {
                    // ★ 响应路径上读当前 span：WebFlux 下借助自动传播，此处仍在链路上下文
                    Span span = tracer.currentSpan();
                    if (span != null) {
                        exchange.getResponse().getHeaders().add("X-Trace-Id", span.context().traceId());
                    }
                    return call;
                }));
    }
}
```

验证：

```bash
curl -si -X POST "http://localhost:8080/chat" \
  -d "message=现在几点了" | head -8
# 预期响应头：X-Trace-Id: 64f8a1c2...
```

> 为什么用 `transformDeferred` + `deferContextual`：WebFlux 中 header 写入发生在响应组装时，直接在 filter 开头读 span 可能拿到 null（尚未进入订阅上下文）；挂到 Reactor Context 的自动传播链上读才稳定（[教程 03-WebFlux与响应式编程/00-WebFlux从零入门] 的订阅时机问题）。

```mermaid
sequenceDiagram
    autonumber
    participant CL as 客户端
    participant TB as TenantBaggageFilter<br/>@Order(-200)
    participant TR as TraceIdResponseFilter<br/>@Order(-100)
    participant CH as 下游过滤链与 Controller
    participant RS as 响应对象

    CL->>TB: POST /chat + X-Tenant-Id
    TB->>TB: tenant-id 写入 Baggage，行李先上车
    TB->>TR: 继续过滤链
    TR->>CH: chain.filter 取得下游 Mono，尚未执行
    TR->>TR: transformDeferred 包装写头逻辑
    Note over TR: 包装到订阅时才执行<br/>直接在 filter 开头读 span 会拿到 null
    TR->>TR: 订阅时 deferContextual 读到 Reactor Context
    TR->>TR: tracer.currentSpan 取当前 span
    alt span 非 null
        TR->>RS: 预写响应头 X-Trace-Id
    else span 为 null
        TR->>RS: 不写响应头
    end
    TR->>CH: 订阅下游 Mono
    CH-->>CL: 响应体
```

读图引导：请求按 `@Order` 先经行李过滤器、再经 trace 过滤器，但响应头不是在线性代码里立刻写——`transformDeferred` 把写头动作推迟到 Mono 被订阅，`deferContextual` 保证执行那一刻正处在 Reactor Context 中，`tracer.currentSpan()` 才稳定读得到；在 filter 开头直接读，落到的正是图里标注的 null 分支。

## 4.2 通道二：结构化日志（给机器看）

grep 适合人肉排障，工业检索要结构化。最小改动：自定义 pattern 输出 KV 行（不引新依赖，与零额外安装偏好一致；将来换 Logstash encoder 只改 pattern 处）：

```yaml
# application-observation.yml（本关完整版：03 关基础上追加 logging 段）
management:
  tracing:
    sampling:
      probability: 1.0
    baggage:
      remote-fields:
        - tenant-id
      correlation:
        enabled: true
        fields:
          - tenant-id
logging:
  pattern:
    # ★ Boot 4.1 关联段已独立挂在 logging.pattern.correlation（默认 %correlationId）；
    #   改 level 不再影响 traceId，但自定义 console 必须保留 ${LOG_CORRELATION_PATTERN:-} 插槽
    level: "%5p"
    console: "%d{HH:mm:ss.SSS} %-40.40logger{39} ${LOG_LEVEL_PATTERN:%5p} ${LOG_CORRELATION_PATTERN:-} {tenant-id=%X{tenant-id:-}} %m%n${LOG_EXCEPTION_CONVERSION_WORD:%wEx}"
```

**pattern 配置与占位符规格**（spring-boot 4.1.0 配置元数据 + logback-classic 1.5.34 字节码实证）——这张表回答"上面 yaml 里每个键、每个占位符是什么、默认值是什么、动了 traceId 会怎样"：

| 元素 | 类型/转换字 | 默认值 | 作用 |
|------|------------|--------|------|
| `logging.pattern.level` | 配置键 | `%5p`（仅级别） | **Boot 4.1 不再用它承载 traceId**（Boot 3 的旧写法才是往这里追加 `%X` 占位）；改它不会弄丢关联段（00 关 0.5 实测） |
| `logging.pattern.correlation` | 配置键 | `%correlationId`（渲染为 `[traceId(32)-spanId(16)]`） | **Boot 4.1 关联段的真正挂载点**；自定义 `logging.pattern.console` 时必须保留 `${LOG_CORRELATION_PATTERN:-}` 插槽 |
| `logging.pattern.console` | 配置键 | Boot 默认控制台格式（内含 `${LOG_CORRELATION_PATTERN:-}`） | 整行骨架；`${LOG_LEVEL_PATTERN:%5p}` 引用 level pattern，`${LOG_CORRELATION_PATTERN:-}` 引用关联段 |
| `%X{traceId:-}` / `%X{spanId:-}` | MDC 转换字 `X`（别名 `mdc`） | MDC 无值时输出空（`:-` 后可写缺省文本） | 直接从 MDC 取链路号；仍可用，但绕过 `CorrelationIdFormatter` 的定宽/分隔格式，**新代码优先用 `${LOG_CORRELATION_PATTERN:-}`** |
| `%d{HH:mm:ss.SSS}` | date 转换字 `d`（别名 `date`） | — | 时间戳，花括号内自定义格式 |
| `%-40.40logger{39}` | logger 转换字 | — | logger 名左对齐 40 列、超长截断到 39 段 |
| `%5p` | level 转换字 `p`（别名 `level`） | — | 5 列对齐的日志级别 |
| `%m%n` / `%wEx` | message+换行 / 异常转换字 `ex` | — | 正文、换行、异常堆栈（`%wEx` 经 Boot 的 `LOG_EXCEPTION_CONVERSION_WORD` 注入） |

输出变成可解析的稳定格式（`{tenant-id=...}` 由 03 关 correlation 附加）：

```text
14:02:11.221 INFO  d.d.tools.TimeTool [64f8a1c2b9d04e7a3b2c1d0e9f8a7b6c-aa11bb22cc33dd44] 开始调用工具  {tenant-id=plant-b}
```

黄金法则（后面每关通用）：**任何自定义日志 pattern，必须重读 00 关 0.5 的"关联段独立"边界，手动保留 `${LOG_CORRELATION_PATTERN:-}`（或 `%correlationId`）插槽**；直接写 `%X{traceId:-}` 仍能取到 MDC，但会绕过 `CorrelationIdFormatter` 的定宽与 `-` 分隔格式。

## 4.3 通道三：链路档案落库（审计视角）

APM（Zipkin 等）存 span，但 Agent 系统还需要一份**业务审计档案**：谁、哪个租户、问了什么、调了什么工具、耗时、traceId。这是"对话回放/合规留存"（[教程 11-企业级架构主干/06-历史记录持久化与合规]）的存储侧基础。

> **需在 pom.xml 中添加依赖**（若尚无；由你决定版本管理方式）：
> spring-boot-starter-data-redis（Reactive）或 JDBC 二选一——本文用内存版演示接口，标注替换点，零额外安装。

先定义档案契约（完整文件）：

```java
// src/main/java/demo/demo01/obs/TraceArchive.java（本关完整版）
package demo.demo01.obs;

import java.time.Instant;

/** 一次 Agent 交互的链路档案：审计与排障的最小闭环记录 */
public record TraceArchive(
        String traceId,        // ★ 关联键：与日志/响应头/span 导出同号
        String tenantId,       // 来自 Baggage
        String userMessage,    // 入参摘要
        String toolsCalled,    // 本次触发的工具名（逗号分隔）
        long totalMillis,      // 端到端耗时
        Instant finishedAt) {
}
```

再写档案记录器（完整文件）：

```java
// src/main/java/demo/demo01/obs/TraceArchiveRecorder.java（本关完整版）
package demo.demo01.obs;

import io.micrometer.tracing.Tracer;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class TraceArchiveRecorder {

    private final Tracer tracer;
    private final List<TraceArchive> store = new CopyOnWriteArrayList<>();   // ★ 演示用内存库；生产替换 ReactiveRedisTemplate/JDBC（标注替换点）

    public TraceArchiveRecorder(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 在响应完成时调用：抓 traceId + baggage 组装档案 */
    public Mono<Void> record(String userMessage, List<String> toolsCalled, long totalMillis) {
        return Mono.fromRunnable(() -> {
            var span = tracer.currentSpan();
            String traceId = span == null ? "no-trace" : span.context().traceId();
            String tenant = tracer.getBaggage("tenant-id") == null
                    ? "unknown" : tracer.getBaggage("tenant-id").get();
            store.add(new TraceArchive(traceId, tenant, userMessage,
                    String.join(",", toolsCalled), totalMillis, Instant.now()));
            if (store.size() > 1000) {   // ★ 内存防护；生产由存储层 TTL 管理
                store.remove(0);
            }
        });
    }

    /** 查询接口用：按 traceId 精确查 / 全量倒序 */
    public List<TraceArchive> findAll() {
        return store.reversed();
    }
}
```

查询端点（完整文件）：

```java
// src/main/java/demo/demo01/controller/ArchiveController.java（本关完整版）
package demo.demo01.controller;

import demo.demo01.obs.TraceArchiveRecorder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;

@RestController
@RequestMapping("/archive")
public class ArchiveController {

    @Autowired
    private TraceArchiveRecorder recorder;

    // GET /archive/list?traceId=xxx （traceId 可省，省则全量）
    @GetMapping("/list")
    public Mono<List<demo.demo01.obs.TraceArchive>> list(@RequestParam(required = false) String traceId) {
        return Mono.fromSupplier(() -> {
            if (traceId == null || traceId.isBlank()) {
                return recorder.findAll();
            }
            return recorder.findAll().stream()
                    .filter(a -> a.traceId().equals(traceId))
                    .toList();
        });
    }
}
```

验证闭环三步：

```bash
curl -si -X POST http://localhost:8080/chat -H "X-Tenant-Id: plant-b" -d "message=现在几点了" | grep -i x-trace-id
# 拿到 X-Trace-Id: 64f8...
curl -s "http://localhost:8080/archive/list?traceId=64f8..."
# 预期：一条档案，tenantId=plant-b，toolsCalled 含 getCurrentTime
grep 64f8... logs/...   # 第三通道：日志同样召回
```

**三个通道同一个号**——这就是"记录"的完成态：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    R["一次请求"] --> H["响应头 X-Trace-Id<br/>给用户报障"]
    R --> L["结构化日志<br/>给检索引擎"]
    R --> D["TraceArchive 档案<br/>给审计/回放"]
    H & L & D -.->|"同一 traceId"| T["全链路召回"]
```

## 4.4 留存与隐私红线（架构师决策）

| 维度 | 建议 | 理由 |
|------|------|------|
| 日志留存 | 7~30 天 | 体积大，事故窗口外价值衰减 |
| 链路档案留存 | 90 天~1 年 | 审计/合规追溯窗口（金融类更长，见 [教程 19-AI治理与合规]） |
| 档案内容 | 入参**摘要**非全文 | prompt 可能含 PII；全文留存需脱敏管道（[教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏] 脱敏 Filter 同思路） |
| 采样与全量 | span 采样、档案全量 | 档案轻量（一条一记录），span 重（一次几十条），分级留存是成本治理（07 关展开） |

适用场景：所有要"事后可查"的生产系统；尤其是对话类 Agent（回放争议交互）与工具类 Agent（操作审计）。

不适用场景：demo 阶段档案落库可省（内存版足够）；极高频低价值调用（心跳类）可按租户关闭档案。

## 4.5 常见误区

- **在 `record()` 里读 span 拿到 no-trace**：调用时机在响应组装之后、scope 已关。正确做法：traceId 在**还在链路内**时捕获（如 controller 层先取），把值传进 recorder——上面代码在 `Mono.fromRunnable` 同链路上下文执行所以能读到；若你的组装点更晚，改为显式传参。
- **档案当 span 替代品**：档案是"一次交互一行"的粗粒度，定位慢点仍需 span 树；两者是索引与详情的关系。
- **响应头回写后忽视 CSP/缓存**：`X-Trace-Id` 每请求不同，对带 CDN 缓存的响应要确认缓存 key 不含它（否则缓存击穿）。

## 4.6 企业级应用场景

> **本节做什么**：前文把"记录"的三条通道一次建齐——响应头回写 `X-Trace-Id`（§4.1）、结构化 KV 日志（§4.2）、链路档案落库可查（§4.3），并立了留存与隐私的红线（§4.4）。这些都是**机制**；本节把它们装进真实企业的业务现场：**"可查、可审计、可交差"这三件事，在各行业的现场长什么样**——报修工单回传协议、日志平台字段抽取管道、监管抽查导出、PII 红线落地、开放夜三通道巡检、用户删除权响应。六个 demo 把六个"上线第一天就要交出的验收物"跑出真实输出。与 §4.7 的分工：那边回答"这一关交付了什么、下一关去哪"，本节回答"这套记录体系在各行业怎么落"。
>
> **零 LLM 声明**：本篇 demo **零 LLM 依赖、零桩模型**——三条记录通道都长在 HTTP、日志与存储层，工程里没有 ChatModel，六个行业的"问答与工具"全是确定性内存逻辑。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（`X-Trace-Id` 头的存在与格式、日志关联段 `[traceId-spanId]` 形态、KV 字段名、档案 JSON 字段名与业务取值）写原文。本批两次冷启动（端口 51164/51252）已对账：结构字段逐字一致、随机号各不相同。

### 4.6.1 场景速查总表（按行业）

这张表回答"决定接入三通道之后，各行业第一天怎么落"——每行的落点都锚定本篇已建好的机制，六个加粗行有对应 demo（§4.6.2）：

| 行业/业务线 | 现场：要"记录"的那一刻 | 卡点：缺这一关机制时会发生什么 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| **家电售后·App 报修**（场景一） | 用户报障"工程师没来"，App 要把那次问答的现场号随工单交上来 | 客服只能转述"昨晚有用户投诉"，支持人员面对几百万行日志无处下手 | 响应头 `X-Trace-Id` 随工单回传 + 档案凭号召回（§4.1/§4.3） |
| **连锁餐饮·多门店运营**（场景二） | 十几个门店（租户）共用一套问答服务，运营要按门店抽取日志字段 | 自由文本日志没有稳定字段，采集器只能全文索引，按租户过滤做不了 | KV 行 `[traceId-spanId]` + `{tenant-id}` 字段（§4.2） |
| **基金投顾·监管检查**（场景三） | 检查组要某机构近 90 天"谁在何时用了哪个工具"的批次证据 | 现场翻聊天记录拼证据，缺租户/工具/耗时维度 | 档案按租户导出 + 摘要红线 + 留存窗口（§4.3/§4.4） |
| **民航常旅客·证件号红线**（场景四） | 会员把证件号直接说进问题，日志与档案都不得落原文 | 随手一行 info 日志把证件号送进日志平台，档案再存全文 | 摘要门（掩码+截断）两道执行点（§4.4） |
| **高招志愿填报·开放夜值守**（场景五） | 开报之夜值班巡检"记录三通道没有断" | 三通道各自"看起来正常"，号对不上时没人发现 | 三通道同号核对巡检（§4.1-§4.3 联动） |
| **社区平台·用户注销**（场景六） | 用户行使删除权，名下问答档案要定向删除 | 只会清账号表——档案库里的交互记录还躺着 | 按租户定向删档案 + 日志滚动过期分工（§4.4） |
| 充电桩运营·充电失败投诉 | 用户投诉"充到 60% 跳枪"，App 客服要还原那次会话 | 没有响应头协议，只能请用户截图聊天记录 | `X-Trace-Id` 随客诉回传（§4.1，场景一同款协议） |
| 公积金中心·提取审核留档 | 审核问答"调了什么核验工具"要可回溯 | 工具操作无独立留痕，审计只能看最终答复 | 档案 `toolsCalled` 字段（§4.3） |
| 在线装修平台·设计争议回放 | 用户与设计 Agent 的争议对话要按号回放 | 对话散在日志文本里，回放靠人肉拼时间戳 | 档案按 traceId 点查一行定位（§4.3） |
| 货运 SaaS·司机 App 客诉 | App SDK 与后端约定"报障必带号"，老版本 App 无头要能兜底 | 协议只约定"有号"，没约定"没有号时怎么办" | 响应头存在性判据 + 无头降级（§4.1，场景一协议扩展） |
| 高校教务·选课助手对账 | 期末核对"推荐选课用了哪些数据工具" | 日志按天滚动已清、档案没建——对账无门 | 档案留存窗口 90 天~1 年（§4.4 留存表） |
| 智慧养老·紧急呼叫审计 | 独居老人呼叫问答全程要全量留档备查 | 按 span 采样留痕会漏掉关键事件 | 档案全量 + span 采样分级（§4.4"采样与全量"行） |
| 征信查询服务·最小化留存 | 问答内容本身不落盘，只留"谁查过"的事实 | 把问答全文当档案存，超出最小必要原则 | 档案存摘要 + 内容红线（§4.4"档案内容"行） |
| 全行业·档案查询接口上线 | `/archive/list` 要给支持人员用，但不能裸奔到公网 | 档案含摘要与租户，未鉴权接口就是数据泄露口 | 查询接口必须鉴权（§4.3 + 06 关红线提示） |
| 全行业·三通道接入验收 | 新服务上线前核对"三条记录通道"都真实在工作 | 验收只 curl 业务接口，记录通道断了才发现 | 场景五的四点核对当验收清单（§4.1-§4.3） |

### 4.6.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：全部走 HTTP，一个 Boot 应用一次冷启按序跑完。验证出口有三种——**HTTP 响应头**（通道一）、**控制台 KV 日志行**（通道二）、**档案查询 JSON**（通道三）；同一个号在三个出口都对得上，就是"记录"的完成态。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test177`、启动类 `ApplicationTest177`、路由前缀 `/test177/**`、profile 名与配置文件名 `application-test177.yaml` 逐字一致；工程号本身可以换（本篇 = **test177**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 51164 (http)` 后执行 `export PORT=51164`，下文 curl 统一用 `http://localhost:$PORT/...`（51164 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。curl 参数保持纯 ASCII、用户提问由服务端从参数组装——照抄零编码坑。
>
> **本工程没有 `autoconfigure.exclude` 清单**：pom 只有 webflux、actuator、两个 tracing 坐标四个依赖，数据库/Redis/模型供应商根本不在 classpath 上，没有"无关自动配置"可关（exclude 纪律针对"全家桶 pom"的工程）；tracing 相关自动装配（`BraveAutoConfiguration` 等）恰恰是本篇要用的，自然不排除。

骨架目录树（六个场景共用这一个工程）：

```text
test177/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test177/
    │   ├── ApplicationTest177.java                    # 启动类:挂 profile test177 + 开 Hooks(骨架节给出全文)
    │   ├── obs/
    │   │   ├── TraceIdResponseFilter.java             # 公共件(§4.1):通道一,X-Trace-Id 回写过滤器
    │   │   ├── TraceArchive.java                      # 公共件(§4.3):通道三的档案契约 record
    │   │   └── TraceArchiveRecorder.java              # 公共件(§4.3):档案记录器(内存版+本 demo 增量方法)
    │   ├── service/
    │   │   └── AgentAskService.java                   # 公共件:六场景共用"问一次"执行器(三层日志+落档+行李写入)
    │   └── controller/
    │       ├── TripDeskController.java                # 场景一:售后问答+报修工单+凭号召回
    │       ├── LogPipelineController.java             # 场景二:门店运营问答,交出采集器视角字段
    │       ├── FundAuditController.java               # 场景三:投顾问答+按租户导出抽查批次
    │       ├── PrivacyDeskController.java             # 场景四:证件号问答+PII 红线机器判定
    │       ├── TicketNightController.java             # 场景五:三通道同号核对巡检端点
    │       ├── CommunityDeskController.java           # 场景六:社区问答+删除权定向删除
    │       └── ArchiveQueryController.java            # 场景四/六共用:档案点查与租户圈查
    └── resources/
        └── application-test177.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test177</artifactId>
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
        <!-- WebFlux 栈:HTTP 出口(响应式栈,非 MVC);server span 由 WebFlux 观测自动装配逐请求挂上 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:传递 micrometer-observation 模块,自动装配 ObservationRegistry——
             server span(每请求 traceId 的来源)靠它才有真总线 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):提供 Tracer/Span/Baggage 接口的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- Boot 4 拆分出来的 tracing 自动装配模块(Boot 3 时代不存在):BraveAutoConfiguration 等 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 场景验证全是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（本关完整版 KV pattern——场景二验证的就是这两行 pattern 抽出的字段）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    name: test177

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 上报面,不影响 traceId 生成与日志关联段
      probability: 1.0
    baggage:
      # tenant-id 声明为可跨进程传播的字段(本 demo 单进程,声明是为了形态与生产一致)
      remote-fields:
        - tenant-id
      # correlation 开启后,baggage 字段同步进 MDC——日志 pattern 里的 %X{tenant-id:-} 才取得到值
      correlation:
        enabled: true
        fields:
          - tenant-id

logging:
  pattern:
    # 本关完整版 KV 行(§4.2):时间戳 + logger + 级别 + 关联段插槽 + 租户 KV + 正文。
    # ★ 必须保留 ${LOG_CORRELATION_PATTERN:-} 插槽——它默认渲染 [traceId(32)-spanId(16)] 关联段;
    #   自定义 console 后丢了它,机器就抽不到 traceId 字段(本节场景二验证的就是这件事)
    console: "%d{HH:mm:ss.SSS} %-30.30logger{29} ${LOG_LEVEL_PATTERN:%5p} ${LOG_CORRELATION_PATTERN:-} {tenant-id=%X{tenant-id:-}} %m%n${LOG_EXCEPTION_CONVERSION_WORD:%wEx}"
```

启动类全文：

```java
// test/test177/ApplicationTest177.java —— 启动类:挂 profile test177,与 application-test177.yaml 逐字自洽
package test.test177;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test177 全部子包:obs/controller/service 全被收进来
public class ApplicationTest177 {

    public static void main(String[] args) {
        // WebFlux 必配(00 关 0.5 的隐藏前提):不开它,server span 不随 Reactor Context 传到业务方法,
        // 业务日志关联段为空、tracer.currentSpan() 返回 null——三通道记录全部失联
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest177.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test177");
        app.run(args);
    }
}
```

构建与启动（后续场景的验证出口都从这条命令出发）：

```bash
cd test177
mvn clean package -DskipTests
java -jar target/test177-1.0-SNAPSHOT.jar 2>&1 | tee test177-run.log
```

预期输出（启动行，时间戳/端口以实测为准）：

```text
10:25:58.662 o.s.b.r.netty.NettyWebServer    INFO [                                                 ]  {tenant-id=} Netty started on port 51164 (http)
```

怎么读这一行：关联段渲染成 51 格**定宽空白**、`{tenant-id=}` 为空——启动线程（main）上没有活跃 span、也没有行李，插槽在、号不在；等第一个请求进来，这两处都会被填上（§4.1 响应头回写、§4.2 关联段、03 关行李三者同框）。

四个公共件先落位（三条通道的机制落形，六个场景共用；完整文件）：

通道一过滤器（§4.1 完整版原样落进 demo，`X-Trace-Id` 会写在**每一个**响应上——包括工单/查询这些"非问答"请求，每请求一号）：

```java
// test/test177/obs/TraceIdResponseFilter.java —— 通道一(§4.1 完整版):把 traceId 回写进响应头 X-Trace-Id,
// App/前端从响应头读号随工单回传——报障从"工程师 grep 日志"前移到"用户报号"
package test.test177.obs;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component   // 自动装配注册为 WebFilter;order 决定它相对其他过滤器(TenantBaggageFilter 等)的位置
@Order(-100)   // ★ 晚于行李过滤器(-200):行李先上车,再发身份证
public class TraceIdResponseFilter implements WebFilter {

    private final Tracer tracer;   // Tracer 由 Boot tracing 自动装配提供(Brave 桥的实现)

    public TraceIdResponseFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 本过滤器只在"组装期"把写头动作挂到订阅路径上——组装期与执行期隔着异步缝隙,这是 WebFlux 的常态
        return chain.filter(exchange)
                // ★ transformDeferred:包装的是"订阅时"的下游 Mono——写头动作推迟到真正订阅那一刻,
                //   而不是在 filter 组装期立刻执行(组装期还没有可读的链路上下文)
                .transformDeferred(call ->
                        // ★ deferContextual:执行时借 Reactor Context 恢复链路上下文,
                        //   这一刻 currentSpan() 才稳定非 null(§4.1 讲过的订阅时机问题)
                        Mono.deferContextual(ctx -> {
                            Span span = tracer.currentSpan();
                            if (span != null) {
                                // 写在响应对象上:这一批响应尚未提交,头还有机会补进去;
                                // 号 = 当前 span 的 traceId,与日志关联段、档案落库的是同一个号
                                exchange.getResponse().getHeaders().add("X-Trace-Id", span.context().traceId());
                            }
                            // span 为 null(无观测/no-trace)时不写头——响应照常返回,只是没有号可报
                            return call;
                        }));
    }
}
```

通道三的档案契约与记录器（§4.3 形态 + 本 demo 增量：`recordNow` 按 §4.5 误区一教的**显式传参正道**改形——traceId/租户由 service 在链路内捕获好传进来，写档动作不再摸 `currentSpan`；按号点查/按租户圈查/定向删除三个增量方法支撑场景一/三/六）：

```java
// test/test177/obs/TraceArchive.java —— 通道三的档案契约(§4.3 完整版):
// 一次 Agent 交互一行的粗粒度审计记录,与日志/响应头/span 导出同号关联——
// record 的每个字段都有消费方:排障用 traceId,合规用 toolsCalled/finishedAt,成本看 totalMillis
package test.test177.obs;

import java.time.Instant;

/** 一次 Agent 交互的链路档案:审计与排障的最小闭环记录 */
public record TraceArchive(
        String traceId,        // ★ 关联键:与日志/响应头/span 导出同号——三通道靠它串成"同一个号"
        String tenantId,       // 来自 Baggage;多租户分租过滤/删除权圈定都按它
        String userMessage,    // 入参摘要(红线:摘要非全文,§4.4)——掩码+截断后的产物
        String toolsCalled,    // 本次触发的工具名(逗号分隔)——审计问"谁用了哪个工具"就看它
        long totalMillis,      // 端到端耗时——慢交互定位的第一线索
        Instant finishedAt) {  // 完成时刻(UTC 形态)——留存窗口判定的基准
}
```

```java
// test/test177/obs/TraceArchiveRecorder.java —— 通道三的档案记录器(§4.3 形态 + 本 demo 增量):
// recordNow 改用 §4.5 误区一教的"显式传参正道"——traceId/租户在还在链路内时由调用方捕获好传进来,
// 写档动作本身不再依赖 currentSpan(调用时机再晚也不会落成 no-trace);
// 增量方法 findByTraceId/findByTenant/eraseByTenant 支撑凭号召回、按租户导出与删除权场景
package test.test177.obs;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class TraceArchiveRecorder {

    private final List<TraceArchive> store = new CopyOnWriteArrayList<>();   // ★ 演示用内存库;生产替换 ReactiveRedisTemplate/JDBC(标注替换点)

    /**
     * 显式传参版落档(§4.5 误区一正道):traceId 与租户由 service 层在链路内捕获,
     * 本方法只在"还在链路内"的调用点被调用——所以不再读 currentSpan
     */
    public void recordNow(String traceId, String tenantId, String userMessage,
                          List<String> toolsCalled, long totalMillis) {
        store.add(new TraceArchive(traceId, tenantId, userMessage,
                String.join(",", toolsCalled), totalMillis, Instant.now()));
        if (store.size() > 1000) {   // ★ 内存防护;生产由存储层 TTL 管理(§4.4 留存红线在存储层落地)
            store.remove(0);
        }
    }

    /** 全量倒序(演示用;生产是存储层的按时间倒序查询) */
    public List<TraceArchive> findAll() {
        return store.reversed();
    }

    /** ★ 本 demo 增量:按 traceId 精确点查——工单召回/审计取证的第一入口 */
    public List<TraceArchive> findByTraceId(String traceId) {
        return store.stream().filter(a -> a.traceId().equals(traceId)).toList();
    }

    /** ★ 本 demo 增量:按租户过滤——监管抽查/删除权场景按租户圈定范围 */
    public List<TraceArchive> findByTenant(String tenantId) {
        return store.stream().filter(a -> a.tenantId().equals(tenantId)).toList();
    }

    /** ★ 本 demo 增量:按租户定向删除(删除权场景),返回删除条数 */
    public int eraseByTenant(String tenantId) {
        List<TraceArchive> hit = findByTenant(tenantId);
        store.removeAll(hit);
        return hit.size();
    }

    /** 当前档案条数(核对用) */
    public int size() {
        return store.size();
    }
}
```

六个场景共用的"问一次"执行器——注意行李（租户）的**写入点在链路内的执行点**，不在过滤器里（为什么，见块后说明）：

```java
// test/test177/service/AgentAskService.java —— 六个场景共用的"问一次"执行器:
// 三层各打一行 KV 日志(受理/工具/组装)+ 档案落库一行"回执";traceId 在链路内捕获后显式传给记录器(§4.5 误区一正道);
// 行李(租户)写入点也放在链路内——WebFlux 订阅时机约束(§4.1 同款):filter 里的 try-with-resources
// 在订阅前就出了作用域,值到不了业务层(本批实测),写入点必须挂进真正执行的这条链
package test.test177.service;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import test.test177.obs.TraceArchiveRecorder;

import java.util.List;
import java.util.function.UnaryOperator;

@Service
public class AgentAskService {

    private static final Logger log = LoggerFactory.getLogger(AgentAskService.class);

    private final Tracer tracer;
    private final TraceArchiveRecorder recorder;

    public AgentAskService(Tracer tracer, TraceArchiveRecorder recorder) {
        this.tracer = tracer;
        this.recorder = recorder;
    }

    /** 一次交互的结果:号与答复一起回给调用方(controller 决定哪些进响应体/响应头) */
    public record AskResult(String traceId, String spanId, String tenantId,
                            String answer, String archiveSummary, long totalMillis) {
    }

    /**
     * 问一次:channel 是业务渠道名(售后/运营/合规……),tenant 来自请求头(网关/鉴权解析好),
     * tool 是该场景的确定性"工具"。Mono.fromCallable 把执行推迟到订阅时——Hooks 自动传播
     * 让本方法仍在链路上下文里,关联段与 currentSpan 才非空(00 关 0.5 的前提在本 demo 同样成立)
     */
    public AskResult ask(String channel, String tenant, String userMessage,
                         String toolName, UnaryOperator<String> tool) {
        long start = System.currentTimeMillis();
        // ★ 误区一正道:traceId 在还在链路内时先捕获成局部值,后面一律用值,不再摸 currentSpan
        Span span = tracer.currentSpan();
        String traceId = span == null ? "no-trace" : span.context().traceId();
        String spanId = span == null ? "-" : span.context().spanId();

        // ★ 行李写入挂在链路内的执行点:try-with-resources 的作用域内,MDC 才带上 {tenant-id=...},
        //   日志 pattern 的 %X{tenant-id:-} 与 getBaggage 读取在这 4 行里全部成立(03 关 API,WebFlux 适配位)
        try (var baggage = tracer.createBaggageInScope("tenant-id", tenant)) {
            // 受理层日志:只记事实(channel/tool),用户原文不进日志(§4.4 隐私红线在本 demo 的第一道执行点)
            log.info("受理 channel={} tool={}", channel, toolName);
            String toolResult = tool.apply(userMessage);
            // 工具层日志:结果只落长度不落原文——工具结果也可能带业务敏感内容,红线同样适用
            log.info("工具完成 tool={} resultLen={}", toolName, toolResult.length());
            String answer = "已为你处理：" + toolResult;
            log.info("答复组装 channel={} len={}", channel, answer.length());

            long total = System.currentTimeMillis() - start;
            // 档案落库:入参只存摘要(§4.4 红线第二道执行点)——summarize 先掩码再截断
            String summary = summarize(userMessage);
            recorder.recordNow(traceId, tenant, summary, List.of(toolName), total);
            // 档案通道在日志里的"回执"行:凭这行也能在日志侧证明"这一交互落了档"
            log.info("档案落库 traceId={} tenant={} tool={} summary={}", traceId, tenant, toolName, summary);
            return new AskResult(traceId, spanId, tenant, answer, summary, total);
        }
    }

    /**
     * 摘要函数(§4.4"摘要非全文"的落地):先把 15~18 位连续数字串掩码(证件号类 PII),
     * 再把超长文本截断——日志与档案都只许过这一道门
     */
    static String summarize(String raw) {
        String masked = raw.replaceAll("\\d{15,18}", "****");
        return masked.length() > 16 ? masked.substring(0, 16) + "…" : masked;
    }
}
```

**为什么行李写入点不在过滤器里**：03 关 `TenantBaggageFilter` 的形态（filter 里 `createBaggageInScope` + try-with-resources）在 WebFlux 有一个订阅时机约束——filter 只是**组装**出 Mono，`return chain.filter(exchange)` 一返回，try-with-resources 的作用域**当场就关了**，订阅发生在其后（本批实测：filter 作用域内 `getBaggage` 能读到、MDC 也同步上了 `{tenant-id=...}`；到了业务层 `getBaggage` 返回 null）。这与 §4.1"响应头为什么挂到订阅时才读 span"是**同一个时机的写入侧版本**：组装期拿不到执行期的上下文。所以 demo 把写入点挪进 `Mono.fromCallable` 真正执行的那段——try-with-resources 包住四行日志与落档，作用域内的日志关联段、`%X{tenant-id:-}`、档案的租户字段全部成立（场景一的输出可当场复核）。

**场景一：家电售后·App 报修工单——响应头报号 + 工单回传 + 凭号召回**

**业务现场**：用户在 App 里问了一句"订单 TRIP-20261128-001 的维修进度"，第二天来投诉"你们说好的上门时间没兑现"。客服接诉的第一句话在工业系统里是固定动作：**让 App 把那次问答的 `X-Trace-Id` 随工单交上来**。**痛点**：没有号的工单，支持人员只能转述"昨晚有用户投诉"——日志里几百万行，grep 什么？**落点**：§4.1 的响应头回写把号送到 App 手上；§4.3 的档案点查让支持人员凭一个号召回"租户/摘要/工具/耗时"一整行。**设计要点**：App 端只做"读响应头、随工单提交"两个动作——**号由后端生成、App 只读不造**，两端天然同源；SSE 流式场景的响应头版见 [教程 14-TraceId全链路追踪/06-展示：SSE推送trace时间线到前端]。

先看这次报修闭环的完整旅程：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户 App
    participant BE as 售后问答后端
    participant HD as 响应头（§4.1）
    participant AR as 链路档案（§4.3）
    participant LG as 结构化日志（§4.2）
    participant SUP as 支持人员

    U->>BE: POST /trip/ask 报修进度问答
    BE->>LG: 四行 KV 日志（关联段带号）
    BE->>AR: 交互落一行档案（同号）
    BE->>HD: 过滤器回写 X-Trace-Id（同号）
    HD-->>U: App 读到号，随报修工单提交
    U->>SUP: 工单（含 traceId）转支持人员
    SUP->>AR: 凭 traceId 点查 /archive/list
    AR-->>SUP: 命中一行：租户/摘要/工具/耗时
    SUP->>LG: grep 同号召回全部日志行组
    Note over SUP,LG: 一个号串起工单、档案与日志
```

读图引导：这张图就是"记录"的完成态——一次交互在响应头、日志、档案三个出口留下**同一个号**；号从响应头流进工单，支持人员凭号先点查档案拿一行速览、再 grep 日志拿全量行组。报障入口从"工程师猜时间窗"前移到"用户报号"。

场景一的控制器（工单簿是内存表，生产替换工单库——标注替换点）：

```java
// test/test177/controller/TripDeskController.java —— 场景一(家电售后·App 报修工单):
// 用户问一次 → App 从响应头读 X-Trace-Id 随工单提交 → 支持人员凭工单里的号召回档案。
// 三步闭环演示"号怎么从 HTTP 出口流进工单系统、再流回报障现场";SSE 流式场景的响应头版见 06 关
package test.test177.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.obs.TraceArchive;
import test.test177.obs.TraceArchiveRecorder;
import test.test177.service.AgentAskService;
import test.test177.service.AgentAskService.AskResult;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

@RestController   // 端点返回 Map/record,由 Boot 的 JSON 序列化统一产出——禁手写 JSON 字符串
public class TripDeskController {

    private final AgentAskService askService;      // 六场景共用的"问一次"执行器
    private final TraceArchiveRecorder recorder;   // 档案记录器:召回端点要按号点查

    /** 工单簿:演示用内存表;生产落工单库(标注替换点)。CopyOnWriteArrayList:读多写少的工单场景够用 */
    private final List<Ticket> tickets = new CopyOnWriteArrayList<>();
    /** 工单号发生器:CS-1001 起,原子递增保证并发下不重号 */
    private final AtomicLong seq = new AtomicLong(1000);

    public TripDeskController(AgentAskService askService, TraceArchiveRecorder recorder) {
        this.askService = askService;
        this.recorder = recorder;
    }

    /** 工单:报修单号 + traceId(用户/App 回传的号) + 描述——traceId 是工单与链路记录之间的唯一纽带 */
    public record Ticket(String ticketNo, String traceId, String desc, Instant createdAt) {
    }

    /** 用户在 App 里问一次售后问题——答复照常返回,X-Trace-Id 响应头由过滤器负责写(§4.1) */
    @PostMapping("/test177/trip/ask")
    public Map<String, Object> ask(@RequestParam String orderNo,
                                   // 租户从请求头读(网关/鉴权解析好);defaultValue 兜底无头调用,
                                   // 行李的真正写入在 service 层(见 AgentAskService 的写入点说明)
                                   @RequestHeader(value = "X-Tenant-Id", defaultValue = "guest") String tenant) {
        // 用户提问由服务端从工单号组装:curl 参数保持纯 ASCII,照抄零编码坑
        String userMessage = "查询订单 " + orderNo + " 的维修进度与工程师上门时间";
        AskResult r = askService.ask("after-sale", tenant,
                userMessage, "repairProgress", msg -> "订单 " + orderNo + " 已完成换件，工程师明天 09:00-11:00 上门复检");
        Map<String, Object> body = new LinkedHashMap<>();   // 键序=JSON 出场序,预期输出可逐字对照
        body.put("answer", r.answer());
        body.put("traceId", r.traceId());   // 响应体也带一份号:App 端读响应头或响应体都能拿到(响应头是正道,这是冗余便道)
        return body;
    }

    /** App 把响应头里的 X-Trace-Id 随报修工单提交——工单从此带着链路号流转,支持人员凭号可召回 */
    @PostMapping("/test177/trip/complaint")
    public Map<String, Object> complaint(@RequestParam String traceId, @RequestParam String desc) {
        // 工单只存号不存现场(答复原文/日志都不进工单):现场靠号去日志与档案召回——单一事实源
        Ticket t = new Ticket("CS-" + seq.incrementAndGet(), traceId, desc, Instant.now());
        tickets.add(t);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ticketNo", t.ticketNo());
        body.put("traceId", t.traceId());
        body.put("message", "工单已受理，支持人员可凭 traceId 召回现场");
        return body;
    }

    /** 支持人员凭工单号召回:工单 → traceId → 档案点查——一次命中就能定位那次交互(排障闭环的验收物) */
    @GetMapping("/test177/trip/complaint/{no}")
    public Map<String, Object> recall(@PathVariable String no) {
        Map<String, Object> body = new LinkedHashMap<>();
        Ticket t = tickets.stream().filter(x -> x.ticketNo().equals(no)).findFirst().orElse(null);
        if (t == null) {
            // 工单号不存在:明确 false 而不是 404——演示环境让"没找到"也可机读
            body.put("hit", false);
            body.put("message", "工单不存在");
            return body;
        }
        // 档案点查(§4.3):用工单里存的号去档案库召回那一行。
        // 两个布尔的分工:hit=工单存在性,archiveHit=档案命中性——号在工单里但档案里没有,说明落档断了
        List<TraceArchive> hit = recorder.findByTraceId(t.traceId());
        body.put("hit", true);
        body.put("ticket", t);
        body.put("archiveHit", !hit.isEmpty());
        body.put("archive", hit.isEmpty() ? null : hit.get(0));
        return body;
    }
}
```

现在考考它：把号从响应头抓进变量，再走"提单 → 召回"两步——看到 `archiveHit:true` = 召回闭环生效；看到 `hit:false` = 工单号打错，先核对 CS-1001。

```bash
# 第 1 步：发起一次售后问答，顺手把响应头里的号抓进 TID
TID=$(curl -si -X POST "http://localhost:$PORT/test177/trip/ask?orderNo=TRIP-20261128-001" \
  -H "X-Tenant-Id: ha-app" | awk 'tolower($1)=="x-trace-id:"{gsub(/\r/,"");print $2}')
echo "$TID"

# 第 2 步：App 把号随报修工单提交
curl -s -X POST "http://localhost:$PORT/test177/trip/complaint?traceId=$TID&desc=repair-window-mismatch"

# 第 3 步：支持人员凭工单号召回
curl -s "http://localhost:$PORT/test177/trip/complaint/CS-1001"

# 第 4 步：第三通道——同一号在日志里的行组
grep "$TID" test177-run.log
```

预期输出（`$TID` 是 32 位 hex 样本值，你的实跑必然不同，以实测为准；其余逐字对照）：

```text
6b0a3bbe5814ac67304ed13e006fb4ad

{"ticketNo":"CS-1001","traceId":"6b0a3bbe5814ac67304ed13e006fb4ad","message":"工单已受理，支持人员可凭 traceId 召回现场"}

{"hit":true,"ticket":{"ticketNo":"CS-1001","traceId":"6b0a3bbe5814ac67304ed13e006fb4ad","desc":"repair-window-mismatch","createdAt":"2026-11-28T02:26:06.610642Z"},"archiveHit":true,"archive":{"traceId":"6b0a3bbe5814ac67304ed13e006fb4ad","tenantId":"ha-app","userMessage":"查询订单 TRIP-202611…","toolsCalled":"repairProgress","totalMillis":1,"finishedAt":"2026-11-28T02:26:06.586361Z"}}

10:26:06.585 t.t.service.AgentAskService     INFO [6b0a3bbe5814ac67304ed13e006fb4ad-304ed13e006fb4ad]  {tenant-id=ha-app} 受理 channel=after-sale tool=repairProgress
10:26:06.586 t.t.service.AgentAskService     INFO [6b0a3bbe5814ac67304ed13e006fb4ad-304ed13e006fb4ad]  {tenant-id=ha-app} 工具完成 tool=repairProgress resultLen=49
10:26:06.586 t.t.service.AgentAskService     INFO [6b0a3bbe5814ac67304ed13e006fb4ad-304ed13e006fb4ad]  {tenant-id=ha-app} 答复组装 channel=after-sale len=55
10:26:06.586 t.t.service.AgentAskService     INFO [6b0a3bbe5814ac67304ed13e006fb4ad-304ed13e006fb4ad]  {tenant-id=ha-app} 档案落库 traceId=6b0a3bbe5814ac67304ed13e006fb4ad tenant=ha-app tool=repairProgress summary=查询订单 TRIP-202611…
```

三处判读：① 召回 JSON 的 `archive` 一行 = §4.3 档案的成品形态，`userMessage` 是**摘要**（"查询订单 TRIP-202611…"，16 字截断）——红线在写入时就执行了；② 日志 4 行的关联段 `[6b0a...-304e...]` 前后两段与档案 `traceId` 完全同号——工单 → 档案 → 日志一条链走通；③ `finishedAt` 是 `Instant` 的 UTC 形态（Z 结尾），与控制台本地时间相差时区不是 bug。

**场景二：连锁餐饮·多门店日志字段抽取管道——KV 行是采集器的输入**

**业务现场**：连锁餐饮集团把"门店会员问答 Agent"接进日志平台（Loki/ES），十几个门店（租户）共用一套服务。运营值班要回答"门店 STORE-088 的问答里工具用得对不对"。**痛点**：自由文本日志没有稳定字段，采集器只能全文索引——按门店过滤、按工具聚合都做不了；单行里的号也抽不出来。**落点**：§4.2 的 KV pattern——每行带 `[traceId-spanId]` 关联段与 `{tenant-id=...}` 租户字段，采集器按分隔符就能抽出结构化字段。**设计要点**：本场景的验收物是**字段对照表**——日志行原文每一段对应采集器抽出的哪个字段；端点同时返回 Tracer 侧真值，机器抽取与人肉 grep 互为证据。

考考它：先要一次交互的 Tracer 侧真值，再 grep 控制台拿同一交互的日志行——两边字段对得上，管道就算通了。

```bash
# tee 一箭双雕：响应显示给读者，同时存下给下一步抽号用
curl -s -X POST "http://localhost:$PORT/test177/ops/ask?storeNo=STORE-088" -H "X-Tenant-Id: store-088" | tee /tmp/ops.json

# 用响应里的 traceId grep 日志（采集器视角：按关联段召回行组）
TID2=$(python3 -c "import json;print(json.load(open('/tmp/ops.json'))['traceId'])")
grep "$TID2" test177-run.log
```

预期输出（号是样本值，以实测为准）：

```text
{"traceId":"6b0a3bc368a754bc9c77c2030f087bf5","spanId":"9c77c2030f087bf5","tenantId":"store-088","answer":"已为你处理：门店本月积分兑换 1280 次，剩余兑换额度 43%"}

10:26:11.757 t.t.service.AgentAskService     INFO [6b0a3bc368a754bc9c77c2030f087bf5-9c77c2030f087bf5]  {tenant-id=store-088} 受理 channel=store-ops tool=pointsProgress
10:26:11.757 t.t.service.AgentAskService     INFO [6b0a3bc368a754bc9c77c2030f087bf5-9c77c2030f087bf5]  {tenant-id=store-088} 工具完成 tool=pointsProgress resultLen=26
10:26:11.757 t.t.service.AgentAskService     INFO [6b0a3bc368a754bc9c77c2030f087bf5-9c77c2030f087bf5]  {tenant-id=store-088} 答复组装 channel=store-ops len=32
10:26:11.757 t.t.service.AgentAskService     INFO [6b0a3bc368a754bc9c77c2030f087bf5-9c77c2030f087bf5]  {tenant-id=store-088} 档案落库 traceId=6b0a3bc368a754bc9c77c2030f087bf5 tenant=store-088 tool=pointsProgress summary=门店 STORE-088 的会员…
```

采集器视角的字段对照表（这就是日志平台接收端的抽取结果）：

| 日志行片段 | 抽出的字段 | 本批样本值 |
|---|---|---|
| `10:26:11.757` | timestamp | （时间样本值） |
| `t.t.service.AgentAskService` | logger | test.test177.service.AgentAskService |
| `INFO` | level | INFO |
| `[6b0a3bc3…-9c77c2030f087bf5]` | traceId 与 spanId 两个字段 | 前 32 位 / 后 16 位（§4.2 关联段格式） |
| `{tenant-id=store-088}` | tenantId | store-088（行李经 correlation 进 MDC） |
| `受理 channel=store-ops tool=pointsProgress` | 业务 KV（按空格切键值对） | channel=store-ops |

判读：`%X{tenant-id:-}` 能取到值，靠的是 yaml 里 `management.tracing.baggage.correlation.enabled=true`——行李在**作用域内**才同步进 MDC（见公共件说明的写入点纪律）；脱离作用域的这一栏就回空 `{tenant-id=}`，与启动行同形态。

场景二的控制器（完整文件）：

```java
// test/test177/controller/LogPipelineController.java —— 场景二(连锁餐饮·多门店日志字段管道):
// 一次交互打出的 KV 行,就是日志采集器(Loki/ES Filebeat)解析的输入——本端点交出采集器视角的字段视图,
// 与控制台日志行逐项对账:机器抽取与人肉 grep 互为证据,两边字段对不上就说明 pattern 被人动了
package test.test177.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.service.AgentAskService;
import test.test177.service.AgentAskService.AskResult;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class LogPipelineController {

    private final AgentAskService askService;

    public LogPipelineController(AgentAskService askService) {
        this.askService = askService;
    }

    /** 门店运营问一次;响应交出"采集器抽出来的字段"——与控制台日志行的关联段逐项对得上 */
    @PostMapping("/test177/ops/ask")
    public Map<String, Object> ask(@RequestParam String storeNo,
                                   // 租户 = 门店标识:多门店共用一套服务,日志平台按这个字段分租过滤
                                   @RequestHeader(value = "X-Tenant-Id", defaultValue = "guest") String tenant) {
        // 提问由服务端从门店号拼装:curl 参数纯 ASCII;入参过摘要门后才进档案(service 层)
        String userMessage = "门店 " + storeNo + " 的会员积分兑换进度查询";
        AskResult r = askService.ask("store-ops", tenant,
                userMessage, "pointsProgress", msg -> "门店本月积分兑换 1280 次，剩余兑换额度 43%");
        // 键序故意与日志行的阅读顺序一致(号 → 租户 → 业务):对照表逐行对账时眼睛不用来回跳
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", r.traceId());      // 关联段前半段:grep 这个号能召回本次全部日志行
        body.put("spanId", r.spanId());        // 关联段后半段:定位到请求内的当前 span
        body.put("tenantId", r.tenantId());    // KV 字段:多门店(租户)分租过滤的抽取键
        body.put("answer", r.answer());
        return body;
    }
}
```

**场景三：基金投顾·监管检查档案抽查——"谁在何时用了哪个工具"的批次证据**

**业务现场**：监管检查进场，要求投顾机构提交某租户近 90 天"每次问答用了哪个工具、耗时多少"的批次证据。**痛点**：聊天记录能翻，但"用了什么工具、什么时候"没有结构化留存，现场要一单一单截屏拼证据。**落点**：§4.3 的档案——`toolsCalled`/`totalMillis`/`finishedAt` 三个字段天生就是审计维度；§4.4 的两条红线**当场机器核对**——摘要非全文（`userMessage` 是掩码+截断后的摘要）、留存窗口（`finishedAt` 落在 90 天内）。**设计要点**：导出端点对每行做两个布尔判定，抽查批次不靠人工复核。

考考它：给同一租户问两次、另一个租户问一次，然后只导出 fund-a——看到 count=2 = 租户圈定正确；看到 fund-b 的记录混进来 = 过滤条件写错。

```bash
# fund-a 两笔（抽查对象）
curl -s -X POST "http://localhost:$PORT/test177/fund/ask?fundCode=NF-001" -H "X-Tenant-Id: fund-a"
curl -s -X POST "http://localhost:$PORT/test177/fund/ask?fundCode=NF-002" -H "X-Tenant-Id: fund-a"
# fund-b 一笔（对照组）
curl -s -X POST "http://localhost:$PORT/test177/fund/ask?fundCode=NF-001" -H "X-Tenant-Id: fund-b"
# 按租户导出抽查批次
curl -s "http://localhost:$PORT/test177/archive/export?tenant=fund-a"
```

预期输出（导出 JSON，号以实测为准；三笔问答的答复形态同场景一，略）：

```text
{"tenant":"fund-a","retentionDays":90,"count":2,"rows":[{"traceId":"6b0a3bc303d025f49dd44860f82dd6a4","userMessage":"查询基金 NF-001 的最新持…","toolsCalled":"fundPosition","totalMillis":0,"finishedAt":"2026-11-28T02:26:11.776586Z","withinRetention":true},{"traceId":"6b0a3bc33190bf0af6b25a519bdba38b","userMessage":"查询基金 NF-002 的最新持…","toolsCalled":"fundPosition","totalMillis":0,"finishedAt":"2026-11-28T02:26:11.787314Z","withinRetention":true}]}
```

判读：`count:2`（fund-b 的对照组没混进来）= 租户圈定正确；两行 `userMessage` 都是 16 字摘要 + "…"——**导出的成品就是红线的成品**，摘要门在写入时已经过了；`withinRetention:true` = 留存窗口判定。`totalMillis:0` 是内存逻辑毫秒内完成的真实值（你的实跑可能为 0 或 1，以实测为准）。

场景三的控制器（完整文件）：

```java
// test/test177/controller/FundAuditController.java —— 场景三(基金投顾·监管检查档案抽查):
// 两个端点各管一段:ask 累积档案(日常问答)、export 按租户导出抽查批次(检查进场那一刻)。
// 导出行的两个布尔/形态判定(摘要非全文、留存窗口内)把 §4.4 的红线变成机器可核对的字段——抽查不靠人工复核
package test.test177.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.obs.TraceArchive;
import test.test177.obs.TraceArchiveRecorder;
import test.test177.service.AgentAskService;

@RestController
public class FundAuditController {

    /** 留存窗口(§4.4 红线表):档案类留 90 天起——监管抽查窗口以它为准;常量提出去,窗口一改全端点同步 */
    private static final long RETENTION_DAYS = 90;

    private final AgentAskService askService;
    private final TraceArchiveRecorder recorder;   // 抽查端点的主角:按租户圈定导出范围

    public FundAuditController(AgentAskService askService, TraceArchiveRecorder recorder) {
        this.askService = askService;
        this.recorder = recorder;
    }

    /** 投顾问答一次:工具是持仓查询(演示用确定性结果);租户=投顾机构,监管按机构圈定抽查范围 */
    @PostMapping("/test177/fund/ask")
    public Map<String, Object> ask(@RequestParam String fundCode,
                                   @RequestHeader(value = "X-Tenant-Id", defaultValue = "guest") String tenant) {
        // 提问由服务端从基金代码拼装:curl 参数纯 ASCII;入参过摘要门后才进档案(service 层)
        String userMessage = "查询基金 " + fundCode + " 的最新持仓与净值";
        var r = askService.ask("fund-advice", tenant,
                userMessage, "fundPosition", msg -> fundCode + " 最新净值 1.0832，前十大持仓不变，近一年回撤 -6.2%");
        Map<String, Object> body = new LinkedHashMap<>();   // 键序=JSON 出场序,预期输出可逐字对照
        body.put("answer", r.answer());
        body.put("traceId", r.traceId());
        return body;
    }

    /**
     * 按租户导出抽查批次:每行核对"摘要非全文 + 在留存窗口内"两条红线,机器可判定。
     * 档案里的 userMessage 本来就只存摘要——导出的成品就是红线的成品,无需导出时再加工
     */
    @GetMapping("/test177/archive/export")
    public Map<String, Object> export(@RequestParam String tenant) {
        // 只圈定该机构名下的行:对照组租户的档案混进来 = 圈定条件写错(count 一眼可查)
        List<TraceArchive> rows = recorder.findByTenant(tenant);
        // 留存窗口下界 = 现在 - 90 天:finishedAt 晚于它才算"在窗口内"
        Instant windowStart = Instant.now().minus(Duration.ofDays(RETENTION_DAYS));
        // 行视图单独建 Map 而非直接回传 TraceArchive:每行要塞进 withinRetention 这个"判定字段",
        // 审计视图 = 档案字段 + 红线判定,两者合一条行记录才免得检查方二次计算
        List<Map<String, Object>> checked = new ArrayList<>();
        for (TraceArchive a : rows) {
            Map<String, Object> row = new LinkedHashMap<>();   // 键序稳定:导出文件才可逐字比对
            row.put("traceId", a.traceId());
            row.put("userMessage", a.userMessage());          // 档案里本来就只存摘要——红线在写入时就过了
            row.put("toolsCalled", a.toolsCalled());
            row.put("totalMillis", a.totalMillis());
            row.put("finishedAt", a.finishedAt().toString());  // Instant 的 UTC 形态(Z 结尾),与控制台时区无关
            row.put("withinRetention", a.finishedAt().isAfter(windowStart));
            checked.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenant", tenant);
        body.put("retentionDays", RETENTION_DAYS);   // 把窗口口径写进导出件:检查方不用回头查配置
        body.put("count", checked.size());
        body.put("rows", checked);
        return body;
    }
}
```

**场景四：民航常旅客·PII 红线——证件号不落日志、不落档案**

**业务现场**：航司常旅客门户的问答 Agent，会员常把证件号直接说进问题。个保法与等保审计的红线：**入口收得到、出口留不得**——证件号可以进服务（业务要查询），但日志与档案两个出口都不能有原文。**痛点**：随手 `log.info("收到提问：{}", message)` 一行就把证件号送进日志平台，档案再存个全文——泄露面瞬间铺满两个存储。**落点**：§4.4"档案内容 = 入参摘要非全文"的落地——**摘要门 = 先掩码再截断**，日志与档案都只许过这一道门。**设计要点**：服务端从请求参数拼出含证件号的完整问题（模拟"用户原文进站"），随后两道机器判定——档案摘要里查不到原文（`piiInArchive:false`）、控制台 grep 原文 0 命中。

场景四的控制器（完整文件）：

```java
// test/test177/controller/PrivacyDeskController.java —— 场景四(民航常旅客·PII 红线):
// 证件号可以进服务(入口不可避免),但必须止步于摘要门——日志、档案两个出口都查不到原文。
// 红线的机器判据:档案摘要里没有原文(piiInArchive=false)+ 控制台 grep 原文 0 命中
package test.test177.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.obs.TraceArchiveRecorder;
import test.test177.service.AgentAskService;
import test.test177.service.AgentAskService.AskResult;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class PrivacyDeskController {

    private final AgentAskService askService;
    private final TraceArchiveRecorder recorder;   // 红线判定要读"刚落的那行档案":写与判分属两侧,判定是独立证据

    public PrivacyDeskController(AgentAskService askService, TraceArchiveRecorder recorder) {
        this.askService = askService;
        this.recorder = recorder;
    }

    /** 会员报证件号问里程:服务端拼出含证件号的完整问题,再让摘要门把 PII 滤掉 */
    @PostMapping("/test177/privacy/ask")
    public Map<String, Object> ask(@RequestParam String idNo,
                                   // 租户 = 门户渠道:与红线判定无关,但档案仍按租户记账(审计口径统一)
                                   @RequestHeader(value = "X-Tenant-Id", defaultValue = "guest") String tenant) {
        // 提问由服务端从证件号拼装:模拟"用户原文进站"——入口挡不住,出口才要滤
        String userMessage = "我的证件号 " + idNo + " 对应的常旅客本年度里程是多少";
        AskResult r = askService.ask("flyer-desk", tenant,
                userMessage, "mileageQuery", msg -> "常旅客 KL-8823 本年度累计里程 12800，可兑两张 800 公里内航段");
        // 机器判定档案出口:刚落的档案摘要里若含证件号原文 = 红线失守(期望 false)
        boolean piiInArchive = recorder.findByTraceId(r.traceId()).stream()
                .anyMatch(a -> a.userMessage().contains(idNo));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", r.answer());
        body.put("archiveUserMessage", r.archiveSummary());   // 档案实际落下的摘要形态(掩码+截断)
        body.put("piiInArchive", piiInArchive);               // 期望 false
        body.put("traceId", r.traceId());
        return body;
        // 日志出口的判定不在这里做:受理/工具/组装日志只记事实不含原文(service 层红线)——
        // 用 grep 全文检索证件号,0 命中即通过(见场景四验证)
    }
}
```

档案点查出口（`/test177/archive/list`，本场景与场景六共用）：

```java
// test/test177/controller/ArchiveQueryController.java —— 档案查询出口(§4.3 /archive/list 形态 + 租户过滤):
// 凭 traceId 点查(工单召回/隐私核验用)、凭租户圈查(删除权核验用)——通道三的"可查"端点
package test.test177.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.obs.TraceArchive;
import test.test177.obs.TraceArchiveRecorder;

import java.util.List;

@RestController
public class ArchiveQueryController {

    private final TraceArchiveRecorder recorder;   // 查询出口只读不写:写入侧在 service 层,读写分离便于挂鉴权

    public ArchiveQueryController(TraceArchiveRecorder recorder) {
        this.recorder = recorder;
    }

    // GET /test177/archive/list?traceId=xxx 或 ?tenant=yyy(都省则全量)
    // 红线提示(06 关):这个接口能按号拉档案,给支持人员用必须挂鉴权,禁止裸奔到公网——
    // 档案含摘要与租户,未鉴权的查询接口就是数据泄露口
    @GetMapping("/test177/archive/list")
    public List<TraceArchive> list(@RequestParam(required = false) String traceId,
                                   @RequestParam(required = false) String tenant) {
        // 点查优先于圈查:凭号召回是最高频动作,参数命中顺序即优先级
        if (traceId != null && !traceId.isBlank()) {
            // 按号点查:工单召回与红线核验的第一入口
            return recorder.findByTraceId(traceId);
        }
        if (tenant != null && !tenant.isBlank()) {
            // 按租户圈查:删除权核验、抽查范围圈定
            return recorder.findByTenant(tenant);
        }
        return recorder.findAll();   // 全量倒序(demo 用;生产是存储层的分页查询,防一次拉爆)
    }
}
```

考考它：报一个（演示用假）证件号进去，然后到两个出口找它的原文——**找到 = 红线失守，找不到 = 验收通过**。

```bash
# tee 一箭双雕：响应显示给读者，同时存下给下一步抽号用（同一交互的号贯穿三个出口）
curl -s -X POST "http://localhost:$PORT/test177/privacy/ask?idNo=110101199003078912" -H "X-Tenant-Id: air-portal" | tee /tmp/privacy.json

# 档案出口：凭 traceId 点查
TID4=$(python3 -c "import json;print(json.load(open('/tmp/privacy.json'))['traceId'])")
curl -s "http://localhost:$PORT/test177/archive/list?traceId=$TID4"

# 日志出口：全文检索证件号原文
grep -c "110101199003078912" test177-run.log
```

预期输出（号是样本值，以实测为准）：

```text
{"answer":"已为你处理：常旅客 KL-8823 本年度累计里程 12800，可兑两张 800 公里内航段","archiveUserMessage":"我的证件号 **** 对应的常旅…","piiInArchive":false,"traceId":"6b0a3bc8d7d08e1e3877953f6b3a801a"}

[{"traceId":"6b0a3bc8d7d08e1e3877953f6b3a801a","tenantId":"air-portal","userMessage":"我的证件号 **** 对应的常旅…","toolsCalled":"mileageQuery","totalMillis":0,"finishedAt":"2026-11-28T02:26:16.908493Z"}]

0
```

三处判读：① `archiveUserMessage` 里证件号变成了 `****`（15~18 位连续数字串掩码）再被截断——摘要门的两步都在；② `piiInArchive:false` 是端点做的机器判定；③ `grep -c` 打出 `0` 且退出码非零（无匹配）——**这一次的"没找到"正是红线要的结果**，命令行验收里少见的一次"失败即通过"。

**场景五：高招志愿填报·开放夜值守——三通道同号核对巡检**

**业务现场**：志愿填报系统开放之夜，值班手册的固定巡检项："记录三通道没有断"——响应头、日志关联段、档案落库对同一个请求给出的号必须是**同一个**。**痛点**：三通道各自"看起来在工作"（能拿到头、有日志、有档案），但号对不上时没人发现——通道断裂最贵的不是修，是发现晚了。**落点**：本篇三通道机制的**联调巡检形态**：一次请求在四个位置取号，四号一致即巡检通过。**设计要点**：端点把服务侧与档案侧的号放进响应体并给出机器判定 `same:true`；响应头与日志由值班两条命令现场取证。

巡检动作的取号位置（四个点一张图看全）：

```mermaid
sequenceDiagram
    autonumber
    participant EX as 值班巡检（curl）
    participant BE as 志愿填报后端
    participant AR as 链路档案（§4.3）
    participant HD as 响应头（§4.1）
    participant LG as 日志关联段（§4.2）

    EX->>BE: POST /tickets/ask（开放夜巡检）
    BE->>BE: 链路内捕获 serviceTraceId
    BE->>AR: 本次交互落档（archiveTraceId）
    BE->>HD: 过滤器回写 X-Trace-Id
    BE->>LG: 四行 KV 日志关联段
    BE-->>EX: body 交出前两点的号与 same 布尔
    EX->>HD: 读响应头（第三点）
    EX->>LG: grep 关联段（第四点）
    Note over EX,LG: 四点同号 = 三通道巡检通过
```

读图引导：巡检的对象不是业务答复，而是**记录本身**——四个取号位置里，服务侧与档案侧由端点机器判定，响应头与日志关联段由值班现场取证；任何一个号对不上，说明三通道有一处断了。

场景五的控制器（完整文件）：

```java
// test/test177/controller/TicketNightController.java —— 场景五(高招志愿填报·开放夜值守):
// 三通道同号核对——服务侧、档案侧、响应头侧、日志侧四个位置取到的都是同一个 traceId,
// 值班巡检的验收物就是"四号一致"
package test.test177.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.obs.TraceArchiveRecorder;
import test.test177.service.AgentAskService;
import test.test177.service.AgentAskService.AskResult;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class TicketNightController {

    private final AgentAskService askService;
    private final TraceArchiveRecorder recorder;   // 巡检端点的第二取号点:档案侧的号从落库记录回读,不是内存旧值

    public TicketNightController(AgentAskService askService, TraceArchiveRecorder recorder) {
        this.askService = askService;
        this.recorder = recorder;
    }

    /** 考生问一次候补政策;值班巡检要核对:服务侧号 == 档案侧号 == 响应头号 == 日志关联段号 */
    @PostMapping("/test177/tickets/ask")
    public Map<String, Object> ask(@RequestParam String province,
                                   // 租户 = 值班台标识:巡检请求与考生请求可按租户区分
                                   @RequestHeader(value = "X-Tenant-Id", defaultValue = "guest") String tenant) {
        String userMessage = "查询 " + province + " 省今年平行志愿的投档与候补规则";
        AskResult r = askService.ask("gaokao-desk", tenant,
                userMessage, "policyLookup", msg -> province + " 省实行平行志愿一轮投档，征集志愿每天 18:00 公布");
        // 档案侧的号:刚刚这一交互落档后按 traceId 点查到的记录——不是内存里的旧值,是通道三的真凭据
        String archiveTraceId = recorder.findByTraceId(r.traceId()).get(0).traceId();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serviceTraceId", r.traceId());       // 服务侧:还在链路内时捕获的号
        body.put("archiveTraceId", archiveTraceId);    // 档案侧:通道三落库回读
        body.put("same", r.traceId().equals(archiveTraceId));   // 机器判定:前两点一致
        return body;
        // 响应头号:X-Trace-Id 由 §4.1 过滤器写在 HTTP 响应上,curl -si 可见
        // 日志关联段号:控制台 [traceId-spanId] 里前 32 位,grep 可见——四号合一即巡检通过
    }
}
```

考考它：一次 curl 拿四点的号——`same:true` = 前两点一致；再核对响应头与日志关联段 = 后两点。

```bash
curl -si -X POST "http://localhost:$PORT/test177/tickets/ask?province=BJ" -H "X-Tenant-Id: gaokao-desk" | head -8
grep "受理 channel=gaokao-desk" test177-run.log | tail -1
```

预期输出（号是样本值，以实测为准）：

```text
HTTP/1.1 200 OK
X-Trace-Id: 6b0a3bc8573af0305f4f314ab2facb53
Content-Type: application/json
Content-Length: 117

{"serviceTraceId":"6b0a3bc8573af0305f4f314ab2facb53","archiveTraceId":"6b0a3bc8573af0305f4f314ab2facb53","same":true}

10:26:16.944 t.t.service.AgentAskService     INFO [6b0a3bc8573af0305f4f314ab2facb53-5f4f314ab2facb53]  {tenant-id=gaokao-desk} 受理 channel=gaokao-desk tool=policyLookup
```

四点同号对照表（本批样本）：

| 取号位置 | 取法 | 样本值 |
|---|---|---|
| 服务侧 | `body.serviceTraceId` | 6b0a3bc8573af0305f4f314ab2facb53 |
| 档案侧 | `body.archiveTraceId`（落库回读） | 6b0a3bc8573af0305f4f314ab2facb53 |
| 响应头 | `curl -si` 的 `X-Trace-Id` | 6b0a3bc8573af0305f4f314ab2facb53 |
| 日志关联段 | grep 行内 `[...]` 前 32 位 | 6b0a3bc8573af0305f4f314ab2facb53 |

这张表可以直接搬进值班手册当巡检记录单：换一次实跑，四个位置填一遍，对上了签"通过"。

**场景六：社区平台·用户注销删除权——档案定向删、日志滚动过期**

**业务现场**：用户注销，行使删除权——名下问答的链路档案必须定向删除。**痛点**：只会"清账号表"，档案库里的交互记录还躺着；或者反过来"全库一起删"——把别人的证据也误伤。**落点**：§4.3 的档案按租户（这里租户=用户标识）圈定范围；§4.4 留存红线表的分工——**档案可定向删，日志按留存期（7~30 天）滚动过期**，两条留存线各自独立、互不越界。**设计要点**：删除端点返回 `erased/remaining` 计数，删除后用查询端点核验空集，并用另一租户的档案证明"只删了该删的"。

场景六的控制器（完整文件）：

```java
// test/test177/controller/CommunityDeskController.java —— 场景六(社区平台·用户注销删除权):
// 三个端点各管一段:post 累积档案(注销前的日常交互)、erase 定向删除(注销那一刻)、archiveOf 核验空集(注销之后)。
// 核心口径:档案可定向删、日志按留存期滚动过期——两条留存线各自独立,不互相越界(§4.4 留存红线表)
package test.test177.controller;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test177.obs.TraceArchive;
import test.test177.obs.TraceArchiveRecorder;
import test.test177.service.AgentAskService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class CommunityDeskController {

    private final AgentAskService askService;
    private final TraceArchiveRecorder recorder;   // 删除权场景的主角:圈查与定向删都走它

    public CommunityDeskController(AgentAskService askService, TraceArchiveRecorder recorder) {
        this.askService = askService;
        this.recorder = recorder;
    }

    /** 用户在社区问一次(租户=用户标识);同一用户多次交互会累积多条档案——注销时被一起圈走的就是这些 */
    @PostMapping("/test177/community/post")
    public Map<String, Object> post(@RequestParam String topicId,
                                    // 这里租户=用户标识:与本夹其他场景"租户=机构/门店"不同,
                                    // 删除权的圈定单位是"一个用户名下的全部档案"
                                    @RequestHeader(value = "X-Tenant-Id", defaultValue = "guest") String tenant) {
        // 提问由服务端从话题号拼装:curl 参数纯 ASCII;原文进档案前还要过摘要门(service 层)
        String userMessage = "话题 " + topicId + " 的咨询：楼道杂物堆放该找谁处理";
        var r = askService.ask("community", tenant,
                userMessage, "propertyGuide", msg -> "楼道堆物先找物业管家登记，48 小时未清移交给社区综治办");
        Map<String, Object> body = new LinkedHashMap<>();   // 键序=JSON 出场序,预期输出可逐字对照
        body.put("answer", r.answer());
        body.put("traceId", r.traceId());
        return body;
    }

    /** 注销即删除权:按用户(租户)定向删除档案;返回计数让"删了什么/还剩什么"都可机读——不靠人工翻库核对 */
    @DeleteMapping("/test177/community/erase")
    public Map<String, Object> erase(@RequestParam String tenant) {
        // eraseByTenant 只圈定该租户名下的行:定向删除的对立面是"全库一起删"——那会误伤别人的证据
        int erased = recorder.eraseByTenant(tenant);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenant", tenant);
        body.put("erased", erased);                     // 本租户被删的行数
        body.put("remaining", recorder.size());         // 全库余量(不是该租户的——该租户此刻已是 0,由核验端点证明)
        // note 是机器可读的口径声明:为什么日志不跟着删——日志是共享行流,删除权在日志侧的履行方式是到期滚动过期
        body.put("note", "档案已定向删除；日志按留存期(7~30 天)滚动过期，不做定向删");
        return body;
    }

    /** 删除后核验:该用户名下的档案查询应为空集——空集即"删除权已履行"的机器凭据,审计可以直接抓这个接口 */
    @GetMapping("/test177/community/archive")
    public List<TraceArchive> archiveOf(@RequestParam String tenant) {
        return recorder.findByTenant(tenant);
    }
}
```

考考它：两个用户各问几轮，注销其一——看到 `erased:2` 且该用户档案空集 = 删除权履行；看到另一用户档案还在 = 没有误伤。

```bash
# 用户 42 两笔、用户 77 一笔
curl -s -X POST "http://localhost:$PORT/test177/community/post?topicId=T-1001" -H "X-Tenant-Id: community-user-42" > /dev/null
curl -s -X POST "http://localhost:$PORT/test177/community/post?topicId=T-1002" -H "X-Tenant-Id: community-user-42" > /dev/null
curl -s -X POST "http://localhost:$PORT/test177/community/post?topicId=T-2001" -H "X-Tenant-Id: community-user-77"

# 注销删除：按租户定向删档案
curl -s -X DELETE "http://localhost:$PORT/test177/community/erase?tenant=community-user-42"

# 核验一：用户 42 的档案应为空集
curl -s "http://localhost:$PORT/test177/archive/list?tenant=community-user-42"

# 核验二：用户 77 的档案应原封不动
curl -s "http://localhost:$PORT/test177/archive/list?tenant=community-user-77" | head -c 220; echo
```

预期输出（号是样本值，以实测为准；`remaining` 的数值随你实跑顺序变化，以实测为准）：

```text
{"answer":"已为你处理：楼道堆物先找物业管家登记，48 小时未清移交给社区综治办","traceId":"6b0a3bce32049fa85d58c39130804424"}

{"tenant":"community-user-42","erased":2,"remaining":8,"note":"档案已定向删除；日志按留存期(7~30 天)滚动过期，不做定向删"}

[]

[{"traceId":"6b0a3bce32049fa85d58c39130804424","tenantId":"community-user-77","userMessage":"话题 T-2001 的咨询：楼道…","toolsCalled":"propertyGuide","totalMillis":1,"finishedAt":"2026-11-28T02:26:22.827091Z"}]
```

判读：`erased:2` = 只圈定到用户 42 名下的两行；核验一空集、核验二完好 = 定向删除没有误伤。注意 `note` 字段的分工：**日志不跟着定向删**——日志是共享的行流，删除权在日志侧的履行方式是"到期滚动过期"（§4.4 留存表），这也是档案与日志分成两条留存线的根本原因。

❓ **一问自查**：六个场景分别把三通道中的哪个出口当验收物？场景四的 grep 退出码为什么非零反而是"通过"？行李（租户）的写入点为什么不在过滤器里？（判据：场景一验收物 = 响应头报号 + 档案点查命中（§4.1/§4.3）；场景二 = KV 行字段抽取（§4.2）；场景三 = 档案批次导出 + 摘要与留存窗口两判定（§4.3/§4.4）；场景四 = 摘要门 + grep 0 命中（§4.4——`grep -c` 无匹配时退出码为 1、"没找到"正是红线要的结果）；场景五 = 四点同号（§4.1-§4.3 联动）；场景六 = erased 计数 + 空集核验 + 邻租户不受累（§4.4 留存分工）。行李写入点必须在链路内的执行点：WebFlux 的 filter 组装与订阅之间隔着异步缝隙，filter 里 try-with-resources 的作用域在订阅前就关掉了（本批实测：filter 作用域内 `getBaggage` 可读且 MDC 同步上值、业务层 `getBaggage` 为 null）——这是 §4.1"响应头为什么挂到订阅时才读"同一时机问题的写入侧版本，也是正文 §4.5 误区一"要在还在链路内时捕获"的行李版。）

## 4.7 本关交付与下一关

| 交付 | 验证 |
|------|------|
| X-Trace-Id 响应头 | curl -si |
| KV 结构化日志 | 控制台格式 |
| /archive/list 查询 | 按 traceId 命中 |

下一关 [教程 14-TraceId全链路追踪/05-跨服务传播：traceparent穿透WebClient]：**跨服务传播**——traceId + Baggage 如何坐上 `traceparent` 头穿过 WebClient 调用的下游服务，两服务拼接同一棵树；这是 07 关微服务架构的直接前置。

### 合上书自测

1. 自定义 `logging.pattern.console` 后必须保留哪个插槽？关联段的默认渲染器与格式是什么？只改 `logging.pattern.level` 会影响 traceId 吗？
2. `X-Trace-Id` 回写为什么用 `transformDeferred` + `deferContextual`，而不是在 filter 开头直接读 span？
3. 响应头、结构化日志、链路档案三条记录通道靠哪个字段串成"同一个号"？
4. 档案里 `userMessage` 为什么存摘要不存全文？这与哪条留存红线呼应？
5. `record()` 里读 span 拿到 `no-trace` 的可能原因是什么？两种修法分别是什么？


**实证基线**（javap / 配置元数据）：`Tracer.getBaggage(String)` 返回 `Baggage`（可 null），`BaggageView.get()` 返回 String；`management.tracing.*` 与 `management.tracing.export.zipkin.*` 键真实；本关未引入任何未实证 API。**4.2 修订实证（2026-10-24）**：Boot 4.1 的关联段由 `logging.pattern.correlation`（默认 `%correlationId`）经 `CorrelationIdFormatter.DEFAULT=traceId(32),spanId(16)` 渲染，默认 console pattern 用 `${LOG_CORRELATION_PATTERN:-}` 插入；`logging.pattern.level` 不再是挂载点（`LogbackLoggingSystem.getDefaultLogCorrelationPattern()`/`CorrelationIdFormatter` javap + `/tmp` 实跑）。

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §4.6 企业级应用场景（15 行行业速查总表 + 6 个重点场景 × test177 自包含 demo 工程〔包根 test.test177，Boot 4.1 单工程零 LLM 零桩模型——三通道全在 HTTP/日志/存储层，六个行业问答全确定性内存逻辑：①家电售后·App 报修工单——响应头报号 + 工单回传 + 凭号召回（archiveHit:true + 1 张时序图）；②连锁餐饮·多门店日志字段抽取管道——KV 行对照采集器字段视图（关联段/tenant-id KV 逐项对账）；③基金投顾·监管检查档案抽查——按租户导出批次 + 摘要红线与 90 天留存窗口两机器判定；④民航常旅客·PII 红线——摘要门（15~18 位数字掩码 + 16 字截断）两道执行点，grep 原文 0 命中（退出码 1 = 验收通过）；⑤高招志愿填报·开放夜值守——三通道四点同号核对巡检（same:true + 响应头/日志关联段现场取证 + 1 张时序图）；⑥社区平台·用户注销删除权——档案按租户定向删（erased=2/remaining=8）+ 日志滚动过期分工〕）；两次冷启动（端口 51164/51252）结构字段逐字一致、随机号各不同；原 §4.6「本关交付与下一关」顺移 §4.7（篇内零 §4.6 自引；跨篇引用面 grep 复核——项目 04/10 篇引 §4.1 ×3、README 与夹内 03 篇全篇级引用、其余 14 夹「04 关」均为无节号引用，全部零受累）；**实证沉淀**：① WebFlux 行李写入点适配——03 关 TenantBaggageFilter 形态（filter 里 try-with-resources）在本桥接组合下值到不了业务层（实测：filter 作用域内 in-scope 能读到且 MDC 同步 {tenant-id=ha-app}、业务层 getBaggage 为 null——filter 组装与订阅之间的异步缝隙，§4.1 响应头同一时机问题的写入侧），写入点挪进链路内执行点（AgentAskService 的 try-with-resources 包住四行日志与落档）后全链成立；② 铁律 0 补证：slf4j-api 2.0.17 Logger.info(String,Object...)/LoggerFactory.getLogger(Class)、micrometer-tracing 1.7.0 TraceContext.traceId()/spanId()（根 spanId=traceId 后 16 位低 64 位形态再证）、Tracer.createBaggageInScope 经 BaggageManager 接口（含 TraceContext 重载）；③ Boot 4.1 极简 pom（webflux+actuator+micrometer-tracing-bridge-brave+spring-boot-micrometer-tracing-brave）无需 autoconfigure.exclude 清单（无关自动配置不在 classpath）；全部 demo /tmp/test177 实跑取证，14 个源码块与盘上工程逐字节一致；篇尾补建变更史（本篇原无）。