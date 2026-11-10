# ChatClient 企业级全量样例

> **定位**：以 Spring AI 官方参考文档（Chat Client API 与 Prompts 两章，与本地锁定的 2.0.0 版本对齐）为纲，把官网每一个样例都升级为**企业级全量写法**——从零到可运行、含完整 import、一行不缺。覆盖：创建与装配（单模型/多模型/多端点）、响应解包全家桶（`call()` 六类返回值 + `stream()` 三类返回值）、System/User 全量写法与 message metadata、PromptTemplate 全量（含 List/Map 嵌套渲染与自定义分隔符）、运行时 ChatOptions 动态覆盖、多媒体 Resource 注入、多 Advisor 组合、流式+结构化组合、`mutate()` 派生多租户 client、异常谱系与降级。每一个 API 都经过本地 jar 反编译实证（javap），官网文档与本地 2.0.0 不一致的写法全部标注。读完这一篇，官网参考文档里的每一个片段你都能落成生产代码。§6.6 另补齐 ChatOptions 全参矩阵、三种设置时机的合并真相与供应商专有字段的可移植边界。
>
> **读者画像**：已掌握 ChatClient 基本用法的中高级 Java 开发者；正在把 demo 级 ChatClient 代码升级为带观测、多租户、成本控制、降级的读者；需要一份"官网样例 → 生产代码"对照手册的架构师。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型](../00-Agent基础与核心/02-ChatClient与对话模型.md)（ChatClient 基础概念）；Advisor 机制详解见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2]（`entity()` 的原理在本夹 [教程 05-SpringAI核心机制/06-结构化输出]，是本篇后文——先往下读，卡住再回看）。
>
> **三条阅读路径**（97K 字符的手册型篇目，按需进入）：**① 快速查 API**——直接跳 §2-§6 的规格表；**② 完整顺读**——按序通读（§6.5 ChatModel 层与 §11.4 内置重试是 2.0.0 真实形态的关键校正，别跳）；**③ 只看差异**——跳 §14（官网文档 vs 本地 2.0.0 jar 实证差异清单）。


## 1. 这一篇解决什么问题

### 1.1 官网样例与生产代码之间的三个断层

先看一个翻车现场：官网"两个 ChatClient Bean"样例（§2.2 有全量代码）原样抄进工程，注入点写 `@Autowired ChatClient`，应用启动直接失败——容器启动期抛（预期异常文本）：

> `NoUniqueBeanDefinitionException: expected a single bean but found 2: defaultChatClient, customChatClient`

官网页面能跑、进工程就炸。为什么会炸、怎么治理，正是本篇的内容——先把三个断层点名。
Spring AI 官方参考文档的 Chat Client API 一章质量很高，但直接照抄到企业项目会踩三个断层：

1. **片段化**：官网样例多为三五行片段，没有 import、没有异常处理、没有资源管理，甚至没有 `@Primary`/`@Qualifier` 这类多 Bean 场景的必需注解——比如官网的"两个 ChatClient Bean"样例直接注入会启动失败。
2. **缺失企业关注点**：官网不讲成本计量、租户隔离、降级链、审计 metadata、多环境配置——这些恰恰是生产 Agent 系统的主战场。
3. **文档版本漂移**：`docs.spring.io` 上不带版本号的 reference 页面始终指向最新 `main` 分支，其中部分 API（如 `defaultOptions` 的参数类型、ChatMemory 官方仓库列表）与本地锁定的 2.0.0 jar **并不一致**。本项目 API 真实性铁律 0 要求一切以本地 jar 反编译为准——本文所有 API 均已通过 `javap` 对本地 `spring-ai-client-chat-2.0.0.jar`、`spring-ai-model-2.0.0.jar` 等 6 个 jar 实证，冲突点集中在 §14 列出。

### 1.2 本篇与兄弟篇的分工

| 主题 | 在哪里讲透 | 本篇怎么处理 |
|------|-----------|-------------|
| ChatClient 是什么、三种消息、流式原理 | [教程 00-Agent基础与核心/02-ChatClient与对话模型] | 概念从简，样例全量 |
| Advisor 洋葱模型、Order、自定义 Advisor | [教程 05-SpringAI核心机制/02-Advisor链与拦截器] | 只讲组合与治理 |
| 结构化输出原理、BeanOutputConverter 底层 | [教程 05-SpringAI核心机制/06-结构化输出] | 只讲流式组合与可靠性开关 |
| SSE 断线重连、前端对接 | [教程 05-SpringAI核心机制/08-SSE流式通信 §4] | 不展开 |
| 工具 `@Tool` 定义与 ToolCallingManager | [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager] | 只讲 ChatClient 侧的注册与自动装配治理 |

### 1.3 本篇的动手地图：从哪个 Demo 开始

本篇的推进路线：每一章拿官网的一段样例，先指出它在企业环境的问题，再给出全量改造版。

先说本篇的预期现象口径，全书统一：**凡标注「本机实测」的输出为 2026-11-07 在 Spring Boot 4.1.0 + Spring AI 2.0.0 上跑出的原文；凡标注「格式预期」的输出是形态示意**——键名/格式由代码定死，文本内容因模型与参数而异。动手入口集中在下面这张地图，每个 Demo 只做一件事，看完现象再收知识：

| 动手入口 | 做什么 | 你会看到什么 | 带出的知识 |
|---------|--------|-------------|-----------|
| **Demo 1（§2）** | 空目录建工程，跑通第一次对话 | 应用启动行、`curl /ai` 拿到模型回答；无 key 时的真实失败形态（本机实测） | 装配三件套（pom/启动类/yml）、自动配置 Builder、密钥环境变量 |
| **Demo 2（§3）** | 一个端点把 `call()` 六类返回值各调一遍 | 一份 JSON 报告并排看到文本、Usage、Advisor 上下文、record 实体 | 响应解包全家桶、成本计量的数据来源 |
| §4–§5 各样例 | System/User 全量写法、模板体系 | Resource 化 System Prompt、JSON 撞花括号的真实异常（本机实测） | 消息与模板全家族 |
| §6–§8 各样例 | 运行时调参、多媒体、Advisor 组合 | 同一 Client 两种温度、工单截图审核、敏感词拦截固定文案 | Options 合并真相（§6.6）、媒体注入、Advisor 治理 |
| §9–§12 各样例 | 流式组合、租户派生、降级、总装 | 流式帧与聚合审计、租户 Client 工厂、主备切换日志 | 流式出口、mutate 派生、异常谱系 |
| §14 差异清单 | 查表（无动手环节） | —— | 官网 vs 本地 2.0.0 jar 的实证差异 |
| §16 企业级场景 | 四个行业落地形态 × test40 自包含 demo（租户派生/模型路由/模板文案/降级出口） | 四条照抄即跑的 curl（场景四输出逐字确定） | 场景选型速查 + §10/§6/§5/§11 四件工具的动手组合 |

原「改造全景图」的信息并入本表：官网样例的四个板块（创建装配 / 响应解包 / 默认值与模板 / 流式与 Advisor）散布在上表各行；企业环境的三个断层——缺工程完整性与 Bean 治理由 Demo 1 补、缺观测/成本/租户/降级由 §3.2/§8/§9/§11 补、API 签名漂移由 §14 收口。


## 2. ChatClient 的创建与装配

对应官网 *Creating a ChatClient* 一节。官网给了四种姿势：自动配置 Builder、单模型多 ChatClient、多模型类型、多 OpenAI 兼容端点。逐一升级。

动手之前先把工程立起来——Demo 1 从空目录建出**全篇共用的 chatclient-demo 工程**，官网第一个样例（Controller 直接持有 ChatClient）就是起步包里能跑的形态，后面四种姿势的治理改造全部落在这个工程上。

### Demo 1：从零建工程——空目录到第一次对话

Demo 1 的目标小到不能再小：**空目录起步，把 Spring 应用连上 DeepSeek 兼容端点，curl 一次拿到模型回答**。先不谈装配治理——先把"能跑"做实，后面每章的企业级类都往这个工程里加。

**假设你手里就是一个空目录**。工程一共四个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
chatclient-demo/
├── pom.xml                                # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/agent/
    │   ├── ChatClientDemoApplication.java # 启动类：Spring Boot 应用的入口
    │   └── AiController.java              # 第一个对话端点：官网样例的完整可编译版
    └── resources/
        └── application.yml                # 配置文件：模型连接三要素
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
    <artifactId>chatclient-demo</artifactId>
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

**② 启动类全文**（`src/main/java/com/example/agent/ChatClientDemoApplication.java`）：

```java
package com.example.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ChatClientDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(ChatClientDemoApplication.class, args);
    }
}
```

**③ 第一个对话端点全文**（`src/main/java/com/example/agent/AiController.java`）——这就是官网 *Creating a ChatClient* 第一节 `MyController` 样例的完整可编译版，官网片段缺的 import、构造器、默认参数这里全补齐：

```java
package com.example.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AiController {

    private final ChatClient chatClient;

    // 注入自动配置的 Builder，构造时 build() 出本工程唯一的 ChatClient（§2.1 会把这个装配挪进配置类）
    public AiController(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    @GetMapping("/ai")
    public String generation(@RequestParam(defaultValue = "用一句话介绍你自己") String userInput) {
        return this.chatClient.prompt().user(userInput).call().content();
    }
}
```

**④ application.yml 全文**（`src/main/resources/application.yml`）——连接三要素；密钥一律环境变量占位，禁止硬编码：

```yaml
spring:
  application:
    name: chatclient-demo               # 应用名：日志与运维标识
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}      # 密钥走环境变量，禁止硬编码
      base-url: https://api.deepseek.com # DeepSeek 兼容端点（OpenAI 兼容协议）
      chat:
        model: deepseek-chat            # 2.0.0 配置键直接是 chat.model（javap 实证）
```

**跑起来**：`mvn spring-boot:run`。预期现象分三段，启动与失败两段为本机实测原文（2026-11-07，Spring Boot 4.1.0 + Spring AI 2.0.0）：

1. **启动成功行**（时间戳与 PID 因环境而异）：

```text
2026-11-07T19:15:59.370+08:00  INFO 36173 --- [chatclient-demo] [           main] c.e.agent.ChatClientDemoApplication      : Started ChatClientDemoApplication in 0.766 seconds (process running for 0.893)
```

2. **curl 一次对话**（另开终端；key 有效时回答内容因模型而异——格式预期）：

```bash
curl "http://localhost:8080/ai"
```

```text
你好！我是一个 AI 助手，很高兴为你服务，有什么可以帮你的吗？
```

3. **失败排查**：`${DEEPSEEK_API_KEY}` 未设置时——**应用照常启动，不会提前报错**（本机实测，很多人被"启动没报错"骗过）；等到第一次 curl 才拿到 500，应用日志里的真实异常：

```text
com.openai.errors.UnauthorizedException: 401: Authentication Fails, Your api key: ****KEY} is invalid (request_id: d35a4b43-4d57-44c0-9b0a-f713c50a514e)
```

注意打码串 `****KEY}`：占位符字符串 `${DEEPSEEK_API_KEY}` 被原样当成 key 发了出去（DeepSeek 端脱敏只留了尾巴）——所以"没配 key"的症状不在启动期、在调用期。把真实 key `export DEEPSEEK_API_KEY=...` 后重启即可。

跑通之后，官网片段到工程之间的"完整性缺口"（pom/启动类/配置）你已经亲手补过一遍了。下面进入装配治理的正题。

### 2.1 自动配置注入（官网样例 → 企业级）

官网原样例（片段；它的完整可编译版就是 Demo 1 刚抄过的 AiController）：

```java
@RestController
class MyController {
    private final ChatClient chatClient;
    public MyController(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }
    @GetMapping("/ai")
    String generation(String userInput) {
        return this.chatClient.prompt().user(userInput).call().content();
    }
}
```

它依赖 `spring-ai-autoconfigure-model-chat-client` 自动装配的 `ChatClient.Builder` Bean（实证：`ChatClientAutoConfiguration` 存在于本地 jar，包名为 `org.springframework.ai.model.chat.client.autoconfigure`）。企业级改造点：**Controller 不直接持有 ChatClient，交给 Service 层**；Builder 在一个 `@Configuration` 里统一装配并挂上默认 Advisor，Controller 只依赖 Service。下面是完整可编译版本：

```java
// Spring AI 2.0.0
package com.example.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatClientConfig {

    /**
     * 自动配置已提供 ChatClient.Builder（单模型场景），
     * 这里在 Builder 上统一挂企业级默认值后构建唯一 ChatClient Bean。
     * SimpleLoggerAdvisor 挂在链尾（order 最大），先于业务 Advisor 记录最终请求。
     */
    @Bean
    ChatClient chatClient(ChatClient.Builder builder) {
        return builder
                .defaultAdvisors(SimpleLoggerAdvisor.builder().order(Integer.MAX_VALUE - 10).build())
                .build();
    }
}
```

装配行为与 Demo 1 完全同构：启动行不变、`curl /ai` 照常回答——变的是 ChatClient 从"Controller 私自 build"变成"配置类统一装配、Advisor 统一挂载"，§8 起的治理能力全部挂在这一个 Bean 上。

`ChatCompletionService` 的完整实现在 §12。**为什么 Controller 不直接注入 ChatClient**：观测埋点、租户上下文、成本归因这些横切逻辑都发生在 Service 层，Controller 直接持有 ChatClient 会把 Advisor/参数拼接散落到端点里，无法统一治理；Web 层只剩一行 `chatCompletionService.complete(message)`（完整流式端点形态见 [教程 05-SpringAI核心机制/08-SSE流式通信 §9]）。

自动配置之外，`ChatClient` 的手工获取路径共六条重载（javap 实证）。这张表回答的问题：**抛开自动配置，ChatClient 从哪里 new 出来、`create` 与 `builder` 两条路线差在哪**：

| 静态工厂 | 完整签名（2.0.0 实证） | 返回 | 适用 |
|---------|----------------------|------|------|
| `create(ChatModel)` | 单参 | `ChatClient` 成品 | demo/脚本：零默认值、无观测 |
| `create(ChatModel, ObservationRegistry)` | 两参 | `ChatClient` 成品 | 手工装配 + 请求级观测（§2.3 用它） |
| `create(ChatModel, ObservationRegistry, ChatClientObservationConvention, AdvisorObservationConvention)` | 四参 | `ChatClient` 成品 | 观测键名定制（无工具 Advisor 槽位） |
| `builder(ChatModel)` | 单参 | `Builder` 半成品 | 生产默认：先挂 `default*` 再 `build()` |
| `builder(ChatModel, ObservationRegistry, ChatClientObservationConvention, AdvisorObservationConvention)` | 四参 | `Builder` 半成品 | 同五参但缺工具 Advisor 槽 |
| `builder(四参…, ToolCallingAdvisor.Builder<?>)` | 五参 | `Builder` 半成品 | 精确复刻自动配置装配（槽位表见 §2.3） |

选型一句话：要挂默认值（defaultSystem/defaultOptions/defaultAdvisors，§4–§8 全是）就走 `builder`，`create` 只是" builder 零默认值直接 build"的快捷方式——后续章节的 `default*` 一律指 `builder` 路径。

### 2.2 单模型多 ChatClient Bean（官网样例的隐性坑）

官网原样例：

```java
@Configuration
class ChatClientConfig {
    @Bean
    ChatClient defaultChatClient(ChatClient.Builder builder) {
        return builder.build();
    }
    @Bean
    ChatClient customChatClient(ChatClient.Builder builder) {
        return builder.defaultSystem("You are a helpful assistant.").build();
    }
}
```

两个 Bean 都叫 ChatClient 类型。**坑在注入侧**：后续 `@Autowired ChatClient` 会有两个候选，官网样例没有标注 `@Primary`，任何不加 `@Qualifier` 的注入点都会启动失败（`NoUniqueBeanDefinitionException`）。企业级改造：明确指定 `@Primary` + 语义化 Bean 名，注入处一律 `@Qualifier`：

```java
// Spring AI 2.0.0
package com.example.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MultiChatClientConfig {

    @Bean
    @Primary
    ChatClient defaultChatClient(ChatClient.Builder builder) {
        return builder.build();
    }

    /**
     * JSON 严格模式客户端。defaultOptions 的本地 2.0.0 真实签名是
     * defaultOptions(ChatOptions.Builder) —— 接收 Builder 本身，不调用 build()
     * （官网文本写接收 ChatOptions 对象，与本地 jar 不符，见 §14）。
     */
    @Bean
    ChatClient strictJsonChatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem("You are a JSON-only assistant. Never output prose.")
                .defaultOptions(ChatOptions.builder().temperature(0.1))
                .build();
    }
}

// 注入侧（任何类中）：
// public RouterService(@Qualifier("defaultChatClient") ChatClient chatClient) { ... }
```

改造前后一对照就见效：不加 `@Primary` 时启动期抛 `NoUniqueBeanDefinitionException: expected a single bean but found 2`（预期异常文本，容器启动期）；补上之后应用照常启动，注入点按 `@Qualifier` 各取所需。

> **实证差异**：官网正文描述 `defaultOptions(ChatOptions chatOptions)` 接收 ChatOptions 对象，但本地 2.0.0 jar 的真实签名是 `defaultOptions(ChatOptions.Builder)`——**接收 Builder，不要调用 `build()`**。照官网写 `build()` 会在编译期报参数类型不匹配。差异全表见 §14。

### 2.3 多模型类型共存（官网大样例的简化路径）

官网为"OpenAI 与 Anthropic 两个 ChatModel 共存"给出的大样例：每个 Bean 注入 `ChatClientBuilderConfigurer`、`ObjectProvider<ObservationRegistry>`、两个 Convention 的 `ObjectProvider`、`ToolCallingAdvisor.Builder` 的 `ObjectProvider`，再用五参 `ChatClient.builder(chatModel, observationRegistry, chatClientConvention, advisorConvention, toolCallingAdvisorBuilder)` 手工装配。这段代码是对的（五参 builder 已实证存在于本地 jar），但它把每个读者都拖进自动配置的细节里。企业级实践中，**除非你要精确复刻自动配置的观测装配，否则推荐更简单的三参内默认写法**——先认识五参签名的每个槽位：

| 槽位 | 类型（已实证） | 作用 | 缺省行为 |
|------|--------------|------|---------|
| 1 | `ChatModel` | 底层模型 | 必填 |
| 2 | `ObservationRegistry` | ChatClient 请求级观测 | 不传则无观测 |
| 3 | `ChatClientObservationConvention` | 自定义观测键名 | 用默认约定 |
| 4 | `AdvisorObservationConvention` | Advisor 观测键名 | 用默认约定 |
| 5 | `ToolCallingAdvisor.Builder<?>` | 定制工具执行 Advisor | 自动注册默认版 |

企业级简化版（自动配置的 `ChatClientBuilderConfigurer` 已实证存在，其 `configure(builder)` 方法会把你的 `ChatClientBuilderCustomizer` Bean 应用到 Builder 上——旧名 `ChatClientCustomizer` 同签名但在 2.0.0 已 `@Deprecated(forRemoval=true)`，新代码一律写 `ChatClientBuilderCustomizer`；本例用 `ObjectProvider<ObservationRegistry>` 把观测注册表带进来，其余槽位走默认）：

```java
// Spring AI 2.0.0
package com.example.agent;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class MultiModelClientConfig {

    @Bean
    @Primary
    public ChatClient openAiChatClient(ChatModel openAiChatModel,
                                       ObjectProvider<ObservationRegistry> observationRegistry) {
        // create 两参重载：ChatModel + ObservationRegistry（实证存在）。
        // 注意：builder 只有 1/4/5 参重载，两参的是 create——直接返回 ChatClient，后面没有 .build()
        return ChatClient.create(openAiChatModel,
                observationRegistry.getIfUnique(() -> ObservationRegistry.NOOP));
    }

    @Bean
    public ChatClient deepSeekChatClient(@Qualifier("deepSeekChatModel") ChatModel deepSeekChatModel,
                                         ObjectProvider<ObservationRegistry> observationRegistry) {
        return ChatClient.create(deepSeekChatModel); // 单参 create：无观测
    }
}
```

> 多个 `ChatModel` Bean 共存时，自动配置的 `ChatClient.Builder` 会因无法决断而不装配或装配主模型——所以多模型场景**必须手工构建**，这正是官网大样例存在的意义。若你确实需要自动配置级的观测细节（Advisor 观测约定、ToolCallingAdvisor 定制），再回官网五参写法；日常多模型用上面两参版本足够。

### 2.4 多 OpenAI 兼容端点（Groq/DeepSeek 双端点）

官网 `MultiModelService` 样例演示了同一个 `OpenAiChatModel` 类、不同 `baseUrl`/`apiKey`/`model` 的双端点玩法。这在企业里最常见于 **DeepSeek/Groq/自建 vLLM 这类 OpenAI 兼容网关**。全量改造版（密钥全部环境变量化、Client 提为 Bean、日志走 SLF4J）：

```java
// Spring AI 2.0.0
package com.example.agent.endpoint;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MultiEndpointConfig {

    /**
     * 同一个 OpenAiChatModel 类型，两个不同兼容端点。
     * 用静态工厂 OpenAiChatModel.builder()（实证存在）从零构建独立模型实例，
     * 不复用自动配置的主模型——互不干扰。
     * 关键：OpenAiChatModel.Builder.options(OpenAiChatOptions) 接收的是
     * build() 之后的 OpenAiChatOptions 对象（与 ChatClient 的 options(B) 相反！见 §6.1）。
     * 密钥一律走环境变量，禁止硬编码。
     */
    @Bean
    public ChatClient deepSeekChatClient() {
        OpenAiChatModel deepSeekModel = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl("https://api.deepseek.com")
                        .apiKey("${DEEPSEEK_API_KEY}")
                        .model("deepseek-chat")
                        .temperature(0.7)
                        .build())
                .build();
        return ChatClient.create(deepSeekModel);
    }

    @Bean
    public ChatClient vllmChatClient() {
        OpenAiChatModel vllmModel = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl("http://llm-gateway.internal:8000/v1")
                        .apiKey("${VLLM_API_KEY}")
                        .model("qwen2.5-72b-instruct")
                        .temperature(0.5)
                        .build())
                .build();
        return ChatClient.create(vllmModel);
    }
}
```

**为什么是 `${DEEPSEEK_API_KEY}` 字符串而不是 `System.getenv`**：Spring 会把 `${...}` 占位符交给 `Environment` 解析，同一个配置在本地/容器/K8s Secret 里可以有不同的来源，比 `System.getenv` 硬编码取值更可移植；若该值未被设置，容器启动即报解析错误（fail-fast），而不是等到第一次调用才炸。

> **⚠ 实测补正（2026-11-07，Spring Boot 4.1.0 + Spring AI 2.0.0）**：上段末句"该值未被设置，容器启动即报解析错误"与本机实测不符——`${DEEPSEEK_API_KEY}` 未设置时应用**照常启动成功**（Demo 1 失败排查有实测原文），占位符字符串被原样当 key 发出去，**炸点在第一次调用**（401）。"启动即 fail-fast"的预期没有兑现，生产上请把"密钥缺失"当作调用期故障设计监控与告警，不要指望启动报错兜底。

### 2.5 本节常见误区

- **误区一**：注入 `ChatClient.Builder` 后到处 `.build()` 出多个 ChatClient。Builder 是共享原型，`.build()` 每次都会复制默认值；企业级应该**一处装配、处处注入 ChatClient**，派生场景用 `mutate()`（§10）。
- **误区二**：以为 `ChatClient` 是线程不安全的需要每次新建。相反，ChatClient 是**不可变对象**（内部是 `DefaultChatClient$DefaultChatClientRequestSpec` 的不可变快照），单例共享是推荐用法；每次请求产生的中间态在 `ChatClientRequestSpec` 链上，不回写 client。
- **误区三**：多 Bean 场景忘加 `@Primary`/`@Qualifier`，启动期 `NoUniqueBeanDefinitionException`。Spring AI 自动配置只会注册一个 Builder，但它不会替你管理你自定义的多个 ChatClient Bean。


## 3. 响应解包全家桶

对应官网 *ChatClient Responses*、*call() return values*、*stream() return values* 三节。这是 ChatClient 的"出口"知识：`call()` 与 `stream()` 之后能拿到什么、各自服务于什么企业场景。

先动手再看表——Demo 2 把六类出口一次跑给你看，下面 §3.1 的规格表就全成了"见过面的老熟人"。

### Demo 2：一个端点把六类出口各调一遍

工程沿用 chatclient-demo（声明见 Demo 1），增量只有一个新类。**文件全文**（`src/main/java/com/example/agent/exit/ResponseExitDemoController.java`，一行不省，照抄即用；第六类出口 `entity` 带 `EntityParamSpec` 可靠性开关的写法不在这个 Demo 混战，单独立在 §3.4）：

```java
package com.example.agent.exit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ResponseExitDemoController {

    /** 结构化输出的目标类型：模型按它的字段生成 JSON，转换器再反序列化回 record */
    public record ActorFilms(String actor, List<String> movies) {}

    private final ChatClient chatClient;

    public ResponseExitDemoController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @GetMapping("/demo/exits")
    public Map<String, Object> exits(@RequestParam(defaultValue = "用一句话介绍 DeepSeek") String q) {
        Map<String, Object> report = new LinkedHashMap<>();

        // 出口 1：content() —— 只要文本，元数据全部丢弃
        String content = chatClient.prompt().user(q).call().content();
        report.put("1_content", content);

        // 出口 2：chatResponse() —— 整包响应，元数据里有 Usage（成本计量的数据来源）
        ChatResponse chatResponse = chatClient.prompt().user(q).call().chatResponse();
        report.put("2_chatResponse_text", chatResponse.getResult().getOutput().getText());
        Usage usage = chatResponse.getMetadata().getUsage();
        report.put("2_chatResponse_usage", "prompt=" + usage.getPromptTokens()
                + " completion=" + usage.getCompletionTokens()
                + " total=" + usage.getTotalTokens());

        // 出口 3：chatClientResponse() —— Advisor 执行上下文也拿得到
        ChatClientResponse clientResponse = chatClient.prompt().user(q).call().chatClientResponse();
        report.put("3_chatClientResponse_context", clientResponse.context());

        // 出口 4：entity(Class) —— 文本被转换器直接变成 record
        ActorFilms films = chatClient.prompt()
                .user("Generate the filmography of 3 movies for Tom Hanks.")
                .call()
                .entity(ActorFilms.class);
        report.put("4_entity", films);

        // 出口 5：responseEntity(Class) —— 结构化结果 + Usage/元数据一次拿全
        ResponseEntity<ChatResponse, ActorFilms> both = chatClient.prompt()
                .user("Generate the filmography of 3 movies for Bill Murray.")
                .call()
                .responseEntity(ActorFilms.class);
        Usage usage5 = both.getResponse().getMetadata().getUsage();
        report.put("5_responseEntity_usage", "prompt=" + usage5.getPromptTokens()
                + " completion=" + usage5.getCompletionTokens()
                + " total=" + usage5.getTotalTokens());
        report.put("5_responseEntity_entity", both.getEntity());

        return report;
    }
}
```

curl 一次（五个出口 = 五次模型调用，响应约需十几秒）：

```bash
curl "http://localhost:8080/demo/exits"
```

预期响应（JSON 键名由代码定死；文本与 token 数因模型而异——格式预期）：

```json
{
  "1_content": "DeepSeek 是一家专注大模型研发的中国公司……",
  "2_chatResponse_text": "……",
  "2_chatResponse_usage": "prompt=13 completion=45 total=58",
  "3_chatClientResponse_context": "{}",
  "4_entity": {"actor": "Tom Hanks", "movies": ["Forrest Gump", "Apollo 13", "Cast Away"]},
  "5_responseEntity_usage": "prompt=16 completion=38 total=54",
  "5_responseEntity_entity": {"actor": "Bill Murray", "movies": ["Ghostbusters", "Lost in Translation", "Groundhog Day"]}
}
```

一眼看懂的四个信息点：**出口 1** 只有文本没有数字，成本计量无从谈起；**出口 2/5** 拿到 `prompt/completion/total` 三数——§3.2 的成本台账吃的就是这组数；**出口 3** 的 `context` 现在是空对象，等 §8 挂上 Advisor 后里面才会有东西；**出口 4/5** 的文本已经被转换器变成了 record 实体。

### 3.1 call() 的六类返回值（已实证全部签名）

| 返回值方法 | 返回类型 | 服务场景 |
|-----------|---------|---------|
| `content()` | `String` | 纯文本对话，90% 的场景 |
| `chatResponse()` | `ChatResponse` | 需要 Usage/finishReason/元数据（成本计量、审计） |
| `chatClientResponse()` | `ChatClientResponse` | 还需要 Advisor 执行上下文（如 RAG 检索到的文档） |
| `entity(Class)` / `entity(ParameterizedTypeReference)` / `entity(StructuredOutputConverter)` | `T` | 结构化输出（详见 [教程 05-SpringAI核心机制/06-结构化输出 §2]） |
| `entity(..., Consumer<EntityParamSpec>)` | `T` | 结构化输出 + 可靠性开关（§3.4） |
| `responseEntity(...)` | `ResponseEntity<ChatResponse, T>` | 同时要结构化结果与 Usage/元数据 |

`ResponseEntity<R, E>` 是本地 jar 实证的 record（`getResponse()`/`getEntity()` 或 record 风格 `response()`/`entity()`），**与 Spring MVC 的 `org.springframework.http.ResponseEntity` 同名不同类**——import 时千万别导错包，这是高频事故点。

### 3.2 chatResponse() + Usage：成本归因到租户

官网只演示了 `ChatResponse chatResponse = chatClient.prompt().user("Tell me a joke").call().chatResponse();`。企业级要往下挖两层：`ChatResponse.getMetadata().getUsage()` 拿 Token 用量，再乘以单价表归因到租户。全量实现：

```java
// Spring AI 2.0.0
package com.example.agent.cost;

import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;

/**
 * 租户级 Token 成本台账。
 * Usage 接口（已实证）：getPromptTokens/getCompletionTokens 返回 Integer，
 * getTotalTokens 是 default 方法求和，getCacheReadInputTokens/getCacheWriteInputTokens
 * 返回 Long（缓存命中计费口径，默认 0）。
 */
@Service
public class TenantCostLedger {

    /** 单价表：美元 / 1K tokens，实际应从配置中心或 DB 加载 */
    private static final String MODEL_ID = "deepseek-chat";
    private static final double PROMPT_PRICE_PER_1K = 0.0014;
    private static final double COMPLETION_PRICE_PER_1K = 0.0028;

    public double record(String tenantId, ChatResponse chatResponse) {
        ChatResponseMetadata metadata = chatResponse.getMetadata();
        if (metadata == null) {
            return 0.0;
        }
        Usage usage = metadata.getUsage();
        int promptTokens = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        int completionTokens = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        double cost = promptTokens / 1000.0 * PROMPT_PRICE_PER_1K
                + completionTokens / 1000.0 * COMPLETION_PRICE_PER_1K;
        // 落台账（此处简化为日志，生产应异步写存储并设置预算告警）
        System.out.printf("[cost] tenant=%s model=%s prompt=%d completion=%d total=%d cost=%.6f%n",
                tenantId, MODEL_ID, promptTokens, completionTokens,
                usage.getTotalTokens() == null ? 0 : usage.getTotalTokens(), cost);
        return cost;
    }
}
```

```java
// Spring AI 2.0.0
package com.example.agent;

import com.example.agent.cost.TenantCostLedger;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;

@Service
public class ChatCompletionService {

    private final ChatClient chatClient;
    private final TenantCostLedger costLedger;

    public ChatCompletionService(ChatClient chatClient, TenantCostLedger costLedger) {
        this.chatClient = chatClient;
        this.costLedger = costLedger;
    }

    public String complete(String userText) {
        ChatResponse chatResponse = chatClient.prompt()
                .user(userText)
                .call()
                .chatResponse();
        // 成本归因：真实租户号来自鉴权上下文，这里演示取值
        costLedger.record("tenant-demo", chatResponse);
        return chatResponse.getResult().getOutput().getText();
    }
}
```

调用一次 `complete("介绍一下 Spring AI")`，成本台账在控制台留下这样一行（格式由代码里 `printf` 定死；token 数与金额因请求而异——格式预期）：

```text
[cost] tenant=tenant-demo model=deepseek-chat prompt=14 completion=52 total=66 cost=0.000165
```

**为什么不用 `content()` 图省事**：`content()` 把 `ChatResponse` 里的文本抽走就丢弃了元数据，等于放弃了成本计量与审计能力。生产代码的默认返回通道应该是 `chatResponse()`，`content()` 只用于脚本与测试。

### 3.3 chatClientResponse()：Advisor 执行上下文的出口

`ChatClientResponse`（实证为 record）= `chatResponse()` + `context()`（`Map<String, Object>`）。Advisor 在执行链上塞进 context 的数据（例如 RAG Advisor 检索到的文档列表）从这里取回：`chatClient.prompt().user(...).call().chatClientResponse()` 拿到对象后，`.chatResponse()` 取模型响应、`.context()` 取 Advisor 执行期数据（具体键名取决于链上 Advisor 的实现）。它在 `stream()` 侧同样有 `Flux<ChatClientResponse>` 版本（§9.2 的聚合审计正是建立在其上）。

### 3.4 entity() 的可靠性开关：EntityParamSpec

官网 *Reliability Switches: EntityParamSpec* 是 2.0 的重要新特性。`EntityParamSpec` 只有两个方法（实证）：

- `useProviderStructuredOutput()`：改用 Provider 原生结构化输出（如 OpenAI 的 `response_format` JSON Schema），不再往 prompt 里注入格式说明文本；
- `validateSchema()`：对返回 JSON 做本地 Schema 校验。

```java
// Spring AI 2.0.0
package com.example.agent;

import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class FilmographyService {

    private final ChatClient chatClient;

    public FilmographyService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    public record ActorFilms(String actor, List<String> movies) {}

    public ActorFilms randomActorFilms() {
        return chatClient.prompt()
                .user("Generate the filmography for a random actor.")
                .call()
                .entity(ActorFilms.class, spec -> spec
                        .useProviderStructuredOutput()
                        .validateSchema());
    }

    public List<ActorFilms> twoActorsFilms() {
        return chatClient.prompt()
                .user("Generate the filmography of 5 movies for Tom Hanks and Bill Murray.")
                .call()
                .entity(new org.springframework.core.ParameterizedTypeReference<List<ActorFilms>>() {});
    }
}
```

调用一次 `randomActorFilms()`，返回的直接是装配好的 record（字段值因模型而异——格式预期）：

```text
ActorFilms[actor=Denzel Washington, movies=[Glory, Training Day, Fences]]
```

两个开关的取舍与 DeepSeek 等兼容端点的实际支持度，见 [教程 05-SpringAI核心机制/06-结构化输出 §4]。另有一个实证存在的等价开关：`AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT`（`Consumer<AdvisorSpec>` 静态常量），可通过 `.advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)` 在 Advisor 维度启用，效果与 `useProviderStructuredOutput()` 一致，适合挂在统一入口批量生效。

### 3.5 stream() 的三类返回值与解包决策

`stream()` 之后只有三个出口（实证）：`Flux<String> content()`、`Flux<ChatResponse> chatResponse()`、`Flux<ChatClientResponse> chatClientResponse()`。选型决策：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q{"流式出口要什么数据？"} -->|"只要文本增量"| A["Flux⟨String⟩ content()<br/>SSE 直推前端"]
    Q -->|"每个分片都要 Usage/finishReason"| B["Flux⟨ChatResponse⟩ chatResponse()<br/>分片级元数据"]
    Q -->|"要 Advisor 上下文或聚合后整体 Usage"| C["Flux⟨ChatClientResponse⟩<br/>chatClientResponse() + §9 聚合"]

    A --> A2{"响应式栈还是 Servlet 栈？"}
    A2 -->|"WebFlux"| A3["直接返回 Flux⟨String⟩<br/>禁止 block"]
    A2 -->|"Servlet"| A4["可 block 聚合<br/>但占用容器线程"]
```

读图结论：默认选 `content()` 直推 SSE；只有在分片级就要元数据、或要 Advisor 上下文/聚合 Usage 时才升级到后两个出口——升级的代价（聚合复杂度）在 §9 展开。


## 4. System 与 User 的全量写法

对应官网 *Using Defaults* 与 *Message Metadata* 两节。先校准一个认知：System/User 文本从 API 角度都是"带参数的模板 + 可选 metadata"，差别只在消息角色。

### 4.1 defaultSystem 基线：官网 pirate 样例 → 多环境 Resource 化

官网样例把海盗人格写在 `@Configuration` 的字符串里。企业级问题：System Prompt 是**随版本演进的核心资产**（[教程 18-调优实战与方法论/03-Prompt调优工程] 有专篇），硬编码在 Java 字符串里无法独立评审、无法多环境差异、无法热更新。改造方向：**Resource 注入 + 按 profile 覆盖**。

`src/main/resources/prompts/assistant-system.st`：

```
你是「契约助手」，为法务团队起草合同风险摘要。
角色约束：只基于用户提供的合同文本回答；发现模糊条款时列出而非猜测。
语言：跟随用户输入语言。
```

生产环境另建 `assistant-system-prod.st` 叠加输出纪律（总字数上限、风险标注 [高]/[中]/[低]），由 profile 指向不同文件——模板内容差异留在资源层，代码零改动。

```java
// Spring AI 2.0.0
package com.example.agent.prompt;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;

@Configuration
public class SystemPromptConfig {

    /**
     * @Value 的 classpath 占位符是 Spring 原生能力：application.yml 里
     * 用 assistant.system-prompt: classpath:prompts/assistant-system.st，
     * dev/prod 两个 profile 的 yml 提供不同文件路径即可完成多环境 System Prompt 切换，
     * 代码零改动。
     */
    @Bean
    ChatClient chatClient(ChatClient.Builder builder,
                          @Value("${assistant.system-prompt:classpath:prompts/assistant-system.st}")
                          Resource systemPrompt) {
        // defaultSystem(Resource) 重载已实证：自动读入 Resource 内容作为 System 文本
        return builder.defaultSystem(systemPrompt).build();
    }
}
```

装配后的运行表现与 Demo 1 无异，但模型的回答会带上「契约助手」的角色纪律——System Prompt 是否真的生效，最直接的验证是拿一个合同问题和一个无关问题各 curl 一次，看回答是否都收敛在契约域内。

`defaultSystem` 有四个重载（实证）：`(String)`、`(Resource)`、`(Resource, Charset)`、`(Consumer<PromptSystemSpec>)`。中文内容务必注意字符集——`Resource` 重载默认 UTF-8 通常够用，若模板文件是 GBK 则用 `(Resource, Charset)` 显式指定。

### 4.2 defaultSystem 带参数（官网 voice 样例 → 灰度变量）

官网样例：`defaultSystem("You are a friendly chat bot that answers question in the voice of a {voice}")`，运行时 `system(sp -> sp.param("voice", voice))` 填参。企业级把它用于**语气/人格灰度**——同一个模板，不同流量分组填不同参数：

```java
// Spring AI 2.0.0
package com.example.agent.web;

import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class VoiceController {

    private final ChatClient chatClient;

    public VoiceController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @GetMapping("/ai/voice")
    public Map<String, String> completion(@RequestParam(defaultValue = "讲一个笑话") String message,
                                          @RequestParam(defaultValue = "professional") String voice) {
        return Map.of("completion", chatClient.prompt()
                .system(sp -> sp.param("voice", voice))  // 填充 defaultSystem 里的 {voice}
                .user(message)
                .call()
                .content());
    }
}
```

工程沿用 Demo 1，本类落进 `web/` 子包。跑起来 curl 一次（`-G` + `--data-urlencode` 把中文参数安全编进 query；预期响应键名由代码定死，回答文本因模型与 voice 而异——格式预期）：

```bash
curl -G "http://localhost:8080/ai/voice" \
     --data-urlencode "message=用一句话介绍 Spring AI" \
     --data-urlencode "voice=pirate"
```

```json
{"completion": "Arrr……（pirate 人格口吻的回答，因模型而异）"}
```

**规则**：`defaultSystem` 中未被填参的 `{placeholder}` 在默认模板校验下会直接抛异常（模板校验默认开启，见 §5.6 的 ValidationMode）——因此灰度参数必须有默认值兜底，`@RequestParam(defaultValue=...)` 或配置中心的降级值二选一，不要让参数悬空。

### 4.3 user 全家族写法

`user(Consumer<PromptUserSpec>)` 是最全的用户消息入口。`PromptUserSpec` 实证方法清单：`text(String)`、`text(Resource)`、`text(Resource, Charset)`、`param(String, Object)`、`params(Map)`、`media(Media...)`、`media(MimeType, URL)`、`media(MimeType, Resource)`、`metadata(String, Object)`、`metadata(Map)`。组合示例（模板 + 参数 + 图片 + 审计 metadata 一条链）：

```java
// Spring AI 2.0.0
package com.example.agent;

import java.time.Instant;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.content.Media;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeTypeUtils;

@Service
public class MultimodalReviewService {

    private final ChatClient chatClient;

    public MultimodalReviewService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    public String review(String productName, String screenshotUrl) {
        return chatClient.prompt()
                .system("你是资深 UI 评审专家，用中文输出不超过 5 条改进建议。")
                .user(u -> u
                        .text("""
                                请评审产品「{product}」的首页截图。
                                评审维度：信息层级、可读性、首屏转化路径。
                                """)
                        .param("product", productName)
                        // media(MimeType, URL) 重载：直接给远程图片地址
                        .media(MimeTypeUtils.IMAGE_PNG, java.net.URI.create(screenshotUrl).toURL())
                        // metadata 随消息进入 Message 对象，供 Advisor/审计读取
                        .metadata(Map.of(
                                "traceScene", "ui-review",
                                "requestedAt", Instant.now().toString()))
                )
                .call()
                .content();
    }
}
```

跑一次 `review("首页", "https://example.com/home.png")`，回答被 system 钉在"不超过 5 条改进建议"内（建议内容因截图与模型而异——格式预期）；消息里的 `traceScene`/`requestedAt` metadata 则随 UserMessage 进入消息结构，等审计 Advisor 来读。

`media(MimeType, URL)` 接收的是 `java.net.URL`，所以用 `URI.toURL()` 转换；若图片在 classpath 或本地磁盘，用 `media(MimeType, Resource)` 更直接（§7 给全量场景）。

### 4.4 message metadata：官网四段样例的企业级读法

官网在 *Message Metadata* 一节给了四段样例（逐条加、批量加、default 元数据、非法值校验），这是 2.0 文档新增的板块。核心结论：

1. `metadata(k, v)` / `metadata(Map)` 把键值对写进生成的 `UserMessage`/`SystemMessage`，可通过 `message.getMetadata()` 读回——这是**消息级溯源**的官方通道；
2. `defaultSystem(Consumer<PromptSystemSpec>)` 与 `defaultUser(Consumer<PromptUserSpec>)` 可以在 Builder 上预设 default metadata（官网样例：`assistantType=general`、`version=1.0`、`sessionId=default-session`）；
3. 校验行为（官网明确）：**null key 或 null value 抛 `IllegalArgumentException`**。

企业级用途清单：

| 用途 | 在 metadata 里放什么 | 谁消费 |
|------|--------------------|--------|
| 灰度审计 | `promptVersion`、`experimentGroup` | 日志 Advisor、离线评估（[教程 18-调优实战与方法论/00-Agent病理总论]） |
| 合规溯源 | `requestId`、`userId`、`regulationTag` | 审计 Advisor、归档系统 |
| 成本归因 | `tenantId`、`budgetPool` | 成本 Advisor（§3.2 台账的进阶形态） |

```java
// Spring AI 2.0.0 — default metadata：所有请求共享的审计基线
package com.example.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AuditedClientConfig {

    @Bean
    ChatClient auditedChatClient(ChatClient.Builder builder) {
        return builder
                .defaultSystem(s -> s
                        .text("你是企业知识助手，用中文回答。")
                        .metadata("assistantType", "knowledge-qa")
                        .metadata("promptVersion", "v1.3.0"))
                .defaultUser(u -> u
                        .metadata("channel", "web"))
                .build();
    }
}
```

审计基线是否真的挂上了，用一个读回验证最直接：链上任意 Advisor（或日志 Advisor 的请求打印）里看 `Message.getMetadata()`——`assistantType=knowledge-qa`、`promptVersion=v1.3.0`、`channel=web` 三条 default metadata 出现在每个请求上（日志形态随 Advisor 实现而异——格式预期）。

**与 toolContext 的边界**：metadata 随消息进模型请求体之外的消息结构（部分 Provider 会忽略），用于**服务端消费**；需要传递给工具执行的运行时数据用 `toolContext(Map)`（§8.3）。把租户号放进 metadata 又期望工具拿到，是最常见的混用错误。

### 4.5 other defaults 全家族（已实证签名）

官网 *Other defaults* 列出的 Builder 级默认值，全部经本地 jar 实证：

| Builder 方法 | 签名要点 | 企业级用途 |
|-------------|---------|-----------|
| `defaultOptions` | **接收 `ChatOptions.Builder`**（不接收对象，见 §2.2 差异） | 全局温度/maxTokens 基线 |
| `defaultTools` | `Object...`：`@Tool` POJO、`ToolCallback`、`ToolCallbackProvider` 混装 | 全局工具底座 |
| `defaultToolCallbacks` | `ToolCallback...` / `List` / `ToolCallbackProvider...` 三种重载 | **已废弃**（2.0.0 `@Deprecated(forRemoval=true)`）——统一改走 `defaultTools`，勿再使用 |
| `defaultToolContext` | `Map<String, Object>` | 全局工具上下文（如环境标识） |
| `defaultSystem` / `defaultUser` | 各四种重载 | 人格与默认输入 |
| `defaultTemplateRenderer` | `TemplateRenderer` | 全局换模板引擎（§5.4） |
| `defaultAdvisors` | `Advisor...` / `Consumer<AdvisorSpec>` / `List` 三种重载 | 全局 Advisor 链 |
| `clone()` | 返回 `Builder` | 与 `mutate()` 同源（§10） |


## 5. PromptTemplate 全量

对应官网 *Prompt Templates* 一节与 *Prompts* 参考页。概念在 [教程 00-Agent基础与核心/02-ChatClient与对话模型 §4] 已有，本篇把模板体系一次讲全：模板引擎语义、嵌套结构、自定义分隔符、Resource 化、以及与 ChatClient 的两条接入路径。

### 5.1 模板引擎的真实语义：StringTemplate 4，不是字符串替换

先看现象，再讲语义。把一段带 JSON 示例的 Prompt 直接交给**默认渲染器**（可独立运行，无需 Spring 容器与模型 key）：

```java
// Spring AI 2.0.0 — 默认渲染器下的 JSON 模板
package com.example.agent.template;

import java.util.Map;
import org.springframework.ai.template.st.StTemplateRenderer;

public class StJsonCrashDemo {

    public static void main(String[] args) {
        String template = """
                从下面的文本中抽取信息，严格按此 JSON 结构返回（不要输出其他内容）：
                {"city": "", "population": 0}
                文本：北京市人口约 2189 万
                """;
        // 默认分隔符 { }：JSON 的花括号被当成模板语法解析
        String out = StTemplateRenderer.builder().build().apply(template, Map.of("city", "北京"));
        System.out.println(out);
    }
}
```

运行 `main`，本机实测输出（2026-11-07，spring-ai-template-st 2.0.0 + ST4 4.3.4）：

```text
ERROR org.springframework.ai.template.st.StTemplateRenderer -- 2:9: '""' came as a complete surprise to me
Exception in thread "main" java.lang.IllegalArgumentException: The template string is not valid.
```

一段人畜无害的 Prompt，`""` 两个字符就把渲染炸了——ST4 的报错文案（`came as a complete surprise to me`）甚至带着一点冷幽默。注意我们明明传了 `city` 参数，炸的却是 JSON 花括号本身。为什么 JSON 会撞模板语法、怎么不炸，就是本节与 §5.4 的全部内容。

Spring AI 默认模板引擎是 **StringTemplate 4**（ST4，本地 `spring-ai-template-st-2.0.0.jar` 依赖 `org.antlr:ST4:4.3.4`，实证自其 pom）。这意味着 `{var}` 不是简单的 `String.replace`：

- ST4 是**严格模板语言**：引用了不存在的属性默认抛错（这就是官网"未填参会炸"的根源，`ValidationMode` 可调，见 §5.6）；
- ST4 支持**属性导航**（`{order.customerName}`）、**迭代**（`{items:{it|...}}`）、**条件**（`{if(x)}...{endif}`）等结构化语法；
- 代价是**JSON 冲突**：Prompt 里出现 JSON 示例（含 `{`、`}`）会被 ST 当成模板语法解析而炸掉。解决方案就是自定义分隔符（§5.4）。

默认渲染器就是 `StTemplateRenderer`（默认分隔符 `{` 与 `}`）；换掉它的场合见 §5.4。

### 5.2 基础多变量：官网两段样例的企业级版

官网给了两条路径：ChatClient 链上直接渲染（`{composer}` 样例）、PromptTemplate 独立渲染后走底层 `chatModel.call`（`adjective`/`topic` 样例）。合并进同一个企业级服务类对比：

```java
// Spring AI 2.0.0
package com.example.agent.template;

import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.stereotype.Service;

@Service
public class TemplatePathService {

    private final ChatClient chatClient;
    private final ChatModel chatModel;

    public TemplatePathService(ChatModel chatModel) {
        this.chatClient = ChatClient.create(chatModel);
        this.chatModel = chatModel;
    }

    /** 路径一：ChatClient 链上渲染（官网 {composer} 样例） */
    public String moviesBy(String composer) {
        return chatClient.prompt()
                .user(u -> u
                        .text("Tell me the names of 5 movies whose soundtrack was composed by {composer}")
                        .param("composer", composer))
                .call()
                .content();
    }

    /** 路径二：PromptTemplate 独立渲染 -> ChatModel 底层调用（官网 adjective/topic 样例） */
    public String joke(String adjective, String topic) {
        PromptTemplate promptTemplate =
                new PromptTemplate("Tell me a {adjective} joke about {topic}");
        // create(Map, ChatOptions) 等四个 create 重载已实证
        Prompt prompt = promptTemplate.create(Map.of("adjective", adjective, "topic", topic));
        return chatModel.call(prompt).getResult().getOutput().getText();
    }
}
```

**两条路径的分工**：路径一走 ChatClient 全链（Advisor、观测、结构化都生效），生产 Agent 一律走它；路径二**绕过 ChatClient**，Advisor 与观测全部失效，只适合离线批处理脚本。

两个方法各跑一次（回答文本因模型而异——格式预期）：`moviesBy("Hans Zimmer")` 返回五部配乐电影片名；`joke("boundary", "microservices")` 返回一个微服务边界的笑话。答案形态看不出差别——**差别在日志**：挂了 SimpleLoggerAdvisor（§2.1）后路径一每次请求都有 request/response 日志行，路径二一条都没有，这就是"绕过 ChatClient"的直观证据。

顺带把 `PromptTemplate` 的出口方法一次录全（javap 实证）：`create` 四个重载——`create()` / `create(ChatOptions)` / `create(Map)` / `create(Map, ChatOptions)`，后两个先渲染模板变量再包成 `Prompt`，带 `ChatOptions` 的版本同时携带运行时参数；另有 `createMessage()` / `createMessage(List<Media>)` / `createMessage(Map)` 三个消息级出口（渲染出单条 `Message`，§5.5 的 `SystemPromptTemplate` 走的正是这类）。全部返回值：`create*` 出 `Prompt`，`createMessage*` 出 `Message`。

### 5.3 List/Map 嵌套渲染（官网未展开，本篇补全）

ST4 支持把 `List`/`Map` 直接作为参数传入。两个确定性语法（ST4 4.3.4 官方语义）：

- **Map 属性导航**：`{order.customerName}` 访问 Map 的 key（ST4 对 Map 的点导航取值）；
- **List 迭代投影**：`{items:{it|- <it>}}`——对 `items` 列表逐项应用子模板 `{it|- <it>}`（`|` 后是投影模板，`it` 是 ST4 的隐式迭代变量名）。

```java
// Spring AI 2.0.0
package com.example.agent.template;

import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class OrderDigestService {

    private final ChatClient chatClient;

    public OrderDigestService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /**
     * 多变量 + Map 导航 + List 迭代投影（StringTemplate 4 语法）。
     * 模板里：
     *   {customer.name}            -> Map 导航，取 customer 这个 Map 的 name 键
     *   {items:{it|- <it>\n}}      -> List 迭代，每项渲染为 "- 项内容" 再换行
     * 注意：\n 在 Java 文本块中已是真实换行，ST4 原样输出。
     */
    public String digest(Map<String, Object> customer, List<String> items) {
        String template = """
                客户 {customer.name}（等级 {customer.level}）共下单 {itemCount} 件：
                {items:{it|- <it>}}
                请用中文生成一段不超过 80 字的发货通知。
                """;
        return chatClient.prompt()
                .user(u -> u.text(template)
                        .param("customer", customer)
                        .param("items", items)
                        .param("itemCount", items.size()))
                .call()
                .content();
    }
}
```

跑一次 `digest(Map.of("name","华东仓","level","VIP"), List.of("机械键盘","无线鼠标"))`，渲染后发给模型的 user 文本（模板与参数定死，可自行验证；模型回执因模型而异——格式预期）：

```text
客户 华东仓（等级 VIP）共下单 2 件：
- 机械键盘
- 无线鼠标
请用中文生成一段不超过 80 字的发货通知。
```

**企业级建议：复杂结构优先在 Java 侧拼好再传入**。ST4 的迭代/条件语法对小团队可读性差、且没有 IDE 校验；实践中更稳的分层是——**结构性内容（列表、表格、嵌套对象）在 Java 里拼成 Markdown 文本作为单一参数传入，模板只保留骨架与少量标量变量**。投影语法只用于无法回避的场景。

### 5.4 自定义 TemplateRenderer：分隔符与 NoOp

对应官网 *Using a custom template renderer*。两个实证可用的实现合并进一个服务类对比：

```java
// Spring AI 2.0.0
package com.example.agent.template;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.template.NoOpTemplateRenderer;
import org.springframework.ai.template.st.StTemplateRenderer;
import org.springframework.stereotype.Service;

@Service
public class RendererChoiceService {

    private final ChatClient chatClient;

    public RendererChoiceService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 其一：换分隔符（官网 <> 样例）——Prompt 里含 JSON 示例时，花括号不再与模板语法冲突 */
    public String extract(String text, String city) {
        return chatClient.prompt()
                .user(u -> u
                        .text("""
                                从下面的文本中抽取信息，严格按此 JSON 结构返回（不要输出其他内容）：
                                {"city": "", "population": 0}
                                文本：<text>
                                城市：<city>
                                """)
                        .param("city", city)
                        .param("text", text))
                .templateRenderer(StTemplateRenderer.builder()
                        .startDelimiterToken('<')
                        .endDelimiterToken('>')
                        .build())
                .call()
                .content();
    }

    /** 其二：NoOp 原样透传——Prompt 已在 Java 侧拼好（§5.3 路线），跳过渲染 */
    public String classify(String prebuiltUserText) {
        return chatClient.prompt()
                .user(prebuiltUserText)
                .templateRenderer(new NoOpTemplateRenderer())
                .call()
                .content();
    }
}
```

`extract` 跑一次的典型回执（模型输出，格式由 prompt 约束——格式预期）：`{"city": "北京", "population": 21890000}`——JSON 原样通过 `<>` 分隔符模板，没有被 ST4 吃掉；`classify` 则原样透传，一行渲染痕迹都不会有。

`StTemplateRenderer.builder()` 实证可用方法：`startDelimiterToken(char)`、`endDelimiterToken(char)`、`validationMode(ValidationMode)`、`validateStFunctions()`；`NoOpTemplateRenderer` 实证存在于 `org.springframework.ai.template`。**注意边界**：`templateRenderer` 只影响**当前请求**的 system/user 文本渲染，全局生效用 `Builder.defaultTemplateRenderer(...)`；官网 prompt.html 的独立对象写法（`PromptTemplate.builder().renderer(...).template(...).build()`）两个入口签名均已实证。

### 5.5 Resource 模板：System + User 双模板消息

对应官网 *Using resources instead of raw Strings*。官网样例（`@Value("classpath:/prompts/system-message.st")` + `new SystemPromptTemplate(systemResource)`）演示了底层 Message 路径。企业级全量版——System 与 User 都 Resource 化，走 ChatClient 链：

`src/main/resources/prompts/qa-system.st`：

```
你是「{name}」，一个以 {voice} 风格回答问题的知识助手。
只依据给定资料回答；资料不足时明确说"资料中未提及"。
```

`src/main/resources/prompts/qa-user.st`：

```
问题：{question}
资料：
{context}
```

```java
// Spring AI 2.0.0
package com.example.agent.template;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

@Service
public class QaService {

    private final ChatClient chatClient;
    private final Resource userTemplate;

    public QaService(ChatClient chatClient,
                     @Value("classpath:prompts/qa-system.st") Resource systemTemplate,
                     @Value("classpath:prompts/qa-user.st") Resource userTemplate) {
        this.chatClient = chatClient;
        this.userTemplate = userTemplate;
    }

    public String qa(String question, String context) {
        return chatClient.prompt()
                // system(Resource)：Resource 内容即模板，param 填充 {name}/{voice}
                .system(s -> s.text("""
                        你是「{name}」，以{voice}风格回答。
                        只依据给定资料回答；资料不足时明确说"资料中未提及"。
                        """)
                        .param("name", "资料助手")
                        .param("voice", "严谨"))
                // user(Resource, Charset) 重载同样存在；中文模板显式 UTF-8 更稳
                .user(u -> u.text(userTemplate)
                        .param("question", question)
                        .param("context", context))
                .call()
                .content();
    }
}
```

跑一次 `qa("什么是管控分离", "管控分离是指管控面与数据面的架构分离……")`，回答收敛在给定资料内；资料没提的问题会得到"资料中未提及"——System 模板的约束在起作用（回答文本因模型而异——格式预期）。

> **构造期铁律**：`prompt()` 返回的是请求规格（`ChatClientRequestSpec`），**不要把一次性请求链混进 Bean 构造器**——构造器只应保存不可变字段；请求链全部留在业务方法里。另外 `user(Resource)` 载入的 Resource 内容同样会参与模板渲染，qa-user.st 里的 `{question}`/`{context}` 会被上面的 `param` 正常填充——两条 Resource 注入路径（system 与 user）语义一致。

官网 Resource 路径（`SystemPromptTemplate` + 整装 `Prompt`）作为同文件的第二个服务，适合消息列表整体编排（如手工拼装历史消息）：

```java
// Spring AI 2.0.0
package com.example.agent.template;

import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

@Service
public class QaServiceV2 {

    private final ChatClient chatClient;
    private final Resource systemResource;

    public QaServiceV2(ChatClient chatClient,
                       @Value("classpath:prompts/qa-system.st") Resource systemResource) {
        this.chatClient = chatClient;
        this.systemResource = systemResource;
    }

    public String qa(String question, String context) {
        // SystemPromptTemplate(Resource) 构造已实证；createMessage(Map) 渲染出 SystemMessage
        Message systemMessage = new SystemPromptTemplate(systemResource)
                .createMessage(Map.of("name", "资料助手", "voice", "严谨"));
        UserMessage userMessage = new UserMessage("问题：" + question + "\n资料：\n" + context);
        // prompt(Prompt) 重载：整段消息列表一次性进入 ChatClient 链（Advisor 仍生效）
        return chatClient.prompt(new Prompt(List.of(systemMessage, userMessage)))
                .call()
                .content();
    }
}
```

两条路径对照：`system(Resource)/user(Resource)` + param 是**推荐路径**（留在链上、参数化完整）；`SystemPromptTemplate.createMessage()` + `prompt(Prompt)` 适合消息列表整体编排的场景（如把历史消息手工拼装进 Prompt）。注意 `prompt(Prompt)` 进入的消息**不会再做参数渲染**——`createMessage(Map)` 已经在消息构造时渲染完毕。

### 5.6 ValidationMode：模板校验的三档强度

`org.springframework.ai.template.ValidationMode`（实证枚举）：`THROW` / `WARN` / `NONE`。默认档位下，占位符与参数不匹配会直接抛异常（这就是 §4.2 说"灰度参数不能悬空"的机制来源）。配置入口：

```java
// Spring AI 2.0.0 — 独立 PromptTemplate 的校验档位（完整可编译，main 可直接运行，无需 Spring 容器）
package com.example.agent.template;

import java.util.Map;

public class ValidationModeDemo {

    public static void main(String[] args) {
        org.springframework.ai.chat.prompt.PromptTemplate template =
                org.springframework.ai.chat.prompt.PromptTemplate.builder()
                        .template("摘要主题：{topic}")
                        .renderer(org.springframework.ai.template.st.StTemplateRenderer.builder()
                                .validationMode(org.springframework.ai.template.ValidationMode.WARN)
                                .build())
                        .build();
        String rendered = template.render(java.util.Map.of("topic", "管控分离"));
        System.out.println(rendered);
    }
}
```

运行 `main`，本机实测输出（2026-11-07，WARN 档下参数齐全照常渲染）：

```text
摘要主题：管控分离
```

企业级口径：**开发/测试环境 THROW（fail-fast），生产灰度期 WARN（放行但留痕），稳定后回到 THROW**；NONE 只在确实允许动态残缺模板时使用。

### 5.7 渲染管线全景

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["模板来源<br/>字符串 / Resource / defaultSystem"] --> B{"选渲染器"}
    B -->|"默认"| C["StTemplateRenderer<br/>{ } 分隔符 + 校验"]
    B -->|"JSON 冲突场景"| D["StTemplateRenderer<br/>＜ ＞ 自定义分隔符"]
    B -->|"已拼好不再渲染"| E["NoOpTemplateRenderer"]
    C --> F["渲染产物 String<br/>（未填参 -> THROW/WARN）"]
    D --> F
    E --> F
    F --> G["SystemMessage / UserMessage<br/>（附 metadata）"]
    G --> H["Prompt -> ChatClient 链<br/>Advisor / 观测 / 结构化"]
```

读图结论：模板体系的三次分叉（选渲染器 → 校验档位 → 渲染产物进消息）全部发生在**请求装配期**，对模型透明——模型永远只见到渲染完成的纯文本。


## 6. 运行时 ChatOptions：温度与 maxTokens 的动态覆盖

对应官网 *Other defaults* 的 `defaultOptions` 与 ChatOptions 体系。本节解决企业里最高频的运行时调参诉求：**同一个 Client，不同请求用不同温度/模型/预算**。

### 6.1 关键签名差异：ChatClient 的 options() 接收 Builder

先看现象：照官网正文把 `.options()` 写成传 `build()` 之后的成品——

```java
// 照官网写：传成品对象（编译不过）
.options(ChatOptions.builder().temperature(0.9).build())
```

编译器当场拒绝（javac 本机实测原文，2026-11-07）：

```text
无法将接口 org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec中的方法 options应用到给定类型;
  需要: B
  找到:    org.springframework.ai.chat.prompt.ChatOptions
  原因: 推论变量 B 具有不兼容的上限
    上限：org.springframework.ai.chat.prompt.ChatOptions.Builder<?>
    下限：org.springframework.ai.chat.prompt.ChatOptions
```

"需要 B、上限 Builder"——它要的是 **Builder 本身**。这就是本篇最重要的一处实证修正。两个 `options` 方法签名**语义相反**：

| 入口 | 本地 2.0.0 真实签名 | 接收什么 |
|------|--------------------|---------|
| `ChatClientRequestSpec.options(B)` | `<B extends ChatOptions.Builder<?>> options(B)` | **Builder 本身，不调 `build()`** |
| `OpenAiChatModel.Builder.options(...)` | `options(OpenAiChatOptions)` | **build() 之后的对象** |
| `ChatClient.Builder.defaultOptions(...)` | `defaultOptions(ChatOptions.Builder)` | **Builder 本身** |

官网正文文字描述 `defaultOptions(ChatOptions chatOptions)`，与本地 2.0.0 jar 不符（详 §14）。正确写法：

```java
// Spring AI 2.0.0 — 运行时覆盖：传 Builder，不调 build()（完整可编译类）
package com.example.agent.options;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Service;

@Service
public class OptionsOverrideService {

    private final ChatClient chatClient;

    public OptionsOverrideService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 创意场景：高温度 + 小预算。options() 收 Builder，链上见不到 build() */
    public String creative() {
        String creative = chatClient.prompt()
                .user("写一首关于微服务的俳句")
                .options(ChatOptions.builder()
                        .temperature(0.9)
                        .maxTokens(200))
                .call()
                .content();
        return creative;
    }

    /** 抽取场景：低温度 + 大预算。同一个 Client，不同请求不同参数 */
    public String precise() {
        String precise = chatClient.prompt()
                .user("从文本中抽取人名，只输出 JSON")
                .options(ChatOptions.builder()
                        .temperature(0.1)
                        .maxTokens(500))
                .call()
                .content();
        return precise;
    }
}
```

`ChatOptions.Builder`（实证为泛型接口 `ChatOptions$Builder<B extends ChatOptions.Builder<B>>`）可用方法：`model` / `temperature` / `maxTokens` / `topP` / `topK` / `frequencyPenalty` / `presencePenalty` / `stopSequences` / `combineWith` / `build`。这八个属性是**跨供应商可移植**的通用项（官网称 portable options）。

两个方法跑起来，同一份数据两种味道（回答文本因模型而异——格式预期）：`creative()` 出自由发挥的小诗，`precise()` 出形如 `{"names": ["张三", "李四"]}` 的严格 JSON——0.9 与 0.1 的温度差，正是 §6.2 分层治理的素材。

### 6.2 合并语义：defaultOptions 是基线，options() 是覆盖

官网 ChatOptions 文档的合并规则（结合本地 `ChatOptions.mutate()` 与 `combineWith` 实证）：请求级的 options 与 Builder 级 defaultOptions 按**属性级覆盖**合并——请求里设置了 `temperature` 就覆盖基线的 `temperature`，没设置的属性沿用基线。因此推荐的分层：

| 层 | 设置什么 | 示例 |
|----|---------|------|
| `defaultOptions`（Builder 级） | 全局基线：低成本模型、保守温度 | `ChatOptions.builder().model("deepseek-chat").temperature(0.7)` |
| `options(...)`（请求级） | 只写**本次有意图**的项 | 创意场景 `temperature(0.9)`；抽取场景 `temperature(0.1)` |

**常见误区**：在请求级 options 只设了 `temperature` 就以为其他默认项丢失——不会丢，合并语义保证基线兜底；真正要警惕的是反向操作：把全部参数都在请求级写一遍，导致 Builder 级治理形同虚设、参数漂移无人知晓。

> **2.0.0 运行时实证补正（细节见 §6.6.2）**：属性级兜底来自 `ChatModel.getOptions()`；请求一旦调用 `.options(...)`，ChatClient 级 `defaultOptions` 会**整份让位**（不是按属性合并）。需要"基线 + 微调"时，把基线放到模型层，或走 `prompt(Prompt-with-options)` 路径。

### 6.3 OpenAiChatOptions 专有项：跨出可移植边界时

`OpenAiChatOptions`（实证继承 `DefaultToolCallingChatOptions.Builder` 链）额外提供 `maxCompletionTokens`、`responseFormat`、`stop`、`seed`、`user`、`streamUsage`、`reasoningEffort` 等 OpenAI 专有属性。**取舍原则**：用专有类型 = 代码与供应商绑死；用通用 `ChatOptions` = 可移植但损失专有能力。企业级推荐：**请求级尽量通用 ChatOptions；确需专有项时集中在模型路由层（如下）处理**。

### 6.4 企业级整合：租户级模型路由与预算

把 §6.1–6.3 拧成一个路由服务。场景：免费租户走便宜模型 + 低预算，付费租户走强模型 + 高预算，创意任务临时提温：

```java
// Spring AI 2.0.0
package com.example.agent.routing;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Service;

@Service
public class RoutedCompletionService {

    private final ChatClient chatClient;

    public RoutedCompletionService(ChatClient chatClient) {
        // Builder 级基线：便宜模型 + 保守温度（defaultOptions 传 Builder，不调 build）
        this.chatClient = chatClient;
    }

    public enum Tier { FREE, PRO }

    public record RouteRequest(Tier tier, boolean creative, String userText) {}

    public String complete(RouteRequest req) {
        ChatOptions.Builder<?> runtime = ChatOptions.builder();
        switch (req.tier()) {
            case FREE -> runtime.model("deepseek-chat").maxTokens(1024);
            case PRO -> runtime.model("deepseek-reasoner").maxTokens(8192);
        }
        if (req.creative()) {
            runtime.temperature(0.9);
        } else {
            runtime.temperature(0.3);
        }
        return chatClient.prompt()
                .user(req.userText())
                .options(runtime)
                .call()
                .content();
    }
}
```

同一个 Client，两种租户两种意图（模型档位与回答因请求而异——格式预期）：`FREE + EXTRACT` 走 `deepseek-chat`、`maxTokens=1024`、温度 0.3；`PRO + CREATE` 走 `deepseek-reasoner`、`maxTokens=8192`、温度 0.9——路由决策全部落在这十几行 switch 上。

配套的 Builder 级基线（挂在 §2.1 的配置类里）：

```java
// Spring AI 2.0.0
@Bean
ChatClient routedChatClient(ChatClient.Builder builder) {
    return builder
            .defaultOptions(org.springframework.ai.chat.prompt.ChatOptions.builder()
                    .model("deepseek-chat")
                    .temperature(0.5))
            .build();
}
```


### 6.5 下沉一层：ChatModel 直用与 OpenAI 模块的真实形态（多租户 Key 池的地基）

§2-§6 都在 ChatClient 层——模型怎么连、Key 怎么换被自动配置包住了。**多租户动态 apiKey、API Key 池、自定义请求头**这些架构师任务必须下沉到 ChatModel/OpenAI 模块层。先立两条铁律（端到端实测沉淀，全量见 §14 差异表）：

1. **2.0.0 的 OpenAI 模块没有 `OpenAiChatApi`**——它是官方 openai-java SDK（OkHttp 传输）的包装。教程/博客里 WebClient 手写 HTTP 的 1.x 形态全部作废。
2. **连接三要素（`baseUrl`/`apiKey`/`timeout`）默认仅在 `build()` 时固化**——`OpenAiChatModel` 是不可变单例，**每请求换 Key 走重建是反模式**（并发与连接池全部重来）。

**动态凭证的唯一正道**（每请求求值的钩子，端到端实测）：

```java
// Spring AI 2.0.0 — 租户 Key 池：凭证钩子每请求求值，模型单例复用
// 最小形态说明：keyPool 是 Key 池组件，borrow(tenantId) 按租户返回当前可用 key（String）；
// tenantCtx 是当前请求上下文持有者，getTenantId() 返回本次请求的租户号——验证时可先用固定值替身
OpenAiChatOptions base = OpenAiChatOptions.builder()
    .model("deepseek-chat")
    .credential(BearerTokenCredential.create(() ->
        keyPool.borrow(tenantCtx.getTenantId())))   // Supplier 每请求执行——池里轮换/降级对模型透明
    .build();

String answer = chatClient.prompt()
    .user(question)
    .options(base.mutate())     // ⚠ 收 Builder 不收成品：prompt().options() 的泛型是 ⟨B extends ChatOptions.Builder⟩
    .call()                     //    传 .build() 过的成品编译不过（javap 实证）
    .content();
```

三条配套纪律（同一轮实测的产物）：**① 每请求生效的是 body 字段**（model/user/metadata…）与 `customHeaders`（per-call merged options → SDK 的 `putAdditionalHeader`，附在每次请求的参数构建器上）——改连接三要素不走钩子就等于没改；**② 流式走 `openAiClientAsync`**（异步客户端，不占 EventLoop——WebFlux 铁律的 SDK 侧落实）；**③ chat 路径的相对段 `chat/completions` 是 SDK 硬编码**，base-url 承载全部前缀（含 `/v1`）——兼容端点配 base-url 时把版本段带全。Key 池的池化管理与降级编排见 [教程 15-架构师进阶/18-多模型协作与供应策略]（那边建池子，本节讲钥匙怎么装进锁）。

### 6.6 ChatOptions 全参矩阵与供应商差异（装配面）

§6.1–§6.5 回答了"在哪一层设"。本节把三件事一次讲全：**字段按层归属**（哪些可移植、哪些 OpenAI 专有）、**三种设置时机的生效边界**（谁固化、谁每请求合并、合并到底怎么算）、**不可移植字段的替代通道**。取值怎么调（温度几档、topP/topK 的取舍、症状对照）见 [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制]；思考预算的编排见 [教程 11-企业级架构主干/14-推理模型与思考预算编程]；本节只讲 Spring AI 的装配面与 2.0.0 实证差异。

#### 6.6.1 类型层次：八项通用，其余全是供应商层

```mermaid
classDiagram
    class ChatOptions {
        <<interface>>
        八项通用参数的读写口
    }
    class ToolCallingChatOptions {
        <<interface>>
        toolCallbacks / toolContext
    }
    class StructuredOutputChatOptions {
        <<interface>>
        outputSchema
    }
    class OpenAiChatOptions {
        连接组 / 采样组 / 服务组 / 内容组 / 逃生口
    }
    ChatOptions <|-- ToolCallingChatOptions
    ChatOptions <|-- StructuredOutputChatOptions
    ToolCallingChatOptions <|-- OpenAiChatOptions
    StructuredOutputChatOptions <|-- OpenAiChatOptions
```

读图结论：`OpenAiChatOptions` 同时实现工具与结构化两个接口，是唯一"全都有"的值对象——但它每多实现一个接口，你的代码就与 OpenAI 绑死一分。下面按层给字段清单。

| 层次 | 类型（javap 实证） | 字段清单 |
|------|------------------|---------|
| 通用 | `ChatOptions`（接口） | `model` / `temperature` / `maxTokens` / `topP` / `topK` / `frequencyPenalty` / `presencePenalty` / `stopSequences`；Builder 另有 `clone()` / `combineWith()` / `build()` |
| 工具 | `ToolCallingChatOptions` | 通用八项 + `toolCallbacks(List<ToolCallback>)` / `toolContext(Map<String,Object>)` |
| 结构化 | `StructuredOutputChatOptions` | 通用八项 + `outputSchema(String)` |
| 值对象 | `DefaultChatOptions` / `DefaultToolCallingChatOptions` | 不可变实现；`mutate()` 返回同具体类型的 Builder |
| OpenAI | `OpenAiChatOptions`（同时实现工具+结构化两个接口） | 连接组 `baseUrl`/`apiKey`/`credential`/`timeout`/`maxRetries`/`proxy`/`organizationId`；采样组 `logitBias`/`logprobs`/`topLogprobs`/`maxCompletionTokens`/`n`/`seed`/`stop`/`toolChoice`/`parallelToolCalls`；服务组 `metadata`/`user`/`store`/`serviceTier`/`promptCacheKey`/`verbosity`/`reasoningEffort`；内容组 `responseFormat`/`outputModalities`/`outputAudio`/`streamOptions`；逃生口 `customHeaders`/`extraBody` |

判据：**类型声明在哪一层，决定代码的可移植半径**——变量声明成 `ChatOptions.Builder`，只有八项可点；声明成 `OpenAiChatOptions.Builder`，整台 OpenAI 面全开，但换供应商就编译不过。架构师的做法：业务层收 `ChatOptions.Builder`，网关/路由层收 `OpenAiChatOptions.Builder`。

#### 6.6.2 三种设置时机与合并语义

| 入口 | 真实签名 | 接收 | 生效边界 |
|------|---------|------|---------|
| 模型构造 | `OpenAiChatModel.Builder.options(OpenAiChatOptions)` | **build() 后的成品** | 构造时固化：连接三要素（baseUrl/apiKey/timeout/maxRetries/proxy）在 `setupSyncClient`/`setupAsyncClient` 时消费（`OpenAiChatModel.java` L1368-1388）；同一对象成为 `ChatModel.getOptions()` 基线 |
| Client 基线 | `ChatClient.Builder.defaultOptions(ChatOptions.Builder)` | **Builder** | 存为默认请求的 options customizer；**仅当请求没调用 `.options(...)` 时生效**；连续调两次是后者替换前者 |
| 请求级 | `ChatClientRequestSpec.options(B)`，`B extends ChatOptions.Builder<?>` | **Builder** | 每次请求生效；**整体替换** Client 基线（不是属性级合并） |
| Prompt 级 | `new Prompt(messages, chatOptions)` 后 `prompt(Prompt)` | ChatOptions 成品 | 与 Client 基线做 `combineWith`（属性级合并，请求非 null 覆盖） |

最终合并算法（`DefaultChatClientUtils.toChatClientRequest` L101-105 实证）：

```text
finalOptions = chatModel.getOptions().mutate()        // ① 模型基线
        .combineWith(本次请求的 options customizer)    // ② 手工合并
        .build()
```

`combineWith` 的精确语义（`DefaultChatOptionsBuilder` L119-154、`OpenAiChatOptions$AbstractBuilder` L1034-1178）：标量（temperature/topP/maxTokens/seed/reasoningEffort…）**对方非 null 才覆盖**，null 表示"不表态"；`stopSequences` **追加**而非覆盖（`[基线A] + [请求B] = [A, B]`）；Map（`logitBias`/`metadata`/`extraBody`/`customHeaders`）`putAll` 逐键合并，同键请求赢。

运行时实证（/tmp 独立探针：Spy ChatModel 基线 `model-base/temp=0.1/maxTokens=100/stop=[BASE]`，Client 基线 `model=client-default/temp=0.5/maxTokens=200/topP=0.8/stop=[CLIENT]`）：

```text
case1 请求 .options(temp=0.9)   -> model=model-base temp=0.9 maxTokens=100 topP=null
case2 请求不设 options          -> model=client-default temp=0.5 maxTokens=200 topP=0.8
case5 两次 defaultOptions       -> temp=0.1 maxTokens=100 topP=0.8（第二次只剩 topP，其余回落到模型基线）
case6 请求 stop=[REQ]           -> stop=[BASE, REQ]（Client 基线被整体替换）
case7 不设请求 options          -> stop=[BASE, CLIENT]（追加）
```

结论一句话：**"属性级兜底"来自 `ChatModel.getOptions()`，不是 `defaultOptions`**；请求一调用 `.options(...)`，Client 基线整份让位。§6.2 的表述按此校正——原文"请求级与 defaultOptions 属性级合并"只对 `prompt(Prompt-with-options)` 路径成立。这也意味着：需要"Client 基线兜底 + 请求微调"时，用 `prompt(Prompt)` 传 options，或把基线放到模型层，不要指望 `.options()` 只改一个字段。

#### 6.6.3 不可移植字段：逐个定位与替代通道

| 能力 | 2.0.0 暴露位置（Builder 方法） | 语义/边界 | 用不了时 |
|------|-------------------------------|----------|---------|
| logprobs / topLogprobs | `OpenAiChatOptions.Builder.logprobs(Boolean)` / `.topLogprobs(Integer)` | **只发不收**：`OpenAiChatModel` L706-710 把字段写进请求，但响应转换 `buildGeneration`（L355 起）的 metadata 只含 id/role/index/finishReason/refusal/annotations/reasoning-content——**Spring AI 层拿不到 token 级对数概率** | 下沉官方 openai-java SDK 或网关层自采 |
| logitBias | `.logitBias(Map<String,Integer>)` | 逐 token 偏置；OpenAI 专有 | `extraBody` 透传；或供应商自己的 options |
| seed | `.seed(Integer)` | 原样透传给 SDK；是否可复现由供应商决定，兼容端点未必实现 | 应用层幂等键（不能拿 seed 当幂等） |
| responseFormat | `.responseFormat(OpenAiChatModel.ResponseFormat)`；`Type` 三值 TEXT / JSON_OBJECT / JSON_SCHEMA，`builder().type(...).jsonSchema(String)` | 供应商 JSON mode 面 | 可移植路线 `ChatClient.entity()`（[教程 05-SpringAI核心机制/06-结构化输出]）；不支持 JSON_SCHEMA 时退 JSON_OBJECT + 应用侧校验 |
| reasoningEffort | `.reasoningEffort(String)` | 值原样 `toLowerCase()` 后交给 SDK；取值域由供应商定义，跨供应商不保证 | [教程 11-企业级架构主干/14-推理模型与思考预算编程]；`extraBody` 透传私有键 |
| parallelToolCalls | `.parallelToolCalls(Boolean)` | 并行工具调用开关；工具侧的并发与治理另行处理 | 工具编排层限流（[教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]） |
| customHeaders | `.customHeaders(Map<String,String>)` | **每请求生效**：`OpenAiChatModel` L815-816 逐项 `putAdditionalHeader` | OpenAI 兼容端点通用的头注入通道 |
| extraBody | `.extraBody(Map<String,Object>)` | **每请求生效**：L879-882 逐项写入请求体附加属性 | OpenAI 兼容端点的私有参数逃生口；无类型校验，拼错键名=静默无效，需在网关层白名单化 |

一条重要的"可移植 ≠ 语义一致"：`ChatOptions` 有 `topK`，但 `OpenAiChatOptions.getTopK()` **恒返回 null**（源码 L521-524），OpenAI 路径会静默丢弃 topK。可移植的只是"Builder 有这个方法"，各供应商是否兑现要逐个核对。

#### 6.6.4 常见坑

1. **两个 options 入口的接收类型相反**：`ChatClient...options(...)` 收 Builder（传 `.build()` 编译不过），`OpenAiChatModel.Builder.options(...)` 收成品（传 Builder 编译不过）——§6.1 已列签名，本节补"为什么"：前者要参与每请求 `combineWith`，后者在构造时被固化。
2. **连接三要素每请求改不动**：`baseUrl/apiKey/timeout/maxRetries/proxy` 只在 `OpenAiChatModel` 构造时消费；请求级 options 里写这些字段不报错，但**静默无效**。每请求换 Key 走 `credential(BearerTokenCredential.create(Supplier))` 钩子（§6.5）。
3. **maxTokens 与 maxCompletionTokens 同设**：Builder 的 `maxTokens(...)` 在 `maxCompletionTokens` 已存在时只打 WARN 并丢弃前者（源码 L805-816）；但请求构建 L712-717 会把两者都发给 API——两者同时非 null 时供应商可能直接 400。二选一，新代码用 `maxCompletionTokens`。
4. **`defaultOptions` 调两次**：第二次整体替换第一次（探针 case5：只剩第二次设的 `topP=0.8`，其余回落到模型基线），不是叠加。需要多组基线就用 `mutate()` 派生 Client 或把基线放模型层。
5. **`OpenAiChatOptions` 构造后不可变**：没有 setter，`mutate()` 返回 Builder；对成品"改一个字段"必须 `opt.mutate().temperature(0.2).build()`。
6. **stop 与 stopSequences 是同一字段的两个入口**：`getStopSequences()` 内部返回 `stop`（L421-423），Builder 两个方法写同一字段——不要以为设了两组。

#### 6.6.5 三篇分工

| 问题 | 去哪 |
|------|------|
| 温度/topP/topK/惩罚项该取多少、症状是什么 | [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制] |
| 推理模型的思考预算怎么编排、何时该开 | [教程 11-企业级架构主干/14-推理模型与思考预算编程] |
| 参数设在哪一层、怎么合并、哪个字段不可移植 | 本节（§6.6） |

## 7. 多媒体与 Resource 注入

对应官网 prompt 页的 `MediaContent`/`Media` 体系。先校准包名：**`Media` 的全限定名是 `org.springframework.ai.content.Media`**（不在 `model` 包，凭记忆很容易写错）。实证构造方式两种：`new Media(MimeType, Resource)` / `new Media(MimeType, URI)`，或 `Media.builder()`（`mimeType` + `data(Resource|Object|URI)` + `id` + `name`）。

### 7.1 media 的三种重载

`PromptUserSpec.media` 三个重载（实证）：`media(Media...)`、`media(MimeType, URL)`、`media(MimeType, Resource)`。选型：远程 HTTP 图片用 `(MimeType, URL)`；classpath/本地文件/内存字节用 `(MimeType, Resource)`；需要多个媒体或媒体元数据（id/name）时用 `Media.builder()` 组列表再 `media(Media...)`。

### 7.2 企业级全量样例：工单截图审核

场景：运维工单系统把用户上传的报错截图交给多模态模型初审，文本日志一并注入，输出结构化结论。完整类：

```java
// Spring AI 2.0.0
package com.example.agent.media;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

@Service
public class TicketScreeningService {

    private static final MimeType PNG = MimeTypeUtils.IMAGE_PNG;

    private final ChatClient chatClient;

    public TicketScreeningService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /**
     * 内存字节数组路径（如从对象存储下载后的字节流）。
     * 远程 URL 直传的形态见 §4.3 的 media(MimeType, URL) 用法，此处不再重复。
     */
    public String screenByBytes(String userDescription, byte[] imageBytes) {
        ByteArrayResource resource = new ByteArrayResource(imageBytes) {
            @Override
            public String getFilename() {
                return "ticket-screenshot.png";
            }
        };
        Media media = Media.builder()
                .mimeType(PNG)
                .data(resource)
                .name("ticket-screenshot")
                .build();
        return chatClient.prompt()
                .system("你是运维工单初审助手。输出：故障类别|置信度|一句话依据")
                .user(u -> u
                        .text("工单描述：{description}\n请结合截图判断。")
                        .param("description", userDescription)
                        .media(media))
                .call()
                .content();
    }
}
```

跑一次 `screenByBytes("登录页面点提交无响应", bytes)`，输出被 system prompt 钉成三段式（判断结果因截图内容而异——格式预期）：

```text
前端交互故障|0.85|提交按钮事件未触发，截图无报错弹窗
```

**三个坑**：其一，`ByteArrayResource` 必须重写 `getFilename()`，部分供应商按文件名后缀核对媒体类型；其二，媒体走请求体，大图直接推模型既慢又贵——企业级先做缩略/压缩前置处理；其三，`Media` 的 `getData()` 返回 `Object`（URL/Resource/字节的_union_），别假设它一定是某一种类型，日志打印前先判型。


## 8. 多 Advisor 组合

> **延伸**：Advisor 是 Spring AI 的横切扩展位；另一个主攻框架 AgentScope Java 的对应机制是「中间件五阶段」（onReasoning/onActing 挂在循环体内而非请求边上）——两套机制的逐维对照见 [教程 26-AgentScopeJava框架/05-中间件五阶段]。

对应官网 *Advisors*、*Logging*、*Tool Calling*、*Chat Memory* 四节。Advisor 机制本体在 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §2]，此处只解决"组合与治理"。

### 8.1 两个挂载入口与参数传递

Advisor 有两个挂载层级（实证签名）：Builder 级 `defaultAdvisors(...)`（三种重载）与请求级 `advisors(...)`（三种重载，其中 `Consumer<AdvisorSpec>` 形态还能传参）。官网样例的核心信息是 `AdvisorSpec` 的四个方法（javap 实证，**全部返回 `AdvisorSpec` 自身、可链式**）：`param(String, Object)`（逐个加参）/ `params(Map)`（批量加参）/ `advisors(Advisor...)` 与 `advisors(List<Advisor>)`（嵌套补充 Advisor）。param 写入的键值对进入本次请求的 Advisor 上下文（`ChatClientRequest.context()`），链上 Advisor 用 `request.context().get(key)` 读回。会话记忆的标准挂法：

```java
// Spring AI 2.0.0
package com.example.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

@Service
public class ConversationalService {

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;

    public ConversationalService(ChatClient chatClient, ChatMemory chatMemory) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
    }

    public String chat(String conversationId, String userText) {
        return chatClient.prompt()
                .advisors(a -> a
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                        // ChatMemory.CONVERSATION_ID 是必需参数，缺省抛 IllegalArgumentException
                        .param(ChatMemory.CONVERSATION_ID, conversationId))
                .user(userText)
                .call()
                .content();
    }
}
```

记忆是否真挂上了，两轮对话立见（回答文本因模型而异——格式预期）：第一轮 `chat("c1", "我最喜欢的语言是 Java")`，第二轮 `chat("c1", "我刚才说我喜欢什么？")`——回答能复述 "Java"，说明历史消息已进上下文；换一个 conversationId 再问，回答就变成"你还没说过"。

`ChatMemory.CONVERSATION_ID` 常量（实证存在于 `ChatMemory` 接口）是所有 memory Advisor 的必传参数；`MessageWindowChatMemory` 是本地 2.0.0 唯一内置实现，窗口上限用 `MessageWindowChatMemory.builder().maxMessages(20)` 显式配置。记忆持久化与多窗口策略见 [教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储]。

### 8.2 企业级组合链：一次配齐

组合四个已实证的内置 Advisor + 自定义租户 Advisor。Order 约定（内置默认见 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §3]）：安全过滤最先（小 order）、记忆居中、日志最后：

```java
// Spring AI 2.0.0
package com.example.agent;

import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.client.advisor.SafeGuardAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class FullStackClientConfig {

    @Bean
    ChatClient fullStackChatClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultAdvisors(
                        // 1. 敏感词短路：命中即返回固定文案，不进模型
                        SafeGuardAdvisor.builder()
                                .sensitiveWords(List.of("暴力", "违禁"))
                                .failureResponse("该问题超出服务范围。")
                                .order(0)
                                .build(),
                        // 2. 会话记忆：从 ChatMemory 注入历史消息
                        MessageChatMemoryAdvisor.builder(chatMemory)
                                .order(100)
                                .build(),
                        // 3. 日志：链尾记录最终发出的请求与响应
                        SimpleLoggerAdvisor.builder()
                                .order(Integer.MAX_VALUE - 10)
                                .build())
                .build();
    }
}
```

链上三个 Advisor 各司其职，验证各只要一次调用：命中敏感词的请求**不进模型**、直接拿到固定文案"该问题超出服务范围。"（SafeGuardAdvisor 短路，输出确定）；正常请求的回答能接上历史（记忆 Advisor）；每个请求的日志尾部有完整 request/response 打印（日志 Advisor，order 最大、最后执行）。

请求级的动态叠加与参数传递，与 §8.1 的 `advisors(Consumer<AdvisorSpec>)` 形态相同——在业务方法里 `.advisors(a -> a.advisors(tenantAdvisor).param(ChatMemory.CONVERSATION_ID, conversationId).param("tenantId", tenantId))`，租户号经 `.param(...)` 进入 advisor context（TenantQuotaAdvisor 正是从 `request.context()` 读它）；如果工具执行侧也要拿到同一份数据，再另用 `.toolContext(Map.of("tenantId", tenantId))`——那是通往工具执行的另一条通道，与 advisor context 互不相通（边界见本节末尾说明，§12 总装会用到）。配套一个自定义租户 Advisor 的完整实现（`CallAdvisor` 的方法签名已实证：`adviseCall(ChatClientRequest, CallAdvisorChain)` 来自接口本身，`getName()` 来自 `Advisor`，`getOrder()` 来自父接口 `org.springframework.core.Ordered`）：

```java
// Spring AI 2.0.0
package com.example.agent;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.stereotype.Component;

/**
 * 租户配额检查 Advisor：链首拦截，超配额直接短路返回提示（不调 chain.nextCall 即短路）。
 */
@Component
public class TenantQuotaAdvisor implements CallAdvisor {

    @Override
    public String getName() {
        return "TenantQuotaAdvisor";
    }

    @Override
    public int getOrder() {
        return 10; // 晚于 SafeGuard(0)、早于记忆(100)
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        Object tenantId = request.context().get("tenantId");
        if (tenantId == null) {
            throw new IllegalStateException("缺少租户上下文，拒绝调用模型");
        }
        // 配额检查（伪实现：查询台账）
        // if (quotaService.exceeded(tenantId.toString())) { return refuse(request); }
        return chain.nextCall(request);
    }
}
```

> `request.context()` **只**来自 advisors 的 `.param(...)` 键值装配（sources 实证：`ChatClientRequest` 由 `advisorParams` 构造，`context()` 返回 `Map<String, Object>`）；`.toolContext(...)` 走的是 `ToolCallingChatOptions` 的 `toolContext`，供**工具执行**读取——两条通道互不相通：把租户号放 `.toolContext(...)`、再让 Advisor 从 `context()` 读，取到的恒为 `null`。本例的消费者是 Advisor 自己，所以租户号走 `.param(...)`；工具要用的数据才走 `.toolContext(...)`。若你的 Advisor 需要纯消息 metadata，则从 `request.prompt().getInstructions()` 里的 `Message.getMetadata()` 读取。

### 8.3 工具调用的注册与治理（官网 Tool Calling 节）

官网这一节的信息量大且本地 2.0.0 完全吻合（全部实证），企业级要点四条：

1. **默认自动注册**：`.tools(new DateTimeTools())` 时框架自动把 `ToolCallingAdvisor` 挂进链执行工具循环；
2. **全局开关**：`spring.ai.chat.client.tool-calling.enabled=false`（配置键实证自 `ChatClientBuilderProperties$ToolCalling`，前缀 `spring.ai.chat.client`）——工具定义仍会发给模型，但**返回的工具调用不自动执行**，循环由你驱动（HITL 审批场景的核心开关，见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]）；
3. **单次调用开关**：`.advisors(AdvisorParams.toolCallingAdvisorAutoRegister(false))`（`AdvisorParams` 实证存在）；
4. **标记接口抑制**：链上已含实现 `ToolAdvisor` 标记接口的 Advisor 时自动注册被抑制，避免双执行。

```yaml
# application.yml — spring.ai.chat.client 配置族（前缀已实证）
spring:
  ai:
    chat:
      client:
        enabled: true                                  # 是否自动装配 ChatClient.Builder 相关
        tool-calling:
          enabled: true                                # false = 工具调用不自动执行（HITL 场景）
          advisor-order: 0                             # 自动注册的 ToolCallingAdvisor 的 order（框架默认 HIGHEST_PRECEDENCE+300，此处 0 仅为演示自定义）
```

开关是否生效，看一次带 `.tools(new DateTimeTools())` 的请求即可：`enabled=false` 时 DateTimeTools 的方法一行都不会执行——工具调用不进自动执行循环，是否执行、何时执行由你的代码决定（HITL 的完整接法见 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]）。

**顺序与记忆**：这个顺序默认就是对的，**不需要任何调整**——记忆 Advisor 默认 `HIGHEST_PRECEDENCE + 200`，全程最外层（before 先把历史注入请求）；工具循环 `ToolCallingAdvisor` 默认 `HIGHEST_PRECEDENCE + 300`（数值更大、排记忆**内层**，默认值 javap 实证），每轮工具执行都发生在记忆注入之后——工具结果也要进上下文，这一先后由默认值天然保证。`advisor-order` 配置键只在需要把循环再向内/向外挪时才动（如让自定义 Advisor 恰好排进循环旁边一层）；或用 `ChatClient.builder(...)` 五参版本注入自定义 `ToolCallingAdvisor.Builder`。另有一条与顺序无关的官方注意事项（*Implementation Notes*）：工具调用是阻塞执行，ChatClient span 与 tool span 可能不连通——观测侧的接法见 [教程 11-企业级架构主干/04-工具执行可观测与审计]。


## 9. 流式 + 结构化组合

对应官网 *Streaming Responses* 一节。官网样例给的是 Servlet 风格（`flux.collectList().block()`），本项目是 WebFlux 栈——**`block()` 在 EventLoop 线程上是被禁止的**（响应式铁律）。企业级改造：全程保持响应式管道。

### 9.1 官网样例的 WebFlux 化

```java
// Spring AI 2.0.0
package com.example.agent.stream;

import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
public class StreamedEntityController {

    private final ChatClient chatClient;

    public StreamedEntityController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    public record ActorFilms(String actor, List<String> movies) {}

    /**
     * 流式生成 + 结构化转换，全程无 block：
     * BeanOutputConverter 把目标类型的 JSON Schema 注入 prompt（{format} 占位），
     * 模型按 Schema 边流边输出；collectList + join 聚合完整文本后反序列化，返回 Mono。
     * （纯 token 级 SSE 直推的形态见 [教程 05-SpringAI核心机制/08-SSE流式通信 §4]。）
     */
    @GetMapping("/entity")
    public Mono<ActorFilms> entity(@RequestParam String actor) {
        BeanOutputConverter<ActorFilms> converter = new BeanOutputConverter<>(ActorFilms.class);
        Flux<String> tokens = chatClient.prompt()
                .user(u -> u.text("""
                                Generate the filmography for {actor}.
                                {format}
                                """)
                        .param("actor", actor)
                        .param("format", converter.getFormat()))
                .stream()
                .content();
        return tokens
                .collectList()
                .map(list -> converter.convert(String.join("", list)));
    }
}
```

跑起来 curl 一次（聚合完整 JSON 才反序列化，端点响应约需数秒；`actor` 参数与字段值因模型而异——格式预期）：

```bash
curl "http://localhost:8080/entity?actor=Gerald%20Butler"
```

```json
{"actor":"Gerald Butler","movies":["300","Olympus Has Fallen","Geostorm"]}
```

**取舍说明**：流式与结构化天然存在张力——token 级流无法保证中途片段是合法 JSON。三种企业级形态：① 用户体验优先：文本流直推前端，放弃结构化（`/stream/raw`）；② 系统集成优先：等完整 JSON 再反序列化（`/entity`）；③ 双通道：文本流给前端渲染，同时服务端聚合做下游处理。深层原理见 [教程 05-SpringAI核心机制/06-结构化输出 §5]。

### 9.2 ChatClientMessageAggregator：聚合分片拿整体 Usage

流式路径每个分片的 Usage 都是增量/空值，**总成本必须聚合后取**。`ChatClientMessageAggregator`（实证）把 `Flux<ChatClientResponse>` 聚合成终帧并回调：

```java
// Spring AI 2.0.0
package com.example.agent.stream;

import com.example.agent.cost.TenantCostLedger;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class AuditedStreamService {

    private final ChatClient chatClient;
    private final ChatClientMessageAggregator aggregator = new ChatClientMessageAggregator();
    private final TenantCostLedger costLedger;

    public AuditedStreamService(ChatClient chatClient, TenantCostLedger costLedger) {
        this.chatClient = chatClient;
        this.costLedger = costLedger;
    }

    /**
     * 对外仍是 token 级文本流；聚合回调在流完结时执行一次，
     * 从终帧 ChatResponse 拿整体 Usage 记成本台账。
     */
    public Flux<String> streamWithAudit(String tenantId, String userText) {
        Flux<ChatClientResponse> raw = chatClient.prompt()
                .user(userText)
                .stream()
                .chatClientResponse();
        return aggregator
                .aggregateChatClientResponse(raw,
                        finalResponse -> {
                            Usage usage = finalResponse.chatResponse().getMetadata().getUsage();
                            if (usage != null) {
                                costLedger.record(tenantId, finalResponse.chatResponse());
                            }
                        })
                .map(resp -> {
                    if (resp.chatResponse() != null
                            && resp.chatResponse().getResult() != null
                            && resp.chatResponse().getResult().getOutput() != null) {
                        String text = resp.chatResponse().getResult().getOutput().getText();
                        return text == null ? "" : text;
                    }
                    return "";
                })
                .filter(s -> !s.isEmpty());
    }
}
```

```mermaid
sequenceDiagram
    participant C as 调用方
    participant S as AuditedStreamService
    participant CC as ChatClient
    participant M as 模型网关

    C->>S: streamWithAudit(tenant, text)
    S->>CC: prompt().user(text).stream().chatClientResponse()
    CC->>M: 流式请求
    loop 每个分片
        M-->>CC: ChatClientResponse（增量）
        CC-->>S: Flux 帧转发
        S-->>C: 文本增量（map 过滤后）
    end
    M-->>CC: 终帧（完整 ChatResponse + Usage）
    CC-->>S: 终帧
    S->>S: Aggregator 回调：Usage 记台账
    S-->>C: onComplete
```

读图结论：调用方全程只消费文本增量（token 级体验不变），成本台账延后到流完结时一次性入账——聚合发生在 Service 内部，对前端完全透明。


## 10. mutate()：派生多租户 Client

对应官网 *Mutating the ChatClient*。官网结论：`ChatClient.mutate()` 返回携带**该 Client 默认配置**的 `Builder`；`ChatClientRequestSpec.mutate()` 返回携带**该请求当前配置**的 `Builder`。两者都已在本地 jar 实证（均返回 `ChatClient.Builder`）。

### 10.1 为什么多租户首选 mutate 而不是重新 build

`ChatClient.builder(chatModel).defaultSystem(...)...build()` 重新装配要重复所有默认值，租户差异散落各处；`mutate()` 则从基线 Client **复制全部默认值**，只改差异项。租户工厂完整实现：

```java
// Spring AI 2.0.0
package com.example.agent.tenant;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

@Component
public class TenantClientFactory {

    private final ChatClient baselineClient;
    private final Resource tenantSystemTemplate;
    private final Map<String, ChatClient> cache = new ConcurrentHashMap<>();

    public TenantClientFactory(ChatClient baselineClient,
                               org.springframework.beans.factory.annotation.Value(
                                       "classpath:prompts/tenant-system.st") Resource tenantSystemTemplate) {
        this.baselineClient = baselineClient;
        this.tenantSystemTemplate = tenantSystemTemplate;
    }

    /**
     * 基线 Client mutate 出租户专属 Client：
     * 复制基线的 Advisor 链/模板渲染器/基线 options，只覆盖租户差异项。
     * 缓存避免每次请求重复派生；租户配置变更时从缓存移除即可（下次请求重建）。
     */
    public ChatClient forTenant(TenantProfile profile) {
        return cache.computeIfAbsent(profile.tenantId(), id -> {
            ChatClient.Builder derived = baselineClient.mutate();
            // 差异一：租户专属 System Prompt（Resource 模板 + default metadata 记版本）
            derived.defaultSystem(s -> s
                    .text(tenantSystemTemplate)
                    .param("tenantName", profile.displayName())
                    .metadata("tenantId", profile.tenantId())
                    .metadata("promptVersion", profile.promptVersion()));
            // 差异二：租户级模型与预算（defaultOptions 传 Builder）
            derived.defaultOptions(ChatOptions.builder()
                    .model(profile.modelId())
                    .maxTokens(profile.maxOutputTokens()));
            // 差异三：租户级默认工具上下文（进入每个请求的 toolContext 合并视图）
            derived.defaultToolContext(Map.of(
                    "tenantId", profile.tenantId(),
                    "dataRegion", profile.dataRegion()));
            return derived.build();
        });
    }

    public void evict(String tenantId) {
        cache.remove(tenantId);
    }
}

/** 租户画像：配置中心加载的派生参数（非 public 顶级类，与工厂同文件） */
record TenantProfile(
        String tenantId,
        String displayName,
        String promptVersion,
        String modelId,
        int maxOutputTokens,
        String dataRegion
) {}
```

派生是否生效，两个租户各调一次即可分辨：tenantA 的回答带 tenantA 的 System 人格、走 tenantA 的模型与预算，tenantB 同理——两份回答背后是两个从同一基线 mutate 出来的 Client，基线 Advisor 链原样继承（回答内容因模型而异——格式预期）。

使用侧只有一行：`tenantFactory.forTenant(profile).prompt().user(userText).call().content()`——调用方感知不到派生过程，租户差异全部封在工厂内（§12 总装将把它作为主通道传入弹性服务）。

**派生治理三条军规**：① 派生只改差异项，禁止在派生链上重写基线已治理的 Advisor（会静默覆盖治理逻辑）；② 缓存失效要接配置中心事件（租户改模型/改 Prompt 后 `evict`）；③ 派生出的 Client 依然不可变且线程安全，缓存共享没有并发问题。

`ChatClientRequestSpec.mutate()` 的对应场景：一个复杂请求链要派生多个变体（比如同问题分别用两个温度做 A/B），从**请求规格**复制再改参，避免重写整条链。


## 11. 异常谱系与降级

官网参考文档对异常几乎不着一墨——这是"官网样例 → 生产代码"最大的空档，也是本篇必须补齐的章节。以下类名全部经本地 jar 实证。

### 11.1 调用链异常谱系（实证清单）

先看现象再背谱系。把 Demo 1 的工程跑在"密钥无效"的环境里 curl 一次（本机实测，2026-11-07），异常直接冒到 Web 层：

```text
com.openai.errors.UnauthorizedException: 401: Authentication Fails, Your api key: ****KEY} is invalid (request_id: d35a4b43-4d57-44c0-9b0a-f713c50a514e)
```

这是 4xx 语义（鉴权失败）——谱系表第一行 `NonTransientAiException` 管的正是这类错误：**不该重试，要么立刻降级、要么立刻报错**。生产代码要在它冒到用户面前之前接住，怎么接看 §11.2 的分层降级。先记谱系（本地 jar 实证清单）：

| 异常类 | 全限定名（jar） | 语义 | 处置 |
|--------|----------------|------|------|
| `NonTransientAiException` | `org.springframework.ai.retry`（spring-ai-retry-2.0.0.jar） | 非瞬态错误（4xx 语义：鉴权失败/参数非法/额度用尽） | **不重试**，立即降级或报错 |
| `TransientAiException` | `org.springframework.ai.retry` | 瞬态错误（5xx 语义：限流/网关抖动） | 框架已按 `RetryTemplate` 重试，重试耗尽后抛出，业务侧做最终降级 |
| `ToolExecutionException` | `org.springframework.ai.tool.execution`（spring-ai-model-2.0.0.jar） | 工具执行失败 | 由 `ToolExecutionExceptionProcessor` 决定转为模型可见错误文本或上抛 |
| `IllegalStateException` / `IllegalArgumentException` | JDK | 参数装配问题（如缺 `CONVERSATION_ID`、metadata null 值） | 编码期修复，不应出现在生产流量 |

两点框架事实（实证自 `RetryUtils` 与自动配置 jar）：其一，重试模板是 **Spring Framework 自带的 `org.springframework.core.retry.RetryTemplate`**（不是 spring-retry 库的类）；其二，重试策略可经 `spring.ai.retry.*` 配置调整（`SpringAiRetryProperties` 前缀实证）：`max-attempts`、`backoff.*`、`on-http-codes`、`exclude-on-http-codes`、`on-client-errors`。`spring-ai-retry` 由 `spring-ai-starter-model-openai` 传递引入，无需额外依赖。

```yaml
# application.yml — 重试策略（键名实证自 SpringAiRetryProperties）
spring:
  ai:
    retry:
      max-attempts: 3                # 默认值之外的企业收敛：快速失败，降级接管
      backoff:
        initial-interval: 2s
        multiplier: 2
      on-client-errors: false        # 4xx 不重试（默认即 false，显式声明防漂移）
```

### 11.2 分层降级：完整服务

降级阶梯：**同模型重试（框架）→ 备用模型（代码）→ 兜底文案（代码）**。全量实现：

```java
// Spring AI 2.0.0
package com.example.agent.fallback;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class ResilientCompletionService {

    private static final Logger log = LoggerFactory.getLogger(ResilientCompletionService.class);
    private static final String FALLBACK_TEXT =
            "服务繁忙，请稍后重试；已为您创建跟进工单。";

    private final ChatClient primaryClient;   // 主模型（如 deepseek-chat）
    private final ChatClient backupClient;    // 备用模型（如本地 vLLM，见 §2.4 装配）

    public ResilientCompletionService(@Qualifier("defaultChatClient") ChatClient primaryClient,
                                      @Qualifier("vllmChatClient") ChatClient backupClient) {
        this.primaryClient = primaryClient;
        this.backupClient = backupClient;
    }

    /** 便捷入口：使用类内装配的主备 client，统一给 2K 输出预算 */
    public Mono<String> complete(String tenantId, String userText) {
        return complete(primaryClient, backupClient, tenantId, userText,
                ChatOptions.builder().maxTokens(2048));
    }

    /** 通用入口：主备 client 与运行时 options 均由调用方决定（供 §12 总装层使用） */
    public Mono<String> complete(ChatClient primary, ChatClient backup,
                                 String tenantId, String userText,
                                 ChatOptions.Builder<?> runtimeOptions) {
        return Mono.fromCallable(() -> tryCall(primary, userText, runtimeOptions))
                .onErrorResume(NonTransientAiException.class, e -> {
                    // 4xx 语义：主模型侧不可恢复（鉴权/额度）→ 直接切备用模型
                    log.warn("[fallback] primary non-transient failure, switch backup. tenant={}", tenantId, e);
                    return Mono.fromCallable(() -> tryCall(backup, userText, runtimeOptions));
                })
                .onErrorResume(TransientAiException.class, e -> {
                    // 5xx 语义：框架重试已耗尽 → 备用模型再兜一次
                    log.warn("[fallback] primary transient exhausted, switch backup. tenant={}", tenantId, e);
                    return Mono.fromCallable(() -> tryCall(backup, userText, runtimeOptions));
                })
                .onErrorResume(e -> {
                    // 双通道皆失败 → 兜底文案 + 告警（生产接告警通道）
                    log.error("[fallback] all channels failed. tenant={}", tenantId, e);
                    return Mono.just(FALLBACK_TEXT);
                })
                .timeout(Duration.ofSeconds(60));
    }

    private String tryCall(ChatClient client, String userText, ChatOptions.Builder<?> runtimeOptions) {
        return client.prompt()
                .user(userText)
                .options(runtimeOptions)
                .call()
                .content();
    }
}
```

主模型限流、备用接管时，控制台看到的日志行（`log.warn` 格式由代码定死；异常栈随真实错误而异——格式预期）：

```text
WARN  [fallback] primary transient exhausted, switch backup. tenant=tenant-demo
```

**设计要点**：① `NonTransient` 与 `Transient` 分开捕获——前者连重试都不该发生，切备用要快；后者已经历框架重试，再给备用通道是最后机会；② 兜底文案是产品决策不是技术决策，必须可配置且带工单闭环；③ `Mono.fromCallable` 把阻塞调用包进响应式世界，WebFlux 栈下若担心 EventLoop 占用，用 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`（底层 `ChatModel.call` 是阻塞 HTTP）。

### 11.3 流式路径的异常与部分结果

流式的失败发生在**已输出若干 token 之后**——前端已经渲染了半截答案。处置原则：`onErrorResume` 回退成一条 SSE 错误事件（前端能识别的错误帧），而不是让连接异常断开；已输出的部分结果按业务决定"保留 + 标注不完整"或"作废"。完整的流式降级模式在 [教程 05-SpringAI核心机制/08-SSE流式通信 §10]，此处给最小骨架：

```java
// Spring AI 2.0.0 — 流式降级骨架（完整可编译类）
package com.example.agent.fallback;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class StreamFallbackService {

    public Flux<String> streamWithFallback(ChatClient chatClient, String userText) {
        return chatClient.prompt()
                .user(userText)
                .stream()
                .content()
                .onErrorResume(e -> Flux.just("[ERROR] 生成中断，请重试"));
    }
}
```


### 11.4 框架内置重试：spring.ai.retry.*（开箱就有，先知道再谈覆盖）

很多团队默认"重试是 Resilience4j 的事"——**2.0.0 自动配置自带一层重试**（`spring-ai-autoconfigure-retry` 模块，配置元数据实证 7 键）：

| 配置键 | 默认值 |
|--------|--------|
| `spring.ai.retry.max-attempts` | **10** 次 |
| `spring.ai.retry.backoff.initial-interval` | 2s |
| `spring.ai.retry.backoff.multiplier` | 5 |
| `spring.ai.retry.backoff.max-interval` | 封顶值 |
| `spring.ai.retry.on-client-errors` | false（4xx 不重试，5xx/网络错误重试） |
| `spring.ai.retry.on-http-codes` / `exclude-on-http-codes` | 精确圈定重试的 HTTP 状态码 |

两个直接后果：

- **什么都没配的 demo 也在默默重试到 10 次**——演示超时行为时先把 `max-attempts` 调成 1，否则"一次调用卡 20 秒"的现象是这层重试在作怪；
- 生产上要不要这层、与 Resilience4j 怎么分层（框架层管瞬时错误、业务层管熔断降级），判据与完整容错体系见 [教程 11-企业级架构主干/11-容错与弹性设计]。

## 12. 企业级整合：一个完整的 ChatCompletionService

把 §2–§11 的所有能力拧进一个类：基线装配（defaultSystem Resource 化 + defaultOptions 基线 + 全栈 Advisor）、租户路由（mutate 工厂）、运行时调参、成本归因、流式审计、分层降级。这是本篇的"总装车间"：

```java
// Spring AI 2.0.0
package com.example.agent;

import com.example.agent.cost.TenantCostLedger;
import com.example.agent.fallback.ResilientCompletionService;
import com.example.agent.stream.AuditedStreamService;
import com.example.agent.tenant.TenantClientFactory;
import com.example.agent.tenant.TenantProfile;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 总装服务：调用方只面对业务语义（租户 + 意图 + 文本），
 * 模型路由/预算/观测/降级全部在本类与下游组件内闭环。
 */
@Service
public class EnterpriseChatFacade {

    /** 业务意图 -> 采样参数的映射（独立成表，调优时只改这里） */
    public enum Intent { CHAT, EXTRACT, CREATE }

    private final TenantClientFactory tenantFactory;
    private final ChatClient backupClient;               // 备通道（§2.4 装配的 vLLM client）
    private final ResilientCompletionService resilientService;
    private final AuditedStreamService auditedStreamService;

    public EnterpriseChatFacade(TenantClientFactory tenantFactory,
                                @org.springframework.beans.factory.annotation.Qualifier("vllmChatClient")
                                ChatClient backupClient,
                                ResilientCompletionService resilientService,
                                AuditedStreamService auditedStreamService) {
        this.tenantFactory = tenantFactory;
        this.backupClient = backupClient;
        this.resilientService = resilientService;
        this.auditedStreamService = auditedStreamService;
    }

    public Mono<String> complete(TenantProfile profile, Intent intent, String userText) {
        // 意图 -> 采样参数（调优时只改这张映射）
        ChatOptions.Builder<?> options = switch (intent) {
            case CHAT -> ChatOptions.builder().temperature(0.7);
            case EXTRACT -> ChatOptions.builder().temperature(0.1);
            case CREATE -> ChatOptions.builder().temperature(0.9);
        };
        // 主通道 = 租户派生 client（defaultSystem/defaultToolContext 已由工厂注入），
        // 备通道 = 独立 vLLM client；意图 options 透传主备两跳，降级策略见 §11
        ChatClient tenantClient = tenantFactory.forTenant(profile);
        return resilientService.complete(tenantClient, backupClient,
                profile.tenantId(), userText, options);
    }

    public Flux<String> stream(TenantProfile profile, String userText) {
        return auditedStreamService.streamWithAudit(profile.tenantId(), userText);
    }
}
```

总装的运行形态（日志与回答随请求而异——格式预期）：`complete(proProfile, CREATE, "写一段产品文案")` 一条链上依次经过租户派生 → 意图温度 → 主模型调用；主模型不可用时日志出现 `[fallback]` 行、回答来自 vLLM 备通道；`stream(profile, text)` 则是 token 级文本流，流完结时 `[cost]` 台账行照记。

> 总装要领：`complete()` 一条链上同时落位四层能力——租户派生（§10 的工厂）、运行时调参（§6 的意图 options）、成本与审计（§3/§9 的台账与聚合）、弹性降级（§11 的主备切换）。每层各是一个稳定签名的组件，调优只动映射表，扩容只加通道。


## 13. 官网样例 → 企业级改造对照表

| 官网样例（chatclient.html / prompt.html） | 官网形态 | 本篇改造位置 | 改造要点 |
|------------------------------------------|---------|-------------|---------|
| `MyController` 注入 Builder 直接用 | 片段，Controller 持 client | §2.1 | Service 层收口 + 统一装配默认 Advisor |
| 两个 ChatClient Bean | 无 `@Primary`，注入会冲突 | §2.2 | `@Primary` + `@Qualifier` + Builder 级 defaultOptions |
| 多模型五参 builder 大样例 | 全手工复刻自动配置 | §2.3 | 表格化五参槽位 + 两参简化路径 |
| Groq/GPT-4 双端点 | `System.getenv` + 方法内建 client | §2.4 | Bean 化 + `${ENV_VAR}` 占位 + 兼容网关注释 |
| `chatResponse()` 取回 | 只演示调用 | §3.2 | Usage → 租户成本台账完整服务 |
| `chatClientResponse()` | 文字提及 | §3.3 | Advisor 上下文出口说明 |
| `entity(..., EntityParamSpec)` | 片段 | §3.4 | 可靠性开关 + `AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT` |
| 流式 + `BeanOutputConverter` | `collectList().block()` | §9.1 | WebFlux 无 block 化 + 双通道形态 |
| `{composer}` 模板 | 片段 | §5.2 | 两条模板路径的分工 |
| `<>` 自定义分隔符 | 片段 | §5.4 | JSON 冲突场景 + NoOp 渲染器 |
| message metadata 四段 | 逐条/批量/default/校验 | §4.4 | 审计与灰度的企业用途 + 与 toolContext 边界 |
| pirate defaultSystem | 字符串硬编码 | §4.1 | Resource 化 + profile 多环境 |
| voice defaultSystem 参数 | 片段 | §4.2 | 灰度变量 + 悬空参数防炸 |
| Advisor 组合 + `CONVERSATION_ID` | 片段 | §8.1–8.2 | 四 Advisor 组合 + Order 约定 |
| 工具自动注册治理 | 配置键与 AdvisorParams | §8.3 | HITL 开关 + 顺序治理 |
| `mutate()` | 文字说明 | §10 | 租户 Client 工厂 + 派生军规 |
| `PromptTemplate`（adjective/topic） | `chatModel.call` 底层 | §5.2 | 与 ChatClient 链路径的分工 |
| Resource 模板（SystemPromptTemplate） | 片段 | §5.5 | 两条路径写法 + `prompt(Prompt)` 整装 |
| `MultiModelService` try/catch | 兜底 catch Exception | §11.2 | 异常谱系分层降级（NonTransient/Transient 分治） |


## 14. 官网参考文档与本地 2.0.0 jar 的实证差异清单

按 API 真实性铁律 0，以下差异点全部经 `javap` 对本地 jar 核实。**写代码以本清单为准**：

| # | 官网写法（docs.spring.io 当前页面） | 本地 2.0.0 实证 | 结论 |
|---|-----------------------------------|----------------|------|
| 1 | `defaultOptions(ChatOptions chatOptions)` 接收对象 | `ChatClient$Builder.defaultOptions(ChatOptions$Builder)` 接收 Builder | **以 jar 为准**：传 `ChatOptions.builder()...` 不调 `build()` |
| 2 | ChatMemory 仓库列表含 Jdbc/Redis/Cassandra/Neo4j/Mongo | `spring-ai-model-2.0.0.jar` 核心包仅内置 `InMemoryChatMemoryRepository`；但五个仓储模块/ starter 均在 2.0.0 BOM（独立构件，非更高版本；JDBC 已拉 jar javap 实证可用） | **官网为 2.0.0 内容（独立仓储模块）**：JDBC 可直接引入采用；Redis/Cassandra/Neo4j/Mongo 先 `mvn dependency:get` 拉包 javap 再用，急用时自研 `implements ChatMemoryRepository` |
| 3 | `spring.ai.chat.client.enabled` 等 | `ChatClientBuilderProperties.CONFIG_PREFIX = "spring.ai.chat.client"`，子属性 `enabled`、`tool-calling.enabled`、`tool-calling.advisor-order` 均实证存在 | 一致，可放心使用 |
| 4 | `.options(OpenAiChatOptions.builder()....build())`（`OpenAiChatModel.builder()` 链） | `OpenAiChatModel$Builder.options(OpenAiChatOptions)` 接收 build 后对象 | 一致；但注意与 `ChatClientRequestSpec.options(B)` 语义相反 |
| 5 | `AdvisorParams.toolCallingAdvisorAutoRegister(boolean)` | 实证存在（另有 `ENABLE_NATIVE_STRUCTURED_OUTPUT` 常量与已废弃别名的 `toolCallAdvisorAutoRegister`） | 可用 |
| 6 | 五参 `ChatClient.builder(chatModel, obsReg, ...)` | 实证存在（含 `ToolCallingAdvisor.Builder<?>` 第 5 参） | 可用 |

方法学提醒：`docs.spring.io/spring-ai/reference/...` 不带版本号的 URL 始终指向最新 main 分支；本地 `pom.xml` 锁定 2.0.0 时，**任何官网样例写入文档前必须先 `javap` 本地 jar 核对签名**。基线沉淀见 `scripts/api-baseline-spring-ai-2.0.0.md`。


## 15. 常见误区清单

1. **import 导错包**：`ResponseEntity`（ChatClient 的 record）≠ `org.springframework.http.ResponseEntity`；`Media` 在 `org.springframework.ai.content` 而非 `model` 包。
2. **`options()` 传错类型**：ChatClient 链上传 Builder（不 build），`OpenAiChatModel.Builder.options` 传对象（build 后）。两处语义相反，靠编译错误兜底不可靠（泛型 B 的报错信息很绕）。
3. **JSON 撞花括号**：Prompt 里的 JSON 示例在默认 ST4 渲染下炸模板。要么换 `<>` 分隔符，要么 Java 侧拼好 + `NoOpTemplateRenderer`。
4. **metadata 与 toolContext 混用**：metadata 是消息级溯源（服务端消费），toolContext 才进工具执行上下文。租户号想被工具拿到，放 toolContext。
5. **流式 `block()`**：WebFlux 栈 EventLoop 上禁止 block；聚合用 `collectList().map(...)` 或 `ChatClientMessageAggregator`。
6. **流式成本漏记**：分片 Usage 不是总账，必须聚合终帧取 Usage（§9.2）。
7. **多 Bean 忘 `@Primary`**：多个 ChatClient/ChatModel Bean 时启动即冲突；`@Qualifier` 全程显式。
8. **降级笼统 catch Exception**：`NonTransientAiException`（4xx 快速切备）与 `TransientAiException`（重试耗尽再切备）处置策略不同，分开捕获。
9. **悬空模板参数**：defaultSystem 的 `{param}` 无默认值时，模板校验直接抛异常；灰度参数必须有兜底。
10. **ByteArrayResource 不带文件名**：多模态字节数组不重写 `getFilename()`，部分供应商拒收或识别错媒体类型。


## 16. 企业级应用场景

> **本节做什么**：前文（§2-§12）回答了"官网每个样例怎么升级为企业级写法"；本节回答"真实企业里谁在用这套 API、卡在哪、靠本篇哪个技术点接住"。§16.1 是看图题（每个行业的现场长什么样），§16.2 是动手题（四个最常见的落地形态，每个配一个照抄即跑的基础 demo）——demo 只用本篇已讲过的 API（零新主张），工程口径与本仓 testNN 系列一致（同款样例见 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §9]）。读完你应该能对任何新对话业务脱口说出"Client 怎么装配、出口选哪个、异常怎么兜"。

### 16.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI 对话产品（智能客服/助手） | C 端用户问一句答一句，运营要按租户/渠道算成本 | `content()` 只要文本——成本台账无从谈起，审计也没有抓手 | 出口选型（§3.1）：成本归因用 `chatResponse()` 取 Usage（§3.2），审计用 `chatClientResponse()` 拿 Advisor 上下文（§3.3） |
| 多租户 SaaS（AI 客服/AI 写作） | 几百个企业租户共用一套对话服务，各有人格、模型档位与输出预算 | 每租户重新 `builder()` 装配，默认值散落各处，改一处漏三处 | `mutate()` 派生租户 Client（§10）——复制基线全部默认值只改差异项；租户级配额治理 → [教程 11-企业级架构主干/07-多租户隔离与资源治理] |
| 营销文案/内容生成平台 | 按商品名 + 风格 + 卖点批量出推广文案 | 文案模板硬编码在业务代码里，运营改一句措辞就要发版 | 链上模板渲染（§5.2）：模板与参数分离；模板文件化走 Resource 双模板（§5.5） |
| 模型路由网关（成本治理） | 免费档走小预算、付费档高预算、创作任务临时提温 | 模型名/参数硬编码，换档要改代码重新发布 | 运行时 options 覆盖（§6.1/§6.2）+ 租户级路由整合（§6.4）：意图→参数映射独立成表，调优只改映射 |
| 评测/回归平台 | 每晚跑评测集，产出结构化得分与成本报表 | 得分要结构化、Usage 要总账，两样还常在不同出口里 | `entity()`/`responseEntity()`（§3.1/§3.4）拿结构化得分 + `ChatClientMessageAggregator` 聚合流式总 Usage（§9.2）；评测方法论 → [教程 05-SpringAI核心机制/15-评估测试Evaluation] |
| 内部知识助手（RAG 底座） | 员工问答助手，要挂记忆、安全过滤、日志多个 Advisor | Advisor 挂载散落在各端点，漏挂一个就是线上事故 | `defaultAdvisors` 统一挂载 + 组合链（§8.1/§8.2）；RAG 管线本体 → [教程 05-SpringAI核心机制/12-模块化RAG与RetrievalAugmentationAdvisor] |
| LLM 网关/Agent 网关 | 全公司对话流量统一出口，上游会鉴权失败、限流、宕机 | 笼统 `catch (Exception)` 一把抓——4xx 该快速失败、5xx 该切备，处置混在一起 | 异常谱系分清语义（§11.1）+ 分层降级阶梯（§11.2）+ 框架内置重试边界（§11.4）；完整容错体系 → [教程 11-企业级架构主干/11-容错与弹性设计] |
| 代码审查/工单分类机器人 | 固定角色人格（评审员/分类器）+ 灰度实验新 Prompt | 人格写死在字符串里，灰度换版本无标记、出了问题回不到旧版 | `defaultSystem` 基线（§4.1）+ 带参数 defaultSystem 做灰度变量（§4.2）+ promptVersion 进 metadata（§4.4） |
| 跨境多语言客服/多端点接入 | DeepSeek/Groq/自建 vLLM 多家混接，按语言或区域分流 | 多端点配置互相踩、密钥硬编码泄露风险 | 多 OpenAI 兼容端点装配（§2.4）：密钥全环境变量化、每端点独立模型实例 |
| 多模态工单审核 | 用户上传截图，模型判断内容合规并出处置建议 | 图片怎么进 Prompt、字节数组供应商拒收 | media 三种重载 + 工单截图审核全量样例（§7.1/§7.2，含 ByteArrayResource 必须带文件名的坑） |
| 对话审计合规（金融/医疗留存） | 每条消息带租户号/用户号/模型版本溯源标记 | 标记想跟着消息走却无处安放，和工具上下文混为一谈 | message metadata 体系（§4.4）：metadata 管消息级溯源，toolContext 管工具执行上下文（§15 误区四） |
| 流式对话产品 | 回答逐字出字，断流要兜底、成本要总账 | 流式分片的 Usage 不是总账，断流后连接异常断开 | stream 三出口（§3.5）+ WebFlux 化（§9.1）+ 流式降级回错误帧（§11.3）；SSE 工程化 → [教程 05-SpringAI核心机制/08-SSE流式通信] |

> 共同判据一眼看穿：上表每一行落点都是同一套装配哲学——**一个不可变单例 Client 做底座（§2.5 误区二），差异用派生（§10）、运行时参数（§6）、Advisor 挂载（§8）、异常阶梯（§11）四件工具接**。新业务来了先问差异属于哪一类，再选工具；四件都接不住才考虑重新装配。

### 16.2 重点场景 × 基础 demo：照抄就能跑

四个最常见的落地形态，每个场景配一个**基础 demo**——不是项目级代码，是"一个启动类 + 一个配置类 + 几个小 Controller + 一条 curl"的最小实践件。每个 demo 都是**自包含小工程**：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。四个场景共用一个工程（骨架在场景一之前建好），场景间互不干扰。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test40`、启动类 `ApplicationTest40`、路由前缀 `/test40/**`、profile 名与配置文件名 `application-test40.yaml` 逐字一致；工程号本身可以换，自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

demo 骨架目录树（四个场景共用这一个工程）：

```text
src/main/java/test/test40/
├── ApplicationTest40.java              # 启动类：挂 profile test40（下文给全文）
├── config/
│   └── ChatConfig.java                 # 基线 Client 统一装配：四个场景共用这一个 Bean（下文给全文）
└── controller/
    ├── TenantChatController.java       # 场景一：mutate() 派生多租户 Client（场景一全文）
    ├── ModelRouteController.java       # 场景二：运行时 ChatOptions 模型路由（场景二全文）
    ├── MarketingCopyController.java    # 场景三：模板化文案生成（场景三全文）
    └── FallbackChatController.java     # 场景四：模型不可用时的降级出口（场景四全文）
src/main/resources/
└── application-test40.yaml             # profile 配置：DeepSeek 连接三要素 + exclude 清单（下文给全文）
```

**骨架三件套（先建好，四个场景共用）**——启动类全文：

```java
// test/test40/ApplicationTest40.java —— 启动类：profile 与配置文件名逐字自洽
package test.test40;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 00 篇·企业级场景基础 demo
 * 场景一 租户派生 / 场景二 模型路由 / 场景三 模板文案 / 场景四 降级出口
 */
@SpringBootApplication
public class ApplicationTest40 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest40.class);
        application.setAdditionalProfiles("test40");   // 挂上 application-test40.yaml
        application.run(args);
    }
}
```

基线装配全文（§2.1 的企业级改造点落在 demo 里的样子——一处装配、处处注入，§2.5 误区一）：

```java
// test/test40/config/ChatConfig.java —— 基线 Client 统一装配：四个场景共用这一个 Bean
package test.test40.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 基线装配：自动配置已提供 ChatClient.Builder（单模型场景），
 * 这里在 Builder 上构建唯一 ChatClient Bean。
 * 连接三要素（端点/密钥/模型）不在代码里写死，全部来自 application-test40.yaml。
 */
@Configuration
public class ChatConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}
```

`src/main/resources/application-test40.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/安全等依赖，要么上下文起不来、要么所有端点被 401 拦截；**OpenAiChatAutoConfiguration 特意不在清单里**，因为 demo 要用 ChatClient 调 DeepSeek，只关掉同模块用不上的媒体类自动配置。不带这些依赖的极简工程，多余排除项不生效也无害）：

```yaml
server:
  port: 8081                                    # 单机同时只跑一个 demo 工程
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com        # DeepSeek 兼容 OpenAI 协议端点（base-url 决定前缀，chat 路径由 SDK 承载）
      api-key: ${DEEPSEEK_API_KEY}              # 密钥走环境变量，不落明文
      chat:
        model: deepseek-flash                   # 基线模型：场景一租户派生会按档位覆盖，场景二/三直接用它
  autoconfigure:
    exclude:
      # —— 数据访问族：demo 不落库，关掉后上下文不因缺数据源配置而启动失败 ——
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # —— 安全族：不排除则所有 /test40/** 端点被 401 拦截，curl 全部打不进来 ——
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # —— OpenAI 模块族：只保留 Chat 自动配置（demo 要调 DeepSeek），其余媒体能力全部关闭 ——
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # —— MCP 族：本 demo 不接 MCP，客户端与服务端自动配置一并关闭 ——
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration
```

**场景一：多租户 SaaS 的 ChatClient 派生——`mutate()` 复制基线，只改差异项**

- **业务现场**：SaaS 厂商给几十个企业租户提供 AI 客服，acme 是免费档（简短客服人格 + 小输出预算），globex 是尊享档（资深顾问人格 + 大预算），未来还要按档位换模型。
- **痛点**：每租户 `ChatClient.builder(chatModel)` 重新装配，人格、模型、预算的默认值在几十个工厂方法里各抄一份——改一处基线漏三处（§10.1 开篇的问题原型）。
- **落点**：基线 Client 全租户共享，`mutate()` 派出租户专属 Client，派生缓存 `computeIfAbsent` 保证每租户只派生一次（§10.1）；租户级 System Prompt 用带参数的 `defaultSystem` 在派生期就渲染定稿（§4.2）。
- **设计要点**：派生只改差异项（人格/预算），其余默认值全部继承基线；租户画像（`TenantProfile`）是 record 载荷，真实项目从配置中心加载、变更时 `evict` 失效缓存（§10.1 派生治理三条军规）。

场景一 controller 全文：

```java
// test/test40/controller/TenantChatController.java —— 场景一：多租户 SaaS 的 ChatClient 派生
package test.test40.controller;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景一：每个租户一份专属 Client——从同一基线 mutate() 派生（§10.1）。
 * 基线 Bean 全租户共享，租户差异（人格/模型/预算）封在派生工厂内，
 * 调用方只说"租户号 + 问题"，感知不到派生过程。
 */
@RestController
@RequestMapping("/test40/tenant")
public class TenantChatController {

    /** 租户画像：真实项目从配置中心加载，demo 内置两个租户看差异（record 载荷嵌套进唯一生产者） */
    private record TenantProfile(String tenantId, String tenantName, String persona, String modelId, int maxOutputTokens) {}

    private final ChatClient baselineClient;                       // 基线 Client：不可变、线程安全，全租户共享
    private final Map<String, ChatClient> cache = new ConcurrentHashMap<>();   // 派生缓存：每租户只派生一次

    public TenantChatController(ChatClient chatClient) {
        this.baselineClient = chatClient;
    }

    private TenantProfile profileOf(String tenantId) {
        return switch (tenantId) {
            // 免费租户：轻量客服人格 + 标准模型 + 小输出预算
            case "acme" -> new TenantProfile("acme", "acme", "你是 {tenantName} 公司的在线客服，回答不超过 30 字", "deepseek-chat", 200);
            // 付费租户：资深顾问人格 + 大输出预算（模型名按租户档位写死在画像里，真实系统在此按档位换模型）
            case "globex" -> new TenantProfile("globex", "globex", "你是 {tenantName} 集团的资深顾问，回答不超过 60 字", "deepseek-chat", 500);
            // 未知租户按免费档兜底——派生参数必须有默认值（§15 误区九：悬空模板参数必炸）
            default -> new TenantProfile(tenantId, tenantId, "你是 {tenantName} 公司的在线客服，回答不超过 30 字", "deepseek-chat", 200);
        };
    }

    /** 派生工厂：computeIfAbsent 保证并发下同一租户只派生一次；派生只改差异项，其余默认值全部继承基线 */
    public ChatClient forTenant(TenantProfile profile) {
        return cache.computeIfAbsent(profile.tenantId(), id -> {
            ChatClient.Builder derived = baselineClient.mutate();   // 复制基线全部默认值（§10.1）
            // 差异一：租户专属 System Prompt——模板变量在派生期就渲染定稿（§4.2 的带参 defaultSystem）
            derived.defaultSystem(s -> s
                    .text(profile.persona())
                    .param("tenantName", profile.tenantName()));
            // 差异二：租户级模型与预算（defaultOptions 传 Builder，不调 build()——§6.1 的签名铁律）
            derived.defaultOptions(ChatOptions.builder()
                    .model(profile.modelId())
                    .maxTokens(profile.maxOutputTokens()));
            return derived.build();
        });
    }

    @GetMapping("/chat")
    public String chat(@RequestParam String tenantId, @RequestParam String q) {
        // 使用侧只有一行（§10.1）：租户差异全部封在工厂内
        return forTenant(profileOf(tenantId)).prompt().user(q).call().content();
    }
}
```

✅ **跑一下**：先起 `ApplicationTest40`（控制台见 `Netty started on port 8081` 即成功）。中文参数要 URL 编码后放进 curl（query 里写中文原文会被 Netty 以 400 拒绝——HTTP 请求行只收 ASCII），下面命令已编码好，照抄即可。两个租户各问同一句"你是谁"（`q=%E4%BD%A0%E6%98%AF%E8%B0%81`）：

```bash
curl "http://localhost:8081/test40/tenant/chat?tenantId=acme&q=%E4%BD%A0%E6%98%AF%E8%B0%81"
curl "http://localhost:8081/test40/tenant/chat?tenantId=globex&q=%E4%BD%A0%E6%98%AF%E8%B0%81"
```

预期输出（本机实测实例，2026-11-10；**自然语言内容每次生成不同，以实际返回为准**——固定不变的形态是：acme 的回答自称"客服"、globex 的回答自称"顾问"，人格差异肉眼可辨）：

```text
我是acme公司的在线客服，很高兴为您服务。
我是全球集团（Globex）的资深顾问，可为您提供业务咨询与解决方案。
```

两份回答背后是两个从同一基线 `mutate()` 出来的 Client——基线装配只写一份，租户差异全部封在工厂里。若回答人格不对，先查 `profileOf` 的 persona 文本与 `{tenantName}` 参数是否对得上（§4.2 的带参 defaultSystem）。

**场景二：模型路由网关——一个 Client 服务所有意图，参数映射独立成表**

- **业务现场**：对话网关后接同一个模型端点，但意图不同采样策略不同：抽取类（从文本提人名/字段）要低温求稳，创作类（写文案/口号）要高温求活，普通对话折中。
- **痛点**：参数写死在每次调用里——调优时到处改；或者反过来为每个意图建一个 Client Bean，装配面膨胀。
- **落点**：单例 Client + 请求级 `options()` 覆盖（§6.1），意图→参数映射独立成 switch 表（§6.4 的调优正位）；`options()` 收 **Builder 本身不调 `build()`**（§6.1 的最重要一处实证修正）。
- **设计要点**：请求级只写本次有意图的项，其余字段由基线兜底（§6.2 合并语义）；调优时只改那张映射表，不动业务代码。

场景二 controller 全文：

```java
// test/test40/controller/ModelRouteController.java —— 场景二：模型路由网关（运行时 ChatOptions 覆盖）
package test.test40.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景二：一个 Client 服务所有意图——路由不靠换 Client，靠请求级 options（§6.1/§6.2）。
 * 决策类任务低温求稳、创作类任务高温求活，参数映射独立成表：调优只改这张映射（§6.4）。
 */
@RestController
@RequestMapping("/test40/route")
public class ModelRouteController {

    private final ChatClient chatClient;   // 单例 Client：不可变、线程安全（§2.5 误区二）

    public ModelRouteController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @GetMapping("/complete")
    public String complete(@RequestParam(defaultValue = "CHAT") String intent,
                           @RequestParam String q) {
        // 意图 -> 采样参数映射（§6.4 的调优正位：EXTRACT 抽取求稳 0.1 / CREATE 创作求活 0.9 / CHAT 对话折中）
        ChatOptions.Builder<?> options = switch (intent) {
            case "EXTRACT" -> ChatOptions.builder().temperature(0.1).maxTokens(300);
            case "CREATE" -> ChatOptions.builder().temperature(0.9).maxTokens(500);
            default -> ChatOptions.builder().temperature(0.7).maxTokens(300);
        };
        // options() 收 Builder 本身，链上见不到 build()——§6.1 的最重要一处实证修正
        return chatClient.prompt()
                .user(q)
                .options(options)
                .call()
                .content();
    }
}
```

✅ **跑一下**：同一句话换意图调（EXTRACT 的 q 编码后是"从下面句子抽取人名，只输出JSON：张三和李四在北京吃火锅"）：

```bash
curl "http://localhost:8081/test40/route/complete?intent=EXTRACT&q=%E4%BB%8E%E4%B8%8B%E9%9D%A2%E5%8F%A5%E5%AD%90%E6%8A%BD%E5%8F%96%E4%BA%BA%E5%90%8D%EF%BC%8C%E5%8F%AA%E8%BE%93%E5%87%BAJSON%EF%BC%9A%E5%BC%A0%E4%B8%89%E5%92%8C%E6%9D%8E%E5%9B%9B%E5%9C%A8%E5%8C%97%E4%BA%AC%E5%90%83%E7%81%AB%E9%94%85"
curl "http://localhost:8081/test40/route/complete?intent=CREATE&q=%E7%BB%99%E4%B8%80%E6%AC%BE%E5%92%96%E5%95%A1%E5%BA%97%E5%86%99%E4%B8%80%E5%8F%A5%E5%BC%80%E4%B8%9A%E5%AE%A3%E4%BC%A0%E8%AF%AD"
```

预期输出（本机实测实例；文本每次生成不同，以实际返回为准——固定形态是：EXTRACT 出严格短 JSON，CREATE 出成句的宣传语，温度 0.1 与 0.9 的风格差肉眼可辨）：

```text
["张三","李四"]
开业启程，用一杯好咖啡，和你不期而遇。
```

**场景三：模板化文案生成——模板与参数分离，运营改文案不动代码**

- **业务现场**：电商平台按商品名、风格、卖点批量生成推广文案，运营每周换措辞、按品类换模板。
- **痛点**：文案提示词拼在 Java 字符串里，运营改一个标点都要走发版；变量一多用 `+` 拼接，占位符与实参对不上号。
- **落点**：模板文本与业务参数分离（§5.2 路径一）：`.user(u -> u.text(模板).param(变量))` 链上渲染——走 ChatClient 全链，Advisor、观测、结构化都生效（生产 Agent 一律走这条路径，§5.2 的两条路径分工）；模板文件化与嵌套渲染见 §5.5/§5.3。
- **设计要点**：`tone` 参数带默认值——运营不传风格时用"热情"兜底，与 §15 误区九"模板参数必须有默认值"同源。

场景三 controller 全文：

```java
// test/test40/controller/MarketingCopyController.java —— 场景三：模板化文案生成（PromptTemplate 链上渲染）
package test.test40.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场景三：文案模板与业务参数分离（§5.2 路径一）——运营改模板措辞不动代码，
 * 模板走 ChatClient 全链渲染：Advisor、观测、结构化都生效（生产 Agent 一律走这条路径）。
 */
@RestController
@RequestMapping("/test40/copy")
public class MarketingCopyController {

    /**
     * 文案模板：{product} 商品名 / {tone} 风格 / {sellingPoint} 卖点，三个变量都由调用方传入。
     * 真实项目把模板文本放 Resource 随包发布或进配置中心（§5.5），demo 用常量保持最小可跑。
     */
    private static final String COPY_TEMPLATE = """
            你是电商文案写手。请为商品「{product}」写一段{tone}风格的推广文案，
            突出卖点：{sellingPoint}。不超过 60 字，直接给文案正文，不要解释。
            """;

    private final ChatClient chatClient;

    public MarketingCopyController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @GetMapping("/generate")
    public String generate(@RequestParam String product,
                           @RequestParam(defaultValue = "热情") String tone,
                           @RequestParam String sellingPoint) {
        return chatClient.prompt()
                // 链上渲染：text() 给模板、param() 喂变量——官网 {composer} 样例的企业级形态（§5.2）
                .user(u -> u.text(COPY_TEMPLATE)
                        .param("product", product)
                        .param("tone", tone)
                        .param("sellingPoint", sellingPoint))
                .call()
                .content();
    }
}
```

✅ **跑一下**：给"无线键盘"按热情风格、卖点"单枚五号电池用半年"出文案（三个参数都已编码）：

```bash
curl "http://localhost:8081/test40/copy/generate?product=%E6%97%A0%E7%BA%BF%E9%94%AE%E7%9B%98&tone=%E7%83%AD%E6%83%85&sellingPoint=%E5%8D%95%E6%9E%9A%E4%BA%94%E5%8F%B7%E7%94%B5%E6%B1%A0%E7%94%A8%E5%8D%8A%E5%B9%B4"
```

预期输出（本机实测实例；文案内容每次生成不同，以实际返回为准——固定形态是：卖点和风格词进了文案、长度被模板约束在 60 字上下）：

```text
无线键盘太省心啦！单枚五号电池硬核续航半年，打字顺手不卡顿，办公追剧随心用，赶紧入手，告别频繁换电池！
```

换 `tone=%E7%AE%80%E7%BA%A6`（简约）再跑一遍，文案风格随参数切换——这就是"模板与参数分离"的体感证据；若模板没生效（输出不是文案形态），多半是 `{product}` 花括号撞上了别的模板引擎（§5.1 StringTemplate 4 的语义）。

**场景四：模型不可用时的降级出口——异常接在冒到用户面前之前**

- **业务现场**：对话服务上游的模型端点会宕机/限流/抖动，用户不能看见 500 堆栈，必须收到一句可执行的兜底话术。
- **痛点**：异常裸奔到 Web 层——§11.1 开篇的实测就是鉴权失败直接把 SDK 异常抛给了调用方；笼统 `catch (Exception)` 又把该快速失败的 4xx 和该切备的 5xx 混在一起（§15 误区八）。
- **落点**：降级阶梯的兜底层（§11.2）：模型故障统一在 `onErrorResume` 接住，换**固定话术 + 工单闭环**返回用户，异常细节进日志接告警。§11.2 的完整形态是三层阶梯（NonTransient 4xx 语义快速切备 / Transient 5xx 语义重试耗尽再切备 / 兜底文案），demo 取最后一层换确定性输出。
- **设计要点**：宕机通道用 §2.4 的多端点装配造出来指向不可达端口（127.0.0.1:9）——**只做字段不做 Bean**，否则容器里出现第二个 ChatModel，启动期 Builder 决断失败（§1.1 的坑）。

场景四 controller 全文：

```java
// test/test40/controller/FallbackChatController.java —— 场景四：模型不可用时的降级出口（§11.1/§11.2）
package test.test40.controller;

import java.time.Duration;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 场景四：主模型宕机时，异常必须在冒到用户面前之前被接住，换成固定降级话术（§11.2 降级阶梯的最后一层）。
 * demo 收敛为"主通道不可达 -> 兜底话术"的最小形态换确定性输出；完整形态里分级接住
 * （NonTransient 4xx 语义/Transient 5xx 语义）后切备用模型，见 §11.2 全量实现。
 */
@RestController
@RequestMapping("/test40/fallback")
public class FallbackChatController {

    /** 兜底话术：产品决策不是技术决策——固定文案 + 工单闭环（§11.2 设计要点②） */
    private static final String FALLBACK_TEXT = "服务繁忙，请稍后重试；已为您创建跟进工单。";

    private final ChatClient brokenClient;   // 故障通道：指向不可达端点，模拟主模型宕机

    public FallbackChatController(ChatClient chatClient) {
        // 用 §2.4 的多端点装配造一个"宕机"模型实例。关键：它只是本类字段不是 Bean——
        // 容器里若出现第二个 ChatModel Bean，自动配置的 Builder 会因无法决断而启动失败（§1.1 的坑）。
        OpenAiChatModel brokenModel = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl("http://127.0.0.1:9")       // 端口 9 = discard，本机必拒绝连接：失败是瞬时的
                        .apiKey("${DEEPSEEK_API_KEY}")       // 密钥占位符原样发送即可——连接在鉴权前就失败
                        .model("deepseek-chat")
                        .build())                            // 注意：OpenAiChatModel 的 options 收 build 后对象（§6.1 对照行）
                .build();
        this.brokenClient = ChatClient.create(brokenModel);  // create：零默认值快捷构建（§2.1 选型表）
    }

    @GetMapping("/complete")
    public Mono<String> complete(@RequestParam(defaultValue = "用一句话介绍 Spring AI") String q) {
        return Mono.fromCallable(() -> tryCall(brokenClient, q))   // 阻塞调用包进响应式世界（§11.2 设计要点③）
                // 模型故障统一在此接住（§11.2 阶梯的兜底层）：想按 NonTransient/Transient 分级先切备用模型，
                // 就用 §11.2 的全量形态（分级 catch 需 pom 显式引入 spring-ai-retry，见下方实测注记）
                .onErrorResume(e -> {
                    // 异常细节进日志（真实项目此处接告警通道）：类名能看到故障发生在哪一层
                    System.out.println("[降级] 模型不可用：" + e.getClass().getName() + " -> " + e.getMessage());
                    return Mono.just(FALLBACK_TEXT);
                })
                .timeout(Duration.ofSeconds(60));
    }

    private String tryCall(ChatClient client, String q) {
        return client.prompt().user(q).call().content();
    }
}
```

✅ **跑一下**：

```bash
time curl "http://localhost:8081/test40/fallback/complete"
```

预期输出（**本机实测原文**，2026-11-10；兜底话术由代码定死，每次完全一致）：

```text
服务繁忙，请稍后重试；已为您创建跟进工单。
```

`time` 显示总耗时约 3-4 秒——不是卡住：OpenAI 官方 SDK 对连接失败有**内置重试**，重试耗尽才抛出。同时控制台出现一行（也是本机实测原文）：

```text
[降级] 模型不可用：com.openai.errors.OpenAIIoException -> Request failed
```

注意异常类名：连接层故障冒出的是 **OpenAI 官方 SDK 的原生异常**（`com.openai.errors.OpenAIIoException`），不是 §11.1 谱系表里的 Spring AI 语义异常——§11.1 的实测原文（401 时冒出 `com.openai.errors.UnauthorizedException`）就是同款现象。这行日志正是"接住之前先看清故障在哪一层"的抓手。

> **实测注记（2026-11-10，Spring Boot 4.1.0 + Spring AI 2.0.0）**：想按 §11.2 全量形态写 `catch NonTransientAiException/TransientAiException` 分级，需在 pom.xml **显式添加依赖**（照抄本段则不需要——demo 只 import 了本篇已讲过的类，编译零额外依赖）：
>
> ```xml
> <!-- spring-ai-autoconfigure-retry 对 spring-ai-retry 的依赖在 2.0.0 里是 <optional>true</optional>，
>      不再随 spring-ai-starter-model-openai 传递引入（本机 dependency:tree 实证）；
>      §11.1"传递引入、无需额外依赖"的表述以本注记为准 -->
> <dependency>
>     <groupId>org.springframework.ai</groupId>
>     <artifactId>spring-ai-retry</artifactId>
> </dependency>
> ```
>
> 版本号由 spring-ai-bom 统一管理，不用写。另外密钥环境变量未设置时应用**照常启动**，占位符原样当密钥发出去、炸点在第一次调用（§2.4 实测补正的同款现象）——生产上把"密钥缺失"当调用期故障设计监控。

❓ **一问自查**：① 场景一里换租户为什么不用 `ChatClient.builder(chatModel)` 重新装配？（§10.1——`mutate()` 复制基线全部默认值只改差异项，重新装配会把人格/模型/预算的默认值抄散到几十个工厂方法里；且派生出的 Client 依然不可变线程安全，缓存共享无并发问题。）② 场景二里 `intent=EXTRACT` 只设置了 temperature 和 maxTokens，模型名为什么不会丢？（§6.2/§6.6.2——请求级没设置的字段由基线兜底：Client 级 defaultOptions 或模型层 `getOptions()`（yaml 的 `chat.model`）。）③ 场景四的 `brokenModel` 为什么故意不注册成 Bean？（§1.1/§2.2——容器里出现第二个 ChatModel，自动配置的 ChatClient.Builder 无法决断，启动直接失败；宕机通道是演示道具，不能影响正常装配。）④ 中文 query 参数为什么要 URL 编码？（HTTP 请求行只收 ASCII——curl 里写中文原文会被 Netty 以 400 拒绝，编码后服务端解码回原文。）


## 17. 适用场景与不适用场景

### 适用场景

- 把官网/demo 级 ChatClient 代码升级为生产代码：完整装配、异常降级、成本计量一步到位；
- 多租户/多模型/多端点系统的 Client 装配层设计（`mutate()` 工厂、`@Primary` 治理、OpenAI 兼容网关）；
- 需要消息级审计与灰度标记的合规场景（metadata 体系）;
- 流式 + 结构化 + 成本归因同时存在的对话产品后端；
- 作为 [教程 05-SpringAI核心机制] 其他篇（工具、RAG、评估）的 ChatClient 底座参考。

### 不适用场景

- 初学者第一次接触 ChatClient——先读 [教程 00-Agent基础与核心/02-ChatClient与对话模型]，本篇默认你已会基本链式调用；
- 深入 Advisor 内部机制与自定义拦截器——[教程 05-SpringAI核心机制/02-Advisor链与拦截器] 承担机制本体；
- 结构化输出的原理与 Schema 生成细节——[教程 05-SpringAI核心机制/06-结构化输出]；
- 工具定义、执行循环内幕与 HITL——[教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]；
- 非 spring-ai-client-chat 2.0.0 的版本环境（如 1.x 或 2.1+）：本文签名与差异结论按 2.0.0 实证，跨版本直接照抄有风险。


## 18. 总结

这一篇把官网 Chat Client API 与 Prompts 两章的每一个样例都过了一遍"企业级手术"，手术刀落在六层：

| 层 | 落了什么 |
|----|---------|
| **装配层** | 单例不可变 Client、`@Primary`/`@Qualifier` 治理、OpenAI 兼容多端点 |
| **出口层** | 六类 `call()` 返回值与三类 `stream()` 返回值的选型，Usage 成本台账 |
| **输入层** | Resource 化 System Prompt、灰度参数、message metadata 审计、ST4 模板全量含嵌套与分隔符 |
| **运行时层** | options Builder 语义、租户路由 |
| **横切层** | Advisor 组合、工具自动注册治理、聚合审计 |
| **韧性层** | 异常谱系与主备降级 |

三件事值得带走：

1. **签名以本地 jar 为准**：`defaultOptions(ChatOptions.Builder)`、`options(B)` 传 Builder 不传对象、`Media` 包名——官网当前页面与 2.0.0 有三处漂移，§14 是你的核对表；
2. **不可变 + 派生**：ChatClient 单例共享、差异场景 `mutate()`，是治理多租户复杂度的钥匙；
3. **出口即观测**：默认用 `chatResponse()`/`chatClientResponse()` 而非 `content()`，成本、审计、降级才有数据可依。

下一步建议：带着本篇的装配骨架读 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager]，把 §8.3 预留的 HITL 开关真正落地。


## 19. 合上书自测

先自己答，再回正文对答案——答不上来的那条，括号里给了回看位置。

1. `ChatClientRequestSpec.options(...)` 与 `OpenAiChatModel.Builder.options(...)` 各接收什么？为什么说两处语义相反？（§6.1——一个收 Builder 不调 `build()`，一个收 `build()` 之后的对象）
2. `defaultSystem` 有哪四种重载？模板文件是 GBK 编码时该选哪个？（§4.1——`(String)` / `(Resource)` / `(Resource, Charset)` / `(Consumer<PromptSystemSpec>)`；GBK 用 `(Resource, Charset)`）
3. `stream()` 之后只有哪三个出口？流式路径为什么必须聚合终帧才能拿总 Usage？（§3.5 + §9.2——分片 Usage 是增量/空值）
4. 租户号要让**工具执行时**拿到，应该放 message metadata 还是 toolContext？为什么？（§4.4——metadata 是消息级溯源、服务端消费，工具上下文走 `toolContext(Map)`）
5. `NonTransientAiException` 与 `TransientAiException` 的降级策略差在哪？谁已经历过框架重试？（§11.1——4xx 语义立即切备、5xx 语义重试耗尽后再切备）
6. `.options(...)` 没设置的字段到底从哪兜底？为什么连续调两次 `defaultOptions` 只剩最后一次？（§6.6.2——兜底来自模型层 `ChatModel.getOptions()`；Client 基线是被整体替换而非叠加）

## 本夹知识地图（17 篇）

**按篇查**：第 2 列回答"这篇值不值得现在读"，第 3 列回答"读这篇时具体卡在哪一节"——它指向该篇最能把问题讲透的入口，不是目录复述。
**按行为查**：先看表后的「高频症状 → 落点」，按现象定位篇与节，再回本表确认该篇的上下文，避免只抄一节断章取义。
**深水区怎么用**：第 4 列只登记经深水增补、可独立检索的硬知识点（编号即该篇真实小节号）；写"——（未做深水增补）"的篇不代表没价值，只代表没有额外加厚的独立小节。

| 篇 | 一句话学什么 | 卡住先跳 | 深水区（已深化标注） |
|----|-------------|---------|---------------------|
| [00] | 官网 ChatClient 样例逐节企业级化 | §14 官网与本地 jar 差异清单 | §6.6 ChatOptions 全参矩阵与供应商差异 |
| [01] | prompt 到 HTTP 的四阶段源码 | §5 工具调用循环 | ——（未做深水增补） |
| [02] | Advisor 接口、Order、内置清单与自定义 | §3 Order 顺序 | ——（未做深水增补） |
| [03] | 责任链源码：同步/流式链与短路差异 | §8 常见陷阱 | ——（未做深水增补） |
| [04] | Agent 状态机、会话生命周期与集群一致性 | §7 并发与集群的三个一致性坑 | ——（未做深水增补） |
| [05] | PG 真相源 + Redis 热窗口的记忆持久化 | §3 Message 直接序列化必炸 | §2.3 记忆 Advisor 三形态（回灌/语义召回/渲染） |
| [06] | entity() 到 Native Schema 的可靠性 | §5 验证与自动重试 | ——（未做深水增补） |
| [07] | 工具循环归属、Manager 原子层与审批装饰 | §9 自定义 Manager 的官方落点 | §10 工具循环边界（轮次/墙钟/Token/截断） |
| [08] | SSE 原理、断点续传与网关流式转发 | §7 断点续传与事件缓冲 | ——（未做深水增补） |
| [09] | 流式链源码：StreamAdvisor 与 delta 聚合 | §2 StreamAdvisor 的正确形态 | §3.3 delta 聚合的完整机制 |
| [10] | MCP 客户端接入、协议工程与工具生态 | §7 协议工程细节 | §7.5 协议版本演进（2025-11-25 / 2026-07-28） |
| [11] | MCP 服务端三条暴露路径与治理四件套 | §4 治理四件套 | ——（未做深水增补） |
| [12] | 模块化 RAG 六大子模块与 Advisor 装配 | §9 装配 RetrievalAugmentationAdvisor | §10.3 切块与 TokenTextSplitter 策略（迭代36 增补） |
| [13] | Embedding、VectorStore 与 pgvector 落地 | §5 元数据过滤 DSL | ——（未做深水增补） |
| [14] | 换嵌入模型的数据迁移：回填、验证、回滚 | §2 迁移策略三选型 | §9 2026 候选模型地图（迭代60 增补） |
| [15] | Evaluator 契约、CI 门禁与 badcase 回归 | §7 企业级四件套 | ——（未做深水增补） |
| [16] | 图像/语音/转写/审核四类媒体 API 与成本 | §3.3 TTS stream() 伪流式陷阱 | ——（未做深水增补） |

**先读哪几篇**：00 是装配底座；01-03 是执行链与 Advisor 三连；04-05 是状态与记忆；06-09 是输出、工具、流式；10-11 是 MCP；12-14 是 RAG 三连；15-16 是质量与多模态。时间紧时先走 00 → 02 → 05 → 07。

**三条读法**：
1. 先读 00 建立"单例 Client + mutate 派生"的装配基线，后面所有篇都在这套 Client 上挂能力。
2. 源码篇（01/03/09）与用法篇（02/07/08）配对读：先看用法建立直觉，再看源码回答"为什么"。
3. RAG 三连按 12 → 13 → 14 读：模块化管线 → 全量 API → 换模型迁移，顺序反了会在迁移篇缺上下文。

**高频症状 → 落点**：

| 你遇到的现象 | 先跳 |
|---|---|
| 流式路径下记忆/审计 Advisor 静默不生效 | [09] §2 |
| 工具调用轮次失控、超时烧钱 | [07] §10 |
| 多租户该用 mutate() 还是重建 ChatClient | [00] §10.1 |
| ChatMemory 读回报 no property-based Creator | [05] §3 |
| 结构化输出偶发解析失败/漏字段 | [06] §5 |
| MCP 连不上、工具名冲突或超时无反馈 | [10] §7.1-7.4 |
| 换嵌入模型后检索答非所问却无报错 | [14] §1-§2 |
| SSE 断线重连后用户丢消息 | [08] §7 |
| 工具返回值太大撑爆上下文 | [07] §7.3 |
| 多模型/多端点装配时 Bean 冲突 | [00] §2.2 |

**一问自查**：想确认"工具循环到底有没有轮次上限"，按本表跳哪篇哪节？（判据：[07] 深水区 §10.1——框架默认没有轮次上限的实证。）
