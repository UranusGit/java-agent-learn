# WebFlux 测试与性能调优：从 StepVerifier 到压测调参

> **定位**：本系列收官篇（前置：[教程 03-WebFlux与响应式编程/05-WebFlux进阶实战]、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。前六篇建的"时序敏感、线程敏感"的管道，靠肉眼读代码测不住——本文给出**测试三板斧（StepVerifier/WebTestClient/Sinks 时序测试）**与**调优四层（Netty/连接池/背压/观测指标）**。API：reactor-core 3.8.6、reactor-netty 1.3.6（实证）；`WebTestClient` 所在 spring-test 7.0.8 本地已有 jar（javap 实证，starter 需在 pom.xml 添加）；reactor-test 本地暂无 jar，相关 API 标注「需添加依赖」。「通用测试策略？→ [教程 17-测试策略]」


## 1. 为什么响应式测试是另一个物种

MVC 测试断言"返回值"；WebFlux 要断言的是**随时间展开的信号序列**（next/error/complete 的顺序与时机）、以及**线程行为**（哪段跑在哪个池上）。三类断言对应三层工具：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 测试分层["测试分层"]
        T1["StepVerifier<br/>断言 Mono/Flux 信号序列<br/>（含虚拟时间）"]
        T2["PublisherProbe / TestPublisher<br/>断言'是否被订阅/发了什么'<br/>（替身与探针）"]
        T3["WebTestClient<br/>断言端到端 HTTP/SSE 行为<br/>（需添加依赖）"]
    end
    T1 --> T2 --> T3
```

## 2. StepVerifier：信号序列断言

需添加依赖（本地仓库暂无 reactor-test jar，版本由 reactor-bom 2025.0.6 管理）：

```xml
<dependency>
    <groupId>io.projectreactor</groupId>
    <artifactId>reactor-test</artifactId>
    <scope>test</scope>
</dependency>
```

核心模式（承接 [教程 03-WebFlux与响应式编程/03-Sinks详解 §10.3] 的入门版，这里是体系）：

```java
// 模式1：时序断言（then 触发外部动作，验证"事件驱动"而非"预置数据"）
StepVerifier.create(sink.asFlux())
        .then(() -> sink.tryEmitNext("a"))
        .expectNext("a")
        .then(() -> sink.tryEmitNext("b"))
        .expectNext("b")
        .then(() -> sink.tryEmitComplete())
        .verifyComplete();

// 模式2：错误断言（error 信号也是序列一员）
StepVerifier.create(Flux.error(new IllegalStateException("boom")))
        .expectError(IllegalStateException.class)   // 只断类型
        .verify();
StepVerifier.create(Flux.error(new IllegalStateException("boom")))
        .expectErrorMessage("boom")                  // 断消息
        .verify();

// 模式3：expectNextCount/expectNextSequence 混搭（token 流场景）
StepVerifier.create(tokenFlux.take(3))
        .expectNextCount(3)
        .verifyComplete();

// 模式4：条件断言（只验前缀，容忍后续开放集合）
StepVerifier.create(tokenFlux)
        .expectNextMatches(t -> t.startsWith("你好"))
        .thenCancel()                                 // 验完就取消，不等流结束
        .verify();
```

**虚拟时间**（`WithVirtualTime`）——测 `delay/interval/timestamp` 类管道不必真等：

```java
StepVerifier.withVirtualTime(() -> Flux.interval(Duration.ofHours(1)).take(2))
        .expectSubscription()
        .thenAwait(Duration.ofHours(2))   // 时间快进 2 小时，测试毫秒级完成
        .expectNextCount(2)
        .verifyComplete();
```

**适用场景**：任何含 `delay/retry/timeout` 的管道单测。
**不适用场景**：真 I/O（网络/DB）参与的集成测试——虚拟时间只对 Reactor 内建时间算子生效，真实 I/O 不会被快进。

## 3. TestPublisher 与 PublisherProbe：替身与探针

```java
// TestPublisher：完全受控的"假上游"，可故意违规（比 mock 灵活）
reactor.test.publisher.TestPublisher<String> tp =
        reactor.test.publisher.TestPublisher.create();
Flux<String> flux = tp.flux();
tp.next("a", "b");      // 命令式发射——测背压/异常分支的利器
tp.assertMinRequested(n);

// PublisherProbe：验证"下游是否真的订阅了我"（测惰性/防提前订阅）
reactor.test.publisher.PublisherProbe<String> probe = PublisherProbe.of(Mono.just("x"));
Mono<String> gated = Mono.defer(() -> probe.mono())   // 只有订阅 probe.mono 才执行
        .filter(s -> true);
gated.subscribe();
probe.assertWasSubscribed();    // 断言确实发生过订阅
```

典型用法：把 LLM 调用替换成 `PublisherProbe`，断言"错误路径下 LLM **没有**被订阅"（防止降级逻辑反而多调一次模型——既省钱又是正确性）。

## 4. WebTestClient：端到端响应式测试

需添加依赖（本项目 pom.xml 未声明 starter；本地 Maven 仓库已有 `spring-boot-starter-test-4.1.0.jar` 与 `spring-test-7.0.8.jar`，下文 WebTestClient 用法已对本地 jar javap 实证）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-test</artifactId>
    <scope>test</scope>
</dependency>
```

两种绑定方式——**优先 `bindToController`**（不起真实端口，快；`bindToServer` 用于集成）。规格已用本地 spring-test 7.0.8 jar javap 实证（starter 本身仍需在 pom.xml 添加）：

```java
// Spring Boot 4.1.0（WebTestClient 属 spring-test 体系，需上述依赖）
@SpringBootTest
class ChatSseTest {

    org.springframework.test.web.reactive.server.WebTestClient client =
            org.springframework.test.web.reactive.server.WebTestClient
                    .bindToController(new ChatSseController(chatClientBuilder))
                    .build();

    @Test
    void sseStreamsTokens() {
        client.get().uri("/chat/stream?q=hi")
                .accept(org.springframework.http.MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)      // FluxExchangeResult：可断言流式前缀
                .getResponseBody()
                .as(StepVerifier::create)
                .expectNextCount(1)
                .thenCancel()
                .verify();
    }
}
```

**规格参考**（spring-test 7.0.8 javap 实证）——这张表回答：示例里每个链式调用属于哪个接口、传什么、返回什么：

| 方法 | 所属 | 参数 | 返回值 |
|---|---|---|---|
| `bindToController(Object...)` / `bindToServer()` / `bindToRouterFunction(...)` / `bindToApplicationContext(...)` | `WebTestClient` 静态工厂 | 被测对象/连接器 | `Builder`（bindToServer）或对应 Spec |
| `Builder.build()` | 构建 | — | `WebTestClient` |
| `get()` / `post()` / ... | 请求入口 | — | `RequestHeadersUriSpec<?>` |
| `uri(String, Object...)` | `UriSpec` | 路径模板 + URI 变量（另有 `URI`/`Map`/`Function<UriBuilder,URI>` 重载） | 请求规格（可继续链） |
| `accept(MediaType...)` | `RequestHeadersSpec` | 可变参 MediaType | 请求规格（另有 `header`/`cookie` 等） |
| `exchange()` | `RequestHeadersSpec` | — | `ResponseSpec` |
| `expectStatus()` | `ResponseSpec` | — | `StatusAssertions`（`.isOk()` 等，经 `AbstractStatusAssertions` 实证） |
| `returnResult(Class<T>)` | `ResponseSpec` | 响应体元素类型 | `FluxExchangeResult<T>`：`.getResponseBody()` 返回 `Flux<T>`，可接 StepVerifier 断言流式前缀 |

**SSE 测试要点**：流可能永不 complete（长连接语义），必须 `thenCancel()` 主动收尾，否则测试挂到超时。这本身就是一次"取消传播"的实战（[15-WebFlux进阶实战 §4.3]）。

## 5. 调优第 1 层：reactor-netty 连接池

LLM 网关对上游（DeepSeek 等）的出站连接由 reactor-netty `ConnectionProvider` 管理（实证：`reactor.netty.resources.ConnectionProvider`，1.3.6）：

```java
// Spring Boot 4.1.0 + reactor-netty 1.3.6
@Bean
WebClient llmWebClient() {
    var provider = reactor.netty.resources.ConnectionProvider.builder("llm-pool")
            .maxConnections(200)                    // 对上游的连接上限（≈ 并发上限）
            .pendingAcquireMaxCount(1000)           // 等连接的排队上限：防无限堆积
            .pendingAcquireTimeout(Duration.ofSeconds(5))  // 排队超时：快速失败
            .build();
    var httpClient = reactor.netty.http.client.HttpClient.create(provider)
            .responseTimeout(Duration.ofSeconds(120));      // 实证方法：单响应超时
    return WebClient.builder()
            .clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(httpClient))  // 包路径经 spring-web 7.0.8 javap 实证：在 http.client.reactive 下
            .baseUrl("https://api.deepseek.com")
            .build();
}
```

**规格参考**（reactor-netty 1.3.6 javap 实证）——这张表回答：`ConnectionProvider` 有哪些工厂、Builder 上每个池参数管什么：

| 方法 | 参数 | 作用 |
|---|---|---|
| `ConnectionProvider.builder(String name)` | `name`：池名（亦作指标前缀） | 构造器入口；快捷工厂另有 `create(name)` / `create(name, maxConnections)` / `create(name, maxConnections, metricsEnabled)` |
| `.maxConnections(int)` | 单池连接上限 | ≈ 对该上游的并发上限；`create(name, n)` 路线下排队上限默认 **2×maxConnections**（javadoc 实证） |
| `.pendingAcquireMaxCount(int)` | 获取连接的排队上限 | 超限立即失败，防无限堆积 |
| `.pendingAcquireTimeout(Duration)` | 排队等待时限 | 排队超时立即失败（快速失败可降级）；默认 **45s**（源码常量 `DEFAULT_POOL_ACQUIRE_TIMEOUT` 实证） |
| `.maxIdleTime(Duration)` / `.maxLifeTime(Duration)` | 空闲回收阈 / 连接最长寿命 | 连接健康度治理（对端防火墙掐空闲连接时配 maxIdleTime） |
| `.metrics(boolean)` | 是否上报 Micrometer | 打开后池指标可查 |
| `.evictInBackground(Duration)` | 后台清理周期 | 周期驱逐失效连接 |
| `.build()` | — | 产出 `ConnectionProvider`（方法在 Builder 继承的 `ConnectionPoolSpec` 上） |

配套 `HttpClient`（reactor-netty-http 1.3.6 实证）：`HttpClient.create(ConnectionProvider)` 绑池；`.responseTimeout(Duration)` 单响应超时（从收到请求头起算的响应级上限，与连接池排队超时是两回事）。

**为什么 maxConnections 是第一调优项**：默认连接池对单一 host 的上限较低，Agent 高并发下会出现"管道排队等连接"——表现为 P99 飙高但上游毫无压力。把 `pendingAcquireTimeout` 压到 5s 让过载**显式失败**（可降级），好过隐性排队拖垮全部请求。

## 6. 调优第 2 层：Netty 服务端与线程

```yaml
# application-demo01.yaml（示意；参数值按压测校准，非默认推荐）
server:
  netty:
    # 连接保活：SSE 长连接多时重点关注
    connection-timeout: 30s
```

**配置键规格**（Boot 4.1.0 实证：`server.netty` 前缀绑定类为 spring-boot-reactor-netty 模块的 `org.springframework.boot.reactor.netty.autoconfigure.NettyServerProperties`，`@ConfigurationProperties("server.netty")`，since Boot 4.0）——这张表回答：这个前缀下还有哪些键、什么类型、默认值：

| 配置键 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `server.netty.connection-timeout` | `Duration` | 未设置（不启用） | Netty channel 连接超时 |
| `server.netty.idle-timeout` | `Duration` | 未设置（无限） | channel 空闲超时——**SSE 长连接防掐线的主旋钮** |
| `server.netty.max-keep-alive-requests` | `Integer` | 未设置（每连接不限请求数） | 单连接最大请求数 |
| `server.netty.max-initial-line-length` | `DataSize` | 4KB | 请求行最大解码长度 |
| `server.netty.initial-buffer-size` | `DataSize` | 128B | 请求解码初始缓冲 |
| `server.netty.h2c-max-content-length` | `DataSize` | 0B | H2C 升级请求最大内容长度 |
| `server.netty.validate-headers` | `boolean` | `true` | 解码时是否校验请求头 |

**`idle-timeout` 取值判据**：必须**大于链路上最激进的中间件空闲超时**——LB/Nginx 常见默认 60s，本值典型取 90-300s。若小于它，连接会先被中间件掐断（服务端自己还没超时），表现为 SSE 无故断线——这是"流着流着就断"的头号根因，排障时先核对全链路各跳的超时配置再查代码。

服务端 EventLoop 数默认 = CPU 核数，**通常不要动**；容器 CPU limit 是 2 核就只有 2 个 EventLoop——K8s 部署时 limit 给太低是"WebFlux 莫名卡顿"的头号原因。改池优先级：先看出站连接池（§5）与业务隔离池（[16-线程模型与调度器 §7]），最后才考虑 EventLoop。

## 7. 调优第 3 层：背压与缓冲监控

`Schedulers.enableMetrics()`（实证于 reactor-core 3.8.6）把调度器队列深度接入 Micrometer；再配合 [12-背压与流量控制 §5] 的 requested/produced/dropped 指标，形成调优闭环：

```java
Schedulers.enableMetrics();   // 启动时调用一次：boundedElastic 队列长度等可观测
```

调优决策树：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    S["症状: P99 高"] --> Q1{"上游 LLM 延迟?"}
    Q1 -->|"是"| A1["调出站连接池 §5<br/>+ 模型路由降级"]
    Q1 -->|"否"| Q2{"EventLoop 忙?"}
    Q2 -->|"是"| A2["查阻塞: BlockHound<br/>+ 隔离池 §06"]
    Q2 -->|"否"| Q3{"下游消费慢?"}
    Q3 -->|"是"| A3["背压策略 §02/§05<br/>buffer 有界化"]
    Q3 -->|"否"| A4["GC/内存: 检查 sink 泄漏<br/>03-Sinks §10.4"]
```

## 8. 调优第 4 层：压测方法与指标口径

压测 Agent SSE 服务的特殊之处：**连接是长活的，RPS 口径失真**，应改用"并发连接数 × 每连接完成时长"：

```bash
# SSE 压测用并发连接模拟而非纯 RPS（vegeta/wrk 需改造，推荐自写 Reactor 压测客户端）
# 关键指标口径：
#  - 首 token 延迟（TTFT）：连接建立→第一个 data 帧
#  - 流内 token 间隔：后续帧间延迟（反映背压/线程争抢）
#  - 并发连接数下的 EventLoop 利用率（netty eventloop 指标）
```

**指标分层**：

| 层 | 指标 | 来源 |
|---|---|---|
| 接入 | 并发连接数、连接错误率 | reactor-netty metrics |
| 管道 | 调度器队列深度、背压 dropped | `Schedulers.enableMetrics()` + §7 |
| 上游 | 连接池 pending 数、上游 P99 | ConnectionProvider 指标 |
| 业务 | TTFT、token 间隔 | 自定义 Micrometer 计时（`Observation` 体系，见 [教程 13-Observation可观测/00-最小闭环：Agent各阶段输出打印到控制台]） |

## 9. 陷阱清单

| 陷阱 | 现象 | 修复 |
|---|---|---|
| 测 SSE 忘了 `thenCancel()` | 测试"永远不结束"挂到超时 | 长流测试必 cancel 收尾 |
| 虚拟时间用于真 I/O 测试 | 时间没被快进，测试仍慢 | 虚拟时间只管 Reactor 时间算子 |
| mock 了 LLM 却没断言"未调用" | 降级路径偷偷多调一次模型 | `PublisherProbe.assertWasNotSubscribed()` |
| 压测只看 RPS | SSE 长连接下 RPS 极低但服务很健康 | 用 TTFT/并发连接数口径 |
| K8s CPU limit=2 还嫌慢 | 仅 2 个 EventLoop，吞吐天花板 | 提高 limit 或拆分接入层 |
| 调优先动 EventLoop 数 | 通常无效甚至更差 | 顺序：连接池→隔离池→背压→最后才是 EventLoop |

## 10. 总结

- 测试三层：StepVerifier 断信号序列（虚拟时间测时间逻辑）、TestPublisher/PublisherProbe 做受控替身与订阅探针、WebTestClient 端到端（SSE 测试必须主动 cancel）
- 调优四层顺序固定：出站连接池（maxConnections/pendingAcquireTimeout）→ Netty 与线程（先查 CPU limit）→ 背压缓冲有界化 → EventLoop 最后动
- SSE 压测口径换轨：RPS → 并发连接数 + TTFT + 流内 token 间隔
- 观测闭环：`Schedulers.enableMetrics()` + 背压指标 + ConnectionProvider 指标 + Observation 业务层计时

### 合上书自测（先答再翻，规格细节优先从 §4/§5/§6 的规格表里找）

1. SSE 流式测试为什么必须 `thenCancel()` 收尾？它锻炼的是哪一篇讲的什么机制？
2. `pendingAcquireMaxCount` 与 `pendingAcquireTimeout` 分别防什么？`create(name, n)` 路线下的默认值各是多少？
3. `server.netty.idle-timeout` 与 `server.netty.connection-timeout` 各管什么、默认值是什么？绑定到 Boot 4.1 的哪个类？
4. K8s 里 WebFlux 服务"莫名卡顿"的头号原因是什么？调优的正确顺序是？
5. SSE 压测为什么 RPS 口径失真？三个替代口径是什么、各反映什么瓶颈？

本篇四层调优讲完，单进程的"会用、会控、会选、会查、会调"全部齐备——但 Sinks 和这些手段都有一个隐含前提：**同一个 JVM**。多实例部署的边界与 Redis Streams 跨服务方案，见最后一篇 [教程 03-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]。
