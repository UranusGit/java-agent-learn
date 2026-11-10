# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 12-WebClient全谱：retrieve家族与exchangeToFlux

> **定位**：学会了响应式语言（00-08 篇），上班第一份工作就是**用它调 HTTP**——WebClient 就是 Spring 全家桶的响应式 HttpClient。这一篇全部来自实战缺口：教程侧已有 `retrieve()` 的**基础规格**（[教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §4]）与 `toEntityFlux` 的实战用法（[教程 05-SpringAI核心机制/08-SSE流式通信 §11]），但 **`retrieve()` 家族的完整重载谱系、`exchangeToFlux()`/`toEntityFlux()` 的完整规格与网关级实战此前没有专篇**——本篇立项。核心分界一句话：`retrieve()` 家族是"**框架替我做主**"（自动抛错、自动选解码器），`exchangeTo*` 是"**响应完全我做主**"（原始 `ClientResponse` 手动分流）。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**（底座）；建议先读 [教程 04-Reactor响应式实操/02-变换与flatMap三兄弟] §7（三病例——本篇的正解姿势是它的续集）。
>
> **API 口径**：spring-webflux **7.0.8** + spring-core 7.0.8（本地仓库 jar javap 实证，`retrieve`/`exchangeToFlux`/`toEntityFlux`/`onStatus`/`bodyValue` 全部实证存在）+ reactor-core 3.8.6 + Java 21。**零外部依赖**——本地伪上游用 JDK 内置 `com.sun.net.httpserver.HttpServer`，不起 Redis 不调真供应商。
> **demo 形态**：`src/test/java/test/test25/test/Test12.java`，方法 `test01`-`test08`。**实码锚点**：本篇实验七与你盘上的 `src/main/java/demo/demo05/gateway/service/CredentialService.java#chat()` 逐行同构。


## 1. 从零说起：一条 WebClient 请求的五段式

每条 WebClient 请求都是同一副骨架的五段拼接，认出每段干什么，全家桶的方法就不用死记——它们只是挂在这五段上的槽位：

```java
String body = WebClient.create()            // ① 造客户端（可 builder 定制 baseUrl/编解码/超时）
        .get()                              // ② 选 HTTP 方法（get/post/put/delete/method）
        .uri("http://localhost:8089/json")  // ③ 给目标 URI（可带 builder 级 baseUrl）
        .retrieve()                         // ④ 发出去并要一个"响应说明书"（ResponseSpec）
        .bodyToMono(String.class)           // ⑤ 声明 body 怎么消费（Mono 整份 / Flux 逐块 / Entity 全带）
        .block();                           // 学习态订阅；生产态把 ⑤ 的返回值直接交给框架
```

五段上各挂哪些方法，javap 实证自 spring-webflux 7.0.8（只列本篇用到的主面，完整表见 §6）：

| 段 | 方法（实证签名节选） | 干什么 |
|----|---------------------|--------|
| ② 方法 | `get()` / `post()` / `put()` / `delete()` / `method(HttpMethod)` | 返回对应的 UriSpec |
| ③+④ 请求头 | `header(String, String...)` / `headers(Consumer<HttpHeaders>)` / `cookie(String, String)` / `accept(MediaType...)` | 逐个或整批装请求头 |
| ④ 请求体（post 才有） | `bodyValue(Object)` / `body(Publisher, Class)` / `contentType(MediaType)` / `contentLength(long)` | `bodyValue` 给**已就绪的值**；`body` 给**流式 Publisher** |
| ⑤ 响应消费 | `retrieve()` → `ResponseSpec`；`exchangeToMono/Flux(Function<ClientResponse, ...>)` | 两大门派，§2 详拆 |

**两大门派的分界**（本篇的纲）：

| | `retrieve()` 家族 | `exchangeToMono/Flux` 家族 |
|---|---|---|
| 哲学 | **框架替我做主**：4xx/5xx 自动抛 `WebClientResponseException` | **响应完全我做主**：拿到原始 `ClientResponse`，状态码/头自己看、body 自己决定怎么消费 |
| 拿 body | `bodyToMono` / `bodyToFlux` / `toEntity` / `toEntityFlux` / `toBodilessEntity` | `response.bodyToMono/Flux(...)` 或 `response.releaseBody()` |
| 适合 | 信任上游、语义规整的常规调用 | 要按状态码/响应头**分流**的网关、代理、条件消费 |

两条门族的分流路径画出来（retrieve 的"自动抛错"与 exchange 的"手动分流"一眼对照）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    REQ["请求发出"] --> RET["retrieve()"]
    RET --> ST{"状态码?"}
    ST -->|"4xx/5xx 且未 onStatus"| AUTO["框架自动抛 WebClientResponseException<br/>自带状态码 + 响应体"]
    ST -->|"2xx 或 onStatus 已接管"| BODY["bodyToMono/Flux · toEntity · toEntityFlux<br/>按声明消费 body"]
    REQ --> EXC["exchangeToFlux(lambda)"]
    EXC --> RAW["lambda 拿原始 ClientResponse"]
    RAW --> JUDGE{"statusCode() 自己判"}
    JUDGE -->|"2xx"| PASS["bodyToFlux 透传"]
    JUDGE -->|"非 2xx"| DEGRADE["读错误体 → 降级/翻译<br/>不消费则 releaseBody()"]
```

## 2. 本地伪上游：JDK 内置 HttpServer（零依赖的"供应商"）

调 HTTP 得有对端。本篇不引 MockWebServer 之类的依赖——JDK 自带的 `com.sun.net.httpserver.HttpServer` 就够当"伪上游"：四个端点覆盖四种响应形态（正常 JSON / 慢速流 / 502 / 慢响应），整个类 @BeforeAll 起、@AfterAll 停：

```java
// src/test/java/test/test25/test/Test12.java —— 伪上游与公共设施（接各实验段）
package test.test25.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@SpringBootTest
@ActiveProfiles("test25")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test12 {

    static com.sun.net.httpserver.HttpServer upstream;   // JDK 内置——零依赖伪上游
    static int port;

    @BeforeAll
    static void startUpstream() throws Exception {
        upstream = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(0), 0);
        port = upstream.getAddress().getPort();           // 随机可用端口，避免撞车

        // /json：普通 JSON 响应（retrieve/bodyToMono 的标准对端）
        upstream.createContext("/json", ex -> {
            byte[] body = "{\"model\":\"deepseek-chat\",\"usage\":{\"total\":7}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);     // 定长响应
            ex.getResponseBody().write(body);
            ex.close();
        });
        // /chunked：三段慢速流（SSE 透传的微缩模型；Content-Length 写 0 = chunked）
        upstream.createContext("/chunked", ex -> {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            for (String frame : new String[]{"data: 你好\n\n", "data: ，世界\n\n", "data: [DONE]\n\n"}) {
                ex.getResponseBody().write(frame.getBytes(StandardCharsets.UTF_8));
                ex.getResponseBody().flush();             // 每段冲一次——下游立刻收到
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }   // HttpHandler 只声明 throws IOException——sleep 的受检异常必须就地接住
            }
            ex.close();
        });
        // /error/502：上游挂了（onStatus/默认异常的对端）
        upstream.createContext("/error/502", ex -> {
            byte[] body = "{\"error\":\"upstream exploded\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(502, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        // /slow：2 秒后才回（timeout 实验的对端）
        upstream.createContext("/slow", ex -> {
            try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
            byte[] body = "终于回了".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        upstream.start();
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    private String uri(String path) {
        return "http://localhost:" + port + path;
    }
```

## 3. retrieve 门族四连（test01 - test05）

```java
// src/test/java/test/test25/test/Test12.java —— test01-test05（接上段类体内）

    /**
     * test01 五段式最小 GET：retrieve().bodyToMono —— 整份收
     */
    @Test
    void test01() {
        String body = WebClient.create()
                .get()
                .uri(uri("/json"))
                .retrieve()
                .bodyToMono(String.class)     // 整份攒齐给一个 String
                .block();
        System.out.println("bodyToMono = " + body);
    }

    /**
     * test02 bodyToFlux 逐块收：流是一段段到的（对照 00 篇"值是将来的事件"）
     * 看点：用 DataBuffer 直读字节——每个 chunk 到达即打印（带时间戳证明是流式到达）
     * 注：bodyToFlux(String) 对文本还有"按换行切分"的解码语义，SSE 帧原文直读留给 13 篇
     */
    @Test
    void test02() {
        long t = System.currentTimeMillis();
        WebClient.create()
                .get()
                .uri(uri("/chunked"))
                .retrieve()
                .bodyToFlux(DataBuffer.class)             // 网络来的每个 chunk 原样给一个元素
                .doOnNext(buf -> System.out.println(
                        "@" + (System.currentTimeMillis() - t) + "ms -> "
                                + buf.toString(StandardCharsets.UTF_8).strip()))
                .blockLast();
        System.out.println("（时间戳分布在 ~100/200/300ms——逐块到达，非攒齐）");
    }

    /**
     * test03 retrieve 的默认脾气：4xx/5xx 自动抛 WebClientResponseException
     * 看点：异常自带状态码与响应体——框架"替你做主"的便利面
     */
    @Test
    void test03() {
        try {
            WebClient.create().get().uri(uri("/error/502"))
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
        } catch (WebClientResponseException e) {
            System.out.println("自动抛错状态 = " + e.getStatusCode());
            System.out.println("响应体也在   = " + e.getResponseBodyAsString());
        }
    }

    /**
     * test04 onStatus 精确接管：把 502 翻译成业务异常（cause/消息由你定义）
     * 看点：onStatus 的 lambda 拿到 ClientResponse——能读错误体来构造异常
     */
    @Test
    void test04() {
        try {
            WebClient.create().get().uri(uri("/error/502"))
                    .retrieve()
                    .onStatus(HttpStatusCode::isError,            // 匹配器：哪些状态码接
                            r -> r.bodyToMono(String.class)       // 处理器：读错误体造业务异常
                                    .map(b -> new IllegalStateException("上游不可用: " + b)))
                    .bodyToMono(String.class)
                    .block();
        } catch (IllegalStateException e) {
            System.out.println("业务异常 = " + e.getMessage());
        }
    }

    /**
     * test05 toEntity 三兄弟：状态码+响应头+body 一起拿——toEntityFlux 就是你在 demo05 亲手用的那个
     * 看点：toEntityFlux(DataBuffer) 产出 Mono<ResponseEntity<Flux<DataBuffer>>>——上游状态原样保留
     */
    @Test
    void test05() {
        // toEntity：整份 body + ResponseEntity（状态/头都在）
        var entity = WebClient.create().get().uri(uri("/json"))
                .retrieve().toEntity(String.class).block();
        System.out.println("toEntity   = " + entity.getStatusCode() + " / " + entity.getHeaders().getContentType() + " / " + entity.getBody());

        // toEntityFlux：流式 body + ResponseEntity——网关透传的正解签名（上游状态不丢）
        var streamEntity = WebClient.create().get().uri(uri("/chunked"))
                .retrieve().toEntityFlux(DataBuffer.class).block();
        long total = java.util.Objects.requireNonNull(streamEntity).getBody() == null ? 0
                : java.util.Objects.requireNonNull(streamEntity.getBody()).count().block();
        System.out.println("toEntityFlux = " + streamEntity.getStatusCode() + "，body 流元素数 = " + total);
    }
```

**✅ 立即验证**：跑 `test01`、`test02`。预期控制台输出（test01 逐字；test02 帧内容逐字、时间戳/帧边界以你实测为准——判据是内容齐全且时间分布开）：

```
bodyToMono = {"model":"deepseek-chat","usage":{"total":7}}
@105ms -> data: 你好
@211ms -> data: ，世界
@316ms -> data: [DONE]
（时间戳分布在 ~100/200/300ms——逐块到达，非攒齐）
```

失败排查：测试挂住 → 伪上游没起（`@BeforeAll` 忘了或 `upstream.start()` 漏了）；`Connection refused` → `uri()` 拼错端口（必须用 `port` 字段，别写死 8089）；三个帧合并成一行打印 → JDK 服务器/网络栈把三段合并发送了（localhost 偶发）——判据退到"blockLast 能结束且内容齐全"。

**✅ 立即验证**：跑 `test03`、`test04`。预期控制台输出（逐字）：

```
自动抛错状态 = 502 BAD_GATEWAY
响应体也在   = {"error":"upstream exploded"}
业务异常 = 上游不可用: {"error":"upstream exploded"}
```

失败排查：`test03` 没抛而是拿到 502 的 body 字符串 → 你写成了 `exchangeToMono`（那边不自动抛错——两门派的分界）；`test04` 抛的还是 `WebClientResponseException` → `onStatus` 写在了 `retrieve()` **之前**（它挂在 ResponseSpec 上，必须在 retrieve 之后）；`bodyToMono` 读错误体超时 → onStatus 的 lambda 忘了返回 `Mono<Throwable>` 而是直接返回了异常对象。

**✅ 立即验证**：跑 `test05`。预期控制台输出（帧数与状态码是判据）：

```
toEntity   = 200 OK / application/json / {"model":"deepseek-chat","usage":{"total":7}}
toEntityFlux = 200 OK，body 流元素数 = 3（以你实测为准——网络切分决定帧数）
```

失败排查：`toEntityFlux` 的 body 为 null → 上游没回 body（/chunked 端点未命中）；`count()` 挂住 → Flux 没被完成信号终止（伪上游 `ex.close()` 忘了）。body 流的元素数由网络切分决定（你的实测可能不是 3），判据是状态码 200、block 能完成。注意一个对比：**`toEntityFlux` 里的 `Flux<DataBuffer>` 只能消费一次**——它就是网络流本身，上面先 `count()` 消费过一遍后，换个测试方法重新订阅会拿到新的一次请求（冷流语义，01 篇实验三）。

## 4. exchangeToFlux：响应完全我做主（test06）与转发全链（test07 / test08）

`exchangeToFlux` 的 lambda 直接拿 `ClientResponse`（javap 实证主面：`statusCode()` / `headers()` / `bodyToFlux(Class)` / `bodyToMono(Class)` / `releaseBody()`）——**状态码分流完全自控**，这正是网关按上游状态决定"透传还是降级"的形态：

```java
// src/test/java/test/test25/test/Test12.java —— test06-test08（接上段类体内）

    /**
     * test06 exchangeToFlux：按状态码手动分流——网关"透传或降级"的原型
     * 看点：lambda 里 statusCode() 自己判，错误/正常两条路各自消费 body
     */
    @Test
    void test06() {
        String outcome = WebClient.create().get().uri(uri("/error/502"))
                .exchangeToFlux(response -> {
                    if (response.statusCode().is2xxSuccessful()) {
                        return response.bodyToFlux(String.class)          // 正常：逐块透传
                                .map(b -> "透传: " + b);
                    }
                    // 纪律：不消费 body 的分支必须 releaseBody()，否则连接无法复用（泄漏警告）
                    return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .flatMap(b -> Mono.just("降级: 上游 " + response.statusCode() + " " + b))
                            .flux();
                })
                .collectList()
                .block()
                .toString();
        System.out.println(outcome);
    }

    /**
     * test07 POST 转发全链：与你盘上 CredentialService.chat() 逐行同构
     * 看点：bodyValue 给已就绪的请求体 + contentType + toEntityFlux 保上游状态
     */
    @Test
    void test07() {
        String requestBody = "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}],\"stream\":true}";

        var responseEntity = WebClient.create()
                .post()
                .uri(uri("/chunked"))
                .contentType(MediaType.APPLICATION_JSON)       // 请求是什么类型
                .bodyValue(requestBody)                        // 已就绪的请求体（String 直接发）
                .retrieve()
                .toEntityFlux(DataBuffer.class);               // 上游状态+头+流式 body 一起拿

        var entity = responseEntity.block();
        System.out.println("上游状态 = " + entity.getStatusCode()
                + "，Content-Type = " + entity.getHeaders().getContentType());
    }

    /**
     * test08 超时：timeout 挂在链尾——上游 2 秒才回，500ms 预算必触发
     * 看点：timeout 限"首个信号间隔"（07 篇），与 WebClient 无关地组合
     */
    @Test
    void test08() {
        try {
            WebClient.create().get().uri(uri("/slow"))
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(Duration.ofMillis(500))           // 预算 500ms，上游 2s——必炸
                    .block();
        } catch (Exception e) {
            System.out.println("限时触发 = " + e.getClass().getSimpleName()
                    + "（TimeoutException 的包装，07 篇同款）");
        }
    }
}
```

**✅ 立即验证**：跑 `test06`、`test07`、`test08`。预期控制台输出（test08 逐字；test06/test07 的错误体与 Content-Type 细节以你 mock 端点实测为准，判据是前缀与状态）：

```text
test06 → [降级: 上游 502 BAD_GATEWAY <错误体内容>]
test07 → 上游状态 = 200 OK，Content-Type = text/event-stream;charset=UTF-8
test08 → 限时触发 = IllegalStateException（TimeoutException 的包装，07 篇同款）
```

判据读法：`test06` 前缀是「降级: 上游 502」= 分流命中降级支路（若输出「透传:」开头 → `is2xxSuccessful()` 的分支条件写反）；`test07` 的状态与 Content-Type 原样保留 = `toEntityFlux` 的卖点兑现（对照 §5 盘上代码被 `ResponseEntity.ok()` 焊死 200 的旧形态）；`test08` 约 500ms 即抛 = `timeout` 限的是"等响应"而非"发请求"。

失败排查：`test06` 拿到 `Connection leaked` 级警告日志 → 某个分支既没消费 body 也没 `releaseBody()`（exchange 家族的纪律：**lambda 出口处 body 必须有去向**）；`test07` 上游状态显示 200 但期望 502 → URI 拼错打到了 /chunked；`test08` 等满 2 秒才抛 → `timeout` 写在了 `retrieve()` **之前**（那是"限时发请求"不是"限时等响应"——挂链尾才是等响应的预算）。

### 4.1 新手坑三则：两门派的隐形条款

test01-08 都在"好天气"里飞。三则坑补齐坏天气的飞行条款——每条都有 jar 实证或官方口径背书，坑条的味道与 [教程 03-WebFlux与响应式编程/01-Reactor核心 §9] 的实伤修正系列同宗：全是"照旧文档/直觉抄会踩"的条款。

**坑一：`retrieve()` 对 4xx/5xx 默认必炸——而且错误状态码永远过不了 retrieve 的实体路。**
不写 `onStatus` 时，`retrieve()` 家族对 4xx/5xx 的默认行为是抛 `WebClientResponseException`（test03 的 502 实验见过表象）。深挖一层，默认处理器在 spring-webflux 7.0.8 sources 里只有一条：

```java
// DefaultWebClient.java（spring-webflux-7.0.8-sources.jar，L546-547）
private static final StatusHandler DEFAULT_STATUS_HANDLER =
        new StatusHandler(code -> code.value() >= 400, ClientResponse::createException);
```

三条易漏条款：

1. **具名子类精准分支**：`WebClientResponseException` 给常见状态码各备了一个具名子类（javap 实证在册 17 个：`BadRequest` / `Unauthorized` / `Forbidden` / `NotFound` / `TooManyRequests` / `InternalServerError` / `BadGateway` / `ServiceUnavailable` / `GatewayTimeout` 等）——`catch (WebClientResponseException.TooManyRequests e)` 可精准接 429，不必解析状态码数字。异常本体规格（javap 实证）：`getStatusCode()` / `getResponseBodyAs(Class)`（错误体直接解码成你的 DTO）/ `getHeaders()` / `getRequest()`。
2. **匹配顺序：先注册先匹配，默认的永远殿后**：sources 里 `Default handlers always last`（L577）——你的 `onStatus` 排在默认处理器之前，匹配到就不再走默认抛错；想要"某几个状态自己管、其余照旧抛"，就只接管那几个（onStatus 挂点与语义详见 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §4]）。
3. **`toEntityFlux` 也不放过错误状态**：`applyStatusHandlers` 同样跑在 `toEntityFlux` 路径上（sources L695 实证）——**"上游状态原样保留"只对 2xx 成立**；上游 429/502 时 `retrieve().toEntityFlux(...)` 得到的是错误信号而不是 `ResponseEntity`。所以"把上游错误状态透传出去"这件事 retrieve 家族**做不到**——这正是坑三的选型分界。全局改默认行为用 `WebClient.Builder.defaultStatusHandler(Predicate, Function)`（javap 实证），它也在默认处理器之前入列。

类比：`retrieve()` 是**托运柜台**——行李（2xx 响应）正常直达；行李一出事（4xx/5xx），柜台不把问题行李交给你，而是换给你一张**索赔单**（异常，自带行李描述）。想亲眼验那件问题行李？只能走自提通道（`exchangeTo*`）。

**坑二：流式 body 的消费与取消——连接的两种账。**
`bodyToFlux`/`toEntityFlux` 拿到的流"没人好好喝完"，连接就要出两种账（机制各有实证）：

- **挂着不消费**：下游不订阅或消费极慢，反压把 TCP 窗口压满——连接被这条"喝了一半"的响应占着，池里可复用连接变少（§8 生产态提示的"及时消费"就是这条账）。
- **中途取消**：`take(n)` / `timeout` / 客户端断连会让下游 cancel。spring-webflux 7.0.8 sources 实证：`exchangeToFlux` 在**完成**路（`concatWith` 补挂 release，L433）与**出错**路（`onErrorResume`，L434）都有释放兜底，**唯独 cancel 路没有钩子**；紧接着 reactor-netty 层（1.3.6 sources 实证）`HttpClientOperations.onInboundCancel()` 直接 `channel().close()`——**没喝完的响应，连接不复用、当场关闭**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    C{"下游怎么离场?"} -->|"正常完成"| OK["exchangeToFlux 补挂 release<br/>（sources L433 concatWith）——连接回池"]
    C -->|"出错"| ERR["onErrorResume 补挂 release——连接回池"]
    C -->|"中途 cancel"| CLOSE["无 release 钩子<br/>netty onInboundCancel → channel().close()"]
    CLOSE --> POOL["连接不复用——高 QPS 下连接池 churn（新建连接）的账"]
```

治理口径：cancel 关连接是**止损**（不关才是真泄漏），但代价是放弃 keep-alive 复用；减少中途取消靠"预算前置"（timeout 挂链尾、背压策略让消费端跟得上，[教程 03-WebFlux与响应式编程/05-WebFlux进阶实战 §4]）。**对照一个反例防记混**：Spring AI 的 OpenAI 桥那边，cancel 后上游连接**不**释放、LLM 继续生成继续计费（[教程 05-SpringAI核心机制/09-流式执行链源码解析 §3.2] 实证修正）——同样是"下游取消"，WebClient 世界连接立刻关，OpenAI SDK 桥世界上游照跑，两个取消边界方向相反。

**坑三：exchangeToFlux 与 retrieve 的选型分界——三个问题裁决。**

| 裁决问题 | 答案是 → 用谁 | 理由 |
|---------|-------------|------|
| 需要把上游 4xx/5xx **当数据**透传吗（网关转发 429/502）？ | 是 → `exchangeToFlux` | retrieve 家族错误状态必变异常（坑一条款 3）；exchange 家族 `statusCode()` 自己判、错误体自己读 |
| 需要按**响应头**分流吗（按 Content-Type/版本头走不同解码）？ | 是 → `exchangeToFlux` | lambda 里 `response.headers()` 可看全部头再决定消费方式 |
| 信任上游、语义规整的常规调用？ | 是 → `retrieve()` | 自动抛错 + 自动选解码器，代码最少；错误体在异常里 `getResponseBodyAs` 也能拿到 |

"任意状态原样转发"在 exchange 门族长这样（/tmp 实跑通过：spring-webflux 7.0.8 + reactor-netty 1.3.6，伪上游回 429 + body `rate limited`；exchange 路径不跑 applyStatusHandlers，sources 实证——所以错误状态也能过）：

```java
// /tmp/dbcheck/exp/ProxyExp.java —— /tmp 实跑通过；网关"任意上游状态原样转发"的 exchange 门族形态
AtomicReference<HttpStatusCode> status = new AtomicReference<>();   // 状态外带用 holder（响应头要转发时同理再挂一个 holder）
Flux<DataBuffer> forwarded = client.get()
        .uri(upstreamUri)
        .exchangeToFlux(resp -> {                        // 原始 ClientResponse——错误状态也走这里（retrieve 早抛异常了）
            status.set(resp.statusCode());               // 状态外带：429 也能过
            return resp.bodyToFlux(DataBuffer.class);    // body 流原样带出（13 篇透传纪律：不解析不重组）
        });
```

**实测陷阱（写错形态 body 静默变空）**：透传别用 `exchangeToMono` 包 `ResponseEntity<Flux<DataBuffer>>`——`exchangeToMono` 在 lambda 的 Mono 发出**值**之后就触发"未消费就释放"兜底（sources L418 `flatMap(value -> releaseIfNotConsumed(response)...)`），此刻 body Flux 还没被下游订阅消费，响应体被就地放掉。/tmp 同题对照：

```
[A] exchangeToMono 包 ResponseEntity<Flux<DataBuffer>>：状态带出 = 429，body 读回 = ''（空！静默丢 body）
[B] exchangeToFlux + 状态外带：状态 = 429，body = 'rate limited'
```

差别的机理：`exchangeToFlux` 的释放兜底挂在返回流的**完成信号**上（sources L433 `concatWith`）——下游喝完才轮到它，透传形态天生契合；`exchangeToMono` 的兜底挂在**值发射**上——body 还没出手就被释放。这正是坑二"完成/出错有兜底、cancel 无钩子"的同一组源码，读全了三种离场方式就都在账上了。


`exchangeToFlux` 的官方免责条款也读一眼（spring-webflux 7.0.8 javadoc 原文）："After the returned Flux completes, the response body is automatically released if it hasn't been consumed"——完成路框架兜底（cancel 路见坑二）。错误分支的官方推荐姿势是 `response.createError()`（`ClientResponse` 上的真实方法，javap 实证：把响应翻译成 `WebClientResponseException` 发错误信号）；lambda 出口纪律不变：**body 必须消费或释放**。

自查一问：网关要把上游 429 的响应体原样转给客户端，用 `retrieve().toEntityFlux` 行不行？为什么？（判据：不行——错误状态在 `applyStatusHandlers` 必变异常，`ResponseEntity` 根本不落地；用 `exchangeToFlux`，`statusCode()` 判 429 后读 body 造 `ResponseEntity.status(429)`。）

## 5. 回到你的盘上代码：两个待办与一个正解

你已经在实践里自己找到了 `retrieve().toEntityFlux(DataBuffer.class)`——这就是本篇 test05/test07 的正解姿势（比旧文档"手工 `ResponseEntity.ok()` 焊死 200"更好：**上游状态码与响应头原样保留**）。对照 [src/main/java/demo/demo05/gateway/service/CredentialService.java:66](src/main/java/demo/demo05/gateway/service/CredentialService.java) 的真实代码，剩两处对齐待办：

1. **import 是错类**：两个文件顶部都是 `import java.awt.image.DataBuffer;`（AWT 图像类的同名类）——`toEntityFlux(awt.DataBuffer.class)` 能编译，但运行时没有任何解码器认识这个类型，订阅即炸。改成 `org.springframework.core.io.buffer.DataBuffer`。为什么这么隐蔽，13 篇实验一会让你亲眼看到两种 DataBuffer 的差别。
2. **controller 的 `Mono.just` 还包着同步结果**：service 现在返回的是真链（client.post() 是懒的），但 controller 侧 `Mono.just(service.chat(...))` 仍是"包成品"写法——02 篇三病例的判词不变：直接 `return service.chat(sessionId, body)`，并把参数升级为 `Mono<String>` 让 body 到达时机进链。

## 6. 规格速查（javap 实证自 spring-webflux 7.0.8）

**`WebClient$RequestHeadersSpec`**（GET/DELETE 链的终点，POST 链经 RequestBodySpec 继承它）：

| 方法 | 完整签名 | 语义 |
|------|---------|------|
| `retrieve` | `ResponseSpec retrieve()` | 进入"框架做主"门族：4xx/5xx 自动抛 `WebClientResponseException` |
| `exchangeToMono` | `<V> Mono<V> exchangeToMono(Function<ClientResponse, Mono<V>>)` | 进入"我做主"门族（单值版）；lambda 出口必须消费或释放 body |
| `exchangeToFlux` | `<V> Flux<V> exchangeToFlux(Function<ClientResponse, Flux<V>>)` | 同上（流版） |
| `header` / `headers` | `header(String, String...)` / `headers(Consumer<HttpHeaders>)` | 逐个 / 整批装请求头 |
| `cookie` / `cookies` | `cookie(String, String)` / `cookies(Consumer<MultiValueMap<String, String>>)` | 装 cookie |
| `accept` | `accept(MediaType...)` | 设 Accept 头 |

**`WebClient$RequestBodySpec`**（post/put 链，继承 RequestHeadersSpec 后追加）：

| 方法 | 完整签名 | 语义 |
|------|---------|------|
| `bodyValue` | `RequestHeadersSpec<?> bodyValue(Object)`；另有 `(T, ParameterizedTypeReference<T>)` | **已就绪的值**做请求体（按注册的编解码器序列化；String 原样发） |
| `body` | `<T, P extends Publisher<T>> RequestHeadersSpec<?> body(P, Class<T>)` 等 4 重载 | **流式 Publisher** 做请求体（转发请求体的姿势） |
| `contentType` | `contentType(MediaType)` | 设 Content-Type |
| `contentLength` | `contentLength(long)` | 显式声明长度 |

**`WebClient$ResponseSpec`**（retrieve() 的返回）：

| 方法 | 完整签名 | 语义 |
|------|---------|------|
| `onStatus` | `onStatus(Predicate<HttpStatusCode>, Function<ClientResponse, Mono<? extends Throwable>>)`；另有 `onRawStatus(IntPredicate, ...)` | 状态码匹配时把响应翻译成你定义的异常（lambda 可读错误体） |
| `bodyToMono` / `bodyToFlux` | `<T> bodyToMono(Class<T>)` / `(ParameterizedTypeReference<T>)`；Flux 同型 | 整份收 / 逐块收 |
| `toEntity` | `Mono<ResponseEntity<T>> toEntity(Class<T>)` 等 | 状态+头+整份 body |
| `toEntityList` | `Mono<ResponseEntity<List<T>>> toEntityList(Class<T>)` | 状态+头+body 集合 |
| `toEntityFlux` | `Mono<ResponseEntity<Flux<T>>> toEntityFlux(Class<T>)`；另有 BodyExtractor 版 | **状态+头+流式 body**——网关透传的正解签名（上游状态不丢） |
| `toBodilessEntity` | `Mono<ResponseEntity<Void>> toBodilessEntity()` | 只要状态+头（PUT/DELETE 的常规姿势） |

**`ClientResponse`**（exchange 家族的原料）：`statusCode()` / `headers()` / `cookies()` / `bodyToMono(Class)` / `bodyToFlux(Class)` / `toEntity(Class)` / `releaseBody()`——纪律：lambda 出口处 body 必须消费或 `releaseBody()`，否则连接无法归还复用。

## 7. 在 Spring AI Agent 系统里的落点

| 方法 | Agent 链上的岗位 |
|------|-----------------|
| `retrieve().bodyToMono` | 调管理面/配置服务的常规 JSON 接口（信任上游，框架抛错） |
| `retrieve().toEntityFlux(DataBuffer)` | **网关转发主链**（demo05 网关在用）：上游状态/头/流式 body 全保留 |
| `retrieve().onStatus` | 供应商 429/5xx 翻译成业务异常（配 06 篇 retryWhen/onErrorResume 组韧性三件套） |
| `exchangeToFlux` | 按上游响应头/状态分流的代理（不同错误走不同降级路）；SSE 透传需要读原始头时 |
| `bodyValue` vs `body` | 转发客户端已发来的完整请求体用 bodyValue；需要"边收边发"的大报文用 body |
| `@HttpExchange` 声明式 | 跨"微服务"包通信的接口化姿势（本项目已裁定，见 CLAUDE.md；与 WebClient 同底座） |

## 8. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | WebClient 请求的五段式 | 造客户端 → 方法 → URI → retrieve/exchange → body 消费（§1） |
| 2 | 两大门派的分界 | retrieve 框架做主（自动抛错）；exchangeTo* 我做主（原始 ClientResponse）（§1 表） |
| 3 | retrieve 的默认脾气 | 4xx/5xx 抛 `WebClientResponseException`（自带状态码与响应体）（§3 test03） |
| 4 | onStatus 的挂点 | ResponseSpec 上（retrieve 之后），lambda 读错误体造业务异常（§3 test04） |
| 5 | toEntityFlux 为什么是网关正解 | 上游状态码/头/流式 body 全保留——对照手工 ok() 焊死 200（§3 test05） |
| 6 | exchange 家族的纪律 | lambda 出口 body 必须消费或 releaseBody()（§4 test06） |
| 7 | timeout 挂在哪 | 链尾（等响应的预算），不是 retrieve 之前（§4 test08） |

**生产态提示**：`WebClient.create()` 每次新建连接池的配置（连接超时/池大小）走 `builder` 定制——生产上网关应持有一个单例 WebClient Bean 而不是每请求 create；`toEntityFlux` 的 body Flux 是"网络流本身"，只许消费一次且要及时（下游不订阅会反压住整个连接）。



## 9. 企业级应用场景（test09 - test11 增补）

> **读法导览**：WebClient 在企业里的三大岗位——**供应商错误体解包成业务对象**（具名子类精准接状态 + 错误体直接解码 DTO，进熔断/重试决策）、**多下游健康巡检并发聚合**（`toBodilessEntity` 最轻探测 + `zip` 并发对齐）、**慢供应商超时切缓存快照**（timeout 的降级面挂在链尾）。三个场景 demo 追加在 §2 的 `Test12` 类里（`test09`-`test11`，复用 §2 伪上游与 `uri()`，无需新增 import），IDE 绿三角或 `mvn test -Dtest=Test12` 跑，控制台对预期输出。

### 9.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 网关 | 供应商 502 的错误体要进熔断决策 | 错误体困在异常里当字符串 | 具名子类 + `getResponseBodyAs`（本节 test09） |
| 健康巡检 | 双下游并发探测聚合判定 | 串行探测白花时间 | `toBodilessEntity` + `zip`（本节 test10） |
| 行情 | 慢供应商超时切缓存快照 | 超时要"切"不是"炸" | `timeout(d, fallback)` 挂链尾（本节 test11） |
| 网关转发 | 上游状态/头/流式 body 全保留 | 手工 `ok()` 焊死 200 | `toEntityFlux`（test05/test07） |
| 限流 | 429 精准分支做退避 | 解析状态码数字易错 | `WebClientResponseException.TooManyRequests`（§4.1 坑一） |
| 代理 | 按状态码/头分流透传或降级 | retrieve 错误状态必炸 | `exchangeToFlux`（test06/坑三） |
| 接入 | 常规 JSON 接口调用 | 错误处理样板 | `retrieve` 自动抛错（test03） |
| 翻译 | 502 读错误体造业务异常 | onStatus 挂点 | `onStatus`（test04） |
| 连接账 | 流式 body 挂着不消费 | 连接被占、池 churn | 坑二（两种账） |
| 请求体 | 转发完整请求体 | 已就绪值 vs 流式 | `bodyValue` vs `body`（§1 表） |
| 池化 | 每请求 create 新池 | 单例 WebClient Bean | 生产态提示（§8） |
| 客户端选型 | 跨服务常规调用 | 手写 WebClient 样板 | `@HttpExchange`（28 夹锚点） |

### 9.2 场景一：供应商错误体解包——具名子类接状态，错误体直接解码成对象

**业务现场**：熔断组件要求：供应商回 502 时，把错误体里的 `error` 字段**作为业务对象**拿到手（"upstream exploded"），按对象决策熔断计数——不是拿一坨字符串自己 split。

**痛点**：`catch (WebClientResponseException e)` 后 `getResponseBodyAsString()` 拿字符串再手工解析 JSON——样板 + 类型不安全；不按状态分支，其他 4xx/5xx 也混进同一段逻辑。

**落点**：§4.1 坑一条款 1 的两个武器——具名子类 `WebClientResponseException.BadGateway`（17 个具名子类之一，javap 实证存在）精准接 502；`getResponseBodyAs(Class)`（javap 实证 spring-webflux 7.0.8：`public <E> E getResponseBodyAs(Class<E>)`——错误体按注册解码器直接解成业务对象）。

```java
// src/test/java/test/test25/test/Test12.java —— 追加方法（接在 test08 之后）
/**
 * 错误体解包：具名子类精准接 502 + getResponseBodyAs 直接解码 DTO
 * 看点：catch 的是 BadGateway（不是基类）；错误对象拿手即可进熔断计数
 */
@Test
void test09() {
    record UpstreamError(String error) {}               // 错误体 DTO：方法内局部 record（Java 21 合法）
    try {
        WebClient.create().get().uri(uri("/error/502"))
                .retrieve()
                .bodyToMono(String.class)
                .block();
    } catch (WebClientResponseException.BadGateway e) {          // 具名子类：只有 502 进这里
        UpstreamError err = e.getResponseBodyAs(UpstreamError.class);   // 错误体直接解成业务对象
        System.out.println("供应商错误对象 = " + err.error() + "（上游=" + e.getStatusCode() + "）");
        System.out.println("解包后可进熔断/重试决策：该供应商 1 分钟内第 N 次故障");
    }
}
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（逐字）：

```
供应商错误对象 = upstream exploded（上游=502 BAD_GATEWAY）
解包后可进熔断/重试决策：该供应商 1 分钟内第 N 次故障
```

失败排查：异常没被接住直接红屏 → catch 的是 `BadGateway` 但上游回的不是 502（URI 拼错打到 /json 了）；`getResponseBodyAs` 返回 null 或解包失败 → 错误体的 JSON 结构与 record 字段对不上（`{"error":...}` 对 `record UpstreamError(String error)`——字段名要逐字一致）；连其他状态也想接 → 那是 `WebClientResponseException` 基类 + `getStatusCode()` 分支的活（具名子类只覆盖常见状态码）。

### 9.3 场景二：多下游健康巡检——最轻探测 + 并发对齐

**业务现场**：巡检服务每分钟探测两个下游（一个 JSON 服务、一个 SSE 流服务），**并发**探测、各自要状态码，聚合判定"全绿才告警解除"。探测只要状态码——body 一个字节都不想要。

**痛点**：`bodyToMono(String.class)` 会把整个 body 攒齐——探测场景纯属浪费；串行探测两个下游，巡检周期翻倍。

**落点**：`toBodilessEntity()`（§6 规格表：只要状态+头，body 自动释放——SSE 流也被完整收尾、连接正常归还）+ `Mono.zip` 并发对齐（03 篇的组合原语）。

```java
// src/test/java/test/test25/test/Test12.java —— 追加方法
/**
 * 健康巡检：两下游并发探测，toBodilessEntity 最轻（body 一个字节不要）
 * 看点：zip 并发对齐；SSE 端点也被完整收尾——连接归还（坑二"及时消费"的正面示范）
 */
@Test
void test10() {
    var jsonCheck = WebClient.create().get().uri(uri("/json"))
            .retrieve().toBodilessEntity()
            .map(e -> "/json → " + e.getStatusCode().value());
    var streamCheck = WebClient.create().get().uri(uri("/chunked"))
            .retrieve().toBodilessEntity()
            .map(e -> "/chunked → " + e.getStatusCode().value());

    var both = Mono.zip(jsonCheck, streamCheck).block();
    System.out.println("巡检1 = " + both.getT1());
    System.out.println("巡检2 = " + both.getT2() + "（chunked 流也被 toBodilessEntity 完整收尾——连接正常归还）");
}
```

**✅ 立即验证**：跑 `test10`。预期控制台输出（逐字）：

```
巡检1 = /json → 200
巡检2 = /chunked → 200（chunked 流也被 toBodilessEntity 完整收尾——连接正常归还）
```

失败排查：巡检 2 挂住不结束 → 流式端点探测用了 `bodyToMono`（等全量 body 攒齐——SSE 流不结束它就不结束；`toBodilessEntity` 才是"只要状态"的探测姿势）；一路失败另一路也炸 → zip 任一源错整体错（§4.1 坑三衔接：单路先 `onErrorResume` 标红再进 zip）。

### 9.4 场景三：慢供应商超时切缓存快照——timeout 的降级面挂链尾

**业务现场**：行情拉取链：供应商正常 200ms 回，今天它挂起（2 秒不回）。预算 500ms——**到点不炸**，切"缓存快照"（上次成功拉取的行情）给调用方。调用方永远 500ms 内拿到可用数据。

**痛点**：test08 的 timeout 单参版超时即异常——调用方直接失败；降级要求的是 `timeout(Duration, fallback)` 双参形态，且**必须挂在链尾**（等的是响应，不是发请求——test08 排查的同款挂点纪律）。

**落点**：`timeout(Duration, Mono fallback)`（07 篇韧性组合的 WebClient 落地——两篇同一操作符，挂点都在链尾）。

```java
// src/test/java/test/test25/test/Test12.java —— 追加方法
/**
 * 慢供应商降级：预算 500ms 到点切缓存快照（timeout 双参重载，挂链尾）
 * 看点：≈500ms 给到调用方——超时"切"不是"炸"；上游 2s 的响应被取消
 */
@Test
void test11() {
    long t = System.currentTimeMillis();
    String payload = WebClient.create().get().uri(uri("/slow"))
            .retrieve().bodyToMono(String.class)
            .timeout(Duration.ofMillis(500), Mono.just("【缓存快照】上次成功拉取的行情"))
            .block();
    System.out.println("给到调用方 = " + payload + " @" + (System.currentTimeMillis() - t) + "ms（≈500 预算到点就切）");
}
```

**✅ 立即验证**：跑 `test11`。预期控制台输出（毫秒数以实测为准）：

```
给到调用方 = 【缓存快照】上次成功拉取的行情 @509ms（≈500 预算到点就切）
```

失败排查：等满 2 秒拿到"终于回了" → timeout 没生效（挂在 `retrieve()` **之前**——那是"限时发请求"，等响应的预算要在链尾）；红屏 TimeoutException → fallback 忘传（单参版到点即失败）；拿到快照但耗时 ≈2s → fallback 生效了但上游响应也被等完（说明 timeout 的对象不是响应——检查挂点）。

**一问自查**：错误体要对象、探测要最轻、慢上游要降级——三个场景各配本篇哪件武器？（判据：解包 = 具名子类 + `getResponseBodyAs`；探测 = `toBodilessEntity` + zip 并发；降级 = `timeout(d, fallback)` 挂链尾——三件都长在 §1 五段式骨架的对应槽位上。）

### 合上书自测

1. 五段式各是什么？`bodyValue` 与 `body` 的分界（已就绪的值 vs 流式 Publisher）各适合转发请求体的哪种形态？
2. 两大门派：`retrieve()` 对 4xx/5xx 的默认行为是什么？想在 502 时读错误体造自定义异常，用哪个方法、挂在链上哪个位置？
3. `toEntityFlux(DataBuffer.class)` 返回什么类型？为什么说它比"手工 `ResponseEntity.ok().body(upstream)`"更适合网关透传？
4. `exchangeToFlux` 的 lambda 拿到什么？出口处对 body 的两条纪律是什么？
5. 你盘上的 `CredentialService.chat()` 用的是哪个方法族？还剩哪两处对齐待办？（判据：§5——toEntityFlux 正解；awt 错 import 与 controller 的 Mono.just）

**延伸阅读（可选，非前置）**：字节流的深处（wrap/slice/窥探/透传） → [教程 04-Reactor响应式实操/13-DataBuffer与字节流：wrap·slice·透传]；错误信号与状态码窗口 → [教程 04-Reactor响应式实操/06-错误处理家族] §8；声明式 HTTP（@HttpExchange） → [教程 28-HttpExchange声明式客户端]（7 篇系统教程，00 篇全景起步）与 CLAUDE.md「跨包通信一律走声明式 HTTP 接口」条目。
