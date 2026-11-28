# 综合实战：工业巡检 Agent 的 traceId 闭环

> **定位**：系列终章。把 00-07 关的能力按**工业节奏**串成一条完整可运行的链：一次车间巡检问答，从用户提问 → traceId 生成 → Baggage 带租户 → 工具远程调用 → 档案落库 → SSE 时间线 → 用户报障 → 按号排障——全链路同一个 traceId 闭环。本文是"总装车间"，新代码只有把零件接起来的编排层。篇末另给三份收官工件：**入口到出口的验收清单**（10.4.1）、**三类故障演练剧本**（10.4.2）、**全夹 11 篇知识地图**（10.11）。
>
> **读者画像**：完成 00-09 全部动手实验，要一次看全"这堆零件怎么协作"。
>
> **前置阅读**：本系列 00-09 全部；[教程 05-SpringAI核心机制/04-Agent状态管理]（同载体的观测闭环，本文是其 traceId 专线版）。


## 10.1 场景与验收标准

场景：车间值守工程师在页面问"现在几点了，帮我记录巡检时间"（TimeTool 载体，教程 13-Observation可观测 系列铁律：工具只留 TimeTool）。量化验收（对应企业级项目规范）：

| 验收项 | 指标 | 验证方法 |
|--------|------|---------|
| 同号率 | 日志/响应头/SSE/档案四处 traceId 一致率 100% | 10.4 端到端验证剧本 + 10.4.1 逐项清单 |
| 报障闭环 | 拿 X-Trace-Id 从档案+日志+span 三处召回 | 07 关 SOP 六步 |
| 断链率 | 工具→远程调用段 parentId 正确衔接 100% | 01 关拼树法 |
| 采样分级 | 错误链必留（错误注入实验） | 7.3 策略表 |

## 10.2 全链路时序：一次巡检问答的 traceId 旅程

```mermaid
sequenceDiagram
    participant U as 工程师(浏览器)
    participant GW as WebFilter 链
    participant CC as ChatClient
    participant TT as TimeTool
    participant BE as /backend/time
    participant AR as TraceArchiveRecorder
    participant SSE as /trace/events
    U->>GW: POST /chat（X-Tenant-Id: plant-b）
    Note over GW: 根 span 生成 traceId<br/>TenantBaggageFilter 装行李
    GW->>CC: 对话（traceId 已在 MDC/Context）
    CC->>TT: 工具调用（span=spring.ai.tool）
    TT->>BE: WebClient（traceparent 过河）
    Note over BE: 子 span parentId=client span
    BE-->>TT: serverTime
    TT-->>CC: 结果
    CC-->>GW: 回答
    par 记录通道
        GW->>AR: 档案落库（traceId+tenant+工具+耗时）
    and 展示通道
        SSE-->>U: 时间线事件（各阶段+traceId）
    end
    GW-->>U: 200 + X-Trace-Id 响应头
```

## 10.3 零件清单（全部来自前序各关，同构复用）

> **与 13 夹综合实战的关系**：若你做完了 [教程 13-Observation可观测/12-综合实战：工业巡检Agent可观测闭环]，**那个工程就是本关的起点**——它总装的四条观测出口（AgentEventCollector/TokenCostHandler/ShiftConvention/ToolAuditFilter）原样在线，本关往同一条管线里并 traceId 专线（下表零件标注的关卡号是 14 复自己的关卡；13 夹同位置的零件已在盘上，跳过重复步骤即可）。没做 13/12 也无妨，本关自足。

| 零件 | 文件 | 关卡 |
|------|------|------|
| tracing 依赖+全采样 | pom 两坐标 + yaml | 00/01 |
| TimeTool（Tracer+WebClient 版） | `tools/TimeTool.java` | 05 |
| 下游回显端点 | `controller/BackendController.java` | 05 |
| 租户行李 | `obs/TenantBaggageFilter.java` | 03 |
| traceId 回写 | `obs/TraceIdResponseFilter.java` | 04 |
| 档案三件套 | `obs/TraceArchive*.java` + `controller/ArchiveController.java` | 04 |
| SSE 时间线 | `obs/AgentEventCollector.java` + `controller/TraceEventController.java` | 06 |
| Reactor 自动传播 | `ApplicationDemo01` Hooks | 03 |

**新增的唯一文件**：巡检编排端点——把"对话 + 档案记录 + 耗时统计"组装起来（完整文件）：

```java
// src/main/java/demo/demo01/controller/InspectionController.java（本关完整版，终章唯一新增）
package demo.demo01.controller;

import demo.demo01.obs.TraceArchiveRecorder;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;

@RestController
public class InspectionController {

    @Autowired
    private ChatClient chatClient;

    @Autowired
    private TraceArchiveRecorder recorder;

    @Autowired
    private Tracer tracer;

    // 巡检问答入口：POST /inspect（form: message）
    @PostMapping(value = "/inspect", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Record> inspect(String message) {
        long begin = System.nanoTime();
        List<String> tools = new java.util.concurrent.CopyOnWriteArrayList<>();
        return chatClient.prompt()
                .user(message == null ? "现在几点了" : message)
                .call()
                .content()
                .map(answer -> {
                    long totalMillis = (System.nanoTime() - begin) / 1_000_000;
                    // ★ 工具清单演示固定值；生产由 AgentEventCollector 的 TOOL 事件汇聚
                    tools.add("getCurrentTime");
                    // ★ 档案：traceId 此刻仍在链路内可读（map 阶段同链路上下文）
                    recorder.record(message, tools, totalMillis).subscribe();
                    return new Record(answer, tracer.currentSpan() == null
                            ? "no-trace" : tracer.currentSpan().context().traceId(), totalMillis);
                });
    }

    record Record(String answer, String traceId, long elapsedMillis) {}
}
```

> 风格说明：`record(...).subscribe()` 为 demo 简写；严格响应式写法应将档案记录并入主链（`record(...).then(Mono.fromSupplier(...))`），避免 subscribe 脱离背压管理——工程评审时按 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门] 的链式规范整改。

## 10.4 端到端验证剧本（照抄可跑）

```bash
# 0) 后台先开 SSE（展示通道）
curl -N "http://localhost:8080/trace/events" > /tmp/sse.log &

# 1) 发起巡检问答
TID=$(curl -si -X POST "http://localhost:8080/inspect" \
  -H "X-Tenant-Id: plant-b" \
  -d "message=现在几点了，帮我记录巡检时间" \
  | tee /tmp/resp.txt | grep -i '^x-trace-id' | tr -d '\r' | awk '{print $2}')
echo "报障号=$TID"

# 2) 档案通道
curl -s "http://localhost:8080/archive/list?traceId=$TID"

# 3) 展示通道
grep "$TID" /tmp/sse.log

# 4) 日志通道（启动时若重定向了日志文件则 grep 文件，否则翻控制台）
grep "$TID" logs/demo01.log
```

**通过标准**：①②③④ 四处出现同一个 `$TID`——闭环达成。这就是 8.1 验收项"同号率 100%"的实测方法。

### 错误注入实验（验收采样分级）

把 `/backend/time` 临时改抛 500（BackendController 加 `throw new RuntimeException("injected")` 分支），重复上述剧本：档案里该条记录仍在（档案全量）、日志 traceId 可召回、span 端错误链被强制保留（7.3 高价值层）——三层记录在故障态的一致性，就是 07 关 SOP 可靠性的来源。

### 10.4.1 验收清单：从入口到出口逐项勾选

10.4 的剧本验证"四处同号"，这张清单把验收拆到**每个环节都可独立打勾**。上线前逐项过，任何一项失败都先按"失败先查"定位，不要跳项。

| # | 验收项 | 操作/命令 | 通过判据 | 失败先查 |
|---|--------|-----------|---------|---------|
| 1 | traceId 生成 | 发一次 `/inspect`，看响应头与控制台 | 32 位 hex、非全零；在入口临时打印 `currentSpan().context().parentId()` 应为 `null`（或 APM 瀑布图根节点无父） | 00 关 0.6 第 1 行（依赖/Noop） |
| 2 | 跨服务传播 | `curl` 后看 `/backend/time` 的回显（traceparent + B 侧 traceId；需要时在 B 侧临时打印 `parentId`） | B 侧 traceId = 根 traceId；B 的 server span parentId = A 的 client spanId | 07 关 7.6 接缝 1/6；05 关断链表 |
| 3 | 日志落号 | `grep "$TID" logs/demo01.log`（或控制台） | 入口、ChatClient、工具、下游四类日志都能召回 | 00 关 0.6 第 3 行（pattern） |
| 4 | 响应头回写 | `curl -si` 看 `X-Trace-Id` | 响应头值 = `$TID` | 04 关 4.1（过滤器顺序/取值时机） |
| 5 | SSE 时间线 | `grep "$TID" /tmp/sse.log` | 各阶段事件都带同一个 traceId | 06 关 6.3（事件契约/传播） |
| 6 | 档案落库 | `/archive/list?traceId=$TID` | 命中一条，含 tenant/工具/耗时 | 04 关 4.3（记录时机/订阅） |
| 7 | 可查 | APM 按 `$TID` 查瀑布图；无 APM 时用日志+档案 | 能定位到最慢 span 与根因服务 | 00 关 0.6 第 2 行（采样/导出） |
| 8 | 可告警 | 触发一次错误链，看告警载荷 | 告警带"代表 traceId"，点开即达瀑布图 | 09 关 9.2.1（规则缺代表号） |
| 9 | 可回放 | 用档案 + 采样 span 还原"问了什么/调了什么/多慢/错在哪" | 能按旧 traceId 找到完整现场，形成回放样本 | 04 关 4.4 / 09 关 9.5（留存/抽样） |
| 10 | 安全与留存 | 检查 span attributes 无密钥/PII；确认热/温/冷留存策略 | 无密钥、PII 已脱敏、TTL 生效 | 04 关 4.4 / 09 关 9.3.1 |

> 第 7 项在"零额外安装"的学习态可以标 `N/A`（没有 APM 后端），但**必须在验收记录里注明"当前仅有日志+档案两条通道"**——否则上线后会误以为"有 trace 系统"。

### 10.4.2 故障演练剧本：三项必做

验收清单验证"正常态"，演练验证"故障态"。三项演练都不改业务代码（A/B 纯配置，C 用临时注入），做完恢复配置/代码并在记录里留 traceId。

**演练 A：人为断链（验证"换新号"能被发现）**

- **操作**：给下游服务（或同一应用的第二实例）加启动参数 `--management.tracing.propagation.consume=B3`，让它只认 B3、不认 W3C；再发一次 `/inspect`。
- **预期现象**：根 traceId 不变；`/backend/time` 回显的 `traceparent` 仍在，但 B 侧 traceId 变成一个全新值，日志出现两棵树；档案仍只有根 TID 一条。
- **排查路径**：先看 B 侧回显的 `traceparent` 是否为空 → 有头但 traceId 换新，查 `consume` 白名单（本演练就是它）→ 若头为空，查客户端是否 `new WebClient()`（07 关 7.6 接缝 1/6）→ 修好后 B 侧 traceId 应与根一致。
- **恢复**：去掉 `consume` 覆盖（回到默认 `[W3C,B3,B3_MULTI]`）。

**演练 B：采样 0（验证"日志有号 ≠ APM 有链"）**

- **操作**：`--management.tracing.sampling.probability=0.0` 重启，重复 10.4 剧本。
- **预期现象**：日志/响应头/SSE/档案四处仍同号；APM 端查不到 span；若告警依赖的是**从 span 派生的指标**（如 Collector 的 spanmetrics），这类告警也不会触发；应用侧 Micrometer 指标（如 `http.server.requests`）不受采样影响、照常存在。
- **排查路径**：`/actuator/env/management.tracing.sampling.probability` 确认值（显式设 0.0 才会出现在 env；404 = 未设置、默认 0.1）→ 看 `traceparent` 的 sampled 位（应为 `00`）→ 区分"未生成"（日志无号）与"未导出"（日志有号、APM 无链）——后者就是采样，不是埋点坏了（00 关 0.6 第 2 行）。
- **恢复**：改回 `1.0`（学习态）或生产分级值。

**演练 C：下游超时（验证错误传播与档案兜底）**

- **操作**：临时给 `/backend/time` 加 3 秒延迟（例如 `Mono.delay(Duration.ofSeconds(3)).thenReturn(...)`），并把工具侧超时压到 500ms（概念配置，按你的 WebClient 超时实现）；发一次 `/inspect`。
- **预期现象**：工具 span 先报错（`error` 事件 + 异常 tag）；ChatClient/根 span 时长被拖到超时附近并冒泡 error；档案仍落一条（档案全量）；SSE 出现错误阶段；日志四处同号。
- **排查路径**：瀑布图找**时间最早、层次最深**的 error span（工具）→ 看根 span 的 error 是否只是冒泡 → 核对超时配置与下游实际延迟 → 沿 parentId 确认"慢"发生在等待段而不是本地 CPU。
- **恢复**：移除延迟与临时超时配置。

**演练记录模板**（一项一行，进运维台账）：`日期 | 演练项 | 预期 | 实际 | 代表 traceId | 暴露的缺口 | 修复 owner`。三项演练每季度至少各做一次——**只做正常态验收的团队，故障态第一次翻车往往就是生产事故**（10.7 补刀）。

## 10.5 系列总复习表（一张表带走十一关）

| 关卡 | 核心能力 | 一句话心法 |
|------|---------|-----------|
| 00 最小闭环 | 依赖+自动 MDC | Boot 4 两坐标，日志免费长 traceId |
| 01 族谱 | 三 id 分工 | traceId 定链路，spanId 定操作，parentId 连树 |
| 02 编程模型 | 手动 span | startScopedSpan+try-with-resources 是铁律 |
| 03 Baggage | 属性随行 | 白名单出网、覆写防伪、tag-fields 防基数 |
| 04 记录 | 三通道 | 响应头给用户、日志给机器、档案给审计 |
| 05 传播 | traceparent | 自动装配 Builder 才带行李，断链查五表 |
| 06 展示 | SSE 时间线 | 事件带 traceId，报障前移到用户侧 |
| 07 微服务 | 架构不变式 | 网关唯一根、baggage 收口、分级采样 |
| 08 存储工程 | 落地与存储 | 建模定查询：traceId 索引列+低基数标签列+分区 TTL |
| 09 使用运营 | 价值兑现 | 指标打天下、trace 做深潜；采样-留存-成本三角 |
| 10 实战 | 闭环 | 四处同号 + 六步 SOP + 故障态一致 + 验收清单 + 三演练 |

> 逐篇的"深水区"与"卡住先跳"见篇末 10.11 全夹知识地图。

## 10.6 架构师下一步（走出本系列）

- **导出与后端**：本系列刻意零额外安装（教程 13-Observation可观测 系列偏好）；生产接 Zipkin/Tempo 只加 `spring-boot-starter-zipkin`（05 关已给内部结构）+ endpoint 配置，代码零改——[教程 18-调优实战与方法论]。
- **gen_ai 语义约定**：LLM span 的模型/token tag 与 OTel 语义约定对齐，[教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]（gen_ai 标签）与 [教程 16-评估与可观测生态]。
- **评估闭环**：档案积累的 traceId 数据是离线评估样本来源（trace 抽样回放 → Prompt/工具优化 → 灰度验证），接 [教程 数据飞轮] 主题。
- **项目演练**：把本系列能力带入 [项目 05-对话机器人平台]（拆分+管控分离主战场）与 [项目 09-智能运维AIOps平台]（traceId 是 AIOps 自身的排障语言）。

把本系列的四条记录通道放进生产视角，就是一条"采集 → 判定 → 存储/告警"的 trace 数据管道——每条数据按走向分流：正常链抽样进存储，错误链/慢链强制保留，命中规则的上告警，最后都汇入按号排障：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph 采集["采集层（本系列四通道）"]
        L["日志行<br/>traceId MDC 占位"]
        H["响应头 X-Trace-Id"]
        S["span 树<br/>内存/可导出"]
        A["档案 TraceArchive"]
    end
    L --> Q{"每条数据的走向判定"}
    H --> Q
    S --> Q
    A --> Q
    Q -->|"正常链：抽样留存"| ST["存储层<br/>traceId 索引列 + 低基数标签列<br/>分区 + TTL（08 关）"]
    Q -->|"错误链/慢链：高价值层必留"| ST
    Q -->|"命中告警规则：错误率/SLO 超标"| AL["告警<br/>报障号即 traceId（09 关）"]
    ST -->|"按号排障"| SOP["六步 SOP 召回<br/>日志+档案+span 三处同号"]
    AL --> SOP
```

## 10.7 常见误区（终章补刀）

- **"闭环"只验证了正常态**：10.4 的错误注入与 10.4.2 的三项演练不做，故障态第一次翻车就是生产事故。
- **demo 代码直接上生产**：`subscribe()` 简写、内存档案库、全局多播 SSE 三处都是教学简化，10.3 均已标注生产替换点——按标注整改再出门。
- **以为 traceId 体系建完就一劳永逸**：新服务接入漏掉"最小一致集"（07 关 7.2.1）就是新盲区；把该表放进服务接入 checklist，CI 里用依赖检查守护（有无两坐标）。
- **验收只对"四处同号"**：同号只是入口，还要过 10.4.1 的"可查/可告警/可回放"三项，否则 trace 系统只是"有号可搜"，不是"可运营"。

## 10.8 企业级应用场景

> **本节做什么**：前文把"traceId 闭环"总装完成——全链路时序（§10.2）、九关零件清单（§10.3）、端到端剧本与"四处同号"验收（§10.4）、十项验收清单与三项演练（§10.4.1/§10.4.2）。这些都是**机制**；本节把它们装进真实企业的业务现场：**闭环在各行业的完整落地**——不是单点机制的重复演示，而是"定位 + 族谱 + 传播 + 记录 + 运营"的组合拳：制造业产线巡检的闭环总装、能源场站的值班排障 SOP、金融客服的故障态一致性审计、跨国电商作战室的分段耗时瀑布、政企等保的接入门禁、SaaS 租户支持的账本与优化 backlog。与 §10.9 的分工：那边回答"这类业务要不要建 traceId 闭环"的选型判断题，本节回答"决定建之后，闭环在各行业的现场怎么落"的行业现场题。
>
> **零 LLM 声明**：本篇 demo **零 LLM 依赖、零桩模型**——traceId 闭环长在 HTTP、日志、存储与运营层，工程里没有 ChatModel：巡检的"工具调用"由确定性内存编排扮演（受理 → 设备读数 → 汇总归档），九关机制原样在线。每个 demo 照抄即可独立运行。
>
> **随机值口径（本夹特化）**：traceId/spanId 是运行时随机 32/16 位 hex、端口随机分配、各段耗时毫秒值随实跑漂移——预期输出里一律写**样本值**并标注「以实测为准」，判据是「结构字段逐字一致 + id 是 32/16 位 hex + 布尔/结论一致」；结构性确定的部分（日志关联段 `[traceId-spanId]` 与行李槽位形态、`X-Trace-Id` 头、SSE 帧字段名、档案与排障 JSON 字段名、PASS/FAIL 与"闭环成立"类布尔结论）写原文。本批六次冷启动（端口 53344/53477/53586/53695/53754/53923，含正常态与故障态变体多轮）已对账：结构字段逐字一致、随机号各不相同。

### 10.8.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 制造·产线巡检 Agent | 车间值守对多台设备发起巡检，跨受理/点检/下游设备服务三层 | 单点机制各管一段：行李只管归因、传播只管过河，凑不成"从报障到归档一竿子到底" | 九关零件总装：行李 + 手动子 span + WebClient 传播 + 三通道 + SSE 四处同号（场景一） |
| 能源场站·值班排障 | 告警平台只报"场站 A 功率异常"，值班要 5 分钟内回放完整现场 | 告警不带号，回放靠人肉拼时间线，跨班交接即失传 | 告警带 traceId → 按号排障 SOP：档案 + 时间线 + 族谱三证一次召回（场景二） |
| 金融客服·合规审计 | 监管要"这条客服答复的完整动作链留档可回放" | span 分级采样后正常链不留 span，审计却要全量 | 档案永不采样（04 关）+ 故障态一致性：错误注入后档案仍在、错误链标红（场景三） |
| 跨国电商·大促作战室 | 大促夜多服务链互等，作战室要知道"慢在哪一段" | 只知整体慢，分不清网关/编排/下游供应商 | 分段耗时瀑布 + 最慢段机器判定（场景四） |
| 政企·等保验收 | 等保测评要"每个微服务链路埋点接入合规"逐项举证 | 十几个服务各接各的，口径漂移没人发现 | 最小一致集门禁接口化：一次 curl 出 PASS/FAIL 举证单（场景五） |
| SaaS·租户支持 | 大租户提工单抱怨慢，支持要答"慢在哪、影响多大、怎么改进" | 工单描述到不了链路层，耗时与故障无法按租户归因 | 工单报号 → 凭号定位 → 租户账本聚合 → 优化 backlog（场景六） |
| 轨道交通·AFC 票务闸机 | 一笔闸机交易跨车站/线路中心/清分中心三级 | 三级"各记各的账"，对不平不知断在哪级 | 同号贯穿三级 + 族谱三证定责（场景二的 SOP 跨级用法） |
| 海运港口·闸口/TOS 对接 | 外部拖车系统调闸口，联调要自证"你们的号我们接住了" | 口头承诺无凭据，联调会扯皮 | 回显端点交传播头原文 + 链路四件套当场自证（场景一的回显形态） |
| 石油天然气·管道巡线 | 巡线 App 上报异常，后端分析链路一断就是黑盒 | 弱网区失败次数多，失败链恰恰最需要回放 | 错误链强制保留（分级采样高价值层）+ 档案兜底（场景三的故障态口径） |
| 医保结算平台·结算单追溯 | 一笔结算跨医院 HIS/医保核心/银行支付 | 对不平的结算单找不到"当时发生了什么"的凭据 | 档案按号归档 + 按租户（医院）圈查（场景六的账本形态） |
| 智慧园区·访客通行 | 访客预约-通行-离开全链，前台要给"到哪一步了"的可见进度 | 进度靠电话催，访客体验差还留不下审计底 | SSE 时间线推前台 + 档案审计留底（场景一展示通道的园区用法） |
| 快消·促销中台作战 | 多场活动并发抢同一批下游接口，活动方互相指责对方拖慢 | 无分段耗时，"谁拖慢"变成口水仗 | 瀑布分解按号举证（场景四的举证用法） |
| 汽车·车机 OTA 闭环 | 升级指令下发-车端执行-回执跨公网多跳 | 公网链路一断，"车端到底收没收到"说不清 | 网关唯一根 + traceparent 过河 + 降级归档（场景一/三的组合） |
| 保险·理赔全链追责 | 理赔跨受理/核保/支付三段 + 并行核算 | 追责时各段自证清白，拼不成一棵树 | span 树拼族谱（01 关拼树法）+ 档案全量留证（场景二的族谱口径） |
| 全行业·trace 体系运营体检 | 体系上线一季后：新服务接入漂移、采样策略老化没人管 | "建完就忘"——闭环退化成"有号可搜"，不是"可运营" | 接入门禁接口化（场景五）+ 十项验收与三项演练季度化（§10.4.1/§10.4.2 方法论） |

### 10.8.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一/三各一次巡检受理（故障态用 `fault` 参数注入，同一入口），场景二/四/五/六各一条查询 curl，全部走 HTTP、一次冷启全跑完。全部场景**零 LLM 依赖**：巡检编排是确定性内存逻辑，九关机制（自动装配、行李、手动 span、传播、三通道、SSE、SOP、门禁、账本）原样在线。验证出口有四种：**HTTP 响应头与 JSON 响应体**（curl 直接对账）、**控制台日志行**（看关联段与行李槽位）、**SSE 时间线帧**（replay 回放）、**档案/账本查询端点**（凭号召回）——四处互为证据。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test183`、启动类 `ApplicationTest183`、路由前缀 `/test183/**`、profile 名与配置文件名 `application-test183.yaml` 逐字一致；工程号本身可以换（本篇 = **test183**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 53754 (http)` 后执行 `export PORT=53754`，下文 curl 统一用 `http://localhost:$PORT/...`（53754 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test183/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + webclient + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test183/
    │   ├── ApplicationTest183.java                    # 启动类:挂 profile test183 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   ├── TenantBaggageFilter.java               # 公共件:行李上车站(03 关形态)——X-Tenant-Id 覆写式写入,doFinally 收口
    │   │   ├── TraceIdResponseFilter.java             # 公共件:通道一(04 关形态)——订阅时回写 X-Trace-Id 响应头
    │   │   └── WebClientConfig.java                   # 公共件:传播版客户端(05 关形态)——出站自动注入 traceparent/行李头
    │   ├── controller/
    │   │   ├── InspectionController.java              # 场景一/三:巡检受理入口(编排交给 service)
    │   │   ├── DeviceBackendController.java           # 场景一:下游设备服务回显端点 + fault 错误注入口
    │   │   ├── TimelineController.java                # 场景一:SSE 时间线出口(06 关形态)
    │   │   ├── TroubleshootController.java            # 场景二:凭号排障 SOP 机器判定端点
    │   │   ├── WaterfallController.java               # 场景四:分段耗时瀑布端点
    │   │   ├── OnboardCheckController.java            # 场景五:最小一致集门禁端点
    │   │   └── TenantLedgerController.java            # 场景六:租户账本端点
    │   └── service/
    │       ├── InspectionService.java                 # 场景一:巡检编排(行李读 + 手动子 span + WebClient + 档案 + 时间线)
    │       ├── TraceArchive.java                      # 公共件:档案通道(04 关形态)+ 分段耗时账本
    │       └── TimelineHub.java                       # 公共件:Sinks replay(64) 广播 + 按号分组留查面(06 关形态)
    └── resources/
        └── application-test183.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test183</artifactId>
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
        <!-- WebFlux 栈:HTTP 出口(响应式栈,非 MVC);server span 由 WebFlux 观测自动挂 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- WebClient.Builder 自动装配独立模块(Boot 4.1 拆分):webflux starter 不带它,
             缺这条传播版 WebClient Bean 起不来——跨服务传播闭环的命门依赖(05 关同款) -->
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
        <!-- ② Boot 4 拆分出来的 tracing 自动装配模块(Boot 3 时代不存在):BraveAutoConfiguration 等 -->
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
    name: test183

logging:
  pattern:
    # 自定义 console pattern:关联段 [%X{traceId:-}/%X{spanId:-}] + 行李槽位 {tenant=...} 都渲染进行首——
    # 默认 pattern 只渲染 [traceId-spanId],行李值进了 MDC 也不显示;要不要上屏由 pattern 决定(03 关口径)
    console: "%d{HH:mm:ss.SSS} %-5level [%thread] [%X{traceId:-}/%X{spanId:-}] {tenant=%X{tenant-id:-}} %logger{18} : %msg%n"

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 上报面,不影响 traceId 生成、日志关联段与行李传播
      probability: 1.0
    baggage:
      remote-fields:      # 跨服务随 HTTP header 出门的行李白名单:租户随行到下游设备服务
        - tenant-id
      correlation:
        enabled: true     # baggage 进 MDC
        fields:           # tenant-id 进 MDC 槽位,配合上面的 console pattern 上屏
          - tenant-id
      tag-fields:         # tenant-id 同时转印为当时在场 span 的 tag(03 关实测:转印发生在写入瞬间)
        - tenant-id
```

启动类全文：

```java
// test/test183/ApplicationTest183.java —— 启动类:挂 profile test183,与 application-test183.yaml 逐字自洽
package test.test183;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test183 全部子包:config/controller/service 全被收进来
public class ApplicationTest183 {

    public static void main(String[] args) {
        // WebFlux 必配(00 关同款):不开它,server span 不会随 Reactor Context 传到业务方法,
        // 编排链里的 currentSpan()、行李作用域、跨算子的日志关联段全部失灵——闭环的第一道闸
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest183.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test183");
        app.run(args);
    }
}
```

构建与启动（后续场景的变体都从这条命令出发）：

```bash
cd test183
mvn clean package -DskipTests
java -jar target/test183-1.0-SNAPSHOT.jar 2>&1 | tee test183-run.log
```

预期输出（启动五行节选，时间戳/pid/端口以实测为准；注意方括号里渲染成 `/`、行李槽位渲染成 `{tenant=}`——启动线程（main）上没有活跃 span 与行李，**插槽在、号不在**，与 00 关 0.6 第 3 行同一形态）：

```text
10:58:14.036 INFO  [main] [/] {tenant=} t.t.ApplicationTest183 : Starting ApplicationTest183 v1.0-SNAPSHOT using Java 21.0.11 with PID 34673 (/private/tmp/test183/target/test183-1.0-SNAPSHOT.jar started by xiaoqi in /private/tmp/test183)
10:58:14.038 INFO  [main] [/] {tenant=} t.t.ApplicationTest183 : The following 1 profile is active: "test183"
10:58:14.672 INFO  [main] [/] {tenant=} o.s.b.a.e.w.EndpointLinksResolver : Exposing 1 endpoint beneath base path '/actuator'
10:58:14.785 INFO  [main] [/] {tenant=} o.s.b.r.n.NettyWebServer : Netty started on port 53754 (http)
10:58:14.789 INFO  [main] [/] {tenant=} t.t.ApplicationTest183 : Started ApplicationTest183 in 0.925 seconds (process running for 1.122)
```

**公共件先给全**（五个文件，六个场景共用；每个场景自己的端点在各自场景节给出）。前两件是过滤器——行李上车站与身份证发放台，每个请求都要过：

```java
// test/test183/config/TenantBaggageFilter.java —— 行李上车站(03 关 demo 同款形态):覆写式写入 + 格式闸门 + 固定哨兵
// 作用域跨请求存活:写入后挂到整条响应链上,响应收尾(doFinally)才关——
// try-with-resources 的"return 即关"形态在本桥接组合下到订阅期读点时值已被恢复(03 关实测),
// 所以读点在订阅期(编排层/出站注入)的链路必须用 doFinally 收口
package test.test183.config;

import java.util.regex.Pattern;

import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

@Component
@Order(-200)   // 早于业务过滤器与响应头过滤器执行:行李要先上车(晚于框架 tracing 过滤器,入站行李已提取在场)
public class TenantBaggageFilter implements WebFilter {

    /**
     * 兜底哨兵:输入非法/缺失时的固定常量——"行李没跟上"的可查询证据(03 关 3.4.2)。
     * 必须固定:动态值每来一个新值就长一条时间序列,兜底值自己变成基数事故
     */
    public static final String UNATTRIBUTED = "UNATTRIBUTED";

    /** 值格式闸门(03 关 3.5.3):小写字母/数字/连字符、1-32 位——拦格式注入,不过就降级哨兵,绝不原样透传 */
    private static final Pattern SAFE_TOKEN = Pattern.compile("^[a-z0-9-]{1,32}$");

    private final Tracer tracer;

    public TenantBaggageFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 覆写式取值:显式身份头(鉴权替身)→ 校验后覆写;没带头 → 保留提取的行李;都没有 → 固定哨兵
        String tenant = resolve(exchange, "X-Tenant-Id", "tenant-id", UNATTRIBUTED);

        // ★ 作用域句柄先不关——挂到响应链 doFinally 上统一收口:complete/error/cancel 都执行,断连也不漏关
        var tenantScope = tracer.createBaggageInScope("tenant-id", tenant);
        return chain.filter(exchange)
                .doFinally(signal -> tenantScope.close());
    }

    /** 双角色取值:带显式身份头走覆写;没带读当前行李(下游信任行李);都没有给固定兜底值 */
    private String resolve(ServerWebExchange exchange, String headerName, String baggageName, String fallback) {
        String raw = exchange.getRequest().getHeaders().getFirst(headerName);
        if (raw != null) {
            // 闸门:不过格式校验的输入降级为固定哨兵,不原样透传(03 关防线三)
            return SAFE_TOKEN.matcher(raw).matches() ? raw : fallback;
        }
        // 两级判空(03 关规格表):字段不存在返回 null;字段在但无值 get() 也为 null
        var existing = tracer.getBaggage(baggageName);
        String extracted = existing == null ? null : existing.get();
        return extracted == null || extracted.isBlank() ? fallback : extracted;
    }
}
```

```java
// test/test183/config/TraceIdResponseFilter.java —— 通道一(04 关完整版):把 traceId 回写进响应头 X-Trace-Id,
// 用户/值班从响应头读号报障——"报障号 = traceId"的协议出口
package test.test183.config;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

@Component   // 自动装配注册为 WebFilter;order 决定它相对行李过滤器(-200)的位置
@Order(-100)   // ★ 晚于行李过滤器(-200):行李先上车,再发身份证
public class TraceIdResponseFilter implements WebFilter {

    private final Tracer tracer;   // Tracer 由 Boot tracing 自动装配提供(Brave 桥的实现)

    public TraceIdResponseFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 组装期只把写头动作挂到订阅路径上——组装期与执行期隔着异步缝隙(WebFlux 常态)
        return chain.filter(exchange)
                // ★ transformDeferred:包装"订阅时"的下游 Mono——写头推迟到真正订阅那一刻,
                //   组装期还没有可读的链路上下文
                .transformDeferred(call ->
                        // ★ deferContextual:执行时借 Reactor Context 恢复链路上下文,
                        //   这一刻 currentSpan() 才稳定非 null(04 关订阅时机问题)
                        Mono.deferContextual(ctx -> {
                            Span span = tracer.currentSpan();
                            if (span != null) {
                                // 响应尚未提交,头还有机会补进去;号与日志关联段、档案落库的是同一个号
                                exchange.getResponse().getHeaders().add("X-Trace-Id", span.context().traceId());
                            }
                            // span 为 null(无观测/no-trace)时不写头——响应照常返回,只是没有号可报
                            return call;
                        }));
    }
}
```

```java
// test/test183/config/WebClientConfig.java —— 传播版客户端(05 关形态):必须取自自动装配的 Builder
// WebClientObservationAutoConfiguration 的定制器已把观测设施装进 Builder——
// 谁持有这支客户端,谁发出的请求就自动注入 traceparent 与行李头(跨服务传播的"去"方向)
package test.test183.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class WebClientConfig {

    /** 传播版客户端:自动装配 Builder 造出——出站请求自动注入 traceparent 与行李头(05 关前提 1 的"接线") */
    @Bean
    public WebClient propagatingWebClient(WebClient.Builder builder) {
        return builder.build();
    }
}
```

后两件是"档案 + 时间线"——记录通道（给审计）与展示通道（给用户）的数据底座：

```java
// test/test183/service/TraceArchive.java —— 档案通道(04 关形态)+ 分段耗时账本:一次巡检一行的粗粒度审计记录
// 字段都有消费方:排障用 traceId/族谱,合规用 tenant/status,运营看 segments——
// 内存实现是 demo 形态,生产替换点 = 08 关的存储建模(traceId 索引列 + 低基数标签列 + 分区 TTL)
package test.test183.service;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

@Component
public class TraceArchive {

    /**
     * 档案行契约:一次巡检一行。
     * 族谱三件套(rootSpanId/deviceSpanId/deviceParentId)是"断链率 0%"的审计凭据;
     * segments 是分段耗时账本(瀑布分解的数据源);degraded 标记故障态兜底(档案全量的证明)。
     * 单行总耗时 = segments 各段墙钟和(读侧聚合,不落字段)——账本口径固定,趋势才有意义
     */
    public record ArchiveRow(long seq, String traceId, String tenant, String device, String status,
                             boolean degraded, Map<String, Long> segments,
                             String rootSpanId, String deviceTraceId, String deviceSpanId,
                             String deviceParentId, String deviceTraceparentIn, String sampled, Instant archivedAt) {
    }

    /** 单行总耗时:segments 各段墙钟和(读侧聚合口径) */
    public static long totalOf(ArchiveRow row) {
        return row.segments().values().stream().mapToLong(Long::longValue).sum();
    }

    /** 内存档案库:key = traceId——"按号排障"的点查主键(04 关口径:档案永不采样) */
    private final ConcurrentHashMap<String, ArchiveRow> rows = new ConcurrentHashMap<>();

    /** 流水号:档案行的写入序号,巡检台账的展示键 */
    private final java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();

    /** 落档:同号覆盖写(demo 重跑安全);返回写入的档案行 */
    public ArchiveRow put(ArchiveRow row) {
        rows.put(row.traceId(), row);
        return row;
    }

    /** 凭号点查:排障 SOP 的档案通道召回 */
    public ArchiveRow find(String traceId) {
        return rows.get(traceId);
    }

    /** 按租户圈查:租户账本/成本归因的数据源 */
    public java.util.List<ArchiveRow> byTenant(String tenant) {
        return rows.values().stream().filter(r -> r.tenant().equals(tenant))
                .sorted(java.util.Comparator.comparingLong(ArchiveRow::seq)).toList();
    }

    /** 全量条数(自检用) */
    public int count() {
        return rows.size();
    }

    public long nextSeq() {
        return seq.incrementAndGet();
    }
}
```

```java
// test/test183/service/TimelineHub.java —— 展示通道(06 关形态):Sinks replay(64) 广播 + 按 traceId 分组留查面
// sink 管"实时推"(SSE 端点订阅),buffer 管"凭号回查"(排障/审计点查)——出口唯一,两种消费形态不打架
package test.test183.service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

@Component
public class TimelineHub {

    /** 时间线事件契约:Jackson 序列化进 SSE data 帧;字段名即前端契约 */
    public record TimelineEvent(String stage, String spanName, String message, String traceId, long elapsedMillis, Instant at) {
    }

    /** SSE 广播通道:新订阅者先回放最近 64 条再接实时——断线重连的时间线不丢(06 关 replay 形态) */
    private final Sinks.Many<TimelineEvent> sink = Sinks.many().replay().limit(64);

    /** 按 traceId 分组的留查面:凭号点查"那次巡检的时间线"(排障 SOP 的展示通道召回) */
    private final ConcurrentHashMap<String, List<TimelineEvent>> buffer = new ConcurrentHashMap<>();

    /** 事件唯一入口:入 buffer(凭号可查) + 发 sink(实时推) */
    public void accept(TimelineEvent event) {
        buffer.computeIfAbsent(event.traceId(), k -> new CopyOnWriteArrayList<>()).add(event);
        // 返回值未判:失败即静默丢一条(FAIL_OVERFLOW 等),补偿走 buffer 凭号回查(06 关口径)
        sink.tryEmitNext(event);
    }

    /** 凭号回查出口:某条链路的全部事件(排障判定用) */
    public List<TimelineEvent> drain(String traceId) {
        return buffer.getOrDefault(traceId, List.of());
    }

    /** SSE 端点要的就是它:订阅视图(回放 + 实时) */
    public Flux<TimelineEvent> stream() {
        return sink.asFlux();
    }
}
```

**场景一：制造·产线巡检 Agent——九关零件总装，一次巡检四处同号**

**业务现场**：车间值守工程师对设备 DEV-CNC-07 发起一次巡检：编排层受理、向下游设备服务取读数、汇总归档，租户 plant-a 的身份要全程随行。**痛点**：九个关卡的机制各管一段——行李只管归因、传播只管过河、档案只管记录；如果不在一个工程里总装一遍，"从报障到归档一竿子到底"永远停留在纸上。**落点**：§10.3 的零件清单照单装配——行李过滤器（03 关）+ 响应头过滤器（04 关）+ 传播客户端（05 关）+ 手动子 span（02 关）+ 档案与时间线（04/06 关），编排层只做接线。**设计要点**：编排链 `begin → deviceReading → summarize`（异常走 `degrade`）三段各开一个手动子 span 挂在 server span 下；链路事实（traceId/族谱/行李）在订阅期捕获好**显式传参**往下传，后续算子不摸 `currentSpan()`（04 关"显式传参正道"）；下游用传播版 WebClient 回环自调用（05 关口径，07 关才真拆进程）。

先看这次巡检的完整旅程（每个零件在哪一跳上场、号的去向）：

```mermaid
sequenceDiagram
    participant O as 值班工程师（curl）
    participant BF as TenantBaggageFilter
    participant IS as InspectionService
    participant WC as 传播版 WebClient
    participant DB as DeviceBackendController
    participant AR as 档案+时间线
    participant RF as TraceIdResponseFilter
    O->>BF: POST /inspect（X-Tenant-Id: plant-a）
    Note over BF: 行李上车：createBaggageInScope<br/>doFinally 收口（03 关形态）
    BF->>IS: chain.filter（行李已随链）
    Note over IS: server span 根 span 生成 traceId<br/>begin()：子 span inspect.accept
    IS->>WC: deviceReading
    Note over WC: client span 自动挂<br/>traceparent + 行李头注入（05 关）
    WC->>DB: GET /test183/device/reading
    Note over DB: server span：parentId = client spanId<br/>回显传播头原文 + 链路四件套
    DB-->>WC: 读数 1382.5 rpm + 四件套
    WC-->>IS: echo（族谱三证入参）
    IS->>AR: summarize：档案落库 + 时间线三事件
    Note over AR: 档案永不采样（04 关）<br/>事件带同一 traceId（06 关）
    IS-->>RF: 响应体（answer + traceId）
    Note over RF: 订阅时读 span 回写 X-Trace-Id（04 关）
    RF-->>O: 200 + X-Trace-Id 响应头
```

读图引导：**注入与抽取每一跳各发生一次，号没有在代码里搬过一次**——编排层只把"订阅期捕获好的链路事实"显式传参；四处同号（响应头/日志/档案/SSE）是这张图每一跳的自然结果，不是额外对齐出来的。

巡检编排与三个端点（编排三件 + 展示出口，共四个文件）：

```java
// test/test183/service/InspectionService.java —— 巡检编排层(终章唯一"新增"角色):把九关零件串成一条链
// 一次巡检 = 受理(手动子 span) → 下游读数(WebClient 自动 client span 过河) → 汇总/降级(档案 + 时间线)
// 每一段都是前九关已实证的形态;编排只负责"接线",不引入任何新机制
package test.test183.service;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Baggage;
import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

@Service
public class InspectionService {

    private static final Logger log = LoggerFactory.getLogger(InspectionService.class);

    private final WebClient propagatingWebClient;
    private final Tracer tracer;
    private final Environment env;
    private final TraceArchive archive;
    private final TimelineHub timeline;

    public InspectionService(@Qualifier("propagatingWebClient") WebClient propagatingWebClient,
                             Tracer tracer, Environment env, TraceArchive archive, TimelineHub timeline) {
        this.propagatingWebClient = propagatingWebClient;
        this.tracer = tracer;
        this.env = env;
        this.archive = archive;
        this.timeline = timeline;
    }

    /** 受理段的产出:订阅期捕获好的链路事实往下传——后续算子不再摸 currentSpan(04 关"显式传参正道") */
    record Begun(String traceId, String rootSpanId, String sampled, String tenant, String device,
                 boolean tenantInBaggage, long acceptDur, long beginAt) {
    }

    /** 巡检入口:POST /test183/inspect。fault 非空 = 错误注入(场景三的故障态);tenant 由行李过滤器写入 baggage */
    public Mono<Map<String, Object>> inspect(String device, String fault) {
        long beginAt = System.nanoTime();
        return Mono.fromCallable(() -> begin(device, beginAt))
                // 下游段:传播版客户端发车——client span 由观测自动挂,traceparent/行李自动过河(05 关)
                .flatMap(begun -> deviceReading(begun, fault)
                        // 汇总段:在下游响应线程上收口——scoped span/档案/时间线三件一起干
                        .map(echo -> summarize(begun, echo))
                        // 故障段:下游 500 时不中断巡检——标红 + 档案兜底(终章"故障态一致性"的编排位)
                        .onErrorResume(e -> Mono.fromSupplier(() -> degrade(begun, e))));
    }

    /** 受理段:手动子 span inspect.accept(02 关铁律:startScopedSpan + 显式 end)——日志/时间线/链路事实一次捕获 */
    private Begun begin(String device, long beginAt) {
        long t = System.nanoTime();
        ScopedSpan accept = tracer.startScopedSpan("inspect.accept");
        try {
            accept.tag("inspect.device", device);
            accept.event("inspect.accepted");
            // 行李在订阅期可读(过滤器 doFinally 收口形态 + Hook 自动传播):tenant 全链归因的锚
            Baggage baggage = tracer.getBaggage("tenant-id");
            String tenant = baggage == null || baggage.get() == null ? "UNATTRIBUTED" : baggage.get();
            Span span = tracer.currentSpan();
            String traceId = span == null ? "no-trace" : span.context().traceId();
            String rootSpanId = span == null ? "-" : span.context().spanId();
            String sampled = span == null ? "-" : String.valueOf(span.context().sampled());
            log.info("巡检受理：device={} tenant={}", device, tenant);
            timeline.accept(new TimelineHub.TimelineEvent("ACCEPT", "inspect.accept",
                    "受理巡检 device=" + device, traceId, (System.nanoTime() - beginAt) / 1_000_000,
                    java.time.Instant.now()));
            return new Begun(traceId, rootSpanId, sampled, tenant, device, baggage != null,
                    (System.nanoTime() - t) / 1_000_000, beginAt);
        } finally {
            accept.end();   // 收尾责任在本方:span+scope 一起收(02 关规格表)——离开子段必须调
        }
    }

    /** 下游段:回环调设备服务(同进程演跨服务,07 关才真拆)——client span 与 traceparent/行李头全部自动 */
    private Mono<Map<String, Object>> deviceReading(Begun begun, String fault) {
        return propagatingWebClient.get()
                .uri(deviceUri(begun.device(), fault))
                .retrieve()
                .bodyToMono(Map.class)
                .map(echo -> {
                    // 下游段耗时 = 从受理段结束到设备读数回收(结构确定,数值以实测为准)
                    Map<String, Object> out = new LinkedHashMap<>(echo);
                    out.put("downstreamDur", (System.nanoTime() - begun.beginAt()) / 1_000_000 - begun.acceptDur());
                    return out;
                });
    }

    /** 汇总段:手动子 span inspect.summarize——档案落库(永不采样)+ 时间线 + 三通道收口 */
    private Map<String, Object> summarize(Begun begun, Map<String, Object> echo) {
        long t = System.nanoTime();
        ScopedSpan summarize = tracer.startScopedSpan("inspect.summarize");
        try {
            summarize.tag("inspect.tenant", begun.tenant());
            summarize.event("inspect.closed");
            long downstreamDur = (long) echo.get("downstreamDur");
            Map<String, Long> segments = new LinkedHashMap<>();
            segments.put("accept", begun.acceptDur());
            segments.put("downstream", downstreamDur);
            segments.put("summarize", 0L);   // 先占位,finally 里测完回填
            // 档案:traceId + tenant + 族谱三件套 + 分段耗时——按号排障与审计的全部证据一次落齐
            TraceArchive.ArchiveRow row = new TraceArchive.ArchiveRow(
                    archive.nextSeq(), begun.traceId(), begun.tenant(), begun.device(), "CLOSED",
                    false, segments, begun.rootSpanId(),
                    str(echo.get("traceId")), str(echo.get("spanId")), str(echo.get("parentId")),
                    str(echo.get("traceparentIn")), begun.sampled(), java.time.Instant.now());
            archive.put(row);
            log.info("巡检收口：status=CLOSED 总耗时计入档案 traceId={}", begun.traceId());
            timeline.accept(new TimelineHub.TimelineEvent("DEVICE", "webclient.get",
                    "设备读数已回收 device=" + begun.device(), begun.traceId(),
                    (System.nanoTime() - begun.beginAt()) / 1_000_000, java.time.Instant.now()));
            // 响应体:巡检结论 + 闭环自证字段(行李"出门"到"到达"两端证据都带在响应里)
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("answer", "设备 " + begun.device() + " 读数 = " + str(echo.get("reading")) + "，巡检已归档");
            body.put("traceId", begun.traceId());
            body.put("tenant", begun.tenant());
            body.put("tenantInBaggage", begun.tenantInBaggage());
            body.put("deviceEchoTenantIdHeaderIn", str(echo.get("tenantIdHeaderIn")));
            body.put("deviceEchoBaggageIn", str(echo.get("baggageIn")));
            body.put("status", "CLOSED");
            return body;
        } finally {
            summarize.end();
            // 分段账本回填:summarize 段实测耗时(end 之后才能拿到完整时长,直接用差值)
            TraceArchive.ArchiveRow row = archive.find(begun.traceId());
            if (row != null) {
                row.segments().put("summarize", (System.nanoTime() - t) / 1_000_000);
                // 时间线收口事件放在 finally:与档案行同一生命周期,归档完成才发 SUMMARY
                timeline.accept(new TimelineHub.TimelineEvent("SUMMARY", "inspect.summarize",
                        "巡检已归档 status=CLOSED", begun.traceId(),
                        (System.nanoTime() - begun.beginAt()) / 1_000_000, java.time.Instant.now()));
            }
        }
    }

    /** 故障段:下游 500 也不中断巡检——scoped span 标红(error)+ 档案兜底(全量)+ 时间线 DEGRADE */
    private Map<String, Object> degrade(Begun begun, Throwable e) {
        long t = System.nanoTime();
        // 失败的下游段耗时 = 受理结束到错误抵达(分段账本的故障态形态,与正常态同口径)
        long failedDur = (t - begun.beginAt()) / 1_000_000 - begun.acceptDur();
        ScopedSpan degrade = tracer.startScopedSpan("inspect.degrade");
        try {
            degrade.tag("inspect.outcome", "DEGRADED");
            degrade.error(e);   // 错误链标红:分级采样高价值层必留的凭证(07 关采样分级)
            log.warn("巡检降级：下游读数失败 class={} traceId={}", e.getClass().getSimpleName(), begun.traceId());
            timeline.accept(new TimelineHub.TimelineEvent("DEGRADE", "inspect.degrade",
                    "下游读数失败 " + e.getClass().getSimpleName(), begun.traceId(),
                    (System.nanoTime() - begun.beginAt()) / 1_000_000, java.time.Instant.now()));
            Map<String, Long> segments = new LinkedHashMap<>();
            segments.put("accept", begun.acceptDur());
            segments.put("downstream", failedDur);
            segments.put("degrade", 0L);
            archive.put(new TraceArchive.ArchiveRow(
                    archive.nextSeq(), begun.traceId(), begun.tenant(), begun.device(),
                    "DEGRADED_DOWNSTREAM_500", true, segments, begun.rootSpanId(),
                    null, null, null, null, begun.sampled(), java.time.Instant.now()));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("answer", "设备 " + begun.device() + " 读数不可用，巡检已降级归档（报障号见响应头）");
            body.put("traceId", begun.traceId());
            body.put("tenant", begun.tenant());
            body.put("tenantInBaggage", begun.tenantInBaggage());
            body.put("status", "DEGRADED");
            return body;
        } finally {
            degrade.end();
            TraceArchive.ArchiveRow row = archive.find(begun.traceId());
            if (row != null) {
                row.segments().put("degrade", (System.nanoTime() - t) / 1_000_000);
            }
        }
    }

    /** 回环地址端口不能写死:yaml port=0,真实端口只有运行时知道(05 关口径) */
    private String deviceUri(String device, String fault) {
        String base = "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test183/device/reading?device=" + device;
        return fault == null ? base : base + "&fault=" + fault;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
```

```java
// test/test183/controller/InspectionController.java —— 巡检受理入口(场景一/三的触发端点):
// POST /test183/inspect?device=...&fault=...——编排交给 InspectionService,本类只做参数转换
package test.test183.controller;

import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import test.test183.service.InspectionService;

@RestController
@RequestMapping("/test183")
public class InspectionController {

    private final InspectionService service;

    public InspectionController(InspectionService service) {
        this.service = service;
    }

    /** 巡检受理:X-Tenant-Id 头由行李过滤器写进 baggage(编排层全程可读,无需在此透传) */
    @PostMapping(value = "/inspect", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> inspect(
            @RequestParam(defaultValue = "DEV-CNC-07") String device,
            // 错误注入开关:downstream500 = 下游读数 500(场景三);不传 = 正常巡检
            @RequestParam(required = false) String fault) {
        return service.inspect(device, fault);
    }
}
```

```java
// test/test183/controller/DeviceBackendController.java —— 下游设备服务(05 关回显形态):
// 回显"收到的传播头原文 + 本地读出的链路四件套 + 行李头",传播验证的最硬证据;fault 参数 = 错误注入口
package test.test183.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test183")
public class DeviceBackendController {

    private static final Logger log = LoggerFactory.getLogger(DeviceBackendController.class);

    /** 设备读数固定表:demo 的"业务数据"是确定性内存逻辑——读数值固定,不随实跑漂移 */
    private static final Map<String, String> READINGS = Map.of(
            "DEV-CNC-07", "1382.5 rpm",
            "DEV-ROB-02", "42.7 N·m");

    private final Tracer tracer;

    public DeviceBackendController(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 设备读数:回显传播头原文 + 链路四件套;fault 非空时注入 500(场景三的故障态) */
    @GetMapping("/device/reading")
    public Map<String, Object> reading(
            @RequestParam String device,
            // required = false:错误注入是显式动作,正常巡检不带它
            @RequestParam(required = false) String fault,
            @RequestHeader(name = "traceparent", required = false) String traceparent,
            // W3C 单行李头(03 关实测双形态之一):tenant=plant-a 以 tenant-id=plant-a 形式进门
            @RequestHeader(name = "baggage", required = false) String baggage,
            // 按字段名拆的独立行李头(03 关实测双形态之二):brave BaggagePropagation 同时注入
            @RequestHeader(name = "tenant-id", required = false) String tenantIdHeader) {
        // 错误注入:显式参数触发的固定异常——WebFlux 转 500,上游 client span 报错
        if (fault != null) {
            throw new IllegalStateException("injected-fault:" + fault);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("device", device);
        body.put("reading", READINGS.getOrDefault(device, "n/a"));
        body.put("traceparentIn", traceparent);
        body.put("baggageIn", baggage);
        body.put("tenantIdHeaderIn", tenantIdHeader);
        Span span = tracer.currentSpan();
        if (span != null) {
            // 链路四件套:parentId 非 null 当且仅当入站带了可解析的传播头(延续而非新建)
            body.put("traceId", span.context().traceId());
            body.put("spanId", span.context().spanId());
            body.put("parentId", span.context().parentId());
            body.put("sampled", span.context().sampled());
            log.info("设备服务：读数 device={} traceId={}", device, span.context().traceId());
        } else {
            // tracing 设施没接住的病理形态:如实交 null(学习态不应出现,出现即 00 关 doctor 该查了)
            body.put("traceId", null);
            body.put("spanId", null);
            body.put("parentId", null);
            body.put("sampled", null);
        }
        return body;
    }
}
```

```java
// test/test183/controller/TimelineController.java —— 展示通道出口(06 关形态):SSE 时间线端点
// replay(64) 兜底:订阅者先收到加入之前的最近 64 条再接实时——巡检先跑、SSE 后看也拿得到时间线
package test.test183.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

import test.test183.service.TimelineHub;
import test.test183.service.TimelineHub.TimelineEvent;

@RestController
@RequestMapping("/test183")
public class TimelineController {

    private final TimelineHub hub;

    public TimelineController(TimelineHub hub) {
        this.hub = hub;
    }

    /** SSE 时间线:text/event-stream 出口,事件 = Jackson 序列化的 TimelineEvent data 帧 */
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<TimelineEvent> events() {
        return hub.stream();
    }
}
```

跑起来（巡检一次，四处同号一次看全；`$PORT` 取自启动日志）：

```bash
# ① 受理巡检:看响应头(X-Trace-Id)与响应体(闭环自证字段)
curl -si -X POST "http://localhost:$PORT/test183/inspect?device=DEV-CNC-07" -H "X-Tenant-Id: plant-a"

# ② 日志通道:凭号 grep 关联段(另开终端,或停服后执行)
grep "$TID" test183-run.log

# ③ 展示通道:SSE 时间线(replay 兜底,巡检先跑、SSE 后看也拿得到)
curl -s -N --max-time 2 "http://localhost:$PORT/test183/events"
```

① 的预期输出（响应头 + 响应体；traceId 是样本值，你的实跑必然不同）：

```text
HTTP/1.1 200 OK
X-Trace-Id: 6b0a435c50bed2280f311f30e9201625
Content-Type: application/json
Content-Length: 254

{"answer":"设备 DEV-CNC-07 读数 = 1382.5 rpm，巡检已归档","traceId":"6b0a435c50bed2280f311f30e9201625","tenant":"plant-a","tenantInBaggage":true,"deviceEchoTenantIdHeaderIn":"plant-a","deviceEchoBaggageIn":"tenant-id=plant-a","status":"CLOSED"}
```

② 的预期输出（三行日志同号，关联段 + 行李槽位都在——三行三个 spanId，正是 01 关族谱的"一树三段"）：

```text
10:58:36.814 INFO  [reactor-http-nio-2] [6b0a435c50bed2280f311f30e9201625/0783d8da1322f757] {tenant=plant-a} t.t.s.InspectionService : 巡检受理：device=DEV-CNC-07 tenant=plant-a
10:58:36.849 INFO  [reactor-http-nio-5] [6b0a435c50bed2280f311f30e9201625/32dee54b10f948b8] {tenant=plant-a} t.t.c.DeviceBackendController : 设备服务：读数 device=DEV-CNC-07 traceId=6b0a435c50bed2280f311f30e9201625
10:58:36.872 INFO  [reactor-http-nio-2] [6b0a435c50bed2280f311f30e9201625/3c2376025bcf94cb] {tenant=plant-a} t.t.s.InspectionService : 巡检收口：status=CLOSED 总耗时计入档案 traceId=6b0a435c50bed2280f311f30e9201625
```

③ 的预期输出（SSE 三帧，事件结构与 §10.4 剧本的 SSE 通道同构；`elapsedMillis`/`at` 以实测为准）：

```text
data:{"stage":"ACCEPT","spanName":"inspect.accept","message":"受理巡检 device=DEV-CNC-07","traceId":"6b0a435c50bed2280f311f30e9201625","elapsedMillis":2,"at":"2026-11-28T02:58:36.814268Z"}

data:{"stage":"DEVICE","spanName":"webclient.get","message":"设备读数已回收 device=DEV-CNC-07","traceId":"6b0a435c50bed2280f311f30e9201625","elapsedMillis":61,"at":"2026-11-28T02:58:36.872780Z"}

data:{"stage":"SUMMARY","spanName":"inspect.summarize","message":"巡检已归档 status=CLOSED","traceId":"6b0a435c50bed2280f311f30e9201625","elapsedMillis":61,"at":"2026-11-28T02:58:36.872895Z"}
```

四处同号判读表（对应 §10.4 剧本的验收口径）：

| 通道 | 出口 | 判据 | 机制锚 |
|---|---|---|---|
| 响应头 | `curl -si` 的 `X-Trace-Id` | 与响应体 `traceId` 字段同号 | 04 关过滤器（订阅时回写） |
| 日志 | `grep "$TID"` | 三行同号、行李槽位 `{tenant=plant-a}`、三个 spanId 一树三段 | 00/03 关关联段与行李槽位 |
| SSE | `/test183/events` | 三帧 stage=ACCEPT/DEVICE/SUMMARY、同一 traceId | 06 关 replay(64) |
| 档案 | 场景二的 `/troubleshoot` | `archiveHit:true` + 族谱三证 | 04 关档案通道 |

另一个值得盯的细节：响应体里 `tenantInBaggage:true`（编排层订阅期读行李成功）与 `deviceEchoTenantIdHeaderIn:"plant-a"`、`deviceEchoBaggageIn:"tenant-id=plant-a"`（下游收到行李的实测双形态——W3C 单 `baggage` 头 + 按字段名拆的独立 `tenant-id` 头，03 关实测）——**行李"出门"到"到达"两端证据同屏**，这就是 §10.2 时序图里"Baggage 带租户"那一跳的落地形态。

**场景二：能源场站·值班排障——告警带号，凭号三证一次召回**

**业务现场**：凌晨告警"场站 A 功率异常"，值班工程师手里只有一个 traceId（告警载荷带的报障号，09 关口径）。**痛点**：没有 SOP 机器化时，排障要开三个系统（档案/日志/APM）各查一遍，跨班交接只靠口头。**落点**：§10.4 剧本的六步 SOP 收敛成**一个查询端点**——档案命中、时间线命中、族谱三证（同号/父子衔接/采样位）一次召回，布尔结论机器可判。**设计要点**：族谱判据直接用 01 关拼树法的机器版——`sameTrace`（下游回显 traceId = 根号）、`deviceParentIsCaller`（下游回显 traceparent 中段 = 下游 parentId，即"爹是上游出站 span"）、`sampled`（采样位）；降级态有专门一档结论（场景三）。

跑起来（`$TID` 取自场景一响应头）：

```bash
curl -s "http://localhost:$PORT/test183/troubleshoot?traceId=$TID"
```

预期输出原文（布尔结论写原文，id/totalMillis 以实测为准）：

```json
{"traceId":"6b0a435c50bed2280f311f30e9201625","archiveHit":true,"timelineHit":3,"tenant":"plant-a","status":"CLOSED","degraded":false,"sampled":"true","totalMillis":61,"familyTree":{"sameTrace":true,"deviceParentIsCaller":true,"rootSpanId":"0783d8da1322f757","deviceSpanId":"32dee54b10f948b8","deviceParentId":"1aa6be66b765716b"},"verdict":"闭环成立：档案/时间线/span 族谱三处召回同号"}
```

三证判读表（每一条都对应 01/04 关的机制）：

| 字段 | 判据 | 断了说明什么 |
|---|---|---|
| `archiveHit` | true | false = 档案没落——查编排层是否执行到 summarize（04 关记录时机） |
| `timelineHit` | 3（正常态三事件） | 0 = 展示通道断——查 TimelineHub 是否收到事件（06 关） |
| `sameTrace` | true | false = 下游换了号——07 关断链六接缝 |
| `deviceParentIsCaller` | true | false = 父子衔接断——05 关断链表第 1 行（非自动装配客户端） |
| `verdict` | "闭环成立：…" | 两档结论之外出现"闭环存疑" = 按 degraded/familyTree 逐字段定位 |

端点全文（场景二唯一新增代码；场景三复用它查降级号）：

```java
// test/test183/controller/TroubleshootController.java —— 场景二:凭号排障 SOP 的机器判定端点
// 档案 + 时间线 + 族谱三证一次召回,布尔结论机器可判——07 关"六步 SOP"的接口化
package test.test183.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import test.test183.service.TimelineHub;
import test.test183.service.TraceArchive;

@RestController
@RequestMapping("/test183")
public class TroubleshootController {

    private final TraceArchive archive;
    private final TimelineHub timeline;

    public TroubleshootController(TraceArchive archive, TimelineHub timeline) {
        this.archive = archive;
        this.timeline = timeline;
    }

    /** 凭号召回:命中档案/时间线 + 族谱三证(sameTrace/parentIsCaller/采样位)+ 两档结论 */
    @GetMapping("/troubleshoot")
    public Mono<Map<String, Object>> troubleshoot(@RequestParam String traceId) {
        return Mono.fromSupplier(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            TraceArchive.ArchiveRow row = archive.find(traceId);
            body.put("traceId", traceId);
            // 档案通道:命中即"审计面有这条链路"(档案永不采样,04 关口径)
            body.put("archiveHit", row != null);
            // 展示通道:时间线留查面同号命中
            body.put("timelineHit", timeline.drain(traceId).size());
            if (row == null) {
                body.put("verdict", "未命中：号不在本工程档案里(跨服务场景去上游服务查)");
                return body;
            }
            body.put("tenant", row.tenant());
            body.put("status", row.status());
            body.put("degraded", row.degraded());
            body.put("sampled", row.sampled());
            body.put("totalMillis", TraceArchive.totalOf(row));
            // 族谱三证(01 关拼树法机器版):同号 / 父子衔接 / 采样位
            Map<String, Object> family = new LinkedHashMap<>();
            family.put("sameTrace", traceId.equals(row.deviceTraceId()));
            family.put("deviceParentIsCaller", row.deviceParentId() != null
                    && midSegment(row.deviceTraceparentIn()).equals(row.deviceParentId()));
            family.put("rootSpanId", row.rootSpanId());
            family.put("deviceSpanId", row.deviceSpanId());
            family.put("deviceParentId", row.deviceParentId());
            body.put("familyTree", family);
            boolean closed = !row.degraded() && traceId.equals(row.deviceTraceId())
                    && family.get("deviceParentIsCaller") == Boolean.TRUE;
            // 两档结论:正常态验族谱三证;降级态验"三通道兜底"(族谱缺席本身是故障现场证据)
            body.put("verdict", closed ? "闭环成立：档案/时间线/span 族谱三处召回同号"
                    : row.degraded() ? "降级闭环成立：档案/时间线/日志三处同号可召回，下游族谱缺席即故障现场"
                    : "闭环存疑：见 degraded 与 familyTree 字段定位断点");
            return body;
        });
    }

    /** traceparent 报文中段提取(05 关口径):00-{traceId}-{spanId}-01 的第二段就是上游调用方 spanId */
    private String midSegment(String traceparent) {
        return traceparent == null ? "(无)" : traceparent.split("-")[2];
    }
}
```

**场景三：金融客服·合规审计——错误注入后的故障态一致性**

**业务现场**：监管审计要回答"下游故障的那次客服交互，动作链留档了吗、能回放吗"。**痛点**：故障态最容易被"系统坏了所以没记录"糊弄过去——恰恰是这些链路最需要回放。**落点**：正文 §10.4 的错误注入实验 + §10.4.2 演练 C 的编排位——`fault=downstream500` 参数注入下游 500，验证三层记录在故障态的一致性：**档案全量**（永不采样，降级行照落）、**错误链标红**（`inspect.degrade` span `error()` + 框架错误日志同号）、**日志三处同号**（INFO/ERROR/WARN 都带同一 traceId）。**设计要点**：错误不中断巡检——`onErrorResume` 接住后走 `degrade` 段：手动 span `error()` 标红、档案 `status=DEGRADED_DOWNSTREAM_500`、时间线发 DEGRADE 事件、响应照常 200 + 报障号（"故障态也有号可报"）。

跑起来：

```bash
curl -si -X POST "http://localhost:$PORT/test183/inspect?device=DEV-CNC-07&fault=downstream500" -H "X-Tenant-Id: plant-a"
grep "$TID3" test183-run.log
curl -s "http://localhost:$PORT/test183/troubleshoot?traceId=$TID3"
```

预期输出原文（响应照常 200，traceId 为样本值）：

```text
HTTP/1.1 200 OK
X-Trace-Id: 6b0a43627b6ff605048953c743e29bbf
Content-Type: application/json
Content-Length: 204

{"answer":"设备 DEV-CNC-07 读数不可用，巡检已降级归档（报障号见响应头）","traceId":"6b0a43627b6ff605048953c743e29bbf","tenant":"plant-a","tenantInBaggage":true,"status":"DEGRADED"}
```

日志通道（三行同号：受理 INFO / 框架错误 ERROR / 降级 WARN——框架自己的错误日志也带同一关联段，这就是"日志给机器"的召回面）：

```text
10:58:42.028 INFO  [reactor-http-nio-8] [6b0a43627b6ff605048953c743e29bbf/555192639023d91e] {tenant=plant-a} t.t.s.InspectionService : 巡检受理：device=DEV-CNC-07 tenant=plant-a
10:58:42.044 ERROR [reactor-http-nio-5] [6b0a43627b6ff605048953c743e29bbf/6dc49fa65e80ba8d] {tenant=plant-a} o.s.b.w.a.e.AbstractErrorWebExceptionHandler : [eb9258e9-6]  500 Server Error for HTTP GET "/test183/device/reading?device=DEV-CNC-07&fault=downstream500"
10:58:42.054 WARN  [reactor-http-nio-2] [6b0a43627b6ff605048953c743e29bbf/5a8b2bf0f5f60e69] {tenant=plant-a} t.t.s.InspectionService : 巡检降级：下游读数失败 class=InternalServerError traceId=6b0a43627b6ff605048953c743e29bbf
```

排障端点（注意两处：`degraded:true`、族谱缺席——`deviceSpanId:null` 不是缺陷，是"下游没完成"的故障现场证据；结论走降级档）：

```json
{"traceId":"6b0a43627b6ff605048953c743e29bbf","archiveHit":true,"timelineHit":2,"tenant":"plant-a","status":"DEGRADED_DOWNSTREAM_500","degraded":true,"sampled":"true","totalMillis":25,"familyTree":{"sameTrace":false,"deviceParentIsCaller":false,"rootSpanId":"555192639023d91e","deviceSpanId":null,"deviceParentId":null},"verdict":"降级闭环成立：档案/时间线/日志三处同号可召回，下游族谱缺席即故障现场"}
```

SSE 时间线的故障态帧（对照场景一：没有 DEVICE/SUMMARY，多出 DEGRADE 一帧——时间线即故障现场的第一眼视图）：

```text
data:{"stage":"ACCEPT","spanName":"inspect.accept","message":"受理巡检 device=DEV-CNC-07","traceId":"6b0a43627b6ff605048953c743e29bbf","elapsedMillis":0,"at":"2026-11-28T02:58:42.028957Z"}

data:{"stage":"DEGRADE","spanName":"inspect.degrade","message":"下游读数失败 InternalServerError","traceId":"6b0a43627b6ff605048953c743e29bbf","elapsedMillis":25,"at":"2026-11-28T02:58:42.054353Z"}
```

故障态一致性判读表（§10.4.2 演练 C 的机器版）：

| 层 | 故障态形态 | 为什么成立 |
|---|---|---|
| 档案 | 照落一行 `DEGRADED_DOWNSTREAM_500` | 档案永不采样（04 关），编排层 `onErrorResume` 兜底 |
| 日志 | INFO/ERROR/WARN 三行同号可 grep | 关联段跟着 span 走，框架错误处理器也在链内 |
| span | `inspect.degrade` 带 `error` 事件与 `inspect.outcome=DEGRADED` tag | 02 关 error 语义：错误链 = 分级采样高价值层必留 |
| 响应 | 照常 200 + 报障号 | "故障态也有号可报"——报障协议不因下游故障失效 |

**场景四：跨国电商·大促作战室——分段耗时瀑布，慢段机器判定**

**业务现场**：大促夜作战室里，"下单链路整体慢"的群消息刷屏，作战室要回答"慢在网关、编排还是下游供应商"。**痛点**：只看总耗时，"谁拖慢"变成口水仗；事后翻日志拼时间线，黄花菜都凉了。**落点**：编排层的三段手动 span 已经把分段耗时写进档案账本（`segments`），瀑布端点把它一次交出 + 最慢段机器判定。**设计要点**：分段口径固定（各段墙钟和的近似，含编排缝隙）——账本口径不固定，趋势就没意义；`slowestSegment` 由端点计算，不做人工判读。

跑起来（正常态与故障态各查一次，对照看）：

```bash
curl -s "http://localhost:$PORT/test183/waterfall?traceId=$TID"
curl -s "http://localhost:$PORT/test183/waterfall?traceId=$TID3"
```

预期输出原文（毫秒值以实测为准；故障态的最慢段 = 失败的下游段，机器判定与肉眼结论一致）：

```json
{"traceId":"6b0a435c50bed2280f311f30e9201625","archiveHit":true,"tenant":"plant-a","status":"CLOSED","segments":{"accept":0,"downstream":61,"summarize":0},"totalMillis":61,"slowestSegment":"downstream","verdict":"最慢段 = downstream（数值以实测为准；总耗时为各段墙钟和的近似，含编排缝隙）"}
```

```json
{"traceId":"6b0a43627b6ff605048953c743e29bbf","archiveHit":true,"tenant":"plant-a","status":"DEGRADED_DOWNSTREAM_500","segments":{"accept":0,"downstream":25,"degrade":0},"totalMillis":25,"slowestSegment":"downstream","verdict":"最慢段 = downstream（数值以实测为准；总耗时为各段墙钟和的近似，含编排缝隙）"}
```

**怎么读**：`segments` 的键集就是链路的分段视图——正常态三段（accept/downstream/summarize）、故障态三段（accept/downstream/degrade）；`slowestSegment` 两态都指向 `downstream`，即"该找下游供应商而非优化编排"。本机回环下游通常 20-90ms 量级、accept/summarize 接近 0——真实跨机房部署时比例会变，但**判定逻辑不变**：最慢段机器算，人只做结论。

端点全文（场景四唯一新增代码）：

```java
// test/test183/controller/WaterfallController.java —— 场景四:耗时瀑布分解端点
// 分段账本一次交出 + 最慢段机器判定——作战室"慢在哪一段"的答案,不再靠肉眼翻日志猜
package test.test183.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import test.test183.service.TraceArchive;

@RestController
@RequestMapping("/test183")
public class WaterfallController {

    private final TraceArchive archive;

    public WaterfallController(TraceArchive archive) {
        this.archive = archive;
    }

    /** 分段瀑布:accept → downstream → summarize|degrade,最慢段机器判定 */
    @GetMapping("/waterfall")
    public Mono<Map<String, Object>> waterfall(@RequestParam String traceId) {
        return Mono.fromSupplier(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            TraceArchive.ArchiveRow row = archive.find(traceId);
            body.put("traceId", traceId);
            body.put("archiveHit", row != null);
            if (row == null) {
                body.put("verdict", "未命中：号不在本工程档案里");
                return body;
            }
            body.put("tenant", row.tenant());
            body.put("status", row.status());
            body.put("segments", row.segments());
            body.put("totalMillis", TraceArchive.totalOf(row));
            String slowest = null;
            long max = -1;
            for (Map.Entry<String, Long> e : row.segments().entrySet()) {
                if (e.getValue() != null && e.getValue() > max) {
                    max = e.getValue();
                    slowest = e.getKey();
                }
            }
            body.put("slowestSegment", slowest);
            body.put("verdict", "最慢段 = " + slowest + "（数值以实测为准；总耗时为各段墙钟和的近似，含编排缝隙）");
            return body;
        });
    }
}
```

**场景五：政企·等保验收——最小一致集门禁，一次 curl 出举证单**

**业务现场**：等保测评或内部平台工程要求"每个微服务链路埋点接入合规"逐项举证，十几个服务逐个人工核对必漏。**痛点**：接入漂移是静默的——依赖只加了一半、Hooks 没开、行李白名单没声明，服务照常启动，链路却断了。**落点**：07 关 7.2.1 的"最小一致集"清单接口化：两坐标依赖、Tracer 身份、Hooks 功能面、采样策略、行李白名单、行李全链功能——逐项 `pass` 布尔 + `detail` 证据，全绿才 PASS，响应原文即验收记录。**设计要点**：Noop 判定用**身份比对**（`tracer == Tracer.NOOP`）而非判空——00 关 doctor 实证：Noop 场景 `currentSpan()` 返回非 null 的 NOOP span，判空会漏判；行李配置项用 Binder 读（YAML 列表形态 `getProperty` 读不到，只认逗号平铺）。

跑起来（带一个租户头，让第 9 项的行李功能面有真值可验）：

```bash
curl -s -H "X-Tenant-Id: gov-demo" "http://localhost:$PORT/test183/onboard-check"
```

预期输出原文（九项全绿 = PASS；detail 里的 traceId/行李值以实测为准）：

```json
{"verdict":"PASS","items":[{"item":"braveCoreOnClasspath","pass":true,"detail":"brave.Tracing"},{"item":"bridgeJarOnClasspath","pass":true,"detail":"io.micrometer.tracing.brave.bridge.BraveTracer"},{"item":"bootBraveModuleOnClasspath","pass":true,"detail":"BraveAutoConfiguration"},{"item":"tracerReal","pass":true,"detail":"io.micrometer.tracing.brave.bridge.BraveTracer"},{"item":"serverSpanReachesBusinessLayer","pass":true,"detail":"traceId=6b0a43649ca6c26957bacdb8a2403e46"},{"item":"samplingProbabilityReadable","pass":true,"detail":"1.0"},{"item":"baggageRemoteFieldsDeclared","pass":true,"detail":"tenant-id"},{"item":"baggageCorrelationFieldsDeclared","pass":true,"detail":"tenant-id"},{"item":"baggageReadableInScope","pass":true,"detail":"gov-demo"}]}
```

九项与 07 关清单的对应（留档用）：

| # | 门禁项 | 判定方法 | 对应关卡 |
|---|---|---|---|
| 1-3 | 两坐标 + Boot 模块 | `ClassUtils.isPresent` 类存在性（编译过 ≠ 运行有效） | 00 关依赖、07 关最小一致集第 1 条 |
| 4 | 真 Tracer | 身份比对 `tracer == Tracer.NOOP`（判空会漏判） | 00 关 doctor 第 2 项 |
| 5 | Hooks 功能面 | 业务层 `currentSpan()` 非 null（server span 到得了业务层） | 00 关隐性前提 |
| 6 | 采样策略显式 | 配置键可读（未显式 = 默认 0.1，生产必显式） | 07 关采样分级 |
| 7-8 | 行李白名单 | remote-fields / correlation.fields 已声明 | 03 关行李治理 |
| 9 | 行李全链功能 | 订阅期读行李非空（写读传播活着） | 03 关作用域 + 本篇行李过滤器 |

```java
// test/test183/controller/OnboardCheckController.java —— 场景五:最小一致集门禁端点(07 关 checklist 接口化)
// 一次 curl 出 PASS/FAIL 举证单:两坐标/Tracer 身份/Hooks 功能面/采样/行李白名单/行李全链功能逐项判定
package test.test183.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/test183")
public class OnboardCheckController {

    private final Tracer tracer;
    private final Environment env;

    public OnboardCheckController(Tracer tracer, Environment env) {
        this.tracer = tracer;
        this.env = env;
    }

    /** 接入门禁:逐项举证,全绿才 PASS——新服务上线的链路埋点验收记录即本响应原文 */
    @GetMapping("/onboard-check")
    public Mono<Map<String, Object>> onboardCheck() {
        return Mono.fromSupplier(() -> {
            ClassLoader cl = getClass().getClassLoader();
            List<Map<String, Object>> items = new ArrayList<>();
            // ① 两坐标(07 关最小一致集第 1 条):brave 内核 + micrometer 桥 + Boot 自动装配模块
            add(items, "braveCoreOnClasspath", ClassUtils.isPresent("brave.Tracing", cl), "brave.Tracing");
            add(items, "bridgeJarOnClasspath", ClassUtils.isPresent("io.micrometer.tracing.brave.bridge.BraveTracer", cl),
                    "io.micrometer.tracing.brave.bridge.BraveTracer");
            add(items, "bootBraveModuleOnClasspath",
                    ClassUtils.isPresent("org.springframework.boot.micrometer.tracing.brave.autoconfigure.BraveAutoConfiguration", cl),
                    "BraveAutoConfiguration");
            // ② 真 Tracer(00 关 doctor 第 2 项):身份比对,不是判空——Noop 场景 currentSpan 也非 null
            add(items, "tracerReal", tracer != Tracer.NOOP, tracer.getClass().getName());
            // ③ Hooks 功能面(00 关隐性前提):server span 到得了业务层,否则业务方法 currentSpan() 恒 null
            Span span = tracer.currentSpan();
            add(items, "serverSpanReachesBusinessLayer", span != null,
                    span == null ? "null——Hooks 未生效或无观测" : "traceId=" + span.context().traceId());
            // ④ 采样策略(07 关第 3 条):学习态 1.0;生产按分级,但必须显式可读
            String probability = env.getProperty("management.tracing.sampling.probability");
            add(items, "samplingProbabilityReadable", probability != null,
                    probability == null ? "未显式设置(默认 0.1)" : probability);
            // ⑤ 行李白名单(03 关治理):remote 出门名单与 correlation 进日志名单都要显式声明
            //    YAML 列表形态用 Binder 读(getProperty 只认逗号平铺,读列表会 null——Boot Binder API,javap 实证)
            List<String> remote = org.springframework.boot.context.properties.bind.Binder.get(env)
                    .bind("management.tracing.baggage.remote-fields", List.class).orElse(null);
            add(items, "baggageRemoteFieldsDeclared", remote != null && !remote.isEmpty(),
                    remote == null ? "未声明——行李不出门" : String.join(",", remote));
            List<String> correlation = org.springframework.boot.context.properties.bind.Binder.get(env)
                    .bind("management.tracing.baggage.correlation.fields", List.class).orElse(null);
            add(items, "baggageCorrelationFieldsDeclared", correlation != null && !correlation.isEmpty(),
                    correlation == null ? "未声明——行李不进日志" : String.join(",", correlation));
            // ⑥ 行李全链功能面:本请求经行李过滤器写入,订阅期可读 = 写读传播在链上活着
            var baggage = tracer.getBaggage("tenant-id");
            add(items, "baggageReadableInScope", baggage != null && baggage.get() != null,
                    baggage == null ? "null——行李写入点/传播断了" : baggage.get());
            boolean allPass = items.stream().allMatch(i -> Boolean.TRUE.equals(i.get("pass")));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("verdict", allPass ? "PASS" : "FAIL");
            body.put("items", items);
            return body;
        });
    }

    /** 逐项举证条目:pass 布尔 + detail(类名/配置值/行李值)——验收单的一行 */
    private void add(List<Map<String, Object>> items, String item, boolean pass, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("item", item);
        row.put("pass", pass);
        row.put("detail", detail);
        items.add(row);
    }
}
```

**场景六：SaaS·租户支持——工单报号到优化 backlog，账本一次聚合**

**业务现场**：大租户 plant-a 提工单"你们的巡检慢"，支持团队要回答三连问：慢在哪？故障影响多大？下一步优化什么？**痛点**：工单描述到不了链路层；按租户归因耗时与故障，靠 SQL 手撸报表，口径每次都不一样。**落点**：档案按租户圈查（04 关口径）+ 09 关运营视角的机器版——账本端点聚合请求数/降级数/总耗时/最慢链路，并从账本**机器生成**优化 backlog。**设计要点**：单行总耗时 = 各段墙钟和（读侧聚合口径固定）；backlog 文本模板固定、数值从档案算出——支持团队的"下一步"不再靠拍脑袋。

跑起来（场景一/三跑过之后，plant-a 名下已有两条档案：一正常一降级）：

```bash
curl -s "http://localhost:$PORT/test183/tenant-ledger?tenant=plant-a"
```

预期输出原文（计数与结论写原文，毫秒值/id 以实测为准）：

```json
{"tenant":"plant-a","requestCount":2,"degradedCount":1,"totalMillis":86,"avgMillis":43,"slowestTraceId":"6b0a435c50bed2280f311f30e9201625","backlog":["故障态兜底已验证：降级 1 次均落档(档案全量)——报障通道可用","最慢链路 6b0a435c50bed2280f311f30e9201625 的最慢段 = downstream——建议为设备读数加缓存或并行点检"]}
```

**怎么读**：`requestCount=2`/`degradedCount=1` 与场景一/三的两次受理严格对账（档案是同一份）；`slowestTraceId` 指向正常态那条（故障态耗时短是因为"快速失败"，不代表更健康——账本只回答"最慢"，健康度要结合 `degradedCount` 看）；backlog 两行分别对应"故障兜底已验证"与"最慢段该优化"，就是工单回复里可以直接贴的两句话。这正是 09 关"指标打天下、trace 做深潜"的账本形态——账面回答"多慢/多经常"，凭号深潜回答"为什么"。

```java
// test/test183/controller/TenantLedgerController.java —— 场景六:租户账本端点(09 关运营视角机器版)
// 按租户聚合档案:请求数/降级数/总耗时/最慢链路 + 机器生成的优化 backlog
package test.test183.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

import test.test183.service.TraceArchive;

@RestController
@RequestMapping("/test183")
public class TenantLedgerController {

    private final TraceArchive archive;

    public TenantLedgerController(TraceArchive archive) {
        this.archive = archive;
    }

    /** 租户账本:凭租户名聚合档案——"这个租户慢在哪、降了几次、先优化什么"一次答完 */
    @GetMapping("/tenant-ledger")
    public Mono<Map<String, Object>> tenantLedger(@RequestParam String tenant) {
        return Mono.fromSupplier(() -> {
            List<TraceArchive.ArchiveRow> rows = archive.byTenant(tenant);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenant", tenant);
            body.put("requestCount", rows.size());
            long degraded = rows.stream().filter(TraceArchive.ArchiveRow::degraded).count();
            body.put("degradedCount", degraded);
            TraceArchive.ArchiveRow slowest = null;
            long total = 0;
            for (TraceArchive.ArchiveRow r : rows) {
                // 单行总耗时 = 各段墙钟和(读侧聚合口径固定,趋势才有意义)
                long sum = TraceArchive.totalOf(r);
                total += sum;
                if (slowest == null || sum > TraceArchive.totalOf(slowest)) {
                    slowest = r;
                }
            }
            body.put("totalMillis", total);
            body.put("avgMillis", rows.isEmpty() ? 0 : total / rows.size());
            body.put("slowestTraceId", slowest == null ? null : slowest.traceId());
            // 优化 backlog:从账本里机器生成的行动建议(文本模板固定,数值随实跑)
            List<String> backlog = new ArrayList<>();
            if (degraded > 0) {
                backlog.add("故障态兜底已验证：降级 " + degraded + " 次均落档(档案全量)——报障通道可用");
            }
            if (slowest != null) {
                String slowSeg = slowest.segments().entrySet().stream()
                        .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("(无)");
                backlog.add("最慢链路 " + slowest.traceId() + " 的最慢段 = " + slowSeg
                        + "——建议为设备读数加缓存或并行点检");
            }
            if (backlog.isEmpty()) {
                backlog.add("暂无待办：账本为空或全部链路健康");
            }
            body.put("backlog", backlog);
            return body;
        });
    }
}
```

❓ **一问自查**：六个场景各自把本篇哪份"收官工件"变成了机器可判定的交付物？为什么场景三的族谱字段全是 null 反而是**正确**的故障态形态，而场景五判 Noop 用身份比对不用判空？（判据：场景一 → §10.4 剧本的"四处同号"在 demo 里一次跑全：响应头（04 关订阅时回写）+ 日志三行（00/03 关关联段与行李槽位）+ SSE 三帧（06 关 replay）+ 档案行（04 关），且族谱三证（01 关拼树法）与行李出门/到达双形态（03 关实测）同屏自证；场景二 → 六步 SOP 收敛成一个查询端点，三证布尔化；场景三 → §10.4 错误注入的编排位：`onErrorResume` 兜底让"故障态也有号可报"，族谱 null = 下游没完成的事实，恰是故障现场证据，档案照落/日志同号/错误链标红三层一致性才是验收物；场景四 → 分段账本口径固定 + 最慢段机器判定，"谁拖慢"从口水仗变举证；场景五 → 07 关最小一致集接口化，Noop 用身份比对（`tracer == Tracer.NOOP`）因为 Noop 场景 `currentSpan()` 返回非 null 的 NOOP span（00 关 doctor 实证），判空会漏判；场景六 → 09 关账本机器版：档案按租户聚合 + backlog 文本模板固定、数值机器算，工单回复即账本行。）

## 10.9 适用场景与不适用场景

**✅ 适用场景**：

- 工业值守的报障闭环——`X-Trace-Id` 响应头即报障号，凭号从档案 + 日志 + span 三处召回完整现场（10.4 剧本照抄可跑）；
- 上线前的链路验收——10.4.1 十项逐项打勾，覆盖生成/传播/落日志/回写/可查/可告警/可回放；
- 故障态一致性验证——错误注入 + 10.4.2 三项演练，证明档案全量、日志可召回、错误链强制保留在故障态仍成立；
- 多租户场景的链路归因——Baggage 带租户随行（`X-Tenant-Id: plant-b`），链路数据自带业务身份；
- 微服务拆分前的链路基线——网关唯一根、baggage 收口、分级采样三大不变式已在单体内落地，拆分只搬不改。

**❌ 不适用场景**：

- 把 demo 简写带进生产——`record(...).subscribe()` 脱离背压、内存档案库、全局多播 SSE 三处须按 10.3 风格标注整改；
- 只验证正常态就出门——10.4 的错误注入与 10.4.2 三项演练不做，故障态第一次翻车就是生产事故；
- 只验收"四处同号"——同号是入口，不覆盖"可查/可告警/可回放"，按 10.4.1 全表验收才算闭环；
- 以为体系建完一劳永逸——新服务接入漏掉"最小一致集"（07 关）就是新盲区，要进接入 checklist + CI 守护；
- 在业务层再造根 span——根 span 只在网关/WebFilter 链生成，下游全部接续同一 traceId；
- 拿本系列当全链路监控平台——采样/留存/成本三角（09 关）与告警规则工程是运营侧正篇，本篇只打通闭环。

## 10.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| 四处同号 | 日志/响应头/SSE/档案同一 traceId——闭环达成的验收标准（同号率 100%） |
| 报障号 = traceId | X-Trace-Id 响应头把报障前移到用户侧，用户报障即带链路号 |
| 六步 SOP | 按号排障的标准动作：档案 + 日志 + span 三处召回（07 关） |
| 档案三件套 | TraceArchive 落库：traceId + tenant + 工具 + 耗时，事后审计通道 |
| Baggage 租户随行 | X-Tenant-Id 进 baggage 白名单出网，链路自带业务身份（覆写防伪、tag-fields 防基数） |
| 错误注入实验 | 下游 500 时档案仍全量、日志可召回、错误链强制保留（分级采样高价值层） |
| 分级采样 | 错误链必留、正常链低采样——故障态一致性是 07 关 SOP 可靠性的来源 |
| 最小一致集 | 新服务接入 checklist：两坐标依赖 + Hooks + 同一采样策略，CI 里守护 |
| 十项验收 | 生成/传播/落日志/回写/SSE/档案/可查/可告警/可回放/安全留存（10.4.1） |
| 三项演练 | 断链/采样 0/下游超时——故障态验证"日志有号、档案兜底、错误可归因"（10.4.2） |
| 全夹地图 | 11 篇一张表：一句话学什么、卡住跳哪、深水区在哪（10.11） |

### 合上书自测

1. "四处同号"验收是哪四处？每一处分别面向什么读者（用户/机器/审计）？
2. 错误注入实验验证的是哪三层记录、在什么状态下的什么一致性？
3. `recorder.record(...).subscribe()` 简写的问题是什么？严格响应式写法怎么把它并回主链？
4. 新服务接入漏掉"最小一致集"的任何一项，会形成什么样的观测盲区？靠哪两个守护点兜底？
5. 档案为什么永不采样、span 为什么分级采样？留存预算紧张时先砍谁后砍谁？
6. 10.4.1 的十项验收里，哪三项最容易被"四处同号"掩盖过去？各自的判据是什么？
7. 演练 A（断链）与演练 B（采样 0）在日志上的表现有何本质区别？如何用一条命令快速区分？
8. 演练 C（下游超时）里，为什么根 span 也显示 error 却不能把根当根因？瀑布图先看哪两个特征？

## 10.11 全夹知识地图：11 篇一张表

用法两条：想不起来某个知识点在哪篇 → 按"一句话学什么"定位；读到某处卡住 → 按"卡住先跳"直达该篇的实验/清单节。"深水区"列是本轮深化新增的高价值小节（编号为各篇真实小节号），写生产代码前建议先扫一遍。编号即本夹篇号（00-10）。

| 篇 | 一句话学什么 | 卡住先跳 | 深水区（本轮新增/加固） |
|----|-------------|---------|------------------------|
| [00] | 最小闭环：两坐标 + 日志自动长 traceId | §0.3 零代码验证 | §0.5 自动装配四段链 / §0.6 三个"以为有其实没有" |
| [01] | 族谱：三 id 分工、traceparent、span 树 | §1.2 手拼树 / §1.3 报文 | §1.6 ID 生成与校验 / §1.7 接缝与 span link / §1.8 四步读树 |
| [02] | Tracer 编程模型：手动开 span、tag/event/error | §2.2 最小 span / §2.5 跨线程 | §2.5.1 Reactor 与 MQ 边界 / §2.6.1 粒度判据 / §2.6.2 采样治理 |
| [03] | Baggage：业务属性随链路传播 | §3.3 写读 scope / §3.5.1 边界 | §3.4.2 基数红线 / §3.5.3 恶意 baggage |
| [04] | 记录三通道：响应头、日志、档案 | §4.1 响应头 / §4.2 日志 / §4.3 档案 | §4.2 pattern 与占位符 / §4.4 留存与隐私红线 |
| [05] | 跨服务传播：traceparent 穿透 WebClient | §5.4 实验判读 / §5.5 断链表 | §5.3.1 手动注入与传播 API / §5.6 传播格式选型 |
| [06] | 展示：SSE 时间线推到前端 | §6.3 计时增量 / §6.4 SSE 端点 | §6.3 事件契约 / §6.6 误区 |
| [07] | 微服务落地：架构不变式、采样、排障 SOP | §7.2 设施表 / §7.4 SOP | §7.2.1 最小一致集清单 / §7.3.1 采样一致性 / §7.6 断链六接缝 / §7.5.1 多语言三要求 |
| [08] | 存储工程：导出、选型、建模、查询、TTL | §8.4 选型矩阵 / §8.5 查询路径 | §8.3 Collector 尾采样 / §8.6 容量与留存 |
| [09] | 使用运营：排障→告警→成本→飞轮 | §9.1.1 值班入口 / §9.2.1 告警规则 | §9.2.1 四条规则 + 压误报 / §9.3.1 三本账 / §9.6 治理看板 |
| [10] | 综合实战：工业巡检的 traceId 闭环 | §10.4 剧本 / §10.4.1 验收清单 | §10.4.1 十项验收 / §10.4.2 三演练 / §10.11 本图 |

**一问自查**：线上告警说"工具调用 P95 超标"，但你想先确认"是不是 trace 埋点坏了"——按这张表跳哪篇哪节？（判据：[09] §9.2.1 的第 3 条"关键 span 缺失"，以及 [07] §7.6 的六缝自查顺序。）

**最后一句话**：traceId 系统的价值不在"号存在"，而在**四个闭环**——生成与传播闭环（00-05）、记录与展示闭环（04-06）、架构与采样闭环（07-08）、运营与演练闭环（09-10）。四圈都闭合，报障号才真的等于"一次点击到达现场"。

**下一篇**：[教程 07-Kafka事件骨干/00-Kafka全景与核心概念]——走出本系列，进入事件骨干（Kafka）。


**系列实证总账**：全部 SDK 元素均对本地仓库 javap/配置元数据实证（micrometer-tracing 1.7.0、bridge-brave 1.7.0、spring-boot-micrometer-tracing{,-brave} 4.1.0、spring-boot-zipkin 4.1.0、Spring AI 2.0.0）；明确标注概念代码的两处：07 关 `resolveTenantFromToken`、05 关 baggage header 名以实测为准。**本轮收官新增实证**：Boot 4.1 默认关联段为 `logging.pattern.correlation=%correlationId` → `CorrelationIdFormatter.DEFAULT=traceId(32),spanId(16)`（`[traceId-spanId]`），`LogCorrelationEnvironmentPostProcessor` 只写 `logging.expect-correlation-id`；根 span 的 spanId = traceId 低 64 位；Brave 桥把 `Link` 写成 `links[N].*` tag；入站 sampled 位优先于本地 probability——以上均以 4.1.0/1.7.0/6.3.1 jar javap 与 `/tmp` 最小 Boot 4.1 应用实跑验证（2026-10-24）。10.4.1/10.4.2/10.11 为验收与演练方法论，命令均复用前序各关已实证设施。

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §10.8 企业级应用场景（15 行行业速查总表〔制造产线巡检/能源值班排障/金融客服合规审计/跨国电商作战室/政企等保验收/SaaS 租户支持/轨道交通 AFC/海运港口闸口/石油天然气巡线/医保结算追溯/智慧园区通行/快消促销作战/汽车 OTA 闭环/保险理赔追责/全行业体系运营体检——行业+落点组合与 00-06 篇及 13 夹速查表零重复，视角 = 闭环在各行业的组合拳：定位+族谱+传播+记录+运营〕+ 6 个重点场景 × test183 自包含 demo 工程〔包根 test.test183，Boot 4.1 单工程零 LLM 零桩模型——九关机制总装、巡检编排全确定性内存逻辑：①制造巡检四处同号总装——行李过滤器（03 关 doFinally 收口形态）+ 响应头过滤器（04 关订阅时回写）+ 传播客户端（05 关自动 Builder）+ 手动子 span（02 关 startScopedSpan 显式 end）+ 档案/SSE（04/06 关），1 张时序图；②能源值班排障 SOP 接口化——族谱三证（sameTrace/deviceParentIsCaller/sampled）布尔机器判定，两档结论；③金融故障态一致性——fault 参数注入下游 500，档案照落 DEGRADED_DOWNSTREAM_500/日志 INFO-ERROR-WARN 三行同号/inspect.degrade error 标红，降级档 verdict；④电商作战室分段耗时瀑布——segments 账本 + slowestSegment 机器判定，正常态/故障态两态对照；⑤政企等保最小一致集门禁——九项举证单（两坐标 ClassUtils 点名/Tracer 身份比对/Hooks 功能面/采样显式/行李白名单 Binder 读/行李订阅期可读）一次 curl 出 PASS/FAIL；⑥SaaS 租户账本——按租户聚合档案 + 机器生成优化 backlog〕）；六次冷启动（端口 53344/53477/53586/53695/53754/53923，含故障态变体多轮）结构字段逐字一致、随机号各不同；16 个源码块（pom/yaml/启动类/公共件 5/场景件 7）与 /tmp/test183 盘上工程程序化逐字节 diff 16/16 全 MATCH（对账时以文档代码回写磁盘后重编重跑，注释措辞差异归零）；原 §10.8-10.10 顺移 §10.9-10.11（定位块/§10.5 表/总结表/知识地图 [10] 行/实证总账共 5 处 10.10 自引同步为 10.11；外部引用面 grep 复核——项目 30 引 §3-§6、21 夹 02 篇全篇级、13 夹引 §10.1/§10.3，全部在插入点前零受累）；铁律 0 本篇新增实证：`org.springframework.boot.context.properties.bind.Binder.get(Environment)`/`bind(String,Class)`/`BindResult.orElse(T)`（spring-boot 4.1.0 javap——YAML 列表形态 `getProperty` 读 null，行李白名单读取须走 Binder）；全部预期输出 /tmp 实跑取证（零 LLM、零编造模型回复）；篇尾补建变更史（本篇原无）。
