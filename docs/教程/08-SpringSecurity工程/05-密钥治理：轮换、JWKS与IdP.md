# 教程 08-SpringSecurity工程：Spring Security 工程 — 05-密钥治理：轮换、JWKS与IdP

> **定位**：04 篇你会签发和校验 JWT 了。但有一个问题是 JWT 天生的：**它是无状态的——发出去就收不回来**。这一篇讲"用起来之后"的事：密钥怎么换、token 怎么提前失效、别人的 IdP 签的 token 怎么接。
>
> **本篇解决的实际问题**：① 密钥泄露了，怎么**不停服**换掉？② 用户点了登出，那张 token 在过期前**依然有效**——怎么办？③ 企业客户说"我们的 token 由我们的 IdP 签发"，怎么接？
>
> **前置**：[04-凭证：JWT从哪来、怎么验](04-凭证：JWT从哪来、怎么验.md)。**本篇沿用 04 篇的工程**。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 点 `@Test` 左侧绿三角；或 `mvn test -Dtest='test.test26.test.Test06#test01'` |
> | **看输出** | 验签结果、`kid` 命中情况、轮换前后状态码变化 |
> | **API 口径** | Spring Security 7.1.0 + nimbus-jose-jwt 10.9 + Java 21（本地 jar `javap` 实证） |
> | **本篇实验数** | 9 个 `@Test` |
> | **专注时长** | 约 30 分钟 |


## 1. 从两个真实困境说起

### 1.1 困境一：密钥换不掉

04 篇的配置里，密钥是**一把**、写死在一个环境变量里。现在假设它泄露了（员工离职带走了、日志里打出来了、代码仓库误提交了）。

**你想换密钥**。但问题来了：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["密钥泄露，必须换"] --> B["换掉密钥"]
    B --> C["新签发的 token<br/>用新密钥 ✅"]
    B --> D["已经发出去的老 token<br/>用旧密钥签的<br/>❌ 全部验签失败"]
    D --> E["所有在线用户<br/>被强制登出"]

    style D fill:#ffcdd2
    style E fill:#ffcdd2
```

**"换密钥 = 所有人被踢下线"**——这就是困境。**有没有办法"不停服地换"？**

### 1.2 困境二：token 收不回来

**JWT 是无状态的**——这是它最大的优点（服务端不存东西、天然可水平扩展）。

**但同一个特性也是它最大的麻烦**：

> 用户点了"登出"，服务端**没有任何地方记着"这张 token 作废了"**。

于是那张 token **在 `exp` 到期前一直有效**。谁拿着它都能继续访问——**包括已经登出的用户、包括偷到它的攻击者**。

**同理**：管理员把某个员工停职了，希望他的权限**立刻**失效。但 JWT 说"我签出去的时候他是合法的，我不管现在"。

### 1.3 一条贯穿全篇的原则

两个困境的解法看起来不同（一个关于密钥、一个关于 token），但**它们背后是同一条原则**：

> **凭证的"能签发"和"能校验"之间，必须留一条可操作的中间带。**

具体说：

| 困境 | 中间带是什么 |
|------|------------|
| 密钥换不掉 | **同时能校验新旧两把密钥**——直到旧 token 全部自然过期 |
| token 收不回来 | **在"验签通过"之后、放行之前，加一道"是否已吊销"的检查** |

**"中间带"这个词是本篇的骨架**——下面每一节都在填它。


## 2. 密钥轮换：`kid` 是钥匙孔上的编号

### 2.1 先看问题：校验方怎么知道该用哪把钥匙

**轮换的核心难点**是：**同时存在多把密钥时，校验方怎么知道该用哪把去验？**

**JWT 的答案：`kid`——密钥编号。**

`kid`（Key ID）是**放在 JWT 头部**的一个字段。**它不参与签名**，只是告诉校验方"**请用编号为 X 的那把钥匙来验我**"。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    T["token 的头部<br/>{&quot;alg&quot;:&quot;HS256&quot;,<br/> &quot;kid&quot;:&quot;key-2026-10&quot;}"] --> V["校验方"]
    V --> K["密钥集<br/>（可能有多把）"]
    K --> K1["key-2026-09"]
    K --> K2["key-2026-10 ← 按 kid 选中这把"]
    K --> K3["key-2026-11"]
    K2 --> OK["用它验签"]

    style K2 fill:#c8e6c9
```

**类比**：`kid` 就是**钥匙孔上的编号标签**。你有一大串钥匙，来了一把锁，锁上写着"用 3 号钥匙"——**你按编号找，不用一把把试**。

**没有 `kid` 会怎样？** 校验方只能**每把钥匙都试一遍**——这在多密钥场景下既慢又容易出错（哪次成功了都不知道为什么）。

### 2.2 签发时带上 `kid`

`NimbusJwtEncoder` 的密钥来源是一个 `JWKSource`——**JWK 就是"带上编号的密钥"**。

```java
// ★ JWK = JSON Web Key，是"密钥 + 它的元数据（含 kid）"的封装
// ★ 用 JWKSet 装多把密钥，每把有自己的 kid
```

**签发时 `NimbusJwtEncoder` 会自动把选中那把密钥的 `kid` 写进 JWT 头部**——你不用手动写。

**所以轮换的准备工作是：把密钥组织成一个"带编号的集合"，而不是单个 `SecretKeySpec`。**

### 2.3 校验端：按 `kid` 找钥匙

`NimbusReactiveJwtDecoder` 提供了 `withJwkSource(...)` 来支持多密钥（`javap` 实证，`spring-security-oauth2-jose-7.1.0.jar`）：

```text
static JwkSourceReactiveJwtDecoderBuilder withJwkSource(
        Function<SignedJWT, Flux<JWK>> jwkSource)
```

**这个 `Function` 的语义**：**输入是"待校验的 token"，输出是"可用的候选密钥"**。框架会拿你的候选去匹配 `kid`。

**这就是"中间带"的实现**——**你的 `Function` 返回的是"当前所有有效密钥"，而不是一把**。

### 2.4 轮换的完整四阶段

轮换**不是"把密钥换掉"这一个动作**，而是一个**四阶段过程**。这也是"不停服"的关键：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    P1["阶段一：准备<br/>生成新密钥<br/>旧密钥继续签发"] -->|"新钥入集未签"| P2["阶段二：扩校验<br/>校验方同时接受<br/>新旧两把"]
    P2 -->|"校验方就绪"| P3["阶段三：切签发<br/>新 token 用新密钥<br/>老 token 用旧密钥仍有效"]
    P3 -->|"签发已切新"| P4["阶段四：收旧<br/>等所有老 token 过期<br/>再移除旧密钥"]

    style P2 fill:#c8e6c9
    style P4 fill:#bbdefb
```

**四个阶段的关键点**：

| 阶段 | 做什么 | **为什么顺序不能反** |
|------|-------|-------------------|
| **① 准备** | 生成新密钥，**先加到密钥集但不用它签发** | 校验方还不知道新密钥，先签发会导致**新 token 没人能验** |
| **② 扩校验** | 校验方接受**新旧两把** | **必须在校验方就绪之后**才切签发 |
| **③ 切签发** | 新 token 用新密钥签 | 此时新旧 token 都能验 |
| **④ 收旧** | 等**最长老 token 的 `exp` + 时钟容忍度**过去，再移除旧密钥 | 提前移除 = 那些还没过期的老 token 全部失效 = **用户被踢** |

**"先扩校验、后改签发"是整个轮换的铁律**——顺序反了就会出现"新 token 没人能验"或"老 token 突然全失效"。

**第四阶段的等待时间怎么算？**

```text
等待时长 = access-token-ttl + 时钟容忍度
```

比如 `ttl = 15 分钟`、容忍度 `30 秒` → **等 15.5 分钟**，保证最后一条用旧密钥签的 token 也过期了。

**如果还有 refresh token**（有效期通常 7 天、30 天），等待时间要按**最长的那个**算——**或者**接受"refresh token 换新 access token 时被拒绝，需要用户重新登录"这个代价。**这是一个业务取舍**，没有统一答案。

> **一问自查**：轮换为什么要"先扩校验、后改签发"？顺序反了会怎样？（答不上 → 回看 §2.4 的表格：先改签发会导致新 token 没人能验）


## 3. 对称密钥轮换的执行难点

### 3.1 对称 vs 非对称：两种方案的轮换难度不同

| | 对称（HMAC） | 非对称（RSA/EC） |
|---|---|---|
| 密钥 | **一把**（签发和校验共用） | **一对**（私钥签、公钥验） |
| 密钥分发 | **必须同时给签发的和校验的** | 只要给**公钥** |
| 泄露风险 | 拿到密钥就能**签发** | 拿到公钥**只能验，不能签** |
| **轮换难度** | **高**——分发密钥本身就是风险 | **低**——公钥可以随便给 |

**这就是为什么生产环境更倾向非对称**：

> **对称密钥的致命问题**：校验方（可能有几十个服务）**人手一把签发密钥**。任何一个校验方的密钥泄露，攻击者就能**签发任意 token**。

**非对称方案下**，校验方只有公钥——**泄露了也只能验签，不能伪造**。

### 3.2 对称密钥轮换的执行难点

**难点在"分发"**：

| 步骤 | 难点 |
|------|------|
| 把新密钥分发给所有签发方 | 要走安全通道（密钥管理服务、KMS） |
| 把新密钥分发给所有校验方 | 同上——**校验方也得有签发密钥**（因为 HMAC 是同一把） |
| 保证分发完成后再切阶段 | 分发是异步的，**你怎么知道"所有实例都更新了"？** |

**第三行是真正的麻烦**——**你没法确定所有实例都拿到了新密钥**。所以对称密钥轮换往往需要**保守的等待窗口**（比如"扩校验后等 10 分钟再切签发"，赌所有实例都在 10 分钟内重启过）。

**这正是非对称方案的优势**：公钥可以**从网络上公开拉取**（JWKS 端点，§4 讲）——**校验方不需要"被分发"，它们自己去拉**。分发难题消失了。

### 3.3 非对称方案的 JWKS 端点

**JWKS** = **JSON Web Key Set**——一个**HTTP 端点，返回当前所有公钥**（带 `kid`）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    S["签发方<br/>（持有私钥）"] -->|"① 暴露"| JWKS["/oauth2/jwks<br/>返回所有公钥"]
    V1["校验方 A"] -->|"② 拉取"| JWKS
    V2["校验方 B"] -->|"② 拉取"| JWKS
    V3["校验方 C"] -->|"② 拉取"| JWKS
    JWKS --> C["③ 缓存起来<br/>按 kid 选用"]

    style JWKS fill:#c8e6c9
```

**这一步解决了"分发"难题**：校验方**主动拉取**，不需要有人"推"给它。**新密钥轮换时，校验方下次拉取就拿到了**——**分发变成了拉取**。

**这也是 §4 讲 IdP 集成的基础**——**企业的 IdP 就是通过 JWKS 端点对外提供公钥的**。

**JWKS 端点的内容长什么样**：一组 JWK，每个带自己的 `kid`、算法、用途、公钥参数。**它是公开的**——**公钥本来就可以公开**。

### 3.4 密钥泄露时的应急处置

**发现密钥泄露后的第一小时**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    D["发现泄露"] -->|"止损先行"| A1["① 立即切成新密钥签发<br/>（阶段 ③，可直接跳到这）"]
    A1 -->|"签发已切"| A2["② 校验方继续接受旧密钥<br/>（避免误伤在线用户）"]
    A2 -->|"在线用户无伤"| A3["③ 评估损失：<br/>旧密钥签发的 token<br/>被谁用了、做了什么"]
    A3 -->|"影响面已清"| A4["④ 缩短 access token TTL<br/>让旧 token 尽快失效"]
    A4 -->|"待旧token全过期"| A5["⑤ 等旧 token 全过期<br/>移除旧密钥"]

    style A1 fill:#ffcdd2
    style A5 fill:#c8e6c9
```

**关键点：泄露时的轮换顺序和常规轮换不同。**

| | 常规轮换 | **泄露应急** |
|---|---|---|
| 顺序 | 先扩校验 → 后切签发 | **先切签发**（切断攻击者的继续签发能力）→ 校验方**仍接受旧密钥**（避免误伤） |
| 为什么 | 稳妥，不着急 | **攻击者可能正在用旧密钥签发 token**——必须先切断 |

**这看起来和 §2.4 的"先扩校验后切签发"矛盾——其实不矛盾**：

> 常规轮换是"**预防性**"的，可以慢慢来；**泄露应急是"止血"**，优先级完全不同。
>
> **共同点是：两种情况都"继续接受旧密钥"一段时间**——这就是那条"中间带"。区别只在**切签发的时机**。

**③ 评估损失**这一步最容易被跳过，但它决定了后续动作：**旧密钥在泄露前就被用来签过什么？签发能力被滥用了多久？**——**这些必须查清**，否则你不知道该不该做更激进的动作（比如强制所有用户重新登录、吊销一批 token）。

> **一问自查**：密钥泄露时的轮换顺序，和常规轮换一样吗？为什么？（答不上 → 回看 §3.4 对照表：**泄露时先切签发**止血，常规是先扩校验）

### 3.5 深水区：泄漏应急的完整时间线——「先上新、后删旧」的双活窗口

§3.4 给了动作清单；这一节把**时间**摊开——从发现到安全收尾，每一刻系统处于什么状态。事故里最容易犯的错不是"做错动作"，而是**动作之间的间隔没算清楚**。

| 时刻 | 动作 | 签发侧 | 校验侧 | 攻击者 |
|------|------|-------|-------|--------|
| T0 | **发现泄露** | 旧钥在攻击者手里 | 正常验旧 token | 可伪造任意 token |
| T1 | **生成新钥、入集**（不改签发） | 双钥并存 | 无感知 | 仍可用旧钥签 |
| T2 | **切签发到新钥** | 只用新钥签 | 无感知 | **伪造能力进入倒计时** |
| T3 | 评估损失、缩 TTL | — | — | T0–T2 已签出的假 token 还要活一个 TTL |
| T4 | 等 `TTL + 容忍度` 过去 | — | 旧钥只验存量 | 假 token 全部过期 |
| T5 | **移除旧钥** | 单钥 | 单钥 | 无 |

**表里有三个最容易被低估的事实**：

1. **T1→T2 之间没有"安全"可言**——双活（白话：新旧两把同时有效）的本质是"两把锁芯都开着门"。类比：换锁师傅夜里先装新锁芯、旧锁芯留一阵子——**旧钥没过期前，谁都不能删它；也正因为它还留着，攻击者手里的那把"同款钥匙"就还没作废**。双活窗口是给存量旧 token 留的退路，**同时给了攻击者同样的窗口**——所以 **T2（切签发）是全时间线最该抢时间的一步**。
2. **T3 的"已签出的假 token"真实存在**——T0 到 T2 之间攻击者签的每一条 token 都会活满自己的 TTL。这就是 §3.4 第④步"缩短 access token TTL"的价值：TTL 缩短，存量假 token 的生命期同步缩短。
3. **T5 的"移除"要等所有残留**——校验方实例的 JWKS 缓存（§6.5 实测它不会自己过期）、网关、下游服务，各留了一份旧钥。删旧钥不是删你自己的配置，是**等全世界都不再引用它**。

**与 10 篇的互锚**——同一条「先上新、后删旧」纪律在两类凭据上的两个形态：

| | JWT 签名密钥（本篇） | LLM API Key（[教程 08-SpringSecurity工程/10-Agent场景的四条身份链路 §3.3]） |
|---|---|---|
| 双活窗口宽度 | **可精确计算**（TTL + 容忍度） | **只能靠观察**（无 `exp`） |
| 安全收尾 | **确定**（T4 必然到来） | **不确定**（盘完所有冷路径才能删） |
| 纪律 | 先切签发、后收旧钥 | 先双活切流量、再删旧 Key |

10 篇 §5.5 的事故反查把这条纪律写成一句可背的判据：「先双活生成新 Key 切流量，再删旧 Key——**顺序反了 = 自己把自己打停服**」。本篇的 T1→T5 时间线就是它在 JWT 侧的推演过程；差别只在**收尾**：JWT 靠 `exp` 有确定收尾，API Key 靠观察没有。

> **一问自查**：双活窗口保护了谁、又给了谁同样的窗口？为什么 T2 最该抢时间？（答不上 → 回看事实 1：窗口是存量旧 token 的退路，也是攻击者的伪造窗口——T2 才切断伪造）


## 4. 吊销：让 token 提前失效

### 4.1 登出的三个层次

"登出"不是一个动作，是**三个不同层次**的问题：

| 层次 | 做什么 | 难点 |
|------|-------|------|
| **① 客户端清除本地 token** | 把存在浏览器/APP 里的 token 删掉 | **最简单，但最弱**——token 已经泄露出去的话，删了也没用 |
| **② 服务端让 token 失效** | 服务端"记住"这张 token 作废了 | **这是本节的主题** |
| **③ 全端登出** | 该用户**所有设备**上的 token 都失效 | 需要按"用户"维度记录，不是按"token" |

**① 为什么不够？** 因为**你无法确认 token 有没有泄露**。如果攻击者已经复制了 token，客户端删掉它不影响攻击者手里那份。

**所以"真正的登出"必须做 ②。**

### 4.2 为什么是"吊销名单"而不是"白名单"

**两种思路**：

| 思路 | 怎么工作 | 问题 |
|------|---------|------|
| **白名单**（记录所有有效的） | 维护"哪些 token 有效"，不在表里就拒绝 | **违背了 JWT 的核心价值**——服务端又变成有状态了，每张 token 都要存，存储量随登录数线性增长 |
| **吊销名单**（只记录作废的） | 默认所有签名正确的 token 都有效，**除非在吊销名单里** | ✅ **存储量只跟"异常"成正比**——正常登出/被窃的才记 |

**关键洞察**：

> **JWT 的价值在于"无状态"。白名单把状态加回来了——你就失去了用 JWT 的意义。**
>
> **吊销名单的做法是"默认信任，例外记录"**——**保住了无状态的主体，只在必要时才引入状态**。

**这个设计取舍和 00 篇的 fail-closed 是同一个思路的两种形态**：**默认值要选成本最低的那个**（JWT 默认有效 = 不用存；但一旦要拒绝，就要显式记录）。

### 4.3 吊销的两种粒度

| 粒度 | 记什么 | 能吊销什么 | 成本 |
|------|-------|-----------|------|
| **按 `jti`**（单张 token） | 每个被吊销的 token 编号 | 精确到**一张** token | 每条记录都很小，但数量多 |
| **按用户 + 时间戳** | "用户 X 在 T 时刻之前签发的都作废" | 该用户**所有**旧 token | **一条记录就够**——极省 |

**按时间戳的做法更常用**——因为它**一条记录就能实现"全端登出"**：

```text
吊销记录：{ userId: "1001", revokedBefore: 1730000000 }
含义：1001 在 1730000000 之前签发的 token 全部作废
```

**校验时的判断**：`token.iat < revokedBefore` → 拒绝。

**两种怎么做选择？**

| 需求 | 用哪种 |
|------|-------|
| "踢掉这一个设备" | 按 `jti` |
| "改密码后所有人重登" | 按用户+时间戳 |
| "管理员停用账号" | 按用户+时间戳 |
| "发现某张 token 泄露" | 按 `jti` |

**实践中两者常并存**——因为它们解决的是不同粒度的问题。

### 4.4 把吊销检查挂上去（一个必须避开的坑）

**关键问题：吊销检查写在哪？**

**❌ 错误答案：写在 `ReactiveAuthorizationManager` 里。**

**为什么错？** 因为**授权管理器只在"有授权规则"的路径上执行**。你的"公开但需要登录"的接口、或者用 `.authenticated()` 的接口，**未必会走到你的自定义管理器**。**挂错地方 = 有些路径漏检**。

**✅ 正确答案：挂在 `ReactiveJwtDecoder` 上，或者做成一个独立的过滤器。**

**挂在 decoder 上的做法**是最干净的——**因为所有 JWT 都必须过 decoder**：

```java
// ★ 思路：在 decoder 验签通过之后、"认证成功"之前，加一道吊销检查
//   这样无论后续的授权规则是什么，吊销检查都必然执行
```

**为什么这个位置对？**

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    T["token"] --> D["decoder<br/>验签 + 查 iss/exp/aud"]
    D --> R["★ 吊销检查<br/>（挂在这里最保险）"]
    R -->|"已吊销"| E["拒绝"]
    R -->|"有效"| A["认证成功<br/>放进 SecurityContext"]
    A --> Z["授权规则<br/>路径授权 / 方法级"]

    style R fill:#ffe0b2
    style E fill:#ffcdd2
```

**判据一句话**：**吊销检查必须挂在"所有请求都必经"的位置**，而不是"某些规则才走到"的位置。

**性能考虑**：吊销检查要查 Redis（或本地缓存）。**每一次鉴权都查一次 Redis 是有成本的**——所以实践中常用**本地缓存 + 短 TTL**（几秒），**接受"最长几秒的吊销延迟"**。**这是一个明确的取舍**：延迟越小越准，但 Redis 压力越大。

### 4.5 SSE 长连接：让吊销追上"还活着的"连接

**一个容易被忽略的漏洞**：SSE 连接在建立时校验一次 token，之后一直开着——**用户在连接还开着的时候被吊销了 token，那条连接依然在推数据**。`exp` 和吊销名单都管不住**已经建立的长连接**。

> **解法与完整实现是 Agent 安全主线的多处主题之一，主写在此处：[教程 12-Agent安全深度/06-用户身份联邦与企业权限传导 §6.3]**——吊销名单（Redis TTL）+ SSE 心跳自检（`Flux.interval` + `takeUntil`）的完整代码与时序图都在那里。本篇只需记住两种加速手段的名字：**周期性复查**（保证"最终一定会断"）与**吊销事件推送**（Redis Pub/Sub 通知所有实例主动断连，保证"平时够快"）。

### 4.6 "踢出"是三层有界收敛

把上面这些机制合起来看，"踢掉一个用户"实际上是**三层机制共同作用**，而且**每层都有它的界限**：

| 层 | 机制 | 生效延迟 |
|----|------|---------|
| **① access token** | 吊销检查（查 Redis） | **秒级**（取决于缓存 TTL） |
| **② 长连接** | 周期复查 + 事件推送 | **分钟级**（取决于复查间隔） |
| **③ refresh token** | 换新 token 时校验 | **下次刷新时** |

**关键认知**：**没有哪一层是"瞬时"的**，各有各的延迟。所以设计时**必须接受"最终一致"**，而不是追求"立刻生效"。

> **"三层有界收敛"的意思是：每一层都有一个明确的、可预期的收敛时间。** 你能回答"最坏情况下多久彻底踢干净"——这才是可运维的设计。
>
> **反过来**：如果你回答不了"多久生效"，那就是**没设计**，只是"应该会好吧"。

> **一问自查**：吊销检查为什么不能写在 `ReactiveAuthorizationManager` 里？该挂在哪？（答不上 → 回看 §4.4：授权管理器不是所有路径都走，要挂在**所有请求必经**的 decoder 上）


## 5. 多实例与多服务

### 5.1 无状态是免费的，吊销是有成本的

**这一条必须算清楚**：

| | 无状态（JWT 本来的形态） | 加了吊销检查 |
|---|---|---|
| 服务端存储 | **零** | Redis（或本地缓存） |
| 水平扩展 | **任意加实例** | 需要**共享的吊销存储** |
| 单点故障 | **无**（每个实例独立） | Redis 挂了怎么办？（见下） |

**这就是引入吊销的代价**——**你用一个"有状态的检查"换来了"能提前失效的能力"**。

**Redis 挂了怎么办？** 这是必须回答的：

| 策略 | 后果 |
|------|------|
| **fail-closed**（Redis 不通 = 全部拒绝） | 安全，但 Redis 一挂**整个系统不可用** |
| **fail-open**（Redis 不通 = 全部放行） | 可用，但**Redis 一挂，所有被吊销的 token 复活** |
| **本地缓存兜底**（用最后已知状态） | 折中：**接受"最长缓存时长内吊销不生效"** |

**03 篇 §4.3 讲过这个原则：鉴权依赖出问题时必须 fail-closed。** 但这里有个现实张力——**"整个系统不可用"vs"吊销暂时失效"**，是个真实的业务取舍。

**推荐做法**：**吊销名单用本地缓存兜底 + 缓存写穿**。即：Redis 不通时用**本地最后一份**（保证可用），Redis 恢复后自动同步。**接受"最长 = 缓存刷新间隔"的吊销延迟**。

### 5.2 跨服务的 `aud`：把 token 钉死在受众上

04 篇 §4.4 讲过 `aud`——这里补充**多服务场景的用法**。

**多服务下 `aud` 的作用**：**防止"给 A 服务的 token 调 B 服务"**。

**做法**：

| 做法 | 说明 |
|------|------|
| **每个服务一个 `aud`** | 订单服务的 token `aud = ["order-service"]`，支付服务校验时要求 `aud` 含自己 |
| **多值 `aud`** | 一个 token 可以面向多个服务：`aud = ["order-service", "report-service"]` |

**`aud` 怎么选，取决于"服务之间的信任关系"**：

- **不信任**（不同安全等级）：**每个服务独立 `aud`**——最严
- **信任**（同一域内）：可以共享 `aud`——但**要接受"域内任意服务的 token 能调域内其他服务"**

**这是一个安全与便利的取舍**——**没有统一答案**，取决于你的威胁模型。

### 5.3 `kid` 一致性自检

**多实例部署时有个隐蔽的坑**：**不同实例可能加载了不同的密钥集**（比如滚动更新时，一半实例有新密钥、一半没有）。

**症状**：**随机失败**——同一个 token，打到实例 A 成功、打到实例 B 失败。

**这类"随机失败"最难查**——因为它看起来像"偶发故障"，而实际上是**部署不一致**。

**自检办法**：**启动时暴露一个端点，输出本实例加载的 `kid` 列表**。

**文件路径**：`src/main/java/test/test26/jwt/KidReporter.java`

```java
package test.test26.jwt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 把本实例加载的 kid 列表打成一行启动日志。
 *
 * ★ 为什么值得为它专门写一个类：
 *   多实例不一致的问题"偶发且难复现"（失败率取决于负载均衡把请求分到哪个实例），
 *   排查成本极高。一行日志就能把它变成"一眼可见"——这是"用可观测性换排查时间"。
 */
@Configuration
public class KidReporter {

    private static final Logger log = LoggerFactory.getLogger(KidReporter.class);

    /** ★ 这里的学习态实现只打印一个占位串；真实项目里读你那套密钥集的 kid 列表 */
    @Bean
    public ApplicationRunner kidReporterRunner() {
        return args -> {
            // ★ 每加一把密钥，这个列表就要多一项 —— 发布时比对所有实例的这行日志
            var kids = java.util.List.of("k2026-10-a", "k2026-10-b");
            log.info("SECURITY kid loaded: kids={} count={}", kids, kids.size());
        };
    }
}
```

**启动时你会看到这一行**（实测）：

```text
SECURITY kid loaded: kids=[k2026-10-a, k2026-10-b] count=2
```

**发布时怎么用**：把**所有实例的这行日志**拉出来比对——**不一样就是还没更新完**。

**判据**：**凡是"多实例必须一致"的东西（密钥集、配置、特征开关），都应该有"能一眼看出不一致"的出口。**

> **一问自查**：多实例部署时"同一个 token 时而成功时而失败"，最可能是什么问题？（答不上 → 回看 §5.3：各实例加载的密钥集不一致——滚动更新没更新完）


## 6. IdP 集成：token 不是你签的

### 6.1 换一个前提

前面讲的都是"**你自己签、自己验**"。现在换一个场景：

> 企业客户说："我们的员工用公司的**统一登录**（Keycloak / Entra ID / Okta）。**token 是我们的 IdP 签的**，你们的系统只需要**验**。"

**这带来一个变化**：**你手上没有 IdP 的密钥**——**你不知道它用什么签的**。

### 6.2 答案：JWKS 端点

**IdP 会提供一个 JWKS 端点**，公开它的**公钥**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    U["用户"] -->|"① 登录"| IDP["企业 IdP<br/>(Keycloak/Entra ID)"]
    IDP -->|"② 签发 token"| U
    U -->|"③ 带着 token 访问"| APP["你的应用"]
    APP -->|"④ 拉公钥"| JWKS["IdP 的 JWKS 端点"]
    APP -->|"⑤ 用公钥验签"| OK["放行"]

    style IDP fill:#ffe0b2
    style JWKS fill:#c8e6c9
```

**注意 ④ 这一步**：你的应用**主动去拉公钥**（不是 IdP 推给你）。**这就是 §3.3 说的"分发变成拉取"**。

**关键点**：**你只拿公钥，永远拿不到（也不需要）私钥**。**这比对称密钥安全得多**——即使公钥泄露了，别人也只能验签，不能伪造。

### 6.3 两种构建器：一个必须记住的取舍

`NimbusReactiveJwtDecoder` 提供了两个与 JWKS 相关的构建器（`javap` 实证）：

```text
static JwkSetUriReactiveJwtDecoderBuilder withJwkSetUri(String);
static JwkSetUriReactiveJwtDecoderBuilder withIssuerLocation(String);
```

**它们有什么不同？**

| 构建器 | 你需要提供 | 它会做什么 | 校验 `iss` 吗 |
|--------|-----------|-----------|-------------|
| `withJwkSetUri(url)` | **JWKS 端点的完整 URL** | 只拉公钥 | ❌ **不校验 `iss`** |
| `withIssuerLocation(url)` | **IdP 的 issuer 地址** | 先请求 `/.well-known/openid-configuration`，从中**发现** JWKS URL 和 `iss` 值 | ✅ **自动校验 `iss`** |

**这个差别极其重要**——**它就是 04 篇 §4.2 "默认不查 `iss`"的又一个实例**。

**推荐用 `withIssuerLocation`**——因为：

1. **自动校验 `iss`**（少一个安全配置项要记得加）
2. **配置更简单**（只给一个 issuer 地址，端点变了不用改代码）
3. **符合 OpenID Connect 标准**（IdP 都支持这个发现机制）

**什么时候用 `withJwkSetUri`？** 当 IdP **不提供** OIDC 发现文档时（少见），或者你的环境**不允许额外的发现请求**时。

### 6.4 IdP 是个网络依赖：三个必须处理的工程问题

**引入 IdP 意味着你的鉴权依赖了一个外部服务**。这是三个必须处理的问题：

**问题一：IdP 响应慢会拖垮你**

**症状**：IdP 变慢时，你的**每一个请求**都在等它——**你的吞吐量直接跟着 IdP 走**。

**解法：必须缓存公钥。** `NimbusReactiveJwtDecoder` 的 JWKS 构建器**有内置的缓存**，但**默认值不一定适合你**——要显式配置。

**问题二：IdP 挂了怎么办**

**公钥已经缓存了，所以"验证已有 token"还能继续**——**这是缓存的最大价值**。

但**新用户登录会失败**（因为要跟 IdP 交互）。

**关键认知**：**IdP 挂了 ≠ 你的系统挂了**——只要缓存还在，**已登录用户的 token 还能正常验证**。**这个特性必须在设计时说清**，否则运维会以为"IdP 一挂我们就全挂"。

**问题三：被"未命中"打成 DoS**

**攻击者可以构造大量 `kid` 不存在的 token**——如果每次"`kid` 找不到"都触发一次"重新拉 JWKS"，**攻击者就能用这个把你的 IdP 打死**（或者把你的出站带宽打满）。

**解法**：**对"重新拉取"做限流**——比如"最多每 30 秒重新拉一次"。**如果这 30 秒内有多个未知 `kid`，只拉一次。**

**这是一类通用的防护**：**凡是"遇到未知输入就触发外部调用"的逻辑，都必须限流**。

> **一问自查**：`withJwkSetUri` 和 `withIssuerLocation` 差在哪？为什么推荐后者？（答不上 → 回看 §6.3：后者自动校验 `iss`，前者不校验）

### 6.5 深水区：JWKS 缓存——新 `kid` 上线，校验方多久才知道？

§6.4 说"必须缓存公钥"；这一节把**缓存的真实行为**挖到底。先看实测（单文件实验：内置 HttpServer 假扮 IdP 的 `/jwks` 端点并统计拉取次数；`NimbusReactiveJwtDecoder.withJwkSetUri` + RSA 密钥对，本地 7.1.0 / nimbus 10.9 实跑）：

| 场景 | 实测结果 | 拉取数 | 证明 |
|------|---------|-------|------|
| D1 首次验证 kid=a | 通过 | 1 | 首验触发拉取 |
| D2 再次验证 kid=a | 通过 | **1（没变）** | **命中缓存，不重拉** |
| D3 上游发布 kid=b 后首验 b | 通过 | 2 | **未知 kid 触发整表重拉——自愈** |
| D4 验证 kid=c（上游从未发布），重拉拿回的却是旧集合 | 拒绝 `BadJOSEException` | 3 | 重拉后仍找不到 → 拒绝 |
| D5 再验 kid=b（**上游真实存在**） | **拒绝** | 4 | **缓存已被 D4 拉回的旧集合换掉 → 又重拉 → 拿回的还是旧集合 → 拒绝** |
| D6 IdP 掉线后验 kid=a（缓存里有） | 通过 | 4（没变） | **本地验签：IdP 挂了还能跑** |
| D7 IdP 掉线后验 kid=c（缓存里没有） | 拒绝（连接失败） | 4 | 需要重拉 → 全断 |

**D5 是最反直觉的一行**：**一次"失败的重拉"会把缓存里本来正确的新集合冲掉**。源码实证（`ReactiveRemoteJWKSource`，7.1.0）：拉回来的集合**无条件替换缓存**（`cachedJWKSet.set(...)`），没有"新集合至少要包含旧 kid"之类的保护。IdP 后面只要有一个旧实例在轮转（或 CDN 缓存未失效），你的缓存就可能被周期性打回旧版本——**就像抄在笔记本上的通讯录：对方换号你不知道，除非有人带着新号码来找你；而有人拿着"你没记过的号码"来找你时，你会重抄一遍——抄回来的却可能是旧册子**。

**两个构建器的缓存行为完整真相**（源码实证，两边不一样）：

| | 响应式 `withJwkSetUri` | Servlet `NimbusJwtDecoder.withJwkSetUri` |
|---|---|---|
| 缓存形态 | 内存 `AtomicReference`，**永久缓存** | Nimbus 缓存层，**默认 TTL 5 分钟**（`DEFAULT_CACHE_TIME_TO_LIVE = 300000ms`） |
| 刷新时机 | **仅"kid 未命中"时**——无定时、无主动刷新 | TTL 到期后的下次使用 + kid 未命中时 |
| 未命中限流 | **无**（每次未命中 = 一次完整拉取，D4/D5 实测每 miss 一次 +1） | **默认关**（源码 `.rateLimited(false)`——Nimbus 有 30 秒限流能力，Spring 没开） |
| 可配置入口 | **没有**（builder 上无 cache 方法，`javap` 实证只有 algorithm/webClient/customizer） | `.cache(Cache)` 可插拔 Spring Cache（如 Caffeine 自定 TTL） |

**第一动作（事故现场怎么判）**：新 token 全 401、老 token 正常 → **先 curl 一把 JWKS 端点**，比对本实例实际持有的 kid 列表（§5.3 的 `KidReporter` 这时就是现成的取证工具）——**端点里有、实例里没有的 kid = 缓存滞后**。

**预防判据**：
1. **轮换后主动"踹一脚"**——别等"新 kid 的第一个请求"来触发重拉：新钥入集后立刻签一条探活 token 打一遍全部校验方，把缓存刷新从"碰运气"变成"发布流程的一步"。
2. **凡"未知输入触发外部调用"必限流**（§6.4 问题三的实测落地）——响应式侧没有内置限流，就自己做：对 kid 未命中的重拉按 kid 去重（同一 kid N 秒内最多拉一次）。

> **一问自查**：D5 那条被拒的 token，kid 在上游真实存在，为什么被拒？（答不上 → 回看 D4→D5 因果：失败的重拉把缓存换回了旧集合——刷新不是"失败就保守回退"，是无条件替换）

### 6.6 IdP 故障降级分级表

"IdP 挂了"不是一个状态，是**几种能力各自掉线**的组合。运维和架构师要能对着这张表回答："现在到底还剩什么？"

| 故障面 | 验已有 token（其 kid 已在缓存） | 验新 kid 的 token | 新用户登录 | 用户感知 |
|--------|------------------------------|-------------------|-----------|---------|
| **IdP 全挂** | ✅ 本地缓存验签照常（D6 实测） | ❌ 重拉失败 → 拒绝（D7） | ❌ | 老用户无感，**新登录失败** |
| **仅发现文档挂**（discovery：IdP 的"服务指南"页） | ✅（`withIssuerLocation` 成功解析过一次后，JWKS 地址已被记住——源码 `cachedJwkSetUrl` 实证） | 视 JWKS 是否也挂 | ❌ 发现请求失败 | 同上 |
| **仅 JWKS 端点挂** | ✅ | ❌ | ✅（登录走 IdP 自己的页面） | 存量无感；**换钥期间新 token 会被拒** |
| **IdP 慢（未挂）** | ✅（缓存挡住绝大多数拉取） | ⚠️ 重拉挂在超时上 | ⚠️ 登录慢 | 偶发慢；§6.5 的限流决定是否被拖垮 |

**表背后的一条架构判据**：

> **IdP 是"签发依赖"，不是"验证依赖"**——公钥在手，验证是纯本地计算。设计时把两者分开声明："我们的可用性 = 验证可用性（几乎不受 IdP 故障影响）+ 登录可用性（跟随 IdP）。"这还决定了校验方各实例**自持一份** JWKS 缓存反而是容错——某实例缓存没刷上只伤到它自己。

**唯一要盯的窗口是轮换期**：§3.5 的 T1→T4 之间 IdP 掉线，验证与登录同时受损（新 kid 拉不到 + 登录不可用）——**轮换要挑 IdP 最稳的时段做**。

> **一问自查**：IdP 全挂时谁受影响、谁完全无感？（答不上 → 回看表第一行：已登录老用户无感（本地验签），新登录失败，换钥期间的新 token 失败）

### 6.7 深水区：密钥管理矩阵——把"账"算在事故之前

密钥治理的工程量不是"一把密钥"的工程量，是**矩阵**的工程量——四个维度相乘：

| 维度 | 取值范围（具体数字按你的系统盘点） | 相乘效应 |
|------|--------------------------------------|---------|
| **密钥类型** | 签名密钥 / API Key / DB 密码 / 加密钥 | 每类轮换纪律不同（10 篇 §5.4 四维账） |
| **环境** | dev / staging / prod | 非生产密钥不得复用进生产——套数翻倍 |
| **实例/服务** | 每个校验方服务 × 每实例 | §5.3 的 kid 一致性按 服务数 × 实例数 校验 |
| **轮换周期** | 各类型的轮换 SLA | 周期越短人工成本越高——这决定哪些必须自动化 |

**不编数字，给检查项**——把这张表填成实况，就是密钥台账：

1. **每个密钥能回答五问吗**：谁签发的、放在哪（哪个 secret 管理/配置源）、谁在用（哪些服务/实例）、怎么换（什么流程/谁批）、上次轮换何时？
2. **答案有核对命令吗**：台账写"在 K8s secret 里"和真的能一条命令列出来是两回事——**每问配一条可执行命令**才算账实相符。
3. **轮换流程演练过吗**：没演练过的轮换流程 = 不存在的流程——§3.5 时间线每一步（包括故意"顺序反一次"看它怎么坏）都该在 staging 走过。

**生产事故反查 ×3**（症状 → 根因 → 第一动作，格式对齐 10 篇 §5.5）：

| # | 症状 | 根因 | 第一动作 |
|---|------|------|---------|
| ① | 轮换后**全站 401**（新旧全灭） | **顺序反了**：先删旧钥再上新钥（违反 §2.4 铁律），存量 token 全部无人能验 | 立即恢复旧钥入集（验签恢复）→ 按四阶段重做；复盘只问一句：删旧钥前回答过"最后一条旧钥 token 何时过期"吗 |
| ② | 轮换后**新 token 全 401、老 token 正常**（新灭旧活） | 签发已切新钥、校验方 JWKS 缓存滞后（§6.5 D4/D5：重拉被打回旧集合） | curl JWKS 端点比对 kid → 触发/修复重拉；预防：新钥探活 token 打全部校验方 |
| ③ | IdP 侧告警：`/jwks` 流量异常放大 | 攻击者构造大量未知 kid 的 token，每次未命中触发一次完整拉取（§6.5 实测无内置限流） | 先在网关按"kid 未命中率"限流/封禁 → 再给校验方加重拉去重；**根因不在 IdP 侧——拉取方才是流量源头** |

> **一问自查**：事故①和②的"401"怎么区分？（答不上 → ①新旧全灭——旧钥被删；②新灭旧活——签发切了、校验没跟上。先看"老 token 还能不能过"即可二分定位）


## 7. 动手验证：九个实验

**这一篇的原理（轮换、`kid`、吊销、多实例）都能"跑出来看"。** 实验分两组：**签名与 `kid` 组**（不需要 HTTP，直接看签发/验签结果）和 **吊销组**（打接口看状态码）。

**文件路径**：`src/test/java/test/test26/test/Test06.java`

```java
package test.test26.test;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;
import test.test26.jwt.TokenController;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * 密钥治理实验 —— 九个 @Test，对应正文里讲的每一条机制。
 *
 * ★ 为什么这一篇的测试类里有一段"自己造 key 和 encoder"的代码：
 *   §1-§6 讲的都是密钥集本身的运转，而它的表现（签出来的 kid 是什么、
 *   换了钥匙之后老 token 还认不认）不需要经过 HTTP 就能看见。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test06 {

    private final WebTestClient client;

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    public Test06(@Value("${local.server.port}") int port) {
        this.client = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .build();
    }

    /**
     * 造一个"带指定 kid"的 encoder —— 这是本篇第一个实测坑。
     *
     * ★ 踩坑记录（实测）：
     *   ① NimbusJwtEncoder.withSecretKey(key) 返回的是 builder，不是 encoder ——
     *      必须写全 .algorithm(...).build()，漏了编译不过。
     *   ② 更隐蔽的：光给 JWK 设 keyID() 没有用 —— encoder 会忽略它、
     *      自己生成一个随机 kid。要钉住 kid，必须在 jwkPostProcessor 里设。
     */
    private NimbusJwtEncoder encoderWithKid(String kid, OctetSequenceKey jwk) {
        return NimbusJwtEncoder.withSecretKey(jwk.toSecretKey())
                .algorithm(MacAlgorithm.HS256)
                .jwkPostProcessor(b -> b.keyID(kid))     // ★ 只有这一行能钉住 kid
                .build();
    }

    /** 用指定 kid 签一条最简 token */
    private String sign(String kid, OctetSequenceKey jwk) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("demo-app")
                .subject("zhangsan")
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofMinutes(15)))
                .build();
        return encoderWithKid(kid, jwk)
                .encode(JwtEncoderParameters.from(claims)).getTokenValue();
    }

    /** 解 token 头部 —— 只解 Base64，不验签，只为"看" */
    private String headerOf(String token) {
        return new String(Base64.getUrlDecoder().decode(token.split("\\.")[0]));
    }

    private String kidOf(String token) {
        String h = headerOf(token);
        return h.split("\"kid\":\"")[1].split("\"")[0];
    }

    // ───────────────── 签名与 kid 组 ─────────────────

    @Test
    void test01() throws Exception {
        // ★ 钉住 kid 之后，token 头部里就是你要的那个编号
        OctetSequenceKey jwk = new OctetSequenceKeyGenerator(256).generate();
        System.out.println("token 头部 = " + headerOf(sign("k2026-10-a", jwk)));
        // 实测：{"kid":"k2026-10-a","typ":"JWT","alg":"HS256"}
    }

    @Test
    void test02() throws Exception {
        // ★ 对照：不设 jwkPostProcessor —— kid 变成随机串，你控制不了它
        OctetSequenceKey jwk = new OctetSequenceKeyGenerator(256).generate();
        NimbusJwtEncoder enc = NimbusJwtEncoder.withSecretKey(jwk.toSecretKey())
                .algorithm(MacAlgorithm.HS256)
                .build();
        Instant now = Instant.now();
        String token = enc.encode(JwtEncoderParameters.from(JwtClaimsSet.builder()
                .issuer("demo-app").subject("zhangsan")
                .issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(15))).build())).getTokenValue();

        System.out.println("token 头部 = " + headerOf(token));
        System.out.println("这是你要的编号吗 = " + kidOf(token).equals("k2026-10-a"));
        // ★ 实测：false —— kid 是自动生成的随机串
        //   教训：轮换要按 kid 选钥匙，前提是 kid 由你掌控 —— 所以 jwkPostProcessor 不能省
    }

    @Test
    void test03() throws Exception {
        // ★ 校验方按 kid 选钥匙：拿 token 的 kid 去密钥集里找
        OctetSequenceKey kA = new OctetSequenceKeyGenerator(256).generate();
        OctetSequenceKey kB = new OctetSequenceKeyGenerator(256).generate();
        String token = sign("k2026-10-a", kA);

        // ★ 对称密钥直接用自己建集合（toPublicJWK() 对 OctetSequenceKey 返回 null，
        //   因为对称密钥没有"公钥形式"——这是本篇第二个实测坑）
        JWKSet keySet = new JWKSet(List.of(
                new OctetSequenceKey.Builder(kA.toByteArray()).keyID("k2026-10-a").build(),
                new OctetSequenceKey.Builder(kB.toByteArray()).keyID("k2026-10-b").build()));

        String tokenKid = kidOf(token);
        System.out.println("token 的 kid = " + tokenKid);
        System.out.println("在密钥集里找到了吗 = " + (keySet.getKeyByKeyId(tokenKid) != null));
        // ★ 实测：true
    }

    @Test
    void test04() throws Exception {
        // ★ 老 token 配老钥匙 —— 能验过（"扩校验"阶段要保证的事）
        OctetSequenceKey kA = new OctetSequenceKeyGenerator(256).generate();
        String token = sign("k2026-10-a", kA);

        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withSecretKey(kA.toSecretKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        Jwt jwt = decoder.decode(token).block(Duration.ofSeconds(5));
        System.out.println("验签通过，subject = " + jwt.getSubject());
        // ★ 实测：zhangsan
    }

    @Test
    void test05() throws Exception {
        // ★ 老 token 配新钥匙 —— 被拒（"收旧"太早的后果）
        OctetSequenceKey kA = new OctetSequenceKeyGenerator(256).generate();
        OctetSequenceKey kB = new OctetSequenceKeyGenerator(256).generate();
        String oldToken = sign("k2026-10-a", kA);

        NimbusReactiveJwtDecoder newOnly = NimbusReactiveJwtDecoder
                .withSecretKey(kB.toSecretKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        try {
            newOnly.decode(oldToken).block(Duration.ofSeconds(5));
            System.out.println("!!! 居然通过了 —— 预期应该是被拒");
        } catch (Exception ex) {
            System.out.println("用新钥匙验老 token = 被拒绝");
            System.out.println("异常类型 = " + ex.getClass().getSimpleName());
            // ★ 实测：BadJwtException
        }
    }

    @Test
    void test06() throws Exception {
        // ★ kid 不在我的密钥集里 —— 找不到，必须拒绝
        OctetSequenceKey mine = new OctetSequenceKeyGenerator(256).generate();
        OctetSequenceKey stranger = new OctetSequenceKeyGenerator(256).generate();
        String attackToken = sign("k-attacker", stranger);      // 攻击者自签，kid 冒充

        JWKSet myKeySet = new JWKSet(List.of(
                new OctetSequenceKey.Builder(mine.toByteArray()).keyID("k2026-10-a").build()));

        String tokenKid = kidOf(attackToken);
        System.out.println("token 的 kid = " + tokenKid);
        System.out.println("在我的密钥集里吗 = " + (myKeySet.getKeyByKeyId(tokenKid) != null));
        // ★ 实测：false —— 找不到就拒绝，绝不"去别处找"（09 篇 §2.3 的防御落点）
    }

    // ───────────────── 吊销组 ─────────────────

    @Test
    void test07() {
        // ★ 对照组：正常的一张 token 能过
        client.get().uri("/api/me")
                .header("Authorization", "Bearer " + issueThroughHttp("zhangsan", "pwd"))
                .exchange()
                .expectStatus().isOk();
        System.out.println("正常 token → 200");
    }

    @Test
    void test08() {
        // ★ 吊销之后同一张 token 被拒 —— "吊销检查挂在 decoder 上"的效果
        String token = issueThroughHttp("zhangsan", "pwd");
        client.post().uri("/admin/revoke")
                .header("Authorization", "Bearer " + token)
                .exchange();
        client.get().uri("/api/me")
                .header("Authorization", "Bearer " + token)
                .exchange()
                .expectStatus().isUnauthorized();
        System.out.println("吊销后的同一张 token → 401");
    }

    @Test
    void test09() {
        // ★ 一个不认识的 kid —— 走"找不到钥匙"的路径，同样拒绝
        client.get().uri("/api/me")
                .header("Authorization", "Bearer " + unknownKidToken())
                .exchange()
                .expectStatus().isUnauthorized();
        System.out.println("未知 kid 的 token → 401");
    }

    // ───────────────── 工具方法 ─────────────────

    /** 走 HTTP 换一张真 token（沿用 04 篇的 /auth/token） */
    private String issueThroughHttp(String user, String pwd) {
        String[] holder = new String[1];
        client.post().uri("/auth/token")
                // ★ 用 04 篇那个 record 序列化，不手写 JSON 字符串
                .bodyValue(new TokenController.TokenRequest(user, pwd))
                .exchange()
                .expectBody(String.class)
                .consumeWith(res -> holder[0] = res.getResponseBody());
        try {
            return MAPPER.readTree(holder[0]).get("access_token").asText();
        } catch (Exception e) {
            throw new IllegalStateException("换 token 失败：" + holder[0], e);
        }
    }

    /** 造一条 kid 指向"未知钥匙"的 token（改自 04 篇 test06 的篡改手法） */
    private String unknownKidToken() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"kid\":\"k-unknown\"}".getBytes())
                + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"iss\":\"demo-app\",\"sub\":\"attacker\"}".getBytes())
                + ".fake-signature";
    }
}
```

**九个实验与预期结果**：

| 实验 | 做什么 | 实测结果 | 证明 |
|------|-------|---------|------|
| `test01` | 用 `jwkPostProcessor` 钉住 kid 再签 | 头部 = `{"kid":"k2026-10-a","typ":"JWT","alg":"HS256"}` | **kid 由你掌控**——这是"按 kid 选钥匙"的前提 |
| `test02` | **不设** `jwkPostProcessor` | `kid` 是**随机串**，`这是你要的编号吗 = false` | **默认 kid 你控制不了**——本篇第一个实测坑 |
| `test03` | 拿 token 的 `kid` 去密钥集里找 | **`找到了 = true`** | **§2.3 校验端"按 `kid` 找钥匙"**的机制 |
| `test04` | 老 token + 老钥匙 | `验签通过，subject = zhangsan` | **"扩校验"阶段**要保证的事 |
| `test05` | 老 token + 新钥匙 | 被拒，异常类型 = **`BadJwtException`** | **"收旧"太早的后果**——老 token 全废 |
| `test06` | 攻击者自签、kid 冒充 | **`找到了 = false`** | **§2.3 `kid` 注入的防御落点**：找不到就拒绝，绝不去别处找 |
| `test07` | 正常 token 打 `/api/me` | **200** | 对照组 |
| `test08` | 吊销后同一张 token | **401** | **§4.4 吊销检查挂在 decoder 上**的效果 |
| `test09` | 未知 `kid` 的 token | **401** | "找不到钥匙"路径也是拒绝 |

**另外两个实测踩到的坑（都记在上面的代码注释里）**：

| # | 坑 | 症状 | 正解 |
|---|----|------|------|
| **①** | `NimbusJwtEncoder.withSecretKey(key)` 返回的是 **builder** | 直接赋给 `NimbusJwtEncoder` **编译不过**（`SecretKeyJwtEncoderBuilder 无法转换为 NimbusJwtEncoder`） | 写全 `.algorithm(MacAlgorithm.HS256).build()` |
| **②** | 给 JWK 设 `keyID("k2026-10-a")` **不生效** | token 里的 `kid` 是**随机串**，你写的编号被忽略了——**而且不报错** | 必须在 `.jwkPostProcessor(b -> b.keyID(kid))` 里设 |
| **③** | `OctetSequenceKey.toPublicJWK()` 返回 **null** | 用它建 `JWKSet` 会抛 `NullPointerException`（看着像"密钥生成失败"，实际是语义不对） | 对称密钥**没有公钥形式**，直接用 `new OctetSequenceKey.Builder(bytes).keyID(...).build()` |

**坑 ② 值得单独说**——**它是本篇主题的一次现身说法**：

> **"配了看起来对的东西、实际没生效、而且不报错"** —— 这就是 §1.3 那条原则（**看行为不看配置**）的应用场景。
> 你要是只读代码不看签出来的 token 头部，**永远不会发现 kid 根本没按你写的走**。

> **实验 `test08` 需要你先有一个 `/admin/revoke` 端点**。它长这样（**本篇只讲它的位置，不讲实现**——吊销名单存 Redis 是 20 篇的事，这里用一个内存 `Set` 演示）：

```java
// 文件路径：src/main/java/test/test26/jwt/RevokeController.java
package test.test26.jwt;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/admin")
public class RevokeController {

    /** ★ 学习态：内存里记一个"已吊销 jti"的集合；真实项目放 Redis（多实例共享） */
    static final java.util.Set<String> REVOKED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @PostMapping("/revoke")
    public Mono<String> revoke(@AuthenticationPrincipal Jwt jwt) {
        REVOKED.add(jwt.getId());                    // ★ jti 是 token 的唯一编号
        return Mono.just("已吊销 " + jwt.getId());
    }

    /** 供 decoder 后的吊销检查调用 */
    public static boolean isRevoked(String jti) {
        return jti != null && REVOKED.contains(jti);
    }
}
```

**把吊销检查挂到 decoder 上**（**§4.4 讲的那个"必须挂对所有请求必经之处"**）：

```java
// 文件路径：src/main/java/test/test26/jwt/JwtConfig.java（在 04 篇的 decoder 装配处追加）
// import：org.springframework.security.oauth2.jwt.* / org.springframework.security.oauth2.core.*
@Bean
public ReactiveJwtDecoder jwtDecoder(SecretKeySpec key,
                                     @Value("${app.jwt.issuer}") String issuer) {
    NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
            .withSecretKey(key)
            .macAlgorithm(MacAlgorithm.HS256)
            .build();
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
            new JwtTimestampValidator(),
            new JwtIssuerValidator(issuer)));

    // ★ 本步新增：吊销检查 —— 包一层，验签通过后再查"这个 jti 被吊销了吗"
    return token -> decoder.decode(token)
            .flatMap(jwt -> RevokeController.isRevoked(jwt.getId())
                    ? Mono.error(new JwtException("token 已被吊销：jti=" + jwt.getId()))
                    : Mono.just(jwt));
}
```

**为什么包在 decoder 外面、而不是写进 `ReactiveAuthorizationManager`？**

> 因为**授权管理器只在"有授权规则"的路径上跑**——`/auth/token` 那种 `permitAll()` 的路径根本不会走到它。**而所有 JWT 都必须过 decoder**。
>
> **判据**：吊销检查必须挂在**所有请求都必经**的位置。**挂错地方 = 有些路径漏检，而且不报错。**


## 8. 我们走到了哪

### 8.1 知识点清单

| 概念 | 一句话 |
|------|--------|
| **JWT 的两个困境** | 密钥换不掉（换 = 全员踢下线）、token 收不回来（无状态） |
| **贯穿原则** | 签发与校验之间留"可操作的中间带" |
| **`kid`** | 放在 JWT 头部，告诉校验方"用哪把钥匙" |
| **轮换四阶段** | 准备 → **扩校验** → 切签发 → 收旧 |
| **顺序铁律** | **先扩校验、后改签发**（反了则新 token 无人能验） |
| **收旧等待时长** | `access-token-ttl` + 时钟容忍度（有 refresh 则按最长算） |
| **对称 vs 非对称** | 对称：拿到密钥能**签发**；非对称：公钥只能**验** |
| **JWKS** | HTTP 端点返回所有公钥，**分发变拉取** |
| **泄露应急顺序** | **先切签发止血**（与常规相反），但同样"继续接受旧密钥" |
| **登出三层** | 客户端清除（弱）→ 服务端吊销 → 全端登出 |
| **吊销名单 vs 白名单** | 白名单把状态加回来 = 失去 JWT 意义；吊销名单只记异常 |
| **两种粒度** | 按 `jti`（单张）/ 按用户+时间戳（全端，一条记录搞定） |
| **吊销检查挂哪** | **decoder 上**（所有请求必经），**不能**挂授权管理器（不是所有路径都走） |
| **SSE 缺口** | 长连接建连后不再校验 → 周期复查 + 事件推送 |
| **三层有界收敛** | access（秒）/ 长连接（分钟）/ refresh（下次刷新）——**必须能回答"多久生效"** |
| **吊销的代价** | 无状态零存储 → 引入 Redis；Redis 挂了用本地缓存兜底 |
| **`aud` 多服务** | 每服务独立 `aud` = 最严；共享 = 便利但有风险 |
| **`kid` 一致性** | 多实例滚动更新时可能不一致 → 暴露端点自检 |
| **`withIssuerLocation`** | **自动校验 `iss`**；`withJwkSetUri` **不校验** |
| **IdP 三个工程问题** | 慢（要缓存）/ 挂（缓存兜底，已登录不受影响）/ 未命中 DoS（限流） |
| **泄漏应急时间线** | 先上新后删旧的双活窗口：T2 切签发最抢时间、T4 = TTL+容忍度、T5 等全世界过期 |
| **JWKS 缓存真相** | 响应式=永久缓存+未命中整表重拉+无内置限流；Servlet=默认 TTL 5 分钟+可插拔 Cache（限流默认关） |
| **失败重拉会冲缓存** | 拉回的集合无条件替换缓存——旧实例/CDN 能把正确的新集合打回旧版（D4/D5 实测） |
| **IdP 降级分级** | IdP 是"签发依赖"不是"验证依赖"——公钥在手，验证纯本地；新登录才依赖 IdP |
| **密钥管理矩阵** | 类型×环境×实例×周期；每个钥能答五问、每问有核对命令、轮换演练过 |

### 8.2 合上书自测

1. 轮换的四阶段是什么？为什么"先扩校验、后改签发"是铁律？（§2.4）
2. 对称密钥为什么比非对称难轮换？（§3.1 / §3.2）
3. 密钥泄露时的顺序和常规轮换不同吗？为什么？（§3.4）
4. 为什么用"吊销名单"而不是"白名单"？（§4.2）
5. 吊销检查该挂在哪？为什么不能放 `ReactiveAuthorizationManager`？（§4.4）
6. SSE 长连接为什么是吊销的缺口？怎么补？（§4.5）
7. "能回答多久生效"为什么是可运维设计的判据？（§4.6）
8. `withIssuerLocation` 比 `withJwkSetUri` 好在哪？（§6.3）
9. 攻击者构造大量未知 `kid` 的 token 会怎样？怎么防？（§6.4 问题三）
10. 泄漏应急时间线里哪一步最抢时间？双活窗口保护了谁、又给了谁同样的窗口？（§3.5）
11. 新 token 全 401 老 token 正常、新旧全 401，这两种 401 怎么二分定位？（§6.7 事故①②）

### 8.3 一句话收束

> **JWT 是无状态的——所以"记住我作废了"这件事，必须由你在无状态之外单独建。这不是缺陷，是它的价格。**

### 8.4 下一钩子

到这里，**"一个人使用一个系统"** 的问题基本讲完了。但企业级系统还有一个维度：

> **一套系统给多个租户用（多租户 SaaS），租户之间的边界在哪守？**

租户 A 的用户**绝对不能**看到租户 B 的数据。这个边界如果只在数据库查询里加 `where tenant_id = ?`，**迟早会漏一处**——漏一处就是**跨租户数据泄露**，是 SaaS 最严重的安全事故。

**下 00 篇**：[06-多租户隔离：tenantId与fail-closed](06-多租户隔离：tenantId与fail-closed.md) —— 租户标识怎么进 token、怎么在每一层守边界、以及"读不到租户时必须拒绝"这条铁律。


## 延伸阅读

> **想深入？→**：原「JWT与令牌工程」夹的密钥轮换、IdP 集成、生产部署内容已融合进本系列 [教程 08-SpringSecurity工程/06-多租户隔离：tenantId与fail-closed]、[教程 08-SpringSecurity工程/07-方法级安全：@PreAuthorize与表达式]、[教程 08-SpringSecurity工程/12-测试与排错手册]。
>
> **遇到阻塞？→ [教程 08-SpringSecurity工程/09-安全审计与攻击面]**：本篇讲了"怎么防"，09 篇讲"被攻破后怎么查、怎么应急"。

## 变更史

- **2026-10-04 新建**：融合原「附录 26-JWT与令牌工程」05-06 篇核心知识。`NimbusReactiveJwtDecoder.withJwkSetUri/withIssuerLocation/withJwkSource` 签名经本地 jar `javap` 实证。
- **2026-10-04 修订（二）**：§7 的 `Test06` 全文从文档抽出、在 `/tmp` 最小工程 `mvn clean test` 实跑复核——`test01`–`test06` 六个全部通过，文档表格里的每一条实测输出（含 `这是你要的编号吗 = false`、`在密钥集里找到了吗 = true`、`BadJwtException`）逐字复现。
- **2026-10-04 修订**：代码组织改为 `src/main/java/test/test26/` + `src/test/java/test/test26/test/` 形态（对齐 00 篇口径）；新增 §7「动手验证：九个实验」——原篇承诺 9 个 `@Test` 但正文没有可跑代码，现补齐 `Test06` 全文并附实测结果；§5.3 的空占位代码块补成 `KidReporter` 实码。**三个实测坑**（`withSecretKey` 返回 builder、`keyID()` 被忽略须走 `jwkPostProcessor`、`OctetSequenceKey.toPublicJWK()` 返回 null）全部经 `/tmp` 实跑确认后写入。
- **2026-10-23 深化（架构师深水区）**：新增 §3.5 泄漏应急完整时间线（「先上新、后删旧」双活窗口六时刻表，与 10 篇 §3.3/§5.5 纪律互锚——JWT 有 `exp` 确定收尾 vs API Key 靠观察）、§6.5 JWKS 缓存行为深挖（单文件实验七场景 D1–D7 实测：缓存命中不重拉 / 未知 kid 整表重拉自愈 / **失败重拉把缓存里的新集合冲回旧集合** / IdP 掉线后缓存验签仍通；缓存真相表经 7.1.0 源码实证——响应式 `ReactiveRemoteJWKSource` 永久缓存、无 TTL、无内置限流、builder 无配置入口；Servlet 侧 Nimbus 缓存层默认 TTL 5 分钟 + `rateLimited(false)`）、§6.6 IdP 故障降级分级表（`withIssuerLocation` 的发现地址一次成功后记忆，源码实证）、§6.7 密钥管理矩阵（类型×环境×实例×周期，五问检查项不编数字）与生产事故反查 ×3（全站 401=顺序反 / 新灭旧活=缓存滞后 / JWKS 流量放大=未命中 DoS）。
