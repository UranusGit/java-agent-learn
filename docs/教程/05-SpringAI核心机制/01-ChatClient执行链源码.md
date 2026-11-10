# ChatClient 源码解析：从调用到响应的完整执行链

> 「本文是对 [教程 00-Agent基础与核心/02-ChatClient与对话模型 §1-§5] 的深入展开」

> **定位**：逐层拆解 Spring AI 2.0 `ChatClient` 的内部架构——从 `.prompt().user().call()` 到最终 HTTP 请求的全过程，覆盖 Prompt 装配、Advisor 链、Model 调用、响应处理四个阶段。
>
> **怎么读这篇**：全篇沿一条动手主线走——先把一行 `chatClient.prompt().user("hi").call().content()` 在最小工程里跑通（Demo 1，§1.1），再用探针亲手触发 `No CallAdvisors` 异常、看见"响应规格是一次性的"（Demo 2，§1.3）；之后沿执行链四阶段（Prompt 装配 → Advisor 链 → ChatModel 调用 → 响应处理）逐层拆内部机制，最后把自定义 ChatModel、缓存/日志 Advisor 装上同一条链实测（§8-§9）；§10 是企业级场景节——分段耗时观测、观测日志留痕、链上问题定位三个现场各配一个 test41 小工程 demo（每步可见输出）。没有环境跟跑也没关系：每个实验的"预期现象"都有本机实测依据，读现象、学知识同样成立。
>
> **读者画像**：想知道 `chatClient.prompt().user("hi").call().content()` 到底发生了什么的开发者，以及需要扩展 ChatClient 行为的高级用户。


## 1. ChatClient 的顶层架构

先给全篇的动手地图——三个 demo 层层加深，最后 §10 场景节把链路知识带进企业现场，知识点跟着 demo 上升：

| Demo | 位置 | 你会看到什么 | 带出的知识 |
|------|------|-------------|-----------|
| **Demo 1（§1.1）** | 空目录起步，把一行调用跑通 | 启动成功行、模型回答出现在控制台；key 无效时的真实失败形态 | ChatClient 装配入口、执行链八站全景、核心类关系 |
| **Demo 2（§1.3）** | 同一个响应规格对象消费两次 | 第二次消费抛 `No CallAdvisors available to execute`，模型不会被再调一次 | `call()` 只装链不发请求、响应规格一次性语义 |
| **Demo 3（§8-§9）** | 自定义缓存/日志 Advisor 挂上同一条链 | 两次相同提问模型只被调一次（缓存短路）；链上出现计时日志 | 自定义扩展点、Advisor 排序的平序坑 |
| **场景 demo（§10）** | 同一条链在企业现场：分段耗时 / 观测留痕 / 问题定位 | 控制台分段耗时四行、观测 INFO 留痕、"断在哪一段"的定位报告 | 链路知识的三类变现：排障、审计、切换演练 |

### 1.1 从一行代码说起

> **声明**：本文中的接口与源码为**简化示意模型**，用于讲解执行链机制；真实签名以 [教程 23-SpringAI2-API基准] 与引入版本文档为准。

```java
String answer = chatClient.prompt()
    .system("你是助手")
    .user("你好")
    .tools(myTool)
    .advisors(securityAdvisor)
    .call()
    .content();
```

这行代码要在哪跑？**假设你手里就是一个空目录**——Demo 1 把它跑起来。整个工程一共三个文件，先看全景，再逐个给全文，一行不省：

```text
chatchain-demo/
├── pom.xml                                # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/chatchain/
    │   └── ChatChainDemoApplication.java  # 启动类：装配 ChatClient 并发起一次调用
    └── resources/
        └── application.yml                # 配置文件：模型连接三要素 + 执行链观察日志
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
    <artifactId>chatchain-demo</artifactId>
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
        <!-- WebFlux 栈：响应式容器与 Netty 服务器（本体系基线是非 MVC 栈） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- OpenAI 模块 starter：自动装配 OpenAiChatModel 与 ChatClient.Builder（兼容 DeepSeek 等端点） -->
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

**② 启动类全文**（`src/main/java/com/example/chatchain/ChatChainDemoApplication.java`）：

```java
package com.example.chatchain;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class ChatChainDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(ChatChainDemoApplication.class, args);
    }

    /**
     * 启动即发起一次同步调用。
     * ChatClient.Builder 由自动配置提供（单模型场景），
     * build() 出的 ChatClient 实例就是全篇各节拆解的那条执行链的入口。
     */
    @Bean
    ApplicationRunner runOnce(ChatClient.Builder builder) {
        return args -> {
            ChatClient chatClient = builder.build();
            String answer = chatClient.prompt()
                .system("你是一个简洁的助手")   // 系统提示：设定角色
                .user("你好，用一句话介绍你自己") // 用户输入
                .call()                          // 装链（此刻还不发请求，§1.3 实测）
                .content();                      // 终端方法：发请求并解包出文本
            System.out.println("模型回答：" + answer);
        };
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——连接三要素 + 观察执行链用的日志级别，§9.1 有这组键的完整参考）：

```yaml
# application.yml — Demo 1 全部配置：模型连接三要素 + 执行链观察用的日志级别
spring:
  application:
    name: chatchain-demo                 # 应用名：日志与运维标识，与调用链无关
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}       # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误
      base-url: https://api.deepseek.com # DeepSeek 兼容端点（OpenAI 兼容协议）
      chat:
        model: deepseek-chat             # 2.0.0 配置键直接是 chat.model（javap 实证 OpenAiChatProperties.CONFIG_PREFIX）

logging:
  level:
    org.springframework.ai: DEBUG               # Spring AI 全部组件（§9.1 配置表）
    org.springframework.ai.chat.client: TRACE   # ChatClient 装配与 Advisor 链
    org.springframework.ai.openai: TRACE        # OpenAI 模块 HTTP 交互
```

**跑起来**：`mvn spring-boot:run`（环境变量里先 export `DEEPSEEK_API_KEY`）。预期现象分三段，其中①③为本机实测原文（2026-11-07，Spring Boot 4.1.0 + Spring AI 2.0.0）：

1. **启动成功行**（时间戳与 PID 因环境而异）：

```text
2026-11-07T12:51:28.101+08:00  INFO 8702 --- [chatchain-demo] [           main] c.e.chatchain.ChatChainDemoApplication   : Started ChatChainDemoApplication in 1.39 seconds (process running for 1.6)
```

2. **模型回答行**：key 有效时，控制台随后出现 `模型回答：……`——一句话自我介绍，内容因模型而异。这一行出现，说明执行链八个站全部走通了一遍。

3. **失败排查**：key 无效时得到的是 SDK 家族异常（本机实测原文，401 归属见 §4.4 异常分诊表）：

```text
com.openai.errors.UnauthorizedException: 401: Authentication Fails, Your api key: ****test is invalid (request_id: 3bf27cfb-bbfb-4cfc-8049-c72fa8de171c)
```

`${DEEPSEEK_API_KEY}` 未设置则更早失败——Spring 解析不到占位符，**容器启动即报错**（fail-fast），轮不到发请求。

跑通之后再回头看那行链式调用——它背后是一个**多层管道**，从你的调用到 HTTP 再回到解包，共八站，顺序固定（原图为一条单链的流程图，八站顺序用表格即承载全部信息）：

| 站 | 组件 | 这一跳传什么 | 归属 |
|----|------|-------------|------|
| 1 | `chatClient.prompt()` | 装配请求规格 → ChatClientRequest（Builder 模式装配） | 你写的入口 |
| 2 | ChatClientRequest Builder | `call()` 触发 | 框架装配层 |
| 3 | Advisor Chain（前置拦截） | 链末端放行 | 框架拦截层 |
| 4 | ChatModel（OpenAI/Claude/Ollama） | SDK 发 HTTP | 框架模型层 |
| 5 | HTTP 请求（WebClient） | 解析响应 → ChatResponse | 框架传输层 |
| 6 | ChatResponse | 回程后置处理 | 框架 |
| 7 | Advisor Chain（后置处理） | 解包 | 框架拦截层 |
| 8 | CallResult / Flux | 你拿到最终结果 | 你的代码 |

读表结论：§1.1 的四阶段各占哪几站——**装配**（1-2 站）→ **前置拦截**（3 站）→ **模型与 HTTP**（4-5 站）→ **响应回程**（6-7 站）→ **解包**（8 站）；这张站表就是 §2-§7 的拆解路线图。

### 1.2 核心类关系

```mermaid
classDiagram
    class ChatClient {
        +prompt() ChatClientRequestSpec
    }

    class ChatClientRequestSpec {
        +system(String) ChatClientRequestSpec
        +user(String) ChatClientRequestSpec
        +tools(ToolCallback) ChatClientRequestSpec
        +advisors(Advisor) ChatClientRequestSpec
        +call() CallResponseSpec
        +stream() StreamResponseSpec
    }

    class CallResponseSpec {
        +content() String
        +entity(Class~T~) T
        +chatResponse() ChatResponse
    }

    class ChatModel {
        <<interface>>
        +call(Prompt) ChatResponse
        +stream(Prompt) Flux~ChatResponse~
    }

    class Advisor {
        <<interface>>
        +adviseCall(ChatClientRequest) ChatClientRequest
        +adviseResponse(ChatClientResponse) ChatClientResponse
    }

    ChatClient --> ChatClientRequestSpec
    ChatClientRequestSpec --> CallResponseSpec
    CallResponseSpec --> ChatModel
    ChatClientRequestSpec --> Advisor
```

**真实接口规格**：上方类图是讲解用的简化示意模型；`ChatClient` 的工厂方法（`create`/`builder` 全部重载）、`ChatClientRequestSpec` 链式方法全家族、`CallResponseSpec` 的 `entity` 六重载、`StreamResponseSpec` 三出口——真实签名以 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §2/§3] 为准（javap 实证表齐全）。三个易漏点提前圈出：

- **工具挂载统一道**：`.tools(Object...)` 是 2.0.0 唯一入口——`@Tool` 注解对象、已构建 `ToolCallback`、`ToolCallbackProvider`、数组与 Collection 按 `instanceof` 自动分派；旧 `.toolCallbacks(...)` 三重载已 `@Deprecated(forRemoval=true)` 并入统一道（[教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §2.2]）；
- **文本覆盖不追加**：`system`/`user` 在链上多次调用时**文本后者覆盖前者**，不是追加（但 `media` 是累加，见 §2.3）；
- **`entity` 六重载仅在 call 侧**：`StreamResponseSpec` 只有三个出口（`content`/`chatResponse`/`chatClientResponse`），且结构化解析失败抛异常而非返回 `null`。

### 1.3 执行时机：call() 只装链，终端方法才发请求

这是读执行链时最容易被一行流畅 API 掩盖的事实。`chatClient.prompt().user("hi").call()` **并不会发请求**——`call()` 做两件事：① `buildAdvisorChain()` 把 Advisor 列表 + 链末端的 `ChatModelCallAdvisor`/`ChatModelStreamAdvisor` 装进 `DefaultAroundAdvisorChain`；② 把当前 spec 转成 `ChatClientRequest`，包成 `DefaultCallResponseSpec` 返回（源码 `DefaultChatClient.java` 的 `call()`/`stream()`，L1176-L1187）。真正的模型调用发生在 `content()`/`chatResponse()`/`chatClientResponse()`/`entity(...)`/`responseEntity(...)` 这些**终端方法**里。

#### Demo 2：把响应规格用两次——亲手触发 No CallAdvisors

光读结论记不住，动手踩一遍。往 Demo 1 的 chatchain-demo 工程里加一个探针类（Demo 2 与 Demo 1 共用同一工程，增量演化），把同一个响应规格对象消费两次——第二次会发生什么？探针用不联网的 Fake 模型顶替真模型（零 token、不用 key），顺便亲眼确认 `ChatModel` 只是一个接口（§4.1 的结论提前摸到）：

**探针类全文**（`src/main/java/com/example/chatchain/SpecProbeMain.java`；直接运行 main 即可，不走 Spring 上下文）：

```java
package com.example.chatchain;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * Demo 2 探针：验证"call() 只装链、响应规格对象是一次性的"。
 * 不联网、不耗 token：模型用 Fake 实现顶替——顺便亲眼确认 ChatModel 只是一个接口（§4.1）。
 * 直接运行 main 即可，不走 Spring 上下文。
 */
public class SpecProbeMain {

    /** 假模型：返回固定 JSON 并计数，专测链装配层行为 */
    static class FakeChatModel implements ChatModel {

        int callCount = 0;   // 计数：验证第二次消费是否重发请求

        @Override
        public ChatResponse call(Prompt prompt) {
            callCount++;
            return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("{\"subject\":\"fake\",\"score\":42}"))))
                .build();
        }
    }

    /** 结构化输出的目标类型：一条 record 即可，按字段名对 JSON */
    record Answer(String subject, int score) {}

    public static void main(String[] args) {
        FakeChatModel fake = new FakeChatModel();
        ChatClient chatClient = ChatClient.create(fake);

        // ① 错误：把响应规格当可复用对象
        var spec = chatClient.prompt().user("hi").call();
        System.out.println("第一次消费 content() → " + spec.content());
        System.out.println("模型调用计数（第一次消费后）= " + fake.callCount);
        try {
            ChatResponse raw = spec.chatResponse();   // ← 这里抛 IllegalStateException
            System.out.println("!! 没抛异常（不符合预期）");
        } catch (IllegalStateException e) {
            System.out.println("第二次消费抛异常 → " + e);
        }
        System.out.println("模型调用计数（第二次消费后）= " + fake.callCount);

        // ② 正确一：只要一个出口，调一次即可
        ChatResponse raw2 = chatClient.prompt().user("hi").call().chatResponse();
        System.out.println("正确一 chatResponse() → " + raw2.getResult().getOutput().getText());

        // ③ 正确二：既要响应元数据又要实体，用 responseEntity 一次取齐（内部只调一次模型）
        //    注意 import 的是 Spring AI 自己的 ResponseEntity（record），不是 Spring MVC 的同名类
        ResponseEntity<ChatResponse, Answer> pair = chatClient.prompt()
                .user("hi")
                .call()
                .responseEntity(Answer.class);
        System.out.println("entity = " + pair.entity());
        System.out.println("结束时模型调用计数 = " + fake.callCount + "（三次取值只调了模型三次）");
    }
}
```

**预期现象**（本机实测原文，2026-11-07，Spring AI 2.0.0；Fake 模型返回的 JSON 内容是固定值，换真实模型时首行文案不同，其余逐字一致）：

```text
第一次消费 content() → {"subject":"fake","score":42}
模型调用计数（第一次消费后）= 1
第二次消费抛异常 → java.lang.IllegalStateException: No CallAdvisors available to execute
模型调用计数（第二次消费后）= 1
正确一 chatResponse() → {"subject":"fake","score":42}
entity = Answer[subject=fake, score=42]
结束时模型调用计数 = 3（三次取值只调了模型三次）
```

读输出：第二次消费后计数**停在 1**——第二次没有重发请求；三次合法取值（content、chatResponse、responseEntity 各一次）计数正好 3——每个响应规格只准消费一次，消费一次发一次请求。

更关键的一层：**响应规格对象是一次性的**。链里是一个 `ConcurrentLinkedDeque`，每调用一次终端方法就 `pop()` 一个 Advisor（`DefaultAroundAdvisorChain.nextCall`/`nextStream`，源码实证）；第二次调用终端方法时队列已空，直接抛 `IllegalStateException: No CallAdvisors available to execute`（流式侧是 `No StreamAdvisors available to execute`），**不会重发一次模型请求**。本地探针（/tmp 副本，Fake ChatModel 计数）实测：

| 操作序列 | 模型调用次数 | 结果 |
|---------|-------------|------|
| `var spec = ...call();` | 0 | 只装链 |
| 接着 `spec.content()` | 1 | 正常返回 |
| 接着 `spec.chatResponse()` | 仍是 1 | 抛 `No CallAdvisors available to execute` |
| `stream()` 返回的 Flux 订阅两次 | 1 | 第二次抛 `No StreamAdvisors available to execute` |

表里第三行的两条出路就是探针 main 的 ②③（正确一 `chatResponse()`、正确二 `responseEntity(Answer.class)`——`ResponseEntity` 要 import Spring AI 自己的 `org.springframework.ai.chat.client.ResponseEntity`，别导成 Spring MVC 的同名类，这是高频事故点）。

工程推论：**封装工具方法时不要返回 `CallResponseSpec`**——调用方拿到的是一次性游标，谁先消费谁用掉；要么在方法内部消费完再返回业务值，要么明确返回 `ResponseEntity`/自定义 record。这也是"看起来只是取个字段，线上却偶发 `No CallAdvisors available`"的根因：多半是某处对同一个 spec 取了两次。


## 2. 第一阶段：Prompt 装配

### 2.1 Builder 链的实现

Demo 1 启动类里那四行链式调用（`.system(...).user(...).call()`），落到框架内部就是一个 Builder。先看它的实现骨架（简化示意模型）：

```java
// 简化的 ChatClientRequest.Builder 内部逻辑
public class DefaultChatClientRequestSpec implements ChatClientRequestSpec {

    private String systemText;
    private String userText;
    private Map<String, Object> variables;
    private List<ToolCallback> toolCallbacks;
    private List<Advisor> advisors;
    private ChatModel chatModel;

    @Override
    public ChatClientRequestSpec user(String text) {
        this.userText = text;
        return this;
    }

    @Override
    public ChatClientRequestSpec tools(ToolCallback... callbacks) {
        this.toolCallbacks = Arrays.asList(callbacks);
        return this;
    }

    @Override
    public CallResponseSpec call() {
        // 装配最终的 Prompt 对象
        Prompt prompt = buildPrompt();
        // 进入 Advisor 链
        return new DefaultCallResponseSpec(prompt, advisors, chatModel);
    }

    private Prompt buildPrompt() {
        List<Message> messages = new ArrayList<>();
        if (systemText != null) {
            messages.add(new SystemMessage(renderTemplate(systemText, variables)));
        }
        if (userText != null) {
            messages.add(new UserMessage(renderTemplate(userText, variables)));
        }
        return new Prompt(messages);
    }
}
```

### 2.2 模板渲染

```java
private String renderTemplate(String template, Map<String, Object> variables) {
    // Spring AI 2.0 使用 StTemplateRenderer（StringTemplate）
    StTemplateRenderer renderer = StTemplateRenderer.builder()
        .groupDelimiterChar('$')
        .build();
    return renderer.apply(template, variables);
}
```

**关键点**：`{variable}` 在 Spring AI 2.0 中实际上是通过 StringTemplate 4 渲染的，支持条件判断、循环等高级语法。

> **⚠ 实证警示**（javap `spring-ai-template-st-2.0.0.jar`）：上方示意代码里的 `.groupDelimiterChar('$')` **在真实 API 中不存在**——`StTemplateRenderer.Builder` 没有该方法。真实的分隔符配置是两个方法：`startDelimiterToken(char)`（起始定界符，默认 `{`）与 `endDelimiterToken(char)`（结束定界符，默认 `}`）。正确写法对照：
>
> ```java
> // 真实 API（javap 实证）
> StTemplateRenderer renderer = StTemplateRenderer.builder()
>     .startDelimiterToken('{')   // 起始定界符（示意代码误写的 groupDelimiterChar 不存在）
>     .endDelimiterToken('}')     // 结束定界符
>     .build();
> ```

`StTemplateRenderer` 规格参考（javap 实证）：

| 元素 | 签名 | 说明 |
|------|------|------|
| `apply` | `String apply(String template, Map<String, ?> variables)` | 渲染模板；实现 `TemplateRenderer` 接口 |
| Builder.`startDelimiterToken` | `(char)` | 起始定界符，默认 `{` |
| Builder.`endDelimiterToken` | `(char)` | 结束定界符，默认 `}` |
| Builder.`validationMode` | `(ValidationMode)` | 模板校验模式（如 THROW/ELEMENT） |
| Builder.`validateStFunctions` | `()` | 启用 ST 函数白名单校验 |
| Builder.`build` | `()` | 构建（不可变对象） |


### 2.3 ChatClient.Builder 配置面与合并语义

`ChatClient.Builder` 是"每个客户端一份默认装配"的入口。接口方法（javap `spring-ai-client-chat-2.0.0.jar`，`ChatClient.Builder`）与配置语义：

| 方法 | 作用 | 与请求级写法的关系 |
|------|------|-------------------|
| `defaultSystem(String/Resource/Consumer<PromptSystemSpec>)` | 默认 system 文本/参数/元数据 | 请求级 `.system(String/Resource)` **整段覆盖**默认文本；`system(Consumer)` 仅在新文本非空时覆盖；参数与元数据 `putAll` 合并 |
| `defaultUser(String/Resource/Consumer<PromptUserSpec>)` | 默认 user 文本/参数/媒体 | 请求级 `.user(String/Resource)` 覆盖文本；`user(Consumer)` 仅在新文本非空时覆盖；media **追加**；参数/元数据合并 |
| `defaultOptions(ChatOptions.Builder)` | 默认生成参数（温度、模型…） | 请求级 `.options(ChatOptions.Builder)` 会**覆盖**这份 customizer，而不是叠加 |
| `defaultAdvisors(Advisor.../List/Consumer<AdvisorSpec>)` | 默认 Advisor 链 | 请求级 `.advisors(...)` **追加**到默认链（同一份 spec 的 `advisors` 列表） |
| `defaultTools(Object...)` | 默认工具（回调/Provider/`@Tool` POJO 自动分派） | 请求级 `.tools(...)` **完全覆盖**默认工具（javadoc 原文 completely override） |
| `defaultToolContext(Map)` | 默认工具上下文 | 请求级 `.toolContext(Map)` `putAll` 合并 |
| `defaultTemplateRenderer(TemplateRenderer)` | 默认模板渲染器 | 请求级 `.templateRenderer(...)` 覆盖 |
| `clone()` | 复制当前 Builder 状态 | 用于派生多套客户端而不互相污染 |
| `build()` | 产出 `ChatClient` | **不冻结默认规格**（见下） |

> `defaultToolCallbacks(...)` 三个重载在 2.0.0 已 `@Deprecated(forRemoval = true)`，统一改用 `defaultTools(...)`（javap 实证）。

两个容易踩的时序事实（2.0.0 sources 实证）：

1. **`build()` 不复制默认规格**：`DefaultChatClientBuilder.build()` 直接 `new DefaultChatClient(this.defaultRequest)`，而 `DefaultChatClient` 持有的是**同一个**可变 spec 引用。构建之后再调 `builder.defaultSystem("SYS-2")`，已构建客户端的默认 system 会跟着变（本地探针实测：客户端看到的是构建后才写入的 `SYS-AFTER-BUILD`）。要冻结一份基线，用 `builder.clone().build()` 或构建后不再改 Builder。
2. **请求拼装顺序固定为 system → messages → user**：`DefaultChatClientUtils.toChatClientRequest` 先放 system（有参数时先渲染模板），再放 `.messages(...)` 中间消息，最后放 user（media 挂在 user 上）。options 的合并顺序是**模型自带默认 options → spec 的 customizer**（`getOptions().mutate().combineWith(...)`），后者优先。

### 2.4 多 ChatClient 共存：三个 mutate/clone 别混

生产里常见"同一个模型、不同租户/不同用途各一套默认配置"。三个入口的复制对象不同：

| 入口 | 复制的是什么 | 典型用途 |
|------|-------------|---------|
| `ChatClient.mutate()` | 当前**客户端**的默认规格 → 新 Builder | 在已有客户端基线上派生一个变体（换默认温度/系统提示） |
| `ChatClient.Builder.clone()` | 当前**Builder**的状态 → 新 Builder | 同一装配代码分叉出多个客户端，互不影响 |
| `ChatClientRequestSpec.mutate()` | 当前**请求 spec**（含本次的 system/user/options/advisors） → 新 Builder | 把"这一次请求的完整配置"固化成新客户端基线 |

```java
// Spring AI 2.0.0 —— 两个客户端共享模型、不同默认配置，互不污染
// （import：org.springframework.ai.chat.client.ChatClient、org.springframework.ai.chat.prompt.ChatOptions——包路径见 00 篇 §2.2）
ChatClient strict = ChatClient.builder(chatModel)
        .defaultSystem("你是合规审查员，只回答有依据的内容")
        .defaultOptions(ChatOptions.builder().temperature(0.0))
        .build();

ChatClient creative = strict.mutate()                    // 以 strict 为基线快照
        .defaultSystem("你是创意文案助手")
        .defaultOptions(ChatOptions.builder().temperature(0.9))
        .build();

// 注意：strict.mutate() 之后再改原 Builder，creative 不受影响；但改 strict 的 Builder
// 如果 strict 和某个客户端来自同一个 Builder，则那些客户端会一起变（见 §2.3）。
```

**默认工具是共享面**：javadoc 明确 "Default tools are shared across all requests produced by ChatClient instances built from this builder"——同一 Builder 产出的所有客户端共享默认工具集合；需要按客户端裁剪工具时，用请求级 `.tools(...)` 覆盖，或为不同用途分别 `clone()` 后再配置。


## 3. 第二阶段：Advisor 链

Advisor 链是 ChatClient 执行链的核心扩展点——安全、日志、缓存、RAG 都在这一环注入（§8-§9 的 Demo 3 会把两个自定义 Advisor 真的挂上这条链）。其执行模型本文不再展开，**机制讲解与接口规格统一以 [教程 05-SpringAI核心机制/03-Advisor执行链源码] 为准**：§1 开篇与设计哲学（Advisor 与 AOP/Filter 的边界）、§2.3 接口体系（`Advisor`/`CallAdvisor`/`StreamAdvisor`/`BaseAdvisor` 真实签名）、§3.2-§3.3 `DefaultAroundAdvisorChain` 责任链实现（构造时排序、游标推进、链末端接 ChatModel）、§4 `ChatClientRequest`/`ChatClientResponse` 的 context 传递；链的编排写法与 Order 规则见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2-§3]。

放进取电包前只带一句话上路：`chain.nextCall(request)` 是责任链的"放行动作"——所有 Advisor 都放行后，链末端调用 ChatModel；**不调用它就是短路**（缓存命中、限流拒绝的正式实现手段）。


## 4. 第三阶段：ChatModel 调用

### 4.1 ChatModel 接口

```java
public interface ChatModel extends Model {

    // 同步调用
    ChatResponse call(Prompt prompt);

    // 流式调用
    default Flux<ChatResponse> stream(Prompt prompt) {
        throw new UnsupportedOperationException("Streaming not supported");
    }

    // 工具调用循环
    default ChatResponse internalCall(Prompt prompt,
            ToolContext toolContext) {
        ChatResponse response = call(prompt);
        // 如果模型要求调用工具，自动执行工具并重新调用
        while (hasToolCalls(response)) {
            response = executeToolCalls(response, toolContext);
            response = call(buildFollowUpPrompt(prompt, response));
        }
        return response;
    }
}
```

**真实接口规格**（javap 实证 `spring-ai-model-2.0.0.jar`；上方示意中的 `internalCall` 等方法名是讲解模型，不在真实接口上）——`ChatModel extends Model<Prompt, ChatResponse>, StreamingChatModel`：

| 方法 | 种类 | 签名 | 说明 |
|------|------|------|------|
| `call` | abstract | `ChatResponse call(Prompt prompt)` | 唯一必须实现的核心调用 |
| `call` | default | `String call(String message)` | 文本快捷重载 |
| `call` | default | `String call(Message... messages)` | 消息变参快捷重载 |
| `stream` | default | `Flux<ChatResponse> stream(Prompt prompt)` | **默认抛 `UnsupportedOperationException("streaming is not supported")`**（javap -c 字节码实证）——支持流式的模型必须覆写 |
| `getOptions` | default | `ChatOptions getOptions()` | 模型选项（2.0.0 起的统一入口，新代码一律用这个） |
| `getDefaultOptions` | default | `ChatOptions getDefaultOptions()` | **已弃用**（`@Deprecated(forRemoval = true)`，javadoc：改用 `getOptions()`）——仅兼容旧代码保留，勿在新代码用 |

另注意包路径：2.0.0 中 `ChatResponse`/`Generation` 在 `org.springframework.ai.chat.model` 包（1.x 的 `chat.response` 包已不存在）。

### 4.2 OpenAI ChatModel 的实现

> ⚠ **2.0.0 架构警示（先读这个再看代码）**：本节与下节展示的 `OpenAiChatApi`（WebClient 手写 HTTP、`setStream(true)`、`Authorization` 头拼接）是 **1.x 时代的架构形态**，保留在此只为讲清"ChatModel 底层在干什么"的分层思想。**2.0.0 真实架构是包装官方 openai-java SDK（OkHttp 传输）**——`OpenAiChatApi` 类在 2.0.0 jar 中不存在，连接三要素/动态凭证/customHeaders 的真实形态见 [教程 23-SpringAI2-API基准] 与 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例] §14 的官网-vs-本地差异表。下两节代码读"职责划分"，不要照抄类名与签名。

```java
// （1.x 形态示意——2.0.0 无此 API，见上方警示框）
public class OpenAiChatModel implements ChatModel {

    private final OpenAiChatApi api;  // 封装 WebClient 的 HTTP 客户端

    @Override
    public ChatResponse call(Prompt prompt) {
        // 1. 将 Prompt 转换为 API 请求体
        OpenAiChatRequest request = buildRequest(prompt);

        // 2. 发送 HTTP 请求
        OpenAiChatResponse apiResponse = api.chatCompletionEntity(request);

        // 3. 将 API 响应转换为 ChatResponse
        return buildChatResponse(apiResponse);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        OpenAiChatRequest request = buildRequest(prompt);
        request.setStream(true); // 开启 SSE

        return api.chatCompletionStream(request)  // 返回 Flux
            .map(this::buildChatResponse);
    }

    private OpenAiChatRequest buildRequest(Prompt prompt) {
        return OpenAiChatRequest.builder()
            .model(this.options.getModel())
            .messages(prompt.getInstructions().stream()
                .map(this::toApiMessage)
                .toList())
            .tools(buildToolSpecs(prompt))      // 工具定义
            .temperature(this.options.getTemperature())
            .build();
    }
}
```

### 4.3 HTTP 层

```java
// （1.x 形态示意——2.0.0 走 openai-java SDK/OkHttp，此层已不存在，见 §4.2 警示框）
// OpenAiChatApi 的核心
public class OpenAiChatApi {

    private final WebClient webClient;

    public Flux<OpenAiChatResponse> chatCompletionStream(OpenAiChatRequest request) {
        return this.webClient.post()
            .uri("/chat/completions")
            .header("Authorization", "Bearer " + apiKey)
            .body(Mono.just(request), OpenAiChatRequest.class)
            .accept(MediaType.TEXT_EVENT_STREAM)   // SSE
            .retrieve()
            .bodyToFlux(String.class)               // 逐 SSE 事件
            .takeUntil("[DONE]"::equals)            // 直到 [DONE]
            .filter(s -> !"[DONE]".equals(s))
            .map(this::parseSSEChunk);
    }
}
```

**2.0 的 HTTP 旋钮在哪（openai-java SDK/OkHttp，sources jar 实证）**：1.x 的 WebClient 手写层已不存在，HTTP 参数经 `OpenAiChatModel.Builder#httpClientBuilderCustomizer`（接口 `org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer`，2.0.0 javap 实证）改 OkHttp builder：

- **连接池按并发上限定**：空闲连接默认 5（OkHttp `ConnectionPool` 默认值），但真正卡并发的还有 `Dispatcher.maxRequests`（默认 64，`SpringAiOpenAiHttpClient` build 时把每主机上限抬到与总上限一致）——Agent 高并发场景两者都要上调，只加空闲连接没用。
- **read-timeout ≠ 整流时长（SDK 语义实证）**：`com.openai.core.Timeout.read()` 的 javadoc 明文是「两个数据包之间的最大允许间隔」——流式场景即**两帧间最大间隔**，防的是帧流卡死；**整流时长上限**由 `callTimeout(Timeout.request())` 承担（javadoc：完整 HTTP 调用的最大允许时长，默认 10 分钟）——长流式响应必须显式调大 request 超时，否则流到一半被掐。
- **Spring AI 的 `timeout` 默认 60s，且打到 request 超时上（2.0.0 字节码实证）**：`OpenAiChatOptions` 的 `timeout` 默认值来自 `AbstractOpenAiOptions.DEFAULT_TIMEOUT = Duration.ofSeconds(60)`；`OpenAiSetup` 把它传给 openai-java 的 `ClientOptions.Builder.timeout(Duration)`，而后者字节码只做一件事——`Timeout.builder().request(timeout)`（javap -c 实证）。也就是说**默认 60 秒是整次 HTTP 调用（含整条流）的上限**，不是两帧间隔；超过 60 秒的流式回答会被整流超时中止。长回答/慢模型必须显式调大 `OpenAiChatOptions.builder().timeout(Duration.ofMinutes(...))`，或经 `httpClientBuilderCustomizer` 单独设置 OkHttp 的 read timeout（两笔账分开算：request 管总时长、read 管帧间隔）。
- 动态凭证与连接三要素固化口径见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §6.5]；多渠道接入的超时分级思路见 [教程 11-企业级架构主干/18-IM渠道接入工程]。

### 4.4 错误类型全景：按执行阶段分诊

同步调用的异常不是"一种 LLM 错误"，而是按阶段分属不同家族。排障第一步不是看 message，而是看**它从哪个阶段抛出**。Demo 1 失败排查里的 401 就属于下表"传输/供应商"家族——对照着看：

| 阶段 | 典型异常 | 触发条件 | 处理姿势 |
|------|---------|---------|---------|
| 装配期 | `IllegalArgumentException` | `Assert` 校验失败：空文本、空工具数组、POJO 无 `@Tool` 方法、`system`/`user` 传空串 | 编程错误，启动/单测期暴露，不重试 |
| 响应规格误用 | `IllegalStateException: No CallAdvisors available to execute` / `No StreamAdvisors available to execute` | 同一个 `CallResponseSpec`/`Flux` 被消费第二次（§1.3） | 编程错误；每个 spec 只消费一次 |
| 传输/供应商 | `com.openai.errors.OpenAIException` 家族 | SDK 调用失败：`OpenAIServiceException`（抽象基类）下的 `RateLimitException`/`UnauthorizedException`/`BadRequestException`/`InternalServerException`/`SseException`；同级的 `OpenAIIoException`、`OpenAIInvalidDataException`（`OpenAIRetryableException` 用于 SDK 内部重试判定）（javap 实证） | 按类型分流：限流/5xx 退避重试，鉴权/参数错直接失败；SDK 默认 `maxRetries=3`、`timeout=60s` |
| 结构化转换 | `tools.jackson.core.JacksonException`（RuntimeException） | `BeanOutputConverter.convert` 对模型输出做 `readValue` 失败（多余解释、截断 JSON、markdown 围栏） | 视为"模型未遵守格式"；用重试/修复提示，不要吞成 null |
| 工具执行 | `org.springframework.ai.tool.execution.ToolExecutionException` | 工具参数解析失败或工具方法抛异常（具体是否回填给模型由 `ToolExecutionExceptionProcessor` 决定，见 07 篇） | 交给工具循环策略处理；记录工具名与参数 |
| 流式不支持 | `UnsupportedOperationException("streaming is not supported")` | 模型实现未覆写 `stream(Prompt)`（`ChatModel` 的 default 方法，见 §4.1） | 换支持流式的模型或走同步 |
| 流式 Advisor | `IllegalStateException("Stream processing failed", cause)` | 继承 `BaseAdvisor` 的流式 Advisor 下游出错时**包装**抛出（源码实证，见 03 篇 §7） | 取 `getCause()` 看原始错误；不要只按外层类型分诊 |

一张表背后的工程结论：**重试策略必须按阶段设计**——SDK 层已经对可重试错误做了 3 次退避，业务层再套一层"全异常重试"会把 400/401 也重放三遍；而结构化转换失败与 `No CallAdvisors` 属于不可重试的编程/协议错误，重试只会放大成本。完整重试与降级模式见 [教程 15-架构师进阶/16-响应式错误处理]。


## 5. 第四阶段：Tool Calling 循环

> ⚠ **归属修正（先读）**：本节的时序图与循环代码把工具循环画在 **ChatModel 内部**（`internalCall`/`executeToolCalls`）——这是**讲解用简化模型**。2.0.0 的真实归属：**循环上移到 `ToolCallingAdvisor`（Advisor 链末端）**，ChatModel 退化为"单程运输"（一次请求一次响应，不自己跑循环）；工具执行交 `ToolCallingManager`。初学者请以 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §1.1] 的实证口径为准（本篇先读会建立"循环在模型里"的印象，07 篇会修正它）。

### 5.1 工具调用流程

```mermaid
sequenceDiagram
    participant U as User
    participant M as ChatModel
    participant TC as ToolCallback
    participant LLM as LLM API

    U->>M: call(prompt + tools)
    M->>LLM: 发送请求
    LLM-->>M: "我需要调用 getWeather('北京')"
    M->>M: 解析 tool_calls
    M->>TC: execute({city: "北京"})
    TC-->>M: "28°C, 晴"
    M->>LLM: 重新发送（附加工具结果）
    LLM-->>M: "北京今天 28°C，晴天"
    M-->>U: ChatResponse
```

这张时序图讲的是：一次带工具的调用 = **两轮模型往返**——第一轮模型不直接回答，而是回一个"我要调 `getWeather('北京')`"的工具请求；框架执行工具、把结果附回请求再发第二轮，模型才给出最终回答。`U→M` 的入口就是 §4.1 的 `ChatModel.call(Prompt)`，`M→TC` 的执行在 §5.2 展开。

### 5.2 工具调用循环的实现

```java
public ChatResponse call(Prompt prompt) {
    int maxIterations = 10; // 防止无限循环
    ChatResponse response = doCall(prompt);

    for (int i = 0; i < maxIterations; i++) {
        if (!hasToolCalls(response)) {
            return response; // 无工具调用，返回最终结果
        }

        // 执行工具调用
        List<ToolResult> toolResults = executeToolCalls(response);

        // 构建后续 Prompt（原始消息 + 工具结果）
        Prompt followUpPrompt = buildFollowUpPrompt(prompt, response, toolResults);

        // 再次调用 LLM
        response = doCall(followUpPrompt);
    }

    throw new IllegalStateException("工具调用超过最大循环次数");
}

private List<ToolResult> executeToolCalls(ChatResponse response) {
    return response.getResult().getOutput().getToolCalls().stream()
        .map(toolCall -> {
            ToolCallback callback = findTool(toolCall.name());
            String toolInput = toolCall.arguments(); // JSON 字符串
            return callback.call(toolInput);
        })
        .toList();
}
```


## 6. 流式调用的源码路径

### 6.1 stream() 的完整链路

流式侧是同一条链的另一个出口：`stream()` 返回的 `Flux` 把 §1.1 站表中的 4-7 站全部换成了逐帧形态，并且多出一道"工具检测"的岔路（一次调用怎么走，用时序图承载）：

```mermaid
sequenceDiagram
    participant SPEC as chatClient.prompt().stream()
    participant CHAIN as StreamAdvisorChain
    participant MODEL as ChatModel
    participant HTTP as HTTP SSE
    participant FLUX as Flux 流水线

    SPEC->>CHAIN: stream() 装链放行
    CHAIN->>MODEL: chatModel.stream(prompt)
    MODEL->>HTTP: 发起 SSE 请求
    HTTP-->>FLUX: 逐帧返回 Flux⟨OpenAiResponse⟩
    FLUX->>FLUX: 帧流合并为 Flux⟨ChatResponse⟩
    alt 不含 tool_calls
        FLUX-->>SPEC: 直接输出 Flux⟨ChatResponse⟩
    else 含 tool_calls
        FLUX->>FLUX: 收集完整 tool_call（分散在多个 chunk）
        FLUX->>FLUX: 执行工具
        FLUX->>CHAIN: 重新 stream()（带工具结果再走一轮）
        CHAIN-->>SPEC: 新一轮 Flux⟨ChatResponse⟩
    end
```

这张时序图讲的是：流式调用 = **链放行 → SSE 帧流 → 合并 → 岔路分诊**。绝大多数帧不含工具调用，直接透传给订阅者；一旦模型在流中要求调工具，框架必须先把分散在多个 chunk 的 `tool_call` 收完整、执行工具，再带着结果重新发起一轮 `stream()`——"重新走一轮"就是图里回到 `StreamAdvisorChain` 的那条回边。

### 6.2 流式工具调用的挑战

流式模式下，`tool_calls` 是**分散在多个 SSE chunk** 中的。Spring AI 需要先聚合完整的 `tool_call` JSON，再执行工具，再重新发起流式请求：

```java
public Flux<ChatResponse> stream(Prompt prompt) {
    return doStream(prompt)
        .bufferUntil(this::isCompleteToolCall)  // 聚合到工具调用完整
        .flatMap(chunk -> {
            if (containsCompleteToolCall(chunk)) {
                return executeToolsAndRestream(prompt, chunk);
            }
            return Flux.fromIterable(chunk);
        });
}
```


## 7. 结构化输出的实现

### 7.1 entity() 的工作原理

```java
// chatClient.prompt().user("...").call().entity(MyClass.class)
public <T> T entity(Class<T> type) {
    // 1. 在 Prompt 中添加格式化指令
    String schema = JsonSchemaGenerator.generateForInput(type);
    String formatInstruction = "请输出符合以下 JSON Schema 的结果：\n" + schema;

    // 2. 调用 LLM
    String rawOutput = call(addFormatInstruction(prompt, formatInstruction))
        .content();

    // 3. 解析 JSON
    return objectMapper.readValue(rawOutput, type);
}
```

代码里三步注释对应的数据变形（原图为一条单链流程图，三步顺序用表格承载全部信息）：

| 步骤 | 发生什么 | 数据形态变化 |
|------|---------|-------------|
| 1 | 反射读取目标类型的属性，生成 JSON Schema | `MyClass.class` → JSON Schema |
| 2 | 把 Schema 作为格式指令注入 Prompt，要求模型输出 JSON | Prompt（带格式指令）→ LLM 输出 JSON 文本 |
| 3 | 用 ObjectMapper 把 JSON 文本反序列化成目标类型 | JSON 文本 → `MyClass` 实例 |

Demo 2 探针里 `responseEntity(Answer.class)` 返回的 `Answer[subject=fake, score=42]`，走的就是这三步。`entity()` 的六重载签名、`EntityParamSpec` 可靠性开关（`useProviderStructuredOutput()`/`validateSchema()`）与失败时抛什么——想深入？→ [教程 05-SpringAI核心机制/06-结构化输出]。


## 8. 自定义扩展点（Demo 3：把零件装上 Demo 1 的链）

### 8.1 自定义 ChatModel

```java
// 文件：src/main/java/com/example/chatchain/MyCustomChatModel.java（Spring AI 2.0.0 实证签名）
package com.example.chatchain;

import java.util.List;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

@Component
public class MyCustomChatModel implements ChatModel {

    @Override
    public ChatResponse call(Prompt prompt) {
        // 自定义调用逻辑
        // 可以是本地模型、自定义协议、缓存优先等
        String result = myCustomCallLogic(prompt);
        return ChatResponse.builder()
            .generations(List.of(
                new Generation(new AssistantMessage(result))
            ))
            .build();
    }

    /** 自定义调用逻辑的示例桩：接本地模型/自定义协议时在这里换成真实实现 */
    private String myCustomCallLogic(Prompt prompt) {
        return "（自定义模型返回，示意）";
    }
}
```

只实现 `call(Prompt)` 就能编译——因为 §4.1 的规格表里其余方法全是 default。**装配警示（本机实测）**：`@Component` 把它注册成 Bean 后，容器里就有了两个 `ChatModel`（它 + 自动配置的 OpenAI 模型），自动配置的 `ChatClient.Builder` 会因无法决断而**启动失败**（`No qualifying bean of type 'ChatModel' ... expected single matching bean but found 2`）。三条出路：去掉 `@Component` 改手动构建 `ChatClient.create(new MyCustomChatModel())`；或按 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §2.2] 加 `@Primary`/注入处 `@Qualifier`；或参考 §2.3 的五参 builder 手工装配。

### 8.2 自定义 Advisor

Advisor 是更常用的扩展点——缓存就是经典场景。完整可抄版（原示例补齐了缓存载体与两个私有方法；`CallAdvisor` 接口就三个方法：`getName`/`getOrder`/`adviseCall`，缺一编译不过）：

```java
// 文件：src/main/java/com/example/chatchain/CachingAdvisor.java（Spring AI 2.0.0 实证签名）
package com.example.chatchain;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

@Component
public class CachingAdvisor implements CallAdvisor {

    // 缓存载体：demo 用内存 Map，生产换 Caffeine/Redis
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    @Override
    public String getName() {
        return getClass().getSimpleName();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE; // 最先执行
    }

    // 2.0.0 真实签名：adviseCall(请求, 链)——不是单参 before/after（那是 1.x 形态，
    // 本地 2.0.0 jar 编译不过；完整错误形态对照见 [教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §1.3]）
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String cacheKey = generateKey(request);
        String cached = cache.get(cacheKey);
        if (cached != null) {
            // 缓存命中：短路——不调 chain.nextCall，后续链（含模型调用）整体跳过
            return ChatClientResponse.builder()
                .chatResponse(buildCachedResponse(cached))
                .context("cache.hit", "true")
                .build();
        }
        // 未命中：放行到链上下一环，拿到响应后回填缓存
        ChatClientResponse response = chain.nextCall(request);
        cache.put(cacheKey, response.chatResponse().getResult().getOutput().getText());
        return response;
    }

    /** 缓存键：请求文本（示意；生产应加模型名与参数摘要，避免不同配置互串缓存） */
    private String generateKey(ChatClientRequest request) {
        return request.prompt().getInstructions().toString();
    }

    /** 用缓存文本重建最小 ChatResponse（不携带 Usage 等元数据） */
    private ChatResponse buildCachedResponse(String cached) {
        return ChatResponse.builder()
            .generations(List.of(new Generation(new AssistantMessage(cached))))
            .build();
    }
}
```

原示例里缓存命中分支的 `.context(request.context().put("cache.hit", "true"))` 是编不过的（`request.context()` 是 `Map<String,Object>`，`Map.put` 返回的是**旧值**不是 Map）——已改为 `Builder` 的双参重载 `.context("cache.hit", "true")`（javap 实证存在，[教程 05-SpringAI核心机制/03-Advisor执行链源码 §4] 有同一形态先例）。

**Demo 3 实测：缓存短路真的跳过了模型**。把 Advisor 挂上链（`ChatClient.builder(chatModel).defaultAdvisors(new CachingAdvisor()).build()`——`defaultAdvisors` 见 §2.3），对同一个问题连问两次，本地探针（Fake 模型计数）实测：

```text
两次相同提问 → 模型实际调用次数 = 1（应为 1）
第一次回答 = {"subject":"fake","score":42}
第二次回答（走缓存）= {"subject":"fake","score":42}
```

第二次提问模型调用计数没有增长——`adviseCall` 里的短路路径（不调 `chain.nextCall`）生效，§3 那句"不调用它就是短路"兑现成了可观测现象。


## 9. 调试技巧

### 9.1 开启调试日志

Demo 1 的 application.yml 已经用过这组键。完整参考：

```yaml
# application.yml
logging:
  level:
    org.springframework.ai: DEBUG
    org.springframework.ai.chat.client: TRACE
    org.springframework.ai.openai: TRACE
```

配置键参考（Spring Boot 通用 `logging.level.*` 前缀，值为日志级别）：

| 配置键 | 覆盖范围 | 建议级别 |
|--------|---------|---------|
| `logging.level.org.springframework.ai` | Spring AI 全部组件 | `DEBUG` |
| `logging.level.org.springframework.ai.chat.client` | ChatClient 装配与 Advisor 链 | `TRACE` |
| `logging.level.org.springframework.ai.openai` | OpenAI 模型 HTTP 交互 | `TRACE` |

### 9.2 请求/响应拦截

在链上挂一个计时 Advisor，比翻日志更快定位"慢在哪一站"（`CallAdvisor` 全接口见 §8.2，这里补齐 `getName`/`getOrder` 与 Logger——缺了编译不过）：

```java
// 文件：src/main/java/com/example/chatchain/ChatModelLoggingAdvisor.java（Spring AI 2.0.0 实证签名）
package com.example.chatchain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

@Component
public class ChatModelLoggingAdvisor implements CallAdvisor {

    private static final Logger log = LoggerFactory.getLogger(ChatModelLoggingAdvisor.class);

    @Override
    public String getName() {
        return getClass().getSimpleName();
    }

    @Override
    public int getOrder() {
        // 紧贴链尾，但必须"小于"链末端 ChatModelCallAdvisor 的 LOWEST_PRECEDENCE——
        // 平序会排到模型调用之后，永远轮不到执行（原因见本节末的排序坑）
        return Ordered.LOWEST_PRECEDENCE - 10;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request,
                                           CallAdvisorChain chain) {
        log.info("→ 请求：{}", request.prompt());
        long start = System.nanoTime();
        ChatClientResponse response = chain.nextCall(request);
        log.info("← 响应（{}ms）：{}",
            (System.nanoTime() - start) / 1_000_000,
            response.chatResponse());
        return response;
    }
}
```

挂链方式同 §8.2（`builder.defaultAdvisors(new ChatModelLoggingAdvisor()).build()`），发一次请求，控制台实测原文（本地探针，时间戳因环境而异）：

```text
12:49:57.124 [main] INFO com.example.chatchain.ChatModelLoggingAdvisor -- → 请求：Prompt{messages=[SystemMessage{textContent='你是一个简洁的助手', messageType=SYSTEM, metadata={messageType=SYSTEM}}, UserMessage{content='你好', metadata={messageType=USER}, messageType=USER}], modelOptions=org.springframework.ai.chat.prompt.DefaultChatOptions@94446f01}
12:49:57.128 [main] INFO com.example.chatchain.ChatModelLoggingAdvisor -- ← 响应（0ms）：ChatResponse [metadata={ id: , usage: org.springframework.ai.chat.metadata.EmptyUsage@f4168b8, rateLimit: org.springframework.ai.chat.metadata.EmptyRateLimit@3bd94634 }, generations=[Generation[assistantMessage=AssistantMessage [messageType=ASSISTANT, toolCalls=[], textContent={"subject":"fake","score":42}, metadata={messageType=ASSISTANT}], chatGenerationMetadata=DefaultChatGenerationMetadata[finishReason='null', filters=0, metadata=0]]]]
```

两行日志把 §1.1 站表里"3 站进、6 站出"的形态打在了控制台上：进站时整个 `Prompt`（system/user 已拼好）、出站时完整 `ChatResponse`（含 Usage/finishReason，够 §4.4 分诊）。

**一个刚踩出来的排序坑（本地探针实测）**：`getOrder()` 若返回 `Ordered.LOWEST_PRECEDENCE`（`Integer.MAX_VALUE`），日志**一条都不会出现**——链末端 `ChatModelCallAdvisor` 的 order 也是 `LOWEST_PRECEDENCE`（sources 实证），链装配是"压栈后稳定排序"，平序时模型调用 Advisor 排在前面，你的 Advisor 被排到模型调用**之后**，而模型 Advisor 返回后不再调 `chain.nextCall()`，排它后面的 Advisor 永远轮不到执行。改成 `LOWEST_PRECEDENCE - 10` 这类"紧贴但不平序"的值立即恢复。这也解释了 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §2.1] 里 `SimpleLoggerAdvisor` 用 `Integer.MAX_VALUE - 10` 的原因——就是为了避开这个平序。


## 10. 企业级应用场景

> **本节做什么**：前文回答了"一次调用在链上每一站发生了什么"；本节回答"这些链路知识在企业里谁靠它吃饭、卡在哪、靠本篇哪个技术点接住"。§1.1 的八站站表是判断题（一次调用怎么走），本节是现场题（哪段慢了、发了什么、断在哪）——读完你应该能对任何线上问题脱口说出"先看链的哪一段"。

### 10.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI 应用平台·性能排障 | 线上偶发慢响应，工单说"机器人卡了"，值班要几分钟内答"慢在哪" | 只有一个整链总耗时——模型推理、网络往返、SDK 重试、Advisor 处理全糊在一起 | 分段计时 Advisor 一外一内挂链（§9.2）：外圈量整链、内圈量模型段，差值 = 链上其他环节（§10.2 场景一） |
| 金融/医疗·成本归因 | 财务按业务线/租户摊模型账单，账单只对得上总额 | 分不清哪个环节多调了模型——缓存命中算不算、响应规格被消费两次会不会多发 | §1.3 一次性语义（消费一次发一次）+ §8.2 缓存短路实测：调用次数可数、可归因（细账 → [教程 11-企业级架构主干/08-成本治理与Token计量]） |
| 平台工程·AI 网关 | 全公司业务线共用一个 AI 接入层，审计/限流/降级要统一挂 | 想统一注入横切能力，又不许改各业务线的调用代码 | Advisor 是链上唯一正式扩展点（§3）：网关侧 `defaultAdvisors` 装一次全业务生效（§2.3） |
| 合规审计·对话留痕 | 监管要求 AI 对外服务"问了什么、答了什么"逐条可查 | 自己写拦截容易漏道（同步/流式/工具/结构化各一条出口） | 官方观测日志键 `log-prompt`/`log-completion`（§9.1）：框架在模型调用段把完整内容打进日志（§10.2 场景二） |
| 灰度发布·新旧链路对比 | 新模型/新 Prompt 灰 5% 流量，要对比新旧版本的链路表现 | 埋点混在一起分不出新旧版本，链上行为差异不可见 | 埋点 Advisor 按版本打标（§8.2 形态）；灰度方法与指标 → [教程 11-企业级架构主干/10-灰度发布与版本管理] |
| 供应商迁移·切换排障 | 从 OpenAI 迁 DeepSeek/私有网关，切换当晚偶发失败 | 异常文案五花八门，分不清代码错、配置错、网络错 | §4.4 按阶段分诊表：先看异常从链的哪一段抛出（§10.2 场景三演练） |
| 流式产品·断流排查 | 逐字输出的页面偶发"打到一半停了" | 不知道是 SSE 帧问题、工具聚合还是超时掐断 | §4.3 的两笔超时账：默认 60s 是整条流上限（request timeout），长回答必须显式调大 |
| 多模型路由 | 不同任务走不同模型（便宜模型先答、贵模型兜底） | 以为模型绑死在调用处，换模型要改业务代码 | ChatModel 是接口（§4.1 规格表）：多实现可换，§8.1 自定义模型实测挂得上 |
| 自建推理/本地部署 | 接 vLLM/Ollama 自建端点或私有协议模型 | 自动装配只有标准 OpenAI 兼容端点 | 自定义 ChatModel 只实现 `call(Prompt)`（§8.1）：其余方法全是 default 免实现 |
| 工具型 Agent·循环失控 | Agent 反复调工具不收敛，token 烧穿预算 | 不知道循环在哪跑、上限在哪控制 | §5 工具调用循环（2.0.0 真实归属是链末端 `ToolCallingAdvisor`，07 篇实证） |
| 教学/团队 onboarding | 新人接手 AI 服务，读不懂那条链式调用背后发生了什么 | 没有一张"从调用到 HTTP"的地图，只能逐行猜 | 本篇就是导读地图：§1.1 八站站表 + 四阶段拆解（§2-§7） |
| 平台组件·封装公共 SDK | 平台组把 ChatClient 包成公司公共 starter/工具类 | 返回的响应规格被下游消费两次，偶发 `No CallAdvisors` | §1.3 一次性游标语义：封装方法内部消费完再返回业务值/record |

> 共同判据一眼看穿：上表每一行的第一问都是同一个——"**它在链的哪一段？**"。三件套回答它：§1.1 站表（链上一共几段）、§4.4 分诊表（异常从哪段抛出归哪类）、§9.2 分段计时（每段实际花多久）。

### 10.2 重点场景 × 基础 demo：照抄就能跑

三个最常见的排障/审计现场，每个配一个**基础 demo**——不是项目级代码，是"一个小工程 + 几个小类 + 一条 curl"的最小实践件。三个场景共用一个工程，骨架在场景一建好。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test41`、启动类 `ApplicationTest41`、路由前缀 `/test41/**`、profile 名与配置文件名 `application-test41.yaml` 逐字一致；工程号本身可以换（本篇 = **test41**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。本篇 demo 会**真实调用模型**（DeepSeek 兼容端点）：仓库工程由根目录 `application.yaml` 的 `spring.config.import` 自动读 `.env` 拿到 `${DEEPSEEK_API_KEY}`；独立工程则先 `export DEEPSEEK_API_KEY=...` 再启动。模型自然语言内容每次生成不同——凡涉及回答文本的预期输出，以实际返回为准。

demo 骨架目录树（三个场景共用这一个工程）：

```text
src/main/java/test/test41/
├── ApplicationTest41.java             # 启动类：挂 profile test41（下面给出全文）
├── TimingAdvisor.java                 # 计时 Advisor：场景一/三共用（下面给出全文）
└── controller/
    ├── ChainTimingController.java     # 场景一：链路分段耗时观测（下面给出全文）
    ├── LogObserveController.java      # 场景二：观测日志排障（下面给出全文）
    └── ChainLocateController.java     # 场景三：链上问题定位演练（下面给出全文）
src/main/resources/
└── application-test41.yaml            # profile 配置：模型连接 + 观测开关 + exclude 清单（下面给出全文）
```

**场景一：链路分段耗时观测——"慢"必须先拆成"哪段慢"才谈得上优化**

- **业务现场**：AI 应用平台 P99 抖动，工单涌进来，值班工程师要在几分钟内回答"慢在哪一段"。
- **痛点**：整链耗时只有一个总数字——模型推理、网络往返、SDK 重试、Advisor 处理全糊在一起，优化无从下手。
- **落点**：§9.2 的计时 Advisor 挂两个实例——外圈（`HIGHEST_PRECEDENCE`，最先执行）量整链、内圈（`LOWEST_PRECEDENCE - 10`，紧贴链尾）量模型段；两个数一减，差值就是链上其他环节的开销。链上一共几段，§1.1 站表对账。
- **设计要点**：内圈 order 千万不能写 `LOWEST_PRECEDENCE`——平序会被排到模型调用之后永远不执行（§9.2 实测坑）；阻塞的 `call()` 调用要挪到 `boundedElastic` 池，不许占 EventLoop。

启动类全文：

```java
// test/test41/ApplicationTest41.java —— 启动类：profile 与配置文件名逐字自洽
package test.test41;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05-SpringAI核心机制/01-ChatClient执行链源码 · 企业级场景基础 demo
 * 场景一 链路分段耗时观测 / 场景二 观测日志排障 / 场景三 链上问题定位演练
 */
@SpringBootApplication
public class ApplicationTest41 {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest41.class);
        application.setAdditionalProfiles("test41");   // 挂上 application-test41.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test41.yaml`（全文照抄；exclude 清单 = 把本 demo 用不到的自动配置关掉——工程所在仓库若带 JDBC/Redis/Security 等依赖，缺它们的配置会卡启动、Security 还会把 curl 挡成 401；demo 用到的 OpenAI 对话自动配置保留不排）：

```yaml
# application-test41.yaml —— 01 篇场景 demo 全部配置：
# 模型连接三要素 + 观测日志开关 + 无关自动配置排除
server:
  port: 8081                                  # 单机同时只跑一个 demo 工程的约定端口
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com      # DeepSeek 兼容端点（OpenAI 兼容协议）
      api-key: ${DEEPSEEK_API_KEY}            # 密钥走环境变量，禁止硬编码；未设置时启动即报占位符解析错误
      chat:
        model: deepseek-chat                  # 对话模型名
    chat:
      observations:
        log-prompt: true                      # 场景二：把发给模型的完整 Prompt 内容打进日志（INFO 级）
        log-completion: true                  # 场景二：把模型返回的完整内容打进日志（INFO 级）
  autoconfigure:
    exclude:                                  # 关掉本 demo 用不到的自动配置——不排除时 JDBC/Redis/Security 会在缺配置时卡启动或拦截请求
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

计时 Advisor 全文（场景一/三共用）：

```java
// test/test41/TimingAdvisor.java —— 计时 Advisor：进站/出站各打一行，量"这一环包住的段"
package test.test41;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.core.Ordered;

/**
 * 链路计时 Advisor：进站/出站各打一行，把"这一环包住的段"的耗时打在控制台。
 * 同一个类挂两个实例：外圈（order 最小、最先执行）量整条链，内圈（紧贴链尾）量模型调用段，
 * 两个数一减 = 链上其他环节（Advisor 本身、请求装配）的耗时——分段观测就是这么做的。
 */
public class TimingAdvisor implements CallAdvisor {

    private final String label;   // 进站/出站行的前缀，两个实例各一个名字，控制台按它分段
    private final int order;      // 决定挂在链上的位置：数字越小越靠外层（越先进站、最后出站）

    public TimingAdvisor(String label, int order) {
        this.label = label;
        this.order = order;
    }

    // 链上每个 Advisor 都要有名字（链装配与排障日志靠它辨认 Advisor）
    @Override
    public String getName() {
        return "Timing-" + label;
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        System.out.println("[" + label + "] 进站");
        long start = System.nanoTime();   // 纳秒计时，换算成毫秒打印
        // 放行：把请求交给链上下一环（一路走到链尾的模型调用），拿到响应再回来
        ChatClientResponse response = chain.nextCall(request);
        System.out.println("[" + label + "] 出站 本段耗时 = " + (System.nanoTime() - start) / 1_000_000 + " ms");
        return response;
    }
}
```

场景一 controller 全文：

```java
// test/test41/controller/ChainTimingController.java —— 两个计时环一外一内挂上同一条链
package test.test41.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test41.TimingAdvisor;

/**
 * 场景一：链路分段耗时观测——两个计时 Advisor 一外一内挂上同一条链，
 * 控制台四行打印把"整链耗时 vs 模型段耗时"拆开看，两数相减就是链上其他环节的开销。
 */
@RestController
@RequestMapping("/test41/timing")
public class ChainTimingController {

    public final ChatClient chatClient;   // 构造注入后整条链就定型：好端点模型 + 内外两个计时环

    public ChainTimingController(ChatClient.Builder builder) {
        // 自动装配的 Builder 自带 DeepSeek 模型；defaultAdvisors 追加的两个 Advisor 每次请求都生效
        this.chatClient = builder
                .defaultAdvisors(
                        // 外圈：order 最小 → 最先进站最后出站，量的是整条执行链（含链上所有环节）
                        new TimingAdvisor("外圈·整链", Ordered.HIGHEST_PRECEDENCE),
                        // 内圈：紧贴链尾（但不与链末端平序——平序会被排到模型调用之后永不执行，见 §9.2）
                        new TimingAdvisor("内圈·模型段", Ordered.LOWEST_PRECEDENCE - 10))
                .build();
    }

    @GetMapping("/observe")
    public Mono<String> observe(@RequestParam(defaultValue = "用一句话介绍你自己") String q) {
        // call().content() 是阻塞调用——WebFlux 铁律不许占 EventLoop 线程，挪到 boundedElastic 弹性池执行
        return Mono.fromCallable(() -> chatClient.prompt().user(q).call().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**：启动 `ApplicationTest41`（控制台见 `Started ApplicationTest41` 即成功），然后：

```bash
curl "http://localhost:8081/test41/timing/observe"
```

响应体是模型回答（自然语言内容每次生成不同，以实际返回为准；本机实测一句自我介绍）。**控制台四行才是本场景的主角**（进站/出站结构确定；耗时数值因网络与模型而异——本机实测原文）：

```text
[外圈·整链] 进站
[内圈·模型段] 进站
[内圈·模型段] 出站 本段耗时 = 2850 ms
[外圈·整链] 出站 本段耗时 = 2851 ms
```

读数：外圈 − 内圈 ≈ 1 ms——本次调用几乎全部耗时在模型段，链上其他环节近乎零开销。哪天外圈比内圈大出几百毫秒，差距就在链上其他环节（比如你挂的那个做 RAG 检索的 Advisor），这就把"慢"定位到了段。

**场景二：观测日志排障——监管要留痕时，先知道框架把内容放在哪个出口**

- **业务现场**：金融/医疗客服的 AI 回答要按监管要求留痕——用户问了什么、AI 答了什么，逐条可查。
- **痛点**：自己写拦截代码容易漏道（同步/流式/工具/结构化各一条出口），而且未必知道框架有现成出口。
- **落点**：§9.1 调试日志的"官方内容出口"——`spring.ai.chat.observations.log-prompt` / `log-completion` 两个键。打开后框架在**模型调用段**（§1.1 站表第 4-5 站）把完整请求与响应打进 INFO 日志；内容只进日志、不进监控 span——监控链路上看不到正文，泄露面天然收窄。
- **设计要点**：这组键一打开，**启动时就有两条隐私告警 WARN**——功能即风险：审计合规用它是刚需，平时常开是隐私与存储负担，生产建议只在排障/审计窗口临时打开。

场景二 controller 全文（裸链——不挂任何自定义 Advisor，日志里看到的全部内容都来自框架自身）：

```java
// test/test41/controller/LogObserveController.java —— 裸链一次调用，观测日志由 yaml 两个键触发
package test.test41.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景二：观测日志排障——yaml 开 log-prompt/log-completion 两个键后，
 * 框架在模型调用段把完整请求/响应内容打进日志，一条 curl 对照"链上到底发了什么、回了什么"。
 */
@RestController
@RequestMapping("/test41/log")
public class LogObserveController {

    public final ChatClient chatClient;

    public LogObserveController(ChatClient.Builder builder) {
        // 不挂任何自定义 Advisor——裸链，日志里看到的全部内容都来自框架自身，无额外加工
        this.chatClient = builder.build();
    }

    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam(defaultValue = "用两个字回答：你好") String q) {
        return Mono.fromCallable(() -> chatClient.prompt().user(q).call().content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

观测开关在骨架 yaml 里已经给出（`spring.ai.chat.observations` 两行）。✅ **跑一下**：启动工程后：

```bash
curl "http://localhost:8081/test41/log/chat"
```

响应体是模型回答（本机实测两字："你好"；以实际返回为准）。控制台两处取证：

① **启动时**的两条 WARN 隐私告警（本机实测原文，时间戳与 PID 因环境而异）：

```text
2026-11-10T21:29:05.564+08:00  WARN 54951 --- [           main] m.c.o.a.ChatObservationAutoConfiguration : You have enabled logging out the prompt content with the risk of exposing sensitive or private information. Please, be careful!
2026-11-10T21:29:05.564+08:00  WARN 54951 --- [           main] m.c.o.a.ChatObservationAutoConfiguration : You have enabled logging out the completion content with the risk of exposing sensitive or private information. Please, be careful!
```

② **调用后**的两条 INFO——完整请求与完整响应（本机实测原文；方括号里是本次实测的请求文本与回答，内容以实际为准；时间戳/线程名/logger 名缩写因环境而异）：

```text
2026-11-10T21:29:41.900+08:00  INFO 54951 --- [oundedElastic-1] .o.ChatModelCompletionObservationHandler : Chat Model Completion:
["你好"]
2026-11-10T21:29:41.901+08:00  INFO 54951 --- [oundedElastic-1] ChatModelPromptContentObservationHandler : Chat Model Prompt Content:
["用两个字回答：你好"]
```

两行合起来就是模型调用段的完整留痕："发了什么、回了什么"，对账监管留痕要求正合适。观测日志只是内容出口之一——指标/trace 级观测体系 → [教程 11-企业级架构主干/03-全链路可观测性]，工具执行的专项审计 → [教程 11-企业级架构主干/04-工具执行可观测与审计]。

**场景三：链上问题定位演练——异常从哪一段抛出，比异常文案本身更像证据**

- **业务现场**：供应商迁移/网关切换当晚，上游端点配置错了，值班要立刻回答"断在哪一层"。
- **痛点**：异常文案五花八门，分不清是业务代码错、配置错还是网络错；盲目重试只会更乱。
- **落点**：§4.4 分诊表的实操化——挂上场景一同款计时 Advisor，另建一个指向**不可达端点**（`http://127.0.0.1:9`）的模型实例，看"进站行打了两条、出站行一条没出"。
- **设计要点**：连接三要素（baseUrl/apiKey）只在模型 `build()` 时固化（§2.3、§4.3）——换端点必须**另建模型实例**，请求级 options 改 baseUrl 是静默无效的；SDK 对连接类失败默认退避重试 3 次（§4.4 表 `maxRetries=3`），所以这条错误要等约 3 秒才浮出来——这 3 秒本身就是"卡在模型段"的证据；异常要翻译成定位报告回给 curl，终端与日志同时可查。

场景三 controller 全文：

```java
// test/test41/controller/ChainLocateController.java —— 不可达端点 + 计时环，把"断在哪一段"变成肉眼可见
package test.test41.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test41.TimingAdvisor;

/**
 * 场景三：链上问题定位演练——单独建一个指向"不可达端点"的模型实例，挂上同款计时 Advisor，
 * 看进站行打了两条、出站行一条没出，把"请求卡在哪一段"从猜变成肉眼可见。
 */
@RestController
@RequestMapping("/test41/locate")
public class ChainLocateController {

    /** 定位报告：断在哪一段、什么异常、控制台证据是什么、断之前整体走了多久——直接回给 curl */
    public record LocateReport(String brokenStage, String exceptionClass, String evidence, long costMs) {}

    public final ChatClient brokenClient;

    public ChainLocateController() {
        // 连接三要素（baseUrl/apiKey）只在模型 build() 时固化——换端点必须另建模型实例，
        // 请求级 options 里改 baseUrl 是静默无效的（§2.3/§4.3）。端口 9 无服务监听 → 连接被拒。
        OpenAiChatModel brokenModel = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl("http://127.0.0.1:9")
                        .apiKey("${DEEPSEEK_API_KEY}")   // 连接发不出去，key 只用于通过装配校验
                        .model("deepseek-chat")
                        .build())
                .build();
        // ChatClient.builder 直接挂自定义模型——不经自动装配（那里只有指向好端点的模型）
        this.brokenClient = ChatClient.builder(brokenModel)
                .defaultAdvisors(
                        new TimingAdvisor("外圈·整链", Ordered.HIGHEST_PRECEDENCE),
                        new TimingAdvisor("内圈·模型段", Ordered.LOWEST_PRECEDENCE - 10))
                .build();
    }

    @GetMapping("/broken")
    public Mono<LocateReport> broken() {
        return Mono.fromCallable(this::callBroken)
                .subscribeOn(Schedulers.boundedElastic())
                // 定位演练里"出错"就是预期结果：把异常翻译成定位报告，而不是 500 白屏
                .onErrorResume(e -> Mono.just(toReport(e)));
    }

    private LocateReport callBroken() {
        long start = System.nanoTime();
        try {
            // 正常链路上这行拿到回答；端点不可达时，异常从链尾模型段穿链而上在这里抛出
            String answer = brokenClient.prompt().user("你好").call().content();
            return new LocateReport("（居然调通了？端点应是不可达的）", "无", answer,
                    (System.nanoTime() - start) / 1_000_000);
        } catch (RuntimeException e) {
            // 证据在控制台：进站行打了两条、出站行一条没打 → 断点在链尾模型段
            return new LocateReport("链尾·模型调用段", e.getClass().getName(),
                    "控制台：两条进站行已打、出站行一条未打 → 卡在链尾模型调用段",
                    (System.nanoTime() - start) / 1_000_000);
        }
    }

    private LocateReport toReport(Throwable e) {
        // callBroken 已把异常翻译成报告；兜住订阅/调度层的意外错误，防止演练本身翻车
        return new LocateReport("订阅/调度层", e.getClass().getName(), e.getMessage(), -1);
    }
}
```

✅ **跑一下**：

```bash
curl "http://localhost:8081/test41/locate/broken"
```

控制台（**完全确定**——两条进站行打了，出站行一条没出，每轮如此）：

```text
[外圈·整链] 进站
[内圈·模型段] 进站
```

响应体（本机实测原文；`costMs` 因环境在 3 秒上下浮动，其余字段逐字一致）：

```json
{"brokenStage":"链尾·模型调用段","exceptionClass":"com.openai.errors.OpenAIIoException","evidence":"控制台：两条进站行已打、出站行一条未打 → 卡在链尾模型调用段","costMs":2987}
```

读数：两个 Advisor 都活着（进站 ×2）但都没走到出站 → 异常从内圈包住的**模型段**抛出；对照 §4.4 分诊表，`OpenAIIoException` 归"传输/供应商"家族——不是业务代码的错，是端点不可达。和 §1.1 站表合起来读：链走完了前 3 站，死在第 4 站门口。

❓ **一问自查**：① 场景一实测外圈 2851ms、内圈 2850ms，差值 1ms 说明什么？（链上其他环节近乎零开销，耗时几乎全在模型段；若挂了 RAG 检索类 Advisor，差值会立刻显形。）② 场景三为什么另建模型实例，而不是在请求级 options 里改 baseUrl？（连接三要素只在模型 `build()` 时固化，请求级改 baseUrl 静默无效——§2.3/§4.3。）③ 场景二启动时的两条 WARN 提醒这组键的什么属性？（会把完整请求/响应写进日志——对审计是功能、对常开是隐私与存储风险，只在排障/审计窗口临时开。）

## 11. 总结

ChatClient 的源码揭示了 Spring AI 的设计哲学——**分层、管道、可插拔**：

1. **Builder 模式装配 Prompt**——流畅 API 背后是 Prompt 对象的逐步构建。
2. **Advisor 链是核心扩展点**——安全、日志、缓存、RAG 都通过 Advisor 注入。
3. **ChatModel 是可替换的**——OpenAI/Claude/Ollama/自定义实现同一接口。
4. **Tool Calling 是自动循环，但循环不在 ChatModel 里**——2.0.0 由链末端的 `ToolCallingAdvisor` 负责"调模型 → 执行工具 → 带着结果再调模型"，ChatModel 只做单程调用（§5 的归属修正）。
5. **流式模式有额外的聚合逻辑**——分散在多个 chunk 中的 `tool_call` 需要先聚合。
6. **响应规格是一次性的**——Demo 2 亲手触发过：第二次消费抛 `No CallAdvisors available to execute`，不重发请求（§1.3）。

理解这些内部机制，才能在需要时正确扩展 ChatClient——例如添加自定义缓存、多模型路由、或特殊的工具调用策略（§8-§9 的 Demo 3 已把缓存与日志两个扩展跑通）。

### 合上书自测

1. ChatClient 执行链分哪四个阶段？`.call()` 之后的响应规格对象叫什么、`stream()` 之后的叫什么？
2. 链式 API 里 `.tools(obj)` 按 `instanceof` 分派哪几种参数类型？已废弃的 `.toolCallbacks(cb)` 与它是什么关系、为什么 3.0.0 要移除？两条道最终汇流到哪里？
3. `entity(Class)` 六重载在 `StreamResponseSpec` 上找得到吗？`stream()` 侧一共有几个出口方法？
4. 真实 `ChatModel` 接口的 `stream(Prompt)` 是 abstract 还是 default？不覆写它会发生什么？
5. `StTemplateRenderer.Builder` 配置模板定界符的两个真实方法名是什么？默认定界符是哪一对字符？
6. `call()` 返回时模型请求发出去了吗？对同一个 `CallResponseSpec` 连续调 `content()` 与 `chatResponse()` 会发生什么——第二次是重发请求还是抛异常？（§1.3）
7. `ChatClient.Builder.build()` 会冻结默认配置吗？构建后继续改 Builder，已构建的客户端会怎样？要一份不受影响的基线该用哪个方法？（§2.3、§2.4）
8. Spring AI 的 `timeout` 默认值是多少、映射到 SDK 的哪个超时字段？60 秒的超时对一条超过 60 秒的流式回答意味着什么？（§4.3）
9. 自定义 Advisor 的 `getOrder()` 返回 `Ordered.LOWEST_PRECEDENCE` 会发生什么？00 篇的 `SimpleLoggerAdvisor` 为什么用 `Integer.MAX_VALUE - 10`？（§9.2）

下一篇我们将更深入地分析 Advisor 执行链的拦截原理。
