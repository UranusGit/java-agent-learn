# 项目 02：多 Agent 协作平台 — 01-最小 Demo：单 Agent 骨架与 SSE 流式对话

> **定位**：把多 Agent 平台的第一块地基立起来——**一个包 `demo.demo02`、启动类 `ApplicationDemo02`、单应用、端口 8081、单 profile `demo02`**（与 [00-需求分析与架构设计 §3.2] 统一口径一致）。本篇结束时你会得到：Agent 抽象（record 契约）→ 注册中心（内存版）→ SSE 流式对话（含错误语义）→ 会话状态可查的最小闭环——这是后续多 Agent 编排的基座。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> **读者画像**：刚读完 [00-需求分析与架构设计](00-需求分析与架构设计.md)，准备动手写代码的开发者。
>
> 「遇到阻塞？→ [教程 00-基础与核心/00-Agent核心概念]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 02-SpringAI核心机制/06-SSE流式通信]；API 真实性以 [附录 05-SpringAI2-API基准] 为准——本篇关键签名（`.options(...)` 收 Builder）已对本地 2.0.0 jar javap 实证」

---

## 1. 为什么最小 Demo 先只做"一个 Agent 能流式说话"

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的单 Agent 骨架：Agent 抽象（record）+ 注册中心（内存版）+ SSE 流式对话 + 会话状态可查 |
| **影响了哪些模块** | 全新代码库（这是地基，无历史包袱） |
| **架构如何演进** | v0 空白 → v1 模块化单体的第一个切片：Controller → AgentRegistry（内存）→ AgentExecutor → DeepSeek 流式 |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是"多个 Agent 各自为战"的现状：先把"一个 Agent 的标准形态"立起来，03 篇才有第二个、第 N 个可注册 |

### 1.2 本篇的两条铁律（贯穿全项目）

> ① **传统分层 + 命名纪律**：`controller/`（对外 REST/SSE，挂 `@RestController` 的类一律叫 `XxxController`，只做参数接收与转发）+ `service/`（全部业务逻辑，**单实现直接写类，禁止 interface+impl**）+ `config/`（本模块自己的装配类）；REST 路由统一前缀 `/demo02/**`。
>
> ② **学习态内存先行**：注册中心、会话状态全部 `ConcurrentHashMap`（Redis / PostgreSQL 是生产态蓝图，放各篇「生产态升级」说明，本篇**一个依赖都不引入**）。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo02
> ├── ApplicationDemo02.java          # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
> ├── controller/
> │   └── AgentController.java        # 步骤 3：/demo02/agents 列表；步骤 4 增量：SSE 对话；步骤 5 增量：会话查询
> ├── service/
> │   ├── agent/
> │   │   ├── AgentRegistry.java      # 步骤 3：Agent 注册中心（内存版，单实现直接写类）；步骤 4 增量：findById
> │   │   └── AgentExecutor.java      # 步骤 4：执行器，构建 ChatClient 流式调用 DeepSeek
> │   └── store/
> │       └── SessionStateStore.java  # 步骤 5：会话状态仓储（内存版）
> ├── model/
> │   ├── AgentDefinition.java        # 步骤 2：Agent 不可变契约（record）
> │   └── ModelConfig.java            # 步骤 2：模型参数（record，可为 null 走全局默认）
> ├── config/
> │   ├── AgentProperties.java        # 步骤 2：绑定 agent.definitions 配置
> │   └── AgentAutoRegistration.java  # 步骤 3：启动时把 yml 定义的 Agent 注册进注册中心
> └── exception/
>     └── AgentNotFoundException.java # 步骤 4：Agent 不存在的领域异常
> ```
>
> 两个资源目录：`src/main/resources/application.yaml`（步骤 1，只管引导）与 `src/main/resources/application-demo02.yaml`（步骤 1 建基础段、步骤 2 增量加 agent 段）。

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
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
</dependency>
```

以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0（没有就补上）。

| 依赖 | 作用 | 为什么需要 |
|------|------|-----------|
| webflux | 响应式 Web + SSE | 多 Agent 并行与流式输出的基石（本篇只用 SSE，并行在 03 篇） |
| spring-ai-starter-model-openai | ChatClient 自动配置 | 通过 `base-url` 指向 DeepSeek（OpenAI 兼容协议，全体系统一坐标） |
| actuator | health / env 端点 | 本篇验证三出口（curl + 日志 + actuator）的落点 |
| lombok | 简化样板 | 仓库基线；本篇代码显式构造器，不强制使用 |

> **本篇明确不引入**：`spring-boot-starter-data-redis-reactive`（注册中心/会话状态学习态用内存，见 [00-需求分析与架构设计 §3.2] 学习态口径；旧版文档曾要求引入，**整改后已删除**）；`spring-boot-starter-test`（验证只用 curl / 日志 / actuator 三出口，不写单元测试）。也不需要手写任何 JSON：控制器直接返回 record，WebFlux 自动序列化。

---

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo02.yaml`——**profile 名必须与配置文件名逐字一致**（`demo02` ↔ `application-demo02.yaml`），否则整份配置不生效。启动类放包根 `demo.demo02`，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

`src/main/resources/application.yaml`（全局骨架，只管引导）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo02
```

`src/main/resources/application-demo02.yaml`（业务配置，新建；步骤 2 会整文件替换追加 agent 段）：

```yaml
spring:
  application:
    name: demo02
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂

server:
  port: 8081

management:
  endpoints:
    web:
      exposure:
        include: health               # 步骤 1 只需要 health；步骤 2 再加 env
```

`demo/demo02/ApplicationDemo02.java`：

```java
package demo.demo02;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo02 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo02.class, args);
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
Started ApplicationDemo02 in 2.3 seconds
Netty started on port 8081
```

另开终端：

```bash
curl http://localhost:8081/actuator/health
# 预期输出：
# {"status":"UP"}
```

#### 失败排查

端口还是 8080 → profile 没生效，检查 `active: demo02` 与文件名 `application-demo02.yaml` 是否逐字一致；启动即报 api-key 占位符解析失败 → `DEEPSEEK_API_KEY` 未 export。

---

### 步骤 2：Agent 抽象与配置绑定（yml → record）

**为什么**：注册中心（下一步建）登记的对象必须先有类型化定义。三问——① **`AgentDefinition` 是干什么的**：Agent 的不可变契约（名片），注册中心、执行器、后续的路由器全靠它认人；② **为什么此刻需要**：yml 里定义的 Agent 需要一个类型化落点，否则就是散装字符串；③ **为什么这么写**：record 不可变——注册后改不了，"修改"等于注销再注册，杜绝运行中被篡改。`ModelConfig` 为 null 表示该 Agent 不覆盖参数、走全局默认。`AgentProperties` 负责把 yml 的 `agent.definitions` 列表绑定成对象（kebab-case 键自动映射 record 驼峰组件）。工具引用字段（`toolBeanNames`）本篇**不加**——02 篇引入工具时再增量演化（用到才出现）。

`demo/demo02/model/AgentDefinition.java`：

```java
package demo.demo02.model;

import java.util.Set;

/**
 * Agent 不可变契约。record 保证注册后不可修改——修改等于注销再注册。
 */
public record AgentDefinition(
        String agentId,              // 唯一标识，如 "general-assistant"
        String name,                 // 显示名称，如 "通用助手"
        String description,          // 能力描述（列表端点展示；04 篇路由用于语义匹配）
        String systemPrompt,         // 系统提示词
        Set<String> capabilities,    // 能力标签：["general", "qa", "writing"]
        ModelConfig modelConfig      // 模型参数覆盖（可为 null，走全局默认）
) {}
```

`demo/demo02/model/ModelConfig.java`：

```java
package demo.demo02.model;

public record ModelConfig(
        String model,                // 模型名，如 deepseek-chat
        Double temperature,          // 温度
        Integer maxTokens            // 最大 Token
) {}
```

`demo/demo02/config/AgentProperties.java`：

```java
package demo.demo02.config;

import demo.demo02.model.AgentDefinition;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "agent")
public record AgentProperties(
        List<AgentDefinition> definitions
) {}
```

在 `demo/demo02/ApplicationDemo02.java` **整类替换为**（本步新增 `@ConfigurationPropertiesScan`：让 `AgentProperties` 这类 `@ConfigurationProperties` record 进入容器并被绑定——没有它，yml 写了也白写）：

```java
package demo.demo02;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class ApplicationDemo02 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo02.class, args);
    }
}
```

在 `src/main/resources/application-demo02.yaml` **整文件替换为**（本步新增 `agent.definitions` 段与 actuator env 端点。`show-values: always` 是因为 Boot 4.1 默认 `never`——env 端点只显键不显值，学习态打开它才能用 curl 验证绑定；生产态应改 `when-authorized` 防配置泄露）：

```yaml
spring:
  application:
    name: demo02
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂

server:
  port: 8081

management:
  endpoints:
    web:
      exposure:
        include: health,env
  endpoint:
    env:
      show-values: always             # 学习态：env 端点显示值（默认 never 只显键）；生产态改 when-authorized

agent:
  definitions:
    - agent-id: general-assistant
      name: 通用助手
      description: 能处理日常问答、信息整理、文案撰写的通用 Agent
      system-prompt: |
        你是一个通用任务助手。你的职责是理解用户需求并给出高质量回答。
        回答要准确、简洁、有条理。如果信息不足，主动追问。
      capabilities:
        - general
        - qa
        - writing
      model-config:
        model: deepseek-chat
        temperature: 0.7
        max-tokens: 2048
```

注意 `temperature: 0.7`——通用问答需要一定创造力但不能发散；后续不同 Agent 可以不同：创意写作 0.9、数据分析 0.2（03 篇引入第二个 Agent 时体现）。

**✅ 立即验证**（重启应用让新配置生效）：

```bash
curl -s http://localhost:8081/actuator/env | grep -o general-assistant | head -1
# 预期输出：
# general-assistant
```

（yml 里的 `agent.definitions[0].agent-id` 绑定成功才会出现在 env 端点里；顺带可核对 `api-key` 在 env 中显示为 `******`——敏感值自动打码。）

绑定真实发生的反向证据（改完记得改回来）：把 `model-config.max-tokens: 2048` 改成 `abc` 重启——

```bash
mvn spring-boot:run 2>&1 | grep -i "max-tokens" | head -2
# 预期输出：启动失败，日志出现绑定异常并定位到 agent.definitions[0].model-config.max-tokens
#（进程退出、应用未起来——证明绑定真实发生，而非静默忽略）
```

#### 失败排查

env 输出无 general-assistant → `@ConfigurationPropertiesScan` 漏加或 yml 键拼错；启动失败但信息不指向 max-tokens → yml 缩进错位（yml 对缩进敏感）。验证完把 `max-tokens` 改回 `2048`。

---

### 步骤 3：注册中心（内存版）与启动自动注册

**为什么**：注册中心是多 Agent 平台的心脏——03 篇的多 Agent 编排、04 篇的路由匹配，都从"按 ID 找 Agent / 列出全部 Agent"开始。三问——① **干什么**：Agent 的登记与查询；② **为什么此刻**：步骤 2 绑定出的 `AgentProperties` 还没有任何业务代码消费它（框架绑定不算业务消费），本步的自动注册让它落地为运行时数据；③ **为什么这么写**：**单实现直接写类**——学习态只有内存一种实现，为"规范"立 interface+impl 是空转；生产态换 Redis 是「生产态升级」的事，届时若出现真实多实现再立接口不迟。注册中心是纯内存 Map 操作、天然非阻塞，方法直接返回普通类型，`Mono/Flux` 只在 controller 边界出现。`AgentController` 的列表端点给注册中心一个**接口可观察出口**（内部状态先给查询端点，再用 curl 验证）。

`demo/demo02/service/agent/AgentRegistry.java`（单实现直接写类，不建接口）：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 注册中心（学习态内存版）：ConcurrentHashMap 承载，启动时自动注册 + 运行时查询。
 * 生产态：Redis Hash（agentId → AgentDefinition 序列化），见后续篇「生产态升级」。
 */
@Service
public class AgentRegistry {

    private final Map<String, AgentDefinition> agents = new ConcurrentHashMap<>();

    /** 注册（同 ID 覆盖——重启后自动注册天然幂等）。 */
    public void register(AgentDefinition agent) {
        agents.put(agent.agentId(), agent);
    }

    /** 列出全部已注册 Agent。 */
    public List<AgentDefinition> findAll() {
        return List.copyOf(agents.values());
    }
}
```

`demo/demo02/config/AgentAutoRegistration.java`（消费 `AgentProperties`：启动时把 yml 定义的 Agent 灌进注册中心）：

```java
package demo.demo02.config;

import demo.demo02.service.agent.AgentRegistry;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AgentAutoRegistration {

    @Bean
    ApplicationRunner registerAgents(AgentRegistry registry, AgentProperties properties) {
        // 启动时把 application-demo02.yaml 的 agent.definitions 注册进注册中心
        return args -> properties.definitions().forEach(registry::register);
    }
}
```

`demo/demo02/controller/AgentController.java`（薄壳：只做参数接收与转发；`Mono/Flux` 在这层出现）：

```java
package demo.demo02.controller;

import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.AgentRegistry;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo02/agents")
public class AgentController {

    private final AgentRegistry registry;

    public AgentController(AgentRegistry registry) {
        this.registry = registry;
    }

    /** 列出全部已注册 Agent（注册中心的接口可观察出口）。 */
    @GetMapping
    public Flux<AgentDefinition> list() {
        return Flux.fromIterable(registry.findAll());
    }
}
```

**✅ 立即验证**：

```bash
curl -s http://localhost:8081/demo02/agents
# 预期输出（一行；kebab-case 的 yml 键绑定到 record 驼峰组件后序列化）：
# [{"agentId":"general-assistant","name":"通用助手","description":"能处理日常问答、信息整理、文案撰写的通用 Agent","systemPrompt":"你是一个通用任务助手。你的职责是理解用户需求并给出高质量回答。\n回答要准确、简洁、有条理。如果信息不足，主动追问。\n","capabilities":["general","qa","writing"],"modelConfig":{"model":"deepseek-chat","temperature":0.7,"maxTokens":2048}}]
```

再重启一次应用、重跑这条 curl——输出仍是一个 Agent（`ConcurrentHashMap.put` 同 ID 覆盖，自动注册天然幂等）。

#### 失败排查

空数组 `[]` → `AgentAutoRegistration` 没生效（`@Configuration` 是否漏标、启动类是否在包根 `demo.demo02`）；404 → Controller 没被扫到。

---

### 步骤 4：Agent 执行器与 SSE 流式对话（含错误语义）

**为什么**：注册中心回答"Agent 是谁"，执行器回答"Agent 怎么干活"。三问——① **干什么**：把 `AgentDefinition`（提示词 + 模型参数）实例化为一次真实的 LLM 流式调用；② **为什么此刻**：对话闭环的最后一块拼图——没有它，注册中心只是花名册；③ **为什么这么写**：**每次调用都从注入的 `ChatClient.Builder` 重新 `build()`**——每个 Agent 的 systemPrompt 与参数不同，且注入的 Builder 是单例，直接在它上面 `defaultSystem(...)` 会污染共享状态（并发请求互相覆盖提示词），每次 build 出独立实例最稳。模型参数用 `OpenAiChatOptions`：`.options(...)` 在 2.0.0 收的是 **Builder**（javap 实证：`options(B extends ChatOptions.Builder)`），不要先 `build()` 成实例再传。错误语义：Agent 不存在时 `switchIfEmpty` 抛领域异常，`onErrorResume` 把异常转成 SSE `error` 事件——**done 在成功与失败两条路径都显式补上**（错误路径若只靠主链的 `concatWith`：错误发生后 concatWith 不会执行，流会以 error 收尾而没有 done）。

```mermaid
graph LR
    subgraph 同步调用["call()（同步）"]
        C1["发送请求"] --> C2["等待 LLM 生成完毕<br/>3-10 秒"] --> C3["一次性返回完整回复"]
    end

    subgraph 流式调用["stream()（流式）"]
        S1["发送请求"] --> S2["逐 token 返回<br/>首字 &lt; 1s"] --> S3["前端打字机效果"]
    end

    style 同步调用 fill:#ffcdd2
    style 流式调用 fill:#c8e6c9
```

对 Agent 平台，流式不只是体验——03 篇的编排引擎要基于流式输出做早期决策（检测到错误信号提前中止）。「遇到阻塞？→ [教程 00-基础与核心/02-ChatClient与对话模型 §2]」

`demo/demo02/service/agent/AgentExecutor.java`：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** Agent 执行器：把 AgentDefinition 实例化为一次流式 LLM 调用。 */
@Service
public class AgentExecutor {

    private final ChatClient.Builder chatClientBuilder;

    public AgentExecutor(ChatClient.Builder chatClientBuilder) {
        this.chatClientBuilder = chatClientBuilder;
    }

    /** 执行 Agent：每次调用独立 build ChatClient（各 Agent 提示词/参数不同，且不能污染共享 Builder）。 */
    public Flux<String> execute(AgentDefinition agent, String userMessage) {
        var spec = chatClientBuilder.build()
                .prompt()
                .system(agent.systemPrompt());
        if (agent.modelConfig() != null) {
            // 2.0.0 签名：options(...) 收 Builder（javap 实证），不要先 build() 成实例再传
            spec = spec.options(OpenAiChatOptions.builder()
                    .model(agent.modelConfig().model())
                    .temperature(agent.modelConfig().temperature())
                    .maxTokens(agent.modelConfig().maxTokens()));
        }
        return spec.user(userMessage)
                .stream()
                .content();          // Flux<String>，逐 token 返回
    }
}
```

`demo/demo02/exception/AgentNotFoundException.java`：

```java
package demo.demo02.exception;

/** Agent 不存在的领域异常（本篇首个对外错误语义）。 */
public class AgentNotFoundException extends RuntimeException {

    public AgentNotFoundException(String agentId) {
        super("Agent not found: " + agentId);
    }
}
```

在 `demo/demo02/service/agent/AgentRegistry.java` **整类替换为**（本步新增 `findById`——本步的对话端点按 ID 找 Agent 用；其余与步骤 3 一致）：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 注册中心（学习态内存版）：ConcurrentHashMap 承载，启动时自动注册 + 运行时查询。
 * 生产态：Redis Hash（agentId → AgentDefinition 序列化），见后续篇「生产态升级」。
 */
@Service
public class AgentRegistry {

    private final Map<String, AgentDefinition> agents = new ConcurrentHashMap<>();

    /** 注册（同 ID 覆盖——重启后自动注册天然幂等）。 */
    public void register(AgentDefinition agent) {
        agents.put(agent.agentId(), agent);
    }

    /** 按 ID 查找；不存在返回 empty（由调用方决定错误呈现）。 */
    public Optional<AgentDefinition> findById(String agentId) {
        return Optional.ofNullable(agents.get(agentId));
    }

    /** 列出全部已注册 Agent。 */
    public List<AgentDefinition> findAll() {
        return List.copyOf(agents.values());
    }
}
```

在 `demo/demo02/controller/AgentController.java` **整类替换为**（本步新增 SSE 对话端点 + 错误语义；list 端点不变）：

```java
package demo.demo02.controller;

import demo.demo02.exception.AgentNotFoundException;
import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.agent.AgentRegistry;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo02/agents")
public class AgentController {

    private final AgentRegistry registry;
    private final AgentExecutor executor;

    public AgentController(AgentRegistry registry, AgentExecutor executor) {
        this.registry = registry;
        this.executor = executor;
    }

    /** 列出全部已注册 Agent（注册中心的接口可观察出口）。 */
    @GetMapping
    public Flux<AgentDefinition> list() {
        return Flux.fromIterable(registry.findAll());
    }

    /** SSE 流式对话：token 增量 → done 收尾；失败转 error 事件（两条路径都显式补 done）。 */
    @GetMapping(value = "/{agentId}/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@PathVariable String agentId,
                                                    @RequestParam String message) {
        return Mono.justOrEmpty(registry.findById(agentId))
                .switchIfEmpty(Mono.error(new AgentNotFoundException(agentId)))
                .flatMapMany(agent -> executor.execute(agent, message))
                .map(token -> ServerSentEvent.<String>builder().event("token").data(token).build())
                .concatWith(Mono.just(ServerSentEvent.<String>builder()
                        .event("done").data("[DONE]").build()))
                .onErrorResume(ex -> Flux.just(
                        ServerSentEvent.<String>builder().event("error").data(ex.getMessage()).build(),
                        ServerSentEvent.<String>builder().event("done").data("[DONE]").build()));
    }
}
```

设计要点：

1. **Agent 不存在 = 非空流**——`switchIfEmpty` 抛 `AgentNotFoundException`，经 `onErrorResume` 变成一条 `error` 事件推给前端，而不是空流挂死连接
2. **done 恒在末尾**——成功路径靠 `concatWith`，失败路径在 `onErrorResume` 的兜底 Flux 里显式再补一次
3. **`Mono/Flux` 只在 controller 边界出现**——registry/executor 都是普通类型，纯内存操作天然非阻塞

**✅ 立即验证**（SSE 流式对话，token 内容因模型而异）：

```bash
curl -N "http://localhost:8081/demo02/agents/general-assistant/chat/stream?message=你好，介绍一下你自己"
```

预期输出：

```
event:token
data:你好

event:token
data:！我是

event:token
data:通用任务助手

event:token
data:，很高兴为你服务。

event:done
data:[DONE]
```

错误语义探针（换一个不存在的 agentId）：

```bash
curl -N "http://localhost:8081/demo02/agents/no-such-agent/chat/stream?message=hi"
# 预期输出（非空流：error 事件 + done 收尾）：
# event:error
# data:Agent not found: no-such-agent
#
# event:done
# data:[DONE]
```

TTFT 计时（[00-需求分析与架构设计 §1.2] 六项量化指标在本篇落地第一项）：

```bash
curl -s -o /dev/null -w '首字耗时 %{time_starttransfer}s\n' -N \
  "http://localhost:8081/demo02/agents/general-assistant/chat/stream?message=你好"
# 预期输出：首字耗时 1.2s（< 2 秒即达标）
```

#### 失败排查

连接空挂无事件 → `switchIfEmpty(Mono.error(...))` 缺失；error 后没有 done → `onErrorResume` 兜底 Flux 里漏补 done；回答风格与提示词不符 → `.options(...)` 误传了 `build()` 后的实例（2.0.0 收 Builder）；整段一次性返回 → 误用了 `call()`。

「遇到阻塞？→ [教程 02-SpringAI核心机制/06-SSE流式通信]」

一次对话的完整事件流转：

```mermaid
sequenceDiagram
    participant U as 用户/curl
    participant C as AgentController
    participant R as AgentRegistry
    participant E as AgentExecutor
    participant L as DeepSeek LLM

    U->>C: GET /demo02/agents/general-assistant/chat/stream?message=你好
    C->>R: findById("general-assistant")
    R-->>C: Optional[AgentDefinition]
    C->>E: execute(agent, "你好")
    E->>L: stream() 流式请求

    loop 逐 token 返回
        L-->>E: token chunk
        E-->>C: Flux<String>
        C-->>U: SSE event: token
    end

    E-->>C: Flux 完成
    C-->>U: SSE event: done [DONE]
```

---

### 步骤 5：会话状态（同一 sessionId 连发两轮，接口可查）

**为什么**：平台要"看得见"每个会话发生了什么——03 篇编排任务要挂会话、08 篇评估要按会话回放，前提都是会话可追溯。三问——① **干什么**：记录每个会话的基本轨迹（创建时间、面向哪个 Agent、消息计数）；② **为什么此刻**：对话端点（上一步）已稳定，最小痕迹能力此刻可挂；③ **为什么这么写**：最小可用形态 = **计数元数据，不是多轮记忆**——历史消息进入上下文（真正的记忆）是 02 篇的事，本篇只把"会话"从无状态变有状态。`ConcurrentHashMap.merge` 一行完成"首条创建、后续原子累加"，无锁无竞态。同时给会话状态一个查询端点（接口可观察出口）。「遇到阻塞？→ [教程 02-SpringAI核心机制/02-Agent状态管理]」

`demo/demo02/service/store/SessionStateStore.java`（学习态内存版）：

```java
package demo.demo02.service.store;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 会话状态仓储（学习态内存版）：每个会话的基本轨迹。生产态：Redis Hash + TTL。 */
@Service
public class SessionStateStore {

    /** 会话状态快照：创建时间 + 消息计数（后续篇按需加字段，不提前）。 */
    public record SessionState(String sessionId, String agentId, Instant createdAt, long messageCount) {}

    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>();

    /** 记一笔：首条消息创建会话，后续消息原子累加计数（merge 保证无锁竞态安全）。 */
    public SessionState recordMessage(String sessionId, String agentId) {
        return sessions.merge(sessionId,
                new SessionState(sessionId, agentId, Instant.now(), 1),
                (oldState, fresh) -> new SessionState(oldState.sessionId(), oldState.agentId(),
                        oldState.createdAt(), oldState.messageCount() + 1));
    }

    /** 按会话 ID 查询；不存在返回 empty。 */
    public Optional<SessionState> find(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }
}
```

在 `demo/demo02/controller/AgentController.java` **整类替换为**（本步新增：`sessionId` 参数 + 会话记录 + 会话查询端点；chatStream 主体与步骤 4 一致）：

```java
package demo.demo02.controller;

import demo.demo02.exception.AgentNotFoundException;
import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.agent.AgentRegistry;
import demo.demo02.service.store.SessionStateStore;
import demo.demo02.service.store.SessionStateStore.SessionState;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo02/agents")
public class AgentController {

    private final AgentRegistry registry;
    private final AgentExecutor executor;
    private final SessionStateStore sessionStore;

    public AgentController(AgentRegistry registry, AgentExecutor executor,
                           SessionStateStore sessionStore) {
        this.registry = registry;
        this.executor = executor;
        this.sessionStore = sessionStore;
    }

    /** 列出全部已注册 Agent（注册中心的接口可观察出口）。 */
    @GetMapping
    public Flux<AgentDefinition> list() {
        return Flux.fromIterable(registry.findAll());
    }

    /** SSE 流式对话：token 增量 → done 收尾；失败转 error 事件（两条路径都显式补 done）。 */
    @GetMapping(value = "/{agentId}/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@PathVariable String agentId,
                                                    @RequestParam String message,
                                                    @RequestParam String sessionId) {
        sessionStore.recordMessage(sessionId, agentId);   // 本步新增：内存 Map 操作，非阻塞，可直接在 EventLoop 执行
        return Mono.justOrEmpty(registry.findById(agentId))
                .switchIfEmpty(Mono.error(new AgentNotFoundException(agentId)))
                .flatMapMany(agent -> executor.execute(agent, message))
                .map(token -> ServerSentEvent.<String>builder().event("token").data(token).build())
                .concatWith(Mono.just(ServerSentEvent.<String>builder()
                        .event("done").data("[DONE]").build()))
                .onErrorResume(ex -> Flux.just(
                        ServerSentEvent.<String>builder().event("error").data(ex.getMessage()).build(),
                        ServerSentEvent.<String>builder().event("done").data("[DONE]").build()));
    }

    /** 查询会话状态（会话可追溯的接口出口）。 */
    @GetMapping("/sessions/{sessionId}")
    public Mono<SessionState> session(@PathVariable String sessionId) {
        return Mono.justOrEmpty(sessionStore.find(sessionId));
    }
}
```

**✅ 立即验证**（同一 sessionId 连发两轮，再查会话）：

```bash
curl -s -N "http://localhost:8081/demo02/agents/general-assistant/chat/stream?message=第一轮&sessionId=s1" > /dev/null
curl -s -N "http://localhost:8081/demo02/agents/general-assistant/chat/stream?message=第二轮&sessionId=s1" > /dev/null
curl -s http://localhost:8081/demo02/agents/sessions/s1
# 预期输出（同一 sessionId 两轮 → messageCount 累加到 2）：
# {"sessionId":"s1","agentId":"general-assistant","createdAt":"2026-09-06T08:30:21.482Z","messageCount":2}

curl -s -N "http://localhost:8081/demo02/agents/general-assistant/chat/stream?message=换个会话&sessionId=s2" > /dev/null
curl -s http://localhost:8081/demo02/agents/sessions/s2
# 预期输出（会话彼此独立，s2 只记到自己的 1 条）：
# {"sessionId":"s2","agentId":"general-assistant","createdAt":"2026-09-06T08:30:40.117Z","messageCount":1}
```

> **生产态升级**：注册中心换 Redis Hash（agentId → 序列化定义）、会话状态换 Redis Hash + TTL——需在 pom.xml 添加 `spring-boot-starter-data-redis-reactive`（学习态不引入；完整讲解放后续篇「生产态升级」小节，见 [00-需求分析与架构设计 §3.2]）。

#### 失败排查

`messageCount` 停在 1 → 两轮 curl 的 sessionId 没有同名（每轮会各建一个新会话）；sessions 404 → 类级 `@RequestMapping("/demo02/agents")` 前缀拼错。

---

### 步骤 6：冷启动冒烟收口

**为什么**：收口动作是把全链路一次跑通并证明**可复现**——内存实现的一切状态（注册中心、会话）都随进程生死，重启即重建、行为一致，这是学习态"可重复实验"的底线。重启应用后按序执行（任何一步断 = 回查对应步骤）：

```bash
# 1) 健康（步骤 1）
curl http://localhost:8081/actuator/health
# 预期输出：{"status":"UP"}

# 2) 注册（步骤 2/3：yml → 绑定 → 自动注册）
curl -s http://localhost:8081/demo02/agents | grep -o general-assistant | head -1
# 预期输出：general-assistant

# 3) 流式对话 + done 收尾（步骤 4）
curl -s -N "http://localhost:8081/demo02/agents/general-assistant/chat/stream?message=ping&sessionId=smoke" | grep -c "event:done"
# 预期输出：1

# 4) 错误语义：不存在的 Agent 也是非空流（步骤 4）
curl -s -N "http://localhost:8081/demo02/agents/no-such-agent/chat/stream?message=hi&sessionId=smoke" | grep -c "Agent not found"
# 预期输出：1

# 5) 会话可查（步骤 5：smoke 会话记了 2 笔——第 3 步成功 + 第 4 步失败各一笔）
curl -s http://localhost:8081/demo02/agents/sessions/smoke | grep -o '"messageCount":2'
# 预期输出："messageCount":2
```

**人工核对清单**（静态纪律，验收前过一遍，违反任意一条即回改）：

- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有端点带 `/demo02` 前缀
- [ ] 本篇没有任何 interface+impl 对（`AgentRegistry` 直接是类）；`Mono/Flux` 只出现在 controller
- [ ] `pom.xml` 无 `data-redis-reactive`、无 `spring-boot-starter-test`；代码无手写 JSON 字符串（全部 record 序列化）
- [ ] 每个类都在被使用的步骤才出现（对照 [00-需求分析与架构设计 §11.1] 账本：本篇对应前四行）
- [ ] 验证只有 curl / 日志 / actuator 三种形态，无 JUnit / `mvn test`

**✅ 立即验证**：上面的冒烟序列即本步验证（五连全 PASS = v1 收口）。

#### 失败排查

第 2 步空 → 自动注册失效（回查步骤 3 的 `AgentAutoRegistration`）；第 5 步 messageCount 不是 2 → 冒烟第 3/4 步的 sessionId 没统一用 smoke。

---

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 | 落点 |
|---|--------|------|------|
| 1 | Agent 抽象 | `AgentDefinition` record 定义 ID/名称/描述/提示词/能力/模型参数，yml 配置驱动 | 步骤 2 |
| 2 | 注册中心 | 启动自动注册，`/demo02/agents` 可列出，重启幂等 | 步骤 3 |
| 3 | 流式对话 | `GET /demo02/agents/{id}/chat/stream` 返回 token 级 SSE，末尾 `done` | 步骤 4 |
| 4 | 错误语义 | Agent 不存在时返回非空流（`error` 事件含 `Agent not found`，`done` 恒在末尾） | 步骤 4 |
| 5 | 首字延迟 | TTFT < 2 秒（[00 §1.2] 六项量化指标第一项落地） | 步骤 4 |
| 6 | 会话状态 | 同一 sessionId 两轮 → 查询端点 `messageCount:2`；不同会话彼此独立 | 步骤 5 |

## 5. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

| 局限 | 说明 | 哪个迭代解决 |
|------|------|-------------|
| Agent 没有工具 | 只能对话，不能执行操作（`AgentDefinition` 还没有工具引用字段） | 02：工具链（届时给 record 加字段） |
| 没有多轮记忆 | 会话只有计数元数据，历史消息不进上下文，连问两轮就失忆 | 02：状态管理 |
| 只有一个 Agent | yml 只定义了 1 个，"多 Agent"仍是空名册 | 03：多 Agent 编排（注册中心直接扩容） |
| 没有编排能力 | 无法把复杂任务拆解成 DAG | 03：DAG 引擎 |
| 没有路由 | 调用哪个 Agent 全靠 URL 指定 | 04：智能路由 |
| JSON 错误契约未建 | SSE 错误走事件已够用；`@RestControllerAdvice` 等首个 JSON 查询端点（03 篇 tasks）出现时再建 | 03 |

→ 前两条指向同一个方向：**让 Agent 从"会说"升级为"能做事、记得住"**。[02-单Agent工具链](02-单Agent工具链.md)

## 6. ADR 演进决策

### ADR 002-03：Agent 抽象用 record（不可变契约），注册中心单实现直接写类（学习态内存版）
- **决策**：`AgentDefinition`/`ModelConfig` 用 record（注册后不可修改）；`AgentRegistry` 不建 interface+impl，直接写 `@Service` 类，内部 `ConcurrentHashMap`；`Mono/Flux` 只在 controller 边界出现
- **取舍理由**：单实现时立接口是空转抽象（整改口径：单实现直接写类）；record 不可变杜绝注册后被篡改。生产态换 Redis 在「生产态升级」小节处理——届时若出现真实多实现再立接口不迟，且普通类型 → `Mono/Flux` 的包装层薄、改造面小

### ADR 002-04：LLM 统一走 OpenAI 协议 + DeepSeek base-url
- **决策**：不用 `spring-ai-starter-model-deepseek`，用 `spring-ai-starter-model-openai` + `base-url: https://api.deepseek.com`，模型参数用 `OpenAiChatOptions`（`.options(...)` 在 2.0.0 收 Builder，javap 实证）
- **取舍理由**：DeepSeek 兼容 OpenAI 协议，一套坐标适配多个兼容模型（换模型只改 base-url + model 名），也是全体系统一坐标（见 [附录 05-SpringAI2-API基准]）

## 7. 总结

本篇完成了多 Agent 协作平台的最小骨架（统一形态：`demo.demo02` 单包、单应用、端口 8081、单 profile `demo02`）：

1. **Agent 抽象层**——`AgentDefinition`/`ModelConfig` record 定义 Agent 的统一契约（ID、提示词、能力、模型配置），yml 配置驱动，为多 Agent 扩展铺路
2. **Agent 注册中心**——单实现内存类，注册、按 ID 查找、列出全部已具备；`/demo02/agents` 接口可观察；03 篇的第二个 Agent 零改动接入
3. **Agent 执行器**——每次调用独立构建 ChatClient（不污染共享 Builder），`OpenAiChatOptions` 按 Agent 覆盖模型参数，`stream().content()` 逐 token 返回
4. **SSE 流式接口 + 错误语义**——token/done/error 三事件；Agent 不存在返回非空流，done 恒在末尾
5. **会话状态**——最小计数元数据 + 查询端点，会话从无状态变可追溯（多轮记忆留给 02 篇）

下一篇 [02-单Agent工具链](02-单Agent工具链.md) 为 Agent 加入工具注册与调用、以及真正的多轮对话状态，让它从"只会说"升级为"能做事、记得住"。
