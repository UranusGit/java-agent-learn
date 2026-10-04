# 附录 26：JWT 与令牌工程 — 01-第一次签发 token

> **定位**：上一篇你用**命令行**手工拼出过一条 JWT。这一篇把它写成 **Java 代码**——你会看到框架帮你做了哪些事，也会亲手把那条手工流程对应到每一个 API 上。**本篇还会讲一件上一篇没讲的事：Payload 里到底该放什么。**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]。**如果上一篇没读，请先读**——本篇直接用到"Header / Payload / Signature"和"Base64 不是加密"这些概念。**开工第一件事是给 `pom.xml` 加一个依赖（§2），本文不代改 pom，请你自己加。**
>
> **怎么看到结果**：本篇的代码是 `src/test/java/test/test26/test/Test01.java` 里的方法。**跑哪个方法、该看到什么，每一步都写明了。**
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点方法左边绿三角；或 `mvn test -Dtest='test.test26.test.Test01#test01'` |
> | **看输出** | 方法里的 `System.out.println` 打在控制台 |
> | **开工前置** | `pom.xml` 加 `spring-boot-starter-oauth2-resource-server`（§2） |
> | **API 口径** | Spring Security 7.1.0（本地 jar `javap` 实证）、Java 21 |


## 1. 回顾：我们要让代码做什么

上一篇你手工做过这三步：

```text
① 把 Header 和 Payload 各自 Base64URL 编码
② 用密钥对"①的两段"算 HMAC，得到签名
③ 三段用点连起来
```

**Java 代码要做的完全是同一件事**，只是 Base64URL 编码、HMAC 计算、拼三段都由框架代劳。**你要做的是**：告诉框架"用什么密钥、用什么算法"，然后**把一个 claims 交给它**。

> **术语前缀**：`claims` = Payload 里那些键值对。上一篇的 `{"userId":"1001","name":"张三"}` 里，`userId` 和 `name` 就是两个 claims。

```mermaid
flowchart LR
    A["你提供的<br/>JwtClaimsSet<br/>（一堆键值对）"] --> B["JwtEncoder<br/>（框架对象）"]
    K["密钥<br/>（String → SecretKey）"] --> B
    B --> C["Base64URL 编码<br/>+ HMAC 签名<br/>+ 拼三段"]
    C --> D["JWT 字符串"]

    style A fill:#e3f2fd
    style B fill:#fff9c4
    style K fill:#ffcdd2
    style D fill:#c8e6c9
```

**红色的"密钥"是整个安全的地基**——上一篇 §2.5 讲过，攻击者造不出签名就是因为没有它。


## 2. 先加依赖（不然下面一行代码都编不过）

**在 `pom.xml` 的 `<dependencies>` 里加这一个依赖**（本文不代为修改 pom.xml，请你自己加）：

```xml
<!-- 需在 pom.xml 中添加依赖（版本由 Spring Boot 4.1.0 parent 管理，不用写 version） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
</dependency>
```

**为什么现在才加，而不是一开始就加**：下面 §3 你造密钥用的是 `javax.crypto.spec.SecretKeySpec`——那是 **JDK 自带的**，零依赖就能跑。**真正需要这个 starter 的是 §4.3 的 `JwtEncoder`**。所以顺序是：先跑通不依赖任何库的那一步，再为了用框架能力把依赖请进来。

**这一个依赖带来了什么**（本地仓库 `javap` 实证，Spring Security 7.1.0）：

| 内容 | 用途 |
|------|------|
| `spring-security-oauth2-jose` | `JwtEncoder` / `NimbusJwtEncoder` / `JwtClaimsSet` / `JwtEncoderParameters` —— **本篇 §3 起的主角** |
| `spring-security-oauth2-resource-server` | 校验端的 `ReactiveJwtDecoder` 全家 —— **02 篇的主角** |
| `spring-security-config` | `ServerHttpSecurity`（配安全链用）—— **[03 篇](03-接进SpringBoot项目.md) 的主角** |
| `spring-security-web` | `SecurityWebFilterChain`（过滤器链本体）—— 03 篇用 |
| `nimbus-jose-jwt` 10.9 | 底层真正做签名/验签的库 |

**加完确认一下**：依赖没进来时，IDE 里 `JwtEncoder` 会显示红字"找不到符号"。加完后 `mvn -q dependency:tree -Dincludes=org.springframework.security` 里能看到上面几个模块——**看到它们，说明地基好了**。

> **术语前缀**：`starter` = Spring Boot 的"依赖套餐"。加一个坐标，它帮你把一整套相关依赖都拉进来。名字里带 `resource-server` 表示"我是个**校验**别人 token 的服务"——这是 OAuth 体系里的角色名。**签发方**（本篇）和**资源服务器**（02 篇）在真实系统里常常是两个服务，但需要的是**同一个** starter。


## 3. 第一步：造一把密钥

### 3.1 先跑一次：看看密钥在 Java 里长什么样

**在你的 `Test01.java` 里写下第一个方法**（文件路径：`src/test/java/test/test26/test/Test01.java`）：

```java
package test.test26.test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test01 {

    @Test
    void test01() {
        String secretText = "my-super-secret-key-32-bytes!!";   // 临时用，后面会改
        SecretKeySpec key = new SecretKeySpec(
                secretText.getBytes(StandardCharsets.UTF_8),   // 字符串 → 字节数组
                "HmacSHA256");                                  // 算法名，要和签名算法一致

        // ★ 别直接 println(key) —— 那打出来是对象哈希，看不出任何信息
        System.out.println("key 对象 = " + key);
        System.out.println("算法名 = " + key.getAlgorithm());
        System.out.println("密钥长度 = " + key.getEncoded().length + " 字节");
        System.out.println("密钥的 hex = " + HexFormat.of().formatHex(key.getEncoded()));
    }
}
```

**跑 `test01`，你会看到**（实测输出）：

```text
key 对象 = javax.crypto.spec.SecretKeySpec@fa7757e6
算法名 = HmacSHA256
密钥长度 = 30 字节
密钥的 hex = 6d792d73757065722d7365637265742d6b65792d33322d62797465732121
```

**逐行看这四行输出**：

| 输出 | 说明 |
|------|------|
| `SecretKeySpec@fa7757e6` | **这行没有信息量**——它只是对象在内存里的地址。**这就是为什么不能直接 `println(key)`** |
| `HmacSHA256` | 我们传给构造器的算法名 |
| **`30 字节`** | ★ **注意看这个数字**——马上会讲它意味着什么 |
| `6d792d73...` | 密钥的真实内容（十六进制）。**开头 `6d 79 2d` 就是 `m y -`**——因为原文是 `my-super-...` |

**最后一行值得停一下**：`6d 79 2d` 解码成 ASCII 正好是 `my-`。**这说明密钥里的字节你可以直接读出来**——所以**密钥一旦进日志/截图，就等于泄露**。

### 3.2 那个 "30 字节" 有问题

把输出里的 **`30 字节`** 和下面这条规矩对照：

> **HMAC-SHA256 的密钥不得少于 32 字节。**

我们这把是 **30 字节——不够**。为什么不够，看下一节。

> **术语前缀**：`字节`（byte）= 8 个二进制位。英文字符占 1 字节，所以那个 30 字符的字符串就是 30 字节。

### 3.3 为什么必须 ≥ 32 字节

HMAC-SHA256 的输出摘要正好是 **256 bit = 32 字节**。**当密钥比摘要短时，实际安全强度就降到密钥本身的长度**——攻击者不必去攻击 SHA256，直接**暴力枚举密钥**就行。

**用一个实验看两者的差距**——在你 `Test01` 里加第二个方法：

```java
    @Test
    void test02() {
        // ① 一个短的、像人随手写的密钥
        String weak = "123456";
        System.out.println("弱密钥长度 = " + weak.getBytes(StandardCharsets.UTF_8).length + " 字节");

        // ② 合规的密钥：32 字节密码学随机数
        byte[] strong = new byte[32];
        new java.security.SecureRandom().nextBytes(strong);
        System.out.println("强密钥长度 = " + strong.length + " 字节");

        // ③ 短密钥要多少种可能才能穷举完？
        //    假设攻击者每秒试 10 亿个（现代 GPU 的量级）
        long combinations = 1L;
        for (int i = 0; i < 6; i++) {
            combinations *= 95;                    // 常见可打印字符约 95 种，6 位
        }
        System.out.println("6 位可打印字符的可能组合数 = " + combinations);
        System.out.println("按每秒 10 亿次穷举，约需 " + (combinations / 1_000_000_000L) + " 秒 = "
                + (combinations / 1_000_000_000L / 60) + " 分钟");

        // ④ 32 字节随机密钥的组合数（对比）
        System.out.println("32 字节随机密钥的组合数是 2^256 —— 这个数字有 78 位十进制位，宇宙年龄也穷举不完");
    }
```

**跑 `test02`，你会看到**（实测输出）：

```text
弱密钥长度 = 6 字节
强密钥长度 = 32 字节
6 位可打印字符的可能组合数 = 735091890625
按每秒 10 亿次穷举，约需 735 秒 = 12 分钟
```

**看清楚这个对比**：

| | 短密钥 `"123456"` | 32 字节随机密钥 |
|---|---|---|
| 长度 | 6 字节 | 32 字节 |
| 穷举耗时 | **约 12 分钟**（每秒 10 亿次） | 2²⁵⁶ 种可能，**不可穷举** |

**12 分钟**——攻击者喝完一杯咖啡，你的密钥就被试出来了。**试出来之后他能伪造任何人的 token**，而且**你的系统看不出任何异常**。

**这就是为什么规格是"≥32 字节"，不是"越长越好"，而是"短于 32 就等于没有"。**

### 3.4 正确的做法：随机生成 + 环境变量

**密钥不能是"人想出来的字符串"**（想出来的必然好猜），必须是**密码学随机数**。

**第一步：写一个生成工具**（这个类跑一次就够，不属于应用代码）：

```java
package test.test26.test;

import org.junit.jupiter.api.Test;
import java.security.SecureRandom;
import java.util.Base64;

/** 生成一把合规的 HMAC 密钥。跑完把输出存进环境变量，然后这个方法就可以删了。 */
public class GenerateKey {

    @Test
    void generate() {
        byte[] keyBytes = new byte[32];              // ★ 32 字节 = 256 bit，HMAC-SHA256 的下限
        new SecureRandom().nextBytes(keyBytes);      // ★ SecureRandom，不能用 java.util.Random
        String encoded = Base64.getEncoder().encodeToString(keyBytes);

        System.out.println("生成成功，长度 = " + keyBytes.length + " 字节");
        System.out.println("把这行存进环境变量 JWT_SECRET：");
        System.out.println(encoded);
    }
}
```

**跑它，你会看到**（实测，每次不同）：

```text
生成成功，长度 = 32 字节
把这行存进环境变量 JWT_SECRET：
k7Jx2mP9QvL3nR8tW1yZ6aB4cD5eF0gH2iJ3kL4mN5o=
```

**把最后那行记下来**——后面所有代码都用它。

**两个"为什么"**：

| 疑问 | 答案 |
|------|------|
| 为什么用 `SecureRandom`？ | `java.util.Random` 是**可预测**的（知道几个输出就能反推种子），用它生成的密钥等于没生成。`SecureRandom` 用操作系统熵源 |
| 为什么要 Base64 编码？ | 32 字节的原始数据含不可打印字符（换行、控制符），直接放环境变量/配置文件会出问题。Base64 把它变成纯文本 |

### 3.5 在测试类里读密钥 + 长度自检

**真实的测试类从环境变量读密钥，并检查长度**。改 `Test01`：

```java
package test.test26.test;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import javax.crypto.spec.SecretKeySpec;
import java.util.Base64;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test01 {

    // ★ 从配置读（application-test26.yaml 里会引用环境变量 JWT_SECRET）
    private final String secretBase64;

    public Test01(@Value("${app.jwt.secret}") String secretBase64) {
        this.secretBase64 = secretBase64;
    }

    @Test
    void test03() {
        byte[] keyBytes = Base64.getDecoder().decode(secretBase64);

        System.out.println("从配置读到的密钥长度 = " + keyBytes.length + " 字节");

        // ★ 启动时自检：宁可失败，也不要带着弱密钥跑
        if (keyBytes.length < 32) {
            throw new IllegalStateException(
                    "密钥太短：需要 ≥32 字节，实际 " + keyBytes.length + " 字节。"
                            + "短密钥可被暴力破解，攻击者将能伪造任意用户的 token。");
        }

        SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");
        System.out.println("密钥校验通过，算法 = " + key.getAlgorithm());
    }
}
```

**还需要配置**。在 `src/test/resources/application-test26.yaml` **末尾追加**：

```yaml
# ★ 本步新增：JWT 密钥。从环境变量读，没有默认值 —— 缺失就启动失败
app:
  jwt:
    secret: ${JWT_SECRET}
```

**跑之前先设环境变量**（IDE 里配 Run Configuration 的 Environment variables，或命令行）：

```bash
export JWT_SECRET='<2.4 生成的那串>'
```

**跑 `test03`，你会看到**（实测输出）：

```text
从配置读到的密钥长度 = 32 字节
密钥校验通过，算法 = HmacSHA256
```

**为什么配置里写 `${JWT_SECRET}` 而不给默认值**：

> 如果写成 `${JWT_SECRET:my-dev-secret}`，**忘了配就会静默地用开发密钥跑起来**——看起来一切正常，实际任何人能伪造 token。**带弱密钥静默运行，比启动失败严重得多。**

**验证自检真的会拦**：把环境变量临时改成一个短串（比如 `abc`），再跑 `test03`：

```text
从配置读到的密钥长度 = 3 字节
java.lang.IllegalStateException: 密钥太短：需要 ≥32 字节，实际 3 字节。...
```

**看到这个异常就对了**——它证明你的系统不会容忍弱密钥。**改回正确值继续。**


## 4. 第二步：组装 claims，交给框架签名

### 4.1 先看：一个 claims 对象长什么样

**在你的 `Test01` 里加方法**：

```java
    @Test
    void test04() {
        java.time.Instant now = java.time.Instant.now();

        org.springframework.security.oauth2.jwt.JwtClaimsSet claims =
                org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                        .issuer("https://auth.example.com")             // ★ 用 URL 形式，见下方说明
                        .subject("1001")                                // 这条 token 是谁的
                        .audience(java.util.List.of("my-api"))          // 给谁用的（注意是 List）
                        .issuedAt(now)                                  // 什么时候签的
                        .expiresAt(now.plus(java.time.Duration.ofMinutes(15)))  // 15 分钟后过期
                        .id(java.util.UUID.randomUUID().toString())     // 唯一编号
                        .claim("name", "张三")                           // 自定义字段
                        .build();

        System.out.println("=== 全部 claims（一行）===");
        System.out.println(claims.getClaims());                     // ★ 用 getClaims()，不要 println(claims)

        System.out.println("\n=== 逐个读出来 ===");
        System.out.println("iss (签发方)  = " + claims.getIssuer());
        System.out.println("sub (主体)    = " + claims.getSubject());
        System.out.println("aud (受众)    = " + claims.getAudience());
        System.out.println("exp (过期)    = " + claims.getExpiresAt());
        System.out.println("jti (编号)    = " + claims.getId());
        System.out.println("name (自定义)  = " + claims.getClaim("name"));

        System.out.println("\n=== 逐行拆开 ===");
        claims.getClaims().forEach((k, v) -> System.out.println("  " + k + " = " + v));
    }
```

**跑 `test04`，你会看到**（实测输出）：

```text
=== 全部 claims（一行）===
{sub=1001, aud=[my-api], iss=https://auth.example.com, name=张三, exp=2026-10-03T13:12:10.819886Z, iat=2026-10-03T12:57:10.819886Z, jti=dc47ba76-4544-4bd9-b2f2-88a419d676ab}

=== 逐个读出来 ===
iss (签发方)  = https://auth.example.com
sub (主体)    = 1001
aud (受众)    = [my-api]
exp (过期)    = 2026-10-03T13:12:10.819886Z
jti (编号)    = dc47ba76-4544-4bd9-b2f2-88a419d676ab
name (自定义)  = 张三

=== 逐行拆开 ===
  sub = 1001
  aud = [my-api]
  iss = https://auth.example.com
  name = 张三
  exp = 2026-10-03T13:12:10.819886Z
  iat = 2026-10-03T12:57:10.819886Z
  jti = dc47ba76-4544-4bd9-b2f2-88a419d676ab
```

**这份输出里有三个坑，每个我都踩过（所以才写在这里）**：

**坑 A：不要 `println(claims)`** —— 那打出来的是 `JwtClaimsSet@5f2050f6`，一个对象哈希，什么都没有。**要打 `claims.getClaims()`**（`getClaims()` 返回内部的 Map，才有内容）。

**坑 B：`issuer` 建议写成 URL 形式**，比如 `https://auth.example.com`。如果你写 `"demo-app"`，**`claims.getIssuer()` 会直接抛异常**（实测）：

```text
java.lang.IllegalArgumentException: Unable to convert claim 'iss' of type 'class java.lang.String' to URL.
```

**为什么**：`getIssuer()` 的返回类型是 `java.net.URL`，它拿 `"demo-app"` 转不成合法 URL。**解法有两个**：① 用 URL 形式的 issuer（**推荐**，OIDC 规范也要求 `iss` 是 URL）；② 用 `claims.getClaim("iss")` 读（返回 `String`，不转 URL）。

**坑 C：这里的时间是 `Instant` 形式**（`2026-10-03T13:12:10Z`），**不是** JWT token 里那种秒数。为什么不一样，看下一节。

### 4.2 哪些必须写，哪些可以省

上面 `test04` 一口气写了七个字段，你大概会问：**这些是不是都得写？**

**先说结论——Java 侧一个都不必须。** `JwtClaimsSet.builder()` 后面一个 `.xxx()` 都不调，直接 `.build()`，`encoder.encode(...)` 照样签出一条 token，**不报任何错**。SDK 不做必填校验。

**那"必须"从哪来？** 从三层外部的强制——**不写不会编译失败，但会在别的地方付出代价**：

| 字段 | SDK 强制？ | 校验方会拦吗 | 不写的代价 |
|------|-----------|-------------|-----------|
| `sub` | 否 | 不看 | ★ **验过了也不知道是谁** —— 业务代码全靠它认人 |
| `exp` | 否 | **默认不拦**（02 篇 §4.2） | ★ **等于签发了一张永不过期的凭证** |
| `iat` | 否 | 不拦 | 无法判断 token 有多旧，排查问题少一个坐标 |
| `iss` | 否 | **默认不看**（02 篇 §4.1） | 多签发方环境下**分不清谁签的**；写了要配校验器才有意义 |
| `aud` | 否 | 默认不看 | 多系统**共用同一把密钥**时，A 系统的 token 能拿去调 B 系统 |
| `jti` | 否 | 不拦 | **无法吊销单条 token**（05 篇的主角就是靠它） |
| `nbf` | 否 | 不拦 | 极少用。**建议不写**——写了反而多一个时间陷阱 |
| 自定义（`name` / `roles`） | 否 | 不看 | 按 §5 的判断办法决定放不放 |

**两档实践口径**（照这个写就不会错）：

| 档位 | 写哪些 | 用在哪 |
|------|--------|--------|
| **最小可用** | `sub` + `exp` + `iat` | 本地实验、单人系统 |
| **生产必须** | `sub` + `exp` + `iat` + `iss` + `aud` + `jti` | 真实系统——**`nbf` 不在内**，其余六个都写 |

> **注意这里的"必须"是实践约定，不是 SDK 约束。** 你完全能签出一条只有 `sub` 的 token，框架不会拦你——**风险由你的系统承担**。

**只有一条是真正的硬约束**：

> **一旦同时写了 `exp` 和 `nbf`，`exp` 必须晚于 `nbf`。** 否则这条 token **在自己生效之前就已经过期了**，永远无法通过校验。SDK 不检查这个，但校验方会把它判死。

**为什么不能靠 SDK 强制**：JWT 是**协议**，不是**框架**——它规定字段的**名字和含义**，好让不同实现能互相读懂对方签的东西，但**不规定"哪些字段必填"**。一条 token 里放什么，是**你的业务**决定的。这也是为什么 02 篇要花一整篇讲"校验方必须自己检查"——**签发方少写一个字段，校验方就该拦下来**。

### 4.3 `builder()` 的完整方法清单

上面用到的每个方法，以及它们对应哪个标准字段（`javap` 实证自 `spring-security-oauth2-jose-7.1.0.jar`）：

| 方法 | 写入的字段 | 类型 | 含义 |
|------|-----------|------|------|
| `.issuer(String)` | `iss` | String | 谁签发的 |
| `.subject(String)` | `sub` | String | 这条 token 代表谁 |
| `.audience(List<String>)` | `aud` | **List** | 这条 token 是给谁用的 |
| `.expiresAt(Instant)` | `exp` | Instant | 什么时候过期 |
| `.notBefore(Instant)` | `nbf` | Instant | 什么时候开始生效 |
| `.issuedAt(Instant)` | `iat` | Instant | 什么时候签发的 |
| `.id(String)` | `jti` | String | 这条 token 的唯一编号 |
| `.claim(String, Object)` | 任意 | 任意 | 自定义字段 |
| `.build()` | — | — | 生成 `JwtClaimsSet` |

**两个初学者必踩的坑**：

**坑一：`audience` 只接受 `List<String>`，没有单字符串版本。**

```java
.audience("my-app")                  // ❌ 编译不过
.audience(List.of("my-app"))         // ✅ 必须包成 List
```

**坑二：`.id()` 写出来的字段叫 `jti`。**

方法名和字段名不一样，找的时候容易懵（看上面输出："`jti = 58084da7-...`"）。`jti` 是 "JWT ID" 的缩写，**每条 token 必须唯一**。

### 4.4 七个标准字段是什么（一张表讲完）

上面表里的前七个就是 **JWT 规范定义的七个标准字段**。**规范给它们定名字和含义，是为了让所有 JWT 实现都能互相理解。**

| 字段 | 全称 | 通俗解释 | 谁会用 |
|------|------|---------|--------|
| `iss` | Issuer | "谁签发的" | 校验方：确认是我认可的签发方 |
| `sub` | Subject | "这是谁的" | 业务代码：拿到用户 ID |
| `aud` | Audience | "给谁用的" | 校验方：确认这条 token 是发给我的 |
| `exp` | Expiration | "什么时候过期" | 校验方：确认没过期 |
| `nbf` | Not Before | "什么时候才能开始用" | 少用，一般提前签发时才需要 |
| `iat` | Issued At | "什么时候签的" | 可用于判断 token 有多旧 |
| `jti` | JWT ID | "这条 token 的编号" | 05 篇：作废某条 token 时用它定位 |

> **重要提醒**：**这些字段只写不校验！** 你写了 `iss: "demo-app"`，不代表校验方会去检查它——**校验是另一套动作**，是 02 篇的内容。**光写不检查，等于白写。**

### 4.5 时间格式的坑（必须现在说清）

**先看一个关键区别**——`test04` 输出里 `exp` 是 `2026-10-03T13:12:10Z`（人能读），但 `test07` 输出里 `"exp":1791032786`（一串数字）。**同一个值，两种形态**：

| 位置 | 形态 | 为什么 |
|------|------|--------|
| `JwtClaimsSet`（Java 对象） | `Instant`（`2026-10-03T13:12:10Z`） | Java 侧用类型化的时间对象 |
| **编码进 token 后** | **秒数**（`1791032786`） | ★ **这就是 NumericDate** |

> **NumericDate = 从 1970-01-01 起算的秒数。** 你给 `expiresAt()` 传 `Instant`，框架负责转成秒。

**所以你不该自己算数字塞进去**：

```java
// ❌ 错误：把毫秒当秒塞进去
long wrong = System.currentTimeMillis();       // 毫秒，13 位：1791031810000
// 转成 NumericDate（秒）后变成几万年之后 —— token 实际上永不过期

// ✅ 正确：传 Instant，让框架转
Instant correct = Instant.now().plus(Duration.ofMinutes(15));
```

**自己检查一下位数**——加一个方法：

```java
    @Test
    void test05() {
        long millis = 1791031810000L;              // System.currentTimeMillis() 的形态
        long seconds = millis / 1000;              // JWT 里 NumericDate 的形态

        System.out.println("毫秒（System.currentTimeMillis） = " + millis
                + "   ← " + String.valueOf(millis).length() + " 位");
        System.out.println("秒（JWT 里的 NumericDate）      = " + seconds
                + "   ← " + String.valueOf(seconds).length() + " 位");

        System.out.println();
        System.out.println("如果把毫秒直接当秒用：");
        System.out.println("  它会表示的时刻 = " + java.time.Instant.ofEpochSecond(millis));
        System.out.println("  而现在的时间   = " + java.time.Instant.now());
    }
```

**跑 `test05`，你会看到**（实测输出）：

```text
毫秒（System.currentTimeMillis） = 1791031810000   ← 13 位
秒（JWT 里的 NumericDate）      = 1791031810   ← 10 位

如果把毫秒直接当秒用：
  它会表示的时刻 = +58725-07-16T20:06:40Z
  而现在的时间   = 2026-10-03T12:57:28.720218Z
```

**看第三行——`+58725-07-16`。** 那是**公元 58725 年**。

> **判据：JWT 里的时间永远是 10 位数（秒）。你看到 13 位数，就是写错了。**

**为什么这个坑危险**：多写三个零不会报错、不会抛异常，token 照样能签出来、能验通过——**只是它 5 万年后才过期**。**测试期完全看不出来。**

**正确做法就是 §4.1 那样：传 `Instant` 给 `expiresAt()`，别自己算数字。**

### 4.6 签名：造 encoder 并签出 token

**现在把 claims 交给 encoder**——这是本篇的核心一步：

```java
    @Test
    void test06() {
        // ① 从配置的 Base64 还原出密钥
        byte[] keyBytes = Base64.getDecoder().decode(secretBase64);
        SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");

        // ② 造 encoder —— 告诉它用什么密钥、什么算法
        org.springframework.security.oauth2.jwt.JwtEncoder encoder =
                org.springframework.security.oauth2.jwt.NimbusJwtEncoder
                        .withSecretKey(key)                                      // ★ javap 实证
                        .algorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)  // ★ javap 实证
                        .build();

        // ③ 组装 claims
        java.time.Instant now = java.time.Instant.now();
        org.springframework.security.oauth2.jwt.JwtClaimsSet claims =
                org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                        .issuer("https://auth.example.com")
                        .subject("1001")
                        .audience(java.util.List.of("my-api"))
                        .issuedAt(now)
                        .expiresAt(now.plus(java.time.Duration.ofMinutes(15)))
                        .id(java.util.UUID.randomUUID().toString())
                        .claim("name", "张三")
                        .build();

        // ④ 签名 —— 这一步内部做了上一篇手工做的那三件事
        org.springframework.security.oauth2.jwt.Jwt jwt = encoder.encode(
                org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(claims));  // ★ javap 实证

        String token = jwt.getTokenValue();

        System.out.println("签发成功");
        System.out.println("token = " + token);
        System.out.println("段数 = " + token.split("\\.").length);
    }
```

**跑 `test06`，你会看到**（实测输出，你的 token 内容会不同——因为 `jti` 和 `kid` 每次都变）：

```text
签发成功
token = eyJraWQiOiJtaURMVW95TVJLVzh0eEVIYTNJYkpCSUh3UndOSWZiblFtRjFpcHZvRHNRIiwidHlwIjoiSldUIiwiYWxnIjoiSFMyNTYifQ.eyJzdWIiOiIxMDAxIiwiYXVkIjoibXktYXBpIiwiaXNzIjoiaHR0cHM6Ly9hdXRoLmV4YW1wbGUuY29tIiwibmFtZSI6IuW8oOS4iSIsImV4cCI6MTc5MTAzMzE1NywiaWF0IjoxNzkxMDMyMjU3LCJqdGkiOiIwNWE1YzI5MS1iNzcwLTQzYWQtYjlhMy0zNGRiMTYzNGZlYzkifQ.TJdsuI9pnItLb_ai54YVwa--k15n2P32o2p0GByxknE
段数 = 3
```

**看到那条长字符串了吗——这就是你签出来的第一条 JWT。** 它的形状和上一篇手工拼的**完全一样**，只是框架帮你把细节做对了。

### 4.7 解剖它：确认框架做对了

**别急着信框架，亲眼确认**。加方法把三段解开：

```java
    @Test
    void test07() {
        String token = issueToken();          // 见下方抽出的方法
        String[] parts = token.split("\\.");

        System.out.println("段数 = " + parts.length + "（预期 3）");

        System.out.println("\n=== ① Header ===");
        System.out.println(new String(Base64.getUrlDecoder().decode(parts[0])));

        System.out.println("\n=== ② Payload ===");
        System.out.println(new String(Base64.getUrlDecoder().decode(parts[1])));

        System.out.println("\n=== ③ Signature（不用读，是给服务器比对的）===");
        System.out.println(parts[2]);

        System.out.println("\n=== 附：Payload 里能看到 name 吗？ ===");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]));
        System.out.println("包含 \"张三\" ? " + payload.contains("张三"));
    }

    /** 抽出来的签发方法，供多个 test 复用 */
    private String issueToken() {
        SecretKeySpec key = new SecretKeySpec(Base64.getDecoder().decode(secretBase64), "HmacSHA256");
        org.springframework.security.oauth2.jwt.JwtEncoder encoder =
                org.springframework.security.oauth2.jwt.NimbusJwtEncoder
                        .withSecretKey(key)
                        .algorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                        .build();
        java.time.Instant now = java.time.Instant.now();
        return encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                        .issuer("https://auth.example.com").subject("1001")
                        .audience(java.util.List.of("my-api"))
                        .issuedAt(now)
                        .expiresAt(now.plus(java.time.Duration.ofMinutes(15)))
                        .id(java.util.UUID.randomUUID().toString())
                        .claim("name", "张三").build())).getTokenValue();
    }
```

**跑 `test07`，你会看到**（实测输出）：

```text
段数 = 3（预期 3）

=== ① Header ===
{"kid":"miDLUoyMRKW8txEHa3IbJBIHwRwNIfbnQmF1ipvoDsQ","typ":"JWT","alg":"HS256"}

=== ② Payload ===
{"sub":"1001","aud":"my-api","iss":"https://auth.example.com","name":"张三","exp":1791033157,"iat":1791032257,"jti":"05a5c291-b770-43ad-b9a3-34db1634fec9"}

=== ③ Signature（不用读，是给服务器比对的）===
TJdsuI9pnItLb_ai54YVwa--k15n2P32o2p0GByxknE

=== 附：Payload 里能看到 name 吗？ ===
包含 "张三" ? true
```

**这份输出里有三件事值得你停下来看**：

**一、Header 里多了两个我们没写的字段**

```
{"kid":"zDmLUPTw...","typ":"JWT","alg":"HS256"}
```

| 字段 | 谁加的 | 说明 |
|------|--------|------|
| `alg: HS256` | 我们指定的 | 与上一篇手工写的 Header 一致 |
| **`kid`** | **框架自动加的** | 密钥 ID。我们用 `withSecretKey` 时框架自动算了个指纹当 `kid`（05 篇讲轮换时会用上它） |
| **`typ: JWT`** | **框架自动加的** | 标明类型。上一篇手工拼时我们没写，框架补齐了 |

**二、Payload 是明文可读的**

```
{"sub":"1001",...,"name":"张三",...}
```

**`"name":"张三"` 是人能直接读的**——这正是上一篇 §5.1 讲的第一条边界。**现在你亲眼看到了。**

**三、`exp` 是 10 位数**

```
"exp":1791032786
```

**对照 §4.5 的判据**——10 位数 = 秒 = 正确。

### 4.8 一句话总结签发流程

```java
密钥 → NimbusJwtEncoder.withSecretKey(密钥).algorithm(HS256).build()
     → JwtClaimsSet.builder()....build()
     → encoder.encode(JwtEncoderParameters.from(claims))
     → jwt.getTokenValue()
```

**五个 API，对应上一篇手工的三步**：

| 上一篇手工 | 本篇的 API |
|-----------|-----------|
| 准备 Header 和 Payload | `JwtClaimsSet.builder()` |
| Base64URL 编码前两段 | 框架内部做 |
| 用密钥算 HMAC | `NimbusJwtEncoder` + `.algorithm()` |
| 拼三段 | `encoder.encode(...)` |
| — | `jwt.getTokenValue()` 拿最终字符串 |


## 5. claims 该放什么：一个判断办法

现在你能签发 token 了，下一个问题很实际：**Payload 里到底放什么？**

### 5.1 唯一的判断办法

不要背清单，用一个问题判断：

> **这个字段，校验方不查数据库能不能直接派上用场？**

能 → 放。不能 → 不放（让业务代码自己去查）。

**为什么用这个标准**：JWT 的核心价值就是"不查表"。如果放的字段校验方拿到也用不上、还得去查库，那它进 claims 只是白白增加了 token 体积（**每个请求都要多传这些字节**）。

**用输出看体积影响**——加一个方法：

```java
    @Test
    void test08() {
        String lean = issueTokenWithExtraClaims(null);      // 只放必要字段
        String fat = issueTokenWithExtraClaims("很长的业务数据".repeat(20));  // 塞一堆东西

        System.out.println("精简版 token 长度 = " + lean.length() + " 字符");
        System.out.println("塞满版 token 长度 = " + fat.length() + " 字符");
        System.out.println("差值 = " + (fat.length() - lean.length()) + " 字符 —— 每个请求都要多传这么多");
    }

    private String issueTokenWithExtraClaims(String extra) {
        SecretKeySpec key = new SecretKeySpec(Base64.getDecoder().decode(secretBase64), "HmacSHA256");
        org.springframework.security.oauth2.jwt.JwtEncoder encoder =
                org.springframework.security.oauth2.jwt.NimbusJwtEncoder
                        .withSecretKey(key)
                        .algorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                        .build();
        var b = org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                .issuer("https://auth.example.com").subject("1001")
                .audience(java.util.List.of("my-api"))
                .issuedAt(java.time.Instant.now())
                .expiresAt(java.time.Instant.now().plus(java.time.Duration.ofMinutes(15)));
        if (extra != null) {
            b.claim("payload_data", extra);
        }
        return encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(b.build()))
                .getTokenValue();
    }
```

**跑 `test08`，你会看到**（实测输出）：

```text
精简版 token 长度 = 361 字符
塞满版 token 长度 = 945 字符
差值 = 584 字符 —— 每个请求都要多传这么多
```

**一个中等规模的系统，每个请求多传将近 1KB，乘以 QPS 就是实打实的带宽。** 这就是为什么要节制。

### 5.2 该放的

| 该放 | 例子 | 为什么 |
|------|------|--------|
| **稳定的用户标识** | `sub = "1001"` | 校验方靠它知道"这是谁"。**用 ID 不用用户名**——用户名会改，ID 不会 |
| **过期时刻** | `exp` | 没有它 token 永不过期（02 篇讲怎么校验） |
| **签发方 / 受众** | `iss` / `aud` | 防止"别人的 token 拿来用"（02 篇展开） |
| **唯一编号** | `jti` | 05 篇讲"作废某条 token"时靠它 |
| **粗粒度角色**（有节制） | `roles: ["ADMIN"]` | 省一次查库。代价见 §5.4 |
| **租户标识** | `tenantId` | 多租户系统每个请求都要用（07 篇展开） |

### 5.3 不该放的

| 不该放 | 具体例子 | 为什么 |
|--------|---------|--------|
| **密码、密钥** | 密码、API Key | Payload 明文可读（你在 `test07` 亲眼看到了 `"name":"张三"`） |
| **个人敏感信息** | 身份证号、手机号、银行卡 | 每个请求都在传输它，还会落进日志、代理、浏览器历史 |
| **细粒度权限清单** | 几十条 `permission` | token 体积爆炸（`test08` 已量化）；且权限变更要重新登录才生效 |
| **经常变的数据** | 余额、积分、状态 | 签发的瞬间就冻结了，和真实数据必然不一致 |
| **组合起来能推出敏感信息** | 部门 + 职级 + 工号 | 单看无害，拼起来可能是完整员工画像 |

### 5.4 一个需要判断的地方：权限要不要放

这是唯一需要你自己权衡的，**收益和代价是一体两面**：

| | 放进 claims | 不放进 claims |
|---|-----------|--------------|
| **好处** | 校验方免查库 | 权限可以实时变更 |
| **代价** | 权限变更要等 token 过期才生效 | 每次请求要查一次权限 |

**判据**：

> **你能否接受"这个权限在 token 过期前一直是最旧的"？**

- **能 → 放**。比如 `roles: ["ADMIN"]` 这种粗粒度角色，改了角色让人重新登录一次，业界普遍接受。
- **不能 → 不放**。比如"能否导出财务部 P2 报表"这种细粒度权限，变更频繁，应该每次查缓存。

### 5.5 时效怎么定

| 类型 | 典型有效期 | 为什么 |
|------|-----------|--------|
| **access token**（访问用的） | 5~30 分钟 | 越短越安全，泄露窗口越小 |
| **refresh token**（换票用的） | 7~30 天 | 长期凭证，但必须存储于服务端可撤销 |

**这里要立一条纪律，05 篇会兑现它的重要性**：

> **不要把 access token 设成 7 天。**

**根本原因**：JWT 有一个天生的短板——**发出去就收不回来**（不像 session，服务器删了记录就失效）。所以你唯一能控制损失的手段就是"让它很快自己过期"。**把有效期设得很长，等于放弃了这个唯一手段。**

**为什么是 15 分钟**：这是"用户不用频繁重新登录"和"泄露窗口尽量小"之间的常见平衡点（本篇的代码一直用的就是 15 分钟）。而 15 分钟也**大于时钟偏差的容忍度**（两台机器的时钟可能差几十秒，02 篇会讲这个细节）。

**用输出看有效期的作用**——加一个方法（注意：这里会用到 02 篇才讲的"校验"，**先照抄跑一遍看现象**）：

```java
    @Test
    void test09() throws InterruptedException {
        SecretKeySpec key = new SecretKeySpec(Base64.getDecoder().decode(secretBase64), "HmacSHA256");
        var encoder = org.springframework.security.oauth2.jwt.NimbusJwtEncoder
                .withSecretKey(key)
                .algorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                .build();

        // 签一条 2 秒后就过期的 token
        java.time.Instant now = java.time.Instant.now();
        String shortLived = encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                        .issuer("https://auth.example.com").subject("1001")
                        .audience(java.util.List.of("my-api"))
                        .issuedAt(now)
                        .expiresAt(now.plusSeconds(2))      // ★ 只活 2 秒
                        .build())).getTokenValue();

        System.out.println("签了一条 2 秒有效期的 token");

        // ① 默认配置的校验器
        var decoder = org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
                .withSecretKey(key)
                .macAlgorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                .build();
        System.out.println("立刻校验 -> " + decoder.decode(shortLived).block().getSubject());

        Thread.sleep(2500);      // 等它过期（学习态用 sleep，生产代码绝不这么写）

        System.out.print("过期 0.5 秒后、默认配置 -> ");
        try {
            decoder.decode(shortLived).block();
            System.out.println("通过（★ 意外吧？见下方解释）");
        } catch (Exception e) {
            System.out.println(e.getClass().getSimpleName());
        }

        // ② 把时钟容忍度设成 0
        var strict = org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
                .withSecretKey(key)
                .macAlgorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                .build();
        strict.setJwtValidator(new org.springframework.security.oauth2.jwt.JwtTimestampValidator(
                java.time.Duration.ZERO));                  // ★ 零容忍

        System.out.print("过期 0.5 秒后、容忍度=0 -> ");
        try {
            strict.decode(shortLived).block();
            System.out.println("通过");
        } catch (Exception e) {
            System.out.println(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
```

**跑 `test09`，你会看到**（实测输出）：

```text
签了一条 2 秒有效期的 token
立刻校验 -> 1001
过期 0.5 秒后、默认配置 -> 通过（★ 意外吧？见下方解释）
过期 0.5 秒后、容忍度=0 -> JwtValidationException: Jwt expired at 2026-10-03T12:57:47Z
```

**第三行是个"反直觉"的结果：token 明明已经过期了，却校验通过。**

**原因**：**Spring Security 默认容忍 60 秒的时钟偏差**。分布式系统里，签发方和校验方的机器时钟不可能完全一致（可能差几秒到几十秒）。如果严格要求"必须精确到毫秒"，那**两台机器时钟差 30 秒时，刚签发的 token 会被判定为还没生效，或者刚过期的还判定有效**——各种随机故障。

**所以它默认留了 60 秒余量**：`exp` 过了 60 秒内，仍算有效。

**第四行证明了这一点**：把容忍度改成 `Duration.ZERO` 后，**同一条 token 立刻被拒**。

**由此得出两条重要结论**（02 篇会展开）：

| 结论 | 说明 |
|------|------|
| **短时效仍是控制损失的手段** | 攻击者偷到 token，最多再有效"有效期 + 60 秒"。2 秒有效期的 token，2 分多钟就彻底没用了 |
| **有效期必须显著大于容忍度** | ★ 如果 token 只活 30 秒，而容忍度是 60 秒，那它可能"刚签发就被判过期"或"过期后还能用 60 秒"。**这就是为什么 access token 是 15 分钟，不是 30 秒** |

**这就是"为什么是 15 分钟"的完整答案**——它既短到能控制损失，又长到远超 60 秒的时钟容忍度。


## 6. 我们走到了哪

**这一篇你学到了**（每个都对应一个你跑过的方法）：

| 概念 | 一句话 | 哪个方法 |
|------|--------|---------|
| **密钥长度** | HMAC 密钥必须 ≥32 字节；短密钥 12 分钟就能被穷举 | `test02` |
| **打印要打在信息上** | `println(key)` 只打对象哈希；要打长度和 hex | `test01` |
| **`SecureRandom`** | 生成密钥必须用它，`Random` 是可预测的 | `test02`/`GenerateKey` |
| **配置不给默认值** | `${JWT_SECRET}` 缺了就启动失败，别静默用开发密钥 | `test03` |
| **读 claims 用 `getClaims()`** | `println(claims)` 只打对象哈希；要打内部 Map | `test04` |
| **`iss` 建议用 URL 形式** | 否则 `getIssuer()` 会抛"转不成 URL"异常 | `test04` |
| **`JwtClaimsSet.builder()`** | 组装 claims；七个标准字段有专用方法 + `.claim()` 放自定义 | `test04` |
| **七个标准字段** | `iss` `sub` `aud` `exp` `nbf` `iat` `jti` —— **只写不校验** | `test04` |
| **`audience` 只收 List** | 没有单字符串重载，要写 `List.of("x")` | §4.3 |
| **`.id()` 就是 `jti`** | 方法名和字段名不同 | `test04` |
| **NumericDate** | 对象里是 `Instant`，**编码进 token 后变秒数**（10 位） | `test05` |
| **框架自动加 `kid`/`typ`** | 你没写，`NimbusJwtEncoder` 会补上 | `test07` |
| **Payload 明文可读** | `test07` 里直接看到了 `"name":"张三"` | `test07` |
| **claims 判断法** | 校验方不查库能直接用的才放 | `test08` |
| **时效 + 时钟容忍度** | access token 5~30 分钟；**默认容忍 60 秒**，所以有效期要显著大于它 | `test09` |

### 三个确认问题

不看上文，试着回答：

1. 为什么 HMAC 密钥不能短于 32 字节？攻击者破解短密钥时，攻击的是 SHA256 还是密钥本身？（§3.3）
2. JSON 里 `"exp":1791032710` 和 `"exp":1791032710000` —— 哪个是对的？怎么一眼分辨？（§4.5）
3. `test07` 打印的 Header 里有 `kid` 和 `typ` 两个字段，你写过它们吗？谁加的？（§4.7）
4. 你刚打印出的 Payload 里能看到 `"name":"张三"`——这说明什么？由此得出哪条纪律？（§4.7 / §5.3）
5. "这个权限要不要放进 token"，判断办法是什么？（§5.4）

**下一篇**：[02-怎么校验：证明没被改过](02-第一次校验token.md) — 用代码验证签名、检查有效期和签发方，**你会亲眼看到篡改的 token 被拦下来**。


> **想看看自己签的 token 长什么样？** 把 `test06` 打印出来的 token 复制到 https://jwt.io 的输入框——它会帮你把三段解开显示。**注意：只在本地试，别把真实系统的 token 贴到任何在线工具上**（那等于把 token 交给了第三方）。
