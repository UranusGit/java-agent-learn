# 高级 RAG 与 Agentic RAG
> **定位**：讲透基础 RAG 的天花板在哪里，以及如何突破——GraphRAG 用知识图谱做多跳推理、Agentic RAG 让 Agent 自主决策检索策略、混合检索多路召回 + 重排、自适应检索按 Query 复杂度动态选深度。读完这篇，你能把 RAG 从"塞文档"升级到"像专家一样查资料"。
>
> **读者画像**：已经掌握 [教程 00-Agent基础与核心/05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md) 的 ETL + 向量检索 + QuestionAnswerAdvisor，需要解决"检索不准""多跳问题答不出""简单问题太重"等进阶问题的资深开发者。
>
> **前置阅读**：[教程 00-Agent基础与核心/05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md)、[教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor]（Spring AI 已有的模块化 RAG 机制层——本篇讲的是它之上的策略层）、[00-上下文工程](00-上下文工程.md)。


## 1. 基础 RAG 的天花板

[05 章](../00-Agent基础与核心/05-RAG检索增强生成.md)讲的 RAG 是一条直线：**Embedding → 向量搜索 → 拼 Prompt → LLM 回答**。这在简单 FAQ 场景下够用，但在真实企业场景中会遇到四类硬伤。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 基础RAG瓶颈["基础 RAG 的四大瓶颈"]
        P1["单跳检索<br/>只能回答一个问题"]
        P2["语义盲区<br/>专有名词 / 缩写检索不到"]
        P3["无重排<br/>Top-K 里最相关的未必排第一"]
        P4["一刀切<br/>简单问题和复杂问题用同一条管线"]
    end

    P1 --> S1["GraphRAG 多跳推理"]
    P2 --> S2["混合检索多路召回"]
    P3 --> S3["Reranker 重排"]
    P4 --> S4["Agentic RAG 自适应决策"]

    style 基础RAG瓶颈 fill:#ffcdd2
    style S1 fill:#c8e6c9
    style S2 fill:#c8e6c9
    style S3 fill:#c8e6c9
    style S4 fill:#c8e6c9
```

### 1.1 四类硬伤的具体表现

| 硬伤 | 示例问题 | 为什么基础 RAG 答不出 |
|------|---------|---------------------|
| **多跳推理** | "张三的导师毕业的大学在哪座城市？" | 需要查"张三的导师是谁"→"此人毕业于哪所大学"→"大学所在城市"，三次检索 |
| **专有名词** | "K8s 的 PV 怎么配？" | 文档里写的是"PersistentVolume"，Embedding 可能检索不到 |
| **排序不准** | 文档 A 比 B 更相关，但 B 的向量距离更近 | Embedding 模型本身的能力上限 |
| **过度工程** | "你好"也走完整 RAG 管线 | 简单寒暄应该直接回复，浪费 Token 和延迟 |


## 2. GraphRAG：知识图谱驱动的多跳推理

### 2.1 为什么需要 GraphRAG

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 问题链["多跳问题：张三的导师毕业的大学在哪座城市？"]
        H1["跳 1：张三的导师是谁？<br/>→ 李教授"]
        H2["跳 2：李教授毕业于哪所大学？<br/>→ 清华大学"]
        H3["跳 3：清华大学在哪座城市？<br/>→ 北京"]
    end

    H1 --> H2 --> H3

    Note["基础 RAG 只做一次检索<br/>无法跳转推理<br/>GraphRAG 在图上多跳遍历"]

    style 问题链 fill:#fff9c4
```

向量检索是"平面"的——它找语义相近的文档，但**不知道实体之间的关系**。GraphRAG 在向量库之上加一层**知识图谱**，显式建模"人—毕业院校—所在城市"这种关系链。

### 2.2 GraphRAG 架构

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 数据摄入["数据摄入（离线）"]
        D1["原始文档"] --> D2["实体抽取<br/>NER + 关系抽取"]
        D2 --> D3["构建知识图谱<br/>节点 = 实体，边 = 关系"]
        D3 --> D4["实体 / 关系向量化"]
        D4 --> D5["存入图数据库<br/>+ 向量索引"]
    end

    subgraph 多跳推理["多跳检索（在线）"]
        Q1["用户 Query"] --> Q2["实体链接<br/>识别 Query 中的实体"]
        Q2 --> Q3["图遍历<br/>按关系链多跳跳转"]
        Q3 --> Q4["收集路径上的<br/>实体描述 + 关系描述"]
        Q4 --> Q5["同时做向量检索<br/>补充相关文档"]
    end

    D5 -.-> Q3
    D5 -.-> Q5
    Q5 --> Q6["融合图上下文 + 向量文档<br/>→ 增强 Prompt"]
    Q6 --> Q7["LLM 生成答案"]

    style 数据摄入 fill:#e3f2fd
    style 多跳推理 fill:#fff9c4
```

### 2.3 知识图谱的构建

```java
@Service
public class KnowledgeGraphBuilder {

    private final ChatClient extractor;
    private final GraphRepository graph;

    /**
     * 从文档抽取实体和关系，构建知识图谱
     */
    public void buildFromDocument(Document doc) {
        String text = doc.getText();

        // 用 LLM 抽取三元组（头实体, 关系, 尾实体）
        String schema = """
            抽取以下内容中的实体和关系，输出 JSON 数组：
            [{"head": "张三", "relation": "导师是", "tail": "李教授"},
             {"head": "李教授", "relation": "毕业于", "tail": "清华大学"}]
            """;

        String json = extractor.prompt()
            .system(schema)
            .user(text)
            .call()
            .content();

        List<Triple> triples = parseTriples(json);

        // 写入图数据库（如 Neo4j）
        for (Triple t : triples) {
            graph.mergeNode(t.head());
            graph.mergeNode(t.tail());
            graph.mergeRelationship(t.head(), t.relation(), t.tail());
        }
    }
}
```

### 2.4 多跳检索实现

```java
@Service
public class GraphRagRetriever {

    private final GraphRepository graph;
    private final VectorStore vectorStore;
    private final ChatClient planner;

    public RetrievalResult retrieve(String query) {
        // 1. 实体链接：识别 Query 中的实体
        List<String> entities = planner.prompt()
            .system("从用户问题中提取关键实体，输出逗号分隔列表。")
            .user(query)
            .call()
            .content()
            .lines();

        // 2. 图遍历：从实体出发多跳查找关联节点（3 = 最大跳数，Java 无具名参数，按位置传实参）
        List<GraphNode> graphContext = new ArrayList<>();
        for (String entity : entities) {
            graphContext.addAll(graph.findRelated(entity, 3));
        }

        // 3. 向量检索：补充语义相关文档
        List<Document> vectorContext = vectorStore.similaritySearch(
            SearchRequest.builder().query(query).topK(5).build()
        );

        // 4. 融合两类上下文
        return new RetrievalResult(graphContext, vectorContext);
    }
}
```

**方法规格 · `SearchRequest.Builder`（本篇用到的方法）**（javap 实证：spring-ai-vector-store-2.0.0）——§2.4 与 §3.4 都用它构建向量检索请求；完整六方法表与默认值见 [00-上下文工程 §2.2]：

| 方法 | 参数类型 | 本篇用法 |
|------|---------|---------|
| `query(String)` | String | 用户 Query 或重写后的检索 Query |
| `topK(int)` | int | §2.4 取 5；§3.4 取 `candidateK`（finalTopK × 4，给 Reranker 留余量） |
| `build()` | — | 构建不可变请求；`similaritySearch` 返回 `List<Document>`，无命中为空列表 |

### 2.5 GraphRAG 适用边界

| 场景 | 是否推荐 GraphRAG | 原因 |
|------|-----------------|------|
| 多跳关系推理（组织架构、知识图谱问答） | ✅ 强烈推荐 | 图遍历天然适合 |
| 单跳 FAQ | ❌ 不推荐 | 基础 RAG 更简单高效 |
| 强结构化查询（如 SQL 类） | ⚠️ 可考虑 | 图谱 vs SQL 需权衡 |
| 实体关系稀疏的领域 | ❌ 不推荐 | 图谱构建成本高但收益低 |

> **成本提示**：构建知识图谱需要大量 LLM 调用做实体抽取，建议**离线批量处理**，并对抽取结果做人工抽检。


## 3. 混合检索：多路召回 + 重排

### 3.1 为什么单一向量检索不够

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 单路["❌ 单路向量检索的盲区"]
        S1["专有名词<br/>'PV / PVC / K8s'"]
        S2["精确匹配<br/>订单号 ORD-12345"]
        S3["结构化条件<br/>'2024 年 Q3 的报表'"]
    end

    subgraph 多路["✅ 混合检索多路并行"]
        M1["向量检索<br/>语义相似"]
        M2["关键词检索（BM25）<br/>精确匹配"]
        M3["结构化查询<br/>元数据过滤"]
    end

    S1 --> M2
    S2 --> M2
    S3 --> M3

    style 单路 fill:#ffcdd2
    style 多路 fill:#c8e6c9
```

### 3.2 混合检索架构

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    Q["用户 Query"]
    Q --> V["向量检索<br/>Top-K1"]
    Q --> K["BM25 关键词检索<br/>Top-K2"]
    Q --> S["结构化查询<br/>元数据 / SQL"]

    V --> F["融合层<br/>RRF / 加权融合"]
    K --> F
    S --> F

    F --> R["Reranker 重排<br/>Cross-Encoder 精排"]
    R --> TOP["最终 Top-N 文档"]
    TOP --> LLM["送入 LLM"]

    style V fill:#e3f2fd
    style K fill:#e8f5e9
    style S fill:#fff9c4
    style R fill:#ffe0b2
```

### 3.3 RRF 融合算法

**Reciprocal Rank Fusion（RRF）** 是最常用的多路融合算法——简单且无需调参：

```
score(d) = Σ 1 / (k + rank_i(d))
```

其中 `rank_i(d)` 是文档 `d` 在第 `i` 路检索中的排名，`k` 通常取 60。

```java
public class RRFEnsemble {

    private static final int K = 60;

    /**
     * @param rankedLists 多路检索结果，每路已按相关性排序
     * @return 融合后的全局排序
     */
    public List<Document> fuse(List<List<Document>> rankedLists, int topN) {
        Map<String, Double> scores = new HashMap<>();

        for (List<Document> ranked : rankedLists) {
            for (int rank = 0; rank < ranked.size(); rank++) {
                String id = ranked.get(rank).getId();
                scores.merge(id, 1.0 / (K + rank + 1), Double::sum);
            }
        }

        // 按融合分数取 Top-N
        return scores.entrySet().stream()
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
            .limit(topN)
            .map(e -> findById(rankedLists, e.getKey()))
            .toList();
    }
}
```

### 3.4 Reranker 重排

向量检索用的是 **Bi-Encoder**（Query 和 Doc 独立编码），速度快但精度有限。Reranker 用 **Cross-Encoder**（Query 和 Doc 拼接后联合编码），精度高但慢。

策略是：**先粗筛，后精排**。

```java
public class HybridRetriever {

    private final VectorStore vectorStore;
    private final KeywordIndex keywordIndex;
    private final RerankerModel reranker;  // Cross-Encoder
    private final RRFEnsemble ensemble;

    public List<Document> retrieve(String query, int finalTopK) {
        // 1. 多路召回（每路多召回一些，给 Reranker 留余量）
        int candidateK = finalTopK * 4;
        List<Document> vecHits = vectorStore.similaritySearch(
            SearchRequest.builder().query(query).topK(candidateK).build());
        List<Document> kwHits = keywordIndex.search(query, candidateK);

        // 2. RRF 融合
        List<Document> fused = ensemble.fuse(List.of(vecHits, kwHits), candidateK);

        // 3. Reranker 精排
        return reranker.rerank(query, fused, finalTopK);
    }
}
```

| 模型类型 | 速度 | 精度 | 适用阶段 |
|---------|------|------|---------|
| Bi-Encoder（向量） | 极快 | 中 | 召回（粗筛） |
| BM25（关键词） | 极快 | 中（精确匹配强） | 召回（粗筛） |
| Cross-Encoder（Reranker） | 慢 | 高 | 重排（精排） |

> **性能权衡**：Reranker 调用有延迟成本。建议在向量召回阶段拉大 topK（如 20），Reranker 精排后取 3-5 条送入 LLM。

### 3.5 多模态检索：别让表格和图表死在解析层

**多模态 RAG 是什么**：检索与生成的对象不再只是文本——企业知识库里真正的硬信息大量长在**非文本形态**里（财务报表的合并单元格表格、架构图的依赖箭头、扫描合同的印章条款、产品手册的参数曲线图）。纯文本管线（解析→抽文本→切块→嵌入）在这些文档上的丢失是结构性的：表格被拍平成碎片文本后行列关系消失，图表只剩一句 caption，扫描件 OCR 把版面语义搅成噪声。**丢在解析层的信息，检索层再高级也找不回来**——这是"基础 RAG 天花板"（§1）里最常被忽略的一根柱子。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph textpipe["纯文本管线（信息在哪一步死的）"]
        direction LR
        P1["PDF/扫描件"] --> P2["抽文本+OCR"]
        P2 -->|"表格拍平<br/>图表只剩 caption"| P3["文本切块"]
        P3 --> P4["嵌入入库"]
    end
    subgraph mm["多模态管线（信息全保留）"]
        direction LR
        M1["PDF/扫描件"] --> M2["版面解析<br/>文本+表格+图分别提取"]
        M2 -->|"表格→结构化文本<br/>图表→VLM 生成描述+原图存档"| M3["多路切块/嵌入"]
        M3 --> M4["入库（带原图引用）"]
    end
    style P2 fill:#ffcdd2
    style M2 fill:#c8e6c9
```

**三条工程路线**，按改造成本递增、保留度递增：

| 路线 | 做法 | 保住什么 | 成本 | 适用 |
|------|------|---------|------|------|
| **A 解析增强**（生产过渡主流） | 文本照常入库；表格用解析器转结构化文本（生产态解析器升级决策见 [项目 01-智能文档助手/07-文档多模态理解](../../项目/01-智能文档助手/07-文档多模态理解.md) ADR-07-04）；图表/复杂页用 VLM 生成描述文本一并入库，原图存对象存储留引用 | 表格结构、图表语义 | 低（现有向量库不动） | 绝大多数现有系统 |
| **B 统一嵌入空间** | CLIP/SigLIP 系图文同空间模型，文本查询直接搜图像库 | 视觉相似性 | 中（换嵌入模型+双库） | 素材图库为主的场景（产品图/示意图检索） |
| **C ColPali 视觉检索** | 文档页整体渲染成图，页面 patch 网格做 late interaction 检索 | 版面+表格+图表全量 | 高（multi-vector 存储+视觉 LLM 生成端） | 表格密集型文档、扫描件为主的档案库 |

#### 路线 A 的 Spring AI 落地（现有系统增量改造）

**入库侧**：对"富图形页"（表格/图表/扫描页）渲染成图，交给多模态模型生成结构化描述，把描述文本作为额外 Document 入库——检索层与向量库**零改动**，多出来的只是几条更高质量的"可检文本"：

```java
// demo/rag/multimodal/RichPageIndexer.java（模式讲解代码）
// Spring AI 2.0.0：图表描述生成——把"看不懂的图"变成"能检索的文本"
package demo.rag.multimodal;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.content.Media;
import org.springframework.ai.document.Document;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

import java.util.List;

public class RichPageIndexer {

    private final ChatClient visionClient;   // 绑定多模态模型的 ChatClient（如 gpt-4o）

    public RichPageIndexer(ChatClient visionClient) {
        this.visionClient = visionClient;
    }

    /** 富图形页 → 结构化描述文本（随后作为 Document 入库，metadata 带页码与原图 key） */
    public String describePage(byte[] pagePng, int pageNo) {
        // Media.builder() 是 2.0.0 实证的多模态附件构造路径（mimeType + data 双要素）；
        // ByteArrayResource 包字节数组避免落临时文件
        Media page = Media.builder()
                .mimeType(MimeTypeUtils.IMAGE_PNG)
                .data(new ByteArrayResource(pagePng))
                .build();

        // 描述 prompt 是本路线的第一调优点（见本节末"调优要点"）：
        // 结构化指令让描述可检索——"表格要带行列语义，图表要带轴与趋势结论"
        return visionClient.prompt()
                .user(u -> u.text("""
                        请为知识库检索生成这页文档的结构化描述，输出纯文本：
                        1. 页面类型（表格页/图表页/图文混排/扫描件）
                        2. 若有表格：逐行转写行列内容，保留合并单元格的归属关系
                        3. 若有图表：图表类型、坐标轴含义、关键数值点、一句话趋势结论
                        4. 任何印章/签名/批注的位置与内容
                        """).media(page))
                .call()
                .content();
    }
}
```

**生成侧**：检索命中带原图引用的 chunk 时，把原图作为 `Media` 附给多模态模型——文本给"检索锚点"，图给"完整证据"，模型看图答题而不是看描述猜题：

```java
// demo/rag/multimodal/AnswerWithEvidence.java（模式讲解代码，与上类同工程）
package demo.rag.multimodal;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

public class AnswerWithEvidence {

    private final ChatClient visionClient;
    private final ImageStore imageStore;   // 对象存储封装：按 metadata 里的 imageKey 取原图

    public AnswerWithEvidence(ChatClient visionClient, ImageStore imageStore) {
        this.visionClient = visionClient;
        this.imageStore = imageStore;
    }

    /** 命中 chunk 带原图引用时：描述文本 + 原图一起给模型 */
    public String answer(String question, String hitChunkText, String imageKey) {
        // ★ 实证过的 2.0.0 陷阱：UserMessage 没有"文本+Media"的公开构造器，
        //   只能走 builder()——直接 new UserMessage(text, media) 编译不过
        return visionClient.prompt()
                .user(u -> u.text("""
                        回答用户问题。第一段资料是检索命中的文字描述，
                        第二张图是该描述对应的原始页面——以图为准，描述仅作索引参考。
                        问题：%s
                        """.formatted(question))
                        .media(Media.builder()
                                .mimeType(MimeTypeUtils.IMAGE_PNG)
                                .data(new ByteArrayResource(imageStore.get(imageKey)))
                                .build()))
                .call()
                .content();
    }
}
```

#### 路线 C：ColPali 视觉检索的工程形态

**白话原理**：ColPali 把文档页整页渲染成图 → 切成 patch 网格（如 32×32）→ 每个 patch 出一个向量 → 查询的**每个词**向量与页面**所有** patch 向量算最大相似度求和（late interaction / MaxSim）——"问题里的每个词都要能在页面里找到看得见的对应物"，表格数字、坐标轴标签这些 OCR 最容易丢的东西天然在 patch 里。**Java 工程的正确姿势是能力外包**：ColPali 推理生态在 Python（colpali-engine + vLLM 服务化），Java 侧按 §6 完整架构里"检索服务独立部署"的同一逻辑，把 ColPali 做成独立检索服务（HTTP/MCP 接入，模式同 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理] 的工具服务化），不要在 JVM 里硬扛视觉模型推理。存储要点：每页数百到上千个 patch 向量，**必须选支持 multi-vector 的向量库**（Qdrant multivector / Vespa），普通单向量库存不了。

**2026 年现状速览**：模型代际上，家族已整体换强视觉骨干——ColQwen2/2.5 系转 Qwen2-VL/Qwen2.5-VL 骨干（中文与多语底子强，中文文档场景通常优先），SigLIP-2 系骨干活跃在 NVIDIA NeMoRetriever、ModernVBERT 等新成员上；选型按"目标语言 / 参数算力 / 许可"三样定，不锁死版本号（[Qdrant multi-vector 课程·ColPali Family](https://qdrant.tech/course/multi-vector-search/module-2/colpali-family)）。存储上，patch 向量的爆炸已有三件成熟缓解：**池化降 patch 数**（免训练，每页 1024→32）、**二值/标量量化**（存储省 32×）、**两段式检索**（池化粗召回 + MaxSim 精排，约 4× QPS，十亿页级已被 Vespa 验证）——实测数据来源 [Visual RAG Toolkit（arXiv 2602.12510）](https://arxiv.org/abs/2602.12510) 与 [Vespa: Scaling ColPali to billions](https://blog.vespa.ai/scaling-colpali-to-billions/)。**存储代价账、三手段实测与选型落点的完整工程展开，见 [教程 15-架构师进阶/06-索引与检索工程深度 §2](06-索引与检索工程深度.md)**。

#### 多模态检索的调优要点

多模态管线的调优维度比纯文本多三层（评估指标复用 §7 的三件套：召回率/忠实度/答案相关性，按"含图问题"单独分桶评估）：

1. **解析粒度**——整页一张图 vs 按版面区域切（表格单独渲染）。密集长文档整页渲染会稀释 patch 分辨率，表格页单独高清渲染是性价比最高的一刀
2. **描述 prompt 迭代**——路线 A 的生成质量上限就是描述 prompt 的质量；用真实查询集对描述 prompt 做 A/B（机制同 [教程 15-架构师进阶/15-数据飞轮与持续改进] 的线上评估闭环），失败 case 通常是"描述没写出查询会用的词"
3. **分辨率与成本**——视觉 token 随分辨率平方涨，检索入库（离线，可以贵）与生成附图（在线，逐问计费）要分开定分辨率：入库用高清保检索质量，生成端按需降采样
4. **阈值分桶**——图文 chunk 与纯文本 chunk 的相似度分布不同，混在一个阈值里会导致图文结果系统性靠后；按 chunk 类型分桶定阈值

**何时不用**：文档基本纯文本（解析增强是白做）；在线延迟预算 <1s（视觉描述生成与附图生成端都偏慢，只适合离线/近线）；预算上不了多模态模型（路线 A 生成侧与路线 C 生成端都依赖它）——此时老老实实把表格解析器（转 Markdown）做好，已是显著增量。


## 4. Agentic RAG：Agent 自主决策检索

### 4.1 从"被动检索"到"主动检索"

基础 RAG 是**被动**的——不管问什么，都走同一条检索管线。Agentic RAG 让 Agent **主动决策**：

- 要不要检索？（寒暄就别检索了）
- 检索几次？（一次不够就再来）
- 用什么工具检索？（向量库 / SQL / Web 搜索）
- 检索结果够不够？（不够就换个 Query 重试）

### 4.2 Agentic RAG 决策流程

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["用户 Query"] --> ANALYZE["Agent 分析 Query"]
    ANALYZE --> DECIDE{"需要检索吗？"}

    DECIDE -->|"不需要<br/>（寒暄 / 闲聊）"| DIRECT["直接回答"]
    DECIDE -->|"需要"| PLAN["规划检索策略<br/>选工具 + 选 Query"]

    PLAN --> RETRIEVE["执行检索<br/>向量 / 关键词 / 图谱 / SQL"]
    RETRIEVE --> EVALUATE{"结果充分吗？"}

    EVALUATE -->|"不充分"| REFLECT["反思：为什么不够？<br/>换 Query？换工具？"]
    REFLECT --> PLAN
    EVALUATE -->|"充分"| SYNTHESIZE["综合多个来源<br/>生成答案"]

    SYNTHESIZE --> VERIFY{"答案有依据吗？"}
    VERIFY -->|"有幻觉风险"| RETRIEVE
    VERIFY -->|"有据可循"| FINAL["输出最终答案"]

    style DECIDE fill:#fff9c4
    style EVALUATE fill:#fff9c4
    style VERIFY fill:#fff9c4
    style REFLECT fill:#c8e6c9
```

### 4.3 用 Spring AI 实现 Agentic RAG

把检索能力封装为工具，让 Agent 自主决定何时调用、调用几次。

```java
@Configuration
public class AgenticRagConfig {

    // 说明：@Tool 注解应标注在工具类内部的方法上（org.springframework.ai.tool.annotation.Tool），
    // 把工具对象交给 ChatClient 的 defaultTools(...) 后，由 ToolCallingAdvisor 自动扫描注册。
    @Bean
    public KnowledgeSearchTool knowledgeSearchTool(VectorStore vectorStore) {
        return new KnowledgeSearchTool(vectorStore);
    }

    @Bean
    public GraphSearchTool graphSearchTool(GraphRepository graph) {
        return new GraphSearchTool(graph);
    }

    @Bean
    public SqlQueryTool sqlQueryTool(JdbcTemplate jdbc) {
        return new SqlQueryTool(jdbc);
    }

    // Agent 通过 ReAct 循环自主选择工具
    @Bean
    public ChatClient agentChatClient(ChatClient.Builder builder,
                                      KnowledgeSearchTool knowledgeSearchTool,
                                      GraphSearchTool graphSearchTool,
                                      SqlQueryTool sqlQueryTool) {
        return builder
            .defaultSystem("""
                你是一个研究型 Agent。面对用户问题：
                1. 先分析需要哪些信息
                2. 选择合适的检索工具（可多次调用）
                3. 评估检索结果是否充分，不充分则调整策略重试
                4. 综合所有来源给出有依据的答案
                """)
            .defaultTools(knowledgeSearchTool, graphSearchTool, sqlQueryTool)
            .build();
    }
}
```

**注解规格 · `@Tool` / `@ToolParam` 全部属性**（javap 实证：spring-ai-model-2.0.0，`org.springframework.ai.tool.annotation.Tool` / `ToolParam`）——上面三个检索工具类的方法将标注这两个注解，属性一个不多一个不少：

| 注解属性 | 类型 | 默认值 | 含义 |
|---------|------|--------|------|
| `@Tool.name()` | String | `""`（缺省时取方法名） | 工具名，原样作为 `tools[].function.name` 发给 API——只允许字母数字下划线中划线，禁止点号 |
| `@Tool.description()` | String | `""` | 工具描述，LLM 靠它决定何时调用——Agentic RAG 中多工具并存时，描述质量直接决定路由准确率 |
| `@Tool.returnDirect()` | boolean | `false` | `true` 时该工具返回值直接作为最终回复，不再回传 LLM 二次加工 |
| `@Tool.resultConverter()` | `Class<? extends ToolCallResultConverter>` | 默认转换器 | 工具返回值到文本的转换器，自定义返回格式时替换 |
| `@ToolParam.required()` | boolean | `true` | `false` 时该参数从 JSON Schema 的 required 列表移除，LLM 可省略 |
| `@ToolParam.description()` | String | `""` | 参数描述，与工具描述同理喂给 LLM |

顺带印证上面注释里的说法：`defaultTools(Object...)` 真实存在（`ChatClient.Builder`，javap 实证），负责把 `@Tool` 对象扫描注册为 `ToolCallback`；真正驱动"多轮工具执行循环"的是 `ToolCallingAdvisor`（真实类，`org.springframework.ai.chat.client.advisor` 包，同时实现 `CallAdvisor` 与 `StreamAdvisor`）——两段机制合起来才是 Agentic RAG 的"自主调用检索工具"。

### 4.4 Agentic RAG 的反思机制

**学术范式命名对照**（面试被问"了解 Self-RAG/CRAG 吗"时的映射）：本节的反思循环在文献里有两个命名范式——**Self-RAG**（反思决定"要不要检索、检索结果够不够"，对应本节 `parseSufficient` 的充分性判定）、**CRAG**（对检索结果做置信度评估，低置信触发外部兜底如 web 搜索补捞，对应本节 `parseGap` 识别缺口后的重检索）。名字不同，工程实质都是这一节这套"检索→自评→补捞"循环——**你已经在做的工程有个学术名字**，两者差异在侧重点：Self-RAG 侧重用反思信号省掉不必要的检索（省钱），CRAG 侧重低置信时的兜底升级（保质量）；生产上按场景选侧重即可，不必二选一。

```java
@Service
public class AgenticRagService {

    private static final int MAX_ITERATIONS = 4;

    private final HybridRetriever hybridRetriever;   // 混合检索器（见 §3.4）
    private final ChatClient planner;                // 反思 / 重写 Query 的 LLM
    private final ChatClient synthesizer;            // 综合生成的 LLM

    // parseSufficient / parseGap 为用户自定义的 JSON 解析辅助方法，此处省略
    public String answer(String question) {
        List<String> gatheredContext = new ArrayList<>();
        String currentQuery = question;

        for (int i = 0; i < MAX_ITERATIONS; i++) {
            // 1. 检索
            List<Document> hits = hybridRetriever.retrieve(currentQuery, 5);
            gatheredContext.addAll(hits.stream().map(Document::getText).toList());

            // 2. Agent 自评：信息够不够？
            String evaluation = planner.prompt()
                .system("""
                    评估当前已收集的信息能否回答用户问题。
                    输出 JSON：{"sufficient": true/false, "gap": "缺少的信息描述"}
                    """)
                .user("问题：" + question + "\n已有信息：" + String.join("\n", gatheredContext))
                .call()
                .content();

            if (parseSufficient(evaluation)) {
                break;  // 信息够了，退出循环
            }

            // 3. 反思：生成新的检索 Query
            String gap = parseGap(evaluation);
            currentQuery = planner.prompt()
                .system("基于信息缺口，生成一个新的检索 Query 来补充缺失信息。")
                .user("缺口：" + gap)
                .call()
                .content();
        }

        // 4. 综合生成最终答案
        return synthesizer.prompt()
            .system("基于以下信息回答问题，标注每句的来源。信息不足时诚实说明。")
            .user("问题：" + question + "\n信息：" + String.join("\n---\n", gatheredContext))
            .call()
            .content();
    }
}
```

### 4.6 Deep Research：从"查询级反思"到"任务级编排"

§4.2-§4.4 的反思循环是**查询级**的——一次问答内部的检索-自评-补捞。它的再上一级形态是**任务级**：用户交给 Agent 的不是一个问题，而是一个**研究任务**（"调研 X 与 Y 的技术选型差异并给出建议"），Agent 自主拆解子问题、多轮并行检索、跨源交叉验证、最终产出**结构化研究报告**——这就是 2025-2026 年各家 Deep Research 产品（OpenAI/Google/Perplexity 等）的工程实质。

与查询级 Agentic RAG 的五个结构差异：

| 维度 | 查询级（§4.2-§4.4） | 任务级（Deep Research） |
|------|---------------------|------------------------|
| 输入单元 | 一个 Query | 一个任务目标（隐含 N 个子问题） |
| 检索组织 | 单线反思循环 | **子问题拆解 → 并行多线检索 → 证据池汇总** |
| 质量控制 | 单次充分性判定 | 跨源交叉验证（多源孤证降权） |
| 产出 | 直接回答 | **结构化报告**（结论 + 分节论证 + 引用 + 置信标注） |
| 预算 | 单次调用的几十 K token | **任务级预算闸**（轮次/token/时长三闸——机制同 [教程 22-前沿专题/06-超长任务与分布式工作流引擎 §3.3] 的取值启发式） |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    T["研究任务输入"] --> P["① 任务规划<br/>拆解子问题清单（LLM）"]
    P --> PAR["② 并行检索<br/>子问题 × 多源（向量/BM25/web）"]
    PAR --> EV["③ 证据评估<br/>相关性 + 跨源交叉验证<br/>孤证降权"]
    EV --> GAP{"证据池覆盖<br/>子问题清单？"}
    GAP -->|"有缺口"| P2["补捞：生成定向检索 Query"]
    P2 --> PAR
    GAP -->|"覆盖"| SYN["④ 综合报告<br/>结论+论证+引用+置信标注"]
    SYN --> GATE["⑤ 出口闸<br/>接地校验（§3.5 引用强制）<br/>+ 预算对账"]
    GATE --> OUT["交付"]
    style EV fill:#fff9c4
    style GATE fill:#c8e6c9
```

四个工程要点（把 Deep Research 从产品名词变成可实现的架构）：

1. **子问题清单是第一产物也是第一调优点**——拆解质量决定一切：拆粗了单子问题检索不准，拆细了预算爆炸。判据：子问题彼此正交（不互相包含）且合起来覆盖任务目标；用黄金任务集对拆解 prompt 做回归（机制同 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §7] 评估闭环）
2. **交叉验证降孤证权重**——单源得出的关键结论必须在报告里标注"孤证"或触发补捞；这是 Deep Research 与"多问几轮 RAG"在可信度上的本质差距
3. **报告的引用与置信是产出一部分**——每个关键结论带 citations（复用 [教程 11-企业级架构主干/16-输入输出护栏与内容审核 §5.3] 的引用强制）与置信标注（高/中/低 + 依据），出口闸不过不交付
4. **断点续跑是标配**——研究任务跑几分钟到几十分钟，必须落检查点（子问题清单/证据池/已耗预算），崩了从断点恢复——机制正本见 [教程 15-架构师进阶/14-长任务持久化与中断恢复]

**何时不用**：查询级 Agentic RAG（§4.2）已能满足的常规问答，上任务级编排是纯增成本（预算差一个数量级）；判据看输入形态——"一个问题"走查询级，"一个课题"才走任务级。研究策略（拆解模板、评估 prompt、报告骨架）稳定后可沉淀为技能包（[教程 22-前沿专题/12-Agent-Skills能力包架构]），跨任务复用。



不同问题需要不同的检索深度。**一刀切**要么浪费成本，要么检索不足。

### 5.1 Query 复杂度分级

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 复杂度分级["Query 复杂度四级分类"]
        L1["L1：闲聊<br/>'你好' / '谢谢'<br/>→ 不检索"]
        L2["L2：单跳事实<br/>'退款政策是什么？'<br/>→ 单次向量检索"]
        L3["L3：多跳推理<br/>'张三导师毕业的大学在哪？'<br/>→ GraphRAG 多跳"]
        L4["L4：综合分析<br/>'对比 A 和 B 产品的优劣'<br/>→ Agentic RAG 多轮"]
    end

    style L1 fill:#c8e6c9
    style L2 fill:#dcedc8
    style L3 fill:#fff9c4
    style L4 fill:#ffe0b2
```

### 5.2 路由器实现

```java
@Service
public class AdaptiveRouter {

    private final ChatClient classifier;
    private final BasicRagService basicRag;
    private final GraphRagService graphRag;
    private final AgenticRagService agenticRag;

    public String answer(String question) {
        // 1. 分类 Query 复杂度
        QueryComplexity level = classifyComplexity(question);

        // 2. 路由到对应管线
        return switch (level) {
            case CHITCHAT -> directAnswer(question);      // L1：跳过检索
            case SIMPLE -> basicRag.retrieveAndAnswer(question);   // L2：基础 RAG
            case MULTI_HOP -> graphRag.retrieveAndAnswer(question); // L3：GraphRAG
            case ANALYTICAL -> agenticRag.answer(question);        // L4：Agentic RAG
        };
    }

    private QueryComplexity classifyComplexity(String question) {
        String result = classifier.prompt()
            .system("""
                判断问题的复杂度，输出一个词：
                - CHITCHAT：寒暄闲聊
                - SIMPLE：单次检索可回答的事实问题
                - MULTI_HOP：需要多步推理或关系链
                - ANALYTICAL：需要综合多个来源的对比分析
                """)
            .user(question)
            .call()
            .content()
            .trim();
        return QueryComplexity.valueOf(result);
    }

    private enum QueryComplexity {
        CHITCHAT, SIMPLE, MULTI_HOP, ANALYTICAL
    }
}
```

**路由器自身的成本账**：`classifyComplexity` 让每个请求净增一次 LLM 调用——几百毫秒级延迟 + 一次分类的 token 费用，只有对"本来要走重管线"的流量才赚得回来。落地三判据：

- **降级路径**：分类调用失败、或输出不是合法枚举值（`valueOf` 对未知串直接抛 `IllegalArgumentException`）时，**默认走中档路由**（SIMPLE，基础 RAG）——宁多检索不漏检，漏检的代价（答错）远高于多检索一次的代价
- **成本排序**：简单规则（关键词命中/问题长度）先行处理明确流量，LLM 分类只兜底"规则判不定"的那部分
- **启用时机**：全量 LLM 分类只在规则明显失效（规则误分率观测值持续偏高）时才启用

### 5.3 路由的成本收益

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 路由价值["自适应路由的价值"]
        V1["80% 流量是简单问题<br/>走 L2 基础管线"]
        V2["15% 是多跳问题<br/>走 L3 GraphRAG"]
        V3["5% 是复杂分析<br/>走 L4 Agentic"]
    end

    V1 --> R1["成本/延迟显著下降<br/>（示意量级，以自家流量实测为准）"]
    V2 --> R2["准确率提升"]
    V3 --> R3["质量最优"]

    style 路由价值 fill:#e8f5e9
```

| 问题类型 | 占比 | 管线 | 单次成本 | 延迟 |
|---------|------|------|---------|------|
| 闲聊 | 10% | 直接回复 | ~$0 | <100ms |
| 单跳事实 | 70% | 基础 RAG | $ | ~1s |
| 多跳推理 | 15% | GraphRAG | $$ | ~3s |
| 综合分析 | 5% | Agentic RAG | $$$$ | ~10s |

> **加权平均成本**比"全部走 Agentic RAG"低一个数量级。


## 6. 完整架构：高级 RAG 管线

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    REQ["用户 Query"] --> ROUTER["自适应路由器"]
    ROUTER -->|"CHITCHAT"| CHAT["直接回复"]
    ROUTER -->|"SIMPLE"| BASIC["基础 RAG<br/>单次向量检索"]
    ROUTER -->|"MULTI_HOP"| GRAPH["GraphRAG<br/>图遍历 + 向量"]
    ROUTER -->|"ANALYTICAL"| AGENTIC["Agentic RAG<br/>多轮反思检索"]

    BASIC --> RERANK["Reranker 重排"]
    GRAPH --> RERANK
    AGENTIC --> RERANK

    RERANK --> CTX["上下文组装<br/>（教程 15-架构师进阶/00-上下文工程）"]
    CTX --> LLM["LLM 生成"]
    LLM --> OUT["答案 + 来源标注"]

    style ROUTER fill:#fff9c4
    style AGENTIC fill:#ffe0b2
    style RERANK fill:#c8e6c9
```


## 7. 评估与调优

### 7.1 RAG 评估三指标

| 指标 | 含义 | 评估方式 |
|------|------|---------|
| **检索召回率** | 相关文档是否被检索到 | 对比 ground truth 文档 |
| **上下文精度** | 检索结果中有多少是相关的 | 相关 / 检索总数 |
| **答案忠实度** | 答案是否基于检索内容 | LLM 判断 + 人工抽检 |

**三指标健康判据**（下表为行业常见起点，非硬性标准——以自家基线版本校准）：

| 指标 | 触发调优的判据 | 出处逻辑 |
|------|--------------|---------|
| 检索召回率 | 对比基线版本**回退 ≥5 个百分点** | 召回是后续一切环节的分子——召回掉了，重排与生成再好也无米下锅，必须先回查切块与索引 |
| 上下文精度 | **< 0.7** 通常意味着切块/检索有问题 | 低于 0.7 意味着送入上下文的内容近三分之一不相关——既稀释答案质量又白烧 token |
| 答案忠实度 | **< 0.85** 先查 Prompt 约束再查检索质量 | 忠实度低的主因是模型脱离检索内容自由发挥，先收紧"只依据上下文回答"的约束，成本远低于动检索管线 |

### 7.2 调优路径

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 调优顺序["RAG 调优的推荐顺序"]
        T1["1. 检索召回率<br/>（基础 RAG → 混合检索）"]
        T2["2. 排序精度<br/>（加 Reranker）"]
        T3["3. 多跳能力<br/>（加 GraphRAG）"]
        T4["4. 自适应<br/>（加路由器 + Agentic）"]
    end

    T1 --> T2 --> T3 --> T4

    Note["从前到后，复杂度递增<br/>先解决召回，再追求精度<br/>不要上来就堆 Agentic"]

    style 调优顺序 fill:#e8f5e9
```


## 8. 适用场景与不适用场景

### ✅ 适用场景

- 企业知识库复杂问答（需要多跳推理）
- 法律 / 医疗 / 金融领域（需要高准确率）
- 研究型 Agent（需要综合多来源）
- 多源数据融合（文档 + 数据库 + 图谱）

### ❌ 不适用场景

- 简单 FAQ（基础 RAG 足矣）
- 实时数据查询（用工具调用 API）
- 低延迟场景（Agentic RAG 延迟高）
- 数据量极小（直接 Prompt Stuffing）


## 9. 本章总结

| 概念 | 一句话 |
|------|--------|
| **基础 RAG 天花板** | 单跳检索、语义盲区、无重排、一刀切 |
| **GraphRAG** | 知识图谱 + 图遍历，解决多跳推理 |
| **混合检索** | 向量 + BM25 + 结构化查询，多路召回 |
| **Reranker** | Cross-Encoder 精排，先粗筛后精排 |
| **Agentic RAG** | Agent 自主决策检索策略，反思 + 多轮 |
| **自适应检索** | 按 Query 复杂度路由到不同管线 |
| **调优顺序** | 召回 → 排序 → 多跳 → 自适应 |

### 合上书自测

1. RRF 融合公式 `score(d) = Σ 1/(k + rank_i(d))` 中，`k=60` 起什么作用？把 k 调成 1，头部文档和尾部文档的分差会怎么变？
2. Bi-Encoder 与 Cross-Encoder 的分工边界是什么？为什么"先粗筛后精排"而不是全量 Cross-Encoder？
3. `@Tool` 的四个属性分别是什么？`returnDirect()` 设为 `true` 对 Agentic RAG 的反思循环意味着什么（提示：答案不再回 LLM，就没有"评估充分性"的机会了）？
4. Agentic RAG 的反思循环里，哪三个终止条件缺一不可？漏掉 `MAX_ITERATIONS` 会发生什么？
5. 调优路径为什么规定"召回 → 排序 → 多跳 → 自适应"的顺序？跳过前两步直接上 GraphRAG 会掩盖什么问题？

**下一篇**：[教程 15-架构师进阶/09-Agent工作流编排](09-Agent工作流编排.md) — DAG 工作流、条件分支与循环、状态机 vs 工作流选型。


> **前置回顾**：[教程 00-Agent基础与核心/05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md)讲了基础 RAG —— 本章是它的"进阶进化版"。
> **上下文协同**：高级 RAG 产出的上下文需要良好的拼接和压缩，详见 [00-上下文工程](00-上下文工程.md)。
> **评估体系**：RAG 的检索召回率和答案忠实度如何系统性评估，详见 [教程 15-架构师进阶/10-自我反思与Agent评估](10-自我反思与Agent评估.md)。
