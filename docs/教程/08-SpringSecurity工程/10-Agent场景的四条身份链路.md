# 教程 08-SpringSecurity工程：Spring Security 工程 — 10-Agent场景的四条身份链路

> **定位**：00-09 篇讲的是**标准 Web 应用**里的安全。这一篇落地到这个体系的目标场景：**Agent 系统**。Agent 和普通 Web 应用的根本差别是——**它不只是"被访问的服务"，它自己也是一个调用方**。
>
> **本篇解决的实际问题**：① Agent 系统里有几条独立的身份链路？② 每条用什么凭证？③ 那条"凭证绝对不能进 LLM 上下文"的铁律，为什么？④ Agent 代表用户行事时，下游该看到谁？
>
> **前置**：全系列 + [教程 12-Agent安全深度/05-Agent机器身份与OAuth]（机器身份的理论侧）。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 点 `@Test` 左侧绿三角；或 `mvn test -Dtest='test.test00.test.Test11#test01'` |
> | **看输出** | 各链路的凭证形态、是否泄露进上下文 |
> | **API 口径** | Spring Security 7.1.0 + Spring AI 2.0.0 + Java 21（本地 jar `javap` 实证） |
> | **本篇实验数** | 7 个 `@Test` |
> | **专注时长** | 约 28 分钟 |


## 1. 四条链路，不是一个

### 1.1 全景

**普通 Web 应用**调用链上只有一个身份问题：**"这个用户是谁"**。

**Agent 系统**把这条链拆成了四段：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    U["用户"] -->|"① 进站"| A["Agent 服务"]
    A -->|"② 出站"| L["LLM 供应商"]
    A -->|"③ 出站"| M["MCP 工具"]
    A -->|"④ 出站"| S["内部服务"]

    style A fill:#ffe0b2
```

**四条链路，四种凭证，三个不同的问题**：

| 链路 | 谁调用 | 凭证 | 关键问题 |
|------|-------|------|---------|
| **① 用户 → Agent** | 人 | **JWT**（04-08 篇那套） | 用户身份怎么传进来 |
| **② Agent → LLM** | Agent | **API Key** | **它不是 JWT**（§3） |
| **③ Agent → MCP** | Agent | **OAuth token** | 怎么放进请求、**不能异步**（§4） |
| **④ Agent → 内部服务** | Agent | 服务身份（透传或换发） | **代表谁**（§5） |

**为什么这四条要分开设计？**

因为**它们回答的是不同的问题**：

- ① 回答"**这个请求是谁发起的**"
- ②③④ 回答"**这个请求是哪个程序以什么权限执行的**"

**这两个问题必须分开**——**把它们混为一谈，是 Agent 身份设计中最常见也最昂贵的错误**（[教程 12-Agent安全深度/05-Agent机器身份与OAuth §1.1] 的原话）。

**一个具体的失败模式**：如果 Agent 用"用户的 token"去调 LLM 供应商——**供应商那边看到的是"某个用户"，而实际上是你的 Agent 在用你的 API Key 计费**。**归因全错**。

### 1.2 四条链路的身份方向

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph IN["进站（认证别人的凭证）"]
        I1["① 用户 JWT<br/>你验证它"]
    end
    subgraph OUT["出站（出示自己的凭证）"]
        O1["② LLM API Key<br/>你出示"]
        O2["③ MCP OAuth token<br/>你出示"]
        O3["④ 内部服务身份<br/>你出示"]
    end

    style IN fill:#c8e6c9
    style OUT fill:#bbdefb
```

**进站是"验"、出站是"出示"**——**这是两套完全不同的代码路径**，**很容易在实现时搞混**。

**一个常见的实现错误**：**把进站的 token 直接拿去出站用**（"用户传了什么 token，我就拿它去调下游"）。

**这看起来"省事"，但它是错的**：

| 问题 | 说明 |
|------|------|
| **权限放大** | 用户的 token 可能有很宽的 scope——**Agent 拿它去调下游 = 用用户的全部权限** |
| **受众不对** | 用户的 token 的 `aud` 是**你的 Agent**，不是下游服务——**下游校验 `aud` 就该拒绝**（04 篇 §4.4） |
| **生命周期不对** | 用户的 token 会过期——**后台任务/长任务可能中途失效** |

**正确做法**：**出站用"Agent 自己的身份"**（或"换发过的、受限的委托 token"）——**这是 §5 的主题**。

> **一问自查**：Agent 系统里有几条身份链路？为什么"进站"和"出站"必须分开设计？（答不上 → 回看 §1.1：**它们回答不同的问题**——"谁发起的" vs "哪个程序执行的"）


## 2. 链路①：用户 → Agent

### 2.1 就是 04-08 篇那套

**这一条链路没有新东西**——**它就是 04-08 篇讲的 JWT 认证**：

```java
.oauth2ResourceServer(oauth2 -> oauth2
        .jwt(jwt -> jwt.jwtDecoder(jwtDecoder).jwtAuthenticationConverter(new RolesConverter())))
.authorizeExchange(ex -> ex
        .pathMatchers("/auth/token").permitAll()
        .pathMatchers("/agent/**").authenticated()
        .anyExchange().denyAll())
```

**但 Agent 场景有三个额外的注意点**（§2.2-§2.4）。

### 2.2 注意点一：流式接口的认证时机

**Agent 的接口大量是流式的**（SSE）。**流式接口有一个认证上的特殊问题**：

| 阶段 | 何时 | 认证状态 |
|------|------|---------|
| **建连** | `POST /agent/chat` 发起 | ✅ 认证 + 授权都执行 |
| **流传输** | 连接保持，逐帧推送 | ⚠️ **不再重新认证** |

**这带来的问题**（05 篇 §4.5 讲过同样的缺口）：

> **一条已经建立的 SSE 连接，在 token 过期或被吊销之后，依然在推送数据。**

**为什么这是问题？** 因为**长任务可能跑很久**（几分钟到几十分钟），**而 access token 可能只有 15 分钟**。

**三种处理方式**：

| 做法 | 说明 | 代价 |
|------|------|------|
| **建连时认证，之后不管** | 最简单 | **token 过期后仍能收数据**——适合短任务 |
| **每帧检查 `exp`** | 每个数据帧前检查 token 是否过期 | 实现简单，**但有延迟（不是"立刻"）** |
| **周期复查 + 主动断开** | 每隔 N 分钟重新校验，失效则关闭连接 | ✅ **最完整**——和 05 篇 §4.5 一致 |

**推荐**：**建连时严格认证 + 长任务用"周期复查"**。

**"建连时"这个时机很重要**——**它是唯一能干净地做认证的时刻**（那时候请求头还在）。**流开始之后就没有"请求"了**——**这就是为什么"流式接口的认证窗口在开头"**。

### 2.3 注意点二：请求上下文怎么传到工具里

**Agent 的一个特有难题**：**工具执行点（`@Tool` 方法）需要知道"当前是谁在调用"**。

**但 `@Tool` 方法不是 HTTP 端点**——**它由 LLM 决定何时调用**，**执行发生在 Agent 内部的一条异步链上**。

**`SecurityContextHolder` 在这里不可用**（WebFlux，08 篇 §3.3）。**`ReactiveSecurityContextHolder` 也可能取不到**——**因为工具执行可能发生在"脱离了原始请求链"的地方**。

**解法：显式传递**（Spring AI 的 `ToolContext`）：

```java
// ★ 在调用 ChatClient 时，把身份放进 toolContext
//   签名（javap 实证，spring-ai-client-chat-2.0.0）：
//     ChatClientRequestSpec toolContext(Map<String, Object>)
callResponse = chatClient.prompt()
        .user(question)
        .toolContext(Map.of("identity", currentUser))     // ★ 身份从这里进去
        .call();
```

**工具方法这一侧怎么拿到它**（`javap` 实证，`spring-ai-model-2.0.0` 的 `MethodToolCallback` 会把 `ToolContext` 注入进方法参数）：

```java
@Tool(description = "查询当前用户的订单")
public String myOrders(ToolContext context) {          // ★ 框架自动注入，不用你手动传
    UserIdentity me = (UserIdentity) context.getContext().get("identity");
    // ★ 身份来自 toolContext —— 模型看不到它，也没法伪造
    return orderService.ordersOf(me.userId());
}
```

**两个签名都是实测过的，可以直接抄**：

```text
// org.springframework.ai.chat.model.ToolContext（spring-ai-model-2.0.0）
public final class ToolContext {
    public ToolContext(Map<String, Object> context);
    public Map<String, Object> getContext();
}

// org.springframework.ai.tool.ToolCallback
public default String call(String, ToolContext);
```

> **为什么要给工具方法加一个 `ToolContext` 参数？** 因为这是**唯一"模型碰不到"的传递通道**——它走的是 Java 方法调用的参数，**不是 Prompt、不是工具参数 schema**。模型能看见工具的参数说明，**但它看不见 `ToolContext` 里的东西**（§2.4 的主题）。

**`toolContext` 的两个特点**：

| 特点 | 说明 |
|------|------|
| **显式传递** | 它跟着调用走——**不依赖任何隐式机制** |
| **模型看不到它** | **这是关键**——见 §2.4 |

### 2.4 注意点三（最重要）：凭证绝不能进 LLM 上下文

**这是本篇最重要的一条铁律。**

**问题**：Agent 需要调用下游（MCP 工具、内部服务），**需要凭证**。**这个凭证放哪？**

**❌ 灾难做法：放进 Prompt 或工具描述里。**

```java
// ⚠️ 绝对禁止
String prompt = "你是一个助手。调用下游 API 时请带上这个 token: " + userToken;
```

**为什么是灾难？** 四个理由：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    T["凭证放进 Prompt"] --> R1["① LLM 供应商能看到它<br/>（你的用户凭证泄露给第三方）"]
    T --> R2["② 可能被写进对话历史<br/>（存库/回放时泄露）"]
    T --> R3["③ 可能被模型复述出来<br/>（用户问'你的 token 是什么'）"]
    T --> R4["④ Prompt 注入可诱导它泄露<br/>（教程 12-Agent安全深度/00-Prompt注入分类与案例）"]

    style R1 fill:#ffcdd2
    style R3 fill:#ffcdd2
    style R4 fill:#ffcdd2
```

**四个理由都很致命**：

| # | 风险 | 说明 |
|---|------|------|
| **①** | **泄露给 LLM 供应商** | 你的用户的凭证**发到了第三方**——这是**隐私事故** |
| **②** | **进对话历史** | 历史要存库（会话记忆）——**数据库里躺着凭证** |
| **③** | **模型可能复述** | **模型看到的每个字都可能被它说出来**——你没法控制 |
| **④** | **Prompt 注入** | 攻击者构造输入，诱导模型把凭证吐出来 |

**第 ③ 条最容易被低估**：**很多人以为"模型不会主动说"**——**但你不能依赖模型的"自觉"**。**凡是进了上下文的，就可能出来。**

**正确做法**：

> **凭证在"最后一跳"注入——紧挨着实际发请求的那一行代码。**

**文件路径**：`src/main/java/test/test26/agent/DownstreamClientConfig.java`

```java
package test.test00.agent;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 出站 HTTP 客户端 —— 凭证只在这里出现。
 *
 * ★ 这是本篇 §2.4 那条铁律的代码落点：
 *   凭证在"最后一跳"注入 —— 紧挨着真正发请求的那一行。
 *   它不经过 Prompt、不经过工具参数、不经过模型 —— 模型从来看不到它。
 */
@Configuration
public class DownstreamClientConfig {

    /** 学习态：从"安全存储"取凭证的接口；真实项目里可以是 KMS / Vault / 内存缓存 */
    private final TokenStore tokenStore;

    public DownstreamClientConfig(TokenStore tokenStore) {
        this.tokenStore = tokenStore;
    }

    @Bean
    public WebClient downstreamClient(WebClient.Builder builder) {
        return builder
                .baseUrl("https://downstream.internal")
                // ★ 凭证只在 filter 里、只在这一行出现
                .filter((request, next) -> tokenStore.currentToken()
                        .flatMap(token -> next.exchange(ClientRequest.from(request)
                                // ★ 真实项目里 token 从安全存储取，绝不从参数传进来
                                .header("Authorization", "Bearer " + token)
                                .build())))
                .build();
    }
}
```

**签名都是 `javap` 实证过的**（`spring-webflux-7.0.8`）：

```text
// WebClient.Builder
public abstract WebClient.Builder filter(ExchangeFilterFunction);
public abstract WebClient build();

// ExchangeFilterFunction
public abstract Mono<ClientResponse> filter(ClientRequest, ExchangeFunction);

// ClientRequest
public static ClientRequest.Builder from(ClientRequest);
```

**关键点**：**这个 `filter` 在 HTTP 客户端层**——**LLM 从头到尾看不到 `token` 这个变量**。

**关键点**：**这个 `filter` 在 HTTP 客户端层**——**LLM 从头到尾看不到 `token` 这个变量**。

**判据一句话**：

> **问自己："这个凭证会出现在发给 LLM 的任何字节里吗？"**
> **包括：System Prompt、工具描述、工具参数、工具返回值、对话历史。**
> **任何一处出现就是错的。**

**注意"工具返回值"也在内**——**如果工具把 token 作为结果返回，它就进了上下文**。**这和"工具参数"一样危险**。

> **一问自查**：凭证为什么绝不能放进 Prompt？举个具体的泄露路径。（答不上 → 回看 §2.4 的四个理由：**供应商可见 / 进历史 / 模型可能复述 / 注入诱导**）


## 3. 链路②：Agent → LLM 供应商

### 3.1 它不是 JWT

**这一条链路最容易被想当然**——**很多人以为"都是 token，那就都用 JWT"**。

**实际上 LLM 供应商用的是 API Key**：

| | JWT | LLM API Key |
|---|---|---|
| 形态 | 三段式（`xxx.yyy.zzz`） | **一串不透明字符串**（`sk-xxx`） |
| 有 `exp` 吗 | ✅ 内嵌过期时间 | ❌ **通常没有**（或很长） |
| 有 `iss`/`aud` 吗 | ✅ | ❌ |
| 能自校验吗 | ✅ 验签 | ❌ **只能给供应商验证** |
| 撤销 | 靠 `exp` + 吊销名单 | **靠供应商后台手动删** |

**这是一个根本差别**：

> **API Key 是"预共享密钥"——它不携带信息、不能自校验、你无法提前知道它是否失效。**
> **只有发出去、被拒绝的那一刻，你才知道它坏了。**

**这对架构的影响**（§3.3）。

### 3.2 怎么配

**在 Spring AI 里，API Key 走配置**：

```yaml
spring:
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}           # ★ 环境变量，绝不写进配置文件
      base-url: ${OPENAI_BASE_URL:https://api.openai.com}
```

**`${OPENAI_API_KEY}` 不带默认值**——**和 04 篇 §2.4 的密钥纪律一致**：**缺了就启动失败，而不是静默用空字符串**。

**为什么 API Key 更要严格？** 因为**它通常没有过期时间**——**泄露一次，长期有效**。

| 凭证 | 泄露后的可用期 |
|------|--------------|
| JWT（15 分钟 TTL） | **15 分钟** |
| **API Key（无 `exp`）** | **直到有人手动删掉它** |

**这就是为什么 API Key 的轮换比 JWT 更紧迫**（§3.3）。

### 3.3 一个值得单独说的点：API Key 的轮换

**API Key 没有 `exp`** → **不能靠"等它过期"来淘汰** → **轮换必须"双活"**。

**双活轮换**（这是 API Key 特有的做法）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P1["阶段一<br/>生成新 Key<br/>供应商后台两个都有效"] -->|"新钥双活"| P2["阶段二<br/>切流量的默认 Key<br/>到新的那个"]
    P2 -->|"默认已切新"| P3["阶段三<br/>观察期<br/>确认没有流量还在用旧的"]
    P3 -->|"旧钥零流量"| P4["阶段四<br/>删除旧 Key"]

    style P2 fill:#c8e6c9
    style P4 fill:#bbdefb
```

**和 05 篇 §2.4 的密钥轮换对比**：

| | JWT 密钥轮换 | API Key 轮换 |
|---|---|---|
| **新旧并存** | 校验方同时接受（你控制） | **供应商后台两个都启用**（**供应商控制**） |
| **怎么知道"旧的不再被用"** | **等 `exp` 过期（时间到了必然没有）** | ⚠️ **靠观察——没法确定** |
| **删除时机** | 确定（等最长 TTL） | **靠观测 + 保守等待** |

**第二行是关键差别**：

> **JWT 的轮换有"确定的安全收尾"——等 `exp` 过去就行。**
> **API Key 的轮换没有——你只能"观察一段时间，觉得没人用了，然后删"**。
>
> **这是"有内嵌元数据的凭证"和"不透明凭证"的根本差别。**

**实践建议**：**观察期要足够长**（覆盖所有可能的调用路径，包括**很少触发的定时任务/灾备流程**）——**因为那些冷路径最容易被忘掉，然后在你删 Key 的那天才炸**。

### 3.4 一条必须提的架构建议

**如果你的系统需要频繁调 LLM**，不要**在每个服务里各配一个 API Key**。

**建议：收敛到一处**（一个 LLM 网关）。

| 做法 | 问题 |
|------|------|
| 每个服务自己配 Key | **Key 散落各处**——轮换要改 N 个地方；**计费无法归因**；**限流无法统一** |
| **统一网关** | ✅ **Key 只在一处**；**能做成本归因**（按租户/按服务计量）；**能统一限流** |

**这正是项目 05 的"LLM 网关"存在的理由**——**它是一个横切关注点的收敛点**。

**判据**：**如果一个资源需要"统一限流/统一计量/统一轮换"，它就值得有一个网关。**

> **一问自查**：API Key 的轮换和 JWT 密钥轮换最大的差别是什么？（答不上 → 回看 §3.3 第二行：**JWT 能靠 `exp` 确定何时可以删旧密钥；API Key 只能靠观察，没有确定的安全收尾**）


## 4. 链路③：Agent → MCP 工具

### 4.1 先认识 MCP

**MCP**（Model Context Protocol）= **一个让 LLM 应用连接外部工具/数据源的协议**。

**它解决什么问题**：**M 个 LLM 应用 × N 个工具** 的集成爆炸问题——**有了标准协议，就变成 M + N**。

| | 没有 MCP | 有 MCP |
|---|---|---|
| 集成方式 | 每个应用为每个工具写适配 | **都按 MCP 协议说** |
| 复杂度 | **M × N** | **M + N** |

**它是本篇链路③的载体**——**Agent 通过 MCP 协议调用外部工具服务器**。

**"MCP 服务器"** 就是提供工具的一方（GitHub、Jira、数据库……）。

### 4.2 客户端侧：把 token 放进请求头

**Agent 是 MCP 客户端**——**它需要在调 MCP 服务器时带上 OAuth token**。

**MCP 的凭证怎么配**（走传输层的请求定制器）：

```java
// MCP 客户端的传输层请求定制器（io.modelcontextprotocol.sdk:mcp-core 2.0.0，javap 实证 2026-10）
//   每次发请求前把 Authorization 头加上——凭证只出现在传输层这一处
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;

McpSyncHttpClientRequestCustomizer customizer =
        (builder, method, uri, body, context) ->
                builder.header("Authorization", "Bearer " + tokenFromCache());
```

> **实证口径（2026-10-14 修订）**：本机 Maven 仓库**已有** MCP SDK（`io.modelcontextprotocol.sdk` 三 jar：`mcp-core`/`mcp`/`mcp-json-jackson3`），上述接口为 `javap` 实证真实签名（`customize` 为同步 void，参数含 `HttpRequest.Builder`/method/uri/body/`McpTransportContext`）。**完整实证与挂接方法（`HttpClientStreamableHttpTransport.Builder`、401 错误处理器）见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth §4.3-§4.4]**。

**为什么在"传输层"而不是"业务层"？** **因为这样凭证只在一个地方出现**（和 §2.4 的原则一致）：**LLM 看不到它，业务代码也不用管它**。

### 4.3 一个必须避开的坑：定制器里不能做异步操作

**这是本篇第二个实测踩到的坑**——**而且它的表现极其难查**。

**问题**：MCP 客户端的"请求定制器"接口**是同步的**（`javap` 实证，MCP SDK）：

```text
// javap 实证（mcp-core 2.0.0，io.modelcontextprotocol.client.transport.customizer）
void customize(java.net.http.HttpRequest.Builder builder, String method,
               java.net.URI uri, String body, McpTransportContext context);
               // ★ 同步 void —— 没有返回值
```

**注意它是 `void`**——**没有返回值，也没有 `Mono`**。**这意味着它必须"立刻完成"。**

**为什么这是个坑？**

**因为"取 token"通常是一个异步操作**——**从 Redis 取、从令牌端点刷新**。**如果你在定制器里做异步操作**：

```java
// ⚠️ 危险（概念代码 —— 方法名随 SDK 变，但"同步接口里 .subscribe()"这个错法不变）
public void customize(Request request) {
    tokenService.getToken()      // 返回 Mono<String>
            .subscribe(t -> request.header("Authorization", "Bearer " + t));
    // ❌ subscribe() 是异步的 —— 它立刻返回，此时 header 还没加上！
    //    定制器已经结束，请求已经发出去了
}
```

> **这个错法在 Spring 里到处都能犯**，不限于 MCP。**只要接口是同步的（返回 `void`），就不能在里面 `.subscribe()` 一个异步结果然后指望它完成**。不信你看下面这个纯 WebClient 的等价错误——**它的 API 是实证过的**：
>
> ```java
> // ⚠️ 同一个错误，只是换了 WebClient 的地盘
> .filter((request, next) -> {
>     tokenStore.currentToken().subscribe(t -> { /* 想往 header 里塞 t */ });
>     return next.exchange(request);      // ❌ 这里就发出去了，t 还没到
> })
> ```
>
> **正解是把整条链写成 `flatMap`**（§2.4 那个 `DownstreamClientConfig` 就是这么写的），**而不是"订阅一个、再往下走"**。

**症状**：**请求发出去了，但 `Authorization` 头是空的**——**500 或 401，而且时间上"有时对有时错"**（取决于异步任务何时完成）。

**为什么"有时对有时错"？** 因为**这是一场竞态**——如果 `subscribe` 的回调碰巧在请求发出前跑完了，它就"对了"；否则就错。**这类 bug 极其难复现。**

**正确做法**：

| 做法 | 说明 |
|------|------|
| **用缓存好的 token**（同步可读） | 在定制器外**提前刷新好**，定制器里只做"从内存读" |
| **用阻塞式获取** | ⚠️ **但要确认不在 EventLoop 上**（CLAUDE.md WebFlux 铁律）——**风险高** |
| ✅ **推荐：预取 + 缓存** | 在请求之前把 token 准备好放内存——**定制器里同步读** |

**推荐做法（"预取 + 缓存"）**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["① 请求前<br/>（异步）刷新 token<br/>存入内存"] --> B["② 定制器里<br/>（同步）从内存读"]
    B --> C["③ 加进请求头"]

    style A fill:#c8e6c9
    style B fill:#c8e6c9
```

**判据一句话**：

> **同步接口里绝不能做异步操作——`subscribe()` 不会"等它完成"，它只是"安排它开始"。**

**这条规律在 WebFlux 里普遍成立**——**凡是你看到"必须立刻返回结果"的接口，就不要在里面发起异步操作再指望它完成**。

### 4.4 服务端侧：MCP 服务器怎么验签

**如果你的系统也提供 MCP 服务器**（给别人用），**那就是"链路①"的反面**——**你要验证别人送来的 token**。

**做法**：**和 04 篇一样**——`oauth2ResourceServer` + decoder + 校验三层。

**但有一点不同**：**MCP 的 token 通常不是你自己签的**——**是某个授权服务器签的**。**所以你要用 JWKS 拉公钥**（05 篇 §6）。

### 4.5 最危险的配置错误：MCP 端点裸奔

**这一条必须点名**。

**MCP 服务器如果没配认证**——**任何知道地址的人都能调用它的工具**。

**为什么"特别危险"？** 因为**MCP 工具往往有很强的能力**——**读写数据库、操作 Git 仓库、调用内部 API**。

**一个真实的失败模式**：

> 开发时为了调试方便，MCP 服务器的认证配成"全放行"。
> **上线时忘了改。**

**这比普通接口裸奔更严重**——**因为 MCP 工具是"给 AI 用的"，它们的设计目标就是"能执行操作"**。

**防御**：

| 做法 | 说明 |
|------|------|
| **默认 `denyAll()` 兜底** | 02 篇 §2.2 的建议在这里尤其重要 |
| **上线前的核对清单里有一项"MCP 端点需要认证"** | 09 篇 §4 |
| **用"越权测试"验证**——不带 token 打 MCP 端点，必须 401 | **唯一能真正验证的方式**（07 篇 §5.3 同一个道理） |

**"用不带 token 的请求打一下"** 是最简单的验证——**看到 401 才算配对了**。

> **一问自查**：为什么在 MCP 的同步定制器里不能做异步操作？症状是什么？（答不上 → 回看 §4.3：**定制器是同步 void**，`subscribe()` 不会等它完成；症状是**请求发了但头是空的，且时对时错**）


## 5. 链路④：Agent → 内部服务

### 5.1 两种身份，怎么选

**Agent 调用内部服务时，用谁的身份？** 这是**整个 Agent 身份设计里最核心的一个决策**。

**两种模型**（[教程 12-Agent安全深度/05-Agent机器身份与OAuth §1.3] 的分类）：

| 模型 | 含义 | 适用 |
|------|------|------|
| **代理用户**（on-behalf-of） | Agent **代表用户**行事——下游看到"用户 X，由 Agent 代理" | **用户操作的数据**（下单、查自己的订单） |
| **以自己身份**（client_credentials） | Agent **以自己**行事——下游看到"Agent 服务" | **系统操作**（查配置、健康检查、后台任务） |

**判据一句话**：

> **这个操作如果由用户在浏览器里直接做，需要用户的身份吗？**
> **需要 → 代理用户；不需要（是系统行为）→ Agent 自己身份。**

**举例**：

| 操作 | 该用谁 | 为什么 |
|------|-------|-------|
| "查我的订单" | **代理用户** | 下游必须按用户过滤数据 |
| "发送告警邮件" | Agent 自己 | 这是系统行为，跟哪个用户触发无关 |
| "扣用户余额" | **代理用户** | 必须归因到用户，且权限受用户限制 |
| "清理临时文件" | Agent 自己 | 系统维护 |

**"代理用户"的关键限制**：

> **Agent 的权限绝不能超过它代理的那个用户。** —— 这叫 **`never elevate`**（永不提权）。

**为什么这条至关重要？** 因为**Agent 的权限通常比单个用户大**（它能访问所有用户的资源）。**如果代理关系搞错了，一个普通用户就能通过 Agent 拿到管理员权限**。

**这是 Agent 系统最严重的一类漏洞**——**权限提升**。

### 5.2 委托链：双主体的表达

**"代理用户"带来的技术问题**：**下游看到的 token 上，`sub` 该写谁？**

**如果 `sub = 用户`**：那"是哪个 Agent 在代理"这个信息丢了——**归因不全**。
**如果 `sub = Agent`**：那"替哪个用户"这个信息丢了——**数据过滤没法做**。

**解法：两个主体都要有。**

**Token Exchange（RFC 8693）的概念**：

```text
sub = 用户 ID            ← 主体（真正被代表的）
act = { sub: "agent-A" } ← 代理人（在替谁行事）
```

**`act` 声明**（actor）就是"代理人"——**它嵌套在 token 里，表达"这个操作是 `act.sub` 代表 `sub` 做的"**。

**委托链可以有多层**：

```text
用户 → Agent A → Agent B → 下游服务
sub = 用户
act = { sub: "agent-A", act: { sub: "agent-B" } }    ← 嵌套
```

**这解决了归因问题**：**出事时能追到"是哪个 Agent 在替谁做事"**。

### 5.3 授权点的委托断言

**光有 `act` 字段还不够**——**执行点必须真的去检查它**。

**为什么？** 因为**"有 `act` 字段"和"这个字段被验证过"是两件事**。

**执行点该做什么**：

| 检查 | 说明 |
|------|------|
| **`act` 存在吗** | 如果是"代用户"的场景，`act` 必须有 |
| **`act.sub` 是我信任的 Agent 吗** | **白名单**——只接受已知的 Agent |
| **权限没有提升** | 检查请求的操作**在该用户的权限范围内** |

**第三行是 `never elevate` 的落地点**：

> **执行点在放行之前，必须验证"这个操作在该用户的权限范围内"。**
> **不能只看"token 是合法的"就放行。**

**这就回到了 03 篇 §4.2 的原则**：

> **`access()`/鉴权管"能不能进来"，业务规则管"这个操作对不对"。**
> **"权限没有提升"是一个业务规则——它必须在执行点验证。**

**这一条也必须落到测试**：

> **写一个"低权限用户通过 Agent 尝试越权"的测试**——**必须被拒绝**。
> **这是唯一能验证 `never elevate` 真的生效的方式**（07 篇 §5.3 同一个道理）。

> **一问自查**：`never elevate` 是什么意思？为什么它是 Agent 系统最严重的漏洞类型？（答不上 → 回看 §5.1：**Agent 权限不能超过它代理的用户**；Agent 权限通常比用户大，搞错就是**权限提升**）


## 6. 四条链路的完整全景

### 6.1 一张图收口

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    U["用户"] -->|"① JWT<br/>你验证<br/>（验签+iss+exp+aud）"| A["Agent 服务"]
    A -->|"② API Key<br/>不透明、无 exp<br/>你出示"| L["LLM 供应商"]
    A -->|"③ OAuth token<br/>传输层注入<br/>无 exp 则靠后台管理"| M["MCP 工具"]
    A -->|"④ 委托 token<br/>sub=用户 act=Agent<br/>never elevate"| S["内部服务"]

    subgraph SEC["贯穿四条的纪律"]
        S1["凭证不进 LLM 上下文"]
        S2["凭证只在最后一跳注入"]
        S3["同步接口不做异步"]
        S4["fail-closed"]
    end

    style A fill:#ffe0b2
    style SEC fill:#c8e6c9
```

### 6.2 四条纪律（贯穿全篇）

| 纪律 | 出现处 |
|------|-------|
| **凭证不进 LLM 上下文** | §2.4（**最重要**） |
| **凭证只在最后一跳注入** | §2.4 / §4.2 |
| **同步接口不做异步操作** | §4.3 |
| **fail-closed** | 全系列（01/04/07/09） |

**这四条是"Agent 身份设计"和"普通 Web 身份设计"的分界**——**前两条是 Agent 特有的**。

### 6.3 知识点清单

| 概念 | 一句话 |
|------|--------|
| **四条链路** | 用户→Agent（验）/ Agent→LLM / Agent→MCP / Agent→内部服务（出示） |
| **两个根本问题** | "谁发起的" vs "哪个程序执行的"——**必须分开** |
| **进站 vs 出站** | 验别人的 vs 出示自己的——**两套代码路径** |
| **不能直接透传用户 token** | 权限放大 / `aud` 不对 / 生命周期不对 |
| **SSE 认证窗口在开头** | 流开始后没有"请求"了——长任务要周期复查 |
| **`toolContext`** | 显式传递身份，**模型看不到** |
| **凭证绝不进 Prompt** | 供应商可见 / 进历史 / **模型可能复述** / 注入诱导 |
| **判据** | "凭证会出现在发给 LLM 的任何字节里吗？"（**含工具返回值**） |
| **LLM 用 API Key 不是 JWT** | 不透明、无 `exp`、不能自校验 |
| **API Key 泄露期长** | **直到手动删除**——比 JWT 更紧迫 |
| **API Key 轮换双活** | 无 `exp` → **靠观察而非等过期**——冷路径最易忘 |
| **LLM 网关的理由** | 统一限流/计量/轮换——横切关注点的收敛点 |
| **MCP 定制器是同步 void** | **不能做异步**——`subscribe()` 不会等 |
| **MCP 端点裸奔** | 特别危险（工具设计目标就是"能执行操作"）→ 默认 `denyAll()` |
| **代理用户 vs 自己身份** | 判据：用户在浏览器里直接做需要他的身份吗 |
| **`never elevate`** | **Agent 权限不能超过被代理用户**——最严重的漏洞类型 |
| **委托链双主体** | `sub`=用户，`act`=Agent（可嵌套） |
| **执行点要断言** | 有 `act` 字段 ≠ 被验证过；必须检查 + **验证无提权** |

### 6.4 合上书自测

1. Agent 系统有哪四条身份链路？为什么"进站"和"出站"要分开？（§1.1）
2. 为什么不能把用户的 token 直接拿去调下游？三个理由。（§1.2）
3. 凭证为什么绝不能进 Prompt？模型会不会"主动"说出来？（§2.4）
4. LLM API Key 和 JWT 的根本差别是什么？这个差别对轮换有什么影响？（§3.1 / §3.3）
5. MCP 定制器里为什么不能做异步操作？症状为什么"时对时错"？（§4.3）
6. MCP 端点裸奔为什么比普通接口裸奔更危险？（§4.5）
7. `never elevate` 是什么？不遵守会有什么后果？（§5.1）
8. 委托链里 `sub` 和 `act` 分别是什么？为什么两个都要？（§5.2）

### 6.5 一句话收束

> **Agent 把"一条调用链"变成了"四条"，把"一个身份"变成了"两种身份"。而它带出的那条新铁律是：凭证可以穿过代码，但绝不能穿过模型。**

### 6.6 下一钩子

技术讲完了。最后还剩**"从开发机到生产集群"这一段路**：

> 本地跑通了，怎么上生产？

不是"把 jar 丢上去"那么简单：

- **密钥从哪来**（环境变量泄露面比想象的大、k8s Secret 有三个常见错误、KMS 才是正确形态）
- **多实例**（吊销要共享存储、`kid` 一致性）
- **时钟偏差**（多实例的隐形杀手）

**下 00 篇**：[11-生产部署与多实例](11-生产部署与多实例.md) —— 密钥的三种来源与各自泄露面、k8s 的三个坑、KMS 的正确形态、以及那个"不用等时间"的时钟偏差实验。


## 延伸阅读

> **想深入？→ [教程 12-Agent安全深度/05-Agent机器身份与OAuth]**：本篇是"Security 机制怎么落到 Agent"，08/03 是"机器身份的理论与 OAuth 授权流"——**两篇互补**。
>
> **想深入？→ [教程 12-Agent安全深度/00-Prompt注入分类与案例]**：§2.4 第 ④ 条"注入诱导泄露凭证"的完整分类。
>
> **遇到阻塞？→ [教程 08-SpringSecurity工程/04-凭证：JWT从哪来、怎么验]**：链路① 用到的 JWT 校验三层的完整规格。

## 变更史

- **2026-10-04 新建**：融合原「附录 26-JWT与令牌工程」04 篇（四条链路）与 07 篇（委托链）的内容，新增 SSE 认证时机、toolContext、API Key 轮换对比、MCP 定制器同步坑、never elevate 落地点。
- **2026-10-04 修订（二）**：清掉三处"只有注释、没有代码"的空占位块——§2.3 的 `toolContext` 与 §2.4 的出站客户端改为**实证过的真代码**（`ToolContext` 构造器/`getContext()`、`ChatClientRequestSpec.toolContext(Map)`、`ToolCallback.call(String, ToolContext)`、`WebClient.Builder.filter` / `ExchangeFilterFunction` / `ClientRequest.from` 均经本地 jar `javap` 实证）；§4.2/§4.3 的 MCP 传输层定制器**保留为概念代码并显式标注**——本地 Maven 仓库无 MCP SDK（`io.modelcontextprotocol` 不存在），按铁律 0 不得凭空写签名。另补一个纯 WebClient 的等价反例，说明"同步接口里 `.subscribe()`"这个错法不限于 MCP。
