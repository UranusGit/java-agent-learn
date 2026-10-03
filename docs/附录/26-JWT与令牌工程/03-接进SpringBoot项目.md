# 附录 26：JWT 与令牌工程 — 03-接进 Spring Boot 项目

> **定位**：前两篇你写了两个**独立的 Java 程序**——一个签发、一个校验。这一篇把它们**放进一个真实的 Spring Boot WebFlux 应用**：让框架在启动时装配好这两个对象，让所有受保护的接口自动完成校验，业务代码只管取用户身份。
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]、[01-第一次签发token]、[02-第一次校验token]。**本篇直接复用前两篇的密钥与 claims 设计**——请先跑通那两篇。
>
> **API 口径**：Spring Security 7.1.0 + Spring Boot 4.1.0 + WebFlux（本地 jar `javap` 实证，逐条标注）、Java 21。


## 1. 从"独立程序"到"Web 应用"，变的是什么

前两篇的代码是这么跑的：**你手动造 decoder → 手动调 decode → 手动看结果**。

在 Web 应用里，这套动作要**自动化**：

```mermaid
flowchart TB
    subgraph BEFORE["前两篇：手动"]
        M1["你 new 一个 decoder"] --> M2["你调用 decode(token)"]
        M2 --> M3["你自己判断结果"]
    end
    subgraph AFTER["这一篇：自动"]
        W1["请求到达"] --> W2["安全过滤器链<br/>自动取出 token"]
        W2 --> W3["自动调用 decoder 校验"]
        W3 --> W4["自动把身份放进上下文"]
        W4 --> W5["你的 Controller 被调用"]
    end

    style BEFORE fill:#e3f2fd
    style AFTER fill:#c8e6c9
```

**框架帮你自动化的部分**：

| 动作 | 前两篇 | 这一篇 |
|------|--------|--------|
| 造 decoder | 你 `new` | 你写成 `@Bean`，**框架启动时造一次** |
| 从请求里取 token | 你手动传 | 框架从 `Authorization: Bearer xxx` 头里取 |
| 调用校验 | 你调 `decode()` | 框架在**过滤器链**里自动调 |
| 身份放哪 | 你拿返回值 | 框架放进 **Reactor Context** |
| 校验失败 | 你打印 | 框架返回 **401** |

**你要写的**只有两件事：**① 装配 Bean；② 在业务代码里取身份。**

**三个新概念先认识一下**（每个都只给一句话，后面用到时再展开）：

| 术语 | 一句话 |
|------|--------|
| **过滤器链**（Filter Chain） | 请求进 Controller 之前，按顺序经过的一串处理环节。认证就在其中一环 |
| **Bean** | Spring 容器帮你创建和管理的对象。写成 `@Bean` 的工厂方法，容器启动时调一次 |
| **Reactor Context** | WebFlux 里跨异步链传递数据的方式。**不能用 ThreadLocal**（后面会讲为什么） |


## 2. 第一步：加依赖

在 `pom.xml` 里加这一个依赖：

```xml
<!-- 需在 pom.xml 中添加依赖（版本由 Spring Boot 4.1.0 parent 管理，不用写 version） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
</dependency>
```

**这一个依赖带来了什么**：

| 内容 | 用途 |
|------|------|
| `spring-security-oauth2-jose` | `JwtEncoder` / `ReactiveJwtDecoder`（前两篇用的那些类） |
| `spring-security-oauth2-resource-server` | 自动从 `Authorization` 头取 token 的机制 |
| `spring-security-config` | `ServerHttpSecurity`（配置安全链用的） |
| `nimbus-jose-jwt` 10.9 | 底层真正做签名/验签的库 |

> **术语前缀**：`starter` = Spring Boot 的"依赖套餐"。加一个坐标，它帮你把一整套相关依赖都拉进来。名字里带 `resource-server` 表示"我是个校验别人 token 的服务"——这是 OAuth 体系里的角色名。


## 3. 第二步：把两个对象装配成 Bean

前两篇你手写的两段代码（造 encoder、造 decoder），现在写成 `@Configuration` 类里的 `@Bean` 方法。

### 3.1 先看配置项

```yaml
# src/main/resources/application.yaml
app:
  jwt:
    secret: ${JWT_SECRET}          # ★ 从环境变量读，没有默认值 —— 缺失就启动失败
    issuer: demo-app               # ★ 与 01 篇签发的 iss 一致
    audience: my-api               # ★ 与 01 篇签发的 aud 一致
    access-token-ttl: PT15M        # 15 分钟（ISO-8601 的 Duration 写法）
```

**`${JWT_SECRET}` 后面故意不写默认值**——这是 01 篇 §2.3 那条纪律的落地：

> 如果写成 `${JWT_SECRET:my-dev-secret}`，**生产环境忘了配就会静默地用开发密钥跑起来**。带弱密钥静默运行，比启动失败严重得多。

### 3.2 配置类

```java
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;                    // ★ javap 实证
import org.springframework.security.oauth2.jwt.*;                                  // ★ javap 实证

@Configuration
public class JwtConfig {

    /** 密钥：从 Base64 字符串还原成 SecretKey，并强制长度检查 */
    @Bean
    public SecretKeySpec jwtSecretKey(@Value("${app.jwt.secret}") String base64Secret) {
        byte[] keyBytes = Base64.getDecoder().decode(base64Secret);
        if (keyBytes.length < 32) {          // ★ 01 篇 §2.2：宁可启动失败
            throw new IllegalStateException(
                    "密钥太短：需要 ≥32 字节，实际 " + keyBytes.length
                            + " 字节。短密钥可被爆破，攻击者将能伪造任意用户。");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    /** 签发端：01 篇的 encoder 变成 Bean */
    @Bean
    public JwtEncoder jwtEncoder(SecretKeySpec key) {
        return NimbusJwtEncoder.withSecretKey(key)
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    /** 校验端：02 篇的 decoder 变成 Bean，并把三层检查一次性装好 */
    @Bean
    public ReactiveJwtDecoder jwtDecoder(
            SecretKeySpec key,
            @Value("${app.jwt.issuer}") String issuer,
            @Value("${app.jwt.audience}") String audience) {

        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        // 时间检查：要求 exp 必须存在（02 篇 §3.6）
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);      // ★ 没有 exp 就拒绝

        // ★ 02 篇 §3.5：setJwtValidator 是覆盖式，所以三组检查必须组合成一个
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                timeValidator,
                new JwtIssuerValidator(issuer),                                   // iss 必须匹配
                new JwtClaimValidator<List<String>>("aud",                        // aud 必须匹配
                        aud -> aud != null && aud.contains(audience))
        );
        decoder.setJwtValidator(validator);

        return decoder;
    }
}
```

**注意 `jwtSecretKey` 返回的是 `SecretKeySpec`，被两个 Bean 共用**——签发和校验必须用**同一把密钥**（01/02 篇反复强调过）。

**为什么把它单独抽成一个 Bean 而不是每处各解析一遍**：密钥的长度检查只做一次，且这两个 Bean 天然保证用同一把钥匙。**如果它们各自解析、各自可能用不同的配置键，就会出现"签发用一个密钥、校验用另一个"这种难查的 bug。**


## 4. 第三步：配置安全链

**这一步是这一篇的核心**——它决定"哪些接口要校验、校验失败返回什么"。

```java
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;   // ★ javap 实证
import org.springframework.security.config.web.server.ServerHttpSecurity;                  // ★ javap 实证
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;                     // ★ javap 实证
import org.springframework.security.web.server.authentication.HttpStatusServerEntryPoint;  // ★ javap 实证

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(
            ServerHttpSecurity http,
            ReactiveJwtDecoder jwtDecoder) {              // ★ 注入 §3 装配的 decoder

        return http
                // ① 哪些路径要什么权限 —— 从宽到窄写，最后一行兜底
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers("/auth/token", "/actuator/health").permitAll()   // 换 token 的入口必须放行
                        .pathMatchers("/admin/**").hasRole("ADMIN")                   // 需要 ADMIN 角色
                        .anyExchange().authenticated())                                // 其余全部要认证
                // ② 声明"我是资源服务器，用 JWT 校验"
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtDecoder(jwtDecoder)))                       // ★ 用我自己的 decoder
                // ③ 未认证时返回 401（而不是默认的登录页跳转）
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(
                                new HttpStatusServerEntryPoint(HttpStatus.UNAUTHORIZED)))
                // ④ 关闭 CSRF
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .build();
    }
}
```

**逐条解释这四行在干什么**：

### 4.1 授权规则（第 ① 段）

`authorizeExchange` 里写的是"**哪个路径需要什么**"，**从上到下匹配，先匹配到的生效**：

| 写法 | 含义 |
|------|------|
| `.pathMatchers("/auth/token").permitAll()` | 不校验，谁都能访问 |
| `.pathMatchers("/admin/**").hasRole("ADMIN")` | 需要 `ROLE_ADMIN` 权限 |
| `.anyExchange().authenticated()` | **兜底**：其余全部需要登录 |

**三个必须注意的点**：

**一、`/auth/token` 必须放行。** 这是"换取 token"的接口——**调用它的时候用户还没有 token**。忘了放行会导致"要 token 才能换 token"的死锁。

**二、`anyExchange().authenticated()` 必须在最后。** 它是兜底规则，放前面会把后面的规则全部吃掉。**这也是"安全默认"**：没显式放行的路径，一律要求认证——**宁可多要认证，不可漏掉。**

**三、`hasRole("ADMIN")` 匹配的是 `ROLE_ADMIN`。** 这是 Spring Security 的约定（后面 §5.3 会细讲这个坑）。

### 4.2 声明资源服务器（第 ② 段）

`.oauth2ResourceServer(oauth2 -> oauth2.jwt(...))` 这一行干了三件事：

1. **在过滤器链里加一个环节**：从请求的 `Authorization: Bearer xxx` 头里取出 token
2. **调用你的 decoder 校验它**
3. **校验通过后，把身份放进 Reactor Context**

**`jwt(jwt -> jwt.jwtDecoder(jwtDecoder))` 必须写**：

> **如果不写这一行，Spring Security 会自己找一个 decoder**（基于配置属性 `spring.security.oauth2.resourceserver.jwt.*`）。**两者混用的症状是"我明明配了自定义 decoder 却不生效"**——因为你配的那个根本没被用上。

### 4.3 401 与 403：必须分清楚

**这两个状态码语义完全不同，混用会让客户端无法正确处理**：

| 状态码 | 含义 | 客户端应该做什么 |
|--------|------|-----------------|
| **401 Unauthorized** | **未认证**——没带 token、token 过期、签名不对 | 重新登录 / 刷新 token |
| **403 Forbidden** | **已认证但没权限**——token 有效，但角色不够 | 提示"无权限"；**重登录没用** |

**默认行为其实是对的**（401 和 403 框架分得清），第 ③ 段的 `HttpStatusServerEntryPoint` 是**显式写出来**，让这个决定出现在你的配置里（可读、可改），而不是靠框架默认值。

**一个常见错误**：把所有失败都返回 401。后果是客户端在"权限不足"时反复重新登录，**重新登录当然也没用**，用户被卡在一个反复失败的循环里。

> **术语前缀**：`authenticationEntryPoint`（认证入口点）= "发现未认证时该怎么响应"的组件。名字里的 entry point 指"进入受保护资源前的关口"。

### 4.4 关于 CSRF（第 ④ 段）

`csrf().disable()` 关闭了 CSRF 防护。

**为什么可以关**：JWT 放在 `Authorization` 头里，**浏览器不会自动携带它**（不像 cookie）。CSRF 攻击的原理是"诱骗浏览器自动带上 cookie"，**没有 cookie 就没有 CSRF 攻击面**。

**什么时候绝对不能关**：

> **如果你的应用同时用 cookie 存 token，或者同时支持浏览器表单登录，这行必须删掉。** 关掉就是引入 CSRF 漏洞。

**判断办法**：**我的认证凭证是靠浏览器自动携带的吗？** 是 → 不能关；不是（靠 JS 显式加请求头）→ 可以关。


## 5. 第四步：在业务代码里取身份

接口保护好了，现在业务代码要拿"当前是谁"。

### 5.1 取身份的写法

```java
import org.springframework.security.core.context.ReactiveSecurityContextHolder;   // ★ javap 实证
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class CurrentUserService {

    /** 取当前请求的用户身份 */
    public Mono<UserIdentity> current() {
        return ReactiveSecurityContextHolder.getContext()        // ★ javap 实证：Mono<SecurityContext>
                .map(ctx -> ctx.getAuthentication())             // ★ javap 实证
                .map(auth -> (Jwt) auth.getPrincipal())          // JwtAuthenticationToken 的主体是 Jwt
                .map(UserIdentity::from);                        // 02 篇 §4.2 定义的翻译方法
    }
}
```

**`getPrincipal()` 返回的就是你签发的那条 `Jwt` 对象**——所以 02 篇 §4.1 那些 `getSubject()` / `getClaimAsString()` 都能直接用。

### 5.2 为什么不能用 ThreadLocal（WebFlux 铁律）

如果你有 Servlet 背景，可能会想用 `SecurityContextHolder.getContext()`（不带 Reactive）。**在 WebFlux 里这是错的**。

**为什么**：

| | Servlet（Tomcat） | WebFlux |
|---|---|---|
| 线程模型 | **一个请求一个线程** | **少量线程调度所有请求** |
| 上下文存哪 | `ThreadLocal`（线程私有） | **Reactor Context**（沿数据流传播） |
| 为什么 | 请求全程在同一线程，ThreadLocal 够用 | 请求会在不同线程间流转，**ThreadLocal 会丢** |

**关键差异**：WebFlux 里一个请求的处理过程**可能在多个线程上执行**（比如切到 `boundedElastic` 做阻塞操作）。**线程变了，ThreadLocal 就丢了。**

**而 Reactor Context 是"沿数据流传播"的**——不管中间切到哪个线程，只要还在同一条 `Mono`/`Flux` 链上就能取到。**这是它存在的唯一理由。**

### 5.3 把 claims 映射成权限（如果你要用 `hasRole`）

§4.1 里写了 `hasRole("ADMIN")`，但**这个角色从哪来**？必须有个地方把 claims 里的角色翻译成 Spring Security 认识的形式。

```java
import java.util.List;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;                // ★ javap 实证
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;   // ★ javap 实证
import reactor.core.publisher.Mono;

public class RolesConverter implements Converter<Jwt, Mono<AbstractAuthenticationToken>> {

    @Override
    public Mono<AbstractAuthenticationToken> convert(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");          // 从 claims 读
        List<GrantedAuthority> authorities = (roles == null ? List.<String>of() : roles)
                .stream()
                // ★ 注意这个前缀 —— 见下方说明
                .map(r -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + r))
                .toList();

        return Mono.just(new JwtAuthenticationToken(jwt, authorities, jwt.getSubject()));
    }
}
```

**`ROLE_` 前缀是一个必须记住的坑**：

| 配置里写的 | 实际匹配的 authority |
|-----------|---------------------|
| `hasRole("ADMIN")` | **`ROLE_ADMIN`** |
| `hasAuthority("ADMIN")` | `ADMIN`（裸的） |

**混淆的症状**：**权限明明配了却一直 403**。看到 403 且确认 token 里确实有角色时，第一个要查的就是这个前缀。

**`JwtAuthenticationToken` 的构造器**（`javap` 实证）：`(Jwt, Collection<? extends GrantedAuthority>, String name)`——第三个参数是身份的名字（通常用 `sub`）。

**挂上它**（在 `SecurityConfig` 的 `.jwt(...)` 里）：

```java
.oauth2ResourceServer(oauth2 -> oauth2
        .jwt(jwt -> jwt
                .jwtDecoder(jwtDecoder)
                .jwtAuthenticationConverter(new RolesConverter())))    // ★ 挂上角色转换器
```


## 6. 完整闭环：签发接口 + 受保护接口

现在把签发端也接进来（01 篇的 `JwtIssuer` 变成 Bean 和 Controller）。

### 6.1 签发服务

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
import org.springframework.stereotype.Service;

/**
 * 签发端唯一出口。
 * ★ 全系统只有这一个类能签 token —— 收敛签发能力是架构上的第一道闸门。
 */
@Service
public class JwtIssuer {

    private final JwtEncoder encoder;
    private final String issuer;
    private final String audience;
    private final Duration ttl;

    public JwtIssuer(JwtEncoder encoder,
                     @Value("${app.jwt.issuer}") String issuer,
                     @Value("${app.jwt.audience}") String audience,
                     @Value("${app.jwt.access-token-ttl}") Duration ttl) {
        this.encoder = encoder;
        this.issuer = issuer;
        this.audience = audience;
        this.ttl = ttl;
    }

    /**
     * ★ 调用方必须已经完成身份校验（账号密码 / SSO）—— 本方法不做认证。
     *   先认证、后签发，顺序不可颠倒。
     */
    public IssuedToken issue(String userId, List<String> roles) {
        Instant now = Instant.now();
        Instant exp = now.plus(ttl);

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)                       // ★ 与校验端 JwtIssuerValidator 对应
                .subject(userId)
                .audience(List.of(audience))          // ★ 与校验端 aud 检查对应
                .issuedAt(now)
                .expiresAt(exp)                       // ★ 校验端要求它必须存在
                .id(UUID.randomUUID().toString())     // jti，每条唯一
                .claim("roles", roles)                // ★ 与 RolesConverter 读取的字段名对应
                .build();

        Jwt jwt = encoder.encode(JwtEncoderParameters.from(claims));
        return new IssuedToken(jwt.getTokenValue(), exp, jwt.getId());
    }

    /** 返回值带上 exp 和 jti —— 调用方需要它们做响应和审计 */
    public record IssuedToken(String token, Instant expiresAt, String jwtId) {}
}
```

**注意这三个"对应"注释**——**签发端和校验端的字段必须字面一致**。这是最容易出错的地方：

| 签发端写的 | 校验端检查的 | 不一致的后果 |
|-----------|------------|------------|
| `.issuer("demo-app")` | `new JwtIssuerValidator("demo-app")` | 全部 token 校验失败 |
| `.audience(List.of("my-api"))` | `aud.contains("my-api")` | 全部 token 校验失败 |
| `.claim("roles", ...)` | `getClaimAsStringList("roles")` | 读不到角色，全部 403 |

**经验：把这三个字符串提取成配置项**（本文的 `app.jwt.issuer` / `app.jwt.audience` 就是这么做的），**让它们只有一个来源**。

### 6.2 换取 token 的接口

```java
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/auth/token")
public class TokenController {

    private final JwtIssuer issuer;
    private final CredentialAuthenticator authenticator;   // 校验账号密码，本系列不展开

    public TokenController(JwtIssuer issuer, CredentialAuthenticator authenticator) {
        this.issuer = issuer;
        this.authenticator = authenticator;
    }

    @PostMapping
    public Mono<ResponseEntity<TokenResponse>> issue(@RequestBody TokenRequest request) {
        return authenticator.authenticate(request.username(), request.password())   // ① 先认证
                .map(principal -> {
                    var issued = issuer.issue(principal.userId(), principal.roles());   // ② 再签发
                    return ResponseEntity.ok(new TokenResponse(
                            issued.token(), "Bearer",
                            issued.expiresAt().getEpochSecond()
                                    - java.time.Instant.now().getEpochSecond()));   // expires_in（剩余秒）
                })
                // ③ 认证失败统一返回 401，不区分"用户不存在"和"密码错误"
                .defaultIfEmpty(ResponseEntity.status(401).build());
    }

    public record TokenRequest(String username, String password) {}
    public record TokenResponse(String access_token, String token_type, long expires_in) {}
}
```

**三个设计点**：

1. **先认证、后签发，顺序不可颠倒**——把 `issue()` 写在 `authenticate()` 前面是灾难性错误。
2. **401 的错误信息要模糊**——区分"用户不存在"和"密码错误"会泄露账号是否存在（**用户名枚举攻击**）。
3. **响应体字段名用 `access_token` / `token_type`（下划线）**——这是 OAuth 2.0 的通用约定，客户端库能直接解析。

### 6.3 一个受保护的接口

```java
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api")
public class ProfileController {

    private final CurrentUserService currentUser;

    public ProfileController(CurrentUserService currentUser) {
        this.currentUser = currentUser;
    }

    /** 需要认证 —— SecurityConfig 的 anyExchange().authenticated() 保护它 */
    @GetMapping("/me")
    public Mono<UserIdentity> me() {
        return currentUser.current();          // 框架已完成校验，这里直接取身份
    }
}
```

**注意这个 Controller 里没有任何"校验 token"的代码**——那是过滤器链的事。**业务代码只关心"当前是谁"。** 这就是把认证做成基础设施的好处。


## 7. 验证：三个 curl 走完全程

**验证一律用接口**（这也是本体系的纪律）。三个实验覆盖全部路径：

### 7.1 实验一：未认证访问 → 401

```bash
curl -i http://localhost:8081/api/me
# 预期：HTTP/1.1 401 Unauthorized
```

**这一步证明了 `anyExchange().authenticated()` 在工作。**

### 7.2 实验二：换取 token，再访问 → 200

```bash
# ① 换取 token
curl -s -X POST http://localhost:8081/auth/token \
  -H "Content-Type: application/json" \
  -d '{"username":"zhangsan","password":"correct-password"}'
# 预期输出（access_token 很长，这里截断显示）：
# {"access_token":"eyJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJkZW1vLWFwcCIsInN1YiI6IjEwMDEi...","token_type":"Bearer","expires_in":900}

# ② 带着 token 访问受保护接口
TOKEN='<把上一步的 access_token 粘到这里>'
curl -s http://localhost:8081/api/me -H "Authorization: Bearer $TOKEN"
# 预期输出：
# {"userId":"1001","tenantId":null,"roles":["USER"],"expiresAt":"2026-10-03T..."}
```

**这一步证明了签发 → 校验 → 取身份整条链路通了。**

### 7.3 实验三：篡改 token → 401

```bash
# 把 token 的最后一个字符改掉
curl -i http://localhost:8081/api/me -H "Authorization: Bearer ${TOKEN}X"
# 预期：HTTP/1.1 401 Unauthorized
```

**这一步证明了验签在生效**——这就是 02 篇 §2.2 手工做过的那个实验，现在由框架自动完成。

### 7.4 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 启动失败，提示"密钥太短" | `JWT_SECRET` 环境变量没设，或生成的密钥不足 32 字节（01 篇 §2.2） |
| 全部接口 401，拿到 token 也一样 | 签发端和校验端的 `iss` / `aud` **字符串不一致**（§6.1 那张表） |
| 一直是 401 而不是 403 | 校验没过（未认证），不是权限问题——先确认 token 本身有效 |
| 该 403 的地方返回 401 | 401/403 混用——检查 `authenticationEntryPoint` 与 `hasRole` 配置 |
| `hasRole("ADMIN")` 一直不通过 | `ROLE_` 前缀问题（§5.3） |


## 8. 我们走到了哪

**这一篇你学到了**：

| 概念 | 一句话 |
|------|--------|
| **Bean 装配** | 前两篇手动 `new` 的对象，现在写成 `@Bean`，框架启动时造一次 |
| **过滤器链** | 请求进 Controller 前的处理环节串；认证就在其中一环 |
| **`oauth2ResourceServer`** | 声明"我是资源服务器"+ JWT 校验机制；从 `Authorization` 头自动取 token |
| **必须显式 `jwtDecoder(...)`** | 不写的话框架自己找一个，你的那个不生效 |
| **`authorizeExchange` 顺序** | 从上到下匹配，`anyExchange()` 必须放最后 |
| **`/auth/token` 要放行** | 换 token 时用户还没 token，不放行就是死锁 |
| **401 vs 403** | 401 = 未认证（重登录）；403 = 已认证无权限（重登录没用） |
| **CSRF 何时能关** | 靠 `Authorization` 头（不经 cookie）可关；用 cookie 存 token 则绝不能关 |
| **Reactor Context** | WebFlux 取身份的唯一方式；**不能用 ThreadLocal**——请求会跨线程 |
| **`ROLE_` 前缀** | `hasRole("ADMIN")` 匹配 `ROLE_ADMIN`；混淆的症状是"配了权限却 403" |
| **签发/校验字段必须一致** | `iss` / `aud` / 自定义字段名三处要对齐，建议提取成配置项 |
| **签发端顺序** | 先认证、后签发，不可颠倒；401 信息要模糊防账号枚举 |

### 三个确认问题

不看上文，试着回答：

1. 为什么 `/auth/token` 必须放在 `permitAll()` 里？忘了会怎样？（§4.1）
2. `hasRole("ADMIN")` 和 `hasAuthority("ADMIN")` 有什么区别？配错会有什么症状？（§5.3）
3. WebFlux 为什么不能用 `ThreadLocal` 存身份？Reactor Context 凭什么能替代它？（§5.2）
4. 什么情况下 `csrf().disable()` 会引入漏洞？（§4.4）
5. 拿到 token 后所有接口都 401，最可能是什么问题？怎么排查？（§7.4）

**下一篇**：[04-在 Spring AI 里怎么用](04-在SpringAI里怎么用.md) — Agent 系统里的四条令牌链路：用户进 Agent、Agent 调 LLM、Agent 调 MCP 工具、Agent 调内部服务。


> **想深入？→ [附录 08-Agent安全深度/05-用户身份联邦与企业权限传导]**：企业已有 IdP（Keycloak / Entra ID）时，token 不是你签的而是 IdP 签的——那篇讲怎么接、claims 怎么映射成企业权限、身份怎么传到工具调用点。
> **遇到阻塞？→ [教程 01-WebFlux与响应式编程/01-Reactor核心]**：Reactor Context 的传播机制——理解"为什么禁 ThreadLocal"的底层依据。
