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

**先立核心转念**：直觉告诉你"调 LLM = 调方法"，但 `AiServices` 的世界观是"**声明合同，不写流程**"——接口是合同（方法签名 = 输入输出形态，注解 = Prompt），框架负责履行。你之后会反复遇到它的推论：合同里没写的（比如没挂模型就 build），框架在**构建期**就拒绝；合同里写错的（比如参数没注解），是**首次调用时**在装配期被拦（1.22.0 实证：build() 放行签名问题、拦下发生在任何模型 HTTP 之前——见 §3 与 §7 场景一）。口诀：**"接口即合同——装配期验前提，调用期验表态。"**

## 2. 基础案例：三行声明一个智能体

01 篇你已见过最小形态，这里补全它的"为什么"。`AiServices.create(Assistant.class, model)` 内部等价于 `AiServices.builder(Assistant.class).chatModel(model).build()`——build 时做一次 `validate()`。1.22.0 实证（javap + 运行取证）这一关拦的是**装配前提**：模型没挂、挂了 `@Moderate` 没配审核模型这类"装配不完整"，启动时直接抛 `IllegalConfigurationException`；**返回类型与参数表态的合法性不在这一关**（非法返回类型与裸参数都能通过 build，由调用期合同校验兜底，见 §3 与 §7 场景一）。所以分工是：**装配错误启动时暴露，签名错误第一次调用时拦在模型调用之前**——两道闸各管一段，上线前体检两道都要走（§7 场景一给体检台样板）。

基础案例有一个隐性前提要挑明：**没挂 `chatMemory` 的代理是无状态的**——每次 `chat()` 都是全新对话，模型不记得上一句。01 篇的 `Assistant` 就是如此。要做多轮会话，挂记忆（05 篇）。

## 3. 模板变量体系：Prompt 声明化的全部语法

一个接口方法往往不止一个参数（问题 + 上下文 + 风格要求……），模板体系负责把它们拼进 Prompt。全部语法就四条：

**① `{{变量}}` 占位符**：模板里写 `{{topic}}`，参数用 `@V("topic")` 绑定。

**② `{{it}}` 特例**：方法只有一个参数、又懒得起名时，模板里写 `{{it}}`，唯一参数自动填入（源码 `InternalReflectionVariableResolver`：模板含 `{{it}}` 且无同名变量时取唯一未注解参数）。

**③ `fromResource` 外置**：Prompt 长了放 classpath 资源文件，代码里只留文件名——这是 Prompt 版本化管理（灰度、A/B）的第一步。

**④ 参数合法性硬规则**（这是最容易踩的坑）：**方法有 ≥2 个参数时，每个参数必须满足其一**——带 `@UserMessage` / `@V` / `@MemoryId` / `@UserName` 之一，或类型为 `InvocationParameters` / `ChatRequestParameters`，或实现 `LangChain4jManaged`。一个"裸" String 参数混在多参方法里，**首次调用**即抛 `IllegalConfigurationException`（1.22.0 实证：build() 放行，拦截发生在调用装配期、先于任何模型 HTTP——报错文案点名参数位置与全部合法表态，§7 场景一有逐字原文）。为什么这么严？因为框架必须能回答"这个参数该去哪"——模板变量、记忆 ID、署名还是直塞文本，不允许猜。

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
                .apiKey(System.getenv("MODEL_API_KEY"))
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
                .apiKey(System.getenv("MODEL_API_KEY"))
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
                .apiKey(System.getenv("MODEL_API_KEY"))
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

流式是"声明式层"里唯一必须换模型的场景：**`TokenStream` 返回类型要求 builder 挂的是 `streamingChatModel`**（1.22.0 实证：build() 不拦，**调用方法时**抛 `IllegalArgumentException: streamingChatModel cannot be null`——错误出现在第一次调用而不是启动期）。最小可用形态：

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
                .apiKey(System.getenv("MODEL_API_KEY"))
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

**✅ 立即验证**：预期控制台逐字打出说书文本，最后补一行 `[完成] tokens=...`。失败排查：调用时抛 `IllegalArgumentException: streamingChatModel cannot be null`——检查 builder 是不是误用了 `OpenAiChatModel`（该拦截在调用期而非 build 期）；文字一次性全出而不是逐字——部分兼容端点不支持 SSE 流式，退化为整段响应，属供应商差异。

不想引第三方库又要响应式语义？返回类型写 **`Flow.Publisher<String>`**（JDK 自带）即可，无需 Reactor；要 `Flux` 则加 beta 线模块 `langchain4j-reactor`（经 SPI 适配，00 篇双轨纪律在此适用）。**配了记忆的响应式流是单订阅的**——第二次 `subscribe()` 直接 `IllegalStateException`（防重订阅重复写记忆），重试要包在方法调用层，不是订阅层。

## 7. 企业级应用场景

前六节讲的是机制；这一节把机制接到六个行业现场——每个场景先用四句话讲清业务，再配一个**自包含 demo**（纯 Java 小工程，照抄即可跑）。六个场景共用一个工程 `test86`（§7.2 一次给全），全部锚定本篇已讲过的机制、零新 API。

> **验证口径两档（为什么有的场景给原文、有的只给形态）**：**确定性场景**（一/二/三）走纯框架 API、代码路径里零模型调用——预期输出由代码决定，可逐字照抄（下文原文均为 /tmp 实跑取证）；**LLM 调用场景**（四/五/六）的输出是模型生成内容，措辞每次不同——只描述结构形态、**以实际返回为准**，demo 全部经 `mvn compile` 编译验证（编译通过 = 用到的 API 真实存在），也绝不编造模型回复。

### 7.1 场景速查总表（按行业查）

查法三步：先在"现场"列找到你的业务 → 对照"卡点"是否就是你的疼处 → 按"落点"回到本篇对应节抄机制。

| 行业 | 现场 | 卡点 | 落点 |
|---|---|---|---|
| 金融与保险 | 合规问答每问都要"答案+token+结束原因"一起入台账 | 返回 String 丢掉元数据，成本无法归因 | §4 `Result<T>` 原样交付档（场景五） |
| 金融与保险 | AI 契约接口发版前要核"每个参数都表了态" | 裸参数 build 放行、调用期才炸，人工 review 易漏 | §3④ 硬规则 + 场景一体检台 |
| 金融与保险 | 面向客群的话术出站前先过内容审核 | `@Moderate` 的审核模型装配前提易漏配 | §8 坑位 2 + 场景二体检二 |
| 电商与零售 | 售后工单先分类再路由，分类逻辑三条业务线复用 | Prompt 拼接散落业务代码，改口径要全局搜 | §3 模板变量体系（场景四） |
| 电商与零售 | 商品文案能力以接口形式提供给多站点 | 每条线各拼各的 Prompt，口径漂移 | §3 `fromResource` 外置（Prompt 版本化第一步） |
| 电商与零售 | 大促洪峰每秒几十问压进同一时间窗 | 串行调用的总耗时是各路之和 | §4 `CompletableFuture` 异步档（场景六同型） |
| SaaS 与企业服务 | 平台组把各产品的 AiServices 装配收拢成统一工厂 | 模型 Bean 漏注入要到第一个请求才炸 | §2 构建期 validate（场景二） |
| SaaS 与企业服务 | 多租户各一套契约接口，启动期批量注册 | 租户契约签名写错要运行期才发现 | 场景一体检台批跑（场景一同型） |
| SaaS 与企业服务 | 医疗/政务租户要求回复必经审核闸 | 审核要求与装配脱节后静默失效 | 场景二体检二（启动期即拦） |
| 在线教育 | 课堂答疑逐字上屏，整段等待体验差 | 拿 String 必然等完整回复 | §6 `TokenStream` 流式档（场景三） |
| 在线教育 | 流式回调由多人分别挂接后合码 | 挂错了 IDE 不报、藏在 `start()` | §6 三硬规则（场景三体检） |
| IT 运维 | 值班面板刷新时三路告警同时出摘要 | 排队串行拖垮刷新节奏 | §4 异步档 + 超时总闸（场景六） |
| IT 运维 | 一次性脚本生成变更说明 | 为脚本建接口反而绕 | §8 不适用判据（低层 `chat(String)` 更直接） |
| 内容与媒体 | 同一改写能力多个栏目复用、风格各异 | 风格要求硬编码进 Prompt | §3 多参模板（`@V` 逐参表态） |
| 内容与媒体 | 生成稿边生成边送 TTS 播报 | 整段返回无法边生成边消费 | §6 `Flow.Publisher` / `TokenStream`（按句消费） |

### 7.2 demo 工程：test86（一次给全，照抄即可跑）

六个场景共用一个纯 Java 小工程（本夹正文惯例形态，非 Boot），逐场景一个 main 类。全部 demo **自包含**：模型装配、契约接口、main 都在类内，不引用本篇正文任何类，照抄即可独立运行。

```
test86/
├── pom.xml                                   # 依赖与编译配置（下方全文）
└── src/main/java/test/test86/
    ├── Scene01ContractAuditor.java           # 场景一：合同体检台两道闸（确定性·实跑）
    ├── Scene02AssemblyGate.java              # 场景二：装配期 fail-fast 门禁（确定性·实跑）
    ├── Scene03TokenStreamGate.java           # 场景三：TokenStream 回调合同体检（确定性·实跑）
    ├── Scene04TicketClassifier.java          # 场景四：多参模板契约分类接口（LLM·形态档）
    ├── Scene05AuditLedger.java               # 场景五：Result<T> 成本台账（LLM·形态档）
    └── Scene06IncidentDigest.java            # 场景六：三路故障摘要并发汇总（LLM·形态档）
```

pom.xml 全文（坐标与本夹 01 篇 §2 的 BOM 锁版口径逐字一致）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：坐标与版本与本夹 01 篇 §2 的 BOM 口径逐字一致 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test86</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <!-- 本体系编译目标 Java 21 -->
        <maven.compiler.source>21</maven.compiler.source>
        <maven.compiler.target>21</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <!-- 默认主类；逐场景运行时用 -Dexec.mainClass 覆盖 -->
        <exec.mainClass>test.test86.Scene01ContractAuditor</exec.mainClass>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>dev.langchain4j</groupId>
                <artifactId>langchain4j-bom</artifactId>
                <version>1.22.0</version> <!-- BOM 锁全家桶版本（01 篇 §2 口径） -->
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- OpenAI 集成模块：OpenAiChatModel / OpenAiStreamingChatModel 装配（DeepSeek 走它） -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-open-ai</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
        <!-- 主模块：AiServices 声明式层（本篇主角），漏引编译报"找不到符号" -->
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j</artifactId> <!-- 版本由 BOM 管理 -->
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- exec 跑法：mvn compile exec:java -Dexec.mainClass=test.test86.Scene01ContractAuditor -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

统一跑法（在 `test86/` 目录下，逐场景换 `-Dexec.mainClass`）：

```bash
mvn compile exec:java -Dexec.mainClass=test.test86.Scene01ContractAuditor
```

环境变量两句话：**确定性场景**（一/二/三）代码路径里零模型调用、不发任何 HTTP，`MODEL_API_KEY` 不设也能跑（1.22.0 构造 `OpenAiChatModel` 不校验 Key，/tmp 实证）；**LLM 场景**（四/五/六）要真实 Key 才会得到回复。预期输出里的三行 `SLF4J(W)` 是纯 Java 工程没引日志实现的 stderr 无害提示（框架内部日志器首次初始化时打一次），与本篇机制无关；它的出现位置在"首个框架日志器诞生处"，三个确定性场景里各不相同，下文均按实跑原文收录。

### 7.3 重点场景

#### 场景一：金融风控——AI 接口合同体检台（确定性·实跑）

- **业务现场**：风控团队维护几十个 AI 契约接口（投诉要点抽取、退款诉求识别……），发版前要给全部契约做一次合规体检。
- **痛点**：本篇两道闸各管一段——`build()` 只拦装配前提，裸参数要等首次调用才爆，而"首次调用"就是线上第一单；靠人工 review 漏网率不低。
- **落点**：§3④ 参数表态硬规则 + §2 构建期校验——体检台用反射（运行期读类结构的 Java 标准能力）把签名检查提前到发版前；框架的调用期拦截留作第二道闸兜底。
- **设计要点**：体检两步走——先 `build()` 验装配、再反射逐参数验表态；违规样本还要真的**调用一次**让框架拦给你看，两道闸的报错形态都进体检报告。`IllegalConfigurationException`（`dev.langchain4j.service` 包，主模块 jar 实证）是两道闸共用的异常类型。

```java
// src/main/java/test/test86/Scene01ContractAuditor.java
package test.test86;

import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserName;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;

/**
 * 场景一：金融风控——AI 接口合同体检台（发版前的合规门禁）。
 * 实证两道闸的分工：build() 只拦"装配前提"（模型挂载），参数表态违规会放行到调用期、
 * 在任何模型 HTTP 之前被拦（1.22.0 实证）。体检台用反射把"调用期才爆"的雷提前到发版前。
 */
public class Scene01ContractAuditor {

    // 待检契约一：合规——多参方法每个参数都用 @V 表了态
    interface DisputeExtractor {
        @SystemMessage("从投诉文本中抽取争议要点，只输出要点本身")
        @UserMessage("投诉原文：{{text}}\n业务线：{{bizLine}}")
        String extract(@V("text") String text, @V("bizLine") String bizLine);
    }

    // 待检契约二：违规——第二个参数是"裸参数"（没带任何表态注解）
    interface RefundExtractor {
        @SystemMessage("从投诉文本中抽取退款诉求与金额")
        @UserMessage("投诉原文：{{text}}")
        String extract(@V("text") String text, String tenantId); // tenantId 没表态
    }

    // 框架认可的参数"表态"注解全集——与运行期报错文案逐字对齐（1.22.0 实证）
    private static final List<Class<? extends Annotation>> ANNOTATIONS =
            List.of(UserMessage.class, V.class, MemoryId.class, UserName.class);

    public static void main(String[] args) {
        // 合规样本与违规样本各走一遍——体检台的"放行"与"拦截"两条路径都要能走通
        audit(DisputeExtractor.class);
        audit(RefundExtractor.class);

        // 第二道闸：就算体检漏了，框架在调用装配期也会拦——先于任何模型 HTTP（实证毫秒级）
        System.out.println("== 框架运行期兜底：违规契约照常调用 ==");
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))  // 本场景不发真请求；占位值也能装配
                .modelName("deepseek-chat")
                .build();
        RefundExtractor extractor = AiServices.create(RefundExtractor.class, model);
        try {
            extractor.extract("客服太慢了，我要退款", "T001"); // 若框架不拦，这里就会发真实 HTTP
            System.out.println("未被拦截？检查框架版本！");
        } catch (IllegalConfigurationException e) {
            System.out.println("调用期拦截（先于 HTTP）：IllegalConfigurationException");
            System.out.println("报错文案：" + e.getMessage());
        }
    }

    // 体检台：先验装配前提（build），再反射逐参数验表态——build 不查签名（1.22.0 实证）
    private static void audit(Class<?> contract) {
        System.out.println("== 体检：" + contract.getSimpleName() + " ==");
        // 第一道：装配体检——build() 验模型挂载等装配前提；非法签名在此关一律放行
        try {
            var model = OpenAiChatModel.builder()
                    .baseUrl("https://api.deepseek.com/v1")
                    .apiKey(System.getenv("MODEL_API_KEY"))  // 不发请求，Key 只为装配通过
                    .modelName("deepseek-chat")
                    .build();
            AiServices.builder(contract).chatModel(model).build();
            System.out.println("  装配体检：通过（build 只拦装配前提，签名问题不在此关）");
        } catch (IllegalConfigurationException e) {
            System.out.println("  装配体检：拦截 —— " + e.getMessage());
            return; // 装配都没过，不用再查签名
        }
        // 第二道：参数表态体检——反射逐参数核对，把"调用期才爆"的雷提前到发版前
        int violations = 0;
        // 只扫本接口声明的方法；参数名取编译期形态——未开 -parameters 时是 arg0/arg1 这类占位名
        for (Method method : contract.getDeclaredMethods()) {
            Parameter[] params = method.getParameters();
            for (int i = 0; i < params.length; i++) {
                Parameter p = params[i];
                // 表态判据：四注解其一，或三个框架专用类型之一（与 §3 硬规则一致）
                boolean annotated = ANNOTATIONS.stream().anyMatch(p::isAnnotationPresent);
                boolean specialType = InvocationParameters.class.isAssignableFrom(p.getType())
                        || ChatRequestParameters.class.isAssignableFrom(p.getType())
                        || LangChain4jManaged.class.isAssignableFrom(p.getType());
                if (!annotated && !specialType) {
                    violations++;
                    System.out.println("  参数表态体检：违规 —— " + method.getName()
                            + " 第 " + (i + 1) + " 个参数（反射名 " + p.getName()
                            + "）没带 @UserMessage/@V/@MemoryId/@UserName");
                }
            }
        }
        if (violations == 0) {
            System.out.println("  参数表态体检：通过（每个参数都已表态）");
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 体检：DisputeExtractor ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
  装配体检：通过（build 只拦装配前提，签名问题不在此关）
  参数表态体检：通过（每个参数都已表态）
== 体检：RefundExtractor ==
  装配体检：通过（build 只拦装配前提，签名问题不在此关）
  参数表态体检：违规 —— extract 第 2 个参数（反射名 arg1）没带 @UserMessage/@V/@MemoryId/@UserName
== 框架运行期兜底：违规契约照常调用 ==
调用期拦截（先于 HTTP）：IllegalConfigurationException
报错文案：The parameter 'arg1' in the method 'extract' of the class test.test86.Scene01ContractAuditor$RefundExtractor must be annotated with either dev.langchain4j.service.UserMessage, dev.langchain4j.service.V, dev.langchain4j.service.MemoryId, or dev.langchain4j.service.UserName, or it should be of type dev.langchain4j.invocation.InvocationParameters or dev.langchain4j.model.chat.request.ChatRequestParameters
```

三个读点：

- **两份契约都通过了装配体检**——build 只验装配前提，签名违规照样放行（§2 修正口径的实跑证据）；
- 违规项被反射体检抓出，且反射参数名是 `arg1`——编译期没开 `-parameters` 的形态（呼应 §8 坑位 1），开了它这里会是实名 `tenantId`，框架报错文案里的 `'arg1'` 同理；
- 框架兜底拦截发生在**任何模型 HTTP 之前**（实跑毫秒级返回，占位 Key 也不触达端点）——报错文案点名参数位置并**逐条列出全部合法表态**，与 §3④ 规则逐字对齐。

#### 场景二：SaaS 平台工程——统一装配点的 fail-fast 门禁（确定性·实跑）

- **业务现场**：平台组把各产品的 AiServices 装配收拢到统一工厂，模型 Bean、审核模型都由平台配置注入。
- **痛点**：配置漂移（模型 Bean 没注入、审核模型漏配）如果拖到第一个请求才暴露，就是客诉而不是告警；平台需要"启动即失败"的门禁语义（fail-fast：装配错了当场报，绝不带病启动）。
- **落点**：§2 构建期 validate——装配前提类错误 build 即抛；`@Moderate` 的审核模型前提是 §8 坑位 2 的姊妹场景。
- **设计要点**：体检三连——缺模型、有模型没审核模型、装配齐全；第三关只验"代理已生成"就停，**不在体检台里调用**（调用才烧额度）。

```java
// src/main/java/test/test86/Scene02AssemblyGate.java
package test.test86;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Moderate;
import dev.langchain4j.service.SystemMessage;

/**
 * 场景二：SaaS 平台工程——统一装配点的装配期 fail-fast 门禁。
 * 平台组把 AiServices 装配收拢到工厂后，配置漂移（模型 Bean 没注入、审核模型漏配）
 * 必须在启动期就报出来，而不是第一个请求打进来才炸——build() 的装配前提检查就是这道门禁。
 */
public class Scene02AssemblyGate {

    // 普通合同：单参数方法无需表态注解（§3 硬规则只约束多参方法）
    interface SupportAssistant {
        @SystemMessage("你是企业售后支持助手，回答先给结论")
        String chat(String text);
    }

    // 带审核的合同：@Moderate 把装配前提从"有模型"升级为"有模型 + 有审核模型"
    interface ModeratedAssistant {
        @Moderate // 内容审核——面向未成年人的场景值得多这一道闸
        @SystemMessage("你是面向未成年人的学习答疑助手，语气友善")
        String chat(String text);
    }

    public static void main(String[] args) {
        // 体检一：模型 Bean 没注入（配置漂移的典型形态）——build 即拦
        System.out.println("== 体检一：模型没挂就 build ==");
        try {
            AiServices.builder(SupportAssistant.class).build(); // 装配缺了必挂项
            System.out.println("未被拦截？检查框架版本！");
        } catch (IllegalConfigurationException e) {
            System.out.println("装配期拦截：" + e.getMessage());
        }

        // 体检二：挂了 @Moderate 却没配审核模型——模型再全也过不了这关
        System.out.println("== 体检二：@Moderate 没有审核模型 ==");
        try {
            var model = OpenAiChatModel.builder()
                    .baseUrl("https://api.deepseek.com/v1")
                    .apiKey(System.getenv("MODEL_API_KEY")) // 装配不发请求，占位值即可
                    .modelName("deepseek-chat")
                    .build();
            AiServices.builder(ModeratedAssistant.class).chatModel(model).build();
            System.out.println("未被拦截？检查框架版本！");
        } catch (IllegalConfigurationException e) {
            System.out.println("装配期拦截：" + e.getMessage());
        }

        // 体检三：装配齐全——代理生成成功（build 不发请求，烧额度的是调用不是装配）
        System.out.println("== 体检三：模型挂载齐全 ==");
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .build();
        SupportAssistant assistant = AiServices.create(SupportAssistant.class, model);
        // 只验装配、不调用——调用会发真实 HTTP；体检台止步于"代理已生成"
        System.out.println("代理生成成功：instanceof SupportAssistant = "
                + (assistant instanceof SupportAssistant));
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
== 体检一：模型没挂就 build ==
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
装配期拦截：Please specify either chatModel or streamingChatModel
== 体检二：@Moderate 没有审核模型 ==
装配期拦截：The @Moderate annotation is present, but the moderationModel is not set up. Please ensure a valid moderationModel is configured before using the @Moderate annotation.
== 体检三：模型挂载齐全 ==
代理生成成功：instanceof SupportAssistant = true
```

两条报错文案都值得原样进平台的告警模板：一条点名"chatModel 或 streamingChatModel 二选一必挂"，一条点名"`@Moderate` 在但审核模型没配"——排障时看文案就能定位是哪类装配漂移，不用翻源码。

#### 场景三：在线教育——流式助教的回调合同体检（确定性·实跑）

- **业务现场**：课堂助教用 `TokenStream` 把讲解逐字推到讲义区；流式回调由多位开发者分别挂接，合代码时没人通读回调合同。
- **痛点**：§6 的两条硬规则（error 出口恰好一个、回调至多挂一次）都在 `start()` 时才校验——注册期静默放行、IDE 不报错，违约要到运行期才炸。
- **落点**：§6 `TokenStream` 三硬规则——本场景把"藏在运行期"的校验提前逼出来，两条真实报错文案直接进上线检查单。
- **设计要点**：`tell()` 只生成流对象、`start()` 前零 HTTP——体检因此可以在完全不触达模型的情况下走完两条违约路径。

```java
// src/main/java/test/test86/Scene03TokenStreamGate.java
package test.test86;

import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;

/**
 * 场景三：在线教育——流式课堂助教的 TokenStream 回调合同体检。
 * 回调合同的两条硬规则（error 出口恰好一个、回调至多挂一次）都在 start() 时才校验：
 * 注册期静默放行、IDE 不报错——上线前用体检把"藏在运行期"的合同违约提前逼出来。
 * 全程只 start 到合同校验就抛，不触达真实流式请求，零模型调用。
 */
public class Scene03TokenStreamGate {

    // 流式契约：TokenStream 返回类型——builder 必须挂流式模型
    interface ClassNarrator {
        @SystemMessage("你是课堂助教，用不超过三句话解释概念")
        TokenStream explain(String concept); // 流式档：start() 前都只是声明
    }

    public static void main(String[] args) {
        var model = OpenAiStreamingChatModel.builder() // 注意：流式模型类，不是 OpenAiChatModel
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY"))
                .modelName("deepseek-chat")
                .build();
        ClassNarrator narrator = AiServices.create(ClassNarrator.class, model);

        // tell() 只生成"还没开跑"的流对象——不 start 就零 HTTP
        TokenStream stream = narrator.explain("闭包");
        System.out.println("tell() 返回：" + stream.getClass().getName() + "（尚未 start，零 HTTP）");

        // 体检一：onError 与 ignoreErrors 必须恰好挂一个——start() 时才校验
        System.out.println("== 体检一：error 出口缺失 ==");
        try {
            stream.onPartialResponse(token -> { })      // 逐 token 回调（演示不打印）
                    .onCompleteResponse(resp -> { })    // 完成回调（演示不打印）
                    .start();                           // 没挂任何 error 出口
            System.out.println("未被拦截？检查框架版本！");
        } catch (IllegalConfigurationException e) {
            System.out.println("start() 拦截：" + e.getMessage());
        }

        // 体检二：每个回调最多挂一次——重复注册注册期不报，start() 才报
        System.out.println("== 体检二：回调重复注册 ==");
        TokenStream stream2 = narrator.explain("递归");
        stream2.onPartialResponse(token -> { })         // 第一次注册
                .onCompleteResponse(resp -> { })
                .ignoreErrors();                        // error 出口先挂上（合规）
        stream2.onPartialResponse(token -> { });        // 同一个回调再挂一次——注册期静默放行
        System.out.println("两次注册都未报错（IDE 不报、藏在运行期）");
        try {
            stream2.start();
            System.out.println("未被拦截？检查框架版本！");
        } catch (IllegalConfigurationException e) {
            System.out.println("start() 拦截：" + e.getMessage());
        }
    }
}
```

预期输出（**确定性·实跑原文**）：

```text
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
tell() 返回：dev.langchain4j.service.AiServiceTokenStream（尚未 start，零 HTTP）
== 体检一：error 出口缺失 ==
start() 拦截：One of [onError, ignoreErrors] must be invoked on TokenStream exactly 1 time
== 体检二：回调重复注册 ==
两次注册都未报错（IDE 不报、藏在运行期）
start() 拦截：One of [onPartialResponse, onPartialResponseWithContext] can be invoked on TokenStream at most 1 time
```

两个读点：`tell()` 返回的具体类是 `dev.langchain4j.service.AiServiceTokenStream`（jar 实证）——"start 前都是声明"不是比喻，是这个真实对象的生命周期；两条 `start()` 拦截文案与 §6 硬规则一一对应（error 出口恰好一个 / 每个回调至多一次），且都发生在**注册成功之后**——这正是"IDE 不报、藏在运行期"的实跑形态。

#### 场景四：电商零售——售后工单分类接口（LLM·形态档）

- **业务现场**：售后工单进来先分类再路由（物流/退换/发票/安全），分类能力被 App 客服、小程序、电话坐席三条线复用。
- **痛点**：Prompt 拼接散落在三条业务线里，改一次口径要全局搜代码；新业务线接入等于再抄一遍。
- **落点**：§3 模板变量体系——`@SystemMessage` 定角色与标签集，`@UserMessage` 三参模板 + `@V` 逐参表态，业务层只见方法签名、不见 Prompt。
- **设计要点**：标签集写进 system 模板、语境参数（订单状态/渠道）走 `@V`——三个参数个个表态、没有裸参数；分类词表变更只改注解一处。

```java
// src/main/java/test/test86/Scene04TicketClassifier.java
package test.test86;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * 场景四：电商零售——售后工单分类接口（多参模板契约）。
 * 分类逻辑以接口方法对外暴露：调用方只见"传三个参数、拿一个标签"，
 * Prompt 拼接全部由模板变量体系在代理内部完成——业务层零 Prompt 代码。
 */
public class Scene04TicketClassifier {

    // 售后问题分类契约：三个参数各归其位——投诉原文、订单状态、进线渠道
    interface TicketClassifier {
        @SystemMessage("""
                你是电商售后工单分类器。把用户问题归入以下标签之一并只输出标签：
                物流咨询 / 退换货 / 发票开具 / 账户安全 / 其他
                """)
        @UserMessage("""
                用户问题：{{question}}
                订单状态：{{orderStatus}}
                进线渠道：{{channel}}
                """)
        String classify(@V("question") String question,
                        @V("orderStatus") String orderStatus, // 订单状态改变分类语境
                        @V("channel") String channel);        // 渠道影响话术与优先级
    }

    public static void main(String[] args) {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY")) // LLM 场景：真实 Key 才有回复
                .modelName("deepseek-chat")
                .build();
        TicketClassifier classifier = AiServices.create(TicketClassifier.class, model);

        // 同一契约在不同语境下复用——三个参数进模板各就各位，没有"裸参数"
        String label = classifier.classify(
                "下单三天了还没发货，抢的礼物怕赶不上了", "已付款未发货", "App 客服");
        System.out.println("分类标签: " + label);
    }
}
```

预期输出（**形态档**，以实际返回为准）：

```text
分类标签: （五个标签之一，如"物流咨询"——只输出标签本身，无前后缀解释）
```

判定标准：输出是且仅是一个标签词。若模型附带了解释，先查 `@SystemMessage` 的"只输出标签"约束是否被改动。

#### 场景五：金融审计——单次问答成本台账（LLM·形态档）

- **业务现场**：合规问答每问都要留痕：答案进档案、token 进成本台账、结束原因进异常监控——三样来自同一次调用。
- **痛点**：返回 String 拿不到用量，台账只能事后补估；审计要求"计量与生成同源"，补估过不了合规检查。
- **落点**：§4 `Result<T>` 原样交付档——内容 + `tokenUsage()` + `finishReason()` 一次拿全；usage 缺失记 UNKNOWN 而不是 NPE（§4 失败排查的落地形态）。
- **设计要点**：台账行固定四件套（结论/输入/输出/结束原因）；`tokenUsage()` 判空分支吸收"供应商不回 usage"的差异——DeepSeek 兼容端点会回，其他端点不一定。

```java
// src/main/java/test/test86/Scene05AuditLedger.java
package test.test86;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * 场景五：金融审计——单次问答的成本台账（Result<T> 原样交付档）。
 * 合规问答要"答案 + 用量 + 结束原因"一起进台账：返回类型声明成 Result<String>，
 * 一次调用同时拿到三样，token 计量才有归因依据；usage 缺失记 UNKNOWN 而不是 NPE。
 */
public class Scene05AuditLedger {

    interface ComplianceAnalyst {
        @SystemMessage("你是合规分析师，引用具体条款编号作答，不超过两句话")
        @UserMessage("{{question}}")
        Result<String> analyze(@V("question") String question); // 内容 + 全套元数据
    }

    public static void main(String[] args) {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY")) // LLM 场景：真实 Key 才有回复
                .modelName("deepseek-chat")
                .build();
        ComplianceAnalyst analyst = AiServices.create(ComplianceAnalyst.class, model);

        Result<String> result = analyst.analyze("对外营销材料使用客户画像数据，需满足哪些合规要求？");

        // 审计台账四件套：正文、输入/输出 token、结束原因——每问一行台账，成本可归因
        System.out.println("结论: " + result.content());
        if (result.tokenUsage() == null) {
            // 部分兼容端点不回传 usage——台账记 UNKNOWN 而不是抛 NPE（供应商差异非框架缺陷）
            System.out.println("输入Token: UNKNOWN（供应商未回传 usage）");
            System.out.println("输出Token: UNKNOWN");
        } else {
            System.out.println("输入Token: " + result.tokenUsage().inputTokenCount());
            System.out.println("输出Token: " + result.tokenUsage().outputTokenCount());
        }
        System.out.println("结束原因: " + result.finishReason()); // STOP/LENGTH/内容拦截各不相同
    }
}
```

预期输出（**形态档**，以实际返回为准）：

```text
结论: （一句引用条款编号的合规答复，不超过两句话）
输入Token: （整数；usage 缺失时为 UNKNOWN）
输出Token: （整数）
结束原因: STOP（被内容拦截等情形时为其他枚举值）
```

#### 场景六：IT 运维——三路故障摘要并发汇总（LLM·形态档）

- **业务现场**：值班面板每次刷新要把三路活动告警各压成一句话结论；面板刷新间隔 15 秒，摘要必须赶在下次刷新前齐。
- **痛点**：三路串行调用的总耗时是各路之和，高峰期一次刷新要 20-40 秒，刷新节奏全乱。
- **落点**：§4 异步档——`CompletableFuture` 调用即返回，三路并发压进同一时间窗（总耗时≈最慢一路）；`allOf().get(30, SECONDS)` 是超时总闸。
- **设计要点**：值班脚本只认"要么全有、要么告警"——任一路拖垮就整批超时报错，不给半成品面板；异步能力由 `OpenAiChatModel` 的 `chatAsync` 链路提供（§4 异步档）。

```java
// src/main/java/test/test86/Scene06IncidentDigest.java
package test.test86;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 场景六：IT 运维——三路故障摘要并发汇总（CompletableFuture 异步档）。
 * 值班面板刷新时三路告警要同时摘要：异步档让调用线程立即拿 Future、
 * 三路请求并发压进同一时间窗——总耗时约等于最慢一路，而不是三路之和。
 */
public class Scene06IncidentDigest {

    interface IncidentSummarizer {
        @SystemMessage("把故障摘要压成一句不超过 30 字的结论，先说影响面")
        CompletableFuture<String> summarize(String incident); // 异步档：调用即拿 Future
    }

    public static void main(String[] args) throws Exception {
        var model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(System.getenv("MODEL_API_KEY")) // LLM 场景：真实 Key 才有回复
                .modelName("deepseek-chat")
                .build();
        IncidentSummarizer summarizer = AiServices.create(IncidentSummarizer.class, model);

        // 三路告警同时发起——调用线程不等第一路返回就发起第二、三路
        CompletableFuture<String> f1 = summarizer.summarize("华东区 API 网关 5xx 比例升至 40%，持续 6 分钟");
        CompletableFuture<String> f2 = summarizer.summarize("支付回调队列积压 12 万条，延迟 25 分钟");
        CompletableFuture<String> f3 = summarizer.summarize("对象存储 P99 读延迟从 80ms 涨到 900ms");

        // 30 秒总闸：任一路拖垮整批就超时报错——值班脚本只认"要么全有、要么告警"
        CompletableFuture.allOf(f1, f2, f3).get(30, TimeUnit.SECONDS);
        System.out.println("路1: " + f1.get());
        System.out.println("路2: " + f2.get());
        System.out.println("路3: " + f3.get());
    }
}
```

预期输出（**形态档**，以实际返回为准）：

```text
路1: （一句不超过 30 字的结论，先说影响面）
路2: （同上形态）
路3: （同上形态）
```

三行的**先后顺序固定**（按 f1/f2/f3 逐路取），哪路先完成都不影响顺序——汇总口径稳定，面板逐次刷新才有可比性。

❓ 一问自查：为什么场景一/二/三的预期输出能逐字照抄，场景四/五/六却只能给形态？（答案：前者代码路径里零模型调用——拦截发生在装配期或 `start()` 合同校验、先于任何 HTTP，输出由代码决定；后者的输出是模型生成内容，措辞每次不同——只能描述结构、以实际返回为准，demo 里绝不编造模型回复。）

## 8. 场景边界与架构师坑位

**适用场景**：稳定复用的 AI 能力（分类/抽取/翻译/摘要/助手）以接口注入业务层；需要构建期契约校验的团队协作；需要把 Prompt 外置化做版本管理的场景。

**不适用场景**：一次性脚本用低层 `chat(String)` 更直接；需要"每个请求动态换 Prompt 骨架"的极端定制，接口声明反而绕（用低层或 `chatRequestTransformer` 补）；HTTP 网关透传场景（Prompt 来自外部）不必过代理层。另：代理构建在启动期一次性完成、运行期开销极低——「反射慢」的顾虑通常不成立，但极端性能敏感场景自行权衡。

架构师坑位清单（生产前逐条自查）：

1. **`-parameters` 编译标志**：Maven 不开它，反射拿到的参数名是 `arg0/arg1`——工具参数名劣化 + 每类一条 WARN。全局配 `<maven.compiler.parameters>true</maven.compiler.parameters>`（pom 的 plugin configuration 层面），或每个参数都显式 `@P(name=)`/`@V`；
2. **`@Moderate` 与异步/响应式返回类型互斥**（build 即抛），且审核在返回前阻塞校验——要异步就别挂它；
3. **异步全链路要真异步**：记忆/RAG 是阻塞实现时显式失败（错误消息自带修复建议），不会自动甩线程池；
4. **多模块 import 口径**：`AiServices` 与 `service/*` 注解都在 `langchain4j` 主模块——只引 core 的纯低层项目用不了它们；
5. **`chatMemoryProvider` 与 `chatMemory` 别都配**：javadoc 说不允许，实际代码是后设者静默覆盖——配置review 时当冲突项看。

## 9. 规格参考：本篇用到的全部 API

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
| `Flow.Publisher<String>` / `<AiServiceStreamingEvent>` | — | 须自行订阅消费；配记忆时单订阅（§6），重试包在方法调用层 |

**什么时候不要用 AiServices**：运行期反射扫描有极端性能敏感的场景（代理构建在启动期一次性完成，运行期开销极低——但极端场景自行权衡）。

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

**变更史**：2026-10-15 初版（实证基线 = 本地仓库 langchain4j/langchain4j-core 1.22.0 jar javap + 离线源码 DefaultAiServices/AiServiceValidation/ServiceOutputParser/TokenStream 逐行核对）。2026-11-13 企业级场景补充（新 §7 企业级应用场景：15 行六行业速查总表 + 6 个重点场景 test86 纯 Java demo 工程〔场景一/二/三确定性 /tmp 实跑原文逐字取证〔含运行期报错文案〕，场景四/五/六 LLM 形态档编译验证零实跑零计费〕；**铁律 0 顺带修正 5 处时机口径**——裸参数表态、返回类型合法性、`@Moderate` 缺审核模型与 `TokenStream` 缺流式模型的拦截实证均在调用期（后者 `IllegalArgumentException: streamingChatModel cannot be null`）而非构建期，§1 口诀/§2 validate 分工/§3④/§6×2 同步修正，`LangChain4jManaged`/`InvocationParameters` 特殊参数类型桩模型实跑确认放行）；原 §7 场景边界/§8 规格参考顺移为 §8/§9，原 §10 小结编号不变——顺移后 §9 恰好补齐历史空缺、全篇连号，篇内 § 引用全落 §1-§6 零改挂）。
