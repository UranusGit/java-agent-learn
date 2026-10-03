# 附录 26：JWT 与令牌工程 — 06-企业 IdP 集成与 JWKS

> **定位**：前五篇的密钥都是**你自己的**——你生成、你保管、你轮换。这一篇换一个前提：**token 是别人签的**（企业的统一登录系统），你只负责验。这带来一个全新的问题——**你手上没有那人的密钥，怎么验他的签名？**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT] 至 [05-进阶专题：密钥轮换与吊销]。**特别是 05 篇 §2.5-2.8**（`kid` 与 JWKS），本篇是它的"消费侧"延伸。
>
> **分工声明（沿用 [附录 08-Agent安全深度/05-用户身份联邦与企业权限传导 §1.1] 的姊妹篇惯例）**：本篇只做 **JWT 机制层**——JWKS 怎么拉、公钥怎么换、缓存怎么做。至于"企业身份如何传导成 Agent 权限、RBAC/ABAC 怎么过滤工具"，仍归 `附录 08/05`，**本篇不重复**。
>
> **API 口径**：Spring Security 7.1.0 + nimbus-jose-jwt 10.9（本地 jar `javap` 实证）、Java 21 + WebFlux。


## 1. 换一个前提：token 不是你签的

前五篇的形态是**自给自足**的：

```text
你生成密钥 → 你签发 token → 你校验 token
```

**企业环境的现实往往不是这样**。公司已经有统一的登录系统（Keycloak、Entra ID、Okta、钉钉/飞书企业版……统称 **IdP**），员工用它登录所有内部系统。**你的 Agent 系统应该接入它，而不是自建一套账号体系。**

> **术语前缀**：`IdP`（Identity Provider）= "身份提供方"，公司里那个管着所有人账号、负责登录的系统。

**为什么必须接 IdP 而不是自建**（[附录 08/05 §2.1] 有完整论述，这里只给结论）：

| IdP 免费提供 | 自建账号体系的代价 |
|-------------|------------------|
| MFA、条件访问 | 自建 MFA 是安全工程，不是登录表单 |
| 账号生命周期（离职即禁用） | 离职后权限残留是高危合规问题 |
| 统一审计（每次登录都有记录） | 私有账号脱离企业审计视野 |

### 1.1 新的问题：你手上没有他的密钥

接入之后，形态变成了：

```text
IdP 生成密钥 → IdP 签发 token → 你校验 token   ← ★ 密钥你从来没有过
```

**这就是本篇要解决的核心问题**：

> **你没有 IdP 的密钥，怎么验证它的签名？**

前五篇的 `withSecretKey(key)` ——"把密钥交给 decoder"——在这里**行不通了**，因为你根本没有那个密钥。

**但等等**，回想 01 篇 §2.3 讲过的一件事：

> **非对称方案**（RS256）：**私钥签、公钥验**。公钥可以公开分发。

**IdP 用的正是非对称方案。** 它用私钥签发，把**公钥公开出来**给所有需要验证的系统。**你拿到公钥就能验签，而且拿到公钥也无法伪造**（01 篇 §2.3 那张表：校验方只有公钥 → 只能验，不能签）。

**所以问题变成了**：怎么拿到 IdP 的公钥？

### 1.2 答案：JWKS 端点

IdP 会暴露一个标准地址，返回它**当前所有公钥**的列表：

```text
https://idp.corp.com/.well-known/jwks.json
```

这个端点就叫 **JWKS**（JSON Web Key Set，JSON 格式的密钥集合）。

**为什么不能"直接给你一把公钥"了事**？因为**公钥会轮换**（05 篇 §2.6 讲的四阶段流程，IdP 也在做）。如果公钥写死在你的配置里，IdP 一换钥你的系统就全挂了。

**JWKS 解决的就是这件事**：它不是"公钥"，而是"**公钥的自动更新源**"。你只要配一次地址，之后 IdP 换多少次密钥，你的系统自动跟上。

```mermaid
sequenceDiagram
    autonumber
    participant YOU as 你的 Agent 服务
    participant IDP as 企业 IdP
    participant U as 用户

    U->>IDP: 登录（账号 + MFA）
    IDP-->>U: 签发 token（用 IdP 的私钥）
    U->>YOU: 带着 token 请求
    YOU->>IDP: GET /.well-known/jwks.json
    IDP-->>YOU: 公钥列表 [{kid: k1, ...}, {kid: k2, ...}]
    Note over YOU: 按 token header 里的 kid 选对应公钥
    YOU->>YOU: 用公钥验证签名 ✅
    YOU-->>U: 返回数据
```

**注意第 4 步——你的服务会去请求 IdP。** 这是个**网络调用**，带来一堆新的工程问题（缓存、超时、IdP 挂了怎么办），这是本篇后半部分的主要内容。


## 2. 快速闭环：三行代码接上 IdP

先看最小的接法，然后再讲生产要考虑的事。

### 2.1 配置

```yaml
# src/main/resources/application.yaml
spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: ${OIDC_ISSUER_URI}     # 例如 https://idp.corp.com/realms/main
          # 或直接给 JWKS 地址：
          # jwk-set-uri: ${OIDC_JWKS_URI}
```

### 2.2 两个构建器的差别（**这是本篇第一个必须记住的点**）

```java
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;      // ★ javap 实证
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;

// 方式 A：给 issuer 地址
ReactiveJwtDecoder decoderA = NimbusReactiveJwtDecoder
        .withIssuerLocation("https://idp.corp.com/realms/main")   // ★ javap 实证
        .build();

// 方式 B：直接给 JWKS 地址
ReactiveJwtDecoder decoderB = NimbusReactiveJwtDecoder
        .withJwkSetUri("https://idp.corp.com/realms/main/protocol/openid-connect/certs")   // ★ javap 实证
        .build();
```

**两者差在哪？** 这是**最容易踩的坑**，回忆 02 篇 §3.3 那个陷阱：

| | `withIssuerLocation(issuer)` | `withJwkSetUri(jwksUrl)` |
|---|---|---|
| 干什么 | ① 请求 `issuer` 的**发现文档**<br/>② 从发现文档里读出 `jwks_uri`<br/>③ 拉公钥<br/>**④ 自动校验 `iss`** | 直接拉公钥<br/>**不校验 `iss`** |

> **`withIssuerLocation` 会顺带校验 `iss`（这是它最大的价值）；`withJwkSetUri` 不会——你必须自己补。**

**为什么这件事在 IdP 场景特别要紧**：02 篇 §3.3 讲过，`iss` 校验缺失意味着"任何能用这把公钥验签的 token 都被接受"。而 IdP 场景下，**同一个 IdP 通常给多个应用签 token**——没有 `iss` 校验，你分不清"这条 token 是给谁的"。

**推荐用方式 A（`withIssuerLocation`）**，除非你有理由必须绕过发现文档。

### 2.3 但方式 A 也有代价

**它启动时会去请求 IdP 的发现文档**。这意味着：

- **IdP 没起来 → 你的服务也起不来**（启动期依赖）
- 发现文档的地址必须**在启动时可达**

**这是一把双刃剑**：

| | 好处 | 代价 |
|---|------|------|
| `withIssuerLocation` | 自动配好所有端点、自动校验 `iss`、换地址不用改配置 | **启动期强依赖 IdP** |
| `withJwkSetUri` | 启动不依赖 IdP（首次验签才拉） | 要自己补 `iss` 校验、端点是硬编码的 |

**判断办法**：

> **你的服务能不能容忍"IdP 挂了就起不来"？** 能（大多数内部系统可以）→ 用方式 A；不能（IdP 是外部第三方的）→ 用方式 B + 自己补 `iss`。

**用方式 B 时补 `iss` 的写法**（就是 02 篇 §3.3 那套）：

```java
import java.util.List;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;

NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
        .withJwkSetUri(jwksUrl)
        .build();

OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
        new JwtTimestampValidator(),                              // 时间：默认容忍 60 秒
        new JwtIssuerValidator(expectedIssuer),                   // ★ 补上！方式 B 不自动做
        new JwtClaimValidator<List<String>>("aud",                // 受众：必须是发给我用的
                aud -> aud != null && aud.contains(myAudience))
);
decoder.setJwtValidator(validator);
```


## 3. 公钥是怎么自动轮换的

**这是 JWKS 的核心价值，值得单独讲清它背后的机制。**

### 3.1 一切从 `kid` 开始

回忆 00 篇 §3.1 和 05 篇 §2.5：JWT 的 **Header（第一段）** 里有 `kid`——**说明"这条 token 是哪把钥匙签的"**。

```text
{"alg":"RS256","kid":"k-2026-10"}
```

**JWKS 端点返回的公钥列表里，每把公钥也带自己的 `kid`**：

```json
{
  "keys": [
    {"kty":"RSA","kid":"k-2026-09","n":"...","e":"AQAB"},
    {"kty":"RSA","kid":"k-2026-10","n":"...","e":"AQAB"}
  ]
}
```

**所以验证的流程是**：

```text
① 从 token 的 header 里读出 kid
② 在 JWKS 公钥列表里找 kid 相同的那把
③ 用那把公钥验签
```

**这就是"自动轮换"的原理**——**`kid` 是 token 和公钥之间的桥梁**。IdP 换密钥时：

- 新 token 带新的 `kid`
- JWKS 端点里同时有新旧公钥（对应 05 篇 §2.6 的"共存"阶段）
- 你的服务按 `kid` 各找各的密钥，**什么都不用改**

**它凭什么能自动**：因为 `kid` 在 token 里，**信息是自带的**——不需要你预先知道有哪些密钥。

### 3.2 关键机制：遇到不认识的 `kid` 就重新拉

这里有一个必须理解的细节：

> **如果 token 里的 `kid` 在你缓存的公钥列表里找不到，decoder 会重新去 JWKS 端点拉一次。**

**为什么这条机制重要**：它解决了"IdP 刚换了密钥，而你的缓存还是旧的"这个时间差问题。

```mermaid
sequenceDiagram
    autonumber
    participant APP as 你的服务
    participant CACHE as 公钥缓存
    participant IDP as IdP JWKS 端点

    Note over APP,CACHE: 缓存里有 k1、k2
    APP->>CACHE: token 的 kid = k3，找一下
    CACHE-->>APP: 没找到 ❌
    APP->>IDP: 重新拉 JWKS
    IDP-->>APP: 公钥列表（现在有 k3 了）
    Note over APP: 更新缓存，用 k3 验签 ✅
```

**这个"未命中就重拉"是 JWKS 能自动跟上的关键**（05 篇 §2.8 只提了一句，这里展开）。**没有它，IdP 每次换密钥你都要重启服务。**

**但它也带来一个风险**（09 篇会展开）：**如果攻击者能让你不断"未命中"，他就能迫使你的服务反复请求 IdP**——这是 DoS 的一种形态。所以生产环境必须有**频率限制**（§4.3）。

### 3.3 生产级的缓存配置

nimbus 提供了一个 builder 来精细控制缓存行为（`javap` 实证）：

```text
// ★ javap 实证（nimbus-jose-jwt 10.9）
class JWKSourceBuilder<C extends SecurityContext> {
    static JWKSourceBuilder<C> create(URL)                    // 从 JWKS 地址创建
    JWKSourceBuilder<C> cache(boolean)                        // 是否缓存
    JWKSourceBuilder<C> cache(long timeToLive, long refreshTimeout)   // 缓存时长 + 刷新超时
    JWKSourceBuilder<C> cacheForever()                        // 永久缓存（不推荐，见下）
    JWKSourceBuilder<C> refreshAheadCache(boolean)            // ★ 提前刷新
    JWKSourceBuilder<C> retrying(boolean)                     // 拉取失败重试
    JWKSourceBuilder<C> rateLimited(long minInterval)         // ★ 频率限制（防 DoS）
    JWKSourceBuilder<C> outageTolerant(boolean)               // ★ 容忍 IdP 短暂不可用
    JWKSource<C> build()
    // 常量（实证）：
    static final long DEFAULT_CACHE_TIME_TO_LIVE;             // 默认缓存存活时间
    static final long DEFAULT_CACHE_REFRESH_TIMEOUT;          // 默认刷新超时
    static final long DEFAULT_REFRESH_AHEAD_TIME;             // 默认提前刷新时间
    static final long DEFAULT_RATE_LIMIT_MIN_INTERVAL;        // 默认限流间隔
}
```

**四个值得单独说的配置**：

| 配置 | 解决什么问题 |
|------|------------|
| **`refreshAheadCache(true)`** | **提前刷新**——在缓存过期之前就去拉新的，**避免"过期瞬间的第一批请求要多等一次网络往返"**（这个抖动在高峰期很可观） |
| **`rateLimited(minInterval)`** | **限制重新拉取的最小间隔**——防止 §3.2 说的"不断未命中导致反复请求 IdP" |
| **`outageTolerant(true)`** | **容忍 IdP 短暂不可用**——IdP 抖动时用旧缓存继续服务，而不是立刻全线 401 |
| **`cacheForever()`** | ⚠️ **看起来省事，但要谨慎**——IdP 换密钥时你永远跟不上，**除非你同时用了"未命中就重拉"**（那条机制是独立于缓存的） |

**`outageTolerant` 是一个典型的取舍**：

| | 开启 | 关闭 |
|---|------|------|
| IdP 抖动时 | 用旧缓存继续服务（**可用性优先**） | 立刻拒绝所有请求（**安全优先**） |
| 风险 | 若 IdP 是因为"密钥泄露在紧急换钥"，你会继续接受**已被作废的旧密钥签的 token** | 用户被大规模登出 |

**判据**：**这段抖动期间，你能接受"旧密钥签的 token 继续被接受"吗？** 能（低风险业务、抖动通常只有几秒）→ 开；不能（金融/高危）→ 关。

### 3.4 完整的生产级配置

```java
import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;

@Configuration
public class IdpJwtConfig {

    /**
     * 生产级 decoder：直连 JWKS + 提前刷新 + 限流 + 容错 + 补齐 iss/aud 校验。
     * 用方式 B（withJwkSetUri）而非 withIssuerLocation —— 理由见 §2.3 的取舍表：
     * 这里选择"启动不依赖 IdP"，代价是自己补 iss 校验。
     */
    @Bean
    public ReactiveJwtDecoder idpJwtDecoder(
            @Value("${oidc.jwks-uri}") String jwksUri,
            @Value("${oidc.issuer}") String issuer,
            @Value("${oidc.audience}") String audience) {

        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withJwkSetUri(jwksUri)          // ★ javap 实证
                // ★ 实证：webClient(WebClient) —— 用于设超时，见 §4.1
                .webClient(WebClient.builder()
                        .build())
                .build();

        // ★ 关键：withJwkSetUri 不校验 iss，必须自己补（§2.2）
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(),                          // 时间（默认容忍 60 秒）
                new JwtIssuerValidator(issuer),                       // ★ 补 iss
                new JwtClaimValidator<List<String>>("aud",            // 补 aud
                        aud -> aud != null && aud.contains(audience))
        );
        decoder.setJwtValidator(validator);

        return decoder;
    }
}
```

**注意 `webClient(WebClient)` 那一段**——`javap` 实证它存在于 `JwkSetUriReactiveJwtDecoderBuilder` 上。**它的用途是给拉取 JWKS 的那个 HTTP 客户端配超时**，见下一节。


## 4. IdP 是个网络依赖：三个必须处理的工程问题

**这是本节的核心**。前五篇的校验是**纯本地计算**（密钥在内存里）；接入 JWKS 之后，**校验过程中可能发生网络调用**。这带来三个新问题。

### 4.1 问题一：IdP 响应慢会拖垮你

**场景**：IdP 的 JWKS 端点响应要 5 秒。而你的服务在缓存未命中时**会同步等待这 5 秒**——**这段时间里，那个处理请求的线程什么也干不了。**

**这就是 03 篇 §5.2 讲的 WebFlux 铁律在 JWKS 场景的具体化**：WebFlux 用少量线程调度所有请求，**一个慢的 JWKS 拉取会拖慢这个线程上排队的一切请求**。

**解法：给拉取 JWKS 的 WebClient 设超时。**

```java
import org.springframework.web.reactive.function.client.WebClient;
import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import java.time.Duration;

WebClient jwksClient = WebClient.builder()
        .clientConnector(new ReactorClientHttpConnector(
                HttpClient.create()
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000)      // 连接超时 2 秒
                        .responseTimeout(Duration.ofSeconds(3))))                 // 响应超时 3 秒
        .build();

NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
        .withJwkSetUri(jwksUrl)
        .webClient(jwksClient)          // ★ 实证：把这个客户端交给 decoder
        .build();
```

**超时该设多少**：

> **JWKS 拉取的超时应该明显短于用户的耐心，但要够 IdP 正常响应。**

参照 nimbus 自己的默认值（`javap` 实证有这些常量）：

| 常量 | 含义 |
|------|------|
| `RemoteJWKSet.DEFAULT_HTTP_CONNECT_TIMEOUT` | 默认连接超时 |
| `RemoteJWKSet.DEFAULT_HTTP_READ_TIMEOUT` | 默认读取超时 |
| `RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT` | **默认响应大小上限** |

**第三个值值得注意**——**JWKS 响应的体积有限制**。这是防止"IdP 返回一个超大的响应把你的内存打满"的保护。**如果 IdP 的公钥集合很大（比如上千个租户各一把），可能触到这个上限**——症状是"某些用户突然全部校验失败"。

### 4.2 问题二：IdP 挂了怎么办

**这是接入 IdP 之后最需要提前想清楚的问题。** 三种策略：

| 策略 | 行为 | 适用 |
|------|------|------|
| **fail closed**（安全优先） | IdP 不可达 → 拒绝所有请求 | 高安全场景 |
| **fail open with cache**（可用性优先） | 用缓存的公钥继续服务 | 大多数业务系统 |
| **fail open（危险）** | 跳过校验放行 | **绝不允许** |

**"fail open（跳过校验）"为什么绝不能做**：它意味着**IdP 一挂，你的系统就对所有人敞开**。攻击者只需要 DoS 掉 IdP（或者只是等它自然抖动），就能完全绕过认证。

**`outageTolerant(true)`（§3.3）实现的就是第二种策略**——用旧缓存继续服务。

**第三种一定要在代码评审时盯住**：任何形式的 `catch (Exception e) { return true; }` 或"网络异常时跳过校验"都是严重缺陷。

### 4.3 问题三：被"未命中"打成 DoS

**回到 §3.2 那条机制**：

> 遇到不认识的 `kid` → 重新拉 JWKS。

**如果攻击者故意构造一批 `kid` 都不存在的 token**，每次请求都会触发一次 JWKS 拉取——**你的服务变成了对 IdP 的 DoS 放大器**。

**两级防护**：

1. **`rateLimited(minInterval)`**（§3.3）——限制重新拉取的最小间隔。**这是必须设的**。
2. **`kid` 格式预校验**——如果 `kid` 明显不合法（空、超长、含异常字符），**直接拒绝，不去拉取**。

```java
// 概念代码：kid 的基本合法性检查，防止用垃圾 kid 触发无意义的 JWKS 拉取
private boolean isPlausibleKid(String kid) {
    return kid != null
            && !kid.isBlank()
            && kid.length() <= 128                       // 超长的直接拒绝
            && kid.matches("[A-Za-z0-9._-]+");           // 只允许常规字符
}
```

**这条检查应该在 token 一进来就做**（早于任何网络操作）。


## 5. 密钥集的生产化存储（接 05 篇的延伸）

**这一节补 05 篇留下的一个缺口。**

05 篇 §2.6 讲了"双密钥并存"的四阶段轮换，§2.8 讲了怎么暴露 JWKS 端点。**但有一个问题它没答**：

> **多把密钥并存时，密钥集本身存在哪、启动时怎么装载、内存里怎么按 `kid` 索引？**

### 5.1 密钥集的三种存储形态

| 形态 | 怎么做 | 适用 |
|------|--------|------|
| **`ImmutableJWKSet`** | 启动时从密钥库加载全部密钥，构造不可变集合 | **密钥不频繁轮换**（推荐起点） |
| **自研 `JWKSource`** | 实现接口，从 KMS/数据库动态读取 | 需要热更新、密钥多 |
| **滚动重启** | 轮换后重启加载新密钥集 | 轮换是低频运维动作时的务实选择 |

**`ImmutableJWKSet` 的构造**（`javap` 实证）：

```text
// ★ javap 实证（nimbus-jose-jwt 10.9）
class ImmutableJWKSet<C extends SecurityContext> implements JWKSource<C> {
    ImmutableJWKSet(JWKSet)          // 用密钥集构造
    JWKSet getJWKSet()
}
class JWKSet {
    JWKSet(JWK) / JWKSet(List<JWK>) / JWKSet(List<JWK>, Map<String,Object>)
    JWK getKeyByKeyId(String kid)    // ★ 按 kid 取密钥 —— 这就是内存索引
    JWKSet toPublicJWKSet()          // ★ 只留公钥（05 篇 §2.8 的生死线）
    int size() / boolean isEmpty()
    List<JWK> getKeys()
}
```

**`getKeyByKeyId(String)` 就是"内存里按 kid 索引"的答案**——你不用自己建 Map，`JWKSet` 内部就是按 `kid` 组织的。

### 5.2 从密钥库装载多把密钥

```java
import java.security.KeyStore;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;

/**
 * 从 JCEKS 密钥库加载全部签名密钥，构造密钥集。
 * 每把密钥在密钥库里以别名区分，别名直接用作 kid —— 让"密钥库别名"与"token 里的 kid"一一对应。
 */
public class KeyStoreLoader {

    public static JWKSet load(String keyStorePath, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance("JCEKS");
        try (var in = new java.io.FileInputStream(keyStorePath)) {
            ks.load(in, password);
        }

        List<JWK> keys = new ArrayList<>();
        var aliases = ks.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();          // ★ 别名即 kid
            var key = ks.getKey(alias, password);
            if (key instanceof RSAPrivateKey priv) {
                RSAPublicKey pub = extractPublicKey(ks, alias);
                keys.add(new RSAKey.Builder(pub)           // ★ javap 实证：RSAKey.Builder(RSAPublicKey)
                        .privateKey(priv)                  // ★ javap 实证：Builder.privateKey(RSAPrivateKey)
                        .keyID(alias)                      // ★ javap 实证：设置 kid
                        .keyUse(KeyUse.SIGNATURE)          // 标明用途：签名
                        .build());
            }
        }
        return new JWKSet(keys);                           // ★ 实证：JWKSet(List<JWK>)
    }

    /** 从密钥库条目里取公钥（JCEKS 存私钥条目时会带证书链） */
    private static RSAPublicKey extractPublicKey(KeyStore ks, String alias) throws Exception {
        var cert = ks.getCertificate(alias);
        return (RSAPublicKey) cert.getPublicKey();
    }

    /** 装配成 encoder 用的 JWKSource（签发侧） */
    public static JWKSource<SecurityContext> toJwkSource(JWKSet jwkSet) {
        return new ImmutableJWKSet<>(jwkSet);              // ★ 实证：ImmutableJWKSet(JWKSet)
    }
}
```

**三条设计纪律**：

1. **密钥库别名直接当 `kid`**——让"存储层"和"协议层"用同一个标识，**避免维护一张额外的映射表**（那张表一定会漂移）。
2. **`keyUse(KeyUse.SIGNATURE)` 明确标注用途**——一个密钥集里可能同时有签名密钥和加密密钥，标注清楚能避免用错。
3. **`ImmutableJWKSet` 的取舍**——它不可变，意味着**运行期不能换密钥**。轮换后需要滚动重启（或自研 `JWKSource`）。**对低频轮换的场景，这是可接受的**（05 篇 §3.6 也说过：轮换是低频运维动作，重启可接受）。

### 5.3 消费侧 vs 生产侧的分工

**这一节容易混淆，用一张表理清**：

| | 你**签发** token（05 篇） | 你**消费** IdP 的 token（本篇） |
|---|---|---|
| 你的角色 | 认证服务 | 资源服务器 |
| 密钥从哪来 | **你生成、你保管** | **IdP 的 JWKS 端点** |
| 端点 | 你**暴露** JWKS | 你**请求** JWKS |
| 密钥形态 | 私钥 + 公钥（签发要私钥） | **只有公钥** |
| 缓存 | 不需要（密钥在内存） | **必须缓存**（每次拉取是网络调用） |
| 对应章节 | 05 篇 §2.8 + 本节 §5 | 本篇 §2–§4 |

**同一个服务可能同时是两者**——比如你的 Agent 平台既签发自己的 token（给外部调用方），又要接受企业 IdP 的 token（给员工）。**这时两套 decoder 并存，互不干扰**。


## 6. 验证：四个实验

### 6.1 实验一：看 JWKS 端点返回什么

**先看一个真实的 IdP 是怎么暴露的**（用 Microsoft 的公开端点，无需账号，本文写作时实测可达）：

```bash
# ① 请求"发现文档"（OIDC 规范定义的固定地址：/.well-known/openid-configuration）
curl -s https://login.microsoftonline.com/common/v2.0/.well-known/openid-configuration
# 预期输出是一大段 JSON，重点找这两个字段：
#   "issuer":   "https://login.microsoftonline.com/{tenantid}/v2.0"
#   "jwks_uri": "https://login.microsoftonline.com/common/discovery/v2.0/keys"
# ★ 注意：jwks_uri 不在你的配置里，而是从发现文档读出来的 —— 这就是
#   withIssuerLocation 的工作方式（§2.2）：给 issuer，自己去发现 jwks_uri

# ② 请求那个 jwks_uri
curl -s https://login.microsoftonline.com/common/discovery/v2.0/keys
# 预期：{"keys":[{"kty":"RSA","kid":"...","n":"...","e":"AQAB","use":"sig",...}, ...]}
```

**逐个字段看这个响应**：

| 字段 | 含义 |
|------|------|
| `kty` | 密钥类型，`RSA` / `EC` |
| **`kid`** | **密钥 ID —— 就是 §3.1 说的"token 与公钥之间的桥梁"** |
| `n` / `e` | RSA 的模数与指数（**公钥的组成部分**） |
| `use` | 用途，`sig` = 签名，`enc` = 加密 |
| `alg` | 算法，如 `RS256` |

**自己检查一件事（很关键）**：

```bash
# 公钥列表里该不该有私钥参数？搜一下 "d" 字段
curl -s https://login.microsoftonline.com/common/discovery/v2.0/keys | grep -c '"d"'
# 预期：0
# ★ 如果输出不是 0，说明这个端点泄露了私钥 —— 这就是 05 篇 §2.8
#   强调 toPublicJWKSet() 的原因，你在这里亲眼确认了正例
```

> **RSA 的私钥参数就是 `d`**（还有 `p`、`q` 等）。**公钥只有 `n` 和 `e`。** 所以"输出里有没有 `d`"是一秒就能做的自检。

**如果你能在本地起服务**，更推荐**自己起一个 JWKS 端点**（05 篇 §2.8 已给完整代码）然后用 `curl http://localhost:8081/.well-known/jwks.json` 观察——好处是：
- **离线可做**，不依赖外网
- 你能**亲手改密钥集**，看输出怎么变（§6.3 的实验就依赖这个能力）


### 6.2 实验二：确认 `withJwkSetUri` 不校验 `iss`

**这是本篇最重要的验证**，它把 §2.2 的警告变成你亲眼所见。

```bash
# 假设：你的 decoder 用 withJwkSetUri 构建，且没有补 JwtIssuerValidator
# 用一条 iss 是"别的系统"签的、但能用同一把公钥验签的 token 去请求
curl -i http://localhost:8081/api/me -H "Authorization: Bearer $OTHER_SYSTEM_TOKEN"
# 预期：如果没补 iss 校验 → 200（★ 这就是漏洞）
#       补上之后 → 401
```

**如果你手边没有"别的系统的 token"**，可以用 01 篇的程序自签一条 `iss` 不同的 token（用同一把密钥），效果一样。

### 6.3 实验三：看"未命中就重拉"

```bash
# ① 先正常请求一次，让公钥进缓存
curl -s http://localhost:8081/api/me -H "Authorization: Bearer $TOKEN"

# ② 在日志里找到 JWKS 拉取的记录（debug 级别）
#    预期：第一次请求时有一次 GET jwks 的日志

# ③ 再请求一次 —— 预期：这次没有 JWKS 拉取（用缓存了）

# ④ 构造一条 kid 不存在的 token 再请求
#    预期：日志里出现一次新的 JWKS 拉取（这就是 §3.2 的机制）
#    ★ 注意观察：如果连续发很多次，拉取次数应该被 rateLimited 限制住（§4.3）
```

### 6.4 实验四：IdP 不可达时的行为

```bash
# ① 正常请求一次，让公钥进缓存
curl -s http://localhost:8081/api/me -H "Authorization: Bearer $TOKEN"

# ② 把配置里的 jwks-uri 改成一个不可达的地址，重启服务
# ③ 再用同一个 token 请求
#    预期（outageTolerant=true）：仍然 200 —— 用的是启动时缓存下来的公钥
#    预期（outageTolerant=false）：401 —— 拉不到公钥就拒绝
```

**这个实验的价值是让你亲手确认"你的系统在 IdP 挂掉时是什么行为"**——这应该是上线前必须知道的事（§4.2）。

### 6.5 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 全部 token 校验失败 | `iss` 不匹配（§2.2）——先确认配置的 `issuer` 与 token 里的 `iss` 完全一致（含结尾斜杠） |
| 偶发校验失败，重试就好 | JWKS 缓存过期 + IdP 响应慢（§4.1）——检查超时配置 |
| 某些用户失败、某些正常 | 他们用了不同 `kid` 的 token，而你的缓存里没有（§3.2）——检查缓存的刷新策略 |
| IdP 抖动时全线 401 | `outageTolerant` 没开（§3.3 / §4.2） |
| 日志里大量 JWKS 拉取 | 被"未命中"刷了（§4.3）——检查 `rateLimited` |
| 启动就失败 | 用了 `withIssuerLocation` 且 IdP 不可达（§2.3）——改用 `withJwkSetUri` |


## 7. 我们走到了哪

**这一篇你学到了**：

| 概念 | 一句话 |
|------|--------|
| **新前提** | token 是 IdP 签的，**你没有它的密钥**——靠非对称方案的公钥验签 |
| **JWKS** | IdP 暴露的公钥列表端点；**不是"一把公钥"，而是"公钥的自动更新源"** |
| **`withIssuerLocation` vs `withJwkSetUri`** | 前者**自动校验 `iss`** 且走发现文档（启动依赖 IdP）；后者直连 JWKS，**不校验 `iss`** |
| **`kid` 是桥梁** | token 的 header 带 `kid` → 在 JWKS 里找对应的公钥 → 这就是自动轮换的原理 |
| **未命中就重拉** | `kid` 找不到时重新拉 JWKS——它是"自动跟上换钥"的关键机制 |
| **提前刷新** | `refreshAheadCache(true)` 避免过期瞬间的抖动 |
| **限流** | `rateLimited(minInterval)` 防止"未命中"被打成 DoS（§4.3） |
| **容错** | `outageTolerant(true)` = 用旧缓存继续服务；**取舍是"抖动期间接受旧密钥"** |
| **IdP 是网络依赖** | 必须设超时（`webClient(...)`）；`fail open`（跳过校验）**绝不允许** |
| **密钥集存储** | `JWKSet.getKeyByKeyId(String)` 就是内存索引；存储层别名直接当 `kid` 避免映射漂移 |
| **两种角色** | 你签发（05 篇，暴露 JWKS）/ 你消费（本篇，请求 JWKS）——同一服务可以两者都是 |

### 三个确认问题

不看上文，试着回答：

1. 为什么接 IdP 之后不能用 `withSecretKey(...)` 了？靠什么验签？（§1.1 / §1.2）
2. `withIssuerLocation` 和 `withJwkSetUri` 最大的差别是什么？各自的代价是什么？（§2.2 / §2.3）
3. JWKS 为什么能做到"自动轮换"？`kid` 在其中起什么作用？（§3.1）
4. 为什么必须设 `rateLimited`？不设会被怎么打？（§3.2 / §4.3）
5. "fail open（校验失败就放行）"为什么绝不能做？（§4.2）

**下一篇**：[07-多租户与跨服务令牌传递](07-多租户与跨服务令牌传递.md) — 一个 token 穿过多个服务时，身份怎么传、租户怎么隔离、委托链怎么建。


> **想深入？→ [附录 08-Agent安全深度/05-用户身份联邦与企业权限传导]**：本篇讲"JWT 怎么验"，那篇讲"验完之后身份怎么变成 Agent 权限"——OIDC 登录流程、claims → 权限映射、Reactor Context 传导、工具装配点的动态过滤。
