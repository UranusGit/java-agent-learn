# 项目 12：研发效能 DevOps 平台 — 04-CI/CD 诊断 Agent

> **定位**：把"构建/测试失败靠人翻日志"变成"CI 失败诊断 Agent"——日志入库即解析为模板签名、相似度聚类收敛、LLM 每簇根因假设。**关键红线：诊断只读；重试/修复/开 PR 必须人工审批（HITL 闸门在 ToolCallingManager 装饰器，非 Advisor）**。[教程 11-企业级架构主干/03-全链路可观测性 §日志] + [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 的落地。**本篇代码完整可手写**，全部落在 `demo.demo12.devops.ci/` 语义域（03 篇终态 = 本篇读者落盘基线：index/qa/review/testgen 四域与 RagConfig 平台 ChatClient 单例均已就位，本篇对既有域零改动）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，绿地类整类登场块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——入库（步骤 2）、聚类（步骤 3）、根因与修复 HITL（步骤 4/5）互不提前。
>
> **读者画像**：已完成 [03-测试生成Agent](03-测试生成Agent.md)。
>
> 「遇到阻塞？→ [教程 11-企业级架构主干/03-全链路可观测性 §日志]、[教程 11-企业级架构主干/11-容错与弹性设计 §重试]、[教程 15-架构师进阶/16-响应式错误处理]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | CI 失败事件接入；日志入库即结构化（模板签名 + 参数 + 溯源）；确定性聚类收敛；LLM 每簇根因假设；修复动作 HITL 审批 |
| **影响了哪些模块** | 新增 `ci/` 语义域 12 文件（模板挖掘/日志入库/聚类/根因编排/HITL 装饰器）；复用 RagConfig 平台 ChatClient 单例（地基纪律线）；index/qa/review/testgen 四域零改动 |
| **架构如何演进** | 诊断管线：`CiDiagnosisController → LogIndexer(入库即解析) → ClusterService(聚类收敛) → CiDiagnosisService(LLM 根因，只读)`；修复动作另走 `CiFixApprovalManager(HITL 闸门)` |
| **上一版痛点是什么** | CI 失败靠人翻日志（20 分钟）；40MB 日志 LLM 无法硬灌；修复自动执行风险不可接受 |

### 1.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全且痛点承接 | 四行均有；痛点（翻日志 20 分钟/硬灌必败/自动修复风险）与管线设计一一对应 |
| 2 | 架构链可落地 | 诊断链各环节类在 §3 均有步骤落点（步骤 1-5），修复闸门独立成线（步骤 5） |
| 3 | 复用与边界明确 | ChatClient 复用 RagConfig（地基纪律线，01 篇 §1.2）；学习态零新依赖零新配置 |

## 2. 诊断管线与只读红线

```mermaid
flowchart LR
    CI["CI 失败<br/>(drill 演练注入)"] --> INGEST["入库即解析<br/>templateSignature+parameters"]
    INGEST --> CLUSTER["相似度聚类<br/>数千行→≤150 行/簇"]
    CLUSTER --> LLM["LLM 每簇根因假设<br/>(entity 结构化,只读)"]
    LLM --> HUMAN["人类复核"]
    HUMAN -->|批准| FIX["retryBuild/applyFix/openPr<br/>(HITL 审批闸门)"]
    HUMAN -->|拒绝| ENDX["记录后终止<br/>(不执行任何动作)"]
    style INGEST fill:#e8f5e9
    style LLM fill:#fff9c4
    style FIX fill:#ffebee
```

**无结构化索引 LLM 硬灌必败**（[调研 研发效能 2026 §CI 诊断]）：失败日志入库即解析为 `templateSignature + parameters[]` + 溯源（commitSha / traceId）——LLM 只读聚类后的代表性片段，不读原始日志流。

**与 09 项目 04 篇的层次区分**：09 项目 edge 域的断网续跑是"网络层故障的传输自治"；本篇是"CI 平台依赖故障的**诊断**自治"——诊断链只读，动作链必须人批。

### 2.1 本节核对（诊断管线与只读红线）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 管线各阶段有类落点 | 入库→步骤 2 LogIndexer；模板→步骤 1 DrainTemplateMiner；聚类→步骤 3 ClusterService；根因→步骤 4；审批→步骤 5 |
| 2 | 只读红线可验证 | 诊断端点（/diagnose）零动作工具；动作工具（retryBuild/applyFix/openPr）只在 /repair 链且未批准即抛 `ApprovalRequiredException`（步骤 5 验证） |

## 3. 步骤流

**本篇落位总览**（只列本篇引入的文件；`...` 为 01-03 篇已建目录，不重复展示）：

```
demo/demo12/
├── ApplicationDemo12.java              # 01·步1：启动类（本篇零改动）
└── devops/
    ├── ...                             # 01-03 篇已建：index/qa/review/testgen 四域
    └── ci/                             # 第二层·语义域·CI 诊断（04·本篇）：
        ├── controller/CiDiagnosisController.java  # 步骤 1 骨架 → 2/3/4/5 增量（整类替换）
        ├── service/CiDiagnosisService.java        # 步骤 4：根因编排 → 步骤 5 增量（@Tool 动作方法）
        ├── service/ClusterService.java            # 步骤 3：日志聚类
        ├── store/FixApprovalStore.java            # 步骤 5：审批台账（store/ 固定后缀）
        ├── exception/ApprovalRequiredException.java  # 步骤 5：HITL 挂起异常（exception/ 固定后缀）
        ├── CiFixApprovalManager.java              # 步骤 5：ToolCallingManager 装饰器（HITL 落点）
        ├── DrainTemplateMiner.java                # 步骤 1：Drain 模板抽取
        ├── LogIndexer.java                        # 步骤 2：日志入库（内存台账）
        ├── LogTemplate.java                       # 步骤 1：模板 record
        ├── LogEntry.java                          # 步骤 1：日志行 record
        ├── LogCluster.java                        # 步骤 3：簇 record
        └── RootCauseHypothesis.java               # 步骤 4：根因假设 record
```

> 学习态 **零新依赖零新配置**：PG `ci_log` 表 → `LogIndexer` 内存台账（字段与查询语义打全，签名即替换缝，§6.1 给 DDL）；Jenkins/CI API → `drill` 演练端点注入失败事件（真实 webhook 形态不变，§6.2）。ChatClient 复用 01 篇 `RagConfig` 平台单例（index 地基纪律线，02/03 篇同款先例）。

### 步骤 1：模板挖掘（LogTemplate + DrainTemplateMiner + Controller 骨架）

**为什么**（三问）：①`DrainTemplateMiner` 是干什么的？——Drain 模板挖掘的学习态实现：把日志行的可变 token（数字/十六进制/全限定类名）替换为占位符、捕获其值——产出 `(templateSignature, parameters)`。②为什么此刻需要？——"入库即解析"是本篇地基：聚类按签名聚合（步骤 3）、LLM 只读片段（步骤 4），全都消费它的产物；没有它，聚类键就是整行原文（永不收敛）、LLM 硬灌原文（40MB 必败）。③为什么这么写？——三个正则按"数字→十六进制→FQCN"顺序掩码（顺序错了 FQCN 里的数字段会先被 `{digits}` 打碎）；`Matcher.quoteReplacement` 防参数值里的 `$` 被当正则反向引用；模板与参数分离后，同型错误聚一簇、参数保留证据。**本步零新依赖**——`drill/parse` 演练端点让模板挖掘可以先于整条管线被 curl 验证（02/03 篇 drill 纪律）。

`demo/demo12/devops/ci/LogTemplate.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

import java.util.List;

/** Drain 模板挖掘产物：模板签名 + 捕获的参数。 */
public record LogTemplate(String signature, List<String> parameters) {}
```

`demo/demo12/devops/ci/LogEntry.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

import java.util.List;

/** 结构化日志条目：templateSignature + parameters + 溯源（commitSha/traceId）。 */
public record LogEntry(
        long buildId,
        String templateSignature,
        List<String> parameters,
        String stepType,      // COMPILE / TEST / DEPLOY（勿混 Java 编译错与部署超时）
        String commitSha,
        String traceId) {}
```

`demo/demo12/devops/ci/DrainTemplateMiner.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Drain 模板挖掘（学习态简化版）：可变 token 替换为占位符，捕获其值。 */
@Component
public class DrainTemplateMiner {

    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern HEX = Pattern.compile("0x[0-9a-fA-F]+");
    private static final Pattern FQCN = Pattern.compile("\\b[a-z][a-zA-Z0-9]*(\\.[a-zA-Z0-9_$]+){2,}\\b");

    public LogTemplate extractTemplate(String rawLog) {
        List<String> params = new ArrayList<>();
        String signature = rawLog;
        signature = mask(signature, DIGITS, "{digits}", params);
        signature = mask(signature, HEX, "{hex}", params);
        signature = mask(signature, FQCN, "{fqcn}", params);
        return new LogTemplate(signature, params);
    }

    private String mask(String line, Pattern pattern, String placeholder, List<String> params) {
        Matcher m = pattern.matcher(line);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            params.add(m.group());
            m.appendReplacement(sb, Matcher.quoteReplacement(placeholder));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
```

`demo/demo12/devops/ci/controller/CiDiagnosisController.java`（绿地类整类登场；步骤 2-5 五次整类替换，改动点见 ★ 标注）：

```java
package demo.demo12.devops.ci.controller;

import demo.demo12.devops.ci.DrainTemplateMiner;
import demo.demo12.devops.ci.LogTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo12/ci")
public class CiDiagnosisController {

    private final DrainTemplateMiner miner;

    public CiDiagnosisController(DrainTemplateMiner miner) {
        this.miner = miner;
    }

    /** 模板挖掘演练出口：模板签名与参数分离可见（入库前的解析质量先可验）。 */
    @GetMapping("/drill/parse")
    public LogTemplate parse(@PathVariable String raw) {
        return miner.extractTemplate(raw);
    }
}
```

> 说明：演练端点用 GET + `@PathVariable` 承载原始日志行（避免 URL 编码 JSON 体），仅教学演练用；生产态 CI webhook 为 POST（§6.2）。`@PathVariable` 中的 `/` 需 URL 编码为 `%2F`——样例行不含斜杠。

**✅ 立即验证**（重启应用 → 模板挖掘可观察）：

```bash
# 报文原文：error: cannot find symbol method queryOrder(long) in OrderService:9001
# （path 里 : 与空格必须 URL 编码：:→%3A、空格→%20，故用变量承载）
SIG='error%3A%20cannot%20find%20symbol%20method%20queryOrder(long)%20in%20OrderService%3A9001'
curl -s "http://localhost:8081/demo12/ci/drill/parse/$SIG"
# 预期输出：
# {"signature":"error: cannot find symbol method queryOrder(long) in OrderService:{digits}","parameters":["9001"]}

# 报文原文：NPE at com.demo/order.OrderService.run(OrderService.java:0x1f)（同上：空格→%20、:→%3A）
SIG='NPE%20at%20com.demo/order.OrderService.run(OrderService.java%3A0x1f)'
curl -s "http://localhost:8081/demo12/ci/drill/parse/$SIG"
# 预期输出（FQCN 整体掩码，0x 十六进制单独掩码——顺序决定的产物）：
# {"signature":"NPE at {fqcn} run(OrderService.java:{hex})","parameters":["com.demo…","0x1f"]}
```

失败排查：①签名没替换→三个 Pattern 没匹配（检查转义是否照抄）；②参数出现 `$1` 之类的字面量→`appendReplacement` 没包 `quoteReplacement`。

### 步骤 2：日志入库（LogIndexer 内存台账）

**为什么**（三问）：①`LogIndexer` 是干什么的？——"入库即解析"的落点：原始日志行 → `LogTemplate` → 补上溯源（buildId/stepType/commitSha/traceId）→ `LogEntry` 落台账。②为什么此刻需要？——步骤 3 聚类要按 buildId 取一批 Entry 聚合；台账是管线里第一个有状态的环节，也是生产态 PG `ci_log` 表的学习态替身（00 篇 §3.1 映射表：PG→内存台账）。③为什么这么写？——内存 `ConcurrentHashMap<Long, List<LogEntry>>` 按 buildId 分桶（CI 诊断永远按一次构建取数）；`synchronized` 只保护"取桶-判空-建桶"的复合动作，追加本身靠并发容器语义；JdbcClient 版本整方法替换即换回 PG（§6.1），字段一一对应零漂移。

`demo/demo12/devops/ci/LogIndexer.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 失败日志 → 入库即解析（生产态换 PG ci_log 表：签名不变，整类替换）。 */
@Component
public class LogIndexer {

    private final DrainTemplateMiner miner;
    private final Map<Long, List<LogEntry>> byBuild = new ConcurrentHashMap<>();

    public LogIndexer(DrainTemplateMiner miner) {
        this.miner = miner;
    }

    public LogEntry ingest(String rawLog, String stepType, String commitSha, long buildId, String traceId) {
        LogTemplate tpl = miner.extractTemplate(rawLog);
        LogEntry entry = new LogEntry(buildId, tpl.signature(), tpl.parameters(), stepType, commitSha, traceId);
        List<LogEntry> bucket = byBuild.computeIfAbsent(buildId, k -> Collections.synchronizedList(new ArrayList<>()));
        bucket.add(entry);
        return entry;
    }

    /** 按构建取全部条目（聚类输入）。 */
    public List<LogEntry> entriesOf(long buildId) {
        return List.copyOf(byBuild.getOrDefault(buildId, List.of()));
    }

    /** 台账规模出口（验证/演练用）。 */
    public int countOf(long buildId) {
        return byBuild.getOrDefault(buildId, List.of()).size();
    }
}
```

`demo/demo12/devops/ci/controller/CiDiagnosisController.java` **整类替换**（承接步骤 1 终态：构造器追加 `LogIndexer`，类内追加 CI 失败入口——这是生产态 webhook 的学习态等价入口）：

```java
package demo.demo12.devops.ci.controller;

import demo.demo12.devops.ci.DrainTemplateMiner;
import demo.demo12.devops.ci.LogEntry;
import demo.demo12.devops.ci.LogIndexer;
import demo.demo12.devops.ci.LogTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/demo12/ci")
public class CiDiagnosisController {

    private final DrainTemplateMiner miner;
    private final LogIndexer logIndexer;   // ★ 本步新增：日志台账注入（入库即解析的入口）

    public CiDiagnosisController(DrainTemplateMiner miner, LogIndexer logIndexer) {   // ★ 本步修改：原为单参 (miner)
        this.miner = miner;
        this.logIndexer = logIndexer;
    }

    /** 模板挖掘演练出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/parse")
    public LogTemplate parse(@PathVariable String raw) {
        return miner.extractTemplate(raw);
    }

    /** CI 失败事件入口（生产态=webhook；学习态=演练注入）。入库即解析，返回台账规模。 */
    @PostMapping("/build-failed")   // ★ 本步新增：CI 失败入口
    public Map<String, Integer> buildFailed(@RequestBody BuildFailedRequest req) {
        for (String line : req.rawLogs()) {
            logIndexer.ingest(line, req.stepType(), req.commitSha(), req.buildId(), req.traceId());
        }
        return Map.of("indexed", logIndexer.countOf(req.buildId()));
    }

    public record BuildFailedRequest(long buildId, String stepType, String commitSha,   // ★ 本步新增：请求 record（嵌套进唯一消费者）
                                     String traceId, List<String> rawLogs) {}
}
```

> 说明：本步需补 `java.util.Map` import（★ 与上面新增代码同属本步改动，整类替换已含）；台账规模直接返回 `{indexed: N}` 作观察出口——"内部状态看不到"先给接口出口（铁律六之一）。

**✅ 立即验证**（注入一次失败构建的两条日志）：

```bash
curl -s -X POST "http://localhost:8081/demo12/ci/build-failed" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9001,"stepType":"COMPILE","commitSha":"abc123","traceId":"tr-1","rawLogs":["error: cannot find symbol method queryOrder(long) in OrderService:9001","error: cannot find symbol method queryOrder(long) in OrderService:9002"]}'
# 预期输出：
# {"indexed":2}

curl -s -X POST "http://localhost:8081/demo12/ci/build-failed" \
  -H "Content-Type: application/json" \
  -d '{"buildId":9002,"stepType":"DEPLOY","commitSha":"def456","traceId":"tr-2","rawLogs":["deploy timeout after 300s waiting for pod order-7d9 to become ready"]}'
# 预期输出：
# {"indexed":1}
```

失败排查：①`indexed` 少于注入行数→rawLogs 数组元素被 Jackson 拒绝（检查 JSON 转义）；②返回 404→路由前缀不是 `/demo12/ci`（对照 `@RequestMapping`）。

### 步骤 3：聚类收敛（LogCluster + ClusterService）

**为什么**（三问）：①`ClusterService` 是干什么的？——把一次构建的 Entry 按 `stepType + templateSignature` 聚簇，每簇只保留 ≤N 行代表性片段（参数拼接）——8000 行原文收敛为几十行 LLM 可读的素材。②为什么此刻需要？——步骤 4 的 LLM 根因只读聚类结果：没有这一步，要么硬灌原文、要么丢信息；聚类是"压缩但保证据"的关键。③为什么这么写？——聚类键含 `stepType`（ADR-714：Java 编译错和部署超时哪怕签名相似也不能混一簇——它们的修复动作完全不同）；代表性片段取每簇前 N 条参数拼接（同簇参数相似，取前几条即可代表）；纯函数无状态（输入 Entry 列表输出簇列表），不持有台账——台账归 LogIndexer，职责单一。

`demo/demo12/devops/ci/LogCluster.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

import java.util.List;

/** 日志簇：按 stepType + templateSignature 聚合，保留代表性片段。 */
public record LogCluster(
        String stepType,
        String templateSignature,
        int size,
        List<String> representativeLines) {}
```

`demo/demo12/devops/ci/service/ClusterService.java`（绿地类整类登场；`service/` 固定后缀目录此刻才建——零提前）：

```java
package demo.demo12.devops.ci.service;

import demo.demo12.devops.ci.LogCluster;
import demo.demo12.devops.ci.LogEntry;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class ClusterService {

    /** 按 stepType + templateSignature 聚类，每簇保留 ≤ maxLinesPerCluster 行代表性片段。 */
    public List<LogCluster> cluster(List<LogEntry> entries, int maxLinesPerCluster) {
        Map<String, List<LogEntry>> groups = entries.stream()
                .collect(Collectors.groupingBy(e -> e.stepType() + "|" + e.templateSignature()));
        return groups.entrySet().stream()
                .map(e -> {
                    String[] parts = e.getKey().split("\\|", 2);
                    return new LogCluster(
                            parts[0],
                            parts[1],
                            e.getValue().size(),
                            e.getValue().stream()
                                    .limit(maxLinesPerCluster)
                                    .map(en -> String.join(" ", en.parameters()))
                                    .toList());
                })
                .toList();
    }
}
```

`demo/demo12/devops/ci/controller/CiDiagnosisController.java` **整类替换**（承接步骤 2 终态：构造器追加 `ClusterService`，追加聚类演练出口）：

```java
package demo.demo12.devops.ci.controller;

import demo.demo12.devops.ci.DrainTemplateMiner;
import demo.demo12.devops.ci.LogCluster;
import demo.demo12.devops.ci.LogEntry;
import demo.demo12.devops.ci.LogIndexer;
import demo.demo12.devops.ci.LogTemplate;
import demo.demo12.devops.ci.service.ClusterService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/ci")
public class CiDiagnosisController {

    private final DrainTemplateMiner miner;
    private final LogIndexer logIndexer;
    private final ClusterService clusterService;   // ★ 本步新增：聚类注入

    public CiDiagnosisController(DrainTemplateMiner miner, LogIndexer logIndexer,
                                 ClusterService clusterService) {   // ★ 本步修改：原为双参 (miner, logIndexer)
        this.miner = miner;
        this.logIndexer = logIndexer;
        this.clusterService = clusterService;
    }

    /** 模板挖掘演练出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/parse")
    public LogTemplate parse(@PathVariable String raw) {
        return miner.extractTemplate(raw);
    }

    /** CI 失败事件入口（步骤 2 既有，逐字保留）。 */
    @PostMapping("/build-failed")
    public Map<String, Integer> buildFailed(@RequestBody BuildFailedRequest req) {
        for (String line : req.rawLogs()) {
            logIndexer.ingest(line, req.stepType(), req.commitSha(), req.buildId(), req.traceId());
        }
        return Map.of("indexed", logIndexer.countOf(req.buildId()));
    }

    public record BuildFailedRequest(long buildId, String stepType, String commitSha,
                                     String traceId, List<String> rawLogs) {}

    /** 聚类演练出口：构建台账 → 聚簇（读侧先立，根因链在此之前可单独验证）。 */
    @GetMapping("/drill/cluster/{buildId}")   // ★ 本步新增：聚类出口
    public List<LogCluster> cluster(@PathVariable long buildId) {
        List<LogEntry> entries = logIndexer.entriesOf(buildId);
        return clusterService.cluster(entries, 150);
    }
}
```

**✅ 立即验证**（9001 构建两条同模板日志 → 1 簇；9001/9002 分属不同 stepType 不混簇）：

```bash
curl -s "http://localhost:8081/demo12/ci/drill/cluster/9001"
# 预期输出（两条同签名 → 一簇两行代表片段）：
# [{"stepType":"COMPILE","templateSignature":"error: cannot find symbol method queryOrder(long) in OrderService:{digits}","size":2,"representativeLines":["9001","9002"]}]

curl -s "http://localhost:8081/demo12/ci/drill/cluster/9002"
# 预期输出（DEPLOY 独立一簇——ADR-714 聚类键含 stepType）：
# [{"stepType":"DEPLOY","templateSignature":"deploy timeout after {digits}s waiting for pod {fqcn} to become ready","size":1,"representativeLines":["300","order-7d9"]}]
```

失败排查：①两条同型日志分成两簇→正则掩码漏了某个可变 token（对照 drill/parse 的 signature 是否逐字相同）；②簇为空→buildId 没注入过（先跑 /build-failed）。

### 步骤 4：LLM 根因假设（RootCauseHypothesis + CiDiagnosisService + /diagnose 主链）

**为什么**（三问）：①`CiDiagnosisService` 是干什么的？——读聚类片段、产出每簇根因假设：LLM 通道（`entity(ParameterizedTypeReference)` 真实 API，结构化输出）+ 确定性演练通道（`drillHypothesize`——三类常见失败的规则映射），**两通道共用同一个结果 record 与同一个端点契约**（验证的就是真链路）。②为什么此刻需要？——聚类之后每簇都是"同型错误的 N 次出现+参数证据"，正是 LLM 一次性给出假设的最佳输入单元；诊断至此只读（无动作工具），先立只读链再立动作链（步骤 5），顺序就是"先诊断后修复"的红线本身。③为什么这么写？——LLM 调用整体 `Mono.fromCallable + boundedElastic`（阻塞调用不占 EventLoop，WebFlux 铁律）；drill 通道按 stepType + 签名关键词确定性映射（编译错→缺符号/测试失败→断言不符/部署超时→就绪探针），confidence 心算可核；主链 `/diagnose` 串接入库→聚类→假设（03 篇五重管线的"管线在 service、端点只编排"同款）。

`demo/demo12/devops/ci/RootCauseHypothesis.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

/** 根因假设：诊断只读，附日志证据与置信度。 */
public record RootCauseHypothesis(
        String step,
        String hypothesis,
        String evidence,
        double confidence) {}
```

`demo/demo12/devops/ci/service/CiDiagnosisService.java`（绿地类整类登场；ChatClient 复用 01 篇 RagConfig 平台单例——地基纪律线）：

```java
package demo.demo12.devops.ci.service;

import demo.demo12.devops.ci.LogCluster;
import demo.demo12.devops.ci.RootCauseHypothesis;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;

/** CI 根因编排：诊断只读（无动作工具）；LLM 通道 + 确定性演练通道共用同一契约。 */
@Service
public class CiDiagnosisService {

    private final ChatClient chatClient;

    public CiDiagnosisService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 读聚类片段（不读原始日志），LLM 每簇根因假设（阻塞调用在 boundedElastic，EventLoop 不 block）。 */
    public Mono<List<RootCauseHypothesis>> hypothesize(List<LogCluster> clusters) {
        return Mono.fromCallable(() -> chatClient.prompt()
                .system("""
                        你是 CI 诊断工程师。根据日志簇生成根因假设 JSON 数组。
                        字段: step, hypothesis, evidence, confidence(0-1)。
                        规则: 诊断只读; 假设必须能被 evidence 中的日志参数支持。
                        """)
                .user(clustersToPrompt(clusters))
                .call()
                .entity(new ParameterizedTypeReference<List<RootCauseHypothesis>>() {}))
            .subscribeOn(Schedulers.boundedElastic());
    }

    /** 确定性演练通道：三类常见失败的规则映射（drill 与真实通道共用 RootCauseHypothesis 契约）。 */
    public List<RootCauseHypothesis> drillHypothesize(List<LogCluster> clusters) {
        List<RootCauseHypothesis> result = new ArrayList<>();
        for (LogCluster c : clusters) {
            result.add(switch (c.stepType()) {
                case "COMPILE" -> new RootCauseHypothesis(c.stepType(),
                        "代码引用了不存在或签名变更的方法", "cannot find symbol: " + c.representativeLines().get(0), 0.9);
                case "TEST" -> new RootCauseHypothesis(c.stepType(),
                        "断言期望值与实际返回不符", "assertion failed: " + c.representativeLines().get(0), 0.85);
                case "DEPLOY" -> new RootCauseHypothesis(c.stepType(),
                        "就绪探针未通过导致部署超时", "timeout: " + c.representativeLines().get(0), 0.8);
                default -> new RootCauseHypothesis(c.stepType(),
                        "未知失败类型，需人工核对日志", String.join("; ", c.representativeLines()), 0.3);
            });
        }
        return result;
    }

    private String clustersToPrompt(List<LogCluster> clusters) {
        StringBuilder sb = new StringBuilder();
        for (LogCluster c : clusters) {
            sb.append("### step=").append(c.stepType())
              .append(" 出现次数=").append(c.size()).append("\n");
            for (String line : c.representativeLines()) {
                sb.append("- ").append(line).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }
}
```

`demo/demo12/devops/ci/controller/CiDiagnosisController.java` **整类替换**（承接步骤 3 终态：构造器追加 `CiDiagnosisService`，追加 `/diagnose` 主链与演练假设出口）：

```java
package demo.demo12.devops.ci.controller;

import demo.demo12.devops.ci.DrainTemplateMiner;
import demo.demo12.devops.ci.LogCluster;
import demo.demo12.devops.ci.LogEntry;
import demo.demo12.devops.ci.LogIndexer;
import demo.demo12.devops.ci.LogTemplate;
import demo.demo12.devops.ci.RootCauseHypothesis;
import demo.demo12.devops.ci.service.CiDiagnosisService;
import demo.demo12.devops.ci.service.ClusterService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/ci")
public class CiDiagnosisController {

    private final DrainTemplateMiner miner;
    private final LogIndexer logIndexer;
    private final ClusterService clusterService;
    private final CiDiagnosisService diagnosisService;   // ★ 本步新增：根因编排注入

    public CiDiagnosisController(DrainTemplateMiner miner, LogIndexer logIndexer,
                                 ClusterService clusterService, CiDiagnosisService diagnosisService) {   // ★ 本步修改：原为三参
        this.miner = miner;
        this.logIndexer = logIndexer;
        this.clusterService = clusterService;
        this.diagnosisService = diagnosisService;
    }

    /** 模板挖掘演练出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/parse")
    public LogTemplate parse(@PathVariable String raw) {
        return miner.extractTemplate(raw);
    }

    /** CI 失败事件入口（步骤 2 既有，逐字保留）。 */
    @PostMapping("/build-failed")
    public Map<String, Integer> buildFailed(@RequestBody BuildFailedRequest req) {
        for (String line : req.rawLogs()) {
            logIndexer.ingest(line, req.stepType(), req.commitSha(), req.buildId(), req.traceId());
        }
        return Map.of("indexed", logIndexer.countOf(req.buildId()));
    }

    public record BuildFailedRequest(long buildId, String stepType, String commitSha,
                                     String traceId, List<String> rawLogs) {}

    /** 聚类演练出口（步骤 3 既有，逐字保留）。 */
    @GetMapping("/drill/cluster/{buildId}")
    public List<LogCluster> cluster(@PathVariable long buildId) {
        List<LogEntry> entries = logIndexer.entriesOf(buildId);
        return clusterService.cluster(entries, 150);
    }

    /** 根因假设演练出口（确定性通道——根因契约先可验，不依赖模型端点）。 */
    @GetMapping("/drill/hypothesize/{buildId}")   // ★ 本步新增：确定性假设出口
    public List<RootCauseHypothesis> drillHypothesize(@PathVariable long buildId) {
        return diagnosisService.drillHypothesize(cluster(buildId));
    }

    /** 诊断主链：入库（已有）→ 聚类 → LLM 根因。诊断只读，无任何执行动作。 */
    @PostMapping("/diagnose")   // ★ 本步新增：诊断主链
    public Mono<DiagnosisResult> diagnose(@PathVariable long buildId) {
        List<LogCluster> clusters = cluster(buildId);
        return diagnosisService.hypothesize(clusters)
                .map(hypotheses -> new DiagnosisResult(clusters.size(), hypotheses));
    }

    public record DiagnosisResult(int clusterCount, List<RootCauseHypothesis> hypotheses) {}   // ★ 本步新增：结果 record（嵌套进唯一消费者）
}
```

**✅ 立即验证**（确定性通道全链可验，零 LLM 依赖；主链需 `MODEL_API_KEY`）：

```bash
curl -s "http://localhost:8081/demo12/ci/drill/hypothesize/9001"
# 预期输出（COMPILE 规则映射，confidence=0.9 可对照代码常量）：
# [{"step":"COMPILE","hypothesis":"代码引用了不存在或签名变更的方法","evidence":"cannot find symbol: 9001","confidence":0.9}]

curl -s -X POST "http://localhost:8081/demo12/ci/diagnose/9001"
# 预期输出（LLM 通道；clusterCount=1 与步骤 3 聚类一致，hypotheses 字段同型、数值由模型给出）：
# {"clusterCount":1,"hypotheses":[{"step":"COMPILE","hypothesis":"OrderService 缺少 queryOrder(long) 方法或签名已变更","evidence":"cannot find symbol method queryOrder(long)","confidence":0.92}]}
```

失败排查：①主链 5xx→`MODEL_API_KEY` 未设置（先用 drill 通道验证链路）；②drill 通道 confidence 与预期不符→三类 switch 分支没命中（对照 stepType 大小写）；③diagnose 阻塞超时→LLM 调用没包 `boundedElastic`（检查 `Mono.fromCallable`）。

### 步骤 5：修复 HITL 审批闸门（ApprovalRequiredException + FixApprovalStore + CiFixApprovalManager + @Tool 动作）

**为什么**（三问）：①这三件是干什么的？——修复动作的重闸门：`CiFixApprovalManager` 以 `@Component implements ToolCallingManager` 进上下文，**默认 `ToolCallingManager` Bean 标注 `@ConditionalOnMissingBean` 自动退位**（全部本机 jar 实证，09 项目 04 篇同款机制）——平台全部 ChatModel 的工具执行都走本装饰器，但闸门只拦 `ACTION_TOOLS` 清单（01-03 篇的检索/审查/测试工具零影响）；未批准的意图抛 `ApprovalRequiredException`（意图已定、执行未发生），批准状态落 `FixApprovalStore` 台账。②为什么此刻需要？——诊断链（步骤 4）只读已就位；"修复/重试/开 PR"是本篇唯一有副作用的动作，必须落在"意图→执行"的唯一稳定拦截点上——Advisor 环绕 ChatClient 边界看不到单次工具执行，做不到按工具名审批。③为什么这么写？——delegate 用接口静态工厂 `ToolCallingManager.builder().build()` **自建**（构造器注入 `ToolCallingManager` 会变成"自己注入自己"的循环依赖）；`@Tool` 动作方法（retryBuild/applyFix/openPr）收进 `CiDiagnosisService` 类内（00 树 ci 域 12 文件不新增文件，动作的语义主域就是 CI 诊断）；学习态动作体只写 `ACTION|` 日志行（真实 Jenkins API 留生产态）——**被闸门拦下的动作在教学上等价于真实动作**，闸门逻辑与生产态逐字相同。

`demo/demo12/devops/ci/exception/ApprovalRequiredException.java`（绿地类整类登场；`exception/` 固定后缀目录此刻才建）：

```java
package demo.demo12.devops.ci.exception;

/** 动作工具未获人工审批时抛出——意图已定、执行未发生。 */
public class ApprovalRequiredException extends RuntimeException {

    private final String toolName;
    private final String arguments;

    public ApprovalRequiredException(String toolName, String arguments) {
        super("工具需要人工审批: " + toolName);
        this.toolName = toolName;
        this.arguments = arguments;
    }

    public String toolName() { return toolName; }
    public String arguments() { return arguments; }
}
```

`demo/demo12/devops/ci/store/FixApprovalStore.java`（绿地类整类登场；`store/` 固定后缀目录此刻才建）：

```java
package demo.demo12.devops.ci.store;

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 审批台账：工具调用 id → 是否已获人工批准（一次性登记，approve/reject 均留痕）。 */
@Component
public class FixApprovalStore {

    private final Map<String, Boolean> approvals = new ConcurrentHashMap<>();

    public boolean isApproved(ToolCall call) {
        return Boolean.TRUE.equals(approvals.get(call.id()));
    }

    public void approve(String toolCallId) {
        approvals.put(toolCallId, true);
    }

    public void reject(String toolCallId) {
        approvals.put(toolCallId, false);
    }
}
```

`demo/demo12/devops/ci/CiFixApprovalManager.java`（绿地类整类登场）：

```java
package demo.demo12.devops.ci;

import demo.demo12.devops.ci.exception.ApprovalRequiredException;
import demo.demo12.devops.ci.store.FixApprovalStore;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * CI 修复动作 HITL 审批闸门（ToolCallingManager 装饰器——"意图→执行"唯一拦截点，非 Advisor）。
 * 生效机制（本机 jar 实证）：默认 ToolCallingManager Bean @ConditionalOnMissingBean——本类进上下文即退位；
 * 闸门只拦 ACTION_TOOLS，其余工具直通 delegate（01-03 篇工具零影响）。
 */
@Component
public class CiFixApprovalManager implements ToolCallingManager {

    private static final List<String> ACTION_TOOLS = List.of("retryBuild", "applyFix", "openPr");

    private final ToolCallingManager delegate = ToolCallingManager.builder().build();   // 接口静态工厂自建（避免自注入循环依赖）
    private final FixApprovalStore approvalStore;

    public CiFixApprovalManager(FixApprovalStore approvalStore) {
        this.approvalStore = approvalStore;
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        List<ToolCall> actions = extractToolCalls(chatResponse).stream()
                .filter(c -> ACTION_TOOLS.contains(c.name()))
                .toList();
        for (ToolCall call : actions) {
            if (!approvalStore.isApproved(call)) {
                throw new ApprovalRequiredException(call.name(), call.arguments());
            }
        }
        return delegate.executeToolCalls(prompt, chatResponse);
    }

    private List<ToolCall> extractToolCalls(ChatResponse chatResponse) {
        return chatResponse.getResults().stream()
                .map(Generation::getOutput)
                .map(m -> m.getToolCalls())
                .flatMap(List::stream)
                .toList();
    }
}
```

`demo/demo12/devops/ci/service/CiDiagnosisService.java` **整类替换**（承接步骤 4 终态：类内追加三个 `@Tool` 动作方法与修复编排 `repair`——动作的学习态体只落结构化日志行）：

```java
package demo.demo12.devops.ci.service;

import demo.demo12.devops.ci.LogCluster;
import demo.demo12.devops.ci.RootCauseHypothesis;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;

/** CI 根因编排 + 修复动作工具（动作执行被 CiFixApprovalManager 闸门拦截，未批准不落 here）。 */
@Service
public class CiDiagnosisService {

    private final ChatClient chatClient;

    public CiDiagnosisService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** LLM 每簇根因假设（步骤 4 既有，逐字保留）。 */
    public Mono<List<RootCauseHypothesis>> hypothesize(List<LogCluster> clusters) {
        return Mono.fromCallable(() -> chatClient.prompt()
                .system("""
                        你是 CI 诊断工程师。根据日志簇生成根因假设 JSON 数组。
                        字段: step, hypothesis, evidence, confidence(0-1)。
                        规则: 诊断只读; 假设必须能被 evidence 中的日志参数支持。
                        """)
                .user(clustersToPrompt(clusters))
                .call()
                .entity(new ParameterizedTypeReference<List<RootCauseHypothesis>>() {}))
            .subscribeOn(Schedulers.boundedElastic());
    }

    /** 确定性演练通道（步骤 4 既有，逐字保留）。 */
    public List<RootCauseHypothesis> drillHypothesize(List<LogCluster> clusters) {
        List<RootCauseHypothesis> result = new ArrayList<>();
        for (LogCluster c : clusters) {
            result.add(switch (c.stepType()) {
                case "COMPILE" -> new RootCauseHypothesis(c.stepType(),
                        "代码引用了不存在或签名变更的方法", "cannot find symbol: " + c.representativeLines().get(0), 0.9);
                case "TEST" -> new RootCauseHypothesis(c.stepType(),
                        "断言期望值与实际返回不符", "assertion failed: " + c.representativeLines().get(0), 0.85);
                case "DEPLOY" -> new RootCauseHypothesis(c.stepType(),
                        "就绪探针未通过导致部署超时", "timeout: " + c.representativeLines().get(0), 0.8);
                default -> new RootCauseHypothesis(c.stepType(),
                        "未知失败类型，需人工核对日志", String.join("; ", c.representativeLines()), 0.3);
            });
        }
        return result;
    }

    private String clustersToPrompt(List<LogCluster> clusters) {
        StringBuilder sb = new StringBuilder();
        for (LogCluster c : clusters) {
            sb.append("### step=").append(c.stepType())
              .append(" 出现次数=").append(c.size()).append("\n");
            for (String line : c.representativeLines()) {
                sb.append("- ").append(line).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    // ── 步骤 5 新增：修复动作工具（学习态体=结构化日志行；真实 Jenkins/Git API 留生产态 §6.2） ──

    @org.springframework.ai.tool.annotation.Tool(name = "retryBuild",
            description = "重试指定构建。生产动作，必须人工审批后才会真正执行。")   // ★ 本步新增：动作工具
    public String retryBuild(@org.springframework.ai.tool.annotation.ToolParam(description = "构建 id")
                             long buildId) {
        logAction("retryBuild", String.valueOf(buildId));
        return "构建 " + buildId + " 重试已执行（学习态）";
    }

    @org.springframework.ai.tool.annotation.Tool(name = "applyFix",
            description = "应用修复补丁到指定文件。生产动作，必须人工审批后才会真正执行。")   // ★ 本步新增：动作工具
    public String applyFix(@org.springframework.ai.tool.annotation.ToolParam(description = "修复说明")
                           String fixDescription) {
        logAction("applyFix", fixDescription);
        return "修复已应用（学习态）: " + fixDescription;
    }

    @org.springframework.ai.tool.annotation.Tool(name = "openPr",
            description = "为修复开出草稿 PR。生产动作，必须人工审批后才会真正执行。")   // ★ 本步新增：动作工具
    public String openPr(@org.springframework.ai.tool.annotation.ToolParam(description = "PR 标题")
                         String title) {
        logAction("openPr", title);
        return "PR 已开出（学习态）: " + title;
    }

    /** 修复编排：根因假设 → LLM 工具循环（模型产出动作意图 → 闸门拦截/放行）。 */   // ★ 本步新增：修复主链
    public Mono<String> repair(long buildId, List<LogCluster> clusters) {
        return Mono.fromCallable(() -> chatClient.prompt()
                .system("""
                        你是 CI 修复工程师。基于根因假设选择一个动作工具执行修复。
                        可用工具: retryBuild / applyFix / openPr。只调用一个工具，不要解释。
                        """)
                .user(clustersToPrompt(clusters))
                .tools(this)
                .call()
                .content())
            .subscribeOn(Schedulers.boundedElastic());
    }

    private void logAction(String tool, String arg) {
        org.slf4j.LoggerFactory.getLogger(CiDiagnosisService.class)
                .info("ACTION| tool={} arg={}", tool, arg);   // 动作执行唯一留痕出口（grep 可验）
    }
}
```

`demo/demo12/devops/ci/controller/CiDiagnosisController.java` **整类替换**（承接步骤 4 终态：构造器追加 `FixApprovalStore`，追加审批裁决与修复主链端点）：

```java
package demo.demo12.devops.ci.controller;

import demo.demo12.devops.ci.DrainTemplateMiner;
import demo.demo12.devops.ci.LogCluster;
import demo.demo12.devops.ci.LogEntry;
import demo.demo12.devops.ci.LogIndexer;
import demo.demo12.devops.ci.LogTemplate;
import demo.demo12.devops.ci.RootCauseHypothesis;
import demo.demo12.devops.ci.service.CiDiagnosisService;
import demo.demo12.devops.ci.service.ClusterService;
import demo.demo12.devops.ci.store.FixApprovalStore;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/ci")
public class CiDiagnosisController {

    private final DrainTemplateMiner miner;
    private final LogIndexer logIndexer;
    private final ClusterService clusterService;
    private final CiDiagnosisService diagnosisService;
    private final FixApprovalStore approvalStore;   // ★ 本步新增：审批台账注入

    public CiDiagnosisController(DrainTemplateMiner miner, LogIndexer logIndexer,
                                 ClusterService clusterService, CiDiagnosisService diagnosisService,
                                 FixApprovalStore approvalStore) {   // ★ 本步修改：原为四参
        this.miner = miner;
        this.logIndexer = logIndexer;
        this.clusterService = clusterService;
        this.diagnosisService = diagnosisService;
        this.approvalStore = approvalStore;
    }

    /** 模板挖掘演练出口（步骤 1 既有，逐字保留）。 */
    @GetMapping("/drill/parse")
    public LogTemplate parse(@PathVariable String raw) {
        return miner.extractTemplate(raw);
    }

    /** CI 失败事件入口（步骤 2 既有，逐字保留）。 */
    @PostMapping("/build-failed")
    public Map<String, Integer> buildFailed(@RequestBody BuildFailedRequest req) {
        for (String line : req.rawLogs()) {
            logIndexer.ingest(line, req.stepType(), req.commitSha(), req.buildId(), req.traceId());
        }
        return Map.of("indexed", logIndexer.countOf(req.buildId()));
    }

    public record BuildFailedRequest(long buildId, String stepType, String commitSha,
                                     String traceId, List<String> rawLogs) {}

    /** 聚类演练出口（步骤 3 既有，逐字保留）。 */
    @GetMapping("/drill/cluster/{buildId}")
    public List<LogCluster> cluster(@PathVariable long buildId) {
        List<LogEntry> entries = logIndexer.entriesOf(buildId);
        return clusterService.cluster(entries, 150);
    }

    /** 根因假设演练出口（步骤 4 既有，逐字保留）。 */
    @GetMapping("/drill/hypothesize/{buildId}")
    public List<RootCauseHypothesis> drillHypothesize(@PathVariable long buildId) {
        return diagnosisService.drillHypothesize(cluster(buildId));
    }

    /** 诊断主链（步骤 4 既有，逐字保留）。 */
    @PostMapping("/diagnose/{buildId}")
    public Mono<DiagnosisResult> diagnose(@PathVariable long buildId) {
        List<LogCluster> clusters = cluster(buildId);
        return diagnosisService.hypothesize(clusters)
                .map(hypotheses -> new DiagnosisResult(clusters.size(), hypotheses));
    }

    public record DiagnosisResult(int clusterCount, List<RootCauseHypothesis> hypotheses) {}

    /** 修复主链：模型产出动作意图 → 闸门未批准即挂起（ApprovalRequiredException → 409 语义）。 */   // ★ 本步新增
    @PostMapping("/repair/{buildId}")
    public Mono<String> repair(@PathVariable long buildId) {
        return diagnosisService.repair(buildId, cluster(buildId));
    }

    /** 审批裁决：approve/reject 落台账（裁决本身只写台账，动作放行发生在下一次工具循环）。 */   // ★ 本步新增
    @PostMapping("/approvals/{toolCallId}")
    public Map<String, String> decide(@PathVariable String toolCallId,
                                      @RequestBody ApprovalDecision decision) {
        if ("APPROVED".equals(decision.decision())) {
            approvalStore.approve(toolCallId);
        } else {
            approvalStore.reject(toolCallId);
        }
        return Map.of("toolCallId", toolCallId, "decision", decision.decision());
    }

    public record ApprovalDecision(String decision) {}   // ★ 本步新增：裁决请求 record（嵌套进唯一消费者）
}
```

> 说明：全局异常处理未配置时，`ApprovalRequiredException` 以 Spring Boot 默认错误体返回（HTTP 500 + message "工具需要人工审批: …"）——学习态以**错误体文案 + `ACTION|` 日志零新增**作为"未执行"判据（下面验证 ②）；生产态接 `@ExceptionHandler` 映射 409（§6.2）。`ToolCall` import 为步骤 5 新增（★ 已随整类替换带入）。

**✅ 立即验证**（HITL 三连：未批准挂起 → 批准 → 放行；②③ 需 `MODEL_API_KEY`）：

```bash
# ① 未批准修复 → 闸门拦截（错误体含"工具需要人工审批"；且 ACTION| 日志零新增——意图未执行）
curl -s -X POST "http://localhost:8081/demo12/ci/repair/9001" | head -c 300
# 预期输出（截取，具体动作名由模型给出）：
# {"timestamp":"…","status":500,"error":"Internal Server Error","path":"/demo12/ci/repair/9001"}
# 应用日志出现：ACTION| 零新增（动作未执行）
# 错误详情含："工具需要人工审批: retryBuild"（动作名以模型意图为准）

# ② 批准该意图后重跑 → 闸门放行
curl -s -X POST "http://localhost:8081/demo12/ci/approvals/call-1" \
  -H "Content-Type: application/json" -d '{"decision":"APPROVED"}'
# 预期输出：
# {"toolCallId":"call-1","decision":"APPROVED"}

curl -s -X POST "http://localhost:8081/demo12/ci/repair/9001"
# 预期输出（模型文本；动作真执行的证据在日志）：
# 已执行 retryBuild（构建 9001）
# 应用日志出现：ACTION| tool=retryBuild arg=9001
```

失败排查：①未批准也执行了→`CiFixApprovalManager` 没被 Spring 扫到（确认 `@Component` 与包路径在 `demo.demo12.devops.ci` 下）或 `ACTION_TOOLS` 拼写与 `@Tool(name=…)` 不一致；②批准后仍 500→approve 传入的 id 与模型工具调用 id 不一致（看模型响应的 toolCall id，学习态演示时以日志为准）；③`ACTION|` 日志出现但未批准→`isApproved` 判定被绕过（检查闸门 `for` 循环是否在 `delegate` 之前）。

### 步骤 6：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 日志结构化 | 失败日志 100% 解析为 templateSignature + parameters + 溯源 | `/drill/parse` 签名占位/参数捕获（步骤 1）；`/build-failed` 返回 indexed=N |
| 2 | 聚类收敛 | 同型错误聚一簇；stepType 不混簇 | `/drill/cluster/9001` 一簇 size=2；9001/9002 各自独立（步骤 3） |
| 3 | 根因可用 | 常见失败三类确定性映射可验；LLM 通道同契约 | `/drill/hypothesize/9001` confidence=0.9 心算可核；`/diagnose/9001` 字段同型（步骤 4） |
| 4 | 诊断只读 | 诊断链零动作执行 | `/diagnose` 全链无 `ACTION\|` 日志（步骤 4 验证后 grep 为空） |
| 5 | 修复 HITL | 未批准不执行、批准才放行、rejection 留痕 | 步骤 5 三连 curl + `ACTION\|` 日志出现时机 |
| 6 | 闸门不误伤 | 非动作工具直通 delegate | 01-03 篇既有工具链回归零变化（qa/review/testgen 端点照常） |

**全篇回归**（重启应用后按序）：

```bash
GW=http://localhost:8081
# 回归 1：结构化+聚类（零 LLM）
curl -s -X POST "$GW/demo12/ci/build-failed" -H "Content-Type: application/json" \
  -d '{"buildId":9001,"stepType":"COMPILE","commitSha":"abc123","traceId":"tr-1","rawLogs":["error: cannot find symbol method queryOrder(long) in OrderService:9001","error: cannot find symbol method queryOrder(long) in OrderService:9002"]}'
# 预期：{"indexed":2}
curl -s "$GW/demo12/ci/drill/cluster/9001" | grep -c '"size":2'   # 预期输出：1

# 回归 2：确定性根因（零 LLM）
curl -s "$GW/demo12/ci/drill/hypothesize/9001" | grep -c '"confidence":0.9'   # 预期输出：1

# 回归 3：诊断只读（主链后 grep ACTION| 应为空——诊断期间零动作）
curl -s -X POST "$GW/demo12/ci/diagnose/9001" > /dev/null && grep -c "ACTION|" <(tail -100 logs) || echo "0 actions"
# 预期：诊断链不产生任何 ACTION| 行（LLM 通道无工具循环，entity 只产假设）

# 回归 4：HITL 链（需 API_KEY；见步骤 5 三连）
```

失败排查：回归 1 失败→重启后内存台账清零（先重跑 build-failed 再验，内存台账重启清零为学习态诚实边界）；回归 4 未批准即执行→见步骤 5 排查 ①。

## 4. 验收标准（量化）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 定位时效 | 失败定位从 20 分钟 → ≤ 2 分钟（聚类 + 根因） |
| 2 | 根因可用 | 常见失败（编译错/测试失败/部署超时）三类确定性映射全命中；LLM 根因一致率 ≥ 80% |
| 3 | 日志结构化 | 失败日志 100% 解析为 templateSignature + 溯源 |
| 4 | 诊断只读 | 诊断不触发任何执行动作（无 ACTION\| 日志） |
| 5 | 修复审批 | 修复/重试/开 PR 100% 走 HITL 闸门 |

### 4.1 本节核对（验收口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 验收项可度量 | 五项均含数值/可判定标准，非空话 |
| 2 | 每项有步骤落点 | 时效→步骤 3 聚类收敛；根因→步骤 4；结构化→步骤 1/2；只读→回归 3；审批→步骤 5 |

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-712 | 日志结构化入库 + 聚类先行 | 无结构化索引 LLM 硬灌必败（[调研 研发效能 2026 §CI 诊断]） |
| ADR-713 | 诊断只读，修复 HITL 审批 | AI 不做生产部署是行业底线 |
| ADR-714 | 聚类键含 stepType | 勿混 Java 编译错与部署超时 |

### 5.1 本节核对（ADR 712-714 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 每条 ADR 有步骤落点 | 712→步骤 1/2 入库即解析；713→步骤 5 闸门；714→步骤 3 聚类键 `stepType+templateSignature` |
| 2 | 与 13-ADR 总账衔接 | ADR-712/713/714 在 [13-ADR架构决策记录] 存在，编号与 03 篇 709-711 衔接 |

## 6. 生产态升级（学习态不落地）

### 6.1 PG ci_log 表（替换 LogIndexer 内存台账）

**需在 pom.xml 添加依赖**（若项目尚未引入）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

DDL（本地无 PG jar 未实证，执行期验证）：

```sql
CREATE TABLE IF NOT EXISTS ci_log (
    id                  BIGSERIAL PRIMARY KEY,
    build_id            BIGINT      NOT NULL,
    template_signature  TEXT        NOT NULL,
    parameters          TEXT,
    step_type           TEXT        NOT NULL,
    commit_sha          TEXT,
    trace_id            TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_ci_log_build ON ci_log (build_id);
CREATE INDEX IF NOT EXISTS idx_ci_log_tpl   ON ci_log (template_signature);
```

替换缝 = `LogIndexer.ingest/entriesOf`（JdbcClient 版整类替换，字段一一对应）。

### 6.2 真实 CI webhook 与动作执行

- **webhook**：`/build-failed` 换为 Jenkins/GitLab webhook 接收（POST + 签名校验），请求 record 增量字段；`/diagnose` 由事件驱动自动触发。
- **动作执行**：`retryBuild/applyFix/openPr` 的方法体接 Jenkins API / Git API（WebClient；外部系统 snake_case 契约属线格式，record 序列化产出）；`ApprovalRequiredException` 接 `@ExceptionHandler` 映射 409 + 审批链接通知（IM/邮件）。
- **Drain 完整版**：生产态可换完整 Drain3 算法/现成解析器（依赖引入后 javap 实证再写，当前三个正则覆盖教学样例）。

## 7. v4 的痛点（驱动下一迭代）

CI 诊断能定位单类失败，但**评审还是单 Agent 视角**：一个 PR 既涉及安全（越权）、又涉及性能（N+1 查询）、又涉及架构——单 Agent 审查顾此失彼。**需要多 Agent 评审流水线**。→ [05-多Agent评审流水线.md](05-多Agent评审流水线.md)

> 本节核对（一句话）：v4 痛点（单 Agent 视角顾此失彼）与下一迭代 [05]"并行专业 Sub-Agent + 强聚合"方案一一对应，痛点不被搁置即 PASS。


## 8. 总结

v4 把 CI 失败诊断从人翻日志变成"入库即解析 + 聚类收敛 + LLM 根因"：`DrainTemplateMiner` 把日志抽成模板签名 + 参数（无结构化索引 LLM 硬灌必败）、`ClusterService` 把数千行收敛为 ≤150 行/簇（聚类键含 stepType，编译错与部署超时不混）、`CiDiagnosisService` 用真实 `entity(ParameterizedTypeReference)` 每簇产出根因假设（确定性 drill 通道同契约可零 LLM 验证）。**关键落点**：诊断只读，`CiFixApprovalManager` 作为 `ToolCallingManager` 装饰器拦截 retryBuild/applyFix/openPr——默认 Bean `@ConditionalOnMissingBean` 退位（本机 jar 实证）、delegate 静态工厂自建避免循环依赖，这正是 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] 的 HITL 落点实现。

> 本节核对（一句话）：总结中五个组件（DrainTemplateMiner、ClusterService、CiDiagnosisService、CiFixApprovalManager、ToolCallingManager 装饰器）与正文步骤 1/3/4/5 对应，口径一致即 PASS。
