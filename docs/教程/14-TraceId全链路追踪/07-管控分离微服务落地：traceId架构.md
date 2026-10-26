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

## 7.8 本关交付与下一关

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
