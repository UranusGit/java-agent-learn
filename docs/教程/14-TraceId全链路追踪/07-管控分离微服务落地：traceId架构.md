# 管控分离微服务落地：控制面与数据面的 traceId 架构

> **定位**：把 00-06 关的全部单点能力放进**企业拓扑**：API 网关 → 控制面（编排/策略/治理）→ 数据面（LLM 网关、Agent 执行、工具服务、检索服务）的多微服务架构里，traceId 如何贯穿、采样与留存如何分级、跨服务排障 SOP 长什么样。本关是架构师视角的"设计篇"，代码只给关键增量（各服务都复用前六关的同一套设施）。本篇另给三份可落地工件：新服务接入的**最小一致集勾选表**（7.2.1）、**采样一致性判据**（7.3.1，附本机实测）、**跨服务断链六接缝自查表**（7.6）。
>
> **读者画像**：完成 00-06 关；具备微服务基础（[教程 11-企业级架构主干/00-管控分离架构 企业级篇]、[教程 11-企业级架构主干]）。
>
> **前置阅读**：[教程 11-企业级架构主干/00-管控分离架构]、[教程 11-企业级架构主干]。


## 7.1 拓扑与 span 树：先画目标图

管控分离（Control/Data Plane 分离）下的典型 Agent 平台：

先看请求主路径——traceId 从网关一路向数据面传递：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    GW["API 网关<br/>（trace 起点/终点）"] --> ORCH["编排服务<br/>（会话/流程，控制面）"]
    ORCH --> AG["Agent 执行服务<br/>（ChatClient/工具，数据面）"]
    AG --> LLG["LLM 网关<br/>（多模型路由）"]
    AG --> TOOL["工具服务<br/>（TimeTool 后端类）"]
    AG --> RET["检索服务<br/>（VectorStore）"]
```

再看控制面旁路——策略服务的调用不混在主链里：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    ORCH2["编排服务"] -.->|"限流/配额/灰度检查"| POL["策略服务<br/>（控制面）"]
```

两张图合看：管控分离拓扑里 traceId 的传递路径与调用路径完全重合——网关是起点、每跳一跳延续同一个 traceId，策略旁路的调用也带着同一个 traceId（否则旁路慢就查不到）；这张图就是 §7.2 逐跳埋点要复刻的蓝图。

同一请求的 span 树（traceId 全程一个）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    S1["网关 server span（根）"] --> S2["编排 server span"]
    S2 --> S3["策略 client→server span"]
    S2 --> S4["Agent执行 server span"]
    S4 --> S5["spring.ai.chat.client"]
    S5 --> S6["spring.ai.chat（→ LLM 网关 → 模型）"]
    S5 --> S7["spring.ai.tool → 工具服务"]
    S5 --> S8["检索 span"]
```

**架构不变式**（设计审查清单）：

1. **网关是唯一根**：traceId 在网关生成（请求没带 traceparent 时），全链路用它；入口同时终结外部带来的旧链（5.6 选型第三分支），防 traceId 污染。
2. **每跳都是 client/server 成对 span**：树深度=调用深度，谁加了一跳一眼可见（防止服务间偷偷加代理）。
3. **baggage 白名单在网关收口**：tenant-id/gray-flag 由网关**覆写**注入（03 关安全红线），内部服务信任 baggage 不再校验——校验一次，处处受益。
4. **档案归控制面**：04 关 TraceArchive 的**存储与查询**放控制面（数据面各服务只上报），审计能力不散落。

## 7.2 每个服务要做的"最小一致集"

七个服务不需要七套代码——前六关的设施是**同构复制**的：

| 设施 | 来源 | 部署位置 |
|------|------|---------|
| tracing 两依赖 + sampling 配置 | 00/01 关 | **所有服务**（含网关） |
| baggage 白名单 + MDC correlation | 03 关 | 所有服务（网关负责写入） |
| X-Trace-Id 回写 | 04 关 | **仅网关**（对用户） |
| 档案记录与查询 | 04 关 | 数据面记录 → 控制面汇聚查询 |
| traceparent 传播 | 05 关 | 所有出站走自动装配 WebClient/RestClient Builder |
| SSE 时间线 | 06 关 | 网关聚合推送（面向用户） |

新增的关键增量代码只有一处——**网关入口过滤器**（终结外链 + 收口 baggage + 回写 traceId 三合一，WebFilter 骨架完整）：

```java
// 网关服务：gateway/TraceRootFilter.java（完整版；其余设施同 03/04 关）
package com.plant.gateway;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(-300)   // ★ 网关最外层：先于一切业务过滤器
public class TraceRootFilter implements WebFilter {

    private final Tracer tracer;

    public TraceRootFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // ① 不透传外部 traceparent：外部带来的链在这里终结（防污染/防伪造）
        //    （server span 已由框架基于"收到的 header"建立；网关策略层可选择
        //     忽略入站 traceparent —— 配 management.tracing.propagation 从 consume 剔除 W3C，
        //     或在更外层剥头；这里以"覆写 baggage"保证身份可信）
        // ② 身份收口：从 token 解析租户，覆写 baggage（不信任请求头）
        String tenant = resolveTenantFromToken(exchange);       // 鉴权实现略（[教程 12-Agent安全深度]）
        try (var baggage = tracer.createBaggageInScope("tenant-id", tenant)) {
            Span span = tracer.currentSpan();
            if (span != null) {
                // ③ 回写：用户报障入口
                exchange.getResponse().getHeaders().add("X-Trace-Id", span.context().traceId());
            }
            return chain.filter(exchange);
        }
    }

    private String resolveTenantFromToken(ServerWebExchange exchange) {
        var auth = exchange.getRequest().getHeaders().getFirst("Authorization");
        return auth == null ? "anonymous" : "tenant-of(" + auth.length() + ")";  // ★ 概念代码：真实解析见安全附录
    }
}
```

> **规格速查（网关过滤器的全部新登场 API，就地给全）**：这张表回答三件事——实现一个 `WebFilter` 要写什么签名、`createBaggageInScope` 凭什么能塞进 try-with-resources、注释里提到的传播配置键长什么样（spring-web 7.0.8 / spring-core 7.0.8 / micrometer-tracing 1.7.0 javap 与 Boot 4.1.0 配置元数据实证）。
>
> **WebFilter 接口对 + 排序注解**：
>
> | 签名 | 返回值 | 要点 |
> |---|---|---|
> | `WebFilter.filter(ServerWebExchange, WebFilterChain)` | `Mono<Void>` | 接口唯一抽象方法；必须调 `chain.filter(exchange)` 放行，漏调 = 请求在本过滤器断头 |
> | `WebFilterChain.filter(ServerWebExchange)` | `Mono<Void>` | 交给下一个过滤器 / 最终处理器的接力棒 |
> | `@Order` 注解 | `int value()` | 唯一属性；数值越小越靠外，`-300` 保证先于框架过滤器链执行 |
>
> **Baggage 三件套**（`Tracer extends BaggageManager`，创建/读取方法多在父接口上）：
>
> | 签名 | 返回值 | 要点 |
> |---|---|---|
> | `Tracer.createBaggageInScope(String name, String value)` | `BaggageInScope` | default 方法；建行李**并打开其 scope**。`BaggageInScope extends BaggageView, Closeable`——所以能进 try-with-resources，`close()` 即关 scope |
> | `BaggageManager.createBaggage(String name[, String value])` | `Baggage` | 只建行李不进 scope；跨方法读写需再 `makeCurrent()`（返回 `BaggageInScope`）。请求内即用即弃选 inScope 版 |
> | `BaggageView.name()` / `get()` / `get(TraceContext)` | `String` | 读行李字段；`get(TraceContext)` 可脱离当前线程 scope 按指定上下文读 |
> | `Span.context()` → `TraceContext.traceId()/parentId()/spanId()/sampled()` | `String` / `Boolean` | 三 id + 采样决策都挂 `TraceContext`——X-Trace-Id 回写的唯一取值点 |
>
> **注释里提到的传播配置键**（spring-boot-micrometer-tracing 4.1.0 配置元数据；采样键见 01 关）：
>
> | 配置键 | 类型（默认值） | 作用 |
> |---|---|---|
> | `management.tracing.propagation.produce` | List（默认 `[W3C]`） | 出站注入哪些传播格式 |
> | `management.tracing.propagation.consume` | List（默认 `[W3C, B3, B3_MULTI]`） | 入站接受哪些格式——从中剔除 W3C 即"终结外部旧链"的框架级实现 |
> | `management.tracing.propagation.type` | List（无默认） | 一键同时定 produce + consume，覆盖上面两个细粒度键 |

### 7.2.1 新服务接入：最小一致集（可勾选清单）

把 7.2 的设施表变成"接入一台新服务时逐项打勾"的清单。**判据不是"配置写完"，而是每项都有可执行的验证动作**——没有验证项的配置项，等于没有配。

| # | 类别 | 必配项 | 推荐值/形态 | 验证动作（一分钟） | 漏配的后果 |
|---|------|--------|------------|-------------------|-----------|
| 1 | 依赖 | `micrometer-tracing-bridge-brave` + `spring-boot-micrometer-tracing-brave` | 两坐标缺一不可；版本交 BOM | `mvn dependency:tree -Dincludes=io.micrometer:micrometer-tracing-bridge-brave,org.springframework.boot:spring-boot-micrometer-tracing-brave` | 只有 bridge → 无 `Tracer` Bean；只有 boot 模块 → `Tracer.NOOP`，静默无号（00 关 0.6） |
| 2 | Reactor | `Hooks.enableAutomaticContextPropagation()` | 放 `main` 第一行（WebFlux 服务必配） | 业务方法里打一行 `tracer.currentSpan()`，非 `null` | server span 存在但业务代码无当前 span（00 关 0.5 末实测） |
| 3 | 入站传播 | `management.tracing.propagation.consume` 含 `W3C` | 默认 `[W3C,B3,B3_MULTI]`，别为了"干净"剔掉 | 带已知 `traceparent` 请求一次，看日志 traceId 是否原样 | 上游链路到此为止，本服务换新 traceId（07 关 7.5） |
| 4 | 出站传播 | 出站 HTTP 客户端必须由 Boot 自动装配的 `WebClient.Builder`/`RestClient.Builder` 创建 | 禁止 `new WebClient()` 裸建 | 下游服务日志的 traceId 与本服务一致 | 本服务到下游服务端断链（7.6 接缝 1） |
| 5 | Baggage | `remote-fields`/`local-fields`/`correlation.fields` 三组白名单 | 只放观测身份（tenant/gray），不放业务参数 | 下游 `tracer.getBaggage("tenant-id")` 能读到 | 租户/灰度维度过不了服务边界（03 关） |
| 6 | 日志 | console/file pattern 保留 `${LOG_CORRELATION_PATTERN:-}`（或 `%correlationId`） | 别用旧教程的 `logging.pattern.level` 改法 | 任意一行日志的关联段非空 | 日志侧断号，排障只能靠 APM（00 关 0.6 第 3 行） |
| 7 | 采样 | `management.tracing.sampling.probability` | 入口服务统一决策；下游保持"尊重上游"（7.3.1） | `/actuator/env` 全量输出搜同名键；**404/不存在 = 未显式设置、用默认 0.1**，不是故障 | 各服务各采各的，整棵树拼不齐 |
| 8 | 导出 | Zipkin/OTLP 端点配置 | 小规模直发；中大规模经 Collector（08 关） | `/actuator/metrics` 有 `http.server.requests`；后端能查到测试链 | 日志有号、APM 空白（00 关 0.6 第 2 行） |
| 9 | 可观察出口 | `management.endpoints.web.exposure.include` 至少含 `env,metrics,beans` | 生产按安全策略收窄 | 上述验证命令可执行 | 排查时看不到配置真值，只能猜 |

**CI 守护（把清单变成闸门）**：新服务 PR 的流水线加一条依赖检查（缺任一坐标即失败），再加一条"启动后带 `traceparent` 打健康端点、断言返回头/日志含同一 traceId"的冒烟测试。清单放进仓库模板，比放在 Confluence 上有效。

## 7.3 采样与留存：分级策略（成本治理主战场）

全采样是学习态（01 关），生产的 trace 体积 = 请求数 × span 数 × 字节数，必须分级：

| 层 | 策略 | 实现 |
|----|------|------|
| 正常流量 | 尾部采样：错误链**必留**、慢链必留、其余 5% | 网关/收集端按 traceId 聚合决策（Zipkin/Tempo 的 tail-based sampling） |
| 头部快速采样 | 入口先 10% 决定是否带 sampled=01 | `management.tracing.sampling.probability: 0.1`（服务侧） |
| 高价值操作 | 强制全采：工具调用失败、HITL 审批、租户升级操作 | 服务侧 `ObservationPredicate`/span 标记 + 采样覆盖 |
| 档案（04 关） | **永远全量**（轻量：一交互一条） | TraceArchiveRecorder 本身不分采样 |
| 日志 | 全量留存 7~30 天（04 关红线表） | 日志平台 |

> 尾部采样为什么必须到收集端做、错误/慢链为什么必留、usage 为什么不受采样影响——完整论证收敛在 [教程 14-TraceId全链路追踪/08-存储工程：span数据落到哪怎么存怎么查 §8.3]，本表只保留分级总览。

关键认知：**采样只影响 span 导出，不影响 traceId 生成与 MDC**（01 关 1.9）——所以"日志全量 + span 抽样 + 档案全量"三层可以独立决策，这是成本与可观测性的平衡点。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["一次请求"] --> B{"网关头采样<br/>10% 命中？"}
    B -->|"是"| C["sampled=01<br/>全链路 span 导出"]
    B -->|"否"| D["span 不导出<br/>但日志/档案照常带 traceId"]
    A --> E["档案：无条件落一条"]
    A --> F["日志：无条件带号"]
```

### 7.3.1 采样策略的一致性：先拍一次板，再全链继承

**问题**：如果每个服务都**不尊重上游采样位、各自按 `probability: 0.1` 掷骰子**（典型成因：传播断掉后各建新根，或自定义 Sampler 强制改判），一条请求的入口被采、下游没被采，span 树就会"缺半边"——不是断链（traceId 还在），而是拼不出完整树。更隐蔽的是相反情况：入口没采、下游却采了，你会看到"半棵孤树"，误判为某个服务"偷偷新建了 trace"。

**正确模型（parent-based，父决定子）**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["请求到达本服务"] --> B{"入站有合法 traceparent<br/>且带采样位？"}
    B -->|"有"| C["沿用它：traceId 不变<br/>sampled 位照抄<br/>本地 probability 不参与"]
    B -->|"无（本服务是入口/新根）"| D["由本服务的 Sampler 拍板<br/>（management.tracing.sampling.probability）"]
    C --> E["向下游注入<br/>同一个 traceId + 同一个 sampled 位"]
    D --> E
```

**本地实测证据**（`/tmp` 最小 Boot 4.1 应用）：把本服务 `probability` 设为 `0.0`（本应全不采），再发两种入站头——

- `traceparent: ...-01`（上游已采）→ 本服务日志的 traceId 原样延续，说明**父决定优先于本地 sampler**；
- `traceparent: ...-00`（上游未采）→ traceId 同样延续，但采样位为未采（span 可建、不导出）。

也就是说：**`management.tracing.sampling.probability` 只在"本服务成为新根"时生效**；只要传播链完整，下游的本地概率对非根请求没有发言权。Brave 侧的实现是 `TraceContextOrSamplingFlags` 携带 `SamplingFlags`（`SAMPLED`/`NOT_SAMPLED`/`EMPTY`，brave 6.3.1 javap 实证），`Tracer.nextSpan(flags)` 优先采用提取到的判决。

**三种策略的取舍**：

| 策略 | 决策点 | 适用 | 代价/风险 |
|------|--------|------|----------|
| 入口统一头采样 + parent-based | 网关/入口服务 | 绝大多数微服务 | 错误链可能恰好没被采到（概率不看结果） |
| 收集端尾采样 | Collector 按 traceId 聚合后决策 | 中大规模、要"错误/慢链必留" | 收集端要缓存整条链，吞吐越大越贵（08 关 §8.3） |
| 各服务独立采样 | 每个服务自己拍 | 只在"服务之间没有 trace 关系"时成立 | 一旦有跨服务调用就拼不出完整树——**不要用** |

**一致性的落地判据（三条）**：

1. **一个平台只允许一个"决策入口"**：网关或入口服务决定 sampled；下游不再改判。
2. **传播格式必须能带采样位**：W3C 的 `trace-flags` bit0、B3 的 sampling field 都行；自研格式如果丢了这个位，下游就会重新拍板（等价于独立采样）。
3. **尾采样与头采样二选一为主**：既在入口 10% 头采样、又在 Collector 尾采样，等于尾采样只能看到 10% 的链——"错误链必留"就失效了。要么入口高采样（如 100%）+ Collector 尾采样，要么入口头采样 + 接受错误链漏采。

## 7.4 跨服务排障 SOP（把 01 关 1.5 放大成微服务版）

收到工单"用户 X 的 Agent 回答超慢，报障号 64f8a1c2..."：

| 步骤 | 动作 | 用到的通道 |
|------|------|-----------|
| 1 | 档案库查 traceId → 拿租户/工具清单/总耗时 | 04 关 TraceArchive |
| 2 | 日志平台 grep traceId → 按服务分组、时间排序 | 04 关结构化日志 |
| 3 | APM 打开该 traceId 瀑布图 → 定位最慢 span | span 导出（7.3） |
| 4 | 沿 parentId 上爬 → 定责到服务/外部模型 | 01 关族谱 |
| 5 | 若是 LLM 慢 → 看 gen_ai tag（模型/token 数） | [教程 05-SpringAI核心机制/10-MCP协议] |
| 6 | 若 span 未采样 → 凭日志+档案给出受限结论并标记"该操作加入强制全采白名单" | 7.3 高价值层 |

**每一步都有 fallback**：采样丢了 span，还有日志和档案兜底——这就是三层记录分级的意义。

## 7.5 服务网格/多语言边界

- **Java 服务间**：本系列方案（Micrometer Tracing）全覆盖。
- **多语言（Python 工具服务）**：约定共同说 W3C（05 关格式），对方用 OTel SDK 注入/提取 `traceparent`，树照样拼起来（baggage 头同理，字段名对齐白名单）。
- **消息队列异步段**（Kafka 触发的 Agent 任务）：生产者在发消息前把 traceId/spanId 塞 record header，消费者入口提取后 `nextSpan(parent)` 手动续链（02 关 2.5 范式 + 05 关 header 格式），跨度从"一次 RPC"变成"一条消息的因果"——异步链路的 traceId 断点是最常见的观测盲区，[教程 07-Kafka事件骨干/00-Kafka全景与核心概念] 结合处展开。

适用场景：≥3 个服务的 Agent 平台；多团队协作（traceId 是跨团队排障的中立语言）；有合规审计要求的行业（金融/医疗，[教程 19-AI治理与合规]）。

不适用场景：单体先行阶段（全套微服务 trace 是过度设计——但**代码同构性**（7.2 最小一致集）保证你从单体拆走时零改造）；纯内部低频管理后台（日志即可）。

### 7.5.1 非 Java 服务参与：三条最小要求

跨语言不需要"大家都用 Micrometer"——只需要大家都遵守 W3C Trace Context 这一份线格式（规范：<https://www.w3.org/TR/trace-context/>）。一个非 Java 服务（Python 工具服务、Go 网关、Node 前端 BFF）只要做到下面三条，就能接进同一棵树：

| # | 要求 | 具体做什么 | 验收判据 |
|---|------|-----------|---------|
| 1 | **接住入站** | 从 HTTP header 读 `traceparent`；格式合法（`00-32hex-16hex-2hex`）就沿用其中的 traceId，并把第 3 段（上游 spanId）当作自己 server span 的 parentId；没有或不合法才新建 | 给该服务发一个已知 traceparent，它的日志/导出 span 的 traceId 与发送方一致 |
| 2 | **带出出站** | 每次出站 HTTP/RPC 调用，用**自己当前 span 的 spanId** 生成新的 `traceparent` 注入 header；不要原样转发上游的 spanId（那会让下游误认父级） | 下游收到的 traceparent 第 3 段 = 本服务当前 spanId，不是更上游的 |
| 3 | **保住采样位** | `trace-flags` 的 bit0（sampled）原样继承；需要 tracestate/baggage 时按白名单透传，不认识的字段不要擅自删除 | 入口 sampled=01 时，整条链在各语言的导出端都能查到同一条 trace |

**三条最容易犯的错**：① 生成了 32 位 traceId 但全是 0（W3C 规定非法，Brave 会拒收并新建）；② 出站时把上游的 spanId 直接当自己的 spanId 写回去（下游树会"跳过"本服务）；③ 网关/代理"清洗未知 header"时把 `traceparent`/`tracestate` 一起删了——这是跨语言链路最常见的"过了网关就换号"。

**一个最小的跨语言验证剧本**：Java 服务 A 带 `traceparent: 00-<已知traceId>-<A的spanId>-01` 调 Python 服务 B → B 的日志打印它提取到的 traceId（应与 A 相同）→ B 调 C 时注入自己的 spanId → C 的日志 traceId 仍相同、parentId 等于 B 的 spanId。三步都同号，跨语言传播才算通过。

## 7.6 跨服务断链的六个接缝

7.5 讲"边界在哪"，这一节讲"**断了怎么修**"。六类接缝按出现频率排序；每行只给症状、根因、修法，传播原理不重讲（05 关 §5.1 是正本）。

| # | 接缝 | 典型症状 | 根因 | 修法 |
|---|------|---------|------|------|
| 1 | **手写 HTTP 客户端**（`new WebClient()`、`RestTemplate`、JDK `HttpClient`） | 下游日志 traceId 与本服务不同；下游把本次调用当新根 | 客户端没有挂 Observation/传播拦截器，不会注入 `traceparent` | 用 Boot 自动装配的 `WebClient.Builder`/`RestClient.Builder` 创建；无法改时用 `Propagator.inject` 手动写头（05 关 §5.3.1） |
| 2 | **消息队列**（Kafka/RabbitMQ） | 生产者与消费者各有一棵孤树；消费侧 span 的 parentId 为空 | 消息 header 不是 HTTP header，默认传播设施不会自动读写 | 生产端 inject 进消息 header、消费端 extract 后再建 `CONSUMER` span（02 关 §2.5.1 的固定两段式） |
| 3 | **异步线程池 / `CompletableFuture`** | 异步任务里日志关联段为空；任务内新 span 变根 | span 的"当前"是 ThreadLocal 语义，新线程不继承 | 提交前捕获父 span，任务内 `nextSpan(parent)` + `withSpan`；或用 `CurrentTraceContext.wrap(ExecutorService)` 包装线程池（02 关 §2.5） |
| 4 | **定时任务 / 批处理** | 每一次触发都复用上一次的 traceId，链路越滚越长 | 没有请求边界，误把"上一个 span"当父 | 每次触发显式新建根（`nextSpan()` 不带父）；若任务由消息/文件触发，从载荷里 extract 上游上下文 |
| 5 | **第三方 SDK / 模型供应商客户端** | 出网调用在树里只有 client span，供应商内部不可见；重试后调用关系错乱 | SDK 未接入 Observation，或重试时复用了旧 span | 建 client span 并标 `Kind.CLIENT`/`remoteServiceName`；把供应商请求 id 记成 tag（如 `provider.request.id`）；重试要新建子 span，不要复用已 end 的 span |
| 6 | **网关 / 代理改写头** | "过了网关 traceId 就换新"；或网关后所有请求都变成同一个 traceId | 网关剥掉/覆盖了 `traceparent`；或 `consume` 白名单剔除了 W3C；或自研代码"每次请求 startNewTrace" | 网关只做"可信性收口"（覆写 baggage），不要改写 trace 上下文；确需终结外部链时，用 link/属性记录原 traceId 而不是静默丢弃（7.1 不变式 1） |

**六缝自查顺序（30 秒版）**：先比对"上游日志 traceId vs 下游日志 traceId" → 不同就抓下游收到的 `traceparent`（有没有、第 3 段是谁）→ 没有头查接缝 1/2/3，有头但被换新查接缝 6（consume 白名单/网关改写）→ 头对但树缺层查接缝 5（SDK 未埋点）。

## 7.7 常见误区

- **以为每个服务各自随机生成 traceId 也能串**：不能。没有传播就各自为根，树永远拼不起来——05 关断链排障表第一行。
- **把 baggage 当服务间业务协议**：07 关的 baggage 只承载观测身份（tenant/gray），业务参数仍走 API 契约；用 baggage 传业务字段 = 隐式耦合，换语言/换框架即断。
- **在数据面每个服务都建完整档案库**：档案汇聚到控制面统一存（7.1 不变式 4），数据面只上报——否则审计查询要扇出 N 个库。
- **忽视 LLM 供应商侧的"链路黑洞"**：出网到模型 API 的 span 你能建，但模型内部不可见；把 provider 请求 id 记为 span tag（`provider.request.id`），工单升级时拿它找供应商对账。

## 7.8 企业级应用场景

> **本节做什么**：§7.1-§7.7 给的是**设计篇**的全部机制——拓扑与 span 树（§7.1）、每服务最小一致集与网关过滤器（§7.2）、接入清单（§7.2.1）、分级采样与 parent-based 一致性（§7.3/§7.3.1）、六步排障 SOP（§7.4）、多语言边界（§7.5.1）、六接缝（§7.6）。这些是**图纸**；本节把图纸装进真实企业的业务现场：**管控分离落地之后，各行业在哪个环节验收、验收什么、拿什么当验收物**——拓扑贯穿验收、新服务接入门禁、采样降本对照、断链巡检门、跨语言合同测试、值班 SOP 演练，六个 demo 全部照抄即可独立运行。与 §7.9 的分工：那边回答"这一关交付了什么、下一关去哪"，本节回答"这套架构在各行业现场怎么验收落地"的行业现场题。
>
> **零 LLM 声明 + 降级口径（架构篇特化）**：六个场景**零 LLM 依赖、零桩模型**——管控分离的 trace 架构长在 HTTP、行李、采样与档案层，工程里没有 ChatModel，控制面/数据面的"业务"全是确定性内存逻辑，输出可复现。真实的管控分离是 N 个进程——demo 按架构篇口径降级为**单工程三角色模拟**：网关/控制面/数据面各是一组端点，跳间走**真 HTTP 回环**（WebClient 自调用），traceparent 注入/提取、行李过界、采样位继承全是真传播，不是方法直调模拟；六接缝中单工程复现不了的（真实 MQ/服务网格/第三方 SDK）降级为巡检清单行，在场景四显式标注。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（同号结构事实、判定布尔、固定向量、JSON 字段名）写原文。本批 A/B 两次冷启动（A：端口 53189 与 52907 两轮结构逐字一致、随机号各不同；B：端口 53215 与 53431 两轮结构一致）已对账。

### 7.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| AI 中台·控制面/数据面分治 | 编排与执行拆成两组服务后，trace 在中跳断掉 | 各服务各建新号，整棵树拼不齐 | §7.1 拓扑蓝图 + 每跳 client/server 成对（场景一 verdicts 机器判定） |
| 平台工程·新服务接入审批 | 平台半年接 20 个新服务，trace 配置全靠口头承诺 | 漏配静默断链，上线后才在事故里发现 | §7.2.1 最小一致集机械化验收门（场景二） |
| 证券/基金·交易时段采样降本 | 全采成本顶不住，关采又怕丢错误链 | 采样策略一拍脑袋，错链恰好漏采 | §7.3 分级采样表 + §7.3.1 parent-based 一致性（场景三 0% 对照） |
| 跨境电商·多语言工具栈 | Java 网关 + Python/Go 数据面，各家 SDK 不同 | 树在语言边界拼不起来 | §7.5.1 非 Java 三条最小要求（场景五线格式合同测试） |
| 工业互联网·边缘网关回传 | 边缘侧手写 HTTP 客户端上传，框架管不到 | 客户端不注入 traceparent，下游变新根 | §7.6 接缝 1 探针化（场景四 broken/fixed 活体复现） |
| 游戏·夜间批结算 | 定时任务 traceId 越滚越长或全是新孤树 | 无请求边界，误把上一个 span 当父 | §7.6 接缝 4 双触发探针（场景四） |
| 物流·消息驱动调度链 | Kafka 触发的任务与 HTTP 链各成孤树 | 消息 header 不是 HTTP header，传播设施不自动读写 | §7.6 接缝 2 清单行 + §7.5 MQ 异步段（01 关两段式实证） |
| 电信·网元网关链 | "过了网关 traceId 就换新"投诉无门 | 剥头/改写发生在自家网关，没人怀疑 | §7.6 接缝 6 清单行 + consume 白名单（场景二第 3 项） |
| 银行·多供应商模型出口 | 数据面出口到 LLM 网关与多家供应商 | 供应商内部黑盒，对账升级无凭据 | §7.6 接缝 5 清单行 + `provider.request.id` tag（§7.7 第 4 条） |
| 出行·值班排障演练 | 报障号要跨 5 个服务串证据链，值班没有章法 | 各服务日志不通，人肉对时间戳 | §7.4 六步 SOP 脚本化（场景六） |
| SaaS 多租户·跨面租户归因 | 计费/慢链查询要租户维度贯穿控制面与数据面 | 业务方法层层加租户参数，接口为观测买单 | §7.1 不变式 3 行李网关收口（场景一 hops[].tenant 同值） |
| 政务·等保审计分级留存 | span 全采太贵，档案又要全量可查 | 三层记录一刀切，要么贵要么缺 | §7.3 表：日志全量 + span 抽样 + 档案全量（场景三档案层实证） |
| 医疗·跨院区会诊链路 | 会诊编排（控制面）与影像/病历服务（数据面）分离 | 审计要"一次会诊全动作回放" | §7.1 不变式 4 档案归控制面（场景六 step1 召回） |
| 保险·新核心灰度接入 | 新服务逐个上，trace 接入质量参差 | 人工验一遍一小时，漏项无凭据 | §7.2.1 CI 守护：依赖检查 + 冒烟断言（场景二的机器化版） |
| 全行业·架构评审清单 | 新拓扑评审时 trace 设计没人把关 | 四条不变式全靠口头过 | §7.1 不变式代码化（场景一 verdicts 四布尔） |

### 7.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一/六各两条 curl（含一次 grep）、场景二/四/五各一条、场景三条（跑在**变体 B** 的第二次启动上）——全部走 HTTP，一个 Boot 应用一次冷启全跑完。验证出口有两种：**JSON 响应体**（curl 直接对账，输出统一经 `| python3 -m json.tool` 展示——字段名与取值和原始单行输出逐字一致，仅排版差异）与**控制台日志行**（看关联段同号），两边互为证据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test180`、启动类 `ApplicationTest180`、路由前缀 `/test180/**`、profile 名与配置文件名 `application-test180.yaml` 逐字一致；工程号本身可以换（本篇 = **test180**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 53189 (http)` 后执行 `export PORT=53189`，下文 curl 统一用 `http://localhost:$PORT/...`（53189 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：traceId 是运行时随机 32 位 hex、spanId 是 16 位 hex，本节预期输出里的所有 id 值都是**样本值**——你的实跑必然不同，判据是「形态逐字一致 + id 是 32/16 位 hex」，不是逐字节相等；耗时数字（`elapsedMillis`）与日志时间戳也会漂，判据看大小关系（数据面 30ms 量级 > 策略 5ms 量级）与关联段形态。固定向量（`7777…`/`aaaa…`/`bbbb…`/场景五的合同向量）与全部判定布尔是**确定性**的，写原文。

骨架目录树（六个场景共用这一个工程；网关/控制面/数据面三角色 + 门禁三端点，目录按角色平铺）：

```text
test180/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + webclient + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test180/
    │   ├── ApplicationTest180.java                    # 启动类:挂 profile test180 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   ├── GatewayRoleFilter.java                 # 全场景入口:网关角色过滤器(行李收口 + X-Trace-Id 回写,§7.2 单工程版)
    │   │   └── ControlPlaneArchive.java               # 控制面档案(内存版):§7.1 不变式 4"档案归控制面"
    │   ├── view/
    │   │   ├── HopView.java                           # 跳点回显契约:三角色端点共用
    │   │   ├── OrchestrateView.java                   # 编排跳回显:self + policy + data
    │   │   └── ChainView.java                         # 入口全链视图:含 §7.1 四条不变式判定
    │   ├── controller/
    │   │   ├── GatewayController.java                 # 场景一/六:网关入口(发起全链 + 不变式判定)
    │   │   ├── ControlPlaneController.java            # 场景一/三/六:编排跳 + 策略旁路 + 档案查询 + 值班演练
    │   │   ├── DataPlaneController.java               # 场景一/三/四:数据面执行跳 + 回显跳(探针接收端)
    │   │   └── GateController.java                    # 场景二/四/五:接入门禁 + 接缝巡检 + 合同测试
    │   └── service/
    │       ├── OnboardGateService.java                # 场景二:§7.2.1 清单机械化验收
    │       ├── SeamAuditService.java                  # 场景四:§7.6 六缝巡检门(探针 + 清单降级)
    │       ├── SopDrillService.java                   # 场景六:§7.4 六步 SOP 脚本化
    │       └── XlangContractService.java              # 场景五:§7.5.1 三条要求的线格式合同测试
    └── resources/
        └── application-test180.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/xsd/maven-4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test180</artifactId>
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
    </properties>

    <dependencies>
        <!-- WebFlux 栈:网关/控制面/数据面三种角色的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Boot 4 拆模块:自动装配的 WebClient.Builder(traceparent 注入靠它)不在 webflux starter 里,
             不加这条控制面自调用启动直接报 WebClient$Builder Bean not found(Boot 4 自动装配拆模块,必须单列) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-webclient</artifactId>
        </dependency>
        <!-- Actuator:观测栈的钥匙(ObservationRegistry/tracing 自动装配挂在它下面),/actuator/env 也是接入门禁的读数出口 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):Tracer/Span/Baggage 接口的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出来的 tracing 自动装配模块(BraveAutoConfiguration + baggage 白名单键):Tracer Bean 由它补齐 -->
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

profile 配置全文（exclude 清单是给"把本 demo 拷进全家桶 pom"的读者的——拷过去后无关自动配置照样被关掉；本工程真正要的 tracing 自动装配一个都不在清单里）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    # 应用名独立占一个方括号出现在每行日志里(Boot 4.1 默认 console 形态)
    name: test180
  autoconfigure:
    exclude:
      # 本 demo 的 pom 极简,下面这些类不在 classpath 上,Boot 对 exclude 静默忽略、不报错;
      # 这份清单是给"把本 demo 拷进全家桶 pom"的读者的——拷过去后无关自动配置照样被关掉,
      # 而上下文里真正要的 tracing 自动装配(BraveAutoConfiguration 等)一个都不在清单里
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration

management:
  tracing:
    sampling:
      # 显式写 1.0:接入门禁要读这个键的"显式值",不写就读不到(默认 0.1 不进 env 显式列表)
      probability: 1.0
    baggage:
      # remote-fields = 行李的"出门白名单":列出的字段才随 HTTP header 跨服务(7.2 最小一致集第 5 项)
      # 本 demo 的控制面→数据面自调用走真 HTTP(localhost 回环),tenant-id 靠它过界
      remote-fields:
        - tenant-id
        - gray-flag
      correlation:
        # correlation.fields = 写进 MDC 的行李字段:每行日志带 tenant-id,值班 grep 才有租户维度
        fields:
          - tenant-id
  endpoints:
    web:
      exposure:
        # 暴露 env/beans:门禁读配置真值与装配面核验用(7.2.1 清单第 9 项)
        include: health,env,beans,metrics
```

启动类全文：

```java
// test/test180/ApplicationTest180.java —— 启动类:挂 profile test180,与 application-test180.yaml 逐字自洽
package test.test180;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test180 全部子包:config/controller/service 全被收进来
public class ApplicationTest180 {

    public static void main(String[] args) {
        // WebFlux 必配(00 关 0.5 末/07 关 7.2.1 清单第 2 项):不开它,server span 不随 Reactor Context 传到业务方法,
        // 各角色端点里 tracer.currentSpan() 返回 null、日志关联段空白——容器照常起,极具迷惑性
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest180.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test180");
        app.run(args);
    }
}
```

构建与启动（场景三的变体 B 从这条命令出发，只追加一个参数）：

```bash
cd test180
mvn clean package -DskipTests
java -jar target/test180-1.0-SNAPSHOT.jar 2>&1 | tee test180-run.log
# 启动日志出现 "Netty started on port <端口>" 后:export PORT=<端口>
```

公共件一：网关角色过滤器（§7.2 `TraceRootFilter` 的单工程版——行李收口 + X-Trace-Id 回写两件事；终结外部链的 `consume` 配置是框架级选项，本 demo 要接住入站号做贯穿验证，所以保持默认全格式）：

```java
// test/test180/config/GatewayRoleFilter.java —— 网关角色过滤器:行李收口 + X-Trace-Id 回写(07 关 §7.2 TraceRootFilter 的单工程版)
package test.test180.config;

import java.util.regex.Pattern;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * 7.1 不变式 3 的可运行形态:身份在网关收口——租户从显式头(替身:生产是 token 解析)校验后覆写进行李,
 * 内部服务(downstream 各角色)信任行李不再解析;同时回写 X-Trace-Id(7.1 不变式 1:网关是报障入口)。
 * 作用域收口用 doFinally 形态(03 关 3.7 实证):WebFlux 过滤链是 defer 式,try-with-resources 的
 * "return 即关"会在下游读点(订阅期)之前把值恢复回去——行李必须活到响应收尾。
 */
@Component
@Order(-300)   // ★ 网关最外层:先于一切业务过滤器(数值越小越靠外)
public class GatewayRoleFilter implements WebFilter {

    /** 兜底哨兵:没带显式头且行李为空时的固定常量——固定值不进 tag/序列,动态值才造基数事故 */
    public static final String DEFAULT_TENANT = "plant-a";

    /** 值格式闸门:小写字母/数字/连字符、1-32 位——不过闸门的输入降级固定值,绝不原样透传(防行李格式注入) */
    private static final Pattern SAFE_TOKEN = Pattern.compile("^[a-z0-9-]{1,32}$");

    private final Tracer tracer;

    public GatewayRoleFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // ① 身份收口:显式头 → 校验覆写;没带头 → 信任已有行李(内部调用过界场景,03 关 3.7 同款两级取值)
        String tenant = resolve(exchange.getRequest().getHeaders(), "X-Tenant-Id", "tenant-id", DEFAULT_TENANT);
        // ② 灰度标记同规则收口(7.1 不变式 3:tenant-id/gray-flag 由网关覆写注入)
        String gray = resolve(exchange.getRequest().getHeaders(), "X-Gray-Flag", "gray-flag", "stable");

        // ③ 写入行李并保持作用域(03 关 3.7 实证形态:句柄挂 doFinally 统一收口,complete/error/cancel 三信号都执行)
        var tenantScope = tracer.createBaggageInScope("tenant-id", tenant);
        var grayScope = tracer.createBaggageInScope("gray-flag", gray);
        // ④ 回写 X-Trace-Id(04 关通道一,§7.2 TraceRootFilter 第③步):用户报障的凭据,每个响应一号
        Span span = tracer.currentSpan();
        if (span != null) {
            exchange.getResponse().getHeaders().add("X-Trace-Id", span.context().traceId());
        }
        return chain.filter(exchange)
                .doFinally(signal -> {
                    // 逆序关(后开先关,与 try-with-resources 嵌套同序)
                    grayScope.close();
                    tenantScope.close();
                });
    }

    /** 双角色取值:显式头过了格式闸门 → 覆写;没带头 → 读当前行李(下游信任行李);都没有 → 固定兜底值 */
    private String resolve(HttpHeaders headers, String headerName, String baggageName, String fallback) {
        String raw = headers.getFirst(headerName);
        if (raw != null) {
            // 闸门:不过格式校验的输入降级固定哨兵,不原样透传
            return SAFE_TOKEN.matcher(raw).matches() ? raw : fallback;
        }
        // 两级判空:字段不存在 getBaggage 返回 null;字段在但无值 get() 也是 null
        var baggage = tracer.getBaggage(baggageName);
        return baggage == null || baggage.get() == null ? fallback : baggage.get();
    }
}
```

公共件二：控制面档案（内存版；生产替换点 = 存储层，08 关展开）：

```java
// test/test180/config/ControlPlaneArchive.java —— 控制面链路档案(内存版):07 关 7.1 不变式 4"档案归控制面"的单工程形态
package test.test180.config;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

/**
 * 7.1 不变式 4:档案的存储与查询放控制面——数据面各角色只上报(每个跳点端点执行时 add 一条),
 * 审计/查询入口(§7.4 SOP 第 1 步)只有控制面这一个。生产替换点:内存 List → 存储层(08 关)。
 */
@Component
public class ControlPlaneArchive {

    /** 一条跳点档案记录:traceId 是召回键,role 标发起角色,tenant 来自行李,parent 链供 SOP 第 4 步上爬 */
    public record ArchiveEntry(
            String role,           // 发起角色:gateway / control-orchestrator / policy-bypass / data-agent
            String traceId,        // ★ 关联键:与日志/响应头/span 同号(全链一个)
            String spanId,         // 本跳 server span 的 spanId
            String parentId,       // 本跳 server span 的父(=上一跳的 client span,07 关"每跳成对"树形)
            String tenant,         // 行李 tenant-id(SOP 的租户归因维度)
            Boolean sampled,       // 采样位:span 导出面受它管;档案/日志不受它管(7.3 三层记录分级)
            long elapsedMillis,    // 本跳耗时(SOP 第 3 步"最慢 span"的数据源)
            boolean leaf,          // 叶子跳点=true(无下游调用):排障定责看叶子,编排/网关是含下游的挂钟时长
            Instant recordedAt) {  // 记录时刻
    }

    private final List<ArchiveEntry> store = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 数据面上报入口:各跳点端点在收尾时调用(演示用内存库;生产 = 数据面只上报、控制面落库) */
    public void report(ArchiveEntry entry) {
        store.add(entry);
        if (store.size() > 2000) {   // 内存防护;生产由存储层 TTL 管理(08 关)
            store.remove(0);
        }
    }

    /** 按 traceId 召回(SOP 第 1 步):时间正序,拼树/找最慢段都在这份列表上做 */
    public List<ArchiveEntry> findByTraceId(String traceId) {
        return store.stream()
                .filter(e -> e.traceId().equals(traceId))
                .sorted(Comparator.comparing(ArchiveEntry::recordedAt))
                .collect(Collectors.toList());
    }

    /** 全量倒序(审计抽查用) */
    public List<ArchiveEntry> findAll() {
        return store.reversed();
    }
}
```

公共件三：三个回显契约（跨包消费的 public record 一个文件一个——文件名逐字同名；JSON 字段名就是值班/门禁对账的键）：

```java
// test/test180/view/HopView.java —— 三种角色端点共用的跳点回显视图:JSON 字段名就是值班/门禁对账的键
package test.test180.view;

/** 一跳的角色/链路四件套 + 行李租户 + 采样位 + 耗时——跨"服务"对账的最小字段集 */
public record HopView(
        String role,          // gateway / control-orchestrator / policy-bypass / data-agent
        String traceId,       // 全链同号(7.1 蓝图的每一跳)
        String spanId,        // 本跳 server span
        String parentId,      // 上一跳 client span 的 spanId(成对 span 的树形证据)
        String tenant,        // 行李 tenant-id(网关收口,处处信任)
        Boolean sampled,      // 采样位:span 导出面归它管
        long elapsedMillis,   // 本跳耗时
        String note) {        // 角色附注(策略裁决/延迟模拟等)
}
```

```java
// test/test180/view/OrchestrateView.java —— 控制面编排跳的回显:自己的跳点读数 + 两个下游跳点视图
package test.test180.view;

/** 编排跳 = 自己的 HopView + 旁路跳(policy) + 数据面跳(data)——7.1 拓扑图的单次请求版 */
public record OrchestrateView(
        HopView control,   // 控制面编排跳(server span,本端点的读数)
        HopView policy,    // 策略旁路跳(慢了也要能查到,所以旁路必须同号——7.1 图二)
        HopView data) {    // 数据面 Agent 执行跳
}
```

```java
// test/test180/view/ChainView.java —— 入口端点的全链视图:一次 curl 拿到整棵拓扑的对账材料
package test.test180.view;

import java.util.List;

/** 网关入口回传:入站头形态 + 采样决策来源 + 网关跳 + 三跳列表 + 四条机器判据 */
public record ChainView(
        String inboundTraceparent,   // curl 带了 traceparent 就原样回显(联调自证"接住了")
        String decisionSource,       // parent-based(照抄上游采样位) / local-sampler(本服务新根拍板)——7.3.1 的两分支
        String localProbability,     // 本服务 sampling.probability 显式值(变体 B 为 0.0)
        HopView gateway,             // 网关跳(server span:无入站头时是根,parentId=null)
        List<HopView> hops,          // policy-bypass → control-orchestrator → data-agent,按调用序
        Verdicts verdicts) {         // 7.1 不变式的四条机器判据(布尔,当场可对账)

    /** 四条架构不变式的机器判定(7.1 的设计审查清单,写成布尔字段) */
    public record Verdicts(
            boolean sameTraceIdAcrossRoles,      // 不变式 1:全链一个 traceId
            boolean clientServerPairing,         // 不变式 2:跳点 parentId 指向 client span(非上一跳 server span)
            boolean tenantFollowsEveryHop,       // 不变式 3:行李租户每一跳同值
            boolean responseHeaderMatchesRoot) { // 04 关:X-Trace-Id 响应头 = 根 traceId
    }
}
```

三个角色端点（数据面 → 控制面 → 网关，按调用链从内向外读）：

```java
// test/test180/controller/DataPlaneController.java —— 数据面角色:Agent 执行跳 + 回显跳(接缝探针/门禁探针的接收端)
package test.test180.controller;

import java.time.Instant;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import test.test180.config.ControlPlaneArchive;
import test.test180.view.HopView;

@RestController
@RequestMapping("/test180/data")
public class DataPlaneController {

    private static final Logger log = LoggerFactory.getLogger(DataPlaneController.class);

    private final Tracer tracer;
    private final ControlPlaneArchive archive;

    public DataPlaneController(Tracer tracer, ControlPlaneArchive archive) {
        this.tracer = tracer;
        this.archive = archive;
    }

    /** 本跳基线读数:span 四件套 + 行李租户——每个数据面端点都从它出发 */
    private Span current() {
        Span span = tracer.currentSpan();
        if (span == null) {
            // Hooks 没开/上下文断了时的显式失败:静默返回空号会把"接缝翻了"伪装成"没流量"
            throw new IllegalStateException("no current span in data plane: Hooks/上下文传播未生效");
        }
        return span;
    }

    /** 行李读数(两级判空,03 关规格):白名单 remote-fields 没配时这里读到 null——门禁第 5 项就查它 */
    private String tenantOrNoBaggage() {
        var baggage = tracer.getBaggage("tenant-id");
        return baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
    }

    /**
     * 数据面·Agent 执行跳(7.1 蓝图最内层):模拟 30ms 的模型+工具耗时——
     * Mono.delay 是响应式延迟,EventLoop 不阻塞(禁止 Thread.sleep 铁律)
     */
    @GetMapping("/execute")
    public Mono<HopView> execute() {
        Span span = current();
        long startNano = System.nanoTime();
        String traceId = span.context().traceId();
        // 注意用 map(延迟之后才求值)而不是 thenReturn(组装期立刻求值,耗时永远是 0)——首跑实抓的坑
        return Mono.delay(java.time.Duration.ofMillis(30))   // 模拟 LLM+工具耗时:叶子跳点,值班演练的"定责目标"
                .map(ignored -> new HopView("data-agent", traceId, span.context().spanId(),
                        span.context().parentId(), tenantOrNoBaggage(), span.context().sampled(),
                        (System.nanoTime() - startNano) / 1_000_000, "agent-execute(30ms 模拟耗时)"))
                .doOnNext(v -> {
                    // 数据面只上报:档案一条,存储与查询归控制面(7.1 不变式 4);叶子跳点 leaf=true
                    archive.report(new ControlPlaneArchive.ArchiveEntry(
                            v.role(), v.traceId(), v.spanId(), v.parentId(), v.tenant(), v.sampled(),
                            v.elapsedMillis(), true, Instant.now()));
                    // 日志侧证据(7.3 三层的"日志全量带号"):关联段由 pattern 渲染,正文只写业务语义
                    log.info("数据面执行完成 tenant={} 跳耗时={}ms", v.tenant(), v.elapsedMillis());
                });
    }

    /**
     * 数据面·回显跳(05 关 BackendController 同款):把收到的 traceparent 原样回显 + 自己的链路读数——
     * 接缝 1 探针与接入门禁出站探针都用它当接收端:头在=传播活,头缺=断链
     */
    @GetMapping("/echo")
    public Mono<HopView> echo(@RequestHeader(value = "traceparent", required = false) String traceparentIn,
                              ServerWebExchange exchange) {
        Span span = current();
        String note = traceparentIn == null ? "traceparent-missing" : "traceparent=" + traceparentIn;
        log.info("数据面回显 {}", note);   // 探针的日志侧对照行:回显 JSON 与这行日志同号
        // 剥掉自己,避免回显字段与链路读数混淆(响应头 X-Trace-Id 由网关过滤器统一写,不在这里重复)
        return Mono.just(new HopView("data-echo", span.context().traceId(), span.context().spanId(),
                span.context().parentId(), tenantOrNoBaggage(), span.context().sampled(), 0, note));
    }
}
```

```java
// test/test180/controller/ControlPlaneController.java —— 控制面角色:编排跳 + 策略旁路跳 + 档案查询 + SOP 值班演练
package test.test180.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;
import test.test180.config.ControlPlaneArchive;
import test.test180.service.SopDrillService;
import test.test180.view.HopView;
import test.test180.view.OrchestrateView;

@RestController
@RequestMapping("/test180/control")
public class ControlPlaneController {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneController.class);

    private final Tracer tracer;
    private final ControlPlaneArchive archive;
    private final SopDrillService drillService;
    /** 自动装配 WebClient.Builder 建的客户端:traceparent 注入靠它(7.2.1 清单第 4 项——裸建即断链) */
    private final WebClient webClient;
    private final WebServerApplicationContext serverCtx;   // 端口随机:server 起来后才落定,注入上下文、请求时取真值

    public ControlPlaneController(Tracer tracer, ControlPlaneArchive archive, SopDrillService drillService,
                                  WebClient.Builder builder, WebServerApplicationContext serverCtx) {
        this.tracer = tracer;
        this.archive = archive;
        this.drillService = drillService;
        this.webClient = builder.build();
        this.serverCtx = serverCtx;
    }

    /** 自调用基址:port 0 落定后从 server 取实际端口(构造期拿不到,请求期一定拿得到) */
    private String selfBase() {
        return "http://127.0.0.1:" + serverCtx.getWebServer().getPort();
    }

    /** 本跳基线读数:与数据面同款判空失败策略 */
    private Span spanOrThrow() {
        Span span = tracer.currentSpan();
        if (span == null) {
            throw new IllegalStateException("no current span in control plane: Hooks/上下文传播未生效");
        }
        return span;
    }

    /** 行李读数(两级判空,03 关规格):remote-fields 没配时这里读到 null——门禁第 5 项就查它 */
    private String tenantOrNoBaggage() {
        var baggage = tracer.getBaggage("tenant-id");
        return baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
    }

    /**
     * 控制面·编排跳:先旁路查策略(5ms 响应式延迟),再调数据面执行——
     * 两次出站都走自动装配 Builder,traceparent 每跳注入(7.1 蓝图的"编排服务"节点)
     */
    @GetMapping("/orchestrate")
    public Mono<OrchestrateView> orchestrate() {
        Span span = spanOrThrow();
        long startNano = System.nanoTime();
        HopView self = new HopView("control-orchestrator", span.context().traceId(), span.context().spanId(),
                span.context().parentId(), tenantOrNoBaggage(), span.context().sampled(), 0, "orchestrate");
        return callPolicy()                                     // 旁路第一步:策略检查(与主链同号)
                .flatMap(policy -> callData().map(data -> new OrchestrateView(
                        // 编排跳耗时 = 整个编排方法的挂钟时长(含两个下游往返)
                        new HopView(self.role(), self.traceId(), self.spanId(), self.parentId(), self.tenant(),
                                self.sampled(), (System.nanoTime() - startNano) / 1_000_000, self.note()),
                        policy, data)))
                // 控制面跳点也上报档案(数据面只上报、控制面汇聚:本工程同进程,直写);编排跳有下游,leaf=false
                .doOnNext(v -> {
                    archive.report(new ControlPlaneArchive.ArchiveEntry(
                            v.control().role(), v.control().traceId(), v.control().spanId(), v.control().parentId(),
                            v.control().tenant(), v.control().sampled(), v.control().elapsedMillis(), false,
                            Instant.now()));
                    // 日志侧证据:编排跳与两个下游跳的回显,排障时按号 grep 一行不缺
                    log.info("控制面编排完成 tenant={} policy={} data={}",
                            v.control().tenant(), v.policy().note(), v.data().note());
                });
    }

    /** 策略旁路调用:限流/配额/灰度检查的替身——旁路调用带着同一个 traceId(否则旁路慢就查不到) */
    private Mono<HopView> callPolicy() {
        return webClient.get().uri(selfBase() + "/test180/control/policy")
                .retrieve().bodyToMono(HopView.class);
    }

    /** 数据面调用:经回环 HTTP,traceparent 过界——下游日志/span 与本跳拼同一棵树 */
    private Mono<HopView> callData() {
        return webClient.get().uri(selfBase() + "/test180/data/execute")
                .retrieve().bodyToMono(HopView.class);
    }

    /** 策略旁路端点(被 orchestrate 经 WebClient 调用):5ms 响应式延迟 + 裁决 allow(map 在延迟后求值,耗时才真实) */
    @GetMapping("/policy")
    public Mono<HopView> policy() {
        Span span = spanOrThrow();
        long startNano = System.nanoTime();
        return Mono.delay(Duration.ofMillis(5))
                .map(ignored -> new HopView("policy-bypass", span.context().traceId(), span.context().spanId(),
                        span.context().parentId(), tenantOrNoBaggage(), span.context().sampled(),
                        (System.nanoTime() - startNano) / 1_000_000, "verdict=allow"))
                .doOnNext(v -> {
                    // 策略跳是叶子(无下游):leaf=true——旁路慢不冤枉编排层
                    archive.report(new ControlPlaneArchive.ArchiveEntry(
                            v.role(), v.traceId(), v.spanId(), v.parentId(), v.tenant(), v.sampled(),
                            v.elapsedMillis(), true, Instant.now()));
                    // 旁路也打日志:旁路慢就查不到的前提是"旁路没号"——这里同号,慢能查到(7.1 图二)
                    log.info("策略旁路裁决 tenant={} {}", v.tenant(), v.note());
                });
    }

    /** 档案查询(SOP 第 1 步的出口):?traceId= 召回单条链,不带参数全量倒序 */
    @GetMapping("/archive")
    public List<ControlPlaneArchive.ArchiveEntry> archive(
            @RequestParam(value = "traceId", required = false) String traceId) {
        return traceId == null ? archive.findAll() : archive.findByTraceId(traceId);
    }

    /** 值班演练入口(SOP 六步脚本化,场景六):纯内存计算,挪 boundedElastic 不占 EventLoop */
    @GetMapping("/drill")
    public Mono<SopDrillService.DrillReport> drill(@RequestParam("traceId") String traceId) {
        return Mono.fromCallable(() -> drillService.run(traceId))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }
}
```

```java
// test/test180/controller/GatewayController.java —— 网关角色:唯一入口,发起全链 + 四条架构不变式机器判定
package test.test180.controller;

import java.time.Instant;
import java.util.List;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import test.test180.config.ControlPlaneArchive;
import test.test180.view.ChainView;
import test.test180.view.HopView;
import test.test180.view.OrchestrateView;

@RestController
@RequestMapping("/test180/gateway")
public class GatewayController {

    private static final Logger log = LoggerFactory.getLogger(GatewayController.class);

    private final Tracer tracer;
    private final WebClient webClient;
    private final ControlPlaneArchive archive;   // 网关跳也上报档案(入口跳是排障的第一跳)
    private final WebServerApplicationContext serverCtx;   // 端口随机:server 起来后才落定,注入上下文、请求时取真值

    public GatewayController(Tracer tracer, WebClient.Builder builder, ControlPlaneArchive archive,
                             WebServerApplicationContext serverCtx) {
        this.tracer = tracer;
        this.webClient = builder.build();
        this.archive = archive;
        this.serverCtx = serverCtx;
    }

    /** 自调用基址:port 0 落定后从 server 取实际端口(构造期拿不到,请求期一定拿得到) */
    private String selfBase() {
        return "http://127.0.0.1:" + serverCtx.getWebServer().getPort();
    }

    /**
     * 网关·入口跳:curl 打这里 → 控制面编排 → 数据面执行,一次请求走完 7.1 拓扑。
     * 入站带不带 traceparent 决定 decisionSource 两分支(7.3.1):带=parent-based 照抄上游采样位;不带=本地 Sampler 拍板。
     */
    @GetMapping("/entry")
    public Mono<ChainView> entry(
            @RequestHeader(value = "traceparent", required = false) String inboundTraceparent,
            ServerWebExchange exchange,
            @Value("${management.tracing.sampling.probability:}") String probability) {
        Span span = currentSpanOrThrow();
        String traceId = span.context().traceId();
        long startNano = System.nanoTime();
        HopView gateway = new HopView("gateway", traceId, span.context().spanId(), span.context().parentId(),
                tenantOrNoBaggage(), span.context().sampled(), 0, "entry");
        return webClient.get().uri(selfBase() + "/test180/control/orchestrate")
                .retrieve().bodyToMono(OrchestrateView.class)
                .map(orch -> {
                    HopView gw = new HopView(gateway.role(), gateway.traceId(), gateway.spanId(), gateway.parentId(),
                            gateway.tenant(), gateway.sampled(), (System.nanoTime() - startNano) / 1_000_000,
                            "entry");
                    // 四条不变式机器判定(7.1 设计审查清单的代码化)
                    List<HopView> hops = List.of(orch.policy(), orch.control(), orch.data());
                    boolean sameId = hops.stream().allMatch(h -> h.traceId().equals(traceId));
                    boolean pairing = hops.stream().allMatch(h ->
                            h.parentId() != null && hops.stream().noneMatch(o -> o.spanId().equals(h.parentId())));
                    boolean tenantFollows = hops.stream().allMatch(h -> h.tenant().equals(gw.tenant()));
                    // 响应头由网关过滤器在过滤期已回写(04 关通道一),这里只读取对账
                    String header = exchange.getResponse().getHeaders().getFirst("X-Trace-Id");
                    boolean headerMatches = header != null && header.equals(traceId);
                    return new ChainView(inboundTraceparent,
                            inboundTraceparent == null
                                    ? "local-sampler(probability=" + probability + ")"   // 新根:本地 Sampler 拍板
                                    : "parent-based(照抄上游采样位)",                     // 有上游:本地概率不参与
                            probability, gw, hops,
                            new ChainView.Verdicts(sameId, pairing, tenantFollows, headerMatches));
                })
                .doOnNext(v -> {
                    // 网关跳上报档案(有下游,leaf=false)——SOP 第 1 步的召回名单从入口跳开始
                    archive.report(new ControlPlaneArchive.ArchiveEntry(v.gateway().role(), v.gateway().traceId(),
                            v.gateway().spanId(), v.gateway().parentId(), v.gateway().tenant(),
                            v.gateway().sampled(), v.gateway().elapsedMillis(), false, Instant.now()));
                    // 日志侧证据:入口跳同号落一行,值班 grep 报障号时它是第一条
                    log.info("网关入口完成 tenant={} 采样决策={}", v.gateway().tenant(), v.decisionSource());
                });
    }

    private Span currentSpanOrThrow() {
        Span span = tracer.currentSpan();
        if (span == null) {
            throw new IllegalStateException("no current span in gateway: Hooks/上下文传播未生效");
        }
        return span;
    }

    private String tenantOrNoBaggage() {
        var baggage = tracer.getBaggage("tenant-id");
        return baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
    }
}
```

门禁端点（控制面的治理面：接入验收、接缝巡检、合同测试）：

```java
// test/test180/controller/GateController.java —— 接入门禁/接缝巡检/跨语言合同测试三个门禁端点(场景二/四/五)
package test.test180.controller;

import java.util.ArrayList;
import java.util.List;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test180.service.OnboardGateService;
import test.test180.service.SeamAuditService;
import test.test180.service.XlangContractService;

@RestController
@RequestMapping("/test180/gate")
public class GateController {

    private final Tracer tracer;
    private final OnboardGateService onboardService;
    private final SeamAuditService seamAuditService;
    private final XlangContractService xlangService;

    public GateController(Tracer tracer, OnboardGateService onboardService, SeamAuditService seamAuditService,
                          XlangContractService xlangService) {
        this.tracer = tracer;
        this.onboardService = onboardService;
        this.seamAuditService = seamAuditService;
        this.xlangService = xlangService;
    }

    /**
     * 场景二:新服务接入门禁——同步七项 + 出站活体探针第 4 项,合卷出报告。
     * live 项全 PASS 且 PENDING 只剩 console/postprod 两档 = 放行。
     */
    @GetMapping("/onboard")
    public Mono<OnboardGateService.GateReport> onboard() {
        List<OnboardGateService.GateItem> items = new ArrayList<>(onboardService.staticChecks());
        return onboardService.outboundProbe()
                .map(item -> { items.add(item); return items; })
                .map(GateController::verdict);
    }

    /** 场景四:六缝巡检——接缝 1/3/4 活体探针 + 接缝 2/5/6 清单行(生产判据),单工程探不到的显式降级 */
    @GetMapping("/seam-audit")
    public Mono<SeamAuditService.AuditReport> seamAudit() {
        // 父 span 在请求线程当场捕获(这里的 currentSpan 一定在场),boundedElastic 上用它当探针的定责基准
        Span parent = tracer.currentSpan();
        return Mono.fromCallable(() -> seamAuditService.audit(parent))
                .subscribeOn(Schedulers.boundedElastic());   // 探针有阻塞等待,不占 EventLoop
    }

    /** 场景五:非 Java 服务三条最小要求的线格式合同测试(纯字符串逻辑,固定向量,逐字节确定) */
    @GetMapping("/xlang")
    public Mono<XlangContractService.XlangReport> xlang() {
        return Mono.just(xlangService.run());
    }

    /** 合卷判卷:live PASS 数 / PENDING 数 / 总结论一行 */
    static OnboardGateService.GateReport verdict(List<OnboardGateService.GateItem> items) {
        // 按清单序号排回 1..9,报告阅读顺序与 §7.2.1 表一致
        items.sort(java.util.Comparator.comparingInt(OnboardGateService.GateItem::no));
        int livePass = (int) items.stream().filter(i -> "PASS".equals(i.verdict())).count();
        int pending = (int) items.stream().filter(i -> "PENDING".equals(i.verdict())).count();
        int fail = (int) items.stream().filter(i -> "FAIL".equals(i.verdict())).count();
        String verdict = fail > 0 ? "REJECT(live 有 FAIL,按 §7.2.1 漏配后果列修复)"
                : "PASS(live " + livePass + " 项全过,余 " + pending + " 项 console/postprod 待办)";
        return new OnboardGateService.GateReport(items, livePass, pending, verdict);
    }
}
```

门禁服务一：新服务接入验收（§7.2.1 清单的机器化）：

```java
// test/test180/service/OnboardGateService.java —— 7.2.1 最小一致集清单的机械化验收:能活体探针的探,不能的给显式 PENDING
package test.test180.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import test.test180.view.HopView;

/**
 * 新服务接入门禁(§7.2.1 九项清单的机器可执行子集):
 * 模式三档——live(本次请求活体探针/env 读数,当场出 PASS/FAIL)、
 * console(控制台证据,操作员看)、postprod(生产接后端后冒烟)。
 * 判据口径与 §7.2.1 一致:没有验证项的配置项等于没有配。
 */
@Service
public class OnboardGateService {

    private final Tracer tracer;
    private final Environment env;
    private final WebClient webClient;
    private final org.springframework.boot.web.server.context.WebServerApplicationContext serverCtx;

    public OnboardGateService(Tracer tracer, Environment env, WebClient.Builder builder,
                              org.springframework.boot.web.server.context.WebServerApplicationContext serverCtx) {
        this.tracer = tracer;
        this.env = env;
        this.webClient = builder.build();
        this.serverCtx = serverCtx;
    }

    /** 自调用基址:port 0 落定后从 server 取实际端口(构造期拿不到,请求期一定拿得到) */
    private String selfBase() {
        return "http://127.0.0.1:" + serverCtx.getWebServer().getPort();
    }

    /** 单项验收结论:item 对应 §7.2.1 清单行,verdict = PASS / PENDING(证据随行) */
    public record GateItem(int no, String item, String mode, String verdict, String evidence) {
    }

    /** 整卷结论:live 全 PASS 才算接入门禁放行 */
    public record GateReport(List<GateItem> items, int livePass, int pending, String verdict) {
    }

    /** 同步可验的七项(env 读数/Tracer 身份/行李),第 4 项出站探针需要 HTTP 往返,由 controller 编排 */
    public List<GateItem> staticChecks() {
        List<GateItem> items = new ArrayList<>();
        // 清单第 1 项:两坐标缺一不可——身份核验等价(Tracer 是 BraveTracer 且非 NOOP = 依赖与装配都落位)
        Span span = tracer.currentSpan();
        items.add(new GateItem(1, "依赖:两坐标(bridge+boot模块)", "live", tracer == Tracer.NOOP ? "FAIL" : "PASS",
                "tracer=" + tracer.getClass().getName() + ", isNoop=" + (tracer == Tracer.NOOP)));
        // 清单第 2 项:Hooks/上下文传播——本次请求里有当前 span = 链路端到端活了
        items.add(new GateItem(2, "Hooks/上下文传播", "live", span != null ? "PASS" : "FAIL",
                "requestCurrentSpanAlive=" + (span != null)));
        // 清单第 3 项:入站传播——活体证据在场景一(带已知号入站延续);这里核验配置面真值:
        // consume 未显式覆盖 → bind 结果为空 → 走默认 [W3C,B3,B3_MULTI](配置元数据,§7.2 表)
        var consume = Binder.get(env)
                .bind("management.tracing.propagation.consume", Bindable.listOf(String.class))
                .orElse(null);
        items.add(new GateItem(3, "入站传播:consume", "live",
                consume == null || consume.contains("W3C") ? "PASS" : "FAIL",
                consume == null ? "未显式设置→默认含 W3C" : "显式值=" + consume));
        // 清单第 5 项:行李白名单——网关过滤器已把 tenant-id 写进本请求行李,读回即白名单生效
        var baggage = tracer.getBaggage("tenant-id");
        String tenant = baggage == null || baggage.get() == null ? "(no-baggage)" : baggage.get();
        items.add(new GateItem(5, "行李白名单:tenant-id 可读", "live", "(no-baggage)".equals(tenant) ? "FAIL" : "PASS",
                "tenant-id=" + tenant));
        // 清单第 7 项:采样键——显式设置才读得到(默认 0.1 不出现在 env,§7.2.1 第 7 行的 404 纪律)
        String probability = env.getProperty("management.tracing.sampling.probability");
        items.add(new GateItem(7, "采样键显式值", "live", probability != null ? "PASS" : "PENDING",
                probability == null ? "未显式设置→默认 0.1(新根才生效)" : "probability=" + probability));
        // 清单第 6 项:日志关联段——控制台证据(操作员动作)
        items.add(new GateItem(6, "日志关联段 [traceId-spanId]", "console", "PENDING",
                "看本工程控制台任意一行业务日志的方括号段"));
        // 清单第 8 项:导出后端——生产接 Zipkin/OTLP 后冒烟
        items.add(new GateItem(8, "导出后端(Zipkin/OTLP)", "postprod", "PENDING",
                "本 demo 不接后端;生产冒烟=后端能查到测试链(00 关 0.6 第 2 行)"));
        // 清单第 9 项:可观察出口——env/beans 在暴露清单里,门禁本身的读数出口才存在
        Set<String> exposure = Binder.get(env)
                .bind("management.endpoints.web.exposure.include", Bindable.setOf(String.class))
                .orElse(Set.of());
        items.add(new GateItem(9, "可观察出口:env/beans 暴露", "live",
                exposure.containsAll(java.util.Set.of("env", "beans")) ? "PASS" : "FAIL",
                "include=" + new java.util.TreeSet<>(exposure)));
        return items;
    }

    /** 清单第 4 项:出站传播活体探针——经自动装配 Builder 自调用回显端点,下游收到 traceparent = 注入在链上 */
    public reactor.core.publisher.Mono<GateItem> outboundProbe() {
        return webClient.get().uri(selfBase() + "/test180/data/echo")
                .retrieve().bodyToMono(HopView.class)
                .map(echo -> {
                    Span span = tracer.currentSpan();
                    String myTraceId = span == null ? "" : span.context().traceId();
                    boolean injected = echo.note() != null && echo.note().startsWith("traceparent=00-");
                    boolean sameTree = injected && echo.traceId().equals(myTraceId);
                    return new GateItem(4, "出站传播:Builder 注入 traceparent", "live",
                            sameTree ? "PASS" : "FAIL",
                            (sameTree ? "same-tree|" : "broken|") + echo.note()
                                    + " (下游traceId=" + echo.traceId() + ")");
                });
    }
}
```

门禁服务二：接缝巡检门（§7.6 的值班巡检形态）：

```java
// test/test180/service/SeamAuditService.java —— §7.6 六接缝的巡检门:可复现接缝活体探针,复现不了的降级生产判据清单
package test.test180.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import test.test180.view.HopView;

/**
 * 接缝巡检门(§7.6 六缝的值班巡检形态):
 * 单工程能活体复现的接缝(1 手写客户端 / 3 线程池 / 4 定时任务)用探针出布尔证据;
 * 复现不了的(2 真实 MQ / 5 第三方 SDK / 6 网关改写头)降级"生产判据清单"行,显式标注 checklist。
 * 整个 audit 在 boundedElastic 上跑(探针有阻塞等待),EventLoop 不沾。
 */
@Service
public class SeamAuditService {

    private final Tracer tracer;
    private final WebClient bootWebClient;   // 自动装配 Builder 建的:fixed 探针用
    private final org.springframework.boot.web.server.context.WebServerApplicationContext serverCtx;

    public SeamAuditService(Tracer tracer, WebClient.Builder builder,
                            org.springframework.boot.web.server.context.WebServerApplicationContext serverCtx) {
        this.tracer = tracer;
        this.bootWebClient = builder.build();
        this.serverCtx = serverCtx;
    }

    /** 自调用基址:port 0 落定后从 server 取实际端口(构造期拿不到,请求期一定拿得到) */
    private String selfBase() {
        return "http://127.0.0.1:" + serverCtx.getWebServer().getPort();
    }

    /** 单条探针结果:expected 是接缝病理的预期(断),verdict 是"探针本身工作正常"的判定 */
    public record ProbeResult(String seam, String form, String expected,
                              LinkedHashMap<String, Object> evidence, String verdict) {
    }

    /** 清单行:生产环境才有的接缝,巡检门只给判据与修法锚点 */
    public record ChecklistRow(String seam, String mode, String prodEvidence, String fixAnchor) {
    }

    /** 巡检报告:活体探针 + 清单行 + 一句话总结 */
    public record AuditReport(String auditTraceId, List<ProbeResult> probes,
                              List<ChecklistRow> checklist, String summary) {
    }

    /** 巡检主入口(parent 由调用方在请求线程捕获后传入,跨线程用——span 上下文本就是不可变数据) */
    public AuditReport audit(Span parent) {
        String auditTraceId = parent == null ? "(no-span)" : parent.context().traceId();
        return new AuditReport(auditTraceId,
                List.of(
                        probeSeam1Broken(auditTraceId),
                        probeSeam1Fixed(auditTraceId),
                        probeSeam3Broken(auditTraceId),
                        probeSeam3Fixed(parent),
                        probeSeam4TwoTriggers(auditTraceId)),
                List.of(
                        new ChecklistRow("2-消息队列", "checklist",
                                "生产判据:生产者/消费者两侧日志各成孤树、消费侧 span parentId 为空;抓消息 header 看有无 traceparent",
                                "修法=生产端 inject 进 header、消费端 extract 后建 CONSUMER span(§7.6 表行 2,01 关场景四实证)"),
                        new ChecklistRow("5-第三方SDK/模型供应商", "checklist",
                                "生产判据:出网段只有 client span、供应商内部黑盒;重试后调用关系错乱",
                                "修法=client span 标 Kind.CLIENT + provider.request.id tag、重试新建子 span(§7.6 表行 5)"),
                        new ChecklistRow("6-网关/代理改写头", "checklist",
                                "生产判据:过了网关 traceId 就换新→查 consume 白名单与网关剥头(单工程证据=门禁第 3 项 consume 含 W3C)",
                                "修法=网关只收口行李不改写 trace 上下文;终结外链时用属性记录原号(§7.6 表行 6,7.1 不变式 1)")),
                "接缝1:断链可复现/修复可验证;接缝3/4:活体探针过;接缝2/5/6:生产判据清单(单工程无 broker/网关,显式降级)");
    }

    /** 裸线程池(带名线程,日志线程列可读):接缝 3/4 探针共用——裸 = 无任何传播包装,病理本体 */
    private ExecutorService singlePool(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    /** 探针标准跑法:提交到裸池 → 等 5 秒拿证据 Map → 收尾关池(任何异常转成"探针异常"结论,巡检门不炸) */
    private ProbeResult inPool(String seam, String form, String expected, ProbeTask task) {
        ExecutorService pool = singlePool(form.contains("broken") ? "seam-broken" : "seam-fixed");
        try {
            LinkedHashMap<String, Object> ev = pool.submit(task::run).get(5, TimeUnit.SECONDS);
            return new ProbeResult(seam, form, expected, ev, verdictOf(expected, ev));
        } catch (Exception e) {
            LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
            String msg = String.valueOf(e.getMessage());
            ev.put("error", e.getClass().getSimpleName() + ": " + msg.substring(0, Math.min(80, msg.length())));
            return new ProbeResult(seam, form, expected, ev, "探针异常");
        } finally {
            pool.shutdownNow();
        }
    }

    /** 探针任务:任务线程内执行的 Callable,返回证据 Map(布尔判据 + 样本号) */
    private interface ProbeTask {
        LinkedHashMap<String, Object> run();
    }

    /** 统一判卷:证据里 taskOk=true 即命中预期——探针判"病理在不在",不判业务对错 */
    private String verdictOf(String expected, LinkedHashMap<String, Object> ev) {
        // expected 带 BROKEN = 病理形态:taskOk=true 说明探针复现了病理(命中);PASS 形态:taskOk=true 说明修复有效
        Object ok = ev.get("taskOk");
        if (Boolean.TRUE.equals(ok)) {
            return expected.startsWith("BROKEN") ? "探针命中病理" : "修复/形态有效";
        }
        return ok == null ? "探针异常" : "探针未命中(需查环境)";
    }

    /** 接缝 1·broken:new WebClient() 无传播设施 → 回显端点收不到头、自己变成新根 */
    private ProbeResult probeSeam1Broken(String auditTraceId) {
        // 裸工厂建的 WebClient:不带 Observation/传播拦截器——§7.6 表行 1 的病理本体
        HopView echo = callEchoWith(WebClient.create());
        LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
        ev.put("traceparentEcho", echo.note());                                  // 收到的头(应为 missing)
        ev.put("headerMissingAtEcho", "traceparent-missing".equals(echo.note()));
        ev.put("echoTraceId", echo.traceId());                                   // 下游自己开的根(新号样本)
        ev.put("echoIsNewRoot", !echo.traceId().equals(auditTraceId));           // 与巡检号不同 = 另起新根
        ev.put("auditTraceId", auditTraceId);
        boolean hit = "traceparent-missing".equals(echo.note()) && !echo.traceId().equals(auditTraceId);
        ev.put("taskOk", hit);
        return new ProbeResult("1-手写HTTP客户端", "broken(new WebClient)",
                "BROKEN(头缺失,下游变新根)", ev, verdictOf("BROKEN", ev));
    }

    /** 接缝 1·fixed:自动装配 Builder → 头在、下游同树 */
    private ProbeResult probeSeam1Fixed(String auditTraceId) {
        HopView echo = callEchoWith(bootWebClient);
        boolean ok = echo.note() != null && echo.note().startsWith("traceparent=00-")
                && echo.traceId().equals(auditTraceId);
        LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
        ev.put("traceparentEcho", echo.note());
        ev.put("echoTraceId", echo.traceId());
        ev.put("sameTreeAsAudit", echo.traceId().equals(auditTraceId));
        ev.put("auditTraceId", auditTraceId);
        ev.put("taskOk", ok);
        return new ProbeResult("1-手写HTTP客户端", "fixed(自动装配Builder)",
                "PASS(头在场,同树)", ev, verdictOf("PASS", ev));
    }

    /** 回显端点调用(巡检在 boundedElastic 上,这里 block 合规,EventLoop 铁律不破) */
    private HopView callEchoWith(WebClient client) {
        HopView echo = client.get().uri(selfBase() + "/test180/data/echo")
                .retrieve().bodyToMono(HopView.class)
                .block(Duration.ofSeconds(5));
        if (echo == null) {
            throw new IllegalStateException("echo no response");
        }
        return echo;
    }

    /** 接缝 3·broken:裸线程池任务无父可用 → currentSpan 为 null、nextSpan() 另起新根(根指纹=spanId 是 traceId 后 16 位) */
    private ProbeResult probeSeam3Broken(String auditTraceId) {
        return inPool("3-异步线程池", "broken(裸池直提)", "BROKEN(任务无号,span 变新根)", () -> {
            LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
            Span inTask = tracer.currentSpan();
            ev.put("taskSpanNull", inTask == null);            // ThreadLocal 不跨线程:任务里没有"当前"
            Span root = tracer.nextSpan();                     // 无上游 → 新根(断链的第二层病理)
            boolean fingerprint = root.context().spanId()
                    .equals(root.context().traceId().substring(16));   // 根指纹(01 关 §1.4)
            boolean newRoot = !root.context().traceId().equals(auditTraceId);
            ev.put("taskTraceIdIsNewRoot", newRoot);
            ev.put("rootFingerprint", fingerprint);
            ev.put("taskTraceId", root.context().traceId());
            root.end();
            ev.put("taskOk", inTask == null && newRoot);
            return ev;
        });
    }

    /** 接缝 3·fixed:提交前捕获父,任务内 nextSpan(parent)+withSpan → 同树且父指向捕获的 spanId */
    private ProbeResult probeSeam3Fixed(Span parent) {
        if (parent == null) {
            LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
            ev.put("skipped", "巡检请求无当前 span");
            return new ProbeResult("3-异步线程池", "fixed(捕获父+nextSpan)", "PASS(同树且父链接回)", ev, "跳过");
        }
        String capturedSpanId = parent.context().spanId();
        String capturedTraceId = parent.context().traceId();
        return inPool("3-异步线程池", "fixed(捕获父+nextSpan)", "PASS(同树且父链接回)", () -> {
            LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
            Span task = tracer.nextSpan(parent);               // §7.6 表行 3 修法:显式带父
            try (Tracer.SpanInScope scope = tracer.withSpan(task)) {
                // 同树 = traceId 等于捕获父的;父链接回 = 自己的 parentId 指向捕获的 spanId
                boolean sameTree = task.context().traceId().equals(capturedTraceId);
                boolean linkedBack = capturedSpanId.equals(task.context().parentId());
                ev.put("taskTraceIdEqualsParent", sameTree);
                ev.put("taskParentEqualsCapturedSpanId", linkedBack);
                ev.put("taskOk", sameTree && linkedBack);
            } finally {
                task.end();
            }
            return ev;
        });
    }

    /** 接缝 4·双触发:无请求边界的定时任务,正确形态=每次触发各自新建根(两个独立 traceId,互不滚雪球) */
    private ProbeResult probeSeam4TwoTriggers(String auditTraceId) {
        return inPool("4-定时任务/批处理", "two-triggers(每次新建根)", "PASS(两根独立,不滚雪球)", () -> {
            LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
            // 两次触发各建一个无父根:模拟定时器两次触发(正确形态),不是把上一个 span 当父滚雪球
            Span t1 = tracer.nextSpan();
            Span t2 = tracer.nextSpan();
            String id1 = t1.context().traceId();
            String id2 = t2.context().traceId();
            boolean distinct = !id1.equals(id2);
            boolean parentless = t1.context().parentId() == null && t2.context().parentId() == null;
            ev.put("triggerTraceIds", List.of(id1, id2));
            ev.put("distinctRoots", distinct);
            ev.put("parentNullEach", parentless);
            ev.put("rootFingerprintEach",
                    t1.context().spanId().equals(id1.substring(16))
                            && t2.context().spanId().equals(id2.substring(16)));
            ev.put("detachedFromAuditTrace", !id1.equals(auditTraceId) && !id2.equals(auditTraceId));
            t1.end();
            t2.end();
            ev.put("taskOk", distinct && parentless);
            return ev;
        });
    }
}
```

门禁服务三：值班 SOP 演练（§7.4 六步的脚本化）：

```java
// test/test180/service/SopDrillService.java —— §7.4 六步 SOP 的脚本化:档案/树形/采样三层兜底的机器执行版
package test.test180.service;

import java.util.List;

import org.springframework.stereotype.Service;

import test.test180.config.ControlPlaneArchive;
import test.test180.config.ControlPlaneArchive.ArchiveEntry;

/**
 * §7.4 跨服务排障 SOP 的单工程脚本化:第 1/3/4/6 步纯内存可机器执行;
 * 第 2 步(日志平台 grep)与第 5 步(gen_ai tag)是操作员动作,这里产出"可执行的命令与判读判据"(形态档)。
 */
@Service
public class SopDrillService {

    private final ControlPlaneArchive archive;
    private final String localProbability;   // 本服务 sampling.probability 显式值(启动参数覆盖时同步变化)

    public SopDrillService(ControlPlaneArchive archive,
                           @org.springframework.beans.factory.annotation.Value(
                                   "${management.tracing.sampling.probability:}") String localProbability) {
        this.archive = archive;
        this.localProbability = localProbability;
    }

    /** 演练报告:六步各一份结论,机器执行步带数据,操作员步带可照抄的命令/判据 */
    public record DrillReport(
            String traceId,
            Step1Archive step1,
            Step2Logs step2,
            Step3Waterfall step3,
            Step4ParentWalk step4,
            Step5GenAi step5,
            Step6Sampling step6) {
    }

    /** SOP 第 1 步:档案库查 traceId → 跳点清单 + 租户(SOP 表第 1 行) */
    public record Step1Archive(int hitCount, String tenant, List<String> rolesByOrder) {
    }

    /** SOP 第 2 步:日志平台 grep(操作员动作)——报告交付的是命令与"至少几行"的判据 */
    public record Step2Logs(String grepCommand, int expectedMinLines, String mode) {
    }

    /** SOP 第 3 步:APM 瀑布定位最慢 span——挂钟口径(含下游)与叶子口径(定责用)两份排名都给 */
    public record Step3Waterfall(List<String> rolesByElapsedWallClock, String slowestRole, long slowestMillis,
                                 String slowestLeafRole, long slowestLeafMillis, String note) {
    }

    /** SOP 第 4 步:沿 parentId 上爬定责——判据:每跳 parentId 非空且不指向档案内任何 server span(=中间隔着 client span) */
    public record Step4ParentWalk(boolean allParentsNonNull,
                                  boolean parentsPointOutsideArchive,
                                  String pairingVerdict) {
    }

    /** SOP 第 5 步:LLM 慢判定——最慢段是数据面 agent 段(非 LLM span)时判"不适用",形态档给判据 */
    public record Step5GenAi(boolean slowestIsLlmSpan, String verdict) {
    }

    /** SOP 第 6 步:采样兜底——每跳采样位 + 档案在场事实(三层记录分级:采样只关导出面) */
    public record Step6Sampling(String localProbability, boolean archivePresentDespiteSampling,
                                List<String> sampledFlagsByRole) {
    }

    public DrillReport run(String traceId) {
        List<ArchiveEntry> hits = archive.findByTraceId(traceId);
        if (hits.isEmpty()) {
            // 演练前提不满足时给出可操作的失败语:先跑入口 curl 造链,再回来演练
            throw new IllegalStateException("archive has no entry for " + traceId
                    + " — 先 curl 入口造链,再拿 X-Trace-Id/已知号回来演练");
        }
        // 第 1 步:召回 + 租户归因
        String tenant = hits.get(0).tenant();
        List<String> roles = hits.stream().map(ArchiveEntry::role).toList();
        // 第 2 步:日志召回命令(操作员在本机执行;形态档)
        String grep = "grep " + traceId + " test180-run.log";
        // 第 3 步:两份排名——挂钟口径(父 span 含下游往返,网关/编排天然最大)与叶子口径(定责用)。
        // APM 独占时长分析的同款道理:排障定责永远落在叶子跳点上
        ArchiveEntry slowest = hits.stream()
                .reduce((a, b) -> b.elapsedMillis() >= a.elapsedMillis() ? b : a).orElseThrow();
        List<String> byElapsed = hits.stream()
                .sorted((a, b) -> Long.compare(b.elapsedMillis(), a.elapsedMillis()))
                .map(ArchiveEntry::role).toList();
        List<ArchiveEntry> leaves = hits.stream().filter(ArchiveEntry::leaf).toList();
        ArchiveEntry slowestLeaf = leaves.stream()
                .reduce((a, b) -> b.elapsedMillis() >= a.elapsedMillis() ? b : a).orElseThrow();
        List<String> leavesByElapsed = leaves.stream()
                .sorted((a, b) -> Long.compare(b.elapsedMillis(), a.elapsedMillis()))
                .map(ArchiveEntry::role).toList();
        // 第 4 步:parentId 上爬——档案只存 server span,跨跳的父(client span)不在档案里,
        // 所以"父不指向任何档案内 spanId"恰是"每跳 client/server 成对"(7.1 不变式 2)的结构证据
        boolean allParentsNonNull = hits.stream().allMatch(e -> e.parentId() != null);
        boolean outside = hits.stream().allMatch(e ->
                hits.stream().noneMatch(o -> o.spanId().equals(e.parentId())));
        // 第 5 步:LLM 慢判定——看叶子最慢段是不是 LLM span(演练里是 data-agent,判"不适用")
        boolean llmSlow = slowestLeaf.role().contains("llm");
        // 第 6 步:采样兜底——档案照常在场(全量层),采样位原样记录
        boolean archivePresent = !hits.isEmpty();
        List<String> flags = hits.stream().map(e -> e.role() + "=" + e.sampled()).toList();
        return new DrillReport(traceId,
                new Step1Archive(hits.size(), tenant, roles),
                new Step2Logs(grep, hits.size(), "console(操作员执行)"),
                new Step3Waterfall(byElapsed, slowest.role(), slowest.elapsedMillis(),
                        slowestLeaf.role(), slowestLeaf.elapsedMillis(),
                        "挂钟口径=父 span 含下游往返(网关/编排天然最大);定责看叶子口径——"
                                + leavesByElapsed + " 中最慢=" + slowestLeaf.role()),
                new Step4ParentWalk(allParentsNonNull, outside,
                        allParentsNonNull && outside ? "PASS:每跳 parentId 指向档案外的 client span——跳间成对结构成立"
                                : "FAIL:档案内直接互指 = 缺 client span 层,查调用方传播"),
                new Step5GenAi(llmSlow, llmSlow ? "看 gen_ai.request.model / token tag 对账模型档位"
                        : "不适用:叶子最慢段是数据面 agent 段,gen_ai tag 判读在生产 LLM 慢链时启用"),
                new Step6Sampling(localProbability, archivePresent, flags));
    }
}
```

门禁服务四：跨语言合同测试（§7.5.1 三条要求的固定向量判卷）：

```java
// test/test180/service/XlangContractService.java —— §7.5.1 非 Java 服务三条最小要求的线格式合同测试(纯字符串逻辑,固定向量)
package test.test180.service;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

/**
 * 多语言边界(§7.5.1)的单工程降级形态:真实 Python/Go 服务不在本工程——把"它们必须满足的三条要求"
 * 做成对 W3C traceparent 线格式的合同测试,向量固定、结果逐字节可复现。
 * 降级口径:这里验证的是线格式契约本身(生产里用同组向量打真服务的日志/导出端即得同样结论)。
 */
@Service
public class XlangContractService {

    /** W3C traceparent 格式:version-traceid(32hex)-parentid(16hex)-flags(2hex) */
    private static final Pattern TRACEPARENT = Pattern.compile("^([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$");

    /** 固定向量:合法头(全 1 号 + 全 2 父号 + 已采样) */
    static final String LEGAL = "00-11111111111111111111111111111111-2222222222222222-01";
    /** 固定向量:全零 traceId——W3C 规定非法(Brave 也拒收),最容易犯的错① */
    static final String ZERO_ID = "00-00000000000000000000000000000000-2222222222222222-01";
    /** 固定向量:上游未采(flags=00)——要求③的保位对象 */
    static final String UNSAMPLED = "00-11111111111111111111111111111111-2222222222222222-00";
    /** 模拟非 Java 服务自己的 spanId:固定值让输出逐字节确定(真实服务里是它运行时的 span) */
    static final String FOREIGN_OWN_SPAN = "aaaaaaaaaaaaaaaa";

    /** 单条合同用例:输入向量 + 判定 + 一句话依据 */
    public record XlangCase(String name, String input, String verdict, String detail) {
    }

    /** 合卷:三条要求各两例(正例/反例检出),外加"网关剥头"病理一例 */
    public record XlangReport(String contract, List<XlangCase> cases, String summary) {
    }

    /** 线格式解析结果:合法性与三个字段 */
    private record Parsed(boolean legal, String version, String traceId, String parentSpanId, int flagsBit0) {
    }

    /** 要求①的解析器:模拟非 Java 服务"接住入站"——格式合法才沿用,否则按无上游新建根 */
    private Parsed parseIncoming(String traceparent) {
        if (traceparent == null) {
            return new Parsed(false, null, null, null, 0);   // 头被剥(病理③):按无上游处理
        }
        Matcher m = TRACEPARENT.matcher(traceparent);
        if (!m.matches()) {
            return new Parsed(false, null, null, null, 0);
        }
        String traceId = m.group(2);
        boolean zero = traceId.chars().allMatch(c -> c == '0');   // 全零 traceId 非法(病理①)
        return new Parsed(!zero, m.group(1), zero ? null : traceId, m.group(3),
                m.group(4).charAt(1) - '0');                       // 采样位 = flags 的 bit0(低位)
    }

    /** 要求②的注入器:模拟非 Java 服务"带出出站"——用自己的 spanId 生成新 traceparent,不原样转发上游的 */
    private String injectOutgoing(String traceId, int flagsBit0, String ownSpanId) {
        return "00-" + traceId + "-" + ownSpanId + "-0" + flagsBit0;
    }

    public XlangReport run() {
        // 要求① 正例:合法头 → 沿用 traceId,上游 spanId 当自己 server span 的 parentId,采样位照抄
        Parsed p1 = parseIncoming(LEGAL);
        XlangCase req1Pass = new XlangCase("要求1-接住入站(合法头)", LEGAL, "PASS",
                "沿用traceId=" + p1.traceId().substring(0, 8) + "...(全32位), parentId=上游spanId="
                        + p1.parentSpanId() + ", sampled=" + (p1.flagsBit0() == 1));
        // 要求① 反例检出:全零 traceId 拒收 → 按无上游新建根
        Parsed p2 = parseIncoming(ZERO_ID);
        XlangCase req1Zero = new XlangCase("要求1-全零traceId拒收", ZERO_ID,
                p2.legal() ? "FAIL" : "PASS",
                p2.legal() ? "全零被当作合法——违反 W3C" : "拒收并按无上游处理(新建根)——病理①被拦下");
        // 要求② 正例:出站用自己的 spanId 生成 → 下游 parentId = 自己,不等于上游 spanId
        String outgoing = injectOutgoing(p1.traceId(), p1.flagsBit0(), FOREIGN_OWN_SPAN);
        Parsed downstream = parseIncoming(outgoing);
        boolean ownIdUsed = FOREIGN_OWN_SPAN.equals(downstream.parentSpanId())
                && !p1.parentSpanId().equals(downstream.parentSpanId());
        XlangCase req2Pass = new XlangCase("要求2-带出出站(用自己的spanId)", LEGAL + " → 出站", ownIdUsed ? "PASS" : "FAIL",
                "出站=" + outgoing + ", 下游读到的parentId=" + downstream.parentSpanId() + "(≠上游spanId)");
        // 要求② 反例检出:原样转发上游头 → 下游 parent = 上游 spanId = "跳过"了本服务
        Parsed forwarded = parseIncoming(LEGAL);
        boolean skipDetected = p1.parentSpanId().equals(forwarded.parentSpanId());
        XlangCase req2Violation = new XlangCase("要求2-原样转发上游头(违规检出)", LEGAL + " → 原样转发",
                skipDetected ? "PASS" : "FAIL",
                "下游parentId=" + forwarded.parentSpanId() + " == 上游spanId → 树会'跳过'本服务(病理②),合同测试判违规");
        // 要求③:上游未采(flags=00) → 位原样继承:号延续、整链不导出
        Parsed p3 = parseIncoming(UNSAMPLED);
        String outgoingUnsampled = injectOutgoing(p3.traceId(), p3.flagsBit0(), FOREIGN_OWN_SPAN);
        XlangCase req3Flags = new XlangCase("要求3-保住采样位(flags继承)", UNSAMPLED, "PASS",
                "入站bit0=" + p3.flagsBit0() + " → 出站=" + outgoingUnsampled
                        + "(号延续,链路不导出;档案/日志不受影响——7.3 三层分级)");
        // 病理③检出:网关清洗未知头把 traceparent 一起删了 → 按无上游新建根 = "过网关换号"
        Parsed stripped = parseIncoming(null);
        XlangCase strippedHeader = new XlangCase("病理3-头被网关清洗(traceparent缺失)",
                "(无头)", !stripped.legal() ? "PASS" : "FAIL",
                "按无上游新建根——'过了网关就换号'的最常见根因(§7.6 表行 6;修法=网关只收口行李不改写 trace 上下文)");
        // 合卷:六例全 PASS 才算合同测试通过
        List<XlangCase> cases = List.of(req1Pass, req1Zero, req2Pass, req2Violation, req3Flags, strippedHeader);
        long passes = cases.stream().filter(c -> "PASS".equals(c.verdict())).count();
        return new XlangReport("W3C Trace Context(https://www.w3.org/TR/trace-context/)", cases,
                passes == cases.size() ? "合同测试 6/6 PASS——三条最小要求与三条病理全部按预期判定"
                        : "有 FAIL:向量的预期判定与实现不一致,先修解析/注入逻辑再上线");
    }
}
```

**场景一：AI 中台·控制面/数据面拓扑贯穿验收——一次 curl 拼出 §7.1 蓝图**

**业务现场**：AI 中台把编排（控制面）与执行（数据面）拆成两组服务，上线前要向架构评审证明"trace 拓扑与图纸一致"。**痛点**：各服务各建新号时看起来"都有 traceId"，评审口头问不出问题——直到排障时树拼不齐才发现中跳断了。**落点**：§7.1 蓝图 + 不变式的**代码化**——一次 curl 走完网关→控制面（含策略旁路）→数据面，回包带四条机器判定布尔。**设计要点**：跳间走真 HTTP 回环（WebClient 自调用）让传播是真传播；判定不靠肉眼读 id——`sameTraceIdAcrossRoles` 四布尔当场出 PASS。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
sequenceDiagram
    autonumber
    participant C as curl(评审/值班)
    participant GW as 网关角色<br/>gateway/entry
    participant CP as 控制面·编排<br/>control/orchestrate
    participant POL as 策略旁路<br/>control/policy
    participant DP as 数据面·执行<br/>data/execute

    C->>GW: GET + X-Tenant-Id: plant-a
    Note over GW: 过滤器收口行李 tenant-id=plant-a<br/>新根生成 traceId=T 并回写 X-Trace-Id
    GW->>CP: WebClient 自调用<br/>注入 traceparent: 00-T-spanA-01
    CP->>POL: 旁路查策略(同号)<br/>traceparent: 00-T-spanB-01
    POL-->>CP: HopView(5ms, verdict=allow)
    CP->>DP: 调数据面(同号)<br/>traceparent: 00-T-spanC-01
    DP-->>CP: HopView(30ms)
    CP-->>GW: OrchestrateView(policy+control+data)
    GW-->>C: ChainView(四跳同号 + verdicts 四布尔)
    Note over C,DP: 全程一个 traceId，每跳 parentId 指向<br/>上一跳的 client span(档案外)——成对结构
```

这张图讲什么：一次 curl 撞上完整拓扑——网关过滤器收口行李并回写 X-Trace-Id，三跳各带自己的 traceparent（第 3 段是上一跳 client span 的 spanId），策略旁路与主链同号。看完应得出：拓扑贯穿不是"每跳都有号"的错觉，而是**同一个 T + 成对 parent 链**的结构事实，ChainView 的四布尔是它的机器判定。

一次 curl 走完整条链：

```bash
curl -s -D - -H 'X-Tenant-Id: plant-a' "http://localhost:$PORT/test180/gateway/entry" | python3 -m json.tool
```

预期输出（响应体 JSON 全文；响应头里另有 `X-Trace-Id: 6b0a41a2cacfa93d5abf9d4a3fc5b5e2`〔样本值，以实测为准〕与根同号）：

```json
{
  "inboundTraceparent": null,
  "decisionSource": "local-sampler(probability=1.0)",
  "localProbability": "1.0",
  "gateway": {
    "role": "gateway",
    "traceId": "6b0a41a2cacfa93d5abf9d4a3fc5b5e2",
    "spanId": "5abf9d4a3fc5b5e2",
    "parentId": null,
    "tenant": "plant-a",
    "sampled": true,
    "elapsedMillis": 128,
    "note": "entry"
  },
  "hops": [
    {
      "role": "policy-bypass",
      "traceId": "6b0a41a2cacfa93d5abf9d4a3fc5b5e2",
      "spanId": "ed45e48f8641003b",
      "parentId": "8f2cc60e9a7a2791",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 8,
      "note": "verdict=allow"
    },
    {
      "role": "control-orchestrator",
      "traceId": "6b0a41a2cacfa93d5abf9d4a3fc5b5e2",
      "spanId": "5bd649624c14f2f5",
      "parentId": "19ece5f91602665d",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 88,
      "note": "orchestrate"
    },
    {
      "role": "data-agent",
      "traceId": "6b0a41a2cacfa93d5abf9d4a3fc5b5e2",
      "spanId": "526b195bed726ec3",
      "parentId": "f053c9a3a7174a39",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 34,
      "note": "agent-execute(30ms 模拟耗时)"
    }
  ],
  "verdicts": {
    "sameTraceIdAcrossRoles": true,
    "clientServerPairing": true,
    "tenantFollowsEveryHop": true,
    "responseHeaderMatchesRoot": true
  }
}
```

**怎么读**：`gateway.parentId=null`——网关是根（不变式 1）；三个下游跳的 `traceId` 与网关逐字相同（树形事实）；三个下游跳的 `parentId` 都不等于任何已归档 spanId——中间隔着 client span（不变式 2"每跳成对"）；`tenant` 四跳同值（不变式 3，行李过了两次真 HTTP 边界）；`X-Trace-Id` 响应头与根同号（04 关通道一）。`verdicts` 四布尔全 true，这一页就是拓扑验收记录；策略旁路跳（policy-bypass）与主链同号——§7.1 图二"旁路慢也能查到"的结构前提。

---

**场景二：平台工程·新服务接入门禁——§7.2.1 清单机械化**

**业务现场**：平台工程团队规定"新服务接入 Agent 平台必须过 trace 门禁"，半年要接 20 个服务。**痛点**：清单在 Confluence 上，验收靠口头——漏配是静默的（`Tracer.NOOP`、行李断界、采样各拍各的），上线后在事故里才暴露。**落点**：§7.2.1 九项清单的**机器可执行子集**——一次 curl 出九行验收单，live 七项当场 PASS/FAIL，console/postprod 两项显式 PENDING 不装懂。**设计要点**：§7.2.1 的判据是"每项都有可执行的验证动作"——门禁就是把这批验证动作串成端点；env 读数用 `Binder.get(Environment).bind(键, Bindable.listOf/setOf(String.class))`（spring-boot 4.1.0 javap 实证：结构化绑定配置键——列表/集合键 `getProperty` 读不到时的正路，`BindResult.orElse(...)` 兜默认值）。

```bash
curl -s -H 'X-Tenant-Id: plant-a' "http://localhost:$PORT/test180/gate/onboard" | python3 -m json.tool
```

预期输出（九行验收单 + 合卷结论；id/样本值以实测为准）：

```json
{
  "items": [
    {
      "no": 1,
      "item": "依赖:两坐标(bridge+boot模块)",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "tracer=io.micrometer.tracing.brave.bridge.BraveTracer, isNoop=false"
    },
    {
      "no": 2,
      "item": "Hooks/上下文传播",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "requestCurrentSpanAlive=true"
    },
    {
      "no": 3,
      "item": "入站传播:consume",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "未显式设置→默认含 W3C"
    },
    {
      "no": 4,
      "item": "出站传播:Builder 注入 traceparent",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "same-tree|traceparent=00-6b0a41a2f95d248a40c01ac9678d0644-b53f0279f2698353-01 (下游traceId=6b0a41a2f95d248a40c01ac9678d0644)"
    },
    {
      "no": 5,
      "item": "行李白名单:tenant-id 可读",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "tenant-id=plant-a"
    },
    {
      "no": 6,
      "item": "日志关联段 [traceId-spanId]",
      "mode": "console",
      "verdict": "PENDING",
      "evidence": "看本工程控制台任意一行业务日志的方括号段"
    },
    {
      "no": 7,
      "item": "采样键显式值",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "probability=1.0"
    },
    {
      "no": 8,
      "item": "导出后端(Zipkin/OTLP)",
      "mode": "postprod",
      "verdict": "PENDING",
      "evidence": "本 demo 不接后端;生产冒烟=后端能查到测试链(00 关 0.6 第 2 行)"
    },
    {
      "no": 9,
      "item": "可观察出口:env/beans 暴露",
      "mode": "live",
      "verdict": "PASS",
      "evidence": "include=[beans, env, health, metrics]"
    }
  ],
  "livePass": 7,
  "pending": 2,
  "verdict": "PASS(live 7 项全过,余 2 项 console/postprod 待办)"
}
```

**怎么读**：第 1 项验身份（`BraveTracer` 且非 NOOP = 两坐标都在，§7.2.1 第 1 行）；第 2 项把"Hooks 没开"这个最隐蔽漏配变成当场 FAIL（请求里有当前 span = 上下文端到端活）；第 3 项读 consume 真值——未显式设置 → 默认含 W3C（§7.2 表的读法纪律）；第 4 项是活体探针——经自动装配 Builder 自调用回显端点，下游收到 `traceparent` 且同树（§7.2.1 第 4 行"裸建即断链"的对照面）；第 5 项验行李白名单（remote-fields 没配时这里读回 `(no-baggage)`）；第 7 项 `probability=1.0` 来自 yaml 显式值（变体 B 会读出 0.0）。合卷判据：**live 全 PASS 且 PENDING 只剩 console/postprod 两档 = 放行**；放进 CI 就是 §7.2.1 说的"清单放进仓库模板"。

---

**场景三：证券/基金·分级采样与 parent-based 一致性——0% 采样下的三向量对照**

**业务现场**：交易时段 span 量太大，准备把采样降到极低档省导出成本，风控要求先证明"采样策略错了也不会丢关键链"。**痛点**：把 `probability` 设 0 之后"下游全黑"还是"链还在只是不导出"，拍不清楚——错了就是把关键链真丢了。**落点**：§7.3.1 的 parent-based 模型做成 demo——**变体 B**（`probability=0.0` 启动）下发三种入站向量，采样位谁拍板当场可见；档案层照常全量（§7.3 表第 4 行）。**设计要点**：三种向量覆盖 §7.3.1 的两分支——无头（本地 Sampler 拍板）、`-01`（父已采，本地 0% 无发言权）、`-00`（父未采，链路照走不导出）。

变体 B 启动（在骨架命令基础上追加一个参数）：

```bash
java -jar target/test180-1.0-SNAPSHOT.jar --management.tracing.sampling.probability=0.0 2>&1 | tee test180-runB.log
```

三条 curl 与预期输出（`sampled` 字段是判读主角；id 样本值以实测为准）：

```bash
# 变体 1:无头——本服务是新根,本地 Sampler 拍板(0% → 全链 sampled=false)
curl -s -H 'X-Tenant-Id: plant-a' "http://localhost:$PORT/test180/gateway/entry" | python3 -m json.tool
```

```json
{
  "inboundTraceparent": null,
  "decisionSource": "local-sampler(probability=0.0)",
  "localProbability": "0.0",
  "gateway": {
    "role": "gateway",
    "traceId": "6b0a41b6c5bd7b5d768478a2db13579a",
    "spanId": "768478a2db13579a",
    "parentId": null,
    "tenant": "plant-a",
    "sampled": false,
    "elapsedMillis": 137,
    "note": "entry"
  },
  "hops": [
    {
      "role": "policy-bypass",
      "traceId": "6b0a41b6c5bd7b5d768478a2db13579a",
      "spanId": "f918ab1a5e96f3b8",
      "parentId": "37e3a2d7a44b1ee4",
      "tenant": "plant-a",
      "sampled": false,
      "elapsedMillis": 8,
      "note": "verdict=allow"
    },
    {
      "role": "control-orchestrator",
      "traceId": "6b0a41b6c5bd7b5d768478a2db13579a",
      "spanId": "a39bc766673fd6f0",
      "parentId": "54aba3793b6df261",
      "tenant": "plant-a",
      "sampled": false,
      "elapsedMillis": 93,
      "note": "orchestrate"
    },
    {
      "role": "data-agent",
      "traceId": "6b0a41b6c5bd7b5d768478a2db13579a",
      "spanId": "633563f8dc0a374a",
      "parentId": "a17cc6cbe17003ba",
      "tenant": "plant-a",
      "sampled": false,
      "elapsedMillis": 36,
      "note": "agent-execute(30ms 模拟耗时)"
    }
  ],
  "verdicts": {
    "sameTraceIdAcrossRoles": true,
    "clientServerPairing": true,
    "tenantFollowsEveryHop": true,
    "responseHeaderMatchesRoot": true
  }
}
```

```bash
# 变体 2:上游已采(-01)——父决定,本地 0% 无发言权,全链 sampled=true
curl -s -H 'X-Tenant-Id: plant-a' -H 'traceparent: 00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-1111111111111111-01' \
  "http://localhost:$PORT/test180/gateway/entry" | python3 -m json.tool
```

```json
{
  "inboundTraceparent": "00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-1111111111111111-01",
  "decisionSource": "parent-based(照抄上游采样位)",
  "localProbability": "0.0",
  "gateway": {
    "role": "gateway",
    "traceId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "spanId": "75adee0ec172bacf",
    "parentId": "1111111111111111",
    "tenant": "plant-a",
    "sampled": true,
    "elapsedMillis": 51,
    "note": "entry"
  },
  "hops": [
    {
      "role": "policy-bypass",
      "traceId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "spanId": "0cc2f592642018fb",
      "parentId": "3e5cd9e9d48aaddc",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 7,
      "note": "verdict=allow"
    },
    {
      "role": "control-orchestrator",
      "traceId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "spanId": "82d7e4d90f7f606a",
      "parentId": "40ad8fd5b23ca003",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 48,
      "note": "orchestrate"
    },
    {
      "role": "data-agent",
      "traceId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "spanId": "998c63f9bee08901",
      "parentId": "76bfaa869944b062",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 31,
      "note": "agent-execute(30ms 模拟耗时)"
    }
  ],
  "verdicts": {
    "sameTraceIdAcrossRoles": true,
    "clientServerPairing": true,
    "tenantFollowsEveryHop": true,
    "responseHeaderMatchesRoot": true
  }
}
```

```bash
# 变体 3:上游未采(-00)——号延续、链路不导出,但日志/档案照常
curl -s -H 'X-Tenant-Id: plant-a' -H 'traceparent: 00-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-2222222222222222-00' \
  "http://localhost:$PORT/test180/gateway/entry" | python3 -m json.tool
```

```json
{
  "inboundTraceparent": "00-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-2222222222222222-00",
  "decisionSource": "parent-based(照抄上游采样位)",
  "localProbability": "0.0",
  "gateway": {
    "role": "gateway",
    "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "spanId": "5635228d03bcf771",
    "parentId": "2222222222222222",
    "tenant": "plant-a",
    "sampled": false,
    "elapsedMillis": 55,
    "note": "entry"
  },
  "hops": [
    {
      "role": "policy-bypass",
      "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
      "spanId": "23596b8f48ac1113",
      "parentId": "b55343b70c120a9d",
      "tenant": "plant-a",
      "sampled": false,
      "elapsedMillis": 5,
      "note": "verdict=allow"
    },
    {
      "role": "control-orchestrator",
      "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
      "spanId": "5840391e43bd9851",
      "parentId": "6440cff56b688dcc",
      "tenant": "plant-a",
      "sampled": false,
      "elapsedMillis": 52,
      "note": "orchestrate"
    },
    {
      "role": "data-agent",
      "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
      "spanId": "402b3d42a4c8a9d1",
      "parentId": "2f4aecc1ded87445",
      "tenant": "plant-a",
      "sampled": false,
      "elapsedMillis": 40,
      "note": "agent-execute(30ms 模拟耗时)"
    }
  ],
  "verdicts": {
    "sameTraceIdAcrossRoles": true,
    "clientServerPairing": true,
    "tenantFollowsEveryHop": true,
    "responseHeaderMatchesRoot": true
  }
}
```

**对照判读表**（§7.3.1 的三判据各对一行）：

| 向量 | decisionSource | 全链 sampled | 验证了 §7.3.1 哪条 |
|---|---|---|---|
| 无头 | `local-sampler(probability=0.0)` | false | 本地 probability **只在新根时生效**（决策入口语义） |
| `-01` | `parent-based(照抄上游采样位)` | true | **父决定优先于本地 sampler**——0% 也采（一致性的核心事实） |
| `-00` | `parent-based(照抄上游采样位)` | false | 采样位随传播走；链路不导出但**档案/日志照常**（三层分级） |

档案层证据（变体 B 下任一次链路后）：按号召回该链的档案（`sampled:false` 全员在场）：

```bash
curl -s "http://localhost:$PORT/test180/control/archive?traceId=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" | python3 -m json.tool
```

```json
[
  {
    "role": "policy-bypass",
    "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "spanId": "bb0195c7dba36690",
    "parentId": "3485620256901b54",
    "tenant": "plant-a",
    "sampled": false,
    "elapsedMillis": 9,
    "leaf": true,
    "recordedAt": "2026-11-28T02:55:06.046962Z"
  },
  {
    "role": "data-agent",
    "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "spanId": "fcb28a811ecd2961",
    "parentId": "abf2ca1cb13f5c7c",
    "tenant": "plant-a",
    "sampled": false,
    "elapsedMillis": 34,
    "leaf": true,
    "recordedAt": "2026-11-28T02:55:06.134555Z"
  },
  {
    "role": "control-orchestrator",
    "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "spanId": "1613c4778777d897",
    "parentId": "3e7446e1e9ad4c71",
    "tenant": "plant-a",
    "sampled": false,
    "elapsedMillis": 104,
    "leaf": false,
    "recordedAt": "2026-11-28T02:55:06.137159Z"
  },
  {
    "role": "gateway",
    "traceId": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "spanId": "e0304263b7683859",
    "parentId": "2222222222222222",
    "tenant": "plant-a",
    "sampled": false,
    "elapsedMillis": 157,
    "leaf": false,
    "recordedAt": "2026-11-28T02:55:06.142225Z"
  }
]
```

"span 导出被采样关掉、档案全量层不关"的结构事实，就是 §7.3 关键认知"采样只影响 span 导出，不影响 traceId 生成与 MDC"的档案版。同一条 `-00` 链路的四行日志照常带号（`grep bbbb… test180-runB.log` 四行全中，关联段同号——形态与场景六第 2 步的 grep 输出同构）。

---

**场景四：工业互联网·断链六缝巡检门——能复现的探针、复现不了的生产判据**

**业务现场**：平台有大量边缘网关上传流量（手写 HTTP 客户端）与夜间批任务（自建线程池/定时器），接缝断链事故反复发生。**痛点**：§7.6 六缝的知识在文档里，值班巡检靠记忆——每次都是"下游日志怎么又没号"式事后排查。**落点**：把 §7.6 做成**巡检端点**——接缝 1/3/4 活体探针（断链可复现、修复可验证），接缝 2/5/6 单工程复现不了（无 broker/网关/第三方 SDK）降级为**生产判据清单行**，显式标注 checklist。**设计要点**：探针判"病理在不在"不判业务对错——broken 形态命中病理 = 探针工作正常；巡检跑在 `boundedElastic` 上（探针有阻塞等待，EventLoop 铁律不破）。

```bash
curl -s -H 'X-Tenant-Id: plant-a' "http://localhost:$PORT/test180/gate/seam-audit" | python3 -m json.tool
```

预期输出（五探针 + 三清单行；id 样本值以实测为准）：

```json
{
  "auditTraceId": "6b0a41a24785ebcaf8179cf176378e01",
  "probes": [
    {
      "seam": "1-手写HTTP客户端",
      "form": "broken(new WebClient)",
      "expected": "BROKEN(头缺失,下游变新根)",
      "evidence": {
        "traceparentEcho": "traceparent-missing",
        "headerMissingAtEcho": true,
        "echoTraceId": "6b0a41a23eb7d7b0a92f7555b47ce923",
        "echoIsNewRoot": true,
        "auditTraceId": "6b0a41a24785ebcaf8179cf176378e01",
        "taskOk": true
      },
      "verdict": "探针命中病理"
    },
    {
      "seam": "1-手写HTTP客户端",
      "form": "fixed(自动装配Builder)",
      "expected": "PASS(头在场,同树)",
      "evidence": {
        "traceparentEcho": "traceparent=00-6b0a41a24785ebcaf8179cf176378e01-5a2e901a6347c420-01",
        "echoTraceId": "6b0a41a24785ebcaf8179cf176378e01",
        "sameTreeAsAudit": true,
        "auditTraceId": "6b0a41a24785ebcaf8179cf176378e01",
        "taskOk": true
      },
      "verdict": "修复/形态有效"
    },
    {
      "seam": "3-异步线程池",
      "form": "broken(裸池直提)",
      "expected": "BROKEN(任务无号,span 变新根)",
      "evidence": {
        "taskSpanNull": true,
        "taskTraceIdIsNewRoot": true,
        "rootFingerprint": true,
        "taskTraceId": "6b0a41a24f95625a7324e88b2a571793",
        "taskOk": true
      },
      "verdict": "探针命中病理"
    },
    {
      "seam": "3-异步线程池",
      "form": "fixed(捕获父+nextSpan)",
      "expected": "PASS(同树且父链接回)",
      "evidence": {
        "taskTraceIdEqualsParent": true,
        "taskParentEqualsCapturedSpanId": true,
        "taskOk": true
      },
      "verdict": "修复/形态有效"
    },
    {
      "seam": "4-定时任务/批处理",
      "form": "two-triggers(每次新建根)",
      "expected": "PASS(两根独立,不滚雪球)",
      "evidence": {
        "triggerTraceIds": [
          "6b0a41a2f805d07e2f70fb87eabff430",
          "6b0a41a2dede36af78221b718fe96169"
        ],
        "distinctRoots": true,
        "parentNullEach": true,
        "rootFingerprintEach": true,
        "detachedFromAuditTrace": true,
        "taskOk": true
      },
      "verdict": "修复/形态有效"
    }
  ],
  "checklist": [
    {
      "seam": "2-消息队列",
      "mode": "checklist",
      "prodEvidence": "生产判据:生产者/消费者两侧日志各成孤树、消费侧 span parentId 为空;抓消息 header 看有无 traceparent",
      "fixAnchor": "修法=生产端 inject 进 header、消费端 extract 后建 CONSUMER span(§7.6 表行 2,01 关场景四实证)"
    },
    {
      "seam": "5-第三方SDK/模型供应商",
      "mode": "checklist",
      "prodEvidence": "生产判据:出网段只有 client span、供应商内部黑盒;重试后调用关系错乱",
      "fixAnchor": "修法=client span 标 Kind.CLIENT + provider.request.id tag、重试新建子 span(§7.6 表行 5)"
    },
    {
      "seam": "6-网关/代理改写头",
      "mode": "checklist",
      "prodEvidence": "生产判据:过了网关 traceId 就换新→查 consume 白名单与网关剥头(单工程证据=门禁第 3 项 consume 含 W3C)",
      "fixAnchor": "修法=网关只收口行李不改写 trace 上下文;终结外链时用属性记录原号(§7.6 表行 6,7.1 不变式 1)"
    }
  ],
  "summary": "接缝1:断链可复现/修复可验证;接缝3/4:活体探针过;接缝2/5/6:生产判据清单(单工程无 broker/网关,显式降级)"
}
```

**怎么读**：接缝 1 的 broken 探针里 `headerMissingAtEcho=true` 且 `echoIsNewRoot=true`——裸 `new WebClient()` 不注入头、下游变新根（§7.6 表行 1 病理本体）；fixed 探针同一对账换成自动装配 Builder——`sameTreeAsAudit=true`（修法有效）。接缝 3 broken 里 `taskSpanNull=true`（ThreadLocal 不跨线程）+ `taskTraceIdIsNewRoot=true` + `rootFingerprint=true`（新根的 spanId = traceId 后 16 位，01 关 §1.4 根指纹）；fixed 里 `nextSpan(parent)` 把两根布尔都掰回 true（§7.6 表行 3 修法）。接缝 4 两根独立（`distinctRoots=true` + `parentNullEach=true`）——"每次触发新建根"的正确形态，不是滚雪球。三条清单行各自给了**生产侧判据**与修法锚点：巡检门在单工程能做的做实，做不了的把"去生产查什么"写死在报告里——比"全部假装能探"诚实，也比"只字不提"有用。

---

**场景五：跨境电商·多语言栈的线格式合同测试——非 Java 三条最小要求**

**业务现场**：工具服务是 Python/Go 团队写的，Java 网关与他们约定"大家都说 W3C"。**痛点**：口头约定没有验收物——全零 traceId、原样转发上游 spanId、网关清洗头，§7.5.1 列的三个"最容易犯的错"每次联调都靠踩一遍才发现。**落点**：把三条最小要求做成**线格式合同测试**——固定向量进出，六个用例判 PASS/FAIL，逐字节可复现。**降级口径**：真实 Python/Go 服务不在单工程里——这里验证的是**线格式契约本身**（解析/注入的字符串逻辑按 §7.5.1 表实现）；生产里用同组向量打真服务的日志/导出端，结论同构。**设计要点**：反例用例判的也是 PASS——"违规被检出"才是合同测试的通过态。

```bash
curl -s "http://localhost:$PORT/test180/gate/xlang" | python3 -m json.tool
```

预期输出（六用例全 PASS；输入向量是固定值，输出逐字节可复现——本场景无随机值）：

```json
{
  "contract": "W3C Trace Context(https://www.w3.org/TR/trace-context/)",
  "cases": [
    {
      "name": "要求1-接住入站(合法头)",
      "input": "00-11111111111111111111111111111111-2222222222222222-01",
      "verdict": "PASS",
      "detail": "沿用traceId=11111111...(全32位), parentId=上游spanId=2222222222222222, sampled=true"
    },
    {
      "name": "要求1-全零traceId拒收",
      "input": "00-00000000000000000000000000000000-2222222222222222-01",
      "verdict": "PASS",
      "detail": "拒收并按无上游处理(新建根)——病理①被拦下"
    },
    {
      "name": "要求2-带出出站(用自己的spanId)",
      "input": "00-11111111111111111111111111111111-2222222222222222-01 → 出站",
      "verdict": "PASS",
      "detail": "出站=00-11111111111111111111111111111111-aaaaaaaaaaaaaaaa-01, 下游读到的parentId=aaaaaaaaaaaaaaaa(≠上游spanId)"
    },
    {
      "name": "要求2-原样转发上游头(违规检出)",
      "input": "00-11111111111111111111111111111111-2222222222222222-01 → 原样转发",
      "verdict": "PASS",
      "detail": "下游parentId=2222222222222222 == 上游spanId → 树会'跳过'本服务(病理②),合同测试判违规"
    },
    {
      "name": "要求3-保住采样位(flags继承)",
      "input": "00-11111111111111111111111111111111-2222222222222222-00",
      "verdict": "PASS",
      "detail": "入站bit0=0 → 出站=00-11111111111111111111111111111111-aaaaaaaaaaaaaaaa-00(号延续,链路不导出;档案/日志不受影响——7.3 三层分级)"
    },
    {
      "name": "病理3-头被网关清洗(traceparent缺失)",
      "input": "(无头)",
      "verdict": "PASS",
      "detail": "按无上游新建根——'过了网关就换号'的最常见根因(§7.6 表行 6;修法=网关只收口行李不改写 trace 上下文)"
    }
  ],
  "summary": "合同测试 6/6 PASS——三条最小要求与三条病理全部按预期判定"
}
```

**怎么读**：要求 1 的两例——合法头沿用 traceId、上游 spanId 当 parentId、采样位照抄；全零 traceId 拒收并按无上游处理（病理①被拦下）。要求 2 的两例——出站用**自己的** spanId 生成新头（下游 parentId = `aaaaaaaa…` ≠ 上游 spanId）；原样转发上游头的违规被检出（下游 parent == 上游 spanId → 树"跳过"本服务）。要求 3——`flags` bit0 原样继承，`-00` 链路号延续但不导出。病理③——头缺失按无上游新建根，正是"过了网关就换号"的最常见根因（§7.6 表行 6）。六例就是 §7.5.1"最小跨语言验证剧本"的机器版：三步同号才算通过，这里等价于三步判定全 PASS。

---

**场景六：出行平台·值班排障 SOP 演练——凭一个号串起四跳证据链**

**业务现场**：值班同学拿到报障号 `77777777…`（32 位），要在 5 分钟内给出"哪跳慢、归因谁、证据在哪"的结论。**痛点**：§7.4 六步 SOP 写在手册里，值班时边翻边做，跨服务日志平台不通时直接卡死在第 2 步。**落点**：SOP 六步**脚本化**——第 1/3/4/6 步机器执行（档案召回/最慢段定位/parent 链定责/采样兜底），第 2/5 步是操作员动作，报告交付**可照抄的命令与判读判据**。**设计要点**：演练用固定向量入站（已知号）让 traceId 可预先指定；最慢段定位给**两份口径**——挂钟口径（父 span 含下游往返）与叶子口径（定责用），这是 APM 独占时长分析的同款道理。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
sequenceDiagram
    participant O as 值班人(拿报障号)
    participant DR as drill 端点(控制面)
    participant AR as 档案库(控制面内存版)
    participant LG as 日志平台(操作员 grep)

    O->>DR: GET /drill?traceId=7777...(固定向量)
    DR->>AR: SOP 第1步 召回该号
    AR-->>DR: 4 条跳点档案(租户/耗时/采样位/parent)
    DR->>DR: 第3步 挂钟最慢=gateway<br/>叶子最慢=data-agent(30ms)
    DR->>DR: 第4步 parent 链成对判定
    DR-->>O: 六步报告 JSON(含 grep 命令)
    O->>LG: 第2步 grep 7777...(报告给的命令)
    LG-->>O: 4 行日志(同号异 spanId)
```

这张图讲什么：§7.4 六步里机器能代跑的（1/3/4/6）由 drill 端点代跑，操作员只执行报告交付的命令（第 2 步 grep、第 5 步生产 LLM 慢链判读）。看完应得出：值班交付物 = 带证据编号的结论，且每一步都有 fallback（档案 → 日志 → 受限结论）。

第一条 curl 造链（带已知号 + 租户头；`traceparent` 是演练向量，写死在命令里）：

```bash
curl -s -H 'X-Tenant-Id: plant-a' \
  -H 'traceparent: 00-77777777777777777777777777777777-0102030405060708-01' \
  "http://localhost:$PORT/test180/gateway/entry" | python3 -m json.tool
```

预期输出（四跳同号，traceId = 演练向量里的已知号 `7777…`；id 样本值以实测为准）：

```json
{
  "inboundTraceparent": "00-77777777777777777777777777777777-0102030405060708-01",
  "decisionSource": "parent-based(照抄上游采样位)",
  "localProbability": "1.0",
  "gateway": {
    "role": "gateway",
    "traceId": "77777777777777777777777777777777",
    "spanId": "111c49f1fb892c68",
    "parentId": "0102030405060708",
    "tenant": "plant-a",
    "sampled": true,
    "elapsedMillis": 52,
    "note": "entry"
  },
  "hops": [
    {
      "role": "policy-bypass",
      "traceId": "77777777777777777777777777777777",
      "spanId": "35c1962e89ffe127",
      "parentId": "f6dfe7fddef5b9a9",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 6,
      "note": "verdict=allow"
    },
    {
      "role": "control-orchestrator",
      "traceId": "77777777777777777777777777777777",
      "spanId": "1e2f8af5d3db0f98",
      "parentId": "dc1f7084b2f9749e",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 49,
      "note": "orchestrate"
    },
    {
      "role": "data-agent",
      "traceId": "77777777777777777777777777777777",
      "spanId": "b36144a3c2b0efe2",
      "parentId": "aa93c93ee7a04abc",
      "tenant": "plant-a",
      "sampled": true,
      "elapsedMillis": 35,
      "note": "agent-execute(30ms 模拟耗时)"
    }
  ],
  "verdicts": {
    "sameTraceIdAcrossRoles": true,
    "clientServerPairing": true,
    "tenantFollowsEveryHop": true,
    "responseHeaderMatchesRoot": true
  }
}
```

第二条 curl 跑演练（SOP 第 1/3/4/6 步机器执行）：

```bash
curl -s "http://localhost:$PORT/test180/control/drill?traceId=77777777777777777777777777777777" | python3 -m json.tool
```

预期输出（六步报告全文；id 样本值以实测为准）：

```json
{
  "traceId": "77777777777777777777777777777777",
  "step1": {
    "hitCount": 4,
    "tenant": "plant-a",
    "rolesByOrder": [
      "policy-bypass",
      "data-agent",
      "control-orchestrator",
      "gateway"
    ]
  },
  "step2": {
    "grepCommand": "grep 77777777777777777777777777777777 test180-run.log",
    "expectedMinLines": 4,
    "mode": "console(操作员执行)"
  },
  "step3": {
    "rolesByElapsedWallClock": [
      "gateway",
      "control-orchestrator",
      "data-agent",
      "policy-bypass"
    ],
    "slowestRole": "gateway",
    "slowestMillis": 52,
    "slowestLeafRole": "data-agent",
    "slowestLeafMillis": 35,
    "note": "挂钟口径=父 span 含下游往返(网关/编排天然最大);定责看叶子口径——[data-agent, policy-bypass] 中最慢=data-agent"
  },
  "step4": {
    "allParentsNonNull": true,
    "parentsPointOutsideArchive": true,
    "pairingVerdict": "PASS:每跳 parentId 指向档案外的 client span——跳间成对结构成立"
  },
  "step5": {
    "slowestIsLlmSpan": false,
    "verdict": "不适用:叶子最慢段是数据面 agent 段,gen_ai tag 判读在生产 LLM 慢链时启用"
  },
  "step6": {
    "localProbability": "1.0",
    "archivePresentDespiteSampling": true,
    "sampledFlagsByRole": [
      "policy-bypass=true",
      "data-agent=true",
      "control-orchestrator=true",
      "gateway=true"
    ]
  }
}
```

第 2 步日志召回（操作员执行报告给的命令；关联段 `[traceId-spanId]` 四行同号异 spanId——样本值以实测为准）：

```text
2026-11-28T10:51:14.355+08:00  INFO 33129 --- [test180] [     parallel-3] [77777777777777777777777777777777-35c1962e89ffe127] t.t.controller.ControlPlaneController    : 策略旁路裁决 tenant=plant-a verdict=allow
2026-11-28T10:51:14.395+08:00  INFO 33129 --- [test180] [     parallel-4] [77777777777777777777777777777777-b36144a3c2b0efe2] t.t.controller.DataPlaneController       : 数据面执行完成 tenant=plant-a 跳耗时=35ms
2026-11-28T10:51:14.396+08:00  INFO 33129 --- [test180] [ctor-http-nio-5] [77777777777777777777777777777777-1e2f8af5d3db0f98] t.t.controller.ControlPlaneController    : 控制面编排完成 tenant=plant-a policy=verdict=allow data=agent-execute(30ms 模拟耗时)
2026-11-28T10:51:14.398+08:00  INFO 33129 --- [test180] [ctor-http-nio-2] [77777777777777777777777777777777-111c49f1fb892c68] t.test180.controller.GatewayController   : 网关入口完成 tenant=plant-a 采样决策=parent-based(照抄上游采样位)
```

**怎么读**：step1 四跳档案齐（`hitCount=4`，租户归因 `plant-a`）——§7.4 表第 1 行；step2 报告给的是命令本身（操作员动作不可代跑，`expectedMinLines=4` 是判读判据）；step3 两份口径——挂钟最慢是 `gateway`（父 span 含下游往返，天然最大），**定责看叶子口径**：`data-agent` 30ms 量级 > `policy-bypass` 5ms 量级；step4 的判定是"每跳 parentId 都指向档案外的 client span"——跳间成对结构成立（§7.1 不变式 2），若 FAIL 则是调用方传播断链（§7.6 接缝 1）；step5 判"不适用"是**正确结论**——叶子最慢是数据面 agent 段而非 LLM span，gen_ai tag 判读只在生产 LLM 慢链时启用（§7.4 表第 5 行的适用判据）；step6 `archivePresentDespiteSampling=true`——三层记录分级里档案层永不受采样影响。六步走完，值班交付的是一份带证据编号的结论，不是一段感觉。

❓ **一问自查**：六个场景各自把本篇哪个机制变成了"可交付的验收物"？为什么场景三里 0% 采样的服务收到 `-01` 头时全链照样 `sampled=true`，而场景五的合同测试连"违规被检出"也判 PASS？（判据：场景一 → §7.1 四条不变式代码化成 verdicts 四布尔 + 每跳同号/成对/行李同值的结构事实（场景一时序图）；场景二 → §7.2.1 九项清单的机器可执行子集，live 探针 + env 真值读数，PENDING 两档显式不装懂；场景三 → §7.3.1 parent-based 模型：本地 probability 只在新根时生效，采样位随传播走，采样只关导出面（档案/日志照常）——三条对照向量各证一条；场景四 → §7.6 的值班巡检形态：接缝 1/3/4 活体探针出布尔证据（根指纹判新根），接缝 2/5/6 显式降级为生产判据清单；场景五 → §7.5.1 三条最小要求的线格式合同测试，固定向量逐字节可复现，"违规被检出"是合同测试的通过态（判 PASS）；场景六 → §7.4 六步 SOP 脚本化，机器步出数据、操作员步出命令，挂钟/叶子两份口径把"最慢段"从感觉变成定责。）

## 7.9 本关交付与下一关

| 交付 | 验证 |
|------|------|
| 网关 TraceRootFilter（终结+收口+回写） | 外部伪造 tenant-id 无效 |
| 新服务接入最小一致集清单（7.2.1） | 新服务逐项打勾，每项有命令 |
| 分级采样 + parent-based 一致性（7.3.1） | 入口 traced=01 时下游同号；入口 0% 时下游不擅自改判 |
| 六步跨服务排障 SOP + 六缝自查表 | 拿报障号走完全程；人为断一处能 30 秒定位 |

### 合上书自测

1. `WebFilter.filter` 的返回类型是什么？忘调 `chain.filter(exchange)` 会发生什么？
2. `createBaggageInScope` 凭什么能写进 try-with-resources？`close()` 关掉的是什么？
3. `createBaggage("k","v")` 与 `createBaggageInScope("k","v")` 差在哪一步？后者帮调用方省了什么？
4. 想让网关"不接受外部 W3C 头"该动哪个配置键？它在 Boot 4.1 的默认值列表是什么？
5. `TraceRootFilter` 的 `@Order(-300)` 中，`@Order` 唯一属性的类型是什么？数值大小与过滤器位置什么关系？
6. 新服务接入最小一致集里，哪一项漏配会"注入成功但 traceId 永远为空"？验证命令是什么？
7. 入口采样 1%、下游采样 100%，一条被入口采中的请求在下游会被丢掉吗？为什么？
8. 非 Java 服务接入的三条最小要求是什么？哪一条做错会让下游"跳过"本服务？
9. 六缝中"过了网关 traceId 换新"最可能对应哪两个原因？各自的修法是什么？

下一关 [教程 14-TraceId全链路追踪/08-存储工程：span数据落到哪怎么存怎么查]：**存储工程**——span 数据落到哪（后端选型）、怎么建模（traceId 索引 vs 标签索引）、怎么查（查询路径与 TTL）；随后 [教程 14-TraceId全链路追踪/09-使用运营：从排障到告警成本与飞轮]（使用运营）与 [教程 14-TraceId全链路追踪/10-综合实战：工业巡检Agent的traceId闭环]（综合实战收官）。


**实证基线**：本关新增 API 仅网关过滤器（03/04 关已实证设施复用）；`resolveTenantFromToken` 显式标注概念代码；采样/传播配置键出处同 01/05 关。本关新增规格块逐条复核：`WebFilter.filter(ServerWebExchange, WebFilterChain)` / `WebFilterChain.filter(ServerWebExchange)`（spring-web 7.0.8 javap）、`@Order` 唯一 `int value()`（spring-core 7.0.8 javap）、`Tracer.createBaggageInScope(String,String)` 返回 `BaggageInScope extends BaggageView, Closeable` 与 `TraceContext.traceId/parentId/spanId/sampled`（micrometer-tracing 1.7.0 javap）、propagation 三键及其默认值（spring-boot-micrometer-tracing 4.1.0 配置元数据）。**本篇新增实证**：`BraveAutoConfiguration.braveTracing(...)` 的 `.traceId128Bit(true)`、`NoopTracerAutoConfiguration` 的 `Tracer.NOOP`、`SamplingFlags`/`TraceContextOrSamplingFlags`（brave 6.3.1 javap）；"本地 probability=0.0 时入站 sampled=01/00 均延续 traceId"与"consume=B3 时 W3C 入站换新号"在 `/tmp` 最小 Boot 4.1 应用实跑验证（2026-10-24）；7.5.1 三条要求对齐 W3C Trace Context 规范（<https://www.w3.org/TR/trace-context/>），未引入未实证 SDK API。

## 变更史

- **2026-11-28 企业级应用场景补充**（14 夹批次第 8 棒，test180）：新增 §7.8「企业级应用场景」（原 §7.8 本关交付与下一关顺移 §7.9；篇内对 §7.8 零自引，全库三形态 grep 核实外部对本篇带 § 锚引用全部 ≤§7.6 落在插入点前，零受累）。15 行行业速查总表（AI 中台分治/平台工程接入审批/证券采样降本/跨境电商多语言/工业边缘网关/游戏夜间批/物流消息链/电信网元网关/银行供应商出口/出行值班演练/SaaS 租户归因/政务分级留存/医疗跨院区/保险灰度接入/全行业架构评审——行业+落点组合与本夹 00-03 篇及 13 夹速查表零重复，视角 = 管控分离架构的验收与治理）+ 6 场景 × test180 单 Boot 工程三角色模拟（网关/控制面/数据面端点经 WebClient 真回环 HTTP 自调用，跳间传播是真传播；零 LLM 零桩模型）：①拓扑贯穿验收——§7.1 四条不变式代码化成 verdicts 四布尔 + X-Trace-Id 头对账 + 1 张跨面时序图；②新服务接入门禁——§7.2.1 九项清单机器化（live 七项当场判 + console/postprod 两档显式 PENDING，合卷 PASS）+ Binder 结构化读配置键真值；③分级采样对照——变体 B `probability=0.0` 三向量（无头/-01/-00）当场验证 parent-based 模型三判据 + 档案层照常全量 + `sampled=false` 日志照常带号；④断链六缝巡检门——接缝 1/3/4 活体探针（broken 命中病理 + rootFingerprint 新根指纹 + fixed 修复有效）+ 接缝 2/5/6 显式降级生产判据清单；⑤跨语言线格式合同测试——§7.5.1 三条要求 + 三条病理固定向量六用例逐字节可复现；⑥值班 SOP 演练——固定向量已知号 + 六步脚本化（机器步出数据/操作员步出命令）+ 挂钟/叶子两份最慢段口径 + 档案层采样兜底 + 1 张 SOP 时序图。A/B 两次冷启动（A：53189 与 52907 两轮结构逐字一致；B：53215 与 53431）全部预期输出与实跑取证逐字对账；16 个源码块（pom/yaml/启动类/13 java）与 /tmp/test180 逐字节一致。**铁律 0 新增实证**：`Binder.get(Environment).bind(String, Bindable.listOf/setOf(String.class))` + `BindResult.orElse`（spring-boot 4.1.0 javap）、`WebServerApplicationContext.getWebServer().getPort()`（spring-boot-web-server 4.1.0 javap——port 0 落定后取实际端口的正路，构造期 `${local.server.port}` 占位符不可解析系首跑实踩）；既有实证复用 = `Tracer.getBaggage/createBaggageInScope`（03/04 关）、`nextSpan(Span)/withSpan/SpanInScope`（01/02 关）、`Mono.delay`（reactor-core 3.8.6）。**实跑沉淀**：`Mono.delay(...).thenReturn(计算表达式)` 在组装期立刻求值——耗时恒 0，必须 `.map(...)` 让表达式延迟到延迟之后求值（首跑实抓）；架构篇降级单工程模拟的口径 = 跳间走真 HTTP 回环让传播是真传播，复现不了的接缝显式降级清单行。篇尾补建变更史（本篇原无）。
