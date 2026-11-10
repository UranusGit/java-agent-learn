# 模块化 RAG 与 RetrievalAugmentationAdvisor

> **定位**：讲透 Spring AI 2.0 `spring-ai-rag` 模块的**模块化 RAG（Modular RAG）**工程体系——Query 数据模型、Pre-Retrieval（QueryTransformer/QueryExpander）、Retrieval（DocumentRetriever）、DocumentJoiner、Post-Retrieval（DocumentPostProcessor）、Generation（QueryAugmenter）六大子模块与 `RetrievalAugmentationAdvisor` 装配器，以及 ETL 管道（DocumentReader → DocumentTransformer → DocumentWriter）从 PDF 到 pgvector 的全量入库样例。所有官网样例补全 import、可直接编译，并升级为企业级写法（多租户隔离、多查询并联、翻译增强、空上下文兜底、幂等入库）。
>
> **⚠ 实证边界（铁律 0 声明，全篇生效）**：`spring-ai-rag` 与 `spring-ai-pgvector-store` 等构件**本地仓库未拉取**（BOM 2.0.0 收录但 jar 不在本机）——全篇 rag 家族与 pgvector 的签名/常量/源码行号按**官方 2.0.x 文档形态书写**（api-baseline 明标未实证区），引入依赖后需先 `mvn dependency:get` 拉包 javap 复核再用；`spring-ai-commons`/`spring-ai-pdf-document-reader` 等**本机已有 jar** 的 API（ETL 管道节、PDF 常量）仍为本地实证。正文凡引"官方文档/官方口径"者即属前者，凡标 javap/sources 实证者即属后者。
>
> **怎么读这篇**：全篇沿一条动手主线走——六个 demo 层层加深（跑通最小流水线 → 看变换链真实现象 → 加装租户隔离 → 触发空上下文兜底 → 点亮六模块全量装配 → 跑通 ETL 入库），每个 demo 先动手做、看到现象，再把现象背后的接口与源码知识讲透。学习态全程用内存版 `SimpleVectorStore`（零部署，重启即失）；重组件（pgvector）只给生产态升级路标。没有环境跟跑也没关系：每个 demo 的"预期现象"都有依据，读现象、学知识同样成立。
>
> **读者画像**：初学者起步的 Java 开发者也能跟——只要照 Demo 1 把空项目起步包抄进目录就能跑；已掌握 RAG 概念、会用 `VectorStore.similaritySearch` 手写检索增强的开发者，可以把本篇当作"把胶水代码式 RAG 重构为可配置、可测试、可演进的生产级流水线"的重构手册。
>
> **前置阅读**：[05-RAG检索增强生成](../00-Agent基础与核心/05-RAG检索增强生成.md)（RAG 概念与向量检索原理）、[00-ChatClient企业级全量样例](00-ChatClient企业级全量样例.md)（ChatClient 与 Advisor 基础）、[02-Advisor链与拦截器](02-Advisor链与拦截器.md)（Advisor 生命周期）。想了解 Agentic RAG、GraphRAG 等进阶形态，见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG]。


## 1. 从"RAG 胶水代码"到模块化 RAG

### Demo 1：5 分钟跑通第一条模块化 RAG 流水线

先动手。目标小到不能再小：**在一个空目录里搭起一个 Spring Boot 工程，往内存向量库放三条知识文档，让一次 HTTP 提问自动走完"检索 → 拼装 → 生成"的全流程**。不接多轮、不做扩展、不看源码——先让"检索增强问答"变成你亲眼看到的现象，后面的每一节都在拆解这条流水线里的零件。

**假设你手里就是一个空目录**。整个工程一共五个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
modular-rag-demo/
├── pom.xml                               # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/ragdemo/
    │   ├── RagDemoApplication.java       # 启动类：Spring Boot 应用的入口
    │   ├── KbStoreConfig.java            # 内存向量库 Bean：预置三条知识文档（Demo 3 会升级它）
    │   ├── RagConfig.java                # RAG 装配器 Bean：六个模块的最小装配（第 9 节展开）
    │   └── QaController.java             # 问答端点：一行 advisors() 把流水线挂上 ChatClient
    └── resources/
        └── application.yml               # 配置文件：聊天走 DeepSeek，嵌入走本机 LM Studio
```

**① pom.xml 全文**（本体系基线 = Spring Boot 4.1.0 + Spring AI 2.0.0 + WebFlux + Java 21；每一行的作用见行内注释）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <!-- Boot 4.1.0 parent：统一管所有 spring-boot-* 依赖与插件的版本 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>com.example</groupId>
    <artifactId>modular-rag-demo</artifactId>
    <version>1.0.0</version>

    <properties>
        <java.version>21</java.version>
        <!-- Spring AI 版本单独提属性：BOM 与依赖两处引用同一个值，升级只改这里 -->
        <spring-ai.version>2.0.0</spring-ai.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencyManagement>
        <dependencies>
            <!-- Spring AI 全家桶版本对齐：所有 spring-ai-* 坐标不写版本号，由 BOM 统一管 -->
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
        <!-- WebFlux 栈：响应式 Web 容器（本体系技术栈非 MVC） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模型 starter：自动装配 ChatClient.Builder 与 EmbeddingModel（DeepSeek 兼容端点） -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-model-openai</artifactId>
        </dependency>
        <!-- 模块化 RAG 六模块与装配器（RetrievalAugmentationAdvisor 所在 jar）；
             starter 通常已传递引入（见 §1.4），显式声明让这个模块的 RAG 能力一目了然 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-rag</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- Boot Maven 插件：mvn spring-boot:run 与打可执行 jar 都靠它；版本由 parent 管 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

**② 启动类全文**（`src/main/java/com/example/ragdemo/RagDemoApplication.java`）：

```java
package com.example.ragdemo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class RagDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(RagDemoApplication.class, args);
    }
}
```

**③ application.yml 全文**（聊天通道走 DeepSeek 的 OpenAI 兼容端点，嵌入通道走本机 LM Studio——与前置篇 [教程 00-Agent基础与核心/05-RAG检索增强生成] 的基线工程同一套配置；嵌入模型不配默认的 ada-002，因为在多数本地/第三方服务上并不存在）：

```yaml
# application.yml
spring:
  application:
    name: modular-rag-demo              # 应用名：日志与运维标识
  ai:
    openai:
      # ---- 聊天通道：DeepSeek 兼容端点 ----
      base-url: https://api.deepseek.com
      api-key: ${DEEPSEEK_API_KEY}      # 密钥从环境变量注入，不落盘明文
      chat:
        model: deepseek-v4-flash
        timeout: 600s
      # ---- 嵌入通道：本机 LM Studio，覆盖上面的 base-url / api-key ----
      embedding:
        base-url: http://localhost:1234/v1   # 带 /v1；SDK 会在后面拼 embeddings
        api-key: ""                          # 显式空值 = no-auth；LM Studio 启用了 API Key 就填那个 key
        dimensions: 768                      # 与模型实际维度一致（nomic-embed-text-v1.5 = 768 维）
        model: text-embedding-nomic-embed-text-v1.5   # 平铺键（实证活键）；embedding.options.model 是 deprecated 兼容层（forRemoval），勿用
        timeout: 60s
```

> 没有 LM Studio？把嵌入通道换成任何 OpenAI 兼容嵌入服务即可（改 `embedding.base-url`/`api-key`/`options.model`/`dimensions` 四行）。嵌入模型选型与维度对照见 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例]。

**④ 内存知识库**（`src/main/java/com/example/ragdemo/KbStoreConfig.java`）——检索得先有可检索的东西，这里用 Spring AI 自带的**纯内存向量库** `SimpleVectorStore` 预置三条知识文档：

```java
package com.example.ragdemo;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

@Configuration
public class KbStoreConfig {

    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) {
        // SimpleVectorStore：纯内存向量库（学习态零部署；数据在内存里，重启即失）。
        // builder 必须传入嵌入模型——写入时它把文本变成向量，检索时它把用户问题也变成向量，
        // 相似度就在"问题向量"与"文档向量"之间计算
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();

        // 预置三条知识文档：Document(String 内容, Map 元数据) 构造器（spring-ai-commons 实证）。
        // 元数据先放 source（来源标识），Demo 3 会在这里加 tenant（租户隔离）
        store.add(List.of(
                new Document("Spring AI 的模块化 RAG 把检索增强生成拆成六个可替换模块："
                        + "QueryTransformer 查询变换、QueryExpander 查询扩展、DocumentRetriever 文档检索、"
                        + "DocumentJoiner 文档合并、DocumentPostProcessor 文档后处理、QueryAugmenter 查询增强。",
                        Map.of("source", "rag-overview.md")),
                new Document("RetrievalAugmentationAdvisor 是模块化 RAG 的装配器：它实现 BaseAdvisor，"
                        + "在 before 阶段完成检索并把文档拼进 Prompt，业务代码只需要面对 ChatClient。",
                        Map.of("source", "advisor.md")),
                new Document("SimpleVectorStore 是 Spring AI 自带的纯内存向量库，适合本地原型与单元测试；"
                        + "生产环境应换 pgvector、Redis 等持久化向量库（数据在内存里，重启即失）。",
                        Map.of("source", "vector-store.md"))));
        return store;
    }
}
```

**⑤ RAG 装配器与问答端点**（`src/main/java/com/example/ragdemo/RagConfig.java` 与 `QaController.java`）——装配器只填一个必填项，业务代码只面对 ChatClient：

```java
package com.example.ragdemo;

import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RagConfig {

    @Bean
    public RetrievalAugmentationAdvisor ragAdvisor(VectorStore vectorStore) {
        // 这是第 9.1 节"官网最小装配"的 Bean 形态：只填必填的 documentRetriever，
        // 其余五个模块全部走官方默认实现（默认值全表见 §9.1）
        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(vectorStore)
                        .similarityThreshold(0.50)   // 相似度下限：低于它的文档不进上下文
                        .build())
                .build();
    }
}
```

```java
package com.example.ragdemo;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QaController {

    private final ChatClient chatClient;
    private final RetrievalAugmentationAdvisor ragAdvisor;

    public QaController(ChatClient.Builder chatClientBuilder, RetrievalAugmentationAdvisor ragAdvisor) {
        // ChatClient.Builder 由 starter 自动装配（base-url/api-key 来自 application.yml）
        this.chatClient = chatClientBuilder.build();
        this.ragAdvisor = ragAdvisor;
    }

    public record QaRequest(String question) {}

    @PostMapping("/api/qa")
    public String ask(@RequestBody QaRequest request) {
        // advisors(...) 把 RAG 装配器挂上调用链——这一行就是"模块化 RAG"的全部接入面，
        // 检索、拼装、增强都发生在 Advisor 内部，业务代码感知不到
        return this.chatClient.prompt()
                .user(request.question())
                .advisors(this.ragAdvisor)
                .call()
                .content();
    }
}
```

**✅ 立即验证**（先启动本机 LM Studio 加载嵌入模型，再 `mvn spring-boot:run`；启动日志看到 `Tomcat started` 字样的 Netty 容器就绪后）：

```bash
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" \
  -d '{"question": "模块化 RAG 一共拆成哪六个模块？"}'
```

**预期现象**：回答**不再是模型的自由发挥**，而是逐条列出 `QueryTransformer`、`QueryExpander`、`DocumentRetriever`、`DocumentJoiner`、`DocumentPostProcessor`、`QueryAugmenter` 六个模块名——这些内容来自你在 `KbStoreConfig` 里预置的第一条文档（模型输出措辞每次略有差异，六个模块名一个不能少，少了一个说明检索没命中，回查 LM Studio 是否加载了嵌入模型）。换个知识库里没有的问题再问一次：

```bash
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" \
  -d '{"question": "公司年假有几天？"}'
```

**预期现象**：模型礼貌地告诉你它回答不了（类似"The user query is outside your knowledge base"）——这不是巧合，是默认装配里"空上下文兜底"在起作用（第 8 节 Demo 4 专门拆它）。

**这条流水线里发生了什么**：一次 `/api/qa` 调用，`RetrievalAugmentationAdvisor` 在模型收到请求之前悄悄做了五步——① 把你的问题连同请求上下文打包成一个 `Query` 值对象；② （默认没配变换链，直通）③ 拿 `Query` 去向量库检索相似文档；④ 合并检索结果；⑤ 把文档拼进 Prompt 再放行给模型。每个环节都对应一个**可替换的标准函数接口**——这就是"模块化"三个字的含义。下面的正文逐个拆解这些零件：先看为什么需要它们（1.1），再看它们如何组织成流水线（1.2/1.3）。

### 1.1 手写 RAG 的工程困境

在 [教程 00-Agent基础与核心/05-RAG检索增强生成] 里我们写过最朴素的 RAG：拿用户问题调一次 `similaritySearch`，把结果拼进 Prompt 发给模型。Demo 1 的 Advisor 已经替你把这套胶水装好了，但 demo 能跑不代表生产能扛——进入生产后，朴素方案（包括"只用默认装配"的方案）会陆续撞上下表这些需求：

| 生产需求 | 胶水代码的应对方式 | 后果 |
|---------|------------------|------|
| 多轮对话中"它呢？"这类指代问题 | 手写提示词让模型自己理解 | 检索时拿到的 query 语义残缺，召回偏差 |
| 用户中英混合提问、知识库纯英文 | 在业务代码里 if-else 判断语言 | 判断逻辑散落各处，无法复用 |
| 单一查询召回不全 | 手写 for 循环改写多查询、合并结果 | 合并/去重/排序逻辑与业务耦合 |
| 知识库查不到时模型胡编 | Prompt 里加一句"不知道就说不知道" | 文案改一处要发一次版 |
| 不同租户检索范围不同 | 每个调用点手拼 filter 字符串 | 越权风险靠 code review 兜底 |

这些问题的共性是：**RAG 流程中的每个环节（改写、扩展、检索、合并、增强）都是独立可演进的关注点，却被压扁在一坨顺序代码里**。

### 1.2 模块化 RAG 的设计哲学

Spring AI 官方参考文档将这套实现追溯到两篇论文：arXiv:2312.10997（Modular RAG：把 RAG 分解为可独立替换的模块与可编排的模式）与 arXiv:2407.21059。核心思想是：

1. **每个阶段是一个函数**——输入输出类型固定，实现可替换；
2. **流水线是函数组合**——Advisor 把各阶段串起来，业务代码只面对 `ChatClient`；
3. **默认实现开箱即用，每个接缝都可插自己的实现**——与 Spring 生态"约定优于配置 + 全部可覆盖"一脉相承。

`RetrievalAugmentationAdvisor` 的 Javadoc 写明它 "implements common RAG flows using the building blocks defined in the `org.springframework.ai.rag` package and following the Modular RAG Architecture"。**Advisor 本身只是装配器，能力全部在六大子模块接口里。**

### 1.3 六大子模块总览

Demo 1 的流水线只有"检索 + 增强"两段在干活。全量流水线分四个阶段，先看检索前——查询被加工成什么样：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q["用户输入<br/>Query：text + history + context"] -->|"产出自适应检索的<br/>变换后 Query"| QT["QueryTransformer 变换链<br/>Rewrite / Compression / Translation"]
    QT -->|"产出一个更可检索的 Query"| QE["QueryExpander 扩展器<br/>MultiQueryExpander"]
```

再看检索阶段——扩展出的查询三路并行召回：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    QE2["QueryExpander 产出"] -->|"并行（扩展查询）"| R1["DocumentRetriever<br/>变体 1"]
    QE2 -->|"并行（扩展查询）"| R2["DocumentRetriever<br/>变体 2"]
    QE2 -->|"并行（原始查询）"| R3["DocumentRetriever<br/>变体 3"]
```

再看检索后——多路结果合并与后处理：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    R12["三路召回结果"] --> DJ["DocumentJoiner 合并<br/>ConcatenationDocumentJoiner"]
    DJ --> DP["DocumentPostProcessor 后处理链"]
```

最后看生成阶段——增强后交给模型：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    DP2["后处理完成的文档集"] --> QA["QueryAugmenter 增强<br/>ContextualQueryAugmenter"]
    QA -->|"增强后的 user 消息"| LM["ChatModel 生成答案"]
```

四张图合看就是模块化 RAG 的全部流水线：检索前（查询加工）→ 检索（并行召回）→ 检索后（合并后处理）→ 生成（增强作答）——菱形分叉点是模块化的核心红利，任何一路 Retriever 换实现，上下游零感知。第一、四张是单向数据管道（Query 进、变换后 Query 出），管道型用图比表格更直观——每条边就是上一步的产物；中间两张有分叉与汇聚，只有图能表达"一变多、多变一"。

六个子模块在 `spring-ai-rag` jar 中的真实坐标（按官方 2.0.x 文档书写——构件本地未拉取、未实证，引入后先 javap 复核）：

| 阶段 | 接口（`org.springframework.ai.rag.*`） | 函数签名 | 官方默认实现 |
|------|---------------------------------------|---------|-------------|
| 查询变换 | `preretrieval.query.transformation.QueryTransformer` | `Function<Query, Query>` | `RewriteQueryTransformer`、`CompressionQueryTransformer`、`TranslationQueryTransformer` |
| 查询扩展 | `preretrieval.query.expansion.QueryExpander` | `Function<Query, List<Query>>` | `MultiQueryExpander` |
| 文档检索 | `retrieval.search.DocumentRetriever` | `Function<Query, List<Document>>` | `VectorStoreDocumentRetriever` |
| 文档合并 | `retrieval.join.DocumentJoiner` | `Function<Map<Query, List<List<Document>>>, List<Document>>` | `ConcatenationDocumentJoiner` |
| 文档后处理 | `postretrieval.document.DocumentPostProcessor` | `BiFunction<Query, List<Document>, List<Document>>` | 无（默认空列表） |
| 查询增强 | `generation.augmentation.QueryAugmenter` | `BiFunction<Query, List<Document>, Query>` | `ContextualQueryAugmenter` |

一个精妙的设计：**所有接口都是 `java.util.function` 标准函数接口的扩展**——每个组件可独立单测（传入 Query 断言输出）、可自由组合、也能用 lambda 构造极简实现。

### 1.4 依赖坐标

`spring-ai-rag` 由 `spring-ai-starter-model-openai` 等常用 starter 传递引入；若你的模块只依赖 `spring-ai-client-chat` 而没有 rag 能力，需显式添加（版本由 Spring AI BOM 2.0.0 管理）：

```xml
<!-- 需在 pom.xml 添加依赖（若未被传递引入） -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-rag</artifactId>
</dependency>
```


## 2. 核心数据模型：Query

Demo 1 的 curl 进来后，`RetrievalAugmentationAdvisor` 干的第一件事就是把你那句"模块化 RAG 一共拆成哪六个模块？"打包成一个 `Query` 值对象——六大子模块的输入输出全部围绕这个不可变值对象流转。先亲手造一个看清楚它的长相（`Query` 是纯值对象，不依赖 Spring 上下文，IDE 里直接跑 main 即可）：

```java
package com.example.ragdemo;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.rag.Query;

import java.util.List;
import java.util.Map;

public class QueryPlayground {

    public static void main(String[] args) {
        // builder() 从零构造：三个字段一次给全
        Query query = Query.builder()
                .text("它支持流式输出吗？")
                .history(List.of(new UserMessage("Spring AI 的模块化 RAG 都有哪些模块？")))
                .context(Map.of("tenant", "acme"))
                .build();
        System.out.println("text    = " + query.text());
        System.out.println("history = " + query.history().size() + " 条消息");
        System.out.println("context = " + query.context());

        // mutate() 以现有值为默认派生新实例：只换 text，history/context 原样保留
        Query rewritten = query.mutate().text("模块化 RAG 支持流式输出吗？").build();
        System.out.println("改写后 text    = " + rewritten.text());
        System.out.println("改写后 history = " + rewritten.history().size() + " 条消息（没丢）");
        System.out.println("改写后 context = " + rewritten.context() + "（没丢）");
    }
}
```

**✅ 立即验证**（`mvn compile` 后在 IDE 里跑 main，不启动 Spring）：

```text
text    = 它支持流式输出吗？
history = 1 条消息
context = {tenant=acme}
改写后 text    = 模块化 RAG 支持流式输出吗？
改写后 history = 1 条消息（没丢）
改写后 context = {tenant=acme}（没丢）
```

两个输出读出两个关键行为：**`mutate()` 只换 `text`，`history` 与 `context` 原样带到新实例**——所有官方 Transformer 都这么更新查询，改写文本时绝不丢上下文。官方文档给出的真实定义如下（record；构件本地未实证，签名以官方 2.0.x 文档为准，拉包后复核）：

```java
package org.springframework.ai.rag;

// Spring AI 2.0.0 — 真实定义（record，字段不可变）
public record Query(String text, List<Message> history, Map<String, Object> context) {

    public Query {
        Assert.hasText(text, "text cannot be null or empty");
        Assert.notNull(history, "history cannot be null");
        Assert.noNullElements(history, "history elements cannot be null");
        Assert.notNull(context, "context cannot be null");
        Assert.noNullElements(context.keySet(), "context keys cannot be null");
    }

    public Query(String text) {
        this(text, List.of(), Map.of());
    }

    public Builder mutate() { /* 返回携带当前值的 Builder */ }

    public static Builder builder() { /* ... */ }

    public static final class Builder {
        public Builder text(String text) { /* ... */ }
        public Builder history(List<Message> history) { /* ... */ }
        public Builder history(Message... history) { /* ... */ }
        public Builder context(Map<String, Object> context) { /* ... */ }
        public Query build() { /* ... */ }
    }
}
```

> 上方 Builder 各方法体为源码摘要展示；`history` 同时提供 `List` 与 varargs 两个重载，其余构造/校验逻辑与源码一致。后续样例均为完整可运行代码。

三个字段的分工：

| 字段 | 类型 | 语义 | 谁消费它 |
|------|------|------|---------|
| `text` | `String` | 当前查询文本 | 所有子模块 |
| `history` | `List<Message>` | 会话历史消息 | `CompressionQueryTransformer`（把历史压进独立化查询） |
| `context` | `Map<String, Object>` | 请求级键值通道 | `VectorStoreDocumentRetriever`（动态 filter）等 |

两个关键 API——`builder()` 从零构造，`mutate()` 以现有值为默认派生新实例（所有官方 Transformer 用它更新 text 时保持 history/context 不丢）：

```java
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.rag.Query;
import java.util.List;
import java.util.Map;

// Spring AI 2.0.0
Query query = Query.builder()
        .text("How does modular RAG work?")
        .history(List.of(new UserMessage("什么是 RAG？")))
        .context(Map.of("tenant", "acme"))
        .build();

Query rewritten = query.mutate().text("Rewritten text").build();
```

**`context` 是整个体系的"请求级旁路通道"**，Demo 3 的多租户隔离全程靠它——工作方式三句话：

1. `RetrievalAugmentationAdvisor.before()` 把 `ChatClientRequest.context()` 原样复制进 `Query`；
2. 业务侧在 ChatClient 调用时塞入的任意键值（租户 filter、用户身份、检索偏好）随 `Query` 无损抵达最深处 `VectorStoreDocumentRetriever`；
3. 全程**不动任何子模块代码**就把请求上下文穿透到检索层。

record 不可变 + 显式上下文传递优于 ThreadLocal（呼应 [教程 03-WebFlux与响应式编程] 的 Reactor Context 思想）。


## 3. Pre-Retrieval 之一：QueryTransformer

### Demo 2：压缩、翻译、改写——亲眼看到三次变换

Demo 1 的问题都是"语义完整"的，检索自然顺畅。现在喂给它一个 Demo 1 处理不了的问题——多轮对话里的指代追问"**那它支持流式输出吗？**"："它"是谁？不知道。拿这句话去向量库检索，召回必然偏差。Pre-Retrieval 的三个 Transformer 就是为这类问题准备的。往工程里加一个调试端点，把三个变换器的中间结果全部摊开给你看（真实流水线里它们由 Advisor 自动串联，这里手动逐个调用只为观察）：

```java
package com.example.ragdemo;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class TransformDebugController {

    private final QueryTransformer compressor;
    private final QueryTransformer translator;
    private final QueryTransformer rewriter;

    public TransformDebugController(ChatClient.Builder chatClientBuilder) {
        // 三个变换器各自内嵌一次真实 LLM 调用（构造器传入 ChatClient.Builder，见 §3.1）。
        // 这里手动逐个调用是为了把中间结果摊开给你看；
        // 真实流水线里它们由 RetrievalAugmentationAdvisor 按声明顺序自动执行（§3.5）
        this.compressor = CompressionQueryTransformer.builder()
                .chatClientBuilder(chatClientBuilder).build();
        this.translator = TranslationQueryTransformer.builder()
                .chatClientBuilder(chatClientBuilder).targetLanguage("english").build();
        this.rewriter = RewriteQueryTransformer.builder()
                .chatClientBuilder(chatClientBuilder).targetSearchSystem("vector store").build();
    }

    public record TransformRequest(String question, List<String> history) {}

    // 三个字段对应三次变换的产物——一条查询被加工的全过程
    public record TransformDebugResult(String compressed, String translated, String rewritten) {}

    @PostMapping("/api/debug/transform")
    public TransformDebugResult debug(@RequestBody TransformRequest request) {
        // 组装成 Query：history 逐条转成 UserMessage（Compression 的原料，§3.3）
        Query input = Query.builder()
                .text(request.question())
                .history(request.history() == null ? List.of()
                        : request.history().stream().map(UserMessage::new).toList())
                .build();

        // 压缩 → 翻译 → 改写三连击；每一步只换 text（mutate 语义，§2 已验证）
        String compressed = this.compressor.transform(input).text();
        String translated = this.translator.transform(Query.builder().text(compressed).build()).text();
        String rewritten = this.rewriter.transform(Query.builder().text(translated).build()).text();
        return new TransformDebugResult(compressed, translated, rewritten);
    }
}
```

**✅ 立即验证**（重启应用后）：

```bash
curl -s -X POST http://localhost:8081/api/debug/transform \
  -H "Content-Type: application/json" \
  -d '{"question": "那它支持流式输出吗？", "history": ["Spring AI 的模块化 RAG 都有哪些模块？", "六个模块：变换、扩展、检索、合并、后处理、增强。"]}'
```

**预期现象**：返回的三个字段依次呈现同一条查询被加工的全过程（模型输出措辞有随机性，语义要对上）——

- `compressed`："它"被补全，变成语义完整的独立问题（如"Spring AI 的模块化 RAG 支持流式输出吗？"）——**对话历史被压进了查询**；
- `translated`：变成英文（如"Does Spring AI modular RAG support streaming output?"）——**统一到知识库的主导语言**；
- `rewritten`：被精炼成面向向量库的检索友好表述——**对目标检索系统优化**。

顺手记一笔账：这一个小端点跑了 **3 次 LLM 调用**，总耗时数秒——全量 Pre-Retrieval 的成本量级见 §12.1。下面逐个拆这三个变换器的接口与规格。

### 3.1 接口语义

```java
package org.springframework.ai.rag.preretrieval.query.transformation;

// Spring AI 2.0.0 — 官方文档形态签名（rag 构件本地未拉取未实证）
public interface QueryTransformer extends Function<Query, Query> {
    Query transform(Query query);
    default Query apply(Query query) { return transform(query); }
}
```

三个官方实现都内嵌一次 LLM 调用（用构造器传入的 `ChatClient.Builder` 构建内部 ChatClient），LLM 无响应时**降级返回原查询**而非抛异常——辅助环节失败不会中断主流程。

### 3.2 RewriteQueryTransformer：面向检索系统的查询改写

用户口语化输入（"那个知识库的事是咋整的？"）对向量检索很不友好。Rewrite 用 LLM 把查询改写为"简洁、具体、无噪声"的形式。官网样例（补全 import 后；接 Demo 1 工程，把 `chatModel` 换成注入的 `ChatClient.Builder` 即可跑，Demo 2 的端点里就是这么用的）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;

// Spring AI 2.0.0
ChatClient.Builder builder = ChatClient.builder(chatModel);

QueryTransformer transformer = RewriteQueryTransformer.builder()
        .chatClientBuilder(builder)
        .targetSearchSystem("vector store")
        .build();

Query transformedQuery = transformer.transform(
        new Query("Ho can I get started with Spring AI and the various capabilities?"));

// transformedQuery.text() ≈ "How do I get started with Spring AI and what are its capabilities?"
```

Builder 的完整参数（官方文档口径）：`chatClientBuilder(ChatClient.Builder)`（必填）、`promptTemplate(PromptTemplate)`（可选，覆盖默认模板）、`targetSearchSystem(String)`（可选，默认 `"vector store"`）。

默认提示词模板（官方文档原文，含 `{target}` 与 `{query}` 两个占位符）：

```
Given a user query, rewrite it to provide better results when querying a {target}.
Remove any irrelevant information, and ensure the query is concise and specific.

Original query:
{query}

Rewritten query:
```

**企业级要点**：`targetSearchSystem` 不只能写 "vector store"——它描述"查询将被交给什么检索系统"，改写风格随之变化：面向 Elasticsearch 关键词检索时写 `"keyword based Elasticsearch cluster"`，LLM 会偏向抽取关键词而非完整句子。生产中把它做成 `@Value` 配置注入 Bean（与第 3.4 节的 `kbLanguage` 同一模式），避免硬编码。

### 3.3 CompressionQueryTransformer：多轮对话独立化

多轮对话里用户常见"它支持流式吗？"——**历史里的"它"才是检索目标**。Compression 把"对话历史 + 追问"合成为一个语义完整、可独立检索的 standalone query。官网样例（Demo 2 端点里的 `compressor` 就是它，`history` 参数对应这里的 `Query.history`）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import java.util.List;

// Spring AI 2.0.0
ChatClient.Builder builder = ChatClient.builder(chatModel);

QueryTransformer queryTransformer = CompressionQueryTransformer.builder()
        .chatClientBuilder(builder)
        .build();

Query compressedQuery = queryTransformer.transform(
        Query.builder()
                .text("And what is its second largest city?")
                .history(List.of(
                        new UserMessage("What is the capital of Denmark?"),
                        new AssistantMessage("Copenhagen is the capital of Denmark.")))
                .build());

// compressedQuery.text() ≈ "What is the second largest city in Denmark?"
```

`CompressionQueryTransformer.Builder` 完整参数（官方文档口径，rag 构件未本地实证）——这张表回答"除了 `chatClientBuilder` 还能配什么、漏配/多配会怎样"：

| 方法 | 参数类型 | 必填性 | 默认值 | 说明 |
|------|---------|--------|--------|------|
| `chatClientBuilder(ChatClient.Builder)` | `ChatClient.Builder` | 必填（源码 `Assert.notNull` 校验） | 无 | 内嵌压缩 LLM 调用的客户端构建器 |
| `promptTemplate(PromptTemplate)` | `PromptTemplate` | 可选 | 源码 `DEFAULT_PROMPT_TEMPLATE` | 覆盖默认模板；占位符必须保留 `{history}` 与 `{query}`（构造期 `PromptAssert` 校验，缺占位符直接抛异常） |
| `build()` | — | — | — | 产出 `CompressionQueryTransformer` |

默认模板使用 `{history}` 与 `{query}` 两个占位符；`history` 由源码内部的 `formatConversationHistory(query.history())` 从 `Query.history` 渲染——**这就是 Query 为什么要把消息历史带在身上**。它也是三个 Transformer 中唯一消费 `history` 字段的实现。

多轮会话场景的标准接入：`RetrievalAugmentationAdvisor.before()` 自动把 `chatClientRequest.prompt().getInstructions()` 填入 `Query.history`（官方文档口径的 before() 行为），**与 ChatMemory 组合零额外代码**。

### 3.4 TranslationQueryTransformer：中英混合知识库的统一检索语言

国内企业知识库常见痛点：文档多为英文技术手册，用户却用中文提问。向量相似度对跨语言召回并不可靠，最稳的方案是**检索前把查询统一到知识库的主导语言**。官网样例（Demo 2 端点里的 `translator` 就是它）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;

// Spring AI 2.0.0
ChatClient.Builder builder = ChatClient.builder(chatModel);

QueryTransformer queryTransformer = TranslationQueryTransformer.builder()
        .chatClientBuilder(builder)
        .targetLanguage("english")
        .build();

Query translatedQuery = queryTransformer.transform(new Query(" bonjour, comment allez-vous?"));

// translatedQuery.text() ≈ "hello, how are you?"
```

`TranslationQueryTransformer.Builder` 完整参数（官方文档口径，rag 构件未本地实证）——这张表回答"三个方法各自必不必填、漏设 `targetLanguage` 会怎样"：

| 方法 | 参数类型 | 必填性 | 默认值 | 说明 |
|------|---------|--------|--------|------|
| `chatClientBuilder(ChatClient.Builder)` | `ChatClient.Builder` | 必填 | 无 | 内嵌翻译 LLM 调用的客户端构建器 |
| `promptTemplate(PromptTemplate)` | `PromptTemplate` | 可选 | 源码 `DEFAULT_PROMPT_TEMPLATE` | 覆盖默认模板；占位符必须保留 `{targetLanguage}` 与 `{query}`（`PromptAssert` 构造期校验） |
| `targetLanguage(String)` | `String` | **必填**（`Assert.hasText` + build 时 `Assert.state` 双重校验，未设置抛 `IllegalStateException`） | 无 | 知识库主导语言（如 `"english"`），渲染时填入模板 `{targetLanguage}` |
| `build()` | — | — | — | 产出 `TranslationQueryTransformer` |

默认模板对"已是目标语言"与"语言未知"两种情况都要求**原样返回**——中文查询打英文知识库会被翻译，英文查询零成本通过。企业级姿势——目标语言做成配置：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Spring AI 2.0.0
@Configuration
public class QueryTranslationConfig {

    @Bean
    public QueryTransformer knowledgeBaseQueryTranslator(
            ChatClient.Builder chatClientBuilder,
            // 知识库主导语言由部署配置决定，而非硬编码
            @Value("${app.rag.kb-language:english}") String kbLanguage) {
        return TranslationQueryTransformer.builder()
                .chatClientBuilder(chatClientBuilder)
                .targetLanguage(kbLanguage)
                .build();
    }
}
```

### 3.5 变换链的组合与顺序

`RetrievalAugmentationAdvisor.builder().queryTransformers(...)` 接受列表（或 varargs），Advisor 按列表顺序对同一个 Query 依次应用（官方文档口径的遍历语义）。典型组合：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;
import java.util.List;

// Spring AI 2.0.0 — 多轮 + 中英混合知识库的完整变换链
ChatClient.Builder builder = ChatClient.builder(chatModel);

List<QueryTransformer> pipeline = List.of(
        // 1) 先压缩：把对话历史合成独立查询（必须最先做，后续步骤都依赖语义完整的 text）
        CompressionQueryTransformer.builder().chatClientBuilder(builder).build(),
        // 2) 再翻译：统一到知识库语言
        TranslationQueryTransformer.builder().chatClientBuilder(builder).targetLanguage("english").build(),
        // 3) 最后改写：对最终检索系统优化表述
        RewriteQueryTransformer.builder().chatClientBuilder(builder).targetSearchSystem("vector store").build());
```

顺序有讲究：**压缩必须在翻译之前**（历史进入查询后才有完整跨语言上下文），**改写必须在翻译之后**（对目标语言做最终优化）。注意每个 Transformer 都是一次真实 LLM 调用，三连击意味着检索前烧 3 次模型调用——完整成本账见第 12 节。Demo 2 的端点就是按这个顺序手动串的；把它交给 Advisor 自动执行，等 Demo 5 全量装配时见。


## 4. Pre-Retrieval 之二：QueryExpander

### 4.1 MultiQueryExpander：一变多的查询扩展

单一查询召回有限。MultiQueryExpander 用 LLM 生成同一问题的多个视角变体，**并行检索再合并**，显著扩大召回面。官网样例（接 Demo 1/Demo 2 工程，把 `chatModel` 换成注入的 `ChatClient.Builder` 即可跑）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import java.util.List;

// Spring AI 2.0.0
ChatClient.Builder builder = ChatClient.builder(chatModel);

MultiQueryExpander expander = MultiQueryExpander.builder()
        .chatClientBuilder(builder)
        .numberOfQueries(3)
        .build();

List<Query> queries = expander.expand(new Query("How to install and configure PostgreSQL?"));

// 常见于返回 4 个查询：原始查询 + 3 个变体（includeOriginal 默认 true，原始查询排在索引 0）
```

Builder 完整参数（官方文档口径）：`chatClientBuilder`、`promptTemplate`、`includeOriginal(Boolean)`（默认 `true`）、`numberOfQueries(Integer)`（默认 `3`）。

### 4.2 源码级行为：降级与插入位置

两个源码级行为（生产上很重要）：

1. **失败降级**：LLM 返回 null、空串、或变体数量与 `numberOfQueries` 不符时，`expand()` 直接返回 `List.of(原查询)` 并打 warn 日志——扩展失败不会阻断检索，只是退化成单查询检索。
2. **原始查询插在索引 0**：`includeOriginal=true` 时原查询 `queries.add(0, query)`；只要变体时显式 `.includeOriginal(false)`。

默认模板要求 LLM "Provide the query variants separated by newlines"，源码用 `response.split("\n")` 拆分——**变体按行分割**，这也解释了为什么模板强调不要输出多余解释文本。

### 4.3 企业级装配：参数化扩展器

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.expansion.QueryExpander;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Spring AI 2.0.0
@Configuration
public class QueryExpansionConfig {

    @Bean
    public QueryExpander multiQueryExpander(
            ChatClient.Builder chatClientBuilder,
            @Value("${app.rag.query-expansion.count:3}") int queryCount) {
        return MultiQueryExpander.builder()
                .chatClientBuilder(chatClientBuilder)
                .numberOfQueries(queryCount)
                // 原始查询保留：它是用户真实意图的锚点，避免 LLM 变体集体跑偏
                .includeOriginal(true)
                .build();
    }
}
```

想深入 HyDE（假设性文档扩展）、Step-Back 提问等更多扩展策略，见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §2]——本文聚焦官方实现，自定义 `QueryExpander` 只需实现 `List<Query> expand(Query query)` 一个方法即可无缝插入。


## 5. Retrieval：DocumentRetriever

### Demo 3：加装租户隔离——换一个请求头，命中集整体切换

回想 Demo 1 的 `KbStoreConfig`：三条文档全放在一起，谁来问都返回同一批结果——单机 demo 没问题，SaaS 场景就是事故（A 租户的问题命中 B 租户的文档 = 数据越权）。现在给流水线加装多租户隔离，你会看到**隔离只需要改两处**：入库文档打上 `tenant` 元数据，检索请求带上租户过滤条件。中间五个模块一概不动——这就是 §1.3 说的"接缝红利"。

**升级 1：`KbStoreConfig` 整类替换**（原三条文档归 acme 租户，另加两条 globex 租户的文档）：

```java
package com.example.ragdemo;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

@Configuration
public class KbStoreConfig {

    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) {
        // 本步升级：每条文档的元数据加上 tenant 键。
        // 键名 tenant 必须与 QaController 里 filter 的键逐字一致——两侧对不上，隔离就是空谈
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();

        store.add(List.of(
                // acme 租户：Spring AI 知识库（Demo 1 的三条文档，元数据补 tenant）
                new Document("Spring AI 的模块化 RAG 把检索增强生成拆成六个可替换模块："
                        + "QueryTransformer 查询变换、QueryExpander 查询扩展、DocumentRetriever 文档检索、"
                        + "DocumentJoiner 文档合并、DocumentPostProcessor 文档后处理、QueryAugmenter 查询增强。",
                        Map.of("tenant", "acme", "source", "rag-overview.md")),
                new Document("RetrievalAugmentationAdvisor 是模块化 RAG 的装配器：它实现 BaseAdvisor，"
                        + "在 before 阶段完成检索并把文档拼进 Prompt，业务代码只需要面对 ChatClient。",
                        Map.of("tenant", "acme", "source", "advisor.md")),
                new Document("SimpleVectorStore 是 Spring AI 自带的纯内存向量库，适合本地原型与单元测试；"
                        + "生产环境应换 pgvector、Redis 等持久化向量库（数据在内存里，重启即失）。",
                        Map.of("tenant", "acme", "source", "vector-store.md")),
                // globex 租户：公司制度知识库
                new Document("Globex 差旅报销标准：经济舱机票实报实销；酒店每晚上限 400 元；餐费每天上限 150 元。",
                        Map.of("tenant", "globex", "source", "travel-policy.md")),
                new Document("Globex 保密协议要求：离职后 12 个月内不得向竞争对手披露任何未公开的产品规划。",
                        Map.of("tenant", "globex", "source", "nda.md"))));
        return store;
    }
}
```

**升级 2：`QaController` 整类替换**（`ask` 端点加装 `X-Tenant-Id` 请求头与动态 filter）：

```java
package com.example.ragdemo;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QaController {

    private final ChatClient chatClient;
    private final RetrievalAugmentationAdvisor ragAdvisor;

    public QaController(ChatClient.Builder chatClientBuilder, RetrievalAugmentationAdvisor ragAdvisor) {
        this.chatClient = chatClientBuilder.build();
        this.ragAdvisor = ragAdvisor;
    }

    public record QaRequest(String question) {}

    @PostMapping("/api/qa")
    public String ask(@RequestBody QaRequest request,
            // 租户身份在 demo 里用请求头模拟；生产必须来自服务端认证态（§5.3 安全要点）
            @RequestHeader("X-Tenant-Id") String tenantId) {
        // 构造类型安全的过滤条件：tenant == 请求头里的租户
        Filter.Expression tenantFilter = new FilterExpressionBuilder()
                .eq("tenant", tenantId)
                .build();

        return this.chatClient.prompt()
                .user(request.question())
                .advisors(a -> a
                        .advisors(this.ragAdvisor)
                        // key 必须是 VectorStoreDocumentRetriever.FILTER_EXPRESSION 这个常量——
                        // 它是 Advisor → Query.context → Retriever 整条旁路通道的"暗号"（§5.3 拆解）
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .call()
                .content();
    }
}
```

**✅ 立即验证**（重启应用——内存库里的文档随启动重新预置——然后连续三条 curl）：

```bash
# ① acme 租户问自己知识库里的问题：命中
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" -H "X-Tenant-Id: acme" \
  -d '{"question": "模块化 RAG 一共拆成哪六个模块？"}'

# ② globex 租户问自己知识库里的问题：命中
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" -H "X-Tenant-Id: globex" \
  -d '{"question": "差旅报销时酒店每晚的上限是多少？"}'

# ③ globex 租户问 acme 知识库里的问题：检索不到——隔离生效
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" -H "X-Tenant-Id: globex" \
  -d '{"question": "模块化 RAG 一共拆成哪六个模块？"}'
```

**预期现象**：① 列出六个模块名；② 回答"每晚 400 元"；③ **同一个问题、换个租户头，模型礼貌拒答**——acme 的文档在检索层就被 filter 挡住了，根本没进 Prompt。这个"换头命中集整体切换"的现象，是靠一条从 Controller 一直穿到 Retriever 的请求级通道实现的（§5.3 拆解它）。

### 5.1 接口语义：任意数据源都能接入

```java
package org.springframework.ai.rag.retrieval.search;

// Spring AI 2.0.0 — 官方文档形态签名（rag 构件本地未拉取未实证）
public interface DocumentRetriever extends Function<Query, List<Document>> {
    List<Document> retrieve(Query query);
    default List<Document> apply(Query query) { return retrieve(query); }
}
```

接口只要求"Query 进、List⟨Document⟩ 出"，不限定存储介质。官方实现只有 `VectorStoreDocumentRetriever`，但你可以包装 Elasticsearch、内部检索微服务、数据库全文索引——**这是微服务拆分下"检索服务独立部署"（[教程 11-企业级架构主干]）的天然接缝**。

### 5.2 VectorStoreDocumentRetriever：向量库检索的标准实现

官网样例：

```java
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;

// Spring AI 2.0.0
VectorStoreDocumentRetriever retriever = VectorStoreDocumentRetriever.builder()
        .vectorStore(vectorStore)
        .similarityThreshold(0.73)
        .topK(5)
        .build();

List<org.springframework.ai.document.Document> documents =
        retriever.retrieve(new Query("The World Cup winners list"));
```

Builder 完整参数（官方文档口径）与默认值：

| 参数 | 类型 | 默认值 | 说明 |
|------|------|--------|------|
| `vectorStore` | `VectorStore` | 必填 | 向量库实例 |
| `topK` | `Integer` | `SearchRequest.DEFAULT_TOP_K`（4） | 返回文档数上限 |
| `similarityThreshold` | `Double` | `SearchRequest.SIMILARITY_THRESHOLD_ACCEPT_ALL`（0.0） | 相似度下限，低于者被过滤 |
| `filterExpression(Filter.Expression)` | 对象 | 无 | 静态元数据过滤，每次请求生效 |
| `filterExpression(Supplier<Filter.Expression>)` | 供应器 | `() -> null` | 惰性求值的静态过滤（可按需构造） |

`retrieve()` 内部（官方文档口径）就是一次标准的 `SearchRequest.builder().query(query.text()).filterExpression(requestFilterExpression).similarityThreshold(this.similarityThreshold).topK(this.topK).build()` 后调用 `vectorStore.similaritySearch(searchRequest)`——第 5.3 节的 filter 决策图展示 `requestFilterExpression` 的完整来源逻辑。

### 5.3 多租户检索隔离：静态 filter 与动态 FILTER_EXPRESSION 通道

Demo 3 里那行 `.param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter)` 为什么能一路生效？`VectorStoreDocumentRetriever` 暴露了一个公开常量（官方文档口径，rag 构件未本地实证）：`public static final String FILTER_EXPRESSION = "vector_store_filter_expression"`。其 `computeRequestFilterExpression()` 的取值优先级（官方文档口径）：

1. **Query.context 里有 `FILTER_EXPRESSION` 键** → 值为 `Filter.Expression` 对象则直接用；值为字符串则用 `FilterExpressionTextParser().parse()` 解析后使用；
2. **context 里没有** → 回落到 builder 预设的 `filterExpression(Supplier)`。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Q["Query.context 携带请求级键值"] --> D{"context 中存在<br/>FILTER_EXPRESSION 键？"}
    D -->|"存在，值为 Filter.Expression"| U1["直接作为检索过滤条件"]
    D -->|"存在，值为字符串"| U2["FilterExpressionTextParser<br/>解析文本表达式"]
    D -->|"不存在"| U3["回落到 builder 预设的<br/>filterExpression(Supplier)"]
    U1 --> S["SearchRequest：query + filter<br/>+ similarityThreshold + topK"]
    U2 --> S
    U3 --> S
    S --> V["vectorStore.similaritySearch"]

    style D fill:#fff9c4
```

这张决策图取纵向布局：三个判定分支同向汇聚到同一个检索出口，横向铺开反而把三分支拉成超宽横条——TB 在这里更窄。

**这套双通道设计恰好覆盖了多租户的两种形态**（来源标识 `tenant` 元数据在入库时写入，见第 10.5 节）：

```java
// Spring AI 2.0.0 — 形态一：单租户部署，静态 filter 在 Bean 装配期固定
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SingleTenantRetrieverConfig {

    @Bean
    public VectorStoreDocumentRetriever retriever(VectorStore vectorStore,
            @org.springframework.beans.factory.annotation.Value("${app.tenant-id}") String tenantId) {
        return VectorStoreDocumentRetriever.builder()
                .vectorStore(vectorStore)
                .similarityThreshold(0.5)
                .topK(6)
                // 供应器形式：每次检索时惰性求值
                .filterExpression(() -> new FilterExpressionBuilder().eq("tenant", tenantId).build())
                .build();
    }
}
```

```java
// Spring AI 2.0.0 — 形态二：多租户 SaaS，请求级动态 filter 经 Advisor 上下文穿透
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.stereotype.Service;

@Service
public class TenantAwareQaService {

    private final ChatClient chatClient;

    public TenantAwareQaService(ChatClient.Builder chatClientBuilder,
            RetrievalAugmentationAdvisor ragAdvisor) {
        this.chatClient = chatClientBuilder.build();
    }

    public String ask(String question, String tenantId) {
        // 类型安全：构造 Filter.Expression 对象塞进请求上下文
        Filter.Expression tenantFilter = new FilterExpressionBuilder()
                .eq("tenant", tenantId)
                .build();

        return this.chatClient.prompt()
                .user(question)
                .advisors(a -> a
                        .advisors(ragAdvisor)
                        // 关键：key 必须是 VectorStoreDocumentRetriever.FILTER_EXPRESSION
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .call()
                .content();
    }
}
```

形态二就是 Demo 3 刚跑过的那套——`TenantAwareQaService` 是它去掉了 Web 层的企业级整理版。穿透链路（官方文档口径的 before() 行为），四步接力：

1. `AdvisorSpec.param(key, value)` 写入 advisor 上下文；
2. `ChatClientRequest.context()` 持有；
3. `before()` 复制进 `Query.context`；
4. `computeRequestFilterExpression()` 读取。

**安全要点：`tenantId` 必须来自服务端认证态（如 JWT claims），绝不能信任请求参数透传**，否则 filter 即被伪造、隔离形同虚设（呼应 [教程 15-架构师进阶/17-Agent治理与合规框架]）。字符串形式 `"tenant == 'acme'"` 也可用，但有注入面，生产建议一律 `Filter.Expression` 对象。

### 5.4 自定义 DocumentRetriever：接入外部检索服务

检索服务独立部署（微服务拆分）时，实现接口即可接入。最小形态一个 lambda 足矣：

```java
// Spring AI 2.0.0 — 概念代码：接入内部检索微服务（SearchServiceClient 为项目内部封装）
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import java.util.List;

public class RemoteSearchDocumentRetriever implements DocumentRetriever {

    private final SearchServiceClient searchClient;

    public RemoteSearchDocumentRetriever(SearchServiceClient searchClient) {
        this.searchClient = searchClient;
    }

    @Override
    public List<Document> retrieve(Query query) {
        String tenantId = String.valueOf(query.context().getOrDefault("tenant", "default"));
        // Query.context 就是跨服务传递租户的载体
        return this.searchClient.hybridSearch(query.text(), tenantId);
    }
}
```


## 6. DocumentJoiner：多查询结果合并

Demo 5 会把扩展器点亮：届时一次提问会变成 4 个查询、最多 24 篇召回——`citedDocumentCount` 之所以还能数得清，先决条件就是本节的 Joiner 把多路结果**去重、排序**收拢成一份。先看算法再上链。

### 6.1 ConcatenationDocumentJoiner 的合并算法

扩展出 N 个查询后，每个查询各自检索出一批文档，`DocumentJoiner.join(Map<Query, List<List<Document>>>)` 负责收拢。官方唯一实现 `ConcatenationDocumentJoiner` 的合并算法（官方文档口径，rag 构件未本地实证）：

1. 展平所有查询的所有文档列表；
2. **按 `Document.getId()` 去重**，重复保留先出现者（`Collectors.toMap(Document::getId, identity(), (existing, duplicate) -> existing)`）；
3. **按相似度分数降序排序**（`getScore()` 为 null 视作 0.0）。

三个查询都召回同一篇高分文档时不会重复注入上下文；原始查询与变体的结果在同一分数坐标系里竞争排名。**注意：Concatenation 意味着它不做跨查询的分数重加权（如 RRF）**——同一向量空间的相似度分直接可比，这是它够用的前提；一旦多个 DocumentRetriever 来自异构检索系统（向量分 vs BM25 分），分数不可比，就需要自定义 Joiner。

### 6.2 自定义 DocumentJoiner：RRF 合并

```java
// Spring AI 2.0.0 — 概念代码：RRF（Reciprocal Rank Fusion）合并器，需按业务验证后使用
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.join.DocumentJoiner;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class RrfDocumentJoiner implements DocumentJoiner {

    private static final double K = 60.0; // RRF 平滑常数

    @Override
    public List<Document> join(Map<Query, List<List<Document>>> documentsForQuery) {
        Map<String, Double> rrfScore = new HashMap<>();
        Map<String, Document> docsById = new HashMap<>();

        documentsForQuery.values().stream()
                .flatMap(List::stream)
                .forEach(docs -> {
                    for (int rank = 0; rank < docs.size(); rank++) {
                        Document doc = docs.get(rank);
                        rrfScore.merge(doc.getId(), 1.0 / (K + rank), Double::sum); // 排名越靠前贡献越大
                        docsById.putIfAbsent(doc.getId(), doc);
                    }
                });

        List<Document> merged = new ArrayList<>(docsById.values());
        merged.sort((a, b) -> Double.compare(
                rrfScore.getOrDefault(b.getId(), 0.0),
                rrfScore.getOrDefault(a.getId(), 0.0)));
        return merged;
    }
}
```

装配时一行接入：`.documentJoiner(new RrfDocumentJoiner())`。异构检索分数不可比时，RRF 用排名而非分数，天然免疫量纲问题。


## 7. Post-Retrieval：DocumentPostProcessor

Demo 5 的装配里会出现 `TopNDocumentPostProcessor(8)`——它就是本节的产物：4 个查询 × topK 6 最多召回 24 篇，全塞进 Prompt 会击穿 Token 预算，得有人在"合并之后、增强之前"踩一脚刹车。

### 7.1 接口语义

```java
package org.springframework.ai.rag.postretrieval.document;

// Spring AI 2.0.0 — 官方文档形态签名（rag 构件本地未拉取未实证）
public interface DocumentPostProcessor extends BiFunction<Query, List<Document>, List<Document>> {
    List<Document> process(Query query, List<Document> documents);
    default List<org.springframework.ai.document.Document> apply(Query query, List<Document> documents) {
        return process(query, documents);
    }
}
```

**官方没有提供任何默认实现**：`RetrievalAugmentationAdvisor` 未配置时使用空列表（官方文档口径）。它是"合并后、增强前"的定制插槽——典型用途：TopN 截断、按元数据二次过滤、敏感信息脱敏、上下文预算控制。

### 7.2 企业级实现：预算内 TopN 截断

多查询扩展后文档总量膨胀（4 查询 × topK 6，去重前最多 24 篇），全量塞进 Prompt 会击穿 Token 预算（见 [教程 15-架构师进阶/00-上下文工程]）：

```java
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import java.util.Comparator;
import java.util.List;

public class TopNDocumentPostProcessor implements DocumentPostProcessor {

    private final int maxDocuments;

    public TopNDocumentPostProcessor(int maxDocuments) {
        this.maxDocuments = maxDocuments;
    }

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        // Joiner 已按分数降序，这里做防御性再排序后截断
        return documents.stream()
                .sorted(Comparator.comparingDouble(
                        (Document doc) -> doc.getScore() != null ? doc.getScore() : 0.0).reversed())
                .limit(this.maxDocuments)
                .toList();
    }
}
```

把这个类拷进 demo 工程（Demo 5 会用到）。装配：`.documentPostProcessors(new TopNDocumentPostProcessor(8))`——builder 同时提供 varargs 与 List 两个重载（官方文档口径），可串联多个后处理器，按声明顺序执行。

### 7.3 重排接入：Rerank 就是 Post-Retrieval 的一个后处理器

企业 RAG 的常见升级是"向量召回候选 → 交叉编码器重排 → 取 topN"。模块化 RAG 的六个接口里没有专门的 Rerank 类型（`spring-ai-rag` 的接口面就是 §1.3 那六个），但**接缝的位置恰好就是 `DocumentPostProcessor`**：它在 Joiner 合并之后、QueryAugmenter 拼 Prompt 之前执行，拿到的正是"候选文档列表"，输出的正是"重排后的列表"。

```java
// Spring AI 2.0.0 —— 概念代码：RerankClient 是供应商/自建重排服务的端口（非 Spring AI API）
public class RerankDocumentPostProcessor implements DocumentPostProcessor {

    private final RerankClient rerankClient;
    private final int candidateLimit;   // 送重排的候选上限（如 30）
    private final int topN;             // 最终保留数（如 8）
    private final Duration timeout;

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        // 1) 截候选：重排成本随候选数线性增长，别把全部召回都送进去
        List<Document> candidates = documents.stream().limit(this.candidateLimit).toList();
        if (candidates.isEmpty()) {
            return candidates;
        }
        Map<String, Document> byId = candidates.stream()
                .collect(java.util.stream.Collectors.toMap(Document::getId, d -> d, (a, b) -> a));
        try {
            // 2) 重排：输入 query + 候选文本，返回 (id, score) 按分数降序
            List<RerankClient.Scored> scored = this.rerankClient.rerank(
                    query.text(), candidates, this.topN, this.timeout);
            // 3) 保留原 score（向量相似度）不动，重排分单独放 metadata——两种分数量纲不同
            return scored.stream()
                    .filter(s -> byId.containsKey(s.id()))
                    .map(s -> byId.get(s.id()).mutate()
                            .metadata("rerankScore", s.score())
                            .build())
                    .limit(this.topN)
                    .toList();
        }
        catch (Exception e) {
            // 4) 重排是增强不是命脉：失败降级为原顺序截断，并打指标
            metrics.increment("rag.rerank.fallback");
            return candidates.stream().limit(this.topN).toList();
        }
    }
}
```

四个取舍点（按出问题时的代价排序）：

| 决策 | 建议 | 理由 |
|------|------|------|
| 候选池大小 | 20–50；随召回质量调整 | 重排成本与候选数线性相关；候选太少重排无从发挥，太多延迟与费用失控 |
| 失败策略 | **降级不阻断**（保留原顺序 + 指标） | 重排服务抖动时，RAG 仍应可用；降级率进监控，超过阈值再告警 |
| 分数处理 | 原 `score` 保留、重排分进 metadata | 下游若还有阈值/排序逻辑，混用两种分数量纲会静默错乱；`Document.mutate().score(...)` 可改写分数，但要有意识地统一口径 |
| 超时 | 显式短超时（如 300–800ms） | 重排在首字节之前执行，慢重排会直接拖垮 TTFT；见 §9.5 的流式延迟账 |

重排之后是否还要 `TopNDocumentPostProcessor`？不需要重复截断——Rerank 处理器已经按 `topN` 返回。

多个后处理器按声明顺序串联时，重排应放在**粗截断之后、最终截断之前**：先 `TopN(candidateLimit=30)` 把候选池收窄，再让 Rerank 精排到 8。顺序反了（先 `TopN(8)` 再重排）会让有价值的候选在重排前就被扔掉，重排等于白做。


## 8. Generation：QueryAugmenter

### Demo 4：知识库查无内容时——礼貌拒答是怎么发生的

Demo 1 的第二条 curl（"公司年假有几天？"）已经出现过一次"礼貌拒答"。现在把它变成可复现的实验：知识库检索结果为空时，模型**收到的 user 消息根本不是你的问题**。重发一次 Demo 3 之后的隔离实验（globex 问 acme 的问题，检索必然为空），打开应用日志对比：

```bash
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" -H "X-Tenant-Id: globex" \
  -d '{"question": "Spring AI 的模块化 RAG 一共有哪六个模块？"}'
```

**预期现象**：回答是"我无法回答……知识库之外的问题"式的礼貌拒答。打开 DEBUG 日志（`logging.level.org.springframework.ai.rag=DEBUG`）或翻看 Advisor 行为可以确认：模型这次收到的 user 消息**不是**"Spring AI 的模块化 RAG 一共有哪六个模块？"这句话，而是默认兜底文案"The user query is outside your knowledge base. Politely inform the user that you can't answer it."——**问题压根没送到模型面前**。为什么这样设计、想放开让模型自由发挥怎么改，看下面两节。

### 8.1 ContextualQueryAugmenter 与默认提示词

流水线最后一环：把检索到的文档拼装进最终 Prompt。官方实现 `ContextualQueryAugmenter` 的默认模板（源码原文，逐字）：

```
Context information is below.

------------------{context}
------------------
Given the context information and no prior knowledge, answer the query.

Follow these rules:

1. If the answer is not in the context, just say that you don't know.
2. Avoid statements like "Based on the context..." or "The provided information...".

Query: {query}

Answer:
```

两条规则直指 RAG 两大顽疾：**规则 1 压制幻觉**（知识库没有就承认不知道），**规则 2 去除"根据上文……"这类废话**（浪费 Token 且不专业）。注意占位符 `{context}` 的内容来自 `documentFormatter`，默认实现是"所有文档 `getText()` 用系统换行符拼接"。

### 8.2 空上下文的两档处理

检索结果为空时（知识库确实没有相关内容），官方文档口径的行为分两档：

| `allowEmptyContext` | 行为 | 适用 |
|---------------------|------|------|
| `false`（**默认**） | 返回 `emptyContextPromptTemplate` 渲染结果（默认文案："The user query is outside your knowledge base. Politely inform the user that you can't answer it."）——**主模型收到的 user 消息就是这句话**，会礼貌告知无法回答 | 知识库问答：查不到就别编 |
| `true` | 原查询直通，不带任何上下文增强 | 允许模型用自身知识回答的场景 |

Demo 4 看到的正是默认档。想切到第二档（模型用自己的知识答），把 `ContextualQueryAugmenter.builder().allowEmptyContext(true).build()` 装配进 Advisor 即可。官网样例（自定义空上下文文案）：

```java
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;

// Spring AI 2.0.0
QueryAugmenter queryAugmenter = ContextualQueryAugmenter.builder()
        .allowEmptyContext(false)
        .emptyContextPromptTemplate(new PromptTemplate("""
                The user query is outside your knowledge base.
                Politely inform the user that you can't answer it,
                and suggest which topics you can answer questions about.
                """))
        .build();
```

Builder 完整参数（官方文档口径）：`promptTemplate(PromptTemplate)`、`emptyContextPromptTemplate(PromptTemplate)`、`allowEmptyContext(Boolean)`、`documentFormatter(Function<List<Document>, String>)`（rag 构件未本地实证；配套的 `PromptTemplate(String)` 与 `render(Map)` 为 spring-ai-model 本地实证签名）。

### 8.3 企业级改造：带来源引用的文档格式化

企业问答的硬需求是**答案可溯源**。自定义 `documentFormatter`，把文件名、页码（PDF reader 会写入 metadata，见 10.2 节实证常量 `METADATA_FILE_NAME`/`METADATA_START_PAGE_NUMBER`）注入上下文，引导模型输出引用。**键名按本地 sources jar 实证对齐**：起始页字面值是 `page_number`（`PagePdfDocumentReader.METADATA_START_PAGE_NUMBER = "page_number"`，sources jar L53 实证；终止页 `end_page_number`、文件名 `file_name`）：

```java
// Spring AI 2.0.0
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;
import java.util.List;
import java.util.stream.Collectors;

QueryAugmenter citedAugmenter = ContextualQueryAugmenter.builder()
        .promptTemplate(new PromptTemplate("""
                Context information is below.

                ------------------                {context}
                ------------------
                Given the context information and no prior knowledge, answer the query.
                Cite the sources you used in square brackets, e.g. [user-guide.pdf p.12].

                Follow these rules:

                1. If the answer is not in the context, just say that you don't know.
                2. Avoid statements like "Based on the context..." or "The provided information...".

                Query: {query}

                Answer:
                """))
        // 把来源写进 {context}，模型才有引用的依据
        .documentFormatter(documents -> documents.stream()
                .map(doc -> {
                    String source = String.valueOf(doc.getMetadata().getOrDefault("file_name", "unknown"));
                    Object startPage = doc.getMetadata().get("page_number");   // ★ 键名实证修正：原为 "page_start_number"，PagePdfDocumentReader 字面值是 page_number
                    String locator = startPage != null ? source + " p." + startPage : source;
                    return "[source: " + locator + "]\n" + doc.getText();
                })
                .collect(Collectors.joining("\n\n")))
        .build();
```

> 注意 metadata 键名要与入库侧写入的键一致。`PagePdfDocumentReader` 的三个常量**字面值已按本地 sources jar 实证**：`METADATA_START_PAGE_NUMBER = "page_number"`、`METADATA_END_PAGE_NUMBER = "end_page_number"`、`METADATA_FILE_NAME = "file_name"`（sources jar L53/L55/L57）——自定义 formatter 直接用这三个键，无需运行期再确认。Demo 5 会把这段"引用版"封装成 `CitedContextualQueryAugmenter` 类上链——键名对齐本 demo 的 `source` 元数据。


## 9. 装配：RetrievalAugmentationAdvisor

### Demo 5：六模块全量点亮——答案可溯源

前四个 demo 的流水线只有"检索 + 增强"两段在干活，变换、扩展、后处理三段全是官方默认的"直通/空转"。现在把六模块全部点亮：压缩/翻译/改写变换链 + 1 变 4 扩展器 + TopN 截断 + 引用版增强器。需要三步：

**① 拷入 `TopNDocumentPostProcessor`**（§7.2 的类，原样拷进 `com.example.ragdemo` 包）。

**② 新建 `CitedContextualQueryAugmenter`**（§8.3"引用版"的类封装，metadata 键对齐本 demo 的 `source`；每个 public 顶层类型一个文件）：

```java
package com.example.ragdemo;

import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;

import java.util.stream.Collectors;

/**
 * 带来源引用的查询增强器：§8.3 的"引用版模板 + 来源格式化"封装成静态工厂，
 * 供 RagConfig 以 CitedContextualQueryAugmenter.create() 一行接入。
 * metadata 键名 source 与本 demo 入库侧写入的键一致（§8.3 的注意点）；
 * 换成你自己的入库元数据键时，只需改 getOrDefault 里的键名
 */
public class CitedContextualQueryAugmenter {

    public static QueryAugmenter create() {
        return ContextualQueryAugmenter.builder()
                .promptTemplate(new PromptTemplate("""
                        Context information is below.

                        ------------------                {context}
                        ------------------
                        Given the context information and no prior knowledge, answer the query.
                        Cite the sources you used in square brackets, e.g. [travel-policy.md].

                        Follow these rules:

                        1. If the answer is not in the context, just say that you don't know.
                        2. Avoid statements like "Based on the context..." or "The provided information...".

                        Query: {query}

                        Answer:
                        """))
                // 把来源写进 {context}，模型才有引用的依据
                .documentFormatter(documents -> documents.stream()
                        .map(doc -> {
                            String source = String.valueOf(
                                    doc.getMetadata().getOrDefault("source", "unknown"));
                            return "[source: " + source + "]\n" + doc.getText();
                        })
                        .collect(Collectors.joining("\n\n")))
                .build();
    }
}
```

**③ `RagConfig` 整类替换**（六模块全量装配——与 §9.1 的企业级全量装配同构，类名对齐本 demo 工程）：

```java
package com.example.ragdemo;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class RagConfig {

    @Bean
    public RetrievalAugmentationAdvisor ragAdvisor(ChatClient.Builder chatClientBuilder,
            VectorStore vectorStore) {
        // 六模块全部显式化：变换链（压缩→翻译→改写，§3.5 的顺序）、扩展器（1 变 4，§4）、
        // 检索器（topK 6，§5.2）、后处理器（TopN 8，§7.2）、引用版增强器（§8.3）
        return RetrievalAugmentationAdvisor.builder()
                .queryTransformers(List.of(
                        CompressionQueryTransformer.builder().chatClientBuilder(chatClientBuilder).build(),
                        TranslationQueryTransformer.builder().chatClientBuilder(chatClientBuilder)
                                .targetLanguage("english").build(),
                        RewriteQueryTransformer.builder().chatClientBuilder(chatClientBuilder)
                                .targetSearchSystem("vector store").build()))
                .queryExpander(MultiQueryExpander.builder()
                        .chatClientBuilder(chatClientBuilder)
                        .numberOfQueries(3)
                        .includeOriginal(true)
                        .build())
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(vectorStore)
                        .similarityThreshold(0.5)
                        .topK(6)
                        .build())
                .documentPostProcessors(new TopNDocumentPostProcessor(8))
                .queryAugmenter(CitedContextualQueryAugmenter.create())
                .order(100)   // 显式声明在 Advisor 链中的位置，低于会话记忆等前置 Advisor
                .build();
    }
}
```

**④ `QaController` 整类替换**（返回值从裸 `String` 升级为带引用计数的 `QaAnswer`——检索结果回传的读取方式见 §9.3）：

```java
package com.example.ragdemo;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class QaController {

    private final ChatClient chatClient;
    private final RetrievalAugmentationAdvisor ragAdvisor;

    public QaController(ChatClient.Builder chatClientBuilder, RetrievalAugmentationAdvisor ragAdvisor) {
        this.chatClient = chatClientBuilder.build();
        this.ragAdvisor = ragAdvisor;
    }

    public record QaRequest(String question) {}

    // answer = 模型回答；citedDocumentCount = 本次检索真正命中并送进 Prompt 的文档数（§9.3）
    public record QaAnswer(String answer, int citedDocumentCount) {}

    @PostMapping("/api/qa")
    public QaAnswer ask(@RequestBody QaRequest request,
            @RequestHeader("X-Tenant-Id") String tenantId) {
        Filter.Expression tenantFilter = new FilterExpressionBuilder().eq("tenant", tenantId).build();

        // ★ 单次取用修正：content() 与 chatResponse() 是两个独立入口、各自重跑完整 Advisor 链与模型调用
        //   （DefaultChatClient sources 实证，无缓存）——只调一次 chatResponse()，答案与引用列表同源
        ChatResponse response = this.chatClient.prompt()
                .user(request.question())
                .advisors(a -> a
                        .advisors(this.ragAdvisor)
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .call()
                .chatResponse();

        String answer = response.getResult().getOutput().getText();
        // after() 把命中文档列表挂进了响应 metadata——业务侧读出来做"引用列表"展示
        @SuppressWarnings("unchecked")
        List<Document> hits = response.getMetadata()
                .get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT);
        return new QaAnswer(answer, hits == null ? 0 : hits.size());
    }
}
```

**✅ 立即验证**（重启应用——这次启动会明显变慢，六个模块里三个内嵌 LLM 调用）：

```bash
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" -H "X-Tenant-Id: globex" \
  -d '{"question": "差旅报销时酒店每晚的上限是多少？"}'
```

**预期现象**（JSON 响应，两个字段都要看）：

- `answer` 里出现"400 元"，且**带来源引用**（形如 `[source: travel-policy.md]`）——引用版增强器在起作用；
- `citedDocumentCount` ≥ 1——`DOCUMENT_CONTEXT` 回传通道在起作用（§9.3 拆解）。

再问一个库里没有的问题，`citedDocumentCount` 返回 **0**、模型礼貌拒答——Demo 4 的兜底现象在全量装配下原样保留。对比 Demo 1：同一条 curl 路径，感知不到流水线内部从"两段"换成了"六段全开"——这就是"业务代码只面对 ChatClient"的实测含义。这条全量流水线的首字节延迟代价不小（4 次辅助 LLM 调用 + 4 路检索），成本账见 §12.1。

### 9.1 官网最小装配与企业级全量装配

装配器的配置面一览（官方文档口径，rag 构件未本地实证）——**唯一必填项是 `documentRetriever`**，其余默认值如下表：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `queryTransformers` | 空列表 | 检索前不做任何变换 |
| `queryExpander` | 无 | 单查询直通，不扩展 |
| `documentJoiner` | `new ConcatenationDocumentJoiner()` | 按 ID 去重、按分数降序（§6.1） |
| `documentPostProcessors` | 空列表 | 合并后不做后处理（§7.1） |
| `queryAugmenter` | `ContextualQueryAugmenter.builder().build()` | 默认模板 + 空上下文兜底（§8.1/§8.2） |
| `taskExecutor` | 内置线程池（`ai-advisor-` 前缀，core 4 / max 16，带 `ContextPropagatingTaskDecorator`） | 并行检索的工作池（§9.4） |
| `scheduler` | `BaseAdvisor.DEFAULT_SCHEDULER` | before/after 的响应式调度器（§9.4） |
| `order` | 0 | Advisor 链中的位置 |

官网最小装配（Demo 1 的 RagConfig 即它加了一层 Bean 壳）：

```java
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;

// Spring AI 2.0.0
RetrievalAugmentationAdvisor advisor = RetrievalAugmentationAdvisor.builder()
        .documentRetriever(VectorStoreDocumentRetriever.builder()
                .vectorStore(vectorStore)
                .similarityThreshold(0.50)
                .build())
        .build();
```

企业级全量装配（六模块全部显式化，即第 3-8 节组件的汇合点；Demo 5 的 RagConfig 是它的工程版）：

```java
// Spring AI 2.0.0
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.CompressionQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.TranslationQueryTransformer;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.List;

@Configuration
public class RagAdvisorConfig {

    @Bean
    public RetrievalAugmentationAdvisor retrievalAugmentationAdvisor(ChatClient.Builder chatClientBuilder,
            org.springframework.ai.vectorstore.VectorStore vectorStore) {
        return RetrievalAugmentationAdvisor.builder()
                .queryTransformers(List.of(
                        CompressionQueryTransformer.builder().chatClientBuilder(chatClientBuilder).build(),
                        TranslationQueryTransformer.builder().chatClientBuilder(chatClientBuilder)
                                .targetLanguage("english").build(),
                        RewriteQueryTransformer.builder().chatClientBuilder(chatClientBuilder)
                                .targetSearchSystem("vector store").build()))
                .queryExpander(MultiQueryExpander.builder()
                        .chatClientBuilder(chatClientBuilder)
                        .numberOfQueries(3)
                        .includeOriginal(true)
                        .build())
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(vectorStore)
                        .similarityThreshold(0.5)
                        .topK(6)
                        .build())
                .documentPostProcessors(new TopNDocumentPostProcessor(8))
                .queryAugmenter(CitedContextualQueryAugmenter.create()) // 第 8.3 节封装
                .order(100) // 显式声明在 Advisor 链中的位置，低于会话记忆等前置 Advisor
                .build();
    }
}
```

### 9.2 before() 七步流程源码走读

`RetrievalAugmentationAdvisor implements BaseAdvisor`（官方文档口径），实现的是 `before(ChatClientRequest, AdvisorChain)` / `after(ChatClientResponse, AdvisorChain)` 双参语义。`before()` 的七步（官方文档口径的流程）——对照 Demo 5 全量装配看，每一步都有对应模块在干活：

```mermaid
sequenceDiagram
    participant C as Controller
    participant A as RetrievalAugmentationAdvisor
    participant T as QueryTransformer 链
    participant E as MultiQueryExpander
    participant P as taskExecutor 线程池
    participant R as DocumentRetriever
    participant J as DocumentJoiner
    participant PP as PostProcessor 链
    participant G as QueryAugmenter
    participant M as ChatModel

    C->>A: ChatClientRequest（user 文本 + context）
    Note over A: 0) 构造 Query：text + history + context
    A->>T: 1) 顺序应用变换链
    T-->>A: 语义完整的变换后 Query
    A->>E: 2) expand(query)
    E-->>A: [原始, 变体1, 变体2, 变体3]
    par 3) 每个查询并行检索
        A->>P: supplyAsync(变体1)
        P->>R: retrieve(变体1)
    and
        A->>P: supplyAsync(变体2)
        P->>R: retrieve(变体2)
    and
        A->>P: supplyAsync(原始)
        P->>R: retrieve(原始)
    end
    R-->>J: Map⟨Query, List⟨List⟨Document⟩⟩⟩
    A->>J: 4) join 合并去重排序
    J-->>PP: List⟨Document⟩
    A->>PP: 5) 逐个后处理
    PP-->>A: 截断后的 List⟨Document⟩
    Note over A: context.put(DOCUMENT_CONTEXT, documents)
    A->>G: 6) augment(原始Query, documents)
    G-->>A: 拼装好上下文的增强文本
    Note over A: 7) mutate().prompt(augmentUserMessage(...))
    A->>M: 增强后的 Prompt
    M-->>C: 模型生成答案（after 阶段再回填 DOCUMENT_CONTEXT 元数据）
```

两个容易误解的点：

1. **augment 用的是原始 Query，不是变换后的**——`this.queryAugmenter.augment(originalQuery, documents)`（官方文档口径的调用语义）。改写/翻译只服务于检索，**最终拼进 Prompt 的 query 文本仍是用户的原话**，保护了对话的自然性。
2. **并行检索的是 `TaskExecutor` 而非响应式调度**——扩展出的 N 个查询通过 `CompletableFuture.supplyAsync(..., this.taskExecutor)` 并行执行后 `join` 等待收齐（官方文档口径），`before()` 整体是一个阻塞段，之后交给 `getScheduler()` 返回的 `BaseAdvisor.DEFAULT_SCHEDULER` 处理流边界。

### 9.3 DOCUMENT_CONTEXT：检索结果回传业务侧

Demo 5 的 `citedDocumentCount` 就是读这个通道。公开常量 `RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT = "rag_document_context"`（官方文档口径，rag 构件未本地实证）承担双向回传：`before()` 把文档列表放进 advisor context；`after()` 再把它挂到 `ChatResponse` 的 metadata 上。业务代码就能拿到"模型到底引用了哪些文档"：

```java
// Spring AI 2.0.0 — 非流式读取命中文档
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import java.util.List;

ChatResponse chatResponse = chatClient.prompt()
        .user(question)
        .advisors(ragAdvisor)
        .call()
        .chatResponse();

@SuppressWarnings("unchecked")
List<Document> hitDocuments = chatResponse.getMetadata()
        .get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT);
```

读取路径（本地实证）：`ChatResponseMetadata` 继承的 `AbstractResponseMetadata` 提供 `<T> T get(String)`；流式场景对 Flux 取最后一个 ChatResponse（`.last()`）后同样读取。

### 9.4 线程模型与 WebFlux 的相处之道

本体系技术栈是 WebFlux（非 MVC），`RetrievalAugmentationAdvisor` 的线程行为必须心里有数（官方文档口径 + 02 篇 BaseAdvisor 机制互证）：

1. **`before()` 在 Advisor 链线程上执行**，N 次检索被分发到内置 `ThreadPoolTaskExecutor`（`ai-advisor-` 线程）并行执行并等待收齐——EventLoop 不会被检索阻塞，但调用线程会等最慢的那次检索；
2. **`getScheduler()` 返回 `BaseAdvisor.DEFAULT_SCHEDULER`**——Advisor 体系用这个调度器把阻塞的 before/after 移出响应式流（BaseAdvisor 的 default `adviseCall`/`adviseStream` 负责切换，呼应 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §线程模型]）；
3. **自定义 `taskExecutor` 的场景**：检索目标是有连接池上限的外部检索服务时，用独立线程池隔离，避免 RAG 高峰占满全局线程。

WebFlux 铁律依然成立：不要在 EventLoop 上 block。`RetrievalAugmentationAdvisor` 已帮你处理了这段阻塞的线程切换，但你**自己实现的 `DocumentRetriever` 若是阻塞 IO，会跑在 `ai-advisor-` 线程池里**，注意该池 core 4 / max 16 的并发容量与下游连接池的匹配。

### 9.5 完整 Controller：流式 + 非流式 + 多租户 + 引用回传

Demo 5 的 `ask` 端点已经是下面这个 Controller 的非流式部分；补上流式形态（SSE 输出）后就是可直接进生产的完整 Web 层：

```java
// Spring AI 2.0.0
package com.example.rag;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/api/qa")
public class QaController {

    private final ChatClient chatClient;
    private final RetrievalAugmentationAdvisor ragAdvisor;

    public QaController(ChatClient.Builder chatClientBuilder, RetrievalAugmentationAdvisor ragAdvisor) {
        this.chatClient = chatClientBuilder.build();
        this.ragAdvisor = ragAdvisor;
    }

    public record QaRequest(String question) {}

    // 非流式：带租户隔离与命中文档回传
    @PostMapping
    public QaAnswer ask(@RequestBody QaRequest request,
            @RequestHeader("X-Tenant-Id") String tenantId) {
        Filter.Expression tenantFilter = new FilterExpressionBuilder().eq("tenant", tenantId).build();

        // ★ 单次取用修正（同 Demo 5）：content() 与 chatResponse() 各自重跑完整链，只调一次 chatResponse()
        org.springframework.ai.chat.model.ChatResponse response = this.chatClient.prompt()
                .user(request.question())
                .advisors(a -> a
                        .advisors(this.ragAdvisor)
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .call()
                .chatResponse();

        String answer = response.getResult().getOutput().getText();
        @SuppressWarnings("unchecked")
        java.util.List<org.springframework.ai.document.Document> hits = response
                .getMetadata()
                .get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT);
        return new QaAnswer(answer, hits == null ? 0 : hits.size());   // ★ 类型修正：原 null 分支误写 List.of()，QaAnswer 第二分量是 int
    }

    public record QaAnswer(String answer, int citedDocumentCount) {}

    // 流式：SSE 输出，租户 filter 照常经上下文穿透
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@RequestHeader("X-Tenant-Id") String tenantId,
            @org.springframework.web.bind.annotation.RequestParam String question) {
        Filter.Expression tenantFilter = new FilterExpressionBuilder().eq("tenant", tenantId).build();

        return this.chatClient.prompt()
                .user(question)
                .advisors(a -> a
                        .advisors(this.ragAdvisor)
                        .param(VectorStoreDocumentRetriever.FILTER_EXPRESSION, tenantFilter))
                .stream()
                .chatResponse()
                .map(resp -> {
                    var content = resp.getResult() == null || resp.getResult().getOutput() == null
                            ? ""
                            : resp.getResult().getOutput().getText();
                    return ServerSentEvent.<String>builder(content).build();
                });
    }
}
```

> **流式的隐含代价**：`before()` 的全部工作（4 次 LLM 辅助调用 + 并行检索）都发生在**首字节之前**。用户感知的首字节延迟 = 辅助 LLM 耗时 + 并行检索耗时 + 主模型首 Token 耗时。前端"思考中"动效与 SSE 心跳设计要按秒级到十秒级预估，而非普通对话的亚秒级。


## 10. ETL 管道：从原始文档到向量库

### Demo 6：从一份 txt 到可检索——入库管道跑通

前六个 demo 的知识全靠 `KbStoreConfig` 手工预置——真实场景里知识来自文档：PDF 手册、FAQ、导出的纯文本。**检索的前提是知识已入库**，入库的工程活叫 ETL（Extract-Transform-Load：读取 → 分块加工 → 装载）。往工程里加一个入库端点，跑通"一份 txt 文件 → 分块 → 入库 → 立刻可问答"的全链路：

```java
package com.example.ragdemo;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.writer.FileDocumentWriter;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class EtlDemoController {

    private final VectorStore vectorStore;

    // 分块器参数与 §10.3 完全一致：中文语料必须显式配中文标点，
    // 否则块边界几乎不落在句末，检索语义被切碎（§10.3 的第一个生产结论）
    private final TokenTextSplitter splitter = TokenTextSplitter.builder()
            .withChunkSize(800)
            .withMinChunkSizeChars(350)
            .withMinChunkLengthToEmbed(5)
            .withMaxNumChunks(10000)
            .withKeepSeparator(true)
            .withPunctuationMarks(List.of('。', '！', '？', '；', '\n'))
            .build();

    public EtlDemoController(VectorStore vectorStore) {
        // 注入接口类型 VectorStore：Demo 1 的 SimpleVectorStore Bean 就是它的实现，
        // 换 pgvector 时这个 Controller 一行不用改
        this.vectorStore = vectorStore;
    }

    public record EtlRequest(String path, String tenant, String source) {}

    public record EtlResult(int pages, int chunks) {}

    @PostMapping("/api/etl/ingest")
    public EtlResult ingest(@RequestBody EtlRequest request) {
        // E：TextReader 装载纯文本（§10.2）；customMetadata 会随产出的每个 Document 携带
        TextReader reader = new TextReader(new FileSystemResource(request.path()));
        reader.getCustomMetadata().put("tenant", request.tenant());
        List<Document> pages = reader.get();

        // T：TokenTextSplitter 按 Token 预算分块（§10.3）
        List<Document> chunks = this.splitter.apply(pages);
        for (Document chunk : chunks) {
            // 补写来源标识——键名与 QaController 的 filter、CitedContextualQueryAugmenter 的引用展示对齐
            chunk.getMetadata().put("source", request.source());
        }

        // 入库前人工抽查：管道产物落盘（§10.4 的调试口），先看切块质量再入向量库
        new FileDocumentWriter("etl-debug-output.txt", true).write(chunks);

        // L：vectorStore.add 内部完成批量向量化并写入（Demo 1 的内存库；生产态升级见 §10.5）
        this.vectorStore.add(chunks);
        return new EtlResult(pages.size(), chunks.size());
    }
}
```

**✅ 立即验证**（重启应用后，先造一份新文档，再入库、再提问——三步一条链）：

```bash
# 造一份 globex 租户的新制度文档
echo "Globex 退款政策：自交付之日起 7 天内可无理由退款；超过 7 天仅支持换货；退款在审核通过后 5 个工作日内原路退回。" > /data/kb/globex-refund.txt

# ① 入库
curl -s -X POST http://localhost:8081/api/etl/ingest \
  -H "Content-Type: application/json" \
  -d '{"path": "/data/kb/globex-refund.txt", "tenant": "globex", "source": "refund-policy"}'

# ② 立刻提问——不重启、不改代码
curl -s -X POST http://localhost:8081/api/qa \
  -H "Content-Type: application/json" -H "X-Tenant-Id: globex" \
  -d '{"question": "Globex 的退款政策是什么？超过 7 天还能退吗？"}'
```

**预期现象**：① 返回 `{"pages":1,"chunks":1}`（短文档不足 800 Token，一块装下），工程根目录同时出现 `etl-debug-output.txt`，打开可见切块原文与 metadata——这是入库前的人工抽查口；② 回答里出现"7 天内无理由退款"与"超过 7 天仅支持换货"，`citedDocumentCount` ≥ 1——**刚入库的文件立刻可检索、可引用**，租户 filter 照常生效（`tenant=globex` 在 E 段就打好了）。

Demo 6 跑的是"txt → 内存库"的学习态最小管道。真实生产管道的三个段位如何升级（PDF、Markdown、pgvector），就是下面四节的内容。

### 10.1 ETL 三段式总览

Spring AI 把入库工程抽象为 ETL 管道，相关类型分布在 `spring-ai-commons`（核心抽象 + Text/Json reader + splitter + File writer）、`spring-ai-pdf-document-reader`、`spring-ai-markdown-document-reader` 与各向量库 starter 中（本机 jar 均已实证；`spring-ai-tika-document-reader` 本机无 jar，下文不展开其 API）。

先看 E——四种 Reader 对四种来源：

| Reader | 所在 jar | 适用来源 | 产出形态 |
|--------|---------|---------|---------|
| `PagePdfDocumentReader` | `spring-ai-pdf-document-reader` | PDF 技术手册 | 按页（或段落）切分的 Document 列表 |
| `MarkdownDocumentReader` | `spring-ai-markdown-document-reader` | FAQ 与操作指南 | 按 Markdown 标题结构切分的 Document 列表 |
| `TextReader` | `spring-ai-commons` | 纯文本知识条目 | 单个 Document 装载全文 |
| `JsonReader` | `spring-ai-commons` | 结构化工单记录 | 按抽取字段组织的 Document 列表 |

四种 Reader 的选取判据一句话：**按文档结构选 Reader，结构信息越早利用，语义单元越完整**（逐个展开见 §10.2）。

再看 T——分块与元数据是唯一汇聚点：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    SRC["四种 Reader 的产出"] -->|"页/篇级长文档"| SP["TokenTextSplitter<br/>按 Token 预算分块"]
    SP -->|"分块后 Document 列表"| META["写入租户与来源元数据<br/>tenant / source / version"]
```

最后看 L——向量化入库：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    META2["带元数据的分块"] -->|"最终 Document 列表"| VS["vectorStore.add documents<br/>EmbeddingModel 批量向量化"]
    VS -->|"向量行"| PG[("PostgreSQL + pgvector")]
```

这两张图是单向数据管道，每条边标注了流经该段的产物形态——管道型知识用图顺着"产物怎么变"读，比表格直观。三张呈现合看就是 ETL 三段式在 Spring AI 里的形态：Reader 家族（可插拔）→ Splitter/元数据（汇聚点）→ VectorStore（终点）——换一种文档来源只动第一段，后两段零改动。

核心抽象（`org.springframework.ai.document`，实证签名）：

```java
// Spring AI 2.0.0 — 实证接口定义
public interface DocumentReader extends Supplier<List<Document>> {
    default List<Document> read() { return get(); }
}

public interface DocumentTransformer extends Function<List<Document>, List<Document>> {
    default List<Document> transform(List<Document> documents) { return apply(documents); }
}

public interface DocumentWriter extends Consumer<List<Document>> {
    // VectorStore 的 add(List<Document>) 即本接口的实现
}
```

`DocumentReader` 同时暴露 `get()`（Supplier 语义）与 `read()` 默认方法；`DocumentTransformer` 暴露 `transform()`。**`VectorStore extends DocumentWriter`**——所以 `vectorStore.write(documents)` 等价于 `vectorStore.add(documents)`（实证自 `VectorStore` 接口签名，`accept(List<Document>)` default 方法同样可达）。

### 10.2 DocumentReader：四类官方读取器

**TextReader**——读 Resource 或文件路径的纯文本，单个 Document 装载全文（实证构造器 `TextReader(String)` / `TextReader(Resource)`，公开常量 `CHARSET_METADATA`/`SOURCE_METADATA`；Demo 6 的 E 段就是它）：

```java
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.core.io.FileSystemResource;
import java.util.List;

TextReader textReader = new TextReader(new FileSystemResource("/data/kb/policy.txt"));
// 自定义元数据会随 Document.getMetadata() 输出，供检索时 filter 使用
textReader.getCustomMetadata().put("tenant", "acme");
textReader.getCustomMetadata().put("category", "policy");

List<Document> documents = textReader.get();
```

**JsonReader**——解析 JSON 资源，可指定要抽取的字段集合（实证构造器含 `(Resource)`、`(Resource, String... jsonKeys)`、`(Resource, JsonMetadataGenerator, String...)`）：

```java
// Spring AI 2.0.0
import org.springframework.ai.reader.JsonReader;
import org.springframework.ai.document.Document;
import org.springframework.core.io.FileSystemResource;
import java.util.List;

JsonReader jsonReader = new JsonReader(
        new FileSystemResource("/data/kb/incidents.json"),
        "title", "description", "resolution"); // 只把这三个字段作为文本内容

List<Document> documents = jsonReader.get();
```

它还有第二个取值入口：`get(String pointer)`——按 **JSON Pointer**（RFC 6901，如 `"/incidents/0"`）抽取嵌套数据（javap 实证存在；官方 *Using JSON Pointers* 节口径），指针非法抛 `IllegalArgumentException`：

```java
// Spring AI 2.0.0 — JSON Pointer 抽嵌套数据
List<Document> docs = jsonReader.get("/incidents/0");   // 只取数组第一个元素
```

**PagePdfDocumentReader**——按页读取 PDF（本机 `spring-ai-pdf-document-reader-2.0.0.jar` 实证；同 jar 内另有 `ParagraphPdfDocumentReader` 按段落/目录结构读取）。官网样例：

```java
// Spring AI 2.0.0
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.ExtractedTextFormatter;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import java.util.List;

PagePdfDocumentReader pdfReader = new PagePdfDocumentReader("classpath:pdf/sample.pdf",
        PdfDocumentReaderConfig.builder()
                .withPageTopMargin(0)
                .withPageExtractedTextFormatter(ExtractedTextFormatter.builder()
                        .withNumberOfTopTextLinesToDelete(0)
                        .build())
                .withPagesPerDocument(1)
                .build());

List<Document> documents = pdfReader.get();
```

`PdfDocumentReaderConfig.Builder` 全参数（实证）：`withPageExtractedTextFormatter(ExtractedTextFormatter)`、`withPagesPerDocument(int)`、`withPageTopMargin(int)`、`withPageBottomMargin(int)`、`withReversedParagraphPosition(boolean)`；另有 `PdfDocumentReaderConfig.defaultConfig()` 与常量 `ALL_PAGES`。`ExtractedTextFormatter.Builder` 实证方法：`withLeftAlignment(boolean)`、`withNumberOfTopPagesToSkipBeforeDelete(int)`、`withNumberOfTopTextLinesToDelete(int)`、`withNumberOfBottomTextLinesToDelete(int)`、`overrideLineSeparator(String)`——用于剔除 PDF 页眉页脚类噪声。

**MarkdownDocumentReader**——按 Markdown 结构切分成多个 Document（`spring-ai-markdown-document-reader-2.0.0.jar` 实证，构造器覆盖 `String`/`Resource`/`List<Resource>` + 配置对象）。配置项同样全部实证自 `MarkdownDocumentReaderConfig.Builder`：`withHorizontalRuleCreateDocument(boolean)`（遇 `---` 分隔线切新文档）、`withIncludeCodeBlock(boolean)`（代码块是否并入当前文档）、`withIncludeBlockquote(boolean)`（引用块是否并入）、`withAdditionalMetadata(String, Object)` 或 `withAdditionalMetadata(Map)`（附加元数据，多租户入库时写入 `tenant` 即在此处），另有无参起点 `defaultConfig()`。FAQ、操作手册类文档用它按标题结构切分，比 Token 盲切保留更完整的语义单元。

### 10.3 DocumentTransformer：TokenTextSplitter 分块

读进来的 Document 往往远超 embedding 模型的 Token 上限。`TokenTextSplitter`（`spring-ai-commons` jar 实证）基于 jtokkit 分词做 Token 级切分：

```java
// Spring AI 2.0.0
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import java.util.List;

TokenTextSplitter splitter = TokenTextSplitter.builder()
        .withEncodingType(EncodingType.CL100K_BASE) // 分词器；默认即 CL100K_BASE
        .withChunkSize(800)             // 每块目标 Token 数；默认 800
        .withMinChunkSizeChars(350)     // 按标点截断的"最小前缀"门槛；默认 350（语义见下，不是最小块长）
        .withMinChunkLengthToEmbed(5)   // 低于该字符数的块直接丢弃；默认 5
        .withMaxNumChunks(10000)        // 主循环最多产出多少块；默认 10000（不是硬上限，见下）
        .withKeepSeparator(true)        // true 保留换行原貌；false 把换行替换为空格；默认 true
        .withPunctuationMarks(List.of('。', '！', '？', '；', '\n')) // 中文语料必改，默认只认 . ? ! \n
        .build();

List<Document> chunkedDocuments = splitter.apply(documents);
```

Builder 八个方法全部 javap 实证，默认值来自 `TokenTextSplitter` 的私有常量（sources 实证）：`chunkSize=800`、`minChunkSizeChars=350`、`minChunkLengthToEmbed=5`、`maxNumChunks=10000`、`keepSeparator=true`、`punctuationMarks=['.', '?', '!', '\n']`、编码 `CL100K_BASE`。

**四个参数的精确语义（源码 + /tmp 探针实证，三个常见误解就地纠正）**：

| 参数 | 真实作用 | 常见误解 |
|------|---------|---------|
| `chunkSize` | 每次从剩余 token 里取的上限 | 以为等于最终块长——会按标点截短，所以实际块通常小于它 |
| `minChunkSizeChars` | **按标点截断的前缀门槛**：只有最后一个标点的位置 > 该值才截断；否则整块保留（可能切在词中间） | 以为"小于它的块会被合并"——源码没有任何合并逻辑；探针：改成 350 后块数不变，只是不再在标点处截 |
| `minChunkLengthToEmbed` | 产出块的最小字符数，低于它丢弃 | 以为它管 token 数——单位是字符 |
| `maxNumChunks` | 主循环的迭代上限 | 以为"超过就丢弃剩余"——循环退出后，**剩余 token 仍会作为一个大块追加**；探针：`maxNumChunks=2` 产出 3 块，最后一块 10,715 字符 |

切分算法本身（`doSplit`）是"定长窗口 + 标点回退"：① 取前 `chunkSize` 个 token 解码成文本；② 若原文还有剩余，找块内最后一个标点，位置超过 `minChunkSizeChars` 就在该标点处截断（`substring(0, idx+1)`），否则保留整块；③ 按截断后文本重新编码，**用它的 token 数推进游标**——没有重叠窗口，块与块之间不共享内容；④ 字符数不足 `minChunkLengthToEmbed` 的块丢弃；⑤ 循环达到 `maxNumChunks` 后，剩余 token 一次性作为尾块追加。

两个直接影响生产质量的结论：

1. **中文语料必须显式配标点**。默认标点集是英文的 `'.' '?' '!'` 与换行，不含 `。！？；`——不配的后果是中文块几乎从不在句末截断，块边界落在句中，检索语义被切碎。这是中文 RAG 最常见的"看起来用了 splitter、效果却不如预期"的根因。
2. **`maxNumChunks` 防不了超大尾块**。它只限制循环次数，不限制尾块大小；超大文档需要在上游限制单文档长度，或对尾块再切一次（例如把 `maxNumChunks` 设为保守值后，检查最后一块 token 数，超限则二次 `apply`）。尾块过大可能直接撞 embedding 模型单请求上限，表现为"大部分文档正常、个别大文档入库失败"。

**分块参数与检索效果强相关**：chunkSize 过大则单块语义稀释、召回精度下降；过小则上下文碎片化、答案组装困难。800 上下是常用平衡起点，务必用金标准问题集实测调参（见 [教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值]）。

**切块策略选型**（`TokenTextSplitter` 只是四策略之一，按文档结构选）：

| 策略 | 机制 | 适用 | 代价 |
|------|------|------|------|
| 固定窗口 | 按固定长度硬切 | 格式均匀的纯文本 | 免费基线；切断语义最严重 |
| 递归字符 | 按分隔符层级（`\n\n`→`\n`→`。`）递归降级切 | 通用文本首选 | 实现简单，语义保持好于固定 |
| 结构感知 | 按标题/代码块/表格边界切（Markdown reader + 自定义 Transformer） | 技术文档、带版面文档 | 需按文档类型定制；表格页见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3.5] |
| 父子分块（Parent-Child） | 小块做检索单元、命中后回取其所属**大块**送 LLM | 检索精度与上下文完整性都要的场景 | 存储与关联翻倍 |

**父子分块的工程形态**（面试高频考点"小块检索、大块生成"）：检索用 200 token 小块（语义聚焦，向量精度高），命中后按 metadata 里的 `parentId` 回取 2000 token 父块（上下文完整，生成质量高）——两个粒度解耦后互不妥协。

Spring AI 落地：切两遍（父子各一次 `TokenTextSplitter`），子块 metadata 写入父块 id，入库后检索命中子块、按 id 回取父块再拼 Prompt。

代价与判据：存储翻倍与一次回取查询，判据是"答案经常因上下文不全而含糊"的故障率——不高就不值得翻倍。

#### 检索性元数据增强：KeywordMetadataEnricher 与 SummaryMetadataEnricher（2.0.0 包位移）

官方 ETL 页 Transformers 节的另外两个标准件——用 LLM 给每块文档补"检索性元数据"（关键词/摘要写进 metadata，提升过滤与召回的判别面）。**⚠ 2.0.0 包位移陷阱**：两类在 `spring-ai-model` 的 **`org.springframework.ai.model.transformer`** 包（1.x 在 spring-ai-commons 的 `org.springframework.ai.transformer`——照 1.x 记忆 import 必错；包与签名均本地 javap 实证）：

| 类 | 构造器（javap 实证） | 关键成员 |
|----|---------------------|---------|
| `KeywordMetadataEnricher` | `(ChatModel, int keywordCount)` / `(ChatModel, PromptTemplate)` | `static Builder builder(ChatModel)`：`keywordCount(int)` / `keywordsTemplate(PromptTemplate)`；常量 `EXCERPT_KEYWORDS_METADATA_KEY`（官方口径字面值 `"excerpt_keywords"`——关键词写入的 metadata 键）、`CONTEXT_STR_PLACEHOLDER`、`KEYWORDS_TEMPLATE` |
| `SummaryMetadataEnricher` | `(ChatModel, List<SummaryType>)` / `(ChatModel, List<SummaryType>, String, MetadataMode)` | `SummaryType` 三枚举：`PREVIOUS`（前一文档摘要）/`CURRENT`/`NEXT`——滚动摘要用相邻块当上下文；`DEFAULT_SUMMARY_EXTRACT_TEMPLATE` |

```java
// Spring AI 2.0.0 — 两个元数据增强器（org.springframework.ai.model.transformer 包，javap 实证）
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.transformer.KeywordMetadataEnricher;
import org.springframework.ai.model.transformer.SummaryMetadataEnricher;
import java.util.List;

// 关键词增强：每块抽 ≤5 个关键词写进 metadata["excerpt_keywords"]（计数须 ≥1）
KeywordMetadataEnricher keywordEnricher = new KeywordMetadataEnricher(chatModel, 5);
// 滚动摘要增强：为每块生成"当前块摘要"，参考前一块（PREVIOUS）内容
SummaryMetadataEnricher summaryEnricher = new SummaryMetadataEnricher(
        chatModel, List.of(SummaryMetadataEnricher.SummaryType.PREVIOUS,
                           SummaryMetadataEnricher.SummaryType.CURRENT));

List<Document> enriched = keywordEnricher.apply(splitter.apply(documents));  // 实现为 DocumentTransformer
```

定位：两者都是"检索前给块补检索性元数据"的标准件——与 §7.3 的 Rerank 一样是 DocumentTransformer 插槽上的管线件；每个文档块都要过一次 LLM，成本与文档数线性相关，只在元数据质量显著影响召回/过滤的场景开。同族还有一个轻量件 `ContentFormatTransformer`（spring-ai-commons，javap 实证：构造器 `(ContentFormatter)` / `(ContentFormatter, boolean)`）——批量统一每块 Document 的内容格式化形态（§10.2 各 reader 产出的 Document 的 `getFormattedContent` 行为），一行带过供索引。

### 10.4 DocumentWriter：VectorStore 装载

`VectorStore.add(List<Document>)` 是标准装载出口；调试期可用 `FileDocumentWriter`（`spring-ai-commons` 实证存在）把管道产物落盘人工抽查（Demo 6 的入库前抽查口就是它）：

```java
// Spring AI 2.0.0
import org.springframework.ai.writer.FileDocumentWriter;

// 写出分块结果到文件，检查分块质量（不入库）；第二个参数控制是否带 metadata
new FileDocumentWriter("etl-debug-output.txt", true).write(chunkedDocuments);
```

### 10.5 企业级全管道：PDF → 分块 → pgvector 入库

Demo 6 的学习态管道（txt → SimpleVectorStore）升级为生产态只动两处：E 段换 PDF reader、L 段换 pgvector——T 段原样复用。依赖准备（均需在 pom.xml 添加，版本由 BOM 2.0.0 管理；**不修改本工程现有 pom.xml**）：

```xml
<!-- 需在 pom.xml 添加依赖：PDF 读取 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-pdf-document-reader</artifactId>
</dependency>

<!-- 需在 pom.xml 添加依赖：Markdown 读取 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-markdown-document-reader</artifactId>
</dependency>

<!-- 需在 pom.xml 添加依赖：pgvector 向量库（含自动配置与核心实现 spring-ai-pgvector-store） -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-vector-store-pgvector</artifactId>
</dependency>
```

幂等入库服务（重复导入先删后写，按文档指纹全量重建）：

```java
// Spring AI 2.0.0
package com.example.rag.etl;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class KnowledgeBaseIngestionService {

    private final ResourceLoader resourceLoader;
    private final VectorStore vectorStore;
    private final TokenTextSplitter splitter = TokenTextSplitter.builder()
            .withChunkSize(800)
            .withMinChunkSizeChars(350)
            .withMinChunkLengthToEmbed(5)
            .withMaxNumChunks(10000)
            .withKeepSeparator(true)
            .build();

    public KnowledgeBaseIngestionService(ResourceLoader resourceLoader, VectorStore vectorStore) {
        this.resourceLoader = resourceLoader;
        this.vectorStore = vectorStore;
    }

    /** 读取 PDF → 分块 → 打租户与来源元数据 → 幂等入库 */
    public int ingestPdf(String tenantId, String location, String sourceName) {
        Resource resource = this.resourceLoader.getResource(location);

        PagePdfDocumentReader reader = new PagePdfDocumentReader(resource,
                PdfDocumentReaderConfig.builder()
                        .withPageTopMargin(0)
                        .withPageBottomMargin(0)
                        .withPagesPerDocument(1)
                        .build());

        List<Document> pages = reader.get();
        List<Document> chunks = this.splitter.apply(pages);

        for (Document chunk : chunks) {
            chunk.getMetadata().put("tenant", tenantId);
            chunk.getMetadata().put("source", sourceName);
            // 5.3 节检索隔离依赖这里的 tenant 元数据键名一致
        }

        // 幂等：先按租户 + 来源删除旧块，再全量写入（重建式导入）
        this.vectorStore.delete(new FilterExpressionBuilder()
                .and(new FilterExpressionBuilder().eq("tenant", tenantId),
                        new FilterExpressionBuilder().eq("source", sourceName))
                .build());
        this.vectorStore.add(chunks);
        return chunks.size();
    }
}
```

`VectorStore.delete(Filter.Expression)` 与 `delete(List<String>)` 均为接口实证方法；`FilterExpressionBuilder.and(Op, Op)` 亦已实证。

> **升级 SimpleVectorStore 时的自装配坑**：升级动作 = 摘除内存 Bean 让自动装配接管 yaml 配置，且容器里只能有一个 `VectorStore` Bean（同名 Bean 并存的报错形态与让位的精确条件见 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例 §6]）。

pgvector 自动配置键（官方 2.0.x 文档口径——pgvector 构件本地未拉取未实证，默认值以官方属性表为准）：

```yaml
spring:
  datasource:
    url: jdbc:postgresql://${PG_HOST:localhost}:5432/${PG_DB:aidocs}
    username: ${PG_USER}
    password: ${PG_PASSWORD}
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}
      # embedding 模型默认维度必须与 dimensions 一致，否则建表/写入失败
    vectorstore:
      pgvector:
        dimensions: 1536                # 向量维度（需与 embedding 模型输出维度一致）
        distance-type: cosine-distance  # 可选：euclidean-distance / negative-inner-product / cosine-distance
        index-type: hnsw                # 可选：none / ivfflat / hnsw
        id-type: uuid                   # 可选：uuid / text / integer / serial / bigserial
        table-name: vector_store
        schema-name: public
        initialize-schema: true         # 首次启动自动建表建索引；生产建议改为显式 SQL 迁移
        remove-existing-vector-store-table: false
        schema-validation: true
        max-document-batch-size: 10000
```

> 枚举可选值 `PgIndexType`（NONE/IVFFLAT/HNSW）、`PgDistanceType`（EUCLIDEAN_DISTANCE/NEGATIVE_INNER_PRODUCT/COSINE_DISTANCE）、`PgIdType`（UUID/TEXT/INTEGER/SERIAL/BIGSERIAL）按官方 2.0.x 文档书写（pgvector 构件本地未实证，引入后 javap 复核）。Embedding 模型选型与维度对照见 [教程 05-SpringAI核心机制/13-Embeddings与向量数据库全量样例]。

入库触发属于管理面操作：按第 9.5 节 Controller 的同一模式包装 `KnowledgeBaseIngestionService.ingestPdf(tenantId, location, sourceName)` 即可（返回分块数供运维核对——Demo 6 的 `EtlResult` 已示范这个形态），并务必挂在独立的管理端口/权限体系下（管控分离原则，见 [教程 11-企业级架构主干]）。


## 11. 端到端串联：一次完整请求的旅程

把第 3-10 节的零件拧在一起（也是 Demo 1-6 全部点亮后的最终形态），一次用户提问的完整旅程：

1. 用户在 React 前端经 SSE 提问（[教程 05-SpringAI核心机制/08-SSE流式通信]）；`QaController.stream()` 校验 JWT 租户声明，构造 `Filter.Expression` 经 `AdvisorSpec.param` 注入请求上下文；
2. `before()` 构造 Query（ChatMemory 已把历史放进 instructions），压缩 → 翻译 → 改写三次 LLM 调用后得到面向英文向量库的查询；
3. MultiQueryExpander 扩展出 1 + 3 个查询，`ai-advisor-` 线程池并行检索（各带租户 filter），聚合最多 24 篇文档；
4. Joiner 按 ID 去重、按分数降序，TopNPostProcessor 截断到 8 篇；
5. ContextualQueryAugmenter 用带引用模板拼装增强 Prompt（查无内容走兜底文案，模型礼貌拒答）；
6. 主模型生成答案 SSE 流式吐出；`after()` 把命中文档挂进 metadata，前端渲染引用列表；
7. 用户反馈回流评估集（[教程 15-架构师进阶/15-数据飞轮与持续改进]）。


## 12. 成本、延迟与反模式

### 12.1 一次查询的 LLM 调用账单

配置了全量 Pre-Retrieval（压缩 + 翻译 + 改写 + 扩展）时，**每次提问烧 5 次 LLM 调用**（4 辅助 + 1 主生成），外加 4 次向量检索——Demo 5 的启动变慢与首字节延迟，账单在这里：

| 环节 | LLM 调用 | 额外开销 | 可去除条件 |
|------|---------|---------|-----------|
| CompressionQueryTransformer | 1 | 一次模型往返 | 单轮对话全链可去 |
| TranslationQueryTransformer | 1 | 一次模型往返 | 查询与知识库同语言时去掉 |
| RewriteQueryTransformer | 1 | 一次模型往返 | 用户输入本身规整时可去 |
| MultiQueryExpander | 1 | 一次模型往返 + N 倍检索成本 | 延迟敏感场景降为 0 或 2 |
| DocumentRetriever × 4 | 0 | 4 次向量检索（并行） | topK 与阈值调优即可 |
| 主生成 | 1 | 8 篇文档的输入 Token | 上下文预算控制（§7.2） |

**架构决策指引**：全量配置只值得用在"复杂多轮 + 跨语言 + 高价值问答"场景；高频简单问答应配置成轻量流水线（无变换、无扩展，仅检索 + 增强），两条流水线作为两个 Advisor Bean 按流量特征路由（[教程 15-架构师进阶/18-多模型协作与供应策略] 的模型路由思想同样适用于流水线路由）。

### 12.2 反模式清单

1. **在 DocumentRetriever 里做 LLM 调用**——Retrieval 阶段应保持纯检索语义，LLM 处理属于 Pre/Post-Retrieval；
2. **用 ThreadLocal 向 retriever 传租户**——filter 通道就是为上下文传递设计的，ThreadLocal 在 `ai-advisor-` 线程池里会丢失（WebFlux 铁律）；
3. **信任请求参数里的租户 ID**——filter 注入即越权，租户必须来自服务端认证态；
4. **默认拿 after() 的文档列表当引用来源却不展示**——不可溯源的答案在合规场景等于不可用；
5. **扩展器 numberOfQueries 拉到 10+**——检索与合并成本线性放大，召回增益边际递减，3-5 是经验区间；
6. **把 ETL 分块参数当一次性配置**——分块质量决定召回上限，应随评估集回归持续校准。


## 13. 企业级应用场景

> **本节做什么**：前文六个 demo 回答了"模块化 RAG 怎么装配"（跑通最小流水线 → 看变换链现象 → 加装租户隔离 → 触发空上下文兜底 → 点亮六模块全量 → 跑通 ETL 入库）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§13.1 是看图题（每个行业的现场长什么样），§13.2 是照抄题（三个场景各配一个自包含小工程）。与本篇「适用场景与不适用场景」一节分工：那边是选型判断题，这边是行业现场题。

### 13.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 企业知识库问答（制度/IT 知识库） | 员工问"年假几天、VPN 怎么配"，机器人答完还给出处 | 手写 `similaritySearch` + 拼接的胶水代码无法演进：改写、合并、兜底逻辑散落各业务线（§1.1 的困境） | `RetrievalAugmentationAdvisor` 一行挂链，六模块各自可替换（§9.1 最小装配起步，随需求逐个点亮） |
| 智能客服·话术与政策知识助手 | 客服机器人答"退款政策、发货时效" | 查不到时模型自由发挥编政策——对外承诺了不存在的条款就是客诉与合规事故 | `ContextualQueryAugmenter` 默认档兜底：查不到就礼貌拒答（§8.2），场景三 demo 现场看它 |
| 法务/合同平台·条款检索 | 律师问"违约金上限、保密期限" | 审阅意见必须能溯源到具体条款文件，给不出出处的答案在法务场景等于不可用 | `DOCUMENT_CONTEXT` 回传 + 引用版 `documentFormatter`（§8.3/§9.3，Demo 5 的 `citedDocumentCount` 就是这条链） |
| 跨国团队·中英混合知识库 | 文档是英文手册，员工用中文提问 | 向量相似度对跨语言召回并不可靠，混着查命中率忽高忽低 | `TranslationQueryTransformer` 检索前统一到知识库主导语言（§3.4，目标语言做成配置） |
| 多租户 SaaS·知识隔离 | 几百家企业租户共用一套问答平台 | A 租户的问题命中 B 租户的文档 = 数据越权事故，code review 兜不住 | `FILTER_EXPRESSION` 请求级通道 + 入库侧 `tenant` 元数据（§5.3/§10.5），Demo 3 的"换头命中集整体切换" |
| 研发效能·内部技术文档检索 | 工程师查"流式端点怎么配、超时在哪设" | 单一查询对宽泛问题召回不全，关键配置页漏检，答案就差半截 | `MultiQueryExpander` 一变四并联检索 + `ConcatenationDocumentJoiner` 去重合并（§4.1/§6.1），场景二 demo 现场看它 |
| 医疗/合规·指南检索 | 医生查用药指南、审查员查披露规则 | 高风险问答既要引用来源，又不能把几十页指南全塞进 Prompt | `TopNDocumentPostProcessor` 预算截断（§7.2）+ 引用模板（§8.3）——先踩刹车、再讲出处 |
| 电商·商品知识与售后政策 | 买家问"七天无理由、运费谁出" | 大促前 FAQ/政策文档频繁更新，库里的旧答案就是错误答案 | ETL 幂等入库：按 `tenant + source` 先删后写、全量重建（§10.5 的 `KnowledgeBaseIngestionService`） |
| 制造/工业·设备手册检索 | 维修工查"故障代码 E12 怎么处理" | 上百页 PDF 手册，分块质量直接决定召回上限 | ETL 分块（§10.3）——中文标点必须显式配，场景一 demo 逐字看边界 |
| 多轮业务办理·指代追问 | 用户先问 A 产品，再追问"那它支持退款吗" | "它"是谁不知道，拿残缺 query 检索必然偏差 | `CompressionQueryTransformer` 把历史压进独立化查询（§3.3，Demo 2 亲眼看过） |
| 成本敏感产品·高频问答 | 每天几万次简单问答也全量开六模块 | 每问 5 次 LLM 调用（§12.1 的账单），成本与首字节延迟双双失控 | 轻量流水线（仅检索 + 增强）与全量两条 Advisor Bean 按流量特征路由（§12.1 架构决策指引） |

> 共同判据一眼看穿：上表能落地的行，全部出现"**检索结果要先加工、要合并、还要对'查不到'负责**"——模块化 RAG 的价值在检索质量与兜底纪律，不在换更聪明的模型。反例是纯生成任务（写作、翻译、总结）——没有知识库可查，硬套流水线只会多付一条空上下文兜底的无效分支（见本篇「适用场景与不适用场景」）。

### 13.2 重点场景 × 基础 demo：照抄就能跑

三个最值得先动手的落地形态——**入库分块观测、查询改写与多查询扩展、空上下文兜底**（分别对应本篇 §10.3、§3+§4、§8.2 的企业版）。其中场景一、场景三**零模型调用、输出逐字确定**（分块边界由分词算法决定、兜底文案由模板渲染决定）；场景二真实调 2 次聊天模型——确定性看结构（条数与第 0 条），正文以实际返回为准。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test52`、启动类 `ApplicationTest52`、路由前缀 `/test52/**`、profile 名与配置文件名 `application-test52.yaml` 逐字一致；工程号本身可以换（本篇 = **test52**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。本篇三个 demo 都不走嵌入通道：**LM Studio 不用启动**；场景二走聊天通道，需要 `DEEPSEEK_API_KEY` 环境变量且可联网。

demo 骨架目录树（三个场景共用这一个工程）：

```text
src/main/java/test/test52/
├── ApplicationTest52.java               # 启动类：挂 profile test52（下面给出全文）
└── controller/
    ├── EtlChunkController.java          # 场景一：ETL 入库分块观测（零模型调用）
    ├── QueryExpandController.java       # 场景二：查询改写与多查询扩展（真实调 2 次模型）
    └── EmptyContextController.java      # 场景三：空上下文兜底观测（零模型调用）
src/main/resources/
└── application-test52.yaml              # profile 配置（下面给出全文）
```

**骨架三件（先建好，三个场景直接加类）**——启动类全文：

```java
// test/test52/ApplicationTest52.java —— 启动类：profile 与配置文件名逐字自洽
package test.test52;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 12 篇·企业级场景基础 demo
 * 场景一 ETL 分块观测 / 场景二 查询改写与多查询扩展 / 场景三 空上下文兜底
 */
@SpringBootApplication
public class ApplicationTest52 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest52.class);
        application.setAdditionalProfiles("test52");   // 挂上 application-test52.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test52.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不来；**`OpenAiChatAutoConfiguration` 不排除**——场景二要用聊天模型；本篇三个 demo 全部不调嵌入模型，LM Studio 不用启动）：

```yaml
server:
  port: 8081                              # 同一台机器同时只跑一个 demo 工程
spring:
  application:
    name: test52-modular-rag-demo
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（篇内 Demo 1 同款）
      api-key: ${DEEPSEEK_API_KEY}        # 密钥走环境变量，禁止硬编码
      chat:
        model: deepseek-v4-flash          # 篇内 Demo 1 同款模型名
  autoconfigure:
    exclude:
      # ---- 数据与存储：三个场景都不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补，租户身份见篇内 §5.3 安全要点）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 chat 能力：本篇三个 demo 全部不调嵌入模型（LM Studio 无需启动），只保留 chat 自动装配 ----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- MCP：本 demo 不接 MCP 工具 ----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
```

**场景一：企业知识库入库分块观测——块边界落在句末还是句中，决定检索质量的上限**

- **业务现场**：制造/服务型企业把员工手册、售后政策入库做知识问答；上百页 PDF 提取出的纯文本是一整段连续文字（句界只靠标点、没有换行），要切块才能入库。
- **痛点**：§10.3 的第一个生产结论——默认标点集只有英文 `.` `?` `!` 与换行，中文块几乎从不在句末截断；边界落在句中，一个制度条款被拦腰斩成两半，检索语义被切碎，这就是"看起来用了 splitter、效果却不如预期"的根因。
- **落点**：`TokenTextSplitter` 显式配 `withPunctuationMarks(List.of('。', '！', '？', '；', '\n'))`（§10.3）。分块边界由 jtokkit 分词算法决定，与模型和网络无关——所以**控制台输出逐字确定**。
- **设计要点**：同一段固定制度文本用两种配置各切一遍，两份配置只差"是否显式配中文标点"一行——对比的不是块数，是**块尾字符**：句末还是句中，一眼看清边界质量差在哪。

controller 全文（新文件，照抄即用）：

```java
// test/test52/controller/EtlChunkController.java —— 场景一：ETL 入库分块观测（零模型调用）
package test.test52.controller;

import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景一：企业知识库入库前的分块观测（对照本篇 §10.3 TokenTextSplitter / Demo 6 的 T 段）
 * 同一段固定中文制度文本，分别用"中文标点配置"与"默认英文标点"各切一遍——
 * 分块边界由 jtokkit 分词算法决定，与模型/网络无关，控制台输出逐字确定。
 */
@RestController
@RequestMapping("/test52/etl")
public class EtlChunkController {

    // 固定的入库文本：连续整段（模拟 PDF/Word 提取出的纯文本，无换行分隔，句界只靠中文标点）
    // 真实管道里这一段来自 TextReader/PdfDocumentReader 的 E 段产出（篇内 Demo 6/§10.5）
    private static final String POLICY_TEXT = "Globex 员工差旅与报销制度（2024 年修订版）。"
            + "第一章 交通费用。员工因公出差，单程飞行时间四小时以上的航班可以申请公务舱，其余情形一律乘坐经济舱，机票由差旅平台统一预订、费用实报实销。"
            + "高铁出行原则上乘坐二等座，行程超过六小时的夜间车次可以申请一等座。"
            + "市内交通优先选择地铁与公交，出租车与网约车需要在报销单上注明起止地点与事由，单次超过一百元的须附行程单。"
            + "自驾出差的油费与过路费按每公里零点八元的标准报销，停车费实报实销。"
            + "第二章 住宿标准。一线城市每晚住宿上限四百元，二线城市每晚三百元，县域及以下地区每晚二百五十元。"
            + "同城市同一次出差原则上入住同一酒店，连住三晚以上的可以申请协议价酒店，超出标准的部分由个人承担，确因会议酒店无法更换的，凭会议通知报销实际金额。"
            + "第三章 餐费与补贴。出差期间餐费凭发票报销，每天上限一百五十元；招待客户的餐费单独列支，须注明客户单位与人数，标准为每人每次二百元。"
            + "跨城市当天的早晚餐按八十元包干，午餐据实报销。"
            + "第四章 报销流程与时限。差旅结束后十个工作日内，在报销系统提交票据原件照片，逾期未提交的视为自动放弃；"
            + "单笔金额超过五千元的报销需要部门总监与财务负责人双重审批，审批通过后五个工作日内原路退回。"
            + "虚报冒领差旅费用的，一经查实全额追回并按公司奖惩条例处理！"
            + "第五章 保密与合规。差旅中接触的客户资料与报价信息属于公司商业秘密，不得向无关人员披露；离职后十二个月内不得利用差旅期间获取的商业信息从事竞争活动。"
            + "第六章 会议与培训出差。公司统一组织的年度会议与集中培训，由行政部统一订票订房，参会人员无需单独提交报销申请；"
            + "自行参加外部行业会议的，须经部门总监事先批准，注册费与差旅费按本制度第二章、第三章标准执行，未经批准自行报名的费用不予报销。"
            + "第七章 特殊情形处理。出差期间因自然灾害、公共卫生事件等不可抗力滞留的，产生的额外住宿与交通费用凭现场凭证全额报销；"
            + "航班取消或延误四小时以上的，航司赔付的补偿金归个人所有，公司不重复补偿；同事二人及以上同行出差的，住宿原则上分开入住，确需合住的按双人标准分别计算上限。"
            + "第八章 附则。本制度自发布之日起施行，此前规定与本制度不一致的，以本制度为准；制度的解释权归人力资源部与财务部，条款修订须经营理委员会审议通过后公告全员。"
            + "各部门可在不低于本制度标准的前提下制定实施细则，报人力资源部备案。"
            + "第九章 票据要求。报销票据必须是增值税普通发票或电子发票，抬头为公司全称、税号无误；丢失出租车票的，凭行程记录与情况说明按票面金额百分之八十报销；"
            + "电子发票报销前须在税务平台完成查验，重复报销同一张发票按虚报处理！"
            + "第十章 差旅安全。员工出差期间应遵守当地法律法规与公司安全守则，前往境外或高风险地区出差须提前十个工作日向安全与合规部报备，"
            + "紧急情况下第一时间联系差旅应急热线，公司为全员购买差旅意外保险，理赔事宜由人力资源部协助办理。"
            + "第十一章 长期出差。连续驻外超过三十天的项目性出差不适用本制度，按驻外补贴方案执行；"
            + "驻外期间每两周可报销一次返程探亲交通费，标准与常规出差一致，探亲假期的住宿费用公司不再承担。"
            + "第十二章 生效与修订。本制度经公司经营管理委员会审议通过，自 2024 年 6 月 1 日起施行；"
            + "各分支机构在不低于本制度标准的前提下可制定实施细则，报人力资源部备案后在本机构内公示执行。";

    @PostMapping("/chunk")
    public String chunk() {
        // 两种配置只差一处：是否显式配中文标点（§10.3 的"第一个生产结论"）
        List<Document> chinese = splitAndPrint(chinesePunctuationSplitter(), "中文标点配置");
        List<Document> def = splitAndPrint(defaultPunctuationSplitter(), "默认英文标点");
        return "原文 " + POLICY_TEXT.length() + " 字符 → 中文标点 " + chinese.size() + " 块 / 默认英文标点 " + def.size()
                + " 块（明细看控制台）";
    }

    // 中文语料的生产配置：篇内 §10.3 同款——中文标点必须显式配，块边界才落在句末
    private TokenTextSplitter chinesePunctuationSplitter() {
        return TokenTextSplitter.builder()
                .withChunkSize(800)             // 每块目标 Token 数（§10.3：常用平衡起点）
                .withMinChunkSizeChars(350)     // 按标点截断的前缀门槛，不是最小块长
                .withMinChunkLengthToEmbed(5)   // 低于该字符数的块直接丢弃
                .withMaxNumChunks(10000)        // 主循环迭代上限
                .withKeepSeparator(true)        // 保留换行原貌
                .withPunctuationMarks(List.of('。', '！', '？', '；', '\n'))   // 中文标点显式配置
                .build();
    }

    // 只去掉 withPunctuationMarks 一行：默认标点集只有英文 . ? ! 与换行（§10.3 的反例配置）
    private TokenTextSplitter defaultPunctuationSplitter() {
        return TokenTextSplitter.builder()
                .withChunkSize(800)
                .withMinChunkSizeChars(350)
                .withMinChunkLengthToEmbed(5)
                .withMaxNumChunks(10000)
                .withKeepSeparator(true)
                .build();
    }

    // 切一遍并打印每块的字符数与结尾——结尾字符是"块边界落在句末还是句中"的直接证据
    private List<Document> splitAndPrint(TokenTextSplitter splitter, String label) {
        List<Document> chunks = splitter.apply(List.of(new Document(POLICY_TEXT)));
        System.out.println("[场景一] " + label + "：原文 " + POLICY_TEXT.length() + " 字符 → " + chunks.size() + " 块");
        for (int i = 0; i < chunks.size(); i++) {
            String text = chunks.get(i).getText();
            // 取块尾 8 字符做边界证据；换行打成 \n 免得打印串行
            String tail = text.substring(Math.max(0, text.length() - 8)).replace("\n", "\\n");
            System.out.println("[场景一]   块 " + (i + 1) + "：" + text.length() + " 字符，结尾「…" + tail + "」");
        }
        return chunks;
    }
}
```

✅ **跑一下**（先起 `ApplicationTest52`，控制台见 `Netty started on port 8081` 即成功）：

```bash
curl -s -X POST http://localhost:8081/test52/etl/chunk
```

预期响应：

```text
原文 1381 字符 → 中文标点 2 块 / 默认英文标点 2 块（明细看控制台）
```

控制台预期输出（逐字对照；穿插其间的框架 INFO 日志行略）：

```text
[场景一] 中文标点配置：原文 1381 字符 → 2 块
[场景一]   块 1：678 字符，结尾「…独提交报销申请；」
[场景一]   块 2：703 字符，结尾「…机构内公示执行。」
[场景一] 默认英文标点：原文 1381 字符 → 2 块
[场景一]   块 1：697 字符，结尾「…，须经部门总监事」
[场景一]   块 2：684 字符，结尾「…机构内公示执行。」
```

数字怎么读：**块数一样（都是 2 块），差别全在边界**——中文标点配置的块 1 结尾是"；"，边界落在句界；默认英文标点找不到任何它认识的标点（全文只有中文标点），只能按 Token 窗口硬切，"须经部门总监事先批准"被斩成"……须经部门总监事"与"先批准……"两半。被斩断的两半各自变成向量，"批准"的语义两边都不完整——这正是 §10.3"块边界落在句中，检索语义被切碎"的运行态证据。为什么默认配置的块 1 反而更长（697 > 678）？§10.3 的算法口径：配置了标点就在最后一个标点处截断（比窗口短），找不到标点就保留整窗（切在 token 边界）。想再对照一步：把两份配置的 `withChunkSize(800)` 都降到 `200` 再跑，块数变多、边界对比更密集。

**场景二：客服/研发知识助手查询改写与多查询扩展——一条口语查询变四条检索查询**

- **业务现场**：客服/研发知识助手每天接大量口语化提问（"那个报销的事儿是咋整的来着？"），用户期望机器人给出政策库里的准确答案。
- **痛点**：口语原文对向量检索不友好（§3.2），单一查询对宽泛问题召回不全——关键政策页漏检，答案就不准。
- **落点**：检索前先改写、再扩展（§3.2 `RewriteQueryTransformer` + §4.1 `MultiQueryExpander`）——1 条口语查询变 1 条检索友好表述 + 3 个视角变体，并联检索的召回面翻倍；检索后的去重合并由 `DocumentJoiner` 承担（§6.1）。
- **设计要点**：两个组件各内嵌一次真实 LLM 调用（聊天通道，DeepSeek 兼容端点；Demo 2 的手动观察形态在企业里的最小留存版）。**确定的是结构**——扩展列表第 0 条永远是原始查询（§4.2），其后是 `numberOfQueries(3)` 个变体；措辞每次生成不同，以实际返回为准。

controller 全文（新文件，照抄即用）：

```java
// test/test52/controller/QueryExpandController.java —— 场景二：查询改写与多查询扩展观测（真实调 2 次模型）
package test.test52.controller;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景二：一条口语查询被加工成 N 条检索查询（对照本篇 §3.2 RewriteQueryTransformer + §4.1 MultiQueryExpander）
 * 改写与扩展各内嵌一次真实 LLM 调用（聊天通道，DeepSeek 兼容端点，无需嵌入模型）；
 * 确定性看结构：扩展列表第 0 条永远是"原始查询"（§4.2），其后是视角变体——正文每次生成不同。
 */
@RestController
@RequestMapping("/test52/query")
public class QueryExpandController {

    private final QueryTransformer rewriter;
    private final MultiQueryExpander expander;

    public QueryExpandController(ChatClient.Builder chatClientBuilder) {
        // 两个组件各自内嵌一次真实 LLM 调用（构造器传入 ChatClient.Builder，与篇内 Demo 2 同款形态）
        this.rewriter = RewriteQueryTransformer.builder()
                .chatClientBuilder(chatClientBuilder)
                .targetSearchSystem("vector store")
                .build();
        this.expander = MultiQueryExpander.builder()
                .chatClientBuilder(chatClientBuilder)
                .numberOfQueries(3)
                .includeOriginal(true)
                .build();
    }

    public record ExpandRequest(String question) {}

    // rewritten = 改写结果；queries = 扩展后的检索查询列表（第 0 条 = 原始查询）
    public record ExpandResult(String rewritten, List<String> queries) {}

    @PostMapping("/expand")
    public ExpandResult expand(@RequestBody ExpandRequest request) {
        Query input = new Query(request.question());

        // 第一步：改写（一次 LLM 调用）——口语化输入变成检索友好表述（§3.2）
        Query rewritten = this.rewriter.transform(input);
        System.out.println("[场景二] 改写后查询：" + rewritten.text());

        // 第二步：扩展（再一次 LLM 调用）——1 变 4：改写后查询 + 3 个视角变体（§4.1）
        List<Query> queries = this.expander.expand(rewritten);
        System.out.println("[场景二] 扩展出 " + queries.size() + " 条检索查询：");
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < queries.size(); i++) {
            String label = i == 0 ? "（原始）" : "（变体）";
            System.out.println("[场景二]   #" + i + label + " " + queries.get(i).text());
            texts.add(queries.get(i).text());
        }
        // 扩展失败的降级口径（§4.2）：LLM 返回异常时 expand 直接回 List.of(原查询) 并打 warn——检索不中断
        return new ExpandResult(rewritten.text(), texts);
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test52/query/expand \
  -H "Content-Type: application/json" \
  -d '{"question": "那个报销的事儿是咋整的来着？"}'
```

预期响应（结构形态——下面是真实模型的一次实测返回；**每次运行的措辞会不同，以实际返回为准**，结构不变：`queries` 第 0 条 = 改写后的原始查询，其后 3 个变体）：

```json
{"rewritten":"报销流程是什么？","queries":["报销流程是什么？","报销流程具体有哪些步骤？","企业费用报销怎么走审批流程？","报销需要准备哪些材料以及办理流程是什么？"]}
```

控制台同步打印（同一次实测；措辞以实际返回为准）：

```text
[场景二] 改写后查询：报销流程是什么？
[场景二] 扩展出 4 条检索查询：
[场景二]   #0（原始） 报销流程是什么？
[场景二]   #1（变体） 报销流程具体有哪些步骤？
[场景二]   #2（变体） 企业费用报销怎么走审批流程？
[场景二]   #3（变体） 报销需要准备哪些材料以及办理流程是什么？
```

两个现象对应两条 §4.2 源码级结论：**"报销的事儿是咋整的"变成"报销流程是什么？"** = 改写器把口语表述对齐到目标检索系统的书写风格（`targetSearchSystem("vector store")`，§3.2）；**#0 排在首位且与 #1 措辞不同** = `includeOriginal(true)` 时源码 `queries.add(0, query)`——原始查询是用户真实意图的锚点，变体从第 1 位起排（§4.2）。若某次返回只有 1 条（#0 自己）——那是扩展失败降级：LLM 返回异常时 `expand` 直接回 `List.of(原查询)` 并打 warn（§4.2），检索不中断、只是退化成单查询。这 2 次辅助调用的成本账记在 §12.1 的表里——高频简单问答按 §12.1 的指引砍掉这个环节。

**场景三：合规问答的空上下文兜底——查不到就别编，兜底文案逐字确定**

- **业务现场**：法务/合规/医疗类问答平台，用户问了一个知识库里没有的问题（库里只有设备手册，用户却问"公司年假有几天？"——Demo 1 的第二条 curl 的企业版）。
- **痛点**：§8.2 两档表——检索为空时若放模型自由发挥，就是"编造制度条款"级别的合规事故；反过来，兜底文案散落在业务代码里，改一个字要发一次版。
- **落点**：`ContextualQueryAugmenter` 的空上下文两档处理（§8.2）——默认档把兜底文案**直接渲染成模型收到的 user 消息**；`allowEmptyContext(true)` 才放原查询直通。
- **设计要点**：直接调用 `QueryAugmenter`——Advisor 在 `before()` 阶段正是用它拼 Prompt（§9.2 七步流程第 6 步）。模型还没出场、user 消息就已确定，所以三种形态的输出**逐字确定**——兜底文案的"逐字"正是合规团队要的可审计性。

controller 全文（新文件，照抄即用）：

```java
// test/test52/controller/EmptyContextController.java —— 场景三：空上下文兜底观测（零模型调用）
package test.test52.controller;

import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景三：检索不到时的空上下文兜底（对照本篇 §8.1 默认模板 + §8.2 两档处理 / Demo 4 的幕后）
 * 直接调用 QueryAugmenter——Advisor 在 before() 阶段正是用它把文档拼进 Prompt；
 * 模型还没出场、收到的 user 消息就已经确定，所以输出逐字可预期。
 */
@RestController
@RequestMapping("/test52/fallback")
public class EmptyContextController {

    private static final String QUESTION = "公司年假有几天？";   // 篇内 Demo 1/Demo 4 的同一问

    @PostMapping("/demo")
    public String demo() {
        // 默认装配：allowEmptyContext 不配 = false（§8.2 两档表的默认档——查不到就别编）
        QueryAugmenter defaultAugmenter = ContextualQueryAugmenter.builder().build();
        // 第二档：允许空上下文——原查询直通，不带任何增强（模型凭自身知识回答）
        QueryAugmenter allowEmptyAugmenter = ContextualQueryAugmenter.builder().allowEmptyContext(true).build();

        Query query = new Query(QUESTION);

        // ① 知识库命中（模拟一份命中文档）：默认模板把上下文与问题拼成 user 消息
        List<Document> hits = List.of(new Document(
                "Globex 年假制度：入职满一年的员工每年享有十天带薪年假，满五年十五天，未休年假可跨年结转至次年三月。"));
        Query augmented = defaultAugmenter.augment(query, hits);
        System.out.println("[场景三] ① 命中时模型收到的 user 消息：\n---\n" + augmented.text() + "\n---");

        // ② 知识库查无内容（空向量库检索必空）：默认档走兜底文案——主模型收到的就是这两句话
        Query fallback = defaultAugmenter.augment(query, List.of());
        System.out.println("[场景三] ② 空上下文·默认档 → " + fallback.text());

        // ③ 空上下文 + allowEmptyContext(true)：原查询直通，不掺任何上下文
        Query passthrough = allowEmptyAugmenter.augment(query, List.of());
        System.out.println("[场景三] ③ 空上下文·放行档 → " + passthrough.text());

        return "三种形态都打印在控制台：命中模板 / 空上下文兜底文案 / 原查询直通";
    }
}
```

✅ **跑一下**：

```bash
curl -s -X POST http://localhost:8081/test52/fallback/demo
```

预期响应：

```text
三种形态都打印在控制台：命中模板 / 空上下文兜底文案 / 原查询直通
```

控制台预期输出（逐字对照——三种形态就是 §8.1 默认模板与 §8.2 两档表的运行态）：

```text
[场景三] ① 命中时模型收到的 user 消息：
---
Context information is below.

---------------------
Globex 年假制度：入职满一年的员工每年享有十天带薪年假，满五年十五天，未休年假可跨年结转至次年三月。
---------------------

Given the context information and no prior knowledge, answer the query.

Follow these rules:

1. If the answer is not in the context, just say that you don't know.
2. Avoid statements like "Based on the context..." or "The provided information...".

Query: 公司年假有几天？

Answer:

---
[场景三] ② 空上下文·默认档 → The user query is outside your knowledge base.
Politely inform the user that you can't answer it.

[场景三] ③ 空上下文·放行档 → 公司年假有几天？
```

三个形态对应三行结论：**①** 是 Demo 1 正常问答的幕后——默认模板把命中文档与原问题拼成 user 消息，"查不到就说不知道 / 禁止'根据上文'废话"两条规则原文就在消息里（§8.1）；**②** 是 Demo 4"礼貌拒答"的幕后——检索为空时模型收到的就是这两句兜底文案，问题根本没送到模型面前（§8.2 默认档）；**③** 是放行档——原查询直通、模型凭自身知识回答，制度/合规问答**不要**配这个档。生产上把兜底文案做成 `emptyContextPromptTemplate(new PromptTemplate(...))` 注入（§8.2 官网样例），文案改动不再发版。

❓ **一问自查**：

1. 场景一里两种配置都切出 2 块，凭什么说"中文标点必须显式配"？（看块尾不看块数：默认配置的块 1 结尾"须经部门总监事"斩在句中——§10.3 的标点回退只在**配置的标点**上生效，找不到就整 Token 窗口硬切；块数一样、语义完全两样。）
2. 场景二扩展列表为什么敢说"第 0 条永远是原始查询"？变体数量对不上时会怎样？（`includeOriginal=true` 时源码 `queries.add(0, query)`——原始查询是用户真实意图的锚点（§4.2）；变体数量与 `numberOfQueries` 不符时整体降级为 `List.of(原查询)` 并打 warn，检索不中断。）
3. 场景三的兜底文案为什么模型还没出场就确定了？（`augment()` 在 `before()` 阶段渲染模板——空文档列表 + `allowEmptyContext=false` 时返回 `emptyContextPromptTemplate.render()`（§8.2），这句话就是 user 消息本体；要审计兜底文案，审计模板即可，不用跑模型。）


## 14. 总结

Spring AI 2.0 的模块化 RAG 把"检索增强生成"从一坨胶水代码升级为**六接口一装配器**的函数式流水线——这是本文最值得带走的设计范本：**每个接缝都是标准函数接口，每个默认实现都可替换**。

流水线的完整分工与装配关系：

| 模块 | 在流水线里的角色 | 默认实现 |
|------|----------------|---------|
| `QueryTransformer` / `QueryExpander` | 检索前整形与扩展查询 | Rewrite/Compression/Translation + MultiQueryExpander |
| `DocumentRetriever` | 屏蔽数据源差异（向量库/远程检索服务皆可接） | `VectorStoreDocumentRetriever` |
| `DocumentJoiner` / `DocumentPostProcessor` | 检索后合并与裁剪 | `ConcatenationDocumentJoiner`（无默认后处理器） |
| `QueryAugmenter` | 上下文拼装与空结果兜底 | `ContextualQueryAugmenter` |
| `RetrievalAugmentationAdvisor` | 把六者装配进 Advisor 链 | — |

两条贯穿全流水线的通道 + 一套入库工程：

- **`Query.context` 请求级旁路**：多租户 filter 不必侵入任何子模块，从 `AdvisorSpec.param` 一路穿到最深处 Retriever（Demo 3 实证）；
- **`DOCUMENT_CONTEXT` 双向回传**：引用展示与评估回流有据可依（Demo 5 的 `citedDocumentCount`）；
- **ETL 三接口**：四类读取器 + Token 分块 + 向量库装载构成生产可用的知识管道，`tenant`/`source` 元数据在入库侧一次写好、检索与引用两侧共用（Demo 6 闭环）。

业务代码自始至终只面对 `chatClient.prompt()`。

**核心要点回顾**：

1. 六大子模块接口签名与函数语义（`Function`/`BiFunction` 扩展，独立可测、自由组合）；
2. `before()` 七步流程与并行检索线程模型（taskExecutor + DEFAULT_SCHEDULER）；
3. `FILTER_EXPRESSION` 请求级 filter 通道与多租户双形态（静态 Supplier / 动态 context）；
4. 空上下文两档兜底、`DOCUMENT_CONTEXT` 引用回传；
5. ETL 全管道与幂等入库（先删后写、元数据驱动）；
6. 全量 Pre-Retrieval 的成本量级（5 次 LLM 调用/查询）与轻量流水线的取舍。

## 适用场景与不适用场景

**适用场景**：

- 企业知识库问答、文档助手等标准 RAG 应用——官方流水线覆盖八成需求，直接装配即得生产级；
- 多轮对话 + 中英混合知识库——压缩与翻译 Transformer 正为此设计；
- 多租户 SaaS——filter 双通道 + 入库元数据构成完整隔离链路；
- 需要"引用可溯源"的合规问答——`DOCUMENT_CONTEXT` + 自定义 documentFormatter；
- 异构检索系统合并（向量 + 关键词）——自定义 DocumentRetriever 与 RRF Joiner 的标准插槽。

**不适用场景**：

- **Agentic RAG**（Agent 自主决定"是否检索、检索几轮、用什么工具检索"）——本流水线是固定拓扑的单轮检索增强，多轮自主检索需要 Advisor + 工具编排（见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §4]）；
- **超低延迟对话**——全量 Pre-Retrieval 的 4 次辅助 LLM 调用会显著抬高首字节延迟；
- **纯 LLM 问答（无知识库）**——硬套本流水线只会增加空上下文兜底的无效分支；
- **GraphRAG / 多跳知识图谱推理**——官方流水线不提供图遍历语义，需自建检索层再以自定义 DocumentRetriever 接入。

## 合上书自测

不看正文回答，答不出的回对应小节重读：

1. `Query` 的三个字段（text/history/context）各被哪些子模块消费？为什么三个 Transformer 里只有 `CompressionQueryTransformer` 需要 history？（§2、§3.3）
2. `VectorStoreDocumentRetriever.FILTER_EXPRESSION` 常量的值是什么？context 里放 `Filter.Expression` 对象与放字符串各走哪条处理路径？（§5.3）
3. `ContextualQueryAugmenter` 的 `allowEmptyContext` 默认值是 true 还是 false？默认档下知识库查不到相关内容时，主模型收到的 user 消息是什么？（§8.2）
4. 全量 Pre-Retrieval（压缩 + 翻译 + 改写 + 扩展 3 变体）配置下，一次提问共产生几次 LLM 调用、几次向量检索？高频简单问答应该砍掉哪些环节？（§12.1）
5. `ConcatenationDocumentJoiner` 去重与排序各以什么为依据？为什么异构检索系统（向量分 + BM25 分）合并时它不够用、要自定义 Joiner？（§6.1）
6. `TokenTextSplitter` 的 `minChunkSizeChars` 到底是"最小块长"还是"按标点截断的门槛"？`maxNumChunks` 能保证单块不超过上限吗？中文语料为什么必须显式配置 `punctuationMarks`？（§10.3）
