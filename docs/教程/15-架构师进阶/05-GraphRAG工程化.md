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

图中"生产常态：混合"的运行时形态在 §7 展开；混合检索在 Spring AI 侧的扩展机制另见 [教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §3]。"该不该上 GraphRAG"的完整判定（适用/不适用场景）集中在 §10——本篇主体聚焦"怎么落地"。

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

消歧全自动是反模式："同名不同物/同物不同名"全自动合并错一例污染一片——置信度阈值 + 人工仲裁队列（上图 QUEUE）兜底，见 §11。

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

**生产的默认组合是混合**：向量检索召回种子实体（文本→实体消歧）→ 局部子图扩展 → 子图序列化进 Prompt → LLM 综合（多跳答案）。全局模式留给"主题级"的低频查询（§4 的成本结构决定了它不能当默认）。"图谱与向量库二选一"是典型反模式——见 §11。

## 8. 图谱质量评估

| 维度 | 指标 | 方法 |
|------|------|------|
| 抽取准确率 | 实体/关系与人工标注的一致率 | 金标集抽检（每季度 100 条） |
| 消歧正确率 | 合并/区分决策的正确率 | 从合并日志抽样回溯 |
| 图谱新鲜度 | 过期边占比 | 文档更新到图谱同步的延迟监控 |
| 结构健康 | 孤儿节点率（>5% 说明抽取漏关系）、重复实体率（消歧不足）、平均度数（图太稀疏 = 关系抽取太保守） | 图统计（Neo4j GDS）+ 消歧日志比对 |
| 检索增益 | 多跳测试集上的命中率：GraphRAG vs 向量 RAG 的多跳问题答对率——**图谱质量最终由下游问答定义** | 对照评估集 A/B（[教程 11-企业级架构主干/04-工具执行可观测与审计 §评估]；多跳切片见 [教程 16-评估与可观测生态/02-评估数据集管理与版本化]） |
| 治理回路 | 消歧仲裁队列积累量、抽取错误样本量 | 队列积累量是消歧规则迭代的输入；抽取错误样本回流 Prompt few-shot |

**上线门禁**：多跳问题对照测试无增益就不上——GraphRAG 的运维成本（消歧人工队列、社区重建）只有增益能支付。溢价验证的测试集与评估方法见 §10 与 [教程 16-评估与可观测生态/02-评估数据集管理与版本化]。

## 9. 企业级应用场景

> **本节做什么**：§1-§8 把五件套（本体先行 → 抽取管线 → 局部/全局双模式 → 增量更新 → 评估治理）讲完之后，本节把它们装进真实企业的图谱现场：每一类现场"什么查询在反复发生、关系链断在哪、本篇哪个机制接住"，并用同一个 demo 工程把抽取→建图→受益链整链（§3.1）、消歧三层与仲裁队列（§3.3）、局部子图扩展（§4）、社区检测与摘要（§5）、增量更新一致性（§6）、混合架构三路分工（§7）各跑一遍。**与相邻篇的分工**：[教程 15-架构师进阶/04-高级RAG与AgenticRAG §10] 场景三的多跳走"跳板文档"路线、零图谱；本节六个场景全走图谱——图谱在哪、边怎么删、消歧怎么仲裁，正是 04 篇留给本篇的两个接口。

### 9.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么查询在反复发生 | 卡点：为什么关系链断在这 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 银行/合规 KYC·受益所有人追查 | 监管问"张三对蓝海科技有没有控制力，间接持股多少" | 持股链分散在工商档案与年报里，嵌套持股跨 N 份文档，向量检索只会捞出"都提到这两家公司"的段落 | 抽取→建图→沿 HOLDING 走两跳、比例沿链相乘（§3.1/§4，场景一） |
| 金融风控·关联方识别 | 授信前查"借款人的关联方网络"，同名机构、简称、曾用名满天飞 | 错并两个实体 = 把 A 集团的敞口算到 B 头上，全自动合并错一例污染一片 | 消歧三层 + 仲裁队列，机器不敢判的交人工（§3.3，场景二） |
| 金融风控·反欺诈团伙发现 | "这批新账户里有没有有组织的资金闭环" | 逐个账户看都是正常交易，团伙性藏在账户与账户的关系里，不建关系就看不见 | 社区检测 + 团伙判据：互转成环才像团伙（§5，场景四） |
| 供应链管理·资质穿透核验 | "供 A 组件的供应商中，ISO 认证过且仓库在华南的有谁" | 答案分散在供应商档案、认证库、仓储表三处，任何单表查询都拼不出完整条件链 | 局部子图扩展：hops 与关系过滤共同定边界（§4，场景三） |
| 合规备案·UBO 间接持股认定 | 监管备案要求穿透到自然人，间接持股按比例相乘 | 手工翻股权结构图慢且漏，嵌套一深（60%×100%）口算就出错 | HOLDING 链遍历 + 比例相乘的合规算式（场景一同机制） |
| 供应链金融·放款前尽调 | 借款企业的上游供应商的供应商暴雷，会不会传导到借款人 | 二跳以上的关系只存在于合同与公告文本里，没有结构化表可查 | 二跳子图穿透到自然人实控人（§4，场景三同机制） |
| 制造/研发·质量根因链 | "这个不良批次是哪家供应商的哪批原料带入的" | 批次-工序-供应商的因果分散在工单与检验单里，逐单翻找赶不上量产节奏 | 因果关系建边 + 溯源属性回查（§2/§6） |
| 汽车·召回影响面圈定 | "这批问题零件装到了哪些车型、卖到了哪些市场" | 召回以小时计，人工圈定漏一台就是召回事故 | BOM 图谱一跳圈定 + 增量更新保新鲜（§6） |
| 律所/尽调·利益冲突核查 | "本所是否代理过对方当事人的关联方" | 关联方同名别名混杂，漏查一个关联方就是职业事故 | 消歧三层先正名，再全图关联查询（§3.3，场景二同机制） |
| 政务监管·股权穿透报告 | "这家投标人是否被制裁企业间接控制" | 代持与嵌套结构藏在公告文本里，不抽成图谱就看不见控制链 | 受控本体抽取建图 + HOLDING 链判定（§2/§3.1，场景一同机制） |
| 电商/支付·刷单团伙识别 | "这批新账号与已知黑产账号有多少共同特征" | 单账号行为伪装得正常，团伙性在共同收款人、共同设备链上 | 社区检测的传播纪律：达标关系才计票（§5，场景四同机制） |
| 安全/情报·威胁情报关联 | "本次 IOC 与哪次历史事件是同一组织" | 指标之间的关联散在报告里，人工对时间线对不齐 | 实体消歧 + 关系链回溯（§3.3/§4） |
| 制药/生命科学·药物靶点网络 | "这个靶点的已知药物里有没有可以老药新用的" | 抑制/激活/副作用关系全埋在文献里，非结构化关系进不了统计 | 受控本体抽取建图（§2/§3.1） |
| 集团法务·股权变更监控 | "子公司实控人变更后，关联交易审批链要不要重走" | 变更公告天天来，图谱不同步就答错——全量重建又太贵 | 增量更新：先删边、再合并、后删点（§6，场景五） |
| 全行业·知识平台团队 | "图谱与向量库要不要二选一，预算往哪边压" | 选型错了一边，另一半问题就永远答不了；两份索引成本又都压不掉 | 混合架构三路分工，按问题形态分流（§7，场景六） |

### 9.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：**一个自研邻接表图谱 + 两个 LLM 位桩**。分工立场一句话说清：**图谱纪律是真实的、可逐字复现的**——MERGE 幂等、溯源删边、限跳链枚举、标签传播、先删边后删点的次序，全部是纯 JVM 确定性逻辑，GraphRAG 没有"现成 Spring API"可调，工程难点恰恰在这些纪律里；**LLM 判断环节是桩**——抽取与摘要只覆写 `call(Prompt)` 唯一 abstract 方法（javap 实证）回固定文本，桩比真实模型"稳"，demo 验证的是**机制怎么运转**；抽取质量、摘要的概括水准是模型行为，**以实际运行为准**——那是 §8 评估表要兜的事。全部公司名、人名、账户号为教学自拟，非真实企业。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test145`、启动类 `ApplicationTest145`、路由前缀 `/test145/**`、profile 名与配置文件名 `application-test145.yaml` 逐字一致；工程号本身可以换（本篇 = **test145**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 61517` 后，执行 `export PORT=61517`，下文 curl 统一用 `http://localhost:$PORT/...`（61517 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。六个场景全部无状态、每次请求内自带完整故事线，curl 顺序不敏感、重跑输出逐字一致（两次冷启动实测逐字节比对一致）。

骨架目录树（六个场景共用这一个工程）：

```text
test145/
├── pom.xml                                        # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + spring-ai-client-chat
└── src/main/
    ├── java/test/test145/
    │   ├── ApplicationTest145.java                # 启动类:挂 profile test145(下面给出全文)
    │   ├── graph/                                 # 图谱层:契约与邻接表原语(生产态换 Neo4j,方法签名即 Cypher 语义)
    │   │   ├── ExtractionResult.java              # 抽取契约 record:实体+关系+置信度+持股比例(下面给出全文)
    │   │   └── KnowledgeGraph.java                # 邻接表图谱:MERGE 幂等/溯源删边/限跳链枚举(下面给出全文)
    │   ├── stub/                                  # 桩包:两个模型位桩 + 装配(不携带业务逻辑)
    │   │   ├── ExtractionStubChatModel.java       # 场景一:抽取桩,固定回包由 record 经 Jackson 3 序列化产出(下面给出全文)
    │   │   ├── SummaryStubChatModel.java          # 场景四:摘要桩,词表触发固定摘要(下面给出全文)
    │   │   └── StubConfig.java                    # 装配:桩模型 + 两个 ChatClient Bean(下面给出全文)
    │   ├── seed/
    │   │   └── DemoGraphs.java                    # 场景三/五/六的种子图数据(下面给出全文,全部自拟演示数据)
    │   ├── service/                               # 六个场景的业务类(全文在各自场景节)
    │   │   ├── UboChainService.java               # 场景一:抽取→建图→两跳受益链
    │   │   ├── DisambiguationService.java         # 场景二:消歧三层 + 仲裁队列
    │   │   ├── SubgraphExpandService.java         # 场景三:限跳链枚举 + 多跳问答
    │   │   ├── FraudCommunityService.java         # 场景四:标签传播社区 + 摘要桩
    │   │   ├── IncrementalUpdateService.java      # 场景五:先删边后删点 + MERGE 幂等
    │   │   └── HybridRouteService.java            # 场景六:三路分工路由
    │   └── controller/                            # 六个场景的 HTTP 面(全文在各自场景节)
    │       ├── UboController.java                 # 场景一
    │       ├── DisambiguationController.java      # 场景二
    │       ├── SubgraphController.java            # 场景三
    │       ├── CommunityController.java           # 场景四
    │       ├── GraphUpdateController.java         # 场景五
    │       └── RouteController.java               # 场景六
    └── resources/
        └── application-test145.yaml               # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本。注意：本 demo **没有** Neo4j 依赖——图谱纪律用自研邻接表摆清楚，Neo4j 是规模化演进（§6.2 的"够用先跑"）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test145</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 面全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Spring AI ChatClient 抽象:场景一/四的抽取与摘要链路走 .call().entity()/content(),
             传递依赖带入 spring-ai-model(ChatModel/Prompt/ChatResponse 所在)——
             两个真实模型位全部用桩替换,本 demo 零真实 LLM 调用、零费用;
             图谱本体是自研邻接表(纯 JVM),零 Neo4j 依赖 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景全走 HTTP:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

启动类全文（挂 profile，与配置文件名逐字自洽）：

```java
// test/test145/ApplicationTest145.java —— 启动类:挂 profile test145,与 application-test145.yaml 逐字自洽
package test.test145;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest145 {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ApplicationTest145.class);
        // profile 名与配置文件名 application-test145.yaml 逐字一致:同一台机器可同时跑多个 demo 互不串配置
        app.setAdditionalProfiles("test145");
        app.run(args);
    }
}
```

配置文件全文（无关自动配置全部排除；端口 0 随机分配）：

```yaml
server:
  port: 0            # 随机端口:同一台机器可同时跑多个 demo 工程互不抢端口,实际端口看启动日志

spring:
  autoconfigure:
    exclude:
      # 对话模型位是进程内桩、图谱是内存邻接表——把无关自动配置关掉,上下文才起得来;
      # exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

图谱层两个类是六场景的公共底座，先给全文再进场景。抽取契约 record——LLM 抽出的结构就是它，消歧、建图、受益链计算全都消费它：

```java
// test/test145/graph/ExtractionResult.java —— LLM 抽取的结构化契约(对应 §3.1 的 ExtractionResult)
// 为什么是嵌套 record 单文件:三个类型都是"抽取契约"这一件事的组成部分,只有 ExtractionResult
// 被跨类消费(桩序列化它、服务解析它),两个成员 record 只随它出现——嵌套收口即可;
// 真实业务里契约跨包消费时才按"一 public 类型一文件"拆开。
// record 纯数据无行为,Jackson 3(Boot 4.1 JSON 栈)对 record 的构造器注入解析是原生支持的。
package test.test145.graph;

import java.util.List;

/** 一次抽取的完整产出:实体清单 + 关系清单(与 §3.1 的 system prompt 约束一一对应) */
public record ExtractionResult(
        List<ExtractedEntity> entities,
        List<ExtractedRelation> relations) {

    /** 实体:规范化名称 + 受控类型 + 原文提及形式(mention 供消歧的别名层用) */
    public record ExtractedEntity(String name, String type, String mention) {
    }

    /**
     * 关系:受控词表(HOLDING/DIRECTOR/SUPPLIES/CERTIFIED_BY/LOCATED_IN/...),
     * sharePct 只对持股类关系有意义(董事任职等关系为 null),
     * confidence < 0.7 的低置信抽取照 §3.1 纪律要进人工仲裁队列。
     */
    public record ExtractedRelation(
            String source, String target, String relation,
            Double sharePct, double confidence) {
    }
}
```

邻接表图谱——三条纪律（MERGE 幂等 / 溯源删边 / 限跳链枚举）全部长在这个类的方法里，六个场景只调方法不重写纪律：

```java
// test/test145/graph/KnowledgeGraph.java —— 自研邻接表知识图谱(学习态零外部依赖;生产态换 Neo4j + Cypher MERGE)
// 为什么自研内存版:GraphRAG 的工程难点在"抽取→消歧→建图→遍历"的纪律,不在图存储本身;
// 邻接表把 MERGE 幂等 / 溯源删边 / 限跳 BFS 这三条纪律用纯 JVM 摆清楚,换 Neo4j 时方法签名即 Cypher 语义。
// 为什么处处 LinkedHashMap/LinkedHashSet:遍历输出按"插入序"确定——同一份种子数据重跑多少遍,
// 输出逐字节一致;用 HashMap 顺序随哈希漂移,curl 预期输出就没法逐字对照了。
package test.test145.graph;

import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class KnowledgeGraph {

    /** 实体:id 受控(消歧合并的锚点)、name 规范化名称、type 受控词表(Person/Organization/...) */
    public record Entity(String id, String name, String type) {
    }

    /**
     * 关系边:sourceDoc 是溯源三属性的核心——"这条边是哪个文档贡献的",
     * 增量更新按它反查删除(§6.2 的 doc 级三属性在 demo 里的最小集);
     * sharePct 只对持股类关系有意义(董事任职等关系为 null),受益链计算要用它沿链相乘。
     */
    public record Edge(String sourceId, String relation, String targetId,
                       String sourceDoc, Double sharePct, double confidence) {

        /** 幂等主键:同一三元组只可能有一条边——同源重抽覆盖不新增(对齐 Cypher MERGE 语义);
         *  sharePct 不进主键:股权变更时同一条边被新版抽取覆盖,主键不变、比例更新 */
        public String key() {
            return sourceId + "|" + relation + "|" + targetId;
        }

        /** 可读形态:输出与日志统一用它,遍历结果直接给人看 */
        public String label() {
            return sourceId + " -" + relation + "-> " + targetId;
        }
    }

    /** 一条遍历链:节点 id 序 + 每一跳的可读边标签——多跳答案的"证据链"就是它 */
    public record Chain(List<String> nodes, List<String> edgeLabels) {
    }

    private final Map<String, Entity> entities = new LinkedHashMap<>();
    private final Map<String, Edge> edges = new LinkedHashMap<>();
    /** 邻接表:出边/入边各一份——种子实体不知道别人指向它的边(持股链反查必需入边表) */
    private final Map<String, List<Edge>> outEdges = new LinkedHashMap<>();
    private final Map<String, List<Edge>> inEdges = new LinkedHashMap<>();

    /** MERGE 语义:同 id 覆盖——同实体重抽不产生重复节点 */
    public void merge(Entity e) {
        entities.put(e.id(), e);
        outEdges.computeIfAbsent(e.id(), k -> new ArrayList<>());
        inEdges.computeIfAbsent(e.id(), k -> new ArrayList<>());
    }

    /** MERGE 语义:同 (source|relation|target) 覆盖——抽取管线天生 at-least-once,重跑只更新不重复 */
    public void merge(Edge e) {
        Edge old = edges.put(e.key(), e);
        outEdges.computeIfAbsent(e.sourceId(), k -> new ArrayList<>()).removeIf(x -> x.key().equals(e.key()));
        inEdges.computeIfAbsent(e.targetId(), k -> new ArrayList<>()).removeIf(x -> x.key().equals(e.key()));
        outEdges.get(e.sourceId()).add(e);
        inEdges.get(e.targetId()).add(e);
        // 指向性自愈:新边端点若还没建实体,先占位(消歧合并后由上层补全名称与类型)
        outEdges.computeIfAbsent(e.targetId(), k -> new ArrayList<>());
        inEdges.computeIfAbsent(e.sourceId(), k -> new ArrayList<>());
    }

    public Entity entity(String id) {
        return entities.get(id);
    }

    public int entityCount() {
        return entities.size();
    }

    public int edgeCount() {
        return edges.size();
    }

    public List<Edge> allEdges() {
        return List.copyOf(edges.values());
    }

    /** 双向边集:种子实体的出边 + 入边,过滤关系类型受控词表——子图扩展不漫过无关关系 */
    public List<Edge> edgesTouching(String entityId, Set<String> allowedRelations) {
        List<Edge> result = new ArrayList<>();
        for (Edge e : outEdges.getOrDefault(entityId, List.of())) {
            if (allowedRelations.contains(e.relation())) {
                result.add(e);
            }
        }
        for (Edge e : inEdges.getOrDefault(entityId, List.of())) {
            if (allowedRelations.contains(e.relation())) {
                result.add(e);
            }
        }
        return result;
    }

    /**
     * 局部子图扩展(§4 的 Local 模式):从种子出发枚举 ≤hops 跳的全部链。
     * 为什么限跳数:无向图的邻居数随跳数指数膨胀(d^k),不限跳的"子图"会膨胀成全图——
     * 生产上局部模式必须带 hops 上限与关系类型过滤,子图大小才可控(查询时付费的成本闸)。
     * 为什么按边枚举不走"点-邻点"两级:链要保留"每一跳是什么关系",
     * 供应链穿透与持股穿透的区别就在边标签上,丢边标签答案就丢了证据。
     */
    public List<Chain> expand(String seedId, Set<String> allowedRelations, int hops) {
        List<Chain> chains = new ArrayList<>();
        Deque<List<String>> paths = new LinkedList<>();
        paths.push(List.of(seedId));
        while (!paths.isEmpty()) {
            List<String> path = paths.pop();
            String last = path.get(path.size() - 1);
            if (path.size() - 1 >= hops) {
                continue; // 已到跳数上限:不再外扩(成本闸;链本身已在入队时记录)
            }
            for (Edge e : edgesTouching(last, allowedRelations)) {
                String next = e.sourceId().equals(last) ? e.targetId() : e.sourceId();
                if (path.contains(next)) {
                    continue; // 链内防环:A 供应 B、B 供应 A 不允许走出 A→B→A 的死循环链
                }
                List<String> extended = new ArrayList<>(path);
                extended.add(next);
                List<String> labels = new ArrayList<>();
                for (int i = 0; i < extended.size() - 1; i++) {
                    labels.add(edgeLabelBetween(extended.get(i), extended.get(i + 1), allowedRelations));
                }
                chains.add(new Chain(List.copyOf(extended), List.copyOf(labels)));
                paths.push(extended); // 继续外扩下一跳
            }
        }
        return chains;
    }

    /** 两点间按受控关系取边标签(同两点多关系时取插入序第一条,保证输出确定) */
    private String edgeLabelBetween(String from, String to, Set<String> allowedRelations) {
        for (Edge e : edgesTouching(from, allowedRelations)) {
            if ((e.sourceId().equals(from) && e.targetId().equals(to))
                    || (e.sourceId().equals(to) && e.targetId().equals(from))) {
                return e.label();
            }
        }
        return from + " -?-> " + to; // 不可达(防御分支,正常遍历不会走到)
    }

    /**
     * 增量更新第一步:按 sourceDoc 反查删边(§6.2 的"删除该文档贡献的三元组")。
     * 为什么先删边:边是"点的证据"——先删点会留下指向已删实体的悬挂边(脏图),
     * 先删边后,失去全部证据的点自然变成孤儿,交第二步清理。
     */
    public List<Edge> removeEdgesBySourceDoc(String docId) {
        List<Edge> removed = new ArrayList<>();
        for (Edge e : edges.values()) {
            if (e.sourceDoc().equals(docId)) {
                removed.add(e);
            }
        }
        for (Edge e : removed) {
            edges.remove(e.key());
            outEdges.getOrDefault(e.sourceId(), new ArrayList<>()).removeIf(x -> x.key().equals(e.key()));
            inEdges.getOrDefault(e.targetId(), new ArrayList<>()).removeIf(x -> x.key().equals(e.key()));
            inEdges.getOrDefault(e.sourceId(), new ArrayList<>()).removeIf(x -> x.key().equals(e.key()));
            outEdges.getOrDefault(e.targetId(), new ArrayList<>()).removeIf(x -> x.key().equals(e.key()));
        }
        return removed;
    }

    /** 增量更新第二步:清理孤儿实体(没有任何边挂着的点)——先删边的直接收益在这里兑现 */
    public List<String> removeOrphanEntities() {
        List<String> removed = new ArrayList<>();
        Set<String> touched = new LinkedHashSet<>();
        for (Edge e : edges.values()) {
            touched.add(e.sourceId());
            touched.add(e.targetId());
        }
        for (String id : entities.keySet()) {
            if (!touched.contains(id)) {
                removed.add(id);
            }
        }
        removed.forEach(entities::remove);
        return removed;
    }
}
```

两个模型位桩 + 装配。抽取桩的固定回包**不是手写的 JSON 字符串**——先把固定抽取结果建成 record，再用 Jackson 3（Boot 4.1 JSON 栈，tools.jackson）序列化产出，桩回包与 `.entity()` 的解析契约天然对齐：

```java
// test/test145/stub/ExtractionStubChatModel.java —— 场景一的 LLM 抽取桩(零真实 LLM、零费用、逐字可复现)
// 桩只覆写 ChatModel 唯一 abstract 的 call(Prompt)(javap 实证,spring-ai-model 2.0.0):
//   call(String)/call(Message...)/getOptions()/getDefaultOptions() 全是 default、stream() 不会被
//   .call() 链路碰到——不覆写即继承默认行为(getOptions() default 返回空 ChatOptions,本场景无工具无 per-call 选项)。
// 固定回包 = 一段固定 JSON 文本(真实模型对同一 chunk 的输出形态就是它):
//   为什么不手写 JSON 字符串:固定抽取结果先建成 ExtractionResult record,再用 Jackson 3
//   (Boot 4.1 JSON 栈,tools.jackson)序列化产出——线格式由 record 决定,改字段改一处即可;
//   ChatClient 的 .entity(ExtractionResult.class) 会把这段文本原样解析回同一个 record——
//   桩回包与解析契约天然对齐,不会出现"桩能产、entity 解不了"的错位。
package test.test145.stub;

import java.util.List;

import tools.jackson.databind.ObjectMapper;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import test.test145.graph.ExtractionResult;

public class ExtractionStubChatModel implements ChatModel {

    private final ObjectMapper mapper = new ObjectMapper();

    /** 固定抽取结果:模拟真实 LLM 按 §3.1 的本体约束对工商档案 chunk 的抽取产出 */
    private final ExtractionResult fixedResult = new ExtractionResult(
            List.of(
                    new ExtractionResult.ExtractedEntity("张三", "Person", "张三"),
                    new ExtractionResult.ExtractedEntity("恒信控股", "Organization", "恒信控股有限公司"),
                    new ExtractionResult.ExtractedEntity("蓝海科技", "Organization", "蓝海科技(深圳)有限公司")),
            List.of(
                    // 持股链:张三 60% 控恒信控股,恒信控股 100% 控蓝海科技——两跳受益链条的素材
                    new ExtractionResult.ExtractedRelation("张三", "恒信控股", "HOLDING", 60.0, 0.95),
                    new ExtractionResult.ExtractedRelation("恒信控股", "蓝海科技", "HOLDING", 100.0, 0.95),
                    // 低置信抽取(confidence < 0.7):照 §3.1 纪律要标记出来,供上层进仲裁队列,不直接采信
                    new ExtractionResult.ExtractedRelation("张三", "恒信控股", "DIRECTOR", null, 0.60)));

    private final String fixedAnswer = mapper.writeValueAsString(fixedResult);

    @Override
    public ChatResponse call(Prompt prompt) {
        // 桩不看 prompt 内容:同一固定回包让"抽取→建图→查询"整链确定化——
        // 桩验证的是机制(链路怎么走),抽取质量以实际运行为准(那是 §8 评估的事)
        return new ChatResponse(List.of(new Generation(new AssistantMessage(fixedAnswer))));
    }
}
```

```java
// test/test145/stub/SummaryStubChatModel.java —— 场景四的社区摘要桩(零真实 LLM)
// 与抽取桩同一纪律:只覆写 ChatModel 唯一 abstract 的 call(Prompt)(javap 实证)。
// 固定摘要按 prompt 里的触发词回两套文本——让"社区检测(确定性)→摘要生成(桩)"的链路
// 能区分两个团伙,机制可验证;摘要的语义质量(概括是否到位、有无漏读)是模型行为,
// 桩给不出、也不许编——真实摘要文本以实际运行为准。
package test.test145.stub;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

public class SummaryStubChatModel implements ChatModel {

    @Override
    public ChatResponse call(Prompt prompt) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(summaryFor(prompt)))));
    }

    /** 按社区成员清单里的触发词回固定摘要:桩的"智能"只有这一张词表,规则透明可复现 */
    private String summaryFor(Prompt prompt) {
        String text = String.join("\n", prompt.getInstructions().stream()
                .map(m -> m.getText() == null ? "" : m.getText()).toList());
        if (text.contains("F1")) {
            return "摘要(桩固定文本):该社区 5 个账户形成资金闭环,多笔对倒转账集中在 3 天内,特征与自资金池团伙一致。";
        }
        if (text.contains("F6")) {
            return "摘要(桩固定文本):该社区 3 个账户两两互转,笔数少但单笔金额高,疑似过桥提现团伙。";
        }
        // 词表未命中:如实回"无法概括"——桩不许编造超出词表的"智能"
        return "摘要(桩固定文本):成员过少或无特征词,不予概括,留人工复核。";
    }
}
```

```java
// test/test145/stub/StubConfig.java —— 装配:两个模型位桩 + 各自的 ChatClient
// 为什么手写装配:OpenAI 自动配置已被 yaml exclude 关掉(没有 API Key 也能起上下文),
// ChatClient.Builder 不再有现成 Bean——桩模型 + ChatClient.builder(桩).build() 自己装配,
// 服务类拿到的仍是标准 ChatClient,生产态换真实模型时只改这个类、服务代码零改动。
package test.test145.stub;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StubConfig {

    @Bean
    public ExtractionStubChatModel extractionStubChatModel() {
        return new ExtractionStubChatModel();
    }

    @Bean
    public SummaryStubChatModel summaryStubChatModel() {
        return new SummaryStubChatModel();
    }

    /** 场景一专用:抽取链路走 .call().entity(ExtractionResult.class) 的结构化输出 */
    @Bean
    public ChatClient extractionChatClient(ExtractionStubChatModel model) {
        return ChatClient.builder(model).build();
    }

    /** 场景四专用:摘要链路走 .call().content() 取纯文本 */
    @Bean
    public ChatClient summaryChatClient(SummaryStubChatModel model) {
        return ChatClient.builder(model).build();
    }
}
```

种子数据（场景三/五/六共用；全部自拟演示数据）：

```java
// test/test145/seed/DemoGraphs.java —— 各场景种子图数据(全部自拟演示数据,非真实企业)
// 为什么集中一个种子类:六个场景的图谱语料同源同风格,谁贡献了什么数据一眼可查;
// 每个方法都 new 一个全新 KnowledgeGraph——场景之间零共享状态,curl 顺序不敏感、重跑输出一致。
package test.test145.seed;

import java.util.List;

import test.test145.graph.ExtractionResult;
import test.test145.graph.KnowledgeGraph;

public final class DemoGraphs {

    private DemoGraphs() {
    }

    /** 场景三:供应链穿透种子图——A 组件的 4 家供应商,其中 2 家"ISO 认证 + 华南仓"双达标 */
    public static KnowledgeGraph supplyGraph() {
        KnowledgeGraph g = new KnowledgeGraph();
        g.merge(new KnowledgeGraph.Entity("COMP:A组件", "A组件", "Component"));
        g.merge(new KnowledgeGraph.Entity("ORG:恒达精密", "恒达精密", "Organization"));
        g.merge(new KnowledgeGraph.Entity("ORG:蓝天部件", "蓝天部件", "Organization"));
        g.merge(new KnowledgeGraph.Entity("ORG:宏远五金", "宏远五金", "Organization"));
        g.merge(new KnowledgeGraph.Entity("ORG:迅捷贸易", "迅捷贸易", "Organization"));
        g.merge(new KnowledgeGraph.Entity("CON:ISO9001", "ISO9001质量体系", "Concept"));
        g.merge(new KnowledgeGraph.Entity("CON:华南仓", "华南仓储", "Concept"));
        g.merge(new KnowledgeGraph.Entity("CON:华东仓", "华东仓储", "Concept"));
        g.merge(new KnowledgeGraph.Entity("P:张家兴", "张家兴", "Person"));
        // 供应关系:一跳(谁在供 A 组件)
        g.merge(new KnowledgeGraph.Edge("ORG:恒达精密", "SUPPLIES", "COMP:A组件", "DOC-SUPPLY", null, 0.95));
        g.merge(new KnowledgeGraph.Edge("ORG:蓝天部件", "SUPPLIES", "COMP:A组件", "DOC-SUPPLY", null, 0.95));
        g.merge(new KnowledgeGraph.Edge("ORG:宏远五金", "SUPPLIES", "COMP:A组件", "DOC-SUPPLY", null, 0.95));
        g.merge(new KnowledgeGraph.Edge("ORG:迅捷贸易", "SUPPLIES", "COMP:A组件", "DOC-SUPPLY", null, 0.95));
        // 认证与属地:二跳(供应商的资质与仓库)——多跳答案的证据全在这层
        g.merge(new KnowledgeGraph.Edge("ORG:恒达精密", "CERTIFIED_BY", "CON:ISO9001", "DOC-SUPPLY", null, 0.9));
        g.merge(new KnowledgeGraph.Edge("ORG:蓝天部件", "CERTIFIED_BY", "CON:ISO9001", "DOC-SUPPLY", null, 0.9));
        g.merge(new KnowledgeGraph.Edge("ORG:迅捷贸易", "CERTIFIED_BY", "CON:ISO9001", "DOC-SUPPLY", null, 0.9));
        g.merge(new KnowledgeGraph.Edge("ORG:恒达精密", "LOCATED_IN", "CON:华南仓", "DOC-SUPPLY", null, 0.9));
        g.merge(new KnowledgeGraph.Edge("ORG:宏远五金", "LOCATED_IN", "CON:华南仓", "DOC-SUPPLY", null, 0.9));
        g.merge(new KnowledgeGraph.Edge("ORG:迅捷贸易", "LOCATED_IN", "CON:华南仓", "DOC-SUPPLY", null, 0.9));
        g.merge(new KnowledgeGraph.Edge("ORG:蓝天部件", "LOCATED_IN", "CON:华东仓", "DOC-SUPPLY", null, 0.9));
        // 穿透关系:恒达精密的实际控制人——二跳才能走到的人(供应链穿透到自然人)
        g.merge(new KnowledgeGraph.Edge("P:张家兴", "HOLDING", "ORG:恒达精密", "DOC-SUPPLY", 80.0, 0.9));
        return g;
    }

    /** 场景六:混合路由的图谱路种子图——与场景一同一家公司的持股链,反查方向(从公司找受益人) */
    public static KnowledgeGraph uboGraph() {
        KnowledgeGraph g = new KnowledgeGraph();
        g.merge(new KnowledgeGraph.Entity("P:张三", "张三", "Person"));
        g.merge(new KnowledgeGraph.Entity("ORG:恒信控股", "恒信控股", "Organization"));
        g.merge(new KnowledgeGraph.Entity("ORG:蓝海科技", "蓝海科技", "Organization"));
        g.merge(new KnowledgeGraph.Edge("P:张三", "HOLDING", "ORG:恒信控股", "DOC-A", 60.0, 0.95));
        g.merge(new KnowledgeGraph.Edge("ORG:恒信控股", "HOLDING", "ORG:蓝海科技", "DOC-A", 100.0, 0.95));
        return g;
    }

    /** 场景五:DOC-A v1 的抽取结果(张三持股恒信控股)——与场景一同一份工商档案的第一版 */
    public static ExtractionResult docAv1() {
        return new ExtractionResult(
                List.of(
                        new ExtractionResult.ExtractedEntity("张三", "Person", "张三"),
                        new ExtractionResult.ExtractedEntity("恒信控股", "Organization", "恒信控股有限公司"),
                        new ExtractionResult.ExtractedEntity("蓝海科技", "Organization", "蓝海科技(深圳)有限公司")),
                List.of(
                        new ExtractionResult.ExtractedRelation("张三", "恒信控股", "HOLDING", 60.0, 0.95),
                        new ExtractionResult.ExtractedRelation("张三", "恒信控股", "DIRECTOR", null, 0.90),
                        new ExtractionResult.ExtractedRelation("恒信控股", "蓝海科技", "HOLDING", 100.0, 0.95)));
    }

    /** 场景五:DOC-A v2 的抽取结果——张三转让股份退场、李四接盘(DIRECTOR 关系也换人) */
    public static ExtractionResult docAv2() {
        return new ExtractionResult(
                List.of(
                        new ExtractionResult.ExtractedEntity("李四", "Person", "李四"),
                        new ExtractionResult.ExtractedEntity("恒信控股", "Organization", "恒信控股有限公司"),
                        new ExtractionResult.ExtractedEntity("蓝海科技", "Organization", "蓝海科技(深圳)有限公司")),
                List.of(
                        new ExtractionResult.ExtractedRelation("李四", "恒信控股", "HOLDING", 60.0, 0.95),
                        new ExtractionResult.ExtractedRelation("李四", "恒信控股", "DIRECTOR", null, 0.90),
                        new ExtractionResult.ExtractedRelation("恒信控股", "蓝海科技", "HOLDING", 100.0, 0.95)));
    }
}
```

**场景一：合规 KYC·受益所有人（UBO）追查——抽取桩→建图→两跳受益链（§3.1 的完整整链）**

业务现场：反洗钱 KYC 审查要回答"张三对蓝海科技有没有控制力"。答案不在任何一份文档里：张三持股恒信控股 60% 在工商档案，恒信控股持股蓝海科技 100% 在另一份年报——两跳关系链 + 间接持股算式（60%×100%=60%），向量检索给不出，图谱给得出。本场景拧的唯一旋钮是**置信度分流线（0.7）与受益认定线（50%）**：抽取出的低置信关系不建边、挂人工；间接持股沿链相乘过了线才算受益链条。

整链时序（生产态把桩换成真实 LLM，链路形态不变）：

```mermaid
sequenceDiagram
    participant C as 合规官
    participant UC as UboController
    participant US as UboChainService
    participant CC as ChatClient
    participant ST as 抽取桩(生产=真实LLM)
    participant KG as KnowledgeGraph(邻接表)
    C->>UC: POST /test145/ubo/chain 档案chunk
    UC->>US: trace(chunk)
    US->>CC: prompt().system(本体约束).user(chunk)
    CC->>ST: call(Prompt)
    ST-->>CC: ChatResponse(固定抽取JSON,record序列化产出)
    CC-->>US: entity(ExtractionResult.class)解析回record
    US->>KG: merge实体与关系·confidence<0.7不建边
    US->>KG: 从Person沿HOLDING出边走≤2跳
    KG-->>US: 链与比例·60%×100%=60%
    US-->>UC: UboResponse(抽取结果+图规模+低置信清单+受益认定)
    UC-->>C: 200 JSON(uboConfirmed=蓝海科技60%)
```

图怎么读：桩回包经 `entity()` 解析回强类型 record——这一段是 §3.1 的真实 Spring API（ChatClient → call → entity），桩只替换了"模型"这一环；建图时低置信 DIRECTOR 关系被分流到人工清单；受益链在邻接表上按比例相乘，60% 过 50% 认定线。

服务与 HTTP 面全文：

```java
// test/test145/service/UboChainService.java —— 场景一:合规 KYC·受益所有人(UBO)追查
// 整链 = LLM 抽取(.entity() 结构化输出)→ 建图(邻接表 MERGE)→ 沿 HOLDING 关系走 ≤2 跳算间接持股。
// 三个工程纪律在代码里的落点:
//   ① 低置信抽取(confidence < 0.7)不建边、单独回传——§3.1 "不确定的抽取标注 confidence"的下游动作;
//   ② 建图 MERGE 幂等:同 id 实体/同三元组边覆盖不新增(重抽同一档案不会翻倍);
//   ③ 受益认定用"持股比例沿链相乘 ≥ 50%"——间接持股的合规口径,不是"有边就算"。
package test.test145.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import test.test145.graph.ExtractionResult;
import test.test145.graph.KnowledgeGraph;

@Service
public class UboChainService {

    /** 低置信阈值:§3.1 的抽取纪律——低于它的关系只报告不采信 */
    private static final double LOW_CONFIDENCE = 0.70;

    /** 受益认定线:间接持股 ≥50% 视为受益所有人(合规常用口径,demo 取整便于口算) */
    private static final double UBO_THRESHOLD = 50.0;

    /** 本体:id 前缀 = 实体类型受控词表的首字母——同名不同类型的实体在 id 层就分开了 */
    private static final Map<String, String> TYPE_PREFIX = Map.of(
            "Person", "P", "Organization", "O", "Concept", "C",
            "Component", "COMP", "Event", "E", "Product", "PRD");

    private static final String SYSTEM_PROMPT = """
            从给定文本抽取实体与关系。规则:
            1. 实体类型只允许: Person/Organization/Product/Concept/Event
            2. 关系类型只允许: WORKS_FOR/INVESTS_IN/PARTNERS_WITH/MENTIONS/SUBSUMES/HOLDING/DIRECTOR
            3. 每个实体给出规范化名称与原文提及形式
            4. 不确定的抽取标注 confidence < 0.7""";

    private final ChatClient extractionChatClient;

    public UboChainService(ChatClient extractionChatClient) {
        // 按名注入:工程里还有场景四的 summaryChatClient 同型 Bean,名字即装配依据
        this.extractionChatClient = extractionChatClient;
    }

    /** 入参:被审查的工商档案 chunk(真实链路里它决定抽取结果;demo 的桩只回固定包) */
    public record UboRequest(String chunk) {
    }

    /** 一条受益链:节点序 + 每跳持股比例,比例沿链相乘得到间接持股 */
    public record UboChain(List<String> path, List<Double> sharePcts, double effectivePct) {
    }

    public record UboResponse(
            ExtractionResult extracted,
            int graphNodes,
            int graphEdges,
            List<String> lowConfidenceRelations,
            List<UboChain> holdingChains,
            List<String> uboConfirmed) {
    }

    public UboResponse trace(String chunk) {
        // ① LLM 抽取:ChatClient 桩链路,.entity() 把桩回包的 JSON 文本解析回强类型 record(§3.1 的真实 API)
        ExtractionResult ex = extractionChatClient.prompt()
                .system(SYSTEM_PROMPT)
                .user(chunk)
                .call()
                .entity(ExtractionResult.class);

        // ② 建图:实体按"类型前缀+名称"建 id(消歧后的稳定锚点),关系按置信度分流
        KnowledgeGraph graph = new KnowledgeGraph();
        Map<String, String> typeByName = new LinkedHashMap<>();
        for (ExtractionResult.ExtractedEntity e : ex.entities()) {
            graph.merge(new KnowledgeGraph.Entity(entityId(e.type(), e.name()), e.name(), e.type()));
            typeByName.put(e.name(), e.type()); // 关系端点按这个名字→类型表解析 id,别把人建成了组织
        }
        List<String> lowConfidence = new ArrayList<>();
        for (ExtractionResult.ExtractedRelation r : ex.relations()) {
            if (r.confidence() < LOW_CONFIDENCE) {
                // 低置信:只报告不建边——错一条边污染一片,先进仲裁队列等人工
                lowConfidence.add(r.source() + " -" + r.relation() + "-> " + r.target()
                        + " (confidence=" + r.confidence() + ",未建边,待人工)");
                continue;
            }
            graph.merge(new KnowledgeGraph.Edge(
                    entityId(typeByName.getOrDefault(r.source(), "X"), r.source()), r.relation(),
                    entityId(typeByName.getOrDefault(r.target(), "X"), r.target()),
                    "DOC-A", r.sharePct(), r.confidence()));
        }

        // ③ UBO 追查:从自然人出发沿 HOLDING 走 ≤2 跳,比例沿链相乘
        List<UboChain> chains = new ArrayList<>();
        for (ExtractionResult.ExtractedEntity e : ex.entities()) {
            if (!"Person".equals(e.type())) {
                continue; // 受益所有人追查从自然人种子出发
            }
            chains.addAll(holdingChains(graph, entityId(e.type(), e.name())));
        }
        List<String> confirmed = chains.stream()
                .filter(c -> c.effectivePct() >= UBO_THRESHOLD)
                .map(c -> c.path().get(c.path().size() - 1) + " (经 " + String.join(" → ", c.path())
                        + ",间接持股 " + pct(c.effectivePct()) + ")")
                .toList();

        return new UboResponse(ex, graph.entityCount(), graph.edgeCount(),
                lowConfidence, chains, confirmed);
    }

    /** 沿 HOLDING 出边枚举 ≤2 跳的持股链——跳数上限就是子图爆炸的成本闸(§4 的 hops 语义在这里同构) */
    private List<UboChain> holdingChains(KnowledgeGraph graph, String seedId) {
        List<UboChain> result = new ArrayList<>();
        for (KnowledgeGraph.Edge first : graph.edgesTouching(seedId, Set.of("HOLDING"))) {
            if (!first.sourceId().equals(seedId)) {
                continue; // 只看出边:UBO 是"我控谁"方向,入边是反查(场景六的路线)
            }
            String mid = first.targetId();
            boolean extended = false;
            for (KnowledgeGraph.Edge second : graph.edgesTouching(mid, Set.of("HOLDING"))) {
                if (!second.sourceId().equals(mid) || second.targetId().equals(seedId)) {
                    continue; // 防环:A 控制 B、B 控制 A 不许走出 A→B→A
                }
                extended = true;
                // 间接持股 = 各跳比例相乘:60%×100% = 60%——"隔了一层还剩多少控制力"的合规算式
                double effective = nvl(first.sharePct()) * nvl(second.sharePct()) / 100.0;
                result.add(new UboChain(
                        List.of(nameOf(graph, seedId), nameOf(graph, mid), nameOf(graph, second.targetId())),
                        List.of(first.sharePct(), second.sharePct()), effective));
            }
            if (!extended) {
                result.add(new UboChain(List.of(nameOf(graph, seedId), nameOf(graph, mid)),
                        List.of(first.sharePct()), nvl(first.sharePct())));
            }
        }
        return result;
    }

    /** 持股比例缺省按 0 处理:缺比例的持股边没有"控制力",不许默认 100% 放大认定 */
    private double nvl(Double sharePct) {
        return sharePct == null ? 0.0 : sharePct;
    }

    /** 60.0 → "60%";36.0 → "36%"——输出口径统一,口算可核对 */
    private String pct(double v) {
        return (v == Math.floor(v) ? String.valueOf((long) v) : String.valueOf(v)) + "%";
    }

    private String entityId(String type, String name) {
        return TYPE_PREFIX.getOrDefault(type, "X") + ":" + name;
    }

    private String nameOf(KnowledgeGraph graph, String id) {
        KnowledgeGraph.Entity e = graph.entity(id);
        return e != null ? e.name() : id;
    }
}
```

```java
// test/test145/controller/UboController.java —— 场景一 HTTP 面:一条档案 chunk,看抽取→建图→受益链全程
package test.test145.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test145.service.UboChainService;

@RestController
@RequestMapping("/test145")
public class UboController {

    private final UboChainService uboChainService;

    public UboController(UboChainService uboChainService) {
        this.uboChainService = uboChainService;
    }

    /** POST + JSON 体:chunk 是审查输入;抽取桩不看内容,输出恒定——机制验证即可重放 */
    @PostMapping("/ubo/chain")
    public UboChainService.UboResponse chain(@RequestBody UboChainService.UboRequest request) {
        return uboChainService.trace(request.chunk());
    }
}
```

✅ **跑一下**：

```bash
# 场景一:一份工商档案 chunk,看抽取→建图→受益链全程(抽取桩不看内容,输出恒定可重放)
curl -s -X POST "http://localhost:$PORT/test145/ubo/chain" -H 'Content-Type: application/json' -d '{"chunk":"恒信控股有限公司工商档案:股东张三认缴出资60%,恒信控股持有蓝海科技(深圳)有限公司100%股权;另有一条董事任职记录疑似张三,待核实。"}'
```

预期输出（一行逐字对照）：

```
{"extracted":{"entities":[{"name":"张三","type":"Person","mention":"张三"},{"name":"恒信控股","type":"Organization","mention":"恒信控股有限公司"},{"name":"蓝海科技","type":"Organization","mention":"蓝海科技(深圳)有限公司"}],"relations":[{"source":"张三","target":"恒信控股","relation":"HOLDING","sharePct":60.0,"confidence":0.95},{"source":"恒信控股","target":"蓝海科技","relation":"HOLDING","sharePct":100.0,"confidence":0.95},{"source":"张三","target":"恒信控股","relation":"DIRECTOR","sharePct":null,"confidence":0.6}]},"graphNodes":3,"graphEdges":2,"lowConfidenceRelations":["张三 -DIRECTOR-> 恒信控股 (confidence=0.6,未建边,待人工)"],"holdingChains":[{"path":["张三","恒信控股","蓝海科技"],"sharePcts":[60.0,100.0],"effectivePct":60.0}],"uboConfirmed":["蓝海科技 (经 张三 → 恒信控股 → 蓝海科技,间接持股 60%)"]}
```

**怎么读这条输出**：`extracted` 是 `.entity()` 解析回的抽取契约原文（三个实体、三条关系，含每条的 confidence）；`graphEdges=2`——三条关系只建了两条边，DIRECTOR 的 confidence=0.6 低于 0.7 分流线，进 `lowConfidenceRelations` 挂人工、不建边；`holdingChains` 里 60×100/100=60，`uboConfirmed` 给出认定结论"蓝海科技，经张三 → 恒信控股 → 蓝海科技，间接持股 60%"。失败排查：连接拒绝 → 端口不对，回启动日志取实际端口；`extracted` 里字段名对不上 → 抽取契约 record 被改过，`entity()` 按 record 字段名解析，恢复原文件重跑。

**场景二：金融风控·关联方识别——消歧三层与仲裁队列（§3.3 的可运行版）**

业务现场：授信审批要合并"工行、工商银行、ICBC"三个叫法，还要判定文本里出现两次的"苹果"哪次是公司、哪次是水果。本场景拧的唯一旋钮是**三层的裁决权边界**：L1 别名表命中即合并（人工维护过的表，置信 1.0）；L2 只圈候选集、绝不直接合并；L3 按上下文裁决——裁决不了就留队交人工，这条底线就是"消歧全自动是反模式"（§11 反模式 2）的代码形态。

服务与 HTTP 面全文：

```java
// test/test145/service/DisambiguationService.java —— 场景二:金融风控·实体链接与消歧仲裁(§3.3 三层串联)
// 为什么消歧不能全自动:同名不同物/同物不同名全自动合并错一例污染一片——三层各司其职:
//   L1 别名表(规则,快,命中即合并)→ L2 候选集(真实系统用嵌入相似度>阈值,同名/近名只进候选不直接合并)
//   → L3 LLM 裁决(低频,按上下文裁决;桩用词表规则模拟,demo 里对裁决不了的如实留队)。
// 为什么无候选无别名的提及"新建实体"而不是硬合并:图谱宁可有重复、不可有错并——
// 重复实体可以事后消歧修复(§8 结构健康指标),错并的两个实体拆开要倒查全部下游。
// 队列语义:生产里仲裁队列跨请求持久(Redis/DB),demo 取"作业内快照"——随响应带出,无状态,curl 可重放。
package test.test145.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

@Service
public class DisambiguationService {

    /** L2 候选库:已知实体(真实系统在图库/向量库里按名称+描述召回,这里固定两张同名"苹果");
     *  必须 LinkedHashMap:Map.of 迭代序随哈希漂移,候选集顺序会跨启动变化,输出就不可复现了 */
    private static final Map<String, String> CANDIDATE_STORE = new LinkedHashMap<>(Map.of(
            "ORG:APPLE-TECH", "苹果",
            "CON:APPLE-FRUIT", "苹果",
            "ORG:TENCENT", "腾讯控股"));

    /** L1 别名表:提及形式 → 规范实体 id(预置+人工维护,命中即合并,§3.3 的规则层) */
    private static final Map<String, String> ALIAS_TABLE = Map.of(
            "工商银行", "ORG:ICBC", "工行", "ORG:ICBC", "ICBC", "ORG:ICBC",
            "腾讯控股", "ORG:TENCENT", "腾讯", "ORG:TENCENT");

    /** L3 仲裁桩词表:公司语境词 → 科技公司苹果;水果语境词 → 水果苹果(桩的"智能"边界到此为止) */
    private static final Set<String> COMPANY_CONTEXT = Set.of("发布", "手机", "新品", "市值", "财报");
    private static final Set<String> FRUIT_CONTEXT = Set.of("维C", "水果", "食用", "果糖", "产地");

    /** 入参:一条提及 = 名字 + 它出现的上下文句——消歧离开上下文就无法裁决,这正是它不能全自动的原因 */
    public record MentionInput(String mention, String context) {
    }

    public record BatchRequest(List<MentionInput> mentions) {
    }

    /** 一条消歧决定:ALIAS_MERGE(别名合并)/ADJUDICATED(仲裁桩裁决)/NEW_ENTITY(新建)/QUEUED(留队人审) */
    public record Resolution(String mention, String context, String decision,
                             String targetId, double confidence) {
    }

    /** 一条待人工仲裁:候选集 + 为什么机器不敢判 */
    public record QueueItem(String queueId, String mention, String context,
                            List<String> candidateIds, String reason) {
    }

    public record BatchResponse(List<Resolution> resolved, List<QueueItem> queue) {
    }

    public BatchResponse resolveBatch(BatchRequest request) {
        List<Resolution> resolved = new ArrayList<>();
        List<QueueItem> queue = new ArrayList<>();
        int newEntitySeq = 0;

        for (MentionInput m : request.mentions()) {
            // L1 规则层:别名表命中即合并(置信 1.0——人工维护过的表,错了走表维护流程)
            String aliasTarget = ALIAS_TABLE.get(m.mention());
            if (aliasTarget != null) {
                resolved.add(new Resolution(m.mention(), m.context(), "ALIAS_MERGE", aliasTarget, 1.0));
                continue;
            }
            // L2 候选层:名称完全相同的已知实体全进候选集——只圈范围,不直接合并
            List<String> candidates = CANDIDATE_STORE.entrySet().stream()
                    .filter(e -> e.getValue().equals(m.mention()))
                    .map(Map.Entry::getKey)
                    .toList();
            if (candidates.isEmpty()) {
                // 无别名无候选:新建实体(宁重复不错并);真实系统还会用嵌入近邻再兜一层
                newEntitySeq++;
                resolved.add(new Resolution(m.mention(), m.context(), "NEW_ENTITY",
                        "NEW:ENT-" + newEntitySeq, 0.8));
                continue;
            }
            // L3 仲裁层:候选集非空,按上下文裁决(真实系统是低频 LLM 调用,桩用词表规则)
            if (m.context() != null && COMPANY_CONTEXT.stream().anyMatch(m.context()::contains)) {
                resolved.add(new Resolution(m.mention(), m.context(), "ADJUDICATED", "ORG:APPLE-TECH", 0.9));
                continue;
            }
            if (m.context() != null && FRUIT_CONTEXT.stream().anyMatch(m.context()::contains)) {
                resolved.add(new Resolution(m.mention(), m.context(), "ADJUDICATED", "CON:APPLE-FRUIT", 0.9));
                continue;
            }
            // 桩词表未命中:如实留队——机器不敢判的就交人工,这一条是消歧纪律的底线
            queue.add(new QueueItem("QM-" + (queue.size() + 1), m.mention(), m.context(),
                    candidates, "上下文无公司/水果特征词,候选集并列无法裁决"));
        }
        return new BatchResponse(resolved, queue);
    }
}
```

```java
// test/test145/controller/DisambiguationController.java —— 场景二 HTTP 面:一批提及,看三层消歧各自怎么判
package test.test145.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test145.service.DisambiguationService;

@RestController
@RequestMapping("/test145")
public class DisambiguationController {

    private final DisambiguationService disambiguationService;

    public DisambiguationController(DisambiguationService disambiguationService) {
        this.disambiguationService = disambiguationService;
    }

    /** POST + JSON 体:批次作业语义——每次调用带全部提及,响应自带队列快照,可重放 */
    @PostMapping("/disambiguate/batch")
    public DisambiguationService.BatchResponse batch(
            @RequestBody DisambiguationService.BatchRequest request) {
        return disambiguationService.resolveBatch(request);
    }
}
```

✅ **跑一下**（一条批次：五个提及覆盖四种裁决路径）：

```bash
# 场景二:同批五提及——别名命中×2、按上下文仲裁×1、裁决不了留队×1、无候选新建×1
curl -s -X POST "http://localhost:$PORT/test145/disambiguate/batch" -H 'Content-Type: application/json' -d '{"mentions":[{"mention":"工行","context":"工行发布三季报"},{"mention":"腾讯控股","context":"腾讯控股增持公告"},{"mention":"苹果","context":"苹果发布新款手机"},{"mention":"苹果","context":"苹果股价今日波动"},{"mention":"米高梅娱乐","context":"米高梅娱乐完成注册"}]}'
```

预期输出（一行逐字对照）：

```
{"resolved":[{"mention":"工行","context":"工行发布三季报","decision":"ALIAS_MERGE","targetId":"ORG:ICBC","confidence":1.0},{"mention":"腾讯控股","context":"腾讯控股增持公告","decision":"ALIAS_MERGE","targetId":"ORG:TENCENT","confidence":1.0},{"mention":"苹果","context":"苹果发布新款手机","decision":"ADJUDICATED","targetId":"ORG:APPLE-TECH","confidence":0.9},{"mention":"米高梅娱乐","context":"米高梅娱乐完成注册","decision":"NEW_ENTITY","targetId":"NEW:ENT-1","confidence":0.8}],"queue":[{"queueId":"QM-1","mention":"苹果","context":"苹果股价今日波动","candidateIds":["ORG:APPLE-TECH","CON:APPLE-FRUIT"],"reason":"上下文无公司/水果特征词,候选集并列无法裁决"}]}
```

**怎么读这条输出**：五个提及四种去向——"工行/腾讯控股"走 ALIAS_MERGE（L1 规则层，confidence=1.0）；两次出现的"苹果"分道扬镳："苹果发布新款手机"被仲裁桩判给 ORG:APPLE-TECH（"发布"是公司语境词），"苹果股价今日波动"上下文里公司/水果特征词都没有，仲裁桩**如实留队**（QM-1 携带两个候选）而不是瞎猜；"米高梅娱乐"无别名无候选，NEW_ENTITY 宁重复不错并。注意同一个名字两次出现走向不同——**消歧离开上下文就无法裁决**，这正是它不能全自动的原因。生产队列跨请求持久（Redis/DB），demo 取作业内快照随响应带出，重放输出才逐字一致。失败排查：`candidateIds` 顺序漂移 → 候选库常量被改回了 `Map.of`（迭代序不稳定），换回 LinkedHashMap。

**场景三：供应链穿透·局部子图扩展——hops 与关系过滤共同定边界（§4 的 Local 模式）**

业务现场：采购要回答"供 A 组件的供应商中，ISO 认证过且仓库在华南的有谁"——供应商档案、认证库、仓储表三处数据必须串成一条链。本场景拧的唯一旋钮是**子图边界**：hops 限制与关系类型过滤既封顶成本（子图大小可控、查询时付费），也圈死了可答范围——边界太窄的子图，答案就是空，这不是缺陷，是"子图边界=可答范围"的直接展示。

服务与 HTTP 面全文：

```java
// test/test145/service/SubgraphExpandService.java —— 场景三:供应链穿透·局部子图扩展(§4 Local 模式)
// 多跳问题的答案从子图里"算"出来,不是从文本里"猜"出来:
//   hops + 关系类型过滤决定子图边界 → 子图边界决定可答范围——
//   只带 SUPPLIES 一跳的子图连"认证与属地"都看不见,这就是局部模式的成本闸与能力边界是同一件事。
// 为什么限制 hops:无向邻居数按 d^k 指数膨胀,不限跳的"局部"会膨胀成全图;
// demo 硬闸 hops ≤ 3,超过直接拒绝——生产里这个闸就是查询时付费的成本上限。
package test.test145.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;

import test.test145.graph.KnowledgeGraph;
import test.test145.seed.DemoGraphs;

@Service
public class SubgraphExpandService {

    /** 子图硬闸:超过 3 跳直接拒绝——爆炸的不是内存是"查询时付费"的 Token 账(§4 成本结构) */
    private static final int MAX_HOPS = 3;

    /** 一跳供应商名单上的多跳问句固定问这三样:认证、属地、控制人 */
    private static final String CERT_TARGET = "CON:ISO9001";
    private static final String SOUTH_WAREHOUSE = "CON:华南仓";

    /** 一条链的对外形态:节点名序 + 每跳关系边(答案的证据链) */
    public record ChainView(List<String> nodes, List<String> edgeLabels) {
    }

    public record SubgraphResponse(
            String seed, int hops, List<String> relations,
            int chainCount,
            List<ChainView> chains,
            List<String> qualifiedSuppliers,
            String answerNote) {
    }

    public SubgraphResponse expand(String seed, int hops, List<String> relations) {
        if (hops < 1 || hops > MAX_HOPS) {
            throw new IllegalArgumentException("hops 必须在 1.." + MAX_HOPS + ",收到 " + hops);
        }
        KnowledgeGraph graph = DemoGraphs.supplyGraph();
        Set<String> allowed = Set.copyOf(relations);

        // 局部子图扩展:种子 → ≤hops 跳链枚举(链即证据,边标签即关系证据)
        List<KnowledgeGraph.Chain> chains = graph.expand(entityId(seed), allowed, hops);
        List<ChainView> views = chains.stream()
                .map(c -> new ChainView(
                        c.nodes().stream().map(id -> nameOf(graph, id)).toList(),
                        c.edgeLabels()))
                .toList();

        // 多跳答案:从一跳供应商里筛"CERTIFIED_BY ISO9001 且 LOCATED_IN 华南仓"的双达标者。
        // 注意:答案只在子图覆盖了这两类关系时才算得出——关系过滤太窄的子图,答案就是空,
        // 这不是缺陷,是"子图边界=可答范围"的直接展示。
        List<String> qualified = new ArrayList<>();
        String note;
        if (allowed.contains("SUPPLIES") && allowed.contains("CERTIFIED_BY") && allowed.contains("LOCATED_IN")) {
            for (KnowledgeGraph.Chain c : chains) {
                if (c.nodes().size() != 2) {
                    continue; // 只审一跳供应商(A组件 → 供应商)
                }
                String supplierId = c.nodes().get(1);
                boolean certified = graph.edgesTouching(supplierId, Set.of("CERTIFIED_BY")).stream()
                        .anyMatch(e -> e.targetId().equals(CERT_TARGET));
                boolean inSouth = graph.edgesTouching(supplierId, Set.of("LOCATED_IN")).stream()
                        .anyMatch(e -> e.targetId().equals(SOUTH_WAREHOUSE));
                if (certified && inSouth && !qualified.contains(nameOf(graph, supplierId))) {
                    qualified.add(nameOf(graph, supplierId));
                }
            }
            note = "多跳问句「供 A 组件的供应商中,ISO 认证过且仓库在华南的是谁」答案 = " + qualified;
        } else {
            note = "本次关系过滤不含 CERTIFIED_BY/LOCATED_IN,子图里没有认证与属地证据,"
                    + "多跳问句答不出——这就是「子图边界=可答范围」";
        }
        return new SubgraphResponse(seed, hops, relations,
                chains.size(), views, qualified, note);
    }

    /** curl 传的是规范化名称("A组件"),图谱里存的是带类型前缀的 id——一层薄映射 */
    private String entityId(String name) {
        return switch (name) {
            case "A组件" -> "COMP:A组件";
            case "ISO9001" -> "CON:ISO9001";
            default -> name.contains(":") ? name : "ORG:" + name;
        };
    }

    private String nameOf(KnowledgeGraph graph, String id) {
        KnowledgeGraph.Entity e = graph.entity(id);
        return e != null ? e.name() : id;
    }
}
```

```java
// test/test145/controller/SubgraphController.java —— 场景三 HTTP 面:GET + 参数,种子/跳数/关系词表全可调
package test.test145.controller;

import java.util.Arrays;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import test.test145.service.SubgraphExpandService;

@RestController
@RequestMapping("/test145")
public class SubgraphController {

    private final SubgraphExpandService subgraphExpandService;

    public SubgraphController(SubgraphExpandService subgraphExpandService) {
        this.subgraphExpandService = subgraphExpandService;
    }

    /** GET + 查询参数:子图扩展是读操作;curl 侧用 --data-urlencode 代劳中文编码 */
    @GetMapping("/subgraph/expand")
    public SubgraphExpandService.SubgraphResponse expand(
            @RequestParam String seed,
            @RequestParam int hops,
            @RequestParam String relations) {
        List<String> relationList = Arrays.asList(relations.split(","));
        return subgraphExpandService.expand(seed, hops, relationList);
    }
}
```

✅ **跑一下**（两条对照：一跳窄子图 vs 二跳全关系子图）：

```bash
# 1) 一跳+只带 SUPPLIES:看得见供应商,看不见认证与属地——多跳问句答不出
curl -s -G "http://localhost:$PORT/test145/subgraph/expand" --data-urlencode "seed=A组件" --data-urlencode "hops=1" --data-urlencode "relations=SUPPLIES"
# 2) 二跳+全关系:供应商的资质、仓库、实控人全部进子图,多跳问句当场算出答案
curl -s -G "http://localhost:$PORT/test145/subgraph/expand" --data-urlencode "seed=A组件" --data-urlencode "hops=2" --data-urlencode "relations=SUPPLIES,CERTIFIED_BY,LOCATED_IN,HOLDING"
```

预期输出（两行逐字对照，顺序对应两条 curl）：

```
{"seed":"A组件","hops":1,"relations":["SUPPLIES"],"chainCount":4,"chains":[{"nodes":["A组件","恒达精密"],"edgeLabels":["ORG:恒达精密 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","蓝天部件"],"edgeLabels":["ORG:蓝天部件 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","宏远五金"],"edgeLabels":["ORG:宏远五金 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","迅捷贸易"],"edgeLabels":["ORG:迅捷贸易 -SUPPLIES-> COMP:A组件"]}],"qualifiedSuppliers":[],"answerNote":"本次关系过滤不含 CERTIFIED_BY/LOCATED_IN,子图里没有认证与属地证据,多跳问句答不出——这就是「子图边界=可答范围」"}
{"seed":"A组件","hops":2,"relations":["SUPPLIES","CERTIFIED_BY","LOCATED_IN","HOLDING"],"chainCount":12,"chains":[{"nodes":["A组件","恒达精密"],"edgeLabels":["ORG:恒达精密 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","蓝天部件"],"edgeLabels":["ORG:蓝天部件 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","宏远五金"],"edgeLabels":["ORG:宏远五金 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","迅捷贸易"],"edgeLabels":["ORG:迅捷贸易 -SUPPLIES-> COMP:A组件"]},{"nodes":["A组件","迅捷贸易","ISO9001质量体系"],"edgeLabels":["ORG:迅捷贸易 -SUPPLIES-> COMP:A组件","ORG:迅捷贸易 -CERTIFIED_BY-> CON:ISO9001"]},{"nodes":["A组件","迅捷贸易","华南仓储"],"edgeLabels":["ORG:迅捷贸易 -SUPPLIES-> COMP:A组件","ORG:迅捷贸易 -LOCATED_IN-> CON:华南仓"]},{"nodes":["A组件","宏远五金","华南仓储"],"edgeLabels":["ORG:宏远五金 -SUPPLIES-> COMP:A组件","ORG:宏远五金 -LOCATED_IN-> CON:华南仓"]},{"nodes":["A组件","蓝天部件","ISO9001质量体系"],"edgeLabels":["ORG:蓝天部件 -SUPPLIES-> COMP:A组件","ORG:蓝天部件 -CERTIFIED_BY-> CON:ISO9001"]},{"nodes":["A组件","蓝天部件","华东仓储"],"edgeLabels":["ORG:蓝天部件 -SUPPLIES-> COMP:A组件","ORG:蓝天部件 -LOCATED_IN-> CON:华东仓"]},{"nodes":["A组件","恒达精密","ISO9001质量体系"],"edgeLabels":["ORG:恒达精密 -SUPPLIES-> COMP:A组件","ORG:恒达精密 -CERTIFIED_BY-> CON:ISO9001"]},{"nodes":["A组件","恒达精密","华南仓储"],"edgeLabels":["ORG:恒达精密 -SUPPLIES-> COMP:A组件","ORG:恒达精密 -LOCATED_IN-> CON:华南仓"]},{"nodes":["A组件","恒达精密","张家兴"],"edgeLabels":["ORG:恒达精密 -SUPPLIES-> COMP:A组件","P:张家兴 -HOLDING-> ORG:恒达精密"]}],"qualifiedSuppliers":["恒达精密","迅捷贸易"],"answerNote":"多跳问句「供 A 组件的供应商中,ISO 认证过且仓库在华南的是谁」答案 = [恒达精密, 迅捷贸易]"}
```

**怎么读这两条输出**：第一条 chainCount=4——一跳只看见 4 家供应商本体，`qualifiedSuppliers` 为空，answerNote 直说"子图里没有认证与属地证据"；第二条 chainCount=12——二跳把每家供应商的认证（ISO9001）、仓库（华南/华东）、实控人（张家兴）全部扩进来，多跳问句"ISO 认证且仓库在华南"当场算出答案 `[恒达精密, 迅捷贸易]`（宏远五金在华南但没认证，蓝天部件有认证但在华东——单条件各有达标者，双条件只剩两家）。这就是 §1 说的"多跳溢价"的最小可复现形态：同样的语料，一跳子图答不出、二跳子图脱口而出。失败排查：hops 传 4 直接 500——那是 MAX_HOPS=3 的成本闸在拒绝，不是 bug；链的顺序与本文不同 → 种子数据或遍历序被改过（LinkedHashMap 插入序决定输出序），恢复原文件重跑。

**场景四：反欺诈·团伙发现——确定性社区检测 + 摘要桩（§5 的机制核心）**

业务现场：风控要回答"这批账户里有没有有组织的资金闭环"。逐账户看全是正常交易，团伙性藏在账户之间的关系里。生产用 Leiden 算法（§5），demo 用**简化标签传播**把传播纪律摆清楚：只统计转账次数 ≥2 的边（单笔过路钱是噪音，N1 只给 F1 转过一笔，不许被吸进团伙）；最高票且字典序破平；某轮零改标即收敛，轮次上限 6 是震荡保险丝。本场景拧的唯一旋钮是**传播的边权线与团伙判据**（成员 ≥3 且内部边 ≥ 成员数——互转成环才像团伙，链状不算）。摘要环节是模型行为，桩只回词表触发的固定文本，真实摘要质量**以实际运行为准**。

服务与 HTTP 面全文：

```java
// test/test145/service/FraudCommunityService.java —— 场景四:反欺诈·团伙发现(社区检测 + 摘要生成)
// 确定性部分:简化标签传播(LPA)——每轮每点统计邻居标签票数(只统计 count ≥ 2 的边),
//   最高票且按字典序破平;某轮零改标即收敛。真实生产用 Leiden 算法(§5),传播纪律同理:
//   权重线挡住"一笔过路钱"的弱连接——N1 只给 F1 转过 1 笔,不该被吸进团伙。
// 桩部分:社区摘要的语义是模型行为——摘要桩只回词表触发的固定文本,真实摘要质量以实际运行为准。
package test.test145.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;


@Service
public class FraudCommunityService {

    /** 传播边权线:转账次数 ≥2 的边才算"关系"——单笔过账是噪音,不计票 */
    private static final int MIN_EDGE_COUNT = 2;

    /** 团伙判据:成员 ≥3 且内部边数 ≥ 成员数(互转成环才像团伙,链状不算) */
    private static final int GANG_MIN_MEMBERS = 3;

    /** 收敛保险丝:真图上 LPA 可能震荡,轮次上限是必须的(与 §4 hops 闸同一思想) */
    private static final int MAX_ROUNDS = 6;

    /** 场景数据:转账边(自拟演示数据)——F1-F5 密集互转团伙、F6-F8 三角团伙、N1 一笔弱连接、N2 孤立 */
    private record FraudEdge(String from, String to, int count) {
    }

    private static final List<FraudEdge> EDGES = List.of(
            new FraudEdge("F1", "F2", 3), new FraudEdge("F2", "F3", 3), new FraudEdge("F3", "F1", 3),
            new FraudEdge("F3", "F4", 2), new FraudEdge("F4", "F5", 2), new FraudEdge("F5", "F1", 2),
            new FraudEdge("F6", "F7", 4), new FraudEdge("F7", "F8", 4), new FraudEdge("F8", "F6", 4),
            new FraudEdge("N1", "F1", 1));

    private static final List<String> ACCOUNTS = List.of(
            "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "N1", "N2");

    /** 一个社区:标签点 + 成员 + 内部边数 + 团伙嫌疑判定 */
    public record Community(String label, List<String> members, int internalEdges, boolean suspect) {
    }

    /** 社区摘要:桩固定文本——语义质量以实际运行为准 */
    public record CommunitySummary(String label, String summary) {
    }

    public record DetectResponse(
            int roundsRun, boolean converged, int weakLinksIgnored,
            List<Community> communities, List<CommunitySummary> summaries) {
    }

    private final ChatClient summaryChatClient;

    public FraudCommunityService(ChatClient summaryChatClient) {
        // 按名注入:与场景一的 extractionChatClient 同型不同例
        this.summaryChatClient = summaryChatClient;
    }

    public DetectResponse detect() {
        // ① 标签传播:标签初始 = 自己的账号 id;同步更新(整轮用轮初快照),零改标轮即收敛
        Map<String, String> labels = new LinkedHashMap<>();
        ACCOUNTS.forEach(a -> labels.put(a, a));
        boolean converged = false;
        int roundsRun = 0;
        for (int round = 1; round <= MAX_ROUNDS; round++) {
            roundsRun = round;
            Map<String, String> snapshot = new LinkedHashMap<>(labels);
            int changes = 0;
            for (String node : ACCOUNTS) {
                Map<String, Integer> votes = new TreeMap<>(); // TreeMap:票数同票时取字典序最小标签,破平确定
                for (FraudEdge e : EDGES) {
                    if (e.count() < MIN_EDGE_COUNT) {
                        continue; // 权重线以下不算关系
                    }
                    String neighbor = e.from().equals(node) ? e.to()
                            : e.to().equals(node) ? e.from() : null;
                    if (neighbor == null) {
                        continue;
                    }
                    votes.merge(snapshot.get(neighbor), 1, Integer::sum);
                }
                if (votes.isEmpty()) {
                    continue; // 弱连接或孤立点:没有达标票,保持自己的标签(不被单笔过路钱拖进团伙)
                }
                Map.Entry<String, Integer> best = votes.entrySet().stream()
                        .sorted((a, b) -> !a.getValue().equals(b.getValue())
                                ? b.getValue() - a.getValue()
                                : a.getKey().compareTo(b.getKey()))
                        .findFirst().get();
                if (!best.getKey().equals(snapshot.get(node))) {
                    labels.put(node, best.getKey());
                    changes++;
                }
            }
            if (changes == 0) {
                converged = true;
                break;
            }
        }

        // ② 社区归纳 + 内部边数 + 团伙判据
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        for (String node : ACCOUNTS) {
            grouped.computeIfAbsent(labels.get(node), k -> new ArrayList<>()).add(node);
        }
        List<Community> communities = new ArrayList<>();
        for (Map.Entry<String, List<String>> g : grouped.entrySet()) {
            List<String> members = g.getValue();
            int internal = (int) EDGES.stream()
                    .filter(e -> e.count() >= MIN_EDGE_COUNT)
                    .filter(e -> members.contains(e.from()) && members.contains(e.to()))
                    .count();
            communities.add(new Community(g.getKey(), members, internal,
                    members.size() >= GANG_MIN_MEMBERS && internal >= members.size()));
        }

        // ③ 摘要生成:只给团伙嫌疑社区写摘要(桩)——留全量摘要给真实链路,demo 只验证"接得上"
        List<CommunitySummary> summaries = new ArrayList<>();
        for (Community c : communities) {
            if (!c.suspect()) {
                continue;
            }
            String prompt = "请为该交易社区写一段风险摘要。成员: " + String.join(",", c.members())
                    + ";内部转账边数: " + c.internalEdges();
            String summary = summaryChatClient.prompt().user(prompt).call().content();
            summaries.add(new CommunitySummary(c.label(), summary));
        }

        int weak = (int) EDGES.stream().filter(e -> e.count() < MIN_EDGE_COUNT).count();
        return new DetectResponse(roundsRun, converged, weak, communities, summaries);
    }
}
```

```java
// test/test145/controller/CommunityController.java —— 场景四 HTTP 面:无参触发一次团伙发现作业
package test.test145.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test145.service.FraudCommunityService;

@RestController
@RequestMapping("/test145")
public class CommunityController {

    private final FraudCommunityService fraudCommunityService;

    public CommunityController(FraudCommunityService fraudCommunityService) {
        this.fraudCommunityService = fraudCommunityService;
    }

    /** POST 无体:检测数据内置在服务里(种子数据固定),每次调用零状态可重放 */
    @PostMapping("/community/detect")
    public FraudCommunityService.DetectResponse detect() {
        return fraudCommunityService.detect();
    }
}
```

✅ **跑一下**：

```bash
# 场景四:十账户转账图跑标签传播,看社区怎么聚、弱连接怎么被挡、摘要桩怎么接
curl -s -X POST "http://localhost:$PORT/test145/community/detect"
```

预期输出（一行逐字对照）：

```
{"roundsRun":4,"converged":true,"weakLinksIgnored":1,"communities":[{"label":"F1","members":["F1","F2","F3","F4","F5"],"internalEdges":6,"suspect":true},{"label":"F6","members":["F6","F7","F8"],"internalEdges":3,"suspect":true},{"label":"N1","members":["N1"],"internalEdges":0,"suspect":false},{"label":"N2","members":["N2"],"internalEdges":0,"suspect":false}],"summaries":[{"label":"F1","summary":"摘要(桩固定文本):该社区 5 个账户形成资金闭环,多笔对倒转账集中在 3 天内,特征与自资金池团伙一致。"},{"label":"F6","summary":"摘要(桩固定文本):该社区 3 个账户两两互转,笔数少但单笔金额高,疑似过桥提现团伙。"}]}
```

**怎么读这条输出**：roundsRun=4、converged=true——第 1-3 轮标签还在走（甲团内部 F1/F4/F5/F6 各有一次改标），第 4 轮零改标收敛；两个团伙社区判 suspect=true（甲团 5 成员 6 条内部边、乙团 3 成员 3 条内部边，都过"互转成环"判据），N1/N2 各自成单点社区（weakLinksIgnored=1：N1→F1 那笔 count=1 的转账被权重线挡在传播外——它不该把正常账户拖进团伙）；`summaries` 只给团伙社区生成，文本是桩的词表触发产物，概括水准以实际运行为准。失败排查：社区边界与本节不同 → 边权线或破平规则被改过（两者都写死在服务常量里），恢复原文件重跑。

**场景五：合规语料更新·图谱增量一致性——先删边、再合并、后删点（§6 的可运行版）**

业务现场：DOC-A 出了新版本（张三转让退场、李四接盘），图谱必须跟着变，且不能把别的文档贡献的边误删。本场景拧的唯一旋钮是**删除次序**：先按 sourceDoc 反查删边（只动 DOC-A 的，DOC-B 的边精确保留）→ 再 MERGE 新版边（同三元组键覆盖，李四自然并入）→ 最后清理孤儿（张三失去全部边后自己暴露）。次序反了会怎样：先删点，它名下的边还挂着——悬挂边就是脏图。endpoint 每次请求内完整走一遍 v1→v2 故事线，零共享状态。

服务与 HTTP 面全文：

```java
// test/test145/service/IncrementalUpdateService.java —— 场景五:合规语料更新·图谱增量一致性(§6)
// 故事线(每次请求内完整走一遍,零共享状态):
//   基线:DOC-B 已贡献 1 条边(蓝海科技-LOCATED_IN->深圳)
//   v1:DOC-A 抽取合并 3 条边(张三持股/任职恒信控股、恒信控股持股蓝海科技)
//   DOC-A 出 v2(张三转让退场、李四接盘):
//     第一步 removeEdgesBySourceDoc("DOC-A")——按溯源反查,只删 DOC-A 贡献的 3 条,DOC-B 的边毫发无损;
//     第二步 MERGE v2 的 3 条边——同三元组覆盖(HOLDING 比例更新走同一条),李四是新实体自然并入;
//     第三步 removeOrphanEntities——张三失去全部边后成为孤儿,清理;李四有条边挂着,安然无恙。
// 为什么必须"先删边后删点":点删除时它名下的边还挂着 → 悬挂边(脏图);
//   先删边,证据没了的点自己暴露成孤儿——次序错了不是效率问题,是一致性问题。
// 幂等复检:v2 再 MERGE 一遍,边数不变——抽取管线 at-least-once,重放不翻倍(§3.2 纪律 3)。
package test.test145.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;

import test.test145.graph.ExtractionResult;
import test.test145.graph.KnowledgeGraph;
import test.test145.seed.DemoGraphs;

@Service
public class IncrementalUpdateService {

    public record MergeTrace(String action, List<String> edges) {
    }

    public record UpdateResponse(
            List<String> baselineEdges,
            MergeTrace ingestV1,
            List<String> deletedByDocId,
            MergeTrace remergeV2,
            int edgeCountAfterReplay,
            List<String> orphansRemoved,
            List<String> finalEdges) {
    }

    public UpdateResponse runUpdate() {
        // 基线:DOC-B 的边先在库里——它的去留是"溯源删除是否精准"的试金石
        KnowledgeGraph graph = new KnowledgeGraph();
        graph.merge(new KnowledgeGraph.Entity("ORG:蓝海科技", "蓝海科技", "Organization"));
        graph.merge(new KnowledgeGraph.Entity("CON:深圳", "深圳", "Concept"));
        graph.merge(new KnowledgeGraph.Edge("ORG:蓝海科技", "LOCATED_IN", "CON:深圳", "DOC-B", null, 0.9));
        List<String> baseline = edgeLabels(graph);

        // v1 合并:DOC-A 的三边入库(DOC-A 版本抽取,sharePct 随抽取契约带入)
        mergeExtraction(graph, DemoGraphs.docAv1(), "DOC-A");
        MergeTrace ingestV1 = new MergeTrace("DOC-A v1 合并后", edgeLabels(graph));

        // 第一步:按 sourceDoc 反查删边——只动 DOC-A 贡献的,DOC-B 的边精确保留
        List<String> deleted = graph.removeEdgesBySourceDoc("DOC-A").stream()
                .map(KnowledgeGraph.Edge::label).toList();

        // 第二步:MERGE v2——同三元组键覆盖,重放也不翻倍(幂等)
        mergeExtraction(graph, DemoGraphs.docAv2(), "DOC-A");
        MergeTrace remergeV2 = new MergeTrace("DOC-A v2 重合并后", edgeLabels(graph));

        // 幂等复检:v2 原样再放一遍(at-least-once 的重放),边数必须原地踏步
        mergeExtraction(graph, DemoGraphs.docAv2(), "DOC-A");
        int edgeCountAfterReplay = graph.edgeCount();

        // 第三步:清理孤儿——张三的全部边都被 v2 删除/覆盖后,它自然暴露为无证据的点
        List<String> orphans = graph.removeOrphanEntities();

        return new UpdateResponse(baseline, ingestV1, deleted, remergeV2,
                edgeCountAfterReplay, orphans, edgeLabels(graph));
    }

    /** 抽取契约 → 图:实体建点、关系建边(置信度全过线的 v1/v2 数据,demo 不再分流) */
    private void mergeExtraction(KnowledgeGraph graph, ExtractionResult ex, String docId) {
        for (ExtractionResult.ExtractedEntity e : ex.entities()) {
            graph.merge(new KnowledgeGraph.Entity(typePrefix(e.type()) + ":" + e.name(), e.name(), e.type()));
        }
        for (ExtractionResult.ExtractedRelation r : ex.relations()) {
            graph.merge(new KnowledgeGraph.Edge(
                    typePrefix(entityType(ex, r.source())) + ":" + r.source(), r.relation(),
                    typePrefix(entityType(ex, r.target())) + ":" + r.target(),
                    docId, r.sharePct(), r.confidence()));
        }
    }

    /** 关系端点的类型按同一批抽取的实体表回查——和场景一同一个"别把人建成组织"的坑 */
    private String entityType(ExtractionResult ex, String name) {
        return ex.entities().stream()
                .filter(e -> e.name().equals(name))
                .map(ExtractionResult.ExtractedEntity::type)
                .findFirst().orElse("X");
    }

    private String typePrefix(String type) {
        return switch (type) {
            case "Person" -> "P";
            case "Organization" -> "ORG";
            case "Concept" -> "CON";
            case "Component" -> "COMP";
            default -> "X";
        };
    }

    private List<String> edgeLabels(KnowledgeGraph graph) {
        return graph.allEdges().stream().map(KnowledgeGraph.Edge::label).toList();
    }
}
```

```java
// test/test145/controller/GraphUpdateController.java —— 场景五 HTTP 面:无参触发一次"v1→v2"增量更新全程
package test.test145.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test145.service.IncrementalUpdateService;

@RestController
@RequestMapping("/test145")
public class GraphUpdateController {

    private final IncrementalUpdateService incrementalUpdateService;

    public GraphUpdateController(IncrementalUpdateService incrementalUpdateService) {
        this.incrementalUpdateService = incrementalUpdateService;
    }

    /** POST 无体:更新故事线内置(每次请求内完整走 v1→v2),重放输出逐字一致 */
    @PostMapping("/graph/update")
    public IncrementalUpdateService.UpdateResponse update() {
        return incrementalUpdateService.runUpdate();
    }
}
```

✅ **跑一下**：

```bash
# 场景五:DOC-A v1 入库 → v2 到达 → 溯源删边 → 重合并 → 幂等复检 → 孤儿清理,一次看全
curl -s -X POST "http://localhost:$PORT/test145/graph/update"
```

预期输出（一行逐字对照）：

```
{"baselineEdges":["ORG:蓝海科技 -LOCATED_IN-> CON:深圳"],"ingestV1":{"action":"DOC-A v1 合并后","edges":["ORG:蓝海科技 -LOCATED_IN-> CON:深圳","P:张三 -HOLDING-> ORG:恒信控股","P:张三 -DIRECTOR-> ORG:恒信控股","ORG:恒信控股 -HOLDING-> ORG:蓝海科技"]},"deletedByDocId":["P:张三 -HOLDING-> ORG:恒信控股","P:张三 -DIRECTOR-> ORG:恒信控股","ORG:恒信控股 -HOLDING-> ORG:蓝海科技"],"remergeV2":{"action":"DOC-A v2 重合并后","edges":["ORG:蓝海科技 -LOCATED_IN-> CON:深圳","P:李四 -HOLDING-> ORG:恒信控股","P:李四 -DIRECTOR-> ORG:恒信控股","ORG:恒信控股 -HOLDING-> ORG:蓝海科技"]},"edgeCountAfterReplay":4,"orphansRemoved":["P:张三"],"finalEdges":["ORG:蓝海科技 -LOCATED_IN-> CON:深圳","P:李四 -HOLDING-> ORG:恒信控股","P:李四 -DIRECTOR-> ORG:恒信控股","ORG:恒信控股 -HOLDING-> ORG:蓝海科技"]}
```

**怎么读这条输出**：`baselineEdges` 是 DOC-B 贡献的唯一一条边——它是"溯源删除是否精准"的试金石；`deletedByDocId` 只删了 DOC-A 的三条（DOC-B 的 LOCATED_IN 边全程毫发无损，出现在每个后续快照里）；`remergeV2` 里 P:张三 的两条边被 P:李四 替换、恒信控股→蓝海科技的 HOLDING 键相同只更新不重复；`edgeCountAfterReplay=4`——v2 原样重放一遍（抽取管线 at-least-once），边数原地踏步，MERGE 幂等兑现；`orphansRemoved=["P:张三"]`——失去全部边的实体在第三步清理，李四有条边挂着安然无恙。失败排查：`orphansRemoved` 为空或含李四 → 删除/合并次序被改动，恢复原文件重跑。

**场景六：知识平台·混合架构分工——同一平台三路轮班（§7 的路由器）**

业务现场：企业知识平台同一夜里有三种问题进门——"退货政策是什么"（事实型）、"蓝海科技的受益所有人是谁"（多跳型）、"这批交易数据的主要风险主题是什么"（全局型）。任何单一检索通道只能接住其中一类，这就是"图谱与向量库二选一"是反模式（§11 反模式 5）的现场版。本场景拧的唯一旋钮是**路由判据的次序**：全局型最先分流（它最贵、最不该被误进），多跳型次之，事实型兜底——demo 用词表规则保证确定性，真实语义路由以实际运行为准。

三路分工时序：

```mermaid
sequenceDiagram
    participant U as 知识平台用户
    participant RC as RouteController
    participant RS as HybridRouteService路由器
    alt 全局型(主题/共性)
        U->>RC: POST /test145/route 风险主题是什么
        RC->>RS: route(question)
        RS-->>RC: COMMUNITY 社区摘要路·预生成摘要
    else 多跳型(受益/持股/供应商)
        U->>RC: POST /test145/route 受益所有人是谁
        RC->>RS: route(question)
        RS->>RS: 图谱沿HOLDING入边反查≤2跳
        RS-->>RC: GRAPH 图谱路·受益链60%
    else 事实型(兜底)
        U->>RC: POST /test145/route 退货政策是什么
        RC->>RS: route(question)
        RS-->>RC: VECTOR 向量路·相似文档(分数为桩)
    end
    RC-->>U: 200 JSON(route+evidence+answer)
```

图怎么读：三条 alt 支路共享同一个入口与路由器——分工不在"三个系统"，在"同一个路由器后面的三条路"；向量的分数与社区的摘要在 demo 里都是桩固定值，路由判定本身是词表规则的确定性逻辑。

服务与 HTTP 面全文：

```java
// test/test145/service/HybridRouteService.java —— 场景六:知识平台·混合架构分工(§7 的路由器)
// 分工判据在路由规则里写死(demo 用词表规则保证确定性;真实语义路由以实际运行为准):
//   全局型("主题/共性") → 社区摘要路——预生成摘要,索引时付费(§4 成本表);
//   多跳型("受益/持股/供应商/关联/穿透") → 图谱路——沿关系走链,查询时付费;
//   其余事实型 → 向量路——语义相似找文档(分数是桩固定值,真实分数以实际运行为准)。
// 为什么"图谱与向量二选一"是反模式(§11 反模式 5):三路各自只答得动自己那类问题——
//   本场景三条 curl 就是同一平台在同一夜里轮班的三路分工现场。
package test.test145.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import test.test145.graph.KnowledgeGraph;
import test.test145.seed.DemoGraphs;

@Service
public class HybridRouteService {

    /** 路由词表(判定的唯一来源,规则透明可复现) */
    private static final Set<String> COMMUNITY_KEYWORDS = Set.of("主题", "共性", "综述", "总体来看");
    private static final Set<String> GRAPH_KEYWORDS = Set.of("受益", "持股", "供应商", "关联", "穿透", "上游");

    /** 向量路的迷你语料 + 固定分数桩:分数表写死——demo 只验证"路由接对了路",真实分数以实际运行为准 */
    private record ScoredDoc(String docId, String title, double score) {
    }

    private static final Map<String, List<ScoredDoc>> VECTOR_STUB = Map.of(
            "退货政策是什么", List.of(
                    new ScoredDoc("D1", "平台退货政策", 0.91),
                    new ScoredDoc("D2", "发票开具流程", 0.58),
                    new ScoredDoc("D3", "会员积分规则", 0.52)));

    /** 社区摘要路的固定摘要表(与场景四同一批自拟团伙数据);
     *  必须 LinkedHashMap:keySet() 顺序直接进 evidence 输出,Map.of 迭代序不稳定会跨启动漂移 */
    private static final Map<String, String> COMMUNITY_STUB = new LinkedHashMap<>(Map.of(
            "社区甲(F1-F5)", "摘要(桩固定文本):5 账户资金闭环对倒,特征与自资金池团伙一致。",
            "社区乙(F6-F8)", "摘要(桩固定文本):3 账户两两互转、单笔金额高,疑似过桥提现团伙。"));

    public record RouteRequest(String question) {
    }

    public record RouteResponse(
            String question, String route, String reason,
            List<String> evidence, String answer) {
    }

    public RouteResponse route(String question) {
        // 路由判定:全局型优先(它最贵、最不该被误进)→ 多跳型 → 兜底事实型
        if (COMMUNITY_KEYWORDS.stream().anyMatch(question::contains)) {
            List<String> evidence = new ArrayList<>(COMMUNITY_STUB.keySet());
            return new RouteResponse(question, "COMMUNITY(社区摘要路)",
                    "问的是主题/共性——全局型问题,检索预生成摘要而非全部文档", evidence,
                    "两批交易数据的主要风险主题:资金闭环团伙与过桥提现团伙(摘要为桩固定文本,以实际运行为准)");
        }
        if (GRAPH_KEYWORDS.stream().anyMatch(question::contains)) {
            // 图谱路:从问题里锚定种子实体(蓝海科技),沿 HOLDING 入边反查 ≤2 跳
            KnowledgeGraph graph = DemoGraphs.uboGraph();
            List<String> chains = graph.expand("ORG:蓝海科技", Set.of("HOLDING"), 2).stream()
                    .map(c -> String.join(" → ", nodeNames(graph, c.nodes())))
                    .toList();
            return new RouteResponse(question, "GRAPH(图谱路)",
                    "问的是多跳关系——沿持股关系链走两跳(60%×100%=60% 的算式在边上)",
                    chains,
                    "蓝海科技的受益所有人是张三,间接持股 60%(张三→恒信控股 60%、恒信控股→蓝海科技 100%)");
        }
        // 事实型兜底:向量路(分数为桩固定值)
        List<ScoredDoc> docs = VECTOR_STUB.getOrDefault(question, List.of());
        List<String> evidence = docs.stream()
                .map(d -> d.docId() + " " + d.title() + " score=" + d.score())
                .toList();
        return new RouteResponse(question, "VECTOR(向量路)",
                "问的是单点事实——语义相似检索文档,与关系链无关",
                evidence,
                docs.isEmpty() ? "(该问句不在 demo 词表,真实系统会检索语料库)"
                        : "7 天无理由退货,自签收起算(来自 D1,分数 0.91 为桩固定值)");
    }

    private List<String> nodeNames(KnowledgeGraph graph, List<String> ids) {
        return ids.stream()
                .map(id -> {
                    KnowledgeGraph.Entity e = graph.entity(id);
                    return e != null ? e.name() : id;
                })
                .toList();
    }
}
```

```java
// test/test145/controller/RouteController.java —— 场景六 HTTP 面:一条问题,看路由器把它分给哪路检索
package test.test145.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test145.service.HybridRouteService;

@RestController
@RequestMapping("/test145")
public class RouteController {

    private final HybridRouteService hybridRouteService;

    public RouteController(HybridRouteService hybridRouteService) {
        this.hybridRouteService = hybridRouteService;
    }

    /** POST + JSON 体:问题即路由输入;三条不同形态的问题对应三路分工 */
    @PostMapping("/route")
    public HybridRouteService.RouteResponse route(
            @RequestBody HybridRouteService.RouteRequest request) {
        return hybridRouteService.route(request.question());
    }
}
```

✅ **跑一下**（三条：事实型、多跳型、全局型各一条）：

```bash
# 1) 事实型:词表不含图谱/社区关键词,兜底进向量路
curl -s -X POST "http://localhost:$PORT/test145/route" -H 'Content-Type: application/json' -d '{"question":"退货政策是什么"}'
# 2) 多跳型:含"受益",进图谱路,沿 HOLDING 入边反查两跳
curl -s -X POST "http://localhost:$PORT/test145/route" -H 'Content-Type: application/json' -d '{"question":"蓝海科技的受益所有人是谁"}'
# 3) 全局型:含"主题",最先分流进社区摘要路
curl -s -X POST "http://localhost:$PORT/test145/route" -H 'Content-Type: application/json' -d '{"question":"这批交易数据的主要风险主题是什么"}'
```

预期输出（三行逐字对照，顺序对应三条 curl）：

```
{"question":"退货政策是什么","route":"VECTOR(向量路)","reason":"问的是单点事实——语义相似检索文档,与关系链无关","evidence":["D1 平台退货政策 score=0.91","D2 发票开具流程 score=0.58","D3 会员积分规则 score=0.52"],"answer":"7 天无理由退货,自签收起算(来自 D1,分数 0.91 为桩固定值)"}
{"question":"蓝海科技的受益所有人是谁","route":"GRAPH(图谱路)","reason":"问的是多跳关系——沿持股关系链走两跳(60%×100%=60% 的算式在边上)","evidence":["蓝海科技 → 恒信控股","蓝海科技 → 恒信控股 → 张三"],"answer":"蓝海科技的受益所有人是张三,间接持股 60%(张三→恒信控股 60%、恒信控股→蓝海科技 100%)"}
{"question":"这批交易数据的主要风险主题是什么","route":"COMMUNITY(社区摘要路)","reason":"问的是主题/共性——全局型问题,检索预生成摘要而非全部文档","evidence":["社区甲(F1-F5)","社区乙(F6-F8)"],"answer":"两批交易数据的主要风险主题:资金闭环团伙与过桥提现团伙(摘要为桩固定文本,以实际运行为准)"}
```

**怎么读这三条输出**：三条问句三种去向——"退货政策是什么"进 VECTOR 路（返回相似文档与固定分数桩），"蓝海科技的受益所有人是谁"进 GRAPH 路（`evidence` 是反查出来的两条链：蓝海科技 → 恒信控股 → 张三，答案给出 60%×100%=60% 的间接持股口径），"这批交易数据的主要风险主题是什么"进 COMMUNITY 路（`evidence` 是两份预生成摘要）。三个答案互相换不了通道：问受益链拿相似度分数没用，问退货政策走关系链也走不动——混合架构的分工不是偏好，是各路的能力边界（§4 成本表的运行时形态）。失败排查：三条全走同一路 → 路由词表被清空，恢复原文件重跑。

❓ **一问自查**：六个场景各自拧的"唯一的旋钮"是什么？（判据：场景一是**两条线的位置**——置信度 0.7 分流线让低置信关系不进图、受益认定 50% 线让"有边"不等于"有控制力"；场景二是**三层的裁决权边界**——别名层可自动合并、候选层只圈范围、仲裁层判不了就留队；场景三是**子图边界**——hops 与关系过滤既封顶成本也圈死可答范围，一跳子图答不出的题二跳子图脱口而出；场景四是**传播的边权线**——单笔弱连接不计票，团伙判据是"互转成环"不是"有转账"；场景五是**删除次序**——先删边再合并后删点，次序反了留悬挂边，MERGE 幂等键保重放不翻倍；场景六是**路由判据的次序**——最贵的全局型最先分流、事实型兜底。六个旋钮共同的工程前提：图谱纪律（遍历/传播/删除次序）是确定性逻辑真实可复现，LLM 位（抽取/摘要）全部桩化——机制验证交给桩，效果验证交给 §8 的质量评估表。）


## 10. 适用场景与不适用场景

### 适用场景

- 多跳/关系密集领域（供应链、合规依赖、工单因果链、组织-项目-权限）
- 已有结构化半结构化数据（表/工单/变更记录）可低成本建边
- 查询量能摊薄索引成本（高价值内部知识库）

### 不适用场景

- 纯 FAQ 语料——向量 RAG 覆盖，图谱纯增成本
- 高频变更且无 docId 锚点的语料（增量删除失效 → 每次近全量重建）
- 抽取预算无审批的探索期——先 1% 样本验证（§3.2）

## 11. 常见误区与反模式

1. **无本体直接抽取**——类型爆炸不可逆；schema-first 是第一纪律（§2）。
2. **实体消歧全自动**——"同名不同物/同物不同名"全自动合并错一例污染一片；置信度阈值 + 人工仲裁队列（§3.3）。
3. **只建图不评估**——多跳测试集先行，否则"上图谱了"≠"答得对了"（§8）。
4. **全局模式当默认**——社区摘要的预生成与重算成本被低估；先局部+混合（§4/§5）。
5. **图谱与向量库二选一**——生产答案几乎总是混合：向量找种子、图谱走关系（[教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §3] 混合检索的自然延伸，§7）。

## 12. 总结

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

## 变更史

- **2026-11-17 企业级应用场景补充**：新增 §9 企业级应用场景（15 行行业速查总表 + 6 个重点场景 test145 demo 工程〔包根 test.test145，Boot 单工程一次冷启 9 curl 全实跑零真实 LLM——场景一合规 KYC 受益所有人整链：抽取桩固定回包由 ExtractionResult record 经 Jackson 3 序列化产出（非手写 JSON）→ .entity() 解析回 record → DIRECTOR confidence=0.6 过不了 0.7 分流线不建边 → HOLDING 链 60%×100%=60% 过 50% 认定线；场景二消歧批次五提及四去向：别名命中×2（confidence 1.0）/仲裁桩按上下文把"苹果发布新款手机"判给 ORG:APPLE-TECH/上下文无特征词如实留队 QM-1（携双候选）/米高梅 NEW_ENTITY 宁重复不错并；场景三子图边界对照：hops=1+仅 SUPPLIES 答不出认证属地题（qualifiedSuppliers 空）vs hops=2+全关系 chainCount=12 当场算出 [恒达精密,迅捷贸易] 双达标；场景四标签传播 roundsRun=4 收敛、边权线 count≥2 挡住 N1 单笔弱连接（weakLinksIgnored=1）、团伙判据"成员≥3 且内部边≥成员数"、摘要桩词表触发；场景五增量一致性：DOC-B 的边全程幸存（溯源删除精准性）、v2 重放 edgeCount 仍 4（MERGE 幂等）、orphansRemoved=[P:张三]（先删边→再合并→后删点）；场景六三路分工：事实型→向量路分数桩/多跳型→图谱路反查两条链/全局型→社区摘要路，路由词表次序=全局型最先分流〕；零真实 LLM、零编造模型回复：抽取与摘要两个模型位全部桩化只覆写 ChatModel.call(Prompt) 唯一 abstract，图谱纪律（MERGE 幂等/溯源删边/限跳链枚举/标签传播/删除次序）纯 JVM 确定性实跑写原文；铁律 0 javap 补充实证：ChatModel 唯一 abstract=call(Prompt) + getOptions() default 返回空 ChatOptions（sources 实证）、ChatClient.builder(ChatModel)/Builder.build()/prompt()/system(String)/user(String)/call()、CallResponseSpec 六 entity() 重载、content()、Prompt(String)/getInstructions()、ChatResponse(List)/Generation(AssistantMessage)/AssistantMessage(String)、Message extends Content（spring-ai-commons）/Content.getText()、BeanOutputConverter 在 spring-ai-model 且内部用 tools.jackson（Jackson 3）、tools.jackson.databind.ObjectMapper 无参构造+writeValueAsString(Object)；pom+yaml+17 个 java 共 19 个源码块 + 1 目录树 + 2 时序图 + 6 bash 块 + 6 输出块（9 行 JSON）与 /tmp/test145 盘上文件、outs-run1 实跑记录程序化逐字节 diff 全 MATCH，两次冷启动（端口 61517/61528）9 条输出逐字节一致——首轮实测抓出 Map.of 迭代序漂移 bug（candidateIds 跨启动顺序翻转，12 夹同款沉淀第三次复踩）改 LinkedHashMap 修复后全 MATCH；结构自检 0 发现 + mermaid 本节 2 时序图 parse 全过；插入位置 = 原 §9 适用场景之前 → 新 §9，原 §9/§10/§11 顺移为 §10/§11/§12，篇内 4 处自引同步改（§9→§10×2、§10→§11×2），全库外部对本篇引用逐处清点全部为篇名级或 §2/§4/§增量更新（§8 及以前）零数值锚受累；篇尾补建变更史。）
