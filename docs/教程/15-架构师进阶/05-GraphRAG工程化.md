# GraphRAG 工程化落地

> **定位**：本文是对 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §2]（概念层：LLM 抽三元组 + 图遍历）的工程展开——图谱 Schema 设计、实体抽取与消歧、局部 vs 全局两种检索模式、增量更新、社区摘要、图谱质量评估，以及成本账与误区反模式。读完这篇，你能把 GraphRAG 从"画在架构图里"落到"在生产活下来"。读者画像：要在生产实现 GraphRAG 的开发者；被"抽取成本"和"图谱越用越脏"劝退过、或要判断"该不该上 GraphRAG"的架构师。前置阅读：[教程 15-架构师进阶/04-高级RAG与AgenticRAG §2]。
>
> **版本基准**：Neo4j 5.x；Spring AI 2.0（`entity()` 结构化抽取以本地 2.0.0 jar javap 实证为准，见 §3.1）。Cypher 走原生驱动，**需在 pom.xml 中添加依赖**：`org.neo4j.driver:neo4j-java-driver`（版本随 Spring Data Neo4j BOM 对齐）。

## 1. 为什么 GraphRAG 需要工程化：为多跳问题付钱

朴素 RAG 的失败场景：跨文档多跳问题（"A 公司的 CFO 的母校的捐赠人是谁"）、全局性问题（"这批文档的主要主题演变"）。GraphRAG 用知识图谱补这两块短板。但先泼一盆冷水：**GraphRAG 的溢价来源只有多跳问题**——向量检索回答"和 X 相似的问题"，它找语义相近的文档但不知道实体之间的关系；**多跳问题**（"给我们提供 A 组件的供应商中，ISO 认证过且在华南有仓库的三家"）需要沿关系链走，这才是图谱的主场，也是它唯一的溢价来源。不为多跳付钱，就不该为图谱付钱。

把 GraphRAG 从概念落到生产，还要回答五个朴素 RAG 没有的问题：

1. 图谱 Schema 怎么设计？（§2）
2. 实体抽取抽不准怎么办？（§3）
3. 实体消歧（"苹果"是三个实体）（§3.3）
4. 增量更新（文档变了图谱怎么变？）（§6）
5. 质量评估（图谱可信吗？）（§8）

问题形态先分流——不是所有问题都值得走图谱：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    Q{"问题形态？"}
    Q -->|"单点事实/语义相似<br/>（'退款政策是什么'）"| V["向量 RAG<br/>（便宜、够用）"]
    Q -->|"多跳关系/聚合<br/>（'A 的供应商的资质'）"| G["GraphRAG<br/>（贵但能答）"]
    Q -->|"全局摘要型<br/>（'这批文档的主要风险主题'）"| G2["GraphRAG 全局模式<br/>（社区摘要，§5）"]
    V & G & G2 -->|"生产常态：混合<br/>路由器分流 + 结果融合"| HY["混合检索架构（§7）"]

    style HY fill:#c8e6c9
```

图中"生产常态：混合"的运行时形态在 §7 展开；混合检索在 Spring AI 侧的扩展机制另见 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §3]。"该不该上 GraphRAG"的完整判定（适用/不适用场景）集中在 §9——本篇主体聚焦"怎么落地"。

## 2. 图谱 Schema 设计

> 需在 pom.xml 中添加依赖：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-neo4j</artifactId>
</dependency>
```

```cypher
// 企业知识图谱的 Schema 约束（Neo4j）
CREATE CONSTRAINT org_id IF NOT EXISTS FOR (o:Organization) REQUIRE o.id IS UNIQUE;
CREATE CONSTRAINT person_id IF NOT EXISTS FOR (p:Person) REQUIRE p.id IS UNIQUE;
CREATE CONSTRAINT concept_id IF NOT EXISTS FOR (c:Concept) REQUIRE c.name IS UNIQUE;
// 关系类型受控词表: WORKS_FOR / INVESTS_IN / PARTNERS_WITH / MENTIONS / SUBSUMES ...
```

**Schema 设计三原则**：① 实体类型受控（不要 LLM 自由发明类型——消歧的地狱）；② 关系类型受控词表（可比、可查询）；③ 每个实体保留 `source_chunk_ids`（溯源——审计与重建的基础）。

**本体先行（schema-first）是三原则的执行纪律**：先人工定实体类型（5-15 个起步）与关系类型（显式动词），抽取 Prompt 只允许输出本体内的类型——放任 LLM 自由抽类型，图谱三个月变垃圾场。最小可用本体：`(:Person/Doc/Org/Component/Policy/Event…)` + 关系如 `[:SUPPLIES][:MENTIONS][:CERTIFIED_BY][:LOCATED_IN]`。类型爆炸不可逆，schema-first 是第一纪律。

## 3. 抽取管线与消歧（工程的核心难点）

### 3.1 抽取管道

```java
// Spring AI 2.0.0 —— 结构化抽取（entity() 两种真实形态之一）
public record ExtractionResult(
    List<ExtractedEntity> entities,
    List<ExtractedRelation> relations
) {}

ExtractionResult r = chatClient.prompt()
        .system("""
            从给定文本抽取实体与关系。规则：
            1. 实体类型只允许: Person/Organization/Product/Concept/Event
            2. 关系类型只允许: WORKS_FOR/INVESTS_IN/PARTNERS_WITH/MENTIONS/SUBSUMES
            3. 每个实体给出规范化名称与原文提及形式
            4. 不确定的抽取标注 confidence < 0.7
            """)
        .user(chunkText)
        .call()
        .entity(ExtractionResult.class);
```

抽取能一步拿到强类型 record，靠的是 `.call()` 返回的 `CallResponseSpec` 上的 `entity()`——六个重载清单如下（已对本地 `spring-ai-client-chat/2.0.0` jar javap 实证；**`entity()` 仅在 `CallResponseSpec` 上，流式 `StreamResponseSpec` 没有**）：

| 重载 | 参数类型 | 返回值 | 说明 |
|---|---|---|---|
| `entity(Class<T>)` | 目标类型 Class | `T` | 本篇用法：按 record 类型结构化转换 |
| `entity(Class<T>, Consumer<EntityParamSpec>)` | Class + 参数规格 | `T` | 转换同时向 LLM 补充参数说明 |
| `entity(ParameterizedTypeReference<T>)` | 泛型类型引用 | `T` | 目标带泛型（如 `List<Xxx>`）时必用 |
| `entity(ParameterizedTypeReference<T>, Consumer<EntityParamSpec>)` | 泛型引用 + 参数规格 | `T` | 同上，带参数说明 |
| `entity(StructuredOutputConverter<T>)` | 自定义转换器 | `T` | 自带格式指令与解析逻辑 |
| `entity(StructuredOutputConverter<T>, Consumer<EntityParamSpec>)` | 转换器 + 参数规格 | `T` | 同上，带参数说明 |

六个重载都**同步阻塞**返回转换后的 `T`；LLM 输出无法转换为目标类型时会抛运行时异常——本篇的防御（类型受控 + 低置信标注 + §3.2 的失败重试纪律）都是为了降低这个分支的触发率，转换器细节见 [教程 05-SpringAI核心机制/06-结构化输出]。

### 3.2 管线工程要点：成本与脏数据都在这里

抽取不是一次 LLM 调用就完事——规范化、消歧、幂等写图各有各的坑。管线全景：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    D["文档 chunk"] --> EX["LLM 实体抽取<br/>（按本体约束输出，结构化）"]
    EX --> NORM["规范化：类型对齐 /<br/>别名折叠 / 单位统一"]
    NORM --> DEDUP{"消歧：<br/>'腾讯'='腾讯云'?"}
    DEDUP -->|"确定同指（别名表/嵌入相似+规则）"| MG["合并节点"]
    DEDUP -->|"不确定"| QUEUE["人工仲裁队列<br/>（低频批处理，非阻塞）"]
    MG --> UPSERT["增量写图（MERGE 语义幂等）"]
    QUEUE --> UPSERT

    style DEDUP fill:#fff9c4
    style EX fill:#ffcdd2
```

三条工程要点（第一条"本体先行"已在 §2 收口）：

1. **抽取 Prompt 用结构化输出**（[教程 05-SpringAI核心机制/06-结构化输出]）——JSON Schema 约束三元组列表，解析失败重试，别用正则刮自由文本。§3.1 的 `.entity(ExtractionResult.class)` 正是它的落地。
2. **成本是 GraphRAG 第一约束**：抽取 Token ≈ 文档 token ×（3~10）倍（带上下文与 schema）。1GB 语料抽取一遍可能花掉几百到几千元级——**先在 1% 样本上验证问答提升，再全量抽取**（[教程 16-评估与可观测生态/02-评估数据集管理与版本化] 的数据集切片正是验证工具）。
3. **写图必须幂等**（Cypher `MERGE`）：同一文档重抽不产生重复节点——抽取管线天生 at-least-once（[教程 07-Kafka事件骨干/03-投递语义与事务] §5 的幂等纪律平移到这里）。

### 3.3 消歧（"苹果"问题的三层解法）

| 层 | 机制 | 处理 |
|----|------|------|
| L1 规则 | 别名表/同义词词典（预置+人工维护） | 命中即合并 |
| L2 向量 | 实体名+描述 Embedding 相似度 > 阈值 | 候选集（不直接合并） |
| L3 LLM 判定 | "iPhone 制造商的'苹果'与水果'苹果'是同一实体吗？" | 候选集裁决（低频，成本可控） |

```java
// 消歧决策: 三层串联——规则快、向量中、LLM 准（与注入检测同构的分层思想, [项目 08-Agent供应链安全网关]）
public Entity resolve(ExtractedEntity e) {
    return aliasTable.hit(e).or(() -> embeddingCandidates(e, 0.92).map(this::llmAdjudicate))
                        .orElseGet(() -> createNew(e));
}
```

消歧全自动是反模式："同名不同物/同物不同名"全自动合并错一例污染一片——置信度阈值 + 人工仲裁队列（上图 QUEUE）兜底，见 §10。

## 4. 局部 vs 全局：两种检索模式

微软 GraphRAG 的核心区分（社区共识化后的工程形态）——同一个图谱，两种问法，成本结构完全不同：

| 维度 | 局部：**Local** | 全局：**Global** |
|------|----------------|-----------------|
| 回答什么 | "X 和 Y 什么关系"、"X 的供应商"（具体实体出发） | "这批文档的主要主题/风险/共识"（无具体锚点的全局问题） |
| 机制 | 种子实体 → k 跳邻域子图 + 相邻文本块 → LLM 综合 | 社区检测（Leiden 算法）分层聚簇 → **每社区 LLM 预生成摘要** → Map-Reduce 全局综合（机制细节见 §5） |
| 成本 | 查询时付费（子图大小可控） | 索引时付费（社区摘要预生成，文档变更要重算） |
| Cypher 骨架 | 见下方 | 摘要表驱动，图谱只供社区划分 |

```cypher
// Local：从实体"熔断器A"出发的两跳邻域（带关系类型过滤）
MATCH path = (e:Component {name: $name})-[r*1..2]-(n)
WHERE all(rel IN r WHERE type(rel) IN ['SUPPLIES','CERTIFIED_BY','LOCATED_IN'])
RETURN e, n, r,
       [x IN nodes(path) | x.name] AS chain
LIMIT 50
```

生产的默认组合是混合（§7）：向量检索召回种子实体（文本→实体消歧）→ 局部子图扩展 → 子图序列化进 Prompt → LLM 综合（多跳答案）。全局模式留给"主题级"的低频查询，且社区摘要要作为**派生物**随图版本重算。

## 5. 社区摘要（全局性问题的钥匙）

Microsoft GraphRAG 的核心创新：对图谱做社区检测（Leiden 算法），逐层生成社区摘要——回答"这批文档讲了什么"类全局问题时检索社区摘要而非全部文档。

```java
// Neo4j GDS 库的社区检测（需在 pom.xml 中添加 graph-data-science 插件依赖/或在 Neo4j 侧安装）
// CALL gds.leiden.write('knowledge-graph', { writeProperty: 'communityId' })
// → 每社区: 聚合成员实体 → LLM 生成摘要 → 存为 Community 节点 → 递归上层社区
```

**成本警示**：社区摘要的 LLM 成本与图谱规模成正比（首次构建可能数倍于朴素 RAG 的索引成本）——按需启用：多跳/全局问题占比高才值得（[教程 11-企业级架构主干/01-微服务拆分与Agent部署 §成本收益] 的决策表）。社区摘要的维护走 §6.2 的"影响重算"策略：文档变更只重算受影响实体/社区的摘要，不全体重建。

## 6. 增量更新（文档变更的图谱一致性）

### 6.1 更新流程与幂等纪律

```mermaid
stateDiagram-v2
    [*] --> DocIngested: 文档入库
    DocIngested --> ChunkExtracted: 分块抽取
    ChunkExtracted --> GraphMerged: 三层消歧后合并
    GraphMerged --> DocUpdated: 文档新版本
    DocUpdated --> StaleChunksRemoved: 删除旧 chunk_id 关联的边
    StaleChunksRemoved --> ChunkExtracted: 重抽取新版本
    note right of StaleChunksRemoved
        溯源字段(source_chunk_ids)的用途:
        知道每条边来自哪个文档块
        → 文档更新时精准失效
        → 不必全量重建
    end note
```

**幂等纪律**：抽取→合并管道按 chunk 幂等（同 chunk 重跑产出相同变更集），配合 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §幂等重试] 的检查点模式处理中断。

### 6.2 增量 vs 影响重算 vs 全量重建

文档变更后图谱怎么办——这是 [教程 15-架构师进阶/04-高级RAG与AgenticRAG] 审计点名的落地空白：

| 策略 | 机制 | 适用 |
|------|------|------|
| **增量（推荐）** | CDC（[教程 07-Kafka事件骨干/07-Connect与数据生态 §3] 知识库同步管线）→ 按 docId 触发：删除该文档贡献的三元组（`source_doc` 属性反查）→ 重抽该文档 → MERGE 回写 | 文档级更新为主的语料（绝大多数） |
| 影响重算 | 文档变更只重算受影响实体/社区的摘要 | 社区摘要维护 |
| 全量重建 | 版本化重建到新图库，验证后切换 | 本体大改 / 图谱污染修复 / 半年一次的卫生重建 |

关键设计：**每条边/节点带 `source_doc` + `extracted_at` + `extractor_version` 属性**——增量删除、按源审计、按抽取器版本定位"旧质量数据"全靠它（图谱的可回溯性是自己设计出来的）。§2 三原则的 `source_chunk_ids` 是同一设计在边级的细化：doc 级三属性管"按文档删、按源查、按版本定位"，chunk 级溯源管"文档更新时精准失效到块"。

## 7. 与向量 RAG 的混合架构（生产形态）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q["用户问题"] --> CLS{"检索路由<br/>(教程 11-企业级架构主干/01-微服务拆分与Agent部署 §自适应)"}
    CLS -->|"事实型"| VS["向量检索"]
    CLS -->|"多跳/关系型"| GS["图谱检索<br/>(Cypher+社区摘要)"]
    CLS -->|"全局型"| CS["社区摘要检索"]
    VS & GS & CS -->|"多路结果"| RR["重排融合"]
    RR -->|"融合上下文"| CTX["上下文"]
```

**生产的默认组合是混合**：向量检索召回种子实体（文本→实体消歧）→ 局部子图扩展 → 子图序列化进 Prompt → LLM 综合（多跳答案）。全局模式留给"主题级"的低频查询（§4 的成本结构决定了它不能当默认）。"图谱与向量库二选一"是典型反模式——见 §10。

## 8. 图谱质量评估

| 维度 | 指标 | 方法 |
|------|------|------|
| 抽取准确率 | 实体/关系与人工标注的一致率 | 金标集抽检（每季度 100 条） |
| 消歧正确率 | 合并/区分决策的正确率 | 从合并日志抽样回溯 |
| 图谱新鲜度 | 过期边占比 | 文档更新到图谱同步的延迟监控 |
| 结构健康 | 孤儿节点率（>5% 说明抽取漏关系）、重复实体率（消歧不足）、平均度数（图太稀疏 = 关系抽取太保守） | 图统计（Neo4j GDS）+ 消歧日志比对 |
| 检索增益 | 多跳测试集上的命中率：GraphRAG vs 向量 RAG 的多跳问题答对率——**图谱质量最终由下游问答定义** | 对照评估集 A/B（[教程 11-企业级架构主干/04-工具执行可观测与审计 §评估]；多跳切片见 [教程 16-评估与可观测生态/02-评估数据集管理与版本化]） |
| 治理回路 | 消歧仲裁队列积累量、抽取错误样本量 | 队列积累量是消歧规则迭代的输入；抽取错误样本回流 Prompt few-shot |

**上线门禁**：多跳问题对照测试无增益就不上——GraphRAG 的运维成本（消歧人工队列、社区重建）只有增益能支付。溢价验证的测试集与评估方法见 §9 与 [教程 16-评估与可观测生态/02-评估数据集管理与版本化]。

## 9. 适用场景与不适用场景

### 适用场景

- 多跳/关系密集领域（供应链、合规依赖、工单因果链、组织-项目-权限）
- 已有结构化半结构化数据（表/工单/变更记录）可低成本建边
- 查询量能摊薄索引成本（高价值内部知识库）

### 不适用场景

- 纯 FAQ 语料——向量 RAG 覆盖，图谱纯增成本
- 高频变更且无 docId 锚点的语料（增量删除失效 → 每次近全量重建）
- 抽取预算无审批的探索期——先 1% 样本验证（§3.2）

## 10. 常见误区与反模式

1. **无本体直接抽取**——类型爆炸不可逆；schema-first 是第一纪律（§2）。
2. **实体消歧全自动**——"同名不同物/同物不同名"全自动合并错一例污染一片；置信度阈值 + 人工仲裁队列（§3.3）。
3. **只建图不评估**——多跳测试集先行，否则"上图谱了"≠"答得对了"（§8）。
4. **全局模式当默认**——社区摘要的预生成与重算成本被低估；先局部+混合（§4/§5）。
5. **图谱与向量库二选一**——生产答案几乎总是混合：向量找种子、图谱走关系（[教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §3] 混合检索的自然延伸，§7）。

## 11. 总结

GraphRAG 工程化五件套：**本体先行（类型封闭）→ 抽取管线（结构化输出 + 幂等 MERGE + 成本先验）→ 局部/全局双模式（默认混合）→ 增量更新（source_doc 可回溯 + CDC 触发）→ 多跳评估与治理回路**。它贵，且只为多跳问题贵得值——定位清楚再上，上了就把这五件套配齐。

| 概念 | 一句话 |
|------|--------|
| Schema | 实体/关系类型受控 + 溯源字段（doc 级三属性 + chunk 级溯源） |
| 消歧三层 | 规则（快）→向量（中）→LLM 裁决（准） |
| 局部 vs 全局 | 局部查询时付费（子图可控）；全局索引时付费（社区摘要预生成）；默认混合 |
| 增量更新 | chunk 幂等 + 溯源精准失效 + CDC 触发 |
| 社区摘要 | Leiden 分层摘要，全局问题的钥匙，成本高按需启用 |
| 质量门禁 | 对照评估无增益不上线 |

**下一篇**：[06-索引与检索工程深度](06-索引与检索工程深度.md) — 索引与检索工程深度——图建好了，向量索引本身怎么调。

### 合上书自测

1. GraphRAG 的溢价来源为什么"只有多跳问题"？上线门禁用什么指标、拿什么测试集在上线前验证这个溢价真实存在？
2. 为什么实体类型和关系类型必须用受控词表（本体先行），而不能让 LLM 自由发明？"放任"三个月后图谱会变成什么样？
3. 消歧三层的顺序为什么是"规则→向量→LLM"？把 LLM 判定放在第一层会出什么成本问题？
4. 抽取 Token 为什么是文档 Token 的 3-10 倍？先用多大比例的样本验证问答提升才该全量抽取？
5. `.entity(ExtractionResult.class)` 依赖 `entity()` 的哪个重载？如果要抽的是 `List<ExtractedEntity>`，该换哪个重载、为什么？
6. Cypher `MERGE` 的幂等语义如何对冲抽取管线天生 at-least-once 的重复风险？增量更新靠每条边/节点上的哪些溯源属性——各自回答"删除按什么找、审计按什么查、旧质量数据按什么定位"中的哪一问？
7. 全局模式（社区摘要）的成本发生在"索引时"还是"查询时"？文档变更后社区摘要该怎么维护？
8. "图谱与向量库二选一"为什么是反模式？生产的默认组合是什么、各路检索分别回答哪类问题？

**外部来源**：[Neo4j Cypher 约束语法（CREATE CONSTRAINT）](https://neo4j.com/docs/cypher-manual/current/constraints/) · [Neo4j Graph Data Science（Leiden 社区检测）](https://neo4j.com/docs/graph-data-science/) · [Neo4j GraphRAG 指南](https://neo4j.com/labs/genai-ecosystem/) · [Spring Data Neo4j 参考文档](https://docs.spring.io/spring-data/neo4j/reference/) · [Microsoft GraphRAG 论文 (Edge et al., 2024)](https://arxiv.org/abs/2404.16130) · [Leiden 算法（社区检测）](https://en.wikipedia.org/wiki/Leiden_algorithm)
