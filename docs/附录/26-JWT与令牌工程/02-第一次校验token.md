# 附录 26：JWT 与令牌工程 — 02-校验：证明没被改过

> **定位**：上一篇你会签发 token 了。这一篇做另一半——**收到一条 token，怎么判断它能不能信**。你会亲手验证签名、检查有效期，也会明白一件初学者最容易忽略的事：**验签通过 ≠ 可以信任**。
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]、[附录 26/01-第一次签发token]。**本篇直接建立在 01 篇的代码上**——你会用 01 篇签出来的那条 token 做验证实验。
>
> **API 口径**：Spring Security 7.1.0（Spring Boot 4.1.0 管理；所有签名经本地 jar `javap` 实证）、Java 21。
>
> **动手方式**：同 01 篇，用独立可运行的 Java 类，不依赖 Spring 容器。**接进 Spring Boot 项目是 03 篇的事。**


## 1. 校验要做三件事，不是一个

很多人以为"校验 JWT"就是"验一下签名"。**不是。校验是三层，缺任何一层都留下一个具体的漏洞**：

```mermaid
flowchart TB
    T["收到一条 token"] --> L1{"① 签名对不对？"}
    L1 -->|"不对"| X1["❌ 拒绝<br/>（伪造 / 改过 / 密钥不对）"]
    L1 -->|"对"| L2{"② 内容检查过了吗？<br/>exp / iss / aud"}
    L2 -->|"不过"| X2["❌ 拒绝<br/>（过期 / 别人签的 / 不是给我的）"]
    L2 -->|"过"| L3["③ 读出信息<br/>sub / roles"]
    L3 --> OK["✅ 通过，知道是谁了"]

    style L1 fill:#ffcdd2
    style L2 fill:#fff9c4
    style L3 fill:#c8e6c9
```

| 层 | 回答什么问题 | 漏掉的后果 |
|----|------------|-----------|
| **① 验签** | "这条 token 是不是有密钥的人签的？" | 攻击者自签一条 `{"sub":"管理员"}` 直接通过 |
| **② 检查内容** | "过期了吗？是我签的吗？是给我用的吗？" | 过期 token 永久可用 / 别人的 token 能登进来 |
| **③ 读信息** | "这条 token 代表谁？" | 业务代码拿不到身份 |

**本篇的顺序就是这三层。** 其中**第 ① 层框架帮你做了**，**第 ② 层最容易漏**——这是全篇的重点。


## 2. 第一层：验签（框架帮你做，但你要知道它在做什么）

### 2.1 验签的动作，其实就是 01 篇的反向操作

回想 01 篇你做的事：

```text
签名 = HMAC(密钥, "第一段.第二段")
```

**验签就是把这件事再做一遍，然后对比**：

```text
服务器收到 token，拆成三段 [H] [P] [S]
❶ 用自己手上的密钥，对 "H.P" 算一次 HMAC → 得到 S'
❷ 比对 S' 和收到的 S
   ├─ 相等 → 签名有效，内容没被改过
   └─ 不等 → 拒绝
```

**就这么简单。** 没有任何魔法——**攻击者算不出 S'，因为他没有密钥**。

我们用命令行走一遍这个过程，你会更踏实（**这条 token 来自 01 篇 §4 的手工拼接**）：

```bash
# 假设收到这样一条 token（H.P.S 三段）
TOKEN='eyJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJkZW1vLWFwcCIsInN1YiI6IjEwMDEifQ.Ct1HhLFWDu2SYD4Nb5Z09RFwWNrK5uxltCXfWAQng8M'

# 拆出前两段和签名
SIGNING_INPUT=$(echo "$TOKEN" | cut -d. -f1,2)
RECEIVED_SIG=$(echo "$TOKEN" | cut -d. -f3)

# 用密钥重算一次（这里用演示密钥 "my-secret"）
RECOMPUTED=$(echo -n "$SIGNING_INPUT" | openssl dgst -sha256 -hmac "my-secret" -binary | base64 | tr '+/' '-_' | tr -d '=')

echo "收到的签名：$RECEIVED_SIG"
echo "重算的签名：$RECOMPUTED"
[ "$RECOMPUTED" = "$RECEIVED_SIG" ] && echo "✅ 签名一致，内容没被改过" || echo "❌ 签名不一致，拒绝"
# 预期：两行签名完全一样，打印 "✅ 签名一致，内容没被改过"
```

### 2.2 亲手篡改一次，看它怎么被抓

**这是理解验签最好的方式。** 把 Payload 改了，签名不动：

```bash
# 改 Payload：把用户从 1001 改成 9999，签名还是原来那个
SIGNING_INPUT='eyJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJkZW1vLWFwcCIsInN1YiI6Ijk5OTkifQ'
RECEIVED_SIG='Ct1HhLFWDu2SYD4Nb5Z09RFwWNrK5uxltCXfWAQng8M'   # 这是对着 1001 算出来的

RECOMPUTED=$(echo -n "$SIGNING_INPUT" | openssl dgst -sha256 -hmac "my-secret" -binary | base64 | tr '+/' '-_' | tr -d '=')
echo "重算的签名：$RECOMPUTED"
echo "token 里带的：$RECEIVED_SIG"
# 预期：两个完全不同 → 篡改被发现
```

**结论：改了内容，签名就对不上了。** 这就是 JWT 防篡改的全部机制。

### 2.3 在 Java 里验签：一个 decoder 就够

Spring Security 把上面那些步骤包成了一个对象——**`ReactiveJwtDecoder`**（我们项目是 WebFlux，所以用响应式版本）。

```java
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;              // ★ javap 实证
import org.springframework.security.oauth2.jwt.Jwt;                          // ★ javap 实证
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;           // ★ javap 实证
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;     // ★ javap 实证
import reactor.core.publisher.Mono;

SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");      // 与签发时同一把密钥

ReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
        .withSecretKey(key)                      // ★ javap 实证：withSecretKey(SecretKey)
        .macAlgorithm(MacAlgorithm.HS256)        // ★ javap 实证：必须与签发时一致
        .build();

Mono<Jwt> result = decoder.decode(token);        // ★ javap 实证：Mono<Jwt> decode(String)
```

**验签失败会怎样？** `decode` 返回的 `Mono` 会以错误终止，抛出 `JwtException` 家族。我们下一篇再细讲异常处理，这里先看它长什么样（`javap` 实证）：

```text
JwtException                    ← 所有 JWT 相关错误的根
  └─ BadJwtException            ← token 本身有问题（格式错、签名不对、内容校验不过）
       └─ JwtValidationException ← 内容校验失败，能拿到"具体哪条没过"
```

> **术语前缀**：`decode` = 解码 + 校验。**它不只是"解开"**，解开的同时会验签——所以方法名虽然叫 decode，实际干了"验签"这件事。

### 2.4 一个必须避开的坑：用响应式版本

Spring Security 同时给了两个 decoder：

| 类 | 返回 | 该用哪个 |
|----|------|---------|
| `JwtDecoder` | `Jwt`（直接返回结果） | ❌ **阻塞**——会占用当前线程 |
| `ReactiveJwtDecoder` | `Mono<Jwt>` | ✅ **WebFlux 项目用这个** |

**为什么`JwtDecoder`不能用在 WebFlux 里**：WebFlux 用很少的几个线程（EventLoop）调度所有请求。`JwtDecoder` 会在这些线程上**同步等待**，一旦验签耗时（比如需要请求远程公钥），**这个线程上排队的所有请求全部卡住**。

**一个常见的错误尝试**：

```java
// ❌ 想"包装一下就能用了" —— 其实没用
JwtDecoder syncDecoder = NimbusJwtDecoder.withSecretKey(key).build();
Mono<Jwt> stillBlocking = Mono.fromCallable(() -> syncDecoder.decode(token));
```

**为什么这样写还不行**：`Mono.fromCallable` 只是把这段代码包成 `Mono`，**执行它的仍然是当前线程（EventLoop）**。要真正解决得再配 `subscribeOn(boundedElastic)`——但那等于给每个请求多排一次队，**纯属自找麻烦**。

**直接用 `ReactiveJwtDecoder` 是唯一正确的解法**，它内部走的是非阻塞路径。


## 3. 第二层：检查内容（最容易漏的一层）

**验签通过了，只说明"这条 token 确实是我签的、没被改过"。**

**它不说明**：

- ❌ 还没过期
- ❌ 是发给我的
- ❌ 我该接受这个签发方

**这三件事都要单独检查。** 这是初学者最大的盲区——很多人以为"验签过了就放行"，于是留下真实漏洞。

### 3.1 先看一个真实的攻击场景

假设你只做验签，不做内容检查。考虑这个情况：

**你的系统有两个环境：测试环境和生产环境，它们共用同一把密钥**（这是很常见的偷懒做法）。

- 攻击者在**测试环境**注册了一个普通账号
- 测试环境给他签了一条 token（签名完全正确，因为用的是同一把密钥）
- 攻击者拿着这条 token 去请求**生产环境**
- 生产环境验签 → **通过**（同一把密钥，签名当然对）
- **攻击者进入了生产环境**

**这个漏洞靠什么堵？** 靠检查 `iss`（签发方）——生产环境的 token 里 `iss` 应该是生产环境的值，测试环境签的 token `iss` 不对，应该拒绝。

**但前提是你真的去检查了。** 光在签发时写 `iss` 是没用的——**写了不检查等于没写**。

### 3.2 有效期（`exp`）：最基础的一条

**先说一个反直觉的默认行为，务必注意**：

> **Spring Security 默认允许 token 没有 `exp`。** 也就是说，如果一条 token 不含 `exp` 字段，**它永远不会过期**。

这个默认值是可以改的，我们稍后处理。**先记住这条纪律**：

> **如果你的系统签发时总会带 `exp`，那校验侧应该要求 `exp` 必须存在**——否则攻击者可以尝试构造一条没有 `exp` 的 token 来绕过有效期检查。

**关于时钟**：签发方和校验方是两台机器，**它们的时钟不可能完全一致**。如果一台快 30 秒、另一台慢 30 秒，那么 `exp` 的判断就会出偏差。

**Spring Security 的默认处理是"容忍 60 秒偏差"**——即 `exp` 过了 60 秒内仍算有效。这个默认值在绝大多数场景下是合适的。

**但它带来一个约束**（这点很重要）：

> **如果你的 token 有效期只有 30 秒，而容忍的时钟偏差是 60 秒**，那么在一台时钟偏差大的机器上，这条 token 可能"刚签发就判定过期"，也可能"过期后还能再用 60 秒"。

**所以实践上：access token 的有效期要显著大于时钟偏差容忍度**（15 分钟 vs 60 秒，差一个数量级）。这就是 01 篇 §4.5 说"15 分钟"的另一层原因。

### 3.3 签发方（`iss`）：防止"别人的 token 拿来用"

**这里有一个必须讲透的陷阱**：

> **用 `withSecretKey(...)` 构建的 decoder，完全不检查 `iss`。**

意思是——**只要签名对，无论 `iss` 写的是什么，它都放行**。

在单机小项目里（只有你的系统用这把密钥）看不出问题。**一旦密钥是共享的**（比如上节说的测试/生产共用，或者多个系统共用），漏洞立刻就暴露了。

**所以必须自己补上 `iss` 检查**：

```java
import java.util.List;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;              // ★ javap 实证
import org.springframework.security.oauth2.jwt.Jwt;                              // ★ javap 实证
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;               // ★ javap 实证
import org.springframework.security.oauth2.jwt.JwtValidators;                    // ★ javap 实证

// 把"默认检查"和"iss 检查"组合起来
OAuth2TokenValidator<Jwt> validator = JwtValidators.createDefaultWithValidators(
        List.of(new JwtIssuerValidator("demo-app")));     // ★ javap 实证：JwtIssuerValidator(String)

decoder.setJwtValidator(validator);                       // ★ javap 实证：覆盖式设置
```

**`createDefaultWithValidators(List)` 是什么**（`javap` 实证）：它把默认检查（有效期、`nbf`）和你传入的检查**组合**在一起，一次设置。

### 3.4 受众（`aud`）：防止"给 A 的 token 调 B"

**`aud` 是"这条 token 是发给谁用的"。**

**为什么它重要**：假设你的系统有两个服务：

- **A 服务**（低权限）：查询公开信息
- **B 服务**（高权限）：修改配置

如果两个服务**都接受**同一条 token，那么攻击者拿着"本来给 A 的 token"就能去调 B 的高权限接口。**`aud` 就是把 token 钉死在一个具体服务上的手段。**

```java
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import java.util.List;

// aud 是 List（01 篇 §3.1 讲过），所以判据是"包含目标受众"
OAuth2TokenValidator<Jwt> audValidator = new JwtClaimValidator<List<String>>(
        "aud",
        aud -> aud != null && aud.contains("my-api"));     // ★ javap 实证：JwtClaimValidator(String, Predicate)
```

**判断要不要校验 `aud`**：

> **你的系统里有两个以上会校验 JWT 的服务吗？有 → 必须校验 `aud`。**

单服务场景可以先不做，**但在做决定前想清楚**：将来会不会长出第二个服务？大多数系统都会。

### 3.5 把检查组合起来

**这里有一个高频错误必须先说**：

> **`setJwtValidator` 是"覆盖式"，不是"追加式"。** 设两次，只有最后一次生效。

```java
// ❌ 错误：只有最后一行生效，前面的检查全丢了
decoder.setJwtValidator(new JwtIssuerValidator("demo-app"));
decoder.setJwtValidator(new JwtAgeValidator(...));      // 这条把上面的挤掉了
```

**正确做法：把所有检查组合成一个，一次设置。**

```java
import java.time.Duration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;      // ★ javap 实证
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;

OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
        // ① 时间检查：exp 必须存在，容忍 30 秒时钟偏差
        buildTimeValidator(Duration.ofSeconds(30)),
        // ② 签发方：必须是我认可的那个
        new JwtIssuerValidator("demo-app"),
        // ③ 受众：必须是发给我的
        new JwtClaimValidator<List<String>>("aud",
                aud -> aud != null && aud.contains("my-api"))
);

decoder.setJwtValidator(validator);          // ★ 一次设入
```

**`DelegatingOAuth2TokenValidator` 的语义**（`javap` 实证）：**全部通过才算通过**，任何一个失败立即返回失败——也就是"与"的关系，按顺序检查、短路返回。

### 3.6 强制要求 `exp` 存在

回到 3.2 说的默认行为。要改掉它：

```java
import java.time.Duration;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;    // ★ javap 实证

JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
timeValidator.setAllowEmptyExpiryClaim(false);      // ★ javap 实证：默认是 true，改成 false

// 注意：★ 你必须把改了设置的 timeValidator 放进组合里
//      如果你用 createDefaultWithValidators(...)，它会创建自己的默认时间校验，
//      你改的那个不会生效 —— 这是另一种"配了不生效"
```

**`setAllowEmptyExpiryClaim(false)` 的含义**：`exp` 字段**必须存在**，不存在就判失败。

**这条纪律的用处**：它把"没有 `exp` 的 token"从"永久有效"变成"直接拒绝"。**这是一个从"开放"改成"收紧"的开关，值得默认打开。**


## 4. 第三层：读出信息（业务代码的事）

三层都过了之后，从 `Jwt` 对象上读业务字段。

### 4.1 七个标准字段都有专用方法

`javap` 实证，`Jwt` 实现的接口上正好有七个方法对应七个标准字段：

```text
// ★ javap 实证（spring-security-oauth2-jose-7.1.0.jar）
URL          getIssuer()       // iss
String       getSubject()      // sub     ← 最常用的一个
List<String> getAudience()     // aud
Instant      getExpiresAt()    // exp
Instant      getNotBefore()    // nbf
Instant      getIssuedAt()     // iat
String       getId()           // jti
```

**非标准字段**（你在 01 篇自己加的 `name`、`roles`）走另外三个方法：

```text
// ★ javap 实证（spring-security-oauth2-core-7.1.0.jar，ClaimAccessor）
String            getClaimAsString(String name)        // 读字符串
List<String>      getClaimAsStringList(String name)    // 读字符串列表
<T> T             getClaim(String name)                // 读任意类型
Map<String,Object> getClaims()                         // 读全部
```

**用法**：

```java
String userId = jwt.getSubject();                       // 标准字段，用专用方法
String name = jwt.getClaimAsString("name");             // 自定义字段
List<String> roles = jwt.getClaimAsStringList("roles"); // 自定义列表字段
```

### 4.2 把 Jwt 翻译成你自己的对象

**不建议**让业务代码到处 `jwt.getClaimAsString(...)`。**建议**在边界处翻译成一个领域对象：

```java
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * 领域身份对象：把 JWT 的内容翻译成业务语义。
 * 好处：业务代码不用认识 Jwt 这个类型，将来换认证方式时改动面收敛在这里。
 */
public record UserIdentity(
        String userId,
        String tenantId,
        Set<String> roles,
        Instant expiresAt
) {
    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    /** 从已校验的 Jwt 构建 —— 只在这一个方法里碰 Jwt 类型 */
    public static UserIdentity from(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        return new UserIdentity(
                jwt.getSubject(),
                jwt.getClaimAsString("tenantId"),
                roles == null ? Set.of() : Set.copyOf(roles),     // ★ 缺失时给空集，不是 null
                jwt.getExpiresAt()
        );
    }
}
```

**那个 `roles == null ? Set.of() : ...` 是有意为之**：`getClaimAsStringList` 对不存在的字段返回 `null`。如果在翻译层不处理，业务代码里就得到处判空——**在边界处收敛成空集，比到处防 NPE 干净**。

### 4.3 把错误信息处理清楚

验签或内容检查失败时，**异常里带着有用的细节**——但要小心用。

```java
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;

decoder.decode(token)
        .onErrorMap(JwtException.class, ex -> {
            if (ex instanceof JwtValidationException ve) {
                // ★ javap 实证：JwtValidationException.getErrors()
                //   能拿到"具体哪条检查失败了"，比如 aud 不匹配、已过期
                ve.getErrors().forEach(e ->
                        log.warn("token 校验失败 code={} desc={}",
                                e.getErrorCode(), e.getDescription()));   // ★ javap 实证：OAuth2Error
            }
            return new UnauthorizedException("凭证无效");
        });
```

**这里有一条纪律**：

> **详细的失败原因记进日志（便于排障），但不要回给客户端。**

**为什么**：`getErrors()` 会明确告诉你"是 `aud` 不匹配"还是"已过期"。对你是排障利器，**对攻击者是免费情报**——他能据此知道该改哪个字段再试一次。客户端只该收到一句笼统的"凭证无效"。

**还有一个必须知道的细节**：

> **`decode` 虽然声明 `throws JwtException`，但它返回的是 `Mono`。异常是在"订阅时"以错误形式出现的，不是方法调用时抛出。**

所以 **`try/catch` 包住 `decode()` 是无效的**：

```java
// ❌ 这样 catch 不到任何东西
try {
    Mono<Jwt> m = decoder.decode(token);
} catch (JwtException e) { ... }

// ✅ 用响应式的错误处理
decoder.decode(token).onErrorMap(...);
```


## 5. 完整可运行的校验程序

把上面各步拼成完整程序（**与 01 篇的签发程序配对使用**）：

```java
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;

/**
 * 最小可运行的 JWT 校验示例。
 * 用法：把 01 篇签出来的 token 传进来。
 */
public class VerifyTokenDemo {

    public static void main(String[] args) {
        String token = args[0];       // 命令行传入 01 篇签出来的 token

        byte[] keyBytes = Base64.getDecoder().decode(System.getenv("JWT_SECRET"));
        if (keyBytes.length < 32) {
            throw new IllegalStateException("密钥太短：需要 ≥32 字节");
        }
        SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");

        // ① 造 decoder（与签发端同一密钥、同一算法）
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        // ② 时间校验：要求 exp 必须存在，容忍 30 秒时钟偏差
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);        // ★ 没有 exp 就拒绝

        // ③ 把三组校验组合起来，一次设入
        //    注意：setJwtValidator 是覆盖式，所以必须组合成一个
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                timeValidator,
                new JwtIssuerValidator("demo-app"),           // iss 必须是我认可的
                new JwtClaimValidator<List<String>>("aud",    // aud 必须是发给我的
                        aud -> aud != null && aud.contains("my-api"))
        );
        decoder.setJwtValidator(validator);

        // ④ 校验并读取
        decoder.decode(token)
                .doOnNext(jwt -> {
                    System.out.println("✅ 校验通过");
                    System.out.println("用户 ID (sub)：" + jwt.getSubject());
                    System.out.println("签发方 (iss)：" + jwt.getIssuer());
                    System.out.println("过期时间 (exp)：" + jwt.getExpiresAt());
                    System.out.println("自定义字段 name：" + jwt.getClaimAsString("name"));
                })
                .onErrorMap(ex -> {
                    System.out.println("❌ 校验失败：" + ex.getMessage());
                    // ★ 详细原因只记日志，不回给客户端
                    if (ex instanceof org.springframework.security.oauth2.jwt.JwtValidationException ve) {
                        ve.getErrors().forEach(e ->
                                System.out.println("   具体原因：" + e.getErrorCode()
                                        + " - " + e.getDescription()));
                    }
                    return ex;
                })
                .block();     // ★ 学习态：这里用 block() 是为了看到输出。
                              //   在 WebFlux 的生产代码里绝不能 block —— 03 篇讲正确接法
}
```

**跑完对照预期输出**：

```text
✅ 校验通过
用户 ID (sub)：1001
签发方 (iss)：demo-app
过期时间 (exp)：2026-10-03T...
自定义字段 name：张三
```

### 5.1 三个实验，亲眼看到检查生效

**实验一：改一个字节，看验签失败**

```bash
# 把 token 的最后一个字符改掉（签名段被动过）
./verify.sh "eyJhbGci...eyJpc3M...AokDxyFtH6rbkDv7zevLFgfe38e3byEyMQpj29cchDsX"
# 预期：❌ 校验失败：凭证无效
```

**实验二：过期 token**

把 01 篇签发程序的 `expiresAt` 改成过去的时间：

```java
.expiresAt(now.minus(Duration.ofMinutes(1)))    // 一分钟前就过期了
```

用它签一条 token，再拿去校验：

```text
# 预期：❌ 校验失败，具体原因里能看到"过期"
```

**实验三：改签发方**

把 01 篇的 `.issuer("demo-app")` 改成 `.issuer("someone-else")`，重新签一条：

```text
# 预期：❌ 校验失败 —— JwtIssuerValidator 拦住了
# 这验证了 §3.3 说的"iss 检查确实在工作"
```

**这三个实验做完，"三层校验"就不是抽象概念了，是你亲眼见过的东西。**


## 6. 我们走到了哪

**这一篇你学到了**：

| 概念 | 一句话 |
|------|--------|
| **校验三层** | 验签 → 检查内容 → 读信息；**任何一层都不能省** |
| **验签的动作** | 用密钥重算签名再比对；攻击者没有密钥所以算不出 |
| **`ReactiveJwtDecoder`** | WebFlux 必须用它；`JwtDecoder`（同步版）会阻塞 EventLoop |
| **`Mono.fromCallable` 救不了** | 它只是包了一层，执行仍在当前线程 |
| **`iss` 陷阱** | `withSecretKey` 构建的 decoder **不检查 `iss`**，必须自己补 |
| **`aud`** | 两个以上服务校验 JWT 就必须检查，防"给 A 的 token 调 B" |
| **`exp` 默认宽松** | 默认允许没有 `exp`（= 永不过期），应改成 `setAllowEmptyExpiryClaim(false)` |
| **`setJwtValidator` 是覆盖式** | 设两次只有最后一次生效；多个检查必须组合后一次设入 |
| **`DelegatingOAuth2TokenValidator`** | 组合多个检查器，全过才过 |
| **时钟偏差** | 默认容忍 60 秒；**token 有效期要显著大于它**（所以是 15 分钟不是 30 秒） |
| **异常详情** | `getErrors()` 记日志，**不回客户端**（避免给攻击者情报） |
| **异常在订阅时出现** | `try/catch` 包 `decode()` 无效，要用 `onErrorMap` |

### 三个确认问题

不看上文，试着回答：

1. 校验的三层分别是什么？只做第一层（验签）会留下什么具体漏洞？（§1 / §3.1）
2. 为什么用 `withSecretKey` 构建的 decoder 必须额外补 `iss` 检查？举一个不做这件事会出事的场景。（§3.3）
3. `setJwtValidator` 设两次会怎样？如果你要同时检查有效期、`iss`、`aud`，该怎么写？（§3.5）
4. 为什么 token 有效期要"显著大于"时钟偏差容忍度？（§3.2）
5. 校验失败时，为什么详细原因要记日志但不回给客户端？（§4.3）

**下一篇**：[03-接进 Spring Boot 项目](03-接进SpringBoot项目.md) — 把签发和校验放进一个真实的 Spring Boot 应用，保护你的接口，并理解 401 和 403 的区别。


> **发现一个反直觉的地方？** 这一篇有好几个"默认行为和安全直觉相反"的点（`exp` 默认不强制、`iss` 默认不检查）。这不是框架设计得不好——而是**框架把"要不要检查"交给你决定**，因为它不知道你的部署场景。**默认宽松、要你显式收紧**，这是安全框架的常见取舍。**记住这条，你以后遇到"为什么没拦住"时，先想"是不是我没显式打开它"。**
