# 综合实战：工业巡检 Agent 的 traceId 闭环

> **定位**：系列终章。把 00-07 关的能力按**工业节奏**串成一条完整可运行的链：一次车间巡检问答，从用户提问 → traceId 生成 → Baggage 带租户 → 工具远程调用 → 档案落库 → SSE 时间线 → 用户报障 → 按号排障——全链路同一个 traceId 闭环。本文是"总装车间"，新代码只有把零件接起来的编排层。篇末另给三份收官工件：**入口到出口的验收清单**（10.4.1）、**三类故障演练剧本**（10.4.2）、**全夹 11 篇知识地图**（10.10）。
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

> 逐篇的"深水区"与"卡住先跳"见篇末 10.10 全夹知识地图。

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

## 10.8 适用场景与不适用场景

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

## 10.9 本章总结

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
| 全夹地图 | 11 篇一张表：一句话学什么、卡住跳哪、深水区在哪（10.10） |

### 合上书自测

1. "四处同号"验收是哪四处？每一处分别面向什么读者（用户/机器/审计）？
2. 错误注入实验验证的是哪三层记录、在什么状态下的什么一致性？
3. `recorder.record(...).subscribe()` 简写的问题是什么？严格响应式写法怎么把它并回主链？
4. 新服务接入漏掉"最小一致集"的任何一项，会形成什么样的观测盲区？靠哪两个守护点兜底？
5. 档案为什么永不采样、span 为什么分级采样？留存预算紧张时先砍谁后砍谁？
6. 10.4.1 的十项验收里，哪三项最容易被"四处同号"掩盖过去？各自的判据是什么？
7. 演练 A（断链）与演练 B（采样 0）在日志上的表现有何本质区别？如何用一条命令快速区分？
8. 演练 C（下游超时）里，为什么根 span 也显示 error 却不能把根当根因？瀑布图先看哪两个特征？

## 10.10 全夹知识地图：11 篇一张表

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
| [10] | 综合实战：工业巡检的 traceId 闭环 | §10.4 剧本 / §10.4.1 验收清单 | §10.4.1 十项验收 / §10.4.2 三演练 / §10.10 本图 |

**一问自查**：线上告警说"工具调用 P95 超标"，但你想先确认"是不是 trace 埋点坏了"——按这张表跳哪篇哪节？（判据：[09] §9.2.1 的第 3 条"关键 span 缺失"，以及 [07] §7.6 的六缝自查顺序。）

**最后一句话**：traceId 系统的价值不在"号存在"，而在**四个闭环**——生成与传播闭环（00-05）、记录与展示闭环（04-06）、架构与采样闭环（07-08）、运营与演练闭环（09-10）。四圈都闭合，报障号才真的等于"一次点击到达现场"。

**下一篇**：[教程 07-Kafka事件骨干/00-Kafka全景与核心概念]——走出本系列，进入事件骨干（Kafka）。


**系列实证总账**：全部 SDK 元素均对本地仓库 javap/配置元数据实证（micrometer-tracing 1.7.0、bridge-brave 1.7.0、spring-boot-micrometer-tracing{,-brave} 4.1.0、spring-boot-zipkin 4.1.0、Spring AI 2.0.0）；明确标注概念代码的两处：07 关 `resolveTenantFromToken`、05 关 baggage header 名以实测为准。**本轮收官新增实证**：Boot 4.1 默认关联段为 `logging.pattern.correlation=%correlationId` → `CorrelationIdFormatter.DEFAULT=traceId(32),spanId(16)`（`[traceId-spanId]`），`LogCorrelationEnvironmentPostProcessor` 只写 `logging.expect-correlation-id`；根 span 的 spanId = traceId 低 64 位；Brave 桥把 `Link` 写成 `links[N].*` tag；入站 sampled 位优先于本地 probability——以上均以 4.1.0/1.7.0/6.3.1 jar javap 与 `/tmp` 最小 Boot 4.1 应用实跑验证（2026-10-24）。10.4.1/10.4.2/10.10 为验收与演练方法论，命令均复用前序各关已实证设施。
