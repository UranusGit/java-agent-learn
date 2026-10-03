# 附录 26：JWT 与令牌工程 — 00-总览与 JWT 结构

> **定位**：从零讲清 JWT（JSON Web Token）这门技术本身——它长什么样、三个部分各装什么、签名到底证明了什么、什么时候该用哪种算法。本系列是**纯技术专题**：把 JWT 当主角，不绑定 Agent 场景。**本篇完全自洽**，不依赖本体系任何其他篇目。本分类夹共**五篇（00-04）**：00 结构与算法（本篇）；01 签发端；02 校验端；03 密钥治理与轮换；04 登出、吊销与多实例。
>
> **API 口径**：Spring Security **7.1.0**（Spring Boot 4.1.0 管理；本地仓库 jar `javap` 实证）；底层签名库 nimbus-jose-jwt **10.9**；Java 21。
> **读者前置**：会用 Spring Boot 写 REST 接口，懂 HTTP 头与 Base64 的概念即可，不需要任何密码学背景。


## 1. 从零说起：为什么 token 不该是一个随机字符串

**你要解决的原始问题**：用户登录过一次，后面每次请求怎么让服务器知道"还是他"？

最朴素的做法是发一个随机字符串（比如 UUID），服务端存一张表 `token → userId`。能用，但**每次请求都要查一次表**——在 WebFlux 这种少线程扛高并发的模型里，每个请求多一次存储往返就是实打实的瓶颈，而且这张表本身成了单点（多实例部署要共享，存储挂了全站登录态失效）。

JWT 的答案是：**把身份信息直接写进 token 里，服务器不存表，靠签名保证它没被篡改。**

- **无状态**：校验只需要密钥，不需要任何存储往返——多实例天然共享（大家用同一个密钥即可），存储挂了不影响已发出的 token。
- **自带信息**：`userId`、角色、过期时间都在 token 里，校验方读出来就能用，不必再查库。
- **代价**：正因为不查表，**发出去的 token 在过期前无法"收回"**——这是 JWT 与生俱来的短板，04 篇专门讲怎么应付它。

**JWT 不是什么**：它不是加密的。任何拿到 token 的人都能解开中间那段看到内容（Base64 不是加密）。它保证的是"**没被改过**"，不是"**别人看不见**"。所以敏感信息不能往里放——这条纪律 01 篇讲 claims 设计时会再强调一次。


## 2. JWT 的三段结构

一个 JWT 长这样（三段，用 `.` 分隔）：

```text
eyJhbGciOiJIUzI1NiIsImtpZCI6ImsyMDI2LTA5In0.eyJzdWIiOiJ1LTEwMDEiLCJleHAiOjE3OTk1NTIwMDB9.dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk
└──────────── ① Header ────────────┘ └──────────── ② Payload ────────────┘ └──────── ③ Signature ────────┘
```

三段都是 **Base64URL 编码**（注意：不是标准 Base64——把 `+` 换成 `-`、`/` 换成 `_`，且**去掉末尾的 `=` 填充**，因为 token 要放进 URL 和 HTTP 头里）。

### 2.1 ① Header：描述"用什么算法签的"

解开第一段，是一个 JSON：

```text
{"alg":"HS256","kid":"k2026-09"}
```

| 字段 | 含义 | 初学要点 |
|------|------|---------|
| `alg` | 签名算法（Signing Algorithm） | `HS256` 对称、`RS256` 非对称，见 §3 |
| `kid` | 密钥 ID（Key ID） | 密钥轮换时用它指明"这条 token 是哪把钥匙签的"。03 篇主线 |
| `typ` | 类型，通常是 `JWT` | 可选。Spring Security **不写这个字段**（见 §4.2 规格表），很多其他库会写 |

### 2.2 ② Payload：装真正有用的东西（claims）

解开第二段，也是一个 JSON。里面的每个键值对叫一个 **claim**（声明）：

```text
{"sub":"u-1001","iss":"demo-auth","exp":1799552000,"iat":1799548400,"jti":"9f2c...","roles":["ADMIN"]}
```

claims 分三类，**这个分类决定了校验方该信谁**：

| 类别 | 例子 | 谁写的 | 含义 |
|------|------|--------|------|
| **注册声明**（Registered） | `iss` `sub` `aud` `exp` `nbf` `iat` `jti` | 规范定义，**签发方填** | 七个标准字段，语义固定，见 §2.3 规格表 |
| **公共声明**（Public） | `roles`、`tenant_id` | 签发方自定 | 名字在 IANA 注册以免撞车，实践中多数人直接自己起名 |
| **私有声明**（Private） | `dept`、`costCenter` | 签发方自定 | 你的业务字段 |

**两种 claims 必须分清**（这是初学者最常踩的坑）：

- **签发方写的**（上面三类）——校验方读了可以信，因为有签名背书。
- **客户端可篡改的**——同一个 token 还可能带进别的信息，但**凡是没有签名的都不是事实**。校验方绝不能把"请求里传来的、不在签名覆盖范围内的字段"当权限依据。

### 2.3 七个注册声明的规格表

这张表是本系列的地基——后面每一篇的代码都会用到它。**全部字段名与语义以规范（RFC 7519）为准**：

| 字段 | 全称 | 类型 | 语义 | 校验方的动作 |
|------|------|------|------|------------|
| `iss` | Issuer | String | 谁签发的（如 `https://auth.corp.com`） | 必须比对预期签发方，否则任何人的 token 都能用 |
| `sub` | Subject | String | 这条 token 代表谁（用户 ID / 服务名） | 读出来当业务身份用 |
| `aud` | Audience | String 或 String[] | 这条 token 是发给谁用的 | 必须比对，否则**给 A 服务签的 token 能拿去调 B 服务**（跨服务重放） |
| `exp` | Expiration Time | NumericDate | 过期时刻 | 必须校验，且**校验方要容忍少量时钟偏移**（§4.4） |
| `nbf` | Not Before | NumericDate | 在此刻之前不可用 | 可选，用于"提前签发、延后生效" |
| `iat` | Issued At | NumericDate | 签发时刻 | 可选，可用于判断 token 年龄 |
| `jti` | JWT ID | String | 这条 token 的唯一 ID | **吊销名单的钥匙**——04 篇靠它实现主动踢出 |

**NumericDate 是什么**：从 1970-01-01T00:00:00Z 起算的**秒数**（不是毫秒！）。Java 里对应 `java.time.Instant`——`Instant.now()` 拿毫秒，`.getEpochSecond()` 才是秒。**JWT 里全是秒**，把毫秒写进去会让 `exp` 变成几万年后，token 永不过期——这是静默的安全漏洞，01 篇会给出防它的写法。

### 2.4 ③ Signature：整个技术的安全地基

第三段是把前两段串起来做签名得到的结果：

```text
签名 = 算法( 密钥, Base64URL(header) + "." + Base64URL(payload) )
```

**它证明了什么**：签名覆盖了 header 和 payload 的**全部字节**。攻击者想改 payload 里的 `sub`（把自己改成管理员），签名就对不上；想连 header 的 `alg` 一起改重签，**但他没有密钥**。

**它没证明什么**（三条边界，必须记死）：

1. **不证明内容保密**——payload 是明文可读的，谁都解得开。
2. **不证明 token 还有效**——签名只说明"签发方签过它",不代表"它没被吊销"。这正是 04 篇的命题。
3. **不证明签发方可信**——校验方必须自己比对 `iss`：任何能生成密钥的人都能签出一条格式完全合法的 token。少了 `iss` 校验，攻击者可以自己签一条 `{"sub":"admin"}` 发给你，签名校验**会通过**。

第 3 点是初学者最容易忽略的结构性错误：**"验签通过" ≠ "可以信任"**。完整校验需要验签 + 逐项校验 claims，见 02 篇。


## 3. 算法选型：HS256 还是 RS256

JWT 签名算法分两族，差别只在**"验证方能不能自己也签一条"**：

| | HMAC（对称） | RSA / ECDSA（非对称） |
|---|---|---|
| 算法 | `HS256` / `HS384` / `HS512` | `RS256/384/512`、`PS256/384/512`、`ES256/384/512` |
| 密钥 | **一把**（签名与验证同一把） | **一对**（私钥签、公钥验） |
| 最低密钥长度 | **≥ 256 bit（32 字节）** | RSA ≥ 2048 bit；EC P-256（ES256） |
| 验证方能否伪造 | **能**（他有密钥 = 能签名） | **不能**（他只有公钥） |
| 签发开销 | 极低（HMAC 是哈希级运算） | RSA 签名慢一个数量级；ECDSA 快得多 |
| 密钥分发 | 每加一个验证方就要安全地再发一次密钥 | 公钥可公开分发（甚至走 JWKS 端点） |
| 多服务场景 | ❌ 验证方一旦泄露，全站可伪造 | ✅ 公钥泄露无害 |

**选型判据（一句话）**：

> **签发方和验证方是同一个程序 → HS256；不是同一个程序（或有第三方要验签）→ RS256/ES256。**

- **HS256 适合**：单体应用、内网小系统。一个 Spring Boot 程序自己签自己验，用 HMAC 省掉了密钥对的生成与保管开销，最快最简单。
- **RS256 适合**：多服务共享、对外开放的认证服务。把公钥公开给所有需要验签的服务（甚至通过 `/.well-known/jwks.json` 自动分发），**任何一个下游服务被攻破都不会导致伪造能力扩散**。
- **ES256 适合**：同上但追求更短签名。ECDSA 的签名和密钥都比 RSA 短得多（P-256 公钥 64 字节 vs RSA-2048 的 256 字节），token 整体更短，适合要塞进小体积请求头的场景。

### 3.1 一条必须写死的红线：HS256 密钥不能短于 32 字节

HMAC-SHA256 的密钥如果比输出摘要（256 bit = 32 字节）还短，**安全性直接降级为密钥长度的安全性**——攻击者不需要破解 SHA256，只需要暴力枚举你那个短密钥。

**而这是真实世界里 JWT 最知名的一类翻车**：`"secret"`、`"mysecretkey"`、`"dev-secret-2026"`——这类开发期随手写的口令被带进生产，几秒就能被离线爆破，然后攻击者可以自己签任何身份的 token。**密钥必须是密码学随机数**：

```java
// 生成一把合规的 HS256 密钥（256 bit = 32 字节），只在首次部署时执行一次，结果存进密钥管理系统
byte[] keyBytes = new byte[32];
new java.security.SecureRandom().nextBytes(keyBytes);   // SecureRandom，不能用 Random
String base64Key = java.util.Base64.getEncoder().encodeToString(keyBytes);
// 把 base64Key 存进环境变量/密钥管理系统，绝不能写进代码仓库
```

注意用的是 `SecureRandom` 而不是 `Random`——`Random` 是种子可预测的伪随机数生成器，用它生成的密钥等于没生成。

### 3.2 另一条红线：`alg: none` 与算法混淆

JWT 规范里有一个 `alg: none`——**声明"这条 token 没有签名"**。规范本意是给"内容不需要防篡改"的场景用的，但历史上大量实现（2015 年前后的多起真实漏洞）会**照着 header 里写的 `alg` 去验签**，于是攻击者把 `alg` 改成 `none`、把签名段留空，就得到了一条"验签通过"的伪造 token。

**防御不是靠你自己记得检查**——现代库（包括本系列用的 Nimbus）默认把 `alg: none` 拒之门外。你要做的是：**永远不要在代码里让 `alg` 由输入决定**。本系列的写法是密钥、算法在装配期就与 decoder 绑定死，token 里的 `alg` 只用于匹配，不用于选算法。

**算法混淆攻击**（`RS256` → `HS256`）：攻击者拿到公钥后，把 token 的 `alg` 改成 `HS256`、用**公钥的字节**当 HMAC 密钥重签——如果验证方"照 header 选算法"，就会用公钥当 HMAC 密钥去验，于是通过。**防御同上**：算法在装配期锁定。

### 3.3 为什么不需要自己实现签名

`Mac`、`MessageDigest`、`Signature` 这些 JDK 类能让你手写出一套签名逻辑，但**不要**——JWT 的坑几乎全在"格式与校验的边角"（Base64URL 无填充、秒 vs 毫秒、`alg` 匹配、`kid` 选择、时序安全比较），自己实现等于重踩一遍全世界的坑。

本系列统一用 **Spring Security 7.1.0 的 JWT 支持**（`JwtEncoder` / `ReactiveJwtDecoder`），它底层是 **Nimbus JOSE + JWT 10.9**——业界最成熟、被 Spring Security 官方选中的实现。01/02 篇给出完整装配。


## 4. Spring Security 7.1.0 的 JWT API 全景

开工前先把"有哪些类、各自管什么"看清楚，后四篇都在这个坐标系里展开。

### 4.1 五个核心类型

| 类型 | 全限定名（`javap` 实证，spring-security-oauth2-jose 7.1.0） | 职责 |
|------|--------------------------------------------------|------|
| `Jwt` | `org.springframework.security.oauth2.jwt.Jwt` | **一条已解析的 token**：claims + headers。读 claims 的都是它 |
| `JwtEncoder` | `org.springframework.security.oauth2.jwt.JwtEncoder` | 签发：`Jwt encode(JwtEncoderParameters)` |
| `JwtDecoder` / `ReactiveJwtDecoder` | `org.springframework.security.oauth2.jwt.*` | 校验：`Jwt decode(String)` / `Mono<Jwt> decode(String)` |
| `JwtClaimsSet` | `org.springframework.security.oauth2.jwt.JwtClaimsSet` | 签发时的 claims 容器（Builder 模式） |
| `JwsHeader` | `org.springframework.security.oauth2.jwt.JwsHeader` | 签发时的 header 容器（`alg` / `kid`） |

**注意 `ReactiveJwtDecoder` 的存在**——WebFlux 项目必须用这个响应式版本，它的 `decode` 返回 `Mono<Jwt>`。用同步的 `JwtDecoder` 会在 EventLoop 上做阻塞调用（02 篇 §4 展开这个坑）。

### 4.2 读 claims 的两个接口

`Jwt` 实现 `JwtClaimAccessor`（`javap` 实证，`oauth2-jose` 包），后者继承 `ClaimAccessor`（`oauth2-core` 包）：

```text
// 实证（javap spring-security-oauth2-jose-7.1.0.jar）
interface JwtClaimAccessor extends ClaimAccessor {
    default URL          getIssuer()       // iss
    default String       getSubject()      // sub
    default List<String> getAudience()     // aud
    default Instant      getExpiresAt()    // exp
    default Instant      getNotBefore()    // nbf
    default Instant      getIssuedAt()     // iat
    default String       getId()           // jti
}
// 实证（javap spring-security-oauth2-core-7.1.0.jar，ClaimAccessor）
String       getClaimAsString(String name)
List<String> getClaimAsStringList(String name)
Map<String,Object> getClaims()
<T> T        getClaim(String name)
```

**七个注册声明都有对应的类型化访问器**（`getSubject()` 直接返回 `String`、`getExpiresAt()` 直接返回 `Instant`），这是 Spring Security 封装的价值——不用自己做类型转换。**非标准 claim**（`roles`、`tenant_id`）走 `getClaimAsString()` / `getClaimAsStringList()` / `getClaim()`。

### 4.3 依赖坐标

JWT 支持住在 `oauth2-jose` 模块里，通过 Spring Boot 的 starter 引入：

```xml
<!-- 需在 pom.xml 中添加依赖 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
</dependency>
```

这个 starter 会传递引入 `spring-security-oauth2-jose`（`JwtEncoder` / `JwtDecoder` 所在）、`nimbus-jose-jwt`（底层实现）。**只做签发与校验、不接入安全过滤器链时，理论上可以只引 `spring-security-oauth2-jose`**，但直接引 starter 更省心且版本由 Boot 统一管理。

> **依赖规则提醒**：本系列涉及 5.4 节的安全链集成时才**必须**引这个 starter（`ServerHttpSecurity` 在 `spring-security-config` 里）。本文给出完整 `<dependency>` 片段，但**不实际修改 pom.xml**——由你按需添加。

### 4.4 三个必须知道的默认行为

这三条是"照着直觉写、结果行为不符预期"的高频来源：

1. **`JwtTimestampValidator` 默认容忍 60 秒时钟偏移**——分布式部署下各机器时钟不可能完全一致，`exp` 判定留了 60 秒余量。想调可以用 `new JwtTimestampValidator(Duration)`（`javap` 实证）。
2. **`exp` 缺失时默认不报错**——`setAllowEmptyExpiryClaim(true)` 是默认值，意味着一条**没有 `exp` 的 token 永不过期**。校验方如果要强制过期，必须显式 `setAllowEmptyExpiryClaim(false)`。02 篇会把这个当一条独立纪律。
3. **`iat` 默认不校验**——`JwtTimestampValidator` 只管 `exp` 和 `nbf`，`iat` 完全不看。想校验 token 年龄得自己写 validator（02 篇 §3.4 给出写法）。


## 5. 适用与不适用

**适用**：

- 单体或少量服务间共享登录态、需要无状态校验（多实例部署不用粘性会话）；
- 客户端与服务端分离，服务端不想维护 session 表；
- 微服务链路里需要把调用方身份一路透传到下游。
- 客户端不可信、无法安全保存长期密钥的场景（token 是短期凭证，泄露窗口有界）。

**不适用**：

- **需要"立即失效"的场景**——JWT 无状态的天性就是不支持立即收回（04 篇给出折中方案，但它不是真正的即时失效）。银行转账这类"每一笔都要实时核对授权"的场景，用会话表更直接。
- **token 要装大量数据**——JWT 每次请求都随 HTTP 头发出去，塞满 claims 会让每个请求都多出几 KB。通常应限制在 1KB 以内。大数据放服务端，token 里只放 ID。
- **放敏感数据**——payload 明文可读（§2.4 边界一）。身份证号、密钥、内部地址一律不能进 claims。
- **只是想传一个不透明标识**——那就直接发随机串查表，JWT 的复杂度是白付的。


## 6. 本篇小结

| 概念 | 一句话 |
|------|--------|
| **JWT 解决的问题** | 免掉登录态查表——身份写进 token，靠签名防篡改 |
| **三段结构** | Header（算法/kid）`.` Payload（claims）`.` Signature |
| **Base64URL** | 不是标准 Base64——`+`→`-`、`/`→`_`、**去掉 `=` 填充** |
| **claims 三类** | 注册声明（七个标准字段）/ 公共 / 私有 |
| **七个注册声明** | `iss` `sub` `aud` `exp` `nbf` `iat` `jti`，校验方各有各的动作 |
| **NumericDate** | 从 1970 起的**秒数**（不是毫秒），Java 对应 `Instant.getEpochSecond()` |
| **签名证明什么** | 只证明"签发方签过且没被改"，**不证明保密、不证明有效、不证明签发方可信** |
| **验签 ≠ 可信** | 必须叠加 `iss` / `aud` 等 claims 校验，否则攻击者可自签 token |
| **算法选型** | 同一程序签验 → HS256；跨程序 → RS256/ES256 |
| **HS256 密钥** | **必须 ≥ 32 字节**且来自 `SecureRandom`，短密钥 = 可离线爆破 |
| **`alg: none` 与算法混淆** | 算法必须在装配期锁定，绝不由 token 的 header 决定 |
| **核心类型** | `Jwt`（读）/ `JwtEncoder`（签）/ `ReactiveJwtDecoder`（验，WebFlux 用这个） |

### 合上书自测

不看正文，口头回答（答不上来就翻回对应小节）：

1. JWT 的 payload 是加密的吗？既然不加密，它的安全性靠什么保证？（§1 / §2.4）
2. 为什么 `aud` 校验不能省？省掉之后会发生哪种具体的攻击？（§2.3）
3. 一条 JWT 的签名验证**通过**了，能不能就认定它可信？还缺哪一步？（§2.4 边界三）
4. HS256 和 RS256 的选型判据是什么？为什么多服务场景不能共用一把 HMAC 密钥？（§3）
5. `exp: 1799552000000` 这条 token 有什么问题？（§2.3 NumericDate）

**下一篇**：[01-签发端实现与 Claims 设计](01-签发端实现与Claims设计.md) — `JwtEncoder` 完整装配、claims 怎么设计、时效策略怎么定。


> **遇到阻塞？→ [附录 05-SpringAI2-API基准]**：本系列所有 Spring Security API 均已对本地 jar 实证，签名速查见该篇口径。
> **想深入？→ [附录 08-Agent安全深度/05-用户身份联邦与企业权限传导]**：JWT 作为外部 IdP 签发的 token 如何在校验方被消费（resource-server 模式、claims → 权限映射）。
