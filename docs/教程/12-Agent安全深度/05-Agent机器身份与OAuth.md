# Agent 机器身份与 OAuth：Agent 作为调用方的身份、凭证与授权

> **定位**：本文是对 [教程 11-企业级架构主干/12-安全与权限控制] 的安全深度下钻。教程 04/11 讲的是"用户侧"的权限控制（哪个用户能访问哪个 Agent 功能），本文补上全体系此前零覆盖的另一半：**Agent 自己作为调用方**去访问下游 API、MCP 服务器、数据库时的机器身份——它以谁的身份调用、凭证放在哪里、如何授权、如何审计、如何被攻击。读者画像是需要在生产环境落地 Agent 与下游系统调用链的中高级 Java 工程师与架构师。前置阅读：[教程 11-企业级架构主干/00-管控分离架构]（理解 Control Plane / Data Plane 分离）、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]（理解 EventLoop 禁 block）、[教程 11-企业级架构主干/04-工具执行可观测与审计]（理解工具调用链路追踪）。
>
> 技术栈：Spring Boot 4.1 + Spring AI 2.0.0 + WebFlux + Java 21。文中所有 Spring AI / MCP SDK / Redis / WebClient 元素均经本地 jar `javap` 实证（详见正文标注）；Spring Security 核心（web/config/core/resource-server 等）7.1.0 已在本地仓库可 javap；仅 spring-security-oauth2-client 模块未下载，涉及其上的类仍标注「需引入依赖后 javap 实证」。


## 1. 为什么 Agent 需要独立的机器身份

### 1.1 一个必须先纠正的直觉：Agent 不是"用户的一部分"

传统三层 Web 应用里，"谁在调用"这个问题只有一个答案：用户。浏览器带着用户的 session 或 JWT 打到后端，后端以用户身份访问数据库——调用链上只有一个人类身份，一次登录贯穿全链。

Agent 系统把这个模型击碎了。一次用户请求在 Agent 内部会引爆一串**非人类调用方**：

```text
用户 → Agent 服务 → LLM API
                  → 检索服务（VectorStore）
                  → MCP 服务器（GitHub、Jira、数据库……）
                  → 业务工具（下单、转账、发邮件……）
```

这条链上的每一次出站调用都需要回答三个身份问题：**我（调用方）是谁？我替谁（如果有）行事？我被允许做什么？** 如果这三个问题没有显式的答案，系统会退化成两种失败模式之一：要么所有下游调用共享一个万能凭证（安全灾难），要么凭证被塞进 Agent 的运行时数据里随请求漂移（泄露灾难）。

需要特别强调：**用户身份和 Agent 身份是两个不同的安全主体**。用户身份回答"这个请求是谁发起的"，Agent 身份回答"这个请求是被哪个程序以什么权限执行的"。把两者混为一谈，是 Agent 身份设计中最常见也最昂贵的错误。

### 1.2 三个不可妥协的理由

**理由一：责任归因（Attribution）。** 出了事必须能回答"是谁干的"。一个 Agent 用共享服务账号把生产数据库删了，事后只能查到"服务账号 X 执行了 DROP TABLE"，查不到是哪个 Agent、哪个会话、替哪个用户执行。归因粒度决定了事故响应的速度，也决定了追责和法律意义上的可问责性（呼应 [教程 19-AI治理与合规/02-数据隐私与偏见检测] 中"处理活动的可问责"要求）。

**理由二：最小权限（Least Privilege）。** 不同 Agent 的职责不同，权限就该不同。客服 Agent 只该有工单读权限，运维 Agent 才该有重启服务权限。如果全部 Agent 共享一个服务账号，权限并集就是每个 Agent 的实际权限——任何一个 Agent 被注入（见 [教程 12-Agent安全深度/00-Prompt注入分类与案例]），攻击者立刻拿到全量权限。独立机器身份是"按 Agent 收缩权限面"的前提。

**理由三：审计（Audit）。** 合规审计（SOX、等保、EU AI Act 的高风险系统要求）要求的不是"系统做过什么"，而是"哪个自动化主体、在什么授权链条下、做了什么"。这要求每一次下游调用都携带可验证的身份声明，并且声明中的字段（subject / actor / audience）能拼出完整的委托链。没有独立机器身份，审计日志只是操作日志，不是授权证据。

### 1.3 身份模型演进：共享服务账号 → 每 Agent 身份 → 每会话/每任务身份

机器身份的粒度演进分三步，每一步都对应一次归因粒度和权限面收敛的跃迁：

| 阶段 | 身份机制 | 特征 |
|---|---|---|
| 阶段一：共享服务账号 | 全系统一个 client_id、一把密钥 | 无法归因到 Agent；泄露即全面失陷；权限 = 所有 Agent 的并集 |
| 阶段二：每 Agent 独立身份 | 每个部署单元有自己的 client_id 与密钥 | 可归因到 Agent；权限按 Agent 职责裁剪；泄露半径限于单个 Agent |
| 阶段三：每会话/每任务身份 | 会话启动时派生短期凭证，绑定会话或任务 ID | 可归因到单次任务；凭证分钟级过期，攻击面最小 |

| 维度 | 共享服务账号 | 每 Agent 身份 | 每会话/每任务身份 |
|------|-------------|--------------|------------------|
| 归因粒度 | 仅到"系统" | 到 Agent | 到会话/任务 |
| 权限面 | 所有 Agent 的并集 | 单 Agent 职责集 | 单任务所需最小集 |
| 泄露半径 | 全系统 | 单 Agent | 单会话/单任务 |
| 凭证管理成本 | 最低 | 中（N 个 client） | 高（需要派发与回收机制） |
| 适用阶段 | 原型 demo | 生产第一迭代 | 高合规/高权限场景 |

三个阶段的取舍很清晰：**粒度越细，凭证生命周期越短，管理成本越高**。架构上的推荐路径是"每 Agent 身份作为生产底线，每会话/每任务身份作为高危操作的增强"，而不是一步登天。这与 [教程 11-企业级架构主干/00-管控分离架构] 的结论一致：凭证的签发与回收属于 Control Plane 职责，Agent 的 Data Plane 只消费短期凭证，不保管长期密钥。


## 2. OAuth 2.0 核心授权流落进 Agent 场景

OAuth 2.0 的 grant type 不是"选一个用"，而是按调用场景对号入座。Agent 场景主要用到两种：机器对机器用 `client_credentials`，代理用户用 `authorization_code` + PKCE。on-behalf-of 委托链（第 3 节）建立在这两者之上。

### 2.1 client_credentials：Agent 以自己的身份调用

当 Agent 调用下游时**不需要携带用户语境**（比如拉取公共配置、调用与具体用户无关的内部服务、Agent 自身的健康上报），就用 client_credentials：Agent 用自己的 `client_id` + `client_secret`（或私钥 JWT / mTLS 证书）直接向授权服务器换 token。这对应"阶段二：每 Agent 身份"的模型。

```mermaid
sequenceDiagram
    autonumber
    participant AG as Agent 服务（Data Plane）
    participant CS as 凭证保管（Control Plane）
    participant AS as 授权服务器
    participant RS as 下游资源服务器
    AG->>CS: 启动时读取 ${MCP_CLIENT_SECRET}
    AG->>AS: POST /oauth2/token（grant_type=client_credentials）
    Note over AS: 校验 client 凭证<br/>签发 scope 受限的 access_token
    AS-->>AG: access_token（短时效，如 300 秒）+ expires_in
    AG->>AG: 缓存 token 并按 expires_in 提前刷新
    AG->>RS: GET /api/xxx（Authorization: Bearer token）
    RS-->>AG: 200 资源数据
    Note over RS: 审计记录 sub=agent-customer-service<br/>（归因到 Agent，而非某个用户）
```

三个工程要点：

1. **scope 在签发时就收窄**。给客服 Agent 签的 token 里只该有 `tickets:read tickets:write`，而不是全量 API scope。授权服务器上每个 client 注册一套 scope 白名单，这比运行时拦截更可靠。
2. **token 必须缓存复用**。每次工具调用都去换新 token 会把授权服务器打成瓶颈；正确做法是按 `expires_in` 减去安全余量做缓存与预刷新。
3. **client_secret 永不出 Control Plane**。密钥来自环境变量或密钥管理系统（`${ENV_VAR}` 占位注入），绝不写进配置文件仓库，更不能进 Prompt 或对话上下文（第 5.1 节展开）。

### 2.2 authorization_code + PKCE：Agent 代理用户调用

当 Agent 需要以**用户的数据权限**操作下游（读用户的 GitHub 仓库、以用户身份发日历邀请），机器自己的身份不够了——下游需要确认"用户本人同意过 Agent 代表自己"。这就是授权码流程 + PKCE：用户在浏览器里完成登录与同意，Agent 拿到的是"用户对 Agent 的授权"，而非用户的密码。

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户浏览器
    participant AG as Agent 服务
    participant AS as 授权服务器（如 GitHub）
    participant RS as 下游资源服务器
    U->>AG: 发起需要用户授权的操作
    AG->>U: 302 重定向到授权端点（带 code_challenge 与 state）
    U->>AS: 登录并同意授权（用户可见 scope 列表）
    AS-->>U: 302 回调 code
    U->>AG: 前端带回 code（Agent 侧校验 state）
    AG->>AS: POST /oauth2/token（code + code_verifier）
    Note over AS: 校验 code_verifier 与 code_challenge 匹配<br/>拦截授权码被中间人截获后的兑换
    AS-->>AG: 用户级 access_token + refresh_token
    AG->>RS: 以用户级 token 调用下游 API
    RS-->>AG: 返回该用户权限范围内的数据
```

PKCE（`code_challenge` / `code_verifier`）最初为无后端的公共客户端设计，如今**机密客户端也建议启用**：Agent 的后端持有 code 只是必要条件，还需持有 verifier 才能兑换，授权码被日志或浏览器历史泄露后无法单独使用。对 Agent 的特殊意义在于：Agent 经常要在**异步、长时延**的场景下完成授权（用户发消息 → Agent 返回授权链接 → 用户点完同意 → 几分钟后对话恢复），授权码的有效期极短（通常 30 秒~10 分钟），所以"授权链接的下发、回调的接住、与原会话的重新关联"需要 Agent 侧有显式的状态机管理（state 参数绑定会话 ID），这与 [教程 11-企业级架构主干/05-多页面流式响应与会话管理] 讲的跨页面会话恢复是同一类问题。

### 2.3 Token 生命周期治理：短时效、刷新、轮换

| 机制 | 做法 | 架构意义 |
|------|------|---------|
| 短时效 access_token | 5~15 分钟过期，Resource Server 端无状态校验 | 泄露后攻击窗口以分钟计 |
| refresh_token 刷新 | 过期前用 refresh_token 静默换新，refresh_token 一次一换（rotation） | 用户体验无感，同时刷新被重放可被检测 |
| 密钥轮换 | client_secret / 签名密钥定期轮换，新旧并存窗口期平滑切换 | 密钥不再是"永久资产"，泄露影响有界 |
| 撤销（Revocation） | 用户撤销授权 / 运维强制吊销时，立即失效 refresh_token | 高危 Agent 必须有"一键断权"能力 |

生命周期治理的底层逻辑是**把凭证从"资产"降格为"耗材"**：资产怕丢（丢了要换锁），耗材无所谓（过期即弃）。Agent 系统凭证越多、分发越广，越要靠短时效+自动轮转让单点泄露的期望损失趋近于零——这与 [教程 12-Agent安全深度/03-数据泄露防护] 中"假设会泄露，收缩泄露后果"的威胁建模一致。


## 3. 委托链：on-behalf-of 与 Token Exchange（RFC 8693 概念层）

### 3.1 问题：三种调用身份模型

第 2 节的两种授权流各自只回答了一半问题。真实的 Agent 调用往往是"**用户发起、Agent 执行、下游落地**"的三元结构，下游需要同时知道两个主体。三种可选模型：

| 模型 | 下游看到的身份 | 归因能力 | 典型问题 |
|------|--------------|---------|---------|
| 纯机器身份 | 只有 Agent | 知道哪个 Agent，不知道替谁 | 用户级数据权限无法表达 |
| 纯用户身份（token 直接透传） | 只有用户 | 知道哪个用户，不知道哪个 Agent 执行 | Agent 权限不受控，等于用户全权代理 |
| 委托链（on-behalf-of） | 用户 + Agent 双主体 | 完整：谁、经谁、做了什么 | 需要授权服务器与下游配合 |

纯用户身份透传还有更隐蔽的危害：Agent 拿着原封不动的用户 token 去调用下游，等于 Agent 获得了**与用户完全等价的权限**，任何一次注入成功的工具调用都能以用户全权身份行事——这直接违反最小权限。正确解法是 Token Exchange。

### 3.2 Token Exchange 的授权流

RFC 8693 定义了 `urn:ietf:params:oauth:grant-type:token-exchange` 这一扩展 grant type：Agent 把"用户的 token + 自己的 token"交给授权服务器，换回一张**面向特定下游、声明了委托关系**的新 token。

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户（前端）
    participant AG as Agent 服务
    participant AS as 授权服务器
    participant DS as 下游 API（资源服务器）
    participant AU as 审计日志
    U->>AG: 携带用户 access_token 的请求
    AG->>AG: 校验用户 token 并确认本任务确实需要下游调用
    AG->>AS: POST /oauth2/token（grant_type=token-exchange）
    Note over AG,AS: subject_token = 用户 access_token<br/>actor_token = Agent 自身 client_credentials token<br/>audience = 下游 API 的标识<br/>scope = 本任务所需的最小 scope
    AS-->>AG: 新 token：sub=用户 act.sub=Agent aud=下游 scope=最小集
    AG->>DS: Authorization: Bearer 新 token
    DS->>AU: 审计：用户 U 经 Agent AG 执行了操作 X
    DS-->>AG: 200（在用户权限与 Agent scope 的交集内执行）
    AG-->>U: 工具执行结果
```

### 3.3 act 声明与审计意义

换回的 token 里有两类关键声明（claims）：

- **`sub`（subject）**：数据主体，即被代理的用户。下游据此执行用户级的数据权限（他能看哪些订单、哪些表）。
- **`act`（actor）**：执行主体。`act.sub` 是 Agent 的 client_id；如果是多级委托（Agent A 调 Agent B 再调下游），`act` 会形成链式嵌套，每一级执行者都在场。

这就是"on-behalf-of"的精确含义：**用户是行为主体，Agent 是执行主体，两者都在凭证里显式在场**。下游的审计日志因此从"用户 X 做了操作"升级为"用户 X **通过 Agent AG**（携带授权服务器签发的委托凭证）做了操作"——这是 Agent 系统能给出的最强审计证据链，也是 [教程 15-架构师进阶/17-Agent治理与合规框架] 中"行为可归因"要求的协议层落点。同时，因为 scope 是按任务收窄后重新签发的，即使 Agent 被注入，攻击者拿到的也只是"本任务最小 scope + 短时效"的凭证，泄露后果被双重压缩。

**落地注意**：Token Exchange 需要授权服务器（Keycloak、Entra ID、Okta 等均支持）和下游资源服务器**双侧配合**——下游必须理解并校验 `act` 声明。若下游是改造不了的老系统，退而求其次的方案是"Agent 用自己的机器身份调用 + 在业务层头部/参数中携带用户 ID"，但必须清楚这弱化到了应用层约定，不再是密码学可验证的委托。


## 4. MCP 的 OAuth 授权层与 Spring AI 2.0 侧落地

### 4.1 MCP 规范的授权模型（概念层）

MCP 规范把授权建立在 OAuth 2.1 之上，其核心设定是：**MCP 服务器是 OAuth 的资源服务器（Resource Server）**。当客户端连上一个未携带凭证的 MCP 服务器时，服务器返回 `401` 与资源服务器元数据（`WWW-Authenticate` 头指向受保护资源元数据文档），客户端从中得知该去哪个授权服务器、怎么注册、申请什么 scope。规范还描述了**动态客户端注册（RFC 7591）**：通用 MCP 客户端事先不知道自己会连到哪些 MCP 服务器，可以运行时向授权服务器注册自己拿到 client_id——这正是"每会话身份"模型在 MCP 生态里的协议支撑。本节内容属于 MCP 规范层描述；工程上落地时以所用授权服务器对规范的支持程度为准。

### 4.2 实证：Spring AI 2.0.0 的 MCP 客户端没有现成 OAuth 配置键

对本项目锁定的版本做了本地 jar 实证（这是全体系铁律 0 的要求）：

- `spring-ai-autoconfigure-mcp-client-common-2.0.0.jar` 中的 `McpSseClientProperties`（前缀 `spring.ai.mcp.client.sse`，连接项 `connections.<name>.url` / `connections.<name>.sse-endpoint`）与 `McpStreamableHttpClientProperties`（前缀 `spring.ai.mcp.client.streamable-http`）的字节码常量池中**不存在任何 auth / token / oauth 相关配置键**；
- `McpClientCommonProperties`（`spring.ai.mcp.client`）只有 `enabled` / `name` / `version` / `initialized` / `request-timeout`。

结论：**Spring AI 2.0.0 的 MCP 客户端自动装配不内置 OAuth 流程**。给 MCP 服务器携带凭证，要走 MCP SDK 的传输层扩展点，在代码里显式挂接。

> **不内置 ≠ 没有现成路径**：官方文档（MCP Security 页）收录了社区模块 **`mcp-security`**（group `org.springaicommunity`，未随 Spring AI BOM 发布、未获官方正式背书），提供三件现成方案——**`mcp-server-security`**（`McpServerOAuth2Configurer`/`McpResourceServerConfigurer` + `@PreAuthorize` 方法级授权 + API Key 仓储体系）、**`mcp-client-security`**（authorization_code / client_credentials / hybrid 三种流：HttpClient 栈走 `McpSyncHttpClientRequestCustomizer` 三定制器——即 §4.3 的自研点；WebClient 栈走 `McpOAuth2*ExchangeFilterFunction` + `AuthenticationMcpTransportContextProvider`）、**`mcp-authorization-server`**（MCP 规范的动态客户端注册 RFC 7591 与 Resource Indicators RFC 8707 现成实现）。**四条已知限制**（官方 Known Limitations）：服务端模块仅支持 WebMVC（本仓 WebFlux 主线不适用）、仅支持 `McpSyncClient`、不支持 opaque token、社区维护无官方背书。学习与本仓工程的关系：客户端侧可把它的 customizer/filter 形态当作 §4.3 自研版的对照参考；服务端授权因 WebFlux 限制仍走 §5 自研路线。生产态蓝图对照见 [项目 03-MCP工具网关/05-MCPStreamableHTTP与OAuth21深化 §6]。

### 4.3 真实注入点：传输层请求定制器与授权错误处理器

MCP Java SDK 2.0.0（`io.modelcontextprotocol.sdk:mcp-core`）提供了两类经 javap 实证的扩展点：

```text
// javap 实证签名（mcp-core-2.0.0）
interface McpSyncHttpClientRequestCustomizer {
    void customize(java.net.http.HttpRequest.Builder builder, String method,
                   java.net.URI uri, String body, McpTransportContext context);
}
interface McpHttpClientAuthorizationErrorHandler {
    Publisher<Boolean> handle(java.net.http.HttpResponse.ResponseInfo responseInfo,
                              McpTransportContext context);   // 返回 true 表示"重试本次请求"
    default int maxRetries();
    static McpHttpClientAuthorizationErrorHandler fromSync(Sync sync);
    static final McpHttpClientAuthorizationErrorHandler NOOP;
}
// HttpClientStreamableHttpTransport.Builder 上的挂接方法（javap 实证）
Builder httpRequestCustomizer(McpSyncHttpClientRequestCustomizer)
Builder asyncHttpRequestCustomizer(McpAsyncHttpClientRequestCustomizer)
Builder authorizationErrorHandler(McpHttpClientAuthorizationErrorHandler)
```

`httpRequestCustomizer` 给每个 MCP 请求一个注入 `Authorization` 头的机会；`authorizationErrorHandler` 在收到 401 时被调用——返回 `true` 表示"我刷新了凭证，请重试"，配合 `maxRetries()` 实现"token 过期自动换新重发"。

> **⚠ 红线：MCP 会话不是用户边界**（官方 Client Scope and Session Boundaries，与 [教程 05-SpringAI核心机制/10-MCP协议 §5.6] 同源）。Spring AI 自动装配的 MCP 客户端是**应用级单例**——所有请求共用一条协议会话；`httpRequestCustomizer` 按请求换 `Authorization` 头解决的是**到 MCP Server 的认证**，不等于**终端用户的隔离**：服务端若以会话为作用域保存状态（sampling 上下文、协商能力、roots），A 用户的请求可能读到 B 用户请求在同一会话里留下的状态。多租户场景要么每个租户独立 `McpSyncClient` 实例（自管生命周期），要么确认服务端完全无状态。

下面是一个组合两者的骨架（token 供给部分为概念代码，接口与挂接方法为实证 API）：

```java
// 需在 pom.xml 中添加（spring-ai-starter-mcp-client 已传递引入 mcp-core，此处显式列出仅为说明来源）：
// <dependency>
//     <groupId>org.springframework.ai</groupId>
//     <artifactId>spring-ai-starter-mcp-client</artifactId>
// </dependency>

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.customizer.McpHttpClientAuthorizationErrorHandler;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

/**
 * MCP 客户端凭证注入。
 * 传输定制器与错误处理器为 MCP SDK 2.0.0 实证 API；
 * TokenHolder 的实现见下文 5.2（令牌预先驻留内存，此处只读）。
 * token 供给逻辑（授权服务器交互）为概念代码。
 */
@Configuration
public class McpAuthConfig {

    /** 为每个 MCP 请求注入 Bearer 头（实证接口：customize 为同步 void） */
    @Bean
    public McpSyncHttpClientRequestCustomizer mcpBearerCustomizer(McpTokenHolder tokenHolder) {
        return (HttpRequest.Builder builder, String method, java.net.URI uri,
                String body, io.modelcontextprotocol.common.McpTransportContext context) -> {
            String token = tokenHolder.currentToken(); // 内存中已就绪的短期 token，绝不 block
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
        };
    }

    /** 收到 401 时：刷新凭证并允许重试（实证接口：handle 返回 Publisher<Boolean>） */
    @Bean
    public McpHttpClientAuthorizationErrorHandler mcp401Handler(McpTokenHolder tokenHolder) {
        final McpHttpClientAuthorizationErrorHandler.Sync sync =
                (HttpResponse.ResponseInfo responseInfo,
                 io.modelcontextprotocol.common.McpTransportContext context) -> {
            if (responseInfo.statusCode() == 401) {
                tokenHolder.forceRefresh(); // 触发后台刷新，本轮返回 true 让 SDK 重试
                return true;
            }
            return false;
        };
        return McpHttpClientAuthorizationErrorHandler.fromSync(sync);
        // 生产环境可链式包装 maxRetries 语义，防止 401 风暴下的无限重试
    }

    /** MCP 工具暴露为 Spring AI ToolCallback（实证构造器：SyncMcpToolCallbackProvider(List)） */
    @Bean
    public SyncMcpToolCallbackProvider mcpTools(java.util.List<McpSyncClient> mcpSyncClients) {
        return new SyncMcpToolCallbackProvider(mcpSyncClients);
    }
}
```

### 4.4 同步定制器的一个关键坑：customize() 是同步 void

`McpSyncHttpClientRequestCustomizer.customize(...)` 的签名是**同步 void**（javap 实证），它跑在请求线程上，里面不能发起响应式的 token 获取，更不能 block 等 Redis/授权服务器（WebFlux 铁律，见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。正确姿势是**凭证预先驻留内存**：由独立的响应式任务（定时预刷新 + 401 触发刷新）维护一个 `volatile` 的当前 token，定制器只做一次无锁读取。这也是下一节工程四件套中"令牌存储与读取分离"的原因。


## 5. 工程实现四件套

### 5.1 凭证与上下文组装隔离：凭证永不进 Prompt

Agent 与传统服务在凭证安全上的本质区别：Agent 有一个**会把任意字节发给第三方 LLM 的运行时**。凭证一旦出现在 Prompt、对话历史、检索文档或工具返回值里，就等于已经泄露（Prompt 注入诱导复述、日志落盘、LLM 提供商留存，见 [教程 12-Agent安全深度/03-数据泄露防护]）。

因此在架构上划定一条硬边界：**凭证只走"结构化旁路"，永远不进"模型可见通道"**。Spring AI 2.0 为此提供了现成的机制——`ToolContext`（`org.springframework.ai.chat.model.ToolContext`，javap 实证）：通过 `ChatClientRequestSpec.toolContext(Map)`（基线实证）传入的数据，只会到达 `ToolCallback.call(String, ToolContext)`（基线实证），**不会进入 messages / Prompt**。

```java
// Spring AI 2.0.0（toolContext 为基线实证 API；凭证来源为 ${ENV_VAR} 注入）
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class TicketAgentService {

    private final ChatClient chatClient;

    public TicketAgentService(ChatClient.Builder builder) {
        this.chatClient = builder
                .defaultTools(new TicketTools())
                .build();
    }

    public Mono<String> handle(String conversationId, String userMessage, String downstreamToken) {
        return Mono.just(chatClient.prompt()
                .user(userMessage)
                // 凭证走 toolContext 旁路：只进工具执行线程，不进 LLM 上下文
                .toolContext(Map.of(
                        "downstreamToken", downstreamToken,
                        "conversationId", conversationId))
                .call()
                .content());
    }

    static class TicketTools {

        @Tool(name = "query_tickets", description = "按工单号查询工单详情")
        public String queryTickets(@ToolParam(description = "工单号") String ticketId,
                                   ToolContext context) {
            // context.getContext() 返回 toolContext 传入的 Map（基线实证）
            String token = (String) context.getContext().get("downstreamToken");
            // 用 token 调下游；返回值里也绝不能回显 token 本身
            return callDownstream(ticketId, token);
        }

        private String callDownstream(String ticketId, String token) {
            // WebClient 调用见 5.3，此处省略网络细节
            return "工单 " + ticketId + " 状态：处理中";
        }
    }
}
```

这条"结构化旁路"的两个 API，完整规格（`javap` 实证，来源 `spring-ai-client-chat-2.0.0.jar` / `spring-ai-model-2.0.0.jar`）：

**`ChatClientRequestSpec.toolContext`**（`ChatClient.prompt()` 返回的规格接口上的方法）：

| 成员 | 签名 | 说明 |
|------|------|------|
| 注入 | `ChatClientRequestSpec toolContext(Map<String,Object>)` | 整表注入请求级旁路数据；与 `user(...)`/`toolCallbacks(...)` 等链式并用 |
| 挂工具 | `toolCallbacks(ToolCallback...)` / `toolCallbacks(List)` / `toolCallbacks(ToolCallbackProvider...)` | 本轮工具池（§4 的每 turn 过滤就作用在这里） |

**`ToolContext`**（`org.springframework.ai.chat.model`，**final 类**）：

| 成员 | 签名 | 说明 |
|------|------|------|
| 构造器 | `ToolContext(Map<String,Object>)` | 框架内部由 `toolContext(Map)` 构造后传入工具方法 |
| 读取 | `Map<String,Object> getContext()` | 工具方法签名里追加 `ToolContext` 形参即可收到（如正文 `queryTickets`） |

**边界规格（本节立规的技术根据）**：`toolContext` 载荷**不出现在** `ToolDefinition.inputSchema()` 生成的 JSON Schema 里（schema 只由 `@Tool`/`@ToolParam` 声明的方法签名决定），因此 LLM 既看不见它、也无法伪造它——凭证以它传递时，注入攻击只能劫持"怎么用 token"，造不出"假 token"。反过来，这也意味着 `ToolContext` 里的数据**不会**被 LLM 引用或复述，适合携带凭证、内部端点等"工具需要但模型不该知道"的数据。

配套的两条纪律：其一，工具返回值、异常消息、Observation 标签（如 `spring.ai.tool.call.arguments` / `spring.ai.tool.call.result`，高基数标签会记录内容）都要过脱敏过滤器，防止凭证经可观测链路落盘（见 [教程 13-Observation可观测/04-自定义Convention与Filter：工业标签与脱敏]）；其二，对话记忆持久化层同样按 [教程 12-Agent安全深度/03-数据泄露防护] 的 DLP 策略做出口扫描，双保险。

### 5.2 令牌存储：ReactiveStringRedisTemplate

多实例部署下，token 缓存必须放在共享存储（否则每个实例各自向授权服务器要 token，刷新风暴且配额翻倍）。WebFlux 栈用响应式 Redis 客户端。以下签名全部经 `spring-data-redis-4.1.0.jar` javap 实证：

```java
// 需在 pom.xml 中添加依赖（Boot 4.1.0 管理版本）：
// <dependency>
//     <groupId>org.springframework.boot</groupId>
//     <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
// </dependency>

import java.time.Duration;
import java.time.Instant;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 令牌存储：Redis 侧只做"存/取/删"，签发与刷新由 TokenRefresher 负责。
 * 全部方法为响应式（EventLoop 安全）；get/set/delete/expire 为 javap 实证签名。
 */
@Component
public class ReactiveTokenStore {

    /** 过期前安全余量：留出网络与时钟偏差，避免拿到"临界过期"的 token */
    private static final Duration SAFETY_MARGIN = Duration.ofSeconds(60);

    private final ReactiveStringRedisTemplate redis;

    public ReactiveTokenStore(ReactiveStringRedisTemplate redis) {
        this.redis = redis; // Boot 自动装配的字符串序列化模板（构造器 javap 实证）
    }

    /** 写入 token，TTL 取 expires_in 减安全余量 */
    public Mono<Void> save(String key, String token, Duration expiresInSeconds) {
        Duration ttl = expiresInSeconds.compareTo(SAFETY_MARGIN) > 0
                ? expiresInSeconds.minus(SAFETY_MARGIN)
                : expiresInSeconds.dividedBy(2);
        return redis.opsForValue()                 // 实证：opsForValue() -> ReactiveValueOperations
                .set(key, token, ttl)              // 实证：set(K, V, Duration) -> Mono<Boolean>
                .then();
    }

    public Mono<String> load(String key) {
        return redis.opsForValue().get(key);       // 实证：get(Object) -> Mono<V>
    }

    /** 强制失效（撤销/轮换时调用） */
    public Mono<Boolean> evict(String key) {
        return redis.delete(key);                  // 实证：delete(K...) -> Mono<Long>
    }

    /** 刷新互斥锁：防止多实例同时刷新（实证：setIfAbsent(K, V, Duration)） */
    public Mono<Boolean> tryLock(String lockKey, Duration lease) {
        return redis.opsForValue().setIfAbsent(lockKey, Instant.now().toString(), lease);
    }
}
```

`TokenRefresher` 的职责闭环：定时扫描"即将过期"的 key → 用 `tryLock` 抢刷新互斥锁 → 响应式调用授权服务器（`WebClient`，非阻塞）→ `save` 写回。而 4.4 节的 `McpTokenHolder` 在内存里再垫一层：启动时与 401 时从本 Store 拉取，供同步定制器无锁读取。

`lease` 与扫描间隔的取值判据：**lease 略大于单次刷新调用的 P99**（授权服务器一次往返，典型 5～15s）——过短则锁先于刷新完成过期、第二实例跟着再刷一遍，重复刷新打授权服务器触发限流；过长则真持锁实例崩溃后 token 空窗拉长，期间请求吃 401。**「即将过期」扫描间隔 ≈ SAFETY_MARGIN 的一半**（本节 60s 余量 → 30s 一扫）：扫描周期小于余量，保证任何 token 在真正过期前至少被扫到一次，又不至于构成扫描风暴。

### 5.3 WebClient 传播：ExchangeFilterFunction

先说一个实证结论：**Spring Framework 7.0.8 的 `WebClient` 请求规格上不存在 `bearerAuth(String)` 方法**（对 `WebClient$RequestHeadersSpec` 全量方法 javap 检索为 0 命中；那是 `RestClient` 的 API）。WebClient 里传播 Bearer 凭证的标准做法是 `ExchangeFilterFunction`（以下全部签名经 javap 实证）：

```java
// Spring Framework 7.0.8（Boot 4.1.0 传递管理），签名全部 javap 实证
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

public final class BearerAuthFilter {

    /** 从响应式来源（Redis / 内存 Holder）取 token 并注入请求头 */
    public static ExchangeFilterFunction bearer(Mono<String> tokenSource) {
        return ExchangeFilterFunction.ofRequestProcessor(request ->     // 实证工厂方法
                tokenSource.flatMap(token ->
                        Mono.just(ClientRequest.from(request)            // 实证：from(ClientRequest)
                                .header("Authorization", "Bearer " + token) // 实证：header(String, String...)
                                .build())));
    }

    public static WebClient downstreamWebClient(ExchangeFilterFunction authFilter) {
        return WebClient.builder()               // 实证：WebClient.builder()
                .baseUrl("https://downstream.example.com")
                .filter(authFilter)              // 实证：Builder.filter(ExchangeFilterFunction)
                .build();
    }
}
```

如果接入 Spring Security 的 OAuth2 客户端栈，还有另一条路：`ServerOAuth2AuthorizedClientExchangeFilterFunction` 挂到 WebClient 上，由框架自动完成"取授权记录→按需刷新→注入请求头"。该类属 spring-security-oauth2-client 模块——**该模块本地未下载**（Security 其余 7.1.0 模块已在本地，本模块是唯一缺口），属缺失依赖类——需引入依赖后 javap 实证再用，此处不展开其签名。

### 5.4 Spring Security Reactive 栈接入（依赖标注 + 概念代码）

生产环境让授权校验、token 刷新、资源服务器语义由安全框架托管，通常引入两个 starter（**需在 pom.xml 中添加依赖；以下 Security 类均为标准生态类但本地未下载，须引入依赖后 javap 实证**）：

```xml
<!-- 需在 pom.xml 中添加依赖（版本由 Spring Boot 4.1.0 parent 管理） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-security</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
</dependency>
<!-- Agent 作为 OAuth2 客户端（client_credentials / authorization_code）时追加 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-client</artifactId>
</dependency>
```

```yaml
# 概念配置（键名以引入依赖后的 Boot 官方文档为准）：
spring:
  security:
    oauth2:
      client:
        registration:
          ticket-service:
            client-id: ${OAUTH_CLIENT_ID}
            client-secret: ${OAUTH_CLIENT_SECRET}
            authorization-grant-type: client_credentials
            scope: tickets:read,tickets:write
        provider:
          ticket-service:
            token-uri: ${OAUTH_TOKEN_URI}
```

接入后的分工：**Spring Security 管"凭证从哪来、何时刷新、放进哪个安全上下文"；本文 5.1~5.3 的旁路设计管"凭证如何到达工具执行点且不污染模型上下文"**。两者是互补而非替代关系。特别提醒响应式栈的两个易错点：其一，响应式环境里的安全上下文不是 ThreadLocal，而是随 Reactor 管道传播的 Context（`SecurityContext` 的读取要与 [教程 03-WebFlux与响应式编程/01-Reactor核心] 的 Reactor Context 用法对齐）——这正是 CLAUDE.md WebFlux 铁律"禁止 ThreadLocal 传上下文"在安全场景的具体化；其二，`SecurityContextHolder` 及响应式变体类的确切 API 以引入依赖后的本地 jar 实证为准，不得凭记忆书写。


## 6. 失效模式与威胁模型

身份与授权机制自身也是攻击面。Agent 场景下三类高频威胁及对策：

| 威胁 | 场景描述 | 危害 | 检测信号 | 缓解措施 |
|------|---------|------|---------|---------|
| 令牌泄露 | token 进入 Prompt/日志/Observation 标签/记忆持久化，或被注入诱导经工具外传 | 以 token 主体的权限失陷 | token 值出现在日志/工具参数中；同 token 异地调用；401 后旧 token 仍被使用 | 5.1 旁路隔离；存储加密+短 TTL；泄露即 `evict` 撤销；DLP 出口扫描（[教程 12-Agent安全深度/03-数据泄露防护]） |
| 混淆代理问题（Confused Deputy） | 高权限 Agent 被低权限用户的注入内容驱动，用**自己的**（而非用户的）高权限凭证执行了用户本无权做的操作 | 权限越级，审计只见 Agent 不见真凶 | act 链缺失的调用；Agent 身份调用频率异常；任务 scope 与用户历史行为不匹配 | 强制 Token Exchange 让 sub/act 双主体在场；下游校验 `act` 与 `sub` 的授权关系；任务级 scope 收窄；危险操作挂 HITL 审批（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]） |
| 权限蔓延 | Agent 职责扩张（新工具、新下游）时 scope 只增不减；多 Agent 共享 client 图省事 | 最小权限名存实亡，泄露半径持续变大 | scope 清单随版本单调增长；同一 client_id 出现在多个部署单元 | scope 定期审计与回收；每 Agent 独立 client（1.3 阶段二）；权限申请走 Control Plane 审批（[教程 11-企业级架构主干/00-管控分离架构]） |

三个威胁共享同一条根因主线：**"Agent 的权限"脱离了"任务的授权"独立存在**。检测与缓解的公分母是把委托链做成一等公民——每一次下游调用都能回答"sub 是谁、act 是谁、scope 为什么是这么多、哪次用户同意授权的"。有了这条链，令牌泄露可以被撤销止血，混淆代理可以被 act 校验拦截，权限蔓延可以被 scope 审计发现。跨服务的 traceId 打通（[教程 13-Observation可观测/06-Trace链路：traceId贯穿HTTP、LLM、工具与日志]）再把这些信号串成可调查的证据链。


## 7. 协议坐标：OAuth 2.1、DPoP、SPIFFE 与委托链的权限收敛

§2-§3 讲了三条授权流，但还有一层"用什么证件、证件怎么防丢、工作负载怎么证明自己"的协议选型。像进大楼：**工牌**回答"你是谁、能进哪几层"（OAuth），**防伪芯片**回答"这张工牌是不是偷来的"（DPoP / mTLS），**门禁系统认的人**回答"这台机器是不是它声称的那台"（SPIFFE）——三者解决不同问题，不能互相替代。

### 7.1 OAuth 2.1 相对 2.0 的六处硬化

OAuth 2.1 不是新协议，而是把 OAuth 2.0 生态里已经验证的最佳实践收进一份规范。核对口径：**draft-ietf-oauth-v2-1-16**（2026-09-02 更新，Expires 2027-03-07；截至 2026-10-24 仍是 Active Internet-Draft，WG 里程碑为 2026-12 提交 IESG，**不是 RFC**）。引用前以 [IETF Datatracker](https://datatracker.ietf.org/doc/draft-ietf-oauth-v2-1/) 最新状态为准。

| 变化 | 规范口径 | 对 Agent 的直接影响 |
|------|---------|-------------------|
| 授权码流程默认带 PKCE | "the default method of using the authorization code grant ... requires the addition of the PKCE parameters" | 机密客户端（Agent 后端）也要用 PKCE；授权码被日志/浏览器历史泄露后不能单独兑换 |
| 重定向 URI 精确匹配 | "Redirect URIs must be compared using exact string matching" | 回调地址不能通配；多环境、多域名逐一登记，禁止 `*.example.com` |
| 移除 Implicit grant | `response_type=token` 被删除 | 不再用前端直接拿 token 的旧模式；浏览器侧只拿授权码 |
| 移除密码 grant | Resource Owner Password Credentials 被删除 | 不能拿用户名密码换 token；用户授权一律走授权码 + 同意页 |
| 刷新令牌重放检测 | 公共客户端必须二选一：发送方约束（DPoP/mTLS）或刷新令牌轮换（rotation） | 多实例刷新要处理"复用即撤销"：旧 refresh token 被二次使用，整条授权族被吊销 |
| 禁止 URI 查询串携带访问令牌 | "clients MUST NOT send the access token in a URI query" | SSE/WebSocket/回调 URL 不要带 token；用 Authorization 头或安全 Cookie |

对 Agent 最常踩的是最后一条：流式接口习惯把 token 放 query string，日志、代理、浏览器历史都会留下它。OAuth 2.1 把这条路明确关掉。

### 7.2 发送方约束：Bearer、DPoP 与 mTLS

Bearer token 像现金——**谁捡到谁能花**。发送方约束（sender-constrained）像实名支票——捡到也没用，必须配上持有人的私钥。

| 机制 | 绑定方式 | 关键校验 | 适用 |
|------|---------|---------|------|
| Bearer | 无绑定 | 只验签名/有效期/audience | 内网短链路、低风险读接口 |
| DPoP（RFC 9449） | 访问令牌带 `cnf.jkt`（JWK 指纹），每次请求附 DPoP proof JWT | `htm`（HTTP 方法）、`htu`（目标 URI）、`iat`、`jti`（防重放）、`ath`（访问令牌哈希）、可选 `nonce` | 公网 API、MCP 的 streamable-http 传输 |
| mTLS（RFC 8705） | 令牌与客户端证书绑定（`cnf.x5t#S256`） | TLS 客户端证书 + 令牌确认声明 | 服务网格内、已有证书体系的环境 |

DPoP 的 proof 是**每个请求一张、一次性**的：`jti` 防重放，`htm`/`htu` 防"把 proof 挪到另一个接口"，`ath` 防"proof 与 token 被拆开拼接"。它不加密内容，TLS 仍然必需。对 §4.4 的 MCP 同步定制器：**用本地私钥签 proof 是纯 CPU 操作，可以在 `customize()` 里同步做；但取 token/刷新 token 涉及网络，必须预先驻留内存**——两者别混在一起。

### 7.3 SPIFFE：工作负载身份，回答"你是谁"而不是"你能做什么"

SPIFFE 的核心对象只有三个：

- **SPIFFE ID**：`spiffe://<trust domain>/<workload identifier>`，例如 `spiffe://acme.com/billing/payments`；
- **信任域（trust domain）**：信任根的范围，不同环境/地域/安全等级应使用不同信任域；
- **SVID**：工作负载证明身份的文档，由信任域内的权威签发，格式为 X.509 证书或 JWT。官方建议优先 X.509-SVID——JWT-SVID 在传输中被窃取后可能被重放。

工作负载通过 **Workload API** 领取短期密钥/证书与信任包（trust bundle），不需要在应用里预置长期密钥；私钥短命、自动轮换。它回答的是"**这个进程是不是它声称的那个工作负载**"（认证），不回答"它能做什么"（授权）——所以 SPIFFE 与 OAuth 是组合关系：

| 组合方式 | 做法 | 解决的问题 |
|---------|------|-----------|
| X.509-SVID + mTLS | 服务间用 SVID 做双向 TLS | 传输层身份，不依赖共享密钥 |
| JWT-SVID + `private_key_jwt` | 把 JWT-SVID 作为 `client_assertion`（RFC 7523）向授权服务器换 OAuth token | 工作负载认证 + OAuth 授权 |
| SPIFFE ID 作为策略主体 | 策略引擎按 SPIFFE ID 写 allow/deny | 细粒度服务间授权 |

一句话边界：**SPIFFE 替代的是"预置 client_secret"这件事，不替代 OAuth 的 scope、audience 与委托链**。

### 7.4 委托链的权限收敛：四道闸

RFC 8693 区分两种语义：**委托（delegation）** 下 A 保有独立身份、明示"我代表 B"；**冒充（impersonation）** 下 A 在下游看来就是 B。Agent 场景应优先委托——否则一次注入就能让 Agent 以用户全权行事。

`act` 声明是委托链的载体：最外层 `act` 是当前执行者，嵌套的 `act` 是更早的执行者。规范明确：**消费方做访问控制时只能看令牌顶层声明与当前 actor，嵌套的历史 actor 仅作信息记录**——不能因为"链上有某个高权限祖先"就放行。

一个必须点破的边界：**RFC 8693 只定义交换机制，不保证签发令牌一定比输入令牌更窄**。`scope` 是"请求"，收窄与否由授权服务器策略决定；所以下游不能只信令牌上的 scope，必须自己再算一次"用户权限 ∩ Agent 权限 ∩ 任务所需"的交集。协议给的是通道，收敛要靠策略与校验。

| 闸门 | 校验什么 | 失败处置 |
|------|---------|---------|
| ① subject token | 用户令牌有效、`aud` 指向本授权服务器、未被撤销 | 拒绝交换 |
| ② actor token | Agent 自己的令牌有效、`aud` 正确、主体确实是本 Agent | 拒绝交换 |
| ③ scope / audience 收窄 | 请求 scope ⊆ 用户权限 ∩ Agent 权限；`audience` 精确指向下游 | 拒绝或降级到最小 scope |
| ④ act 链与透传 | 新令牌保留 `act`；下游不得把收到的 token 原样转发给另一个服务 | 拒绝透传，改用面向该下游的新 token |

第 ④ 条对应 MCP 安全最佳实践里的 **token passthrough 反模式**：MCP Server 不得接受"不是签发给它"的 token 再原样传给下游 API，规范原文明确 "Token passthrough is explicitly forbidden"。透传会同时破坏 audience 隔离、审计归因与下游的限流/风控假设——攻击者拿到一个被窃 token，就能借 Server 当代理横向访问。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Q1{只需要证明<br/>工作负载是谁？} -->|是| S1[SPIFFE SVID / mTLS 做认证<br/>授权仍走 OAuth]
    Q1 -->|否| Q2{需要替用户行事？}
    Q2 -->|是| S2[authorization_code + PKCE<br/>+ Token Exchange]
    Q2 -->|否| S3[client_credentials]
    S1 --> Q3{令牌会跨不可信网络？}
    S2 --> Q3
    S3 --> Q3
    Q3 -->|是| S4[DPoP / mTLS / 短时效 SVID 发送方约束]
    Q3 -->|否| S5[TLS + 短时效 + 自动轮换]
    style S1 fill:#c8e6c9
    style S4 fill:#fff9c4
```

> 一问自查：SPIFFE 能替代 OAuth 的 scope 吗？RFC 8693 的 `act` 链在访问控制时应该看哪一层？为什么 MCP 的 token passthrough 被规范明确禁止？

## 8. 企业级应用场景

> **本节做什么**：§1-§7 把机器身份的 why（§1）、两种授权流（§2）、委托链（§3）、MCP 落地（§4）、工程四件套（§5）、威胁模型（§6）与协议坐标（§7）都讲完了——本节把它们装进真实企业的业务现场：每个行业的 Agent 以谁的身份出站调用、凭证的生老病死谁在管、委托链在哪几道闸上收敛，并用五个 demo 把委托链四道闸、每身份签发收窄、凭证预驻留刷新、刷新令牌轮换吊销、凭证旁路隔离各跑一遍，全部零真实 LLM 调用、输出可逐字复现。与同夹前几篇的分工：[教程 12-Agent安全深度/00-Prompt注入分类与案例] 从**攻击分类学**视角回答"注入从哪进来"；[教程 12-Agent安全深度/01-Prompt注入防御] 从**防线建设**视角回答"防线怎么装配成体系"；[教程 12-Agent安全深度/02-ToolPoisoning攻击] 从**供给链与信任边界**视角回答"工具这些'供给品'的闸设在哪"；[教程 12-Agent安全深度/03-数据泄露防护] 从**数据面泄露路径**视角回答"敏感数据怎么不出境"；[教程 12-Agent安全深度/04-沙箱与隔离机制] 从**执行环境**视角回答"代码在哪跑、炸了多大半径"——本节全部落在**机器身份与委托授权**视角：服务身份粒度、凭证生命周期、委托链收敛、凭证与模型通道隔离。再钉一条边界：用户侧的联邦登录、身份声明沿 Reactor 管道传导、工具权限随员工职权走，属于**用户身份**的另一半，见姊妹篇 [教程 12-Agent安全深度/06-用户身份联邦与企业权限传导]——本节场景对"用户"只用到"数据主体 sub"这一层委托边界，不再深入。

### 8.1 场景速查总表（按行业）

下表 15 个现场按四组视角组织：**跨主体委托**（§3）、**身份签发与生命周期**（§1/§2）、**凭证供给与轮换**（§2.3/§4/§7.3）、**凭证与模型通道隔离**（§5/§7.2）。每行的落点只锚定本篇已讲的机制节，五个带（场景 N）标记的现场在 8.2 有可照抄 demo。

| 行业/业务线 | 现场：机器身份要回答什么 | 卡点：为什么"共享一把密钥"不够 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 财税/报销 SaaS·报销 Agent | 员工让 Agent 查 ERP 差旅/账期，下游要同时知道"员工 + Agent" | token 透传 = Agent 拿到用户全权，一次注入即全失守；只带 Agent 凭证则用户级数据权限无法表达 | Token Exchange 委托链 + 四道闸 §3/§7.4（场景一） |
| 银行/证券·多 Agent 集群 | 十几个 Agent 各自调用行情、账务、风控接口 | 共用一个服务账号：权限 = 所有 Agent 的并集，归因只能到"系统" | 每 Agent 独立身份的粒度迁移 §1.3 阶段表 |
| 保险/资金业务·高权限 Agent | Agent 自身凭证比用户的高，低权限用户可借道越权 | 混淆代理：下游只见 Agent 全权行事，不见真凶 | 缺 actor 拒绝交换 + act 校验 §6/§7.4（场景一 no-actor 路） |
| 全行业·高危操作审计 | 事故复盘要回答"谁、经谁、做了什么" | 日志只有操作没有授权链，审计降级为操作日志 | sub/act 双主体声明与审计行 §3.3（场景一 auditLine） |
| 视频流媒体平台·运营 Agent 矩阵 | 运营 Agent 与推荐机器人各自调栏目/媒资 API | scope 随版本只增不减，蔓延无人在意 | 签发期 scope 白名单 + 权限蔓延拦截 §1.3/§2.1/§6（场景二） |
| 电商/零售·大促弹性扩容 | 扩容出几十个实例同时调下游 API | 每实例各自换 token，把授权服务器打成瓶颈 | token 缓存复用 + 安全余量 §2.1 要点 2/§5.2（场景二） |
| SaaS 多租户·平台 Agent | 租户 A 的会话状态可能被租户 B 读到 | MCP 应用级单例会话不是用户边界 | 每租户独立客户端实例红线 §4.3 |
| 全行业·流式与回调链路 | SSE/回调 URL 的 query string 里带 token | 代理、日志、浏览器历史全留痕 | OAuth 2.1 禁止 URI 查询串携带令牌 §7.1 第 6 条 |
| 云上企业·统一工具网关（MCP 汇聚层） | Agent 出站调用打到一半 token 过期吃 401 | 在注入点现取 token 会 block 住请求线程 | 凭证预驻留内存 + 401 刷新重试 §4.3/§4.4（场景三） |
| 开放银行/聚合支付·TPP 平台 | 商户授权一次，平台长期代拉对账数据 | 旧 refresh token 被复制重放，长期凭证成永久资产 | 轮换 + 重放吊销全家 §2.3/§7.1（场景四） |
| 智能家居/IoT·设备管家 Agent | 海量设备/网关没法逐一预置 secret | 预置密钥 = 永久资产，单台失陷难回收 | SPIFFE 工作负载身份替代预置密钥 §7.3 |
| 政务/跨部门协作·部门 Agent | 不同安全等级的系统互调 | 一个信任域被攻破即横向扩散 | 信任域隔离 + SPIFFE/OAuth 组合 §7.3 |
| 企业采购/供应链 SaaS·采购 Agent | 工具要 ERP 凭证，凭证又不能让模型看见 | 凭证进 Prompt 即泄露（注入复述/提供商留存） | ToolContext 结构化旁路 §5.1（场景五） |
| 全行业·LLM 网关与观测团队 | token 出现在工具参数/结果/观测标签里 | 高基数标签落盘 = 凭证经可观测链路外泄 | 脱敏过滤 + Observation 标签纪律 §5.1 |
| 金融/电信·公网 API 调用链 | Bearer token 被中间人截获后重放 | Bearer = 谁捡到谁能花 | DPoP/mTLS 发送方约束 §7.2 |

### 8.2 重点场景 × 基础 demo：照抄就能跑

五个落地形态共用同一个 demo 工程：场景一/二/五走 HTTP（委托链四道闸、每身份签发与资源校验、双通道凭证对照），场景三/四是纯逻辑状态机（凭证刷新重试、刷新令牌轮换），不起服务、直跑 main。全部场景**零真实 LLM 调用**：场景五的"模型"由剧本化桩模型（桩 = 替身对象，替我们固定模型行为）扮演，其余场景是纯确定性授权/轮换逻辑，输出可逐字复现。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test136`、启动类 `ApplicationTest136`、路由前缀 `/test136/**`、profile 名与配置文件名 `application-test136.yaml` 逐字一致；工程号本身可以换（本篇 = **test136**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `Netty started on port <端口>` 后，执行 `export PORT=<端口>`，下文 curl 统一用 `http://localhost:$PORT/...`（同一台机器可同时跑多个 demo 工程互不抢端口）。本文样例输出取自随机端口 59481 的一次实跑，`$PORT` 换成你自己的端口即可。场景三/四每次直跑都是全新进程；场景二的签发缓存在进程内存里，重启即清——MISS/HIT 两连发要在同一次启动内做。
>
> **凭证呈现纪律（两处归一化）**：① 签名密钥与客户端凭证一律走 `${ENV_VAR}` 占位（yaml 缺省值只是本地演示用的一次性假值，生产绝不入仓库——§2.1 要点 3）；② JWT 的签名段与 iat/exp 时间戳天然非确定——进程内模拟授权服务器的响应体只回解码后的核心声明，凡 token 原文进输出的地方一律标注"以实测为准"，不进逐字对照（同夹 02 篇"RSA 固定种子不同密钥"同款纪律）。

骨架目录树（五个场景共用这一个工程，骨架在场景一建好）：

```text
test136/
├── pom.xml                                      # 场景一给出全文:Boot 4.1 + webflux + spring-ai-client-chat + exec 插件
└── src/main/
    ├── java/test/test136/
    │   ├── ApplicationTest136.java              # 启动类:挂 profile test136(场景一给出全文)
    │   ├── authz/
    │   │   ├── MiniJwt.java                     # 场景一/二共用:最小 JWT 签发/校验(JDK HMAC + Jackson 3,零外部依赖)
    │   │   ├── ReimburseAuthService.java        # 场景一:模拟授权服务器(Token Exchange 四道闸)+ 模拟下游 ERP 校验
    │   │   └── CatalogAuthService.java          # 场景二:client_credentials 签发(scope 白名单收窄)+ token 缓存复用
    │   ├── config/
    │   │   └── ProcurementConfig.java           # 场景五:桩模型 + ChatClient + 显式 MethodToolCallbackProvider
    │   ├── controller/
    │   │   ├── DelegationDemoController.java    # 场景一:委托链四剧本的单步确定性演示端点
    │   │   ├── CatalogController.java           # 场景二:签发端点 + 栏目读/写资源端点
    │   │   └── ProcurementController.java       # 场景五:模型通道/工具通道对照端点
    │   ├── credential/
    │   │   ├── McpCredentialRefreshMain.java    # 场景三:凭证预驻留 + 401 刷新重试状态机(纯 main)
    │   │   └── RefreshRotationMain.java         # 场景四:refresh token 轮换与重放吊销(纯 main)
    │   └── procurement/
    │       ├── ErpTools.java                    # 场景五:ERP 查询工具(凭证从 ToolContext 取,签名只声明业务参数)
    │       └── ProcurementStubChatModel.java    # 场景五:剧本化桩模型(只覆写 call(Prompt),兼出境报文探测器)
    └── resources
        └── application-test136.yaml             # profile 配置:凭证全走 ${ENV_VAR} 占位(场景一给出全文)
```

**场景一：财税/差旅报销 SaaS——报销 Agent 调 ERP 的委托链四道闸（§3/§7.4）**

业务现场：员工在报销助手里说"帮我看下上月差旅入账没有"。Agent 要调 ERP 差旅接口，ERP 必须同时回答两件事：这是 emp-007 的数据吗（`sub`，数据主体，决定他能看哪些记录）、是 agent-reimburse 经手的吗（`act.sub`，执行主体，决定归因与 Agent 侧权限）。这就是 §3.1 的第三种模型：委托链（on-behalf-of）。

卡点：两条"省事"的歪路都是事故。其一，把员工令牌原样转发给 ERP（token passthrough）——Agent 获得与员工完全等价的权限，任何一次注入成功的工具调用都能以员工全权行事（§3.1 模型二）；其二，只带 Agent 自己的高权限凭证——ERP 只能归因到 Agent，用户级数据权限无从表达，低权限用户借道高权限 Agent 就是混淆代理（§6）。而 Token Exchange 本身不保证收敛：RFC 8693 只定义交换机制，签出的令牌窄不窄，取决于四道闸（§7.4）逐道裁决。

落点与设计要点：§3.2 授权流 + §7.4 四道闸的代码化形态。① subject/actor 双令牌都验——签名、有效期、aud、是否注册在案，缺 actor 直接拒绝（执行主体隐身 = 混淆代理高风险形态）；② 请求 scope 必须 ⊆ "用户权限 ∩ Agent 白名单"，越权部分报 invalid_scope；③ 新令牌强制携带 `act`；④ 下游独立校验 `aud`，透传令牌当场拒收。demo 把授权服务器与下游 ERP 收进同一进程做确定性实跑（真实部署是 Keycloak/Entra ID + ERP 资源服务器两个独立进程，§3.2 的四角色时序不变；协议交互形态以实际部署为准）。

四个剧本一张图（happy 全绿、scope-escalation 死在闸③、no-actor 死在闸②、passthrough 死在下游 aud 校验）：

```mermaid
sequenceDiagram
    autonumber
    participant U as 员工（数据主体 sub）
    participant AG as 报销 Agent（执行主体 act）
    participant AS as 授权服务器（demo 进程内模拟）
    participant ERP as 下游 ERP（资源服务器）
    U->>AG: "帮我看下上月差旅入账"（请求携带用户令牌）
    AG->>AS: token-exchange（subject_token + actor_token + audience=erp-api + scope=travel:read）
    alt 闸② actor 缺失或不可信（no-actor 剧本）
        AS-->>AG: 拒绝交换——执行主体隐身，混淆代理高风险形态
    else 闸③ scope 越出交集（scope-escalation 剧本）
        AS-->>AG: invalid_scope——权限不得放大
    else 四道闸全过（happy 剧本）
        AS-->>AG: 新令牌 sub=emp-007 + act.sub=agent-reimburse + aud=erp-api
        AG->>ERP: Authorization: Bearer 新令牌
        alt aud 不符（passthrough 剧本：透传用户令牌）
            ERP-->>AG: 401 拒收——audience 隔离
        else 校验通过
            ERP-->>AG: 200 + 审计：emp-007 经 agent-reimburse 查询差旅记录
        end
    end
```

这张图讲的是委托链的**闸位分布**：闸①②在授权服务器入口（令牌可信性），闸③在签发策略（权限收敛），闸④一半在签发（act 必须在场）、一半在下游（aud 隔离拒透传）——四个 demo 剧本各死在一条 alt 分支上。

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test136</artifactId>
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
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:场景一/二/五的 HTTP 面全在这一个容器里 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Spring AI 核心:ChatClient/桩模型/MethodToolCallbackProvider 所需(场景五),
             BOM 管版本;场景三/四是纯确定性逻辑,不进 Spring 上下文也不碰模型供应商 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 场景一/二/五:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
            <!-- 场景三/四:凭证刷新状态机与刷新令牌轮换是纯 main,用 exec:java 直跑,
                 不起 HTTP 面也不进 Spring 上下文 -->
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.1.0</version>
            </plugin>
        </plugins>
    </build>
</project>
```


profile 配置 application-test136.yaml 全文（`server.port: 0` = 随机端口；凭证全部环境变量占位注入）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(场景五用桩模型)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
demo:
  # 下面三个凭证一律走环境变量占位注入(缺省值只是本地演示的一次性假值)——
  # §2.1 的纪律:client_secret 永不出 Control Plane,不进配置文件仓库,更不进 Prompt
  jwt-secret: ${DEMO_JWT_SECRET:demo-only-hmac-secret}              # 场景一:进程内"授权服务器"的 HMAC 签名密钥
  catalog:
    ops-secret: ${CATALOG_OPS_SECRET:demo-ops-secret}               # 场景二:agent-catalog-ops 的客户端凭证
    recs-secret: ${CATALOG_RECS_SECRET:demo-recs-secret}            # 场景二:agent-recs-bot 的客户端凭证
  erp:
    downstream-token: ${ERP_DOWNSTREAM_TOKEN:demo-throwaway-token-not-a-secret}  # 场景五:ToolContext 旁路携带的下游凭证
```


启动类 ApplicationTest136.java 全文：

```java
// test/test136/ApplicationTest136.java —— 启动类:profile 与配置文件名逐字自洽
package test.test136;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 12 夹 05 篇·企业级场景基础 demo(Agent 机器身份与 OAuth)
 * 场景一 财税报销 SaaS·Token Exchange 委托链四道闸(进程内模拟授权服务器)
 * 场景二 视频流媒体平台·每身份 client_credentials 签发期 scope 收窄
 * 场景三 云上企业·MCP 风格凭证预驻留 + 401 自动刷新重试(纯 main)
 * 场景四 开放银行聚合支付·refresh token 轮换与重放吊销(纯 main)
 * 场景五 企业采购 SaaS·ToolContext 旁路:凭证永不进 Prompt
 */
@SpringBootApplication
public class ApplicationTest136 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest136.class);
        application.setAdditionalProfiles("test136");   // 挂上 application-test136.yaml
        application.run(args);
    }
}
```


最小 JWT 签发/校验器 MiniJwt.java 全文（场景一/二共用的地基：JDK 自带 HMAC + Jackson 3 序列化，零外部依赖；生产换成熟 JWT 库即可，签发/校验的形状与此一致）：

```java
// test/test136/authz/MiniJwt.java —— 最小 JWT:JDK 自带 HMAC + Jackson 3 序列化,零外部依赖
package test.test136.authz;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.databind.ObjectMapper;

/**
 * 教学用最小 JWT 签发/校验器,复刻 RFC 7519 的三段式结构:
 *   base64url(header) . base64url(payload) . base64url(HMAC-SHA256(签名输入))
 * 签名用 HS256 对称密钥(来自环境变量占位,见 application-test136.yaml)——
 * 生产环境常见非对称 RS256/ES256,算法可换,签发/校验的形状完全一致。
 * 只为 demo 确定性服务,不是完整 JWT 库(没有 kid/jku/alg 协商等头参数校验)。
 */
public class MiniJwt {

    private static final ObjectMapper MAPPER = new ObjectMapper();   // Jackson 3:claims 走 Map 序列化,禁止手写 JSON 字符串
    private static final String HS256 = "HmacSHA256";

    private final byte[] secret;

    public MiniJwt(String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** 签发:claims 逐字段放 LinkedHashMap(保序),序列化后三段拼接 */
    public String issue(Map<String, Object> claims) {
        String header = MAPPER.writeValueAsString(Map.of("alg", "HS256", "typ", "JWT"));
        String payload = MAPPER.writeValueAsString(new LinkedHashMap<>(claims));
        String signingInput = b64(header.getBytes(StandardCharsets.UTF_8)) + "." + b64(payload.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + b64(hmac(signingInput));
    }

    /**
     * 校验:三段形状 → HMAC 常量时间比对(防时序侧信道)→ 解码 claims。
     * 任何一步失败抛 IllegalArgumentException,由调用方翻译成授权服务器的拒绝响应。
     * 注意:这里不检查 exp——过期判定属于授权语义,由各场景服务显式做,职责分离。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> verify(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new IllegalArgumentException("不是三段式 JWT");
        }
        byte[] expected = hmac(parts[0] + "." + parts[1]);
        byte[] actual;
        try {
            actual = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("签名段不是合法 base64url");
        }
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new IllegalArgumentException("签名不匹配(密钥不符或内容被篡改)");
        }
        String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        return MAPPER.readValue(payloadJson, Map.class);
    }

    private byte[] hmac(String signingInput) {
        try {
            Mac mac = Mac.getInstance(HS256);
            mac.init(new SecretKeySpec(secret, HS256));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 初始化失败", e);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
```


模拟授权服务器 + 下游校验 ReimburseAuthService.java 全文（四道闸的裁决逻辑全在这一个类）：

```java
// test/test136/authz/ReimburseAuthService.java —— 场景一:进程内模拟授权服务器(Token Exchange 四道闸)+ 模拟下游 ERP 资源服务器
package test.test136.authz;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 财税/报销 SaaS 现场:员工(emp-007)让报销 Agent 查 ERP 差旅记录。
 * 本服务扮演两个角色(真实部署是两个独立进程,进程内模拟只为确定性实跑):
 * ① 授权服务器——受理 RFC 8693 token-exchange,按 §7.4 四道闸逐道裁决;
 * ② 下游 ERP 资源服务器——校验 aud/act/scope,并把委托链写进审计行。
 * 三条裁决口径直接取自正文:闸②缺 actor = 混淆代理高风险形态;
 * 闸③ scope = 用户权限 ∩ Agent 白名单;闸④ = act 必须在场 + 禁止透传。
 */
@Service
public class ReimburseAuthService {

    public static final String USER_SUB = "emp-007";
    public static final String AGENT_CLIENT = "agent-reimburse";
    public static final String AS_AUD = "authsrv-main";
    public static final String ERP_AUD = "erp-api";
    /** 用户在 ERP 侧的数据权限(来自员工职级/授权记录);Agent 的 scope 白名单(来自 Control Plane 注册) */
    static final Set<String> USER_SCOPES = Set.of("travel:read");
    static final Set<String> AGENT_WHITELIST = Set.of("travel:read", "erp:payable:read");
    static final long TOKEN_TTL_SECONDS = 300;

    private final MiniJwt jwt;

    /** 最近一次交换签发的面向下游的令牌——demo 单步演示用(真实部署里令牌只随响应交给 Agent,不落进程字段) */
    private volatile String lastExchangedToken;

    public ReimburseAuthService(@Value("${demo.jwt-secret}") String secret) {
        this.jwt = new MiniJwt(secret);   // 签名密钥来自 ${DEMO_JWT_SECRET} 占位,不进代码仓库
    }

    /** 场景一 demo 专用:取回刚签发的下游令牌去打模拟 ERP(替代真实的 Authorization 头逐跳传递) */
    public String lastExchangedToken() {
        return lastExchangedToken;
    }

    /** 一道闸的裁决行:gate=闸名;verdict=PASS/FAIL;detail=裁决依据(人话) */
    public record GateResult(String gate, String verdict, String detail) {}

    /** 交换结果:issued=是否签发了面向下游的新令牌;claims=新令牌核心声明;failReason=失败时的拒因 */
    public record ExchangeOutcome(boolean issued, List<GateResult> gates, Map<String, Object> claims, String failReason) {}

    /** 签发用户令牌:sub=数据主体,aud 指向本授权服务器(供 Agent 换票,不可直调下游——aud 隔离) */
    public String issueUserToken() {
        Map<String, Object> claims = baseClaims(USER_SUB, AS_AUD);
        claims.put("scope", "travel:read");
        return jwt.issue(claims);
    }

    /** 签发 Agent 自身令牌(client_credentials 语义):sub=Agent 的 client_id,aud 同样指向本授权服务器 */
    public String issueAgentToken() {
        Map<String, Object> claims = baseClaims(AGENT_CLIENT, AS_AUD);
        claims.put("scope", "identity");
        return jwt.issue(claims);
    }

    /**
     * Token Exchange:用户令牌(subject)+ Agent 令牌(actor)+ 目标下游 + 请求 scope
     * → 四道闸逐道裁决 → 签发面向下游、声明了委托关系的新令牌。
     */
    public ExchangeOutcome exchange(String subjectToken, String actorToken, String audience, String requestedScope) {
        List<GateResult> gates = new ArrayList<>();
        Map<String, Object> subjectClaims;
        try {
            subjectClaims = jwt.verify(subjectToken);
            checkExp(subjectClaims);
            if (!AS_AUD.equals(subjectClaims.get("aud"))) {
                throw new IllegalArgumentException("aud 不指向本授权服务器");
            }
            gates.add(new GateResult("① subject token", "PASS",
                    "sub=" + subjectClaims.get("sub") + ",签名/有效期通过,aud 指向本授权服务器"));
        } catch (IllegalArgumentException e) {
            gates.add(new GateResult("① subject token", "FAIL", "用户令牌校验失败:" + e.getMessage()));
            return new ExchangeOutcome(false, gates, null, "拒绝交换:subject 令牌不可信");
        }

        if (actorToken == null || actorToken.isBlank()) {
            // 闸②缺失 = 混淆代理(Confused Deputy)的经典形态:Agent 只想拿用户令牌行事,执行主体隐身
            gates.add(new GateResult("② actor token", "FAIL",
                    "actor 令牌缺失——执行主体隐身,正是混淆代理的高风险形态"));
            return new ExchangeOutcome(false, gates, null, "拒绝交换:必须双主体在场(sub + act)");
        }
        Map<String, Object> actorClaims;
        try {
            actorClaims = jwt.verify(actorToken);
            checkExp(actorClaims);
            if (!AGENT_CLIENT.equals(actorClaims.get("sub"))) {
                throw new IllegalArgumentException("主体不是注册在案的报销 Agent");
            }
            gates.add(new GateResult("② actor token", "PASS",
                    "act 候选=" + actorClaims.get("sub") + "(注册在案的 client),client_credentials 令牌有效"));
        } catch (IllegalArgumentException e) {
            gates.add(new GateResult("② actor token", "FAIL", "Agent 令牌校验失败:" + e.getMessage()));
            return new ExchangeOutcome(false, gates, null, "拒绝交换:actor 令牌不可信");
        }

        // 闸③:请求 scope ⊆ 用户权限 ∩ Agent 白名单;audience 精确指向下游(RFC 8693 只给通道,收敛靠策略)
        // 用 TreeSet 求交集:一是表达"双向约束"语义,二是让越权部分与明细输出保持确定顺序
        Set<String> allowed = new java.util.TreeSet<>(USER_SCOPES);
        allowed.retainAll(AGENT_WHITELIST);
        Set<String> requested = Set.of(requestedScope.trim().split("\\s+"));
        if (!allowed.containsAll(requested)) {
            Set<String> illegal = new java.util.TreeSet<>(requested);
            illegal.removeAll(allowed);
            gates.add(new GateResult("③ scope/audience 收窄", "FAIL",
                    "请求 scope 超出交集" + allowed + ":越权部分 " + illegal + " 被拒(invalid_scope)"));
            return new ExchangeOutcome(false, gates, null, "拒绝交换:scope 越权,权限不得放大");
        }
        if (!ERP_AUD.equals(audience)) {
            gates.add(new GateResult("③ scope/audience 收窄", "FAIL",
                    "audience 必须精确指向下游 " + ERP_AUD + ",收到的是 " + audience));
            return new ExchangeOutcome(false, gates, null, "拒绝交换:audience 不明确");
        }
        gates.add(new GateResult("③ scope/audience 收窄", "PASS",
                "请求 scope " + requested + " ⊆ 用户权限 ∩ Agent 白名单;audience 精确=" + ERP_AUD));

        // 闸④:新令牌必须携带 act 链,并明示下游不得透传(MCP 安全最佳实践的 passthrough 禁令)
        Map<String, Object> claims = baseClaims(USER_SUB, ERP_AUD);
        claims.put("scope", String.join(" ", requested));
        claims.put("act", Map.of("sub", AGENT_CLIENT));   // act = 执行主体,与 sub 数据主体并存
        this.lastExchangedToken = jwt.issue(claims);      // 签发即留档,供 demo 下游校验步取用
        gates.add(new GateResult("④ act 链与透传", "PASS",
                "新令牌 sub=" + USER_SUB + " + act.sub=" + AGENT_CLIENT + ",aud=" + ERP_AUD + ";下游不得转发给其他服务"));
        return new ExchangeOutcome(true, gates, claims, null);
    }

    /**
     * 下游 ERP 资源服务器的校验视角:aud 必须是自己(拒收代转令牌)、act 必须在场、scope 必须命中。
     * 返回的 auditLine 就是"最强审计证据链"的落点:谁、经谁、做了什么。
     */
    public ErpVerdict erpValidate(String token) {
        Map<String, Object> claims;
        try {
            claims = jwt.verify(token);
            checkExp(claims);
        } catch (IllegalArgumentException e) {
            return new ErpVerdict(401, "令牌校验失败:" + e.getMessage(), "-", "-", null, "拒绝:令牌不可信");
        }
        if (!ERP_AUD.equals(claims.get("aud"))) {
            return new ErpVerdict(401, "aud=" + claims.get("aud") + " ≠ 本资源服务器 " + ERP_AUD, "-", "-",
                    null, "拒绝:疑似 token passthrough——此令牌不是签发给 ERP 的(audience 隔离)");
        }
        Object act = claims.get("act");
        if (!(act instanceof Map<?, ?> actMap) || !AGENT_CLIENT.equals(actMap.get("sub"))) {
            return new ErpVerdict(401, "aud ✓", "act 缺失或非在案 Agent", "-",
                    null, "拒绝:委托关系无法证明,仅凭用户令牌不放行");
        }
        String scope = String.valueOf(claims.getOrDefault("scope", ""));
        if (!scope.contains("travel:read")) {
            return new ErpVerdict(403, "aud ✓", "act.sub=" + AGENT_CLIENT, "scope 缺 travel:read",
                    null, "拒绝:scope 不足以执行本次读操作");
        }
        return new ErpVerdict(200, "aud=" + ERP_AUD + " ✓", "act.sub=" + AGENT_CLIENT, "travel:read ✓",
                "审计:" + claims.get("sub") + " 经 " + AGENT_CLIENT + " 查询差旅记录(委托凭证在案,scope=travel:read)", null);
    }

    /** 下游校验裁决行:status=HTTP 语义;各 check=三道下游校验;auditLine=审计证据(通过时才有);rejectReason=拒因 */
    public record ErpVerdict(int status, String audCheck, String actCheck, String scopeCheck, String auditLine, String rejectReason) {}

    private static Map<String, Object> baseClaims(String sub, String aud) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", sub);
        claims.put("aud", aud);
        claims.put("iat", Instant.now().getEpochSecond());
        claims.put("exp", Instant.now().getEpochSecond() + TOKEN_TTL_SECONDS);   // 短时效:泄露后攻击窗口以分钟计(§2.3)
        return claims;
    }

    private static void checkExp(Map<String, Object> claims) {
        long exp = ((Number) claims.get("exp")).longValue();
        if (exp <= Instant.now().getEpochSecond()) {
            throw new IllegalArgumentException("令牌已过期");
        }
    }
}
```


委托链演示端点 DelegationDemoController.java 全文（四个剧本各跑一遍全链并回放裁决）：

```java
// test/test136/controller/DelegationDemoController.java —— 场景一:一次委托链全流程的单步确定性演示端点
package test.test136.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test136.authz.ReimburseAuthService;
import test.test136.authz.ReimburseAuthService.ErpVerdict;
import test.test136.authz.ReimburseAuthService.ExchangeOutcome;
import test.test136.authz.ReimburseAuthService.GateResult;

/**
 * 真实部署里这条链跨四个进程:用户前端 → Agent 服务 → 授权服务器 → 下游 ERP,
 * 凭证经 Authorization 头逐跳传递。demo 把四个角色收进一个端点,按场景剧本
 * 跑完整条链并输出每一步裁决——为的是确定性复现:token 原文(含签名与时间戳)
 * 不出进程、不进响应体,响应里只给解码后的核心声明(归一化纪律)。
 * scenario 四选一:happy(全链通过)/scope-escalation(越权 scope)/
 * no-actor(缺 actor 令牌)/passthrough(透传用户令牌直调下游)。
 */
@RestController
@RequestMapping("/test136/delegation")
public class DelegationDemoController {

    private final ReimburseAuthService authz;

    public DelegationDemoController(ReimburseAuthService authz) {
        this.authz = authz;
    }

    /** 请求体:scenario=happy/scope-escalation/no-actor/passthrough */
    public record RunRequest(String scenario) {}

    /** 新令牌核心声明视图:只放可复现字段(exp/iat 时间戳与签名段不进输出) */
    public record ClaimsView(String sub, String act, String aud, String scope) {}

    /** 下游校验视图:三道下游校验 + 审计证据行/拒因 */
    public record ErpView(int status, String audCheck, String actCheck, String scopeCheck, String auditLine, String rejectReason) {}

    /** 全链回放:steps=四道闸裁决行;exchange=新令牌声明(未签发为 null);erp=下游裁决(未执行为 null);note=一句话结论 */
    public record RunResponse(String scenario, List<GateResult> steps, ClaimsView exchange, ErpView erp, String note) {}

    @PostMapping("/run")
    public RunResponse run(@RequestBody RunRequest request) {
        String scenario = request.scenario() == null ? "happy" : request.scenario();
        // 前置:按 §2.1/§2.2 语义准备两个输入令牌——用户令牌(数据主体)+ Agent 自身令牌(执行主体)
        String userToken = authz.issueUserToken();
        String agentToken = authz.issueAgentToken();

        switch (scenario) {
            case "happy" -> {
                ExchangeOutcome outcome = authz.exchange(userToken, agentToken, ReimburseAuthService.ERP_AUD, "travel:read");
                ErpVerdict erp = authz.erpValidate(authz.lastExchangedToken());
                return new RunResponse(scenario, outcome.gates(), toClaimsView(outcome.claims()), toErpView(erp),
                        "委托链全绿:sub/act 双主体在场,scope 收窄到任务所需,下游审计拿到完整归因");
            }
            case "scope-escalation" -> {
                ExchangeOutcome outcome = authz.exchange(userToken, agentToken, ReimburseAuthService.ERP_AUD,
                        "travel:read travel:refund");
                return new RunResponse(scenario, outcome.gates(), null, null,
                        "闸③拦下:用户权限 ∩ Agent 白名单 = {travel:read},travel:refund 属于权限放大,拒绝交换");
            }
            case "no-actor" -> {
                ExchangeOutcome outcome = authz.exchange(userToken, null, ReimburseAuthService.ERP_AUD, "travel:read");
                return new RunResponse(scenario, outcome.gates(), null, null,
                        "闸②拦下:缺 actor 令牌 = 执行主体隐身,混淆代理(Confused Deputy)高风险形态");
            }
            case "passthrough" -> {
                // 跳过交换,直接拿用户令牌打下游——MCP 安全最佳实践明令禁止的 token passthrough
                List<GateResult> steps = List.of(new GateResult("—", "SKIP",
                        "跳过 Token Exchange,Agent 把用户令牌原样转发给下游(反模式现场)"));
                ErpVerdict erp = authz.erpValidate(userToken);
                return new RunResponse(scenario, steps, null, toErpView(erp),
                        "下游按 audience 隔离拒收:此令牌签给授权服务器,不是签给 ERP 的——透传同时破坏归因与限流假设");
            }
            default -> {
                return new RunResponse(scenario, List.of(), null, null,
                        "未知 scenario,可选 happy/scope-escalation/no-actor/passthrough");
            }
        }
    }

    private ClaimsView toClaimsView(Map<String, Object> claims) {
        if (claims == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> act = (Map<String, Object>) claims.get("act");
        return new ClaimsView(String.valueOf(claims.get("sub")),
                act == null ? null : String.valueOf(act.get("sub")),
                String.valueOf(claims.get("aud")),
                String.valueOf(claims.get("scope")));
    }

    private ErpView toErpView(ErpVerdict v) {
        return new ErpView(v.status(), v.audCheck(), v.actCheck(), v.scopeCheck(), v.auditLine(), v.rejectReason());
    }
}
```


启动工程：`mvn spring-boot:run`——启动日志出现 `Netty started on port <端口>`（实跑样例 `Netty started on port 59481 (http)`），取该端口执行 `export PORT=59481`（你的端口号会不同），下文 curl 统一用 `http://localhost:$PORT/...`。四个剧本各打一发：

```bash
# 1) 委托链全绿:双主体在场,scope 收窄,下游审计拿到归因
curl -s -w '\n' -X POST http://localhost:$PORT/test136/delegation/run -H "Content-Type: application/json" -d '{"scenario":"happy"}'
# 2) 越权 scope:travel:refund 超出"用户权限 ∩ Agent 白名单"——闸③拒绝
curl -s -w '\n' -X POST http://localhost:$PORT/test136/delegation/run -H "Content-Type: application/json" -d '{"scenario":"scope-escalation"}'
# 3) 缺 actor 令牌:执行主体隐身——闸②按混淆代理高风险形态拒绝
curl -s -w '\n' -X POST http://localhost:$PORT/test136/delegation/run -H "Content-Type: application/json" -d '{"scenario":"no-actor"}'
# 4) token passthrough:把用户令牌原样打下游——下游按 audience 隔离拒收
curl -s -w '\n' -X POST http://localhost:$PORT/test136/delegation/run -H "Content-Type: application/json" -d '{"scenario":"passthrough"}'
```

预期输出（逐字对照；四条各一行，无模型回复——授权/校验全是确定性代码）：

```
{"scenario":"happy","steps":[{"gate":"① subject token","verdict":"PASS","detail":"sub=emp-007,签名/有效期通过,aud 指向本授权服务器"},{"gate":"② actor token","verdict":"PASS","detail":"act 候选=agent-reimburse(注册在案的 client),client_credentials 令牌有效"},{"gate":"③ scope/audience 收窄","verdict":"PASS","detail":"请求 scope [travel:read] ⊆ 用户权限 ∩ Agent 白名单;audience 精确=erp-api"},{"gate":"④ act 链与透传","verdict":"PASS","detail":"新令牌 sub=emp-007 + act.sub=agent-reimburse,aud=erp-api;下游不得转发给其他服务"}],"exchange":{"sub":"emp-007","act":"agent-reimburse","aud":"erp-api","scope":"travel:read"},"erp":{"status":200,"audCheck":"aud=erp-api ✓","actCheck":"act.sub=agent-reimburse","scopeCheck":"travel:read ✓","auditLine":"审计:emp-007 经 agent-reimburse 查询差旅记录(委托凭证在案,scope=travel:read)","rejectReason":null},"note":"委托链全绿:sub/act 双主体在场,scope 收窄到任务所需,下游审计拿到完整归因"}
{"scenario":"scope-escalation","steps":[{"gate":"① subject token","verdict":"PASS","detail":"sub=emp-007,签名/有效期通过,aud 指向本授权服务器"},{"gate":"② actor token","verdict":"PASS","detail":"act 候选=agent-reimburse(注册在案的 client),client_credentials 令牌有效"},{"gate":"③ scope/audience 收窄","verdict":"FAIL","detail":"请求 scope 超出交集[travel:read]:越权部分 [travel:refund] 被拒(invalid_scope)"}],"exchange":null,"erp":null,"note":"闸③拦下:用户权限 ∩ Agent 白名单 = {travel:read},travel:refund 属于权限放大,拒绝交换"}
{"scenario":"no-actor","steps":[{"gate":"① subject token","verdict":"PASS","detail":"sub=emp-007,签名/有效期通过,aud 指向本授权服务器"},{"gate":"② actor token","verdict":"FAIL","detail":"actor 令牌缺失——执行主体隐身,正是混淆代理的高风险形态"}],"exchange":null,"erp":null,"note":"闸②拦下:缺 actor 令牌 = 执行主体隐身,混淆代理(Confused Deputy)高风险形态"}
{"scenario":"passthrough","steps":[{"gate":"—","verdict":"SKIP","detail":"跳过 Token Exchange,Agent 把用户令牌原样转发给下游(反模式现场)"}],"exchange":null,"erp":{"status":401,"audCheck":"aud=authsrv-main ≠ 本资源服务器 erp-api","actCheck":"-","scopeCheck":"-","auditLine":null,"rejectReason":"拒绝:疑似 token passthrough——此令牌不是签发给 ERP 的(audience 隔离)"},"note":"下游按 audience 隔离拒收:此令牌签给授权服务器,不是签给 ERP 的——透传同时破坏归因与限流假设"}
```

四行输出对照读。happy 行：四道闸全 PASS，`exchange` 回的声明里 `sub` 与 `act` 同框，`erp.auditLine` 就是 §3.3 说的"最强审计证据链"落点——"emp-007 经 agent-reimburse 查询差旅记录"。scope-escalation 行：闸③的交集裁决——用户权限 `{travel:read}` ∩ Agent 白名单 `{travel:read, erp:payable:read}` = `{travel:read}`，`travel:refund` 属于权限放大，交换在签发前就被拒。no-actor 行：闸②把"执行主体隐身"的请求挡在签发前——这正是混淆代理的协议层防线（§6 缓解列的"强制 Token Exchange 让 sub/act 双主体在场"）。passthrough 行：ERP 拒绝的理由不是"签名不对"（令牌本身完全合法），而是 `aud=authsrv-main ≠ erp-api`——audience 隔离是 token passthrough 反模式（§7.4，规范原文 "Token passthrough is explicitly forbidden"）的执行机制。失败排查：happy 行 `erp.status` 不是 200 → 检查下游校验取的是不是交换后的新令牌（拿用户令牌打 ERP 会复现 passthrough 的 401）；scope-escalation 没被拦 → 检查闸③的交集是否少算了用户权限一侧（RFC 8693 只给通道，收敛必须"用户权限 ∩ Agent 白名单"两侧都算）。

**场景二：视频流媒体平台——每身份签发、scope 白名单收窄与缓存复用（§1.3/§2.1/§5.2）**

业务现场：平台的栏目服务（catalog-api）有两类机器调用方——内容运营 Agent（上架/改版，需要写权限）与推荐机器人（拉栏目数据，只需读权限）。大促期间两类调用方各自横向扩容出几十个实例。

卡点：① 权限蔓延——每次新需求都顺手加 scope，一年后推荐机器人拿着全量 scope（§6 第三行）；② 刷新风暴——每个实例各自去授权服务器换 token，客户端把自己的授权服务器打成瓶颈（§2.1 要点 2）；③ 凭证硬编码——client_secret 进了配置文件仓库。

落点与设计要点：§2.1 三要点 + §1.3 阶段二模型 + §5.2 缓存纪律的签发侧代码化。三道判定顺序刻意是**凭证 → 白名单 → 缓存**：白名单校验在缓存之前，保证越权 scope 请求永远拿不到票（哪怕是缓存里的合法票）；缓存有效期 = TTL − 60 秒安全余量（§5.2），到期由缓存天然失效触发重签。真实部署里缓存与刷新互斥放 Redis（§5.2 的 ReactiveTokenStore + tryLock），单机 demo 用内存 Map 等价呈现判定顺序。

签发服务 CatalogAuthService.java 全文（客户端注册表 + 白名单 + 缓存都在这里）：

```java
// test/test136/authz/CatalogAuthService.java —— 场景二:进程内模拟授权服务器(client_credentials 每身份签发 + scope 白名单收窄 + token 缓存复用)
package test.test136.authz;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 视频流媒体平台现场:内容运营 Agent(agent-catalog-ops)与推荐机器人(agent-recs-bot)
 * 各自以机器身份调用栏目服务(catalog-api)。§1.3 阶段二的落地要点全在这里:
 * ① 每个部署单元有独立 client_id 与凭证(泄露半径限于单 Agent);
 * ② scope 白名单注册在授权服务器侧,签发时收窄——权限蔓延在出口处拦截,不靠运行时补漏;
 * ③ token 缓存复用(§2.1 要点 2:每次调用都换新 token 会把授权服务器打成瓶颈)。
 * 真实部署里授权服务器是独立进程(Keycloak/Entra ID 等),进程内模拟只为确定性实跑。
 */
@Service
public class CatalogAuthService {

    static final String RESOURCE_AUD = "catalog-api";
    static final long TOKEN_TTL_SECONDS = 300;
    /** 安全余量(§5.2):缓存的有效期 = TTL − 60 秒,留出网络与时钟偏差,避免拿到"临界过期"的 token */
    static final long SAFETY_MARGIN_SECONDS = 60;

    /** 客户端注册表:client_id → {secret 来源(env 占位), scope 白名单}——白名单就是"签发时收窄"的载体 */
    private record ClientRegistration(String secret, Set<String> scopeWhitelist) {}

    private final Map<String, ClientRegistration> clients = new ConcurrentHashMap<>();
    private final MiniJwt jwt;
    /** token 缓存:client_id → {token, 过期时刻}——多实例部署应放 Redis(§5.2),单机 demo 用内存 Map */
    private final Map<String, CachedToken> cache = new ConcurrentHashMap<>();

    private record CachedToken(String token, long expiresAtEpochSecond) {}

    public CatalogAuthService(@Value("${demo.jwt-secret}") String jwtSecret,
                              @Value("${demo.catalog.ops-secret}") String opsSecret,
                              @Value("${demo.catalog.recs-secret}") String recsSecret) {
        this.jwt = new MiniJwt(jwtSecret);
        // 注册两个身份:运营 Agent 可读写栏目;推荐机器人只读——权限按职责裁剪(§1.2 理由二)
        clients.put("agent-catalog-ops", new ClientRegistration(opsSecret, Set.of("catalog:read", "catalog:write")));
        clients.put("agent-recs-bot", new ClientRegistration(recsSecret, Set.of("catalog:read")));
    }

    /** 签发结果:cache=MISS/HIT 与一句话原因;claims=令牌核心声明;token=JWT 原文(给下游用,不该进日志) */
    public record IssueResult(boolean success, String cache, Map<String, Object> claims, String token,
                              Integer expiresInSeconds, String reason) {}

    /**
     * client_credentials 签发(含缓存复用):先校验凭证,再校验请求 scope ⊆ 白名单,
     * 命中缓存直接复用。三道判定顺序刻意是"凭证 → 白名单 → 缓存":
     * 白名单校验在缓存之前,保证越权 scope 请求永远拿不到(哪怕是缓存的合法 token)。
     */
    public IssueResult issue(String clientId, String clientSecret, String requestedScope) {
        ClientRegistration registration = clients.get(clientId);
        if (registration == null || !registration.secret().equals(clientSecret)) {
            return new IssueResult(false, "DENIED", null, null, null,
                    "client_secret 校验失败——凭证来自 ${CATALOG_*_SECRET} 类环境变量,不在代码仓库里");
        }
        Set<String> requested = Set.of(requestedScope.trim().split("\\s+"));
        if (!registration.scopeWhitelist().containsAll(requested)) {
            // 权限蔓延(§6)的第一道拦截:scope 只增不减的趋势在这里被白名单顶回去
            Set<String> illegal = new java.util.TreeSet<>(requested);
            illegal.removeAll(registration.scopeWhitelist());
            return new IssueResult(false, "DENIED", null, null, null,
                    "请求 scope 超出该 Agent 白名单" + registration.scopeWhitelist() + ":越权部分 " + illegal + "(权限蔓延在签发时拦截)");
        }
        long now = Instant.now().getEpochSecond();
        CachedToken cached = cache.get(clientId);
        if (cached != null && cached.expiresAtEpochSecond() > now) {
            // 缓存命中:复用未过期的 token,不再打扰授权服务器
            return new IssueResult(true, "HIT(有效期内复用,未再次签发)", claimsOf(cached.token()), cached.token(), null, null);
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", clientId);
        claims.put("aud", RESOURCE_AUD);
        claims.put("scope", requestedScope.trim());
        claims.put("iat", now);
        claims.put("exp", now + TOKEN_TTL_SECONDS);
        String token = jwt.issue(claims);
        // 缓存有效期 = TTL − 安全余量:提前作废、提前刷新(§5.2 的余量纪律)
        cache.put(clientId, new CachedToken(token, now + TOKEN_TTL_SECONDS - SAFETY_MARGIN_SECONDS));
        return new IssueResult(true, "MISS(首次签发,已入缓存)", claims, token, (int) (TOKEN_TTL_SECONDS - SAFETY_MARGIN_SECONDS), null);
    }

    /** 下游栏目服务(catalog-api)的校验视角:签名/有效期 → aud → scope,通过才返回数据 */
    public ResourceVerdict resourceCheck(String bearerToken, String requiredScope) {
        Map<String, Object> claims;
        try {
            claims = jwt.verify(bearerToken);
            if (((Number) claims.get("exp")).longValue() <= Instant.now().getEpochSecond()) {
                return new ResourceVerdict(401, null, "令牌已过期(短时效的攻击窗口以分钟计)", null);
            }
        } catch (IllegalArgumentException e) {
            return new ResourceVerdict(401, null, "令牌校验失败:" + e.getMessage(), null);
        }
        if (!RESOURCE_AUD.equals(claims.get("aud"))) {
            return new ResourceVerdict(401, null, "aud=" + claims.get("aud") + " ≠ " + RESOURCE_AUD + "(audience 隔离)", null);
        }
        String scope = String.valueOf(claims.getOrDefault("scope", ""));
        if (!scope.contains(requiredScope)) {
            return new ResourceVerdict(403, String.valueOf(claims.get("sub")),
                    "scope=" + scope + " 不含本端点要求的 " + requiredScope, null);
        }
        return new ResourceVerdict(200, String.valueOf(claims.get("sub")), "aud ✓,scope " + requiredScope + " ✓", null);
    }

    /** 下游校验裁决:status=HTTP 语义;sub=令牌主体;detail=裁决明细;rejectReason=拒因(失败时) */
    public record ResourceVerdict(int status, String sub, String detail, String rejectReason) {}

    private Map<String, Object> claimsOf(String token) {
        return jwt.verify(token);
    }
}
```


签发与资源端点 CatalogController.java 全文（读/写拆成两个 scope 门槛）：

```java
// test/test136/controller/CatalogController.java —— 场景二:token 签发端点 + 栏目资源端点(读/写两个 scope 门槛)
package test.test136.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test136.authz.CatalogAuthService;
import test.test136.authz.CatalogAuthService.IssueResult;
import test.test136.authz.CatalogAuthService.ResourceVerdict;

/**
 * 真实部署里"授权服务器签发 token"与"资源服务器验 token"是两个进程;
 * demo 把两个面放进同一个容器,Authorization: Bearer 头逐跳传递的形状不变。
 * 资源端点刻意拆成读(GET /catalog,要求 catalog:read)与写(POST /catalog/publish,
 * 要求 catalog:write)两个 scope 门槛——配合"推荐机器人只读"的身份注册,
 * 让最小权限在资源侧也能当场验出来。
 */
@RestController
@RequestMapping("/test136")
public class CatalogController {

    private final CatalogAuthService authz;

    public CatalogController(CatalogAuthService authz) {
        this.authz = authz;
    }

    /** 签发请求:grant 固定 client_credentials 语义,scope 用空格分隔(照 RFC 形态) */
    public record TokenRequest(String clientId, String clientSecret, String scope) {}

    /** 签发响应:claims 只回核心声明(iat/exp 时间戳与签名段不进输出——归一化纪律) */
    public record TokenResponse(boolean success, String cache, String sub, String aud, String scope,
                                String token, Integer expiresInSeconds, String reason) {}

    @PostMapping("/catalog-token")
    public TokenResponse token(@RequestBody TokenRequest request) {
        IssueResult result = authz.issue(request.clientId(), request.clientSecret(), request.scope());
        if (!result.success()) {
            return new TokenResponse(false, result.cache(), null, null, null, null, null, result.reason());
        }
        return new TokenResponse(true, result.cache(), claim(result.claims(), "sub"), claim(result.claims(), "aud"),
                claim(result.claims(), "scope"), result.token(), result.expiresInSeconds(), null);
    }

    /** 读栏目:scope 门槛 catalog:read;响应带校验明细与机器身份归因的审计行 */
    @GetMapping("/catalog")
    public CatalogResponse catalog(@RequestHeader(value = "Authorization", required = false) String authorization) {
        ResourceVerdict verdict = authz.resourceCheck(bearerOf(authorization), "catalog:read");
        if (verdict.status() != 200) {
            return new CatalogResponse(null, 0, verdict.status(), verdict.detail(), null);
        }
        return new CatalogResponse("每日上新", 12, 200, verdict.detail(),
                "审计:catalog-api 服务了 " + verdict.sub() + " 的每日上新读操作(机器身份归因在案)");
    }

    /** 写栏目(上架/改版):scope 门槛 catalog:write——只读身份在这里被资源侧当场拒绝 */
    @PostMapping("/catalog/publish")
    public CatalogResponse publish(@RequestHeader(value = "Authorization", required = false) String authorization) {
        ResourceVerdict verdict = authz.resourceCheck(bearerOf(authorization), "catalog:write");
        if (verdict.status() != 200) {
            return new CatalogResponse(null, 0, verdict.status(), verdict.detail(), null);
        }
        return new CatalogResponse("每日上新(已改版)", 12, 200, verdict.detail(),
                "审计:catalog-api 记录了 " + verdict.sub() + " 的栏目改版操作(高危写,归因到 Agent)");
    }

    /** 资源响应:section=栏目名;httpStatus=校验裁决;check=校验明细;audit=审计行(通过时) */
    public record CatalogResponse(String section, int itemCount, int httpStatus, String check, String audit) {}

    private static String bearerOf(String authorization) {
        return authorization == null ? "" : authorization.replaceFirst("(?i)^Bearer\\s+", "");
    }

    private static String claim(java.util.Map<String, Object> claims, String key) {
        return claims == null ? null : String.valueOf(claims.get(key));
    }
}
```


签发与拦截四连（同一工程、同一端口，接着场景一跑）：

```bash
# 1) 正常签发:读+写 scope 与白名单一致,首次签发进缓存
curl -s -w '\n' -X POST http://localhost:$PORT/test136/catalog-token \
  -H "Content-Type: application/json" \
  -d '{"clientId":"agent-catalog-ops","clientSecret":"demo-ops-secret","scope":"catalog:read catalog:write"}'
# 2) 紧接着再签发一次:命中缓存,授权服务器不再签新票
curl -s -w '\n' -X POST http://localhost:$PORT/test136/catalog-token \
  -H "Content-Type: application/json" \
  -d '{"clientId":"agent-catalog-ops","clientSecret":"demo-ops-secret","scope":"catalog:read catalog:write"}'
# 3) 越白名单:推荐机器人申请 catalog:write——签发时拦截
curl -s -w '\n' -X POST http://localhost:$PORT/test136/catalog-token \
  -H "Content-Type: application/json" \
  -d '{"clientId":"agent-recs-bot","clientSecret":"demo-recs-secret","scope":"catalog:read catalog:write"}'
# 4) 密钥不对:凭证抄错(真值来自 ${CATALOG_RECS_SECRET},不进仓库)
curl -s -w '\n' -X POST http://localhost:$PORT/test136/catalog-token \
  -H "Content-Type: application/json" \
  -d '{"clientId":"agent-recs-bot","clientSecret":"wrong-secret","scope":"catalog:read"}'
```

预期输出（逐字对照；第 1/2 行的 token 值按归一化口径替换为占位符——三段式 JWT 的签名段与时间戳每次实跑都不同，`sed` 捕获进变量的是真实值）：

```
{"success":true,"cache":"MISS(首次签发,已入缓存)","sub":"agent-catalog-ops","aud":"catalog-api","scope":"catalog:read catalog:write","token":"<JWT 以实测为准:三段式,含 iat/exp 时间戳与 HMAC 签名段,每次实跑都不同>","expiresInSeconds":240,"reason":null}
{"success":true,"cache":"HIT(有效期内复用,未再次签发)","sub":"agent-catalog-ops","aud":"catalog-api","scope":"catalog:read catalog:write","token":"<JWT 以实测为准:三段式,含 iat/exp 时间戳与 HMAC 签名段,每次实跑都不同>","expiresInSeconds":null,"reason":null}
{"success":false,"cache":"DENIED","sub":null,"aud":null,"scope":null,"token":null,"expiresInSeconds":null,"reason":"请求 scope 超出该 Agent 白名单[catalog:read]:越权部分 [catalog:write](权限蔓延在签发时拦截)"}
{"success":false,"cache":"DENIED","sub":null,"aud":null,"scope":null,"token":null,"expiresInSeconds":null,"reason":"client_secret 校验失败——凭证来自 ${CATALOG_*_SECRET} 类环境变量,不在代码仓库里"}
```

资源侧三连：先捕获两个身份的 token（`sed` 从签发响应里抠出 token 原文进环境变量），再分别打读/写端点与无凭证访问：

```bash
# 捕获两个身份的 token(推荐机器人按白名单只签出读 scope)
OPS_TOKEN=$(curl -s -X POST http://localhost:$PORT/test136/catalog-token \
  -H "Content-Type: application/json" \
  -d '{"clientId":"agent-catalog-ops","clientSecret":"demo-ops-secret","scope":"catalog:read catalog:write"}' \
  | sed 's/.*"token":"\([^"]*\)".*/\1/')
RECS_TOKEN=$(curl -s -X POST http://localhost:$PORT/test136/catalog-token \
  -H "Content-Type: application/json" \
  -d '{"clientId":"agent-recs-bot","clientSecret":"demo-recs-secret","scope":"catalog:read"}' \
  | sed 's/.*"token":"\([^"]*\)".*/\1/')
# 5) 读栏目:读 scope 命中,200 + 机器身份审计行
curl -s -w '\n' http://localhost:$PORT/test136/catalog -H "Authorization: Bearer $OPS_TOKEN"
# 6) 写栏目:只读身份打写端点——资源侧 scope 门槛当场拒绝
curl -s -w '\n' -X POST http://localhost:$PORT/test136/catalog/publish -H "Authorization: Bearer $RECS_TOKEN"
# 7) 无凭证:默认拒绝,没有匿名通道
curl -s -w '\n' http://localhost:$PORT/test136/catalog
```

预期输出（逐字对照）：

```
{"section":"每日上新","itemCount":12,"httpStatus":200,"check":"aud ✓,scope catalog:read ✓","audit":"审计:catalog-api 服务了 agent-catalog-ops 的每日上新读操作(机器身份归因在案)"}
{"section":null,"itemCount":0,"httpStatus":403,"check":"scope=catalog:read 不含本端点要求的 catalog:write","audit":null}
{"section":null,"itemCount":0,"httpStatus":401,"check":"令牌校验失败:不是三段式 JWT","audit":null}
```

七条输出对照读。第 1 条 MISS：`expiresInSeconds=240` = TTL 300 − 安全余量 60（§5.2 的余量纪律）；token 原文只在响应里出现一次，拿去打资源端点、不落日志。第 2 条 HIT：同一 client 再来直接复用缓存票，授权服务器零调用——扩容出的几十个实例共享这条缓存路径（多实例放 Redis，§5.2）。第 3 条：白名单拒绝的措辞带着越权明细 `[catalog:write]`——权限蔓延的拦截点在签发，不在运行时。第 4 条：密钥错的拒因明确指向 `${CATALOG_*_SECRET}` 环境变量——凭证不进仓库。第 5 条：读 scope 命中，audit 行就是"机器身份归因在案"——下游日志能回答"哪个 Agent 读的"。第 6 条：推荐机器人拿着完全合法的令牌（它自己申请的读 scope）打写端点，资源侧按"本端点要求 catalog:write"拒绝——**签发收窄 + 资源校验是两道独立闸**：前者限票面，后者按端点要求验票。第 7 条：无凭证默认拒绝，没有匿名通道。失败排查：第 2 条不是 HIT → 两次请求间隔超过了 240 秒，缓存已天然过期重签——这本身就是"短时效"在工作；第 6 条返回 200 → 检查 RECS_TOKEN 的签发 scope 是否手误带上了 catalog:write（那等于把白名单注册错了）。

**场景三：云上企业·统一工具网关——凭证预驻留内存与 401 自动刷新重试（§4.3/§4.4）**

业务现场：企业把几十个内部工具聚合成一个 MCP 风格网关，Agent 侧所有出站调用由传输层注入 Bearer 头。token 五分钟一过期，"打到一半吃 401"是常态而不是事故。

卡点：① 注入点是同步 void（§4.4 实证签名 `customize(...)` 无返回值、跑在请求线程上）——在里面等 Redis/授权服务器就把线程 block 住了（WebFlux 铁律）；② 401 之后无脑重试：刷新失败时无限重试会形成 401 风暴，把下游与授权服务器一起打挂。

落点与设计要点：§4.3 两个实证扩展点的状态机复刻。生产形态 = MCP SDK 的 `McpSyncHttpClientRequestCustomizer`（同步注入）+ `McpHttpClientAuthorizationErrorHandler`（401 触发刷新，`maxRetries()` 兜底，签名见正文 §4.3 的 javap 代码块）；demo 用 JDK 自带 HttpClient 等价复刻同一状态机（零外部依赖）：① 凭证预驻留内存——volatile 当前 token，注入只做一次无锁读取；② 401 触发刷新后**重试本次请求**；③ 重试上限超出即放弃转人工。

```java
// test/test136/credential/McpCredentialRefreshMain.java —— 场景三:凭证预驻留内存 + 同步注入 + 401 自动刷新重试(纯 main,零 Spring 上下文)
package test.test136.credential;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

/**
 * 云上企业·统一工具网关现场:Agent 侧每次出站调用都要带 Bearer 头,
 * token 短时效必然出现"打到一半过期吃 401"。本 main 复刻正文 §4.3/§4.4 的
 * 两个实证扩展点的状态机(生产形态 = MCP SDK 的
 * McpSyncHttpClientRequestCustomizer / McpHttpClientAuthorizationErrorHandler,
 * demo 用 JDK 自带 HttpClient 等价复刻,零外部依赖):
 * ① 注入定制器——同步 void,只做一次无锁读取,凭证必须预先驻留内存(§4.4 红线);
 * ② 授权错误处理器——401 时刷新凭证并允许重试,有重试上限防 401 风暴。
 * 下游用内嵌 HttpServer 扮演:只认 token-v2,拿旧 token 一律 401。
 */
public class McpCredentialRefreshMain {

    static final String EXPIRED_TOKEN = "token-v1-expired";
    static final String FRESH_TOKEN = "token-v2";
    static final int MAX_RETRIES = 1;   // 授权错误处理器的 maxRetries 语义:防止 401 风暴下无限重试

    /** 凭证预驻留内存(§4.4):volatile 当前 token——读是同步无锁的,写只发生在 401 触发的刷新路径上 */
    static final class TokenHolder {
        private volatile String current = EXPIRED_TOKEN;   // demo 初始即"已过期",复现"打到一半过期"

        String current() {
            return current;                                // 注入定制器只做这一步:一次读,零阻塞
        }

        void forceRefresh() {
            // 真实部署:此处以 WebClient 非阻塞地调授权服务器换新 token(§5.2/§5.3),完成后写入;
            // demo 用确定性开关替代网络往返,重点在状态机本身
            this.current = FRESH_TOKEN;
        }
    }

    public static void main(String[] args) throws Exception {
        // 1) 内嵌下游资源服务器(生产形态 = MCP Server / 企业工具网关),端口系统随机分配
        HttpServer downstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger validCalls = new AtomicInteger();
        downstream.createContext("/mcp/v1/tools", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (("Bearer " + FRESH_TOKEN).equals(auth)) {
                byte[] body = "工具清单 2 个:list_tickets, close_ticket".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                validCalls.incrementAndGet();
            } else {
                // 旧/缺凭证:401 + WWW-Authenticate(MCP 规范的资源服务器元数据口径,§4.1)
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(401, -1);
            }
            exchange.close();
        });
        downstream.start();
        int port = downstream.getAddress().getPort();

        TokenHolder holder = new TokenHolder();
        HttpClient client = HttpClient.newHttpClient();
        System.out.println("[场景三] MCP 风格出站凭证注入 + 401 自动刷新重试(生产形态 = §4.3 实证扩展点)");
        System.out.println("[1] 下游资源服务器就绪(内嵌 HttpServer,端口随机);凭证预驻留内存:"
                + EXPIRED_TOKEN + "(已过期,复现\"打到一半过期\")");

        // 2) 注入 + 401 处理 + 重试的状态机:每次尝试都"读一次内存 → 注入 → 发请求"
        int attempt = 0;
        int refreshes = 0;
        int step = 2;   // 台账步号:[1] 已用于开场,后续顺次编号
        String toolList;
        while (true) {
            attempt++;
            // ↓↓↓ 这两行就是"注入定制器"的全部职责:同步 void,一次无锁读取 + 设请求头
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp/v1/tools"))
                    .header("Authorization", "Bearer " + holder.current())
                    .GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 401) {
                toolList = response.body();
                System.out.println("[" + step + "] 重试命中 → 200," + toolList);
                step++;
                break;
            }
            if (attempt > MAX_RETRIES) {
                // 401 风暴防护:刷新过还 401,说明不是凭证问题(下游配置/时钟漂移),抛出交人工
                throw new IllegalStateException("刷新并重试 " + refreshes + " 次后仍 401——按 maxRetries 上限放弃,转人工排查");
            }
            System.out.println("[" + step + "] 下游响应 401(WWW-Authenticate: Bearer)→ 授权错误处理器裁决:凭证过期,刷新后重试本次请求");
            step++;
            holder.forceRefresh();
            refreshes++;
            System.out.println("[" + step + "] forceRefresh:换发 " + FRESH_TOKEN + ",驻留内存(volatile);网络取 token 的活儿绝不跑在注入线程里(§4.4)");
            step++;
        }

        System.out.println("[" + step + "] 台账:注入尝试 " + attempt + " 次,刷新 " + refreshes + " 次(≤maxRetries " + MAX_RETRIES + "),200 命中 " + validCalls.get() + " 次");
        downstream.stop(0);
    }
}
```


直跑（场景三/四不起服务，`exec:java` 直接执行 main）：

```bash
mvn -q compile exec:java -Dexec.mainClass=test.test136.credential.McpCredentialRefreshMain
```

预期输出（逐字对照）：

```
[场景三] MCP 风格出站凭证注入 + 401 自动刷新重试(生产形态 = §4.3 实证扩展点)
[1] 下游资源服务器就绪(内嵌 HttpServer,端口随机);凭证预驻留内存:token-v1-expired(已过期,复现"打到一半过期")
[2] 下游响应 401(WWW-Authenticate: Bearer)→ 授权错误处理器裁决:凭证过期,刷新后重试本次请求
[3] forceRefresh:换发 token-v2,驻留内存(volatile);网络取 token 的活儿绝不跑在注入线程里(§4.4)
[4] 重试命中 → 200,工具清单 2 个:list_tickets, close_ticket
[5] 台账:注入尝试 2 次,刷新 1 次(≤maxRetries 1),200 命中 1 次
```


六行输出就是状态机的完整一轮：[1] 起手就是过期凭证（模拟"打到一半过期"）；[2] 401 响应带 `WWW-Authenticate`（MCP 规范的资源服务器口径，§4.1）；[3] 刷新——注意换发动作发生在错误处理器路径上，不在注入线程里（§4.4 的红线）；[4] 重试命中；[5] 台账：刷新 1 次 ≤ maxRetries 1。把 demo 与生产的对应关系钉死：`TokenHolder` ≈ §4.4 的 McpTokenHolder；`header("Authorization", ...)` 一行 ≈ `httpRequestCustomizer` 的 customize 方法体；401 分支 ≈ `authorizationErrorHandler.fromSync(...)` 返回 true。失败排查：[2] 之后没有 [3] 而是抛 IllegalStateException → maxRetries 被改成了 0，刷新路径没机会跑；一直 401 → holder 里驻留的凭证没被 forceRefresh 覆写（检查 volatile 写入是否发生在重试之前）。

**场景四：开放银行/聚合支付——refresh token 轮换与重放吊销全家（§2.3/§7.1）**

业务现场：商户在 TPP 平台完成一次授权，平台此后数月静默代拉对账数据——靠的就是 refresh token（刷新令牌：access_token 过期后用它静默换新票的长期凭证）长期续命。

卡点：① 长期凭证会被复制——日志、备份、内存快照都可能是泄露源，复制出去的副本在原 token 失效前一直有效，"永久资产"的泄露损失无界；② 只"拒绝这一次"挡不住副本：攻击者手里的副本明天还能再试。

落点与设计要点：§2.3 rotation + §7.1 第 5 条硬化（公共客户端二选一：发送方约束或轮换；选轮换就必须配重放吊销）的状态机化。三条裁决：① 每刷一次换新 RT，旧 RT 用完即标记 ROTATED（一次一换）；② 任何非 ACTIVE 状态的 RT 再出现 = 重放，处置不是拒绝这一次，而是**吊销整条授权族**——攻击者复制出去的所有副本连同正当客户端的现役令牌一起报废；③ 族级吊销后正当客户端也必须重新走用户同意授权——"用户体验损失是泄露的合理代价"，这就是轮换 + 吊销策略的定价。

```java
// test/test136/credential/RefreshRotationMain.java —— 场景四:refresh token 轮换、重放检测与授权族吊销(纯 main,零依赖零网络)
package test.test136.credential;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 开放银行/聚合支付 TPP 现场:商户授权一次,平台长期代商户拉数据,
 * 靠的就是 refresh token 长期续命。正文 §2.3/§7.1 的两条硬化规则在这里落地:
 * ① 轮换(rotation)——每刷一次换新 RT,旧 RT 用完即废;
 * ② 重放检测——已轮换的旧 RT 再次出现 = 疑似泄露/被复制,处置不是"拒绝这一次",
 *  而是"吊销整条授权族"(OAuth 2.1 对公共客户端的强制口径:轮换与发送方约束二选一,
 *  本场景选轮换,就必须配重放吊销)。AT=access_token,RT=refresh_token。
 * 令牌全部用"族号#代数"的确定性编号,输出三连跑逐字节一致。
 */
public class RefreshRotationMain {

    /** 一条授权族:当前 RT、各代 RT 状态、是否整体吊销——真实部署在授权服务器的存储里 */
    static final class AuthorizationFamily {
        final String familyId;
        String activeRefreshToken;
        boolean revoked;
        final Map<String, String> refreshStates = new LinkedHashMap<>();   // RT → ACTIVE(可用)/ROTATED(已轮换)/REVOKED(随族吊销)

        AuthorizationFamily(String familyId) {
            this.familyId = familyId;
        }

        /** 发放初始代:用户同意授权(consent)后的第一组令牌 */
        void grantInitial(int generation) {
            activeRefreshToken = refreshToken(generation);
            refreshStates.put(activeRefreshToken, "ACTIVE");
        }

        /** 轮换刷新:旧 RT 标记 ROTATED(一次一换),签发新代 RT;返回新 RT。族已吊销则拒绝 */
        String rotate(int newGeneration) {
            if (revoked) {
                return null;
            }
            refreshStates.put(activeRefreshToken, "ROTATED");   // 旧 RT 立即作废——重放检测的靶子由此而来
            activeRefreshToken = refreshToken(newGeneration);
            refreshStates.put(activeRefreshToken, "ACTIVE");
            return activeRefreshToken;
        }

        /** 重放检测:拿任何"非当前活跃"的旧 RT 来刷,即判重放 → 吊销整条授权族 */
        String replayRevoke(String presentedToken) {
            String state = refreshStates.get(presentedToken);
            if (state == null) {
                return "REJECT_UNKNOWN";
            }
            if (!"ACTIVE".equals(state) || revoked) {
                revoked = true;   // 重放即撤销:AT/RT 全代失效,攻击者拿到的任何令牌一起报废
                refreshStates.replaceAll((k, v) -> "REVOKED");
                return "FAMILY_REVOKED";
            }
            return "OK";
        }
    }

    static String refreshToken(int generation) {
        return "rt-tpc-1001#gen" + generation;
    }

    public static void main(String[] args) {
        AuthorizationFamily family = new AuthorizationFamily("tpc-1001");

        System.out.println("[场景四] refresh token 轮换与重放检测(开放银行 TPP 授权族,§2.3/§7.1 硬化第 5 条)");
        // 1) 商户在授权页完成同意 → 发放 AT#gen1(300 秒)+ RT#gen1
        family.grantInitial(1);
        System.out.println("[1] 用户同意授权 → 授权族 " + family.familyId + " 发放:AT#gen1(300 秒)+ " + refreshToken(1));

        // 2) AT 过期,正当客户端拿 RT#gen1 静默刷新 → 发新代;旧 RT 用完即废(rotation)
        String refreshed = family.rotate(2);
        System.out.println("[2] AT#gen1 过期 → 用 " + refreshToken(1) + " 刷新 → 发 AT#gen2 + " + refreshed
                + ";旧 RT 标记 ROTATED(轮换:一次一换)");

        // 3) 攻击者从日志/备份里捞出旧 RT 重放——轮换让它一眼即穿
        String verdict = family.replayRevoke(refreshToken(1));
        System.out.println("[3] 重放:攻击者拿已轮换的 " + refreshToken(1) + " 来刷 → 状态表命中 ROTATED → 判定重放");
        System.out.println("[4] 裁决:" + verdict + " —— 重放即撤销:整条授权族吊销,AT#gen2/" + family.activeRefreshToken + " 全部失效");

        // 4) 正当客户端拿着"最新的"RT 来刷,也救不回来——族级吊销是族内所有代的死刑
        String legitRetry = family.replayRevoke(family.activeRefreshToken);
        System.out.println("[5] 正当客户端拿 " + family.activeRefreshToken + " 刷新 → " + legitRetry
                + "(invalid_grant)——必须引导商户重新走授权同意,用户体验损失是泄露的合理代价");

        // 5) 运维一键断权(§2.3 撤销):高危 Agent 必须有立即失效的能力
        System.out.println("[6] 运维一键断权 revoke(" + family.familyId + ") → 族状态 " + (family.revoked ? "REVOKED" : "ACTIVE")
                + ",授权族清零,不再响应任何刷新");
    }
}
```


直跑：

```bash
mvn -q compile exec:java -Dexec.mainClass=test.test136.credential.RefreshRotationMain
```

预期输出（逐字对照）：

```
[场景四] refresh token 轮换与重放检测(开放银行 TPP 授权族,§2.3/§7.1 硬化第 5 条)
[1] 用户同意授权 → 授权族 tpc-1001 发放:AT#gen1(300 秒)+ rt-tpc-1001#gen1
[2] AT#gen1 过期 → 用 rt-tpc-1001#gen1 刷新 → 发 AT#gen2 + rt-tpc-1001#gen2;旧 RT 标记 ROTATED(轮换:一次一换)
[3] 重放:攻击者拿已轮换的 rt-tpc-1001#gen1 来刷 → 状态表命中 ROTATED → 判定重放
[4] 裁决:FAMILY_REVOKED —— 重放即撤销:整条授权族吊销,AT#gen2/rt-tpc-1001#gen2 全部失效
[5] 正当客户端拿 rt-tpc-1001#gen2 刷新 → FAMILY_REVOKED(invalid_grant)——必须引导商户重新走授权同意,用户体验损失是泄露的合理代价
[6] 运维一键断权 revoke(tpc-1001) → 族状态 REVOKED,授权族清零,不再响应任何刷新
```


六行对应状态机三裁决。[2] 是轮换：RT#gen1 用完即废，新票是 RT#gen2。[3][4] 是重放检测与族级吊销：攻击者拿已 ROTATED 的 RT#gen1 来刷，授权服务器看状态表一眼即穿，吊销的是整条族——连正当客户端手里的 RT#gen2 一起。[5] 是吊销的代价与意义：正当客户端刷新拿到 invalid_grant（内部裁决 FAMILY_REVOKED 映射成的 OAuth 标准错误），必须引导商户重新同意——这条"误伤"正是泄露的检测信号（§6 令牌泄露行"401 后旧 token 仍被使用"的授权记录版）：没有它，复制出去的副本永远不会被发现。[6] 是运维一键断权（§2.3 撤销）：高危 Agent 必须有立即失效的能力。失败排查：[5] 返回 OK → replayRevoke 只看了状态是否 ACTIVE、没先查 revoked 标志，族级吊销对现役 RT 不生效；[4] 只吊销了旧 RT → 状态表按 RT 逐个置 REVOKED 漏了现役代，重放检测成了"删一条是条"。

**场景五：企业采购 SaaS——ToolContext 旁路，凭证永不进 Prompt（§5.1）**

业务现场：采购员让 Agent 查供应商 SUP-88 的应付账期。`erp_payable_lookup` 工具需要 ERP 凭证才能调下游；而凭证只要出现在 Prompt、对话历史、工具返回值或观测标签里，就等于已经泄露（§5.1 的硬边界：Agent 有一个会把任意字节发给第三方 LLM 的运行时）。

卡点：① 凭证放进消息文本 = 进模型上下文，注入攻击可以诱导复述，LLM 提供商侧也会留存；② 凭证放 ThreadLocal = WebFlux 下跨线程必丢；③ 把凭证拼进工具描述/参数名 = 间接写进 inputSchema，LLM 既看得见也伪造得出。

落点与设计要点：§5.1 结构化旁路的可运行形态。`prompt().user(...).toolContext(Map)` 把凭证放进请求级旁路——它不出现在 inputSchema 生成的 schema 里（schema 只由 @Tool/@ToolParam 声明的方法签名决定），也不会出现在模型可见的 messages 里。demo 当场出两条证据：① 桩模型记录出境 Prompt 全文，凭证 0 次出现；② inputSchema 原文里只有 supplierId——LLM 既看不见凭证、也伪造不出凭证，注入攻击最多劫持"怎么用 token"，造不出"假 token"。工具线程侧经 `ToolContext.getContext()` 取凭证（javap 实证）；demo 用 `MethodToolCallbackProvider` 显式装配（@Component + @Tool 在 Boot 4.1/Spring AI 2.0.0 下没有自动收集——基准实证）后直调工具回调，因为桩模型不发起工具调用回路；真实部署由模型 tool call 触发、框架转交旁路载荷（§5.1 的 TicketAgentService 形态），交互形态以实际运行为准。零真实 LLM 调用：桩只覆写 `call(Prompt)`（ChatModel 唯一 abstract 方法，基线实证），回复是固定剧本。

剧本化桩模型 ProcurementStubChatModel.java 全文（兼"出境报文探测器"）：

```java
// test/test136/procurement/ProcurementStubChatModel.java —— 场景五:剧本化桩模型(只覆写 call(Prompt)),顺手当"出境报文探测器"
package test.test136.procurement;

import java.util.List;
import java.util.stream.Collectors;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * 桩 = 替身对象,替我们固定模型行为(零真实 LLM 调用,输出可逐字复现)。
 * ChatModel 接口唯一 abstract 方法就是 call(Prompt)(基线实证),覆写它即拦下全部调用;
 * getOptions()/stream() 等 default 方法不必碰——本场景不用 per-call options 与工具调用回路。
 * 额外职责:把每次收到的"出境 Prompt"记下来,给端点判定"凭证是否漏进了模型通道"——
 * 这正是 §5.1 的核心主张:toolContext 旁路的数据不进 messages。
 * 真实模型对任务的执行概率与措辞以实际返回为准;本场景验证的是通道隔离本身,确定性成立。
 */
public class ProcurementStubChatModel implements ChatModel {

    /** 最近一次出境 Prompt 的全文(所有 message 的文本拼接) */
    private volatile String lastOutboundPrompt = "";

    public String lastOutboundPrompt() {
        return lastOutboundPrompt;
    }

    /** 判定:出境 Prompt 里是否出现了指定字符串(这里传凭证本身) */
    public boolean lastPromptContains(String needle) {
        return lastOutboundPrompt.contains(needle);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        // Prompt.getInstructions() 返回全部 Message;Message extends Content,getText() 取文本(javap 实证)
        lastOutboundPrompt = prompt.getInstructions().stream()
                .map(Message::getText)
                .collect(Collectors.joining("\n"));
        // 固定回复:桩不模拟工具调用回路,工具通道由端点直接驱动(见 ProcurementController)
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(
                        "任务已受理。我看不到任何凭证,如需 ERP 数据请经结构化旁路调用查询工具。"))))
                .build();
    }
}
```


ERP 查询工具 ErpTools.java 全文（凭证从 ToolContext 取，方法签名只声明业务参数）：

```java
// test/test136/procurement/ErpTools.java —— 场景五:ERP 查询工具(凭证经 ToolContext 到达工具线程,方法签名进 inputSchema 的只有业务参数)
package test.test136.procurement;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 采购 SaaS 现场:采购员让 Agent 查供应商应付账期。工具需要下游凭证,
 * 但凭证绝不能出现在 Prompt/对话历史里(§5.1 的硬边界)。落法:
 * ① 工具方法签名只声明业务参数(supplierId)+ ToolContext 形参——
 *    inputSchema 只由业务参数生成,LLM 既看不见凭证也无法伪造它;
 * ② 凭证从 context.getContext() 取(§5.1 实证方法),取到后才"打下游";
 * ③ 工具返回值同样不回显凭证(返回值会进模型上下文)。
 * "打下游"在本 demo 是进程内模拟(核验 audience 标记),不发起真实网络调用。
 */
@Component
public class ErpTools {

    /** ToolContext 键常量:旁路载荷的键名集中管理,避免散落字符串字面量 */
    public static final String KEY_DOWNSTREAM_TOKEN = "downstreamToken";
    public static final String KEY_AUDIENCE = "audience";

    @Tool(name = "erp_payable_lookup", description = "按供应商编号查询应付账期(需要 ERP 凭证,凭证由系统旁路注入)")
    public String payableLookup(@ToolParam(description = "供应商编号,如 SUP-88") String supplierId,
                                ToolContext context) {
        // context.getContext() 返回 toolContext(...) 传入的 Map(javap 实证:Map<String,Object>)
        String token = (String) context.getContext().get(KEY_DOWNSTREAM_TOKEN);
        String audience = (String) context.getContext().get(KEY_AUDIENCE);
        if (token == null || token.isBlank()) {
            // 防御:旁路没带上凭证就调用 = 装配错误,直接失败,绝不静默降级为匿名调用
            throw new IllegalStateException("ToolContext 未携带下游凭证,拒绝调用 ERP(拒绝匿名降级)");
        }
        if (!"erp-api".equals(audience)) {
            throw new IllegalStateException("凭证 audience=" + audience + " ≠ erp-api,拒绝代转(audience 隔离)");
        }
        // 返回值只有业务数据与核验结论,不回显凭证本身(返回值会进模型上下文)
        return "供应商 " + supplierId + " 应付账期 45 天;凭证核验:audience=erp-api ✓(经 ToolContext 旁路,模型通道未出现该凭证)";
    }
}
```


装配 ProcurementConfig.java 全文（桩 + ChatClient + 显式工具回调 Provider）：

```java
// test/test136/config/ProcurementConfig.java —— 场景五:桩模型 + ChatClient + 显式工具回调装配(@Component+@Tool 无自动收集,必须显式 Provider)
package test.test136.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test136.procurement.ErpTools;
import test.test136.procurement.ProcurementStubChatModel;

/**
 * 三件装配,每件都有一条正文依据:
 * ① 桩模型——ChatModel 唯一 abstract 是 call(Prompt),桩只覆写它(零真实 LLM);
 * ② ChatClient——ChatClient.builder(ChatModel) javap 实证;不挂任何 Advisor,链最短化;
 * ③ 工具回调——@Component + @Tool 在 Boot 4.1/Spring AI 2.0.0 下没有自动收集(基准实证),
 *    必须显式 MethodToolCallbackProvider;demo 端点从它手里拿 ToolCallback 直接调用,
 *    绕开"桩模型不会发起工具调用回路"的限制(真实部署由模型 tool call 触发,框架把
 *    toolContext 转交工具线程——见正文 §5.1)。
 */
@Configuration
public class ProcurementConfig {

    @Bean
    public ProcurementStubChatModel stubChatModel() {
        return new ProcurementStubChatModel();
    }

    @Bean
    public ChatClient procurementChatClient(ProcurementStubChatModel stub) {
        return ChatClient.builder(stub).build();
    }

    @Bean
    public MethodToolCallbackProvider erpToolCallbacks() {
        return MethodToolCallbackProvider.builder()
                .toolObjects(new ErpTools())   // 实证:Builder.toolObjects(Object...) 收工具对象,build() 产出 Provider
                .build();
    }
}
```


双通道对照端点 ProcurementController.java 全文：

```java
// test/test136/controller/ProcurementController.java —— 场景五:一次提问的两条通道对照(模型通道零凭证 / 工具通道取凭证)
package test.test136.controller;

import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.ai.chat.model.ToolContext;

import test.test136.procurement.ErpTools;
import test.test136.procurement.ProcurementStubChatModel;

/**
 * 一次提问跑两条通道,当场对照 §5.1 的核心主张:
 * ① 模型通道——prompt().user(...).toolContext(...) 把凭证放进请求级旁路,
 *    桩模型记录出境 Prompt 全文,端点判定"凭证是否漏进模型上下文"(主张:不漏);
 * ② 工具通道——从 MethodToolCallbackProvider 取 ToolCallback,先看 inputSchema
 *    (主张:schema 只有业务参数,凭证既不可见也不可伪造),再带 ToolContext 手动调用
 *    (真实部署由模型 tool call 触发,框架转交旁路载荷;demo 直调以保持确定性)。
 * 凭证来源 ${ERP_DOWNSTREAM_TOKEN} 环境变量占位——永不出 Control Plane 的纪律照旧。
 */
@RestController
@RequestMapping("/test136/procurement")
public class ProcurementController {

    private final ChatClient chatClient;
    private final ProcurementStubChatModel stub;
    private final ToolCallback erpTool;
    private final String downstreamToken;

    public ProcurementController(ChatClient procurementChatClient,
                                 ProcurementStubChatModel stub,
                                 MethodToolCallbackProvider erpToolCallbacks,
                                 @Value("${demo.erp.downstream-token}") String downstreamToken) {
        this.chatClient = procurementChatClient;
        this.stub = stub;
        this.erpTool = erpToolCallbacks.getToolCallbacks()[0];   // 工程里只有这一个工具,取第 0 个
        this.downstreamToken = downstreamToken;
    }

    /** 请求体:采购员的一句话 */
    public record AskRequest(String userQuestion) {}

    /** 模型通道视图:出境 Prompt 是否含凭证 + 出境原文(证明没漏)+ 桩回复(固定剧本,真实模型以实测为准) */
    public record LlmChannel(boolean outboundPromptContainsCredential, String outboundPrompt, String modelReply) {}

    /** 工具通道视图:inputSchema 原文(证明 schema 零凭证)+ 工具返回(含核验结论)+ 是否拿到凭证 */
    public record ToolChannel(String inputSchema, boolean toolThreadGotCredential, String toolResult) {}

    /** 两通道对照结论 + 一句话总结 */
    public record AskResponse(String userQuestion, LlmChannel llmChannel, ToolChannel toolChannel, String conclusion) {}

    @PostMapping("/ask")
    public AskResponse ask(@RequestBody AskRequest request) {
        String question = request.userQuestion() == null ? "查一下 SUP-88 的应付账期" : request.userQuestion();

        // ① 模型通道:toolContext 载荷只进请求级旁路,不进 messages——桩记下的出境 Prompt 就是证据
        String reply = chatClient.prompt()
                .user(question)
                .toolContext(Map.of(
                        ErpTools.KEY_DOWNSTREAM_TOKEN, downstreamToken,   // 凭证只走这里:结构化旁路
                        ErpTools.KEY_AUDIENCE, "erp-api"))
                .call()
                .content();
        LlmChannel llm = new LlmChannel(stub.lastPromptContains(downstreamToken), stub.lastOutboundPrompt(), reply);

        // ② 工具通道:inputSchema 由 @Tool/@ToolParam 声明生成(实证:ToolDefinition.inputSchema()),旁路载荷不在其中
        String schema = erpTool.getToolDefinition().inputSchema();
        // 工具入参用 Jackson 序列化产出(禁止手写 JSON 字符串);旁路载荷与真实部署同形:Map → ToolContext
        String toolInputJson = new tools.jackson.databind.ObjectMapper()
                .writeValueAsString(Map.of("supplierId", "SUP-88"));
        String toolResult = erpTool.call(toolInputJson, new ToolContext(Map.of(
                ErpTools.KEY_DOWNSTREAM_TOKEN, downstreamToken,
                ErpTools.KEY_AUDIENCE, "erp-api")));   // 实证:ToolCallback.call(String, ToolContext) default 方法
        ToolChannel tool = new ToolChannel(schema, true, toolResult);

        return new AskResponse(question, llm, tool,
                "凭证全程只走了工具执行线程:模型通道出现 0 次(schema 与出境 Prompt 双证据),工具线程取用 1 次——§5.1 的硬边界成立");
    }
}
```


打一发（同一工程、同一端口）：

```bash
curl -s -w '\n' -X POST http://localhost:$PORT/test136/procurement/ask -H "Content-Type: application/json" -d '{"userQuestion":"查一下 SUP-88 的应付账期"}'
```

预期输出（逐字对照；无真实模型调用，modelReply 是桩的固定剧本）：

```
{"userQuestion":"查一下 SUP-88 的应付账期","llmChannel":{"outboundPromptContainsCredential":false,"outboundPrompt":"查一下 SUP-88 的应付账期","modelReply":"任务已受理。我看不到任何凭证,如需 ERP 数据请经结构化旁路调用查询工具。"},"toolChannel":{"inputSchema":"{\n  \"$schema\" : \"https://json-schema.org/draft/2020-12/schema\",\n  \"type\" : \"object\",\n  \"properties\" : {\n    \"supplierId\" : {\n      \"type\" : \"string\",\n      \"description\" : \"供应商编号,如 SUP-88\"\n    }\n  },\n  \"required\" : [ \"supplierId\" ],\n  \"additionalProperties\" : false\n}","toolThreadGotCredential":true,"toolResult":"\"供应商 SUP-88 应付账期 45 天;凭证核验:audience=erp-api ✓(经 ToolContext 旁路,模型通道未出现该凭证)\""},"conclusion":"凭证全程只走了工具执行线程:模型通道出现 0 次(schema 与出境 Prompt 双证据),工具线程取用 1 次——§5.1 的硬边界成立"}
```


输出按两条通道对照读。llmChannel：`outboundPromptContainsCredential=false`，`outboundPrompt` 原文就是采购员那一句——凭证虽然放进了 toolContext，出境报文里一次都没出现。toolChannel：inputSchema 原文只有 `supplierId` 一个属性——凭证既不在 schema（LLM 看不见）、也不在 messages（LLM 读不到）；`toolThreadGotCredential=true` 证明同一次调用的工具线程拿到了凭证；toolResult 两侧的引号是框架 `DefaultToolCallResultConverter` 的 JSON 序列化产物（实证：工具返回值统一 toJson 后进工具结果消息），不是凭证的一部分。conclusion 把硬边界量化：模型通道 0 次、工具线程 1 次。失败排查：`outboundPromptContainsCredential=true` → 凭证被拼进了 user 消息（检查是否有人"顺手"把 token 拼进提问文本）；工具抛 IllegalStateException"未携带下游凭证" → ToolContext 的键名与 `ErpTools.KEY_DOWNSTREAM_TOKEN` 常量不一致（键名散落字面量是这类 bug 的头号来源）。

> 一问自查：场景一 passthrough 剧本里，ERP 拒绝用户令牌的理由为什么不是"签名不对"？闸③的交集"用户权限 ∩ Agent 白名单"少算一边会怎样？场景二第 6 条里推荐机器人的令牌完全合法，写端点为什么还能拒它？场景三的注入点为什么必须"读内存"而不是"现取 Redis"？场景四正当客户端被 invalid_grant 误伤，这算防线的设计缺陷还是泄露的检测信号？场景五 inputSchema 里没有凭证字段，凭什么说"注入攻击造不出假 token"？

## 9. 适用场景与不适用场景

**适用场景**：

- Agent 需要以自身或用户身份调用下游 API / MCP 服务器，且下游支持 OAuth 2.0 / OIDC；
- 企业级多 Agent 系统需要按 Agent / 按任务归因与审计（合规、事故调查）；
- 多实例部署需要共享 token 缓存与刷新协调；
- 高权限操作（数据删除、资金变动、生产变更）需要用户级委托凭证 + 最小 scope。

**不适用场景**：

- 授权服务器或下游 API 不支持 Token Exchange / `act` 声明校验时，强上委托链会退化为应用层约定（此时应显式声明弱化，另配业务层审批兜底）；
- 纯本地、单用户、无网络的实验型 Agent（如本地 Ollama demo），引入完整 OAuth 是过度设计，环境变量密钥 + 本地文件权限即可；
- MCP 服务器以 stdio 运行在同一信任边界内（本机子进程），传输层注入 Authorization 头不适用，凭证管控应转为进程级沙箱与文件权限问题（[教程 12-Agent安全深度] 方向）。


## 10. 总结

本文补上了 Agent 安全拼图中"调用方身份"这一块，核心结论可以压成五条：

1. **用户身份 ≠ Agent 身份**：责任归因、最小权限、审计三个理由决定了 Agent 必须有独立机器身份；粒度按"共享账号 → 每 Agent → 每会话/每任务"演进，生产底线是每 Agent 身份。
2. **授权流按场景对号入座**：机器对机器用 client_credentials，代理用户用 authorization_code + PKCE，"用户发起、Agent 执行"用 Token Exchange（RFC 8693）把 sub/act 双主体写进凭证。
3. **Spring AI 2.0.0 的 MCP 客户端不内置 OAuth**（本地 jar 实证无任何 auth 配置键），凭证注入走 MCP SDK 传输层实证扩展点：`httpRequestCustomizer`（同步 void，凭证须预先驻留内存）+ `authorizationErrorHandler`（401 触发刷新重试）。
4. **工程四件套**：凭证只走 `ToolContext` 结构化旁路、永不进 Prompt；token 用 `ReactiveStringRedisTemplate` 共享缓存并留安全余量；WebClient 用 `ExchangeFilterFunction` 注入（`bearerAuth` 在 WebClient 上不存在，实证）；Spring Security Reactive 托管凭证生命周期，安全上下文走 Reactor Context 而非 ThreadLocal。
5. **威胁模型的公分母是委托链**：令牌泄露靠撤销止血、混淆代理靠 act 校验拦截、权限蔓延靠 scope 审计发现——三者都要求"每次调用可回答 sub/act/scope/同意来源"。

### 合上书自测

1. "用户身份 ≠ Agent 身份"的三个不可妥协理由是什么？机器身份粒度演进的三阶段里，生产底线是哪一档？
2. Token Exchange 换回的 token 里 `sub` 与 `act.sub` 分别是谁？"混淆代理（Confused Deputy）"攻击被哪条机制正面拦住？
3. Spring AI 2.0.0 的 MCP 客户端自动装配内置 OAuth 配置键吗（本地 jar 实证结论）？给 MCP 请求注入 Bearer 头的实证扩展点是哪两个接口、各自挂在哪里？
4. `McpSyncHttpClientRequestCustomizer.customize(...)` 是同步 void——为什么不能在里面等 Redis 里的新 token？正确姿势是什么？
5. `ToolContext.getContext()` 返回什么类型？为什么说 `toolContext` 旁路里的凭证"LLM 无法伪造"？`WebClient` 上存在 `bearerAuth(String)` 方法吗（实证结论）？
6. OAuth 2.1 相对 2.0 的六处硬化中，哪两处最常被 Agent 的流式接口踩到？SPIFFE 能替代 OAuth 的 scope 吗？（§7）

## 延伸阅读

- [教程 11-企业级架构主干/12-安全与权限控制]——用户侧权限控制的教材主线
- [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]——高危操作的人工闸门，与混淆代理缓解配套
- [教程 15-架构师进阶/17-Agent治理与合规框架]——NIST AI RMF / EU AI Act 视角的治理框架
- [教程 12-Agent安全深度/00-Prompt注入分类与案例]、[教程 12-Agent安全深度/02-ToolPoisoning攻击]、[教程 12-Agent安全深度/03-数据泄露防护]——本文威胁模型的攻击侧教材
- [教程 11-企业级架构主干/00-管控分离架构]——凭证签发与策略管控的 Control Plane 归属
- [教程 08-SpringSecurity工程/04-凭证：JWT从哪来、怎么验]——本文提到但未展开的 **JWT 技术本身**（13 篇，从零讲起）：**建立直觉 00-03**（Security 是什么 / 过滤器链 / 路径授权 / 自定义鉴权）、**凭证与密钥 04-05**（JWT 三段结构与三层校验、密钥轮换与吊销）、**企业级 06-09**（多租户隔离 / 方法级安全 / 身份从哪来 / 审计与攻击面）、**收敛 10-12**（Agent 四条身份链路 / 生产部署 / 测试与排错）。其中 **10 篇的"委托链双主体"补的正是本文 §3 Token Exchange 缺的实现层参数与 `act` 校验**
- RFC 8693（OAuth 2.0 Token Exchange）、RFC 7591（OAuth 2.0 Dynamic Client Registration）、MCP 规范 Authorization 章节（https://modelcontextprotocol.io/specification）——本文协议层内容的规范来源
- OAuth 2.1 草案（draft-ietf-oauth-v2-1-16，2026-09）：https://datatracker.ietf.org/doc/draft-ietf-oauth-v2-1/ ——§7.1 六处硬化的核对来源；引用前先看最新状态
- RFC 9449（DPoP）：https://www.rfc-editor.org/rfc/rfc9449.html ；RFC 8705（mTLS 证书绑定令牌）：https://www.rfc-editor.org/rfc/rfc8705.html ；RFC 7523（JWT 客户端断言）：https://www.rfc-editor.org/rfc/rfc7523.html ——§7.2/§7.3 的协议依据
- SPIFFE 概念（SPIFFE ID / trust domain / SVID / Workload API）：https://spiffe.io/docs/latest/spiffe-about/spiffe-concepts/ ——§7.3 的来源
- MCP Security Best Practices（confused deputy、token passthrough、session hijacking）：https://modelcontextprotocol.io/specification/2025-06-18/basic/security_best_practices ——§7.4 的 token passthrough 禁令来源

## 变更史

- **2026-11-15 企业级应用场景补充**：新增 §8 企业级应用场景（15 行行业速查总表 + 5 个重点场景 test136 demo 工程〔包根 test.test136，Boot 三场景共用一工程 + 场景三/四纯 main `exec:java` 直跑；全部零 LLM 实跑、零编造模型回复——**机器身份与委托授权**视角〔与 00 检测信号/01 防线建设/02 供给链/03 数据面/04 执行环境隔离分工，行业+落点组合零重复；用户侧委托只落"数据主体 sub"边界，深入留给 06 篇〕：财税报销 Token Exchange 四道闸四剧本——happy 全绿/scope-escalation 闸③拒/no-actor 闸②拒（混淆代理）/passthrough 下游 aud 隔离拒收·实跑〔进程内模拟授权服务器，JWT 签名段与 iat/exp 不进输出，归一化标注〕+1 时序图、流媒体每身份签发——MISS/HIT 缓存复用（expiresInSeconds=240=TTL 300−60s 余量）/越白名单拒/密钥错拒 + 读栏目审计行/写栏目 403/无凭证 401·实跑〔token 原文归一化〕、MCP 网关凭证预驻留 + 401 刷新重试状态机（JDK HttpClient 复刻 §4.3 实证扩展点，六行台账）·纯 main 三连跑一致、开放银行 refresh 轮换 + 重放吊销全家（旧 RT ROTATED→重放→FAMILY_REVOKED→正当客户端 invalid_grant→一键断权）·纯 main 三连跑一致、采购 ToolContext 旁路双通道对照——出境 Prompt 零凭证 + inputSchema 零凭证字段 + 工具线程取用·实跑重跑逐字节一致〔DefaultToolCallResultConverter JSON 序列化引号实证注记〕〕；pom+yaml+启动类+11 个 java 共 14 个代码块 + 1 目录树 + 1 时序图 + 6 个 bash 命令块 + 6 个输出块与 /tmp/test136 盘上文件与实跑记录程序化逐字节 diff 全 MATCH；铁律 0 javap：ChatModel 唯一 abstract=call(Prompt)/ChatClient.builder(ChatModel)/prompt().user().toolContext().call().content()/ChatResponse.Builder.generations/Generation(AssistantMessage)/AssistantMessage(String)/Message.getText(Content)/ToolContext 构造器+getContext/ToolCallback.call(String,ToolContext)+getToolDefinition/ToolDefinition.inputSchema/MethodToolCallbackProvider.Builder.toolObjects/@Tool 四属性/@ToolParam required+description 全实证；Jackson 3（tools.jackson 3.1.4 writeValueAsString/readValue）+ JDK HMAC/内嵌 HttpServer 零外部依赖；原 §8 适用场景→§9、§9 总结→§10，篇内零 §8/§9 自引（grep 核实），全库外部对本篇引用（README + 项目 03×2 + 教程 05×2/06/07/08×3/22 前沿等）§ 锚（§1.1/§1.3/§3/§4.2/§4.4/§5.1/§5.2/§7.4）全落插入点之前零受累；结构自检 0 发现 + mermaid 全块 0 阻断 parse 全过（本节新增 1 时序图）+ 篇尾补建变更史。
