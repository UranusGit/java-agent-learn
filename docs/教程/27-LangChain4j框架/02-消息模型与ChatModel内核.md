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
3. **多模态统一走 `Content`**：`TextContent` / `ImageContent` / `AudioContent` / `VideoContent` / `PdfFileContent` 五种实现，全部支持 URI 或 base64 两种来源；`ImageContent` 独有 `DetailLevel`（LOW/HIGH/AUTO，OpenAI 视觉参数）。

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
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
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
                ImageContent.from("https://example.com/arch.png")  // 图片URI（也支持 base64 重载）
                        .build()  // DetailLevel 可选：ImageContent.from(uri, DetailLevel.HIGH)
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
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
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
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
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

## 7. 场景边界与架构师坑位

**适用场景**：需要完全控制对话历史与参数的网关/代理层；多模态输入；推理模型思考内容的产品化（展示/审计/续链）；多模型分流的成本优化。

**不适用场景**：业务功能直接用低层 API 是浪费——模板、记忆、工具循环 `AiServices` 全包了；需要 MCP 协议的场景不在此层（11 篇）。

坑位清单（按踩中频率排序）：

1. **回调线程阻塞**：handler / chatAsync continuation 都在传输线程——里面打重库、查数据库会卡死连接读取；重活交给自己的线程池；
2. **h2c 兼容坑**（1.22.0）：明文兼容端点报连接错先怀疑 HTTP/2 升级，显式 `HTTP_1_1`；
3. **`doChat` 忘实现**：编译不报错、运行时 `Not implemented`——自定义模型实现后的第一次冒烟必须真调一次；
4. **`chatAsync` 族是 `@Experimental`**：生产采用锁版本 + 隔离层（双轨纪律）；
5. **Publisher 背压不传播**：订阅者小 `request` 不会给模型"降速"，只会耗尽缓冲报错——按 `Long.MAX_VALUE` 消费；
6. **`attributes` 只在 LangChain4j 世界里有意义**：它不进请求体——想传给模型的元数据请拼进消息文本或用供应商参数（如 `OpenAiChatRequestParameters.metadata`）。

## 8. 规格参考：本篇用到的全部 API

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

## 9. 适用与不适用

**适用场景**：本篇的低层 API 适合网关转发、对话历史自管（如从数据库重建历史再调模型）、多模态直调、推理模型思考链的产品化消费、以及作为 03-08 篇所有高层能力的"原理参照系"。

**不适用场景**：常规业务功能（低层样板成本高）；需要会话记忆管理的（05 篇的高层记忆挂在 AiServices 上，低层要自己拼历史）；需要结构化输出保证的（06 篇）。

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

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j-core / langchain4j-open-ai 1.22.0 jar javap + 源码 ChatModel/DefaultChatRequestParameters/OpenAiChatModel 逐行核对；决策/路由/批处理三抽象为文档站零覆盖内容，全部来自 jar 实证）。
