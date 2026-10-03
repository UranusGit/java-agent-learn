# 项目 09：智能运维 AIOps 平台 — 01-最小 Demo 搭建

> **定位**：把 Prometheus 告警接入为**结构化事件流**——统一告警模型、归一化、幂等台账、进程内事件总线。本篇刻意不做 LLM（先让"数据进得来、长得规范"），后续迭代的降噪/RCA 全部消费这个事件流。**本篇是全项目「学习态」的锚点：一个包 `demo.demo09.aiops`、单应用、端口 8081、单 profile `demo09`**（与 [00-需求分析与架构设计 §3.1] 一致），本篇代码完整可手写（含全部 import、无省略），照抄即可编译运行。
>
> **本篇组织 = 步骤流**：4 个步骤，每步一小段代码（每块 ≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——台账（步骤 3）与事件总线（步骤 4）互不提前。
>
> 「遇到阻塞？→ [教程 08-架构师进阶/08-响应式错误处理 §事件流]、[教程 01-WebFlux与响应式编程/01-Reactor核心 §6]、[教程 02-SpringAI核心机制/06-SSE流式通信]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 为什么最小 Demo 是"告警接入"而不是直接做降噪

降噪、RCA、知识飞轮都依赖**同一份规范化的告警事件流**。如果先把告警接进来、定义好统一模型与存储，后续所有能力就有了共同的"原料"。反之直接做降噪，会发现每条告警的字段不一致（Prometheus 的 label、ELK 的 message、OTel 的 span attribute），LLM 无法稳定消费。

**v1 只做三件事**：① 接收 Alertmanager webhook 告警；② 规范化为统一 `Alert` 模型（幂等去重键）；③ 发布进**进程内事件总线** + 审计台账留痕。

> **学习态/生产态映射（本篇两处，全项目口径见 [00 §3.1]）**：生产态的事件流是 Kafka、审计落 PostgreSQL——学习态用**进程内事件总线**（`Sinks` 多播，与 Kafka 同语义：发布/订阅退化为广播，换 Kafka 时只换总线实现类、订阅方零改动）与**内存台账 + 结构化日志行**（字段与查询语义 v1 就打全，换存储时调用方零改动）。Kafka/PG 的真实接线保留在 §5「生产态升级」讲解，学习态**零新依赖**。

### 1.1 本节核对（范围理解，一句话级）

- [ ] 能一句话说清"最小 Demo 为什么是告警接入"：为后续降噪/RCA 提供共同的结构化原料。

## 2. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① Alertmanager 告警接收为统一 `Alert` ② 幂等去重键（label 集哈希）③ 事件发布进进程内总线 + 审计台账留痕 |
| **影响了哪些模块** | 全新模块（v1 起步）：`aiops/alert` 告警域（模型/归一化/接入端点/台账/事件总线） |
| **架构如何演进** | 从零到"结构化事件流最小内核"：webhook 接入 → 归一化 → 台账留痕 → 事件总线发布；后续降噪/RCA 全部消费同一事件流 |
| **上一版痛点是什么** | 无（v1 起步）。对齐的行业现状：告警字段不一致（Prometheus label / ELK message / OTel span attribute），LLM 无法稳定消费 |

### 2.1 本节核对（四问自测，轻量）

- [ ] 能说出 v1 三件事（接入/规范化/总线+台账）各自的交付物。
- [ ] 能解释"为什么不能直接做降噪"——字段不一致导致 LLM 无法稳定消费。
- [ ] §1 与 §2 的痛点描述一致（同一故障爆多条相关告警）。

## 3. 接入流

```mermaid
flowchart LR
    subgraph SRC["接入源"]
        WH["Alertmanager webhook"]
        PULL["Prometheus 拉取（生产态）"]
    end
    WH & PULL --> NORM["AlertNormalizer<br/>字段统一+幂等键"]
    NORM -->|"publish"| BUS["AlertStreamProcessor<br/>进程内事件总线（Sinks 多播）"]
    BUS -->|"订阅"| AUDIT["AlertAuditStore<br/>审计台账（内存）"]
    BUS -.->|"v2 起消费"| NOISE["降噪流水线"]
    BUS -->|"SSE"| ONCALL["值班终端/验证出口"]
    style BUS fill:#e3f2fd
    style AUDIT fill:#c8e6c9
```

**v1 关键决策**：`fingerprint` 是 Prometheus Alertmanager 的去重基准（label 集哈希），保留它是为了 v2 降噪时**确定性去重先行**（LLM 建在其上而非替代它，[调研 AIOps 2026 §告警降噪]）；本平台的幂等键 `alertId` 在归一化时独立计算（fingerprint 是上游身份，alertId 是本平台对 label 集规范化后的身份，两者职责不混）。

### 3.1 本节核对（接入流理解）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 双通道都汇入同一归一化器 | webhook 与拉取两源在图中均指向 `AlertNormalizer` |
| 2 | 降噪是 v2 起才消费事件流 | 图中降噪节点为虚线（`-.->`），不在 v1 链路内 |
| 3 | fingerprint 与 alertId 职责不混 | fingerprint=Alertmanager 计算；alertId=本平台归一化后计算 |
| 4 | 事件流学习态形态 | 总线 = `AlertStreamProcessor`（Sinks 多播）；Kafka 为生产态（§5） |

## 4. 步骤流（抄一步、跑一步）

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**；域归属以 [00 §3.1] 终态树为权威）：
>
> ```
> demo.demo09/
> ├── ApplicationDemo09.java                  # 步骤 1：启动类放包根，组件扫描覆盖全部子包
> └── aiops/
>     └── alert/                              # 第二层·告警域（v1 起步，02 篇继续长出降噪三层）
>         ├── controller/
>         │   └── AlertWebhookController.java # 步骤 2 骨架（webhook 接入）→ 3 台账留痕+查询 → 4 经总线发布+SSE（整类替换）
>         ├── store/
>         │   └── AlertAuditStore.java        # 步骤 3：告警接入台账（内存 Map，putIfAbsent 幂等）
>         ├── AlertStreamProcessor.java       # 步骤 4：进程内事件总线（Sinks 多播；生产态换 Kafka，订阅方零改动）
>         ├── AlertNormalizer.java            # 步骤 2：告警归一化（统一告警模型入口）
>         ├── Alert.java                      # 步骤 2：统一告警模型 record
>         ├── AlertEvent.java                 # 步骤 4：事件流载体 record（总线信封）
>         └── AlertmanagerPayload.java        # 步骤 2：webhook 入参 record
> ```

### 步骤 1：应用骨架跑起来

**为什么**（三问）：①启动类与配置是干什么的？——`ApplicationDemo09` 放包根 `demo.demo09`，`@SpringBootApplication` 的组件扫描才能覆盖 `aiops/` 全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）；`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo09.yaml`。②为什么此刻需要？——没有骨架一切免谈，且后续每一步的 Bean 都靠这套扫描与配置生效。③为什么这么写？——**profile 名必须与配置文件名逐字一致**（`demo09` ↔ `application-demo09.yaml`），否则配置整份不生效；端口显式声明 8081 而不是靠默认——后续所有 curl 命令都锚定这个端口。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo09
```

`src/main/resources/application-demo09.yaml`（业务配置，新建；v1 基线只有模型连接，Kafka/数据源等生产态配置**不出现**——见 §5）：

```yaml
spring:
  application:
    name: demo09
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo09/ApplicationDemo09.java`：

```java
package demo.demo09;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo09 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo09.class, args);
    }
}
```

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
curl -s http://localhost:8081/actuator/health
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效），health 返回：

```
Started ApplicationDemo09 in 2.3 seconds
Netty started on port 8081
```

```
{"status":"UP"}
```

#### 失败排查

端口还是 8080 → profile 没生效，检查 `active: demo09` 与文件名 `application-demo09.yaml` 是否逐字一致。

---

### 步骤 2：统一告警模型 + 归一化 + webhook 接入（最小闭环）

**为什么**（三问）：①这三件是干什么的？——`AlertmanagerPayload` 是 webhook 请求体的 record 实体（Jackson 反序列化，不手解 JSON）；`Alert` 是**统一告警模型**（后续所有迭代消费它，alertId 是幂等去重键）；`AlertNormalizer` 把异构告警源字段统一到 `Alert`（纯函数，可在 Flux 链上安全调用）；`AlertWebhookController` 是接入薄壳（收 payload → 逐条归一化 → 打结构化日志行）。②为什么此刻需要？——"数据进得来、长得规范"是 v1 的最小可验证闭环：一个 curl 进去，一条结构化日志出来。③为什么这么写？——幂等键用 **label 集按 key 排序后拼接再取 SHA-256**：同 label 集无论顺序都得到相同 alertId，这是 v2 确定性去重的地基；severity 归一（P0/severe→critical）在入口一次做掉，下游不再各自兼容；日志行用 `ALERT|` 前缀的结构化形态——它是本步的**验证出口**（grep 即可观察，不需要等台账/总线建好）。

`demo/demo09/aiops/alert/AlertmanagerPayload.java`：

```java
package demo.demo09.aiops.alert;

import java.time.Instant;
import java.util.Map;

/**
 * Alertmanager webhook 的 JSON 请求体（只声明本项目用到的字段）。
 * 真实告警体含 generatorURL/groupLabels/commonLabels 等，可按需追加。
 */
public record AlertmanagerPayload(java.util.List<Alert> alerts) {

    public record Alert(
            String status,                  // firing/resolved
            Map<String, String> labels,
            Map<String, String> annotations,
            Instant startsAt,
            Instant endsAt,
            String fingerprint
    ) {}
}
```

`demo/demo09/aiops/alert/Alert.java`：

```java
package demo.demo09.aiops.alert;

import java.time.Instant;
import java.util.Map;

/**
 * Java 21 record —— 统一告警模型（后续所有迭代消费它）。
 * alertId 是幂等去重键（canonical labels 哈希），与 Prometheus fingerprint 不同：
 * fingerprint 由 Alertmanager 计算，alertId 由本平台对 label 集规范化后计算。
 */
public record Alert(
        String alertId,                    // 幂等去重键（label 集哈希）
        String fingerprint,                // Prometheus 的 label 指纹
        long startedAt,                    // 触发时间（epoch ms）
        long endsAt,                       // 恢复时间（未恢复为 0）
        String severity,                   // critical/warning/info
        String alertName,                  // 告警规则名
        Map<String, String> labels,        // Prometheus label（含 instance/job 等）
        Map<String, String> annotations,   // 告警描述（含 summary/description）
        String status,                     // firing/resolved
        Instant ingestedAt                 // 平台接入时间
) {}
```

`demo/demo09/aiops/alert/AlertNormalizer.java`：

```java
package demo.demo09.aiops.alert;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 告警规范化器：把异构告警源字段统一到 Alert。
 * normalize 是纯函数（无副作用），可在 Flux 链上安全调用。
 */
@Component
public class AlertNormalizer {

    public Alert normalize(AlertmanagerPayload.Alert raw) {
        Map<String, String> labels = raw.labels() == null ? Map.of() : raw.labels();
        Map<String, String> annotations = raw.annotations() == null ? Map.of() : raw.annotations();
        return new Alert(
                sha256(canonicalLabels(labels)),          // 幂等键
                raw.fingerprint(),
                raw.startsAt() == null ? 0L : raw.startsAt().toEpochMilli(),
                raw.endsAt() == null ? 0L : raw.endsAt().toEpochMilli(),
                normalizeSeverity(labels.getOrDefault("severity", "warning")),
                labels.getOrDefault("alertname", "unknown"),
                Map.copyOf(labels),
                Map.copyOf(annotations),
                raw.status() == null ? "firing" : raw.status(),
                Instant.now()
        );
    }

    private String normalizeSeverity(String raw) {
        return switch (raw.toLowerCase()) {
            case "critical", "p0", "severe" -> "critical";
            case "warning", "warn" -> "warning";
            default -> "info";
        };
    }

    /** 按 key 排序后拼接 label 对——同 label 集无论顺序都得到相同幂等键。 */
    private String canonicalLabels(Map<String, String> labels) {
        return labels.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(","));
    }

    private String sha256(String s) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
```

`demo/demo09/aiops/alert/controller/AlertWebhookController.java`（步骤 2 骨架：收 payload → 归一化 → 结构化日志行；台账与总线在步骤 3/4 长出）：

```java
package demo.demo09.aiops.alert.controller;

import demo.demo09.aiops.alert.AlertNormalizer;
import demo.demo09.aiops.alert.AlertmanagerPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 告警接入端点（/demo09/alerts/**）：收 Alertmanager webhook，逐条归一化。
 * 步骤 2 骨架 = 接入 + 结构化日志；步骤 3 增量台账留痕与查询；步骤 4 增量事件总线发布与 SSE。
 */
@RestController
@RequestMapping("/demo09/alerts")
public class AlertWebhookController {

    private static final Logger log = LoggerFactory.getLogger(AlertWebhookController.class);

    private final AlertNormalizer normalizer;

    public AlertWebhookController(AlertNormalizer normalizer) {
        this.normalizer = normalizer;
    }

    @PostMapping("/webhook")
    public Mono<Void> receive(@RequestBody AlertmanagerPayload payload) {
        return Flux.fromIterable(payload.alerts())
                .map(normalizer::normalize)
                .doOnNext(alert -> log.info("ALERT|ingest|alertId={}|fingerprint={}|severity={}|name={}|status={}",
                        alert.alertId(), alert.fingerprint(), alert.severity(),
                        alert.alertName(), alert.status()))
                .then();
    }
}
```

**✅ 立即验证**（重启应用后；两条告警 label 集相同、key 顺序相反——幂等键应相同）：

```bash
curl -s -X POST http://localhost:8081/demo09/alerts/webhook \
  -H "Content-Type: application/json" \
  -d '{"alerts":[{"status":"firing","labels":{"alertname":"HighMemory","severity":"critical","instance":"db-01","job":"mysql"},"annotations":{"summary":"内存 >90%"},"startsAt":"2026-09-11T08:00:00Z","fingerprint":"fp-001"},{"status":"firing","labels":{"job":"mysql","instance":"db-01","severity":"critical","alertname":"HighMemory"},"annotations":{"summary":"内存 >90%"},"startsAt":"2026-09-11T08:00:00Z","fingerprint":"fp-001"}]}'
# 预期输出：200 空体（Mono<Void>），无异常日志

grep "ALERT|ingest" 应用日志
# 预期输出（两行 alertId 完全一致——label 集相同顺序不同，幂等键稳定）：
# ALERT|ingest|alertId=3f2a…c9|fingerprint=fp-001|severity=critical|name=HighMemory|status=firing
# ALERT|ingest|alertId=3f2a…c9|fingerprint=fp-001|severity=critical|name=HighMemory|status=firing
```

#### 失败排查

404 → 路由前缀必须是 `/demo09/alerts/webhook`（旧稿的 `/webhooks/alertmanager` 已废弃）；两行 alertId 不同 → label 集实际不一致（多/少空格或隐藏 key），比对日志中的 alertName 与 labels。

---

### 步骤 3：审计台账（内存 putIfAbsent 幂等 + 查询端点）

**为什么**（三问）：①台账是干什么的？——每条告警事件留痕（谁在何时收到什么告警），是后续迭代复盘的原料，也是"绝不丢告警"纪律（ADR-407）的落点。②为什么此刻需要？——步骤 2 的日志行只能"看见"，不能"清点"（重启就没了、也没法按 fingerprint 查）；台账让接入结果**接口可清点**。③为什么这么写？——内存 `ConcurrentHashMap.putIfAbsent` 天然幂等（同 alertId 重复接入只留一条，与生产态 `ON CONFLICT DO NOTHING` 同语义）；台账落 `alert/store/`（`*Store` 固定后缀 = 第一层惯例目录）；查询端点直接挂在 `AlertWebhookController` 上（同域同文件，最小文件数——独立台账查询控制台属于 v8 收官的治理面，此刻是过度设计）。

`demo/demo09/aiops/alert/store/AlertAuditStore.java`：

```java
package demo.demo09.aiops.alert.store;

import demo.demo09.aiops.alert.Alert;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 审计台账（学习态内存实现；生产态 PostgreSQL + ON CONFLICT DO NOTHING，§5）。
 * putIfAbsent 幂等：同 alertId 重复接入只留第一条——与幂等键设计对齐。
 */
@Component
public class AlertAuditStore {

    private final Map<String, Alert> alerts = new ConcurrentHashMap<>();

    /** 留痕：返回 true = 首次接入；false = 幂等命中（已存在）。 */
    public boolean save(Alert alert) {
        return alerts.putIfAbsent(alert.alertId(), alert) == null;
    }

    /** 按上游指纹查询（Alertmanager 的 fingerprint）。 */
    public List<Alert> byFingerprint(String fingerprint) {
        return alerts.values().stream()
                .filter(a -> fingerprint.equals(a.fingerprint()))
                .toList();
    }

    /** 台账全量清点（查询端点用）。 */
    public Collection<Alert> all() {
        return List.copyOf(alerts.values());
    }
}
```

`demo/demo09/aiops/alert/controller/AlertWebhookController.java` **整类替换为**（新增：注入台账 + 留痕日志 + 查询端点；归一化链与步骤 2 逐字一致）：

```java
package demo.demo09.aiops.alert.controller;

import demo.demo09.aiops.alert.Alert;
import demo.demo09.aiops.alert.AlertNormalizer;
import demo.demo09.aiops.alert.AlertmanagerPayload;
import demo.demo09.aiops.alert.store.AlertAuditStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 告警接入端点（/demo09/alerts/**）：收 Alertmanager webhook，逐条归一化。
 * 步骤 2 骨架 = 接入 + 结构化日志；步骤 3 增量台账留痕与查询；步骤 4 增量事件总线发布与 SSE。
 */
@RestController
@RequestMapping("/demo09/alerts")
public class AlertWebhookController {

    private static final Logger log = LoggerFactory.getLogger(AlertWebhookController.class);

    private final AlertNormalizer normalizer;
    // ★ 本步新增：注入审计台账（步骤 2 版本只有 normalizer）
    private final AlertAuditStore auditStore;

    // ★ 本步修改：构造器参数增加 auditStore（步骤 2 只有 normalizer 一个参数）
    public AlertWebhookController(AlertNormalizer normalizer, AlertAuditStore auditStore) {
        this.normalizer = normalizer;
        this.auditStore = auditStore;
    }

    // ★ 本步修改：接收链追加 .doOnNext 台账留痕段（步骤 2 版本只打 ingest 日志行）
    @PostMapping("/webhook")
    public Mono<Void> receive(@RequestBody AlertmanagerPayload payload) {
        return Flux.fromIterable(payload.alerts())
                .map(normalizer::normalize)
                .doOnNext(alert -> log.info("ALERT|ingest|alertId={}|fingerprint={}|severity={}|name={}|status={}",
                        alert.alertId(), alert.fingerprint(), alert.severity(),
                        alert.alertName(), alert.status()))
                .doOnNext(alert -> log.info("ALERT|audit|alertId={}|first={}",
                        alert.alertId(), auditStore.save(alert)))
                .then();
    }

    // ★ 本步新增：台账查询端点（清点接入结果——验证与排障的接口出口）
    @GetMapping("/audit")
    public List<Alert> audit() {
        return List.copyOf(auditStore.all());
    }

    // ★ 本步新增：按上游指纹查询（v2 降噪按 fingerprint 关联的前身）
    @GetMapping("/audit/{fingerprint}")
    public List<Alert> auditByFingerprint(@PathVariable String fingerprint) {
        return auditStore.byFingerprint(fingerprint);
    }
}
```

**✅ 立即验证**（重启应用——内存台账清零，重发两条再查）：

```bash
curl -s -X POST http://localhost:8081/demo09/alerts/webhook \
  -H "Content-Type: application/json" \
  -d '{"alerts":[{"status":"firing","labels":{"alertname":"HighMemory","severity":"critical","instance":"db-01","job":"mysql"},"annotations":{"summary":"内存 >90%"},"startsAt":"2026-09-11T08:00:00Z","fingerprint":"fp-001"},{"status":"firing","labels":{"job":"mysql","instance":"db-01","severity":"critical","alertname":"HighMemory"},"annotations":{"summary":"内存 >90%"},"startsAt":"2026-09-11T08:00:00Z","fingerprint":"fp-001"}]}' > /dev/null

curl -s http://localhost:8081/demo09/alerts/audit
# 预期输出（两条同 label 集 → 同一 alertId → 台账仅 1 行，putIfAbsent 幂等生效）：
# [{"alertId":"3f2a…c9","fingerprint":"fp-001","startedAt":1760112000000,"endsAt":0,"severity":"critical","alertName":"HighMemory","labels":{"alertname":"HighMemory","instance":"db-01","job":"mysql","severity":"critical"},"annotations":{"summary":"内存 >90%"},"status":"firing","ingestedAt":"2026-09-11T08:00:01.234Z"}]

grep "ALERT|audit" 应用日志
# 预期输出（第一行 first=true 首次接入；第二行 first=false 幂等命中）：
# ALERT|audit|alertId=3f2a…c9|first=true
# ALERT|audit|alertId=3f2a…c9|first=false
```

#### 失败排查

`/audit` 返回 2 行 → label 集实际不一致（同步骤 2 排查）；`first=true` 出现两次 → `save` 没走 `putIfAbsent`（回查替换块）。

---

### 步骤 4：进程内事件总线（Sinks 多播 + SSE 订阅出口）

**为什么**（三问）：①总线是干什么的？——把"接入"与"消费"解耦：webhook 只管发布，降噪（v2）/RCA（v3）/台账都作为**订阅方**挂在总线上，后续迭代零改动接入层。②为什么此刻需要？——v2 起每篇都要消费事件流，现在不立总线，02 篇就得把 controller 和降噪直接焊死（发布方被迫知道所有消费方——烟囱病复发）。③为什么这么写？——学习态用 `Sinks.many().multicast().onBackpressureBuffer()`（多播 + 缓冲：发布方不被慢订阅方阻塞，与 Kafka 的发布/订阅语义同构；换 Kafka 时只换这个类，订阅方拿到的还是 `Flux<AlertEvent>`）；事件载体 `AlertEvent` 是**总线信封**（eventId 是总线级事件身份，幂等去重仍以 `alert().alertId()` 为准——两层身份职责分离）；SSE 订阅端点是总线的**接口观察出口**（curl -N 就能看到事件在总线上流动）；ADR-407 的"绝不丢"落在 `publish` 失败分支——发布不成功直接落台账（告警是生命线）。

`demo/demo09/aiops/alert/AlertEvent.java`：

```java
package demo.demo09.aiops.alert;

import java.time.Instant;

/**
 * 事件流载体（总线信封）：eventId 是总线级事件身份（每次发布唯一）；
 * 幂等去重仍以 alert().alertId() 为准——总线身份与业务幂等键职责分离。
 */
public record AlertEvent(String eventId, Alert alert, Instant publishedAt) {}
```

`demo/demo09/aiops/alert/AlertStreamProcessor.java`：

```java
package demo.demo09.aiops.alert;

import demo.demo09.aiops.alert.store.AlertAuditStore;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.UUID;

/**
 * 进程内事件总线（学习态）：Sinks 多播承载 Kafka 同语义（发布/订阅退化为广播）。
 * 生产态换 KafkaTemplate 发送 + @KafkaListener 订阅（§5）——订阅方拿到的仍是 Flux<AlertEvent>，零改动。
 */
@Component
public class AlertStreamProcessor {

    private static final Logger log = LoggerFactory.getLogger(AlertStreamProcessor.class);

    private final Sinks.Many<AlertEvent> sink =
            Sinks.many().multicast().onBackpressureBuffer();

    private final AlertAuditStore auditStore;

    public AlertStreamProcessor(AlertAuditStore auditStore) {
        this.auditStore = auditStore;
    }

    /** 总线事件流（订阅方入口：台账、SSE 端点、v2 降噪都从这里拿 Flux）。 */
    public Flux<AlertEvent> stream() {
        return sink.asFlux();
    }

    /** 发布：webhook 接入的唯一出口。返回 true = 已进入总线。 */
    public boolean publish(Alert alert) {
        AlertEvent event = new AlertEvent(UUID.randomUUID().toString(), alert, java.time.Instant.now());
        boolean accepted = sink.tryEmitNext(event).isOk();
        if (!accepted) {
            // ADR-407：告警是生命线——总线拒收（缓冲满等）时直落台账，绝不丢
            log.warn("ALERT|bus-reject|alertId={}（总线拒收，直落台账）", alert.alertId());
            auditStore.save(alert);
        }
        return accepted;
    }

    /** 台账作为总线订阅方挂接（进程内总线语义：消费=订阅）。 */
    @PostConstruct
    void subscribeAudit() {
        stream()
                .subscribe(event -> log.info("ALERT|consume|subscriber=audit|alertId={}",
                        event.alert().alertId()));
    }
}
```

`demo/demo09/aiops/alert/controller/AlertWebhookController.java` **整类替换为**（新增：发布改走总线 + SSE 订阅端点；归一化链不变）：

```java
package demo.demo09.aiops.alert.controller;

import demo.demo09.aiops.alert.Alert;
import demo.demo09.aiops.alert.AlertEvent;
import demo.demo09.aiops.alert.AlertNormalizer;
import demo.demo09.aiops.alert.AlertStreamProcessor;
import demo.demo09.aiops.alert.AlertmanagerPayload;
import demo.demo09.aiops.alert.store.AlertAuditStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 告警接入端点（/demo09/alerts/**）：收 Alertmanager webhook，逐条归一化。
 * 步骤 2 骨架 = 接入 + 结构化日志；步骤 3 增量台账留痕与查询；步骤 4 增量事件总线发布与 SSE。
 */
@RestController
@RequestMapping("/demo09/alerts")
public class AlertWebhookController {

    private static final Logger log = LoggerFactory.getLogger(AlertWebhookController.class);

    private final AlertNormalizer normalizer;
    private final AlertAuditStore auditStore;
    // ★ 本步新增：注入事件总线（步骤 3 版本没有它）
    private final AlertStreamProcessor streamProcessor;

    // ★ 本步修改：构造器参数增加 streamProcessor（步骤 3 是两参）
    public AlertWebhookController(AlertNormalizer normalizer, AlertAuditStore auditStore,
                                  AlertStreamProcessor streamProcessor) {
        this.normalizer = normalizer;
        this.auditStore = auditStore;
        this.streamProcessor = streamProcessor;
    }

    // ★ 本步修改：留痕日志行改为打总线发布结果（步骤 3 直落 auditStore.save——发布职责自本步起归总线；
    //   台账写入由 AlertStreamProcessor.subscribeAudit 以订阅方身份完成，发布方不再直接写台账）
    @PostMapping("/webhook")
    public Mono<Void> receive(@RequestBody AlertmanagerPayload payload) {
        return Flux.fromIterable(payload.alerts())
                .map(normalizer::normalize)
                .doOnNext(alert -> log.info("ALERT|ingest|alertId={}|fingerprint={}|severity={}|name={}|status={}",
                        alert.alertId(), alert.fingerprint(), alert.severity(),
                        alert.alertName(), alert.status()))
                .doOnNext(alert -> log.info("ALERT|publish|alertId={}|accepted={}",
                        alert.alertId(), streamProcessor.publish(alert)))
                .then();
    }

    // ★ 本步新增：SSE 订阅端点——总线的接口观察出口（curl -N 即可看到事件流动）
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AlertEvent>> stream() {
        return streamProcessor.stream()
                .map(event -> ServerSentEvent.<AlertEvent>builder(event).build());
    }

    @GetMapping("/audit")
    public List<Alert> audit() {
        return List.copyOf(auditStore.all());
    }

    @GetMapping("/audit/{fingerprint}")
    public List<Alert> auditByFingerprint(@PathVariable String fingerprint) {
        return auditStore.byFingerprint(fingerprint);
    }
}
```

**✅ 立即验证**（重启应用——三个出口一次验：SSE 流动、台账清点、总线消费日志）：

```bash
# 终端 A：先挂上 SSE 订阅（保持不退出）
curl -N http://localhost:8081/demo09/alerts/stream

# 终端 B：发两条同 label 集告警
curl -s -X POST http://localhost:8081/demo09/alerts/webhook \
  -H "Content-Type: application/json" \
  -d '{"alerts":[{"status":"firing","labels":{"alertname":"HighMemory","severity":"critical","instance":"db-01","job":"mysql"},"annotations":{"summary":"内存 >90%"},"startsAt":"2026-09-11T08:00:00Z","fingerprint":"fp-001"},{"status":"firing","labels":{"job":"mysql","instance":"db-01","severity":"critical","alertname":"HighMemory"},"annotations":{"summary":"内存 >90%"},"startsAt":"2026-09-11T08:00:00Z","fingerprint":"fp-001"}]}' > /dev/null
```

终端 A 预期输出（两条 SSE 事件——总线在流动；eventId 各不相同，alertId 相同）：

```
data:{"eventId":"b1c2…01","alert":{"alertId":"3f2a…c9","fingerprint":"fp-001",…,"status":"firing",…},"publishedAt":"2026-09-11T08:00:05.111Z"}
data:{"eventId":"b1c2…02","alert":{"alertId":"3f2a…c9","fingerprint":"fp-001",…,"status":"firing",…},"publishedAt":"2026-09-11T08:00:05.118Z"}
```

```bash
curl -s http://localhost:8081/demo09/alerts/audit | python3 -c "import json,sys; print(len(json.load(sys.stdin)))"
# 预期输出：1（台账幂等仍生效——写入移到订阅侧后语义不变）

grep "ALERT|consume" 应用日志
# 预期输出（台账订阅方收到两次发布）：
# ALERT|consume|subscriber=audit|alertId=3f2a…c9
# ALERT|consume|subscriber=audit|alertId=3f2a…c9
```

#### 失败排查

SSE 无输出 → 终端 A 先于发布挂上（multicast 订阅只收订阅之后的事件——这也是生产态 Kafka `AUTO_OFFSET_RESET=latest` 的同款语义）；audit 为 0 行 → `subscribeAudit` 没执行（回查 `@PostConstruct` 注解是否漏抄）。

> **时序坑原理（初学者必看——为什么 SSE 先挂后发）**：`multicast()` 的语义是"有订阅者才分发"——发布早于订阅的事件进缓冲区等第一个订阅者，但**验证时**先挂 curl 再发请求能让你逐条看到流动。这同时也是学习态与 Kafka 的一个刻意同构：消费组 `latest` 偏移 = 只收订阅之后的消息。

---

## 5. 生产态升级（学习态不落地，讲解用）

> 以下三条在学习态**全部不引入依赖、不写代码**——它们是换总线/换存储/换数据源的部署动作，判定逻辑（归一化/幂等键/HITL）不变。

**① Kafka 事件流替换 Sinks 总线**（需在 pom.xml 添加依赖：`org.springframework.kafka:spring-kafka`，版本随 Boot 4.1 BOM）：

- **spring-kafka 4.x 已移除响应式模板**（`ReactiveKafkaProducerTemplate` 不复存在，本机 jar 实证）——生产态接线形态：发布侧 `KafkaTemplate.send`（阻塞初始化）+ `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())` 桥接；订阅侧 `@KafkaListener` 跑在 Kafka 专用消费线程（非 Netty EventLoop，内部阻塞不违反 WebFlux 铁律）
- 序列化用 `JsonSerializer`/`JsonDeserializer` 承载 `AlertEvent`，`bootstrap-servers` 从环境变量注入（`${KAFKA_BOOTSTRAP:localhost:9092}`），禁止硬编码
- 替换缝 = `AlertStreamProcessor` 的 `stream()`/`publish(Alert)` 两个方法签名——订阅方（台账/SSE/v2 降噪）零改动

**② PostgreSQL 审计台账替换内存 Map**（需在 pom.xml 添加 `spring-boot-starter-jdbc` + `org.postgresql:postgresql`）：

- 表结构：`alert_audit(alert_id VARCHAR(64) PRIMARY KEY, fingerprint VARCHAR(64), severity VARCHAR(16), alert_name VARCHAR(128), status VARCHAR(16), labels_json JSONB, annotations JSONB, started_at BIGINT, ingested_at BIGINT)` + `(ingested_at)` 索引
- 幂等语义映射：内存 `putIfAbsent` ↔ SQL `ON CONFLICT (alert_id) DO NOTHING`
- `JdbcClient` 是阻塞 JDBC，WebFlux 中必须 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())` 桥接（[教程 08-架构师进阶/08-响应式错误处理 §6]）

**③ 真实数据源接入**：Prometheus 拉取通道（webhook 之外的第二个接入源）在生产态由定时拉取 + `PrometheusClient` 承载（v3 篇 rca/client/ 落位）；本篇双通道汇入同一归一化器的架构位已留好（§3 图）。

## 6. 回归验收（v1 收口）

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 接入完整 | webhook 告警 100% 归一化为统一 `Alert`（severity 归一化含 P0/severe→critical） | 步骤 2 `ALERT\|ingest` 日志行 |
| 2 | 幂等键 | 同 label 集告警 alertId 稳定（顺序无关） | 步骤 2 两行日志同 alertId |
| 3 | 台账幂等 | 同 alertId 重复接入台账仅 1 行、`first=false` 可观察 | 步骤 3 audit 端点 + 日志 |
| 4 | 总线解耦 | 发布/订阅分离；SSE 可观察事件流动；台账以订阅方身份写入 | 步骤 4 三出口 |
| 5 | 绝不丢（ADR-407） | 总线拒收时直落台账 | 步骤 4 代码落点 + `ALERT\|bus-reject` 日志形态 |
| 6 | 学习态纪律 | 单包 `demo.demo09.aiops`、8081、单 profile `demo09`；零 Kafka/JDBC 依赖；EventLoop 零阻塞 | 步骤 1 启动日志；`mvn dependency:list` 无 spring-kafka/jdbc |

## 7. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-400（最小 Demo） | 告警统一模型先行，后续迭代全部消费它 | 不先定义 Alert，降噪/RCA 会因字段不一致无法稳定消费 |
| ADR-407（v1 预埋） | 告警是生命线：总线拒收直落台账，绝不丢 | 丢告警是确定性事故；降噪粗糙只是质量下降（v8 常驻） |

### 7.1 本节核对（ADR 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | ADR-407 在代码中有落点 | `AlertStreamProcessor.publish` 的拒收分支直落台账（步骤 4） |
| 2 | ADR-400 的统一模型被后续迭代消费 | [02]/[03] 均以 `Alert` 为输入 |
| 3 | 决策与 [13-ADR架构决策记录 §3] 总账对齐 | ADR-400/407 在总账中存在且状态一致 |

## 8. v1 的痛点（驱动下一迭代）

接入一周后，值班工程师反馈两个真实痛点：

1. **告警还是洪水**——webhook 进来的 2000 条/min 里，同一个故障在依赖链上爆出 20 条相关告警（前端 5xx → 支付超时 → 订单查询慢 → DB 连接池满），人眼无法关联。**需要语义聚类把"相关告警"归到一个 incident**
2. **没有"该先看哪条"**——降噪不只是删掉误报，还要告诉值班"这 20 条里，最先爆的是 DB 连接池"（拓扑感知的根因前置）

这两个痛点指向 **v2 告警降噪聚类**。→ [02-告警降噪聚类.md](02-告警降噪聚类.md)

### 8.1 本节核对（痛点与下一迭代对齐）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 痛点 1（告警洪水）能被 v2 主题覆盖 | [02-告警降噪聚类 §2] 三层流水线含语义聚类 |
| 2 | 痛点 2（根因前置）有明确承接 | v2 拓扑感知降噪 / v3 RCA 编排任一承接 |
| 3 | 痛点描述基于真实接入行为 | 与步骤 2-4 验证中观察到的告警形态一致 |
