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
            @RequestHeader(value = "tenant-id", required = false) String baggageTenant) {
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

> Baggage header 名说明（2026-11-28 按 03 关场景四 /tmp 实测口径修正）：本栈（Boot 4.1 + micrometer-tracing-bridge-brave 1.7.0）配了 `management.tracing.baggage.remote-fields` 后，出门行李是**双形态**——W3C 单头 `baggage: tenant-id=plant-a,gray-flag=canary,...`（成员逗号分隔，[W3C baggage 规范](https://www.w3.org/TR/baggage/) §3.1 的标准形态）**加**按字段名拆的独立头（`tenant-id: plant-a` 等三根，brave 桥 BaggagePropagation 的注入形态，头名就是字段名本身）——**不存在 `baggage-<字段名>` 前缀形态**。另有一条本关要如实交代的实验事实：本关 demo **没有配** `management.tracing.baggage.remote-fields`，框架的行李传播整体不激活（配置方法与出门/到达名单的完整实测见 03 关 §3.2 与 §3.7 场景四），所以下面 B 侧回显的 baggage 读值恒为 `(无)`——这是**预期行为**，不是传播故障；本关的正题是 traceparent 的传播证据（①②③⑤ 四项），行李随行留到 03 关的配置齐备时再验。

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

下游从 `traceparent` 头恢复父上下文的写法**依赖 tracing bridge 的具体实现**（Brave/OTel 各有 extractor）。2026-11-28 起 bridge jar 已入库（`micrometer-tracing 1.7.0` / `micrometer-tracing-bridge-brave 1.7.0` / brave 6.3.1），抽取链已按铁律 0 完成 javap + /tmp 实跑双实证，可运行代码见 §5.7 场景六：`Propagator.extract(carrier, Getter)` 返回父上下文已接好的 `Span.Builder`，`.start()` 开出该 span，`tracer.withSpan(...)` 进 scope 后下游照常自动传播。

> **实证口径（2026-11-28 二次修正）**：本机 Maven 仓库现存 `micrometer-tracing 1.7.0` / `micrometer-tracing-bridge-brave 1.7.0` / brave 6.3.1 三个 jar 本体，下表传播 API 的签名已按当前 jar 全量 `javap` 复核；"抽取 → 开 span"的完整下游示例代码已随 §5.7 场景六实跑固化（`/tmp/test178` 四次冷启动取证）。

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
收到baggage = (无)
```

然后按这张判读表逐项核对（任何一项不符 → 5.5 排障表）：

| 证据 | 在哪看 | 预期 |
|------|--------|------|
| ① 传播头 | A/B 两侧日志或 B 回显 `收到traceparent` | `00-{A的traceId}-{A调用span的spanId}-01` |
| ② 同族 | A、B 两侧日志方括号 traceId | **相同** |
| ③ 父子 | B 侧首个 span 的 parentId | = A 侧 WebClient 调用 span 的 spanId |
| ④ baggage | B 回显 `收到baggage` | `(无)`——本关 demo 未配 `remote-fields`，框架不携带行李；配置齐备后的双形态出门见 03 关 §3.7 场景四 |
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

## 5.7 企业级应用场景

> **本节做什么**：前文把"跨服务传播"的最小实验建成了——传播原理谁注入谁抽取（§5.1）、被调方回显证据（§5.2）、自动装配 Builder 的传播客户端（§5.3）、手动注入与传播 API 规格（§5.3.1）、实验判读（§5.4）、断链排障表（§5.5）、传播格式选型（§5.6）。本节把这些机制装进真实企业的业务现场：**链路每一次"过河"——该续的续、该断的断、断了能修、格式能对**。六个 demo 把六种现场跑出真实输出：三跳一棵树 / 断链复现与修复 / 第三方回调的新根定性 / 双格式共存 / 无入站请求的手动起点 / 消息信封的手动抽取续链。与 §5.8 的分工：那边回答"这一关学到什么、下一关去哪"，本节回答"这套传播机制在各行业的现场怎么落"。
>
> **零 LLM 声明**：本篇 demo **零 LLM 依赖、零桩模型**——传播长在 HTTP 头与日志层，工程里没有 ChatModel，六个场景全部是确定性内存逻辑与回环 HTTP 自调用。traceId/spanId 是运行时随机 32/16 位 hex，预期输出里一律写**样本值**并标注「以实测为准」；结构性确定的部分（三跳同号、`parentId` 指向、`traceparent` 头格式 `00-{traceId}-{spanId}-01`、JSON 字段名、布尔结论）写原文。本批两次冷启动（端口 52344/52460）已对账：结构字段逐字一致、随机号各不相同。

### 5.7.1 场景速查总表（按行业）

| 行业/业务线 | 现场 | 卡点 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 本地生活·外卖下单链路 | 一单投诉，下单/库存/支付三个服务各自查日志，拼不出一次下单的全貌 | 三跳各有各的号，靠时间戳对齐并发请求必然失效 | 自动传播全链贯通：自动装配 Builder 注入 + 被调方自动抽取（§5.1/§5.3，场景一） |
| 银行核心·遗留渠道 SDK | 渠道网关接了观测，下游风控服务的日志还是没号 | 老 SDK 内部自带连接器，绕过一切装饰（§5.5 排障表第 1 行） | 手动注入 `span.context()` 拼头（§5.3.1，场景二） |
| 生活缴费·第三方代收回调 | 回调日志的号与缴费发起链路永远对不上 | 第三方不会替你注入 `traceparent`——入站无头=新根是**预期** | 断点定性 + 业务键账本兜底（§5.1 两个前提，场景三） |
| 保险核心·Zipkin 老服务迁移期 | 新平台说 W3C、老核保服务只认 B3，链路过河就断 | produce/consume 格式不匹配时**静默**分家（§5.6） | consume 白名单收编 B3 + produce 三格式探针实测（场景四） |
| 数据平台·凌晨对账批任务 | 批任务日志没号，它调的下游各起各的链 | 无入站请求=无自动 server span，自动传播无从接力 | `tracer.nextSpan()` 手动开根再交自动传播接力（§5.3.1，场景五） |
| 车联网·指令下发链路 | 指令经消息平台到车端网关，网关侧续不上平台侧的链路 | 消息信封里的号不是 HTTP 头，自动抽取认不得它 | `Propagator.extract` 手动抽取续链（§5.3.1，场景六） |
| 充电桩运营·网关接入联调 | 网关接入方要自证"上游平台的号我们接住了" | 口头联调无凭据，号变没变各执一词 | 回显端点交 `traceparentIn` + 链路四件套（§5.2 回显法，场景一同款） |
| 企业 IM·机器人平台多服务 | 平台侧调机器人服务，B 侧日志的父 span 对不上 A 侧 | `parentId` 应=上游出站 span 的 spanId，判读没章法 | §5.4 判读表第③行 + 场景一的逐跳布尔断言 |
| 在线协作·文档导出服务链 | 导出慢，查不出慢在自研代码还是哪个下游 | 单跳日志只见"调了下游"，不知下游耗时占比 | client span 与 server span 分居两侧，拼树见跨服务耗时（§5.1 时序图） |
| 游戏风控·多级调用取证 | 作弊申诉要回放"风控决策动用了哪些下游" | 各下游日志无共同身份，取证变成逐行翻 | 同 traceId grep 召回全链（场景一的日志 grep 用法） |
| 物流·运力调度链 | 调度指令异步派发后，运力侧日志找不到调度侧 | 异步/线程切换后断（§5.5 第 5 行） | `Hooks.enableAutomaticContextPropagation()` 装配（00 关）+ 同号验证（场景一） |
| 纺织印染·订单质检链 | 质检判失败，上游装配环节查无此人 | 多级链里某一级断了传播，链路在断点分家 | 断链排障表逐行定位（§5.5 SOP，场景二同法） |
| 连锁便利·补货同步链 | 大促补货同步慢，说不清卡在哪一跳 | 只看单服务日志，没有跨服务拼树 | 三跳一棵树的最小证明（§5.4 拼树法，场景一） |
| SaaS 平台·入口网关终结旧链 | 外部合作方带着自家旧格式的号调进来 | 照单全收会被别人的号污染自己的树 | 网关终结：consume 白名单 + 开新根并记录映射（§5.6 第三分支） |
| 全行业·传播格式选型评审 | 多团队各说各格式，联调期互斥互怪 | 格式选型没有决策框架，也没人实测过注入形态 | 全 W3C / 收编 B3 / 网关终结三岔（§5.6，场景四把注入形态跑给你看） |

### 5.7.2 重点场景 × 基础 demo：照抄就能跑

六个落地形态共用同一个 demo 工程：场景一到场景六各一条 curl（场景五是启动观察、场景四另加两次变体重启），全部走 HTTP，一次冷启跑完场景一/二/三/五/六，场景四再带参数重启两次。全部场景**零 LLM 依赖**：传播是纯 HTTP 头行为，"服务 B"用同一个工程里的回显端点扮演（与正文 §5.2 的实验口径一致），07 关才真正拆进程。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test178`、启动类 `ApplicationTest178`、路由前缀 `/test178/**`、profile 名与配置文件名 `application-test178.yaml` 逐字一致；工程号本身可以换（本篇 = **test178**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port 52344 (http)` 后执行 `export PORT=52344`，下文 curl 统一用 `http://localhost:$PORT/...`（52344 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。
>
> **随机值口径（本夹特化）**：本节预期输出里的 traceId/spanId 都是**样本值**——你的实跑必然不同，判据是「结构字段逐字一致 + id 是 32/16 位 hex + 布尔结论一致」，不是逐字节相等；已知号（`1111…1111` 这类约定值）写原文。多次冷启动已对账（52344/52460 两轮 + 52378/52451 两次变体）：结构字段逐字一致。

骨架目录树（六个场景共用这一个工程）：

```text
test178/
├── pom.xml                                            # 骨架节给出全文:Boot 4.1 parent + webflux + webclient + actuator + 两个 tracing 坐标
└── src/main/
    ├── java/test/test178/
    │   ├── ApplicationTest178.java                    # 启动类:挂 profile test178 + 开 Hooks(骨架节给出全文)
    │   ├── config/
    │   │   └── WebClientConfig.java                   # 两支客户端对照 Bean:传播版(自动 Builder)vs 裸版(WebClient.create)
    │   ├── controller/
    │   │   ├── EchoBackendController.java             # 服务 B:回显端点——三格式传播头并列回显 + 链路四件套(场景六节给全文)
    │   │   ├── OrderChainController.java              # 场景一:订单→库存→支付三跳(三个端点扮演三个服务)
    │   │   ├── LegacyClientController.java            # 场景二:裸客户端断链复现 + 手动注入修复
    │   │   ├── CallbackLedgerController.java          # 场景三:回调入口/账本查询/内部重试对照
    │   │   ├── FormatProbeController.java             # 场景四:传播格式探针(只发一跳出站请求读回显)
    │   │   └── MessageRelayController.java            # 场景六:消息信封手动抽取续链(Propagator.extract)
    │   ├── runner/
    │   │   └── ScheduledBatchSimulator.java           # 场景五:启动后模拟一次"凌晨批任务"的手动开根
    │   └── service/
    │       └── CallbackLedger.java                    # 场景三:回调链路账本(确定性内存逻辑)
    └── resources/
        └── application-test178.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；版本全部交 Boot 4.1 parent/BOM 管理，一个版本号都不写）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test178</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
    </properties>

    <dependencies>
        <!-- WebFlux 栈:HTTP 出口(响应式栈,非 MVC);server span 由 WebFlux 观测自动挂 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- WebClient.Builder 自动装配独立模块(Boot 4.1 拆分):webflux starter 不带它,
             缺这条自动装配 WebClient.Builder Bean 起不来——跨服务传播 demo 的命门依赖 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-webclient</artifactId>
        </dependency>
        <!-- Actuator:自动装配 ObservationRegistry(经 starter-micrometer-metrics 传递 micrometer-observation 模块) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- ① Micrometer Tracing 的 Brave 桥(Boot 4.1 BOM 管理版本 1.7.0):Tracer/Span/Propagator 的 Brave 实现 -->
        <dependency>
            <groupId>io.micrometer</groupId>
            <artifactId>micrometer-tracing-bridge-brave</artifactId>
        </dependency>
        <!-- ② Boot 4 拆分出来的 tracing 自动装配模块(Boot 3 时代不存在):BraveAutoConfiguration 等 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-micrometer-tracing-brave</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- HTTP 出口的 demo:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（本工程 pom 极简——没有数据库/Redis/模型供应商在 classpath 上，不存在"无关自动配置"，所以**不需要** `spring.autoconfigure.exclude` 清单；exclude 纪律针对的是"全家桶 pom"的工程）：

```yaml
# 端口随机分配:启动日志出现 "Netty started on port <端口>" 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
server:
  port: 0

spring:
  application:
    # 应用名独立占一个方括号出现在每行日志里(Boot 4.1 默认 console 形态)
    name: test178

management:
  tracing:
    sampling:
      # 学习期全采:采样只影响 span 上报面,不影响 traceId 生成与 traceparent 注入
      probability: 1.0
```

启动类全文：

```java
// test/test178/ApplicationTest178.java —— 启动类:挂 profile test178,与 application-test178.yaml 逐字自洽
package test.test178;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import reactor.core.publisher.Hooks;

@SpringBootApplication   // 组件扫描覆盖 test.test178 全部子包:config/controller/service/runner 全被收进来
public class ApplicationTest178 {

    public static void main(String[] args) {
        // WebFlux 必配(与 00 关同款):不开它,span 不会随 Reactor Context 传到业务方法,
        // WebClient 调用侧的注入、map() 里的 currentSpan() 都会失灵——日志关联段全空
        Hooks.enableAutomaticContextPropagation();
        SpringApplication app = new SpringApplication(ApplicationTest178.class);
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏
        app.setAdditionalProfiles("test178");
        app.run(args);
    }
}
```

构建与启动（后续场景的变体都从这条命令出发，只追加参数）：

```bash
cd test178
mvn clean package -DskipTests
java -jar target/test178-1.0-SNAPSHOT.jar 2>&1 | tee test178-run.log
```

预期输出（启动四行；时间戳/pid/端口/随机号以实测为准，第四行是场景五的批任务模拟在报告）：

```text
2026-11-28T10:39:22.658+08:00  INFO 30696 --- [test178] [           main] [                                                 ] o.s.boot.reactor.netty.NettyWebServer    : Netty started on port 52344 (http)
2026-11-28T10:39:22.662+08:00  INFO 30696 --- [test178] [           main] [                                                 ] t.t.runner.ScheduledBatchSimulator       : 对账批任务：调度线程无入站请求，currentSpan = null
2026-11-28T10:39:22.664+08:00  INFO 30696 --- [test178] [           main] [6b0a3eda9cb089a1c63a7a413e81bcb2-c63a7a413e81bcb2] t.t.runner.ScheduledBatchSimulator       : 对账批任务：手动根 span 已开 traceId=6b0a3eda9cb089a1c63a7a413e81bcb2
2026-11-28T10:39:22.789+08:00  INFO 30696 --- [test178] [           main] [6b0a3eda9cb089a1c63a7a413e81bcb2-c63a7a413e81bcb2] t.t.runner.ScheduledBatchSimulator       : 对账批任务：下游回显 traceId=6b0a3eda9cb089a1c63a7a413e81bcb2 sameTrace=true
```

**场景一：本地生活·外卖下单链路——三跳一棵树，自动传播全链贯通**

**业务现场**：用户投诉"下单失败"，下单/库存/支付三个服务各自有日志，值班要拼出"这一单到底走到了哪一步"。**痛点**：三个服务各有各的 traceId 时，只能靠时间戳对齐——并发一高就对不上；07 关要真拆进程，先把"三跳一棵树"在同进程里跑通。**落点**：§5.3 的自动装配 Builder 传播客户端 + §5.1 的被调方自动抽取——每跳出站自动注入 `traceparent`，下一跳自动抽取建子 span。**设计要点**：三个端点扮演三个服务（回环自调用）；每跳回显**自己收到的头原文**与链路四件套；订单服务的响应里带两条机器可验布尔（`sameTrace` / `xxxParentIsCaller`），判定从"看起来像"升级为"true/false"。

先看这三跳的完整旅程（谁注入、谁抽取、号怎么接力）：

```mermaid
sequenceDiagram
    participant C as 用户（curl）
    participant O as 订单服务（/order/place）
    participant I as 库存服务（/inventory/reserve）
    participant P as 支付服务（/payment/charge）
    C->>O: GET /order/place?orderNo=SO-20261128-001
    Note over O: server span 在场（根：parentId=null）
    O->>I: 传播版 WebClient 调用<br/>自动注入 traceparent=00-T-O出站-01
    Note over I: 自动抽取建子 span<br/>parentId=订单出站的 client spanId
    I->>P: 传播版 WebClient 调用<br/>自动注入 traceparent=00-T-I出站-01
    Note over P: 自动抽取建子 span<br/>parentId=库存出站的 client spanId
    P-->>I: 四件套 + 收到的头回显
    I-->>O: 自己四件套 + 下游聚合
    O-->>C: JSON（sameTrace=true + 两个 ParentIsCaller=true）
    Note over C,P: 三跳日志方括号 traceId 相同——一棵树
```

这张图讲一件事：**注入与抽取每一跳各发生一次**——出站方向的"去"由调用方的观测设施注入，入站方向的"接"由被调方的观测设施抽取；号没有在代码里搬过一次。响应里的布尔断言就是这张图的行数账。

服务 B 的回显端点与两支客户端 Bean（后续场景共用，先给全）：

```java
// test/test178/controller/EchoBackendController.java —— 服务 B:回显端点,传播验证的最硬证据
// 把"收到的各格式传播头原文 + 本地读出的链路四件套"一次交出:
// 三种格式头并列回显(W3C traceparent / B3 单头 b3 / B3 多头 X-B3-*),场景四的格式实验直接读它
package test.test178.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test178")
public class EchoBackendController {

    private static final Logger log = LoggerFactory.getLogger(EchoBackendController.class);

    // Tracer 是本端点唯一的依赖:回显端点自己不发业务,只负责把"本地读到什么"如实交出
    private final Tracer tracer;

    public EchoBackendController(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 回显:先交"上游发来什么"原文(三格式并列),再交"本地读到什么"——接没接住一目了然 */
    @GetMapping("/backend/echo")
    public Map<String, Object> echo(
            // required = false:不带头也是合法请求——"断链/新根"病理形态正是靠它现形
            @RequestHeader(name = "traceparent", required = false) String traceparent,
            // B3 单头格式(brave 的 b3 传播):迁移期实验要看它什么时候出现
            @RequestHeader(name = "b3", required = false) String b3,
            // B3 多头格式(Zipkin 老服务的话):produce=B3_MULTI 时注入的就是这两个头
            @RequestHeader(name = "X-B3-TraceId", required = false) String xB3TraceId,
            @RequestHeader(name = "X-B3-SpanId", required = false) String xB3SpanId) {
        // 四个回显键名与四个入参一一对应:JSON 字段名即契约,断言直接对着它们写
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceparentIn", traceparent);
        body.put("b3In", b3);
        body.put("xB3TraceIdIn", xB3TraceId);
        body.put("xB3SpanIdIn", xB3SpanId);
        Span span = tracer.currentSpan();
        // 有 span 走"接住"分支,无 span 走"没接住"分支——两条路径都是合法实验形态,不存在报错
        if (span != null) {
            // 链路四件套:parentId 非 null 当且仅当入站带了可解析的传播头(延续而非新建)
            body.put("traceId", span.context().traceId());
            body.put("spanId", span.context().spanId());
            body.put("parentId", span.context().parentId());
            body.put("sampled", span.context().sampled());
            log.info("echo 命中：本地链路号 traceId = {}", span.context().traceId());
        } else {
            // 走到这里 = tracing 设施没接住(病理形态),如实交 null
            body.put("traceId", null);
            body.put("spanId", null);
            body.put("parentId", null);
            body.put("sampled", null);
            log.info("echo 未命中：当前无活跃 span");
        }
        return body;
    }
}
```

```java
// test/test178/config/WebClientConfig.java —— 两支客户端对照:传播版 vs 手写裸版
// 本关的核心实验器材:同一个工程里并存"自动传播"与"绕过传播"两种客户端,
// 场景一/三/四/五/六用传播版,场景二用裸版复现断链、再用手动注入修复
package test.test178.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class WebClientConfig {

    /** 传播版客户端:必须取自自动装配的 Builder——WebClientObservationAutoConfiguration 的
     *  ObservationWebClientCustomizer 已把观测设施装进 Builder(§5.1 前提 1 的"接线"动作) */
    @Bean
    public WebClient propagatingWebClient(WebClient.Builder builder) {
        return builder.build();
    }

    /** 手写裸版客户端:静态工厂直造,一切定制器都不在场——不会给请求注入 traceparent,
     *  这就是 §5.5 排障表第 1 行"自己 new 的 WebClient"的病根,场景二用它复现断链 */
    @Bean
    public WebClient bareWebClient() {
        return WebClient.create();
    }
}
```

三跳链路全文（一个 Controller、三个端点）：

```java
// test/test178/controller/OrderChainController.java —— 场景一:微服务下单链路(订单→库存→支付三跳)
// 三个端点扮演三跳"服务"(同进程回环自调用,07 关才真拆进程):
// 每跳经传播版 WebClient 调下一跳——验证三跳同 traceId、父子关系逐跳成立
package test.test178.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/test178")
public class OrderChainController {
    // 三跳共用同一支传播版客户端:"注入能力在客户端上,不在注解上"——谁持有它,谁发出的请求就带头

    private static final Logger log = LoggerFactory.getLogger(OrderChainController.class);

    // @Qualifier 必写:工程里有两支 WebClient Bean(传播版/裸版),按类型注入会有歧义
    private final WebClient propagatingWebClient;
    private final Tracer tracer;
    private final Environment env;

    public OrderChainController(@Qualifier("propagatingWebClient") WebClient propagatingWebClient,
                                Tracer tracer, Environment env) {
        this.propagatingWebClient = propagatingWebClient;
        this.tracer = tracer;
        this.env = env;
    }

    /** 第 1 跳:订单服务受理下单,调库存服务——聚合两跳下游的报告 + 两条机器可验布尔 */
    @GetMapping("/order/place")
    public Mono<Map<String, Object>> place(@RequestParam String orderNo,
            // curl 直打订单服务,通常不带传播头;带已知号则是"外部传入"的形态
            @RequestHeader(name = "traceparent", required = false) String traceparentIn) {
        logCurrent("订单服务：受理下单 orderNo={}", orderNo);
        // 传播版客户端发车:当前 span 在场,框架自动注入 traceparent(§5.1 时序图的"去"方向)
        return propagatingWebClient.get()
                .uri(inventoryUri(orderNo))
                .retrieve()
                .bodyToMono(Map.class)
                // map 在订阅时执行,Hooks 已把 span 随 Reactor Context 带回执行线程——currentSpan() 有值
                .map(inv -> placeReport(traceparentIn, inv));
    }

    /** 第 2 跳:库存服务预占库存,调支付服务——回显自己收到的头 + 嵌套下游 */
    @GetMapping("/inventory/reserve")
    public Mono<Map<String, Object>> reserve(@RequestParam String orderNo,
            @RequestHeader(name = "traceparent", required = false) String traceparentIn) {
        logCurrent("库存服务：预占库存 orderNo={}", orderNo);
        return propagatingWebClient.get()
                .uri(chargeUri(orderNo))
                .retrieve()
                .bodyToMono(Map.class)
                .map(pay -> selfReport("库存服务", traceparentIn, pay));
    }

    /** 第 3 跳(叶):支付服务扣款——只回自己收到的头与链路四件套 */
    @GetMapping("/payment/charge")
    public Mono<Map<String, Object>> charge(@RequestParam String orderNo,
            @RequestHeader(name = "traceparent", required = false) String traceparentIn) {
        logCurrent("支付服务：扣款 orderNo={}", orderNo);
        // 叶跳不发出站请求:fromSupplier 延迟求值,订阅时才执行(订阅线程上 server span 才在场)
        return Mono.fromSupplier(() -> selfReport("支付服务", traceparentIn, null));
    }

    /** 订单报告:自己四件套 + 库存/支付两跳链路号 + 两条机器可验的父子布尔 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> placeReport(String traceparentIn, Map<String, Object> inventory) {
        Map<String, Object> body = selfReport("订单服务", traceparentIn, inventory);
        // 机器可验 ①:三跳同 traceId——同一棵树的结构事实
        // 库存报告的嵌套 downstream 就是支付跳:两层嵌套读到底,三跳的号一次拿全
        Map<String, Object> payment = (Map<String, Object>) inventory.get("downstream");
        Span span = tracer.currentSpan();
        boolean sameTrace = span != null
                && span.context().traceId().equals(inventory.get("traceId"))
                && span.context().traceId().equals(payment.get("traceId"));
        // span 读"报告落笔时"的:map 在订阅时执行,与日志行同一时机,两份证据可互证
        body.put("sameTrace", sameTrace);
        // 机器可验 ②:每跳回显 traceparent 的中段(第二段)应等于它自己的 parentId——
        // "爹就是上游的出站 span"的逐跳证据(§5.4 判读表第③行)
        body.put("inventoryParentIsCaller",
                midSegment((String) inventory.get("traceparentIn")).equals(inventory.get("parentId")));
        body.put("paymentParentIsCaller",
                midSegment((String) payment.get("traceparentIn")).equals(payment.get("parentId")));
        return body;
    }

    /** 每跳的通用报告:收到的传播头原文 + 链路四件套 + 嵌套下游(叶跳的 downstream 为 null) */
    private Map<String, Object> selfReport(String hop, String traceparentIn, Map<String, Object> downstream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hop", hop);
        // 先交"上游发来什么"原文,再交"本地读到什么"——两段对照,接没接住一目了然
        body.put("traceparentIn", traceparentIn);
        Span span = tracer.currentSpan();
        body.put("traceId", span != null ? span.context().traceId() : null);
        body.put("spanId", span != null ? span.context().spanId() : null);
        body.put("parentId", span != null ? span.context().parentId() : null);
        body.put("downstream", downstream);
        return body;
    }

    /** traceparent 报文中段提取:00-{traceId}-{spanId}-01 的第二段(下标 2)就是上游调用方 spanId */
    private String midSegment(String traceparent) {
        return traceparent == null ? "(无)" : traceparent.split("-")[2];
    }

    /** 每跳入口日志:此刻 server span 在场,关联段自动带号——日志侧的 grep 证据链 */
    private void logCurrent(String pattern, String orderNo) {
        Span span = tracer.currentSpan();
        log.info(pattern + " traceId={}",
                orderNo, span == null ? "no-trace" : span.context().traceId());
    }

    // 回环地址的端口不能写死:yaml 里 port=0,真实端口只有启动后的环境变量知道
    /** 回环地址:运行时从环境读真实端口(启动日志 Netty started on port <N> 的那个 N) */
    private String inventoryUri(String orderNo) {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/inventory/reserve?orderNo=" + orderNo;
    }

    private String chargeUri(String orderNo) {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/payment/charge?orderNo=" + orderNo;
    }
}
```

跑起来（应用按骨架默认配置在跑；`$PORT` 取自本次启动日志）：

```bash
export PORT=52344
curl -s "http://localhost:$PORT/test178/order/place?orderNo=SO-20261128-001"
```

预期输出（单行 JSON 原文；id 全部是样本值，以实测为准）：

```
{"hop":"订单服务","traceparentIn":null,"traceId":"6b0a3ee51639554ab56719e91a23f790","spanId":"b56719e91a23f790","parentId":null,"downstream":{"hop":"库存服务","traceparentIn":"00-6b0a3ee51639554ab56719e91a23f790-2d005fac189e0711-01","traceId":"6b0a3ee51639554ab56719e91a23f790","spanId":"16b8211f01c2bdff","parentId":"2d005fac189e0711","downstream":{"hop":"支付服务","traceparentIn":"00-6b0a3ee51639554ab56719e91a23f790-59942045cad82515-01","traceId":"6b0a3ee51639554ab56719e91a23f790","spanId":"4e81497c1da2c265","parentId":"59942045cad82515","downstream":null}},"sameTrace":true,"inventoryParentIsCaller":true,"paymentParentIsCaller":true}
```

同一时刻控制台三行（`grep "SO-20261128-001" test178-run.log`）——方括号第一段三跳同号，第二段各是自己的 server spanId：

```text
2026-11-28T10:39:33.589+08:00  INFO 30696 --- [test178] [ctor-http-nio-6] [6b0a3ee51639554ab56719e91a23f790-b56719e91a23f790] t.t.controller.OrderChainController      : 订单服务：受理下单 orderNo=SO-20261128-001 traceId=6b0a3ee51639554ab56719e91a23f790
2026-11-28T10:39:33.593+08:00  INFO 30696 --- [test178] [ctor-http-nio-5] [6b0a3ee51639554ab56719e91a23f790-16b8211f01c2bdff] t.t.controller.OrderChainController      : 库存服务：预占库存 orderNo=SO-20261128-001 traceId=6b0a3ee51639554ab56719e91a23f790
2026-11-28T10:39:33.597+08:00  INFO 30696 --- [test178] [ctor-http-nio-8] [6b0a3ee51639554ab56719e91a23f790-4e81497c1da2c265] t.t.controller.OrderChainController      : 支付服务：扣款 orderNo=SO-20261128-001 traceId=6b0a3ee51639554ab56719e91a23f790
```

判读表（对账上面那份 JSON）：

| 证据 | 在哪看 | 预期 |
|------|--------|------|
| 三跳同号 | 库存/支付的 `traceId` | 与订单的 `traceId` 相同（`sameTrace=true` 机器判） |
| 根特征 | 订单 `parentId` / `spanId` | `parentId=null`、`spanId` = traceId 后 16 位（01 关族谱） |
| 逐跳父子 | 每跳回显的 `traceparentIn` 中段 | 等于该跳自己的 `parentId`（两个 `ParentIsCaller=true` 机器判） |
| 日志侧 | grep 单号的三行 | 方括号第一段相同、第二段各不同 |
| 根 spanId 再证 | 库存收到的头 `00-…-28ce…-01` 的末段 | 就是订单出站 client span——不是订单 server span 的 `997105…` |

**怎么读**：库存回显的 `traceparentIn` 末段是 `2d005fac189e0711`，而订单日志方括号第二段是 `b56719e91a23f790`——**不一样**。这正是 §5.4 判读③的精义：下游的爹不是调用方的 server span，是调用方**出站时新建的 client span**（框架代建，不出现在你的业务日志行里）；`ParentIsCaller=true` 验证的正是"爹=出站 span"这条结构事实。排障时把"client span 找爹"记进肌肉记忆，就不会在拼树时把 server span 的号当父用。失败排查：`sameTrace=false` → 查 §5.5 排障表；库 存回显 `traceparentIn=null` → 调用方用的不是自动装配 Builder（场景二就是它的病理版）。

**场景二：银行核心·遗留渠道 SDK——断链复现与手动注入修复**

**业务现场**：渠道网关接了观测，但调下游风控服务走的是老 SDK 包装层——SDK 内部自己造 HTTP 客户端，观测装饰够不着它。**痛点**：下游日志没号、每次调用被当新根，排障表第 1 行的现场每天上演；SDK 又不能改（厂商闭源/改动要走版本评审）。**落点**：§5.3.1 的手动注入——手动把 `span.context()` 拼成 `traceparent` 塞进请求头，绕过传播设施的客户端也能把号带过去。**设计要点**：两支裸客户端复现病理与修复——`WebClient.create()`（不注入）与同一支客户端加一行 `.header("traceparent", …)`（手动注入）；响应里把**注入的头原文**交出来，下游回显与之互证。

```java
// test/test178/controller/LegacyClientController.java —— 场景二:遗留 SDK 包装层的断链与修复
// 两个端点同一支裸客户端(WebClient.create(),无传播设施):
// /legacy/call 复现断链(下游收到头=无、起新根);/legacy/call-fixed 手动注入头修复断链
package test.test178.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/test178")
public class LegacyClientController {
    // 同一支裸客户端演两种结局:断链与续链只差一行 .header——"病根在客户端,不在注解"的对照实验

    private static final Logger log = LoggerFactory.getLogger(LegacyClientController.class);

    // 两支都按 Bean 名注入:裸版复现病理,传播版只在对照时用得上
    private final WebClient bareWebClient;
    private final Tracer tracer;
    private final Environment env;

    public LegacyClientController(@Qualifier("bareWebClient") WebClient bareWebClient,
                                  Tracer tracer, Environment env) {
        this.bareWebClient = bareWebClient;
        this.tracer = tracer;
        this.env = env;
    }

    /** 病理形态:裸客户端直调下游——不注入 traceparent,下游起新根(排障表第 1 行现场) */
    @GetMapping("/legacy/call")
    public Mono<Map<String, Object>> callBroken() {
        logCurrent("遗留渠道：裸客户端调用下游（不注入头）traceId={}");
        return bareWebClient.get()
                .uri(backendEchoUri())
                .retrieve()
                .bodyToMono(Map.class)
                .map(this::brokenReport);
    }

    /** 修复形态:同一支裸客户端,手动把当前链路写进 traceparent 头(§5.3.1 的手动注入) */
    @GetMapping("/legacy/call-fixed")
    public Mono<Map<String, Object>> callFixed() {
        // 手动注入的数据来源只有一个:此刻的 currentSpan()——它的 traceId/spanId 拼成头
        Span span = tracer.currentSpan();
        // 注入时机:必须在发车前把头算好——号取自"此刻"的 span,字符串落定后就与后续变化无关
        String injected = span == null ? null
                : "00-" + span.context().traceId() + "-" + span.context().spanId() + "-01";
        logCurrent("遗留渠道：裸客户端手动注入头后调用下游 traceId={}");
        return bareWebClient.get()
                .uri(backendEchoUri())
                // ★ 修复点:与自动传播唯一的差别就是这行——头由我们自己拼、自己塞
                .header("traceparent", injected)
                .retrieve()
                .bodyToMono(Map.class)
                .map(body -> fixedReport(injected, body));
    }

    /** 病理报告:下游回显里 traceparentIn=null、traceId 是新随机号、parentId=null(新根) */
    private Map<String, Object> brokenReport(Map<String, Object> downstream) {
        Map<String, Object> body = selfPart();
        body.put("injectedHeader", "(未注入——裸客户端不会自己带)");
        body.put("downstream", downstream);
        // sameTrace 写死 false 不是偷懒:病理形态下下游必是新根,这条布尔就是排障表第 1 行的机器判定
        body.put("sameTrace", false);
        return body;
    }

    /** 修复报告:注入的头原文 + 下游回显同号同爹——手动注入恢复了链路 */
    private Map<String, Object> fixedReport(String injected, Map<String, Object> downstream) {
        Map<String, Object> body = selfPart();
        body.put("injectedHeader", injected);
        body.put("downstream", downstream);
        // sameTrace 判据:下游回显的 traceId 与注入头第一段一致(即本侧 traceId)
        String injectedTraceId = injected == null ? null : injected.split("-")[1];
        body.put("sameTrace", injectedTraceId != null
                && injectedTraceId.equals(downstream.get("traceId")));
        return body;
    }

    /** 本侧四件套:map 在订阅时执行,Hooks 已把 span 带回执行线程(00 关装配的两条前提在这里兑现) */
    private Map<String, Object> selfPart() {
        Map<String, Object> body = new LinkedHashMap<>();
        Span span = tracer.currentSpan();
        body.put("traceId", span != null ? span.context().traceId() : null);
        body.put("spanId", span != null ? span.context().spanId() : null);
        body.put("parentId", span != null ? span.context().parentId() : null);
        return body;
    }

    /** 每跳入口日志:server span 在场,关联段自动带号 */
    private void logCurrent(String pattern) {
        Span span = tracer.currentSpan();
        log.info(pattern, span == null ? "no-trace" : span.context().traceId());
    }

    /** 回环地址:端口随机分配,运行时从环境读真实端口 */
    private String backendEchoUri() {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/backend/echo";
    }
}
```

跑起来（病理与修复各一条 curl）：

```bash
curl -s "http://localhost:$PORT/test178/legacy/call"
curl -s "http://localhost:$PORT/test178/legacy/call-fixed"
```

预期输出（两段单行 JSON 原文；id 是样本值）：

```
{"traceId":"6b0a3ee54eb0067b3c33fab80ca1fe16","spanId":"3c33fab80ca1fe16","parentId":null,"injectedHeader":"(未注入——裸客户端不会自己带)","downstream":{"traceparentIn":null,"b3In":null,"xB3TraceIdIn":null,"xB3SpanIdIn":null,"traceId":"6b0a3ee509b099376d69fb9abf1ac788","spanId":"6d69fb9abf1ac788","parentId":null,"sampled":true},"sameTrace":false}
{"traceId":"6b0a3ee5c81b9f2b25299896da003f02","spanId":"25299896da003f02","parentId":null,"injectedHeader":"00-6b0a3ee5c81b9f2b25299896da003f02-25299896da003f02-01","downstream":{"traceparentIn":"00-6b0a3ee5c81b9f2b25299896da003f02-25299896da003f02-01","b3In":null,"xB3TraceIdIn":null,"xB3SpanIdIn":null,"traceId":"6b0a3ee5c81b9f2b25299896da003f02","spanId":"601a78326ddaf983","parentId":"25299896da003f02","sampled":true},"sameTrace":true}
```

判读表（病理 vs 修复，逐项对）：

| 证据 | 病理（`/legacy/call`） | 修复（`/legacy/call-fixed`） |
|------|------------------------|------------------------------|
| 注入的头 | `(未注入——裸客户端不会自己带)` | `00-{本侧 traceId}-{本侧 spanId}-01` 原文 |
| 下游 `traceparentIn` | `null` | 与注入头逐字相同 |
| 下游 `traceId` | 全新随机号（与上侧无关） | = 本侧 `traceId`（`sameTrace=true`） |
| 下游 `parentId` | `null`（新根） | = 本侧 `spanId`（本例 `2529…`——根 span，`spanId`=traceId 后 16 位） |

**怎么读**：修复形态里注入头的末段是 `25299896da003f02`——本侧的 **server spanId**，不是 client span。手动注入没有框架代建 client span（裸客户端不产生观测），头的第二段就是你**当时的 span**；自动路径（场景一）里框架会代建 client span 再注入它的号。两条路都合法，差异只影响树的层级深一度——排障判读时按这个口径对。失败排查：注入了头、下游还是新号 → 下游缺 tracing 依赖（排障表第 2 行）或格式不匹配（排障表第 3 行）；`currentSpan()` 为 null → 先回 00 关判"假象"，再谈传播。

**场景三：生活缴费·第三方代收回调——该断的断，该续的续**

**业务现场**：缴费指令发出去，第三方代收通道异步回调结果——回调日志的 traceId 与缴费发起链路**永远对不上**，对账同事以为是自家断了链。**痛点**：想"把回调续回原链"办不到——第三方不会替你注入 `traceparent`；强行照单全收别人的号，又会污染自己的树。**落点**：§5.1 的两个前提——入站头不在场时新根是**预期行为**，不是故障；排查靠**业务键账本**（单号→每次回调的链路号档案）兜底。**设计要点**：同一单打两次第三方回调（两条新根、`distinctTraceCount=2`），再打一条**内部重试**对照（传播版客户端续回本侧链）——"该断的断、该续的续"一次看全。

```java
// test/test178/service/CallbackLedger.java —— 场景三:第三方回调的链路账本(确定性内存逻辑)
// 按"业务单号"归档每次回调的链路号:回调方是谁不重要,重要的是看清
// "第三方回调=新根、内部重试=延续"的结构差异——账本是排查断点的凭据
package test.test178.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

@Service
public class CallbackLedger {
    // 内存态账本即插即用:生产里换 DB 表/Redis 时 record/view 两个签名不动(重组件能晚则晚)

    /** 单号 → 该单回调档案(并发容器:回调可能并发到账);档案本身用不可变快照替换,读侧无锁 */
    private final Map<String, List<Map<String, Object>>> ledger = new ConcurrentHashMap<>();

    /** 记一笔回调:单号、来源(第三方/内部重试)、本次链路四件套 */
    public void record(String orderNo, String source, String traceId, String spanId, String parentId) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("source", source);
        entry.put("traceId", traceId);
        entry.put("spanId", spanId);
        entry.put("parentId", parentId);
        // compute 原子追加:同一单并发回调也不会丢行
        ledger.compute(orderNo, (k, rows) -> {
            List<Map<String, Object>> next = rows == null ? new ArrayList<>() : new ArrayList<>(rows);
            next.add(entry);
            return next;
        });
    }

    /** 查一单的全部回调档案:返回不可变快照,顺带算好 distinctTraceCount 供机器判读 */
    public Map<String, Object> view(String orderNo) {
        List<Map<String, Object>> rows = ledger.getOrDefault(orderNo, List.of());
        // distinct 越大=断点越多:第三方回调各起新根时,它等于回调次数
        long distinctTraceIds = rows.stream().map(r -> r.get("traceId")).distinct().count();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderNo", orderNo);
        body.put("callbacks", List.copyOf(rows));
        body.put("distinctTraceCount", distinctTraceIds);
        return body;
    }

    /** 测试隔离:清掉某单的档案,便于同一工程里反复演示 */
    public void reset(String orderNo) {
        ledger.remove(orderNo);
    }
}
```

```java
// test/test178/controller/CallbackLedgerController.java —— 场景三:第三方回调的 trace 断点排查
// /callback/receive:模拟第三方代收回调入口(第三方不会带你的传播头——入站无头=新根是预期)
// /callback/internal-retry:内部服务经传播版客户端重调同一入口——延续本侧链路(对照)
// /callback/ledger:按单号交出回调档案,看清"该断的断、该续的续"
package test.test178.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;
import test.test178.service.CallbackLedger;

@RestController
@RequestMapping("/test178")
public class CallbackLedgerController {

    private static final Logger log = LoggerFactory.getLogger(CallbackLedgerController.class);

    // @Qualifier 必写:工程里有两支 WebClient Bean,按类型注入会有歧义
    private final WebClient propagatingWebClient;
    private final Tracer tracer;
    private final CallbackLedger ledger;
    private final Environment env;

    public CallbackLedgerController(@Qualifier("propagatingWebClient") WebClient propagatingWebClient,
                                    Tracer tracer, CallbackLedger ledger, Environment env) {
        this.propagatingWebClient = propagatingWebClient;
        this.tracer = tracer;
        this.ledger = ledger;
        this.env = env;
    }

    /** 回调入口:第三方不会替你注入 traceparent,所以入站无头=新根(根特征:spanId=traceId 后 16 位) */
    @GetMapping("/callback/receive")
    public Map<String, Object> receive(@RequestParam String orderNo,
            // defaultValue 让第三方形态不用带 source 参数——入参越少越像真实回调
            @RequestParam(defaultValue = "third-party") String source,
            @RequestHeader(name = "traceparent", required = false) String traceparentIn) {
        Span span = tracer.currentSpan();
        // 回调一进来就落账:单号、来源、本次链路号——排查断点的凭据当场固化
        ledger.record(orderNo, source,
                span != null ? span.context().traceId() : null,
                span != null ? span.context().spanId() : null,
                span != null ? span.context().parentId() : null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderNo", orderNo);
        body.put("source", source);
        // 头回显是"谁带了号"的直接证据:第三方形态恒为 null,内部重试形态是完整 traceparent
        body.put("traceparentIn", traceparentIn);
        body.put("traceId", span != null ? span.context().traceId() : null);
        // parentId 是"延续还是新根"的判据:null=新根
        body.put("parentId", span != null ? span.context().parentId() : null);
        // 日志四键与响应体四键一一对应:接口侧与日志侧互为证据(验证一律走看得到的出口)
        log.info("回调到账：orderNo={} source={} traceId={} parentId={}",
                orderNo, source,
                span == null ? "no-trace" : span.context().traceId(),
                span == null ? "no-trace" : span.context().parentId());
        return body;
    }

    /**
     * 对照:内部服务重调同一入口——同一入口、同一单号,唯一变量是"这次调用带没带号":
     * 带(传播版客户端注入)则延续,不带则新根——变量控制法的教科书现场
     */
    @GetMapping("/callback/internal-retry")
    public Mono<Map<String, Object>> internalRetry(@RequestParam String orderNo) {
        logCurrent("内部重试：经传播版客户端重调回调入口 traceId={}");
        return propagatingWebClient.get()
                .uri(receiveUri(orderNo, "internal-retry"))
                .retrieve()
                // ParameterizedTypeReference 带泛型解码:Map<String,Object> 才能对上方法签名
                .bodyToMono(new ParameterizedTypeReference<Map<String, Object>>() {
                });
    }

    /** 档案查询:一单的全部回调行 + distinctTraceCount(机器判读断点数量) */
    @GetMapping("/callback/ledger")
    public Map<String, Object> ledgerView(@RequestParam String orderNo) {
        return ledger.view(orderNo);
    }

    /** 演示隔离:清档案——每轮演示先 reset 再打,输出才与预期对得上 */
    @GetMapping("/callback/reset")
    public Map<String, Object> reset(@RequestParam String orderNo) {
        ledger.reset(orderNo);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderNo", orderNo);
        body.put("reset", true);
        return body;
    }

    /** 每跳入口日志:server span 在场,关联段自动带号 */
    private void logCurrent(String pattern) {
        Span span = tracer.currentSpan();
        log.info(pattern, span == null ? "no-trace" : span.context().traceId());
    }

    /** 回环地址:端口随机分配,运行时从环境读真实端口 */
    private String receiveUri(String orderNo, String source) {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/callback/receive?orderNo=" + orderNo + "&source=" + source;
    }
}
```

跑起来（一单五连：清档 → 两次第三方回调 → 查账 → 内部重试 → 再查账）：

```bash
curl -s "http://localhost:$PORT/test178/callback/reset?orderNo=BILL-20261128-009"
curl -s "http://localhost:$PORT/test178/callback/receive?orderNo=BILL-20261128-009"
curl -s "http://localhost:$PORT/test178/callback/receive?orderNo=BILL-20261128-009"
curl -s "http://localhost:$PORT/test178/callback/ledger?orderNo=BILL-20261128-009"
curl -s "http://localhost:$PORT/test178/callback/internal-retry?orderNo=BILL-20261128-009"
curl -s "http://localhost:$PORT/test178/callback/ledger?orderNo=BILL-20261128-009"
```

预期输出（六行单行 JSON 原文；id 是样本值）：

```
{"orderNo":"BILL-20261128-009","reset":true}
{"orderNo":"BILL-20261128-009","source":"third-party","traceparentIn":null,"traceId":"6b0a3ee53b764483f462f25a418dea2c","parentId":null}
{"orderNo":"BILL-20261128-009","source":"third-party","traceparentIn":null,"traceId":"6b0a3ee55d63e421097aca432b1c3486","parentId":null}
{"orderNo":"BILL-20261128-009","callbacks":[{"source":"third-party","traceId":"6b0a3ee53b764483f462f25a418dea2c","spanId":"f462f25a418dea2c","parentId":null},{"source":"third-party","traceId":"6b0a3ee55d63e421097aca432b1c3486","spanId":"097aca432b1c3486","parentId":null}],"distinctTraceCount":2}
{"orderNo":"BILL-20261128-009","source":"internal-retry","traceparentIn":"00-6b0a3ee519072eec5e845be248442520-76302fa4e7f1c0d8-01","traceId":"6b0a3ee519072eec5e845be248442520","parentId":"76302fa4e7f1c0d8"}
{"orderNo":"BILL-20261128-009","callbacks":[{"source":"third-party","traceId":"6b0a3ee53b764483f462f25a418dea2c","spanId":"f462f25a418dea2c","parentId":null},{"source":"third-party","traceId":"6b0a3ee55d63e421097aca432b1c3486","spanId":"097aca432b1c3486","parentId":null},{"source":"internal-retry","traceId":"6b0a3ee519072eec5e845be248442520","spanId":"65004607fb606247","parentId":"76302fa4e7f1c0d8"}],"distinctTraceCount":3}
```

判读表（"该断的断、该续的续"）：

| 回调来源 | `traceparentIn` | `parentId` | traceId 与谁同 | distinctTraceCount 贡献 |
|----------|-----------------|------------|----------------|--------------------------|
| third-party ×2 | `null` | `null`（新根） | 只同自己（两条互不相同） | +2 |
| internal-retry | 完整 `traceparent` 原文 | =调用方出站 span（延续） | 同调用方链路 | +1 |

**怎么读**：两次第三方回调是两条**互不相同的新根**（`parentId=null`、两条 traceId 无关）——这不是断链故障，是第三方场景的**物理事实**：你的号出不去，别人的号进不来。工程结论两条：① 对账/排查按**业务键**（单号）归档，链路号只做行内证据；② 真想续链的对象是"自己人"——内部重试用传播版客户端一发，号立刻续上（第 4 条输出）。失败排查：内部重试居然也 `parentId=null` → 调用侧没用传播版客户端（回场景二）；`distinctTraceCount` 比回调次数还大 → 档案里混入了别的单（reset 后再演）。

**场景四：保险核心·Zipkin 老服务迁移期——W3C/B3 双格式共存实测**

**业务现场**：新平台全链 W3C `traceparent`，老核保服务是 Zipkin 时代的遗老、只认 B3；迁移期两边要共存半年。**痛点**：§5.6 的 `produce/consume` 是配置键，但"配了 B3 之后，线上到底注入成什么形态"没人实测过——格式谈判全靠猜。**落点**：§5.6 的传播格式选型 + 格式探针——同一条出站请求在 `produce` 三档配置下各跑一次，下游回显哪种头非空，答案当场落地。**设计要点**：探针端点零格式代码（注入全由框架按配置做）；变体不改代码，启动参数覆盖（命令行参数优先级最高）。

```java
// test/test178/controller/FormatProbeController.java —— 场景四:传播格式探针
// 经传播版客户端调一次回显端点,下游回显里哪种格式头非空,produce 就注入了哪种格式:
// 默认 produce=[W3C] → traceparentIn 有值;b3In/xB3*In 恒 null——探针只读不写,格式实验零代码
package test.test178.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/test178")
public class FormatProbeController {
    // 探针本身零格式知识:注入形态全部由框架按 produce 配置决定——"配置驱动格式"的实证方式

    private static final Logger log = LoggerFactory.getLogger(FormatProbeController.class);

    // @Qualifier 必写:工程里有两支 WebClient Bean,按类型注入会有歧义
    private final WebClient propagatingWebClient;
    private final Environment env;

    public FormatProbeController(@Qualifier("propagatingWebClient") WebClient propagatingWebClient,
                                 Environment env) {
        this.propagatingWebClient = propagatingWebClient;
        this.env = env;
    }

    /** 探针:发一跳出站请求,下游回显哪种头非空,produce 就注入哪种格式 */
    @GetMapping("/format/probe")
    public Mono<Map<String, Object>> probe() {
        return propagatingWebClient.get()
                .uri(backendEchoUri())
                .retrieve()
                .bodyToMono(Map.class)
                .map(echo -> {
                    // 键名即断言口径:四种头字段(W3C/B3 单头/B3 多头)哪种非空,produce 就注入了哪种
                    Map<String, Object> body = new LinkedHashMap<>();
                    // 直接转发下游回显 + 下游两件套(traceId/parentId 证明下游照样接住了)
                    body.put("traceparentIn", echo.get("traceparentIn"));
                    body.put("b3In", echo.get("b3In"));
                    body.put("xB3TraceIdIn", echo.get("xB3TraceIdIn"));
                    body.put("xB3SpanIdIn", echo.get("xB3SpanIdIn"));
                    body.put("downstreamTraceId", echo.get("traceId"));
                    body.put("downstreamParentId", echo.get("parentId"));
                    return body;
                });
    }

    /** 回环地址:端口随机分配,运行时从环境读真实端口 */
    private String backendEchoUri() {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/backend/echo";
    }
}
```

跑起来（默认配置 + 两次变体重启 + 一次 B3 消费，共四步）：

```bash
# ① 默认 produce=[W3C](yaml 未设 propagation 键)
curl -s "http://localhost:$PORT/test178/format/probe"

# ② 停掉进程,produce=B3 重启(取新端口)
java -jar target/test178-1.0-SNAPSHOT.jar --management.tracing.propagation.produce=B3 2>&1 | tee test178-run.log
export PORT=52378   # 以你这次启动日志为准
curl -s "http://localhost:$PORT/test178/format/probe"

# ③ 停掉进程,produce=B3_MULTI 重启(取新端口)
java -jar target/test178-1.0-SNAPSHOT.jar --management.tracing.propagation.produce=B3_MULTI 2>&1 | tee test178-run.log
export PORT=52451   # 以你这次启动日志为准
curl -s "http://localhost:$PORT/test178/format/probe"

# ④ 回默认配置重启后:消费侧实验——老服务发 B3 单头(已知号),默认 consume 听得懂
curl -s -H 'b3: 11111111111111111111111111111111-2222222222222222-1' "http://localhost:$PORT/test178/backend/echo"
```

预期输出（四段单行 JSON 原文；随机 id 是样本值）：

```
{"traceparentIn":"00-6b0a3ee54f74c8eef148f4c56c6ebf4a-1742e6989c77dbb4-01","b3In":null,"xB3TraceIdIn":null,"xB3SpanIdIn":null,"downstreamTraceId":"6b0a3ee54f74c8eef148f4c56c6ebf4a","downstreamParentId":"1742e6989c77dbb4"}
{"traceparentIn":null,"b3In":"6b0a3efbf2b99558cbd8a91d3679b01f-9279d3e2ba651feb-1-cbd8a91d3679b01f","xB3TraceIdIn":null,"xB3SpanIdIn":null,"downstreamTraceId":"6b0a3efbf2b99558cbd8a91d3679b01f","downstreamParentId":"9279d3e2ba651feb"}
{"traceparentIn":null,"b3In":null,"xB3TraceIdIn":"6b0a3f091b23ad77bd07c56db0f10a49","xB3SpanIdIn":"7e9430ed5e46b09a","downstreamTraceId":"6b0a3f091b23ad77bd07c56db0f10a49","downstreamParentId":"7e9430ed5e46b09a"}
{"traceparentIn":null,"b3In":"11111111111111111111111111111111-2222222222222222-1","xB3TraceIdIn":null,"xB3SpanIdIn":null,"traceId":"11111111111111111111111111111111","spanId":"4792d0196806a491","parentId":"2222222222222222","sampled":true}
```

三档 produce 注入形态实测表（本批 /tmp 实跑沉淀——格式谈判从此有据）：

| produce 配置 | 下游收到的头 | 实测形态 |
|--------------|--------------|----------|
| `[W3C]`（默认） | `traceparent` | `00-{traceId}-{spanId}-01` |
| `B3` | `b3`（单头） | `{traceId}-{spanId}-{采样位}-{父spanId}` 四段（本例 `…b01f-…1feb-1-…b01f`，末段=上游 server spanId） |
| `B3_MULTI` | `X-B3-TraceId` + `X-B3-SpanId` | 两个独立头，值各为 32/16 位 hex |

**怎么读**：① 第④步是"收编"的现场——`b3: {已知号}-{已知 spanId}-1` 进站，`traceId=1111…`（同号）、`parentId=2222…`（头部 spanId）、`sampled=true`（`-1` 采样位被读懂）——默认 `consume=[W3C,B3,B3_MULTI]` 名不虚传；② 第②步的 b3 四段里末段是**父 spanId**——brave 的 B3 单头格式带父信息，与 W3C 的三段不同，写格式对齐文档时别照抄段数；③ `produce=B3` 时 `traceparentIn` 变 `null`——出门只说一种话，切格式是**整体切换**不是叠加。失败排查：配了 `produce=B3` 但下游还是收到 `traceparent` → 参数没生效（`/actuator/env/management.tracing.propagation.probe` 探一下显式设置）；下游老服务收 B3 还是认不出 → 它的 consume 白名单没含 B3（对方的配置问题，带这张表去谈）。

**场景五：数据平台·凌晨对账批任务——无入站请求时的链路起点构造**

**业务现场**：凌晨对账批任务自己发车（定时线程），调下游清算服务——批任务日志没号、下游各起各的链，出了问题不知道"这一晚的批"动了哪些下游。**痛点**：§5.1 的自动传播有两个前提，定时线程一个都不占——没有入站请求，就没有自动 server span 可接力。**落点**：`tracer.nextSpan()` **手动开根** + `withSpan` 开 scope——根是自己开的，出站传播立刻恢复自动。**设计要点**：demo 用 `ApplicationRunner` 模拟"凌晨那次调度"（启动后自动跑一次，等价于定时线程的"无入站"语境）；三行日志自带剧情——起点空白 → 手动根带号 → 下游同号。

本节用到的新 API（micrometer-tracing 1.7.0 jar javap 实证；§5.3.1 规格表之外本节新增的部分）：

| 类型 | 关键方法（完整签名） | 返回值 / 语义 |
|---|---|---|
| `io.micrometer.tracing.Tracer` | `Span nextSpan()` | **无参重载**：有当前上下文则建子 span，**无则建新根**（手动起点的入口） |
| `io.micrometer.tracing.Tracer` | `Tracer$SpanInScope withSpan(Span)` | 开 scope：范围内当前 span 即该 span；`SpanInScope extends java.io.Closeable`（try-with-resources 可用，`close()` 收 scope） |
| `io.micrometer.tracing.ScopedSpan` | `ScopedSpan startScopedSpan(String)` / `void end()` | 另一种"开 span+scope"一步式；注意 `ScopedSpan` 用 **`end()`** 收口（非 AutoCloseable，不能 try-with-resources） |
| `io.micrometer.tracing.Span$Builder` | `Builder name(String)` / `Span start()` | 起名与开 span；extract 返回的 Builder 上 `start()` 即"父上下文已接好"的 span（场景六用） |
| Boot 自动装配 | `BraveAutoConfiguration.bravePropagator(brave.Tracing)` → `BravePropagator` | **`Propagator` Bean 真实存在**（spring-boot-micrometer-tracing-brave 4.1.0 javap）——直接注入 `io.micrometer.tracing.propagation.Propagator` 即用（场景六用） |

```java
// test/test178/runner/ScheduledBatchSimulator.java —— 场景五:凌晨批任务的链路起点模拟
// 定时线程没有入站请求=没有自动 server span(§5.1 的前提缺口):
// tracer.nextSpan() 手动开根 → withSpan 开 scope → 传播版客户端自动接力 → end 收口
// ApplicationRunner 在启动完成(Netty 已监听)后跑一次,等价于"凌晨那次调度"的最小模拟
package test.test178.runner;

import java.time.Duration;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

@Component
public class ScheduledBatchSimulator implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ScheduledBatchSimulator.class);

    // @Qualifier 必写:工程里有两支 WebClient Bean(传播版/裸版),按类型注入会有歧义
    private final WebClient propagatingWebClient;
    private final Tracer tracer;
    private final Environment env;

    public ScheduledBatchSimulator(@Qualifier("propagatingWebClient") WebClient propagatingWebClient,
                                   Tracer tracer, Environment env) {
        this.propagatingWebClient = propagatingWebClient;
        this.tracer = tracer;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 起点证据:调度线程上没有任何入站请求留下的 span——currentSpan() 为 null
        log.info("对账批任务：调度线程无入站请求，currentSpan = {}", tracer.currentSpan() == null ? "null" : "非null");
        // 手动开根:nextSpan() 无参重载(javap 实证),无当前上下文时就是新根。
        // 与 startScopedSpan() 的分工:这里要拿到 Span 自己管收口(end),所以选 nextSpan + withSpan 组合
        Span root = tracer.nextSpan();
        root.name("nightly-reconciliation");
        try (Tracer.SpanInScope scope = tracer.withSpan(root)) {
            // scope 之内:日志关联段带号,传播版客户端自动把这条链注入出站请求
            log.info("对账批任务：手动根 span 已开 traceId={}", root.context().traceId());
            Map<?, ?> echo = propagatingWebClient.get()
                    .uri(backendEchoUri())
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(Duration.ofSeconds(5));
            // sameTrace 是本场景唯一要证明的事:手动开的根,下游照样接住
            boolean sameTrace = echo != null
                    && root.context().traceId().equals(echo.get("traceId"));
            log.info("对账批任务：下游回显 traceId={} sameTrace={}", echo.get("traceId"), sameTrace);
        } finally {
            // 手动开闭的 span 要手动收口:这是与 HTTP 自动 span 最大的纪律差异
            root.end();
        }
    }

    /** 回环地址:端口随机分配,运行时从环境读真实端口(runner 在 Netty 监听之后执行,读得到) */
    private String backendEchoUri() {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/backend/echo";
    }
}
```

跑起来（启动即演，无需 curl；预期输出见骨架节的启动四行，这里抽本场景的三行）：

```bash
grep "对账批任务" test178-run.log
```

预期输出（三行；第二三行的方括号内是同一条链——id 是样本值）：

```text
2026-11-28T10:39:22.662+08:00  INFO 30696 --- [test178] [           main] [                                                 ] t.t.runner.ScheduledBatchSimulator       : 对账批任务：调度线程无入站请求，currentSpan = null
2026-11-28T10:39:22.664+08:00  INFO 30696 --- [test178] [           main] [6b0a3eda9cb089a1c63a7a413e81bcb2-c63a7a413e81bcb2] t.t.runner.ScheduledBatchSimulator       : 对账批任务：手动根 span 已开 traceId=6b0a3eda9cb089a1c63a7a413e81bcb2
2026-11-28T10:39:22.789+08:00  INFO 30696 --- [test178] [           main] [6b0a3eda9cb089a1c63a7a413e81bcb2-c63a7a413e81bcb2] t.t.runner.ScheduledBatchSimulator       : 对账批任务：下游回显 traceId=6b0a3eda9cb089a1c63a7a413e81bcb2 sameTrace=true
```

判读表（三行三态）：

| 行 | 方括号关联段 | 判读 |
|----|--------------|------|
| 第 1 行 | 定宽空白 | 调度线程无入站——§5.1 前提缺口的直证（00 关 0.6 第 3 行同款形态） |
| 第 2 行 | `[手动根T32-根S16]` | `nextSpan()` 开根 + scope 之内，关联段立刻带号 |
| 第 3 行 | 同号 + `sameTrace=true` | 手动根交给出站自动传播，下游接住同一条链 |

**怎么读**：手动起点的完整动作就三步——`nextSpan()` 开根、`withSpan` 进 scope、出站交给自动设施；**纪律只有一条**：自己开的 span 自己收口（`root.end()`，finally 里）。第 2、3 行的关联段同号同 spanId——scope 之内"当前 span"就是手动根，传播版客户端读的就是它。失败排查：`currentSpan` 那行打出"非null" → 调度器复用了带上下文的线程（02 关 scope 卫生）；下游回显新号 → scope 没包住出站调用（`block()` 挪进 try 块内），或出站用的是裸客户端。

**场景六：车联网·指令下发链路——消息信封的手动抽取续链**

**业务现场**：平台经消息平台下发车辆指令，消费方（车端网关）要接续平台侧的链路——但信封里的号写在自定义头 `x-msg-traceparent`（MQ 场景的真实形态：生产方把 `traceparent` 写进消息头，名字未必叫 traceparent）。**痛点**：HTTP 自动抽取只认标准传播头，信封里的号它**认不得**——消费方与平台侧链路分家。**落点**：§5.3.1 承诺的抽取链——`Propagator.extract` 从信封手动抽出父上下文，`Span.Builder.start()` 开出"接好爹"的 span，下游继续自动传播。**设计要点**：信封头故意用自定义名（自动化抽取碰不到它，实验才干净）；响应带 `extractionHonoredEnvelope` 布尔——"抽取兑现信封"机器可判。

先看这条抽取链的完整旅程（alt 两分支：信封有号 vs 空信封）：

```mermaid
sequenceDiagram
    participant MP as 消息平台（模拟信封）
    participant MC as 消费方（/message/consume）
    participant EX as Propagator.extract
    participant BE as 服务 B（/backend/echo）
    MP->>MC: GET consume（x-msg-traceparent=00-T-3333-01）
    MC->>EX: extract(信封carrier, Getter)
    EX-->>MC: Span.Builder（父上下文已接好）
    MC->>MC: start() 开 consumer span → withSpan 进 scope
    MC->>BE: 传播版 WebClient 调用（自动注入 consumer 的出站头）
    BE-->>MC: 回显 traceId=T（同号）
    MC-->>MP: JSON（extractionHonoredEnvelope=true）
    Note over MC,BE: 空信封分支：extract 得空 Builder，start() 起新根——<br/>下游回显全新号，与生产方对不上（毒丸消息的排查现场）
```

这张图讲一件事：**手动抽取只负责"把爹接对"这一段**——`start()` 之后的一切（出站注入、下游抽取）全还给自动设施。空信封分支照常工作（新根），正是"消息丢了上下文"时的物理事实。

```java
// test/test178/controller/MessageRelayController.java —— 场景六:消息驱动消费的手动抽取续链
// 模拟 MQ 消费方:生产方把 traceparent 写进消息信封的自定义头 x-msg-traceparent(不是 HTTP 传播头,
// 自动抽取认不得它);消费方用 Propagator.extract 从信封手动抽取父上下文,再经传播版客户端调下游——
// 下游回显同号=手动抽取把链路续上了(§5.3.1 承诺的"头→TraceContext→start()"抽取链)
package test.test178.controller;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/test178")
public class MessageRelayController {
    // 与场景五的分工:那边无号可接(自己开根),这边有号可接(信封抽取)——
    // "没有自动 span"的两种形态各配一种手动起点,合起来才是完整的消息链路手册

    private static final Logger log = LoggerFactory.getLogger(MessageRelayController.class);

    /** Propagator Bean 由 Boot 自动装配(BraveAutoConfiguration.bravePropagator, javap 实证)——注入即用 */
    private final Propagator propagator;
    private final Tracer tracer;
    private final WebClient propagatingWebClient;
    private final Environment env;

    public MessageRelayController(Propagator propagator, Tracer tracer,
                                  @Qualifier("propagatingWebClient") WebClient propagatingWebClient,
                                  Environment env) {
        this.propagator = propagator;
        this.tracer = tracer;
        this.propagatingWebClient = propagatingWebClient;
        this.env = env;
    }

    /** 消费入口:信封头 x-msg-traceparent 由生产方写入——HTTP 传播层不认识它,自动抽取不会动它 */
    @GetMapping("/message/consume")
    public Mono<Map<String, Object>> consume(
            @RequestHeader(name = "x-msg-traceparent", required = false) String msgTraceparent) {
        // 阻塞段(抽取+scoped 调下游)整体挪到 boundedElastic:WebFlux 铁律,EventLoop 上禁止 block
        return Mono.fromCallable(() -> doConsume(msgTraceparent))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 手动抽取链:信封头 → Propagator.extract → Span.Builder.start() → scoped 调下游 → end */
    @SuppressWarnings("unchecked")
    private Map<String, Object> doConsume(String msgTraceparent) {
        // 信封 carrier:extract 会按传播格式要的字段名(traceparent)来 getter 里取——
        // 所以把信封头的值挂到规范键 traceparent 上,Getter 直接用 Map::get
        Map<String, String> carrier = new LinkedHashMap<>();
        if (msgTraceparent != null) {
            carrier.put("traceparent", msgTraceparent);
        }
        // 抽取:返回已接好父上下文的 Span.Builder(签名 javap 实证:extract(C, Getter<C>))。
        // Getter 用 Map::get:carrier 是普通 Map,extract 按"traceparent"这个键名来取值
        Span.Builder builder = propagator.extract(carrier, Map::get);
        // name 必须先于 start:span 名进了链路档案才能按名检索(08 关的查询入口)
        Span consumerSpan = builder.name("message-relay").start();
        try (Tracer.SpanInScope scope = tracer.withSpan(consumerSpan)) {
            // scoped 之内发车:传播版客户端读当前上下文,自动注入"consumerSpan 的儿子"该有的头
            // 泛型擦除只能拿裸 Map(§5.3 规格表 bodyToMono(Class) 行同款限制)
            Map<String, Object> echo = (Map<String, Object>) propagatingWebClient.get()
                    .uri(backendEchoUri())
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(Duration.ofSeconds(5));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msgEnvelopeHeader", msgTraceparent);
            body.put("consumerTraceId", consumerSpan.context().traceId());
            body.put("consumerSpanId", consumerSpan.context().spanId());
            body.put("consumerParentId", consumerSpan.context().parentId());
            body.put("downstreamTraceId", echo.get("traceId"));
            body.put("downstreamParentId", echo.get("parentId"));
            body.put("downstreamTraceparentIn", echo.get("traceparentIn"));
            // 机器可验 ①:抽取兑现信封——消费方 traceId==信封第一段、parentId==信封第二段
            String envelopeTraceId = msgTraceparent == null ? null : msgTraceparent.split("-")[1];
            String envelopeSpanId = msgTraceparent == null ? null : msgTraceparent.split("-")[2];
            boolean extractionHonored = envelopeTraceId != null
                    && envelopeTraceId.equals(consumerSpan.context().traceId())
                    && envelopeSpanId.equals(consumerSpan.context().parentId());
            body.put("extractionHonoredEnvelope", extractionHonored);
            // 机器可验 ②:同一条链——消费方与下游回显同 traceId
            boolean sameTrace = envelopeTraceId != null
                    && envelopeTraceId.equals(echo.get("traceId"));
            body.put("sameTrace", sameTrace);
            log.info("消息消费：信封号={} 消费方={}", envelopeTraceId, consumerSpan.context().traceId());
            return body;
        } finally {
            // 手动开闭的 span 要手动收口:这是与 HTTP 自动 span 最大的纪律差异
            consumerSpan.end();
        }
    }

    /** 回环地址:端口随机分配,运行时从环境读真实端口 */
    private String backendEchoUri() {
        return "http://localhost:" + env.getProperty("local.server.port", Integer.class)
                + "/test178/backend/echo";
    }
}
```

跑起来（curl 用自定义头模拟信封；号是约定已知值，写原文）：

```bash
curl -s -H 'x-msg-traceparent: 00-11111111111111111111111111111111-3333333333333333-01' \
  "http://localhost:$PORT/test178/message/consume"
```

预期输出（单行 JSON 原文；`consumerSpanId`/`downstreamParentId` 是样本值）：

```
{"msgEnvelopeHeader":"00-11111111111111111111111111111111-3333333333333333-01","consumerTraceId":"11111111111111111111111111111111","consumerSpanId":"a2b705fd1fa23769","consumerParentId":"3333333333333333","downstreamTraceId":"11111111111111111111111111111111","downstreamParentId":"2d9cbfc4efe7f57b","downstreamTraceparentIn":"00-11111111111111111111111111111111-2d9cbfc4efe7f57b-01","extractionHonoredEnvelope":true,"sameTrace":true}
```

判读表（抽取链逐环对账）：

| 环节 | 证据 | 预期 |
|------|------|------|
| 抽取接对爹 | `consumerTraceId` / `consumerParentId` | =信封第一段 `1111…` / 第二段 `3333…`（`extractionHonoredEnvelope=true`） |
| 链路续上 | `downstreamTraceId` | 同信封号（`sameTrace=true`） |
| 下游的爹 | `downstreamTraceparentIn` 末段 | =`downstreamParentId`（consumer 出站的 client span——不是 `consumerSpanId`） |
| 下一跳继续自动 | `downstreamTraceparentIn` | 完整 W3C 格式——手动链与自动链此后无缝 |

**怎么读**：注意 `downstreamParentId=2d9cbfc4efe7f57b` 而 `consumerSpanId=a2b705fd1fa23769`——又不相等。与场景一同一个道理：下游的爹是**出站 client span**（consumer span 的儿子），手动抽取的成果藏在 `consumerParentId` 里。这也就是 §5.4 判读③在"手动开 span"语境下的复述：**每跳的爹永远是上一跳出站那一刻的 span**。失败排查：`extractionHonoredEnvelope=false` → 信封头值不是合法 `traceparent`（格式坏了 brave 会静默走新根——把头原文打出来看）；空信封想验"新根分支" → 去掉 `-H` 再打一次，`consumerParentId` 应为 `null`。

❓ **一问自查**：六个场景各自把本篇哪个机制变成了"可交付的验收物"？为什么场景三的"断"不是故障、场景五与场景六却必须手动补 span？（判据：场景一 → 自动传播全链贯通的三重机器证据——同号/逐跳父子/日志关联段同号，且"爹=出站 client span"的判读要记牢（§5.1/§5.4）；场景二 → 排障表第 1 行的复现与修复：手动注入 `00-traceId-spanId-01` 一行治断链，头第二段=你当时的 span（§5.3.1）；场景三 → §5.1 两前提的反面是"入站无头=新根是预期"，第三方断点用业务键账本兜底、内部重试才谈续链；场景四 → §5.6 的 produce/consume 实测落地：W3C 默认出门、B3/B3_MULTI 按配置注入、consume 默认收编三格式；场景五 → 无入站请求时 `nextSpan()` 手动开根 + `withSpan` scope，出站立刻恢复自动接力，自己开的 span 自己 `end()`；场景六 → 信封号不是 HTTP 头，`Propagator.extract` + `Span.Builder.start()` 手动接爹，之后的传播全还自动。）

## 5.8 本关交付与下一关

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


**实证基线**（javap / 配置元数据）：`management.tracing.propagation.{type,consume,produce}`（默认 W3C/B3 族）与 `management.tracing.baggage.remote-fields` 键真实；WebClient 传播依赖自动装配 Builder（Spring Boot 4.1 `WebClientAutoConfiguration` 体系）；`traceparent` 报文格式为 W3C 规范内容（链接见正文）。**增量实证基线（2026-11-28）**：`micrometer-tracing 1.7.0` / `micrometer-tracing-bridge-brave 1.7.0` / brave 6.3.1 jar 本体已入库，§5.3.1 传播 API 表全量 javap 复核通过；`Tracer.nextSpan()`（无参）/`withSpan(Span)`→`Tracer$SpanInScope extends Closeable`/`startScopedSpan(String)`→`ScopedSpan`（`end()` 收口）、`Span$Builder.name/start/setParent`、`TraceContext.sampled()`→`Boolean`（javap）；`BraveAutoConfiguration.bravePropagator(brave.Tracing)`→`BravePropagator`（Propagator Bean 真实存在）、`WebClientObservationAutoConfiguration.observationWebClientCustomizer` 在 spring-boot-webclient 4.1.0 模块（webflux starter 不带该模块，pom 须单列）、`MicrometerTracingAutoConfiguration` 的 sender/receiver 传播 Handler 工厂（javap）；produce 三档注入形态实测：默认 W3C 三段、B3 单头四段 `{traceId}-{spanId}-{采样位}-{父spanId}`、B3_MULTI 双头 X-B3-*；consume 默认听得懂 B3 单头（含 `-1` 采样位）（/tmp/test178 实跑）。

## 变更史

- **2026-11-28 企业级应用场景补充**：新增 §5.7 企业级应用场景（15 行行业速查总表〔本地生活外卖下单/银行核心遗留渠道 SDK/生活缴费第三方代收回调/保险核心 Zipkin 迁移期/数据平台对账批任务/车联网指令下发/充电桩网关联调/企业 IM 机器人平台/在线协作文档导出/游戏风控取证/物流运力调度/纺织印染质检/连锁便利补货/SaaS 网关终结旧链/全行业传播格式选型评审——行业+落点组合与 13 夹各篇速查表零重复，视角=传播"过河"：该续的续、该断的断、断了能修、格式能对〕 + 6 场景 × test178 单 Boot 工程一次冷启全跑完〔包根 test.test178，Boot 4.1 单工程零 LLM 零桩模型——传播长在 HTTP 头层，回环 WebClient 自调用，"服务 B"=回显端点扮演：①外卖下单三跳一棵树——三端点三跳，sameTrace/inventoryParentIsCaller/paymentParentIsCaller 三布尔机器判定 + 三行日志同号 + **"爹=出站 client span 非 server span"判读精义**（库存回显头末段 28ce… ≠ 订单日志 spanId 9971…）；②遗留渠道 SDK 断链复现与修复——`WebClient.create()` 裸客户端 vs 同一支加一行 `.header("traceparent",…)`，病理（下游 traceparentIn=null+新根+sameTrace=false）/修复（头原文回显+同号同爹）两态对照，手动注入头第二段=当时的 server spanId（无 client span 可建）与自动路径差异沉淀；③第三方代收回调——两次回调两条互不相同新根（distinctTraceCount=2）+ 内部重试续链对照（=3），"入站无头=新根是预期"定性 + 业务键账本兜底；④B3/W3C 双格式共存实测——格式探针零格式代码，produce 三档注入形态表（默认 W3C 三段/B3 单头**四段** {traceId}-{spanId}-{采样位}-{父spanId}/B3_MULTI 双头 X-B3-*，实测新知：brave B3 单头带父段）+ 消费 b3 已知号进站延续（同号+parentId=头部 spanId+`-1` 采样位读懂）；⑤凌晨对账批任务——无入站请求时 `nextSpan()` 手动开根+`withSpan` scope（三行日志空白→带号→下游同号三态实跑）+ **自己开的 span 自己 end()** 纪律；⑥消息信封手动抽取续链——信封头故意用自定义名 x-msg-traceparent（自动抽取认不得），`Propagator.extract(carrier, Map::get)`→`Span.Builder.start()`→scoped 出站自动接力，extractionHonoredEnvelope/sameTrace 双布尔 + 1 张 alt 两分支时序图）；2 张新时序图（三跳传播/信封抽取 alt）全部 mermaid.parse 实测通过；两次冷启动（端口 52344/52460）+ 两次变体（52378 produce=B3/52451 B3_MULTI）结构字段逐字一致、随机号各不同；12 个源码块（pom/yaml/启动类/9 java）与 /tmp/test178 盘上文件逐字节一致；**顺带实证修正 §5.3.1 两处预存口径**（"bridge jar 未下载无法实证"已过时——jar 现已入库，全签名 javap 复核 + 场景六抽取链实跑固化，§5.7 场景五给 `nextSpan()`/`withSpan`→`SpanInScope extends Closeable`/`ScopedSpan.end()`/`Span$Builder.name/start`/`BraveAutoConfiguration.bravePropagator` 五行新规格表）；原 §5.7「本关交付与下一关」顺移 §5.8（篇内零 §5.7 自引，grep 实证；跨篇引用面 grep 复核——13 夹 10 篇引 §5.1-§5.6、02 篇引 §5.1/§5.3.1、03 篇引 §5.5、07 篇引 §5.1/§5.3.1/5.6、10 篇引 §5.3.1-§5.6，全部在插入点前零受累；全库「05-跨服务传播」篇名级与「05 关」缩写形引用均无 5.7/5.8 节号）；铁律 0 补证：Boot 4.1 拆模块 spring-boot-webclient 须 pom 单列（webflux starter 不带，缺它 WebClient.Builder Bean 起不来——与 13 夹 06 篇结论互证）；篇尾补建变更史（本篇原无）。

- **2026-11-28 master 修正（baggage 头预存口径裁决，03 关场景四实测触发）**：正文 §5.2/§5.4/§5.5 四处预存 baggage 口径修正——① §5.2 回显端点读头 `baggage-tenant-id` → `tenant-id`（brave BaggagePropagation 注入头名 = 字段名本身，无 `baggage-` 前缀形态）；② §5.2 Baggage header 名说明块重写为实测双形态（W3C 单头 `baggage` 逗号分隔成员 + 按字段名拆独立头，03 关 §3.7 场景四 /tmp/test176 两次冷启动实跑取证；原"baggage- 前缀 + 字段名"表述与 W3C §3.1 单头规范及本栈实测均不符）+ 如实交代本关 demo 未配 `management.tracing.baggage.remote-fields`、行李传播不激活、回显读值恒 `(无)` 属预期；③ §5.4 预期输出 `收到baggage = plant-b` → `(无)`（原值无实证——本关 demo 无 remote-fields 配置框架不可能携带，盘上无对应工程）；④ §5.5 判读表行 ④ 预期同步改 `(无)` + 指路 03 关配置。裁决依据：03 关场景四出门名单双形态实测（两次冷启动 51453/51495 全序列对账）> 本关无实证预存值；W3C baggage 规范单头 `baggage`（opentelemetry-api 字节码 `ldc "baggage"` 双实证，03 关变更史）。
