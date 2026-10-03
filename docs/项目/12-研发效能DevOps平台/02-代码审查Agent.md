# 项目 12：研发效能 DevOps 平台 — 02-代码审查 Agent

> **定位**：把 PR 审查从"人肉 + 漏检"升级为"静态层硬门禁 + LLM 语义层"的两级流水线——确定性检查先行，LLM 只做语义审查并输出 hunk 级"建议"（误报率 < 5%）。[教程 04-企业级架构主干/02-全链路可观测性 §SAST] + [教程 05-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏 §误报]的落地。**本篇代码完整可手写**，全部落在 `demo.demo12.devops.{review,index}`（01 篇终态 = 本篇读者落盘基线：代码索引与问答已就位，index 域是 00 树背书的公共地基）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，整类替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——L1 静态层（步骤 3）、L2 语义审查（步骤 4）、误报回流（步骤 5）互不提前。
>
> **读者画像**：已完成 [01-最小Demo搭建](01-最小Demo搭建.md) 的代码索引。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/11-安全与权限控制 §SAST 与 LLM 结合]、[教程 08-架构师进阶/03-自我反思与Agent评估 §误报率]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | PR 事件接入（diff 演练注册）；L1 静态层硬门禁（确定性规则替身）；L2 LLM 语义审查（hunk 级建议）；误报学习库（人工驳回回流） |
| **影响了哪些模块** | 新增 `review/` 语义域十件（Diff/PrContext/StaticFinding/ReviewComment/SemgrepRunner/ReviewAgent/FalsePositiveLibrary + service 两件 + controller）；index 域增量 `SymbolGraph`（02 地基复用纪律线）；01 篇类零改动 |
| **架构如何演进** | 单 Agent 审查：`ReviewController → L1 静态层 → L2 LLM 语义层 → 误报学习库` |
| **上一版痛点是什么** | 人肉审查漏检；纯 LLM 误报率高（~33%）；评论不可采纳（file 级泛泛） |

### 1.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全且痛点承接 | 痛点（人肉漏检、LLM 误报 33%）与 01 篇 §4 末尾痛点一致 |
| 2 | 架构链可落地 | 五环节在步骤 1-5 各有出口（diff 注册→L1→L2→反馈），不悬空 |
| 3 | 复用关系明确 | `SymbolGraph`/`ChatClient` 复用 index 地基，与 01 篇 §1.2 铁律②一致 |

## 2. 两级审查流水线（先看懂再动手）

```mermaid
flowchart LR
    PR["PR 事件<br/>（diff 演练注册）"] --> STATIC{"L1 静态层<br/>确定性规则硬门禁"}
    STATIC -->|"命中"| BLOCK["真阳性确认<br/>（SAST 规则判定，非 LLM）"]
    STATIC -->|"通过"| SEMANTIC["L2 LLM 语义层<br/>hunk 级审查"]
    SEMANTIC --> COMMENTS["hunk 级评论<br/>（建议态）"]
    COMMENTS --> FEEDBACK["采纳/驳回回流<br/>误报学习库"]
    FEEDBACK -.->|"负样例注入"| SEMANTIC
    style STATIC fill:#e8f5e9
    style SEMANTIC fill:#fff9c4
    style FEEDBACK fill:#e3f2fd
```

**SAST + LLM 结合**（[调研 研发效能 2026 §代码审查]）：混合框架 F1 0.91-0.95 vs 纯 SAST 0.10-0.55 vs 纯 LLM 0.61-0.68。**关键红线：禁止 LLM 自动 suppression 真阳性**——LLM 过滤 SAST 误报时会系统性误杀真漏洞（CWE-327 弱密码学漏判率 77%）。L1 命中的处置由确定性规则判定，不交给 LLM。

**学习态等价（00 篇 §3.1 映射表兑现，本篇零新依赖）**：Semgrep CLI / Git 平台 API / JavaParser AST 全部是生产态能力——学习态用**确定性演练替身**（`SemgrepRunner` 规则匹配假结果、`LocalGitApi` 内存 fixture、`SymbolGraph` 签名正则），**判定逻辑（两级分工/红线/回流）与生产态逐字相同**，外部接入点是"概念代码"边界。

### 2.1 本节核对（流水线分工与红线）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | L1/L2 分工清晰 | L1 确定性规则硬门禁（零 LLM）→ L2 LLM 语义（hunk 级建议态），图中分支与步骤 3/4 对应 |
| 2 | 红线可读 | "禁止 LLM suppression 真阳性"在步骤 3 `StaticFinding` 与步骤 4 `ReviewAgent` 系统提示均有体现 |
| 3 | 学习态等价成立 | 三处替身的**方法签名**与生产态形态一致（替换缝见 §6 生产态升级） |

---

## 3. 步骤流（抄一步、跑一步）

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo12
└── devops/
    ├── index/                            # 01 地基域（01 篇终态零改动，本篇仅增量一件）
    │   ├── ...                           # （01 篇已建：RagConfig/CodeSearchService/FtsStore/JavaChunk 等，此处不重复展示）
    │   └── SymbolGraph.java              # 步骤 2：符号调用图（改动方法提取；地基复用纪律线，index 不 import review）
    └── review/                           # 语义域·代码审查（02）：两级流水线与误报回流
        ├── controller/
        │   └── ReviewController.java     # 步骤 1 骨架（diff 注册/查询）→ 2/3/4/5 增量（整类替换，★ 标注）
        ├── service/
        │   ├── StaticAnalysisService.java    # 步骤 3：L1 静态层编排（硬门禁，零 LLM）
        │   └── ReviewFeedbackService.java    # 步骤 5：误报反馈闭环
        ├── Diff.java                     # 步骤 1：PR 差异 record（多消费点落顶层）
        ├── PrContext.java                # 步骤 2：PR 上下文 record（含 toPrompt）
        ├── StaticFinding.java            # 步骤 3：静态发现 record
        ├── ReviewComment.java            # 步骤 4：审查评论 record
        ├── SemgrepRunner.java            # 步骤 3：SAST 演练替身（确定性规则；生产态=semgrep CLI）
        ├── ReviewAgent.java              # 步骤 4：LLM 语义层 Agent
        └── FalsePositiveLibrary.java     # 步骤 5：误报学习库（负样例 few-shot）
```

00 树 review/ 段的 `GitApi / LocalGitApi` 两行在**本篇消解为单一实现类 `LocalGitApi`**（旧稿 interface+impl 违反"禁仪式接口"，裁定同 11 项目 MlopsGateway——00 树注已登记，收官回填时合并树行）。

---

### 步骤 1：PR 接入最小闭环（Diff + LocalGitApi 消解替身）

**为什么**（review 域总起三问）：①`Diff`/`LocalGitApi` 是干什么的？——`Diff` 是 PR 差异载体（按文件拆的 unified hunk，后续 L1 扫描与 L2 审查的唯一事实源）；`LocalGitApi` 是 Git 平台访问的**学习态替身**：真实平台走 GitLab/GitHub API 或本地 git CLI（阻塞进程调用），学习态用**内存 fixture 注册表**承载——审查的判定逻辑（谁审、审什么）与 diff 从哪来完全解耦，替换缝就是 `getDiff(repo, pr)` 一个方法。②为什么此刻需要？——两级流水线的入口是"拿到增量 diff"，没有它 L1/L2 都无米下锅。③为什么这么写？——**旧稿 `GitApi` interface + `LocalGitApi` impl 是"禁仪式接口"反模式**（单实现建 interface 是为规范而规范），消解为单一具体类；fixture 经**演练端点注册**而非硬编码常量——恶意清单喂入同款手法（08 项目 12 篇先例），三类样件（含/不含 Java 变更、含敏感规则命中）映射后续步骤的全部验证路径；`Diff` 是 L1/L2/上下文三方消费的登记实体，落顶层而非嵌套（四层判定②）。

`demo/demo12/devops/review/Diff.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review;

import java.util.List;

/** PR 差异：按文件拆分的 unified hunk（L1 扫描与 L2 审查的唯一事实源）。 */
public record Diff(List<ChangedFile> changedFiles) {

    /** 单个变更文件：path + unified diff hunk 文本。 */
    public record ChangedFile(String path, String diffHunk) {}
}
```

`demo/demo12/devops/review/LocalGitApi.java`（绿地类整类登场；Git 平台访问消解替身，生产态=GitLab API/git CLI，签名即替换缝）：

```java
package demo.demo12.devops.review;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Git 平台访问（学习态内存 fixture 替身）：旧稿 GitApi interface + LocalGitApi impl 消解为单一实现类——
 *  单实现建 interface 是"禁仪式接口"反模式（裁定同 11 项目 MlopsGateway）。
 *  生产态替换缝 = getDiff 换 GitLab/GitHub API 或 git CLI（ProcessBuilder），调用方零改动。 */
@Component
public class LocalGitApi {

    private final Map<String, Diff> fixtures = new ConcurrentHashMap<>();

    /** 演练注册：pr-N 的 diff fixture（生产态无此方法——diff 由平台 API 实时拉取）。 */
    public void registerFixture(int pr, Diff diff) {
        fixtures.put("core#" + pr, diff);
    }

    /** 取 PR 增量 diff。 */
    public Diff getDiff(String repo, int prNumber) {
        Diff diff = fixtures.get(repo + "#" + prNumber);
        if (diff == null) {
            throw new IllegalStateException("PR fixture 未注册: repo=" + repo + " pr=" + prNumber
                    + "（先 POST /demo12/review/drill/pr 注册）");
        }
        return diff;
    }
}
```

`demo/demo12/devops/review/controller/ReviewController.java`（绿地类整类登场；本篇骨架步骤，后续 2/3/4/5 各整类替换）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/review")
public class ReviewController {

    private final LocalGitApi gitApi;

    public ReviewController(LocalGitApi gitApi) {
        this.gitApi = gitApi;
    }

    /** 演练注册：把 PR diff fixture 喂进 LocalGitApi（生产态无此端点）。 */
    public record PrFixture(int pr, List<Diff.ChangedFile> changedFiles) {}

    @PostMapping("/drill/pr")
    public Map<String, Integer> register(@RequestBody PrFixture fixture) {
        gitApi.registerFixture(fixture.pr(), new Diff(fixture.changedFiles()));
        return Map.of("registered", fixture.pr(), "files", fixture.changedFiles().size());
    }

    /** diff 查询出口：注册的 PR 审了什么，先看得见。 */
    @GetMapping("/{repo}/{pr}/diff")
    public Diff diff(@PathVariable String repo, @PathVariable int pr) {
        return gitApi.getDiff(repo, pr);
    }
}
```

**材料——注册一个心算可核的 PR fixture**（一个 Java 变更文件，hunk 里埋两处步骤 3 会命中的模式）：

```bash
curl -s -X POST http://localhost:8081/demo12/review/drill/pr \
  -H "Content-Type: application/json" \
  -d '{"pr":101,"changedFiles":[{"path":"src/ChangeMe.java","diffHunk":"+import java.security.MessageDigest;\n+public String hash(String raw) throws Exception {\n+    MessageDigest md = MessageDigest.getInstance(\"MD5\");\n+    return System.out.println(md.digest(raw.getBytes())).toString();\n+}"}]}'
# 预期输出：
# {"registered":101,"files":1}
```

**✅ 立即验证**（重启应用 → 注册 → 查 diff）：

```bash
curl -s http://localhost:8081/demo12/review/core/101/diff
# 预期输出（fixture 原样回放——LocalGitApi 是事实源）：
# {"changedFiles":[{"path":"src/ChangeMe.java","diffHunk":"+import java.security.MessageDigest;\n+public String hash(String raw) throws Exception {\n+    MessageDigest md = MessageDigest.getInstance(\"MD5\");\n+    return System.out.println(md.digest(raw.getBytes())).toString();\n+}"}]}
```

#### 失败排查

`PR fixture 未注册` → 应用重启后内存 fixture 清零（学习态纪律），先重跑 drill/pr 注册；`registered` 缺失 → 请求体字段名 `pr`/`changedFiles` 与 `PrFixture` record 逐字核对（Jackson 按字段名映射）。

---

### 步骤 2：PrContext 与符号提取（index 地基增量 SymbolGraph）

**为什么**：①`PrContext`/`SymbolGraph` 是干什么的？——LLM 审查的**上下文策略**是"只喂改动 hunk + 改动方法符号"，绝不整仓投喂（上下文预算与信噪比双输）：`PrContext` 把 diff + 改动方法打包成审查上下文（`toPrompt` 是唯一提示词拼装点）；`SymbolGraph` 负责从 hunk 里提取改动方法符号。②为什么此刻需要？——diff（步骤 1）只有被装进上下文才产生审查价值，而符号提取决定 L2 审查"看多细"（hunk 级定位的原料）。③为什么这么写？——`SymbolGraph` 落 **index 域**（00 树权威行：01 地基、02 复用）且方法签名收**纯 String 入参**（`List<String> diffHunks`）——index 是公共地基，绝不能反向 import review 的类型（依赖方向：review→index 单向）；学习态用**签名正则扫 hunk 增行**（`+` 开头且形如方法签名），JavaParser AST 解析是生产态能力（§6），元数据形态（`name(argCount)`）学习态就打全；`PrContext.toPrompt` 是唯一拼装点——后续误报负样例（步骤 5）注入时改的是 ReviewAgent 而非这里，职责不串。

`demo/demo12/devops/index/SymbolGraph.java`（绿地类整类登场；00 树 index 域 02 行，地基复用纪律线）：

```java
package demo.demo12.devops.index;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 符号调用图（学习态：签名正则扫 hunk 增行；生产态 = JavaParser AST 调用图，§6）。
 *  入参收纯 String（hunk 文本）——index 是公共地基，不 import review 的类型（依赖方向 review→index 单向）。 */
@Component
public class SymbolGraph {

    // 与 JavaChunkIndexer 同款启发式：可见性修饰符开头的单行方法签名（多行签名/接口默认方法属生产态 AST 能力）
    private static final Pattern ADDED_LINE = Pattern.compile("^\\+\\s*(public|protected|private)\\s[^;{]*\\([^)]*\\)[^{]*\\{\\s*$");
    private static final Pattern METHOD_NAME = Pattern.compile("(\\w+)\\s*\\(");

    /** 从 diff hunk 里提取新增方法符号（"name(argCount)" 形态，去重保序）。 */
    public List<String> extractChangedMethods(List<String> diffHunks) {
        return diffHunks.stream()
                .flatMap(hunk -> hunk.lines())
                .map(ADDED_LINE::matcher)
                .filter(Matcher::matches)
                .map(m -> methodName(m.group()))
                .distinct()
                .collect(Collectors.toList());
    }

    private String methodName(String signatureLine) {
        Matcher m = METHOD_NAME.matcher(signatureLine);
        String last = "";
        while (m.find()) {
            last = m.group(1);   // 最后一个标识符=方法名（返回类型/参数类型名被跳过）
        }
        return last;
    }
}
```

`demo/demo12/devops/review/PrContext.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review;

import java.util.List;

/** 审查上下文：增量 diff + 定向拉取的改动方法（勿整仓喂 LLM）。 */
public record PrContext(
        String repo,
        int prNumber,
        Diff diff,
        List<String> changedMethods) {

    /** 转成 LLM 提示：只含改动 hunk + 改动方法符号（唯一拼装点）。 */
    public String toPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append("仓库: ").append(repo).append("  PR #").append(prNumber).append("\n\n");
        for (Diff.ChangedFile f : diff.changedFiles()) {
            sb.append("### ").append(f.path()).append("\n```diff\n")
              .append(f.diffHunk()).append("\n```\n\n");
        }
        sb.append("改动方法: ").append(changedMethods).append("\n");
        return sb.toString();
    }
}
```

`demo/demo12/devops/review/controller/ReviewController.java` **整类替换为**（既有类增量：+SymbolGraph 注入 + context 出口；改动点逐处 ★）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.index.SymbolGraph;
import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;
import demo.demo12.devops.review.PrContext;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/review")
public class ReviewController {

    private final LocalGitApi gitApi;
    private final SymbolGraph symbolGraph;   // ★ 本步新增：改动方法提取（index 地基复用）

    // ★ 本步修改：构造器追加 symbolGraph 参数
    public ReviewController(LocalGitApi gitApi, SymbolGraph symbolGraph) {
        this.gitApi = gitApi;
        this.symbolGraph = symbolGraph;
    }

    /** 演练注册：把 PR diff fixture 喂进 LocalGitApi（生产态无此端点）。 */
    public record PrFixture(int pr, List<Diff.ChangedFile> changedFiles) {}

    @PostMapping("/drill/pr")
    public Map<String, Integer> register(@RequestBody PrFixture fixture) {
        gitApi.registerFixture(fixture.pr(), new Diff(fixture.changedFiles()));
        return Map.of("registered", fixture.pr(), "files", fixture.changedFiles().size());
    }

    /** diff 查询出口：注册的 PR 审了什么，先看得见。 */
    @GetMapping("/{repo}/{pr}/diff")
    public Diff diff(@PathVariable String repo, @PathVariable int pr) {
        return gitApi.getDiff(repo, pr);
    }

    /** 上下文出口：LLM 将看到什么（hunk + 改动方法符号）——审查前的信噪比核对点。 */
    @GetMapping("/{repo}/{pr}/context")
    public PrContext context(@PathVariable String repo, @PathVariable int pr) {   // ★ 本步新增
        Diff diff = gitApi.getDiff(repo, pr);
        List<String> hunks = diff.changedFiles().stream().map(Diff.ChangedFile::diffHunk).toList();
        return new PrContext(repo, pr, diff, symbolGraph.extractChangedMethods(hunks));
    }
}
```

**✅ 立即验证**（重启应用 → 重注册 fixture → 查上下文）：

```bash
# 应用重启后内存 fixture 清零，先重跑步骤 1 的 drill/pr 注册（预期输出不变：{"registered":101,"files":1}）

curl -s http://localhost:8081/demo12/review/core/101/context
# 预期输出（hunk 里唯一的新增方法签名是 hash(String)——extractChangedMethods 心算可核）：
# {"repo":"core","prNumber":101,"changedFiles":[...],"changedMethods":["hash"]}
```

#### 失败排查

`changedMethods` 为空 → hunk 增行必须是 `+` 开头且以 `{` 收尾的单行签名（fixture 的 `+public String hash(String raw) throws Exception {` 满足；多行签名是生产态 AST 能力）；符号重复 → `distinct()` 漏写。

---

### 步骤 3：L1 静态层硬门禁（SemgrepRunner 演练替身）

**为什么**：①`StaticFinding`/`SemgrepRunner`/`StaticAnalysisService` 是干什么的？——L1 是**确定性规则硬门禁**：零 LLM、由规则判定（红线：禁止 LLM suppression 真阳性）；`StaticFinding` 是规则发现载体；`SemgrepRunner` 学习态是**规则匹配演练替身**（三条高频规则：弱哈希/硬编码凭证/调试输出——对 hunk 增行做字面匹配，结果可心算），生产态换 semgrep CLI `--json` 解析（签名不变）；`StaticAnalysisService` 是 L1 编排主类（现只透传，硬门禁判定的收敛点）。②为什么此刻需要？——两级流水线的分工纪律要求确定性检查**先于** LLM：L1 命中不进 L2（真阳性由规则判定），L1 通过才走语义审查。③为什么这么写？——替身的**规则即数据**（record `Rule` 列表而非 if-else 散落）——生产态换 semgrep 规则集时只换规则来源；`SemgrepRunner` 是无固定后缀的引擎角色类，落域目录平铺（00 树行），`StaticAnalysisService` 落 `service/`。

`demo/demo12/devops/review/StaticFinding.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review;

/** 静态层确定性发现——由规则判定，非 LLM 判定（红线：禁止 LLM suppression 真阳性）。 */
public record StaticFinding(
        String ruleId,
        String severity,    // ERROR / WARNING / INFO
        String file,
        int line,
        String message) {}
```

`demo/demo12/devops/review/SemgrepRunner.java`（绿地类整类登场；SAST 演练替身，生产态=semgrep CLI，§6）：

```java
package demo.demo12.devops.review;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** SAST 静态扫描（学习态规则匹配替身；生产态 = semgrep --config=auto --json 解析 results[]，签名即替换缝）。 */
@Component
public class SemgrepRunner {

    private static final Logger log = LoggerFactory.getLogger(SemgrepRunner.class);

    // 规则即数据：字面匹配 hunk 增行（生产态换成 semgrep 规则集来源，判定链不变）
    private record Rule(String id, String severity, Pattern pattern, String message) {}

    private final List<Rule> rules = List.of(
            new Rule("R-WEAK-HASH", "ERROR",
                    Pattern.compile("MessageDigest\\.getInstance\\(\"(MD5|SHA-1)\"\\)"), "弱哈希算法（CWE-327）"),
            new Rule("R-HARDCRED", "ERROR",
                    Pattern.compile("(password|secret|token)\\s*=\\s*\"[^\"]+\""), "硬编码凭证（CWE-798）"),
            new Rule("R-DEBUG-OUT", "WARNING",
                    Pattern.compile("System\\.out\\.println"), "调试输出残留（CWE-489）"));

    /** 扫描 PR 全部 hunk 的增行，产出确定性发现（零 LLM）。 */
    public List<StaticFinding> run(PrContext ctx) {
        List<StaticFinding> findings = new ArrayList<>();
        for (Diff.ChangedFile f : ctx.diff().changedFiles()) {
            String[] lines = f.diffHunk().split("\n");
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].startsWith("+")) {
                    continue;   // 只审新增行：存量问题不在本次 PR 责任范围
                }
                for (Rule rule : rules) {
                    if (rule.pattern().matcher(lines[i]).find()) {
                        findings.add(new StaticFinding(rule.id(), rule.severity(),
                                f.path(), i + 1, rule.message()));
                        log.info("SEM|finding rule={} file={} line={}", rule.id(), f.path(), i + 1);
                    }
                }
            }
        }
        return findings;
    }
}
```

`demo/demo12/devops/review/service/StaticAnalysisService.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review.service;

import demo.demo12.devops.review.PrContext;
import demo.demo12.devops.review.SemgrepRunner;
import demo.demo12.devops.review.StaticFinding;

import org.springframework.stereotype.Service;

import java.util.List;

/** L1 静态层编排：确定性硬门禁，零 LLM（ADR-706）。 */
@Service
public class StaticAnalysisService {

    private final SemgrepRunner semgrep;

    public StaticAnalysisService(SemgrepRunner semgrep) {
        this.semgrep = semgrep;
    }

    /** L1 硬门禁：命中进入"真阳性确认"队列（由规则判定，不喂 LLM）。 */
    public List<StaticFinding> runL1(PrContext ctx) {
        return semgrep.run(ctx);
    }
}
```

`demo/demo12/devops/review/controller/ReviewController.java` **整类替换为**（既有类增量：+StaticAnalysisService 注入 + static 出口；改动点逐处 ★）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.index.SymbolGraph;
import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;
import demo.demo12.devops.review.PrContext;
import demo.demo12.devops.review.StaticFinding;
import demo.demo12.devops.review.service.StaticAnalysisService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/review")
public class ReviewController {

    private final LocalGitApi gitApi;
    private final SymbolGraph symbolGraph;
    private final StaticAnalysisService staticService;   // ★ 本步新增：L1 静态层编排

    // ★ 本步修改：构造器追加 staticService 参数（原为 gitApi + symbolGraph 两参）
    public ReviewController(LocalGitApi gitApi, SymbolGraph symbolGraph,
                            StaticAnalysisService staticService) {
        this.gitApi = gitApi;
        this.symbolGraph = symbolGraph;
        this.staticService = staticService;
    }

    /** 演练注册：把 PR diff fixture 喂进 LocalGitApi（生产态无此端点）。 */
    public record PrFixture(int pr, List<Diff.ChangedFile> changedFiles) {}

    @PostMapping("/drill/pr")
    public Map<String, Integer> register(@RequestBody PrFixture fixture) {
        gitApi.registerFixture(fixture.pr(), new Diff(fixture.changedFiles()));
        return Map.of("registered", fixture.pr(), "files", fixture.changedFiles().size());
    }

    /** diff 查询出口：注册的 PR 审了什么，先看得见。 */
    @GetMapping("/{repo}/{pr}/diff")
    public Diff diff(@PathVariable String repo, @PathVariable int pr) {
        return gitApi.getDiff(repo, pr);
    }

    /** 上下文出口：LLM 将看到什么（hunk + 改动方法符号）——审查前的信噪比核对点。 */
    @GetMapping("/{repo}/{pr}/context")
    public PrContext context(@PathVariable String repo, @PathVariable int pr) {
        Diff diff = gitApi.getDiff(repo, pr);
        List<String> hunks = diff.changedFiles().stream().map(Diff.ChangedFile::diffHunk).toList();
        return new PrContext(repo, pr, diff, symbolGraph.extractChangedMethods(hunks));
    }

    /** L1 出口：确定性规则命中（零 LLM）——真阳性确认队列的查询口。 */
    @GetMapping("/{repo}/{pr}/static")   // ★ 本步新增
    public List<StaticFinding> staticScan(@PathVariable String repo, @PathVariable int pr) {
        return staticService.runL1(context(repo, pr));
    }
}
```

**✅ 立即验证**（重启应用 → 重注册 fixture → L1 扫描）：

```bash
# 应用重启后先重跑 drill/pr 注册（fixture 内存态）

curl -s http://localhost:8081/demo12/review/core/101/static
# 预期输出（fixture 增行埋了 MD5 与 System.out 两个模式——R-WEAK-HASH 在 diff 第 3 行、R-DEBUG-OUT 在第 4 行，行号心算可核）：
# [{"ruleId":"R-WEAK-HASH","severity":"ERROR","file":"src/ChangeMe.java","line":3,"message":"弱哈希算法（CWE-327）"},
#  {"ruleId":"R-DEBUG-OUT","severity":"WARNING","file":"src/ChangeMe.java","line":4,"message":"调试输出残留（CWE-489）"}]

# 应用日志 grep（结构化出口）：
# SEM|finding rule=R-WEAK-HASH file=src/ChangeMe.java line=3
# SEM|finding rule=R-DEBUG-OUT file=src/ChangeMe.java line=4
```

#### 失败排查

findings 为空 → 检查只审 `+` 开头增行的过滤（fixture 的命中行都在增行上）；`line` 与心算不符 → 行号是 hunk 内序号（`i+1`），不是源文件行号——生产态 semgrep 才给真实行号（§6）。

---

### 步骤 4：L2 LLM 语义审查（hunk 级建议评论）

**为什么**：①`ReviewComment`/`ReviewAgent` 是干什么的？——L2 对**通过 L1 的 PR**做语义审查：`ReviewComment` 是 hunk 级建议（file+line 定位、建议态不 auto-merge、带 confidence 供采纳排序）；`ReviewAgent` 拼上下文（`PrContext.toPrompt` + 误报负样例）调 LLM，`entity(ParameterizedTypeReference)` 反序列化评论数组（泛型容器真实 API）。②为什么此刻需要？——L1 管不了语义问题（架构/可维护性），两级分工在此合流。③为什么这么写？——**L1 命中不阻断 L2 但进不同队列**（`ReviewResult` 分开承载 staticFindings 与 comments——混合框架的分工纪律是"分流"不是"过滤"，红线禁止 LLM 碰 L1 结果）；提示词字段名与 record **camelCase 逐字对齐**（snake_case 是 entity 反序列化全 null 的头号反模式）；LLM 调用在 `boundedElastic`（WebFlux 铁律）。

`demo/demo12/devops/review/ReviewComment.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review;

/** hunk 级审查评论（建议态，不 auto-merge）。id 由 ReviewAgent 生成，用于采纳/驳回回流。 */
public record ReviewComment(
        String id,
        String file,
        int line,
        String severity,     // critical / major / minor
        String category,     // 架构 / 安全 / 性能 / 可维护性 / 正确性
        String message,
        double confidence) {}
```

`demo/demo12/devops/review/FalsePositiveLibrary.java`（绿地类整类登场；本步先建类与查询侧，写入侧在步骤 5 接线）：

```java
package demo.demo12.devops.review;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** 误报学习库：人工驳回的评论回流为 few-shot 负面样例，后续 Prompt 抑制同类误报（写入侧在步骤 5 接线）。 */
@Component
public class FalsePositiveLibrary {

    private final List<NegativeExample> negatives = new CopyOnWriteArrayList<>();

    void record(String commentId, String reason) {   // 步骤 5 由 ReviewFeedbackService 调用
        negatives.add(new NegativeExample(commentId, reason));
    }

    /** 最近至多 5 条负样例，作为 few-shot 注入。 */
    public String negativeExamples() {
        if (negatives.isEmpty()) {
            return "（暂无）";
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int i = negatives.size() - 1; i >= 0 && shown < 5; i--, shown++) {
            sb.append("- 被驳回: ").append(negatives.get(i).reason()).append("\n");
        }
        return sb.toString();
    }

    public record NegativeExample(String commentId, String reason) {}
}
```

`demo/demo12/devops/review/ReviewAgent.java`（绿地类整类登场；ChatClient 复用 01 篇 RagConfig 平台单例——index 地基纪律线）：

```java
package demo.demo12.devops.review;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class ReviewAgent {

    private static final Logger log = LoggerFactory.getLogger(ReviewAgent.class);

    private final ChatClient chatClient;
    private final FalsePositiveLibrary fpLibrary;
    private final AtomicInteger seq = new AtomicInteger();

    public ReviewAgent(ChatClient chatClient, FalsePositiveLibrary fpLibrary) {
        this.chatClient = chatClient;
        this.fpLibrary = fpLibrary;
    }

    /** L2 语义审查：hunk 级评论数组（泛型容器用 ParameterizedTypeReference——真实 API）。 */
    public List<ReviewComment> semanticReview(PrContext ctx) {
        String negatives = fpLibrary.negativeExamples();
        log.info("REVIEW|agent pr={} negatives={}", ctx.prNumber(),
                negatives.equals("（暂无）") ? 0 : negatives.lines().count());
        List<ReviewComment> comments = chatClient.prompt()
                .system(systemPrompt())
                .user(ctx.toPrompt() + "\n\n负面样例（避免重蹈覆辙）：\n" + negatives)
                .call()
                .entity(new ParameterizedTypeReference<List<ReviewComment>>() {});
        return comments.stream()
                .map(c -> new ReviewComment("c-" + seq.incrementAndGet(),
                        c.file(), c.line(), c.severity(), c.category(), c.message(), c.confidence()))
                .toList();
    }

    private String systemPrompt() {
        return """
                你是资深代码审查工程师。审查给定 PR 的改动，输出 hunk 级评论数组。
                字段: file, line, severity(critical/major/minor), category(架构/安全/性能/可维护性/正确性), message, confidence(0-1)。
                规则：
                - 只评论有依据的问题，宁可少报不误报（误报率是生死线）
                - 输出"建议"态，不擅自修改代码
                - 安全类问题必须基于静态层结果交叉确认（L1 命中由规则判定，你不改写其结论）
                """;
    }
}
```

`demo/demo12/devops/review/controller/ReviewController.java` **整类替换为**（既有类增量：+ReviewAgent 注入 + review 主链端点；改动点逐处 ★）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.index.SymbolGraph;
import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;
import demo.demo12.devops.review.PrContext;
import demo.demo12.devops.review.ReviewAgent;
import demo.demo12.devops.review.ReviewComment;
import demo.demo12.devops.review.StaticFinding;
import demo.demo12.devops.review.service.StaticAnalysisService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/review")
public class ReviewController {

    private final LocalGitApi gitApi;
    private final SymbolGraph symbolGraph;
    private final StaticAnalysisService staticService;
    private final ReviewAgent reviewAgent;   // ★ 本步新增：L2 语义审查 Agent

    // ★ 本步修改：构造器追加 reviewAgent 参数（原为三参）
    public ReviewController(LocalGitApi gitApi, SymbolGraph symbolGraph,
                            StaticAnalysisService staticService, ReviewAgent reviewAgent) {
        this.gitApi = gitApi;
        this.symbolGraph = symbolGraph;
        this.staticService = staticService;
        this.reviewAgent = reviewAgent;
    }

    /** 演练注册：把 PR diff fixture 喂进 LocalGitApi（生产态无此端点）。 */
    public record PrFixture(int pr, List<Diff.ChangedFile> changedFiles) {}

    @PostMapping("/drill/pr")
    public Map<String, Integer> register(@RequestBody PrFixture fixture) {
        gitApi.registerFixture(fixture.pr(), new Diff(fixture.changedFiles()));
        return Map.of("registered", fixture.pr(), "files", fixture.changedFiles().size());
    }

    /** diff 查询出口：注册的 PR 审了什么，先看得见。 */
    @GetMapping("/{repo}/{pr}/diff")
    public Diff diff(@PathVariable String repo, @PathVariable int pr) {
        return gitApi.getDiff(repo, pr);
    }

    /** 上下文出口：LLM 将看到什么（hunk + 改动方法符号）——审查前的信噪比核对点。 */
    @GetMapping("/{repo}/{pr}/context")
    public PrContext context(@PathVariable String repo, @PathVariable int pr) {
        Diff diff = gitApi.getDiff(repo, pr);
        List<String> hunks = diff.changedFiles().stream().map(Diff.ChangedFile::diffHunk).toList();
        return new PrContext(repo, pr, diff, symbolGraph.extractChangedMethods(hunks));
    }

    /** L1 出口：确定性规则命中（零 LLM）——真阳性确认队列的查询口。 */
    @GetMapping("/{repo}/{pr}/static")
    public List<StaticFinding> staticScan(@PathVariable String repo, @PathVariable int pr) {
        return staticService.runL1(context(repo, pr));
    }

    /** 审查主链：L1 确定性扫描 + L2 语义审查分流承载（红线：L1 结果不经 LLM 改写）。 */
    public record ReviewResult(List<StaticFinding> staticFindings, List<ReviewComment> comments) {}

    @PostMapping("/{repo}/{pr}")   // ★ 本步新增：审查主链
    public Mono<ReviewResult> review(@PathVariable String repo, @PathVariable int pr) {
        // git fixture/正则扫描/LLM 调用都可能慢——整段进 boundedElastic，EventLoop 不 block（WebFlux 铁律）
        return Mono.fromCallable(() -> {
            PrContext ctx = context(repo, pr);
            List<StaticFinding> l1 = staticService.runL1(ctx);
            List<ReviewComment> l2 = reviewAgent.semanticReview(ctx);
            return new ReviewResult(l1, l2);
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

**✅ 立即验证**（重启应用 → 重注册 fixture → 审查主链）：

```bash
# 应用重启后先重跑 drill/pr 注册

curl -s -X POST http://localhost:8081/demo12/review/core/101
# 预期输出（answer 措辞因模型而异；判据 = staticFindings 含 R-WEAK-HASH 且 comments 每条有 file+line）：
# {"staticFindings":[{"ruleId":"R-WEAK-HASH","severity":"ERROR","file":"src/ChangeMe.java","line":3,"message":"弱哈希算法（CWE-327）"},{"ruleId":"R-DEBUG-OUT","severity":"WARNING","file":"src/ChangeMe.java","line":4,"message":"调试输出残留（CWE-489）"}],
#  "comments":[{"id":"c-1","file":"src/ChangeMe.java","line":2,"severity":"major","category":"正确性","message":"System.out.println 返回 null，链式 .toString() 必然 NPE","confidence":0.9}]}

# 应用日志 grep：
# REVIEW|agent pr=101 negatives=0
```

#### 失败排查

comments 全 null 字段 → 提示词字段名与 `ReviewComment` 去 id 后的 camelCase 逐字核对（snake_case 是 entity 全 null 头号反模式）；`DEEPSEEK_API_KEY` 未 export → 500 且日志有 401（拒绝/隔离类判据可用步骤 1-3 出口零 LLM 验证）。

---

### 步骤 5：误报学习库闭环（驳回回流负样例）

**为什么**：①`ReviewFeedbackService` 是干什么的？——把"人对评论的裁决"（采纳/驳回）变成结构化回流：驳回必填原因 → `FalsePositiveLibrary` 记负样例 → 下次审查 Prompt 自动注入（`negativeExamples` 最近 5 条）→ 同类误报被抑制。②为什么此刻需要？——误报率是审查 Agent 的生死线（验收 1），而误报治理的唯一可持续机制是**驳回回流的学习闭环**（ADR-708），评论 id（步骤 4 生成）是回流的键。③为什么这么写？——`record` 语义收在 `FalsePositiveLibrary.record`（包级私有，唯一写入点，feedback service 只做参数校验与转接）——写入权限收敛才能保证"驳回必有原因"不变式；库是内存 `CopyOnWriteArrayList`（生产态换 PG 表+按类目聚合，§6），**负样例注入的可见性**走 `REVIEW|agent negatives=N` 日志行（步骤 4 已埋）——回流的"下次生效"可 curl 验证而非口头承诺。

`demo/demo12/devops/review/service/ReviewFeedbackService.java`（绿地类整类登场）：

```java
package demo.demo12.devops.review.service;

import demo.demo12.devops.review.FalsePositiveLibrary;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 误报反馈闭环：采纳/驳回落库；驳回必带原因回流负样例（ADR-708）。 */
@Service
public class ReviewFeedbackService {

    private static final Logger log = LoggerFactory.getLogger(ReviewFeedbackService.class);

    private final FalsePositiveLibrary fpLibrary;

    public ReviewFeedbackService(FalsePositiveLibrary fpLibrary) {
        this.fpLibrary = fpLibrary;
    }

    /** 每条评论按 comment_id 记录裁决；驳回回流负样例（dismissed 必填原因）。 */
    public void recordFeedback(String commentId, boolean accepted, String reason) {
        if (commentId == null || commentId.isBlank()) {
            throw new IllegalArgumentException("commentId 必填");
        }
        if (!accepted) {
            String cause = reason == null || reason.isBlank() ? "未提供原因" : reason;
            fpLibrary.record(commentId, cause);
        }
        log.info("REVIEW|feedback commentId={} accepted={}", commentId, accepted);
    }
}
```

`demo/demo12/devops/review/controller/ReviewController.java` **整类替换为**（既有类增量：+ReviewFeedbackService 注入 + feedback 端点；改动点逐处 ★）：

```java
package demo.demo12.devops.review.controller;

import demo.demo12.devops.index.SymbolGraph;
import demo.demo12.devops.review.Diff;
import demo.demo12.devops.review.LocalGitApi;
import demo.demo12.devops.review.PrContext;
import demo.demo12.devops.review.ReviewAgent;
import demo.demo12.devops.review.ReviewComment;
import demo.demo12.devops.review.StaticFinding;
import demo.demo12.devops.review.service.ReviewFeedbackService;
import demo.demo12.devops.review.service.StaticAnalysisService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/review")
public class ReviewController {

    private final LocalGitApi gitApi;
    private final SymbolGraph symbolGraph;
    private final StaticAnalysisService staticService;
    private final ReviewAgent reviewAgent;
    private final ReviewFeedbackService feedbackService;   // ★ 本步新增：误报反馈闭环

    // ★ 本步修改：构造器追加 feedbackService 参数（原为四参）
    public ReviewController(LocalGitApi gitApi, SymbolGraph symbolGraph,
                            StaticAnalysisService staticService, ReviewAgent reviewAgent,
                            ReviewFeedbackService feedbackService) {
        this.gitApi = gitApi;
        this.symbolGraph = symbolGraph;
        this.staticService = staticService;
        this.reviewAgent = reviewAgent;
        this.feedbackService = feedbackService;
    }

    /** 演练注册：把 PR diff fixture 喂进 LocalGitApi（生产态无此端点）。 */
    public record PrFixture(int pr, List<Diff.ChangedFile> changedFiles) {}

    @PostMapping("/drill/pr")
    public Map<String, Integer> register(@RequestBody PrFixture fixture) {
        gitApi.registerFixture(fixture.pr(), new Diff(fixture.changedFiles()));
        return Map.of("registered", fixture.pr(), "files", fixture.changedFiles().size());
    }

    /** diff 查询出口：注册的 PR 审了什么，先看得见。 */
    @GetMapping("/{repo}/{pr}/diff")
    public Diff diff(@PathVariable String repo, @PathVariable int pr) {
        return gitApi.getDiff(repo, pr);
    }

    /** 上下文出口：LLM 将看到什么（hunk + 改动方法符号）——审查前的信噪比核对点。 */
    @GetMapping("/{repo}/{pr}/context")
    public PrContext context(@PathVariable String repo, @PathVariable int pr) {
        Diff diff = gitApi.getDiff(repo, pr);
        List<String> hunks = diff.changedFiles().stream().map(Diff.ChangedFile::diffHunk).toList();
        return new PrContext(repo, pr, diff, symbolGraph.extractChangedMethods(hunks));
    }

    /** L1 出口：确定性规则命中（零 LLM）——真阳性确认队列的查询口。 */
    @GetMapping("/{repo}/{pr}/static")
    public List<StaticFinding> staticScan(@PathVariable String repo, @PathVariable int pr) {
        return staticService.runL1(context(repo, pr));
    }

    /** 审查主链：L1 确定性扫描 + L2 语义审查分流承载（红线：L1 结果不经 LLM 改写）。 */
    public record ReviewResult(List<StaticFinding> staticFindings, List<ReviewComment> comments) {}

    @PostMapping("/{repo}/{pr}")
    public Mono<ReviewResult> review(@PathVariable String repo, @PathVariable int pr) {
        // git fixture/正则扫描/LLM 调用都可能慢——整段进 boundedElastic，EventLoop 不 block（WebFlux 铁律）
        return Mono.fromCallable(() -> {
            PrContext ctx = context(repo, pr);
            List<StaticFinding> l1 = staticService.runL1(ctx);
            List<ReviewComment> l2 = reviewAgent.semanticReview(ctx);
            return new ReviewResult(l1, l2);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 反馈回流：采纳/驳回落库（驳回必填原因 → 负样例注入下次审查）。 */
    public record FeedbackRequest(String commentId, boolean accepted, String reason) {}

    @PostMapping("/feedback")   // ★ 本步新增
    public Map<String, String> feedback(@RequestBody FeedbackRequest req) {
        feedbackService.recordFeedback(req.commentId(), req.accepted(), req.reason());
        return Map.of("recorded", req.commentId());
    }
}
```

**✅ 立即验证**（重启应用 → 重注册 → 全链闭环四连）：

```bash
# ① 重注册 fixture（内存态，重启后清零）
curl -s -X POST http://localhost:8081/demo12/review/drill/pr \
  -H "Content-Type: application/json" \
  -d '{"pr":101,"changedFiles":[{"path":"src/ChangeMe.java","diffHunk":"+import java.security.MessageDigest;\n+public String hash(String raw) throws Exception {\n+    MessageDigest md = MessageDigest.getInstance(\"MD5\");\n+    return System.out.println(md.digest(raw.getBytes())).toString();\n+}"}]}'

# ② 审查主链，取一条 comment 的 id
curl -s -X POST http://localhost:8081/demo12/review/core/101
# 预期：staticFindings 含 R-WEAK-HASH；comments[0].id 形如 "c-1"（下条命令用它）

# ③ 驳回回流（accepted=false + 原因必填）
curl -s -X POST http://localhost:8081/demo12/review/feedback \
  -H "Content-Type: application/json" \
  -d '{"commentId":"c-1","accepted":false,"reason":"该模式是既有约定回调，非误用"}'
# 预期输出：
# {"recorded":"c-1"}
# 应用日志：REVIEW|feedback commentId=c-1 accepted=false

# ④ 重跑审查 → 负样例注入（回流"下次生效"的接口证明）
curl -s -X POST http://localhost:8081/demo12/review/core/101 > /dev/null
# 应用日志 grep（negatives 从 0 变 1——负样例已进 Prompt）：
# REVIEW|agent pr=101 negatives=1
```

#### 失败排查

③ 400 → commentId 为空或 `accepted` 缺失（boolean 字段必须显式传）；④ 仍 negatives=0 → `FalsePositiveLibrary.record` 的可见性被改成 private（须包级私有供 feedback service 调用）；驳回没带原因 → 库里记"未提供原因"（不变式：驳回必有原因，只是允许占位）。

---

### 步骤 6：验收矩阵与全篇回归（接口化收口）

**为什么**：验收不写"感觉能跑"，每项锚定一个可重复执行的出口。重启应用（重注册 fixture），下面的命令序列就是 v2 全部验收项的接口证明：

| # | 验收项 | 标准（学习态判据） | 验证出口 |
|---|--------|-------------------|---------|
| 1 | L1 确定性硬门禁 | `staticFindings` 含 R-WEAK-HASH/R-DEBUG-OUT，行号心算可核；全程无 LLM 调用 | 步骤 3 curl + `SEM\|` 日志 |
| 2 | hunk 级定位 | comments 每条有 file + line（非 file 级泛泛） | 步骤 4 curl |
| 3 | 建议态 | 无 auto-merge 动作；评论纯建议 | 步骤 4/5 curl（接口面无合并端点） |
| 4 | 真阳性不丢 | L1 结果与 L2 评论分流承载（`ReviewResult` 两字段），LLM 不改写 L1 | 步骤 4 curl 字段结构 |
| 5 | 学习闭环 | 驳回（必填原因）→ `REVIEW\|feedback` 日志 → 重跑审查 `REVIEW\|agent negatives=1` | 步骤 5 四连 |
| 6 | 上下文纪律 | 只喂改动 hunk + 方法符号（`changedMethods`），未整仓投喂 | 步骤 2 context curl |

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `grep -rn "com.rd.devops\|DevOpsPlatformApplication\|/api/v1" demo/` 零命中（旧包名/旧启动类/旧路由清零）
- [ ] `grep -rn "@Test\|junit\|Mockito" demo/` 零命中（验证只走 curl / grep 日志 / actuator 三出口）
- [ ] `grep -rn "GitApi interface\|implements GitApi" demo/` 零命中（interface+impl 消解裁定落地：只有单一 `LocalGitApi` 类）
- [ ] `grep -rn "ThreadLocal" demo/` 零命中；LLM 调用与扫描都在 `boundedElastic`（ReviewController `subscribeOn`）
- [ ] review 域 import `demo.demo12.devops.index` 仅 `SymbolGraph`（地基复用纪律线）；index 域零 import review（依赖方向单向）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾、编排类以 `Service` 结尾；端点带 `/demo12` 前缀
- [ ] 代码零手写 JSON 字符串（载荷全 record 序列化；curl 命令里的 JSON 不受限）

**全篇回归**（改动任何类后重跑）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 重启 + drill/pr 注册 + 步骤 1-5 五条 curl 重放 | diff/context/static/review/feedback 判据全部保持 |
| 2 | 注册一个"干净 hunk"（无命中模式）的 PR | static 返回 `[]`；review 仍走通（L1 通过 → L2 审查） |
| 3 | 驳回两条不同原因的评论后重跑 | `negatives=2` 且负样例文本含两条原因（`negativeExamples` 最近 5 条窗口） |

#### 失败排查

回归 2 static 非空 → 替身规则的字面模式被放宽（规则即数据，`rules` 列表逐条核对）；回归 3 顺序颠倒 → `negativeExamples` 取**最近** 5 条（倒序遍历），驳回顺序不影响数量只影响排序。

---

## 4. 验收标准（量化）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 误报率 | LLM 审查误报率 < 5%（人工回标统计） |
| 2 | 真阳性不丢 | SAST 真阳性 100% 保留（LLM 不 suppression） |
| 3 | hunk 级 | 评论 100% 定位到 hunk（非 file 级泛泛） |
| 4 | 建议态 | 无 auto-merge；评论是建议非决策 |
| 5 | 学习闭环 | 驳回评论 100% 回流负样例 |

### 4.1 本节核对（验收口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 验收项可度量 | 五项均含数值或可判定标准，非空话 |
| 2 | 每项有代码落点 | 误报率→步骤 4 ReviewAgent 系统提示；真阳性保留→步骤 3 静态层；hunk→ReviewComment(file/line)；建议态→无合并端点；学习闭环→步骤 5 回流四连 |

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-702（00 预录主决策） | 审查两级流水线：静态层硬门禁 + LLM 语义层 | SAST+LLM 混合 F1 0.91-0.95 vs 纯 LLM 0.61-0.68；LLM 输出锁"建议"态 |
| ADR-706 | L1 规则即数据（规则列表驱动扫描） | 规则来源可替换（学习态字面规则 → 生产态 semgrep 规则集），判定链不变 |
| ADR-707 | 禁止 LLM 自动 suppression 真阳性 | LLM 过滤 SAST 误报会误杀真漏洞（CWE-327 漏 77%） |
| ADR-708 | hunk 级评论 + 误报学习库 | hunk 级采纳率高 5 倍；驳回回流压误报 |

### 5.1 本节核对（ADR 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 每条 ADR 有代码落点 | 702→步骤 3/4 两段流水线；706→SemgrepRunner 规则列表；707→步骤 3/4 分流承载；708→步骤 4 hunk 级 + 步骤 5 误报库 |
| 2 | 与 13-ADR 总账衔接 | ADR-702 为 00 预录、706-708 在 [13-ADR架构决策记录] timeline v2 行存在，编号与 00 预录 705 衔接 |

## 6. 生产态升级（学习态不落地，替换缝 = 方法签名）

| 学习态形态 | 生产态形态 | 替换缝 / 依赖 |
|-----------|-----------|--------------|
| `LocalGitApi` 内存 fixture 注册表 | **GitLab/GitHub API**（merge-base + compare diff）或本地 git CLI（`git -C … diff --unified=5`，ProcessBuilder 有界等待）；`registerFixture`/`drill/pr` 演练端点随生产态删除 | 替换缝 = `getDiff(repo, prNumber)` 签名不变；平台 token 走 `${GITLAB_TOKEN}` 环境变量 |
| `SemgrepRunner` 三条字面规则替身 | **semgrep CLI**（`semgrep --config=auto --json <files>`，安装 `pip install semgrep` 或 `brew install semgrep`）解析 `results[].check_id/extra.severity/path/start.line/extra.message` | 「本地未下载未实证，引入后编译期验证」；替换缝 = `run(PrContext)` 签名不变；hunk 内行号换源文件真实行号 |
| `SymbolGraph` 签名正则扫 hunk | **JavaParser AST 调用图**（`CompilationUnit.findAll(MethodDeclaration)` + 调用边），改动方法提取精确到重载 | 「需在 pom.xml 添加依赖」`com.github.javaparser:javaparser-core`（版本以中央仓库最新稳定为准，本地未下载未实证）；替换缝 = `extractChangedMethods` 入参改 `Map<String, String> pathToContent`（index 仍不 import review） |
| `FalsePositiveLibrary` 内存 List | **PG 误报表**（comment_id/类目/原因/时间，按类目聚合 few-shot 窗口） | 「需在 pom.xml 添加依赖」`spring-boot-starter-jdbc` + `org.postgresql:postgresql`；替换缝 = `record/negativeExamples` 两方法 |
| 误报率口径：样例 PR 人工回标 | **100 条人工回标滚动统计，误报率 < 5% 门禁**（不达标触发负样例专项治理） | 质量是数据工程问题，学习态不承载规模口径 |

> 生产态四块共用同一批**签名纪律**（getDiff/run/extractChangedMethods/record 方法签名学习态就打全）——"外部接入点替换、判定链不动"的兑现点。

---

## 7. 总结

v2 用完整可手写代码立住了两级审查流水线：`LocalGitApi` 内存 fixture 承载 PR 接入（interface+impl 消解裁定落地）、`SymbolGraph`（index 地基增量，纯 String 入参守住依赖方向）提取改动方法、`SemgrepRunner` 规则替身做 L1 确定性硬门禁（零 LLM、禁 suppression 真阳性）、`ReviewAgent` 用 `entity(ParameterizedTypeReference)` 输出 hunk 级建议评论、`ReviewFeedbackService` + `FalsePositiveLibrary` 把人工驳回回流为负样例压误报。**所有 Spring AI API 均按 [附录 05-SpringAI2-API基准] 书写**（`ParameterizedTypeReference` 泛型容器、`boundedElastic` 桥接）。

> 本节核对（一句话）：总结中六个组件（LocalGitApi、SymbolGraph、SemgrepRunner、ReviewAgent、FalsePositiveLibrary、entity 泛型容器）分别对应步骤 1、2、3、4、5 与步骤 4 的 API 用法，与正文一致即 PASS。
