# 教程 08-SpringSecurity工程：Spring Security 工程 — 04-凭证：JWT从哪来、怎么验

> **定位**：00-03 篇讲的都是"**谁能进来**"。而那四篇里，我们一直用 HTTP Basic（`Authorization: Basic ...` 头传账号密码）——**这只是为了好测，不是真实做法**。真实系统不会让客户端每个请求都传密码。
>
> 这一篇解决那个被跳过的根基问题：**身份凭证到底是什么、怎么签发、怎么校验**。正文以 **JWT** 为主线（当下最主流的无状态令牌），从"为什么不能每次都传密码"讲起，到三段结构、签发、三层校验，最后接回 Security 形成完整闭环。
>
> **前置**：[01](00-Spring Security 是什么.md) ~ [04](03-自定义鉴权：access()与鉴权管理器.md)。**本篇开始不再用 HTTP Basic**。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 点 `@Test` 左侧绿三角；或 `mvn test -Dtest='test.test26.test.Test05#test01'` |
> | **看输出** | token 长什么样、验签结果、状态码。**每一步都给预期输出** |
> | **API 口径** | Spring Security 7.1.0（`spring-security-oauth2-jose`）+ nimbus-jose-jwt + Java 21（本地 jar `javap` 实证） |
> | **本篇实验数** | 10 个 `@Test` |
> | **专注时长** | 约 30 分钟 |
>
> **本篇五步 —— "签发"是其中的第二步，别只看到校验**：
>
> | 步 | 在哪 | 这一步做什么 | 做完能看到什么 |
> |----|------|-------------|--------------|
> | ① 造密钥 | §2 | 生成 HMAC 密钥，放进环境变量 | 启动自检打印密钥长度 |
> | ② **签发 token** | **§3** | **装配 `JwtEncoder`，写 `JwtIssuer`** | **一条三段式的 token 字符串** |
> | ③ 校验 token | §4 | 配 `ReactiveJwtDecoder` + 校验器链 | 过期 / 篡改的 token 被拒 |
> | ④ 接进 Security | §5 | 声明资源服务器 + claims → 角色 | 带 token 取到身份 |
> | ⑤ 闭环实验 | §6 | 换 token 的接口 + 受保护接口 | 十个 `@Test` 的状态码 |


## 1. 问题：登录之后，怎么让服务器记住"还是你"

### 1.1 先看一个绕不过去的技术事实

你登录了某个网站，然后点"我的订单"。**这个新请求和刚才那个登录请求，在服务器眼里是完全独立的两件事。**

HTTP 协议**是无记忆的**——它不会自动知道"这个请求来自刚才登录的那个人"。

那服务器怎么知道"还是你"？**它必须让你在每次请求里都带上一点东西，证明"我已经登录过了"。**

这个东西就叫**凭证**（credential）——**证明身份的证据**。

### 1.2 三条路，两条都不通

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    Q["怎么让服务器记住我？"] --> A["方案一：每次都传账号密码"]
    Q --> B["方案二：服务器记住（session）"]
    Q --> C["方案三：发一张带签名的凭证（token）"]

    A --> A1["❌ 每次请求都暴露密码<br/>代理/日志里全是明文密码"]
    B --> B1["可行，但有代价<br/>服务器要存状态<br/>多实例要共享存储"]
    C --> C1["✅ 服务器不存状态<br/>凭证自带信息 + 签名防篡改"]

    style A1 fill:#ffcdd2
    style B1 fill:#fff9c4
    style C1 fill:#c8e6c9
```

**方案一（每次传密码）**：**绝对不能做**。密码会在每次请求里传输，任何一个中间环节（代理、日志、客户端缓存）泄露就意味着密码泄露。

**方案二（session）**：可行，是传统做法。服务器存"谁登录了"，给客户端一个 session id。**代价是服务器要有状态**——多实例部署时要么共享 session 存储（引入 Redis 依赖），要么做会话粘滞（运维复杂）。

**方案三（token）**：**服务器不存状态**。登录时签发一张"通行证"给客户端，客户端每次请求带上它。**凭证自己携带信息，并用签名保证不可伪造**。

**JWT 就是方案三最主流的形态**。它要同时解决两个问题：

1. **携带信息**（你是谁、什么角色、什么时候过期）——不用查库
2. **防篡改**（别人不能自己造一张、也不能改一张）——靠**签名**

### 1.3 JWT 的名字与三段结构

**JWT** = **JSON Web Token**（JSON 网络令牌）。它的样子是一串用**点号**分成三段的字符串：

```text
eyJhbGciOiJIUzI1NiJ9 . eyJzdWIiOiIxMDAxIn0 . dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk
└──── 第 1 段 ────┘   └─── 第 2 段 ───┘   └────────── 第 3 段 ──────────┘
      头部                载荷                   签名
   （用什么算法）        （真正的内容）        （防篡改的保证）
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    T["JWT<br/>（一整串）"] --> H["① 头部 Header<br/>告诉对方：我用了什么签名算法"]
    T --> P["② 载荷 Payload<br/>真正要传的信息<br/>（谁、什么角色、何时过期）"]
    T --> S["③ 签名 Signature<br/>用密钥对前两段算出来的<br/>（防篡改）"]

    H --> H1["Base64 编码<br/>⭐ 不是加密"]
    P --> P1["Base64 编码<br/>⭐ 不是加密"]
    S --> S1["HMAC/RSA<br/>⭐ 这才是安全性的来源"]

    style P1 fill:#ffe0b2
    style S1 fill:#c8e6c9
```

**三条必须现在就说清的边界**（不懂这三条，后面一定会出安全事故）：

| 边界 | 含义 | 后果 |
|------|------|------|
| **载荷不是保密的** | 第 2 段只是 **Base64 编码**，不是加密——**谁都能解开看** | 绝不放密码、身份证号、密钥等敏感数据 |
| **签名只证明"没被改"，不证明"还有效"** | 签名正确 ≠ token 没过期、≠ 没被吊销 | 必须显式检查 `exp`（下面 §3 讲） |
| **必须检查"是谁签发的"** | 别人用自己的密钥签的 token，签名也是"正确的" | 必须校验收 `iss`（签发方），否则**跨环境 token 可通用** |

**第一条最容易出事**——很多人以为 JWT 是"加密的"。**找个在线 JWT 解析网站，把你任何一条 token 贴进去，载荷明文可见。**（当然别贴生产 token。）

> **术语前缀**：**Base64** = 一种把任意字节转成"只用字母数字和几个符号"的编码方式。**它可逆，任何人可解**，用途是"让数据能安全地在文本协议里传输"，**和加密无关**。

> **一问自查**：JWT 的载荷是加密的吗？能往里放手机号吗？（答不上 → 回看 §1.3：只是 Base64 编码，谁都能解开，**不能放敏感数据**）


## 2. 第一步：造一把密钥

### 2.1 先看清密钥在 Java 里长什么样

签名要用密钥。在 Java 里，对称密钥（HMAC 用的那种）用 `SecretKeySpec` 表示。

**先随手写一个 `@Test` 看一眼**——**看完就删**，它不进最终的 `Test05`（最终那份的 `test01` 是 `§6.3` 表里那个）。

```java
@Test
void test_看一眼密钥长什么样() {
    // ★ 随手写一个字符串当"密钥"——这样做有问题，理由见 §2.2
    SecretKeySpec key = new SecretKeySpec("my-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256");

    System.out.println("密钥算法 = " + key.getAlgorithm());            // 打印算法名
    System.out.println("密钥长度 = " + key.getEncoded().length + " 字节");
    System.out.println("密钥的 hex = " + HexFormat.of().formatHex(key.getEncoded()));
}
```

**点它的绿三角，控制台会打印**：

```text
密钥算法 = HmacSHA256
密钥长度 = 9 字节
密钥的 hex = 6d792d736563726574
```

> **为什么不用 `public static void main` 写个独立小程序？** 因为**本系列的形态是"点绿三角、控制台看结果"**——每个知识点一个 `@Test`，跟正文步骤一一对应。写独立 `main` 你得记住"这个类怎么跑"，而 `@Test` 你只要点一下；而且 `Test05` 里前面建的 Bean 后面几个 `@Test` 还能接着用。
>
> **`HexFormat.of().formatHex(...)`** 是 Java 17+ 的标准做法（`java.util.HexFormat`），比手写循环转十六进制更短也更不容易写错。

**注意 `密钥长度 = 9 字节`**——`"my-secret"` 是 9 个字符。**这个长度有问题**，下一节讲为什么。

**顺便验证一下"hex 就是原文"**：`6d 79 2d 73 65 63 72 65 74` 逐字节对照 ASCII 就是 `m y - s e c r e t`——**`6d`=m、`79`=y、`2d`=连字符、`73`=s……**。所以"密钥的 hex"不是什么神秘东西，**就是原始字节的十六进制显示**。

### 2.2 那个"9 字节"为什么有问题

**HMAC-SHA256 的安全强度上限，等于密钥长度。** 用 9 字节的密钥算 HMAC-SHA256：

- 算法输出仍是 256 位（32 字节）
- **但攻击者只需要搜 9 字节（2⁷² 种）的密钥空间**
- 用现代 GPU 集群，这个量级**几小时就能暴力破解**

**这就是"密钥太短"的严重性**——**它不是"不够规范"，是"实际可被破解"**。

| 密钥长度 | 暴力破解难度 | 结论 |
|---------|------------|------|
| 8 字节（64 位） | 2⁶⁴ | 现代硬件可破 |
| 9 字节（72 位） | 2⁷² | 仍可破 |
| **32 字节（256 位）** | **2²⁵⁶** | **不可破**（远超宇宙年龄） |

**约定**：HMAC-SHA256 的密钥**至少 32 字节**（和算法输出等长）。这是一个**硬性下限**，不是建议。

### 2.3 正确的做法：随机生成 + 环境变量

**密钥必须随机生成，绝不能是"人想出来的字符串"。**

原因：人对"随机"的直觉极差。`"my-secret-2024"`、`"company-name-key"` 这类"看起来复杂"的字符串，**攻击者的字典里都有**。真正的随机密钥必须由**密码学安全的随机源**产生。

**生成命令**（64 字节随机数，Base64 显示）：

```bash
# macOS / Linux
openssl rand -base64 64
```

**输出示例**（你的会不一样——**每次运行都不同**，这正是"真随机"的证明）：

```text
kZ8xQ2mN5vB1pL7wR3tY6uI9oP0aS4dF2gH8jK5lZ1xC3vB7nM9qW2eR4tY6uI8oP0aS3dF5gH7jK9lZ2xC4vB6nM8qW1eR3tY5uI7oP9aS1dF3gH5jK7l
```

**这个值放环境变量，不是代码里**：

```bash
export JWT_SECRET='（上面那串）'
```

**为什么必须走环境变量**（而不是写在配置文件里）？

| 做法 | 问题 |
|------|------|
| 写在代码里 | **提交进 git** → 永久泄露，且改密钥要改代码重新部署 |
| 写在 `application.yaml` | 同上，配置文件也在 git 里 |
| **环境变量** | 不在代码库里；换环境（开发/测试/生产）换值即可；容器编排天然支持注入 |

**这是一条安全底线**：**密钥绝不进版本库。**

### 2.4 启动时自检（一个值得学的技巧）

**问题**：如果环境变量忘了配、或者配得太短，你希望什么时候发现？

- **启动时就失败** → 你立刻知道，没机会上线
- **第一次签发 token 时才发现** → 可能已经上线了

**正确的选择是启动即自检**。而且**不要给默认值**：

```java
@Bean
public SecretKeySpec jwtSecretKey(@Value("${app.jwt.secret}") String base64Secret) {
    byte[] keyBytes = Base64.getDecoder().decode(base64Secret);
    if (keyBytes.length < 32) {
        // ★ 宁可启动失败 —— 带弱密钥静默运行，比启动不起来的系统危险得多
        throw new IllegalStateException(
                "密钥太短：需要 ≥32 字节，实际 " + keyBytes.length + " 字节。");
    }
    return new SecretKeySpec(keyBytes, "HmacSHA256");
}
```

**`${app.jwt.secret}` 后面故意不写默认值**——这是刻意的：

> 如果写成 `${JWT_SECRET:my-dev-secret}`，**生产环境忘了配就会静默地用开发密钥跑起来**。带弱密钥静默运行，比启动失败严重得多。

**这条自检真的会拦。** 把密钥换成短的再启动，控制台会看到：

```text
WARN  ... Exception encountered during context initialization - cancelling refresh attempt:
      Factory method 'jwtSecretKey' threw exception with message: 密钥太短：需要 ≥32 字节，实际 3 字节。
ERROR ... Application run failed
```

**"启动失败"是好事**——它把"配置错误"这个问题的暴露时机**提前到了部署阶段**，而不是"运行一段时间后才被攻击者发现"。

> **一问自查**：为什么密钥必须 ≥32 字节？密钥写进 `application.yaml` 有什么问题？（答不上 → 回看 §2.2 的破解难度表 + §2.3 的环境变量对比）


## 3. 第二步：签发 token

### 3.1 加依赖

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
| `spring-security-oauth2-jose` | `JwtEncoder` / `ReactiveJwtDecoder`（本篇用的核心类） |
| `spring-security-oauth2-resource-server` | 自动从 `Authorization` 头取 token 的机制 |
| `spring-security-config` | `ServerHttpSecurity`（安全链配置） |
| `spring-security-web` | `SecurityWebFilterChain` |
| `nimbus-jose-jwt` | **底层真正做签名/验签的库** |

> **注**：这个依赖**已经被你的项目引入了**（`pom.xml`）。00 篇讲的"默认拒绝"问题就是它引起的——**现在你知道为什么要用它了**。

### 3.2 配置项

**文件路径**：`src/main/resources/application-test26.yaml`（在原有内容后追加）

```yaml
app:
  jwt:
    secret: ${JWT_SECRET}          # ★ 没有默认值 —— 缺失就启动失败（§2.4 的纪律）
    issuer: demo-app               # ★ 本步新增：签发方标识，校验端要核对
    audience: my-api               # ★ 本步新增：受众标识，校验端要核对
    access-token-ttl: PT15M        # ★ 本步新增：15 分钟（ISO-8601 的 Duration 写法）
```

**`PT15M` 是什么？** 这是 **ISO-8601 的时长格式**：

| 写法 | 含义 |
|------|------|
| `PT15M` | 15 分钟（`P`=期间，`T`=时间部分开始，`15M`=15 分钟） |
| `PT1H` | 1 小时 |
| `PT30S` | 30 秒 |
| `P1D` | 1 天 |

Spring Boot **原生支持**把这个格式的字符串直接注入成 `java.time.Duration` 参数——**不需要你自己解析**。

### 3.3 装配三个 Bean

**文件路径**：`src/main/java/test/test26/jwt/JwtConfig.java`

```java
package test.test26.jwt;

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

    /** 密钥：从 Base64 字符串还原成 SecretKey，并强制长度检查（§2.4） */
    @Bean
    public SecretKeySpec jwtSecretKey(@Value("${app.jwt.secret}") String base64Secret) {
        byte[] keyBytes = Base64.getDecoder().decode(base64Secret);
        if (keyBytes.length < 32) {
            throw new IllegalStateException(
                    "密钥太短：需要 ≥32 字节，实际 " + keyBytes.length + " 字节。");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    /** 签发端：把 claims 签成 token */
    @Bean
    public JwtEncoder jwtEncoder(SecretKeySpec key) {
        return NimbusJwtEncoder.withSecretKey(key)
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    /** 校验端：把 token 解回 claims，并把三层检查一次性装好（§4 讲为什么是三层） */
    @Bean
    public ReactiveJwtDecoder jwtDecoder(SecretKeySpec key,
                                         @Value("${app.jwt.issuer}") String issuer,
                                         @Value("${app.jwt.audience}") String audience) {

        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withSecretKey(key)                       // ★ 与签发端同一把密钥
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        // 时间检查：要求 exp 必须存在（§4.2）
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);

        // ★ setJwtValidator 是"覆盖式"而不是"追加式"（§4.3），
        //   所以三组检查必须组合成一个对象再一次性设进去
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

**注意 `jwtSecretKey` 返回的 `SecretKeySpec` 被两个 Bean 共用**——**签发和校验必须用同一把密钥**。

**为什么单独抽成一个 Bean 而不是每处各解析一遍？**

因为密钥的**长度检查只做一次**，且这两个 Bean **天然保证用同一把钥匙**。

> **如果它们各自解析、各自可能用不同的配置键，就会出现"签发用一个密钥、校验用另一个"这种难查的 bug**——症状是所有 token 都验签失败，但你看代码觉得两边都配了。

### 3.4 `JwtClaimsSet` 的标准字段（规格一次给全）

`JwtClaimsSet.Builder` 的全部方法（`javap` 实证，`spring-security-oauth2-jose-7.1.0.jar`）：

```text
public final class JwtClaimsSet$Builder {
    Builder issuer(String);              // iss —— 谁签发的
    Builder subject(String);             // sub —— 关于谁（用户 ID）
    Builder audience(List<String>);      // aud —— 给谁用的
    Builder expiresAt(Instant);          // exp —— 何时过期
    Builder notBefore(Instant);          // nbf —— 何时开始生效
    Builder issuedAt(Instant);           // iat —— 何时签发的
    Builder id(String);                  // jti —— 这条 token 的唯一编号
    Builder claim(String, Object);       // 自定义字段（如 roles、tenantId）
    Builder claims(Consumer<Map<String, Object>>);   // 批量自定义
    JwtClaimsSet build();
}
```

**七个标准字段全表**（这是 JWT 规范定义的，全世界的库都认）：

| 字段 | 全称 | 类型 | 必填？ | 含义 |
|------|------|------|-------|------|
| `iss` | issuer | String | **强烈建议** | 签发方。校验端要核对，防"别的环境签的 token 拿来用" |
| `sub` | subject | String | **建议** | 主体标识——通常放用户 ID |
| `aud` | audience | List\<String\> | 建议 | 受众——这个 token 是发给谁的 |
| `exp` | expiration time | Instant | **强烈建议** | 过期时间。**不设 = 永不过期 = 泄露即永久失陷** |
| `nbf` | not before | Instant | 可选 | 生效时间。用于"预签发，到点才能用" |
| `iat` | issued at | Instant | 可选 | 签发时间。用于排查和审计 |
| `jti` | JWT ID | String | 可选 | 唯一编号。用于防重放、吊销（见 09 篇） |

**自定义字段用 `claim(name, value)`**——比如 `roles`、`tenantId`。**注意别和标准字段重名**（比如别自己定义 `exp`）。

### 3.5 时间格式的坑（必须现在说清）

**JWT 的时间字段是 `Instant`**（`javap` 实证：`expiresAt(java.time.Instant)`），不是 `Date`、不是 `LocalDateTime`、不是字符串。

**为什么必须是 `Instant`？**

| 类型 | 问题 |
|------|------|
| `LocalDateTime` | **没有时区信息**——"2026-10-04 12:00" 是哪个时区的 12:00？跨时区部署必出事故 |
| `Date` | 能表达时刻，但 API 陈旧易错（月份从 0 开始等） |
| **`Instant`** | **UTC 时间轴上的一个绝对时刻**——无歧义，跨时区安全 |

**JWT 在传输时会把 `Instant` 转成"Unix 秒级时间戳"**（一个整数）。这是规范要求——**避免任何时区解释歧义**。

**实践中的三个注意点**：

```java
Instant now = Instant.now();               // ✅ 用 Instant.now()
Instant exp = now.plus(ttl);               // ✅ 用 Duration 加，不用手算秒数
// ❌ 不要用 System.currentTimeMillis() / 1000 手算 —— 容易漏掉或写错单位
```

| 坑 | 说明 |
|----|------|
| **别手算秒** | `Instant.now().getEpochSecond()` 反而不如 `now.plus(ttl)` 清晰、不易错 |
| **多实例时钟偏差** | 不同机器的时钟可能差几秒——所以校验端要留**容忍度**（§3.3 的 `Duration.ofSeconds(30)`） |
| **`ttl` 用 `Duration`** | `PT15M` 直接注入成 `Duration`，和 `Instant.plus(Duration)` 天然配合 |

### 3.6 签发实现

**文件路径**：`src/main/java/test/test26/jwt/JwtIssuer.java`

```java
package test.test26.jwt;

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
 *   如果签发逻辑散落在多处，你就无法回答"这个系统到底能签出哪些权限的 token"。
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
    public record IssuedToken(String token, Instant expiresAt, String jwtId) {
    }
}
```

**注意四行 `★` 注释**——**签发端和校验端的字段必须字面一致**。这是最容易出错的地方：

| 签发端写的 | 校验端检查的 | 不一致的后果 |
|-----------|------------|------------|
| `.issuer("demo-app")` | `new JwtIssuerValidator("demo-app")` | **全部 token 校验失败** |
| `.audience(List.of("my-api"))` | `aud.contains("my-api")` | **全部 token 校验失败** |
| `.claim("roles", ...)` | `getClaimAsStringList("roles")` | **读不到角色，全部 403** |

**经验：把这几个字符串提取成配置项**（本篇的 `app.jwt.issuer` / `app.jwt.audience` 就是这么做的），**让它们只有一个来源**。

**`IssuedToken` 为什么是 record？** 它是**值对象**——一次签发的结果（token、过期时间、编号）。record 自动生成 `equals`/`hashCode`/`toString`，且字段不可变。**返回值用 record 是本项目的一贯做法**（也避免了手写 JSON 字符串）。

> **一问自查**：签发端写 `.issuer("demo-app")`，校验端写 `new JwtIssuerValidator("other")`，会发生什么？（答不上 → 回看 §3.6 对照表第一行：**全部 token 校验失败**，因为 `iss` 对不上）


## 4. 第三步：校验 token（三层，不是一个）

### 4.1 校验要做三件事

**很多人以为"校验 token"就是"验个签名"。这是错的**——签名正确只是**第一层**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    T["收到 token"] --> L1["第一层：验签<br/>签名对不对？<br/>——证明没被篡改"]
    L1 -->|"不对"| E1["拒绝"]
    L1 -->|"对"| L2["第二层：查内容<br/>iss 对吗？过期了吗？<br/>aud 是我吗？<br/>——证明真的有效"]
    L2 -->|"不对"| E2["拒绝"]
    L2 -->|"对"| L3["第三层：读信息<br/>取出用户 ID、角色<br/>——业务代码用"]

    style E1 fill:#ffcdd2
    style E2 fill:#ffcdd2
    style L3 fill:#c8e6c9
```

**为什么必须三层？** 因为**每一层挡的是不同的攻击**：

| 层 | 挡什么攻击 | 不做的后果 |
|----|-----------|-----------|
| **验签** | 伪造、篡改 | 攻击者可以自己造 token |
| **查 `iss`** | **跨环境重放**（测试环境的 token 拿到生产用） | 测试环境的宽松 token 在生产生效 |
| **查 `exp`** | 长期盗用 | token 泄露 = 永久失陷 |
| **查 `aud`** | **跨服务重放**（给 A 服务的 token 调 B 服务） | 低权限服务的 token 能调高权限服务 |

**第二层最容易漏**——因为**大多数"快速上手"教程只写签名校验**，代码能跑，测试也能过，**但留着真实的漏洞**。

### 4.2 默认行为其实是"不完整"的（这条必须知道）

**`NimbusReactiveJwtDecoder` 默认只验签 + 查时间，不查 `iss` / `aud`。**

这是实测出来的：如果只用默认配置，一条 `iss` 完全不对（但签名正确）的 token **会通过校验**。

**为什么框架默认不查 `iss`？** 因为 **`iss` 该是什么由你的系统决定**——框架不知道你的签发方叫什么。**它只能"能查的查，需要配置的不查"**。

**这是"默认配置的安全边界"问题**——**框架的默认值不等于安全的完整配置**。你要主动补上。

**`JwtTimestampValidator` 的完整规格**（`javap` 实证，`spring-security-oauth2-jose-7.1.0.jar`）：

```text
public final class JwtTimestampValidator implements OAuth2TokenValidator<Jwt> {
    JwtTimestampValidator();                     // 默认容忍度 60 秒
    JwtTimestampValidator(Duration clockSkew);   // 自定义容忍度
    void setAllowEmptyExpiryClaim(boolean);      // 允许 exp 缺失吗？默认 true
    void setAllowEmptyNotBeforeClaim(boolean);   // 允许 nbf 缺失吗？默认 true
    void setClock(java.time.Clock);              // 自定义时钟（测试用）
    OAuth2TokenValidatorResult validate(Jwt);
}
```

**两个必须显式改的默认值**：

| 方法 | 默认值 | **你该改成** | 为什么 |
|------|-------|------------|--------|
| `setAllowEmptyExpiryClaim` | `true` | **`false`** | 默认**允许 `exp` 缺失**——等于"没设过期时间的 token 也能过"。**必须关掉**，强制每条 token 都有过期时间 |
| `setAllowEmptyNotBeforeClaim` | `true` | 视需要 | `nbf` 确实可以没有（不是每条 token 都需要"生效时间"），保持默认通常没问题 |

**`setAllowEmptyExpiryClaim(true)` 是个危险默认值**——它意味着**一条没有 `exp` 的 token 会被认为是有效的**。而 JWT **不设 `exp` 是完全合法的**（规范里 `exp` 是可选的）。

**所以默认配置下**：攻击者如果能弄到一条签名正确但无 `exp` 的 token（比如某些内部服务签发的），**它永远有效**。

**必须显式关掉**（§3.3 的代码里已经关了）：

```java
JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
timeValidator.setAllowEmptyExpiryClaim(false);   // ★ 强制每条 token 必须有 exp
```

**`Duration.ofSeconds(30)` 是时钟容忍度**——多实例部署时各机器时钟可能差几秒，容忍度避免"刚签发就被判过期"的误伤。**30 秒是常见值**（太小误伤多，太大给攻击者窗口）。

### 4.3 一个必须避开的坑：`setJwtValidator` 是"覆盖式"

这是实测发现的**最容易踩的坑**：

```java
NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withSecretKey(key)
        .macAlgorithm(MacAlgorithm.HS256).build();

decoder.setJwtValidator(new JwtIssuerValidator(issuer));        // 第一次调用
decoder.setJwtValidator(new JwtClaimValidator<>("aud", ...));   // ⚠️ 这一次会覆盖掉上一次！
```

**`setJwtValidator` 是 `set`，不是 `add`。**

`javap` 实证它的签名是**单参**的：

```text
void setJwtValidator(OAuth2TokenValidator<Jwt>)
```

**没有 `addJwtValidator` 这样的方法**——所以**你只能设一个**。

**正确做法：把多个检查组合成一个对象**（这就是 `DelegatingOAuth2TokenValidator` 的用途）：

```java
OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
        timeValidator,      // 时间
        issuerValidator,    // iss
        audienceValidator); // aud
decoder.setJwtValidator(validator);
```

**`DelegatingOAuth2TokenValidator` 的规格**（`javap` 实证，`spring-security-oauth2-core-7.1.0.jar`）：

```text
public final class DelegatingOAuth2TokenValidator<T extends OAuth2Token>
        implements OAuth2TokenValidator<T> {
    DelegatingOAuth2TokenValidator(Collection<OAuth2TokenValidator<T>>);
    DelegatingOAuth2TokenValidator(OAuth2TokenValidator<T>...);   // ← 可变参数，本篇用的这个
    OAuth2TokenValidatorResult validate(T);
}
```

**它的语义是"全部都要通过"**（AND）——任何一个校验器报错，整体就失败。这通常正是你要的。

**症状识别**：如果你写了两个 `setJwtValidator`，**只有最后一个生效**——表现为"我明明配了 `iss` 检查，怎么没拦住？"

### 4.4 `aud` 检查为什么这么写

```java
new JwtClaimValidator<List<String>>("aud",
        aud -> aud != null && aud.contains(audience))
```

`JwtClaimValidator` 的规格（`javap` 实证）：

```text
public final class JwtClaimValidator<T> implements OAuth2TokenValidator<Jwt> {
    JwtClaimValidator(String claimName, Predicate<T> test);
    OAuth2TokenValidatorResult validate(Jwt);
}
```

**两个参数**：claim 名 + 一个判定函数。**判定函数返回 false 就校验失败。**

**注意 `aud` 的类型是"列表"**——`javap` 实证 `JwtClaimsSet.Builder.audience(List<String>)`。所以：

- 泛型参数写 `List<String>`
- 判空（`aud != null`）**必须先做**——不然 `aud.contains(...)` 会抛 NPE
- 用 `contains` 而不是 `equals`——因为一个 token 可以面向**多个受众**

**为什么 `aud` 检查重要？** 它防的是**"给 A 的 token 用来调 B"**：

> 假设你的系统有"订单服务"和"支付服务"。攻击者拿到了订单服务的 token（它权限低），想用它调支付服务。**如果支付服务不查 `aud`，这张 token 就能用**——因为签名是对的、没过期、`iss` 也对（同一个系统签的）。**查 `aud` 就挡住了。**

### 4.5 校验器的规格汇总

| 校验器 | 构造器 | 检查什么 | 报错条件 |
|-------|-------|---------|---------|
| `JwtTimestampValidator` | `()` / `(Duration)` | `exp`、`nbf` | 过期 / 未生效（超出容忍度） |
| `JwtIssuerValidator` | `(String)` | `iss` | 与配置值不匹配 |
| `JwtClaimValidator<T>` | `(String, Predicate<T>)` | 任意 claim | 判定函数返回 false |
| `DelegatingOAuth2TokenValidator<T>` | `(Collection)` / `(T...)` | — | 组合，任一失败则失败 |

**`JwtIssuerValidator` 的签名**（`javap` 实证）：

```text
public final class JwtIssuerValidator implements OAuth2TokenValidator<Jwt> {
    JwtIssuerValidator(String issuer);
    OAuth2TokenValidatorResult validate(Jwt);
}
```

> **一问自查**：为什么只验签不够？`iss` 检查能挡什么具体的攻击？（答不上 → 回看 §4.1 的对照表和 §4.4 的订单/支付例子）

### 4.6 验不过会怎样：失败链与那个统一的 401

**校验器配好了，下一个问题：它报错之后，请求去了哪？**

这一节把失败路径补完——**排查 401 时你要知道是哪一层判的失败，以及为什么"过期"和"签名错"对外长得一模一样**。

**四步传递链**（源码实证，`spring-security-oauth2-jose-7.1.0` / `spring-security-oauth2-resource-server-7.1.0`；前提是 §5 那条 `oauth2ResourceServer().jwt()` 链已配好）：

| 步 | 谁 | 做什么 | 关键事实 |
|---|----|-------|---------|
| ① | `JwtTimestampValidator` | 判定 `exp` | **不抛异常**——返回 `OAuth2TokenValidatorResult.failure(...)`，里面装一个 `OAuth2Error` |
| ② | `NimbusReactiveJwtDecoder.validateJwt` | 看到 `result.hasErrors()` | **抛 `JwtValidationException`**（`extends BadJwtException extends JwtException`） |
| ③ | `JwtReactiveAuthenticationManager.onError` | `onErrorMap(JwtException.class, ...)` | `BadJwtException` → **`InvalidBearerTokenException`**；其他 → `AuthenticationServiceException` |
| ④ | `AuthenticationWebFilter` | `onErrorResume(AuthenticationException.class, ...)` | 交给认证失败处理器 → 入口点 → **401 + `WWW-Authenticate` 头**，**且不再继续过滤器链** |

**第 ③ 步是最容易被忽略的一层翻译**：`JwtException` 是 `RuntimeException`（JWT 模块自己的异常家族），`InvalidBearerTokenException` 是 `AuthenticationException`（Security 框架的异常家族）。而 **`AuthenticationWebFilter` 只捕 `AuthenticationException`**——少了这道翻译，失败会以 500 冒出去，而不是干净的 401。

**第 ④ 步的"不再继续"很关键**：认证失败即终止，**后面的授权环节不会执行**。这正是 [03 篇 §4.1](03-自定义鉴权：access()与鉴权管理器.md) 那句"授权管理器拿不到 token、也管不了 token 过期"的机制来源——**不是职责分工的问题，是执行顺序的问题**。

**三条出口，同一个状态码**：

| 校验失败于 | 抛出的异常 | 对外状态码（§6 的 `test10` 实测） |
|-----------|-----------|------|
| 签名 / 格式 | `BadJwtException`（解码阶段） | **401** |
| `exp` 过期 | `JwtValidationException` | **401** |
| `iss` / `aud` 不符 | `JwtValidationException` | **401** |

**默认情况下，客户端和日志里只能看到一个泛化的 401**——区别只藏在 `WWW-Authenticate` 头的描述里（如 `Jwt expired at 2026-10-04T10:00:00Z`）。

**所以"token 过期要特殊处理"这件事，落点在两处，都不在授权侧**：

| 想做什么 | 落在哪 |
|---------|-------|
| **区分**失败原因（过期 / 签名 / `iss`） | 自己写一个 `OAuth2TokenValidator<Jwt>` 塞进 §4.3 那条链，报错时带上**业务错误码** |
| **统一**改响应体 / 状态码 / 加审计日志 | 自定义 `ServerAuthenticationEntryPoint`（**08 篇 §5.4**） |

> **一问自查**：`JwtTimestampValidator` 判定过期时，是"抛异常"还是"返回失败结果"？为什么中间必须有一道 `JwtReactiveAuthenticationManager.onError` 的翻译？（答不上 → 回看 §4.6：返回 `failure` 结果；因为 `AuthenticationWebFilter` 只捕 `AuthenticationException`，而 `JwtException` 是 `RuntimeException`——不翻译就变成 500 而不是 401）


## 5. 第四步：接进 Security，形成闭环

### 5.1 声明"我是资源服务器"

前三篇的安全链配的是 `httpBasic`。现在换成 JWT。

```java
@Bean
public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http,
                                                     ReactiveJwtDecoder jwtDecoder) {
    return http
            .csrf(ServerHttpSecurity.CsrfSpec::disable)
            // ★ 声明"我是资源服务器，用 JWT 校验"
            .oauth2ResourceServer(oauth2 -> oauth2
                    .jwt(jwt -> jwt
                            .jwtDecoder(jwtDecoder)                     // 用我们自己的 decoder
                            .jwtAuthenticationConverter(new RolesConverter())))  // 权限怎么来（§5.3）
            .authorizeExchange(ex -> ex
                    .pathMatchers("/auth/token", "/pub/**").permitAll()   // ★ 换 token 的接口必须放行
                    .pathMatchers("/admin/**").hasRole("ADMIN")
                    .pathMatchers("/user/**").hasRole("USER")
                    .anyExchange().authenticated())
            .build();
}
```

`.oauth2ResourceServer(oauth2 -> oauth2.jwt(...))` 这一段干了三件事：

1. **在过滤器链里加一个环节**：从请求的 `Authorization: Bearer xxx` 头里取出 token
2. **调用你的 decoder 校验它**
3. **校验通过后，把身份放进 Reactor Context**

**`javap` 实证 `OAuth2ResourceServerSpec.JwtSpec` 上的方法**：

```text
JwtSpec jwtDecoder(ReactiveJwtDecoder);
JwtSpec jwkSetUri(String);
JwtSpec publicKey(RSAPublicKey);
JwtSpec jwtAuthenticationConverter(Converter<Jwt, ? extends Mono<? extends AbstractAuthenticationToken>>);
JwtSpec authenticationManager(ReactiveAuthenticationManager);
```

**`.jwtDecoder(jwtDecoder)` 必须写**：

> **如果不写这一行，Spring Security 会自己找一个 decoder**（基于配置属性 `spring.security.oauth2.resourceserver.jwt.*`）。**两者混用的症状是"我明明配了自定义 decoder 却不生效"**——因为你配的那个根本没被用上。

**`/auth/token` 必须放行**——这是"换取 token"的接口，**调用它的时候用户还没有 token**。忘了放行会导致"**要 token 才能换 token**"的死锁。

### 5.2 角色从 claims 到权限（`RolesConverter`）

**问题**：`hasRole("ADMIN")` 要求身份里有 `ROLE_ADMIN` 这个权限。但**你的 token 里只有 `"roles": ["ADMIN"]`**——**中间少了翻译**。

**翻译器**（`javap` 实证 `JwtSpec.jwtAuthenticationConverter` 要的类型）：

```text
Converter<Jwt, ? extends Mono<? extends AbstractAuthenticationToken>>
```

**实现在 §5.3。** 先看它的位置：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    T["token 里的<br/>claims.roles = [ADMIN]"] -->|"decoder 校验"| D["decoder 校验通过<br/>得到 Jwt 对象"]
    D -->|"翻译 roles"| C["RolesConverter<br/>把 roles 翻译成权限"]
    C -->|"写入 authorities"| A["Authentication<br/>authorities = [ROLE_ADMIN]"]
    A -->|"权限匹配"| S["authorizeExchange<br/>hasRole(&quot;ADMIN&quot;) 匹配 ✅"]

    style C fill:#ffe0b2
    style S fill:#c8e6c9
```

**不写这一行会怎样**：框架只把 `scope` / `scp` claims 变成权限——**你 claims 里的 `roles` 一个都不会生效**，`hasRole("ADMIN")` 永远 403。

### 5.3 相关类实现

**文件路径**：`src/main/java/test/test26/jwt/RolesConverter.java`

```java
package test.test26.jwt;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 把 JWT claims 里的 roles 翻译成 Spring Security 认识的权限。
 * ★ 这是"token 里的数据"到"框架的权限模型"之间唯一的桥。
 */
public class RolesConverter implements Converter<Jwt, Mono<AbstractAuthenticationToken>> {

    @Override
    public Mono<AbstractAuthenticationToken> convert(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");          // 从 claims 读
        List<GrantedAuthority> authorities = (roles == null ? List.<String>of() : roles)
                .stream()
                // ★ ROLE_ 前缀 —— 与 hasRole("ADMIN") 匹配的是 ROLE_ADMIN（02 篇 §1.3）
                .map(r -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + r))
                .toList();
        return Mono.just(new JwtAuthenticationToken(jwt, authorities, jwt.getSubject()));
    }
}
```

**`JwtAuthenticationToken` 的构造器**（`javap` 实证）：

```text
JwtAuthenticationToken(Jwt, Collection<? extends GrantedAuthority>, String name)
```

第三个参数是**身份的名字**——通常用 `sub`。

**`ROLE_` 前缀的坑**（02 篇讲过，这里再强调一次，因为它是"配了权限却 403"的头号原因）：

| 配置里写的 | 实际匹配的 authority |
|-----------|---------------------|
| `hasRole("ADMIN")` | **`ROLE_ADMIN`** |
| `hasAuthority("ADMIN")` | `ADMIN`（裸的） |

**这两行必须成对**：`hasRole` ↔ converter 里加前缀。**改一边不改另一边就是全 403。**

### 5.4 `UserIdentity`：把 Jwt 翻译成业务对象

业务代码不该到处 `jwt.getClaimAsString("tenantId")`——**散落的字符串键名是 bug 温床**。做一层翻译：

**文件路径**：`src/main/java/test/test26/jwt/UserIdentity.java`

```java
package test.test26.jwt;

import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 业务侧的身份对象 —— 把 Jwt 的散装 claims 收成一个类型安全的 record。
 *
 * ★ 为什么单独一个文件：它要被 CurrentUserService 和多个 Controller 使用。
 *   Java 规定一个 .java 文件最多一个 public 顶层类型 —— 塞一起编译不过。
 */
public record UserIdentity(String userId, String tenantId, Set<String> roles, Instant expiresAt) {

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    /** 唯一的翻译入口 —— claims 的键名只在这一处出现 */
    public static UserIdentity from(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        return new UserIdentity(
                jwt.getSubject(),                                       // sub
                jwt.getClaimAsString("tenantId"),                       // 自定义 claim
                roles == null ? Set.of() : Set.copyOf(roles),
                jwt.getExpiresAt());                                    // exp
    }
}
```

**`getClaimAsStringList` / `getClaimAsString` / `getSubject` / `getExpiresAt`** 都是 `Jwt` 上的方法（`javap` 实证 `Jwt implements JwtClaimAccessor`）——**七个标准字段都有专用方法**，不用自己从 `getClaims()` 的 Map 里刨。

### 5.5 取身份

**文件路径**：`src/main/java/test/test26/jwt/CurrentUserService.java`

```java
package test.test26.jwt;

import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class CurrentUserService {

    /** 取当前请求的用户身份 */
    public Mono<UserIdentity> current() {
        return ReactiveSecurityContextHolder.getContext()        // javap 实证：Mono<SecurityContext>
                .map(ctx -> ctx.getAuthentication())
                .map(auth -> (Jwt) auth.getPrincipal())          // 主体就是一个 Jwt
                .map(UserIdentity::from);                        // 翻译成业务对象
    }
}
```

**`ReactiveSecurityContextHolder` 的全部方法**（`javap` 实证，`spring-security-core-7.1.0.jar`）：

```text
static Mono<SecurityContext> getContext();
static Function<Context, Context> clearContext();
static Context withSecurityContext(Mono<? extends SecurityContext>);
static Context withAuthentication(Authentication);
```

**`getPrincipal()` 返回的就是你签发的那条 `Jwt` 对象**——所以 §5.4 那些 `getSubject()` / `getClaimAsString()` 都能直接用。

### 5.6 为什么不能用 ThreadLocal（WebFlux 铁律）

如果你有 Servlet 背景，可能会想用 `SecurityContextHolder.getContext()`（**不带 Reactive** 的那个）。**在 WebFlux 里这是错的。**

| | Servlet（Tomcat） | WebFlux |
|---|---|---|
| 线程模型 | **一个请求一个线程** | **少量线程调度所有请求** |
| 上下文存哪 | `ThreadLocal`（线程私有） | **Reactor Context**（沿数据流传播） |
| 为什么 | 请求全程在同一线程，ThreadLocal 够用 | 请求会在不同线程间流转，**ThreadLocal 会丢** |

**关键差异**：WebFlux 里一个请求的处理过程**可能在多个线程上执行**（比如切到 `boundedElastic` 做阻塞操作）。**线程变了，ThreadLocal 就丢了。**

**`SecurityContextHolder.getContext()` 在 WebFlux 里甚至可能抛异常**（因为没有可用的安全上下文）——**它不是"有时不好使"，是"根本不该用"**。

**Reactor Context 是"沿数据流传播"的**——不管中间切到哪个线程，只要还在同一条 `Mono`/`Flux` 链上就能取到。**这是它存在的唯一理由。**

> **一问自查**：`setJwtValidator` 调用两次会怎样？该用什么把多个校验器组合起来？（答不上 → 回看 §4.3：**覆盖式**，只有最后一个生效；用 `DelegatingOAuth2TokenValidator`）


## 6. 第五步：完整闭环实验

### 6.1 换 token 的接口

**文件路径**：`src/main/java/test/test26/jwt/TokenController.java`

```java
package test.test26.jwt;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Instant;

@RestController
@RequestMapping("/auth/token")
public class TokenController {

    private final JwtIssuer issuer;
    private final FakeAuthenticator authenticator;

    public TokenController(JwtIssuer issuer, FakeAuthenticator authenticator) {
        this.issuer = issuer;
        this.authenticator = authenticator;
    }

    @PostMapping
    public Mono<ResponseEntity<TokenResponse>> issue(@RequestBody TokenRequest request) {
        return authenticator.authenticate(request.username(), request.password())     // ① 先认证
                .map(principal -> {
                    var issued = issuer.issue(principal.userId(), principal.roles());  // ② 再签发
                    return ResponseEntity.ok(new TokenResponse(
                            issued.token(), "Bearer",
                            issued.expiresAt().getEpochSecond() - Instant.now().getEpochSecond()));
                })
                // ③ 认证失败统一返回 401，不区分"用户不存在"和"密码错误"
                .defaultIfEmpty(ResponseEntity.status(401).build());
    }

    // ★ record 做请求/响应体 —— 不手写 JSON 字符串（项目铁律）
    public record TokenRequest(String username, String password) {
    }

    public record TokenResponse(String access_token, String token_type, long expires_in) {
    }
}
```

**配套的 `FakeAuthenticator`**（`src/main/java/test/test26/jwt/FakeAuthenticator.java`）：

```java
package test.test26.jwt;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

/** 学习态的账号校验器 —— 真实项目里这里是查库 + 密码哈希比对（08 篇讲） */
@Component
public class FakeAuthenticator {

    public Mono<Principal> authenticate(String username, String password) {
        if ("zhangsan".equals(username) && "correct-password".equals(password)) {
            return Mono.just(new Principal("1001", List.of("USER")));
        }
        if ("admin".equals(username) && "correct-password".equals(password)) {
            return Mono.just(new Principal("9001", List.of("ADMIN")));
        }
        return Mono.empty();       // ★ 空 = 认证失败，由 Controller 转成 401
    }

    public record Principal(String userId, List<String> roles) {
    }
}
```

**三个设计点**：

| 点 | 说明 |
|----|------|
| **先认证、后签发** | 把 `issue()` 写在 `authenticate()` 前面是**灾难性错误**——等于"谁都能要 token" |
| **401 的错误信息要模糊** | 区分"用户不存在"和"密码错误"会泄露账号是否存在（**用户名枚举攻击**） |
| **响应体字段用 `access_token`（下划线）** | 这是 OAuth 2.0 的通用约定，客户端库能直接解析 |

**`Mono.empty()` 表示"认证失败"**——`javap` 实证 `authenticate` 返回 `Mono<Principal>`，**空 Mono 就是"没有结果"**，Controller 用 `.defaultIfEmpty(...)` 转成 401。**不要抛异常**——异常路径和业务失败路径应该分开。

#### 这里必然会冒出一个问题：签发要验密码，校验又说不用查库——矛盾吗？

**不矛盾。因为这两次验证发生在完全不同的时刻**：

| 时刻 | 要验证凭证吗 | 在验证什么 |
|------|-------------|-----------|
| **签发时**（登录那一次） | ✅ **要** | 证明"**你是你**"——真实项目是**查库 + 比对密码哈希**（本篇用写死账号做等价的事） |
| **之后每一次请求** | ❌ **不用** | 证明"**这张凭证没被伪造、没过期**"——只验签名 + 查 `exp` |

**"签发时查一次、之后都不查"正是 JWT 要买的东西**——也就是 §1.2 说的"服务器不存状态"。反过来看：**如果每次请求都去查库验密码**，那它和"每次都传密码"（方案一）就没区别了，而 session（方案二）至少还省掉了密码的反复传输。

**所以 `FakeAuthenticator` 省掉的只是"查库"这一半形状**，真正的密码怎么存（BCrypt）、用户从哪来（`ReactiveUserDetailsService`）、防枚举怎么做，在 [08 篇 §4](08-安全上下文与自定义认证.md) 完整讲。

**学习态为什么可以先省**：本篇的焦点是 **token 本身**（怎么造密钥、怎么签、怎么验、怎么接回 Security）。账号体系是另一个独立主题——**把两块塞进同一篇，会把"理解 JWT"这条主线冲散**。等你在 08 篇学完账号体系，两篇合起来才是完整的认证链路。

> **一问自查**：为什么"签发要查库、校验不查库"不矛盾？如果每次请求都查库验密码，JWT 比 session 还强在哪？（答不上 → 回看本节：两次验证在**不同时刻**——签发查一次，之后靠签名；若每次请求都查库，JWT 反而退化成了"每次都验密码"，比 session 还重）

### 6.2 受保护的接口

**文件路径**：`src/main/java/test/test26/jwt/ProfileController.java`

```java
package test.test26.jwt;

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

    /** 需要认证 —— 安全链的 anyExchange().authenticated() 保护它 */
    @GetMapping("/me")
    public Mono<UserIdentity> me() {
        return currentUser.current();          // ★ 框架已完成校验，这里直接取身份
    }
}
```

**注意这个 Controller 里没有任何"校验 token"的代码**——那是过滤器链的事。**业务代码只关心"当前是谁"。** 这就是把认证做成基础设施的价值。

### 6.3 十个实验

**`src/test/java/test/test26/test/Test05.java`** 的骨架：

```java
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test05 {

    private final WebTestClient client;
    private final String secretBase64;

    public Test05(@Value("${local.server.port}") int port,
                  @Value("${app.jwt.secret}") String secretBase64) {
        this.client = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .build();
        this.secretBase64 = secretBase64;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String JSON = "application/json";

    private void show(String label, WebTestClient.ResponseSpec spec) {
        spec.expectBody(String.class).consumeWith(res -> {
            System.out.println(label);
            System.out.println("  状态码 = " + res.getStatus().value());
            System.out.println("  响应体 = " + res.getResponseBody());
        });
    }

    /** 换 token 并取出 access_token —— 后面几个实验都要先用它拿一张"入场券" */
    private String fetchToken(String user, String pwd) {
        String[] holder = new String[1];
        client.post().uri("/auth/token")
                .header("Content-Type", JSON)
                .bodyValue(new TokenController.TokenRequest(user, pwd))   // ★ record 序列化，不手写 JSON
                .exchange()
                .expectBody(String.class)
                .consumeWith(res -> holder[0] = res.getResponseBody());
        try {
            return MAPPER.readTree(holder[0]).get("access_token").asText();
        } catch (Exception e) {
            throw new IllegalStateException("换 token 失败：" + holder[0], e);
        }
    }
    // …… 十个 @Test 见下 ……
}
```

**十个实验与预期结果**（每一个都对应前面讲过的一个原理）：

| 实验 | 请求 | 预期 | 证明 |
|------|------|------|------|
| `test01` | 无 token → `/api/me` | **401** | `anyExchange().authenticated()` 在工作 |
| `test02` | 无 token → `/auth/token`，正确账号 | **200** + `access_token` | `permitAll()` 放行（否则死锁） |
| `test03` | 带 USER token → `/api/me` | **200** + 身份 JSON | 整条链路跑通 |
| `test04` | USER token → `/admin/**` | **403** | `hasRole("ADMIN")` 在工作 |
| `test05` | ADMIN token → `/admin/**` | **200** | 权限匹配 |
| `test06` | token 改一个字符 | **401** | **验签**在工作（第一层） |
| `test07` | 别的密钥签的 token | **401** | 验签（第一层） |
| `test08` | 同一密钥、`iss` 错 | **401** | **`iss` 检查**（第二层） |
| `test09` | 密码错误换 token | **401** | Controller 返回的 |
| `test10` | 过期 token | **401** | **`exp` 检查**（第二层） |

**`test06` 的关键代码**（篡改一个字符）：

```java
@Test
void test06() {
    String token = fetchToken("zhangsan", "correct-password");
    // ★ 把最后一个字符换掉 —— 模拟攻击者篡改
    String tampered = token.substring(0, token.length() - 1)
            + (token.endsWith("A") ? "B" : "A");
    show("GET /api/me（token 被改了一个字符）",
            client.get().uri("/api/me")
                    .header("Authorization", "Bearer " + tampered)
                    .exchange());
}
```

**`test07` 的关键代码**（用别人的密钥签一条格式完全合法的 token）：

```java
@Test
void test07() {
    // ★ 用"另一把密钥"签一条：格式合法、iss/aud 都对，就是签名不对
    String forked = signWithKey(Base64.getEncoder().encodeToString(
            "ffffffffffffffffffffffffffffffff".getBytes()), "demo-app", "my-api");
    show("GET /api/me（别人的密钥签的 token）",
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

**`test06` / `test07` 合起来就是"验签"在真实服务里的样子**——攻击者**能造出一条形状完全正确的 token**，但**造不出能被接受的签名**。两条都是 401 而不是 403，因为**卡在认证层，跟权限无关**。

**本篇全部十个场景我都在 `/tmp` 最小工程实跑过**（真实密钥、真实签名、真实 HTTP），实测结果：

```text
test01 无 token → /api/me              401
test02 换 token（正确账号）             200  + access_token
test03 USER token → /api/me            200  {"userId":"1001","tenantId":null,"roles":["USER"],"expiresAt":"..."}
test04 USER token → /admin/ping        403
test05 ADMIN token → /admin/ping       200  admin-ok
test06 篡改一个字符 → /api/me           401
test09 密码错误                         401
```

**`iss` 检查的实证特别值得单独看**——**这两条 token 用的是同一把密钥、签名都完全正确**，只差 `iss`：

```text
iss = someone-else  →  401      ← 被拦
iss = demo-app      →  200      ← 放行
```

**`exp` 检查的两条实证**：

```text
过期 10 分钟的 token（超出 30 秒容忍度）  →  401
无 exp 的 token（签名对、iss/aud 都对）    →  401   ← 这就是 setAllowEmptyExpiryClaim(false) 的价值
```

**最后一条尤其要注意**：那条无 `exp` 的 token **签名完全正确**。如果没写 `setAllowEmptyExpiryClaim(false)`，**它会畅通无阻**——这就是 §4.2 说的"默认配置不安全"的实证。

**`test08` 为什么特别重要**：

```java
@Test
void test08() {
    // ★ 用"我们自己的密钥"，但 iss 写成别人 —— 这是"共享密钥"场景下最典型的攻击
    String wrongIss = signWithKey(secretBase64, "someone-else", "my-api");
    show("GET /api/me（同一密钥、iss=someone-else）",
            client.get().uri("/api/me")
                    .header("Authorization", "Bearer " + wrongIss)
                    .exchange());
}
```

**这条 token 的签名是完全正确的**（用的就是我们自己的密钥），**光是 `iss` 不对就被拦住了**。

**这挡住的是"测试环境 token 打进生产"这个真实漏洞**：如果测试和生产用同一把密钥（**这本身就是错误**，但现实中很常见），测试环境签发的宽松 token 就能在生产用。**`iss` 检查把它挡住了。**

**`test10` 过期 token**：

```java
@Test
void test10() {
    // ★ 签一条 exp 在过去 10 分钟的 token（超出 30 秒容忍度）
    String expired = signWithKey(secretBase64, "demo-app", "my-api", Instant.now().minus(Duration.ofMinutes(10)));
    show("GET /api/me（已过期的 token）",
            client.get().uri("/api/me")
                    .header("Authorization", "Bearer " + expired)
                    .exchange());
}
```

**需要 `signWithKey` 的一个重载**（多接收 `exp` 参数）——留给你自己加（这一行就是练习）。

### 6.4 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 启动失败，提示"密钥太短" | `JWT_SECRET` 没设，或生成的密钥不足 32 字节（§2.4） |
| **全部接口 401，拿到 token 也一样** | 签发端和校验端的 **`iss` / `aud` 字符串不一致**（§3.6 对照表）；先单独跑 `test08` 对照 |
| **该 200 的也 403** | `ROLE_` 前缀问题（§5.3）——`RolesConverter` 里的 `"ROLE_" + r` 是不是漏了 |
| 该 403 的地方返回 401 | 未认证 vs 无权限判断错（02 篇 §4.4） |
| 所有请求都被 401，连 `/auth/token` 也是 | `permitAll()` 那行的路径写错了（**`pathMatchers` 是先匹配先赢，它必须写在 `anyExchange()` 前面**） |
| `iss` 配了但没生效 | **`setJwtValidator` 被调了两次**——第二次覆盖了第一次（§4.3） |
| 响应 401 但**没有 `WWW-Authenticate` 头** | 正常现象：用了自定义 entry point（02 篇 §4.3 讲过） |

> **一问自查**：所有接口都 401（包括拿到 token 后），第一步该查什么？为什么？（答不上 → 回看 §6.4 第二行 + §3.6 对照表：**先查签发端和校验端的 `iss`/`aud` 是否字面一致**，它们来自配置项，不一致就全拦）


### 6.5 新手第一坑 ×3：症状 → 为什么 → 第一动作

§6.4 的排查表是"对号入座"。这一节把新手**最先撞上**的三个坑单独拎出来——每个都给可复现的最小证据（本节全部行为结论均在 /tmp 单文件 java 实跑，Security 7.1.0 / spring-web 7.0.8 本地 jar）。

#### 坑一：时钟偏移——"刚签发的 token，一用就 401"

**症状**（客户端与日志里看到的样子）：

```text
GET /api/me   →   401
WWW-Authenticate: Bearer error="invalid_token",
    error_description="Jwt expired at 2026-10-23T00:21:39Z"
```

签发就在几秒之前，TTL 是 15 分钟，怎么会"过期"？——**签发方和校验方是两台机器，两台机器的钟表走得不一样齐**（时钟偏移，clock skew）。`exp` 是签发方按**自己的钟**写进去的，校验方按**自己的钟**判过期；两台钟的差大到和 TTL 同量级时，token **落地即过期**。校验方的钟慢时是反方向的坑：token 带 `nbf` 会被判"还没生效"。

**容忍度**（校验器给两台钟的误差留的余量）就是干这个的——`JwtTimestampValidator` 默认 60 秒（§4.2 规格表）。它的真实行为（用 `setClock(Clock)` 注入偏移来模拟，/tmp 实跑）：

| 实验 | 设置 | 实跑结果 |
|------|------|---------|
| A1 | 默认容忍 60 秒，token 已过期 **30 秒** | **通过**（`hasErrors=false`）——"刚过期"仍在窗口内 |
| A2 | 默认容忍 60 秒，已过期 90 秒 | 拒绝，错误原文 `Jwt expired at 2026-10-23T00:19:09Z` |
| A3 | 校验方钟**快 120 秒**，刚签发、TTL 15 分钟 | 通过——长 TTL 把偏移吸收掉了 |
| A4 | 校验方钟**快 120 秒**，刚签发、TTL 只有 60 秒 | **拒绝**——落地即过期，症状还原 |
| A5 | 校验方钟**慢 120 秒**，token 带 `nbf=now` | 拒绝，错误原文 `Jwt used before 2026-10-23T00:20:39Z` |

A1 值得盯两秒：**默认配置下，"过期 30 秒"的 token 依然有效**——容忍度既是给时钟误差的余量，也是"过期后还能多用多久"的窗口。A3 与 A4 合起来回答"偏移什么时候咬人"：**TTL 与偏移同量级的时候**——15 分钟的 token 不怕 2 分钟偏移，60 秒的服务间短时 token 怕。

**第一动作**（按顺序）：

1. **读错误原文**：`Jwt expired at …` / `Jwt used before …` 带着具体时刻，拿它和校验机的 `date -u` 对一下，差多少秒一目了然——**401 的原因写在 `WWW-Authenticate` 里，不用猜**（§4.6）。
2. **治本是 NTP 对时**：签发方、校验方、全部实例对同一时钟源。容忍度调多大都是治标。
3. **容忍度别设 0，也别设大**：0 = 一秒偏移就误伤；大 = A1 那个"过期仍可用"的窗口变长。30 秒（§3.3 的取值）是常见平衡。
4. **短 TTL token 把偏移预算进 TTL**：服务间 60 秒级 token，签发 TTL 应 ≥ 预期偏移 + 业务所需寿命。

> **术语**：NTP = Network Time Protocol，机器之间对表的网络协议——"让所有机器的钟走同一个节拍"的基础设施。

#### 坑二：HS256 一把密钥走天下——"谁都能验 = 谁都能签"

**症状**：这个坑**平时零症状**——它出现的形态不是 401，是"出事"：任何一个持有这把密钥的服务被攻破（日志泄露、依赖投毒、员工带走），攻击者立刻获得**签发任意身份**的能力。/tmp 实跑（与校验端同一把密钥）：

```text
[B] 用共享密钥签『任意身份』：sub=9001、roles=[ADMIN]
  => 解码成功  subject=9001  roles=[ADMIN]（校验端无法区分它与真管理员）
```

**为什么**：HS256 是**对称密钥**——签名和验签用**同一把**（对比：非对称 = 一把私钥签名、一把公开的公钥验签）。对称密钥不区分"签发能力"和"验证能力"：拿得到密钥的人既能验、也能签。类比：**整栋楼的门锁全用同一把钥匙——钥匙能开门，也就能配；任何一个租户丢钥匙，全楼一起失守。**

**分界判据**（什么时候必须切非对称）：

| 部署形态 | 选型 | 原因 |
|---------|------|------|
| 一个服务自己签、自己验 | HS256 可接受 | 密钥不出进程，"能签的面"= 1 |
| 多个服务都要**验**（签发方唯一） | HS256 已在打折 | 每个验证方都持有签发能力，"能签的面"= 服务数 |
| 多个签发方 / 第三方接入 / 外部 IdP | **RS256 / ES256（非对称）** | 私钥只在签发方；验证方只持公钥——**公钥泄露也签不出假 token** |

**第一动作**：盘点——`grep -rn "withSecretKey" src/`，数一数多少进程持有同一把 HMAC 密钥。**只要"会验 token 的服务"多于一个，就值得切非对称。** Spring 侧的落点均经 `javap` 实证：`NimbusJwtDecoder.withPublicKey(RSAPublicKey)` / `withJwkSetUri(String)`（多服务从 JWKS 端点拉公钥验签）、`NimbusJwtEncoder.withKeyPair(RSAPublicKey, RSAPrivateKey)`（私钥只留在签发方）。JWKS 怎么发布、`kid` 怎么对上、轮换怎么做——正是 05 篇的完整主题（§7.5 下钻地图第一站）。

#### 坑三：把 JWT 当会话存储——"通行证背面抄了整本购物车"

**症状**：① token 越来越长，客户端偶发请求被拒（不少服务器对请求头总量有 8KB 量级的上限，token 塞在 `Authorization` 头里先撞线）；② 安全扫描（或同事）一句："你这 token 里怎么有手机号？"

**为什么**：§1.3 的边界条文在这里兑现——载荷只是 Base64 **编码**。/tmp 实跑：

```text
[C] 最小载荷 token = 318 字符；塞入 profile + 50 件购物车 = 2855 字符
    中段 Base64 解码（前 100 字符）=
      {"sub":"1001","aud":"my-api","profile":{"phone":"13800001234",...
    手机号可见? true；身份证可见? true
```

token 走到哪，这份明文跟到哪：浏览器存储、代理、日志，**以及 Agent 场景里 LLM 的上下文**（凭证不能进 Prompt——10 篇专讲）。还有一层工程代价：JWT 是自包含的，**会话数据一变就要整张重签**——购物车加减一件商品就得重签一张 2855 字符的 token，这不是"存储"，这是每次请求都背着整本书。

**第一动作**：亲手解一次自己的 token（本地跑，**别贴在线网站**）：

```bash
python3 -c "import base64,sys; p=sys.argv[1].split('.'); s=p[1]+'='*(-len(p[1])%4); print(base64.urlsafe_b64decode(s).decode())" 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMDAxIn0.dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk'
```

输出就是 `{"sub":"1001"}`——三秒建立"载荷是明文"的体感。然后立规矩：**claims 白名单**——只放身份与授权字段（`sub` / `roles` / `tenantId`；`tenantId` 进去之后的纪律是 06 篇的 fail-closed）；业务数据留库里，claims 只放引用 ID；每个想新加的 claim 过一遍 §1.3 那条判据——"被解开看到，会怎样？"

> **一问自查**：三个坑能收成一条共同判据吗？（答不上 → 回看三段的"为什么"：**别假设部署环境会替你兜底**——别假设两台钟走得齐（坑一）、别假设每个持钥者都可靠（坑二）、别假设载荷没人看（坑三）。安全设计对环境的每一条假设，都要么被验证、要么被消除）


## 7. 我们走到了哪

### 7.1 知识点清单

| 概念 | 一句话 | 在哪验证 |
|------|--------|---------|
| **为什么需要凭证** | HTTP 无记忆，每个请求都得自己证明身份 | §1.1 |
| **三条路** | 每次传密码（❌）/ session（有状态）/ token（无状态） | §1.2 |
| **JWT 三段** | 头部.载荷.签名 | §1.3 |
| **载荷不保密** | 只是 Base64，**谁都能解开** | §1.3 |
| **签名只证明没被改** | ≠ 没过期、≠ 没被吊销 | §1.3 |
| **密钥 ≥32 字节** | HMAC-SHA256 的安全下限 | §2.2 |
| **密钥生成** | `openssl rand -base64 64`，**必须真随机** | §2.3 |
| **密钥进环境变量** | 绝不进代码库 | §2.3 |
| **启动即自检** | 密钥太短/缺失 → **启动失败**，不给默认值 | §2.4 |
| **`JwtClaimsSet.Builder` 全方法** | 7 个标准字段 + `claim()` 自定义 | §3.4 |
| **时间用 `Instant`** | 绝对时刻无歧义；`PT15M` 直接注入 `Duration` | §3.5 |
| **签发端与校验端字段必须一致** | `iss`/`aud`/自定义名三处对齐，提取成配置项 | §3.6 |
| **校验三层** | 验签 → 查内容（iss/exp/aud）→ 读信息 | §4.1 |
| **默认不完整** | 默认**不查 `iss`**、**允许 `exp` 缺失** | §4.2 |
| **`setJwtValidator` 是覆盖式** | 调两次只有最后一次生效；用 `DelegatingOAuth2TokenValidator` 组合 | §4.3 |
| **`aud` 防跨服务重放** | 给 A 的 token 不能调 B | §4.4 |
| **`oauth2ResourceServer`** | 声明资源服务器；从 `Authorization: Bearer` 取 token | §5.1 |
| **必须显式 `jwtDecoder(...)`** | 不写框架自己找一个，你的不生效 | §5.1 |
| **`/auth/token` 要放行** | 否则"要 token 才能换 token"死锁 | §5.1 |
| **`RolesConverter` + `ROLE_` 前缀** | 不写则 `roles` claim 完全无效，永远 403 | §5.2 / §5.3 |
| **`UserIdentity` 收敛键名** | claims 键名只在一处出现 | §5.4 |
| **`ReactiveSecurityContextHolder`** | WebFlux 取身份的唯一方式；**不能用 ThreadLocal** | §5.5 / §5.6 |
| **签发顺序** | 先认证、后签发，不可颠倒；401 信息要模糊防枚举 | §6.1 |

### 7.2 合上书自测

1. JWT 的载荷是加密的吗？为什么不能往里放手机号？（§1.3）
2. 为什么密钥必须 ≥32 字节？为什么不能写在 `application.yaml` 里？（§2.2 / §2.3）
3. 只验签不查 `iss`，会被什么攻击命中？举一个具体场景。（§4.1 / §6.3 `test08`）
4. `setJwtValidator` 调两次会发生什么？为什么这是个"静默失败"？（§4.3）
5. 忘了给 `/auth/token` 配 `permitAll()` 会怎样？为什么？（§5.1）
6. `RolesConverter` 里漏了 `"ROLE_" + r` 会有什么症状？为什么？（§5.3）
7. 为什么 WebFlux 里不能用 `SecurityContextHolder`（不带 Reactive 的）？（§5.6）

### 7.3 一句话收束

> **token 是"自己带着证据的通行证"——信息在里面，签名保证它没被改过；而"它还能不能用"要靠你自己去查。**

### 7.4 下一钩子

现在你会签发和校验 JWT 了。但有个问题一直挂着：

> **密钥怎么换？用户登出了、token 被偷了怎么办？**

JWT 是**无状态**的——**发出去就收不回来**。这是它最大的优点，也是它最大的麻烦：

- 用户点了"登出"，但那张 token 在过期前**依然有效**——怎么办？
- 密钥泄露了，怎么**不停服**地换掉？
- 企业客户说"我们的 token 由我们的 IdP 签发"——怎么接？

**下 00 篇**：[05-密钥治理：轮换、JWKS与IdP](05-密钥治理：轮换、JWKS与IdP.md) —— `kid` 是怎么让校验方知道该用哪把钥匙的、轮换的完整四阶段、吊销名单、以及接入外部 IdP。


### 7.5 学完本篇的下钻地图（基础正本到此毕业）

本篇是 JWT 的**基础正本**：造密钥 → 签发 → 三层校验 → 接回 Security。往下的路按需取用——每一站只解决一个"本篇刻意留白"的问题：

| 站 | 去哪 | 补什么 |
|----|------|--------|
| 1 | **[教程 08-SpringSecurity工程/05-密钥治理：轮换、JWKS与IdP]** | 坑二切了非对称之后："钥匙怎么发（JWKS）、怎么换（轮换四阶段）、token 收不回（吊销名单）怎么破局" |
| 2 | **[教程 08-SpringSecurity工程/06-多租户隔离：tenantId与fail-closed]** | 坑三说 `tenantId` 可以进 claims——进去之后怎么保证"读不到/读错租户即失败" |
| 3 | **[教程 08-SpringSecurity工程/07-方法级安全：@PreAuthorize与表达式]** | `hasRole` 挡在端点外；方法级注解把权限检查钉进业务方法内部 |
| 4 | **[教程 08-SpringSecurity工程/08-安全上下文与自定义认证]** | §6.1 留白的那段"签发前的真认证"：查库、BCrypt 哈希、防枚举 |
| 5 | **[教程 08-SpringSecurity工程/09-安全审计与攻击面]** | token 发出去之后：审计记什么、五类攻击、出事后第一小时 |
| 6 | **[教程 08-SpringSecurity工程/10-Agent场景的四条身份链路]** | 本篇的 JWT 放进 Agent 系统：进站一条、出站三条，四种凭证各归各位 |
| 7 | **[教程 08-SpringSecurity工程/12-测试与排错手册]** | §6.4 排查表的完整正本：401/403 排错决策树与测试矩阵 |


## 延伸阅读

> **遇到阻塞？→ [教程 08-SpringSecurity工程/08-安全上下文与自定义认证]**：本篇的 `FakeAuthenticator` 是写死账号。真实项目要查库、要密码哈希——08 篇讲。
>
> **想深入？→ [教程 03-WebFlux与响应式编程/01-Reactor核心]**：`Mono`/`flatMap`/`defaultIfEmpty` 的语义——本篇 §5.5、§6.1 反复用到的机制。

## 变更史

- **2026-10-04 新建**：本篇融合原「附录 26-JWT与令牌工程」00-02 篇的核心知识（该夹已删除，原文存 git 历史），按 Security 主线重写并接回安全链。`JwtClaimsSet.Builder`、`JwtTimestampValidator`、`DelegatingOAuth2TokenValidator`、`JwtClaimValidator`、`JwtIssuerValidator`、`ReactiveJwtDecoder`、`NimbusJwtEncoder`、`NimbusReactiveJwtDecoder`、`JwtAuthenticationToken`、`ReactiveSecurityContextHolder` 签名均经本地 jar `javap` 实证。
- **2026-10-04 修订**：代码组织改为 `src/main/java/test/test26/` + `src/test/java/test/test26/test/` 形态（对齐 00 篇口径）；§2.1 原本是一个 `public static void main` 的独立探针类 `KeyLab`，现改为"临时 `@Test`，看完即删"，与全系列"点绿三角、控制台看结果"的形态一致。
- **2026-10-04 修订（二）**：新增 §4.6「验不过会怎样：失败链与那个统一的 401」。四步失败链经源码实证——`JwtTimestampValidator` 返回 `failure` 结果（**不抛异常**）→ `NimbusReactiveJwtDecoder.validateJwt` 抛 `JwtValidationException` → `JwtReactiveAuthenticationManager.onError` 翻译成 `InvalidBearerTokenException`（**这一步是 `JwtException`(RuntimeException) → `AuthenticationException` 的关键翻译**）→ `AuthenticationWebFilter.onErrorResume` 走 401 并**终止过滤器链**。附"三条校验失败出口对外都是 401"对照表 + 两个自定义落点（校验器链 / 认证入口点，均不在授权侧）。
- **2026-10-04 修订（三）**：开篇定位块补「本篇五步」地图表——起因是读者读完 §4 校验后回头问"token 怎么签发、在文档哪一节"，说明开篇只有"三段结构 → 签发 → 三层校验"这样的一句话说辞、**没有把步骤对齐到章节号**。现以表格列出五步各自的章节位置与产出（**"② 签发 token" 明确标在 §3**），开篇即可定位。
- **2026-10-04 修订（四）**：§6.1 补「签发要验密码，校验又说不用查库——矛盾吗？」——原稿只在 `FakeAuthenticator` 的一句 javadoc 里带过"真实项目是查库 + 哈希比对"，把读者最自然的追问（**"那为什么校验不用查库？两次验证的关系是什么？"**）留到了篇末延伸阅读。现就地给出"两次验证发生在不同时刻"对照表（**签发时查一次证明"你是你" / 之后每次请求只验签名证明"这张凭证没被伪造"**），并说明"签发查一次、之后都不查"正是 JWT 相对 session 要买的东西；`FakeAuthenticator` 省掉的只是"查库"这一半形状，完整的账号体系指向 08 篇 §4。
- **2026-10-23 深化**：新增 §6.5「新手第一坑 ×3」（时钟偏移 / HS256 一把密钥走天下 / 把 JWT 当会话存储，各按"症状 → 为什么 → 第一动作"组织）与 §7.5「学完本篇的下钻地图」（七站锚点）。行为结论经 /tmp 单文件 java 实证：默认 60 秒容忍放行"过期 30 秒"的 token、校验方偏移 120 秒时 60 秒 TTL token 落地即过期（含 `Jwt expired at` / `Jwt used before` 错误原文）、共享密钥可签 `roles=[ADMIN]` 任意身份且校验端无法区分、塞满载荷 2855 字符且手机号/身份证 Base64 解码明文可见；`NimbusJwtDecoder.withPublicKey/withJwkSetUri`、`NimbusJwtEncoder.withKeyPair` 经本地 jar `javap` 实证。
