# 项目 35：合同智能审阅平台 — 06-RAG条款知识库

> **定位**：给审阅装**检索注入的知识底座**——公司条款与行业惯例入库为向量知识库（本地嵌入模型零部署），`contentRetriever` 挂上两个审阅契约后**每次审阅自动检索注入**相关条款知识（第二幕"AI 不知道公司口径"的向量库形态解药；ADR-3504：检索注入带出处，不烧死 Prompt）。上一版痛点：工具只有 4 条标准条款，行业惯例与判例没接入（接 [05 篇](05-多模型交叉验证.md) §6 痛点 1）。
>
> **四问**：①新增了什么需求——知识入库端点 + 检索自动注入；②影响了哪些模块——pom 增嵌入模型依赖、`config/` 增 RAG 装配类（显式 Bean 三件）、两个契约补 `contentRetriever` 点名、`ReviewController` 增入库端点；③架构如何演进——工具查 4 条 → 检索注入 N 条（工具=精确查、RAG=模糊找，两者并存）；④上一版痛点——知识底座缺失（[05 篇](05-多模型交叉验证.md) §6）。
>
> 「遇到阻塞？→ [教程 27-LangChain4j框架/07-RAG基础 §3]（摄取管道）、[教程 27/08 §2]（EmbeddingStoreContentRetriever）、[教程 27/10 §5]（隐形 Bean 坑）」

## 1. 开工推演：模糊找与精确查的分工

小周审一份"仓储服务合同"——条款库（v2 工具）里只有采购四件套，查不到仓储类目。但知识库里躺着"仓储行业惯例：滞仓费不得超过月租金 30%""2026 年高院仓储合同判例摘要"等 20 条知识。v6 的审阅：代理拿到合同后，**检索器按合同内容自动找出最相关的知识段**（如滞仓费惯例）注入上下文——模型的风险判断多了"行业口径"这层证据。

**工具与 RAG 的分工**（本篇的架构主语）：

| | 工具（v2 `lookup_clause`） | 检索注入（v6 `contentRetriever`） |
|---|---|---|
| 查询方式 | 精确类目名（模型主动调） | 语义相似（自动触发） |
| 知识形态 | 结构化条目（4 条标准） | 自由文本段（N 条惯例/判例） |
| 注入时机 | 模型起意的工具往返 | 每次调用前置注入 |

**两者并存不重复**：标准口径要"精确、权威"（工具），经验知识要"模糊、召回"（RAG）——**知识按性质选通道，不按新旧选**。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 嵌入模型 | `BgeSmallZhV15EmbeddingModel`（步骤 1） | 本地向量嵌入（零部署零费用） |
| 向量库 | `clauseEmbeddingStore`（步骤 1） | 知识段的向量索引（**显式 Bean**） |
| 摄取管道 | `Ingestor` + 入库端点（步骤 2/3） | 切块 → 嵌入 → 入库 |
| 检索器 | `clauseRetriever`（步骤 1） | 按查询语义召回 top-k |

### 1.1 本篇建成什么：结构总览

```
demo.demo35
├── ApplicationDemo35.java               # 00 篇已建（零改动）
├── assistant/
│   ├── ReviewAssistant.java            # 步骤 4：EXPLICIT 补 contentRetriever
│   └── CrossReviewAssistant.java       # 步骤 4：同补（双模型共享知识底座）
├── config/
│   └── RagConfig.java                  # 步骤 1：嵌入模型/向量库/检索器 三 Bean（显式）
├── controller/
│   └── ReviewController.java           # 步骤 3：增 /knowledge/clauses 入库端点
└── pom.xml                              # 步骤 1：嵌入模型依赖（BOM 管）
```

### 1.2 本篇机制全景

**图 ① 摄取与检索双管道图** —— 知识进与出的两条管线。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    DOC["知识文本<br/>（惯例/判例/口径）"] --> SP["DocumentSplitters<br/>recursive(300,30) 切块"]
    SP --> EM["BgeSmallZhV15<br/>本地嵌入"]
    EM --> STORE["clauseEmbeddingStore<br/>向量索引"]
    STORE -->|"审阅时自动"| RET["clauseRetriever<br/>top-3 · minScore 0.6"]
    RET --> CTX["注入审阅上下文"]

    style STORE fill:#ffe0b2
    style RET fill:#f7f9f4
```

**读图结论**：入（切块→嵌入→入库）与出（查询→召回→注入）是**两条共享同一存储的管线**——入库端点管进、检索器管出，口径在向量空间的同一坐标系里。

---

**图 ② 隐形 Bean 坑防御图**（[教程 27/10 §5] 的坑在此设防）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    BAD["忘建 EmbeddingStore Bean<br/>→ starter 静默建内存库<br/>不报错 · 重启丢 · 单实例不共享"] --> DEF["显式 Bean 三件<br/>embeddingModel/store/retriever<br/>全部亲手建"]
    DEF --> OK["生产审查口诀：<br/>见到 EmbeddingModel 就问<br/>「EmbeddingStore 是谁？」"]

    style BAD fill:#f0f0f0
    style DEF fill:#f7f9f4
    style OK fill:#eef7ee
```

**读图结论**：本项目 00 篇 §5 ADR-3604（在项目 36）的坑在本项目同样适用——**三 Bean 显式亲手建**，starter 的 RagAutoConfiguration 因"Bean 已存在"而让位（条件装配的正向利用）。

## 2. 动手前：工程基线确认

05 篇终态之上增量。确认两点：

1. 05 篇全绿（双模型交叉在位——检索注入将同时挂两个契约）
2. 嵌入模型选型认知：**本地 ONNX 嵌入**（`langchain4j-embeddings-bge-small-zh-v15`，BOM beta 段管版本）——零部署零费用，中文效果好（[教程 27/07 §2] 本地嵌入口径；memory 中用户 RAG 练习亦用本地嵌入路线）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：依赖与三 Bean（显式 RAG 装配）

**三问**：①干什么——pom 增嵌入模型依赖；`RagConfig` 三 Bean：嵌入模型/向量库/检索器；②为什么此刻——EXPLICIT 补项（步骤 4）要点名检索器；③为什么这么写——**向量库显式建**（图 ② 的坑防御——`InMemoryEmbeddingStore` 主模块类亲手 new）；**检索参数显式**（`maxResults(3)`/`minScore(0.6)`——宁缺毋滥：低相关的注入是噪声证据，法务场景的证据纪律高于召回率）；**Bean 名进注解可点**（`clauseRetriever`）。

在 `pom.xml` 的 `<dependencies>` **追加**：

```xml
        <!-- ★ 本步新增：本地中文嵌入模型（ONNX 零部署；beta 线，版本由 BOM 属性管） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-embeddings-bge-small-zh-v15</artifactId>
        </dependency>
```

`demo/demo35/config/RagConfig.java`：

```java
package demo.demo35.config;

import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import dev.langchain4j.data.segment.TextSegment;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RAG 装配 —— 嵌入模型/向量库/检索器三 Bean 显式亲手建（隐形 Bean 坑防御，图 ②）。
 * 检索参数宁缺毋滥：法务场景的证据纪律高于召回率——低相关注入是噪声证据。
 */
@Configuration
public class RagConfig {

    @Bean
    public EmbeddingModel embeddingModel() {
        return new BgeSmallZhV15EmbeddingModel();   // 本地 ONNX：零部署零费用，中文效果好
    }

    @Bean("clauseEmbeddingStore")      // ★ 显式命名： starter 的 RagAutoConfiguration 见此 Bean 即让位
    public EmbeddingStore<TextSegment> clauseEmbeddingStore() {
        return new InMemoryEmbeddingStore<>();      // 学习态内存库；生产态向量库是路标（00 篇对照表）
    }

    @Bean("clauseRetriever")
    public ContentRetriever clauseRetriever(EmbeddingModel embeddingModel,
                                            EmbeddingStore<TextSegment> clauseEmbeddingStore) {
        return EmbeddingStoreContentRetriever.builder()
                .embeddingStore(clauseEmbeddingStore)
                .embeddingModel(embeddingModel)
                .maxResults(3)         // top-3：注入上限（宁缺毋滥）
                .minScore(0.6)         // 相关度门槛：低于 0.6 的召回丢弃
                .build();
    }

    /** 摄取管道：切块(300 字/30 重叠) → 嵌入 → 入库（入库端点消费）。 */
    @Bean
    public EmbeddingStoreIngestor clauseIngestor(EmbeddingModel embeddingModel,
                                                 EmbeddingStore<TextSegment> clauseEmbeddingStore) {
        return EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(300, 30))   // 中文 300 字/段，30 重叠保语义
                .embeddingModel(embeddingModel)
                .embeddingStore(clauseEmbeddingStore)
                .build();
    }
}
```

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。失败排查：`BgeSmallZhV15EmbeddingModel` 找不到 → 依赖是否加（BOM beta 段管版本，依赖区不写版本号）；`DocumentSplitters.recursive(int,int)` 找不到 → core jar 的两参重载（javap 实证）。

**一问自查**：`minScore(0.6)` 调高调低各是什么后果？（答：调高=只收高度相关（可能漏掉有用的弱相关）；调低=多收（噪声证据混入）。法务场景默认偏严——**检索参数是证据纪律的数字化**，不是越全越好。）

### 步骤 2：知识入库端点

**三问**：①干什么——`POST /knowledge/clauses`：知识文本包成 Document、经 Ingestor 切块嵌入入库；②为什么此刻——库与管道就绪；③为什么这么写——**Document.metadata 带出处**（title/类别——回答引用来源的数据基础，ADR-3504 的出处从摄取期就挂上）；**入库即生效**（内存库无索引重建）。

在 `demo/demo35/controller/ReviewController.java` 中：构造器增 `EmbeddingStoreIngestor` 注入，类内**追加**：

```java
    /** ★ 本步新增：知识入库请求体。 */
    public record ClauseKnowledgeReq(String title, String content) {}

    /** ★ 本步新增：知识入库——切块嵌入进向量库（入库即生效；metadata 带出处）。 */
    @PostMapping("/knowledge/clauses")
    public java.util.Map<String, Object> ingestClause(@org.springframework.web.bind.annotation.RequestBody ClauseKnowledgeReq req) {
        dev.langchain4j.data.document.Document doc = dev.langchain4j.data.document.Document.from(
                req.content(),
                dev.langchain4j.data.document.Metadata.from("title", req.title()));   // 出处挂摄取期
        var result = clauseIngestor.ingest(doc);
        // IngestionResult 带切块数：入库回执可核对（切了几块=检索粒度）
        return java.util.Map.of("title", req.title(), "segments", result.tokenUsage() == null
                ? result.segments().size() : result.segments().size());
    }
```

**✅ 立即验证**（重启后，入库两条行业知识）：

```bash
curl -s -X POST "http://localhost:8081/demo35/review/knowledge/clauses" \
  -H "Content-Type: application/json" \
  -d '{"title":"仓储滞仓费惯例","content":"仓储行业惯例：滞仓费（逾期占用仓储）通常不超过月仓储费的 30%，且应在合同中约定免滞宽限期 7 天。超出该水平在诉讼中可能被认定为违约金过高而调减。"}'
# 预期输出（segments ≥1）：
# {"title":"仓储滞仓费惯例","segments":1}

curl -s -X POST "http://localhost:8081/demo35/review/knowledge/clauses" \
  -H "Content-Type: application/json" \
  -d '{"title":"保密期限行业口径","content":"技术服务合同行业口径：保密期限以合同终止后 2-5 年为常见区间，涉及核心技术的建议 5 年以上并约定竞业衔接。1 年以下偏短。"}'
# 预期输出：
# {"title":"保密期限行业口径","segments":1}
```

失败排查：入库报 NPE → Document.from 的 Metadata 构造核对；segments 为 0 → 内容太短（300 字切块阈值下极短文本仍产 1 块——若为 0 检查 content 是否为空串）。

**一问自查**：入库的 metadata（title）后来在哪里"长出来"？（答：**检索结果的 Content.metadata()**——模型收到的注入段带出处标记，回答引用"行业口径（仓储滞仓费惯例）"时的出处链路从摄取期就铺好。**出处在入口设计，不在出口补救**。）

### 步骤 3：两个契约补 contentRetriever

**三问**：①干什么——`ReviewAssistant` 与 `CrossReviewAssistant` 的 EXPLICIT 注解各补 `contentRetriever = "clauseRetriever"`；②为什么此刻——库与检索器就绪；③为什么这么写——**双契约同挂**（主审与交叉共享同一知识底座——比对的一致性前提：两边看到同样的证据）；**注解属性现役 5 项**（chatModel/tools/chatMemoryProvider/streamingChatModel/contentRetriever——全指定清单的第三次演进）。

两个接口文件的注解**各改一行**（其余逐字不动）：

```java
// ReviewAssistant 注解（★ 本步修改：补 contentRetriever）：
@AiService(wiringMode = EXPLICIT, chatModel = "openAiChatModel", tools = "clauseTools",
        chatMemoryProvider = "reviewMemoryProvider",
        streamingChatModel = "openAiStreamingChatModel",
        contentRetriever = "clauseRetriever")               // ★ 本步修改

// CrossReviewAssistant 注解（★ 本步修改：同补——双模型共享知识底座）：
@AiService(wiringMode = EXPLICIT, chatModel = "reasonerModel", tools = "clauseTools",
        contentRetriever = "clauseRetriever")               // ★ 本步修改
```

**✅ 立即验证**（重启）：

```
Started ApplicationDemo35 in 4.3 seconds
Netty started on port 8081
```

**一问自查**：检索注入与 v2 的 lookup_clause 工具会"重复劳动"吗？（答：会有一部分重叠（保密期限既在工具库里又在知识库）——**重叠无害且有益**：两个通道交叉印证同一口径，模型的证据更稳；真正要防的是"两通道口径冲突"——那是条款库与知识库维护者的治理问题（单一事实源纪律），不是框架问题。）

## 4. 验收标准（v6 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 检索注入生效 | 审阅仓储类合同，回答引用滞仓费 30% 惯例（未入库前此知识不存在） |
| 2 | 出处可溯 | 引用带知识条目标题（metadata 链路） |
| 3 | 双契约共享 | 交叉验证的两边都引用同一行业口径（底座共享） |
| 4 | 阈值纪律 | 无关查询不注入（minScore 0.6 拦噪声——问纯采购合同不出现仓储口径） |
| 5 | 显式 Bean | 三 Bean 亲手建（代码审读：无 starter 隐形库） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v6 的落点 |
|----------|-------------|
| ADR-3504（知识检索注入不烧死 Prompt + 出处） | metadata 摄取期挂出处（步骤 2）+ 检索注入（步骤 3） |
| 新增 ADR-3518 | 三 Bean 显式（隐形库坑防御）；检索参数宁缺毋滥（证据纪律数字化），见 09 篇总账 |
| 新增 ADR-3519 | 工具（精确查）与 RAG（模糊找）按知识性质分工并存，见 09 篇总账 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v6 的痛点（演进的真实驱动力）

1. **审了一堆合同，质量心里没数**——审阅准确率、双模型一致率、知识命中情况全无出口（v7 解决：报告汇总与抽检评估）

## 7. 合上书之前

**一句话带走**：**工具管精确、RAG 管模糊——知识按性质选通道；出处在摄取期设计，检索参数是证据纪律的数字化，三 Bean 显式是隐形坑的唯一防线。**

**合上书自测**：

1. 工具与 RAG 的分工判据？（回看 §1 表：精确/权威 vs 模糊/召回）
2. minScore=0.6 的取舍逻辑？（回看步骤 1 三问 ③：证据纪律高于召回率）
3. metadata 的出处链路从哪开始？（回看步骤 2 自查：摄取期）
4. 隐形 Bean 坑的防御与口诀？（回看图 ②：三 Bean 显式 + "EmbeddingStore 是谁"）
5. 双契约为什么同挂检索器？（回看步骤 3 三问 ③：比对的一致性前提）

**下一钩子**：能力全齐，最后一版算总账——报告汇总与抽检评估（[07-审阅报告与质量评估.md](07-审阅报告与质量评估.md)）。

## 8. 全篇回归验证

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | v2-v5 重放 | 工具/记忆/流式/交叉全绿（EXPLICIT 五属性并存） |
| 3 | 检索复验 | 仓储知识稳定引用（注入稳定） |
| 4 | 坑防御复验 | 删掉 store Bean 的演练：starter 静默接管（验证后恢复——坑的实证认知） |

→ [07-审阅报告与质量评估.md](07-审阅报告与质量评估.md)

## 变更史

- 2026-10-31：初版（LangChain4j 1.22.0 实证基线：`BgeSmallZhV15EmbeddingModel`（jar tf 实证类名）/`InMemoryEmbeddingStore`（主模块）/`EmbeddingStoreIngestor.builder().documentSplitter/embeddingModel/embeddingStore`（core jar）/`DocumentSplitters.recursive(300,30)`/`EmbeddingStoreContentRetriever.builder().maxResults/minScore` 全按本地 jar javap 与 [教程 27-LangChain4j框架] 07/08/10 篇口径）。
