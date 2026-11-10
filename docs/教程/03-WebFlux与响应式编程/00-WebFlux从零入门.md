# WebFlux 从零入门：响应式 Web 框架的第一课

> **定位**：本系列**第一篇**，面向**从未接触过响应式编程的 Java 开发者**，从"为什么需要 WebFlux"讲到"能独立写出一个流式 SSE 接口"。无需任何前置——本文自带 Mono/Flux 最小铺垫；读完若需操作符全集，继续 `[教程 03-WebFlux与响应式编程/01-Reactor核心]`；只关心"新项目该选 WebFlux 还是 MVC"的选型问题，可直接跳读 [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]（不依赖本夹后续各篇）。技术栈锁定：Spring Boot 4.1.0（Spring Framework 7.0.8）+ reactor-core 3.8.6（Boot 4.1.0 管理 `reactor-bom 2025.0.6`）。


## 1. 为什么会有 WebFlux：从线程模型说起

### 1.1 传统 Servlet 模型（Spring MVC）的困境

你写了多年的 Spring MVC，本质是这个模型：

```mermaid
sequenceDiagram
    participant C as 客户端
    participant T as Tomcat 线程池(200线程)
    participant D as 数据库/下游
    C->>T: HTTP 请求
    T->>D: 同步查询(阻塞 500ms)
    Note over T,D: 线程干等，什么都不做
    D-->>T: 返回数据
    T-->>C: HTTP 响应
```

关键矛盾：**一个请求占用一个线程，线程在等 I/O 时完全闲置**。Tomcat 默认 200 线程，意味着最多 200 个并发请求。如果每个请求要等 LLM 返回 30 秒，第 201 个用户直接被拒绝。

线程是昂贵资源：每个线程约 1MB 栈内存，线程间上下文切换有内核开销。**用 200 个昂贵的线程去"排队等 I/O"，是资源的巨大浪费。**

### 1.2 WebFlux 的答案：少量线程 + 事件循环

WebFlux 基于 Reactor Netty，用 **EventLoop（事件循环）** 模型：极少量线程（默认 = CPU 核数）通过非阻塞 I/O 同时服务成千上万个连接。

```mermaid
sequenceDiagram
    participant C1 as 客户端1
    participant C2 as 客户端2
    participant E as EventLoop线程(仅数个)
    participant D as 数据库/LLM(非阻塞客户端)
    C1->>E: 注册连接 + 回调
    C2->>E: 注册连接 + 回调
    E->>D: 发起非阻塞请求
    Note over E: 立即切去处理其他连接<br/>不等待任何 I/O
    D-->>E: 就绪事件触发回调
    E-->>C1: 响应
    E-->>C2: 响应
```

**一句话总结**：MVC 用"人多（线程多）"换吞吐，WebFlux 用"人不等（非阻塞）"换吞吐。这就是 Agent 场景选 WebFlux 的根本原因——LLM 调用是典型的长 I/O 等待，WebFlux 让服务器在等 LLM 的同时能继续服务其他用户。

### 1.3 适用场景与不适用场景

**适用场景**：
- LLM Agent 服务：大量长连接、SSE 流式输出、单次推理动辄数秒到数十秒
- 高并发 I/O 密集型 API 网关：聚合多个下游服务
- 实时推送：聊天、通知、协作编辑

**不适用场景**：
- CPU 密集型计算（少数 EventLoop 线程会被算力占满，反而更糟）
- 团队代码强依赖阻塞库（JDBC、老旧 SDK）且无法替换——半阻塞的 WebFlux 比纯 MVC 更危险
- 简单 CRUD 内部管理系统：MVC 更直观，团队维护成本低


## 2. 最小可运行工程：5 分钟跑起来

### 2.1 pom.xml（与本项目 pom 一致）

```xml
<parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.1.0</version>
</parent>

<dependencies>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-webflux</artifactId>
    </dependency>
</dependencies>
```

注意：**不需要 web-starter（MVC）**，两者互斥；同时引入时 Boot 4 默认以 MVC 生效（可通过 `spring.main.web-application-type=reactive` 强制 WebFlux）。

### 2.2 启动类与第一个响应式接口

```java
// Spring Boot 4.1.0 / Spring Framework 7.0.8
package demo.demo01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@SpringBootApplication
public class Demo01Application {
    static void main(String[] args) {
        SpringApplication.run(Demo01Application.class, args);
    }
}

@RestController
class HelloController {

    @GetMapping("/hello")
    Mono<String> hello() {
        // 返回 Mono<String>：声明"未来会有一个 String"
        // 返回时连接不占线程，subscribe 发生在框架内部
        return Mono.just("Hello, WebFlux!");
    }
}
```

启动日志会看到 `Netty started on port 8080`（而非 Tomcat）——这就是 Reactor Netty 在工作。

`curl http://localhost:8080/hello` 返回 `Hello, WebFlux!`。

本节代码里出现的 Reactor API，真实规格如下（reactor-core 3.8.6，本地 jar `javap` 实证；后文不再重复）：

| 方法 | 参数 | 返回值 | 语义与陷阱 |
|---|---|---|---|
| `Mono.just(T data)` | data：要发射的值 | `Mono<T>` | **组装期立即捕获值**——写 `just(expensiveCall())` 时昂贵调用在组装行就执行了，与"订阅才执行"矛盾，延迟计算用 `fromSupplier` |
| `Mono.fromCallable(Callable<? extends T>)` | callable：订阅时执行的回调 | `Mono<T>` | 订阅才执行；**包阻塞调用的正解**（配 `subscribeOn` 切线程） |
| `Flux.fromIterable(Iterable<? extends T>)` | it：已有集合 | `Flux<T>` | 订阅后逐个发射集合元素 |
| `Flux.interval(Duration period)` | period：发射间隔 | `Flux<Long>` | 订阅时起每 period 发一个从 0 递增的数，**无限流**，跑在 parallel 调度器上——忘加 `take` 永不结束 |
| `Flux.take(long n)` | n：最多取的元素数 | `Flux<T>` | 取够 n 个即向上游发 cancel，流正常完成 |
| `Flux.map(Function<? super T,? extends V>)` | mapper：同步变换函数（入参元素、返回普通值） | `Flux<V>` | 逐元素同步变换；mapper 里禁止再返回 Mono/Flux（包错了用 flatMap） |

### 2.3 关键心智模型：Mono/Flux 是"待办清单"，不是"结果"

刚从 MVC 转过来的最大思维陷阱：

| MVC 思维 | WebFlux 思维 |
|---|---|
| 方法返回值 = 数据本身 | 方法返回值 = **数据的"配方"**（异步管道） |
| 方法执行完，数据已就绪 | 方法返回时**什么都没发生**，订阅（subscribe）时才执行 |
| 调下游 = 阻塞等结果 | 调下游 = 把"等结果后做什么"编入管道 |

```java
// MVC：立即执行，线程阻塞 500ms
String data = restTemplate.getForObject(url, String.class);

// WebFlux：立即返回（微秒级），数据到达后回调处理
Mono<String> dataMono = webClient.get().uri(url)
        .retrieve()
        .bodyToMono(String.class);   // 此时还没发请求！
```

「想深入 Mono/Flux 全部操作符？→ [教程 03-WebFlux与响应式编程/01-Reactor核心 §2]」


## 3. 两种路由写法：注解式与函数式

WebFlux 提供两套完全等价的暴露端点方式。

### 3.1 注解式（推荐入门）

和 MVC 几乎一样的注解（`@RestController/@GetMapping/@PostMapping/@PathVariable/@RequestBody`），只是方法返回 `Mono<T>` / `Flux<T>`：

```java
// Spring Boot 4.1.0
package demo.demo01.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.List;

@RestController
@RequestMapping("/api/agents")
class AgentController {

    // 1. 单值：Mono
    @GetMapping("/{id}")
    Mono<Agent> getAgent(@PathVariable String id) {
        return Mono.just(new Agent(id, "default-agent"));
    }

    // 2. 集合：Flux，序列化为 JSON 数组
    @GetMapping
    Flux<Agent> listAgents() {
        return Flux.fromIterable(List.of(
                new Agent("a1", "time-agent"),
                new Agent("a2", "chat-agent")));
    }

    // 3. 流式 JSON 数组：每个元素到达即推送，不等全部就绪
    @GetMapping(value = "/stream", produces = MediaType.APPLICATION_NDJSON_VALUE)
    Flux<Agent> streamAgents() {
        return Flux.interval(Duration.ofSeconds(1))     // 每 1 秒发一个数字
                .take(5)
                .map(i -> new Agent("a" + i, "agent-" + i));
    }

    record Agent(String id, String name) {}
}
```

三种返回方式的区别用一张表说清：

| 端点 | produces | 客户端体验 |
|---|---|---|
| `Mono<T>` | `application/json` | 等数据就绪后一次性收到 JSON |
| `Flux<T>` | `application/json` | 收到一个 JSON **数组**（默认聚合） |
| `Flux<T>` | `application/x-ndjson` 或 `text/event-stream` | **逐条流式**收到，先到先显示 |

**本节用到的 Spring 注解属性**（spring-web 7.0.8 sources 实证，以 `@GetMapping` 为例，`@PostMapping/@RequestMapping` 同族）：

| 属性 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `value` / `path` | `String[]` | `{}` | 映射路径，二者互为 `@AliasFor`（写哪个等价） |
| `produces` | `String[]` | `{}` | 声明响应媒体类型——**上表"流式还是聚合"就是由它决定的** |
| `params` | `String[]` | `{}` | 请求参数过滤条件（如 `"type=chat"` 才命中） |
| `headers` | `String[]` | `{}` | 请求头过滤条件 |
| `consumes` | `String[]` | `{}` | 请求体媒体类型过滤（POST 常用） |
| `name` | `String` | `""` | 映射名（仅监控/文档标识用） |
| `version` | `String` | `""` | **Spring Framework 7 新增**：API 版本协商 |

`@RestController` = `@Controller` + `@ResponseBody`：方法返回值直接写响应体，`Mono/Flux` 交给响应式编解码器异步产出（而不是走视图解析）。

### 3.2 函数式（RouterFunction）

不写注解，用 Lambda 组合"路由 + 处理器"：

```java
// Spring Framework 7.0.8：RouterFunction/ServerResponse 在
// org.springframework.web.reactive.function.server（已 jar tf 实证）
package demo.demo01.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import static org.springframework.web.reactive.function.server.RequestPredicates.*;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

@Configuration
class AgentRouter {

    @Bean
    RouterFunction<ServerResponse> agentRoutes() {
        return route()
                .GET("/fn/agents/{id}", accept(MediaType.APPLICATION_JSON),
                     req -> ServerResponse.ok()
                             .bodyValue("agent-" + req.pathVariable("id")))
                .POST("/fn/agents", req -> req.bodyToMono(String.class)
                     .flatMap(body -> ServerResponse.ok().bodyValue("created: " + body)))
                .build();
    }
}
```

**选型建议**：

| 维度 | 注解式 | 函数式 |
|---|---|---|
| 上手成本 | 低（MVC 迁移零成本） | 中 |
| 动态路由（运行时增删路由） | 不支持 | 天然支持 |
| 与 Spring AI 集成 | Controller 返回 `Flux<String>` 即 SSE | 需手写 |
| 小型网关/工具类端点 | 啰嗦 | 简洁 |

**本系列 Agent 项目主线用注解式**，函数式了解即可。

**函数式端点的核心 API 规格**（spring-webflux 7.0.8，javap 实证）：

| API | 签名要点 | 语义 |
|---|---|---|
| `RouterFunctions.route()` | 静态工厂，返回 `Builder` | 组合式路由入口（另有 `route(predicate, handler)` 单条注册、`nest()` 嵌套前缀） |
| `Builder.GET(String, HandlerFunction)` | 可再加 `RequestPredicate` 参数共 4 个重载 | 注册 GET 路由；`POST/PUT/DELETE` 同款 |
| `Builder.build()` | 返回 `RouterFunction<ServerResponse>` | 收口为交给 Spring 的路由定义 |
| `ServerResponse.ok().bodyValue(Object)` | `BodyBuilder.bodyValue` 返回 `Mono<ServerResponse>` | 200 + 响应体；`status(HttpStatusCode)` 换状态码 |
| `RequestPredicates.accept(MediaType...)` | 返回 `RequestPredicate` | 按 Accept 头过滤；`contentType/path/method` 同族 |
| `req.pathVariable(String)` / `req.bodyToMono(Class)` | `ServerRequest` 实例方法 | 取路径变量 / 请求体解成 Mono |

**为什么主线不选函数式（决策三问）**：注解式的价值在 MVC 迁移零成本、与 Spring AI 的 `Flux<String>` 返回即 SSE 直接兼容；函数式的独有价值是**运行时动态增删路由**（网关式场景）——Agent 控制台没有这个需求，为它引入函数式风格只增加团队阅读成本，所以"了解即可"。


## 4. WebClient：响应式的 HTTP 客户端

MVC 时代的 `RestTemplate`/`RestClient` 是阻塞的，在 WebFlux 里必须换 `WebClient`（已实证位于 `org.springframework.web.reactive.function.client.WebClient`）。

```java
// Spring Boot 4.1.0：webflux starter 已自带 WebClient，无需额外依赖
package demo.demo01.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
class WebClientConfig {

    @Bean
    WebClient llmWebClient() {
        return WebClient.builder()
                .baseUrl("https://api.deepseek.com")
                .defaultHeader("Authorization", "Bearer ${DEEPSEEK_API_KEY}") // 禁止硬编码密钥
                .build();
    }
}
```

> ★ 一致性核对（实证来源）：上面代码块里的 `"Bearer ${DEEPSEEK_API_KEY}"` **照抄会 401**——Java 字符串字面量里的 `${...}` 不会被 Spring 解析：占位符解析的唯一入口是 `PropertyResolver.resolvePlaceholders(String)`（spring-core 7.0.8 javap 实证），只作用于配置文件取值与 `@Value` 注入路径，对已经构造好的 String 对象无能为力。运行期真正发出的请求头就是字面量 `Bearer ${DEEPSEEK_API_KEY}`。落地写法：`@Value("${DEEPSEEK_API_KEY}") String apiKey` 注入字段后拼接，或 `System.getenv("DEEPSEEK_API_KEY")` 读取环境变量再拼。

典型调用：

```java
// GET：单个对象
Mono<String> resp = llmWebClient.get()
        .uri("/v1/models")
        .retrieve()                 // 拿到响应声明
        .bodyToMono(String.class);

// POST：发送 JSON，流式读回（SSE 逐块）
Flux<String> tokens = llmWebClient.post()
        .uri("/v1/chat/completions")
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of(
                "model", "deepseek-chat",
                "messages", List.of(Map.of("role", "user", "content", "你好")),
                "stream", true))
        .retrieve()
        .bodyToFlux(String.class);   // SSE 每条 data 到达即触发一次
```

**聚合多个下游**（WebFlux 的拿手好戏）：

```java
// 两个下游并行调用，总耗时 = max(而非 sum)
Mono<String> summary = llmWebClient.get().uri("/a").retrieve().bodyToMono(String.class);
Mono<String> profile = llmWebClient.get().uri("/b").retrieve().bodyToMono(String.class);

Mono<String> merged = Mono.zip(summary, profile)
        .map(t -> t.getT1() + " | " + t.getT2());
```

MVC 的写法只能串行：调下游 A（500ms）→ 调下游 B（300ms）→ 合并返回，总耗时 = 500 + 300 = 800ms。WebFlux 用 `zip` 把两个调用并行发出：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    B1["调下游A 500ms"] --> B3["zip 合并"]
    B2["调下游B 300ms"] --> B3
```

两个下游调用同时出发，`zip` 等两者都完成后合并——总耗时 = max(500, 300) = 500ms。同样拿两份数据，响应式省下的 300ms 不是优化出来的，是"不被串行写法浪费"出来的。

**WebClient 关键方法规格**（spring-webflux 7.0.8，javap 实证）：

| 方法 | 所属 | 签名要点 | 语义 |
|---|---|---|---|
| `builder()` / `create()` | `WebClient` 静态 | `create(String)` 带根地址 | 定制入口；无定制用 `create()` |
| `baseUrl(String)` | `Builder` | 链式返回 Builder | 相对 `uri()` 的补全基准 |
| `defaultHeader(String, String...)` | `Builder` | 每次请求自动携带 | 鉴权头放这里，别每个请求手写 |
| `get()` / `post()` | `WebClient` | 返回 `RequestHeadersUriSpec` / `RequestBodyUriSpec` | 选 HTTP 方法并进入 uri 声明 |
| `uri(String, Object...)` | `UriSpec` | 支持 `{placeholder}` 占位符，另有 URI/Map/Function 重载 | 声明目标地址——**此时仍未发请求** |
| `bodyValue(Object)` | `RequestBodySpec` | POJO 由 Jackson 编码为请求体 | POST/PUT 载荷（流式载荷用 `body(Publisher, Class)`） |
| `retrieve()` | `RequestHeadersSpec` | 返回 `ResponseSpec` | 声明"拿到响应后…"；4xx/5xx 默认抛 `WebClientResponseException` |
| `bodyToMono(Class)` / `bodyToFlux(Class)` | `ResponseSpec` | Class 或 `ParameterizedTypeReference` 泛型版 | 响应体解码；SSE 流用 bodyToFlux 逐条产出 |

按状态码定制错误：`ResponseSpec.onStatus(Predicate<HttpStatusCode>, Function<ClientResponse, Mono<? extends Throwable>>)`。

上面聚合例子里 `Mono.zip` 的真实签名：`zip(Mono<? extends T1>, Mono<? extends T2>)` 返回 `Mono<Tuple2<T1,T2>>`（8 元重载封顶；**任一源为空则整体空完成**，不抛错——空流会静默吞掉整个聚合结果）。


## 5. SSE 流式输出：Agent 的生命线

Spring AI 2.0 的 `stream()` 返回 `Flux<ChatResponse>`，WebFlux 让它天然变成 SSE。最小实现：

```java
// Spring Boot 4.1.0 + Spring AI 2.0.0
package demo.demo01.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@RestController
class ChatSseController {

    private final org.springframework.ai.chat.client.ChatClient chatClient;

    ChatSseController(org.springframework.ai.chat.client.ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<String> chat(@RequestParam String q) {
        return chatClient.prompt().user(q)
                .stream()                       // Flux<ChatResponse>
                .chatResponse()                 // 2.0 真实 API：取 ChatResponse 流
                .map(r -> r.getResult().getOutput().getText());
    }
}
```

测试：`curl -N "http://localhost:8080/chat/stream?q=讲个笑话"`，`-N` 禁用 curl 缓冲，能看到 token 逐个吐出。

**SSE 连接的生命周期**（一张时序图胜千言）：

```mermaid
sequenceDiagram
    participant B as 浏览器(EventSource)
    participant W as WebFlux(Netty)
    participant L as LLM(DeepSeek)
    B->>W: GET /chat/stream (Accept: text/event-stream)
    W->>L: POST /chat/completions (stream=true)
    loop 每个生成 token
        L-->>W: data: {...}
        W-->>B: data: "token"
    end
    L-->>W: data: [DONE]
    W-->>B: 连接正常关闭(流 complete)
```

**异常时的行为**：若 LLM 中途报错，`Flux` 进入 error 状态，WebFlux 会关闭 SSE 连接（客户端 `EventSource.onerror` 触发）。要做优雅降级（例如把已生成的部分内容包成错误帧发给前端），需在管道上接 `onErrorResume`：

```java
.onErrorResume(e -> Flux.just("[中断] 已生成内容结束：" + e.getMessage()));
```

「多页面/跨会话的 SSE 连接管理、断线重连？→ [教程 03-WebFlux与响应式编程/03-Sinks详解 §7] 与 [教程 11-企业级架构主干/05-多页面流式响应与会话管理]」


## 6. 错误处理：三种层次

### 6.1 管道内 onErrorXxx（首选，精确）

```java
chatClient.prompt().user(q).stream()
    .chatResponse()
    .map(...)
    .onErrorMap(e -> new AgentException("LLM 上游失败", e))  // 转换异常类型
    .retryWhen(reactor.util.retry.Retry.backoff(2,      // 指数退避重试
            java.time.Duration.ofMillis(500)));
```

**错误处理四件套规格**（reactor-core 3.8.6，javap 实证；Mono/Flux 同名同签名）：

| 方法 | 签名要点（重载变体） | 触发时机 | 语义 |
|---|---|---|---|
| `onErrorMap` | `(Function<Throwable, ? extends Throwable>)`；另有 `(Class<E>, Function<E,...>)` 按类型过滤 | 上游 error 时 | 异常翻译成业务异常，**不吞错** |
| `onErrorResume` | `(Function<Throwable, ? extends Publisher<T>>)`；另有 Class/Predicate 变体 | 上游 error 时 | 切换到备用流（可再调下游），异常被消费 |
| `onErrorReturn` | `(T fallbackValue)`；另有 Class/Predicate 变体 | 上游 error 时 | 固定值完成，异常被消费——**慎用**，会吞掉根因 |
| `retryWhen` | `(reactor.util.retry.Retry)` | 上游 error 时 | 按策略**重新订阅整段上游**——非幂等调用会重复副作用（重复计费） |

`Retry.backoff(long maxAttempts, Duration minBackoff)` 返回 `RetryBackoffSpec`，链式微调：`maxBackoff(Duration)` 封顶、`jitter(double)`（0~1，默认 0.5）、`transientErrors(boolean)`、`filter(Predicate<Throwable>)` 只重试特定异常。重试耗尽后向下游抛 `Exceptions.retryExhausted(...)` 产物（原始异常作 cause，`Exceptions.isRetryExhausted(Throwable)` 可判）。

### 6.2 @ExceptionHandler（全局兜底，MVC 同款）

```java
@RestControllerAdvice
class GlobalExceptionHandler {

    @ExceptionHandler(AgentException.class)
    Mono<org.springframework.http.ResponseEntity<String>> handle(AgentException e) {
        return Mono.just(ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(e.getMessage()));
    }
}
```

### 6.3 onErrorResume 降级（给流式接口用）

注意流式接口已经发出部分数据，`@ExceptionHandler` 无法"收回"已推送的内容，所以降级必须发生在管道内部（见上文第 5 节）。

```mermaid
stateDiagram-v2
    [*] --> 流式中
    流式中 --> 完成: complete
    流式中 --> 出错: error
    出错 --> 降级帧: onErrorResume 有效
    出错 --> 连接中断: 未处理
    降级帧 --> 完成
    完成 --> [*]
    连接中断 --> [*]
```


## 7. 线程与调度器：三条新手铁律

WebFlux 默认在 **少量 EventLoop 线程（reactor-http-nio-1..N）** 上执行你的管道代码。由此推出三条铁律：

**铁律 1：禁止在管道中直接调用阻塞代码。** 任何 `block()/Thread.sleep()/JDBC 调用` 都会卡死宝贵的 EventLoop，一个慢调用拖垮全服务。

```java
// 错误：占死 EventLoop
@GetMapping("/bad")
Mono<String> bad() {
    String r = blockingJdbcQuery();          // 阻塞 500ms，全服务受损
    return Mono.just(r);
}

// 正确：切换到弹性线程池执行阻塞段
@GetMapping("/good")
Mono<String> good() {
    return Mono.fromCallable(this::blockingJdbcQuery)
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()); // 阻塞隔离
}
```

**铁律 2：`subscribeOn` 管"从哪开始"，`publishOn` 管"在哪继续"。** 两者的真实签名与行为差异（reactor-core 3.8.6，javap 实证）：

| 方法 | 签名 | 影响范围 |
|---|---|---|
| `subscribeOn(Scheduler)` | 另有 `(Scheduler, boolean requestOnSeparateThread)` | **源头发射线程**——放链条任意位置效果相同，出现多次时最靠近源头者生效 |
| `publishOn(Scheduler)` | 另有 `(Scheduler, int prefetch)` | **它之后所有操作符**的执行线程；`prefetch` 控制下游向上游预取量（默认 256） |

> ★ 一致性核对（实证来源）：上表"另有"的两个重载**只在 Flux 上存在**——reactor-core 3.8.6 里 `Mono` 只有单参 `publishOn(Scheduler)` / `subscribeOn(Scheduler)`（javap 实证仅此一个重载，sources jar 第 4033 / 4605 行核对一致）；给 Mono 写 `subscribeOn(scheduler, true)` 直接编译不过。两参重载的语义描述本身正确，但仅适用于 Flux。

调度器工厂速查（`reactor.core.scheduler.Schedulers` 静态方法）：`parallel()`（CPU 核数条，纯计算）、`boundedElastic()`（上限 10 × CPU 核数、队列 100k，**阻塞隔离专用**；实测常量 `DEFAULT_BOUNDED_ELASTIC_SIZE/QUEUESIZE`，默认平台线程，虚拟线程需系统属性显式开）、`single()`（单线程串行）、`immediate()`（不切线程）、`fromExecutorService(ExecutorService)`（包装自建池）。

想深入了解调度器与背压？→ [教程 03-WebFlux与响应式编程/02-背压与流量控制 §2]。

**铁律 3：不要自己 subscribe 业务流。** WebFlux 框架是唯一订阅者；你在 Controller 里手动 subscribe 等于绕过响应链，日志/错误处理全部失控。


## 8. 常见新手陷阱

三个坑值得单独开一节讲透——它们险就险在"以为自己懂了"。每个坑都配有**可复现实验**（本机 /tmp 单文件程序，reactor-core 3.8.6 实跑，输出原文照录），你完全可以把代码抄进任意 main 方法里亲手引爆一次。

### 8.1 坑一：阻塞调用混进管道——它不报错，它只会"慢死"

**症状**：服务"活着但越来越慢"，所有接口延迟一起上涨，日志里**一条报错都没有**，CPU 占用还很低——线程既不多也不忙，就是在干等。

**为什么**：JDBC、`RestTemplate`、`Files.readAllBytes` 这类阻塞调用，卡住的是**少数几条 EventLoop**。阻塞的本质是"这条线程在 `socketRead` 上睡着了"，而 Reactor 对"普通阻塞调用"**没有任何探测手段**——它只认识 Publisher 信号，看不见你线程里的 sleep。对比坑三里显式 `block()` 的部分场景好歹会 fail-fast 抛错，混进管道的 JDBC **连错都不抛**，是最危险的一种。

**第一动作**：`jstack <pid>` 看那几条 `reactor-http-nio-*` 线程的栈——如果全停在同一个驱动的 `socketRead0` 上，实锤。修复套路：阻塞段包 `Mono.fromCallable(...)` + `.subscribeOn(Schedulers.boundedElastic())`（§7 铁律 1 的正确示例），或换响应式客户端。

**怎么自己验证**（/tmp 实测：`Schedulers.newSingle` 起一条线程模拟 1 条 EventLoop，实验类 `Lab3Starve` 的核心片段）：

```java
static void log(String s) {   // 完整文件 = 类壳 + main + 本方法
    System.out.println(java.time.LocalTime.now() + " [" + Thread.currentThread().getName() + "] " + s);
}
var loop = Schedulers.newSingle("reactor-http-nio");

Mono.just("订单数据")                       // 请求A：管道里藏了 2 秒"JDBC"
    .map(x -> {
        log("请求A进入 map：假装调 JDBC（Thread.sleep 2000）");
        try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
        return x + "-已处理";
    })
    .subscribeOn(loop)
    .subscribe(r -> log("请求A响应: " + r));

Mono.just("快数据")                         // 请求B：100ms 后才到的 1ms 快接口
    .map(x -> x + "-ok").subscribeOn(loop)
    .delaySubscription(java.time.Duration.ofMillis(100))
    .subscribe(r -> log("请求B响应: " + r));
```

/tmp 实测输出原文：

```
22:08:23.233193 [reactor-http-nio-1] 请求A进入 map：假装调 JDBC（Thread.sleep 2000）
22:08:25.250178 [reactor-http-nio-1] 请求A响应: 订单数据-已处理
22:08:25.250986 [reactor-http-nio-1] 请求B响应: 快数据-ok
```

100ms 后就该回来的请求 B，等到第 2018ms 才执行——被请求 A 白白卡了约 2 秒，全程零报错。真实服务里，同一条 EventLoop 上的**所有**请求（包括健康检查）一起遭殃。

顺带校准一个数字：EventLoop 到底有几条？Reactor Netty 默认 **max(CPU 核数, 4)** 条（reactor-netty-core 1.3.6 的 `LoopResources` 类初始化字节码：`Math.max(availableProcessors(), 4)`，系统属性 `reactor.netty.ioWorkerCount` 可覆盖）——不是"核数×2"，也不是固定 8 条。

「EventLoop 与阻塞的完整防御体系？→ [教程 03-WebFlux与响应式编程/06-线程模型与调度器 §5]」

### 8.2 坑二：把 Mono/Flux 当"构造即执行"

**症状**有两种：①「我 return 了 Mono，接口怎么白屏了？！」——管道没人订阅，什么都不会发生；②「这个接口怎么调了三次数据库？！」——同一根配方被订阅了三次，副作用跑了三遍。

**为什么**：回到 §2.3 的心智模型——Mono/Flux 是"配方"不是"菜"：组装只是把步骤写下来，**订阅才开火**；而且冷流**每个订阅者各炒一盘**。

**怎么自己验证**（/tmp 实测，实验类 `Lab1Cold` 核心片段）：

```java
System.out.println("[1] 组装开始");
Mono<String> recipe = Mono.fromSupplier(() -> {
    System.out.println("    >>> 昂贵调用真的执行了（当前线程: " + Thread.currentThread().getName() + "）");
    return "data";
});
System.out.println("[2] 组装完成——注意：上面还没有任何'昂贵调用'输出");
recipe.subscribe(v -> System.out.println("[4] 订阅1收到: " + v));
recipe.subscribe(v -> System.out.println("[6] 订阅2收到: " + v));
```

/tmp 实测输出原文：

```
[1] 组装开始
[2] 组装完成——注意：上面还没有任何'昂贵调用'输出
[3] 第一次订阅
    >>> 昂贵调用真的执行了（当前线程: main）
[4] 订阅1收到: data
[5] 第二次订阅同一个 Mono
    >>> 昂贵调用真的执行了（当前线程: main）
[6] 订阅2收到: data
[7] 结束——昂贵调用共执行了 2 次（每个订阅者各一次）
```

对照组：把 `fromSupplier` 换成 `Mono.just(capture())`，`capture()` 的打印在"组装对照"标记行**之前**就出现了——`just` 的参数在组装那一行就求值（§2 API 表的"组装期立即捕获值"）。想让"写了调用但不立即执行"，用 `fromSupplier`/`fromCallable`，别写 `just(昂贵调用())`。

**第一动作**：报"接口白屏"先查有没有手动 `subscribe` 或漏 return；报"副作用跑多遍"先查同一根链是否被多处订阅。深入实验 → [教程 04-Reactor响应式实操/09-冷热流与多订阅者 §3]

### 8.3 坑三：Controller 里手动 block()/subscribe()

**症状**：想在 Controller 里"先把 Mono 拿到手再返回"，写了 `someMono.block()`——以为 Reactor 会像教官一样当场骂你，结果**一半情况安静通过，一半情况抛 IllegalStateException**，全看运气。

**为什么**：`block()` 的 fail-fast 检查**只长在通用路径上**。reactor-core 3.8.6 里几个"值已经在手"的 Mono 实现类**重写了 block()，走短路，不做任何检查**（javap 反编译字节码）：

| 你写的 | block() 实际执行（javap -c 字节码） | 在 EventLoop 线程上调用 |
|---|---|---|
| `Mono.just(x).block()` | `return value;`（值组装时就抓好了） | **静默成功** |
| `Mono.fromCallable(c).block()` | `callable.call();`（当场把 c 跑了） | **静默执行阻塞代码** |
| `Mono.fromSupplier(s).block()` | `supplier.get();` | **静默执行** |
| `Mono.delay(...)`/`create(...)`/`defer(...)` 等 `.block()` | 通用路径 → 检查线程名单 | **抛 IllegalStateException** |

通用路径的检查（javap -c：`BlockingSingleSubscriber.blockingGet()` 的第一条指令）是"当前线程是否在非阻塞名单"——名单 = 实现 `reactor.core.scheduler.NonBlocking` 标记接口的线程。`parallel-*` 是（reactor-core 的 `ReactorThreadFactory$NonBlockingThread`）；**WebFlux 的 `reactor-http-nio-*` 也是**（reactor-netty-core 1.3.6 的 `DefaultLoopResources$EventLoop extends FastThreadLocalThread implements NonBlocking`，javap 实证）。命中即抛：

```
IllegalStateException: block()/blockFirst()/blockLast() are blocking,
which is not supported in thread parallel-1
```

/tmp 实测（在同为名单成员的 `parallel-1` 上，三次运行摘录，reactor-core 3.8.6）：

```
Mono.just().block() on parallel-1 => 返回 ok（未抛错）
Mono.fromCallable().block() => 返回 ok（未抛错）
Mono.fromSupplier().block() => 返回 ok（未抛错）
Flux.just().blockFirst() on parallel-1 => 抛 IllegalStateException: block()/blockFirst()/blockLast() are blocking, which is not supported in thread parallel-1
Mono.delay(10ms).block() => 抛 IllegalStateException: block()/blockFirst()/blockLast() are blocking, which is not supported in thread parallel-1
```

结论：**别指望 block() 替你把关**——`Mono.fromCallable(...).block()` 甚至直接把阻塞代码跑在 EventLoop 上且无任何提示。Controller 里 return 管道是唯一正道；手动 `subscribe()` 同罪，而且更隐蔽（/tmp 实测，实验类 `Lab4Detach`）：

```
== 模拟 controller 方法：手写 subscribe() 把'配方'订阅掉了 ==
[main] 野订阅收到数据: LLM 的完整回答（但它没接进 HTTP 响应链）
[main] controller 方法已返回——HTTP 响应此刻已经把空结果发给客户端
```

数据被"野订阅"消费了，而框架拿到的方法返回值里什么都没有——客户端收到空响应，数据进了黑洞。

**一问自查**：`Mono.fromCallable(() -> jdbcQuery()).block()` 写在 Controller 里会抛错吗？（答案：不会——`fromCallable` 属于坑三短路表的"静默执行"行，这段阻塞查询会直接跑在 EventLoop 上且无任何提示，与 `Mono.delay().block()` 的当场抛错形成对照。）

把三个坑收拢，加上其余高频陷阱，就是下面这张速查表：

| 陷阱 | 现象 | 修复 |
|---|---|---|
| 方法返回 Mono 却忘了 return 管道，中间手动 subscribe | "数据没到接口就先打了日志" | 全链路只用 return，删除 subscribe |
| `Flux` 返回但 produces 还是 `application/json` | 前端等全部 token 才一次性收到 | 改 `text/event-stream` 或 `application/x-ndjson` |
| 在 `map` 里调 `block()` | 启动直接抛 `blockHound`/IllegalStateException 或死锁 | 改用 `flatMap` + 非阻塞调用 |
| 阻塞库直接用（JDBC/RestTemplate） | 压测 QPS 极低 | `boundedElastic` 隔离或换响应式客户端 |
| 以为 WebFlux = 更快 | CPU 密集场景反而更慢 | WebFlux 优化的是 I/O 等待，不是计算 |

> ★ 一致性核对（实证来源）：表中"在 `map` 里调 `block()`"一行的"启动直接抛 blockHound/IllegalStateException"口径要收窄——抛不抛取决于 block() 的宿主 Mono 走哪条路径（见坑三的短路表），`Mono.just/fromCallable/fromSupplier` 的 block() **不抛**；且该错发生在**请求期**而非"启动"。BlockHound 是独立工具（字节码插桩，抓一切阻塞调用，含管道任意位置），与 Reactor 自带的 `blockingGet` 名单检查是两回事——前者能补上后者抓不到的坑一与坑三短路场景。

## 9. 企业级应用场景

> **本节做什么**：前文回答了"WebFlux 是什么、怎么写"；本节回答"真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住"。§1.3 是判断题（什么业务形态适合 WebFlux），本节是看图题（每个行业的现场长什么样）——读完你应该能对任何新业务脱口说出"要不要上 WebFlux、上在哪一层"。

### 9.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| AI 对话产品（智能客服/助手） | C 端用户逐字看着 AI 回答生成，一次回答 10-60 秒 | 单请求占线程数十秒，200 线程的 Tomcat 第 201 个用户就被拒（§1.1 的困境原型） | SSE 流式端点（§5）：等 LLM 的是连接，不是线程 |
| 电商·商品详情页聚合（BFF） | 大促详情页要同时取价格、库存、评论、推荐、优惠券 5-8 路下游 | 串行调用延迟求和，最慢一路决定页尾；长尾下游还会占满线程池拖垮整站 | `WebClient` + `Mono.zip` 并行聚合（§4）：总耗时=最慢一路而非求和，非核心路挂 `onErrorResume` 降级（§6） |
| 金融·资讯/行情聚合终端 | 交易员终端一次刷新并行拉行情、研报、持仓多路数据 | 同上——多路下游延迟串行叠加 | `zip` 并行 + 分路超时；注意 §4 的陷阱：zip 任一路空完成则整体空——聚合页每路都要兜底 |
| 支付平台·渠道状态查询 | 对账系统轮询十几家支付渠道，渠道接口偶发 3-10 秒慢响应 | 慢渠道把查询线程占满，拖垮整个对账批次 | 非阻塞 `WebClient` + `retryWhen` 退避重试（§6.1）；慢渠道与快渠道分开设超时 |
| 物流·运单轨迹实时页 | 收件人页面实时看包裹"运输中→派送中" | 推送连接多、单条消息小、连接存活时间长 | SSE 长连接（§5）：连接挂在 EventLoop 上几乎零成本 |
| 车联网/IoT·设备数据接入网关 | 几十万台设备保持长连接，每台每 30 秒上报一条小报文 | 连接数巨大但每连接吞吐极小——"一连接一线程"模型线程数爆炸 | 事件循环模型（§1.2）：少量线程服务海量连接；重解析计算按 §1.3 挪出 EventLoop |
| 云平台·部署日志实时控制台 | 用户点"部署"，页面逐行刷出构建日志 | 日志随构建进程陆续产生，普通 JSON 接口只能攒完整再回 | NDJSON 流式端点（§3.1 返回方式表第三行）逐行推 |
| IM/协同办公·在线文档与消息 | 多人同时编辑一份文档，光标与内容实时同步 | 服务端要主动推还要收客户端事件，单向 SSE 不够 | 双向通道 WebSocket（→ [教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §2]） |
| 开放平台/API 网关 | 平台把几百个内部服务统一暴露给外部开发者，统一鉴权、限流、转发 | 网关是全公司流量咽喉，线程模型决定吞吐天花板 | 全链路非阻塞转发（§4）——WebFlux 最经典的传统用武之地 |
| 监控告警·值班大屏 | 告警产生即推到值班大屏与 IM 群 | 告警低频但要求秒级到达，轮询做不到 | SSE 推送（§5）；渠道接入工程化 → [教程 11-企业级架构主干/18-IM渠道接入工程] |
| 内容平台·AI 生成流式输出 | 多租户 SaaS 给卖家提供"AI 写文案"，逐段出字 | 多租户并发生成长流式响应，还要按租户做配额 | SSE（§5）+ 每会话流管理（→ [教程 03-WebFlux与响应式编程/03-Sinks详解 §7]）；租户治理 → [教程 11-企业级架构主干/07-多租户隔离与资源治理] |
| 教育·AI 批改与讲解 | 学生提交作文，AI 逐段给批注，讲解流式展开 | 同 AI 对话——长流式响应占连接 | SSE 流式（§5） |

> 共同判据一眼看穿：上表能上 WebFlux 的行，全部满足"**大量连接在等 I/O，且每个连接都要快点收到东西**"；反例是后台管理系统——点一下查一下的 CRUD，既没有"等"也没有"海量连接"，MVC 更顺手（§1.3；选型账细算 → [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]）。

### 9.2 重点场景 × 基础 demo：照抄就能跑

四个最常见的落地形态，每个场景配一个**基础 demo**——不是项目级代码，是"一个启动类 + 几个小类 + 一条 curl"的最小实践件。每个 demo 都是**自包含小工程**：包根、启动类、路由前缀、profile 四处自洽，代码块逐行完整，不依赖文档之外任何已有工程，照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.testNN`、启动类 `ApplicationTestNN`、路由前缀 `/testNN/**`、profile 名与配置文件名 `application-testNN.yaml` 逐字一致；工程号本身可以换（本篇 = **test31**），自洽不能破。端口固定 8081——同一台机器同时只跑一个 demo 工程。

demo 骨架目录树（四个场景共用这一个工程，骨架在场景一建好）：

```text
src/main/java/test/test31/
├── ApplicationTest31.java          # 启动类：挂 profile test31（场景一给出全文）
└── controller/
    ├── BffController.java          # 场景一：zip 并行聚合 + 空完成陷阱复现（场景一全文）
    ├── TenantChatController.java   # 场景二：流式出口 + 阻塞存储隔离（场景二全文）
    ├── IotReportController.java    # 场景三：重活挪出 EventLoop（场景三全文）
    └── DeployLogController.java    # 场景四：NDJSON 日志流（场景四全文）
src/main/resources/
└── application-test31.yaml         # profile 配置（场景一给出全文）
```

**场景一：电商详情页 BFF 聚合——`zip` 省下的时间不是优化出来的，是不浪费出来的**

- **业务现场**：大促峰值，详情页一次请求并行取价格、库存、评论几路下游，P99（99% 请求耗时的上限值）要求 300ms 内出页。
- **痛点**：评论服务偶尔长尾——串行写法把延迟求和；线程池写法下长尾还会占满线程池拖垮整站（§1.1 困境的放大版）。
- **落点**：多路下游 `Mono.zip` 并行聚合（§4）——总耗时 = 最慢一路，非核心路挂 `onErrorResume` 降级（§6.1）。真实项目里每路换成 `WebClient` 调下游，demo 用非阻塞延迟模拟下游，结构不变。
- **设计要点**：§4 那条"zip 任一源空完成则整体空"的陷阱在聚合页是真实事故源——demo 里专门给了复现端点。

**骨架三件套（先建好，后面三个场景直接加类）**——启动类全文：

```java
// test/test31/ApplicationTest31.java —— 启动类：profile 与配置文件名逐字自洽
package test.test31;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 03 夹 00 篇·企业级场景基础 demo
 * 场景一 BFF 聚合 / 场景二 流式+阻塞隔离 / 场景三 IoT 上报 / 场景四 部署日志流
 */
@SpringBootApplication
public class ApplicationTest31 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest31.class);
        application.setAdditionalProfiles("test31");   // 挂上 application-test31.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test31.yaml`（全文照抄；exclude 清单 = 把与本 demo 无关的自动配置关掉——工程若带数据库/Redis/AI 等依赖，上下文会因缺它们的配置而起不来，排除后纯 WebFlux 就能启动；不带这些依赖的极简工程排除项不生效也无害）：

```yaml
server:
  port: 8081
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
// test/test31/controller/BffController.java —— 新文件，照抄即用
package test.test31.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import java.time.Duration;

/**
 * 场景一：BFF（Backend for Frontend，专为前端拼装数据的聚合层）
 * 两路下游并行取数——真实项目里两个 Mono 换成 WebClient 调下游，结构不变
 */
@RestController
@RequestMapping("/test31/bff")
public class BffController {

    // 模拟下游 A：价格服务，300ms 后出数（Mono.delay 是非阻塞定时器，不占线程干等）
    private Mono<String> priceService(String id) {
        return Mono.delay(Duration.ofMillis(300))
                .map(i -> "价格: ¥99.90");
    }

    // 模拟下游 B：评论服务，600ms 后出数——聚合页里最容易长尾的那一路
    private Mono<String> reviewService(String id) {
        return Mono.delay(Duration.ofMillis(600))
                .map(i -> "评论: 好评率 98%");
    }

    @GetMapping("/product/{id}")
    public Mono<String> product(@PathVariable String id) {
        // zip：两路同时出发，总耗时 = max(300, 600) = 600ms，不是求和的 900ms
        return Mono.zip(priceService(id), reviewService(id))
                .map(t -> t.getT1() + " | " + t.getT2())
                // 非核心路真报错时也不能白屏：降级占位（§6.1）
                .onErrorResume(e -> Mono.just("价格: ¥99.90 | 评论: 加载中…"));
    }

    // 事故复现端点：评论路"空完成"——下游返回空集合时的典型形态
    @GetMapping("/trap/{id}")
    public Mono<String> trap(@PathVariable String id) {
        // Mono.empty()：不发任何值、直接正常结束——不报错，所以 onErrorResume 不触发
        return Mono.zip(priceService(id), Mono.empty())
                .map(t -> t.getT1() + " | " + t.getT2());
    }
}
```

✅ **跑一下**：先起 `ApplicationTest31`（控制台见 `Netty started on port 8081` 即成功），然后：

```bash
time curl http://localhost:8081/test31/bff/product/p1
```

预期输出（`time` 的 real ≈ 0.6s 而不是 0.9s——并行的证据）：

```
价格: ¥99.90 | 评论: 好评率 98%
```

再复现一次事故——评论路空完成吞掉整个聚合：

```bash
curl -v http://localhost:8081/test31/bff/trap/p1 2>&1 | tail -3
```

预期输出：HTTP 200、响应体**为空**——没报错、没降级帧，页面白屏。看到空响应 = 你亲眼确认了 §4 那条"zip 任一源空完成则整体空"的陷阱；对策 = 每一路都保证"要么有值要么报错"，空值在源头就换成占位（把 `Mono.empty()` 改成 `Mono.just("暂无评论")` 再跑一遍对照）。

**场景二：多租户 AI 客服 SaaS——"流式出口 + 阻塞存储"是企业里最常见的混合形态**

- **业务现场**：SaaS 厂商给几百个企业租户提供 AI 客服，回答流式输出，历史消息存 MySQL（团队只会 JDBC/MyBatis）。
- **痛点**：最怕有人把 JDBC 查询直接写进流式管道（§8.1 坑一）——一条慢 SQL 卡死所有租户的流。
- **落点**：阻塞段包 `fromCallable` + `subscribeOn(boundedElastic)`（§7 铁律 1）隔离到弹性池；流式出口照 §5 的 SSE 写。这不是妥协而是最常见的落地形态——存储响应式化（R2DBC，即响应式关系型数据库驱动）是可选优化不是前置条件；租户级配额与隔离 → [教程 11-企业级架构主干/07-多租户隔离与资源治理]。

**基础 demo**（`Thread.sleep` 在这里只出现在被隔离的 Callable 里——这正是"旧阻塞库存量 + 新流式出口"共存的标准姿势）：

```java
// test/test31/controller/TenantChatController.java —— 新文件，照抄即用
package test.test31.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;

/**
 * 场景二：流式出口（SSE）+ 阻塞存储隔离（JDBC 查询进弹性池）
 */
@RestController
@RequestMapping("/test31/tenant")
public class TenantChatController {

    // 假装这是 MyBatis 查历史消息：真阻塞 200ms（真实项目里这行换成 mapper 查询）
    private String loadHistoryFromDb(String tenantId) {
        try {
            Thread.sleep(200);   // 阻塞发生在 boundedElastic 池里，EventLoop 毫发无损
        } catch (InterruptedException ignored) {
        }
        return "[租户 " + tenantId + " 历史 3 条] ";
    }

    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestParam String tenantId, @RequestParam String q) {
        // ① 阻塞段：fromCallable 延迟到订阅时执行 + subscribeOn 切到弹性池（§7 铁律 1）
        // ② flatMapMany：Mono（一条历史前缀）接上 Flux（流式输出），Mono→Flux 的标准组合
        return Mono.fromCallable(() -> loadHistoryFromDb(tenantId))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(history ->
                        // ③ 流式出口：模拟 LLM 每 300ms 吐一段（§5 的 SSE 形态）
                        Flux.interval(Duration.ofMillis(300))
                                .take(3)
                                .map(i -> history + "回答第 " + (i + 1) + " 段"));
    }
}
```

✅ **跑一下**：

```bash
curl -N "http://localhost:8081/test31/tenant/chat?tenantId=acme&q=hello"
```

预期输出（先静默约 200ms——历史查询在弹性池里跑；随后每 300ms 一帧）：

```
data:[租户 acme 历史 3 条] 回答第 1 段

data:[租户 acme 历史 3 条] 回答第 2 段

data:[租户 acme 历史 3 条] 回答第 3 段
```

看到"先出历史前缀、再逐段流式" = 阻塞隔离与流式出口同时生效；若第一帧前卡顿远超 200ms 且全服务变慢，回 §8.1 查是不是有人把阻塞调用写在了 `subscribeOn` 之外。

**场景三：IoT 设备接入网关——让 EventLoop 只做 I/O，重活挪走**

- **业务现场**：共享充电宝公司，几十万台机柜长连接上报状态，报文要解密 + 校验（CPU 重活）。
- **痛点**：重解析若跑在 EventLoop 上，几万条连接的吞吐一起塌（§1.3 反则）。
- **落点**：I/O 留在 EventLoop，重活 `subscribeOn(Schedulers.parallel())`（§7 调度器速查：parallel 是纯计算池）；设备状态要广播给运营大屏时，就是 [教程 03-WebFlux与响应式编程/03-Sinks详解 §7] 的多订阅者推送场景。

**基础 demo**（把"解密校验"换成 sleep 占位——重点看**处理线程名**回显，谁干的活一眼可见）：

```java
// test/test31/controller/IotReportController.java —— 新文件，照抄即用
package test.test31.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景三：设备上报——重活挪到 parallel 池，EventLoop 只收发
 */
@RestController
@RequestMapping("/test31/iot")
public class IotReportController {

    // 设备上报报文（真实项目里 payload 是加密字节，这里用字符串代替）
    public record DeviceReport(String deviceId, String payload) {}

    // 假装是"解密 + CRC 校验"的 CPU 重活：sleep 只负责"占时长"，不是真计算
    private String heavyParse(DeviceReport r) {
        try {
            Thread.sleep(50);
        } catch (InterruptedException ignored) {
        }
        return r.deviceId() + "@" + r.payload().toUpperCase();
    }

    @PostMapping("/report")
    public Mono<String> report(@RequestBody DeviceReport report) {
        // 重活挪到 parallel 池（CPU 密集专用）；EventLoop 只负责收请求、发响应
        return Mono.fromCallable(() -> heavyParse(report))
                .subscribeOn(Schedulers.parallel())
                // 把处理线程名回显进响应——谁干的活，一眼可见
                .map(parsed -> "ack: " + parsed
                        + "（处理线程: " + Thread.currentThread().getName() + "）");
    }
}
```

✅ **跑一下**：

```bash
curl -X POST http://localhost:8081/test31/iot/report -H "Content-Type: application/json" -d '{"deviceId":"dev01","payload":"status-ok"}'
```

预期输出：

```
ack: dev01@STATUS-OK（处理线程: parallel-1）
```

看到 `parallel-*` = 重活确实没占 EventLoop（EventLoop 线程名是 `reactor-http-nio-*`，对照 §7）；若回显的是 `reactor-http-nio-*`，说明 `subscribeOn` 没写或写错了位置。

**场景四：云控制台部署日志——`produces` 一个属性决定"流式"还是"攒一坨"**

- **业务现场**：内部 PaaS 平台，用户点"部署"后页面逐行刷出构建日志。
- **痛点**：日志随构建进程陆续产生，普通 JSON 接口只能"攒完整再回"；最常见的事故就是忘改 `produces`（§3.1 返回方式表第二行）。
- **落点**：`Flux` + `produces = application/x-ndjson`（NDJSON：一行一个 JSON 值的流式格式），日志行产生一条推一条，前端流式读。

**基础 demo**：

```java
// test/test31/controller/DeployLogController.java —— 新文件，照抄即用
package test.test31.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import java.time.Duration;

/**
 * 场景四：部署日志逐行流式（NDJSON）
 */
@RestController
@RequestMapping("/test31/deploy")
public class DeployLogController {

    // 模拟构建日志：每 500ms 产生一行共 5 行（真实项目里换成订阅构建进程的输出流）
    @GetMapping(value = "/log", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public Flux<String> deployLog() {
        return Flux.interval(Duration.ofMillis(500))
                .take(5)   // 不加 take 就是不停止的无限流（§2.1 API 表的提醒）
                .map(i -> "[build] step " + (i + 1) + "/5 done");
    }
}
```

✅ **跑一下**（`curl -N` 禁缓冲，才能看到逐行到达）：

```bash
curl -N http://localhost:8081/test31/deploy/log
```

预期输出：每隔约半秒蹦一行，五行后结束：

```
[build] step 1/5 done
[build] step 2/5 done
[build] step 3/5 done
[build] step 4/5 done
[build] step 5/5 done
```

把 `produces` 改回 `application/json` 再跑一遍做对照——五行会攒成 JSON 数组一次到达，这就是"流式 vs 攒一坨"的体感差异；看到逐行到达 = NDJSON 生效。

❓ **一问自查**：① 场景二里 `Thread.sleep(200)` 为什么合法？（它被包在 `fromCallable` 里且 `subscribeOn(boundedElastic)`——阻塞发生在弹性池线程上；去掉任何一半，阻塞就落在 EventLoop 上，即 §8.1 坑一。）② 支付对账场景里"慢渠道占满查询线程"，和 §8.1 坑一里"JDBC 卡死 EventLoop"是同一种病吗？（是——本质都是"宝贵的线程在干等 I/O"；差别只是前者等下游 HTTP、后者等数据库，WebFlux 的解法都是"别让等的人占着线程"。）

## 10. 总结

- WebFlux 的本质是**线程模型革命**：少量 EventLoop 线程 + 非阻塞 I/O，专治"大量连接等慢 I/O"——这正是 LLM Agent 服务的画像
- `Mono/Flux` 是**数据配方**而非数据；返回即声明，订阅才执行
- 注解式 Controller 与 MVC 几乎同构，迁移成本主要在"思维"而非"语法"
- `WebClient` 取代 RestTemplate；`zip` 让并行聚合的总耗时从"求和"变"取最大"
- SSE 是 Agent 流式输出的标准形态：`produces = TEXT_EVENT_STREAM_VALUE` + `Flux<String>`
- 三条线程铁律：不阻塞 EventLoop、阻塞段进 `boundedElastic`、不手动 subscribe

下一步：本文只用到 Mono/Flux 的皮毛（just/map/flatMap/interval）。操作符全解（组合、过滤、时间、调度器）见下一篇 [教程 03-WebFlux与响应式编程/01-Reactor核心]；而"如何**主动向流里塞数据**"（进度推送、多页面共享 LLM 输出）则要等 [教程 03-WebFlux与响应式编程/03-Sinks详解]。


## 11. 合上书自测

1. `Mono.just(expensiveCall())` 与 `Mono.fromSupplier(() -> expensiveCall())`，哪个在组装期就执行了昂贵调用？依据是哪条心智模型？
2. 同一个 `Flux<T>` 返回值，`produces = application/json` 与 `text/event-stream` 下客户端分别收到什么？这个开关挂在注解的哪个属性上？
3. 管道里必须调一个阻塞的 JDBC 查询：正确写法是哪两个操作符的组合？直接写在 `map` 里会发生什么？
4. `subscribeOn` 与 `publishOn` 各管链条上哪一段的线程？一条链同时出现时谁说了算？
5. SSE 流式中途 LLM 报错，为什么 `@ExceptionHandler` 收不回已推送的内容？正确做法是什么？


## 12. 学完本篇的下钻地图

按你现在最疼的问题跳篇，每条一句话：

| 你卡在 | 去哪 |
|---|---|
| "订阅前/订阅后到底发生了什么"还没吃透 | [教程 04-Reactor响应式实操/01-创建与惰性求值]——JUnit 绿三角逐个跑惰性求值实验 |
| 操作符记不全（flatMap 三兄弟、过滤、组合） | [教程 03-WebFlux与响应式编程/01-Reactor核心 §2/§3] 操作符全集 + [教程 04-Reactor响应式实操/02-变换与flatMap三兄弟] 实操 |
| LLM 吐 token 太快客户端消化不了、取消请求该不该传播到上游 | [教程 03-WebFlux与响应式编程/02-背压与流量控制 §2/§3] 拉取模型与四种背压策略 |
| 想主动往流里塞数据（进度推送、多页面共享同一次 LLM 输出） | [教程 03-WebFlux与响应式编程/03-Sinks详解 §4/§7] |
| EventLoop 轮转细节、boundedElastic 池参数怎么配 | [教程 03-WebFlux与响应式编程/06-线程模型与调度器 §1/§2] |
| SSE 断线重连、Last-Event-ID 续传 | [教程 05-SpringAI核心机制/08-SSE流式通信 §7]；跨页面/跨会话的连接管理是另一个量级 → [教程 11-企业级架构主干/05-多页面流式响应与会话管理 §3] |
| 还没看"WebFlux 还是 MVC"的选型账 | [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]——全篇独立成章，随时可跳 |

跳之前先把 §11 的五道自测过一遍——答案全在正文里，答不上来说明该回头了。
