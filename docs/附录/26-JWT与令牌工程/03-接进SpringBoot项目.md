# 附录 26：JWT 与令牌工程 — 03-接进 Spring Boot 项目

> **定位**：前两篇你写的是"手动造 decoder → 手动调 decode → 手动看结果"。这一篇把它们**放进一个真实的 Spring Boot WebFlux 应用**：让框架在启动时装配好这两个对象，让受保护的接口自动完成校验，业务代码只管取用户身份。**这一篇的主角是"过滤器链拦不拦得下来、拦下来返回什么状态码"。**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]、[01-第一次签发token]、[02-第一次校验token]。**本篇直接复用前两篇的密钥与 claims 设计**——请先跑通那两篇。
>
> **怎么"看到结果"**：本篇的代码全部写在 `src/test/java/test/test26/` 下（**不碰 `src/main`**），**测试类是 `test/Test03.java`**。
> **★ 本篇的形态例外（已声明）**：本篇要回答的问题天然是 HTTP 层面的——"这个请求被拦住没有？返回 401 还是 403？"这种场景在 JUnit 里用 **`WebTestClient`** 表达最贴切：**仍然是 `@Test` 方法、仍然点绿三角就跑、仍然在控制台看到响应状态码与响应体**。所以本篇不退回 `curl`，而是每个实验一个 `WebTestClient` 断言 + 打印。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点某个 `@Test` 方法左边的绿色三角；或命令行 `mvn test -Dtest='test.test26.test.Test03#test01'` |
> | **看输出** | 每个方法打印一行 `状态码 = ... / 响应体 = ...`。**每一步都告诉你该看到什么** |
> | **前置条件** | 环境变量 `JWT_SECRET` 已设（01 篇 §2.4）；`application-test26.yaml` 里有 `app.jwt.*`（§3.1 补） |
> | **API 口径** | Spring Security 7.1.0 + Spring Boot 4.1.0 + WebFlux（本地 jar `javap` 实证，逐条标注）、Java 21 |


## 1. 从"独立程序"到"Web 应用"，变的是什么

前两篇的代码是这么跑的：**你手动造 decoder → 手动调 decode → 手动看结果**。在 Web 应用里，这套动作要**自动化**：

```mermaid
sequenceDiagram
    participant C as 客户端
    participant F as 安全过滤器链
    participant D as ReactiveJwtDecoder
    participant S as 业务 Controller
    C->>F: GET /api/me（Authorization: Bearer xxx）
    F->>F: 从 Authorization 头取出 token
    F->>D: decode(token)（02 篇那三步校验）
    alt 校验失败
        D-->>F: 错误
        F-->>C: 401（业务代码根本没被调用）
    else 校验通过
        D-->>F: Jwt
        F->>F: 放进 Reactor Context
        F->>S: 放行请求
        S-->>C: 200 + 身份 JSON
    end
```

| 动作 | 前两篇 | 这一篇 |
|------|--------|--------|
| 造 decoder | 你 `new` | 你写成 `@Bean`，**框架启动时造一次** |
| 从请求里取 token | 你手动传 | 框架从 `Authorization: Bearer xxx` 头里取 |
| 调用校验 | 你调 `decode()` | 框架在**过滤器链**里自动调 |
| 身份放哪 | 你拿返回值 | 框架放进 **Reactor Context** |
| 校验失败 | 你打印 | 框架返回 **401** |

**你要写的**只有两件事：**① 装配 Bean；② 在业务代码里取身份。**

**三个新概念先认识一下**（每个只给一句话，后面用到时再展开）：

| 术语 | 一句话 |
|------|--------|
| **过滤器链**（Filter Chain） | 请求进 Controller 之前按顺序经过的一串处理环节。认证就在其中一环 |
| **Bean** | Spring 容器帮你创建和管理的对象。写成 `@Bean` 的工厂方法，容器启动时调一次 |
| **Reactor Context** | WebFlux 里跨异步链传递数据的方式。**不能用 ThreadLocal**（§5.2 讲为什么） |

**本篇九个实验就是九个 HTTP 场景**，跑完你对"拦截"这件事就有直觉了：

| 方法 | 场景 | 你会看到什么 |
|------|------|------------|
| `test01` | 不带 token 访问受保护接口 | **401**（`anyExchange().authenticated()` 在工作） |
| `test02` | 换 token 接口（无 token 也能访问） | **200** + `access_token`（`permitAll()` 在工作） |
| `test03` | 带 USER token 访问 `/api/me` | **200** + 身份 JSON |
| `test04` | USER token 访问 `/admin/**` | **403**（`hasRole("ADMIN")` 在工作） |
| `test05` | ADMIN token 访问 `/admin/**` | **200** |
| `test06` | token 被改了一个字符 | **401**（验签在工作） |
| `test07` | 别人的密钥签的 token | **401** |
| `test08` | 同一密钥、但 `iss` 不对 | **401**（`JwtIssuerValidator` 在工作） |
| `test09` | 密码错误换 token | **401** |


## 2. 第一步：加依赖

**在 `pom.xml` 里加这一个依赖**（本文不代为修改 pom.xml，请你自己加）：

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
| `spring-security-web` | `SecurityWebFilterChain`（过滤器链本体） |
| `nimbus-jose-jwt` 10.9 | 底层真正做签名/验签的库 |

> **术语前缀**：`starter` = Spring Boot 的"依赖套餐"。加一个坐标，它帮你把一整套相关依赖都拉进来。名字里带 `resource-server` 表示"我是个校验别人 token 的服务"——这是 OAuth 体系里的角色名。


## 3. 第二步：把两个对象装配成 Bean

前两篇你手写的两段代码（造 encoder、造 decoder），现在写成 `@Configuration` 类里的 `@Bean` 方法。

### 3.1 先补配置项

在 01 篇 §2.5 加的那段 `app.jwt.secret` 基础上，**再补三行**（`src/test/resources/application-test26.yaml` 的末尾）：

```yaml
app:
  jwt:
    secret: ${JWT_SECRET}          # ★ 01 篇就有的那行；没有默认值 —— 缺失就启动失败
    issuer: demo-app               # ★ 本步新增：与签发端 iss 一致
    audience: my-api               # ★ 本步新增：与签发端 aud 一致
    access-token-ttl: PT15M        # ★ 本步新增：15 分钟（ISO-8601 的 Duration 写法）
```

**`${JWT_SECRET}` 后面故意不写默认值**——这是 01 篇 §2.3 那条纪律的落地：

> 如果写成 `${JWT_SECRET:my-dev-secret}`，**生产环境忘了配就会静默地用开发密钥跑起来**。带弱密钥静默运行，比启动失败严重得多。

**这条自检真的会拦**——把密钥换成短的（3 字节）再启动，控制台会看到（实测输出，已省略中间的 Bean 依赖链）：

```text
WARN  ... Exception encountered during context initialization - cancelling refresh attempt:
      Factory method 'jwtSecretKey' threw exception with message: 密钥太短：需要 ≥32 字节，实际 3 字节。
ERROR ... Application run failed
...
Caused by: java.lang.IllegalStateException: 密钥太短：需要 ≥32 字节，实际 3 字节。
```

**注意它是"启动失败"而不是"打条日志继续跑"**——这是刻意的：**带弱密钥运行的系统，比启动不起来的系统危险得多。**

### 3.2 配置类

**文件路径**：`src/test/java/test/test26/test/JwtConfig.java`：

```java
package test.test26.test;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

@Configuration
public class JwtConfig {

    /** 密钥：从 Base64 字符串还原成 SecretKey，并强制长度检查 */
    @Bean
    public SecretKeySpec jwtSecretKey(@Value("${app.jwt.secret}") String base64Secret) {
        byte[] keyBytes = Base64.getDecoder().decode(base64Secret);
        if (keyBytes.length < 32) {          // ★ 01 篇 §2.2：宁可启动失败
            throw new IllegalStateException(
                    "密钥太短：需要 ≥32 字节，实际 " + keyBytes.length + " 字节。");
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
    public ReactiveJwtDecoder jwtDecoder(SecretKeySpec key,
            @Value("${app.jwt.issuer}") String issuer,
            @Value("${app.jwt.audience}") String audience) {

        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        // 时间检查：要求 exp 必须存在（02 篇 §4.2）
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);

        // ★ 02 篇 §4.4：setJwtValidator 是覆盖式，所以三组检查必须组合成一个
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                timeValidator,
                new JwtIssuerValidator(issuer),                                   // iss 必须匹配
                new JwtClaimValidator<List<String>>("aud",                        // aud 必须匹配
                        aud -> aud != null && aud.contains(audience)));
        decoder.setJwtValidator(validator);

        return decoder;
    }
}
```

**注意 `jwtSecretKey` 返回的 `SecretKeySpec` 被两个 Bean 共用**——签发和校验必须用**同一把密钥**（01/02 篇反复强调过）。

**为什么把它单独抽成一个 Bean 而不是每处各解析一遍**：密钥的长度检查只做一次，且这两个 Bean 天然保证用同一把钥匙。**如果它们各自解析、各自可能用不同的配置键，就会出现"签发用一个密钥、校验用另一个"这种难查的 bug。**

**这一段的结果在第 7 节验证**：`test07`（别人的密钥签的 token → 401）证明校验端确实用的是配置里那把密钥。


## 4. 第三步：配置安全链

**这一步是这一篇的核心**——它决定"哪些接口要校验、校验失败返回什么"。

**文件路径**：`src/test/java/test/test26/test/SecurityConfig.java`：

```java
package test.test26.test;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.HttpStatusServerEntryPoint;

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(
            ServerHttpSecurity http,
            ReactiveJwtDecoder jwtDecoder) {              // ★ 注入 §3.2 装配的 decoder

        return http
                // ① 哪些路径要什么权限 —— 从宽到窄写，最后一行兜底
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers("/auth/token", "/actuator/health").permitAll()
                        .pathMatchers("/admin/**").hasRole("ADMIN")
                        .anyExchange().authenticated())
                // ② 声明"我是资源服务器，用 JWT 校验"
                //    用我自己的 decoder；再用 RolesConverter 把 claims 里的 roles 翻译成 ROLE_ 权限（§4.3）
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .jwtDecoder(jwtDecoder)
                                .jwtAuthenticationConverter(new RolesConverter())))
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

**这一段由 `test01` / `test04` 验证**：`test01` 证明第 ① 段的 `anyExchange().authenticated()` 拦得住；`test04` 证明第 ② 段的角色转换器确实把 `roles` 翻译成了权限。

### 4.1 授权规则（第 ① 段）

`authorizeExchange` 里写的是"**哪个路径需要什么**"，**从上到下匹配，先匹配到的生效**（`javap` 实证：`AuthorizeExchangeSpec` 继承 `AbstractServerWebExchangeMatcherRegistry`，`pathMatchers` 返回 `Access`，`Access` 上有 `hasRole(String)` / `hasAuthority(String)` / `denyAll()`）：

| 写法 | 含义 | 由哪个实验证明 |
|------|------|--------------|
| `.pathMatchers("/auth/token").permitAll()` | 不校验，谁都能访问 | `test02`（无 token 也拿到 200） |
| `.pathMatchers("/admin/**").hasRole("ADMIN")` | 需要 `ROLE_ADMIN` 权限 | `test04`（403）/ `test05`（200） |
| `.anyExchange().authenticated()` | **兜底**：其余全部需要登录 | `test01`（401）/ `test03`（200） |

**三个必须注意的点**：

**一、`/auth/token` 必须放行。** 这是"换取 token"的接口——**调用它的时候用户还没有 token**。忘了放行会导致"要 token 才能换 token"的死锁。

**二、`anyExchange().authenticated()` 必须在最后。** 它是兜底规则，放前面会把后面的规则全部吃掉。**这也是"安全默认"**：没显式放行的路径，一律要求认证——**宁可多要认证，不可漏掉。**

**三、`hasRole("ADMIN")` 匹配的是 `ROLE_ADMIN`。** 这是 Spring Security 的约定——**角色必须从 claims 里翻译过来才会有**，翻译器就是第 ② 段那行 `RolesConverter`（§4.3 细讲，这个坑漏了就是"配了权限却一直 403"）。

### 4.2 声明资源服务器（第 ② 段）

`.oauth2ResourceServer(oauth2 -> oauth2.jwt(...))` 这一段干了三件事：

1. **在过滤器链里加一个环节**：从请求的 `Authorization: Bearer xxx` 头里取出 token
2. **调用你的 decoder 校验它**
3. **校验通过后，把身份放进 Reactor Context**

**`.jwtDecoder(jwtDecoder)` 必须写**（`javap` 实证：`OAuth2ResourceServerSpec.JwtSpec` 上有 `jwtDecoder(ReactiveJwtDecoder)` / `jwkSetUri(String)` / `publicKey(RSAPublicKey)` / `authenticationManager(...)`）：

> **如果不写这一行，Spring Security 会自己找一个 decoder**（基于配置属性 `spring.security.oauth2.resourceserver.jwt.*`）。**两者混用的症状是"我明明配了自定义 decoder 却不生效"**——因为你配的那个根本没被用上。

**`.jwtAuthenticationConverter(new RolesConverter())` 决定"身份里带什么权限"**（`javap` 实证：`JwtSpec.jwtAuthenticationConverter(Converter<Jwt, ? extends Mono<? extends AbstractAuthenticationToken>>)`）：不写它，框架只把 `scope` / `scp` claims 变成权限——**你 claims 里的 `roles` 一个都不会生效**，`hasRole("ADMIN")` 永远 403。

### 4.3 角色从哪来：`RolesConverter` 与 `ROLE_` 前缀

**`hasRole("ADMIN")` 要的权限叫什么名字？** 必须有个地方把 claims 里的角色翻译成 Spring Security 认识的形式。

**文件路径**：`src/test/java/test/test26/test/RolesConverter.java`：

```java
package test.test26.test;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import reactor.core.publisher.Mono;

import java.util.List;

public class RolesConverter implements Converter<Jwt, Mono<AbstractAuthenticationToken>> {

    @Override
    public Mono<AbstractAuthenticationToken> convert(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");          // 从 claims 读
        List<GrantedAuthority> authorities = (roles == null ? List.<String>of() : roles)
                .stream()
                .map(r -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + r))   // ★ 前缀见下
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

**混淆的症状**：**权限明明配了却一直 403**。看到 403 且确认 token 里确实有角色时，第一个要查的就是这个前缀。**本节的 `test04` / `test05` 就是这一对的对照实验**——把 `"ROLE_" + r` 改成 `r`，两个实验会**双双变成 403**。

**`JwtAuthenticationToken` 的构造器**（`javap` 实证）：`(Jwt, Collection<? extends GrantedAuthority>, String name)`——第三个参数是身份的名字（通常用 `sub`）。

### 4.4 401 与 403：必须分清楚

**这两个状态码语义完全不同，混用会让客户端无法正确处理**：

| 状态码 | 含义 | 客户端应该做什么 | 哪个实验 |
|--------|------|-----------------|---------|
| **401 Unauthorized** | **未认证**——没带 token、token 过期、签名不对 | 重新登录 / 刷新 token | `test01` / `test06` / `test07` / `test08` |
| **403 Forbidden** | **已认证但没权限**——token 有效，但角色不够 | 提示"无权限"；**重登录没用** | `test04` |

**默认行为其实是对的**（401 和 403 框架分得清），第 ③ 段的 `HttpStatusServerEntryPoint` 是**显式写出来**，让这个决定出现在你的配置里（可读、可改），而不是靠框架默认值。

**三种归宿画成一张图**（本篇九个实验全落在这三条边上）：

```mermaid
flowchart TB
    R["请求到达受保护接口"] --> AUTH{"token 校验通过了吗？<br/>（签名 / 有效期 / iss / aud）"}
    AUTH -->|"没带 token / 校验失败"| E401["401 Unauthorized<br/>客户端应重新登录或刷新 token<br/>（test01 / test06 / test07 / test08）"]
    AUTH -->|"通过"| ROLE{"角色够吗？<br/>（hasRole / hasAuthority）"}
    ROLE -->|"不够"| E403["403 Forbidden<br/>重新登录没有用<br/>（test04）"]
    ROLE -->|"够"| OK["200<br/>Controller 被调用<br/>（test03 / test05）"]

    style E401 fill:#ffcdd2
    style E403 fill:#ffe0b2
    style OK fill:#c8e6c9
```

**一个常见错误**：把所有失败都返回 401。后果是客户端在"权限不足"时反复重新登录，**重新登录当然也没用**，用户被卡在一个反复失败的循环里。

> **术语前缀**：`authenticationEntryPoint`（认证入口点）= "发现未认证时该怎么响应"的组件。名字里的 entry point 指"进入受保护资源前的关口"。（`javap` 实证：`HttpStatusServerEntryPoint(HttpStatus)` 实现 `ServerAuthenticationEntryPoint`，只有 `commence(exchange, ex)` 一个方法。）

### 4.5 关于 CSRF（第 ④ 段）

`csrf(ServerHttpSecurity.CsrfSpec::disable)` 关闭了 CSRF 防护。

**为什么可以关**：JWT 放在 `Authorization` 头里，**浏览器不会自动携带它**（不像 cookie）。CSRF 攻击的原理是"诱骗浏览器自动带上 cookie"，**没有 cookie 就没有 CSRF 攻击面**。

**什么时候绝对不能关**：

> **如果你的应用同时用 cookie 存 token，或者同时支持浏览器表单登录，这行必须删掉。** 关掉就是引入 CSRF 漏洞。

**判断办法**：**我的认证凭证是靠浏览器自动携带的吗？** 是 → 不能关；不是（靠 JS 显式加请求头）→ 可以关。


## 5. 第四步：在业务代码里取身份

接口保护好了，现在业务代码要拿"当前是谁"。

### 5.1 取身份与身份对象

**文件路径**：`src/test/java/test/test26/test/CurrentUserService.java`：

```java
package test.test26.test;

import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class CurrentUserService {

    /** 取当前请求的用户身份 */
    public Mono<UserIdentity> current() {
        return ReactiveSecurityContextHolder.getContext()        // ★ javap 实证：Mono<SecurityContext>
                .map(ctx -> ctx.getAuthentication())
                .map(auth -> (Jwt) auth.getPrincipal())          // 主体就是一个 Jwt（02 篇 §5.1 读过它）
                .map(UserIdentity::from);                        // 翻译成业务对象
    }
}
```

**`getPrincipal()` 返回的就是你签发的那条 `Jwt` 对象**——所以 02 篇 §5.1 那些 `getSubject()` / `getClaimAsString()` 都能直接用。

配套的 `UserIdentity`（**文件路径** `src/test/java/test/test26/test/UserIdentity.java`，02 篇 §5.2 原样搬过来）：

```java
package test.test26.test;

import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public record UserIdentity(String userId, String tenantId, Set<String> roles, Instant expiresAt) {

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    public static UserIdentity from(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        return new UserIdentity(
                jwt.getSubject(),
                jwt.getClaimAsString("tenantId"),
                roles == null ? Set.of() : Set.copyOf(roles),
                jwt.getExpiresAt());
    }
}
```

> **它为什么自己一个文件**：`UserIdentity` 要被 `CurrentUserService` 和 `ProfileController` 两个类使用，而 **Java 规定一个 `.java` 文件最多只能有一个 `public` 顶层类型，且文件名必须与它逐字同名**。把它塞进 `CurrentUserService.java` 里当第二个 public 类型，**编译直接报错**。凡是"要被别的类看见"的类型，一律一个文件一个。

**这一段由 `test03` 验证**：`GET /api/me` 返回的 JSON 就是 `UserIdentity` 序列化出来的。

### 5.2 为什么不能用 ThreadLocal（WebFlux 铁律）

如果你有 Servlet 背景，可能会想用 `SecurityContextHolder.getContext()`（不带 Reactive）。**在 WebFlux 里这是错的**。

| | Servlet（Tomcat） | WebFlux |
|---|---|---|
| 线程模型 | **一个请求一个线程** | **少量线程调度所有请求** |
| 上下文存哪 | `ThreadLocal`（线程私有） | **Reactor Context**（沿数据流传播） |
| 为什么 | 请求全程在同一线程，ThreadLocal 够用 | 请求会在不同线程间流转，**ThreadLocal 会丢** |

**关键差异**：WebFlux 里一个请求的处理过程**可能在多个线程上执行**（比如切到 `boundedElastic` 做阻塞操作）。**线程变了，ThreadLocal 就丢了。**

**而 Reactor Context 是"沿数据流传播"的**——不管中间切到哪个线程，只要还在同一条 `Mono`/`Flux` 链上就能取到。**这是它存在的唯一理由。**


## 6. 第五步：完整闭环（签发接口 + 受保护接口）

现在把签发端也接进来。

### 6.1 签发服务

**文件路径**：`src/test/java/test/test26/test/JwtIssuer.java`：

```java
package test.test26.test;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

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

| 签发端写的 | 校验端检查的 | 不一致的后果 | 哪个实验证明 |
|-----------|------------|------------|------------|
| `.issuer("demo-app")` | `new JwtIssuerValidator("demo-app")` | 全部 token 校验失败 | `test08`（401） |
| `.audience(List.of("my-api"))` | `aud.contains("my-api")` | 全部 token 校验失败 | 同理 |
| `.claim("roles", ...)` | `getClaimAsStringList("roles")` | 读不到角色，全部 403 | `test04` |

**经验：把这三个字符串提取成配置项**（本文的 `app.jwt.issuer` / `app.jwt.audience` 就是这么做的），**让它们只有一个来源**。

### 6.2 换取 token 的接口

**文件路径**：`src/test/java/test/test26/test/TokenController.java`：

```java
package test.test26.test;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Instant;

@RestController
@RequestMapping("/auth/token")
public class TokenController {

    private final JwtIssuer issuer;
    private final CredentialAuthenticator authenticator;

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
                            issued.expiresAt().getEpochSecond() - Instant.now().getEpochSecond()));
                })
                // ③ 认证失败统一返回 401，不区分"用户不存在"和"密码错误"
                .defaultIfEmpty(ResponseEntity.status(401).build());
    }

    public record TokenRequest(String username, String password) {}
    public record TokenResponse(String access_token, String token_type, long expires_in) {}
}
```

配套的 `CredentialAuthenticator`（**文件路径** `src/test/java/test/test26/test/CredentialAuthenticator.java`，真实项目里这里是查库/调 SSO，**本系列不展开**）：

```java
package test.test26.test;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

@Component
public class CredentialAuthenticator {

    /** 学习态：两个写死的账号。真实项目里这里是查库 + 密码哈希比对 */
    public Mono<Principal> authenticate(String username, String password) {
        if ("zhangsan".equals(username) && "correct-password".equals(password)) {
            return Mono.just(new Principal("1001", List.of("USER")));
        }
        if ("admin".equals(username) && "correct-password".equals(password)) {
            return Mono.just(new Principal("9001", List.of("ADMIN")));
        }
        return Mono.empty();       // ★ 空 = 认证失败，由 Controller 转成 401
    }

    public record Principal(String userId, List<String> roles) {}
}
```

**三个设计点**：

1. **先认证、后签发，顺序不可颠倒**——把 `issue()` 写在 `authenticate()` 前面是灾难性错误。
2. **401 的错误信息要模糊**——区分"用户不存在"和"密码错误"会泄露账号是否存在（**用户名枚举攻击**）。
3. **响应体字段名用 `access_token` / `token_type`（下划线）**——这是 OAuth 2.0 的通用约定，客户端库能直接解析。

### 6.3 两个被保护的接口

**文件路径**：`src/test/java/test/test26/test/ProfileController.java`：

```java
package test.test26.test;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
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

**文件路径**：`src/test/java/test/test26/test/AdminController.java`：

```java
package test.test26.test;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/admin")
public class AdminController {

    /** 需要 ADMIN 角色 —— SecurityConfig 的 hasRole("ADMIN") 保护它 */
    @GetMapping("/ping")
    public Mono<String> ping() {
        return Mono.just("admin-ok");
    }
}
```

**注意这两个 Controller 里没有任何"校验 token"的代码**——那是过滤器链的事。**业务代码只关心"当前是谁"。** 这就是把认证做成基础设施的好处。

### 6.4 到这一步，文件全貌

**每一行都标了"它在这篇里干什么"**（照着核对，别漏文件）：

```text
src/test/java/test/test26/
├── ApplicationTest26.java            # 启动类（01 篇就有；@SpringBootApplication，组件扫描覆盖下面的包）
└── test/                             # 本篇全部代码都放这里（不碰 src/main）
    ├── JwtConfig.java                # §3.2  密钥 / JwtEncoder / ReactiveJwtDecoder 三个 Bean
    ├── SecurityConfig.java           # §4    安全链：谁要认证、失败返回什么
    ├── RolesConverter.java           # §4.3  claims 的 roles → ROLE_ 权限
    ├── UserIdentity.java             # §5.1  领域身份对象（02 篇 §5.2 原样搬来）
    ├── CurrentUserService.java       # §5.1  业务代码取当前身份
    ├── JwtIssuer.java                # §6.1  签发端唯一出口
    ├── CredentialAuthenticator.java  # §6.2  账号密码校验（学习态写死两个账号）
    ├── TokenController.java          # §6.2  POST /auth/token（permitAll）
    ├── ProfileController.java        # §6.3  GET  /api/me（需认证）
    ├── AdminController.java          # §6.3  GET  /admin/ping（需 ADMIN 角色）
    └── Test03.java                   # §7    本篇的测试类：九个 @Test
```

> **为什么这些类放在 `test` 包下而不是 `src/main`**：本系列是**学习态**——不碰你的生产源码，所有验证代码自成一体。`ApplicationTest26` 上的 `@SpringBootApplication` 在 `test.test26` 包，**组件扫描半径覆盖 `test.test26.test`**，所以这些 `@Configuration` / `@RestController` / `@Service` 都会被自动装配。


## 7. 验证：九个实验走完全程

**验证一律看真实 HTTP 响应**——只不过这次的"客户端"是 `WebTestClient`（仍是 JUnit）。

### 7.1 测试类骨架

**文件路径**：`src/test/java/test/test26/test/Test03.java`：

```java
package test.test26.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;

import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)   // ★ 真起一个 HTTP 服务
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test03 {

    private final WebTestClient client;
    private final String secretBase64;

    // ★ RANDOM_PORT = 随机端口启动真实服务；@Value("${local.server.port}") 是它启动后回填的实际端口
    public Test03(@Value("${local.server.port}") int port,
                  @Value("${app.jwt.secret}") String secretBase64) {
        this.client = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .build();
        this.secretBase64 = secretBase64;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String JSON = "application/json";

    // …… 九个 @Test 方法见下 …… 
}
```

**三个关键点**：

| 点 | 说明 |
|----|------|
| `webEnvironment = RANDOM_PORT` | **真的起一个 Netty 服务**（随机端口，避免和 8081 撞）。**只有这样过滤器链才真实生效** |
| `@Value("${local.server.port}")` | 服务起来后 Spring 会把实际端口回填到这个属性里，用它拼 baseUrl |
| `WebTestClient.bindToServer()` | 走**真实 HTTP**（不是 mock），所以状态码、头、body 都是真的 |

> **`WebTestClient` 的 API 提醒**：取响应用的是 `.exchange()`（`javap` 实证：`RequestHeadersSpec.exchange()` 返回 `ResponseSpec`），再 `.expectBody(String.class).consumeWith(...)` 拿到状态码和响应体。

**两个共用小工具**（也放在 `Test03` 里）：

```java
    /** 打印状态码和响应体 —— 本篇每个实验都用它 */
    private void printResult(String label, WebTestClient.ResponseSpec spec) {
        spec.expectBody(String.class).consumeWith(res -> {
            System.out.println(label);
            System.out.println("  状态码 = " + res.getStatus().value() + " " + res.getStatus());
            System.out.println("  响应体 = " + res.getResponseBody());
        });
    }

    /** 换 token 并取出 access_token —— 后面几个实验都要先用它拿一张"入场券" */
    private String fetchToken(String user, String pwd) {
        String[] holder = new String[1];
        client.post().uri("/auth/token")
                .header("Content-Type", JSON)
                .bodyValue("{\"username\":\"" + user + "\",\"password\":\"" + pwd + "\"}")
                .exchange()
                .expectBody(String.class)
                .consumeWith(res -> holder[0] = res.getResponseBody());
        try {
            return MAPPER.readTree(holder[0]).get("access_token").asText();
        } catch (Exception e) {
            throw new IllegalStateException("换 token 失败：" + holder[0], e);
        }
    }
```

### 7.2 `test01`：不带 token → 401

```java
    @Test
    void test01() {
        printResult("GET /api/me（未带 token）",
                client.get().uri("/api/me").exchange());
    }
```

**跑 `test01`，你会看到**（实测输出）：

```text
GET /api/me（未带 token）
  状态码 = 401 401 UNAUTHORIZED
  响应体 = null
```

**这一步证明了 `anyExchange().authenticated()` 在工作**——你不带凭证，请求**在过滤器链就被拦下，业务代码 `ProfileController.me()` 根本没被调用**（所以响应体是空的）。

### 7.3 `test02`：换 token（无 token 也能访问）

```java
    @Test
    void test02() {
        printResult("POST /auth/token（无 token 也能换 token）",
                client.post().uri("/auth/token")
                        .header("Content-Type", JSON)
                        .bodyValue("{\"username\":\"zhangsan\",\"password\":\"correct-password\"}")
                        .exchange());
    }
```

**跑 `test02`，你会看到**（实测输出）：

```text
POST /auth/token（无 token 也能换 token）
  状态码 = 200 200 OK
  响应体 = {"access_token":"eyJraWQiOiJYT0JFZndLWnpaZ3ppV2ZxN3laemhFS05RZmloQk1pb0N6UmJObXFVSDBZIiwidHlwIjoiSldUIiwiYWxnIjoiSFMyNTYifQ.eyJzdWIiOiIxMDAxIiwiYXVkIjoibXktYXBpIiwicm9sZXMiOlsiVVNFUiJdLCJpc3MiOiJkZW1vLWFwcCIsImV4cCI6MTc5MTAzMzcxNiwiaWF0IjoxNzkxMDMyODE2LCJqdGkiOiJiNmEyMzg3ZS0yMTgzLTQ1ODgtODA3YS1iNTE1MzkzN2U2NzYifQ.-OpTWdl-9yJgYk-NPIqm737Ji7kymotZs8L61Tik56g","token_type":"Bearer","expires_in":900}
```

**注意这个请求没带 `Authorization` 头，却拿到了 200**——这证明 `/auth/token` 在 `permitAll()` 里。**如果忘了放行，这里会是 401**，然后就变成"要 token 才能换 token"的死锁。

**响应体里的 `expires_in: 900`** = 15 分钟（我们的 `access-token-ttl: PT15M`），单位是秒——**OAuth 2.0 的通用约定，客户端库直接读这个字段决定什么时候刷新**。

### 7.4 `test03`：带 USER token → 200 + 身份

```java
    @Test
    void test03() {
        String token = fetchToken("zhangsan", "correct-password");
        printResult("GET /api/me（带 USER token）",
                client.get().uri("/api/me")
                        .header("Authorization", "Bearer " + token)
                        .exchange());
    }
```

**跑 `test03`，你会看到**（实测输出）：

```text
GET /api/me（带 USER token）
  状态码 = 200 200 OK
  响应体 = {"userId":"1001","tenantId":null,"roles":["USER"],"expiresAt":"2026-10-03T13:21:56Z"}
```

**这是整条链路跑通的证据**：签发 → 过滤器链取出 token → decoder 校验 → 身份进 Reactor Context → `CurrentUserService.current()` 取出来 → `UserIdentity.from()` 翻译 → 序列化成 JSON。

**`tenantId: null` 是 02 篇 §5.2 那个翻译层设计的直接体现**——claims 里没有这个字段，`getClaimAsString` 返回 `null`，原样进了响应。

### 7.5 `test04` / `test05`：403 与 200 的对照（`ROLE_` 前缀的实证）

这两步必须一起看。**先看 USER 打 `ADMIN` 接口**：

```java
    @Test
    void test04() {
        String token = fetchToken("zhangsan", "correct-password");   // zhangsan 的 roles = [USER]
        printResult("GET /admin/ping（USER token，权限不足）",
                client.get().uri("/admin/ping")
                        .header("Authorization", "Bearer " + token)
                        .exchange());
    }
```

**跑 `test04`，你会看到**（实测输出）：

```text
GET /admin/ping（USER token，权限不足）
  状态码 = 403 403 FORBIDDEN
  响应体 = null
```

**再看 ADMIN 打同一个接口**：

```java
    @Test
    void test05() {
        String token = fetchToken("admin", "correct-password");      // admin 的 roles = [ADMIN]
        printResult("GET /admin/ping（ADMIN token）",
                client.get().uri("/admin/ping")
                        .header("Authorization", "Bearer " + token)
                        .exchange());
    }
```

**跑 `test05`，你会看到**（实测输出）：

```text
GET /admin/ping（ADMIN token）
  状态码 = 200 200 OK
  响应体 = admin-ok
```

**为什么是 403 而不是 401**：`test04` 里 token **是有效的**（签名对、没过期、`iss`/`aud` 都对），所以身份认证**通过了**；只是权限不够。**401 = "你是谁我不知道"，403 = "我知道你是谁，但你不能干这个"**。

**这两个实验也是 `ROLE_` 前缀的实证**：`zhangsan` 的 claims 里 `roles = ["USER"]`，`RolesConverter` 把它变成 `ROLE_USER` 这个 authority，`hasRole("ADMIN")` 要的是 `ROLE_ADMIN`——不匹配，403。`admin` 的 `roles = ["ADMIN"]` 变成 `ROLE_ADMIN`——匹配，200。**如果把 `RolesConverter` 里的 `"ROLE_" + r` 去掉，这两个实验会双双变成 403**，这就是"权限明明配了却一直 403"的经典原因。

### 7.6 `test06` / `test07`：两种伪造都被拦

**实验六：改一个字符**——把 02 篇 §3.3 手做过的实验，交给框架自动做：

```java
    @Test
    void test06() {
        String token = fetchToken("zhangsan", "correct-password");
        // ★ 把最后一个字符换掉 —— 模拟攻击者篡改
        String tampered = token.substring(0, token.length() - 1)
                + (token.endsWith("A") ? "B" : "A");
        printResult("GET /api/me（token 被改了一个字符）",
                client.get().uri("/api/me")
                        .header("Authorization", "Bearer " + tampered)
                        .exchange());
    }
```

**跑 `test06`，你会看到**（实测输出）：

```text
GET /api/me（token 被改了一个字符）
  状态码 = 401 401 UNAUTHORIZED
  响应体 = null
```

**实验七：别人的密钥签的 token**——先造一条用**另一把密钥**签出来的、格式完全合法的 token：

```java
    @Test
    void test07() {
        // ★ 用"另一把密钥"签一条：格式合法、iss/aud 都对，就是签名不对
        String forked = signWithKey(Base64.getEncoder().encodeToString(
                "ffffffffffffffffffffffffffffffff".getBytes()), "demo-app", "my-api");
        printResult("GET /api/me（别人的密钥签的 token）",
                client.get().uri("/api/me")
                        .header("Authorization", "Bearer " + forked)
                        .exchange());
    }

    /** 造一条"格式完全合法但不是我们签的"token，用来做反面实验 */
    private String signWithKey(String secret, String issuer, String audience) {
        SecretKeySpec key = new SecretKeySpec(Base64.getDecoder().decode(secret), "HmacSHA256");
        JwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        Instant now = Instant.now();
        return encoder.encode(JwtEncoderParameters.from(JwtClaimsSet.builder()
                .issuer(issuer).subject("1001").audience(List.of(audience))
                .issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(15)))
                .id(UUID.randomUUID().toString()).claim("roles", List.of("USER")).build())).getTokenValue();
    }
```

**跑 `test07`，你会看到**（实测输出）：

```text
GET /api/me（别人的密钥签的 token）
  状态码 = 401 401 UNAUTHORIZED
  响应体 = null
```

**这两条合起来就是"验签"在真实服务里的样子**——攻击者**能造出一条形状完全正确的 token**（§00 篇 §4 讲过：他能造形状），但**造不出能被接受的签名**。两条都是 401 而不是 403，因为**卡在认证层，跟权限无关**。

### 7.7 `test08`：`iss` 不对 → 401（签发端/校验端必须对齐）

```java
    @Test
    void test08() {
        // ★ 用"我们自己的密钥"，但 iss 写成别人 —— 这是"共享密钥"场景下最典型的攻击
        String wrongIss = signWithKey(secretBase64, "someone-else", "my-api");
        printResult("GET /api/me（同一密钥、iss=someone-else）",
                client.get().uri("/api/me")
                        .header("Authorization", "Bearer " + wrongIss)
                        .exchange());
    }
```

**跑 `test08`，你会看到**（实测输出）：

```text
GET /api/me（同一密钥、iss=someone-else）
  状态码 = 401 401 UNAUTHORIZED
  响应体 = null
```

**这条 token 的签名是完全正确的**（用的就是我们自己的密钥），**光是 `iss` 不对就被拦住了**——这就是 02 篇 §4.1 那个"测试环境 token 打进生产环境"漏洞的堵法。

**反过来说**：如果 `test03`（正常 token）也 401 了，**第一个要查的就是签发端和校验端的 `iss` / `aud` 字符串是否字面一致**——它们来自 `app.jwt.issuer` / `app.jwt.audience`，只有一个来源，改了这边那边就跟着变。

### 7.8 `test09`：密码错误 → 401

```java
    @Test
    void test09() {
        printResult("POST /auth/token（密码错误）",
                client.post().uri("/auth/token")
                        .header("Content-Type", JSON)
                        .bodyValue("{\"username\":\"zhangsan\",\"password\":\"wrong\"}")
                        .exchange());
    }
```

**跑 `test09`，你会看到**（实测输出）：

```text
POST /auth/token（密码错误）
  状态码 = 401 401 UNAUTHORIZED
  响应体 = null
```

> **这个 401 和 §7.2 的 401 是两回事**：`test01` 的 401 是**安全链**发的（凭证不够），`test09` 的 401 是**你的 Controller** 发的（账号密码不对）。**对外表现一致是好事**——攻击者分不清"你没带 token"还是"密码错了"。

### 7.9 结果对照表

| 实验 | 请求 | 状态码 | 说明 |
|------|------|--------|------|
| `test01` | 无 token → `/api/me` | **401** | 兜底规则要求认证 |
| `test02` | 无 token → `/auth/token` | **200** | `permitAll()` 放行 |
| `test03` | USER token → `/api/me` | **200** | 认证通过 + 取到身份 |
| `test04` | USER token → `/admin/ping` | **403** | 认证通过、权限不足 |
| `test05` | ADMIN token → `/admin/ping` | **200** | 权限匹配 |
| `test06` | 篡改 token → `/api/me` | **401** | 验签失败 |
| `test07` | 别的密钥签的 → `/api/me` | **401** | 验签失败 |
| `test08` | `iss` 不对 → `/api/me` | **401** | 内容校验失败 |
| `test09` | 密码错误 → `/auth/token` | **401** | 你的 Controller 返回的 |

### 7.10 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 启动失败，提示"密钥太短" | `JWT_SECRET` 环境变量没设，或生成的密钥不足 32 字节（01 篇 §2.2） |
| 全部接口 401，拿到 token 也一样 | 签发端和校验端的 `iss` / `aud` **字符串不一致**（§6.1 那张表）；先单独跑 `test08` 对照 |
| **该 200 的也 403** | `ROLE_` 前缀问题（§4.3）——`RolesConverter` 里的 `"ROLE_" + r` 是不是漏了 |
| 该 403 的地方返回 401 | 401/403 混用——检查 `authenticationEntryPoint` 与 `hasRole` 配置 |
| 所有请求都被 401，连 `/auth/token` 也是 | `permitAll()` 那行的路径写错了（注意 `pathMatchers` 是**先匹配先赢**，它必须写在 `anyExchange()` 前面） |
| 响应 401 但**没有 `WWW-Authenticate` 头** | 正常现象：`HttpStatusServerEntryPoint` 只写状态码（实测：该头为 `null`）。需要该头就换成 `BearerTokenServerAuthenticationEntryPoint` |


## 8. 这一篇的边界（适用 / 不适用）

**适用**：

- 单服务或少量服务、**自己签发自己校验**的 JWT 闭环（本篇的形态）。
- 对称密钥（HMAC）；换成 RSA/EC 只需把 `withSecretKey` 换成 `withPublicKey` / `withJwkSetUri`，安全链的写法**一模一样**。
- 作为**学习态**理解过滤器链 / 401 / 403 / Reactor Context——本篇的每一条规则都用真实响应验证过。

**不适用 / 需要另作处理**：

| 场景 | 为什么本篇的写法不够 | 去看 |
|------|-------------------|------|
| token 不是你签的，是企业 IdP 签的 | 需要 `jwk-set-uri` 拉公钥、校验 IdP 的 `iss`、把 `scope`/`groups` 映射成权限 | [附录 26/06-企业IdP集成与JWKS] |
| 需要主动作废某条 token | JWT 发出去就收不回来，要引入 `jti` 黑名单 / 密钥轮换 | [附录 26/05-进阶专题：密钥轮换与吊销] |
| 多租户 / 跨服务传 token | `aud` 要做成多值、`sub` 之外还要带 `tenantId` | [附录 26/07-多租户与跨服务令牌传递] |
| 生产部署（密钥进 KMS、多实例、滚动轮换） | 本篇把密钥放在环境变量里只适合学习与单机 | [附录 26/08-生产部署：KMS、k8s与多实例] |

**三个容易踩的反模式**（本篇的配置里已经避开了，列出来提醒）：

1. **把 `permitAll()` 写成 `/**`**——"先跑通再说"然后忘了改，等于整站不设防。
2. **用 `hasAuthority("ADMIN")` 配 `RolesConverter` 里加了 `ROLE_` 的权限**——两边都得改，改一边就是全 403。
3. **`csrf().disable()` 之后又加了 cookie 登录**——关 CSRF 的前提是"凭证不经浏览器自动携带"（§4.5）。


## 9. 我们走到了哪

**这一篇你学到了**（每条都有对应的实验）：

| 概念 | 一句话 | 哪个实验 |
|------|--------|---------|
| **Bean 装配** | 前两篇手动 `new` 的对象，现在写成 `@Bean`，框架启动时造一次 | §3.2 |
| **启动即自检** | 密钥 <32 字节 → **启动失败**，不带弱密钥静默运行 | §3.1 |
| **过滤器链** | 请求进 Controller 前的处理环节串；认证就在其中一环 | `test01` |
| **`oauth2ResourceServer`** | 声明"我是资源服务器"+ JWT 校验机制；从 `Authorization` 头自动取 token | §4.2 |
| **必须显式 `jwtDecoder(...)`** | 不写的话框架自己找一个，你的那个不生效 | §4.2 |
| **`authorizeExchange` 顺序** | 从上到下匹配，`anyExchange()` 必须放最后 | §4.1 |
| **`/auth/token` 要放行** | 换 token 时用户还没 token，不放行就是死锁 | `test02` |
| **401 vs 403** | 401 = 未认证（重登录）；403 = 已认证无权限（重登录没用） | `test04` / `test05` |
| **CSRF 何时能关** | 靠 `Authorization` 头（不经 cookie）可关；用 cookie 存 token 则绝不能关 | §4.5 |
| **Reactor Context** | WebFlux 取身份的唯一方式；**不能用 ThreadLocal**——请求会跨线程 | §5.2 |
| **`ROLE_` 前缀** | `hasRole("ADMIN")` 匹配 `ROLE_ADMIN`；混淆的症状是"配了权限却 403" | `test04` / `test05` |
| **签发/校验字段必须一致** | `iss` / `aud` / 自定义字段名三处要对齐，建议提取成配置项 | `test08` |
| **签发端顺序** | 先认证、后签发，不可颠倒；401 信息要模糊防账号枚举 | §6.2 |

**一句话记住这一篇**：

> **业务代码里没有一行"校验 token"。** 认证是过滤器链的事，业务代码只问"当前是谁"——这就是把认证做成基础设施的价值。

### 五个确认问题

不看上文，试着回答（答不上来就翻回对应小节）：

1. 为什么 `/auth/token` 必须放在 `permitAll()` 里？忘了会怎样？（§4.1 / `test02`）
2. `hasRole("ADMIN")` 和 `hasAuthority("ADMIN")` 有什么区别？配错会有什么症状？（§4.3 / `test04` / `test05`）
3. WebFlux 为什么不能用 `ThreadLocal` 存身份？Reactor Context 凭什么能替代它？（§5.2）
4. 拿到 token 后所有接口都 401，最可能是什么问题？怎么排查？（§7.10）
5. `test04` 得到 403 而 `test01` 得到 401——这两个状态码对客户端意味着完全不同的动作，分别是什么？（§4.4）

**下一篇**：[04-在 Spring AI 里怎么用](04-在SpringAI里怎么用.md) — Agent 系统里的四条令牌链路：用户进 Agent、Agent 调 LLM、Agent 调 MCP 工具、Agent 调内部服务。


> **想深入？→ [附录 26/06-企业IdP集成与JWKS]**：企业已有 IdP（Keycloak / Entra ID）时，token 不是你签的而是 IdP 签的——那篇讲怎么接、claims 怎么映射成企业权限、身份怎么传到工具调用点。
> **遇到阻塞？→ [教程 01-WebFlux与响应式编程/01-Reactor核心]**：Reactor Context 的传播机制——理解"为什么禁 ThreadLocal"的底层依据。
