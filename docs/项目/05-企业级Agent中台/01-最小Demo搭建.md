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
| **架构如何演进** | v0 三座烟囱 → v1 模块化单体（一个应用、平台组件 + 业务线组件，各自携带自己的功能目录） |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是三座烟囱现状（三份 Key、三套计量、工具重复、审计不过） |

### 1.2 演进策略：先模块化单体、后拆分（ADR-001）

1. 三条业务线的边界此时只是想象——哪段 Prompt 该统一，只有代码跑起来才知道
2. 单体内的边界重构成本是一次包结构调整；微服务间的边界重构成本是数据迁移+双写+回滚预案
3. 单体内的"通信方式"就是未来微服务的"调用契约"——本篇用 **HTTP 端点**表达跨组件调用，拆分时 URL 不变、部署变进程，调用方零改动

> **本篇的两条铁律**（贯穿全部 15 篇）：
>
> ① **组件级一级包 + 功能目录平铺**：每个"微服务"是 `demo.demo05` 下的**一个一级包**（本篇：`platform/` 平台、`business/` 业务线；后续篇目：`gateway/`、`controlplane/`、`toolhub/`、`ops/`、`open/`）。包内功能目录**一级平铺、按需出现**：`controller/`（对外 REST，只做参数接收与校验、调 service、返回——最薄壳）+ `service/`（全部业务逻辑，单实现直接写类不建接口）+ `config/`（本包装配类，按需）+ 其他功能目录（如 `event/` 事件协议、`memory/` 会话键、`callback/` 回调——**目录名与其中类的角色呼应**）；**不存在根级"组装根"，也不存在包内再分层级的子域包**。
>
> ② **类名后缀与目录呼应、业务线用前缀区分**：挂 `@RestController` 的类一律 `XxxController`、业务类一律 `XxxService`、装配类一律 `XxxConfig`；business 包内三条业务线**不建子包**，用类名前缀区分（`DaToolController`/`CsToolController`/`KmToolController` 同层并列），路由仍带线名（`/demo05/business/da/tools`）。
>
> ③ **跨包只走 HTTP**：包间**零 Java 依赖**（禁止 import 别包任何类），互相借力一律调对方 **controller 暴露的 HTTP 端点**（学习态单进程也走 `localhost:8081` 自调用，与真实微服务唯一区别是部署形态）。业务线是**工具提供方**：暴露工具清单与执行端点，启动时向平台自注册。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo05
> ├── ApplicationDemo05.java      # 步骤 1：启动类，放包根让组件扫描覆盖全部一级包
> ├── platform/                   # 平台服务：统一对话入口 + 记忆 + 工具注册表（功能目录一级平铺）
> │   ├── controller/
> │   │   ├── ChatController.java         # 步骤 3：/demo05/chat SSE 入口（薄壳）
> │   │   └── ToolhubController.java      # 步骤 5：/demo05/toolhub 注册端点（平台内预留工具目录契约，04 拆 toolhub 包接管）
> │   ├── service/
> │   │   ├── ChatService.java            # 步骤 3：对话业务（HTTP → ChatService → SSE 流式）
> │   │   └── ToolRegistryService.java    # 步骤 5：工具注册表（三线工具描述的内存注册）
> │   ├── config/
> │   │   ├── ChatConfig.java             # 步骤 3：ChatClient Bean 装配
> │   │   └── MemoryConfig.java           # 步骤 4：ChatMemory Bean 装配
> │   ├── event/
> │   │   └── AgentEvent.java             # 步骤 3：返回给前端的事件协议
> │   ├── memory/
> │   │   └── SessionMemory.java          # 步骤 4：业务线命名空间会话键
> │   └── callback/
> │       └── RemoteToolCallback.java     # 步骤 5：远程工具回调（HTTP 打业务线 /tools/execute）
> └── business/                   # 三条业务线：互不依赖、不 import 平台任何类，只走 HTTP（Da/Cs/Km 前缀类平铺）
>     ├── controller/
>     │   ├── DaToolController.java       # 步骤 2：da 线工具清单+执行端点（/demo05/business/da/tools）
>     │   ├── CsToolController.java       # 步骤 7：cs 线工具端点（与 da 同构）
>     │   └── KmToolController.java       # 步骤 8：km 线工具端点（与 da 同构）
>     ├── service/
>     │   ├── DaToolsService.java         # 步骤 2：da 线工具业务
>     │   ├── CsToolsService.java         # 步骤 7：cs 线工具业务
>     │   └── KmToolsService.java         # 步骤 8：km 线工具业务
>     └── config/
>         ├── DaLineConfig.java           # 步骤 6：da 线启动自注册（ApplicationReadyEvent）
>         ├── CsLineConfig.java           # 步骤 7：cs 线启动自注册
>         └── KmLineConfig.java           # 步骤 8：km 线启动自注册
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

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo05.yaml`——**profile 名必须与配置文件名一致**，否则配置整份不生效（本项目曾踩过的真实缺陷）。启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖全部一级包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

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

### 步骤 2：数据线的工具端点（业务线 = 工具提供方）

**为什么**：本项目的架构里，**业务线的角色是"工具提供方"**——对话入口在平台（下一步建），业务线只负责两件事：告诉平台"我有哪些工具"（清单端点）、替平台执行工具（执行端点）。先建最薄的一层 HTTP 壳把"请求能进来"验证掉。命名纪律：挂 `@RestController` 的类叫 `DaToolController`（`Da` 前缀 = 数据线，`Controller` 后缀 = 角色），放进 `business/controller/`；业务全在 `business/service/DaToolsService`，Controller 只做参数接收与转发。

`demo/demo05/business/service/DaToolsService.java`（工具业务：执行逻辑全在这。**实体化三要点**：① 工具入参不手解 JSON 字符串——定义 `SqlQueryArgs` record，让 Jackson 反序列化，取值有类型保障；② 工具的 JSON Schema 也不手写——定义 `JsonSchema` record 结构，用序列化生成；③ **工具返回值同样实体化**——成功返回 `SqlQueryResult`、失败返回 `ToolError`，全部经 `write()` 序列化（为什么：手写 JSON 字符串有转义地狱、无编译期检查、重构失效三个痛点，record + 序列化让结构错误在编译期暴露）。这些 record 定义在 service，同包的 controller/config 直接复用）：

```java
package demo.demo05.business.service;

import tools.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 数据线工具业务：按工具名执行，返回结果字符串。 */
@Service
public class DaToolsService {

    // ★ 工具命名规范：工具名会原样作为 OpenAI 兼容 API 的 tools[].function.name 发给模型，
    //   各供应商普遍校验 ^[a-zA-Z0-9_-]+$（只允许字母/数字/下划线/中划线）——禁止用点号
    //   （如 sql-query 会被 400 拒绝），层级分隔一律用中划线（sql-query）。

    /** JSON Schema 的实体化描述（record + 序列化生成，禁止手写 JSON 字符串）。 */
    public record PropertySpec(String type) {}

    public record JsonSchema(String type, Map<String, PropertySpec> properties, List<String> required) {}

    /** sql-query 的入参 Schema：唯一权威定义，controller 清单与 config 自注册都从这里序列化。 */
    public static final JsonSchema SQL_QUERY_SCHEMA = new JsonSchema(
            "object", Map.of("sql", new PropertySpec("string")), List.of("sql"));

    /** 工具入参实体：LLM 传来的 arguments JSON 反序列化成它。 */
    public record SqlQueryArgs(String sql) {}

    /** 查询结果实体：成功/失败都是 record 序列化，零手写 JSON。 */
    public record SalesRow(String month, double amount) {}

    public record SqlQueryResult(String sql, List<SalesRow> rows) {}

    public record ToolError(String error, String fix) {}

    private final ObjectMapper objectMapper;

    public DaToolsService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 按名执行工具。arguments 是 JSON 字符串（与 LLM 侧工具入参同格式）。 */
    public String execute(String name, String arguments) {
        return switch (name) {
            case "sql-query" -> sqlQuery(arguments);
            default -> write(new ToolError("未知工具：" + name, "查看 GET /tools 的工具清单"));
        };
    }

    private String sqlQuery(String arguments) {
        try {
            SqlQueryArgs args = objectMapper.readValue(arguments, SqlQueryArgs.class);
            // 真实实现接查询引擎（SQL 网关）；此处返回示意数据
            var rows = List.of(new SalesRow("2026-07", 123456.0));
            return write(new SqlQueryResult(args.sql(), rows));
        } catch (Exception e) {
            // 可行动错误信息：error 说哪错了，fix 告诉怎么改（文案用文字描述，不写 JSON 字面量）
            return write(new ToolError("arguments 反序列化失败", "传 JSON 对象，含一个字符串字段 sql，取值为要执行的 SQL 语句；形态参考 GET /tools 返回的 inputSchema"));
        }
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("工具结果序列化失败", e);
        }
    }
}
```

`demo/demo05/business/controller/DaToolController.java`（薄壳：只转发，业务在 service。Schema 从 `DaToolsService.SQL_QUERY_SCHEMA` 序列化而来——业务代码里零手写 JSON）：

```java
package demo.demo05.business.controller;

import tools.jackson.databind.ObjectMapper;

import demo.demo05.business.service.DaToolsService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/demo05/business/da/tools")
public class DaToolController {

    private final DaToolsService tools;
    private final ObjectMapper objectMapper;

    public DaToolController(DaToolsService tools, ObjectMapper objectMapper) {
        this.tools = tools;
        this.objectMapper = objectMapper;
    }

    /** 工具清单条目：名字 + 给 LLM 看的描述 + 入参 JSON Schema（线格式是字符串，由 record 序列化而来）。 */
    public record ToolSpec(String name, String description, String inputSchema) {
    }

    @GetMapping
    public List<ToolSpec> list() {
        return List.of(new ToolSpec(
                "sql-query",
                "对集团数据仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。",
                schema()));
    }

    private String schema() {
        try {
            return objectMapper.writeValueAsString(DaToolsService.SQL_QUERY_SCHEMA);
        } catch (Exception e) {
            throw new IllegalStateException("Schema 序列化失败", e);
        }
    }

    public record ExecuteRequest(String name, String arguments) {
    }

    @PostMapping("/execute")
    public String execute(@RequestBody ExecuteRequest req) {
        return tools.execute(req.name(), req.arguments());
    }
}
```

**✅ 立即验证**：

```bash
curl http://localhost:8081/demo05/business/da/tools
# 预期输出：
# [{"name":"sql-query","description":"对集团数据仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。","inputSchema":"{\"type\":\"object\",\"properties\":{\"sql\":{\"type\":\"string\"}},\"required\":[\"sql\"]}"}]

curl -s -X POST "http://localhost:8081/demo05/business/da/tools/execute" \
  -H "Content-Type: application/json" \
  -d '{"name":"sql-query","arguments":"{\"sql\":\"SELECT * FROM sales WHERE month='2026-07'\"}"}'
# 预期输出（SqlQueryResult 实体序列化：sql 原样带回 + rows 数据）：
# {"sql":"SELECT * FROM sales WHERE month='2026-07'","rows":[{"month":"2026-07","amount":123456.0}]}
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo05` 包根）；JSON 转义报错 → `arguments` 里的引号要转义（工具入参是 JSON 字符串）。

---

### 步骤 3：平台对话闭环（HTTP → ChatService → SSE 流）

**为什么**：平台是**统一对话入口**——`/demo05/chat`，请求体自带 `businessLine`，一个端点服务所有线。四个类各司其职、各进自己的功能目录：`AgentEvent` 是返回给前端的事件协议（sealed interface = 编译期穷尽所有事件类型，放 `platform/event/`）；`ChatConfig` 装配一个全局 `ChatClient` 单例 Bean（放 `platform/config/`——构建成本一次付清，所有对话复用同一份模型参数）；`ChatService` 持有全部对话业务（构造 Prompt、调模型、包装事件流，放 `platform/service/`）；`ChatController` 是最薄壳（只做参数接收与转发，放 `platform/controller/`）。

`demo/demo05/platform/event/AgentEvent.java`：

```java
package demo.demo05.platform.event;

/** Agent 事件协议（v1 最小形态：增量 token / 完成）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}
}
```

`demo/demo05/platform/config/ChatConfig.java`：

```java
package demo.demo05.platform.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    /** 全局唯一 ChatClient：模型参数来自 application-demo05.yaml，构建一次、全部对话复用。 */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}
```

`demo/demo05/platform/service/ChatService.java`（单实现直接写类，不建接口）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String businessLine, String sessionId,
                                                  String userId, String message) {
        return client
                .prompt()
                .system(resolveSystemPrompt(businessLine))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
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

`demo/demo05/platform/controller/ChatController.java`：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.service.ChatService;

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

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    public record ChatRequest(String businessLine, String sessionId,
                              String userId, String message) {
    }

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(req.businessLine(), req.sessionId(), req.userId(), req.message());
    }
}
```

**✅ 立即验证**：

```bash
curl -N -X POST "http://localhost:8081/demo05/chat" \
  -H "Content-Type: application/json" \
  -d '{"businessLine":"da","sessionId":"s1","userId":"u1","message":"用一句话介绍你自己"}'
```

预期输出（SSE 流，delta 内容因模型而异）：

```
data:{"delta":"我是"}
data:{"delta":"数据分析"}
data:{"delta":"助手。"}
```

失败排查：404 → Controller 没被扫到（启动类是否在包根）；401/模型错误 → `DEEPSEEK_API_KEY` 未 export。

---

### 步骤 4：会话记忆（连问两轮记得上一句）

**为什么**：没有记忆，每轮对话都是失忆重启。Spring AI 2.0.0 的会话记忆三件套：`ChatMemory`（内存仓库 + 消息窗口，Bean 装配放 `platform/config/MemoryConfig`）、`SessionMemory`（把"业务线命名空间"藏进会话键——`da:s1` 与 `cs:s1` 互不可见，这是未来 v6 隔离的雏形；放 `platform/memory/`，目录名即功能，chat 与 memory 同属 platform 组件，包内直注实现类）、ChatClient 的 `advisor` 挂接（**必须显式挂 `MessageChatMemoryAdvisor`**——2.0.0 的自动配置只装配 `ChatMemory` Bean、不会自动挂 advisor（javap 实证）；`ChatMemory.CONVERSATION_ID` 参数告诉 advisor 本轮属于哪个会话）。

`demo/demo05/platform/memory/SessionMemory.java`（单实现直接写类，不建接口）：

```java
package demo.demo05.platform.memory;

import org.springframework.stereotype.Component;

/** 会话记忆门面：按业务线命名空间隔离，同一 sessionId 跨业务线互不可见。 */
@Component
public class SessionMemory {

    /** 生成带命名空间的会话键（"da:s1" 形态）。 */
    public String conversationId(String businessLine, String sessionId) {
        return businessLine + ":" + sessionId;
    }
}
```

`demo/demo05/platform/config/MemoryConfig.java`（**记忆模块自己的 Bean 装配**——配置类跟随所属组件包的 `config/`，不存在根级统一 config）：

```java
package demo.demo05.platform.config;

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

在 `demo/demo05/platform/service/ChatService.java` **整类替换为**（新增记忆：注入 `ChatMemory` + 显式挂 `MessageChatMemoryAdvisor` + 传会话键参数；其余与步骤 3 一致）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.memory.SessionMemory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    // ★ 本步新增：会话记忆两个依赖（步骤 3 的版本没有它们）
    private final ChatClient client;
    private final SessionMemory sessionMemory;
    private final ChatMemory chatMemory;

    // ★ 本步修改：构造器参数增加 sessionMemory、chatMemory 两项（步骤 3 只有 client 一个参数）
    public ChatService(ChatClient client, SessionMemory sessionMemory, ChatMemory chatMemory) {
        this.client = client;
        this.sessionMemory = sessionMemory;
        this.chatMemory = chatMemory;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String businessLine, String sessionId,
                                                  String userId, String message) {
        return client
                .prompt()
                .system(resolveSystemPrompt(businessLine))
                .advisors(a -> a
                        // ★ 本步新增：以下 advisors(...) + param(...) 三行，把记忆 Advisor 挂到请求链（步骤 3 没有这个 advisors 块）
                        // ⚠ 记忆 Advisor 必须显式挂载：2.0.0 的自动配置只装配 ChatMemory Bean，
                        // 不会自动把 MessageChatMemoryAdvisor 挂到 ChatClient（javap 实证）
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                        .param(ChatMemory.CONVERSATION_ID,
                                sessionMemory.conversationId(businessLine, sessionId)))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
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

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"da","sessionId":"s-mem","userId":"u1","message":"记住数字 42"}' > /dev/null
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"da","sessionId":"s-mem","userId":"u1","message":"我刚才让你记住的数字是多少？"}'
```

预期：第二轮的 delta 里出现 `42`（第一轮被记住了）。

失败排查：答不出 → `MessageChatMemoryAdvisor` 没挂（只传 param 不挂 advisor 记忆不生效）或键没带 `da:` 前缀。隔离性补测：换 `businessLine` 同 sessionId 再问，应答不出。

---

### 步骤 5：工具注册表与远程工具回调（平台接住业务线的工具）

**为什么**：模型解决不了"实时数据"，要让模型调**业务线的工具**——但业务线与平台之间**没有 Java 依赖**（跨包零依赖铁律），工具对象传不过来，能传的只有三样：名字、描述、入参 Schema（JSON 字符串）。所以平台侧需要两样东西：**注册表**（`ToolRegistryService`，记住每条线注册了哪些工具描述，放 `platform/service/`）与**远程工具回调**（`RemoteToolCallback` 实现 Spring AI 的 `ToolCallback` 接口，放 `platform/callback/`——模型发起工具调用时，它通过 HTTP 调业务线的 `/tools/execute` 端点拿结果。这正是真实微服务工具服务的通信形态，04 篇会把注册表独立成 toolhub 组件包）。

`demo/demo05/platform/service/ToolRegistryService.java`（单实现直接写类，不建接口；platform 内部 chat 同包跨功能目录直注）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.callback.RemoteToolCallback;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** 工具注册表：业务线（经注册端点）→ 工具描述；按线 + 名字解析出可调用的 ToolCallback。 */
@Service
public class ToolRegistryService {

    /** 工具描述（跨包能传的三样东西：名字、描述、入参 Schema）。 */
    public record ToolSpec(String name, String description, String inputSchema) {}

    private record Registration(String businessLine, ToolSpec spec) {}

    private final List<Registration> registrations = new CopyOnWriteArrayList<>();

    /** 注册：业务线启动时（或手动 curl）调用。 */
    public void register(String businessLine, List<ToolSpec> specs) {
        specs.forEach(spec -> registrations.add(new Registration(businessLine, spec)));
    }

    /** 按业务线 + 声明的工具名过滤，产出真正可执行的远程回调。 */
    public List<ToolCallback> resolve(String businessLine, List<String> requestedTools) {
        return registrations.stream()
                .filter(r -> r.businessLine().equals(businessLine))
                .filter(r -> requestedTools.contains(r.spec().name()))
                .map(r -> (ToolCallback) new RemoteToolCallback(businessLine, r.spec()))
                .toList();
    }

    /** 查询已注册的全部线:工具名（管理端点用，验证注册是否成功）。 */
    public Map<String, List<String>> registeredToolNames() {
        return Map.of("lines", registrations.stream()
                .map(r -> r.businessLine() + ":" + r.spec().name())
                .distinct()
                .toList());
    }
}
```

`demo/demo05/platform/callback/RemoteToolCallback.java`：

```java
package demo.demo05.platform.callback;

import demo.demo05.platform.service.ToolRegistryService;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** 远程工具回调：模型发起工具调用 → HTTP 打业务线的 /tools/execute 拿结果。 */
public class RemoteToolCallback implements ToolCallback {

    private final String businessLine;
    private final ToolRegistryService.ToolSpec spec;
    private final RestClient http = RestClient.create();

    public RemoteToolCallback(String businessLine, ToolRegistryService.ToolSpec spec) {
        this.businessLine = businessLine;
        this.spec = spec;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(spec.inputSchema())
                .build();
    }

    @Override
    public String call(String toolInput) {
        // 学习态：同步 HTTP 自调用 localhost:8081；生产态 = 独立 tool-service + 超时/重试/熔断（04/08 篇）
        return http.post()
                .uri("http://localhost:8081/demo05/business/{line}/tools/execute", businessLine)
                .body(Map.of("name", spec.name(), "arguments", toolInput))
                .retrieve()
                .body(String.class);
    }
}
```

`demo/demo05/platform/controller/ToolhubController.java`（注册端点，薄壳转发）：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.service.ToolRegistryService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo05/toolhub")
public class ToolhubController {

    private final ToolRegistryService registry;

    public ToolhubController(ToolRegistryService registry) {
        this.registry = registry;
    }

    public record RegisterRequest(String businessLine, List<ToolRegistryService.ToolSpec> tools) {}

    @PostMapping("/register")
    public Map<String, String> register(@RequestBody RegisterRequest req) {
        registry.register(req.businessLine(), req.tools());
        return Map.of("status", "registered", "line", req.businessLine());
    }

    /** 查询端点：注册表内容接口可观察（验证自注册是否成功的出口）。 */
    @GetMapping("/tools")
    public Map<String, List<String>> tools() {
        return registry.registeredToolNames();
    }
}
```

在 `demo/demo05/platform/service/ChatService.java` **整类替换为**（新增工具注册表：`ToolRegistryService` 注入 + `.tools(...)` 挂接 + `enabledTools` 参数；其余与步骤 4 一致）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.memory.SessionMemory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.util.List;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    // ★ 本步新增：toolRegistry 字段与构造器第 4 个参数（步骤 4 版本只有前三个）
    private final ChatClient client;
    private final SessionMemory sessionMemory;
    private final ChatMemory chatMemory;
    private final ToolRegistryService toolRegistry;

    public ChatService(ChatClient client, SessionMemory sessionMemory,
                       ChatMemory chatMemory, ToolRegistryService toolRegistry) {
        this.client = client;
        this.sessionMemory = sessionMemory;
        this.chatMemory = chatMemory;
        this.toolRegistry = toolRegistry;
    }

    // ★ 本步修改：方法签名增加第 5 个参数 enabledTools（步骤 4 版本只有 4 个参数）
    public Flux<ServerSentEvent<AgentEvent>> chat(String businessLine, String sessionId,
                                                  String userId, String message,
                                                  List<String> enabledTools) {
        return client
                .prompt()
                .system(resolveSystemPrompt(businessLine))
                .advisors(a -> a
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build()) // 记忆 Advisor 显式挂载（见步骤 4 说明）
                        .param(ChatMemory.CONVERSATION_ID,
                                sessionMemory.conversationId(businessLine, sessionId)))
                // ★ 本步新增：挂接本线已注册的远程工具（步骤 4 版本没有这一行）
                .tools(toolRegistry.resolve(businessLine, enabledTools))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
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

在 `demo/demo05/platform/controller/ChatController.java` **整类替换为**（`ChatRequest` 增加 `enabledTools` 字段并透传——本步才用到，零提前；其余与步骤 3 一致）：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

import java.util.List;

@RestController
@RequestMapping("/demo05/chat")
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    // ★ 本步修改：ChatRequest 增加第 5 个字段 enabledTools（步骤 3 版本只有 4 个字段）
    public record ChatRequest(String businessLine, String sessionId,
                              String userId, String message,
                              List<String> enabledTools) {
    }

    // ★ 本步修改：chat.chat(...) 调用末尾透传 req.enabledTools()（步骤 3 版本只传 4 个参数）
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(req.businessLine(), req.sessionId(), req.userId(),
                req.message(), req.enabledTools());
    }
}
```

**✅ 立即验证**（先手动注册 da 工具——第 6 步会把这一步自动化）：

```bash
curl -s -X POST "http://localhost:8081/demo05/toolhub/register" \
  -H "Content-Type: application/json" \
  -d '{"businessLine":"da","tools":[{"name":"sql-query","description":"对集团数据仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。","inputSchema":"{\"type\":\"object\",\"properties\":{\"sql\":{\"type\":\"string\"}},\"required\":[\"sql\"]}"}]}'
# 预期输出：
# {"status":"registered","line":"da"}

curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：
# {"lines":["da:sql-query"]}

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"da","sessionId":"s-tool","userId":"u1","message":"查一下 2026-07 的销售额","enabledTools":["sql-query"]}' | grep -c 123456
# 预期输出：1（模型经 RemoteToolCallback → HTTP → DaToolsService 拿到示意数据）
```

失败排查：`grep -c` 为 0 → 注册没成功（先查 `/demo05/toolhub/tools`）；有注册但不调用 → `enabledTools` 漏传或与注册名不一致（静默过滤是设计：声明即边界）。

---

### 步骤 6：业务线自注册（干掉手动 curl）

**为什么**：上一步手动 `curl` 注册能跑通，但"每条业务线上线都要人肉注册"就是烟囱病。解法：**自注册**——业务线自己的装配类在启动时，用 HTTP 把本线工具清单 POST 给平台注册端点（装配类放 `business/config/`，命名 `DaLineConfig`——`Da` 前缀标线、`Config` 后缀标角色）。注意业务线**没有 import 平台任何类**（零 Java 依赖），它只知道一个 URL——这就是未来微服务的服务自注册模式（04 篇注册中心的前身）。

`demo/demo05/business/config/DaLineConfig.java`（数据线自己的 config：只依赖一个 URL，不依赖平台任何类。Schema 同样从 `DaToolsService.SQL_QUERY_SCHEMA` 序列化——同包复用，业务代码零手写 JSON）：

```java
package demo.demo05.business.config;

import tools.jackson.databind.ObjectMapper;

import demo.demo05.business.service.DaToolsService;

import java.util.List;
import java.util.Map;

import org.springframework.web.client.RestClient;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/** 数据线装配：应用就绪后向平台自注册本线工具（HTTP，零 Java 依赖）。 */
@Configuration
public class DaLineConfig {

    private final RestClient http = RestClient.create();
    private final ObjectMapper objectMapper;

    public DaLineConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ★ 本步修改：原为 @PostConstruct——装配期执行时 Netty 还没监听 8081，自注册必然 Connection refused；
    //   改为监听 ApplicationReadyEvent，应用完全就绪（端口已监听）后才发 HTTP 注册
    @EventListener(ApplicationReadyEvent.class)
    void registerTools() {
        try {
            http.post()
                    .uri("http://localhost:8081/demo05/toolhub/register")
                    .body(Map.of(
                            "businessLine", "da",
                            "tools", List.of(Map.of(
                                    "name", "sql-query",
                                    "description", "对集团数据仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。",
                                    "inputSchema", objectMapper.writeValueAsString(DaToolsService.SQL_QUERY_SCHEMA)))))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            throw new IllegalStateException("数据线工具自注册失败", e);
        }
    }
}
```

**✅ 立即验证**（重启应用——清掉进程内存的注册表，验证自注册生效）：

```bash
# 重启后不要手动 curl register，直接：
curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：
# {"lines":["da:sql-query"]}

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"da","sessionId":"s-r2","userId":"u1","message":"查一下 2026-07 的销售额","enabledTools":["sql-query"]}' | grep -c 123456
# 预期输出：1
```

失败排查：`/toolhub/tools` 为空 → 自注册没执行（启动日志 grep `ApplicationReadyEvent` 或 `自注册` 确认方法被调用；若改动时不小心换回了 `@PostConstruct`，会复现下方"时序坑"的 Connection refused）。

> **时序坑原理（初学者必看——为什么是 `@EventListener(ApplicationReadyEvent)` 而不是 `@PostConstruct`）**：Spring 的启动顺序是"先装配 Bean、后启动 Web 服务器"——`@PostConstruct` 在 **Bean 初始化阶段**执行，此时 Netty 还没开始监听 8081，往 `localhost:8081` 发 HTTP 必然 `Connection refused`（100% 复现，不是概率）。`ApplicationReadyEvent` 在应用**完全就绪**（端口已监听）后才发布，此时自注册才能成功。这个坑本身就是"进程内启动时序"的真实教训；生产态注册中心（04 篇）在此之上还有重试机制兜底。

---

### 步骤 7：跨线工具隔离（da 请求 cs 的工具 = 不可见）

**为什么**：三座烟囱的痛点之一是"工具重复 + 越权使用"。注册表按业务线分组后，`resolve` 的过滤让**跨线工具天然不可见**——da 的对话只能解析出 `da:` 前缀注册的工具。现在建 cs 线（与 da 同构三件套：service + controller + config，类名前缀换 `Cs`，平铺进 business 的同名功能目录）验证这条边界。

`demo/demo05/business/service/CsToolsService.java`（与 DaToolsService 同构：执行逻辑在 service）：

```java
package demo.demo05.business.service;

import org.springframework.stereotype.Service;

/** 客服线工具业务：按工具名执行。 */
@Service
public class CsToolsService {

    public String execute(String name, String arguments) {
        return switch (name) {
            case "ticket-create" -> createTicket(arguments);
            default -> "未知工具：" + name;
        };
    }

    private String createTicket(String arguments) {
        // 真实实现接工单系统；此处返回示意工单号
        return "ticket-" + Integer.toHexString(arguments.hashCode());
    }
}
```

`demo/demo05/business/controller/CsToolController.java`（薄壳，与 DaToolController 同构：路由 `/demo05/business/cs/tools`、清单 `ticket-create`、描述"创建一张客服工单并返回工单号。"、Schema `{"type":"object","properties":{"userId":{"type":"string"},"description":{"type":"string"}},"required":["userId","description"]}`）。

`demo/demo05/business/config/CsLineConfig.java`（与 DaLineConfig 同构：`businessLine` 换 `"cs"`、工具清单换 `ticket-create`；**同样用 `@EventListener(ApplicationReadyEvent.class)`**，不要退回 `@PostConstruct`）。

**✅ 立即验证**：

```bash
# da 的对话请求 cs 的工具 → 注册表解析不出，模型侧看不到
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"da","sessionId":"s-x","userId":"u1","message":"帮我建一张工单","enabledTools":["ticket-create"]}'
# 预期：输出中没有 ticket- 开头的工单号（模型无工具可用，只能口头说明）

curl http://localhost:8081/demo05/toolhub/tools
# 预期输出（cs 自注册也生效了）：
# {"lines":["da:sql-query","cs:ticket-create"]}
```

---

### 步骤 8：三线齐活（km 上线，平台代码零改动）

**为什么**：复制数据线的模式铺满第三条线——这一步你应该感觉到"只是填数据"：工具 service、薄壳 Controller、自注册 config，**平台代码一行不改**（步骤 5 注册表的红利）。这正是中台"能力复用、业务自治"目标的第一次兑现。

`demo/demo05/business/service/KmToolsService.java`（同构：工具 `doc-search`，描述"在内部文档库中检索与关键词相关的段落。"，Schema `{"type":"object","properties":{"keyword":{"type":"string"}},"required":["keyword"]}`，执行返回 `"命中内部文档：关于 " + 关键词 + " 的段落（v1 示意）。"`）。

`demo/demo05/business/controller/KmToolController.java` 与 `demo/demo05/business/config/KmLineConfig.java` 同构（路由 `/demo05/business/km/tools`、`businessLine` 换 `"km"`）。

在 `demo/demo05/platform/service/ChatService.java` 把 `resolveSystemPrompt` 方法**整方法替换为**（补 cs/km 两个分支——本步才用到，零提前）：

```java
    private String resolveSystemPrompt(String businessLine) {
        return switch (businessLine) {
            case "da" -> "你是数据分析助手，只执行只读 SQL 查询并解释结果。";
            // ★ 本步新增：cs、km 两个分支（此前只有 da + default）
            case "cs" -> "你是客服助手，处理咨询与工单。";
            case "km" -> "你是知识管理助手，基于内部文档回答。";
            default -> "你是通用助手。";
        };
    }
```

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"cs","sessionId":"s8-cs","userId":"u1","message":"帮我建一张工单，描述：系统闪退","enabledTools":["ticket-create"]}'
# 预期：出现 ticket- 开头的工单号

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"businessLine":"km","sessionId":"s8-km","userId":"u1","message":"帮我找一下关于向量数据库的文档","enabledTools":["doc-search"]}'
# 预期：出现"命中内部文档"字样（doc-search 经 HTTP 回调执行）
```

---

### 步骤 9：依赖规则自查（接口化收口）

**为什么**：此刻包依赖是干净的——business 包内部三条线靠类名前缀区分、互不依赖；business 不 import platform 任何类（工具注册与执行全走 HTTP）；platform 内部各功能目录同属平台组件直注实现类。但没有任何东西**阻止**下一个改动把它弄脏。学习态不引入 ArchUnit（那属于构建期单测，不属于接口验证），改用**两项接口可观察的收口动作**：

① **启动即全量冒烟**：重启应用（自注册自动完成），下面的命令序列就是依赖健康度的接口证明——任何一个包依赖断裂（Bean 缺失/循环依赖）都会在启动或冒烟时爆掉：

```bash
curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：{"lines":["da:sql-query","cs:ticket-create","km:doc-search"]}

for line in da cs km; do
  curl -s -o /dev/null -w "%{http_code} " -X POST "http://localhost:8081/demo05/chat" \
    -H "Content-Type: application/json" \
    -d "{\"businessLine\":\"$line\",\"sessionId\":\"smoke\",\"userId\":\"u1\",\"message\":\"hi\",\"enabledTools\":[]}"
done; echo
# 预期输出：200 200 200
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `business/*` 内部没有任何跨线 import（Da/Cs/Km 三线只靠类名前缀区分）；`business/*` 不 import `platform/*` 的任何类（跨包只准 HTTP）
- [ ] `business/*` 的 Controller 只做参数接收与转发，业务逻辑全部在 `service/`
- [ ] `platform/*` 内部不 import `business/*`（工具经注册表 + HTTP 回调，平台不知道业务类存在）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾、业务类以 `Service` 结尾、装配类以 `Config` 结尾；所有端点带 `/demo05` 前缀；business 包内没有 Da/Cs/Km 子包（前缀平铺）

**✅ 立即验证**：上面的冒烟命令即本步验证（三线全 200 = 依赖结构在运行期成立）。

失败排查：冒烟 500 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 4/5 的装配）；`/toolhub/tools` 缺线 → 对应 config 自注册失败（回查步骤 6 的时序坑）。

---

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 三线可用 | `/demo05/chat` 以 da/cs/km 各连发 3 轮全部 SSE 正常（步骤 3/8 验证） |
| 2 | 记忆与隔离 | 同 sessionId 二轮追问记得；`da:` 与 `cs:` 键互不可见（步骤 4） |
| 3 | 工具与过滤 | 声明即边界：未声明工具 0 次出现在模型侧；跨线工具不可见（步骤 5/7） |
| 4 | 自注册 | 重启后 `/demo05/toolhub/tools` 显示三线工具，无手动注册（步骤 6/9） |
| 5 | 依赖规则 | 三线冒烟 200×3 + 人工核对清单过（步骤 9） |
| 6 | 部署形态 | 单 jar 单进程、8081、两段式配置（步骤 1） |

## 5. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **成本黑箱**：三线共享进程、LLM 调用无计量，账单无法按线拆分
2. **密钥散乱**：供应商 Key 直连业务进程，审计不过
3. **供应商锁定**：模型参数写死，换模型要改业务代码
4. **无故障域**：一个线的大查询拖累全部
5. **工具调用混在对话流**：远程工具回调与 LLM 请求同进程同线程，工具慢会拖垮对话——需要独立工具服务

→ 这五条全部指向 **LLM 调用收口到网关 + 工具服务化**。[02-LLM网关独立.md](02-LLM网关独立.md)
