# 02-单Agent工具链

> **定位**：为通用 Agent 加入工具注册与调用机制，同时把会话状态接进对话链路——让 Agent 从"只会说"升级为"能做事"，并能在多轮对话中保持上下文。涵盖 `@Tool` 注解定义、工具注册与清单端点、会话状态管理、历史注入与窗口裁剪、工具可观测（正确落点是 `ToolCallingManager` 装饰器，非 AOP）。**本篇组织 = 步骤流**：6 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出 + 失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**。

> **读者画像**：已跑通 [01-最小Demo搭建](01-最小Demo搭建.md)，准备让 Agent 具备业务操作能力的开发者。

> **前置阅读**：[01-最小Demo搭建](01-最小Demo搭建.md)。

> **关联教程**：[教程 00-Agent基础与核心/03-工具调用](../../教程/00-Agent基础与核心/03-工具调用.md)、[教程 05-SpringAI核心机制/04-Agent状态管理](../../教程/05-SpringAI核心机制/04-Agent状态管理.md)。

> **API 真实性**：`@Tool`/`@ToolParam`（无 `value()` 属性）；工具拦截用 `ToolCallingManager` 装饰器（教程 23-SpringAI2-API基准/02-Tool与Observation真实API §1.3，AOP 拦 `@Tool` 反射调用无效）；装饰器 delegate 经 `@Qualifier("toolCallingManager")` 注入自动配置的默认 Bean（`ToolCallingManager.builder().build()` 能起来——Builder 三成员自带 NOOP 观测注册表/空解析器默认值——但会丢自动装配的 `ObservationRegistry`（观测归零）与收集 `ToolCallback` Bean 的 resolver，所以不用自建）。API 真实性以 [教程 23-SpringAI2-API基准] 为准。


## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | Agent 能调工具（查时间/查天气/搜知识库）；多轮对话记住上下文 |
| **影响了哪些模块** | 新增 `GeneralAgentTools`、`ToolRegistry`、`ToolController`、`SessionMessage`、`AgentSession`、`LoggingToolCallingManager`、`ToolCallingConfig`、`ToolAuditObservationHandler`、`ToolAuditObservationConfig`；升级 `AgentExecutor`（挂工具→注历史→裁窗口）、`AgentController`（GET 裸对话 → POST 会话三步链路）、`SessionStateStore`（最小存取 → 消息会话）、`application-demo02.yaml`（`tool-bean-names` 绑定） |
| **架构如何演进** | 从「无状态单轮对话」演进为「工具注入 + 会话三步链路」：Controller（追加 user → 执行 → 持久化 assistant）→ Executor（注入历史 + 工具）→ ChatClient 流式 |
| **上一版痛点是什么** | ① Agent 无工具，只能靠 LLM 内置知识 ② 无状态，多轮对话断片（与 01 篇 §10 局限表前两条一一对应） |

### 1.1 本节核对（四问）

一句话核对：四问"上一版痛点"两条与 01 篇 §10 局限表前两条一一对应，无虚构痛点。

## 2. 目标与量化验收

| # | 目标 | 验收 |
|---|------|------|
| 1 | 工具触发 | 问"北京天气"时模型正确调用 `queryWeather` 并返回数据（→ 步骤 2） |
| 2 | 多轮上下文 | 第二轮问"那上海呢？"能理解是在问天气（→ 步骤 4） |
| 3 | 会话可观察 | 每轮对话后 `GET /demo02/agents/{id}/sessions/{sessionId}` 能看到完整消息列表（→ 步骤 3） |
| 4 | 工具可观测 | 每次工具调用产生日志 + Micrometer 指标（经 `ToolCallingManager` 装饰器）（→ 步骤 5） |
| 5 | 上下文护栏 | 超窗口的早期历史不再注入 Prompt，存储侧保留全量（→ 步骤 4） |

**本迭代明确不做**：多 Agent 编排、DAG、路由、审批。

### 2.1 本节核对（验收可测性）

| # | 核对项 | PASS 判据 |
|---|--------|----------|
| 1 | 五条验收 | 每条都有本篇步骤落点：#1→步骤 2、#2→步骤 4、#3→步骤 3、#4→步骤 5/6、#5→步骤 4 |
| 2 | "明确不做"清单 | 本篇代码无编排/DAG/路由/审批内容，与清单一致 |


## 3. 写代码前：机制、前篇终态与本篇蓝图

### 3.1 工具调用的两轮交互

在写代码前，先理清 Spring AI 2.0 的工具调用完整链路：

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as Agent
    participant L as LLM (DeepSeek)
    participant T as 工具执行层
    participant M as Java 方法

    U->>A: "查一下北京天气"
    A->>L: prompt(userMessage, tools)

    rect rgb(255, 243, 224)
        Note over L,M: 第一轮：LLM 决策 + 工具执行
        L-->>A: tool_call: queryWeather(city="北京")
        A->>T: ToolCallingManager.executeToolCalls
        T->>M: 反射调用 queryWeather("北京")
        M-->>T: WeatherResult(28.0, 晴, 45)
        T-->>A: 工具结果（消息形式）
    end

    rect rgb(232, 245, 233)
        Note over A,L: 第二轮：带工具结果再问 LLM
        A->>L: prompt(toolResult)
        L-->>A: "北京今天 28°C 晴，紫外线强"
    end

    A-->>U: 最终回复
```

整个工具调用是**两轮 LLM 交互**：

1. **第一轮**：LLM 分析用户意图，决定是否需要调用工具，返回 `tool_call`
2. **工具执行**：Spring AI 框架自动拦截 `tool_call`，反射执行对应的 Java 方法（经 `ToolCallingManager`——这是唯一稳定的拦截点，步骤 5 的观测装饰器就落在它身上）
3. **第二轮**：将工具结果喂给 LLM，LLM 基于结果生成自然语言回复

> 「遇到阻塞？→ [教程 00-Agent基础与核心/03-工具调用](../../教程/00-Agent基础与核心/03-工具调用.md)」

### 3.2 前篇终态核对（01 篇已建立的类）

本篇是增量的——以下类 01 篇已建立，**本篇不重复给出**（需要升级的在本篇对应步骤给整类替换，直接抄本篇终态即可）：

| 类 | 01 篇位置 | 本篇动作 |
|----|----------|---------|
| `ApplicationDemo02`（包根启动类） | 步 1 | 不动 |
| `model/AgentDefinition`（含 `toolBeanNames` 字段）/ `ModelConfig` | 步 2 | 不动（`toolBeanNames` 本篇才真正被消费） |
| `config/AgentProperties`（绑定 `agent.definitions`） | 步 2 | 不动（步骤 1 清单端点注入它） |
| `service/agent/AgentRegistry`（内存注册中心） | 步 4 | 不动 |
| `controller/AgentController` | 步 3 | **步骤 3 整类替换**（会话三步链路） |
| `service/agent/AgentExecutor` | 步 3 | **步骤 2 / 步骤 4 各整类替换**（挂工具 → 注历史） |
| `service/store/SessionStateStore`（最小会话存取） | 步 4 | **步骤 3 整类替换**（承载对话消息） |
| `model/AgentNotFoundException`、`config/GlobalExceptionHandler` | 步 3 | 不动（错误语义沿用） |
| 两段式配置（`application.yaml` + `application-demo02.yaml`，端口 8081） | 步 1 | **步骤 2 增量**（`tool-bean-names` 一行） |

### 3.3 本篇建成的目录总览

本篇结束时你会建成的结构（**代码按步骤逐步出现，不要提前抄**；每个目录一句话说明它为什么存在）：

```
demo.demo02/
├── controller/                     # 对外 REST/SSE 端点，最薄壳（只转发，业务在 service）
│   ├── AgentController.java          # 01 篇已建 → 步骤 3 整类替换：会话三步链路 + 会话查询端点
│   └── ToolController.java           # 步骤 1 新增：/demo02/tools 工具清单（接口可观察出口）
├── service/
│   ├── agent/                      # Agent 域子包（01 篇已建 AgentRegistry/AgentExecutor）
│   │   └── tool/                    # 步骤 1 新增：工具子域（单数 tool 包）
│   │       ├── GeneralAgentTools.java # 内置工具集：三个 @Tool 方法 + record 返回实体
│   │       └── ToolRegistry.java      # 工具 Bean 名 → 工具对象解析 + Schema 导出
│   └── store/                      # 状态仓储子域（学习态=内存实现）
│       └── SessionStateStore.java     # 01 篇已建 → 步骤 3 整类替换：承载对话消息的会话存储
├── model/                          # record/enum 数据模型（随用随建）
│   ├── SessionMessage.java            # 步骤 3 新增：会话中的一条消息
│   └── AgentSession.java              # 步骤 3 新增：会话聚合（消息历史）
└── config/                         # 装配/配置类（工具观测装饰器按 00 篇 §7 口径归 config）
    ├── LoggingToolCallingManager.java  # 步骤 5 新增：工具执行观测装饰器
    ├── ToolCallingConfig.java          # 步骤 5 新增：替换默认 ToolCallingManager Bean
    ├── ToolAuditObservationHandler.java # 步骤 6 新增：框架原生 Observation 钩子
    └── ToolAuditObservationConfig.java  # 步骤 6 新增：@Bean 注册观测钩子
```


## 4. 步骤流（抄一步、跑一步）

### 步骤 1：内置工具集 + 注册表 + 工具清单端点

**为什么**（三问）：① **它是干什么的**——`GeneralAgentTools` 是工具的"内容"（框架把 `@Tool` 方法签名自动转成工具 Schema 注入提示词），`ToolRegistry` 是"索引"（把配置里的工具 Bean 名解析成真实对象），`ToolController` 是"观察窗口"（工具定义此刻还无法通过对话验证，先给一个 HTTP 出口让 Schema 立即可见）。② **为什么此刻需要**——没有工具集，后面一切注册/注入/观测都无从谈起；没有清单端点，步骤 1 抄完代码只能"相信它存在"，看不到效果。③ **为什么这么写**——用 `@Tool` 注解而不是手写 `ToolCallback`，是因为注解让"工具 = 一个方法"，Schema 由框架从签名生成（零手写 JSON，改签名 Schema 自动跟）；返回值用 record，LLM 看到结构化字段转述更准；`@ToolParam` 的 `description` 是 Prompt 工程的一部分——LLM 靠它决定何时调用、怎么传参。

`demo/demo02/service/agent/tool/GeneralAgentTools.java`（**本篇新增**）：

```java
package demo.demo02.service.agent.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 通用助手的内置工具集：三个 @Tool 方法，框架自动把签名转成工具 Schema 注入提示词。
 * Bean 名默认为 generalAgentTools（类名首字母小写）——配置 tool-bean-names 用它。
 */
@Component
public class GeneralAgentTools {

    /** 查询当前时间。 */
    @Tool(description = "获取当前日期和时间，格式为 yyyy-MM-dd HH:mm:ss")
    public String getCurrentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /** 查询天气。mock 数据 28.0/晴/45/防晒——验证时靠这些特征值确认工具真实执行。 */
    @Tool(description = "查询指定城市的当前天气，包括温度、天气状况、湿度与建议")
    public WeatherResult queryWeather(
            @ToolParam(description = "城市名称，如：北京、上海") String city) {
        return new WeatherResult(city, 28.0, "晴", 45, "紫外线强，注意防晒");
    }

    /** 搜索知识库。mock 检索：返回 1 条拼接关键词的摘要（真实实现接 VectorStore）。 */
    @Tool(description = "在知识库中搜索相关文档，返回匹配的文档摘要列表")
    public List<KnowledgeItem> searchKnowledge(
            @ToolParam(description = "搜索关键词") String keyword,
            @ToolParam(description = "返回结果数量，默认 5") Integer limit) {
        return List.of(new KnowledgeItem(keyword + " 相关文档",
                "这是与 " + keyword + " 相关的摘要内容", 0.92));
    }

    /** 工具返回实体：record 让 LLM 看到结构化字段，转述更准确。 */
    public record WeatherResult(String city, double temperature, String condition,
                                int humidity, String suggestion) {}

    public record KnowledgeItem(String title, String summary, double relevanceScore) {}
}
```

`demo/demo02/service/agent/tool/ToolRegistry.java`（**本篇新增**。单实现直接写类，不建 interface+impl）：

```java
package demo.demo02.service.agent.tool;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具注册表：把配置里的工具 Bean 名（tool-bean-names）解析为真实工具对象。
 * 懒加载 + 缓存——每个 Bean 只查一次容器。
 */
@Service
public class ToolRegistry {

    private final Map<String, Object> toolBeans = new ConcurrentHashMap<>();
    private final ApplicationContext applicationContext;

    public ToolRegistry(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    /** 解析单个工具 Bean：懒加载 + 缓存。 */
    public Object resolveTool(String beanName) {
        return toolBeans.computeIfAbsent(beanName, applicationContext::getBean);
    }

    /** 按配置的 Bean 名列表批量解析（执行器挂工具用）。 */
    public List<Object> resolveTools(List<String> beanNames) {
        if (beanNames == null || beanNames.isEmpty()) {
            return List.of();
        }
        return beanNames.stream().map(this::resolveTool).toList();
    }

    /** 把 @Tool 对象导出为回调（清单端点用它取 Schema）。
     *  ⚠ MethodToolCallbackProvider 只收 @Tool 对象：混入无 @Tool 方法的对象会抛
     *  IllegalArgumentException（字节码实证 assertToolAnnotatedMethodsPresent 校验）。
     */
    public List<ToolCallback> toCallbacks(List<Object> toolObjects) {
        if (toolObjects.isEmpty()) {
            return List.of();
        }
        return List.of(MethodToolCallbackProvider.builder()
                .toolObjects(toolObjects.toArray())
                .build()
                .getToolCallbacks());
    }
}
```

`demo/demo02/controller/ToolController.java`（**本篇新增**。清单数据不硬编码——从 `AgentProperties` 配置出发解析，"声明即边界"的配置视角在端点上可见）：

```java
package demo.demo02.controller;

import demo.demo02.config.AgentProperties;
import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.tool.ToolRegistry;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 工具清单端点：让"配置绑定了哪些工具、Schema 长什么样"接口可观察。 */
@RestController
@RequestMapping("/demo02/tools")
public class ToolController {

    private final ToolRegistry toolRegistry;
    private final AgentProperties agentProperties;

    public ToolController(ToolRegistry toolRegistry, AgentProperties agentProperties) {
        this.toolRegistry = toolRegistry;
        this.agentProperties = agentProperties;
    }

    /** 工具描述条目：名字 + 给 LLM 看的描述 + 入参 Schema（框架从 @Tool 方法生成，非手写）。 */
    public record ToolSpec(String name, String description, String inputSchema) {}

    @GetMapping
    public List<ToolSpec> list() {
        // 全部 Agent 配置绑定的工具 Bean 名去重 → 解析对象 → 导出工具定义
        List<Object> tools = agentProperties.definitions().stream()
                .map(AgentDefinition::toolBeanNames)
                .flatMap(List::stream)
                .distinct()
                .map(toolRegistry::resolveTool)
                .toList();
        return toolRegistry.toCallbacks(tools).stream()
                .map(cb -> {
                    var def = cb.getToolDefinition();
                    return new ToolSpec(def.name(), def.description(), def.inputSchema());
                })
                .toList();
    }
}
```

**✅ 立即验证**：

```bash
mvn spring-boot:run
curl -s http://localhost:8081/demo02/tools
```

预期输出（`inputSchema` 为框架生成的 JSON 字符串，转义内嵌；实际为单行，此处折行展示；Schema 形态经 /tmp 独立程序对 2.0.0 jar 实测）：

```
[{"name":"getCurrentTime","description":"获取当前日期和时间，格式为 yyyy-MM-dd HH:mm:ss","inputSchema":"{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"properties\":{},\"required\":[],\"additionalProperties\":false}"},
 {"name":"queryWeather","description":"查询指定城市的当前天气，包括温度、天气状况、湿度与建议","inputSchema":"{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\",\"description\":\"城市名称，如：北京、上海\"}},\"required\":[\"city\"],\"additionalProperties\":false}"},
 {"name":"searchKnowledge","description":"在知识库中搜索相关文档，返回匹配的文档摘要列表","inputSchema":"{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"properties\":{\"keyword\":{\"type\":\"string\",\"description\":\"搜索关键词\"},\"limit\":{\"type\":\"integer\",\"description\":\"返回结果数量，默认 5\"}},\"required\":[\"keyword\",\"limit\"],\"additionalProperties\":false}"}]
```

> 注意一个真实细节：`searchKnowledge` 的 `limit` 参数虽然语义上是"可选默认 5"，但 2.0.0 生成的 Schema 把它列进了 `required`——LLM 会总是传它。想表达"可选"，要么给 `@ToolParam(required = false)`（从 Schema required 中移除），要么接受 LLM 恒传。

失败排查：404 → 启动类不在 `demo.demo02` 包根（组件扫描没覆盖子包）；空数组 → `tool-bean-names` 还没配（正常，步骤 2 才绑定，本步可临时看到空清单也说明链路通）；启动报 `IllegalArgumentException`（工具对象无 @Tool 方法）→ `ToolRegistry.toCallbacks` 混入了非工具 Bean。


### 步骤 2：执行器挂工具 + 配置绑定

**为什么**（三问）：① `AgentExecutor` 是唯一构建 Prompt 的地方，工具必须挂在它发给 LLM 的请求上。② 步骤 1 只有"工具定义 + 清单"，模型侧还看不到任何工具——这一步把工具真正送进提示词，Agent 才从"只会说"变"能做事"。③ 挂接用请求级 `.tools(Object...)`（实测签名存在，`@Tool` 对象直接收）：按 Agent 的 `toolBeanNames` 解析后注入——**声明即边界**，Agent 配置里写了哪些工具名，模型就只看得到哪些；空列表不挂（不同 Agent 可以工具集完全不同）。

在 `src/main/resources/application-demo02.yaml` 中，把 `general-assistant` 定义**整段替换为**（新增 `tool-bean-names` 一行 + system-prompt 提示词更新）：

```yaml
agent:
  definitions:
    - agent-id: general-assistant
      name: 通用助手
      description: 能处理日常问答、信息整理、文案撰写的通用 Agent
      system-prompt: |
        你是一个通用任务助手。你可以查询时间、天气，也能搜索知识库。
        回答要准确、简洁。需要实时信息时主动使用工具，不要编造。
      capabilities:
        - general
        - qa
        - writing
      tool-bean-names: [generalAgentTools]   # 本步新增：绑定内置工具集 Bean
      model-config:
        model: deepseek-chat
        temperature: 0.7
        max-tokens: 2048
```

在 `demo/demo02/service/agent/AgentExecutor.java` **整类替换为**（01 篇建立的类；新增 `ToolRegistry` 注入 + `.tools(...)` 挂接，其余与 01 篇一致）：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;
import demo.demo02.service.agent.tool.ToolRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.util.List;

/** Agent 执行器：构建 ChatClient + 流式调用。本步新增工具注入。 */
@Service
public class AgentExecutor {

    private final ChatClient.Builder chatClientBuilder;
    private final ToolRegistry toolRegistry;

    public AgentExecutor(ChatClient.Builder chatClientBuilder, ToolRegistry toolRegistry) {
        this.chatClientBuilder = chatClientBuilder;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 执行 Agent。每次重建 ChatClient——每个 Agent 有独立的 systemPrompt 与模型参数。
     */
    public Flux<String> execute(AgentDefinition agent, String userMessage) {
        var spec = buildClient(agent).prompt()
                .system(agent.systemPrompt())
                .user(userMessage);
        // 声明即边界：配置里绑定了哪些工具 Bean，模型侧就只看得到哪些工具
        List<Object> tools = toolRegistry.resolveTools(agent.toolBeanNames());
        if (!tools.isEmpty()) {
            spec = spec.tools(tools.toArray());   // @Tool 对象直收，框架转 Schema 注入提示词
        }
        return spec.stream().content();
    }

    private ChatClient buildClient(AgentDefinition agent) {
        var builder = chatClientBuilder.defaultSystem(agent.systemPrompt());
        if (agent.modelConfig() != null) {
            var config = agent.modelConfig();
            builder = builder.defaultOptions(OpenAiChatOptions.builder()   // Spring AI 2.0.0：defaultOptions 收 Builder
                    .model(config.model())
                    .temperature(config.temperature())
                    .maxTokens(config.maxTokens()));
        }
        return builder.build();
    }
}
```

**✅ 立即验证**（重启应用后逐条探针；SSE 流逐 token 到达，先拼流再 grep 特征值）：

```bash
# 工具一：天气（mock 特征值 28/晴）
curl -s -N -X POST http://localhost:8081/demo02/agents/general-assistant/chat/stream \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"tool-t2","message":"北京今天天气怎么样？"}' | tr '\n' ' ' | grep -c 晴
# 预期输出：1（mock 特征值出现在回复中——queryWeather 真实执行，非模型编造）

# 工具二：时间（回复含 HH:mm:ss 形态）
curl -s -N -X POST http://localhost:8081/demo02/agents/general-assistant/chat/stream \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"tool-t1","message":"现在几点了？"}' | tr '\n' ' ' | grep -cE '[0-9]{2}:[0-9]{2}:[0-9]{2}'
# 预期输出：1

# 工具三：知识库（mock 特征值 0.92）
curl -s -N -X POST http://localhost:8081/demo02/agents/general-assistant/chat/stream \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"tool-t3","message":"帮我搜一下虚拟线程相关的文档"}' | tr '\n' ' ' | grep -c 0.92
# 预期输出：1
```

失败排查：`grep -c` 为 0 但回复肉眼含关键词 → token 切分断词，改更短的特征字；工具从不触发 → `tool-bean-names` 未配或 Bean 名拼错（默认 Bean 名 `generalAgentTools`）；触发但参数错 → `@ToolParam` 的 description 不清（对照步骤 1 清单端点输出的 Schema 排查）。


### 步骤 3：会话状态与对话三步链路

**为什么**（三问）：① 没有状态，每轮对话都是失忆重启——"那上海呢？"的"那"无处可指。多 Agent 平台里状态更关键：Agent 间委派任务要传递上下文。② 01 篇步 4 的 `SessionStateStore` 只是最小存取，这一步把它升级为**承载对话消息的会话模型**，并把存取动作接进对话链路——**三步链路**：追加 user 消息 → 执行 Agent → 持久化完整 assistant 回复。③ 为什么自定义 `SessionMessage`/`AgentSession` 而不用 Spring AI 的 `Message`：框架的 Message 字段 `private final` 且无 Jackson Creator，直接序列化会在读回时失败（[教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3] 的 round-trip 教训）；自定义 record 让存储模型与框架模型解耦，生产态换 Redis 也改不到对话链路。为了"持久化完整回复"，流要 `collectList()` 收全再写回，然后 `flatMapMany` 重新展开——**前端看到的仍是逐 token 流式**。

`demo/demo02/model/SessionMessage.java`（**本篇新增**）：

```java
package demo.demo02.model;

import java.time.LocalDateTime;

/**
 * 会话中的一条消息（自定义持久化模型，不与 Spring AI 的 Message 类型耦合）。
 */
public record SessionMessage(
        String role,            // user / assistant
        String content,
        LocalDateTime timestamp) {}
```

`demo/demo02/model/AgentSession.java`（**本篇新增**）：

```java
package demo.demo02.model;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 一个 Agent 会话：会话 ID + 绑定的 Agent + 消息历史。
 * record 不可变——"修改"等于重建（withMessage 返回新实例）。
 */
public record AgentSession(
        String sessionId,
        String agentId,
        List<SessionMessage> messages,
        LocalDateTime createdAt,
        LocalDateTime lastActiveAt) {

    /** 空会话工厂。 */
    public static AgentSession fresh(String sessionId, String agentId) {
        return new AgentSession(sessionId, agentId, new ArrayList<>(),
                LocalDateTime.now(), LocalDateTime.now());
    }

    /** 追加一条消息：返回新会话（消息列表拷贝后追加，原实例不被篡改）。 */
    public AgentSession withMessage(SessionMessage message) {
        List<SessionMessage> next = new ArrayList<>(messages);
        next.add(message);
        return new AgentSession(sessionId, agentId, List.copyOf(next),
                createdAt, LocalDateTime.now());
    }
}
```

在 `demo/demo02/service/store/SessionStateStore.java` **整类替换为**（01 篇建立的类升级为消息会话版；学习态内存实现——纯 Map 读写无阻塞，不需要响应式包装；生产态切 Redis 见 §7）：

```java
package demo.demo02.service.store;

import demo.demo02.model.AgentSession;
import demo.demo02.model.SessionMessage;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话状态存储——学习态内存版（ConcurrentHashMap），进程重启即清空。
 * Key: sessionId → AgentSession。生产态 Redis 蓝图见本篇 §7。
 */
@Repository
public class SessionStateStore {

    private final Map<String, AgentSession> sessions = new ConcurrentHashMap<>();

    /** 读取会话；不存在则新建（调用方不关心是恢复还是新建）。 */
    public AgentSession getOrCreate(String sessionId, String agentId) {
        return sessions.computeIfAbsent(sessionId, id -> AgentSession.fresh(id, agentId));
    }

    /** 追加一条消息并保存，返回更新后的会话（compute 原子读改写，无丢消息竞态）。 */
    public AgentSession appendMessage(String sessionId, String agentId,
                                      String role, String content) {
        return sessions.compute(sessionId, (id, existing) -> {
            AgentSession session = existing != null ? existing : AgentSession.fresh(id, agentId);
            return session.withMessage(new SessionMessage(role, content, LocalDateTime.now()));
        });
    }
}
```

在 `demo/demo02/controller/AgentController.java` **整类替换为**（01 篇建立的类升级：GET 裸对话 → POST 会话三步链路，并新增会话查询端点——"内部状态看不到"的能力先给接口可观察出口）：

```java
package demo.demo02.controller;

import demo.demo02.model.AgentDefinition;
import demo.demo02.model.AgentNotFoundException;
import demo.demo02.model.AgentSession;
import demo.demo02.service.agent.AgentExecutor;
import demo.demo02.service.agent.AgentRegistry;
import demo.demo02.service.store.SessionStateStore;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Agent 对话入口：SSE 流式 + 会话三步链路（追加 user → 执行 → 持久化 assistant）。 */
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

    /** 对话请求体：会话 ID + 消息。 */
    public record ChatRequest(String sessionId, String message) {}

    @PostMapping(value = "/{agentId}/chat/stream",
                 produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(
            @PathVariable String agentId,
            @RequestBody ChatRequest request) {

        return registry.findById(agentId)
                .switchIfEmpty(Mono.error(new AgentNotFoundException(agentId)))
                .flatMap(agent -> {
                    // ① 追加用户消息
                    AgentSession session = sessionStore.appendMessage(
                            request.sessionId(), agentId, "user", request.message());
                    // ② 执行 Agent（历史注入在步骤 4 接入）
                    return executor.execute(agent, request.message())
                            .collectList()
                            // ③ 持久化完整回复，再把 token 列表重新展开为流
                            .flatMap(tokens -> {
                                sessionStore.appendMessage(request.sessionId(), agentId,
                                        "assistant", String.join("", tokens));
                                return Mono.just(tokens);
                            });
                })
                .flatMapMany(Flux::fromIterable)
                .map(token -> ServerSentEvent.<String>builder().event("token").data(token).build())
                .concatWith(Mono.just(ServerSentEvent.<String>builder()
                        .event("done").data("[DONE]").build()))
                .onErrorResume(ex -> Flux.just(ServerSentEvent.<String>builder()
                        .event("error").data(ex.getMessage()).build()));
    }

    /** 会话查询端点：消息列表接口可观察（验证三步链路是否真实落库）。 */
    @GetMapping("/{agentId}/sessions/{sessionId}")
    public AgentSession session(@PathVariable String agentId, @PathVariable String sessionId) {
        return sessionStore.getOrCreate(sessionId, agentId);
    }

    /** 列出所有已注册 Agent。 */
    @GetMapping
    public Flux<AgentDefinition> listAgents() {
        return registry.findAll();
    }
}
```

**✅ 立即验证**（重启应用；先对话一轮，再查会话端点）：

```bash
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"sess-001","message":"用一句话介绍你自己"}'
# 预期输出：event:token 逐条到达（流式体验未回退），末尾 event:done

curl -s http://localhost:8081/demo02/agents/general-assistant/sessions/sess-001
# 预期输出（timestamp 为 ISO-8601，值随实际时间）：
# {"sessionId":"sess-001","agentId":"general-assistant","messages":[{"role":"user","content":"用一句话介绍你自己","timestamp":"2026-09-06T10:30:12.345678"},{"role":"assistant","content":"我是一个通用任务助手。","timestamp":"2026-09-06T10:30:15.678901"}],"createdAt":"2026-09-06T10:30:12.345678","lastActiveAt":"2026-09-06T10:30:15.678901"}
```

失败排查：会话端点返回 messages 为空 → 三步链路断（检查 `appendMessage` 是否真的在对话路径被调用）；流式变整段 → `flatMapMany(Flux::fromIterable)` 漏写；`error` 事件含 not found → agentId 拼错。


### 步骤 4：历史注入与窗口裁剪

**为什么**（三问）：① 步骤 3 存了历史但没用上——第二轮模型依旧失忆。② 这一步把历史注入 Prompt，多轮指代（"那上海呢？"）才可解析；同时历史会无限膨胀（见下表），注入前必须裁剪。③ 裁剪选**注入侧滑动窗口**而非存储侧截断：存储保留全量（审计/后续摘要压缩还有用），Prompt 只带最近 N 条——裁剪是 Prompt 工程问题，不是存储问题。窗口常量演示取 6（3 轮），生产按模型上下文窗口调大。

多轮对话的历史膨胀（为什么必须裁剪）：

| 轮次 | 消息条数 | 历史体积（估） |
|------|---------|--------------|
| 第 1 轮 | 2 条 | ~200 tokens |
| 第 5 轮 | 10 条 | ~1,000 tokens |
| 第 20 轮 | 40 条 | ~4,000 tokens |
| 第 30 轮 | 60 条 | ~6,000 tokens（逼近小模型窗口上限） |

在 `demo/demo02/service/agent/AgentExecutor.java` **整类替换为**（新增三参 `execute` + `messages(...)` 历史注入 + 注入侧窗口裁剪；其余与步骤 2 一致）：

```java
package demo.demo02.service.agent;

import demo.demo02.model.AgentDefinition;
import demo.demo02.model.SessionMessage;
import demo.demo02.service.agent.tool.ToolRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.util.List;

/** Agent 执行器：构建 ChatClient + 流式调用。本步新增历史注入与窗口裁剪。 */
@Service
public class AgentExecutor {

    /** 滑动窗口：Prompt 只带最近 N 条历史（演示取 6=3 轮；生产按模型窗口调大）。 */
    private static final int MAX_HISTORY_MESSAGES = 6;

    private final ChatClient.Builder chatClientBuilder;
    private final ToolRegistry toolRegistry;

    public AgentExecutor(ChatClient.Builder chatClientBuilder, ToolRegistry toolRegistry) {
        this.chatClientBuilder = chatClientBuilder;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 执行 Agent（带工具 + 历史）。每次重建 ChatClient——每个 Agent 独立配置。
     */
    public Flux<String> execute(AgentDefinition agent, String userMessage,
                                List<SessionMessage> history) {
        var spec = buildClient(agent).prompt()
                .system(agent.systemPrompt())
                .messages(toSpringMessages(trim(history)))   // 历史注入（裁剪后）
                .user(userMessage);
        List<Object> tools = toolRegistry.resolveTools(agent.toolBeanNames());
        if (!tools.isEmpty()) {
            spec = spec.tools(tools.toArray());
        }
        return spec.stream().content();
    }

    /** 滑动窗口：只保留最近 N 条（存储侧保留全量，见 SessionStateStore）。 */
    private List<SessionMessage> trim(List<SessionMessage> history) {
        if (history == null || history.size() <= MAX_HISTORY_MESSAGES) {
            return history;
        }
        return history.subList(history.size() - MAX_HISTORY_MESSAGES, history.size());
    }

    /** 自定义消息 → Spring AI 消息（按角色映射）。 */
    private List<Message> toSpringMessages(List<SessionMessage> history) {
        return history.stream().<Message>map(msg -> switch (msg.role()) {
            case "assistant" -> new AssistantMessage(msg.content());
            default -> new UserMessage(msg.content());
        }).toList();
    }

    private ChatClient buildClient(AgentDefinition agent) {
        var builder = chatClientBuilder.defaultSystem(agent.systemPrompt());
        if (agent.modelConfig() != null) {
            var config = agent.modelConfig();
            builder = builder.defaultOptions(OpenAiChatOptions.builder()
                    .model(config.model())
                    .temperature(config.temperature())
                    .maxTokens(config.maxTokens()));
        }
        return builder.build();
    }
}
```

在 `demo/demo02/controller/AgentController.java` 的 `chatStream` 方法中，把 ② 处的执行调用**整方法替换为**（新增 `session.messages()` 实参——历史从存储侧取出传给执行器；①③ 与步骤 3 一致）：

```java
    @PostMapping(value = "/{agentId}/chat/stream",
                 produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(
            @PathVariable String agentId,
            @RequestBody ChatRequest request) {

        return registry.findById(agentId)
                .switchIfEmpty(Mono.error(new AgentNotFoundException(agentId)))
                .flatMap(agent -> {
                    // ① 追加用户消息
                    AgentSession session = sessionStore.appendMessage(
                            request.sessionId(), agentId, "user", request.message());
                    // ② 执行 Agent（注入裁剪后的历史 + 工具）
                    return executor.execute(agent, request.message(), session.messages())
                            .collectList()
                            // ③ 持久化完整回复，再把 token 列表重新展开为流
                            .flatMap(tokens -> {
                                sessionStore.appendMessage(request.sessionId(), agentId,
                                        "assistant", String.join("", tokens));
                                return Mono.just(tokens);
                            });
                })
                .flatMapMany(Flux::fromIterable)
                .map(token -> ServerSentEvent.<String>builder().event("token").data(token).build())
                .concatWith(Mono.just(ServerSentEvent.<String>builder()
                        .event("done").data("[DONE]").build()))
                .onErrorResume(ex -> Flux.just(ServerSentEvent.<String>builder()
                        .event("error").data(ex.getMessage()).build()));
    }
```

**✅ 立即验证**（重启应用）：

```bash
# 第一轮：问北京
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-ctx","message":"北京今天天气怎么样？"}' > /dev/null
# 第二轮：指代追问
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-ctx","message":"那上海呢？"}' | tr '\n' ' ' | grep -c 上海
# 预期输出：1（第二轮答的是上海——"那…呢"的指代被历史解析为天气）

# 阴性对照：换新 sessionId 问同样的话（无历史）
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-nohist","message":"那上海呢？"}' | tr '\n' ' ' | grep -c 上海
# 预期输出：0（模型只能反问——无历史对照证明历史注入真的生效）

# 窗口探针：连续 4 轮记数字（每轮 user+assistant 共 8 条 > 窗口 6 条，第 1 轮被裁出 Prompt）
for i in 1 2 3 4; do
  curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
    -H "Content-Type: application/json" \
    -d "{\"sessionId\":\"s-win\",\"message\":\"第${i}轮：请记住数字${i}\"}" > /dev/null
done
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-win","message":"我说的第一个数字是多少？"}'
# 预期：答不出 1（窗口外被裁，模型反问或答错——它确实没有第 1 轮信息）
curl -s http://localhost:8081/demo02/agents/general-assistant/sessions/s-win | grep -o '"role"' | grep -c role
# 预期输出：10（存储侧保留全量 10 条——裁剪只发生在注入侧）
```

失败排查：第二轮仍答北京 → `messages(...)` 未注入（检查 `toSpringMessages` 映射与 `trim` 返回）；IndexOutOfBounds → `subList` 起点写错（应为 `size()-MAX`）；存储条数不足 → `appendMessage` 在 ③ 处漏调。

> 「遇到阻塞？→ [教程 15-架构师进阶/00-上下文工程](../../教程/15-架构师进阶/00-上下文工程.md)」（Token 计数、摘要压缩等更高级策略见该篇）


### 步骤 5：工具观测装饰器（ToolCallingManager）

**为什么**（三问）：① 工具调用此刻是黑盒——调没调、传了什么参数、花了多久，全看不到；排障与审计都需要观测。② 正确落点是 `ToolCallingManager` 装饰器：它处在"LLM 已返回工具意图、工具即将执行"之间——用 Spring AOP 拦 `@Tool` 方法**收不到**（框架反射调用绕过 Spring 代理，教程 23-SpringAI2-API基准/02-Tool与Observation真实API §1.3），而 `ToolCallingManager` 是 2.0 唯一稳定的工具执行拦截层。③ 装饰器实现 `ToolCallingManager` 接口并**委托默认实现**（接口有 `resolveToolDefinitions` 与 `executeToolCalls` 两个抽象方法，都必须转发）；delegate 经 `@Qualifier("toolCallingManager")` 注入自动配置的默认 Bean——不要用 `ToolCallingManager.builder().build()` 自建（能起来：sources 实证 Builder 三成员自带 NOOP 观测注册表与空解析器默认值；但会丢自动装配的 `ObservationRegistry`——观测归零——与收集 `ToolCallback` Bean 的 resolver），也不能在 `@Bean` 方法参数里裸注入 `ToolCallingManager`（自己的 `@Primary` 会造成自注入循环）。

`demo/demo02/config/LoggingToolCallingManager.java`（**本篇新增**。按 00 篇 §7 口径，工具观测装饰器归 `config/`）：

```java
package demo.demo02.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;

/**
 * 工具执行观测装饰器——工具拦截/观测的唯一稳定层（AOP 拦 @Tool 收不到：框架反射调用绕过代理）。
 * 在「LLM 返回工具意图」与「工具真正执行」之间挂日志与指标。
 */
public class LoggingToolCallingManager implements ToolCallingManager {

    private static final Logger log = LoggerFactory.getLogger(LoggingToolCallingManager.class);

    private final ToolCallingManager delegate;
    private final MeterRegistry meterRegistry;

    public LoggingToolCallingManager(ToolCallingManager delegate, MeterRegistry meterRegistry) {
        this.delegate = delegate;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return delegate.resolveToolDefinitions(options);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        List<AssistantMessage.ToolCall> calls = extractToolCalls(chatResponse);
        calls.forEach(call -> log.info("[TOOL_CALL] name={} args={}", call.name(), call.arguments()));

        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            ToolExecutionResult result = delegate.executeToolCalls(prompt, chatResponse);
            sample.stop(meterRegistry.timer("agent.tool.call", "status", "success"));
            calls.forEach(call -> log.info("[TOOL_RESULT] name={} ok", call.name()));
            return result;
        } catch (Exception e) {
            sample.stop(meterRegistry.timer("agent.tool.call", "status", "error"));
            log.error("[TOOL_ERROR] name={} message={}",
                    calls.isEmpty() ? "unknown" : calls.get(0).name(), e.getMessage());
            throw e;
        }
    }

    /** 从 ChatResponse 提取本次请求的全部工具意图（工具调用是 AssistantMessage 的嵌套 record）。 */
    private List<AssistantMessage.ToolCall> extractToolCalls(ChatResponse chatResponse) {
        return chatResponse.getResults().stream()
                .map(g -> g.getOutput().getToolCalls())
                .flatMap(List::stream)
                .toList();
    }
}
```

`demo/demo02/config/ToolCallingConfig.java`（**本篇新增**。`@Primary` 让框架在解析 `ToolCallingManager` 依赖时选中装饰器；`@Qualifier` 锁定自动配置的默认 Bean 作 delegate，避开自注入循环）：

```java
package demo.demo02.config;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 用装饰器替换 Spring AI 默认 ToolCallingManager。
 * delegate 必须是自动配置的默认 Bean（Bean 名 toolCallingManager）——
 * 它已装配容器中的 ObservationRegistry；自建 builder().build() 能跑，但 registry
 * 是 NOOP、resolver 不收集 ToolCallback Bean——观测归零（sources jar 实证）。
 */
@Configuration
public class ToolCallingConfig {

    @Bean
    @Primary
    ToolCallingManager loggingToolCallingManager(
            @Qualifier("toolCallingManager") ToolCallingManager delegate,
            MeterRegistry meterRegistry) {
        return new LoggingToolCallingManager(delegate, meterRegistry);
    }
}
```

**✅ 立即验证**（重启应用；触发一次天气工具后三路核对——日志、指标、负向异常）：

```bash
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-obs","message":"北京今天天气怎么样？"}' > /dev/null
```

应用日志预期出现（`args` 的内容是框架传来的运行时参数字符串）：

```
[TOOL_CALL] name=queryWeather args={"city":"北京"}
[TOOL_RESULT] name=queryWeather ok
```

指标核对：

```bash
curl -s http://localhost:8081/actuator/metrics/agent.tool.call
# 预期输出（count 随调用次数增长）：
# {"name":"agent.tool.call","description":null,"baseUnit":"seconds","measurements":[{"statistic":"COUNT","value":1.0},{"statistic":"TOTAL_TIME","value":0.001234},{"statistic":"MAX","value":0.001234}],"availableTags":[{"tag":"status","values":["success"]}]}
```

异常探针（临时把 `queryWeather` 方法体改为 `throw new RuntimeException("天气服务不可用");` 再问一次，验证完改回）：

```bash
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-obs","message":"上海今天天气怎么样？"}' | tr '\n' ' ' | grep -c 天气服务不可用
# 预期输出：1（工具异常被默认 ToolExecutionExceptionProcessor 转为错误消息回给 LLM，Agent 如实转述、流不崩）

curl -s http://localhost:8081/actuator/metrics/agent.tool.call
# 预期输出：availableTags 里 status 的 values 同时含 success 与 error
```

失败排查：日志/指标全无 → `@Primary` 装饰器未生效（确认 `ToolCallingConfig` 在包扫描范围内），或 delegate 写成了 `ToolCallingManager.builder().build()` 自建——自建不报错但观测归零（改回 `@Qualifier` 注入）；只有 `[TOOL_CALL]` 无指标 → `MeterRegistry` 未注入（确认 actuator starter 在依赖里）。


### 步骤 6：框架原生 Observation 钩子（与装饰器叠加）

**为什么**（三问）：① 装饰器日志是"我们自己写的观测"，框架原生 Observation 是"标准语义约定"——工具 Span 的 name/callId/耗时都有标准字段，后续接 OpenTelemetry/审计不用改代码。② 2.0 的工具观测上下文是 `ToolCallingObservationContext`（`org.springframework.ai.tool.observation` 包），Span 停止时回调 `ObservationHandler.onStop`——这是框架预留的标准缝。③ 注意两个字节码实证的细节：`Observation.Context` **没有** `getDuration()`，耗时自己用 `ctx.put/get` 计时；钩子经 `@Bean` 显式注册（Boot 自动把容器里的 `ObservationHandler` Bean 挂到默认 `ObservationRegistry`，而 `DefaultToolCallingManager` 用的正是这个 registry——步骤 5 的 `@Qualifier` delegate 保证了链条成立）。

`demo/demo02/config/ToolAuditObservationHandler.java`（**本篇新增**）：

```java
package demo.demo02.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

/**
 * 框架原生 Observation 钩子：工具调用 Span 停止时写审计日志。
 * 与步骤 5 装饰器二选一，也可叠加（装饰器=业务日志+指标；本钩子=标准 Span 语义）。
 */
public class ToolAuditObservationHandler
        implements ObservationHandler<ToolCallingObservationContext> {

    private static final Logger log = LoggerFactory.getLogger(ToolAuditObservationHandler.class);

    // Observation.Context 无 getDuration()（javap 实证）——起止纳秒自己 put/get 计时
    private static final Object START_KEY = new Object();

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStart(ToolCallingObservationContext context) {
        context.put(START_KEY, System.nanoTime());
    }

    @Override
    public void onStop(ToolCallingObservationContext context) {
        ToolDefinition def = context.getToolDefinition();
        Long startNanos = context.get(START_KEY);
        long durationMs = startNanos != null ? (System.nanoTime() - startNanos) / 1_000_000 : -1;
        log.info("[TOOL_OBS] 工具观测 name={} callId={} durationMs={}",
                def != null ? def.name() : "unknown",
                context.getToolCallId() != null ? context.getToolCallId() : "unknown",
                durationMs);
    }
}
```

`demo/demo02/config/ToolAuditObservationConfig.java`（**本篇新增**。泛型钩子用 `@Bean` 显式注册而非 `@Component`——便于按条件启用/替换）：

```java
package demo.demo02.config;

import io.micrometer.observation.ObservationHandler;

import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** @Bean 显式注册观测钩子——Boot 会把它自动挂到默认 ObservationRegistry。 */
@Configuration
public class ToolAuditObservationConfig {

    @Bean
    ObservationHandler<ToolCallingObservationContext> toolAuditObservationHandler() {
        return new ToolAuditObservationHandler();
    }
}
```

**✅ 立即验证**（重启应用；可选叠加：在 `application-demo02.yaml` 的 `spring.ai` 下加 `tools.observations.include-content: true` 让观测上下文带上工具入参/出参内容）：

```bash
curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-obs2","message":"北京今天天气怎么样？"}' > /dev/null
```

应用日志预期出现（与步骤 5 的 `[TOOL_CALL]`/`[TOOL_RESULT]` 并存，durationMs 随实际耗时）：

```
[TOOL_OBS] 工具观测 name=queryWeather callId=call_abc123 durationMs=3
```

失败排查：`[TOOL_OBS]` 不出现 → `supportsContext` 返回 false（确认 import 的是 `org.springframework.ai.tool.observation.ToolCallingObservationContext`）或 `ToolAuditObservationConfig` 未被扫描；`durationMs=-1` → `onStart` 没被回调（钩子注册晚于观测开始，重启应用）。

> 「遇到阻塞？→ [教程 11-企业级架构主干/04-工具执行可观测与审计](../../教程/11-企业级架构主干/04-工具执行可观测与审计.md)」


## 5. 迭代一代码回顾

| 文件 | 职责 | 新增/升级 |
|------|------|----------|
| `service/agent/tool/GeneralAgentTools.java` | `@Tool` 工具定义 + record 返回实体 | 新增 |
| `service/agent/tool/ToolRegistry.java` | 工具 Bean 名解析 + Schema 导出 | 新增 |
| `controller/ToolController.java` | 工具清单端点（接口可观察出口） | 新增 |
| `model/SessionMessage.java` | 会话消息模型 | 新增 |
| `model/AgentSession.java` | 会话聚合模型 | 新增 |
| `config/LoggingToolCallingManager.java` | 工具可观测装饰器（正确落点） | 新增 |
| `config/ToolCallingConfig.java` | 替换默认 `ToolCallingManager` Bean | 新增 |
| `config/ToolAuditObservationHandler.java` | 框架原生 Observation 钩子 | 新增 |
| `config/ToolAuditObservationConfig.java` | 注册观测钩子 | 新增 |
| `service/agent/AgentExecutor.java` | 挂工具（步骤 2）→ 历史注入 + 窗口裁剪（步骤 4） | 升级 |
| `controller/AgentController.java` | 会话三步链路 + 会话查询端点 | 升级 |
| `service/store/SessionStateStore.java` | 最小存取 → 消息会话存储 | 升级 |
| `src/main/resources/application-demo02.yaml` | `tool-bean-names` 绑定 + 观测配置键 | 升级 |

## 6. ADR 演进决策

### ADR 002-05：工具观测用 `ToolCallingManager` 装饰器，弃用 AOP
- **决策**：工具日志/指标通过装饰 `ToolCallingManager` 实现；装饰器实现接口全部抽象方法（`resolveToolDefinitions` + `executeToolCalls`）并委托自动配置的默认 Bean（`@Qualifier("toolCallingManager")` + `@Primary`）
- **取舍理由**：Spring AI 反射调用工具方法绕过 Spring 代理，AOP 拦 `@Tool` 收不到；`ToolCallingManager` 是「工具意图已定、执行前后」的唯一稳定层，也是后续迭代三 HITL 审批的同一落点；delegate 必须取自动配置 Bean——自建 `builder().build()` 能起来（Builder 三成员有 NOOP/空链默认），但会丢自动装配的 `ObservationRegistry`（观测归零）与收集 `ToolCallback` Bean 的 resolver（sources 实证）

### ADR 002-06：会话状态学习态内存先行，生产态 Redis（蓝图见 §7）
- **决策**：`AgentSession`/`SessionMessage` 自定义 record + 进程内 `ConcurrentHashMap`（学习态）；生产态 Redis String 存 JSON + TTL 24h + `ReactiveRedisTemplate` 全响应式（需在 pom.xml 添加依赖）
- **取舍理由**：学习态先验证"三步链路 + 历史注入 + 窗口裁剪"的语义，不被基础设施绑架；自定义 record 避免与 Spring AI `Message` 类型耦合（该类型无 Jackson Creator，直接序列化读回会失败——[教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §2.3]）；存储接口的读写形态已按"可平移到 Redis"设计（compute 原子读改写 ↔ Lua/事务），切换成本集中在 `SessionStateStore` 一个类

## 7. 生产态升级：Redis 会话蓝图（学习态不落地）

> 本节是**蓝图**，学习态不引入任何新依赖。落地时需在 pom.xml 中添加：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
</dependency>
```

升级要点（`SessionStateStore` 换实现，`AgentController`/`AgentExecutor` 零改动——这正是把存储收进 store 子域的红利）：

1. **Key 设计**：`agent:session:{sessionId}` → JSON(`AgentSession`)，`SET ... EX 86400`（TTL 24h，覆盖一个工作日）
2. **全响应式**：`ReactiveRedisTemplate<String, String>` 的 `opsForValue().get/set`——绝不在 EventLoop 上 block（学习态的同步 Map 在 Redis 化后必须换成 Mono 链）
3. **序列化**：`tools.jackson.databind.ObjectMapper`（Jackson 3）读写 `AgentSession` record——record 有编译器生成的规范构造器，Jackson 3 可直接 round-trip；**上线前必须做读写两端验证**：serialize → deserialize → 打印真实类型与字段，警惕"第一次写入成功、第二次读旧数据才炸"
4. **原子性**：`appendMessage` 的"读-改-写"在 Redis 侧用 Lua 脚本或 `WATCH/MULTI` 保证，避免并发丢消息

## 8. 全篇回归验证

**前置条件**：01 篇已通过；本篇各步骤验证均已通过。

**冷启动冒烟序列**（重启应用——清掉进程内内存态，验证自洽性；依次执行，任何一步失败即回对应步骤）：

```bash
curl -s http://localhost:8081/actuator/health
# 预期输出：{"status":"UP"}

curl -s http://localhost:8081/demo02/tools | grep -c queryWeather
# 预期输出：1（工具清单在——步骤 1）

curl -s -N -X POST "http://localhost:8081/demo02/agents/general-assistant/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s-smoke","message":"北京今天天气怎么样？"}' | tr '\n' ' ' | grep -c 晴
# 预期输出：1（工具触发 + 回复——步骤 2）

curl -s http://localhost:8081/demo02/agents/general-assistant/sessions/s-smoke | grep -o '"role"' | grep -c role
# 预期输出：2（user + assistant 双双落库——步骤 3）

curl -s http://localhost:8081/actuator/metrics/agent.tool.call | grep -c success
# 预期输出：1（工具指标在——步骤 5/6）
```

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 全篇无 AOP 拦 `@Tool`（观测只经 `ToolCallingManager` 装饰器 + Observation 钩子——ADR 002-05 红线）
- [ ] Java 代码零手写 JSON 字符串（Schema/入参/返回全部由 record + 框架序列化产出）
- [ ] `@ToolParam` 无 `value=` 用法（只有 `description`/`required`）
- [ ] Controller 只做参数接收与转发；service 单实现直接写类（无 interface+impl）
- [ ] 所有端点带 `/demo02` 前缀；状态存储无 Redis/PostgreSQL 落地（§7 仅为蓝图）
- [ ] 无 ThreadLocal 传上下文、无 EventLoop 上 block（`collectList` 等待不占额外线程）

## 9. 验收对照

| # | 目标（§2） | 验证方式 | 结果 |
|---|-----------|---------|------|
| 1 | 工具触发 | 三工具探针 curl（步骤 2） | 通过：时间/天气/知识库 mock 特征值均出现在回复中 |
| 2 | 多轮上下文 | 两轮探针"那上海呢？" + 无历史阴性对照（步骤 4） | 通过：第二轮答上海，无历史时答不出 |
| 3 | 会话可观察 | 会话查询端点（步骤 3） | 通过：user/assistant 双条落库，字段齐全 |
| 4 | 工具可观测 | 日志三通道 + metrics（步骤 5/6） | 通过：`[TOOL_CALL]`/`[TOOL_RESULT]`/`[TOOL_OBS]` 齐现，`agent.tool.call` 有计数 |
| 5 | 上下文护栏 | 窗口探针（步骤 4） | 通过：第 1 轮数字答不出（注入侧裁剪），存储侧保留全量 |

## 10. 总结

本篇让 Agent 从"只会说"升级为"能做事 + 有记忆"：

1. **工具定义**——`@Tool` + `@ToolParam` 注解定义方法，框架自动转成工具 Schema；record 返回实体让 LLM 转述更准；`/demo02/tools` 清单端点让定义立即接口可观察
2. **工具注册**——`ToolRegistry` 把配置的 `tool-bean-names` 解析为工具对象，执行器按"声明即边界"注入，Agent 与工具集解耦
3. **状态管理**——`SessionMessage`/`AgentSession` 自定义 record + 内存存储；Controller 三步链路（追加 user → 执行 → 持久化 assistant）保证流式体验不回退
4. **上下文注入**——历史按角色映射后注入 Prompt，多轮指代可解析；注入侧滑动窗口防历史膨胀，存储侧保留全量
5. **可观测性**——`ToolCallingManager` 装饰器（业务日志 + Micrometer 指标）与框架原生 Observation 钩子（标准 Span 语义）叠加，为调试、审计与后续 HITL 审批铺路

下一篇 [03-多Agent编排](03-多Agent编排.md) 将引入 Agent 间通信和并行编排——从单 Agent 跨越到多 Agent 协作。
