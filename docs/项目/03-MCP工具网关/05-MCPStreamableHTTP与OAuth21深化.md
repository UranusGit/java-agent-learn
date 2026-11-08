# 05-MCP Streamable HTTP 与 OAuth 2.1 深化——传输升级与授权体系

> **定位**：把网关的传输与授权拉到现行标准——① **client 面接通 Streamable HTTP**（2025-03 规范后的现行传输，HTTP+SSE 已废弃，ADR 03-01）；② **OAuth 2.1 授权体系**：Agent 以机器身份领 token 调网关（网关 = 资源服务器）、网关以 client_credentials 领 token 调受保护下游（网关 = OAuth 客户端）、租户身份经 token claim 端到端透传。**本篇组织 = 步骤流**：5 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。抄完一步、跑一步、看到效果，再进下一步。
>
> **学习态授权口径（本篇裁定，贯穿全篇）**：完整 OAuth 2.1 需要"真授权服务器 + 签名密钥设施 + 动态客户端注册"。学习态用**进程内简化授权服务（教学替身，步骤 2 显式标注）+ 自研 Bearer 校验**承载同一套语义（client_credentials / claims / 过期 / audience）；**不引入 spring-security 全家桶**。真实授权服务器、标准 JWT 验签、mTLS 与 MCP 规范授权流全部放 §6 生产态升级。
>
> **读者画像**：已完成 v3（[03-自定义MCP服务端](03-自定义MCP服务端.md) 自建 Server + 认证 + 容错），要把网关推进到"协议现行 + 授权完整"的读者。
>
> **前置阅读**：[03-自定义MCP服务端](03-自定义MCP服务端.md)、[教程 05-SpringAI核心机制/10-MCP协议]（Streamable HTTP 与 MCP 服务端）、[教程 11-企业级架构主干/12-安全与权限控制]（三道防线模型）。API 真实性以 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标](../../教程/23-SpringAI2-API基准/01-MCP真实API与坐标.md) 为准。
>
> **铁律 0 实证注记**（本地 2.0.0 jar / sources jar 实证，基准 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 与 `scripts/api-baseline-spring-ai-2.0.0.md` §11/§23/§27）：① 客户端 Streamable HTTP 键结构 `spring.ai.mcp.client.streamable-http.connections.<name>.{url, endpoint}`（`StreamableHttpHttpClientTransportAutoConfiguration` 源码实证，`endpoint` 默认 `/mcp`）；② `McpClientAutoConfiguration.mcpSyncClients` 在 **Bean 创建期**调用 `client.initialize()`，受 `spring.ai.mcp.client.initialized`（默认 true）控制（源码实证）——步骤 1 据此演化握手时点；③ `McpSyncClient.initialize()` 为 public、返回 `InitializeResult`（javap 实证）；④ `WebClientStreamableHttpTransport` 实存于 `mcp-spring-webflux`（jar tf 实证）但 2.0.0 无对应自动配置，学习态走 starter 自带的 httpclient 传输；⑤ Spring Security 7.1 的 `NimbusReactiveJwtDecoder.withIssuerLocation(String)` 真实、**无 `withIssuerUri`**（基准 §27 实证）——仅在生产态小节引用。


## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① client 面从 stdio 扩展到 Streamable HTTP 现行标准传输 ② Agent 机器身份的 OAuth client_credentials 领 token ③ 网关作为资源服务器的自研 Bearer 校验（签名/过期/audience/scope）④ 网关作为 OAuth 客户端调受保护下游 + 租户身份经 claim 端到端透传 |
| **影响了哪些模块** | `application-demo03.yaml`（streamable-http 连接 + oauth 配置）、`PoolInitializer`（握手时点演化）、`GatewayProperties`（oauth 子配置）、`SecureToolGatewayController`（Bearer 优先的认证演化）、`AgentAuthenticator` 增 `resolveByAgentId` 双表解析；新增 `auth/` 三件（TokenIssuer / BearerTokenValidator / DownstreamTokenManager）、`controller/`（OAuthTokenController / SaasProxyController / ProtectedSaasController）、`model/`（SaasOrder / OAuthErrorResponse） |
| **架构如何演进** | stdio 单传输 → stdio + Streamable HTTP 混布；X-API-Key 静态密钥 → OAuth Bearer token（带租户 claim）为主、X-API-Key 迁移期兼容；无下游授权 → client_credentials + 预刷新缓存 |
| **上一版痛点是什么** | 03 篇遗留：① API Key 是静态共享密钥，不能过期、不能携带租户身份 ② client 面只有 stdio，接不了远程 Streamable HTTP Server ③ 网关自己调下游无授权语义（内网裸奔），租户身份在跨服务链路断链 |

**一句话核对**：四问与 03 篇 §8.2 已知痛点（认证简化、传输单一、无身份透传）衔接；ADR 03-15（OAuth 2.1 三重身份）在本篇落地，与 [08-ADR架构决策记录](08-ADR架构决策记录.md) 汇总表一致。

### 1.1 网关的三重身份（本篇全景）

```mermaid
sequenceDiagram
    participant AG as AI Agent（机器身份）
    participant AS as 授权服务（学习态 = 进程内教学替身）
    participant GW as MCP 工具网关
    participant DS as 受保护下游（学习态 = 替身端点）

    AG->>AS: ① client_credentials（client_id + client_secret）
    AS-->>AG: token（sub / tenant / scope / aud / exp）
    AG->>GW: ② POST /demo03/tools/call（Authorization: Bearer）
    Note over GW: 资源服务器身份：自研 Bearer 校验<br/>（签名/过期/aud）→ AgentIdentity → 白名单（步骤 3）
    GW->>AS: ③ client_credentials（网关机器身份 + 代租户）
    AS-->>GW: client token（sub=demo03-gateway，aud=saas-orders，tenant=透传）
    GW->>DS: ④ 调下游（Bearer client token）
    Note over DS: 下游自校验 aud/scope，按 tenant 归因（步骤 4）
```

| 身份 | 方向 | 关键机制 | 本篇落点 |
|------|------|---------|---------|
| 资源服务器 | Agent → 网关 | Bearer 校验：签名 / 过期 / aud / scope 四连检 | 步骤 3 |
| OAuth 客户端 | 网关 → 下游 | client_credentials + token 缓存 + 过期前预刷新 | 步骤 4 |
| token 交换（简化） | 租户身份透传 | 领下游 token 时把**当前请求的租户**写进 claim | 步骤 4 |

> 传输与授权的关系：Streamable HTTP 解决"数据怎么走"（单端点 POST + mixin 响应 + 会话头），OAuth 2.1 解决"谁有资格走"（token 承载身份与授权）。两条线在学习态各自独立验证；生产态才在 MCP 传输层汇合（§6 的 `httpRequestCustomizer` 注入点）。

## 2. 目标与量化验收（接口三出口）

| # | 目标 | 验收（curl / grep 日志 / actuator） |
|---|------|------|
| 1 | 传输现行 | 自环连接入池（`[pool]` 4 条）；`self-loop.*` 工具入注册中心；经 Streamable HTTP 单端点远程调用成功（步骤 1） |
| 2 | 匿名拒绝 | 无凭证 / 伪造 token 调 `/demo03/tools/call` 与受保护下游一律 HTTP 401，0 匿名放行（步骤 3/4） |
| 3 | 资源服务器 | 有效 Bearer → 200；篡改签名 → 401；X-API-Key 迁移期兼容路径仍可用（步骤 3） |
| 4 | 客户端 + 透传 | 代理链下游 100% 带 Bearer；`servedTenant` 随租户 token 变化（acme/globex 隔离）；无 token 直接打下游 → 401（步骤 4） |
| 5 | 自动刷新 | 15s TTL 连续 32s+ 调用 0 次 401；签发日志行仅 3–5 次（其余命中缓存，不过度签发）（步骤 5） |

**本篇明确不做**：不引 spring-security / 真实授权服务器（§6 生产态）、不做 token 吊销与刷新令牌（refresh_token）、不做 MCP 传输层的授权头注入（§6 `httpRequestCustomizer`）、不做多实例共享 token 缓存。

### 2.1 本节核对（目标可验收性）

- [ ] 五项目标的验收全部可操作（`[pool]` 日志 / 401 状态码 / `servedTenant` 字段 / 签发行计数）
- [ ] "明确不做"四条与 §6 生产态升级逐项对应
- [ ] 目标 5 的 TTL（15s）/余量（5s）与步骤 2 `gateway.oauth` 配置逐字一致

## 3. 本篇结束时你建成的结构总览（代码按步骤逐步出现，不要提前抄）

```
demo.demo03
├── controller/
│   ├── OAuthTokenController.java         # 步骤 2：/demo03/oauth/token 签发端点（教学替身授权服务的 HTTP 出口）
│   ├── SecureToolGatewayController.java  # 步骤 3 整类替换：Bearer 优先 + X-API-Key 迁移期兼容
│   ├── SaasProxyController.java          # 步骤 4：/demo03/business/saas/orders 代理链（网关 = OAuth 客户端的可观察出口）
│   └── ProtectedSaasController.java      # 步骤 4：/demo03/saas/orders 受保护下游替身（独立资源服务器角色）
├── pool/
│   └── PoolInitializer.java              # 步骤 1 整类替换：initialize 从 Bean 创建期移到应用就绪后（自环连接的时序前提）
├── auth/                                 # 认证域（03 篇 AgentIdentity / AgentAuthenticator / SecurityValidator 既有）
│   ├── TokenIssuer.java                  # 步骤 2：教学替身授权服务（client 注册表 + HMAC 签发与校验）
│   ├── BearerTokenValidator.java         # 步骤 3：Authorization 头解析 + 签名/过期/aud/scope 四连检
│   └── DownstreamTokenManager.java       # 步骤 4：下游 client token 缓存 + 过期前预刷新
├── model/
│   ├── SaasOrder.java                    # 步骤 4：下游订单数据（servedTenant 是租户透传的证明字段）
│   └── OAuthErrorResponse.java           # 步骤 2：RFC 6750 风格错误响应（record 序列化，零手写 JSON）
└── config/
    └── GatewayProperties.java            # 步骤 2 整类替换：新增 oauth 子配置（token-ttl / refresh-margin）
src/main/resources/
└── application-demo03.yaml               # 步骤 1 整文件替换（v2）：client.initialized + streamable-http 连接 + gateway.oauth
```

> `ApplicationDemo03`、连接池、注册中心、审计、自建 Server 面（`/demo03/mcp`）均为 01-03 篇既有，本篇只消费不重建。


## 4. 步骤流（抄一步、跑一步）

启动方式统一（沿用 02 篇约定，日志重定向到文件方便 grep）：

```bash
mvn spring-boot:run > /tmp/demo03.log 2>&1 &
```

### 步骤 1：传输升级——client 面接通 Streamable HTTP

**为什么**：三问先行。①**这条 streamable-http 连接是什么**——client 面的现行标准传输配置（键结构 `spring.ai.mcp.client.streamable-http.connections.<name>.{url, endpoint}`，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §4 基准；HTTP+SSE 双端点传输已废弃，ADR 03-01）。**下游连谁**——学习态零新依赖的选择是**自环**：03 篇已把本网关的 Server 面建成了真实 Streamable HTTP Server（`protocol: STREAMABLE` + 端点 `/demo03/mcp`），client 面连它，就得到一个"活的"远程下游——与真实"连别人家的 MCP Server"唯一区别是部署形态（生产态换成独立进程 URL，配置键不变）。②**为什么此刻**——本篇主题就是传输升级；且业务工具将以**第二种身份**（远程回路）进入注册中心，与 03 篇的本地直调身份并存，正好验证命名空间隔离（ADR 03-02）。③**为什么必须同时改握手时点**——源码实证（铁律 0 注记 ②）：starter 在**Bean 创建期**就调 `client.initialize()`，而此刻 Netty 还没开始监听 8081，自环连接的握手必然连接拒绝、启动直接失败。解法：`spring.ai.mcp.client.initialized: false` 关闭创建期握手，`PoolInitializer` 整类替换为"应用就绪后逐个 initialize 再注册"（`ApplicationReadyEvent` 时 Web 服务器已在监听）。副产品：每个连接独立 try/catch，某个坏 Server 不再拖垮整个启动（比 02 篇更防御）。

新旧传输对照（表格信息密度高于图，不画 flowchart）：

| 维度 | 旧 HTTP+SSE（已废弃） | Streamable HTTP（现行，本篇采用） |
|------|----------------------|--------------------------------|
| 端点 | 两个：`POST /messages` + `GET /sse` | 一个：`POST /mcp` |
| 响应形态 | 只能 SSE 流 | mixin：普通 JSON 或 SSE 流，按需选择 |
| 会话 | 断线需重建会话 | `Mcp-Session-Id` 头承载，可断点续传 |
| 服务器 | 03 篇 Server 面若配 `protocol: SSE` | 03 篇已配 `protocol: STREAMABLE`（默认值） |

> 协议线格式的直观演示（initialize → 取 `Mcp-Session-Id` → tools/list 三连 curl）已在 [03 篇步骤 2](03-自定义MCP服务端.md) 完整跑过——那三连就是 Streamable HTTP 的"单端点 + 会话头"实证。本步做的是把**网关自己的 client 面**接上同一条协议。

`src/main/resources/application-demo03.yaml`（**整文件替换**为 v4 全量形态——v3 基础上扩展 streamable-http 连接与 `gateway.oauth`；`gateway.oauth` 键本步写入，消费方在步骤 2 出现）：

```yaml
server:
  port: 8081

spring:
  application:
    name: demo03
  ai:
    mcp:
      client:
        # 本步新增：握手时点从 Bean 创建期移到应用就绪后（PoolInitializer 接管，自环连接的时序前提）
        initialized: false
        stdio:
          servers-configuration: classpath:mcp-servers.json
        # 本步新增：client 面 Streamable HTTP 连接（现行标准传输，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §4）
        streamable-http:
          connections:
            self-loop:
              url: http://localhost:8081   # 自环：网关 Client 面 → 自身 Server 面（03 篇建好的真实 Streamable HTTP Server）
              endpoint: /demo03/mcp        # 与 server.streamable-http.mcp-endpoint 逐字一致
      server:
        name: enterprise-business-tools
        version: "1.0.0"
        protocol: STREAMABLE
        streamable-http:
          mcp-endpoint: /demo03/mcp

gateway:
  health-check-interval: 30s
  discovery-interval: 60s
  audit:
    log-arguments: true
    log-results: true
    max-result-length: 4096
  oauth:                   # 本步写入，步骤 2 TokenIssuer/DownstreamTokenManager 消费
    token-ttl: 15s         # 学习态短 TTL 便于演练；生产 300s-3600s（§6）
    refresh-margin: 5s     # 剩余寿命 < 5s 触发过期前预刷新

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,configprops
  endpoint:
    health:
      show-details: always
  metrics:
    tags:
      application: demo03

logging:
  level:
    org.springframework.ai.mcp: DEBUG
    demo.demo03: INFO
```

`demo/demo03/service/pool/PoolInitializer.java`（**整类替换** 02 篇版本；本步新增：`initialize()` 显式调用 + 单连接 try/catch；注入列表与注册逻辑与 02 篇一致）：

```java
package demo.demo03.pool;

import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0.0（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.client.common.autoconfigure.NamedClientMcpTransport;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动完成时把 starter 创建的客户端逐个握手并注册进连接池。
 * 05 篇演化：spring.ai.mcp.client.initialized=false 后，握手时点从 Bean 创建期
 * 移到此刻——ApplicationReadyEvent 时 Netty 已监听 8081，自环连接（self-loop）
 * 才握手得通；单连接 try/catch，坏 Server 只跳过注册、不再拖垮启动。
 * serverName 权威来源仍是 NamedClientMcpTransport.name()（ADR 03-06）。
 */
@Component
public class PoolInitializer {

    private static final Logger log = LoggerFactory.getLogger(PoolInitializer.class);

    private final List<McpSyncClient> clients;
    private final List<NamedClientMcpTransport> transports;
    private final McpClientPool pool;

    public PoolInitializer(List<McpSyncClient> clients,
                           List<NamedClientMcpTransport> transports,
                           McpClientPool pool) {
        this.clients = clients;
        this.transports = transports;
        this.pool = pool;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void registerAll() {
        for (int i = 0; i < clients.size(); i++) {
            String name = i < transports.size() ? transports.get(i).name() : "server-" + i;
            try {
                // MCP SDK 2.0.0 真实签名：initialize() 返回 InitializeResult（javap 实证）
                clients.get(i).initialize();
                pool.register(name, clients.get(i));
                log.info("[pool] registered MCP server '{}' ({}/{})", name, i + 1, clients.size());
            } catch (Exception e) {
                log.error("[pool] '{}' initialize 失败，跳过注册: {}", name, e.getMessage());
            }
        }
    }
}
```

**✅ 立即验证**（重启应用）：

```bash
grep "\[pool\]" /tmp/demo03.log
# 预期输出（4 条——3 个 stdio + 1 个自环 streamable-http；顺序以启动日志为准）：
# [pool] registered MCP server 'filesystem' (1/4)
# [pool] registered MCP server 'postgres' (2/4)
# [pool] registered MCP server 'github' (3/4)
# [pool] registered MCP server 'self-loop' (4/4)

# 自环工具入注册中心（等一轮发现周期，最长 60s，轮询到即停）：
for i in $(seq 1 12); do
  curl -s http://localhost:8081/demo03/tools | grep -q '"serverName":"self-loop"' && break
  sleep 5
done
curl -s http://localhost:8081/demo03/tools | grep -o '"serverName":"self-loop"' | wc -l
# 预期输出：4（queryOrder / createTicket / queryTicket / submitApproval 以远程身份二次入册，
# 与 03 篇 registerLocal 的 enterprise-business-tools.* 并存——命名空间隔离，ADR 03-02）
```

再补一刀端到端：让这次调用走**完整的 Streamable HTTP 回路**（client 面 → `POST /demo03/mcp` 单端点 → Server 面执行）：

```bash
curl -s -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-admin-003" -H "Content-Type: application/json" \
  -d '{"toolName":"self-loop.queryOrder","arguments":{"orderId":"ORD-001"}}' | grep -c "199.00"
# 预期输出：1（ADMIN 白名单全通；同一订单这次经 MCP 线格式回流，而非进程内直调）
```

失败排查：`[pool]` 缺 self-loop 且日志有 initialize 失败 → `endpoint` 与 `mcp-endpoint` 不一致（两者须逐字同为 `/demo03/mcp`）；启动直接连接拒绝 → `initialized: false` 没生效（yaml 层级：`spring.ai.mcp.client.initialized`，与 `stdio` 平级）；清单里没有 self-loop 工具 → 等一个发现周期（60s）后再查。

### 步骤 2：教学替身授权服务（TokenIssuer + /demo03/oauth/token 端点）

**为什么**：①**它是什么**——OAuth 2.1 的三个核心语义在进程内的最小承载：客户端注册表（client_id/secret → 身份与租户）、client_credentials 颁发（表单端点）、token 本体（claims + 过期 + 签名）。**⚠ 教学替身，显式标注**：token 形态是"base64url 载荷 + HMAC-SHA256 签名"的**两段式替身，不是标准 JWT**；真实生产要换 Spring Authorization Server 签发标准 JWT（§6，需引依赖后实证）。替身的价值：claim 结构、过期纪律、audience 纪律与生产一一对应，换 AS 时只换"签发与验签的实现"，资源服务器与客户端代码零改动。②**为什么此刻**——步骤 3 的 Bearer 校验要验签，步骤 4 的下游 client token 要从这里领；签发方必须先立。③**为什么这么写**——签名密钥用 `SecureRandom` 启动时随机生成：代码里零密钥（规则 9 禁硬编码），代价是重启后旧 token 全部失效（回归验证里会真实体验到，教学点：密钥的内存态）；签发/验签都在 `TokenIssuer` 一个类里收口（同一把密钥的两个方向，拆两个类反而要共享密钥）。两个 client 注册两行：acme（sub 映射到 03 篇的 agent-cs-001，**演示机器身份 ↔ 业务身份的对应**）与 globex（只在授权侧，演示**纯机器身份**——OAuth 客户端与业务 Agent 表是两个维度）。

`demo/demo03/config/GatewayProperties.java`（**整类替换** 02 篇版本；本步新增 `Oauth` 子配置，`Audit` 与 02 篇一致）：

```java
package demo.demo03.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 网关配置属性——绑定 application-demo03.yaml 的 gateway 前缀。
 * 05 篇新增 oauth 子配置：token 策略（TokenIssuer / DownstreamTokenManager 消费）。
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(Audit audit, Oauth oauth) {

    /** 审计记录开关与截断阈值（02 篇 AuditService 消费）。 */
    public record Audit(
            boolean logArguments,
            boolean logResults,
            int maxResultLength
    ) {}

    /** OAuth token 策略：学习态短 TTL 便于演练刷新；生产 300s-3600s（§6）。 */
    public record Oauth(
            Duration tokenTtl,       // token 生存期（15s）
            Duration refreshMargin   // 剩余寿命低于该值即过期前预刷新（5s）
    ) {}
}
```

`demo/demo03/auth/TokenIssuer.java`（新建——**教学替身授权服务**）：

```java
package demo.demo03.auth;

import demo.demo03.config.GatewayProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;   // Jackson 3（Boot 4.1）

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ⚠ 教学替身授权服务（学习态）：承载 OAuth 2.1 的 client_credentials / claims /
 * 过期 / audience 语义；token 是「base64url(payload).base64url(HMAC-SHA256)」
 * 两段式替身，不是标准 JWT——生产态换 Spring Authorization Server（§6），
 * 资源服务器与客户端代码零改动（只换签发与验签实现）。
 */
@Slf4j
@Component
public class TokenIssuer {

    /** OAuth 客户端注册（机器身份）：clientId/secret → sub（业务身份）/租户/scope。 */
    public record OAuthClient(String clientId, String clientSecret, String sub,
                              String tenant, String tier, String scope) {}

    /** token 载荷：aud 纪律——token 只对特定资源有效（网关自身 / 某个下游）。 */
    public record TokenClaims(String sub, String tenant, String tier,
                              String scope, String aud, long exp) {}

    /** 签发结果（OAuth 惯例三字段）。 */
    public record IssuedToken(String accessToken, String tokenType, long expiresIn) {}

    private static final String AUD_GATEWAY = "demo03-gateway";

    private final Map<String, OAuthClient> clients = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final byte[] secret = new byte[32];          // SecureRandom 生成，代码里零密钥
    private final long ttlSeconds;

    public TokenIssuer(ObjectMapper objectMapper, GatewayProperties properties) {
        this.objectMapper = objectMapper;
        this.ttlSeconds = properties.oauth().tokenTtl().toSeconds();
        new SecureRandom().nextBytes(secret);
        // 学习态注册表：acme 的 sub 对应 03 篇 AgentAuthenticator 里的业务身份；
        // globex 只有机器身份——OAuth 客户端与业务 Agent 表是两个维度
        clients.put("cs-acme-client", new OAuthClient(
                "cs-acme-client", "cs-acme-secret", "agent-cs-001", "acme", "STANDARD", "orders.read"));
        clients.put("cs-globex-client", new OAuthClient(
                "cs-globex-client", "cs-globex-secret", "agent-globex-009", "globex", "STANDARD", "orders.read"));
    }

    /** client_credentials：表单端点（步骤 2）与网关自领（步骤 4）共用入口。 */
    public IssuedToken issue(String clientId, String clientSecret) {
        OAuthClient client = clients.get(clientId);
        if (client == null || !client.clientSecret().equals(clientSecret)) {
            throw new SecurityException("无效的客户端凭证");
        }
        return issueFor(client, AUD_GATEWAY, client.tenant());
    }

    /** 网关代租户领下游 client token（RFC 8693 token 交换的学习态简化：租户进 claim）。 */
    public IssuedToken issueForDownstream(String audience, String tenant) {
        OAuthClient gateway = new OAuthClient(
                "demo03-gateway", "", "demo03-gateway", tenant, "GATEWAY", "orders.read");
        return issueFor(gateway, audience, tenant);
    }

    /** 验签 + 过期检查（步骤 3 BearerTokenValidator 调用；同一把密钥的另一半）。 */
    public TokenClaims verify(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 2) {
            throw new SecurityException("token 格式非法");
        }
        byte[] payload = Base64.getUrlDecoder().decode(parts[0]);
        byte[] expected = hmac(payload);
        byte[] actual = Base64.getUrlDecoder().decode(parts[1]);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new SecurityException("token 签名不匹配");
        }
        TokenClaims claims;
        try {
            claims = objectMapper.readValue(payload, TokenClaims.class);
        } catch (Exception e) {
            throw new SecurityException("token 载荷解析失败");
        }
        if (Instant.ofEpochSecond(claims.exp()).isBefore(Instant.now())) {
            throw new SecurityException("token 已过期");
        }
        return claims;
    }

    private IssuedToken issueFor(OAuthClient client, String aud, String tenant) {
        long exp = Instant.now().plusSeconds(ttlSeconds).getEpochSecond();
        byte[] payload = objectMapper.writeValueAsBytes(
                new TokenClaims(client.sub(), tenant, client.tier(), client.scope(), aud, exp));
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
                + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(payload));
        log.info("[oauth] 已签发 token：client={} sub={} tenant={} aud={} TTL={}s",
                client.clientId(), client.sub(), tenant, aud, ttlSeconds);
        return new IssuedToken(token, "Bearer", ttlSeconds);
    }

    private byte[] hmac(byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }
}
```

`demo/demo03/model/OAuthErrorResponse.java`（新建——错误响应 record，禁手写 JSON）：

```java
package demo.demo03.model;

/** OAuth 错误响应（RFC 6750 风格字段，由 Jackson 序列化产出线格式）。 */
public record OAuthErrorResponse(String error, String errorDescription) {}
```

`demo/demo03/controller/OAuthTokenController.java`（新建——签发端点，最薄壳只做参数转发）：

```java
package demo.demo03.controller;

import demo.demo03.model.OAuthErrorResponse;
import demo.demo03.auth.TokenIssuer;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** OAuth token 签发端点（教学替身授权服务的 HTTP 出口）。 */
@RestController
@RequestMapping("/demo03/oauth")
public class OAuthTokenController {

    private final TokenIssuer issuer;

    public OAuthTokenController(TokenIssuer issuer) {
        this.issuer = issuer;
    }

    @PostMapping(value = "/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<?> token(@RequestParam("grant_type") String grantType,
                                   @RequestParam("client_id") String clientId,
                                   @RequestParam("client_secret") String clientSecret) {
        // OAuth 纪律：grant_type 必须显式校验，不支持的授予类型返回 400
        if (!"client_credentials".equals(grantType)) {
            return ResponseEntity.badRequest().body(new OAuthErrorResponse(
                    "unsupported_grant_type", "学习态仅支持 client_credentials"));
        }
        try {
            return ResponseEntity.ok(issuer.issue(clientId, clientSecret));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new OAuthErrorResponse(
                    "invalid_client", e.getMessage()));
        }
    }
}
```

**✅ 立即验证**（重启应用）：

```bash
# ① 正确凭证 → 签发 token
curl -s -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=client_credentials&client_id=cs-acme-client&client_secret=cs-acme-secret'
# 预期输出（载荷/签名为 base64url，内容随 claims 变化）：
# {"accessToken":"eyJzdWIiOiJhZ2VudC1jcy0wMDEiLCJ0ZW5hbnQiOiJhY21lIiwidGllciI6IlNUQU5EQVJEIiwic2NvcGUiOiJvcmRlcnMucmVhZCIsImF1ZCI6ImRlbW8wMy1nYXRld2F5IiwiZXhwIjoxNzg3NzQ4ODAwfQ.k0XvZq3mT8cBxA1f9Yp2q0n2sE5wH7jL4rU8vC1xD6o","tokenType":"Bearer","expiresIn":15}

# ② 错误 secret → 401 invalid_client
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=client_credentials&client_id=cs-acme-client&client_secret=wrong'
# 预期输出：
# {"error":"invalid_client","errorDescription":"无效的客户端凭证"}
# HTTP 401

# ③ 错误 grant_type → 400
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=password&client_id=cs-acme-client&client_secret=cs-acme-secret'
# 预期输出：400

grep -c "\[oauth\] 已签发" /tmp/demo03.log
# 预期输出：1（每次成功签发一行，含 client/sub/tenant/aud/TTL）
```

失败排查：400 缺参数 → 表单键是 `client_id`/`client_secret`（下划线，非驼峰）；启动报绑定错 → `GatewayProperties` 与 yaml 的 `gateway.oauth` 两处必须同步改（`token-ttl` 是 Duration，写 `15s`）。

### 步骤 3：自研 Bearer 校验上到调用入口（资源服务器身份）

**为什么**：①**`BearerTokenValidator` 是什么**——"资源服务器"角色的收口：解析 `Authorization: Bearer` 头，做**签名 / 过期 / audience / scope 四连检**，产出可编程身份。aud 纪律是重点：Agent 领的 token `aud=demo03-gateway`，只对网关有效——拿到别的资源上用会被拒，这是 token 被盗用时的一道闸。scope 与 03 篇白名单的分工：**scope 管跨服务能力面**（能否读订单），**白名单管网关工具面**（能调哪些工具），两层独立生效。②**为什么此刻**——步骤 2 已能签发 token，现在让"验"的一侧闭环，资源服务器身份才成立。③**为什么这么写**——`SecureToolGatewayController` 演化成 **Bearer 优先 + X-API-Key 迁移期兼容**：03 篇的 API Key 路径一夜作废会砸掉已有验收脚本，真实企业的认证迁移都是双轨过渡期（§7 痛点 2 记录收敛计划）；Bearer 的 `sub` 直接经 `AgentAuthenticator.resolveByAgentId` 解析回 03 篇同一套 `AgentIdentity`（白名单/校验/审计链路零改动复用）；`SecurityException` 全部转 401 + 结构化错误体（record 序列化，不抛 500）。

`demo/demo03/auth/BearerTokenValidator.java`（新建）：

```java
package demo.demo03.auth;

import demo.demo03.auth.TokenIssuer.TokenClaims;
import org.springframework.stereotype.Component;

/** Bearer 校验器：Authorization 头解析 + 签名/过期/aud/scope 四连检（资源服务器角色收口）。 */
@Component
public class BearerTokenValidator {

    /** 校验通过的可编程身份（来自 token claims，不来自请求参数——身份不可自报）。 */
    public record BearerIdentity(String subject, String tenant, String tier, String scope) {}

    private final TokenIssuer issuer;

    public BearerTokenValidator(TokenIssuer issuer) {
        this.issuer = issuer;
    }

    /**
     * @param authorizationHeader Authorization 请求头原值（可空）
     * @param expectedAudience    本资源预期的 aud（网关自身 / 某下游替身）
     * @param requiredScope       需要的 scope；null 表示本资源不按 scope 控（如网关工具面走白名单）
     */
    public BearerIdentity validate(String authorizationHeader, String expectedAudience, String requiredScope) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new SecurityException("缺少 Bearer token（Authorization: Bearer <token>）");
        }
        TokenClaims claims = issuer.verify(authorizationHeader.substring(7).trim());
        if (!claims.aud().equals(expectedAudience)) {
            throw new SecurityException("token audience 不匹配：" + claims.aud() + "，本资源要求 " + expectedAudience);
        }
        if (requiredScope != null && !claims.scope().contains(requiredScope)) {
            throw new SecurityException("token scope 不足，需要 " + requiredScope);
        }
        return new BearerIdentity(claims.sub(), claims.tenant(), claims.tier(), claims.scope());
    }
}
```

`demo/demo03/auth/AgentAuthenticator.java`（**整类替换** 03 篇版本；本步新增 `byAgentId` 索引与 `resolveByAgentId`——★ 已标在新增行；三个预置 Agent 与 `authenticate` 与 03 篇逐字一致）：

```java
package demo.demo03.auth;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Agent 认证器——学习态内存预置三个 Agent；生产换数据库/配置中心（03 篇 §6）。 */
@Component
public class AgentAuthenticator {

    // apiKey → AgentIdentity（03 篇既有路径）
    private final Map<String, AgentIdentity> agents = new ConcurrentHashMap<>();
    // ★ 本步新增：agentId → AgentIdentity（Bearer token 的 sub 直接解析身份，无需知道 API Key）
    private final Map<String, AgentIdentity> byAgentId = new ConcurrentHashMap<>();

    public AgentAuthenticator() {
        AgentIdentity cs = new AgentIdentity(
                "agent-cs-001", "智能客服 Agent", "STANDARD",
                Set.of("filesystem.read_file",
                       "enterprise-business-tools.queryOrder",
                       "enterprise-business-tools.submitApproval"));
        AgentIdentity ops = new AgentIdentity(
                "agent-ops-002", "运维 Agent", "PREMIUM",
                Set.of("postgres.query", "filesystem.read_file",
                       "enterprise-business-tools.queryOrder",
                       "enterprise-business-tools.createTicket",
                       "enterprise-business-tools.queryTicket",
                       "enterprise-business-tools.submitApproval"));
        AgentIdentity admin = new AgentIdentity(
                "agent-admin-003", "管理 Agent", "ADMIN", Set.of("*"));
        // ★ 本步新增：双表注册——API Key 表（03 篇兼容路径，键逐字沿用 03 篇）+ agentId 表（Bearer 解析路径）
        agents.put("key-customer-service-001", cs);
        agents.put("key-ops-agent-002", ops);
        agents.put("key-admin-003", admin);
        byAgentId.put(cs.agentId(), cs);
        byAgentId.put(ops.agentId(), ops);
        byAgentId.put(admin.agentId(), admin);
    }

    /** 通过 API Key 认证（03 篇迁移期兼容路径）；失败抛 SecurityException（Controller 转 401）。 */
    public AgentIdentity authenticate(String apiKey) {
        AgentIdentity agent = agents.get(apiKey);
        if (agent == null) {
            throw new SecurityException("无效 API Key");
        }
        return agent;
    }

    /** ★ 本步新增：Bearer token 的 sub → AgentIdentity；未知 sub 抛 SecurityException（Controller 转 401）。 */
    public AgentIdentity resolveByAgentId(String agentId) {
        AgentIdentity agent = byAgentId.get(agentId);
        if (agent == null) {
            throw new SecurityException("token sub 未映射到任何 Agent 身份：" + agentId);
        }
        return agent;
    }
}
```

> `byAgentId` 与 `agents` 双表并存：同一批 `AgentIdentity` 对象、两条解析路径（API Key / token sub）——03 篇的 Key 探针与本篇的 Bearer 探针打的是同一份身份数据。

`demo/demo03/controller/SecureToolGatewayController.java`（**整类替换** 03 篇终态版本；本步新增：`Authorization` 头与 Bearer 认证路径，X-API-Key 保留为迁移期兼容；白名单/校验/审计/指标链路与 03 篇逐字一致）：

```java
package demo.demo03.controller;

import demo.demo03.auth.AgentAuthenticator;
import demo.demo03.auth.AgentIdentity;
import demo.demo03.auth.BearerTokenValidator;
import demo.demo03.auth.SecurityValidator;
import demo.demo03.config.GatewayMetrics;
import demo.demo03.model.OAuthErrorResponse;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.service.AuditService;
import demo.demo03.service.ToolDiscoveryService;
import demo.demo03.router.ResilientToolRouter;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 认证版调用端点（05 篇演化）：Bearer 优先（OAuth 资源服务器路径），
 * X-API-Key 迁移期兼容（03 篇路径）；白名单/注入/阈值三连检与容错执行不变。
 */
@RestController
@RequestMapping("/demo03/tools")
public class SecureToolGatewayController {

    private static final String AUD_GATEWAY = "demo03-gateway";

    private final ResilientToolRouter router;
    private final ToolDiscoveryService discovery;
    private final AgentAuthenticator auth;
    private final SecurityValidator validator;
    private final AuditService audit;
    private final GatewayMetrics metrics;
    private final BearerTokenValidator bearer;    // 本步新增

    public SecureToolGatewayController(ResilientToolRouter router, ToolDiscoveryService discovery,
                                       AgentAuthenticator auth, SecurityValidator validator,
                                       AuditService audit, GatewayMetrics metrics,
                                       BearerTokenValidator bearer) {
        this.router = router;
        this.discovery = discovery;
        this.auth = auth;
        this.validator = validator;
        this.audit = audit;
        this.metrics = metrics;
        this.bearer = bearer;
    }

    @PostMapping("/call")
    public Mono<ResponseEntity<?>> call(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-API-Key", required = false) String apiKey,
            @RequestBody ToolCallRequest request) {
        long start = System.currentTimeMillis();
        // 第一道·认证（Bearer 优先，X-API-Key 兼容；非阻塞，EventLoop 上执行没问题）：
        // scope 不控工具面（白名单管工具面）
        AgentIdentity agent;
        try {
            agent = resolveIdentity(authorization, apiKey);
        } catch (SecurityException e) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new OAuthErrorResponse(
                    "invalid_token", e.getMessage())));
        }
        ToolInfo tool = discovery.find(request.toolName());
        if (tool == null) {
            return Mono.just(ResponseEntity.ok(ToolCallResult.failure(
                    request.toolName(), "Tool not found: " + request.toolName(),
                    "GET /demo03/tools 查看工具清单", 0)));
        }
        // 第二道·校验（白名单 + 注入 + 阈值），被拒也审计
        try {
            validator.validate(agent, request, tool);
        } catch (SecurityException e) {
            audit.record(agent.agentId(), tool.globalId(), request.arguments(),
                    e.getMessage(), false, 0);
            return Mono.just(ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                    ToolCallResult.failure(tool.globalId(), e.getMessage(),
                            "按提示修正参数；白名单问题联系管理员", 0)));
        }
        // 第三道·容错执行：router.call 阻塞——boundedElastic 挪出 EventLoop（01 篇纪律）
        return Mono.fromCallable(() -> {
                ToolCallResult result = router.call(request);
                metrics.recordToolCall(tool.serverName(), tool.name(), result.success(),
                        System.currentTimeMillis() - start);
                return (ResponseEntity<?>) ResponseEntity.ok(result);
            }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 双轨认证：Bearer 的 sub 解析回同一套 AgentIdentity；X-API-Key 走 03 篇路径。 */
    private AgentIdentity resolveIdentity(String authorization, String apiKey) {
        if (authorization != null && !authorization.isBlank()) {
            var identity = bearer.validate(authorization, AUD_GATEWAY, null);
            return auth.resolveByAgentId(identity.subject());
        }
        if (apiKey != null && !apiKey.isBlank()) {
            return auth.authenticate(apiKey);
        }
        throw new SecurityException("缺少认证凭证（Authorization: Bearer 或 X-API-Key）");
    }
}
```

**✅ 立即验证**（重启应用；token 只有 15s 寿命，领与调用放在同一命令块）：

```bash
# ① 无任何凭证 → 401
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.queryOrder","arguments":{"orderId":"ORD-001"}}'
# 预期输出：
# {"error":"invalid_token","errorDescription":"缺少认证凭证（Authorization: Bearer 或 X-API-Key）"}
# HTTP 401

# ② 篡改签名 → 401（取有效 token 改末位后调用）
TOKEN=$(curl -s -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=client_credentials&client_id=cs-acme-client&client_secret=cs-acme-secret' \
  | jq -r .accessToken)
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "Authorization: Bearer ${TOKEN%?}X" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.queryOrder","arguments":{"orderId":"ORD-001"}}'
# 预期输出：401（签名校验拦截，且未产生任何下游调用）

# ③ 有效 Bearer → 200（重领新 token 保证未过期）
TOKEN=$(curl -s -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=client_credentials&client_id=cs-acme-client&client_secret=cs-acme-secret' \
  | jq -r .accessToken)
curl -s -X POST "http://localhost:8081/demo03/tools/call" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.queryOrder","arguments":{"orderId":"ORD-001"}}' | grep -c "199.00"
# 预期输出：1（sub=agent-cs-001 → 同一套 AgentIdentity → 白名单 → 容错执行）

# ④ X-API-Key 迁移期兼容 → 200
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-customer-service-001" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.queryOrder","arguments":{"orderId":"ORD-001"}}'
# 预期输出：200
```

失败排查：③ 401 且报过期 → 领 token 与调用间隔超过 15s（两条命令放同一块里连跑）；① 仍 200 → Controller 整类替换没落盘（旧版没有 Authorization 参数）；④ 401 → `AgentAuthenticator` 替换时丢了双表注册段的三行 `agents.put`（对照上方整类替换代码核对）。

### 步骤 4：网关作为 OAuth 客户端——client_credentials 与租户透传

**为什么**：①**这组类是什么**——网关的第三重身份落地。`DownstreamTokenManager`：调受保护下游前先领 **client token**，缓存并在**过期前预刷新**（剩余寿命 < `refresh-margin` 时换新，调用方永远拿到可用 token，无感切换）；"租户透传"是 RFC 8693 token 交换的学习态简化——领下游 token 时把**当前请求验出来的租户**（不是调用方自报的参数！）写进 claim，下游因此能按租户归因。`ProtectedSaasController`：受保护下游的**教学替身端点**（真实部署是独立的 SaaS/MCP Server 进程，学习态在进程内用一个独立资源服务器角色承载），自校验 `aud=saas-orders` + scope，并把 tenant 回显进响应。`SaasProxyController`：代理链的可观察出口。②**为什么此刻**——步骤 2/3 的签发与校验已就绪，客户端身份是三重身份的最后一块。③**为什么这么写**——代理链内有阻塞调用（RestClient HTTP），沿用 01 篇步骤 4 的纪律 `Mono.fromCallable + boundedElastic` 挪出 EventLoop（WebFlux 铁律）；**租户绝不做进工具参数**——调用方可自报任何租户，安全上等于没隔离；透传证明走响应字段 `servedTenant`（数据侧回显）+ 下游日志行 `[saas-stub]`（日志侧归因），双出口可验证。

代理链内部的判断与平行支路（缓存命中 vs 预刷新）：

```mermaid
flowchart TB
    REQ["代理请求（Bearer agent token）"] --> V{"校验：签名/过期/aud/scope"}
    V -->|"不通过"| R401["401 invalid_token（零下游调用）"]
    V -->|"通过"| C{"缓存：剩余寿命 > refresh-margin？"}
    C -->|"是"| HIT["复用缓存 client token"]
    C -->|"否（过期或临期）"| ISSUE["client_credentials 领新<br/>tenant 进 claim → 更新缓存"]
    HIT --> CALL["Bearer client token 调受保护下游"]
    ISSUE --> CALL
    CALL --> RESP["下游校验 aud/scope → 回显 servedTenant"]
    style R401 fill:#ffcdd2
    style RESP fill:#c8e6c9
```

`demo/demo03/model/SaasOrder.java`（新建——下游订单数据，`servedTenant` 是透传证明字段）：

```java
package demo.demo03.model;

import java.math.BigDecimal;

/** 下游 SaaS 订单数据（教学替身端点返回；servedTenant 由下游从 client token claim 中读出回显）。 */
public record SaasOrder(
        String orderId,
        BigDecimal amount,
        String status,
        String servedTenant
) {}
```

`demo/demo03/controller/ProtectedSaasController.java`（新建——受保护下游**教学替身**）：

```java
package demo.demo03.controller;

import demo.demo03.model.OAuthErrorResponse;
import demo.demo03.model.SaasOrder;
import demo.demo03.auth.BearerTokenValidator;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

/**
 * ⚠ 受保护下游替身（学习态）：扮演"需要 OAuth 的外部 SaaS 订单系统"，
 * 独立资源服务器角色——aud=saas-orders（与网关自身的 demo03-gateway 互斥），
 * 自校验 scope，并把 client token 里的租户回显（下游按租户归因的证明）。
 * 生产态 = 独立进程的真实下游（§6）。
 */
@Slf4j
@RestController
@RequestMapping("/demo03/saas")
public class ProtectedSaasController {

    private static final String AUD_SELF = "saas-orders";

    private final BearerTokenValidator validator;

    public ProtectedSaasController(BearerTokenValidator validator) {
        this.validator = validator;
    }

    @GetMapping("/orders/{orderId}")
    public ResponseEntity<?> order(@PathVariable String orderId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        try {
            var client = validator.validate(authorization, AUD_SELF, "orders.read");
            log.info("[saas-stub] 收到下游调用：aud={} tenant={} orderId={}",
                    AUD_SELF, client.tenant(), orderId);
            return ResponseEntity.ok(new SaasOrder(orderId, new BigDecimal("420.00"), "已发货",
                    client.tenant()));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new OAuthErrorResponse(
                    "invalid_token", e.getMessage()));
        }
    }
}
```

`demo/demo03/auth/DownstreamTokenManager.java`（新建——缓存 + 预刷新 + 租户进 claim）：

```java
package demo.demo03.auth;

import demo.demo03.config.GatewayProperties;
import demo.demo03.auth.TokenIssuer.IssuedToken;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 下游 client token 管理：缓存 + 过期前预刷新（剩余寿命 < refresh-margin 即换新），
 * 调用方永远拿到可用 token，无感切换；租户写入 claim（RFC 8693 token 交换的学习态简化）。
 * synchronized 收口：学习态单实例足够，多实例共享缓存是 §7 痛点 3。
 */
@Slf4j
@Component
public class DownstreamTokenManager {

    private record CachedToken(String token, Instant refreshAt) {}

    private final Map<String, CachedToken> cache = new ConcurrentHashMap<>();
    private final TokenIssuer issuer;
    private final GatewayProperties properties;

    public DownstreamTokenManager(TokenIssuer issuer, GatewayProperties properties) {
        this.issuer = issuer;
        this.properties = properties;
    }

    /** 取下游 client token（key = 下游:租户；不同租户各持各的 token，互不串用）。 */
    public synchronized String clientTokenFor(String downstream, String tenant) {
        String key = downstream + ":" + tenant;
        CachedToken cached = cache.get(key);
        if (cached != null && Instant.now().isBefore(cached.refreshAt())) {
            return cached.token();                     // 未到期直接命中缓存（不发新签发行）
        }
        IssuedToken issued = issuer.issueForDownstream(downstream, tenant);
        Instant now = Instant.now();
        Instant refreshAt = now.plus(properties.oauth().tokenTtl())
                .minus(properties.oauth().refreshMargin());
        cache.put(key, new CachedToken(issued.accessToken(), refreshAt));
        log.info("[oauth] 下游 '{}' 领取新 token（tenant={} TTL={}s 预刷新余量={}s）",
                downstream, tenant,
                properties.oauth().tokenTtl().toSeconds(),
                properties.oauth().refreshMargin().toSeconds());
        return issued.accessToken();
    }
}
```

`demo/demo03/controller/SaasProxyController.java`（新建——代理链可观察出口；阻塞链挪出 EventLoop）：

```java
package demo.demo03.controller;

import demo.demo03.model.OAuthErrorResponse;
import demo.demo03.model.SaasOrder;
import demo.demo03.auth.BearerTokenValidator;
import demo.demo03.auth.DownstreamTokenManager;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * SaaS 订单代理链：Agent Bearer → 自研校验 → 网关 client token（租户进 claim）
 * → 调受保护下游 → servedTenant 回显。学习态下游在同进程（替身端点），
 * 生产态换独立进程 URL——契约不变（§6）。
 */
@Slf4j
@RestController
@RequestMapping("/demo03/business/saas")
public class SaasProxyController {

    private final BearerTokenValidator validator;
    private final DownstreamTokenManager tokenManager;
    private final RestClient http = RestClient.create();

    public SaasProxyController(BearerTokenValidator validator, DownstreamTokenManager tokenManager) {
        this.validator = validator;
        this.tokenManager = tokenManager;
    }

    @GetMapping("/orders/{orderId}")
    public Mono<ResponseEntity<?>> order(@PathVariable String orderId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        // 阻塞链（RestClient + HMAC 计算）挪出 EventLoop——01 篇步骤 4 同一纪律
        return Mono.fromCallable(() -> doProxy(orderId, authorization))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<?> doProxy(String orderId, String authorization) {
        try {
            var agent = validator.validate(authorization, "demo03-gateway", "orders.read");
            String clientToken = tokenManager.clientTokenFor("saas-orders", agent.tenant());
            log.info("[oauth] 代理链：agent={} tenant={} orderId={} → 下游 saas-orders",
                    agent.subject(), agent.tenant(), orderId);
            SaasOrder order = http.get()
                    .uri("http://localhost:8081/demo03/saas/orders/{id}", orderId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + clientToken)
                    .retrieve()
                    .body(SaasOrder.class);
            return ResponseEntity.ok(order);
        } catch (SecurityException e) {
            // 校验异常绝不能漏成 500：授权问题统一 401 + 结构化错误体
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new OAuthErrorResponse(
                    "invalid_token", e.getMessage()));
        } catch (Exception e) {
            // 下游故障不伪装成授权问题：结构化 502，错误体仍是 record 序列化
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(new OAuthErrorResponse(
                    "upstream_error", "下游调用失败：" + e.getMessage()));
        }
    }
}
```

**✅ 立即验证**（重启应用）：

```bash
# ① 替身下游自身受保护：无 token 直接访问 → 401（资源独立，不因同进程而裸奔）
curl -s -w "\nHTTP %{http_code}\n" "http://localhost:8081/demo03/saas/orders/ORD-001"
# 预期输出：
# {"error":"invalid_token","errorDescription":"缺少 Bearer token（Authorization: Bearer <token>）"}
# HTTP 401

# ② 完整代理链：acme 租户（领 token 与调用同一块，15s 内完成）
TOKEN=$(curl -s -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=client_credentials&client_id=cs-acme-client&client_secret=cs-acme-secret' \
  | jq -r .accessToken)
curl -s -H "Authorization: Bearer $TOKEN" "http://localhost:8081/demo03/business/saas/orders/ORD-001"
# 预期输出（servedTenant=acme：租户从 Agent token 经 client token claim 一路到达下游）：
# {"orderId":"ORD-001","amount":420.00,"status":"已发货","servedTenant":"acme"}

# ③ 换 globex 租户 → 同一订单，租户随 token 走、不随参数走
GTOKEN=$(curl -s -X POST "http://localhost:8081/demo03/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d 'grant_type=client_credentials&client_id=cs-globex-client&client_secret=cs-globex-secret' \
  | jq -r .accessToken)
curl -s -H "Authorization: Bearer $GTOKEN" "http://localhost:8081/demo03/business/saas/orders/ORD-001" \
  | grep -o '"servedTenant":"[^"]*"'
# 预期输出："servedTenant":"globex"

grep "saas-stub" /tmp/demo03.log | tail -2
# 预期输出（下游侧按租户归因的日志证明）：
# ... [saas-stub] 收到下游调用：aud=saas-orders tenant=acme orderId=ORD-001
# ... [saas-stub] 收到下游调用：aud=saas-orders tenant=globex orderId=ORD-001
```

失败排查：② 502 upstream_error → 替身端点 401 了（client token 的 aud/scope 不匹配——核对 `issueForDownstream` 的 aud 参数是 `"saas-orders"`）；`servedTenant` 为 null → 下游读的 claim 键名与签发不一致（`tenant`）；② 全程 401 → agent token 过期（15s TTL，重领）。

### 步骤 5：TTL 自动刷新演练与全篇回归

**为什么**：验收目标 5 的量化闭环——"自动刷新不中断"不能靠嘴说，靠**两个可计数出口**：①连续调用全部 200（0 次 401）；②签发日志行次数 ≈ TTL 窗口数（其余调用命中缓存——不过度签发也是验收项，签发是有成本的认证流量）。

**✅ 立即验证**（15s TTL + 5s 余量：每 4s 调一次、共 9 次约 32s，跨 3 个 client token TTL 窗口。**Agent token 每轮重领**——它自身 15s 也会过期；本演练的对象是**网关侧下游 client token** 的预刷新：Agent 每轮都拿新 token，9 次 200 只能由下游 client token 的无感切换保障）：

```bash
for i in $(seq 1 9); do
  TOKEN=$(curl -s -X POST "http://localhost:8081/demo03/oauth/token" \
    -H "Content-Type: application/x-www-form-urlencoded" \
    -d 'grant_type=client_credentials&client_id=cs-acme-client&client_secret=cs-acme-secret' \
    | jq -r .accessToken)
  curl -s -o /dev/null -w "%{http_code} " \
    -H "Authorization: Bearer $TOKEN" \
    "http://localhost:8081/demo03/business/saas/orders/ORD-001"
  sleep 4
done; echo
# 预期输出：9 个 200（0 次 401——网关侧 client token 过期前预刷新，调用方无感）

grep -c "领取新 token" /tmp/demo03.log
# 预期输出：3-5（t≈0/10/20/30s 各一次；若调用恰落在预刷新时点附近可能 ±1，边界抖动正常。
# 只统计"领取新 token"行——每轮重领的 Agent token 走的是"已签发 token"行，不计入。
# 关键断言是两个：远小于 9 = 缓存生效；配合 0 次 401 = 预刷新无感）
```

失败排查：中途出现 401 → 调用间隔落在"刷新点之后、下次签发之前"的空档（本配置刷新点在签发后 10s，4s 间隔必然跨得到；若把间隔调到 >10s，client token 会在被复用前过期）；签发行数 = 9 → 缓存没生效（`clientTokenFor` 的 key 或 `refreshAt` 判断写错）。

**全篇回归断言**（各步骤验证通过后整体重跑）：

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 重启网关，重跑步骤 3 探针 ①③ | 行为不变；重启前领的所有 token 变 401（签名密钥是 SecureRandom 内存态，重启重建）——重新领即恢复 |
| 2 | stdio 与 Streamable HTTP 混布各调一次 | `filesystem.read_file`（stdio）与 `self-loop.queryOrder`（streamable-http 回路）均 success=true，两条传输路径并存无冲突 |
| 3 | 传输配置口径 | `grep -i sse src/main/resources/application-demo03.yaml` 0 命中；`grep -n "streamable-http" src/main/resources/application-demo03.yaml` 命中 connections 键（04 篇 §3.1 自检第 5 条延续） |
| 4 | 链路记账对齐 | 一次代理链调用后：`grep -c "\[oauth\] 代理链"`、`"\[oauth\] 下游.*领取新 token"`（若到期）、`"\[saas-stub]"`、`"\[audit]"` 各归其位，行数与调用语义一致 |

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 新增 `@RestController` 类名均以 `Controller` 结尾；全部端点带 `/demo03` 前缀（`/demo03/oauth`、`/demo03/business/saas`、`/demo03/saas`）
- [ ] 代码中零手写 JSON 字符串（token/错误体/订单全是 record + `tools.jackson` ObjectMapper 序列化）；curl 命令里的字面量不受限
- [ ] 无 spring-security 任何 import（教学替身 + 自研校验承载；真实组件只在 §6 蓝图）；无 JUnit/Mockito/`src/test/`（验证全走接口三出口）
- [ ] 每个代码块前有完整文件路径；4 处整类替换（PoolInitializer / GatewayProperties / AgentAuthenticator / SecureToolGatewayController）均为完整替换
- [ ] 教学替身身份在三处显式标注（TokenIssuer 类注、ProtectedSaasController 类注、§6 表格）
- [ ] 每个新类出现的那一步即被消费（铁律五）：TokenIssuer→步骤 2 端点、BearerTokenValidator→步骤 3 控制器、DownstreamTokenManager→步骤 4 代理

## 5. ADR 演进决策

### ADR 03-15：OAuth 2.1 三重身份——学习态用「教学替身授权服务 + 自研 Bearer 校验」承载，真实组件推迟到生产态

- **决策**：网关承载三重身份——对 Agent 是**资源服务器**（Bearer 校验：签名/过期/aud/scope 四连检，token sub 解析回同一套 AgentIdentity，白名单链路零改动）、对下游是 **OAuth 客户端**（client_credentials + 缓存 + 过期前预刷新）、跨服务做**租户透传**（领下游 token 时把请求验出的租户写进 claim）。学习态全部语义由进程内 `TokenIssuer`（教学替身，HMAC 两段式 token，SecureRandom 密钥）与自研校验器承载；X-API-Key 保留为迁移期兼容双轨
- **备选方案**：A. 学习态直接引 spring-security + 真实授权服务器（重依赖提前；且本机仓库未下载对应模块，写出来违反铁律 0"未实证禁止入文"）；B. 只做资源服务器方向、砍掉客户端方向（三重身份断半边，租户透传无从验证，与 08 篇 ADR 03-15 的登记范围不符）；C. Bearer 直接替换 X-API-Key 不留兼容（03 篇全部验收脚本一夜作废，读者无法对照迁移前后）
- **取舍理由**：claim 结构 / 过期 / audience / scope 纪律与生产形态一一对应，换真实 AS 时只换签发与验签实现（资源服务器与客户端代码零改动）；双轨兼容让"迁移"本身成为可验证的过程。代价：HMAC 替身不是标准 JWT、无吊销与刷新令牌——全部登记为 §7 痛点并在 §6 给出升级蓝图

### 5.1 本节核对（ADR 与代码现状）

- [ ] ADR 03-15 的三重身份分别对应步骤 3（资源服务器）/ 步骤 4（客户端 + 透传），与 [08-ADR架构决策记录](08-ADR架构决策记录.md) 汇总表"ADR 03-15 | 05 | ✅ 采纳"一致
- [ ] "教学替身"三处显式标注存在（步骤 2 TokenIssuer / 步骤 4 ProtectedSaasController / 本 ADR），未冒充真实授权服务器
- [ ] 备选方案 C 的"双轨"在步骤 3 探针 ④ 真实验证过（X-API-Key 仍 200）

## 6. 生产态升级（学习态不执行，先给完整蓝图）

| 能力 | 学习态（本篇） | 生产态升级（均需在 pom.xml 添加依赖后 javap 实证再落地） |
|------|---------------|--------------------------------------------------|
| 授权服务器 | 进程内 `TokenIssuer` 教学替身 | Spring Authorization Server 签发标准 JWT（本机未下载该模块，坐标以其官方文档为准、实证后引入）；client 注册表换数据库 + 密钥管理（KMS），密钥不落码 |
| 资源服务器 | 自研 `BearerTokenValidator` | `spring-boot-security-oauth2-resource-server`（基准 §27 实证模块名）+ `NimbusReactiveJwtDecoder.withIssuerLocation(String)`（**无 `withIssuerUri`**，6.x 记忆写法判错）；安全上下文即 Reactor Context 特例（`ReactiveSecurityContextHolder`），禁 ThreadLocal |
| token 形态 | HMAC 两段式替身 | 标准 JWT（RS256/ES256 非对称签名），含 `exp/nbf/iss/aud/scope` 全套注册声明 |
| 下游 MCP 传输授权 | 授权语义在替身端点层验证，MCP 传输层未注入 | 注入点已实证：`HttpClientStreamableHttpTransport.Builder.httpRequestCustomizer(McpSyncHttpClientRequestCustomizer)`（javap 实证，可按请求注入 `Authorization` 头）；WebFlux 栈另有 `WebClientStreamableHttpTransport`（`mcp-spring-webflux`，jar tf 实证；2.0.0 无自动配置，需手动装配）。对照参考：社区模块 `mcp-security`（`org.springaicommunity`，未随 BOM 发布）的 `mcp-client-security` 提供三种现成授权流（HttpClient 栈即 customizer 形态、WebClient 栈走 ExchangeFilterFunction），见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth §4.2]；限制：仅 SYNC 客户端、不支持 opaque token |
| MCP 规范授权流 | 未做 | RFC 9728 受保护资源元数据、RFC 7591 动态客户端注册、RFC 8693 完整 token 交换——网关作为 MCP 客户端按规范自动发现 AS 并注册。社区模块 `mcp-security` 的 `mcp-authorization-server` 已有 RFC 7591 + RFC 8707 现成实现（可对照自研）；其服务端模块仅支持 WebMVC，本仓 WebFlux 主线仍走自研 WebFilter 路线 |
| mTLS | 未做 | 高敏内部下游走 mTLS 双向证书（机器身份的证书形态），与 OAuth 并用 |
| token 缓存 | 进程内 `ConcurrentHashMap` | 多实例共享（Redis）+ 分布式锁防并发重复签发 |

> 学习态不引入上述任何依赖；升级时逐项替换实现类，HTTP 契约（`/demo03/oauth/token`、`/demo03/tools/call`、`/demo03/business/saas/orders`）与 claim 纪律（sub/tenant/tier/scope/aud/exp）不变。

## 7. 全篇验收与已知痛点

**验收对照**：

| 验收项 | 达标标准 | 本篇步骤 |
|--------|---------|---------|
| 传输现行 | 自环连接入池、self-loop 四工具入册、经单端点回路调用成功；yaml 无 sse 键 | 步骤 1 |
| 资源服务器 | 无凭证/伪造 token 一律 401；有效 Bearer 200；X-API-Key 兼容 200 | 步骤 3 |
| OAuth 客户端 | 代理链下游 100% 带 Bearer（401 直接打下游可证）；0 次匿名放行 | 步骤 4 |
| 身份透传 | servedTenant 随租户 token 变化（acme/globex），下游日志按租户归因 | 步骤 4 |
| 自动刷新 | 15s TTL 连续 32s+ 调用 0 次 401；签发行 3-5 次（缓存生效） | 步骤 5 |

**已知痛点（供 06/07 篇决策）**：

1. **教学替身无吊销、无刷新令牌**——token 泄露只能等过期（≤15s）；生产换真实 AS 后补 revoke + refresh_token
2. **X-API-Key 与 Bearer 双轨并存是迁移期形态**——收敛后应下线 API Key 路径并轮换旧密钥（03 篇 §6 的库表化是前置）
3. **token 缓存单实例**——网关多实例部署时各自签发、认证流量翻倍；生产换 Redis 共享 + 分布式锁（§6）
4. **租户透传止步于替身端点回显**——真实下游（MCP Server）的授权头注入要走传输层 customizer（§6 `httpRequestCustomizer`），07 篇联邦 token 纪律（ADR 03-19）会再收口一次
5. **密钥内存态**——重启全量失效对学习态是特性（零配置），对生产是事故；KMS 托管是升级项

> **定位回顾**：本篇把网关推到"协议现行 + 授权完整"：client 面接通 Streamable HTTP（自环即可验证现行协议全部语义），OAuth 2.1 三重身份以教学替身完整承载并可量化验收。下一站 [06-工具市场与计费](06-工具市场与计费.md)——在可信的工具入口之上叠商业层。


## 8. 总结

本篇以 5 个步骤完成传输升级与授权体系：

1. **传输升级**（步骤 1）：`spring.ai.mcp.client.streamable-http.connections.<name>.{url, endpoint}` 键结构接通自环连接（自身 Server 面就是真实 Streamable HTTP Server，零新依赖）；源码实证 `McpClientAutoConfiguration` 在 Bean 创建期握手 → `initialized: false` + `PoolInitializer` 把握手挪到应用就绪后（坏 Server 跳过注册不拖垮启动）；业务工具以 `self-loop.*` 远程身份与 `enterprise-business-tools.*` 本地身份并存，命名空间隔离（ADR 03-02）再次兑现。

2. **教学替身授权服务**（步骤 2）：`TokenIssuer` 承载 client_credentials / claims / 过期 / audience 语义，HMAC 两段式 token 显式标注"非标准 JWT"；`/demo03/oauth/token` 端点校验 grant_type；SecureRandom 密钥代码零硬编码（重启失效是特性）。

3. **资源服务器**（步骤 3）：`BearerTokenValidator` 四连检（签名/过期/aud/scope）；`SecureToolGatewayController` Bearer 优先 + X-API-Key 双轨兼容，token sub 经 `resolveByAgentId` 解析回 03 篇同一套 AgentIdentity——白名单/注入检测/阈值/审计/容错链路零改动复用。

4. **OAuth 客户端 + 租户透传**（步骤 4）：`DownstreamTokenManager` 缓存 + 过期前预刷新 + 租户进 claim（RFC 8693 学习态简化）；`ProtectedSaasController` 替身下游独立校验 `aud=saas-orders` 并回显 `servedTenant`；阻塞链 boundedElastic 挪出 EventLoop。

5. **API 真实性**：键结构、握手时点、`initialize()` 签名、传输类存在性、`withIssuerLocation` 全部按本地 2.0.0 jar / sources jar 实证（铁律 0 注记 ①-⑤），未实证组件一律只出现在 §6 蓝图并标注"需引入依赖后实证"。

**一句话核对**：总结五点分别对应步骤 1/2/3/4 与铁律 0 注记，ADR 03-15 与 08 篇登记一致，无新增结论。
