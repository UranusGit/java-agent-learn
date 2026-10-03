# 项目 12：研发效能 DevOps 平台 — 05-多 Agent 评审流水线

> **定位**：把"单 Agent 审查"升级为"并行专业 Sub-Agent（安全/性能/架构/合规）fan-out + 强聚合层"——聚合层做去重/共识/幻觉过滤/争议上抛，**禁止重新评审**（ADR-704）。**本篇代码完整可手写**，全部落在 `demo.demo12.devops.review`（少量 index 域增量）（04 篇终态 = 本篇读者落盘基线：代码索引/问答/两级审查/测试生成/CI 诊断已就位；本篇对既有域的改动只有两处**增量**——`index/config/RagConfig` 加 `@Primary`、`index/service/CodeIndexService` 类尾追加幻觉过滤方法；其余 01-04 篇类零改动）。
>
> **读者画像**：已完成 [04-CICD诊断Agent](04-CICD诊断Agent.md)。
>
> **本篇组织 = 步骤流**：4 个步骤，每步一小段代码（每块 ≤50 行，整类/绿地类登场块豁免）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——专家挂载与装配（步骤 1）、聚合层与演练口（步骤 2）、fan-out 主链（步骤 3）互不提前。
>
> 「遇到阻塞？→ [教程 00-基础与核心/09-多Agent协作]、[教程 08-架构师进阶/02-Agent工作流编排]；API 真实性以 [附录 05-SpringAI2-API基准/02-Tool与Observation真实API] 为准」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | 多 Agent 并行评审（各自独立 System Prompt + 专属工具集）；聚合裁决（去重/共识/幻觉过滤）；争议上抛人工 |
| **影响了哪些模块** | 新增 `review/` 域八件（tools/ 两挂件 + CompliancePolicyRetriever + config/ReviewAgentConfig + ReviewReport/Disputed/ReviewAggregator + controller/MultiReviewController）；index 域两处增量（RagConfig `@Primary`、CodeIndexService 追加 `validLocation`）；01-04 篇其余类零改动 |
| **架构如何演进** | 单 Agent → 并行专家 Sub-Agent（fan-out）+ 强聚合层；专家 = 独立 ChatClient Bean + 专属工具 |
| **上一版痛点是什么** | 单 Agent 审查顾此失彼；评论重复/矛盾无人裁决；聚合若重新审查反而降低 precision |

### 1.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全且痛点承接 | 四行均有；痛点（顾此失彼/重复矛盾/重审降精度）对应 [02 篇两级流水线] 的单 Agent 边界 |
| 2 | 架构链可落地 | `静态层前置 → fan-out 四专家 → 强聚合 → 报告/争议上抛` 各环节在 §3 步骤流均有类 |
| 3 | 复用与增量边界明确 | 复用 02 篇 review 十件 + 03 篇 CodeIndexService；本篇既有类增量仅 RagConfig/CodeIndexService 两处（§3 逐处 ★） |

## 2. 多 Agent 评审架构（先看懂再动手）

```mermaid
flowchart TB
    PR["PR fixture<br/>(02 篇 LocalGitApi)"] --> CTX["PrContext<br/>hunk+改动符号"]
    CTX --> FAN["fan-out 并行<br/>(Mono.zip)"]
    FAN --> A1["安全专家<br/>挂 SastTools"]
    FAN --> A2["性能专家<br/>挂 CodeIndexTools"]
    FAN --> A3["架构专家<br/>无工具"]
    FAN --> A4["合规专家<br/>挂 CompliancePolicyRetriever"]
    A1 & A2 & A3 & A4 --> AGG["强聚合层 ReviewAggregator<br/>去重/共识/幻觉过滤/争议上抛<br/>(零 LLM)"]
    AGG -->|一致| OUT["ReviewReport"]
    AGG -->|critical 被矛盾| HITL["disputes 争议列表<br/>上抛人工"]
    style CTX fill:#e8f5e9
    style AGG fill:#fff9c4
    style HITL fill:#ffebee
```

**学习态等价（00 篇 §3.1 映射表兑现，本篇零新依赖）**：①合规策略 RAG 的 pgvector → **内存策略台账 + 关键词匹配**（`CompliancePolicyRetriever`，判定链不变、检索通道是替换缝）；②chat-fast/chat-strong 双模型档位 → **DeepSeek 单端点承载路由语义**（专家档位分配是 v7 评估闭环的成本议题，本篇只立装配缝）；③专家并行由 `Mono.zip` 表达（WebFlux 正统 fan-out），LLM 调用在 `boundedElastic`（EventLoop 零阻塞）。

**两条跨域纪律线（承接 01 篇 §1.2）**：review → index（CodeIndexService/SymbolGraph）走**公共地基复用**（00 树背书）；专家的结论聚合**不引入任何新跨域依赖**——四专家全是 review 域内 ChatClient Bean。

### 2.1 本节核对（fan-out 架构与聚合红线）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四专家与工具集对应 | 安全↔SastTools、性能↔CodeIndexTools、合规↔CompliancePolicyRetriever、架构无工具，与步骤 1 Bean 装配一致 |
| 2 | 聚合红线可读 | 一致→报告、critical 被矛盾→争议上抛；聚合层零 LLM，与步骤 2 drill 判据一致 |

## 3. 步骤流（抄一步、跑一步）

本篇结束时新增/增量的文件（**代码按步骤逐步出现，不要提前抄**；落位双层口径——第一层：固定后缀类落同名目录；第二层：无固定后缀角色类平铺域目录）：

```
demo.demo12.devops/
├── index/                                          # 01 地基域：本篇两处增量
│   ├── config/RagConfig.java                       # 01 既有 → 步骤 1 整类替换（+@Primary，四专家 Bean 并存后保 02 篇按类型注入零改动）
│   └── service/CodeIndexService.java               # 03 定义 → 步骤 2 类尾追加 validLocation（幻觉过滤）
└── review/                                         # 语义域·代码审查（02 单Agent → 本篇多Agent）
    ├── config/ReviewAgentConfig.java               # 步骤 1：四专家 ChatClient 装配
    ├── tools/SastTools.java                        # 步骤 1：安全专家挂件（@Tool）
    ├── tools/CodeIndexTools.java                   # 步骤 1：性能专家挂件（@Tool）
    ├── CompliancePolicyRetriever.java              # 步骤 1：合规专家策略检索（@Tool，内存台账替身）
    ├── ReviewReport.java                           # 步骤 2：聚合报告 record
    ├── Disputed.java                               # 步骤 2：争议项 record
    ├── ReviewAggregator.java                       # 步骤 2：强聚合层（零 LLM）
    └── controller/MultiReviewController.java       # 步骤 2 骨架（drill/aggregate）→ 步骤 3 整类替换（+fan-out 主链）
```

### 步骤 1：专家挂载件与装配（独立 ChatClient Bean + 专属工具集）

**为什么**（本篇总起三问）：①三件挂载件 + `ReviewAgentConfig` 是干什么的？——专家 = "独立 ChatClient Bean + 专属 System Prompt + 专属工具集"的可配置模板：安全专家挂 `SastTools`（SAST 结果交叉确认）、性能专家挂 `CodeIndexTools`（调用方量级证据）、合规专家挂 `CompliancePolicyRetriever`（策略检索）、架构专家无工具（边界/耦合靠语义判断）。②为什么此刻需要？——fan-out 主链（步骤 3）的四路并行就是并行调用这四个 Bean，没有装配就没有专家。③为什么这么写？——`ChatClient.Builder` 是 **prototype 作用域**（每个注入点拿到的都是新 Builder），四专家互不串味；`SastTools` 注入 `LocalGitApi`——SAST 交叉确认扫的是**注册 fixture 的真实 hunk**（不是凭空扫文件名，02 篇事实源纪律）；`CompliancePolicyRetriever` 学习态用**内存策略台账 + 关键词匹配**（pgvector 是生产态，§6，方法签名即替换缝）。**既有类增量 `RagConfig` 加 `@Primary`**：05 起上下文里有 5 个 `ChatClient` Bean，02 篇 `ReviewAgent`/`CodeQaService` 按**类型**注入会因歧义启动失败——`@Primary` 把平台默认实例标出来，既有调用方零改动（这是"多专家 Bean 并存"的必然配套，不是可选优化）。

`demo/demo12/devops/review/tools/SastTools.java`（绿地类整类登场；@Tool 真实注解，无 @ToolMethod）：

```java
package demo.demo12.devops.review.tools;

import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;
import demo.demo12.devops.review.PrContext;
import demo.demo12.devops.review.SemgrepRunner;
import demo.demo12.devops.review.StaticFinding;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/** 安全专家挂件：对 PR 改动中的指定文件跑 SAST 交叉确认（扫的是注册 fixture 的真实 hunk）。 */
@Component
public class SastTools {

    private final SemgrepRunner semgrep;
    private final LocalGitApi gitApi;

    public SastTools(SemgrepRunner semgrep, LocalGitApi gitApi) {
        this.semgrep = semgrep;
        this.gitApi = gitApi;
    }

    @Tool(description = "对 PR 改动中的指定文件跑 SAST 静态扫描，返回确定性发现（安全评论必须交叉确认）")
    public List<StaticFinding> sastScan(
            @ToolParam(description = "仓库名") String repo,
            @ToolParam(description = "PR 编号") int pr,
            @ToolParam(description = "文件路径") String filePath) {
        Diff.ChangedFile file = gitApi.getDiff(repo, pr).changedFiles().stream()
                .filter(f -> f.path().equals(filePath))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("文件不在 PR 改动中: " + filePath));
        return semgrep.run(new PrContext(repo, pr, new Diff(List.of(file)), List.of()));
    }
}
```

`demo/demo12/devops/review/tools/CodeIndexTools.java`（绿地类整类登场；消费 03 篇 CodeIndexService 终态两参签名）：

```java
package demo.demo12.devops.review.tools;

import demo.demo12.devops.index.service.CodeIndexService;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/** 性能专家挂件：查源码与真实调用方（N+1/资源泄漏分析的量级证据）。 */
@Component
public class CodeIndexTools {

    private final CodeIndexService codeIndex;

    public CodeIndexTools(CodeIndexService codeIndex) {
        this.codeIndex = codeIndex;
    }

    @Tool(description = "查询指定类的源码")
    public String source(
            @ToolParam(description = "仓库名") String repo,
            @ToolParam(description = "类全限定名") String qualifiedName) {
        return codeIndex.getSource(repo, qualifiedName);
    }

    @Tool(description = "查询指定类的真实调用方（N+1/资源泄漏分析的量级证据）")
    public List<String> callers(
            @ToolParam(description = "仓库名") String repo,
            @ToolParam(description = "类全限定名") String qualifiedName) {
        return codeIndex.getCallers(repo, qualifiedName);
    }
}
```

`demo/demo12/devops/review/CompliancePolicyRetriever.java`（绿地类整类登场；无固定后缀角色类平铺域目录，生产态 = pgvector 检索，§6）：

```java
package demo.demo12.devops.review;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/** 合规专家挂件：策略检索（学习态内存策略台账+关键词匹配；生产态 = pgvector 向量检索，签名即替换缝，§6）。 */
@Component
public class CompliancePolicyRetriever {

    private record Policy(String topic, String text) {}

    private final List<Policy> policies = List.of(
            new Policy("license", "第三方依赖不得引入 GPL-3.0 等传染性协议；Apache-2.0/MIT 可用但需登记。"),
            new Policy("数据出境", "用户个人数据不得出域；日志外发必须脱敏并经安全部审批。"),
            new Policy("出口管制", "涉密算法模块不得进入开源仓库；加密强度变更需合规会签。"));

    @Tool(description = "按主题检索企业合规策略（license、数据出境、出口管制等）")
    public String retrievePolicy(@ToolParam(description = "策略主题关键词") String topic) {
        List<Policy> hits = policies.stream()
                .filter(p -> topic.contains(p.topic()) || p.topic().contains(topic)
                        || p.text().contains(topic))
                .toList();
        if (hits.isEmpty()) {
            return "（未命中策略，按默认合规基线处理）";
        }
        StringBuilder sb = new StringBuilder();
        for (Policy p : hits) {
            sb.append("[").append(p.topic()).append("] ").append(p.text()).append("\n");
        }
        return sb.toString();
    }
}
```

`demo/demo12/devops/review/config/ReviewAgentConfig.java`（绿地类整类登场；`*Config` 固定后缀落 `config/`）：

```java
package demo.demo12.devops.review.config;

import demo.demo12.devops.review.CompliancePolicyRetriever;
import demo.demo12.devops.review.tools.CodeIndexTools;
import demo.demo12.devops.review.tools.SastTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 专家 Sub-Agent 模板：独立 ChatClient Bean + 专属 System Prompt + 专属工具集（ADR-715）。
 *  ChatClient.Builder 是 prototype 作用域——每个 @Bean 注入的都是新 Builder，四专家互不串味。 */
@Configuration
public class ReviewAgentConfig {

    @Bean
    public ChatClient securityReviewer(ChatClient.Builder builder, SastTools sastTools) {
        return builder
                .defaultSystem("你是安全评审工程师。审查越权/注入/弱加密/密钥硬编码；安全评论必须先调 sastScan 交叉确认，无静态依据不报。")
                .defaultTools(sastTools)
                .build();
    }

    @Bean
    public ChatClient performanceReviewer(ChatClient.Builder builder, CodeIndexTools codeIndexTools) {
        return builder
                .defaultSystem("你是性能评审工程师。审查 N+1 查询/复杂度/资源泄漏；结论必须先调 callers 拿调用方量级证据。")
                .defaultTools(codeIndexTools)
                .build();
    }

    @Bean
    public ChatClient architectureReviewer(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是架构评审工程师。审查模块边界/依赖方向/耦合；只评论本次 PR 改动引入的问题。")
                .build();
    }

    @Bean
    public ChatClient complianceReviewer(ChatClient.Builder builder, CompliancePolicyRetriever policyRetriever) {
        return builder
                .defaultSystem("你是合规评审工程师。依据 retrievePolicy 检索到的策略审查许可证/数据合规/出口管制；策略未命中时按默认基线并注明。")
                .defaultTools(policyRetriever)
                .build();
    }
}
```

`demo/demo12/devops/index/config/RagConfig.java` **整类替换为**（01 篇既有类增量：改动点逐处 ★）：

```java
package demo.demo12.devops.index.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class RagConfig {

    /** 平台默认 ChatClient：模型参数来自 application-demo12.yaml，构建一次、全部问答复用。
     *  ★ 本步修改：原为平台唯一 ChatClient Bean——05 起四专家 Bean 并存，按类型注入会有 5 个候选，
     *    @Primary 标记平台默认实例，01/02 篇既有调用方（CodeQaService/ReviewAgent）零改动。 */
    @Bean
    @Primary   // ★ 本步新增
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是研发效能平台的代码助手，依据给定代码片段回答，引用来源必须是 file_path 或 file:line。")
                .build();
    }
}
```

`src/main/resources/application-demo12.yaml` 追加（★ 本步新增：beans 出口——专家装配核对用；生产态收紧回 health,metrics）：

```yaml
management:                # ★ 本步新增：/actuator/beans 做专家装配核对（四专家 Bean 在不在，启动期就能 curl 出来）
  endpoints:
    web:
      exposure:
        include: health,metrics,beans
```

**✅ 立即验证**（重启应用 → 装配核对）：

```bash
curl -s http://localhost:8081/actuator/beans | grep -o 'securityReviewer\|performanceReviewer\|architectureReviewer\|complianceReviewer' | sort | uniq -c
# 预期输出（四专家 Bean 全部装配成功；缺任何一个 → 下一步 fan-out 都起不来）：
#   1 architectureReviewer
#   1 complianceReviewer
#   1 securityReviewer
#   1 performanceReviewer
```

#### 失败排查

计数为 0 → `ReviewAgentConfig` 不在 `demo.demo12.devops` 扫描范围内或 @Configuration 漏了；启动即报 `expected single matching bean but found 5` → RagConfig 的 `@Primary` 没加（02 篇 ReviewAgent 按类型注入歧义）。

---

### 步骤 2：强聚合层与演练口（零 LLM，四判定 curl 可复演）

**为什么**：①`ReviewReport`/`Disputed`/`ReviewAggregator` 是干什么的？——聚合是 fan-out 的"收口"：`ReviewAggregator` 只做四件确定性融合——①语义去重（file:line+category 同键合并）、②共识打分（每条评论命中几个专家）、③幻觉过滤（file:line 不落在已索引文件真实行区间的评论丢弃）、④争议上抛（critical 被其他专家以非 critical 矛盾 → `Disputed`，不静默采纳任一方）——**禁止重新评审**（ADR-704：对撕式重审实证性降低 precision）。②为什么此刻需要？——它是步骤 3 fan-out 的汇聚点；更重要的是它**零 LLM**，可以先于主链用演练口把四判定全部 curl 复演。③为什么这么写？——幻觉过滤依赖"文件真实行区间"，落 `CodeIndexService`（03 篇既有类**类尾追加**，检索语义归索引域）；聚合层拿到的是各专家的 `List<ReviewComment>`，`MultiReviewController` 先立 `drill/aggregate` 演练口直接喂数据——drill 通道验证的就是真聚合器（02/03/05 各篇 drill 纪律）；record 载荷 `AggregateRequest` 嵌套进唯一消费者 controller。

`demo/demo12/devops/index/service/CodeIndexService.java` **类尾追加**（03 篇既有类增量；既有三方法 `getSource`/`getCallers`/`getHistoricalBugs` 零改动；改动点逐处 ★）：

```java
    // ★ 本步新增：幻觉过滤（05 篇类尾追加）——聚合层丢弃"无代码依据"评论的判定口。
    /** file 必须已被索引、line 必须落在该文件已索引内容覆盖的行区间。学习态分块只覆盖方法体，
     *  类头/导入区以 60 行余量近似；生产态 = JavaParser AST 行号精确区间（签名不变，§6）。 */
    public boolean validLocation(String repo, String filePath, int line) {   // ★ 本步新增
        List<JavaChunk> fileChunks = fts.all(repo).stream()
                .filter(c -> c.filePath().equals(filePath))
                .toList();
        if (fileChunks.isEmpty() || line < 1) {
            return false;   // ★ 本步新增：文件未被索引 → 评论中的 file 是幻觉
        }
        int covered = fileChunks.stream().mapToInt(c -> (int) c.body().lines().count()).sum();
        return line <= covered + 60;   // ★ 本步新增：line 超出已索引内容覆盖区间 → 行号是幻觉
    }
```

`demo/demo12/devops/review/ReviewReport.java` + `demo/demo12/devops/review/Disputed.java`（绿地类整类登场；聚合产物多方消费——controller/编排器/读者——落顶层，四层判定②）：

```java
package demo.demo12.devops.review;

import java.util.List;
import java.util.Map;

/** 聚合评审报告：去重后评论 + 共识命中数 + 争议列表（聚合层唯一产物，ADR-704）。 */
public record ReviewReport(
        List<ReviewComment> comments,
        Map<String, Integer> consensus,
        List<Disputed> disputes) {

    public boolean hasDisputes() {
        return !disputes.isEmpty();
    }
}
```

```java
package demo.demo12.devops.review;

/** 争议项：critical 评论被其他专家以非 critical 矛盾 → 上抛人工（不静默采纳任一方）。 */
public record Disputed(String file, int line, String message) {}
```

`demo/demo12/devops/review/ReviewAggregator.java`（绿地类整类登场；无固定后缀聚合角色类平铺域目录，00 树行）：

```java
package demo.demo12.devops.review;

import demo.demo12.devops.index.service.CodeIndexService;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 强聚合层：只做融合（去重/共识/幻觉过滤/争议上抛），禁止重新评审（ADR-704）。
 *  全部判定确定性、零 LLM——drill 演练口可直接复演。 */
@Component
public class ReviewAggregator {

    private final CodeIndexService codeIndex;

    public ReviewAggregator(CodeIndexService codeIndex) {
        this.codeIndex = codeIndex;
    }

    public ReviewReport aggregate(String repo, List<List<ReviewComment>> perAgent) {
        List<ReviewComment> deduped = semanticDedup(flatten(perAgent));   // ① 语义去重
        Map<String, Integer> consensus = countAgents(deduped, perAgent);  // ② 共识打分（命中专家数）
        List<ReviewComment> grounded = deduped.stream()                   // ③ 幻觉过滤
                .filter(c -> codeIndex.validLocation(repo, c.file(), c.line()))
                .toList();
        List<Disputed> disputes = findDisputes(grounded, perAgent);       // ④ 争议上抛
        return new ReviewReport(grounded, consensus, disputes);
    }

    private List<ReviewComment> flatten(List<List<ReviewComment>> perAgent) {
        return perAgent.stream().flatMap(List::stream).toList();
    }

    /** 同一 file:line + 同类别的评论合并（首见保留）。 */
    private List<ReviewComment> semanticDedup(List<ReviewComment> all) {
        Set<String> seen = new HashSet<>();
        List<ReviewComment> out = new ArrayList<>();
        for (ReviewComment c : all) {
            String key = c.file() + "#" + c.line() + "#" + c.category();
            if (seen.add(key)) {
                out.add(c);
            }
        }
        return out;
    }

    /** 共识：file:line 被几个专家命中（[2/2] 高置信、[1/2] 单方观点）。 */
    private Map<String, Integer> countAgents(List<ReviewComment> deduped,
                                             List<List<ReviewComment>> perAgent) {
        return deduped.stream().collect(Collectors.toMap(
                c -> c.file() + "#" + c.line(),
                c -> (int) perAgent.stream()
                        .filter(agentList -> agentList.stream()
                                .anyMatch(a -> a.file().equals(c.file()) && a.line() == c.line()))
                        .count(),
                Integer::sum));
    }

    /** critical 被同一位置的非 critical 矛盾 → 争议（只对 grounded 判定）。 */
    private List<Disputed> findDisputes(List<ReviewComment> grounded,
                                        List<List<ReviewComment>> perAgent) {
        List<Disputed> disputes = new ArrayList<>();
        for (ReviewComment c : grounded) {
            boolean contradicted = perAgent.stream().flatMap(List::stream)
                    .anyMatch(a -> a.file().equals(c.file()) && a.line() == c.line()
                            && "critical".equals(c.severity()) && !"critical".equals(a.severity()));
            if (contradicted) {
                disputes.add(new Disputed(c.file(), c.line(), c.message()));
            }
        }
        return disputes;
    }
}
```

`demo/demo12/devops/review/controller/MultiReviewController.java`（绿地类整类登场；本篇骨架步骤——先立演练口，步骤 3 整类替换长出主链）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.review.ReviewAggregator;
import demo.demo12.devops.review.ReviewComment;
import demo.demo12.devops.review.ReviewReport;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 多 Agent 评审端点（路由仍统一 /demo12 前缀）：步骤 2 先立聚合演练口，步骤 3 长出 fan-out 主链。 */
@RestController
@RequestMapping("/demo12/review/multi")
public class MultiReviewController {

    private final ReviewAggregator aggregator;

    public MultiReviewController(ReviewAggregator aggregator) {
        this.aggregator = aggregator;
    }

    /** 聚合演练：直接喂各专家评论，复演聚合四判定（零 LLM；生产态无此端点）。 */
    @PostMapping("/drill/aggregate")
    public ReviewReport aggregate(@RequestBody AggregateRequest request) {
        return aggregator.aggregate(request.repo(), request.perAgent());
    }

    /** 演练载荷：repo + 每个专家的评论数组（record + Jackson，禁手写 JSON）。 */
    public record AggregateRequest(String repo, List<List<ReviewComment>> perAgent) {}
}
```

**✅ 立即验证**（重启应用 → 四判定一次复演：去重/共识/幻觉过滤/争议上抛）：

```bash
curl -s -X POST http://localhost:8081/demo12/review/multi/drill/aggregate \
  -H "Content-Type: application/json" \
  -d '{"repo":"core","perAgent":[
    [{"id":"c1","file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":12,"severity":"critical","category":"安全","message":"登录 token 使用 MD5","confidence":0.9},
     {"id":"c3","file":"Ghost.java","line":5,"severity":"major","category":"正确性","message":"幽灵文件","confidence":0.8}],
    [{"id":"c1","file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":12,"severity":"critical","category":"安全","message":"登录 token 使用 MD5","confidence":0.85},
     {"id":"c2","file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":12,"severity":"major","category":"性能","message":"循环内查库","confidence":0.8},
     {"id":"c4","file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":99999,"severity":"minor","category":"可维护性","message":"行号越界","confidence":0.7}]]}'
# 预期输出（心算可核：c1 双专家重复→合并保留首见；c3 文件未索引、c4 行号越界→幻觉过滤剔除；
# c1 critical 与 c2 major 同位置矛盾→争议；c2 与 c1 同 file:line 但类别不同→不去重）：
# {"comments":[
#   {"id":"c1","file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":12,"severity":"critical","category":"安全","message":"登录 token 使用 MD5","confidence":0.9},
#   {"id":"c2","file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":12,"severity":"major","category":"性能","message":"循环内查库","confidence":0.8}],
#  "consensus":{"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java#12":2,"Ghost.java#5":1,"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java#99999":1},
#  "disputes":[
#   {"file":"/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java","line":12,"message":"登录 token 使用 MD5"}]}
```

#### 失败排查

`Ghost.java` 评论没被剔 → `validLocation` 没接进 filter 或 repo 传错（样例仓仓名是 `core`）；四条评论全部原样返回 → `ReviewAggregator` 未被扫描（域目录漏 @Component）；反序列化全 null → 请求体字段与 record 非 camelCase 逐字对齐（entity/反序列化头号反模式）。

---

### 步骤 3：fan-out 主链（四专家并行 + 汇聚聚合）

**为什么**：①`ReviewOrchestrator` 是干什么的？——把"拉 diff → 提符号 → 四专家并行 → 汇聚聚合"串成主链：四个专家的 LLM 调用各自包 `Mono.fromCallable + boundedElastic`（EventLoop 零阻塞），`Mono.zip` 天然并行（zip 订阅即同时触发四路），汇聚后交 `ReviewAggregator`（上一步已验证的同一聚合器）。②为什么此刻需要？——聚合判定（步骤 2）已可复演，主链只剩"专家从哪来、结论怎么汇"。③为什么这么写？——专家注入必须 `@Qualifier` 按名（5 个 ChatClient Bean 并存，按类型永远歧义）；主链的 diff/符号提取是阻塞 IO（git fixture/文件），放 `boundedElastic`（02 篇 controller 同款）；日志 `MULTI|agent=<角色> comments=<n>` 是并行度的观察出口——四路时间戳接近即并行、线性排开即串行退化。

`demo/demo12/devops/review/ReviewOrchestrator.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/** fan-out：四专家并行评审同一 PR，Mono.zip 汇聚后交强聚合（ADR-715）。
 *  LLM 调用包 boundedElastic（WebFlux 铁律：EventLoop 不 block）。 */
@Component
public class ReviewOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ReviewOrchestrator.class);

    private final ChatClient securityReviewer;
    private final ChatClient performanceReviewer;
    private final ChatClient architectureReviewer;
    private final ChatClient complianceReviewer;
    private final ReviewAggregator aggregator;

    public ReviewOrchestrator(@Qualifier("securityReviewer") ChatClient securityReviewer,     // ★ 五 Bean 并存，按名注入
                              @Qualifier("performanceReviewer") ChatClient performanceReviewer,
                              @Qualifier("architectureReviewer") ChatClient architectureReviewer,
                              @Qualifier("complianceReviewer") ChatClient complianceReviewer,
                              ReviewAggregator aggregator) {
        this.securityReviewer = securityReviewer;
        this.performanceReviewer = performanceReviewer;
        this.architectureReviewer = architectureReviewer;
        this.complianceReviewer = complianceReviewer;
        this.aggregator = aggregator;
    }

    /** 四专家并行评审同一 PR（zip 订阅即四路同时触发），汇聚后交强聚合。 */
    public Mono<ReviewReport> reviewInParallel(PrContext ctx) {
        Mono<List<ReviewComment>> security = review("security", securityReviewer, ctx);
        Mono<List<ReviewComment>> performance = review("performance", performanceReviewer, ctx);
        Mono<List<ReviewComment>> architecture = review("architecture", architectureReviewer, ctx);
        Mono<List<ReviewComment>> compliance = review("compliance", complianceReviewer, ctx);
        return Mono.zip(security, performance, architecture, compliance)
                .map(t -> aggregator.aggregate(ctx.repo(),
                        List.of(t.getT1(), t.getT2(), t.getT3(), t.getT4())));
    }

    /** 单专家评审：实体容器用 ParameterizedTypeReference（真实 API，泛型反序列化）。 */
    private Mono<List<ReviewComment>> review(String role, ChatClient reviewer, PrContext ctx) {
        return Mono.fromCallable(() -> {
                    List<ReviewComment> comments = reviewer.prompt()
                            .user(ctx.toPrompt())   // 专家 System Prompt 已在 Bean 上 defaultSystem，这里只喂 PR 上下文
                            .call()
                            .entity(new ParameterizedTypeReference<List<ReviewComment>>() {});
                    log.info("MULTI|agent={} pr={} comments={}", role, ctx.prNumber(), comments.size());
                    return comments;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo12/devops/review/controller/MultiReviewController.java` **整类替换为**（既有类增量：+主链端点与依赖注入；改动点逐处 ★）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.index.SymbolGraph;
import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;
import demo.demo12.devops.review.PrContext;
import demo.demo12.devops.review.ReviewAggregator;
import demo.demo12.devops.review.ReviewComment;
import demo.demo12.devops.review.ReviewOrchestrator;
import demo.demo12.devops.review.ReviewReport;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/** 多 Agent 评审端点。 */
@RestController
@RequestMapping("/demo12/review/multi")
public class MultiReviewController {

    private final LocalGitApi gitApi;               // ★ 本步新增：主链三依赖（原仅 aggregator）
    private final SymbolGraph symbolGraph;          // ★ 本步新增
    private final ReviewOrchestrator orchestrator;  // ★ 本步新增
    private final ReviewAggregator aggregator;

    public MultiReviewController(LocalGitApi gitApi, SymbolGraph symbolGraph,       // ★ 本步修改：原单参构造
                                 ReviewOrchestrator orchestrator, ReviewAggregator aggregator) {
        this.gitApi = gitApi;
        this.symbolGraph = symbolGraph;
        this.orchestrator = orchestrator;
        this.aggregator = aggregator;
    }

    @PostMapping("/drill/aggregate")   // 既有端点照抄（步骤 2 已验证）
    public ReviewReport aggregate(@RequestBody AggregateRequest request) {
        return aggregator.aggregate(request.repo(), request.perAgent());
    }

    /** 主链：拉 diff → 提符号 → 四专家 fan-out → 强聚合（结论建议态不 auto-merge，ADR-705）。 */
    @PostMapping("/{repo}/{pr}")   // ★ 本步新增
    public Mono<ReviewReport> review(@PathVariable String repo, @PathVariable int pr) {
        return Mono.fromCallable(() -> {
                    Diff diff = gitApi.getDiff(repo, pr);   // 02 篇事实源（fixture）
                    List<String> hunks = diff.changedFiles().stream()
                            .map(Diff.ChangedFile::diffHunk)
                            .toList();
                    return new PrContext(repo, pr, diff, symbolGraph.extractChangedMethods(hunks));
                })
                .subscribeOn(Schedulers.boundedElastic())   // git/文件 IO 不占 EventLoop
                .flatMap(orchestrator::reviewInParallel);
    }

    public record AggregateRequest(String repo, List<List<ReviewComment>> perAgent) {}
}
```

**✅ 立即验证**（注册 fixture（02 篇演练口）→ 跑主链。主链 LLM 路径依赖 `DEEPSEEK_API_KEY`；聚合判定已在步骤 2 零 LLM 复演，本步判据看并行日志与报告结构）：

```bash
# ① 注册含敏感改动的 fixture（02 篇 /demo12/review/drill/pr 契约原样复用）
curl -s -X POST http://localhost:8081/demo12/review/drill/pr \
  -H "Content-Type: application/json" \
  -d '{"pr":101,"changedFiles":[{"path":"src/com/acme/order/OrderService.java","diffHunk":"@@ -1,3 +1,4 @@\n+String hash = MessageDigest.getInstance(\"MD5\").digest(data);"}]}'
# 预期输出：{"pr":101,"changedFiles":[...]}

# ② 跑多 Agent 评审主链
curl -s -X POST http://localhost:8081/demo12/review/multi/core/101
# 预期输出（措辞因模型而异；结构判据 = comments/consensus/disputes 三键齐备、
# comments 均为 file:line 建议态、无 staticFindings 混入——L1 结果不进多 Agent 链）：
# {"comments":[{"id":"c-1","file":"src/com/acme/order/OrderService.java","line":1,...}],"consensus":{...},"disputes":[...]}

# ③ 并行度观察出口（时间戳接近 = 并行；线性排开 = 串行退化）
grep "MULTI|agent" 应用日志 | tail -4
# 预期输出（四角色各一行、时间戳接近）：
# MULTI|agent=security pr=101 comments=1
# MULTI|agent=performance pr=101 comments=0
# MULTI|agent=architecture pr=101 comments=0
# MULTI|agent=compliance pr=101 comments=1
```

#### 失败排查

启动报 `expected single matching bean` → 四专家 Bean 少装一个或 `@Qualifier` 名字与 Bean 方法名不一致；主链 404 → fixture 未注册（先跑 ①，02 篇 LocalGitApi 抛 "PR fixture 未注册"）；`sastScan` 抛 "文件不在 PR 改动中" → 专家给的 filePath 与 fixture 的 path 不一致（模型幻觉路径，安全专家被提示词约束必须交叉确认）；四路日志时间戳线性排开 → `boundedElastic` 桥接漏写（EventLoop 上串行等待）。

---

### 步骤 4：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 装配完整 | 四专家 Bean 全部在上下文 | 步骤 1 `/actuator/beans` 计数 4 |
| 2 | 聚合去重 | 同 file:line+category 重复评论合并（首见保留） | 步骤 2 drill：c1 双专家 → 1 条 |
| 3 | 幻觉过滤 | 未索引文件/越界行号的评论 100% 剔除 | 步骤 2 drill：c3/c4 不在 comments |
| 4 | 争议上抛 | critical 被非 critical 矛盾 100% 进 disputes（不静默采纳） | 步骤 2 drill：disputes 含 c1 |
| 5 | 聚合不重审 | 聚合层零 LLM 调用（只做确定性融合） | `grep -c "MULTI\\|agent" 日志` = 4（全在编排器，聚合器无日志出口） |
| 6 | 覆盖提升 | 多专家发现问题数 ≥ 单 Agent 2 倍 | 主链报告 comments 数 vs 02 篇 `POST /demo12/review/core/101` 结果对比 |

**全篇回归**（改任何后续篇前先复跑）：

```bash
# 回归 1：聚合四判定（零 LLM，秒级）
curl -s -X POST http://localhost:8081/demo12/review/multi/drill/aggregate -H "Content-Type: application/json" \
  -d '{"repo":"core","perAgent":[]}' | grep -o '"comments":\[\]'
# 预期输出（空输入零评论——聚合器对空安全）：
# {"comments":[]}

# 回归 2：主链仍走 02 篇单 Agent 审查口（既有端点零破坏）
curl -s -X POST http://localhost:8081/demo12/review/core/101 | grep -o '"staticFindings"'
# 预期输出：RagConfig @Primary 之后 02 篇按类型注入零改动：
# "staticFindings"
```

#### 失败排查

回归 2 报 Bean 歧义 → `@Primary` 被误删（01/02 篇调用方全挂）；回归 1 非空 → drill 端点被改（聚合器必须对空输入安全）。

## 4. 验收标准（量化）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 覆盖提升 | 多专家发现的问题数 ≥ 单 Agent 2 倍（安全/性能/架构分域） |
| 2 | 误报率 | 聚合后误报率 < 5%（02 篇静态层前置 + 本篇幻觉过滤） |
| 3 | 去重有效 | 多专家重复评论合并率 ≥ 90% |
| 4 | 争议上抛 | 冲突评论 100% 上抛人工（不静默采纳任一方） |
| 5 | 聚合不重审 | 聚合层零重新审查（只融合，零 LLM） |

### 4.1 本节核对（验收口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 验收项可度量 | 五项均含数值/可判定标准（≥2 倍、<5%、≥90%、100% 上抛、零重审） |
| 2 | 每项有代码落点 | 覆盖→步骤 3 fan-out；误报→02 篇 L1+步骤 2 validLocation；去重→semanticDedup；争议→findDisputes；不重审→aggregate 零 LLM |

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-704 | 多 Agent 评审 = fan-out + 强聚合（聚合禁止重审） | 预录主决策本篇落地：对撕式重审实证性降低 precision |
| ADR-715 | 专家 = 独立 ChatClient Bean + 专属工具集（prototype Builder 装配） | 旧稿 715"并行专家+强聚合"与预录 704 重复——让位改记装配模式（13 篇对账时统一措辞） |
| ADR-716 | 聚合层四职能：去重/共识/幻觉过滤/争议上抛 | 聚合是成败核心；四职能全确定性、零 LLM 可复演 |
| ADR-717 | 专家工具集按角色独占隔离 | 旧稿 717"静态层前置"与预录 702 重复——让位改记工具隔离（架构专家无工具也是一条纪律）；静态层前置由 702 承载 |

### 5.1 本节核对（ADR 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 每条 ADR 有代码落点 | 704→ReviewAggregator 零 LLM；715→ReviewAgentConfig；716→aggregate 四步；717→defaultTools 按角色挂载 |
| 2 | 与预录/总账衔接 | 704 落地引用；715/717 让位说明已登记，编号与 04 篇 714 衔接、无重号 |

## 6. 生产态升级（学习态不落地，替换缝 = 方法签名）

| 学习态形态 | 生产态形态 | 需在 pom.xml 添加依赖 |
|-----------|-----------|---------------------|
| `CompliancePolicyRetriever` 内存策略台账+关键词匹配 | pgvector 向量检索（`VectorStore.similaritySearch(SearchRequest)`） | `org.springframework.ai:spring-ai-starter-vectorstore-pgvector` |
| 四专家全走 DeepSeek 单端点 | chat-fast（架构/风格）/chat-strong（安全/合规）档位分配：`defaultOptions(options -> options.model("..."))` 按角色配模型 | 无（配置驱动） |
| `CodeIndexService.validLocation` 索引覆盖区间近似 | JavaParser AST 行号精确区间（编译单元 primary type 行范围） | `com.github.javaparser:javaparser-core` |
| `LocalGitApi` 内存 fixture / `SemgrepRunner` 规则替身 | GitLab MR API diff / semgrep CLI `--json`（02 篇 §6 同款） | 无（进程调用/WebClient） |
| `/actuator/beans` 装配核对出口 | 收紧回 `health,metrics`（专家装配属启动期断言，生产用配置审计替代） | 无 |

## 7. 总结

v5 把单 Agent 审查升级为"并行专家 + 强聚合"：`ReviewAgentConfig` 用四个独立 ChatClient Bean 表达专家（安全挂 `SastTools`、性能挂 `CodeIndexTools`、合规挂 `CompliancePolicyRetriever`、架构无工具），`RagConfig` 以 `@Primary` 保住既有按类型注入零改动；`ReviewOrchestrator` 用 `Mono.zip` 并行 fan-out（`ParameterizedTypeReference` 泛型容器真实 API、`boundedElastic` 桥接）；`ReviewAggregator` 只做去重/共识/幻觉过滤/争议上抛、**禁止重新评审**（ADR-704），四判定经 `drill/aggregate` 全部零 LLM 复演。

**v5 的痛点（驱动下一迭代）**：主链流程是硬编码的——"先静态后语义、四专家齐跑再聚合"写死在 `ReviewOrchestrator` 里，改评审顺序/增减环节要改 Java 代码并重发版。**需要把流程外置为数据**：DAG 定义 + 状态机。→ [06-工作流编排.md](06-工作流编排.md)

> 本节核对（一句话）：总结中六个组件（ReviewAgentConfig、SastTools、CodeIndexTools、CompliancePolicyRetriever、ReviewOrchestrator、ReviewAggregator）与正文步骤 1-3 对应，v5 痛点（流程硬编码）与 [06] 的 DAG+状态机方案一一对应，即 PASS。
