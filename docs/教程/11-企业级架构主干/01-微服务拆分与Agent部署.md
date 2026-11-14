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
