# 项目 05：企业级 Agent 中台 — 02-LLM 网关独立

> **定位**：第一次拆分——LLM 调用从单体中剥离为独立的**网关模块**，统一计量、密钥收口、模型路由。这是三座烟囱合并后的第一次架构红利兑现。**网关代码完整可手写**。
>
> **学习态 vs 生产态**（对照 [00-需求分析与架构设计 §3.1]）：生产态中网关是独立进程（独立 Spring Boot 应用 + 独立端口）；本篇学习态把它落为 `demo.demo05.gateway` 包——**同一进程内的逻辑网关**，业务侧通过「同进程自环」（OpenAI 客户端 base-url 指向本应用自己的 `http://localhost:8081`）完成收口。凭证验签、模型路由、流式透传、usage 窥探计量等全部网关核心逻辑**一行不少**；拆分为独立进程时只需把 base-url 的主机端口改为网关进程，业务代码零变更——这正是本篇要让你亲手验证的"拆分缝"。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §LLM 网关]、[教程 04-企业级架构主干/07-成本治理与Token计量 §指标体系]、[教程 04-企业级架构主干/12-模型路由与降级]、[教程 04-企业级架构主干/02-全链路可观测性 §gen_ai 语义约定]」

---

## 1. 需求与上一版痛点（四问）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 所有 LLM 调用必须经过网关；每次调用可归因（业务线/用户/会话）；密钥三个月轮换；按业务线配置不同模型与预算 |
| **影响了哪些模块** | 新增 `demo.demo05.gateway` 网关包（学习态；生产态为独立 `llm-gateway` 服务）；`chat-core` 的 ChatModel 从"直连供应商"改为"经网关" |
| **架构如何演进** | 单体直连 → 网关收口：`chat-core → llm-gateway → 供应商`；网关统一鉴权/计量/路由 |
| **上一版痛点是什么** | 成本黑箱（账单无法按业务线拆分）、密钥散乱、供应商锁定、单进程故障域混合 |

由于走 OpenAI 兼容协议，这一步业务侧**零代码变更**（只改 base-url 配置），这正是当初选择 OpenAI 兼容路线的远见（ADR-005）。

### 1.1 本节核对（四问）

- 四问覆盖完整（需求/模块/演进/痛点），"零代码变更"论断与 §3.10 的实际做法（只改 yaml）一致。

## 2. 架构演进

```mermaid
flowchart LR
    subgraph BEFORE["v1：直连"]
        APP1["chat-core<br/>cs/km/da 模块"] -->|各自持有 Key| L1["DeepSeek"] & L2["OpenAI"] & L3["vLLM 内部"]
    end

    subgraph AFTER["v2：网关收口"]
        APP2["chat-core"] -->|"OpenAI 兼容协议<br/>+短期凭证"| GW["gateway 包（学习态同进程）<br/>鉴权/计量/路由"]
        GW --> L1 & L2 & L3
        GW -- "metrics(business_line标签)" --> M["Actuator 指标端点"]
        GW -- "audit log" --> DB["计量日志"]
    end

    BEFORE -->|拆分| AFTER
    style BEFORE fill:#ffebee
    style AFTER fill:#e8f5e9
```

**为什么要先讲清"同进程自环"**（本篇学习态的关键机制，也是最容易迷惑的点）：

- **原理**：OpenAI 兼容协议的本质是"HTTP + 特定 JSON 结构"。`spring-ai-starter-model-openai` 只关心 base-url 指向谁，不关心对端是远端进程还是本进程——把 base-url 指向 `http://localhost:8081`（本应用自己），请求就会经 loopback 网卡走一遍完整的 HTTP：客户端（OpenAI ChatModel）→ 服务端（网关 RouterFunction）→ 验签 → 路由 → WebClient 出网到真实供应商。
- **这样做的收益**：业务侧"零代码变更"的教学点原样保留；网关的透传、窥探、计量代码与生产态**逐字节相同**——你练的就是生产代码。
- **不这样做会怎样**：如果把网关降级成"业务进程内的一个工具类"（直接方法调用），鉴权/透传/流式处理的教学点全部失真，v5 跨服务 Trace、v8 容灾演练也没有了物理承接点。
- **WebFlux 安全性**：loopback 自调用是两个独立的 Netty socket（客户端连接池 → 服务端 EventLoop），不存在同线程自阻塞死锁；全程非阻塞，与生产态行为一致。
- **生产态拆分**：把 `gateway` 包整体搬进独立工程、独立端口，业务侧把 base-url 改成 `http://gateway-host:port`——仅此而已。

> **学习态**：网关 = `demo.demo05.gateway` 包 + 8081 自环；**生产态**：`llm-gateway` 独立进程独立端口。接口缝 = OpenAI 兼容 HTTP 契约。

### 2.1 本节核对（架构演进图）

- AFTER 图中三供应商的箭头全部从网关出发（收口完整）；`chat-core` 不再直连任何供应商。
- 网关出边仅三条：供应商转发 + Actuator 指标 + 计量日志，无多余职责边（与 §3.1 职责表一致）。

## 3. 网关设计

### 3.1 职责边界（做什么/不做什么）

| 做 | 不做 |
|----|------|
| 请求鉴权（业务线短期凭证） | Prompt 处理（业务侧自理，网关透传） |
| 模型路由（按业务线配置路由到不同供应商/模型） | 工具执行（工具在中台的 tool-service，未来迭代） |
| Token 计量与归因（gen_ai 语义约定） | 记忆/会话（业务侧） |
| 供应商密钥保管与轮换 | 检索（RAG 数据面） |
| 降级与故障切换（[教程 04-企业级架构主干/12-模型路由与降级 §5 降级链设计]，v8 深化） | Prompt 缓存（语义缓存属业务层优化，附录 07） |
| usage 流式计量（SSE 尾包的 usage 帧捕获） | |

**边界设计原则**：网关是"数据面基础设施"，保持薄与稳；策略（路由规则本身）由配置驱动，v3 起接受 Control Plane 下发。

### 3.2 依赖增量（学习态单工程，不再有独立 pom）

**先答三问**：本篇要新增什么依赖、为什么？

- **`spring-boot-starter-actuator`（本篇必需）**：它是干什么的？——暴露 `/actuator/health`、`/actuator/metrics` 等运维端点，让 `MeterRegistry` 里的计数器能被查出来。为什么此刻需要？——网关的本轮使命是"计量收口"，计了量却看不见等于没计；v1 没有任何计量需求所以没引它，这就是"按迭代引入"的边界。学习态验证用 `/actuator/metrics`（JSON）即可，零额外组件。
- **`micrometer-registry-prometheus`（推迟）**：Prometheus 格式指标端点属"观测栈建设"，v5 才是它的主场——本篇不引入（能晚则晚），届时再给完整依赖片段。

「需在 pom.xml 中添加依赖」：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

### 3.3 配置（增量进 `application-demo05.yaml`，不再新增配置文件）

**为什么**：单工程学习态只有一套两段式配置（`application.yaml` + `application-demo05.yaml`）；网关是包不是进程，自然没有自己的配置文件。新增三项——actuator 端点暴露（查计量）、指标应用标签（多维聚合时区分应用）、以及两个网关密钥环境变量占位（不落明文，硬性规则 9）：

```yaml
# application-demo05.yaml 追加
management:
  endpoints:
    web:
      exposure:
        include: health,metrics
  metrics:
    tags:
      application: demo05

# 网关密钥走环境变量（.env），yaml 中不出现明文：
#   GATEWAY_CREDENTIAL_SECRET  凭证签名密钥（HMAC）
#   GATEWAY_ADMIN_KEY          换取短期凭证的长期密钥
```

### 3.4 网关路由装配（不再有独立启动类）

**先答三问**：为什么这里没有 `LlmGatewayApplication`？——学习态单工程只有 `Demo05Application` 一个启动类（01 篇 §3.3）；网关是包，其 `@Configuration`/`@Component` 由包根启动类的组件扫描自动发现——**"多一个服务 = 多一个包"，而不是多一个 main 方法**。为什么用函数式路由？——见下方代码注释，这是全项目对"注解式 Controller"约定的唯一刻意偏离：

```java
package demo.demo05.gateway;

import demo.demo05.gateway.web.LlmGatewayHandler;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * 项目统一约定注解式 Controller；网关是唯一刻意偏离——代理透传场景需要直接控制
 * ServerRequest/ServerResponse 的流式响应体（DataBuffer 透传），函数式路由表达更直接。
 * 业务侧 Controller（01 篇 §3.11、03 篇 policy 下发监听等）一律注解式。
 * 生产态：整个 gateway 包搬入独立工程，本类原样带走。
 */
@Configuration
public class GatewayRoutes {

    @Bean
    public RouterFunction<ServerResponse> gatewayRoutes(LlmGatewayHandler handler) {
        return RouterFunctions.route(
                RequestPredicates.POST("/v1/chat/completions"), handler::proxy);
    }
}
```

### 3.5 请求上下文 `GatewayContext.java`

**先答三问**：①它是干什么的？——一次网关调用要打上四个归因标签（业务线/模型/供应商/会话），这个类把这些标签收敛到一个对象里，贯穿转发与计量全程。②为什么此刻需要？——v1 里 LLM 调用散在三处，没有统一归因载体；网关收口后所有调用经过同一个入口，才第一次"有地方"放这些标签。③为什么这么写？——普通 Web MVC 里可以用 ThreadLocal 存请求级状态，但 **WebFlux 铁律禁止 ThreadLocal**（一个 EventLoop 线程交替处理多个请求），所以用**显式参数传递**的不可变上下文对象，随调用链一路传下去。

一次调用要打上四个标签（业务线/模型/供应商/会话）并在流式场景下不丢——所有归因状态收敛到一个响应式安全的上下文对象：

```java
package demo.demo05.gateway.web;

import demo.demo05.gateway.route.ModelRoute;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.web.reactive.function.server.ServerRequest;

/** 网关请求上下文：验签还原的归因标签，贯穿转发与计量链路。 */
public final class GatewayContext {

    private final String credential;        // 短期凭证原文（仅用于验签）
    private final String requestedModel;    // 业务侧请求的模型名（可能被路由改写）
    private final ObjectMapper objectMapper;
    private String businessLine;            // 验签后还原 → 写入所有计量标签
    private String resolvedModel;           // 路由最终选定的模型名

    private GatewayContext(String credential, String requestedModel, ObjectMapper objectMapper) {
        this.credential = credential;
        this.requestedModel = requestedModel;
        this.objectMapper = objectMapper;
    }

    public static GatewayContext from(ServerRequest request, ObjectMapper objectMapper) {
        String auth = request.headers().firstHeader("Authorization");
        return new GatewayContext(auth == null ? "" : auth,
                request.queryParam("model").orElse(""), objectMapper);
    }

    public String credential() { return credential; }
    public String requestedModel() { return requestedModel; }
    public String businessLine() { return businessLine; }
    public void setBusinessLine(String businessLine) { this.businessLine = businessLine; }
    public String model() { return resolvedModel; }
    public void setResolvedModel(String resolvedModel) { this.resolvedModel = resolvedModel; }

    /** 路由可能把模型名改写成供应商侧的名字（如 deepseek-chat → internal-chat）。 */
    public String rewriteBodyFor(ModelRoute route, String originalBody) {
        try {
            JsonNode root = objectMapper.readTree(originalBody);
            if (root.isObject()) {
                ((ObjectNode) root).put("model", route.modelName());
                return objectMapper.writeValueAsString(root);
            }
        } catch (JsonProcessingException e) {
            // 非 JSON（或空体）：原样透传，路由只换 endpoint/key
        }
        return originalBody;
    }
}
```

### 3.6 鉴权：`security/CredentialVerifier.java`

**先答三问**：①它是干什么的？——验证调用方递来的短期凭证（格式 `businessLine.expiry.signature`，HMAC-SHA256 签名），并从凭证中**还原**业务线身份。②为什么此刻需要？——v1 的痛点是"密钥散乱、谁的调用说不清"；网关收口后，业务线身份必须来自**网关签发并可验证的凭证**，而不是请求参数里自报的字符串（自报=可以伪造）。③为什么这么写？——三个细节：签名比较用 `MessageDigest.isEqual`（常量时间比较，防时序攻击——逐字节提前返回会泄漏"第几位错了"）；过期判断在验签**之后**（先确认凭证没被篡改，再看时间）；HMAC 密钥从环境变量读（硬性规则 9：不落明文）。

```java
package demo.demo05.gateway.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/** 短期凭证验签：格式 businessLine.expiry.signature（HMAC-SHA256）。 */
@Component
public class CredentialVerifier {

    private static final String SECRET_ENV = "GATEWAY_CREDENTIAL_SECRET";

    public Mono<String> verify(String credential) {
        return Mono.fromCallable(() -> {
            String token = credential.replaceFirst("(?i)^Bearer ", "");
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new SecurityException("非法凭证格式");
            }
            String payload = parts[0] + "." + parts[1];
            long expiry = Long.parseLong(parts[1]);
            byte[] expected = signBytes(payload);
            // 常量时间比较，防时序攻击
            if (!MessageDigest.isEqual(expected, parts[2].getBytes(StandardCharsets.UTF_8))) {
                throw new SecurityException("凭证签名校验失败");
            }
            if (System.currentTimeMillis() > expiry) {
                throw new SecurityException("凭证已过期");
            }
            return parts[0];   // businessLine 从凭证还原，不可自报
        });
    }

    /** 供 CredentialIssuer 复用签名逻辑。 */
    public String sign(String payload) {
        return HexFormat.of().formatHex(signBytes(payload));
    }

    private byte[] signBytes(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    System.getenv(SECRET_ENV).getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 初始化失败", e);
        }
    }
}
```

### 3.7 模型路由：`route/ModelRoute.java` 与 `route/ModelRouter.java`

**先答三问**：①它们是干什么的？——`ModelRoute` 是"一次路由决策的结果"（供应商、模型名、端点、密钥四元组）；`ModelRouter` 是决策器，按业务线查路由表。②为什么此刻需要？——痛点三"供应商锁定"：v1 各模块写死 DeepSeek；有了路由表，"给数据线换便宜模型"变成改一行配置。③为什么这么写？——路由表放在 `AtomicReference<Map>` 里整体替换而不是逐项改：读侧永远拿到一致的完整快照（不会读到改了一半的路由表）；`applyRoutes` 的注释预告了 v3 控制面下发——这里就是 03 篇要接入的接口缝。

```java
package demo.demo05.gateway.route;

public record ModelRoute(
        String supplier,     // "deepseek" | "openai" | "vllm"
        String modelName,    // 供应商侧的模型名（可能被改写进 body）
        String endpoint,     // 供应商 API 端点
        String apiKey        // 供应商密钥——只存在于网关内存
) {}
```

```java
package demo.demo05.gateway.route;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

/** 模型路由：v2 读本地配置；v3 起改由 policy-service Push 下发（版本化）。 */
@Component
public class ModelRouter {

    private final AtomicReference<Map<String, RouteSpec>> routes = new AtomicReference<>(Map.of(
            "cs", new RouteSpec("deepseek", "deepseek-chat", "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY"),
            "km", new RouteSpec("openai", "gpt-4o-mini", "https://api.openai.com/v1", "OPENAI_API_KEY"),
            "da", new RouteSpec("vllm", "internal-chat", "http://llm-internal:8000/v1", "VLLM_API_KEY")
    ));

    public ModelRoute resolve(String businessLine, String requestedModel) {
        RouteSpec spec = routes.get().getOrDefault(businessLine, routes.get().get("km"));
        return new ModelRoute(spec.supplier(), spec.modelName(), spec.endpoint(),
                System.getenv(spec.keyEnvVar()));   // 密钥运行时读环境变量，不落配置/代码
    }

    /** v3 起由 policy-service 调用：版本单调 + 原子引用替换。 */
    public void applyRoutes(Map<String, RouteSpec> newRoutes) {
        routes.set(Map.copyOf(newRoutes));
    }

    public record RouteSpec(String supplier, String modelName, String endpoint, String keyEnvVar) {}
}
```

> **初学者实操提示**：路由表里的 `vllm/internal-chat`（数据线走内部自建模型）是生产态的示例。你本地多半没有 vLLM——学习态把 `da` 那行改成 DeepSeek 或另一个你真实持有 Key 的供应商即可（比如把 `endpoint` 换成 `https://api.deepseek.com/v1`、`modelName` 换成 `deepseek-chat`）。路由表的结构与替换机制才是知识点，表内容随你的真实资源而定。

### 3.8 核心转发：`web/LlmGatewayHandler.java`

**先答三问**：①它是干什么的？——网关的主处理器：验签 → 路由 → 注入真实供应商密钥转发 → 在透传流上"窥探" usage 尾包完成计量。②为什么此刻需要？——它是 v2 四个痛点（成本黑箱/密钥散乱/锁定/故障域）的集中解法落点：归因标签在这里打、供应商 Key 只在这里出现、模型在这里改写。③为什么这么写？——最难的不是转发是**流式计量**：SSE 响应必须边收边转发（不能等收完再给客户端，那就不是流式了），而 usage 在**流的最后一帧**——解法是在透传流上挂一个"窥探"算子（`map` 里只看不消费 DataBuffer），`doOnComplete` 时落账、`doOnCancel`（客户端断连）时记"计量丢失"。**DataBuffer 是引用计数对象，绝不能 `read()` 消费**（会移动读指针导致下游拿不到数据），窥探用 `asByteBuffer().duplicate()` 共享副本。

网关最难的不是转发，是**归因**——一次调用要打上四个标签并在流式场景下不丢：

```java
package demo.demo05.gateway.web;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import demo.demo05.gateway.route.ModelRoute;
import demo.demo05.gateway.route.ModelRouter;
import demo.demo05.gateway.security.CredentialVerifier;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Spring AI 2.0 / Micrometer —— 网关核心转发（WebFlux，全链路非阻塞）。
 * 函数式路由 handler（配合 §3.4 网关对注解式约定的唯一偏离，见 GatewayRoutes 注释）。
 */
@Component
public class LlmGatewayHandler {

    private final WebClient webClient;            // 连接池化的 WebClient
    private final MeterRegistry meterRegistry;
    private final CredentialVerifier credentialVerifier;
    private final ModelRouter modelRouter;
    private final ObjectMapper objectMapper;

    public LlmGatewayHandler(WebClient.Builder webClientBuilder,
                             MeterRegistry meterRegistry,
                             CredentialVerifier credentialVerifier,
                             ModelRouter modelRouter,
                             ObjectMapper objectMapper) {
        this.webClient = webClientBuilder.build();
        this.meterRegistry = meterRegistry;
        this.credentialVerifier = credentialVerifier;
        this.modelRouter = modelRouter;
        this.objectMapper = objectMapper;
    }

    public Mono<ServerResponse> proxy(ServerRequest request) {
        GatewayContext ctx = GatewayContext.from(request, objectMapper);
        // 请求体通常很小，缓冲一次以便改写 model 字段；响应是 SSE 流，不做缓冲
        return request.bodyToMono(String.class)
                .flatMap(body -> credentialVerifier.verify(ctx.credential())
                        .flatMap(bizLine -> {
                            ctx.setBusinessLine(bizLine);
                            // ① 路由：按业务线查模型路由表（v2 本地配置；v3 起控制面下发）
                            ModelRoute route = modelRouter.resolve(bizLine, ctx.requestedModel());
                            ctx.setResolvedModel(route.modelName());
                            // ② 转发：注入真实供应商密钥（业务侧永远拿不到）
                            meterRegistry.counter("gateway.llm.requests",
                                    "business_line", bizLine,                 // 归因标签 ①
                                    "model", route.modelName(),               // 归因标签 ②
                                    "supplier", route.supplier())             // 归因标签 ③
                                    .increment();
                            Flux<DataBuffer> upstream = webClient.post()
                                    .uri(route.endpoint() + "/chat/completions")
                                    .headers(h -> h.setBearerAuth(route.apiKey()))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(ctx.rewriteBodyFor(route, body))
                                    .retrieve()
                                    .bodyToFlux(DataBuffer.class);   // SSE 透传拿原始字节流
                            return ServerResponse.ok()
                                    .contentType(MediaType.TEXT_EVENT_STREAM)
                                    .body(BodyInserters.fromDataBuffers(
                                            usageMeteringInterceptor(upstream, ctx)));
                        }));
    }

    /** ④ usage 计量：透传流上挂"帧窥探"，捕获流式尾包的 usage 帧（网关最难点）。 */
    private Flux<DataBuffer> usageMeteringInterceptor(Flux<DataBuffer> body, GatewayContext ctx) {
        AtomicReference<Usage> usageRef = new AtomicReference<>();
        return body
                .map(buffer -> {
                    Usage parsed = peekUsageFrame(buffer);   // 只窥探不消费
                    if (parsed != null) usageRef.set(parsed);
                    return buffer;
                })
                .doOnComplete(() -> recordUsage(ctx, usageRef.get(), true))    // 正常完成
                .doOnCancel(() -> recordUsage(ctx, usageRef.get(), false));    // 断连：有 usage 记 usage，没有记"计量丢失"
    }

    /** Buffer 窥探：DataBuffer 是引用计数对象，不得消费（read 会移动读指针）。 */
    private Usage peekUsageFrame(DataBuffer buffer) {
        ByteBuffer bb = buffer.asByteBuffer().duplicate();   // 共享读指针副本
        byte[] bytes = new byte[bb.remaining()];
        bb.get(bytes);
        String frame = new String(bytes, StandardCharsets.UTF_8);
        if (frame.contains("\"usage\"") && frame.contains("prompt_tokens")) {
            return parseUsage(frame);
        }
        return null;
    }

    /** SSE 尾帧形如：data: {"choices":[{"index":0,"delta":{"content":""},"finish_reason":"stop"}],"usage":{"prompt_tokens":120,"completion_tokens":34}}\n\n */
    private Usage parseUsage(String frame) {
        try {
            int idx = frame.indexOf("data:");
            String json = idx >= 0 ? frame.substring(idx + 5).trim() : frame;
            JsonNode usage = objectMapper.readTree(json).path("usage");
            if (usage.isMissingNode()) return null;
            return new Usage(usage.path("prompt_tokens").asLong(0),
                    usage.path("completion_tokens").asLong(0));
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private void recordUsage(GatewayContext ctx, Usage usage, boolean complete) {
        if (usage != null) {
            // gen_ai 语义约定（教程 02-SpringAI核心机制/04-结构化输出 §gen_ai 语义约定详解、教程 03-React前端与AgenticUI/03-Agentic-UI设计 §Token 计量指标体系）
            // 网关本地 Usage record 只归因 input/output；若需把前缀缓存命中纳入成本归因，
            // 可对接 Spring AI 的 org.springframework.ai.chat.metadata.Usage（getCacheReadInputTokens()/getCacheWriteInputTokens()）
            meterRegistry.counter("gen_ai.client.token.usage",
                    "business_line", ctx.businessLine(),
                    "model", ctx.model(),
                    "gen_ai.token.type", "input").increment(usage.promptTokens());
            meterRegistry.counter("gen_ai.client.token.usage",
                    "business_line", ctx.businessLine(),
                    "model", ctx.model(),
                    "gen_ai.token.type", "output").increment(usage.completionTokens());
        } else if (!complete) {
            meterRegistry.counter("gateway.llm.usage.missed",
                    "business_line", ctx.businessLine()).increment();
        }
    }

    record Usage(long promptTokens, long completionTokens) {}
}
```

**流式计量设计要点**（ADR-006）：usage 以流式尾包帧为准；断连拿不到 usage 时记"计量丢失"事件并告警——不做估算兜底（估算数据进入财务报表后无法审计）。

### 3.9 短期凭证签发：`security/CredentialIssuer.java` + `web/CredentialIssuerController.java`

**先答三问**：①它们是干什么的？——`CredentialIssuer` 用长期密钥换取 15 分钟短期凭证（验签逻辑与 §3.6 复用同一个 HMAC）；`CredentialIssuerController` 把它暴露成 HTTP 端点。②为什么此刻需要？——密钥收口的最后一环：供应商 Key 从此只活在网关进程里，业务进程只持有短期凭证（泄漏窗口 ≤ 15 分钟）。③为什么这么写？——签发前对长期密钥同样做常量时间比较；TTL 是显式常量（15 分钟，ADR-007 权衡安全时效与签发开销）；学习态下这个 Controller 跑在本应用 8081 上，生产态随 gateway 包搬走——你 curl 它拿凭证、再拿凭证打网关，与生产态流程完全一致。

```java
package demo.demo05.gateway.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/** 签发网关私有凭证（15 分钟 TTL，ADR-007）。业务进程内存中永远没有供应商 Key。 */
@Component
public class CredentialIssuer {

    private static final long TTL_MILLIS = 15 * 60 * 1000L;
    private final CredentialVerifier verifier;

    public CredentialIssuer(CredentialVerifier verifier) {
        this.verifier = verifier;
    }

    public Mono<Credential> issue(String businessLine, String longTermKey) {
        String adminKey = System.getenv("GATEWAY_ADMIN_KEY");
        if (adminKey == null
                || !MessageDigest.isEqual(longTermKey.getBytes(StandardCharsets.UTF_8),
                        adminKey.getBytes(StandardCharsets.UTF_8))) {
            return Mono.error(new SecurityException("长期密钥错误"));
        }
        long expiresAt = System.currentTimeMillis() + TTL_MILLIS;
        String payload = businessLine + "." + expiresAt;
        return Mono.just(new Credential(payload + "." + verifier.sign(payload), expiresAt));
    }

    public record Credential(String value, long expiresAt) {}
}
```

```java
package demo.demo05.gateway.web;

import demo.demo05.gateway.security.CredentialIssuer;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/credentials")
public class CredentialIssuerController {

    private final CredentialIssuer issuer;

    public CredentialIssuerController(CredentialIssuer issuer) {
        this.issuer = issuer;
    }

    @PostMapping
    public Mono<CredentialIssuer.Credential> issue(@RequestBody IssueRequest req) {
        return issuer.issue(req.businessLine(), req.longTermKey());
    }

    public record IssueRequest(String businessLine, String longTermKey) {}
}
```

```mermaid
sequenceDiagram
    participant Biz as agent-platform
    participant Auth as credential-issuer(网关内置)
    participant GW as llm-gateway
    participant Sup as LLM 供应商

    Biz->>Auth: POST /credentials (业务线身份 + 长期密钥)
    Auth->>Biz: 短期凭证（15min TTL，签名含 business_line）
    Biz->>GW: LLM 请求 + 短期凭证
    GW->>GW: 验签 → 还原 business_line
    GW->>Sup: 注入真实供应商 Key 转发
    Note over GW: 业务进程内存中永远没有供应商 Key

    Note over Biz,Auth: 与教程 02-SpringAI核心机制/07-MCP协议 §Credential Vault 的区别：<br/>本方案签发的是网关私有凭证<br/>（不要求供应商认 JWT——真实 Key 只在网关出网时注入）
```

### 3.10 chat-core 接入（零代码变更 + 同进程自环）

业务侧只改配置：base-url 指向**本应用自己**（学习态自环，原理见 §2）、api-key 换成网关签发的短期凭证：

```yaml
# application-demo05.yaml 修改原 spring.ai.openai 段
spring:
  ai:
    openai:
      base-url: http://localhost:8081     # 学习态自环：指向本应用的网关路由；生产态改为网关进程地址
      api-key: ${GATEWAY_SHORT_TERM_CREDENTIAL}   # 短期凭证（含业务线签名）
      chat:
        model: default          # Spring AI 2.0.0：无 options 中缀；具体模型由网关按业务线路由，body 里的 model 被改写
```

**原理**：`spring-ai-starter-model-openai` 会把 api-key 作为 `Authorization: Bearer ...` 头发送——正好是网关凭证验签的读取位置；请求经 loopback 打到本应用 `/v1/chat/completions`（§3.4 GatewayRoutes），被网关验签、改写 model、注入真实供应商 Key 后出网。**生产态拆分 = 把 base-url 的 `localhost:8081` 换成网关进程地址，Java 代码一行不动**。模块化单体内三条业务线各自持有独立凭证的细化（每个业务线一个 `ChatClient` Bean）留到 v6 命名空间强制注入时一并落地。

### 3.11 本节测试与验证（网关转发/鉴权/路由/流式计量）

**前置条件**：`GATEWAY_CREDENTIAL_SECRET`、`GATEWAY_ADMIN_KEY`、对应供应商 Key（`DEEPSEEK_API_KEY` 等）已 export；网关按 §3.2–3.9 手写并启动于 8081（与应用同进程，mvn spring-boot:run 即是网关）。

**材料 A——签发短期凭证**：

```bash
curl -X POST http://localhost:8081/credentials \
  -H "Content-Type: application/json" \
  -d '{"businessLine":"cs","longTermKey":"'"$GATEWAY_ADMIN_KEY"'"}'
# → {"value":"cs.1785690000000.<hmac>","expiresAt":1785690000000}
#   （expiry 与 expiresAt 为同一时刻；示例时间戳，实际为当前时间 + 15 分钟 TTL）
```

**材料 B——网关代理探针**：

```bash
curl -N -X POST "http://localhost:8081/v1/chat/completions" \
  -H "Authorization: Bearer $CRED_VALUE" -H "Content-Type: application/json" \
  -d '{"model":"default","messages":[{"role":"user","content":"你好"}],"stream":true}'
```

**材料 C——计量核对**（学习态用 Actuator JSON 端点，Prometheus 端点 v5 才引入）：

```bash
curl -s "http://localhost:8081/actuator/metrics/gateway.llm.requests?tag=business_line:cs"
# → {"name":"gateway.llm.requests","measurements":[{"statistic":"COUNT","value":1.0}],...}
curl -s "http://localhost:8081/actuator/metrics/gen_ai.client.token.usage?tag=business_line:cs"
# → input/output 两个 COUNT（按 gen_ai.token.type 标签区分），值 = 尾包 usage 帧的 token 数
```

**步骤与断言**：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 材料A 签发（正确长期密钥） | 返回三段式凭证 `businessLine.expiry.signature` |
| 2 | 材料A 用错误长期密钥重试 | 401/SecurityException「长期密钥错误」，不签发 |
| 3 | 材料B 代理（cs 凭证） | SSE 流正常返回；body 内 model 被改写为 deepseek-chat（§3.5 rewriteBodyFor） |
| 4 | 材料B 用伪造/过期凭证 | 验签失败拒绝转发（格式/签名/过期三分支，§3.6） |
| 5 | 材料C 计量核对 | `gateway.llm.requests`（business_line=cs）COUNT +1；`gen_ai.client.token.usage` 的 input/output 计数增量 = 尾包 usage 帧值 |
| 6 | 材料B 中途 Ctrl+C 断连且未收到 usage 尾包 | `gateway.llm.usage.missed{business_line="cs"}` +1（ADR-006：记丢失不估算） |
| 7 | 换 `businessLine:"da"` 签发并代理 | 路由到 vllm/internal-chat（§3.7 路由表）；`model` 标签为 internal-chat |

**失败排查**：
- 步骤 1 报 HMAC 初始化失败 → `GATEWAY_CREDENTIAL_SECRET` 未设置；
- 步骤 3 网关 502 → 供应商 endpoint/Key 环境变量名与 §3.7 RouteSpec 的 `keyEnvVar` 不一致；
- 步骤 5 usage 恒为 0 → 供应商尾包 usage 帧未含 `prompt_tokens` 关键字（peekUsageFrame 匹配不到）或流被上游聚合分帧截断；
- 步骤 6 无 missed 计数 → 断连未走到 `doOnCancel`（客户端 keep-alive 假断连）。

## 4. 验收标准

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 收口完整性 | 供应商账单调用量 = 网关计量总量（误差 < 1%，usage 丢失率 < 0.1%） |
| 2 | 归因报表 | 按业务线/模型/供应商三个维度的日报自动生成 |
| 3 | 密钥安全 | 业务进程（含其内存 dump）不含任何供应商 Key；Key 轮换不影响业务 |
| 4 | 流式计量 | 流式调用（含中途断连）均有计量或计量丢失事件 |
| 5 | 路由生效 | 数据线路由到廉价模型、客服线路由到 DeepSeek，按配置即时切换 |
| 6 | 无阻塞 | 网关线程池无 block（指标 `reactor.blocking.ops` = 0） |

### 4.1 全篇回归验证（网关整体验收）

> 探针与计量核对材料已上移至 §3.11；本节只做跨验收项的整体回归。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | agent-platform 按 §3.10 改 yaml 指向网关，跑一轮 `/da/chat` | 端到端 SSE 正常；`gateway.llm.requests` 按 da 归因（业务侧零代码变更，验收项 1/5） |
| 2 | 对比当日供应商账单与 `gen_ai.client.token.usage` 汇总 | 误差 < 1%；`usage.missed` 占比 < 0.1%（验收项 1/4） |
| 3 | 检查业务进程环境与 heap | 无供应商 Key 明文（只有 15 分钟短期凭证，验收项 3） |
| 4 | 按 business_line/model/supplier 三标签查 `/actuator/metrics` | 三维均可出数（验收项 2）；生产态接 Prometheus 后同样三标签聚合（v5） |

**失败排查**：账单对不平 → 优先查 `usage.missed` 与非流式路径未计量；业务进程出现供应商 Key → 业务侧 yaml 未按 §3.10 替换 api-key。

## 5. 本迭代的 ADR

| # | 决策 | 理由 |
|---|------|------|
| ADR-005 | 网关对外暴露 OpenAI 兼容协议 | 业务侧 chat-core 零代码变更完成迁移；未来换网关实现（LiteLLM/Higress）也平滑 |
| ADR-006 | usage 计量以"流式尾包帧"为准，缺失时记丢失事件并告警 | 不做估算兜底——估算数据进入财务报表后无法审计 |
| ADR-007 | 短期凭证 15 分钟 | 与教程 02-SpringAI核心机制/07-MCP协议 的 Credential Vault 方案闭环（本版本网关侧换取真实 Key），权衡安全时效与签发开销 |

### 5.1 本节核对（ADR）

- 三条 ADR 各自可回指正文落点：ADR-005→§3.10 零代码变更、ADR-006→§3.8 `usageMeteringInterceptor`、ADR-007→§3.9 TTL 常量 15 分钟。
- 编号 ADR-005~007 与 [13-ADR架构决策记录] 总索引不冲突。

## 6. v2 的痛点（驱动下一迭代）

网关解决了"数据面收口"，但治理问题开始显形：

1. **配置三处漂移**：模型路由表在网关配置、系统提示词在类路径文件、工具开关在业务代码——改一个 Prompt 要跨两个团队三个地方
2. **策略无版本**：上周改的提示词把客服满意度改崩了，想回滚——发现没有历史版本
3. **变更无灰度**：任何配置变更都是"全量即时生效"，出问题只能靠手速回改

这些痛点指向"配置与策略需要集中管理、版本化、可灰度"——**Control Plane 建设**。→ [03-ControlPlane建设.md](03-ControlPlane建设.md)

### 6.1 本节核对（v2 痛点衔接）

- 三条痛点与本篇实现一致：路由表确在网关本地（§3.7）、提示词确在业务侧 switch 常量（01 篇 §3.9）、配置确无版本化机制。
- 三条痛点均能由 03 篇 Control Plane 解答（配置集中/版本化/灰度）。
