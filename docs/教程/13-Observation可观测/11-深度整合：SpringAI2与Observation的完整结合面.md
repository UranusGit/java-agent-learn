# 深度整合：Spring AI 2.0 与 Observation 的完整结合面

> **定位**：实战总装前的**深度基准篇**。00-10 你逐关学会了用观测，这一关把镜头拉远：Spring AI 2.0 到底在**哪些位置**埋了观测、每个位置**给你什么**、**全部配置键**长什么样、Boot **自动装配链**如何把它们串起来、你在**每个环节**的替换点在哪。全部结论来自本地 2.0.0 jar 的 javap/字节码实证（铁律 0），读完这一篇，Spring AI 2.0 的观测整合面在你手里没有盲区。
>
> **前置阅读**：[教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]~[10-观测测试与跨服务传播：TestObservationRegistry与trace透传]。**读者画像**：准备把 Observation 用进生产、需要一张"完整地图"再动手的架构师。
>
> **版本基准**：Spring Boot 4.1.0 + Spring AI 2.0.0 + micrometer-observation 1.17.0。


## 11.1 整合全景：三层结构一张图

> **延伸**：不走 Observation 门面的框架如何接 OTel——AgentScope Java 直接产 OTel span（OtelTracing 中间件），与本夹的 Micrometer 门面是两条路：一个在 Observation API 上抽象（换后端不改代码），一个原生绑定 OTel（语义更贴但换后端要动中间件）。对照 → [教程 26-AgentScopeJava框架/18-可观测成本治理与高可用]。

Spring AI 与 Observation 的结合是清晰的三层——**埋点层（框架代码里的 Observation 调用）→ 装配层（Boot 自动装配把 Registry/Handler/Convention 连起来）→ 消费层（你写的 Handler/指标/trace/前端）**：

先看埋点层——七个埋点全部长在 Spring AI 内部（不可改）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    CC["ChatClient<br/>spring-ai-client-chat"] --> REG["ObservationRegistry"]
    CM["ChatModel<br/>spring-ai-model"] --> REG
    AD["Advisor<br/>spring-ai-client-chat"] --> REG
    TC["ToolCalling<br/>spring-ai-model"] --> REG
    EM["Embedding<br/>spring-ai-model"] --> REG
    IM["ImageModel<br/>spring-ai-model"] --> REG
    VS["VectorStore<br/>spring-ai-vector-store"] --> REG
    AUTO["装配层：6 个 AutoConfiguration<br/>（Boot 自动装配，注册内置 Handler/Convention）"] --> REG
```

再看消费层——你能写的五个扩展点：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    REG2["ObservationRegistry"] --> H["自定义 Handler"]
    REG2 --> CV["自定义 Convention"]
    REG2 --> F["自定义 Filter/Predicate"]
    REG2 --> M["MeterRegistry 指标"]
    REG2 --> T["Tracer 链路"]
```

两张图合看就是整合全景的三层结构：埋点层在框架内部只管发事件（第一张，含装配层的六个自动装配），消费层全部开放给你（第二张）——"框架埋点不可改、消费出口全开放"就是这套体系的分工边界。

**核心契约**：埋点层只依赖 `ObservationRegistry` 一个接口——所以消费层加多少种消费者，框架代码零感知（00 关"收音机"比喻的架构保障）。

## 11.2 七大观测点完全清单（jar 实证）

| # | 观测点 | 领域 Context（真实 FQCN） | 所在 jar | span 名（DEFAULT_NAME 实证） | 你能拿到什么 |
|---|---|---|---|---|---|
| 1 | ChatClient 调用 | `o.s.ai.chat.client.observation.ChatClientObservationContext` | spring-ai-client-chat | `spring.ai.chat.client` | 请求上下文、advisor/工具清单（高基数） |
| 2 | ChatModel 调用 | `o.s.ai.chat.observation.ChatModelObservationContext` | spring-ai-model | `gen_ai.client.operation`（contextual 名 `chat "provider"`） | 完整 Prompt、ChatResponse、**Usage/Token**、全部请求参数（temperature/topK…） |
| 3 | Advisor 执行 | `o.s.ai.chat.client.advisor.observation.AdvisorObservationContext` | spring-ai-client-chat | —（按 advisor 名） | `getAdvisorName()/getOrder()/getChatClientRequest()/getChatClientResponse()` |
| 4 | 工具调用 | `o.s.ai.tool.observation.ToolCallingObservationContext` | spring-ai-model | `spring.ai.tool` | `getToolDefinition()`（名/描述/Schema）、`getToolCallArguments()`、`setToolCallResult()`、`getToolType()/getToolCallId()` |
| 5 | Embedding | `o.s.ai.embedding.observation.EmbeddingModelObservationContext` | spring-ai-model | `gen_ai.client.operation`（embedding 语境） | 输入文本数、维度（`Embedding.getOutput().length`）、usage |
| 6 | ImageModel | `o.s.ai.image.observation.ImageModelObservationContext` | spring-ai-model | — | prompt、options |
| 7 | VectorStore | `o.s.ai.vectorstore.observation.VectorStoreObservationContext` | spring-ai-vector-store | 按 operation | `getOperationName()/getDatabaseSystem()/getCollectionName()/getQueryRequest()/getQueryResponse()/getDimensions()/getSimilarityMetric()` |

> 这张表就是"你能观测什么"的上限——任何监控需求，先到这里找对应的 Context；表里没有的（如"模型排队时间"），才需要自己埋业务观测（01 关的 `shift.resolve` 姿势）。

## 11.3 配置键总表（全量 9 个，全部本地 2.0.0 metadata 实证）

| 配置键 | 默认 | 作用层 | 说明 |
|---|---|---|---|
| `spring.ai.chat.client.observations.log-prompt` | false | **ChatClient 层** | 把请求 prompt 原文打进**日志**（`ChatClientPromptContentObservationHandler`，`onStop` 里 `logger.info`——内容不进 span 属性） |
| `spring.ai.chat.client.observations.log-completion` | false | **ChatClient 层** | 把回复内容打进**日志**（`ChatClientCompletionObservationHandler`，同上） |
| `spring.ai.chat.observations.log-prompt` | false | **ChatModel 层** | 把发给 LLM 的完整 prompt 打进**日志**（`ChatModelPromptContentObservationHandler`——内容不进 span 属性） |
| `spring.ai.chat.observations.log-completion` | false | **ChatModel 层** | 把 LLM 回复打进**日志**（`ChatModelCompletionObservationHandler`，同上） |
| `spring.ai.chat.observations.include-error-logging` | false | ChatModel 层 | 错误信息进观测 |
| `spring.ai.image.observations.log-prompt` | false | ImageModel 层 | 图像 prompt 进观测 |
| `spring.ai.tools.observations.include-content` | false | **ToolCalling 层** | 工具参数+结果进观测 |
| `spring.ai.vectorstore.observations.log-query-response` | false | **VectorStore 层** | 检索命中文档进观测 |

**两个易踩的细节**（实证发现，多数教程讲错）：

1. **`chat.client` 与 `chat` 是两层不同的观测**：`spring.ai.chat.client.observations.*` 控制 ChatClient 层的内容出口（内容 Handler 在 `onStop` 里打日志）；`spring.ai.chat.observations.*` 控制 ChatModel 层（同款机制）。同一次请求里两层观测都存在（01 关 span 树），打开哪层就在哪层的日志看；
2. **全部默认 false 不是偷懒，是合规设计**：内容（prompt/参数/结果）都是高基数+潜在敏感数据，默认不进观测管道；打开必须配套脱敏（04 关范式）。
3. **内容 Handler 的 Tracer 双分支只影响日志格式，不影响开关生效**：`ChatClientAutoConfiguration` 与 `ChatObservationAutoConfiguration` 各有 `TracerPresentObservationConfiguration` / `TracerNotPresentObservationConfiguration` 两个装配分支（sources 实证）——Tracer 在场时内容 Handler 被 `TracingAwareLoggingObservationHandler` 包装（日志行带 traceId），不在场时注册裸 Handler 照常打日志。**不存在"没 Tracer 就静默不生效"**——别按那个误传去排查。

## 11.4 自动装配解剖：六个 AutoConfiguration 与 Tracer 双分支

jar 实证的装配类与关键行为：

| 模块（autoconfigure artifact） | AutoConfiguration 类 | 装配了什么 |
|---|---|---|
| model-chat-client | `ChatClientAutoConfiguration` | ChatClient.Builder（观测随 Registry 自动生效）+ chat.client 层内容 handler |
| model-chat-observation | `ChatObservationAutoConfiguration` | `ChatModelMeterObservationHandler`（token/耗时指标）+ 内容/错误 handler |
| model-tool | `ToolCallingAutoConfiguration` | 工具内容 filter/handler（`include-content` 开关） |
| model-embedding-observation | `EmbeddingObservationAutoConfiguration` | embedding 指标 handler |
| model-image-observation | `ImageObservationAutoConfiguration` | image 内容 handler |
| vector-store-observation | `VectorStoreObservationAutoConfiguration` | `VectorStoreQueryResponseObservationHandler`（`log-query-response` 开关） |

**TracerPresent / TracerNotPresent 双分支**（javap 实证存在于 `ChatObservationAutoConfiguration` 内部类）：classpath 有 tracing bridge 时，`ErrorLoggingObservationHandler` 走带 `Tracer` 的构造（错误日志带 traceId），否则走降级构造。同一双分支结构也存在于 `ChatClientAutoConfiguration`（client 层的内容 Handler 同款处理——见 §11.3 细节 3）。**这就是 06 关"引一个依赖，错误日志自动带链路号"的装配层原理**——你不用配任何东西，Boot 按依赖在场与否自动选择。

**你的替换点规则**（与 04 关实践互为印证）：

| 想替换什么 | 怎么做 | 装配依据 |
|---|---|---|
| 默认 Convention | 容器里放同类型 Bean（必要时 `@Primary`） | 自动装配 `@ConditionalOnMissingBean` 退位 |
| 加 Handler | `@Component`/`@Bean` 即自动挂 Registry | Boot 收集所有 `ObservationHandler` Bean |
| 加 Filter | `@Bean ObservationFilter` | 同上 |
| 掐观测 | `@Bean ObservationPredicate` | 同上 |

## 11.5 标签字典：三套 KeyNames 枚举全量（实证枚举值）

**ChatClient 观测**（`ChatClientObservationDocumentation`）：

| 基数 | 枚举 | 落到标签的 key |
|---|---|---|
| Low | `SPRING_AI_KIND` / `STREAM` | `spring.ai.kind`、是否流式 |
| High | `CHAT_CLIENT_ADVISORS` / `CHAT_CLIENT_TOOL_NAMES` / `CHAT_CLIENT_CONVERSATION_ID` | advisor 清单、工具名清单、会话 id |

**ChatModel 观测**（`ChatModelObservationDocumentation`）——**成本治理的金矿**：

| 基数 | 枚举 | key |
|---|---|---|
| Low | `AI_OPERATION_TYPE` / `AI_PROVIDER` / `REQUEST_MODEL` / `RESPONSE_MODEL` | `gen_ai.operation.name`、`gen_ai.system`、请求/响应模型名 |
| High | `REQUEST_TEMPERATURE/TOP_P/TOP_K/MAX_TOKENS/FREQUENCY_PENALTY/PRESENCE_PENALTY/STOP_SEQUENCES/STREAM/TOOL_NAMES`、`RESPONSE_ID/FINISH_REASONS`、**`USAGE_INPUT_TOKENS/OUTPUT_TOKENS/TOTAL_TOKENS/CACHE_READ_INPUT_TOKENS/CACHE_WRITE_INPUT_TOKENS`** | 全部推理参数 + Token 四件套 + 缓存命中 |

**ToolCalling 观测**（`ToolCallingObservationDocumentation`）：

| 基数 | 枚举 | key |
|---|---|---|
| Low | `AI_OPERATION_TYPE` / `AI_PROVIDER` / `SPRING_AI_KIND` / `TOOL_DEFINITION_NAME` / `TOOL_TYPE` | 工具名、工具类型（可聚合） |
| High | `TOOL_DEFINITION_DESCRIPTION` / `TOOL_DEFINITION_SCHEMA` / `TOOL_CALL_ID` / `TOOL_CALL_ARGUMENTS` / `TOOL_CALL_RESULT` | 描述/Schema/调用号/参数/结果 |

读法示范：`USAGE_CACHE_READ_INPUT_TOKENS`（缓存读 token）——DeepSeek 这类支持上下文缓存的模型，这个标签直接量化"缓存省了多少钱"，是 07 关成本计量的框架原生增强点（你只需在 Handler 里从 ChatResponse usage 取数，标签名对齐此约定即可与生态工具互通）。

**OTel 侧对齐词汇：gen_ai 语义约定（跨厂商说同一种话）**：

Spring AI 的 KeyNames 枚举不是自造词——落成标签后与 OpenTelemetry **gen_ai 语义约定**对齐。这套约定给 LLM 遥测定义了跨框架/跨厂商统一的 Span 属性名：不同语言栈、不同供应商的遥测进了同一个 Collector/后端还能聚合到一起，靠的就是这套词表。"所有服务的 Token 消耗""所有工具 P95 延迟"这类**跨服务聚合查询**，地基正是语义统一：

| Span 类型 | gen_ai.* 标准属性（或语义） | 对应本篇观测点 |
|---|---|---|
| LLM 调用 | `gen_ai.system`（openai/deepseek…）、`gen_ai.request.model`、`gen_ai.usage.input_tokens`/`output_tokens`、`gen_ai.response.finish_reasons` | 观测点 2 ChatModel |
| 工具调用 | 工具名/入参摘要/结果状态 | 观测点 4 ToolCalling（`ToolCallingObservationContext` 所载即此信息） |
| 检索 | 查询摘要/命中数/topk | 观测点 7 VectorStore（query/命中数/topK 同义） |

对照读法：`AI_PROVIDER`→`gen_ai.system`、`REQUEST_MODEL`→`gen_ai.request.model`、`USAGE_INPUT_TOKENS/OUTPUT_TOKENS`→`gen_ai.usage.input_tokens/output_tokens`、`FINISH_REASONS`→`gen_ai.response.finish_reasons`（复数——枚举名 FINISH_REASONS 本身即提示可多值）——**枚举名是 Spring AI 的写法，落出的标签 key 就是 gen_ai 词汇**。你的 Handler/Convention 只要按上面三套枚举对齐，就免费与 OTel 生态（Collector/存储后端/看板）互通。自定义扩展属性一律用自有前缀（`spring.ai.*`、公司域前缀），禁止占用 gen_ai 标准词位。

想在框架观测点之外手动给业务观测挂 gen_ai 词汇（如自建统一的模型调用门面），姿势是低基数 KeyName + `observe`：

```java
// 概念代码：按 gen_ai 语义打点（Micrometer Observation → OTel 语义桥接）
Observation.createNotStarted("chat.completion", registry)
    .lowCardinalityKeyValue("gen_ai.system", "openai")
    .lowCardinalityKeyValue("gen_ai.request.model", "gpt-4o-mini")
    .observe(() -> callModel(...));
// usage 在 stop 时通过 Observation.Context 放入（Spring AI 的 chat observation 自动带 usage；
// 内容是否导出到 span 属性由 11.3 的内容开关门控）
```

> **CONFIG_PREFIX 实证补注**（铁律 0，衔接 11.3 总表）：`ChatObservationProperties.CONFIG_PREFIX = "spring.ai.chat.observations"`、`ToolCallingProperties.CONFIG_PREFIX = "spring.ai.tools"`（嵌套 `Observations` 类绑定 `observations.include-content`），来源 spring-ai-autoconfigure-model-chat-observation 2.0.0 与 spring-ai-autoconfigure-model-tool 2.0.0；11.3 总表中的 `chat.observations` 三键与 `tools.observations.include-content` 共四键均为 boolean、默认全 `false`——内容默认**不进**遥测管道。四个键里 `include-error-logging` 是"排障收益最高、敏感面最小"的一键：错误时附带日志内容，不携带 Prompt/补全正文。

（语义约定原文：[OpenTelemetry gen_ai 语义约定](https://opentelemetry.io/docs/specs/semconv/gen-ai/)）

### 11.5.1 gen_ai 语义约定上游对照：spec 与 Spring AI 2.0 实现的差距

§11.5 说"枚举落出的标签 key 就是 gen_ai 词汇"——那是**同词汇**，不是**同实现**。gen_ai 语义约定有自己的规范主体和演进节奏，把观测接进 OTel Collector / 跨服务统一后端之前，必须知道两边差在哪。先立治理现状（2026-10 口径；**全节免责：该约定整体处于 Development 状态、未 stable**，spec 侧一切结论以 [spec 仓库](https://github.com/open-telemetry/semantic-conventions-genai) 当前版本为准）：

- **spec 已迁独立仓库**：GenAI 语义约定从 OpenTelemetry 主 semconv 仓库迁出到 [open-telemetry/semantic-conventions-genai](https://github.com/open-telemetry/semantic-conventions-genai)（旧文档地址 opentelemetry.io/docs/specs/semconv/gen-ai/ 已改为迁出指路页）；agent span、MCP 遥测（Model Context Protocol）、评测结果（evaluation results）等新约定都直接落在这个仓库。
- **稳定度分层**：chat / embeddings 这类**模型调用**约定最成熟；**agent / tool 形态的 span（`invoke_agent` 等 `gen_ai.agent.*`）仍在快速演进**，是最可能 breaking 的部分。
- **"未 stable"对工程意味着什么**：整体 Development 的口径 OTel 官方博客 2026-05 已明确（[博客索引](https://opentelemetry.io/blog/)；spec 各文档页的状态横幅当前同样标 Development）——接生产管道先**锁定 spec 版本**，升级 semconv 版本时把本小节对照表当 checklist 重核一遍，重点盯 agent/tool 行。

**三栏对照**（spec 侧以上面仓库文档为准；Spring AI 侧只引用 §11.5 已实证的三套 KeyNames，不重复实证）：

| gen_ai 语义约定（spec 仓库） | Spring AI 2.0 实现（§11.5 实证） | 差异 / 缺失 |
|---|---|---|
| `gen_ai.system`、`gen_ai.operation.name`、`gen_ai.request.model`、`gen_ai.usage.input_tokens/output_tokens`、`gen_ai.response.finish_reasons` 等 span 属性 | `AI_PROVIDER`、`AI_OPERATION_TYPE`、`REQUEST_MODEL`、`USAGE_INPUT_TOKENS/OUTPUT_TOKENS`、`FINISH_REASONS` 落出的标签 | **词位对齐**——同词汇同语义，主路径免改造互通 |
| `gen_ai.conversation.id`（**MAY / opt-in**：须显式开启，不默认携带） | ChatClient 层 `CHAT_CLIENT_CONVERSATION_ID`（高基数） | **半对齐**——Spring AI 观测点能带会话 id，但 spec 侧此属性是 opt-in：接 Collector 时需自定义 processor 把会话 id 显式注入为该属性，框架无内置开关 |
| Agent 形态：`invoke_agent` 等 `gen_ai.agent.*` span / 属性 | 无对应——编排层走自研 Observation（ChatClient / ChatModel 观测，`spring.ai.*` 词汇） | **未对齐**——Spring AI 2.0 不产 `invoke_agent` 形态的 span；要出 spec 形态的 agent span，按 §11.7 的业务观测姿势自建并挂 gen_ai 词位 |
| 工具执行 + **MCP 遥测约定**（已入 spec 仓库） | `TOOL_DEFINITION_NAME`、`TOOL_CALL_ARGUMENTS/RESULT` 等工具标签 | **部分对齐**——工具名 / 参数 / 结果语义同位；但 `gen_ai.tool.*` 与 MCP 遥测的具体词位属演进层，Spring AI 未承诺跟随 |
| 评测结果（evaluation results）约定（已入 spec 仓库） | 无——评估信号不在框架观测点内 | **缺失**——须按 §11.7 自建业务观测补位 |
| 指标 `gen_ai.client.token.usage`：**Histogram**，单位 `{token}`，`gen_ai.token.type=input\|output` 必带 | Token 以高基数属性进 trace；框架经 `ChatModelMeterObservationHandler`（`ModelUsageMetricsGenerator`）**自动注册同名 Counter**——13/07 §7.3 自建的 `agent.token.cost` 是另一名字，刻意让出了框架名 | **同名字不同仪器**——见下方警示 |

读法示范：六行不是六种问题，是四档——第一行是"**免费**"（词位对齐，Handler 按枚举写就通）；第二行"**半对齐**"（数据两边都有，差一个显式注入动作）；第三、四、五行是"**要动手**"（自建观测补位，spec 侧还在演进，别追太紧）；第六行是"**要警惕**"（不是缺功能，是同名不同仪器——接管道时最容易踩的一档，单独展开如下）。

> **⚠️ 同名字，不同仪器：`gen_ai.client.token.usage`**。spec 里它是 **Histogram**（直方图：带分布桶、可算 P95/分布，且必须按 `gen_ai.token.type=input|output` 拆序列）；框架在 ChatModel/Embedding 层**自动注册**的却是同名 **Micrometer Counter**（`ModelUsageMetricsGenerator` 用 `Counter.builder` 注册，标签值还多了 spec 没有的 `total`）。[教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断 §7.3] 自建的 `agent.token.cost` 是**另一个名字**——它刻意让出了框架名，两者不冲突。真正的冲突在框架名与 spec 名之间：Counter 推上去是 **sum**，不带分布——下游按 spec 语义消费（P95 面板、分布看板）会对不上：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    NAME["同一个指标名<br/>gen_ai.client.token.usage"]
    NAME -->|"spec 语义：Histogram<br/>gen_ai.token.type = input/output 拆序列"| HIST["DistributionSummary / OTel Histogram<br/>带分布桶，可算 P95"]
    NAME -->|"框架内置形态：Micrometer Counter<br/>总量累加，多一个 total 标签值"| SUM["OTel sum<br/>无分布"]
    HIST --> OK["后端按 spec 语义消费：P95 面板 / 分布看板直接可用"]
    SUM --> FIX["下游按 spec 消费对不上：换仪器或管道层改自有前缀"]
```

两种仪器怎么选，按需求定：

| 你的需求 | 仪器选择 | `gen_ai.client.token.usage` 名字的归属 |
|---|---|---|
| 只要总量台账（成本归因、账单核对） | 用框架内置 Counter（零代码，现成） | 框架名照用——台账消费 sum 语义无碍 |
| 要 P95 / 分布看板（跨服务聚合） | **自建** `DistributionSummary`（自建指标挂自有前缀） | spec 原名已被框架 Counter 占着——自建分布指标别复用此名，或管道层把框架名改名让位 |
| 两种都要 | 框架 Counter + 自建 DistributionSummary 并存 | 各归各名：sum 台账留框架名，分布看板挂自有前缀 |

**边界**：本小节是上游对照，不改变本篇任何实证结论——三套 KeyNames 的落标签行为以 §11.5 为准；§11.5 末尾"自定义扩展属性一律用自有前缀、禁止占用 gen_ai 标准词位"的纪律在 spec 侧同样成立（扩展词位不得冒用 gen_ai 前缀）；spec 侧 Development 状态意味着上表任何一行都可能随版本漂移，接生产管道前按 spec 仓库当前版本再核对一遍。

## 11.6 整合基准工程全集（demo01 风格，每个文件零省略）

把整合面落成**可运行的完整工程**——五个观测点各配一个最朴素 Handler（console 打印各自 Context 里"能拿到什么"），全部按 demo01 风格组织。工程结构：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    subgraph 工程["src/main/java/demo/demo01"]
        APP["ApplicationDemo01"]
        CFG["config/<br/>ObservationContextHandler · ChatConfig<br/>SimpleVectorStoreConfig · KnowledgeBaseInitializer"]
        TOOL["tool/TimeTool"]
        CTL["controller/ChatController"]
        OBS["config/ObservationContextHandler<br/>ChatClient · ChatModel · ToolCalling<br/>Embedding · VectorStore 五个 @Bean"]
    end
    RES["resources/application-demo01.yaml"]
```

### 11.6.1 pom 依赖（observation profile，与 demo01 一致）

```xml
<!-- demo01 的 pom.xml 没有 profile 机制：spring-boot-starter-actuator 已是 <dependencies> 下的直接依赖，本关零 pom 改动 -->
```

运行：`mvn spring-boot:run -Dspring-boot.run.profiles=demo01`

### 11.6.2 application-demo01.yaml（最简底座 + 按需注释的内容开关，逐键对应 11.3 总表）

```yaml
# src/main/resources/application-demo01.yaml（完整文件；application.yaml 只保留 .env import 与 profiles.active: demo01 两行）
server:
  port: 8081
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${MODEL_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-v4-flash
        timeout: 600s
      embedding:
        model: text-embedding-v3     # 2.0 起配置键扁平化——旧的 embedding.options.model 层级已弃用（embedding 观测点需要，按实际可用的 embedding 端填写）
    # ↓↓↓ 内容暴露开关：默认全注释（本地观测不需要，见下方实证说明）。
    #    注意出口分层：chat 两层开关的正文走框架日志（不进 span 属性）；tools/vectorstore 开关的正文走 span 属性。
    #    按场景解开对应行，生产开前先脱敏（04 关）
    # chat:
    #   observations:
    #     log-prompt: true             # 需要：框架日志打完整 prompt（内容 Handler logger.info，不进 span）
    #     log-completion: true         # 需要：框架日志打回复正文（同上）
    #     include-error-logging: true  # 需要：排障期让错误信息进观测管道
    # chat.client:
    #   observations:
    #     log-prompt: true             # 需要：ChatClient 层框架日志打请求侧内容（注意与 chat 层互相独立）
    #     log-completion: true         # 需要：ChatClient 层框架日志打响应侧内容
    # tools:
    #   observations:
    #     include-content: true        # 需要：工具参数+结果上后端 span（本地 Handler 不需要，Context 对象里本就有）
    # vectorstore:
    #   observations:
    #     log-query-response: true     # 需要：RAG 排障（09 关框架注册的检索命中文档 Handler 依赖此开关）
management:
  endpoints:
    web:
      exposure:
        include: health,metrics
```

> **这些开关和 11.6.6 的 `ObservationContextHandler` 是什么关系？——常见误解是"不开开关 Handler 就读不到内容"，实证（字节码）恰恰相反**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["框架执行路径<br/>（无条件）"] -->|"参数/结果/响应写进<br/>Context 对象"| B["Observation.Context<br/>内存对象"]
    B -->|"自定义 Handler 直接读字段<br/>（不需要任何开关）"| C["ObservationContextHandler<br/>（11.6.6）"]
    B -->|"开关条件注册的 Filter/Handler<br/>把内容追加为高基数 KeyValues"| D["span 属性导出<br/>Jaeger/OTel/框架日志"]
```

> 三层实证结论（`DefaultToolCallingManager` / `ToolCallingAutoConfiguration` / `ChatObservationAutoConfiguration` 字节码核对）：
>
> 1. **内容进 Context 对象是无条件的**：`DefaultToolCallingManager` 无分支地 `toolCallArguments(...)` + `setToolCallResult(...)`——所以自研 Handler **不开任何开关**也能 `getToolCallArguments()/getToolCallResult()` 打出参数与结果；
> 2. **开关真正门控的是"内容出口"**：`include-content`/`log-completion` 等按 `@ConditionalOnProperty` 条件注册 `ToolCallingContentObservationFilter`、`ChatModelCompletionObservationHandler` 等框架组件，作用是把 Context 里的内容**追加为高基数 KeyValues**（即 span 属性）导出到观测后端，或用框架自带日志打正文（开启时会警告 sensitive information 风险）；
> 3. **结论**：只在本地看 → 开关全关 + 自研 Handler 就够；要把正文带上后端（Zipkin/OTel span 属性）→ 才需要开对应开关，且生产开前先做 04 关的脱敏。

### 11.6.3 主类与观测配置

```java
// src/main/java/demo/demo01/ApplicationDemo01.java（完整文件）
package demo.demo01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication
public class ApplicationDemo01 {

    static void main(String[] args) {
        Hooks.enableAutomaticContextPropagation();   // 06 关：Reactor Context ↔ ThreadLocal 桥接
        SpringApplication.run(ApplicationDemo01.class, args);
    }
}
```

观测消费统一为 00 关落地的 `ObservationContextHandler`（`@Configuration @Slf4j`，四类 Context 各一个 `@Bean`，完整代码见 [教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台] §0.2.2），本篇不再重复。调试期若需"整段 toString"的粗粒度对照输出，可临时注册 Micrometer 自带的 `ObservationTextPublisher` Bean，验证完即移除——工程正式代码不采用它。

### 11.6.4 RAG 底座（供 Embedding/VectorStore 两个观测点有事件可发）

```java
// src/main/java/demo/demo01/config/SimpleVectorStoreConfig.java（完整文件，零安装路线）
package demo.demo01.config;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SimpleVectorStoreConfig {

    @Bean
    public VectorStore vectorStore(EmbeddingModel embeddingModel) {
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
```

```java
// src/main/java/demo/demo01/config/KnowledgeBaseInitializer.java（完整文件）
package demo.demo01.config;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/** 启动时灌入"设备手册"，让 Embedding/VectorStore 观测点有真实事件 */
@Component
public class KnowledgeBaseInitializer implements ApplicationRunner {

    private final VectorStore vectorStore;

    public KnowledgeBaseInitializer(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @Override
    public void run(ApplicationArguments args) {
        vectorStore.add(List.of(
                new Document("CNC-001 主轴温度超过75度需停机检查冷却系统，常见原因是冷却液不足或散热器堵塞。"),
                new Document("AGV-07 振动超过4说明导轮磨损，建议更换导轮并校准轨道。")));
    }
}
```

### 11.6.5 工具与 ChatClient（v4 终版）

```java
// src/main/java/demo/demo01/tool/TimeTool.java（完整文件，v2 终版）
package demo.demo01.tool;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class TimeTool {

    @Autowired
    private ObservationRegistry registry;   // 01 关确立：经 @Bean 注册后字段注入生效

    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    @Tool(description = "获取当前班次（morning/afternoon/night），用于巡检排班和交接记录")
    public String getCurrentShift() {
        Observation obs = Observation.start("shift.resolve", Observation.Context::new, registry);
        try (Observation.Scope scope = obs.openScope()) {
            int hour = LocalDateTime.now().getHour();
            String shift = hour < 8 ? "morning" : hour < 16 ? "afternoon" : "night";
            return "{\"shift\":\"" + shift + "\",\"hour\":" + hour + "}";
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }
    }
}
```

```java
// src/main/java/demo/demo01/config/ChatConfig.java（完整文件，v4 终版）
package demo.demo01.config;

import demo.demo01.tool.TimeTool;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    private static final String SYSTEM_PROMPT = """
            你是工厂现场巡检与交接助手。规则：
            1. 结论需要时间戳时必须先调用 getCurrentTime 工具，禁止自己编造时间。
            2. 涉及班次/排班时调用 getCurrentShift 工具获取，不要凭时段猜测。
            3. 设备相关建议优先参考知识库检索到的手册内容，检索不到就明说。
            """;

    @Bean
    public TimeTool timeTool() {
        return new TimeTool();   // 01 关确立：@Bean 才能让 TimeTool 的 @Autowired registry 生效
    }

    // 09 关的 SimpleVectorStore（或 pgvector 自动装配）——RAG 教学规划依赖
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, TimeTool timeTool, VectorStore vectorStore) {
        return builder
                .defaultTools(timeTool)
                .defaultSystem(SYSTEM_PROMPT)
                .defaultAdvisors(QuestionAnswerAdvisor.builder(vectorStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(3)
                                .similarityThreshold(0.5)
                                .build())
                        .build())
                .build();
    }
}
```

```java
// src/main/java/demo/demo01/controller/ChatController.java（完整文件，v6 终版）
package demo.demo01.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo01")
public class ChatController {

    @Autowired
    private ChatClient client;

    @GetMapping("/chat")
    public String chat(String prompt) {
        return client.prompt().user(prompt).call().content();
    }

    @GetMapping(value = "/chat/stream", produces = "text/event-stream")
    public Flux<ServerSentEvent<String>> chatStream(String prompt) {
        return client.prompt()
                .user(prompt)
                .stream()
                .content()
                .map(token -> ServerSentEvent.<String>builder(token).event("delta").build())
                .concatWith(Flux.just(ServerSentEvent.<String>builder("[完成]").event("done").build()));
    }
}
```

### 11.6.6 五个观测点 Handler 全集（每个完整文件，全部实证 getter）

```java
// src/main/java/demo/demo01/config/ObservationContextHandler.java（完整文件：demo01 习惯——观测 Handler 统一收在这一个 @Configuration @Slf4j 类里，每类 Context 一个 @Bean）
package demo.demo01.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ObjectUtils;

/**
 * 五个观测点各一个 @Bean（每个 Bean 只认领自己的 Context：泛型写具体类型 + supportsContext instanceof）
 * demo01 习惯：@Slf4j + log.info 中文文案，取模型响应前 ObjectUtils.isEmpty 链式判空，禁止 System.out.println
 */
@Configuration
@Slf4j
public class ObservationContextHandler {

    /** 观测点1：ChatClient 层——编排全程（Advisor+工具+多轮推理的外壳） */
    @Bean
    public ObservationHandler<ChatClientObservationContext> chatClientObservationContextObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatClientObservationContext;
            }

            @Override
            public void onStop(ChatClientObservationContext context) {
                log.info("观测点1 ChatClient：request：{}，stream：{}，error：{}",
                        context.getRequest(), context.isStream(), context.getError());
            }
        };
    }

    /** 观测点2：ChatModel 层——单次推理的参数、回复与 Token（成本治理数据源） */
    @Bean
    public ObservationHandler<ChatModelObservationContext> chatModelTokenObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatModelObservationContext;
            }

            @Override
            public void onStop(ChatModelObservationContext context) {
                if (ObjectUtils.isEmpty(context.getResponse()) || ObjectUtils.isEmpty(context.getResponse().getMetadata())) {
                    return;
                }
                Usage usage = context.getResponse().getMetadata().getUsage();
                String contents = context.getRequest().getContents();
                log.info("观测点2 ChatModel：streaming：{}，prompt 内容：{}，inputTokens：{}，outputTokens：{}，totalTokens：{}",
                        context.isStreaming(),
                        contents.substring(0, Math.min(60, contents.length())),
                        usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens());
            }
        };
    }

    /** 观测点3：ToolCalling 层——工具名/类型/参数/结果/调用号（Agent 行为审计核心） */
    @Bean
    public ObservationHandler<ToolCallingObservationContext> toolCallingTraceObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                log.info("观测点3 ToolCalling：tool：{}，type：{}，callId：{}，args：{}，result：{}",
                        context.getToolDefinition().name(), context.getToolType(), context.getToolCallId(),
                        context.getToolCallArguments(), context.getToolCallResult());
            }
        };
    }

    /** 观测点4：Embedding 层——向量化输入数与返回向量数（RAG 延迟大头常在这里） */
    @Bean
    public ObservationHandler<EmbeddingModelObservationContext> embeddingTraceObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof EmbeddingModelObservationContext;
            }

            @Override
            public void onStop(EmbeddingModelObservationContext context) {
                int inCount = context.getRequest() != null ? context.getRequest().getInstructions().size() : -1;
                int outCount = context.getResponse() != null ? context.getResponse().getResults().size() : -1;
                log.info("观测点4 Embedding：输入文本数：{}，返回向量数：{}，error：{}", inCount, outCount, context.getError());
            }
        };
    }

    /** 观测点5：VectorStore 层——检索质量（operation/topK/命中数），RAG 排障第一现场 */
    @Bean
    public ObservationHandler<VectorStoreObservationContext> vectorStoreObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof VectorStoreObservationContext;
            }

            @Override
            public void onStop(VectorStoreObservationContext context) {
                log.info("观测点5 VectorStore：operation：{}，db：{}，topK：{}，命中数：{}，相似度度量：{}",
                        context.getOperationName(), context.getDatabaseSystem(),
                        context.getQueryRequest() != null ? context.getQueryRequest().getTopK() : "?",
                        context.getQueryResponse() != null ? context.getQueryResponse().size() : 0,
                        context.getSimilarityMetric());
            }
        };
    }
}
```

> ImageModel 观测点（第 6 个）同构：`ImageModelObservationContext` + `supportsContext` 认领即可，需要图像模型依赖（`spring-ai-starter-model-openai` 的 image 部分）才会发事件——结构完全一致，留作你按本篇范式自证的自测题（javap `o.s.ai.image.observation.ImageModelObservationContext` 后照抄 Embedding 版）。

**架构师读法**：`ChatClient.Builder` 是 Boot 自动装配的——它内部已注入 `ObservationRegistry`，所以**你从不用手动把 Registry 塞给 ChatClient**；观测生效与否的唯一开关是 classpath（Actuator 在不在）。五个 Handler 全部 `@Bean` 即挂载——这就是"约定优于配置"在观测层的完整形态。

## 11.7 每层自定义入口汇总（决策速查）

| 层 | 自定义入口 | 典型场景（本系列实证过的） |
|---|---|---|
| ChatClient 观测 | `ChatClientObservationConvention` Bean | 加会话/租户标签（多租户归因） |
| ChatModel 观测 | `ChatModelObservationConvention` Bean | 04 关 shift 班次标签；对齐 gen_ai 语义约定 |
| ToolCalling 观测 | `ToolCallingObservationConvention` Bean | 工具名规范化、工具分级标签 |
| VectorStore 观测 | `VectorStoreObservationConvention` Bean | 检索库/集合名标签 |
| 任意层 Handler | `ObservationHandler<T>` + `supportsContext` | 03 关事件流、07 关 token/耗时、11 关审计 |
| 内容收尾 | `ObservationFilter` | 04 关审计标记/脱敏位 |
| 观测降噪 | `ObservationPredicate` | 07 关 security 噪声掐除 |
| 指标兜底 | `MeterFilter` | 07 关基数熔断 |

**选型口诀**：改标签找 Convention、拿数据找 Handler、改内容找 Filter、砍流量找 Predicate、保指标找 MeterFilter——五个动词对应五类组件，永不再混。

## 11.8 Postman 验证（整合面自查清单）

| # | 用例 | 操作 | 验收现象 |
|---|---|---|---|
| 1 | 全观测点生效 | 按 11.6 建好整个工程，`GET /demo01/chat?prompt=现在几点？当前什么班次？` | console 同时打出 `[观测点1 ChatClient]`、`[观测点2 ChatModel]`（含 Token）、`[观测点3 ToolCalling]`（getCurrentTime+getCurrentShift 两条），TextPublisher 的整段输出混排对照 |
| 1b | RAG 观测点 | `GET /demo01/chat?prompt=CNC-001主轴温度高该怎么处理` | 追加出现 `[观测点4 Embedding]`（query 向量化）与 `[观测点5 VectorStore]`（QUERY + 命中数）——五个观测点在一条请求里全部点亮 |
| 2 | 两层内容键独立 | 把 `chat.client.observations.log-prompt` 关掉、`chat.observations.log-prompt` 留着 | ChatClient 层 span 无 prompt 内容、ChatModel 层仍有——验证 11.3 细节 1 |
| 3 | 工具内容开关 | `tools.observations.include-content` 改 false | tool span 里无 `spring.ai.tool.call.arguments/result` |
| 4 | Token 四件套 | 打开 log-completion 后查 ChatModel span 高基数标签 | 出现 `gen_ai.usage.input_tokens/output_tokens/total_tokens`（缓存标签视模型支持） |
| 5 | 替换点验证 | 容器放 04 关 `ShiftChatModelConvention`（@Primary） | ChatModel span 多出 `shift` 标签，默认标签不丢 |

## 11.9 本篇沉淀

- 三层结构（埋点/装配/消费）+ 七观测点 + 九配置键 + 六装配类 = Spring AI 2.0 观测整合面的完整清单；
- `chat.client` 与 `chat` 是两层观测、两套内容键；内容键默认全关是合规设计；
- `ChatClient.Builder` 自带 Registry——观测开关在 classpath，不在代码；
- TracerPresent/NotPresent 双分支解释了 tracing bridge 的"零配置生效"；
- Token 四件套（含缓存读/写）是成本治理的框架原生数据源；
- 标签 key 与 OTel gen_ai 语义约定同词汇——按枚举对齐即与生态互通，自定义扩展用自有前缀；内容键默认全关，`include-error-logging` 是排障收益最高、敏感面最小的一键。

**下一关**：带着这张完整地图，进入总装配。→ [教程 13-Observation可观测/12-综合实战：工业巡检Agent可观测闭环]

## 11.10 企业级应用场景


> **本节做什么**：§11.1-11.9 给的是一张**完整的结合面地图**——三层结构（埋点/装配/消费）、七大观测点清单、九个配置键、六个 AutoConfiguration、三套标签字典与 gen_ai 语义约定、整合基准工程。这些是**机制**；本节把它们装进行业现场：托管 Agent 平台的租户接入验收、AI 中台的多供应商计量验收、医疗平台的内容出域合规验收、多租户标签验收、业务观测补位验收、政务门禁的六查合卷——六个场景同一件核心事：**拿着这张全图做验收与治理**。地图上每个格子（观测点名/配置键/标签词位/替换点）都变成验收单上的一行，机器逐条判卷。分工说清楚：与 §11.11 的分工——那边回答"该不该用/什么用法不成立"的选型判断题，本节回答"决定要做之后，各行业怎么验收落地"的行业现场题；与 00-10 关场景节的分工——00 关是接入**看见**、01 关是读懂**输出**、02 关是组件**治理**、03 关是事件**收集**、04 关是标签**脱敏**、05 关是观测**出门**、06 关是链路**贯穿**、07 关是指标**治理**、08 关是流式**观测**、09 关是检索**质量**、10 关是观测**怎么测**，本关是**总验收**——单点关都验过自己的零件，这一关把整张结合面一次点清。六个场景的行业+落点组合与前十个场景节零重复。
>
> **零真实 LLM + 结合面验收台口径（本篇特有）**：六个场景共用同一个"结合面验收台" demo 工程——一发探针（一轮工具 + 一轮带用量终答 + 一次知识库检索）穿过全部观测点，六个端点各自出一张"验收账本 JSON"。聊天行为由剧本化桩模型扮演、向量行为由确定性嵌入桩扮演（桩的观测包裹与 OpenAiChatModel/OpenAiEmbeddingModel 2.0.0 sources 逐行同构——埋点层形态本身就是被验对象之一），零真实 LLM 调用、零编造模型回复。确定性三道保险：响应体一律 `LinkedHashMap` 固定 JSON 键序；键值快照按键名排序装 Map（`Observation.Context` 的键值表是 `ConcurrentHashMap`，键序随哈希漂移，02 关坑②）；判据全是名字/计数/键值/布尔——没有随机值。**本节四次冷启动 + 同进程重复 curl 输出逐字节一致**，下文输出块即实跑原文。

### 11.10.1 场景速查总表（按行业）


| 行业/业务线 | 现场：结合面验收/治理要做什么 | 卡点：为什么"没这一步"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 云服务托管 Agent 平台·租户接入验收 | 租户 Agent 首次接入，验收标准="七个观测点一个不缺、观测名一个不歪" | 接入方自报"观测都接了"，出事后黑匣子空一半，验收无凭据 | 七点清单账本（§11.2，场景一） |
| 银行 AI 中台·多供应商计量接入验收 | 接入第二家模型供应商前，验收 gen_ai 词位对齐与计量仪器型别 | 两家供应商各说各话，统一看板聚不起来，计费对不上 | 词位对齐账本 + meter 判型（§11.5/§11.5.1，场景二） |
| 医疗 AI 平台·内容出域合规验收 | 合规审计要机器凭据：默认状态下 prompt/工具参数/结果一个字都没出请求边界 | "我们没开内容开关"是口头保证，审计不认，处罚按泄露论 | 九键默认态账本 + 直读对照（§11.3/§11.6.2，场景三） |
| 连锁便利店·补货助手多租户标签验收 | 总部给各门店 Agent 加门店标签，验收"新标签进了、默认标签没丢" | 换 Convention 把默认 gen_ai 标签顶掉，跨门店聚合一夜失明 | 替换点验收单（§11.4/§11.7，场景四） |
| 电梯维保平台·派单业务审计补位 | 框架观测点不含"工单锁定耗时"，业务方要自己的审计行 | 硬等框架加埋点没有工期，自己埋又怕跟框架观测打架 | 业务观测同树验收（§11.2 表读法/§11.5 前缀纪律，场景五） |
| 政务一网通办·Agent 上线门禁 | 上线评审要一张"六查合卷"的观测体检单，全绿才放行 | 各查各的散项凑不成门禁单，带病上线事后翻账 | 六查合卷门禁（§11.8，场景六） |
| 电信运营商·AI 能力开放平台纳管 | 平台纳管第三方 Agent，纳管清单 = 观测点清单 | 纳管后答不出"这个 Agent 观测面齐不齐"，纳管变备案 | §11.2 表当纳管清单（场景一同款账本） |
| 证券·投研问答平台成本归因验收 | USAGE 四件套（input/output/total + 缓存读写）是归因数据源 | 归因口径各写各的，对账时 token 数对不上 | `gen_ai.usage.*` 词位账（场景二同款） |
| 航空公司·客舱离线网关观测验收 | 客舱网关无 Tracer（TracerNotPresent 分支），验收"没 Tracer 观测也不瞎" | "引依赖才生效"的误传让离线网关被误判观测失明 | 双分支装配验收（§11.4） |
| 高校科研计算平台·GPU 共享计量 | 校内多课题组共享 LLM 网关，计量要"Counter 台账 + 分布看板"两套 | 拿 sum 序列算 P95，面板永远是平线 | 同名不同仪器判型（§11.5.1，场景二 meter 侧） |
| 跨国零售·多区域网关命名对齐 | 各区域网关观测名不一致，统一后端按观测名聚合 | 区域各自命名，全局看板聚合全是碎片 | 观测名/gen_ai 词位对齐（§11.5，场景二同款） |
| 制造集团·设备手册 RAG 观测审计 | RAG 上线审计：VectorStore/Embedding 观测点在不在、查询原文出没出域 | 检索质量出问题才发现观测点根本没接 | 七点清单 + 内容合规账（场景一/三合用） |
| 短视频平台·审核 Agent 改版观测回归 | 审核 Agent 改版后验收观测面"没被改坏"（形状回归） | 业务回归全绿、观测悄悄变形，审核漏判无据可查 | 场景一账本当回归单（六查口径） |
| 智能手表健康助手·端云协同观测 | 端侧无 actuator，云侧验收"埋点层只依赖 Registry 一个接口"的架构承诺 | 端云观测两套口径，聚合靠人肉 | 三层结构验收（§11.1，场景一同款） |
| 全行业·观测面投产验收清单 | "观测接没接好"要有可执行验收单，不能停在"应该都接了" | 没验收过的观测面在第一次事故时才暴露盲区 | §11.2-11.8 全图六查（场景一到六合订） |

速查表的读法：**卡点列**是"没做结合面验收"时的行业事故形态，**落点列**全部锚定本篇已讲过的机制（七点清单、九键默认态、词位字典、meter 判型、替换点规则、业务观测姿势）——没有一个落点需要本篇之外的新 API。这张表本身就是 §11.2 的行业投影：任何一行的验收动作，都能沿着"找观测点 → 找配置键 → 找标签词位"三步走到 §11.2-11.5 的对应格子。

### 11.10.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：一个"结合面验收台" Boot 应用，一发探针点亮全部观测点，六个端点各自出一张验收账本——一次冷启、按场景次序 curl 全跑完。全部场景**零真实 LLM 调用**：聊天由剧本化桩扮演、向量由确定性嵌入桩扮演，桩的观测包裹与真模型 sources 逐行同构。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test171`、启动类 `ApplicationTest171`、路由前缀 `/test171/**`、profile 名与配置文件名 `application-test171.yaml` 逐字一致；工程号本身可以换（本篇 = **test171**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 54880 (http)` 后，执行 `export PORT=54880`，下文 curl 统一用 `http://localhost:$PORT/...`（54880 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test171/
├── pom.xml                                            # 全文给出:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat + vector-store 两坐标 + §11.4 表的六个 AutoConfiguration 全量
└── src/main/
    ├── java/test/test171/
    │   ├── ApplicationTest171.java                    # 启动类:main 开 Hooks 自动传播 + setAdditionalProfiles(骨架节给出全文)
    │   ├── config/
    │   │   ├── AcceptanceStackConfig.java             # 公共件:桩模型(Convention 换装)/嵌入桩/设备手册库/ChatClient/工具 Bean(装配层 §11.4 的演练场)
    │   │   └── TenantChatModelConvention.java         # 公共件:租户标签 Convention Bean(场景四认领,装配时被 ifAvailable 换上)
    │   ├── obs/
    │   │   ├── SurfaceLedger.java                     # 公共件:七点分类账本(收集器 Handler,六张验收账本的数据源)
    │   │   └── BizObservationContext.java             # 公共件:业务观测数据袋(场景五认领,Handler 判型认领的前提)
    │   ├── stub/
    │   │   ├── FakeChatModel.java                     # 公共件:剧本化桩模型(观测包裹与 OpenAiChatModel sources 同构)
    │   │   └── DeterministicEmbeddingModel.java       # 公共件:确定性嵌入桩(观测包裹与 OpenAiEmbeddingModel sources 同构)
    │   ├── tool/
    │   │   └── DispatchTool.java                      # 公共件:派单工具(@Tool + 内置 biz 业务观测,场景五认领)
    │   ├── service/
    │   │   ├── ProbeRunner.java                       # 公共件:验收台统一探针(一发请求点亮全部观测点)
    │   │   └── AcceptanceChecks.java                  # 公共件:六道验收判卷器(每道把探针账面判成结论)
    │   └── controller/
    │       ├── SurfaceGateController.java             # 场景一:观测面验收单(七点清单的机器版)
    │       ├── VocabGateController.java               # 场景二:词位对齐账本(gen_ai 词位 + meter 判型)
    │       ├── ContentGateController.java             # 场景三:内容合规面账本(九键默认态 + 直读对照)
    │       ├── SwapGateController.java                # 场景四:替换点验收单(换装生效 + 默认标签不丢)
    │       ├── BizObsController.java                  # 场景五:业务观测补位验收(同树 + 前缀纪律)
    │       └── FinalGateController.java               # 场景六:六查合卷门禁(全绿才 PASS)
    └── resources/
        └── application-test171.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；**§11.4 表的六个 AutoConfiguration 全量入库**是本工程的特点：不加它们，埋点层照常发事件，但内置 Handler/内容开关全缺席——验收台要验的正是"装配层全就位后每个开关的默认表现"；vector-store 与 vector-store-advisor 两个 jar 是检索观测点的能力来源，观测点跟着能力 jar 走）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test171</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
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

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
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
        <!-- WebFlux 栈:六个验收端点全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry(埋点层才有真总线可发)
             与 MeterRegistry(token 指标的 Counter 本体在它身上),这是 §11.1 装配层的地基 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 工具循环,桩模型所在 ChatModel SPI -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
        <!-- 向量库本体:SimpleVectorStore 与 db.vector.client.operation 观测都在这一个 jar 里 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-vector-store</artifactId>
        </dependency>
        <!-- RAG Advisor:QuestionAnswerAdvisor 挂 defaultAdvisors 用,检索观测点的触发器 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-vector-store-advisor</artifactId>
        </dependency>
        <!-- ↓↓↓ §11.4 表的六个 AutoConfiguration 全量入库:观测的"装配层"一个不缺。
             不加它们:埋点层照常发事件,但内置 Handler/内容开关全缺席——验收台要验的就是"装配层全就位后每个开关的默认表现" -->
        <!-- ① ChatClient 层装配:Builder Bean + chat.client 层内容 handler(默认关) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-chat-client</artifactId>
        </dependency>
        <!-- ② ChatModel 层装配:ChatModelMeterObservationHandler(token 指标的注册方,场景二要验它) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-chat-observation</artifactId>
        </dependency>
        <!-- ③ 工具层装配:include-content 开关门控的工具内容 Filter(默认关,场景三验它的默认态) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-tool</artifactId>
        </dependency>
        <!-- ④ Embedding 层装配:embedding 指标 handler(响应无 usage 时判空跳过) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-embedding-observation</artifactId>
        </dependency>
        <!-- ⑤ ImageModel 层装配:log-prompt 开关门控的图像内容 handler(默认关;本工程无图像模型,纯装配层占位) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-model-image-observation</artifactId>
        </dependency>
        <!-- ⑥ 向量库层装配:log-query-response 开关门控的命中正文 handler(默认关,09 关实证它开着会打正文进日志) -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-autoconfigure-vector-store-observation</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（`src/main/resources/application-test171.yaml`）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 的模型/嵌入/图像全部由桩替身扮演,yaml 刻意排除真实供应商自动配置——
      # "零真实 LLM 调用"是结构保证,不靠自觉;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
  ai:
    # §11.3 九个内容开关全部保持默认 false(一个都不写)——场景三验收的就是这个"默认全关"的合规面:
    # 内容(prompt/参数/结果)不进任何导出管道,自定义 Handler 直读 Context 不受影响(§11.6.2 三层实证)
management:
  endpoints:
    web:
      exposure:
        include: health,metrics   # 验收台不出 content:观测账本全走自定义端点,这里只留常规出口
```

启动类全文（`src/main/java/test/test171/ApplicationTest171.java`）：

```java
// test/test171/ApplicationTest171.java —— 验收台启动类:main 只做三件事,开传播开关、挂 profile、启动
package test.test171;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test171 全部子包:config/obs/stub/tool/service/controller 全被收进来
public class ApplicationTest171 {

    // Hooks 开关放第一行:只影响"开启之后"创建的订阅,赶在任何请求进来之前
    public static void main(String[] args) {
        // Reactor Context ↔ ThreadLocal 自动桥接:观测跨线程(boundedElastic)不掉号
        Hooks.enableAutomaticContextPropagation();
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        SpringApplication app = new SpringApplication(ApplicationTest171.class);
        app.setAdditionalProfiles("test171");
        app.run(args);
    }
}
```

**公共件一：剧本化桩模型**（`stub/FakeChatModel.java`）。只覆写 ChatModel 唯一抽象方法 `call(Prompt)`（javap 实证 spring-ai-model 2.0.0）与 `getOptions()`；观测包裹与 OpenAiChatModel 2.0.0 sources 逐行同构（显式 Convention 恒非空 + `setObservationConvention` 换装槽位 L1007 同款）——桩的埋点形态本身就是被验对象：

```java
// test/test171/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的。
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 与 OpenAiChatModel 2.0.0 的观测包裹逐行同构:ChatModelObservationContext 由它创建、setResponse 在
// stop 前回填、显式 Convention 恒非空——留了 setObservationConvention 换装槽位(L1007 同款),
// 装配方经 ObjectProvider.ifAvailable 调它,就是 §11.4 替换点表第一行的机器版。
package test.test171.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.ChatModelObservationConvention;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.util.Assert;
import tools.jackson.databind.json.JsonMapper;

public class FakeChatModel implements ChatModel {

    /** 剧本工具轮的参数信封:record 作线格式,经映射器序列化成 JSON(键名 = @Tool 方法参数名,铁律:不手拼) */
    public record DispatchArgs(String ticketId, String priority) {
    }

    /** 注入的 ObservationRegistry:桩发出的模型观测进这支总线(容器总线)——§11.1 埋点层只认这一个接口 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final JsonMapper mapper;

    /** 剧本队列:控制器按场景前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** 显式 Convention 槽位:默认 Default;装配方可换装(OpenAiChatModel 字段 L151 同款)——
     *  观测创建时第一参用字段值,第二参永远 Default(OpenAiChatModel L212-213 同款形态) */
    private ChatModelObservationConvention observationConvention = new DefaultChatModelObservationConvention();

    /** registry/mapper 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry, JsonMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** Convention 换装入口(setter):Assert.notNull 守卫与 OpenAiChatModel L1008 逐字同款——
     *  空 Convention 一旦进来,观测创建就会拿到 null 第一参,换装纪律先挡在门口 */
    public void setObservationConvention(ChatModelObservationConvention observationConvention) {
        Assert.notNull(observationConvention, "observationConvention cannot be null");
        this.observationConvention = observationConvention;
    }

    /** 设剧本:整份替换(先清再入队)——每个端点自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式;
     *  工具轮不带 usage(metadata 留空):token 指标对工具轮零贡献,计数只认带用量的那轮 */
    public ChatResponse toolCall(String toolName, Object argsRecord) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                "call_" + String.format("%04d", callSeq.incrementAndGet()), "FUNCTION", toolName,
                mapper.writeValueAsString(argsRecord));
        AssistantMessage decision = AssistantMessage.builder()
                .content("")                       // 工具轮 content 是空串:协议层的正常表现(00 关实测)
                .toolCalls(List.of(call))
                .build();
        return new ChatResponse(List.of(new Generation(decision)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:带桩定用量与完整响应侧元数据的文字答复——gen_ai.response.* 四个键的材料全在这:
     *  id→gen_ai.response.id、model→gen_ai.response.model、finishReason→gen_ai.response.finish_reasons、
     *  usage→gen_ai.usage.input/output/total_tokens(DefaultUsage 两参构造,total 按和补齐,javap 实证) */
    public ChatResponse textWithUsage(String content, int promptTokens, int completionTokens) {
        AssistantMessage message = new AssistantMessage(content);
        // Generation 双参构造(message, ChatGenerationMetadata):finishReason 是响应侧语义约定的材料
        Generation generation = new Generation(message,
                ChatGenerationMetadata.builder().finishReason("STOP").build());
        return new ChatResponse(List.of(generation), ChatResponseMetadata.builder()
                .id("resp-stub-001")                     // 响应 id:进 gen_ai.response.id 高基数键
                .model("stub-v4")                        // 响应模型名:进 gen_ai.response.model 低基数键
                .usage(new DefaultUsage(promptTokens, completionTokens))
                .build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel
     *  同构——首参用"可换装的字段 Convention"、次参用 Default 兜底,这就是替换点规则的桩侧落地 */
    @Override
    public ChatResponse call(Prompt prompt) {
        // 观测上下文三要素:prompt(请求侧)/provider(标签)/response(stop 前回填)——与真模型同构的面
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // gen_ai.system 的取值位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                .observation(this.observationConvention, new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = nextScripted();
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致——
                                                       // stop 时 Default Convention 从这里读 usage/finishReasons
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调
     *  才会被并进 ToolCallingChatOptions,工具循环顾问(ToolCallingAdvisor)才接管执行 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 弹剧本:队列为空时兜底一条文字答复——防御性出口,正常场景剧本永远先于请求就位 */
    private ChatResponse nextScripted() {
        ChatResponse next = script.poll();
        if (next != null) {
            return next;
        }
        return plain("（剧本已耗尽，桩兜底答复）");
    }

    /** 兜底剧本件:最小文字答复,不带 usage——与正式剧本件分开,避免兜底路径混进计量验收 */
    private ChatResponse plain(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))),
                ChatResponseMetadata.builder().build());
    }
}
```

**公共件二：确定性嵌入桩**（`stub/DeterministicEmbeddingModel.java`）。铁律 0 实证：EmbeddingModel 只有两个 abstract（`call(EmbeddingRequest)` 与 `embed(Document)`）；`call()` 里的观测包裹与 OpenAiEmbeddingModel 2.0.0 sources L236-249 逐行同构——§11.2 表"观测点跟着能力 jar 走"的桩侧形态：

```java
// test/test171/stub/DeterministicEmbeddingModel.java —— 确定性嵌入桩:替身替我们固定"向量行为"。
// 铁律 0 实证(spring-ai-model 2.0.0):EmbeddingModel 只有两个 abstract——call(EmbeddingRequest) 与
// embed(Document);embed(String)/embed(List)/dimensions() 全是 default。SimpleVectorStore 查询向量化走
// embed(String)→call(观测包裹在这里),灌库走 embed(Document)(无观测包裹)——一次检索只发一条 EMBEDDING 观测。
//
// call() 里的观测包裹与 OpenAiEmbeddingModel 2.0.0 sources L236-249 逐行同构:
// EmbeddingModelObservationContext.builder().embeddingRequest(...).provider(...)+setResponse 回填——
// 这就是 §11.2 表"观测点跟着能力 jar 走"的桩侧形态:能力在,埋点形态就在。
package test.test171.stub;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.observation.DefaultEmbeddingModelObservationConvention;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationDocumentation;

public class DeterministicEmbeddingModel implements EmbeddingModel {

    /** 向量维度:4 个词表词各占一维(0-3)——维度数会以 db.vector.dimension_count 标签落到检索观测里 */
    public static final int DIM = 4;

    /** 词表:词 -> 专属维度。覆盖本 demo 两条设备手册的全部"语义词",词表外字符一概不计 */
    private static final Map<String, Integer> LEXICON = Map.of(
            "打印机", 0, "卡纸", 1, "vpn", 2, "证书", 3);

    /** registry 注入:嵌入观测从真总线走——不注入观测也能算(向量逻辑独立),但 EMBEDDING 观测就没了 */
    private final ObservationRegistry registry;

    public DeterministicEmbeddingModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 批量嵌入入口(SimpleVectorStore 查询向量化走 embed(String)→embed(List)→这里;铁律 0:唯一 abstract 之一)。
     *  观测包裹写在 call 里与 OpenAiEmbeddingModel 同构:Context 建好、setResponse 在 stop 前回填 */
    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        EmbeddingModelObservationContext obsContext = EmbeddingModelObservationContext.builder()
                .embeddingRequest(request)
                .provider("fake")                 // gen_ai.system 取值位:桩就是桩,如实叫 fake
                .build();
        return EmbeddingModelObservationDocumentation.EMBEDDING_MODEL_OPERATION
                .observation(new DefaultEmbeddingModelObservationConvention(),
                        new DefaultEmbeddingModelObservationConvention(), () -> obsContext, this.registry)
                .observe(() -> {
                    // 逐条向量化,Embedding 的 index=该向量在请求里的下标(Embedding(vector,index) 双参构造)
                    List<String> instructions = request.getInstructions();
                    List<Embedding> results = new ArrayList<>();
                    for (int i = 0; i < instructions.size(); i++) {
                        results.add(new Embedding(embedText(instructions.get(i)), i));
                    }
                    EmbeddingResponse response = new EmbeddingResponse(results);
                    obsContext.setResponse(response);   // 响应侧 stop 前回填,与真嵌入模型一致
                    return response;
                });
    }

    /** 文档嵌入入口(SimpleVectorStore 灌库 doAdd 对每个 Document 调这里;铁律 0:唯一 abstract 之二)。
     *  灌库路径不带观测包裹(包裹只写在 call 里)——一次检索恰好一条 EMBEDDING 观测,验收账才可对 */
    @Override
    public float[] embed(Document document) {
        // getEmbeddingContent 的 default 实现就是 getText()——与真实嵌入模型"嵌正文"口径一致
        return embedText(getEmbeddingContent(document));
    }

    /** 维度直接报已知值(铁律 0:dimensions() 是 default,javadoc 明示"已知维度建议覆写")。
     *  不覆写的代价有观测账为证:default 会发一次 embed("Test String") 探针调用——
     *  每次检索凭空多出一条 EMBEDDING 观测,验收单上"嵌入行数是检索行数两倍"的怪账就是它 */
    @Override
    public int dimensions() {
        return DIM;
    }

    /** 向量规则本体:词表词每出现一次,专属维度 +1;全部整数运算,跨冷启动逐位可复现 */
    private float[] embedText(String text) {
        // 统一小写后再匹配词表:嵌入对大小写不敏感,"VPN"与"vpn"必须落同一维度
        String normalized = text.toLowerCase(Locale.ROOT);
        float[] vector = new float[DIM];
        LEXICON.forEach((term, dim) -> {
            int count = 0;
            int from = 0;
            int at;
            while ((at = normalized.indexOf(term, from)) >= 0) {
                count++;
                from = at + term.length();
            }
            vector[dim] = count;
        });
        return vector;
    }
}
```

**公共件三：派单工具**（`tool/DispatchTool.java`）。框架观测点之外的业务观测补位——§11.2 表读法"表里没有的才自己埋"的载体，场景五的主角：

```java
// test/test171/tool/DispatchTool.java —— 派单工具:框架观测点之外的业务观测补位(场景五的主角)。
// §11.2 表读法:表里没有的观测需求("工单锁定耗时了没有")不硬找框架点,按 01 关四步走自己埋——
// 埋出来的 biz 观测与框架观测同总线同请求,落账序天然嵌在 spring.ai.tool 观测内部。
// 工具方法参数收简单参数(String):06 关实证 @Tool 方法按"参数名=JSON 键"绑定,record 参数会 miss 成 null。
package test.test171.tool;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.annotation.Tool;

public class DispatchTool {

    /** registry 构造注入:业务观测与框架观测走同一支总线——"同树"是嵌套判定的前提 */
    private final ObservationRegistry registry;

    public DispatchTool(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Tool(description = "按工单号派发巡检工单，返回派发结果")
    public String dispatch(String ticketId, String priority) {
        // 业务观测四步走(01 关):建(自定义 Context 子类,Handler 才能判型认领)→挂低基数标签→observe 收口
        // 标签键用自有前缀 biz.*:§11.5 纪律——自定义扩展属性不占 gen_ai 标准词位
        Observation biz = Observation.createNotStarted("biz.ticket.lock",
                () -> new test.test171.obs.BizObservationContext("派单锁定"), this.registry)
                .lowCardinalityKeyValue("biz.stage", "lock")
                .lowCardinalityKeyValue("biz.line", "printer");
        // observe(Supplier):start/stop 由它收口——工具观测(外层)stop 在它之后,落账序就是嵌套证明
        return biz.observe(() -> {
            // 派单业务本体:确定性字符串,验收端点逐字可对账(桩定行为的一部分)
            return "工单 " + ticketId + " 已派发：优先级 " + priority + "，已锁定打印线工位。";
        });
    }
}
```

**公共件四：业务观测数据袋**（`obs/BizObservationContext.java`）。Handler 认领必须判型不判名（01 关实证：判名会在 start 前踩到 null），自建 Context 子类才既安全又精确：

```java
// test/test171/obs/BizObservationContext.java —— 业务观测的"数据袋":自定义 Context 类型。
// 为什么不直接用 Observation.Context:§11.2 表里没有的需求(工单锁定的业务阶段耗时)按 01 关姿势自建,
// 而 Handler 认领必须判型不判名——01 关实证 supportsContext 在 start 前被调用,判名会踩到 null;
// 自建一个 Context 子类,instanceof 认领才既安全又精确(03 关 RecallInvestigationContext 同款范式)。
package test.test171.obs;

import io.micrometer.observation.Observation;

public class BizObservationContext extends Observation.Context {

    /** 业务阶段名:观测名之外再给一层"这一步在业务上是干嘛"的可读锚点(低基数,可聚合) */
    private final String stage;

    public BizObservationContext(String stage) {
        this.stage = stage;
    }

    public String getStage() {
        return this.stage;
    }
}
```

**公共件五：七点分类账本**（`obs/SurfaceLedger.java`）。§11.7 决策速查"任意层 Handler"一行的落地：认领六类框架 Context + 业务数据袋，终止面落账 + 事实快照——六张验收账本的全部数据源：

```java
// test/test171/obs/SurfaceLedger.java —— 七点分类账本:验收台的"收集器 Handler"(§11.7 任意层 Handler 一行)。
// 认领面:§11.2 表的六个会发事件的 Context 类型 + 自建业务观测的数据袋——HTTP 服务器观测等一概不认
// (03 关认领纪律:判型 instanceof,判名会在 start 前踩到 null)。
// 落账时机只选终止面(onStop):同步链路 stop 全在请求线程顺序完成,"内层先停"的落账序即嵌套关系——
// 场景五的 biz 嵌套判定与场景一的七点清单都从这份序里读。
// 快照窗口为何可靠:micrometer SimpleObservation.stop() 先算 Convention 键值、后通知 Handler——
// Handler 在 onStop 快照时,gen_ai.usage.* 等响应侧键已被 Default Convention 填满,看到的即导出面。
// 快照纪律:Observation.Context 的键值表是 ConcurrentHashMap(键序随哈希漂移,02 关坑②),
// 所有键值快照一律按键名排序后装 LinkedHashMap——响应体确定性两道保险之一。
package test.test171.obs;

import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.stereotype.Component;

@Component
public class SurfaceLedger implements ObservationHandler<Observation.Context> {

    /** 一行账:phase 按观测点分类(与 §11.2 表七行一一对应),name 取观测名,detail 取排障最有用的字段 */
    public record EventRow(long seq, String phase, String name, String detail) {
    }

    /** 模型观测的事实快照:contextual 名 + 低/高基数键值各一份(排序后)——
     *  场景二词位对齐、场景三内容审计、场景四换装验收的数据源 */
    public record ModelFacts(long seq, String contextualName, Map<String, String> low, Map<String, String> high) {
    }

    /** 工具观测的事实快照:参数与结果原文(直读面)+ span 键名清单(导出面)——
     *  "内容进 Context 无条件可用、开关门控的是导出"(§11.6.2 三层实证)的机器证据,两边各存一份 */
    public record ToolFacts(long seq, String toolName, String arguments, String result, List<String> spanKeys) {
    }

    /** 业务观测的事实快照:阶段语义 + 低基数标签(排序后)——场景五"同树补位"验收的数据源 */
    public record BizFacts(long seq, String stage, Map<String, String> low) {
    }

    /** 账本本体:并发队列——观测回调来自请求线程,容器结构先保证安全 */
    private final Deque<EventRow> rows = new ConcurrentLinkedDeque<>();

    /** 事实快照账:行账给"过程与次序",事实给"审计"——两类消费面分开,口径同 §9.8 的双账本先例 */
    private final List<ModelFacts> modelFacts = new CopyOnWriteArrayList<>();
    private final List<ToolFacts> toolFacts = new CopyOnWriteArrayList<>();
    private final List<BizFacts> bizFacts = new CopyOnWriteArrayList<>();

    /** 全局行号:跨请求单调递增,控制器用它取"这一单"的区间 */
    private final AtomicLong seq = new AtomicLong();

    /** 认领面:六类框架 Context + 自建业务 Context,类型必须写全(HTTP 服务器观测等不认) */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof AdvisorObservationContext
                || context instanceof ToolCallingObservationContext
                || context instanceof EmbeddingModelObservationContext
                || context instanceof VectorStoreObservationContext
                || context instanceof BizObservationContext;
    }

    /** 有意不落账:start 行不进账本——本验收台只看终止面(内层先停的落账序),行数减半、序仍完整 */
    @Override
    public void onStart(Observation.Context context) {
    }

    /** 分流成行 + 事实快照:分支次序按"最具体的类型在前"排——每类的 detail 取验收真正要看的字段 */
    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof VectorStoreObservationContext vs) {
            // 检索行:operation 是 add 还是 query(09 关:枚举 value 小写)决定 detail 怎么写
            var response = vs.getQueryResponse();
            var request = vs.getQueryRequest();
            add(new EventRow(this.seq.incrementAndGet(), "RETRIEVAL", context.getName(),
                    "operation=" + vs.getOperationName()
                            + (request != null ? " topK=" + request.getTopK() : "")
                            + " 命中=" + (response != null ? response.size() : 0)));
        }
        else if (context instanceof EmbeddingModelObservationContext em) {
            // 嵌入行:输入文本数与返回向量维度(维度从向量本体取 length,§11.6.6 同款判空口径)
            int inCount = em.getRequest() != null ? em.getRequest().getInstructions().size() : -1;
            int dim = em.getResponse() != null && !em.getResponse().getResults().isEmpty()
                    ? em.getResponse().getResults().get(0).getOutput().length : -1;
            add(new EventRow(this.seq.incrementAndGet(), "EMBEDDING", context.getName(),
                    "输入=" + inCount + " 维度=" + dim));
        }
        else if (context instanceof ChatModelObservationContext model) {
            // 模型行:先快照事实(此刻 Convention 键值已填满),再落过程行
            this.modelFacts.add(new ModelFacts(this.seq.get(), model.getContextualName(),
                    sorted(model.getLowCardinalityKeyValues()), sorted(model.getHighCardinalityKeyValues())));
            Usage usage = model.getResponse() != null && model.getResponse().getMetadata() != null
                    ? model.getResponse().getMetadata().getUsage() : null;
            add(new EventRow(this.seq.incrementAndGet(), "LLM", context.getName(),
                    "contextual=" + model.getContextualName()
                            + " usage=" + (usage != null
                                    ? usage.getPromptTokens() + "/" + usage.getCompletionTokens() : "无")));
        }
        else if (context instanceof ToolCallingObservationContext tool) {
            // 工具行:直读面(参数/结果)与导出面(span 键名)分别快照——场景三的双面对照从这来
            List<String> spanKeys = new ArrayList<>();
            collectKeyNames(tool.getHighCardinalityKeyValues(), spanKeys);
            java.util.Collections.sort(spanKeys);
            this.toolFacts.add(new ToolFacts(this.seq.get(), tool.getToolDefinition().name(),
                    tool.getToolCallArguments(), tool.getToolCallResult(), List.copyOf(spanKeys)));
            add(new EventRow(this.seq.incrementAndGet(), "TOOL", context.getName(),
                    "tool=" + tool.getToolDefinition().name() + " callId=" + tool.getToolCallId()));
        }
        else if (context instanceof AdvisorObservationContext advisor) {
            // Advisor 行:名是观测名(order=2147483647 的"call"是链尾模型调用 Advisor,00 关同款)
            add(new EventRow(this.seq.incrementAndGet(), "ADVISOR", advisor.getAdvisorName(),
                    "order=" + advisor.getOrder()));
        }
        else if (context instanceof ChatClientObservationContext client) {
            // 客户端行:压轴 stop——它闭合了,一次请求的观测才全部收口(00 关闭合顺序)
            add(new EventRow(this.seq.incrementAndGet(), "CHAT_CLIENT", context.getName(),
                    "streaming=" + client.isStream()
                            + " responsePresent=" + (client.getResponse() != null)));
        }
        else if (context instanceof BizObservationContext biz) {
            // 业务行:阶段语义 + 低基数标签快照——场景五"同树补位"验收的行
            this.bizFacts.add(new BizFacts(this.seq.get(), biz.getStage(),
                    sorted(biz.getLowCardinalityKeyValues())));
            add(new EventRow(this.seq.incrementAndGet(), "BIZ", context.getName(),
                    "stage=" + biz.getStage()));
        }
    }

    /** 落账:账本追加一行(单一出口) */
    private void add(EventRow row) {
        this.rows.addLast(row);
    }

    /** 键值收集辅助:span 键名清单的工具层快照用(只留键名,不留值——导出面审计只关心"键在不在") */
    private static void collectKeyNames(KeyValues keyValues, List<String> into) {
        keyValues.forEach(kv -> into.add(kv.getKey()));
    }

    /** 键值 → 按键名排序的 LinkedHashMap:响应体确定性的两道保险之二(ConcurrentHashMap 键序会漂) */
    private static Map<String, String> sorted(KeyValues keyValues) {
        Map<String, String> sorted = new LinkedHashMap<>();
        keyValues.stream()
                .map(kv -> Map.entry(kv.getKey(), kv.getValue()))
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
        return sorted;
    }

    /** 区间起点:控制器在请求开头取它,事后按"seq > mark"切出自家这次请求的行 */
    public long currentSeq() {
        return this.seq.get();
    }

    /** 行账区间:mark 之后落账的行(不清账,重复 curl 同端点输出仍逐字相同——区间切片天然隔离) */
    public List<EventRow> rowsSince(long mark) {
        return this.rows.stream().filter(row -> row.seq() > mark).toList();
    }

    /** 事实区间:按"请求前的账面长度"切片——与行账同理 */
    public List<ModelFacts> modelFactsSince(int mark) {
        return this.modelFacts.subList(Math.min(mark, this.modelFacts.size()), this.modelFacts.size());
    }

    public List<ToolFacts> toolFactsSince(int mark) {
        return this.toolFacts.subList(Math.min(mark, this.toolFacts.size()), this.toolFacts.size());
    }

    public List<BizFacts> bizFactsSince(int mark) {
        return this.bizFacts.subList(Math.min(mark, this.bizFacts.size()), this.bizFacts.size());
    }

    /** 三本事实账的当前长度:请求前取,充当切片起点 */
    public int modelMark() {
        return this.modelFacts.size();
    }

    public int toolMark() {
        return this.toolFacts.size();
    }

    public int bizMark() {
        return this.bizFacts.size();
    }
}
```

**公共件六：租户标签 Convention**（`config/TenantChatModelConvention.java`）。§11.7 决策速查第一行"改标签找 Convention"的落地形态——继承 Default 只加一行自有标签：

```java
// test/test171/config/TenantChatModelConvention.java —— 租户标签 Convention(场景四的主角)。
// §11.7 决策速查第一行"改标签找 Convention"的落地形态:继承 Default 只加一行自有标签——
// 默认标签(gen_ai.*)一个不丢(§11.8 用例 5 的验收判据"默认标签不丢"),新标签 tenant 是低基数
// (值域闭合:平台租户数有限),符合 04 关低基数四问。
package test.test171.config;

import io.micrometer.common.KeyValues;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;

public class TenantChatModelConvention extends DefaultChatModelObservationConvention {

    /** 演示租户号:真实系统从请求上下文解析(WebFlux 走 Reactor Context,禁 ThreadLocal)——
     *  demo 单租户定值,标签值确定性可对账 */
    private static final String TENANT = "acme";

    @Override
    public KeyValues getLowCardinalityKeyValues(ChatModelObservationContext context) {
        // super 先取默认四键(gen_ai.operation.name/system/request.model/response.model),再 and 追加——
        // "替换不等于重造":换装后默认行为原样保留,这是 §11.4 替换点表能放心用的原因
        return super.getLowCardinalityKeyValues(context).and("tenant", TENANT);
    }
}
```

**公共件七：验收台装配**（`config/AcceptanceStackConfig.java`）。§11.4 表"你的替换点规则"的演练场：Convention 经 `ObjectProvider.ifAvailable` 换装（OpenAiChatAutoConfiguration L89 同款机制）、工具观测版 manager 显式指总线（手动 builder 路的铁律）：

```java
// test/test171/config/AcceptanceStackConfig.java —— 验收台装配:桩模型/嵌入桩/设备手册库/ChatClient/换装 Convention。
// 装配层就是 §11.4 表的"你的替换点规则"演练场:Convention 经 ObjectProvider.ifAvailable 换装
// (OpenAiChatAutoConfiguration L89 同款机制),工具观测版 manager 显式指总线(手动 builder 路的铁律)。
package test.test171.config;

import java.util.List;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.observation.ChatModelObservationConvention;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test171.stub.DeterministicEmbeddingModel;
import test.test171.stub.FakeChatModel;
import test.test171.tool.DispatchTool;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class AcceptanceStackConfig {

    /** Jackson 3 映射器:全工程共用一支——工具入参线格式由 record 序列化产出,不手拼 JSON 字符串 */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证。Convention 换装照抄装配层机制:容器里有 ChatModelObservationConvention
     *  Bean(TenantChatModelConvention)就换上,没有就保持 Default——ifAvailable 的语义正是"有则替换" */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry, JsonMapper mapper,
            ObjectProvider<ChatModelObservationConvention> observationConvention) {
        FakeChatModel stub = new FakeChatModel(registry, mapper);
        // §11.4 替换点表第一行的机器版:同类型 Bean 在场则替换,默认 Convention 退位——框架装配同款
        observationConvention.ifAvailable(stub::setObservationConvention);
        return stub;
    }

    /** 嵌入桩:registry 注入让 EMBEDDING 观测发进真总线——观测点跟着能力 jar 走,但发不发取决于总线 */
    @Bean
    public DeterministicEmbeddingModel embeddingModel(ObservationRegistry registry) {
        return new DeterministicEmbeddingModel(registry);
    }

    /** 派单工具 Bean:registry 构造注入生效的前提就是经 @Bean 注册(01 关确立)——
     *  工具体内还埋着业务观测(场景五),它必须与框架观测走同一支总线 */
    @Bean
    public DispatchTool dispatchTool(ObservationRegistry registry) {
        return new DispatchTool(registry);
    }

    /** 设备手册库:builder(嵌入桩)+observationRegistry(真总线)——09 关实证 builder 默认 NOOP,
     *  不挂真总线则 db.vector.client.operation 观测一发不发(验收台的"静默失明"第一杀手) */
    @Bean
    public VectorStore vectorStore(DeterministicEmbeddingModel embeddingModel, ObservationRegistry registry) {
        return SimpleVectorStore.builder(embeddingModel).observationRegistry(registry).build();
    }

    /** 灌库 runner:两条设备手册,让 RETRIEVAL/EMBEDDING 两个观测点"有事件可发"(§11.6.4 同款思路);
     *  灌库走 embed(Document)(无观测包裹),运行期查询走 call(有包裹)——一次检索一条 EMBEDDING 观测 */
    @Bean
    public ApplicationRunner knowledgeSeeder(VectorStore vectorStore) {
        return args -> vectorStore.add(List.of(
                new Document("打印机卡纸处理：打开前盖取出卡纸，检查进纸辊磨损，更换进纸组件后复位。"),
                new Document("VPN 证书过期处理：重新签发证书并更新网关配置，过期前 30 天告警。")));
    }

    /** 租户标签 Convention Bean(场景四):声明在场即被换装——验收端点验的正是"这颗 Bean 生效了" */
    @Bean
    public ChatModelObservationConvention tenantChatModelConvention() {
        return new TenantChatModelConvention();
    }

    /** ChatClient 架在桩上:五参 builder 显式接管观测面——registry 进客户端观测,工具观测版 manager
     *  让 TOOL 事件发进总线(手动 builder 路不给 registry 时工具观测发不进总线,02/09 关实证);
     *  QAA 挂 defaultAdvisors 即挂载:RAG 即 Advisor,检索观测点随请求自动点亮 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry, DispatchTool dispatchTool,
            VectorStore vectorStore) {
        // 工具观测版 manager:builder 不给 registry 时工具观测发不进总线,TOOL 事件就断了
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                .defaultTools(ToolCallbacks.from(dispatchTool))
                .defaultAdvisors(QuestionAnswerAdvisor.builder(vectorStore)
                        .searchRequest(SearchRequest.builder()
                                .topK(3)
                                .similarityThreshold(0.5)
                                .build())
                        .build())
                .build();
    }
}
```

**公共件八：统一探针**（`service/ProbeRunner.java`）。一发请求点亮全部观测点：剧本固定（一轮工具 + 一轮带用量终答）、per-call options 只给 model=档位、问题点名知识库语料（检索必命中）——探针确定性是验收账本逐字可对账的前提：

```java
// test/test171/service/ProbeRunner.java —— 验收台统一探针:一发请求点亮全部观测点。
// 全部六个场景共用这一个探针:剧本固定(一轮工具 + 一轮带用量终答)、per-call options 只给 model=档位
// (gen_ai.request.model 标签与 contextual 名随之定)、问题点名知识库里的"打印机卡纸"(检索必命中)——
// 探针确定性是"验收账本逐字可对账"的前提。阻塞式 call 由调用方 subscribeOn 到 boundedElastic,
// EventLoop 不背锅(WebFlux 铁律,15 夹沉淀)。
package test.test171.service;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.stereotype.Service;

import test.test171.obs.SurfaceLedger;
import test.test171.stub.FakeChatModel;

@Service
public class ProbeRunner {

    /** per-call 档位名:多供应商统一计量的"路由目标"——Default Convention 读它作 gen_ai.request.model
     *  标签与 contextual 名(chat gateway-tier-a),观测面与业务路由同源(07 关同款手法) */
    public static final String TIER = "gateway-tier-a";

    /** 探针问题点名知识库里的"打印机卡纸":检索必命中(嵌入词表覆盖),RETRIEVAL/EMBEDDING 观测恒有 */
    public static final String QUESTION = "巡检单 WO-7301：打印机卡纸，请派单并给出处理步骤";

    private final ChatClient chatClient;

    private final FakeChatModel stub;

    private final SurfaceLedger ledger;

    public ProbeRunner(ChatClient chatClient, FakeChatModel stub, SurfaceLedger ledger) {
        this.chatClient = chatClient;
        this.stub = stub;
        this.ledger = ledger;
    }

    /** 探针结果:答复 + 行账区间 + 三本事实账区间——判卷的全部材料,控制器不再碰桩与账本 */
    public record ProbeResult(String answer, List<SurfaceLedger.EventRow> rows,
                              List<SurfaceLedger.ModelFacts> modelFacts,
                              List<SurfaceLedger.ToolFacts> toolFacts,
                              List<SurfaceLedger.BizFacts> bizFacts) {
    }

    /** 一发探针:取号(四本账各自)→塞剧本→发请求→按号切片。剧本固定,重复 curl 输出逐字相同 */
    public ProbeResult run(String question) {
        long rowMark = this.ledger.currentSeq();
        int modelMark = this.ledger.modelMark();
        int toolMark = this.ledger.toolMark();
        int bizMark = this.ledger.bizMark();
        // 剧本两轮:第 1 轮发派单 tool_calls(无用量),第 2 轮带桩定用量(11/9)与响应侧元数据的终答——
        // 七点里的 LLM 观测恰好两条、TOOL 一条、token 指标只认第二轮,全部确定性
        this.stub.script(List.of(
                this.stub.toolCall("dispatch", new FakeChatModel.DispatchArgs("WO-7301", "P1")),
                this.stub.textWithUsage("工单 WO-7301 已按 P1 优先级派发：打开前盖取出卡纸，检查进纸辊磨损后复位。",
                        11, 9)));
        String answer = this.chatClient.prompt()
                .user(question)
                // per-call options 收 Builder 不收成品(篇内铁律,带 .build() 编译不过)
                .options(DefaultToolCallingChatOptions.builder().model(TIER))
                .call()
                .content();
        return new ProbeResult(answer,
                this.ledger.rowsSince(rowMark),
                this.ledger.modelFactsSince(modelMark),
                this.ledger.toolFactsSince(toolMark),
                this.ledger.bizFactsSince(bizMark));
    }
}
```

**公共件九：六道验收判卷器**（`service/AcceptanceChecks.java`）。每道把一发探针的账面判成可对账的结论，判据全部锚定 §11.2-11.5 已实证的机制，零新 API 主张：

```java
// test/test171/service/AcceptanceChecks.java —— 六道验收判卷器:每道把一发探针的账面判成可对账的结论。
// 全部判据锚定本篇已讲过的机制(§11.2 七点清单/§11.3 九键默认态/§11.4 替换点/§11.5 词位与 meter 型别),
// 零新 API 主张。判卷输出只含"名字/计数/键值/布尔"——没有随机值,跨冷启动逐字可复现。
package test.test171.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import test.test171.obs.SurfaceLedger;
import test.test171.service.ProbeRunner.ProbeResult;

@Service
public class AcceptanceChecks {

    /** micrometer 的"无值"哨兵:Default Convention 对缺选项返回 value="none" 的键——判"在场"必须排除它 */
    private static final String NONE = "none";

    private final MeterRegistry meters;

    public AcceptanceChecks(MeterRegistry meters) {
        this.meters = meters;
    }

    /** 七点清单的一行:point/contextClass/expectedName 直接来自 §11.2 表,lit=该点是否发过事件 */
    public record PointRow(String point, String contextClass, String expectedName, boolean lit,
                           List<String> observedNames, int count, String note) {
    }

    /** 场景一的验收单:七点 × 出现与否 × 观测名 × 计数 + 落账序 + 六点全亮布尔 */
    public record SurfaceReport(List<PointRow> points, List<String> stopOrder, boolean sixPointsLit) {
    }

    /** 场景二的词位账:请求侧/响应侧键值 + 全部对齐布尔 + contextual 名 */
    public record VocabReport(Map<String, String> requestSide, Map<String, String> responseSide,
                              boolean aligned, String contextualName) {
    }

    /** 场景三的合规账:导出面内容键(应空)/结构键(默认就在)/直读面(原文俱在)/两层独立 */
    public record ContentReport(List<String> contentKeysInSpan, List<String> structuralKeysInSpan,
                                String toolArguments, String toolResult,
                                int chatClientCount, int chatModelCount) {
    }

    /** 场景四的换装账:租户标签取值 + 默认键保真清单 */
    public record SwapReport(String tenantValue, Map<String, String> defaultKeys, boolean applied) {
    }

    /** 场景五的补位账:业务阶段 + 低基数标签 + 嵌套布尔(落账序判定) */
    public record BizReport(String stage, Map<String, String> low, boolean nestedInsideTool) {
    }

    /** 场景二的 meter 侧账:框架指标是 Counter 不是 Histogram(§11.5.1"同名字不同仪器"的机器版) */
    public record MeterAudit(boolean counterExists, boolean histogramPresent, List<String> tokenTypes) {
    }

    /** 判卷一:七点清单。phase 与 §11.2 表一一对应;ImageModel 注明"无依赖不发事件"的 N/A 形态 */
    public SurfaceReport surface(ProbeResult probe) {
        Map<String, List<String>> namesByPhase = new LinkedHashMap<>();
        List<String> stopOrder = new ArrayList<>();
        for (SurfaceLedger.EventRow row : probe.rows()) {
            namesByPhase.computeIfAbsent(row.phase(), k -> new ArrayList<>()).add(row.name());
            stopOrder.add(row.phase() + ":" + row.name());
        }
        List<PointRow> points = new ArrayList<>();
        points.add(pointRow("1 ChatClient 调用", "ChatClientObservationContext", "spring.ai.chat.client",
                namesByPhase, "CHAT_CLIENT", ""));
        points.add(pointRow("2 ChatModel 调用", "ChatModelObservationContext", "gen_ai.client.operation",
                namesByPhase, "LLM", "contextual 名按档位:chat gateway-tier-a"));
        points.add(pointRow("3 Advisor 执行", "AdvisorObservationContext", "按 advisor 名(§11.2 表)",
                namesByPhase, "ADVISOR", ""));
        points.add(pointRow("4 工具调用", "ToolCallingObservationContext", "spring.ai.tool",
                namesByPhase, "TOOL", ""));
        points.add(pointRow("5 Embedding", "EmbeddingModelObservationContext", "gen_ai.client.operation",
                namesByPhase, "EMBEDDING", ""));
        points.add(new PointRow("6 ImageModel", "ImageModelObservationContext", "-", false,
                List.of(), 0, "无图像模型依赖不发事件(§11.6.4 同款判定),验收单如实标 N/A"));
        points.add(pointRow("7 VectorStore", "VectorStoreObservationContext", "db.vector.client.operation",
                namesByPhase, "RETRIEVAL", ""));
        boolean sixLit = points.stream().filter(row -> !row.point().startsWith("6"))
                .allMatch(PointRow::lit);
        return new SurfaceReport(List.copyOf(points), List.copyOf(stopOrder), sixLit);
    }

    /** 七点清单行的组装:observedNames 排序去重(ADVISOR 三个名字),count 取区间内事件行数(不去重——
     *  一发探针 LLM 发两条,count=2 才是"点了几次"的事实) */
    private PointRow pointRow(String point, String contextClass, String expectedName,
            Map<String, List<String>> namesByPhase, String phase, String note) {
        List<String> allNames = namesByPhase.getOrDefault(phase, List.of());
        List<String> distinctNames = allNames.stream().distinct().sorted().toList();
        return new PointRow(point, contextClass, expectedName, !distinctNames.isEmpty(), distinctNames,
                allNames.size(), note);
    }

    /** 判卷二:gen_ai 词位对齐。请求侧取第一轮 low(工具轮),响应侧取最后一轮(终答轮)——
     *  两轮的分工对应 §11.5 的"请求参数 vs 响应/用量"两段键族 */
    public VocabReport vocab(ProbeResult probe) {
        SurfaceLedger.ModelFacts first = probe.modelFacts().get(0);
        SurfaceLedger.ModelFacts last = probe.modelFacts().get(probe.modelFacts().size() - 1);
        Map<String, String> requestSide = new LinkedHashMap<>();
        requestSide.put("gen_ai.operation.name", first.low().get("gen_ai.operation.name"));
        requestSide.put("gen_ai.system", first.low().get("gen_ai.system"));
        requestSide.put("gen_ai.request.model", first.low().get("gen_ai.request.model"));
        Map<String, String> responseSide = new LinkedHashMap<>();
        responseSide.put("gen_ai.response.model", last.low().get("gen_ai.response.model"));
        responseSide.put("gen_ai.response.finish_reasons", last.high().get("gen_ai.response.finish_reasons"));
        responseSide.put("gen_ai.response.id", last.high().get("gen_ai.response.id"));
        responseSide.put("gen_ai.usage.input_tokens", last.high().get("gen_ai.usage.input_tokens"));
        responseSide.put("gen_ai.usage.output_tokens", last.high().get("gen_ai.usage.output_tokens"));
        responseSide.put("gen_ai.usage.total_tokens", last.high().get("gen_ai.usage.total_tokens"));
        boolean aligned = requestSide.values().stream().allMatch(v -> v != null && !NONE.equals(v))
                && responseSide.values().stream().allMatch(v -> v != null && !NONE.equals(v));
        return new VocabReport(requestSide, responseSide, aligned, last.contextualName());
    }

    /** 判卷三:内容合规面。contentKeys=arguments/result 键(九键门控,默认空);
     *  structuralKeys=call.id/definition.description/definition.schema(Default Convention 恒发——
     *  九键之外的默认导出面,审计别漏);直读面=参数与结果原文(直读不受开关影响) */
    public ContentReport content(ProbeResult probe) {
        SurfaceLedger.ToolFacts tool = probe.toolFacts().get(0);
        List<String> contentKeys = tool.spanKeys().stream()
                .filter(key -> key.equals("spring.ai.tool.call.arguments")
                        || key.equals("spring.ai.tool.call.result"))
                .toList();
        List<String> structuralKeys = tool.spanKeys().stream()
                .filter(key -> !key.equals("spring.ai.tool.call.arguments")
                        && !key.equals("spring.ai.tool.call.result"))
                .sorted()
                .toList();
        int chatClientCount = (int) probe.rows().stream().filter(row -> row.phase().equals("CHAT_CLIENT")).count();
        int chatModelCount = (int) probe.rows().stream().filter(row -> row.phase().equals("LLM")).count();
        boolean directReadOk = tool.arguments() != null && tool.result() != null;
        return new ContentReport(contentKeys, structuralKeys, tool.arguments(), tool.result(),
                chatClientCount, chatModelCount);
    }

    /** 判卷四:替换点。tenant 标签在场且取值 acme = 换装生效;默认三键原值在场 = 替换没丢默认行为 */
    public SwapReport swap(ProbeResult probe) {
        SurfaceLedger.ModelFacts first = probe.modelFacts().get(0);
        Map<String, String> defaultKeys = new LinkedHashMap<>();
        defaultKeys.put("gen_ai.operation.name", first.low().get("gen_ai.operation.name"));
        defaultKeys.put("gen_ai.system", first.low().get("gen_ai.system"));
        defaultKeys.put("gen_ai.request.model", first.low().get("gen_ai.request.model"));
        String tenant = first.low().get("tenant");
        boolean applied = "acme".equals(tenant)
                && defaultKeys.values().stream().allMatch(v -> v != null && !NONE.equals(v));
        return new SwapReport(tenant, defaultKeys, applied);
    }

    /** 判卷五:业务观测补位。嵌套判定用落账序:BIZ 行夹在首轮 LLM 行之后、TOOL 行之前——
     *  内层先停(同步链路落账序=发生序,09 关口径),序夹住了=嵌套成立 */
    public BizReport biz(ProbeResult probe) {
        List<SurfaceLedger.EventRow> rows = probe.rows();
        int bizIndex = -1;
        int toolIndex = -1;
        int firstLlmIndex = -1;
        for (int i = 0; i < rows.size(); i++) {
            String phase = rows.get(i).phase();
            if (phase.equals("BIZ") && bizIndex < 0) {
                bizIndex = i;
            }
            if (phase.equals("TOOL") && toolIndex < 0) {
                toolIndex = i;
            }
            if (phase.equals("LLM") && firstLlmIndex < 0) {
                firstLlmIndex = i;
            }
        }
        boolean nested = bizIndex > firstLlmIndex && bizIndex < toolIndex;
        SurfaceLedger.BizFacts fact = probe.bizFacts().get(0);
        return new BizReport(fact.stage(), fact.low(), nested);
    }

    /** 判卷六:meter 型别。框架同名指标查得到 Counter、查不到 DistributionSummary——
     *  §11.5.1"同名字不同仪器"的机器版:下游按 spec 语义要分布,先在源头判型。
     *  读数用 find + tag 过滤再求和:2.0.0 的"无用量"轮次带默认 EmptyUsage 也注册 meter(increment 0),
     *  同名指标按标签组合裂变出多条序列——单发取数只回第一条,读数随迭代序漂移(07 关实证的根因深化) */
    public MeterAudit meterAudit() {
        boolean counterExists = this.meters.find("gen_ai.client.token.usage").counter() != null;
        boolean histogramPresent = this.meters.find("gen_ai.client.token.usage").summary() != null;
        List<String> tokenTypes = this.meters.find("gen_ai.client.token.usage").counters().stream()
                .map(counter -> counter.getId().getTag("gen_ai.token.type"))
                .distinct()
                .sorted()
                .toList();
        return new MeterAudit(counterExists, histogramPresent, tokenTypes);
    }

    /** 三档用量读数:同名指标按维度过滤求和——EmptyUsage 空序列(恒 0)不干扰,真值只在带用量的序列上 */
    public long usageSum(String tokenType) {
        return Math.round(this.meters.find("gen_ai.client.token.usage")
                .tag("gen_ai.token.type", tokenType)
                .counters().stream()
                .mapToDouble(counter -> counter.count())
                .sum());
    }
}
```

#### 场景一：云服务托管 Agent 平台·租户接入验收——观测面验收单（§11.2 表的机器版）

**业务现场**：托管 Agent 平台的接入评审会上，租户方拿来了自己打包的 Agent 应用，平台团队的验收清单只有一行字——"观测点都接了吗"。上线三周后出了生产力事故，回放链路时发现向量库观测根本没接上：检索黑箱，事故归因变成三个团队的罗生门。

**痛点**：口头保证无凭据。"都接了"和"七个观测点一个不缺、观测名一个不歪"之间隔着整整一张 §11.2 表——没有机器验收单，接入口审就靠人眼扫日志。

**落点**：§11.2 七大观测点完全清单直接变成机器——一发探针点亮全部观测点，账本逐行对照"点 × 是否点亮 × 观测名 × 计数"，`verdict=PASS` 才签接入单。

**设计要点**：账本按 Context 类型分流（§11.2 表的"领域 Context"列就是分类键）；观测名列与表里"span 名"列逐字对照；ImageModel 无图像模型依赖不发事件——验收单如实标 N/A 并注明判定依据（§11.6.4 同款），不把"没接"伪装成"坏了"。下面是场景一的端点全文：

```java
// test/test171/controller/SurfaceGateController.java —— 场景一:观测面验收单(模型网关平台的投产验收形态)。
// 把 §11.2 七大观测点清单表变成机器:一发探针点亮全部观测点,端点出"点 × 出现与否 × 观测名 × 计数"账本。
package test.test171.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test171.service.AcceptanceChecks;
import test.test171.service.ProbeRunner;
import test.test171.service.ProbeRunner.ProbeResult;

@RestController
@RequestMapping("/test171/surface")
public class SurfaceGateController {

    private final ProbeRunner probeRunner;

    private final AcceptanceChecks checks;

    public SurfaceGateController(ProbeRunner probeRunner, AcceptanceChecks checks) {
        this.probeRunner = probeRunner;
        this.checks = checks;
    }

    /** 观测面验收单:阻塞探针放 boundedElastic(EventLoop 不背锅),账本 = §11.2 表的机器版 */
    @GetMapping("/run")
    public Mono<Map<String, Object>> run() {
        return Mono.fromCallable(() -> {
            ProbeResult probe = this.probeRunner.run(ProbeRunner.QUESTION);
            AcceptanceChecks.SurfaceReport report = this.checks.surface(probe);
            // LinkedHashMap 固定 JSON 键序:跨冷启动键序漂移是已知坑,响应要逐字对照必须保序
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("points", report.points());
            body.put("stopOrder", report.stopOrder());
            body.put("sixPointsLit", report.sixPointsLit());
            body.put("verdict", report.sixPointsLit() ? "PASS" : "BLOCK");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test171/surface/run"
```

预期输出（全部字段逐字节可复现——验收台没有随机值）：

```text
{"points":[{"point":"1 ChatClient 调用","contextClass":"ChatClientObservationContext","expectedName":"spring.ai.chat.client","lit":true,"observedNames":["spring.ai.chat.client"],"count":1,"note":""},{"point":"2 ChatModel 调用","contextClass":"ChatModelObservationContext","expectedName":"gen_ai.client.operation","lit":true,"observedNames":["gen_ai.client.operation"],"count":2,"note":"contextual 名按档位:chat gateway-tier-a"},{"point":"3 Advisor 执行","contextClass":"AdvisorObservationContext","expectedName":"按 advisor 名(§11.2 表)","lit":true,"observedNames":["QuestionAnswerAdvisor","Tool Calling Advisor","call"],"count":5,"note":""},{"point":"4 工具调用","contextClass":"ToolCallingObservationContext","expectedName":"spring.ai.tool","lit":true,"observedNames":["spring.ai.tool"],"count":1,"note":""},{"point":"5 Embedding","contextClass":"EmbeddingModelObservationContext","expectedName":"gen_ai.client.operation","lit":true,"observedNames":["gen_ai.client.operation"],"count":2,"note":""},{"point":"6 ImageModel","contextClass":"ImageModelObservationContext","expectedName":"-","lit":false,"observedNames":[],"count":0,"note":"无图像模型依赖不发事件(§11.6.4 同款判定),验收单如实标 N/A"},{"point":"7 VectorStore","contextClass":"VectorStoreObservationContext","expectedName":"db.vector.client.operation","lit":true,"observedNames":["db.vector.client.operation"],"count":2,"note":""}],"stopOrder":["EMBEDDING:gen_ai.client.operation","RETRIEVAL:db.vector.client.operation","LLM:gen_ai.client.operation","ADVISOR:call","ADVISOR:QuestionAnswerAdvisor","BIZ:biz.ticket.lock","TOOL:spring.ai.tool","EMBEDDING:gen_ai.client.operation","RETRIEVAL:db.vector.client.operation","LLM:gen_ai.client.operation","ADVISOR:call","ADVISOR:QuestionAnswerAdvisor","ADVISOR:Tool Calling Advisor","CHAT_CLIENT:spring.ai.chat.client"],"sixPointsLit":true,"verdict":"PASS"}
```

判读要点：

1. **六个点亮 + 一个 N/A**：ChatClient/ChatModel/Advisor/Tool/Embedding/VectorStore 全部 `lit=true`，观测名列与 §11.2 表的 span 名列逐字一致——"接入齐不齐"从此是账本行，不是口头保证；`6 ImageModel` 如实标 `lit=false` 并注明"无图像模型依赖不发事件"（§11.6.4 同款判定）——验收单不把"没接"伪装成"坏了"，该 N/A 就 N/A；
2. **计数列读的是结构事实**：LLM 计数 2、Advisor 计数 5（call ×2 + QuestionAnswerAdvisor ×2 + Tool Calling Advisor ×1）、Embedding/VectorStore 各 2——**工具循环两轮迭代，每轮迭代都重走了 QuestionAnswerAdvisor 的检索**（§11.6.5 基准工程同款栈的实测结构：2.0.0 工具循环在 advisor 层，循环每轮 re-enter 内链——本 demo 首跑实抓，检索行数 = 工具迭代数）。RAG 与工具组合的观测行数 = 迭代数放大，评审检索成本与排障时按这个口径读；
3. **落账序（`stopOrder`）内层先停**：`EMBEDDING → RETRIEVAL → LLM → call → QAA` 是迭代 1 的闭账序，`BIZ → TOOL` 是工具执行段，迭代 2 闭账后 `Tool Calling Advisor` 与 `CHAT_CLIENT` 压轴——00 关闭合顺序的机器版。看一眼时序，这条账是怎么来的：

```mermaid
sequenceDiagram
    participant R as 验收人(curl)
    participant TC as Tool Calling Advisor(外层循环)
    participant QA as QuestionAnswerAdvisor
    participant CA as 链尾 Advisor(call)
    participant FM as 桩模型剧本
    participant DT as DispatchTool(+biz 观测)
    participant LG as SurfaceLedger 账本

    R->>TC: GET /test171/surface/run(一发探针)
    TC->>QA: 迭代1 nextCall
    QA->>LG: EMBEDDING stop(gen_ai.client.operation)
    QA->>LG: RETRIEVAL stop(db.vector.client.operation 命中1)
    QA->>CA: nextCall
    CA->>FM: call(Prompt) 第1轮
    FM->>LG: LLM stop(tool_calls 决定 无用量)
    CA-->>TC: 迭代1闭(call/QAA 先后 stop)
    TC->>DT: 执行 dispatch 工具
    DT->>LG: BIZ stop(biz.ticket.lock)
    DT->>LG: TOOL stop(spring.ai.tool)
    TC->>QA: 迭代2 nextCall(检索按轮次重跑!)
    QA->>LG: EMBEDDING stop + RETRIEVAL stop(命中1)
    QA->>CA: nextCall
    CA->>FM: call(Prompt) 第2轮
    FM->>LG: LLM stop(终答 usage 11/9)
    CA-->>TC: 迭代2闭(剧本耗尽 循环收)
    TC->>LG: ADVISOR stop(Tool Calling Advisor)
    TC-->>R: CHAT_CLIENT stop 后出验收单(六点全亮 PASS)
```

读图结论：验收单上的每一行都能在时序里找到自己的一次 stop——"账本行 = 内层先停的闭账序"不是口径，是这张时序的忠实转写；两张图（账 + 时序）对得上，观测面才算验收过。

#### 场景二：银行 AI 中台·多供应商计量接入验收——gen_ai 词位对齐账本（§11.5/§11.5.1 的机器版）

**业务现场**：AI 中台要接入第二家模型供应商。立项时承诺过"统一计量：所有供应商的 token 消耗进同一张看板、同一套账单"。到验收那天，供应商 A 的遥测键叫 `input_tokens`、B 的叫 `promptTokens`，看板聚不起来——"统一"停在 PPT 上。

**痛点**：跨供应商聚合的地基是**词位统一**（§11.5：Spring AI 的标签 key 与 OTel gen_ai 语义约定同词汇），但"对齐了没有"从来没被验过；更要命的是 §11.5.1 的警示——同名指标 `gen_ai.client.token.usage` 在 spec 里是 Histogram、框架注册的是 Counter，下游要分布时才发现仪器不对。

**落点**：一发探针出两张账：**词位账**（ChatModel 观测的低/高基数键逐个对照 gen_ai 词位）+ **meter 账**（同名指标判型 Counter-not-Histogram + 差值对账）。

**设计要点**：剧本第二轮带桩定用量（11/9，DefaultUsage 两参构造 total 按和补齐）与响应侧元数据（id/model/finishReason）——gen_ai 响应侧键族才有材料；per-call options 的 model 字段读成 `gen_ai.request.model` 标签与 contextual 名（多供应商"档位即路由目标"的行业手法，07 关同源）；meter 读数用 find+tag 过滤求和——首跑实抓的实证坑见判读要点 4。端点全文：

```java
// test/test171/controller/VocabGateController.java —— 场景二:多供应商统一计量的"词位对齐"验收。
// 验两件事:① span 面的 gen_ai 词位(Default Convention 落出的键名与 §11.5/§11.5.1 的语义约定逐一对齐);
// ② meter 面的仪器型别(同名指标是 Counter 不是 Histogram——下游要分布前先在源头判型)。
package test.test171.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test171.service.AcceptanceChecks;
import test.test171.service.ProbeRunner;
import test.test171.service.ProbeRunner.ProbeResult;

@RestController
@RequestMapping("/test171/vocab")
public class VocabGateController {

    private final ProbeRunner probeRunner;

    private final AcceptanceChecks checks;

    public VocabGateController(ProbeRunner probeRunner, AcceptanceChecks checks) {
        this.probeRunner = probeRunner;
        this.checks = checks;
    }

    /** 词位对齐验收:差值口径读 meter(请求前快照 - 请求后快照),词位账从探针事实切片里取 */
    @GetMapping("/run")
    public Mono<Map<String, Object>> run() {
        return Mono.fromCallable(() -> {
            // 读数前快照:差值 = 本轮探针的新增(Counter 累计语义的抵消项);三档一次取齐,中途错位对不上号。
            // 读法是 find+tag 过滤求和而非 counter() 直取——2.0.0 的"无用量"轮带默认 EmptyUsage 也注册
            // meter(恒 0 序列),counter() 单发会自己造出一条永不被增的孤立序列,读数恒 0(首跑实抓)
            long inputBefore = this.checks.usageSum("input");
            long outputBefore = this.checks.usageSum("output");
            long totalBefore = this.checks.usageSum("total");
            ProbeResult probe = this.probeRunner.run(ProbeRunner.QUESTION);
            AcceptanceChecks.VocabReport vocab = this.checks.vocab(probe);
            // 差值读数:long 化都是整数(token 计数天然整数),剧本定死 11/9/20(DefaultUsage 两参补 total)
            long inputDelta = this.checks.usageSum("input") - inputBefore;
            long outputDelta = this.checks.usageSum("output") - outputBefore;
            long totalDelta = this.checks.usageSum("total") - totalBefore;
            // total 用"和式"判而不是硬编码 20:换剧本数字断言依然成立,断言盯关系不盯数值
            boolean deltaMatchesScript = inputDelta == 11 && outputDelta == 9
                    && totalDelta == inputDelta + outputDelta;
            AcceptanceChecks.MeterAudit meter = this.checks.meterAudit();
            Map<String, Object> meterBody = new LinkedHashMap<>();
            meterBody.put("counterExists", meter.counterExists());
            meterBody.put("histogramPresent", meter.histogramPresent());
            meterBody.put("tokenTypes", meter.tokenTypes());
            meterBody.put("deltaInputTokens", inputDelta);
            meterBody.put("deltaOutputTokens", outputDelta);
            meterBody.put("deltaTotalTokens", totalDelta);
            meterBody.put("deltaMatchesScript", deltaMatchesScript);
            boolean pass = vocab.aligned() && deltaMatchesScript && meter.counterExists() && !meter.histogramPresent();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("requestSideKeys", vocab.requestSide());
            body.put("responseSideKeys", vocab.responseSide());
            body.put("contextualName", vocab.contextualName());
            body.put("vocabAligned", vocab.aligned());
            body.put("meterAudit", meterBody);
            body.put("verdict", pass ? "PASS" : "BLOCK");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test171/vocab/run"
```

预期输出（全部字段逐字节可复现）：

```text
{"requestSideKeys":{"gen_ai.operation.name":"chat","gen_ai.system":"fake","gen_ai.request.model":"gateway-tier-a"},"responseSideKeys":{"gen_ai.response.model":"stub-v4","gen_ai.response.finish_reasons":"[\"STOP\"]","gen_ai.response.id":"resp-stub-001","gen_ai.usage.input_tokens":"11","gen_ai.usage.output_tokens":"9","gen_ai.usage.total_tokens":"20"},"contextualName":"chat gateway-tier-a","vocabAligned":true,"meterAudit":{"counterExists":true,"histogramPresent":false,"tokenTypes":["input","output","total"],"deltaInputTokens":11,"deltaOutputTokens":9,"deltaTotalTokens":20,"deltaMatchesScript":true},"verdict":"PASS"}
```

判读要点：

1. **请求侧/响应侧两段键族**（§11.5 两张键表各自的行业投影）：`requestSideKeys` 三个键 = LowCardinalityKeyNames 的请求段（`gen_ai.operation.name=chat`、`gen_ai.system=fake`、`gen_ai.request.model=gateway-tier-a`）；`responseSideKeys` 六个键 = 响应/用量段（`gen_ai.response.model`/`finish_reasons`/`id` + `gen_ai.usage.input/output/total_tokens`）。每个键名都来自 §11.5 实证的 KeyNames 枚举（落出的 key 是 gen_ai 词汇，`sources` 实证 `AiObservationAttributes` 常量表）——**"跨供应商聚合"的词位地基，验收单上逐键在场**；
2. **`contextualName=chat gateway-tier-a`**：§11.2 表"contextual 名"列的机器版——Default Convention 用 operationType + model 拼 contextual 名，档位路由的观测面由此可读；
3. **meter 判型**（§11.5.1"同名字不同仪器"的机器版）：`counterExists=true, histogramPresent=false`——框架注册的同名指标是 **Counter 不是 Histogram**，下游要 P95/分布看板前先在源头判型（判型不过就自建 `DistributionSummary` 挂自有前缀，别复用这个名字）；`tokenTypes=[input,output,total]`（排序去重）与差值 `11/9/20` 三档对上剧本；
4. **首跑实抓的实证坑（比 07 关的读数坑更深一层的根因）**：2.0.0 的 `ChatResponseMetadata`/`EmbeddingResponseMetadata` 默认带 **`EmptyUsage`**（sources 实证，字段初始化 `new EmptyUsage()`）——"无用量"的轮次（工具轮）与嵌入观测照样注册 meter，恒 0 序列与真值序列**同名不同标签组合**并存。`meters.counter(name, tag, value)` 单发读数会自己造出一条永不被增的孤立序列——首跑的差值就是这么读成 0 的；正解 = `find(name).tag(type).counters()` 过滤后**求和**（07 关"同名 meter 多套标签组合"实证的根因深化）。计量验收单把这条写成判据，比事故后再学便宜得多。

#### 场景三：医疗 AI 平台·内容出域合规验收——九键默认态账本（§11.3 的机器版）

**业务现场**：互联网医院平台的合规审计条款写着："Agent 诊疗助手的 prompt、患者主诉、工具查询参数与结果，未经脱敏不得出请求边界"。审计员来查的第一句话是："**拿证据**。"平台方背出了 §11.3 的九个配置键默认全 false——审计员摇头："条文我知道，我要机器凭据。"

**痛点**：合规验收的困难不在"开关关没关"，而在三件事被混为一谈：**导出面**（内容键进没进 span 属性）、**直读面**（Context 对象里有没有原文）、**两层独立**（chat.client 与 chat 两层观测各管各的）。§11.6.2 的三层实证不落成账本，审计与研发就对不上话。

**落点**：一发探针出"两面三层"账：导出面（§11.3 九键门控的内容键——默认空）+ 直读面（工具参数与结果原文——无条件在场）+ 两层计数（chat.client=1、chat=2，互相独立）。

**设计要点**：工具事实快照同时存"参数/结果原文"（直读面）与"span 键名清单"（导出面）——同一个 Context 的两个面，一对照就是"开关门控的是导出，不是直读"的机器版；账本行只留低基数聚合值，原文只出现在直读面字段里（09 关账本纪律）。端点全文：

```java
// test/test171/controller/ContentGateController.java —— 场景三:内容开关合规面验收(§11.3 九键默认态)。
// 验三件事:① 导出面零内容键(include-content 默认 false,arguments/result 键不在);
// ② 直读面原文俱在(§11.6.2 实证:内容进 Context 对象无条件,开关门控的是导出);
// ③ 两层独立(chat.client 与 chat 各自成观测,§11.3 细节 1)。
package test.test171.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test171.service.AcceptanceChecks;
import test.test171.service.ProbeRunner;
import test.test171.service.ProbeRunner.ProbeResult;

@RestController
@RequestMapping("/test171/content")
public class ContentGateController {

    private final ProbeRunner probeRunner;

    private final AcceptanceChecks checks;

    public ContentGateController(ProbeRunner probeRunner, AcceptanceChecks checks) {
        this.probeRunner = probeRunner;
        this.checks = checks;
    }

    /** 内容合规面账本:导出面(键名清单)/直读面(原文)/两层计数一次出齐——验收单自己会说话 */
    @GetMapping("/run")
    public Mono<Map<String, Object>> run() {
        return Mono.fromCallable(() -> {
            ProbeResult probe = this.probeRunner.run(ProbeRunner.QUESTION);
            AcceptanceChecks.ContentReport report = this.checks.content(probe);
            Map<String, Object> exported = new LinkedHashMap<>();
            exported.put("contentKeysInSpan", report.contentKeysInSpan());
            exported.put("structuralKeysInSpan", report.structuralKeysInSpan());
            Map<String, Object> directRead = new LinkedHashMap<>();
            directRead.put("toolArguments", report.toolArguments());
            directRead.put("toolResult", report.toolResult());
            Map<String, Object> twoLayers = new LinkedHashMap<>();
            twoLayers.put("chatClientCount", report.chatClientCount());
            twoLayers.put("chatModelCount", report.chatModelCount());
            twoLayers.put("independent", report.chatClientCount() == 1 && report.chatModelCount() == 2);
            boolean pass = report.contentKeysInSpan().isEmpty()
                    && report.toolArguments() != null && report.toolResult() != null
                    && report.chatClientCount() == 1 && report.chatModelCount() == 2;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("exportedSurface", exported);
            body.put("directReadSurface", directRead);
            body.put("twoLayers", twoLayers);
            body.put("verdict", pass ? "PASS" : "BLOCK");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test171/content/run"
```

预期输出（全部字段逐字节可复现）：

```text
{"exportedSurface":{"contentKeysInSpan":[],"structuralKeysInSpan":["spring.ai.tool.call.id","spring.ai.tool.definition.description","spring.ai.tool.definition.schema"]},"directReadSurface":{"toolArguments":"{\"ticketId\":\"WO-7301\",\"priority\":\"P1\"}","toolResult":"\"工单 WO-7301 已派发：优先级 P1，已锁定打印线工位。\""},"twoLayers":{"chatClientCount":1,"chatModelCount":2,"independent":true},"verdict":"PASS"}
```

判读要点：

1. **导出面 `contentKeysInSpan=[]`**：`spring.ai.tool.call.arguments/result` 两个内容键不在——§11.3"默认全 false 是合规设计"的机器版（这两个键由 `ToolCallingContentObservationFilter` 按开关追加，sources 实证）；yaml 里九键一个没写，账面自己证明"默认即合规"；
2. **`structuralKeysInSpan` 是九键之外的默认导出面**：`spring.ai.tool.call.id`/`definition.description`/`definition.schema` 三个键**默认就在**（Default Convention 的 highCardinality 无条件发，sources 实证）——工具的描述与入参 Schema 是高基数文本，**它们不归九键管**。合规审计别只盯九个开关：工具描述里若写了敏感示例，默认就出请求边界。这条是本 demo 实跑抓出的边界事实，§11.3 的九键清单之外要多看一眼；
3. **直读面原文俱在**：`toolArguments` 是工具收到的参数原文（`{"ticketId":"WO-7301","priority":"P1"}`）、`toolResult` 带引号是 DefaultToolCallResultConverter 对字符串返回值的 JSON 序列化形态（00 关实证）——§11.6.2 三层实证"内容进 Context 对象无条件、开关门控的是导出"的机器版：自研 Handler 直读不受任何开关影响，开关只管"出不出边界"；
4. **两层独立**（§11.3 细节 1）：`chatClientCount=1, chatModelCount=2`——chat.client 层观测与 chat 层观测各自成账，一轮工具往返在模型层记 2 条、客户端层压轴 1 条。两层互相独立不是推论，是两条各自在场的计数。

#### 场景四：连锁便利店·补货助手多租户标签验收——替换点验收单（§11.4 表第一行的机器版）

**业务现场**：连锁便利店的补货助手按门店租户化。总部平台团队给 ChatModel 观测加了 `tenant` 标签（自定义 Convention），好让成本与质量按门店归因。一周后财务对账发现各门店 token 数对不上总账——有人改 Convention 时把默认的 `gen_ai.request.model` 标签链重写了，默认键面被顶掉，按模型档位聚合的账单从此缺维度。

**痛点**：§11.4 替换点规则说"容器里放同类型 Bean 即替换"——但"替换"的验收标准是什么？两件事必须同时成立：**新标签在场** + **默认标签不丢**（§11.8 自查清单用例 5 的原话）。缺一张两查合一的验收单，换装事故要等对账才发现。

**落点**：装配时 `ObjectProvider.ifAvailable` 换装（OpenAiChatAutoConfiguration L89 同款机制），验收端点一发探针对两查：`tenant` 标签在场且取值正确 + 默认 gen_ai 三键原值保真。

**设计要点**：Convention 继承 `DefaultChatModelObservationConvention`、`super` 先取默认四键再 `and` 追加一行——"替换不等于重造"写在代码结构里；换装动作发生在装配期（`ifAvailable` 的语义就是"有则替换"），端点只验收不换装——装配层的事装配层做，验收层只看结果。端点全文：

```java
// test/test171/controller/SwapGateController.java —— 场景四:装配层替换点验收(§11.4 表第一行)。
// TenantChatModelConvention Bean 已在装配时被 ifAvailable 换上;本端点验收"换装生效 + 默认标签不丢"
// (§11.8 用例 5 的机器版):换 Convention 是"加标签",不是"重造键面"。
package test.test171.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test171.service.AcceptanceChecks;
import test.test171.service.ProbeRunner;
import test.test171.service.ProbeRunner.ProbeResult;

@RestController
@RequestMapping("/test171/swap")
public class SwapGateController {

    private final ProbeRunner probeRunner;

    private final AcceptanceChecks checks;

    public SwapGateController(ProbeRunner probeRunner, AcceptanceChecks checks) {
        this.probeRunner = probeRunner;
        this.checks = checks;
    }

    /** 换装验收单:租户标签在场 + 默认 gen_ai 三键原值保真——两样都成立才是"替换成功" */
    @GetMapping("/run")
    public Mono<Map<String, Object>> run() {
        return Mono.fromCallable(() -> {
            ProbeResult probe = this.probeRunner.run(ProbeRunner.QUESTION);
            AcceptanceChecks.SwapReport report = this.checks.swap(probe);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("mechanism", "ObjectProvider.ifAvailable 换装(OpenAiChatAutoConfiguration L89 同款)");
            body.put("observedTenantTag", report.tenantValue());
            body.put("defaultKeysIntact", report.defaultKeys());
            body.put("swapApplied", report.applied());
            body.put("verdict", report.applied() ? "PASS" : "BLOCK");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test171/swap/run"
```

预期输出（全部字段逐字节可复现）：

```text
{"mechanism":"ObjectProvider.ifAvailable 换装(OpenAiChatAutoConfiguration L89 同款)","observedTenantTag":"acme","defaultKeysIntact":{"gen_ai.operation.name":"chat","gen_ai.system":"fake","gen_ai.request.model":"gateway-tier-a"},"swapApplied":true,"verdict":"PASS"}
```

判读要点：

1. **`observedTenantTag=acme`**：自定义标签在场 = 换装生效；`defaultKeysIntact` 三键原值（chat/fake/gateway-tier-a）逐字保真 = 默认键面没被顶掉——§11.4 表第一行的两查合一验收；
2. **机制字段点名了装配依据**：`ObjectProvider.ifAvailable 换装` 与 OpenAiChatAutoConfiguration L89 同款——真实项目的供应商 starter 也是这么收 Convention Bean 的（04 关实证：按领域接口各自 `ifAvailable`，收不到就保持 Default）。demo 把机制照搬到手写装配里，验收口径与生产完全同构；
3. **类型纪律是换装的暗坑**（04 关事故③同款）：Convention Bean 的类型必须是 `ChatModelObservationConvention`——建成了别的类型，`ifAvailable` 静默不认（泛型不匹配），换装静默失效、验收单当场 BLOCK。类型写错的换装不会报错，只会让验收单替你报。

#### 场景五：电梯维保平台·派单业务审计补位——业务观测同树验收（§11.2 表读法的机器版）

**业务现场**：电梯维保平台的派单工具里有一个"工单锁定"业务段——锁定工位、预占工程师时段。业务方要在审计流水里看到这一段自己的行：耗时多少、哪条业务线。研发说："§11.2 七点清单里没有这个观测点。"业务方说："那就自己埋。"

**痛点**：自埋观测最常见的两个死法：一怕和框架观测"打架"（进了不同的账，对不上树）；二被 Handler 认领卡住（判名认领在 start 前踩 null，01 关实证）。补位观测能不能与框架观测**同树共账**，需要一个验收判据而不是一句"应该没问题"。

**落点**：§11.2 表读法（表里没有的按 01 关姿势自建）+ §11.5 前缀纪律（自有前缀不占 gen_ai 词位）+ 落账序嵌套判定（内层先停——BIZ 行夹在首轮 LLM 行与 TOOL 行之间 = 与框架观测同树）。

**设计要点**：业务观测用自建 `BizObservationContext` 子类（判型认领的前提）、键名用 `biz.*` 自有前缀（§11.5"自定义扩展属性一律用自有前缀"的纪律）、`observe(Supplier)` 收口（start/stop 配对，10 关悬线体检的同款纪律）；嵌套判定用账本行序号夹逼——同步链路"落账序 = 发生序"（09 关口径），序夹住了就是嵌套成立。端点全文：

```java
// test/test171/controller/BizObsController.java —— 场景五:业务观测补位验收(§11.2 表读法 + §11.7 任意层 Handler)。
// 表里没有的观测需求(工单锁定耗时)自建补位:验收"与框架观测同树(落账序嵌套)+ 低基数键可聚合
// + 自有前缀不占 gen_ai 词位(§11.5 纪律)"。
package test.test171.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test171.service.AcceptanceChecks;
import test.test171.service.ProbeRunner;
import test.test171.service.ProbeRunner.ProbeResult;

@RestController
@RequestMapping("/test171/bizobs")
public class BizObsController {

    private final ProbeRunner probeRunner;

    private final AcceptanceChecks checks;

    public BizObsController(ProbeRunner probeRunner, AcceptanceChecks checks) {
        this.probeRunner = probeRunner;
        this.checks = checks;
    }

    /** 补位验收单:BIZ 行夹在首轮 LLM 行与 TOOL 行之间 = 与框架观测同树;键面前缀 biz.* = 不占标准词位 */
    @GetMapping("/run")
    public Mono<Map<String, Object>> run() {
        return Mono.fromCallable(() -> {
            ProbeResult probe = this.probeRunner.run(ProbeRunner.QUESTION);
            AcceptanceChecks.BizReport report = this.checks.biz(probe);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("bizStage", report.stage());
            body.put("lowCardinalityKeys", report.low());
            body.put("nestedInsideTool", report.nestedInsideTool());
            body.put("nestedBy", "落账序:BIZ 行在首轮 LLM 行之后、TOOL 行之前(内层先停)");
            body.put("prefixDiscipline", "biz.* 自有前缀——不占 gen_ai 标准词位(§11.5 纪律)");
            body.put("verdict", report.nestedInsideTool() ? "PASS" : "BLOCK");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test171/bizobs/run"
```

预期输出（全部字段逐字节可复现）：

```text
{"bizStage":"派单锁定","lowCardinalityKeys":{"biz.line":"printer","biz.stage":"lock"},"nestedInsideTool":true,"nestedBy":"落账序:BIZ 行在首轮 LLM 行之后、TOOL 行之前(内层先停)","prefixDiscipline":"biz.* 自有前缀——不占 gen_ai 标准词位(§11.5 纪律)","verdict":"PASS"}
```

判读要点：

1. **`nestedInsideTool=true` 是嵌套判定的判据**：账本行序（内层先停）里 BIZ 行夹在首轮 LLM 行（3 号）之后、TOOL 行（7 号）之前——业务段活着工具观测的内部，与框架观测**同树**。"打架"的担忧就此终结：自埋观测与框架观测进同一支总线，落账序天然表达嵌套关系；
2. **`lowCardinalityKeys` 键序靠排序不靠容器**（`biz.line` 排在 `biz.stage` 前面是键名字典序，不是挂载序）：键值表是 `ConcurrentHashMap`，迭代序随哈希漂移——快照排序是响应体确定性的那一半（02 关坑②同款）；键值本身值域闭合（`biz.stage=lock`、`biz.line=printer`），过 04 关低基数四问；
3. **`prefixDiscipline` 是 §11.5 的纪律行**：`biz.*` 自有前缀不占 gen_ai 标准词位——自建业务观测与语义约定生态互通的前提是"各说各的前缀，标准词位不冒用"；
4. **判型认领是自建观测的隐形前置**：`BizObservationContext` 子类存在的原因——Handler 的 `supportsContext` 在 start 前被调用，判 `getName()` 会踩 null（01 关实证），`instanceof` 自建类型才是安全的认领姿势。自埋观测的第一行代码是建 Context 类型，不是调 `Observation.start`。

#### 场景六：政务一网通办·Agent 上线门禁——六查合卷（§11.8 自查清单的机器版）

**业务现场**：政务一网通办平台的 Agent 上线评审新增了硬条款：观测面六查合卷，全绿才放行。评审员不再收各团队的散项材料——只要一个端点，六道判卷一次出齐。

**痛点**：单查合格 ≠ 面合格。观测点全亮但词位没对齐（跨部门聚合废）、词位对齐但内容键漏出域（合规废）——散项验收的缝隙正是事故的住址。门禁的价值在**合卷**：六查一张单，任何一查红即整体红。

**落点**：场景一到五的五道判卷器 + meter 判型——同一套判卷器复用为门禁（门禁不另立标准，另立标准就会与单查口径漂移）。

**设计要点**：门禁端点自己跑一发探针再过六道判卷（复用 `AcceptanceChecks`，零新增判据）；六查次序固定、逐项布尔、合卷判 `PASS/BLOCK`——政务评审要的就是这种"一张单、六行、一个结论"的形态。端点全文：

```java
// test/test171/controller/FinalGateController.java —— 场景六:上线前结合面总验收门禁。
// 六查合卷:一发探针跑完,六道判卷器依次过,全绿才 PASS——"拿着 §11.2-11.8 这张全图做验收"的收口形态。
package test.test171.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test171.service.AcceptanceChecks;
import test.test171.service.ProbeRunner;
import test.test171.service.ProbeRunner.ProbeResult;

@RestController
@RequestMapping("/test171/gate")
public class FinalGateController {

    private final ProbeRunner probeRunner;

    private final AcceptanceChecks checks;

    public FinalGateController(ProbeRunner probeRunner, AcceptanceChecks checks) {
        this.probeRunner = probeRunner;
        this.checks = checks;
    }

    /** 总验收门禁:六查各出布尔,合卷判 PASS/BLOCK——任何一查不过,观测面带病投产 */
    @GetMapping("/run")
    public Mono<Map<String, Object>> run() {
        return Mono.fromCallable(() -> {
            ProbeResult probe = this.probeRunner.run(ProbeRunner.QUESTION);
            AcceptanceChecks.SurfaceReport surface = this.checks.surface(probe);
            AcceptanceChecks.VocabReport vocab = this.checks.vocab(probe);
            AcceptanceChecks.ContentReport content = this.checks.content(probe);
            AcceptanceChecks.SwapReport swap = this.checks.swap(probe);
            AcceptanceChecks.BizReport biz = this.checks.biz(probe);
            AcceptanceChecks.MeterAudit meter = this.checks.meterAudit();
            // 六查逐项判:各查的判据与单场景端点一字不差(同一套判卷器,门禁不另立标准)
            Map<String, Object> results = new LinkedHashMap<>();
            results.put("surfaceSixPointsLit", surface.sixPointsLit());
            results.put("vocabAligned", vocab.aligned());
            results.put("meterIsCounterNotHistogram", meter.counterExists() && !meter.histogramPresent());
            results.put("contentDefaultOffAndDirectRead", content.contentKeysInSpan().isEmpty()
                    && content.toolArguments() != null && content.toolResult() != null);
            results.put("swapTagsIntact", swap.applied());
            results.put("bizNested", biz.nestedInsideTool());
            boolean pass = results.values().stream().allMatch(value -> value.equals(Boolean.TRUE));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("checks", results);
            body.put("verdict", pass ? "PASS" : "BLOCK");
            return body;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
```

验证：

```bash
curl -s "http://localhost:$PORT/test171/gate/run"
```

预期输出（全部字段逐字节可复现）：

```text
{"checks":{"surfaceSixPointsLit":true,"vocabAligned":true,"meterIsCounterNotHistogram":true,"contentDefaultOffAndDirectRead":true,"swapTagsIntact":true,"bizNested":true},"verdict":"PASS"}
```

判读要点：

1. **六查各归本篇一节**：`surfaceSixPointsLit`=场景一（§11.2）、`vocabAligned`=场景二 span 面（§11.5）、`meterIsCounterNotHistogram`=场景二 meter 面（§11.5.1）、`contentDefaultOffAndDirectRead`=场景三（§11.3/§11.6.2）、`swapTagsIntact`=场景四（§11.4）、`bizNested`=场景五（§11.7）——门禁单就是本篇的结合面地图折叠成六行布尔；
2. **门禁与单查共用同一套判卷器**是这条 demo 的结构主张：另写一套"门禁专用判据"，三个月后它就会与单查口径漂移——政务评审与平台工程同理，门禁不立新标准，只装订已有标准；
3. **`verdict=PASS` 的含金量在确定性**：六查全部是"名字/计数/键值/布尔"判据，没有随机值参与——三次冷启动逐字一致意味着这张门禁单可以进 CI：观测面回归从此有机器门。

---

❓ **一问自查**：六个场景各自把结合面地图的哪一格钉成了机器证据？（判据：场景一 → §11.2 七点清单变账本，六点全亮 + ImageModel 如实 N/A，`stopOrder` 读出工具循环两轮迭代、检索按轮次重跑；场景二 → §11.5 词位字典逐键在场 + §11.5.1 同名不同仪器判型 Counter-not-Histogram，顺手抓出 `EmptyUsage` 默认在场让"无用量轮也注册 meter"的读数坑——计量读数必须 find+tag 过滤求和；场景三 → §11.3 九键默认态导出面为空 + 直读面原文俱在 + 两层独立，另抓出九键之外 `definition.description/schema` 默认就在导出面的边界事实；场景四 → §11.4 替换点两查合一，tenant 标签在场且默认 gen_ai 三键保真，类型写错 `ifAvailable` 静默不认；场景五 → §11.2 表读法自建补位，落账序夹逼证明同树嵌套，`biz.*` 前缀不占 gen_ai 词位；场景六 → 六查合卷一张单全绿 PASS，门禁复用单查判卷器不另立标准。一句话收束：**结合面验收 = 把 §11.2-11.8 的每一格变成验收单上的一行机器判据——地图管"有什么"，验收单管"在不在、对不对、合不合规"。**）


## 11.11 适用场景与不适用场景

**✅ 适用场景**：

- 动手前的"完整地图"核对——任何监控需求先到 11.2 七大观测点清单找对应 Context，表里没有的才自己埋业务观测；
- 成本治理方案设计——ChatModel 层标签字典的 USAGE 四件套（含缓存读/写 token）是框架原生的成本数据源；
- 判断"内容要不要上后端 span"——开关门控的是导出出口；本地自研 Handler 读 Context 无条件可用（11.6.2 三层实证）；
- 装配冲突排查——`@ConditionalOnMissingBean` 退位规则、`@Primary` 解 Convention 歧义、TracerPresent/NotPresent 双分支；
- 多租户/多环境标签规划——按 11.7 决策速查表选层：ChatClient 层 Convention 加会话/租户标签做多租户归因。

**❌ 不适用场景**：

- 混淆 `spring.ai.chat.client.observations.*` 与 `spring.ai.chat.observations.*`——两层观测、两套内容键，互相独立（11.3 细节 1）；
- 把默认全关的内容键直接开到生产——高基数 + 潜在敏感，先做 04 关脱敏再开；
- 表里没有的观测需求硬找框架点——如"模型排队时间"需按 01 关姿势自己埋业务观测；
- 手动把 Registry 塞给 ChatClient——自动装配的 Builder 已内置，观测开关在 classpath（actuator 在不在），不在代码；
- 凭 1.x 记忆猜 2.0.0 API——本篇全部结论以本地 jar javap/字节码实证为准（铁律 0），同名类签名可能完全不同。

## 11.12 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| 三层结构 | 埋点层（框架不可改）→ 装配层（Boot 自动装配）→ 消费层（你的 Handler/指标/trace） |
| 七大观测点 | ChatClient/ChatModel/Advisor/Tool/Embedding/Image/VectorStore，Context 跟能力 jar 走 |
| 九个配置键 | 内容键默认全 false 是合规设计；chat.client 与 chat 两层互相独立 |
| 六个 AutoConfiguration | 内置 Handler/Convention 按开关条件注册；Tracer 在场与否决定错误日志是否带 traceId |
| 标签字典 | 三套 KeyNames 枚举：低基数可聚合、高基数只进 trace；USAGE 四件套是成本金矿 |
| 替换点规则 | Convention 同类型 Bean 替换（必要时 @Primary）；Handler/Filter/Predicate @Bean 即挂 |
| 选型口诀 | 改标签找 Convention、拿数据找 Handler、改内容找 Filter、砍流量找 Predicate、保指标找 MeterFilter |

**合上书自测**（先答再翻回对答案）：

1. `spring.ai.chat.observations.log-prompt` 与 `spring.ai.chat.client.observations.log-prompt` 各控制哪一层？只开前者，ChatClient 层 span 上能看到 prompt 吗？（前者管 ChatModel 层、后者管 ChatClient 层，两层互相独立——只开前者时 ChatClient 层没有 prompt）
2. 内容键默认全 false 不是偷懒，是什么设计？打开前必须配套什么？（合规设计：内容是高基数 + 潜在敏感数据；先做 04 关脱敏再开）
3. `USAGE_INPUT_TOKENS` 这类枚举出自哪套 KeyNames？落标签是低基数还是高基数？对成本治理意味着什么？（`ChatModelObservationDocumentation`；高基数只进 trace；这是 Handler 从 `ChatResponse` usage 取数时的框架原生命名约定，对齐即可与生态工具互通）
4. classpath 里引一个 tracing bridge，错误日志就自动带 traceId——装配层的机制是什么？（`ChatObservationAutoConfiguration` 的 TracerPresent/TracerNotPresent 双分支：按依赖在场与否选带 `Tracer` 的 `ErrorLoggingObservationHandler` 构造）
5. 想替换默认 ChatModel Convention，动作是什么？为什么框架代码一行不用改？（容器放同类型 Convention Bean（必要时 `@Primary`）——自动装配 `@ConditionalOnMissingBean` 退位；埋点层只依赖 `ObservationRegistry` 一个接口，消费层替换框架零感知）
6. 你的 Handler 落出的标签为什么能被 OTel 生态的 Collector/看板直接识别？自定义扩展属性该用什么前缀？（KeyNames 枚举落出的标签 key 就是 gen_ai 语义约定词汇，跨框架/跨厂商统一；自定义用自有前缀如 `spring.ai.*`，不占标准词位）

**下一篇**：[教程 13-Observation可观测/12-综合实战：工业巡检Agent可观测闭环]——带着地图进入总装配，收尾成完整闭环。

## 变更史

- 2026-11-22：新增 §11.10「企业级应用场景」（13 夹批次第 12 棒，test171）：15 行行业速查总表（云服务托管 Agent 平台/银行 AI 中台/医疗 AI 平台/连锁便利店/电梯维保/政务一网通办/电信运营商/证券投研/航空公司客舱/高校科研计算/跨国零售/制造集团 RAG/短视频平台/智能手表健康助手 + 全行业两行——行业+落点组合与 00-10 篇场景节零重复，视角=结合面总验收）+ 6 场景 × test171 单 Boot 工程一次冷启按序 curl 全跑完（零真实 LLM——聊天桩只覆写 call(Prompt)〔javap 实证唯一 abstract〕+ getOptions() 返回 DefaultToolCallingChatOptions，观测包裹与 OpenAiChatModel sources 逐行同构并带 setObservationConvention 换装槽位；嵌入桩实现双 abstract call+embed(Document)，call 内观测包裹与 OpenAiEmbeddingModel sources L236-249 同构，dimensions() 覆写避免 default 的"Test String"探针嵌入）：①观测面验收单——§11.2 七点清单变机器账本，六点全亮 + ImageModel 如实 N/A，stopOrder 14 行实证工具循环两轮迭代每轮重走 QAA（检索按轮次重跑的结构事实）+ 1 张落账时序图；②词位对齐账本——gen_ai 请求/响应两侧键族逐键在场 + contextual 名 chat gateway-tier-a + meter 判型 Counter-not-Histogram + 差值 11/9/20 对账；③内容合规面账本——九键默认态导出面为空 + 直读面原文俱在 + chat.client/chat 两层独立（1+2）；④替换点验收单——ObjectProvider.ifAvailable 换装（OpenAiChatAutoConfiguration L89 同款）两查合一：tenant=acme 在场且默认 gen_ai 三键保真；⑤业务观测补位验收——落账序夹逼（BIZ 行夹在首轮 LLM 与 TOOL 之间）证明同树嵌套 + biz.* 自有前缀；⑥六查合卷门禁——复用单查判卷器全绿 PASS。四次冷启动（54880/54972/54990/55131）+ 同进程重复 curl 输出逐字节一致；18 个源码块 + 6 输出块与 /tmp/test171 盘上文件、实跑捕获程序化逐字节 diff 全 MATCH。**本批实证沉淀三条**：⑴ 2.0.0 的 ChatResponseMetadata/EmbeddingResponseMetadata 默认带 EmptyUsage——"无用量"轮次照样注册 meter（恒 0 序列），同名指标按标签组合裂变多条序列，meters.counter() 单发读数还会自己造孤立序列（首跑差值读成 0 实抓），正解 find+tag 过滤求和（07 关"同名 meter 多套标签"实证的根因深化）；⑵ DefaultToolCallingObservationConvention 的高基数键 spring.ai.tool.call.id/definition.description/definition.schema 默认就在导出面（九键之外），合规审计别只盯九个开关；⑶ EmbeddingModel.dimensions() default 会发 embed("Test String") 探针调用——不覆写则每次检索多一条 EMBEDDING 观测（首跑实抓嵌入行数翻倍）。**顺带实证修正本篇 3 处预存缺陷**：§11.2 表第 5 行 Embedding 观测点"getDimensions()"（EmbeddingModelObservationContext 无此方法，javap 全量核实）→ 改"Embedding.getOutput().length"；§11.6.6 观测点1 Handler `context.isStreaming()`（ChatClientObservationContext 只有 isStream()，isStreaming 编译不过）→ 改 isStream() 并同步日志文案；§11.5.1 对照表 `gen_ai.token.type=input\|output` 代码 span 内未转义竖线（GFM 计为列分隔符，表头 3 列此行 4 列，结构自检判据③命中）→ 按表格对齐修复。原 §11.10-11.11 顺移 §11.11-11.12（篇内 §11.10/§11.11 裸自引零处，全库三形态残留扫描零越界）；本篇原无变更史，篇尾补建。
