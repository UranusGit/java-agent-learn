# 项目 01：智能文档助手 — 05-GraphRAG 知识图谱深化（迭代三）

> **定位**：迭代三——解决迭代二遗留的"多跳问题答不出"：用户问"安全合规总监的审批权限覆盖哪些部门的预算？"，答案分散在《组织架构》《安全管理制度》《预算审批权限矩阵》三份文档里，向量检索只能找到"最相似的一块"，无法把三块信息串起来。本迭代引入**知识图谱**：用 LLM 结构化输出抽取实体与关系、**进程内内存图**承载图谱（学习态）、查询路由让"单跳走向量、多跳走图遍历"、同 title 换版只重抽变更块。读完本篇，系统具备跨文档多跳问答能力。
>
> **本篇组织 = 步骤流**：8 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**——所有类只在被使用的步骤出现。
>
> **读者画像**：已完成 03 篇（混合检索 + 重排 + citations 已跑通），需要让系统回答跨文档多跳问题的开发者。
>
> **前置阅读**：[03-多源检索与重排](03-多源检索与重排.md)、[04-核心代码讲解](04-核心代码讲解.md)、[教程 08-架构师进阶/01-高级RAG与AgenticRAG](../../教程/08-架构师进阶/01-高级RAG与AgenticRAG.md)、[教程 02-SpringAI核心机制/04-结构化输出](../../教程/02-SpringAI核心机制/04-结构化输出.md)。消歧与社区检测的工程细节见 [附录 10-知识图谱工程/00-Neo4j落地GraphRAG](../../附录/10-知识图谱工程/00-Neo4j落地GraphRAG.md)；API 真实性以 [附录 05-SpringAI2-API基准](../../附录/05-SpringAI2-API基准/00-Advisor与ChatMemory.md) 为准。
>
> **铁律 0（本篇 API 实证记录）**：`entity(Class)` 与 `entity(Class, Consumer<EntityParamSpec>)` + `EntityParamSpec.validateSchema()`（spring-ai-client-chat-2.0.0 本地 jar javap 实证）、`PromptUserSpec.text(String)/param(String, Object)`（同上）、`EmbeddingModel.embed(String)` 返回 `float[]`（spring-ai-model-2.0.0 javap 实证）、`ObjectProvider.getIfAvailable()/ifAvailable(Consumer)`（spring-beans 实证）均真实存在；Neo4j 与 GDS 属生产态概念（本地未下载、未实证），只在 §6 以「概念代码」出现。**本篇延续 04 篇口径：检索-生成衔接在 `QaService` 显式编排，全包零自定义拦截器。**

---

## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | 多跳链推理（跨文档实体链）、实体别名消歧（"合规部"="法务合规部"）、问题类型路由（单跳零图谱成本）、文档换版增量更新 |
| **影响了哪些模块** | 新增 7 个类：`ExtractedTriples`（model）、`EntityExtractionService`、`GraphStore`、`GraphIngestService`、`QueryRouter`、`GraphSearchService`（service）、`GraphController`（controller）；增量改造 2 处：`EtlService`（图谱分支）、`QaService`（整类替换：路由分流 + 关系链上下文）。**pom 零新增依赖**（学习态全进程内） |
| **架构如何演进** | ETL 从"单管线（解析→分块→向量化）"演进为"**双分支**（向量分支 + 图谱分支，开关可回滚）"；检索从"固定混合检索"演进为"**路由式**：LLM 判定问题类型 → 单跳走向量、多跳追加图遍历、全局降级兜底" |
| **上一版痛点是什么** | ① 多跳问题：Top-5 里没有一块同时装下"总监→审批→覆盖部门"完整链条，答案残缺或幻觉拼接 ② 实体别名导致召回与图谱节点割裂 ③ 文档换版只能全量重建，成本与变更面积无关 ④ 关系型问题没有结构化依据可引用 |

## 2. 为什么向量检索答不了多跳问题

### 2.1 一个真实失败案例

用户问题：**"安全合规总监的审批权限覆盖哪些部门的预算？"**

答案链条：`安全合规总监`（组织架构文档）→ `安全管理制度` 规定其 `审批` `安全预算` → `预算审批权限矩阵` 规定覆盖范围是 `研发部/运维部`。

```mermaid
graph LR
    subgraph 答案链条["多跳问题的答案链条（跨 3 份文档）"]
        D1["《组织架构》<br/>定义：安全合规总监"]
        D2["《安全管理制度》<br/>规则：总监审批安全预算"]
        D3["《预算权限矩阵》<br/>覆盖：研发部与运维部"]
    end

    subgraph 向量检索["向量检索的实际行为"]
        R1["Top 命中：权限矩阵里<br/>与'预算审批'最像的一块<br/>（不含总监定义）"]
        R2["Top 命中：组织架构里<br/>与'安全合规'最像的一块<br/>（不含预算范围）"]
        R3["两块残缺信息<br/>→ 答不全或幻觉拼接"]
    end

    D1 -.->|"链条装不进<br/>同一块"| R2
    D3 -.->|"分块切断链条"| R1
    R1 --> R3
    R2 --> R3

    style 向量检索 fill:#ffcdd2
    style 答案链条 fill:#e3f2fd
```

问题的本质：**向量相似度度量的是"表面语义接近"，多跳问题需要的是"结构化关系推理"**。分块再聪明，也无法在一块里同时装下链条两端的实体——这正是知识图谱的用武之地。

> **深入理解 GraphRAG 的原理与边界** → [教程 08-架构师进阶/01-高级RAG与AgenticRAG §GraphRAG](../../教程/08-架构师进阶/01-高级RAG与AgenticRAG.md)：GraphRAG 与朴素 RAG 的能力边界、三元组抽取、图遍历检索的原理。

### 2.2 图谱补齐什么、不补什么（附成本账）

| 能力 | 向量/混合检索 | 知识图谱 | 本篇落地 |
|------|--------------|---------|---------|
| 单跳语义问答（"报销要谁审批"） | ✅ 强项 | ❌ 过度设计 | 继续走迭代二管线，**零图谱调用成本** |
| 多跳链推理（A 的 B 的 C） | ❌ 结构性缺失 | ✅ 图遍历直达 | 路由 MULTI_HOP → 锚点 2 跳展开 |
| 全局性总结（主题分布） | ❌ 只能采样 | ✅ 社区摘要 | 学习态兜底走混合检索，生产态见 §6.2 |
| 实体别名（合规部=法务合规部） | ⚠️ 割裂召回 | ✅ 节点归一 | 双层消歧（步骤 3） |

**成本账（"为多跳问题付钱，不为单跳问题付钱"）**：抽取按块计费（每块一次 LLM 调用），输出只有三元组、token 远小于输入，成本约为向量化的 3-5 倍。这笔钱只为 20% 左右的多跳/全局问题花——所以**查询路由（步骤 4）必须做对**：单跳问题绝不触发图谱路径。学习态的进程内内存图零运维成本，但**重启即清空**（与向量库、关键词索引同命），每步验证若重启过先重传语料。

## 3. 动手前：03 篇终态自检（2 分钟）

本篇建立在这些既有契约上（[00 §10.1] 账本：03 行；04 篇 §2.5 口径）：

- `RetrievalService.hybridSearch(String question)` 返回 Top-5 混合检索命中（`List<SearchResult>`）——本篇只**消费**它，不改动它
- `QaService` 显式三步编排（检索 → 组装 → 生成），`answer` 返回 `Mono<QaResponse>`、`answerStream` 返回 `Flux<AgentEvent>`
- `QaResponse(answer, citations, confident)`，`citations[].matchedChunkId` 可回溯真实块
- `EtlService.process(DocumentMeta)` 内部：`chunkingService.split(parse(meta))` → 批量 `vectorStore.add`

重启应用后先跑通自检，不过先回修 03 篇，不要带病进入本篇：

```bash
# 准备本篇三份语料（多跳链条刻意横跨三份文档；步骤 1-7 的验证都靠它们）
printf '组织架构制度。张明担任安全合规总监，安全合规总监隶属于执行委员会。法务合规部是公司合规事务归口部门，日常简称合规部。\n' > /tmp/doc-org.md
printf '安全管理制度。安全合规总监负责审批安全预算；单笔金额超过 50 万元的安全预算须报执行委员会复核。\n' > /tmp/doc-policy.md
printf '预算审批权限矩阵。安全预算的覆盖范围为研发部与运维部；市场部预算由市场总监审批，不在安全合规总监权限内。\n' > /tmp/doc-budget.md

# 自检 1：混合检索探针（03 篇终态端点）
curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@/tmp/doc-policy.md"
# 预期：返回 documentId，稍后 GET /demo01/documents/{id}/status 为 READY

# 自检 2：基线问答（迭代二行为）
curl -s -X POST http://localhost:8081/demo01/qa -H "Content-Type: application/json" \
  -d '{"question":"单笔金额超过 50 万元的安全预算需要谁复核？"}'
# 预期：answer 含"执行委员会"，citations 非空且 matchedChunkId 可回溯
```

#### 失败排查

自检 1 失败 → 回查 02 篇 ETL 链路；自检 2 失败 → 回查 03 篇问答链路。**注意**：内存向量库 + 内存关键词索引 +（本篇新增的）内存图谱都随重启清空——本篇每个步骤验证若重启过应用，先重传语料再验证。

本篇结束时你会新建/改造的结构总览（**代码按步骤逐步出现，不要提前抄**）：

```
demo.demo01
├── controller/
│   └── GraphController.java         # 步骤 1 建、2/4/5 扩：图谱探针与管理端点（/demo01/graph，条件装配）
├── service/
│   ├── EntityExtractionService.java  # 步骤 1：LLM 结构化抽取三元组（单块失败隔离）
│   ├── GraphStore.java               # 步骤 2 建、3/5/7 扩：进程内内存图（实体/邻接/别名/指纹四张表）
│   ├── GraphIngestService.java       # 步骤 2 建、3/7 扩：消歧归一 + 入图 + 同 title 换版增量
│   ├── QueryRouter.java              # 步骤 4：LLM 问题分类（SEMANTIC / MULTI_HOP / GLOBAL）
│   └── GraphSearchService.java       # 步骤 6：锚点 2 跳遍历 + 关系链上下文行
├── model/
│   └── ExtractedTriples.java         # 步骤 1：抽取结果 record（结构化输出的契约载体）
既有类增量：EtlService（步骤 2/7 追加图谱分支）、QaService（步骤 6 整类替换）；QaController/RetrievalService 零改动
```

---

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：图谱总开关 + 三元组抽取（LLM 结构化输出）

**三问**：① `EntityExtractionService` 是干什么的——把"自然语言块 → 结构化三元组"交给 LLM 结构化输出，它是图谱数据的**唯一源头**；② 为什么此刻需要——图谱分支（步骤 2）要往内存图里写节点和边，先得有产三元组的能力；③ 为什么这么写——`entity(ExtractedTriples.class, spec -> spec.validateSchema())` 让非法输出在入口被拦截（脏数据比缺数据更危险）；抽取独立 `ChatClient`（`Builder.build()` 新建，不带问答侧 `defaultSystem` 的"只依据参考信息回答"约束，否则污染抽取行为）；单块失败返回空结果并计数，5% 的抽取失败不能拖垮 100% 的文档 ETL。`app.graph.enabled` 是**图谱路径总开关**：全部图谱 Bean 挂 `@ConditionalOnProperty`，开关关闭即整体不装配——这就是 ADR 001-10 的可回滚路径。

`src/main/resources/application-demo01.yaml`（追加；profile 名与文件名逐字自洽，两段式见 01 篇步骤 1）：

```yaml
app:
  graph:
    enabled: true    # 图谱路径总开关：改为 false 或删除本键 → 全部图谱 Bean 不装配，系统回退迭代二行为（步骤 8 演练回退）
```

`demo/demo01/model/ExtractedTriples.java`（新建）：

```java
package demo.demo01.model;

import java.util.List;

/** LLM 实体关系抽取结果（结构化输出载体：record 字段名即给模型的 Schema 契约）。 */
public record ExtractedTriples(List<Triple> triples) {

    /** 单条三元组：头实体/类型、关系、尾实体/类型、原文依据（引用溯源在图谱侧的延续）。 */
    public record Triple(
            String subject,       // 头实体（规范全称，如：安全合规总监）
            String subjectType,   // PERSON / ROLE / DEPARTMENT / DOCUMENT / SYSTEM / POLICY / OTHER
            String predicate,     // 关系动词短语（如：隶属于 / 审批 / 覆盖）
            String object,        // 尾实体（规范全称）
            String objectType,    // 同 subjectType
            String evidence       // 抽取依据（原文片段，人工审计与回溯用）
    ) {}
}
```

`demo/demo01/service/EntityExtractionService.java`（新建）：

```java
package demo.demo01.service;

import demo.demo01.model.ExtractedTriples;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/** 实体关系抽取：LLM 结构化输出把自然语言块变成三元组（图谱数据的唯一源头）。 */
@Service
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class EntityExtractionService {

    private static final String EXTRACTION_PROMPT = """
            你是企业文档知识图谱的实体关系抽取器。从文本块中抽取实体与关系三元组。
            抽取规则：
            1. 实体类型限定：PERSON（人）、ROLE（岗位/职级）、DEPARTMENT（部门）、
               DOCUMENT（制度文档）、SYSTEM（系统/工具）、POLICY（制度/规则）、OTHER。
            2. 关系用短动词或动词短语（如：隶属于、审批、负责、覆盖、定义于）。
            3. 只抽取有明确依据的事实；evidence 填原文片段，不推断、不脑补。
            4. 没有可抽取内容时 triples 返回空列表，不要编造。
            5. 实体名用原文规范全称（"法务合规部"不要缩写成"合规部"）。

            文本块：{chunk}
            """;

    private final ChatClient chatClient;

    public EntityExtractionService(ChatClient.Builder chatClientBuilder) {
        // 不复用问答的 ChatClient Bean：它的 defaultSystem 带"只依据参考信息回答"约束，会污染抽取行为
        this.chatClient = chatClientBuilder.build();
    }

    /** 单块抽取：validateSchema() 让非法输出在入口被拦截，由调用方兜底（失败隔离）。 */
    public ExtractedTriples extract(Document chunk) {
        return chatClient.prompt()
                .user(u -> u.text(EXTRACTION_PROMPT).param("chunk", chunk.getText()))
                .call()
                .entity(ExtractedTriples.class, spec -> spec.validateSchema());
    }

    /** 批量抽取 + 失败隔离：单块失败记空结果并计数，不拖垮整篇文档。结果与入参顺序一一对应。 */
    public ExtractionBatch extractBatch(List<Document> chunks) {
        List<ExtractedTriples> results = new ArrayList<>(chunks.size());
        int failed = 0;
        for (Document chunk : chunks) {
            try {
                results.add(extract(chunk));
            } catch (Exception e) {
                failed++;
                results.add(new ExtractedTriples(List.of()));
            }
        }
        return new ExtractionBatch(results, failed);
    }

    /** 批次结果：batches 与入参 chunks 同序 + 失败块计数（日志上报用）。 */
    public record ExtractionBatch(List<ExtractedTriples> batches, int failedChunks) {}
}
```

`demo/demo01/controller/GraphController.java`（新建——薄壳：只转发，图谱逻辑全在 service；端点随步骤逐步追加）：

```java
package demo.demo01.controller;

import demo.demo01.model.ExtractedTriples;
import demo.demo01.service.EntityExtractionService;

import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 图谱探针与管理端点：抽取质量、实体清单、路由决策、关系链的接口可观察出口。 */
@RestController
@RequestMapping("/demo01/graph")
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphController {

    private final EntityExtractionService extractionService;

    public GraphController(EntityExtractionService extractionService) {
        this.extractionService = extractionService;
    }

    /** 抽取探针：给定一段文本，返回 LLM 抽出的三元组（步骤 2 起追加更多端点）。 */
    public record ExtractRequest(String text) {}

    @PostMapping("/extract")
    public ExtractedTriples extract(@RequestBody ExtractRequest req) {
        return extractionService.extract(new Document(req.text(), Map.of()));
    }
}
```

**✅ 立即验证**（改完 yaml 后重启应用，让开关与新增 Bean 生效）：

```bash
curl -s -X POST http://localhost:8081/demo01/graph/extract \
  -H "Content-Type: application/json" \
  -d '{"text":"安全合规总监隶属于执行委员会，负责审批安全预算，预算覆盖研发部与运维部。"}'
# 预期输出（三元组条数与谓词措辞因模型而异，字段结构必须一致）：
# {"triples":[
#   {"subject":"安全合规总监","subjectType":"ROLE","predicate":"隶属于","object":"执行委员会","objectType":"OTHER","evidence":"安全合规总监隶属于执行委员会"},
#   {"subject":"安全合规总监","subjectType":"ROLE","predicate":"审批","object":"安全预算","objectType":"POLICY","evidence":"负责审批安全预算"},
#   {"subject":"安全预算","subjectType":"POLICY","predicate":"覆盖","object":"研发部","objectType":"DEPARTMENT","evidence":"预算覆盖研发部"}]}

# 对照组：无实体文本 → 空列表，不编造
curl -s -X POST http://localhost:8081/demo01/graph/extract \
  -H "Content-Type: application/json" -d '{"text":"今天天气不错。"}'
# 预期输出：{"triples":[]}
```

#### 失败排查

404 → `app.graph.enabled` 没配上（yaml 追加块是否抄对、文件名是否 `application-demo01.yaml`、是否重启）；triples 恒为空 → 文本没有明确实体关系，换 §3 语料里的句子；500 且日志有结构化输出解析异常 → 确认 Spring AI 为 2.0.0（`entity(Class, spec)` 是 2.0 签名，回查 [附录 05-SpringAI2-API基准](../../附录/05-SpringAI2-API基准/00-Advisor与ChatMemory.md)）。

---

### 步骤 2：进程内内存图 + ETL 图谱分支

**三问**：① `GraphStore` 是干什么的——学习态的图谱本体：实体表 + 出边邻接表 + 别名词典 + 文档提及表四张并发 Map，对应生产态 Neo4j 的节点/关系/别名/文档提及四类结构（§6.1），方法签名两态一致；② 为什么此刻需要——三元组有了，要有个地方"以实体为节点、以关系为边"地存起来，向量库装不下结构；③ 为什么这么写——`upsertTriple` 在入口做规范名归一（`canonical`）保证"同实体只有一个节点"（消歧的物理基础），同 (谓词, 尾实体, 分块) 重复写入自动跳过（生产态 Cypher MERGE 的幂等语义，换版重传不产生重复边）；`linkDocument` 记录"文档提及了哪些实体"，`docCount` 是步骤 7 增量更新判断实体去留的引用计数。`EtlService` 的图谱分支挂在向量化之后：**图谱是增强能力，失败只告警不置 FAILED**，不拖垮向量主链路。

`demo/demo01/service/GraphStore.java`（新建）：

```java
package demo.demo01.service;

import demo.demo01.model.ExtractedTriples.Triple;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 进程内内存图（学习态）：实体表 + 出边邻接表 + 别名词典 + 文档提及表。
 * 四张 Map 对应生产态 Neo4j 的四类结构（§6.1），方法签名两态一致——升级只换实现类。
 */
@Component
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphStore {

    private static final Logger log = LoggerFactory.getLogger(GraphStore.class);

    /** 实体节点：规范全称唯一（消歧的物理基础）。 */
    public record Entity(String name, String type) {}

    /** 关系边：谓词 + 尾实体 + 证据（原文片段 + 分块 id——图遍历答案的引用溯源）。 */
    public record Relation(String predicate, String to, String evidence, String chunkId) {}

    /** 管理端点视图：实体 + 引用计数 + 挂着的别名。 */
    public record EntityView(String name, String type, int docCount, List<String> aliases) {}

    /** 规则层别名词典（零成本先跑）：别名 → 规范全称（源自 HR 组织术语表）。 */
    private final Map<String, String> aliasDict = new ConcurrentHashMap<>(Map.of("合规部", "法务合规部"));

    private final Map<String, Entity> entities = new ConcurrentHashMap<>();
    private final Map<String, Integer> docCounts = new ConcurrentHashMap<>();
    private final Map<String, List<Relation>> edges = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> docMentions = new ConcurrentHashMap<>();

    /** 规范名解析：词典命中即归一（语义层兜底在步骤 3 接入）。 */
    public String canonical(String name) {
        return aliasDict.getOrDefault(name, name);
    }

    /** 三元组入图（生产态 Cypher MERGE 的幂等语义）：同 (谓词, 尾实体, 分块) 重复写入自动跳过。 */
    public void upsertTriple(Triple triple, String chunkId) {
        String subject = canonical(triple.subject());
        String object = canonical(triple.object());
        entities.putIfAbsent(subject, new Entity(subject, triple.subjectType()));
        entities.putIfAbsent(object, new Entity(object, triple.objectType()));
        List<Relation> relations = edges.computeIfAbsent(subject, k -> new CopyOnWriteArrayList<>());
        boolean exists = relations.stream().anyMatch(r -> r.predicate().equals(triple.predicate())
                && r.to().equals(object) && r.chunkId().equals(chunkId));
        if (!exists) {
            relations.add(new Relation(triple.predicate(), object, triple.evidence(), chunkId));
        }
    }

    /** 登记"文档-实体"提及：docCount 是增量更新判断实体去留的引用计数；重复登记不重复计数。 */
    public synchronized void linkDocument(String documentId, Collection<String> canonicalNames) {
        Set<String> existing = docMentions.get(documentId);
        Set<String> fresh = new HashSet<>(canonicalNames);
        if (existing != null) {
            fresh.removeAll(existing);
            existing.addAll(fresh);
        } else {
            docMentions.put(documentId, fresh);
        }
        fresh.forEach(name -> docCounts.merge(name, 1, Integer::sum));
        log.info("[graph] 文档提及登记 documentId={} 新增实体={}", documentId, fresh.size());
    }

    /** 实体清单视图（GET /demo01/graph/entities 的出口）。 */
    public List<EntityView> entitiesView() {
        return entities.values().stream()
                .map(e -> new EntityView(e.name(), e.type(),
                        docCounts.getOrDefault(e.name(), 0), aliasesOf(e.name())))
                .toList();
    }

    private List<String> aliasesOf(String canonicalName) {
        return aliasDict.entrySet().stream()
                .filter(e -> e.getValue().equals(canonicalName))
                .map(Map.Entry::getKey)
                .toList();
    }
}
```

`demo/demo01/service/GraphIngestService.java`（新建）：

```java
package demo.demo01.service;

import demo.demo01.model.ExtractedTriples.Triple;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 图谱写入：抽取批次 → 内存图 upsert → 文档提及登记（ETL 图谱分支的执行体）。 */
@Service
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphIngestService {

    private static final Logger log = LoggerFactory.getLogger(GraphIngestService.class);

    private final EntityExtractionService extractionService;
    private final GraphStore graphStore;

    public GraphIngestService(EntityExtractionService extractionService, GraphStore graphStore) {
        this.extractionService = extractionService;
        this.graphStore = graphStore;
    }

    /** 一篇文档全部分块入图：抽取（失败隔离）→ upsert → 提及登记。返回写入关系数。 */
    public long ingestDocument(String documentId, List<Document> chunks) {
        EntityExtractionService.ExtractionBatch batch = extractionService.extractBatch(chunks);
        long written = 0;
        Set<String> mentioned = new HashSet<>();
        for (int i = 0; i < chunks.size(); i++) {
            String chunkId = chunks.get(i).getId();
            for (Triple triple : batch.batches().get(i).triples()) {
                graphStore.upsertTriple(triple, chunkId);
                mentioned.add(graphStore.canonical(triple.subject()));
                mentioned.add(graphStore.canonical(triple.object()));
                written++;
            }
        }
        graphStore.linkDocument(documentId, mentioned);
        log.info("[graph] 图谱构建完成 documentId={} 关系数={} 抽取失败块={}",
                documentId, written, batch.failedChunks());
        return written;
    }
}
```

`demo/demo01/service/EtlService.java`（两处整段替换，锚点为 02 篇终态真实代码）：

改前（字段 + 构造器）：

```java
    private final VectorStore vectorStore;

    private final ChunkingService chunkingService;   // 段落感知分块（02 篇步骤 2）

    private final HeaderFooterFilter headerFooterFilter;   // 页眉页脚过滤（02 篇步骤 5，只用于 Tika 分支）

    public EtlService(VectorStore vectorStore, ChunkingService chunkingService,
                      HeaderFooterFilter headerFooterFilter) {
        this.vectorStore = vectorStore;
        this.chunkingService = chunkingService;
        this.headerFooterFilter = headerFooterFilter;
    }
```

改后（字段 + 构造器，**本步新增** `ObjectProvider<GraphIngestService>`——条件装配 Bean 可能缺席，`getIfAvailable()` 返回 null 而不是启动报错；同时补 `import org.springframework.beans.factory.ObjectProvider;`）：

```java
    private final VectorStore vectorStore;

    private final ChunkingService chunkingService;   // 段落感知分块（02 篇步骤 2）

    private final HeaderFooterFilter headerFooterFilter;   // 页眉页脚过滤（02 篇步骤 5，只用于 Tika 分支）

    private final ObjectProvider<GraphIngestService> graphIngest;   // 图谱分支（本步新增，开关关闭时缺席）

    public EtlService(VectorStore vectorStore, ChunkingService chunkingService,
                      HeaderFooterFilter headerFooterFilter,
                      ObjectProvider<GraphIngestService> graphIngest) {
        this.vectorStore = vectorStore;
        this.chunkingService = chunkingService;
        this.headerFooterFilter = headerFooterFilter;
        this.graphIngest = graphIngest;
    }
```

改前（`process` 方法的返回段）：

```java
            log.info("向量化完成 documentId={} chunks={} 批次={}", meta.id(),
                    chunks.size(), (chunks.size() + BATCH_SIZE - 1) / BATCH_SIZE);
            return meta.withStatus(DocumentStatus.READY).withResult(chunks.size(), null);
```

改后（向量化完成后追加图谱分支，**本步新增**；失败只告警——图谱是增强能力，不能把向量已成功的文档拖成 FAILED）：

```java
            log.info("向量化完成 documentId={} chunks={} 批次={}", meta.id(),
                    chunks.size(), (chunks.size() + BATCH_SIZE - 1) / BATCH_SIZE);
            // 图谱分支（本步新增）：抽取 + 入图，与向量化同属 ETL 双分支
            graphIngest.ifAvailable(g -> {
                try {
                    g.ingestDocument(meta.id().toString(), chunks);
                } catch (Exception ge) {
                    log.warn("图谱分支失败 documentId={} reason={}", meta.id(), ge.getMessage());
                }
            });
            return meta.withStatus(DocumentStatus.READY).withResult(chunks.size(), null);
```

`demo/demo01/controller/GraphController.java`（**整类替换**——新增实体清单端点，其余与步骤 1 一致）：

```java
package demo.demo01.controller;

import demo.demo01.model.ExtractedTriples;
import demo.demo01.service.EntityExtractionService;
import demo.demo01.service.GraphStore;

import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 图谱探针与管理端点：抽取质量、实体清单的接口可观察出口（路由/路径端点随步骤 4/5 追加）。 */
@RestController
@RequestMapping("/demo01/graph")
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphController {

    private final EntityExtractionService extractionService;
    private final GraphStore graphStore;

    public GraphController(EntityExtractionService extractionService, GraphStore graphStore) {
        this.extractionService = extractionService;
        this.graphStore = graphStore;
    }

    /** 抽取探针：给定一段文本，返回 LLM 抽出的三元组（抽取质量的人工抽查出口）。 */
    public record ExtractRequest(String text) {}

    @PostMapping("/extract")
    public ExtractedTriples extract(@RequestBody ExtractRequest req) {
        return extractionService.extract(new Document(req.text(), Map.of()));
    }

    /** 实体清单：消歧是否归一、docCount 引用计数是否正确，都从这里看。 */
    @GetMapping("/entities")
    public List<GraphStore.EntityView> entities() {
        return graphStore.entitiesView();
    }
}
```

**✅ 立即验证**（重启应用——内存图/向量库/关键词索引全部清空，重传 §3 三份语料）：

```bash
for f in doc-org doc-policy doc-budget; do
  curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@/tmp/$f.md"
  echo
done
# 预期输出（三份各一条；status=UPLOADING，稍后轮询 READY）：
# {"documentId":"aa01...","title":"doc-org.md","status":"UPLOADING","chunkCount":0}
# {"documentId":"aa02...","title":"doc-policy.md","status":"UPLOADING","chunkCount":0}
# {"documentId":"aa03...","title":"doc-budget.md","status":"UPLOADING","chunkCount":0}

grep "\[graph\]" 应用日志
# 预期输出（每份文档两行；实体数/关系数随抽取结果浮动）：
# [graph] 文档提及登记 documentId=aa01... 新增实体=4
# [graph] 图谱构建完成 documentId=aa01... 关系数=4 抽取失败块=0

curl http://localhost:8081/demo01/graph/entities
# 预期输出（节选——"合规部"没有独立节点，已被词典归一进"法务合规部"的 aliases）：
# [{"name":"安全合规总监","type":"ROLE","docCount":3,"aliases":[]},
#  {"name":"法务合规部","type":"DEPARTMENT","docCount":1,"aliases":["合规部"]},
#  {"name":"安全预算","type":"POLICY","docCount":2,"aliases":[]},
#  {"name":"研发部","type":"DEPARTMENT","docCount":1,"aliases":[]}]
```

#### 失败排查

实体清单空 → 图谱分支没执行（先 grep "向量化完成" 确认向量路正常，再查 `GraphIngestService` 是否在 `demo.demo01.service` 包下被扫描）；出现"合规部"独立节点 → `upsertTriple` 入口的 `canonical` 归一被漏抄；docCount 全 0 → `linkDocument` 没被调用。

---

### 步骤 3：实体消歧（规则词典先跑，语义兜底）

**三问**：① 它是干什么的——把"合规部 / 法务合规部 / 法务及合规部"这类**同一实体的不同写法**归一到一个节点，别名挂在该节点下；② 为什么此刻需要——步骤 2 的验证已经看到"合规部"被词典归一，但词典只覆盖**已知**写法，新文档冒出的非标准写法会建成重复节点，多跳链在重复节点处断裂；③ 为什么这么写——双层策略按成本排序：规则词典查 Map 零成本先跑；没命中的新实体名用 `EmbeddingModel.embed(name)` 与**同类型**已有实体比余弦相似度，≥ 0.90 判为同一实体挂别名（`KNOWN_AS` 的进程内形态），低于阈值才建新节点——按类型分桶是为了避免"法务合规部（部门）"和"合规总监（岗位）"这类跨类型误合并。消歧逻辑放 `GraphIngestService`（它持有 EmbeddingModel 与向量缓存），`GraphStore` 只存结果——数据与策略分家，换生产态时策略类整体替换。

`demo/demo01/service/GraphStore.java`（两处整段替换，锚点为步骤 2 真实代码）：

改前（`canonical` 方法）：

```java
    /** 规范名解析：词典命中即归一（语义层兜底在步骤 3 接入）。 */
    public String canonical(String name) {
        return aliasDict.getOrDefault(name, name);
    }
```

改后（`canonical` 升级 + 三个**本步新增**方法；补 `import java.util.ArrayList;`）：

```java
    /** 语义层别名（本步新增）：别名 → 规范全称（Embedding 近邻判定挂入）。 */
    private final Map<String, String> semanticAliases = new ConcurrentHashMap<>();

    /** 规范名解析（本步升级）：规则词典先跑，语义别名兜底。 */
    public String canonical(String name) {
        String mapped = aliasDict.getOrDefault(name, name);
        return semanticAliases.getOrDefault(mapped, mapped);
    }

    /** 本步新增：挂语义别名（消歧判定为同一实体时调用）。 */
    public void addAlias(String alias, String canonicalName) {
        semanticAliases.put(alias, canonicalName);
    }

    /** 本步新增：实体是否已存在（消歧短路判断用）。 */
    public boolean hasEntity(String name) {
        return entities.containsKey(name);
    }
```

改前（`aliasesOf` 方法）：

```java
    private List<String> aliasesOf(String canonicalName) {
        return aliasDict.entrySet().stream()
                .filter(e -> e.getValue().equals(canonicalName))
                .map(Map.Entry::getKey)
                .toList();
    }
```

改后（两层词典都算别名——`toList()` 不可变，这里改用 `ArrayList` 收集）：

```java
    private List<String> aliasesOf(String canonicalName) {
        List<String> aliases = new ArrayList<>();
        aliasDict.forEach((alias, canonical) -> {
            if (canonical.equals(canonicalName)) {
                aliases.add(alias);
            }
        });
        semanticAliases.forEach((alias, canonical) -> {
            if (canonical.equals(canonicalName)) {
                aliases.add(alias);
            }
        });
        return aliases;
    }
```

`demo/demo01/service/GraphIngestService.java`（三处增量——构造器整段替换、入图循环体整段替换、类尾追加；锚点均为步骤 2 真实代码）：

改前（构造器）：

```java
    public GraphIngestService(EntityExtractionService extractionService, GraphStore graphStore) {
        this.extractionService = extractionService;
        this.graphStore = graphStore;
    }
```

改后（**本步新增** `EmbeddingModel` 注入；补 `import org.springframework.ai.embedding.EmbeddingModel;` 与 `import java.util.Map;`、`import java.util.concurrent.ConcurrentHashMap;`）：

```java
    private final EmbeddingModel embeddingModel;

    public GraphIngestService(EntityExtractionService extractionService, GraphStore graphStore,
                              EmbeddingModel embeddingModel) {
        this.extractionService = extractionService;
        this.graphStore = graphStore;
        this.embeddingModel = embeddingModel;
    }
```

追加到类尾（**本步新增**以下常量、字段与方法——`nameVectors` 缓存实体名向量，`normalize`/`disambiguate`/`nearestOf`/`cosine` 构成消歧管线）：

```java
    /** 语义消歧阈值：同类型实体余弦 ≥ 此值判为同一实体（按你的 Embedding 模型实测校准）。 */
    private static final double ALIAS_SIMILARITY = 0.90;

    /** 实体名向量缓存：规范名 → 向量（消歧比对用，避免重复调用 Embedding API）。 */
    private final Map<String, float[]> nameVectors = new ConcurrentHashMap<>();

    /** 消歧归一：三元组两端的实体名先过词典与语义近邻，再入图。 */
    private Triple normalize(Triple triple) {
        String subject = disambiguate(triple.subject(), triple.subjectType());
        String object = disambiguate(triple.object(), triple.objectType());
        return new Triple(subject, triple.subjectType(), triple.predicate(),
                object, triple.objectType(), triple.evidence());
    }

    /** 消歧：词典命中→归一；图中已有→复用；语义近邻≥阈值→挂别名；否则当新实体并缓存向量。 */
    private String disambiguate(String name, String type) {
        String mapped = graphStore.canonical(name);
        if (!mapped.equals(name) || graphStore.hasEntity(mapped)) {
            nameVectors.computeIfAbsent(mapped, n -> embeddingModel.embed(n));
            return mapped;
        }
        float[] vector = embeddingModel.embed(name);
        String nearest = nearestOf(vector, type);
        if (nearest != null) {
            graphStore.addAlias(name, nearest);
            log.info("[graph] 语义消歧 {} → {}（挂别名）", name, nearest);
            return nearest;
        }
        nameVectors.put(name, vector);
        return name;
    }

    /** 同类型实体中与 vector 余弦最高且 ≥ 阈值者；无则 null（按类型分桶防跨类型误合并）。 */
    private String nearestOf(float[] vector, String type) {
        String best = null;
        double bestScore = ALIAS_SIMILARITY;
        for (GraphStore.EntityView view : graphStore.entitiesView()) {
            float[] candidate = nameVectors.get(view.name());
            if (candidate != null && view.type().equals(type)) {
                double score = cosine(vector, candidate);
                if (score > bestScore) {
                    bestScore = score;
                    best = view.name();
                }
            }
        }
        return best;
    }

    private double cosine(float[] a, float[] b) {
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB) + 1e-9);
    }
```

`demo/demo01/service/GraphIngestService.java` 的 `ingestDocument` 入图循环体（**整段替换**）——

改前（步骤 2 真实代码）：

```java
            for (Triple triple : batch.batches().get(i).triples()) {
                graphStore.upsertTriple(triple, chunkId);
                mentioned.add(graphStore.canonical(triple.subject()));
                mentioned.add(graphStore.canonical(triple.object()));
                written++;
            }
```

改后（**本步新增**消歧归一：入图前先过词典与语义近邻）：

```java
            for (Triple triple : batch.batches().get(i).triples()) {
                Triple normalized = normalize(triple);
                graphStore.upsertTriple(normalized, chunkId);
                mentioned.add(normalized.subject());
                mentioned.add(normalized.object());
                written++;
            }
```

消歧决策全貌：

```mermaid
flowchart TB
    NEW["抽取实体名<br/>'合规部'（DEPARTMENT）"] --> RULE{"规则词典命中？"}
    RULE -->|"是"| MAP["映射规范名<br/>'法务合规部'"]
    RULE -->|"否"| OWN{"图中已有同名实体？"}
    OWN -->|"是"| REUSE["复用已有节点"]
    OWN -->|"否"| EMB["embed(实体名)<br/>与同类型实体比余弦"]
    EMB --> SIM{"最高相似度 ≥ 0.90？"}
    SIM -->|"是"| ALIAS["挂别名到该实体<br/>（返回规范名）"]
    SIM -->|"否"| CREATE["按新实体入图"]
    MAP --> DONE["upsertTriple 入图"]
    REUSE --> DONE
    ALIAS --> DONE
    CREATE --> DONE
    style RULE fill:#fff9c4
    style SIM fill:#fff9c4
    style ALIAS fill:#c8e6c9
```

> **消歧的边界情况（不同实体高相似怎么办、社区摘要生成策略）** → [附录 10-知识图谱工程/00-Neo4j落地GraphRAG](../../附录/10-知识图谱工程/00-Neo4j落地GraphRAG.md)。

**✅ 立即验证**（Bean 签名变了，重启应用 → 重传 §3 三份语料重建图谱）：

```bash
# 1) 词典层：org 文档里"简称合规部"——实体清单里不应有"合规部"独立节点
curl -s http://localhost:8081/demo01/graph/entities | grep -c '"name":"合规部"'
# 预期输出：0（换 grep '"name":"法务合规部"' 应为 1——归一生效）

# 2) 语义层：传一份词典没覆盖的非标准写法文档
printf '法务及合规部的年度审查计划由张明签发。\n' > /tmp/doc-legal-alt.md
curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@/tmp/doc-legal-alt.md"
# 稍候状态 READY 后：
curl -s http://localhost:8081/demo01/graph/entities | grep -c '"name":"法务及合规部"'
# 预期输出：0（没有独立节点）；同时日志出现：
# [graph] 语义消歧 法务及合规部 → 法务合规部（挂别名）
# 且"法务合规部"条目的 aliases 含"法务及合规部"（相似度判定为示意，阈值按实测校准）
```

#### 失败排查

语义别名没挂 → 相似度低于阈值（临时把 `ALIAS_SIMILARITY` 降到 0.80 复测，确认是阈值问题再回调）；不同实体被误合并 → 阈值过松或没按 type 分桶；embed 报错 → Embedding 配置未就绪（回查 01 篇 `spring.ai.openai.embedding` 配置）。

---

### 步骤 4：查询路由（LLM 分类，单跳零图谱成本的闸门）

**三问**：① `QueryRouter` 是干什么的——用一次轻量 LLM 结构化输出判定问题类型：SEMANTIC（单点事实，走向量）、MULTI_HOP（跨文档关系链，追加图遍历）、GLOBAL（全局总结，学习态降级兜底）；② 为什么此刻需要——抽取成本是向量化的 3-5 倍（§2.2），如果每个问题都跑图遍历，80% 的单跳问题在为用不上的能力付钱——路由是成本闸门；③ 为什么这么写——分类结果带 `anchorEntities`（多跳锚点，规范全称）与 `reason`（审计用）；同样是独立 `ChatClient`（不带问答侧系统提示词）。路由本身约 200-400ms 的延迟，缓解手段：高频问题缓存路由结果、含"哪些部门/谁/链路/关系"的问题走关键词短路——学习态先不做，量化后按需加。

`demo/demo01/service/QueryRouter.java`（新建）：

```java
package demo.demo01.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;

/** 查询路由：LLM 结构化输出判定问题类型，决定检索路径（单跳零图谱成本的关键闸门）。 */
@Service
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class QueryRouter {

    public enum Route { SEMANTIC, MULTI_HOP, GLOBAL }

    /** 路由决策：路径 + 多跳锚点实体（规范全称）+ 理由（审计用）。 */
    public record RouteDecision(Route route, List<String> anchorEntities, String reason) {}

    private static final String ROUTING_PROMPT = """
            判定用户问题的检索路径。
            路径定义：
            - SEMANTIC：单点事实/定义/流程问题，一次语义检索即可回答（例：出差报销要谁审批？）
            - MULTI_HOP：需要跨文档串联两个以上实体的关系链才能回答
              （例：安全合规总监的审批权限覆盖哪些部门的预算？）
            - GLOBAL：对文档集合的整体性总结/统计/主题分析（例：这批制度文档覆盖哪些主题？）
            MULTI_HOP 时在 anchorEntities 列出问题中出现的锚点实体（规范全称）。

            用户问题：{question}
            """;

    private final ChatClient chatClient;

    public QueryRouter(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    public RouteDecision route(String question) {
        return chatClient.prompt()
                .user(u -> u.text(ROUTING_PROMPT).param("question", question))
                .call()
                .entity(RouteDecision.class);
    }
}
```

`demo/demo01/controller/GraphController.java`（**整类替换**——新增路由探针端点；补 `import demo.demo01.service.QueryRouter;`、`import org.springframework.web.bind.annotation.RequestParam;`、`import org.springframework.web.bind.annotation.GetMapping;` 已有）：

```java
package demo.demo01.controller;

import demo.demo01.model.ExtractedTriples;
import demo.demo01.service.EntityExtractionService;
import demo.demo01.service.GraphStore;
import demo.demo01.service.QueryRouter;

import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 图谱探针与管理端点：抽取/实体/路由的接口可观察出口（路径端点随步骤 5 追加）。 */
@RestController
@RequestMapping("/demo01/graph")
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphController {

    private final EntityExtractionService extractionService;
    private final GraphStore graphStore;
    private final QueryRouter queryRouter;

    public GraphController(EntityExtractionService extractionService, GraphStore graphStore,
                           QueryRouter queryRouter) {
        this.extractionService = extractionService;
        this.graphStore = graphStore;
        this.queryRouter = queryRouter;
    }

    /** 抽取探针：给定一段文本，返回 LLM 抽出的三元组。 */
    public record ExtractRequest(String text) {}

    @PostMapping("/extract")
    public ExtractedTriples extract(@RequestBody ExtractRequest req) {
        return extractionService.extract(new Document(req.text(), Map.of()));
    }

    /** 实体清单：消歧是否归一、docCount 引用计数是否正确，都从这里看。 */
    @GetMapping("/entities")
    public List<GraphStore.EntityView> entities() {
        return graphStore.entitiesView();
    }

    /** 路由探针：任意问题的分类结果与锚点实体（路由质量的人工抽查出口）。 */
    @GetMapping("/route")
    public QueryRouter.RouteDecision route(@RequestParam String q) {
        return queryRouter.route(q);
    }
}
```

路由分流全貌（步骤 6 接进问答编排）：

```mermaid
flowchart TB
    Q["用户问题"] --> RT{"QueryRouter<br/>LLM 分类"}
    RT -->|"SEMANTIC（约八成）"| HY["混合检索 Top-5<br/>（迭代二管线，零图谱成本）"]
    RT -->|"MULTI_HOP（约两成）"| BOTH["混合检索 + 图遍历"]
    RT -->|"GLOBAL（长尾）"| HY2["混合检索兜底<br/>（社区摘要在生产态 §6.2）"]
    BOTH --> G["锚点 2 跳展开<br/>关系链行（证据 chunkId）"]
    HY --> CTX["组装上下文<br/>文档块 + 关系链 → LLM"]
    G --> CTX
    HY2 --> CTX
    style RT fill:#fff9c4
    style G fill:#c8e6c9
    style HY fill:#e3f2fd
```

**✅ 立即验证**（重启应用后重传 §3 三份语料，然后打路由探针）：

```bash
curl -s "http://localhost:8081/demo01/graph/route?q=安全合规总监的审批权限覆盖哪些部门的预算"
# 预期输出（reason 措辞因模型而异）：
# {"route":"MULTI_HOP","anchorEntities":["安全合规总监"],"reason":"需要串联总监、审批权限、覆盖部门的关系链"}

curl -s "http://localhost:8081/demo01/graph/route?q=单笔金额超过 50 万元的安全预算需要谁复核"
# 预期输出：
# {"route":"SEMANTIC","anchorEntities":[],"reason":"单点事实问题，一次语义检索即可回答"}

curl -s "http://localhost:8081/demo01/graph/route?q=这批制度文档主要覆盖哪些主题"
# 预期输出：
# {"route":"GLOBAL","anchorEntities":[],"reason":"对文档集合的整体性总结"}
```

#### 失败排查

三类全判成同一路 → 提示词的路径定义与示例被删改（核对 `ROUTING_PROMPT`）；route=MULTI_HOP 但 anchorEntities 为空 → "列出锚点实体"约束丢失；分类抖动大 → 每题连打 3 次取多数（LLM 分类有固有抖动，评估口径见 §5 验收 4）。

---

### 步骤 5：图遍历检索（锚点 2 跳展开）

**三问**：① `pathsFrom` 是干什么的——拿锚点实体，在图上沿关系边走 2 跳，产出"from -[hop1]-> via -[hop2]-> to"的关系链条目，每条带证据分块 id——多跳答案的结构化依据；② 为什么此刻需要——路由（步骤 4）已经能识别 MULTI_HOP 并给出锚点，还缺执行环节；本步先用探针端点把"链找得对不对"单独验证掉，下一帧（步骤 6）再接进问答；③ 为什么这么写——遍历放在 `GraphStore.pathsFrom`（数据就地遍历，锚点先过 `canonical` 归一——别名锚点同样可达；生产态换 Cypher 多跳时只动这一个方法）。

`demo/demo01/service/GraphStore.java`（**本步新增**——追加到类尾；补 `import java.util.ArrayList;`）：

```java
    // ===== 步骤 5 新增：多跳遍历 =====

    /** 锚点出发的 2 跳关系路径（图遍历检索的数据源；生产态对应 Cypher 多跳 MATCH）。 */
    public List<GraphPath> pathsFrom(List<String> anchors) {
        List<GraphPath> paths = new ArrayList<>();
        for (String anchor : anchors) {
            String from = canonical(anchor);
            for (Relation first : edges.getOrDefault(from, List.of())) {
                for (Relation second : edges.getOrDefault(first.to(), List.of())) {
                    paths.add(new GraphPath(from, first.predicate(), first.to(),
                            second.predicate(), second.to(), second.chunkId()));
                }
            }
        }
        return paths;
    }

    /** 一条关系链：from -[hop1]-> via -[hop2]-> to，末端关系带证据分块 id。 */
    public record GraphPath(String from, String hop1, String via,
                            String hop2, String to, String evidenceChunk) {}
```

`demo/demo01/controller/GraphController.java`（**整类替换**——新增图遍历探针端点，其余与步骤 4 一致）：

```java
package demo.demo01.controller;

import demo.demo01.model.ExtractedTriples;
import demo.demo01.service.EntityExtractionService;
import demo.demo01.service.GraphStore;
import demo.demo01.service.QueryRouter;

import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 图谱探针与管理端点：抽取/实体/路由/路径的接口可观察出口。 */
@RestController
@RequestMapping("/demo01/graph")
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphController {

    private final EntityExtractionService extractionService;
    private final GraphStore graphStore;
    private final QueryRouter queryRouter;

    public GraphController(EntityExtractionService extractionService, GraphStore graphStore,
                           QueryRouter queryRouter) {
        this.extractionService = extractionService;
        this.graphStore = graphStore;
        this.queryRouter = queryRouter;
    }

    /** 抽取探针：给定一段文本，返回 LLM 抽出的三元组。 */
    public record ExtractRequest(String text) {}

    @PostMapping("/extract")
    public ExtractedTriples extract(@RequestBody ExtractRequest req) {
        return extractionService.extract(new Document(req.text(), Map.of()));
    }

    /** 实体清单：消歧是否归一、docCount 引用计数是否正确，都从这里看。 */
    @GetMapping("/entities")
    public List<GraphStore.EntityView> entities() {
        return graphStore.entitiesView();
    }

    /** 路由探针：任意问题的分类结果与锚点实体（路由质量的人工抽查出口）。 */
    @GetMapping("/route")
    public QueryRouter.RouteDecision route(@RequestParam String q) {
        return queryRouter.route(q);
    }

    /** 图遍历探针：锚点实体的 2 跳关系链（多跳答案的"依据"从这里预演）。 */
    @GetMapping("/paths")
    public List<GraphStore.GraphPath> paths(@RequestParam String anchor) {
        return graphStore.pathsFrom(List.of(anchor));
    }
}
```

**✅ 立即验证**：

```bash
curl -s "http://localhost:8081/demo01/graph/paths?anchor=安全合规总监"
# 预期输出（谓词措辞与 chunk id 因抽取/上传批次而异；两条终点都要在）：
# [{"from":"安全合规总监","hop1":"审批","via":"安全预算","hop2":"覆盖","to":"研发部","evidenceChunk":"aa03-…"},
#  {"from":"安全合规总监","hop1":"审批","via":"安全预算","hop2":"覆盖","to":"运维部","evidenceChunk":"aa03-…"}]
```

#### 失败排查

paths 空 → 锚点与图中规范名不一致（先 GET /entities 对照，别名锚点会被 `canonical` 归一）或中间实体无出边（语料缺"安全预算覆盖…"一句，查 doc-budget 上传状态）；只有一跳 → 中间实体的关系没入图（回看 /extract 探针里 doc-budget 的抽取结果）。

---

### 步骤 6：问答编排升级（路由分流 + 关系链上下文）

**三问**：① 改什么——问答主链路接入路由分流：`QaService` 的三步编排从"检索（混合检索）→ 组装 → 生成"升级为"检索（**混合检索 + 路由分流**）→ 组装（文档块 + **图谱关系链行**）→ 生成"，并新建 `GraphSearchService` 作为图遍历的执行缝——跳数策略与关系链上下文形态收口在它那里，`QaService` 只认它、不摸 `GraphStore` 内部（数据与策略分家，生产态换 Cypher 遍历时只动这个缝）；② 为什么此刻需要——抽取（步骤 1）、路由（步骤 4）、图数据与遍历（步骤 2/5）的零件齐了，本步把它们接进问答主链路，用户才能用自然语言问到多跳答案；关系链行带 `【图谱关系链 | 片段ID】` 前缀，与文档块的 `【来源 | 片段ID】` 同构——LLM 的引用口径统一，citations 机制（迭代二投资）在图谱侧直接复用；③ 为什么这么写——延续 04 篇口径：编排显式、每步可观察——`routeAndCollect` 是普通方法，`[qa-route]` 日志行把路由类型、锚点、关系链行数全部打出来（可 grep）；`QueryRouter`/`GraphSearchService` 用 `ObjectProvider` 可选注入（它们是条件装配 Bean，开关关闭时拿到 null，自动回退迭代二行为——主链路对图谱**零硬依赖**）；拒答短路条件不变（上下文行数为空），多跳命中也会给上下文行，短路语义自然覆盖。

`demo/demo01/service/GraphSearchService.java`（新建——本步与消费点 `QaService` 同帧出现）：

```java
package demo.demo01.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;

/** 图遍历检索：多跳问题的执行缝——跳数策略与上下文形态收口在这里，问答编排只认本类。 */
@Service
@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")
public class GraphSearchService {

    private final GraphStore graphStore;

    public GraphSearchService(GraphStore graphStore) {
        this.graphStore = graphStore;
    }

    /** 多跳检索：锚点实体（规范全称或别名均可，GraphStore 内部归一）→ 2 跳关系展开。 */
    public List<GraphStore.GraphPath> multiHopSearch(List<String> anchorEntities) {
        return graphStore.pathsFrom(anchorEntities);
    }

    /** 路径 → 上下文行：【图谱关系链 | 片段ID】前缀与文档块的【来源 | 片段ID】同构（引用口径统一）。 */
    public List<String> toContextLines(List<GraphStore.GraphPath> paths) {
        return paths.stream()
                .map(p -> "【图谱关系链 | 片段ID: " + p.evidenceChunk() + "】\n" + p.from()
                        + " -[" + p.hop1() + "]-> " + p.via() + " -[" + p.hop2() + "]-> " + p.to())
                .toList();
    }
}
```

`demo/demo01/service/QaService.java`（**整类替换**；`QaController` **零改动**——本类返回类型与 01 篇终态一致：`Mono<QaResponse>` / `Flux<AgentEvent>`）：

```java
package demo.demo01.service;

import demo.demo01.model.AgentEvent;
import demo.demo01.model.QaRequest;
import demo.demo01.model.QaResponse;
import demo.demo01.model.SearchResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;

/**
 * 问答编排（迭代三整类替换）：检索（混合检索 + 图谱路由分流）→ 组装（文档块 + 关系链）→ 生成。
 * QueryRouter/GraphSearchService 是条件装配 Bean：图谱开关关闭时 ObjectProvider 拿到 null，
 * 自动回退迭代二行为——主链路对图谱零硬依赖（ADR 001-11）。
 */
@Service
public class QaService {

    private static final Logger log = LoggerFactory.getLogger(QaService.class);

    private static final String QA_PROMPT_TEMPLATE = """
            参考文档与图谱关系链：
            {context}

            用户问题：{question}

            请严格基于以上信息回答；信息不足时明确说明无法回答。
            引用来源时标注片段ID（文档块与关系链均携带）。
            """;

    private final ChatClient chatClient;
    private final RetrievalService retrievalService;
    private final ObjectProvider<QueryRouter> queryRouterProvider;
    private final ObjectProvider<GraphSearchService> graphSearchProvider;

    public QaService(ChatClient chatClient, RetrievalService retrievalService,
                     ObjectProvider<QueryRouter> queryRouterProvider,
                     ObjectProvider<GraphSearchService> graphSearchProvider) {
        this.chatClient = chatClient;
        this.retrievalService = retrievalService;
        this.queryRouterProvider = queryRouterProvider;
        this.graphSearchProvider = graphSearchProvider;
    }

    public Mono<QaResponse> answer(QaRequest request) {
        return Mono.fromCallable(() -> {
            List<String> contextLines = routeAndCollect(request.question());
            if (contextLines.isEmpty()) {
                return new QaResponse("根据现有文档，我无法回答这个问题。", List.of(), false);
            }
            return chatClient.prompt()
                    .user(u -> u.text(QA_PROMPT_TEMPLATE)
                            .param("context", String.join("\n\n---\n\n", contextLines))
                            .param("question", request.question()))
                    .call()
                    .entity(QaResponse.class);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Flux<AgentEvent> answerStream(QaRequest request) {
        return Mono.fromCallable(() -> routeAndCollect(request.question()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(lines -> {
                    if (lines.isEmpty()) {
                        return Flux.just("根据现有文档，我无法回答这个问题。");
                    }
                    return chatClient.prompt()
                            .user(u -> u.text(QA_PROMPT_TEMPLATE)
                                    .param("context", String.join("\n\n---\n\n", lines))
                                    .param("question", request.question()))
                            .stream()
                            .content();
                })
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done());
    }

    /** 检索 + 路由分流（本步核心）：混合检索必跑；MULTI_HOP 追加图遍历关系链行；开关关闭回退纯混合。 */
    private List<String> routeAndCollect(String question) {
        List<SearchResult> hits = retrievalService.hybridSearch(question);
        List<String> lines = new ArrayList<>(hits.stream()
                .map(r -> "【来源: " + r.metadata().getOrDefault("title", "未知文档")
                        + " | 片段ID: " + r.id() + "】\n" + r.content())
                .toList());
        QueryRouter router = queryRouterProvider.getIfAvailable();
        GraphSearchService graph = graphSearchProvider.getIfAvailable();
        if (router == null || graph == null) {
            log.info("[qa-route] 类型=开关关闭 锚点=[] 关系链行=0");
            return lines;
        }
        QueryRouter.RouteDecision decision = router.route(question);
        if (decision.route() == QueryRouter.Route.MULTI_HOP) {
            lines.addAll(graph.toContextLines(graph.multiHopSearch(decision.anchorEntities())));
        }
        log.info("[qa-route] 类型={} 锚点={} 关系链行={}",
                decision.route(), decision.anchorEntities(), lines.size() - hits.size());
        return lines;
    }
}
```

> **衔接提示**：若你的 03 篇终态把 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 包在 `QaController` 侧（本类 `answer` 返回裸 `QaResponse`），保持 Controller 原样、把本类 `answer` 改回裸返回即可——阻塞隔离放在 service 或 controller 任一侧都成立，**不要两处重复包**。

**✅ 立即验证**（重启应用后重传 §3 三份语料，然后三连问）：

```bash
# ① 多跳问题（迭代二答不全的那道）：
curl -s -X POST http://localhost:8081/demo01/qa -H "Content-Type: application/json" \
  -d '{"question":"安全合规总监的审批权限覆盖哪些部门的预算？"}'
# 预期输出（answer 措辞因模型而异；三字段结构必须一致）：
# {"answer":"安全合规总监负责审批安全预算，其覆盖范围为研发部与运维部。……",
#  "citations":[{"documentTitle":"doc-budget.md","citedSection":"安全预算的覆盖范围为研发部与运维部","matchedChunkId":"aa03-…"}],
#  "confident":true}

# ② 路由可观察（日志三出口之二）：
grep "\[qa-route\]" 应用日志 | tail -1
# 预期输出：
# [qa-route] 类型=MULTI_HOP 锚点=[安全合规总监] 关系链行=2

# ③ 单跳回归（迭代二行为不能变）+ 库外拒答回归：
curl -s -X POST http://localhost:8081/demo01/qa -H "Content-Type: application/json" \
  -d '{"question":"单笔金额超过 50 万元的安全预算需要谁复核？"}' > /dev/null
grep "\[qa-route\]" 应用日志 | tail -1
# 预期输出：
# [qa-route] 类型=SEMANTIC 锚点=[] 关系链行=0

curl -s -X POST http://localhost:8081/demo01/qa -H "Content-Type: application/json" \
  -d '{"question":"今天天气怎么样？"}'
# 预期输出：answer 明确无法回答、citations 为空数组、confident=false
```

#### 失败排查

多跳答案缺终点 → 先打 `/demo01/graph/paths` 确认链在（链不在回查步骤 5；链在但 `[qa-route]` 不是 MULTI_HOP 回查步骤 4）；`citations.matchedChunkId` 回溯不到 → 关系链行的 `片段ID` 前缀没进上下文（查 `toContextLines`）；启动报 `NoSuchBeanDefinitionException` → `RetrievalService` 注入被改成按类型强依赖（本类对图谱两个 Bean 必须走 `ObjectProvider`）。

---

### 步骤 7：增量更新（同 title 换版：子图拆除 + 块指纹 + 变更块重抽取）

**三问**：① 它是干什么的——文档换版时，图谱只重建**变更的部分**：旧版子图按文档拆除、实体按 `docCount` 引用计数决定去留、只对内容指纹（SHA-256）变化的块重新抽取；② 为什么此刻需要——换版全量重建意味着 30 块文档换 1 句话也要 30 次抽取（3-5 倍向量化成本的那笔账），企业文档每周更新 5%，这笔钱必须省；③ 为什么这么写——**同 title 重传 = 换版**是学习态的最小判定口径（`latestByTitle` 索引）；"纯格式变更"（指纹全同）沿用旧版子图、新上传不入图，避免"先拆后建"把图清空；实体回收用引用计数（`docCount` 减到 0 才物理删除），多文档共享的实体（如"安全合规总监"被三份文档提及）不会被单文档换版误删。指纹表随首传登记，换版时逐块比对。

`demo/demo01/service/GraphStore.java`（**本步新增**——追加到类尾，紧跟步骤 5 的 `GraphPath` record 之后）：

```java
    // ===== 步骤 7 新增：增量更新状态 =====

    /** 块内容指纹：documentId → (块序 → SHA-256)。换版时逐块比对，只重抽变更块。 */
    private final Map<String, Map<Integer, String>> chunkHashes = new ConcurrentHashMap<>();

    /** title → 最新 documentId：同 title 重传 = 换版的判定依据（学习态口径）。 */
    private final Map<String, String> latestByTitle = new ConcurrentHashMap<>();

    public Map<Integer, String> hashesOf(String documentId) {
        return chunkHashes.getOrDefault(documentId, Map.of());
    }

    public void saveHashes(String documentId, Map<Integer, String> hashes) {
        chunkHashes.put(documentId, hashes);
    }

    public String latestDocumentOf(String title) {
        return latestByTitle.get(title);
    }

    public void rememberTitle(String title, String documentId) {
        latestByTitle.put(title, documentId);
    }

    /** 文档级子图拆除：docCount 减一，归零才物理回收——共享实体不误删。返回回收的孤儿实体数。 */
    public int removeDocument(String documentId) {
        Set<String> names = docMentions.remove(documentId);
        if (names == null) {
            return 0;
        }
        int recycled = 0;
        for (String name : names) {
            int left = docCounts.merge(name, -1, Integer::sum);
            if (left <= 0) {
                entities.remove(name);
                edges.remove(name);
                docCounts.remove(name);
                recycled++;
            }
        }
        log.info("[graph] 子图拆除 documentId={} 实体减计={} 孤儿回收={}", documentId, names.size(), recycled);
        return recycled;
    }
```

`demo/demo01/service/GraphIngestService.java`（**本步新增**——`ingestOnUpload` 与 `sha256` 追加到类尾；补 `import java.nio.charset.StandardCharsets;`、`import java.security.MessageDigest;`、`import java.security.NoSuchAlgorithmException;`、`import java.util.ArrayList;`、`import java.util.HashMap;`、`import java.util.HexFormat;`、`import java.util.Map;`）：

```java
    /** 换版入口（本步新增，步骤 8 起 ETL 图谱分支改调本方法）：旧版拆除 + 变更块重抽取 + 指纹刷新。 */
    public long ingestOnUpload(String title, String documentId, List<Document> chunks) {
        String previousId = graphStore.latestDocumentOf(title);
        Map<Integer, String> oldHashes = previousId == null ? Map.of() : graphStore.hashesOf(previousId);
        List<Document> changed = new ArrayList<>();
        Map<Integer, String> newHashes = new HashMap<>();
        for (int i = 0; i < chunks.size(); i++) {
            String hash = sha256(chunks.get(i).getText());
            newHashes.put(i, hash);
            if (!hash.equals(oldHashes.get(i))) {
                changed.add(chunks.get(i));
            }
        }
        if (previousId != null && changed.isEmpty()) {
            graphStore.rememberTitle(title, previousId);   // 纯格式变更：沿用旧版子图，新上传不入图
            log.info("[graph] 换版但内容未变 title={} 沿用 {} 的子图", title, previousId);
            return 0;
        }
        if (previousId != null) {
            graphStore.removeDocument(previousId);
        }
        graphStore.rememberTitle(title, documentId);
        graphStore.saveHashes(documentId, newHashes);
        return ingestDocument(documentId, changed);
    }

    private String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
```

`demo/demo01/service/EtlService.java`（图谱分支整段替换，锚点为步骤 2 落地的真实代码）：

改前：

```java
            // 图谱分支（本步新增）：抽取 + 入图，与向量化同属 ETL 双分支
            graphIngest.ifAvailable(g -> {
                try {
                    g.ingestDocument(meta.id().toString(), chunks);
                } catch (Exception ge) {
                    log.warn("图谱分支失败 documentId={} reason={}", meta.id(), ge.getMessage());
                }
            });
```

改后（**本步升级**：改调换版增量入口，同 title 重传自动走增量）：

```java
            // 图谱分支（步骤 7 起改调换版增量入口：同 title 重传 = 换版，只重抽变更块）
            graphIngest.ifAvailable(g -> {
                try {
                    g.ingestOnUpload(meta.title(), meta.id().toString(), chunks);
                } catch (Exception ge) {
                    log.warn("图谱分支失败 documentId={} reason={}", meta.id(), ge.getMessage());
                }
            });
```

换版增量的完整时序：

```mermaid
sequenceDiagram
    participant ETL as EtlService
    participant GI as GraphIngestService
    participant GS as GraphStore
    participant EX as EntityExtractionService
    participant LLM as 抽取 LLM

    ETL->>GI: ingestOnUpload(title, documentId, chunks)
    GI->>GS: latestDocumentOf(title)
    GS-->>GI: 旧版 documentId（或 null）
    GI->>GI: 逐块 SHA-256 对比旧指纹
    alt 变更块为空（纯格式变更）
        GI->>GS: rememberTitle 沿用旧版
        GI-->>ETL: 0（图谱不动）
    else 有变更块
        GI->>GS: removeDocument(旧版)<br/>docCount 减计、归零回收
        GI->>EX: extractBatch(变更块)
        EX->>LLM: 只抽变更块
        LLM-->>EX: ExtractedTriples
        GI->>GS: upsertTriple + linkDocument + saveHashes
        GI-->>ETL: 写入关系数
    end
```

一致性边界（必须讲清楚的坑）：

| 场景 | 行为 | 风险与对策 |
|------|------|-----------|
| 同 title 重传但内容没变 | 沿用旧版子图，新上传不入图 | 学习态口径；生产态按 documentId 版本链管理 |
| 块边界漂移（分块策略换版） | 指纹逐块错位 → 全部判变更 → 退化为全量重抽 | 极端情况可接受（正确性不受影响，只有成本）；生产态用重叠窗口对齐 |
| 两份文档宣称矛盾关系 | 两条关系都保留，各带 evidence | 冲突消解在 06 篇（上下文工程）统一处理 |
| 向量库残留旧版块 | 本篇只治理图谱侧；向量侧同 title 去重属存储层治理 | 学习态重启即清库；生产态 ETL 双写统一版本 |

**✅ 立即验证**（重启应用后重传 §3 三份语料，然后做换版实验）：

```bash
# V1 首传（指纹在本步代码生效后登记）：
printf '预算审批权限矩阵。安全预算的覆盖范围为研发部与运维部；市场部预算由市场总监审批。\n' > /tmp/doc-budget.md
curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@/tmp/doc-budget.md"
# 预期：{"documentId":"aa05...","title":"doc-budget.md","status":"UPLOADING","chunkCount":0}——记下这个 id（V1）

# V2 换版：同一文件名，只改覆盖范围一处
printf '预算审批权限矩阵。安全预算的覆盖范围为研发部、运维部与市场部；市场部预算由市场总监审批。\n' > /tmp/doc-budget.md
curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@/tmp/doc-budget.md"
# 预期：{"documentId":"aa06...","title":"doc-budget.md","status":"UPLOADING","chunkCount":0}（V2，新 id）

grep "\[graph\]" 应用日志 | tail -3
# 预期输出（数值随抽取浮动；关键是 V2 只重抽了 1 个变更块）：
# [graph] 文档提及登记 documentId=aa05... 新增实体=5
# [graph] 子图拆除 documentId=aa05... 实体减计=5 孤儿回收=4
# [graph] 图谱构建完成 documentId=aa06... 关系数=3 抽取失败块=0

# 换版生效复查：
curl -s "http://localhost:8081/demo01/graph/paths?anchor=安全合规总监" | grep -c "市场部"
# 预期输出：1（V2 的新覆盖范围已入图；多跳问答同步生效）

# 无变更重传：图谱不动
curl -s -X POST http://localhost:8081/demo01/documents/upload -F "file=@/tmp/doc-budget.md" > /dev/null
grep "换版但内容未变" 应用日志 | tail -1
# 预期输出：
# [graph] 换版但内容未变 title=doc-budget.md 沿用 aa06... 的子图
```

#### 失败排查

抽取次数=全量 → 旧版指纹没登记（V1 必须在本步代码生效后首传）或块边界漂移（见上表）；共享实体被误删 → `removeDocument` 的 `docCount` 判零分支被改；paths 里没有"市场部" → V2 的 ETL 还没 READY（先轮询状态端点再重问）。

---

### 步骤 8：开关回退演练 + 全篇回归

**三问**：① 演练什么——把 `app.graph.enabled` 改回 `false` 重启，验证 ADR 001-10 的"可回滚"承诺：图谱 Bean 整体消失、问答主链路存活；② 为什么此刻需要——增强能力必须随时能下线，这是它进主链路前就要验证的保险丝；③ 为什么这么写——回退后 `QaService` 的两个 `ObjectProvider` 拿到 null，`routeAndCollect` 走开关关闭分支，系统行为与迭代二完全一致——回退语义 = 能力降级，不是系统瘫痪。

**✅ 立即验证**（① 改 `application-demo01.yaml` 的 `app.graph.enabled: false` → 重启）：

```bash
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8081/demo01/graph/entities
# 预期输出：404（图谱 Bean 整体未装配）

curl -s -X POST http://localhost:8081/demo01/qa -H "Content-Type: application/json" \
  -d '{"question":"单笔金额超过 50 万元的安全预算需要谁复核？"}'
# 预期：200 + 正常回答（迭代二行为）；日志该轮为：
# [qa-route] 类型=开关关闭 锚点=[] 关系链行=0
```

**② 改回 `true` 重启，跑全篇回归**（重传 §3 三份语料后）：

```bash
# 迭代二检索质量回归（图谱开关不影响检索评估口径；03 篇语料未传时先补传三篇再测）：
curl "http://localhost:8081/demo01/retrieval/eval?k=5"
# 预期：recallAtK / mrr 与 03 篇验收同量级（不劣化）

# 多跳能力回归（步骤 7 的换版结果仍在）：
curl -s -X POST http://localhost:8081/demo01/qa -H "Content-Type: application/json" \
  -d '{"question":"安全合规总监的审批权限覆盖哪些部门的预算？"}' | grep -c "市场部"
# 预期输出：1
```

**③ 人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 全部图谱类挂 `@ConditionalOnProperty(name = "app.graph.enabled", havingValue = "true")`，缺省不装配
- [ ] `QaService` 不 import `GraphStore`（图遍历只经 `GraphSearchService`，数据与策略分家）
- [ ] `EtlService` 图谱分支失败只告警，文档状态不因此置 FAILED
- [ ] 代码零手写 JSON 字符串（抽取与路由全走 `entity()` 结构化输出，线格式由 record 序列化产出）
- [ ] 全部新端点带 `/demo01/graph` 前缀；`@RestController` 类名以 `Controller` 结尾

## 5. 验收标准（迭代三收口）

| # | 验收项 | 标准 | 落地与验证 |
|---|--------|------|-----------|
| 1 | 三元组抽取 | extract 探针字段结构一致；失败块计数上报、单块失败不拖垮整篇 | 步骤 1/2 |
| 2 | 内存图幂等 | 重复上传同文档关系数不翻倍（MERGE 语义） | 步骤 2/7 无变更重传 |
| 3 | 实体消歧 | 词典 + 语义双层：无别名独立节点，别名挂规范实体 | 步骤 3 |
| 4 | 查询路由 | 三类探针分类正确（连打 3 次取多数 ≥ 2/3 一致） | 步骤 4 |
| 5 | 多跳问答 | 答案含全部终点部门；citations 回指真实 chunkId | 步骤 5/6 |
| 6 | 单跳零图谱成本 | `[qa-route] 类型=SEMANTIC 关系链行=0` | 步骤 6 |
| 7 | 增量更新 | 换版只重抽变更块（< 全量）；无变更图谱不动 | 步骤 7 |
| 8 | 可回滚 | `enabled=false`：graph 端点 404 + 问答主链路存活 | 步骤 8 |

## 6. 生产态升级（学习态 → 生产态对照）

### 6.1 内存图 → Neo4j

**需在 pom.xml 添加依赖**（学习态全程不引入；本地未下载该 jar，以下为生产态蓝图）：

```xml
<!-- 生产态追加：Neo4j 知识图谱存储与访问 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-neo4j</artifactId>
</dependency>
```

配置追加（`application-demo01.yaml`，密钥走环境变量占位）：

```yaml
spring:
  neo4j:
    uri: bolt://localhost:7687
    authentication:
      username: neo4j
      password: ${NEO4J_PASSWORD}
```

**替换点**：`GraphStore` 换成 `Neo4jGraphStore`——四组方法与 Cypher 一一对应（**概念代码，引入依赖后以实际版本 API 为准**）：`upsertTriple` = `MERGE (s:Entity {name:$s}) MERGE (s)-[r:RELATES {predicate:$p}]->(o)`（幂等 upsert）；`pathsFrom` = `MATCH path=(a:Entity)-[r1:RELATES]->(m)-[r2:RELATES]->(t) WHERE a.name IN $anchors`（多跳展开）；`removeDocument` = `MATCH (d:Document {id:$id})-[:MENTIONS]->(e) SET e.docCount = e.docCount - 1 WITH e WHERE e.docCount <= 0 DETACH DELETE e`（引用计数回收）；`entitiesView`/`hashesOf` 等对应属性查询与单独指纹表。`EntityExtractionService`/`GraphIngestService`/`GraphSearchService`/`QaService` **零改动**——这就是"数据与策略分家"的接口缝价值。**关键收益**：图谱从万级实体涨到十万级关系时，单机内存图到独立图数据库只换一个类；代价声明：内存图的 O(度数) 遍历数字不代表生产态，延迟验收以 Neo4j 复测为准。

> **想深入？→ [附录 10-知识图谱工程/00-Neo4j落地GraphRAG](../../附录/10-知识图谱工程/00-Neo4j落地GraphRAG.md)**：Cypher 建模、MERGE 幂等细节、GDS 插件安装与社区检测算法对比。

### 6.2 GLOBAL 路由 → GDS 社区摘要

学习态 GLOBAL 降级为普通检索；生产态用 Neo4j GDS（Graph Data Science，服务端插件）的 Leiden 算法离线跑社区检测，为每个社区生成 LLM 摘要，`QueryRouter.Route.GLOBAL` 分支改接"社区摘要检索"（**概念代码**）。增量写入不自动触发社区重算——定时任务低峰每日重算足够（社区服务全局问题，非实时）。不装 GDS 插件则系统退化为"多跳可用、全局降级"，不影响主链路。

## 7. ADR 演进决策

### ADR 001-10：图谱写入挂 ETL 双分支（进程内内存图先行），开关随时可回滚
- **决策**：`GraphIngestService` 作为 `EtlService` 的并行分支（向量化后追加图谱写入），图谱存储学习态用进程内 `GraphStore`（四张并发 Map），生产态换 Neo4j 只换这一个类
- **备选**：A：迭代三直接上 Neo4j；B：独立图谱服务消费文档事件
- **取舍理由**：学习态铁律"零外部依赖能晚则晚"——起一个 Neo4j 才能跑第一行图谱代码，会把学习目标拖进运维泥潭；当前图谱规模（万级实体）内存图足够，独立服务的部署/事务一致性成本大于收益。`app.graph.enabled` 开关让图谱路径整体可插拔（步骤 8 演练），多跳 QPS 成为热点时再拆服务——拆分点已在服务边界上

### ADR 001-11：路由分流放 QaService 显式编排（ObjectProvider 可选注入），不引入拦截机制
- **决策**：`QaService.routeAndCollect` 显式完成"混合检索 → LLM 分类 → 多跳追加图遍历"，`QueryRouter`/`GraphSearchService` 经 `ObjectProvider` 可选注入
- **备选**：A：路由与图遍历收进 RetrievalService 内部；B：声明式拦截机制
- **取舍理由**：延续 04 篇 §2.5 口径——编排显式则每步可 curl/可 grep（`[qa-route]` 日志行）、条件装配 Bean 缺席时主链路零硬依赖自动回退；本篇对 03 篇终态的 `RetrievalService` **零改动**，迭代间耦合最小

### ADR 001-12：增量更新 = 同 title 换版判定 + 文档级拆除 + 引用计数 + 块指纹重抽取
- **决策**：`ingestOnUpload` 以 title 定位旧版，逐块 SHA-256 比对指纹，只对变更块重抽取；实体 `docCount` 归零才物理回收；纯格式变更沿用旧版子图
- **备选**：A：实时 triple 级 upsert；B：每次全量重建
- **取舍理由**：实时更新无法处理"删除语义"（旧关系何时失效）；全量重建成本与变更面积无关（30 块改 1 句话也付 30 次抽取）。本方案成本与变更面积成正比、失败可整文档重跑；抽取成本从全量 N 块降到变更块数（实测个位数）

## 8. 总结

迭代三让文档助手获得了"跨文档推理"能力，四条主线：

1. **结构化抽取**：`entity(ExtractedTriples.class, spec -> spec.validateSchema())`（真实 API，javap 实证）+ 单块失败隔离，把自然语言块变成带 evidence 的可信三元组——抽取成本 3-5 倍于向量化，这笔账决定了路由必须存在。
2. **内存图与消歧**：四张并发 Map 承载实体/邻接/别名/提及（生产态换 Neo4j 只换一个类）；规则词典 + Embedding 语义兜底双层消歧，别名归一让多跳链不在重复节点处断裂。
3. **路由式问答**：LLM 分类问题类型，约八成单跳问题继续走迭代二管线（零图谱成本），多跳问题追加锚点 2 跳展开——关系链行与文档块同构携带片段ID，citations 机制在图谱侧直接复用；编排显式、`[qa-route]` 日志可 grep。
4. **增量更新**：同 title 换版 + 块指纹 + 引用计数，图谱更新成本与变更面积成正比；`app.graph.enabled` 一键回退，增强能力随时可下线。

图谱解决了"关系推理"，但企业文档还有另一类难题：**超长文档的层级理解与多文档冲突**——300 页的技术规范怎么答全局问题？新旧两版报销制度打架时听谁的？下一篇 [06-长文档理解与上下文工程](06-长文档理解与上下文工程.md) 引入语义分块、层级摘要树与冲突消解。
