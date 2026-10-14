# AiServices 声明式智能体

> **定位**：本篇讲透 LangChain4j 的高层核心 `AiServices`——怎么用一个 Java 接口声明一个智能体、模板变量怎么绑定、方法返回类型全谱系怎么选、以及框架在你眼皮底下做的动态代理长什么样（源码级）。读者画像：已跑通 01 篇两个 Hello World 的开发者。前置阅读：[教程 27-LangChain4j框架/01-环境搭建与第一个AI服务]。所有签名以本地 `langchain4j:1.22.0` jar javap 实证为准。本篇与后续 04（工具）/ 05（记忆）/ 06（结构化输出）三篇合称"声明式层四件套"——它们都长在 `AiServices` 这根主干上。

## 1. 地图：一个代理，六个挂载点

先给全四件套的地图。`AiServices` 生成的代理是中枢，你在 builder 上挂的每一件能力，都会被织入代理的调用链：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    ITF["你的接口<br/>Assistant / Extractor / Translator"]
    PROXY["AiServices 代理<br/>JDK 动态代理"]
    subgraph mounts["builder 六大挂载点"]
        M1["chatModel / streamingChatModel<br/>模型（必挂其一）"]
        M2["chatMemory / chatMemoryProvider<br/>会话记忆 → 05 篇"]
        M3["tools / toolProvider<br/>工具调用 → 04 篇"]
        M4["retrievalAugmentor<br/>RAG 检索 → 07/08 篇"]
        M5["input/outputGuardrails<br/>守卫 → 14 篇"]
        M6["moderationModel<br/>内容审核 → 14 篇"]
    end
    MODEL["ChatModel<br/>（低层内核，02 篇）"]
    ITF --> PROXY
    PROXY --- mounts
    mounts --> MODEL
```

本篇只装 M1（模型）这一件，把**模板、返回类型、代理原理**讲透；其余五个挂载点各归各篇。这样切的原因：M2-M6 是"往同一个代理上插能力"，不懂主干就挂能力，出了问题不知道该查哪一层。

**先立核心转念**：直觉告诉你"调 LLM = 调方法"，但 `AiServices` 的世界观是"**声明合同，不写流程**"——接口是合同（方法签名 = 输入输出形态，注解 = Prompt），框架负责履行。你之后会反复遇到它的推论：合同里没写的（比如没挂模型就 build），框架在**构建期**就拒绝；合同里写错的（比如参数没注解），也是构建期拒绝。口诀：**"接口即合同，构建期验合同。"**

## 2. 基础案例：三行声明一个智能体

01 篇你已见过最小形态，这里补全它的"为什么"。`AiServices.create(Assistant.class, model)` 内部等价于 `AiServices.builder(Assistant.class).chatModel(model).build()`——build 时做一次 `validate()`（接口性检查、每个方法的返回类型与参数合法性、记忆/审核前提检查），全部通过才生成代理。**把校验放在构建期而不是第一次调用时**，是它给架构师的第一个礼物：配置错误在启动时暴露，而不是线上第一单炸雷。

基础案例有一个隐性前提要挑明：**没挂 `chatMemory` 的代理是无状态的**——每次 `chat()` 都是全新对话，模型不记得上一句。01 篇的 `Assistant` 就是如此。要做多轮会话，挂记忆（05 篇）。

## 3. 模板变量体系：Prompt 声明化的全部语法

一个接口方法往往不止一个参数（问题 + 上下文 + 风格要求……），模板体系负责把它们拼进 Prompt。全部语法就四条：

**① `{{变量}}` 占位符**：模板里写 `{{topic}}`，参数用 `@V("topic")` 绑定。

**② `{{it}}` 特例**：方法只有一个参数、又懒得起名时，模板里写 `{{it}}`，唯一参数自动填入（源码 `InternalReflectionVariableResolver`：模板含 `{{it}}` 且无同名变量时取唯一未注解参数）。

**③ `fromResource` 外置**：Prompt 长了放 classpath 资源文件，代码里只留文件名——这是 Prompt 版本化管理（灰度、A/B）的第一步。

**④ 参数合法性硬规则**（这是最容易踩的坑）：**方法有 ≥2 个参数时，每个参数必须满足其一**——带 `@UserMessage` / `@V` / `@MemoryId` / `@UserName` 之一，或类型为 `InvocationParameters` / `ChatRequestParameters`，或实现 `LangChain4jManaged`。一个"裸" String 参数混在多参方法里，构建期直接 `IllegalConfigurationException`。为什么这么严？因为框架必须能回答"这个参数该去哪"——模板变量、记忆 ID、署名还是直塞文本，不允许猜。

经典案例把四条全用上：

```java
// src/main/java/demo/l4j/Translator.java
package demo.l4j;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

public class TranslatorDemo {

    interface Translator {
        @SystemMessage(fromResource = "/prompts/translator-system.txt") // ④ Prompt 外置：模板进资源文件
        @UserMessage("""
                把下面的{{style}}文本翻译成{{lang}}，只输出译文：
                ---
                {{text}}
                """)
        String translate(@V("text") String text,      // ① 模板变量绑定
                         @V("lang") String lang,
                         @V("style") String style);
    }

    public static void main(String[] args) {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        Translator translator = AiServices.create(Translator.class, model);
        // 三个参数各归其位——没有"裸参数"，构建期合同校验通过
        System.out.println(translator.translate(
                "The quick brown fox jumps over the lazy dog.", "中文", "口语化"));
    }
}
```

**✅ 立即验证**：先在 `src/main/resources/prompts/translator-system.txt` 写一行（如 `你是一名专业翻译，译文自然流畅，不添加任何解释。`），再运行 main。预期输出是译文原文一句（无前后缀解释）；若抛 `IllegalConfigurationException` 且消息提到参数，回看④——多半是哪个参数忘了 `@V`。失败排查：`fromResource` 找不到文件时先查资源是否打进 target/classes（`mvn compile` 后看 `target/classes/prompts/`）。

## 4. 返回类型全谱系：方法签名决定框架行为

`AiServices` 最强的表达力在返回类型——**方法签名本身就是一种声明**。全谱系分五档（源码 `AiServiceValidation` 与 `ServiceOutputParser` 实证）：

| 档位 | 返回类型 | 框架行为 |
|---|---|---|
| 纯文本 | `String` | 抠 `AiMessage` 文本返回 |
| 原样交付 | `AiMessage` / `ChatResponse` / `Result<T>` | 不解析，把模型产物原样或带元数据交付 |
| 结构化解析 | POJO / enum / `boolean` / `int` / `LocalDate` / `List<T>`… | 走输出解析管线 → 06 篇专讲 |
| 流式 | `TokenStream` | 回调式流，必须配 `streamingChatModel` → 本篇 §6 |
| 异步/响应式 | `CompletableFuture<T>` / `Flow.Publisher<T>` | 走异步链路 → 本篇 §6 |

基础与经典案例各给一个。先看**原样交付档的 `Result<T>`**——业务上最常见的诉求"既要答案、也要 token 花费和检索来源"：

```java
// src/main/java/demo/l4j/ResultDemo.java
package demo.l4j;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

public class ResultDemo {

    interface Analyst {
        @SystemMessage("你是成本敏感的分析师，回答控制在两句话内")
        @UserMessage("{{question}}")
        Result<String> analyze(@V("question") String question); // Result<String> = 内容 + 全套元数据
    }

    public static void main(String[] args) {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        Analyst analyst = AiServices.create(Analyst.class, model);
        Result<String> result = analyst.analyze("微服务拆分的最大成本是什么？");

        System.out.println("答案: " + result.content());            // 与返回 String 等价的正文
        System.out.println("输入Token: " + result.tokenUsage().inputTokenCount());   // 成本归因的原始数据
        System.out.println("输出Token: " + result.tokenUsage().outputTokenCount());
        System.out.println("结束原因: " + result.finishReason());   // STOP / LENGTH / TOOL_EXECUTION…
        System.out.println("工具执行: " + result.toolExecutions()); // 挂了工具时非空（04 篇）
    }
}
```

**✅ 立即验证**：跑 main。预期输出形如：

```text
答案: 最大成本是分布式复杂性——数据一致性、链路追踪和团队协作成本都会翻倍。
输入Token: 41
输出Token: 38
结束原因: STOP
工具执行: []
```

（数字每次不同，判定标准：四行都有值、finishReason 为 STOP。）`Result<T>` 的一个硬约束要知道：**泛型参数不能是 LangChain4j 自身类型**（如 `Result<AiMessage>` 非法），构建期抛配置异常——元数据包装器只包装"你的业务类型"。失败排查：`tokenUsage()` 为 null 说明模型模块没回传 usage 字段（部分兼容端点不回），属供应商差异非框架问题。

再看**异步档**——1.22.0 的 `ChatModel` 新增了 `chatAsync` 族（javap 实证），`AiServices` 对应支持 `CompletableFuture` 返回类型：

```java
// src/main/java/demo/l4j/AsyncDemo.java
package demo.l4j;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class AsyncDemo {

    interface Summarizer {
        @SystemMessage("把文本压缩成一句话摘要")
        CompletableFuture<String> summarize(String text); // 异步档：调用线程立即拿到 Future
    }

    public static void main(String[] args) throws Exception {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        Summarizer summarizer = AiServices.create(Summarizer.class, model);
        CompletableFuture<String> future = summarizer.summarize("一段很长的文本……");

        String summary = future.get(30, TimeUnit.SECONDS); // 主线程在此等结果（演示用）
        System.out.println("摘要: " + summary);
    }
}
```

**✅ 立即验证**：预期输出 `摘要: ` 开头的一句中文。失败排查：抛 `UnsupportedFeatureException` 且消息提到 `AsyncNotSupportedException`，说明你把阻塞实现塞进了异步链路——异步档要求**全链路真异步**（模型的 `chatAsync`、记忆的 `addAsync`、RAG 的 `augmentAsync`），阻塞实现不会自动甩线程池，框架宁可显式失败并给出修复建议也不悄悄占死线程。

## 5. 原理：代理在你眼皮底下走了哪十站

`DefaultAiServices.build()` 的核心就一行 JDK 反射调用：`Proxy.newProxyInstance(classLoader, {接口}, 匿名 InvocationHandler)`——没有字节码生成、没有 cglib。所有魔法都在那个 `InvocationHandler.invoke` 里：同步调用走一条十站流水线（源码 `DefaultAiServices` 320-789 行）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    autonumber
    participant Caller as 业务代码
    participant Handler as InvocationHandler<br/>（DefaultAiServices）
    participant Mem as ChatMemoryService
    participant Rag as RetrievalAugmentor
    participant Grd as GuardrailService
    participant Tool as ToolService
    participant CM as ChatModel

    Caller->>Handler: assistant.chat(参数)
    Handler->>Handler: ① 组装 InvocationContext<br/>（invocationId/memoryId/参数）
    Handler->>Mem: ② 取或建会话记忆
    Handler->>Handler: ③ 渲染 @SystemMessage/@UserMessage 模板
    Handler->>Rag: ④ augment（挂了 RAG 才有）
    Handler->>Grd: ⑤ 输入护栏
    Handler->>Mem: ⑥ 组装 messages 并写入记忆
    Handler->>Tool: ⑦ 建工具上下文（静态+动态+搜索）
    Handler->>CM: ⑧ chat(ChatRequest)
    CM-->>Tool: ⑨ 工具循环（多轮，04 篇）
    Tool->>Handler: ⑩ 输出护栏 → 解析 → 返回
    Handler-->>Caller: String / POJO / Result⟨T⟩
```

十站里有三个细节值得现在就知道，因为它们决定了排障方向：

1. **③ 模板渲染在记忆之前**——所以 system prompt 每轮都会重新渲染（可动态），而不是只进一次记忆；
2. **④ RAG 增强的默认落点是把检索内容写进用户消息**，且 `storeRetrievedContentInChatMemory` 默认 `true`（检索片段会进记忆滚雪球——08 篇给关法与取舍）；
3. **⑨ 与 ⑩ 的顺序**——输出护栏看的是整个 `ChatResponse`（含工具轮次产物），解析发生在最后。全链路还有一个**进程内事件出口**：builder 上 `registerListener(...)` 可挂 `AiServiceStartedEvent` / `AiServiceResponseReceivedEvent` / `AiServiceCompletedEvent` 等监听器（14 篇详述）。

**与 Spring AI 对照**：Spring AI 的 `ChatClient` 是 fluent builder（`.prompt().system().user().call()`），合同写在**调用处的链式代码**里；`AiServices` 的合同写在**接口声明**里，更贴 Spring Data Repository 的心智——`Translator` 接口之于 AI，就像 `UserRepository` 接口之于数据库。两者没有高下：链式适合"当场定制"，接口适合"反复复用的稳定能力"。另外注意名字撞车：LangChain4j 的 `ChatMemory` 与 Spring AI 的 `ChatMemory` 同名不同源（05 篇细辨）。

## 6. 流式与响应式：TokenStream 与 Flow.Publisher

流式是"声明式层"里唯一必须换模型的场景：**`TokenStream` 返回类型要求 builder 挂的是 `streamingChatModel`**（构造时强校验，缺了直接抛）。最小可用形态：

```java
// src/main/java/demo/l4j/StreamDemo.java
package demo.l4j;

import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;

public class StreamDemo {

    interface Narrator {
        @SystemMessage("你是说书人，每句不超过 20 字")
        TokenStream tell(String story); // 流式档：返回 TokenStream，start() 前都是声明
    }

    public static void main(String[] args) throws InterruptedException {
        var model = OpenAiStreamingChatModel.builder()   // 注意：流式模型类，不是 OpenAiChatModel
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .modelName("deepseek-chat")
                .build();

        Narrator narrator = AiServices.create(Narrator.class, model);

        TokenStream stream = narrator.tell("三体人入侵地球的第一夜");
        stream.onPartialResponse(System.out::print)   // 逐 token 文本
                .onCompleteResponse(resp -> System.out.println("\n[完成] tokens=" + resp.tokenUsage())) // 聚合用量
                .onError(e -> System.err.println("\n[错误] " + e.getMessage()))
                .start();                              // 必须 start 才开跑；回调在模型线程触发
        Thread.sleep(30000); // 演示：主线程等流跑完（生产用 CountDownLatch 等）
    }
}
```

三个合同级硬规则（`AiServiceTokenStream.start()` 校验，违反即 `IllegalConfigurationException`，且 IDE 不报、藏在运行期）：**① `onError` 与 `ignoreErrors()` 必须恰好挂一个**；**② 每个回调最多挂一次**；**③ `onCompleteResponse` 里的 `tokenUsage()` 是全程聚合值**（多轮工具调用时的总账）。回调清单还有 `onPartialThinking`（思考流）、`onPartialToolCall`（工具参数逐 token）、`onRetrieved`（RAG 内容，模型调用前）、`onToolExecuted` 等 13 个（04/08 篇按需展开）；1.17 起另有 `onUnmappedRawEvent` 接住供应商裸 SSE 事件的"逃生口"。

**✅ 立即验证**：预期控制台逐字打出说书文本，最后补一行 `[完成] tokens=...`。失败排查：抛"must be configured"指向 streaming 模型——检查 builder 是不是误用了 `OpenAiChatModel`；文字一次性全出而不是逐字——部分兼容端点不支持 SSE 流式，退化为整段响应，属供应商差异。

不想引第三方库又要响应式语义？返回类型写 **`Flow.Publisher<String>`**（JDK 自带）即可，无需 Reactor；要 `Flux` 则加 beta 线模块 `langchain4j-reactor`（经 SPI 适配，00 篇双轨纪律在此适用）。**配了记忆的响应式流是单订阅的**——第二次 `subscribe()` 直接 `IllegalStateException`（防重订阅重复写记忆），重试要包在方法调用层，不是订阅层。

## 7. 场景边界与架构师坑位

**适用场景**：稳定复用的 AI 能力（分类/抽取/翻译/摘要/助手）以接口注入业务层；需要构建期契约校验的团队协作；需要把 Prompt 外置化做版本管理的场景。

**不适用场景**：一次性脚本用低层 `chat(String)` 更直接；需要"每个请求动态换 Prompt 骨架"的极端定制，接口声明反而绕（用低层或 `chatRequestTransformer` 补）；HTTP 网关透传场景（Prompt 来自外部）不必过代理层。

架构师坑位清单（生产前逐条自查）：

1. **`-parameters` 编译标志**：Maven 不开它，反射拿到的参数名是 `arg0/arg1`——工具参数名劣化 + 每类一条 WARN。全局配 `<maven.compiler.parameters>true</maven.compiler.parameters>`（pom 的 plugin configuration 层面），或每个参数都显式 `@P(name=)`/`@V`；
2. **`@Moderate` 与异步/响应式返回类型互斥**（build 即抛），且审核在返回前阻塞校验——要异步就别挂它；
3. **异步全链路要真异步**：记忆/RAG 是阻塞实现时显式失败（错误消息自带修复建议），不会自动甩线程池；
4. **多模块 import 口径**：`AiServices` 与 `service/*` 注解都在 `langchain4j` 主模块——只引 core 的纯低层项目用不了它们；
5. **`chatMemoryProvider` 与 `chatMemory` 别都配**：javadoc 说不允许，实际代码是后设者静默覆盖——配置review 时当冲突项看。

## 8. 规格参考：本篇用到的全部 API

**`AiServices<T>` builder（本篇用到 + 高频预告，全 40+ 方法见各能力篇）**

| 方法 | 参数类型 | 说明 |
|---|---|---|
| `create(Class<T>, ChatModel)` | 静态 | 两参便利形态 |
| `builder(Class<T>)` | 静态 | 完整形态入口 |
| `chatModel(ChatModel)` | `ChatModel` | 阻塞模型，与 streaming 二选一 |
| `streamingChatModel(StreamingChatModel)` | `StreamingChatModel` | 流式模型；`TokenStream` 必需 |
| `systemMessage(String)` | `String` | 全局静态系统提示（接口注解优先） |
| `systemMessageProvider(Function<Object,String>)` | `Function` | 按 memoryId 动态系统提示 |
| `chatRequestTransformer(UnaryOperator<ChatRequest>)` | `UnaryOperator` | 发模型前最后改写请求 |
| `registerListener(AiServiceListener<I>)` | 泛型事件 | 进程内事件监听（14 篇） |

**模板与参数注解（主模块 `dev.langchain4j.service`）**

| 注解 | 属性 | Target | 说明 |
|---|---|---|---|
| `@SystemMessage` | `value: String[]` / `delimiter: String`（默认 `"\n"`）/ `fromResource: String` | 类、方法 | 类级对所有方法生效；方法级覆盖类级 |
| `@UserMessage` | 同上三属性 | 方法、参数 | 参数级 = 该参数整体即模板 |
| `@V` | `value: String`（必填） | 参数 | 绑定模板变量；`{{it}}` 是唯一参数特例 |
| `@UserName` | 无属性 | 参数 | 值作为消息署名（发给模型的 metadata） |
| `@MemoryId` | 无属性 | 参数 | 记忆 ID（05 篇）；多参方法中未注解参数非法 |
| `@Moderate` | 无属性 | 方法 | 触发内容审核；需配 moderationModel |

**返回类型硬约束速查**

| 返回类型 | 前提 | 禁忌 |
|---|---|---|
| `TokenStream` | 必须 `streamingChatModel` | 不走结构化输出（06 篇） |
| `CompletableFuture<T>` / `CompletionStage<T>` | 全链路真异步 | 不得包流式类型；`@Moderate` 互斥 |
| `Flow.Publisher<String>` / `<AiServiceStreamingEvent>` | — | 元素类型仅两种；配记忆后单订阅 |
| `Result<T>` | — | 泛型不得是框架自身类型 |

## 9. 适用与不适用

**适用场景**：把 AI 能力沉淀为团队可复用的接口资产；Prompt 与调用方解耦（注解 + 资源文件）；需要构建期兜住配置错误的多人协作项目。

**不适用场景**：需要逐请求高度动态化 Prompt 骨架的网关型服务（低层 API 更合适）；对启动期反射扫描有极端性能敏感的场景（代理构建在启动期一次性完成，运行期开销极低——但极端场景自行权衡）。

## 10. 小结

金句收束：**接口即合同，注解即 Prompt，签名即行为——AiServices 把"调模型"变成了"声明能力"。**

合上书自测：

1. 多参方法里出现一个"裸" String 参数会怎样？框架为什么强制每个参数表态？
2. `{{it}}` 什么时候生效？`fromResource` 解决什么工程问题？
3. 想拿到 token 用量与结束原因，返回类型声明成什么？它对泛型参数有什么禁忌？
4. `TokenStream` 为什么必须配 `streamingChatModel`？`onError` 和 `ignoreErrors` 的合同是什么？
5. 十站流水线里，RAG 增强发生在输入护栏之前还是之后？检索内容默认会写进记忆吗？

下一钩子：代理现在只会"说话"，还不会"动手"——下一篇拆 `@Tool` 注解全五个属性、工具规格怎么从方法反射生成、执行循环每一轮发生什么，以及幻觉工具名、错误处理双轨默认值这些生产级的暗礁。

---

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j/langchain4j-core 1.22.0 jar javap + 离线源码 DefaultAiServices/AiServiceValidation/ServiceOutputParser/TokenStream 逐行核对）。
