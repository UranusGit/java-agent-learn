# 项目 00：智能客服系统 — 03-RAG 知识库

> **定位**：为客服 Agent 接入「知识库检索增强」（RAG）——把产品手册灌进向量库，让 Agent 回答**手册里有、FAQ 工具没有**的长尾问题。**本篇组织 = 步骤流**：4 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出 + 一行失败排查，内联在本步），抄完一步、跑一步、看到效果。
>
> **学习态口径（全项目统一，能晚则晚）**：本篇**不引入 PGVector、不接真实嵌入模型**——向量库用 Spring AI 官方进程内实现 `SimpleVectorStore`（2.0.0 本地 jar 实证存在），嵌入模型用**维度化确定式教学替身**（零 Key 零网络）。PGVector 与真实嵌入模型的完整知识全部保留在 [§5 生产态升级]，届时标注「需在 pom.xml 中添加依赖」。
>
> **读者画像**：已完成工具集成（02 篇），准备让 Agent 具备「读过产品手册」能力的开发者。
>
> **前置阅读**：[02-工具集成]（本篇假设 02 篇终点已就绪：`config/ChatClientConfig` 挂着 `queryFaq`/`queryOrder` 两个工具，`/demo00/chat` 可用）。
>
> **关联教程**：[教程 00-Agent基础与核心/05-RAG检索增强生成 检索增强生成]、[教程 00-Agent基础与核心/06-向量数据库选型]、[教程 05-SpringAI核心机制/02-Advisor链与拦截器 §Advisor 原理]、[教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor]；API 真实性以 [教程 23-SpringAI2-API基准] 为准——本篇全部 Spring AI 元素均按本地 2.0.0 jar javap 实证书写。


## 1. 本篇目标：从「会做事」到「读过手册」

### 1.1 四问（本迭代）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 产品手册知识问答：文档 ETL 入库（切分→向量化→存储）、相似检索、`QuestionAnswerAdvisor` 把检索资料自动注入对话 |
| **影响了哪些模块** | 新增 `rag/`（`HashEmbeddingModel`/`RagConfig`/`KnowledgeBase`）、`controller/RagController`（入库与检索调试端点）；增量替换 `config/ChatClientConfig`（挂 RAG Advisor + System Prompt 升级）；`service/`、`tool/` **零改动** |
| **架构如何演进** | 预置 FAQ 工具 → RAG 检索注入：检索能力以 **Advisor 横切**方式挂上 ChatClient，业务代码不感知；工具管「实时数据」、RAG 管「私有知识」，双通道互补 |
| **上一版痛点是什么** | 02 后 FAQ 工具两个硬伤：① 只能回答预置的 3 条；② 产品手册几百页无法全塞进 Prompt，长尾问题（手册有、FAQ 没有）答不了 |

### 1.2 学习态两条设计裁定（先想清楚再动手）

**裁定一：向量库用 `SimpleVectorStore`（进程内），PGVector 推迟到生产态。** 三问作答：① 它是干什么的——Spring AI 官方内置的内存向量库，`add`/相似检索全在 JVM 内完成，接口与 PGVector 完全一致（都是 `VectorStore` 接口）；② 为什么此刻用它——学习态铁律「重中间件能晚则晚」：PGVector 要装 Postgres 实例、配 datasource、对齐嵌入维度，这些运维成本会淹没「检索注入对话」这个本篇真正的主线；③ 为什么这么写——`SimpleVectorStore` 与 PGVector 实现的是**同一个接口**，本篇写的 `KnowledgeBase`/`QuestionAnswerAdvisor` 代码一行不改就能切到 PGVector（生产态只换一个 Bean 定义 + 配置，见 §5.2），这就是面向接口编程的红利。

**裁定二：嵌入模型用确定式教学替身（`HashEmbeddingModel`），显式标注。** 真实嵌入模型要么要 API Key（DeepSeek/OpenAI 的 embeddings 端点），要么要本地部署（bge 系列）；教学替身把文本的「字符二元组」哈希进 64 维定长向量——**同文本必得同向量（幂等可复现）、零网络零 Key**。它的能力边界必须说透：只有**字面相似**信号（问题与手册块用词重叠越多，余弦越高），**没有语义泛化**（「退款」和「退货」在它眼里毫无关联）。本篇 §4 会用实测分数让你亲眼看到这个边界——这正是理解「生产态为什么要花钱接真实嵌入模型」的最直观教材。

> 两个替身决策都有实证支撑（铁律 0）：`SimpleVectorStore` 与其 Builder、`EmbeddingModel` 接口的抽象方法集、`TokenTextSplitter` 的 Builder 方法名，均按本地 `/Volumes/data/software/maven/repository` 的 2.0.0 jar javap 实证；§4 的全部检索分数来自用**同一份语料、同一套算法**实跑本地 jar 的真实输出，不是估算。

### 1.3 RAG 是怎么进对话的（Advisor 横切，业务层零改动）

挂上 `QuestionAnswerAdvisor` 之后，一次对话请求的完整旅程（对照 02 篇的时序图，多出的环节在 Advisor 层）：

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatController
    participant S as ChatService
    participant Q as QuestionAnswerAdvisor
    participant K as KnowledgeBase/SimpleVectorStore
    participant H as HashEmbeddingModel
    participant T as 工具（queryFaq/queryOrder）
    participant L as DeepSeek LLM

    U->>C: POST /demo00/chat（问题）
    C->>S: chat(ChatRequest)
    S->>Q: prompt 组装时 Advisor 链拦截
    Q->>H: 问题向量化（EMBED 日志行）
    H-->>Q: 64 维向量
    Q->>K: similaritySearch（topK=3，阈值过滤）
    K-->>Q: 命中的手册块（含相似度分数）
    Q->>L: 增强后的 Prompt（问题 + 检索资料注入）
    alt 需要实时数据
        L->>T: 工具调用请求
        T-->>L: 工具结果
    end
    L-->>S: 回答（优先依据检索资料）
    S-->>U: 完整回复
```

三个关键认知：① **检索发生在模型调用之前**——`QuestionAnswerAdvisor` 是 `BaseAdvisor` 实现（javap 实证：`before` 检索注入 / `after` 回写 `RETRIEVED_DOCUMENTS`），挂在 ChatClient 的 `defaultAdvisors` 上所有调用自动生效；② **阻塞安全**——检索是同步调用，但 01 篇已把整个 `call()` 收敛到 `boundedElastic`，Advisor 在同一条调用链上执行，天然不占 EventLoop；③ **调试端点是独立观察出口**——`/demo00/rag/search` 让你在对话之外直接看「检索到底命中了什么、分数多少」，这是排查「答不对」时的第一现场（铁律六之一：内部状态先给接口可观察出口）。

### 1.4 本篇结束时的结构（只新增 `rag/` 三件 + 1 个 Controller + 1 次配置替换）

```
demo.demo/
├── ApplicationDemo00.java        # 01·步1：全项目唯一 main（已有，不动）
├── controller/
│   ├── ChatController.java       # 01：对话双端点（已有，不动）
│   └── RagController.java        # ★ 步1：GET /demo00/rag/search 检索预览；步2 增 POST /demo00/rag/ingest 入库
├── service/                      # 01：ChatService/AgentEvent（已有，不动——RAG 经 Advisor 横切注入，业务层零改动）
├── config/
│   └── ChatClientConfig.java     # 01/02 引入；步3 整类替换：挂 QuestionAnswerAdvisor + System Prompt 升级
├── tool/                         # 02：FaqQueryTool/OrderQueryTool 等（已有，不动——工具与 RAG 双通道互补）
├── rag/                          # ★ 本篇新增：RAG 能力目录（ETL 入库与检索装配，用到才建，铁律五）
│   ├── HashEmbeddingModel.java   # 步1：嵌入模型教学替身（确定式哈希向量，能力边界显式标注）
│   ├── RagConfig.java            # 步1：vectorStore Bean（进程内向量库）；步2 增 tokenTextSplitter Bean
│   └── KnowledgeBase.java        # 步1：检索门面（search）；步2 增语料常量与 ingest 入库方法
└── model/                        # 01：ChatRequest record（已有，不动）
```

> 02 篇的配置类在 01 篇叫 `ChatConfig`，02 篇已演化为 `ChatClientConfig`——本篇按 02 篇终态书写；若你的工程仍叫 `ChatConfig`，保持你的类名即可，替换内容一致。


## 2. 步骤流（抄一步、跑一步）

### 步骤 1：进程内向量库最小闭环（替身嵌入 + SimpleVectorStore + 检索预览端点）

**为什么（三问）**：

① **它们是干什么的**——`HashEmbeddingModel` 把任意文本变 64 维定长向量（`VectorStore` 检索时用余弦相似度比较向量）；`RagConfig` 装配进程内向量库 Bean；`KnowledgeBase` 是检索门面（把 `VectorStore` 的返回映射成简单 record）；`RagController` 是检索调试端点。
② **为什么此刻需要**——本步先把「文本进 → 向量出 → 可检索」的最小链路跑通并用 curl 验证；没有这条链路，后面任何入库与对话注入都是盲跑。四个类同一步出现因为互为消费方（Controller 消费 KnowledgeBase、KnowledgeBase 消费 VectorStore、VectorStore 消费 EmbeddingModel）。
③ **为什么这么写**——三个实证过的坑直接规避：
   - **坑 1（爆栈）**：`EmbeddingModel` 接口的 `embed(String)` 是 **default 方法且默认实现转手调 `call()`**（javap 实证）。替身的 `call()` 若直接调 `embed(String)`，两者互相调用无限递归 `StackOverflowError`——所以核心算法抽成 `embedCore`，三个入口各自调它。
   - **坑 2（Bean 冲突）**：`spring-ai-starter-model-openai` 的自动配置已注册 OpenAI 嵌入模型 Bean，且其 `@ConditionalOnMissingBean` 按 **`OpenAiEmbeddingModel` 类型**退让（javap 实证）——我们的替身是 `EmbeddingModel` 类型，不会让它退让，容器里会出现**两个** `EmbeddingModel`。替身必须标 `@Primary`，否则 `SimpleVectorStore.builder(EmbeddingModel)` 注入点歧义、启动直接失败。
   - **坑 3（多态序列化）**：`Document` 是复杂 SDK 对象，调试端点不直接返回它——映射成自有的 `Hit` record（来源/分数/正文预览），序列化零意外，分数顺手取整到 4 位（调试输出人类可读，也是工具返回值工程同一纪律）。

`demo/demo00/rag/HashEmbeddingModel.java`（新建 `rag/` 目录；**教学替身**：无语义泛化能力，生产态换真实嵌入模型见 §5.1）：

```java
package demo.demo.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 嵌入模型教学替身：字符二元组（bigram）词袋哈希进 64 维定长向量，L2 归一化。
 * 确定式（同文本必得同向量）、零网络零 Key；只有字面相似信号、无语义泛化——生产态换真实嵌入模型（§5.1）。
 * EMBED 日志行是全篇的检索观察出口：它出现 = 有人向这条链路要了向量（入库或检索）。
 */
@Primary
@Component
public class HashEmbeddingModel implements EmbeddingModel {

    private static final Logger log = LoggerFactory.getLogger(HashEmbeddingModel.class);

    public static final int DIM = 64;

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> texts = request.getInstructions();
        List<Embedding> embeddings = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            embeddings.add(new Embedding(embedCore(texts.get(i)), i));
        }
        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        return embedCore(document.getText());
    }

    /** ⚠ 必须覆写：接口的 default embed(String) 默认转手调 call()，不覆写将与 call() 互相调用爆栈。 */
    @Override
    public float[] embed(String text) {
        return embedCore(text);
    }

    /** bigram 词袋 → 定长向量：同文本同向量（幂等），字面重叠越多余弦越高。 */
    private float[] embedCore(String text) {
        float[] vector = new float[DIM];
        String normalized = text.replaceAll("\\s+", "");
        for (int i = 0; i < normalized.length() - 1; i++) {
            int bucket = Math.floorMod(normalized.substring(i, i + 2).hashCode(), DIM);
            vector[bucket] += 1f;
        }
        float norm = 0f;
        for (float v : vector) {
            norm += v * v;
        }
        norm = (float) Math.sqrt(norm);
        for (int i = 0; i < DIM; i++) {
            vector[i] = norm == 0f ? 0f : vector[i] / norm;
        }
        log.info("EMBED dim={} chars={}", DIM, normalized.length());
        return vector;
    }

    @Override
    public int dimensions() {
        return DIM;
    }
}
```

`demo/demo00/rag/RagConfig.java`（RAG 自己的装配类）：

```java
package demo.demo.rag;

import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** RAG 装配：进程内向量库（学习态）。生产态换 PGVector 自动配置，见 §5.2。 */
@Configuration
public class RagConfig {

    @Bean
    public VectorStore vectorStore(HashEmbeddingModel embeddingModel) {
        // SimpleVectorStore：Spring AI 官方内存向量库（javap 实证），add/相似检索全在进程内
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
```

> 依赖说明：`SimpleVectorStore` 所在模块 `spring-ai-vector-store` **不在** `spring-ai-starter-model-openai` 的传递链上（pom 实证），但步骤 3 要加的 `spring-ai-vector-store-advisor` 会把它传递带入——所以本篇只需在步骤 3 加**一个**依赖；学习态不需要为向量库单独写任何 pom 片段。
>
> `TokenTextSplitter` 所在的 `spring-ai-commons` 已是 starter 传递依赖（`spring-ai-model` → `spring-ai-commons`），本篇用到时（步骤 2）零新增。

`demo/demo00/rag/KnowledgeBase.java`（检索门面；入库方法步骤 2 才消费、步骤 2 才出现）：

```java
package demo.demo.rag;

import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

import java.util.List;

/** 知识库门面：检索入口（入库能力步骤 2 引入）。controller 与对话层都只认它。 */
@Component
public class KnowledgeBase {

    /** 检索命中条目（调试端点输出契约：来源/分数（4 位小数）/正文预览）。 */
    public record Hit(String source, double score, String text) {
    }

    private final VectorStore vectorStore;

    public KnowledgeBase(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    /** 相似检索：topK 个候选中保留相似度 ≥ threshold 的（threshold=0 可看全部分数）。 */
    public List<Hit> search(String query, int topK, double threshold) {
        return vectorStore.similaritySearch(SearchRequest.builder()
                        .query(query)
                        .topK(topK)
                        .similarityThreshold(threshold)
                        .build())
                .stream()
                .map(doc -> new Hit(
                        String.valueOf(doc.getMetadata().getOrDefault("source", "未标注")),
                        round4(doc.getScore()),
                        preview(doc.getText())))
                .toList();
    }

    private double round4(Double score) {
        return score == null ? 0.0 : Math.round(score * 10000) / 10000.0;
    }

    private String preview(String text) {
        String flat = text.replaceAll("\\s+", "");
        return flat.length() <= 80 ? flat : flat.substring(0, 80) + "…";
    }
}
```

`demo/demo00/controller/RagController.java`（薄壳：参数转换 + 调 KnowledgeBase）：

```java
package demo.demo.controller;

import demo.demo.rag.KnowledgeBase;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** RAG 调试端点：检索预览（对话之外的独立观察出口）。 */
@RestController
@RequestMapping("/demo00/rag")
public class RagController {

    private final KnowledgeBase knowledgeBase;

    public RagController(KnowledgeBase knowledgeBase) {
        this.knowledgeBase = knowledgeBase;
    }

    @GetMapping("/search")
    public List<KnowledgeBase.Hit> search(
            @RequestParam String query,
            @RequestParam(defaultValue = "3") int topK,
            @RequestParam(defaultValue = "0.0") double threshold) {
        return knowledgeBase.search(query, topK, threshold);
    }
}
```

**✅ 立即验证**（重启应用：`mvn spring-boot:run`，看到 `Netty started on port 8081` 后执行）：

```bash
curl -s -G "http://localhost:8081/demo00/rag/search" --data-urlencode "query=退款政策"
# 预期输出（空库：无任何候选，返回空数组）：
# []
```

启动应用的终端同步出现（问题向量化的铁证——检索链路全通）：

```
... INFO ... c.d.d.rag.HashEmbeddingModel  : EMBED dim=64 chars=4
```

失败排查：启动报 `NoUniqueBeanDefinitionException`（EmbeddingModel）→ 替身类漏了 `@Primary`；启动即 `StackOverflowError` → `embed(String)` 没覆写（default 实现与 `call()` 互相调用）；`search` 404 → `RagController` 没被扫到（启动类是否在 `demo.demo` 包根）；日志无 EMBED 行 → 端点没真正调到 KnowledgeBase（查 URL 参数名拼写）。


### 步骤 2：知识入库 ETL（语料 + 切分器 + 入库端点）

**为什么（三问）**：

① **它们是干什么的**——`MANUAL` 是学习态语料（产品手册全文，7 个章节事实，生产态换成文档 Reader 读 PDF/Markdown，见 §5.3）；`ingest()` 是 ETL 入库：**切分（TokenTextSplitter）→ 向量化（替身）→ 存储（SimpleVectorStore.add）**；`tokenTextSplitter` Bean 是切分器装配；`POST /demo00/rag/ingest` 让入库动作**接口可观察**（返回统计，而不是藏进启动日志）。
② **为什么此刻需要**——步骤 1 的空库能检索了，但库里没东西；把手册灌进去，检索才有意义。切分器此刻才引入：短语料它看似「无感」，但几百页手册不可能一块入库（超嵌入模型输入上限、检索粒度也太粗）——ETL 三件套的**切分环节**必须真实在链路上。
③ **为什么这么写**——① 切分参数按本篇语料实测调优：`chunkSize=100` token（cl100k 计数，中文约 1 字 ≈ 1 token 上下）把 400 字手册切成 **4 块**（实跑本地 jar 实测，非估算）；`minChunkSizeChars=50` 防止中文小块被并弃；② `metadata` 打 `source` 标签——命中条目能回答「来自哪份资料」（可追溯，生产态多文档检索的必备字段）；③ 入库做成端点而非启动自动灌：每步都能 curl 看到效果，重启进程内存清空后重灌也直观（「启动自动灌库 + 真幂等」放 §5.3 生产态）。
④ **一个真实边界要知道**——`SimpleVectorStore` 按文档 id 存储，每次新建 `Document` 的 id 都是随机 UUID，**同一进程内重复调 ingest 会重复入库**；重启进程后内存本来就空、重灌不会翻倍。生产态「按 source 先删后写」的真幂等见 §5.3。

`demo/demo00/rag/RagConfig.java`（**整类替换**——本步新增：`tokenTextSplitter` Bean）：

```java
package demo.demo.rag;

import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** RAG 装配：进程内向量库 + 文档切分器（学习态）。生产态换 PGVector 自动配置，见 §5.2。 */
@Configuration
public class RagConfig {

    @Bean
    public VectorStore vectorStore(HashEmbeddingModel embeddingModel) {
        // SimpleVectorStore：Spring AI 官方内存向量库（javap 实证），add/相似检索全在进程内
        return SimpleVectorStore.builder(embeddingModel).build();
    }

    @Bean
    public TokenTextSplitter tokenTextSplitter() {
        // 参数按本篇语料实测调优（Builder 方法名均为 javap 实证）；生产态随文档类型重新调参
        return TokenTextSplitter.builder()
                .withChunkSize(100)            // 每块目标 token 数（cl100k 计数）
                .withMinChunkSizeChars(50)     // 块内最小字符数，防中文小块被并弃
                .withMinChunkLengthToEmbed(5)  // 短于该长度的块跳过嵌入
                .withMaxNumChunks(10000)       // 单文档最大块数
                .withKeepSeparator(true)       // 切分保留分隔符
                .build();
    }
}
```

`demo/demo00/rag/KnowledgeBase.java`（**整类替换**——本步新增：语料常量、`IngestReport`、`ingest()` 方法与切分器注入；`search` 及其辅助方法与步骤 1 一致）：

```java
package demo.demo.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 知识库门面：ETL 入库 + 相似检索，controller 与对话层都只认它。 */
@Component
public class KnowledgeBase {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBase.class);

    /** 检索命中条目（调试端点输出契约：来源/分数（4 位小数）/正文预览）。 */
    public record Hit(String source, double score, String text) {
    }

    /** 入库统计：读了几个文档、切了几块。 */
    public record IngestReport(int documents, int chunks) {
    }

    /** 学习态语料：产品手册全文（生产态换文档 Reader，见 §5.3）。§4 的分数矩阵以此语料实测。 */
    static final String MANUAL = """
            一、产品概述：本产品是面向电商场景的智能客服 Agent，为顾客提供商品咨询、订单查询、售后受理等服务。\
            二、支付方式：本平台支持支付宝、微信支付、银行卡及信用卡分期付款。\
            三、退货流程：顾客可在签收后 15 天内申请无理由退货，路径为联系人工客服提交申请，审核通过后按提示寄回商品，需保留吊牌与购买凭证。\
            四、退款注意事项：退款需经过客户二次确认，禁止未确认直接退款；退款原路返回，3 个工作日内到账。\
            五、人工服务时间：人工客服上班时间为工作日 09:00 - 18:00；工作时间之外由智能客服值守，无法接入人工。\
            六、转人工规则：无法确定的信息转人工；涉及金额、退款、维权的对话必须转人工处理。\
            七、话术规范：客服回答须语气友好、简洁明了，不堆砌专业术语；不得承诺政策之外的赔偿；用户情绪激动时先安抚再解决问题。""";

    private final VectorStore vectorStore;
    private final TokenTextSplitter splitter;

    public KnowledgeBase(VectorStore vectorStore, TokenTextSplitter splitter) {
        this.vectorStore = vectorStore;
        this.splitter = splitter;
    }

    /** ETL 入库：切分 → 向量化 → 进程内存储。同一进程重复调用会重复入库（内存向量库按随机 UUID 存），重启即复位。 */
    public IngestReport ingest() {
        List<Document> docs = List.of(new Document(MANUAL, Map.of("source", "产品手册")));
        List<Document> chunks = splitter.apply(docs);
        vectorStore.add(chunks);
        log.info("RAG ingest documents={} chunks={}", docs.size(), chunks.size());
        return new IngestReport(docs.size(), chunks.size());
    }

    /** 相似检索：topK 个候选中保留相似度 ≥ threshold 的（threshold=0 可看全部分数）。 */
    public List<Hit> search(String query, int topK, double threshold) {
        return vectorStore.similaritySearch(SearchRequest.builder()
                        .query(query)
                        .topK(topK)
                        .similarityThreshold(threshold)
                        .build())
                .stream()
                .map(doc -> new Hit(
                        String.valueOf(doc.getMetadata().getOrDefault("source", "未标注")),
                        round4(doc.getScore()),
                        preview(doc.getText())))
                .toList();
    }

    private double round4(Double score) {
        return score == null ? 0.0 : Math.round(score * 10000) / 10000.0;
    }

    private String preview(String text) {
        String flat = text.replaceAll("\\s+", "");
        return flat.length() <= 80 ? flat : flat.substring(0, 80) + "…";
    }
}
```

`demo/demo00/controller/RagController.java`（**整类替换**——本步新增：`/ingest` 端点）：

```java
package demo.demo.controller;

import demo.demo.rag.KnowledgeBase;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** RAG 调试端点：入库与检索预览（对话之外的独立观察出口）。 */
@RestController
@RequestMapping("/demo00/rag")
public class RagController {

    private final KnowledgeBase knowledgeBase;

    public RagController(KnowledgeBase knowledgeBase) {
        this.knowledgeBase = knowledgeBase;
    }

    /** 入库：把知识库语料灌进进程内向量库（重启后内存清空，需重新入库）。 */
    @PostMapping("/ingest")
    public KnowledgeBase.IngestReport ingest() {
        return knowledgeBase.ingest();
    }

    @GetMapping("/search")
    public List<KnowledgeBase.Hit> search(
            @RequestParam String query,
            @RequestParam(defaultValue = "3") int topK,
            @RequestParam(defaultValue = "0.0") double threshold) {
        return knowledgeBase.search(query, topK, threshold);
    }
}
```

**✅ 立即验证**（重启应用后执行）：

```bash
curl -s -X POST "http://localhost:8081/demo00/rag/ingest"
# 预期输出（1 个文档切 4 块，实测值）：
# {"documents":1,"chunks":4}

curl -s -G "http://localhost:8081/demo00/rag/search" \
  --data-urlencode "query=人工客服的上班时间是什么时候"
# 预期输出（top1 精确命中「人工服务时间」块，分数为本地实测值；text 为该块前 80 字，此处截显示）：
# [{"source":"产品手册","score":0.5942,"text":"人工客服上班时间为工作日09:00-18:00；工作时间之外由智能客服值守，无法接入人工。六、转人工规则：无法确定的信息转人工…"}]
```

启动终端对应日志（**入库是逐块向量化**：`add(4 块)` 对每块各调一次 `embed(Document)`，4 条 EMBED 在前；`RAG ingest` 统计在 `add` 之后打出，所以在后。检索再 1 条。次数与 chars 均为本地实测值）：

```
... INFO ... c.d.d.rag.HashEmbeddingModel : EMBED dim=64 chars=101
... INFO ... c.d.d.rag.HashEmbeddingModel : EMBED dim=64 chars=103
... INFO ... c.d.d.rag.HashEmbeddingModel : EMBED dim=64 chars=97
... INFO ... c.d.d.rag.HashEmbeddingModel : EMBED dim=64 chars=47
... INFO ... c.d.d.rag.KnowledgeBase      : RAG ingest documents=1 chunks=4
... INFO ... c.d.d.rag.HashEmbeddingModel : EMBED dim=64 chars=14
```

失败排查：`chunks=1` → 切分器 Bean 没生效（`ingest()` 是否真用了 `splitter.apply`）；`score` 全为 0 → `Document.getScore()` 未带回（确认走的是 `similaritySearch(SearchRequest)` 重载）；中文查询乱码/400 → 用 `--data-urlencode` 传参，不要手工拼 URL。


### 步骤 3：RAG 挂接对话（QuestionAnswerAdvisor 横切注入）

**为什么（三问）**：

① **它是干什么的**——`QuestionAnswerAdvisor` 是 `BaseAdvisor` 实现（javap 实证：`before(ChatClientRequest, AdvisorChain)` 检索注入 / `after` 回写 `RETRIEVED_DOCUMENTS` 供观测）：模型调用前拿用户问题查向量库，把命中块与问题一起拼进 Prompt，模型基于资料作答。
② **为什么此刻需要**——步骤 2 库里有货了，但对话还不认识它。挂在 ChatClient Bean 的 `defaultAdvisors` 上，**所有对话自动生效**，`service/` 一行不改——与 02 篇 `defaultTools` 同一哲学：能力通过配置组装、业务代码不感知。
③ **为什么这么写**——① System Prompt 必须同步升级：02 篇的「只能依据工具返回结果作答」会把检索资料这条新通道**堵死**（模型会无视注入的手册块），升级为「工具 + 资料双依据」表述；② `similarityThreshold=0.4` 不是拍脑袋——是 §4 用替身实测分数标定的结果（真实嵌入模型分数普遍在 0.6-0.9，届时要重标，常取 0.7）；③ Advisor 自带 `protectFromBlocking`/`scheduler` 可配项（builder 方法 javap 实证），本篇用默认——01 篇已把整条 `call()` 链收敛在 `boundedElastic` 上，检索的同步调用不会压到 EventLoop。

`pom.xml` **需添加依赖**（`QuestionAnswerAdvisor` 所在模块；版本走 `spring-ai-bom` 不写 `<version>`；它传递带入 `spring-ai-vector-store`，`SimpleVectorStore` 无需单独引）：

```xml
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-vector-store-advisor</artifactId>
</dependency>
```

`demo/demo00/config/ChatClientConfig.java`（**整类替换**——本步新增：`VectorStore` 注入、`QuestionAnswerAdvisor` 挂接、System Prompt 升级为双依据版）：

```java
package demo.demo.config;

import demo.demo.tool.FaqQueryTool;
import demo.demo.tool.OrderQueryTool;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatClientConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder,
                                 FaqQueryTool faqTool,
                                 OrderQueryTool orderTool,
                                 VectorStore vectorStore) {
        // 注意包路径：org.springframework.ai.chat.client.advisor.vectorstore（老教程曾写错包名）
        QuestionAnswerAdvisor ragAdvisor = QuestionAnswerAdvisor.builder(vectorStore)
                .searchRequest(SearchRequest.builder()
                        .topK(3)
                        .similarityThreshold(0.4)   // 替身实测标定值（§4）；换真实嵌入模型必须重标
                        .build())
                .build();
        return builder
                .defaultSystem("""
                        你是电商客服小智。回答政策、订单、物流类问题前先调用工具查询；\
                        用户提问时系统会附上知识库检索资料，与问题相关就优先依据资料回答；\
                        工具与资料都无依据时，明确告知暂无法解答，禁止编造。""")
                .defaultTools(faqTool, orderTool)
                .defaultAdvisors(ragAdvisor)
                .build();
    }
}
```

> 检索结果注入用的 Prompt 模板可用 `QuestionAnswerAdvisor.builder(...).promptTemplate(...)` 自定义（javap 实证存在），本篇用默认模板。`ChatClient.Builder.defaultAdvisors(Advisor...)`、`SearchRequest.builder().topK(int).similarityThreshold(double)` 均为本地 2.0.0 jar 实证签名。

**✅ 立即验证**（重启应用：先 `POST /demo00/rag/ingest` 重灌（进程重启内存已清空），再对话）：

```bash
curl -s -X POST "http://localhost:8081/demo00/rag/ingest"
# 预期输出：{"documents":1,"chunks":4}

curl -s -X POST "http://localhost:8081/demo00/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-rag-1","userId":"u1","message":"人工客服的上班时间是什么时候"}'
# 预期输出（要点：回答含手册事实「工作日 09:00-18:00」；02 篇终点时此问题答不出——FAQ 工具没有这条）：
# 人工客服的上班时间为工作日 09:00 - 18:00，其他时间由智能客服值守。
```

启动终端出现**检索发生**的铁证（问题被向量化 = QuestionAnswerAdvisor 真的去查了库）：

```
... INFO ... c.d.d.rag.HashEmbeddingModel : EMBED dim=64 chars=14
```

失败排查：回答不含手册事实 → 先打 `/demo00/rag/search` 确认检索本身有货（库没灌 = 回 402 前置步骤）；检索有货但回答仍说查不到 → System Prompt 没升级（旧约束「只能依据工具」把资料通道堵死）；启动报 `NoSuchBeanDefinitionException`（VectorStore）→ `spring-ai-vector-store-advisor` 依赖没加或没重启。


### 步骤 4：阈值标定与拒答边界（用实测分数定 threshold，看清替身能力边界）

**为什么（三问）**：

① **它是什么**——本步没有新代码，是一次**标定实验**：用步骤 1 的检索预览端点把 9 个代表性问题的 top1 分数全部量出来，解释 `similarityThreshold=0.4` 从哪来。
② **为什么此刻需要**——阈值是 RAG 第一旋钮：高了把正确资料滤掉（答不出），低了把无关资料放进 Prompt（被资料带偏、甚至诱导编造）。**阈值必须用自己的嵌入模型实测标定**，不能照抄别人——本篇 0.4 只对教学替身成立。
③ **为什么这么设计**——下表全部为本地实跑值（同语料同算法可复现）。它同时让你**亲眼看到教学替身的能力边界**：字面强重叠（0.5+）检索可靠，弱重叠（0.3 上下）开始失手——真实嵌入模型的语义泛化解决的正是这一段（§5.1）。

**实测分数矩阵**（`GET /demo00/rag/search?query=…&threshold=0.0` 逐条量出）：

| # | 问题 | top1 命中块 | top1 分数 | threshold=0.4 判定 |
|---|------|------------|----------|--------------------|
| A1 | 人工客服的上班时间是什么时候 | 人工服务时间+转人工规则 | 0.5942 | 召回 ✓ |
| A2 | 哪些情况需要转人工 | 同上（含转人工规则） | 0.5440 | 召回 ✓ |
| A3 | 客服回答有哪些语气要求 | 人工时间块（话术块 0.4095 在 top3） | 0.4514 | 召回 ✓ |
| A4 | 退款需要注意什么 | 退货流程+退款注意 | 0.4079 | 召回 ✓ |
| B1 | 明天上海会下雨吗 | 话术块（弱字面重叠） | 0.3299 | 正确拒答 ✓ |
| B2 | 推荐一部好看的电影 | 话术块（弱字面重叠） | 0.2760 | 正确拒答 ✓ |
| C1 | 支持哪些支付方式 | 产品概述+支付块 | 0.3651 | **误杀**（资料被滤，答不好） |
| C2 | 退款之前需要客户做什么 | 退货流程+退款注意 | 0.2951 | **误杀**（同上） |
| C3 | 怎么申请退货 | 时间块偏移（退货块 0.3302 被滤） | 0.4196 | 召回了**错块** |

**标定逻辑**：相关类下界 0.4079（A4）与无关类上界 0.3299（B1）之间取 0.4——B 类全拒、A 类全过。0.5 则误杀 A4；0.3 则 B1 混入。**参数速查**：

| 旋钮 | 本项目值 | 效果 | 详解 |
|------|---------|------|------|
| `topK` | 3 | 最多召回块数；A3 这类「top1 偏块」的问题靠 top3 兜住正确块 | [教程 05-SpringAI核心机制/02-Advisor链与拦截器] |
| `similarityThreshold` | 0.4（替身实测） | 低于阈值的块直接丢弃；换真实嵌入模型后**必须重标**（真实分数普遍 0.6-0.9，常取 0.7） | 同上 |

**✅ 立即验证**（应用运行中，逐条执行）：

```bash
# 材料 B（无关问题，应拒答——阈值生效，资料为空，模型明确说无法解答）
curl -s -X POST "http://localhost:8081/demo00/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-rag-b1","userId":"u1","message":"推荐一部好看的电影"}'
# 预期输出（要点：明确告知手册/知识库未涉及，不强行推荐、不编造）：
# 抱歉，我的知识库中没有电影推荐相关的资料，这个问题我无法解答。

# 材料 C（替身边界：弱字面问题检不出——这不是 bug，是替身语义上限的活教材）
curl -s -G "http://localhost:8081/demo00/rag/search" --data-urlencode "query=支持哪些支付方式"
# 预期输出：[]（0.3651 < 0.4 被滤空——「支付方式」与手册块字面重叠不足以过阈值）
```

失败排查：B 类仍强行回答 → 确认 Advisor 的 `similarityThreshold` 真是 0.4（回答内容若引用了不相关手册块即阈值未生效）；C 类问题想现在就能答 → 正常，生产态换真实嵌入模型即解（§5.1），学习态保留边界用于理解。


## 3. 全篇回归验证

**回归断言**（步骤 1-4 验证均通过后，重启应用做整体验收）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 重启应用 → `POST /demo00/rag/ingest` → 重放 A1-A4 | 入库统计仍 `{"documents":1,"chunks":4}`；A 类四问 PASS 率不降（进程内存复位后重灌，无块翻倍） |
| 2 | 同一进程内**再次** `POST /demo00/rag/ingest` → `search` 看 topK=10 | 块数翻倍（4→8 块重复）——**预期中的已知边界**（内存向量库按随机 UUID 存，无去重）；重启即复位，真幂等方案见 §5.3 |
| 3 | 混合问一轮：A1 + `订单DD20240810状态` + B1 各一次 | 三条链路（RAG 回答 / 工具查单 / 拒答）在同一进程内均正常，工具与 RAG 双通道互补 |
| 4 | 启动终端日志核对 | A1/B1 每问恰 1 条 `EMBED` 行（问题向量化，advisor 检索触发）；工具问题 0 条（纯工具问题不触发检索）；重灌批次的 4 条入库 EMBED 只在 `ingest` 时出现 |

失败排查：回归 1 失败 → 检查是否遗漏重启后重灌；混合轮工具失效 → 02 篇工具日志（`TOOL queryOrder`）还在则链路未坏，回查 System Prompt 是否抄漏工具条款。

## 4. 验收对照

| 验收项 | 目标 | 实测口径 |
|--------|------|---------|
| 向量库进程内可用 | 空库 `search` 返回 `[]`，EMBED 日志出现 | 步骤 1 验证 |
| ETL 入库 | `ingest` 返回 `{"documents":1,"chunks":4}` | 步骤 2 验证 |
| 检索命中 | A1 检索 top1 分数 ≈ 0.5942 且命中「人工服务时间」块 | 步骤 2 验证 |
| RAG 对话注入 | 「上班时间」回答含「工作日 09:00-18:00」（02 篇答不出） | 步骤 3 验证 |
| 检索可观察 | 每次对话检索对应 1 条 `EMBED` 日志行 | 步骤 3 验证 |
| 阈值标定 | B 类拒答（阈值生效）+ C 类边界可复现（分数矩阵） | 步骤 4 验证 |
| 双通道互补 | RAG 问 + 工具问 + 拒答一轮全过 | §3 回归 3 |
| 业务层零改动 | `service/`、`tool/` 相对 02 篇无任何修改 | 目录结构核对（RAG 能力全部在 `rag/` + `config/` + `controller/`） |

## 5. 生产态升级（学习态不引入，完整原理保留）

### 5.1 换真实嵌入模型（解锁语义检索）

教学替身只有字面相似信号——材料 C 类问题（「支付方式」「退款之前需要客户做什么」）在真实场景大量存在，语义泛化是嵌入模型的核心价值。**需在 pom.xml 中添加依赖**（选其一）：

- 走 OpenAI 兼容端点（DeepSeek/其他供应商的 embeddings，或本地推理服务的 OpenAI 兼容层）：`spring-ai-starter-model-openai` 已含，只需在 `src/main/resources/application-demo00.yaml` 配 `spring.ai.openai.embedding.model`（旧嵌套键 `embedding.options.model` 已整体弃用，勿再照抄）与真实维度 `spring.ai.openai.embedding.dimensions`——然后**删除 `HashEmbeddingModel`**（`@Primary` 一删，OpenAI 自动配置即接管，`RagConfig.vectorStore` 的注入点自动换真模型，其余代码零改动）。
- 本地部署嵌入服务（如 bge 系列）：用对应 starter 或自实现 `EmbeddingModel`（实现要点与本篇替身相同：`call(EmbeddingRequest)` + `embed(Document)`，注意覆写 `embed(String)` 防爆栈的坑一样存在）。

**维度对齐坑（真实事故级）**：向量库列维度必须与模型真实输出一致——先实测一次（`curl -X POST <embeddings端点>` 看返回数组长度）再写配置。本机若用 bge-large-zh 实测为 1024 维，配置写成 1536 会报 `expected 1536 dimensions, not 1024`。

**换模型后必须重标 threshold**：真实模型分数分布与替身完全不同，§4 的标定流程（量 top1 分数 → 找相关/无关分界 → 定阈值）重走一遍，起点建议 0.7 再微调。

### 5.2 向量库换 PGVector（多进程共享 + 持久化 + 索引）

`SimpleVectorStore` 进程内存形态的三个硬伤：重启全丢、多实例不共享、无索引（全量扫描）。生产态选 PGVector：客服向量量级（手册/FAQ 万级块）够用，且能复用关系库运维经验，不必引 Milvus/Qdrant（选型对比见 [教程 00-Agent基础与核心/06-向量数据库选型]）。**需在 pom.xml 中添加依赖**：

```xml
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-vector-store-pgvector</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
```

`src/main/resources/application-demo00.yaml` 追加（生产态；`${...}` 占位不落明文）：

```yaml
spring:
  datasource:
    url: jdbc:postgresql://${PG_HOST:localhost}:5432/${PG_DB:customer}
    username: ${PG_USER:postgres}
    password: ${PG_PASSWORD}
  ai:
    vectorstore:
      pgvector:
        initialize-schema: true     # 启动自动建表
        index-type: HNSW
        distance-type: COSINE_DISTANCE
        dimensions: 1024            # 与真实嵌入模型实测输出一致（见 §5.1 维度坑）
```

**实证修正（重要，别踩）**：`spring-ai-starter-vector-store-pgvector` 的 `PgVectorStoreAutoConfiguration` 已注册名为 `vectorStore` 的 Bean（`@ConditionalOnMissingBean`，javap 实证）——**不要手写同名 `vectorStore` Bean**，否则 `BeanDefinitionOverrideException` 启动即炸（Boot 默认禁 Bean 覆盖）。切换动作 = 删掉本篇 `RagConfig.vectorStore` Bean + 删掉 `HashEmbeddingModel` + 保留 `tokenTextSplitter` Bean 与全部业务代码。`KnowledgeBase`/`RagController`/`QuestionAnswerAdvisor` 一行不改——它们只认 `VectorStore` 接口。

若确需自定义 `PgVectorStore` 构建（注入观测/自定义参数），必须排除自动配置二选一（Java `@SpringBootApplication(exclude = PgVectorStoreAutoConfiguration.class)` 或关闭开关），且手写 `PgVectorStore.builder(jdbcTemplate, embeddingModel)`（真实签名 javap 实证，双参）——此时 yaml 的 `spring.ai.vectorstore.pgvector.*` 不再被读取，参数必须显式传入。**两种方式互斥，禁止并存。**

### 5.3 语料换文档 Reader + 启动自动灌库 + 真幂等

生产态语料是几百页 PDF/Markdown 手册，不可能硬编码字符串。**需在 pom.xml 中添加依赖**（按文档类型选）：

```xml
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-pdf-document-reader</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-markdown-document-reader</artifactId>
</dependency>
```

形态变化（`KnowledgeBase.ingest()` 内部替换，方法签名与统计返回不变）：`new Document(MANUAL, …)` → `MarkdownDocumentReader`（坐标 `spring-ai-markdown-document-reader` 已在 BOM 2.0.0 收录，但 jar 本地未下载、签名未 javap 实证——构造传资源与 `MarkdownDocumentReaderConfig`、`get()` 读出 `List<Document>` 系按同系列 pdf reader（已实证）同构推断，引入依赖后先 javap 核对）读 classpath/对象存储的手册文件；切分参数随文档重调（几百页 → `chunkSize` 800 起步试标）。入库时机改为启动自动灌（`CommandLineRunner`/`ApplicationRunner`），生产环境再接变更触发的增量同步。

**真幂等（解决 §3 回归 2 的翻倍边界）**：入库前按 metadata 标签先删旧再写——`vectorStore.delete(new FilterExpressionTextParser().parse("source == '产品手册'"))` 形态的过滤删除（`Filter` 没有 `expression(String)` 静态方法；文本表达式经 `org.springframework.ai.vectorstore.filter.FilterExpressionTextParser.parse(String)` 解析成 `Filter.Expression` 再交给 `delete(Filter.Expression)`，两条正道 = 文本解析或 `FilterExpressionBuilder().eq("source", "产品手册").build()`，见 [教程 00-Agent基础与核心/05-RAG检索增强生成]），保证重启/重复触发都幂等。多文档场景 `source` 换文档路径/版本号，还能做「新旧版本共存灰度」。

> **定位回顾**：本篇让 Agent 读过手册——进程内向量库跑通 ETL→检索→Advisor 注入全链路，工具管「实时数据」、RAG 管「私有知识」。下一站 [04-记忆与会话]——接 ChatMemory 做多轮记忆，让「那工作日之外呢？」这种追问接得住。
