# vLLM 推理服务与 Spring AI 集成

> **定位**：本文是 [教程 15-架构师进阶/18-多模型协作与供应策略]「自建 vs 商用」决策的自建侧下钻：如何用 vLLM 部署自有推理服务，并通过 OpenAI 兼容 API 无缝接入 Spring AI。读者画像：正在做模型供应策略架构决策、或需要控制推理成本的架构师。前置阅读：[教程 11-企业级架构主干/13-模型路由与降级]、[教程 15-架构师进阶/18-多模型协作与供应策略]、[教程 11-企业级架构主干/08-成本治理与Token计量]。


## 1. 为什么 Java 架构师要懂 vLLM

自建推理不是"自己训模型"，而是**把开源权重（DeepSeek、Qwen、Llama）部署成自己的 API 服务**。它出现在架构师决策清单上的三个时机：

1. **成本拐点**：商用 API 月账单超过自建 GPU 折旧 + 运维成本（通常在高稳定负载下出现，典型拐点是日均千万 Token 级）
2. **数据合规**：金融/政企/医疗场景数据不能出域（呼应 [教程 11-企业级架构主干/07-多租户隔离与资源治理]）
3. **低延迟/定制**：需要 KV Cache 策略、量化版本、批参数的完全控制

vLLM 是当前事实标准推理引擎（SGLang、TensorRT-LLM 为替代品），核心优势是 **PagedAttention**（把 KV Cache 当操作系统页表管理，显存利用率大幅提升）与**连续批处理**（Continuous Batching，请求动态进出批次，不再等整批完成）。

「想深入 Prompt/KV Cache 原理？→ [教程 15-架构师进阶/02-Prompt缓存与KVCache]」

## 2. 部署拓扑：从单卡到 PD 分离

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    R["模型路由<br/>(OpenAiChatModel)"] --> LB["负载均衡 / K8s Service"]
    LB --> P["Prefill 实例<br/>(计算密集：处理新 Prompt)"]
    P -->|"KV Cache 传输"| D["Decode 实例<br/>(显存密集：逐 Token 生成)"]
    D -->|"OpenAI 兼容流式响应"| R
```

一次请求的完整环路：Spring AI 的模型路由把请求交给负载均衡，先到 **Prefill 实例**处理新 Prompt（计算密集），算好的 KV Cache 传输给 **Decode 实例**逐 Token 生成（显存密集）——这就是 PD 分离（Prefill/Decode 分开部署），生产推荐形态；生成结果以 OpenAI 兼容流式响应回到路由。应用层还挂着一条**降级链：自建 vLLM → 商用 API**——自建实例不可用时按链路溢出，保可用性。

**PD 分离的架构逻辑**：Prefill（首 Token 前的计算）吃算力，Decode（逐 Token 生成）吃显存带宽——两类负载特征相反，混部署互相拖累；分离后各自独立扩缩容。这与你学过的 [教程 11-企业级架构主干/01-微服务拆分与Agent部署]「按负载特征拆分」是同一条架构原则在 GPU 领域的投影。

## 3. 接入 Spring AI：OpenAI 兼容是关键

vLLM 暴露 OpenAI 兼容 API，因此 Spring AI 的 OpenAI starter 可以直接指向自建端点——**应用层代码零改动**，只换 base-url：

```yaml
spring:
  ai:
    openai:
      api-key: ${VLLM_API_KEY}           # vLLM 启动时设置的鉴权 Key
      base-url: ${VLLM_BASE_URL}         # 如 http://vllm-gateway.internal:8000
      chat:
        model: deepseek-r1-distill-qwen-32b   # vLLM 加载的模型名（2.0.0 扁平键；1.x 的 .options 中缀已废弃）
        temperature: 0.7
```

上面四个配置键的完整规格如下（铁律 0 实证：`OpenAiCommonProperties.CONFIG_PREFIX` 实测为 `"spring.ai.openai"`，`base-url`/`api-key` 挂在 `AbstractOpenAiProperties` 的 `getBaseUrl()/getApiKey()` 上；`chat.model`/`chat.temperature` 由 `OpenAiChatProperties`（`CONFIG_PREFIX = "spring.ai.openai.chat"`）的**直接字段**绑定，`getModel()/getTemperature()` 均 javap 实测——1.x 的 `chat.options.*` 嵌套老键只剩 `@Deprecated(forRemoval=true)` 兼容层，绑定后不被运行时消费，来源 spring-ai-autoconfigure-model-openai 2.0.0）：

| 配置键 | 类型 | 默认值 | 作用与约束 |
|--------|------|--------|-----------|
| `spring.ai.openai.base-url` | String | null（未配置即无端点，必填） | 推理服务根地址——接入自建 vLLM 只需把商用 API 地址换成本行 |
| `spring.ai.openai.api-key` | String | null（必填） | 鉴权 Key；vLLM 启动时设置的鉴权 Key，本地无鉴权时占位非空串即可 |
| `spring.ai.openai.chat.model` | String | `gpt-5-mini`（`OpenAiChatOptions` 构造器兜底 `DEFAULT_CHAT_MODEL`，源码实证） | 必须与 vLLM 已加载的模型名一致——不配即拿默认 `gpt-5-mini` 去请求，vLLM 直接报模型不存在 |
| `spring.ai.openai.chat.temperature` | Double | null（不发送该参数，用服务端默认采样温度） | 采样温度，请求级可被 `OpenAiChatOptions` 覆盖 |

```java
// Spring AI 2.0.0 —— 与调商用 API 完全同构
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/api/chat")
public class SelfHostedChatController {

    private final ChatClient chatClient;

    public SelfHostedChatController(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestBody ChatRequest req) {
        return this.chatClient.prompt()
                .user(req.message())
                .stream()
                .content();
    }

    public record ChatRequest(String message) {}
}
```

**这正是自建路线最大的工程红利**：模型路由层（[教程 11-企业级架构主干/13-模型路由与降级]）把「商用 API」和「自建 vLLM」抽象为同一种 OpenAI 兼容端点，降级链就是改一个 base-url 的事。

### 3.1 能力对齐：流式、工具调用、结构化输出在 vLLM 侧的支持度

OpenAI 兼容指的是**协议形状**兼容（同一套 endpoint 与请求/响应 JSON 结构），不等于**能力矩阵**兼容——商用 API 默认开启的能力，vLLM 很多要靠启动参数显式打开。接入前按这张表逐项核对（vLLM 侧启动参数以官方文档为准，版本间参数名与取值有差异）：

| 能力 | vLLM 侧条件 | 未满足时的应用侧表现 |
|------|-------------|----------------------|
| 流式文本（SSE，Server-Sent Events——流式响应的 HTTP 线格式） | 默认支持 | — |
| 工具调用 | 启动必须带 `--enable-auto-tool-choice --tool-call-parser <parser>`，且 parser 与模型的对话模板（chat template，模型厂商定义的多轮消息拼装格式）匹配：Hermes 格式模型配 `hermes`、Llama 3 配 `llama3_json`、Mistral 配 `mistral` 等 | Spring AI 照常发出 tools 字段，但 vLLM 不解析模型输出，`tool_calls` 结构不产生——表现为「模型看不见工具」，或助手消息里出现一段裸 JSON 文本 |
| 流式下的工具调用增量 | 部分版本仅非流式返回 `tool_calls`，流式支持随版本演进 | 流式对话里工具调用环节整段丢失 |
| 结构化输出 | `response_format` 的 `json_object`/`json_schema` 形态（较新版本的 structured outputs 特性；早期版本走 `guided_json` 等扩展字段，字段体系随版本演进） | `entity()` 解析失败，或格式漂移靠 `validateSchema()` 兜底才暴露 |
| 推理模型（DeepSeek-R1 类） | 启动带 `--reasoning-parser`，思考链才被拆进独立字段 | 思考链混进 content 正文，「答案」夹带大段推理文本 |

**「本地模型工具调用不生效」的头号根因就在第二行**：Spring AI 侧的 `.tools(...)` 注册、请求发出、响应解析全程照常（[教程 00-Agent基础与核心/03-工具调用]），问题出在 vLLM 默认不做工具调用解析。**切层判据**：先用 curl 直打 vLLM 的 `/v1/chat/completions` 带上 tools 数组——返回里有 `tool_calls` 结构是 Java 侧问题，只有普通文本则是 vLLM 启动参数问题（先实证后结论）。需要强制触发工具时，`OpenAiChatOptions` 有 `toolChoice` 可用（javap 实证 `getToolChoice()`，spring-ai-openai 2.0.0）。

推理模型还有一条容易踩的暗线：Spring AI 2.0.0 的 OpenAI 模块**原生读取响应里的 `reasoning_content`（DeepSeek 风格）与 `reasoning` 两个扩展字段**，放进 `AssistantMessage` 的 metadata、键名 `reasoningContent`（OpenAiChatModel.java 源码第 129/234/333 行实证）；多轮回传时按线格式 `reasoning_content` 自动回放（第 643-649 行）。前提是 vLLM 侧开了 reasoning-parser 把思考链解析成独立字段——没开的话，Spring AI 拿到的 content 里思考与答案混在一起，无从分离。

结构化输出的通道现状：`.entity(X.class)` + `useProviderStructuredOutput()` 的 provider 路径就是发 `response_format: json_schema`（源码第 1223 行实证），vLLM 较新版本支持该形态，可直接用；vLLM 专属字段（如 `guided_json`）也有正道——`OpenAiChatOptions.builder().extraBody(Map.of(...))`，源码第 879-887 行实证这些键值会以 additional body properties 合并进请求体，这正是 wrapper 给「OpenAI 兼容但非标准」字段留的官方通道。解析完整性由 `validateSchema()` 兜底。

「想深入 Spring AI 2.0.0 真实 API 形态？→ [教程 23-SpringAI2-API基准/02-Tool与Observation真实API]」

### 3.2 受限解码机制：structured_outputs 字段、后端选型与生产风险

§3.1 回答的是「通道」问题——`extraBody` 怎么把 vLLM 专属字段送进请求体；本节补引擎侧的另一半：vLLM 拿到字段之后发生什么。这套机制统称**受限解码**（constrained decoding，vLLM 新文档称 structured outputs——在生成的每一步 token 采样上套一层「合法 token 白名单掩码」的强制约束机制）：把 JSON Schema/正则编译成逐 token 的白名单，模型每吐一个 token 只能从白名单里挑。类比输入法的「限定候选词」模式：不管模型手多抖，打出来的字永远在词表内——**语法合法性由引擎强制兜底，不靠模型自觉**；但字段值合不合理、语义违不违规，它一概管不了（分工锚见本节末尾）。

**字段体系演进：guided_\* 散装字段收编为统一 structured_outputs**。请求字段的世代对照：

| 世代 | 请求字段 | 约束类型 |
|------|---------|---------|
| 旧（遗留，兼容但不再演进） | `guided_json` / `guided_regex` / `guided_choice` / `guided_grammar` | JSON 字符串 / 正则 / 枚举选项 / GBNF 文法（GGML BNF——llama.cpp 系的文法描述格式），各自一个散装字段 |
| 新（现行） | `structured_outputs` 单一对象字段 | 内含 `json` / `json_schema` / `regex` / `choice` / `grammar` 五类约束，与旧字段语义一一对应 |

（来源：[vLLM docs：Structured Outputs](https://docs.vllm.ai/en/latest/features/structured_outputs.html)——现行字段体系；[v0.6.6 版文档](https://docs.vllm.ai/en/v0.6.6/usage/structured_outputs.html)——旧字段时代的存档。）与 §3.1 的 `response_format: json_schema` 是什么关系：后者是 OpenAI 标准字段（`entity()` 的 provider 路径走它），`structured_outputs` 是 vLLM 侧超集通道——需要正则、枚举、GBNF 这类非标准约束时才动用。

**后端选型：掩码由谁编译**。掩码不是 vLLM 引擎亲自算的，而是插拔式**后端**（backend，把 schema 编译成 token 级掩码的独立组件）负责——这条演进线本身就是 §5.2 说的兼容面风险：

- v0.6.6 时代：outlines 与 lm-format-enforcer 双后端；
- xgrammar 随 v0.6.5 前后加盟，很快成为默认；
- v0.8.2 时代 xgrammar、guidance、outlines、lm-format-enforcer 四者并存；
- 最新文档只剩 **xgrammar（默认）**、**guidance**、**llguidance** 三者——outlines 与 lm-format-enforcer 已移除。

指定后端的启动参数：`--structured-outputs-config '{"backend": "xgrammar"}'`（参数名随版本核对 `vllm serve --help`）。选型判据一句话：**先看 schema 复杂度落在谁的兼容面里**——xgrammar 最快但只覆盖主流 JSON Schema 子集，遇到不支持的结构（部分正则方言、CFG 级复杂文法）会直接报错，此时切 guidance/llguidance（兼容面更宽、单步开销略高）。类比编译器选型：同一份源码，不同编译器支持的语言子集与优化水平不同——选后端就是给 schema 选编译器。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    REQ["带 structured_outputs 的请求"]
    SEL{"schema 落在谁<br/>的兼容面里？"}
    XG["xgrammar（默认）<br/>主流 JSON Schema 子集，最快"]
    LL["guidance / llguidance<br/>兼容面更宽"]
    CMP["schema 编译成 token 级掩码<br/>逐请求编译，产物可缓存"]
    DEC["解码循环：<br/>每步只放行掩码内 token"]
    OUT["输出：语法层保证合法"]
    REQ --> SEL
    SEL -->|"覆盖"| XG
    SEL -->|"不支持的结构"| LL
    XG --> CMP
    LL --> CMP
    CMP --> DEC
    DEC --> OUT
    style REQ fill:#dff,color:#036
    style OUT fill:#dfd,color:#060
```

**性能代价：掩码不是免费的**。三个工程事实决定你要不要为结构化输出单独算容量账：

1. **后端换代差距可达数倍**：XGrammar 相对 outlines 时代最高约 5× TPOT（Time Per Output Token，每 Token 生成时间——决定「每秒吐几个字」的指标，§4 有完整规格）改善（[BentoML：Structured Decoding in vLLM](https://www.bentoml.com/blog/structured-decoding-in-vllm-a-gentle-introduction)）。旧版本实例承接结构化流量，光升后端就可能白捡数倍吞吐。
2. **编译发生在请求路径上**：schema → 掩码的编译逐请求进行，产物按 schema 缓存复用——**每个请求 schema 都不同**等于让编译缓存形同虚设，TTFT（Time To First Token，首 Token 延迟）直接抬升。对策：收敛 schema 模板，一套业务复用有限几个 schema，禁止动态拼装。
3. **与 prefix caching 冲突**：编译产物与掩码解码状态会破坏前缀命中——[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §2.2] 的 `enable-prefix-caching` 红利在结构化流量上打折；高并发全结构化的实例池已出现过 KV cache（注意力层的上下文显存）爬满、吞吐从 30 掉到 20 tok/s 的已知 issue（[vllm #10081](https://github.com/vllm-project/vllm/issues/10081)、[vllm #15236](https://github.com/vllm-project/vllm/issues/15236)）。

什么时候该担心（判据表）：

| 场景特征 | 担心程度 | 对策 |
|---------|---------|------|
| 低 QPS、短输出的偶发表单抽取 | 不担心——掩码开销淹没在排队与网络延迟里 | 无 |
| schema 逐请求不同 | 担心 TTFT——编译缓存持续失效 | 收敛为有限 schema 集合复用 |
| 高并发全部带 schema + 长输出 | 最担心——KV cache 爬满、吞吐塌陷 | 结构化流量分独立实例池；容量按非结构化基线打折（§4 三笔账照算） |
| 整篇长文套全量正则约束 | 担心掩码开销随长度累积 | 能用 `json_schema` 精确圈定字段，就别全文正则 |

**Spring AI 侧衔接：没有一等 API，全走 extraBody 通道**（本节唯一 jar 实证部分）。javap 实证（spring-ai-openai 2.0.0）：`OpenAiChatOptions.getExtraBody()` 返回 `Map<String, Object>`；builder 侧 `extraBody(Map<String, Object>)` 定义在 `OpenAiChatOptions$AbstractBuilder` 上，返回泛型 `B` 支持链式调用。`OpenAiChatModel` 源码把 `extraBody` 逐键转 `JsonValue` 合并进 `additionalBodyProperties`（第 879-887 行，§3.1 已引实证）。**结论：Spring AI 2.0 对受限解码没有一等 API**——`entity()` + `useProviderStructuredOutput()` 的 provider 路径发的是标准 `response_format`（§3.1），而 `structured_outputs` / 旧 `guided_*` 这类引擎扩展字段全部经 `extraBody` 通道发送，用法 §3.1 已给、不重讲；从旧字段迁到新字段体系，只是 Map 里的键名换成 `structured_outputs`、值换成对应的约束对象。

分工锚（本节管机制与参数，语义层在别处）：

- [教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §3.2] 点破的误区在语义侧：受限解码只保语法合法，治不了「字段值质量差、选错工具」，别拿它当量化劣化的遮羞布；
- [教程 11-企业级架构主干/16-输入输出护栏与内容审核] 的三档判定（PASS/FLAG/REJECT）在合规侧：语法合法的 JSON 也可能是违规内容——输出闸与本节的语法强制是两道独立的闸。

常见误区（边界层，写请求前过一遍）：

- 「掩码会保证内容正确」——掩码只保证**语法**合法：字段名拼不错、括号必闭合，但字段值可以是幻觉，schema 本身写错（字段名与业务表对不上）也照样合法输出；
- 「`response_format` 与 `structured_outputs` 混着传」——两条约束通道叠加时行为随版本而变（以实测为准），一条请求只用一种通道，排查时少一个变量。

自查一问：全量请求都带 JSON Schema、输出上千 token 的生产池，吞吐比压测基线掉了三分之一——你会依次查哪三样？（方向：schema 是否逐请求不同、prefix caching 命中率、后端版本与启动参数。）

### 3.3 多模型混部：多 vLLM 实例的 Spring AI 装配形态

边缘机房常见形态：一台 8 卡机跑两个 vLLM 实例——32B 做主力推理，7B 承接意图分类、摘要这类轻任务，商用 API 兜底。路由怎么决策（按任务复杂度/成本/可用性分流）是 [教程 11-企业级架构主干/13-模型路由与降级] 的主题；这里回答 Spring AI 侧的**装配真相**：`spring.ai.openai.*` 是**单实例配置**——`OpenAiChatAutoConfiguration` 只产出一个 `OpenAiChatModel` Bean（`@ConditionalOnMissingBean`，自动装配源码实证），没有 MCP 那种 `connections.<name>` 命名多连接写法。多 vLLM 实例 = 自己建多个 Bean，可抄形态如下（全部 API 经 javap/源码实证）：

```java
// Spring AI 2.0.0 —— 学习态项目按包根规范放 config/（如 demo/demoXX/config/VllmFleetConfig.java）
import java.time.Duration;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class VllmFleetConfig {

    // 实例 A：32B 主力。不显式传 client 时，build() 内部会按 options 里的
    // baseUrl/apiKey 自动构建底层 OpenAIClientImpl（OpenAiChatModel.build 源码实证），
    // 所以多实例装配只需要「每个 Bean 的 options 各带各的 base-url」。
    @Bean
    public OpenAiChatModel vllmBigModel() {
        return OpenAiChatModel.builder()
            .options(OpenAiChatOptions.builder()
                .baseUrl("http://vllm-32b.internal:8000")   // 实例 A 的 vLLM 地址
                .apiKey("dummy")                            // vLLM 未开 --api-key 时该请求头被忽略
                .model("deepseek-r1-distill-qwen-32b")      // 与实例 A 实际加载的模型名逐字一致
                .timeout(Duration.ofSeconds(120))           // 与代理层/网关做三层超时对齐（20/01 §6 同一口径）
                .maxRetries(1)                              // 推理实例重试宜少：排队慢不是瞬时故障，重试会放大压力
                .build())
            .build();
    }

    // 实例 B：7B 轻量——同一个 builder 形态，只换 base-url 与 model 两个值。
    @Bean
    public OpenAiChatModel vllmSmallModel() {
        return OpenAiChatModel.builder()
            .options(OpenAiChatOptions.builder()
                .baseUrl("http://vllm-7b.internal:8000")
                .apiKey("dummy")
                .model("qwen2.5-7b-instruct")
                .build())
            .build();
    }
}
```

三条工程判据：

1. **用 `ChatClient.create(model)` 逐实例建门面**（javap 实证 `ChatClient.create(ChatModel)` 与 `builder(ChatModel)` 双形态）：`this.bigClient = ChatClient.create(vllmBigModel)`。starter 自动装配的默认 `ChatClient.Builder` 仍然存在，混部时别再用它——注入自建 Bean 以 `@Qualifier` 区分，否则两个实例容易被装配错配。
2. **自建 Bean 记得传 `observationRegistry`**（builder 有该方法，javap 实证）：漏了这条链就不产 gen_ai 指标，[教程 11-企业级架构主干/08-成本治理与Token计量] 的按模型成本归因会静默漏掉自建流量——这是混部成本账最常见的窟窿。
3. **降级链就是第三个同形态 Bean**：base-url 换回商用 API 地址——§3 开头「换一个 base-url 就是降级」的承诺，在装配层的落地就是这个样子。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    RT["模型路由器<br/>按任务特征选择"]
    RT --> CA["ChatClient A ← vllmBigModel Bean"]
    RT --> CS["ChatClient B ← vllmSmallModel Bean"]
    RT --> CF["ChatClient F ← 商用兜底 Bean"]
    CA -->|"复杂推理 / Agent 主循环"| VA["vLLM 实例 A<br/>32B 主力推理"]
    CS -->|"意图分类 / 摘要等轻任务"| VB["vLLM 实例 B<br/>7B 轻任务"]
    CF -->|"自建不可用时溢出"| G["商用 API"]
```

多 Bean 装配的自部署拓扑：模型路由器按任务特征把请求分给三个 ChatClient Bean——A（vllmBigModel）接边缘机房 8 卡机上的 32B 主力实例，跑复杂推理与 Agent 主循环；B（vllmSmallModel）接同机的 7B 实例，跑意图分类、摘要等轻任务；F（商用兜底）在自建实例不可用时溢出到商用 API。一套 8 卡机跑两个 vLLM 实例，大小模型各司其职。

本地开发与生产服务化的分工：单机体验、开发联调用 Ollama（[教程 20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成]），要生产吞吐才上 vLLM——两者同为 OpenAI 兼容端点，切换只是 base-url 的事。

## 4. 容量与成本测算（架构师必备）

自建决策必须算三笔账（示例为量级估算，实际以压测为准）：

| 参数 | 含义 | 量级参考 |
|------|------|----------|
| TTFT (Time To First Token) | 首 Token 延迟，Prefill 决定 | 单卡 32B 模型、4K 输入：约 1~3s |
| TPOT (Time Per Output Token) | 每 Token 生成时间，Decode 决定 | 约 20~50ms |
| 吞吐 | 总 Token/s，批处理决定 | 单卡（80GB）可达数千 Token/s |

**关键结论**：商用 API 按 Token 计费，自建按卡时计费。负载越平稳、越高频，自建单位成本越低；负载尖刺明显则自建浪费（卡闲着也在烧钱）——所以生产上主流是**混合编排**：基线流量走自建、溢出流量走商用 API（呼应 [教程 15-架构师进阶/18-多模型协作与供应策略 §边缘部署]）。

## 5. 常见坑

- **上下文长度≠免费**：长上下文吃 KV Cache 显存，并发数会骤降——上下文预算管理见 [教程 15-架构师进阶/00-上下文工程]
- **量化换质量**：INT8/INT4 量化省显存但伤推理质量，先在评测集上量化对比再上生产（评测方法见 [教程 15-架构师进阶/10-自我反思与Agent评估]）
- **流式背压**：vLLM 流式输出速度可能快于前端消费，WebFlux 侧要有背压策略「想深入？→ [教程 03-WebFlux与响应式编程/02-背压与流量控制]」

### 5.1 生产接入事故反查：症状 → 根因 → 第一动作

下面四个是自建接入最高频的线上形态。定位第一纪律：**先用 curl 直打 vLLM 复现，把 Spring AI 层剥离出去，再谈代码**（先实证后结论）。四个形态的共同点：症状出现在 Java 应用日志里，根因在 vLLM 启动参数或代理层，接入代码基本无罪。

| 症状 | 高概率根因 | 第一动作 |
|------|-----------|----------|
| 流式中途断线 / Connection reset——长回答必现、短回答偶现 | 反向代理读超时掐线：nginx `proxy_read_timeout` 默认 60s，SSE 两帧之间静默超过它即断；vLLM 侧排队慢、Prefill 长造成的静默期正好撞线 | ① 三层超时对齐：代理读超时 > vLLM 最坏 TTFT（P99 取值法见 [教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §2.2]）> Spring AI 侧 `timeout`（`OpenAiChatOptions.timeout`，javap 实证）；② 代理对 SSE 关闭响应缓冲（nginx 即 `proxy_buffering off`，别的代理各有对应开关）；③ 复现时 `curl -N` 直打 vLLM：同样断则往 vLLM/网络层查，不断则是代理层 |
| 首 Token 极慢：首个请求 30s 以上，之后恢复正常 | 模型冷启动：首请求触发权重加载；或 prefix cache 未热（[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §2.2] 的 `enable-prefix-caching` 未开、前缀不共享） | 就绪探针只探端口，会把流量打进「端口活了、权重没加载完」的冷实例——K8s readiness 判据要包含模型加载完成（[教程 20-AIInfra与推理部署/02-GPU调度与K8s部署]）；稳态后仍慢才归因容量（20/01 §4） |
| 偶发 400，同参数时好时坏 | prompt token 数 + max_tokens 超过启动参数 `--max-model-len`（模型上下文上限）；Spring AI 默认不发 max_tokens（null 不序列化——OpenAiChatModel.java 第 713 行 if 包裹实证），vLLM 兜底按剩余空间算，所以只在长 prompt 贴线时爆 | 先读 400 响应体：message 会写明上限与实际 token 数（措辞随版本可能不同，以实测为准）；应用侧在拼 prompt 前做 token 预算护栏——历史修剪/压缩前置（[教程 15-架构师进阶/00-上下文工程]） |
| 工具调用「失效」：模型把工具名当普通文本念 | 启动缺 `--enable-auto-tool-choice --tool-call-parser`，或 parser 与模型 chat template 不匹配 | §3.1 的 curl 判据先切层；确认 vLLM 侧能回 `tool_calls` 后，Spring AI 侧零改动 |

### 5.2 vLLM 版本升级的兼容面（升级前验证清单）

vLLM 迭代很快，升级不是换个版本号——三条兼容面决定你要验什么：

1. **启动参数变更面**：工具调用/推理解析/结构化输出相关参数历史上多次增删改（如早期 `guided_json` 字段体系向 structured outputs 演进、parser 名单扩容）。升级后先 `vllm serve --help` 与现网启动脚本逐项 diff——启动直接报错是良性失败，**旧参数被静默忽略**才是最危险的形态（以 vLLM 官方文档核对本版本参数清单）。
2. **OpenAI 兼容层行为面**：兼容层是 vLLM 对外契约，错误 message 措辞、`tool_calls` 的流式增量形态、usage 字段细节都可能版本间变化。Spring AI 的响应映射（如 §3.1 的 `reasoning_content` 读取）依赖这些行为——升级验证必须带流式、工具调用、结构化输出三类用例，缺一类就留一类盲区。
3. **模型格式与引擎面**：引擎换代（如 V1）对量化格式、chat template 的支持面会变——[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §3] 的量化准入评估集升级后要重跑，不能沿用旧结论。

升级前验证清单（可抄）：

1. 新版本 `--help` 与现网启动脚本 diff，逐项核对 §3.1 能力矩阵涉及的每个参数；
2. 起一个新版本灰度实例（金丝雀——新旧版本并行、小流量先行的发布手法），curl 冒烟四件套：流式文本 / 带 tools 的 `tool_calls` / `response_format` json_schema / 推理模型的 `reasoning_content`；
3. 基准集回归：[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §5] 的基准脚本在新实例重跑，TTFT/吞吐与旧版对照后再放量；
4. Spring AI 侧代码零改动、只换 base-url 打灰度实例——「应用层零改动」的承诺，升级时也要再验一次；
5. 回滚预案：旧版本实例保留到新版本观察期结束，分流能力直接复用 [教程 11-企业级架构主干/13-模型路由与降级] 的路由配置。

升级决策本身按 ADR 记录版本号、兼容面结论与回滚条件（[教程 21-架构决策与工程方法论/00-ADR架构决策记录]）。

## 适用场景

- 数据不能出域的金融/政企/医疗私有化部署——推理全程在自有 GPU 域内完成
- 日均千万 Token 级、负载平稳的高频调用——自建单位成本低于按 Token 计费
- 需要 KV Cache 策略、量化版本、批参数完全控制权的定制场景
- 混合编排里的基线流量档：自建 vLLM 承接基线，商用 API 承接溢出

## 不适用场景

- 负载尖刺明显且均值低——卡闲着也在烧钱，直接用商用 API
- 低 QPS 长尾应用——自建的运维成本（GPU 驱动/调度/压测）远超账单
- 追求极致低延迟（<200ms TTFT）的在线主路径——大 batch 推理引擎的调度哲学与此冲突

## 6. 小结

vLLM 自建的本质是把「模型供应」从采购问题变成架构问题：PD 分离对应微服务按负载拆分、OpenAI 兼容对应防腐层、混合编排对应降级链——全部是你已有的架构武器。GPU 调度与 K8s 部署实操见下一篇 [01-GPU调度与K8s部署]。

### 合上书自测

1. PD 分离为什么能提升整体效率？Prefill 与 Decode 各自的负载特征是什么？
2. Spring AI 接入自建 vLLM 时，应用层代码需要改动几处？关键配置键是哪两个？
3. 「成本拐点」通常在什么负载形态下出现？负载尖刺明显时为什么不建议自建？
4. 长上下文请求为什么会压低 vLLM 的并发能力？量化带来什么代价、上生产前必须做什么？
5. 「模型把工具名当普通文本念」的头号根因是什么？用哪条 curl 判据把 vLLM 侧与 Spring AI 侧切开定位？
6. `spring.ai.openai.*` 是单实例配置——两个 vLLM 实例混部时 Spring AI 侧怎么装配？自建多实例 Bean 时，观测归因最容易漏什么？
7. vLLM 的受限解码能保证什么、不能保证什么？结构化输出高并发场景最该提防的性能现象是什么，Spring AI 侧把这些引擎字段送出去的唯一通道是哪个？
