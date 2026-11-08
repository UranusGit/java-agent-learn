# 项目 12：研发效能 DevOps 平台 — 01-最小 Demo：代码库 RAG 最小内核

> **定位**：把代码库索引 + 问答跑通的最小内核——分块、内存索引、混合检索、带引用溯源的代码问答。本篇刻意不做审查/测试/诊断（那需要更完整的索引与流水线），先让"代码库 RAG"立住。**本篇是全项目「学习态」的锚点：一个包 `demo.demo12`、单应用、端口 8081、单 profile `demo12`**（与 [00-需求分析与架构设计 §3.1] 一致）。
>
> **本篇组织 = 步骤流**：5 个步骤，每步一小段代码（每块 ≤50 行，绿地类整类登场块除外）+ `✅ 立即验证`（完整 curl/日志 + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现——分块（步骤 2）、检索与问答（步骤 3）、多仓隔离（步骤 4）互不提前。
>
> **读者画像**：已完成 [00-需求分析与架构设计](00-需求分析与架构设计.md)，需要把代码库 RAG 的最小内核跑通。
>
> 「遇到阻塞？→ [教程 00-Agent基础与核心/05-RAG检索增强生成]、[教程 01-LLM基础与Prompt工程/01-Embedding原理]、[教程 15-架构师进阶/00-上下文工程 §分块]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 为什么最小 Demo 是"代码库 RAG"

代码审查、测试生成、CI 诊断都依赖**同一份代码索引**（分块 + 符号 + 检索）。先让索引与问答跑通、验证检索质量，后续迭代复用。**v1 只做**：Java 仓库扫描 → 方法边界分块 → 内存索引（倒排 + 词袋计分两路）→ RRF 融合检索 → 代码问答。

### 1.1 本节核对（迭代范围）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | v1 边界清晰 | 只做索引+问答，刻意不做审查/测试/诊断，与定位段"刻意不做"一致 |
| 2 | 与总览对接 | v1 映射到 00 §2 演进路线第 1 行（代码问答RAG），无跳跃 |

### 1.2 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的代码问答：Java 仓库扫描、方法边界分块、内存索引、混合检索问答 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单链路：`IndexLoader` → `JavaChunkIndexer` → `FtsStore` → `CodeSearchService` → `CodeQaService` |
| **上一版痛点是什么** | 无（v1 是起点，痛点是**将要暴露的**：索引只有检索没有符号图、检索只有两路） |

> **本篇的两条铁律**（贯穿全部 15 篇，详见 00 篇 §8）：
>
> ① **学习态零外部设施**：pgvector + PostgreSQL FTS、Git webhook、Jenkins API 全部是生产态蓝图——学习态索引用**进程内存**（倒排索引 + 词袋计分，方法签名即替换缝），验证只走 curl / grep 结构化日志 / `/actuator` 三出口。
>
> ② **双层落位 + 跨域纪律**：`devops/` 单包下按语义域长出目录（本篇：`index/` 公共地基域、`qa/` 消费域）；固定后缀类（`*Service`/`*Controller`/`*Config`/`*Store`）落同名目录，无后缀角色类平铺在域目录内。`index/` 是**公共地基库**——qa 对它的直依赖是 00 树背书的"地基复用"（树注：index 域 01 地基、02/03/05 复用），与"服务型语义域之间零 Java 依赖"（02 篇起贯彻）是两条不同的纪律线。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo12
> ├── ApplicationDemo12.java        # 步骤 1：启动类放包根，组件扫描覆盖 devops 全部子包
> └── devops/                       # 研发效能平台主体：v1 只长出 index（地基）与 qa（消费端）两域
>     ├── index/                    # 语义域·代码索引（01 地基，02/03/05 复用）
>     │   ├── config/
>     │   │   └── RagConfig.java            # 步骤 3：ChatClient 装配（检索装配，消费域内 config/）
>     │   ├── service/
>     │   │   └── CodeSearchService.java    # 步骤 3：两路混合检索 + RRF 融合编排
>     │   ├── store/
>     │   │   └── FtsStore.java             # 步骤 2：内存倒排索引（pgvector+FTS 学习态等价）
>     │   ├── JavaChunk.java                # 步骤 2：分块 record
>     │   ├── JavaChunkIndexer.java         # 步骤 2：方法边界分块器（启发式版）
>     │   └── IndexLoader.java              # 步骤 2：启动装载（CommandLineRunner）→ 步骤 4 整类替换（多仓）
>     └── qa/                       # 语义域·代码问答（01）：RAG 的消费端
>         ├── controller/
>         │   └── CodeQaController.java     # 步骤 3：问答端点（/demo12/qa）
>         ├── service/
>         │   └── CodeQaService.java        # 步骤 3：问答编排（检索→注入→生成→引用）
>         └── CodeAnswer.java               # 步骤 3：答案+引用 record
> ```
>
> 00 树中的 `index/service/CodeIndexService.java`（03 定义 → 05 增量）与 `index/SymbolGraph.java`（02）**本篇不出现**——零提前。


## 2. 动手前：工程基线确认（2 分钟）

工程基线 pom 按 [00 §5.1] 手写（webflux + spring-ai-starter-model-openai + actuator + lombok，BOM 2.0.0 以 import 进 dependencyManagement），`mvn clean compile` 通过即可。**本篇零新增依赖**——pgvector/JDBC/JavaParser 全部撤到「生产态升级」（§6）；本篇新增配置只有 `index.*` 两段。


## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo12.yaml`——**profile 名必须与配置文件名一致**，否则配置整份不生效（单工程多包组织最常见翻车点）。启动类正名为 `ApplicationDemo12` 放 `demo.demo12` 包根，`@SpringBootApplication` 的组件扫描才能覆盖 `devops` 全部子包（旧稿 `com.rd.devops.DevOpsPlatformApplication` 的包名/类名都不满足"启动类放包根 + 路由统一 `/demo12` 前缀"的归档口径）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo12
```

`src/main/resources/application-demo12.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo12
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo12/ApplicationDemo12.java`：

```java
package demo.demo12;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo12 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo12.class, args);
    }
}
```

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
curl -s http://localhost:8081/actuator/health
# 预期输出（actuator 在 00 §5.1 基线 pom 中）：
# {"status":"UP"...}
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo12` 与文件名 `application-demo12.yaml` 是否逐字一致；health 404 → 基线 pom 缺 `spring-boot-starter-actuator`。


### 步骤 2：分块器与内存倒排索引（index 域的地基）

**为什么**（index 域总起三问）：①这四个类是干什么的？——`JavaChunk` 是分块载体（方法边界 + 作用域元数据，代码 RAG 的胜负手：检索与引用溯源的粒度都由它决定）；`JavaChunkIndexer` 把 .java 文件切成 chunk；`FtsStore` 是内存索引（pgvector + PostgreSQL FTS 的**学习态等价物**——倒排表管"符号/关键词精确路"，全量分块遍历管"语义计分路"，方法签名即替换缝）；`IndexLoader` 在启动时把仓库灌进索引。②为什么此刻需要？——没有索引就没有问答，而分块粒度决定下游一切质量（ADR-700）。③为什么这么写？——**学习态分块器用启发式行扫描**（可见性修饰符方法签名行 → 花括号配平收块），JavaParser AST 解析是生产态能力（§6 生产态升级给真实形态并标注依赖）：分块的**元数据结构**（qualifiedName/scopeChain/repo）与**消费接口**（`chunk(file, repo)`）学习态就打全，换解析器时调用方零改动。`FtsStore` 落 `store/`（`*Store` 固定后缀），分块器与装载器是无后缀角色类平铺在域目录内。

`demo/demo12/devops/index/JavaChunk.java`：

```java
package demo.demo12.devops.index;

/** 分块：方法边界 + 作用域元数据（代码 RAG 的胜负手，非文本切块）。 */
public record JavaChunk(
        String qualifiedName,     // "com.acme.order.OrderService#checkAuth"
        String signature,         // 方法签名
        String scopeChain,        // 作用域链（package→type）
        String body,              // 方法体
        String filePath,          // 来源文件（引用溯源用）
        String repo               // 所属仓库（权限/隔离元数据）
) {}
```

`demo/demo12/devops/index/JavaChunkIndexer.java`（绿地类整类登场；学习态启发式分块，生产态换 JavaParser）：

```java
package demo.demo12.devops.index;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class JavaChunkIndexer {

    // 启发式：可见性修饰符开头、单行签名、以 { 收尾 → 视为方法起点（多行签名/接口默认方法属生产态 AST 能力）
    private static final Pattern METHOD =
            Pattern.compile("^\\s*(public|protected|private)\\s[^;{]*\\([^)]*\\)[^{]*\\{\\s*$");
    private static final Pattern METHOD_NAME = Pattern.compile("(\\w+)\\s*\\(");
    private static final Pattern TYPE = Pattern.compile(".*\\b(class|interface|record|enum)\\s+(\\w+).*");

    /** 解析一个 .java 文件，按方法边界切成 chunk。 */
    public List<JavaChunk> chunk(Path javaFile, String repo) {
        List<String> lines;
        try {
            lines = Files.readAllLines(javaFile);
        } catch (IOException e) {
            throw new UncheckedIOException("读取源码失败: " + javaFile, e);
        }
        String pkg = lines.stream().filter(l -> l.startsWith("package ")).findFirst()
                .map(l -> l.substring(8, l.length() - 1).trim()).orElse("");
        String type = lines.stream().filter(TYPE.asMatchPredicate()
                .and(l -> !l.startsWith("package "))).findFirst()
                .map(l -> l.replaceFirst(".*\\b(class|interface|record|enum)\\s+(\\w+).*", "$2"))
                .orElse("Unknown");

        List<JavaChunk> chunks = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        String signature = null;
        int depth = 0;
        for (String line : lines) {
            if (signature == null) {
                if (METHOD.matcher(line).matches()) {
                    signature = line.trim();
                    body.setLength(0);
                    depth = 0;
                }
                continue;
            }
            body.append(line).append('\n');
            depth += count(line, '{') - count(line, '}');
            if (depth == 0 && body.indexOf("{") >= 0) {
                chunks.add(new JavaChunk(pkg + "." + type + "#" + methodName(signature),
                        signature, "package:" + pkg + "/type:" + type,
                        body.toString(), javaFile.toString(), repo));
                signature = null;
            }
        }
        if (chunks.isEmpty()) {   // 兜底：无方法的文件（如纯 record）整文件一块
            chunks.add(new JavaChunk(pkg + "." + type, type,
                    "package:" + pkg, String.join("\n", lines), javaFile.toString(), repo));
        }
        return chunks;
    }

    private static int count(String s, char c) {
        return (int) s.chars().filter(x -> x == c).count();
    }

    private static String methodName(String signature) {
        Matcher m = METHOD_NAME.matcher(signature);
        String last = "";
        while (m.find()) {
            last = m.group(1);   // 最后一个标识符=方法名（重载/参数列表里的类型名都被跳过）
        }
        return last;
    }
}
```

`demo/demo12/devops/index/store/FtsStore.java`（绿地类整类登场）：

```java
package demo.demo12.devops.index.store;

import demo.demo12.devops.index.JavaChunk;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 内存倒排索引：pgvector + PostgreSQL FTS 的学习态等价物（方法签名即替换缝）。 */
@Component
public class FtsStore {

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");

    private final Map<String, JavaChunk> chunks = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> inverted = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();

    /** 入库一个分块：存原文 + 建倒排（标识符驼峰拆词）。 */
    public String add(JavaChunk chunk) {
        String id = "c-" + seq.incrementAndGet();
        chunks.put(id, chunk);
        for (String t : tokenize(chunk.qualifiedName() + " " + chunk.body())) {
            inverted.computeIfAbsent(t, k -> ConcurrentHashMap.newKeySet()).add(id);
        }
        return id;
    }

    /** 词汇路检索：查询词的倒排命中数降序（符号/关键词精确匹配）。 */
    public List<JavaChunk> searchLexical(String query, String repo, int topK) {
        List<String> tokens = tokenize(query);
        return chunks.entrySet().stream()
                .filter(e -> repo.equals(e.getValue().repo()))
                .map(e -> Map.entry(e.getKey(), tokens.stream()
                        .filter(t -> inverted.getOrDefault(t, Set.of()).contains(e.getKey())).count()))
                .filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(topK)
                .map(e -> chunks.get(e.getKey()))
                .toList();
    }

    /** 全量分块（语义路计分的遍历源；生产态 = pgvector HNSW 近似检索）。 */
    public List<JavaChunk> all(String repo) {
        return chunks.values().stream()
                .filter(c -> repo.equals(c.repo()))
                .collect(Collectors.toList());
    }

    /** 分词：标识符按驼峰拆分 + 小写（OrderService→order/service）；中文是 pgvector 语义路的职责。 */
    static List<String> tokenize(String text) {
        return TOKEN.matcher(text).results().map(MatchResult::group)
                .flatMap(w -> splitCamel(w).stream())
                .filter(w -> w.length() > 1)
                .toList();
    }

    private static List<String> splitCamel(String word) {
        return List.of(word.split("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])"))
                .stream().map(String::toLowerCase).collect(Collectors.toList());
    }
}
```

在 `src/main/resources/application-demo12.yaml` **末尾追加**：

```yaml
index:
  repo-root: /tmp/demo12-sample-repo/core   # ★ 本步新增：待索引仓库路径（步骤 4 将整段替换为多仓映射）
  repo-name: core
```

**材料——建一个心算可核的样例仓**（两个文件、三个方法，步骤 3/4 的检索判据全部锚在它上面）：

```bash
mkdir -p /tmp/demo12-sample-repo/core/src/com/acme/order /tmp/demo12-sample-repo/core/src/com/acme/payment
cat > /tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java <<'EOF'
package com.acme.order;

public class OrderService {

    public boolean checkAuth(String userId) {
        return userId != null && userId.startsWith("u-");
    }

    public String createOrder(String userId, String sku) {
        return "order-" + userId + "-" + sku;
    }
}
EOF
cat > /tmp/demo12-sample-repo/core/src/com/acme/payment/PaymentService.java <<'EOF'
package com.acme.payment;

public class PaymentService {

    public String refund(String orderId) {
        return "refund-" + orderId;
    }
}
EOF
```

`demo/demo12/devops/index/IndexLoader.java`（绿地类整类登场；验证出口 = `INDEX|` 结构化日志行）：

```java
package demo.demo12.devops.index;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** 启动装载：扫描 Java 仓库 → 分块 → 入倒排索引（ETL）。 */
@Component
public class IndexLoader implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(IndexLoader.class);

    private final JavaChunkIndexer indexer;
    private final FtsStore fts;

    @Value("${index.repo-root}")
    private String repoRoot;

    @Value("${index.repo-name:core}")
    private String repoName;

    public IndexLoader(JavaChunkIndexer indexer, FtsStore fts) {
        this.indexer = indexer;
        this.fts = fts;
    }

    @Override
    public void run(String... args) throws Exception {
        List<JavaChunk> chunks;
        try (Stream<Path> walk = Files.walk(Path.of(repoRoot))) {
            chunks = walk.filter(p -> p.toString().endsWith(".java"))
                    .flatMap(p -> indexer.chunk(p, repoName).stream())
                    .toList();
        }
        chunks.forEach(fts::add);
        log.info("INDEX|loaded repo={} chunks={}", repoName, chunks.size());
    }
}
```

**✅ 立即验证**（重启应用，样例仓在启动时装载）：

```bash
mvn spring-boot:run
# 启动日志 grep：
# 预期输出（OrderService 两个方法 + PaymentService 一个方法 = 3 块）：
# INDEX|loaded repo=core chunks=3
```

失败排查：`chunks=0` → `repo-root` 路径不存在或没有 .java 文件（`Files.walk` 不报错只返回空流）；日志无 INDEX 行 → `IndexLoader` 没被扫到（启动类是否在 `demo.demo12` 包根）。


### 步骤 3：两路混合检索 + 问答闭环（RRF 融合与引用溯源）

**为什么**（index 检索 + qa 域总起三问）：①`CodeSearchService` 是干什么的？——把"词汇路（倒排精确，管符号名命中）"与"语义路（词袋余弦计分，pgvector 向量检索的**学习态等价物**）"两路结果按 **RRF（Reciprocal Rank Fusion）** 融合成一个排序；`RagConfig` 装配平台 `ChatClient` 单例（构建一次全部问答复用）；qa 域三件（`CodeAnswer`/`CodeQaService`/`CodeQaController`）把"检索→注入→生成→引用溯源"编成端点。②为什么此刻需要？——索引（步骤 2）只有被检索消费才产生价值，而问答是检索最直接的验收出口。③为什么这么写？——**RRF 只看排名不看分数量纲**：倒排命中数与余弦分数不可比，但"第 k 名贡献 1/(60+k)"对两路公平，生产态换成向量距离后公式不变；**检索不到就诚实拒答**（返回"未检索到"而不是让 LLM 裸答）——RAG 的幻觉防线在检索层不在生成层；**检索与 LLM 调用同放进 `boundedElastic`**（`Mono.fromCallable` 包住整段——若只包 LLM、检索留在 EventLoop，大索引扫描照样卡住响应式线程）。`qa` 对 `index` 的直依赖是 00 树背书的"地基复用"（§1.2 铁律②），`CodeQaController` 落 `qa/controller/`、路由 `/demo12/qa`。

```mermaid
flowchart LR
    Q["用户问题"] --> LEX["词汇路<br/>倒排精确（符号名）"]
    Q --> SEM["语义路<br/>词袋余弦计分<br/>（pgvector 学习态等价）"]
    LEX --> RRF["RRF 融合排序"]
    SEM --> RRF
    RRF -->|"有命中"| GEN["LLM 注入上下文生成"]
    RRF -->|"零命中"| DENY["诚实拒答（禁裸答幻觉）"]
    GEN --> ANS["CodeAnswer + 引用溯源"]
    DENY --> ANS
```

`demo/demo12/devops/index/config/RagConfig.java`（消费域内 `config/`；学习态只装配模型参数，声明式 RAG Advisor 是生产态，§6）：

```java
package demo.demo12.devops.index.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RagConfig {

    /** 平台唯一 ChatClient：模型参数来自 application-demo12.yaml，构建一次、全部问答复用。 */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("你是研发效能平台的代码助手，依据给定代码片段回答，引用来源必须是 file_path 或 file:line。")
                .build();
    }
}
```

`demo/demo12/devops/index/service/CodeSearchService.java`（绿地类整类登场；单实现直接写类）：

```java
package demo.demo12.devops.index.service;

import demo.demo12.devops.index.FtsStore;
import demo.demo12.devops.index.JavaChunk;

import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class CodeSearchService {

    private static final int RRF_K = 60;               // RRF 恒定秩常数
    private static final double LEXICAL_WEIGHT = 0.4;  // 词汇路权重；语义路 = 1 - 0.4

    private final FtsStore fts;

    public CodeSearchService(FtsStore fts) {
        this.fts = fts;
    }

    /** 两路混合检索（v1：倒排精确 + 词袋计分，v2 加符号图）。返回按 RRF 分数降序的命中。 */
    public List<CodeHit> search(String query, String repo, int topK) {
        List<JavaChunk> lexical = fts.searchLexical(query, repo, topK);
        List<JavaChunk> semantic = scoreSemantic(query, repo, topK);
        Map<String, Double> scores = new HashMap<>();
        Map<String, JavaChunk> byId = new HashMap<>();
        rankInto(lexical, scores, byId, 1.0 - LEXICAL_WEIGHT);
        rankInto(semantic, scores, byId, LEXICAL_WEIGHT);
        return scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(topK)
                .map(e -> {
                    JavaChunk c = byId.get(e.getKey());
                    return new CodeHit(e.getKey(), c.body(), c.filePath(), c.qualifiedName(), e.getValue());
                })
                .toList();
    }

    /** RRF：第 i 名贡献 weight/(RRF_K+i+1)，只看排名不看分数量纲——换路公式不变。 */
    private void rankInto(List<JavaChunk> ranked, Map<String, Double> scores,
                          Map<String, JavaChunk> byId, double weight) {
        for (int i = 0; i < ranked.size(); i++) {
            JavaChunk c = ranked.get(i);
            scores.merge(c.qualifiedName() + "@" + c.filePath(), weight / (RRF_K + i + 1), Double::sum);
            byId.putIfAbsent(c.qualifiedName() + "@" + c.filePath(), c);
        }
    }

    /** 语义路学习态：词袋余弦计分（pgvector 向量检索的等价物，方法签名即替换缝）。 */
    private List<JavaChunk> scoreSemantic(String query, String repo, int topK) {
        Map<String, Long> q = bag(FtsStore.tokenize(query));
        return fts.all(repo).stream()
                .sorted(Comparator.comparingDouble((JavaChunk c) ->
                        cosine(q, bag(FtsStore.tokenize(c.qualifiedName() + " " + c.body())))).reversed())
                .limit(topK)
                .toList();
    }

    private double cosine(Map<String, Long> a, Map<String, Long> b) {
        long dot = 0;
        double na = 0;
        double nb = 0;
        for (var e : a.entrySet()) {
            na += (double) e.getValue() * e.getValue();
        }
        for (var e : b.entrySet()) {
            nb += (double) e.getValue() * e.getValue();
            dot += a.getOrDefault(e.getKey(), 0L) * e.getValue();
        }
        return na == 0 || nb == 0 ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private Map<String, Long> bag(List<String> tokens) {
        return tokens.stream().collect(Collectors.groupingBy(t -> t, Collectors.counting()));
    }

    /** 检索命中：content + 溯源元数据（file_path/qualified_name）+ RRF 融合分。 */
    public record CodeHit(String id, String content, String filePath, String qualifiedName, double score) {}
}
```

`demo/demo12/devops/qa/CodeAnswer.java`：

```java
package demo.demo12.devops.qa;

import java.util.List;

/** 代码问答结果：answer + 引用溯源（file_path 列表）。 */
public record CodeAnswer(String answer, List<String> references) {}
```

`demo/demo12/devops/qa/service/CodeQaService.java`（绿地类整类登场）：

```java
package demo.demo12.devops.qa.service;

import demo.demo12.devops.index.CodeSearchService;
import demo.demo12.devops.qa.CodeAnswer;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/** 问答编排：混合检索 → 上下文注入 → LLM 生成带引用溯源的答案。 */
@Service
public class CodeQaService {

    private final ChatClient chatClient;
    private final CodeSearchService codeSearch;

    public CodeQaService(ChatClient chatClient, CodeSearchService codeSearch) {
        this.chatClient = chatClient;
        this.codeSearch = codeSearch;
    }

    public Mono<CodeAnswer> ask(String question, String repo) {
        // 检索与 LLM 同进 boundedElastic：EventLoop 上禁 block（WebFlux 铁律），扫描大索引同样不能占它
        return Mono.fromCallable(() -> {
            List<CodeSearchService.CodeHit> hits = codeSearch.search(question, repo, 5);
            if (hits.isEmpty()) {   // 诚实降级：检索不到就明说，禁止无上下文裸答（幻觉防线在检索层）
                return new CodeAnswer("未检索到与问题相关的代码片段，请确认 repo 与关键词。", List.of());
            }
            String answer = chatClient.prompt()
                    .system("你是资深 Java 工程师，只依据给定代码片段回答；引用来源必须是片段的 file_path。")
                    .user("问题：" + question + "\n\n代码片段：\n" + hitsToPrompt(hits))
                    .call()
                    .content();   // ★ 本步修改：原为 entity(String.class)——拿纯文本用 content()；entity() 是结构化绑定入口（会向提示词注入 JSON 格式指令并反序列化），拿 String.class 凑数既污染提示词又多绕一道转换
            return new CodeAnswer(answer,
                    hits.stream().map(CodeSearchService.CodeHit::filePath).distinct().toList());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private String hitsToPrompt(List<CodeSearchService.CodeHit> hits) {
        StringBuilder sb = new StringBuilder();
        for (CodeSearchService.CodeHit hit : hits) {
            sb.append("--- 来源: ").append(hit.filePath())
              .append("（").append(hit.qualifiedName()).append("）\n")
              .append(hit.content()).append("\n\n");
        }
        return sb.toString();
    }
}
```

`demo/demo12/devops/qa/controller/CodeQaController.java`（薄壳：只转发）：

```java
package demo.demo12.devops.qa.controller;

import demo.demo12.devops.qa.CodeAnswer;
import demo.demo12.devops.qa.CodeQaService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo12/qa")
public class CodeQaController {

    private final CodeQaService codeQa;

    public CodeQaController(CodeQaService codeQa) {
        this.codeQa = codeQa;
    }

    @GetMapping
    public Mono<CodeAnswer> ask(@RequestParam String question, @RequestParam String repo) {
        return codeQa.ask(question, repo);
    }
}
```

**✅ 立即验证**（重启应用 → 问一个样例仓里能对上符号的问题）：

```bash
curl -s "http://localhost:8081/demo12/qa?question=OrderService+checkAuth&repo=core"
# 预期输出（answer 措辞因模型而异；判据 = references 含 OrderService.java）：
# {"answer":"鉴权逻辑在 checkAuth 方法：校验 userId 非空且以 u- 开头……","references":["/tmp/demo12-sample-repo/core/src/com/acme/order/OrderService.java"]}

curl -s "http://localhost:8081/demo12/qa?question=quantum+entanglement&repo=core"
# 预期输出（零命中 → 诚实拒答，不裸答）：
# {"answer":"未检索到与问题相关的代码片段，请确认 repo 与关键词。","references":[]}
```

失败排查：`references` 为空但代码确实存在 → 分词没对上（`tokenize` 只拆 ASCII 标识符，问题里要带符号名如 `checkAuth`；中文语义检索是 pgvector 生产态的职责）；500 且日志有 `NoSuchBeanDefinitionException ChatClient` → `RagConfig` 没被扫到或 `DEEPSEEK_API_KEY` 未 export。


### 步骤 4：多仓装载与 repo 隔离（跨仓不可见）

**为什么**：真实平台索引 500+ 仓库，**repo 元数据是权限与隔离的锚点**（08 篇私有代码安全的 pre-filter 底座）——`core` 仓的检索绝不能泄漏 `lab` 仓的代码。学习态把这个隔离做成**可 curl 验证的硬判据**：装载器从单仓（`@Value` 两字段）换成**多仓映射**（`index.repos` 仓名→路径，SpEL 解析），检索按 `repo` 过滤；先删 `repo` 参数之外的一切鉴权复杂度，让"越仓不可见"这一个小判据立住。本步只有 `IndexLoader` 一个既有类变化（整类替换）与 yaml 一行替换——分块器/索引/检索/问答全部零改动，这正是"元数据 v1 就打全"的红利。

`demo/demo12/devops/index/IndexLoader.java` **整类替换为**：

```java
package demo.demo12.devops.index;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** 启动装载：多仓扫描 → 分块 → 入倒排索引（ETL）。 */
@Component
public class IndexLoader implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(IndexLoader.class);

    private final JavaChunkIndexer indexer;
    private final FtsStore fts;
    private final Map<String, String> repos;   // ★ 本步新增：多仓配置绑定（原为 repo-root/repo-name 单仓两字段）

    // ★ 本步修改：构造器追加 repos 参数——SpEL 的 #{${index.repos}} 先取配置字符串再按 JSON 形态解析成 Map
    public IndexLoader(JavaChunkIndexer indexer, FtsStore fts,
                       @Value("#{${index.repos}}") Map<String, String> repos) {
        this.indexer = indexer;
        this.fts = fts;
        this.repos = repos;
    }

    @Override
    public void run(String... args) throws Exception {
        for (var e : repos.entrySet()) {   // ★ 本步修改：原为单仓装载一次——改为遍历多仓逐个装载
            load(e.getKey(), Path.of(e.getValue()));
        }
    }

    private void load(String repo, Path root) throws Exception {
        List<JavaChunk> chunks;
        try (Stream<Path> walk = Files.walk(root)) {
            chunks = walk.filter(p -> p.toString().endsWith(".java"))
                    .flatMap(p -> indexer.chunk(p, repo).stream())
                    .toList();
        }
        chunks.forEach(fts::add);
        log.info("INDEX|loaded repo={} chunks={}", repo, chunks.size());
    }
}
```

在 `src/main/resources/application-demo12.yaml` 把 `index:` 段**整段替换为**：

```yaml
index:
  repos: '{"core":"/tmp/demo12-sample-repo/core","lab":"/tmp/demo12-sample-repo/lab"}'   # ★ 本步修改：原为 repo-root/repo-name 单仓两行——改为仓名→路径映射（SpEL 解析）
```

**材料——再建一个 lab 仓**（与 core 无共享符号，隔离判据用它）：

```bash
mkdir -p /tmp/demo12-sample-repo/lab/src/com/acme/lab
cat > /tmp/demo12-sample-repo/lab/src/com/acme/lab/ExperimentService.java <<'EOF'
package com.acme.lab;

public class ExperimentService {

    public String alphaBlend(String base, String overlay) {
        return "blend-" + base + "-" + overlay;
    }
}
EOF
```

**✅ 立即验证**（重启应用，多仓装载 + 隔离判据）：

```bash
# ① 两仓都装载
# 启动日志 grep INDEX| 预期输出（core 3 块 + lab 1 块）：
# INDEX|loaded repo=core chunks=3
# INDEX|loaded repo=lab chunks=1

# ② lab 的符号在 core 不可见（跨仓不可见 = 结构性隔离，不是"提示词求它别答"）
curl -s "http://localhost:8081/demo12/qa?question=alphaBlend&repo=core"
# 预期输出：
# {"answer":"未检索到与问题相关的代码片段，请确认 repo 与关键词。","references":[]}

# ③ 切到 lab 仓即可命中
curl -s "http://localhost:8081/demo12/qa?question=alphaBlend&repo=lab"
# 预期输出（references 含 ExperimentService.java）：
# {"answer":"alphaBlend 在 ExperimentService……","references":["/tmp/demo12-sample-repo/lab/src/com/acme/lab/ExperimentService.java"]}
```

失败排查：② 却命中了 → `searchLexical`/`all` 的 repo 过滤漏写（`FtsStore` 两处 `filter` 都在）；启动只有一行 INDEX → `index.repos` 的 JSON 串没被 SpEL 解析成两个键（检查引号与逗号）。


### 步骤 5：验收矩阵与全篇回归（接口化收口）

**为什么**：验收不写"感觉能跑"，每项锚定一个可重复执行的出口。重启应用（多仓自动装载），下面的命令序列就是 v1 全部验收项的接口证明：

| # | 验收项 | 标准（学习态判据） | 验证出口 |
|---|--------|-------------------|---------|
| 1 | 索引完整 | 两仓 4 个文件全部入库：`INDEX\|loaded repo=core chunks=3` 与 `repo=lab chunks=1` | 启动日志 grep `INDEX\|`（步骤 2/4） |
| 2 | 分块正确 | 按方法边界切分（OrderService 恰 2 块，无跨方法拼接） | 同上 chunks 数 + 步骤 3 引用的 qualifiedName |
| 3 | 混合检索 | 符号名问题命中预期方法（`OrderService+checkAuth` → checkAuth 块） | 步骤 3 curl ① |
| 4 | 引用溯源 | 问答 100% 带 file_path 引用；零命中诚实拒答不裸答 | 步骤 3 curl ①/② |
| 5 | 权限隔离 | repo 元数据过滤：`alphaBlend&repo=core` 零命中、`repo=lab` 命中 | 步骤 4 curl ②/③ |

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `grep -rn "com.rd.devops\|DevOpsPlatformApplication\|/api/v1" demo/ src/main/resources/` 零命中（旧包名/旧启动类/旧路由清零）
- [ ] `grep -rn "@Test\|junit" demo/` 零命中（验证只走 curl / grep 日志 / actuator 三出口）
- [ ] `grep -rn "ThreadLocal" demo/` 零命中；检索与 LLM 调用都在 `boundedElastic` 上（`CodeQaService` 的 `subscribeOn`）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾、业务编排类以 `Service` 结尾、装配类以 `Config` 结尾、索引存储以 `Store` 结尾；所有端点带 `/demo12` 前缀
- [ ] 代码零手写 JSON 字符串（载荷全 record 序列化；curl 命令里的 JSON 不受限）

**全篇回归**（改动任何类后重跑）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 重启 + 步骤 2/4 日志 grep | 两仓 chunks 数与上文逐字一致 |
| 2 | 步骤 3/4 四条 curl 重放 | 命中/拒答判据全部保持 |
| 3 | 新增一个方法到样例仓再重启 | chunks 数 +1，新方法名可被检索命中 |

失败排查：回归 2 判据漂移 → 检查 `FtsStore` 分词或 `RRF_K`/权重是否被改动（这两处是排序稳定性的锚）。


## 4. v1 的痛点（演进的真实驱动力）

代码问答跑通了，但**代码审查暴露短板**：PR 审查靠人肉，漏掉安全/性能问题；而直接用 LLM 审 PR 误报率高（Copilot ~33% 误报）。**需要"静态层先行 + LLM 语义层"的两级审查流水线**——同时索引侧要补**符号调用图**（审查上下文拼装的原料）。→ [02-代码审查Agent.md](02-代码审查Agent.md)

> 本节核对（一句话）：v1 的痛点（审查靠人肉 + LLM 误报高）与下一迭代 [02] 的"静态层先行 + SymbolGraph"方案一一对应，痛点不被搁置即 PASS。


## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-700（最小 Demo） | 代码索引用方法边界分块 + 混合检索（倒排精确 + 语义计分，RRF 融合） | 代码 RAG 是"解析问题非检索问题"；索引质量决定审查/测试/诊断下游质量；v1 先建两路，v2 加符号图 |

> 本节核对（一句话）：ADR-700 在代码有双落点（`JavaChunkIndexer` 分块 + `CodeSearchService` RRF），编号段与 00 预录 701+ 衔接（[13-ADR架构决策记录] 存在 ADR-700）。


## 6. 生产态升级（学习态不落地，替换缝 = 方法签名）

| 学习态形态 | 生产态形态 | 替换缝 / 依赖 |
|-----------|-----------|--------------|
| `JavaChunkIndexer` 启发式行扫描 | **JavaParser AST 解析**（`CompilationUnit.findAll(MethodDeclaration)`，注释/字符串免疫、多行签名支持） | 「需在 pom.xml 添加依赖」`com.github.javaparser:javaparser-core`（版本以中央仓库最新稳定为准，**本地未下载未实证**）；替换缝 = `chunk(Path, String)` 签名不变 |
| `FtsStore` 内存倒排 + 词袋余弦 | **pgvector HNSW 向量检索 + PostgreSQL FTS**（`CREATE EXTENSION vector`；`code_chunk` 表 + `hnsw (embedding vector_cosine_ops)` + `gin (to_tsvector(...))` 双索引；embedding 列由 Spring AI `PgVectorStore` 自动管理） | 「需在 pom.xml 添加依赖」`spring-ai-starter-vector-store-pgvector` + `spring-boot-starter-jdbc` + `org.postgresql:postgresql`；替换缝 = `searchLexical/all` 两方法换成 `VectorStore.similaritySearch(SearchRequest...)`（`filterExpression("repo == '...'")` 元数据 pre-filter 防跨仓泄漏） |
| `CodeQaService` 显式检索注入 | **声明式 RAG**：`QuestionAnswerAdvisor.builder(vectorStore).searchRequest(...)` 挂为默认 Advisor | 真实包路径 `org.springframework.ai.chat.client.advisor.vectorstore`；「需在 pom.xml 添加依赖」`org.springframework.ai:spring-ai-vector-store-advisor`（2.0.0 起模块改名，老坐标 `spring-ai-advisors-vector-store` 已不存在），版本走 `spring-ai-bom` |
| 规模口径：样例仓 4 文件 / 5 问题抽检 | **200 万行核心仓索引完成；20 个典型问题 Recall@5 ≥ 85%（人工标注）** | 检索质量是数据工程问题，学习态不承载规模口径 |

> 生产态三块共用同一批**元数据纪律**（repo/file_path/qualified_name 进 Document metadata）——这就是"元数据 v1 就打全，换存储调用方零改动"的兑现点。


## 7. 总结

v1 用完整可手写代码立住了代码库 RAG 地基：`JavaChunkIndexer` 做方法边界分块（胜负手；生产态换 JavaParser）、`FtsStore` 内存倒排承载词汇路（pgvector+FTS 学习态等价）、`CodeSearchService` 用 RRF 融合两路（只看排名不看量纲，换路公式不变）、`CodeQaService` 注入上下文生成带引用溯源的答案（零命中诚实拒答）。**所有 Spring AI API 均按 [教程 23-SpringAI2-API基准] 书写**（`ChatClient.Builder`、`.call().content()` 拿纯文本（`entity()` 是结构化绑定入口，不拿 `String.class` 凑数）、`Mono.fromCallable + boundedElastic`）。

> 本节核对（一句话）：四行总结分别对应 §3 步骤 2（分块/索引）、步骤 3（RRF/问答）、步骤 4（repo 隔离），与正文口径一致即 PASS。
