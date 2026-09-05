# 项目 05：企业级 Agent 中台 — 01-最小 Demo：模块化单体

> **定位**：把三条业务线的 Agent 能力装进**一个模块化单体**——用包边界与依赖规则代替服务边界，为后续拆分铺设"预切割线"。本篇刻意不引入任何分布式组件。**本篇是全项目「学习态」的锚点：一个包 `demo.demo05`、单应用、端口 8081、单 profile `demo05`**（与 [00-需求分析与架构设计 §3.1] 一致）。
>
> **本篇组织 = 步骤流**：9 个步骤，每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §模块化单体]、[教程 00-基础与核心/01-Spring-AI框架入门]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 00-基础与核心/03-工具调用]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 为什么最小 Demo 是"模块化单体"而不是直接拆微服务

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 三条业务线的 Agent 能力合并进**一个模块化单体**，用包边界与依赖规则验证"预切割线" |
| **影响了哪些模块** | 全新代码库（从三座烟囱起步，无既有模块可影响） |
| **架构如何演进** | v0 三座烟囱 → v1 模块化单体（一个应用、平台模块 + 三业务模块，**各自携带自己的 config**） |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是三座烟囱现状（三份 Key、三套计量、工具重复、审计不过） |

### 1.2 演进策略：先模块化单体、后拆分（ADR-001）

1. 三条业务线的边界此时只是想象——哪段 Prompt 该统一，只有代码跑起来才知道
2. 单体内的边界重构成本是一次包结构调整；微服务间的边界重构成本是数据迁移+双写+回滚预案
3. 单体内的"依赖规则"就是未来微服务的"调用契约"——投资不浪费

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）。两条铁律贯穿始终：**① 每个微服务包自成一国**——自己的 `controller/service/config`，配置类放进自己包里，不存在根级"组装根"；**② 跨包只准走接口**——任何包都禁止 import 其他包的实现类，互相借力只能注入对方的 `service` 接口（未来拆成真微服务时，把接口实现换成远程调用即可，调用方零改动）：
>
> ```
> demo.demo05
> ├── ApplicationDemo05.java        # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
> ├── platform/                     # 平台能力：只对外暴露 service 接口，不知道业务的存在
> │   ├── chat/controller/          # 步骤 3 起：平台统一对话入口（/demo05/chat，任何调用方可直连）
> │   ├── chat/service/             # 步骤 3 起：对话门面接口 + 事件协议 + 实现
> │   ├── memory/                   # 步骤 4 起：service/ 会话记忆门面；config/ 记忆 Bean 装配
> │   └── tool/                     # 步骤 6 起：service/ 注册表接口与实现；config/ 注册表 Bean 装配
> └── business/                     # 三条业务线：互不依赖，只 import 平台接口；各自 config 向平台自注册
>     ├── da/                       # 数据线（Text2SQL）：controller/ REST 壳（步2）+ service/ 工具（步5）+ config/ 自注册（步6）
>     ├── cs/                       # 客服线：同构三件套（步7-8）
>     └── km/                       # 知识线：同构三件套（步8）
> ```

---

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

以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0（没有就补上）。

---

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo05.yaml`——**profile 名必须与配置文件名一致**，否则配置整份不生效（本项目曾踩过的真实缺陷）。启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo05
```

`src/main/resources/application-demo05.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo05
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo05/ApplicationDemo05.java`：

```java
package demo.demo05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo05 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo05.class, args);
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
Started ApplicationDemo05 in 2.3 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo05` 与文件名 `application-demo05.yaml` 是否逐字一致。

---

### 步骤 2：数据线的第一个端点（不碰 AI）

**为什么**：先建最薄的一层 HTTP 壳，把"请求能进来"验证掉，再谈 AI。`business/da` 是数据线（Text2SQL）的包，`controller/` 放对外 REST——Controller 依赖越少越好（薄到未来拆分时直接连壳搬走）。命名纪律：**凡是挂 `@RestController` 对外暴露 HTTP 的类，一律叫 `XxxController`**（service 是被调用的业务实现，不直接暴露 HTTP；名字即角色，看类名就知道它在分层里的位置）。

`demo/demo05/business/da/controller/DataAnalyticsController.java`：

```java
package demo.demo05.business.da.controller;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo05/business/da")
public class DataAnalyticsController {

    /** 数据线声明的工具集（此刻只是静态清单，第 5 步才有真工具）。 */
    @GetMapping("/tools")
    public List<String> enabledTools() {
        return List.of("sql.query", "schema.describe");
    }
}
```

**✅ 立即验证**（应用保持运行，改完等热加载或重启）：

```bash
curl http://localhost:8081/demo05/business/da/tools
```

预期输出：

```
["sql.query","schema.describe"]
```

---

### 步骤 3：最小对话闭环（AI 回复，无工具无记忆）

**为什么**：先用最少代码打通"HTTP → ChatClient → SSE 流"。四个小类各司其职：`AgentEvent` 是返回给前端的事件协议（sealed interface = 编译期穷尽所有事件类型）；`AgentChatService` 是平台唯一的对话门面（接口先行，未来记忆/工具都从实现类里长出来，接口不动）；`DefaultAgentChatService` 是它的实现；`ChatController` 是**平台自己的统一对话入口**（`/demo05/chat`，请求体自带 `businessLine`——业务线还没上线时，用这个入口就能直接对话调试）。接口路径全项目统一带 `/demo05` 前缀。提示词本步只写 `da` 一条（`cs/km` 第 8 步用到时再加——零提前）。

`demo/demo05/platform/chat/service/AgentEvent.java`：

```java
package demo.demo05.platform.chat.service;

/** Agent 事件协议（v1 最小形态：增量 token / 完成）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}
}
```

`demo/demo05/platform/chat/service/AgentChatService.java`：

```java
package demo.demo05.platform.chat.service;

import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;

/** chat 门面：平台对一切调用方（含业务线）的唯一对话入口。 */
public interface AgentChatService {

    Flux<ServerSentEvent<AgentEvent>> chat(ChatCommand command);

    record ChatCommand(
            String businessLine,        // "da"（cs/km 第 8 步启用）
            String sessionId,
            String userId,
            String message
    ) {}
}
```

`demo/demo05/platform/chat/service/DefaultAgentChatService.java`：

```java
package demo.demo05.platform.chat.service;

import demo.demo05.platform.chat.service.AgentChatService;
import demo.demo05.platform.chat.service.AgentEvent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 统一构造器注入（Spring 自动装配，无需 @Autowired）——全项目约定。 */
@Service
public class DefaultAgentChatService implements AgentChatService {

    private final ChatClient.Builder chatClientBuilder;

    public DefaultAgentChatService(ChatClient.Builder chatClientBuilder) {
        this.chatClientBuilder = chatClientBuilder;
    }

    @Override
    public Flux<ServerSentEvent<AgentEvent>> chat(ChatCommand cmd) {
        return chatClientBuilder.build()
                .prompt()
                .system(resolveSystemPrompt(cmd.businessLine()))
                .user(cmd.message())
                .stream()
                .content()                                        // Flux<String> 增量 token
                .map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }

    private String resolveSystemPrompt(String businessLine) {
        return switch (businessLine) {
            case "da" -> "你是数据分析助手，只执行只读 SQL 查询并解释结果。";
            default -> "你是通用助手。";
        };
    }
}
```

`demo/demo05/platform/chat/controller/ChatController.java`（平台统一入口：路由 `/demo05/chat`，`businessLine` 由请求体携带，一个端点服务所有线）：

```java
package demo.demo05.platform.chat.controller;

import demo.demo05.platform.chat.service.AgentChatService;
import demo.demo05.platform.chat.service.AgentEvent;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo05/chat")
public class ChatController {

    private final AgentChatService chat;

    public ChatController(AgentChatService chat) {
        this.chat = chat;
    }

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(new AgentChatService.ChatCommand(
                req.businessLine(), req.sessionId(), req.userId(), req.message()));
    }

    public record ChatRequest(String businessLine, String sessionId,
                              String userId, String message) {}
}
```

在 `demo/demo05/business/da/controller/DataAnalyticsController.java` 追加对话端点（import 补 `demo.demo05.platform.chat.service.AgentChatService/AgentEvent`、`org.springframework.http.MediaType`、`web.bind.annotation.PostMapping/RequestBody`、`reactor.core.publisher.Flux`）：

```java
    private final AgentChatService chat;

    public DataAnalyticsController(AgentChatService chat) {
        this.chat = chat;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(new AgentChatService.ChatCommand(
                "da", req.sessionId(), req.userId(), req.message()));
    }

    public record ChatRequest(String sessionId, String userId, String message) {}
```

**✅ 立即验证**：

```bash
curl -N -X POST "http://localhost:8081/demo05/business/da/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","userId":"u1","message":"用一句话介绍你自己"}'
```

预期输出（SSE 流，delta 内容因模型而异）：

```
data:{"delta":"我是"}
data:{"delta":"数据分析"}
data:{"delta":"助手。"}
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo05` 包根）；连接被拒 → 应用没起；401/模型错误 → `DEEPSEEK_API_KEY` 未 export。

---

### 步骤 4：会话记忆（连问两轮记得上一句）

**为什么**：没有记忆，每轮对话都是失忆重启。Spring AI 2.0.0 的会话记忆三件套：`ChatMemory`（内存仓库 + 消息窗口）、我们的 `SessionMemory` 门面（把"业务线命名空间"藏进会话键——`da:s1` 与 `cs:s1` 互不可见，这是未来 v6 隔离的雏形）、ChatClient 的 `advisor` 挂接（`ChatMemory.CONVERSATION_ID` 参数告诉 advisor 本轮属于哪个会话）。

`demo/demo05/platform/memory/service/SessionMemory.java`：

```java
package demo.demo05.platform.memory.service;

/** 会话记忆门面：按业务线命名空间隔离。 */
public interface SessionMemory {

    /** 生成带命名空间的会话键（"da:s1" 形态）。 */
    String conversationId(String businessLine, String sessionId);
}
```

`demo/demo05/platform/memory/service/ChatMemorySessionMemory.java`：

```java
package demo.demo05.platform.memory.service;

import demo.demo05.platform.memory.service.SessionMemory;

import org.springframework.stereotype.Component;

/** 命名空间键；本步只暴露 conversationId，读写由 ChatMemory advisor 完成。 */
@Component
public class ChatMemorySessionMemory implements SessionMemory {

    @Override
    public String conversationId(String businessLine, String sessionId) {
        return businessLine + ":" + sessionId;   // 同一 sessionId 跨业务线互不可见
    }
}
```

`demo/demo05/platform/memory/config/MemoryConfig.java`（**记忆模块自己的 config**——配置类跟随所属微服务包，不存在根级统一 config；本 Bean 只被本模块及 chat 模块经 Spring 装配消费，不暴露任何业务类型）：

```java
package demo.demo05.platform.memory.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MemoryConfig {

    @Bean
    public ChatMemory chatMemory() {
        // Spring AI 2.0.0 官方仅内存仓库（Jdbc/Redis 仓库是更高版本才有，本地 jar 不存在）
        return MessageWindowChatMemory.builder()
                .maxMessages(20)
                .build();
    }
}
```

在 `demo/demo05/platform/chat/service/DefaultAgentChatService.java` 追加/修改（新增字段/构造参数，chat 方法内 `.system(...)` 之后插一行）：

```java
    private final SessionMemory sessionMemory;

    public DefaultAgentChatService(ChatClient.Builder chatClientBuilder,
                                   SessionMemory sessionMemory) {
        this.chatClientBuilder = chatClientBuilder;
        this.sessionMemory = sessionMemory;
    }

    // chat(cmd) 内，.system(...) 之后、.user(...) 之前插入：
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID,
                        sessionMemory.conversationId(cmd.businessLine(), cmd.sessionId())))
```

（import 补 `demo.demo05.platform.memory.service.SessionMemory`、`org.springframework.ai.chat.memory.ChatMemory`。）

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/business/da/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-mem","userId":"u1","message":"记住数字 42"}' > /dev/null
curl -s -N -X POST "http://localhost:8081/demo05/business/da/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-mem","userId":"u1","message":"我刚才让你记住的数字是多少？"}'
```

预期：第二轮的 delta 里出现 `42`（第一轮被记住了）。

失败排查：答不出 → `advisors(...)` 一行没加或键没带 `da:` 前缀。隔离性补测：换 `businessLine` 同 sessionId 再问，应答不出。

---

### 步骤 5：第一个工具（模型会查数了）

**为什么**：提示词解决不了"实时数据"，必须让模型调你的 Java 方法。`@Tool` 注解把普通方法暴露给模型；`.tools(...)` 把工具对象挂进 ChatClient。**本步先用最直接的方式挂**（`switch` 返回工具对象列表）——下一步你会发现这样写的痛点，再重构出注册表。

`demo/demo05/business/da/service/DataAnalyticsTools.java`：

```java
package demo.demo05.business.da.service;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class DataAnalyticsTools {

    @Tool(name = "sql.query",
          description = "对集团数据仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。")
    public String sqlQuery(@ToolParam(description = "只读 SQL 语句") String sql) {
        // 真实实现接查询引擎（SQL 网关）；此处返回示意数据
        return "[{\"month\":\"2026-07\",\"amount\":123456.0}]";
    }
}
```

在 `demo/demo05/platform/chat/service/DefaultAgentChatService.java` 追加/修改（`.system(...)` 之后加一行 + 新增私有方法与字段注入）：

```java
    private final DataAnalyticsTools dataAnalyticsTools;   // 构造器注入

    // chat(cmd) 内：.system(...) 之后加
                .tools(toolsFor(cmd.businessLine()))

    private List<Object> toolsFor(String businessLine) {
        return switch (businessLine) {
            case "da" -> List.of(dataAnalyticsTools);
            default -> List.of();
        };
    }
```

（import 补 `demo.demo05.business.da.service.DataAnalyticsTools`、`java.util.List`。）

**注意**：`platform`（service 实现类）引了 `business`（service 工具类）——这是**故意的临时违规**，下一步的注册表会消除它，第 9 步的人工核对清单守的就是这类规则。

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/business/da/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-tool","userId":"u1","message":"查一下 2026-07 的销售额"}'
```

预期：delta 里出现 `123456`（模型调了 `sql.query` 并把示意数据讲给你）。

失败排查：模型答"无法查询" → 工具没挂上（`.tools(...)` 行位置应在 `.user(...)` 之前）；挂上了但不调用 → message 里没有明确查询意图，换个更直接的问题。

---

### 步骤 6：工具注册表（消除 switch，支持按需过滤）

**为什么（上一步的痛点）**：`toolsFor` 的 switch 让平台模块反向依赖业务模块，且每加一条业务线都要改 `DefaultAgentChatService`——依赖方向反了，也是"每线工具写死"烟囱病的开端。解法：**注册表 + 自注册**——平台只提供 `ToolRegistry` 接口（可注册、可解析），**每条业务线用自己的 `config` 在启动时把工具注册进表**；平台从头到尾不知道任何业务类的存在，业务也只 import 平台接口——两个方向都只有接口在流动，这正是未来微服务"注册中心"的雏形（v4 篇会把它真正远程化）。同时 `ChatCommand` 增加 `enabledTools` 字段：调用方声明本轮要什么工具，注册表按名字过滤（**增量演化：record 加一个字段，不是重写**）。

`demo/demo05/platform/tool/service/ToolRegistry.java`（平台对外接口：`register` 给业务线用，`resolve` 给对话门面用）：

```java
package demo.demo05.platform.tool.service;

import org.springframework.ai.tool.ToolCallback;

import java.util.List;

/** 工具注册表门面：业务线自注册，按业务线解析可用工具（v4 起改为目录驱动/远程，接口不变）。 */
public interface ToolRegistry {

    /** 业务线启动时把自己的工具回调注册进表（自注册入口）。 */
    void register(String businessLine, List<ToolCallback> callbacks);

    /** 按业务线 + 声明的工具名过滤出可调用的 ToolCallback。 */
    List<ToolCallback> resolve(String businessLine, List<String> requestedTools);
}
```

`demo/demo05/platform/tool/service/DefaultToolRegistry.java`：

```java
package demo.demo05.platform.tool.service;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;   // Spring AI 2.0.0 真实包
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 进程内工具注册表：业务线 → 工具回调 → 按名过滤。可变表：业务线启动时陆续 register。 */
@Component
public class DefaultToolRegistry implements ToolRegistry {

    private final Map<String, List<ToolCallback>> toolsByLine = new ConcurrentHashMap<>();

    @Override
    public void register(String businessLine, List<ToolCallback> callbacks) {
        toolsByLine.computeIfAbsent(businessLine, k -> new CopyOnWriteArrayList<>())
                   .addAll(callbacks);
    }

    @Override
    public List<ToolCallback> resolve(String businessLine, List<String> requestedTools) {
        Map<String, ToolCallback> byName = new ConcurrentHashMap<>();
        for (ToolCallback cb : toolsByLine.getOrDefault(businessLine, List.of())) {
            byName.put(cb.getToolDefinition().name(), cb);
        }
        return requestedTools.stream()
                .filter(byName::containsKey)
                .map(byName::get)
                .toList();
    }

    /** @Tool 对象 → ToolCallback 数组（显式转换，Spring AI 无自动注册）。 */
    public static List<ToolCallback> toCallbacks(Object... toolObjects) {
        return List.of(MethodToolCallbackProvider.builder()
                .toolObjects(toolObjects)
                .build()
                .getToolCallbacks());
    }
}
```

`demo/demo05/business/da/config/DataLineConfig.java`（**数据线自己的 config**：唯一知道本线工具实现的地方，通过平台接口完成自注册）：

```java
package demo.demo05.business.da.config;

import demo.demo05.business.da.service.DataAnalyticsTools;
import demo.demo05.platform.tool.service.DefaultToolRegistry;
import demo.demo05.platform.tool.service.ToolRegistry;

import jakarta.annotation.PostConstruct;

import org.springframework.context.annotation.Configuration;

/** 数据线装配：启动时把本线工具注册进平台注册表——业务对平台的唯一动作走接口。 */
@Configuration
public class DataLineConfig {

    private final ToolRegistry toolRegistry;
    private final DataAnalyticsTools daTools;

    public DataLineConfig(ToolRegistry toolRegistry, DataAnalyticsTools daTools) {
        this.toolRegistry = toolRegistry;
        this.daTools = daTools;
    }

    @PostConstruct
    void registerTools() {
        toolRegistry.register("da", DefaultToolRegistry.toCallbacks(daTools));
    }
}
```

在 `demo/demo05/platform/chat/service/AgentChatService.java` 修改 `ChatCommand`（增量演化，加一个字段）：

```java
    record ChatCommand(
            String businessLine,
            String sessionId,
            String userId,
            String message,
            java.util.List<String> enabledTools   // 步骤 6 新增：调用方声明的工具集
    ) {}
```

在 `demo/demo05/platform/chat/service/DefaultAgentChatService.java` 修改（删除 `toolsFor` switch 与 `DataAnalyticsTools` 依赖，构造器追加 `ToolRegistry toolRegistry`）：

```java
    // chat(cmd) 内 .tools(...) 一行改为：
                .tools(toolRegistry.resolve(cmd.businessLine(), cmd.enabledTools()))
```

在 `demo/demo05/business/da/controller/DataAnalyticsController.java` 的 `/chat` 构造 `ChatCommand` 时补上 `List.of("sql.query")`。

在 `demo/demo05/platform/chat/controller/ChatController.java` 同步演化（`ChatRequest` record 增加 `java.util.List<String> enabledTools` 字段，`chat.chat(...)` 构造时透传——增量演化，不是重写）。

**✅ 立即验证**：

```bash
# 声明了 sql.query → 工具被调用，输出含示意数据
curl -s -N -X POST "http://localhost:8081/demo05/business/da/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-r1","userId":"u1","message":"查一下 2026-07 的销售额"}' | grep -c 123456
# 预期输出：1
```

失败排查：过滤不生效 → `resolve` 的 `filter(byName::containsKey)` 漏了，或 `@Tool(name=...)` 与 `enabledTools` 名字不一致（静默过滤无报错——设计如此：声明即边界）。

---

### 步骤 7：跨线工具隔离（da 请求 cs 的工具 = 不可见）

**为什么**：三座烟囱的痛点之一是"工具重复 + 越权使用"。注册表按业务线分组后，**跨线工具天然不可见**。现在用一个 cs 线工具验证这条边界（cs 的 Controller 下一步才有，但隔离性现在就能测）。

`demo/demo05/business/cs/service/CustomerServiceTools.java`：

```java
package demo.demo05.business.cs.service;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class CustomerServiceTools {

    @Tool(name = "ticket.create",
          description = "创建一张客服工单并返回工单号。")
    public String createTicket(@ToolParam(description = "用户 ID") String userId,
                               @ToolParam(description = "问题描述") String description) {
        return "ticket-" + Integer.toHexString((userId + description).hashCode());
    }
}
```

`demo/demo05/business/cs/config/CustomerServiceLineConfig.java`（客服线自己的 config：与数据线同构，自注册本线工具）：

```java
package demo.demo05.business.cs.config;

import demo.demo05.business.cs.service.CustomerServiceTools;
import demo.demo05.platform.tool.service.DefaultToolRegistry;
import demo.demo05.platform.tool.service.ToolRegistry;

import jakarta.annotation.PostConstruct;

import org.springframework.context.annotation.Configuration;

/** 客服线装配：启动时把本线工具注册进平台注册表。 */
@Configuration
public class CustomerServiceLineConfig {

    private final ToolRegistry toolRegistry;
    private final CustomerServiceTools csTools;

    public CustomerServiceLineConfig(ToolRegistry toolRegistry, CustomerServiceTools csTools) {
        this.toolRegistry = toolRegistry;
        this.csTools = csTools;
    }

    @PostConstruct
    void registerTools() {
        toolRegistry.register("cs", DefaultToolRegistry.toCallbacks(csTools));
    }
}
```

**✅ 立即验证**：

```bash
# da 线请求 cs 的工具 → 模型侧看不到该工具，不会创建工单
curl -s -N -X POST "http://localhost:8081/demo05/business/da/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s-x","userId":"u1","message":"帮我建一张工单"}'
# 预期：输出中没有 ticket- 开头的工单号（模型无工具可用，只能口头说明）
```

---

### 步骤 8：三线齐活（cs/km 上线）

**为什么**：复制数据线的模式铺满三条线——这一步你应该感觉到"只是填数据"：工具类、薄壳 Controller、提示词分支，**平台代码零改动**（步骤 6 注册表的红利）。

`demo/demo05/business/km/service/KnowledgeMgmtTools.java`：

```java
package demo.demo05.business.km.service;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeMgmtTools {

    @Tool(name = "doc.search",
          description = "在内部文档库中检索与关键词相关的段落。")
    public String search(@ToolParam(description = "检索关键词") String keyword) {
        return "命中内部文档：关于 " + keyword + " 的段落（v1 示意）。";
    }
}
```

`demo/demo05/business/km/config/KnowledgeLineConfig.java`（知识线自己的 config：同构自注册，构造注入换成 `KnowledgeMgmtTools`，注册名 `"km"`）。

`demo/demo05/business/cs/controller/CustomerServiceController.java`（数据线壳的复制版，路由与工具集换掉）：

```java
package demo.demo05.business.cs.controller;

import demo.demo05.platform.chat.service.AgentChatService;
import demo.demo05.platform.chat.service.AgentEvent;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo05/business/cs")
public class CustomerServiceController {

    private final AgentChatService chat;

    public CustomerServiceController(AgentChatService chat) {
        this.chat = chat;
    }

    @GetMapping("/tools")
    public List<String> enabledTools() {
        return List.of("ticket.create");
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(new AgentChatService.ChatCommand(
                "cs", req.sessionId(), req.userId(), req.message(),
                List.of("ticket.create")));
    }

    public record ChatRequest(String sessionId, String userId, String message) {}
}
```

`demo/demo05/business/km/controller/KnowledgeController.java` 同构：包/类名换 km、路由 `/demo05/business/km`、`enabledTools = List.of("doc.search")`。

在 `demo/demo05/platform/chat/service/DefaultAgentChatService.java` 的 `resolveSystemPrompt` 补两个分支（增量演化——本步才用到）：

```java
        return switch (businessLine) {
            case "da" -> "你是数据分析助手，只执行只读 SQL 查询并解释结果。";
            case "cs" -> "你是客服助手，处理咨询与工单。";
            case "km" -> "你是知识管理助手，基于内部文档回答。";
            default -> "你是通用助手。";
        };
```

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/business/cs/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s8-cs","userId":"u1","message":"帮我建一张工单，描述：系统闪退"}'
# 预期：出现 ticket- 开头的工单号

curl -s -N -X POST "http://localhost:8081/demo05/business/km/chat" -H "Content-Type: application/json" \
  -d '{"sessionId":"s8-km","userId":"u1","message":"帮我找一下关于向量数据库的文档"}'
# 预期：出现"命中内部文档"字样（doc.search 被调用）
```

---

### 步骤 9：依赖规则自查（接口化收口）

**为什么**：此刻包依赖是干净的（业务只依赖 `platform.*.service` 对外接口，业务互不依赖，步骤 5 的临时违规已被步骤 6 消除）——但没有任何东西**阻止**下一个改动把它弄脏。学习态不引入 ArchUnit（那属于构建期单测，不属于接口验证），改用**两项接口可观察的收口动作**：

① **启动即全量冒烟**：下面的验收命令序列就是依赖健康度的接口证明——任何一个包依赖断裂（Bean 缺失/循环依赖）都会在启动或冒烟时爆掉：

```bash
for line in business/cs business/km business/da; do
  curl -s -o /dev/null -w "%{http_code} " -X POST "http://localhost:8081/demo05/$line/chat" \
    -H "Content-Type: application/json" \
    -d '{"sessionId":"smoke","userId":"u1","message":"hi"}'
done; echo
# 预期输出：200 200 200
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `business/*` 内没有任何类 import 另一个 `business/*` 的类
- [ ] `business/*` 只 import `platform.*.service` 的对外接口与本模块自己的 `service`，未碰其他模块的实现类
- [ ] `platform/*` 未 import 任何 `business/*`（步骤 6 后应已消除）

**✅ 立即验证**：上面的冒烟命令即本步验证（三线全 200 = 依赖结构在运行期成立）。

失败排查：冒烟 500 且日志有 `NoSuchBeanDefinitionException` → 某接口无实现 Bean（回查步骤 4/6 的装配类）。

---

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 三线可用 | `/demo05/business/cs/chat`、`/demo05/business/km/chat`、`/demo05/business/da/chat` 各连发 3 轮全部 SSE 正常（步骤 3/8 验证） |
| 2 | 记忆与隔离 | 同 sessionId 二轮追问记得；`da:` 与 `cs:` 键互不可见（步骤 4） |
| 3 | 工具与过滤 | 声明即边界：未声明工具 0 次出现在模型侧；跨线工具不可见（步骤 6/7） |
| 4 | 依赖规则 | 三线冒烟 200×3 + 人工核对清单过（步骤 9） |
| 5 | 部署形态 | 单 jar 单进程、8081、两段式配置（步骤 1） |

## 5. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **成本黑箱**：三线共享进程、LLM 调用无计量，账单无法按线拆分
2. **密钥散乱**：供应商 Key 直连业务进程，审计不过
3. **供应商锁定**：模型参数写死，换模型要改业务代码
4. **无故障域**：一个线的大查询拖累全部

→ 这四条全部指向 **LLM 调用收口到网关**。[02-LLM网关独立.md](02-LLM网关独立.md)
