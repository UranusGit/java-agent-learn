# 附录 26：JWT 与令牌工程 — 01-签发端实现与 Claims 设计

> **定位**：把"签一条 JWT"从概念落到代码——`JwtEncoder` 的完整装配（对称与非对称兩条路）、claims 该怎么设计、时效策略怎么定、哪些字段必须自己补上。**本篇完全自洽**。前置：[附录 26/00-总览与JWT结构]（三段结构、七个注册声明、算法选型）。
>
> **API 口径**：Spring Security **7.1.0**（Spring Boot 4.1.0 管理；本地仓库 jar `javap` 实证，逐条标注）；底层 nimbus-jose-jwt **10.9**；Java 21。


## 1. 签发端在整体里的位置

签发端只做一件事：**把"这个人是谁、能干什么、这条凭证什么时候失效"打包成一个字符串，并用密钥盖章。**

```mermaid
flowchart LR
    subgraph ISSUE["签发端（本篇）"]
        L["登录校验<br/>（账号密码/短信/SSO）"] --> B["组装 JwtClaimsSet<br/>sub / iss / aud / exp / jti"]
        B --> E["JwtEncoder.encode(...)<br/>用私钥或共享密钥签名"]
    end
    E --> T["token 字符串"]
    T --> C["返回给客户端"]
    C -.->|"后续请求带回来"| V["校验端（02 篇）"]
    V -.-> K["密钥（03 篇）"]
    E -.-> K

    style ISSUE fill:#e3f2fd
    style T fill:#fff9c4
    style V fill:#c8e6c9
```

**一条纪律先立在这里**：签发端是**特权组件**——它持有签名密钥，能签发任何身份的 token。它应该是一个独立、最小、审计完备的模块，绝不能让"任意业务代码"都能调它。把签发能力收敛到一个 `JwtIssuer` 类、一个端点，是架构上的第一道闸门。

**前置条件**：签发只在**用户已经通过其他方式证明身份之后**发生。JWT 不是认证手段，它是"认证结果的可携带形式"。账号密码校验、短信验证码、SSO 回调——那些是认证；JWT 是认证通过后发的那张票。


## 2. JwtEncoder 的完整装配

### 2.1 核心类型规格（`javap` 实证）

```text
// 实证（javap spring-security-oauth2-jose-7.1.0.jar）
interface JwtEncoder {
    Jwt encode(JwtEncoderParameters parameters) throws JwtEncodingException
}

final class JwtEncoderParameters {
    static JwtEncoderParameters from(JwtClaimsSet claims)
    static JwtEncoderParameters from(JwsHeader header, JwtClaimsSet claims)
    JwsHeader   getJwsHeader()
    JwtClaimsSet getClaims()
}

final class NimbusJwtEncoder implements JwtEncoder {
    NimbusJwtEncoder(com.nimbusds.jose.jwk.source.JWKSource<SecurityContext>)   // 构造器：直接给 JWKSource
    static SecretKeyJwtEncoderBuilder withSecretKey(javax.crypto.SecretKey)                  // 对称：HS256/384/512
    static RsaKeyPairJwtEncoderBuilder withKeyPair(RSAPublicKey, RSAPrivateKey)              // 非对称：RS/PS
    static EcKeyPairJwtEncoderBuilder  withKeyPair(ECPublicKey,  ECPrivateKey)               // 非对称：ES
}
// RsaKeyPairJwtEncoderBuilder（实证）：algorithm(SignatureAlgorithm) / jwkPostProcessor(Consumer<RSAKey.Builder>) / build()
// SecretKeyJwtEncoderBuilder（实证）：algorithm(MacAlgorithm)       / jwkPostProcessor(Consumer<OctetSequenceKey.Builder>) / build()
```

**三条从签名里读出来的信息**：

1. **`withSecretKey(SecretKey)` 与 `withKeyPair(...)` 是两个不同的重载**——前者吃对称密钥（HMAC），后者吃密钥对（RSA/EC）。选哪个就是 00 篇 §3 的选型决策在代码上的体现。
2. **算法用 Builder 的 `algorithm(...)` 指定**，不是在 claims 里写。这是"算法由装配期锁定"（00 篇 §3.2 的防御）在签发端的落地。
3. **`JwtEncoderParameters` 有两个 `from`**——只给 claims 时 header 里的 `alg` 由 encoder 按算法补齐；需要自定义 header（典型场景是**填 `kid`**）时用两参版本。

### 2.2 对称密钥方案（HS256）：单体应用的最简形态

```java
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;                  // 实证：HS256/HS384/HS512
import org.springframework.security.oauth2.jwt.JwsHeader;                        // 实证：with(JwsAlgorithm)
import org.springframework.security.oauth2.jwt.JwtClaimsSet;                    // 实证：builder()
import org.springframework.security.oauth2.jwt.JwtEncoder;                      // 实证
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;            // 实证：from(JwsHeader, JwtClaimsSet)
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;                // 实证：withSecretKey(SecretKey)

@Configuration
public class JwtEncoderConfig {

    /**
     * 对称签名密钥：从环境变量读 Base64 字符串，还原成 SecretKey。
     * 绝不在代码里写死——密钥进代码仓库等于对所有人公开。
     */
    @Bean
    public JwtEncoder jwtEncoder(@Value("${app.jwt.hmac-secret}") String base64Secret) {
        byte[] keyBytes = java.util.Base64.getDecoder().decode(base64Secret);
        // 铁律：HS256 密钥不得短于 32 字节（256 bit），启动时就拦住，别等出事
        if (keyBytes.length < 32) {
            throw new IllegalStateException(
                    "HMAC 密钥长度不足：需要 ≥32 字节，实际 " + keyBytes.length + " 字节。"
                            + "短密钥可被离线爆破，攻击者将能伪造任意身份的 token。");
        }
        SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");   // ★ 算法名必须与下面 MacAlgorithm.HS256 一致
        return NimbusJwtEncoder.withSecretKey(key)
                .algorithm(MacAlgorithm.HS256)      // ★ 实证：SecretKeyJwtEncoderBuilder.algorithm(MacAlgorithm)
                .build();
    }
}
```

**四个设计意图**，逐条对应初学者易错点：

1. **`@Value` 从环境变量注入**——密钥是配置，不是代码。写成 `${app.jwt.hmac-secret}` 后，本地用 `application.yaml` 的开发值、生产用环境变量覆盖，代码零改动。
2. **启动时校验长度并 `throw`**——宁可**启动失败**，也不要带着弱密钥跑起来。"跑起来但密钥是 `dev-secret-2026`"是比"启动失败"严重得多的事故，因为它不会报错。
3. **`SecretKeySpec` 的算法名（`"HmacSHA256"`）与 `MacAlgorithm.HS256` 必须一致**——前者是 JCA 的算法名、后者是 JWS 的算法标识，两者是对同一算法的两种叫法。写错会出现"签发成功但校验方认不出"的诡异现象。
4. **把它拆成一个 `@Bean`**——注入点只有一处，将来换非对称（§2.3）或加 `kid`，改动面被收敛在这个类里。

### 2.3 非对称密钥方案（RS256）：多服务共享的标准形态

```java
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;           // 实证：RS256/384/512、ES、PS
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

@Configuration
public class RsaJwtEncoderConfig {

    /**
     * RSA 密钥对：私钥签、公钥验。
     * 生产环境应从密钥库/密钥管理系统加载并持久化，不能每次启动重新生成
     * ——重启会让之前签发的所有 token 全部失效（公钥变了）。
     */
    @Bean
    public JwtEncoder rsaJwtEncoder(RSAPublicKey publicKey, RSAPrivateKey privateKey) {
        return NimbusJwtEncoder
                .withKeyPair(publicKey, privateKey)             // ★ 实证：withKeyPair(RSAPublicKey, RSAPrivateKey)
                .algorithm(SignatureAlgorithm.RS256)            // ★ 实证：RsaKeyPairJwtEncoderBuilder.algorithm(SignatureAlgorithm)
                .build();
    }

    /** 演示用：生成 RSA-2048 密钥对。生产环境请改从密钥管理系统加载。 */
    static KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);      // 铁律：RSA 不得低于 2048 bit
        return generator.generateKeyPair();
    }
}
```

**与对称方案的关键差别（架构意义）**：

| | HS256 | RS256 |
|---|---|---|
| 签发方持有 | 密钥（能签能验） | **私钥**（能签）+ 公钥（能验） |
| 校验方持有 | **同一把密钥**（能签能验） | **只有公钥**（只能验） |
| 校验方被攻破 | 攻击者获得伪造能力，全站失守 | 攻击者只能验，无法伪造 |
| 公钥分发 | 不可能只给"验证权" | 可公开分发、可走 JWKS 端点 |

**这就是 00 篇 §3 那句"同一程序 → HS256，跨程序 → RS256"的物理原因**：HMAC 只有一把钥匙，给出去就等于把签发权也给了出去。多服务场景下，绝大多数服务只需要"验证"，不该拿到"签发"能力——非对称是唯一能做到这件事的方案。

**密钥对的持久化**是这里最容易被忽略的工程点：每次启动重新 `generateKeyPair()` 会让公钥变，**所有已发出的 token 立刻全部校验失败**。生产必须从密钥库（JCEKS/PKCS12）或密钥管理系统（Vault/KMS）加载固定密钥；同时**私钥绝不能出现在日志、异常堆栈、配置仓库里**。


## 3. Claims 设计：签发端最重要的工作

### 3.1 JwtClaimsSet.Builder 完整规格（`javap` 实证）

```text
// 实证（javap spring-security-oauth2-jose-7.1.0.jar）
final class JwtClaimsSet {
    static JwtClaimsSet.Builder builder()
    static JwtClaimsSet.Builder from(JwtClaimsSet)          // 以已有 claims 为初值（改签/续期时用）
    Map<String, Object> getClaims()
}
final class JwtClaimsSet$Builder {
    Builder issuer(String)              // iss
    Builder subject(String)             // sub
    Builder audience(List<String>)      // aud  —— 注意只接受 List，没有单 String 重载
    Builder expiresAt(Instant)          // exp
    Builder notBefore(Instant)          // nbf
    Builder issuedAt(Instant)           // iat
    Builder id(String)                  // jti
    Builder claim(String name, Object value)              // 任意单个 claim
    Builder claims(Consumer<Map<String, Object>>)         // 批量写入 claims（Consumer 直接改 map）
    JwtClaimsSet build()
}
```

**五个从签名里读出来的要点**：

1. **`audience` 只接受 `List<String>`**——想写单个受众要包成 `List.of("agent-platform")`。没有 `audience(String)` 重载，写 `audience("x")` 编译不过。
2. **七个注册声明各有专用的类型化方法**（`issuer`/`subject`/`expiresAt`…），**自定义 claim 才用 `claim(name, value)`**。用 `claim("sub", ...)` 也能写进去，但会绕过类型检查、也没有语义提示，不建议。
3. **`id(String)` 是 `jti`**——方法名不叫 `jti`，这是最容易找错的一个。04 篇的吊销名单靠它。
4. **`claims(Consumer<Map>)` 接受一个直接改 map 的 Consumer**——适合"从别处拿来一批属性整个塞进去"（如企业目录同步来的部门/工号），但**它绕过了所有类型检查**，滥用会让 claims 结构失控。
5. **`from(JwtClaimsSet)` 用于改签**——比如用快过期的 token 换一条新的（滑动续期），以旧 claims 为初值、只改 `exp`/`iat`/`jti`。注意**不要**原样 `from()` 后只改 `exp`——`jti` 必须换新的（否则两条不同时期的 token 共用同一个 ID，吊销时会误伤）。

### 3.2 claims 该放什么：一张判定表

设计 claims 时的唯一判据：**这个字段，校验方不查库能不能直接用？**

| 该放 | 例子 | 理由 |
|------|------|------|
| **稳定身份标识** | `sub` = 用户 ID（不是用户名/邮箱） | 用户名会改、邮箱会换，稳定 ID 不会 |
| **过期时刻** | `exp` | 校验方靠它判有效期，必须自带 |
| **签发方 / 受众** | `iss` / `aud` | 校验方靠它们防自签与跨服务重放 |
| **唯一 ID** | `jti` | 吊销名单的钥匙（04 篇） |
| **粗粒度权限**（有节制） | `roles: ["ADMIN"]` | 好处：免查库。代价见下 |
| **租户标识** | `tenant_id` | 多租户场景每请求都要用，查库太贵 |

| 不该放 | 理由 |
|--------|------|
| **密码、密码哈希、密钥、内部 token** | payload 明文可读（00 篇 §2.4），放进去等于公开 |
| **身份证号、手机号、银行卡** | 同上。个人敏感信息进 token = 每请求都在传输它，且会落进日志 |
| **细粒度权限清单**（几十条 permission） | token 体积爆炸（每请求都带出去），且权限变更必须在下次登录才生效 |
| **易变数据**（余额、积分、状态） | 签发后就冻结了，与真实数据必然漂移 |
| **能推导出敏感信息的组合**（部门+职级+工号） | 单看无害，拼起来可能是完整的员工画像 |

**"权限放不放 token"是这里最需要判断的一处**。放进去的收益（免查库）与代价（不能实时撤销）是一体两面：

- **粗粒度角色**（`ADMIN`/`USER`）放进去——变更频率低，且"改角色后要重新登录才生效"是业界普遍接受的行为。
- **细粒度权限**（"能导出财务部 P2 报表"）**不要放**——变更频率高、体积大，应该每请求查缓存。**判据：token 里的权限，你能否接受它在过期前一直是最旧的？**

### 3.3 时效策略

| token 类型 | 典型有效期 | 为什么 |
|-----------|----------|--------|
| **access token** | 5~30 分钟 | 泄露窗口有界；配合 refresh token 换新 |
| **refresh token** | 7~30 天 | 长期凭证，必须存储于服务端可撤销（不是 JWT 的强项） |
| **一次性令牌**（重置密码/邮箱验证） | 15 分钟~1 小时 | 用完即废，靠 `jti` 标记 |
| **服务间调用 token** | 1~5 分钟 | 机器对机器，换取成本低，越短越安全 |

**短时效不是可选项，它是 JWT 无状态短板的唯一缓解手段**——正因为发出去撤不回来，才要靠"很快就自然过期"把损失窗口压小。**"把 access token 设成 7 天"是本系列要反复劝阻的错误**：那等于放弃了这个唯一缓解手段，同时 04 篇的吊销方案也救不了（吊销名单的 TTL 要覆盖 token 最大剩余寿命，token 越长名单开销越大）。

**时钟偏移**：签发方和校验方的时钟不可能完全一致，`exp` 的判定必须留余量。Spring Security 的 `JwtTimestampValidator` 默认容忍 60 秒（00 篇 §4.4），签发端也应知道这个约定——**如果你的 token 有效期只有 30 秒，而允许的时钟偏移是 60 秒，那这条 token 在偏差大的机器上可能"刚发出就已过期"或"过期后还能用"**。实践上：access token 有效期 ≥ 5 分钟，一个数量级地大于时钟偏移。

### 3.4 完整的签发实现

```java
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

/**
 * 签发端唯一出口。
 * 全系统只有这一个类能签 token —— 收敛签发能力是架构上的第一道闸门。
 */
@Component
public class JwtIssuer {

    private final JwtEncoder encoder;
    private final String issuer;
    private final String audience;
    private final Duration accessTokenTtl;

    public JwtIssuer(JwtEncoder encoder,
                     @Value("${app.jwt.issuer}") String issuer,
                     @Value("${app.jwt.audience}") String audience,
                     @Value("${app.jwt.access-token-ttl:PT15M}") Duration accessTokenTtl) {  // 默认 15 分钟
        this.encoder = encoder;
        this.issuer = issuer;
        this.audience = audience;
        this.accessTokenTtl = accessTokenTtl;
    }

    /**
     * 为已通过认证的主体签发 access token。
     * 调用方必须已完成身份校验（账号密码/SSO/短信），本方法不做认证。
     */
    public IssuedToken issueAccessToken(String userId, String tenantId, List<String> roles) {
        Instant now = Instant.now();
        Instant exp = now.plus(accessTokenTtl);

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)                       // ★ iss：校验方据此拒绝第三方自签的 token
                .subject(userId)                      // ★ sub：稳定用户 ID，不是用户名
                .audience(List.of(audience))          // ★ aud：只接受 List；防跨服务重放
                .issuedAt(now)                        // ★ iat：注意是 Instant，框架负责转成秒
                .expiresAt(exp)                       // ★ exp：唯一能限制 token 寿命的字段
                .id(UUID.randomUUID().toString())     // ★ jti：吊销名单的钥匙（04 篇）
                .claim("tenant_id", tenantId)         // ★ 自定义 claim：多租户标识
                .claim("roles", roles)                // ★ 自定义 claim：粗粒度角色
                .build();

        Jwt jwt = encoder.encode(JwtEncoderParameters.from(claims));
        return new IssuedToken(jwt.getTokenValue(), exp, jwt.getId());
    }

    /** 签发结果：token 原文 + 过期时刻 + jti（审计与吊销登记都要用） */
    public record IssuedToken(String token, Instant expiresAt, String jwtId) {}
}
```

**逐行说明为什么这么写**（对照 3.1 / 3.2 的规格表）：

- **`Instant` 直接用，不手工转秒**——Spring Security 的 encoder 内部负责转成 NumericDate（秒）。手写 `System.currentTimeMillis()` 就往里塞是 00 篇 §2.3 点名的那个漏洞（毫秒当秒 = 永不过期）。
- **`jti` 用 `UUID.randomUUID()`**——必须**每条 token 都新的**。用固定值或复用会让吊销粒度退化到"要么全撤要么全留"。
- **`roles` 放进 claims 但要节制**——按 3.2 的判据，粗粒度角色可以放。注意它是 `List<String>`，`getClaimAsStringList("roles")` 能直接读出来。
- **返回值带上 `expiresAt` 和 `jti`**——调用方需要 `expiresAt` 告诉客户端何时该刷新、需要 `jti` 登记吊销名单。只返回 token 字符串是常见的接口设计缺陷。
- **`tenantId` 走 `claim()`**——自定义字段没有专用方法，只能用 `claim(name, value)`。

## 4. 签发端点：把能力暴露成一个 HTTP 接口

```java
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/auth/token")
public class TokenController {

    private final JwtIssuer issuer;
    private final CredentialAuthenticator authenticator;   // 账号密码/短信/SSO 校验，本系列不展开

    public TokenController(JwtIssuer issuer, CredentialAuthenticator authenticator) {
        this.issuer = issuer;
        this.authenticator = authenticator;
    }

    /**
     * 换取 token：先验明身份，再签发。
     * 注意顺序——绝不能在身份未确认时签发。
     */
    @PostMapping
    public Mono<ResponseEntity<TokenResponse>> issue(@RequestBody TokenRequest request) {
        return authenticator.authenticate(request.username(), request.password())   // ① 先认证
                .map(principal -> {
                    // ② 认证通过才签发
                    var issued = issuer.issueAccessToken(
                            principal.userId(), principal.tenantId(), principal.roles());
                    // ③ 响应体只回必要字段：token 原文、过期时刻、token 类型
                    return ResponseEntity.ok(new TokenResponse(
                            issued.token(), "Bearer",
                            issued.expiresAt().getEpochSecond()                    // 秒，与 JWT 的 NumericDate 口径一致
                                    - java.time.Instant.now().getEpochSecond()));   // expires_in（剩余秒数）
                })
                // ④ 认证失败一律返回同一个模糊错误，不区分"用户不存在"与"密码错误"
                .defaultIfEmpty(ResponseEntity.status(401).build());
    }

    public record TokenRequest(String username, String password) {}

    /** 响应体字段名对齐 OAuth 2.0 的 token 响应约定（RFC 6749 §5.1），便于客户端通用化 */
    public record TokenResponse(String access_token, String token_type, long expires_in) {}
}
```

**四个设计点**：

1. **先认证、后签发，顺序不可颠倒**——这是整个签发端唯一真正重要的正确性要求。把 `authenticate()` 写在 `issue()` 之后是灾难性错误。
2. **`401` 的错误信息要模糊**——区分"用户不存在"和"密码错误"会泄露账号是否存在（用户名枚举攻击）。统一返回 401 且不带原因。
3. **`expires_in` 是剩余秒数不是绝对时刻**——这是 RFC 6749 的约定，客户端据此决定何时刷新。返回绝对时刻也能用，但不符合通用客户端库的预期。
4. **响应体字段名用 `access_token` / `token_type`（下划线）**——跟 OAuth 2.0 的通用约定对齐，客户的通用 HTTP 客户端能直接解析，不必为你自定义格式写适配。

**这个端点本身的安全要求**（超出本系列范围但必须点名）：必须走 HTTPS、必须有频率限制（否则成了密码爆破的入口）、失败尝试必须记审计日志、高价值场景应叠加 MFA。


## 5. 适用与不适用

**适用**：

- 已有一套身份校验逻辑（账号密码/短信/SSO），需要把认证结果变成可携带凭证；
- 需要对每个 token 做细粒度审计（谁签发、何时签发、`jti` 是什么）；
- 需要控制 token 的具体 claims 结构（外部 IdP 不给你的字段，自签时自己加）。

**不适用**：

- **企业已经有 IdP**——不要自建签发。员工身份资产在 IdP 里，自建等于造影子账号体系，丢掉 MFA、账号生命周期、统一审计。此时你的角色是校验方（02 篇），签发交给 IdP。
- **只是想要"登录后有个标识"**——直接发随机 session ID 查表更简单，JWT 的复杂度是白付。
- **需要服务端维护会话状态**——那就用 session，别用 JWT 硬撑（04 篇会讲 JWT 做会话管理的代价）。


## 6. 本篇小结

| 概念 | 一句话 |
|------|--------|
| **签发端职责** | 认证**通过后**，把身份+权限+时效打包签名。JWT 不是认证手段 |
| **`NimbusJwtEncoder` 两条路** | `withSecretKey(SecretKey)` 对称 / `withKeyPair(...)` 非对称 |
| **算法锁定** | 用 Builder 的 `algorithm(...)` 在装配期指定，绝不由 token 决定 |
| **HMAC 密钥长度** | ≥ 32 字节，启动时校验并 `throw`——宁可启动失败不带弱密钥运行 |
| **RSA 密钥对持久化** | 必须从密钥库加载；每次启动重新生成会让所有已发 token 失效 |
| **`audience(List<String>)`** | 只有 List 重载，没有单 String 版本 |
| **`id(String)` 就是 `jti`** | 方法名不叫 jti；每条必须唯一，是吊销的钥匙 |
| **NumericDate** | 传 `Instant` 让框架转秒；自己塞毫秒会让 token 永不过期 |
| **claims 判定法** | 校验方不查库能直接用的才放；敏感数据、细粒度权限、易变数据不放 |
| **时效** | access token 5~30 分钟；短时效是"不能撤销"的唯一缓解手段 |
| **签发端点顺序** | 先认证后签发，不可颠倒；401 错误信息要模糊防用户名枚举 |

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. 为什么 HMAC 密钥短于 32 字节就危险？短密钥的爆破成本为什么与"破解 SHA256"无关？（§2.2 / 00 篇 §3.1）
2. `withSecretKey` 和 `withKeyPair` 的选择，对应 00 篇 §3 的哪条选型判据？多服务场景为什么不能用 HMAC？（§2.3）
3. 写 `audience("agent-platform")` 为什么编译不过？（§3.1）
4. `jti` 有什么要求？如果要求"改签时 `from(旧claims)` 只改 `exp`"，会出什么问题？（§3.1 要点 5）
5. 什么该放进 claims、什么不该？"把用户的全部权限清单放进 token"违反哪条判据？（§3.2）

**下一篇**：[02-校验端实现与安全链集成](02-校验端实现与安全链集成.md) — `ReactiveJwtDecoder` 装配、Validator 链、接入 WebFlux 安全过滤器链。


> **想深入？→ [附录 26/03-密钥治理与轮换]**：本篇的密钥注入是"从环境变量读一把固定的"，轮换、多密钥共存、`kid` 的用法在下一篇之后展开。
