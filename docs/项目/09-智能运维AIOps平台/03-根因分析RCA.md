# 项目 09：智能运维 AIOps 平台 — 03-根因分析 RCA

> **定位**：把"简报的根因候选"变成"可实证的根因链"——trace_id 贯穿多数据源，多 Agent（Triage→并行 Worker→Supervisor）编排拉取 Trace/日志/指标，确定性计算先行、LLM 只读结论。[教程 04-企业级架构主干/02-全链路可观测性] 的运维侧落地。**本篇代码完整可手写**（含全部 import、无省略），全部落在 `demo.demo09.aiops.rca/` 根因分析域（02 篇终态 = 本篇读者落盘基线：统一告警模型 / webhook 接入 / 幂等台账 / 事件总线 / 三层降噪流水线均已就位；**alert 域全部类零改动**——rca 消费 incident 走**跨域 HTTP**，不 import alert 包任何类）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，整方法/整类替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——指标链路（步骤 2）、Trace/日志链路（步骤 3）、排序编排（步骤 4）、LLM 报告（步骤 5）互不提前。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/02-全链路可观测性 全篇]、[教程 00-基础与核心/09-多Agent协作]、[教程 08-架构师进阶/01-高级RAG与AgenticRAG §Agentic 检索]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① RCA 编排层（消费降噪产出的 incident）② Prometheus/日志/Trace 检索封装为 `@Tool` ③ runbook 检索位（v3 学习态内嵌样例命中；v6 knowledge 域建成后经 HTTP 接入混合检索）④ 输出带置信度排序的根因链报告 |
| **影响了哪些模块** | 新增 `rca` 语义域 14 文件（`client/` 两客户端 + `tools/` 工具 + `service/` 编排 + 分析/排序组件与六 record）+ `rca/controller/` 演练与触发端点（00 篇 §3.1 树的微调项，收官回填时同步补树）；**alert 域零改动** |
| **架构如何演进** | 从"LLM 单点推断"演进为"确定性计算先行 + LLM 只读结论"：Triage 启发式 → Worker 四路并行取证 → Ranker 确定性排序 → LLM 只做叙事摘要 |
| **上一版痛点是什么** | ① 简报只是 LLM 推断，无实证 ② 多数据源各查各的，无编排 ③ LLM 读原始数据成本高 |

**新增需求量化目标**：根因定位 MTTR 从 45 分钟降到 10 分钟内；单次 RCA 平均 LLM Token ≤ 2k。

### 1.1 本节核对（四问自测，轻量）

- [ ] 能说出四路 Worker 各自的数据源与确定性方法（指标 Z-Score / 日志 Drain 聚类 / Trace 慢 Span / runbook 样例命中）。
- [ ] 能解释"确定性计算先行、LLM 只读结论"在代码中的两处落点（步骤 2 `MetricAnalyzer` + 步骤 4 `RootCauseRanker` 均为纯 Java）。
- [ ] 能说出 rca 消费 alert 的通信形态：**跨域 HTTP 自环**（GET `/demo09/alerts/incidents`），rca 包不 import alert 包任何类——生产态两域拆进程后通信形态不变。

## 2. RCA 多 Agent 编排

```mermaid
flowchart TB
    INC["incident<br/>(降噪后)"] --> TRIAGE["Triage<br/>确定性启发式<br/>最早告警服务=focus"]
    TRIAGE --> PLAN["查询计划<br/>1 小时窗口×4 数据源"]
    PLAN --> W1["Worker: 指标分析<br/>Z-Score 检测"]
    PLAN --> W2["Worker: 日志分析<br/>error 聚类"]
    PLAN --> W3["Worker: Trace 分析<br/>慢 Span"]
    PLAN --> W4["Worker: runbook<br/>样例命中(v3)/混合检索(v6)"]
    W1 & W2 & W3 & W4 --> SUP["Ranker 汇总<br/>融合证据→排序根因"]
    SUP --> LLM["LLM 叙事摘要<br/>（失败回退确定性报告）"]
    LLM --> BRIEF["RCA 报告<br/>根因+证据+建议"]

    style TRIAGE fill:#fff9c4
    style SUP fill:#e8f5e9
    style W1 fill:#e3f2fd
```

```mermaid
sequenceDiagram
    participant C as RcaController
    participant O as RcaOrchestrator
    participant A as alert 域（HTTP 自环）
    participant DS as 数据源三客户端（学习态假数据）
    participant LLM as DeepSeek

    C->>O: POST /demo09/rca/run/{incidentId}
    O->>A: GET /demo09/alerts/incidents（跨域 HTTP 取 incident）
    O->>O: Triage：最早告警所在服务 = focus
    par 四路 Worker 并行（各自 boundedElastic）
        O->>DS: 指标序列 → Z-Score
    and
        O->>DS: 日志关键词 → 错误簇
    and
        O->>DS: trace_id → Span 链
    and
        O->>DS: focus → runbook 样例命中
    end
    O->>O: Ranker 确定性排序（ADR-410 只融合不重分析）
    O->>LLM: top-3 候选 + 证据计数 → 叙事报告
    LLM-->>O: RcaReport（entity 反序列化）
    Note over O,LLM: LLM 失败 → 确定性报告回退（confidence=0.5，根因链不丢）
    C->>O: GET /demo09/rca/reports/{incidentId}（报告台账查询）
```

**层级思想**（[调研 AIOps 2026 §RCA 编排]）：Triage 用启发式快速定位关注域；并行 Worker 各查一个数据源；Ranker 融合所有证据输出排序根因。**聚合环节不重新分析，只做融合**——旧稿把它叫 "Supervisor Agent"，但它的实现（步骤 4 的 `RootCauseRanker`）是**纯确定性 Java**，没有任何 LLM 参与也不需要提示词，叫"Agent"会误导读者以为这里有模型调用——本篇正名为 Ranker（语义主域判定：它是排序角色，不是会话角色）。

### 2.1 本节核对（编排理解）

- [ ] 能对图中 Triage/Worker×4/Ranker/LLM 摘要四个环节各说一句职责，并指出哪三处是纯确定性代码（Triage/Worker 检测/Ranker）。
- [ ] Worker 四路在代码中是 `Mono.zip` 并行（步骤 4 `gatherEvidence`），与图一致。
- [ ] Ranker 对应 `RootCauseRanker.rank`（确定性融合，ADR-410）；LLM 只在最后一步做叙事摘要。

## 3. 步骤流（抄一步、跑一步）

本篇结束时 rca 域长出的全部文件（**代码按步骤逐步出现，不要提前抄**；域归属以 [00-需求分析与架构设计 §3.1] 终态树为权威——`rca/controller/` 是本篇按"验证三出口需 curl 触发端点"裁定的微调项，00 树收官回填时补一行）：

```
demo.demo09/aiops/rca/                         # 第二层·根因分析域（本篇起步）
├── controller/                                # 第一层：RCA 触发/演练/报告端点薄壳
│   └── RcaController.java                     # 步骤 1 骨架（run 触发）→ 3 演练端点 → 5 报告查询（整类替换）
├── service/                                   # 第一层：根因编排主类（Triage→Worker→Ranker→摘要）
│   └── RcaOrchestrator.java                   # 步骤 1 骨架（HTTP 取 incident+Triage）→ 4 证据编排 → 5 LLM 摘要
├── tools/                                     # 第一层：*Tools 固定后缀（数据源 @Tool 工具）
│   └── ObservabilityTools.java                # 步骤 2 骨架（指标两工具）→ 3 追加 trace/logs 两工具
├── client/                                    # 第一层：*Client 固定后缀（数据源客户端，学习态假数据）
│   ├── PrometheusClient.java                  # 步骤 2：指标查询（学习态合成时序；生产态真实 HTTP API，§5）
│   └── TraceClient.java                       # 步骤 3：链路查询（学习态样例链；生产态 Tempo/Jaeger，§5）
├── MetricAnalyzer.java                        # 步骤 2：指标确定性分析（Z-Score，ADR-402）
├── LogIndexer.java                            # 步骤 3：日志索引（学习态内存样例簇；生产态 ELK，§5）
├── RootCauseRanker.java                       # 步骤 4：根因确定性排序（ADR-410）
├── RcaReport.java                             # 步骤 5：根因报告 record
├── MetricPoint.java                           # 步骤 2：指标点 record
├── MetricAnomaly.java                         # 步骤 2：指标异常 record
├── SpanInfo.java                              # 步骤 3：链路片段 record
├── LogCluster.java                            # 步骤 3：日志聚类 record
├── RootCauseCandidate.java                    # 步骤 4：根因候选 record
└── WorkerEvidence.java                        # 步骤 4：Worker 证据汇总 record
```

> 三个口径先说清：①**跨域零 Java 依赖**——rca 不 import `demo.demo09.aiops.alert.*` 任何类：取 incident 走 WebClient 自环 GET `/demo09/alerts/incidents`，用**本域视图 record**（步骤 1 嵌套进 `RcaOrchestrator`）承接 JSON——字段与 alert 域 `IncidentCluster` 对齐但类型独立，这正是生产态两域拆进程后的真实契约形态（消费方复制契约，不共享类型）。②**学习态假数据源**——Prometheus/ELK/OTel 三源用进程内合成数据（[00 §3.1] 映射表：Agent 学的是"怎么用数据源"，不是"怎么搭数据源"；客户端接口形态与生产态一致，§5 给真实接线），**零新依赖零新配置**。③**@Tool 工具与 Worker 的关系**——`ObservabilityTools` 是给 LLM 用的工具面（ADR-409），Worker 直接调用同一批底层组件（client/analyzer/indexer），两层共享数据源、互不绕过确定性过滤。

### 步骤 1：rca 域起步（跨域取 incident + 确定性 Triage）

**为什么**（三问）：①`RcaController` 与 `RcaOrchestrator` 骨架是干什么的？——前者是 RCA 的触发薄壳（`POST /demo09/rca/run/{incidentId}`），后者是编排主类：先跨域 HTTP 取回 incident，再用**确定性启发式**（簇内最早告警所在服务）锁定关注域 focus。②为什么第一步是"取数 + Triage"而不是接数据源？——Triage 是编排的第一环，它的输入只有 incident 本身（不依赖任何外部数据源）；先把"消费降噪产出"这条链打通并让 focus **日志可观察**，后续 Worker 才有明确的查询目标。③为什么这么写？——跨域取数用 WebClient 自环 `GET /demo09/alerts/incidents`（[00 §5.2] 口径：跨域调用一律 HTTP，学习态 `localhost:8081` 自调用与生产态拆进程后唯一区别是主机地址）；响应用本域视图 record 承接而不是 import alert 的 `IncidentCluster`——包间零 Java 依赖是硬约束（禁止 import 别包任何类），契约靠**字段名对齐**而非共享类型；Triage 保持纯函数（旧稿 `AlertEvent::startedAt` 的类型错引一并修正——视图 record 的告警项才有 `startedAt`）。视图 record 嵌进 `RcaOrchestrator` 类体（唯一生产者，不落顶层目录——00 篇 §3.1 嵌套口径）。

`demo/demo09/aiops/rca/controller/RcaController.java`（步骤 1 骨架：只有触发端点；演练端点步骤 3、报告查询步骤 5 长出）：

```java
package demo.demo09.aiops.rca.controller;

import demo.demo09.aiops.rca.service.RcaOrchestrator;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * RCA 端点（/demo09/rca/**）：run 触发编排（步骤 1）；
 * 演练端点（步骤 3，工具直调可观察）与报告查询（步骤 5）后续长出。
 */
@RestController
@RequestMapping("/demo09/rca")
public class RcaController {

    private final RcaOrchestrator orchestrator;

    public RcaController(RcaOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping("/run/{incidentId}")
    public Mono<Void> run(@PathVariable String incidentId) {
        return orchestrator.run(incidentId);
    }
}
```

`demo/demo09/aiops/rca/service/RcaOrchestrator.java`（步骤 1 骨架：跨域取 incident + 确定性 Triage；证据编排步骤 4、LLM 摘要步骤 5 长出）：

```java
package demo.demo09.aiops.rca.service;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

/**
 * RCA 编排主类：确定性计算先行、LLM 只读结论（ADR-402）。
 * 步骤 1 骨架 = 跨域取 incident + Triage；证据编排（步骤 4）与 LLM 摘要（步骤 5）后续长出。
 */
@Service
public class RcaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(RcaOrchestrator.class);

    /** 学习态自环：跨域 HTTP 调 alert 域端点；生产态两域拆进程只改这里的主机地址。 */
    private static final String ALERT_BASE = "http://localhost:8081";

    private final WebClient webClient;

    public RcaOrchestrator(WebClient.Builder webClientBuilder) {
        this.webClient = webClientBuilder.baseUrl(ALERT_BASE).build();
    }

    public Mono<Void> run(String incidentId) {
        return fetchIncident(incidentId)
                .doOnNext(incident -> {
                    String focus = deterministicTriage(incident);
                    log.info("RCA|triage|incidentId={}|focus={}", incidentId, focus);
                })
                .then();
    }

    /** 跨域取 incident：HTTP 自环 + 本域视图承接（包间零 Java 依赖，契约靠字段名对齐）。 */
    private Mono<IncidentView> fetchIncident(String incidentId) {
        return webClient.get()
                .uri("/demo09/alerts/incidents")
                .retrieve()
                .bodyToMono(IncidentView[].class)
                .map(Arrays::asList)
                .flatMapMany(Mono::justOrEmpty)
                .filter(i -> i.incidentId().equals(incidentId))
                .switchIfEmpty(Mono.error(new IllegalStateException("incident 不存在: " + incidentId)))
                .next();
    }

    /** ① Triage：确定性启发式——簇内最早告警所在服务为关注域（零 LLM 成本）。 */
    private String deterministicTriage(IncidentView incident) {
        return incident.alerts().stream()
                .min(Comparator.comparingLong(IncidentView.AlertView::startedAt))
                .map(a -> a.labels().getOrDefault("service", "unknown"))
                .orElse(incident.rootService());
    }

    /**
     * alert 域 incident 的本域视图（跨域 HTTP 契约复制——字段名与 alert/IncidentCluster
     * 及其内嵌 Alert 对齐，类型独立；嵌套进唯一生产者本类，不落顶层目录）。
     */
    record IncidentView(String incidentId, String rootService, List<AlertView> alerts) {}

    record AlertView(String alertName, String severity,
                     Map<String, String> labels, long startedAt) {}
}
```

**✅ 立即验证**（重启应用——先造一个 incident（02 篇步骤 3 的三连告警），再触发 RCA）：

```bash
# ① 造 incident：三连相关告警（同 02 篇步骤 3 材料，label 集各不同）
curl -s -X POST http://localhost:8081/demo09/alerts/webhook -H "Content-Type: application/json" \
  -d '{"alerts":[{"status":"firing","labels":{"alertname":"DbConnPoolHigh","severity":"critical","service":"order-db","instance":"db-01"},"annotations":{"summary":"连接池使用率 >90%"},"startsAt":"2026-09-11T09:05:00Z","fingerprint":"fp-R1"}]}' > /dev/null
curl -s -X POST http://localhost:8081/demo09/alerts/webhook -H "Content-Type: application/json" \
  -d '{"alerts":[{"status":"firing","labels":{"alertname":"OrderQuerySlow","severity":"warning","service":"order-db","instance":"db-01"},"annotations":{"summary":"订单查询变慢"},"startsAt":"2026-09-11T09:05:30Z","fingerprint":"fp-R2"}]}' > /dev/null
curl -s -X POST http://localhost:8081/demo09/alerts/webhook -H "Content-Type: application/json" \
  -d '{"alerts":[{"status":"firing","labels":{"alertname":"OrderQuerySlow","severity":"warning","service":"order-api","instance":"pod-7"},"annotations":{"summary":"订单查询变慢"},"startsAt":"2026-09-11T09:06:00Z","fingerprint":"fp-R3"}]}' > /dev/null

# ② 取 incidentId（清单第一行即最新簇）
INCIDENT_ID=$(curl -s http://localhost:8081/demo09/alerts/incidents | sed -E 's/.*"incidentId":"([^"]+)".*/\1/' | head -c 36)
echo "$INCIDENT_ID"

# ③ 触发 RCA
curl -s -X POST "http://localhost:8081/demo09/rca/run/$INCIDENT_ID"
# 预期输出：200 空体

grep "RCA|triage" 应用日志
# 预期输出（focus = 簇内最早告警所在服务——09:05:00 的 DbConnPoolHigh 在 order-db）：
# RCA|triage|incidentId=7c3b…|focus=order-db
```

#### 失败排查

`incident 不存在` → 步骤 ② sed 提取到多个 id 或簇台账为空（重启后内存清零，重跑 ①）；focus=unknown → 告警 labels 缺 `service`（回查 ① 的 curl 材料）。

---

### 步骤 2：指标链路（数据 record + 合成时序 + Z-Score + @Tool 工具面）

**为什么**（三问）：①这一组类是干什么的？——`MetricPoint`/`MetricAnomaly` 是指标域的数据载体（多方消费的登记 record，落 `rca/` 顶层）；`PrometheusClient` 是数据源客户端（`*Client` 固定后缀 → `client/`，学习态返回**合成时序**）；`MetricAnalyzer` 是确定性检测器（3σ/Z-Score，纯函数）；`ObservabilityTools` 是 LLM 的工具面（`@Tool` 注解把 Java 方法暴露为模型可调用工具，`*Tools` 固定后缀 → `tools/`）。②为什么此刻需要？——四路 Worker 里指标链路最典型（原始序列 → 确定性异常点），先把"数据源 → 确定性过滤 → 工具面"竖成一根柱子，步骤 3 的 Trace/日志链路照此复制。③为什么这么写？——**学习态合成时序是确定性的**（前 11 个点 50.0、第 12 个点 120.0——"故障注入"常量），curl 验证结果逐次一致，这是"假数据源"与"随机假数据"的区别：教学验证要可复现；`@Tool`/`@ToolParam` 是 Spring AI 2.0.0 真实注解（`org.springframework.ai.tool.annotation`，javap 实证），方法名即工具名（禁点号——OpenAI 兼容 API 400 实证教训）；工具描述里写明"确定性计算"——LLM 学会优先调它而不是要原始序列。演练端点（既有 `RcaController` 增量）让工具**接口可观察**——LLM 还没接（步骤 5），先能 curl 直调验证。

`demo/demo09/aiops/rca/MetricPoint.java`：

```java
package demo.demo09.aiops.rca;

/** 指标时序点（数据载体：客户端产出、分析器消费、工具面返回——多方消费落顶层）。 */
public record MetricPoint(long timestamp, double value, String metric, String service) {}
```

`demo/demo09/aiops/rca/MetricAnomaly.java`：

```java
package demo.demo09.aiops.rca;

/** 指标异常（3σ 检出）。zScore 让 LLM 与值班一眼看到"偏了几个标准差"。 */
public record MetricAnomaly(String service, String metric, long timestamp, double value, double zScore) {}
```

`demo/demo09/aiops/rca/client/PrometheusClient.java`（学习态合成时序；生产态真实 HTTP API 整类替换，§5——方法签名不变即替换缝）：

```java
package demo.demo09.aiops.rca.client;

import java.util.ArrayList;
import java.util.List;

import demo.demo09.aiops.rca.MetricPoint;
import org.springframework.stereotype.Component;

/**
 * 指标数据源客户端（学习态：确定性合成时序——前 11 点 50.0 + 末点 120.0"故障注入"）。
 * 生产态换真实 Prometheus HTTP API（GET /api/v1/query_range），§5；替换缝 = 本类方法签名。
 */
@Component
public class PrometheusClient {

    private static final int POINTS = 12;
    private static final double BASE = 50.0;
    private static final double SPIKE = 120.0;
    private static final long STEP_MS = 60_000L;

    /** 范围查询：学习态合成序列与真实 API 同形（List<MetricPoint>），调用方零改动。 */
    public List<MetricPoint> queryRange(String metric, long fromMs, long toMs) {
        List<MetricPoint> points = new ArrayList<>();
        for (int i = 0; i < POINTS; i++) {
            points.add(new MetricPoint(fromMs + (long) i * STEP_MS,
                    i == POINTS - 1 ? SPIKE : BASE, metric, serviceOf(metric)));
        }
        return points;
    }

    /** 学习态约定：指标名前缀即服务名（如 order-db.cpu.usage → order-db）。 */
    private String serviceOf(String metric) {
        return metric.contains(".") ? metric.substring(0, metric.indexOf('.')) : metric;
    }
}
```

`demo/demo09/aiops/rca/MetricAnalyzer.java`（确定性 Z-Score 检测，零 LLM 成本——ADR-402"程序计算"的落点）：

```java
package demo.demo09.aiops.rca;

import java.util.List;

import org.springframework.stereotype.Component;

/** 指标确定性分析：Z-Score（3σ）异常检测，纯函数，零 LLM 成本。 */
@Component
public class MetricAnalyzer {

    public List<MetricAnomaly> detectAnomalies(String service, String metric, List<MetricPoint> points) {
        if (points.isEmpty()) {
            return List.of();
        }
        double mean = points.stream().mapToDouble(MetricPoint::value).average().orElse(0);
        double std = stdDev(points, mean);
        if (std == 0) {
            return List.of();                     // 恒值序列无异常
        }
        return points.stream()
                .filter(p -> Math.abs(p.value() - mean) > 3 * std)
                .map(p -> new MetricAnomaly(service, metric, p.timestamp(), p.value(),
                        (p.value() - mean) / std))
                .toList();
    }

    private double stdDev(List<MetricPoint> points, double mean) {
        double sumSq = points.stream()
                .mapToDouble(p -> (p.value() - mean) * (p.value() - mean))
                .sum();
        return Math.sqrt(sumSq / points.size());
    }
}
```

`demo/demo09/aiops/rca/tools/ObservabilityTools.java`（步骤 2 骨架：指标两工具；trace/logs 两工具步骤 3 追加）：

```java
package demo.demo09.aiops.rca.tools;

import java.util.List;

import demo.demo09.aiops.rca.MetricAnalyzer;
import demo.demo09.aiops.rca.MetricAnomaly;
import demo.demo09.aiops.rca.MetricPoint;
import demo.demo09.aiops.rca.client.PrometheusClient;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 数据源工具面（ADR-409）：把指标/日志/Trace 查询封装为 LLM 可调用工具。
 * 工具设计要点：确定性过滤（Z-Score/聚类）在工具内部完成——LLM 只读结论，
 * 不把原始序列喂给模型（[调研 AIOps 2026 §CI 诊断的日志预消化]）。
 * 步骤 2 骨架只有指标两工具；trace/logs 两工具步骤 3 追加。
 */
@Component
public class ObservabilityTools {

    private final PrometheusClient prometheusClient;
    private final MetricAnalyzer metricAnalyzer;

    public ObservabilityTools(PrometheusClient prometheusClient, MetricAnalyzer metricAnalyzer) {
        this.prometheusClient = prometheusClient;
        this.metricAnalyzer = metricAnalyzer;
    }

    @Tool(description = "查询指标时序，支持范围查询。metric 如 'order-db.cpu.usage'")
    public List<MetricPoint> queryMetrics(
            @ToolParam(description = "指标名") String metric,
            @ToolParam(description = "开始时间(epoch ms)") long from,
            @ToolParam(description = "结束时间(epoch ms)") long to) {
        return prometheusClient.queryRange(metric, from, to);
    }

    @Tool(description = "对指标做 3σ 异常检测，返回异常点（确定性计算，LLM 无需读原始序列）")
    public List<MetricAnomaly> detectMetricAnomalies(
            @ToolParam(description = "服务名") String service,
            @ToolParam(description = "指标名") String metric,
            @ToolParam(description = "开始时间(epoch ms)") long from,
            @ToolParam(description = "结束时间(epoch ms)") long to) {
        return metricAnalyzer.detectAnomalies(service, metric,
                prometheusClient.queryRange(metric, from, to));
    }
}
```

`demo/demo09/aiops/rca/controller/RcaController.java` **整类替换为**（既有类增量：追加指标演练端点——工具直调的接口观察出口）：

```java
package demo.demo09.aiops.rca.controller;

import java.util.List;

import demo.demo09.aiops.rca.MetricAnomaly;
import demo.demo09.aiops.rca.service.RcaOrchestrator;
import demo.demo09.aiops.rca.tools.ObservabilityTools;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * RCA 端点（/demo09/rca/**）：run 触发编排（步骤 1）；
 * 演练端点（本步起）= 工具直调的接口观察出口（LLM 未接前先能 curl 验证数据链路）；
 * 报告查询（步骤 5）后续长出。
 */
@RestController
@RequestMapping("/demo09/rca")
public class RcaController {

    private final RcaOrchestrator orchestrator;
    private final ObservabilityTools observabilityTools;   // ★ 本步新增：注入工具面（步骤 1 版只有 orchestrator）

    // ★ 本步修改：构造器参数增加 observabilityTools（步骤 1 为单参）
    public RcaController(RcaOrchestrator orchestrator, ObservabilityTools observabilityTools) {
        this.orchestrator = orchestrator;
        this.observabilityTools = observabilityTools;
    }

    @PostMapping("/run/{incidentId}")
    public Mono<Void> run(@PathVariable String incidentId) {
        return orchestrator.run(incidentId);
    }

    // ★ 本步新增：指标异常演练端点——工具直调（学习态固定 1 小时窗口；合成时序与时间无关，结果确定）
    @GetMapping("/drill/anomalies")
    public List<MetricAnomaly> drillAnomalies(@RequestParam String service, @RequestParam String metric) {
        long to = System.currentTimeMillis();
        long from = to - 3_600_000L;
        return observabilityTools.detectMetricAnomalies(service, metric, from, to);
    }
}
```

**✅ 立即验证**（重启应用；合成时序 = 11×50.0 + 1×120.0，均值 55.83、σ≈19.35，末点 zScore≈3.32 > 3 应被检出）：

```bash
curl -s "http://localhost:8081/demo09/rca/drill/anomalies?service=order-db&metric=order-db.cpu.usage"
# 预期输出（恰好 1 条异常——确定性合成时序，逐次运行结果一致）：
# [{"service":"order-db","metric":"order-db.cpu.usage","timestamp":1786487000000,"value":120.0,"zScore":3.32}]
```

#### 失败排查

返回 `[]` → 检测阈值分支漏抄（`> 3 * std`）或合成时序常量不一致（`POINTS`/`SPIKE`）；404 → 演练端点没进替换块或 `@GetMapping` 路径拼写错。

---

### 步骤 3：Trace 与日志链路（两 record + 两客户端 + 工具面追加）

**为什么**（三问）：①这四个类是干什么的？——`SpanInfo`/`LogCluster` 是 Trace/日志域的数据载体；`TraceClient` 是链路查询客户端（`*Client` → `client/`，学习态返回**内存样例链**）；`LogIndexer` 是日志检索（无固定后缀 → `rca/` 平铺——旧稿它是 interface，学习态没有"按监控栈实现"的余地（零依赖纪律），直接给内存实现，生产态换 ELK 时才需要接口缝，§5）。②为什么此刻需要？——四路 Worker 还差两路的数据源；且 `ObservabilityTools` 的工具面补齐后，LLM（步骤 5）才能完成"查什么由它决定"的工具闭环。③为什么这么写？——学习态样例数据依然是**确定性**的：任何 traceId 都返回同一条"order-db 慢 Span 1500ms"样例链（演练语义：验证的是慢 Span 判定逻辑，不是数据真实性）；`LogIndexer.search` 按"关键词命中服务名或日志模板"过滤样例簇——focus 服务名天然是关键词（Triage 的输出直接复用）；工具面追加两工具是既有类**增量演化**（★ 标注），四工具凑齐 ADR-409 的"@Tool 化"。

`demo/demo09/aiops/rca/SpanInfo.java`：

```java
package demo.demo09.aiops.rca;

/** Trace Span 片段（durationMs > 1000 即慢 Span——Ranker 的加分判据）。 */
public record SpanInfo(String traceId, String spanId, String service, String operation, long durationMs) {}
```

`demo/demo09/aiops/rca/LogCluster.java`：

```java
package demo.demo09.aiops.rca;

/** 日志聚类结果（Drain 模板聚类先行——返回簇不返回原始大文本）。 */
public record LogCluster(String service, String pattern, int errorCount, long firstSeen) {}
```

`demo/demo09/aiops/rca/client/TraceClient.java`（学习态样例链；生产态 Tempo/Jaeger HTTP 实现整类替换，§5）：

```java
package demo.demo09.aiops.rca.client;

import java.util.List;

import demo.demo09.aiops.rca.SpanInfo;
import org.springframework.stereotype.Component;

/**
 * 链路数据源客户端（学习态：内存样例链——任何 traceId 返回同一条含慢 Span 的演练链）。
 * 生产态换 Tempo/Jaeger HTTP 查询，§5；替换缝 = getTrace 方法签名。
 */
@Component
public class TraceClient {

    /** 学习态演练链：order-db 的 query 慢 Span（1500ms）是根因信号的载体。 */
    private static final List<SpanInfo> SAMPLE_TRACE = List.of(
            new SpanInfo("t-demo", "span-1", "order-api", "GET /orders", 1620),
            new SpanInfo("t-demo", "span-2", "order-db", "jdbc/query", 1500),
            new SpanInfo("t-demo", "span-3", "order-db", "conn/pool/acquire", 1380),
            new SpanInfo("t-demo", "span-4", "cache", "redis/get", 12));

    public List<SpanInfo> getTrace(String traceId) {
        return SAMPLE_TRACE;   // 演练语义：学习态任何 traceId 返回同一样例链（确定性）
    }
}
```

`demo/demo09/aiops/rca/LogIndexer.java`（无固定后缀角色类，按 00 树落 `rca/` 平铺）：

```java
package demo.demo09.aiops.rca;

import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 日志检索（学习态：内存样例簇 + 关键词过滤；生产态 ELK 检索 + Drain 聚类，§5）。
 * 返回簇不返回原始文本——LLM 只读聚类结论（日志预消化）。
 */
@Component
public class LogIndexer {

    private static final List<LogCluster> SAMPLE_CLUSTERS = List.of(
            new LogCluster("order-db", "ERROR HikariPool-1 - Connection is not available", 47,
                    System.currentTimeMillis() - 1_800_000L),
            new LogCluster("order-api", "ERROR OrderService - query timeout after 30s", 31,
                    System.currentTimeMillis() - 1_700_000L),
            new LogCluster("cache", "WARN CacheMixin - evicted 1024 entries", 3,
                    System.currentTimeMillis() - 1_500_000L));

    /** 关键词命中服务名或日志模板即返回（学习态简化；生产态走 ELK 全文检索）。 */
    public List<LogCluster> search(String keyword, int windowMinutes) {
        return SAMPLE_CLUSTERS.stream()
                .filter(c -> c.service().contains(keyword) || c.pattern().contains(keyword))
                .toList();
    }
}
```

`demo/demo09/aiops/rca/tools/ObservabilityTools.java` **增量演化**（既有类：类内追加 trace/logs 两工具。构造器块**整块替换** + 类尾追加两方法）：

```java
    private final PrometheusClient prometheusClient;
    private final MetricAnalyzer metricAnalyzer;
    private final TraceClient traceClient;      // ★ 本步新增：链路客户端（client/ 目录，跨子包引用需显式 import）
    private final LogIndexer logIndexer;        // ★ 本步新增：日志检索（rca/ 平铺，跨子包引用需显式 import）

    // ★ 本步修改：构造器参数增加 traceClient 与 logIndexer（步骤 2 为两参）
    public ObservabilityTools(PrometheusClient prometheusClient, MetricAnalyzer metricAnalyzer,
                              TraceClient traceClient, LogIndexer logIndexer) {
        this.prometheusClient = prometheusClient;
        this.metricAnalyzer = metricAnalyzer;
        this.traceClient = traceClient;
        this.logIndexer = logIndexer;
    }
```

（import 补 `demo.demo09.aiops.rca.LogCluster`、`demo.demo09.aiops.rca.SpanInfo`、`demo.demo09.aiops.rca.client.TraceClient`。）

类尾**追加两个方法**（步骤 2 骨架无此二方法——既有类增量，随构造器替换一并落盘）：

```java
    // ★ 本步新增：链路查询工具——按 trace_id 取 Span 列表（慢 Span 由 Ranker 判定，工具不加工）
    @Tool(description = "按 trace_id 查询调用链，返回 Span 列表")
    public List<SpanInfo> queryTrace(
            @ToolParam(description = "trace_id") String traceId) {
        return traceClient.getTrace(traceId);
    }

    // ★ 本步新增：日志检索工具——返回聚类后的错误簇（不返回原始大文本）
    @Tool(description = "检索日志，按关键词过滤，返回聚类后的日志片段")
    public List<LogCluster> searchLogs(
            @ToolParam(description = "关键词") String keyword,
            @ToolParam(description = "时间窗口(分钟)") int windowMinutes) {
        return logIndexer.search(keyword, windowMinutes);
    }
```

`demo/demo09/aiops/rca/controller/RcaController.java` **增量演化**（既有类：类尾追加两演练端点——构造器与既有端点逐字不变）：

```java
    // ★ 本步新增：链路演练端点——样例链含 order-db 慢 Span 1500ms（Ranker 判据的可观察出口）
    @GetMapping("/drill/trace")
    public List<SpanInfo> drillTrace(@RequestParam String traceId) {
        return observabilityTools.queryTrace(traceId);
    }

    // ★ 本步新增：日志演练端点——focus 服务名作关键词（Triage 输出的直接复用）
    @GetMapping("/drill/logs")
    public List<LogCluster> drillLogs(@RequestParam String keyword) {
        return observabilityTools.searchLogs(keyword, 60);
    }
```

（import 补 `demo.demo09.aiops.rca.LogCluster`、`demo.demo09.aiops.rca.SpanInfo`。）

**✅ 立即验证**（重启应用；两出口各验一联）：

```bash
curl -s "http://localhost:8081/demo09/rca/drill/trace?traceId=t-demo"
# 预期输出（4 个 Span 的样例链——order-db 两条，jdbc/query 1500ms 是慢 Span）：
# [{"traceId":"t-demo","spanId":"span-1","service":"order-api","operation":"GET /orders","durationMs":1620},
#  {"traceId":"t-demo","spanId":"span-2","service":"order-db","operation":"jdbc/query","durationMs":1500},
#  {"traceId":"t-demo","spanId":"span-3","service":"order-db","operation":"conn/pool/acquire","durationMs":1380},
#  {"traceId":"t-demo","spanId":"span-4","service":"cache","operation":"redis/get","durationMs":12}]

curl -s "http://localhost:8081/demo09/rca/drill/logs?keyword=order-db"
# 预期输出（关键词命中 order-db 的错误簇；order-api 簇不含关键词不返回）：
# [{"service":"order-db","pattern":"ERROR HikariPool-1 - Connection is not available","errorCount":47,"firstSeen":1786485000000}]
```

#### 失败排查

trace 返回空 → `SAMPLE_TRACE` 常量没随类落盘；logs 返回 3 条 → 过滤条件漏写（`contains` 两分支只写了一支）。

---

### 步骤 4：证据编排与确定性排序（zip 四路 + Ranker）

**为什么**（三问）：①这三个类是干什么的？——`WorkerEvidence` 是四路 Worker 证据的汇总容器（`Mono.zip` 的结果载体）；`RootCauseCandidate` 是根因候选（排序输出）；`RootCauseRanker` 是确定性融合器——按"异常强度 + 最早异常时间 + 慢 Span 归属"打分排序。②为什么此刻需要？——Triage（步骤 1）给了 focus，数据源（步骤 2/3）给了一切原料，本步把它们装配成"证据 → 排序"的确定性主链——**LLM 还没进场**，报告先能用纯 Java 产出（步骤 5 的 LLM 只是在这之上做叙事）。③为什么这么写？——四路 Worker 各自 `subscribeOn(boundedElastic)`（客户端是同步方法，桥接到弹性线程池，WebFlux 铁律不阻塞 EventLoop）再 `Mono.zip` 并行；`runbookCitations` 用 `List<String>` 而不是独立 record——runbook 检索的语义主域在 knowledge 域（v6），v3 学习态由编排器**内嵌样例命中**（见下方 `sampleRunbooks`，唯一生产者本类），citation 以字符串承载跨域边界，v6 换 knowledge 域 HTTP 检索时只动这一个方法（00 树 `RunbookRetriever`/`RunbookHit` 权威落位 knowledge/，rca 不抢）；Ranker 只融合不重分析（ADR-410）——它读不到原始序列，只读各 Worker 已算好的结论。

`demo/demo09/aiops/rca/WorkerEvidence.java`：

```java
package demo.demo09.aiops.rca;

import java.util.List;

/** 四路 Worker 的证据汇总（Mono.zip 的结果容器；runbook citation 以字符串承载跨域边界——v6 换 knowledge 域检索）。 */
public record WorkerEvidence(
        List<MetricAnomaly> metrics,
        List<LogCluster> logs,
        List<SpanInfo> traces,
        List<String> runbookCitations) {}
```

`demo/demo09/aiops/rca/RootCauseCandidate.java`：

```java
package demo.demo09.aiops.rca;

/** 根因候选（Ranker 排序输出；confidence 由证据强度归一化而来，非 LLM 自评）。 */
public record RootCauseCandidate(String service, double confidence, String reason) {}
```

`demo/demo09/aiops/rca/RootCauseRanker.java`（Supervisor 环节的确定性融合——ADR-410 只融合不重分析）：

```java
package demo.demo09.aiops.rca;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 根因确定性排序：按"异常强度 + 错误簇规模 + 慢 Span 归属"打分，异常出现越早越像根因。
 * 只做融合，不重新分析——它读不到原始序列，只读各 Worker 已算好的结论（ADR-410）。
 */
@Component
public class RootCauseRanker {

    public List<RootCauseCandidate> rank(WorkerEvidence evidence) {
        Map<String, Double> score = new HashMap<>();
        Map<String, Long> firstAnomaly = new HashMap<>();

        // 指标异常：Z 分越高越像根因，出现越早越像
        for (MetricAnomaly a : evidence.metrics()) {
            score.merge(a.service(), a.zScore(), Double::sum);
            firstAnomaly.merge(a.service(), a.timestamp(), Math::min);
        }
        // 日志错误簇：错误条数越多越像（log1p 压缩量纲）
        for (LogCluster l : evidence.logs()) {
            score.merge(l.service(), Math.log1p(l.errorCount()) * 0.5, Double::sum);
            firstAnomaly.merge(l.service(), l.firstSeen(), Math::min);
        }
        // Trace 慢 Span（> 1s）：所在服务加分
        for (SpanInfo s : evidence.traces()) {
            if (s.durationMs() > 1000) {
                score.merge(s.service(), 1.0, Double::sum);
            }
        }

        long earliest = firstAnomaly.values().stream().mapToLong(v -> v).min().orElse(Long.MAX_VALUE);
        return score.entrySet().stream()
                .map(e -> new RootCauseCandidate(
                        e.getKey(),
                        normalize(e.getValue()),
                        reasonOf(e.getKey(), e.getValue(), firstAnomaly.getOrDefault(e.getKey(), earliest))))
                .sorted(Comparator.comparingDouble(RootCauseCandidate::confidence).reversed())
                .toList();
    }

    private double normalize(double raw) {
        return Math.min(1.0, Math.max(0.1, raw / 10.0));
    }

    private String reasonOf(String service, double score, long firstSeen) {
        return "service=" + service + " 异常强度得分 " + String.format("%.2f", score)
                + "，最早异常于 " + firstSeen;
    }
}
```

`demo/demo09/aiops/rca/service/RcaOrchestrator.java` **增量演化**（既有类：构造器块整块替换 → `run` 整方法替换 → 类内追加四方法。步骤 1 的 `fetchIncident`/Triage/视图 record 逐字保留）：

构造器块**整块替换为**（注入四路 Worker 的底层组件与排序器）：

```java
    private final WebClient webClient;
    private final PrometheusClient prometheusClient;   // ★ 本步新增：指标 Worker 数据源（步骤 1 骨架无）
    private final MetricAnalyzer metricAnalyzer;       // ★ 本步新增：指标确定性检测
    private final TraceClient traceClient;             // ★ 本步新增：Trace Worker 数据源
    private final LogIndexer logIndexer;               // ★ 本步新增：日志 Worker 数据源
    private final RootCauseRanker ranker;              // ★ 本步新增：确定性排序器

    // ★ 本步修改：构造器参数增加五个编排依赖（步骤 1 只有 WebClient.Builder）
    public RcaOrchestrator(WebClient.Builder webClientBuilder,
                           PrometheusClient prometheusClient,
                           MetricAnalyzer metricAnalyzer,
                           TraceClient traceClient,
                           LogIndexer logIndexer,
                           RootCauseRanker ranker) {
        this.webClient = webClientBuilder.baseUrl(ALERT_BASE).build();
        this.prometheusClient = prometheusClient;
        this.metricAnalyzer = metricAnalyzer;
        this.traceClient = traceClient;
        this.logIndexer = logIndexer;
        this.ranker = ranker;
    }
```

（import 补 `demo.demo09.aiops.rca.LogCluster`、`demo.demo09.aiops.rca.MetricAnalyzer`、`demo.demo09.aiops.rca.MetricAnomaly`、`demo.demo09.aiops.rca.MetricPoint`、`demo.demo09.aiops.rca.RootCauseCandidate`、`demo.demo09.aiops.rca.RootCauseRanker`、`demo.demo09.aiops.rca.SpanInfo`、`demo.demo09.aiops.rca.WorkerEvidence`、`demo.demo09.aiops.rca.client.PrometheusClient`、`demo.demo09.aiops.rca.client.TraceClient`、`reactor.core.publisher.Flux`、`reactor.core.scheduler.Schedulers`。）

`run` 方法**整方法替换为**（Triage 之后接证据编排与排序，排序结果走结构化日志出口）：

```java
    // ★ 本步修改：原为 Triage 打日志即止（步骤 1 骨架）——追加四路并行取证与确定性排序
    public Mono<Void> run(String incidentId) {
        return fetchIncident(incidentId)
                .flatMap(incident -> {
                    String focus = deterministicTriage(incident);
                    log.info("RCA|triage|incidentId={}|focus={}", incidentId, focus);
                    return gatherEvidence(incident, focus)
                            .doOnNext(evidence -> {
                                List<RootCauseCandidate> ranked = ranker.rank(evidence);
                                ranked.forEach(c -> log.info("RCA|ranked|incidentId={}|service={}|confidence={}|reason={}",
                                        incidentId, c.service(), c.confidence(), c.reason()));
                            });
                })
                .then();
    }
```

类内**追加四个方法**（四路取证、runbook 样例命中、traceId 提取、证据计数摘要）：

```java
    // ★ 本步新增：② Worker 四路证据并行拉取（各自 boundedElastic，互不阻塞 EventLoop）
    private Mono<WorkerEvidence> gatherEvidence(IncidentView incident, String focus) {
        long to = System.currentTimeMillis();
        long from = to - 3_600_000L;              // 前 1 小时窗口

        Mono<List<MetricAnomaly>> metrics = Mono.fromCallable(() ->
                        metricAnalyzer.detectAnomalies(focus, focus + ".cpu.usage",
                                prometheusClient.queryRange(focus + ".cpu.usage", from, to)))
                .subscribeOn(Schedulers.boundedElastic());

        Mono<List<LogCluster>> logs = Mono.fromCallable(() ->
                        logIndexer.search(focus, 60))
                .subscribeOn(Schedulers.boundedElastic());

        Mono<List<SpanInfo>> traces = Mono.fromCallable(() ->
                        traceClient.getTrace(firstTraceId(incident)))
                .subscribeOn(Schedulers.boundedElastic());

        Mono<List<String>> runbooks = Mono.fromCallable(() ->
                        sampleRunbooks(focus))
                .subscribeOn(Schedulers.boundedElastic());

        return Mono.zip(metrics, logs, traces, runbooks)
                .map(t -> new WorkerEvidence(t.getT1(), t.getT2(), t.getT3(), t.getT4()));
    }

    // ★ 本步新增：runbook 检索的学习态等价——内嵌样例命中（确定性）。v6 knowledge 域建成后
    //   本方法整方法替换为 HTTP 调 knowledge 域检索端点（RunbookRetriever 权威落位 knowledge/，跨域零 Java 依赖）
    private List<String> sampleRunbooks(String focus) {
        if (focus.contains("db")) {
            return List.of("[rb-001] 数据库连接池耗尽处置：扩容连接池→限流→重启（可逆性递增）");
        }
        if (focus.contains("cache")) {
            return List.of("[rb-002] 缓存命中率下降处置：检查淘汰策略→回源扩容");
        }
        return List.of();
    }

    // ★ 本步新增：从簇内告警 label 提取 trace_id（无则用固定演练 id——学习态样例链对任何 id 同形）
    private String firstTraceId(IncidentView incident) {
        return incident.alerts().stream()
                .map(a -> a.labels().getOrDefault("trace_id", ""))
                .filter(s -> !s.isBlank())
                .findFirst()
                .orElse("t-demo");
    }
```

**✅ 立即验证**（重启应用——重跑步骤 1 的三连告警材料再触发；排序结果全部来自确定性计算，不依赖 LLM/网络）：

```bash
INCIDENT_ID=$(curl -s http://localhost:8081/demo09/alerts/incidents | sed -E 's/.*"incidentId":"([^"]+)".*/\1/' | head -c 36)
curl -s -X POST "http://localhost:8081/demo09/rca/run/$INCIDENT_ID" > /dev/null

grep "RCA|" 应用日志
# 预期输出（triage 一行 + ranked 两行，service 按置信度降序——order-db 三源证据叠加得分最高）：
# RCA|triage|incidentId=7c3b…|focus=order-db
# RCA|ranked|incidentId=7c3b…|service=order-db|confidence=0.66|reason=service=order-db 异常强度得分 6.62，最早异常于 1786485000000
# RCA|ranked|incidentId=7c3b…|service=order-api|confidence=0.1|reason=service=order-api 异常强度得分 1.0，最早异常于 1786485000000
```

#### 失败排查

只有 triage 没有 ranked → `Mono.zip` 某一路抛错（四路 `fromCallable` 里任一 NPE 会让整链空转——回查构造器注入是否漏参）；confidence 恒 0.1 → score 未累积（三段 merge 循环漏抄一段）。

---

### 步骤 5：LLM 叙事摘要 + 报告台账（Supervisor 收口）

**为什么**（三问）：①`RcaReport` 与 summarize 是干什么的？——报告是 RCA 的最终交付物（根因链 + 证据 + 带 citation 的处置建议 + 整体置信度）；summarize 让 LLM 只读 top-3 候选与**证据计数**做叙事（不给原始序列——Token ≤ 2k 的来源）。②为什么此刻才接 LLM？——前四步已经证明了"没有 LLM 也能排序"（步骤 4 验证零模型调用）；LLM 的职责被压缩到"把确定性结论写成值班能读的话"，它失败了根因链也不丢（`onErrorResume` 回退确定性报告——confidence=0.5 显式标注）。③为什么这么写？——提示词**字段名逐字 camelCase**（`rootCauses`/`evidenceChain`/`recommendedAction`/`runbookRef`/`confidence`——与 record 字段逐字对齐，`entity(RcaReport.class)` 反序列化零映射配置；旧稿要求 snake_case `root_causes` 是隐性 bug，Jackson 按字段名匹配会得到全 null）；报告台账收在编排器类内 `ConcurrentHashMap`（每 incident 一份最新报告，`reportOf` 供查询端点——独立报告库属生产态，§5）；`ChatClient` 从自动装配 `ChatClient.Builder` 现取现建（02 篇同款，不建 config 装配类）。

`demo/demo09/aiops/rca/RcaReport.java`：

```java
package demo.demo09.aiops.rca;

import java.util.List;

/**
 * RCA 报告：根因链 + 证据 + 处置建议（runbookRef 是 citation，值班可快速验证——ADR-411）。
 * 字段名与 LLM 提示词逐字对齐（camelCase）——entity(...) 反序列化零映射配置。
 */
public record RcaReport(
        String incidentId,
        List<RootCauseCandidate> rootCauses,   // 按置信度排序
        List<String> evidenceChain,            // 指标/日志/trace 证据定位
        String recommendedAction,
        String runbookRef,                     // runbook citation；v3 学习态为样例命中，v6 换 knowledge 域检索
        double confidence                      // 整体置信度（LLM 自评；回退报告固定 0.5）
) {}
```

`demo/demo09/aiops/rca/service/RcaOrchestrator.java` **增量演化**（既有类：构造器块整块替换 → 类内追加报告台账与三个方法）：

构造器块**整块替换为**（注入 ChatClient——LLM 叙事摘要）：

```java
    private final WebClient webClient;
    private final PrometheusClient prometheusClient;
    private final MetricAnalyzer metricAnalyzer;
    private final TraceClient traceClient;
    private final LogIndexer logIndexer;
    private final RootCauseRanker ranker;
    private final ChatClient chatClient;               // ★ 本步新增：LLM 叙事摘要客户端（Builder 现取现建）

    /** 报告台账：每 incident 一份最新报告（学习态内存；生产态 rca_report 表，§5）。 */
    private final Map<String, RcaReport> reports = new ConcurrentHashMap<>();   // ★ 本步新增

    // ★ 本步修改：构造器参数增加 ChatClient.Builder（步骤 4 为六参）
    public RcaOrchestrator(WebClient.Builder webClientBuilder,
                           PrometheusClient prometheusClient,
                           MetricAnalyzer metricAnalyzer,
                           TraceClient traceClient,
                           LogIndexer logIndexer,
                           RootCauseRanker ranker,
                           ChatClient.Builder chatClientBuilder) {
        this.webClient = webClientBuilder.baseUrl(ALERT_BASE).build();
        this.prometheusClient = prometheusClient;
        this.metricAnalyzer = metricAnalyzer;
        this.traceClient = traceClient;
        this.logIndexer = logIndexer;
        this.ranker = ranker;
        this.chatClient = chatClientBuilder.build();   // ★ 本步新增
    }
```

（import 补 `demo.demo09.aiops.rca.RcaReport`、`java.util.Map`、`java.util.concurrent.ConcurrentHashMap`、`org.springframework.ai.chat.client.ChatClient`、`reactor.core.scheduler.Schedulers`——`Flux` 若步骤 4 已引入则保持。）

`run` 方法**整方法替换为**（ranked 日志后接摘要落账——本篇最终形态）：

```java
    // ★ 本步修改：原为 ranked 打日志即止（步骤 4 版）——追加 LLM 摘要与报告落账
    public Mono<Void> run(String incidentId) {
        return fetchIncident(incidentId)
                .flatMap(incident -> {
                    String focus = deterministicTriage(incident);
                    log.info("RCA|triage|incidentId={}|focus={}", incidentId, focus);
                    return gatherEvidence(incident, focus)
                            .flatMap(evidence -> {
                                List<RootCauseCandidate> ranked = ranker.rank(evidence);
                                ranked.forEach(c -> log.info("RCA|ranked|incidentId={}|service={}|confidence={}|reason={}",
                                        incidentId, c.service(), c.confidence(), c.reason()));
                                return summarize(incidentId, ranked, evidence)
                                        .doOnNext(report -> reports.put(incidentId, report));   // ★ 本步新增：报告落账（查询端点的数据源）
                            });
                })
                .then();
    }

    /** 报告查询（RcaController GET 的数据源）。 */
    public RcaReport reportOf(String incidentId) {   // ★ 本步新增：既有类上追加的方法（步骤 4 版无）
        RcaReport report = reports.get(incidentId);
        if (report == null) {
            throw new IllegalStateException("报告不存在: " + incidentId);
        }
        return report;
    }
```

类尾**追加两个方法**（LLM 摘要与确定性回退、提示词组装）：

```java
    // ★ 本步新增：③④ Supervisor 收口——LLM 只读 top-3 候选 + 证据计数做叙事；失败回退确定性报告
    private Mono<RcaReport> summarize(String incidentId,
                                      List<RootCauseCandidate> ranked,
                                      WorkerEvidence evidence) {
        List<RootCauseCandidate> top = ranked.subList(0, Math.min(3, ranked.size()));
        String runbookRef = evidence.runbookCitations().isEmpty() ? null : evidence.runbookCitations().get(0);

        return Mono.fromCallable(() -> chatClient.prompt()
                        .system("""
                                你是 RCA 报告撰写器。给定排序后的根因候选与证据计数，只输出 JSON，字段名逐字如下：
                                incidentId、rootCauses:[{service,confidence,reason}]、evidenceChain(字符串数组)、
                                recommendedAction、runbookRef(无则 null)、confidence(0-1 数字)。
                                只基于给定候选与证据，不臆测；证据不足时降低 confidence。
                                """)
                        .user(toPrompt(incidentId, top, evidence, runbookRef))
                        .call()
                        .entity(RcaReport.class))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(err -> {
                    log.warn("RCA|summary-fallback|reason={}（LLM 摘要失败，回退确定性报告）", err.getMessage());
                    return Mono.just(deterministicReport(incidentId, ranked, evidence, runbookRef));
                });
    }

    private String toPrompt(String incidentId, List<RootCauseCandidate> top,
                            WorkerEvidence evidence, String runbookRef) {
        StringBuilder sb = new StringBuilder("incidentId=").append(incidentId).append('\n');
        sb.append("候选根因（已按确定性评分排序）:\n");
        top.forEach(c -> sb.append("- ").append(c.service()).append(" (conf=")
                .append(String.format("%.2f", c.confidence())).append(") ").append(c.reason()).append('\n'));
        sb.append("证据计数：指标异常=").append(evidence.metrics().size())
                .append(" 日志簇=").append(evidence.logs().size())
                .append(" 慢Span=").append(evidence.traces().stream().filter(s -> s.durationMs() > 1000).count())
                .append('\n');
        if (runbookRef != null) {
            sb.append("相似 runbook: ").append(runbookRef).append('\n');
        }
        return sb.toString();
    }

    /** 确定性回退报告：根因链不依赖 LLM（ADR-402），confidence=0.5 显式标注降级。 */
    private RcaReport deterministicReport(String incidentId, List<RootCauseCandidate> ranked,
                                          WorkerEvidence evidence, String runbookRef) {
        return new RcaReport(incidentId, ranked,
                List.of("指标异常 " + evidence.metrics().size() + " 条；日志簇 " + evidence.logs().size()
                        + " 个；慢 Span " + evidence.traces().stream().filter(s -> s.durationMs() > 1000).count() + " 条"),
                "按 runbook 人工确认后处置（LLM 不可用）",
                runbookRef, 0.5);
    }
```

`demo/demo09/aiops/rca/controller/RcaController.java` **增量演化**（既有类：类尾追加报告查询端点——构造器与既有端点逐字不变）：

```java
    // ★ 本步新增：报告查询端点——RCA 结果的接口观察出口（GET 幂等可重放）
    @GetMapping("/reports/{incidentId}")
    public RcaReport report(@PathVariable String incidentId) {
        return orchestrator.reportOf(incidentId);
    }
```

（import 补 `demo.demo09.aiops.rca.RcaReport`。）

**✅ 立即验证**（重启应用——重跑材料触发 RCA，先查正常报告、再验 LLM 降级）：

```bash
INCIDENT_ID=$(curl -s http://localhost:8081/demo09/alerts/incidents | sed -E 's/.*"incidentId":"([^"]+)".*/\1/' | head -c 36)
curl -s -X POST "http://localhost:8081/demo09/rca/run/$INCIDENT_ID" > /dev/null

curl -s "http://localhost:8081/demo09/rca/reports/$INCIDENT_ID"
# 预期输出（rootCauses 与步骤 4 排序一致；rootCauses 之外的叙事字段因模型而异）：
# {"incidentId":"7c3b…","rootCauses":[{"service":"order-db","confidence":0.66,"reason":"service=order-db 异常强度得分 6.62，最早异常于 1786485000000"},{"service":"order-api","confidence":0.1,"reason":"…"}],"evidenceChain":["order-db 指标异常 1 条（zScore 3.32）与 HikariPool 错误簇 47 条互相印证；trace span-2/span-3 慢 Span 均落在 order-db"],"recommendedAction":"按 [rb-001] 扩容连接池（可逆）","runbookRef":"[rb-001] 数据库连接池耗尽处置：扩容连接池→限流→重启（可逆性递增）","confidence":0.85}

# 降级：把 DEEPSEEK_API_KEY 改错并重启，重跑触发 →
grep "RCA|summary-fallback" 应用日志
# 预期输出：
# RCA|summary-fallback|reason=401 …（LLM 摘要失败，回退确定性报告）
# 且 reports 查询仍 200：confidence=0.5、rootCauses 仍在（确定性部分不依赖 LLM）
# 验完把 DEEPSEEK_API_KEY 改回正确值再重启
```

#### 失败排查

report 404 → run 没跑完就查（LLM 调用秒级延迟，看 `RCA|ranked` 后是否有 brief 落账）或 `doOnNext` 落账段漏抄；rootCauses 全 null → 提示词字段名没按 camelCase 逐字写；连回退都没有 → `onErrorResume` 放在了 `subscribeOn` 之前被吞。

---

### 步骤 6：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 定位时效 | 编排全链路秒级出报告（LLM 摘要 1 次调用），MTTR 目标 ≤10 分钟含人工确认 | 步骤 5 run→report 时延 |
| 2 | 根因准确 | top-1 候选 = Triage focus 服务（三源证据叠加），排序确定性可复现 | 步骤 4 `RCA\|ranked` 日志（重跑逐字一致） |
| 3 | 证据可回溯 | 每份报告 evidenceChain 非空；rootCauses.reason 含最早异常时间戳 | 步骤 5 reports JSON |
| 4 | 成本可控 | LLM 只收 top-3 候选 + 证据计数（不含原始序列/原始日志） | 步骤 5 `toPrompt` 组装逻辑（代码核对项） |
| 5 | Runbook 引用 | 报告 runbookRef 带 citation（学习态样例命中；v6 换 knowledge 域混合检索） | 步骤 5 reports JSON |
| 6 | 跨域纪律 | rca 包 import 区无任何 `demo.demo09.aiops.alert.*`（人工核对项：静态纪律） | 各代码块 import 区 |
| 7 | 学习态纪律 | 零新依赖零新配置（无 pgvector/ELK/Prometheus 依赖）；EventLoop 零阻塞（Worker 全部 boundedElastic） | `mvn dependency:list`；`gatherEvidence` 代码核对 |

## 4. 生产态升级（学习态不落地，讲解用）

> 以下替换在学习态**全部不引入依赖、不写代码**——判定逻辑（Triage/Z-Score/聚类/排序/降级）不变，换的是数据源与存储的物理形态。

**① PrometheusClient 换真实 HTTP API**（需在 pom.xml 添加依赖：无——WebClient 在基线 webflux 内；需在 `application-demo09.yaml` 追加 `monitoring.prometheus.url: ${PROMETHEUS_URL}` 并以 `@Value` 注入）：

- `queryRange` 整方法替换为：`webClient.get().uri(uri -> uri.path("/api/v1/query_range").queryParam("query", metric).queryParam("start", fromMs / 1000).queryParam("end", toMs / 1000).queryParam("step", "60").build()).retrieve().bodyToMono(JsonNode.class)`，响应 `data.result[].values` 是 `[timestamp, "value"]` 数组，用 Jackson `readTree` 逐点映射 `MetricPoint`（概念代码——真实响应结构以你的 Prometheus 版本为准）
- 同步调用桥接：Worker 的 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 已就位，客户端内部改 `.block(Duration.ofSeconds(10))` 或保持全异步（返回 `Mono<List<MetricPoint>>`，`gatherEvidence` 同步改形）——二选一，全异步更优

**② TraceClient/LogIndexer 换真实后端**：Trace → Tempo/Jaeger HTTP API（按 trace_id 查 Span 链）；日志 → ELK `_search` + Drain 模板聚类先行（返回簇不返回原始大文本）。两类的公开方法签名即替换缝。

**③ runbook 检索换 knowledge 域**（v6 兑现）：`sampleRunbooks` 整方法替换为 HTTP 调 knowledge 域检索端点（`RunbookRetriever` 混合检索 + citation 证据分离，权威落位 knowledge/）；v6 前若需向量检索，pgvector（`spring-ai-starter-vector-store-pgvector`）+ `VectorStore.similaritySearch(SearchRequest...)` 为可选中间形态（概念代码，本地 2.0.0 jar 未含该 starter——需引入后 javap 实证）。

**④ 报告台账换 PostgreSQL**（需在 pom.xml 添加 `spring-boot-starter-jdbc` + `org.postgresql:postgresql`）：`rca_report(incident_id PRIMARY KEY, root_causes_json JSONB, evidence_chain JSONB, recommended_action TEXT, runbook_ref VARCHAR(128), confidence REAL, created_at BIGINT)` + `(created_at)` 索引；record 经 `JdbcClient` 序列化落库，`Mono.fromCallable(...).subscribeOn(boundedElastic)` 桥接。

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-409 | RCA 数据源全 @Tool 化 + Worker 确定性过滤 | 工具化让 Agent 可编排（步骤 2/3 四工具）；确定性过滤省 LLM 成本（原始序列不进提示词，步骤 5 `toPrompt` 只给计数） |
| ADR-410 | Ranker（Supervisor 环节）只融合不重分析 | 聚合环节重新分析会引入不一致；它读不到原始序列，只读 Worker 结论（步骤 4 `RootCauseRanker`） |
| ADR-411 | 处置建议带 citation | grounded 建议可被值班快速验证，防 LLM 幻觉处置（步骤 5 `RcaReport.runbookRef`；v3 样例命中、v6 换 knowledge 域混合检索） |

### 5.1 本节核对（ADR 一致性）

- [ ] ADR-409 落点 = 步骤 2/3 `ObservabilityTools` 的 `@Tool` 四件套；ADR-410 落点 = 步骤 4 `RootCauseRanker` 只融合；ADR-411 落点 = 步骤 5 `RcaReport.runbookRef`。
- [ ] 三条 ADR 与 [13-ADR架构决策记录 §3] 总账一致。

## 6. v3 的痛点（驱动下一迭代）

RCA 能定位了，但**处置环节暴露风险**：上周一起 DB 连接池故障，值班确认根因后，需要重启 3 个有状态 Pod——手动执行用了 20 分钟，且执行前没做风险评估。**高危动作需要"可逆性分级 + 审批闸门"才能安全自动化**。→ [04-自动处置HITL.md](04-自动处置HITL.md)

### 6.1 本节核对（痛点承接）

- [ ] "可逆性分级"由 [04 §2] 渐进自主阶梯承接；"审批闸门"由 [04 §3] HITL 审批流承接。
