# Spring Boot 集成

> **定位**：本篇讲 LangChain4j 怎么住进 Spring Boot——`@AiService` 怎么把一个接口变成 Bean、starter 的属性体系、AUTOMATIC 与 EXPLICIT 两种装配模式、RAG 自动装配的隐形 Bean、以及与 Spring AI 同仓共存的姿势。读者画像：Spring Boot 开发者（本体系读者天然满足）。前置阅读：[教程 27-LangChain4j框架/03-AiServices声明式智能体] 与 [教程 27-LangChain4j框架/09-模型供应商矩阵与适配层]。所有签名以本地 `langchain4j-spring-boot4-starter:1.22.0-beta32` jar javap 与源码实证为准。

## 1. 地图：两代 starter 与一个命名规则

LangChain4j 的 Spring 集成在独立仓库 `langchain4j/langchain4j-spring`，**Boot 3 代与 Boot 4 代双线并行、同版本号同步发布**，命名规则一条：`langchain4j-{集成名}-spring-boot-starter`（Boot 3）与 `langchain4j-{集成名}-spring-boot4-starter`（Boot 4）。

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
      api-key: ${DEEPSEEK_API_KEY}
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

`@AiService` 背后是一条四步流水线（boot4 starter 源码实证，两代 starter 逻辑相同）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 320, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    A["① 扫描<br/>AiServiceScannerProcessor<br/>启动类包 + @ComponentScan 包"] --> B["② 清点<br/>BeanFactoryPostProcessor<br/>按类型清点组件 Bean"]
    B --> C["③ 替身注册<br/>删原定义 → AiServiceFactory<br/>（FactoryBean）+ 按名引用"]
    C --> D["④ 实例化<br/>AiServices.builder(接口)<br/>…build() + 发布注册事件"]
```

四个工程要点全部来自这条流水线：

1. **扫描半径**：启动类所在包 + 所有 `@ComponentScan` 声明的包——接口放扫描半径外就是"注解了但没生效"，且不报错；`@Profile` 可做环境级开关（不匹配的 AiService 在扫描期被移除，是唯一的内置开关手段）；
2. **AUTOMATIC 冲突规则**：某类型**恰好 1 个** Bean → 自动挂；**多于 1 个** → 启动抛 `IllegalConfigurationException`（这是好事——多模型场景逼你表态）；
3. **EXPLICIT 模式**：`@AiService(wiringMode = EXPLICIT, chatModel = "bigModel", tools = "weatherTools")` 按 Bean 名点名——**切了 EXPLICIT 后没写的属性就是不装配**（不回落 AUTOMATIC），漏写 `chatMemory` 就是"无记忆服务"且不报错，EXPLICIT 全指定是纪律；
4. **事件出口**：注册完成发布 `AiServiceRegisteredEvent(this, aiServiceClass, toolSpecifications)`——监听它可以在启动期审计"每个智能体挂了哪些工具"，多租户平台的工具清单巡检钩子。

`@AiService` 全部 12 个属性（javap 实证）：`wiringMode` + 11 个 Bean 名引用（`chatModel`/`streamingChatModel`/`chatMemory`/`chatMemoryProvider`/`contentRetriever`/`retrievalAugmentor`/`moderationModel`/`toolProvider`/`toolExecutionErrorHandler`/`toolArgumentsErrorHandler`/`tools: String[]`），全部支持 `${placeholder}` 占位符，`tools` 占位符可解析出**逗号分隔**多个 Bean 名。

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

## 7. 场景边界与架构师坑位

**适用场景**：Spring Boot 宿主的全部 LangChain4j 用法（声明式智能体以 Bean 形态进业务层）；多模型/多租户的 EXPLICIT 点名装配；`@Profile` 环境级开关；启动期工具清单审计（注册事件）。

**不适用场景**：非 Spring 宿主（Quarkus 有更全的官方扩展——Dev UI 热调参、原生可观测，LC4j 的事件体系就是从 Quarkus backport 的；Helidon/Micronaut 另有集成）；需要 Advisor 式请求改写的横切逻辑——**LC4j 没有 Advisor 概念**，listener 的 `ChatRequest` 只读（14 篇），请求改写靠 `chatRequestTransformer` 或模型装饰器。

坑位清单：

1. **EXPLICIT 全指定**：漏写的属性 = 不装配，不报错——EXPLICIT 切换后逐项核对 11 个 Bean 名；
2. **隐形 RAG Bean**：见 §5，"EmbeddingModel 在、EmbeddingStore 是谁"进配置审查清单；
3. **streaming 静默 WARN**：`max-retries`/`supported-capabilities` 配在 streaming 子块只 WARN 不 fail——审计盯两键；
4. **扫描半径**：接口放扫描半径外静默失效；`@Profile` 是唯一内置开关；
5. **boot3 独有的执行器桥**：`langchain4j.executor.use-spring-task-executor=true` 只在 boot3 starter 有（MDC/trace 随线程跳变传播），boot4 下要另行处理，且它是进程级全局 SPI——多租户差异化传播不适用；
6. **YAML 配不出动态头**：`customHeaders(Supplier)` 的每请求求值语义只有代码装配能给，YAML 的 `custom-headers` 是静态 Map。

## 8. 规格参考：本篇用到的全部 API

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

## 9. 适用与不适用

**适用场景**：企业 Spring Boot 宿主的 LangChain4j 全场景（生产装配的默认形态）；多环境多模型的配置化装配；需要把 AI 能力当普通 Bean 注入的架构风格。

**不适用场景**：学习与原型（01 篇的纯 Java 形态更轻）；需要改写请求的复杂横切编排（无 Advisor，先想清楚 `chatRequestTransformer` 够不够）；Quarkus 团队（走 Quarkiverse 扩展，功能面更全）。

## 10. 小结

金句收束：**接口标一下，装配全自动；属性管三要素，Bean 名管点名——Spring 宿主的 LangChain4j，配置面比想象小，坑都藏在"静默"里。**

合上书自测：

1. boot3 与 boot4 两代 starter 的命名规则与实质差异是什么？本体系该用哪代、注意什么版本基线？
2. AUTOMATIC 模式下同类型多个 Bean 会发生什么？EXPLICIT 模式的"全指定纪律"指什么？
3. `@AiService` 的扫描半径是哪两处？环境开关用什么做？
4. streaming 子块配 `max-retries` 会发生什么？为什么是 WARN 不是报错？
5. RAG 自动装配的隐形 Bean 坑是什么？审查口诀是什么？
6. 与 Spring AI 共存的三条纪律是什么？哪类横切逻辑 LC4j 接不住？

下一钩子：装配好的智能体还缺外部工具生态——下一篇讲 MCP：LangChain4j 为什么自研了整套协议栈、三种传输怎么选、`McpToolProvider` 的动态加减与错误语义，以及与 Spring AI MCP 客户端的配置面对照。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-spring-boot4-starter / langchain4j-open-ai-spring-boot4-starter 1.22.0-beta32 jar javap + langchain4j-spring 仓库 tag 1.22.0-beta32 源码逐文件 diff；boot4 starter 编译基线 Boot 4.0.5 为 pom 实证）。
