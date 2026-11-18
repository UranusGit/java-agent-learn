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

先看离线摄入——文档怎么变成图谱：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    D1["原始文档"] --> D2["实体抽取<br/>NER + 关系抽取"]
    D2 --> D3["构建知识图谱<br/>节点 = 实体，边 = 关系"]
    D3 --> D4["实体 / 关系向量化"]
    D4 --> D5["存入图数据库<br/>+ 向量索引"]
```

再看在线多跳检索——Query 怎么沿关系链走：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q1["用户 Query"] --> Q2["实体链接<br/>识别 Query 中的实体"]
    Q2 --> Q3["图遍历<br/>按关系链多跳跳转"]
    Q3 --> Q4["收集路径上的<br/>实体描述 + 关系描述"]
    Q4 --> Q5["同时做向量检索<br/>补充相关文档"]
    Q5 --> Q6["融合图上下文 + 向量文档<br/>→ 增强 Prompt"]
    Q6 --> Q7["LLM 生成答案"]
```

两段合看：离线建图谱（第一段，重投入一次），在线"实体链接 → 图遍历多跳 → 向量补充"双路取材（第二段，图库与向量库在 Q3/Q5 两处汇合）——GraphRAG 的多跳推理能力全部来自"关系链"这条向量检索给不了的路。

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

单路检索的三类盲区，各自对应哪一路检索才能救：

| ❌ 单路向量检索的盲区 | ✅ 对应的检索路 |
|---------------------|---------------|
| 专有名词「PV / PVC / K8s」 | 关键词检索（BM25）——精确匹配 |
| 精确匹配：订单号 ORD-12345 | 关键词检索（BM25）——逐字符命中 |
| 结构化条件「2024 年 Q3 的报表」 | 结构化查询——元数据过滤 |

结论就是混合检索的并行三路：向量检索管语义相似、BM25 管精确与专有名词、结构化查询管元数据条件——**每一路负责向量检索看不见的一类问题**，三路结果再融合排序。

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

先看纯文本管线——信息在哪一步死的：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P1["PDF/扫描件"] --> P2["抽文本+OCR"]
    P2 -->|"表格拍平<br/>图表只剩 caption"| P3["文本切块"]
    P3 --> P4["嵌入入库"]
    style P2 fill:#ffcdd2
```

再看多模态管线——版面解析把信息全保留：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    M1["PDF/扫描件"] --> M2["版面解析<br/>文本+表格+图分别提取"]
    M2 -->|"表格→结构化文本<br/>图表→VLM 生成描述+原图存档"| M3["多路切块/嵌入"]
    M3 --> M4["入库（带原图引用）"]
    style M2 fill:#c8e6c9
```

两图对照：信息死亡发生在解析层（红色那步）——表格被拍平成乱码行、图表只剩一句 caption；多模态管线用版面解析分路提取，表格进结构化文本、图表走 VLM 描述加原图存档——"别让表格和图表死在解析层"就是本节标题的全部含义。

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
// demo/rag/multimodal/AnswerWithEvidence.java（概念代码，与上类同工程）
// 概念标注：ImageStore 是示意用的对象存储封装（生产态换成你的 OSS/MinIO 客户端），
// 本块只演示"文本 + 原图一起给模型"的组装形态，不单独编译——拿到真实工程里时把 ImageStore 换成实际存储客户端。
package demo.rag.multimodal;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

public class AnswerWithEvidence {

    /** 对象存储的最小契约（概念代码自带，保证本块自洽）；生产态换成你的 OSS/MinIO 客户端 */
    public interface ImageStore {
        byte[] get(String imageKey);
    }

    private final ChatClient visionClient;
    private final ImageStore imageStore;   // 对象存储：按 metadata 里的 imageKey 取原图字节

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

## 10. 企业级应用场景

> **本节做什么**：§1-§9 把天花板（§1）、GraphRAG（§2）、混合检索（§3）、Agentic RAG（§4）、自适应路由（§5）、完整架构（§6）与评估调优（§7）讲完之后，本节把它们装进真实企业的检索现场：每一类现场"什么查询在反复发生、单一检索方式为什么接不住、本篇哪个机制接住"，并用同一个 demo 工程把双路召回 RRF 融合、查询改写、检索-判断-再检索循环、自适应深度路由、检索质量台账各跑一遍。**与相邻篇的分工**：[教程 15-架构师进阶/05-GraphRAG工程化] 承接图谱构建与消歧的工程细节——本节场景三的多跳走"跳板文档"路线，零图谱；[教程 15-架构师进阶/06-索引与检索工程深度] 承接切块/索引/存储工程——本节语料直接入库，零索引工程；[教程 15-架构师进阶/07-重排序与Rerank工程] 承接精排——本节的融合止于 RRF，每路 top-4 给足粗筛余量就是给那一篇留的接口。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么查询在反复发生 | 卡点：为什么单一检索接不住 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 法务/律所·判例检索 | 律师一半查询带案号、条款号（"(2026)京01民终118号"），一半是口语改述（"竞业违约金太高怎么办"） | 纯向量对编号近乎失明（§3.1 语义盲区），纯关键词对换个说法的问句无能为力 | 双路召回 + RRF 融合，各兜一半 §3（场景一） |
| 医疗/互联网医院·指南问答 | 患者用口语问（"血糖高能不能吃西瓜"），指南库全是术语（"高血糖指数水果限量"） | 词面不匹配，相似度过不了置信线，检索到也不许进上下文 | 查询改写把口语翻成术语再检索 §4.1（场景二） |
| 企业 HR/行政·政策知识库 | "社保缴存基数按什么标准执行"类规则题，答案横跨规则页与城市上限表两篇文档 | 单跳检索只捞到"按城市标准执行"的引用页，没有城市数值，答案不完整 | 检索-判断-再检索的反思循环 §4.4（场景三） |
| 电商/金融·客服平台 | 80% 寒暄与单跳事实、5% 对比分析，流量结构极度偏斜 | 全部走同一条重管线：简单问白烧检索与 Token，复杂问深度不足 | 自适应深度路由，按复杂度分发 §5（场景四） |
| 客服平台运营团队 | 领导问"检索质量怎么样"，拿不出任何一问的命中明细 | 命中了什么、走了哪条路、深度几轮没有台账，§7.1 三指标无从计算 | 每问落一条检索台账，先有数据再有评估 §7.1（场景五） |
| 银行/保险·合规问答 | 合规问句必须"证据在清单里"才许答，低分文档宁缺毋滥 | 相似度即置信，无阈值 = 把 0.5 分的文档也塞给合规官 | 阈值即置信：不过线不进上下文 §4.4（场景二同机制） |
| IT 运维/DevOps·故障知识库 | "K8s 的 PV 怎么配"类缩写问句高频出现 | 缩写/专有名词是向量检索的语义盲区（§1 硬伤二） | 关键词路兜缩写与编号，向量路兜口语描述 §3.1 |
| 制造/售后·设备手册 | "6205 轴承温度升高怎么办"——型号 + 现象混合查询 | 型号是词表外 token，现象是语义描述，任何单路只看懂一半 | 双路各取所长 + 融合 §3（场景一同机制） |
| 汽车/4S·维修手册问答 | "对比 A/B 两套保养方案的差异与适用工况"类分析题 | 单跳检索捞不全两套方案的资料，答案以偏概全 | Agentic RAG 多轮反思检索 §4.2-§4.4（场景三同机制） |
| 教育/科研·文献助手 | "调研 X 与 Y 技术路线的优劣并给建议"——研究课题而非单个问题 | 一问一答的管线装不下任务级拆解与多源交叉验证 | 任务级 Deep Research 编排 §4.6 |
| 政务/12345·工单援引 | 同一诉求换着说法问（"公积金提取" vs "买房取钱"），援引必须可回溯 | 覆盖靠单路有盲区，回溯靠人脑记忆靠不住 | 双路召回保覆盖 + 台账保回溯 §3/§7（场景一/五同机制） |
| SaaS·多租户帮助中心 | "能不能导出报表"——免费版与付费版答案不同 | 检索面混入其他租户/版本的文档，答案张冠李戴 | 结构化条件（元数据过滤）先于相似度判定 §3.1 |
| 能源/电网·规程问答 | 规程问句延迟容忍高、准确性要求极高，反思路径可接受 | 反思循环没有预算闸，判定反复"不够"就是无闸烧钱 | MAX_ITERATIONS 轮次上限 §4.4（场景三同机制） |
| 房产/物业·公约问答 | 高峰期"物业费怎么交"类简单问占绝对多数 | 全量走检索管线，高峰成本与延迟全花在能背出来的答案上 | CHITCHAT/SIMPLE 档直答与单跳 §5.1（场景四同机制） |
| 全行业·检索平台团队 | 上线验收只有"能检索出结果"一条 | 没有分路原始分与融合分的记录，调优（§7.2）无从下手 | 每路 rawScore + rrfShare 全量落台账 §7（场景五） |

### 10.2 重点场景 × 基础 demo：照抄就能跑

五个落地形态共用同一个 demo 工程：**一个确定性嵌入桩 + 四域 SimpleVectorStore 真实检索 + 三个 LLM 位桩**。分工立场一句话说清：**检索链是真实的、可逐字复现的**——余弦相似度、排序、`>=` 阈值判据全部真实执行（SimpleVectorStore 的判据语义 sources 实证）；**LLM 判断环节是桩**——分类/改写/充分性判定回固定判定文本（只覆写 `call(Prompt)` 唯一 abstract 方法，javap 实证）。桩比真实模型"稳"，所以 demo 验证的是**机制怎么运转**；真实改写质量、真实分类准确率、真实语义分数，**以实际运行为准**——那是 §7 评估三指标要兜的事。语料 14 篇全部是自拟演示数据（法条表述/指南数值/上限金额均为教学虚构，非真实法规）。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test144`、启动类 `ApplicationTest144`、路由前缀 `/test144/**`、profile 名与配置文件名 `application-test144.yaml` 逐字一致；工程号本身可以换（本篇 = **test144**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 61067` 后，执行 `export PORT=61067`，下文 curl 统一用 `http://localhost:$PORT/...`（61067 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。五个场景的检索全部无状态，curl 顺序不敏感、重跑输出逐字一致（两次冷启动实测逐字节比对一致）；唯一有状态的是场景五的台账（重启清零，照文档顺序重打）。

骨架目录树（五个场景共用这一个工程）：

```text
test144/
├── pom.xml                                        # 下面给出全文:Boot 4.1 parent + Spring AI BOM + webflux + spring-ai-vector-store
└── src/main/
    ├── java/test/test144/
    │   ├── ApplicationTest144.java                # 启动类:挂 profile test144(下面给出全文)
    │   ├── stub/                                  # 桩包:确定性嵌入桩 + 三个 LLM 位桩(不携带业务逻辑)
    │   │   ├── TopicEmbeddingModel.java           # 确定性嵌入桩:四域词表 + 二元组兜底 + L2 归一化(下面给出全文)
    │   │   ├── StubConfig.java                    # 装配:嵌入桩 + 四域向量库 + 三个对话桩(下面给出全文)
    │   │   ├── ClassifyStubChatModel.java         # 场景四:路由分类桩(全文在场景四节)
    │   │   ├── RewriteStubChatModel.java          # 场景二/三:查询改写桩(全文在场景二节)
    │   │   └── SufficiencyStubChatModel.java      # 场景三:充分性判定桩(全文在场景三节)
    │   ├── corpus/
    │   │   └── DemoCorpus.java                    # 四域 14 篇演示语料(下面给出全文,全部自拟演示数据)
    │   ├── service/                               # 五个场景的业务类(全文在各自场景节)
    │   │   ├── LegalSearchService.java            # 场景一:双路召回 + RRF 融合
    │   │   ├── MedicalGuideService.java           # 场景二:改写后带阈值观测
    │   │   ├── MultiHopService.java               # 场景三:检索-判断-再检索循环
    │   │   ├── AdaptiveRouterService.java         # 场景四:深度路由分发
    │   │   └── TicketLedgerService.java           # 场景五:检索质量台账
    │   └── controller/                            # 五个场景的 HTTP 面(全文在各自场景节)
    │       ├── LegalSearchController.java         # 场景一
    │       ├── MedicalGuideController.java        # 场景二
    │       ├── MultiHopController.java            # 场景三
    │       ├── RouteController.java               # 场景四
    │       └── TicketLedgerController.java        # 场景五(援引 + 台账两出口)
    └── resources/
        └── application-test144.yaml               # profile 配置(下面给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test144</artifactId>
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
        <!-- WebFlux 栈:五个场景的 HTTP 面全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Spring AI 向量库抽象:混合召回/改写检索/多跳循环的检索面全靠它
             (SearchRequest/SimpleVectorStore/Document),传递依赖带入 spring-ai-model
             (ChatModel 接口所在,三个 LLM 位桩实现它)——本 demo 零真实模型调用 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-vector-store</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 五个场景全走 HTTP:打成可执行 jar 直接跑 Boot 应用 -->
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
// test/test144/ApplicationTest144.java —— 启动类:挂 profile test144,与 application-test144.yaml 逐字自洽
package test.test144;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest144 {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ApplicationTest144.class);
        // profile 名与配置文件名 application-test144.yaml 逐字一致:同一台机器可同时跑多个 demo 互不串配置
        app.setAdditionalProfiles("test144");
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
      # 本 demo 的嵌入与对话模型全是进程内桩、向量库是内存 SimpleVectorStore——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
```

确定性嵌入桩全文——整个 demo 可复现性的地基：四域词表点亮各自维度，二元组兜底保证词表外文本（条款编号、案号数字）也有方向，L2 归一化让点积即余弦。**词表是唯一需要按业务定制的部件**：换一个行业域，重写 VOCAB 一张表即可：

```java
// test/test144/stub/TopicEmbeddingModel.java —— 确定性假嵌入模型(零真实 Embedding API、零费用、可逐字复现)
// EmbeddingModel 接口 javap 实证(Spring AI 2.0.0,spring-ai-model jar)只有两个 abstract 方法:
//   call(EmbeddingRequest) 与 embed(Document)——embed(String)/embed(List<String>)/dimensions()
//   全是 default 方法,最终都汇聚到 call(...)。桩把两个 abstract 全部实现、default 只覆写 dimensions()
//   (避免 default 实现再嵌一次 "Test String" 探测白费一次计算)。
// 映射规则(纯确定性,与任何真实嵌入模型无关):
//   ① 四域词表命中给高权重,各自落独立维度——法务(法条编号之外的语义)、医疗、知识库、客服
//     互不串维度,跨域问句只剩噪声地板,单域内的语义相近度由共享维度个数决定;
//   ② 相邻两字一组哈希进 8 个兜底维度给低权重——没有词表命中的文本也不是零向量
//     (零向量的余弦没有定义),并给相似度留一点噪声地板;条款编号「24」这类词表外 token
//     只能走这条路,这正是场景一里"向量路看不见编号"的物理来源(§3.1 的语义盲区在桩里的对应物);
//   ③ L2 归一化——点积即余弦,只有方向(词表构成)参与相似度,长度不参与。
package test.test144.stub;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

public class TopicEmbeddingModel implements EmbeddingModel {

    /** 维度布局:0-27 给四域词表,28-35 给字符二元组兜底(8 维,足够散开、又能压住偶然重叠) */
    public static final int DIMENSIONS = 36;

    /** 二元组兜底权重:词表权重是 1.0 级,二元组只有 0.1 级——一次词表命中顶十次字符重叠 */
    private static final double BIGRAM_WEIGHT = 0.1;

    /** 词表条目:keyword = contains 匹配的子串 / dim = 落点维度 / weight = 权重 */
    private record TopicWord(String keyword, int dim, double weight) {}

    // 词表设计意图:核心名词 1.0,同义词 0.6-0.9,弱关联词 0.4-0.7——同一维度的词决定
    // "同主题变体"的相似度上限,跨维度互不串扰。场景要的判定全由词表梯度决定:
    // 场景二"血糖高"与"糖尿病"同维(d8),改写后才把 d9(饮食/指数)也点亮;场景三
    // "北京/上海"各占一维(d18/d19),城市归属一眼可判。给真实业务建词表照这个梯度配。
    private static final List<TopicWord> VOCAB = List.of(
            // 法务域 d0-d7
            new TopicWord("劳动合同", 0, 1.0), new TopicWord("合同", 0, 0.6),
            new TopicWord("违约金", 1, 1.0),
            new TopicWord("试用期", 2, 1.0),
            new TopicWord("赔偿", 3, 1.0), new TopicWord("补偿", 3, 0.9), new TopicWord("N+1", 3, 0.8),
            new TopicWord("解除", 4, 1.0), new TopicWord("终止", 4, 0.9), new TopicWord("离职", 4, 0.8),
            new TopicWord("到期", 4, 0.6), new TopicWord("续签", 4, 0.6),
            new TopicWord("条款", 5, 0.7), new TopicWord("判例", 5, 1.0), new TopicWord("判决", 5, 0.9),
            new TopicWord("保密", 6, 1.0),
            new TopicWord("竞业", 7, 1.0), new TopicWord("限制", 7, 0.5),
            // 医疗域 d8-d13
            new TopicWord("血糖", 8, 1.0), new TopicWord("糖尿病", 8, 1.0), new TopicWord("高血糖", 8, 0.9),
            new TopicWord("饮食", 9, 1.0), new TopicWord("忌口", 9, 0.8), new TopicWord("指数", 9, 0.6),
            new TopicWord("胰岛素", 10, 1.0),
            new TopicWord("妊娠", 11, 1.0), new TopicWord("孕", 11, 0.7),
            new TopicWord("血压", 12, 1.0),
            new TopicWord("用药", 13, 1.0),
            // 企业知识库域 d14-d21
            new TopicWord("社保", 14, 1.0),
            new TopicWord("基数", 15, 1.0),
            new TopicWord("缴存", 16, 1.0), new TopicWord("公积金", 16, 0.8),
            new TopicWord("上限", 17, 1.0), new TopicWord("下限", 17, 0.8),
            new TopicWord("北京", 18, 1.0),
            new TopicWord("上海", 19, 1.0),
            new TopicWord("入职", 20, 1.0), new TopicWord("新员工", 20, 0.9),
            new TopicWord("城市", 21, 0.6),
            // 客服域 d22-d27
            new TopicWord("退货", 22, 1.0), new TopicWord("退款", 22, 0.9),
            new TopicWord("发票", 23, 1.0), new TopicWord("开票", 23, 0.8), new TopicWord("抬头", 23, 0.7),
            new TopicWord("物流", 24, 1.0), new TopicWord("快递", 24, 1.0),
            new TopicWord("配送", 24, 0.9), new TopicWord("发货", 24, 0.7),
            new TopicWord("密码", 25, 1.0), new TopicWord("账号", 25, 0.9), new TopicWord("登录", 25, 0.9),
            new TopicWord("政策", 26, 0.4),
            new TopicWord("工资", 27, 1.0), new TopicWord("收入", 27, 0.7));

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        // 逐条文本转向量,顺序与入参一致,index 即批次内下标——这是接口对实现的核心约定
        List<String> texts = request.getInstructions();
        List<Embedding> results = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            results.add(new Embedding(embedText(texts.get(i)), i));
        }
        // 假模型对 options(模型名/维度参数等)不敏感:那些旋钮只有真实供应商端点才消费
        return new EmbeddingResponse(results);
    }

    @Override
    public float[] embed(Document document) {
        // 文档嵌入 = 文档正文转向量:SimpleVectorStore.add() 对每个 Document 调的就是这个方法
        return embedText(document.getText());
    }

    @Override
    public int dimensions() {
        // 已知维度就覆写:default 实现会再嵌一次 "Test String" 探测,纯浪费一次计算
        return DIMENSIONS;
    }

    /** 文本→向量:词表累加 + 二元组哈希兜底 + L2 归一化(确定性,同文本必得同向量) */
    private float[] embedText(String text) {
        double[] v = new double[DIMENSIONS];
        if (text != null && !text.isEmpty()) {
            // ① 词表命中:contains 匹配,同维度累加(如「缴存基数」同时点亮 d16+d15)
            for (TopicWord w : VOCAB) {
                if (text.contains(w.keyword())) {
                    v[w.dim()] += w.weight();
                }
            }
            // ② 字符二元组兜底:相邻两字一组,哈希散进 8 个维度。
            //    String.hashCode 跨 JVM 规范固定 → 哈希落点完全确定,换机器重跑结果一致
            for (int i = 0; i + 1 < text.length(); i++) {
                int dim = 28 + (text.substring(i, i + 2).hashCode() & 7);
                v[dim] += BIGRAM_WEIGHT;
            }
        }
        // ③ L2 归一化:归一化后点积即余弦相似度。归一化放在桩里而非调用方——向量"出厂即规格化"
        double norm = 0;
        for (double x : v) {
            norm += x * x;
        }
        norm = Math.sqrt(norm);
        float[] out = new float[DIMENSIONS];
        if (norm == 0) {
            // 空文本/单字兜底:固定落 d28,规则仍然可用(零向量会让余弦除零,必须给个方向)
            out[28] = 1.0f;
            return out;
        }
        for (int i = 0; i < DIMENSIONS; i++) {
            out[i] = (float) (v[i] / norm);
        }
        return out;
    }
}
```

装配类全文：四个业务域各一个 SimpleVectorStore（域内检索互不污染），三个对话桩各占一个 LLM 位：

```java
// test/test144/stub/StubConfig.java —— 桩与四域向量库的装配:整个 demo 的"零真实模型"结构保证
package test.test144.stub;

import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test144.corpus.DemoCorpus;

@Configuration
public class StubConfig {

    /**
     * 嵌入桩是本应用唯一的 EmbeddingModel Bean:yaml 已排除 OpenAI 嵌入自动配置,
     * 容器里不存在真实嵌入端点——"零真实嵌入调用"是结构保证,不是靠自觉。
     * 用 @Bean 手工注册而非 @Component:桩类保持在 stub 包纯净,不携带 Spring 注解。
     */
    @Bean
    public TopicEmbeddingModel topicEmbeddingModel() {
        return new TopicEmbeddingModel();
    }

    // 四个域各建一个 SimpleVectorStore:域内检索互不污染——场景一的法务查询不会被
    // 客服语料的噪声顶掉,每个场景的候选集就是它自己业务域的几篇文档,输出干净可读。
    // SimpleVectorStore.builder(EmbeddingModel) 是 2.0.0 唯一构建入口(javap 实证),
    // add() 时对每篇 Document 调 embed(Document),similaritySearch 走余弦 + >= 阈值判据(sources 实证)。
    // 生产态替换为 pgvector/Milvus 等真实 VectorStore Bean,检索方代码一行不改。

    @Bean
    public SimpleVectorStore legalStore(TopicEmbeddingModel embeddingModel) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        store.add(DemoCorpus.legal());
        return store;
    }

    @Bean
    public SimpleVectorStore medicalStore(TopicEmbeddingModel embeddingModel) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        store.add(DemoCorpus.medical());
        return store;
    }

    @Bean
    public SimpleVectorStore kbStore(TopicEmbeddingModel embeddingModel) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        store.add(DemoCorpus.kb());
        return store;
    }

    @Bean
    public SimpleVectorStore csStore(TopicEmbeddingModel embeddingModel) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        store.add(DemoCorpus.cs());
        return store;
    }

    // 三个 LLM 位桩(路由分类/查询改写/充分性判定):各自只覆写 ChatModel 唯一 abstract
    // 的 call(Prompt)(javap 实证)。生产态各自换回真实 ChatClient/ChatModel,服务代码零改动。

    @Bean
    public ClassifyStubChatModel classifyStubChatModel() {
        return new ClassifyStubChatModel();
    }

    @Bean
    public RewriteStubChatModel rewriteStubChatModel() {
        return new RewriteStubChatModel();
    }

    @Bean
    public SufficiencyStubChatModel sufficiencyStubChatModel() {
        return new SufficiencyStubChatModel();
    }
}
```

四域语料全文（场景一的法务域故意让判例 L6 只带案号数字——编号型查询的教科书素材）：

```java
// test/test144/corpus/DemoCorpus.java —— 四域演示语料:14 篇文档全部是自拟演示数据(非真实法规/指南/政策)
// 为什么 ids 固定:Document(String id, String text, Map) 三参构造器(javap 实证)用指定 id,
//   不走默认的随机 UUID——输出里的 docId 才能跨重启逐字复现;title 也随 metadata 固定,RRF 以 id 为键。
// 文本写作两条纪律:① 每篇 2-3 句话,词表词密度足够让向量路"语义相近"可判;
//   ② 场景一故意让判例 L6 只含编号+一次违约金(词表外 token 走二元组兜底)——
//   它向量相似度必然垫底、关键词计数必然第一,这就是混合召回的教科书素材(§3.1 盲区对照)。
package test.test144.corpus;

import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;

public final class DemoCorpus {

    private DemoCorpus() {
    }

    /** 法务域(场景一):条款编号语义盲区 + 违约金语义三兄弟——给 RRF 双路分歧搭好素材 */
    public static List<Document> legal() {
        return List.of(
                new Document("L1", "劳动合同第24条约定违约金:仅在服务期培训与竞业限制两种情形可约定违约金;"
                        + "违约金数额不得超过法定上限,约定过高的可以请求酌减。", Map.of("title", "劳动合同违约金条款")),
                new Document("L2", "试用期解除劳动合同须符合法定条件;协商一致解除或劳动合同到期终止的,"
                        + "按工作年限支付经济补偿(N+1),离职时一次性结清补偿。", Map.of("title", "试用期解除与经济补偿")),
                new Document("L3", "保密协议与竞业限制条款:竞业限制期限不得超过两年,限制期内按月支付经济补偿;"
                        + "竞业限制违约金由双方约定。", Map.of("title", "保密与竞业限制协议")),
                new Document("L4", "公司出资培训并约定服务期的,员工提前离职应支付培训费违约金,"
                        + "违约金不超过尚未履行部分应分摊的培训费用。", Map.of("title", "服务期培训费违约金")),
                new Document("L5", "工作日延长工时支付1.5倍工资,休息日加班支付2倍工资,"
                        + "法定节假日加班支付3倍工资。", Map.of("title", "加班工资计算标准")),
                new Document("L6", "判例(2026)京01民终24号:判例要旨为违约金超过实际损失30%的部分法院可予酌减,"
                        + "该判决对约定过高的违约金具有参照效力。", Map.of("title", "违约金酌减判例")));
    }

    /** 医疗域(场景二):M1 只写术语不写「西瓜」二字——口语问句直接检索必然低分,改写后才过阈值 */
    public static List<Document> medical() {
        return List.of(
                new Document("M1", "糖尿病饮食核心是控制总热量与含糖量:主食定量、粗细搭配;"
                        + "高血糖指数(GI)水果需限量,血糖平稳期可在两餐间少量食用低指数水果。", Map.of("title", "糖尿病饮食指导")),
                new Document("M2", "胰岛素注射应轮换注射部位,注射针头一次性使用;"
                        + "未开封的胰岛素冷藏保存,开封后室温存放不超过28天。", Map.of("title", "胰岛素注射规范")),
                new Document("M3", "妊娠期血糖控制目标更严格:空腹不超过5.3,餐后两小时不超过6.7;"
                        + "饮食加运动控制不佳时启动胰岛素治疗。", Map.of("title", "妊娠期血糖管理")));
    }

    /** 企业知识库域(场景三):K1 是"规则引用城市标准"的跳板文档,K2/K3 是城市上限表——两跳素材 */
    public static List<Document> kb() {
        return List.of(
                new Document("K1", "社保缴存基数按职工本人上年度月平均工资核定,并受当年缴存基数上下限约束;"
                        + "各城市的上下限标准不同,入职办理时按用工城市当地标准执行。", Map.of("title", "社保缴存基数核定规则")),
                new Document("K2", "北京市2026年度社保缴存基数上限为36600元,下限为6800元;"
                        + "公积金缴存基数上限同步执行,入职北京用工的按此表执行。", Map.of("title", "北京2026年度缴存基数上下限表")),
                new Document("K3", "上海市2026年度社保缴存基数上限为36549元,下限为7384元;"
                        + "在上海办理入职的按上海标准执行。", Map.of("title", "上海2026年度缴存基数上下限表")),
                new Document("K4", "新员工入职需在30日内办理用工备案与社会保险增员,"
                        + "社保缴存基数申报由人事在用工备案系统中提交。", Map.of("title", "新员工入职办理流程")));
    }

    /** 客服域(场景四/五):退货/发票/物流三篇——路由场景的检索面 */
    public static List<Document> cs() {
        return List.of(
                new Document("C1", "自签收之日起7天内支持无理由退货,退货需保持商品完好;"
                        + "退货政策不含定制类商品,生鲜与贴身衣物不支持退货。", Map.of("title", "退货政策")),
                new Document("C2", "电子发票在订单详情页自助开具,开票后48小时内发送至邮箱;"
                        + "发票抬头错误可在开票后30天内申请换开。", Map.of("title", "发票开具规则")),
                new Document("C3", "下单后48小时内发货,快递默认中通圆通;"
                        + "配送时效以物流页为准,偏远地区配送时间顺延。", Map.of("title", "物流配送说明")));
    }
}
```

**场景一：法务/律所·判例检索——编号与语义各兜一半，RRF 只认排名（§3）**

**业务现场**：律师的知识检索一半是"编号型"查询——案号、条款号、文号要逐字符命中；另一半是"语义型"查询——"竞业违约金约定太高怎么办"换个说法也要能查到。两类查询轮流出现在同一个搜索框里。**痛点**（§3.1 三盲区在法务域的落点）：纯向量检索对编号近乎失明——案号里的数字对嵌入模型只是弱信号；纯关键词检索对口语改述无能为力——问句里没有"竞业限制"四个字就摸不到竞业条款。**落点**：§3.2 并行双路 + §3.3 RRF 融合——向量路（真实 SimpleVectorStore 余弦检索）兜语义，关键词路（词表分词 + 数字串提取的 BM25 简化实现）兜编号与精确命中，融合层把两路清单合成一份。**设计要点——RRF 为什么不看重排序原始分**：向量路的 rawScore 是余弦相似度（0~1），关键词路的 rawScore 是词项命中次数（int），两个数**不可通约**——0.716622 与 8.0 谁更相关没有意义；**排名是两路唯一通用的语言**。k=60 把排名差一位的分差压到 0.000264（1/61−1/62），融合对排名微扰不敏感——这就是 §3.3 "简单且无需调参"的数学来源。

```java
// test/test144/service/LegalSearchService.java —— 场景一:法务判例检索——关键词路兜住条款编号,向量路兜住语义,RRF 融合(正文 §3)
package test.test144.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test144.corpus.DemoCorpus;

@Service
public class LegalSearchService {

    /** RRF 平滑常数 k=60(正文 §3.3):把不同排名的分差压平——第 1 名与第 2 名只差 1/61−1/62≈0.0003 */
    private static final int RRF_K = 60;

    /** 每路召回条数:候选给足(正文 §3.4 粗筛余量思想;精排交给 07 篇的 Rerank,本 demo 到融合为止) */
    private static final int ROUTE_TOP_K = 4;

    /** 融合后送入下游(真实系统送 LLM 生成)的最终条数 */
    private static final int FINAL_TOP_N = 3;

    /** 关键词路的简化词表:真实系统这里是 BM25 分词器(如 Elasticsearch 的 analyzer),demo 用 contains 分词保证确定可复现 */
    private static final List<String> LEGAL_TERMS = List.of(
            "劳动合同", "违约金", "试用期", "赔偿", "补偿", "解除", "终止", "离职",
            "竞业", "限制", "保密", "判例", "判决", "条款", "服务期", "培训");

    /** 条款编号/案号里的数字串:第24条、(2026)京01民终24号——数字是向量路的语义盲区,关键词路的必杀技(§3.1) */
    private static final Pattern DIGITS = Pattern.compile("\\d+");

    private final SimpleVectorStore legalStore;

    public LegalSearchService(SimpleVectorStore legalStore) {
        this.legalStore = legalStore;
    }

    /** 单路命中:rawScore = 该路的原始分(向量路=余弦相似度 0~1;关键词路=词项命中次数),rrfShare = 该路贡献的融合分 */
    public record RouteHit(String docId, String title, int rank, double rawScore, double rrfShare) {}

    /** 融合命中:两路各自的排名(没进该路清单则为 null——它就是"另一路带回来的文档") */
    public record FusedHit(String docId, String title, double rrfScore, Integer vectorRank, Integer keywordRank) {}

    public record LegalSearchResult(String query, List<String> keywordTerms,
                                    List<RouteHit> vectorRoute, List<RouteHit> keywordRoute,
                                    List<FusedHit> fused) {}

    public LegalSearchResult search(String query) {
        // ① 向量路:SimpleVectorStore 真实检索(余弦相似度,分数降序,>= 阈值判据——sources 实证)
        //    语义相近的文档排前,但条款编号「24」这种词表外 token 对它不可见(二元组兜底只值 0.1 权重)
        List<Document> vectorHits = legalStore.similaritySearch(
                SearchRequest.builder().query(query).topK(ROUTE_TOP_K).build());

        // ② 关键词路:词表分词 + 数字串提取,按"词项在文档中出现的次数"计分
        //    编号/案号精确命中的文档它必然第一,但口语化描述(换个说法)它就无能为力
        List<String> terms = extractTerms(query);
        List<Document> keywordHits = keywordSearch(terms);

        // ③ RRF 融合:只吃每路的"排名",不看原始分数——两路量纲完全不同(余弦 0~1 vs 次数 int),
        //    直接加权没有意义;排名是两路唯一通用的语言(§3.3 判据)
        List<FusedHit> fused = fuse(vectorHits, keywordHits);

        return new LegalSearchResult(query, terms,
                vectorRoute(vectorHits), keywordRoute(keywordHits, terms), fused);
    }

    /** 词表 contains 分词 + 数字串提取:确定性是第一要求,召回面不需要优雅 */
    private List<String> extractTerms(String query) {
        List<String> terms = new ArrayList<>();
        for (String term : LEGAL_TERMS) {
            if (query.contains(term)) {
                terms.add(term);
            }
        }
        Matcher m = DIGITS.matcher(query);
        while (m.find()) {
            terms.add(m.group());
        }
        return terms;
    }

    /** 关键词检索:演示语料直接从 DemoCorpus 遍历(真实系统=BM25 引擎查询),score>0 才入围;同分按 docId 升序保序 */
    private List<Document> keywordSearch(List<String> terms) {
        List<Document> scored = new ArrayList<>();
        for (Document doc : DemoCorpus.legal()) {
            if (keywordScore(doc, terms) > 0) {
                scored.add(doc);
            }
        }
        scored.sort(Comparator.comparingInt((Document d) -> keywordScore(d, terms)).reversed()
                .thenComparing(Document::getId));
        return scored.size() > ROUTE_TOP_K ? new ArrayList<>(scored.subList(0, ROUTE_TOP_K)) : scored;
    }

    private int keywordScore(Document doc, List<String> terms) {
        int score = 0;
        for (String term : terms) {
            score += countOccurrences(doc.getText(), term);
        }
        return score;
    }

    private int countOccurrences(String text, String term) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(term, idx)) >= 0) {
            count++;
            idx += term.length();
        }
        return count;
    }

    /**
     * RRF 融合:score(d) = Σ 1/(k + rank_i(d))——每路各给一份"排名倒数",同文档累加(正文 §3.3 公式)。
     * 单路冠军(只赢一路、另一路垫底)会被"两路都中上"的文档压过去:
     * 本 demo 语料里判例 L6 关键词第一(编号精确命中)但向量榜上无名,靠关键词路的 1/61 份额进最终清单。
     * 排序平局按 docId 升序破——融合分是浮点,平局概率极低,但确定性不靠概率。
     */
    private List<FusedHit> fuse(List<Document> vectorHits, List<Document> keywordHits) {
        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, Integer> vRank = new LinkedHashMap<>();
        Map<String, Integer> kRank = new LinkedHashMap<>();
        for (int rank = 0; rank < vectorHits.size(); rank++) {
            Document d = vectorHits.get(rank);
            scores.merge(d.getId(), 1.0 / (RRF_K + rank + 1), Double::sum);
            vRank.put(d.getId(), rank + 1);
        }
        for (int rank = 0; rank < keywordHits.size(); rank++) {
            Document d = keywordHits.get(rank);
            scores.merge(d.getId(), 1.0 / (RRF_K + rank + 1), Double::sum);
            kRank.put(d.getId(), rank + 1);
        }
        return scores.entrySet().stream()
                .sorted(Comparator.comparing(Map.Entry<String, Double>::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(FINAL_TOP_N)
                .map(e -> new FusedHit(e.getKey(), titleOf(e.getKey()), round6(e.getValue()),
                        vRank.get(e.getKey()), kRank.get(e.getKey())))
                .toList();
    }

    /** 向量路原始分 = Document.getScore()(SimpleVectorStore 写入的余弦相似度) */
    private List<RouteHit> vectorRoute(List<Document> hits) {
        List<RouteHit> out = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Document d = hits.get(i);
            out.add(new RouteHit(d.getId(), titleOf(d.getId()), i + 1,
                    round6(d.getScore() != null ? d.getScore() : 0.0), round6(1.0 / (RRF_K + i + 1))));
        }
        return out;
    }

    /** 关键词路原始分 = 词项命中次数(与向量路的余弦不同量纲——这正是 RRF 只吃排名的原因) */
    private List<RouteHit> keywordRoute(List<Document> hits, List<String> terms) {
        List<RouteHit> out = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Document d = hits.get(i);
            out.add(new RouteHit(d.getId(), titleOf(d.getId()), i + 1,
                    keywordScore(d, terms), round6(1.0 / (RRF_K + i + 1))));
        }
        return out;
    }

    /** 按 docId 找回标题,读者不用回查语料就知道每篇是什么 */
    private String titleOf(String docId) {
        for (Document doc : DemoCorpus.legal()) {
            if (doc.getId().equals(docId)) {
                return (String) doc.getMetadata().get("title");
            }
        }
        return docId;
    }

    private double round6(double v) {
        return Math.round(v * 1_000_000) / 1_000_000.0;
    }
}
```

```java
// test/test144/controller/LegalSearchController.java —— 场景一 HTTP 面:一条查询,看两路各自捞到什么、融合后谁上最终清单
package test.test144.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test144.service.LegalSearchService;

@RestController
@RequestMapping("/test144")
public class LegalSearchController {

    private final LegalSearchService legalSearch;

    public LegalSearchController(LegalSearchService legalSearch) {
        this.legalSearch = legalSearch;
    }

    /** GET + 查询参数:检索是天然幂等的读操作;curl 侧用 --data-urlencode 代劳中文编码 */
    @GetMapping("/legal/search")
    public LegalSearchService.LegalSearchResult search(@RequestParam String q) {
        return legalSearch.search(q);
    }
}
```

✅ **跑一下**（两条：先语义型查询，再编号型查询）：

```bash
# 1) 语义型:口语描述的竞业违约金问题,看两路各自捞到什么、融合后谁上最终清单
curl -s -G "http://localhost:$PORT/test144/legal/search" --data-urlencode "q=竞业限制违约金太高怎么办"
# 2) 编号型:案号 + 术语混合查询,看两路排名出现分歧时 RRF 怎么裁决
curl -s -G "http://localhost:$PORT/test144/legal/search" --data-urlencode "q=(2026)京01民终118号违约金酌减判例"
```

预期输出（两行逐字对照，顺序对应两条 curl）：

```
{"query":"竞业限制违约金太高怎么办","keywordTerms":["违约金","竞业","限制"],"vectorRoute":[{"docId":"L3","title":"保密与竞业限制协议","rank":1,"rawScore":0.716622,"rrfShare":0.016393},{"docId":"L1","title":"劳动合同违约金条款","rank":2,"rawScore":0.629243,"rrfShare":0.016129},{"docId":"L4","title":"服务期培训费违约金","rank":3,"rawScore":0.366671,"rrfShare":0.015873},{"docId":"L6","title":"违约金酌减判例","rank":4,"rawScore":0.299381,"rrfShare":0.015625}],"keywordRoute":[{"docId":"L3","title":"保密与竞业限制协议","rank":1,"rawScore":8.0,"rrfShare":0.016393},{"docId":"L1","title":"劳动合同违约金条款","rank":2,"rawScore":5.0,"rrfShare":0.016129},{"docId":"L4","title":"服务期培训费违约金","rank":3,"rawScore":2.0,"rrfShare":0.015873},{"docId":"L6","title":"违约金酌减判例","rank":4,"rawScore":2.0,"rrfShare":0.015625}],"fused":[{"docId":"L3","title":"保密与竞业限制协议","rrfScore":0.032787,"vectorRank":1,"keywordRank":1},{"docId":"L1","title":"劳动合同违约金条款","rrfScore":0.032258,"vectorRank":2,"keywordRank":2},{"docId":"L4","title":"服务期培训费违约金","rrfScore":0.031746,"vectorRank":3,"keywordRank":3}]}
{"query":"(2026)京01民终118号违约金酌减判例","keywordTerms":["违约金","判例","2026","01","118"],"vectorRoute":[{"docId":"L6","title":"违约金酌减判例","rank":1,"rawScore":0.886773,"rrfShare":0.016393},{"docId":"L3","title":"保密与竞业限制协议","rank":2,"rawScore":0.607573,"rrfShare":0.016129},{"docId":"L4","title":"服务期培训费违约金","rank":3,"rawScore":0.599105,"rrfShare":0.015873},{"docId":"L1","title":"劳动合同违约金条款","rank":4,"rawScore":0.454733,"rrfShare":0.015625}],"keywordRoute":[{"docId":"L6","title":"违约金酌减判例","rank":1,"rawScore":6.0,"rrfShare":0.016393},{"docId":"L1","title":"劳动合同违约金条款","rank":2,"rawScore":3.0,"rrfShare":0.016129},{"docId":"L4","title":"服务期培训费违约金","rank":3,"rawScore":2.0,"rrfShare":0.015873},{"docId":"L3","title":"保密与竞业限制协议","rank":4,"rawScore":1.0,"rrfShare":0.015625}],"fused":[{"docId":"L6","title":"违约金酌减判例","rrfScore":0.032787,"vectorRank":1,"keywordRank":1},{"docId":"L1","title":"劳动合同违约金条款","rrfScore":0.031754,"vectorRank":4,"keywordRank":2},{"docId":"L3","title":"保密与竞业限制协议","rrfScore":0.031754,"vectorRank":2,"keywordRank":4}]}
```

**怎么读这两条输出**：第一条是**共识型查询**——keywordTerms 是关键词路实际拿去匹配的词（问句里的词表词 + 无数字），两路 rawScore 的量纲差异肉眼可见（L3 在向量路 0.716622、在关键词路 8.0），rrfShare = 1/(60+排名)：第 1 名 0.016393、第 2 名 0.016129，只差 0.000264；fused 的 rrfScore = 两路 share 之和（L3 双路第一：0.016393 + 0.016393 = 0.032787），FINAL_TOP_N=3 截掉双路都第四的 L6——两路排序一致，融合只是确认共识。第二条是**分歧型查询**：向量路把判例 L6 排第 1、L1 排第 4；关键词路 L1 第 2、L3 垫底第 4——融合后 L1 与 L3 的 rrfScore **都是 0.031754**（排名互换 2↔4 在 RRF 下恰好对称：1/64+1/62 = 1/62+1/64），这就是 RRF 对称性的直观样子；平局按 docId 升序破，L1 在前。**桩与真实系统的差距要心里有数**：demo 桩的二元组兜底让向量路"看到"了案号数字（0.886773 还不低），真实嵌入模型对编号几乎无感——真实系统里关键词路对编号型查询的价值比 demo 更大。失败排查：输出空/连接拒绝 → 端口不对，回启动日志取实际端口；分数与本节不一致 → 语料或词表被改过，恢复原文件重跑（嵌入桩确定性 = 同输入必同分数）。

**场景二：医疗/互联网医院·指南问答——查询改写：口语过不了线，术语才过（§4.1）**

**业务现场**：患者问"血糖高能不能吃西瓜"，指南库里写的是"糖尿病饮食""高血糖指数（GI）水果限量"。**痛点**：词面不匹配——问句里只有"血糖"一个术语词，与指南文档的相似度停在 0.82；医疗场景的检索置信阈值 0.88 之下，**0.8228 意味着"检索到了，但不许进上下文"**——低分指南塞给患者比不答更危险。**落点**：§4.1 "用什么 Query 检索"决策的前置形态——检索之前先把口语改写成术语（生产形态即 §4.4 学术命名对照里 Self-RAG/CRAG 的 Query Rewriting），改写后的查询进同一个库、同一条阈值线。**设计要点——阈值即置信**：0.88 这条线是医疗"宁缺毋滥"的工程表达（§7.1 上下文精度 <0.7 的病根就是低分文档混进上下文）；demo 把裸分与过线与否都报出来，"改写前后同线不同命"一眼可见。真实系统阈值由评估集校准，真实改写质量以实际返回为准。

```java
// test/test144/stub/RewriteStubChatModel.java —— 查询改写桩:把口语问句翻成术语检索词(场景二/三共用)
// 真实系统的改写器是一级 LLM 调用(§4.1"用什么 Query 检索"的决策);桩按固定映射回改写罐头,
// 未命中映射的问句原样返回(identity 兜底——改写失败时用原查询检索,永不比"检索不到"更差)。
// 罐头映射是"改写该做什么"的最小展示:①口语→术语(血糖高→糖尿病/高血糖指数);
// ②缺口→定向检索词(缺城市上限标准→带城市词的上限查询)。真实改写质量以实际返回为准。
package test.test144.stub;

import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

@Component
public class RewriteStubChatModel implements ChatModel {

    /**
     * 改写罐头:key = 原文/缺口里的识别子串,value = 固定改写结果。
     * 「北京」这条的取词逻辑:演示知识库只覆盖京沪两城,桩固定选北京;
     * 真实系统由 LLM 结合用户上下文推断城市,无城市线索时应反问用户(转 HITL),不是瞎猜。
     */
    private static final Map<String, String> REWRITE_TABLE = Map.of(
            "血糖高", "糖尿病饮食控制 高血糖指数水果限量",
            "缺具体城市的缴存上限标准", "北京 社保缴存基数上限标准");

    @Override
    public ChatResponse call(Prompt prompt) {
        String input = prompt.getInstructions().get(0).getText();
        for (Map.Entry<String, String> e : REWRITE_TABLE.entrySet()) {
            if (input.contains(e.getKey())) {
                return canned(e.getValue());
            }
        }
        // identity 兜底:没有可识别的改写信号就原样返回——调用方拿到的仍是"可检索的查询"
        return canned(input);
    }

    private ChatResponse canned(String rewritten) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(rewritten))));
    }
}
```

```java
// test/test144/service/MedicalGuideService.java —— 场景二:医疗指南问答——查询改写把口语翻成术语再检索(正文 §4.1"用什么 Query 检索"的前置形态)
package test.test144.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test144.stub.RewriteStubChatModel;

@Service
public class MedicalGuideService {

    /**
     * 指南库检索阈值 0.88:分数即置信——低于线的检索结果宁可不进上下文(医疗场景"检索到错的指南"
     * 比"没检索到"更危险)。阈值同时是改写价值的量尺:口语问句直接检索过不了线,改写后才过——
     * "改写不是锦上添花,是能不能检索到"。(真实系统的阈值由评估集校准,正文 §7.1 上下文精度判据)
     */
    private static final double GUIDE_THRESHOLD = 0.88;

    private static final int TOP_K = 2;

    private final SimpleVectorStore medicalStore;
    private final RewriteStubChatModel rewriter;

    public MedicalGuideService(SimpleVectorStore medicalStore, RewriteStubChatModel rewriter) {
        this.medicalStore = medicalStore;
        this.rewriter = rewriter;
    }

    /** 一路检索的观测:过没过阈值线、线上几篇、各自分数——改写的价值用同尺子量出来 */
    public record Probe(boolean accepted, Double topScore, List<Hit> hits) {}

    public record Hit(String docId, String title, double score) {}

    public record RewriteResult(String originalQuery, String rewrittenQuery, double threshold,
                                Probe direct, Probe rewritten) {}

    public RewriteResult ask(String query) {
        // ① 改写:真实系统由 LLM 把口语翻成术语(桩回固定罐头;真实改写质量以实际返回为准)
        String rewritten = rewriter.call(new Prompt(query))
                .getResult().getOutput().getText();

        // ② 同库同阈值,原查询与改写查询各检索一次——差异只剩"查询用词"这一个变量
        return new RewriteResult(query, rewritten, GUIDE_THRESHOLD,
                probe(query), probe(rewritten));
    }

    /** 带阈值观测:检索不带阈值拿裸分,判定在代码里做(>= 与 SimpleVectorStore 同口径,sources 实证)——
     *  为的是把"检索到了但不许进上下文"和"差多少没过线"都如实报出来:低分文档检索得到、阈值不许它用 */
    private Probe probe(String q) {
        List<Document> hits = medicalStore.similaritySearch(
                SearchRequest.builder().query(q).topK(TOP_K).build());
        if (hits.isEmpty()) {
            // 全军覆没也要如实上报"没检索到"——医疗场景里宁可承认检索不到,不可拿低分文档充数
            return new Probe(false, null, List.of());
        }
        double top = hits.get(0).getScore();
        boolean accepted = top >= GUIDE_THRESHOLD;
        List<Hit> list = new ArrayList<>();
        for (Document d : hits) {
            list.add(new Hit(d.getId(), (String) d.getMetadata().get("title"), round4(d.getScore())));
        }
        return new Probe(accepted, round4(top), list);
    }

    private double round4(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }
}
```

```java
// test/test144/controller/MedicalGuideController.java —— 场景二 HTTP 面:原查询与改写查询同库同阈值各检索一次
package test.test144.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test144.service.MedicalGuideService;

@RestController
@RequestMapping("/test144")
public class MedicalGuideController {

    private final MedicalGuideService medicalGuide;

    public MedicalGuideController(MedicalGuideService medicalGuide) {
        this.medicalGuide = medicalGuide;
    }

    @GetMapping("/medical/ask")
    public MedicalGuideService.RewriteResult ask(@RequestParam String q) {
        return medicalGuide.ask(q);
    }
}
```

✅ **跑一下**：

```bash
# 同一个库、同一条 0.88 的线:口语查询与改写后查询各检索一次
curl -s -G "http://localhost:$PORT/test144/medical/ask" --data-urlencode "q=血糖高能不能吃西瓜"
```

预期输出（一行逐字对照）：

```
{"originalQuery":"血糖高能不能吃西瓜","rewrittenQuery":"糖尿病饮食控制 高血糖指数水果限量","threshold":0.88,"direct":{"accepted":false,"topScore":0.8228,"hits":[{"docId":"M1","title":"糖尿病饮食指导","score":0.8228},{"docId":"M3","title":"妊娠期血糖管理","score":0.4705}]},"rewritten":{"accepted":true,"topScore":0.9125,"hits":[{"docId":"M1","title":"糖尿病饮食指导","score":0.9125},{"docId":"M3","title":"妊娠期血糖管理","score":0.6058}]}}
```

**怎么读这条输出**：direct 块——M1（糖尿病饮食指导）**确实检索到了**（0.8228 排第一，妊娠期血糖管理 0.4705 跟在后面），但 accepted=false：**检索得到 ≠ 准许使用**，这就是阈值线的意义；rewritten 块——同一个库、同一条线，"糖尿病饮食控制 高血糖指数水果限量"拿到 0.9125 过线。两块对照，**改写不是锦上添花，是能不能进上下文的分界**。改写桩回的是固定罐头（映射表自我声明：血糖高 → 糖尿病饮食控制/高血糖指数）；真实 LLM 改写还负责展开同义词、纠正错别字，质量以实际返回为准。失败排查：direct 也 accepted=true → 阈值被调低或语料被改；rewritten 反而没过线 → 问句里缺"血糖高"识别子串，改写罐头走了 identity 兜底（原样返回），检查问句用词。

**场景三：企业知识库多跳——检索-判断-再检索的反思循环（§4.4）**

先看这张图：注意两次检索的 Query 不同、判定桩只认证据池、循环在第二轮收束。

```mermaid
sequenceDiagram
    participant U as 坐席/用户
    participant S as MultiHopService
    participant V as kbStore（真实检索）
    participant J as 判定桩（LLM 位）
    participant R as 改写桩（LLM 位）

    U->>S: ① GET /kb/answer?q=新员工入职,社保缴存基数按什么标准执行
    S->>V: 第 1 轮检索 topK=2
    V-->>S: 入职流程 + 基数核定规则（跳板文档,无数值上限）
    S->>J: 判定"证据池够不够"（只认已有信息）
    J-->>S: INSUFFICIENT::缺具体城市的缴存上限标准
    S->>R: 缺口描述 → 定向检索 Query
    R-->>S: 北京 社保缴存基数上限标准
    S->>V: 第 2 轮检索（新 Query）
    V-->>S: 北京/上海上限表（带 36600 元数值）
    S->>J: 再判定（证据池已有数值上限）
    J-->>S: SUFFICIENT
    S-->>U: totalRounds=2,finalSources=4 篇
    Note over S,J: 终止条件三件套:判定充分/轮次上限 3/耗尽如实报告——缺轮次上限就是无闸烧钱
```

图上读出的结论：循环的每一步都是真实发生的一次检索与一次判定——第 1 轮捞到的两篇是**跳板文档**（引用了"城市标准"却给不出数值），判定桩据此判"不够"，改写桩把缺口翻成带城市词的定向查询，第 2 轮才捞到目标文档。**业务现场**：HR 知识库的规则题天然跨文档——"基数按什么标准执行"的完整答案横跨规则页与城市上限表。**痛点**：单跳检索捞到跳板文档就到头了，"该再查一次"这件事固定管线不会自己做。**落点**：§4.4 反思循环三件套——检索（真实 SimpleVectorStore）、充分性判定（LLM 位）、缺口重检索（LLM 位）。**设计要点——轮次上限为什么是铁的**：LLM 的"不够"判定可能永远不来（坏查询怎么都凑不齐证据、判定模型抽风），没有 MAX_ITERATIONS 的反思循环就是无闸烧钱机——每轮一次检索加一次判定调用；上限 3 = "两跳 + 一次纠错"的常规深度，耗尽即如实报告并转人工。判定桩**只认证据池不看问题本身**（问题里提"上限"不算证据，证据池里有"36600 元"才算）——这正是 §4.4 学术命名对照里 Self-RAG 的口径：自评对象是已收集内容，不是问题。

```java
// test/test144/stub/SufficiencyStubChatModel.java —— 场景三充分性判定桩:证据池够不够回答问题
// 真实系统的充分性判定是一级 LLM 调用(§4.4:Self-RAG 范式的"sufficient/gap"自评);桩判定规则
// 绑定本 demo 的知识库域:证据池里出现"具体数值上限"(形如 36600 元)才算够——规则本身可验证、
// 与文档内容强因果(跳板文档 K1/K4 无数字,城市上限表 K2/K3 有数字),所以循环走向完全确定。
// 返回固定格式文本:SUFFICIENT 或 INSUFFICIENT::缺口描述——真实系统此处是结构化输出
// (entity(Verdict.class),见教程 05 夹结构化输出),demo 用纯文本字段解析同构替代,代码零 JSON 字面量。
package test.test144.stub;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

@Component
public class SufficiencyStubChatModel implements ChatModel {

    /** "够"的判据:证据池中出现「数字 + 元」——上限表(城市数值)在场的唯一可验证特征 */
    private static final Pattern HAS_CONCRETE_LIMIT = Pattern.compile("\\d+元");

    /** 缺口文案固定:桩只对"够/不够"二选一,缺口描述由本 demo 的域知识给出 */
    private static final String FIXED_GAP = "缺具体城市的缴存上限标准";

    @Override
    public ChatResponse call(Prompt prompt) {
        String input = prompt.getInstructions().get(0).getText();
        // 只看"已有信息:"之后的部分:问题本身提"上限"不算证据,证据池里有才算——
        // 这个"只认证据池"的口径与真实 Self-RAG 一致:自评对象是已收集内容,不是问题
        String gathered = input.contains("已有信息:")
                ? input.substring(input.indexOf("已有信息:") + "已有信息:".length())
                : input;
        if (HAS_CONCRETE_LIMIT.matcher(gathered).find()) {
            return canned("SUFFICIENT");
        }
        return canned("INSUFFICIENT::" + FIXED_GAP);
    }

    private ChatResponse canned(String verdict) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(verdict))));
    }
}
```

```java
// test/test144/service/MultiHopService.java —— 场景三:企业知识库多跳——检索-判断-再检索的反思循环(正文 §4.4)
package test.test144.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test144.stub.RewriteStubChatModel;
import test.test144.stub.SufficiencyStubChatModel;

@Service
public class MultiHopService {

    /**
     * 轮次上限(正文 §4.4 反思循环三终止条件之一):LLM 的"不够"判定可能永远不来——
     * 没有上限的反思循环就是无闸的烧钱机(每轮一次检索 + 一次判定调用)。上限取 3:
     * 覆盖"两跳 + 一次纠错"的常规深度,超过即如实报告证据不足并转人工(下文 exhausted 分支)。
     */
    private static final int MAX_ITERATIONS = 3;

    /** 每轮召回条数:2 不是 5——跳板文档(规则页)占一轮名额,留给目标文档(城市上限表)的名额有限 */
    private static final int TOP_K = 2;

    private final SimpleVectorStore kbStore;
    private final SufficiencyStubChatModel judge;
    private final RewriteStubChatModel rewriter;

    public MultiHopService(SimpleVectorStore kbStore, SufficiencyStubChatModel judge,
                           RewriteStubChatModel rewriter) {
        this.kbStore = kbStore;
        this.judge = judge;
        this.rewriter = rewriter;
    }

    /** 每轮的轨迹:newHits = 本轮新捞到的文档(已在证据池的不重复计——循环的增量性可见) */
    public record RoundTrace(int round, String query, String verdict, String gap, List<String> newHits) {}

    public record MultiHopResult(String question, int totalRounds, boolean sufficient,
                                 List<RoundTrace> rounds, List<String> finalSources) {}

    public MultiHopResult answer(String question) {
        // 证据池用 LinkedHashSet:同一文档两轮都命中只留一份,且保持"先来后到"的收集顺序——
        // 顺序确定,输出才能逐字复现
        Set<Document> gathered = new LinkedHashSet<>();
        List<RoundTrace> traces = new ArrayList<>();
        String currentQuery = question;
        boolean sufficient = false;

        for (int round = 1; round <= MAX_ITERATIONS; round++) {
            // ① 检索:真实向量检索(SimpleVectorStore,余弦降序)——每一跳都是真查,不是剧本摆拍
            List<Document> hits = kbStore.similaritySearch(
                    SearchRequest.builder().query(currentQuery).topK(TOP_K).build());
            List<String> newTitles = new ArrayList<>();
            for (Document d : hits) {
                if (gathered.add(d)) {
                    newTitles.add((String) d.getMetadata().get("title"));
                }
            }

            // ② 判定:证据池够不够回答问题(桩判"有没有具体数值上限";真实系统由 LLM 判语义缺口)
            String verdictText = judge.call(new Prompt(
                    "问题:" + question + "\n已有信息:" + joined(gathered)))
                    .getResult().getOutput().getText();

            if (verdictText.startsWith("SUFFICIENT")) {
                traces.add(new RoundTrace(round, currentQuery, "SUFFICIENT", "", newTitles));
                sufficient = true;
                break;
            }
            // ③ 反思:提取缺口 → 生成定向检索 Query(桩回"北京…"罐头;真实系统由 LLM
            //    结合上下文推断城市,无城市线索时应反问用户转 HITL,不是瞎猜)
            String gap = verdictText.substring("INSUFFICIENT::".length());
            traces.add(new RoundTrace(round, currentQuery, "INSUFFICIENT", gap, newTitles));
            currentQuery = rewriter.call(new Prompt(gap))
                    .getResult().getOutput().getText();
        }

        // 轮次耗尽仍不够:finalSources 只装已收集的证据,真实系统在此如实回答"信息不足"并转人工
        List<String> sources = new ArrayList<>();
        for (Document d : gathered) {
            sources.add((String) d.getMetadata().get("title"));
        }
        return new MultiHopResult(question, traces.size(), sufficient, traces, sources);
    }

    /** 证据池拼成判定桩的输入:标题拼接即可(桩判的是"有没有数值上限",真实系统喂全文) */
    private String joined(Set<Document> gathered) {
        StringBuilder sb = new StringBuilder();
        for (Document d : gathered) {
            sb.append(d.getText()).append(" ");
        }
        return sb.toString().trim();
    }
}
```

```java
// test/test144/controller/MultiHopController.java —— 场景三 HTTP 面:一次问答,看循环走了几轮、每轮捞到什么
package test.test144.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test144.service.MultiHopService;

@RestController
@RequestMapping("/test144")
public class MultiHopController {

    private final MultiHopService multiHop;

    public MultiHopController(MultiHopService multiHop) {
        this.multiHop = multiHop;
    }

    @GetMapping("/kb/answer")
    public MultiHopService.MultiHopResult answer(@RequestParam String q) {
        return multiHop.answer(q);
    }
}
```

✅ **跑一下**：

```bash
# 一条规则题,看循环走了几轮、每轮捞到什么、缺口怎么变成新查询
curl -s -G "http://localhost:$PORT/test144/kb/answer" --data-urlencode "q=新员工入职,社保缴存基数按什么标准执行"
```

预期输出（一行逐字对照）：

```
{"question":"新员工入职,社保缴存基数按什么标准执行","totalRounds":2,"sufficient":true,"rounds":[{"round":1,"query":"新员工入职,社保缴存基数按什么标准执行","verdict":"INSUFFICIENT","gap":"缺具体城市的缴存上限标准","newHits":["新员工入职办理流程","社保缴存基数核定规则"]},{"round":2,"query":"北京 社保缴存基数上限标准","verdict":"SUFFICIENT","gap":"","newHits":["北京2026年度缴存基数上下限表","上海2026年度缴存基数上下限表"]}],"finalSources":["新员工入职办理流程","社保缴存基数核定规则","北京2026年度缴存基数上下限表","上海2026年度缴存基数上下限表"]}
```

**怎么读这条输出**：第 1 轮 newHits 是入职流程页 + 基数核定规则页——都是跳板文档，没有一个数字，判定 INSUFFICIENT 并给出缺口文案；第 2 轮的 query 已经是改写桩给的"北京 社保缴存基数上限标准"，捞到两张城市上限表（北京表带 36600 元，判定即过；上海表占满了 topK=2 的另一个名额——真实系统由精排（07 篇）或生成端决定用哪张），SUFFICIENT，循环在 totalRounds=2 收束；finalSources 保持收集顺序（LinkedHashSet 去重保序）。真实系统的判定与改写都是 LLM 调用（桩各回固定文本），判定准确率以实际运行为准。失败排查：totalRounds=3 且 sufficient=false → 轮次耗尽，第 2 轮没捞到带数值的文档——语料或判定规则被改过，恢复原文件；一轮就 SUFFICIENT → 证据池第一轮就捞到了城市表（topK 被调大），恢复 TOP_K=2。

**场景四：客服平台·自适应深度路由——寒暄零检索、事实单跳、分析两轮（§5.2）**

先看这张图：分类是一次净增的 LLM 调用，四个档位中三个要碰检索面，分类失败走降级。

```mermaid
sequenceDiagram
    participant C as 调用方
    participant R as AdaptiveRouterService
    participant K as 分类桩（LLM 位）
    participant V as csStore（真实检索）

    C->>R: GET /route/answer?q=问句
    R->>K: 分类（每请求净增的一次 LLM 调用,§5.2 成本账）
    K-->>R: 枚举词（CHITCHAT/SIMPLE/ANALYTICAL）
    alt CHITCHAT（寒暄）
        R-->>C: 零检索直答,rounds=0
    else SIMPLE（单跳事实）
        R->>V: 检索 topK=2（阈值 0.3 挡噪声）
        R-->>C: rounds=1
    else ANALYTICAL（对比分析）
        R->>V: 第 1 轮检索（原查询）
        R->>V: 第 2 轮检索（规划的扩展词）
        R-->>C: 合并按 docId 去重,rounds=2
    else 分类失败（桩回非法枚举 UNSURE）
        Note over R: valueOf 抛 IllegalArgumentException → 降级走 SIMPLE（宁多检索不漏检,§5.2）
        R->>V: 降级后照常单跳检索
        R-->>C: level=SIMPLE,downgraded=true
    end
```

**业务现场**：客服问句结构极度偏斜——大量寒暄（"你好,在吗"）与单跳事实（"退货政策适用于定制商品吗"），少数对比分析（"对比一下退货政策和发票开具时效,为什么"）。**痛点**（§5.3 成本表的现场版）：全部走同一条重管线，寒暄也检索、单跳也深挖——钱和延迟都花在"能背出来的答案"上；全走轻管线，复杂问又深度不足。**落点**：§5.2 路由器——一级分类定档位，switch 分发：CHITCHAT 零检索直答、SIMPLE 单跳、ANALYTICAL 两轮深检索（MULTI_HOP 档属知识图谱管线，见 05 篇，不在客服路由内）。**设计要点——降级路径是判据不是补丁**（§5.2 成本账三条判据之一）：分类输出不是合法枚举时（valueOf 抛 IllegalArgumentException——真实 LLM 偶发输出不干净，demo 用「!!」前缀模拟），默认走中档 SIMPLE——**宁多检索不漏检**，漏检的代价（答错）远高于多检索一次。

```java
// test/test144/stub/ClassifyStubChatModel.java —— 场景四路由分类桩:只覆写 ChatModel 唯一 abstract 的 call(Prompt)
// (javap 实证:ChatModel 接口唯一 abstract 方法是 call(Prompt),其余全 default——覆写一个方法即得可注入的 ChatModel)
package test.test144.stub;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

/**
 * 真实系统的分类器是一级 LLM 调用(正文 §5.2:输出 CHITCHAT/SIMPLE/MULTI_HOP/ANALYTICAL 枚举词);
 * 桩用"问句里的可识别信号"回固定枚举词,分类口径确定、可逐字复现。
 * 判定规则与真实 LLM 的映射:寒暄词 → CHITCHAT;对比/因果词 → ANALYTICAL;其余 → SIMPLE——
 * 真实系统的误分形态(该深不深/该浅不浅)由评估集回归兜住(§7),桩固定回正确答案,
 * 所以本 demo 验证的是"路由器怎么分发",不是"分类器准不准"。
 */
@Component
public class ClassifyStubChatModel implements ChatModel {

    @Override
    public ChatResponse call(Prompt prompt) {
        String question = prompt.getInstructions().get(0).getText();
        // 「!!」前缀 = 演示"分类失败"的开关:桩回一个不在枚举里的词,模拟真实 LLM
        // 偶发输出不合法枚举——路由器必须接住 valueOf 抛出的异常并降级(§5.2 降级路径判据)
        if (question.startsWith("!!")) {
            return canned("UNSURE");
        }
        // 寒暄信号 → 不检索(检索是花钱的动作,寒暄检索一次都是浪费,§5.1 L1 档)
        if (question.contains("你好") || question.contains("在吗") || question.contains("谢谢")) {
            return canned("CHITCHAT");
        }
        // 对比/因果信号 → 综合分析,要多轮深检索(§5.1 L4 档)
        if (question.contains("对比") || question.contains("区别") || question.contains("为什么")) {
            return canned("ANALYTICAL");
        }
        // 其余一律单跳事实问句(§5.1 L2 档:占真实客服流量的大头)
        return canned("SIMPLE");
    }

    /** 罐头构造:Generation(AssistantMessage) 与 ChatResponse(List) 均为 javap 实证的公开构造器 */
    private ChatResponse canned(String verdict) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(verdict))));
    }
}
```

```java
// test/test144/service/AdaptiveRouterService.java —— 场景四:客服自适应深度路由——简单问直答、事实问单跳、分析问深检索(正文 §5.2)
package test.test144.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.stereotype.Service;

import test.test144.stub.ClassifyStubChatModel;

@Service
public class AdaptiveRouterService {

    private static final int TOP_K = 2;

    /**
     * ANALYTICAL 深管线的第二轮检索词:真实系统由 LLM 规划(§4.1"用什么工具检索什么 Query"),
     * demo 固定这条扩展词,让"深检索 = 多轮检索"的结构确定可复现;全量反思循环形态见场景三。
     */
    private static final String ANALYTICAL_FOLLOWUP = "退货 发票 配送 时限 政策";

    private final SimpleVectorStore csStore;
    private final ClassifyStubChatModel classifier;

    public AdaptiveRouterService(SimpleVectorStore csStore, ClassifyStubChatModel classifier) {
        this.csStore = csStore;
        this.classifier = classifier;
    }

    public record Hit(String docId, String title, double score) {}

    /** level = 最终路由档位;downgraded = 是否走了降级路径(§5.2:分类失败宁可多检索,不漏检) */
    public record RouteResult(String question, String level, boolean downgraded, int rounds,
                              String answer, List<Hit> hits) {}

    public RouteResult route(String question) {
        // ① 分类:一级 LLM 调用(桩回固定枚举词)——它是每个请求净增的一次调用(§5.2 成本账)
        String token = classifier.call(new Prompt(question))
                .getResult().getOutput().getText().trim();

        // ② 降级路径(§5.2 判据一):输出不是合法枚举时,默认走中档路由 SIMPLE——
        //    漏检的代价(答错)远高于多检索一次的代价
        Level level;
        boolean downgraded = false;
        try {
            level = Level.valueOf(token);
        } catch (IllegalArgumentException ex) {
            level = Level.SIMPLE;
            downgraded = true;
        }

        // ③ 按档位分发:寒暄零检索直答;单跳一次检索;分析问两轮深检索
        return switch (level) {
            case CHITCHAT -> new RouteResult(question, "CHITCHAT", false, 0,
                    "您好,我是知识库助手:退货、发票、物流的问题都可以直接问我。", List.of());
            case SIMPLE -> simpleRoute(question, downgraded);
            case ANALYTICAL -> deepRoute(question);
        };
    }

    /** 单跳:一次向量检索拿证据,答案由真实 LLM 生成(demo 回形态说明,零真实推理) */
    private RouteResult simpleRoute(String question, boolean downgraded) {
        List<Hit> hits = search(question);
        return new RouteResult(question, "SIMPLE", downgraded, 1,
                "【形态演示】已检索 " + hits.size() + " 份资料——真实系统由 LLM 基于资料生成答案。", hits);
    }

    /** 深检索:两轮固定检索(原查询 + 规划的扩展查询),证据合并去重——"多轮"的结构化最小形态 */
    private RouteResult deepRoute(String question) {
        // 去重键 = docId:同一文档两轮分数必然不同,record 整体判等会漏——按业务身份去重,
        // 分数保留首轮(原查询)的,扩展查询只补"新文档"
        Map<String, Hit> merged = new LinkedHashMap<>();
        for (Hit h : search(question)) {
            merged.putIfAbsent(h.docId(), h);
        }
        for (Hit h : search(ANALYTICAL_FOLLOWUP)) {
            merged.putIfAbsent(h.docId(), h);
        }
        List<Hit> hits = new ArrayList<>(merged.values());
        return new RouteResult(question, "ANALYTICAL", false, 2,
                "【形态演示】已两轮检索 " + hits.size() + " 份资料——真实系统由 Agentic RAG 反思循环接管(见场景三)。", hits);
    }

    /** LinkedHashSet 按分数降序传入,合并天然保序;阈值 0.3 挡噪声地板(完全无关的文档不进证据) */
    private List<Hit> search(String q) {
        List<Document> docs = csStore.similaritySearch(SearchRequest.builder()
                .query(q).topK(TOP_K).similarityThreshold(0.3).build());
        List<Hit> hits = new ArrayList<>();
        for (Document d : docs) {
            double score = d.getScore() != null ? d.getScore() : 0.0;
            hits.add(new Hit(d.getId(), (String) d.getMetadata().get("title"), round4(score)));
        }
        return hits;
    }

    /** 与 §5.1 四档分类对齐:demo 用三档(MULTI_HOP 属知识图谱管线,见 05 篇,不在客服路由内) */
    private enum Level {
        CHITCHAT, SIMPLE, ANALYTICAL
    }

    private double round4(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }
}
```

```java
// test/test144/controller/RouteController.java —— 场景四 HTTP 面:四种问句打同一个端点,看路由怎么分发
package test.test144.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test144.service.AdaptiveRouterService;

@RestController
@RequestMapping("/test144")
public class RouteController {

    private final AdaptiveRouterService router;

    public RouteController(AdaptiveRouterService router) {
        this.router = router;
    }

    @GetMapping("/route/answer")
    public AdaptiveRouterService.RouteResult answer(@RequestParam String q) {
        return router.route(q);
    }
}
```

✅ **跑一下**（四问打同一个端点，看分发）：

```bash
# 1) 寒暄:应零检索直答
curl -s -G "http://localhost:$PORT/test144/route/answer" --data-urlencode "q=你好,在吗"
# 2) 单跳事实:应一轮检索命中退货政策
curl -s -G "http://localhost:$PORT/test144/route/answer" --data-urlencode "q=退货政策适用于定制商品吗"
# 3) 对比分析:应两轮深检索,合并去重
curl -s -G "http://localhost:$PORT/test144/route/answer" --data-urlencode "q=对比一下退货政策和发票开具时效,为什么"
# 4) 分类失败模拟:!! 前缀让桩回非法枚举,应降级 SIMPLE 且 downgraded=true
curl -s -G "http://localhost:$PORT/test144/route/answer" --data-urlencode "q=!!退货政策适用于定制商品吗"
```

预期输出（四行逐字对照，顺序对应四条 curl）：

```
{"question":"你好,在吗","level":"CHITCHAT","downgraded":false,"rounds":0,"answer":"您好,我是知识库助手:退货、发票、物流的问题都可以直接问我。","hits":[]}
{"question":"退货政策适用于定制商品吗","level":"SIMPLE","downgraded":false,"rounds":1,"answer":"【形态演示】已检索 1 份资料——真实系统由 LLM 基于资料生成答案。","hits":[{"docId":"C1","title":"退货政策","score":0.7029}]}
{"question":"对比一下退货政策和发票开具时效,为什么","level":"ANALYTICAL","downgraded":false,"rounds":2,"answer":"【形态演示】已两轮检索 3 份资料——真实系统由 Agentic RAG 反思循环接管(见场景三)。","hits":[{"docId":"C2","title":"发票开具规则","score":0.7448},{"docId":"C1","title":"退货政策","score":0.6759},{"docId":"C3","title":"物流配送说明","score":0.5286}]}
{"question":"!!退货政策适用于定制商品吗","level":"SIMPLE","downgraded":true,"rounds":1,"answer":"【形态演示】已检索 1 份资料——真实系统由 LLM 基于资料生成答案。","hits":[{"docId":"C1","title":"退货政策","score":0.734}]}
```

**怎么读这四条输出**：①寒暄 rounds=0，检索面零次——检索是花钱的动作，寒暄一次都不该花（§5.1 L1 档）；②单跳事实 rounds=1，C1 0.7029——阈值 0.3 挡掉了发票/物流的噪声文档，所以只报 1 份；③分析题 rounds=2，原查询与规划的扩展词各检索一轮，合并按 docId 去重（发票规则两轮都命中只留首轮高分）得 3 份；④「!!」前缀触发分类失败 → level=SIMPLE + downgraded=true，检索面与第 ② 问同构——**降级不是次品，是"宁可多检索"的兜底**。分类桩回固定枚举，demo 验证的是**分发机制**；真实分类器的误分形态（该深不深/该浅不浅）由评估集回归兜住，以实际运行为准。失败排查：第 ④ 问 downgraded=false → 问句的「!!」前缀被空格破坏，桩没走失败分支；第 ③ 问 rounds=1 → 问句里没有"对比/区别/为什么"，走了 SIMPLE 分支。

**场景五：工单平台运营·检索质量台账——评估三指标的采集前置（§7.1）**

**业务现场**：平台运营要回答"检索质量怎么样"，合规要回答"这条答案援引了什么"——两类问题指向同一份缺失的数据：每次检索的命中明细、走了哪条路、深度几轮。**痛点**：没有台账，§7.1 的三个指标（检索召回率/上下文精度/答案忠实度）全是悬空概念——召回率要对"每次检索捞到了什么"算，精度要对"每次送进上下文的是哪几篇、分数多少"算，事后补数据等于没有数据。**落点**：在援引入口加一条旁路记账——业务响应照常返回，台账同一次调用落一条：路档、轮次、最高分命中文档与分数。**设计要点——记账粒度决定台账价值**：只记"检索过"一个布尔，排查时什么都推不出来；记到 level/rounds/topTitle/topScore 四个字段，降级请求（场景四第 ④ 问同类）在台账里一眼可见，§7.2 调优能按档位分桶。寒暄直答没有检索面，topTitle/topScore 双 null——**null 本身就是信息**（"这一问没花检索的钱"）。

```java
// test/test144/service/TicketLedgerService.java —— 场景五:工单知识援引——检索质量台账(正文 §7 评估三指标的采集前置)
package test.test144.service;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Service;

import test.test144.service.AdaptiveRouterService.RouteResult;

@Service
public class TicketLedgerService {

    /**
     * 台账 = §7 三指标(召回率/上下文精度/忠实度)的原始数据源:没有每次检索的
     * "走了哪条路、深度几轮、命中文档与分数",三个指标全都无从计算——先有台账,才有评估。
     * CopyOnWriteArrayList + AtomicLong:台账被并发追加、低频全量读——写少读多的快照语义,
     * 加锁不如换容器(读时复制,追加不阻塞读)。
     */
    private final CopyOnWriteArrayList<LedgerEntry> ledger = new CopyOnWriteArrayList<>();
    private final AtomicLong seq = new AtomicLong();

    private final AdaptiveRouterService router;

    public TicketLedgerService(AdaptiveRouterService router) {
        this.router = router;
    }

    /** 单条台账:topTitle/topScore 记"检索面最高分命中文档"——寒暄直答没有检索面,两字段为 null */
    public record LedgerEntry(long seq, String question, String level, boolean downgraded,
                              int rounds, String topTitle, Double topScore) {}

    public record LedgerResponse(long total, List<LedgerEntry> entries) {}

    /** 援引一次知识库:走完整路由 + 检索,并落一条台账——业务响应与质量记账同一次调用完成 */
    public RouteResult answer(String question) {
        RouteResult result = router.route(question);
        String topTitle = result.hits().isEmpty() ? null : result.hits().get(0).title();
        Double topScore = result.hits().isEmpty() ? null : result.hits().get(0).score();
        ledger.add(new LedgerEntry(seq.incrementAndGet(), question, result.level(),
                result.downgraded(), result.rounds(), topTitle, topScore));
        return result;
    }

    /** 台账出口:审计与调优都从这里读数(真实系统落库/进指标系统,demo 内存快照) */
    public LedgerResponse getLedger() {
        return new LedgerResponse(ledger.size(), List.copyOf(ledger));
    }
}
```

```java
// test/test144/controller/TicketLedgerController.java —— 场景五 HTTP 面:援引入口 + 台账出口,记账与读数分开
package test.test144.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test144.service.AdaptiveRouterService;
import test.test144.service.TicketLedgerService;

@RestController
@RequestMapping("/test144")
public class TicketLedgerController {

    private final TicketLedgerService ticketLedger;

    public TicketLedgerController(TicketLedgerService ticketLedger) {
        this.ticketLedger = ticketLedger;
    }

    /** 援引:正常回答工单问题,同时落一条台账(调用方无感知——记账是旁路,不挡业务) */
    @GetMapping("/ticket/answer")
    public AdaptiveRouterService.RouteResult answer(@RequestParam String q) {
        return ticketLedger.answer(q);
    }

    /** 台账:审计与调优从这里读数;重启即清零(demo 内存台账,真实系统落库) */
    @GetMapping("/ticket/ledger")
    public TicketLedgerService.LedgerResponse ledger() {
        return ticketLedger.getLedger();
    }
}
```

✅ **跑一下**（三笔援引，然后读台账）：

```bash
# 1)~3) 三笔援引:寒暄/单跳/分析各一笔,台账同步落三条
curl -s -G "http://localhost:$PORT/test144/ticket/answer" --data-urlencode "q=你好,在吗"
curl -s -G "http://localhost:$PORT/test144/ticket/answer" --data-urlencode "q=发票抬头错了怎么办"
curl -s -G "http://localhost:$PORT/test144/ticket/answer" --data-urlencode "q=对比退货政策和发票开具时效,为什么"
# 4) 读台账:三笔援引的完整质量记录
curl -s "http://localhost:$PORT/test144/ticket/ledger"
```

预期输出（前三行对应三笔援引，第四行是台账）：

```
{"question":"你好,在吗","level":"CHITCHAT","downgraded":false,"rounds":0,"answer":"您好,我是知识库助手:退货、发票、物流的问题都可以直接问我。","hits":[]}
{"question":"发票抬头错了怎么办","level":"SIMPLE","downgraded":false,"rounds":1,"answer":"【形态演示】已检索 1 份资料——真实系统由 LLM 基于资料生成答案。","hits":[{"docId":"C2","title":"发票开具规则","score":0.8982}]}
{"question":"对比退货政策和发票开具时效,为什么","level":"ANALYTICAL","downgraded":false,"rounds":2,"answer":"【形态演示】已两轮检索 3 份资料——真实系统由 Agentic RAG 反思循环接管(见场景三)。","hits":[{"docId":"C2","title":"发票开具规则","score":0.7331},{"docId":"C1","title":"退货政策","score":0.6421},{"docId":"C3","title":"物流配送说明","score":0.5286}]}
{"total":3,"entries":[{"seq":1,"question":"你好,在吗","level":"CHITCHAT","downgraded":false,"rounds":0,"topTitle":null,"topScore":null},{"seq":2,"question":"发票抬头错了怎么办","level":"SIMPLE","downgraded":false,"rounds":1,"topTitle":"发票开具规则","topScore":0.8982},{"seq":3,"question":"对比退货政策和发票开具时效,为什么","level":"ANALYTICAL","downgraded":false,"rounds":2,"topTitle":"发票开具规则","topScore":0.7331}]}
```

**怎么读这四行输出**：前三行是业务响应（与场景四同构），第四行台账与三笔援引一一对应：seq 自增；第 1 条寒暄 topTitle/topScore 双 null（检索面零次）；第 2 条单跳 C2 0.8982；第 3 条分析 rounds=2、C2 0.7331（两轮合并后的最高分）。台账与业务响应同一次调用产生——**记账是旁路，不挡业务**。demo 台账在内存、重启清零；真实系统落库/进指标系统，§7.1 三指标的分子分母都从这里出。失败排查：ledger 的 total=0 → 台账只记 /ticket/answer 的调用，/route/answer 不记账（两个入口的分工就是这么设计的）；seq 不从 1 开始 → 之前打过援引，重启工程清零重跑。

❓ **一问自查**：五个场景各自拧的"唯一的旋钮"是什么？（判据：场景一是**融合的输入口径**——两路原始分不可通约（余弦 0.716622 vs 次数 8.0），RRF 只吃排名，k=60 把排名差一位压到 0.000264；场景二是**阈值线**——同库同线，0.8228 拒、0.9125 收，改写改变的是"能不能进上下文"；场景三是**终止条件三件套**——充分判定/轮次上限 3/耗尽如实报告，缺轮次上限就是无闸烧钱；场景四是**降级路径**——分类失败默认走中档 SIMPLE，宁多检索不漏检；场景五是**记账粒度**——level/rounds/topTitle/topScore 四字段，降级与零检索在台账里一眼可见。五个旋钮共同的工程前提：检索链的真实与判定环节的桩分得清清楚楚——机制验证交给确定性桩，效果验证交给 §7 的评估三指标。）

## 变更史

- **2026-11-17 企业级应用场景补充**：新增 §10 企业级应用场景（15 行行业速查总表 + 5 个重点场景 test144 demo 工程〔包根 test.test144，Boot 单工程一次冷启 12 curl 全实跑——场景一法务双路召回 RRF 融合：语义型查询两路共识（L3 双路第一 rrfScore 0.032787）+ 编号型查询排名互换（L1/L3 融合分同为 0.031754 的 RRF 对称性实证、平局按 docId 升序破）；场景二医疗查询改写：口语问 0.8228 **检索得到但不过 0.88 阈值线**（检索得到 ≠ 准许使用）、改写后 0.9125 过线——改写前后同线不同命；场景三企业知识库多跳反思循环：第 1 轮捞到跳板文档（流程页 + 规则页无数值）→ 判定桩 INSUFFICIENT + 缺口 → 改写桩定向「北京 社保缴存基数上限标准」→ 第 2 轮捞到城市上限表（36600 元数值进证据池）→ SUFFICIENT，totalRounds=2、MAX_ITERATIONS=3 终止条件；场景四自适应深度路由四问对照：寒暄 rounds=0 零检索 / 单跳 rounds=1 命中 C1 0.7029（阈值 0.3 挡噪声）/ 对比 rounds=2 合并按 docId 去重 3 份 / 「!!」前缀模拟分类失败 UNSURE → valueOf 降级 SIMPLE downgraded=true 宁多检索不漏检；场景五检索质量台账：三笔援引按 level/rounds/topTitle/topScore 四字段落账、寒暄双 null 即"零检索面"、台账为 §7.1 三指标的采集前置〕；零真实 LLM/嵌入、零编造模型回复：TopicEmbeddingModel 桩只实现 EmbeddingModel 双 abstract = call(EmbeddingRequest) + embed(Document)（javap 实证，spring-ai-model 2.0.0），四域词表 36 维 + 二元组哈希兜底 + L2 归一化确定性映射，检索链（SimpleVectorStore 余弦相似度/降序/`>=` 阈值判据，sources 实证）真实可复现，三个 LLM 位桩（分类/改写/充分性）只覆写 ChatModel.call(Prompt) 唯一 abstract 回固定判定文本；pom+yaml+17 个 java 共 19 个源码块 + 1 目录树 + 2 时序图 + 5 curl 块 + 5 输出块与 /tmp/test144 盘上文件、outs/ 实跑记录程序化逐字节 diff 全 MATCH，两次冷启动（端口 61067/61095）12 条输出逐字节一致；铁律 0 javap 补充实证：EmbeddingModel 双 abstract、EmbeddingRequest(List,Options)/EmbeddingResponse(List)/Embedding(float[],Integer) 构造器、SimpleVectorStore.builder(EmbeddingModel) 唯一构建入口 + similaritySearch 公开在 AbstractObservationVectorStore（`>=` 判据 sources L157）、SearchRequest.Builder（query/topK/similarityThreshold/build）、Document(String id,String text,Map) 三参构造器（id 固定保证输出跨重启确定）、ChatModel 唯一 abstract=call(Prompt)、Prompt(String)/getInstructions()、Message.getText() 经 Content、ChatResponse(List)/Generation(AssistantMessage)/AssistantMessage(String)（spring-ai-model/commons 2.0.0 全实证）；插入位置 = §9 本章总结（含下一篇行与篇尾导航块）之后篇尾新建 §10 + 变更史，§6/§7/§8/§9 零顺移，篇内零 §10 自引（grep 核实），全库外部对本篇数值锚经逐处清点 = §2×6/§3×3/§3.5×7/§4×3/§4.4×1/§5.2×1/§7×5 全部落插入点之前零受累（预研所记 §6/§9/§9.3 指向本篇的锚经复核不存在，其中"本篇 §9"一处系 06-向量数据库选型自引其自身）；结构自检 0 发现 + mermaid 全夹 174 块 0 阻断、本节新增 2 时序图 mermaid.parse 全过 + 篇尾补建变更史。）
- **2026-11-18 夹级全量质量审计（编译级）**：全夹 20 篇 java 代码块以「本地 Maven 仓库全量 classpath（Boot 4.1 + Spring AI 2.0.0 全家族 jar）按 package 声明落盘后整体 javac」逐篇复验，本篇唯一问题为 `AnswerWithEvidence` 依赖未定义的 `ImageStore`。修法：在组件内声明 `public interface ImageStore { byte[] get(String imageKey); }` 最小契约（概念代码自洽——演示块不能引用不存在的类），类头注释同步改为「概念代码：生产态换你的 OSS/MinIO 客户端」。复验本篇 28 个 java 块 javac 0 错误。
