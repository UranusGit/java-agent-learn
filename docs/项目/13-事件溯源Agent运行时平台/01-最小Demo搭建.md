# 项目 13：事件溯源 Agent 运行时平台 — 01-最小 Demo 搭建

> **定位**：v0——从零搭一个能跑通的 Spring AI 2.0 单体：一个 `ChatClient`、一个工具、内存会话。本迭代**故意不做任何「正确架构」**——先让主链路通，让痛点暴露。本篇是全项目「学习态」的锚点：**一个包 `demo.demo13.runtime`、单应用、端口 8081、单 profile `demo13`**（与 [00-需求分析与架构设计 §3.1] 一致），本篇代码全部落在 `runtime/chat/` 语义域（单体起点域）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（每块 ≤50 行，整类替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现。
>
> 「遇到阻塞？→ [教程 00-Agent基础与核心/01-Spring-AI框架入门]、[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 00-Agent基础与核心/03-工具调用]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 四问与演进策略

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的 Agent：能对话、能调一个工具（查订单）、会话结束不崩溃 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → ChatClient → @Tool；会话存内存 |
| **上一版痛点是什么** | 无（v0 是起点，痛点是**将要暴露的**） |

### 1.2 演进策略：v0 允许「正确架构缺席」，但必须埋下三个换接口（ADR 013-03）

- **决策**：v0 用最直白实现，但三个换接口在代码里留名——① 会话收敛到 `ChatMemory` 接口（v1 换事件溯源实现）② 工具收敛到 `@Tool` + `ToolCallbackProvider`（v3 加 `ToolCallingManager` 装饰器）③ LLM 收敛到 `ChatClient`（v6 拆 LLM 网关）
- **取舍理由**：接口名先立、实现后换——让后续迭代有抓手又不破坏最小 demo

**本节核对**：三条换接口（ChatMemory / @Tool+ToolCallbackProvider / ChatClient）读完全篇要能在代码里确凿指认（import 与字段类型），并说得出后续替换者与所在迭代（事件溯源实现/v1、ToolCallingManager 装饰器/v3、LLM 网关/v6）。

### 1.3 目标与量化验收

| # | 目标 | 验收 |
|---|------|------|
| 1 | 对话 + 工具 | 一次「查订单」对话正确返回订单数据（金额 199.0/已发货） |
| 2 | 会话连续 | 第二问「刚才那个订单状态呢」能答对 |
| 3 | 工具注册 | 模型在「查订单」意图下正确触发 `query_order` 工具 |
| 4 | 流式 | 前端收到增量 token（SSE 多段） |

**本迭代明确不做**：不做会话持久化、安全审批、可观测、多模型、多租户（02-08 篇逐个解决）。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**；落位与 [00 §3.1 终态树] chat 域行逐字一致）：
>
> ```
> demo.demo13
> ├── ApplicationDemo13.java        # 步骤 1：启动类放包根，组件扫描覆盖全部子包
> └── runtime/                      # 事件溯源运行时主体（v0 只长出 chat 域）
>     └── chat/                     # 语义域·最小对话（01 v0）：单体起点，故意暴露"内存会话"痛点
>         ├── config/
>         │   └── AgentConfig.java          # 步骤 3：ChatMemory/工具 Provider/ChatClient 装配（三个换接口在这里留名）
>         ├── controller/
>         │   └── ChatController.java       # 步骤 4 骨架（一次性对话）→ 步骤 5 增量流式：/demo13/chat 入口
>         ├── service/
>         │   └── ChatService.java          # 步骤 4 对话业务（call）→ 步骤 5 增量 stream（整类替换演化）
>         ├── tools/
>         │   └── OrderTools.java           # 步骤 2：样例 @Tool 订单工具（换接口② 留名）
>         ├── repository/
>         │   └── OrderRepository.java      # 步骤 2：样例订单库（内存；v2 换能力缝）
>         └── OrderInfo.java                # 步骤 2：订单 record
> ```

v0 主链一次「查订单」请求的角色协作（步骤 4-5 建成后成立）：

```mermaid
sequenceDiagram
    participant U as 业务线调用方
    participant C as ChatController
    participant S as ChatService
    participant L as ChatClient(DeepSeek)
    participant T as OrderTools
    U->>C: POST /demo13/chat (sessionId+message)
    C->>S: ask(sessionId, message)
    S->>L: prompt().user(...).call() 携带 CONVERSATION_ID
    L->>T: query_order("ORD-001") 模型发起工具调用
    T-->>L: OrderInfo(199.0, 已发货)
    L-->>S: 模型整合后的回答
    S-->>C: String 回答
    C-->>U: 回答文本（流式版为 SSE 增量）
```


## 2. 动手前：工程基线确认（2 分钟）

你已有单工程仓库（pom 由 spring-boot-starter-parent 4.1.0 管理）。确认 `pom.xml` 中有：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-openai</artifactId>
</dependency>
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
</dependency>
```

以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0（没有就补上）。**注意不放 `spring-boot-starter-test`**——本项目验证一律走 curl / grep 日志 / `/actuator/metrics` 三出口，测试类不是验证手段（[00 §7 铁律 3]）。


## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**（三问）：①启动类与配置是干什么的？——`ApplicationDemo13` 放 `demo.demo13` 包根，`@SpringBootApplication` 的组件扫描才能覆盖 `runtime/` 下全部语义域包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。②为什么此刻需要？——没有骨架一切都无从谈起；且 profile 名与配置文件名必须逐字一致，否则配置整份不生效。③为什么这么写？——`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置全在 `application-demo13.yaml`（两段式；旧稿 `eventsrc` profile 已正名为 `demo13`，与 [00 §4 统一形态] 逐字对齐）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]   # 环境变量从 .env 装载（可选文件，缺失不报错）
  profiles:
    active: demo13
```

`src/main/resources/application-demo13.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo13
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo13/ApplicationDemo13.java`：

```java
package demo.demo13;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo13 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo13.class, args);
    }
}
```

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo13 in 2.3 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo13` 与文件名 `application-demo13.yaml` 是否逐字一致。


### 步骤 2：chat 域·样例订单工具三件（工具换接口留名）

**为什么**（三问）：①这三件是干什么的？——`OrderInfo` 是订单实体（不可变 record，禁手写 JSON 纪律下的标准载荷形态）；`OrderRepository` 是内存订单库（v0 用内存 map 模拟数据源，v2 换能力缝可切远程）；`OrderTools` 是 `@Tool` 门面（模型唯一能看到的工具入口）。②为什么此刻需要？——v0 验收第 1/3 条（对话+工具/工具注册）的执行侧；先建工具，步骤 3 的 ChatClient 才有工具可挂。③为什么这么写？——工具名 `query_order` 原样作为 OpenAI 兼容 API 的 `tools[].function.name` 发给模型，各供应商校验 `^[a-zA-Z0-9_-]+$`，下划线合法（禁点号）；`@ToolParam` 的 description 让模型知道传什么——工具描述就是给模型的 API 文档。三件都落 `chat/` 域目录：`OrderTools` 带 `@Component` 平铺进 `tools/`（后缀=目录）、`OrderRepository` 带 `@Repository` 进 `repository/`、无后缀的 record `OrderInfo` 平铺域根（双层落位口径，与 [00 §3.1 树] chat 域行逐字一致）。

`demo/demo13/runtime/chat/OrderInfo.java`：

```java
package demo.demo13.runtime.chat;

// 订单信息（不可变 record；record+Jackson 是本项目载荷的唯一形态，禁手写 JSON 字符串）
public record OrderInfo(String orderId, double amount, String status) {}
```

`demo/demo13/runtime/chat/repository/OrderRepository.java`：

```java
package demo.demo13.runtime.chat.repository;

import demo.demo13.runtime.chat.OrderInfo;

import org.springframework.stereotype.Repository;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class OrderRepository {

    // v0 用内存 map 模拟数据源，v2 换成能力缝（可切远程）
    private final Map<String, OrderInfo> store = new ConcurrentHashMap<>();

    public OrderRepository() {
        store.put("ORD-001", new OrderInfo("ORD-001", 199.0, "已发货"));
        store.put("ORD-002", new OrderInfo("ORD-002", 599.0, "待支付"));
    }

    public OrderInfo findById(String orderId) {
        return store.get(orderId);
    }
}
```

`demo/demo13/runtime/chat/tools/OrderTools.java`：

```java
package demo.demo13.runtime.chat.tools;

import demo.demo13.runtime.chat.OrderInfo;
import demo.demo13.runtime.chat.repository.OrderRepository;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class OrderTools {

    private final OrderRepository orderRepository;

    public OrderTools(OrderRepository orderRepository) {
        this.orderRepository = orderRepository;
    }

    @Tool(name = "query_order", description = "按订单号查询订单金额与状态")
    public OrderInfo queryOrder(@ToolParam(description = "订单号") String orderId) {
        return orderRepository.findById(orderId);
    }
}
```

**✅ 立即验证**（重启应用，确认三个 Bean 都被扫描注册）：

```bash
curl -s http://localhost:8081/actuator/beans | grep -o 'orderTools\|orderRepository' | sort -u
# 预期输出：
# orderRepository
# orderTools
```

失败排查：grep 无输出 → Bean 没被扫到（启动类是否在 `demo.demo13` 包根；`runtime/chat/tools`、`repository` 目录名与包名是否逐字一致）。


### 步骤 3：chat 域·装配（ChatMemory + 工具 Provider + ChatClient，三个换接口全部留名）

**为什么**（三问）：①`AgentConfig` 是干什么的？——chat 域自己的装配类（配置类跟随所属域的 `config/`，不存在根级统一 config），装配三样东西：`ChatMemory`（会话记忆仓库，**换接口①**：v1 整个换掉它的事件溯源实现）、工具 `ToolCallbackProvider`（**换接口②**：`@Tool` 经 Provider 收敛）与 `ChatClient`（模型调用单例，**换接口③**：v6 拆 LLM 网关时业务侧只换 URL 不换它）。②为什么此刻需要？——步骤 4 的 ChatService 即将消费 ChatClient；记忆 Bean 也必须在 ChatClient 装配前就绪（构造参数注入）。③为什么这么写？——这些 API 细节都是 javap 实证过的真实形态：`MessageWindowChatMemory.builder().chatMemoryRepository(new InMemoryChatMemoryRepository())` 显式内存仓库（框架自带的仓库；JDBC 官方仓储模块是 BOM 收录的独立三构件、本地 jar 已实证可用（[教程 05/05 §4.5]），本项目因事件溯源日志自管历史而不用它；Redis/Mongo 等官方仓储 jar 未拉取未实证）；`MessageChatMemoryAdvisor.builder(memory).build()`（2.0.0 无 public 构造器）；工具侧**显式**装配 `MethodToolCallbackProvider.builder().toolObjects(orderTools)`——2.0.0 的 Boot 自动配置**不会**收集 `@Tool` `@Component` Bean（全部 autoconfigure sources 检索 `MethodToolCallbackProvider` 零命中，只抄注解启动即 `NoSuchBeanDefinitionException`，[教程 00-Agent基础与核心/03-工具调用 §6.3 坑①]），`@Tool` 必须经显式 Provider 收敛；`defaultTools(toolCallbackProvider)`（`ToolCallbackProvider` 走 Builder 的 defaultTools 统一入口，按类型自动分派），v3 在工具与模型之间插入 `ToolCallingManager` 装饰器。

`demo/demo13/runtime/chat/config/AgentConfig.java`：

```java
package demo.demo13.runtime.chat.config;

import demo.demo13.runtime.chat.tools.OrderTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.tool.ToolCallbackProvider;   // Spring AI 2.0.0 真实包
import org.springframework.ai.tool.method.MethodToolCallbackProvider;   // ★ 本步新增：@Tool 方法的显式 Provider（自动配置不收集 @Tool Bean）
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AgentConfig {

    @Bean
    public ChatMemory chatMemory() {
        // 框架自带内存仓库（JDBC 官方仓储模块另有三构件、BOM 收录已实证，教程 05/05 §4.5——本项目事件溯源自管历史不用它）；
        // v0 用内存，v1 换事件溯源
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .build();
    }

    /** ★ 本步新增：@Tool 门面的显式 Provider——2.0.0 无"自动收集 @Tool Bean"的自动配置，必须手动收敛（教程 00/03 §6.3 坑①）。 */
    @Bean
    public ToolCallbackProvider toolCallbackProvider(OrderTools orderTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(orderTools)   // 扫描该 POJO 的 @Tool 方法生成回调（重名工具在此处构建期即抛异常）
                .build();
    }

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder,
                                 ChatMemory memory,
                                 ToolCallbackProvider toolCallbackProvider) {
        return builder
                .defaultSystem("你是订单助手，只能回答订单相关问题。")
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(memory).build())   // Spring AI 2.0.0：无 public 构造器
                .defaultTools(toolCallbackProvider)   // ToolCallbackProvider 走 defaultTools 统一入口（instanceof 分派）
                .build();
    }
}
```

> `ToolCallbackProvider` 参数由上方 `toolCallbackProvider` Bean **显式**提供：`OrderTools` 上的 `@Tool` 方法**不会**被 Boot 自动配置收集（2.0.0 全部 autoconfigure sources 检索 `MethodToolCallbackProvider` 零命中——只抄 `@Component` + `@Tool` 注解，启动注入时即报 `NoSuchBeanDefinitionException`，[教程 00-Agent基础与核心/03-工具调用 §6.3 坑①]）——「`@Tool` 暴露需显式 Provider」的纪律在这里落成三行 Bean；v3 篇接管工具执行时会在它外面包一层 `ToolCallingManager`。

**✅ 立即验证**（重启应用，确认三个 Bean 就位）：

```bash
curl -s http://localhost:8081/actuator/beans | grep -o 'chatMemory\|toolCallbackProvider\|chatClient' | sort -u
# 预期输出：
# chatClient
# chatMemory
# toolCallbackProvider
```

失败排查：grep 无 chatClient → `ChatClient.Builder` 注入失败（spring-ai-starter-model-openai 依赖或 yaml 的 `spring.ai.openai.*` 段缺失，启动日志会有明确报错）。


### 步骤 4：chat 域·对话闭环（HTTP → ChatService → ChatClient）

**为什么**（三问）：①两件是干什么的？——`ChatService` 持有对话业务（组 Prompt、传会话键、调模型），`ChatController` 是最薄壳（只做参数接收与转发；挂 `@RestController` 的类一律 `XxxController`）。②为什么此刻需要？——v0 主链的最后两块：没有它们，模型能力无法被 curl 触达。③为什么这么写？——请求体用 record `ChatRequest`（Jackson 反序列化，禁手写 JSON）；会话键经 `advisors(a -> a.param(ChatMemory.CONVERSATION_ID, sessionId))` 随请求绑定——记忆 Advisor 已在步骤 3 `defaultAdvisors` 全局挂好，这里只需告诉它"本轮属于哪个会话"；本步先做一次性对话（`call()`），流式留给步骤 5 增量（一个类一次只长一段，每步都有可验证的产出）。

`demo/demo13/runtime/chat/service/ChatService.java`：

```java
package demo.demo13.runtime.chat.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

/** 对话业务：v0 的全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    /** 一次性对话：CONVERSATION_ID 把本轮绑定到会话（记忆 Advisor 全局已挂，见 AgentConfig）。 */
    public String ask(String sessionId, String message) {
        return client.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, sessionId))
                .call()
                .content();
    }
}
```

`demo/demo13/runtime/chat/controller/ChatController.java`：

```java
package demo.demo13.runtime.chat.controller;

import demo.demo13.runtime.chat.service.ChatService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo13/chat")
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    public record ChatRequest(String sessionId, String message) {}

    @PostMapping
    public String chat(@RequestBody ChatRequest req) {
        return chat.ask(req.sessionId(), req.message());
    }
}
```

**✅ 立即验证**：

```bash
curl -s -X POST "http://localhost:8081/demo13/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"订单 ORD-001 金额多少"}'
# 预期输出（模型经 query_order 工具拿到 OrderRepository 数据后作答，措辞因模型而异）：
# 订单 ORD-001 的金额是 199.0 元，目前状态为"已发货"。
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo13` 包根）；回答里没有金额 → 模型没触发工具（确认 `/actuator/beans` 里有 chatClient，且 `defaultTools` 已挂；观察日志中的工具调用记录）。


### 步骤 5：流式对话 + 会话连续（ChatService/ChatController 增量演化）

**为什么**（三问）：①增量是干什么的？——`stream` 方法（`Flux<String>` 增量 token）与 `/stream` SSE 端点，兑现 v0 验收第 2/4 条（会话连续/流式）。②为什么此刻需要？——一次性对话已验证模型与工具链路正确，流式与连续性是**同一链路上的两种消费形态**，放一步验证不打断节奏。③为什么这么写？——`.stream().content()` 天然产出 `Flux<String>` 增量，SSE 由 `produces = TEXT_EVENT_STREAM_VALUE` 兑现（WebFlux 原生，无需额外封装）；两法共用同一段 `advisors(param(CONVERSATION_ID))` 会话绑定——第二问不带订单号也能答对，靠的就是同一个 sessionId 让记忆 Advisor 取回第一轮历史。

`demo/demo13/runtime/chat/service/ChatService.java` **整类替换为**（新增 stream 方法；ask 与既有逻辑逐字保留）：

```java
package demo.demo13.runtime.chat.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：v0 的全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    /** 一次性对话：CONVERSATION_ID 把本轮绑定到会话（记忆 Advisor 全局已挂，见 AgentConfig）。 */
    public String ask(String sessionId, String message) {
        return client.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, sessionId))
                .call()
                .content();
    }

    // ★ 本步新增：流式对话方法（步骤 4 版本只有 ask）——与 ask 同一段会话绑定，消费形态从 call 换 stream
    public Flux<String> stream(String sessionId, String message) {
        return client.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, sessionId))
                .stream()
                .content();
    }
}
```

`demo/demo13/runtime/chat/controller/ChatController.java` **整类替换为**（新增 `/stream` SSE 端点；chat 端点逐字保留）：

```java
package demo.demo13.runtime.chat.controller;

import demo.demo13.runtime.chat.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo13/chat")
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    public record ChatRequest(String sessionId, String message) {}

    @PostMapping
    public String chat(@RequestBody ChatRequest req) {
        return chat.ask(req.sessionId(), req.message());
    }

    // ★ 本步新增：SSE 流式端点（步骤 4 版本只有 chat）
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStream(@RequestBody ChatRequest req) {
        return chat.stream(req.sessionId(), req.message());
    }
}
```

**✅ 立即验证**（流式 + 会话连续：第二问不带订单号）：

```bash
curl -N -X POST "http://localhost:8081/demo13/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"刚才那个订单状态呢"}'
# 预期输出（SSE 增量多段，内容因模型而异；关键是"已发货"被分多段送达——流式+上下文双兑现）：
# data:它
# data:目前
# data:处于
# data:"已发货"
# data:状态。
```

失败排查：答不出状态 → sessionId 与步骤 4 的 `s1` 不一致（记忆按会话键隔离，换键即失忆）；不是 SSE 多段而是一次整段 → `produces` 漏了 `TEXT_EVENT_STREAM_VALUE`，或 curl 没加 `-N`（禁缓冲）。


### 步骤 6：验收矩阵与 v0 收口

**为什么**（三问）：①这步是干什么的？——把 §1.3 四条验收逐条对着 curl 出口勾掉，再跑一遍重启回归（内存会话重启即失是**预期行为**，它正是 v1 事件溯源要解决的第一痛点）。②为什么此刻需要？——铁律六"每迭代先跑量化验收再进下一步"；v0 的痛点清单是 v1-v6 迭代的需求输入。③为什么这么写？——验收只走 curl/日志/actuator 三出口，外加两项人工核对清单（换接口留名 + 依赖规则，静态纪律放清单人工核对）。

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 对话 + 工具 | 「订单 ORD-001 金额多少」返回 199.0 与已发货 | 步骤 4 curl |
| 2 | 工具注册 | 「查订单」意图触发 `query_order`（日志/流式过程可见工具调用） | 步骤 4/5 |
| 3 | 会话连续 | 同 sessionId 第二问「刚才那个订单状态呢」答对 | 步骤 5 curl |
| 4 | 流式 | `/stream` 返回 SSE 多段增量 | 步骤 5 curl |
| 5 | 重启回归 | 重启后重跑步骤 4/5 仍 PASS（会话清空属预期——痛点 1） | 本步回归 |

**✅ 立即验证**（重启应用后回归抽检）：

```bash
curl -s -X POST "http://localhost:8081/demo13/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-r","message":"订单 ORD-002 多少钱"}'
# 预期输出（重启后工具链路不受影响；会话从零开始）：
# 订单 ORD-002 的金额是 599.0 元，状态为"待支付"。
```

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 三个换接口在代码里确凿可指认：`ChatMemory`（AgentConfig Bean，v1 替换）、`@Tool` + `ToolCallbackProvider`（OrderTools + AgentConfig 显式 Provider Bean，v3 加装饰器）、`ChatClient`（AgentConfig Bean，v6 拆网关）
- [ ] `chat/` 域内无跨域 import（v0 只有 chat 一个域）；所有类落位与 [00 §3.1 树] chat 域行逐字一致
- [ ] `grep -rn "@Test\|junit" src/` 零命中（验证只走 curl / grep 日志 / actuator 三出口）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾、业务类以 `Service` 结尾、装配类以 `Config` 结尾；端点带 `/demo13` 前缀

失败排查：回归 500 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 3 装配）；`/actuator/beans` 404 → pom 缺 actuator 端点暴露配置（boot 4.1 默认仅 health，验证用可临时加 `management.endpoints.web.exposure.include: beans` 到 `application-demo13.yaml`，收口后删除）。


## 4. v0 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **会话在内存，重启即失**——审计无法回放，崩溃后上下文丢失（→ v1 事件溯源，02 篇）
2. **工具直连内存 map**——换后端要改工具代码（→ v3 能力缝，03 篇）
3. **工具执行无策略位**——审批/超时/沙箱没有统一拦截点（`ToolCallingManager` 是 v4 要包装的位置，05 篇）
4. **Token 用量无从得知**——成本说不清（→ v6 计量归因，07 篇）

这四条与 §1.2 的三个换接口一一呼应（痛点 1↔ChatMemory、痛点 2↔@Tool、痛点 3↔ToolCallingManager、痛点 4↔ChatClient 收口）。

**本节核对**：验收四条（对话+工具/工具注册/会话连续/流式）与 §1.3 表一致；痛点四条能分别指出解决篇目（02/03/05/07）。

> **定位回顾**：v0 是「故意不完美」的地基。下一站 [02-事件溯源会话日志]——用事件溯源解决痛点 1。
