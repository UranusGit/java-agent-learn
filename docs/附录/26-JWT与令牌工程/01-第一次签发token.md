# 附录 26：JWT 与令牌工程 — 01-动手签一条 token

> **定位**：上一篇你用命令行手工拼出过一条 JWT。这一篇把它写成 **Java 代码**——你会看到框架帮你做了哪些事，也会亲手把那条手工流程对应到每一个 API 上。**本篇还会讲一件上一篇没讲的事：Payload 里到底该放什么。**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT]（三段结构、Base64、HMAC、三条边界）。**如果上一篇没读，请先读**——本篇会直接用到"Header / Payload / Signature"和"Base64 不是加密"这些概念。
>
> **API 口径**：Spring Security 7.1.0（Spring Boot 4.1.0 管理；本文所有签名都经本地 jar `javap` 实证，逐条标注）、Java 21。
>
> **动手方式**：本篇的代码是**独立可运行的 Java 类**（有 `main` 方法），不依赖 Spring 容器。这样你能先专注在"签发"这件事本身，不用同时应付框架装配。**怎么放进 Spring Boot 项目，是 03 篇的事。**


## 1. 回顾：我们要让代码做什么

上一篇你手工做过这三步：

```text
① 把 Header 和 Payload 各自 Base64URL 编码
② 用密钥对"①的两段"算 HMAC，得到签名
③ 三段用点连起来
```

**Java 代码要做的完全是同一件事**，只是：

- Base64URL 编码 → 框架帮你做
- HMAC 计算 → 框架帮你做
- 拼三段 → 框架帮你做

**你要做的是**：告诉框架"用什么密钥、用什么算法"，然后**把一个 Map 形式的 claims 交给它**。

> **术语前缀**：`claims` = Payload 里那些键值对。上一篇的 `{"userId":"1001","name":"张三"}` 里，`userId` 和 `name` 就是两个 claims。

**先看全景，再动手**：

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

**这张图里，红色的"密钥"是整个安全的地基**——上一篇 §2.5 讲过，攻击者造不出签名就是因为没有它。**所以本系列会反复强调密钥怎么管**，但那是 05 篇的事，这一篇我们先让它跑起来。


## 2. 第一步：造一把密钥（对应上一篇 §2.5 的"密钥"）

上一篇你用的是命令行里硬写的 `"my-secret"`。**真实系统绝对不能这么干**——原因很直接：**任何人看到你的代码就知道密钥，就能伪造 token**。

但先别急，我们**先用一个"明文的密钥"把流程跑通**，看清每一步；然后立刻改进。

### 2.1 最简单版本：一个字符串当密钥

```java
import java.nio.charset.StandardCharsets;
import javax.crypto.spec.SecretKeySpec;

// 把一段文本变成 Java 能用的密钥对象
String secretText = "my-super-secret-key-32-bytes!!";   // 临时用，后面会改
SecretKeySpec key = new SecretKeySpec(
        secretText.getBytes(StandardCharsets.UTF_8),   // 字符串 → 字节数组
        "HmacSHA256");                                  // ★ 算法名，要和签名算法一致
```

**逐个解释**：

| 代码 | 干什么 | 为什么需要 |
|------|--------|-----------|
| `getBytes(StandardCharsets.UTF_8)` | 把字符串变成字节数组 | HMAC 算的是**字节**，不是文本 |
| `StandardCharsets.UTF_8` | 指定编码方式 | 不指定会用系统默认编码，**不同机器结果可能不同**——这是跨平台 bug 的常见来源 |
| `new SecretKeySpec(..., "HmacSHA256")` | 包成 Java 的密钥对象 | Spring Security 的 API 要的是 `SecretKey`，不是 `String` |
| `"HmacSHA256"` | JCA 的算法名 | 与上一篇 `alg: HS256` 对应 |

> **术语前缀**：`JCA` = Java Cryptography Architecture，JDK 自带的密码学框架。它的算法名（`HmacSHA256`）和 JWT 规范里的算法标识（`HS256`）**是同一样东西的两种叫法**——写代码时两者都要出现，别搞混。

### 2.2 立刻改进：密钥不能短，也不能是明文

这里有两个问题，**都很实际**：

**问题一：密钥太短，等于没有**。

HMAC-SHA256 的**安全强度上限就是密钥长度**。如果你用 `"123456"`（6 字节），攻击者不需要破解 SHA256——他只要**暴力试**几百万个常见口令，几分钟就能试出来。一旦试出来，他就能伪造任何身份的 token。

**硬规则：HMAC 密钥不得少于 32 字节。**

**问题二：密钥写在代码里 = 公开**。这不用多解释。

**正确的做法**：用随机数生成 32 字节，存到环境变量里。

```java
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 【一次性工具类】生成一把合规的密钥。
 * 跑一次，把输出存进环境变量，然后这个类就可以删了 —— 它不属于应用代码。
 */
public class GenerateKey {
    public static void main(String[] args) {
        byte[] keyBytes = new byte[32];              // ★ 32 字节 = 256 bit，这是 HMAC-SHA256 的下限
        new SecureRandom().nextBytes(keyBytes);      // ★ SecureRandom，不能用 java.util.Random
        String encoded = Base64.getEncoder().encodeToString(keyBytes);
        System.out.println("把这行存进环境变量 JWT_SECRET：");
        System.out.println(encoded);
    }
}
```

运行它，你会得到类似 `k7Jx2mP9...==` 这样的一串。**把它记下来，下一步要用。**

**两个为什么**：

| 疑问 | 答案 |
|------|------|
| 为什么是 32 字节？ | HMAC-SHA256 的输出摘要正好是 256 bit = 32 字节。**密钥比摘要短时，实际安全强度就等于密钥长度**——攻击者直接爆破密钥，比攻击 SHA256 容易得多 |
| 为什么不能用 `new Random()`？ | `java.util.Random` 是**可预测**的（知道几个输出就能反推种子），而 `SecureRandom` 用操作系统熵源。**用 `Random` 生成的密钥等于没生成** |

### 2.3 验证密钥长度真的会被检查

我们写代码时应该**主动检查**，宁可启动失败也不要带着弱密钥跑起来：

```java
byte[] keyBytes = Base64.getDecoder().decode(System.getenv("JWT_SECRET"));
if (keyBytes.length < 32) {
    throw new IllegalStateException(
            "密钥太短：需要至少 32 字节，实际 " + keyBytes.length + " 字节。" +
            "短密钥可以被暴力破解，攻击者将能伪造任意用户的 token。");
}
```

**为什么宁可抛异常也不要"警告一下继续跑"**：带着 `"123456"` 这样的密钥跑起来的系统，**看起来一切正常**，没有任何报错，但任何人都能伪造管理员 token。**这种"静默的危险"比启动失败严重得多。**


## 3. 第二步：组装 claims，交给框架签名

现在是核心部分。**我们要做的是把上一篇手工拼的那两段 JSON，用 Java 对象的形式表达出来。**

### 3.1 先认识 JwtClaimsSet

Spring Security 提供了一个叫 `JwtClaimsSet` 的类，**它就代表"Payload 里那一堆键值对"**。用它的 `builder()` 来组装：

```java
import java.time.Instant;
import java.time.Duration;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;   // ★ javap 实证

Instant now = Instant.now();

JwtClaimsSet claims = JwtClaimsSet.builder()
        .subject("1001")                              // sub
        .issuer("demo-app")                           // iss
        .issuedAt(now)                                // iat
        .expiresAt(now.plus(Duration.ofMinutes(15)))  // exp
        .id(UUID.randomUUID().toString())             // jti
        .claim("name", "张三")                         // 自定义 claim
        .build();
```

**`builder()` 的完整方法清单**（`javap` 实证自 `spring-security-oauth2-jose-7.1.0.jar`）：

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

**坑一：`audience` 只接受 `List<String>`，没有单字符串的版本。**

```java
.audience("my-app")                  // ❌ 编译不过
.audience(List.of("my-app"))         // ✅ 必须包成 List
```

**坑二：`.id()` 写出来的字段叫 `jti`。**

方法名和字段名不一样，找的时候容易懵。`jti` 是 "JWT ID" 的缩写，**每条 token 必须是唯一的**（它的用途在 05 篇讲吊销时会兑现）。

### 3.2 这七个标准字段是什么（一张表讲完）

其实 JWT 规范里定义了**七个标准字段**，上面表里的前七个就是它们。**规范给它们定名字和含义，是为了让所有 JWT 实现都能互相理解。**

| 字段 | 全称 | 通俗解释 | 谁会用 |
|------|------|---------|--------|
| `iss` | Issuer | "谁签发的" | 校验方：确认是我认可的签发方 |
| `sub` | Subject | "这是谁的" | 业务代码：拿到用户 ID |
| `aud` | Audience | "给谁用的" | 校验方：确认这条 token 是发给我的 |
| `exp` | Expiration | "什么时候过期" | 校验方：确认没过期 |
| `nbf` | Not Before | "什么时候才能开始用" | 少用，一般提前签发时才需要 |
| `iat` | Issued At | "什么时候签的" | 可用于判断 token 有多旧 |
| `jti` | JWT ID | "这条 token 的编号" | 05 篇：作废某条 token 时用它定位 |

> **重要提醒**：**这些字段只写不校验！** 你写了 `iss: "demo-app"`，不代表校验方会去检查它——**校验是另一套动作**，是 02 篇的内容。这里先埋一个伏笔：**光写不检查，等于白写。**

**时间格式的坑（必须现在说清）**：

`expiresAt` 接受的是 Java 的 `Instant`。**不要**自己算毫秒塞进去：

```java
// ❌ 错误：把毫秒当秒塞进去
long wrong = System.currentTimeMillis();          // 这是毫秒，比如 1799552000000
// 转成 JWT 的 NumericDate（秒）后，会变成几万年之后 —— token 实际上永不过期

// ✅ 正确：用 Instant，框架负责转成秒
Instant correct = Instant.now().plus(Duration.ofMinutes(15));
```

> **术语前缀**：JWT 里的时间叫 **NumericDate**，是"从 1970-01-01 00:00:00 UTC 起算的**秒数**"。Java 里 `Instant.getEpochSecond()` 拿的是秒，`System.currentTimeMillis()` 拿的是**毫秒**。**差 1000 倍。**

**为什么这个坑很危险**：多写三个零不会报错、不会抛异常，token 照样能签出来、能验通过，**只是它永远不会过期**。这是"静默的安全漏洞"的典型——测试期完全看不出来。

### 3.3 组装 JwtEncoder 并签名

有了 claims 和密钥，现在把 encoder 造出来（**对应上一篇 §2.5"用密钥算 HMAC"**）：

```java
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;         // ★ javap 实证：HS256/HS384/HS512
import org.springframework.security.oauth2.jwt.Jwt;                       // ★ javap 实证
import org.springframework.security.oauth2.jwt.JwtEncoder;                // ★ javap 实证
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;      // ★ javap 实证
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;          // ★ javap 实证

// ① 从 2.2 生成的那串 Base64 还原出密钥
byte[] keyBytes = java.util.Base64.getDecoder().decode(System.getenv("JWT_SECRET"));
SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");

// ② 造 encoder —— 告诉它用什么密钥、什么算法
JwtEncoder encoder = NimbusJwtEncoder
        .withSecretKey(key)                    // ★ javap 实证：SecretKeyJwtEncoderBuilder
        .algorithm(MacAlgorithm.HS256)         // ★ javap 实证：与上一篇的 alg:HS256 对应
        .build();

// ③ 签名 —— 这一步内部做了上一篇手工做的那三件事
Jwt jwt = encoder.encode(JwtEncoderParameters.from(claims));   // ★ javap 实证：from(JwtClaimsSet)

// ④ 拿到最终的三段字符串
String token = jwt.getTokenValue();
System.out.println(token);
```

**跑完之后，你会看到一条和上一篇手工拼的**形状完全一样**的字符串。**形状一样、内容一样、机制一样——只是框架帮你把细节做对了。

### 3.4 验证：解开看看是不是我们要的内容

别急着信框架，**亲眼确认它做对了**。加上这几行：

```java
System.out.println("=== 三段结构 ===");
String[] parts = token.split("\\.");
System.out.println("段数：" + parts.length);            // 预期：3

System.out.println("=== Header（第一段）===");
System.out.println(new String(java.util.Base64.getUrlDecoder().decode(parts[0])));
// 预期：{"alg":"HS256"}

System.out.println("=== Payload（第二段）===");
System.out.println(new String(java.util.Base64.getUrlDecoder().decode(parts[1])));
// 预期：能看到 sub、iss、exp、jti 和 name

System.out.println("=== 签名（第三段）===");
System.out.println(parts[2]);
// 预期：一串 Base64URL 乱码
```

**`Base64.getUrlDecoder()` 用的就是 Base64URL**（上一篇 §3.5 讲的那个变体），所以能直接解开 JWT 的段，不用手工把 `-` `_` 换回去。

### 3.5 完整可运行的程序

把上面各步拼起来。**这是一个独立的 `main` 程序，可以直接跑：**

```java
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * 最小可运行的 JWT 签发示例。
 * 运行前需设置环境变量 JWT_SECRET（用 GenerateKey 生成的那串）。
 */
public class FirstTokenDemo {

    public static void main(String[] args) {
        // ① 密钥：从环境变量读，校验长度
        String secretBase64 = System.getenv("JWT_SECRET");
        if (secretBase64 == null) {
            throw new IllegalStateException("缺少环境变量 JWT_SECRET，请先用 GenerateKey 生成");
        }
        byte[] keyBytes = Base64.getDecoder().decode(secretBase64);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("密钥太短：需要 ≥32 字节，实际 " + keyBytes.length);
        }
        SecretKeySpec key = new SecretKeySpec(keyBytes, "HmacSHA256");

        // ② encoder：密钥 + 算法
        JwtEncoder encoder = NimbusJwtEncoder
                .withSecretKey(key)
                .algorithm(MacAlgorithm.HS256)
                .build();

        // ③ claims：这条 token 代表谁、什么时候过期
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("demo-app")                            // 谁签的
                .subject("1001")                               // 是谁
                .audience(java.util.List.of("my-api"))         // 给谁用（注意是 List）
                .issuedAt(now)                                 // 什么时候签的
                .expiresAt(now.plus(Duration.ofMinutes(15)))   // 15 分钟后过期
                .id(UUID.randomUUID().toString())              // 唯一编号
                .claim("name", "张三")                          // 自定义字段
                .build();

        // ④ 签名
        Jwt jwt = encoder.encode(JwtEncoderParameters.from(claims));
        String token = jwt.getTokenValue();

        // ⑤ 打印并解剖，确认框架做对了
        System.out.println("=== 完整 token ===");
        System.out.println(token);

        String[] parts = token.split("\\.");
        System.out.println("\n=== 段数：" + parts.length + "（预期 3）===");

        System.out.println("\n=== Header ===");
        System.out.println(new String(Base64.getUrlDecoder().decode(parts[0])));

        System.out.println("\n=== Payload ===");
        System.out.println(new String(Base64.getUrlDecoder().decode(parts[1])));
    }
}
```

**跑完对照预期输出**：

```text
=== 完整 token ===
eyJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJkZW1vLWFwcCIsInN1YiI6IjEwMDEiLCJhdWQiOlsi...

=== 段数：3（预期 3）===

=== Header ===
{"alg":"HS256"}

=== Payload ===
{"iss":"demo-app","sub":"1001","aud":["my-api"],"iat":...,"exp":...,"jti":"...","name":"张三"}
```

**看到 Payload 那行了吗——`name` 是"张三"，是人能读的。** 这正是上一篇 §5.1 讲的第一条边界：

> **Payload 是明文可读的。** 你刚才亲眼看到它了。

**所以：永远不要把密码、身份证号、密钥放进 claims。** 判断口诀还是那句——**你愿不愿意把它印在明信片上寄出去？**


## 4. claims 该放什么：一个判断办法

现在你能签发 token 了，下一个问题很实际：**Payload 里到底放什么？**

### 4.1 唯一的判断办法

不要背清单，用一个问题来判断：

> **这个字段，校验方不查数据库能不能直接派上用场？**

能 → 放。不能 → 不放（让业务代码自己去查）。

**为什么用这个标准**：JWT 的核心价值就是"不查表"。如果放的字段校验方拿到也用不上、还得去查库，那它进 claims 只是白白增加了 token 体积（**每个请求都要多传这些字节**）。

### 4.2 该放的

| 该放 | 例子 | 为什么 |
|------|------|--------|
| **稳定的用户标识** | `sub = "1001"` | 校验方靠它知道"这是谁"。**用 ID 不用用户名**——用户名会改，ID 不会 |
| **过期时刻** | `exp` | 没有它 token 永不过期（02 篇会讲怎么校验） |
| **签发方 / 受众** | `iss` / `aud` | 防止"别人的 token 拿来用"（02 篇展开） |
| **唯一编号** | `jti` | 05 篇讲"作废某条 token"时靠它 |
| **粗粒度角色**（有节制） | `roles: ["ADMIN"]` | 省一次查库。代价见 4.4 |
| **租户标识** | `tenantId` | 多租户系统每个请求都要用 |

### 4.3 不该放的

| 不该放 | 具体例子 | 为什么 |
|--------|---------|--------|
| **密码、密钥** | 密码、API Key | Payload 明文可读（你刚在 3.5 亲眼看到了） |
| **个人敏感信息** | 身份证号、手机号、银行卡 | 每个请求都在传输它，还会落进日志、代理、浏览器历史 |
| **细粒度权限清单** | 几十条 `permission` | token 体积爆炸；且权限变更要重新登录才生效 |
| **经常变的数据** | 余额、积分、状态 | 签发的瞬间就冻结了，和真实数据必然不一致 |
| **组合起来能推出敏感信息** | 部门 + 职级 + 工号 | 单看无害，拼起来可能是完整员工画像 |

### 4.4 一个需要判断的地方：权限要不要放

这是唯一需要你自己权衡的，**收益和代价是一体两面**：

| | 放进 claims | 不放进 claims |
|---|-----------|--------------|
| **好处** | 校验方免查库 | 权限可以实时变更 |
| **代价** | 权限变更要等 token 过期才生效 | 每次请求要查一次权限 |

**一个简单的判断办法**：

> **你能否接受"这个权限在 token 过期前一直是最旧的"？**

- **能 → 放**。比如 `roles: ["ADMIN"]` 这种粗粒度角色，改了角色让人重新登录一次，业界普遍接受。
- **不能 → 不放**。比如"能否导出财务部 P2 报表"这种细粒度权限，变更频繁，应该每次查缓存。

### 4.5 时效怎么定

| 类型 | 典型有效期 | 为什么 |
|------|-----------|--------|
| **access token**（访问用的） | 5~30 分钟 | 越短越安全，泄露窗口越小 |
| **refresh token**（换票用的） | 7~30 天 | 长期凭证，但必须存储于服务端可撤销 |

**这里要立一条纪律，05 篇会兑现它的重要性**：

> **不要把 access token 设成 7 天。**

**根本原因**：JWT 有一个天生的短板——**发出去就收不回来**（不像 session，服务器删了记录就失效了）。所以你唯一能控制损失的手段就是"让它很快自己过期"。**把有效期设得很长，等于放弃了这个唯一手段。**

**为什么是 15 分钟**：这是"用户不用频繁重新登录"和"泄露窗口尽量小"之间的常见平衡点。而 15 分钟也**大于时钟偏差的容忍度**（两台机器的时钟可能差几十秒，02 篇会讲这个细节）。


## 5. 我们走到了哪

**这一篇你学到了**：

| 概念 | 一句话 |
|------|--------|
| **密钥长度** | HMAC 密钥必须 ≥ 32 字节，短密钥可被暴力破解 |
| **`SecureRandom`** | 生成密钥必须用它，`Random` 是可预测的 |
| **宁可启动失败** | 密钥不合格就抛异常——带弱密钥静默运行比启动失败严重得多 |
| **`SecretKeySpec`** | 把字符串密钥包成 Java 的 `SecretKey` 对象；算法名要写成 `"HmacSHA256"` |
| **`JwtClaimsSet.builder()`** | 组装 claims 的方式，有七个标准字段的专用方法 + `.claim()` 放自定义字段 |
| **七个标准字段** | `iss` `sub` `aud` `exp` `nbf` `iat` `jti` —— **只写不校验**（校验是 02 篇） |
| **`audience` 只收 List** | 没有单字符串重载，要写 `List.of("x")` |
| **`.id()` 就是 `jti`** | 方法名和字段名不同 |
| **NumericDate** | JWT 里的时间是**秒**不是毫秒；用 `Instant` 让框架转换 |
| **claims 判断法** | 校验方不查库能直接用的才放；敏感数据、细粒度权限、易变数据不放 |
| **时效** | access token 5~30 分钟；**短时效是 JWT 唯一能控制损失的手段** |

### 三个确认问题

不看上文，试着回答：

1. 为什么 HMAC 密钥不能短于 32 字节？攻击者破解短密钥时，攻击的是 SHA256 还是密钥本身？（§2.2）
2. `.audience("x")` 为什么编译不过？（§3.1）
3. 写 `exp` 的时候如果误把毫秒当秒塞进去，会有什么后果？为什么这个 bug 很难被发现？（§3.2）
4. 你刚打印出的 Payload 里能看到 `"name":"张三"`——这说明什么？由此得出哪条纪律？（§3.5 / §4.3）
5. "这个权限要不要放进 token"，判断办法是什么？（§4.4）

**下一篇**：[02-校验：证明没被改过](02-第一次校验token.md) — 用代码验证签名、检查有效期和签发方，并看懂"验签通过 ≠ 可以信任"。


> **想先看看自己签的 token 长什么样？** 跑一遍 3.5 的完整程序，把打印出来的 token 复制到 https://jwt.io 的输入框里——它会帮你把三段解开显示。**注意：只在本地试，别把真实系统的 token 贴到任何在线工具上**（那等于把 token 交给了第三方）。
