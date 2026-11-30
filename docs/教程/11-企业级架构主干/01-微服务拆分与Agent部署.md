# 微服务拆分与 Agent 部署
> **定位**：讲透 Agent 系统的微服务化拆分策略——哪些组件应该独立部署、服务间如何通信（同步 gRPC/REST vs 异步消息队列）、API 网关层设计、Spring Cloud 集成方案。读完这篇，你能设计出可独立扩展、可独立部署的 Agent 微服务架构。
>
> **读者画像**：已经理解管控分离架构（[00-管控分离架构](00-管控分离架构.md)），正在规划 Agent 系统的微服务部署方案，需要解决服务拆分粒度、通信协议选择、服务发现与治理等问题。
>
> **前置阅读**：[00-管控分离架构](00-管控分离架构.md)。


## 1. Agent 系统为什么需要微服务化

### 1.1 单体 Agent 服务的扩展瓶颈

在小型项目中，一个 Spring Boot 应用包含所有逻辑——ChatClient 配置、工具定义、RAG 检索、Embedding 计算、记忆存储——看起来简单直接。但当系统进入生产环境并开始增长后，以下问题会逐步浮现：

单体 Agent 服务的五类瓶颈（清单即拆分论证的起点）：

| 瓶颈 | 一句话表现 |
|------|-----------|
| 扩展不均匀 | LLM 调用密集但工具调用稀疏，无法单独扩展某个组件 |
| 部署耦合 | 工具定义改一行代码，整个 Agent 服务要重新部署 |
| 故障爆炸半径大 | 向量检索 OOM 导致整个 Agent 服务不可用 |
| 技术栈冲突 | 向量数据库驱动和 LLM SDK 版本依赖互相冲突 |
| 团队边界模糊 | AI/工具/RAG 团队在同一个代码库中互相干扰 |

为什么"必然如此"？根因是**不同组件有不同的扩展模式和生命周期**：

| 组件 | 资源特征 | 生命周期 |
|------|---------|---------|
| LLM 推理 | CPU 等待型：高并发、低 CPU | 随流量波动 |
| 向量检索 | IO 密集型：高内存、高磁盘 IO | 随知识库规模演进 |
| 工具执行 | 计算密集型：高 CPU、可长耗时 | 随工具集迭代 |
| Embedding | GPU/网络密集 | 需要独立扩展 |

资源画像四张脸、迭代节奏四个拍——塞进一个进程，扩缩容就只能"陪跑"：这就是拆微服务的全部论证。

核心矛盾在于：**Agent 系统的不同组件有完全不同的资源需求、扩展模式和变更频率**。把它们放在一个进程中，就会被迫用"最大公约数"来扩展——哪个组件最吃资源，整个服务就按那个标准来配资源。

### 1.2 微服务化的核心价值

| 价值维度 | 单体架构 | 微服务架构 |
|---------|---------|-----------|
| **独立扩展** | 整体复制 | 只扩展压力大的组件 |
| **独立部署** | 全量发布 | 只部署变更的服务 |
| **故障隔离** | 一处崩溃全部不可用 | 故障局限在单个服务 |
| **技术栈独立** | 统一技术栈 | 各服务选最合适的方案 |
| **团队自治** | 一个团队管全部 | 各团队负责自己的服务 |
| **渐进式重构** | 大爆炸式重写 | 逐个服务迁移 |


## 2. Agent 系统微服务拆分架构

### 2.1 全景架构图

全景架构按三条流向拆开。先看请求主路径——客户端到核心服务再到能力服务：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    WEB["Web 应用"] --> AGW["AI API Gateway<br/>路由/认证/限流/SSE代理"]
    MOB["移动端"] --> AGW
    API3["第三方 API"] --> AGW
    AGW --> AS["Agent Service<br/>推理编排/记忆管理"]
    AGW --> ORC["Orchestrator Service<br/>多 Agent 编排"]
    ORC --> AS
    AS --> LGW["LLM Gateway<br/>模型代理/凭据注入/Token 记录"]
    AS --> TS["Tool Service<br/>工具执行引擎"]
    AS --> RS["RAG Service<br/>向量检索/重排序"]
    EMB["Embedding Service<br/>向量化计算"]
```

再看数据落点——各服务把什么写进基础设施：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    LGW2["LLM Gateway"] --> DB[("PostgreSQL<br/>记忆/元数据")]
    RS2["RAG Service"] --> VDB[("Vector DB<br/>向量存储")]
    EMB2["Embedding Service"] --> VDB
    AS2["Agent Service"] --> CACHE[("Redis<br/>会话缓存")]
    TS2["Tool Service"] --> MQ["Message Queue<br/>异步通信"]
```

最后看治理旁路——三个治理组件对各服务的虚线支撑：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    REG["Service Registry<br/>服务注册与发现"] -.-> AS3["Agent Service"]
    REG -.-> TS3["Tool Service"]
    REG -.-> LGW3["LLM Gateway"]
    CFG["Config Server<br/>配置中心"] -.-> AS3
    MON["Monitor Service<br/>监控与告警"] -.-> AS3
```

三张图合看就是全景：请求主路径六服务各司其职（第一张），四类基础设施各接其主（第二张），治理三件套旁路支撑所有服务（第三张）——拆分的粒度就是"资源画像 + 迭代节奏"（§1.1 的根因表）。

### 2.2 各服务的职责定义

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 服务清单["Agent 系统核心微服务"]
        S1["Agent Service<br/>推理编排<br/>ChatClient + Advisor 链<br/>记忆管理 + 会话控制"]
        S2["Tool Service<br/>工具执行<br/>@Tool 方法托管<br/>权限校验 + 审计"]
        S3["LLM Gateway<br/>模型代理<br/>API Key 注入<br/>Token 计量 + 路由"]
        S4["RAG Service<br/>检索增强<br/>向量检索 + 重排序<br/>文档管理 ETL"]
        S5["Embedding Service<br/>向量化<br/>批量 Embedding<br/>模型适配"]
        S6["Orchestrator<br/>多 Agent 编排<br/>任务分解 + 流程控制"]
    end

    style 服务清单 fill:#e3f2fd
```

下面逐个说明每个服务的拆分理由和职责边界。


## 3. 各服务的拆分策略详解

### 3.1 Agent Service（推理编排服务）

**拆分理由**：Agent Service 是整个系统的"大脑"——它持有 ChatClient，管理对话流程，协调工具调用和检索。它的资源特征是**网络 IO 密集型**（等待 LLM 响应）而非计算密集型。

```java
// Spring AI 2.0.0
// Agent Service 的核心入口
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final ChatClient chatClient;
    private final ConversationService conversationService;

    public AgentController(ChatClient chatClient,
                           ConversationService conversationService) {
        this.chatClient = chatClient;
        this.conversationService = conversationService;
    }

    // 同步对话
    @PostMapping("/chat")
    public ChatResponse chat(@RequestBody ChatRequest request) {
        String conversationId = conversationService
                .getOrCreateConversation(request.sessionId());

        String response = chatClient.prompt()
                .user(request.message())
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content();

        return new ChatResponse(conversationId, response);
    }

    // SSE 流式对话——返回 Flux 支持流式输出
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@RequestBody ChatRequest request) {
        String conversationId = conversationService
                .getOrCreateConversation(request.sessionId());

        return chatClient.prompt()
                .user(request.message())
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .stream()
                .content()
                .map(chunk -> ServerSentEvent.<String>builder()
                        .data(chunk)
                        .event("token")
                        .build())
                .concatWith(Flux.just(
                        ServerSentEvent.<String>builder()
                                .event("done")
                                .data("[DONE]")
                                .build()
                ));
    }
}

public record ChatRequest(String sessionId, String message) {}
public record ChatResponse(String conversationId, String reply) {}
```

**这两个陌生符号是什么**——`.advisors(a -> a.param(...))` 是给 Advisor 传参的标准写法（2.0.0 实证）：

| 元素 | 签名 | 说明 |
|------|------|------|
| `ChatMemory.CONVERSATION_ID` | `static final String`，值 `"chat_memory_conversation_id"` | 记忆类 Advisor 约定的上下文键：值放会话 ID，Advisor 据此读写该会话历史 |
| `ChatClient.AdvisorSpec.param` | `AdvisorSpec param(String key, Object value)` | 链式给本次请求的 Advisor 上下文塞键值；另有 `params(Map)` 批量塞 |

**Agent Service 的扩展策略**：水平扩展。每个实例是无状态的（会话状态存储在 Redis 中），通过负载均衡分发请求。根据并发 LLM 调用数来决定实例数。

### 3.2 Tool Service（工具执行服务）

**拆分理由**：工具执行有独特的资源特征——有些工具是计算密集型（数据分析、文件解析），有些需要长时间等待外部 API（HTTP 调用），有些有严格的安全要求（数据库写入）。将工具执行从 Agent Service 中分离出来，可以让工具按需独立扩展。

```java
// Spring AI 2.0.0
// Tool Service 的 gRPC 接口定义（简化版 Java 实现）
@RestController
@RequestMapping("/api/tools")
public class ToolExecutionController {

    private final ToolRegistry toolRegistry;
    private final ToolAuditLogger auditLogger;

    public ToolExecutionController(ToolRegistry toolRegistry,
                                    ToolAuditLogger auditLogger) {
        this.toolRegistry = toolRegistry;
        this.auditLogger = auditLogger;
    }

    @PostMapping("/execute")
    public ToolExecResult execute(@RequestBody ToolExecRequest request,
                                        @RequestHeader("X-Agent-Id") String agentId,
                                        @RequestHeader("X-Request-Id") String requestId) {
        // 1. 查找工具定义
        ToolDefinition tool = toolRegistry.findTool(request.toolName())
                .orElseThrow(() -> new ToolNotFoundException(request.toolName()));

        // 2. 权限校验——检查 Agent 是否有权调用此工具
        if (!toolRegistry.hasPermission(agentId, request.toolName())) {
            auditLogger.logDenied(agentId, request.toolName(), requestId);
            throw new AccessDeniedException(
                    "Agent " + agentId + " cannot call " + request.toolName());
        }

        // 3. 记录审计日志（调用前）
        auditLogger.logInvocation(agentId, request.toolName(),
                request.arguments(), requestId);

        // 4. 执行工具
        long startTime = System.nanoTime();
        try {
            Object result = toolRegistry.execute(request.toolName(), request.arguments());
            long durationMs = (System.nanoTime() - startTime) / 1_000_000;

            // 5. 记录审计日志（调用后）
            auditLogger.logResult(agentId, request.toolName(),
                    result, durationMs, requestId, true);

            return new ToolExecResult(
                    ToolStatus.SUCCESS, result, null, durationMs);
        } catch (Exception e) {
            long durationMs = (System.nanoTime() - startTime) / 1_000_000;
            auditLogger.logResult(agentId, request.toolName(),
                    null, durationMs, requestId, false);
            return new ToolExecResult(
                    ToolStatus.FAILED, null, e.getMessage(), durationMs);
        }
    }
}

// 命名注意：这里有意用 ToolExecRequest/ToolExecResult——框架已有
// org.springframework.ai.model.tool.ToolExecutionResult（executeToolCalls 的返回接口），
// 1.x 的 ToolExecutionRequest 已删；同名会让读者 import 时撞类型
public record ToolExecRequest(
        String toolName,
        Map<String, Object> arguments
) {}

public record ToolExecResult(
        ToolStatus status,
        Object result,
        String error,
        long durationMs
) {}

public enum ToolStatus { SUCCESS, FAILED, TIMEOUT }
```

**关键设计**：Tool Service 是 Agent Service 的**远程工具提供者**。Agent Service 通过 HTTP/gRPC 调用 Tool Service，而不是在本地执行工具方法。这样做的好处是：

- 工具的版本更新不影响 Agent Service
- 不同工具可以部署在不同配置的机器上（如数据分析工具部署在高 CPU 机器）
- 工具执行有独立的安全边界和审计链路

### 3.3 LLM Gateway（LLM 网关服务）

**拆分理由**：LLM Gateway 是所有模型调用的唯一出口。它负责 API Key 管理、模型路由、Token 计量、请求缓存。将其独立部署可以统一安全策略和成本控制。

```java
// Spring AI 2.0.0
// LLM Gateway——统一模型调用代理
@RestController
@RequestMapping("/gateway/v1")
public class LLMGatewayController {

    private final ModelRouteService modelRouteService;
    private final CredentialService credentialService;
    private final TokenMeter tokenMeter;
    private final WebClient webClient;

    public LLMGatewayController(ModelRouteService modelRouteService,
                                 CredentialService credentialService,
                                 TokenMeter tokenMeter,
                                 WebClient webClient) {
        this.modelRouteService = modelRouteService;
        this.credentialService = credentialService;
        this.tokenMeter = tokenMeter;
        this.webClient = webClient;
    }

    // OpenAI 兼容格式（DeepSeek 等也使用此格式）
    @PostMapping("/chat/completions")
    public Mono<JsonNode> chatCompletion(
            @RequestBody ObjectNode body,
            @RequestHeader("X-Service-Id") String serviceId,
            @RequestHeader("X-Tenant-Id") String tenantId) {

        String requestedModel = body.get("model").asText();

        // 1. 模型路由：根据租户策略选择实际模型
        String actualModel = modelRouteService.resolveModel(
                requestedModel, tenantId, serviceId);

        // 2. 凭据获取
        String apiKey = credentialService.getApiKey(
                modelRouteService.getProvider(actualModel), serviceId);

        // 3. 替换请求中的模型名
        ObjectNode modifiedBody = body.deepCopy();
        modifiedBody.put("model", actualModel);

        // 4. 转发到真实 LLM API
        String endpoint = modelRouteService.getEndpoint(actualModel);
        return webClient.post()
                .uri(endpoint + "/v1/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .bodyValue(modifiedBody)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .doOnSuccess(resp -> {
                    // 5. 记录 Token 用量
                    JsonNode usage = resp.path("usage");
                    tokenMeter.record(TokenUsageRecord.builder()
                            .tenantId(tenantId)
                            .serviceId(serviceId)
                            .model(actualModel)
                            .promptTokens(usage.path("prompt_tokens").asInt())
                            .completionTokens(usage.path("completion_tokens").asInt())
                            .totalTokens(usage.path("total_tokens").asInt())
                            .timestamp(Instant.now())
                            .build());
                });
    }

    // 流式接口
    @PostMapping(value = "/chat/completions/stream",
                 produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatCompletionStream(
            @RequestBody JsonNode body,
            @RequestHeader("X-Service-Id") String serviceId) {

        String model = body.get("model").asText();
        String apiKey = credentialService.getApiKey(
                modelRouteService.getProvider(model), serviceId);
        String endpoint = modelRouteService.getEndpoint(model);

        return webClient.post()
                .uri(endpoint + "/v1/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .bodyValue(body)
                .retrieve()
                .bodyToFlux(String.class);
    }
}
```

### 3.4 RAG Service（检索增强服务）

**拆分理由**：向量检索是 IO 密集型操作，大量内存用于缓存向量索引。将其独立部署可以根据检索负载独立扩展，不影响 Agent Service。

```java
// Spring AI 2.0.0
// RAG Service——独立部署的检索增强服务
@RestController
@RequestMapping("/api/rag")
public class RagController {

    private final VectorStore vectorStore;
    private final EmbeddingService embeddingService;

    public RagController(VectorStore vectorStore,
                         EmbeddingService embeddingService) {
        this.vectorStore = vectorStore;
        this.embeddingService = embeddingService;
    }

    // 语义检索
    @PostMapping("/search")
    public List<SearchResult> search(@RequestBody SearchRequest request) {
        List<Document> docs = vectorStore.similaritySearch(
                org.springframework.ai.vectorstore.SearchRequest.builder()
                        .query(request.query())
                        .topK(request.topK())
                        .similarityThreshold(request.threshold())
                        .filterExpression(request.filter())
                        .build()
        );

        return docs.stream()
                .map(doc -> new SearchResult(
                        doc.getText(),
                        doc.getMetadata(),
                        doc.getScore()
                ))
                .toList();
    }

    // 文档摄入
    @PostMapping("/ingest")
    public IngestResult ingest(@RequestBody IngestRequest request) {
        List<Document> docs = request.documents().stream()
                .map(text -> Document.builder()
                        .text(text)
                        .metadata(request.metadata())
                        .build())
                .toList();

        vectorStore.add(docs);
        return new IngestResult(docs.size(), Instant.now());
    }
}

public record SearchResult(String content, Map<String, Object> metadata, double score) {}
```

**这张表回答「检索请求每个参数是什么、不设会怎样」**（`SearchRequest` 与其 builder 均 2.0.0 实证）：

| Builder 方法 | 签名 | 必填 | 默认 | 含义 |
|------|------|------|------|------|
| `query` | `query(String)` | 是 | 无 | 查询文本 |
| `topK` | `topK(int)` | 否 | `DEFAULT_TOP_K = 4` | 返回的最相似文档数 |
| `similarityThreshold` | `similarityThreshold(double)` | 否 | `0.0`（常量 `SIMILARITY_THRESHOLD_ACCEPT_ALL`） | 相似度下限，低于该分数的文档被过滤 |
| `filterExpression` | `filterExpression(String)` / `filterExpression(Filter.Expression)` | 否 | `null`（不过滤） | 元数据过滤表达式，字符串版内部解析为表达式对象 |
| `similarityThresholdAll` | `similarityThresholdAll()` | — | — | 阈值重置回 0.0 的便捷方法 |
| `build` | `SearchRequest build()` | — | — | 产出不可变请求；执行用 `vectorStore.similaritySearch(request)`，返回 `List<Document>`（检索不到时为空列表，不抛异常） |

> 需要基于已有请求派生时（如强制叠加租户过滤），用静态工厂 `SearchRequest.from(existing)` 复制后再改——用法见 06 篇 TenantGuardVectorStore。

### 3.5 Embedding Service（向量化服务）

**拆分理由**：Embedding 计算可能使用 GPU 或专用模型服务。将其独立可以按需部署在 GPU 机器上。

```java
// Spring AI 2.0.0
// Embedding Service——独立的向量化服务
@RestController
@RequestMapping("/api/embedding")
public class EmbeddingController {

    private final EmbeddingModel embeddingModel;

    public EmbeddingController(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    @PostMapping("/embed")
    public EmbeddingResponse embed(@RequestBody EmbeddingRequest request) {
        float[] vector = embeddingModel.embed(request.text());
        return new EmbeddingResponse(vector, vector.length);
    }

    @PostMapping("/embed/batch")
    public BatchEmbeddingResponse embedBatch(@RequestBody BatchEmbeddingRequest request) {
        List<float[]> vectors = embeddingModel.embed(request.texts());
        return new BatchEmbeddingResponse(vectors);
    }
}

public record EmbeddingRequest(String text) {}
public record EmbeddingResponse(float[] vector, int dimensions) {}
```

**`EmbeddingModel` 的 embed 家族**（2.0.0 实证）：

| 方法 | 签名 | 语义 |
|------|------|------|
| `embed(String)` | `float[] embed(String text)` | 单文本向量化（default），最常用 |
| `embed(List<String>)` | `List<float[]> embed(List<String> texts)` | 批量向量化（default）——内部按 BatchingStrategy 分批，吞吐远高于逐条调用 |
| `embed(Document)` | `float[] embed(Document doc)` | 抽取文档文本后向量化（唯一 abstract 方法，模型实现必须提供） |
| `dimensions()` | `int dimensions()` | 向量维度，建向量表/索引时定列宽 |


## 4. 服务间通信策略

### 4.1 同步 vs 异步的决策矩阵

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 通信选择["服务间通信策略选择"]
        SYNC["同步通信<br/>REST / gRPC"]
        ASYNC["异步通信<br/>Message Queue"]

        Q1{"需要实时返回<br/>结果给用户？"}
        Q1 -->|"是"| SYNC
        Q1 -->|"否"| ASYNC

        Q2{"调用耗时<br/>小于 3 秒？"}
        Q2 -->|"是"| SYNC
        Q2 -->|"否，可能数分钟"| ASYNC

        Q3{"调用方需要<br/>流式接收？"}
        Q3 -->|"是"| SSE
        Q3 -->|"否"| REST
    end

    style SYNC fill:#e3f2fd
    style ASYNC fill:#c8e6c9
```

| 通信场景 | 推荐方式 | 原因 |
|---------|---------|------|
| Agent Service → LLM Gateway | REST + SSE | 需要 HTTP 兼容性，流式返回 Token |
| Agent Service → Tool Service（同栈 Spring Boot，学习态/常见企业内网） | **声明式 HttpExchange** | 契约即接口、零手写客户端、复用 WebFlux 栈与观测——本体系跨包通信正道，正本见 [教程 28-HttpExchange声明式客户端/00-开篇：声明式HTTP客户端全景——接口即契约] |
| Agent Service → Tool Service（跨语言/超高吞吐/双向流） | gRPC | 低延迟、强类型、双向流——⚠️ 需在 pom.xml 添加 `grpc-spring-boot-starter`/`protobuf-maven-plugin` 等依赖（本体系 pom 未声明，下文代码为概念形态） |
| Agent Service → RAG Service | gRPC / REST | 低延迟检索 |
| Agent Service → Embedding Service | gRPC | 批量高效传输向量数据 |
| Orchestrator → Agent Service | gRPC | 编排指令需快速响应 |
| 长耗时工具（文件处理、批量分析）| 消息队列 | 异步解耦，避免超时 |
| Token 计量上报 | 消息队列 | 异步写入，不阻塞主流程 |
| 审计日志写入 | 消息队列 | 批量写入，降低数据库压力 |

### 4.2 gRPC 通信实现

> ⚠️ 本节为**概念代码**：gRPC 不在本体系 pom 依赖清单内（学习态走上面的 HttpExchange 正道即可），引入需在 pom.xml 添加 grpc 相关依赖与 protobuf 插件。这里保留形态讲解，供选型时对照。

Agent Service 与 Tool Service 之间的 gRPC 通信示例：

```protobuf
// tool-service.proto
syntax = "proto3";

package ai.platform.tool;

service ToolService {
  rpc ExecuteTool (ToolExecutionRequest) returns (ToolExecutionResponse);
  rpc ExecuteToolStream (ToolExecutionRequest) returns (stream ToolChunk);
  rpc ListTools (ListToolsRequest) returns (ListToolsResponse);
}

message ToolExecutionRequest {
  string tool_name = 1;
  map<string, string> arguments = 2;
  string agent_id = 3;
  string request_id = 4;
}

message ToolExecutionResponse {
  string status = 1;          // SUCCESS / FAILED / TIMEOUT
  string result_json = 2;     // 工具执行结果（JSON 格式）
  string error_message = 3;
  int64 duration_ms = 4;
}

message ToolChunk {
  string data = 1;
  bool is_final = 2;
}
```

```java
// Spring AI 2.0.0
// Agent Service 侧——通过 gRPC 调用远程工具服务
@Service
public class RemoteToolCallback implements ToolCallback {

    private final ToolServiceBlockingStub toolStub;
    private final String toolName;
    private final String description;
    private final String inputSchema;   // 入参 JSON Schema——由工具服务登记端点下发（builder 必填，见下）

    public RemoteToolCallback(ToolServiceBlockingStub toolStub,
                               String toolName, String description,
                               String inputSchema) {
        this.toolStub = toolStub;
        this.toolName = toolName;
        this.description = description;
        this.inputSchema = inputSchema;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder()
                .name(toolName)
                .description(description)
                .inputSchema(inputSchema)   // ★ 必填——Builder 对 inputSchema 有非空校验，
                                            // 缺它 build() 即抛 IllegalStateException: inputSchema cannot be null or empty
                .build();
    }

    @Override
    public String call(String toolInput) {
        // 解析工具输入参数
        Map<String, String> args = parseArguments(toolInput);

        ToolExecutionRequest request = ToolExecutionRequest.newBuilder()
                .setToolName(toolName)
                .putAllArguments(args)
                .setAgentId(ContextKeys.AGENT_ID.get())
                .setRequestId(UUID.randomUUID().toString())
                .build();

        ToolExecutionResponse response = toolStub.executeTool(request);

        if (!"SUCCESS".equals(response.getStatus())) {
            return "Tool execution failed: " + response.getErrorMessage();
        }

        return response.getResultJson();
    }

    private Map<String, String> parseArguments(String json) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> raw = mapper.readValue(json, Map.class);
            Map<String, String> result = new HashMap<>();
            raw.forEach((k, v) -> result.put(k, String.valueOf(v)));
            return result;
        } catch (Exception e) {
            return Map.of();
        }
    }
}
```

**把远程工具包成本地工具，靠的是这两个接口**（`org.springframework.ai.tool`，2.0.0 实证）：

**`ToolCallback`**——Spring AI 执行工具的统一回调接口，`RemoteToolCallback` 正是它的实现：

| 方法 | 签名 | 默认实现 | 语义 |
|------|------|---------|------|
| `getToolDefinition` | `ToolDefinition getToolDefinition()` | 无（必须实现） | 告诉 LLM 这个工具叫什么、干什么、入参 schema 是什么 |
| `call` | `String call(String toolInput)` | 无（必须实现） | 执行工具：入参是 LLM 生成的 JSON 字符串，返回值作为工具结果回传 LLM |
| `call` | `String call(String toolInput, ToolContext toolContext)` | default | 需要透传请求级上下文（traceId/租户）时的重载 |
| `getToolMetadata` | `ToolMetadata getToolMetadata()` | default | 附加元数据，一般不用覆盖 |

**`ToolDefinition`**——只读接口，三个访问器 `name()` / `description()` / `inputSchema()`；构建用 `ToolDefinition.builder()`（返回 `DefaultToolDefinition.Builder`）：

| Builder 方法 | 说明 |
|------|------|
| `name(String)` | 工具名会原样作为 `tools[].function.name` 发给 API——各供应商普遍校验 `^[a-zA-Z0-9_-]+$`，**禁止点号**，层级分隔一律用中划线 |
| `description(String)` | 给 LLM 看的功能描述，质量直接决定模型会不会选对工具 |
| `inputSchema(String)` | 入参 JSON Schema 字符串；注解式 `@Tool` 工具由框架自动生成，手写回调才需要自己给 |
| `build()` | 产出 ToolDefinition |

### 4.3 异步消息队列通信

对于不需要实时返回结果的场景，使用消息队列解耦：

```java
// Spring AI 2.0.0
// 异步工具执行——通过消息队列发送工具调用请求
@Service
public class AsyncToolDispatcher {

    private final RabbitTemplate rabbitTemplate;

    public AsyncToolDispatcher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    // 发送异步工具调用
    public String dispatchAsync(ToolExecRequest request) {
        String taskId = UUID.randomUUID().toString();

        // 发送到消息队列
        rabbitTemplate.convertAndSend(
                "tool.exchange",
                "tool.execute." + request.toolName(),
                new AsyncToolTask(taskId, request, Instant.now())
        );

        return taskId;  // 返回任务 ID，客户端可轮询结果
    }
}

// 异步工具结果消费者
@Component
public class AsyncToolResultConsumer {

    private final ResultStore resultStore;

    public AsyncToolResultConsumer(ResultStore resultStore) {
        this.resultStore = resultStore;
    }

    @RabbitListener(queues = "tool.result.queue")
    public void handleResult(AsyncToolResult result) {
        resultStore.save(result.taskId(), result);
    }
}

@RestController
@RequestMapping("/api/tools/async")
public class AsyncToolController {

    private final ResultStore resultStore;

    @GetMapping("/result/{taskId}")
    public AsyncToolResult getResult(@PathVariable String taskId) {
        return resultStore.get(taskId)
                .orElseThrow(() -> new TaskNotFoundException(taskId));
    }
}
```


## 5. API 网关层设计

### 5.1 AI API Gateway 的职责

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph GW["AI API Gateway"]
        direction TB
        AUTH["认证层<br/>JWT / API Key 验证"]
        RATE["限流层<br/>用户级 / 租户级 / 全局限流"]
        ROUTE["路由层<br/>按 Agent / 租户 / 权重路由"]
        SSE["SSE 代理层<br/>流式响应透传 / 断线重连"]
        LOG["日志层<br/>请求审计 / 调用追踪"]
    end

    CLIENT["Client"] --> AUTH
    AUTH --> RATE
    RATE --> ROUTE
    ROUTE --> SSE
    SSE --> LOG
    LOG --> AGENT["Agent Service"]

    style GW fill:#fff9c4
```

### 5.2 使用 Spring Cloud Gateway 实现

```java
// Spring AI 2.0.0 + Spring Cloud Gateway
// AI API Gateway 配置
@Configuration
public class AIGatewayConfiguration {

    @Bean
    public RouteLocator aiRoutes(RouteLocatorBuilder builder,
                                  TokenRateLimiter rateLimiter) {
        return builder.routes()
                // Agent 对话路由
                .route("agent-chat", r -> r
                        .path("/api/agent/**")
                        .filters(f -> f
                                .filter(rateLimiter)
                                .rewritePath("/api/agent/(?<segment>.*)",
                                        "/api/agent/${segment}")
                                .addRequestHeader("X-Gateway", "ai-gateway")
                        )
                        .uri("lb://agent-service"))

                // SSE 流式路由——需要特殊超时配置
                .route("agent-stream", r -> r
                        .path("/api/agent/chat/stream")
                        .and().header("Accept", "text/event-stream")
                        .filters(f -> f
                                .filter(rateLimiter)
                                .requestSize(1024L * 1024L)  // 限制请求体 1MB
                        )
                        .uri("lb://agent-service"))

                // LLM Gateway 路由
                .route("llm-gateway", r -> r
                        .path("/gateway/v1/**")
                        .filters(f -> f
                                .filter(rateLimiter)
                                .addRequestHeader("X-Internal-Call", "true")
                        )
                        .uri("lb://llm-gateway"))

                .build();
    }
}
```

```java
// Spring AI 2.0.0
// 自定义限流过滤器——基于 Redis 的令牌桶（响应式实现）
// WebFlux 铁律：EventLoop 上禁止阻塞调用，Redis 必须用 ReactiveRedisTemplate，
// 故用 ReactiveStringRedisTemplate（org.springframework.data.redis.core.ReactiveStringRedisTemplate）。
@Component
public class TokenRateLimiter implements GatewayFilter {

    private final ReactiveStringRedisTemplate redisTemplate;

    public TokenRateLimiter(ReactiveStringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange,
                              GatewayFilterChain chain) {
        String userId = exchange.getRequest().getHeaders()
                .getFirst("X-User-Id");

        if (userId == null) {
            return chain.filter(exchange);
        }

        String key = "rate_limit:" + userId;
        return redisTemplate.opsForValue().increment(key)
                .flatMap(current -> {
                    // 第一次请求，设置过期时间（1 分钟）
                    if (current == 1) {
                        return redisTemplate.expire(key, Duration.ofMinutes(1))
                                .thenReturn(current);
                    }
                    return Mono.just(current);
                })
                .flatMap(current -> {
                    int limit = 60;  // 每分钟 60 次请求
                    if (current > limit) {
                        exchange.getResponse()
                                .setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                        return exchange.getResponse().setComplete();
                    }
                    return chain.filter(exchange);
                });
    }
}
```


## 6. Spring Cloud 集成

### 6.1 服务注册与发现

```yaml
# application.yml — Agent Service 配置
spring:
  application:
    name: agent-service
  cloud:
    nacos:
      discovery:
        server-addr: ${NACOS_HOST:nacos}:8848
        namespace: ai-platform
        group: AGENT_GROUP
        metadata:
          service-type: agent
          supported-models: deepseek-chat,deepseek-reasoner
          max-concurrent: 100

# application.yml — LLM Gateway 配置
server:
  port: 8090
spring:
  application:
    name: llm-gateway
  cloud:
    nacos:
      discovery:
        server-addr: ${NACOS_HOST:nacos}:8848
        namespace: ai-platform
        metadata:
          service-type: llm-gateway
```

```java
// Spring AI 2.0.0
// 使用 OpenFeign 声明式调用其他微服务
@FeignClient(name = "tool-service", path = "/api/tools")
public interface ToolServiceClient {

    @PostMapping("/execute")
    ToolExecResult execute(@RequestBody ToolExecRequest request);

    @GetMapping("/list")
    List<ToolDefinition> listTools();
}

@FeignClient(name = "rag-service", path = "/api/rag")
public interface RagServiceClient {

    @PostMapping("/search")
    List<SearchResult> search(@RequestBody SearchRequest request);
}

@FeignClient(name = "llm-gateway", path = "/gateway/v1")
public interface LLMGatewayClient {

    @PostMapping("/chat/completions")
    Mono<JsonNode> chatCompletion(@RequestBody JsonNode body);
}
```

### 6.2 配置中心

```java
// Spring AI 2.0.0
// 从 Nacos 配置中心动态加载 Agent 配置
@RefreshScope
@Component
@ConfigurationProperties(prefix = "agent.config")
public class AgentConfig {

    private String systemPrompt;
    private String preferredModel;
    private List<String> enabledTools;
    private int maxConversationTurns;
    private double temperature;
    private int maxTokens;

    // getters and setters...
}

// application.yml
spring:
  cloud:
    nacos:
      config:
        server-addr: ${NACOS_HOST:nacos}:8848
        namespace: ai-platform
        group: AGENT_CONFIG
        file-extension: yaml
        refresh-enabled: true  # 支持配置热更新
```

### 6.3 熔断与降级

```java
// Spring AI 2.0.0 + Resilience4j
// LLM 调用的熔断降级——当 LLM Gateway 连续超时时自动降级
@Service
public class ResilientLLMClient {

    private final LLMGatewayClient llmGateway;
    private final ChatModel fallbackLocalModel;  // 本地降级模型

    public ResilientLLMClient(LLMGatewayClient llmGateway,
                               ChatModel fallbackLocalModel) {
        this.llmGateway = llmGateway;
        this.fallbackLocalModel = fallbackLocalModel;
    }

    @CircuitBreaker(name = "llm-gateway", fallbackMethod = "fallback")
    @TimeLimiter(name = "llm-gateway")
    public Mono<String> callLLM(ChatRequest request) {
        return llmGateway.chatCompletion(buildBody(request))
                .map(this::extractContent)
                .timeout(Duration.ofSeconds(30));
    }

    // 熔断降级方法——使用本地模型或缓存回复
    private Mono<String> fallback(ChatRequest request, Exception e) {
        // 降级策略 1：使用本地小模型
        return Mono.fromCallable(() ->
                fallbackLocalModel.call(buildPrompt(request)).getResult().getOutput().getText()
        ).onErrorResume(e2 ->
                // 降级策略 2：返回预设回复
                Mono.just("系统繁忙，请稍后重试。您的请求已排队。")
        );
    }

    private JsonNode buildBody(ChatRequest request) {
        // 构造 LLM Gateway 请求体
        return new ObjectMapper().createObjectNode()
                .put("model", request.model())
                .put("messages", request.message());
    }

    private String extractContent(JsonNode response) {
        return response.path("choices").get(0)
                .path("message").path("content").asText();
    }

    private org.springframework.ai.chat.prompt.Prompt buildPrompt(ChatRequest request) {
        return new org.springframework.ai.chat.prompt.Prompt(request.message());
    }
}
```

### 6.4 链路追踪

```yaml
# 所有微服务的统一追踪配置
management:
  tracing:
    sampling:
      probability: 1.0  # 100% 采样率（生产环境降低到 0.1）
  zipkin:
    tracing:
      endpoint: ${ZIPKIN_ENDPOINT:http://zipkin:9411}/api/v2/spans

  # OpenTelemetry 配置
  opentelemetry:
    resource-attributes:
      service.namespace: ai-platform
```


## 7. 部署拓扑

### 7.1 Kubernetes 部署拓扑

K8s 部署拓扑按 Namespace 拆开看。先看 AI 平台 Namespace——各服务的副本规划：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    AGW["AI Gateway<br/>replicas: 3"]
    AS1["Agent Service<br/>replicas: 5"]
    AS2["Agent Service 扩展策略<br/>HPA: CPU > 70% 自动扩展"]
    TS["Tool Service<br/>replicas: 4"]
    LGW["LLM Gateway<br/>replicas: 3"]
    RS["RAG Service<br/>replicas: 3"]
    EMB["Embedding Service<br/>replicas: 2"]
```

副本数对应 §1.1 的资源画像：调用最密的 Agent Service 给 5 副本 + HPA，Embedding 最轻给 2。

再看请求链路怎么穿过这些 Namespace：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    ING["前端网关 Namespace：<br/>Ingress Controller"] --> AGW2["AI Gateway"]
    AGW2 --> AS3["Agent Service"]
    AS3 --> LGW3["LLM Gateway"]
    AS3 --> TS3["Tool Service"]
    AS3 --> RS3["RAG Service"]
```

最后看治理与数据层 Namespace——旁路支撑与落点：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    NACOS["治理 Namespace：Nacos<br/>服务注册 + 配置中心"]
    MONI["治理 Namespace：监控服务<br/>Prometheus + Grafana"]
    PG[("数据层：PostgreSQL")]
    VDB[("数据层：Milvus")]
    REDIS[("数据层：Redis")]
    MQ["数据层：RabbitMQ"]
    RS4["RAG Service"] --> VDB
    EMB2b["Embedding Service"] --> VDB
    AS4["Agent Service"] --> REDIS
    TS4["Tool Service"] --> MQ
    LGW4["LLM Gateway"] --> PG
```

三张图合看：Namespace 是 K8s 上的"管控分离"——AI 平台独占扩缩自由（第一张），请求链路按依赖穿行（第二张），治理与数据各归其位（第三张）。

### 7.2 水平自动扩展（HPA）策略

```yaml
# Agent Service HPA 配置
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: agent-service-hpa
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: agent-service
  minReplicas: 3
  maxReplicas: 20
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 60  # CPU 使用率超过 60% 扩展
    - type: Pods
      pods:
        metric:
          name: active_conversations  # 自定义指标：活跃对话数
        target:
          type: AverageValue
          averageValue: "50"  # 每个 Pod 处理 50 个对话时扩展
```

| 服务 | 最小副本 | 最大副本 | 扩展指标 | 扩展阈值 |
|------|---------|---------|---------|---------|
| Agent Service | 3 | 20 | CPU + 活跃对话数 | CPU > 60% 或 对话 > 50/Pod |
| Tool Service | 2 | 10 | 请求队列长度 | 队列 > 20 |
| LLM Gateway | 3 | 10 | QPS | QPS > 500/Pod |
| RAG Service | 2 | 8 | 检索延迟 | P95 > 500ms |
| Embedding Service | 1 | 4 | 批量请求积压 | 积压 > 100 |


## 8. 服务拆分粒度的决策原则

### 8.1 拆还是不拆？

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["一个 Agent 功能"] --> Q1{"变更频率与<br/>核心 Agent 不同？"}
    Q1 -->|"是"| Q2
    Q1 -->|"否"| Q3{"资源需求<br/>与核心不同？"}
    Q3 -->|"是"| Q2
    Q3 -->|"否"| Q4{"需要独立<br/>安全边界？"}
    Q4 -->|"是"| Q2
    Q4 -->|"否"| Q5{"团队归属<br/>不同？"}
    Q5 -->|"是"| Q2
    Q5 -->|"否"| KEEP["保持在一起<br/>不拆分"]
    Q2{"拆分后通信开销<br/>可接受？"} -->|"是"| SPLIT["独立部署"]
    Q2 -->|"否，延迟敏感"| KEEP

    style SPLIT fill:#c8e6c9
    style KEEP fill:#e3f2fd
```

### 8.2 常见拆分错误

| 错误 | 后果 | 正确做法 |
|------|------|---------|
| 按每个工具拆分 | 服务数量爆炸，运维成本极高 | 按工具类别聚合（查询类/写入类/分析类） |
| Agent 和 LLM Gateway 不分离 | 模型路由变更需要重启 Agent | 独立部署，解耦生命周期 |
| RAG 和 Embedding 混在一起 | 向量索引内存挤占 Embedding 计算资源 | 分开部署，独立扩展 |
| 过度使用异步消息 | 简单调用变成复杂的回调链 | 实时调用用 gRPC，仅长耗时用消息队列 |
| 忽略 SSE 透传 | 网关层截断流式响应 | 网关配置正确的 SSE 代理 |


## 9. 企业级应用场景

> **本节做什么**：前文讲透了 Agent 系统怎么拆——六服务职责（§2/§3）、同步/异步通信选型（§4）、API 网关五层（§5）、拆分判据（§8）；本节把这些拆分形态装进真实企业的业务现场——每个行业"什么需求逼着拆、卡在哪、本篇哪个形态接住"，并用 demo 把核心四件（工具服务安全边界 / LLM Gateway 五步链 / 声明式客户端 / 远程工具桥）跑出真实输出。与 §10「适用/不适用」的分工：那边是选型判断题（拆或不拆），本节是行业现场题（决定拆了之后怎么落地）。

### 9.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么需求逼着拆 | 卡点：为什么单体/常规做不到 | 落点：本篇哪个形态接住 |
|---|---|---|---|
| 企业 AI 中台·多团队共用模型 | 三条业务线各自调 LLM，Key 散落各服务、成本算不清 | Key 全员可见，轮换要挨个发版；没有统一计量出口 | LLM Gateway 五步链（路由/凭据/换名/转发/计量）§3.3 |
| 企业 AI 中台·工具集中托管 | 十几个 Agent 都要调"查流水/写库"，工具改一处全员重发 | 工具函数散在各 Agent 进程，权限口径各写各的 | Tool Service execute 四步 + 注册表 §3.2 |
| 金融/政企合规·高危工具 | Agent 能发起数据库写操作，合规要求"谁调的、拒了什么"全程可查 | 进程内调用没有天然审计缝，事后补日志对不上 | 权限白名单 + 审计链 + X-Agent-Id/X-Request-Id 请求头 §3.2 |
| 政企信创·数据不出域 | 敏感语料不能发外部模型 API，要切本地 vLLM | 推理调用写死在业务代码里，换供应商等于重发全部服务 | LLM Gateway 独立部署，endpoint 指向本地端点 §3.3 |
| 电商大促·客服洪峰 | 大促客服 Agent 流量涨 10 倍，导购 Agent 平稳如常 | 单体只能整体扩容，平稳组件被迫"陪跑" | 按服务独立扩缩：Agent Service 5 副本 + HPA §7.2 |
| 电商导购·检索洪峰 | 大促问答检索 QPS 暴涨，向量索引高内存组件被混部拖累 | 扩检索 = 连推理一起扩，资源错配 | RAG Service 独立扩展（检索延迟阈值）§3.4/§7.2 |
| SaaS 多租户·租户级模型策略 | 大客户要求 reasoner 级模型，免费户只用 chat | 模型选择写死在业务代码，改策略要全量发版 | 网关按 X-Tenant-Id 路由 §3.3（租户治理见 [教程 11-企业级架构主干/07-多租户隔离与资源治理]） |
| SaaS 计费·按量结算 | 平台按租户 Token 用量月结，对账要对得上 | 计量散落各业务日志，数字永远凑不平 | LLM Gateway 统一计量出口 §3.3（计量细则见 [教程 11-企业级架构主干/08-成本治理与Token计量]） |
| 制造/边缘·GPU 错峰 | Embedding 要 GPU、推理是 CPU 等待型，混部互相拖 | GPU 机器跑推理空等——资源画像完全不同（§1.1 根因表） | Embedding Service 独立部署 GPU 机器 §3.5 |
| 媒体/律所·长文档批处理 | 一次审 128 页合同，HTTP 同步调用必超时 | 同步通道被"调用耗时小于 3 秒？"一票否决（§4.1 决策矩阵） | 异步化：taskId 即回 + 轮询取结果 §4.3 |
| 跨语言团队·Java+Python | 算法组 Python 工具、业务组 Java Agent，类型对不上 | 直连 import 不可能，手写 HTTP 客户端来回改 | 强类型 gRPC（§4.2）或 HTTP 契约 @HttpExchange（§4.1） |
| 开放平台·第三方接入 | 外部开发者直调 Agent API，滥刷单服务难拦 | 限流散在业务代码里口径不一 | AI API Gateway 限流层（计数超限 429）§5.2 |
| 内容平台·流式体验 | Token 流经多层网关，流式变"卡半天一次性吐完" | 网关默认缓冲响应体，截断 SSE | SSE 代理层 §5.1（连接管理深聊见 [教程 11-企业级架构主干/05-多页面流式响应与会话管理]） |
| 全行业通用·拆分犹豫症 | 每个功能都想拆成微服务，服务数爆炸运维不起 | 缺"拆/不拆"的判据，拆分变成跟风 | §8.1 决策树四问 + §8.2 常见错误表 |
| 创业早期·MVP 验证 | 想一步到位上微服务架构 | 拆分收益小于运维成本，迭代被部署拖慢 | §10 不适用场景：单体先行，过 §8.1 判据再拆 |

### 9.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程——工具服务（场景一）是地基，场景三/四的调用都会路过它的权限校验；全部场景**零真实 LLM 调用**（场景二的"模型上游"由桩上游扮演），照抄即可跑出全部输出（端口随机分配，见启动日志 `Netty started on port <端口>`）。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test110`、启动类 `ApplicationTest110`、路由前缀 `/test110/**`、profile 名与配置文件名 `application-test110.yaml` 逐字一致；工程号本身可以换（本篇 = **test110**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port <端口>` 后，把下面 curl 里的 `<端口>` 换成这个数字（同一台机器可同时跑多个 demo 工程，互不抢端口）。

骨架目录树（六个场景共用这一个工程，骨架在场景一建好）：

```text
src/main/java/test/test110/
├── ApplicationTest110.java                  # 启动类：挂 profile test110（场景一给出全文）
├── client/
│   └── ToolServiceClient.java               # 场景三：@HttpExchange 工具服务契约接口
├── config/
│   └── HttpExchangeClientConfig.java        # 场景三：契约接口 -> 代理 Bean 装配
├── controller/
│   ├── ToolExecutionController.java         # 场景一：工具服务（权限校验 + 审计链）
│   ├── MiniGatewayController.java           # 场景二：LLM Gateway（路由+凭据+计量）
│   ├── StubUpstreamProviderController.java  # 场景二：桩上游（扮演 OpenAI 兼容供应商）
│   ├── DeclarativeCallController.java       # 场景三：声明式调用入口
│   ├── RemoteToolBridgeController.java      # 场景四：远程工具包成本地 ToolCallback
│   ├── AsyncToolController.java             # 场景五：长耗时工具异步化（taskId+轮询）
│   └── LimitedEchoController.java           # 场景六：被限流端点（对照用）
└── filter/
    └── DemoRateLimitFilter.java             # 场景六：限流过滤器（内存固定窗口）
src/main/resources/
└── application-test110.yaml                 # profile 配置（场景一给出全文）
```

**场景一：金融/政企·工具服务独立安全边界——权限白名单 + 审计链**

- **业务现场**：金融机构把"查询交易流水（sql-query）"和"写交易数据库（db-write）"做成远程工具服务，由多个 Agent 调用；合规部门要求每个调用"谁调的、调了什么、拒了什么"全程有账可查。
- **痛点**：工具函数散在各 Agent 进程里时，权限口径各写各的、审计靠事后补——一条 DENIED 记录都拿不出来；而且改一个工具函数，所有 Agent 服务跟着重新部署。
- **落点**：§3.2 的 Tool Service 形态——工具集中托管 + execute 端点四步（查定义→权限校验→审计→执行），调用方必须携带 `X-Agent-Id`/`X-Request-Id` 两个请求头当审计锚点。

**骨架两件套（先建好，后面五个场景直接加类）**——启动类全文：

```java
// test/test110/ApplicationTest110.java —— 启动类：profile 与配置文件名逐字自洽
package test.test110;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11 夹 01 篇·企业级场景基础 demo
 * 场景一 工具服务安全边界 / 场景二 LLM Gateway 统一出口 / 场景三 声明式客户端
 * 场景四 远程工具包成本地 ToolCallback / 场景五 长耗时工具异步化 / 场景六 网关限流
 */
@SpringBootApplication
public class ApplicationTest110 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest110.class);
        application.setAdditionalProfiles("test110");   // 挂上 application-test110.yaml
        application.run(args);
    }
}
```
`src/main/resources/application-test110.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 WebFlux 就能启动；不带这些依赖的极简工程排除项不生效也无害）：


```yaml
server:
  port: 0
spring:
  autoconfigure:
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

场景一 controller 全文：

```java
// test/test110/controller/ToolExecutionController.java —— 场景一：工具服务（权限校验+审计链），新文件照抄即用
package test.test110.controller;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiFunction;

/**
 * 场景一:工具集中托管——execute 四步(查定义 -> 权限校验 -> 审计 -> 执行),§3.2 形态
 * 学习态:注册表/审计链都在内存;生产态:审计落库或发消息队列(§4.1 通信表)
 */
@RestController
@RequestMapping("/test110/tools")
public class ToolExecutionController {

    /** 工具条目:描述 + 执行体 + 允许调用的 Agent 白名单(真实场景 = ToolRegistry 启动登记) */
    private record ToolEntry(String description,
                             BiFunction<String, Map<String, Object>, String> executor,
                             Set<String> allowedAgents) {}

    /** 工具注册表:两条工具,db-write 对所有 Agent 关闭(高危工具零放权) */
    private final Map<String, ToolEntry> registry = new ConcurrentHashMap<>(Map.of(
            "sql-query", new ToolEntry("查询交易流水(只读)",
                    (agent, args) -> "[sql-query] 查到 3 条流水",
                    Set.of("fin-analyst", "auditor")),
            "db-write", new ToolEntry("写交易数据库(高危)",
                    (agent, args) -> "[db-write] 已写入",
                    Set.of())));

    /** 审计链:谁在何时调了什么、成功还是被拒(真实场景落库/发 MQ,见 §4.1) */
    private record AuditEntry(String time, String agentId, String tool, String outcome, long durationMs) {}
    private final ConcurrentLinkedQueue<AuditEntry> auditTrail = new ConcurrentLinkedQueue<>();

    /** 工具执行端点:X-Agent-Id/X-Request-Id 由调用方(Agent 服务)携带——跨服务审计的锚点 */
    @PostMapping("/execute")
    public String execute(@RequestBody Map<String, Object> body,
                          @RequestHeader("X-Agent-Id") String agentId,
                          @RequestHeader("X-Request-Id") String requestId) {
        String toolName = String.valueOf(body.get("toolName"));
        ToolEntry tool = registry.get(toolName);
        if (tool == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "tool not found: " + toolName);
        }
        // 1. 权限校验:不在白名单一律拒绝并记 DENIED——合规的"拒了什么"就在这
        if (!tool.allowedAgents().contains(agentId)) {
            auditTrail.add(new AuditEntry(Instant.now().toString(), agentId, toolName, "DENIED", 0));
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Agent " + agentId + " cannot call " + toolName);
        }
        // 2. 审计(调用前):先记账再执行——即使执行挂了,调用事实已在案
        auditTrail.add(new AuditEntry(Instant.now().toString(), agentId, toolName, "INVOKED", 0));
        // 3. 执行 + 4. 审计(调用后):记 SUCCESS 与耗时
        long start = System.nanoTime();
        String result = tool.executor().apply(agentId, body);
        long durationMs = (System.nanoTime() - start) / 1_000_000;
        auditTrail.add(new AuditEntry(Instant.now().toString(), agentId, toolName, "SUCCESS", durationMs));
        return result + "(requestId=" + requestId + ")";
    }

    /** 审计查询端点:运维/合规随时拉全量账本(§3.2"审计日志(调用前+调用后)"的可见出口) */
    @GetMapping("/audit")
    public List<AuditEntry> audit() {
        return new ArrayList<>(auditTrail);
    }
}
```

✅ **跑一下**：

```bash
# 1) 有权限的调用（fin-analyst 在 sql-query 白名单里）
curl -s -X POST http://localhost:<端口>/test110/tools/execute \
  -H "Content-Type: application/json" -H "X-Agent-Id: fin-analyst" -H "X-Request-Id: req-001" \
  -d '{"toolName":"sql-query","arguments":{"account":"A-1001"}}'
# 2) 无权限的调用（db-write 白名单为空——高危工具零放权）
curl -s -w '\nHTTP_STATUS=%{http_code}\n' -X POST http://localhost:<端口>/test110/tools/execute \
  -H "Content-Type: application/json" -H "X-Agent-Id: fin-analyst" -H "X-Request-Id: req-002" \
  -d '{"toolName":"db-write","arguments":{}}'
# 3) 拉全量审计账本
curl -s http://localhost:<端口>/test110/tools/audit
```

调用 1 预期输出（白名单放行，结果带调用方的 requestId 回执）：

```
[sql-query] 查到 3 条流水(requestId=req-001)
```

调用 2 预期输出（403 拒绝；`timestamp`/`requestId` 每次不同，以实测为准——注意 Boot 默认**不在响应体里**返回拒绝原因，权威记录是审计链里的 DENIED 条目，合规系统以账本为准）：

```
{"timestamp":"2026-11-14T14:12:41.191Z","path":"/test110/tools/execute","status":403,"error":"Forbidden","requestId":"1fe311cf-2"}
HTTP_STATUS=403
```

调用 3 预期输出（一单 INVOKED→SUCCESS 两条 + 一条 DENIED；time 每次不同，以实测为准）：

```
[{"time":"2026-11-14T14:12:41.172883Z","agentId":"fin-analyst","tool":"sql-query","outcome":"INVOKED","durationMs":0},{"time":"2026-11-14T14:12:41.172964Z","agentId":"fin-analyst","tool":"sql-query","outcome":"SUCCESS","durationMs":0},{"time":"2026-11-14T14:12:41.187069Z","agentId":"fin-analyst","tool":"db-write","outcome":"DENIED","durationMs":0}]
```

审计三条对齐 §3.2 的"调用前记录 + 调用后记录"分工：INVOKED 先于执行落账（执行挂了调用事实也在案）、SUCCESS 带耗时、DENIED 是权限层的产出。失败排查：调用 1 拿到 400 → 两个请求头少带了一个——`X-Agent-Id`/`X-Request-Id` 是审计锚点，缺一不可。

**场景二：多团队企业 AI 中台·LLM Gateway 统一出口——五步链跑通**

- **业务现场**：企业接了 DeepSeek 等供应商、三个业务线共用；要求业务服务永不接触 API Key、每笔调用按租户记账，大客户自动用更强模型。
- **痛点**：Key 散在业务服务里，轮换要挨个发版；没有统一计量出口，月底成本归因永远凑不平。
- **落点**：§3.3 五步链——路由→凭据→换名→转发→计量；学习态的"供应商"由桩上游扮演（OpenAI 兼容报文），零真实 LLM 调用。

**流程长什么样**（先看全貌再抄代码）：一张图把五步链和一个租户路由案例串起来——注意 ③ 换名发生在转发**之前**，所以桩上游回显的 model 是路由后的名。

```mermaid
sequenceDiagram
    autonumber
    participant U as 业务服务<br/>(curl)
    participant G as MiniGatewayController<br/>LLM Gateway
    participant P as StubUpstreamProviderController<br/>桩上游
    participant M as metering 计量队列

    U->>G: POST /test110/gateway/v1/chat/completions<br/>X-Tenant-Id: vip / body.model: deepseek-chat
    Note over G: ① 路由：vip + deepseek-chat<br/>解析为 deepseek-reasoner<br/>② 凭据：取 Key 占位符<br/>③ deepCopy 换 model 名
    G->>P: ④ 转发（Bearer 占位符 Key / model=deepseek-reasoner）
    P-->>G: 200·usage 12/31/43<br/>model 回显 deepseek-reasoner
    G->>M: ⑤ 记账：tenant=vip·service=contract-bot<br/>model=deepseek-reasoner·total=43
    G-->>U: 200 原样返回（model 已是 deepseek-reasoner）
    Note over G,P: Key 与供应商端点全程不出网关——<br/>业务服务只见统一入口，换供应商零感知
```

读图抓两个点：① **Key 与真实端点全程不出网关**——业务服务只见统一入口，换供应商零感知（信创切本地 vLLM 就是改 endpoints 表一行）；② **⑤ 计量以响应里的 usage 为准**——不是按请求估算，这是 §3.3"Token 记录"落地的最小闭环。

桩上游全文（扮演 OpenAI 兼容供应商——回显收到的 model，证明"网关改过名"真的发生了；JSON 组装用 **Jackson 3**（`tools.jackson`，Boot 4.1 默认 JSON 栈））：

```java
// test/test110/controller/StubUpstreamProviderController.java —— 场景二：桩上游，新文件照抄即用
package test.test110.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 场景二:桩上游——扮演 OpenAI 兼容供应商(DeepSeek/本地 vLLM 都是这一种报文格式)
 * 回显收到的 model 字段,证明"网关改过名"这件事真的发生了;usage 为固定值,计量断言可用
 */
@RestController
@RequestMapping("/test110/stub-provider")
public class StubUpstreamProviderController {

    // Jackson 3(Boot 4.1 默认 JSON 栈):只用来组装响应报文
    private final ObjectMapper mapper = new ObjectMapper();

    @PostMapping("/v1/chat/completions")
    public JsonNode completions(@RequestBody JsonNode body) {
        String receivedModel = body.path("model").asText();

        ObjectNode resp = mapper.createObjectNode();
        resp.put("id", "chatcmpl-stub-001");
        resp.put("object", "chat.completion");
        resp.put("model", receivedModel);   // 回显:网关发来什么模型名,这里就是什么

        ObjectNode choice = resp.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("message")
                .put("role", "assistant")
                .put("content", "[桩上游] 收到模型=" + receivedModel);
        choice.put("finish_reason", "stop");

        ObjectNode usage = resp.putObject("usage");
        usage.put("prompt_tokens", 12);
        usage.put("completion_tokens", 31);
        usage.put("total_tokens", 43);
        return resp;
    }
}
```

MiniGatewayController 全文（§3.3 五步链的最小件）：

```java
// test/test110/controller/MiniGatewayController.java —— 场景二：LLM Gateway 五步链，新文件照抄即用
package test.test110.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 场景二:LLM Gateway——所有模型调用的唯一出口,§3.3 五步链:
 * 路由(resolveModel)-> 凭据(getApiKey)-> 换名(put "model")-> 转发(webClient)-> 计量(tokenMeter)
 * 业务服务全程只见网关,API Key 与真实 endpoint 永不出网关
 */
@RestController
@RequestMapping("/test110/gateway")
public class MiniGatewayController {

    private final WebClient webClient = WebClient.create("http://localhost:<端口>");

    /** 模型路由表:租户策略决定实际模型(vip 租户请求 deepseek-chat 自动升级 reasoner) */
    private final Map<String, String> routeByTenant = Map.of(
            "free:deepseek-chat", "deepseek-chat",
            "vip:deepseek-chat", "deepseek-reasoner");

    /** 模型 -> 供应商(真实场景 = modelRouteService.getProvider,§3.3 第 2 步) */
    private final Map<String, String> providerByModel = Map.of(
            "deepseek-chat", "deepseek",
            "deepseek-reasoner", "deepseek");

    /** 凭据托管:Key 以环境变量占位符形态存于网关,业务服务永远拿不到 */
    private final Map<String, String> credentials = Map.of(
            "deepseek", "${DEEPSEEK_API_KEY}");

    /** 供应商端点(学习态都指向本进程桩上游;生产态 = https://api.deepseek.com 等) */
    private final Map<String, String> endpoints = Map.of(
            "deepseek", "/test110/stub-provider");

    /** 计量账本:每笔调用一条(真实场景 = TokenMeter 落库/发 MQ,详见 08-成本治理与Token计量) */
    private record UsageRecord(String time, String tenantId, String serviceId, String model,
                               int promptTokens, int completionTokens, int totalTokens) {}
    private final ConcurrentLinkedQueue<UsageRecord> metering = new ConcurrentLinkedQueue<>();

    /** OpenAI 兼容入口:请求头带租户与服务标识——路由与计量都靠它们 */
    @PostMapping("/v1/chat/completions")
    public Mono<JsonNode> chatCompletion(@RequestBody ObjectNode body,
                                         @RequestHeader("X-Tenant-Id") String tenantId,
                                         @RequestHeader("X-Service-Id") String serviceId) {
        // 1. 模型路由:按租户策略解析实际模型(策略未配置时按请求原样放行)
        String requestedModel = body.get("model").asText();
        String actualModel = routeByTenant.getOrDefault(tenantId + ":" + requestedModel, requestedModel);
        // 2. 凭据获取:网关内注入,拿 Key 的只有网关
        String provider = providerByModel.getOrDefault(actualModel, "deepseek");
        String apiKey = credentials.get(provider);
        // 3. 替换请求体里的模型名:deepCopy 保原请求不被改(§3.3 同款写法)
        ObjectNode modifiedBody = body.deepCopy();
        modifiedBody.put("model", actualModel);
        // 4. 转发 + 5. 计量:成功响应里抽 usage 记账
        return webClient.post()
                .uri(endpoints.get(provider) + "/v1/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .bodyValue(modifiedBody)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .doOnNext(resp -> {
                    JsonNode usage = resp.path("usage");
                    metering.add(new UsageRecord(Instant.now().toString(), tenantId, serviceId,
                            actualModel,
                            usage.path("prompt_tokens").asInt(),
                            usage.path("completion_tokens").asInt(),
                            usage.path("total_tokens").asInt()));
                });
    }

    /** 计量查询端点:成本归因的可见出口 */
    @GetMapping("/metering")
    public List<UsageRecord> metering() {
        return new ArrayList<>(metering);
    }
}
```

✅ **跑一下**：

```bash
# vip 租户：请求 deepseek-chat，路由策略升级为 deepseek-reasoner
curl -s -X POST http://localhost:<端口>/test110/gateway/v1/chat/completions \
  -H "Content-Type: application/json" -H "X-Tenant-Id: vip" -H "X-Service-Id: contract-bot" \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"审阅这份合同"}]}'
# 查计量账本
curl -s http://localhost:<端口>/test110/gateway/metering
```

预期输出（vip 请求 chat 拿到 reasoner——响应与桩上游回显一致，计量按**实际模型**入账）：

```json
{"id":"chatcmpl-stub-001","object":"chat.completion","model":"deepseek-reasoner","choices":[{"index":0,"message":{"role":"assistant","content":"[桩上游] 收到模型=deepseek-reasoner"},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":31,"total_tokens":43}}
```

```json
[{"time":"2026-11-14T14:12:41.267372Z","tenantId":"vip","serviceId":"contract-bot","model":"deepseek-reasoner","promptTokens":12,"completionTokens":31,"totalTokens":43}]
```

对照试验：把请求头换成 `X-Tenant-Id: free`，响应里 `"model":"deepseek-chat"` 原样放行——路由策略只对配置过的租户生效。失败排查：网关返回 400 → 少带 `X-Tenant-Id`/`X-Service-Id` 请求头（路由与计量都靠它们）；返回 404 → 桩上游路径写错（学习态 endpoints 是相对路径，拼在 baseUrl `http://localhost:<端口>` 之后）。

**场景三：平台工程·服务间通信正道——@HttpExchange 声明式客户端**

- **业务现场**：Agent 服务要调工具服务的 execute 端点——同栈 Spring Boot、企业内网，正是 §4.1 通信表的推荐行。
- **痛点**：手写 WebClient 调用样板每处一份，URL/请求头散落；接口变了客户端不会跟着变。
- **落点**：§4.1 的声明式 HttpExchange——契约即接口、零手写客户端，复用 WebFlux 栈与观测（正本 = [教程 28-HttpExchange声明式客户端/00-开篇：声明式HTTP客户端全景——接口即契约]）。

契约接口 + 装配类 + 业务入口三个文件全文：

```java
// test/test110/client/ToolServiceClient.java —— 场景三：契约接口，新文件照抄即用
package test.test110.client;

import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.PostExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 场景三:工具服务的 HTTP 契约——消费方(Agent 服务)声明,不需要手写 HTTP 客户端
 * 真实场景:这个接口在 Agent 服务工程里,url 指向工具服务端点(§4.1 推荐行的正道)
 * 返回值必须是 Mono:WebFlux 栈上适配器是响应式的,裸 String 形态会 block() 取值,
 * 在 EventLoop 上直接抛 IllegalStateException(实测踩过)
 */
public interface ToolServiceClient {

    @PostExchange("/test110/tools/execute")
    Mono<String> execute(@RequestBody Map<String, Object> body,
                         @RequestHeader("X-Agent-Id") String agentId,
                         @RequestHeader("X-Request-Id") String requestId);
}
```

```java
// test/test110/config/HttpExchangeClientConfig.java —— 场景三：装配类，新文件照抄即用
package test.test110.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import test.test110.client.ToolServiceClient;

/**
 * 场景三:契约接口 -> 代理 Bean——builderFor(WebClientAdapter.create(webClient))
 * 是 Spring 7.0.8 的装配正形(§4.1"契约即接口、零手写客户端")
 */
@Configuration
public class HttpExchangeClientConfig {

    @Bean
    public ToolServiceClient toolServiceClient(WebClient.Builder builder) {
        WebClient webClient = builder.baseUrl("http://localhost:<端口>").build();
        return HttpServiceProxyFactory
                .builderFor(WebClientAdapter.create(webClient))   // 适配器:WebFlux 栈
                .build()
                .createClient(ToolServiceClient.class);           // 生成代理:调接口=发 HTTP
    }
}
```


```java
// test/test110/controller/DeclarativeCallController.java —— 场景三：业务入口，新文件照抄即用
package test.test110.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test110.client.ToolServiceClient;

import java.util.Map;

/**
 * 场景三:Agent 服务业务入口——调用方只见接口方法,看不到任何 HTTP 样板
 */
@RestController
@RequestMapping("/test110/httpexchange")
public class DeclarativeCallController {

    private final ToolServiceClient toolService;

    public DeclarativeCallController(ToolServiceClient toolService) {
        this.toolService = toolService;
    }

    @GetMapping("/call")
    public Mono<String> call(@RequestParam(defaultValue = "sql-query") String tool) {
        // 方法调用即 HTTP 调用:请求头/请求体/反序列化全由代理完成,Mono 接住结果继续编排
        return toolService.execute(Map.of("toolName", tool, "arguments", Map.of()),
                                   "fin-analyst", "req-100")
                .map(result -> "经 @HttpExchange 代理调用工具服务 -> " + result);
    }
}
```

✅ **跑一下**：

```bash
curl -s "http://localhost:<端口>/test110/httpexchange/call"
```

预期输出（经代理走到场景一的工具服务端点——还会在审计链里多留一条 INVOKED/SUCCESS）：

```
经 @HttpExchange 代理调用工具服务 -> [sql-query] 查到 3 条流水(requestId=req-100)
```

一个实测踩坑要记住：**WebFlux 栈上契约方法的返回值必须是 `Mono`/`Flux`**——同步返回形态（裸 `String`）的代理会 `block()` 取值，在 EventLoop 上直接抛 `IllegalStateException: block() ... is not supported in thread reactor-http-nio-*`（本 demo 就这么翻过车）。失败排查：500 报 `block() not supported in thread reactor-http-nio` → 契约方法返回值写成了裸 `String`，改成 `Mono<String>`（本篇 demo 契约已是正形）。

**场景四：LLM 工具循环·远程工具包成本地 ToolCallback**

- **业务现场**：工具在另一个服务里，但 Agent Service 的工具循环（§3.1）只会调**本地** `ToolCallback`——两边怎么接上。
- **痛点**：没有桥，远程工具进不了工具循环；为每个远程工具手写一段"调用+组装"代码，格式各不相同。
- **落点**：§4.2 的 RemoteToolCallback 形态——`implements ToolCallback` 实现唯二抽象方法 `getToolDefinition()`（给模型看的说明书）/`call(String)`（执行时转发 HTTP）；学习态的"远程" = 同进程自调用（本体系跨包通信口径）。

`RestClient` 一行规格（本篇首次出现，spring-web 7.0.8 javap 实证）：同步 HTTP 客户端——静态工厂 `RestClient.create(baseUrl)` 起步，`post().uri(...).header(...).body(...).retrieve().body(String.class)` 链式发请求、收响应体；阻塞形态正配阻塞 SPI `call(String)`。

RemoteToolBridgeController 全文（桥本体 + 两个演示端点）：

```java
// test/test110/controller/RemoteToolBridgeController.java —— 场景四：远程工具桥，新文件照抄即用
package test.test110.controller;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * 场景四:远程工具桥——本地壳(implements ToolCallback),真身是工具服务的 HTTP 端点(§4.2)
 * LLM 看到的只是一个普通本地工具;call() 被调时才跨 HTTP 去工具服务执行
 */
@RestController
@RequestMapping("/test110/bridge")
public class RemoteToolBridgeController {

    /** 远程工具回调:静态内部类——两个必实现方法 getToolDefinition/call(2.0.0 唯二 abstract) */
    static class RemoteToolCallback implements ToolCallback {

        private final String toolName;
        private final String description;
        private final String inputSchema;   // 入参 schema 由工具服务登记下发(手写回调必须自己给)
        private final RestClient restClient = RestClient.create("http://localhost:<端口>");
        private final ObjectMapper mapper = new ObjectMapper();

        RemoteToolCallback(String toolName, String description, String inputSchema) {
            this.toolName = toolName;
            this.description = description;
            this.inputSchema = inputSchema;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                    .name(toolName)
                    .description(description)
                    .inputSchema(inputSchema)   // ★ 必填:缺它 build() 即抛 IllegalStateException(§4.2)
                    .build();
        }

        @Override
        public String call(String toolInput) {
            // 阻塞形态的 SPI:转发到工具服务 execute 端点(学习态 = 同进程自调用)
            return restClient.post()
                    .uri("/test110/tools/execute")
                    .header("X-Agent-Id", "fin-analyst")
                    .header("X-Request-Id", "req-bridge-001")
                    .body(Map.of("toolName", toolName,
                                 "arguments", parseArgs(toolInput)))
                    .retrieve()
                    .body(String.class);
        }

        /** LLM 生成的入参是 JSON 字符串,转发前转成 Map(解析失败按空参兜底) */
        private Map<String, Object> parseArgs(String json) {
            try {
                return mapper.readValue(json == null || json.isBlank() ? "{}" : json, Map.class);
            } catch (Exception e) {
                return Map.of();
            }
        }
    }

    /** 远程工具清单:名字 -> 桥实例(真实场景 = 启动时从工具服务 /list 端点拉取,§4.2) */
    private final Map<String, ToolCallback> remoteTools = Map.of(
            "sql-query", new RemoteToolCallback("sql-query", "查询交易流水(只读)",
                    "{\"type\":\"object\",\"properties\":{\"account\":{\"type\":\"string\"}},\"required\":[\"account\"]}"),
            "db-write", new RemoteToolCallback("db-write", "写交易数据库(高危)", "{}"));

    /** 看桥给 LLM 的"说明书":definition 三访问器——模型就是靠它决定怎么调工具 */
    @GetMapping("/tools/{name}/definition")
    public DefinitionView definition(@PathVariable String name) {
        ToolDefinition def = remoteTools.get(name).getToolDefinition();
        return new DefinitionView(def.name(), def.description(), def.inputSchema());
    }

    private record DefinitionView(String name, String description, String inputSchema) {}

    /** 模拟工具循环的一次执行:传 LLM 生成的入参 JSON -> call() -> 工具服务结果原样返回 */
    @PostMapping("/tools/{name}/call")
    public Mono<String> call(@PathVariable String name, @RequestBody String toolInput) {
        return Mono.fromCallable(() -> remoteTools.get(name).call(toolInput))
                // 阻塞 SPI 不许占 EventLoop(WebFlux 铁律)——桥接层负责挪到 boundedElastic
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    String msg = e instanceof RestClientResponseException rce
                            ? "远程工具服务返回错误(HTTP " + rce.getStatusCode().value()
                              + ")——权限拒绝原样透传,模型据此换路"
                            : "远程工具调用失败:" + e.getClass().getSimpleName();
                    return Mono.just(msg);
                });
    }
}
```

✅ **跑一下**：

```bash
# 1) 看桥给 LLM 的"说明书"——definition 三访问器
curl -s http://localhost:<端口>/test110/bridge/tools/sql-query/definition
# 2) 模拟工具循环执行一次：LLM 生成的入参 JSON 原样传给 call()
curl -s -X POST http://localhost:<端口>/test110/bridge/tools/sql-query/call \
  -H "Content-Type: application/json" -d '{"account":"A-1001"}'
# 3) 高危工具：工具服务的 403 经桥原样透传回来
curl -s -X POST http://localhost:<端口>/test110/bridge/tools/db-write/call \
  -H "Content-Type: application/json" -d '{}'
```

预期输出 1（inputSchema 是**字符串字段**，JSON 里转义显示）：

```json
{"name":"sql-query","description":"查询交易流水(只读)","inputSchema":"{\"type\":\"object\",\"properties\":{\"account\":{\"type\":\"string\"}},\"required\":[\"account\"]}"}
```

预期输出 2（结果与场景一同步调用同款——桥本身零加工）：

```
[sql-query] 查到 3 条流水(requestId=req-bridge-001)
```

预期输出 3：

```
远程工具服务返回错误(HTTP 403)——权限拒绝原样透传,模型据此换路
```

两个设计点：① **`call(String)` 是阻塞形态的 SPI**——demo 里 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 把阻塞挪出 EventLoop（WebFlux 铁律：EventLoop 禁阻塞），生产里工具循环在调度线程上调 `call()` 同样不占 EventLoop；② **权限/审计边界留在工具服务侧**，桥只透传不绕行——场景一审计链里能看到 req-bridge-001 的 INVOKED/SUCCESS。失败排查：桥返回"远程工具调用失败" → 工具服务没起或路径错——桥的 `RestClient` 指向 `http://localhost:<端口>`（学习态自调用，端口取启动日志），换真分布式时改成工具服务地址即可。

**场景五：媒体/律所·长文档批处理——taskId 即回 + 轮询取结果**

- **业务现场**：律所把"128 页合同批量分析"做成工具服务的一个长任务，前端提交后要立刻拿到回执。
- **痛点**：§4.1 决策矩阵第二问一票否决——"调用耗时小于 3 秒？"否，可能数分钟；同步通道必超时，浏览器/上游网关都等不起。
- **落点**：§4.3 的异步形态——提交即返回 taskId，结果仓记账，前端轮询；学习态用单线程执行器扮演异步工作进程，生产态升级 = `RabbitTemplate.convertAndSend` 投递 + `@RabbitListener` 消费写回（§4.3 原形），HTTP 契约完全不变。

AsyncToolController 全文：

```java
// test/test110/controller/AsyncToolController.java —— 场景五：长耗时工具异步化，新文件照抄即用
package test.test110.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 场景五:长耗时工具异步化——§4.3 契约形态(taskId 即回 + 轮询取结果)
 * 学习态用单线程执行器扮演异步工作进程;生产态升级 = 换 RabbitTemplate.convertAndSend
 * 投递 + @RabbitListener 消费写回(§4.3 原形),HTTP 契约完全不变
 */
@RestController
@RequestMapping("/test110/tools/async")
public class AsyncToolController {

    /** 结果仓:taskId -> 状态/结果(真实场景 = ResultStore 落库,重启不丢) */
    private final Map<String, String> resultStore = new ConcurrentHashMap<>();

    /** 单线程执行器扮演"工具服务的异步工作进程"(生产态 = MQ 消费者) */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** 提交端点:立即返回 taskId,连接零占用——长任务的同步调用必超时(§4.1 判据) */
    @PostMapping("/execute")
    public DispatchTicket execute(@RequestBody Map<String, Object> body) {
        String taskId = "task-" + UUID.randomUUID().toString().substring(0, 8);
        String toolName = String.valueOf(body.getOrDefault("toolName", "batch-analysis"));
        resultStore.put(taskId, "RUNNING");   // 先登记再投递:轮询端点任何时刻都有账可查
        worker.submit(() -> {
            try {
                Thread.sleep(2000);   // 扮演长耗时工具(128 页文档批量分析)
                resultStore.put(taskId, "DONE:[" + toolName + "] 分析完成:128 页,2 秒跑完");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return new DispatchTicket(taskId, "ACCEPTED", "/test110/tools/async/result/" + taskId);
    }

    private record DispatchTicket(String taskId, String status, String poll) {}

    /** 轮询端点:RUNNING 期间空手而回,完成后带出结果(真实场景前端定时轮询) */
    @GetMapping("/result/{taskId}")
    public StatusView result(@PathVariable String taskId) {
        String value = resultStore.getOrDefault(taskId, "UNKNOWN");
        return value.startsWith("DONE:")
                ? new StatusView(taskId, "SUCCESS", value.substring(5))
                : new StatusView(taskId, value, "");
    }

    private record StatusView(String taskId, String status, String result) {}
}
```

✅ **跑一下**：

```bash
# 1) 提交长任务——立即拿到回执（taskId 每次不同，把返回的 taskId 填进下面的轮询地址）
curl -s -X POST http://localhost:<端口>/test110/tools/async/execute \
  -H "Content-Type: application/json" -d '{"toolName":"batch-analysis"}'
# 2) 马上轮询——还在跑
curl -s http://localhost:<端口>/test110/tools/async/result/task-2b078464
# 3) 等 3 秒再轮询——任务完成，带出结果
sleep 3 && curl -s http://localhost:<端口>/test110/tools/async/result/task-2b078464
```

预期输出（三步依次；taskId 以实际返回为准）：

```json
{"taskId":"task-2b078464","status":"ACCEPTED","poll":"/test110/tools/async/result/task-2b078464"}
```

```json
{"taskId":"task-2b078464","status":"RUNNING","result":""}
```

```json
{"taskId":"task-2b078464","status":"SUCCESS","result":"[batch-analysis] 分析完成:128 页,2 秒跑完"}
```

看时间线：提交与执行解耦——HTTP 连接在拿到 taskId 那一刻就释放了，2 秒的"工具执行"发生在服务内部；前端轮询任意次都不占长连接。失败排查：轮询永远 `UNKNOWN` → taskId 抄错或工程重启丢了内存仓——学习态结果仓在内存，重启即空；生产态换 ResultStore 落库（§4.3 的 `resultStore.save`）。

**场景六：开放平台·网关限流层——计数超限即 429**

- **业务现场**：平台对外暴露 Agent API，第三方开发者滥刷某个用户键；要求网关层统一拦截，业务代码零感知。
- **痛点**：限流散在各业务服务里口径不一；单体时代没有"统一入口"这个落点。
- **落点**：§5.2 TokenRateLimiter 的判据（按用户键计数、超限 429 TOO_MANY_REQUESTS）+ §5.1 网关职责五层里的"限流层"；学习态用内存固定窗口等价，生产态升级 = `ReactiveStringRedisTemplate.increment` + `expire`（§5.2 原形，计数跨网关多实例共享）。

`WebFilter` 一行规格（本篇首次出现，spring-web 7.0.8 javap 实证）：WebFlux 全局过滤器 SPI——`Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain)`，挂 `@Component` 即自动注册进过滤链；与 §5.2 的 GatewayFilter 同形不同族（接口形态一致：exchange + `chain.filter` 放行），Spring Cloud Gateway 未引入时的最小等价件。

限流过滤器 + 被限流端点两个文件全文：

```java
// test/test110/filter/DemoRateLimitFilter.java —— 场景六：限流过滤器，新文件照抄即用
package test.test110.filter;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 场景六:网关限流层——§5.2 TokenRateLimiter 的学习态等价(内存固定窗口)
 * 生产态升级 = 换 ReactiveStringRedisTemplate.increment + expire:
 * 计数跨网关多实例共享(§5.2 原形),限流判据与 429 出口完全一致
 */
@Component
public class DemoRateLimitFilter implements WebFilter {

    private static final int LIMIT = 3;   // demo 取 3 次/分钟(§5.2 原形为 60),超限即 429

    /** 窗口:起点秒 + 计数器(生产态这两样都活在 Redis,TTL 到点自动清) */
    private record Window(long startEpochSec, AtomicLong counter) {}
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 只拦限流演示端点——网关限流按路由生效,其余业务照常放行
        if (!exchange.getRequest().getPath().value().startsWith("/test110/limited/")) {
            return chain.filter(exchange);
        }
        String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
        if (userId == null) {
            return chain.filter(exchange);   // 没带用户标识不计数(真实场景此处应直接 401)
        }
        long now = System.currentTimeMillis() / 1000;
        String key = "rate_limit:" + userId;   // 键形与 §5.2 逐字一致
        Window window = windows.computeIfAbsent(key, k -> new Window(now, new AtomicLong()));
        if (now - window.startEpochSec() >= 60) {   // 窗口过期重建(生产态由 Redis TTL 兜底)
            window = new Window(now, new AtomicLong());
            windows.put(key, window);
        }
        if (window.counter().incrementAndGet() > LIMIT) {
            // 限流出口:429 + 文字账单——前端据此提示"稍后再试"
            exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
            exchange.getResponse().getHeaders().setContentType(MediaType.TEXT_PLAIN);
            byte[] bytes = ("限流: 用户 " + userId + " 每分钟最多 " + LIMIT
                    + " 次,当前第 " + window.counter().get() + " 次")
                    .getBytes(StandardCharsets.UTF_8);
            return exchange.getResponse()
                    .writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
        }
        return chain.filter(exchange);
    }
}
```

```java
// test/test110/controller/LimitedEchoController.java —— 场景六：被限流端点，新文件照抄即用
package test.test110.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 场景六:业务端点本身零限流代码——限流在过滤器层统一做(§5.2"限流层"职责) */
@RestController
@RequestMapping("/test110/limited")
public class LimitedEchoController {

    @GetMapping("/echo")
    public String echo(@RequestParam(defaultValue = "hello") String msg) {
        return "ok: " + msg;
    }
}
```

✅ **跑一下**（连打四次，第 4 次应撞墙）：

```bash
for i in 1 2 3 4; do
  curl -s -o /dev/null -w "第 ${i} 次: HTTP %{http_code}\n" \
    -H "X-User-Id: u1" "http://localhost:<端口>/test110/limited/echo?msg=hello"
done
# 看第 4 次的响应体（上面 -o /dev/null 吞掉了）
curl -s -H "X-User-Id: u1" "http://localhost:<端口>/test110/limited/echo?msg=hello"
```

预期输出（限 3 次/分钟——demo 取小值，§5.2 原形为 60）：

```
第 1 次: HTTP 200
第 2 次: HTTP 200
第 3 次: HTTP 200
第 4 次: HTTP 429
限流: 用户 u1 每分钟最多 3 次,当前第 5 次
```

对照：换 `X-User-Id: u2` 再打一次得 200——窗口按用户键隔离；不带 `X-User-Id` 也放行（demo 不计数；生产网关此处应直接 401，那是 §5.1 认证层的职责）。业务端点 `LimitedEchoController` 里**零限流代码**——这正是"限流层是网关的职责"的可视形态。失败排查：一直拿不到 429 → 请求没带 `X-User-Id`（过滤器不计数放行），或窗口过了 60 秒自动重置。

❓ **一问自查**：六个场景在单体小项目里也跑得起来，那它们和微服务拆分到底是什么关系？（demo 只是**形态的最小件**，真正的判断在 §8.1 决策树——变更频率/资源需求/安全边界/团队归属有一条不同才值得拆。比如场景一的工具服务，价值不在"能拆"，而在"权限与审计有了独立 Owner、改工具不再连坐重发 Agent 服务"；MVP 阶段单体内同样用这些形态，§10 的不适用清单先看一眼再动手。）

### Redis 融合底座（源：教程 06 夹 01-SpringBoot整合底座）：Agent 微服务拆分后，Redis 底座怎么随服务走

正文把 Agent 系统拆成六个服务（§2.1），其中"会话缓存（Agent Service）""限流计数（AI API Gateway，§5.2）""审计留底（Tool Service，§3.2）"这类状态几乎都压在 Redis 上。拆分落地时第一件要回答的不是 Redis 的 API 怎么用，而是**整合层**的问题：每个拆出去的服务各自带一份 Redis 底座——starter 进来、模板注入、yaml 指向、health 兜底；部署形态从单机换哨兵/集群时，这层底座零代码改动。本块把 [教程 06-RedisReactive技术/01-SpringBoot整合底座] 的整合层知识按"随服务走"的视角转写，七个知识点全部本地 jar 实证（spring-boot-data-redis 4.1.0，javap / sources 逐条标注）；§9.2 的 test110 跑的是拆分形态本身，本块结尾用 test186 / test187 两个工程把 Redis 侧的落点跑出真实输出。

#### 1. starter 背后的三层接力：每个拆出的服务各背一份

往任何一个服务的 pom 加一行 `spring-boot-starter-data-redis-reactive`，应用里就能注入响应式模板——这背后是三层接力：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    S["starter 一行依赖<br/>spring-boot-starter-data-redis-reactive<br/>拆出的每个服务 pom 各带一行"] --> M["① 模块层：spring-boot-data-redis<br/>Boot 4.x 独立模块（自动配置全在这）"]
    M --> A["② 自动配置：DataRedisReactiveAutoConfiguration<br/>条件化装配 → 产出四个模板 Bean"]
    M --> P["③ 属性绑定：DataRedisProperties<br/>前缀 spring.data.redis.* 全部配置项"]
    P --> A
    A --> APP["你的服务：构造器注入即用<br/>yaml 指向哪个 Redis，模板就连哪"]
```

这张图讲的就是"底座怎么随服务走"：拆出的六个服务，pom 里是同一行 starter，每个进程里跑的是同一套接力——装配在每个服务里**独立发生**，yaml 各自指向各自的 Redis，这就是"拆分后 Redis 不需要中心化接入"的机制原因。

Boot 4.x 有一次会影响所有旧教程的模块重构（jar tf 逐个确认，写代码/查旧教程前先对照）：

| | Boot 3.x（旧教程写的） | Boot 4.1（本仓实证） |
|---|---|---|
| 自动配置所在模块 | spring-boot-autoconfigure | **spring-boot-data-redis**（独立模块） |
| 配置属性类 | `RedisProperties` | **`DataRedisProperties`**（包 `org.springframework.boot.data.redis.autoconfigure`） |
| 自动配置类 | `RedisAutoConfiguration` / `RedisReactiveAutoConfiguration` | **`DataRedisAutoConfiguration` / `DataRedisReactiveAutoConfiguration`** |
| 连接工厂配置 | `LettuceConnectionConfiguration` | 同名保留（独立模块之下） |

旧教程里 `RedisProperties` 的引用在 4.1.0 的 jar 里找不到类——定位思路永远是**先 jar tf 本地仓库，再信文档**。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §1]

#### 2. 自动装配产出的四个 Bean：让位契约是"名字"，不是类型

两个自动配置类的四个 @Bean 方法，就是 Boot 给你的全部"现成 Bean"（签名 javap 实证）：

| Bean | 来源自动配置 | 序列化 | 语义 |
|------|-------------|--------|------|
| `ReactiveRedisTemplate<Object,Object>` | DataRedisReactiveAutoConfiguration（响应式侧） | JDK（默认） | 响应式存对象 |
| `ReactiveStringRedisTemplate` | 同上 | String | **响应式首选**——键值皆字符串、redis-cli 直读（下文两个 demo 全用它） |
| `RedisTemplate<Object,Object>` | DataRedisAutoConfiguration（阻塞侧，与响应式并存） | JDK | 同步栈存对象 |
| `StringRedisTemplate` | 同上 | String | 同步栈字符串 |

三条契约性结论（4.1.0 sources 实证，比"四个 Bean"本身更重要）：

- **模板 Bean 的让位条件按名字**：`@ConditionalOnMissingBean(name = "reactiveStringRedisTemplate")` 这类写法——你自定义一个**同类型但语义命名**的 Bean（如 test187 的 `rateLimitRedisTemplate`），默认的照常在场；占掉自动装配的名字才会让它让位。
- **连接工厂只配一个**：classpath 有 Lettuce 时按 `DataRedisProperties` 装配出 `ReactiveRedisConnectionFactory`，四个模板 Bean 都注入它——换连接形态（哨兵/集群）只改 yaml（第 5 点）。
- **坑与边界**：默认的 `ReactiveRedisTemplate<Object,Object>` 是 JDK 序列化——key 一旦被 JDK 序列化，redis-cli 里就是 `\xac\xed` 乱码 key；自建模板时**一把模板里 key 与 value 的序列化器必须同家族、读写两端必须同一把模板实例**（读写不对称 = "第一次写入成功、第二次读回才炸"，因为写永远成功——翻译官只管把字节发出去，炸在读按另一边的字典往回翻）。这也是响应式栈首选 String 模板的原因之一。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §2]

#### 3. 底座的边界：响应式模板层没有事务——原子组合只有 Lua

选型级实证（javap 逐个确认）：**响应式栈的模板层（`ReactiveRedisTemplate`）与连接底座（`ReactiveRedisConnection`）都没有 MULTI/EXEC/WATCH 的对应方法**——Redis 事务编组在响应式 API 里没有落点。需要"原子地组合多条命令"（判+写、判+删、多命令同生共死）时，唯一正路是 **Lua 脚本**——`redis.execute(RedisScript, keys, args)` 把脚本整体发到服务端单线程执行，天然原子（execute 的脚本版签名：`execute(RedisScript<T>, List<K>, List<?>)` → `Flux<T>`，4.1.0 javap 实证）。

对齐正文的一个真实缺口：§5.2 的网关限流过滤器是 `increment` 再 `expire` 两步——两步之间进程挂掉，计数键就永不过期，限流窗口永不重置。下文 test187 场景把这两步换成一条 Lua 原子完成（`INCR` 与首次 `EXPIRE` 在服务端一次执行），就是这个边界知识的直接落点；06 夹后续篇的分布式锁"加锁+设过期"（[教程 06-RedisReactive技术/06-分布式锁与并发安全]）、令牌桶限流的一次扣减（[教程 06-RedisReactive技术/09-限流器三算法]），同样是 Lua。知道底座"不提供什么"和知道它"提供什么"同样重要——不会再去找不存在的 `reactiveTemplate.multi()`。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §3]

#### 4. 配置项常用八项：每个服务的 yaml 各带一份

配置类 `DataRedisProperties`（前缀 `spring.data.redis`）的字段即配置项。拆分后每个服务的 yaml 各带一份，日常真正会动的就八项（键名与字段类型 javap + sources 实证；yaml 键名 = 字段名的中划线形式，`Duration` 型字段直接写 `2s`/`500ms` 字面量）：

| 配置项（`spring.data.redis.*`） | 类型 | 默认 | 说明 |
|------|------|------|------|
| `host` / `port` | `String` / `int` | `localhost` / `6379` | 单机直连地址（与 `url` 二选一） |
| `password` | `String` | — | 密码（生产走 `${ENV_VAR}` 占位符，不落明文） |
| `database` | `int` | `0` | 逻辑库编号——**不是隔离手段**（多实例隔离见第 6 点） |
| `timeout` | `java.time.Duration` | —（未显式配置落 Lettuce 默认 60s） | **命令超时**——韧性三件套之一，建议显式配（下文 demo yaml 写了 `2s`；一条慢命令拖死调用方 60 秒，微服务洪峰下雪崩式放大） |
| `connect-timeout` | `java.time.Duration` | — | 建连超时 |
| `url` | `String` | — | 一条 URL 带全连接信息（`redis://:pass@host:port/db`） |
| `sentinel.*` / `cluster.*` | 嵌套配置类（`Sentinel` / `Cluster`） | — | 哨兵/集群拓扑（第 5 点），平时留空 |
| `lettuce.pool.*` | `Pool` 嵌套类 | — | 连接池参数（默认**共享连接不池化**） |

另有 `username` / `client-name`（均 `String`）与 `ssl.*` / `masterreplica.*` 等嵌套段，字段全集以本地实证为准：`javap -classpath spring-boot-data-redis-4.1.0.jar org.springframework.boot.data.redis.autoconfigure.DataRedisProperties`——网上教程罗列的键名，对不上的都是别的版本的东西。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §4]

#### 5. 连接形态：单机/哨兵/集群只改 yaml——部署形态切换零代码

连接工厂按 Properties 里**哪一组字段有值**自动选形态（`DataRedisConnectionDetails` 实证含 Standalone / Sentinel / Cluster / MasterReplica 四形态）。单机就是第 4 点的 host/port；另两种形态的 yaml 差异：

```yaml
# 形态二：哨兵（高可用主从——主节点挂了自动跟随新主）
spring:
  data:
    redis:
      sentinel:
        master: mymaster                          # 哨兵配置里的 master 名
        nodes: sentinel-1:26379,sentinel-2:26379  # 哨兵节点列表（不是 Redis 数据节点）
      password: ${REDIS_PASSWORD}                 # 数据节点密码
```

```yaml
# 形态三：集群（分片——key 按 slot 分布到不同节点）
spring:
  data:
    redis:
      cluster:
        nodes: node1:6379,node2:6379,node3:6379
        max-redirects: 2                          # MOVED 重定向跟随上限
```

| 形态 | 触发字段（有值即生效） | 部署语义 | Java 代码动作量 |
|------|----------------------|---------|----------------|
| 单机 | `host` / `port` | 开发/学习环境 | 零 |
| 哨兵 | `sentinel.master` + `sentinel.nodes` | 高可用主从，主挂自动跟随新主 | 零 |
| 集群 | `cluster.nodes`（+ `max-redirects`） | 分片，key 按 slot 分布水平扩容 | 零 |

拆分语境下这张表就是"部署形态切换预案"：会话服务开发态连单机、生产切哨兵——**同一个 jar，只换 yaml**（配置外置走 §6.2 配置中心）。对价：集群/哨兵下"多 key 命令需同槽（hash tag）"从建议变硬约束——key 设计做对了（服务名前缀分域，如 `test187:audit`），换形态就是纯配置动作。拓扑怎么选、容量怎么算 → [教程 06-RedisReactive技术/16-上生产最小集]。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §5]

#### 6. 一个应用接两个 Redis：手动 Bean 的标准姿势 + 让位条件实证

动机：`spring.data.redis` 只有一套——**自动配置管不了第二个实例**。拆分现场的两类真实需求：缓存实例可淘汰（allkeys-lru）、台账/计数实例不可丢（noeviction；台账 = 丢了就是事故的记录类数据）——两套淘汰策略互斥，必须分实例部署；网关限流计数、工具审计链都属于后者。

标准姿势：**一实例一对手动 Bean（工厂 + 模板）+ 语义名**，调用方 `@Qualifier` 指名注入；台账工厂独立 `commandTimeout` 做故障隔离（台账实例抖 2 秒，不拖垮主实例的调用方）。凭证一律 `RedisPassword.of(props.getPassword())` 从属性面取（4.1.0 **没有** `setPassword(String)` 直传重载，必须经 `RedisPassword.of` 包装），不在代码里落明文。

**让位条件实证**（4.1.0 sources，这里比 06 夹原文多走一步——它决定双实例姿势的完整形态）：

| 让位点 | 条件（sources 实证） | 后果 |
|--------|---------------------|------|
| 自动装配的两个模板 Bean | `@ConditionalOnMissingBean(name = "reactiveStringRedisTemplate")` 等，**按名字** | 语义命名的第二模板 Bean 不影响它们照常在场 |
| 自动装配的默认连接工厂 | `@ConditionalOnMissingBean(RedisConnectionFactory.class)`，**按类型** | 手动声明任何一个工厂 Bean，默认工厂整体让位——**主工厂必须跟着显式 `@Bean` + `@Primary` 顶上** |
| 阻塞侧两个模板 Bean | `@ConditionalOnSingleCandidate(RedisConnectionFactory.class)` | 两个工厂并存且无 @Primary 时它们也让位——@Primary 是双实例姿势的必需件，不只是习惯 |

所以双实例的完整可跑形态 = **主工厂也显式 `@Bean` + `@Primary` + 第二对手动 Bean**；自动装配的两个响应式模板 Bean 仍按名字条件创建、绑 @Primary 工厂；消费端注入时同类型模板 Bean 有两个，靠 `@Qualifier` 按名字裁决——本批实跑还抓到这条契约的消费端形态：主实例模板不指名注入，启动直接失败（两个候选、无 @Primary、参数名对不上任何 Bean）。test187 场景的 `DualRedisConfig.java` 是这份姿势的完整可跑全文，全部输出实跑取证。判断口径：默认自动装配服务"主实例"；第二实例起全部走标准 Bean 定义；实例多了按分实例部署（缓存可淘汰、台账 noeviction），不要靠 database 编号硬挤一个实例——demo 用 db 0/1 只是学习态演示路由机制，生产是分实例。

坑与边界：工厂是**单例长命对象**——"每请求 `new LettuceConnectionFactory`"是泄漏侧（每个工厂各持一套 client + 连接，且不走到 `destroy()` 没人回收）；全应用共享一条原生连接跑普通命令是默认且正确（Lettuce 多路复用）；订阅（Pub/Sub）必须独占专用连接，是 Lettuce 协议层的硬约束。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §6]

#### 7. 健康监控：health 端点里的 redis 分项——惰性建连的显式验证口

`DataRedisReactiveHealthIndicator` 及其自动配置**已在 starter 内**——pom 带 actuator（全家桶已声明），health 端点自动多一个 `redis` 分项：

```bash
# 启动后第一件事（<端口> 取启动日志 Netty started on port 后的数字）
curl -s "http://localhost:<端口>/actuator/health" | grep -o '"redis":{[^}]*}[^}]*}'
# 预期输出（version 以你连的 Redis 为准；Redis 不可达时变 DOWN）
# "redis":{"details":{"version":"8.8.0"},"status":"UP"}
```

它做的事是**真网络往返的探活命令**，不是读缓存的状态位（sources 实证：拿 `connectionFactory.getReactiveConnection()`、跑真命令——集群走 `clusterGetClusterInfo()`，单机走 `serverCommands().info("server")`、完事 `connection.closeLater()` 异步释放）。

为什么必须有它——**Lettuce 惰性建连坑**（惰性 = 用到才做）：连接工厂在启动阶段只造零件、不拨号，真正的建连在第一条命令——`REDIS_HOST` 配错、防火墙拦了 6379，应用照常启动、日志干净，直到第一条 Redis 命令（或第一次 health 探测）才炸 `RedisConnectionFailureException`，新手能在这条报错前的"启动成功"假象里白耗半小时。所以判据一句话：**服务起后第一件事 curl /actuator/health 看 redis 分项**——它替你把"惰性"翻译成"启动即验证"；§7.1 拓扑下 k8s 的存活/就绪探针同理。**DOWN 与降级的分工**：health DOWN 是"外部探针可见的故障态"（触发告警、不接流量），降级是"故障期间的业务行为"（保可用性）——两件事别混。[教程 06-RedisReactive技术/01-SpringBoot整合底座 §7]

> **节末自查**：拆出的会话服务从单机 Redis 切哨兵，要改几行 Java 代码？给台账实例自建 `rateLimitRedisTemplate` Bean 后，自动装配的 `reactiveStringRedisTemplate` 还在吗？（→ 两问判据分别是第 5 点的"只改 yaml"与第 6 点的"让位按名字"；顺带第三问：手动声明第二实例的工厂 Bean 之后，主实例的工厂怎么办——答案在"按类型让位"那一行。）

### 融合重点场景（Redis 落地）：拆出的会话服务接 Redis——health 探活 + 生效形态取证（test186）

- **业务现场**：Agent Service 拆出后，"每个实例无状态、会话状态存储在 Redis 中"（§3.1）——会话服务自带 Redis 底座，部署形态随环境走：开发连本地单机、生产切哨兵/集群（融合底座第 5 点，只改 yaml）；§7.1 的 k8s 拓扑下，Pod 探针要求"Redis 连不上就不接流量"。
- **痛点**：Lettuce 惰性建连让"启动成功"≠"连得上"——第一个用户的会话写入可能就是替全服务触雷的那条命令；health 只答"活着吗"，巡检/发布单还要"当前生效的是哪个形态、连的是哪台"——yaml 写的 ≠ 运行时绑定的（占位符展开、profile 覆盖都能让"看着对"变"连错了"）。
- **落点**：融合底座第 2 点的 `ReactiveStringRedisTemplate`（自动装配 Bean）撑会话读写 + TTL；`/actuator/health` 的 redis 分项给探针（第 7 点）；属性面（`DataRedisProperties`）+ 工厂面（`getStandaloneConfiguration()`）双口径取证当前形态——切形态前后各跑一遍，两面对得上才算"真的换了"。
- **设计要点**：会话键带服务前缀（`test186:session:*`，服务名分域——多服务共用 Redis 不踩键，将来切集群同槽约束也靠它）；会话 TTL 30 分钟（短命状态必须带过期，这是会话缓存与台账类数据的分界）；探活走真命令（ping/info）而非状态位；密码只核对在不在（布尔），巡检/审计日志禁止落明文。

`DataRedisProperties` 与 `getStandaloneConfiguration()` 一行规格（本篇首次出现，spring-boot-data-redis / spring-data-redis 4.1.0 javap 实证）：`DataRedisProperties` 是 `spring.data.redis.*` 的绑定面（`getHost()` / `getPort()` / `getDatabase()` / `getPassword()` / `getTimeout()` 等 getter 全实证——读它 = 验证"运行时到底拿到的什么"，占位符已展开、profile 已覆盖）；`LettuceConnectionFactory.getStandaloneConfiguration()` → `RedisStandaloneConfiguration`，取工厂实际持有的单机连接定位（`getHostName()` / `getPort()` / `getDatabase()`），哨兵/集群形态换 `getSentinelConfiguration()` / `getClusterConfiguration()` 对应读回。

**流程长什么样**（先看全貌再抄代码）：health 分项的探活路径——一次真网络往返，惰性建连的坑由它兜底：

```mermaid
sequenceDiagram
    autonumber
    participant K as k8s 就绪探针（kubelet）
    participant H as /actuator/health<br/>DataRedisReactiveHealthIndicator
    participant F as Lettuce 连接工厂
    participant R as Redis

    K->>H: GET /actuator/health
    Note over H,F: Lettuce 惰性建连——启动期只造零件不拨号，<br/>health 是启动后的第一记真拨号
    H->>F: getReactiveConnection()
    F->>R: INFO server（单机路径；集群走 clusterGetClusterInfo）
    R-->>H: redis_version / redis_mode 等真报文
    H->>F: closeLater()（异步释放，不等关闭完成）
    H-->>K: UP：components.redis.status = UP
    Note over K,R: DOWN 与降级的分工——health DOWN 是探针可见的故障态<br/>（告警/不接流量），降级是故障期间的业务行为（保可用性）
```

> **demo 工程约定（四处逐字自洽）**：包根 `test.test186`、启动类 `ApplicationTest186`、路由前缀 `/test186/**`、profile 名与配置文件名 `application-test186.yaml` 逐字一致；端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port <端口>` 后把 curl 里的 `<端口>` 换成这个数字（本批实跑值 57517，你的几乎必然不同；同一台机器可同时跑多个 demo 工程互不抢端口）。本 demo 需要真实 Redis：与 06 夹共用同一台学习 Redis（`localhost:6379`，口令经 `REDIS_PASSWORD` 占位符、默认值与 06 夹口径一致，换环境改占位符即可）。依赖面：`spring-boot-starter-data-redis-reactive` 与 `spring-boot-starter-actuator` 全家桶 pom 已声明，无需添加；独立工程自行补这两个 starter。

骨架目录树：

```text
src/main/java/test/test186/
├── ApplicationTest186.java                     # 启动类：挂 profile test186（下文给出全文）
└── controller/
    ├── SessionRedisController.java             # 会话读写端点：自动装配模板的最小落地
    └── RedisProbeController.java               # 深探活 + 生效形态取证端点（比 UP/DOWN 深一层）
src/main/resources/
└── application-test186.yaml                    # profile 配置（下文给出全文；Redis 两件自动配置不排除）
```

启动类全文：

```java
// test/test186/ApplicationTest186.java —— 启动类：挂 profile test186，与 application-test186.yaml 逐字自洽
package test.test186;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11 夹 01 篇·Redis 融合场景 demo
 * 场景一 拆出的会话服务接 Redis：health 探活 + 生效形态取证（test186）
 */
@SpringBootApplication
public class ApplicationTest186 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest186.class);
        application.setAdditionalProfiles("test186");   // 挂上 application-test186.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test186.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——全家桶工程里 JDBC 三件、OpenAI 八件（含 2.1.0 新增的 ResponsesChat / Decision）、Security 五件（默认链会拦业务端点）都在无关族里，类不在 classpath 时 Boot 对 exclude 静默忽略；**DataRedis 两件绝不排除**——它们就是本 demo 的主角）：

```yaml
server:
  port: 0
spring:
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: 6379
      password: ${REDIS_PASSWORD:root}
      timeout: 2s
  autoconfigure:
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiDecisionAutoConfiguration
management:
  endpoints:
    web:
      exposure:
        include: health
  endpoint:
    health:
      show-details: always
```

SessionRedisController 全文：

```java
// test/test186/controller/SessionRedisController.java —— 会话读写：自动装配的 ReactiveStringRedisTemplate 撑起拆出服务的会话状态
package test.test186.controller;

import java.time.Duration;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 会话端点——Agent Service 拆出后"每个实例无状态、会话状态存 Redis"（正文 §3.1）的最小落地。
 * 写与读全在响应式链上（WebFlux 铁律：EventLoop 禁 block），模板来自自动装配 Bean。
 */
@RestController
@RequestMapping("/test186/session")
public class SessionRedisController {

    /** TTL 30 分钟：会话是短命状态，键必须带过期——这是"会话缓存"与台账类数据的分界 */
    private static final Duration SESSION_TTL = Duration.ofMinutes(30);

    /** 键前缀分域：服务名打头（test186:session:*），多服务共用 Redis 时互不踩键 */
    private static final String KEY_PREFIX = "test186:session:";

    private final ReactiveStringRedisTemplate redis;

    public SessionRedisController(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 写会话：set -> expire -> getExpire 三步串在同一条响应式链上，TTL 读回作为回执 */
    @PostMapping("/{sessionId}")
    public Mono<SessionView> save(@PathVariable String sessionId,
                                  @RequestBody SaveRequest request) {
        String key = KEY_PREFIX + sessionId;
        return redis.opsForValue().set(key, request.userId())
                .then(redis.expire(key, SESSION_TTL))
                .then(redis.getExpire(key))
                .map(ttl -> new SessionView(key, request.userId(), true, ttl.toSeconds()));
    }

    /** 读会话：值 + 剩余 TTL 一起读回（巡检会话寿命就盯 ttlSeconds）；miss 转 hit=false 不抛异常 */
    @GetMapping("/{sessionId}")
    public Mono<SessionView> load(@PathVariable String sessionId) {
        String key = KEY_PREFIX + sessionId;
        return redis.opsForValue().get(key)
                .flatMap(value -> redis.getExpire(key)
                        .map(ttl -> new SessionView(key, value, true, ttl.toSeconds())))
                .defaultIfEmpty(new SessionView(key, null, false, null));
    }

    /** 请求体与响应体都是 record：JSON 报文由 Boot 的 Jackson 自动序列化，代码里零手写 JSON */
    public record SaveRequest(String userId) {}
    public record SessionView(String key, String userId, boolean hit, Long ttlSeconds) {}
}
```

RedisProbeController 全文：

```java
// test/test186/controller/RedisProbeController.java —— 深探活 + 生效形态取证：比 health 的 UP/DOWN 深一层的巡检出口
package test.test186.controller;

import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 探活与取证端点——health 分项只答"活着吗"，巡检还要"活成什么样、连的是哪"：
 * probe = 真命令路径（ping 验链路 + info 取版本/模式，与 health 探活同一条路）；
 * config = 属性面（yaml 绑定结果）+ 工厂面（工厂实际拿到的连接定位）双口径对账。
 */
@RestController
@RequestMapping("/test186/redis")
public class RedisProbeController {

    private final ReactiveRedisConnectionFactory factory;
    private final DataRedisProperties props;

    public RedisProbeController(ReactiveRedisConnectionFactory factory, DataRedisProperties props) {
        this.factory = factory;
        this.props = props;
    }

    /** 深探活：真网络往返，不是读缓存的状态位——巡检报表的版本/模式漂移就盯这两个字段 */
    @GetMapping("/probe")
    public Mono<ProbeView> probe() {
        ReactiveRedisConnection conn = factory.getReactiveConnection();
        return conn.ping()
                .flatMap(pong -> conn.serverCommands().info("server")
                        // info("server") 已按行解析成 Properties，键值直接取（4.1.0 实证返回 Properties）
                        .map(info -> new ProbeView(pong,
                                info.getProperty("redis_mode"),
                                info.getProperty("redis_version"))))
                // fire-and-forget 释放：不在响应线程上等关闭完成（health 源码同款）
                .doFinally(signal -> conn.closeLater());
    }

    /** 生效形态取证：两面对得上，配置才算"真生效"——换部署形态前后各跑一遍对账 */
    @GetMapping("/config")
    public ConfigAuditView config() {
        String factoryHost = null;
        int factoryPort = -1;
        int factoryDatabase = -1;
        if (factory instanceof LettuceConnectionFactory lettuce) {
            var standalone = lettuce.getStandaloneConfiguration();
            factoryHost = standalone.getHostName();
            factoryPort = standalone.getPort();
            factoryDatabase = standalone.getDatabase();
        }
        // 密码只核对在不在（布尔），审计日志禁止落明文
        return new ConfigAuditView(
                props.getHost(), props.getPort(), props.getDatabase(),
                props.getPassword() != null,
                props.getTimeout() == null ? "未配置(落 Lettuce 默认 60s)" : props.getTimeout().toString(),
                factoryHost, factoryPort, factoryDatabase);
    }

    public record ProbeView(String ping, String mode, String version) {}
    public record ConfigAuditView(String host, int port, int database, boolean passwordSet,
                                  String timeout, String factoryHost, int factoryPort,
                                  int factoryDatabase) {}
}
```

✅ **跑一下**：

```bash
# 1) 写会话（userId 存进 Redis，TTL 30 分钟）
curl -s -X POST http://localhost:<端口>/test186/session/s-1001 \
  -H "Content-Type: application/json" -d '{"userId":"u1"}'
# 2) 读会话（值 + 剩余 TTL 一起读回）
curl -s http://localhost:<端口>/test186/session/s-1001
# 3) 读不存在的会话（miss 不抛异常，hit=false）
curl -s http://localhost:<端口>/test186/session/s-404
# 4) 深探活（真命令：ping + 版本/模式）
curl -s http://localhost:<端口>/test186/redis/probe
# 5) 生效形态取证（属性面 + 工厂面双口径）
curl -s http://localhost:<端口>/test186/redis/config
# 6) health 分项（k8s 探针看的就是它）
curl -s http://localhost:<端口>/actuator/health | grep -o '"redis":{[^}]*}[^}]*}'
# 7) redis-cli 对照出口（另一条独立链路，验证数据真落了库）
redis-cli -a "$REDIS_PASSWORD" KEYS 'test186:session:*'
redis-cli -a "$REDIS_PASSWORD" TTL test186:session:s-1001
redis-cli -a "$REDIS_PASSWORD" GET test186:session:s-1001
```

预期输出（1-3；`ttlSeconds` 是样本值——过期秒数按毫秒余数向下取整，1799/1800 都属正常，以实测为准）：

```
{"key":"test186:session:s-1001","userId":"u1","hit":true,"ttlSeconds":1799}
{"key":"test186:session:s-1001","userId":"u1","hit":true,"ttlSeconds":1799}
{"key":"test186:session:s-404","userId":null,"hit":false,"ttlSeconds":null}
```

预期输出（4-6；`PONG` / `standalone` 协议级固定，`8.8.0` 是本机 Redis 服务端实测值，以你连的版本为准）：

```
{"ping":"PONG","mode":"standalone","version":"8.8.0"}
{"host":"localhost","port":6379,"database":0,"passwordSet":true,"timeout":"PT2S","factoryHost":"localhost","factoryPort":6379,"factoryDatabase":0}
"redis":{"details":{"version":"8.8.0"},"status":"UP"}
```

预期输出（7；redis-cli 原生形态）：

```
1) "test186:session:s-1001"
(integer) 1800
"u1"
```

读这七步的分工：1-3 是**业务面**（会话真存真取，TTL 会衰减）；4 是**巡检面**（比 health 深——health 管"活着吗"，probe 管"活成什么样"，版本/模式漂移进巡检报表）；5 是**发布面**（切形态前后各跑一遍，属性面与工厂面对得上才算切换成功）；6 是**探针面**（k8s 存活/就绪判据）；7 是**协议面**（绕开应用直接看 Redis，证明数据真落库——巡检/排障永远要这条独立链路）。失败排查：4/6 返回 DOWN 或连接异常 → Redis 没起或口令不对——先 `redis-cli ping` 验链路（注意惰性建连：启动成功不算数，这两个出口才是显式验证口）；5 的 `passwordSet` 为 false → yaml 的 `REDIS_PASSWORD` 占位符没展开。

### 融合重点场景（Redis 落地）：网关与工具服务各接各的 Redis——双实例手动 Bean（test187）

- **业务现场**：拆分后的 AI API Gateway 要把限流计数落到 Redis（§5.2），Tool Service 要把审计链落账（§3.2）——两类数据都不许丢（淘汰策略 noeviction），与会话/缓存类数据（可淘汰，allkeys-lru）互斥，**必须分实例部署**（融合底座第 6 点的动机）；真部署里两个服务各自 yaml 指向各自实例、零代码，学习态把两个角色塞进一个进程演示时，"第二个实例"就落在手动 Bean 姿势上。
- **痛点**：`spring.data.redis` 只有一套——自动配置管不了第二个实例；路由（这次操作打到哪个 Redis）写错一条，计数/审计写进可淘汰实例就被 LRU 淘汰了，丢的是账；两实例还要故障隔离——计数实例抖动不能拖垮缓存调用方。
- **落点**：融合底座第 6 点的完整姿势——主工厂显式 `@Bean` + `@Primary`（让位条件按类型的实证要求），第二实例一对手动 Bean + 语义名 + `@Qualifier`；限流计数用第 3 点的 Lua 把 §5.2 的 `increment` + `expire` 两步原子化；隔离证据端点给出"路由真的分开了"的机器可查凭证。
- **设计要点**：学习态同机 db 0/1 演示路由机制（生产把台账工厂的 host 换成台账实例地址即可，代码不动——分实例不靠 database 编号）；台账工厂独立 `commandTimeout = 2s`（故障隔离）；凭证从属性面取（`RedisPassword.of(props.getPassword())`），不落明文；手工装配交给容器——`@Bean` 方法返回工厂，`afterPropertiesSet()` / `destroy()` 由容器成对调用（自己 `new` 的工厂才需要手工成对）。

**路由长什么样**（先看结构再抄代码）：两条模板链各绑各的工厂，调用方按名字选链——

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    CFG["DualRedisConfig<br/>双实例装配类"] -->|"@Bean @Primary"| PF["主实例工厂<br/>db 0（yaml 指向）"]
    CFG -->|"@Bean"| RF["台账工厂<br/>db 1 · commandTimeout 2s"]
    AUTO["自动装配的模板 Bean<br/>reactiveStringRedisTemplate"] -->|"绑 @Primary 工厂"| PF
    CFG -->|"@Bean"| RT["台账模板<br/>rateLimitRedisTemplate"] --> RF
    GW["网关限流调用方"] -->|"@Qualifier"| RT
    TS["工具审计调用方"] -->|"@Qualifier"| RT
    PF --> RA[("Redis 实例 A")]
    RF --> RB[("Redis 实例 B")]
```

> **demo 工程约定（四处逐字自洽）**：包根 `test.test187`、启动类 `ApplicationTest187`、路由前缀 `/test187/**`、profile 名与配置文件名 `application-test187.yaml` 逐字一致；端口写 `0` 由系统随机分配（本批实跑值 57612，你的几乎必然不同）。Redis 环境与 test186 同一台。

骨架目录树：

```text
src/main/java/test/test187/
├── ApplicationTest187.java                     # 启动类：挂 profile test187（下文给出全文）
├── config/
│   └── DualRedisConfig.java                    # 双实例装配：主工厂 @Primary + 台账一对手动 Bean
└── controller/
    └── GatewayToolRedisController.java         # 网关限流/工具审计两个角色 + 隔离证据 + 配置读回
src/main/resources/
└── application-test187.yaml                    # profile 配置（下文给出全文）
```

启动类全文：

```java
// test/test187/ApplicationTest187.java —— 启动类：挂 profile test187，与 application-test187.yaml 逐字自洽
package test.test187;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11 夹 01 篇·Redis 融合场景 demo
 * 场景二 网关与工具服务各接各的 Redis：双实例手动 Bean + 路由隔离证据（test187）
 */
@SpringBootApplication
public class ApplicationTest187 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest187.class);
        application.setAdditionalProfiles("test187");   // 挂上 application-test187.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test187.yaml`（全文照抄；exclude 家族与 test186 同一份口径，`management:` 段本场景用不到所以没带）：

```yaml
server:
  port: 0
spring:
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: 6379
      password: ${REDIS_PASSWORD:root}
      timeout: 2s
  autoconfigure:
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiDecisionAutoConfiguration
```

DualRedisConfig 全文（双实例装配的完整可跑形态——让位条件实证的落地件）：

```java
// test/test187/config/DualRedisConfig.java —— 双 Redis 实例装配："一个应用接两个 Redis"的完整可跑形态
package test.test187.config;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

/**
 * 双实例装配的实证要点（spring-boot-data-redis 4.1.0 sources）：
 * 模板 Bean 的让位条件按【名字】（@ConditionalOnMissingBean(name = "reactiveStringRedisTemplate")），
 * 连接工厂的让位条件按【类型】（@ConditionalOnMissingBean(RedisConnectionFactory.class)）——
 * 所以第二实例工厂一旦声明，默认工厂就整体让位；主工厂必须跟着显式 @Bean + @Primary 顶上，
 * 自动装配的两个响应式模板 Bean 仍按名字条件继续创建、并绑到 @Primary 工厂。
 */
@Configuration
public class DualRedisConfig {

    /** 主实例工厂（缓存语义，db 0）：手动声明任何一个工厂 Bean 后，它必须自己顶上并标 @Primary */
    @Bean
    @Primary
    public LettuceConnectionFactory redisConnectionFactory(DataRedisProperties props) {
        RedisStandaloneConfiguration config =
                new RedisStandaloneConfiguration(props.getHost(), props.getPort());
        // 凭证从属性面取（与 yaml 同源），不在代码里落明文；4.1.0 无 setPassword(String) 重载，必须经 RedisPassword.of
        config.setPassword(RedisPassword.of(props.getPassword()));
        return new LettuceConnectionFactory(config);
    }

    /** 台账实例工厂（计数/审计语义，db 1）：生产 = host 换成台账实例地址，代码不动 */
    @Bean
    public LettuceConnectionFactory rateLimitRedisConnectionFactory(DataRedisProperties props) {
        RedisStandaloneConfiguration config =
                new RedisStandaloneConfiguration(props.getHost(), props.getPort());
        config.setPassword(RedisPassword.of(props.getPassword()));
        config.setDatabase(1);
        // 独立 commandTimeout：台账实例抖 2 秒，不拖垮主实例的调用方（故障隔离）
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(2))
                .build();
        return new LettuceConnectionFactory(config, client);
    }

    /** 台账模板：名字按语义起——自动装配的两个模板 Bean（名字条件）不会让它让位 */
    @Bean
    public ReactiveStringRedisTemplate rateLimitRedisTemplate(
            @Qualifier("rateLimitRedisConnectionFactory") LettuceConnectionFactory factory) {
        return new ReactiveStringRedisTemplate(factory);
    }
}
```

GatewayToolRedisController 全文（两个角色 + 隔离证据 + 配置读回）：

```java
// test/test187/controller/GatewayToolRedisController.java —— 网关与工具服务两个角色，各打各的 Redis 实例
package test.test187.controller;

import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 两个服务角色共用一个进程（学习态单工程口径）：
 * 网关限流计数 -> 台账实例（@Qualifier 指名，Lua 原子"计数+首次过期"）；
 * 工具服务审计 -> 台账实例（list 链）；主实例只做对照读（隔离证据）。
 * 学习态同机 db 0/1 演示路由机制；生产 = 两实例分部署，代码零改动。
 */
@RestController
@RequestMapping("/test187")
public class GatewayToolRedisController {

    /**
     * 原子"计数+首次过期"：INCR 与 EXPIRE 在服务端单线程一次执行——
     * 正文 §5.2 的两步写法（increment 再 expire）在两步之间挂掉会留下永不过期的键，
     * 这正是"响应式模板层没有事务、原子组合只有 Lua"（06 夹 01 篇 §3）的落点。
     */
    private static final RedisScript<Long> INCR_WITH_TTL = RedisScript.of(
            "local c = redis.call('INCR', KEYS[1]) "
                    + "if c == 1 then redis.call('EXPIRE', KEYS[1], 60) end "
                    + "return c", Long.class);

    /** 主实例模板：自动装配 Bean（绑 @Primary 工厂，db 0） */
    private final ReactiveStringRedisTemplate mainRedis;

    /** 台账实例模板：@Qualifier 指名注入——两个 Redis 的使用处一眼可辨 */
    private final ReactiveStringRedisTemplate rateLimitRedis;

    /** 台账实例工厂引用：配置读回端点用它取"工厂实际拿到的定位" */
    private final LettuceConnectionFactory rateLimitFactory;

    public GatewayToolRedisController(
            // 主实例模板按自动装配 Bean 的名字指名注入：台账模板 Bean 在场时同类型 Bean 有两个，
            // 类型解析撞车，名字是唯一裁判（这正是"名字条件"契约的消费端形态）
            @Qualifier("reactiveStringRedisTemplate") ReactiveStringRedisTemplate mainRedis,
            @Qualifier("rateLimitRedisTemplate") ReactiveStringRedisTemplate rateLimitRedis,
            @Qualifier("rateLimitRedisConnectionFactory") LettuceConnectionFactory rateLimitFactory) {
        this.mainRedis = mainRedis;
        this.rateLimitRedis = rateLimitRedis;
        this.rateLimitFactory = rateLimitFactory;
    }

    /** 网关限流计数：一次 Lua 完成 INCR + 首次 EXPIRE（原子），60 秒窗口 */
    @PostMapping("/limit/{userId}")
    public Mono<LimitView> limit(@PathVariable String userId) {
        String key = "test187:rate:" + userId;
        return rateLimitRedis.execute(INCR_WITH_TTL, List.of(key), List.of())
                .next()   // Flux<Long> -> Mono<Long>：脚本返回单个整数
                .map(count -> new LimitView(key, count, count == 1));
    }

    /** 工具服务审计：追加一条到台账实例的审计链（list），返回当前链长 */
    @PostMapping("/audit")
    public Mono<AuditView> audit(@RequestBody AuditRequest request) {
        String entry = request.agentId() + "->" + request.tool();
        return rateLimitRedis.opsForList().rightPush("test187:audit", entry)
                .map(size -> new AuditView(size, entry));
    }

    /** 审计链读回：合规随时拉全量账本 */
    @GetMapping("/audit")
    public Mono<AuditListView> auditList() {
        return rateLimitRedis.opsForList().range("test187:audit", 0, -1)
                .collectList()
                .map(AuditListView::new);
    }

    /** 隔离证据：台账实例写、主实例读同一逻辑 key——主实例读空才证明路由真的分开了 */
    @GetMapping("/routing-proof")
    public Mono<RoutingProof> routingProof() {
        String key = "test187:proof:route";
        return rateLimitRedis.opsForValue().set(key, "ledger-write")
                .then(rateLimitRedis.opsForValue().get(key))
                .flatMap(ledgerRead -> mainRedis.opsForValue().get(key)
                        .map(mainRead -> new RoutingProof(key, ledgerRead, mainRead,
                                mainRead == null))
                        // 主实例读空是空 Mono：defaultIfEmpty 把"读不到"落成可见的 null
                        .defaultIfEmpty(new RoutingProof(key, ledgerRead, null, true)));
    }

    /** 双实例配置读回：主实例属性面 + 台账实例工厂面——切部署形态前后各跑一遍对账 */
    @GetMapping("/redis/configs")
    public Mono<DualConfigView> configs() {
        // 工厂面读回：工厂实际拿到的连接定位与 commandTimeout（builder 给什么读回什么）
        var ledgerCfg = rateLimitFactory.getStandaloneConfiguration();
        LettuceClientConfiguration ledgerClient = rateLimitFactory.getClientConfiguration();
        return Mono.just(new DualConfigView(
                ledgerCfg.getHostName(), ledgerCfg.getPort(), ledgerCfg.getDatabase(),
                ledgerClient.getCommandTimeout().toString(),
                rateLimitFactory.getShareNativeConnection()));
    }

    public record AuditRequest(String agentId, String tool) {}
    public record LimitView(String key, long count, boolean firstInWindow) {}
    public record AuditView(long chainLength, String entry) {}
    public record AuditListView(java.util.List<String> chain) {}
    public record RoutingProof(String key, String ledgerRead, String mainRead,
                               boolean routedApart) {}
    public record DualConfigView(String host, int port, int database, String commandTimeout,
                                 boolean shareNativeConnection) {}
}
```

✅ **跑一下**：

```bash
# 1) 网关限流计数：同一用户连打三次（Lua 原子"计数 + 首次过期"，60 秒窗口）
for i in 1 2 3; do curl -s -X POST http://localhost:<端口>/test187/limit/u1; echo; done
# 2) 工具服务审计：追加两条到台账实例的审计链
curl -s -X POST http://localhost:<端口>/test187/audit \
  -H "Content-Type: application/json" -d '{"agentId":"fin-analyst","tool":"sql-query"}'
curl -s -X POST http://localhost:<端口>/test187/audit \
  -H "Content-Type: application/json" -d '{"agentId":"auditor","tool":"db-read"}'
# 3) 审计链读回
curl -s http://localhost:<端口>/test187/audit
# 4) 路由隔离证据：台账实例写、主实例读同一逻辑 key
curl -s http://localhost:<端口>/test187/routing-proof
# 5) 台账实例配置读回（db 1 / 独立 commandTimeout / 共享连接开关）
curl -s http://localhost:<端口>/test187/redis/configs
# 6) redis-cli 对照出口：db 0 与 db 1 各自的 key 清单（协议级隔离证据）
redis-cli -a "$REDIS_PASSWORD" -n 0 KEYS 'test187:*'
redis-cli -a "$REDIS_PASSWORD" -n 1 KEYS 'test187:*'
redis-cli -a "$REDIS_PASSWORD" -n 1 TTL test187:rate:u1
```

预期输出（1-3；count 协议级确定，审计条目按调用序固定）：

```
{"key":"test187:rate:u1","count":1,"firstInWindow":true}
{"key":"test187:rate:u1","count":2,"firstInWindow":false}
{"key":"test187:rate:u1","count":3,"firstInWindow":false}
{"chainLength":1,"entry":"fin-analyst->sql-query"}
{"chainLength":2,"entry":"auditor->db-read"}
{"chain":["fin-analyst->sql-query","auditor->db-read"]}
```

预期输出（4-6；`mainRead: null` 是隔离证据的核心字段）：

```
{"key":"test187:proof:route","ledgerRead":"ledger-write","mainRead":null,"routedApart":true}
{"host":"localhost","port":6379,"database":1,"commandTimeout":"PT2S","shareNativeConnection":true}
(empty array)
1) "test187:audit"
2) "test187:proof:route"
3) "test187:rate:u1"
(integer) 60
```

三张凭证怎么读：**routing-proof**——台账模板写 `ledger-write` 后，主实例模板（db 0）读同一逻辑 key 是 null，`routedApart: true` 就是"路由真的分开了"的机器可查凭证；**redis-cli 对照**——db 0 的 `test187:*` 是空数组、三条 key 全在 db 1、TTL = 60 证明 Lua 里的 `EXPIRE` 真的原子执行了（协议面绕开应用复核，巡检/排障的独立链路）；**configs**——`database: 1` + `commandTimeout: PT2S`（`Duration.toString` 形态，与 builder 设置值逐字一致）+ `shareNativeConnection: true`（多路复用还开着，连接数暴涨排查先看它）。对照试验（本批实跑）：把 `@Primary` 从主工厂上删掉再启动——应用**直接起不来**，报错正落在自动装配的模板方法上：`Parameter 0 of method reactiveStringRedisTemplate in DataRedisReactiveAutoConfiguration required a single bean, but 2 were found`——两个工厂候选无主，模板 Bean 不知道绑谁；`@Primary` 不是习惯用语，是双实例装配的**必需件**，而且这份错在启动期 fail-fast，不会拖到运行期才静默串库。失败排查：limit 计数不涨 → 打错了实例，`redis-cli -n 1 KEYS 'test187:*'` 看 key 真身在哪个库；启动报"required a single bean, but 2 were found" → 要么主工厂丢了 `@Primary`（对照试验那条），要么主实例模板忘了 `@Qualifier` 指名注入（同类型两个 Bean 时名字是唯一裁判）。

❓ **一问自查**：test186 的形态取证与 test187 的路由隔离证据，分别替架构决策的哪一步提供"机器可查的账"？（→ 形态取证管"切部署形态前后，运行时真连的是哨兵/集群吗"——yaml 改完、发布单签发前要的证据；路由隔离管"分实例后，台账真没写进缓存实例吗"——审计要的"路由真的分开了"的证据。两个端点都是只读的，挂进发布前检查单/定时巡检都安全。）


## 10. 适用场景与不适用场景

### 适用场景

- **生产级 Agent 系统**：需要高可用、独立扩展、独立部署
- **多团队协作**：AI 团队、工具团队、基础设施团队各管一面
- **高并发场景**：不同组件有截然不同的负载模式
- **多模型环境**：需要统一的 LLM Gateway 管理多个模型提供商
- **严格合规要求**：需要服务级隔离、独立审计、故障爆炸半径可控
- **持续迭代**：需要各服务独立发布、灰度、回滚

### 不适用场景

- **MVP/原型阶段**：验证概念时单体更高效，微服务引入不必要的复杂度
- **单团队小项目**：1-3 人团队管理 5+ 微服务会陷入运维泥潭
- **低流量内部工具**：日均调用不超过千次，拆分后通信开销大于收益
- **学习项目**：理解 Spring AI 核心概念时不需要分布式复杂度
- **极简 Agent**：只有对话能力、没有工具调用和 RAG 的简单 Agent


## 11. 本章总结

| 概念 | 一句话 |
|------|--------|
| **微服务化** | 按资源需求和变更频率拆分，让每个组件独立扩展和部署 |
| **Agent Service** | 推理编排中心——ChatClient + Advisor 链 + 记忆管理，网络 IO 密集型 |
| **Tool Service** | 工具执行引擎——远程工具提供者，有独立安全边界和审计 |
| **LLM Gateway** | 模型调用唯一出口——API Key 注入、Token 计量、模型路由 |
| **RAG Service** | 检索增强服务——向量检索 + 重排序，IO 密集型 |
| **Embedding Service** | 向量化计算——可独立部署在 GPU 机器上 |
| **同步通信** | REST/gRPC——实时调用、低延迟场景 |
| **异步通信** | 消息队列——长耗时工具、日志上报、审计写入 |
| **AI API Gateway** | 统一入口——认证、限流、路由、SSE 代理 |
| **Spring Cloud** | 服务注册发现（Nacos）+ 配置中心 + 熔断降级（Resilience4j）|
| **HPA** | 水平自动扩展——按 CPU + 自定义指标（如活跃对话数）动态扩展 |
| **拆分原则** | 变更频率不同、资源需求不同、安全边界不同时才拆分 |

### 合上书自测

1. Agent Service 把工具做成远程服务时，本地靠哪个类桥接？它必须实现 `ToolCallback` 的哪两个方法、各自吃什么吐什么？
2. `SearchRequest.builder()` 不设 `topK` 和 `similarityThreshold`，实际生效值分别是多少？
3. 工具名为什么禁止点号？工具名最终出现在发给模型 API 的哪个字段里？
4. "Agent Service → LLM Gateway 用 REST+SSE，Agent Service → Tool Service 用 gRPC"——这道通信选型题的判据是哪两问？
5. Agent Service 的 HPA 为什么用「CPU + 活跃对话数」双指标？只用 CPU 指标会在什么场景失效？


> **上一篇**：[00-管控分离架构](00-管控分离架构.md) — 控制面与数据面的架构分离，微服务拆分是数据面内部进一步的解耦。
>
> **下一篇**：[03-全链路可观测性](03-全链路可观测性.md) — 微服务拆分后，跨服务追踪和监控变得至关重要。
>
> **想深入**：[05-多页面流式响应与会话管理](05-多页面流式响应与会话管理.md) — SSE 在网关层的代理和连接管理。
>
> **想深入**：消息队列选型（Kafka vs RabbitMQ vs RocketMQ vs Pulsar）与事件骨干的生产级机制，见 [教程 07-Kafka事件骨干/00-Kafka全景与核心概念]（10 篇）；跨服务 Trace 在 HTTP/消息边界的传播机制，见 [教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]。

## 变更史

- 2026-11-14：新增 §9「企业级应用场景」（速查总表 15 行行业场景 + 六个重点场景 × test110 自包含基础 demo，全部 /tmp Boot 工程实跑取证、零真实 LLM 调用——模型上游由桩上游扮演）；原 §9/§10 顺移为 §10/§11。顺带实证修正两处照抄必炸缺陷：§3.3 网关入参 `JsonNode` → `ObjectNode`（`JsonNode.deepCopy()` 返回 `JsonNode`，赋给 `ObjectNode` 编译不过；`ObjectNode.deepCopy()` 才返回 `ObjectNode`），§6.2 配置中心 yaml `server-addr` 的 `${NACOS_HOST:nacos}` 被断行破坏（恢复为单行）。
- 2026-11-30：§9 末尾追加 Redis 融合子节（源：教程 06 夹 01-SpringBoot整合底座，主题"Agent 微服务拆分后，Redis 底座怎么随服务走"）：融合底座知识块（starter 三层接力 / 四 Bean 与让位契约 / 响应式无事务只有 Lua / 配置项常用八项 / 三形态只改 yaml / 双 Redis 手动 Bean 与让位条件实证 / health 分项与惰性建连）+ 两个重点场景 × test186 / test187 自包含 demo（会话服务 health 探活 + 形态取证；网关与工具服务双 Redis 手动 Bean + 路由隔离证据），全部 /tmp 全家桶 classpath 整体 javac 0 错误 + 真机 Redis 实跑取证。实证新沉淀：Boot 4.1 模板 Bean 让位按名字、连接工厂让位按类型（sources 实证）——双实例完整姿势 = 主工厂显式 @Bean + @Primary 顶上（删 @Primary 启动即 fail-fast 失败"required a single bean, but 2 were found"，本批对照试验实测），demo 附对照试验；全家桶 pom 的 spring-ai.version 已为 2.1.0，OpenAI 自动配置 exclude 家族补全 ResponsesChat / Decision 两件；全家桶带 security starter，默认链拦业务端点，Security 五件一并 exclude（本批实测）。既有内容零改动、既有锚点不动。
