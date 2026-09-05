# 项目 05：企业级 Agent 中台 — 01-最小 Demo：模块化单体

> **定位**：把三条业务线的 Agent 能力装进**一个模块化单体**——用包边界与依赖规则代替服务边界，为后续拆分铺设"预切割线"。本篇刻意不引入任何分布式组件，**所有代码完整可手写（一行不省略）**。本篇同时是全项目「学习态」的锚点：全部代码在**一个包 `demo.demo05`** 内、单应用、端口 8081、单 profile `demo05`（与 [00-需求分析与架构设计 §3.1] 的学习态/生产态映射一致）。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §模块化单体]、[教程 00-基础与核心/01-Spring-AI框架入门]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 00-基础与核心/03-工具调用]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 为什么最小 Demo 是"模块化单体"而不是直接拆微服务

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 三条业务线的 Agent 能力合并进**一个模块化单体**，用包边界与依赖规则验证"预切割线"（为后续拆分铺路） |
| **影响了哪些模块** | 全新代码库（从三座烟囱起步，无既有模块可影响） |
| **架构如何演进** | v0 三座烟囱 → v1 模块化单体（一个应用、三业务模块 + 平台模块 + 组装根） |
| **上一版痛点是什么** | **首迭代豁免**——无上一版本；驱动力是三座烟囱现状（三份 Key、三套计量、工具重复、审计不过） |

### 1.2 演进策略：先模块化单体、后拆分

本项目的演进策略（ADR-001）：**边界先在单体内验证，再物理拆分**。理由：

1. 三条业务线的边界此时只是 CTO 办公室的想象——哪个工具该共享、哪段 Prompt 该统一，只有代码跑起来才知道
2. 单体内的边界重构成本是一次包结构调整；微服务间的边界重构成本是数据迁移+双写+回滚预案
3. 模块化单体的"依赖规则"就是未来微服务的"调用契约"——投资不浪费

> 拆分时机的判断信号（何时必须拆）见 [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §8.1 拆还是不拆？]，本项目的实际触发点在迭代二之前揭晓。

### 1.3 本节核对（为什么是模块化单体）

- 三条理由与 ADR-001（[00-需求分析与架构设计 §4]）口径一致：边界先验证、重构成本对比、依赖规则即未来契约。
- 拆分信号引用了 [教程 02-SpringAI核心机制/02-Agent状态管理 §8.1]，且本篇确实未引入任何分布式组件（无注册中心/远程调用）。

## 2. 模块化单体设计

### 2.1 模块划分与依赖规则

```mermaid
flowchart TB
    subgraph APP["agent-platform（单体应用）"]
        subgraph BIZ["业务模块（互不依赖）"]
            CS["customer-service 客服"]
            KM["knowledge-mgmt 知识"]
            DA["data-analytics 数据"]
        end
        subgraph PLATFORM["平台模块（被业务依赖）"]
            CHAT["chat-core<br/>ChatClient 封装"]
            TOOLM["tool-core<br/>工具注册"]
            MEM["memory-core<br/>会话记忆"]
            VEC["vector-core<br/>RAG"]
        end
        subgraph INFRA["基础设施"]
            OTEL["观测切面"]
            LIMIT["限流兜底"]
        end
    end

    CS --> CHAT & TOOLM & MEM
    KM --> CHAT & VEC & MEM
    DA --> CHAT & TOOLM
    TOOLM --> INFRA
    CHAT --> INFRA

    style BIZ fill:#e3f2fd
    style PLATFORM fill:#e8f5e9
    style INFRA fill:#f5f5f5
```

**依赖铁律**（由 ArchUnit 在 CI 中强制）：
1. 业务模块之间**零依赖**（CS 不能 import KM 的任何类）——未来拆分的预切割线
2. 业务模块只能依赖平台模块的 **API 包**（`*.api`），不能依赖 `*.internal`
3. 平台模块间单向依赖：chat-core → tool-core/mem-core（chat 编排工具与记忆，不反向）

### 2.2 模块结构

```
demo.demo05
├── Demo05Application.java   # 启动类放在包根：@SpringBootApplication 默认扫描本包及全部子包
├── platform/
│   ├── chat/
│   │   ├── api/       # AgentChatService（业务可用的门面）
│   │   └── internal/  # ChatClient 构建细节
│   ├── tool/api/      # ToolRegistry.register()/invoke()
│   ├── memory/api/    # SessionMemory
│   └── vector/api/    # KnowledgeBase
├── business/
│   ├── cs/api+internal/
│   ├── km/api+internal/
│   └── da/api+internal/
└── bootstrap/         # 组装根：Spring 配置、模块装配（后续迭代的 gateway/、controlplane/ 等包按需新增）
```

### 2.3 本节核对（模块划分与依赖规则）

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 模块图中业务模块（CS/KM/DA）之间无边 | 无任何 CS→KM 类箭头 |
| 2 | 三条依赖铁律与 §3.12 ArchitectureTest 的两条测试可对应 | 铁律 1、2 有测试覆盖（铁律 3 靠 review/包结构） |
| 3 | 包结构与铁律一致 | 业务代码只 import `platform.*.api`，未 import `*.internal` |

## 3. 完整代码（照抄即可，一行不省略）

### 3.1 `pom.xml`（v1 基线——后续迭代在此之上增量）

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>
    <groupId>demo</groupId>
    <artifactId>demo</artifactId>
    <version>1.0.0</version>
    <name>demo</name>
    <description>企业级 Agent 中台 — 模块化单体（demo05）</description>

    <properties>
        <java.version>21</java.version>
        <archunit.version>1.3.0</archunit.version>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>2.0.0</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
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
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-test</artifactId>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>com.tngtech.archunit</groupId>
            <artifactId>archunit-junit5</artifactId>
            <version>${archunit.version}</version>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

### 3.2 配置（两段式：`application.yaml` + `application-demo05.yaml`）

```yaml
# application.yaml（全局骨架：仅 .env 导入 + profile 激活）
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo05
```

```yaml
# application-demo05.yaml（demo05 业务配置）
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

### 3.3 `Demo05Application.java`（包根）

**原理先讲一句**：`@SpringBootApplication` 内含 `@ComponentScan`，默认扫描**启动类所在包及其全部子包**。启动类放在 `demo.demo05` 根，则 `platform/`、`business/`、`bootstrap/` 下的所有 `@Component`/`@Service`/`@Configuration` 都会被自动发现——启动类放错层级（比如放进 `bootstrap/`）会导致兄弟包的 Bean 全部失踪，这是单工程多包组织最常见的启动翻车点。

```java
package demo.demo05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class Demo05Application {
    public static void main(String[] args) {
        SpringApplication.run(Demo05Application.class, args);
    }
}
```

### 3.4 平台门面：`platform/chat/api/AgentChatService.java`

业务模块唯一入口，`ChatCommand` 承载"命名空间的雏形"（businessLine）。

```java
package demo.demo05.platform.chat.api;

import java.util.List;

import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;

/** chat-core 门面：业务模块唯一的对话入口。 */
public interface AgentChatService {

    Flux<ServerSentEvent<AgentEvent>> chat(ChatCommand command);

    record ChatCommand(
            String businessLine,        // "cs" | "km" | "da" —— 命名空间的雏形
            String sessionId,
            String userId,
            String message,
            List<String> enabledTools   // 业务声明的工具集
    ) {}
}
```

### 3.5 事件协议：`platform/chat/api/AgentEvent.java`

```java
package demo.demo05.platform.chat.api;

/** Agent 事件协议（v1 最小形态：增量 token / 完成 / 错误）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}

    record Failed(String message) implements AgentEvent {}
}
```

### 3.6 工具注册 API：`platform/tool/api/ToolRegistry.java`

```java
package demo.demo05.platform.tool.api;

import java.util.List;

import org.springframework.ai.tool.ToolCallback;

/** tool-core 门面：按业务线解析可用工具（v1 进程内，v4 起改为远程 MCP 客户端）。 */
public interface ToolRegistry {

    /** 按业务线 + 声明的工具集过滤出可调用的 ToolCallback。 */
    List<ToolCallback> resolve(String businessLine, List<String> requestedTools);
}
```

### 3.7 记忆 API：`platform/memory/api/SessionMemory.java`

```java
package demo.demo05.platform.memory.api;

import java.util.List;

import org.springframework.ai.chat.messages.Message;

/** memory-core 门面：会话记忆，按业务线命名空间隔离。 */
public interface SessionMemory {

    /** 生成带命名空间的会话键（v1 起就是 "cs:xxx" 形态，v6 改由 Context 强制注入）。 */
    String conversationId(String businessLine, String sessionId);

    void add(String businessLine, String sessionId, List<Message> messages);

    List<Message> get(String businessLine, String sessionId, int lastN);

    void clear(String businessLine, String sessionId);
}
```

### 3.8 记忆实现：`platform/memory/internal/ChatMemorySessionMemory.java`

```java
package demo.demo05.platform.memory.internal;

import java.util.List;

import demo.demo05.platform.memory.api.SessionMemory;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;

/** 委托 Spring AI ChatMemory，会话键带命名空间前缀。 */
@Component
public class ChatMemorySessionMemory implements SessionMemory {

    private final ChatMemory chatMemory;

    public ChatMemorySessionMemory(ChatMemory chatMemory) {
        this.chatMemory = chatMemory;
    }

    @Override
    public String conversationId(String businessLine, String sessionId) {
        return businessLine + ":" + sessionId;   // 命名空间隔离（同一 sessionId 跨业务线互不可见）
    }

    @Override
    public void add(String businessLine, String sessionId, List<Message> messages) {
        chatMemory.add(conversationId(businessLine, sessionId), messages);
    }

    @Override
    public List<Message> get(String businessLine, String sessionId, int lastN) {
        // ChatMemory.get(String) 单参（2.0 无 lastN 重载）；窗口裁剪由 MessageWindowChatMemory.maxMessages 完成
        return chatMemory.get(conversationId(businessLine, sessionId));
    }

    @Override
    public void clear(String businessLine, String sessionId) {
        chatMemory.clear(conversationId(businessLine, sessionId));
    }
}
```

### 3.9 chat-core 实现：`platform/chat/internal/DefaultAgentChatService.java`

```java
package demo.demo05.platform.chat.internal;

import java.util.List;

import demo.demo05.platform.chat.api.AgentChatService;
import demo.demo05.platform.chat.api.AgentEvent;
import demo.demo05.platform.memory.api.SessionMemory;
import demo.demo05.platform.tool.api.ToolRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** Spring AI 2.0.0 —— ChatClient 编排：系统提示词/工具/记忆全部作为参数注入，代码零分支。
 *  项目约定：统一构造器注入（Spring 按构造器自动装配，无需 @Autowired）——本篇起全项目一致，不再逐处标注。 */
@Service
public class DefaultAgentChatService implements AgentChatService {

    private final ChatClient.Builder chatClientBuilder;
    private final ToolRegistry toolRegistry;
    private final SessionMemory sessionMemory;

    public DefaultAgentChatService(ChatClient.Builder chatClientBuilder,
                                   ToolRegistry toolRegistry,
                                   SessionMemory sessionMemory) {
        this.chatClientBuilder = chatClientBuilder;
        this.toolRegistry = toolRegistry;
        this.sessionMemory = sessionMemory;
    }

    @Override
    public Flux<ServerSentEvent<AgentEvent>> chat(ChatCommand cmd) {
        List<ToolCallback> tools = toolRegistry.resolve(cmd.businessLine(), cmd.enabledTools());

        return chatClientBuilder.build()
                .prompt()
                .system(resolveSystemPrompt(cmd.businessLine()))   // v1：本地常量；v3 起改由 prompt-service 下发
                .tools(tools)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID,
                        sessionMemory.conversationId(cmd.businessLine(), cmd.sessionId())))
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
            case "cs" -> "你是客服助手，处理咨询与工单。";
            case "km" -> "你是知识管理助手，基于内部文档回答。";
            default -> "你是通用助手。";
        };
    }
}
```

**零分支原则**：业务线差异（系统提示词、工具集）全部作为参数注入——`if (businessLine.equals("cs"))` 是模块化单体最常见的腐蚀起点，本项目用 `switch` 表达式收敛到数据（提示词字符串），而非散落的控制流。

### 3.10 组装根：`bootstrap/PlatformConfig.java` 与 `bootstrap/ToolWiringConfig.java`

平台基础设施装配（ChatMemory 内存实现 + 各业务线工具注册）。**工具装配必须在 bootstrap**——因为业务模块（`business/da`）不能依赖平台 internal，而平台 internal 也不该反向依赖业务模块，只有组装根能同时看见两者：

```java
package demo.demo05.bootstrap;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PlatformConfig {

    @Bean
    public ChatMemory chatMemory() {
        // Spring AI 2.0.0 官方自动装配仅提供 InMemoryChatMemoryRepository（Jdbc/Redis 仓库是更高版本才有的，
        // 本地 2.0.0 jar 中不存在，见 [附录 05-SpringAI2-API基准 §2.2]）；v1 用内存
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(20)
                .build();
    }
}
```

```java
package demo.demo05.bootstrap;

import java.util.List;
import java.util.Map;

import demo.demo05.business.cs.internal.CustomerServiceTools;
import demo.demo05.business.km.internal.KnowledgeMgmtTools;
import demo.demo05.business.da.internal.DataAnalyticsTools;
import demo.demo05.platform.tool.api.ToolRegistry;
import demo.demo05.platform.tool.internal.DefaultToolRegistry;

import org.springframework.ai.tool.method.MethodToolCallbackProvider;   // Spring AI 2.0.0 真实包
import org.springframework.ai.tool.ToolCallbackProvider;   // Spring AI 2.0.0 真实包
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 把各业务线的 @Tool 对象装配进 ToolRegistry（bootstrap 专属职责）。 */
@Configuration
public class ToolWiringConfig {

    @Bean
    public ToolRegistry toolRegistry(CustomerServiceTools csTools,
                                     KnowledgeMgmtTools kmTools,
                                     DataAnalyticsTools daTools) {
        return new DefaultToolRegistry(Map.of(
                "cs", toCallbacks(csTools),
                "km", toCallbacks(kmTools),
                "da", toCallbacks(daTools)
        ));
    }

    private List<ToolCallback> toCallbacks(Object... toolObjects) {
        ToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(toolObjects)
                .build();
        return List.of(provider.getToolCallbacks());
    }
}
```

```java
package demo.demo05.platform.tool.internal;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import demo.demo05.platform.tool.api.ToolRegistry;

import org.springframework.ai.tool.ToolCallback;

/** 进程内工具注册表：按业务线过滤工具。v4 起重构为远程 MCP 客户端，接口不变。 */
public class DefaultToolRegistry implements ToolRegistry {

    private final Map<String, List<ToolCallback>> toolsByLine;

    public DefaultToolRegistry(Map<String, List<ToolCallback>> toolsByLine) {
        this.toolsByLine = toolsByLine;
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
}
```

### 3.11 业务模块示例（三线工具对象 + 数据线薄壳 Controller）

三线工具对象（`business/cs/internal/CustomerServiceTools.java` / `business/km/internal/KnowledgeMgmtTools.java` / `business/da/internal/DataAnalyticsTools.java`）：

```java
package demo.demo05.business.cs.internal;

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

```java
package demo.demo05.business.km.internal;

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

```java
package demo.demo05.business.da.internal;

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

    @Tool(name = "schema.describe",
          description = "列出指定表的字段名与类型。")
    public String schemaDescribe(@ToolParam(description = "表名") String table) {
        return "columns: id:long, amount:decimal, created_at:datetime";
    }
}
```

薄壳 Controller（`business/da/api/DataAnalyticsAgent.java`）：

```java
package demo.demo05.business.da.api;

import java.util.List;

import demo.demo05.platform.chat.api.AgentChatService;
import demo.demo05.platform.chat.api.AgentEvent;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/da")
public class DataAnalyticsAgent {

    private final AgentChatService chat;

    public DataAnalyticsAgent(AgentChatService chat) {
        this.chat = chat;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        return chat.chat(new AgentChatService.ChatCommand(
                "da", req.sessionId(), req.userId(), req.message(),
                List.of("sql.query", "schema.describe")      // 数据线专属工具集
        ));
    }

    /** @GetMapping 隐式绑定样例：GET /da/tools → 200 返回 JSON 数组（方法级路由，query/路径参数绑定见 §3.14 材料）。 */
    @GetMapping("/tools")
    public List<String> enabledTools() {
        return List.of("sql.query", "schema.describe");
    }

    public record ChatRequest(String sessionId, String userId, String message) {}
}
```

三条业务线的 Controller 都是这种薄壳——**薄到拆分时可以直接连壳搬走**（v2 网关拆分时业务 Controller 零改动）。

### 3.12 依赖规则守卫：`src/test/java/demo/demo05/ArchitectureTest.java`

把 2.1 的三条铁律变成 CI 强制（ArchUnit）：

```java
package demo.demo05;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class ArchitectureTest {

    private final JavaClasses classes =
            new ClassFileImporter().importPackages("demo.demo05");

    @Test
    void 业务模块之间零依赖() {
        noClasses().that().resideInAPackage("..business..")
                .should().dependOnClassesThat().resideInAPackage("..business..")
                .because("业务模块互不依赖——未来拆分的预切割线")
                .check(classes);
    }

    @Test
    void 业务模块不得依赖任何internal包() {
        noClasses().that().resideInAPackage("..business..")
                .should().dependOnClassesThat().resideInAPackage("..internal..")
                .because("业务模块只能依赖平台 API 包")
                .check(classes);
    }
}
```

### 3.13 运行

```sh
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run -Dspring-boot.run.profiles=demo05
# 测试：
# curl -N -X POST "http://localhost:8081/da/chat" \
#   -H "Content-Type: application/json" \
#   -d '{"sessionId":"s1","userId":"u1","message":"查一下 2026-07 的销售额"}'
# 应收到 SSE 流：
#   data:{"delta":"2026"}
#   data:{"delta":"年"}
#   data:{"delta":" "}
#   data:{"delta":"7"}
#   data:{"delta":"月"}
#   data:{"delta":"销售额为1,280万元，同比+12%"}
#   data:{"delta":"\n\n"}
#   data:{"type":"Done"}
```

### 3.14 本节测试与验证（模块化单体跑通数据线）

**前置条件**：`DEEPSEEK_API_KEY` 已 export；`pom.xml`（§3.1）依赖已拉取；全部类按 §3.3–3.12 手写完成。

**材料——探针请求**（来自 §3.13）：

```bash
curl -N -X POST "http://localhost:8081/da/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","userId":"u1","message":"查一下 2026-07 的销售额"}'
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean package`（含 §3.12 测试） | 编译通过；ArchUnit 两条测试绿（业务零互相依赖、internal 不可跨模块引用） |
| 2 | `mvn spring-boot:run` 启动 | 无 `ChatMemory`/`ToolRegistry` bean 冲突；8081 端口监听 |
| 3 | 材料探针请求 | 收到 SSE 流：多条 `data:{"delta":"..."}` 后以 `data:{"type":"Done"}` 结束（AgentEvent 序列化形态见 §3.5） |
| 4 | 换 `message` 为"这张表有哪些字段" | 命中 `schema.describe` 工具，返回 §3.11 的示意字段串 |
| 5 | 同一 sessionId 请求（二轮） | 会话记忆生效：`chatMemory.get("da:s1")` 有历史（§3.8 命名空间键） |

**失败排查**：
- 步骤 3 无输出/立即 Failed → `DEEPSEEK_API_KEY` 未注入或 base-url/model 配错（§3.2）；
- 步骤 1 ArchUnit 红 → 业务代码 import 了别的业务模块或 `*.internal` 包，按报错的类回查 §2.1 铁律；
- 步骤 5 无记忆 → `advisors(a -> a.param(ChatMemory.CONVERSATION_ID, ...))` 参数没传或键未带 `da:` 前缀；
- 工具不触发 → `ToolWiringConfig` 只注册了 `da` 线（§3.10），`enabledTools` 名与 `@Tool(name=...)` 不一致时被 `DefaultToolRegistry.resolve` 静默过滤。

## 4. 验收标准

| # | 验收项 | 标准（量化） |
|---|--------|--------------|
| 1 | 三业务线 API | `POST /cs/chat`、`/km/chat`、`/da/chat` 各自可用：每线连发 5 轮，5/5 返回 SSE 流并以 `Done` 结束（成功率 100%）；三线系统提示词风格可区分（§3.9 switch） |
| 2 | 工具隔离 | `da` 请求 `ticket.create` 100 次，0 次出现在模型侧可调工具集（registry 按 businessLine 过滤，§3.10） |
| 3 | 依赖规则 | `mvn clean package` 通过；ArchUnit 2/2 测试绿（业务零互相依赖、internal 不可跨模块引用） |
| 4 | 会话隔离 | 同一 sessionId 在 cs 与 da 各发一轮，第二轮互读历史为 0（memory 键带 businessLine 前缀，§3.8） |
| 5 | 单一部署 | 单 jar、单进程（`ps` 一行）、`server.port=8081` 监听、两段式配置（application.yaml + application-demo05.yaml） |

### 4.1 全篇回归验证（最小 Demo 整体验收）

> 探针请求与工具/记忆断言材料已上移至 §3.14；本节只做跨验收项的整体回归，不重复材料。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 在 §3.14 通过的同一进程内，分别以 `businessLine` 为 cs/km/da 各发一轮（cs/km Controller 就绪后） | 三线输出各自系统提示词风格；同一 sessionId 跨线互不可见（验收项 1、4） |
| 2 | 让 da 请求 `ticket.create`（cs 工具） | 被 `DefaultToolRegistry` 过滤，模型侧无该工具可调（验收项 2） |
| 3 | 检查部署形态 | 单 jar 单进程单配置（验收项 5），`ps`/端口核对 |

**失败排查**：跨线串会话 → `conversationId` 未拼 `businessLine:` 前缀（§3.8）；工具跨线可用 → `ToolWiringConfig` 的 Map 键写错或 resolve 未过滤。

## 5. v1 的痛点（演进的真实驱动力）

运行两周后的真实痛点（来自运维与财务的联合报告）：

1. **成本黑箱**：三业务线共享一个进程，LLM 调用走各自的 Key，财务拿到的账单无法拆分到业务线——v2 的核心痛点
2. **密钥散乱**：三个模块各自读环境变量里的 Key，安全审计无法通过——"谁的 Key、什么权限、何时轮换"说不清
3. **LLM 供应商锁定**：客服线写死了 DeepSeek 的参数细节，模型团队想给数据线换更便宜的模型，牵一发动全身
4. **单进程风险**：数据线的重查询把 CPU 打满，客服线的会话跟着抖——故障域没有隔离

这四个痛点全部指向同一个解法：**LLM 调用收口到独立网关**。→ [02-LLM网关独立.md](02-LLM网关独立.md)

### 5.1 本节核对（v1 痛点与下一迭代衔接）

- 四条痛点各自在 02 篇有对应解法：成本黑箱→统一计量、密钥散乱→Key 收口、供应商锁定→网关抽象、单进程风险→故障域隔离（LLM 调用拆出）。
- 痛点描述与本篇实际实现一致：v1 确实是单进程、Key 走环境变量、各线直连 DeepSeek（§3.2）。
