# 附录 26：JWT 与令牌工程 — 02-第一次校验 token

> **定位**：上一篇你会签 token 了。这一篇做另一半——**收到一条 token，怎么判断它能不能信**。你会亲手验证签名、检查有效期和签发方，也会亲眼看到一件初学者最容易忽略的事：**验签通过 ≠ 可以信任**。
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]、[附录 26/01-第一次签发token]。**本篇直接建立在 01 篇的代码上**——用的密钥、`iss`、`aud` 全部沿用 01 篇。
>
> **怎么"看到结果"**：本篇代码全部是 `src/test/java/test/test26/test/Test02.java` 里的方法（**不是**独立 `main` 程序，也**不是**"起服务 + curl"）。**你点绿三角就能跑，控制台就能看到输出**。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点某个 `@Test` 方法左边的绿色三角；或命令行 `mvn test -Dtest='test.test26.test.Test02#test01'` |
> | **看输出** | 方法里的 `System.out.println` 打在控制台。**每一步都告诉你该看到什么** |
> | **前置条件** | ① `pom.xml` 已加 `spring-boot-starter-oauth2-resource-server`（**01 篇 §2**，没加就补）；② 环境变量 `JWT_SECRET` 已设（01 篇 §3.4 生成的 32 字节密钥的 Base64），配置项 `app.jwt.secret: ${JWT_SECRET}` 已写进 `application-test26.yaml`（01 篇 §3.5） |
> | **API 口径** | Spring Security 7.1.0（Spring Boot 4.1.0 管理；所有签名经本地 jar `javap` 实证）、Java 21 |


## 1. 校验要做三件事，不是一个

很多人以为"校验 JWT"就是"验一下签名"。**不是。校验分三层，缺任何一层都留下一个具体的漏洞**：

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

**本篇的十个方法就是沿着这三层走的**——其中**第 ① 层框架帮你做了**，**第 ② 层最容易漏**，是全篇重点：

| 方法 | 演示什么 | 你会看到什么 |
|------|---------|------------|
| `test01` | 解开一条自己签的 token | **校验通过**，打印出 `sub` / `iss` / `aud` / `roles` |
| `test02` | 亲手重算签名 | 自己算的 HMAC **和 token 第三段一模一样** |
| `test03` | 篡改一个字符 | `BadJwtException` |
| `test04` | `iss` 陷阱 | 默认 decoder **放行了别人签发的 token** |
| `test05` | `exp` 缺失 | 默认 decoder **放行了永不过期的 token** |
| `test06` | 时钟容忍度 | 已经过期 2.5 秒的 token **仍然通过** |
| `test07` | `setJwtValidator` 覆盖式 | 设两次，**只有最后一次生效** |
| `test08` | 组合三个校验器 | `iss` / `aud` 不对时**分别**被拦 |
| `test09` | 读出并翻译身份 | 得到一个 `UserIdentity` 领域对象 |
| `test10` | 异常详情 | `try/catch` **捕不到**；`block()` 时才抛，能拿到失败明细 |


## 2. 把 Test02.java 建起来

> **先确认依赖已加**：本篇的 `NimbusReactiveJwtDecoder` / `JwtEncoder` / `JwtClaimsSet` 全都来自 `spring-boot-starter-oauth2-resource-server`。**如果你跳过了 01 篇 §2 的加依赖那一步，现在补**——否则下面的 import 全会显示"找不到符号"。**一个 starter 同时管签发端和校验端**，不用再加第二个。

**文件路径**：`src/test/java/test/test26/test/Test02.java`。**先写骨架**——注解、配置注入、三个小工具（`key()` / `decoder()` / `sign()`）：

```java
package test.test26.test;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test02 {

    // ★ 与 01 篇签发时用的 iss / aud 保持一致 —— 校验端要比的就是这两个值
    private static final String ISS = "https://auth.example.com";
    private static final String AUD = "my-api";

    private final String secretBase64;

    // ★ 构造器注入：从 application-test26.yaml 的 app.jwt.secret 读密钥（01 篇 §2.5 配的）
    public Test02(@Value("${app.jwt.secret}") String secretBase64) {
        this.secretBase64 = secretBase64;
    }

    /** 把配置里的 Base64 字符串还原成密钥对象 —— 签发和校验必须用同一把 */
    private SecretKeySpec key() {
        return new SecretKeySpec(Base64.getDecoder().decode(secretBase64), "HmacSHA256");
    }

    /** 造一个 decoder：这是本篇的主角，每层校验都加在它身上 */
    private NimbusReactiveJwtDecoder decoder() {
        return NimbusReactiveJwtDecoder.withSecretKey(key())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    /** 签约工具：给下面每个实验造"素材 token"（参数可空 = 故意不写某个字段） */
    private String sign(String issuer, String audience, Instant issuedAt, Instant expiresAt, String role) {
        JwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key())
                .algorithm(MacAlgorithm.HS256)
                .build();
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder()
                .subject("1001")
                .issuedAt(issuedAt);
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (audience != null) {
            builder.audience(List.of(audience));
        }
        if (expiresAt != null) {
            builder.expiresAt(expiresAt);            // ★ 传 null 就不写 exp —— test05 要用
        }
        builder.id(UUID.randomUUID().toString());
        if (role != null) {
            builder.claim("roles", List.of(role));
        }
        return encoder.encode(JwtEncoderParameters.from(builder.build())).getTokenValue();
    }

    /** 等价于 01 篇签发的那条"正常 token"：15 分钟有效、iss/aud 都对 */
    private String freshToken() {
        return sign(ISS, AUD, Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER");
    }
}
```

**这段骨架里最有信息量的三处**（先说清，后面每一步都在用）：

| 工具 | 它是干什么的 | 为什么这么写 |
|------|------------|------------|
| `key()` | 还原密钥 | 01 篇 §2.2 那条纪律：**签发和校验必须同一把密钥**，所以这里只留一个来源 |
| `decoder()` | 造校验器 | 只用 `withSecretKey` + `macAlgorithm`，**故意不额外配任何内容检查**——这样后面的实验才能看出"默认行为是什么" |
| `sign(...)` | 造素材 | 参数可空，是为了故意造出"没有 `exp`""`iss` 是别人的"这类**畸形 token** 来做对照实验 |

> **术语前缀**：`decoder` = 解码器，但它**同时干验签**——所以名字虽然叫 decode，真实动作是"解开 + 验签 + 内容校验"。

> **失败排查**：如果启动就报 `Could not resolve placeholder 'app.jwt.secret'`，说明 01 篇 §2.5 的 yaml 没配、或 `JWT_SECRET` 环境变量没设。


## 3. 第一层：验签（框架帮你做，但你要知道它在做什么）

### 3.1 先跑一次：一条正常 token 能过

**在 `Test02` 里加第一个方法**：

```java
    @Test
    void test01() {
        String token = freshToken();
        Jwt jwt = decoder().decode(token).block();      // ★ block() 是为了把 Mono 取出来看

        System.out.println("校验通过，拿到的身份：");
        System.out.println("  sub   = " + jwt.getSubject());
        System.out.println("  iss   = " + jwt.getIssuer());
        System.out.println("  aud   = " + jwt.getAudience());
        System.out.println("  exp   = " + jwt.getExpiresAt());
        System.out.println("  roles = " + jwt.getClaimAsStringList("roles"));
        System.out.println("全部 claims = " + jwt.getClaims());
    }
```

**跑 `test01`，你会看到**（实测输出）：

```text
校验通过，拿到的身份：
  sub   = 1001
  iss   = https://auth.example.com
  aud   = [my-api]
  exp   = 2026-10-03T13:15:09Z
  roles = [USER]
全部 claims = {sub=1001, aud=[my-api], roles=[USER], iss=https://auth.example.com, exp=2026-10-03T13:15:09Z, iat=2026-10-03T13:00:09Z, jti=97c555cb-858f-4860-9392-c817613aa880}
```

**两个必须记住的打印纪律**（01 篇 §3.1 讲过一遍，这里再落一次地）：

| 纪律 | 反例 | 正确写法 |
|------|------|---------|
| **不要 `println(jwt)`** | 打出来是 `org.springframework.security.oauth2.jwt.Jwt@626b0c56`，**零信息** | 打 `jwt.getClaims()`（内部 Map，有内容） |
| **按类型选读取方法** | 全部用 `getClaim("x")` 再强转 | 标准字段用专用方法（`getSubject()`），自定义字段用 `getClaimAsString()` |

### 3.2 `test02`：亲手重算一遍签名

**验签在框架里看不见，我们把它拆开做一遍**——就是 01 篇签发动作的反向操作：

```text
签名 = HMAC(密钥, "第一段.第二段")
```

**加方法**：

```java
    @Test
    void test02() throws Exception {
        String token = freshToken();
        String[] parts = token.split("\\.");

        // ★ 验签方要算的东西 = 前两段原文拼起来（注意：是 Base64 文本本身，不是解码后的内容）
        String signingInput = parts[0] + "." + parts[1];

        // 用自己的密钥，对"第一段.第二段"算一次 HMAC-SHA256 —— 这就是验签的核心动作
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(key());
        String recomputed = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));

        System.out.println("待验签内容(前两段) = " + signingInput);
        System.out.println("我自己重算的签名   = " + recomputed);
        System.out.println("token 里的第三段   = " + parts[2]);
        System.out.println("两段一致? " + recomputed.equals(parts[2]));
    }
```

**跑 `test02`，你会看到**（实测输出，你的 token 内容会不同）：

```text
待验签内容(前两段) = eyJraWQiOiJYT0JFZndLWnpaZ3ppV2ZxN3laemhFS05RZmloQk1pb0N6UmJObXFVSDBZIiwidHlwIjoiSldUIiwiYWxnIjoiSFMyNTYifQ.eyJzdWIiOiIxMDAxIiwiYXVkIjoibXktYXBpIiwicm9sZXMiOlsiVVNFUiJdLCJpc3MiOiJodHRwczovL2F1dGguZXhhbXBsZS5jb20iLCJleHAiOjE3OTEwMzMzMDksImlhdCI6MTc5MTAzMjQwOSwianRpIjoiNjM1NDZhYTItYjRlMC00NThkLTk4YmYtNGUwYTljZmNmYjhlIn0
我自己重算的签名   = oSWztkPAI3tES1QVFozV2VoI4J9PG5Zq5RBABqNCZSQ
token 里的第三段   = oSWztkPAI3tES1QVFozV2VoI4J9PG5Zq5RBABqNCZSQ
两段一致? true
```

**这四行就是验签的全部秘密**：

| 观察 | 含义 |
|------|------|
| 待验签内容是**前两段的 Base64 原文** | 不是解码后的 JSON——**签的是文本，不是对象** |
| 重算的签名和第三段**一模一样** | 因为双方用的是同一把密钥、同一种算法 |
| 攻击者**算不出**这一行 | 他没有密钥。他能改内容和签名的形状，但算不出能被服务器认可的签名 |

### 3.3 `test03`：篡改一个字符，看它怎么被抓

**这是理解验签最好的方式**——把第三段改掉，签名就对不上了：

```java
    @Test
    void test03() {
        String token = freshToken();
        // ★ 把最后一个字符换掉 —— 模拟攻击者动了一下签名段
        String tampered = token.substring(0, token.length() - 1)
                + (token.endsWith("A") ? "B" : "A");

        System.out.println("原 token 尾部 = " + token.substring(token.length() - 8));
        System.out.println("改后 token 尾部 = " + tampered.substring(tampered.length() - 8));

        try {
            decoder().decode(tampered).block();
            System.out.println("通过（不应该发生）");
        } catch (Exception e) {
            System.out.println("异常类 = " + e.getClass().getName());
            System.out.println("异常消息 = " + e.getMessage());
            System.out.println("是不是 JwtException 家族? " + (e instanceof JwtException));
        }
    }
```

**跑 `test03`，你会看到**（实测输出）：

```text
原 token 尾部 = H6e7-_bI
改后 token 尾部 = H6e7-_bA
异常类 = org.springframework.security.oauth2.jwt.BadJwtException
异常消息 = Failed to validate the token
是不是 JwtException 家族? true
```

**两个值得注意的点**：

1. **异常类是 `BadJwtException`，不是 `JwtValidationException`**——这是两种失败：**签名不对**（`BadJwtException`）和**内容校验不过**（`JwtValidationException`，它的父类正是 `BadJwtException`）。异常家族长这样（`javap` 实证）：

```text
JwtException                    ← 所有 JWT 相关错误的根（RuntimeException 子类）
  └─ BadJwtException            ← token 本身有问题：解析不了、签名不对、内容校验不过
       └─ JwtValidationException ← 内容校验失败，能拿到"具体哪条没过"
```

2. **异常消息很笼统**（`Failed to validate the token`）——这是**故意的**，框架不告诉你到底哪一步错了。想看细节要走 `JwtValidationException.getErrors()`（`test10` 演示）。

### 3.4 `decoder` 的规格（首次出现，一次给全）

上面三个方法用的每个 API，逐条 `javap` 实证自本地 `spring-security-oauth2-jose-7.1.0.jar`：

| 调用 | 签名（`javap` 实证） | 参数 | 返回 | 说明 |
|------|--------------------|------|------|------|
| 构造入口 | `static SecretKeyReactiveJwtDecoderBuilder withSecretKey(SecretKey)` | 对称密钥 | builder | 三选一入口（另有 `withPublicKey` / `withJwkSetUri`） |
| 指定算法 | `SecretKeyReactiveJwtDecoderBuilder macAlgorithm(MacAlgorithm)` | `MacAlgorithm.HS256` 等 | builder | **实测：不调它默认就是 `HS256`**，写了更明确 |
| 类型校验 | `SecretKeyReactiveJwtDecoderBuilder validateType(boolean)` | boolean | builder | 是否校验 Header 里的 `typ` |
| 构建 | `NimbusReactiveJwtDecoder build()` | — | decoder | |
| 设校验器 | `void setJwtValidator(OAuth2TokenValidator<Jwt>)` | 校验器 | **void** | ★ **覆盖式**，见 §4.4 |
| 解码+验签 | `Mono<Jwt> decode(String) throws JwtException` | token 字符串 | `Mono<Jwt>` | 接口上声明了 `throws`，但**异常不在这里抛**，见 §6.1 |

> **`throws JwtException` 是干什么的**：`JwtException` 继承 `RuntimeException`，所以编译器**不强制**你处理它。那句 `throws` 只是文档性声明——**真正的出错信号在 `Mono` 里**。

### 3.5 一个必须避开的坑：WebFlux 项目用响应式版本

Spring Security 同时给了两个 decoder，**选错会拖垮整个 WebFlux 服务**：

| 类 | 方法签名 | 返回 | 该用哪个 |
|----|---------|------|---------|
| `JwtDecoder` | `Jwt decode(String)` | 直接返回结果 | ❌ **阻塞**——占住当前线程 |
| `ReactiveJwtDecoder` | `Mono<Jwt> decode(String)` | `Mono<Jwt>` | ✅ **WebFlux 项目用这个** |

**为什么同步版不能用在 WebFlux 里**：WebFlux 只用很少几个线程（EventLoop）调度所有请求。`JwtDecoder` 会在这些线程上**同步等待**，一旦验签耗时（比如要请求远程公钥），**这个线程上排队的所有请求全部卡住**。

**一个常见的错误尝试**：

```java
// ❌ 想"包装一下就能用了" —— 其实没用
JwtDecoder syncDecoder = NimbusJwtDecoder.withSecretKey(key).build();
Mono<Jwt> stillBlocking = Mono.fromCallable(() -> syncDecoder.decode(token));
```

**为什么这样写还不行**：`Mono.fromCallable` 只是把这段代码包成 `Mono`，**执行它的仍然是当前线程（EventLoop）**。要真正解决得再配 `subscribeOn(boundedElastic)`——但那等于给每个请求多排一次队，**纯属自找麻烦**。

**直接用 `ReactiveJwtDecoder` 是唯一正确的解法**，它内部走的是非阻塞路径。

> **适用 / 不适用**：`NimbusReactiveJwtDecoder` 适用于对称密钥（HMAC）或公钥（RSA/EC）的 JWT 校验，也适用于 `jwk-set-uri` 远程公钥。**不适用**于不透明 token（opaque token）——那种 token 不是 JWT，只能拿去问签发方（introspection）。企业 IdP 场景见 [附录 26/06-企业IdP集成与JWKS]。


## 4. 第二层：检查内容（最容易漏的一层）

**验签通过了，只说明"这条 token 确实是我签的、没被改过"。**

**它不说明**：

- ❌ 还没过期
- ❌ 是发给我的
- ❌ 我该接受这个签发方

**这三件事都要单独检查。** 下面四个实验，每个都会让你看到"默认居然放行了"。

### 4.1 `test04`：`iss` 陷阱——默认 decoder 根本不看签发方

**这里有一个必须讲透的陷阱**：

> **用 `withSecretKey(...)` 构建的 decoder，完全不检查 `iss`。**
>
> 意思是——**只要签名对，无论 `iss` 写的是什么，它都放行**。

**做个实验证明它**。加方法：

```java
    @Test
    void test04() {
        // ① 同一把密钥，但 iss 写成别人的
        String alien = sign("https://evil.example.com", AUD,
                Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER");
        System.out.println("这条 token 的 iss = https://evil.example.com");

        // ② 默认 decoder：只验签，不检查 iss
        System.out.print("[默认 decoder]        -> ");
        try {
            System.out.println("通过！iss = " + decoder().decode(alien).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getSimpleName());
        }

        // ③ 显式补上 iss 检查
        NimbusReactiveJwtDecoder strict = decoder();
        strict.setJwtValidator(JwtValidators.createDefaultWithValidators(
                List.of(new JwtIssuerValidator(ISS))));

        System.out.print("[加了 iss 校验]       -> ");
        try {
            System.out.println("通过！iss = " + strict.decode(alien).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }

        System.out.print("[加了 iss 校验]自己的 -> ");
        try {
            System.out.println("通过！iss = " + strict.decode(freshToken()).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getSimpleName());
        }
    }
```

**跑 `test04`，你会看到**（实测输出）：

```text
这条 token 的 iss = https://evil.example.com
[默认 decoder]        -> 通过！iss = https://evil.example.com
[加了 iss 校验]       -> 拒绝 org.springframework.security.oauth2.jwt.JwtValidationException: The iss claim is not valid
[加了 iss 校验]自己的 -> 通过！iss = https://auth.example.com
```

**第二行是这一节的重点**——**签名完全合法、但签发方是别人的 token，默认 decoder 直接放行了**。

**这在单机小项目里看不出问题**（只有你的系统用这把密钥）。**一旦密钥是共享的**，漏洞立刻暴露：

```mermaid
sequenceDiagram
    participant A as 攻击者
    participant T as 测试环境
    participant P as 生产环境
    Note over T,P: 两个环境偷懒用了同一把密钥
    A->>T: 注册一个普通账号
    T-->>A: 签一条 token（iss = 测试环境）
    A->>P: 拿这条 token 访问生产
    P->>P: 验签 → 通过（同一把密钥，签名当然对）
    Note over P: 默认 decoder 不看 iss → 放行
    P-->>A: 攻击者进入了生产环境
```

**堵法就是第三行那个 `JwtIssuerValidator`**——生产环境只接受 `iss = 生产环境` 的 token。

**注意 `createDefaultWithValidators(List)` 的语义**（`javap` 实证，两个重载：`List` 版与变参版）：它把**默认检查**（有效期、`nbf`）和你传入的检查**组合**在一起，一次设入。这就是为什么加了 `JwtIssuerValidator` 之后，时间检查也还在。

> **顺带纠正一个常见误解**：`JwtIssuerValidator` 比的是 **token 里 `iss` 的原始字符串**，不是把它当 URL 解析（`javap -c` 实证：内部包了一个 `JwtClaimValidator<Object>("iss", ...)`，取的是 `claim.toString()`）。所以 `iss = demo-app` 这种**非 URL 写法也能正常工作**。**但**如果你自己调 `jwt.getIssuer()`（返回类型是 `java.net.URL`），非 URL 写法会抛 `IllegalArgumentException: Unable to convert claim 'iss' ...`（实测）——**所以推荐 `iss` 统一写成 URL 形式**，两边都不踩坑。

### 4.2 `test05`：`exp` 默认不强制——没有过期时间也能过

**先说一个反直觉的默认行为，务必注意**：

> **Spring Security 默认允许 token 没有 `exp`。** 也就是说，如果一条 token 不含 `exp` 字段，**它永远不会过期**。

**加方法验证**：

```java
    @Test
    void test05() {
        // ★ 传 null 的 expiresAt —— 造一条"没有 exp"的 token
        String noExp = sign(ISS, AUD, Instant.now(), null, "USER");
        System.out.println("这条 token 没有 exp 字段");

        System.out.print("[默认 decoder]     -> ");
        try {
            System.out.println("通过！exp = " + decoder().decode(noExp).block().getExpiresAt());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName());
        }

        // ★ 打开"必须带 exp"的开关
        NimbusReactiveJwtDecoder strict = decoder();
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);        // 默认是 true，改成 false

        strict.setJwtValidator(timeValidator);
        System.out.print("[要求 exp 必须存在] -> ");
        try {
            System.out.println("通过！exp = " + strict.decode(noExp).block().getExpiresAt());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }
    }
```

**跑 `test05`，你会看到**（实测输出）：

```text
这条 token 没有 exp 字段
[默认 decoder]     -> 通过！exp = null
[要求 exp 必须存在] -> 拒绝 org.springframework.security.oauth2.jwt.JwtValidationException: exp is required
```

**第二行 `exp = null`** 就是漏洞：**攻击者可以尝试构造一条没有 `exp` 的 token 来绕过有效期检查**。

**这条纪律请默认打开**：

> **如果你的系统签发时总会带 `exp`，那校验侧就应该要求 `exp` 必须存在。**
>
> `setAllowEmptyExpiryClaim(false)` 把"没有 `exp` 的 token"从"永久有效"变成"直接拒绝"——**这是一个从"开放"改成"收紧"的开关**。

### 4.3 `test06`：时钟容忍度——过期 2.5 秒的 token 仍然通过

**签发方和校验方是两台机器，它们的时钟不可能完全一致**。如果一台快 30 秒、另一台慢 30 秒，`exp` 的判断就会出偏差。

**Spring Security 默认容忍 60 秒**——即 `exp` 过了 60 秒内仍算有效。**做一个实验看这个数字**：

```java
    @Test
    void test06() throws Exception {
        // ★ 签一条只活 2 秒的 token
        String token = sign(ISS, AUD, Instant.now(), Instant.now().plusSeconds(2), "USER");
        System.out.println("签了一条 2 秒有效期的 token，等 2.5 秒...");
        Thread.sleep(2500);            // 学习态用 sleep，生产代码绝不这么写

        System.out.print("[默认 decoder（容忍 60s）] -> ");
        try {
            System.out.println("通过！sub = " + decoder().decode(token).block().getSubject());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }

        // ★ 把容忍度设成 0：一点偏差都不容忍
        NimbusReactiveJwtDecoder strict = decoder();
        strict.setJwtValidator(new JwtTimestampValidator(Duration.ZERO));

        System.out.print("[容忍度 = 0]              -> ");
        try {
            System.out.println("通过！sub = " + strict.decode(token).block().getSubject());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }
    }
```

**跑 `test06`，你会看到**（实测输出）：

```text
签了一条 2 秒有效期的 token，等 2.5 秒...
[默认 decoder（容忍 60s）] -> 通过！sub = 1001
[容忍度 = 0]              -> 拒绝 org.springframework.security.oauth2.jwt.JwtValidationException: Jwt expired at 2026-10-03T13:00:11Z
```

**第一行是个"反直觉"的结果：token 明明已经过期了，却校验通过。**

**为什么默认要留容忍**：分布式系统里，签发方和校验方的机器时钟可能差几秒到几十秒。如果严格要求"精确到毫秒"，**两台机器时钟差 30 秒时，刚签发的 token 会被判定为"还没生效"，或者刚过期的还判定有效**——各种随机故障。

**这个默认值带来一条硬约束**（很重要）：

> **如果你的 token 有效期只有 30 秒，而容忍的时钟偏差是 60 秒**，那么在一台时钟偏差大的机器上，这条 token 可能"刚签发就判定过期"，也可能"过期后还能再用 60 秒"。

**所以实践上：access token 的有效期要显著大于时钟偏差容忍度**（15 分钟 vs 60 秒，差一个数量级）。这就是 01 篇 §4.5 说"15 分钟"的另一层原因。

**顺带确认默认值到底是多少**（自己动手更踏实）：`new JwtTimestampValidator()` 不带参数时容忍 **60 秒**——实测：过期 **30 秒**的 token 通过、过期 **90 秒**的被拒。

### 4.4 `test07`：`setJwtValidator` 是"覆盖式"，不是"追加式"

**这是一个高频错误，必须现在说清**：

> **`setJwtValidator` 设两次，只有最后一次生效。前面的检查全丢了。**

**加方法证明它**：

```java
    @Test
    void test07() {
        // 同一把密钥、但 iss 是别人的；aud 是对的
        String alien = sign("https://evil.example.com", AUD,
                Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER");

        NimbusReactiveJwtDecoder decoder = decoder();

        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(
                List.of(new JwtIssuerValidator(ISS))));
        System.out.println("第 1 次 setJwtValidator：检查 iss");

        // ★ 这一行把上面的 iss 检查挤掉了
        decoder.setJwtValidator(new JwtClaimValidator<List<String>>("aud",
                aud -> aud != null && aud.contains(AUD)));
        System.out.println("第 2 次 setJwtValidator：检查 aud（把第 1 次的挤掉了）");

        System.out.print("校验 iss 错误、aud 正确的 token -> ");
        try {
            System.out.println("通过！iss = " + decoder.decode(alien).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getSimpleName());
        }
    }
```

**跑 `test07`，你会看到**（实测输出）：

```text
第 1 次 setJwtValidator：检查 iss
第 2 次 setJwtValidator：检查 aud（把第 1 次的挤掉了）
校验 iss 错误、aud 正确的 token -> 通过！iss = https://evil.example.com
```

**最后一行是危险的信号**：你以为配了 `iss` 检查，实际它已经被第二行覆盖掉了，**结果一个 `iss` 是攻击者域名的 token 顺利通过**。

> **正确做法**：把所有检查**组合成一个**，一次设入——下一个方法就做这件事。

### 4.5 `test08`：把三层检查组合起来

```java
    @Test
    void test08() {
        // ① 时间检查：exp 必须存在，容忍 30 秒时钟偏差
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);

        // ② 组合成一个校验器 —— 一次设入，避免被覆盖
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                timeValidator,
                new JwtIssuerValidator(ISS),                       // iss 必须是我认可的
                new JwtClaimValidator<List<String>>("aud",         // aud 必须是发给我的
                        aud -> aud != null && aud.contains(AUD)));
        NimbusReactiveJwtDecoder decoder = decoder();
        decoder.setJwtValidator(validator);

        System.out.print("[组合校验] 自己的 token -> ");
        try {
            System.out.println("通过！iss = " + decoder.decode(freshToken()).block().getIssuer());
        } catch (Exception e) {
            printReject(e);
        }

        System.out.print("[组合校验] iss 错的     -> ");
        try {
            System.out.println("通过！iss = " + decoder.decode(sign("https://evil.example.com", AUD,
                    Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER")).block().getIssuer());
        } catch (Exception e) {
            printReject(e);
        }

        System.out.print("[组合校验] aud 错的     -> ");
        try {
            System.out.println("通过！aud = " + decoder.decode(sign(ISS, "other-api",
                    Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER")).block().getAudience());
        } catch (Exception e) {
            printReject(e);
        }
    }

    /** 打印拒绝原因（含 JwtValidationException 的明细） */
    private void printReject(Throwable e) {
        System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
    }
```

**跑 `test08`，你会看到**（实测输出）：

```text
[组合校验] 自己的 token -> 通过！iss = https://auth.example.com
[组合校验] iss 错的     -> 拒绝 org.springframework.security.oauth2.jwt.JwtValidationException: The iss claim is not valid
      code=invalid_token  desc=The iss claim is not valid
[组合校验] aud 错的     -> 拒绝 org.springframework.security.oauth2.jwt.JwtValidationException: The aud claim is not valid
      code=invalid_token  desc=The aud claim is not valid
```

**回头看得出的设计**：`DelegatingOAuth2TokenValidator` 这个组合器**把所有检查器的错误都收集起来**（不是遇到第一个错就返回）。实测：一条同时"过期 + `aud` 不对"的 token，会一次报出 **2 条**错误（`test10` 的输出里能看到）——**这对排障很友好，但别把明细返回给客户端**（§6.2 讲为什么）。

### 4.6 `aud`（受众）：防止"给 A 的 token 调 B"

**`aud` = "这条 token 是发给谁用的"。**

**为什么它重要**：假设你的系统有两个服务：

- **A 服务**（低权限）：查询公开信息
- **B 服务**（高权限）：修改配置

如果两个服务**都接受**同一条 token，那么攻击者拿着"本来给 A 的 token"就能去调 B 的高权限接口。**`aud` 就是把 token 钉死在一个具体服务上的手段。**

**判断要不要校验 `aud`**：

> **你的系统里有两个以上会校验 JWT 的服务吗？有 → 必须校验 `aud`。**

单服务场景可以先不做，**但在做决定前想清楚**：将来会不会长出第二个服务？大多数系统都会。

### 4.7 校验器的规格（一次给全）

以上方法用到的校验器，逐条 `javap` 实证自 `spring-security-oauth2-jose-7.1.0.jar` / `spring-security-oauth2-core-7.1.0.jar`：

| 类 | 构造器 / 方法（`javap` 实证） | 参数 | 语义 |
|----|---------------------------|------|------|
| `JwtTimestampValidator` | `JwtTimestampValidator()` | — | ★ **默认容忍 60 秒**（实测：过期 30s 过、90s 拒） |
| | `JwtTimestampValidator(Duration)` | 容忍度 | 自定义偏差容忍 |
| | `void setAllowEmptyExpiryClaim(boolean)` | 默认 **`true`** | ★ 改成 `false` = `exp` 必须存在 |
| | `void setAllowEmptyNotBeforeClaim(boolean)` | 默认 `true` | 同理，管 `nbf` |
| | `void setClock(Clock)` | 时钟 | 测试时注入固定时钟 |
| `JwtIssuerValidator` | `JwtIssuerValidator(String)` | 认可的 `iss` | 比的是 claim 原始字符串（非 URL 也支持） |
| `JwtClaimValidator<T>` | `JwtClaimValidator(String, Predicate<T>)` | claim 名 + 判据 | 通用：任何 claim 都能自定义判据 |
| `JwtValidators` | `static createDefault()` | — | 只要框架默认（含 60 秒容忍的时间检查） |
| | `static createDefaultWithIssuer(String)` | `iss` | 默认 + `iss` |
| | `static createDefaultWithValidators(List<...>)` | 列表 | 默认 + 你的一组检查 |
| | `static createDefaultWithValidators(OAuth2TokenValidator<Jwt>...)` | 变参 | 同上（`javap` 实证：**两个重载都存在**） |
| `DelegatingOAuth2TokenValidator<T>` | `DelegatingOAuth2TokenValidator(OAuth2TokenValidator<T>...)` | 变参 | 组合器；`OAuth2TokenValidatorResult validate(T)`（收集全部错误） |
| | `DelegatingOAuth2TokenValidator(Collection<...>)` | 集合 | 同上 |

> **一个容易配了不生效的坑**：`JwtValidators.createDefaultWithValidators(...)` 会**内置一份默认的时间校验**——而那份默认的**不要求 `exp` 必须存在**（它相当于 `new JwtTimestampValidator()`，只是会容忍时钟偏差）。所以：**你要收紧 `exp`，就得把自己那个设过 `setAllowEmptyExpiryClaim(false)` 的 `JwtTimestampValidator` 显式放进组合里**。实测三种写法：
>
> | 写法 | 校验一条没有 `exp` 的 token |
> |------|--------------------------|
> | `createDefaultWithValidators(List.of(issValidator))` | **通过**（内置的默认时间校验不要求 `exp`） |
> | `createDefaultWithValidators(List.of(strictTimeValidator, issValidator))` | **拒绝**（`exp is required`） |
> | 先 `setJwtValidator(strictTimeValidator)`，再 `setJwtValidator(createDefaultWithValidators(...))` | **通过**——strict 被第二次调用覆盖掉了（§4.4 那个坑） |
>
> `test08` 用 `DelegatingOAuth2TokenValidator` 自己组合三个校验器，就是要避开所有这些坑。


## 5. 第三层：读出信息（业务代码的事）

三层都过了之后，从 `Jwt` 对象上读业务字段。

### 5.1 七个标准字段都有专用方法

`javap` 实证，`JwtClaimAccessor` 接口上正好有七个 `default` 方法对应七个标准字段：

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

**非标准字段**（你在 01 篇自己加的 `roles` 之类）走这几个方法（`javap` 实证，继承自 `ClaimAccessor`）：

```text
String             getClaimAsString(String name)        // 读字符串
List<String>       getClaimAsStringList(String name)    // 读字符串列表（字段不存在时返回 null）
<T> T              getClaim(String name)                // 读任意类型
Map<String,Object> getClaims()                          // 读全部
```

### 5.2 `test09`：把 Jwt 翻译成你自己的对象

**不建议**让业务代码到处 `jwt.getClaimAsString(...)`。**建议**在边界处翻译成一个领域对象。先加一个嵌套 record——**顺手补一个 import**：`import java.util.Set;`

```java
    /** 领域身份对象：把 JWT 的内容翻译成业务语义 */
    public record UserIdentity(String userId, String tenantId, Set<String> roles, Instant expiresAt) {

        public boolean hasRole(String role) {
            return roles.contains(role);
        }

        /** 从已校验的 Jwt 构建 —— 只在这一个方法里碰 Jwt 类型 */
        public static UserIdentity from(Jwt jwt) {
            List<String> roles = jwt.getClaimAsStringList("roles");
            return new UserIdentity(
                    jwt.getSubject(),
                    jwt.getClaimAsString("tenantId"),
                    roles == null ? Set.of() : Set.copyOf(roles),   // ★ 缺失时给空集，不是 null
                    jwt.getExpiresAt());
        }
    }
```

**再加测试方法**：

```java
    @Test
    void test09() {
        Jwt jwt = decoder().decode(freshToken()).block();
        UserIdentity identity = UserIdentity.from(jwt);

        System.out.println("翻译后的身份对象 = " + identity);
        System.out.println("userId   = " + identity.userId());
        System.out.println("tenantId = " + identity.tenantId() + "   ← claims 里没有这个字段");
        System.out.println("roles    = " + identity.roles());
        System.out.println("hasRole(ADMIN) = " + identity.hasRole("ADMIN"));
    }
```

**跑 `test09`，你会看到**（实测输出）：

```text
翻译后的身份对象 = UserIdentity[userId=1001, tenantId=null, roles=[USER], expiresAt=2026-10-03T13:15:12Z]
userId   = 1001
tenantId = null   ← claims 里没有这个字段
roles    = [USER]
hasRole(ADMIN) = false
```

**那个 `roles == null ? Set.of() : ...` 是有意为之**：`getClaimAsStringList` 对不存在的字段返回 `null`。如果在翻译层不处理，业务代码里就得到处判空——**在边界处收敛成空集，比到处防 NPE 干净**。

**这套翻译层还有一个架构上的好处**：业务代码从此**不认识 `Jwt` 这个类型**。将来换成 opaque token、或者换成企业 IdP 签的 token，改动面收敛在 `UserIdentity.from()` 这一个方法里。


## 6. 把错误处理清楚

### 6.1 `test10`：`try/catch` 包住 `decode()` 是无效的

**这是响应式编程最容易踩的坑**：

> **`decode` 返回的是 `Mono`。异常是在"订阅时"以错误形式出现的，不是方法调用时抛出。**

**加方法看现象**——**顺手补一个 import**：`import reactor.core.publisher.Mono;`（`test10` 里要显式声明 `Mono<Jwt>` 这个类型）：

```java
    @Test
    void test10() {
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ZERO);
        timeValidator.setAllowEmptyExpiryClaim(false);
        NimbusReactiveJwtDecoder decoder = decoder();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timeValidator,
                new JwtIssuerValidator(ISS),
                new JwtClaimValidator<List<String>>("aud",
                        aud -> aud != null && aud.contains(AUD))));

        // 造一条"既过期、aud 又不对"的坏 token
        String bad = sign(ISS, "other-api",
                Instant.now().minus(Duration.ofMinutes(5)),
                Instant.now().minus(Duration.ofMinutes(1)), "USER");

        System.out.println("=== 实验一：try/catch 包住 decode() ===");
        try {
            Mono<Jwt> mono = decoder.decode(bad);
            System.out.println("decode() 正常返回了一个 Mono：" + mono);
            System.out.println("try 块里没有任何异常抛出 —— catch 块不会被执行");
        } catch (JwtException e) {
            System.out.println("catch 到了：" + e.getClass().getSimpleName());
        }

        System.out.println();
        System.out.println("=== 实验二：用 block() 订阅，异常这时才出现 ===");
        try {
            decoder.decode(bad).block();
        } catch (Exception e) {
            System.out.println("异常类 = " + e.getClass().getName());
            System.out.println("异常消息 = " + e.getMessage());
            if (e instanceof JwtValidationException ve) {
                System.out.println("失败条目数 = " + ve.getErrors().size());
                for (OAuth2Error err : ve.getErrors()) {
                    System.out.println("  code=" + err.getErrorCode() + "  desc=" + err.getDescription());
                }
            }
        }
    }
```

**跑 `test10`，你会看到**（实测输出）：

```text
=== 实验一：try/catch 包住 decode() ===
decode() 正常返回了一个 Mono：MonoOnErrorResume
try 块里没有任何异常抛出 —— catch 块不会被执行

=== 实验二：用 block() 订阅，异常这时才出现 ===
异常类 = org.springframework.security.oauth2.jwt.JwtValidationException
异常消息 = Jwt expired at 2026-10-03T12:59:12Z
失败条目数 = 2
  code=invalid_token  desc=Jwt expired at 2026-10-03T12:59:12Z
  code=invalid_token  desc=The aud claim is not valid
```

**两个结论**：

| 观察 | 结论 |
|------|------|
| 实验一没进 catch | **`try/catch` 包 `decode()` 捕不到任何东西**——它只是构建了一个 `Mono` |
| 实验二报出 2 条错误 | `JwtValidationException.getErrors()` 给出**全部失败明细**（`javap` 实证：`Collection<OAuth2Error> getErrors()`；`OAuth2Error` 有 `getErrorCode()` / `getDescription()`） |

**正确的写法是响应式的错误处理**：

```java
decoder.decode(token)
        .onErrorMap(JwtException.class, ex -> new UnauthorizedException("凭证无效"));
```

### 6.2 一条纪律：明细记日志，不回客户端

**`getErrors()` 会明确告诉你"是 `aud` 不匹配"还是"已过期"。**

> **对你是排障利器，对攻击者是免费情报**——他能据此知道该改哪个字段再试一次。
>
> **客户端只该收到一句笼统的"凭证无效"。**

**生产形态长这样**（`log.warn` 记明细，返回笼统错误）：

```java
decoder.decode(token)
        .onErrorMap(JwtException.class, ex -> {
            if (ex instanceof JwtValidationException ve) {
                ve.getErrors().forEach(err -> log.warn("token 校验失败 code={} desc={}",
                        err.getErrorCode(), err.getDescription()));      // ★ 明细只进日志
            }
            return new UnauthorizedException("凭证无效");                    // ★ 回给客户端的是笼统一句
        });
```

### 6.3 异常家族与错误码（一次给全）

| 类型 | 何时出现 | 能不能拿到明细 |
|------|---------|--------------|
| `JwtException` | JWT 相关错误的根（`RuntimeException` 子类） | — |
| `BadJwtException` | token 解析不了 / **签名不对** / 内容校验不过 | `getMessage()` 只有笼统一句 |
| `JwtValidationException` | **内容校验失败**（继承 `BadJwtException`） | ✅ `getErrors()` → `Collection<OAuth2Error>` |
| `OAuth2Error` | 单条失败 | `getErrorCode()`（如 `invalid_token`）、`getDescription()`（如 `The aud claim is not valid`）、`getUri()` |

**实测见过的 `desc` 取值**：`The iss claim is not valid` / `The aud claim is not valid` / `exp is required` / `Jwt expired at ...`。


## 7. 完整的 Test02.java

把上面十步拼在一起，**这一个类就是本篇的全部代码**（直接整文件替换）：

```java
package test.test26.test;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test02 {

    private static final String ISS = "https://auth.example.com";
    private static final String AUD = "my-api";

    private final String secretBase64;

    public Test02(@Value("${app.jwt.secret}") String secretBase64) {
        this.secretBase64 = secretBase64;
    }

    // ===================== 公共工具 =====================

    private SecretKeySpec key() {
        return new SecretKeySpec(Base64.getDecoder().decode(secretBase64), "HmacSHA256");
    }

    private NimbusReactiveJwtDecoder decoder() {
        return NimbusReactiveJwtDecoder.withSecretKey(key())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    private String sign(String issuer, String audience, Instant issuedAt, Instant expiresAt, String role) {
        JwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key())
                .algorithm(MacAlgorithm.HS256).build();
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder().subject("1001").issuedAt(issuedAt);
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (audience != null) {
            builder.audience(List.of(audience));
        }
        if (expiresAt != null) {
            builder.expiresAt(expiresAt);
        }
        builder.id(UUID.randomUUID().toString());
        if (role != null) {
            builder.claim("roles", List.of(role));
        }
        return encoder.encode(JwtEncoderParameters.from(builder.build())).getTokenValue();
    }

    private String freshToken() {
        return sign(ISS, AUD, Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER");
    }

    private void printReject(Throwable e) {
        System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        if (e instanceof JwtValidationException ve) {
            for (OAuth2Error err : ve.getErrors()) {
                System.out.println("      code=" + err.getErrorCode() + "  desc=" + err.getDescription());
            }
        }
    }

    // ===================== 领域对象 =====================

    public record UserIdentity(String userId, String tenantId, Set<String> roles, Instant expiresAt) {
        public boolean hasRole(String role) {
            return roles.contains(role);
        }

        public static UserIdentity from(Jwt jwt) {
            List<String> roles = jwt.getClaimAsStringList("roles");
            return new UserIdentity(jwt.getSubject(), jwt.getClaimAsString("tenantId"),
                    roles == null ? Set.of() : Set.copyOf(roles), jwt.getExpiresAt());
        }
    }

    // ===================== 十个方法 =====================

    @Test
    void test01() {
        String token = freshToken();
        Jwt jwt = decoder().decode(token).block();
        System.out.println("校验通过，拿到的身份：");
        System.out.println("  sub   = " + jwt.getSubject());
        System.out.println("  iss   = " + jwt.getIssuer());
        System.out.println("  aud   = " + jwt.getAudience());
        System.out.println("  exp   = " + jwt.getExpiresAt());
        System.out.println("  roles = " + jwt.getClaimAsStringList("roles"));
        System.out.println("全部 claims = " + jwt.getClaims());
    }

    @Test
    void test02() throws Exception {
        String token = freshToken();
        String[] parts = token.split("\\.");
        String signingInput = parts[0] + "." + parts[1];
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(key());
        String recomputed = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        System.out.println("待验签内容(前两段) = " + signingInput);
        System.out.println("我自己重算的签名   = " + recomputed);
        System.out.println("token 里的第三段   = " + parts[2]);
        System.out.println("两段一致? " + recomputed.equals(parts[2]));
    }

    @Test
    void test03() {
        String token = freshToken();
        String tampered = token.substring(0, token.length() - 1) + (token.endsWith("A") ? "B" : "A");
        System.out.println("原 token 尾部 = " + token.substring(token.length() - 8));
        System.out.println("改后 token 尾部 = " + tampered.substring(tampered.length() - 8));
        try {
            decoder().decode(tampered).block();
            System.out.println("通过（不应该发生）");
        } catch (Exception e) {
            System.out.println("异常类 = " + e.getClass().getName());
            System.out.println("异常消息 = " + e.getMessage());
            System.out.println("是不是 JwtException 家族? " + (e instanceof JwtException));
        }
    }

    @Test
    void test04() {
        String alien = sign("https://evil.example.com", AUD,
                Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER");
        System.out.println("这条 token 的 iss = https://evil.example.com");

        System.out.print("[默认 decoder]        -> ");
        try {
            System.out.println("通过！iss = " + decoder().decode(alien).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getSimpleName());
        }

        NimbusReactiveJwtDecoder strict = decoder();
        strict.setJwtValidator(JwtValidators.createDefaultWithValidators(
                List.of(new JwtIssuerValidator(ISS))));
        System.out.print("[加了 iss 校验]       -> ");
        try {
            System.out.println("通过！iss = " + strict.decode(alien).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }
        System.out.print("[加了 iss 校验]自己的 -> ");
        try {
            System.out.println("通过！iss = " + strict.decode(freshToken()).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getSimpleName());
        }
    }

    @Test
    void test05() {
        String noExp = sign(ISS, AUD, Instant.now(), null, "USER");
        System.out.println("这条 token 没有 exp 字段");

        System.out.print("[默认 decoder]     -> ");
        try {
            System.out.println("通过！exp = " + decoder().decode(noExp).block().getExpiresAt());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName());
        }

        NimbusReactiveJwtDecoder strict = decoder();
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);
        strict.setJwtValidator(timeValidator);
        System.out.print("[要求 exp 必须存在] -> ");
        try {
            System.out.println("通过！exp = " + strict.decode(noExp).block().getExpiresAt());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    @Test
    void test06() throws Exception {
        String token = sign(ISS, AUD, Instant.now(), Instant.now().plusSeconds(2), "USER");
        System.out.println("签了一条 2 秒有效期的 token，等 2.5 秒...");
        Thread.sleep(2500);

        System.out.print("[默认 decoder（容忍 60s）] -> ");
        try {
            System.out.println("通过！sub = " + decoder().decode(token).block().getSubject());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }

        NimbusReactiveJwtDecoder strict = decoder();
        strict.setJwtValidator(new JwtTimestampValidator(Duration.ZERO));
        System.out.print("[容忍度 = 0]              -> ");
        try {
            System.out.println("通过！sub = " + strict.decode(token).block().getSubject());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    @Test
    void test07() {
        String alien = sign("https://evil.example.com", AUD,
                Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER");
        NimbusReactiveJwtDecoder decoder = decoder();

        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(
                List.of(new JwtIssuerValidator(ISS))));
        System.out.println("第 1 次 setJwtValidator：检查 iss");

        decoder.setJwtValidator(new JwtClaimValidator<List<String>>("aud",
                aud -> aud != null && aud.contains(AUD)));
        System.out.println("第 2 次 setJwtValidator：检查 aud（把第 1 次的挤掉了）");

        System.out.print("校验 iss 错误、aud 正确的 token -> ");
        try {
            System.out.println("通过！iss = " + decoder.decode(alien).block().getIssuer());
        } catch (Exception e) {
            System.out.println("拒绝 " + e.getClass().getSimpleName());
        }
    }

    @Test
    void test08() {
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timeValidator.setAllowEmptyExpiryClaim(false);
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
                timeValidator,
                new JwtIssuerValidator(ISS),
                new JwtClaimValidator<List<String>>("aud", aud -> aud != null && aud.contains(AUD)));
        NimbusReactiveJwtDecoder decoder = decoder();
        decoder.setJwtValidator(validator);

        System.out.print("[组合校验] 自己的 token -> ");
        try {
            System.out.println("通过！iss = " + decoder.decode(freshToken()).block().getIssuer());
        } catch (Exception e) {
            printReject(e);
        }
        System.out.print("[组合校验] iss 错的     -> ");
        try {
            System.out.println("通过！iss = " + decoder.decode(sign("https://evil.example.com", AUD,
                    Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER")).block().getIssuer());
        } catch (Exception e) {
            printReject(e);
        }
        System.out.print("[组合校验] aud 错的     -> ");
        try {
            System.out.println("通过！aud = " + decoder.decode(sign(ISS, "other-api",
                    Instant.now(), Instant.now().plus(Duration.ofMinutes(15)), "USER")).block().getAudience());
        } catch (Exception e) {
            printReject(e);
        }
    }

    @Test
    void test09() {
        Jwt jwt = decoder().decode(freshToken()).block();
        UserIdentity identity = UserIdentity.from(jwt);
        System.out.println("翻译后的身份对象 = " + identity);
        System.out.println("userId   = " + identity.userId());
        System.out.println("tenantId = " + identity.tenantId() + "   ← claims 里没有这个字段");
        System.out.println("roles    = " + identity.roles());
        System.out.println("hasRole(ADMIN) = " + identity.hasRole("ADMIN"));
    }

    @Test
    void test10() {
        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ZERO);
        timeValidator.setAllowEmptyExpiryClaim(false);
        NimbusReactiveJwtDecoder decoder = decoder();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timeValidator, new JwtIssuerValidator(ISS),
                new JwtClaimValidator<List<String>>("aud", aud -> aud != null && aud.contains(AUD))));

        String bad = sign(ISS, "other-api", Instant.now().minus(Duration.ofMinutes(5)),
                Instant.now().minus(Duration.ofMinutes(1)), "USER");

        System.out.println("=== 实验一：try/catch 包住 decode() ===");
        try {
            Mono<Jwt> mono = decoder.decode(bad);
            System.out.println("decode() 正常返回了一个 Mono：" + mono);
            System.out.println("try 块里没有任何异常抛出 —— catch 块不会被执行");
        } catch (JwtException e) {
            System.out.println("catch 到了：" + e.getClass().getSimpleName());
        }

        System.out.println();
        System.out.println("=== 实验二：用 block() 订阅，异常这时才出现 ===");
        try {
            decoder.decode(bad).block();
        } catch (Exception e) {
            System.out.println("异常类 = " + e.getClass().getName());
            System.out.println("异常消息 = " + e.getMessage());
            if (e instanceof JwtValidationException ve) {
                System.out.println("失败条目数 = " + ve.getErrors().size());
                for (OAuth2Error err : ve.getErrors()) {
                    System.out.println("  code=" + err.getErrorCode() + "  desc=" + err.getDescription());
                }
            }
        }
    }
}
```


## 8. 我们走到了哪

**这一篇你学到了**（每个都对应一个你跑过的方法）：

| 概念 | 一句话 | 哪个方法 |
|------|--------|---------|
| **校验三层** | 验签 → 检查内容 → 读信息；**任何一层都不能省** | 全篇 |
| **验签的动作** | 用密钥对"前两段原文"重算 HMAC 再比对 | `test02` |
| **签名不对报什么** | `BadJwtException`（笼统消息 `Failed to validate the token`） | `test03` |
| **`iss` 陷阱** | `withSecretKey` 构建的 decoder **不检查 `iss`**，必须自己补 | `test04` |
| **`createDefaultWithValidators`** | 默认检查 + 你的一组检查，组合后一次设入 | `test04` |
| **`exp` 默认宽松** | 默认允许没有 `exp`（= 永不过期）；`setAllowEmptyExpiryClaim(false)` 收紧 | `test05` |
| **时钟偏差** | 默认容忍 60 秒（实测：过期 30s 过、90s 拒）；有效期要显著大于它 | `test06` |
| **`setJwtValidator` 是覆盖式** | 设两次只有最后一次生效；多个检查必须组合后一次设入 | `test07` |
| **`DelegatingOAuth2TokenValidator`** | 组合多个检查器；**收集全部错误**而非遇错即停 | `test08` / `test10` |
| **`aud`** | 两个以上服务校验 JWT 就必须检查，防"给 A 的 token 调 B" | `test08` |
| **读信息的两个纪律** | 别 `println(jwt)`；标准字段用专用方法 | `test01` |
| **翻译层** | `UserIdentity.from(jwt)` 把 `Jwt` 挡在业务代码之外 | `test09` |
| **`ReactiveJwtDecoder`** | WebFlux 必须用它；同步版 `JwtDecoder` 会阻塞 EventLoop | §3.5 |
| **异常在订阅时出现** | `try/catch` 包 `decode()` 无效，要用 `onErrorMap` | `test10` |
| **异常明细** | `getErrors()` 记日志，**不回客户端**（避免给攻击者情报） | `test10` / §6.2 |

**一句话记住这一篇**：

> **默认宽松、要你显式收紧。** 框架把"要不要检查"交给你决定——因为它不知道你的部署场景。以后遇到"为什么没拦住"，先想"是不是我没显式打开它"。

### 五个确认问题

不看上文，试着回答（答不上来就翻回对应小节）：

1. 校验的三层分别是什么？只做第一层（验签）会留下哪两个具体漏洞？（§1 / §4.1 / §4.3）
2. 为什么用 `withSecretKey` 构建的 decoder 必须额外补 `iss` 检查？举一个不做这件事会出事的场景。（§4.1）
3. `setJwtValidator` 设两次会怎样？如果你要同时检查有效期、`iss`、`aud`，该怎么写？（§4.4 / §4.5）
4. 为什么 token 有效期要"显著大于"时钟偏差容忍度？（§4.3）
5. `try/catch` 包住 `decoder.decode(token)` 为什么捕不到异常？正确的错误处理写法是什么？（§6.1）

**下一篇**：[03-接进 Spring Boot 项目](03-接进SpringBoot项目.md) — 把签发和校验放进一个真实的 Spring Boot 应用，**你会用 `WebTestClient` 亲眼看到 401 和 403 的区别**。


> **想深入？→ [附录 26/06-企业IdP集成与JWKS]**：企业里 token 往往不是你签的，而是 Keycloak / Entra ID 签的——那篇讲怎么用 `jwk-set-uri` 拉公钥、怎么校验 IdP 的 `iss`。
> **遇到阻塞？→ [教程 01-WebFlux与响应式编程/01-Reactor核心]**：`Mono` / 订阅 / `onErrorMap` 的底层机制——理解"为什么 try/catch 捕不到 decode 的异常"的依据。
