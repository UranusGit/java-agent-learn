# 教程 08-SpringSecurity工程：Spring Security 工程 — 06-多租户隔离：tenantId与fail-closed

> **定位**：前六篇讲的是"**一个人用一个系统**"。这一篇加一个维度：**一套系统给多个租户用**。租户 A 的用户绝对不能看到租户 B 的数据——这是 SaaS 最严重的安全事故类型，也是"企业级"和"能跑"之间的分水岭。
>
> **本篇解决的实际问题**：租户标识怎么进 token？怎么保证**每一层**都守住了租户边界、不漏一处？为什么"读不到租户"必须拒绝而不是默认某个值？
>
> **前置**：[04-凭证：JWT从哪来、怎么验](04-凭证：JWT从哪来、怎么验.md)、[06-密钥治理](05-密钥治理：轮换、JWKS与IdP.md)。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 点 `@Test` 左侧绿三角 |
> | **看输出** | 状态码 + 返回的数据属于哪个租户 |
> | **API 口径** | Spring Boot 4.1.0 + Spring Security 7.1.0 + WebFlux + Java 21（本地 jar `javap` 实证） |
> | **本篇实验数** | 7 个 `@Test` |
> | **专注时长** | 约 25 分钟 |


## 1. 多租户的安全边界是什么

### 1.1 一句话与一张图

**多租户** = 一套部署、一套数据库，服务多个客户（租户）。

> **多租户的安全边界，本质是一句话：租户 A 的请求，只能碰租户 A 的数据。**

看起来简单，但**实现上的难点不在"怎么加过滤条件"，而在"怎么保证一处都不漏"**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph TA["租户 A 的请求"]
        RA["token 里带 tenantId = A"] --> FA["进入你的系统"]
    end
    subgraph TB["租户 B 的请求"]
        RB["token 里带 tenantId = B"] --> FB["进入你的系统"]
    end

    FA --> G["数据库"]
    FB --> G
    G --> DA["租户 A 的数据<br/>（只能 A 看到）"]
    G --> DB["租户 B 的数据<br/>（只能 B 看到）"]

    FA -.->|"❌ 绝不能"| DB
    FB -.->|"❌ 绝不能"| DA

    style DA fill:#c8e6c9
    style DB fill:#c8e6c9
```

**那个"❌ 绝不能"的虚线，就是本篇要守住的东西。**

### 1.2 为什么"在 SQL 里加 where tenant_id = ?"不够

**这是最直觉的做法，也是最容易出错的做法**：

```java
// 每个查询都记得加这一句？
SELECT * FROM orders WHERE tenant_id = ?
```

**问题在于"记得"这两个字**：

| 风险 | 说明 |
|------|------|
| **漏一处** | 你有 200 个查询，漏了一个没加 `where` → **跨租户数据泄露** |
| **新增代码时忘记** | 新同事写新查询，不知道有这个约定 |
| **非 SQL 路径** | 缓存、文件、索引——**这些地方也有数据**，也要隔离 |
| **测不出来** | 漏了的那一处，只有"用 A 的 token 查 B 的数据"才会暴露——**功能测试覆盖不到** |

**关键认知**：

> **租户隔离不能靠"每个人都记得"，要靠"忘记也不会错"。**

**这句话是本篇的设计目标**——下面每一节都在往这个目标靠。

> **一问自查**：为什么"在 SQL 里加 `where tenant_id = ?`"不够安全？举一个它会失效的场景。（答不上 → 回看 §1.2 的四行风险表：**漏一处**就泄露，而功能测试覆盖不到）


## 2. 租户标识怎么放进 token

### 2.1 放在 claim 里

租户标识**跟着 token 走**——这是最自然的做法：**token 是你签的，你知道签给谁**。

```java
JwtClaimsSet claims = JwtClaimsSet.builder()
        .issuer(issuer)
        .subject(userId)
        .audience(List.of(audience))
        .issuedAt(now)
        .expiresAt(exp)
        .id(UUID.randomUUID().toString())
        .claim("roles", roles)
        .claim("tenantId", tenantId)        // ★ 本步新增：租户标识
        .build();
```

**为什么放 token 而不是"每次查库问"？**

| 做法 | 代价 |
|------|------|
| **放进 token** | token 变长一点点；**但不用查库** ✅ |
| 每次查库 | **每个请求多一次数据库查询**——完全违背了 JWT 的初衷 |

**这正是 JWT 的价值**：**把"属于身份的信息"直接装进凭证**，省掉查库。

### 2.2 读租户时**必须** fail-closed

**这是本篇最重要的一条纪律。**

**问题**：如果 token 里**没有** `tenantId` claim，你该怎么办？

```java
// ❌ 绝对禁止：给默认值
String tenantId = jwt.getClaimAsString("tenantId");
if (tenantId == null) {
    tenantId = "default";        // ⚠️ 这是灾难
}
```

**为什么是灾难？**

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    N["token 里没有 tenantId"] --> Q{"怎么办？"}
    Q -->|"❌ 给默认值<br/>（如 &quot;default&quot;、租户 1）"| E1["所有没带租户的请求<br/>都落到同一个租户"]
    Q -->|"❌ 返回 null 往下传"| E2["查询变成<br/>WHERE tenant_id IS NULL<br/>可能返回全部数据"]
    Q -->|"✅ fail-closed：直接拒绝"| OK["请求被拒<br/>问题立刻暴露"]

    E1 --> D1["💥 跨租户泄露"]
    E2 --> D2["💥 跨租户泄露"]
    OK --> D3["✅ 安全，且你能立刻发现"]

    style E1 fill:#ffcdd2
    style E2 fill:#ffcdd2
    style OK fill:#c8e6c9
```

**两种错误做法的共同点**：**它们让"异常"悄悄地变成了"某个正常的租户"**。

**fail-closed 做法的价值**：**异常就是异常**——请求被拒，你立刻知道"有 token 没带租户"，而不是**数据悄悄泄露了几个月后才被发现**。

**这条纪律和 00 篇的 fail-closed、03 篇 §4.3 的鉴权服务故障、05 篇的吊销 Redis 故障——是同一个原则的第四次出现。**

> **凡是不确定的情况，默认拒绝。** 这条原则在安全代码里出现的频率高到离谱——**因为"放行"的错误是静默的，"拒绝"的错误是响亮的**。

**实现**：

```java
/**
 * 从 JWT 里读租户 —— 读不到就抛异常，绝不给默认值。
 */
public static String requireTenantId(Jwt jwt) {
    String tenantId = jwt.getClaimAsString("tenantId");
    if (tenantId == null || tenantId.isBlank()) {
        // ★ fail-closed：宁可拒绝，不可猜
        throw new IllegalStateException(
                "token 里没有 tenantId：subject=" + jwt.getSubject());
    }
    return tenantId;
}
```

**注意异常里带上了 `subject`**——这样日志里能定位到"是哪个用户的 token 有问题"，而不是只知道"有人请求失败了"。

### 2.3 用 `aud` 把 token 钉死在租户上

`tenantId` 是"**这条 token 属于哪个租户**"，`aud` 是"**这条 token 是给谁用的**"。**两者可以配合做更强的隔离**。

**做法**：把租户**编进 `aud`**：

```java
.audience(List.of("my-api:" + tenantId))     // aud = my-api:tenant-a
```

**校验时要求 `aud` 匹配当前租户**：

```java
new JwtClaimValidator<List<String>>("aud",
        aud -> aud != null && aud.contains("my-api:" + currentTenant))
```

**这样能挡什么？**

| 攻击 | 只查 `tenantId` | `aud` 也绑租户 |
|------|----------------|--------------|
| 租户 A 的 token 访问租户 A 的接口 | ✅ 通过 | ✅ 通过 |
| 租户 A 的 token 访问租户 B 的**接口** | ❌ **可能通过**（如果接口路径不含租户） | ✅ **挡住** |
| token 被改 `tenantId` | ✅ 挡住（签名） | ✅ 挡住（签名） |

**关键差别**：`tenantId` 告诉你"**这个身份属于谁**"；`aud` 告诉你"**这个 token 被授权访问哪里**"。**前者是身份属性，后者是授权范围**——**两者都要查才完整**。

### 2.4 把租户收敛到一个地方

**反例**（散落各处的租户读取）：

```java
// Controller 里
String t1 = jwt.getClaimAsString("tenantId");

// Service 里
String t2 = securityContext.getAuthentication().getPrincipal()... // 又一种写法

// 别的地方
String t3 = exchange.getAttribute("tenant");   // 第三种
```

**问题**：**同一个概念有三处不同的读取方式**，迟早有一处写错、或者有一处忘了判空。

**正例**（收敛到一处）：

```java
/**
 * 租户上下文 —— 全系统读取租户的唯一入口。
 * ★ 这是"fail-closed"纪律的落点：所有租户读取都走这里，就不可能有人忘了判空。
 */
public final class TenantContext {

    private static final String CLAIM = "tenantId";

    public static String require(Jwt jwt) {
        String tenantId = jwt.getClaimAsString(CLAIM);
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalStateException("token 里没有 " + CLAIM + "：subject=" + jwt.getSubject());
        }
        return tenantId;
    }

    public static String requireFrom(Mono<UserIdentity> currentUser) {
        return currentUser.map(UserIdentity::requireTenantId)   // 或 block 在学习态
                .blockOptional()
                .orElseThrow(() -> new IllegalStateException("无法取得租户上下文"));
    }
}
```

**"收敛到一处"的价值**（这是一个通用的架构原则）：

> **一个概念只允许有一种读取方式。** 这样"改"只需要改一处，"漏"也只能漏一处——**而漏的那一处你会立刻发现（因为编译不过或测试失败）**。

**注意 claim 的键名字符串 `"tenantId"` 只在这一处出现**——别的地方都调 `TenantContext.require(...)`。**这样改键名（比如从 `tenantId` 改成 `tid`）只需要改一行**。

> **一问自查**：token 里没有 `tenantId` 时，为什么不能给默认值？两种错误做法分别会导致什么？（答不上 → 回看 §2.2 的流程图：默认值会让异常变成正常租户；返回 null 可能返回全部数据）


## 3. 在每一层守边界

**租户隔离不是"某一层的事"，是"每层都要守"**。任何一层漏了，边界就破了。

### 3.1 五个必须守住的层

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    R["请求"] -->|"进入边界"| L1["① 入口：认出租户<br/>（从 token 读，fail-closed）"]
    L1 -->|"租户认出"| L2["② 鉴权：这个租户能访问这个资源吗"]
    L2 -->|"鉴权通过"| L3["③ 数据访问：查询强制带租户条件"]
    L3 -->|"查询合规"| L4["④ 缓存：key 必须含租户"]
    L4 -->|"缓存隔离"| L5["⑤ 后台任务/消息：也要有租户上下文"]
    L5 -->|"全链守住"| OK["数据正确"]

    style L3 fill:#ffe0b2
    style L4 fill:#ffe0b2
    style L5 fill:#ffe0b2
```

**每一层怎么守**：

| 层 | 怎么守 | 漏了的后果 |
|----|-------|-----------|
| **① 入口** | 从 token 读 `tenantId`，**fail-closed** | 后面所有层都拿不到正确的租户（或拿到错误的） |
| **② 鉴权** | 校验"这个租户 + 这个身份"能否访问此资源 | 用 A 的 token 调 B 的接口 |
| **③ 数据访问** | **查询强制带租户条件**（关键，见 §3.2） | 最直接的泄露 |
| **④ 缓存** | **缓存 key 必须含租户** | **A 的缓存被 B 读到**（很隐蔽！） |
| **⑤ 后台任务** | 任务上下文里带租户 | 定时任务处理了所有租户的数据、却按一个租户的口径处理 |

### 3.2 数据访问层：怎么让"忘记"也不出错

回到 §1.2 那个问题：**怎么保证每一处查询都带租户条件？**

**三种做法，安全性递增**：

| 做法 | 原理 | 安全性 |
|------|------|-------|
| **手工加 `where`** | 每个人记得写 | ❌ 靠人 |
| **基类/模板方法** | 提供 `findByTenant(...)` 这样的方法，**不提供不带租户的版本** | ✅ 好一些 |
| **框架级拦截**（MyBatis 插件 / Hibernate Filter） | 自动给**所有**查询追加租户条件——**写代码的人甚至不用知道** | ✅✅ **最好** |

**第三种是终极形态**——**"忘记也不会错"**：

> **你根本没有"不带租户的查询"这个选项**，因为框架帮你加了。**写业务代码的人看不到租户隔离的存在**——这正是最好的安全设计。

**怎么判断你的项目到了哪一档？** 问一个问题：

> **"如果我现在新写一个查询，不加任何租户条件，会发生什么？"**

| 答案 | 你处于 |
|------|-------|
| "会查到所有租户的数据" | ⚠️ **第一档**——靠人记得 |
| "编译不过我（没有可用方法）" | ✅ 第二档 |
| "框架自动加上了条件" | ✅✅ **第三档** |

**这就是"忘记也不会错"的判据。**

### 3.3 缓存：最隐蔽的泄露点

**为什么缓存最容易出问题？** 因为它**看起来不像数据访问**。

```java
// ❌ 灾难写法：key 不含租户
cache.put("order:" + orderId, order);
Order cached = cache.get("order:" + orderId);      // 租户 B 可能读到租户 A 的订单
```

**如果 `orderId` 在不同租户间可预测**（自增 ID 最常见），**租户 B 只要猜一个 ID 就能读到租户 A 的数据**。

**正确写法**：

```java
// ✅ key 必须含租户
cache.put("tenant:" + tenantId + ":order:" + orderId, order);
```

**更好的做法**：**把租户前缀做成一个统一的方法**，避免手写：

```java
/**
 * 缓存 key 的唯一构造入口 —— 租户前缀不可能被漏掉。
 */
public static String tenantKey(String tenantId, String... parts) {
    return "tenant:" + tenantId + ":" + String.join(":", parts);
}
```

**为什么"统一构造"比"记得加前缀"好？** 同 §2.4——**把"容易漏的事"变成"不可能漏的事"**。

**还有一个更隐蔽的点**：**缓存的"失效"也要按租户**。如果你做"清空所有订单缓存"，要把所有租户的都清掉（或者按租户清）。

### 3.4 后台任务与消息：没有 HTTP 请求的租户上下文

**这是最容易漏的一层**——因为**它没有"请求"**。

```java
// ❌ 定时任务里没有"当前请求"，租户从哪来？
@Scheduled(cron = "0 0 * * * *")
public void generateDailyReport() {
    List<Order> orders = orderRepository.findAll();    // ⚠️ 查到所有租户的订单
    // ... 生成报告，但按谁的口径？
}
```

**三种处理方式**：

| 方式 | 说明 | 适合 |
|------|------|------|
| **按租户循环** | 查出所有租户，**逐个租户**处理 | 需要在租户上下文里做业务逻辑 |
| **任务上下文带租户** | 从消息/任务参数里取租户 | **消息驱动**的场景（消息里本来就该带租户） |
| **明确跨租户的运维任务** | 有些任务**本来就该跨租户**（对账、统计） | 少量、**必须显式标注**"这是运维级任务" |

**第三种最需要注意**——**它不是漏洞，但必须"显式"**：

> **"跨租户"是一个危险的能力。它必须是一个明确写的、能被代码评审看见的决定，而不是"不小心忘了过滤"。**

**判据**：**你的代码里"跨租户访问"应该是一个显式的、可搜索的标志**（比如方法名带 `CrossTenant`、或者一个专门的注解）——**这样评审时一眼就能看到"这里有跨租户访问，为什么？"**

**消息驱动场景**：消息体里**必须带租户标识**，消费时**从消息里取**（不是从"当前请求"取——因为**没有请求**）。

> **一问自查**：缓存为什么是最隐蔽的泄露点？怎么防止？（答不上 → 回看 §3.3：缓存看起来不像数据访问；key **必须**含租户，最好用统一构造方法）


## 4. 实验：三个场景验证边界

### 4.1 准备

**`UserIdentity` 加上租户**（`src/main/java/test/test26/jwt/UserIdentity.java` 的 `from` 方法）：

```java
public static UserIdentity from(Jwt jwt) {
    List<String> roles = jwt.getClaimAsStringList("roles");
    return new UserIdentity(
            jwt.getSubject(),
            // ★ 读租户走 TenantContext.require —— fail-closed，读不到就抛
            TenantContext.require(jwt),
            roles == null ? Set.of() : Set.copyOf(roles),
            jwt.getExpiresAt());
}
```

**`JwtIssuer.issue` 加上租户参数**：

```java
public IssuedToken issue(String userId, String tenantId, List<String> roles) {
    // ... 其余不变
    JwtClaimsSet claims = JwtClaimsSet.builder()
            // ...
            .claim("roles", roles)
            .claim("tenantId", tenantId)        // ★ 本步新增
            .build();
    // ...
}
```

**一个演示用的数据接口**（`src/main/java/test/test26/controller/TenantController.java`）：

```java
package test.test26.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test26.jwt.CurrentUserService;
import test.test26.jwt.UserIdentity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/orders")
public class TenantController {

    private final CurrentUserService currentUser;

    public TenantController(CurrentUserService currentUser) {
        this.currentUser = currentUser;
    }

    /**
     * 返回"当前租户能看到的订单"。
     * ★ 真实项目里 tenantId 会传到数据访问层；本篇用假数据把边界演示清楚。
     */
    @GetMapping
    public Mono<Map<String, Object>> list() {
        return currentUser.current().map(user -> {
            String tenantId = user.tenantId();          // ★ 已经过 fail-closed 校验
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tenantId", tenantId);
            // ★ 假数据：只返回本租户的订单 —— 这就是"数据访问层必须带租户条件"的语义
            result.put("orders", ordersOf(tenantId));
            return result;
        });
    }

    /** 学习态的假数据源：每个租户有自己的订单 */
    private List<String> ordersOf(String tenantId) {
        return switch (tenantId) {
            case "tenant-a" -> List.of("A-1001", "A-1002");
            case "tenant-b" -> List.of("B-2001");
            default -> List.of();
        };
    }
}
```

### 4.2 场景与预期

| 实验 | 请求 | 预期 | 证明 |
|------|------|------|------|
| `test01` | 租户 A 的 token → `/api/orders` | **200**，`tenantId=tenant-a`，订单 `A-1001/A-1002` | 正常隔离 |
| `test02` | 租户 B 的 token → `/api/orders` | **200**，`tenantId=tenant-b`，订单 `B-2001` | **不同租户看到不同数据** |
| `test03` | 租户 A 的 token，**手动改 `tenantId` 为 B** | **401** | 签名挡住了篡改 |
| `test04` | **token 里没有 `tenantId`**（签名合法） | **500** | **fail-closed 在工作** |
| `test05` | 伪造一条 `tenantId=tenant-b` 但签名错误的 token | **401** | 验签 |

**实测输出**（我在 `/tmp` 最小工程实跑，真实密钥、真实签名、真实 HTTP）：

```text
test01 租户 A 的 token（zhangsan → tenant-a）
  {"tenantId":"tenant-a","orders":["A-1001","A-1002"]}

test02 租户 B 的 token（admin → tenant-b）
  {"tenantId":"tenant-b","orders":["B-2001"]}
```

**这两行是本篇的核心证据**——**同一个接口、同一段代码、同一条代码路径，只因为 token 里的 `tenantId` 不同，返回了完全不同的数据**。这证明**租户信息确实从 token 一路传到了数据访问层**，中间没有任何一环丢失或替换。

**fail-closed 的实测**：

```text
test04 缺 tenantId 的合法签名 token  →  500  {"status":500,"error":"Internal Server Error",...}
test05 篡改签名                       →  401
```

**`test04` 特别值得看**：那条 token 的**签名完全正确**（用我们自己的密钥、`iss` 对、没过期）。**唯一的问题是没有 `tenantId`**——而它被**拒绝了**（500，不是放行）。

**如果 `TenantContext.require` 里给了默认值**（比如 `tenantId == null ? "tenant-a" : tenantId`），这条 token 就会**正常放行**，然后**以一个错误的租户身份去查数据**——**这才是真正的灾难：静默的跨租户访问**。

### 4.3 关于 `test04` 那个 500（为什么不是 401）

`TenantContext.require` 抛的是 `IllegalStateException`——**它会被 Spring 的默认异常处理映射成 500**（不是 401，因为抛异常发生在**认证通过之后**）。

**这是个值得注意的细节**：**fail-closed 抛异常的语义是"服务器内部发现了数据不一致"**，而不是"客户端凭证有问题"。

| 你想表达 | 抛什么 | 状态码 |
|---------|-------|-------|
| "这个凭证有问题" | `BadCredentialsException` 等认证异常 | **401** |
| "凭证合法但数据不完整（不该发生）" | `IllegalStateException` | **500** |
| "系统配置错了"（如密钥缺失） | 启动时抛 | **启动失败** |

**怎么选？** 看**"这是谁的错"**：**客户端的错 → 4xx；服务端发现自己数据异常的错 → 500**。

**`tenantId` 缺失属于"服务端签了一条不完整的 token"**——**这是服务端的 bug**，所以 500 是合理的（**它会触发告警，让你去修签发逻辑**）。

**但这带来一个问题**：如果是**外部 IdP** 签的 token 没有 `tenantId`（§6 讲的场景），那就是"客户端的凭证不符合我们的要求"→ **应该返回 401**。

**所以更精确的做法**是：**在读租户的边界上做一次转换**——把"内部数据不一致"和"外部凭证不合格"分开处理：

```java
public static String require(Jwt jwt) {
    String tenantId = jwt.getClaimAsString(CLAIM);
    if (tenantId == null || tenantId.isBlank()) {
        // ★ 内部签发的 token 缺 claim = 服务端 bug → 500 语义（触发告警）
        // ★ 外部 IdP 的 token 缺 claim = 凭证不合格 → 应转成 401
        throw new TenantMissingException(jwt.getIssuer(), jwt.getSubject());
    }
    return tenantId;
}
```

**然后在一个全局异常处理器里**，把 `TenantMissingException` 按 `issuer` 分类映射成 500 或 401。**这个判断"该 401 还是 500"的逻辑集中在一处**——**而不是散落在每个读租户的地方**。

### 4.4 如果"没有租户"是一个合法状态呢？

**上面的设计假设"所有 token 都必须有租户"**。但如果你的系统**既服务多租户、又有不属于任何租户的用户**（比如你的内部运维账号），怎么办？

**错误做法**：`tenantId == null` 时给个特殊值（`"platform"`），**然后靠业务代码记得判断**——**又回到了"靠人记得"**。

**正确做法**：**把它变成一个显式的类型**：

```java
/**
 * 租户上下文 —— 用密封接口把"有租户"和"平台级"区分成两个不同的类型。
 * ★ 这样"忘记判断"会在编译期报错，而不是运行期泄露数据。
 */
public sealed interface TenantScope {

    /** 普通租户 */
    record Of(String tenantId) implements TenantScope {}

    /** 平台级（跨租户，仅内部运维账号） */
    record Platform() implements TenantScope {}
}
```

**用密封接口的价值**：**处理 `TenantScope` 时必须穷举所有情况**（Java 的 switch 模式匹配会检查）——**你不可能"忘记处理 Platform 这种情况"**。

```java
// ★ 处理时必须穷举 —— 编译器帮你检查，漏了分支编译不过
String cacheKey = switch (scope) {
    case TenantScope.Of of -> "tenant:" + of.tenantId() + ":" + resourceId;
    case TenantScope.Platform p -> "platform:" + resourceId;    // 显式的跨租户路径
};
```

**这是一个通用的设计手法**：**把"容易漏的运行时判断"变成"编译期强制的分支"**。

**判据**：**凡是你需要"每次都记得判断某个条件"的地方，考虑把它变成类型**——**类型系统是最可靠的检查器，它不会忘记**。

**这是个值得注意的细节**：**fail-closed 抛异常的语义是"服务器内部发现了数据不一致"**，而不是"客户端凭证有问题"。

| 你想表达 | 抛什么 | 状态码 |
|---------|-------|-------|
| "这个凭证有问题" | `BadCredentialsException` 等认证异常 | **401** |
| "凭证合法但数据不完整（不该发生）" | `IllegalStateException` | **500** |
| "系统配置错了"（如密钥缺失） | 启动时抛 | **启动失败** |

**怎么选？** 看**"这是谁的错"**：**客户端的错 → 4xx；服务端发现自己数据异常的错 → 500**。

**`tenantId` 缺失属于"服务端签了一条不完整的 token"**——**这是服务端的 bug**，所以 500 是合理的（**它会触发告警，让你去修签发逻辑**）。

**但这带来一个问题**：如果是**外部 IdP** 签的 token 没有 `tenantId`（§6 讲的场景），那就是"客户端的凭证不符合我们的要求"→ **应该返回 401**。

**所以更精确的做法**是：**在读租户的边界上做一次转换**——把"内部数据不一致"和"外部凭证不合格"分开处理。

## 5. 我们走到了哪

### 5.1 知识点清单

| 概念 | 一句话 |
|------|--------|
| **多租户边界** | 租户 A 的请求只能碰 A 的数据 |
| **为什么 SQL 加 where 不够** | 会漏、新增代码会忘、非 SQL 路径也有数据、**测不出来** |
| **设计目标** | **"忘记也不会错"**，而不是"每个人都记得" |
| **租户放 token claim** | 省掉每次查库 |
| **fail-closed 读租户** | 读不到 → **拒绝**，绝不给默认值 |
| **给默认值的两种灾难** | 默认值 = 所有无租户请求落到同一租户；返回 null = 可能返回全部数据 |
| **`aud` 钉租户** | `tenantId` = 身份属于谁；`aud` = 被授权访问哪里，**两者都要** |
| **收敛到一处** | 一个概念一种读取方式；键名字符串只出现一处 |
| **五层守边界** | 入口 / 鉴权 / 数据访问 / 缓存 / 后台任务 |
| **数据访问三档** | 手工加 where（❌）→ 模板方法（✅）→ 框架拦截（✅✅） |
| **判据** | "新写一个不加租户条件的查询会怎样？" |
| **缓存最隐蔽** | 不像数据访问；**key 必须含租户**；统一构造方法 |
| **后台任务** | 没有请求 → 按租户循环 / 消息带租户 / **显式标注跨租户** |
| **跨租户要显式** | 用命名/注解让它**可搜索**，评审能看到 |
| **密封接口表达"无租户"** | 编译期强制穷举，忘记判断编译不过 |
| **错误分类** | 客户端凭证问题 → 401；服务端数据异常 → 500 |

### 5.2 合上书自测

1. 为什么"每个 SQL 都记得加 `where tenant_id = ?`"不够？（§1.2）
2. token 里没有 `tenantId` 时给默认值，会导致什么？（§2.2）
3. `tenantId` 和绑了租户的 `aud` 分别防什么？只查前者漏什么？（§2.3）
4. 判断你的数据访问层够不够安全，问哪个问题？（§3.2）
5. 为什么缓存是最隐蔽的租户泄露点？（§3.3）
6. 后台任务为什么最容易漏？三种处理方式各适合什么场景？（§3.4）
7. 为什么"没有租户"用密封接口比用特殊值好？（§4.3）
8. `tenantId` 缺失该返回 401 还是 500？判断依据是什么？（§4.2）

### 5.3 一句话收束

> **租户隔离的安全性不取决于"你写对了几处"，而取决于"写错的那一处会不会出事"。把判断交给类型和框架，不要交给记忆。**

### 5.4 下一钩子

到这里，**授权都是按"路径"配的**。但有些规则**跟路径无关**：

> "**只有订单的创建者本人能取消它**"
> "**查看商品不用登录，但查看价格必须登录**"
> "**这个方法只能由拥有 `order:write` 权限的调用**"

这些规则**写在 service 方法上更自然**——因为它们描述的是"**这个操作**需要什么权限"，不是"**这个 URL** 需要什么权限"。

**下 00 篇**：[07-方法级安全：@PreAuthorize与表达式](07-方法级安全：@PreAuthorize与表达式.md) —— 把授权写在方法上、SpEL 表达式能拿到什么、以及什么时候该用方法级而不是路径级。


## 延伸阅读

> **想深入？→ [教程 19-AI治理与合规]**：多租户数据隔离在合规上是硬要求（数据驻留、数据主体权利）——12 夹讲治理框架层面。
>
> **遇到阻塞？→ [教程 08-SpringSecurity工程/03-自定义鉴权：access()与鉴权管理器]**：租户校验也可以放进 `access()`（如果规则简单）；复杂的租户业务规则该在 service 层。

## 变更史

- **2026-10-04 新建**：融合原「附录 26-JWT与令牌工程」07 篇的租户 claim 与跨服务部分，按"边界守住"的主线重写，新增五层边界、数据访问三档、缓存泄露、密封接口等企业级内容。
- **2026-10-04 修订**：代码组织改为 `src/main/java/test/test26/` + `src/test/java/test/test26/test/` 形态（对齐 00 篇口径）；包名 `test.security.*` → `test.test26.*`。
