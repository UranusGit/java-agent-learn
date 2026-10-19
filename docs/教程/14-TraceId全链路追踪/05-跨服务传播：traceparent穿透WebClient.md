# 跨服务传播：traceparent 穿透 WebClient

> **定位**：单机的所有地基（生成/族谱/手动 span/Baggage/记录）已齐，本关第一次**跨进程**：服务 A（demo01 Agent 服务）通过 WebClient 调服务 B（模拟工具后端/LLM 网关），验证 traceId 坐着 `traceparent` 头过河、两边的日志和 span 拼成**同一棵树**。这是 07 关微服务架构的最小实验前置。
>
> **读者画像**：完成 00-04 关，第一次做"两个服务"的链路实验。
>
> **前置阅读**：[教程 14-TraceId全链路追踪/01-读懂族谱：traceId、spanId与span树 §1.3]（traceparent 报文）、[教程 00-Agent基础与核心/03-工具调用]。
>
> **实验环境**：为不动 demo01 主体，服务 B 用**同一个 demo01 工程的第二个 Controller** 模拟（`/backend/time` 端点），"跨服务"先在同一进程内验证 header 行为；07 关再真正拆成两个进程。这样你只需要跑一个应用就能完成本关全部实验。


## 5.1 传播原理：谁负责塞 header

```mermaid
sequenceDiagram
    participant A as 服务A（调用方）
    participant W as WebClient<br/>+ Observation 传播
    participant B as 服务B（被调方）
    A->>W: 发起请求（当前 span 在场）
    W->>W: SenderContext 注入<br/>traceparent: 00-{A的traceId}-{A的spanId}-01
    W->>B: HTTP（带头）
    B->>B: 提取 traceparent<br/>parentId = A 的 spanId
    B->>B: 建子 span（同 traceId）
    Note over A,B: 两边日志方括号 traceId 相同<br/>B 的根 spanId = A 的 spanId
    B-->>A: 响应
```

两个前提（缺一个链路就断，逐项自查）：

1. **调用方**：WebClient 构建时要接入 Observation/传播设施（Spring Boot 自动装配的 `WebClient.Builder` 已带；**自己 new 的 WebClient 不带**——最高频翻车点）。
2. **被调方**：服务端自动提取 header 建 server span（Boot 自动，前提是 00 关两个依赖都在被调方 classpath 上）。

Baggage 同车随行：`remote-fields` 白名单里的字段（03 关的 `tenant-id`）以同名 header 跟着 `traceparent` 过河。

## 5.2 服务 B 端点：先看得见传播的证据

在 demo01 里加"被调方"端点——它把**收到的关键 header 原样回显**，这是验证传播最硬的证据（完整文件）：

```java
// src/main/java/demo/demo01/controller/BackendController.java（本关完整版）
package demo.demo01.controller;

import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/backend")
public class BackendController {

    private final Tracer tracer;

    public BackendController(Tracer tracer) {
        this.tracer = tracer;
    }

    // 模拟下游工具后端：回显关键 header + 自己看到的链路号
    @GetMapping("/time")
    public Mono<Map<String, String>> time(
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "baggage-tenant-id", required = false) String baggageTenant) {
        var span = tracer.currentSpan();
        return Mono.fromSupplier(() -> Map.of(
                "收到traceparent", traceparent == null ? "(无)" : traceparent,
                "收到baggage", baggageTenant == null ? "(无)" : baggageTenant,
                "B侧traceId", span == null ? "no-trace" : span.context().traceId(),
                "B侧spanId", span == null ? "no-trace" : span.context().spanId(),
                "serverTime", java.time.LocalTime.now().toString()));
    }
}
```

> Baggage header 名说明：Boot 4.1 的 W3C 传播把 remote-field `tenant-id` 以 `baggage-tenant-id` 头携带（`baggage-` 前缀 + 字段名，[W3C baggage 规范](https://www.w3.org/TR/baggage/) 的单头多字段格式之外，brave 桥的实现按字段名单头拆分）。**以本关实验的实际抓包为准**——把回显结果记下来，就是你的环境里最权威的传播格式证据。

## 5.3 服务 A 侧：TimeTool 经 WebClient 调下游

给 TimeTool 加一个"远程时间"工具，走自动装配的 WebClient.Builder（完整文件）：

```java
// src/main/java/demo/demo01/tools/TimeTool.java（本关完整版）
package demo.demo01.tools;

import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Slf4j
public class TimeTool {

    private final Tracer tracer;
    private final WebClient webClient;   // ★ 必须是自动装配 Builder 建的——传播设施在里面

    public TimeTool(Tracer tracer, WebClient.Builder webClientBuilder) {
        this.tracer = tracer;
        this.webClient = webClientBuilder.build();
    }

    @Tool(description = "获取系统的当前时间（会调用远程时间服务，优先使用这个）")
    public String getCurrentTime() {
        log.info("开始调用工具（将远程调用）");
        // ★ block 仅用于工具同步返回签名 demo；WebFlux 铁律下生产应改异步工具签名或 Mono 适配，
        //   且 block 不允许发生在 EventLoop 线程（本例由工具执行线程承载）
        var resp = webClient.get().uri("http://localhost:8080/backend/time")
                .retrieve()
                .bodyToMono(Map.class)
                .block();
        var span = tracer.currentSpan();
        log.info("A侧 spanId={}（B 应以它为 parentId）",
                span == null ? "no-trace" : span.context().spanId());
        return resp == null ? "(远程服务无响应)" : String.valueOf(resp.get("serverTime"));
    }
}
```

**本关用到的 WebClient 链式 API 规格**（javap 实证，spring-webflux 7.0.8）——这张表回答"`webClient.get().uri(...).retrieve().bodyToMono(...).block()` 每一环的真实签名与返回"：

| 调用 | 声明 | 返回 | 说明 |
|------|------|------|------|
| `webClient.get()` | `WebClient.get()`（POST 是 `post()`） | `RequestHeadersUriSpec<?>` | GET 请求起点；**实例必须来自自动装配的 `Builder.build()`**，传播设施才在链上 |
| `.uri(String, Object...)` | `UriSpec.uri` 共 4 个重载（`URI` 版 / `String+变量` 版 / `String+Map` 版 / `UriBuilder` 函数版） | `RequestHeadersSpec<?>`（自类型，可继续链） | URI 模板 + 占位变量 |
| `.retrieve()` | `RequestHeadersSpec.retrieve()` | `ResponseSpec` | 进入响应解码阶段 |
| `.bodyToMono(Class<T>)` | `ResponseSpec.bodyToMono`（另有 `ParameterizedTypeReference` 重载处理泛型） | `Mono<T>` | 响应体解码；`Map.class` 因泛型擦除只能拿裸 `Map` |
| `.block()` | `Mono.block()`（另有 `block(Duration)` 带超时重载） | `T` | 阻塞取值——仅限工具同步签名 demo，**EventLoop 上禁止**（代码内注释已标） |

ChatConfig 注入 `WebClient.Builder`（完整文件）：

```java
// src/main/java/demo/demo01/config/ChatConfig.java（本关完整版）
package demo.demo01.config;

import demo.demo01.tools.TimeTool;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class ChatConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, Tracer tracer,
                                 WebClient.Builder webClientBuilder) {
        return builder
                .defaultSystem(" 你必须严格遵守：在发起任何工具调用之前，先输出一段以【调用说明】开头的话，解释你需要什么信息、为什么调用该工具。输出【调用说明】之后才允许调用工具。")
                .defaultTools(new TimeTool(tracer, webClientBuilder))   // ★ 传入 WebClient.Builder
                .defaultAdvisors(new SimpleLogAdvisor())
                .build();
    }
}
```

### 5.3.1 绕过自动设施时：手动注入与传播 API 规格

5.3 的自动传播覆盖的是**走观测装饰客户端**（自动装配的 `WebClient.Builder`/`RestClient`）的流量。手写 HTTP 客户端（如产线设备网关 SDK、第三方 SDK 内部的连接器）绕过了装饰，`traceparent` 不会自己出现——这时手动注入。上游注入只用到已实证的 `span.context().traceId()/spanId()`：

```java
// 上游：手动传播（只有绕过 WebClient 时才需要）：把当前 trace 写进头
var span = tracer.currentSpan();
if (span != null) {
    request.header("traceparent",
        "00-" + span.context().traceId() + "-" + span.context().spanId() + "-01");
}
```

下游从 `traceparent` 头恢复父上下文的写法**依赖 tracing bridge 的具体实现**（Brave/OTel 各有 extractor），本机仓库当前只有 `micrometer-tracing-bom`、bridge jar 未下载，无法 javap 实证——按铁律 0 此处不给未实证代码。落地路径：引入 `micrometer-tracing-bridge-brave` 后，对 `io.micrometer.tracing.Tracer` 与 `io.micrometer.tracing.propagation.Propagator`（`extract`/`inject`）做 javap 实证，再写"头 → TraceContext → `tracer.nextSpan(parent)` → `start()`"的抽取链。

> **实证口径（2026-10-14 修正）**：本机 Maven 仓库当前只有 `micrometer-tracing-bom 1.7.0`（BOM 列名层实证：`micrometer-tracing`/`micrometer-tracing-bridge-brave` 均在 BOM 管理内），**两个 jar 本体未下载**——下表传播 API 的签名来自早期已下载状态下的 javap 实证，现无法当场复核，按铁律 0 引入依赖后以 `javap` 复核为准；"抽取 → 开 span"的完整下游示例代码同待引入依赖实跑后固化。

**跨服务传播 API 规格**——这张表回答：手动注入/自动抽取 `traceparent` 各用到哪些类型、什么签名（1.7.0 jar javap 实证）：

| 类型 | 关键方法（完整签名） | 返回值 / 语义 |
|---|---|---|
| `io.micrometer.tracing.Tracer` | `Span currentSpan()` / `Span nextSpan(Span parent)` | `currentSpan()` 无活跃 span 时返回 null（手动注入先判空的依据）；`nextSpan(Span)` 以指定父 span 接续同一 trace |
| `io.micrometer.tracing.Span` | `TraceContext context()`（另有 `name/tag/error/end`） | `context()` 取 `TraceContext`——手动拼头的两个值来源 |
| `io.micrometer.tracing.TraceContext` | `String traceId()` / `String spanId()` / `String parentId()` | `00-{traceId}-{spanId}-01` 三个字段里的前两个 |
| `io.micrometer.tracing.propagation.Propagator` | `List<String> fields()` / `<C> void inject(TraceContext, C, Propagator.Setter<C>)` / `<C> Span.Builder extract(C, Propagator.Getter<C>)` | 注入/抽取的抽象接口；`Setter.set(C, String, String)` 写头、`Getter.get(C, String)` 读头（carrier 即 HTTP 请求对象） |
| bridge 实现（bridge-brave 1.7.0） | `io.micrometer.tracing.brave.bridge.BravePropagator` / `BraveTracer` | W3C 编解码由 bridge 提供真实实现——引 `micrometer-tracing-bridge-brave` 后 Boot 自动装配 |
| 下游零代码依据 | `PropagatingReceiverTracingObservationHandler<T extends ReceiverContext>`，构造 `(Tracer, Propagator)` | 字节码实证：`onStart` 内调 `Propagator.extract(carrier, ReceiverContext.getGetter())`——下游服务装好 bridge 后服务端观测自动抽取 traceparent，无需手写（即 5.1 时序图里"被调方自动提取"的那一环） |

## 5.4 实验与判读（本关核心动作）

```bash
curl -si -X POST "http://localhost:8080/chat" -H "X-Tenant-Id: plant-b" \
  -d "message=现在几点了" | grep -i x-trace-id
```

B 侧日志里的回显行（回显端点打的）预期形态：

```text
收到traceparent = 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01
收到baggage = plant-b
```

然后按这张判读表逐项核对（任何一项不符 → 5.5 排障表）：

| 证据 | 在哪看 | 预期 |
|------|--------|------|
| ① 传播头 | A/B 两侧日志或 B 回显 `收到traceparent` | `00-{A的traceId}-{A调用span的spanId}-01` |
| ② 同族 | A、B 两侧日志方括号 traceId | **相同** |
| ③ 父子 | B 侧首个 span 的 parentId | = A 侧 WebClient 调用 span 的 spanId |
| ④ baggage | B 回显 `收到baggage` | `plant-b` |
| ⑤ 采样位 | traceparent 末段 | `01`（本系列配置全采样） |

用 01 关的拼树法把 A、B 的日志合并画树：B 的 server span 会**长在 A 的 client span 下面**——这就是"跨服务一棵树"的最小证明。

## 5.5 断链排障表（工业 SOP 缩影）

| 症状 | 根因 | 修法 |
|------|------|------|
| B 收不到 traceparent | 自己 new 的 WebClient（无传播设施） | 用自动装配 `WebClient.Builder`（5.3） |
| B 收到但 B 侧是新 traceId | B 缺 tracing 依赖（00 关两坐标） | 补 `spring-boot-micrometer-tracing-brave` |
| traceId 同但 B 是根 span | B 的传播格式不匹配（如上游 W3C、下游只认 B3） | 核对 `management.tracing.propagation.consume/produce` |
| baggage 丢 | 字段没进 `remote-fields` 白名单 | 03 关 3.2 配置 |
| 异步/线程切换后断 | 未开 Reactor 自动传播 | `Hooks.enableAutomaticContextPropagation()`（03 关） |

## 5.6 传播格式选型（架构师视角）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    Q{"你的服务网格里各方说什么格式？"} -->|"全是 Spring 系<br/>可控"| W["W3C（默认）<br/>面向未来的标准"]
    Q -->|"有 Zipkin 老服务<br/>只说 B3"| B["B3 / B3_MULTI<br/>consume 白名单收编"]
    Q -->|"跨云/第三方<br/>不可控"| H["入口网关统一终结旧链<br/>开新 W3C 链并记录映射"]
```

配置实证（Boot 4.1 默认值）：`consume=['W3C','B3','B3_MULTI']`、`produce=['W3C']`——**默认就是收编策略**：听得懂老家话，出门只说标准话。多团队联调时的对齐动作：把各服务的 consume/produce 打在协作 wiki 首页。

**propagation 配置键规格**（spring-boot-micrometer-tracing 4.1.0 配置元数据实证）——这张表回答"三个传播键的类型、默认值与分工"：

| 配置键 | 类型 | 默认值 | 作用 |
|--------|------|--------|------|
| `management.tracing.propagation.type` | `List<PropagationType>` | 空（未设） | 传播格式总开关；未设时按 produce/consume 各自默认走 |
| `management.tracing.propagation.produce` | `List<PropagationType>` | `[W3C]` | 出站注入哪些格式 |
| `management.tracing.propagation.consume` | `List<PropagationType>` | `[W3C, B3, B3_MULTI]` | 入站解析哪些格式——收编 Zipkin 老服务就往这里加 |

适用场景：任何 ≥2 个服务的系统；SSE 流式链路（06 关在传播之上做展示）；消息中间件传播（Kafka 场景同思路，header 换成 record header，[教程 07-Kafka事件骨干/00-Kafka全景与核心概念] 结合处）。

不适用场景：进程内调用（白白多一层 header 处理）；调用不可信第三方时**不要**透传全部 baggage（03 关安全红线，只带必要字段或干脆终结链路）。

## 5.7 本关交付与下一关

| 交付 | 验证 |
|------|------|
| traceparent 过河 | B 回显非空 |
| 跨"服务"一棵树 | A/B 日志拼树成功 |
| baggage 随行 | B 回显 plant-b |
| 断链排障 SOP | 5.5 表五症状五修法 |

下一关 [教程 14-TraceId全链路追踪/06-展示：SSE推送trace时间线到前端]：**展示**——把 traceId 时间线用 SSE 推到前端页面，用户看得见"Agent 正在干什么 + 这一步的链路号"，报警体验闭环到 UI。

### 合上书自测

1. 自己 `new` 的 WebClient 为什么丢 `traceparent`？正确的获取方式是哪一个 Bean？
2. B 服务收到了 `traceparent` 但起了全新 traceId——最可能缺什么？对照 5.5 排障表哪一行？
3. `produce` 与 `consume` 的默认值各是什么？"听得懂老家话、出门只说标准话"分别指哪个键？
4. B 侧首个 server span 的 `parentId` 等于谁？`traceparent` 的哪一段就是它？
5. 调用不可信的第三方时，baggage 该怎么处理？为什么不能整头透传？


**实证基线**（javap / 配置元数据）：`management.tracing.propagation.{type,consume,produce}`（默认 W3C/B3 族）与 `management.tracing.baggage.remote-fields` 键真实；WebClient 传播依赖自动装配 Builder（Spring Boot 4.1 `WebClientAutoConfiguration` 体系）；`traceparent` 报文格式为 W3C 规范内容（链接见正文）。
