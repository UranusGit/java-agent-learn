# 消息模型与 ChatModel 内核

> **定位**：本篇潜到低层内核——消息五兄弟怎么构造、多模态内容怎么装、`ChatRequest` 的参数合并体系怎么运作、流式回调与 1.20+ 的异步/响应式长什么样，以及 1.21/1.22 文档站还没来得及讲的三套新抽象（决策模型 / 路由模型 / 批处理）。读者画像：已跑通 01 篇、想在低层获得完全控制力的开发者。前置阅读：[教程 27-LangChain4j框架/01-环境搭建与第一个AI服务]。所有签名以本地 `langchain4j-core:1.22.0` jar javap 实证为准。

## 1. 地图：低层内核的五站管线

01 篇说过 `chat(String)` 一行代码背后是完整管线。本篇把这条管线拆成五站，也是全篇的行进路线：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    A["① 消息层<br/>ChatMessage 五实现<br/>+ Content 多模态"] --> B["② 请求层<br/>ChatRequest<br/>= messages + parameters"]
    B --> C["③ 模型层<br/>ChatModel / StreamingChatModel<br/>doChat SPI 钩子"]
    C --> D["④ 响应层<br/>ChatResponse<br/>= aiMessage + metadata"]
    C -.流式.-> E["⑤ 事件层<br/>Handler 回调 /<br/>Flow.Publisher"]
    B --> F["1.21/1.22 新抽象<br/>决策模型 / 路由模型 / 批处理"]
    D --> F
```

**先立核心转念**：直觉告诉你"调模型 = 传一段文字"，但 1.22.0 的内核世界观是"**一切都是消息 + 参数两个维度**"——`ChatRequest` 只有 `messages` 与 `parameters` 两个字段（javap 实证），所有"散装"便利方法都是把糖打包进 parameters。理解了这个两维模型，参数覆盖、供应商参数、路由粘性这些机制全部迎刃而解。口诀：**"请求两字段，参数分两层。"**

## 2. 消息模型：五类消息与多模态内容

`ChatMessage` 接口只有一个方法 `type()`，五个实现类覆盖了对话的全部角色。先看类图——注意每个消息类携带的字段差异，这是选对构造器的依据：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
classDiagram
    direction LR
    class ChatMessage {
        <<interface>>
        +type() ChatMessageType
    }
    class UserMessage {
        +name() String
        +contents() List~Content~
        +singleText() String
        +attributes() Map
    }
    class AiMessage {
        +text() String
        +thinking() String
        +toolExecutionRequests() List~ToolExecutionRequest~
        +attributes() Map
    }
    class SystemMessage {
        +text() String
    }
    class ToolExecutionResultMessage {
        +id() String
        +toolName() String
        +text() String
        +isError() Boolean
    }
    class CustomMessage {
        +attributes() Map
    }
    class Content {
        <<interface>>
        +type() ContentType
    }
    ChatMessage <|.. UserMessage
    ChatMessage <|.. AiMessage
    ChatMessage <|.. SystemMessage
    ChatMessage <|.. ToolExecutionResultMessage
    ChatMessage <|.. CustomMessage
    UserMessage o-- Content
    ToolExecutionResultMessage o-- Content
```

五个角色各司其职：`UserMessage`（用户输入，可带 `name()` 署名与多模态 `contents`）、`AiMessage`（模型输出，可带 `thinking()` 思考文本与工具调用请求）、`SystemMessage`（系统人设）、`ToolExecutionResultMessage`（工具执行结果，04 篇主角）、`CustomMessage`（供应商自定义，1.22.0 仅 Ollama 支持）。

三个跨类的设计决策值得专门讲，因为它们影响你写的每一行业务代码：

1. **不可变**：消息字段全部 `private final`，构造时防御性拷贝（源码 `UserMessage.java`）——修改走 `toBuilder()`。好处是消息可以安全地跨线程、跨会话共享（记忆、日志、重放都依赖这一点）；
2. **`attributes()` 不发给模型**：三类消息都带属性 Map，它随 `ChatMemory` 持久化但不出现在请求体里——这是你给"框架侧元数据"（路由标记、租户标签、追踪 ID）留的合法车厢，05/07 篇会反复用到；
3. **多模态统一走 `Content`**：`TextContent` / `ImageContent` / `AudioContent` / `VideoContent` / `PdfFileContent` 五种实现，全部支持 URI 或 base64 两种来源；`ImageContent` 独有 `DetailLevel`（LOW/MEDIUM/HIGH/ULTRA_HIGH/AUTO 五值枚举，OpenAI 视觉参数）。

基础案例：手动组装消息列表，拿回完整 `ChatResponse`（而不是 `chat(String)` 的纯文本）：

```java
// src/main/java/demo/l4j/Step2Messages.java
package demo.l4j;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;

import java.util.List;

public class Step2Messages {

    public static void main(String[] args) {
        // LangChain4j 1.22.0：手动组装消息 = 完全控制对话历史
        List<ChatMessage> messages = List.of(
                SystemMessage.from("你是一位极简主义的技术顾问，回答不超过 30 个字"), // 人设
                AiMessage.from("好的，我会保持简短。"),          // 手工预置一轮历史（few-shot 常用手法）
                UserMessage.from("什么是向量数据库？"));          // 本轮提问

        ChatModel model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        var response = model.chat(messages);   // chat(List<ChatMessage>) 重载 → ChatResponse
        AiMessage ai = response.aiMessage();   // 完整产物都在：文本、用量、结束原因分开取
        System.out.println("文本: " + ai.text());
        System.out.println("输入Token: " + response.tokenUsage().inputTokenCount());
        System.out.println("结束原因: " + response.finishReason());
    }
}
```

**✅ 立即验证**：预期输出三行——`文本:` 一句 ≤30 字的中文、`输入Token:` 一个数字（约 40-60）、`结束原因: STOP`。注意与 01 篇的差别：这里的历史是**你手工拼的**——`AiMessage.from("好的…")` 就是自己伪造了一轮模型发言，这是 few-shot 提示的底层实现原理。失败排查：`finishReason` 是 `LENGTH` 说明输出被 maxOutputTokens 截断；`CONTENT_FILTER` 是供应商内容审查拦截。

经典案例：多模态消息 + `attributes` 元数据（**注意：图片输入需要支持视觉的模型**——deepseek-chat 不支持，示例以 gpt-4o-mini 级视觉模型为前提，代码本身与模型无关）：

```java
// src/main/java/demo/l4j/Step2Multimodal.java
package demo.l4j;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;

public class Step2Multimodal {

    public static void main(String[] args) {
        // 多模态 = 一个 UserMessage 携带多个 Content；文本与图片按序拼接
        UserMessage ask = UserMessage.from(
                TextContent.from("描述这张架构图的分层"),            // 指令在前
                // 图片URI（也支持 base64 重载）；from(String) 直接返回 ImageContent（无 builder）
                ImageContent.from("https://example.com/arch.png")
        );
        // 给框架侧打标（不发给模型，随记忆存储）：
        UserMessage tagged = ask.toBuilder()
                .attributes(java.util.Map.of("tenant", "demo-org")) // 租户/追踪标记的合法车厢
                .build();
        System.out.println("内容块数: " + tagged.contents().size());
        System.out.println("租户标记: " + tagged.attributes().get("tenant"));
        System.out.println("单文本? " + tagged.hasSingleText());  // false——图文混合
    }
}
```

**✅ 立即验证**：这个案例不调模型、纯本地断言，预期输出三行：`内容块数: 2`、`租户标记: demo-org`、`单文本? false`。它验证的是消息构造语义本身——真正的多模态调用请把 `tagged` 传给视觉模型的 `chat(List)`。失败排查：`hasSingleText()` 返回 true 说明 ImageContent 没挂上（检查构造重载是否误用了纯文本构造器）。

## 3. 请求、参数与响应：两字段模型与两层参数

`ChatRequest` 只有两个字段，但它的参数合并机制是内核最精巧的部分。先看分层：`ChatRequestParameters` 是通用参数接口（modelName/temperature/topP/maxOutputTokens/stopSequences/toolSpecifications/responseFormat…），`DefaultChatRequestParameters` 是唯一通用实现；供应商参数以**子类**扩展（`OpenAiChatRequestParameters extends DefaultChatRequestParameters`，新增 `maxCompletionTokens`/`logitBias`/`parallelToolCalls`/`seed`/`user`/`store`/`metadata`/`serviceTier`/`reasoningEffort`/`logprobs`/`customParameters` 等，1.22 又加了 `promptCacheKey` 与 `OpenAiPromptCacheOptions`——prompt 缓存的显式控制）。

合并的两个方法就是口诀"参数分两层"的机制本体：

- `overrideWith(that)`：**that 的非空值覆盖 this**——语义是"每请求参数覆盖模型默认参数"；
- 关键细节：当 `that` 是 `this` 的**更具体子类型**时（通用参数 + 供应商参数合并），委托反转成 `that.defaultedBy(this)`——**防止供应商特有字段在合并中被静默丢掉**。这是子类型化参数体系能安全运作的粘合点，源码 `DefaultChatRequestParameters` 101-131 行。

`ChatRequest.builder()` 上的散装方法（`temperature(...)`、`maxOutputTokens(...)` 等）只是糖：设了任何一个，就打包成 overrides 与已有 parameters 做 `overrideWith` 合并（源码 `ChatRequest` 构造器）。经典案例——用 DeepSeek 推理模型并接管思考内容：

```java
// src/main/java/demo/l4j/Step3Thinking.java
package demo.l4j;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.openai.OpenAiChatModel;

public class Step3Thinking {

    public static void main(String[] args) {
        // LangChain4j 1.22.0：thinking 是 AiMessage 的一等公民字段
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-reasoner")   // 推理模型：响应带 reasoning_content
                .returnThinking(true)             // 开关：把思考文本解析进 AiMessage.thinking()
                .build();

        var response = model.chat(UserMessage.from("9.11 和 9.9 哪个大？"));
        System.out.println("思考: " + response.aiMessage().thinking());  // 推理过程（截断展示即可）
        System.out.println("答案: " + response.aiMessage().text());
        System.out.println("结束原因: " + response.finishReason());
    }
}
```

**✅ 立即验证**：预期输出三行——`思考:` 是一段推理独白（只打前 100 字即可肉眼确认非空）、`答案:` 一句"9.9 更大"式结论、`结束原因: STOP`。想把思考**回发**给模型（多轮推理续链）用 `.sendThinking(true)`，默认字段名 `reasoning_content`（可自定义）。失败排查：`thinking()` 为 null——检查是否用了 `deepseek-reasoner` 而非 `deepseek-chat`（后者无思考输出），以及 `returnThinking(true)` 是否遗漏（默认 false 不解析）。

响应侧一张表说清：`ChatResponse` = `aiMessage()` + `metadata()`，便利 getter（`id()/modelName()/tokenUsage()/finishReason()`）全部委托 metadata；`TokenUsage` 有 `inputTokenCount()/outputTokenCount()/totalTokenCount()` 与静态 `sum(...)`（04 篇工具循环多轮聚合就用它）；`FinishReason` 是五值枚举 `STOP/LENGTH/TOOL_EXECUTION/CONTENT_FILTER/OTHER`。**与 Spring AI 对照**：Spring AI 的 `ChatGenerationMetadata.getFinishReason()` 返回 String，LangChain4j 是强类型枚举——迁移时注意枚举收窄；消息名也不同（`AiMessage`↔`AssistantMessage`、`ToolExecutionResultMessage`↔`ToolResponseMessage`），完整对照见 [教程 23-SpringAI2-API基准]。

## 4. 流式与异步：handler、Publisher、chatAsync 与线程模型

流式主 API 是回调式：`StreamingChatModel.chat(request, handler)`，`StreamingChatResponseHandler` 只有 `onCompleteResponse` 与 `onError` 两个抽象方法，其余全 default——按需覆盖即可：

| 回调 | 签名参数 | 引入 | 用途 |
|---|---|---|---|
| `onPartialResponse` | `String` | 1.0 | 文本 chunk（打字机） |
| `onPartialThinking` | `PartialThinking` | 1.2 | 思考 chunk（推理模型） |
| `onPartialToolCall` | `PartialToolCall` | 1.2 | 工具参数逐 token（04 篇） |
| `onCompleteToolCall` | `CompleteToolCall` | 1.0 | 单个工具调用拼装完成 |
| `onUnmappedRawEvent` | `Object` | 1.17 | **未被**上面类型化回调消费的裸 SSE 事件 |
| `onCompleteResponse` / `onError` | `ChatResponse` / `Throwable` | 抽象 | 必须实现 |

三个合同级细节：**① 带与不带 Context 的成对回调实现一个就行**（带 context 的默认实现委托给不带的）；**② 取消流只能在 `*WithContext` 回调里**——`context.streamingHandle().cancel()`，取消后连接关闭、不再有任何回调；**③ 回调跑在传输 I/O 线程上**——里面禁止阻塞和重活（见本节末线程模型表）。懒人工厂 `LambdaStreamingResponseHandler`（core 自带）提供 `onPartialResponse(Consumer)` / `onPartialResponseAndError(Consumer, Consumer)` 两步起步。

1.20 起 `StreamingChatModel` 另有 **Publisher 式**（`@Experimental`）：`Flow.Publisher<ChatModelStreamingEvent> chat(ChatRequest)`——JDK 自带响应式，不引 Reactor。它的合同要背三条：冷流（subscribe 才发请求，每次订阅一次新调用）；**背压不向模型传播**（LLM 响应无法节流，实现用有界缓冲转发，订阅者应大方 `request(Long.MAX_VALUE)`）；`Subscriber.onNext` 抛异常 = 流取消且不触发监听器（与 handler 式"回调异常转 onError 继续流"不同）。事件顺序固定：思考 → 文本 → 工具调用块 → 裸事件穿插 → **恰好一个** `CompleteResponse` 终态。

异步方向 `chatAsync` 族（`@Experimental`，1.20）同理：`CompletableFuture<ChatResponse>` 在**传输线程**上完成，后续 continuation 默认也在该线程——里面别干重活。供应商不支持异步时不会静默阻塞：`doChatAsync` 默认返回携带 `AsyncNotSupportedException` 的失败 future——**"不支持就大声失败"**是 1.20 起全框架的统一哲学。

线程模型一表收口（排障时回查）：

| 调用形态 | 阻塞性 | 回调/完成在哪个线程 |
|---|---|---|
| `chat(ChatRequest)` | 同步阻塞（含最多 2 次重试） | 调用线程 |
| `chatAsync(ChatRequest)` | 非阻塞 | 传输线程（`HttpClient-*` worker），禁阻塞 |
| `chat(request, handler)` | 非阻塞 | 传输 I/O 线程（读 SSE），禁阻塞 |
| Publisher 流 | 非阻塞冷流 | 传输线程；缓冲有界、背压不传播 |

**✅ 立即验证**（流式 + 思考双开）：

```java
// src/main/java/demo/l4j/Step4Stream.java
package demo.l4j;

import dev.langchain4j.model.LambdaStreamingResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

public class Step4Stream {

    public static void main(String[] args) throws InterruptedException {
        // LangChain4j 1.22.0：流式主 API = handler 回调
        var model = OpenAiStreamingChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-reasoner")
                .build();

        StringBuilder answer = new StringBuilder();
        model.chat("用两句话解释什么是 RAG", handler -> { /* 见下 */ });
        // 正确用法：handler 是 StreamingChatResponseHandler，用 Lambda 工厂最省事：
        var latch = new java.util.concurrent.CountDownLatch(1);
        model.chat("用两句话解释什么是 RAG",
                LambdaStreamingResponseHandler.onPartialResponseAndError(
                        chunk -> { answer.append(chunk); System.out.print(chunk); },   // 逐 token 打印
                        err -> { System.err.println("\n[错误] " + err.getMessage()); latch.countDown(); }));
        latch.await(); // 演示等待；生产用 CompletableFuture 包装 onComplete
    }
}
```

预期输出：控制台**逐段**打出两句话解释（不是一次性整段），无错误行。失败排查：一次性整段输出说明端点不支持 SSE 退化为整响应（供应商差异）；抛 `IllegalStateException` 指向 handler 已消费——`chat(request, handler)` 的一次调用只允许一个 handler。

## 5. 1.21/1.22 新抽象：决策模型、路由模型、批处理

三套 `@Experimental` 新抽象目前**文档站零覆盖**（本节是本地 jar 源码 + javap 的第一手结论），但它们精准踩中架构师的三个高频命题——分类判断、流量分发、成本折扣。先总览：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    REQ["一次请求"] --> RT{"RoutingChatModel<br/>路由：谁接这单？"}
    RT -->|simple| M1["小模型<br/>便宜快速"]
    RT -->|complex| M2["大模型<br/>贵但强"]
    DM["DecisionModel<br/>类型化问答+概率"] -->|选路依据| RT
    BC["BatchChatModel<br/>批量半价"] -.非实时任务.-> M2
```

**① 决策模型 `DecisionModel`**（1.21）：分类/路由/门控/评分专用抽象——一次输入 + 一组带名字的类型化问题，返回每个问题的**带概率的类型化答案**。问题三型：`YesNoQuestion`（text + yes/no 语义说明）、`ChoiceQuestion`（text + 选项表）、`ScaleQuestion`（text + 刻度）；答案带 `probability()`，且 javadoc 明确要求**概率必须来自模型输出分布、给不出就留空、不许编造**——因为调用方要拿它做阈值与升级逻辑（`YesNoAnswer.isYes(double threshold)`、`ChoiceAnswer.margin()/confidence()`）。OpenAI 实现打的是 `{baseUrl}/decisions` 端点（`OpenAiDecisionModel`）。它解决什么？——以前这类判断你要么用全文 chat + 自己解析，要么自己写 prompt 约束 JSON；现在是一个带校验（`InvalidDecisionResponseException`）的强类型契约。

**② 路由模型 `RoutingChatModel`**（1.21）：把"按请求特征分发到不同模型"做成了**一个能当普通 `ChatModel` 用的模型**——AI Services、RAG、agents 全兼容。最小形态：

```java
// LangChain4j 1.22.0（概念演示，双模型环境可运行）
ChatModel routed = RoutingChatModel.builder()
        .route("simple", "寒暄、短事实问答、简单查询", smallModel)   // 路由名 + 描述 + 模型
        .route("complex", "多步推理、代码、分析", largeModel)
        .router(new DecisionModelChatModelRouter(decisionModel))     // 用决策模型选路
        .defaultRoute("complex")                                     // 兜底路由
        .build();
```

三个机制细节是生产级要点：**路由名会写进 `AiMessage.attributes()`（键 `chat_model_route`）随 ChatMemory 持久化**——所以路由名必须稳定（改名等于历史错乱）；**工具调用循环粘住首次选中的路由**（带工具结果的续轮不再重新路由）；**能力过滤**——请求需要某能力（如 JSON schema）时只在声明该能力的路由里挑。这就是教程 11 夹"模型路由降级"主题在 LangChain4j 里的官方形态[`4`](https://docs.langchain4j.dev/tutorials/chat-and-language-models)，与 Spring AI 无内置路由抽象形成鲜明对照。

**③ 批处理 `BatchChatModel`**（1.22）：`submit(BatchRequest)` / `retrieve(batchId)` / `cancel(batchId)` / `list(pagination)` 四方法，`BatchState` 七态（PENDING/RUNNING/SUCCEEDED/FAILED/CANCELLED/EXPIRED/UNSPECIFIED）。设计动机是**非实时任务的成本折扣**（OpenAI Batch API 半价）。注意：1.22.0 里普通 `langchain4j-open-ai` **没有**实现，实现在 `langchain4j-open-ai-official`（beta 线）的 `OpenAiOfficialBatchChatModel`——双轨纪律在此再次生效。另有顺手的 `ModelCatalog`（`listModels()` 运行时查模型元数据）与 `ChatRequestOptions`（1.13 起，仅承载 `listenerAttributes` 调用级旁路属性，不发给模型）。

## 6. 原理速览：default 分层、SPI 钩子与异常体系

`ChatModel` 在 1.22.0 **全部方法都是 default，没有任何 abstract 方法**——供应商实现的入口是覆盖 `doChat(ChatRequest)`。但注意：`doChat` 也是 default，兜底实现是 `throw new RuntimeException("Not implemented")`（源码 `ChatModel.java`）——**忘记实现不会编译报错，只在运行时炸**。自己写供应商适配器时，这是第一条要自查的项。入口 default 方法干三件事：合并默认参数（`defaultRequestParameters().overrideWith(...)`）、分发监听器（`onRequest/onResponse/onError`）、下沉 `doChat`——模板方法模式长在接口上，这是它与 Spring AI（`call(Prompt)` 直接抽象）的风格分野。

调用链对应的异常体系（core `dev.langchain4j.exception` 包）也值得通读一遍：根 `LangChain4jException`，两大分支 `RetriableException`（可重试：超时/限流/内部错误）/ `NonRetriableException`（不可重试：鉴权/参数错误/模型不存在），叶子如 `RateLimitException` / `AuthenticationException` / `ContentFilteredException` / `ToolExecutionException`。open-ai 模块用 `ExceptionMapper` 把 HTTP 状态映射成语义异常——你的重试逻辑应该 catch 分支接口而不是具体类。

传输层还有一个可插拔点：HTTP 客户端 SPI（`langchain4j-http-client` 模块定义，JDK HttpClient 为默认实现，另有 OkHttp / Apache / Spring RestClient 变体），模型 builder 上 `.httpClientBuilder(...)` 挂接——09 篇讲供应商矩阵时展开。这里先记一个**排错要点**：1.22.0 的 JDK 客户端对 `http://` 明文地址也会发 HTTP/2 升级（h2c），自建 vLLM / LM Studio 等兼容端点若不认会直接挂——显式 `.version(HTTP_1_1)` 解围（1.23.0 起才改为 https 用 h2、http 用 h1.1）。

## 7. 企业级应用场景

前六节拆的是"内核怎么工作"，这一节把它装回行业现场。低层内核在企业里的场景气质可以三个词概括：**历史自管**（对话历史是你手里的数据，不是框架的）、**参数分层**（平台默认与租户/场景覆盖各占一层）、**流量分流**（哪个请求配哪个模型，是可以编程的决策）。下面先用一张速查表按行业对号入座，再给六个可照抄跑的基础 demo。

### 7.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇节号） |
|---|---|---|---|
| 金融保险 | 银行客服审计回放 | 合规要求整段对话（含工具轮）可重放，高层记忆收在框架手里拿不全 | §2 消息五家族手动重建历史（场景一） |
| 金融保险 | 推理模型思考留档 | `deepseek-reasoner` 的思考过程默认不解析，审计链缺一环 | §3 `returnThinking(true)` → `thinking()` |
| 金融保险 | 审批门控要"带概率的判断" | 自写 prompt 解析 JSON：无契约、无校验、概率语义靠自觉 | §5① DecisionModel 类型化问答 + `isYes(threshold)` |
| SaaS 企业服务 | 平台默认与租户覆盖并存 | 两层参数合并时怕丢供应商特有字段（`user`/`metadata`） | §3 `overrideWith`/`defaultedBy` 子类型委托（场景二） |
| SaaS 企业服务 | 租户成本归因与标记 | 业务标记不能发给模型，又要随会话存档出账 | §2 `attributes` 车厢 + §3 OpenAI 参数 `user`/`metadata` |
| SaaS 企业服务 | 租户级模型分流 | 大小流量共用一档模型，成本与限流双失控 | §5② RoutingChatModel + 路由名落 `chat_model_route`（场景四） |
| 电商零售 | 售后图文工单 | 视觉模型贵，纯文本工单也走视觉通道是纯浪费 | §2 Content 家族构造闸 + `hasSingleText` 分诊（场景三） |
| 电商零售 | 大促峰值成本 | 促销流量全部打到旗舰模型，账单与配额一起爆 | §5② 按请求特征分流 + `defaultRoute` 兜底 |
| 企业 IT 运维 | 私有网关接入 | 自研适配器忘覆盖 `doChat`：编译不报错、上线才炸 | §6 `doChat` SPI + 首次冒烟纪律（场景五） |
| 企业 IT 运维 | 限流/鉴权异常策略 | 429 与 401 一律重试或一律放弃，两个方向都错 | §6 Retriable/NonRetriable 分支接口 |
| 企业 IT 运维 | 明文兼容端点连不通 | vLLM/LM Studio 明文地址被 HTTP/2 升级（h2c）挂掉 | §6 HTTP 客户端 SPI 显式 `HTTP_1_1` |
| 在线教育 | 直播课 AI 助教打字机 | 整段返回学员等到走神，首 token 延迟定观感 | §4 StreamingChatModel handler 逐 token（场景六） |
| 在线教育 | 学员切屏止损 | 流还在后台跑，token 白烧 | §4 `*WithContext` 回调内 `streamingHandle().cancel()` |
| 内容媒体 | 夜间批量摘要 | 千篇文档逐条实时调用，成本没有折扣通道 | §5③ BatchChatModel `submit`/`retrieve` 半价通道 |
| 政务与公共部门 | 路由选型可查 | "这条回答出自哪个模型"要能随会话档案对账 | §5② `ROUTE_ATTRIBUTE` 随 `attributes` 持久化 |

速查表的用法：先按行业找到你的现场，落点列直接回正文对应节补机制细节；六个重点场景把其中最高频的五条落点做成了可运行 demo。

### 7.2 demo 工程约定（先建一次，六个场景共用）

工程形态照本夹惯例：**纯 Java main 工程**（非 Boot），包根 `test.test85`，BOM 锁版坐标照抄 01 篇 §2。本篇六场景里前五个是**确定性场景**（零 LLM 调用、零网络），预期输出是 /tmp 实跑的 stdout 原文；场景六是**真实 LLM 调用场景**——只做编译验证，预期输出给结构形态描述、以实际返回为准（不烧额度是硬线）。运行时 stderr 可能伴随三行 SLF4J no-op 提示（本工程未引日志实现所致），不进 stdout、不影响预期输出比对。

```
test85/                                   # /tmp 或任意空目录下建这一个工程
├── pom.xml                               # BOM 锁版 + open-ai 模块（低层内核全部 API 的来源）
└── src/main/java/test/test85/
    ├── Scene01AuditReplay.java           # 场景一 金融审计回放：消息五家族重建历史（实跑）
    ├── Scene02TenantParams.java          # 场景二 多租户两层参数合并 + attributes 车厢（实跑）
    ├── Scene03TicketGate.java            # 场景三 售后图文工单本地构造闸（实跑）
    ├── Scene04GatewayRouting.java        # 场景四 模型网关路由台账（实跑·零模型调用）
    ├── Scene05SmokeDoChat.java           # 场景五 自建适配冒烟 + 重试分支决策（实跑）
    └── Scene06StreamTicker.java          # 场景六 流式打字机（编译档·真实调用）
```

```xml
<!-- 需在 pom.xml 中添加依赖（工程全文）：坐标照抄 01 篇 §2，BOM 一把锁管稳定线与 beta 线 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test85</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- Java 21 编译目标，与本仓技术栈一致 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <!-- BOM 锁全家桶版本（坐标照抄 01 篇 §2）：稳定线与 beta 线一并锁定 -->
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
        <!-- OpenAI 集成模块：OpenAiChatModel/OpenAiStreamingChatModel/兼容端点接入（core 随其传递引入，
             本篇场景全部在低层内核，RoutingChatModel 等都在 core 里，AiServices 高层主模块本工程用不到） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-open-ai</artifactId>
        </dependency>
    </dependencies>
</project>
```

跑法（六个场景换类名即可）：`mvn compile exec:java -Dexec.mainClass=test.test85.Scene01AuditReplay`。

### 7.3 重点场景 × 基础 demo

**场景一：金融审计回放——历史自管的重建现场（金融保险）**

- **业务现场**：银行智能客服受审计合规约束，每次对话必须可重放——监管来查，要能把"用户问了什么、模型调了什么工具、最终答了什么"整段还原。审计库存的是"角色 + 文本"行，重放与续答时得把它们变回消息列表。
- **痛点**：高层 `AiServices` 的记忆收在框架手里，工具调用轮的中间态拿不全；自己发明字符串协议重建，又要维护一套解析两端。
- **落点**：§2 消息五家族——`SystemMessage`/`UserMessage`/`AiMessage`/`ToolExecutionResultMessage` 各归各位；工具结果行用 `from(ToolExecutionRequest, text)` 重载自动回填 id/name，审计链不断；消息不可变，重建结果可安全跨线程共享与入库存档。
- **设计要点**：`ToolExecutionRequest.builder()` 的 `id` 是供应商侧调用号，审计上必须与结果行对得上；只带工具调用、无文本的 AI 消息 `text()` 为 null，摘要按 `hasToolExecutionRequests()` 分流。

```java
package test.test85;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 场景01 金融审计回放：从留存的审计行重建完整对话（含工具调用轮）。
 * 业务：银行智能客服受审计合规约束，每次对话必须可重放——审计库存"角色+文本"行，
 * 回放/续答时用低层消息家族逐行重建。消息不可变（字段全 final + 防御性拷贝），
 * 重建后的列表可安全跨线程共享、入库存档。
 */
public class Scene01AuditReplay {

    public static void main(String[] args) {
        // 审计库存的"回放行"：每行 = [角色, 文本/工具名]。生产里来自数据库 audit_log 表，
        // 这里用内存 List 替身——重建逻辑与存储介质无关
        List<String[]> rows = List.of(
                new String[]{"SYSTEM", "你是银行客服助手，操作账户前必须调用工具核实身份"},
                new String[]{"USER", "帮我查一下尾号 8888 卡的最近一笔消费"},
                new String[]{"AI_TOOL_CALL", "queryLastTransaction"},
                new String[]{"TOOL_RESULT", "{\"amount\": 128.50, \"merchant\": \"地铁\"}"},
                new String[]{"AI", "您最近一笔消费是地铁乘车 128.50 元。"});

        List<ChatMessage> replayed = rebuild(rows); // 按行重建——五类消息各归各位
        System.out.println("重建消息条数 = " + replayed.size());
        for (int i = 0; i < replayed.size(); i++) {
            System.out.println((i + 1) + ". [" + replayed.get(i).type() + "] " + describe(replayed.get(i)));
        }
        // 审计关注点：这一轮里模型确实发起过工具调用（而不是模型幻觉作答）
        boolean calledTool = replayed.stream()
                .anyMatch(m -> m instanceof AiMessage ai && ai.hasToolExecutionRequests());
        System.out.println("含工具调用轮? " + calledTool);
    }

    /** 审计行 → 消息对象：这就是"对话历史自管"的全部工作量——一个 switch 把行翻译成五类消息 */
    private static List<ChatMessage> rebuild(List<String[]> rows) {
        List<ChatMessage> messages = new ArrayList<>();
        ToolExecutionRequest lastCall = null; // 记录最近的工具调用，供 TOOL_RESULT 行回填 id/name
        for (String[] row : rows) {
            switch (row[0]) {
                case "SYSTEM" -> messages.add(SystemMessage.from(row[1])); // 系统人设
                case "USER" -> messages.add(UserMessage.from(row[1]));     // 用户输入
                // AI 行携带工具调用请求：id 是供应商侧调用号，审计上必须与结果行对得上
                case "AI_TOOL_CALL" -> {
                    lastCall = ToolExecutionRequest.builder()
                            .id("call_audit_001").name(row[1]).arguments("{}").build();
                    messages.add(AiMessage.from(List.of(lastCall))); // 只带工具调用、无文本的 AI 消息
                }
                // 工具结果行用 from(ToolExecutionRequest, text) 重载——id/name 自动回填，审计链不断
                case "TOOL_RESULT" -> messages.add(ToolExecutionResultMessage.from(lastCall, row[1]));
                case "AI" -> messages.add(AiMessage.from(row[1])); // 模型最终回答
                default -> throw new IllegalArgumentException("未知审计行角色: " + row[0]);
            }
        }
        return messages;
    }

    /** 给审计员看的一行摘要：按消息类型取各自的字段 */
    private static String describe(ChatMessage m) {
        if (m instanceof SystemMessage sm) return sm.text();
        if (m instanceof UserMessage um) return um.singleText();
        if (m instanceof AiMessage ai) {
            // 只带工具调用的 AI 消息 text() 为 null——摘要改打工具名
            return ai.hasToolExecutionRequests()
                    ? "发起工具调用 " + ai.toolExecutionRequests().get(0).name() : ai.text();
        }
        if (m instanceof ToolExecutionResultMessage tr) return tr.toolName() + " → " + tr.text();
        return String.valueOf(m);
    }
}
```

**✅ 预期输出**（确定性实跑原文）：

```text
重建消息条数 = 5
1. [SYSTEM] 你是银行客服助手，操作账户前必须调用工具核实身份
2. [USER] 帮我查一下尾号 8888 卡的最近一笔消费
3. [AI] 发起工具调用 queryLastTransaction
4. [TOOL_EXECUTION_RESULT] queryLastTransaction → {"amount": 128.50, "merchant": "地铁"}
5. [AI] 您最近一笔消费是地铁乘车 128.50 元。
含工具调用轮? true
```

失败排查：第 4 行类型不是 `TOOL_EXECUTION_RESULT` 说明结果行没走 `from(ToolExecutionRequest, …)` 重载（id/name 没回填，审计链断了）；`AI` 行误用 `AiMessage.from(toolCall)` 会把最终回答挤丢。

**场景二：SaaS 多租户——两层参数合并与不发模型的"车厢"（SaaS 企业服务）**

- **业务现场**：多租户网关上跑着几十家租户——平台层给全局默认（模型名、采样参数），租户层按业务要求覆盖（风控租户要确定性输出），合并结果组装进每一次 `ChatRequest`；租户号与追踪 ID 要随会话存档，但绝不能发给模型。
- **痛点**：参数手写拼接容易把供应商特有字段（`user`/`metadata`）在合并中静默丢掉；业务标记乱塞进消息文本，既污染模型输入又没法按租户对账。
- **落点**：§3 两层参数——`overrideWith` 让覆盖层的非空值取胜，`that` 更具体时委托 `that.defaultedBy(this)` 保住供应商子类型；§2 `attributes` 车厢随 `ChatMemory` 持久化、不进请求体，与发给模型的供应商参数 `user`/`metadata` 形成对照。
- **设计要点**：合并产物仍是 `OpenAiChatRequestParameters`（强转后特有字段直取）；`attributes` 打印遍历序按键哈希排——`UserMessage` 构造期防御性拷贝，插入序不保留（实跑实证）。

```java
package test.test85;

import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景02 SaaS 多租户：平台默认参数 + 租户覆盖参数的两层合并；attributes 是不发模型的元数据车厢。
 * 业务：多租户网关——平台层给全局默认（模型名/采样参数），租户层按业务要求覆盖
 * （风控租户要确定性输出），合并结果组装进 ChatRequest；租户标记走消息 attributes。
 */
public class Scene02TenantParams {

    public static void main(String[] args) {
        // 第一层：平台网关的"全局默认"——所有租户共享的兜底参数（通用参数接口的默认实现）
        ChatRequestParameters platformDefaults = DefaultChatRequestParameters.builder()
                .modelName("deepseek-chat")     // 兜底模型：租户没特殊要求就它
                .temperature(0.7)               // 通用场景允许创造性
                .maxOutputTokens(1024)          // 出口预算上限
                .build();

        // 第二层：租户 42 的覆盖——风控场景要求确定性输出压低 temperature；
        // user/metadata 是 OpenAI 供应商参数子类才有的字段（通用接口上不存在）
        OpenAiChatRequestParameters tenantOverride = OpenAiChatRequestParameters.builder()
                .temperature(0.2)                            // 非空值将覆盖第一层
                .user("tenant-42")                           // OpenAI 侧用户归因字段
                .metadata(Map.of("costCenter", "risk-control")) // 成本中心：按租户出账
                .build();

        // 口诀机制本体：that 的非空值覆盖 this；that 是更具体子类型时委托 that.defaultedBy(this)
        // ——供应商特有字段（user/metadata）在合并中不会被静默丢掉
        ChatRequestParameters merged = platformDefaults.overrideWith(tenantOverride);

        System.out.println("合并后 modelName = " + merged.modelName());            // 默认层保留
        System.out.println("合并后 temperature = " + merged.temperature());        // 覆盖层取胜
        System.out.println("合并后 maxOutputTokens = " + merged.maxOutputTokens()); // 默认层保留
        // 供应商子类型完整保住——合并产物还是 OpenAiChatRequestParameters，特有字段可直取
        OpenAiChatRequestParameters openai = (OpenAiChatRequestParameters) merged;
        System.out.println("合并后 user = " + openai.user());
        System.out.println("合并后 metadata = " + openai.metadata());

        // 组装请求：租户标记挂消息 attributes（随 ChatMemory 持久化），不进 parameters、不发给模型
        // 注意：UserMessage 构造期对 attributes 防御性拷贝进哈希表——打印遍历序按键哈希排，插入序不保留
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("tenant", "tenant-42");
        attrs.put("traceId", "tr-9f31");
        UserMessage msg = UserMessage.builder()
                .addContent(TextContent.from("评估这笔跨境汇款的合规风险"))
                .attributes(attrs)
                .build();
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg))   // 正字段①：消息列表
                .parameters(merged)       // 正字段②：合并后的参数
                .build();

        System.out.println("请求消息条数 = " + request.messages().size());
        System.out.println("请求参数 temperature = " + request.parameters().temperature());
        System.out.println("消息车厢 attributes = " + msg.attributes() + "（只在框架侧，不进请求体）");
    }
}
```

**✅ 预期输出**（确定性实跑原文）：

```text
合并后 modelName = deepseek-chat
合并后 temperature = 0.2
合并后 maxOutputTokens = 1024
合并后 user = tenant-42
合并后 metadata = {costCenter=risk-control}
请求消息条数 = 1
请求参数 temperature = 0.2
消息车厢 attributes = {traceId=tr-9f31, tenant=tenant-42}（只在框架侧，不进请求体）
```

失败排查：`user`/`metadata` 打出 null 说明覆盖层用了通用 `DefaultChatRequestParameters`（供应商字段挂不上去）——必须用 `OpenAiChatRequestParameters.builder()`；`temperature` 还是 0.7 说明两层传反了（`base.overrideWith(tenant)` 才是"租户覆盖平台"）。

**场景三：电商售后——多模态工单的本地构造闸（电商零售）**

- **业务现场**：客服工单系统里，用户报"商品损坏"会附一张截图。调视觉模型之前，网关先在本地把消息构造好并做形态校验：内容块数、图文混合判定、档案挂载——纯文本工单走便宜通道，图文工单才放行给视觉模型。
- **痛点**：视觉模型按图计费且贵；没有构造闸，纯文本工单混进视觉通道就是白烧钱；工单号不挂进消息元数据，事后对不上账。
- **落点**：§2 Content 家族——`TextContent` + `ImageContent` 按序拼进一条 `UserMessage`；`hasSingleText()` 是图文/纯文本的分诊闸；`toBuilder().attributes(...)` 挂工单档案（不发模型）；`ImageContent.from(String, DetailLevel)` 直接返回成品（无 builder），档位给成本核算用。
- **设计要点**：本 demo 不调任何模型——构造闸的全部价值在"调模型之前"就完成校验；文本块可直取（`TextContent.text()`），给便宜通道的关键词分诊先用。

```java
package test.test85;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 场景03 电商售后：多模态工单的本地构造闸。
 * 业务：客服工单系统——用户上传损坏商品截图。调视觉模型之前，网关先在本地把消息
 * 构造好并做形态校验（内容块数/图文混合判定/档案挂载）：纯文本工单走便宜通道，
 * 图文工单才放行给视觉模型。本 demo 不调任何模型，验证的是构造语义本身。
 */
public class Scene03TicketGate {

    public static void main(String[] args) {
        // 工单消息：文本说明在前、图片证据在后——多模态 = 一个 UserMessage 携带多个 Content
        UserMessage ticket = UserMessage.from(
                TextContent.from("订单 A1234 收到的商品外壳开裂，请判断损坏程度"),
                // from(String, DetailLevel) 直接返回 ImageContent（无 builder）；
                // HIGH=高清细看，LOW=省 token 粗看（OpenAI 视觉参数）
                ImageContent.from("https://cdn.example.com/tickets/a1234.jpg",
                        ImageContent.DetailLevel.HIGH));

        System.out.println("内容块数 = " + ticket.contents().size());
        for (int i = 0; i < ticket.contents().size(); i++) {
            System.out.println("块" + i + " 类型 = " + ticket.contents().get(i).type());
        }
        // 网关闸门：hasSingleText()=false 才是图文工单，放行视觉通道；true 走纯文本便宜通道
        System.out.println("图文混合(走视觉通道)? " + !ticket.hasSingleText());
        // 图片块的细看档位——档位越高图看得越细，成本也越高（成本核算取这里）
        System.out.println("图片细看档位 = " + ((ImageContent) ticket.contents().get(1)).detailLevel());

        // attributes 车厢挂业务档案：工单号/渠道随会话记忆持久化，不发给模型
        // （UserMessage 构造期防御性拷贝进哈希表——打印遍历序按键哈希排，插入序不保留）
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("ticketId", "A1234");
        archive.put("channel", "app");
        UserMessage filed = ticket.toBuilder().attributes(archive).build(); // 不可变：改档走 toBuilder
        System.out.println("已挂工单档案 = " + filed.attributes());
        // 文本块可直取——给"便宜通道"预检用：先拿到工单描述做关键词分诊，不必先调模型
        TextContent text = (TextContent) filed.contents().get(0);
        System.out.println("文本可直取? " + text.type() + " → " + text.text());
    }
}
```

**✅ 预期输出**（确定性实跑原文）：

```text
内容块数 = 2
块0 类型 = TEXT
块1 类型 = IMAGE
图文混合(走视觉通道)? true
图片细看档位 = HIGH
已挂工单档案 = {channel=app, ticketId=A1234}
文本可直取? TEXT → 订单 A1234 收到的商品外壳开裂，请判断损坏程度
```

失败排查：`图文混合` 打出 false 说明 `ImageContent` 没挂上（检查是不是误用了纯文本构造器）；强转 `(TextContent)` 报 `ClassCastException` 说明块的顺序与你以为的相反——按 `type()` 判别，不要按位置猜。

**场景四：企业模型网关——路由台账与成本分流（SaaS 企业服务）**

- **业务现场**：平台团队治理模型成本：寒暄/短问答分流到便宜模型，多步推理留给大模型。分流逻辑要"能当普通 `ChatModel` 用"——上层 `AiServices`、RAG、agents 不感知分流的存在。
- **痛点**：自己写"if 复杂度 > X 就换模型"散落各处，没法统一兜底、没法随会话档案对账"这条回答出自哪个模型"。
- **落点**：§5② RoutingChatModel——`route(名字, 触发描述, 模型)` 建路由表、`defaultRoute` 兜底（拿不准走大模型，宁可贵不可错）、`router(new DecisionModelChatModelRouter(...))` 用决策模型选路；路由名写进 `AiMessage.attributes()` 的 `chat_model_route` 键随 `ChatMemory` 持久化，所以路由名必须稳定。本 demo 只搭"路由台账"（纯本地打印、零调用零 token）；真实选路要请求决策模型的 `{baseUrl}/decisions` 端点——供应商需支持该端点（DeepSeek 兼容端点没有），实际选路与回复形态以实际返回为准。
- **设计要点**：`routes()`/`defaultRoute()`/`ROUTE_ATTRIBUTE` 三个台账件让"分流配置"本身可检视——上线路评审先看台账，再谈真实选路。

```java
package test.test85;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.router.DecisionModelChatModelRouter;
import dev.langchain4j.model.chat.router.RoutingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiDecisionModel;

/**
 * 场景04 企业模型网关：RoutingChatModel 把"按请求特征分流"装进一个普通 ChatModel。
 * 业务：平台团队做成本治理——寒暄/短问答分流到便宜模型，多步推理留给大模型。
 * 本 demo 只搭"路由台账"（路由名/触发描述/兜底/持久化键），不发起任何模型调用；
 * 真实选路要请求决策模型（{baseUrl}/decisions 端点——供应商需支持该端点，DeepSeek
 * 兼容端点没有，实际选路与回复形态以实际返回为准）。
 */
public class Scene04GatewayRouting {

    public static void main(String[] args) {
        // 两档运力：小模型接简单流量（便宜快），大模型接复杂流量（贵但强）
        ChatModel small = openai("deepseek-chat");
        ChatModel large = openai("deepseek-reasoner");

        // 选路器 = 决策模型（正文 §5①）：把"这单归谁"变成一次类型化判定；
        // 注意 /decisions 端点是 OpenAI 官方形态，接兼容端点前先确认供应商支持
        OpenAiDecisionModel decisionModel = OpenAiDecisionModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        // 路由模型（正文 §5②）= 一个能当普通 ChatModel 用的分流器：AiServices/RAG/agents 全兼容
        RoutingChatModel routed = RoutingChatModel.builder()
                .route("simple", "寒暄、短事实问答、简单查询", small)   // 路由名 + 触发描述 + 模型
                .route("complex", "多步推理、代码生成、深度分析", large)
                .router(new DecisionModelChatModelRouter(decisionModel)) // 用决策模型选路
                .defaultRoute("complex") // 兜底：拿不准走大模型——宁可贵，不可错
                .build();

        // 台账四件套（纯本地打印，零调用零 token）：路由数/各路由/兜底/持久化键
        System.out.println("路由数 = " + routed.routes().size());
        for (int i = 0; i < routed.routes().size(); i++) {
            // ChatModelRoute.name() 路由名；descriptions() 触发描述表——给决策模型的判据
            System.out.println("路由" + i + " = " + routed.routes().get(i).name()
                    + " ← " + routed.routes().get(i).descriptions());
        }
        System.out.println("兜底路由 = " + routed.defaultRoute());
        // 路由名会写进 AiMessage.attributes() 的这个键、随 ChatMemory 持久化——路由名必须稳定（改名=历史错乱）
        System.out.println("路由标记持久化键 = " + RoutingChatModel.ROUTE_ATTRIBUTE);
    }

    /** OpenAI 兼容端点装配：build() 只做装配校验不触网——真正的调用发生在 chat()/决策时 */
    private static ChatModel openai(String modelName) {
        return OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName(modelName)
                .build();
    }
}
```

**✅ 预期输出**（确定性实跑原文——台账件全部本地生成，不含任何模型调用；真实选路时路由名落 `chat_model_route` 随会话存档，形态以实际返回为准）：

```text
路由数 = 2
路由0 = simple ← [寒暄、短事实问答、简单查询]
路由1 = complex ← [多步推理、代码生成、深度分析]
兜底路由 = complex
路由标记持久化键 = chat_model_route
```

失败排查：`apiKey` 为 null（环境变量没设）会在装配阶段报错——按 01 篇 §3 先配 `MODEL_API_KEY`；`routes()` 为空说明 `route(...)` 链没接上就 `build()` 了；改路由名等于历史错乱（旧档案按旧名存的）——路由名当数据库主键对待。

**场景五：私有网关接入——doChat 冒烟与重试分支（企业 IT 运维）**

- **业务现场**：平台要接自建 vLLM 网关，写一个自定义 `ChatModel` 适配器。上线前两条纪律：适配器的入口实现必须有冒烟验证；重试策略必须区分"可重试"与"不可重试"。
- **痛点**：1.22.0 的 `ChatModel` 全 default——忘覆盖 `doChat` **编译不报错，运行时才炸**（兜底实现就是 `throw RuntimeException("Not implemented")`）；重试逻辑 catch 具体异常类，供应商换一层包装就漏接。
- **落点**：§6 default 分层与 SPI 钩子——自定义适配器只覆盖 `doChat(ChatRequest)` 一个钩子，入口合并/监听器分发全部继承；§6 异常体系——`RetriableException`（超时/限流/内部错误）与 `NonRetriableException`（鉴权/参数错误）是两大分支接口，重试决策 catch 分支不 catch 具体类。
- **设计要点**：本 demo 全程零网络——桩模型替代真模型做冒烟（`ChatResponse.builder()` 拼固定响应），单测/冒烟/合同演示通吃；顺手记一个重载差异：`chat(String)` 只回文本，`chat(ChatMessage...)` 才回完整 `ChatResponse`。

```java
package test.test85;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;

/**
 * 场景05 自建模型适配冒烟：default 分层的两条铁律 + 异常分支决定重试策略（正文 §6）。
 * 业务：平台接自建 vLLM 网关，要写自定义 ChatModel 适配器。两条上线前纪律：
 * ① 忘覆盖 doChat 编译不报错、运行时才炸——首次冒烟必须真调一次；
 * ② 重试策略 catch 分支接口（Retriable/NonRetriable）而不是具体异常类。
 * 全程零网络：桩模型替代真模型做冒烟，一分钱 token 不花。
 */
public class Scene05SmokeDoChat {

    /** 反面教材：只 implements、不覆盖任何方法——编译器不报错，这是最阴的坑 */
    static class TrappedModel implements ChatModel { }

    /** 正面样板：自建网关适配器只覆盖 doChat 一个 SPI 钩子，入口/default 语义全部继承 */
    static final class GatewayEchoModel implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            // 桩实现：不真打模型，返回固定响应——单测/冒烟/合同演示通吃（零 token）
            // ChatResponse = aiMessage + metadata；便利 getter（tokenUsage 等）委托 metadata
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from("（网关桩响应）请求已收到"))
                    .metadata(ChatResponseMetadata.builder()
                            .id("stub-001")
                            .modelName("gateway-echo")
                            .tokenUsage(new TokenUsage(12, 8)) // 输入 12 / 输出 8（计费台账的原始数据）
                            .finishReason(FinishReason.STOP)
                            .build())
                    .build();
        }
    }

    public static void main(String[] args) {
        // ① 坑位冒烟：忘覆盖 doChat，第一通电话就暴露（而不是上线后用户报障）
        try {
            new TrappedModel().chat("ping"); // default chat → 组装请求 → default doChat 兜底
        } catch (RuntimeException e) {
            System.out.println("陷阱触发: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        // ② 正确形态：调用方照旧一行调用，终点是自家的 doChat。
        // 注意重载差异：chat(String) 只回文本，chat(ChatMessage...) 才回完整 ChatResponse（用量/结束原因）
        ChatResponse resp = new GatewayEchoModel().chat(UserMessage.from("ping"));
        System.out.println("桩响应文本 = " + resp.aiMessage().text());
        System.out.println("桩用量 in/out = " + resp.tokenUsage().inputTokenCount()
                + "/" + resp.tokenUsage().outputTokenCount());
        System.out.println("桩结束原因 = " + resp.finishReason());

        // ③ 重试决策按分支接口判：可重试的退避重试，不可重试的快失败转人工
        System.out.println("429 → " + decide(new RateLimitException("HTTP 429")));
        System.out.println("401 → " + decide(new AuthenticationException("HTTP 401")));
    }

    /** 分支接口而不是具体类：供应商适配层把 HTTP 状态映射成语义异常，这里只认语义 */
    private static String decide(Throwable e) {
        if (e instanceof RetriableException) {
            return "重试（指数退避，上限 2 次）"; // 超时/限流/内部错误——天然可能下次就好
        }
        if (e instanceof NonRetriableException) {
            return "快失败（告警转人工）"; // 鉴权/参数错误——重试一万次也一样
        }
        return "记录后人工研判"; // 不在语义体系内的未知异常
    }
}
```

**✅ 预期输出**（确定性实跑原文）：

```text
陷阱触发: RuntimeException: Not implemented
桩响应文本 = （网关桩响应）请求已收到
桩用量 in/out = 12/8
桩结束原因 = STOP
429 → 重试（指数退避，上限 2 次）
401 → 快失败（告警转人工）
```

失败排查：`chat(String)` 的返回值当 `ChatResponse` 用编译不过——便利重载只回文本，要完整响应走 `chat(UserMessage.from(...))`（本 demo 演示的正确形态）；`decide` 对 429 给出"快失败"说明把 `RateLimitException` catch 到了 `NonRetriableException` 分支——检查分支顺序与 `instanceof` 的对象。

**场景六：直播课打字机——流式回调与线程纪律（在线教育）**

- **业务现场**：直播课的 AI 助教要"打字机"体验——答案逐 token 推到学员屏幕，首 token 延迟决定观感；学员切走页面时流要能取消，token 不白烧。
- **痛点**：整段返回学员等到走神；回调里顺手查了数据库，连接读取被卡死——流式回调跑在传输 I/O 线程上，阻塞它等于掐断整条流。
- **落点**：§4 流式主 API——`StreamingChatModel.chat(request, handler)` 回调式，`StreamingChatResponseHandler` 只有 `onCompleteResponse`/`onError` 两个抽象方法（其余 default 按需覆盖）；线程模型表第 3 行：回调在传输 I/O 线程、禁阻塞；取消流的唯一合法入口在 `*WithContext` 回调内 `context.streamingHandle().cancel()`。
- **设计要点**：本场景是**真实 LLM 调用**（预期输出为形态描述档，不实跑取证）；demo 用匿名 handler 只覆盖需要的三个回调，逐 chunk 打印线程名现场取证"回调不在 main"；生产把 `onCompleteResponse` 包装成 `CompletableFuture` 接管线程。

```java
package test.test85;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

import java.util.concurrent.CountDownLatch;

/**
 * 场景06 在线教育打字机：流式回调逐 token 推给学员 + 回调线程纪律（正文 §4）。
 * 业务：直播课 AI 助教要"打字机"体验——首 token 延迟决定学员观感，必须流式；
 * 线程纪律：回调跑在传输 I/O 线程上，里面只做转发（推 SSE 给前端），
 * 查库/写库等重活交给自己的线程池——阻塞会把连接读取卡死。
 * 本场景为真实 LLM 调用场景：运行烧模型额度，预期输出见文档形态描述档。
 */
public class Scene06StreamTicker {

    public static void main(String[] args) throws InterruptedException {
        var model = OpenAiStreamingChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        var done = new CountDownLatch(1); // main 线程在终态处放行——流式回调本身不阻塞 main
        System.out.println("主线程 = " + Thread.currentThread().getName() + "，发起流式请求…");

        // 只覆盖需要的三个回调：onPartialResponse（打字机）+ 两个抽象终态（必须实现）
        model.chat("用两句话解释什么是 RAG", new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String token) {
                // 每个 chunk 都在传输 I/O 线程上执行——打印线程名现场取证"回调不在 main"
                System.out.print("[" + Thread.currentThread().getName() + "] " + token);
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                // 终态：完整 ChatResponse 到手（用量/结束原因在这里取，不在逐 token 里攒）
                System.out.println("\n[完成] 结束原因 = " + response.finishReason()
                        + "  回调线程 = " + Thread.currentThread().getName());
                done.countDown();
            }

            @Override
            public void onError(Throwable error) {
                System.out.println("\n[错误] " + error.getMessage());
                done.countDown();
            }
        });
        done.await(); // 演示等待；生产用 CompletableFuture 包装 onCompleteResponse 接管线程
    }
}
```

**✅ 预期输出**（结构形态·以实际返回为准）：

```text
主线程 = main，发起流式请求…
[HttpClient-.*-worker-.*] 用两句话…（chunk 逐段到达、无缝拼成完整回答；每段前缀的线程名为 HttpClient-* 形态，全程不出现 main）
[完成] 结束原因 = STOP  回调线程 = HttpClient-.*-worker-.*（与 chunk 同线程；数字与线程编号每次运行不同）
```

失败排查：一次性整段输出说明端点不支持 SSE 退化为整响应（供应商差异）；`onCompleteResponse` 不触发检查是否漏实现（它是两个抽象方法之一）；chunk 前缀线程名是 main 说明你把 handler 挂到了同步 `chat` 上。

❓ 一问自查：租户标记、成本中心、模型路由名这三样"要随会话存档但绝不能发给模型"的东西，各走哪条车道？（答案：全走消息 `attributes()`——它随 `ChatMemory` 持久化但不进请求体（§2）；要发给模型的归因字段才走供应商参数（`OpenAiChatRequestParameters.user`/`metadata`，§3）；路由名由框架自动写进 `attributes` 的 `chat_model_route` 键（§5②），你只需要保证路由名稳定。）

## 8. 场景边界与架构师坑位

**适用场景**：需要完全控制对话历史与参数的网关/代理层；多模态输入；推理模型思考内容的产品化（展示/审计/续链）；多模型分流的成本优化。

**不适用场景**：业务功能直接用低层 API 是浪费——模板、记忆、工具循环 `AiServices` 全包了；需要 MCP 协议的场景不在此层（11 篇）。需要结构化输出保证的走 06 篇。另：本篇低层 API 的适用前提是「对话历史自管」——想清楚你确实要自己拼历史再选它。

坑位清单（按踩中频率排序）：

1. **回调线程阻塞**：handler / chatAsync continuation 都在传输线程——里面打重库、查数据库会卡死连接读取；重活交给自己的线程池；
2. **h2c 兼容坑**（1.22.0）：明文兼容端点报连接错先怀疑 HTTP/2 升级，显式 `HTTP_1_1`；
3. **`doChat` 忘实现**：编译不报错、运行时 `Not implemented`——自定义模型实现后的第一次冒烟必须真调一次；
4. **`chatAsync` 族是 `@Experimental`**：生产采用锁版本 + 隔离层（双轨纪律）；
5. **Publisher 背压不传播**：订阅者小 `request` 不会给模型"降速"，只会耗尽缓冲报错——按 `Long.MAX_VALUE` 消费；
6. **`attributes` 只在 LangChain4j 世界里有意义**：它不进请求体——想传给模型的元数据请拼进消息文本或用供应商参数（如 `OpenAiChatRequestParameters.metadata`）。

## 9. 规格参考：本篇用到的全部 API

**消息构造（`dev.langchain4j.data.message`）**

| 类 | 常用静态工厂 / 构造 | 关键 getter |
|---|---|---|
| `UserMessage` | `from(String)` / `from(String name, String)` / `from(Content...)` / `from(String, List<Content>)` / `builder()` | `name()` / `contents()` / `singleText()` / `hasSingleText()` / `attributes()` |
| `AiMessage` | `from(String)` / `from(List<ToolExecutionRequest>)` / `builder()`（text/thinking/toolExecutionRequests/attributes） | `text()` / `thinking()` / `toolExecutionRequests()` / `hasToolExecutionRequests()` |
| `SystemMessage` | `from(String)` | `text()` |
| `ToolExecutionResultMessage` | `from(ToolExecutionRequest, String)` / `(String id, String toolName, String text)` | `id()` / `toolName()` / `text()` / `isError()` |
| `Content` 五实现 | `TextContent.from(String)`；`ImageContent.from(URI 或 base64, 可选 DetailLevel)`；`Audio/Video/PdfFileContent.from(URI 或 base64)` | `type()` |

**`ChatRequest.Builder`（散装糖 + 两个正字段）**

| 方法 | 类型 | 说明 |
|---|---|---|
| `messages(List / ChatMessage...)` | `List<ChatMessage>` | 正字段①，非空校验 |
| `parameters(ChatRequestParameters)` | 接口 | 正字段②；通用参数用 `DefaultChatRequestParameters.builder()`，OpenAI 用 `OpenAiChatRequestParameters.builder()` |
| `temperature/topP/topK/frequencyPenalty/presencePenalty/maxOutputTokens` | 数值 | 糖：打包进 parameters 覆盖 |
| `stopSequences(List / String...)` | `List<String>` | 糖 |
| `toolSpecifications(List)` / `toolChoice` | 工具规格 | 糖（04 篇主角） |
| `responseFormat(ResponseFormat)` | `ResponseFormat.TEXT / JSON(+jsonSchema)` | 糖（06 篇主角） |

**`StreamingChatResponseHandler`（abstract 2 个 + default 按需）**：见 §4 表；取消 = `*WithContext` 回调内 `context.streamingHandle().cancel()`；便利工厂 `LambdaStreamingResponseHandler.onPartialResponseAndError(Consumer, Consumer)`。

**响应侧**：`ChatResponse.aiMessage()/metadata()` + 便利 getter 四个；`ChatResponseMetadata`（id/modelName/tokenUsage/finishReason，OpenAI 扩展 `OpenAiChatResponseMetadata` 另有 created/serviceTier/systemFingerprint/rawHttpResponse/logProbs）；`TokenUsage.sum(a,b)` 多轮聚合；`FinishReason` 五值枚举。

## 10. 小结

金句收束：**请求两字段，参数分两层；消息不可变，属性不发模型——低层内核的一切机制，都是为了让你在高层敢把控制权交出去。**

合上书自测：

1. `ChatRequest` 只有哪两个字段？builder 上的 `temperature(...)` 最终去了哪？
2. `overrideWith` 与 `defaultedBy` 各自的语义是什么？子类型委托防的是什么事故？
3. `attributes()` 与 `OpenAiChatRequestParameters.metadata` 的本质区别是什么（发不发模型）？
4. 流式回调在哪个线程执行？取消流的唯一合法入口在哪？
5. `DecisionModel` 的概率为什么被契约强制"必须来自模型输出分布、不许编造"？
6. 1.22.0 的 `ChatLanguageModel` 还在吗？网上旧教程的 `generate()` 写法对应今天的什么？

下一钩子：内核会"说"也会"听"了，但智能体还不能"动手"——下一篇拆 `@Tool` 全五属性、工具规格的反射生成、`ToolService` 执行循环的每一轮，以及幻觉工具名与错误处理双轨默认值这两颗生产级暗雷。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-core / langchain4j-open-ai 1.22.0 jar javap + 源码 ChatModel/DefaultChatRequestParameters/OpenAiChatModel 逐行核对；决策/路由/批处理三抽象为文档站零覆盖内容，全部来自 jar 实证）。2026-11-13 新增 §7 企业级应用场景（test85 六场景：五确定性实跑 stdout 原文逐字入文 + 一编译档，/tmp/test85 工程实跑取证；原 §7/§8 顺移 §8/§9，篇内与夹内、全库外部引用零受累）；顺带铁律 0 修正三处既有缺陷：§2 多模态案例 `ImageContent.from(...).build()` 编译不过（from(String) 直接返回成品无 builder）、§2 DetailLevel 三值口径补全为 jar 实证五值（LOW/MEDIUM/HIGH/ULTRA_HIGH/AUTO）、§9 响应侧行合并批次遗留的断行损坏（`TokenUsage.sum(a,b)` 与 `FinishReason` 逐字还原）并回补被吞的「结构化输出走 06 篇」不适用项；实跑新知：UserMessage 构造期对 attributes 防御性拷贝进哈希表（打印遍历序按键哈希排、插入序不保留，LinkedHashMap 也救不回）。
