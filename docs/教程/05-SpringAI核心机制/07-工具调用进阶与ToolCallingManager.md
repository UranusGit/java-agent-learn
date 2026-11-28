# 工具调用进阶与 ToolCallingManager

> **定位**：本文讲 Spring AI 2.0.0 **工具调用的执行管线**——不是 `@Tool` 怎么声明（那是基础篇的内容），而是：一次工具调用从 ChatClient 到模型、再到工具执行的**完整数据流**由哪些组件接力完成；`ToolCallingChatOptions` 如何在运行时装配工具池；`ToolCallingAdvisor` 的执行循环与 `returnDirect` 短路；`ToolCallingManager.executeToolCalls` 的源码级执行原子操作；`FunctionToolCallback` / `MethodToolCallback` 编程式注册；`toolContext` 身份传递；`ToolCallResultConverter` 返回值工程；错误回填（错误是输出不是异常）；动态工具注册；企业级自定义 `ToolCallingManager` 装饰器（HITL 审批与审计的官方落点）；以及**工具循环的边界控制**——轮次/墙钟/Token/结果截断/递归深度各自拦在哪一层、超限后用硬失败还是优雅收口（§10）；**递归循环语义与四对钩子扩展点**（§3.6）、**工具参数槽位增强 AugmentedToolCallbackProvider**（§6.5）、**30+ 工具的渐进披露 Tool Search**（§2.5，⚠ 2.0.1+ 形态）。读完这篇，你能对工具执行管线做任何一级的接管与改造。
>
> **怎么读这篇**：全篇沿一条动手主线走——五个 demo 层层加深（**注册工具看调用 → 裸管线手工循环 → 工具热上下线 → 审批审计装饰器 → 轮次墙钟守卫**），共用 §2.1 从空目录建起来的同一个工程，一路增量演化。每个 demo 先动手做、看到现象，再把现象背后的源码与规格讲透；夹在 demo 之间的 §3/§5/§6/§7 是规格与源码精读段，全部从你刚跑过的现象发问。没有环境跟跑也没关系：每个 demo 的预期现象都写在正文里（注明哪些行是确定性的、哪些随模型生成变化），读现象、学机制同样成立。
>
> **读者画像**：已经会用 `@Tool` 声明工具的中高级 Java 工程师；需要落地 HITL 审批、租户级工具池、工具审计、动态上下线等企业级能力的架构师。
>
> **前置阅读**：[教程 00-Agent基础与核心/03-工具调用]（`@Tool`/`@ToolParam` 声明式用法）、[教程 05-SpringAI核心机制/02-Advisor链与拦截器]（Advisor 链模型）。


## 1. 执行管线全景：2.0 的工具循环去哪了

本篇的动手主线先给全景——五个 demo 层层加深，每个只做一件事，知识跟着 demo 走（表中「带出的知识」就是对应小节的正文）：

| # | Demo | 在哪 | 做什么 | 你会看到什么 | 带出的知识 |
|---|------|------|--------|-------------|-----------|
| 1 | 注册工具看调用 | §2 | 空目录建工程，注册一个 `@Tool` 天气工具，问一句「北京今天多少度」 | 控制台打出 `[工具执行]` 日志行，回答里引用工具返回的数据 | 工程起步包、装配殊途同归于 options、执行管线四层接力 |
| 2 | 裸管线手工循环 | §4 | 同一句话不走 ChatClient：ChatModel 直调，再接 `ToolCallingManager` 手工循环 | 现象一：模型**停在 tool_calls**、工具根本不执行；现象二：自组循环后拿到完整回答 | 循环归属（§1.1 断言的现象级证明）、`executeToolCalls` 七步、手工循环三坑 |
| 3 | 工具热上下线 | §8 | 管理端注册/注销一个时间工具，不重启连问三次 | 无工具→模型如实说做不到；上线→工具执行日志+真实时间；下线→回到做不到 | 两级查找、resolver 兜底位、动态治理红线 |
| 4 | 审批审计装饰器 | §9 | 给退款工具挂 `GovernedToolCallingManager`：未批准→拒绝回填，批准→放行 | `[审计]` 日志逐笔留痕；第一问回答是「需审批」转述，批准后同一句话直接执行 | 装饰器落点、`ToolExecutionResult` 手工构造、审批状态机 |
| 5 | 轮次墙钟守卫 | §10.3 | 给循环装上轮次+墙钟双边界 | 超限后收到一句「停止调用工具」的收口文本，而不是异常栈 | 边界四落点、硬失败 vs 优雅收口 |

五个 demo 共用一个工程，一路增量演化；Demo 2/3/4 会把 §1.1 的断言、「模型可见面由谁决定」这些结论一一跑成可见现象。

### 1.1 一个反直觉的事实：ChatModel 不再跑循环

带着 1.x 记忆看 2.0.0，第一个要推翻的假设就是：「模型实现内部有工具执行循环，用 `internalToolExecutionEnabled` 开关控制」。

**这个开关在 2.0.0 已不存在。** 对本地 `spring-ai-model-2.0.0.jar` 的 `ChatOptions.class`、`ToolCallingChatOptions.class` 做字节码字符串扫描，找不到任何 `internalToolExecutionEnabled` 痕迹。更决定性的证据来自模型实现源码（`spring-ai-openai-2.0.0-sources.jar` 的 `OpenAiChatModel.internalCall`）：它只做**一次** API 调用——构造请求、发送、把响应包装成 `ChatResponse` 返回，**没有任何工具执行循环**。DeepSeek 模块同样如此（`spring-ai-deepseek-2.0.0-sources.jar` 中搜不到 `executeToolCalls` 调用）。

那循环去哪了？答案是：**上移到了 ChatClient 侧的 `ToolCallingAdvisor`**。`ChatModel` 退化为「单程运输」——把 `ToolDefinition` 填进请求体、把响应里的 `tool_calls` 解析出来交给上层；「看到工具调用 → 执行工具 → 把结果拼回对话 → 再问模型」的循环由 Advisor 层拥有。

这不是简单的代码搬家，而是架构语义的变化：

| 维度 | 1.x（模型内循环） | 2.0.0（Advisor 循环） |
|------|------------------|----------------------|
| 循环拥有者 | 各 ChatModel 实现（重复实现 N 次） | `ToolCallingAdvisor`（一处实现，全模型共享） |
| 接管执行的方式 | 装饰 ChatModel，或开开关 | 装饰 `ToolCallingManager`（单一执行入口） |
| 循环对 Advisor 链可见性 | 不可见（链上 Advisor 每轮无感知） | 循环在链内，`returnDirect` 可短路整条链 |
| 开关 | `internalToolExecutionEnabled` | **无此开关**——`options` 不是 `ToolCallingChatOptions` 时循环自动跳过 |

这条断言不用背——Demo 2（§4）会把它跑成你亲眼看到的现象：ChatModel 直调同一句话，模型停在 `tool_calls`，工具根本不会执行。

> **想深入？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]**：Advisor 链的执行顺序、`@Order` 语义与短路模型——本文的循环就嵌在那条链里。

### 1.2 接力结构：装配、循环、执行、运输四类组件

2.0.0 的一次带工具的对话，由四类组件接力完成，每层职责单一：

```mermaid
sequenceDiagram
    participant CC as ① 装配层 ChatClient
    participant AD as ② 循环层 ToolCallingAdvisor
    participant TM as ③ 执行层 ToolCallingManager
    participant CM as ④ 运输层 ChatModel

    CC->>AD: ToolCallingChatOptions<br/>（.tools()/.toolContext()/.options() 经 DefaultChatClientUtils 统一合并）
    loop do-while：调链后判断 hasToolCalls
        AD->>TM: resolveToolDefinitions（把工具定义交给请求侧）
        AD->>CM: 单程 Prompt（请求体填 tools 定义）
        CM-->>AD: ChatResponse（响应解析出 tool_calls）
        alt returnDirect == true
            AD-->>CC: buildGenerations 短路返回
        else 存在工具调用
            AD->>TM: executeToolCalls(prompt, chatResponse)
            Note over TM: 逐个执行工具、拼 ToolResponseMessage<br/>异常回填、重建对话历史
            TM-->>AD: ToolExecutionResult
        end
    end
```

理解这张图，后续所有 API 都有了坐标：你在哪一层做改造，决定了你该实现哪个接口。Demo 1 走完 ①→②→③→④ 全程（你对 `getWeather` 的提问就沿着这四层走了一圈）；Demo 2 把 ② 摘掉亲手接回；Demo 3/4/5 全部改造发生在 ③。

### 1.3 本文的实证基准

与全体系一致，本文每一个类、每一个方法签名都经过本地 jar 的 `javap` 实证（版本 `2.0.0`，与 `pom.xml` 声明一致；类名均在 `org.springframework.ai` 包下，表中使用短名），核心清单：

| 类 | 关键成员（实证签名） |
|------|------|
| `model.tool.ToolCallingManager` | `resolveToolDefinitions(ToolCallingChatOptions)` / `executeToolCalls(Prompt, ChatResponse)` / `static builder()` |
| `model.tool.DefaultToolCallingManager` | 构造器 `(ObservationRegistry, ToolCallbackResolver, ToolExecutionExceptionProcessor)` |
| `model.tool.ToolCallingChatOptions` | `getToolCallbacks()` / `getToolContext()` / `mutate()` / `static builder()` / `static mergeToolCallbacks` / `static mergeToolContext` / `static validateToolCallbacks` |
| `model.tool.ToolExecutionResult` | `conversationHistory()` / `returnDirect()` / `static buildGenerations(...)`；常量 `FINISH_REASON = "returnDirect"` |
| `chat.client.advisor.ToolCallingAdvisor` | 实现 `CallAdvisor, StreamAdvisor, ToolAdvisor`；`DEFAULT_ORDER = HIGHEST_PRECEDENCE + 300`；Builder：`toolCallingManager / toolExecutionEligibilityChecker / advisorOrder / conversationHistoryEnabled / disableInternalConversationHistory`；protected 钩子族 `doInitializeLoop / doBeforeCall / doAfterCall / doFinalizeLoop`（±Stream 变体，§3.6） |
| `model.tool.ToolExecutionEligibilityChecker` | `Function<ChatResponse, Boolean>` + `default isToolCallResponse(ChatResponse)` |
| `tool.ToolCallback` | `getToolDefinition()` / `call(String)` / `default call(String, ToolContext)` |
| `tool.definition.ToolDefinition` | `name()` / `description()` / `inputSchema()` / `static builder()` |
| `tool.function.FunctionToolCallback` | `static builder(String, BiFunction/Function/Supplier/Consumer)` 四重载；Builder：`description / inputType / inputSchema / toolMetadata / toolCallResultConverter` |
| `tool.method.MethodToolCallback` | 构造器 `(ToolDefinition, ToolMetadata, Method, Object, ToolCallResultConverter)` |
| `tool.execution.ToolCallResultConverter` | `convert(Object, Type)` |
| `tool.execution.ToolExecutionExceptionProcessor` | `process(ToolExecutionException)` → `String` |
| `tool.resolution.ToolCallbackResolver` | `resolve(String)` → `ToolCallback` |
| `chat.model.ToolContext` | 构造器 `(Map<String, Object>)` + `getContext()` |
| `support.ToolCallbacks` | `static from(Object...)` → `ToolCallback[]` |

> 上表是**类级索引**；下文在各 API 首次使用处给出**完整规格**（参数表/默认值/返回值/异常）：`ToolCallingChatOptions.Builder` 见 §2.3，`DefaultToolCallingManager.Builder` 见 §3.1，`ToolExecutionResult` 见 §4.3，`@Tool`/`@ToolParam` 全属性见 §6.3。

> **真实 API 基准**：完整对照表与常见错误形态见 [教程 23-SpringAI2-API基准/02-Tool与Observation真实API]。


## 2. Demo 1：注册一个工具，看模型真的调它（装配点：ToolCallingChatOptions）

### 2.1 从零建工程：空目录到一次工具调用

Demo 1 的目标小到不能再小：**注册一个 `@Tool` 工具，问一句天气，亲眼看模型发起工具调用**。不装配 options、不碰源码——先把「声明一个工具 → 模型决定调它 → 拿到结果回答用户」这条最短链跑通，它是后面一切接管与改造的地基。

**假设你手里就是一个空目录**。整个工程一共五个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
tool-call-demo/
├── pom.xml                                       # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/toolcall/
    │   ├── ToolCallDemoApplication.java          # 启动类：Spring Boot 应用的入口
    │   ├── WeatherTools.java                     # Demo 1 主角：一个 @Tool 工具（演示桩）
    │   └── ToolCallDemoRunner.java               # 发起提问：问一句天气，看模型调工具
    └── resources/
        └── application.yml                       # 配置文件：模型三要素（密钥/端点/模型名）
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
    <artifactId>tool-call-demo</artifactId>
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
        <!-- WebFlux 栈：§2.4/§6.3 的 REST 端点跑在响应式容器上（本体系主栈，非 MVC） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模型 starter：自动装配 ChatModel 与 ChatClient.Builder；
             接 DeepSeek 等兼容端点不用换依赖，application.yml 里 base-url 改指向即可 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-model-openai</artifactId>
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

**② 启动类全文**（`src/main/java/com/example/toolcall/ToolCallDemoApplication.java`）：

```java
package com.example.toolcall;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ToolCallDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(ToolCallDemoApplication.class, args);
    }
}
```

**③ 工具全文**（`src/main/java/com/example/toolcall/WeatherTools.java`——`@Tool`/`@ToolParam` 的全部属性规格在 §6.3，这里先用最常见形态）：

```java
package com.example.toolcall;

// Spring AI 2.0.0
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/** Demo 1 的工具：一个 @Tool 方法。演示桩——返回固定数据，专注看「模型发起调用」这件事本身 */
public class WeatherTools {

    @Tool(description = "查询指定城市的实时天气（天气现象、气温、风力）")
    public String getWeather(
            @ToolParam(description = "城市名，例如：北京") String city) {
        // 工具执行日志：这行 println 出现 = 模型真的发起了工具调用（Demo 1 的核心现象）
        System.out.println("[工具执行] getWeather 被调用，city = " + city);
        return "晴，气温 12°C，西北风 3 级";   // 演示桩：真实实现应在这里调用气象 API
    }
}
```

**④ 提问入口全文**（`src/main/java/com/example/toolcall/ToolCallDemoRunner.java`——容器就绪后自动执行一次，控制台直接看现象）：

```java
package com.example.toolcall;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring AI 2.0.0 — Demo 1：注册一个 @Tool 工具，问一句，看模型发起工具调用 */
@Configuration
public class ToolCallDemoRunner {

    @Bean
    CommandLineRunner firstToolCall(ChatClient.Builder builder) {
        ChatClient chatClient = builder.build();
        return args -> {
            System.out.println(">>> 提问：北京今天多少度？出门要加衣服吗？");
            String answer = chatClient.prompt()
                    .user("北京今天多少度？出门要加衣服吗？")
                    .tools(new WeatherTools())   // 注册工具：把 @Tool 对象交给框架反射扫描
                    .call()
                    .content();
            System.out.println("<<< 回答：" + answer);
        };
    }
}
```

**⑤ application.yml 全文**（`src/main/resources/application.yml`——模型三要素：密钥、端点、模型名）：

```yaml
# application.yml — 模型三要素：密钥、端点、模型名
spring:
  application:
    name: tool-call-demo                 # 应用名：日志与运维标识
  ai:
    openai:
      api-key: ${MODEL_API_KEY}         # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误（fail-fast）
      base-url: https://api.deepseek.com   # DeepSeek 的 OpenAI 兼容端点：SDK 在其后拼接 chat/completions
      chat:
        model: deepseek-chat               # 2.0.0 的键是 chat.model（1.x 的 chat.options.model 中缀已废弃——层级写错键会无声失效）
```

到这里工程已经能跑。启动它，看 Demo 1 的核心现象：

```bash
export MODEL_API_KEY=你的密钥    # 密钥从环境变量注入，不进代码
mvn spring-boot:run                 # 看到 Started ToolCallDemoApplication 后等 Runner 输出
```

预期输出（形如下面这样——模型的措辞每次生成可能不同，**确定性的现象是中间那行 `[工具执行]` 日志：它只在工具真的被模型发起调用时出现**）：

```text
>>> 提问：北京今天多少度？出门要加衣服吗？
[工具执行] getWeather 被调用，city = 北京
<<< 回答：北京今天 12°C、晴，有 3 级西北风——气温偏低，建议穿厚外套或薄羽绒服。
```

一行失败排查：**没看到 `[工具执行]` 日志但回答正常**——说明模型这次没决定调工具（模型自主决策是概率行为；可在问题里加「用工具查」再试；「不调工具」的边界讨论见 §13）；**回答报 401/占位符错误**——先查 `echo $MODEL_API_KEY` 是否生效。

工具生效了。但 `.tools(new WeatherTools())` 这一行在框架里去了哪？下一节拆。

### 2.2 两条装配路径，殊途同归于 options

Demo 1 里你只写了 `.tools(new WeatherTools())` 一行，工具就生效了——它和「显式配 options」不是两条平行世界。基础篇讲过 `ChatClient` 的便捷方法 `.tools()`（旧 `.toolCallbacks()` 三个重载已 `@Deprecated(forRemoval=true)`、统一并入 `.tools()`）。进阶视角下要明白：**这些便捷方法不是独立通道，它们最终全部汇入 `ToolCallingChatOptions`**。`DefaultChatClientUtils` 的装配源码（`spring-ai-client-chat-2.0.0-sources.jar`）清晰地展示了这条汇聚链：

```java
// spring-ai-client-chat-2.0.0 DefaultChatClientUtils（框架源码，非业务代码）
ChatOptions.Builder<?> builder = inputRequest.getChatModel().getOptions().mutate();
if (inputRequest.getOptionsCustomizer() != null) {
    builder = builder.combineWith(inputRequest.getOptionsCustomizer());   // .options(xxx) 传入的 Builder 在这里合并
}
if (builder instanceof ToolCallingChatOptions.Builder<?> tbuilder) {
    List<ToolCallback> toolCallbacks = new ArrayList<>(inputRequest.getToolCallbacks());
    for (var provider : inputRequest.getToolCallbackProviders()) {
        toolCallbacks.addAll(java.util.List.of(provider.getToolCallbacks()));   // .toolCallbacks(provider) 惰性解析
    }
    if (!toolCallbacks.isEmpty()) {
        ToolCallingChatOptions.validateToolCallbacks(toolCallbacks);   // 重名校验，框架自动做
        tbuilder.toolCallbacks(toolCallbacks);                          // .tools() 收集的回调统一塞进 options
    }
    if (!inputRequest.getToolContext().isEmpty()) {
        tbuilder.toolContext(inputRequest.getToolContext());            // .toolContext() 同样汇入 options
    }
}
ChatOptions processedChatOptions = builder.build();
```

三个结论从这里直接读出来：

1. **`.options()` 接受的是 Builder，不是 options 对象**——`ChatClient.ChatClientRequestSpec` 的真实签名是 `<B extends ChatOptions.Builder<?>> ChatClientRequestSpec options(B customizer)`。传入的 Builder 通过 `combineWith` 与模型默认 options 合并。所以**不要调用 `.build()` 再传**。
2. **重名校验是自动的**——`validateToolCallbacks` 在这条链里被调用，同名工具重复注册会在请求装配期直接抛异常。
3. **工具能否生效，取决于模型默认 options 是否是 `ToolCallingChatOptions`**——`OpenAiChatOptions implements ToolCallingChatOptions`（javap 实证），所以 OpenAI 模型下一切顺理成章；若某个模型实现的默认 options 不具备工具能力，`.tools()` 收集的回调将无处安放。
4. **`defaultTools` 与 per-call `.tools(...)` 是并集，不是覆盖**——官方口径（tools.adoc *Passing tools*）：per-call 的工具**追加**到 client 的默认工具后面，合并后仍走上面的 `validateToolCallbacks` 重名校验。§2.4 的租户池与 `.defaultTools(...)` 并存时，模型实际可见面 = 两层并集——做权限裁剪时别把"请求级没带 = 默认层也收走"想当然。⚠ 边界：**裸 ChatModel 路径相反**——请求级 `options.toolCallbacks` 是**整体替换**模型默认 options 里的工具（官方 chatmodel-tool-calling 页 *Override semantics* 同口径），不追加。

### 2.3 options 直接装配：显式写法

绕过便捷方法直接装配 options 是运行时动态决定工具集的正门——Demo 3（§8）按请求从注册表装配工具池，走的正是这条正门。注意语法差异（传 Builder 不 build）：

```java
import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

/**
 * 运行时装配工具：options 显式写法。
 * 注意：.options() 的参数是 Builder（源码签名为
 * {@code <B extends ChatOptions.Builder<?>> options(B customizer)}），
 * 内部经 combineWith 与模型默认 options 合并——不要调用 .build()。
 */
public String ask(ChatClient chatClient, List<ToolCallback> runtimeTools, String question) {
    return chatClient.prompt()
            .user(question)
            .options(ToolCallingChatOptions.builder()
                    .temperature(0.2)
                    .maxTokens(1024)
                    .toolCallbacks(runtimeTools))
            .call()
            .content();
}
```

与便捷写法的等价关系：`.toolCallbacks(runtimeTools)` 等价于把 `runtimeTools` 交给装配链塞进 options；区别在于 options 写法还能**同时**携带 `temperature`、`maxTokens` 等采样参数，一次合并、一次构建。

`ToolCallingChatOptions.Builder` 的完整方法面（javap 实证，`spring-ai-model-2.0.0`；均非必填、不设则继承模型默认 options 的值）——这张表回答「builder 上到底能配什么、参数是什么类型」：

| 方法 | 参数类型 | 含义 |
|------|---------|------|
| `toolCallbacks(List<ToolCallback>)` / `toolCallbacks(ToolCallback...)` | 列表 / 可变参（两个重载） | 本次请求可用的工具池——两套写法殊途同归 |
| `toolContext(Map<String,Object>)` / `toolContext(String, Object)` | Map / 单键值（两个重载） | 传给工具的调用方上下文（§6 详解） |
| `model(String)` | `String` | 覆盖 ChatModel 默认模型 |
| `temperature(Double)` | `Double` | 采样温度，越低越确定 |
| `maxTokens(Integer)` | `Integer` | 单次生成 Token 上限 |
| `topP(Double)` / `topK(Integer)` | `Double` / `Integer` | 核采样截断参数 |
| `frequencyPenalty(Double)` / `presencePenalty(Double)` | `Double` | 重复惩罚（频率/存在） |
| `stopSequences(List<String>)` | `List<String>` | 命中即提前终止生成 |
| `build()` | —— | 构建 `ToolCallingChatOptions`；注意 §2.2 的结论——`.options()` 入参要 Builder 本身，这条链上**不要**调用它 |

> 采样参数族（`model` 到 `stopSequences`）声明自父接口 `ChatOptions.Builder`，`ToolCallingChatOptions.Builder<B>` 以抽象方法重声明后返回自身类型——所以可以链式连续调用。

### 2.4 企业级样例①：按租户装配工具池

多租户场景下，「每个租户能用哪些工具」是运行时才能回答的问题——订阅档位、灰度白名单、合规区域都影响工具池。正确做法是：启动时扫描注册**全量候选工具**到目录，请求期按租户身份**裁剪出本次可用的子集**，装配进 `ToolCallingChatOptions`：

```java
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbacks;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.stereotype.Component;

/**
 * 租户工具池：启动期注册全量候选，请求期按租户裁剪。
 * 工具用 @Tool 注解声明（声明式写法见教程 00-Agent基础与核心/03-工具调用），
 * 经 ToolCallbacks.from 反射成 ToolCallback 数组入目录。
 */
@Component
public class TenantToolRegistry {

    /** 全量候选工具目录：工具名 → 回调实例 */
    private final Map<String, ToolCallback> catalog = new ConcurrentHashMap<>();

    /** 租户 → 可用工具名集合（生产环境来自配置中心/数据库，此处示意内存版） */
    private final Map<String, Set<String>> tenantGrants = new ConcurrentHashMap<>();

    /** 启动期注册：把所有候选工具收入目录
     *  （OrderQueryTools/RefundTools/ReportTools 是你的业务工具类——最小形态：
     *    每个 class 里放若干 @Tool(description="...") public 方法，此处从简不展开） */
    public TenantToolRegistry(
            OrderQueryTools orderTools,
            RefundTools refundTools,
            ReportTools reportTools) {
        for (ToolCallback cb : ToolCallbacks.from(orderTools, refundTools, reportTools)) {
            catalog.put(cb.getToolDefinition().name(), cb);
        }
    }

    /** 请求期装配：按租户授权裁剪出本次工具池 */
    public List<ToolCallback> resolveFor(String tenantId) {
        Set<String> granted = tenantGrants.getOrDefault(tenantId, Set.of());
        List<ToolCallback> pool = new ArrayList<>();
        for (String name : granted) {
            ToolCallback cb = catalog.get(name);
            if (cb != null) {
                pool.add(cb);
            }
        }
        return pool;
    }

    /** 运行时调整授权（配置中心回调触发） */
    public void grant(String tenantId, Set<String> toolNames) {
        tenantGrants.put(tenantId, Set.copyOf(toolNames));
    }
}
```

调用点（WebFlux 端点内完成按租户装配；`Mono.fromSupplier` 把阻塞的 `call()` 移出 EventLoop）：

```java
import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
public class TenantChatController {

    private final ChatClient chatClient;
    private final TenantToolRegistry toolRegistry;

    public TenantChatController(ChatClient.Builder builder, TenantToolRegistry toolRegistry) {
        this.chatClient = builder.build();
        this.toolRegistry = toolRegistry;
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestHeader("X-Tenant-Id") String tenantId, @RequestParam String q) {
        List<ToolCallback> pool = toolRegistry.resolveFor(tenantId);
        return Mono.fromSupplier(() -> chatClient.prompt()
                .user(q)
                .options(ToolCallingChatOptions.builder().toolCallbacks(pool))
                .call()
                .content());
    }
}
```

两个架构要点：**未授权的工具根本不出现在 `ToolDefinition` 列表里**——模型连「知道有这个工具」的机会都没有，比「执行期拦截」安全一级（提示注入无法诱导模型调用它看不见的工具）；**裁剪发生在请求期**，授权变更即时生效，不需要重启。

> **想深入？→ [教程 11-企业级架构主干/07-多租户隔离与资源治理]**：租户数据隔离、配额与工具权限的完整分层设计。
> **想深入？→ [教程 18-调优实战与方法论/05-工具调优下：执行与治理]**：工具过载治理——池子不是越大越好，模型在 20+ 工具的选择正确率会显著下降。

### 2.5 池子太大了怎么办：Tool Search 渐进披露（⚠ 2.0.1+ 形态）

§2.4 结尾埋了一个问题：裁剪能解决「不该见的工具」，解决不了「都该见但太多」——多 server MCP 场景下，一个会话聚合几百个工具定义，全部随请求发送的代价官方给过数字：50+ 工具的目录在对话开始前就吃掉 **55,000+ Token**，30+ 同类工具下模型的选择正确率显著下降。官方解法是 **Tool Search（渐进工具披露）**：工具定义不再全量前置发送，而是模型按需检索、增量领取。

**⚠ 版本边界（先说死）**：`ToolSearchToolCallingAdvisor` 及配套构件是 **2.0.1+ 引入**——BOM 2.0.0 虽已收录构件（`spring-ai-tool-search-{advisor,tool,tool-advisor,tool-lucene,tool-vectorstore}` 五件，BOM pom 实证），但本地 jar 未下载、类签名未按铁律 0 实证（`spring-ai-client-chat-2.0.0.jar` 全量检索 `toolsearch` 零命中——2.0.0 的核心包里没有这个 advisor）。本节只讲**机制与配置形态**（取自官方 2.0.1 文档），不把任何签名当 2.0.0 API 写；2.0.0 上要做同样的事，路径是 §3.6 的钩子子类——官方实现本身就是 `ToolCallingAdvisor` 子类，扩展点在 2.0.0 齐备。

**机制（五步）**：

1. **索引**：会话开始时（`doInitializeLoop`，每会话一次），把全部注册工具索引进 `ToolIndex`，**不发送任何工具定义**；
2. **注入检索工具**：首请求只带一个内置的 `toolSearchTool` 定义；
3. **模型检索**：模型需要某能力时，用自然语言查询调用 `toolSearchTool`；
4. **扩展**：`ToolIndex` 返回匹配的工具定义，追加进对话供下一轮使用；
5. **正常调用**：模型拿着领到的定义发起常规工具调用，`ToolCallingManager` 照常执行。

索引按**会话隔离**（默认从 advisor context 的 `ChatMemory.CONVERSATION_ID` 键取会话号，可用 `session-id-key-name` 换键——与记忆 Advisor 共用同一个参数即「免费」获得会话作用域），并按 LRU 策略驱逐（默认上限 1000 个活跃会话，可换 TTL/组合策略）。

**启用形态（2.0.1+ 配置，逐项标注）**：引入 starter `spring-ai-starter-tool-search-advisor`（内含 Lucene 与自动装配），开一个键即可——自动装配会产出一个 `ToolSearchToolCallingAdvisor.Builder` Bean，以 `ToolCallingAdvisor.Builder<?>` 类型顶替默认 Builder（`@ConditionalOnMissingBean` 让位机制，与 §8.1 的自定义装配同一缝），业务代码零改动：

| 配置键（⚠ 2.0.1+） | 默认值 | 作用 |
|------|------|------|
| `spring.ai.chat.client.tool-search-advisor.enabled` | `false`（默认关） | 总开关：true 即用 ToolSearch 替换默认 ToolCallingAdvisor |
| `...tool-search-advisor.tool-index-type` | `regex` | 索引实现三选一（见下表） |
| `...tool-search-advisor.max-results` | `null`（模型自定，内置提示建议 5） | 每次检索最多返回几个工具定义 |
| `...tool-search-advisor.reference-tool-name-accumulation` | `true` | 跨轮累积已发现工具名（false = 只用最近一轮结果） |
| `...tool-search-advisor.session-id-key-name` | `chat_memory_conversation_id` | 会话号的 context 键 |
| `...tool-search-advisor.advisor-order` | `HIGHEST_PRECEDENCE + 300` | 与默认 ToolCallingAdvisor 同位 |

| 索引类型（`tool-index-type`） | 实现 | 依赖要求 | 适合 |
|------|------|------|------|
| `regex`（默认） | `RegexToolIndex` | 零额外依赖 | 工具名有命名规范（`get_*_data`），零成本起步 |
| `lucene` | `LuceneToolIndex` | `org.apache.lucene:lucene-core`（starter 已带） | 关键词精确匹配，检索快、无需嵌入模型 |
| `vector` | `VectorToolIndex` | 容器里有 `VectorStore` Bean | 自然语言模糊查询（「帮我查订单状态」这类不提工具名的问法） |

**适用 / 不适用**（官方口径）：适用 = 10+ 工具、工具定义超 10K Token、多 server MCP 大目录、出现过选错工具的症状；不适用 = 工具少于 10 个、所有工具每会话高频使用、定义很紧凑（检索往返本身的开销超过省下的 Token）。官方基准（来源：[spring.io 博客 Smart Tool Selection, 2025-12-11](https://spring.io/blog/2025/12/11/spring-ai-tool-search-tools-tzolov)）：OpenAI/Anthropic/Gemini 三家实测 **34–64% Token 降幅**，目录访问能力不缩水。

与本文既有机制的衔接：渐进披露解决「模型看见什么」，§2.4 的裁剪解决「会话允许什么」——两层正交，先裁剪后披露；替换掉的只是「可见面的投递方式」，`executeToolCalls` 执行链、`ToolCallbackResolver` 兜底查找（§8.2）全部不变。

> **想深入？→ [教程 05-SpringAI核心机制/10-MCP协议]**：多 server MCP 的工具聚合与重名消解——几百个工具定义正是从那里长出来的。
> 2.0.0 上自实现渐进披露走钩子子类路线，见 §3.6（官方 ToolSearch 实现正是这条路径的样板）。


## 3. ToolCallingAdvisor：执行循环的真正拥有者

Demo 1 里你没有写任何 Advisor 代码，工具循环却发生了——谁在跑？本节拆解那个「你没写但它一直在跑」的组件：默认装配、循环逐段精读、循环条件与历史策略。Demo 2（§4）会把这套循环摘出来手工重放一遍。

### 3.1 默认装配：你没用它，但它一直在

`ChatClient.builder(chatModel)` 内部会自动装配一个 `ToolCallingAdvisor`。`DefaultChatClientBuilder` 构造器源码：

```java
// spring-ai-client-chat-2.0.0 DefaultChatClientBuilder（框架源码）
toolCallingAdvisorBuilder = Objects.requireNonNullElse(toolCallingAdvisorBuilder,
        ToolCallingAdvisor.builder()
            .toolCallingManager(ToolCallingManager.builder().observationRegistry(observationRegistry).build()));
```

也就是说：默认 `ToolCallingManager` 是 `DefaultToolCallingManager`，共用你传给 ChatClient 的 `ObservationRegistry`。这个默认值解释了「为什么我没配任何东西，工具也能循环执行」。

顺带澄清一个迁移陷阱：`ToolCallAdvisor` 在 2.0.0 已标记 `@Deprecated(since = "2.0.0", forRemoval = true)`（javap 实证），新名字就是 `ToolCallingAdvisor`，二者同构。

`ToolCallingManager` 接口本身只有两个抽象方法加一个静态工厂（javap 实证）——`resolveToolDefinitions(ToolCallingChatOptions)` 返回 `List<ToolDefinition>`、`executeToolCalls(Prompt, ChatResponse)` 返回 `ToolExecutionResult`；`static builder()` 返回的就是 `DefaultToolCallingManager.Builder`（接口上没有独立的 Builder 嵌套类型）。Builder 的完整方法面（javap 实证）——这张表回答「接管默认 Manager 时，三个配置位各管什么」：

| 方法 | 参数类型 | 默认行为 | 含义 |
|------|---------|---------|------|
| `observationRegistry(ObservationRegistry)` | Micrometer 观测注册表 | 不设则无观测 | `TOOL_CALL` Observation 的挂点（§4.3 第 6 步） |
| `toolCallbackResolver(ToolCallbackResolver)` | 工具解析器 | `DelegatingToolCallbackResolver(List.of())` 空链 | 两级查找的兜底位——动态注册就挂这（§8） |
| `toolExecutionExceptionProcessor(ToolExecutionExceptionProcessor)` | 异常处理器 | `DefaultToolExecutionExceptionProcessor`（默认回填路径） | 「错误回填 vs 硬抛」的开关（§4.4） |
| `build()` | —— | —— | 构建 `DefaultToolCallingManager` |

### 3.2 adviseCall 循环逐段精读

`ToolCallingAdvisor.adviseCall` 的源码骨架（`spring-ai-client-chat-2.0.0-sources.jar`——类在 `org.springframework.ai.chat.client.advisor` 包、宿主 jar 是 client-chat 而非 model，jar tf 实证；保留关键控制流）：

```java
// spring-ai-client-chat-2.0.0 ToolCallingAdvisor（框架源码，节选）
public ChatClientResponse adviseCall(ChatClientRequest chatClientRequest, CallAdvisorChain callAdvisorChain) {
    ChatOptions options = chatClientRequest.prompt().getOptions();
    if (!(options instanceof ToolCallingChatOptions toolCallingChatOptions)) {
        return callAdvisorChain.nextCall(chatClientRequest);   // ① 无工具能力 → 整个 Advisor 透明
    }
    // ... 初始化 ...
    boolean isToolCall = false;
    do {
        // ② 组装本轮 Prompt（指令 = 上一轮的 conversationHistory）
        // ③ 调链下游（最终到 ChatModel 的单次调用）
        chatClientResponse = callAdvisorChain.copy(this).nextCall(processedChatClientRequest);
        // ④ 循环继续条件：eligibility checker 判定
        isToolCall = this.toolExecutionEligibilityChecker.isToolCallResponse(chatResponse);
        if (isToolCall) {
            // ⑤ 执行本轮全部工具调用
            ToolExecutionResult toolExecutionResult = this.toolCallingManager
                .executeToolCalls(processedChatClientRequest.prompt(), chatResponse);
            if (toolExecutionResult.returnDirect()) {
                // ⑥ 短路：工具结果直接打包为 Generation 返回，不再回给模型
                chatClientResponse = chatClientResponse.mutate()
                    .chatResponse(ChatResponse.builder()
                        .from(chatResponse)
                        .generations(ToolExecutionResult.buildGenerations(toolExecutionResult))
                        .build())
                    .build();
                break;
            }
            // ⑦ 下一轮指令 = conversationHistory（原始消息 + AssistantMessage + ToolResponseMessage）
            instructions = this.doGetNextInstructionsForToolCall(processedChatClientRequest, chatClientResponse,
                    toolExecutionResult);
        }
    }
    while (isToolCall);
    return this.doFinalizeLoop(chatClientResponse, callAdvisorChain);
}
```

五个关键点，每个都值得在架构评审时说清楚：

1. **透明性**：请求没有 `ToolCallingChatOptions` 时，这个 Advisor 等价于不存在——所以「纯聊天」路径零开销。
2. **循环在链内**：`callAdvisorChain.copy(this).nextCall(...)` 每一轮都重新走一遍链的下游。链上位于它**之后**的 Advisor 每轮都会执行（记忆注入、RAG 增强每轮重新生效），位于它**之前**的只在进入循环前执行一次。安排 Advisor 顺序时，这是决定性知识。
3. **执行委托给 Manager，循环条件可插拔**：Advisor 自己不碰工具，只编排；循环继续条件由 `ToolExecutionEligibilityChecker`（`Function<ChatResponse, Boolean>`，默认 `chatResponse != null && chatResponse.hasToolCalls()`）判定。执行细节（查找、异常回填、Observation）全在 `ToolCallingManager`——装饰 Manager 一处，循环每轮都经过（§9 的审批落点就在这）。
4. **returnDirect 短路**：`break` 直接跳出循环，工具结果经 `buildGenerations` 包装后原样返回给调用方，**模型不再润色**。
5. **历史自管理、无轮次上限**：默认 `conversationHistoryEnabled = true`，每轮把 `conversationHistory()`（原消息 + 本轮 AssistantMessage + ToolResponseMessage）作为下一轮指令。源码里没有「最多 N 轮」的保护——死循环防护是**你的**责任（§3.4、§9.1 与 §10 给方案）。

### 3.3 ToolExecutionEligibilityChecker：定制「什么算一次工具调用」

默认判定是「响应含 tool_calls」。把它换成自定义实现，可以改变循环语义。典型用途：**只在特定模型/特定标志下循环**（下面把 §3.2 骨架里的「关键装配」补全成可编译形态）：

```java
import io.micrometer.observation.ObservationRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.model.ChatModel;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionEligibilityChecker;

/** 定制循环条件的完整装配：只在 finish_reason 为 tool_calls 时继续循环 */
@Bean
ChatClient strictLoopClient(ChatModel chatModel) {
    ToolExecutionEligibilityChecker strictChecker = chatResponse ->
            chatResponse != null
                    && chatResponse.hasToolCalls()
                    && chatResponse.hasFinishReasons(java.util.Set.of("tool_calls"));

    ChatClient client = ChatClient.builder(
                    chatModel,
                    ObservationRegistry.NOOP,
                    null,
                    null,
                    ToolCallingAdvisor.builder()
                            .toolCallingManager(ToolCallingManager.builder().build())
                            .toolExecutionEligibilityChecker(strictChecker))
            .build();
    return client;
}
```

注意 `ChatClient.builder` 的五参重载（javap 实证：`builder(ChatModel, ObservationRegistry, ChatClientObservationConvention, AdvisorObservationConvention, ToolCallingAdvisor.Builder<?>)`）：第五参是 `ToolCallingAdvisor.Builder<?>`——这是**替换默认循环组件**的官方入口，Demo 3/4/5 的自定义装配都走它。传了自定义 Builder 后，`ObservationRegistry` 不会自动透传给里面的 `ToolCallingManager`（源码 javadoc 明确说明），需要自己在 `.toolCallingManager(...)` 里配。

架构提醒：checker 只看得见 `ChatResponse`，拿不到对话历史，所以**「最大轮次」这类有状态限制不适合在 checker 里做**（无状态接口 + 有状态需求 = 竞态隐患）。轮次控制请放装饰器（§9.1 与 §10 有完整实现）。

### 3.4 conversationHistoryEnabled：谁管对话历史

`ToolCallingAdvisor.Builder.disableInternalConversationHistory()`（等价 `conversationHistoryEnabled(false)`）切换两种循环续接模式：

| 模式 | 每轮喂给模型的指令 | 适用场景 |
|------|-------------------|---------|
| `true`（默认） | 完整 `conversationHistory()`：原始消息逐轮累积 + 每轮 AssistantMessage/ToolResponseMessage | 无记忆 Advisor 的独立请求；历史由循环内部自洽管理 |
| `false` | 只保留 `SystemMessage` + 最后一条消息（源码：`List.of(systemMessage, history.get(history.size()-1))`） | 链上有记忆 Advisor 统一管历史（如 MessageChatMemoryAdvisor）——避免循环内累积的消息与记忆库持久化的消息**双轨重复** |

选错模式的典型症状：开了记忆 Advisor 后，模型上下文里同一段工具对话出现两遍、Token 翻倍。根因就是循环内历史与记忆库历史双轨并行。

### 3.5 一次工具调用的完整旅程（时序）

```mermaid
sequenceDiagram
    participant App as 业务代码
    participant Chain as Advisor 链
    participant TCA as ToolCallingAdvisor
    participant CM as ChatModel
    participant TCM as ToolCallingManager
    participant Tool as ToolCallback

    App->>Chain: prompt().call()（options 含工具池）
    Chain->>TCA: adviseCall(request, chain)
    TCA->>Chain: copy(this).nextCall(request)
    Chain->>CM: call(Prompt)
    CM-->>TCA: ChatResponse（含 tool_calls）
    TCA->>TCA: eligibility 判定 = true
    TCA->>TCM: executeToolCalls(prompt, chatResponse)
    TCM->>TCM: 按名查找 ToolCallback
    TCM->>Tool: call(argumentsJson, toolContext)
    Tool-->>TCM: 结果字符串（异常已回填）
    TCM->>TCM: 拼 ToolResponseMessage<br/>重建 conversationHistory
    TCM-->>TCA: ToolExecutionResult
    alt returnDirect == true
        TCA->>TCA: buildGenerations 短路打包
        TCA-->>App: 工具结果直接返回
    else returnDirect == false
        TCA->>Chain: copy(this).nextCall(下一轮)
        Note over Chain,CM: 循环：模型带着工具结果再推理
        CM-->>TCA: ChatResponse（最终文本）
        TCA-->>App: 最终回答
    end
```

这张图建议配合 §4.3 的 `executeToolCalls` 源码精读一起看——时序图上 `ToolCallingManager` 框内的三步，就是下一节要逐段拆的执行原子操作。Demo 2 会先让你在控制台看见这张图的前半段（模型停在 `tool_calls`），再手工把后半段走完。

### 3.6 递归 Advisor 语义与自定义 ToolAdvisor 钩子

§3.2 源码里有一行 `callAdvisorChain.copy(this).nextCall(...)`——它背后的语义值得单独一节讲透，因为它是理解「循环里每轮发生了什么」与「循环还能怎么扩展」的钥匙。

**递归 advisor（recursive advisor）语义**：`copy(this)` 生成一条**只含本 advisor 之后链路**的子链，循环每轮都经子链把下游重新走一遍。§3.2 关键点 2 的「链上谁每轮执行」由此而来，精确到执行次数就是这张表：

| 链上位置（相对 ToolCallingAdvisor，order 越大越靠内） | 执行次数 | 例 |
|------|------|------|
| 之前（外层，order 更小） | 整个请求 1 次 | 记忆 Advisor（默认 +200）、RAG 增强 |
| 本体 | 循环本体 | `ToolCallingAdvisor`（+300） |
| 之后（内层，order 更大） | **每轮 1 次** | 自定义观察/审批 Advisor（+400） |

「递归 advisor」是 2.0 对这类循环型 advisor 的正式命名——`CallAdvisorChain.copy(CallAdvisor after)` 在 2.0.0 已 javap 实证存在；官方内置的 `ToolCallingAdvisor` 与 `StructuredOutputValidationAdvisor`（结构化输出校验重试）都基于同一模式。

**Single-ToolAdvisor 不变量**：一条 advisor 链上**恰好一个** `ToolAdvisor`（标记接口，2.0.0 javap 实证，无任何方法）。`DefaultChatClient` 的装配源码（`buildAdvisorChain`，2.0.0 sources 实证）给出两条精确规则：

1. **自动注册让位**——链上已有任何 `ToolAdvisor` 实现（比如你的自定义子类）时，默认 `ToolCallingAdvisor` 不再注册，你的实现取而代之；
2. **两个显式报错**——链上出现两个 `ToolAdvisor` 时抛 `IllegalStateException: At most one ToolAdvisor is allowed in the advisor chain, but found 2: [名字 (order=N), ...]`（源码消息逐字）。这条不变量防的是「两个循环叠着跑」的隐蔽双执行 bug。

**四对 protected 钩子**：不想接管整个循环、只想在固定时机插一脚时，继承 `ToolCallingAdvisor` 覆写钩子即可，循环编排逻辑全部继承。签名逐字 javap 实证（2.0.0）：

| 钩子（call 路径 / stream 路径） | 签名形态 | 触发时机 | 典型用途 |
|------|------|------|------|
| `doInitializeLoop` / `doInitializeLoopStream` | `ChatClientRequest doInitializeLoop(ChatClientRequest, CallAdvisorChain)` | 循环开始前 1 次 | 会话级初始化：索引工具、缓存、prompt 增强 |
| `doBeforeCall` / `doBeforeStream` | `ChatClientRequest doBeforeCall(ChatClientRequest, CallAdvisorChain)` | 每轮模型调用前 | 注入/裁剪工具、改 options（返回值就是发给模型的请求） |
| `doAfterCall` / `doAfterStream` | `ChatClientResponse doAfterCall(ChatClientResponse, CallAdvisorChain)` | 每轮模型响应后 | 逐轮观测记录、响应改写 |
| `doFinalizeLoop` / `doFinalizeLoopStream` | `ChatClientResponse doFinalizeLoop(ChatClientResponse, CallAdvisorChain)` | 循环结束后 1 次 | 汇总指标、清理会话状态 |

stream 变体同名加 `Stream` 后缀（链参数换 `StreamAdvisorChain`；`doFinalizeLoopStream` 收发 `Flux`）；另有第五个 `doGetNextInstructionsForToolCall(...)` 管「下一轮喂什么消息」——§3.4 的历史策略就实现在它里面。基础案例：官方文档的审计子类形态——只覆写 `doAfterCall`，每轮把模型的工具调用意图记入审计：

```java
package com.example.toolcall;

import java.util.function.Consumer;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
// Spring AI 2.0.0
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionEligibilityChecker;

/**
 * 逐轮意图审计子类：只覆写 doAfterCall，循环编排全部继承（官方文档样例形态）。
 * 存放位置：src/main/java/com/example/toolcall/AuditingToolCallingAdvisor.java
 */
public class AuditingToolCallingAdvisor extends ToolCallingAdvisor {

    private final Consumer<String> audit;   // 审计落地口（§9.1 AuditSink 的最简形态）

    public AuditingToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      ToolExecutionEligibilityChecker checker,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled,
                                      Consumer<String> audit) {
        super(toolCallingManager, checker, advisorOrder, conversationHistoryEnabled);   // protected 四参构造（javap 实证）
        this.audit = audit;
    }

    @Override
    protected ChatClientResponse doAfterCall(ChatClientResponse response, CallAdvisorChain chain) {
        var output = response.chatResponse().getResult().getOutput();
        for (AssistantMessage.ToolCall call : output.getToolCalls()) {
            audit.accept("INTENT " + call.name() + " args=" + call.arguments());   // 每轮工具调用意图留痕
        }
        return response;   // 不改写响应，只旁观
    }

    public static Builder<?> builder() {
        return new Builder<>();
    }

    /** 自引用泛型 Builder<T extends Builder<T>>：继承的链式方法返回子类类型，链不断 */
    public static class Builder<T extends Builder<T>> extends ToolCallingAdvisor.Builder<T> {

        private Consumer<String> audit;

        public T audit(Consumer<String> audit) {
            this.audit = audit;
            return self();
        }

        @Override
        public AuditingToolCallingAdvisor build() {
            // 经 protected getter 取继承字段，与自定义字段一起传给构造器（官方样板形态）
            return new AuditingToolCallingAdvisor(
                    getToolCallingManager(),
                    getToolExecutionEligibilityChecker(),
                    getAdvisorOrder(),
                    isConversationHistoryEnabled(),
                    audit);
        }
    }
}
```

装配即插即用：把自定义 Builder 经 `ChatClient.builder` 五参重载传入（§3.3），或声明一个 `ToolCallingAdvisor.Builder<?>` Bean 让自动装配用你的实现替换默认。官方的 `ToolSearchToolCallingAdvisor`（§2.5）正是用 `doInitializeLoop` 做索引、`doBeforeCall` 做工具注入——钩子的「官方正确用法」就是它。

一次两轮循环里钩子的触发时序（单图读完触发规律）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
sequenceDiagram
    participant App as 业务代码
    participant A as 自定义 Advisor<br/>（extends ToolCallingAdvisor）
    participant C as copy（this）子链
    participant CM as ChatModel
    participant TM as ToolCallingManager

    App->>A: adviseCall(request)
    A->>A: doInitializeLoop（1 次：索引/缓存/增强）
    loop 轮 1
        A->>A: doBeforeCall（每轮：注入/裁剪工具）
        A->>C: nextCall(request)
        C->>CM: call(Prompt)
        CM-->>A: ChatResponse（tool_calls）
        A->>TM: executeToolCalls
        TM-->>A: ToolExecutionResult
        A->>A: doAfterCall（每轮：审计意图/观测）
    end
    loop 轮 2
        A->>A: doBeforeCall
        A->>C: nextCall(带工具结果)
        C->>CM: call(Prompt)
        CM-->>A: ChatResponse（最终文本）
        A->>A: doAfterCall
    end
    A->>A: doFinalizeLoop（1 次：汇总/清理）
    A-->>App: 最终响应
```

图上读出的关键结论：`doInitializeLoop/doFinalizeLoop` 整个请求各一次，`doBeforeCall/doAfterCall` 每轮各一次——**审批门、预算熔断、旁路观测该挂哪个钩子，按「要每轮看」还是「要会话级一次」选**。适用：审批门（破坏性工具执行前暂停）、旁路观测（结构化事件发副通道）、预算熔断（按会话计数）、动态工具解析（每轮重新装配工具池）。不适用：要改**执行细节**的（参数校验、异常回填、到参数粒度的审计）——那些在 `ToolCallingManager` 层做，§9.2 的分工理由在钩子层同样成立。


## 4. Demo 2：裸管线手工循环——ToolCallingManager 与 ToolExecutionResult 的执行原子层

Demo 2 把 ChatClient 摘掉：**同一个问题直接调 `ChatModel`，看模型停在哪**；再接上 `ToolCallingManager` 手工把循环跑通。跑通一遍，执行原子层的每个部件你都亲手摸过了。

### 4.1 手工循环：不走 ChatClient 的裸管线

循环在 Advisor 层意味着：**直接用 ChatModel 时，工具不会自动执行**。这既是陷阱（从 1.x 迁移的人会发现「工具不跑了」）也是自由（你可以完全接管循环节奏）。手工循环的标准形态：

```java
import java.util.List;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbacks;

/**
 * 手工执行循环：ChatModel（单程）+ ToolCallingManager（执行）自组循环。
 * 适用：批处理作业、自定义编排器、需要对每轮做特殊控制的场景。
 * ChatClient 场景不需要这段代码——ToolCallingAdvisor 已经在链内做同样的事。
 */
public class ManualToolLoop {

    private final ChatModel chatModel;
    private final ToolCallingManager toolCallingManager;
    private final int maxRounds;

    public ManualToolLoop(ChatModel chatModel, ToolCallingManager toolCallingManager, int maxRounds) {
        this.chatModel = chatModel;
        this.toolCallingManager = toolCallingManager;
        this.maxRounds = maxRounds;
    }

    public String run(String question, List<ToolCallback> tools) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(tools)
                .build();

        List<Message> instructions = List.of(new UserMessage(question));
        Prompt prompt = new Prompt(instructions, options);

        ChatResponse chatResponse = chatModel.call(prompt);

        int round = 0;
        while (chatResponse.hasToolCalls()) {
            if (++round > maxRounds) {
                throw new IllegalStateException("工具循环超过 " + maxRounds + " 轮，疑似死循环，强制熔断");
            }

            ToolExecutionResult result = toolCallingManager.executeToolCalls(prompt, chatResponse);

            // returnDirect 语义：工具结果已是最终输出，不再回给模型（与 Advisor 循环的 break 短路一致）
            if (result.returnDirect()) {
                return result.buildGenerations(result).get(0).getOutput().getText();
            }

            // 关键：conversationHistory 替换全部指令，options 必须随行（工具查找与 toolContext 都从这取）
            prompt = new Prompt(result.conversationHistory(), options);
            chatResponse = chatModel.call(prompt);
        }
        return chatResponse.getResult().getOutput().getText();
    }
}
```

> 存放位置：`src/main/java/com/example/toolcall/ManualToolLoop.java`——顶部补一行 `package com.example.toolcall;`，其余逐字照抄（Demo 工程里与 Runner 同包，互相引用不需要 import）。

跑 Demo 2（在 §2.1 的工程里加一个 Runner，`ManualToolLoop` 即上面的类）：

```java
package com.example.toolcall;

import java.util.List;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.messages.UserMessage;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbacks;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring AI 2.0.0 — Demo 2：ChatModel 直调（现象一）→ 手工循环跑通（现象二） */
@Configuration
public class BarePipelineDemo {

    @Bean
    CommandLineRunner barePipeline(ChatModel chatModel) {
        // 工具与 Demo 1 同款：@Tool 对象反射成回调数组
        List<ToolCallback> tools = List.of(ToolCallbacks.from(new WeatherTools()));
        return args -> {
            // ── 现象一：ChatModel 单程——模型停在 tool_calls，工具根本不会执行 ──
            ChatResponse raw = chatModel.call(new Prompt(
                    List.of(new UserMessage("北京今天多少度？出门要加衣服吗？")),
                    ToolCallingChatOptions.builder().toolCallbacks(tools).build()));
            System.out.println("hasToolCalls = " + raw.hasToolCalls());
            System.out.println("模型文本输出 = " + raw.getResult().getOutput().getText());
            System.out.println("模型请求的工具 = " + raw.getResult().getOutput().getToolCalls().get(0).name()
                    + "，参数 = " + raw.getResult().getOutput().getToolCalls().get(0).arguments());
            // ↑ 全程没有任何 [工具执行] 日志——循环不在 ChatModel 里（§1.1 断言的现象级证明）

            // ── 现象二：接上 ToolCallingManager 自组循环，同一句话拿到最终回答 ──
            ManualToolLoop loop = new ManualToolLoop(chatModel, ToolCallingManager.builder().build(), 5);
            System.out.println("裸管线最终回答 = " + loop.run("北京今天多少度？出门要加衣服吗？", tools));
        };
    }
}
```

预期输出（形如——`arguments` 的 JSON 由模型生成、每次可能略有差异；**确定性的是「没有任何 `[工具执行]` 日志出现在现象一」这件事本身**）：

```text
hasToolCalls = true
模型文本输出 = null
模型请求的工具 = getWeather，参数 = {"city":"北京"}
裸管线最终回答 = 北京今天 12°C、晴，西北风 3 级——建议加一件厚外套。
```

现象一里 `模型文本输出 = null`：模型此刻没有生成面向用户的文本——它把「回答」放在了工具调用请求里（`tool_calls`），等工具结果回来才继续。现象一与现象二之间只差一个 `ToolCallingManager`：循环的每一轮它内部做了什么，就是下一节的七步。

三个容易踩的坑，全部源自 §4.3 的源码行为：**options 必须每轮随行**（`executeToolCalls` 从 `prompt.getOptions()` 取工具池和 toolContext，漏传则第二轮找不到工具直接抛 `IllegalStateException`）；**历史要整体替换**（`conversationHistory()` 是完整历史，不是增量）；**轮次熔断必须自己写**（框架不设上限——`ManualToolLoop` 的 `maxRounds` 参数就是为此存在，企业级装饰器版见 §9.1 与 §10）。

### 4.2 resolveToolDefinitions：把定义交给模型

Demo 2 现象一里，模型知道该调 `getWeather`、参数怎么传——谁把工具定义交给模型的？答案在 `resolveToolDefinitions`：

```java
// spring-ai-model-2.0.0 DefaultToolCallingManager（框架源码，节选）
@Override
public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
    List<ToolCallback> toolCallbacks = new ArrayList<>(
            !CollectionUtils.isEmpty(chatOptions.getToolCallbacks()) ? chatOptions.getToolCallbacks() : List.of());
    return toolCallbacks.stream().map(ToolCallback::getToolDefinition).toList();
}
```

逻辑朴素：options 里的每个 `ToolCallback` 取出 `ToolDefinition`（`name()` / `description()` / `inputSchema()` 三元组）。`OpenAiChatModel.createRequest` 调用它把定义填进请求体的 `tools` 参数（源码 847 行实证）。**模型可见的工具面 = resolveToolDefinitions 的输出**——§2.4 的租户裁剪正是作用在这条链的前端（options 装配期）。

### 4.3 executeToolCalls：七步执行原子操作

Demo 2 现象二里循环的每一轮，`executeToolCalls(Prompt, ChatResponse)` 内部都在做这七步——它是整个管线的核心，每一步都有明确的故障模式与治理含义：

1. **定位工具调用代**：从 `chatResponse.getResults()` 里找第一个 `getOutput().getToolCalls()` 非空的 `Generation`；找不到直接抛 `IllegalStateException("No tool call requested by the chat model")`。所以这个方法只该在 `hasToolCalls()` 为真后调用。
2. **构建 ToolContext**：`prompt.getOptions()` 若是 `ToolCallingChatOptions`，取 `getToolContext()` **防御性拷贝**进新 `HashMap`，包成 `ToolContext`。上下文从请求一路到工具，中间不经过模型——模型看不到也改不了（§6 详解）。
3. **遍历 toolCalls**：一个 AssistantMessage 可能携带多个并行工具调用，逐一执行。
4. **查找回调，两级**：先在 `prompt` options 的 `toolCallbacks` 里按名过滤；找不到走 `toolCallbackResolver.resolve(toolName)` 兜底；再找不到抛 `IllegalStateException("No ToolCallback found for tool name: ...")`（§8 的动态注册正是挂在第二级）。
5. **returnDirect AND 语义**：多个工具调用时，最终 `returnDirect = 所有回调的 toolMetadata.returnDirect() 逐个 AND`（源码：`returnDirect = returnDirect && toolCallback.getToolMetadata().returnDirect()`）——只要有一个工具要交给模型润色，整轮就不短路。
6. **执行与异常回填**：`toolCallback.call(argumentsJson, toolContext)` 包在 `TOOL_CALL` Observation 里（参数、结果都进观测上下文）；抛出 `ToolExecutionException` 时不向上传播，而是交给 `ToolExecutionExceptionProcessor.process(ex)` 把**错误文本**作为工具结果（§4.4）；结果为 null 回填空串。空参数 JSON 回填 `"{}"`（流式场景模型可能漏传）。
7. **重建对话历史**：`conversationHistory = 原始消息 + 本轮 AssistantMessage + ToolResponseMessage`。`ToolResponseMessage.ToolResponse` 是 record `(id, name, responseData)`——id 对应模型给的 tool_call id，回传时模型靠它配对。

`ToolExecutionResult` 就是第 6、7 步产物 plus 短路标志的打包：`conversationHistory()` 给循环续接用，`returnDirect()` 给 Advisor 短路判断用，静态 `buildGenerations(...)` 把工具响应包装成 `Generation`（metadata 里带 `FINISH_REASON = "returnDirect"`）供直接返回。

`ToolExecutionResult` 的完整规格（javap 实证：接口 + 默认实现 Builder）——这张表回答「这个返回值有哪些成员、什么时候你会亲手构造它」：

| 成员 | 签名 | 返回值 / 语义 |
|------|------|-------------|
| `conversationHistory()` | 无参 → `List<Message>` | 重建后的完整对话历史（原消息 + 本轮 AssistantMessage + ToolResponseMessage），循环续接的下一轮指令 |
| `returnDirect()` | 无参 → `boolean`（default 方法） | 本轮是否短路直返（多工具 AND 语义在第 5 步已算好） |
| `buildGenerations(result)` | `static`，入参 `ToolExecutionResult` → `List<Generation>` | 工具响应 → `Generation`（metadata 带 `FINISH_REASON`），供 returnDirect 短路时直接返回 |
| 常量 | `FINISH_REASON` / `METADATA_TOOL_ID` / `METADATA_TOOL_NAME` | Generation metadata 的键名 |
| `builder()` | `static` → Builder：`conversationHistory(List<Message>)` / `returnDirect(boolean)` / `build()` | 手工构造执行结果——§9.1 审批拒绝回填正是用它拼出「拒绝说明历史」 |

### 4.4 错误是输出，不是异常：ToolExecutionExceptionProcessor

工具执行失败的默认行为可能出乎意料：**错误不抛给调用方，而是作为工具结果回填给模型**。`DefaultToolExecutionExceptionProcessor` 的源码行为（`DEFAULT_ALWAYS_THROW = false`，javap + 源码双重实证）：

| 条件 | 行为 | 设计意图 |
|------|------|---------|
| cause 不是 `RuntimeException`（如 `IOException`、`OutOfMemoryError`） | **抛出** | 系统级故障不该让模型「理解」——中断整条调用链 |
| cause 是 `RuntimeException` 且命中 `rethrowExceptions` 白名单 | **抛出** | 业务关键异常（如余额不足）需要调用方感知，不能糊弄模型 |
| `alwaysThrow = true` | **抛出** | 显式选择 1.x 式「失败即中断」 |
| 其余（默认路径） | **回填** `exception.getMessage()`；消息为空时回填 `"Exception occurred in tool: <工具名> (<异常类SimpleName>)"` | 「错误是输出」：模型读到错误描述后可自行修正参数重试——这是 Agent 自愈能力的来源 |

这个默认值是审慎的架构决策：LLM 收到 `参数 date 格式错误，应为 yyyy-MM-dd` 这样的回填后，下一轮大概率会修正参数——把一次必然失败的调用变成一次自愈。而系统级故障（连接池耗尽、OOM）回填给模型毫无意义且浪费 Token，所以源码对非 RuntimeException 选择了硬抛。企业级落地时，用 `DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).rethrowExceptions(List.of(业务关键异常.class)).build()` 精确控制边界，并经 `DefaultToolCallingManager.builder().toolExecutionExceptionProcessor(processor)` 装配进自定义 Manager（§8.1 有完整装配链）。

### 4.5 企业级样例④：工具超时与失败回填

回填机制的完整企业级用法：**工具内部自己做超时与降级，把失败转成「可行动的错误信息」**——模型读到后知道下一步该干什么：

```java
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.springframework.ai.chat.model.ToolContext;
// Spring AI 2.0.0
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.function.FunctionToolCallback;

/**
 * 带超时与失败回填的订单查询工具。
 * 错误信息是写给模型看的「指令」：说清发生了什么、模型该怎么做。
 */
public class ResilientOrderTools {

    public record OrderQuery(String orderId) {}

    public record OrderResult(String orderId, String status, String amount) {}

    // OrderQueryClient 是你的下游客户端——最小形态：
    // interface OrderQueryClient { OrderResult query(String orderId, Duration timeout) throws TimeoutException; }
    // （参数格式错误时抛 IllegalArgumentException；接口声明 throws 才能让下面的 catch 编译通过）
    private final OrderQueryClient orderClient;

    public ResilientOrderTools(OrderQueryClient orderClient) {
        this.orderClient = orderClient;
    }

    public ToolCallback orderQueryTool() {
        return FunctionToolCallback
                .builder("queryOrderStatus",
                        (OrderQuery req, ToolContext ctx) -> queryWithResilience(req.orderId(), ctx))
                .description("按订单号查询订单状态与金额。orderId 为 18 位数字串。")
                .inputType(OrderQuery.class)
                .build();
    }

    private OrderResult queryWithResilience(String orderId, ToolContext ctx) {
        try {
            return orderClient.query(orderId, Duration.ofSeconds(3));
        }
        catch (TimeoutException e) {
            // 回填给模型：说明状态 + 建议动作，模型能据此向用户解释或改走异步查询
            throw new OrderToolException(
                    "订单服务 3 秒内未响应（超时）。该订单状态暂时未知，请告知用户稍后重试，或建议用户在 App 内查看。");
        }
        catch (IllegalArgumentException e) {
            // 参数级错误：告诉模型正确格式，下一轮它会自己修正
            throw new OrderToolException("订单号 " + orderId + " 格式错误：应为 18 位数字串。请检查参数后重试。");
        }
    }

    /** 业务异常（RuntimeException 子类），经 processor 默认路径回填给模型 */
    public static class OrderToolException extends RuntimeException {
        public OrderToolException(String message) {
            super(message);
        }
    }
}
```

分工清晰：**参数错误、可重试错误 → 回填**（模型是第一恢复人）；**计费、安全、数据一致性错误 → 白名单硬抛**（调用方代码是恢复人，如计费模块定义的 `InsufficientBalanceException` 应作为 `rethrowExceptions` 成员直接抛出）。把所有异常都回填或都硬抛，都是放弃了这个分层。

超时值的口径锚定：**按下游 P99 × 1.2 定、按工具类别分级**（查询类/执行类/生成类各设一档），分级参考正本见 [教程 05-SpringAI核心机制/10-MCP协议 §6.1]。本例的 `Duration.ofSeconds(3)` 是订单查询类的示意值，不是全局常量——**单一硬编码全局超时的症状**：快的工具被拖着白等（慢档超时拖累整体轮次时延）、慢的工具总被误杀（按快档设的超时掐死本该成功的慢调用）。


## 5. 编程式注册：FunctionToolCallback 与 MethodToolCallback

Demo 3（§8）动态上线的 `currentClock` 工具，就是编程式路径造出来的——什么时候注解不够用？工具名、描述、Schema 需要**运行时计算**时（多语言文案、按租户裁剪参数字段、从配置中心拉描述），必须走编程式路径。`@Tool` 注解 + `ToolCallbacks.from` 是声明式路径。两个真实类：`FunctionToolCallback`（函数式）与 `MethodToolCallback`（反射式）。

### 5.1 FunctionToolCallback：四种 builder 重载与 inputType 铁律

`FunctionToolCallback.builder` 有四个静态重载（javap 实证），对应四种 Java 函数形态：

| 重载 | 函数形态 | 典型用途 |
|------|---------|---------|
| `builder(String, BiFunction<I, ToolContext, O>)` | 输入 + 上下文 → 输出 | **需要 toolContext 的工具（生产首选）** |
| `builder(String, Function<I, O>)` | 输入 → 输出 | 纯函数工具 |
| `builder(String, Supplier<O>)` | 无输入 → 输出 | 系统状态查询（当前时间、健康度） |
| `builder(String, Consumer<I>)` | 输入 → 无输出 | 副作用型动作（发通知、写审计） |

**注意：工具名在 `builder()` 的第一个参数传入，Builder 上没有 `.name()` 方法**。Builder 的完整方法：`description / inputSchema / inputType(Type) / inputType(ParameterizedTypeReference) / toolMetadata / toolCallResultConverter / build`。

`inputType` 是必填项（源码 `Assert.notNull(this.inputType, "inputType cannot be null")`）——框架靠它生成 `inputSchema`，并在执行时把模型给的参数 JSON 反序列化成该类型（`FunctionToolCallback.call` 源码：`I request = jsonHelper.fromJson(toolInput, this.toolInputType)`，然后执行函数，最后 `toolCallResultConverter.convert(response, null)` 转字符串）。

```java
import java.util.Map;

import org.springframework.ai.chat.model.ToolContext;
// Spring AI 2.0.0
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;

/**
 * 编程式注册：订单退款工具（BiFunction 携带 toolContext）。
 * 工具名、描述在运行时决定——多语言部署时描述可从 i18n 包取。
 */
public class RefundToolFactory {

    /** 模型可见的输入 Schema 载体 */
    public record RefundInput(String orderId, String reason, double amount) {}

    public record RefundOutput(String refundId, String status) {}

    public ToolCallback refundTool(String locale) {
        String description = "zh".equals(locale)
                ? "对指定订单发起退款。需要订单号、退款原因和金额。"
                : "Initiate a refund for the given order. Requires orderId, reason and amount.";

        return FunctionToolCallback
                .builder("refundOrder",
                        (RefundInput in, ToolContext ctx) -> doRefund(in, ctx))
                .description(description)
                .inputType(RefundInput.class)
                .build();
    }

    private RefundOutput doRefund(RefundInput in, ToolContext ctx) {
        Map<String, Object> context = ctx.getContext();
        String operator = String.valueOf(context.get("userId"));
        // 真实退款调用……此处返回示意结果
        return new RefundOutput("rf-" + in.orderId(), "PROCESSING by " + operator);
    }
}
```

两个细节值得记住：**工具名在 `builder()` 第一个参数传入，Builder 上没有 `.name()` 方法**；泛型容器类型（如 `List<Order>`）作输入时用 `.inputType(new ParameterizedTypeReference<List<Order>>() {})` 防 erasure——`inputType(Type)` 重载就是为它准备的。`Supplier` 与 `Consumer` 形态的工具没有输入类型，`DefaultToolCallResultConverter` 遇到 `Void.TYPE` 返回固定串 `"Done"`（源码实证）——**无返回值的工具也要给模型一个约定应答**，`"Done"` 就是那个约定。

**基础案例：最小 Supplier 工具**（上面的 `RefundToolFactory` 是携带 toolContext 的经典形态，这里先看最小可运行形态——无输入、无上下文，两行核心。Demo 3 动态上线的正是它）：

```java
import java.time.LocalDateTime;

import org.springframework.ai.tool.ToolCallback;
// Spring AI 2.0.0
import org.springframework.ai.tool.function.FunctionToolCallback;

/** 最小编程式工具：运行时注册的"服务器当前时间"查询 */
public class MinimalClockTool {

    ToolCallback clockTool = FunctionToolCallback
            .builder("currentClock", () -> LocalDateTime.now().toString())  // Supplier<O>：无输入形态
            .description("获取服务器当前时间，ISO-8601 格式")
            .build();   // 不需要 .inputType(...)——Supplier 重载源码已自动 .inputType(Void.class)
}
```

一个容易猜错的源码行为：四种重载里**只有 `Supplier` 重载自动设置输入类型**（`builder(String, Supplier<O>)` 源码：`return builder(name, function).inputType(Void.class)`），`Function`/`BiFunction`/`Consumer` 形态仍然必须显式 `.inputType(...)`，漏了会在 `build()` 被 `Assert.notNull` 拦下。

### 5.2 MethodToolCallback：手工反射装配

`MethodToolCallback` 是 `@Tool` 注解机制的底层载体：`ToolCallbacks.from` 扫描注解方法后，构建的就是它。手工构建一条工具的完整要素（Builder 方法全部 javap 实证）：

- `toolDefinition(ToolDefinition)`——必填，`ToolDefinition.builder().name(...).description(...).inputSchema(...).build()`，**Schema 完全手写**；
- `toolMethod(Method)`——用 `ReflectionUtils.findMethod(类, "方法名", 参数类型...)` 取得；
- `toolObject(Object)`——方法所属实例；
- `toolMetadata(ToolMetadata)`——可选，`ToolMetadata.builder().returnDirect(false).build()`；
- `toolCallResultConverter(...)`——可选，传 null 用 `DefaultToolCallResultConverter`。

五件套装配成 `MethodToolCallback.builder().toolDefinition(d).toolMethod(m).toolObject(o).build()`。手工路径的代价与收益同样鲜明：代价是 `inputSchema` 的 JSON Schema 字符串要自己负责维护，收益是**完全控制模型可见的参数描述**——注解生成不了的多态、条件字段、i18n 描述，这里都能写。因为要手写 Schema 并保持与实现同步，它只适合存量方法桥接这类一次性场景（选型对比见 §5.3）。

### 5.3 选型：注解 vs FunctionToolCallback vs MethodToolCallback

| 维度 | `@Tool` + `ToolCallbacks.from` | `FunctionToolCallback` | `MethodToolCallback` |
|------|-------------------------------|------------------------|----------------------|
| Schema 生成 | 注解自动 | `inputType` 反射自动，或手写覆盖 | 全手写 |
| 运行时动态性 | 低（类路径固定） | **高**（lambda 即工具） | 中（方法已定，定义可换） |
| toolContext | 方法加 `ToolContext` 参数 | `BiFunction` 第二参天然携带 | 方法加 `ToolContext` 参数 |
| 适用 | 绝大多数业务工具 | 动态/多语言/按租户定制工具 | 存量方法桥接、需要精确 Schema |
| 反模式 | —— | 把复杂业务逻辑塞进 lambda（不可测） | 手写 Schema 与实现漂移（Schema 说了方法没做） |

一个务实的分工：**注解为主（80% 的常规工具），FunctionToolCallback 处理动态装配（§2.4 租户池的动态成员），MethodToolCallback 只在桥接存量代码时出场**。


## 6. toolContext：调用方身份的正规通道

Demo 4（§9）的审批装饰器要从 `toolContext` 里取 `tenantId` 判断放不放行——这个 Map 是谁放进去的、凭什么比模型传参可信？本节给答案。

### 6.1 机制：上下文从 options 到工具，不经过模型

`toolContext` 解决的问题是：工具执行需要的**调用方信息**（谁在问、哪个租户、哪个会话）不该让模型传参——模型可能伪造，也可能遗忘。它的传递路径在 `DefaultToolCallingManager.buildToolContext` 源码里一目了然：

```java
// spring-ai-model-2.0.0 DefaultToolCallingManager（框架源码，节选）
private static ToolContext buildToolContext(Prompt prompt, AssistantMessage assistantMessage) {
    Map<String, Object> toolContextMap = Map.of();
    if (prompt.getOptions() instanceof ToolCallingChatOptions toolCallingChatOptions
            && !CollectionUtils.isEmpty(toolCallingChatOptions.getToolContext())) {
        toolContextMap = new HashMap<>(toolCallingChatOptions.getToolContext());   // 防御性拷贝
    }
    return new ToolContext(toolContextMap);
}
```

三个性质：**来源唯一**（`ToolCallingChatOptions.getToolContext()`）；**不可变对外**（`ToolContext` 只暴露 `getContext()` 只读视图）；**对模型不可见**（不进 Prompt、不进 ToolDefinition，模型无法读取或篡改）。这与把身份塞进工具参数（`@ToolParam` 传 tenantId）有本质安全差异——参数是模型可控的，toolContext 是调用方可信的。

### 6.2 三个设置位置与合并规则

| 位置 | API | 作用域 |
|------|-----|--------|
| Client 级 | `ChatClient.Builder.defaultToolContext(Map)` | 该 ChatClient 的所有请求 |
| 请求级 | `chatClient.prompt().toolContext(Map)` | 单次请求 |
| options 级 | `ToolCallingChatOptions.builder().toolContext(k, v)` 或 `.toolContext(Map)` | 单次请求（与便捷方法殊途同归） |

同 key 冲突时用 `ToolCallingChatOptions.mergeToolContext(defaults, runtime)` 的语义：**运行时值覆盖默认值**。多租户网关的推荐分层是：Client 级放常量（服务名、环境标识），请求级放身份（租户、用户、会话）。

**基础案例：传递与读取的最小闭环**（先看通道本身，§6.3 再看 WebFlux 身份贯通的经典形态）——把正文片段补全成可编译形态：

```java
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;

/** 请求侧塞入 → 工具侧读取，全程不经过模型 */
public class ToolContextMinimalDemo {

    public String ask(ChatClient chatClient) {
        String answer = chatClient.prompt()
                .user("查一下我的订单")
                .toolContext(Map.of("tenantId", "t-1001"))   // 请求级塞入（Client 级 defaultToolContext 同理）
                .call()
                .content();
        return answer;
    }

    static class MinimalTools {
        @Tool(description = "查询当前租户的订单数")
        public String orderCount(ToolContext ctx) {      // 声明 ToolContext 参数，框架自动注入
            return "租户 " + ctx.getContext().get("tenantId") + " 共 42 笔订单";
        }
    }
}
```

两个规格点：工具方法**不声明** `ToolContext` 参数也完全合法（不需要上下文的工具零负担）；声明了而调用方没传任何 toolContext，执行时抛 `IllegalArgumentException`（§6.3 末尾的硬校验）。

### 6.3 企业级样例②：租户与用户身份全链贯通

WebFlux 环境下身份在 Reactor Context 里（铁律：禁 ThreadLocal），要在工具执行时拿到它，正确做法是在**组装请求的时机**把身份从 Reactor Context 提取出来放进 toolContext——工具执行发生在 `executeToolCalls` 的同步栈里，届时 Reactor Context 已不可达：

```java
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
public class TenantAwareChatController {

    private final ChatClient chatClient;

    public TenantAwareChatController(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultTools(new TenantDataTools())
                .build();
    }

    @GetMapping("/ask")
    public Mono<String> ask(@RequestHeader("X-Tenant-Id") String tenantId,
                            @RequestHeader("X-User-Id") String userId,
                            @org.springframework.web.bind.annotation.RequestParam String q) {
        // 关键：在组装请求的时机把身份固化进 toolContext。
        // 工具执行发生在 executeToolCalls 的同步栈里，届时 Reactor Context 已不可达，
        // toolContext 是唯一能随身携带到工具执行的显式载体。
        return Mono.fromSupplier(() -> chatClient.prompt()
                .user(q)
                .toolContext(Map.of(
                        "tenantId", tenantId,
                        "userId", userId))
                .call()
                .content());
    }

    /** 工具侧：ToolContext 作为方法参数，框架自动注入（模型不可见） */
    static class TenantDataTools {

        @Tool(description = "查询当前租户的订单列表")
        public String listOrders(@ToolParam(description = "最多返回条数") int limit, ToolContext toolContext) {
            String tenantId = String.valueOf(toolContext.getContext().get("tenantId"));
            String operatorId = String.valueOf(toolContext.getContext().get("userId"));
            // 用可信身份查询，而不是模型给的任何身份参数
            return "租户 " + tenantId + " 用户 " + operatorId + " 的前 " + limit + " 笔订单";
        }
    }
}
```

> 若你的工程已引入 Spring Security（`spring-boot-starter-security`，pom 未声明时需先添加依赖），把上面从两个 Header 取身份改为在订阅链上游 `ReactiveSecurityContextHolder.getContext()` 提取后再放进 `toolContext` 即可——提取时机纪律不变：必须在还有 Reactor Context 的位置完成提取。

`@Tool` 与 `@ToolParam` 的全部属性与默认值（javap + 注解常量池实证，`spring-ai-model-2.0.0`）——本篇正文先后用到 `description`/`returnDirect`/`resultConverter` 三个属性，规格一次给全，回答「这个注解除了 description 还能配什么、不配时默认是什么」：

**`@Tool`**（方法级，4 个属性）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `name()` | `String` | `""`（javadoc 明确：不填则用方法名） | 工具名——自定义名会原样发往 API 的 `tools[].function.name`，供应商普遍校验 `^[a-zA-Z0-9_-]+$`，**禁止点号**，层级分隔用中划线 |
| `description()` | `String` | `""` | 模型决策「何时调用、怎么传参」的唯一依据 |
| `returnDirect()` | `boolean` | `false` | 结果跳过模型润色直返（§7.4） |
| `resultConverter()` | `Class<? extends ToolCallResultConverter>` | `DefaultToolCallResultConverter.class` | 返回值转换器（§7.2 自定义挂点） |

**`@ToolParam`**（参数级，仅 2 个属性——没有 `value()`，参数名取方法形参名，编译需 `-parameters`，Spring Boot 4.1 默认开启）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `required()` | `boolean` | `true` | 参数是否必填——写入 inputSchema 的 `required` 数组，模型据此决定是否必须传 |
| `description()` | `String` | `""` | 参数语义与格式说明（单位、格式、取值范围写在这里） |

> `@Tool` 的声明式用法基础（扫描机制、`ToolCallbacks.from` 反射路径）见 [教程 00-Agent基础与核心/03-工具调用]；本表是属性级规格速查。

这段代码里有两条值得写进团队规范的纪律：**身份只从 toolContext 读，绝不接受模型提供的身份参数**——提示注入的典型攻击就是诱导模型调用 `listOrders(tenantId="其他租户")`；**提取时机在订阅链上游**——身份必须在还有上下文的位置提取并固化进 toolContext，往下传的唯一载体就是这个显式参数。

一个框架级的硬校验要知晓（`MethodToolCallback.validateToolContextSupport` 源码实证）：**方法声明了 `ToolContext` 参数，而请求没有传任何 toolContext 时，工具执行会直接抛 `IllegalArgumentException("ToolContext is required by the method as an argument")`**。也就是说，`ToolContext` 参数一旦写进方法签名，就等于向框架声明「本工具必须有调用方上下文」——安全工具（按身份查数据）正该如此，它把「忘传身份」从静默的越权风险变成了显式失败。

### 6.4 为什么不是 ThreadLocal

`executeToolCalls` 是同步调用栈，看起来 ThreadLocal 也能用——但 2.0.0 的工具执行可能发生在 Advisor 循环的任意一轮，且流式路径（`adviseStream`）运行在 Reactor 调度器的 EventLoop 上，ThreadLocal 在线程切换后必然丢失，还会在 EventLoop 上造成跨请求污染。框架自己也是这么处理的——`DefaultToolCallingManager` 源码里恢复 Observation 父 span 用的是 `ToolCallReactiveContextHolder`（从 Reactor Context 读取，internal 包），而非 ThreadLocal。跟随框架的上下文策略，是响应式栈里少踩坑的捷径。

> **想深入？→ [教程 03-WebFlux与响应式编程]**：Reactor Context 的传递规则与 EventLoop 纪律。
> **想深入？→ [教程 15-架构师进阶/16-响应式错误处理]**：响应式链上的异常传播与上下文恢复。

### 6.5 企业级样例⑦：工具参数槽位增强——AugmentedToolCallbackProvider

§6.1–§6.4 解决「调用方 → 工具」的可信上下文通道；这一节是它的**对偶面**：「模型 → 应用」的额外信息通道。官方机制 Tool Argument Augmentation：在工具入参 schema 上**动态追加额外参数字段**——模型看到增强后的 schema，调用时顺手填进推理过程、置信度这类额外信息；应用经 consumer 收到；**原工具只收到自己的参数，一行不改**。

两条通道别混（方向与可信度都相反）：

| 通道 | 方向 | 谁提供数据 | 可信度 | 正确用途 |
|------|------|-----------|--------|---------|
| `toolContext`（§6.1–§6.3） | 应用 → 工具 | 调用方代码 | 可信（模型不可见、不可篡改） | 身份、租户、会话、追踪 ID |
| `AugmentedToolCallbackProvider`（本节） | 模型 → 应用 | **模型自愿填写** | 不可信（模型可编造、可被注入诱导） | 推理过程、置信度、意图备注、记忆线索 |

典型场景（官方口径）：捕获模型的逐步推理（inner thinking）、抽取值得进长期记忆的洞察、采集意图/行为元数据、多 Agent 协作信号——全部**不改任何工具实现**。

规格一次给全（javap 实证，`spring-ai-model-2.0.0`，`org.springframework.ai.tool.augment` 包）：

| 类型 / 方法 | 签名 | 含义 |
|------|------|------|
| `AugmentedToolCallbackProvider<T extends Record>` | implements `ToolCallbackProvider`；`static <T extends Record> Builder<T> builder()` | 泛型 T 必须是 record——增强参数的载体 |
| Builder.`toolObject(Object)` | 包 `@Tool` 对象 | 被增强的原工具（与 `delegate` 二选一） |
| Builder.`delegate(ToolCallbackProvider)` | 包既有 Provider | 已有工具池整体增强 |
| Builder.`argumentType(Class<T>)` | 增强 record 类型 | 其字段（含 `@ToolParam` 描述）并入每个工具的 inputSchema |
| Builder.`argumentConsumer(Consumer<AugmentedArgumentEvent<T>>)` | 增强内容消费口 | 执行前收到模型填的增强参数 |
| Builder.`removeExtraArgumentsAfterProcessing(boolean)` | true = 执行前剥离 | 原工具只收到自己的参数 |
| `AugmentedArgumentEvent<T>`（record） | `arguments()` / `toolDefinition()` / `rawInput()` | 增强参数实例 / 被调工具定义 / 原始入参 JSON |

**全文**（`src/main/java/com/example/toolcall/ToolAugmentDemoRunner.java`，与 Demo 1 工程同包，复用 §2.1 的 `WeatherTools`）：

```java
package com.example.toolcall;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.augment.AugmentedToolCallbackProvider;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring AI 2.0.0 — Demo 7：工具参数槽位增强，模型顺手交出推理过程与置信度 */
@Configuration
public class ToolAugmentDemoRunner {

    /** 增强 record：它的字段会被并入每个工具的 inputSchema，由模型调用时填写 */
    public record AgentThinking(
            @ToolParam(description = "你调用这个工具的理由与预期，一句话", required = true) String innerThought,
            @ToolParam(description = "置信度（low/medium/high）", required = false) String confidence) {
    }

    @Bean
    CommandLineRunner toolAugmentDemo(ChatClient.Builder builder) {
        // 把 §2.1 的 WeatherTools 包进增强 Provider：工具代码零改动
        ToolCallbackProvider provider = AugmentedToolCallbackProvider
                .<AgentThinking>builder()
                .toolObject(new WeatherTools())
                .argumentType(AgentThinking.class)
                .argumentConsumer(event -> {
                    // 模型填的增强参数在工具执行前先到应用这里
                    System.out.println("[增强] 工具 = " + event.toolDefinition().name()
                            + "，理由 = " + event.arguments().innerThought()
                            + "，置信度 = " + event.arguments().confidence());
                })
                .removeExtraArgumentsAfterProcessing(true)   // 剥掉增强参数，原工具只收到 city
                .build();

        ChatClient chatClient = builder.defaultTools(provider).build();

        return args -> {
            String answer = chatClient.prompt()
                    .user("北京今天多少度？出门要加衣服吗？")
                    .call()
                    .content();
            System.out.println("回答：" + answer);
        };
    }
}
```

预期输出（形如——理由与置信度由模型生成，措辞每次不同；**确定性的是 `[增强]` 行先于 `[工具执行]` 行出现**，且 `getWeather` 收到的参数只有 `city`）：

```text
[增强] 工具 = getWeather，理由 = 用户询问北京实时气温并关心穿衣，需要工具查询，置信度 = high
[工具执行] getWeather 被调用，city = 北京
回答：北京今天 12°C、晴，西北风 3 级——建议加一件厚外套。
```

原理一句话：`getToolCallbacks()` 把每个原工具包成 `AugmentedToolCallback`（javap 实证同包）——`getToolDefinition()` 返回 **inputSchema 并入了 argumentType 字段**的增强定义（模型因此「知道」要多填字段）；`call(...)` 先把模型给的完整入参反序列化成「原参数 + 增强参数」，喂给 argumentConsumer，再按 `removeExtraArgumentsAfterProcessing` 决定剥不剥，最后委托原回调执行。

边界：适用 = 需要模型自述推理/置信度做观测、评估、记忆抽取、协作信号的场景；不适用 = 任何需要**可信**的数据——增强参数是模型填的，可被提示注入操纵，身份/权限永远走 `toolContext`（§6.3）；以及工具池很小的常规业务——每个工具的 schema 都会变长，Token 成本换信息收益要算账（多 server MCP 大目录下再叠加增强 schema，优先考虑 §2.5 的渐进披露控制可见面）。

> **想深入？→ [教程 23-SpringAI2-API基准/02-Tool与Observation真实API]**：本节 API 与工具观测属性的实证对照。


## 7. 返回值工程：ToolCallResultConverter 与 returnDirect

Demo 4 第二问的回答里有「退款单号 rf-A123」——`RefundOutput` 这个 Java 对象是怎么变成模型可读文本的？本节拆返回值工程的两件事：转换器三分支与 returnDirect 短路。

### 7.1 DefaultToolCallResultConverter 的三分支

工具方法的返回对象如何变成给模型看的字符串？答案在 `DefaultToolCallResultConverter.convert`（源码实证三分支）：

```java
// spring-ai-model-2.0.0 DefaultToolCallResultConverter（框架源码，节选）
public String convert(@Nullable Object result, @Nullable Type returnType) {
    if (returnType == Void.TYPE) {
        return jsonHelper.toJson("Done");                    // ① 无返回值 → 约定应答 "Done"
    }
    if (result instanceof RenderedImage) {
        // ② 图片 → base64 JSON：{"mimeType":"image/png","data":"..."}
        return jsonHelper.toJson(Map.of("mimeType", "image/png", "data", imgB64));
    }
    else {
        return jsonHelper.toJson(result, true);              // ③ 其余 → JSON 序列化
    }
}
```

对架构师的三点含义：返回对象的**全部字段都会进模型上下文**（③ 分支无脱敏、无裁剪）——含敏感字段的实体直接返回就是数据泄露；`void` 工具不是「没有反馈」，模型收到 `"Done"`；图片有官方通路（base64 JSON），视觉模型可直接消费。

### 7.2 自定义 Converter：在返回值上做工程

`@Tool` 注解有 `resultConverter()` 属性（javap 实证：`Class<? extends ToolCallResultConverter> resultConverter()`），`FunctionToolCallback.Builder` 有 `toolCallResultConverter(...)`。自定义 converter 是**返回值治理**的标准挂点。

### 7.3 企业级样例⑥：大结果落盘换引用

报表查询、日志检索类工具动辄返回几万行——直接 JSON 进上下文，一次调用烧掉整个窗口，还挤掉对话历史。模式：**超阈值落盘，给模型一个可下载的引用 + 头部摘要**：

```java
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

// Spring AI 2.0.0
import org.springframework.ai.tool.execution.ToolCallResultConverter;

/**
 * 大结果落盘 Converter：超过阈值的工具结果写入对象存储/本地盘，
 * 返回给模型的是「摘要 + 引用」——上下文窗口留给推理，不留给数据倾倒。
 * 挂接方式：@Tool(resultConverter = OffloadResultConverter.class)
 * 或 FunctionToolCallback.builder(...).toolCallResultConverter(new OffloadResultConverter())
 */
public class OffloadResultConverter implements ToolCallResultConverter {

    /** 落盘阈值（字符数）：约等于 4K Token 上下文占用量 */
    private static final int THRESHOLD = 16_000;

    private final Path storageDir;
    private final String publicBaseUrl;

    public OffloadResultConverter(Path storageDir, String publicBaseUrl) {
        this.storageDir = storageDir;
        this.publicBaseUrl = publicBaseUrl;
    }

    @Override
    public String convert(Object result, Type returnType) {
        String json = String.valueOf(result);

        if (json.length() <= THRESHOLD) {
            return json;
        }

        String refId = "res-" + UUID.randomUUID();
        try {
            Files.createDirectories(storageDir);
            Path target = storageDir.resolve(refId + ".json");
            Files.writeString(target, json, StandardCharsets.UTF_8);
        }
        catch (Exception e) {
            // 落盘失败也不能丢信息：退化为强截断 + 明确标记
            return json.substring(0, THRESHOLD) + "\n...[结果过大且落盘失败，已截断]";
        }

        // 给模型的引用体：头 800 字符预览 + 完整数据引用 + 主动使用指引
        String preview = json.substring(0, Math.min(800, json.length()));
        return """
                {"summary":"结果共 %d 字符，已超出上下文预算，完整数据已存档。",
                 "preview":"%s",
                 "fullResultUrl":"%s/%s.json",
                 "hint":"如需完整数据，请调用 downloadResult 工具获取该引用。"}
                """.formatted(json.length(), preview.replace("\"", "'"), publicBaseUrl, refId);
    }
}
```

配套纪律：引用要有 **TTL 与清理策略**（落盘文件含业务数据，按合规留存期定期清）；`hint` 字段不是装饰——明确告诉模型「下一步可以做什么」，能显著提高它正确使用引用的比率（呼应调优系列的返回值工程）。

> **想深入？→ [教程 18-调优实战与方法论/04-工具调优上：接口设计学]**：resultFormatter、截断策略与可行动错误信息的完整方法论。

### 7.4 returnDirect：跳过模型润色的直通车

`@Tool(returnDirect = true)` 或 `ToolMetadata.builder().returnDirect(true).build()` 声明的工具，其结果**不回给模型**，由 `ToolCallingAdvisor` 经 `buildGenerations` 直接作为最终 Generation 返回（§3.2 第 ⑥ 步的 `break`）。语义上的 AND 规则（§4.3 第 5 步）决定了它只适合**单工具独轮**：本轮模型只调了这一个工具、且它是 returnDirect，才短路。

适用判断：结果的「最终形态」已由工具给出、模型再加工只会引入错误或延迟的场景——查快递单号状态（结果就是结构化事实）、查询账户余额（数字不容润色）、触发一次通知后的回执。不适用：结果需要与用户语气衔接的自然语言场景（模型润色正是价值所在）。


## 8. Demo 3：不重启上下线一个工具——ToolCallbackResolver 与运行时注册

Demo 3 的目标：**应用不重启、ChatClient 不重建，让一个工具完成「上线 → 被模型调用 → 下线」的完整生命周期**。三次问同一句话，现象对比就是本节全部知识。

### 8.1 企业级样例⑤：动态注册与注销

实现 `ToolCallbackResolver`，配一个并发安全的注册表，工具就能在**不重启、不重建 ChatClient** 的前提下上下线——前提是自定义 `ToolCallingManager` 并把它装配进 `ToolCallingAdvisor`：

```java
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Spring AI 2.0.0
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.stereotype.Component;

/**
 * 动态工具注册表：实现 ToolCallbackResolver，挂进 DefaultToolCallingManager 的兜底查找位。
 * options 内静态池优先；注册表兜底——静态与动态工具共存。
 */
@Component
public class DynamicToolRegistry implements ToolCallbackResolver {

    private final Map<String, ToolCallback> dynamicTools = new ConcurrentHashMap<>();
    private final Map<String, Long> registeredAt = new ConcurrentHashMap<>();

    /** 上线一个工具（管理端调用；生产环境前置鉴权与审计） */
    public void register(ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        dynamicTools.put(name, callback);
        registeredAt.put(name, System.currentTimeMillis());
    }

    /** 下线：已发出的对话若正处于循环中，下一轮查找即失败并得到明确报错 */
    public void unregister(String toolName) {
        dynamicTools.remove(toolName);
        registeredAt.remove(toolName);
    }

    @Override
    public ToolCallback resolve(String toolName) {
        return dynamicTools.get(toolName);
    }

    public List<String> listNames() {
        return List.copyOf(dynamicTools.keySet());
    }
}
```

装配位置与 §3.3 完全一致（`ChatClient.builder` 五参重载 + `ToolCallingAdvisor.builder()`），唯一差异是把注册表挂进 Manager 的 resolver 位（下面把装配片段补全成可编译形态；放进任意 `@Configuration` 即可，注册表是上面的 `@Component` 单例）：

```java
import io.micrometer.observation.ObservationRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.annotation.Bean;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.Configuration;

/** Demo 3 的客户端装配：与 §3.3 的差异只在 ToolCallingManager 一处（注册表挂进兜底查找位） */
@Configuration
public class DynamicToolClientConfig {

    @Bean
    ChatClient dynamicToolClient(ChatModel chatModel,
                                 ObservationRegistry observationRegistry,
                                 DynamicToolRegistry registry) {
        ToolCallingManager dynamicToolCallingManager = DefaultToolCallingManager.builder()
                .observationRegistry(observationRegistry)
                .toolCallbackResolver(registry)   // DynamicToolRegistry 挂进兜底查找位
                .toolExecutionExceptionProcessor(DefaultToolExecutionExceptionProcessor.builder()
                        .alwaysThrow(false)
                        .build())
                .build();

        return ChatClient.builder(
                        chatModel,
                        observationRegistry,
                        null,
                        null,
                        ToolCallingAdvisor.builder().toolCallingManager(dynamicToolCallingManager))
                .build();
    }
}
```

> **装配细节**：`.advisorOrder(...)` 不设置即可——Builder 默认值就是 `DEFAULT_ORDER`（`HIGHEST_PRECEDENCE + 300`）；`toolExecutionEligibilityChecker` 同理保留默认（`hasToolCalls` 判定）。传了自定义 `ToolCallingAdvisor.Builder` 后，`observationRegistry` 不会自动透传给内部的 `ToolCallingManager`（§3.3 的源码行为），所以上面必须显式 `.observationRegistry(...)`。

跑 Demo 3（`clockTool()` 即 §5.1 的最小 Supplier 工具，加一行执行日志让「工具真的跑了」可见）：

```java
package com.example.toolcall;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring AI 2.0.0 — Demo 3：不重启上下线一个工具，连问三次看现象对比 */
@Configuration
public class DynamicToolDemoRunner {

    @Bean
    CommandLineRunner dynamicToolDemo(ChatClient dynamicToolClient, DynamicToolRegistry registry) {
        return args -> {
            ask(dynamicToolClient, registry, "现在几点了？");     // ① 工具未上线：模型只能如实说做不到

            registry.register(clockTool());                       // ② 管理端上线（不重启、不重建客户端）
            ask(dynamicToolClient, registry, "现在几点了？");     // ③ 工具被调用，回答带真实时间

            registry.unregister("currentClock");                  // ④ 下线（生产要先摘流量，见下方红线）
            ask(dynamicToolClient, registry, "现在几点了？");     // ⑤ 回到 ① 的形态
        };
    }

    /** 按请求装配工具池：模型可见清单 = 注册表当前内容（§2.4 租户池的同型动作） */
    private void ask(ChatClient client, DynamicToolRegistry registry, String question) {
        List<ToolCallback> pool = registry.listNames().stream().map(registry::resolve).toList();
        String answer = client.prompt()
                .user(question)
                .options(ToolCallingChatOptions.builder().toolCallbacks(pool))   // 传 Builder 不 build（§2.3）
                .call()
                .content();
        System.out.println("回答：" + answer);
    }

    /** §5.1 的最小 Supplier 工具，加一行执行日志让现象可见 */
    private ToolCallback clockTool() {
        return FunctionToolCallback
                .builder("currentClock", () -> {
                    String now = java.time.LocalDateTime.now().toString();
                    System.out.println("[工具执行] currentClock -> " + now);
                    return now;
                })
                .description("获取服务器当前时间，ISO-8601 格式")
                .build();   // Supplier 重载已自动 .inputType(Void.class)
    }
}
```

预期输出（形如——回答措辞每次生成可能不同；**确定性的是那行 `[工具执行]` 日志只在 ③ 出现**，①/⑤ 的工具池是空列表，模型根本看不到工具）：

```text
回答：抱歉，我无法获取实时时间——我没有可用的查询时间的工具。
[工具执行] currentClock -> 2026-11-07T14:32:05.123
回答：现在是 2026 年 11 月 7 日 14 点 32 分（服务器时间）。
回答：抱歉，我无法获取实时时间——我没有可用的查询时间的工具。
```

两个角色别混：注册表在 Demo 3 里同时充当**模型可见清单源**（`ask()` 按请求从注册表装配池，§2.4 租户池的同型动作）和**执行期兜底查找源**（resolver 位——第二级查找什么时候被走到，见下节）。

动态上线的治理红线：

- **注销不是瞬间安全**——已进入 Advisor 循环的对话若在下一轮查找时工具已消失，会得到 `IllegalStateException`（§8.2），应先摘流量（从模型可见池移除，让模型不再选择它）再延迟注销；
- **上线要走灰度**——新工具先进灰度租户池（§2.4 的授权机制天然支持），观察 `TOOL_CALL` 观测指标后再全量。

> **想深入？→ [教程 11-企业级架构主干/10-灰度发布与版本管理]**：工具版本与 Prompt/模型灰度共用同一套流量切分机制。
> **想深入？→ [教程 11-企业级架构主干/04-工具执行可观测与审计]**：`spring.ai.tools.observations.include-content` 与 TOOL_CALL 观测的完整配置。

### 8.2 两级查找：options 优先，resolver 兜底

Demo 3 的 ③ 里工具被执行、① 里模型根本看不到工具——工具的「可见」与「可执行」各查一次。§4.3 第 4 步的查找顺序值得单独成节，因为它是**插件化工具架构的挂点**。`DefaultToolCallingManager.executeToolCall` 源码：

```java
// spring-ai-model-2.0.0 DefaultToolCallingManager（框架源码，节选）
ToolCallback toolCallback = toolCallbacks.stream()
    .filter(tool -> toolName.equals(tool.getToolDefinition().name()))
    .findFirst()
    .orElseGet(() -> this.toolCallbackResolver.resolve(toolName));   // 第二级：resolver 兜底

if (toolCallback == null) {
    throw new IllegalStateException("No ToolCallback found for tool name: " + toolName);
}
```

模型 hallucinate 出一个不存在的工具名时，走完两级查找后抛 `IllegalStateException`——注意这不是回填，是**硬失败**（名字查找失败属于模型行为错误，与工具执行失败不同类）。默认 resolver 是 `DelegatingToolCallbackResolver(List.of())`——空链，直接返回 null。所以：**不配置 resolver 时，options 里没有的工具就是真的不存在**——这条断言只对手工 `builder().build()` 装出的 Manager 成立。⚠ **Boot 应用不一样**：自动装配的 `ToolCallingManager` 注入的 resolver 收集了容器内**全部** `ToolCallback` Bean 与非 MCP `ToolCallbackProvider` Bean（`ToolCallingAutoConfiguration` sources 实证：`StaticToolCallbackResolver` 收拢后包进 `DelegatingToolCallbackResolver`）——没挂到本次请求 options 里的工具，也可能被按名兜底执行（"以为不存在其实在"的安全误判源）。想收窄 Boot 应用的执行面，自定义一个 `ToolCallbackResolver` Bean 即可整体替换自动装配版（`@ConditionalOnMissingBean` 语义）。


## 9. Demo 4：给工具执行装上审批与审计——企业级自定义 ToolCallingManager

Demo 4 给退款工具（§5.1 的 `refundOrder`）装上审批门：**未批准的调用被「拒绝回填」挡下（模型向用户转述审批要求，对话不炸），审批中心放行后同一句话直接执行**——全程审计日志逐笔留痕。验证出口 = 审计日志行（接口验证三出口之 grep 日志）。

### 9.1 完整样例：审批 + 审计装饰器

```java
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 审批 + 审计装饰器：implements ToolCallingManager，内部委托 delegate。
 * 审计：每次 executeToolCalls 记录 工具名/参数/租户/时间戳；
 * 审批：命中危险工具名单时查审批缓存——已批准放行，未批准回填拒绝说明（不抛异常）；
 * 轮次熔断：同一会话超过上限直接抛出（框架无内建上限，这里补上）。
 *
 * WebFlux 注意：executeToolCalls 是同步方法，审批查询走本地缓存而非远程阻塞调用；
 * 远程审批流的异步挂起/恢复见教程 11-企业级架构主干/09-Human-in-the-Loop与审批流。
 */
public class GovernedToolCallingManager implements ToolCallingManager {

    private static final int MAX_ROUNDS = 10;

    private final ToolCallingManager delegate;
    private final Set<String> dangerousTools;
    private final AuditSink auditSink;

    /** 审批缓存：toolName:tenantId → 是否已批准（生产环境由审批工作流回写） */
    private final Map<String, Boolean> approvalCache = new ConcurrentHashMap<>();

    /** 同一会话已执行的轮次（key: 会话标识，生产环境从 toolContext 取） */
    private final Map<String, Integer> roundCounter = new ConcurrentHashMap<>();

    public GovernedToolCallingManager(ToolCallingManager delegate,
                                      Set<String> dangerousTools,
                                      AuditSink auditSink) {
        this.delegate = delegate;
        this.dangerousTools = Set.copyOf(dangerousTools);
        this.auditSink = auditSink;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return delegate.resolveToolDefinitions(chatOptions);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        AssistantMessage assistantMessage = chatResponse.getResults()
                .stream()
                .filter(g -> !g.getOutput().getToolCalls().isEmpty())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No tool call requested by the chat model"))
                .getOutput();

        String tenantId = extractTenant(prompt);
        String sessionKey = sessionKeyOf(prompt, tenantId);

        // ① 轮次熔断：死循环防护（每个会话独立计数）
        int rounds = roundCounter.merge(sessionKey, 1, Integer::sum);
        if (rounds > MAX_ROUNDS) {
            roundCounter.remove(sessionKey);
            throw new IllegalStateException("工具循环超过 " + MAX_ROUNDS + " 轮，已熔断：session=" + sessionKey);
        }

        // ② 审计 + 审批前置检查：对每个待执行的工具调用逐个判断
        for (AssistantMessage.ToolCall toolCall : assistantMessage.getToolCalls()) {
            auditSink.record(Map.of("event", "TOOL_CALL_REQUEST", "tenantId", tenantId,
                    "tool", toolCall.name(), "arguments", toolCall.arguments(),
                    "round", String.valueOf(rounds)));

            if (dangerousTools.contains(toolCall.name())) {
                String approvalKey = toolCall.name() + ":" + tenantId;
                boolean approved = Boolean.TRUE.equals(approvalCache.get(approvalKey));
                if (!approved) {
                    auditSink.record(Map.of("event", "TOOL_CALL_PENDING", "tenantId", tenantId,
                            "tool", toolCall.name()));
                    // ③ 未批准：不抛异常，把拒绝说明回填成工具结果——
                    //    模型会向用户转述审批要求，对话得以自然继续
                    return rejectWithMessage(prompt, chatResponse, toolCall,
                            "工具 " + toolCall.name() + " 属高风险操作，需要管理员在审批中心批准后重试。"
                                    + "请向用户说明该请求已进入审批流程，审批通过后可重新发起。");
                }
                auditSink.record(Map.of("event", "TOOL_CALL_APPROVED", "tenantId", tenantId,
                        "tool", toolCall.name()));
            }
        }

        // ④ 正常放行：委托默认实现（两级查找、Observation、异常回填全部继承）
        return delegate.executeToolCalls(prompt, chatResponse);
    }

    /** 构造「拒绝回填」：手工拼 ToolResponseMessage 并重建历史，语义与默认实现一致 */
    private ToolExecutionResult rejectWithMessage(Prompt prompt, ChatResponse chatResponse,
                                                  AssistantMessage.ToolCall toolCall, String message) {
        AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
        ToolResponseMessage rejection = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(
                        toolCall.id(), toolCall.name(), message)))
                .build();

        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistantMessage);
        history.add(rejection);

        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(false)
                .build();
    }

    /** 审批工作流回写批准结果（审批中心回调） */
    public void approve(String toolName, String tenantId) {
        approvalCache.put(toolName + ":" + tenantId, true);
    }

    private String extractTenant(Prompt prompt) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions opts
                && opts.getToolContext().get("tenantId") != null) {
            return String.valueOf(opts.getToolContext().get("tenantId"));
        }
        return "unknown";
    }

    private String sessionKeyOf(Prompt prompt, String tenantId) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions opts
                && opts.getToolContext().get("conversationId") != null) {
            return tenantId + ":" + opts.getToolContext().get("conversationId");
        }
        return tenantId + ":default";
    }

    /** 审计落地接口：生产实现接 Kafka/日志审计库 */
    public interface AuditSink {
        void record(Map<String, String> event);
    }
}
```

> 存放位置：`src/main/java/com/example/toolcall/GovernedToolCallingManager.java`——顶部补一行 `package com.example.toolcall;`，其余逐字照抄；`RefundToolFactory` 同包（§5.1）。

装配方式与 §8.1 相同（`ChatClient.builder` 五参重载 + `ToolCallingAdvisor.builder().toolCallingManager(governed)`），装饰器包住 `DefaultToolCallingManager`，三层治理叠加生效。跑 Demo 4：

```java
package com.example.toolcall;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
// Spring AI 2.0.0
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.micrometer.observation.ObservationRegistry;

/** Spring AI 2.0.0 — Demo 4：未批准拒绝回填 → 审批放行，审计日志逐笔留痕 */
@Configuration
public class ApprovalDemoRunner {

    @Bean
    CommandLineRunner approvalDemo(ChatModel chatModel) {
        // 装配 GovernedToolCallingManager：包住默认 Manager，危险名单只列退款工具
        GovernedToolCallingManager governed = new GovernedToolCallingManager(
                ToolCallingManager.builder().build(),
                Set.of("refundOrder"),
                new LoggingAuditSink());

        // 五参 builder：第 5 参传入自定义 ToolCallingAdvisor.Builder（§3.3 的替换默认循环组件入口）
        ChatClient client = ChatClient.builder(
                        chatModel,
                        ObservationRegistry.NOOP,
                        null,
                        null,
                        ToolCallingAdvisor.builder().toolCallingManager(governed))
                .build();

        ToolCallback refundTool = new RefundToolFactory().refundTool("zh");   // §5.1 的退款工具

        return args -> {
            // 第一问：refundOrder 在危险名单且未批准 → 装饰器回填拒绝说明
            System.out.println("第一问回答：" + ask(client, refundTool));

            governed.approve("refundOrder", "t-1001");   // 审批中心放行（生产是异步工作流回调）

            // 第二问：同一句话，批准后直接执行
            System.out.println("第二问回答：" + ask(client, refundTool));
        };
    }

    private String ask(ChatClient client, ToolCallback refundTool) {
        return client.prompt()
                .user("帮我退掉订单 A123 的 199 元款项")
                // options 传 Builder 不 build（§2.3）；身份走 toolContext 不走模型参数（§6）
                .options(ToolCallingChatOptions.builder()
                        .toolCallbacks(List.of(refundTool))
                        .toolContext("tenantId", "t-1001")
                        .toolContext("userId", "u-9527"))
                .call()
                .content();
    }

    /** 最小审计落地：审计事件打成一行日志（TreeMap 排序让输出键序确定；生产接 Kafka/审计库） */
    static class LoggingAuditSink implements GovernedToolCallingManager.AuditSink {
        @Override
        public void record(Map<String, String> event) {
            System.out.println("[审计] " + new TreeMap<>(event));
        }
    }
}
```

预期输出（形如——`arguments` 的 JSON 内容与两问的回答措辞由模型生成；**确定性的是四行 `[审计]` 日志的事件序列**：REQUEST→PENDING→REQUEST→APPROVED）：

```text
[审计] {arguments={"orderId":"A123","reason":"订单问题退款","amount":199.0}, event=TOOL_CALL_REQUEST, round=1, tenantId=t-1001, tool=refundOrder}
[审计] {event=TOOL_CALL_PENDING, tenantId=t-1001, tool=refundOrder}
第一问回答：您的退款请求属于高风险操作，需要管理员在审批中心批准后重试。该请求已进入审批流程，审批通过后可重新发起。
[审计] {arguments={"orderId":"A123","reason":"订单问题退款","amount":199.0}, event=TOOL_CALL_REQUEST, round=2, tenantId=t-1001, tool=refundOrder}
[审计] {event=TOOL_CALL_APPROVED, tenantId=t-1001, tool=refundOrder}
第二问回答：退款已受理：退款单号 rf-A123，当前状态 PROCESSING by u-9527。
```

两问之间的差异只有一个动作（`approve`）——这就是「拒绝回填」与「放行」的分界。除了审计日志行，每次真正的工具执行还挂在 `TOOL_CALL` Observation 上（§3.1 表格第 1 行的 `observationRegistry` 挂点）；Demo 4 传了 `NOOP` 等于关观测——生产换真实 registry 后即可在 Trace 与指标出口看到（配置正本见文末 [教程 11-企业级架构主干/04-工具执行可观测与审计]）。

### 9.2 为什么装饰 Manager，而不是写 Advisor

HITL（危险操作人工审批）的落点选择，在 2.0.0 的架构下有唯一正解：**装饰 `ToolCallingManager`**。理由有三：

1. **单一执行入口**：无论调用方用 ChatClient 还是手工循环、无论循环跑多少轮、无论静态还是动态工具——每次工具执行必经 `executeToolCalls`。装饰这里 = 覆盖 100% 的执行。
2. **Advisor 层管不了执行细节**：`ToolCallingAdvisor` 只编排（决定何时调 executeToolCalls），拿不到单个工具的参数粒度；自己写审批 Advisor 则要重新实现整个循环逻辑（轮次、历史续接、returnDirect 短路……），重复造框架已有且仍在演进的轮子。
3. **异常回填语义天然配合**：审批拒绝时返回一个「拒绝说明」作为工具结果回填给模型，模型会向用户转述「该操作需管理员批准」——而不是抛异常炸掉整个对话。

本体系的架构铁律正是：「HITL 正确落点：`ToolCallingManager` 装饰器或 `ToolCallback` 包装层，不是 Advisor」。Demo 4 的两问现象就是这条铁律的用户视角：拒绝以「回答」出现，不是以异常出现。

### 9.3 审批状态机与异步展开

上面的同步拒绝回填解决了「当下这一轮怎么办」；完整的审批工作流是跨轮次甚至跨时间的状态迁移：

```mermaid
stateDiagram-v2
    [*] --> 待审批: 模型请求危险工具<br/>装饰器拦截并回填拒绝说明
    待审批 --> 已批准: 管理员在审批中心放行<br/>approvalCache 回写 true
    待审批 --> 已拒绝: 管理员驳回<br/>模型获知并转述用户
    待审批 --> 已超时: 超过审批时限<br/>自动驳回并通知
    已批准 --> 执行中: 模型（或用户）重新发起<br/>装饰器校验缓存放行
    执行中 --> 已完成: delegate.executeToolCalls<br/>结果回填模型
    已拒绝 --> [*]
    已超时 --> [*]
    已完成 --> [*]
```

设计要点：**拒绝回填的措辞是给模型读的**——它决定了模型能否向用户准确转述当前状态（呼应调优系列的可行动错误信息）；**批准粒度建议到「工具 + 参数摘要」级**（「允许 refundOrder 但金额 ≤ 500」），粗粒度的工具级白名单会把审批门变成橡皮章。

> **想深入？→ [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]**：异步审批挂起、会话恢复与升级机制的完整设计。
> **想深入？→ [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期]**：装饰器内的审计事件如何与 TOOL_CALL span 关联到同一条 Trace。


## 10. 工具循环的边界控制

框架把循环交给 `ToolCallingAdvisor` 之后，只给了「继续条件」（`ToolExecutionEligibilityChecker`），没有给「停止条件」——一个会反复调工具的模型可以在同一条请求里无限循环下去。这一节回答四类边界分别在哪一层拦、拦下后用哪种语义收口。流式下 delta 怎么聚合、聚合残缺怎么暴露，正本在 [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.3]；本节对 `call()` 与 `stream()` 两条路径同时成立——两条路径共用同一个 `ToolCallingManager` 入口。

### 10.1 框架默认：没有轮次上限（实证）

先给结论再给证据：**Spring AI 2.0.0 的 `ToolCallingAdvisor` 不设最大轮次，也没有超时或预算配置位**。证据链如下：

| 检查点 | 实证结论 | 出处 |
|---|---|---|
| 同步循环 | `do { ... } while (isToolCall)`，循环条件只有「响应里是否还有 tool_calls」 | `ToolCallingAdvisor.java` L139-L185 |
| 流式循环 | 工具执行后用 `internalStream(...)` **递归**下一轮，无计数器、无深度参数 | 同文件 L284-L333（递归点 L327-L329） |
| options / 接口面 | `ToolCallingChatOptions` 只有 `getToolCallbacks()` / `getToolContext()` / `mutate()`；`ToolCallingManager` 只有 `resolveToolDefinitions` / `executeToolCalls` 两个抽象方法——都没有轮次、超时、预算概念 | javap `spring-ai-model-2.0.0` 实证（§3.1） |

对 `spring-ai-client-chat` / `spring-ai-model` 两个模块的 sources 做常量检索，`maxIterations` / `maxRounds` / `MAX_ROUNDS` 零命中——不存在隐藏开关。**结论：框架不设轮次上限，死循环防护是应用层的责任**；提示词里写「最多调用三次工具」不构成约束，只有代码里的计数器算数（`ManualToolLoop` 的 `maxRounds`、`GovernedToolCallingManager` 的 `MAX_ROUNDS`、Demo 5 的守卫，都是这个责任的三种落法）。

**默认历史策略的代价**：`conversationHistoryEnabled` 默认 `true`（Builder L429），每轮把 `conversationHistory()`（原始消息 + 本轮 `AssistantMessage` + `ToolResponseMessage`）整体作为下一轮指令（L190-L202）。第 N 轮请求携带 `k + 2(N−1)` 条消息，N 轮累计 prompt ≈ `N·k + N(N−1)·m`（m = 每组工具往返的 token）——工具结果越大、轮次越多，**账单呈二次增长**，上下文窗口也会先于预算耗尽。

三条对冲手段常组合使用：

- `conversationHistoryEnabled(false)` + 记忆 Advisor——每轮只喂 system + 最后一条（L193-L199）；代价是模型看不到更早的工具细节，需记忆策略兜底（§3.4）；
- 工具结果截断/落盘（§7.3）；
- 轮次与预算双封顶（本节，Demo 5 给完整实现）。

> **⚠ 2.0.1+ 形态：框架补上了调用上限与解析兜底（本仓锁定 2.0.0 时以下能力均不存在，升级即默认生效——提及必标版本，防升级后行为突变无预警）**。① **Tool Call Limits**：`DefaultToolCallingManager` 自带每轮调用上限（单工具默认 **40** 次、全部工具合计默认 **150** 次，常量 `DEFAULT_MAX_CALLS_PER_TOOL`/`DEFAULT_MAX_TOTAL_TOOL_CALLS`），超限抛 `ToolCallLimitExceededException`（携带工具名/上限值/已执行的部分结果，finish reason 专用常量），`ToolCallingAdvisor` 捕获后把违约作为最终响应返回；行为可用 `onLimitExceeded(ToolCallLimitBehavior.THROW / RETURN_ERROR_RESPONSE)` 二选一（后者跳过调用、回填错误 `ToolResponse`，对话继续）。五配置键（官方 tools.adoc *Tool Call Limits* 节，2.0.0 的 `DefaultToolCallingManager.Builder` javap 无对应方法）：
>
> | 键（2.0.1+） | 默认值 | 作用 |
> |------|------|------|
> | `spring.ai.tools.limits.max-calls-per-tool-default` | `40` | 单工具每轮上限，`-1` 关闭 |
> | `spring.ai.tools.limits.max-calls-per-tool.<name>` | — | 单工具覆盖；`-1` 豁免该工具 |
> | `spring.ai.tools.limits.excluded-tools` | — | 豁免名单 |
> | `spring.ai.tools.limits.max-total-tool-calls` | `150` | 全部工具合计每轮上限，`-1` 关闭 |
> | `spring.ai.tools.limits.on-limit-exceeded` | `THROW` | 超限行为：`THROW` / `RETURN_ERROR_RESPONSE` |
>
> 计数只统计**当前轮**（从最后一条 `UserMessage` 起的 `ToolResponseMessage`），外层记忆 Advisor 重放的历史不计入，Manager 实例可并发共享。② **Tool Resolution fallback**：`spring.ai.tools.resolution.fallback.enabled=true`（默认 `false`；builder 对应 `.resolutionFallbackEnabled(true)`）后，"resolver 可达但本次请求未挂载"的工具可被模型按名解析执行——官方 WARNING 同口径：**resolver 能摸到的每一个工具（含高危工具）都可能被按名执行**，只有完全掌控 resolver 暴露面时才允许开。§8.2 的 Boot 自动装配语境正是这条边界的前置知识。

### 10.2 四类边界的落点表

| 边界类型 | 拦在哪一层 | 不拦的默认行为（实证） | 拦下后的返回形态 |
|---|---|---|---|
| **最大轮次** | `ToolCallingManager` 装饰器（每轮必经，§9.2）或手工循环计数（§4.1 的 `maxRounds`） | 无上限：`do-while` / 递归都没有计数器（§10.1 证据链） | 硬失败或优雅收口，按 §10.3 判据选 |
| **墙钟 / Token 预算** | 墙钟：Manager 装饰器，每次 `executeToolCalls` 前检查 deadline（模型生成本身靠 HTTP 客户端/流空闲超时，09 §3.2）；Token：循环内层 Advisor（order 大于 `DEFAULT_ORDER`，每轮可见本轮响应）或观测/计量层 | 框架无时间/预算概念（options javap 无相关键）；历史默认累积 → prompt token 二次增长（§10.1） | 优雅收口优先；「预算闸门不可恢复」类用硬失败；累计 Token 需与轮次同构的会话窗口状态 |
| **单次工具结果截断** | `ToolCallResultConverter`（§7.2/§7.3） | `DefaultToolCallResultConverter` 全量 JSON 进上下文（§7.1 三分支），没有长度上限；结果直接进入下一轮 prompt | 截断 + 明确标记，或落盘换引用（§7.3 样例） |
| **递归深度**（工具内再调 Agent） | 工具实现层；深度计数走 `toolContext`（§6，别用 ThreadLocal） | 框架完全不可见：工具就是普通方法调用，深度 = JVM 栈，`StackOverflowError` 才暴露 | 工具内拒绝并回填「嵌套过深」给模型（错误是输出，§4.4） |

### 10.3 Demo 5：轮次 + 墙钟守卫——硬失败 vs 优雅收口

超限后的两种收口语义先对照清楚：

| 语义 | 实现 | 调用方看到什么 | 适用判据 |
|---|---|---|---|
| **硬失败** | 抛 `IllegalStateException`（或其他非受检异常） | `call()`：异常直接抛出；`stream()`：`onError` 传播，到 SSE 边界翻译成 error 帧（09 §3.1） | 安全违规、预算闸门不可恢复、无人值守批处理/CI 必须显式失败、审计要求失败可见 |
| **优雅收口** | 构造 `ToolExecutionResult`：历史最后一条是合成的 `ToolResponseMessage`，并置 `returnDirect(true)` | 客户端收到一段最终文本（`buildGenerations` 把 `responseData` 包成 `Generation`，`FINISH_REASON=returnDirect`），循环停止，不再发起模型调用 | 面向用户的对话；需要说明「为什么停、已有信息足够回答什么」；允许用户缩小范围后重试 |

优雅收口能成立的机制在 `ToolExecutionResult.buildGenerations`（L67-L84）：它检查 `conversationHistory` 的**最后一条消息**，若为 `ToolResponseMessage`，就把每条 `ToolResponse.responseData` 包成一个 `AssistantMessage` 作为最终 `Generation` 返回。所以「给用户一句收口说明」不需要额外通道——把它写进合成的工具结果即可。注意它是按 `ToolResponse` 逐条生成 Generation 的：本轮有多个工具调用时，每个 id 都要回一条（协议配对），客户端 `content()` 取第一条。

下面的守卫把两种语义都装好（默认走优雅收口，硬失败是注释掉的一行变体；import 清单与 §9.1 的 `GovernedToolCallingManager` 同源，已并入代码块）：

```java
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

// Spring AI 2.0.0 —— 轮次 + 墙钟守卫：装饰 ToolCallingManager，每次工具执行前检查
public class RoundGuardToolCallingManager implements ToolCallingManager {

    private final ToolCallingManager delegate;
    private final int maxRounds;                       // 单个工具循环允许的最大轮次
    private final Duration maxWallClock;               // 从首次工具执行起算的墙钟上限

    /** 会话窗口。正常结束的会话不会再回到这里，生产环境须按 TTL 回收（如 Caffeine expireAfterWrite） */
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public RoundGuardToolCallingManager(ToolCallingManager delegate, int maxRounds, Duration maxWallClock) {
        this.delegate = delegate; this.maxRounds = maxRounds; this.maxWallClock = maxWallClock;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return delegate.resolveToolDefinitions(chatOptions);   // 与循环边界无关，原样透传
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        AssistantMessage assistant = chatResponse.getResults().stream()
                .filter(g -> !g.getOutput().getToolCalls().isEmpty()).findFirst()
                .orElseThrow(() -> new IllegalStateException("No tool call requested by the chat model"))
                .getOutput();

        // 会话键只从 toolContext 取（§6.3）：模型参数可伪造，会话键不可
        Object conversationId = prompt.getOptions() instanceof ToolCallingChatOptions o
                ? o.getToolContext().get("conversationId") : null;
        String key = conversationId != null ? String.valueOf(conversationId) : "anonymous";
        Window window = windows.computeIfAbsent(key, k -> new Window(System.nanoTime()));

        // 先记账再判断：失败也消耗一轮（fail-safe），否则「失败 → 重试」可无限绕过预算
        int round = window.nextRound();
        long elapsed = System.nanoTime() - window.startedAtNanos;
        // 两条边界同权：轮次用尽或墙钟超时都进入收口，原因写进合成结果供模型转述
        if (round > maxRounds || elapsed > maxWallClock.toNanos()) {
            windows.remove(key);                           // 终止即释放，避免会话表无限增长
            String reason = round > maxRounds ? "达到 " + maxRounds + " 轮上限"
                    : "工具循环超过 " + maxWallClock.toSeconds() + " 秒";
            // 硬失败变体：安全/计费闸门改为 throw new IllegalStateException(reason)
            return gracefulStop(prompt, assistant, reason);
        }
        // 未超限的轮次不做任何额外动作，守卫本身不改变默认执行语义
        return delegate.executeToolCalls(prompt, chatResponse);   // 未超限：完全继承默认语义
    }

    /** 优雅收口：把「为什么停」作为最后一条工具结果交还调用方，不再发起模型调用 */
    private ToolExecutionResult gracefulStop(Prompt prompt, AssistantMessage assistant, String reason) {
        // 每个 tool_call id 都回一条：协议要求一一配对；这段历史仍会被审计回放与记忆落库读取
        List<ToolResponseMessage.ToolResponse> responses = assistant.getToolCalls().stream()
                .map(call -> new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                        "已停止继续调用工具：" + reason + "。请基于已有信息回答；如信息不足，请提示用户缩小范围。"))
                .toList();
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistant);
        // 历史顺序 = 原始消息 + 本轮 assistant + 工具结果；顺序错会让模型按 id 配对失败
        history.add(ToolResponseMessage.builder().responses(responses).build());
        // returnDirect=true：buildGenerations 把最后一条 ToolResponseMessage 包成最终 Generation，循环停住
        return ToolExecutionResult.builder().conversationHistory(history).returnDirect(true).build();
    }

    private static final class Window {
        private final long startedAtNanos;
        private int rounds;
        private Window(long startedAtNanos) { this.startedAtNanos = startedAtNanos; }
        private synchronized int nextRound() { return ++rounds; }
    }
}
```

装配方式与 §9.1 相同：`ToolCallingAdvisor.builder().toolCallingManager(new RoundGuardToolCallingManager(defaultManager, 8, Duration.ofSeconds(60)))`。装饰可以叠层——Demo 5 把守卫套在 Demo 4 的审批装饰器外面（`new RoundGuardToolCallingManager(governed, 8, Duration.ofSeconds(60))`），审批在内、边界在外。四个设计选择值得在评审里说清楚：

- **计数放在 Manager 而不是 Advisor**——只有这里覆盖全部轮次且拿得到 `toolContext` 的会话键；
- **先计数后执行**——失败也算一轮，堵住「失败 → 重试」这条绕过路径；
- **优雅收口用 `returnDirect(true)`**——它让循环在同一轮内停住，不会因为「再问一次模型」而把刚省下的预算又花出去；
- **会话窗口按 TTL 回收**——正常结束的会话不会再进入 `executeToolCalls`，生产用 Caffeine `expireAfterWrite` 或定时清理，否则会话表会随会话数无限增长。

跑 Demo 5 的现象：把 `maxRounds` 给一个小值（如 2）、问一个模型倾向连环调工具的问题，超限的那一次 `executeToolCalls` 不再委托 delegate——调用方收到的是一句收口文本，**字符串逐字来自 `gracefulStop` 的拼装**：`已停止继续调用工具：达到 2 轮上限。请基于已有信息回答；如信息不足，请提示用户缩小范围。` 循环停住、不再发起模型调用；若启用硬失败变体，调用方拿到的则是 `IllegalStateException: 达到 2 轮上限`。两种形态怎么选，回看上表的适用判据。

### 10.4 与相邻能力的边界（只锚不重讲）

| 相邻能力 | 正本 | 本文不重复的部分 |
|---|---|---|
| 工具异常回填（错误是输出） | §4.4 + [教程 00-Agent基础与核心/03-工具调用 §6] | 哪些异常回填、哪些进白名单硬抛 |
| HITL 审批、跨请求挂起与恢复 | §9.1/§9.3 + [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流] | 审批状态机、异步恢复、升级机制 |
| Token 计量、预算分摊与租户归因 | [教程 11-企业级架构主干/08-成本治理与Token计量] | 计量口径与成本归因模型 |
| 流式取消、错误语义、半截答案 | [教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.1/§3.2] | `onError`/`onCancel` 在链上的真实传播行为 |


## 11. 管线改造决策表与反模式

### 11.1 六个企业级样例的挂点索引

| 需求 | 挂点 | 章节 | 核心机制 |
|------|------|------|---------|
| 按租户裁剪工具池 | options 装配期 | §2.4 | 未授权工具不进 `ToolDefinition`，模型不可见 |
| 身份贯通到工具 | `toolContext` | §6.3 | 上下文不经模型，调用方可信 |
| HITL 审批 + 审计 | `ToolCallingManager` 装饰器 | §9.1 | 单一执行入口，拒绝回填不炸对话 |
| 超时与失败自愈 | 工具内回填 + processor 白名单 | §4.5 | 错误是输出；关键异常硬抛 |
| 动态上下线 | `ToolCallbackResolver` 兜底位 | §8.1 | 两级查找，resolver 挂注册表 |
| 大结果不撑爆窗口 | 自定义 `ToolCallResultConverter` | §7.3 | 落盘换引用 + 可行动 hint |

### 11.2 反模式清单

| 反模式 | 症状 | 正解 |
|--------|------|------|
| `.options(xxx.build())` | 编译错误（options 接受 Builder） | `.options(ToolCallingChatOptions.builder()...)` 传 Builder 本身 |
| 找 `internalToolExecutionEnabled` | API 不存在（2.0.0 已移除） | 循环在 `ToolCallingAdvisor`；接管点换 Manager 装饰器 |
| 手工循环漏传 options | 第二轮 `IllegalStateException: No ToolCallback found` | `new Prompt(result.conversationHistory(), options)` 每轮随行 |
| 身份走模型参数 | 提示注入可伪造租户 | 身份只走 `toolContext` |
| 所有异常都回填 | OOM/连接耗尽被模型「消化」，故障静默 | 非 RuntimeException 框架已硬抛；业务关键异常进 `rethrowExceptions` 白名单 |
| 工具返回大对象直出 | 一次调用烧掉上下文窗口，历史被挤掉 | Converter 落盘换引用（§7.3） |
| 无轮次上限裸跑 | 模型反复调工具死循环，账单飙升 | 装饰器轮次熔断（§9.1/§10）或手工循环计数（§4.1） |
| returnDirect 用在多工具轮 | AND 语义导致短路失效，行为难预测 | returnDirect 只给「单工具独轮」的事实型工具 |
| 几十个工具定义全量随请求发送 | 上下文膨胀、选择准确率下降、Token 成本线性上涨 | 渐进披露 Tool Search（§2.5，⚠ 2.0.1+）或按租户裁剪（§2.4） |
| 把可信数据放进增强参数（AugmentedToolCallbackProvider） | 模型可编造、可被注入诱导，身份被伪造 | 可信数据只走 `toolContext`（§6.1）；增强参数只承载模型自述类信息（§6.5） |


## 12. 企业级应用场景

> **本节做什么**：前文回答了"工具执行管线怎么接管与改造"（四层接力、审批装饰器、动态注册、边界守卫）；本节回答"真实企业里谁在用、卡在哪、靠本篇哪个技术点接住"。§12.1 是看图题（每个行业的现场长什么样），§12.2 是照抄题（三个场景各配一个自包含小工程）。读完你应该能对任何工具管线的治理需求，脱口说出三件事：**模型能看见什么、执行身份从哪来、危险动作谁把关**。

### 12.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 金融/支付·转账与退款 | 手机银行的"AI 助手帮你转账/退款项" | 模型被诱导或误解就真金白银出账——高危动作不能模型说了算 | §9.1 审批装饰器：拦截回填「待审批」不炸对话，批准后放行；§9.3 审批状态机 |
| 电商运营·大促活动 | 活动查询工具只在活动期可用，临时上下线 | 等一次发版重启才能上线下线——重启断会话、业务中断 | §8.1 动态注册/注销 + §8.2 两级查找：不重启、不重建客户端 |
| 多租户 SaaS | 同一套工具服务几百个租户，数据必须按租户隔离 | 租户身份不能让模型传参——可伪造、可遗忘 | §6.1–§6.3 toolContext 身份通道（不经模型）+ §2.4 按租户裁剪工具池 |
| 运维/AIOps 平台 | 工具调下游 CMDB/监控 API，偶发超时与故障 | 工具一抛异常就炸掉整个会话，故障排查会话变事故现场 | §4.4 错误回填（错误是输出）+ §4.5 工具内超时与降级回填 |
| 企业内部工具中台/API 网关 | 几十上百个内部工具供 Agent 使用 | 全量下发定义吃光上下文，模型选错工具率上升 | §2.4 按租户/场景裁剪 + §2.5 渐进披露（⚠ 2.0.1+ 形态） |
| 智能客服·订单查询 | 客服 Agent 挂订单查询工具，每笔调用要留痕 | 出了纠纷没有审计证据，说不清"模型当时调了什么、传了什么参" | §9.1 审计逐笔留痕 + §4.3 第 6 步 TOOL_CALL Observation |
| 数据/报表平台 | 报表、日志检索类工具动辄返回几万行 | 一次调用烧光上下文窗口，对话历史被挤掉 | §7.3 大结果落盘换引用 + §7.2 自定义 Converter 挂点 |
| 研发效能/长任务 Agent | Agent 连环调工具跑长任务，偶尔死循环 | 框架无轮次上限（§10.1 实证），账单随轮次二次增长 | §10 边界控制：轮次/墙钟双守卫 + 硬失败 vs 优雅收口 |
| 智能硬件/IoT 语音助手 | "现在几点""打开客厅灯"这类事实型工具结果 | 模型再润色一遍徒增延迟，还可能改错事实 | §7.4 returnDirect 单工具独轮直返 |
| 医疗/政务等合规行业（多语言部署） | 工具名与参数描述要按区域、语言动态定制 | 注解是编译期静态的，运行时改不动 | §5.1 FunctionToolCallback 编程式注册：名字/描述/Schema 运行时算 |
| 批处理/数据管道 | 编排作业直接调 ChatModel，不经 ChatClient | 1.x 记忆：以为模型会自动跑循环——工具根本不执行 | §4.1 手工循环三坑（options 随行/历史整体替换/自熔断） |
| 安全敏感行业（反提示注入） | 外部用户自由对话，攻击者诱导模型越权调工具 | 身份参数被伪造；幻觉出一个"看不见"的工具名 | §6.1 上下文不经模型不可伪造 + §2.4「不可见即不可调」+ §8.2 收窄 resolver 执行面 |

> 共同判据一眼看穿：上表能落地的行，全部出现「**工具的执行要被调用方控制**」——看见什么（裁剪/渐进披露）、身份是什么（toolContext）、能不能执行（审批/边界）。反例是纯聊天（无工具）链路：`ToolCallingAdvisor` 对无工具请求自动透明（§3.2 关键点 1），没有工具就没有治理问题，本节的全部机制都无需登场。

### 12.2 重点场景 × 基础 demo：照抄就能跑

三个最高频的落地形态——**租户身份贯通、高危操作审批门禁、工具动态上下线**（分别是 §6、§9、§8 三个机制的企业版）。每个场景配一个**基础 demo**：不是项目级代码，是"一个启动类 + 两三个小类 + 一条 curl"的最小实践件，自包含、照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test47`、启动类 `ApplicationTest47`、路由前缀 `/test47/**`、profile 名与配置文件名 `application-test47.yaml` 逐字一致；工程号本身可以换（本篇 = **test47**），自洽不能破。**端口 `server.port: 0` 由系统随机分配**（启动日志 `Netty started on port XXXXX` 取实际端口，curl 里用该数字；同一台机器可同时跑多个 demo 工程互不抢端口）。yaml **保留 OpenAI chat 自动配置**（三个场景都要真调模型），其余与本 demo 无关的自动配置全部排除。

demo 骨架目录树（骨架两件套先建好，三个场景各自往里加类）：

```text
src/main/java/test/test47/
├── ApplicationTest47.java                  # 启动类：挂 profile test47（骨架给出全文）
├── config/
│   ├── ApprovalGateToolCallingManager.java # 场景二主角：审批门禁装饰器（场景二给出全文）
│   └── DynamicToolRegistry.java            # 场景三主角：动态工具注册表（场景三给出全文）
└── controller/
    ├── TenantContextChatController.java    # 场景一：toolContext 租户身份（真实调模型）
    ├── HitlChatController.java             # 场景二：拦截/批准/放行全流程（真实调模型）
    └── DynamicToolChatController.java      # 场景三：热上下线 + 三问对比（混合验证）
src/main/resources/
└── application-test47.yaml                 # profile 配置（骨架给出全文）
```

**骨架两件套**——启动类全文：

```java
// test/test47/ApplicationTest47.java —— 启动类：profile 与配置文件名逐字自洽
package test.test47;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 07 篇·企业级场景基础 demo
 * 场景一 toolContext 租户身份 / 场景二 HITL 审批门禁 / 场景三 动态上下线工具
 */
@SpringBootApplication
public class ApplicationTest47 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest47.class);
        application.setAdditionalProfiles("test47");   // 挂上 application-test47.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test47.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉，否则全家桶依赖会让上下文因缺它们的配置而起不来；**chat 的自动配置不在清单里**——三个场景都要真调模型）：

```yaml
server:
  port: 0                               # 端口由系统随机分配：启动日志 `Netty started on port XXXXX` 取实际端口（curl 里用该数字）
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com  # DeepSeek 的 OpenAI 兼容端点（§2.1 同款：SDK 在其后拼接 chat/completions）
      api-key: ${MODEL_API_KEY}        # 密钥走环境变量，禁止硬编码
      chat:
        model: deepseek-chat              # 2.0.0 的键是 chat.model（§2.1 同款）
  autoconfigure:
    exclude:
      # ---- 数据与存储：demo 不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补：高危端点要有租户鉴权，见 §6.3 身份纪律）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 非 chat 能力：本 demo 只用对话模型（chat 的自动配置保留——三个场景都要真调模型）----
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

**场景一：多租户 SaaS 的工具身份——同一个问题、不同租户，工具读到不同身份**

- **业务现场**：SaaS 厂商的一套客服 Agent 服务几百个租户，订单统计工具必须按租户出数——串了租户就是事故级数据泄露。
- **痛点**：租户身份若走模型参数（`@ToolParam` 传 tenantId），模型可被提示注入诱导传别人的租户号；若靠 ThreadLocal，工具执行发生在 `executeToolCalls` 的同步栈里，流式路径下切线程即丢（§6.4）。
- **落点**：§6.1–§6.3——身份在组装请求的时机塞进 `toolContext`，工具执行时框架注入 `ToolContext` 参数；全程不进 Prompt，模型看不见也改不了。
- **设计要点**：问题固定写在代码里（URL 参数只有租户号，纯 ASCII 无需编码）；工具按身份返回固定演示数据，两次调用租户号不同——**控制台的工具行逐字确定，是本 demo 的判据**。`ChatClient.Builder` 是自动装配的（§2.1），默认工具循环已就位（§3.1）——controller 只 `build()` 不用配循环。

controller 全文（新文件，照抄即用）：

```java
// test/test47/controller/TenantContextChatController.java —— 场景一：toolContext 租户身份传递
package test.test47.controller;

import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ToolContext;
// Spring AI 2.0.0
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景一：同一个问题、不同租户，工具读到不同身份（对照本篇 §6.1–§6.3）
 * 身份走 toolContext：请求级塞入 → 工具执行时框架注入 ToolContext 参数——
 * 全程不进 Prompt，模型看不到也改不了（§6.1 三个性质）。
 */
@RestController
@RequestMapping("/test47/context")
public class TenantContextChatController {

    private final ChatClient chatClient;

    public TenantContextChatController(ChatClient.Builder builder) {
        this.chatClient = builder.build();   // 自动装配的 Builder：默认工具循环已就位（§3.1）
    }

    @GetMapping("/chat")
    public String chat(String tenantId) {
        return chatClient.prompt()
                .user("帮我看看本月的订单情况：一共几笔、总金额多少？")
                .tools(new TenantOrderTools())                     // 每请求注册工具池
                .toolContext(Map.of("tenantId", tenantId))         // 身份塞 toolContext，不走模型参数
                .call()
                .content();
    }

    /** 工具侧：ToolContext 作为方法参数由框架注入——模型生成的参数里没有它（§6.2 最小闭环） */
    static class TenantOrderTools {

        /** 两个租户的演示数据（真实实现按可信身份查库；demo 固定值保输出确定） */
        private static final Map<String, String> ORDER_STATS = Map.of(
                "t-1001", "本月订单 12 笔，总金额 3456.00 元",
                "t-2002", "本月订单 5 笔，总金额 990.00 元");

        @Tool(description = "查询当前租户本月的订单统计：订单数与总金额")
        public String tenantOrderSummary(ToolContext ctx) {
            // 可信身份只从 toolContext 读——模型参数可伪造，上下文不可（§6.3 团队规范纪律）
            String tenant = String.valueOf(ctx.getContext().get("tenantId"));
            String stats = ORDER_STATS.getOrDefault(tenant, "本月暂无订单");
            System.out.println("[工具] 租户=" + tenant + " 执行订单查询，结果=" + stats);
            return "租户 " + tenant + " " + stats;
        }
    }
}
```

✅ **跑一下**（先起 `ApplicationTest47`，控制台见 `Netty started on port XXXXX` 即成功），同一个问题连打两个租户：

```bash
curl -s "http://localhost:XXXXX/test47/context/chat?tenantId=t-1001"
curl -s "http://localhost:XXXXX/test47/context/chat?tenantId=t-2002"
```

预期响应（结构形态——模型自然语言内容每次生成不同，**以实际返回为准，但必须各带本租户的数字**）：

```text
①（t-1001）：本月订单情况如下：订单笔数 12 笔，总金额 3,456.00 元……
②（t-2002）：本月订单情况如下：订单笔数 5 笔，总金额 990.00 元……
```

同一时刻控制台出现**确定性轨迹**（逐字对照；两次调用的租户与数字不同 = 身份贯通生效）：

```text
[工具] 租户=t-1001 执行订单查询，结果=本月订单 12 笔，总金额 3456.00 元
[工具] 租户=t-2002 执行订单查询，结果=本月订单 5 笔，总金额 990.00 元
```

一行失败排查：**工具行打出 `租户=null`**——说明 `.toolContext(...)` 没写或写在了 options 之外（三条设置位置见 §6.2，冲突时运行时值覆盖默认值）；**模型回答里数字对不上**——先看控制台工具行的租户号，工具返回什么模型转述什么，错的源头在身份不在模型。

**场景二：金融/支付的审批门禁——高危工具「待审批」不是异常，是一句回填**

- **业务现场**：手机银行的 AI 助手挂着退款工具，用户说"帮我退款"——监管与风控要求：资金类操作必须人工审批后才真实执行。
- **痛点**：审批拦截若用异常实现，整轮对话直接炸掉；若在 Advisor 层拦，要么拿不到单工具的参数粒度、要么得重写整个循环（§9.2 三条理由）。
- **落点**：§9.1——装饰 `ToolCallingManager`（单一执行入口）：未批准 → 手工构造「拒绝回填」的历史（§4.3 第 7 步语义），模型向用户转述"待审批"；批准 → 原样放行。**低危只读工具无需审批直接放行**，对照出名单的粒度价值。装饰器里三处与门禁无关的纪律：定义解析**原样透传**（模型可见面不在这一层管，§2.4 的裁剪在装配期）；每个 tool_call **按 id 配对**回一条响应（协议要求）；回填历史里**本轮 assistant（含 tool_calls）必须先于工具结果**进历史——顺序错一轮模型看不到自己调过什么。
- **设计要点**：工具 description 只写能力、**不写「高危」之类风险评语**——风险分级是治理层（门禁名单）的事，写进描述反而诱导模型"先跟用户确认"而不发起调用（实测踩过的坑）；审批记录行只打工具名与租户，**参数 JSON 不进确定性输出**（它由模型生成、每次不同）。

门禁装饰器全文（新文件，照抄即用——§9.1 `GovernedToolCallingManager` 的最小版）：

```java
// test/test47/config/ApprovalGateToolCallingManager.java —— 场景二主角：审批门禁装饰器
package test.test47.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
// Spring AI 2.0.0
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * Spring AI 2.0.0 — 审批门禁装饰器（本篇 §9.1 GovernedToolCallingManager 的最小版）
 * implements ToolCallingManager + 内部委托 delegate：每次工具执行必经这里，覆盖 100% 执行（§9.2 落点理由）。
 * 高危工具命中名单且未批准 → 不真实执行，把「待审批」回填成工具结果（模型据此向用户转述，对话不炸）；
 * 已批准或非高危 → 原样放行。全程控制台打印审批记录（demo 的确定性验证出口）。
 */
public class ApprovalGateToolCallingManager implements ToolCallingManager {

    private final ToolCallingManager delegate;
    /** 高危名单：命中即需要审批（demo 只列退款工具；生产由治理配置下发） */
    private final Set<String> approvalRequired;
    /** 审批缓存：工具名:租户 → 已批准（demo 内存版；生产由审批工作流异步回写，§9.3 状态机） */
    private final Set<String> approved = ConcurrentHashMap.newKeySet();

    public ApprovalGateToolCallingManager(ToolCallingManager delegate, Set<String> approvalRequired) {
        this.delegate = delegate;
        this.approvalRequired = Set.copyOf(approvalRequired);
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        // 定义解析与门禁无关，原样透传——模型可见面不在这一层管（§2.4 的裁剪在装配期）
        return delegate.resolveToolDefinitions(chatOptions);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        // 定位工具调用代（§4.3 第 1 步的同款写法）
        AssistantMessage assistant = chatResponse.getResults().stream()
                .filter(g -> !g.getOutput().getToolCalls().isEmpty())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No tool call requested by the chat model"))
                .getOutput();

        String tenant = tenantOf(prompt);

        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            // 审批记录：只打工具名与租户（参数 JSON 由模型生成、每次不同，不进确定性输出）
            System.out.println("[审批] 请求 工具=" + call.name() + " 租户=" + tenant);
            if (!approvalRequired.contains(call.name())) {
                System.out.println("[审批] 放行 工具=" + call.name() + "（非高危工具，无需审批）");
                continue;
            }
            if (approved.contains(call.name() + ":" + tenant)) {
                System.out.println("[审批] 放行 工具=" + call.name() + "（已批准）");
                continue;
            }
            // 未批准：不抛异常——「待审批」回填成工具结果（§4.4 错误是输出、§9.1 拒绝回填）
            System.out.println("[审批] 拦截 工具=" + call.name() + " 租户=" + tenant + " → 待审批，未真实执行");
            return rejectWithMessage(prompt, chatResponse, call,
                    "工具 " + call.name() + " 属高危资金操作，当前处于待审批状态，尚未执行。"
                            + "请告知用户：请求已进入审批流程，管理员批准后重新发起即可完成退款。");
        }

        // 全部放行：委托默认实现——两级查找、Observation、异常回填全部继承（§4.3 七步原样发生）
        return delegate.executeToolCalls(prompt, chatResponse);
    }

    /** 审批中心回调：回写批准结果（生产是异步工作流，demo 用同步内存位） */
    public void approve(String toolName, String tenantId) {
        approved.add(toolName + ":" + tenantId);
        System.out.println("[审批] 已批准 工具=" + toolName + " 租户=" + tenantId);
    }

    /** 构造「拒绝回填」：手工拼 ToolResponseMessage 并重建历史（语义与 §4.3 第 7 步一致） */
    private ToolExecutionResult rejectWithMessage(Prompt prompt, ChatResponse chatResponse,
                                                  AssistantMessage.ToolCall call, String message) {
        AssistantMessage assistant = chatResponse.getResult().getOutput();
        // 每个 tool_call id 都要回一条（协议按 id 配对）；demo 单工具调用，回一条即可
        ToolResponseMessage rejection = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), message)))
                .build();
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistant);      // 本轮 assistant（含 tool_calls）必须进历史
        history.add(rejection);      // 工具结果（这里是拒绝说明）随后
        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(false) // 不短路：历史交回循环，模型下一轮向用户转述审批状态
                .build();
    }

    /** 租户身份只从 toolContext 取（§6.1：上下文不经模型、不可伪造） */
    private String tenantOf(Prompt prompt) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions opts
                && opts.getToolContext().get("tenantId") != null) {
            return String.valueOf(opts.getToolContext().get("tenantId"));
        }
        return "unknown";
    }
}
```

controller 全文（新文件，照抄即用；门禁客户端在构造器里装配——**为什么不声明成 Bean**：任何 `ToolCallingManager` 类型的 Bean 都会让自动装配的默认 Manager 让位（`@ConditionalOnMissingBean`，§8.2 的同款替换语义），自动装配的 `ChatClient.Builder` 也会跟着改用你的门禁；demo 的门禁只服务本场景，在 Controller 内装配不给容器全局状态带来意外）：

```java
// test/test47/controller/HitlChatController.java —— 场景二：HITL 审批门禁
package test.test47.controller;

import java.util.Map;
import java.util.Set;

import io.micrometer.observation.ObservationRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.model.ChatModel;
// Spring AI 2.0.0
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test47.config.ApprovalGateToolCallingManager;

/**
 * 场景二：高危工具过审批门禁（对照本篇 §9.1/§9.2）
 * 门禁客户端在本类构造器里装配（不声明成 Bean——原因见本文件上方说明）：
 * 门禁包住默认 Manager，高危工具未批准被拦截回填「待审批」，批准后同一句话直接执行；
 * 低危只读工具无需审批直接放行。
 */
@RestController
@RequestMapping("/test47/hitl")
public class HitlChatController {

    private final ChatClient governedClient;
    private final ApprovalGateToolCallingManager gate;

    public HitlChatController(ChatModel chatModel) {
        // 门禁包住默认 Manager（§9.1 形态）：高危名单只列资金类工具，其余语义全部继承
        this.gate = new ApprovalGateToolCallingManager(ToolCallingManager.builder().build(), Set.of("refund-order"));
        // 五参 builder：第 5 参替换默认循环组件（§3.3 的替换入口）
        this.governedClient = ChatClient.builder(chatModel, ObservationRegistry.NOOP, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(gate))
                .build();
    }

    /** 低危只读工具：直接放行（对照「放行（非高危工具，无需审批）」行） */
    @GetMapping("/ask-safe")
    public String askSafe(String tenantId) {
        return governedClient.prompt()
                .user("帮我查一下订单 A123 现在到哪了")
                .tools(new OrderStatusTools())               // 本题只需要查询工具
                .toolContext(Map.of("tenantId", tenantId))
                .call()
                .content();
    }

    /** 高危资金工具：未批准 → 拦截回填「待审批」；批准后同一句话 → 放行执行 */
    @GetMapping("/ask")
    public String ask(String tenantId) {
        return governedClient.prompt()
                .user("帮我退掉订单 A123 的 199 元款项")
                .tools(new RefundTools())                    // 本题只需要退款工具
                .toolContext(Map.of("tenantId", tenantId))
                .call()
                .content();
    }

    /** 审批中心回调：回写批准结果（生产是异步工作流；demo 同步回写后同一句话即可重发） */
    @GetMapping("/approve")
    public String approve(String tenantId) {
        gate.approve("refund-order", tenantId);
        return "refund-order@" + tenantId + " 已批准，可重新发起退款";
    }

    /** 退款工具（场景二的主角）：描述只说能力不带风险评语——风险分级是治理层的事， */
    /** 写进描述反而诱导模型「先跟用户确认」而不发起调用（实测踩过的坑） */
    static class RefundTools {

        @Tool(name = "refund-order", description = "对指定订单发起退款，需要订单号与退款金额")
        public String refundOrder(@ToolParam(description = "订单号") String orderId,
                                  @ToolParam(description = "退款金额，单位元") double amount) {
            System.out.println("[工具] refund-order 已执行：订单 " + orderId + " 退款 " + amount + " 元已受理");
            return "订单 " + orderId + " 的退款 " + amount + " 元已受理，预计 1-3 个工作日原路退回";
        }
    }

    /** 订单查询工具（低危对照）：只读操作，不在高危名单里 */
    static class OrderStatusTools {

        @Tool(name = "query-order-status", description = "查询订单的当前状态")
        public String queryOrderStatus(@ToolParam(description = "订单号，例如 A123") String orderId) {
            System.out.println("[工具] query-order-status 已执行：订单 " + orderId + " 状态=已发货");
            return "订单 " + orderId + " 当前状态：已发货，等待签收";
        }
    }
}
```

✅ **跑一下**，四步走完一个完整的审批闭环（同一句话问两次，中间只多一个 `approve` 动作）。**重跑本 demo 前先重启应用**——审批缓存是内存态，批准过的组合重跑 ② 会直接放行：

```bash
curl -s "http://localhost:XXXXX/test47/hitl/ask-safe?tenantId=t-1001"   # ① 低危查询
curl -s "http://localhost:XXXXX/test47/hitl/ask?tenantId=t-1001"        # ② 高危退款（未批准）
curl -s "http://localhost:XXXXX/test47/hitl/approve?tenantId=t-1001"    # ③ 审批中心放行
curl -s "http://localhost:XXXXX/test47/hitl/ask?tenantId=t-1001"        # ④ 同一句话重发
```

预期响应（结构形态——**以实际返回为准**）：① 直接给出订单状态（已发货，等待签收）；② 明确转述**「待审批/尚未执行/已进入审批流程」**字样，绝口不提"已退款"；③ 一行确认；④ 转述**「已受理，预计 1-3 个工作日原路退回」**——两问之间唯一的变化是 `approve`，这就是「拒绝回填」与「放行」的分界。

同一时刻控制台出现**确定性轨迹**（九行逐字对照，顺序即四步）：

```text
[审批] 请求 工具=query-order-status 租户=t-1001
[审批] 放行 工具=query-order-status（非高危工具，无需审批）
[工具] query-order-status 已执行：订单 A123 状态=已发货
[审批] 请求 工具=refund-order 租户=t-1001
[审批] 拦截 工具=refund-order 租户=t-1001 → 待审批，未真实执行
[审批] 已批准 工具=refund-order 租户=t-1001
[审批] 请求 工具=refund-order 租户=t-1001
[审批] 放行 工具=refund-order（已批准）
[工具] refund-order 已执行：订单 A123 退款 199.0 元已受理
```

读这份轨迹的三个判据：**②只有「拦截」没有工具执行行**——高危工具在未批准时根本没跑，"待审批"是回填给模型的文本不是工具输出；**④同一句话从拦截变放行**——变的只是门禁里的审批缓存；**低危工具全程无审批动作**——名单粒度 = 治理粒度。若②的响应里模型反问"是否确认退款"而没调工具——那是模型自己的谨慎（概率行为），再发一次即可；判定只看 `refund-order` 是否出现「拦截」或「放行（已批准）」行。

**场景三：电商运营的活动工具——不重启、不重建客户端，上线 → 被调用 → 下线**

- **业务现场**：大促运营临时上线一个"促销活动查询"工具，活动结束立刻下线；一天上下线几十次的节奏，等不起发版重启。
- **痛点**：`@Tool` 注解是编译期静态的——类路径定了工具就在，删了工具就得重新打包部署；重启还会断掉在途会话。
- **落点**：§8.1——`DynamicToolRegistry implements ToolCallbackResolver` 挂进 `DefaultToolCallingManager` 的兜底查找位，配「每次请求按注册表当前内容装配工具池」（§2.4 同型动作），工具的可见面与执行面都是运行时变量。
- **设计要点**：**混合验证**——日志里【动态工具】/【工具】起的消息段与 ②④ 响应体是确定性判据（时间戳/PID/线程/logger 名随环境）；模型的调用行为是概率行为（③若没调工具，问题里加「用工具查」再试）。主角工具用 `FunctionToolCallback` 编程式注册（§5.1 最小 Supplier 形态——Supplier 重载源码已自动 `.inputType(Void.class)`，静态注解根本表达不了"运行时才存在"）；`options(...)` 传 **Builder 不 build**（§2.3）；下线是"先从可见池消失，在途对话结束后才真正注销"（§8.1 红线）。装配走自动装配的 `ChatClient.Builder` + `defaultAdvisors` 挂自定义 `ToolCallingAdvisor`（内包挂了注册表的 `DefaultToolCallingManager`）——显式 ToolAdvisor 一到场，默认循环组件自动注册让位（场景二同款实测）；客户端组件（注册表、Manager）一律 `config/` 包，Manager 不声明成 Bean（理由见场景二上方说明）。

注册表全文（新文件，照抄即用）：

```java
// test/test47/config/DynamicToolRegistry.java —— 场景三主角：动态工具注册表
package test.test47.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

// Spring AI 2.0.0
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.stereotype.Component;

/**
 * Spring AI 2.0.0 — 动态工具注册表（本篇 §8.1 形态）
 * implements ToolCallbackResolver：挂进 DefaultToolCallingManager 的兜底查找位后，
 * 执行期按名能找到注册表里的工具——「不重启上下线一个工具」的执行面秘密在这一层。
 * 注意分工：可见面不在 resolver——模型能看见工具，靠的是每次请求照这里的内容
 * 装配工具池（§2.4 同型动作）；池里没有的名字才轮到 resolver 兜底（§8.2）。
 */
@Slf4j
@Component
public class DynamicToolRegistry implements ToolCallbackResolver {

    /** 工具名 → 回调实例（并发安全：注册/注销与请求线程并发发生） */
    private final Map<String, ToolCallback> dynamicTools = new ConcurrentHashMap<>();

    /** 上线一个工具（生产环境前置鉴权与审计；demo 直接打印清单变化） */
    public void register(ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        dynamicTools.put(name, callback);
        log.info("【动态工具】上线 {}，当前清单 = {}", name, listNames());
    }

    /** 下线：先从可见池消失（模型不再选它），在途对话结束后才真正注销（§8.1 红线） */
    public void unregister(String toolName) {
        dynamicTools.remove(toolName);
        log.info("【动态工具】下线 {}，当前清单 = {}", toolName, listNames());
    }

    @Override
    public ToolCallback resolve(String toolName) {
        return dynamicTools.get(toolName);   // 执行期兜底查找：options 里没有时第二级到这里
    }

    /** 当前清单（模型可见面）：每次请求照这个装配工具池 */
    public List<String> listNames() {
        return List.copyOf(dynamicTools.keySet());
    }

    /** 当前全部回调：ask 每次按这个装配工具池——池里没有的定义模型根本收不到 */
    public List<ToolCallback> listCallbacks() {
        return List.copyOf(dynamicTools.values());
    }
}
```

controller 全文（新文件，照抄即用；客户端用自动装配的 `ChatClient.Builder`——`defaultAdvisors` 挂自定义 `ToolCallingAdvisor`，内包挂了注册表的 `DefaultToolCallingManager`；Manager 不声明成 Bean 的理由见场景二上方说明，同一个 `@ConditionalOnMissingBean` 语义）：



```java
// test/test47/controller/DynamicToolChatController.java —— 场景三：动态上下线工具
package test.test47.controller;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
// Spring AI 2.0.0
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test47.config.DynamicToolRegistry;

/**
 * 场景三：不重启上下线一个工具（对照本篇 §8.1 Demo 3）
 * ask 每次照注册表当前内容装配工具池（模型可见面来自池，不来自 resolver），
 * 三次问同一句话，现象对比就是动态注册的全部知识。
 */
@Slf4j
@RestController
@RequestMapping("/test47/dynamic")
public class DynamicToolChatController {

    private final ChatClient dynamicClient;
    private final DynamicToolRegistry registry;

    public DynamicToolChatController(ChatClient.Builder builder, DynamicToolRegistry registry) {
        this.registry = registry;
        // 挂注册表的 Manager 内联构造（不声明成 Bean——理由同场景二）；显式给了 ToolAdvisor，默认自动注册让位（场景二同款实测）
        this.dynamicClient = builder
                .defaultAdvisors(ToolCallingAdvisor.builder().toolCallingManager(
                        DefaultToolCallingManager.builder().toolCallbackResolver(registry).build()).build())
                .build();
    }

    /** 上线活动工具（管理端动作；生产前置鉴权与审计） */
    @GetMapping("/register")
    public String register() {
        registry.register(activitySalesTool());
        return "已上线，当前清单 = " + registry.listNames();
    }

    /** 下线活动工具 */
    @GetMapping("/unregister")
    public String unregister() {
        registry.unregister("activity-sales");
        return "已下线，当前清单 = " + registry.listNames();
    }

    /** 问同一句话：清单为空时模型看不到工具；清单有货时模型可调用 */
    @GetMapping("/ask")
    public String ask() {
        return dynamicClient.prompt()
                .user("现在平台有什么促销活动？")
                .options(ToolCallingChatOptions.builder().toolCallbacks(registry.listCallbacks()))   // 传 Builder 不 build（§2.3）
                .call()
                .content();
    }

    /** 场景三主角工具：FunctionToolCallback 编程式注册（§5.1 最小 Supplier 形态 + 执行日志） */
    static ToolCallback activitySalesTool() {
        return FunctionToolCallback
                .builder("activity-sales", () -> {
                    String brief = "双 11 预售专场：跨店每满 300 减 50，前 2 小时支付再享 9 折";
                    log.info("【工具】activity-sales 已执行：{}", brief);
                    return brief;
                })
                .description("查询当前进行中的平台促销活动信息")
                .build();   // Supplier 重载源码已自动 .inputType(Void.class)（§5.1）
    }
}
```

✅ **跑一下**，五步走完一个完整的工具生命周期（①③⑤问的是同一句话）：

```bash
curl -s "http://localhost:XXXXX/test47/dynamic/ask"           # ① 未上线：模型拿不到活动信息
curl -s "http://localhost:XXXXX/test47/dynamic/register"      # ② 管理端上线
curl -s "http://localhost:XXXXX/test47/dynamic/ask"           # ③ 已上线：工具被调用
curl -s "http://localhost:XXXXX/test47/dynamic/unregister"    # ④ 管理端下线
curl -s "http://localhost:XXXXX/test47/dynamic/ask"           # ⑤ 已下线：回到 ① 的形态
```

预期响应（结构形态——**以实际返回为准**）：①⑤ 模型明确表示**拿不到/没有实时活动信息**（工具池是空列表，模型连工具定义都收不到）；③ 回答里必须出现工具返回的事实——**「双 11 预售专场」「满 300 减 50」「9 折」**；②④ 响应体逐字确定：

```text
②：已上线，当前清单 = [activity-sales]
④：已下线，当前清单 = []
```

同一时刻日志出现**确定性轨迹**（逐字对照 **【…】 起的消息段**；时间戳/PID/线程/logger 名随环境。①⑤的工具池为空、无工具执行行）：

```text
2026-11-24T22:45:31.814+08:00  INFO 6575 --- [ctor-http-nio-3] t.t.c.DynamicToolRegistry       : 【动态工具】上线 activity-sales，当前清单 = [activity-sales]
2026-11-24T22:45:32.554+08:00  INFO 6575 --- [ctor-http-nio-4] t.t.c.DynamicToolChatController : 【工具】activity-sales 已执行：双 11 预售专场：跨店每满 300 减 50，前 2 小时支付再享 9 折
2026-11-24T22:45:33.553+08:00  INFO 6575 --- [ctor-http-nio-5] t.t.c.DynamicToolRegistry       : 【动态工具】下线 activity-sales，当前清单 = []
```

一行失败排查：**③模型说没有活动信息但清单里有货**——模型这次没决定调工具（概率行为，§2.1 失败排查同款），问题里加「用工具查」再试；**③报 `IllegalStateException: No ToolCallback found`**——说明请求只带了定义没带回调，检查 `ask()` 是不是漏了 `registry.listCallbacks()`（可见面与执行面各查一次，§8.2）。

❓ **一问自查**：

1. 场景一里模型想伪造别的租户，能得逞吗？身份从哪来、为什么不走模型参数？（§6.1——身份在 toolContext，不进 Prompt，模型看不见也改不了；走参数 = 模型可写 = 可被注入诱导。）
2. 场景二里退款被拦，为什么用回填一句话而不是抛异常？（§9.2——拒绝回填让模型向用户转述审批要求、对话自然继续；抛异常炸掉整轮对话；这正是 HITL 落点选 Manager 装饰器的理由。）
3. 场景三下线后模型为什么"如实说做不到"？模型可见面与执行面分别在谁手里？（§8.1/§8.2——可见面 = 每请求按注册表装配的池，执行面 = 两级查找；清单空 = 定义都不发，模型连调用的机会都没有。）


## 13. 适用场景与不适用场景

### 适用场景

- 需要 **HITL 审批、工具审计、租户级工具治理** 的企业级 Agent——装饰 `ToolCallingManager` 是 2.0.0 的官方落点
- 工具集需要**运行时动态决定**：多租户订阅差异、灰度放量、插件化上下线
- 工具执行需要**调用方可信上下文**（身份、会话、追踪 ID），且不允许模型伪造
- 直接使用 `ChatModel` 的批处理/编排场景——必须自组循环（§4.1）或改走 ChatClient
- 工具返回**大体积结果**需要落盘引用、或有敏感字段需要脱敏裁剪
- 需要**精确控制工具 Schema**（多态参数、条件字段、多语言描述）的编程式注册

### 不适用场景

- 常规 CRUD 型业务工具——`@Tool` 注解 + 自动装配足够，引入编程式注册是过度设计
- 纯聊天（无工具）链路——`ToolCallingAdvisor` 自动透明跳过，无需任何感知
- 需要模型深度加工的**对话型**结果——`returnDirect` 会跳过润色，反而降低体验
- 高频低延迟的轻量查询——装饰器层的审批缓存若走远程调用，延迟代价大于收益（应审批前置到工作台而非在线拦截）
- 流式场景下的工具结果**增量**输出——本文的循环语义以 `call()` 为准，流式下工具结果在轮末整体回填（流式管线见 [教程 05-SpringAI核心机制/08-SSE流式通信]）
- 依赖「模型必然每次都调工具」的强一致流程——模型自主决策是概率行为（Demo 1 的失败排查已见过「没调工具」的分支），关键路径要有工具外的兜底


## 14. 本章总结

| 概念 | 一句话 |
|------|--------|
| **2.0 执行栈** | 装配层（ChatClient→options）→ 循环层（ToolCallingAdvisor）→ 执行层（ToolCallingManager）→ 运输层（ChatModel 单程） |
| **循环去哪了** | ChatModel 不再跑循环；`internalToolExecutionEnabled` 已不存在；`ToolCallingAdvisor` 的 do-while 拥有循环 |
| **装配殊途同归** | `.tools()` / `.options(Builder)` 最终全部汇入 `ToolCallingChatOptions`（旧 `.toolCallbacks()` 便捷方法已废弃并入 `.tools()`）；`.options()` 接受 **Builder**，经 `combineWith` 合并，不要 `.build()` 再传 |
| **executeToolCalls 七步** | 定位代 → 建 ToolContext → 遍历 → 两级查找（options→resolver）→ returnDirect AND → 执行+异常回填 → 重建历史 |
| **错误是输出** | 默认回填错误消息给模型（自愈）；非 RuntimeException 与白名单异常硬抛 |
| **手工循环** | ChatModel 直用时自组循环：`hasToolCalls` → `executeToolCalls` → 历史替换 + options 随行 → 再 call |
| **toolContext** | 调用方身份的正规通道：不经模型、不可伪造；`ToolContext` 参数 = 声明「必须有上下文」，缺失即显式失败 |
| **返回值工程** | Converter 三分支（Done/图片/JSON）；大结果落盘换引用 + 可行动 hint |
| **returnDirect** | 单工具独轮短路直返；多工具 AND 语义，一个不短路则全不短路 |
| **动态工具** | `ToolCallbackResolver` 挂 DefaultToolCallingManager 兜底位；先摘流量再注销 |
| **HITL 落点** | 装饰 `ToolCallingManager`（单一执行入口），不是 Advisor；拒绝回填而非抛异常 |
| **轮次熔断** | 框架无内建上限——装饰器或手工循环必须自带熔断 |
| **边界控制** | 轮次/墙钟/Token 挂 `ToolCallingManager` 装饰器；结果截断挂 `ToolCallResultConverter`；递归深度挂工具层（§10.2） |
| **收口语义** | 硬失败（异常 → SSE error）用于安全/预算闸门；优雅收口（合成 `ToolResponseMessage` + `returnDirect(true)`）用于面向用户的对话（§10.3） |
| **历史成本** | `conversationHistoryEnabled=true`（默认）每轮全量重发 → N 轮 prompt token 二次增长；用 `false` + 记忆 Advisor、结果截断、轮次/预算双封顶对冲（§10.1） |

### 合上书自测

不看正文，试着回答（前两问直接出自规格表）：

1. `@Tool` 有哪 4 个属性？`@ToolParam` 只有哪 2 个属性、各自默认值是什么？为什么自定义工具名不能带点号？
2. `ToolCallingManager.builder()` 返回的是哪个类型？它的 Builder 有哪三个配置位、各自默认行为是什么？
3. `executeToolCalls(Prompt, ChatResponse)` 在什么条件下抛 `IllegalStateException`（共两种触发场景）？工具执行抛出的 `RuntimeException` 默认去了哪里？
4. 工具方法声明了 `ToolContext` 参数但调用方没传任何 toolContext，运行时会发生什么？这算设计缺陷还是安全特性，为什么？
5. 本轮模型并行调用了 3 个工具，其中 1 个是 `returnDirect=true`，其余为 `false`——最终结果会短路直返吗？依据是哪条语义？
6. 框架有最大轮次或超时配置吗？请给出至少三条实证证据。`conversationHistoryEnabled=true` 时 N 轮循环的 prompt token 为什么呈二次增长？三种对冲手段各是什么？
7. 优雅收口用 `returnDirect(true)` 为什么能停住循环？`buildGenerations` 对 `conversationHistory` 的最后一条消息有什么要求？硬失败与优雅收口分别适合什么场景？
8. 自定义 `ToolCallingAdvisor` 子类想给**每一轮**工具调用记审计，覆写哪个钩子？把两个 `ToolAdvisor` 挂上同一条链会怎样？链上已有自定义 ToolAdvisor 时，默认的还会自动注册吗？（§3.6——`doAfterCall` 每轮；抛 `IllegalStateException: At most one ToolAdvisor...`；不会，自动注册让位）

**下一篇**：[12-模块化RAG与RetrievalAugmentationAdvisor](12-模块化RAG与RetrievalAugmentationAdvisor.md) — 检索增强的模块化装配与 Advisor 化落地。


> **遇到阻塞？→ [教程 00-Agent基础与核心/03-工具调用]**：`@Tool`/`@ToolParam` 声明式用法与 `ChatClient.tools()` 便捷路径的完整基础。
> **遇到阻塞？→ [教程 05-SpringAI核心机制/02-Advisor链与拦截器]**：理解 `ToolCallingAdvisor` 在链中的位置、order 语义与短路模型。
> **想深入？→ [教程 23-SpringAI2-API基准/02-Tool与Observation真实API]**：本文全部 API 的 javap 实证对照表与常见虚构 API 排雷。
> **想深入？→ [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]**：异步审批工作流、会话挂起与恢复的完整企业设计；工具执行观测配置见 [教程 11-企业级架构主干/04-工具执行可观测与审计]。

### 本篇补全与待裁说明

本篇按「样例先行律 + demo 代码零省略」整改：新增 Demo 1 起步包（§2.1：pom/启动类/工具/Runner/application.yml 全文）与 `ToolCallDemoRunner`、`BarePipelineDemo`、`DynamicToolDemoRunner`、`ApprovalDemoRunner`（含 `LoggingAuditSink`）四个 Runner（全部 API 经本地 jar javap 实证：Spring Boot 4.1.0 + Spring AI 2.0.0 + WebFlux + Java 21；`ChatClient.builder` 五参重载与 `tools(Object...)`/`DefaultToolExecutionExceptionProcessor` 包路径等签名逐一核验）；§1 顶部新增五 demo 旅程表。各既有示例代码块补齐支撑类型最小形态与缺行（原代码行逐字保留）：§3.3 关键装配片段补全为 `@Bean` 方法（五参 builder 实证签名 `builder(ChatModel, ObservationRegistry, ChatClientObservationConvention, AdvisorObservationConvention, ToolCallingAdvisor.Builder<?>)`）、§5.1 最小 Supplier 工具补全类壳、§6.2 最小闭环补全类壳、§8.1 装配片段补全为 `@Configuration` + `@Bean`（`DefaultToolExecutionExceptionProcessor` 实证包路径 `org.springframework.ai.tool.execution`）、§10.3 守卫类 import 清单并入代码块。**节内重排三处（节号引用已全量同步）**：§4 置换——手工循环（原 §4.3）提前为 §4.1 作 Demo 2，`resolveToolDefinitions`（原 §4.1）与七步精读（原 §4.2）顺移为 §4.2/§4.3，§4.4/§4.5 不动；§8 置换——动态注册样例（原 §8.2）提前为 §8.1 作 Demo 3，两级查找（原 §8.1）顺移为 §8.2；§9 置换——审批审计样例（原 §9.2）提前为 §9.1 作 Demo 4，「为什么装饰 Manager」（原 §9.1）顺移为 §9.2，§9.3 不动。**§6.3（`@Tool`/`@ToolParam` 属性级规格表真源）整节零改动**；各节大节编号 §1-§13 全部保持。预期现象口径：模型生成的回答/参数 JSON 标注「形如」，确定性现象（工具执行日志行、审计事件序列、守卫收口字符串）均逐字对应正文代码。

**2026-11-08 官方 2.0 新能力补强（三节，零重排）**：§2.5 Tool Search 渐进披露——⚠ 2.0.1+ 形态（BOM 2.0.0 已收录 spring-ai-tool-search-* 五构件但本地 jar 未下载未实证、`spring-ai-client-chat-2.0.0.jar` 检索零命中；机制与配置键取自官方 2.0.1 文档 tool-search-tool.adoc，只讲机制不写 2.0.0 签名）；§3.6 递归 Advisor 语义与四对钩子——`copy(this)` 子链、Single-ToolAdvisor 不变量（`IllegalStateException` 消息逐字取自 2.0.0 DefaultChatClient sources）、`doInitializeLoop/doBeforeCall/doAfterCall/doFinalizeLoop`（±Stream）签名全部 javap 实证，子类样例 = 官方文档形态（自引用泛型 Builder + protected getter）；§6.5 `AugmentedToolCallbackProvider`/`AugmentedArgumentEvent` 全签名 javap 实证（2.0.0 真实存在）。§11.2 反模式表增两行、自测增第 8 问。

**2026-11-10 企业级应用场景节（§12 新增；原 §12/§13 顺移为 §13/§14，行内「§12」引用随顺移改「§13」，外部引用面经全库检索零 §12/§13 引用、不受扰动）**：新增 12 行行业速查表 + 三个场景 demo（test47 自包含工程：场景一 toolContext 租户身份 / 场景二 HITL 审批门禁 / 场景三 动态上下线工具；全部 API 与正文既有章节同源、零新 API 主张；/tmp 独立工程 `mvn -q compile` 通过 + 8081 实跑取证，确定性控制台行逐字对照正文，LLM 回复按「形如/以实际返回为准」口径）。两条实测沉淀已写进正文：① 工具 description 写「高危」等风险评语会诱导模型先向用户确认而不发起调用（首次实跑 refund-order 未被调用即此因）——风险分级属治理层（门禁名单），不进模型可见的描述；② `ToolCallingManager` 类型的 Bean 会让自动装配默认 Manager 让位（`@ConditionalOnMissingBean`），自动装配的 `ChatClient.Builder` 跟着改用你的 Manager（首次实跑场景一的调用过了门禁即实证）——门禁客户端因此在 Controller 内装配，不进容器。

**2026-11-22 场景 demo 风格对齐（用户风格裁定推广至本篇，一次性改造无返工）**：① 端口 8081 固定 → `server.port: 0` 随机分配（2026-11-14 裁决残留清零）；② POST + `@RequestParam` → GET + 无注解参数（Boot 4.1 `-parameters` 按名绑定，实跑验证：两 chat 端点 500 堆栈纯 `UnauthorizedException: 401` 零 NPE = 参数绑定成功）；③ 教学注释清零，知识点全部吸收进四要素块——场景一补「自动装配 Builder 默认工具循环已就位（§3.1）」、场景二落点补装饰器三纪律（定义解析透传/按 id 配对回填/assistant 先于工具结果进历史）、场景三设计要点补 Supplier 自动 `inputType(Void.class)`（§5.1）与 options 传 Builder 不 build（§2.3）与下线红线；④ 场景三 ToolGovernDemoConfig 删除、装配内联 controller 构造器（门禁客户端仍非 Bean——`@ConditionalOnMissingBean` 让位语义不变，说明段保留在文档文字）。**保留不动并注明理由**：控制台 `[工具]/[审批]/[动态工具]` 轨迹行（事件型验证出口——工具调用发生即逝不留可查状态，打印是唯一确定性判据，且场景二本就是审批审计留痕的教学形态）；场景二四端点（审批闭环最小完整形态）；装饰器/注册表类结构（主角机制本体）。**实跑取证**：编译启动过、场景三 ②④ 零模型路径逐字确定（清单行 `已上线，当前清单 = [activity-sales]`/`已下线，当前清单 = []`）、approve 端点逐字确定、GET 绑定经 401 堆栈验证；场景一/二/三的模型路径轨迹沿用原实跑资产（改造为等价变换：端口/参数注解/注释/装配位置四类不动打印内容）。

**2026-11-24 教学注释恢复（用户裁定「文档中的注释谁让你去掉的」——上条的「③ 教学注释清零」作废）**：五个场景代码块的全部教学注释逐字恢复（块首文件路径行 / `// Spring AI 2.0.0` 版本标注 / 类·字段·方法 javadoc / 行内「为什么」注释）——注释充实铁律要求文档代码注释 ≥25% 且管「为什么」，注释属教学层不属「用户风格对齐」的让渡范围；注释里的 § 章节锚点同时是正文交叉引用的载体。风格对齐的其余成果保留不动（GET + 无注解参数 / `port: 0` / 装配内联构造器 / 场景三装配类删除——知识点仍由场景上方「落点」「设计要点」块承载）。

**2026-11-24 场景三按用户实码风格重做（用户指令「重点是场景三，还没有开始实践」）**：① 装配简化——五参 `ChatClient.builder(chatModel, ObservationRegistry.NOOP, null, null, …)` → 自动装配 `ChatClient.Builder` + `defaultAdvisors` 挂自定义 `ToolCallingAdvisor`（内包挂注册表的 `DefaultToolCallingManager`）：显式 ToolAdvisor 一到场默认自动注册让位（场景二同款；/tmp 实跑 ③ 工具真实执行即实证不变量未炸）——去掉 `ObservationRegistry.NOOP`、两个 null、`ChatModel` 注入三类与场景知识无关的装配噪音；② 包结构对齐——注册表 `registry/` → `config/`，场景二门禁 `govern/` 同步 `config/`（对齐用户把治理组件放 config 的盘上习惯，场景二仅 package/import 行改动、行为零变化）；③ 打印对齐——`System.out.println("[动态工具] …")` → `@Slf4j` + `log.info("【动态工具】… {} …", …)`（对齐用户 TenantOrderTool 形态），确定性轨迹口径改「逐字对照【…】起的消息段」（时间戳/PID/线程/logger 名随环境）；④ 注册表增 `listCallbacks()`，ask 一行装配池（原 `listNames().stream().map(registry::resolve).toList()` 三行删除）。**知识点零增减**：可见面/执行面双面、`options` 传 Builder 不 build、Supplier 自动 `inputType`、下线红线、一问自查全部保留。**实跑取证**：/tmp 独立工程（Boot 4.1.0 parent + Spring AI BOM 2.0.0 + 全 exclude 面依赖）编译零错、启动 1.19s、五步闭环真调 DeepSeek 全过——②`已上线，当前清单 = [activity-sales]` / ④`已下线，当前清单 = []` 逐字确定，①⑤模型明确表示拿不到实时活动信息、③转述「双 11 预售专场/满 300 减 50/9 折」三事实，三条日志行取证（轨迹样例即本次实跑原文）。

**2026-11-24 兜底位表述修正（用户实测质疑「兜底的说法完全不对」，源码重查定谳）**：场景三两处注释「注册表同时是模型可见清单源」表述有歧义（读起来像 resolver 位供给可见面），已改。源码定谳（`DefaultToolCallingManager` sources 全文）：**定义面 100% 来自 options 池**（`resolveToolDefinitions` 池空返回 `List.of()`，resolver 零参与）；resolver 只在**执行面池外名字**查找时兜底（`executeToolCall` 的 `orElseGet(() -> resolver.resolve(toolName))`），其官方设计意图 = **LLM 工具名漂移容错**（找不到回调时 WARN 原文：「LLM may have adapted the tool name …, especially if the name was truncated due to length limits … McpToolNamePrefixGenerator」）；漏装配池 → 模型收不到定义 → 根本不发起调用 → 兜底位无触发机会（此前口头「漏装配池兜底能捞回」的说法不成立，作废）。/tmp 对照实验留档：池只装一个 + 系统提示诱导模型调池外名字——挂 resolver 版执行成功（日志 `【工具】activity-coupon 已执行`），不挂版 `IllegalStateException: No ToolCallback found for tool name: activity-coupon` → 500。正文 §8.1「两个角色别混」、§8.2 两级查找表述经复核准确，未动。
