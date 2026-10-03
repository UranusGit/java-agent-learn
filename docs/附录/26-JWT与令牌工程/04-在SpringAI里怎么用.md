# 附录 26：JWT 与令牌工程 — 04-在 Spring AI 里怎么用

> **定位**：前三篇你已经会签发、校验，也把 JWT 接进了一个 Spring Boot 应用。这一篇回答最后一件事：**这些用在一个 Agent 系统里，分别落在哪些地方？**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]、[01-第一次签发token]、[02-第一次校验token]、[03-接进SpringBoot项目]。**这一篇不再讲 JWT 本身**，只讲它在 Agent 场景里的位置。如果前面哪篇没读，这里会有看不懂的地方。
>
> **API 口径**：Spring Security 7.1.0 + Spring AI 2.0.0 + MCP Java SDK 2.0.0（本地 jar `javap` 实证）、Java 21 + WebFlux。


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
| **① 用户 → Agent** | 人 | **JWT** | 你的服务或外部 IdP | **你的 Spring Security** | §2 |
| **② Agent → LLM** | 机器 | **API Key**（通常不是 JWT） | 供应商控制台 | 供应商 | §3 |
| **③ Agent → MCP 工具** | 机器 / 用户委托 | **OAuth token** | 授权服务器 | MCP 服务器 | §4 |
| **④ Agent → 内部服务** | 机器 / 用户委托 | **JWT** | 你的服务 | 被调服务 | §5 |

**注意第 ② 条——它不是 JWT。** 这一点很重要，很多人以为"到处都是 JWT"，其实调 LLM 用的是 API Key。这一篇会讲清它的差别。

### 1.1 一个必须先知道的实证结论

**Spring AI 自己不签发也不校验 JWT。**

我对 `spring-ai-mcp-2.0.0.jar` 全包搜索 `oauth` / `security` / `auth` / `credential` 这几个关键词——**零命中**。它的包结构只有 `aot/` 和 `customizer/` 两个。

**这意味着**：

> **JWT 的签发与校验全部由 Spring Security 承担**（就是前四篇讲的那套）。Spring AI 只在"**需要带着凭证出去调别的服务**"时提供挂载点。

**这个分工决定了本篇的结构**：认证基础设施看前四篇，本篇只看"在 Agent 里挂在哪"。


## 2. 链路①：用户 → Agent

**这条链路和 03 篇讲的一模一样，没有任何特殊之处。**

Agent 服务的 Controller 和普通 WebFlux 应用的 Controller 受到同样的保护——**Agent 不需要特殊的安全机制**。

### 2.1 配置直接复用 03 篇

03 篇的 `JwtConfig` 和 `SecurityConfig` **原样适用**。只有三个 Agent 场景特有的注意点：

```java
.authorizeExchange(exchanges -> exchanges
        .pathMatchers("/auth/token", "/actuator/health").permitAll()
        // ★ 注意点一：SSE 流式端点也是受保护端点
        .pathMatchers("/api/chat/stream").authenticated()
        .pathMatchers("/admin/**").hasRole("ADMIN")
        .anyExchange().authenticated())
```

**注意点一：SSE 流式端点也要认证。**

`/api/chat/stream` 返回的是一个持续不断的流（SSE），但**认证发生在请求建立的那一刻**——安全链在流开始之前就跑完了。所以它照样要写进授权规则里。

**但这里有一个 Agent 特有的麻烦**：连接建立后可能活几小时。**如果用户在连接存活期间被登出，这条流不会自动断**——它已经不发起新请求了，安全链管不到它。这是 05 篇要讲的问题，这里先记住这个现象。

**注意点二**：如果这个 Agent 同时对外暴露 MCP 端点（§4.4 会讲），那些端点**必须**要认证。

**注意点三**：`/actuator/health` 放行，但 **`/actuator/**` 的其余部分不要放行**——Agent 的 actuator 会暴露工具清单、会话数这类信息。


## 3. 链路②：Agent → LLM 供应商

### 3.1 它不是 JWT，而是 API Key

调 OpenAI / DeepSeek 这类供应商，用的是**平台 API Key**——一个长期不变的字符串。**它不是 JWT**，结构上就是个不透明的令牌。

**两者最关键的差别**：

| | API Key | JWT（前四篇的） |
|---|---------|----------------|
| 结构 | 不透明字符串 | 三段式，含 claims |
| **能否携带用户身份** | ❌ **不能**，只代表"你的应用" | ✅ claims 里有 `sub` |
| 有效期 | 长期（手动换） | 短期（分钟级） |
| 吊销 | 供应商控制台手动删 | 支持名单 / 自然过期 |
| **归因能力** | 只到"哪个 Key" | 到"哪个用户/会话" |

**这张表里最重要的是"能否携带用户身份"那一行**，它有一个直接推论：

> **用 API Key 调 LLM，无法告诉供应商"这次调用是哪个终端用户发起的"。**

API Key 只代表"你的应用"。所以——

**想按用户归因成本，只能在你自己的这层做**：调 LLM 时打上 `userId` 标签，记进你自己的指标或审计日志。**供应商那边看到的永远是同一个 Key。**

### 3.2 怎么配

```yaml
spring:
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}       # ★ 环境变量注入，绝不写明文
      base-url: ${OPENAI_BASE_URL:https://api.openai.com}
```

**`${OPENAI_API_KEY}` 不写默认值**——理由同 03 篇 §3.1：**缺配置就启动失败，比带着空 Key 静默运行好。**

### 3.3 一个值得单独说的点：API Key 的轮换

**API Key 也需要轮换，而且流程和 01/05 篇讲的密钥轮换完全一样**：

```mermaid
flowchart LR
    A["① 在控制台生成新 Key"] --> B["② 新旧并存<br/>（配置里两个都可用）"]
    B --> C["③ 观察一段时间<br/>确认新 Key 正常"]
    C --> D["④ 旧 Key 下线"]

    style A fill:#e3f2fd
    style D fill:#c8e6c9
```

**这个流程模型是通用的**——不只是 API Key，也不只是 JWT 密钥，**所有长期凭证的轮换都是这四步**。所以 05 篇讲的那套轮换方法论，你以后遇到任何"密钥怎么换"的问题都能套用。

**一个和 JWT 密钥不同的地方**：API Key 一旦确认泄露，**没有"新旧并存"的余地**——必须立即吊销。因为泄露的 Key 和你自己用的 Key 是同一个，**你无法区分"我方调用"和"攻击者调用"**。

### 3.4 一条必须提的架构建议

**Agent 系统的 LLM 调用成本可能非常高**（尤其是长上下文、多轮 Agent 循环）。

**所以：一定要在供应商侧或自建网关侧设预算硬上限。**

这不是安全功能，是**财务护栏**。但它和本篇主题有一个直接关联：

> **API Key 泄露的后果不只是"别人用你的额度"——而是"账单上不封顶"。**

设了预算上限，最坏的损失就是那个上限；没设，就是一个无界风险。**这也是为什么 API Key 的保管等级应该和 JWT 密钥一样高。**


## 4. 链路③：Agent → MCP 工具（本篇重点）

**这条链路是 Spring AI 2.0 里唯一有真实"签发与验签"挂载点的地方**，也就是前四篇的技术真正落地之处。

### 4.1 先认识 MCP

> **术语前缀**：`MCP`（Model Context Protocol）= 一套协议，让 Agent 能调用"外部的工具服务器"。比如一个 MCP 服务器提供"查数据库"工具，你的 Agent 通过 MCP 协议调用它。

MCP 规范把授权方案定为 **OAuth 2.1**——**MCP 服务器扮演"资源服务器"的角色**（这个概念在 03 篇 §2 的依赖名里出现过），客户端用 Bearer token 访问。

**所以链路③ 的形态是**：

```text
Agent（MCP 客户端） ──带 Bearer token──> MCP 服务器（资源服务器）
```

**前四篇讲的"怎么签、怎么验"，在这里全部用得上**——只是签发的可能是授权服务器（不是你的 Agent），校验的是 MCP 服务器。

### 4.2 客户端侧：把 token 放进请求头

**挂载点在 MCP Java SDK 2.0.0**，不在 Spring AI（§1.1 的实证结论）。SDK 提供了一个"请求定制器"让你给每个 MCP 请求加东西（`javap` 实证）：

```text
// ★ javap 实证（mcp-core-2.0.0.jar）
interface McpSyncHttpClientRequestCustomizer {
    void customize(java.net.http.HttpRequest.Builder builder, String method,
                   java.net.URI uri, String body, McpTransportContext context);
}
```

**注意它的返回类型是 `void`——而且方法是同步的。** 这一点极其重要，见 §4.3。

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

这一段做的事，本质就是 **02 篇 §2.1 那个 `Authorization: Bearer xxx` 头的注入**——只不过现在由 SDK 在每个 MCP 请求上自动调用。

### 4.3 一个必须避开的坑：定制器里不能做异步操作

**这是本节最容易踩的地方。**

`customize(...)` 的签名是 **同步的、返回 `void`**（`javap` 实证）。它跑在请求线程上，**所以里面不能做这些事**：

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

### 4.4 服务端侧：MCP 服务器怎么验签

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

**看最后一行——它的默认实现校验的是 `Origin` 头。**

> **`Origin` 校验是"浏览器跨域防护"，不是 JWT 校验。** MCP SDK **没有内置 JWT 校验**。

**那 JWT 校验该放哪？**

**答案：把 MCP 服务器当成一个普通的受保护 HTTP 服务，用 Spring Security 在 HTTP 层校验。** 也就是 03 篇的配置，**一字不改**：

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

### 4.5 最危险的配置错误：MCP 端点裸奔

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


## 5. 链路④：Agent → 内部服务

Agent 调用自己的其他模块，或调用下游微服务时，需要携带身份。

### 5.1 两种身份，怎么选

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

### 5.2 怎么透传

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

### 5.3 一个容易被忽略的检查：受众

02 篇 §3.4 讲过 `aud`（受众）检查。**跨服务场景下它是最关键的防线。**

为什么？回想 02 篇 §3.1 那个攻击场景：

> 一条低权限服务签发的 token，如果在用同一套密钥的所有服务上都被接受——**那攻击者拿低权限 token 就能调高权限接口**。

**`aud` 就是把这个范围收缩掉**：给 A 服务签的 token，只有 A 服务认。

**判断办法**：

> **两个以上服务校验 JWT → 必须检查 `aud`。**


## 6. 四条链路全景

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

### 6.1 一个 Agent 特有的问题：工具里怎么拿身份

**这是 Agent 场景和前四篇最大的不同之处**，必须单独说。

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

```java
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;

@Component
public class SecuredTools {

    /** 工具从 ToolContext 读身份，不从 Reactor Context 读 */
    @Tool(description = "查询当前用户的订单")
    public String queryMyOrders(ToolContext context) {
        String userId = (String) context.getContext().get("userId");
        if (userId == null) {
            return "无法确定当前用户身份，请重新登录。";     // ★ 身份缺失就拒绝
        }
        return orderService.query(userId);
    }
}
```

**`userId == null` 时拒绝执行，而不是"当作匿名用户放行"**——这是安全上的"fail closed"原则：

> **信息缺失时拒绝，而不是放行。**

工具执行点拿不到身份，通常说明编排层漏传了。**让它静默放行，等于给越权留了门。**

### 6.2 `toolContext` 的另一个价值：模型看不到它

`toolContext(Map)` 传进去的数据**只会到达工具，不会进入 Prompt**——模型看不到它。

**所以它天然适合传身份信息**：

| 通道 | 模型能看到吗 | 适合放什么 |
|------|------------|-----------|
| Prompt / 对话历史 | ✅ 能 | 用户的问题 |
| `toolContext` | ❌ **不能** | 用户 ID、租户 ID、权限属性 |

**为什么要分开**：Agent 有个特殊风险——**它会把你给它的任何文本发给第三方 LLM**。身份属性如果进了 Prompt，一旦被提示注入诱导，模型可能把"当前用户是管理员、租户是 XX"复述出来。

**一条纪律**：

> **身份属性走 `toolContext` 这条结构化旁路，永远不进 Prompt。**


## 7. 我们走到了哪

**这一篇你学到了**：

| 概念 | 一句话 |
|------|--------|
| **四条链路** | 用户→Agent（JWT）/ Agent→LLM（API Key）/ Agent→MCP（OAuth token）/ Agent→内部服务（JWT） |
| **Spring AI 不做 JWT** | `spring-ai-mcp` 里搜 `oauth\|security\|auth\|credential` **零命中**——签发校验全在 Spring Security |
| **链路①** | 就是 03 篇的配置；**SSE 端点也受保护**，但连接建立后的失效要靠别的机制（05 篇） |
| **链路② 不是 JWT** | API Key 无法携带用户身份，按用户归因只能自己做 |
| **API Key 轮换** | 四步流程（新→并存→观察→下线）**与 JWT 密钥轮换完全一样**；但泄露时没有并存余地 |
| **链路③ 的挂载点** | MCP SDK 的 `McpSyncHttpClientRequestCustomizer`，**同步 `void`** |
| **同步定制器的纪律** | 里面不能 block——token 预先驻留内存，同步点只读 |
| **`ServerTransportSecurityValidator`** | 名字像，但**它校验 `Origin` 头，不是 JWT** |
| **MCP 验签的正规做法** | **把 MCP 服务器当普通资源服务器，用 Spring Security 在 HTTP 层校验** |
| **最危险的错误** | MCP 端点裸奔——应做成部署自检（不带 token 必须 401） |
| **链路④ 透传** | 声明式客户端 + **显式传 token 参数**，让身份传播可审计 |
| **工具里怎么拿身份** | **不在 `@Tool` 里取 Context**，而是在编排层取好、经 `toolContext` 传进去 |
| **fail closed** | 工具拿不到身份时**拒绝**，不放行 |

### 三个确认问题

不看上文，试着回答：

1. Agent 系统里的四条链路分别是什么？哪一条不是 JWT？（§1）
2. `McpSyncHttpClientRequestCustomizer.customize(...)` 的返回类型是什么？这决定了 token 该怎么准备？（§4.3）
3. MCP 服务器做 JWT 校验，正规做法是什么？为什么不用 `ServerTransportSecurityValidator`？（§4.4）
4. 为什么在 `@Tool` 方法里取 `ReactiveSecurityContextHolder` 经常拿不到？正确做法是什么？（§6.1）
5. 身份信息为什么走 `toolContext` 而不是 Prompt？（§6.2）

**下一篇**：[05-进阶专题：密钥、轮换与吊销](05-进阶专题：密钥轮换与吊销.md) — 等你把上面这些都跑起来之后再看：密钥怎么管、怎么换、token 怎么提前作废。


> **这一篇的知识密度比前三篇高**，因为每条链路都有它的特殊性。**建议的读法是**：先确认自己只需要哪条链路（大多数项目第一步只需要链路①），把它配好、跑通，再回来看其余三条。**不要一次全上。**
