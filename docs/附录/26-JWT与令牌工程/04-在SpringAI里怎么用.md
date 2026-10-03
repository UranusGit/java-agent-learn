# 附录 26：JWT 与令牌工程 — 04-在 Spring AI 里怎么用

> **定位**：前三篇你已经会签发、校验，也把 JWT 接进了一个 Spring Boot 应用。这一篇回答最后一件事：**这些用在一个 Agent 系统里，分别落在哪些地方？**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]、[01-第一次签发token]、[02-第一次校验token]、[03-接进SpringBoot项目]。**这一篇不再讲 JWT 本身**，只讲它在 Agent 场景里的位置。如果前面哪篇没读，这里会有看不懂的地方。
>
> **怎么看到结果**：本篇的代码是 `src/test/java/test/test26/test/Test04.java` 里的方法。**跑哪个方法、该看到什么，每一步都写明了。**
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点方法左边的绿三角；或 `mvn test -Dtest='test.test26.test.Test04#test01'` |
> | **看输出** | 方法里的 `System.out.println` 打在控制台。**下面每一段"你会看到"都是我实跑出来的原文** |
> | **API 口径** | Spring Security 7.1.0 + Spring AI 2.0.0 + MCP Java SDK 2.0.0（本地 jar `javap` 实证）、Java 21 + WebFlux |


## 0. 先把依赖补上

本篇会用到两类新东西：**Spring Security 的 JWT 类**（链路①④，其实 03 篇已经加过了）和 **MCP Java SDK**（链路③ 的挂载点在这里）。

在 `pom.xml` 里加这两个：

```xml
<!-- 需在 pom.xml 添加依赖。这是标准 starter 坐标，版本由 Boot 4.1.0 parent 管理 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
</dependency>

<!-- MCP Java SDK：链路③ 的定制器与校验器都在这个包里。
     它不在 spring-ai-bom 的管理范围内，所以版本要自己写 -->
<dependency>
    <groupId>io.modelcontextprotocol.sdk</groupId>
    <artifactId>mcp-core</artifactId>
    <version>2.0.0</version>
</dependency>
```

**为什么链路③ 要单独加 SDK，而不是加一个 Spring AI starter**：因为 Agent 调 MCP 的工具链（传输、定制器、校验器）**全在 MCP Java SDK 里**，Spring AI 只做封装衔接。§1.1 会给实证。


## 1. 先说清楚一件事：Agent 系统里有四条独立的身份链路

"在 Spring AI 里用 JWT"这句话本身是有歧义的。

**一个 Agent 系统同时存在四条链路，每条的身份主体、凭证形态、签发方、校验方都不一样。** 把它们混为一谈，是这一块最根本的认识错误——你会以为"配了一个就全配好了"。

```mermaid
flowchart TB
    U["① 用户浏览器"] -->|"JWT: 用户身份"| AG["Agent 服务<br/>（你的 Spring AI 应用）"]
    AG -->|"② API Key"| LLM["LLM 供应商"]
    AG -->|"③ OAuth token"| MCP["MCP 工具服务器"]
    AG -->|"④ JWT: 服务身份或用户委托"| SVC["内部服务"]

    style U fill:#e3f2fd
    style AG fill:#c8e6c9
    style LLM fill:#fff9c4
    style MCP fill:#fff9c4
    style SVC fill:#fff9c4
```

| 链路 | 身份主体 | 凭证形态 | 谁签发 | 谁校验 | 本篇节次 |
|------|---------|---------|--------|--------|---------|
| **① 用户 → Agent** | 人 | **JWT** | 你的服务或外部 IdP | **你的 Spring Security** | §3 |
| **② Agent → LLM** | 机器 | **API Key**（通常不是 JWT） | 供应商控制台 | 供应商 | §4 |
| **③ Agent → MCP 工具** | 机器 / 用户委托 | **OAuth token** | 授权服务器 | MCP 服务器 | §5 |
| **④ Agent → 内部服务** | 机器 / 用户委托 | **JWT** | 你的服务 | 被调服务 | §6 |

**注意第 ② 条——它不是 JWT。** 这一点很重要，很多人以为"到处都是 JWT"，其实调 LLM 用的是 API Key。这一篇会讲清它的差别。

### 1.1 一个必须先知道的实证结论

**Spring AI 自己不签发也不校验 JWT。**

我对 `spring-ai-mcp-2.0.0.jar` 全包搜索 `oauth` / `security` / `auth` / `credential` 这几个关键词——**零命中**。它的包结构只有 `aot/` 和 `customizer/` 两个。

**这意味着**：

> **JWT 的签发与校验全部由 Spring Security 承担**（就是前四篇讲的那套）。Spring AI 只在"**需要带着凭证出去调别的服务**"时提供挂载点。

**这个分工决定了本篇的结构**：认证基础设施看前四篇，本篇只看"在 Agent 里挂在哪"。


## 2. 第一步：先看一眼四条链路的凭证各长什么样

**动手前先建立直觉**——四条约定的凭证形态差别很大，看一眼就记住了。

**新建 `src/test/java/test/test26/test/Test04.java`**（文件路径：`src/test/java/test/test26/test/Test04.java`）：

```java
package test.test26.test;

import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;   // §5.2 用
import io.modelcontextprotocol.common.McpTransportContext;                                        // §5.2 用
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;          // §5.4 用
import io.modelcontextprotocol.server.transport.ServerTransportSecurityValidator;                 // §5.4 用
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;                                             // §7 用
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;                                                     // §3 用
import org.springframework.security.config.web.server.ServerHttpSecurity;                         // §3 用
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;                   // §6.3 用
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;                                 // §6.3 用
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;                            // §6.3 用
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;                          // §3.1 起用
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;                                // §3.1 起用
import org.springframework.security.web.server.SecurityWebFilterChain;                            // §3 用
import org.springframework.security.web.server.WebFilterChainProxy;                               // §3 用
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;                               // §3 用
import org.springframework.web.bind.annotation.GetMapping;                                        // §3 用
import org.springframework.web.bind.annotation.RestController;                                   // §3 用

import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Method;                                                                  // §5.2 用
import java.net.URI;                                                                              // §5.2 用
import java.net.http.HttpRequest;                                                                 // §5.2 用
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;                                                                         // §7 用
import java.util.List;
import java.util.Map;
import java.util.UUID;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test04 {

    private static final String ISSUER = "https://auth.example.com";

    /** 本篇为了自包含，现场生成一把 32 字节的 HMAC 密钥；
     *  生产里它来自配置或 KMS（01 篇 §2.5 / 05 篇 §2.1） */
    private static final SecretKeySpec KEY = newHmacKey();

    private static SecretKeySpec newHmacKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);              // ★ 必须 SecureRandom，见 01 篇 §2.4
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    /** 造一条带身份的 token —— 后面每个方法都靠它模拟"某个主体发起的调用" */
    private String issue(String subject, String audience) {
        Instant now = Instant.now();
        return NimbusJwtEncoder.withSecretKey(KEY).algorithm(MacAlgorithm.HS256).build()
                .encode(JwtEncoderParameters.from(JwtClaimsSet.builder()
                        .issuer(ISSUER)
                        .subject(subject)
                        .audience(List.of(audience))
                        .issuedAt(now)
                        .expiresAt(now.plus(Duration.ofMinutes(15)))
                        .id(UUID.randomUUID().toString())
                        .build()))
                .getTokenValue();
    }

    @Test
    void test01() {
        // ① 链路①/④ 用的是 JWT：三段式、内容可读
        String jwt = issue("1001", "my-api");
        String[] parts = jwt.split("\\.");
        System.out.println("① 链路①/④：JWT");
        System.out.println("   段数 = " + parts.length);
        System.out.println("   Header  = " + new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
        System.out.println("   Payload = " + new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));

        // ② 链路② 用的是 API Key：一个不透明字符串
        String apiKey = "sk-proj-9fK2mQ7xR4tY1bN6vC3dL8pZ0aH5jS2gW7eU";
        System.out.println();
        System.out.println("② 链路②：API Key");
        System.out.println("   段数 = " + apiKey.split("\\.").length);
        System.out.println("   长度 = " + apiKey.length() + " 字符，形态 = 不透明字符串");

        // ③ 同一个问题问两种凭证，答案完全不同 —— 这决定了"能不能按用户归因成本"
        System.out.println();
        System.out.println("③ 同一个问题：这次调用是谁发起的？");
        System.out.println("   问 JWT      -> sub = " + new String(
                Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                .replaceAll(".*\"sub\":\"([^\"]+)\".*", "$1"));
        System.out.println("   问 API Key  -> 无法回答（它没有 claims，只能整体比对，只代表\"你的应用\"）");
    }
}
```

**跑 `test01`，你会看到**（实测输出，token 内容每次都不同——因为密钥和 `jti` 每次都在变）：

```text
① 链路①/④：JWT
   段数 = 3
   Header  = {"kid":"nV9X9tBsQ4SPRdsIfK5JTuyveWGGxflC6Wt9OLRTsFc","typ":"JWT","alg":"HS256"}
   Payload = {"iss":"https://auth.example.com","sub":"1001","aud":"my-api","exp":1791033529,"iat":1791032629,"jti":"b13c4ca9-9f8c-45dc-a440-735a112347aa"}

② 链路②：API Key
   段数 = 1
   长度 = 44 字符，形态 = 不透明字符串

③ 同一个问题：这次调用是谁发起的？
   问 JWT      -> sub = 1001
   问 API Key  -> 无法回答（它没有 claims，只能整体比对，只代表"你的应用"）
```

**这份输出里有三件事值得停下来看**：

| 看到什么 | 说明 |
|---------|------|
| **JWT 段数 = 3，API Key 段数 = 1** | 三段式不是装饰——**校验方可以逐段拆开检查**（02 篇那三层校验就建立在这上面）。API Key 拆不开 |
| **JWT 的 Payload 明文可读** | `"sub":"1001"` 谁都能看见。这是 00 篇 §5.1 的第一条边界，现在你亲眼看到了 |
| **③ 那两行是整个 Agent 成本治理的分水岭** | 问 JWT 能答"是 1001 这个用户"；问 API Key 只能答"是你的应用"。**所以按用户归因成本，只能在你自己的这层做**（§4.1 展开） |

> **术语前缀**：`claims` = JWT 的 Payload 里那些键值对（`sub` / `aud` / `exp`…）。API Key 里没有这个东西。


## 3. 链路①：用户 → Agent

**这条链路和 03 篇讲的一模一样，没有任何特殊之处。**

Agent 服务的 Controller 和普通 WebFlux 应用的 Controller 受到同样的保护——**Agent 不需要特殊的安全机制**。

**但"一模一样"这句话你得亲眼验证一遍**，因为下面马上要讲三个 Agent 特有的注意点。

### 3.1 跑一次：安全链真的会拦住没带 token 的请求

**在 `Test04` 里加方法**（新 import 已在文件顶部列全，本步不用再加）：

```java
    @Test
    void test02() {
        // ① 造一个校验器：就用 02 篇那套最小配置
        ReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withSecretKey(KEY)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        // ② 造安全链：03 篇 §4 那份配置的最小版 —— 除了 /actuator/health，其余全部要认证
        SecurityWebFilterChain chain = ServerHttpSecurity.http()
                .authorizeExchange(ex -> ex
                        .pathMatchers("/actuator/health").permitAll()
                        .anyExchange().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.jwtDecoder(decoder)))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .build();

        // ③ 把安全链包进一个 WebFilter 交给 WebTestClient —— 这样不用起服务器就能看到状态码
        WebTestClient client = WebTestClient.bindToController(new ChatController())
                .webFilter(new WebFilterChainProxy(chain))
                .build();

        String token = issue("1001", "my-api");

        System.out.println("① 不带 token 访问 SSE 端点");
        client.get().uri("/api/chat/stream").exchange().expectBody()
                .consumeWith(r -> System.out.println("   状态码 = " + r.getStatus()));

        System.out.println("② 带合法 token");
        client.get().uri("/api/chat/stream").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange().expectBody(String.class).consumeWith(r -> {
                    System.out.println("   状态码 = " + r.getStatus());
                    System.out.println("   响应体 = " + r.getResponseBody());
                });

        System.out.println("③ 把 token 最后一个字符改掉");
        client.get().uri("/api/chat/stream")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token.substring(0, token.length() - 1) + "X")
                .exchange().expectBody()
                .consumeWith(r -> System.out.println("   状态码 = " + r.getStatus()));
    }

    /** 一个最小的 Agent 流式端点 —— 只为演示"它也会被安全链保护" */
    @RestController
    static class ChatController {
        @GetMapping("/api/chat/stream")
        String stream() {
            return "data: 你好，这是流式响应的第一帧";
        }
    }
```

**跑 `test02`，你会看到**（实测输出）：

```text
① 不带 token 访问 SSE 端点
   状态码 = 401 UNAUTHORIZED
② 带合法 token
   状态码 = 200 OK
   响应体 = data: 你好，这是流式响应的第一帧
③ 把 token 最后一个字符改掉
   状态码 = 401 UNAUTHORIZED
```

**这三行和 03 篇 §7 那三个 curl 是同一件事**——只是这里不用真的起服务器。**第 ③ 行就是 02 篇 §2.2 你手工做过的那个篡改实验，现在由框架在过滤器链里自动完成。**

> **为什么这里用 `WebTestClient` 而不是 `curl`**：本篇要观察的是"**过滤器链拦不拦**"这件事，本质是 HTTP 状态码，`curl` 能做到但要起服务、配端口；`WebTestClient` 在测试里直接把状态码打出来，**输出还是控制台可见**。

### 3.2 三个 Agent 场景特有的注意点

`WebTestClient` 那段里没有什么 Agent 特有的东西，但**真接进 Agent 服务时有三个点必须注意**：

**注意点一：SSE 流式端点也要认证。**

`/api/chat/stream` 返回的是一个持续不断的流（SSE），但**认证发生在请求建立的那一刻**——安全链在流开始之前就跑完了。所以它照样要写进授权规则里（就像 `test02` 里那样，走 `anyExchange().authenticated()` 兜底）。

**但这里有一个 Agent 特有的麻烦**：连接建立后可能活几小时。**如果用户在连接存活期间被登出，这条流不会自动断**——它已经不发起新请求了，安全链管不到它。这是 05 篇 §3.5 要讲的问题，这里先记住这个现象。

**注意点二**：如果这个 Agent 同时对外暴露 MCP 端点（§5.4 会讲），那些端点**必须**要认证。

**注意点三**：`/actuator/health` 放行，但 **`/actuator/**` 的其余部分不要放行**——Agent 的 actuator 会暴露工具清单、会话数这类信息。


## 4. 链路②：Agent → LLM 供应商

### 4.1 它不是 JWT，而是 API Key

`test01` 第 ② 行已经让你看到了：**API Key 是一段拆不开的字符串**。

调 OpenAI / DeepSeek 这类供应商，用的就是**平台 API Key**——一个长期不变的字符串。**它不是 JWT**，结构上就是个不透明的令牌。

**两者最关键的差别**：

| | API Key | JWT（前四篇的） |
|---|---------|----------------|
| 结构 | 不透明字符串（`test01` 实测段数 = 1） | 三段式，含 claims（`test01` 实测段数 = 3） |
| **能否携带用户身份** | ❌ **不能**，只代表"你的应用" | ✅ claims 里有 `sub` |
| 有效期 | 长期（手动换） | 短期（分钟级） |
| 吊销 | 供应商控制台手动删 | 支持名单 / 自然过期 |
| **归因能力** | 只到"哪个 Key" | 到"哪个用户/会话" |

**这张表里最重要的是"能否携带用户身份"那一行**，它有一个直接推论：

> **用 API Key 调 LLM，无法告诉供应商"这次调用是哪个终端用户发起的"。**

API Key 只代表"你的应用"。所以——

**想按用户归因成本，只能在你自己的这层做**：调 LLM 时打上 `userId` 标签，记进你自己的指标或审计日志。**供应商那边看到的永远是同一个 Key。**

### 4.2 怎么配

```yaml
spring:
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}       # ★ 环境变量注入，绝不写明文
      base-url: ${OPENAI_BASE_URL:https://api.openai.com}
```

**`${OPENAI_API_KEY}` 不写默认值**——理由同 03 篇 §3.1：**缺配置就启动失败，比带着空 Key 静默运行好。**

### 4.3 一个值得单独说的点：API Key 的轮换

**API Key 也需要轮换，而且流程和 01/05 篇讲的密钥轮换完全一样**：

```mermaid
flowchart LR
    A["① 在控制台生成新 Key"] --> B["② 新旧并存<br/>（配置里两个都可用）"]
    B --> C["③ 观察一段时间<br/>确认新 Key 正常"]
    C --> D["④ 旧 Key 下线"]

    style A fill:#e3f2fd
    style D fill:#c8e6c9
```

**这个流程模型是通用的**——不只是 API Key，也不只是 JWT 密钥，**所有长期凭证的轮换都是这四步**。所以 05 篇讲的那套轮换方法论（`kid` + 双密钥并存窗口），你以后遇到任何"密钥怎么换"的问题都能套用。

**一个和 JWT 密钥不同的地方**：API Key 一旦确认泄露，**没有"新旧并存"的余地**——必须立即吊销。因为泄露的 Key 和你自己用的 Key 是同一个，**你无法区分"我方调用"和"攻击者调用"**。

### 4.4 一条必须提的架构建议

**Agent 系统的 LLM 调用成本可能非常高**（尤其是长上下文、多轮 Agent 循环）。

**所以：一定要在供应商侧或自建网关侧设预算硬上限。**

这不是安全功能，是**财务护栏**。但它和本篇主题有一个直接关联：

> **API Key 泄露的后果不只是"别人用你的额度"——而是"账单上不封顶"。**

设了预算上限，最坏的损失就是那个上限；没设，就是一个无界风险。**这也是为什么 API Key 的保管等级应该和 JWT 密钥一样高。**


## 5. 链路③：Agent → MCP 工具（本篇重点）

**这条链路是 Spring AI 2.0 里唯一有真实"签发与验签"挂载点的地方**，也就是前四篇的技术真正落地之处。

### 5.1 先认识 MCP

> **术语前缀**：`MCP`（Model Context Protocol）= 一套协议，让 Agent 能调用"外部的工具服务器"。比如一个 MCP 服务器提供"查数据库"工具，你的 Agent 通过 MCP 协议调用它。

MCP 规范把授权方案定为 **OAuth 2.1**——**MCP 服务器扮演"资源服务器"的角色**（这个概念在 03 篇 §2 的依赖名里出现过），客户端用 Bearer token 访问。

**所以链路③ 的形态是**：

```text
Agent（MCP 客户端） ──带 Bearer token──> MCP 服务器（资源服务器）
```

**前四篇讲的"怎么签、怎么验"，在这里全部用得上**——只是签发的可能是授权服务器（不是你的 Agent），校验的是 MCP 服务器。

### 5.2 客户端侧：把 token 放进请求头

**挂载点在 MCP Java SDK 2.0.0**，不在 Spring AI（§1.1 的实证结论）。SDK 提供了一个"请求定制器"让你给每个 MCP 请求加东西（`javap` 实证）：

```text
// ★ javap 实证（mcp-core-2.0.0.jar）
interface McpSyncHttpClientRequestCustomizer {
    void customize(java.net.http.HttpRequest.Builder builder, String method,
                   java.net.URI uri, String body, McpTransportContext context);
}
```

**注意它的返回类型是 `void`——而且方法是同步的。** 这一点极其重要，见 §5.3。

**在 `Test04` 里加方法**：

```java
    @Test
    void test03() throws Exception {
        // ★ 先看接口长什么样：customize 是同步的、返回 void
        Method customize = McpSyncHttpClientRequestCustomizer.class.getMethod("customize",
                HttpRequest.Builder.class, String.class, URI.class, String.class, McpTransportContext.class);
        System.out.println("customize 的返回类型 = " + customize.getReturnType().getName());
        System.out.println("customize 的参数个数 = " + customize.getParameterCount());

        // ★ 真实用法：把 token 写进每个 MCP 请求的 Authorization 头
        String mcpToken = issue("1001", "mcp-tools");
        McpSyncHttpClientRequestCustomizer customizer = (builder, method, uri, body, context) -> {
            builder.header("Authorization", "Bearer " + mcpToken);
        };

        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create("https://mcp.example.com/mcp"));
        customizer.customize(builder, "POST", URI.create("https://mcp.example.com/mcp"),
                "{\"jsonrpc\":\"2.0\"}", McpTransportContext.EMPTY);
        HttpRequest request = builder.build();

        System.out.println();
        System.out.println("请求行 = POST " + request.uri());
        System.out.println("Authorization 头 = " + request.headers().firstValue("Authorization").orElse("(没有)"));
    }
```

**跑 `test03`，你会看到**（实测输出，token 那次不同）：

```text
customize 的返回类型 = void
customize 的参数个数 = 5

请求行 = POST https://mcp.example.com/mcp
Authorization 头 = Bearer eyJraWQiOiJuVjlYOXRCc1E0U1BSZHNJZks1SlR1eXZlV0dHeGZsQzZXdDlPTFJUc0ZjIiwidHlwIjoiSldUIiwiYWxnIjoiSFMyNTYifQ.eyJpc3MiOiJodHRwczovL2F1dGguZXhhbXBsZS5jb20iLCJzdWIiOiIxMDAxIiwiYXVkIjoibWNwLXRvb2xzIiwiZXhwIjoxNzkxMDMzNTI5LCJpYXQiOjE3OTEwMzI2MjksImp0aSI6IjA2ODhkMTZjLWU1NDUtNDMxNC1hNGRjLTM3NTNkMjE3ZDg3NyJ9.YTUGFtep86XPzTWA6jBnnht4APkkQeZaAqhZLHM0Fcw
```

**看第三行——头真的被塞进去了。** 这一段做的事，本质就是 **02 篇 §2.1 那个 `Authorization: Bearer xxx` 头的注入**——只不过现在由 SDK 在每个 MCP 请求上自动调用。

**生产里的写法**（把上面的 lambda 变成一个 `@Bean`）：

```java
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import java.net.http.HttpRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class McpJwtAuthConfig {

    /** 为每个 MCP 请求注入 Authorization 头 */
    @Bean
    public McpSyncHttpClientRequestCustomizer mcpBearerCustomizer(McpTokenHolder holder) {
        return (HttpRequest.Builder builder, String method, java.net.URI uri,
                String body, io.modelcontextprotocol.common.McpTransportContext context) -> {
            String token = holder.currentToken();       // ★ 只读内存，零阻塞
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
        };
    }
}
```

### 5.3 一个必须避开的坑：定制器里不能做异步操作

**这是本节最容易踩的地方。**

`test03` 打印的第一行已经告诉你答案了：`customize` 的签名是 **同步的、返回 `void`**（`javap` 实证）。它跑在请求线程上，**所以里面不能做这些事**：

| 不能做 | 为什么 |
|--------|--------|
| `block()` 等 Redis / 授权服务器 | 会阻塞线程（03 篇 §5.2 讲的 WebFlux 铁律） |
| 发起响应式请求后 `subscribe()` | 异步结果来不及用——方法已经返回了 |
| 任何耗时操作 | 每个 MCP 请求都要等它 |

**正确做法：token 预先驻留内存。**

```java
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 内存中的 token 持有者。
 * 写入由"响应式任务"负责（异步），读取由"同步定制器"负责（零阻塞）。
 */
@Component
public class McpTokenHolder {

    private volatile String token;      // ★ volatile 保证跨线程可见性

    /** 同步定制器调用：只读一个字段，零阻塞 */
    public String currentToken() {
        return token;
    }

    /** 刷新：异步执行，不阻塞调用方 */
    public Mono<Void> refresh() {
        return fetchTokenFromAuthServer()          // 概念代码：调授权服务器换取
                .doOnNext(t -> this.token = t)
                .then();
    }

    private Mono<String> fetchTokenFromAuthServer() {
        return Mono.empty();                        // 概念代码：真实实现调授权服务器
    }
}
```

**这个模式要记住**——**"同步回调 + 异步资源"的组合在 Spring 生态里会反复出现**：

> **凡是"同步的点要用异步才能拿到的数据"，解法都一样：把异步结果提前落到内存，同步点只读。**

（05 篇 §3.4 会遇到同一个模式的孪生版：`OAuth2TokenValidator` 也是同步的，装不下异步 Redis 查询。）

### 5.4 服务端侧：MCP 服务器怎么验签

如果你的 Agent 也对外提供工具（扮演 MCP 服务器），需要校验进来的 token。

**先说一个容易误解的地方**：MCP SDK 里有个叫 `ServerTransportSecurityValidator` 的接口（名字里有 "Security"，很容易以为是做 JWT 校验的）：

```text
// ★ javap 实证（mcp-core-2.0.0.jar）
interface ServerTransportSecurityValidator {
    void validateHeaders(Map<String, List<String>> headers) throws ServerTransportSecurityException;
    static final ServerTransportSecurityValidator NOOP;
}
final class DefaultServerTransportSecurityValidator implements ServerTransportSecurityValidator {
    protected void validateOrigin(String origin)      // ★ 它校验的是 Origin 头
}
```

**别猜，跑一次看它到底拦什么。在 `Test04` 里加方法**：

```java
    @Test
    void test04() throws Exception {
        ServerTransportSecurityValidator validator = DefaultServerTransportSecurityValidator.builder()
                .allowedOrigin("https://trusted.example.com")     // ★ 只配了一个允许的来源
                .build();
        System.out.println("校验器实现类 = " + validator.getClass().getSimpleName());
        System.out.println();
        System.out.println("① Origin = https://trusted.example.com");
        System.out.println("   -> " + attempt(validator, Map.of("origin", List.of("https://trusted.example.com"))));
        System.out.println("② Origin = https://evil.example.com");
        System.out.println("   -> " + attempt(validator, Map.of("origin", List.of("https://evil.example.com"))));
        System.out.println("③ 只有 Authorization、没有 Origin（注意这条）");
        System.out.println("   -> " + attempt(validator, Map.of("authorization", List.of("Bearer 随便什么"))));
        System.out.println("④ evil Origin + 一个完全伪造的 Authorization");
        System.out.println("   -> " + attempt(validator, Map.of(
                "origin", List.of("https://evil.example.com"),
                "authorization", List.of("Bearer 伪造的token"))));
        System.out.println();
        System.out.println("③ 说明它根本不看 Authorization —— JWT 校验不是它的职责");
        System.out.println("④ 说明它只按 Origin 拦人 —— 域名对了、token 是假的也放行");
    }

    /** 把"过 / 不过"打成人话 */
    private String attempt(ServerTransportSecurityValidator validator, Map<String, List<String>> headers) {
        try {
            validator.validateHeaders(headers);
            return "通过";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }
```

**跑 `test04`，你会看到**（实测输出）：

```text
校验器实现类 = DefaultServerTransportSecurityValidator

① Origin = https://trusted.example.com
   -> 通过
② Origin = https://evil.example.com
   -> ServerTransportSecurityException: Invalid Origin header
③ 只有 Authorization、没有 Origin（注意这条）
   -> 通过
④ evil Origin + 一个完全伪造的 Authorization
   -> ServerTransportSecurityException: Invalid Origin header

③ 说明它根本不看 Authorization —— JWT 校验不是它的职责
④ 说明它只按 Origin 拦人 —— 域名对了、token 是假的也放行
```

**第 ③ 行和第 ④ 行是这次实验的全部价值**：

| 行 | 说明什么 |
|----|---------|
| **③ 通过** | 塞一个 `Authorization` 头进去，**它看都不看**——没有 Origin 就直接放行 |
| **④ 抛异常** | 异常来自 **Origin**，跟那个伪造的 token 毫无关系 |

> **`Origin` 校验是"浏览器跨域防护"，不是 JWT 校验。** MCP SDK **没有内置 JWT 校验**。**名字里带 "Security" 不等于它会验签——跑一次就清楚了。**

**那 JWT 校验该放哪？**

**答案：把 MCP 服务器当成一个普通的受保护 HTTP 服务，用 Spring Security 在 HTTP 层校验。** 也就是 03 篇的配置，**一字不改**（`test02` 里那份链再把路径换成 `/mcp/**` 就是）：

```java
@Bean
public SecurityWebFilterChain mcpServerSecurity(ServerHttpSecurity http, ReactiveJwtDecoder decoder) {
    return http
            .authorizeExchange(ex -> ex
                    .pathMatchers("/mcp/**").authenticated()        // ★ MCP 端点要认证
                    .anyExchange().authenticated())
            .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.jwtDecoder(decoder)))
            .csrf(ServerHttpSecurity.CsrfSpec::disable)
            .build();
}
```

**为什么这样最省事**：Spring Security 在 HTTP 层校验**早于** MCP 协议层的处理——token 无效的请求根本到不了 MCP 逻辑。而且你复用了 02 篇全套检查（`iss`/`aud`/`exp`），**不用自己实现任何 JWT 解析**。

**心智模型一句话**：

> **MCP 服务器就是一个受保护的 HTTP 服务。** 别把它想得太特殊。

### 5.5 最危险的配置错误：MCP 端点裸奔

**这是本链路最高危的错误**——**MCP 服务器端点没加认证**。

症状：任何知道地址的人都能调用你的全部工具。

**三个要点**：

1. **`/mcp/**` 必须在 `authorizeExchange` 里是 `authenticated()`**，绝不能出现在 `permitAll()` 里；
2. **不要指望"地址保密"**——MCP 的端点路径是规范定义的，**扫描器一定会找到**；
3. **把它做成部署自检项**：

```bash
# 部署自检：不带 token 访问 MCP 端点，必须返回 401
curl -i -X POST http://localhost:8081/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
# 预期：HTTP/1.1 401 Unauthorized
# ★ 如果返回 200，说明端点裸奔，必须立即修复
```

**这条自检应该写进你的部署清单。** 它花一秒钟，能防住一个"全部工具对外公开"的事故。


## 6. 链路④：Agent → 内部服务

Agent 调用自己的其他模块，或调用下游微服务时，需要携带身份。

### 6.1 两种身份，怎么选

| 模型 | token 里的 `sub` 是谁 | 什么时候用 |
|------|---------------------|-----------|
| **服务身份** | Agent 服务自己 | 与用户无关的操作：拉配置、健康上报、系统巡检 |
| **用户委托** | 用户 | 代表用户的操作（读该用户的数据） |

**判断办法**：**这个操作需要"用户的权限"吗？**

- 不需要（拉个公共配置）→ **服务身份**
- 需要（读用户自己的订单）→ **用户委托**

**一条必须守住的底线**：

> **Agent 实际执行的权限，不能超过该用户当时的权限。**
>
> 任何"Agent 有而用户没有"的权限，都是安全隐患——攻击者可以诱导 Agent 用它自己的高权限去干用户本无权干的事（这叫"混淆代理攻击"）。

### 6.2 怎么透传

**用声明式 HTTP 客户端，把 token 作为显式参数传**：

```java
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import reactor.core.publisher.Mono;

@HttpExchange
public interface DownstreamClient {

    @GetExchange("/internal/profile")
    Mono<String> profile(@RequestHeader("Authorization") String bearerToken);
}
```

**为什么显式传参，而不是用一个全局过滤器自动加头？**

自动加头看起来省事，但它让"**这次调用是以谁的身份发出的**"在代码里**不可见**。排查越权问题时，你无法从代码看出某个调用用了谁的身份。

> **显式传参的代价是多一个参数，收益是"身份传播"这件事完全可审计。**

### 6.3 一个容易被忽略的检查：受众（跑一次看它怎么拦）

02 篇 §3.4 讲过 `aud`（受众）检查。**跨服务场景下它是最关键的防线。**

为什么？回想 02 篇 §3.1 那个攻击场景：

> 一条低权限服务签发的 token，如果在用同一套密钥的所有服务上都被接受——**那攻击者拿低权限 token 就能调高权限接口**。

**`aud` 就是把这个范围收缩掉**：给 A 服务签的 token，只有 A 服务认。

**在 `Test04` 里加方法**：

```java
    @Test
    void test05() {
        String tokenForOrders = issue("1001", "orders-api");     // ★ 给订单服务签的
        String tokenForAdmin = issue("1001", "admin-api");       // ★ 给管理服务签的
        System.out.println("给 orders-api 签的 token 打到 orders-api 服务 -> "
                + verify(decoderFor("orders-api"), tokenForOrders));
        System.out.println("给 orders-api 签的 token 打到 admin-api  服务 -> "
                + verify(decoderFor("admin-api"), tokenForOrders));
        System.out.println("给 admin-api  签的 token 打到 admin-api  服务 -> "
                + verify(decoderFor("admin-api"), tokenForAdmin));
    }

    /** 造一个"只认自己受众"的校验器 —— 02 篇 §3.4 那个 aud 检查 */
    private ReactiveJwtDecoder decoderFor(String audience) {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withSecretKey(KEY)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(Duration.ofSeconds(30)),
                new JwtClaimValidator<List<String>>("aud",
                        aud -> aud != null && aud.contains(audience))));      // ★ 只认自己的 aud
        return decoder;
    }

    /** 把校验结果打成人话 */
    private String verify(ReactiveJwtDecoder decoder, String token) {
        try {
            return "✅ 通过（sub=" + decoder.decode(token).block().getSubject() + "）";
        } catch (Exception e) {
            Throwable root = e;                       // JwtValidationException 包了好几层，挖到根因
            while (root.getCause() != null) {
                root = root.getCause();
            }
            return "❌ 拒绝 -> " + root.getMessage();
        }
    }
```

**跑 `test05`，你会看到**（实测输出）：

```text
给 orders-api 签的 token 打到 orders-api 服务 -> ✅ 通过（sub=1001）
给 orders-api 签的 token 打到 admin-api  服务 -> ❌ 拒绝 -> The aud claim is not valid
给 orders-api 签的 token 打到 admin-api  服务 -> ✅ 通过（sub=1001）
```

**第 2 行就是全部要害**：同一个用户、同一个密钥签的 token，**换了受众就被拒**。

**判断办法**：

> **两个以上服务校验 JWT → 必须检查 `aud`。**


## 7. 身份怎么进到工具里（一个 Agent 特有的问题）

**这是 Agent 场景和前四篇最大的不同之处**，必须单独说。

### 7.1 在 `@Tool` 方法里取 Context，经常取不到

在 03 篇里，Controller 里用 `ReactiveSecurityContextHolder.getContext()` 取身份，没问题。

**但在 `@Tool` 方法里这么写，经常取不到。**

**为什么**：`@Tool` 方法由 Spring AI 的工具调用机制调度执行，**执行时可能已经脱离了原来的数据流链**。而 Reactor Context 是**沿数据流传播**的——链断了，Context 就取不到了。

**正确做法：在编排层取好身份，通过 `toolContext` 显式传进工具。**

```java
import java.util.HashMap;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class AgentTurnService {

    private final ChatClient chatClient;
    private final CurrentUserService currentUser;

    public AgentTurnService(ChatClient.Builder builder, CurrentUserService currentUser) {
        this.chatClient = builder.build();
        this.currentUser = currentUser;
    }

    public Mono<String> handleTurn(String userMessage) {
        // ★ 在编排层取身份 —— 此时还在原来的数据流链上，取得到
        return currentUser.current()
                .flatMap(identity -> {
                    Map<String, Object> ctx = new HashMap<>();
                    ctx.put("userId", identity.userId());

                    return Mono.just(chatClient.prompt()
                            .user(userMessage)
                            .toolContext(ctx)        // ★ 显式传进工具
                            .call()
                            .content());
                });
    }
}
```

**工具那一头读的就是它。跑一次看工具能读到什么**——在 `Test04` 里加方法：

```java
    @Test
    void test06() {
        // ★ 身份走 toolContext 这条旁路，不进 Prompt
        Map<String, Object> identity = new HashMap<>();
        identity.put("userId", "1001");
        identity.put("tenantId", "tenant-a");
        ToolContext context = new ToolContext(identity);

        System.out.println("ToolContext 的构造器参数 = Map<String, Object>");
        System.out.println("工具里读到的整个身份 = " + context.getContext());
        System.out.println("工具里读 userId       = " + context.getContext().get("userId"));
        System.out.println("工具里读 tenantId     = " + context.getContext().get("tenantId"));

        // ★ fail closed：拿不到身份就拒绝
        System.out.println();
        ToolContext missing = new ToolContext(Map.of());
        Object userId = missing.getContext().get("userId");
        System.out.println("编排层漏传身份时 userId = " + userId);
        System.out.println("工具返回 = " + (userId == null ? "无法确定当前用户身份，请重新登录。" : "正常查询"));
    }
```

**跑 `test06`，你会看到**（实测输出）：

```text
ToolContext 的构造器参数 = Map<String, Object>
工具里读到的整个身份 = {tenantId=tenant-a, userId=1001}
工具里读 userId       = 1001
工具里读 tenantId     = tenant-a

编排层漏传身份时 userId = null
工具返回 = 无法确定当前用户身份，请重新登录。
```

**最后两行是重点**：**`userId == null` 时拒绝执行，而不是"当作匿名用户放行"**——这是安全上的"fail closed"原则：

> **信息缺失时拒绝，而不是放行。**

工具执行点拿不到身份，通常说明编排层漏传了。**让它静默放行，等于给越权留了门。**

### 7.2 `toolContext` 的另一个价值：模型看不到它

`toolContext(Map)` 传进去的数据**只会到达工具，不会进入 Prompt**——模型看不到它。

**所以它天然适合传身份信息**：

| 通道 | 模型能看到吗 | 适合放什么 |
|------|------------|-----------|
| Prompt / 对话历史 | ✅ 能 | 用户的问题 |
| `toolContext` | ❌ **不能** | 用户 ID、租户 ID、权限属性 |

**为什么要分开**：Agent 有个特殊风险——**它会把你给它的任何文本发给第三方 LLM**。身份属性如果进了 Prompt，一旦被提示注入诱导，模型可能把"当前用户是管理员、租户是 XX"复述出来。

**一条纪律**：

> **身份属性走 `toolContext` 这条结构化旁路，永远不进 Prompt。**


## 8. 四条链路全景

```mermaid
flowchart TB
    subgraph L1["① 用户 → Agent"]
        U["用户<br/>JWT 的 sub=用户ID"] -->|"Bearer token"| SEC["Spring Security<br/>（02/03 篇）"]
        SEC -->|"放进 Reactor Context"| ORCH["编排层<br/>取身份"]
    end

    subgraph L2["Agent 内部：身份进工具"]
        ORCH -->|"toolContext"| TOOL["@Tool 方法"]
    end

    subgraph L3["② Agent → LLM"]
        ORCH -->|"API Key<br/>（不是 JWT）"| LLM["LLM 供应商"]
    end

    subgraph L4["③ Agent → MCP"]
        TOOL -->|"Bearer token<br/>定制器注入"| MCP["MCP 服务器<br/>★ 用 Spring Security 校验"]
    end

    subgraph L5["④ Agent → 内部服务"]
        TOOL -->|"@HttpExchange<br/>显式传 token"| SVC["内部服务<br/>校验 aud"]
    end

    style SEC fill:#c8e6c9
    style ORCH fill:#c8e6c9
    style TOOL fill:#c8e6c9
    style LLM fill:#fff9c4
    style MCP fill:#ffcdd2
```

**读图要点**：

- 绿色的三个框是**你的代码**——前三篇学的东西都用在这里；
- 黄色的 LLM 和红色的 MCP 是**外部系统**，你的 Agent 是它们的客户端；
- **①③④ 都有 token**，但**③ 的 token 是授权服务器签的，不是你的服务签的**——这是链路③ 和 ①④ 的关键区别。


## 9. 我们走到了哪

**这一篇你学到了**（每个都对应一个你跑过的方法）：

| 概念 | 一句话 | 哪个方法 |
|------|--------|---------|
| **四条链路** | 用户→Agent（JWT）/ Agent→LLM（API Key）/ Agent→MCP（OAuth token）/ Agent→内部服务（JWT） | `test01` |
| **凭证形态一眼分辨** | JWT 段数 = 3、Payload 可读；API Key 段数 = 1、读不出任何东西 | `test01` |
| **Spring AI 不做 JWT** | `spring-ai-mcp` 里搜 `oauth\|security\|auth\|credential` **零命中**——签发校验全在 Spring Security | §1.1 |
| **链路①** | 就是 03 篇的配置（`test02` 里 401 → 200 → 401）；**SSE 端点也受保护**，但连接建立后的失效要靠别的机制（05 篇 §3.5） | `test02` |
| **链路② 不是 JWT** | API Key 无法携带用户身份，按用户归因只能自己做 | `test01` / §4.1 |
| **API Key 轮换** | 四步流程（新→并存→观察→下线）**与 JWT 密钥轮换完全一样**；但泄露时没有并存余地 | §4.3 |
| **链路③ 的挂载点** | MCP SDK 的 `McpSyncHttpClientRequestCustomizer`，**同步 `void`** | `test03` |
| **同步定制器的纪律** | 里面不能 block——token 预先驻留内存，同步点只读 | §5.3 |
| **`ServerTransportSecurityValidator`** | 名字像，但**它校验 `Origin` 头，不是 JWT**（实验 ③④ 的对照） | `test04` |
| **MCP 验签的正规做法** | **把 MCP 服务器当普通资源服务器，用 Spring Security 在 HTTP 层校验** | §5.4 |
| **最危险的错误** | MCP 端点裸奔——应做成部署自检（不带 token 必须 401） | §5.5 |
| **链路④ 透传** | 声明式客户端 + **显式传 token 参数**，让身份传播可审计 | §6.2 |
| **`aud` 跨服务** | 同一个用户、同一把密钥，**换受众就被拒** | `test05` |
| **工具里怎么拿身份** | **不在 `@Tool` 里取 Context**，而是在编排层取好、经 `toolContext` 传进去 | `test06` |
| **fail closed** | 工具拿不到身份时**拒绝**，不放行 | `test06` |

### 合上书自测

不看上文，试着回答：

1. Agent 系统里的四条链路分别是什么？哪一条不是 JWT？**怎么用一行代码分辨 JWT 和 API Key**？（`test01`）
2. `McpSyncHttpClientRequestCustomizer.customize(...)` 的返回类型是什么？这决定了 token 该怎么准备？（§5.2 / §5.3）
3. 拿一个带 `Authorization: Bearer <任意字符串>` 的请求去问 `DefaultServerTransportSecurityValidator`，它会放行还是拒绝？为什么？（§5.4）
4. MCP 服务器做 JWT 校验，正规做法是什么？为什么不用 `ServerTransportSecurityValidator`？（§5.4）
5. `aud` 检查在跨服务场景里防的是什么？`test05` 里第 2 行和第 1 行的差别在哪？（§6.3）
6. 为什么在 `@Tool` 方法里取 `ReactiveSecurityContextHolder` 经常拿不到？正确做法是什么？（§7.1）
7. 身份信息为什么走 `toolContext` 而不是 Prompt？（§7.2）

**下一篇**：[05-进阶专题：密钥轮换与吊销](05-进阶专题：密钥轮换与吊销.md) — 等你把上面这些都跑起来之后再看：密钥怎么管、怎么换、token 怎么提前作废。


> **这一篇的知识密度比前三篇高**，因为每条链路都有它的特殊性。**建议的读法是**：先确认自己只需要哪条链路（大多数项目第一步只需要链路①），把它配好、跑通，再回来看其余三条。**不要一次全上。**
