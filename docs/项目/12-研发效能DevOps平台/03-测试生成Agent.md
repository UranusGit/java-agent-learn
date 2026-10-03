# 项目 12：研发效能 DevOps 平台 — 03-测试生成 Agent

> **定位**：把"核心模块行覆盖率 < 40%"变成"LLM 生成测试 + 五重确定性过滤管线 + 变异测试闸门 + draft PR 人工批准"。Meta TestGen 范式的 Java 落地。**本篇代码完整可手写**，全部落在 `demo.demo12.devops.{testgen,index}`（02 篇终态 = 本篇读者落盘基线：代码索引/问答/两级审查已就位；index 是 00 树背书的公共地基，`CodeIndexService` 由本篇定义、05 篇增量——00 树注登记的双定义归一裁定在本篇兑现）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，绿地类整类登场块与整类替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——索引查询服务（步骤 1）、LLM 生成（步骤 2）、编译/执行/flakiness（步骤 3）、覆盖率/变异（步骤 4）、五重管线与 draft PR（步骤 5）互不提前。
>
> **读者画像**：已完成 [02-代码审查Agent](02-代码审查Agent.md)。
>
> 「遇到阻塞？→ [教程 08-架构师进阶/03-自我反思与Agent评估 §质量闸门]、[教程 00-基础与核心/04-记忆与会话管理]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | 单测生成 Agent；五重过滤（编译→执行→flakiness→覆盖率→变异）；变异测试闸门；draft PR 人工批准（HITL） |
| **影响了哪些模块** | 新增 `testgen/` 语义域（TestGenAgent/CompilerService/TestRunnerService/FlakinessChecker/CoverageService/MutationGate/FilterPipeline/DraftPrService + 两 record + controller）；index 域增量 `CodeIndexService`（03 定义 → 05 增量，地基复用纪律线）；01/02 篇既有类零改动 |
| **架构如何演进** | 生成管线：`TestGenController → TestGenAgent(LLM) → FilterPipeline(五重确定性过滤) → DraftPrService(人工批准)` |
| **上一版痛点是什么** | 行覆盖率 < 40%，无回归保护；行覆盖率可被刷分；生成测试不可信（编译过 ≠ 抓得到 bug） |

### 1.1 本节核对（四问口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 四问齐全且痛点承接 | 痛点（覆盖率 < 40%、生成测试不可信）与 [02] 末尾演进方向一致 |
| 2 | 架构链可落地 | 五环节在步骤 1-5 各有出口（索引查询→生成→过滤→闸门→draft），不悬空 |
| 3 | 复用关系明确 | `CodeIndexService` 复用 index 地基（FtsStore 零改动只读），与 01 篇 §1.2 公共地基纪律线一致 |

## 2. 测试生成管线（先看懂再动手）

> **为什么变异测试**（[调研 研发效能 2026 §测试生成]）：LLM 生成测试 92% 可编译但只杀死 58-62% 注入变异（人类 78%）——**行覆盖率是"可被 AI 刷分"的指标**，变异测试（PIT/Stryker）升格为质量闸门。

```mermaid
flowchart LR
    CLASS["目标类上下文<br/>源码+真实调用方+历史bug"] --> GEN["LLM 生成测试<br/>（provenance tag）"]
    GEN --> F1{"过滤1: 编译<br/>javax.tools 真编译"}
    F1 --> F2{"过滤2: 执行<br/>反射真跑断言"}
    F2 --> F3{"过滤3: flakiness<br/>连跑5次"}
    F3 --> F4{"过滤4: 覆盖率<br/>≥50%"}
    F4 --> F5{"过滤5: 变异<br/>killRate ≥ 分域阈值"}
    F5 -->|达标| PR["draft PR<br/>人工批准（HITL）"]
    F1 & F2 & F3 & F4 & F5 -->|任一失败| DROP["丢弃（含原因）"]
    style F5 fill:#ffebee
    style PR fill:#fff9c4
```

**学习态等价（00 篇 §3.1 映射表兑现，本篇零新依赖）**：学习态测试产物是**自包含无框架断言类**（`public static void check()` + 手写断言）——JUnit/Surefire/PIT/JaCoCo 是生产态能力：编译过滤用 JDK 内置 `javax.tools.JavaCompiler` **真编译**、执行过滤用**反射真跑**断言方法（不是模拟"通过"），覆盖率/变异两道闸门的**解析计算逻辑与生产态逐字相同**（数据经演练端点注入）；draft PR 用**内存台账 + 人工批准端点**承载 HITL（GitLab API 是生产态替换缝）。**"生成测试代码"是业务产物不是文档验证手段**——平台验证铁律禁 JUnit/mvn test 作验证步骤，但本平台生成的测试代码文本是数据，两者不冲突（00 篇 §8 条目 4）。

### 2.1 本节核对（五重过滤与学习态等价）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 五重过滤顺序正确 | 编译→执行→flakiness→覆盖率→变异，与步骤 5 `FilterPipeline` 短路顺序一致 |
| 2 | 变异测试立意可复述 | 行覆盖率可被 AI 刷分（92% 编译只杀 58-62% 变异 vs 人类 78%），故变异升格为闸门 |
| 3 | 学习态等价成立 | 编译/执行是真编译真执行；覆盖率/变异是同逻辑解析 + 演练注入（§6 替换缝）；draft PR 是台账 + 人工批准端点 |

---

## 3. 步骤流（抄一步、跑一步）

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo12
└── devops/
    ├── index/                                   # 01 地基域（01/02 篇终态零改动，本篇增量一件）
    │   ├── ...                                  # （01/02 篇已建：RagConfig/CodeSearchService/FtsStore/SymbolGraph 等，不重复展示）
    │   └── service/
    │       └── CodeIndexService.java            # 步骤 1：索引查询服务（源码/调用方/历史 bug）——03 定义 → 05 增量（00 树注双定义归一）
    └── testgen/                                 # 语义域·测试生成（03）：五重过滤 + 变异闸门
        ├── controller/
        │   └── TestGenController.java           # 步骤 1 骨架（查询/演练注入出口）→ 2/3/4/5 增量（整类替换，★ 标注）
        ├── service/
        │   ├── TestRunnerService.java           # 步骤 3：执行过滤（反射真跑断言）
        │   ├── CoverageService.java             # 步骤 4：覆盖率统计（JaCoCo csv 同款解析）
        │   ├── CompilerService.java             # 步骤 3：编译验证（javax.tools 真编译）
        │   └── DraftPrService.java              # 步骤 5：draft PR 台账（人工批准，ADR-705）
        ├── TestGenAgent.java                    # 步骤 2：LLM 生成 Agent
        ├── FilterPipeline.java                  # 步骤 5：五重过滤流水线
        ├── MutationGate.java                    # 步骤 4：变异测试闸门
        ├── FlakinessChecker.java                # 步骤 3：不稳定测试检测
        ├── GeneratedTest.java                   # 步骤 1：生成测试 record
        └── TestVerdict.java                     # 步骤 1：判定 record
```

`index/service/CodeIndexService` 是 00 树 `index/service/CodeIndexService.java # 03 定义 → 05 增量` 行的兑现：旧稿 03/05 两篇各有一份独立定义（违反"任何类单一来源"），本篇归一为**本篇定义的学习态实现**（05 篇整改时在其终态上增量演化，不再另定义）。

---

### 步骤 1：领域模型与索引查询服务（CodeIndexService 归一落地）

**为什么**（testgen 域 + 索引查询总起三问）：①`GeneratedTest`/`TestVerdict`/`CodeIndexService` 是干什么的？——`GeneratedTest` 是生成产物载体（完整源码 + provenance tag 防 contract drift、可审计）；`TestVerdict` 是五重过滤裁决；`CodeIndexService` 是 testgen 的**上下文增强信号源**（被测类源码 + 真实调用方 + 历史 bug——Meta 范式里"生成质量的天花板由上下文决定"）。②为什么此刻需要？——生成 Agent（步骤 2）的提示词就要吃这三路信号，先把查询服务立住并用演练出口验证"信号长什么样"。③为什么这么写？——`CodeIndexService` 落 **index 域** `service/`（00 树权威行：03 定义 → 05 增量；index 是公共地基，与 02 篇 SymbolGraph 同一条"地基复用"纪律线），学习态实现**只读 FtsStore 既有查询**（`all(repo)` 过滤拼接——FtsStore 零改动，铁律五最小增量），生产态换 SQL/SymbolGraph 精确调用图（§6，方法签名即替换缝）；`GeneratedTest`/`TestVerdict` 落 testgen 域顶层（FilterPipeline/Controller/DraftPrService 多方消费，四层判定②）。

`demo/demo12/devops/testgen/GeneratedTest.java`（绿地类整类登场）：

```java
package demo.demo12.devops.testgen;

import java.util.List;

/** 生成的测试：完整源码 + provenance tag（防 contract drift，可审计）。 */
public record GeneratedTest(
        String targetClass,       // 被测类
        String testClassName,     // 测试类全名（如 com.acme.OrderServiceCheck）
        String sourceCode,        // 完整测试源码（学习态=自包含无框架断言类；生产态=JUnit 5）
        String provenance,        // 模型 + 时间戳 + prompt 指纹
        List<String> coveredMethods) {}
```

`demo/demo12/devops/testgen/TestVerdict.java`（绿地类整类登场）：

```java
package demo.demo12.devops.testgen;

/** 五重过滤裁决。 */
public record TestVerdict(boolean accepted, String reason) {

    public static TestVerdict accepted() {
        return new TestVerdict(true, "通过全部五重过滤");
    }

    public static TestVerdict rejected(String reason) {
        return new TestVerdict(false, reason);
    }
}
```

`demo/demo12/devops/index/service/CodeIndexService.java`（绿地类整类登场；index 地基复用纪律线，03 定义 → 05 增量）：

```java
package demo.demo12.devops.index.service;

import demo.demo12.devops.index.FtsStore;
import demo.demo12.devops.index.JavaChunk;

import org.springframework.stereotype.Service;

import java.util.List;

/** 索引查询服务：给下游 Agent（测试生成等）供"源码/调用方/历史 bug"三路上下文信号。
 *  学习态只读 FtsStore 既有查询（零增量）；生产态换 SQL + 符号图精确调用图（§6，签名即替换缝）。 */
@Service
public class CodeIndexService {

    private final FtsStore fts;

    public CodeIndexService(FtsStore fts) {
        this.fts = fts;
    }

    /** 取类源码（同类全部分块 body 拼接，供 LLM 生成上下文）。 */
    public String getSource(String repo, String qualifiedName) {
        return fts.all(repo).stream()
                .filter(c -> c.qualifiedName().startsWith(qualifiedName))
                .map(JavaChunk::body)
                .reduce(new StringBuilder(), StringBuilder::append, StringBuilder::append)
                .toString();
    }

    /** 真实调用方（学习态：全仓扫 body 提及被测类简单名且非自身；生产态 = SymbolGraph 精确调用图）。 */
    public List<String> getCallers(String repo, String qualifiedName) {
        String simpleName = qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
        return fts.all(repo).stream()
                .filter(c -> !c.qualifiedName().startsWith(qualifiedName))
                .filter(c -> c.body().contains(simpleName))
                .map(JavaChunk::qualifiedName)
                .toList();
    }

    /** 历史 bug（缺陷库接入为占位；生产接 Jira/Bugzilla，签名不变）。 */
    public List<String> getHistoricalBugs(String repo, String qualifiedName) {
        return List.of();
    }
}
```

`demo/demo12/devops/testgen/controller/TestGenController.java`（绿地类整类登场；本篇骨架步骤，后续 2/3/4/5 各整类替换）：

```java
package demo.demo12.devops.testgen.controller;

import demo.demo12.devops.index.service.CodeIndexService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/testgen")
public class TestGenController {

    private final CodeIndexService codeIndex;

    public TestGenController(CodeIndexService codeIndex) {
        this.codeIndex = codeIndex;
    }

    /** 上下文出口：生成 Agent 将看到什么（源码/调用方/历史 bug）——生成前的信号核对点。 */
    @GetMapping("/drill/context")
    public Map<String, Object> context(@RequestParam String repo, @RequestParam String qualifiedName) {
        return Map.of("source", codeIndex.getSource(repo, qualifiedName),
                "callers", codeIndex.getCallers(repo, qualifiedName),
                "historicalBugs", codeIndex.getHistoricalBugs(repo, qualifiedName));
    }
}
```

**✅ 立即验证**（重启应用 → 查上下文出口）：

```bash
curl -s "http://localhost:8081/demo12/testgen/drill/context?repo=core&qualifiedName=com.acme.order.OrderService"
# 预期输出（source 是 OrderService 两方法 body 拼接；callers 空因样例仓无调用方——三路信号结构先立）：
# {"source":"    public boolean checkAuth(String userId) {\n        return userId != null && userId.startsWith(\"u-\");\n    }\n\n    public String createOrder(String userId, String sku) {\n        return \"order-\" + userId + \"-\" + sku;\n    }\n","callers":[],"historicalBugs":[]}
```

#### 失败排查

`source` 为空 → `qualifiedName` 前缀与分块键不匹配（分块键形态 `包.类#方法`，传 `com.acme.order.OrderService` 类级前缀即可）；404 → 启动类不在 `demo.demo12` 包根导致 `CodeIndexService` 未被扫描。

---

### 步骤 2：LLM 生成（entity 结构化输出 + provenance）

**为什么**：①`TestGenAgent` 是干什么的？——把三路上下文信号拼进提示词、调 LLM 产出结构化测试数组：`entity(ParameterizedTypeReference)` 泛型容器真实 API、字段名与 record **camelCase 逐字对齐**（snake_case 是 entity 反序列化全 null 的头号反模式）、provenance 由平台侧补（模型+时间戳+提示词指纹，LLM 只出业务字段——provenance 是审计属性不能让被审计方自填）。②为什么此刻需要？——上下文信号（步骤 1）只有被生成消费才产生价值；五重过滤（步骤 3-5）的输入也是它。③为什么这么写？——学习态提示词明确要求**自包含无框架断言类**（`public static void check()` + 手写断言，禁止依赖被测类之外的平台类）——这样步骤 3 的真编译/真执行才在全链零依赖下成立；生产态提示词换 JUnit 5 模板（§6，判定链不变）；LLM 调用在 `boundedElastic`（WebFlux 铁律）。

`demo/demo12/devops/testgen/TestGenAgent.java`（绿地类整类登场；ChatClient 复用 01 篇 RagConfig 平台单例——index 地基纪律线）：

```java
package demo.demo12.devops.testgen;

import demo.demo12.devops.index.service.CodeIndexService;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.List;

/** LLM 生成 Agent：三路上下文 → 结构化测试数组（provenance 由平台侧补齐）。 */
@Service
public class TestGenAgent {

    private final ChatClient chatClient;
    private final CodeIndexService codeIndex;

    public TestGenAgent(ChatClient chatClient, CodeIndexService codeIndex) {
        this.chatClient = chatClient;
        this.codeIndex = codeIndex;
    }

    /** 生成单测（带 provenance tag，防 contract drift）。 */
    public Mono<List<GeneratedTest>> generateTests(String repo, String qualifiedName) {
        return Mono.fromCallable(() -> {
            List<GeneratedTest> tests = chatClient.prompt()
                    .system(systemPrompt())
                    .user(userPrompt(repo, qualifiedName))
                    .call()
                    .entity(new ParameterizedTypeReference<List<GeneratedTest>>() {});   // 真实泛型容器（[附录 05-SpringAI2-API基准/02-Tool与Observation真实API §2]）
            String fingerprint = Integer.toHexString(systemPrompt().hashCode())
                    + Integer.toHexString(userPrompt(repo, qualifiedName).hashCode());
            return tests.stream()
                    .map(t -> new GeneratedTest(t.targetClass(), t.testClassName(), t.sourceCode(),
                            "deepseek-chat@" + Instant.now() + "@prompt:" + fingerprint,   // provenance 平台侧补，不信 LLM 自报
                            t.coveredMethods()))
                    .toList();
        }).subscribeOn(Schedulers.boundedElastic());   // 检索+LLM 同进 boundedElastic，EventLoop 不 block
    }

    private String systemPrompt() {
        return """
                你是资深 Java 测试工程师。为给定类生成自包含测试类（学习态形态）。
                输出 JSON 数组，字段: targetClass, testClassName, sourceCode, coveredMethods。
                规则：
                1. 只生成测试类，不修改被测类；不改变被测类行为契约（防 contract drift）
                2. 测试类必须自包含：除 JDK 外不 import 任何类，提供 public static void check() 入口，
                   断言用 if (!(条件)) throw new AssertionError("原因")——禁止 tautology/假绿断言
                3. 覆盖正常/边界/异常路径，coveredMethods 列出覆盖的被测方法名
                """;
    }

    private String userPrompt(String repo, String qualifiedName) {
        return "目标类: " + qualifiedName
                + "\n源码: " + codeIndex.getSource(repo, qualifiedName)
                + "\n真实调用方: " + codeIndex.getCallers(repo, qualifiedName)
                + "\n历史 bug: " + codeIndex.getHistoricalBugs(repo, qualifiedName);
    }
}
```

`demo/demo12/devops/testgen/controller/TestGenController.java` **整类替换为**（既有类增量：+TestGenAgent 注入 + generate 端点；改动点逐处 ★）：

```java
package demo.demo12.devops.testgen.controller;

import demo.demo12.devops.index.service.CodeIndexService;
import demo.demo12.devops.testgen.TestGenAgent;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo12/testgen")
public class TestGenController {

    private final CodeIndexService codeIndex;
    private final TestGenAgent testGenAgent;   // ★ 本步新增：LLM 生成 Agent

    // ★ 本步修改：构造器追加 testGenAgent 参数
    public TestGenController(CodeIndexService codeIndex, TestGenAgent testGenAgent) {
        this.codeIndex = codeIndex;
        this.testGenAgent = testGenAgent;
    }

    /** 上下文出口：生成 Agent 将看到什么（源码/调用方/历史 bug）——生成前的信号核对点。 */
    @GetMapping("/drill/context")
    public Map<String, Object> context(@RequestParam String repo, @RequestParam String qualifiedName) {
        return Map.of("source", codeIndex.getSource(repo, qualifiedName),
                "callers", codeIndex.getCallers(repo, qualifiedName),
                "historicalBugs", codeIndex.getHistoricalBugs(repo, qualifiedName));
    }

    /** 生成（未过滤直通口：先看 LLM 生成了什么，五重过滤在步骤 5 接线）。 */
    @PostMapping("/generate")   // ★ 本步新增
    public Mono<List<GeneratedTest>> generate(@RequestParam String repo,
                                              @RequestParam String qualifiedName) {
        return testGenAgent.generateTests(repo, qualifiedName);
    }
}
```

**✅ 立即验证**（重启应用 → 生成）：

```bash
curl -s -X POST "http://localhost:8081/demo12/testgen/generate?repo=core&qualifiedName=com.acme.order.OrderService"
# 预期输出（sourceCode 措辞因模型而异；判据 = 每条含 provenance（deepseek-chat@…@prompt: 开头）与 coveredMethods，sourceCode 含 public static void check）：
# [{"targetClass":"com.acme.order.OrderService","testClassName":"com.acme.OrderServiceCheck",
#   "sourceCode":"public class OrderServiceCheck {\n    public static void check() {\n        if (!(\"order-u-1-sku\".equals(\"order-\" + \"u-1\" + \"sku\"))) throw new AssertionError(\"createOrder 拼接\");\n    }\n}",
#   "provenance":"deepseek-chat@2026-09-11T…@prompt:3f2a1c","coveredMethods":["createOrder"]}]
```

#### 失败排查

字段全 null → 提示词字段名与 `GeneratedTest` 去 provenance 后的 camelCase 逐字核对（snake_case 是 entity 全 null 头号反模式）；500 且日志 401 → `DEEPSEEK_API_KEY` 未 export（本步起 LLM 路径需要，drill 通道全链零 LLM 可验）。

---

### 步骤 3：编译与执行过滤（真编译 + 反射真跑 + flakiness）

**为什么**：①`CompilerService`/`TestRunnerService`/`FlakinessChecker` 是干什么的？——过滤 1 用 JDK 内置 `javax.tools.JavaCompiler` **真编译**生成的源码（编译失败即拒——LLM 生成代码 92% 可编译意味着 8% 连这道门都过不去）；过滤 2 用**反射真跑**编译产物里的 `check()`（不是模拟"通过"，断言失败/异常都算执行失败）；过滤 3 连跑 5 次，任一次失败判 flaky（不稳定测试进主干比不进更糟）。②为什么此刻需要？——生成的测试（步骤 2）只有被确定性校验过才可信，这三道是成本最低、最确定的三道。③为什么这么写？——编译产物落 `Files.createTempDirectory`（平台自己管理，学习态无仓库构建环境）；**针对样例仓类的 LLM 生成测试会在编译过滤器被拒**（OrderService 不在平台 classpath，符号解析失败）——这不是缺陷而是**过滤器在工作的接口化证明**，生产态测试在目标仓构建环境内运行（mvn -Dtest）自然解决（§6）；flakiness 判定跑 N 次全过才放行，`FlakinessChecker` 无固定后缀角色类平铺，两个 Service 落 `service/`。

`demo/demo12/devops/testgen/service/CompilerService.java`（绿地类整类登场）：

```java
package demo.demo12.devops.testgen.service;

import demo.demo12.devops.testgen.GeneratedTest;

import org.springframework.stereotype.Component;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 过滤 1：编译验证（javax.tools 真编译——生产态同款 API，在目标仓构建环境内跑）。 */
@Component
public class CompilerService {

    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();

    /** 把生成的测试源码写到临时 sourceRoot 并编译，产物留给执行过滤；编译失败即拒。 */
    public boolean compiles(GeneratedTest test, Path sourceRoot, Path outputDir) {
        Path testFile = sourceRoot.resolve(test.testClassName().replace('.', '/') + ".java");
        try {
            Files.createDirectories(testFile.getParent());
            Files.writeString(testFile, test.sourceCode(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("写测试源失败", e);
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjects(testFile);
            List<String> options = List.of("-classpath", System.getProperty("java.class.path"),
                    "-d", outputDir.toString());
            return compiler.getTask(null, fm, diagnostics, options, null, units).call();
        } catch (Exception e) {
            throw new IllegalStateException("编译失败", e);
        }
    }
}
```

`demo/demo12/devops/testgen/service/TestRunnerService.java`（绿地类整类登场；学习态反射真跑断言方法，生产态=Surefire `mvn -Dtest`，签名即替换缝）：

```java
package demo.demo12.devops.testgen.service;

import org.springframework.stereotype.Component;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 过滤 2：执行验证（学习态=反射真跑 check()；生产态=JUnit 5 + Surefire，签名即替换缝）。 */
@Component
public class TestRunnerService {

    /** 运行编译产物中的测试类：check() 正常返回即通过；断言失败/异常即失败。 */
    public boolean passes(Path outputDir, String testClassName) {
        try {
            ClassLoader parent = Thread.currentThread().getContextClassLoader();
            try (URLClassLoader loader = new URLClassLoader(
                    new URL[]{outputDir.toUri().toURL()}, parent)) {
                Class<?> test = Class.forName(testClassName, true, loader);
                test.getMethod("check").invoke(null);
                return true;
            }
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("编译产物缺失: " + testClassName, e);
        } catch (Exception e) {
            return false;   // 断言失败（AssertionError）/反射异常/被测方法抛异常——都算执行失败
        }
    }

    /** 临时产物目录（每轮管线独立，避免同名类串味）。 */
    public Path newOutputDir() {
        try {
            return Files.createTempDirectory("testgen-out");
        } catch (Exception e) {
            throw new IllegalStateException("创建编译输出目录失败", e);
        }
    }

    /** 临时源码根（CompilerService 与本服务共用同一次创建的目录对）。 */
    public List<Path> newWorkspace() {
        List<Path> dirs = new ArrayList<>();
        try {
            dirs.add(Files.createTempDirectory("testgen-src"));
            dirs.add(newOutputDir());
        } catch (Exception e) {
            throw new IllegalStateException("创建工作区失败", e);
        }
        return dirs;
    }
}
```

`demo/demo12/devops/testgen/FlakinessChecker.java`（绿地类整类登场）：

```java
package demo.demo12.devops.testgen;

import demo.demo12.devops.testgen.service.TestRunnerService;

import org.springframework.stereotype.Component;

import java.nio.file.Path;

/** 过滤 3：不稳定测试检测——连跑 n 次全过才放行（flaky 进主干比不进更糟）。 */
@Component
public class FlakinessChecker {

    private final TestRunnerService runner;

    public FlakinessChecker(TestRunnerService runner) {
        this.runner = runner;
    }

    /** 连跑 n 次，任一次失败即判定 flaky。 */
    public boolean isFlaky(Path outputDir, String testClassName, int runs) {
        for (int i = 0; i < runs; i++) {
            if (!runner.passes(outputDir, testClassName)) {
                return true;
            }
        }
        return false;
    }
}
```

`demo/demo12/devops/testgen/controller/TestGenController.java` **整类替换为**（既有类增量：+三件过滤注入 + 演练样件注册与编译/执行出口；改动点逐处 ★）：

```java
package demo.demo12.devops.testgen.controller;

import demo.demo12.devops.index.service.CodeIndexService;
import demo.demo12.devops.testgen.FlakinessChecker;
import demo.demo12.devops.testgen.GeneratedTest;
import demo.demo12.devops.testgen.TestGenAgent;
import demo.demo12.devops.testgen.service.CompilerService;
import demo.demo12.devops.testgen.service.TestRunnerService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/demo12/testgen")
public class TestGenController {

    private final CodeIndexService codeIndex;
    private final TestGenAgent testGenAgent;
    private final CompilerService compiler;        // ★ 本步新增：过滤 1
    private final TestRunnerService runner;        // ★ 本步新增：过滤 2/3
    private final FlakinessChecker flakiness;      // ★ 本步新增：过滤 3
    private final Map<String, GeneratedTest> fixtures = new ConcurrentHashMap<>();   // ★ 本步新增：演练样件注册表（内存态）

    // ★ 本步修改：构造器追加过滤三件参数（原为 codeIndex + testGenAgent 两参）
    public TestGenController(CodeIndexService codeIndex, TestGenAgent testGenAgent,
                             CompilerService compiler, TestRunnerService runner,
                             FlakinessChecker flakiness) {
        this.codeIndex = codeIndex;
        this.testGenAgent = testGenAgent;
        this.compiler = compiler;
        this.runner = runner;
        this.flakiness = flakiness;
    }

    /** 上下文出口：生成 Agent 将看到什么（源码/调用方/历史 bug）——生成前的信号核对点。 */
    @GetMapping("/drill/context")
    public Map<String, Object> context(@RequestParam String repo, @RequestParam String qualifiedName) {
        return Map.of("source", codeIndex.getSource(repo, qualifiedName),
                "callers", codeIndex.getCallers(repo, qualifiedName),
                "historicalBugs", codeIndex.getHistoricalBugs(repo, qualifiedName));
    }

    /** 生成（未过滤直通口：先看 LLM 生成了什么，五重过滤在步骤 5 接线）。 */
    @PostMapping("/generate")
    public Mono<List<GeneratedTest>> generate(@RequestParam String repo,
                                              @RequestParam String qualifiedName) {
        return testGenAgent.generateTests(repo, qualifiedName);
    }

    /** 演练样件注册（生产态无此端点）——三件样件映射编译/执行过滤的判定路径。 */
    public record TestFixture(String key, GeneratedTest test) {}

    @PostMapping("/drill/test")   // ★ 本步新增
    public Map<String, String> registerFixture(@RequestBody TestFixture fixture) {
        fixtures.put(fixture.key(), fixture.test());
        return Map.of("registered", fixture.key());
    }

    /** 编译+执行+flakiness 出口：对注册样件跑前三道过滤（判定可复现）。 */
    @PostMapping("/drill/run")   // ★ 本步新增
    public Map<String, String> drillRun(@RequestParam String key) {
        GeneratedTest test = fixtures.get(key);
        if (test == null) {
            throw new IllegalStateException("样件未注册: " + key + "（先 POST /demo12/testgen/drill/test）");
        }
        List<Path> ws = runner.newWorkspace();
        if (!compiler.compiles(test, ws.get(0), ws.get(1))) {
            return Map.of("stage", "compile", "passed", "false");
        }
        boolean ok = !flakiness.isFlaky(ws.get(1), test.testClassName(), 5);
        return Map.of("stage", "execute+flakiness", "passed", String.valueOf(ok));
    }
}
```

**材料——注册三个心算可核的演练样件**（通过/执行失败/编译失败，映射三道判定）：

```bash
curl -s -X POST http://localhost:8081/demo12/testgen/drill/test \
  -H "Content-Type: application/json" \
  -d '{"key":"ok","test":{"targetClass":"demo.sample.Calc","testClassName":"CalcCheck","sourceCode":"public class CalcCheck {\n    public static void check() {\n        if (!(1 + 1 == 2)) throw new AssertionError(\"arithmetic\");\n    }\n}","provenance":"drill","coveredMethods":["add"]}}'
curl -s -X POST http://localhost:8081/demo12/testgen/drill/test \
  -H "Content-Type: application/json" \
  -d '{"key":"fail","test":{"targetClass":"demo.sample.Calc","testClassName":"CalcCheckFail","sourceCode":"public class CalcCheckFail {\n    public static void check() {\n        throw new AssertionError(\"必然失败\");\n    }\n}","provenance":"drill","coveredMethods":["add"]}}'
curl -s -X POST http://localhost:8081/demo12/testgen/drill/test \
  -H "Content-Type: application/json" \
  -d '{"key":"broken","test":{"targetClass":"demo.sample.Calc","testClassName":"CalcCheckBroken","sourceCode":"public class CalcCheckBroken {\n    public static void check() { this is not java }","provenance":"drill","coveredMethods":["add"]}}'
# 每条预期输出：
# {"registered":"ok"} / {"registered":"fail"} / {"registered":"broken"}
```

**✅ 立即验证**（重启应用 → 重注册样件 → 三道过滤）：

```bash
# 应用重启后样件清零，先重跑上面三条注册

curl -s -X POST "http://localhost:8081/demo12/testgen/drill/run?key=ok"
# 预期输出（真编译 + 反射真跑 5 次全过）：
# {"stage":"execute+flakiness","passed":"true"}

curl -s -X POST "http://localhost:8081/demo12/testgen/drill/run?key=fail"
# 预期输出（编译过但断言抛 AssertionError → 执行过滤拦下）：
# {"stage":"execute+flakiness","passed":"false"}

curl -s -X POST "http://localhost:8081/demo12/testgen/drill/run?key=broken"
# 预期输出（javac 真编译失败 → 过滤 1 拦下）：
# {"stage":"compile","passed":"false"}
```

#### 失败排查

`ok` 样件 `passed=false` → `check` 必须是 `public static void` 无参（反射 `getMethod("check")` 按名字找）；`compile` 阶段 500 → 平台 classpath 异常（`java.class.path` 为空常见于 fat-jar 启动，用 `mvn spring-boot:run`）；样件丢失 → 内存注册表重启清零（学习态纪律），重跑注册。

---

### 步骤 4：覆盖率与变异闸门（同款解析 + 演练注入）

**为什么**：①`CoverageService`/`MutationGate` 是干什么的？——过滤 4 读 JaCoCo 报告求行覆盖率（< 50% 拒）；过滤 5 读 PIT 报告算变异杀死率（低于分域阈值拒——**行覆盖率可刷分，变异不可刷**，这是本篇的架构立意 ADR-703）。②为什么此刻需要？——前三道过滤（步骤 3）挡住了"跑不起来的测试"，这两道挡"跑得起来但抓不到 bug 的测试"——质量闸门在本篇成对出现。③为什么这么写？——本地无 JaCoCo/PIT jar（**本地未下载未实证**），学习态把两者的**报告解析计算逻辑**（CSV 列求和、XML 杀死率统计——与生产态逐字相同）配上**演练注入端点**：数据喂入即判定，闸门逻辑零 LLM 可验；生产态只换数据来源（真实报告文件路径），`passes`/`lineCoverage` 签名不变（§6）；阈值分域表即数据（payment/security 0.85、default 0.65——生产态换配置中心来源判定链不变）。

`demo/demo12/devops/testgen/service/CoverageService.java`（绿地类整类登场）：

```java
package demo.demo12.devops.testgen.service;

import org.springframework.stereotype.Component;

import java.util.List;

/** 过滤 4：覆盖率统计（解析逻辑与 JaCoCo jacoco.csv 生产态逐字相同；
 *  学习态数据经演练端点注入，生产态读 target/jacoco.csv——数据来源即替换缝，§6）。 */
@Component
public class CoverageService {

    /** 求指令覆盖率：INSTRUCTION_MISSED/INSTRUCTION_COVERED 两列求和后算百分比（JaCoCo csv 第 3/4 列）。 */
    public double lineCoverage(List<String> jacocoCsvLines) {
        long[] sum = jacocoCsvLines.stream()
                .skip(1)   // 跳过表头（生产态真 csv 的 INSTRUCTION_MISSED,INSTRUCTION_COVERED 表头行）
                .map(line -> line.split(","))
                .map(cols -> new long[]{Long.parseLong(cols[3]), Long.parseLong(cols[4])})
                .reduce(new long[]{0, 0}, (a, b) -> new long[]{a[0] + b[0], a[1] + b[1]});
        return sum[0] + sum[1] == 0 ? 0.0 : sum[1] * 100.0 / (sum[0] + sum[1]);
    }
}
```

`demo/demo12/devops/testgen/MutationGate.java`（绿地类整类登场；生产态=PIT mutationCoverage XML，§6）：

```java
package demo.demo12.devops.testgen;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 过滤 5：变异测试闸门——注入变异体，测试必须杀死 ≥ 分域阈值才通过（ADR-703）。
 *  学习态：killRate 解析逻辑与生产态逐字相同，变异报告经演练端点注入（§6 换 PIT 真报告）。 */
@Component
public class MutationGate {

    // 阈值即数据：分域阈值 + default 兜底（生产态换配置中心来源，判定链不变）
    private final Map<String, Double> thresholds = Map.of(
            "payment", 0.85, "security", 0.85, "default", 0.65);

    /** 变异报告注入（演练端点写入；生产态由 mutationScore 直接读 PIT XML 取代）。 */
    private final Map<String, String> mutationReports = new java.util.concurrent.ConcurrentHashMap<>();

    public void injectReport(String className, String mutationsXml) {
        mutationReports.put(className, mutationsXml);
    }

    public boolean passes(String className) {
        return mutationScore(className) >= thresholdFor(className);
    }

    /** 杀死率：KILLED 数 / 变异体总数（与生产态解析 PIT XML 同款统计）。 */
    public double mutationScore(String className) {
        String xml = mutationReports.get(className);
        if (xml == null) {
            return 0.0;   // 无报告可杀变异 → 0（生产态此处换 mvn pitest 进程调用）
        }
        long killed = countOccurrences(xml, "KILLED");
        long total = countOccurrences(xml, "mutation");
        return total == 0 ? 0.0 : killed * 1.0 / total;
    }

    private long countOccurrences(String text, String token) {
        int idx = 0, count = 0;
        while ((idx = text.indexOf(token, idx)) != -1) {
            count++;
            idx += token.length();
        }
        return count;
    }

    private double thresholdFor(String className) {
        return thresholds.entrySet().stream()
                .filter(e -> className.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElseGet(() -> thresholds.get("default"));
    }
}
```

`demo/demo12/devops/testgen/controller/TestGenController.java` **整类替换为**（既有类增量：+两闸门注入 + 两个演练注入端点；改动点逐处 ★）：

```java
package demo.demo12.devops.testgen.controller;

import demo.demo12.devops.index.service.CodeIndexService;
import demo.demo12.devops.testgen.FlakinessChecker;
import demo.demo12.devops.testgen.GeneratedTest;
import demo.demo12.devops.testgen.MutationGate;
import demo.demo12.devops.testgen.TestGenAgent;
import demo.demo12.devops.testgen.service.CompilerService;
import demo.demo12.devops.testgen.service.CoverageService;
import demo.demo12.devops.testgen.service.TestRunnerService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/demo12/testgen")
public class TestGenController {

    private final CodeIndexService codeIndex;
    private final TestGenAgent testGenAgent;
    private final CompilerService compiler;
    private final TestRunnerService runner;
    private final FlakinessChecker flakiness;
    private final CoverageService coverage;    // ★ 本步新增：过滤 4
    private final MutationGate mutationGate;   // ★ 本步新增：过滤 5
    private final Map<String, GeneratedTest> fixtures = new ConcurrentHashMap<>();
    private List<String> coverageCsv = List.of();   // ★ 本步新增：覆盖率演练注入（学习态数据源）

    // ★ 本步修改：构造器追加 coverage/mutationGate 参数（原为五参）
    public TestGenController(CodeIndexService codeIndex, TestGenAgent testGenAgent,
                             CompilerService compiler, TestRunnerService runner,
                             FlakinessChecker flakiness, CoverageService coverage,
                             MutationGate mutationGate) {
        this.codeIndex = codeIndex;
        this.testGenAgent = testGenAgent;
        this.compiler = compiler;
        this.runner = runner;
        this.flakiness = flakiness;
        this.coverage = coverage;
        this.mutationGate = mutationGate;
    }

    /** 上下文出口：生成 Agent 将看到什么（源码/调用方/历史 bug）——生成前的信号核对点。 */
    @GetMapping("/drill/context")
    public Map<String, Object> context(@RequestParam String repo, @RequestParam String qualifiedName) {
        return Map.of("source", codeIndex.getSource(repo, qualifiedName),
                "callers", codeIndex.getCallers(repo, qualifiedName),
                "historicalBugs", codeIndex.getHistoricalBugs(repo, qualifiedName));
    }

    /** 生成（未过滤直通口：先看 LLM 生成了什么，五重过滤在步骤 5 接线）。 */
    @PostMapping("/generate")
    public Mono<List<GeneratedTest>> generate(@RequestParam String repo,
                                              @RequestParam String qualifiedName) {
        return testGenAgent.generateTests(repo, qualifiedName);
    }

    /** 演练样件注册（生产态无此端点）。 */
    public record TestFixture(String key, GeneratedTest test) {}

    @PostMapping("/drill/test")
    public Map<String, String> registerFixture(@RequestBody TestFixture fixture) {
        fixtures.put(fixture.key(), fixture.test());
        return Map.of("registered", fixture.key());
    }

    /** 编译+执行+flakiness 出口：对注册样件跑前三道过滤（判定可复现）。 */
    @PostMapping("/drill/run")
    public Map<String, String> drillRun(@RequestParam String key) {
        GeneratedTest test = fixtures.get(key);
        if (test == null) {
            throw new IllegalStateException("样件未注册: " + key + "（先 POST /demo12/testgen/drill/test）");
        }
        List<Path> ws = runner.newWorkspace();
        if (!compiler.compiles(test, ws.get(0), ws.get(1))) {
            return Map.of("stage", "compile", "passed", "false");
        }
        boolean ok = !flakiness.isFlaky(ws.get(1), test.testClassName(), 5);
        return Map.of("stage", "execute+flakiness", "passed", String.valueOf(ok));
    }

    /** 覆盖率演练注入（学习态数据源；生产态=读真实 jacoco.csv，无此端点）。 */
    public record CoverageFixture(double missed, double covered) {}

    @PostMapping("/drill/coverage")   // ★ 本步新增
    public Map<String, Object> injectCoverage(@RequestBody CoverageFixture fixture) {
        coverageCsv = List.of(
                "INSTRUCTION_MISSED,INSTRUCTION_COVERED",
                fixture.missed() + "," + fixture.covered());
        return Map.of("lineCoverage", coverage.lineCoverage(coverageCsv));
    }

    /** 变异报告演练注入（学习态数据源；生产态=PIT 真报告）。 */
    public record MutationFixture(String targetClass, int killed, int survived) {}

    @PostMapping("/drill/mutations")   // ★ 本步新增
    public Map<String, Object> injectMutations(@RequestBody MutationFixture fixture) {
        StringBuilder xml = new StringBuilder();
        for (int i = 0; i < fixture.killed(); i++) {
            xml.append("<mutation status='KILLED'/>");
        }
        for (int i = 0; i < fixture.survived(); i++) {
            xml.append("<mutation status='SURVIVED'/>");
        }
        mutationGate.injectReport(fixture.targetClass(), xml.toString());
        return Map.of("targetClass", fixture.targetClass(),
                "killRate", mutationGate.mutationScore(fixture.targetClass()));
    }
}
```

**✅ 立即验证**（重启应用 → 重注册样件 → 注入覆盖率与变异报告）：

```bash
# 应用重启后先重跑三条 drill/test 注册

curl -s -X POST http://localhost:8081/demo12/testgen/drill/coverage \
  -H "Content-Type: application/json" -d '{"missed":40,"covered":60}'
# 预期输出（60/(40+60)=60%，心算可核）：
# {"lineCoverage":60.0}

curl -s -X POST http://localhost:8081/demo12/testgen/drill/coverage \
  -H "Content-Type: application/json" -d '{"missed":70,"covered":30}'
# 预期输出（30% < 50% 阈值——覆盖率不足的样例数据已就位）：
# {"lineCoverage":30.0}

curl -s -X POST http://localhost:8081/demo12/testgen/drill/mutations \
  -H "Content-Type: application/json" -d '{"targetClass":"demo.sample.Calc","killed":9,"survived":1}'
# 预期输出（9/10=0.9，心算可核）：
# {"targetClass":"demo.sample.Calc","killRate":0.9}
```

#### 失败排查

`lineCoverage` 与心算不符 → CSV 列序错位（第 3/4 列是 MISSED/COVERED，解析按索引取）；`killRate=0` → 注入端点未先于判定调用（内存态，重启清零）；`ok` 样件判定仍 `passed=false` → 上一步注册的样件没重注册。

---

### 步骤 5：五重过滤流水线与 draft PR 人工批准（主链接线 + HITL）

**为什么**：①`FilterPipeline`/`DraftPrService` 是干什么的？——`FilterPipeline` 把五道闸门按"成本升序、确定性优先"串成短路流水线（任一失败即拒并带原因）；`DraftPrService` 把通过全部过滤的测试登记成 **draft PR 台账**（状态 PENDING_APPROVAL），**批准只能由人调用端点完成**——AI 永不 auto-merge 是行业底线（ADR-705），接口面上不存在"合并"动作。②为什么此刻需要？——五道闸门（步骤 3/4）只有被编排成一条管线才构成"生成质量闸门"；draft 台账是"机器生成 + 人工批准"范式的接口化落点。③为什么这么写？——五重**短路返回**（第一道失败立即 `TestVerdict.rejected`，不做无谓执行——成本纪律）；`DraftPrService` 学习态是**内存台账 + approve 端点**（GitLab API 是生产态替换缝，`openDraftPr` 签名不变，§6 保留真实 WebClient 形态）；幂等键 = targetClass+branch（重复登记拒绝，防重复开 PR）；批准端点与登记端点分离——权限面天然分开（AI 只能 POST draft，人才能 approve）。

```mermaid
sequenceDiagram
    participant AI as TestGenAgent/管线
    participant SVC as DraftPrService 台账
    participant H as 人工（工程师）
    AI->>SVC: POST /draft（登记，状态=PENDING_APPROVAL）
    SVC-->>AI: draftId + PENDING_APPROVAL
    AI-->>SVC: 无任何 approve 能力（AI 无批准通道）
    H->>SVC: POST /draft/{id}/approve（人工批准）
    SVC-->>H: status=APPROVED
    Note over SVC,H: AI 永不 auto-merge（ADR-705）：接口面上 approve 只属于人
```

`demo/demo12/devops/testgen/FilterPipeline.java`（绿地类整类登场）：

```java
package demo.demo12.devops.testgen;

import demo.demo12.devops.testgen.service.CompilerService;
import demo.demo12.devops.testgen.service.CoverageService;
import demo.demo12.devops.testgen.service.TestRunnerService;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/** Meta 五重过滤（编译→执行→flakiness→覆盖率→变异），短路返回，任一失败即拒。 */
@Component
public class FilterPipeline {

    private static final double MIN_COVERAGE = 50.0;      // 行覆盖率 ≥ 50%

    private final CompilerService compiler;
    private final TestRunnerService runner;
    private final FlakinessChecker flakiness;
    private final CoverageService coverage;
    private final MutationGate mutationGate;

    public FilterPipeline(CompilerService compiler, TestRunnerService runner,
                          FlakinessChecker flakiness, CoverageService coverage,
                          MutationGate mutationGate) {
        this.compiler = compiler;
        this.runner = runner;
        this.flakiness = flakiness;
        this.coverage = coverage;
        this.mutationGate = mutationGate;
    }

    public TestVerdict filterPipeline(GeneratedTest test, List<Path> workspace) {
        if (!compiler.compiles(test, workspace.get(0), workspace.get(1))) {
            return TestVerdict.rejected("编译失败");
        }
        if (!runner.passes(workspace.get(1), test.testClassName())) {
            return TestVerdict.rejected("执行失败");
        }
        if (flakiness.isFlaky(workspace.get(1), test.testClassName(), 5)) {
            return TestVerdict.rejected("flaky（连跑 5 次未全过）");
        }
        double cov = coverage.lineCoverageInjected();
        if (cov < MIN_COVERAGE) {
            return TestVerdict.rejected("覆盖率不足: " + cov + "%");
        }
        if (!mutationGate.passes(test.targetClass())) {
            return TestVerdict.rejected("变异未达阈值（支付/安全 85%+，一般 65%）");
        }
        return TestVerdict.accepted();
    }
}
```

> 上块引用了 `coverage.lineCoverageInjected()`——为让 `CoverageService` 同时承载"演练注入读取"与"生产态 csv 解析"，步骤 4 的 `CoverageService` **整类替换为**（既有类增量：+注入台账与管线读取口两个新方法，逐处 ★；`lineCoverage` 解析逻辑逐字保留）：

```java
package demo.demo12.devops.testgen.service;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** 过滤 4：覆盖率统计（解析逻辑与 JaCoCo jacoco.csv 生产态逐字相同；
 *  学习态数据经演练端点注入，生产态读 target/jacoco.csv——数据来源即替换缝，§6）。 */
@Component
public class CoverageService {

    private final AtomicReference<List<String>> injected = new AtomicReference<>(List.of());

    /** 演练注入（Controller 端点写入；生产态无此方法——直接读文件行）。 */
    public void injectCsv(List<String> jacocoCsvLines) {   // ★ 本步新增：管线读取口的数据源（步骤 5 FilterPipeline 消费）
        injected.set(jacocoCsvLines);
    }

    /** 管线读取口：学习态读注入数据，生产态读真实 csv 行（同一条解析路径）。 */
    public double lineCoverageInjected() {   // ★ 本步新增：步骤 5 FilterPipeline 的覆盖率读取口
        return lineCoverage(injected.get());
    }

    /** 求指令覆盖率：INSTRUCTION_MISSED/INSTRUCTION_COVERED 两列求和后算百分比（JaCoCo csv 第 3/4 列）。 */
    public double lineCoverage(List<String> jacocoCsvLines) {   // ★ 保留：步骤 4 解析逻辑逐字不变
        long[] sum = jacocoCsvLines.stream()
                .skip(1)
                .map(line -> line.split(","))
                .map(cols -> new long[]{Long.parseLong(cols[3]), Long.parseLong(cols[4])})
                .reduce(new long[]{0, 0}, (a, b) -> new long[]{a[0] + b[0], a[1] + b[1]});
        return sum[0] + sum[1] == 0 ? 0.0 : sum[1] * 100.0 / (sum[0] + sum[1]);
    }
}
```

`demo/demo12/devops/testgen/service/DraftPrService.java`（绿地类整类登场；学习态内存台账，生产态=GitLab API，签名即替换缝）：

```java
package demo.demo12.devops.testgen.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** draft PR 台账：机器生成 + 人工批准（ADR-705——AI 永不 auto-merge，接口面无合并动作）。
 *  学习态内存台账；生产态=GitLab merge_requests API（openDraftPr 签名不变，§6）。 */
@Component
public class DraftPrService {

    private static final Logger log = LoggerFactory.getLogger(DraftPrService.class);

    private final Map<String, DraftPr> drafts = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();

    /** 登记 draft PR（幂等：同 targetClass+branch 拒绝重复登记）。 */
    public DraftPr openDraftPr(String targetClass, String branch, String title) {
        String idempotencyKey = targetClass + "#" + branch;
        if (drafts.values().stream().anyMatch(d -> d.idempotencyKey().equals(idempotencyKey))) {
            throw new IllegalStateException("draft PR 已存在: " + idempotencyKey + "（勿重复登记）");
        }
        DraftPr pr = new DraftPr("draft-" + seq.incrementAndGet(), targetClass, branch, title,
                "PENDING_APPROVAL", idempotencyKey);
        drafts.put(pr.id(), pr);
        log.info("TESTGEN|draft-open id={} target={} status=PENDING_APPROVAL", pr.id(), targetClass);
        return pr;
    }

    /** 人工批准（HITL 唯一放行口；AI 无任何调用路径）。 */
    public DraftPr approve(String draftId) {
        DraftPr pr = drafts.get(draftId);
        if (pr == null) {
            throw new IllegalStateException("draft 不存在: " + draftId);
        }
        DraftPr approved = new DraftPr(pr.id(), pr.targetClass(), pr.branch(), pr.title(),
                "APPROVED", pr.idempotencyKey());
        drafts.put(draftId, approved);
        log.info("TESTGEN|draft-approve id={} by=human", draftId);
        return approved;
    }

    public List<DraftPr> all() {
        return List.copyOf(drafts.values());
    }

    /** draft PR 台账行（载荷 record 嵌套进唯一生产者 DraftPrService 类体；controller 仅登记/查询透传）。 */
    public record DraftPr(String id, String targetClass, String branch, String title,
                          String status, String idempotencyKey) {}
}
```

`demo/demo12/devops/testgen/controller/TestGenController.java` **整类替换为**（既有类增量：+FilterPipeline/DraftPrService 注入 + 主链与 draft 三端点；改动点逐处 ★）：

```java
package demo.demo12.devops.testgen.controller;

import demo.demo12.devops.index.service.CodeIndexService;
import demo.demo12.devops.testgen.FilterPipeline;
import demo.demo12.devops.testgen.FlakinessChecker;
import demo.demo12.devops.testgen.GeneratedTest;
import demo.demo12.devops.testgen.MutationGate;
import demo.demo12.devops.testgen.TestGenAgent;
import demo.demo12.devops.testgen.TestVerdict;
import demo.demo12.devops.testgen.service.CompilerService;
import demo.demo12.devops.testgen.service.CoverageService;
import demo.demo12.devops.testgen.service.DraftPrService;
import demo.demo12.devops.testgen.service.TestRunnerService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/demo12/testgen")
public class TestGenController {

    private final CodeIndexService codeIndex;
    private final TestGenAgent testGenAgent;
    private final CompilerService compiler;
    private final TestRunnerService runner;
    private final FlakinessChecker flakiness;
    private final CoverageService coverage;
    private final MutationGate mutationGate;
    private final FilterPipeline filterPipeline;   // ★ 本步新增：五重过滤流水线
    private final DraftPrService draftPrService;   // ★ 本步新增：draft PR 人工批准
    private final Map<String, GeneratedTest> fixtures = new ConcurrentHashMap<>();

    // ★ 本步修改：构造器追加 filterPipeline/draftPrService 参数（原为七参）
    public TestGenController(CodeIndexService codeIndex, TestGenAgent testGenAgent,
                             CompilerService compiler, TestRunnerService runner,
                             FlakinessChecker flakiness, CoverageService coverage,
                             MutationGate mutationGate, FilterPipeline filterPipeline,
                             DraftPrService draftPrService) {
        this.codeIndex = codeIndex;
        this.testGenAgent = testGenAgent;
        this.compiler = compiler;
        this.runner = runner;
        this.flakiness = flakiness;
        this.coverage = coverage;
        this.mutationGate = mutationGate;
        this.filterPipeline = filterPipeline;
        this.draftPrService = draftPrService;
    }

    /** 上下文出口：生成 Agent 将看到什么（源码/调用方/历史 bug）——生成前的信号核对点。 */
    @GetMapping("/drill/context")
    public Map<String, Object> context(@RequestParam String repo, @RequestParam String qualifiedName) {
        return Map.of("source", codeIndex.getSource(repo, qualifiedName),
                "callers", codeIndex.getCallers(repo, qualifiedName),
                "historicalBugs", codeIndex.getHistoricalBugs(repo, qualifiedName));
    }

    /** 演练样件注册（生产态无此端点）。 */
    public record TestFixture(String key, GeneratedTest test) {}

    @PostMapping("/drill/test")
    public Map<String, String> registerFixture(@RequestBody TestFixture fixture) {
        fixtures.put(fixture.key(), fixture.test());
        return Map.of("registered", fixture.key());
    }

    /** 覆盖率演练注入（学习态数据源；生产态=读真实 jacoco.csv，无此端点）。 */
    public record CoverageFixture(double missed, double covered) {}

    @PostMapping("/drill/coverage")
    public Map<String, Object> injectCoverage(@RequestBody CoverageFixture fixture) {
        coverage.injectCsv(List.of(
                "INSTRUCTION_MISSED,INSTRUCTION_COVERED",
                fixture.missed() + "," + fixture.covered()));
        return Map.of("lineCoverage", coverage.lineCoverageInjected());
    }

    /** 变异报告演练注入（学习态数据源；生产态=PIT 真报告）。 */
    public record MutationFixture(String targetClass, int killed, int survived) {}

    @PostMapping("/drill/mutations")
    public Map<String, Object> injectMutations(@RequestBody MutationFixture fixture) {
        StringBuilder xml = new StringBuilder();
        for (int i = 0; i < fixture.killed(); i++) {
            xml.append("<mutation status='KILLED'/>");
        }
        for (int i = 0; i < fixture.survived(); i++) {
            xml.append("<mutation status='SURVIVED'/>");
        }
        mutationGate.injectReport(fixture.targetClass(), xml.toString());
        return Map.of("targetClass", fixture.targetClass(),
                "killRate", mutationGate.mutationScore(fixture.targetClass()));
    }

    /** 主链：生成 + 五重过滤（生成/过滤全在 boundedElastic，EventLoop 不 block）。 */
    public record VerdictOutcome(String testClassName, TestVerdict verdict) {}

    @PostMapping("/run")   // ★ 本步新增：主链接线
    public Mono<List<VerdictOutcome>> run(@RequestParam String repo,
                                          @RequestParam String qualifiedName) {
        return testGenAgent.generateTests(repo, qualifiedName)
                .map(tests -> tests.stream()
                        .map(t -> new VerdictOutcome(t.testClassName(),
                                filterPipeline.filterPipeline(t, runner.newWorkspace())))
                        .toList())
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 对注册样件直接跑五重管线（零 LLM 全链验证口）。 */
    @PostMapping("/drill/pipeline")   // ★ 本步新增
    public VerdictOutcome drillPipeline(@RequestParam String key) {
        GeneratedTest test = fixtures.get(key);
        if (test == null) {
            throw new IllegalStateException("样件未注册: " + key + "（先 POST /demo12/testgen/drill/test）");
        }
        return new VerdictOutcome(test.testClassName(),
                filterPipeline.filterPipeline(test, runner.newWorkspace()));
    }

    /** 登记 draft PR（机器生成 → 人工批准，AI 无 approve 通道）。 */
    public record DraftRequest(String targetClass, String feature, String title) {}

    @PostMapping("/draft")   // ★ 本步新增
    public DraftPrService.DraftPr openDraft(@RequestBody DraftRequest req) {
        return draftPrService.openDraftPr(req.targetClass(), "pr-testgen-" + req.feature(), req.title());
    }

    /** 人工批准（HITL 唯一放行口）。 */
    @PostMapping("/draft/{id}/approve")   // ★ 本步新增
    public DraftPrService.DraftPr approve(@PathVariable String id) {
        return draftPrService.approve(id);
    }

    /** 台账查询出口。 */
    @GetMapping("/drafts")   // ★ 本步新增
    public List<DraftPrService.DraftPr> drafts() {
        return draftPrService.all();
    }
}
```

**✅ 立即验证**（重启应用 → 重注册样件与注入 → 五重管线四连 + draft HITL 三连）：

```bash
# ① 重注册样件（三条 drill/test，预期输出同步骤 3）+ 注入覆盖率 60% 与变异 0.9（两条 drill，预期同步骤 4）

# ② 五重管线：ok 样件（编译过/执行过/flaky 无/覆盖 60%/变异 0.9≥0.65 → 全过）
curl -s -X POST "http://localhost:8081/demo12/testgen/drill/pipeline?key=ok"
# 预期输出：
# {"testClassName":"CalcCheck","verdict":{"accepted":true,"reason":"通过全部五重过滤"}}

# ③ fail 样件（编译过、执行失败 → 第二道拦下）
curl -s -X POST "http://localhost:8081/demo12/testgen/drill/pipeline?key=fail"
# 预期输出：
# {"testClassName":"CalcCheckFail","verdict":{"accepted":false,"reason":"执行失败"}}

# ④ broken 样件（编译失败 → 第一道拦下）
curl -s -X POST "http://localhost:8081/demo12/testgen/drill/pipeline?key=broken"
# 预期输出：
# {"testClassName":"CalcCheckBroken","verdict":{"accepted":false,"reason":"编译失败"}}

# ⑤ 注入不达标覆盖率后重跑 ok 样件（覆盖率不足 → 第四道拦下）
curl -s -X POST http://localhost:8081/demo12/testgen/drill/coverage \
  -H "Content-Type: application/json" -d '{"missed":70,"covered":30}' > /dev/null
curl -s -X POST "http://localhost:8081/demo12/testgen/drill/pipeline?key=ok"
# 预期输出：
# {"testClassName":"CalcCheck","verdict":{"accepted":false,"reason":"覆盖率不足: 30.0%"}}

# ⑥ draft HITL 三连（恢复覆盖率 60% 后）：
curl -s -X POST http://localhost:8081/demo12/testgen/drill/coverage \
  -H "Content-Type: application/json" -d '{"missed":40,"covered":60}' > /dev/null
curl -s -X POST http://localhost:8081/demo12/testgen/draft \
  -H "Content-Type: application/json" \
  -d '{"targetClass":"demo.sample.Calc","feature":"calc-tests","title":"tests: Calc 自包含断言"}'
# 预期输出（应用日志 grep TESTGEN|draft-open id=draft-1 … status=PENDING_APPROVAL）：
# {"id":"draft-1","targetClass":"demo.sample.Calc","branch":"pr-testgen-calc-tests","title":"tests: Calc 自包含断言","status":"PENDING_APPROVAL","idempotencyKey":"demo.sample.Calc#pr-testgen-calc-tests"}

curl -s http://localhost:8081/demo12/testgen/drafts
# 预期输出（台账一条，PENDING_APPROVAL）：
# [{"id":"draft-1",...,"status":"PENDING_APPROVAL",...}]

curl -s -X POST http://localhost:8081/demo12/testgen/draft/draft-1/approve
# 预期输出（应用日志 grep TESTGEN|draft-approve id=draft-1 by=human）：
# {"id":"draft-1","targetClass":"demo.sample.Calc","branch":"pr-testgen-calc-tests","title":"tests: Calc 自包含断言","status":"APPROVED","idempotencyKey":"demo.sample.Calc#pr-testgen-calc-tests"}
```

#### 失败排查

⑤ 判据漂移 → 注入在管线之前（内存数据源时序）；⑥ 重复登记 409 语义 → 幂等键 targetClass+branch 已存在（换 feature 分支名）；`approve` 404 → draftId 拼错或重启后台账清零（学习态纪律）。

---

### 步骤 6：验收矩阵与全篇回归（接口化收口）

**为什么**：验收不写"感觉能跑"，每项锚定一个可重复执行的出口。重启应用（重注册样件与注入），下面的命令序列就是 v3 全部验收项的接口证明：

| # | 验收项 | 标准（学习态判据） | 验证出口 |
|---|--------|-------------------|---------|
| 1 | 编译过滤真实 | broken 样件 `compile/passed=false`（javac 真编译） | 步骤 3 drill/run + 步骤 5 ④ |
| 2 | 执行过滤真实 | fail 样件 `execute+flakiness/passed=false`（断言 AssertionError 被捕获） | 步骤 3 drill/run + 步骤 5 ③ |
| 3 | 五重顺序与短路 | ok 样件全过；不达标覆盖率注入后第四道拦下（原因="覆盖率不足: 30.0%"） | 步骤 5 ②/⑤ |
| 4 | provenance 可审计 | LLM 生成产物每条带 `deepseek-chat@…@prompt:指纹`（平台侧补齐） | 步骤 2 curl |
| 5 | draft PR 人工批准 | 登记=PENDING_APPROVAL；approve 只能人调（AI 无通道）；批准后 APPROVED | 步骤 5 ⑥ 三连 |
| 6 | 上下文纪律 | 生成提示词只喂三路索引信号（源码/调用方/历史 bug），未整仓投喂 | 步骤 1 drill/context |

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `grep -rn "com.rd.devops\|DevOpsPlatformApplication\|/api/v1" demo/` 零命中（旧包名/旧启动类/旧路由清零）
- [ ] `grep -rn "@Test\|Mockito\|StepVerifier" demo/` 零命中——**注意区分**：平台验证不走单测；生成测试代码文本是业务产物（学习态为无框架断言类，无需 JUnit 依赖，pom 零新增）
- [ ] `grep -rn "implements GitApi\|CodeIndexService(JdbcClient" demo/` 零命中（02 篇消解与 03/05 双定义归一裁定落地）
- [ ] `grep -rn "ThreadLocal" demo/` 零命中；LLM 生成与过滤管线都在 `boundedElastic`（`run` 端点 `subscribeOn`）
- [ ] `grep -rn "JsonProperty" demo/demo12/devops/testgen/` 零命中（提示词字段与 record camelCase 逐字对齐，无 snake_case 映射补丁）
- [ ] testgen 域 import `demo.demo12.devops.index` 仅 `CodeIndexService`（及其依赖的 FtsStore/JavaChunk 传递引用）——地基复用纪律线；index 域零 import testgen（依赖方向单向）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾、编排类以 `Service` 结尾；端点带 `/demo12` 前缀
- [ ] 代码零手写 JSON 字符串（载荷全 record 序列化；curl 命令里的 JSON 不受限；演练变异 XML 是**模拟外部系统报告**的数据注入，经 StringBuilder 构造非内嵌字面量载荷）

**全篇回归**（改动任何类后重跑）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 重启 + 重注册三样件 + 重新注入 60%/0.9 + 步骤 5 ②③④ 重放 | 三样件判定逐字保持 |
| 2 | 步骤 2 generate 重放 | provenance 指纹段稳定（同一提示词 hash 相同） |
| 3 | draft 幂等重放 | 同 targetClass+branch 二次登记抛"draft PR 已存在" |

#### 失败排查

回归 1 判定漂移 → `FilterPipeline` 五道闸门顺序或阈值常量被改动（`MIN_COVERAGE`/`thresholds` 是排序与放行的锚）；回归 2 provenance 变化 → 提示词文本被改（指纹即提示词变更探测器——这正是 provenance 的设计意图）。

---

## 4. 验收标准（量化）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 变异覆盖率 | 核心模块变异覆盖率 ≥ 65%（支付/安全 ≥ 85%） |
| 2 | 可编译率 | 生成测试编译通过率 ≥ 90%（五重过滤后） |
| 3 | 无假绿 | 变异测试确保测试真能抓 bug（非 tautology） |
| 4 | 无 contract drift | 生成测试不改变被测类行为契约（provenance + 提示词约束） |
| 5 | 人工批准 | 生成的测试 100% 走 draft PR 人工批准 |

### 4.1 本节核对（验收口径）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 验收项可度量 | 五项均含数值或可判定标准（变异≥65%/85%、编译≥90%、无假绿、无 drift、100% 人工批准），非空话 |
| 2 | 每项有代码落点 | 变异→步骤 4 MutationGate；可编译→步骤 3 CompilerService；无假绿→变异闸门；无 drift→步骤 2 provenance；人工批准→步骤 5 DraftPrService |

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-703（00 预录主决策） | 测试用变异测试闸门（非行覆盖率） | 行覆盖率可被 AI 刷分（92% 编译但只杀 58-62% 变异 vs 人类 78%）；变异不可刷 |
| ADR-709 | 五重过滤管线 + provenance tag | Meta TestGen 范式；编译→执行→flakiness→覆盖率→变异成本升序短路 |
| ADR-710 | 学习态测试产物=自包含无框架断言类 | 编译/执行过滤零依赖真跑（javac+反射）；JUnit5+Surefire 是生产态形态，提示词模板与 runner 同换，判定链不变 |
| ADR-711 | draft PR 人工批准（兑现预录 ADR-705"永不 auto-merge"） | 无 AI 测试无门槛进 CI 的行业共识；approve 通道接口面上只属于人 |

> 编号说明：旧稿 ADR-709 语义为"变异闸门"，与 00 预录 ADR-703 重复——以 703 承载主决策，709 让位给"五重过滤管线"（13 篇 timeline 的 v3 行措辞由 13 篇对账时按本篇正文统一）；711 是预录 705 在测试生成场景的兑现登记。

### 5.1 本节核对（ADR 一致性）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 每条 ADR 有代码落点 | 703→步骤 4 MutationGate；709→步骤 5 FilterPipeline + 步骤 2 provenance；710→步骤 2 系统提示规则 2 + 步骤 3 反射执行；711→步骤 5 DraftPrService/approve |
| 2 | 与 13-ADR 总账衔接 | 703/705 为 00 预录、706-708 属 02 篇，709-711 在 [13-ADR架构决策记录] timeline v3 行存在 |

## 6. 生产态升级（学习态不落地，替换缝 = 方法签名）

| 学习态形态 | 生产态形态 | 替换缝 / 依赖 |
|-----------|-----------|--------------|
| 自包含无框架断言类（`check()` + 手写断言） | **JUnit 5 测试类**（`@Test` + 断言库）；提示词模板规则 2 换 JUnit 形态 | 「需在 pom.xml 添加依赖」`org.springframework.boot:spring-boot-starter-test`（test scope）；替换缝 = 提示词模板 + `passes` 执行方式，`GeneratedTest`/`TestVerdict` 结构不变 |
| `TestRunnerService` 反射真跑 `check()` | **Surefire**（`mvn -q test -Dtest=<类名>` ProcessBuilder，在目标仓构建环境内运行——目标类符号自然可解析） | 替换缝 = `passes(Path outputDir, String testClassName)` 签名不变（outputDir 语义换为仓库根）；有界等待 + 超时杀进程 |
| `CoverageService` 演练注入 csv 行 | **JaCoCo**（`mvn jacoco:report` 产 `target/jacoco.csv`，`lineCoverage(Path)` 读真实文件） | 「pom 插件」`org.jacoco:jacoco-maven-plugin:0.8.12`（prepare-agent）；替换缝 = 数据来源从注入换文件行，解析逻辑逐字不变 |
| `MutationGate` 演练注入变异报告 | **PIT**（`mvn org.pitest:pitest-maven:mutationCoverage -DtargetClasses=… -DoutputFormats=XML`，读 `target/pit-reports/.../mutations.xml`） | 「pom 插件」`org.pitest:pitest-maven:1.17.1`（本地未下载未实证，引入后验证）；替换缝 = `mutationScore` 内换进程调用 + 文件读取，`killRate` 统计逻辑不变 |
| `DraftPrService` 内存台账 + approve 端点 | **GitLab merge_requests API**（`POST /projects/{repo}/merge_requests`，`draft=true`；审批在 GitLab 侧完成，台账换 PG 落库） | 「需在 pom.xml 添加依赖」`spring-boot-starter-webflux`（已有）+ `${GITLAB_TOKEN}` 环境变量；替换缝 = `openDraftPr(targetClass, branch, title)` 签名不变（返回外部 PR url）；**GitLab API 契约字段为 snake_case（source_branch）属外部系统契约，record + `@JsonProperty` 映射即可，非本平台内部载荷** |
| 质量口径：三样件演练 | **核心仓滚动统计：变异覆盖率 ≥ 65%（支付/安全 85%）、编译通过率 ≥ 90%** | 质量是数据工程问题，学习态不承载规模口径 |

> 生产态四块共用同一批**签名纪律**（compiles/passes/lineCoverage/mutationScore/openDraftPr 学习态就打全）——"报告来源与执行环境替换、判定链不动"的兑现点。

---

## 7. v3 的痛点（驱动下一迭代）

测试多了，但**CI 失败诊断慢暴露**：构建/测试失败靠人翻日志，平均 20 分钟定位。**需要 CI/CD 诊断 Agent**——日志聚类 + LLM 根因。→ [04-CICD诊断Agent.md](04-CICD诊断Agent.md)

> 本节核对（一句话）：v3 痛点（诊断慢、翻日志 20 分钟）与下一迭代 [04]"日志聚类 + LLM 根因"方案一一对应，痛点不被搁置即 PASS。

---

## 8. 总结

v3 用完整可手写代码立住了测试生成质量闸门：`CodeIndexService`（index 地基增量，03 定义 → 05 增量的归一定义）供三路上下文信号、`TestGenAgent` 用 `entity(ParameterizedTypeReference)` 生成带 provenance 的自包含断言测试、`FilterPipeline` 依次真编译（javax.tools）/真执行（反射跑 `check()`）/flakiness（连跑 5 次）/覆盖率（JaCoCo 同款解析）/变异（PIT 同款杀死率统计）五道闸门、`DraftPrService` 台账 + approve 端点把"机器生成 + 人工批准"做成接口事实（AI 无批准通道）。**核心洞察落地：行覆盖率可刷分，变异测试不可刷；编译过 ≠ 抓得到 bug**。

> 本节核对（一句话）：总结中五个组件（CodeIndexService、TestGenAgent、FilterPipeline、MutationGate、DraftPrService）分别对应步骤 1/2/5/4/5，与正文口径一致即 PASS。
