# Spring Boot 集成

> **定位**：本篇讲 LangChain4j 怎么住进 Spring Boot——`@AiService` 怎么把一个接口变成 Bean、starter 的属性体系、AUTOMATIC 与 EXPLICIT 两种装配模式、RAG 自动装配的隐形 Bean、以及与 Spring AI 同仓共存的姿势。本篇另给自动配置的 Bean 装配链（方法级实证）、多模型/多 Bean 的命名与冲突处置、配置键分层与 profile 切换。读者画像：Spring Boot 开发者（本体系读者天然满足）。前置阅读：[教程 27-LangChain4j框架/03-AiServices声明式智能体] 与 [教程 27-LangChain4j框架/09-模型供应商矩阵与适配层]。所有签名以本地 `langchain4j-spring-boot4-starter:1.22.0-beta32` jar javap 与源码实证为准。

## 1. 地图：两代 starter 与一个命名规则

LangChain4j 的 Spring 集成在独立仓库 `langchain4j/langchain4j-spring`（官方 Spring Boot 集成文档见 [`1`](https://docs.langchain4j.dev/tutorials/spring-boot-integration)），**Boot 3 代与 Boot 4 代双线并行、同版本号同步发布**，命名规则一条：`langchain4j-{集成名}-spring-boot-starter`（Boot 3）与 `langchain4j-{集成名}-spring-boot4-starter`（Boot 4）。

| 类别 | Boot 4 代模块（本体系用） | 说明 |
|---|---|---|
| 核心（AiServices + RAG） | `langchain4j-spring-boot4-starter` | `@AiService` 扫描装配 + RAG 自动配置 |
| OpenAI（自研 HTTP） | `langchain4j-open-ai-spring-boot4-starter` | 属性驱动建模型 Bean |
| OpenAI（官方 SDK） | `langchain4j-open-ai-official-spring-boot4-starter` | Azure/Foundry 场景（beta） |
| Anthropic / Ollama / Mistral / Vertex… | 同规则 `-spring-boot4-starter` | 每家一个 |
| 嵌入存储 | `langchain4j-milvus-spring-boot4-starter` 等 | 向量库 Bean |
| HTTP 桥 | `langchain4j-http-client-spring-boot4-restclient` | 传输层换 Spring RestClient |

> **⚠️ 注意**：两代 starter 同属 **beta 线 `1.22.0-beta32`**（双轨纪律适用）。且 boot4 代 starter 的官方编译基线是 **Spring Boot 4.0.5**（其 pom 实证），本体系锁 4.1.0——4.x 大版本内向后兼容，本篇所有示例在 4.1.0 上按此口径验证；升级 Boot 小版本时把 starter 当第三方依赖做兼容冒烟。

**先立核心转念**：直觉认为"集成 = 手写一堆 `@Bean`"，但这个 starter 的核心交付是**把 03 篇的 `AiServices.builder(...).build()` 链变成一个注解**——`@AiService` 标在接口上，框架在启动期扫描、按类型自动接线，你的业务代码 `@Autowired` 一个接口就拿到能对话的智能体。口诀：**"接口标一下，装配全自动；多 Bean 打架时，EXPLICIT 点名。"**

## 2. 基础案例：五分钟把接口变成 Bean

```java
// src/main/java/demo/l4j/boot/L4jBootApplication.java
package demo.l4j.boot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class L4jBootApplication {
    public static void main(String[] args) {
        SpringApplication.run(L4jBootApplication.class, args);
    }
}
```

```xml
<!-- 需在 pom.xml 中添加依赖（版本交给 langchain4j-bom 管理） -->
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-spring-boot4-starter</artifactId>  <!-- 核心扫描装配 -->
</dependency>
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai-spring-boot4-starter</artifactId> <!-- 属性驱动模型 Bean -->
</dependency>
```

```yaml
# application.yaml：属性驱动建模型 Bean——api-key 不配则不建 Bean（条件开关）
langchain4j:
  open-ai:
    chat-model:
      base-url: https://api.deepseek.com/v1
      api-key: ${MODEL_API_KEY}
      model-name: deepseek-chat
      log-requests: false
```

```java
// src/main/java/demo/l4j/boot/Assistant.java
package demo.l4j.boot;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;

@AiService                                    // 元注解带 @Service：天然是 Bean 候选
public interface Assistant {

    @SystemMessage("你是运维助手，回答不超过两句话")
    String chat(String userMessage);          // AUTOMATIC 模式：自动挂上唯一的 ChatModel Bean
}
```

```java
// src/main/java/demo/l4j/boot/OpsController.java
package demo.l4j.boot;

import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo/l4j")
public class OpsController {

    private final Assistant assistant;        // 直接注入接口——它已是 Bean

    public OpsController(Assistant assistant) {
        this.assistant = assistant;
    }

    @PostMapping("/chat")
    public String chat(@RequestBody String message) {
        return assistant.chat(message);       // 同步端点
    }
}
```

**✅ 立即验证**：启动应用后：

```bash
curl -s -X POST localhost:8081/demo/l4j/chat -d "核心交换机出现CRC告警，可能是什么原因？" | head -c 300
```

预期输出：一段两句话以内的中文运维解答（非 JSON 包裹，返回即文本）。启动日志还能看到 AiService 注册痕迹。失败排查：启动报 `IllegalConfigurationException` 提示 multiple beans——上下文里有多个 `ChatModel` Bean 打架了，看下一节 EXPLICIT 模式；404——确认 `@AiService` 接口在启动类扫描半径内（§3 第 1 步）。

## 3. 装配机制源码级：四步流水线

`@AiService` 背后是一条四步流水线（boot4 starter 源码实证，两代 starter 逻辑相同）。读图引导：从上往下是启动期的时间线——①②③把替身注册进容器、此时还没有任何代理实例，④才真正 build 出代理并发布注册事件：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant C as Spring 容器
    participant SC as AiServiceScannerProcessor
    participant BF as BeanFactory
    participant F as AiServiceFactory（FactoryBean 替身）

    C->>SC: ① 扫描（启动类包 + @ComponentScan 包）
    SC->>BF: ② 按类型清点组件 Bean
    SC->>BF: ③ 删原定义，注册 AiServiceFactory（按名引用）
    C->>F: ④ 实例化
    F->>F: AiServices.builder(接口)…build() + 发布注册事件
```

四个工程要点全部来自这条流水线：

1. **扫描半径**：启动类所在包 + 所有 `@ComponentScan` 声明的包——接口放扫描半径外就是"注解了但没生效"，且不报错；`@Profile` 可做环境级开关（不匹配的 AiService 在扫描期被移除，是唯一的内置开关手段）；
2. **AUTOMATIC 冲突规则**：某类型**恰好 1 个** Bean → 自动挂；**多于 1 个** → 启动抛 `IllegalConfigurationException`（这是好事——多模型场景逼你表态）；
3. **EXPLICIT 模式**：`@AiService(wiringMode = EXPLICIT, chatModel = "bigModel", tools = "weatherTools")` 按 Bean 名点名——**切了 EXPLICIT 后没写的属性就是不装配**（不回落 AUTOMATIC），漏写 `chatMemory` 就是"无记忆服务"且不报错，EXPLICIT 全指定是纪律；
4. **事件出口**：注册完成发布 `AiServiceRegisteredEvent(this, aiServiceClass, toolSpecifications)`——监听它可以在启动期审计"每个智能体挂了哪些工具"，多租户平台的工具清单巡检钩子。

`@AiService` 全部 12 个属性（javap 实证）：`wiringMode` + 11 个 Bean 名引用（`chatModel`/`streamingChatModel`/`chatMemory`/`chatMemoryProvider`/`contentRetriever`/`retrievalAugmentor`/`moderationModel`/`toolProvider`/`toolExecutionErrorHandler`/`toolArgumentsErrorHandler`/`tools: String[]`），全部支持 `${placeholder}` 占位符，`tools` 占位符可解析出**逗号分隔**多个 Bean 名。

### 3.1 自动配置的 Bean 装配链：谁生产 Bean、谁消费 Bean

`@AiService` 只是链的末端。把两个自动配置类的 `javap` 方法逐个列出来，整条链就清楚了：

| 自动配置类 | Bean 方法（= 默认 Bean 名） | 产出的类型 | 依赖/条件 |
|---|---|---|---|
| `OpenAiAutoConfiguration` | `openAiChatModel` | `OpenAiChatModel` | `OpenAiProperties` + `HttpClientBuilder` + `ObjectProvider<ChatModelListener>` |
| 同上 | `openAiStreamingChatModel` | `OpenAiStreamingChatModel` | 另有专用 `AsyncTaskExecutor`（上下文传播装饰器） |
| 同上 | `openAiEmbeddingModel` / `openAiModerationModel` / `openAiImageModel` / `openAiLanguageModel` / `openAiStreamingLanguageModel` | 对应模型 | 属性驱动 |
| `RagAutoConfiguration` | `embeddingStore` | `EmbeddingStore<TextSegment>` | 上下文**缺**该类型 Bean 时才建（InMemory） |
| 同上 | `contentRetriever` | `ContentRetriever` | 有 `EmbeddingModel` + `EmbeddingStore` 且缺 `ContentRetriever` |

看清楚这条链的两个结论：

1. **Bean 名 = 方法名**：`OpenAiAutoConfiguration` 的方法就叫 `openAiChatModel`，EXPLICIT 下 `chatModel = "openAiChatModel"` 即可；自己 `@Bean("bigModel")` 时点名 `bigModel`（§4.1）；
2. **消费端是 `AiServiceFactory`（FactoryBean）**：11 个 `setXxx(...)` setter（javap 实证）与 11 个 Bean 名属性一一对应——`BeanFactoryPostProcessor` 清点后按名注入，`getObject()` 调 `AiServices.builder(...)` 生成代理。

## 4. OpenAI starter：属性体系与流式差异

`langchain4j.open-ai.*` 前缀下八个子块（`chat-model` / `streaming-chat-model` / `language-model` / `streaming-language-model` / `embedding-model` / `moderation-model` / `image-model` / `decision-model`）。`chat-model` 子块 32 个属性把 09 篇 builder 的旋钮全部属性化（javap + 源码实证），常用的：

| 属性键（`langchain4j.open-ai.chat-model.` 后） | 类型 | 说明 |
|---|---|---|
| `base-url` / `api-key` / `model-name` | String | 三要素；**api-key 是 Bean 创建的条件开关** |
| `temperature` / `top-p` / `max-tokens` / `stop` | 数值/列表 | 采样参数 |
| `supported-capabilities` | `Set<Capability>` | 06 篇 schema 轨道声明 |
| `strict-json-schema` / `response-format` | Boolean/String | 同上 |
| `return-thinking` | Boolean | 思考链回传（02 篇） |
| `timeout` / `max-retries` | Duration/Integer | 超时与重试 |
| `log-requests` / `log-responses` | Boolean | 日志 |
| `reasoning-effort` / `custom-parameters` | String/Map | 经供应商参数透传 |
| `custom-headers` / `custom-query-params` | Map | 动态头（注意 YAML 形态拿不到 Supplier 每请求求值语义） |

**streaming 子块的三条差异**（AutoConfig 源码实证）：① **不传 `maxRetries`**（流已开始无法重试）——配了 `streaming-chat-model.max-retries` 或 `supported-capabilities` 只是启动时打 WARN"配了但被忽略"，**静默降级不是报错**，配置审计要专门盯这两键；② starter 会注册流式专用线程池（`LangChain4j-OpenAI-` 前缀，`queueCapacity=0`），classpath 有 micrometer context 时自动套上下文传播装饰器；③ HTTP 层在 starter 里被替换成 **Spring RestClient 桥**（boot4 用 `langchain4j-http-client-spring-boot4-restclient`，排除 JDK 默认实现）——你给 RestClient 配的 interceptor、可观测 filter 对模型请求同样生效，这是 Spring 宿主的融合红利。

返回 `Flux<String>` 的流式 AiService：另加 `langchain4j-reactor`（beta 线，3 个适配类经 SPI 发现）+ 上下文里有 `WebClient.Builder`（非阻塞模式走 WebClient，缺了报 `AsyncNotSupportedException`）——与 03 篇"真异步全链路"要求一致。

### 4.1 多模型、多 Bean：命名、冲突与点名

真实项目几乎不会只有一把模型：大模型做深度推理、小模型做分类、嵌入模型单独一套。多 Bean 的第一原则是**名字先起好**——Spring 的 Bean 名默认取 `@Bean` 方法名（starter 生产的就是 §3.1 表里的方法名），`@AiService` 的 EXPLICIT 属性填的是**Bean 名**，不是类名。

```java
// src/main/java/demo/l4j/boot/MultiModelConfig.java
package demo.l4j.boot;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static dev.langchain4j.service.spring.AiServiceWiringMode.EXPLICIT;

@Configuration                                  // 集中装配：两个模型 Bean + 一个共用样板
public class MultiModelConfig {

    @Bean("bigModel")                          // ★ Bean 名显式声明：EXPLICIT 认的就是它
    public ChatModel bigModel() {
        return model("deepseek-reasoner");     // 深度推理：贵、慢、质量高
    }

    @Bean("fastModel")                         // ★ 同类型第二个 Bean：必须显式命名
    public ChatModel fastModel() {
        return model("deepseek-chat");         // 分类/抽取：便宜、快
    }

    private ChatModel model(String name) {     // 两个 Bean 共用装配样板，避免重复
        return OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")     // 兼容端点：换供应商改这里
                .apiKey(System.getenv("MODEL_API_KEY"))   // 密钥一律环境变量
                .modelName(name)
                .build();
    }
}

// 两个 AiService 各自点名——AUTOMATIC 在“同类型 2 个 Bean”时必炸
@dev.langchain4j.service.spring.AiService(wiringMode = EXPLICIT, chatModel = "bigModel")
interface DeepReviewer { String review(String draft); }   // ★ 深度推理场景

@dev.langchain4j.service.spring.AiService(wiringMode = EXPLICIT, chatModel = "fastModel")
interface QuickClassifier { String classify(String text); } // ★ 分类/抽取场景
```

多 Bean 的症状与处置一张表收口：

| 症状 | 根因 | 处置 |
|---|---|---|
| 启动抛 `IllegalConfigurationException`（multiple beans） | AUTOMATIC 模式下同类型 Bean > 1 | 切 EXPLICIT 点名；或删掉多余 Bean |
| EXPLICIT 启动报找不到 Bean | 名字填了类名 / 方法名与 `@Bean("...")` 不一致 | 用 §3.1 表或 `@Bean` 名；别用 `OpenAiChatModel.class.getSimpleName()` |
| 流式方法运行期报 `AsyncNotSupportedException` | 只点了 `chatModel`，没点 `streamingChatModel` | 补第二个 Bean 与属性（EXPLICIT 不回落） |

### 4.2 配置键分层与 profile 切换：属性根、子块与环境

LangChain4j 的配置面是**两段式前缀**：属性根由 starter 定义（`OpenAiProperties.PREFIX` 常量实证 = `langchain4j.open-ai`），第二段是模型子块：

| 前缀 | 对应 Bean | 常用键 |
|---|---|---|
| `langchain4j.open-ai.chat-model.*` | `openAiChatModel` | `base-url`/`api-key`/`model-name`/`temperature`/`max-tokens`/`timeout`/`max-retries` |
| `langchain4j.open-ai.streaming-chat-model.*` | `openAiStreamingChatModel` | 同上（`max-retries` 在此子块只 WARN） |
| `langchain4j.open-ai.embedding-model.*` / `decision-model.*` | 对应模型 Bean | `model-name`/`dimensions` 等 |
| `langchain4j.rag.retrieval.*` | `contentRetriever` | `max-results`/`min-score`（`RagProperties.PREFIX` 实证 = `langchain4j.rag`） |

```yaml
# application.yaml：公共默认值（开发环境）
langchain4j:
  open-ai:
    chat-model:
      base-url: https://api.deepseek.com/v1
      api-key: ${MODEL_API_KEY}       # 密钥一律走环境变量，禁止硬编码
      model-name: deepseek-chat
      temperature: 0.7                   # 开发期允许发散，便于观察效果

# application-prod.yaml：同键覆盖（未写的键继承）；差异键 = model-name→deepseek-reasoner / temperature→0.1 / timeout→60s / max-retries→2
```

三条切换纪律：**api-key 缺失是条件开关**（表现是找不到 Bean，不是 Key 无效）；`@Profile` 管智能体级开关，换模型优先覆盖属性而非复制接口；注解 Bean 名支持 `${...}`，可把“用哪个模型”外置。判据：属性管“同一模型的参数”，profile 管“不同环境的值”，Bean 名管“这个智能体用哪个模型”。

## 5. RAG 自动装配与隐形 Bean 坑

核心 starter 的 `RagAutoConfiguration` 做两件自动事：上下文**缺** `EmbeddingStore` Bean 时自动注册 `InMemoryEmbeddingStore`；**同时有** `EmbeddingModel` + `EmbeddingStore` Bean 且缺 `ContentRetriever` 时自动注册 `EmbeddingStoreContentRetriever`（参数走 `langchain4j.rag.retrieval.max-results` / `min-score`）。方便的另一面是本夹著名的**隐形 Bean 坑**：生产忘了定义向量库 Bean 时**不报错、静默用内存存储**——重启丢数据、多实例不共享。配置审查清单加一条："见到 `EmbeddingModel` Bean 就问一句：EmbeddingStore 是谁？"

## 6. 与 Spring AI 同仓共存：一个 Boot 应用的两套 AI 栈

本体系读者的真实问题不是"选哪个"，是"怎么共存"。先看两个栈在同一应用里的地盘划分：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 320, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart TB
    APP["Spring Boot 4.1 宿主<br/>Web/安全/数据全家桶不变"]
    APP --> SAI["Spring AI 2.0 栈<br/>属性根 spring.ai.*<br/>ChatClient + Advisor 链<br/>Observation 语义约定"]
    APP --> L4J["LangChain4j 栈<br/>属性根 langchain4j.*<br/>@AiService 接口代理<br/>供应商矩阵/Guardrails/agentic"]
    SAI -->|分类/抽取/RAG主线| CORE["业务层按能力选栈注入"]
    L4J -->|多供应商/MCP工具/agentic| CORE
```

三条共存纪律：**① 属性根天然隔离**（`spring.ai.*` 与 `langchain4j.*` 互不干扰，各建各的模型 Bean，Bean 类型不同不会冲突——Spring AI 的 `OpenAiChatModel` 与 LC4j 的 `OpenAiChatModel` 是不同类）；**② 分工按能力不按模块**——Observation 深度集成、既有 Advisor 资产、gen_ai 语义约定的链路留给 Spring AI；供应商矩阵、Guardrails、`@AiService` 声明式、MCP 工具供给、agentic 编排交给 LangChain4j；**③ 依赖面收敛**——两个框架各引各的 BOM，避免 LC4j 的 open-ai-official starter（它带的官方 SDK 与 Spring AI 的 openai-java 是同一个包，版本协调麻烦）。更细的三方选型（何时干脆只留一个）在 15 篇收官给决策树。

## 7. 企业级应用场景

前六节讲的是机制——`@AiService` 四步流水线、属性体系、EXPLICIT 点名、RAG 隐形 Bean、Spring AI 共存；这一节把这些机制接到六个行业现场。本篇是 27 夹的 Boot 面篇，demo 照 **Boot 工程口径**：包根 `test.test93`、启动类 `ApplicationTest93`、路由前缀 `/test93/**`、profile 与配置文件 `application-test93.yaml` 四处逐字自洽（26 夹 13 篇同款形态）。六个场景共用一个工程 `test93`（§7.2 一次给全），全部锚定本篇已讲过的机制、零新 API。与 §8 的分工：那边回答"这个能力该不该用、什么别用"（选型判断题），本节回答"我的行业里它长什么样"（行业现场题）。

> **验证口径（本篇六个场景全部是确定性档）**：模型回合用**桩模型**（stub——自己写的假模型类，回复由代码算出、不联网，05 篇场景一同款思路）本地化；探针场景的拦截发生在启动期或首次取用；隐形 Bean 的类名由自动装配条件决定——零 LLM 调用、零网络、零 API 花费，六个场景的预期输出**全部逐字照抄**（均为 /tmp 实跑取证）。

### 7.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| SaaS 与企业服务 | 平台组给多产品线的智能体做上线前装配巡检台账 | 装配写在各处注解里，人工翻码漏、错配要第一个请求才暴露 | §3 要点 4 注册事件（场景一） |
| SaaS 与企业服务 | 推理/分类/嵌入多模型矩阵同仓共存 | AUTOMATIC 见同类型多 Bean 启动即炸，没人说得清该点谁 | §4.1 Bean 名点名（场景二） |
| SaaS 与企业服务 | 多环境迁移后启动失败，排障没有手册 | 冲突/漏配的报错文案散落在各次事故里 | 场景三探针（两条真实文案进手册） |
| 电商与零售 | 大促前客服智能体从单模型扩到双模型 | 全体 AUTOMATIC 挂"唯一 Bean"的默认态，扩第二个模型必炸 | §3 要点 2 + 场景二 EXPLICIT 矩阵 |
| 电商与零售 | 售后分类线要换小模型省成本 | 改模型 = 改注解 + 发版，来回拉扯 | §4.2 Bean 名管点名 + 场景四占位符外置 |
| IT 运维 | 多套 Boot 应用的统一配置审查 | 隐形 Bean 没有报错面，"审查靠口说无凭" | §5 隐形 Bean 坑 + 场景五审计端点实锤 |
| IT 运维 | 智能体接口"注解了但没生效"的排查 | 扫描半径外静默失效且不报错，没有抓手 | §8 坑位 4（场景三探针的同款坑实锤） |
| IT 运维 | 漏配 api-key 的配置漂移巡检 | 启动能过、首次取用才炸的"延迟失败"瞒过健康检查 | 场景三探针 2（两段行为实证） |
| 金融与法务 | 知识库问答上线前要核"检索接的是哪个库" | starter 静默建内存库不报错，重启丢数据 | §5 + 场景五（具体类点名实锤） |
| 金融与法务 | 工具挂载清单要进合规台账 | 事件里的工具清单语义易误读成"每个智能体各自挂了它" | 场景一台账两列分摆（实证口径） |
| 在线教育 | 课堂助教讲解逐字上屏 | 整段返回等待长，体验碎 | §4 流式差异 + 场景六 Flux 点名 |
| 在线教育 | 流式与同步模型分开供给 | EXPLICIT 漏点 streamingChatModel 静默无流 | §3 要点 3 全指定纪律 + 场景六 |
| 跨境电商与内容出海 | 多区域站点的分类模型差异化配置 | 每站点复制一份接口代码，维护成本翻倍 | 场景四占位符（一份代码多份配置） |
| 跨境电商与内容出海 | 多品牌共用一个宿主，启动期对账工具集 | 各品牌工具集不同，装配对账靠人肉 | 场景一注册事件巡检 |

### 7.2 demo 工程：test93（Boot 形态，照抄即可跑）

六个场景共用一个 Boot 工程。**为什么没有 `autoconfigure.exclude` 清单**：工程是独立最小 pom（Boot parent + webflux + 三个 LangChain4j 构件），classpath 上只有这几件依赖的自动配置可激活、没有无关项可关——exclude 是全家桶 pom 的关停手段（26 夹 13 篇同口径）。端口口径 8081；同一台机器同时只跑一个 demo 工程，本节取证实跑用了 18081 端口避让并行工程（`-Dspring-boot.run.arguments="--server.port=18081"` 松绑定覆盖），**预期输出与端口无涉**。

骨架目录树（六场景共用这一个工程，桩与契约层在下方一次给全，各场景的装配/出口件在各自小节给全）：

```text
test93/
├── pom.xml                                          # 依赖与编译配置（下方全文）
└── src/main/
    ├── java/
    │   ├── test/test93/                             # 主应用：@AiService 矩阵（启动类扫描半径 = 本包及子包）
    │   │   ├── ApplicationTest93.java               # 启动类：挂 profile test93（下方全文）
    │   │   ├── StubChatModel.java                   # 同步桩模型：场景二/四与探针共用（下方全文）
    │   │   ├── StubStreamingChatModel.java          # 流式桩模型：场景六用（下方全文）
    │   │   ├── StubEmbeddingModel.java              # 嵌入桩模型：场景五用（下方全文）
    │   │   ├── assistant/
    │   │   │   ├── BigReviewer.java                 # 场景二：EXPLICIT 点名 bigModel + tools（下方全文）
    │   │   │   ├── QuickClassifier.java             # 场景四：占位符点名（下方全文）
    │   │   │   ├── KbAssistant.java                 # 场景五：点名 fastModel + 隐形 contentRetriever（下方全文）
    │   │   │   └── StreamingNarrator.java           # 场景六：流式契约 Flux<String>（下方全文）
    │   │   ├── config/
    │   │   │   ├── ModelMatrixConfig.java           # 场景二：双模型 + 流式桩 Bean（场景二小节全文）
    │   │   │   ├── OpsTools.java                    # 场景一：被挂载的工具 Bean（场景一小节全文）
    │   │   │   └── EmbeddingProbeConfig.java        # 场景五：嵌入桩 Bean（场景五小节全文）
    │   │   ├── audit/
    │   │   │   └── AiServiceAuditLedger.java        # 场景一：注册事件台账监听器（场景一小节全文）
    │   │   └── controller/
    │   │       ├── AuditController.java             # 场景一：/test93/s1/audit（场景一小节全文）
    │   │       ├── ReviewController.java            # 场景二：/test93/s2/review（场景二小节全文）
    │   │       ├── ClassifyController.java          # 场景四：/test93/s4/classify（场景四小节全文）
    │   │       ├── RagProbeController.java          # 场景五：/test93/s5/rag-audit（场景五小节全文）
    │   │       └── NarratorController.java          # 场景六：/test93/s6/narrate SSE（场景六小节全文）
    │   └── test93probe/                             # 场景三探针包：故意放在主应用扫描半径之外（场景三说明原因）
    │       ├── conflict/ConflictProbe.java          # 探针 1：AUTOMATIC + 2 个模型 Bean（场景三小节全文）
    │       └── missing/MissingModelProbe.java       # 探针 2：AUTOMATIC + 0 个模型 Bean（场景三小节全文）
    └── resources/
        └── application-test93.yaml                  # profile 配置（下方全文）
```

pom.xml 全文（**需在 pom.xml 中添加依赖**——文档给全文、不动你的工程；BOM 双轨锁版与本夹 01 篇 §2 口径一致，boot4 线构件由 BOM 内 `langchain4j.beta.version` 属性解析到 `1.22.0-beta32`，`mvn dependency:tree` 实证）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 教程 27 夹 10 篇·企业级场景基础 demo（工程号 test93，Boot 工程口径） -->
<!-- 独立最小 pom：Boot parent + webflux + LangChain4j 三个 starter/适配件，无全家桶依赖 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>test</groupId>
    <artifactId>test93</artifactId>
    <version>1.0.0</version>
    <name>test93</name>

    <properties>
        <java.version>21</java.version>
    </properties>

    <!-- BOM 双轨锁版（本夹 01 篇 §2 口径）：boot4 线构件由 BOM 内 langchain4j.beta.version 解析到 1.22.0-beta32 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- Web 宿主：WebFlux（非 MVC，Boot 4 两者互斥）；顺带提供 WebClient.Builder（流式场景的前提件之一） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- LC4j 核心 starter：@AiService 扫描装配 + RAG 自动配置（版本由 BOM 管理 → beta32） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-spring-boot4-starter</artifactId>
        </dependency>
        <!-- OpenAI starter：属性驱动建模型 Bean（api-key 是条件开关）；连带引入 RestClient 桥（§4 差异③） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-open-ai-spring-boot4-starter</artifactId>
        </dependency>
        <!-- Flux 返回类型适配：3 个适配类经 SPI 发现（§4 流式差异）；版本由 BOM 管理 → beta32 -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-reactor</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
                <configuration>
                    <!-- 工程里还有场景三的两个探针 main，这里钉死服务主类；探针走 exec:java 跑法 -->
                    <mainClass>test.test93.ApplicationTest93</mainClass>
                </configuration>
            </plugin>
            <!-- 探针跑法：mvn compile exec:java -Dexec.mainClass=test93probe.conflict.ConflictProbe -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

一个实跑踩过的坑值得先说：**不钉 `<mainClass>` 时 `spring-boot:run` 直接起不来**——工程里有三个 main（服务 + 两个探针），插件报 `Unable to find a single main class from the following candidates`；钉死主类后探针走 `exec:java` 各跑各的。

`src/main/resources/application-test93.yaml` 全文（与启动类 `setAdditionalProfiles("test93")` 逐字自洽）：

```yaml
# application-test93.yaml —— 与启动类 setAdditionalProfiles("test93") 逐字自洽
# demo 是独立最小 pom(webflux + 三个 LC4j 依赖),class 上只有这些自动配置可激活,没有无关项可关,
# 故无需 autoconfigure.exclude 清单(那是全家桶 pom 的关停手段);
# 文档口径端口 8081,并行避让实跑时用 --server.port=18081 覆盖(松绑定),预期输出与端口无涉
server:
  port: 8081
spring:
  application:
    name: test93
# starter 属性块:三个键配齐 = openAiChatModel Bean 存在(Bean 名 = 方法名,§3.1 表)
# api-key 是 Bean 创建的条件开关(§4.2):占位默认值让环境变量没设也能起(Bean 构造不触网,01 篇实证)
langchain4j:
  open-ai:
    chat-model:
      base-url: https://api.deepseek.com/v1
      api-key: ${MODEL_API_KEY:stub-not-used}
      model-name: deepseek-chat
# 场景四:注解 Bean 名占位符的值——改这一行(如改成 bigModel)即完成"分类线换模型",代码零改动
l4j:
  classifier-model: fastModel
```

启动类全文：

```java
// test/test93/ApplicationTest93.java —— 启动类：profile 与配置文件名逐字自洽
// 教程 27 夹 10 篇·企业级场景 demo：
//   场景一 装配体检台账 / 场景二 EXPLICIT 双模型点名 / 场景三 启动期诊断（探针，独立 main）
//   场景四 占位符点名外置 / 场景五 RAG 隐形 Bean 实锤 / 场景六 流式逐字上屏
package test.test93;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest93 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest93.class);
        application.setAdditionalProfiles("test93");   // 挂上 application-test93.yaml
        application.run(args);
    }
}
```

三件桩模型全文（不联网、回复由代码算出；桩的目的不是"假装模型好用"，是把**装配行为**跑给你看——谁被点名谁应答、流式回调序列长什么样、隐形 Bean 因为什么被创建）：

```java
// test/test93/StubChatModel.java —— 场景二/四与探针共用的同步桩模型（stub）
// ChatModel 接口方法 1.22.0 全是 default，唯一必改点是 doChat（默认实现直接抛 Not implemented，
// chat(ChatRequest) 层层委托到它）——回复带 [标签] 前缀，curl 一看就知道这轮是哪把模型在应答。
package test.test93;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.util.List;

public class StubChatModel implements ChatModel {

    private final String label;   // 回复前缀标签：如 "bigModel|deepseek-reasoner"——点名的实锤证据

    public StubChatModel(String label) {
        this.label = label;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
        List<ChatMessage> window = request.messages();
        ChatMessage last = window.get(window.size() - 1);   // 窗口最后一条 = 本轮用户输入
        String userText = last instanceof UserMessage um ? um.singleText() : last.type().name();
        String reply = "[" + label + "] 已收到：" + userText;
        return ChatResponse.builder().aiMessage(new AiMessage(reply)).build();
    }
}
```

```java
// test/test93/StubStreamingChatModel.java —— 场景六共用的流式桩模型（stub）
// StreamingChatModel 接口方法 1.22.0 也全是 default，唯一必改点是 doChat(request, handler)：
// 把回复切成固定长度的 token 片段逐个推给 handler，推完再补一次 onCompleteResponse——
// 框架的 TokenStream 收到的就是"逐字上屏"的回调序列，零网络、零模型调用。
package test.test93;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

import java.util.List;

public class StubStreamingChatModel implements StreamingChatModel {

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
        List<ChatMessage> window = request.messages();
        ChatMessage last = window.get(window.size() - 1);   // 窗口最后一条 = 本轮用户输入
        String userText = last instanceof UserMessage um ? um.singleText() : last.type().name();
        String full = "[stub流式] 开讲：" + userText;
        // 固定 4 字符一片逐片推送——回调序列由代码决定，SSE 帧序完全确定
        for (int i = 0; i < full.length(); i += 4) {
            handler.onPartialResponse(full.substring(i, Math.min(i + 4, full.length())));
        }
        // 完整回复补一次完成回调——TokenStream 的 onCompleteResponse 合同要求它收尾
        handler.onCompleteResponse(ChatResponse.builder().aiMessage(new AiMessage(full)).build());
    }
}
```

```java
// test/test93/StubEmbeddingModel.java —— 场景五专用的嵌入桩模型（stub）
// EmbeddingModel 接口方法 1.22.0 全是 default，唯一必改点是 doEmbed——
// 本桩只负责"让上下文里存在一个 EmbeddingModel Bean"：RagAutoConfiguration 见到这个类型的 Bean
// 就会装配隐形 Bean（InMemoryEmbeddingStore + contentRetriever），场景五的审计端点把它们点名实锤。
// 向量按字符码滚动生成：同文本同向量、不同文本不同向量——确定性，零网络。
package test.test93;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;

import java.util.List;

public class StubEmbeddingModel implements EmbeddingModel {

    @Override
    public EmbeddingResponse doEmbed(EmbeddingRequest request) {
        List<Embedding> embeddings = request.inputs().stream()
                .map(input -> new Embedding(vectorFor(input.text())))
                .toList();
        return EmbeddingResponse.builder().embeddings(embeddings).modelName("stub-embed").build();
    }

    // 8 维确定性向量：逐字符累加（字符码 % 13 + 1）——同文本恒同向量，不同文本向量必不同
    private static float[] vectorFor(String text) {
        float[] v = new float[8];
        for (int i = 0; i < text.length(); i++) {
            v[i % 8] += text.charAt(i) % 13 + 1;
        }
        return v;
    }
}
```

四个智能体接口全文（`@AiService` 契约层——场景台账的巡检对象，各场景小节解释各自的点名语义）：

```java
// test/test93/assistant/BigReviewer.java —— 场景二：EXPLICIT 点名 bigModel + 挂运维工具
// 上下文里同时有 3 个 ChatModel Bean（openAiChatModel/bigModel/fastModel），AUTOMATIC 必炸；
// EXPLICIT 按名点名后互不串线——tools 点的是 Bean 名 opsTools（§3 属性表的 tools 项）。
package test.test93.assistant;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;

import static dev.langchain4j.service.spring.AiServiceWiringMode.EXPLICIT;

@AiService(wiringMode = EXPLICIT, chatModel = "bigModel", tools = "opsTools")
public interface BigReviewer {

    @SystemMessage("你是深度审阅官，只输出两行：问题清单、总体结论")
    String review(String draft);
}
```

```java
// test/test93/assistant/QuickClassifier.java —— 场景四：占位符点名——"用哪个模型"外置进配置
// chatModel 属性支持 ${placeholder}（§3：12 个属性全部支持）——Bean 名不在代码里写死，
// 在 yaml 里改一行 l4j.classifier-model 即完成"分类线换模型"，接口与业务代码零改动（§4.2 判据）。
package test.test93.assistant;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;

import static dev.langchain4j.service.spring.AiServiceWiringMode.EXPLICIT;

@AiService(wiringMode = EXPLICIT, chatModel = "${l4j.classifier-model}")
public interface QuickClassifier {

    @SystemMessage("你是工单分类器，只输出一个标签：物流咨询/退换货/发票开具/其他")
    String classify(String question);
}
```

```java
// test/test93/assistant/KbAssistant.java —— 场景五：RAG 知识问答——EXPLICIT 点名隐形 Bean
// contentRetriever = "contentRetriever" 点的是 RagAutoConfiguration 自动注册的检索 Bean（§5）；
// 它背后到底是什么存储，场景五的审计端点会点名实锤——这正是"隐形 Bean 坑"的审计动作。
package test.test93.assistant;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;

import static dev.langchain4j.service.spring.AiServiceWiringMode.EXPLICIT;

@AiService(wiringMode = EXPLICIT, chatModel = "fastModel", contentRetriever = "contentRetriever")
public interface KbAssistant {

    @SystemMessage("你是知识库问答助手，依据检索到的材料作答")
    String ask(String question);
}
```

```java
// test/test93/assistant/StreamingNarrator.java —— 场景六：流式逐字上屏的声明式契约
// 返回类型 Flux<String>：框架经 langchain4j-reactor 的 SPI 适配器把 TokenStream 转 Flux（§4 流式差异）；
// EXPLICIT 下只点名 streamingChatModel——本接口没有同步方法，不需要 chatModel。
package test.test93.assistant;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;
import reactor.core.publisher.Flux;

import static dev.langchain4j.service.spring.AiServiceWiringMode.EXPLICIT;

@AiService(wiringMode = EXPLICIT, streamingChatModel = "stubStreamingChatModel")
public interface StreamingNarrator {

    @SystemMessage("你是课堂助教，把概念讲成不超过两句话的小课")
    Flux<String> narrate(String topic);
}
```

跑法与端点一览（编译起服务 → 逐场景 curl；探针用 `exec:java` 独立跑）：

```bash
cd test93
mvn compile spring-boot:run -Dspring-boot.run.arguments="--server.port=18081"   # 端口按需换，输出不受影响
# 探针（另开终端）：
mvn compile exec:java -Dexec.mainClass=test93probe.conflict.ConflictProbe
mvn compile exec:java -Dexec.mainClass=test93probe.missing.MissingModelProbe
```

| 场景 | 端点/跑法 | 方法 | 看什么 |
|---|---|---|---|
| 一 装配体检台账 | `/test93/s1/audit` | GET | 逐智能体点名台账 + 模型 Bean 全景 |
| 二 EXPLICIT 点名 | `/test93/s2/review?draft=` | GET | 回复前缀 = 点名实锤 |
| 三 启动期诊断 | 两个探针 main | exec:java | 两条真实报错文案 + 延迟失败形态 |
| 四 占位符点名 | `/test93/s4/classify?question=` | GET | 占位符解析结果 + 一行配置切换 |
| 五 RAG 隐形 Bean | `/test93/s5/rag-audit` | GET | 两个隐形 Bean 的具体类点名 |
| 六 流式逐字上屏 | `/test93/s6/narrate?topic=` | GET（SSE） | 逐帧 data 行，帧序由桩决定 |

### 7.3 重点场景

六个场景按"巡检 → 点名 → 诊断 → 外置 → 隐形 → 流式"排，正好是 §3→§6 的机制顺序——每个都只演示一件事。

#### 场景一：SaaS 平台工程——装配体检台账（确定性·实跑）

- **业务现场**：平台组管十几个 Boot 应用的智能体装配，发版前要出一份"每个智能体点谁、挂了什么工具"的台账，运维按台账逐行核对。
- **痛点**：装配写在各处注解里，人工翻码必漏；且**启动成功 ≠ 装配正确**——EXPLICIT 漏点属性不报错（§8 坑位 1），错配要等第一个请求才暴露成客诉。
- **落点**：§3 要点 4 注册事件——`AiServiceRegisteredEvent` 在启动期逐条发布，监听器记台账、端点随时可查，审计证据有两份出口（启动日志 + HTTP 端点）。
- **设计要点**：台账**两列分摆**——"注解声明列"（逐智能体的点名口径）和"事件工具清单列"（全上下文一份）。**实证口径（beta32 字节码）**：事件里的 `toolSpecifications` 是扫描全部 Bean 定义的 `@Tool` 方法总清单，**每个事件携带同一份**，不是该智能体各自的挂载——两列混读就会得出"每个智能体都挂了 ticketStatus"的错账。

```java
// test/test93/config/OpsTools.java —— 场景一的巡检样本：被 @AiService 挂载的工具 Bean
// 工具本体是 04 篇的机制，本篇只关心它在注册事件里的台账形态（toolSpecifications）；
// tools = "opsTools" 点的是这里的 Bean 名（§3 属性表 tools 项）。桩模型从不发起工具调用——零执行。
package test.test93.config;

import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

@Component("opsTools")
public class OpsTools {

    @Tool("查询运维工单的当前状态")
    public String ticketStatus() {
        return "工单 T-1001：处理中";   // 桩模型不会发起工具执行请求，此方法仅作为注册样本
    }
}
```

```java
// test/test93/audit/AiServiceAuditLedger.java —— 场景一：注册事件的启动期台账（§3 要点 4）
// AiServiceRegisteredEvent 的三个读点：source（发布者）、aiServiceClass（哪个接口）、
// toolSpecifications（工具清单）。监听器把每次注册记成台账行：启动日志打一遍、
// 审计端点（/test93/s1/audit）随时可查——多租户平台的智能体清单巡检钩子。
// ★ 实证口径（beta32 字节码）：事件里的 toolSpecifications 是全上下文的 @Tool 方法总清单
//   （扫描全部 Bean 定义构建，每个事件携带同一份），不是该智能体各自的挂载；
//   逐智能体的工具点名看接口注解的 tools 声明列——台账把两列分开摆，混读就得出错账。
package test.test93.audit;

import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.event.AiServiceRegisteredEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class AiServiceAuditLedger implements ApplicationListener<AiServiceRegisteredEvent> {

    // 事件在启动期逐条到达；CopyOnWriteArrayList：台账只增不改，并发读安全
    private final List<String> ledger = new CopyOnWriteArrayList<>();

    @Override
    public void onApplicationEvent(AiServiceRegisteredEvent event) {
        // 反射读接口自己的注解：把"声明的点名"抄进台账（这是逐智能体的口径）
        AiService ann = event.aiServiceClass().getAnnotation(AiService.class);
        String declared;
        if (ann == null) {
            declared = "(无注解)";
        } else {
            String tools = String.join(",", ann.tools());
            declared = "wiring=" + ann.wiringMode().name()
                    + " chatModel=" + (ann.chatModel().isEmpty() ? "(无)" : ann.chatModel())
                    + " contentRetriever=" + (ann.contentRetriever().isEmpty() ? "(无)" : ann.contentRetriever())
                    + " tools声明=" + (tools.isEmpty() ? "(无)" : tools);
        }
        // 事件自带的清单是全上下文一份——单独一列，禁止和上面的逐智能体声明混读
        List<String> contextToolNames = event.toolSpecifications().stream()
                .map(spec -> spec.name())
                .toList();
        String line = event.aiServiceClass().getName()
                + " | " + declared
                + " | 事件工具清单(全上下文)=" + contextToolNames.size() + contextToolNames;
        ledger.add(line);
        System.out.println("[装配台账] " + line);   // 启动日志同样可见——审计证据有两份出口
    }

    public List<String> lines() {
        return List.copyOf(ledger);
    }
}
```

```java
// test/test93/controller/AuditController.java —— 场景一：装配体检台账端点
// 台账两份出口的接口侧：注册事件记录的逐 Agent 台账 + 上下文模型 Bean 全景。
// 上线前跑一次 curl，装配矩阵对不对、每个智能体挂了哪些工具，一屏读完。
package test.test93.controller;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test93.audit.AiServiceAuditLedger;

import java.util.List;

@RestController
@RequestMapping("/test93/s1")
public class AuditController {

    private final AiServiceAuditLedger ledger;
    private final ListableBeanFactory bf;   // 只查名字不取实例——Bean 名清单的安全读法

    public AuditController(AiServiceAuditLedger ledger, ListableBeanFactory bf) {
        this.ledger = ledger;
        this.bf = bf;
    }

    @GetMapping("/audit")
    public String audit() {
        List<String> modelBeans = List.of(bf.getBeanNamesForType(ChatModel.class));
        List<String> streamingBeans = List.of(bf.getBeanNamesForType(StreamingChatModel.class));
        StringBuilder out = new StringBuilder();
        out.append("== 场景一：装配体检台账（启动期注册事件 + Bean 全景） ==\n");
        List<String> lines = ledger.lines();
        for (int i = 0; i < lines.size(); i++) {
            out.append("[").append(i + 1).append("/").append(lines.size()).append("] ").append(lines.get(i)).append("\n");
        }
        out.append("ChatModel Bean 全景        = ").append(modelBeans).append("\n");
        out.append("StreamingChatModel Bean 全景 = ").append(streamingBeans).append("\n");
        out.append("AiService 总数 = ").append(lines.size()).append("，全部经 EXPLICIT 点名——无 AUTOMATIC 冲突面");
        return out.toString();
    }
}
```

✅ 验证（curl + 预期响应原文；四行台账在启动日志里也各打一遍，位置在 `Netty started` 之前）：

```bash
curl -s "http://localhost:8081/test93/s1/audit"
```

```text
== 场景一：装配体检台账（启动期注册事件 + Bean 全景） ==
[1/4] test.test93.assistant.BigReviewer | wiring=EXPLICIT chatModel=bigModel contentRetriever=(无) tools声明=opsTools | 事件工具清单(全上下文)=1[ticketStatus]
[2/4] test.test93.assistant.KbAssistant | wiring=EXPLICIT chatModel=fastModel contentRetriever=contentRetriever tools声明=(无) | 事件工具清单(全上下文)=1[ticketStatus]
[3/4] test.test93.assistant.QuickClassifier | wiring=EXPLICIT chatModel=${l4j.classifier-model} contentRetriever=(无) tools声明=(无) | 事件工具清单(全上下文)=1[ticketStatus]
[4/4] test.test93.assistant.StreamingNarrator | wiring=EXPLICIT chatModel=(无) contentRetriever=(无) tools声明=(无) | 事件工具清单(全上下文)=1[ticketStatus]
ChatModel Bean 全景        = [bigModel, fastModel, openAiChatModel]
StreamingChatModel Bean 全景 = [stubStreamingChatModel]
AiService 总数 = 4，全部经 EXPLICIT 点名——无 AUTOMATIC 冲突面
```

三个读点：

- **同类型 3 个 ChatModel Bean 同仓、四个智能体全 EXPLICIT、启动无冲突**——点名是唯一的避冲突手段（§3 要点 2），台账最后一行的"无 AUTOMATIC 冲突面"就是巡检要的结论；
- 台账第 3 行的 `chatModel=${l4j.classifier-model}` 是**注解里的占位符原样**——解析结果不在台账里，在场景四的端点回复里（反射读注解只能拿到声明，解析由框架在装配期完成）；
- 启动日志还有一条**附加审计项**：`d.l.service.ToolErrorHandlingNotice` 的 WARN（`AI Service 'test.test93.assistant.BigReviewer' is configured with tools, but tool error handlers are not configured explicitly...`，每 JVM 一次）——配了 tools 却没配 04 篇的双 error handler 时框架的提示面，配置审查清单可把它当"工具挂载必配项"的提醒读。

#### 场景二：电商大促——双模型 EXPLICIT 点名矩阵（确定性·stub）

- **业务现场**：大促前客服智能体要从单模型扩成双模型——深度审阅走贵而稳的大模型、高频分类走便宜的小模型，两把模型同一个 Boot 应用。
- **痛点**：AUTOMATIC 的默认态是"挂唯一的 ChatModel Bean"——上下文里一出现第二把模型，启动当场抛 `IllegalConfigurationException`（§3 要点 2）；更糟的是没人说得清"该点谁"，全靠各处注释口口相传。
- **落点**：§4.1 命名第一原则 + EXPLICIT 点名——Bean 名先起好，`@AiService` 按名认领，点名后互不串线。
- **设计要点**：桩模型回复带 `[bigModel|deepseek-reasoner]` 这样的前缀——**谁被点名谁应答**，curl 一次就是一次点名核对；starter 属性块产的 `openAiChatModel`（§3.1 表的 Bean 名 = 方法名）和手写的 `bigModel`/`fastModel` 同仓共存，三个 Bean 各有各的点名。

```java
// test/test93/config/ModelMatrixConfig.java —— 双模型 + 流式模型的 Bean 装配（场景二/四/六的供给方）
// Bean 名显式声明：@AiService EXPLICIT 的点名对象就是这些名字（§4.1 第一原则：名字先起好）。
// 桩模型回复带 [标签] 前缀——谁被点名谁应答，curl 一眼实锤。
package test.test93.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import test.test93.StubChatModel;
import test.test93.StubStreamingChatModel;

@Configuration(proxyBeanMethods = false)
public class ModelMatrixConfig {

    @Bean("bigModel")   // 深度推理位：贵、慢、质量高（桩实现，回复打标签）
    public ChatModel bigModel() {
        return new StubChatModel("bigModel|deepseek-reasoner");
    }

    @Bean("fastModel")  // 分类/抽取位：便宜、快（同类型第二个 Bean——必须显式命名）
    public ChatModel fastModel() {
        return new StubChatModel("fastModel|deepseek-chat");
    }

    @Bean("stubStreamingChatModel")   // 流式位：场景六的逐字上屏供给方
    public StreamingChatModel stubStreamingChatModel() {
        return new StubStreamingChatModel();
    }
}
```

```java
// test/test93/controller/ReviewController.java —— 场景二：EXPLICIT 点名的应答实锤
// curl 打进来 → BigReviewer（点名 bigModel）→ 桩模型回复带 [bigModel|deepseek-reasoner] 前缀——
// "点谁谁应答"逐字可验。零 LLM 调用：桩模型的回复由代码算出。
package test.test93.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test93.assistant.BigReviewer;

@RestController
@RequestMapping("/test93/s2")
public class ReviewController {

    private final BigReviewer reviewer;   // 接口注入——@AiService 已把它变成 Bean（§2）

    public ReviewController(BigReviewer reviewer) {
        this.reviewer = reviewer;
    }

    @GetMapping("/review")
    public String review(@RequestParam String draft) {
        return reviewer.review(draft);
    }
}
```

✅ 验证（curl + 预期响应原文）：

```bash
curl -s -G "http://localhost:8081/test93/s2/review" --data-urlencode "draft=退货政策第三条与运费条款矛盾"
```

```text
[bigModel|deepseek-reasoner] 已收到：退货政策第三条与运费条款矛盾
```

一个读点：`-G` + `--data-urlencode` 是中文参数 curl 的标准姿势——直接把中文拼进 URL 会吃 400（实跑踩过）。回复前缀里的两个名字（Bean 名 `bigModel`、模型名 `deepseek-reasoner`）分别对应"点名对象"与"这把模型是谁"——审计台账（场景一）核对前者，模型路由核对后者。

#### 场景三：平台工程——Bean 冲突与漏配的启动期诊断探针（确定性·实跑）

- **业务现场**：多环境迁移后启动失败，值班同学面对一屏栈没有手册；平台组要一本"启动期诊断手册"，把每种装配错误的**真实报错文案**收进去。
- **痛点**：冲突/漏配的文案散落在各次事故里没人收集；更隐蔽的是"漏配 api-key"这类漂移**启动不报错**，健康检查全绿、第一个用户请求才炸。
- **落点**：§3 要点 2（AUTOMATIC 冲突即启动失败）+ §4.2（api-key 是 Bean 创建的条件开关）。两个探针各自起一个最小 Boot 上下文（非 web、关日志），把异常链原样打出来。
- **设计要点**：探针**必须放在主应用扫描半径之外**（本工程放 `test93probe` 包）——第一版把探针放成 `test.test93.probe.*`，主应用的组件扫描把探针的两个模型 Bean 泄进了主上下文、主应用反被探针拖炸，反而活体演示了 §3 要点 1 的扫描半径规则与 §8 坑位 4；探针不发任何模型请求（装配期失败先于一切 HTTP）。

```java
// test93probe/conflict/ConflictProbe.java —— 场景三探针 1：AUTOMATIC + 两个 ChatModel Bean
// 独立 Boot 上下文（非 web、关日志关 banner）：上下文里放两个 ChatModel Bean + 一个
// AUTOMATIC 模式的 @AiService——启动期必然失败，探针把异常链原样打出来，
// 框架的冲突文案就是平台"启动期诊断手册"的第一条。不启 web 服务、不发任何模型请求。
// 注意：探针必须放在主应用(test.test93)扫描半径之外——@SpringBootApplication 默认扫本包+全部
// 子包，探针若放成 test.test93.probe.*，它的两个模型 Bean 会泄进主应用上下文（实跑踩过的坑，
// 反过来实锤了 §3 要点 1 的扫描半径规则）。探针的 @SpringBootApplication 在本包，只扫本包。
package test93probe.conflict;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import test.test93.StubChatModel;

@SpringBootApplication
public class ConflictProbe {

    public static void main(String[] args) {
        System.setProperty("logging.level.root", "OFF");   // 关框架日志：只看探针自己的诊断输出
        SpringApplication app = new SpringApplication(ConflictProbe.class);
        app.setWebApplicationType(WebApplicationType.NONE); // 探针不启 web 服务，失败发生在 Bean 装配期
        app.setBannerMode(Banner.Mode.OFF);
        try {
            app.run(args);
            System.out.println("启动成功——预期之外的分支，检查框架版本！");
        } catch (Throwable failure) {
            // 异常链逐环打印：BFPP 阶段的失败不包 BeanCreationException，框架文案直接裸抛
            System.out.println("== 探针 1：AUTOMATIC + 2 个 ChatModel Bean ==");
            Throwable cause = failure;
            int depth = 0;
            while (cause != null && depth < 6) {
                System.out.println("[" + depth + "] " + cause.getClass().getName()
                        + "：" + cause.getMessage());
                cause = cause.getCause();
                depth++;
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoModelConfig {

        @Bean("modelOne")
        public ChatModel modelOne() {
            return new StubChatModel("m1");
        }

        @Bean("modelTwo")
        public ChatModel modelTwo() {
            return new StubChatModel("m2");
        }
    }
}

// AUTOMATIC 模式（默认）：上下文里同类型 ChatModel Bean > 1 → 启动即炸（§3 要点 2）
@AiService
interface AutoAssistant {

    @SystemMessage("你是助手")
    String chat(String userMessage);
}
```

```java
// test93probe/missing/MissingModelProbe.java —— 场景三探针 2：AUTOMATIC + 0 个模型 Bean
// 上下文里没有任何 ChatModel Bean，open-ai starter 的属性块也整个缺席——api-key 条件开关
// 关着（§4.2），openAiChatModel Bean 不会创建。AUTOMATIC 的 @AiService 找不到可挂的模型。
// 实证两段行为：①启动竟然能过（探针 2 首跑意外发现——失败不发生在启动期）；
// ②首次取用 Bean 才炸（lazy：FactoryBean.getObject 拖到第一次 getBean 才跑）。
// 同样遵守扫描半径纪律：本探针在 test93probe 包（主应用扫描半径之外），只扫自己。
package test93probe.missing;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.spring.AiService;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class MissingModelProbe {

    public static void main(String[] args) {
        System.setProperty("logging.level.root", "OFF");
        SpringApplication app = new SpringApplication(MissingModelProbe.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        try {
            ConfigurableApplicationContext ctx = app.run(args);
            // 第一段：启动能过——打印实锤，然后主动取用，把藏起来的失败逼出来
            System.out.println("== 探针 2：AUTOMATIC + 0 个模型 Bean（api-key 条件开关关着） ==");
            System.out.println("[启动段] 上下文启动成功（含 LonelyAssistant 的 Bean 定义，未实例化）");
            System.out.println("[取用段] ctx.getBean(LonelyAssistant.class) ——");
            try {
                ctx.getBean(LonelyAssistant.class).chat("你好");
                System.out.println("取用成功——预期之外的分支，检查框架版本！");
            } catch (Throwable failure) {
                Throwable cause = failure;
                int depth = 0;
                while (cause != null && depth < 6) {
                    System.out.println("[" + depth + "] " + cause.getClass().getName()
                            + "：" + cause.getMessage());
                    cause = cause.getCause();
                    depth++;
                }
            } finally {
                ctx.close();
            }
        } catch (Throwable failure) {
            System.out.println("== 探针 2：AUTOMATIC + 0 个模型 Bean（api-key 条件开关关着） ==");
            Throwable cause = failure;
            int depth = 0;
            while (cause != null && depth < 6) {
                System.out.println("[" + depth + "] " + cause.getClass().getName()
                        + "：" + cause.getMessage());
                cause = cause.getCause();
                depth++;
            }
        }
    }
}

// AUTOMATIC 模式：一个模型 Bean 都没有——"api-key 没配"最常见的配置漂移形态
@AiService
interface LonelyAssistant {

    @SystemMessage("你是助手")
    String chat(String userMessage);
}
```

✅ 验证（探针 stdout 原文，两条命令各跑一次）：

```bash
mvn compile exec:java -Dexec.mainClass=test93probe.conflict.ConflictProbe
```

```text
== 探针 1：AUTOMATIC + 2 个 ChatModel Bean ==
[0] dev.langchain4j.service.IllegalConfigurationException：Conflict: multiple beans of type dev.langchain4j.model.chat.ChatModel are found: [modelOne, modelTwo]. Please specify which one you wish to wire in the @AiService annotation like this: @AiService(wiringMode = EXPLICIT, chatModel = "<beanName>").
```

```bash
mvn compile exec:java -Dexec.mainClass=test93probe.missing.MissingModelProbe
```

```text
== 探针 2：AUTOMATIC + 0 个模型 Bean（api-key 条件开关关着） ==
[启动段] 上下文启动成功（含 LonelyAssistant 的 Bean 定义，未实例化）
[取用段] ctx.getBean(LonelyAssistant.class) ——
[0] org.springframework.beans.factory.BeanCreationException：Error creating bean with name 'lonelyAssistant': FactoryBean threw exception on object creation
[1] dev.langchain4j.service.IllegalConfigurationException：Please specify either chatModel or streamingChatModel
```

三个读点：

- **探针 1 的文案是"自解释报错"的样板**——点名全部候选 Bean 名、直接给出 EXPLICIT 修复代码模板，排障时看文案就改；冲突检查发生在 BeanFactoryPostProcessor 阶段（早于一切 Bean 实例化），所以异常链只有一环、启动是**真 fail-fast**；
- **探针 2 实证"延迟失败"**：0 个模型 Bean 时**启动竟然能过**（Bean 定义懒实例化），首次 `getBean` 才炸——这正是漏配 api-key 的危险形态：健康检查全绿、第一个用户请求才暴露。对策：部署后的就绪探针里放一次对每个 AiService 的 `getBean`（或首调），把失败从线上第一单拉回部署时刻；
- 探针 2 的报错路径也解释了 §4.2 的表述"表现是找不到 Bean，不是 Key 无效"——api-key 没配 = 条件开关关着 = `openAiChatModel` Bean 不存在 = AUTOMATIC 无候选可挂，两层原因叠成这一条文案。

#### 场景四：跨境电商——一行配置切换分类模型（确定性·stub）

- **业务现场**：跨境电商平台的多区域站点共用一套售后分类接口，各站点成本预算不同——有的站用小模型、有的站要换更稳的模型，运营想按站点自行调整。
- **痛点**：模型名写在注解里，"换模型" = 改代码 + 发版 + 回归，一个站点一次；几轮下来代码里出现多个分支复制体。
- **落点**：§3 的"12 个属性全部支持 `${placeholder}`" + §4.2 判据"Bean 名管'这个智能体用哪个模型'"——Bean 名外置进配置，一份代码多份配置。
- **设计要点**：注解里写占位符原样（场景一台账可见），解析由框架在装配期完成；验证闭环分两步——现值 `fastModel` 时回复前缀是 `fastModel`，把 yaml 这一行改成 `bigModel` 重启，前缀同步变 `bigModel`（两步均已实跑取证）。

```java
// test/test93/controller/ClassifyController.java —— 场景四：占位符点名的切换实锤
// QuickClassifier 的 chatModel 属性 = ${l4j.classifier-model}，yaml 现值 fastModel——
// 回复前缀 [fastModel|deepseek-chat] 证明占位符解析生效；yaml 改成 bigModel 后
// 重启再 curl，前缀同步变 [bigModel|deepseek-reasoner]——"一行配置切模型"的完整闭环。
package test.test93.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import test.test93.assistant.QuickClassifier;

@RestController
@RequestMapping("/test93/s4")
public class ClassifyController {

    private final QuickClassifier classifier;

    public ClassifyController(QuickClassifier classifier) {
        this.classifier = classifier;
    }

    @GetMapping("/classify")
    public String classify(@RequestParam String question) {
        return classifier.classify(question);
    }
}
```

✅ 验证（curl + 预期响应原文；yaml 现值 `classifier-model: fastModel`）：

```bash
curl -s -G "http://localhost:8081/test93/s4/classify" --data-urlencode "question=下单三天了还没发货"
```

```text
[fastModel|deepseek-chat] 已收到：下单三天了还没发货
```

把 yaml 里的一行改成 `classifier-model: bigModel`、重启、再 curl——同一接口、零代码改动：

```text
[bigModel|deepseek-reasoner] 已收到：下单三天了还没发货
```

两个读点：**配置管"这个环境用谁"、代码管"有哪些可选"**——两把模型的 Bean 定义不动，切换只是配置值变化；EXPLICIT 的"全指定纪律"（§3 要点 3）在占位符形态下同样成立——属性写的是占位符，装配前解析出的还是那个 Bean 名，占位符解析不出来（拼错键名）会在装配期报找不到 Bean。

#### 场景五：金融与法务——RAG 隐形 Bean 的装配验证台（确定性·实跑）

- **业务现场**：知识库问答上线前，合规要核"检索接的是哪个库"——生产要求向量库落盘、多实例共享。
- **痛点**：§5 的隐形 Bean 坑没有报错面——工程里忘了定义 `EmbeddingStore` Bean，`RagAutoConfiguration` **静默**注册内存存储，启动全绿、重启丢数据、多实例不共享，直到用户发现"上次问过的问题它又不知道了"。
- **落点**：§5 + 配置审查口诀"见到 EmbeddingModel Bean 就问一句：EmbeddingStore 是谁？"——本场景把口诀做成端点：替你问，并把答案点名。
- **设计要点**：`EmbeddingProbeConfig` 故意只给一个嵌入桩 Bean、**不定义**任何 `EmbeddingStore`/`ContentRetriever` Bean——这正是"忘了接生产向量库"的配置形态；审计端点取 Bean 实例读 `getClass()`（声明类型是接口，具体类才是实锤）。`KbAssistant` 的 `contentRetriever = "contentRetriever"` 点的正是这个静默 Bean——显式点名与静默存在两种姿势在同一个 demo 里对照。

```java
// test/test93/config/EmbeddingProbeConfig.java —— 场景五的引子：只给一个 EmbeddingModel Bean
// 故意不定义 EmbeddingStore Bean——RagAutoConfiguration 见到 EmbeddingModel 而上下文缺
// EmbeddingStore 时，会静默注册 InMemoryEmbeddingStore + contentRetriever（§5 隐形 Bean 坑）。
// 生产里这正是"忘了接生产向量库、内存存储悄悄上岗"的配置形态。
package test.test93.config;

import dev.langchain4j.model.embedding.EmbeddingModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import test.test93.StubEmbeddingModel;

@Configuration(proxyBeanMethods = false)
public class EmbeddingProbeConfig {

    @Bean   // Bean 名随意：RAG 自动装配的条件判据是"类型存在"，不认名字
    public EmbeddingModel stubEmbeddingModel() {
        return new StubEmbeddingModel();
    }
}
```

```java
// test/test93/controller/RagProbeController.java —— 场景五：RAG 隐形 Bean 的装配验证台
// "见到 EmbeddingModel Bean 就问一句：EmbeddingStore 是谁？"——本端点替你问，并把答案点名：
// embeddingStore 的具体类是 InMemoryEmbeddingStore（内存存储、重启即丢、多实例不共享），
// contentRetriever 的具体类是 EmbeddingStoreContentRetriever——隐形 Bean 在审计里现出原形。
package test.test93.controller;

import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/test93/s5")
public class RagProbeController {

    private final ListableBeanFactory bf;

    public RagProbeController(ListableBeanFactory bf) {
        this.bf = bf;
    }

    @GetMapping("/rag-audit")
    public String ragAudit() {
        List<String> embeddingModels = List.of(bf.getBeanNamesForType(EmbeddingModel.class));
        List<String> stores = List.of(bf.getBeanNamesForType(EmbeddingStore.class));
        List<String> retrievers = List.of(bf.getBeanNamesForType(ContentRetriever.class));
        StringBuilder out = new StringBuilder();
        out.append("== 场景五：RAG 隐形 Bean 装配验证 ==\n");
        out.append("EmbeddingModel Bean = ").append(embeddingModels).append("（我们显式配的桩）\n");
        out.append("EmbeddingStore Bean = ").append(stores).append("\n");
        // 取实例读 getClass()：声明类型是接口 EmbeddingStore，具体类才是实锤
        stores.forEach(name -> out.append("  └ ").append(name).append(" 的具体类 = ")
                .append(bf.getBean(name).getClass().getName()).append("\n"));
        out.append("ContentRetriever Bean = ").append(retrievers).append("\n");
        retrievers.forEach(name -> out.append("  └ ").append(name).append(" 的具体类 = ")
                .append(bf.getBean(name).getClass().getName()).append("\n"));
        out.append("判定：全工程没写过任何 EmbeddingStore/ContentRetriever Bean——上两行是 RagAutoConfiguration 静默注册的\n");
        out.append("审查口诀：见到 EmbeddingModel Bean 就问一句：EmbeddingStore 是谁？");
        return out.toString();
    }
}
```

✅ 验证（curl + 预期响应原文）：

```bash
curl -s "http://localhost:8081/test93/s5/rag-audit"
```

```text
== 场景五：RAG 隐形 Bean 装配验证 ==
EmbeddingModel Bean = [stubEmbeddingModel]（我们显式配的桩）
EmbeddingStore Bean = [embeddingStore]
  └ embeddingStore 的具体类 = dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore
ContentRetriever Bean = [contentRetriever]
  └ contentRetriever 的具体类 = dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever
判定：全工程没写过任何 EmbeddingStore/ContentRetriever Bean——上两行是 RagAutoConfiguration 静默注册的
审查口诀：见到 EmbeddingModel Bean 就问一句：EmbeddingStore 是谁？
```

两个读点：**具体类 `InMemoryEmbeddingStore` 就是坑的实锤**——审查端点把"内存存储已上岗"从口诀变成一行类名，多实例部署的评审看到它就该打回；自动装配的两个 Bean 名（`embeddingStore`/`contentRetriever`）与方法名一致（§3.1 的"Bean 名 = 方法名"），EXPLICIT 点名或审计时直接用这两个名字。

#### 场景六：在线教育——流式助教的逐字上屏（确定性·stub）

- **业务现场**：课堂助教把概念讲解逐字推到讲义区，学生看着字往外蹦；后端是 WebFlux，前端消费 SSE。
- **痛点**：整段返回要等模型写完，讲义区一片空白十几秒；且流式能力与同步模型是两套供给——EXPLICIT 漏点 `streamingChatModel` 会**静默无流**（不回落，§3 要点 3）。
- **落点**：§4 流式差异——返回类型声明 `Flux<String>`，`langchain4j-reactor` 的 3 个适配类经 SPI 把 TokenStream 转 Flux（依赖已在 §7.2 pom）；EXPLICIT 下只点名 `stubStreamingChatModel`。
- **设计要点**：桩模型把回复切成固定 4 字符一片逐片推送——**帧序由代码决定**，curl 逐帧可见、逐帧可抄；SSE 出口用 `produces = TEXT_EVENT_STREAM_VALUE`。

```java
// test/test93/controller/NarratorController.java —— 场景六：流式逐字上屏（SSE 出口）
// 返回 Flux<String> + TEXT_EVENT_STREAM：框架经 TokenStream→Flux 适配器把桩模型的逐片回调
// 转成 SSE 帧——curl -N 逐帧可见，帧序由桩模型代码决定，完全确定。
package test.test93.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import test.test93.assistant.StreamingNarrator;

@RestController
@RequestMapping("/test93/s6")
public class NarratorController {

    private final StreamingNarrator narrator;

    public NarratorController(StreamingNarrator narrator) {
        this.narrator = narrator;
    }

    @GetMapping(value = "/narrate", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> narrate(@RequestParam String topic) {
        return narrator.narrate(topic);
    }
}
```

✅ 验证（curl -N 逐帧读；预期帧原文）：

```bash
curl -s -N -G "http://localhost:8081/test93/s6/narrate" --data-urlencode 'topic=闭包'
```

```text
data:[stu

data:b流式]

data: 开讲：

data:闭包
```

三个读点：四帧内容拼起来正是桩模型的完整回复 `[stub流式] 开讲：闭包`（14 字符 ÷ 每片 4 字符 = 3 全片 + 1 尾片）——"逐字上屏"的每一片都对应桩模型的一次 `onPartialResponse` 回调；`data:` 行即 SSE 帧形态，前端 `EventSource`/fetch 流式reader 直接消费；第三帧以空格开头（` 开讲：`）是原文的第四个字符恰好是空格——桩模型不改写内容，帧边界忠实于切片。

❓ 一问自查：为什么本篇六个场景的预期输出能全部逐字照抄？（答案：全部是确定性档——桩模型的回复由代码算出、探针的拦截发生在启动期或首次取用、隐形 Bean 的类名由自动装配条件唯一决定，代码路径里零 LLM 调用零网络；桩不换、配置不改，输出就一字不差。模型真身不进任何一条已验证路径——这正是 Boot 面做装配期审计的优势：**装配对不对，不用花一次模型调用就能验完**。）

## 8. 场景边界与架构师坑位

**适用场景**：Spring Boot 宿主的全部 LangChain4j 用法（声明式智能体以 Bean 形态进业务层）；多模型/多租户的 EXPLICIT 点名装配；`@Profile` 环境级开关；启动期工具清单审计（注册事件）。

**不适用场景**：非 Spring 宿主（Quarkus 有更全的官方扩展——Dev UI 热调参、原生可观测，LC4j 的事件体系就是从 Quarkus backport 的；Helidon/Micronaut 另有集成）；需要 Advisor 式请求改写的横切逻辑——**LC4j 没有 Advisor 概念**，listener 的 `ChatRequest` 只读（14 篇），请求改写靠 `chatRequestTransformer` 或模型装饰器。另：需要改写请求的复杂横切编排先想清楚 `chatRequestTransformer` 够不够（LangChain4j 无 Advisor）；Quarkus 团队走 Quarkiverse 扩展。

坑位清单：

1. **EXPLICIT 全指定**：漏写的属性 = 不装配，不报错——EXPLICIT 切换后逐项核对 11 个 Bean 名；
2. **隐形 RAG Bean**：见 §5，"EmbeddingModel 在、EmbeddingStore 是谁"进配置审查清单；
3. **streaming 静默 WARN**：`max-retries`/`supported-capabilities` 配在 streaming 子块只 WARN 不 fail——审计盯两键；
4. **扫描半径**：接口放扫描半径外静默失效；`@Profile` 是唯一内置开关；
5. **boot3 独有的执行器桥**：`langchain4j.executor.use-spring-task-executor=true` 只在 boot3 starter 有（MDC/trace 随线程跳变传播），boot4 下要另行处理，且它是进程级全局 SPI——多租户差异化传播不适用；
6. **YAML 配不出动态头**：`customHeaders(Supplier)` 的每请求求值语义只有代码装配能给，YAML 的 `custom-headers` 是静态 Map。

## 9. 规格参考：本篇用到的全部 API

**`@AiService`（`dev.langchain4j.service.spring`，两代 starter 签名一致）**

| 属性 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `wiringMode` | `AiServiceWiringMode` | `AUTOMATIC` | 枚举仅 `AUTOMATIC`/`EXPLICIT` |
| `chatModel` / `streamingChatModel` | String | `""` | Bean 名，EXPLICIT 下生效 |
| `chatMemory` / `chatMemoryProvider` | String | `""` | 二选一语义同 builder |
| `contentRetriever` / `retrievalAugmentor` | String | `""` | 同时给时 augmentor 优先 |
| `moderationModel` / `toolProvider` | String | `""` | — |
| `toolExecutionErrorHandler` / `toolArgumentsErrorHandler` | String | `""` | 04 篇双 handler 的 Bean 化 |
| `tools` | `String[]` | `{}` | 占位符可逗号分隔多 Bean 名 |

**属性键**：`langchain4j.open-ai.chat-model.*` 32 键（§4 表列常用）；`langchain4j.rag.retrieval.max-results / min-score`；boot3 独有 `langchain4j.executor.use-spring-task-executor`。

**事件**：`AiServiceRegisteredEvent(Object source, Class<?> aiServiceClass, List<ToolSpecification> toolSpecifications)`——`ApplicationListener` 监听，启动期审计钩子。

## 10. 小结

金句收束：**接口标一下，装配全自动；属性管三要素，Bean 名管点名——Spring 宿主的 LangChain4j，配置面比想象小，坑都藏在"静默"里。**

合上书自测：

1. boot3 与 boot4 两代 starter 的命名规则与实质差异是什么？本体系该用哪代、注意什么版本基线？
2. AUTOMATIC 模式下同类型多个 Bean 会发生什么？EXPLICIT 模式的"全指定纪律"指什么？
3. `@AiService` 的扫描半径是哪两处？环境开关用什么做？
4. streaming 子块配 `max-retries` 会发生什么？为什么是 WARN 不是报错？
5. RAG 自动装配的隐形 Bean 坑是什么？审查口诀是什么？
6. 与 Spring AI 共存的三条纪律是什么？哪类横切逻辑 LC4j 接不住？
7. `OpenAiAutoConfiguration` 生产哪些 Bean？默认 Bean 名从哪来？同类型两个 `ChatModel` Bean 时 AUTOMATIC/EXPLICIT 各自如何？属性根/子块/profile 三层各管什么？

下一钩子：装配好的智能体还缺外部工具生态——下一篇讲 MCP：LangChain4j 为什么自研了整套协议栈、三种传输怎么选、`McpToolProvider` 的动态加减与错误语义，以及与 Spring AI MCP 客户端的配置面对照。

**本篇之后的路**：到这儿“智能体怎么住进 Spring”已经闭环——下一步 [教程 27-LangChain4j框架/11-MCP协议接入] 把外部工具接进来，模型侧的供应商选择回看 09 篇的矩阵与验收集；生产观测与守卫接 14 篇。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-spring-boot4-starter / langchain4j-open-ai-spring-boot4-starter 1.22.0-beta32 jar javap + langchain4j-spring 仓库 tag 1.22.0-beta32 源码逐文件 diff；boot4 starter 编译基线 Boot 4.0.5 为 pom 实证）。

2026-10-24 基础篇深化（§3.1 自动配置 Bean 装配链：OpenAiAutoConfiguration 八个 Bean 方法与默认 Bean 名、RagAutoConfiguration 两个条件 Bean、AiServiceFactory 11 个 setter，均 javap 实证；§4.1 多模型命名/冲突/EXPLICIT 点名与症状表 + 双模型代码；§4.2 属性根/子块/profile 三层配置与 YAML 示例；修复迭代24合并遗留的事件行截断与 §9 缺号（小结顺延为 §9）；自测补 7-9 + 本篇之后的路）。

2026-11-14 企业级场景补充（新 §7 企业级应用场景：速查表 14 行 6 组〔SaaS 与企业服务×3/电商与零售×2/IT 运维×3/金融与法务×2/在线教育×2/跨境电商与内容出海×2〕+ 6 个重点场景 test93 Boot 工程 demo〔本夹唯一 Boot 面篇：包根 test.test93、启动类 ApplicationTest93、路由 /test93/**、application-test93.yaml 四处自洽，26 夹 13 篇同款形态〕——六场景全部确定性档零 LLM 零网络零烧额度：①装配体检台账（AiServiceRegisteredEvent 台账两列分摆：注解声明列 vs 事件工具清单列〔beta32 字节码实证 toolSpecifications 为全上下文一份〕）②EXPLICIT 双模型点名（桩模型 [标签] 前缀谁点名谁应答）③启动期诊断双探针（AUTOMATIC 冲突 fail-fast 官方文案原文 + 0 Bean 延迟失败两段行为——启动能过、首次取用才炸）④占位符点名切模型两态（fastModel→bigModel 一行配置重启复验）⑤RAG 隐形 Bean 具体类点名（InMemoryEmbeddingStore + EmbeddingStoreContentRetriever 实锤）⑥流式 SSE 帧序（桩 4 字符切片、帧序由代码决定）；实跑取证 = /tmp/test93 起服务 18081 避让五端点 curl + 双探针 exec:java + 场景四两态重启复验，七路预期输出逐字节 VERBATIM MATCH，启动日志四行台账在 Netty started 之前 + ToolErrorHandlingNotice WARN 每 JVM 一次同步实证；实跑新知三条入文：探针必须放主应用扫描半径外（第一版泄 Bean 拖炸主应用反成 §3 要点 1 活体教材）/工程三个 main 不钉 mainClass 则 spring-boot:run 起不来/curl 中文裸拼 URL 吃 400（`-G` + `--data-urlencode` 标准姿势，复测 400 复现）；BOM 双轨 `dependency:tree` 复证（boot4 线 1.22.0-beta32、稳定线 1.22.0、RestClient 桥连带引入）；原 §7 场景边界/§8 规格参考/§9 小结顺移为 §8/§9/§10 全篇连号，篇内 § 引用零改挂（既有引用全落 §1-§6，新增节引用按新编号直写），全库外部对 10 篇节级引用仅 §2（项目 35/36）与 §6（27 夹 00/15 篇）均在插入点之前零受累；结构自检 0 发现，本节零新增 mermaid）。
