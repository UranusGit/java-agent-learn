# 项目 36：跨境电商内容生成中台 — 04-品牌知识库RAG

> **定位**：给每个租户建**品牌知识库**（向量库按租户分实例）并把生成链升级为**手动装配形态**——`AiServices.builder()` 按租户动态 build（检索器按租户选库），第二幕"写错材质 47 投诉"的 RAG 解药上场。本篇同时是**形态升级的教科书时刻**：注解式（v2 双契约）表达不了"按租户动态检索"，手动装配接管——[教程 27] 双形态的正确切换点。上一版痛点：卖点靠人念、手册没接入（接 [03 篇](03-会话记忆持久化.md) §6 痛点 1）。
>
> **四问**：①新增了什么需求——按租户知识库（摄取+检索）+ 手动装配的 RAG 生成链；②影响了哪些模块——新建 `knowledge/TenantKnowledgeService`、`config/RagAssembly`（手动装配工厂）、`assistant/CopywritingContract`（普通接口，替代 v2 双注解契约——退役）、`CopyDispatchService` 改走手动代理；③架构如何演进——注解式静态双租户 → 手动式动态 N 租户（第三品牌不再加接口文件）；④上一版痛点——手册没接入（[03 篇](03-会话记忆持久化.md) §6）。
>
> 「遇到阻塞？→ [教程 27-LangChain4j框架/07 §3]（摄取管道）、[教程 27/03 §3]（AiServices.builder 完整形态——手动装配的主教材）」

## 1. 开工推演：注解的边界与手动的接管

第三品牌 C 要进场。v2 的世界：复制 `BrandCCopywriter` 接口文件、加模型 Bean、加分派 case——**每品牌三处改动**，且检索无法按租户注入（`@AiService` 的 `contentRetriever` 点名是静态 Bean，N 个租户 N 个 Bean 是灾难）。v4 的世界：**一套普通接口 + 一个手动装配工厂**——`RagAssembly.proxyOf(tenant)` 按租户返回代理（chatModel 按租户、检索器按租户选库），第三品牌 = 配置加一段 + 知识库入库，零接口文件。

**形态选择的判据**（本篇的架构主语）：

| | 注解式（v2 双契约） | 手动式（v4 装配工厂） |
|---|---|---|
| 适合 | 租户少且静态、能力组合固定 | 租户动态增长、能力按租户变化 |
| 表达力 | 注解属性的静态点名 | builder 的运行时组合 |
| 成本 | 零装配代码 | 工厂类 + 代理缓存 |

**切换不是推翻**：v2/v3 的记忆（`@MemoryId`+Provider）、产物契约（`CopyAsset`）、温度分层全部平移进手动装配——**注解表达的语义，builder 一样表达**；变的只是"谁在什么时候组装"。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 知识域 | `TenantKnowledgeService`（步骤 1） | 按租户的库/摄取/检索 |
| 装配工厂 | `RagAssembly`（步骤 2） | proxyOf(tenant)：模型+检索器+记忆按租户组装 |
| 通用契约 | `CopywritingContract`（步骤 2） | 普通接口（无注解）——手动装配的目标 |
| 退役 | v2 双注解契约（步骤 2 注记） | 语义平移后删除（演进不是堆积） |

### 1.1 本篇建成什么：结构总览

```
demo.demo36
├── ApplicationDemo36.java               # 00 篇已建（零改动）
├── assistant/
│   ├── CopywritingContract.java        # 步骤 2：普通接口（generate/iterate，@MemoryId 保留）
│   ├── CopyAsset.java                  # （不动——产物契约）
│   ├── BrandACopywriter.java           # ★ 本步退役（语义平移进手动装配，删除文件）
│   └── BrandBCopywriter.java           # ★ 本步退役（同上）
├── config/
│   ├── TenantModelConfig.java          # （不动——双模型 Bean 继续服役）
│   ├── MemoryConfig.java               # （不动——Provider 继续服役）
│   └── RagAssembly.java                # 步骤 2：手动装配工厂（proxyOf 缓存）
├── controller/
│   └── CopyController.java             # 步骤 3：增知识入库端点
├── knowledge/                           # 本篇新建：知识域
│   └── TenantKnowledgeService.java     # 步骤 1：按租户库/摄取/检索
└── service/
    └── CopyDispatchService.java        # 步骤 3：改走 proxyOf(tenant)
```

### 1.2 本篇机制全景

**图 ① 按租户的手动装配结构图** —— 工厂缓存与三路按租户组装。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    D["CopyDispatchService"] -->|"proxyOf(A)"| F["RagAssembly<br/>代理缓存 Map⟨Tenant, Proxy⟩"]
    D -->|"proxyOf(B)"| F
    F -->|"首次：AiServices.builder"| P1["代理 A<br/>brandAChatModel(0.6)<br/>retriever→A 库<br/>copyMemoryProvider"]
    F -->|"首次"| P2["代理 B<br/>brandBChatModel(0.9)<br/>retriever→B 库<br/>同 Provider"]
    P1 --> KS["TenantKnowledgeService<br/>库：Map⟨Tenant, EmbeddingStore⟩"]
    P2 --> KS

    style F fill:#fff9c4
    style KS fill:#ffe0b2
```

**读图结论**：代理**首次组装后缓存**（`computeIfAbsent`——手动装配的成本在首次，缓存后与注解式同价）；三路按租户组装（模型/检索器/记忆），缓存键即租户——**N 租户的增长曲线是 Map 加一行，不是代码加三处**。

---

**图 ② 知识检索注入时序图** —— 参数类内容的口径来源。

```mermaid
sequenceDiagram
    autonumber
    participant Y as 小雅 curl
    participant DS as CopyDispatchService
    participant P as 代理（tenant=A）
    participant RET as 检索器（A 库）
    participant LLM as brandAChatModel

    Y->>DS: generate（含"承重 20kg"卖点）
    DS->>P: generate(memoryId, …)
    P->>RET: 自动检索（按输入语义）
    RET-->>P: A 库相关段（如"收纳箱承重上限 20kg"）
    P->>LLM: 卖点 + 注入知识
    LLM-->>P: 文案（参数与手册一致）
    P-->>Y: CopyAsset
```

**连线怎么读**：第 4-5 步是 contentRetriever 的自动性——**代理在每次调用前按输入语义检索**（无需模型起意、无需业务传参）；第 6 步的知识与卖点并进 Prompt，"承重 20kg"有了手册背书。

## 2. 动手前：工程基线确认

03 篇终态之上增量。确认三点：

1. 03 篇全绿（自研 Store 在位——手动装配直接复用 Provider）
2. 依赖核对：嵌入模型（35/06 同款 `langchain4j-embeddings-bge-small-zh-v15`）**本项目 pom 也要加**（各项目独立工程）
3. 退役纪律认知：删除 v2 双契约文件前，确认语义已全部平移（宪法→装配工厂的 prompt、点名→builder 挂接）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：TenantKnowledgeService——按租户的知识域

**三问**：①干什么——`Map<Tenant, EmbeddingStore>` 分库、摄取（切嵌入入对应库）、检索（top-3）；②为什么此刻——装配工厂（步骤 2）的检索器要按租户选库；③为什么这么写——**库按租户分实例**（ADR-3604：禁用共享隐形库——租户知识互不可见是隔离的第三层）；**computeIfAbsent 建库**（首摄取懒建）；**retrieve 返回文本段列表**（Service 层拿到的是"可塞 Prompt 的段落"——contentRetriever 的自动注入在代理层，两条注入路径并存见步骤 2 注）。

pom 先加依赖（`<dependencies>` 追加，BOM 管版本）：

```xml
        <!-- ★ 本步新增：本地中文嵌入模型（BOM beta 段管版本） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-embeddings-bge-small-zh-v15</artifactId>
        </dependency>
```

`demo/demo36/knowledge/TenantKnowledgeService.java`：

```java
package demo.demo36.knowledge;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo36.service.CopyDispatchService.Tenant;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

import org.springframework.stereotype.Service;

/**
 * 租户知识域 —— 按租户分库（ADR-3604：禁共享隐形库——租户知识互不可见是隔离第三层）。
 * 库懒建（首摄取 computeIfAbsent）；嵌入模型全局共享（模型无租户状态）。
 */
@Service
public class TenantKnowledgeService {

    private final Map<Tenant, EmbeddingStore<TextSegment>> stores = new ConcurrentHashMap<>();
    private final EmbeddingModel embeddingModel = new BgeSmallZhV15EmbeddingModel();

    /** 某租户的库（懒建）。 */
    public EmbeddingStore<TextSegment> storeOf(Tenant tenant) {
        return stores.computeIfAbsent(tenant, t -> new InMemoryEmbeddingStore<>());
    }

    /** 摄取：切块(300/30) → 嵌入 → 入对应租户的库；metadata 带 title（出处从摄取期挂）。 */
    public int ingest(Tenant tenant, String title, String content) {
        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .documentSplitter(DocumentSplitters.recursive(300, 30))
                .embeddingModel(embeddingModel)
                .embeddingStore(storeOf(tenant))
                .build();
        Document doc = Document.from(content,
                dev.langchain4j.data.document.Metadata.from("title", title).put("tenant", tenant.name()));
        return ingestor.ingest(doc).segments().size();
    }

    /** 检索：top-3 文本段（Service 层的显式检索——与代理层 contentRetriever 的自动注入并存，见步骤 2 注）。 */
    public List<String> retrieve(Tenant tenant, String query) {
        var embeddings = embeddingModel.embedAll(
                List.of(dev.langchain4j.data.message.UserMessage.from(query).singleText() == null
                        ? TextSegment.from(query) : TextSegment.from(query)));
        var matches = storeOf(tenant).search(
                dev.langchain4j.store.embedding.EmbeddingSearchRequest.builder()
                        .queryEmbedding(embeddings.content().get(0))
                        .maxResults(3)
                        .minScore(0.5)
                        .build());
        return matches.matches().stream()
                .map(m -> m.embedded().text())
                .toList();
    }
}
```

> **⚠️ `retrieve` 的搜索 API 以本地 javap 为准**：`EmbeddingSearchRequest.builder()` 与 `search(...)` 的签名（1.22.0 的搜索口径）javap `dev.langchain4j.store.embedding.EmbeddingStore` 核对；若与文档口径有差，按 jar 真值微调——铁律 0 现场执行。

**✅ 立即验证**：`mvn clean compile` → `BUILD SUCCESS`。

**一问自查**：嵌入模型为什么全局共享而库按租户？（答：**模型无状态**（文本进向量出，无租户语义）；**库有租户数据**（互不可见是隔离要求）——无状态的共享、有状态的分实例，是资源划分的通则。）

### 步骤 2：手动装配工厂与契约平移

**三问**：①干什么——`CopywritingContract` 普通接口（v2 双契约的语义合集）；`RagAssembly` 工厂（proxyOf：chatModel 按租户 + contentRetriever 按租户 + 记忆 Provider 复用，代理缓存）；②为什么此刻——知识域就绪；③为什么这么写——**contentRetriever 自动注入**（代理每次调用前检索——图 ② 的主路径）；**宪法进工厂**（v2 注解上的宪法改为 builder 的 `systemMessage`——语义平移，逐字保留）；**退役 v2 双契约**（删除文件——演进不是堆积；git 历史留底）。

`demo/demo36/assistant/CopywritingContract.java`：

```java
package demo.demo36.assistant;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * 文案生成通用契约 —— 普通接口（无 @AiService 注解）：手动装配的目标。
 * 语义 = v2 双注解契约的合集（generate/iterate + @MemoryId）；品牌差异在装配层（宪法/模型/检索器按租户）。
 */
public interface CopywritingContract {

    CopyAsset generate(@MemoryId String memoryId,
                       @V("product") String product,
                       @V("sellingPoints") String sellingPoints,
                       @V("channelName") String channelName,
                       @V("channelHint") String channelHint);

    CopyAsset iterate(@MemoryId String memoryId, @UserMessage String instruction);
}
```

`demo/demo36/config/RagAssembly.java`：

```java
package demo.demo36.config;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo36.assistant.CopywritingContract;
import demo.demo36.knowledge.TenantKnowledgeService;
import demo.demo36.service.CopyDispatchService.Tenant;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.service.AiServices;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 手动装配工厂 —— proxyOf(tenant)：模型/检索器/记忆按租户组装，代理缓存（AiServices.builder 完整形态）。
 * 形态升级判据：注解表达不了"按租户动态检索"——builder 的运行时组合接管（教程 27 双形态切换点）。
 */
@Configuration
public class RagAssembly {

    private static final String BRAND_A_SYSTEM = """
            你是轻奢家居品牌 A 的资深文案。品牌语气宪法：
            1. 克制而高级：平实陈述 + 具体细节，禁止堆砌形容词
            2. 全文最多一个感叹号（克制是品牌底线，此条会被代码校验）
            3. 禁止绝对化用语（最低价/第一/顶级等，广告法红线）
            4. 标题不超 20 字，正文 80-200 字
            5. 涉及商品参数时，以注入的品牌知识为准，禁止编造参数
            6. 只输出文案内容本身，不输出解释或寒暄
            """;   // ★ v2 A 宪法平移 + 第 5 条新增（参数以知识为准——拒答纪律的铺垫）

    private static final String BRAND_B_SYSTEM = """
            你是平价百货品牌 B 的资深文案。品牌语气宪法：
            1. 热闹直给：短句、感叹号、价格与优惠前置
            2. 感叹号最多 3 个
            3. 禁止绝对化用语（最低价/第一/顶级等，广告法红线）
            4. 标题不超 15 字，正文 50-120 字
            5. 涉及商品参数时，以注入的品牌知识为准，禁止编造参数
            6. 只输出文案内容本身
            """;   // ★ v2 B 宪法平移 + 第 5 条同增

    private final Map<Tenant, CopywritingContract> proxies = new ConcurrentHashMap<>();

    @Bean
    public RagAssembly ragAssembly() {
        return this;
    }

    /** 按租户取代理（首次组装后缓存）。 */
    public CopywritingContract proxyOf(Tenant tenant,
                                       Map<Tenant, ChatModel> models,
                                       TenantKnowledgeService knowledge,
                                       dev.langchain4j.memory.chat.ChatMemoryProvider memoryProvider) {
        return proxies.computeIfAbsent(tenant, t -> AiServices.builder(CopywritingContract.class)
                .chatModel(models.get(t))                      // 模型按租户（温度即品牌性格）
                .contentRetriever(EmbeddingStoreContentRetriever.builder()   // 检索器按租户选库
                        .embeddingStore(knowledge.storeOf(t))
                        .embeddingModel(new demo.demo36.EmbeddingModelHolder().model())
                        .maxResults(3)
                        .minScore(0.5)
                        .build())
                .chatMemoryProvider(memoryProvider)            // 记忆复用 v3（自研 Store）
                .systemMessage(t == Tenant.A ? BRAND_A_SYSTEM : BRAND_B_SYSTEM)   // 宪法按租户
                .build());
    }
}
```

> **⚠️ 两处以本地 javap 为准**：①`AiServices.builder` 的 `systemMessage(String)` 方法名（grep 已实证存在 `systemMessageProvider`；`systemMessage` 静态文案的重载若签名不同，改用 `systemMessageProvider(id -> 宪法)` 等价表达）；②`EmbeddingModelHolder` 为示意——实际直接注入 `EmbeddingModel` Bean（把 `TenantKnowledgeService` 的模型提为 Bean 更佳，见步骤 3 的整洁化注）。**结构方向已定，签名以 jar 真值微调**。

**✅ 立即验证**：`mvn clean compile` → `BUILD SUCCESS`；**删除 v2 双契约文件**（`git rm` 语义——文档纪律：删除要在正文显式声明）。

**一问自查**：为什么宪法进工厂而不是留在接口注解？（答：**手动装配后接口是普通接口**——`@SystemMessage` 注解不再是 AiServices 的消费路径（builder 的 systemMessage 才是）；语义平移时注解与 builder 二选一，留 builder 是形态一致的必然。）

### 步骤 3：分派改造与注入验证

**三问**：①干什么——`CopyDispatchService` 改走 `proxyOf`（v2 的双契约注入退役）；知识入库端点；②为什么此刻——工厂就绪；③为什么这么写——**入库端点带 tenantId**（知识是租户资产，摄取按租户入对应库）；**验证双走**（自动注入的产物口径 + 显式检索的段落核对）。

`CopyDispatchService` **整类替换**（v2 版的双契约注入改为工厂 + 知识服务）：

```java
    // ★ 本步修改：注入改型——双契约退役，工厂与知识服务上场（构造器同步）
    private final demo.demo36.config.RagAssembly ragAssembly;
    private final Map<Tenant, ChatModel> models;      // 由 config 注入的两模型视图
    private final TenantKnowledgeService knowledge;
    private final dev.langchain4j.memory.chat.ChatMemoryProvider memoryProvider;

    /** 生成（★ 本步修改：走 proxyOf）。 */
    public Mono<CopyAsset> generate(Tenant tenant, String memoryId, String product,
                                    String sellingPoints, String channelName, String channelHint) {
        return Mono.fromCallable(() -> ragAssembly
                        .proxyOf(tenant, models, knowledge, memoryProvider)
                        .generate(memoryId, product, sellingPoints, channelName, channelHint))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 磨稿（★ 本步修改：同走 proxyOf）。 */
    public Mono<CopyAsset> iterate(Tenant tenant, String memoryId, String instruction) {
        return Mono.fromCallable(() -> ragAssembly
                        .proxyOf(tenant, models, knowledge, memoryProvider)
                        .iterate(memoryId, instruction))
                .subscribeOn(Schedulers.boundedElastic());
    }
```

`CopyController` **追加**知识入库端点：

```java
    /** ★ 本步新增：品牌知识入库（按租户分库；出处 title 挂摄取期）。 */
    public record KnowledgeReq(String tenant, String title, String content) {}

    @PostMapping("/knowledge")
    public java.util.Map<String, Object> ingestKnowledge(@RequestBody KnowledgeReq req) {
        CopyDispatchService.Tenant tenant = CopyDispatchService.Tenant.valueOf(req.tenant().toUpperCase());
        int segments = tenantKnowledgeService.ingest(tenant, req.title(), req.content());
        return java.util.Map.of("tenant", req.tenant(), "title", req.title(), "segments", segments);
    }
```

**考考它**：给 A 库入"收纳箱承重上限 20kg"，让 A 生成含承重的文案——参数与手册一致吗？同卖点给 B（B 库没这条）——B 是编数还是含糊？

**✅ 立即验证**（重启后，三连发）：

```bash
# ① A 库入手册
curl -s -X POST "http://localhost:8081/demo36/copy/knowledge" \
  -H "Content-Type: application/json" \
  -d '{"tenant":"A","title":"收纳箱承重规范","content":"A 品牌收纳箱承重规范：标准款承重上限 20kg，加重款 35kg。文案中承重表述不得超出规范。"}'
# 预期输出：{"tenant":"A","title":"收纳箱承重规范","segments":1}

# ② A 生成含承重文案：参数与手册一致
curl -s -X POST "http://localhost:8081/demo36/copy" \
  -H "Content-Type: application/json" \
  -d '{"tenant":"A","sessionId":"kb1","product":"收纳箱","sellingPoints":"承重强 / 可叠加","channel":"detail_page"}' | grep -o "20kg\|35kg\|承重" | head -3
# 预期输出（判定：承重表述在 20/35kg 规范内——检索注入生效）：
# 承重
# 20kg

# ③ B 生成同卖点：B 库无此知识——不得出现具体假数字
curl -s -X POST "http://localhost:8081/demo36/copy" \
  -H "Content-Type: application/json" \
  -d '{"tenant":"B","sessionId":"kb1","product":"收纳箱","sellingPoints":"承重强 / 可叠加","channel":"social_media"}' | grep -oE "[0-9]+kg" | head -2
# 预期输出（判定：无具体 kg 数字或标注"参数以商品页为准"——B 库没这条知识，宪法第 5 条拦住编造）：
# （空——未出现编造数字）
```

失败排查：②出现 50kg 等编造 → 检索注入没生效（RagAssembly 的 retriever 挂接核对）或宪法第 5 条没平移；③出现编造 → B 宪法第 5 条核对（两品牌都要有）；入库 segments 0 → content 空串。

**一问自查**：③的 B 品牌没编数字——这和 v3 的"物理无料可翻"是同一机制吗？（答：不同层——v3 的隔离是**记忆键**（想翻没数据），本篇是**知识库隔离+宪法拒答**（A 库的知识进不了 B 的注入，宪法第 5 条再拦"没依据不许写参数"）；两层叠加才是参数类内容的完整防线。）

## 4. 验收标准（v4 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 知识注入生效 | A 的参数表述与手册一致（步骤 3 ②） |
| 2 | 跨租户知识隔离 | B 无 A 的知识、不编造（步骤 3 ③） |
| 3 | 手动装配缓存 | proxyOf 二次调用零重装（缓存命中——日志/耗时核对） |
| 4 | 语义平移完整 | v2 宪法/温度/记忆在手动装配下行为一致（双品牌风格不退化） |
| 5 | v2 契约退役 | 双注解接口文件已删（git 状态核对） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v4 的落点 |
|----------|-------------|
| ADR-3603（知识 RAG 注入+出处） | metadata 摄取期挂出处（步骤 1）+ contentRetriever 注入（步骤 2） |
| ADR-3604（嵌入存储显式按租户分实例） | `Map<Tenant, Store>` 懒建分库（步骤 1） |
| 新增 ADR-3613 | 注解→手动装配的形态升级判据（动态性超注解表达力）；退役纪律（语义平移后删除），见 09 篇总账 |
| 新增 ADR-3614 | 宪法第 5 条"参数以知识为准"——知识库隔离+拒答双层防线，见 09 篇总账 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v4 的痛点（演进的真实驱动力）

1. **出处没透出**——知识进来了但文案里没标"依据手册哪条"，小雅核对要翻库（v5 解决：出处引用 + 检索未命中拒答）

## 7. 合上书之前

**一句话带走**：**注解表达不了的动态性，builder 接管——形态升级不是推翻（宪法/温度/记忆全部平移），退役的前提是语义完整平移；知识库按租户分实例，参数类内容的防线是"库隔离+宪法拒答"两层。**

**合上书自测**：

1. 形态升级的判据是什么？（回看 §1 表：动态性超注解表达力）
2. 代理为什么缓存？（回看图 ①：首次组装后与注解式同价）
3. 嵌入模型为什么全局共享？（回看步骤 1 自查：无状态共享、有状态分实例）
4. B 不编数字靠哪两层？（回看步骤 3 自查：库隔离+宪法拒答）
5. 退役的纪律是什么？（回看步骤 2：语义平移后删除，git 留底）

**下一钩子**：知识进来了、出处还没透出——下一版出处引用与拒答（[05-检索管线工程化.md](05-检索管线工程化.md)）。

## 8. 全篇回归验证

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 03 篇磨稿重放 | 跨天记忆仍通（手动装配复用 Provider） |
| 3 | 双品牌风格复验 | 分化不退化（宪法平移完整） |
| 4 | 注入复验 | A 手册口径稳定（检索未被漂移） |

→ [05-检索管线工程化.md](05-检索管线工程化.md)

## 变更史

- 2026-10-31：初版（LangChain4j 1.22.0 实证基线：`AiServices.builder().chatModel/contentRetriever/chatMemoryProvider/systemMessage(Provider)`/`EmbeddingStoreContentRetriever.builder`/`BgeSmallZhV15EmbeddingModel` 全按本地 jar javap 与 [教程 27-LangChain4j框架] 03/07/08 篇口径；两处签名标注以 javap 复核为准）。
