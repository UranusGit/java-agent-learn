# 附录 26：JWT 与令牌工程 — 06-企业 IdP 集成与 JWKS

> **定位**：前五篇的密钥都是**你自己的**——你生成、你保管、你轮换。这一篇换一个前提：**token 是别人签的**（企业的统一登录系统），你只负责验。这带来一个全新的问题——**你手上没有那人的密钥，怎么验他的签名？**
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT] 至 [05-进阶专题：密钥轮换与吊销]。**特别是 05 篇 §2.5-2.8**（`kid` 与 JWKS），本篇是它的"消费侧"延伸。
>
> **分工声明（沿用 [附录 08-Agent安全深度/05-用户身份联邦与企业权限传导 §1.1] 的姊妹篇惯例）**：本篇只做 **JWT 机制层**——JWKS 怎么拉、公钥怎么换、缓存怎么做。至于"企业身份如何传导成 Agent 权限、RBAC/ABAC 怎么过滤工具"，仍归 `附录 08/05`，**本篇不重复**。
>
> **怎么看到结果**：本篇的代码都在 `src/test/java/test/test26/test/Test06.java` 里，**每个知识点一个 `@Test` 方法**。**跑哪个方法、该看到什么，每一步都写明了。**
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点方法左边绿三角；或 `mvn test -Dtest='test.test26.test.Test06#test01'` |
> | **看输出** | 方法里的 `System.out.println` 打在控制台 |
> | **API 口径** | Spring Security 7.1.0 + nimbus-jose-jwt 10.9（本地 jar `javap` 实证）、Java 21 |
> | **依赖** | 需要 `spring-boot-starter-oauth2-resource-server`（加法见 [03 篇 §2](03-接进SpringBoot项目.md)） |
> | **离线可跑** | 06 篇的实验**不依赖外网**：JDK 自带 `com.sun.net.httpserver` 起一个本地 JWKS 端点，再让 decoder 去拉它。真实 IdP 的观察放在 §7.1（curl，需外网） |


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


## 2. 先把你要消费的东西看清楚：JWKSet

在接线之前，先弄明白 **JWKS 端点返回的那个东西，在 Java 里长什么样**。它是 nimbus 的 `JWKSet`——一个"密钥的集合"，内部按 `kid` 组织。

### 2.1 跑一次：看看密钥集里有什么

**建 `Test06.java`**（文件路径：`src/test/java/test/test26/test/Test06.java`）：

```java
package test.test26.test;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;                          // ★ nimbus 的 RSA 密钥类
import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test06 {

    @Test
    void test01() throws Exception {
        RSAKey k = newRsaKey("k-2026-10");          // 造一把 RSA 密钥（下面有辅助方法）
        JWKSet set = new JWKSet(List.of(k));        // 用 List<JWK> 构造密钥集

        System.out.println("密钥集大小 = " + set.size());
        System.out.println("包含非公开密钥 = " + set.containsNonPublicKeys());

        // ★ 按 kid 取密钥 —— 这就是"内存里按 kid 索引"，不用自己建 Map
        var found = set.getKeyByKeyId("k-2026-10");
        System.out.println("getKeyByKeyId(\"k-2026-10\") -> 类型=" + found.getKeyType()
                + " kid=" + found.getKeyID() + " use=" + found.getKeyUse()
                + " 位数=" + ((RSAKey) found).size());
        System.out.println("getKeyByKeyId(\"不存在的kid\") = " + set.getKeyByKeyId("不存在的kid"));

        // ★ 关键一问：哪种序列化形态会把私钥发出去？
        Object pubKey = ((List<?>) set.toJSONObject().get("keys")).get(0);
        Object fullKey = ((List<?>) set.toJSONObject(false).get("keys")).get(0);
        Map<String, Object> pub = (Map<String, Object>) pubKey;
        Map<String, Object> full = (Map<String, Object>) fullKey;

        System.out.println("toJSONObject()      第一把密钥字段 = " + new TreeSet<>(pub.keySet())
                + "   含 \"d\" ? " + pub.containsKey("d"));
        System.out.println("toJSONObject(false) 第一把密钥字段 = " + new TreeSet<>(full.keySet())
                + "   含 \"d\" ? " + full.containsKey("d"));
        System.out.println("toPublicJWKSet().toString() 含 \"d\" ? "
                + set.toPublicJWKSet().toString().contains("\"d\""));
        System.out.println("单把 JWK.toString() 含 \"d\" ? " + k.toString().contains("\"d\"")
                + "   ← ★ 这一行就是泄露面");
        System.out.println("只公钥的 JWKS = " + JSONObjectUtils.toJSONString(set.toJSONObject()).length()
                + " 字节；含私钥 = " + JSONObjectUtils.toJSONString(set.toJSONObject(false)).length()
                + " 字节");
    }

    /** 造一把带 kid 的 RSA 密钥：公钥 + 私钥 + 用途 */
    private static RSAKey newRsaKey(String kid) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);                                     // 2048 位是 RSA 的下限
        KeyPair kp = g.generateKeyPair();
        return new RSAKey.Builder((RSAPublicKey) kp.getPublic()) // ★ javap 实证：Builder(RSAPublicKey)
                .privateKey((RSAPrivateKey) kp.getPrivate())     // ★ javap 实证：privateKey(RSAPrivateKey)
                .keyID(kid)                                      // ★ javap 实证：设置 kid
                .keyUse(KeyUse.SIGNATURE)                        // 标明用途：签名
                .build();
    }
}
```

**跑 `test01`，你会看到**（实测输出）：

```text
密钥集大小 = 1
包含非公开密钥 = true
getKeyByKeyId("k-2026-10") -> 类型=RSA kid=k-2026-10 use=sig 位数=2048
getKeyByKeyId("不存在的kid") = null
toJSONObject()      第一把密钥字段 = [e, kid, kty, n, use]   含 "d" ? false
toJSONObject(false) 第一把密钥字段 = [d, dp, dq, e, kid, kty, n, p, q, qi, use]   含 "d" ? true
toPublicJWKSet().toString() 含 "d" ? false
单把 JWK.toString() 含 "d" ? true   ← ★ 这一行就是泄露面
只公钥的 JWKS = 414 字节；含私钥 = 1656 字节
```

**逐行看这份输出**：

| 输出 | 说明 |
|------|------|
| `getKeyByKeyId(...)` 返回 `RSA / kid / use / 2048` | **`JWKSet` 内部就是按 `kid` 组织的**——你不用自己维护一个 `Map<String, JWK>` |
| 不存在的 kid 返回 `null` | 记住：**返回 null，不抛异常**。所以 §4.3 讲的"未命中就重拉"能成立 |
| `toJSONObject()` 字段只有 5 个 | ★ 它**默认只输出公钥**（`n` 是模数、`e` 是指数——公钥就这两样） |
| `toJSONObject(false)` 多了 `d p q dp dq qi` | ★ 这些**全是私钥参数**。`false` 表示"不限制成公开密钥" |
| **`单把 JWK.toString()` 含 `"d"` → true** | ★★ **这是最容易踩的一脚**：把**单把** `JWK` 直接 `toString()` 或 `toJSONString()`，私钥会被原样打印出来 |
| 414 字节 vs 1656 字节 | 私钥版是公钥版的 4 倍大——**体积差一眼可见** |

> **纪律**：暴露 JWKS 端点时，**一定走 `toPublicJWKSet()` 或 `toJSONObject()`**（两者都只出公钥），**绝不要 `forEach(k -> out.print(k.toString()))`**。
>
> **注意用词的精确性**：很多资料说"`JWKSet.toString()` 会带私钥"——**实测是 `false`**（`toString()` 内部走的是只公钥的路径）。真正会带私钥的是 **`JWKSet.toString(false)`**（1649 字节、含 `"d"`）和**单把 `JWK.toString()`**。

### 2.2 两种构建器：本篇第一个必须记住的点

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

> **`withIssuerLocation` 会顺带校验 `iss`（这是它最大的价值）；`withJwkSetUri` 不会——你必须自己补。** §3.3 会**跑给你看**这个差别。

**为什么这件事在 IdP 场景特别要紧**：02 篇 §3.3 讲过，`iss` 校验缺失意味着"任何能用这把公钥验签的 token 都被接受"。而 IdP 场景下，**同一个 IdP 通常给多个应用签 token**——没有 `iss` 校验，你分不清"这条 token 是给谁的"。


## 3. 最小闭环：真的拉一次 JWKS 来验签

看懂了 `JWKSet`，就可以接线了。**为了离线也能跑**，我们自己起一个 JWKS 端点，然后让 decoder 去拉它。

### 3.1 跑一次：从 JWKS 端点拉公钥、验签

**在 `Test06` 里加方法**（文件路径：`src/test/java/test/test26/test/Test06.java`）：

```java
    @Test
    void test02() throws Exception {
        RSAKey k = newRsaKey("k-2026-10");
        try (JwksServer srv = new JwksServer(new JWKSet(k))) {     // 起本地 JWKS 端点（辅助类见下）
            String token = sign(k, "https://idp.corp.com", "user-1001");   // 模拟 IdP 签的 token

            // ★ 关键一行：只给一个 JWKS 地址，不给任何密钥
            var decoder = NimbusReactiveJwtDecoder.withJwkSetUri(srv.url()).build();
            var jwt = decoder.decode(token).block();

            System.out.println("JWKS 地址 = " + srv.url());
            System.out.println("拉取次数 = " + srv.hits.get());
            System.out.println("校验通过 -> sub = " + jwt.getSubject() + ", iss = " + jwt.getIssuer());
            System.out.println("token header 里的 kid = " + jwt.getHeaders().get("kid"));
        }
    }
```

**这一步新增两个辅助成员**（同一个文件，放在 `Test06` 内；辅助方法不算"知识点"，但它们是被后面每一步复用的基建）：

```java
    /** 用某把密钥签一条 token —— 模拟 IdP 的签发动作 */
    private static String sign(RSAKey key, String issuer, String subject) {
        var encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
        java.time.Instant now = java.time.Instant.now();
        var claims = JwtClaimsSet.builder()
                .issuer(issuer).subject(subject)
                .issuedAt(now).expiresAt(now.plus(java.time.Duration.ofMinutes(15)))
                .build();
        // ★ header 里带上 kid —— 模拟真实 IdP：token 自带"我是哪把钥匙签的"
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.getKeyID()).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    /** 本地 JWKS 端点：离线可跑、body 可变、能数十拉了几次 */
    private static class JwksServer implements AutoCloseable {
        final com.sun.net.httpserver.HttpServer server;
        volatile String body;                   // 端点返回的内容（换钥时改它）
        final java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();

        JwksServer(JWKSet initial) throws java.io.IOException {
            server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            body = initial.toPublicJWKSet().toString();     // ★ 只发公钥（§2.1 的纪律）
            server.createContext("/jwks", ex -> {
                hits.incrementAndGet();                     // 每次被拉都 +1 —— 用它观察缓存行为
                byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
        }

        void set(JWKSet s) {
            body = s.toPublicJWKSet().toString();
        }

        public void close() {
            server.stop(0);
        }
    }
```

**这一步新增的 import**（文件顶部）：

```java
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
```

**跑 `test02`，你会看到**（实测输出）：

```text
JWKS 地址 = http://127.0.0.1:64955/jwks
拉取次数 = 1
校验通过 -> sub = user-1001, iss = https://idp.corp.com
token header 里的 kid = k-2026-10
```

> **端口每次不同**（用了 `0` = 让系统随机分配空闲端口，避免端口冲突），所以你的输出里端口号会变；**其余字段完全一致**。
>
> 如果控制台出现一行 `Unable to load io.netty.resolver.dns.macos.MacOSDnsServerAddressStreamProvider` 的 ERROR，**可以忽略**——那是 netty 在 macOS 上的 DNS 解析器提示，与结果无关。

**这份输出证明了三件事**：

| 现象 | 含义 |
|------|------|
| `拉取次数 = 1` | decoder 真的去请求了那个地址——**它手上没有密钥，密钥是"拉"来的** |
| `校验通过` | 服务端只有一个 JWKS 地址，`withJwkSetUri` 让它自己去取公钥完成验签 |
| `kid = k-2026-10` | 服务端**按 token header 里的 kid 去密钥集里找**对应的公钥（§4.1 展开） |

### 3.2 方式 A 的代价

**`withIssuerLocation` 启动时会去请求 IdP 的发现文档**。这意味着：

- **IdP 没起来 → 你的服务也起不来**（启动期依赖）
- 发现文档的地址必须**在启动时可达**

**这是一把双刃剑**：

| | 好处 | 代价 |
|---|------|------|
| `withIssuerLocation` | 自动配好所有端点、自动校验 `iss`、换地址不用改配置 | **启动期强依赖 IdP** |
| `withJwkSetUri` | 启动不依赖 IdP（首次验签才拉） | 要自己补 `iss` 校验、端点是硬编码的 |

**判断办法**：

> **你的服务能不能容忍"IdP 挂了就起不来"？** 能（大多数内部系统可以）→ 用方式 A；不能（IdP 是外部第三方的）→ 用方式 B + 自己补 `iss`。

### 3.3 跑一次：亲眼看到"方式 B 不校验 iss"

**这是本篇最重要的验证**，它把 §2.2 的警告变成你亲眼所见。

**在 `Test06` 里加方法**：

```java
    @Test
    void test03() throws Exception {
        RSAKey k = newRsaKey("k-2026-10");
        try (JwksServer srv = new JwksServer(new JWKSet(k))) {
            // ★ 同一条公钥能验签，但 iss 指向"另一个系统"
            String evil = sign(k, "https://evil.example.com", "user-1001");

            // 方式 B：只配 JWKS，不补 iss
            var onlyJwks = NimbusReactiveJwtDecoder.withJwkSetUri(srv.url()).build();
            var ok = onlyJwks.decode(evil).block();
            System.out.println("方式 A（只配 JWKS，不补 iss）-> 通过，iss = " + ok.getIssuer());

            // 方式 B + 显式补 iss 校验
            var withIss = NimbusReactiveJwtDecoder.withJwkSetUri(srv.url()).build();
            withIss.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    new JwtTimestampValidator(),                      // 时间（默认容忍 60 秒）
                    new JwtIssuerValidator("https://idp.corp.com"))); // ★ 补上！方式 B 不自动做
            try {
                withIss.decode(evil).block();
                System.out.println("方式 B -> 通过（不应发生）");
            } catch (Exception e) {
                System.out.println("方式 B（补 iss 校验）-> " + e.getClass().getSimpleName());
                System.out.println("   消息 = " + e.getMessage());
            }
        }
    }
```

**这一步新增的 import**：

```java
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
```

**跑 `test03`，你会看到**（实测输出）：

```text
方式 A（只配 JWKS，不补 iss）-> 通过，iss = https://evil.example.com
方式 B（补 iss 校验）-> JwtValidationException
   消息 = The iss claim is not valid
```

**第一行就是那个漏洞**：**`iss` 是 `https://evil.example.com`（别人的系统），照样校验通过。** 因为 `withJwkSetUri` 只做两件事——按 `kid` 找公钥、验签名——**它不管这条 token 是谁签的、是签给谁的**。

**第二行是补上之后的正确行为**：`JwtIssuerValidator` 一比就把 token 拦下来了。

> **一句话**：**方式 B 的 `iss` 校验不是"可选加固"，是必须补的一环。** 漏了它，等于"任何能被我手上这把公钥验签的 token 我都认"。

**正确的补法（完整写法）**：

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
decoder.setJwtValidator(validator);        // ★ 覆盖式设入，不是追加式（02 篇 §3.5）
```


## 4. 公钥是怎么自动轮换的

**这是 JWKS 的核心价值，值得单独讲清它背后的机制。**

### 4.1 一切从 `kid` 开始

回忆 00 篇 §3.1 和 05 篇 §2.5：JWT 的 **Header（第一段）** 里有 `kid`——**说明"这条 token 是哪把钥匙签的"**。

```text
{"alg":"RS256","kid":"k-2026-10"}
```

**JWKS 端点返回的公钥列表里，每把公钥也带自己的 `kid`**（下面是 `test01` 里那把密钥的真实字段）：

```text
{"keys":[ { "kty":"RSA", "kid":"k-2026-09", "n":"...", "e":"AQAB", "use":"sig" } ]}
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

### 4.2 生产级的缓存配置（先看旋钮，再看机制）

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

**这些"默认值"到底是多少？跑一次看真数**。**在 `Test06` 里加方法**：

```java
    @Test
    void test04() {
        System.out.println("JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE    = "
                + JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE + " ms = "
                + (JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE / 1000) + " 秒");
        System.out.println("JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT = "
                + JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT + " ms = "
                + (JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT / 1000) + " 秒");
        System.out.println("JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME    = "
                + JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME + " ms = "
                + (JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME / 1000) + " 秒");
        System.out.println("JWKSourceBuilder.DEFAULT_RATE_LIMIT_MIN_INTERVAL = "
                + JWKSourceBuilder.DEFAULT_RATE_LIMIT_MIN_INTERVAL + " ms = "
                + (JWKSourceBuilder.DEFAULT_RATE_LIMIT_MIN_INTERVAL / 1000) + " 秒");
        System.out.println("RemoteJWKSet.DEFAULT_HTTP_CONNECT_TIMEOUT = "
                + RemoteJWKSet.DEFAULT_HTTP_CONNECT_TIMEOUT + " ms");
        System.out.println("RemoteJWKSet.DEFAULT_HTTP_READ_TIMEOUT    = "
                + RemoteJWKSet.DEFAULT_HTTP_READ_TIMEOUT + " ms");
        System.out.println("RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT      = "
                + RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT + " 字节 = "
                + (RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT / 1024) + " KB");
    }
```

**这一步新增的 import**：

```java
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RemoteJWKSet;
```

**跑 `test04`，你会看到**（实测输出）：

```text
JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE    = 300000 ms = 300 秒
JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT = 15000 ms = 15 秒
JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME    = 30000 ms = 30 秒
JWKSourceBuilder.DEFAULT_RATE_LIMIT_MIN_INTERVAL = 30000 ms = 30 秒
RemoteJWKSet.DEFAULT_HTTP_CONNECT_TIMEOUT = 500 ms
RemoteJWKSet.DEFAULT_HTTP_READ_TIMEOUT    = 500 ms
RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT      = 51200 字节 = 50 KB
```

**这些数字每个都有含义**：

| 常量 | 实测值 | 意味着什么 |
|------|--------|-----------|
| `DEFAULT_CACHE_TIME_TO_LIVE` | 300 秒（5 分钟） | 公钥缓存 5 分钟自动过期重拉 |
| `DEFAULT_CACHE_REFRESH_TIMEOUT` | 15 秒 | 刷新超过 15 秒就放弃（避免卡死） |
| `DEFAULT_REFRESH_AHEAD_TIME` | 30 秒 | 提前 30 秒刷新——**避开"过期瞬间的抖动"** |
| `DEFAULT_RATE_LIMIT_MIN_INTERVAL` | 30 秒 | ★ **两次主动拉取之间至少隔 30 秒**——这是 §4.3 防 DoS 的关键 |
| `DEFAULT_HTTP_CONNECT_TIMEOUT` / `READ_TIMEOUT` | 各 500 毫秒 | 拉取失败得很快，不会拖死线程 |
| `DEFAULT_HTTP_SIZE_LIMIT` | 50 KB | **响应体积上限**——防"对方返回超大响应打满内存" |

**四个值得单独说的配置**：

| 配置 | 解决什么问题 |
|------|------------|
| **`refreshAheadCache(true)`** | **提前刷新**——在缓存过期之前就去拉新的，**避免"过期瞬间的第一批请求要多等一次网络往返"**（这个抖动在高峰期很可观） |
| **`rateLimited(minInterval)`** | **限制重新拉取的最小间隔**——防止 §4.3 说的"不断未命中导致反复请求 IdP" |
| **`outageTolerant(true)`** | **容忍 IdP 短暂不可用**——IdP 抖动时用旧缓存继续服务，而不是立刻全线 401 |
| **`cacheForever()`** | ⚠️ **看起来省事，但要谨慎**——IdP 换密钥时你永远跟不上，**除非你同时用了"未命中就重拉"**（那条机制是独立于缓存的） |

**`outageTolerant` 是一个典型的取舍**：

| | 开启 | 关闭 |
|---|------|------|
| IdP 抖动时 | 用旧缓存继续服务（**可用性优先**） | 立刻拒绝所有请求（**安全优先**） |
| 风险 | 若 IdP 是因为"密钥泄露在紧急换钥"，你会继续接受**已被作废的旧密钥签的 token** | 用户被大规模登出 |

**判据**：**这段抖动期间，你能接受"旧密钥签的 token 继续被接受"吗？** 能（低风险业务、抖动通常只有几秒）→ 开；不能（金融/高危）→ 关。

### 4.3 跑一次：遇到不认识的 `kid` 就重新拉

现在看那条**让"自动轮换"真正成立**的机制：

> **如果 token 里的 `kid` 在你缓存的公钥列表里找不到，decoder 会重新去 JWKS 端点拉一次。**

**光看这句话没有说服力——我们数十出来。** **在 `Test06` 里加方法**：

```java
    @Test
    void test05() throws Exception {
        RSAKey k1 = newRsaKey("k1");
        RSAKey k2 = newRsaKey("k2");
        try (JwksServer srv = new JwksServer(new JWKSet(List.of(k1)))) {   // 一开始只有 k1
            var decoder = NimbusReactiveJwtDecoder.withJwkSetUri(srv.url()).build();
            String t1 = sign(k1, "https://idp.corp.com", "user-1001");

            decoder.decode(t1).block();
            System.out.println("① 首次用 k1 的 token 校验 -> 拉取次数 = " + srv.hits.get());

            decoder.decode(t1).block();
            System.out.println("② 再用同一条 -> 拉取次数 = " + srv.hits.get() + "（命中缓存，没再拉）");

            srv.set(new JWKSet(List.of(k1, k2)));      // ★ 模拟 IdP 轮换：端点里新增 k2
            String t2 = sign(k2, "https://idp.corp.com", "user-1002");
            decoder.decode(t2).block();
            System.out.println("③ IdP 换钥后，用 k2 的 token -> 拉取次数 = " + srv.hits.get()
                    + "（kid 未命中，重拉一次）");

            decoder.decode(t2).block();
            System.out.println("④ 再校验一次 k2 的 token -> 拉取次数 = " + srv.hits.get() + "（k2 已进缓存）");
        }
    }
```

**跑 `test05`，你会看到**（实测输出）：

```text
① 首次用 k1 的 token 校验 -> 拉取次数 = 1
② 再用同一条 -> 拉取次数 = 1（命中缓存，没再拉）
③ IdP 换钥后，用 k2 的 token -> 拉取次数 = 2（kid 未命中，重拉一次）
④ 再校验一次 k2 的 token -> 拉取次数 = 2（k2 已进缓存）
```

**四行输出正好画出这条机制的全过程**：

```mermaid
sequenceDiagram
    autonumber
    participant APP as 你的服务
    participant CACHE as 公钥缓存
    participant IDP as IdP JWKS 端点

    Note over APP,CACHE: 缓存里有 k1
    APP->>CACHE: token 的 kid = k1，找一下
    CACHE-->>APP: 找到 ✅（第 ① 次：首次要拉，所以拉取数 = 1）
    APP->>CACHE: 又来一条 kid = k1
    CACHE-->>APP: 找到 ✅（第 ② 次：没有再拉，还是 1）
    Note over IDP: IdP 轮换，端点新增 k2
    APP->>CACHE: token 的 kid = k2，找一下
    CACHE-->>APP: 没找到 ❌
    APP->>IDP: 重新拉 JWKS（第 ③ 次：拉取数变 2）
    IDP-->>APP: 公钥列表（现在有 k2 了）
    Note over APP: 更新缓存，用 k2 验签 ✅
```

**没有这条机制，IdP 每次换密钥你都要重启服务。**

**但它也带来一个风险**（§5.3 展开）：**如果攻击者能让你不断"未命中"，他就能迫使你的服务反复请求 IdP**——这是 DoS 的一种形态。所以生产环境必须有**频率限制**（就是 §4.2 表里那个 30 秒的 `DEFAULT_RATE_LIMIT_MIN_INTERVAL`）。

### 4.4 完整的生产级配置

```java
// 文件：demo/demoX/config/IdpJwtConfig.java（真实工程里放 config/ 目录）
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

@Configuration
public class IdpJwtConfig {

    /**
     * 生产级 decoder：直连 JWKS + 补齐 iss/aud 校验。
     * 用方式 B（withJwkSetUri）而非 withIssuerLocation —— 理由见 §3.2 的取舍表：
     * 这里选择"启动不依赖 IdP"，代价是自己补 iss 校验。
     */
    @Bean
    public ReactiveJwtDecoder idpJwtDecoder(
            @Value("${oidc.jwks-uri}") String jwksUri,
            @Value("${oidc.issuer}") String issuer,
            @Value("${oidc.audience}") String audience) {

        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withJwkSetUri(jwksUri)          // ★ javap 实证
                // ★ 实证：webClient(WebClient) —— 用于设超时，见 §5.1
                .webClient(WebClient.builder().build())
                .build();

        // ★ 关键：withJwkSetUri 不校验 iss，必须自己补（§3.3 已跑给你看）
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

**注意 `webClient(WebClient)` 那一段**——`javap` 实证它存在于 `JwkSetUriReactiveJwtDecoderBuilder` 上。**它的用途是给拉取 JWKS 的那个 HTTP 客户端配超时**，见 §5.1。


## 5. IdP 是个网络依赖：三个必须处理的工程问题

**这是本节的核心**。前五篇的校验是**纯本地计算**（密钥在内存里）；接入 JWKS 之后，**校验过程中可能发生网络调用**。这带来三个新问题。

### 5.1 问题一：IdP 响应慢会拖垮你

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

参照 nimbus 自己的默认值（§4.2 已跑出真数）：

| 常量 | 实测默认值 | 含义 |
|------|-----------|------|
| `RemoteJWKSet.DEFAULT_HTTP_CONNECT_TIMEOUT` | **500 ms** | 默认连接超时 |
| `RemoteJWKSet.DEFAULT_HTTP_READ_TIMEOUT` | **500 ms** | 默认读取超时 |
| `RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT` | **51200 字节（50 KB）** | **默认响应大小上限** |

**第三个值值得注意**——**JWKS 响应的体积有限制**。这是防止"IdP 返回一个超大的响应把你的内存打满"的保护。**如果 IdP 的公钥集合很大（比如上千个租户各一把），可能触到这个上限**——症状是"某些用户突然全部校验失败"。

> **注意一个容易混淆的点**：这几个 500 ms 是 **nimbus 自带 HTTP 客户端**的默认值；`NimbusReactiveJwtDecoder` 在 WebFlux 里用的是 **WebClient**（reactive 栈），它的默认超时**不来自**这三个常量。所以 §3.1 那样 `withJwkSetUri(url)` 直接 build 时，**拉取超时是未显式设置的**——这就是"必须自己配 `webClient(...)`"的原因。

### 5.2 问题二：IdP 挂了怎么办

**这是接入 IdP 之后最需要提前想清楚的问题。** 三种策略：

| 策略 | 行为 | 适用 |
|------|------|------|
| **fail closed**（安全优先） | IdP 不可达 → 拒绝所有请求 | 高安全场景 |
| **fail open with cache**（可用性优先） | 用缓存的公钥继续服务 | 大多数业务系统 |
| **fail open（危险）** | 跳过校验放行 | **绝不允许** |

**"fail open（跳过校验）"为什么绝不能做**：它意味着**IdP 一挂，你的系统就对所有人敞开**。攻击者只需要 DoS 掉 IdP（或者只是等它自然抖动），就能完全绕过认证。

**`outageTolerant(true)`（§4.2）实现的就是第二种策略**——用旧缓存继续服务。

**第三种一定要在代码评审时盯住**：任何形式的 `catch (Exception e) { return true; }` 或"网络异常时跳过校验"都是严重缺陷。

### 5.3 问题三：被"未命中"打成 DoS

**回到 §4.3 那条机制**：

> 遇到不认识的 `kid` → 重新拉 JWKS。

**如果攻击者故意构造一批 `kid` 都不存在的 token**，每次请求都会触发一次 JWKS 拉取——**你的服务变成了对 IdP 的 DoS 放大器**。

**两级防护**：

1. **`rateLimited(minInterval)`**（§4.2）——限制重新拉取的最小间隔（默认就有 30 秒）。**这是必须确认开着的**。
2. **`kid` 格式预校验**——如果 `kid` 明显不合法（空、超长、含异常字符），**直接拒绝，不去拉取**。

**跑一次：看这层过滤把哪些 kid 挡在外面**。**在 `Test06` 里加方法**：

```java
    @Test
    void test06() {
        String[] samples = {
                "k-2026-10",                 // 正常
                "abc.def_123-XYZ",           // 点、下划线、中划线都是合法 kid 字符
                "",                          // 空
                "   ",                       // 空白
                "../../etc/passwd",          // ★ 路径穿越
                "a/b",                       // 斜杠
                "x".repeat(200)              // ★ 超长（垃圾 kid 刷拉取）
        };
        for (String s : samples) {
            System.out.println("kid = \""
                    + (s.length() > 20 ? s.substring(0, 20) + "…(共" + s.length() + " 字符)" : s)
                    + "\" -> " + (isPlausibleKid(s) ? "通过" : "拒绝（不去拉 JWKS）"));
        }
    }

    /** kid 的基本合法性检查，防止用垃圾 kid 触发无意义的 JWKS 拉取 */
    private static boolean isPlausibleKid(String kid) {
        return kid != null
                && !kid.isBlank()
                && kid.length() <= 128                       // 超长的直接拒绝
                && kid.matches("[A-Za-z0-9._-]+");           // 只允许常规字符
    }
```

**跑 `test06`，你会看到**（实测输出）：

```text
kid = "k-2026-10" -> 通过
kid = "abc.def_123-XYZ" -> 通过
kid = "" -> 拒绝（不去拉 JWKS）
kid = "   " -> 拒绝（不去拉 JWKS）
kid = "../../etc/passwd" -> 拒绝（不去拉 JWKS）
kid = "a/b" -> 拒绝（不去拉 JWKS）
kid = "xxxxxxxxxxxxxxxxxxxx…(共200 字符)" -> 拒绝（不去拉 JWKS）
```

**这条检查应该在 token 一进来就做**（早于任何网络操作）——它把你从"每个垃圾 kid 都换一次网络往返"变成"每个垃圾 kid 只费一次字符串匹配"。

> **它同时挡住了路径穿越**（09 篇 §3.1 展开）：**永远不要用 `kid` 去拼文件路径**。`../../etc/passwd` 这种 kid 在格式校验这一层就被拒了。


## 6. 密钥集的生产化存储

**这一节补 05 篇留下的一个缺口。**

05 篇 §2.6 讲了"双密钥并存"的四阶段轮换，§2.8 讲了怎么暴露 JWKS 端点。**但有一个问题它没答**：

> **多把密钥并存时，密钥集本身存在哪、启动时怎么装载、内存里怎么按 `kid` 索引？**

### 6.1 密钥集的三种存储形态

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
    JWK getKeyByKeyId(String kid)    // ★ 按 kid 取密钥 —— 这就是内存索引（§2.1 已跑）
    JWKSet toPublicJWKSet()          // ★ 只留公钥（语义明确；见 §2.1 的实测表）
    int size() / boolean isEmpty()
    List<JWK> getKeys()
}
```

**`getKeyByKeyId(String)` 就是"内存里按 kid 索引"的答案**——你不用自己建 Map，`JWKSet` 内部就是按 `kid` 组织的。**跑一次看它怎么被 encoder 消费**。**在 `Test06` 里加方法**：

```java
    @Test
    void test07() throws Exception {
        RSAKey k1 = newRsaKey("k-2026-10");
        RSAKey k2 = newRsaKey("k-2026-11");
        JWKSet set = new JWKSet(List.of(k1, k2));

        // ImmutableJWKSet 是 JWKSource：encoder / decoder 真正消费的就是它
        JWKSource<SecurityContext> source = new ImmutableJWKSet<>(set);
        System.out.println("ImmutableJWKSet 里的密钥集大小 = "
                + ((ImmutableJWKSet<?>) source).getJWKSet().size());

        // 按 kid 选中密钥 —— 这就是"内存里按 kid 索引"，不需要自己建 Map
        var selector = new JWKSelector(new JWKMatcher.Builder().keyID("k-2026-11").build());
        List<JWK> picked = source.get(selector, null);
        System.out.println("按 kid=k-2026-11 选中 = " + picked.size() + " 把 -> kid=" + picked.get(0).getKeyID());

        // 用这个 source 造 encoder：header 里给哪个 kid，就用哪把私钥签
        var encoder = new NimbusJwtEncoder(source);
        java.time.Instant now = java.time.Instant.now();
        var claims = JwtClaimsSet.builder()
                .issuer("https://idp.corp.com").subject("user-1001")
                .issuedAt(now).expiresAt(now.plus(java.time.Duration.ofMinutes(15)))
                .build();
        String token = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).keyId("k-2026-11").build(), claims)).getTokenValue();
        String header = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[0]));
        System.out.println("签出来的 token header = " + header);
    }
```

**这一步新增的 import**：

```java
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
```

**跑 `test07`，你会看到**（实测输出）：

```text
ImmutableJWKSet 里的密钥集大小 = 2
按 kid=k-2026-11 选中 = 1 把 -> kid=k-2026-11
签出来的 token header = {"kid":"k-2026-11","alg":"RS256"}
```

**第二、三行合起来说明了一件事**：**"选哪把密钥"完全由 header 里的 `kid` 决定**——这就是 §4.1 那条"桥梁"在签发侧的样子。也正因为如此，**`kid` 是攻击者可控的输入**（§5.3、09 篇 §3.1 的防御就针对它）。

### 6.2 从密钥库装载多把密钥

```java
// 文件：demo/demoX/config/KeyStoreLoader.java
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

**这段需要先有一个密钥库**（运维侧动作，一次性）：

```bash
# 生成一个 JCEKS 密钥库，放两把签名密钥；★ 别名就是 kid
keytool -genkeypair -alias k-2026-10 -keyalg RSA -keysize 2048 -validity 365 \
  -keystore demo.jceks -storetype JCEKS -storepass changeit -keypass changeit -dname "CN=demo"
keytool -genkeypair -alias k-2026-11 -keyalg RSA -keysize 2048 -validity 365 \
  -keystore demo.jceks -storetype JCEKS -storepass changeit -keypass changeit -dname "CN=demo2"

# 看它装了什么
keytool -list -keystore demo.jceks -storetype JCEKS -storepass changeit
# 预期（实测）：
#   密钥库包含 2 个条目
#   k-2026-10, 2026年10月3日, PrivateKeyEntry,
#   k-2026-11, 2026年10月3日, PrivateKeyEntry,
```

> **为什么这里用"运维命令 + 讲解"而不是 `@Test`**：密钥库是**外部文件**，测试类要跑它就得先把文件放进 `src/test/resources/`。**这一步的核心是"装载逻辑对不对"，而装载逻辑消费的就是 §6.1 验证过的 `JWKSet` 结构**——所以本篇的 `@Test` 用"程序内生成的密钥"覆盖了同一套 API，密钥库只是把密钥来源换成文件而已。

**三条设计纪律**：

1. **密钥库别名直接当 `kid`**——让"存储层"和"协议层"用同一个标识，**避免维护一张额外的映射表**（那张表一定会漂移）。
2. **`keyUse(KeyUse.SIGNATURE)` 明确标注用途**——一个密钥集里可能同时有签名密钥和加密密钥，标注清楚能避免用错。
3. **`ImmutableJWKSet` 的取舍**——它不可变，意味着**运行期不能换密钥**。轮换后需要滚动重启（或自研 `JWKSource`）。**对低频轮换的场景，这是可接受的**（05 篇 §3.6 也说过：轮换是低频运维动作，重启可接受）。

### 6.3 消费侧 vs 生产侧的分工

**这一节容易混淆，用一张表理清**：

| | 你**签发** token（05 篇） | 你**消费** IdP 的 token（本篇） |
|---|---|---|
| 你的角色 | 认证服务 | 资源服务器 |
| 密钥从哪来 | **你生成、你保管** | **IdP 的 JWKS 端点** |
| 端点 | 你**暴露** JWKS | 你**请求** JWKS |
| 密钥形态 | 私钥 + 公钥（签发要私钥） | **只有公钥** |
| 缓存 | 不需要（密钥在内存） | **必须缓存**（每次拉取是网络调用） |
| 对应章节 | 05 篇 §2.8 + 本节 §6 | 本篇 §3–§5 |

**同一个服务可能同时是两者**——比如你的 Agent 平台既签发自己的 token（给外部调用方），又要接受企业 IdP 的 token（给员工）。**这时两套 decoder 并存，互不干扰**。


## 7. 看一个真实的 IdP

### 7.1 真实 IdP 是怎么暴露的（curl，需外网）

**前面都是自己造的端点。真实 IdP 长什么样？** 用 Microsoft 的公开端点看一眼（**无需账号，本文写作时实测可达**）：

```bash
# ① 请求"发现文档"（OIDC 规范定义的固定地址：/.well-known/openid-configuration）
curl -s https://login.microsoftonline.com/common/v2.0/.well-known/openid-configuration
# 实测输出（完整响应 25 个字段，这里摘关键两行）：
#   "issuer":   "https://login.microsoftonline.com/{tenantid}/v2.0"
#   "jwks_uri": "https://login.microsoftonline.com/common/discovery/v2.0/keys"
# ★ 注意：jwks_uri 不在你的配置里，而是从发现文档读出来的 —— 这就是
#   withIssuerLocation 的工作方式（§2.2）：给 issuer，自己去发现 jwks_uri

# ② 请求那个 jwks_uri
curl -s https://login.microsoftonline.com/common/discovery/v2.0/keys
# 实测：{"keys":[{"kty":"RSA","use":"sig","kid":"SNaVJx8A_IYwib6ITN46_ejclXw","x5t":"...","n":"...","e":"AQAB",...}, ...]}
#       当前返回 6 把公钥
```

**逐个字段看这个响应**：

| 字段 | 含义 |
|------|------|
| `kty` | 密钥类型，`RSA` / `EC` |
| **`kid`** | **密钥 ID —— 就是 §4.1 说的"token 与公钥之间的桥梁"** |
| `n` / `e` | RSA 的模数与指数（**公钥的组成部分**） |
| `use` | 用途，`sig` = 签名，`enc` = 加密 |
| `x5t` / `x5c` | 证书指纹 / 证书链（有些 IdP 用它代替裸公钥） |

**自己检查一件事（很关键）**：

```bash
# 公钥列表里该不该有私钥参数？搜一下 "d" 字段
curl -s https://login.microsoftonline.com/common/discovery/v2.0/keys | grep -c '"d"'
# 实测输出：0
# ★ 如果输出不是 0，说明这个端点真的把私钥发出去了 —— 那是严重事故
```

> **RSA 的私钥参数就是 `d`**（还有 `p`、`q` 等）。**公钥只有 `n` 和 `e`。** 所以"输出里有没有 `d`"是一秒就能做的自检。
>
> **注意这条自检针对的是"真实端点发出来的东西"**——它检查的是**对方**有没有配置正确。**你自己写 JWKS 端点时**该用哪个方法，见 §2.1 的实测表（结论跟很多资料说的不一样）。

**如果你要自己起服务观察**，更推荐**用 §3.1 的 `JwksServer`**——**离线可做、你能亲手改密钥集、还能数十拉了几次**（§4.3 就靠它）。

### 7.2 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 全部 token 校验失败 | `iss` 不匹配（§3.3）——先确认配置的 `issuer` 与 token 里的 `iss` 完全一致（含结尾斜杠） |
| 偶发校验失败，重试就好 | JWKS 缓存过期 + IdP 响应慢（§5.1）——检查超时配置 |
| 某些用户失败、某些正常 | 他们用了不同 `kid` 的 token，而你的缓存里没有（§4.3）——检查缓存的刷新策略 |
| IdP 抖动时全线 401 | `outageTolerant` 没开（§4.2 / §5.2） |
| 日志里大量 JWKS 拉取 | 被"未命中"刷了（§5.3）——检查 `rateLimited` |
| 启动就失败 | 用了 `withIssuerLocation` 且 IdP 不可达（§3.2）——改用 `withJwkSetUri` |
| `getKeyByKeyId` 返回 null 却没报错 | 正常行为（§2.1）——是它触发了"未命中重拉"，不是异常 |


## 8. 我们走到了哪

**这一篇你学到了**（每个都对应一个你跑过的方法）：

| 概念 | 一句话 | 哪个方法 |
|------|--------|---------|
| **新的前提** | token 是 IdP 签的，**你没有它的密钥**——靠非对称方案的公钥验签 | §1.1 |
| **JWKSet 结构** | 内部按 `kid` 组织；`getKeyByKeyId` 就是内存索引；未命中返回 `null` 不抛异常 | `test01` |
| **哪种序列化会漏私钥** | `toJSONObject()` / `toPublicJWKSet()` 只出公钥；**单把 `JWK.toString()` 会带 `"d"`** | `test01` |
| **JWKS 是网络调用** | 只给一个地址就能验签——**密钥是"拉"来的** | `test02` |
| **`withJwkSetUri` 不校验 `iss`** | 别的系统签的 token 照样通过；必须自己补 `JwtIssuerValidator` | `test03` |
| **`withIssuerLocation` vs `withJwkSetUri`** | 前者自动校验 `iss` 且走发现文档（启动依赖 IdP）；后者直连 JWKS | §2.2 / §3.2 |
| **`kid` 是桥梁** | token 的 header 带 `kid` → 在 JWKS 里找对应的公钥 → 这就是自动轮换的原理 | §4.1 / `test07` |
| **未命中就重拉** | 实测：拉取次数 1 → 1 → 2 → 2，**它是"自动跟上换钥"的关键机制** | `test05` |
| **默认缓存参数** | 缓存 300 秒 / 提前 30 秒刷新 / 限流 30 秒 / 响应上限 50 KB | `test04` |
| **限流** | `rateLimited` 防止"未命中"被打成 DoS（§5.3） | `test04` / `test06` |
| **容错** | `outageTolerant(true)` = 用旧缓存继续服务；**取舍是"抖动期间接受旧密钥"** | §4.2 |
| **IdP 是网络依赖** | 必须设超时（`webClient(...)`）；`fail open`（跳过校验）**绝不允许** | §5.1 / §5.2 |
| **`kid` 格式预校验** | 空 / 超长 / 含 `/` 一律拒绝——同时挡住路径穿越 | `test06` |
| **密钥集存储** | `ImmutableJWKSet` + 存储层别名直接当 `kid`，避免映射漂移 | §6 |
| **两种角色** | 你签发（05 篇，暴露 JWKS）/ 你消费（本篇，请求 JWKS）——同一服务可以两者都是 | §6.3 |

### 合上书自测

不看上文，试着回答：

1. 为什么接 IdP 之后不能用 `withSecretKey(...)` 了？靠什么验签？（§1.1 / §1.2）
2. `withIssuerLocation` 和 `withJwkSetUri` 最大的差别是什么？各自的代价是什么？**`test03` 里哪一行输出证明了它**？（§2.2 / §3.3）
3. JWKS 为什么能做到"自动轮换"？`kid` 在其中起什么作用？（§4.1）
4. 为什么必须设 `rateLimited`？不设会被怎么打？（§4.3 / §5.3）
5. "fail open（校验失败就放行）"为什么绝不能做？（§5.2）
6. `getKeyByKeyId` 找不到时返回什么？为什么这个设计是必需的？（§2.1 / §4.3）

**下一篇**：[07-多租户与跨服务令牌传递](07-多租户与跨服务令牌传递.md) — 一个 token 穿过多个服务时，身份怎么传、租户怎么隔离、委托链怎么建。


> **想深入？→ [附录 08-Agent安全深度/05-用户身份联邦与企业权限传导]**：本篇讲"JWT 怎么验"，那篇讲"验完之后身份怎么变成 Agent 权限"——OIDC 登录流程、claims → 权限映射、Reactor Context 传导、工具装配点的动态过滤。
