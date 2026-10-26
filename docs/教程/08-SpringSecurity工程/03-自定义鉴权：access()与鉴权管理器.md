# 教程 08-SpringSecurity工程：Spring Security 工程 — 03-自定义鉴权：access()与鉴权管理器

> **定位**：第三篇的 `hasRole` / `hasAuthority` / `hasIpAddress` 都是**框架预设好的判断**。这一篇讲**当预设不够用时怎么办**——`access()` 方法 + 自定义 `ReactiveAuthorizationManager`。这是整个 Spring Security 授权体系里**最灵活也最容易踩坑**的一环（因为很多网上文章的写法在这个版本上**编译不过**）。
>
> **本篇解决的实际问题**：你要给固定路径配一套**自己的鉴权逻辑**（查 header、验签、查 Redis、查数据库、判断租户归属……），怎么写？
>
> **前置**：[02-路径授权：谁可以访问什么](02-路径授权：谁可以访问什么.md)。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 点 `@Test` 左侧绿三角；或 `mvn test -Dtest='test.test26.test.Test04#test01'` |
> | **看输出** | 状态码 + 响应体。本篇重点是"同样的凭证，不同条件给出不同结果" |
> | **API 口径** | Spring Boot 4.1.0 + Spring Security 7.1.0 + WebFlux + Java 21（本地 jar `javap` 实证） |
> | **本篇实验数** | 7 个 `@Test` |
> | **专注时长** | 约 25 分钟 |


## 1. 先看清：`ReactiveAuthorizationManager` 的真实长相

### 1.1 一个必须先纠正的签名（很多资料是错的）

**这是本篇最重要的一段。**

网上大量文章（包括一些 AI 生成的回答）会给你这样的代码：

```java
// ⚠️ 这段在 Spring Security 7.x 上编译不过 —— 别抄
public class MyManager implements ReactiveAuthorizationManager<AuthorizationContext> {
    @Override
    public Mono<AuthorizationDecision> check(Mono<Authentication> authentication,
                                            AuthorizationContext context) {
        // ...
    }
}
```

**它有三处错误**。真实的接口签名（`javap` 实证，`spring-security-core-7.1.0.jar`）：

```text
public interface org.springframework.security.authorization.ReactiveAuthorizationManager<T> {
    default Mono<Void> verify(Mono<Authentication>, T);

    Mono<AuthorizationResult> authorize(Mono<Authentication>, T);
}
```

**三处差异对照**：

| | 网上流传的写法（错） | **真实签名（`javap` 实证）** |
|---|---|---|
| 方法名 | `check` | **`authorize`** |
| 返回类型 | `Mono<AuthorizationDecision>` | **`Mono<AuthorizationResult>`** |
| 额外方法 | — | 还有一个 `default` 的 `verify` |

**为什么会传错**：旧版本（6.x 及更早）确实是 `check` + `AuthorizationDecision`。7.x 做了一次**类型抽象升级**——把返回类型从具体的 `AuthorizationDecision` **上移到**更通用的 `AuthorizationResult`。这个改动是为了支持"**弃权**"语义（下面 §1.2 讲）。

**你要做的**：写之前先 `javap` 一下你本地的 jar，或者用 IDE 的"跳转到实现"看真实签名。**别信记忆，别信网上文章**。

### 1.2 `AuthorizationResult` 是什么（为什么要有这一层）

```text
public interface AuthorizationResult extends Serializable {
    boolean isGranted();
}
```

**就一个方法**。而 `AuthorizationDecision` **实现**了它：

```text
public class AuthorizationDecision implements AuthorizationResult {
    public AuthorizationDecision(boolean);       // 单参构造器
    public boolean isGranted();
}
```

**继承关系图**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    AR["AuthorizationResult<br/>（接口）<br/>isGranted()"] --> AD["AuthorizationDecision<br/>（最常用的实现）"]
    AR --> AAD["AuthorityAuthorizationDecision<br/>（带权限信息的实现）"]
    AR --> ADE["AuthorizationDeniedException<br/>（既是异常也是结果）"]
    AR --> COMP["AuthorizationManagers 的<br/>组合结果（anyOf/allOf/not）"]

    style AR fill:#bbdefb
    style AD fill:#c8e6c9
```

**为什么要有 `AuthorizationResult` 这一层？**

| 问题 | 答案 |
|------|------|
| **为什么要抽象？** | 因为"授权结果"不止"同意/拒绝"两种。`AuthorizationManagers` 的组合逻辑（`anyOf`/`allOf`/`not`）需要知道**每个子判断的决定**才能算出组合结果——如果接口只返回 `AuthorizationDecision`，就丢掉了"是哪个判断拒的"这类信息。 |
| **好处是什么？** | ① 可以携带**为什么**（`AuthorizationDeniedException` 就把结果和异常合一了）；② 组合器可以复用同一个抽象做运算；③ 未来要加新的结果语义（比如"需要二次认证"）不用改接口。 |
| **为什么不用枚举？** | 枚举表达不了"**带数据的**结果"。`AuthorityAuthorizationDecision` 要携带**权限列表**，枚举做不到。 |

**对你的实际影响**：你写 `return Mono.just(new AuthorizationDecision(true))` 就够了——**返回接口类型，构造具体实现**。这一点都不复杂，知道有这层抽象即可。

### 1.3 `AuthorizationContext`：你能拿到什么

`access(...)` 接收的管理器，其类型参数 `T` 在 WebFlux 里固定是 `AuthorizationContext`（`javap` 实证 `Access.access(...)` 的签名）：

```text
Access access(ReactiveAuthorizationManager<AuthorizationContext>)
```

`AuthorizationContext` 的内容（`javap` 实证，`spring-security-web-7.1.0.jar`）：

```text
public class AuthorizationContext {
    public AuthorizationContext(ServerWebExchange);
    public AuthorizationContext(ServerWebExchange, Map<String, Object>);
    public ServerWebExchange getExchange();
    public Map<String, Object> getVariables();
}
```

**两个 getter，是你全部的输入**：

| Getter | 拿到什么 | 典型用途 |
|--------|---------|---------|
| `getExchange()` | **整个请求上下文**——可以读 header、query 参数、path 变量、attribute | 读 `Authorization` 头、读 `X-Tenant-Id`、读 01 篇里 Filter 塞的 attribute |
| `getVariables()` | 路径模板变量（如 `/orders/{id}` 里的 `id`） | 按资源 ID 做判断 |

**`authorize(...)` 还有第一个参数**：`Mono<Authentication>`——**当前身份**（可能为空，表示未认证）。

### 1.4 判断时先读哪个？（顺序很重要）

`authorize` 的两个参数，读的顺序**有讲究**：

```text
Mono<AuthorizationResult> authorize(Mono<Authentication> authentication, AuthorizationContext context)
```

**推荐顺序**：

1. **先判 `authentication` 是否为空** → 空 = 未认证 → **直接拒绝**（不用往下查了）
2. **再判身份本身是否够**（角色/权限）
3. **最后才读 exchange 里的东西**（header、IP、租户） → 这些是**更贵的检查**（可能查 Redis、查库）

**为什么这个顺序？** 因为第 1 步是**最便宜的短路**——未认证的请求根本不该进入"查业务数据"的环节。**先拒绝，再细查**，能挡掉大量无效工作，也避免了对未认证请求做昂贵的 IO。

> **一问自查**：`ReactiveAuthorizationManager` 的方法名是什么？返回什么类型？（答不上 → 回看 §1.1：方法名 `authorize`，返回 `Mono<AuthorizationResult>`——**不是** `check` 和 `Mono<AuthorizationDecision>`）


## 2. 第一个自定义管理器：按请求头判断

### 2.1 需求与设计

**需求**：`/api/premium/**` 下的接口，要求请求头带一个 `X-Premium-Token`，值必须等于 `let-me-in`。

**为什么用自定义管理器而不是 `hasAuthority`？**

| 方案 | 可行性 |
|------|--------|
| `hasAuthority("PREMIUM")` | 要求这个权限**来自身份**（token 里的 claim）。但这里的 `X-Premium-Token` 是个**独立请求头**，跟身份无关 |
| 自定义 Filter 拦截 | 可以，但**你得自己写 401/403 逻辑**，还要把结果告诉 Security |
| **`access(...)`** | ✅ **交给 Security 的授权环节**，401/403 由框架统一处理，还能跟其他规则写在**同一张表**里，一眼看清全局 |

**选 `access()` 的关键理由**：**授权规则集中在一处**。如果一半规则在 `authorizeExchange`、一半在你自己的 Filter 里，后来的人排查权限问题要翻两个地方——**规则分散本身就是 bug 温床**。

### 2.2 实现

**文件路径**：`src/main/java/test/test26/security/PremiumTokenManager.java`

```java
package test.test26.security;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.authorization.ReactiveAuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.server.authorization.AuthorizationContext;
import reactor.core.publisher.Mono;

/**
 * 按请求头 X-Premium-Token 放行的鉴权管理器。
 *
 * ★ 签名是本篇核心（javap 实证）：
 *     Mono<AuthorizationResult> authorize(Mono<Authentication>, AuthorizationContext)
 *   注意方法名是 authorize（不是 check），返回 AuthorizationResult（不是 AuthorizationDecision）。
 */
public class PremiumTokenManager implements ReactiveAuthorizationManager<AuthorizationContext> {

    /** 学习态的期望值。真实项目里这里该是"验签 / 查库 / 查 Redis" */
    private static final String EXPECTED = "let-me-in";

    @Override
    public Mono<AuthorizationResult> authorize(Mono<Authentication> authentication,
                                               AuthorizationContext context) {
        // ① 先从最便宜的检查开始：看请求头
        String token = context.getExchange()
                .getRequest()
                .getHeaders()
                .getFirst("X-Premium-Token");

        // ② data class 只能是判断结果 —— AuthorizationDecision(boolean) 是 javap 实证的单参构造器
        boolean allowed = EXPECTED.equals(token);

        // ★ 真实项目里这里应该打一行结构化日志（谁被拒了、为什么）—— 见 09 篇
        return Mono.just(new AuthorizationDecision(allowed));
    }
}
```

**几个必须说明的点**：

| 代码 | 说明 |
|------|------|
| `implements ReactiveAuthorizationManager<AuthorizationContext>` | 类型参数固定写 `AuthorizationContext`——这是 `access(...)` 要的类型 |
| `authentication` 参数**这里没用** | 因为本规则只看请求头，不看身份。**04 篇会用上它** |
| `getFirst("X-Premium-Token")` | 取值，**取不到返回 null**（不是空串）。所以下面用 `EXPECTED.equals(token)` 而不是 `token.equals(EXPECTED)`——**前者 null 安全** |
| `new AuthorizationDecision(allowed)` | 直接 `new` 接口的实现。返回类型写接口 `AuthorizationResult`，构造时用具体类 |

**那个 null 安全的写法值得单独说**：`"let-me-in".equals(token)` 在 `token` 为 null 时返回 `false`（安全）；而 `token.equals("let-me-in")` 会抛 `NullPointerException`（**500 错误，而不是 403**）。

**这是写鉴权代码的高频 bug**——因为**攻击者最容易做的事就是"不带你期望的那个头"**。判空必须默认安全。

### 2.3 挂上去

```java
.authorizeExchange(ex -> ex
        .pathMatchers("/pub/**").permitAll()
        // ★ 用 access() 挂自定义管理器
        .pathMatchers("/api/premium/**").access(new PremiumTokenManager())
        .pathMatchers("/admin/**").hasRole("ADMIN")
        .anyExchange().denyAll())
```

**注意 `access(...)` 的位置**——它和其他规则**在同一个规则表里**，同样遵守"**先匹配先赢**"的规则（02 篇 §3.1）。

**这正是 `access()` 的价值**：自定义逻辑不用另起一套机制，**跟你其他的规则并列写在一起**，一眼看清整个系统的授权全貌。

### 2.4 实验

**控制器**（`src/main/java/test/test26/controller/PremiumController.java`）：

```java
package test.test26.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
public class PremiumController {

    @GetMapping("/api/premium/data")
    public Mono<String> data() {
        return Mono.just("premium-data");
    }
}
```

**测试**（`src/test/java/test/test26/test/Test04.java`）：

```java
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test04 {

    private final WebTestClient client;

    public Test04(@Value("${local.server.port}") int port) {
        this.client = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .build();
    }

    private void show(String label, WebTestClient.ResponseSpec spec) {
        spec.expectBody(String.class).consumeWith(res -> {
            System.out.println(label);
            System.out.println("  状态码 = " + res.getStatus().value());
            System.out.println("  响应体 = " + res.getResponseBody());
        });
    }

    @Test
    void test01() {
        // ★ 不带任何头 —— getFirst 返回 null，EXPECTED.equals(null) = false → 拒绝
        show("GET /api/premium/data（不带头）",
                client.get().uri("/api/premium/data").exchange());
    }

    @Test
    void test02() {
        show("GET /api/premium/data（头值正确）",
                client.get().uri("/api/premium/data")
                        .header("X-Premium-Token", "let-me-in")
                        .exchange());
    }

    @Test
    void test03() {
        show("GET /api/premium/data（头值错误）",
                client.get().uri("/api/premium/data")
                        .header("X-Premium-Token", "wrong")
                        .exchange());
    }
}
```

**跑这三个，你会看到**（**实测**）：

| 实验 | 请求 | 实测状态码 | 实测响应体 |
|------|------|-----------|-----------|
| `test01` | 不带头 | **401** | `{"code":"UNAUTHENTICATED","message":"请先登录"}` |
| `test02` | 头值 `let-me-in` | **200** | `premium-data` |
| `test03` | 头值 `wrong` | **401** | `{"code":"UNAUTHENTICATED","message":"请先登录"}` |

**注意 `test01` / `test03` 是 401，不是 403**——这里有个**反直觉**的地方，必须讲清：

**`AuthorizationDecision(false)` 到底走 401 还是 403，取决于"请求有没有被认证过"，而不是"你返回了 false"。**

| 请求状态 | 管理器返回 false | 结果 |
|---------|----------------|------|
| **未认证**（没带凭证） | false | **401**——框架看"你根本没登录"，走认证入口点 |
| **已认证**（带了合法凭证，但规则不过） | false | **403**——框架看"我知道你是谁"，走拒绝处理器 |

**所以 `access()` 的返回值只有"过 / 不过"两态，走 401 还是 403 由框架根据认证状态决定。**

**那 §1.4 说的"先判 authentication 是否为空"还有什么意义？**

意义在于**语义和效率**，不在于状态码：

- **语义**：未认证的请求，你**明确知道**该拒绝，不需要再读 header、查库
- **效率**：省掉后续所有检查（可能包括昂贵的 IO）

**这一点在 §3.2 的 `test07` 里补上了实证**——打 `/api/mixed/data` **不带任何身份**，得到 **401**；而带 `zhangsan` 身份、只是缺 token，得到的是 **403**。

**两行状态码就是上面那张表的实证**——**同一个失败的管理器（同一段 `access()` 代码），因为认证状态不同，给出了不同的状态码**。

> **一问自查**：`"let-me-in".equals(token)` 写成 `token.equals("let-me-in")` 会怎样？（答不上 → 回看 §2.2：token 为 null 时抛 NPE → 500 而不是 403；攻击者不带头就触发）


## 3. 组合条件：`AuthorizationManagers`

### 3.1 问题：多个条件怎么办

真实需求往往是**组合**的：

> "要访问这个接口，必须 **① 是 ADMIN** **或** **② 带着有效的 premium token**"

**"或"和"且"是两种完全不同的组合语义**——**先看清它们的差别，再选实现方式**：

先看 anyOf（或）——任一条通过即放行，其余条件短路：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph OR["anyOf（或）"]
        O1["条件一"] --> OD{"任意一个<br/>判 true？"}
        O2["条件二"] --> OD
        OD -->|"是"| OOK["✅ 放行<br/>（其余条件不再执行）"]
        OD -->|"都 false"| ONO["❌ 拒绝"]
    end
    style OOK fill:#c8e6c9
    style ONO fill:#ffcdd2
```

再看 allOf（且）——全部通过才放行，一个 false 即拒绝：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph AND["allOf（且）"]
        A1["条件一"] --> AD{"全部都<br/>判 true？"}
        A2["条件二"] --> AD
        AD -->|"都是"| AOK["✅ 放行"]
        AD -->|"有一个 false"| ANO["❌ 拒绝"]
    end
    style AOK fill:#c8e6c9
    style ANO fill:#ffcdd2
```

两图对照记忆：anyOf 图省钱（命中即短路），allOf 图安全（一票否决）——鉴权表达式里 `or`/`and` 的求值语义就是这两张图。

**两者的关键差别**：

| | `anyOf`（或） | `allOf`（且） |
|---|---|---|
| 放行条件 | **任意一个**通过 | **全部**通过 |
| 短路方向 | **第一个通过就停**（后面的不执行） | **第一个失败就停** |
| 语义类比 | "有任一把钥匙就能开门" | "每道锁都要开" |

**"短路方向"这一行很重要**——**它决定了你的判断函数会被执行几次**。

**在 `anyOf` 里**：**第一个通过之后，后面的条件根本不会执行**。**这意味着**：如果你把"便宜的条件"放在前面，**能省掉后面的昂贵检查**（查库、调远程）。

**在 `allOf` 里**：**第一个失败就停**——**同理，便宜的、最容易失败的条件放前面最省**。

**这就是"排序即优化"**——**和 02 篇 §3 的"规则顺序即优先级"是同一个思路的两种应用**。

你可以自己在 `authorize` 里写 `||`，但框架提供了现成的组合器（`javap` 实证，`spring-security-core-7.1.0.jar`）：

```text
public final class AuthorizationManagers {
    static <T> AuthorizationManager<T> anyOf(AuthorizationManager<T>...);
    static <T> AuthorizationManager<T> anyOf(AuthorizationDecision, AuthorizationManager<T>...);
    static <T> AuthorizationManager<T> allOf(AuthorizationManager<T>...);
    static <T> AuthorizationManager<T> allOf(AuthorizationDecision, AuthorizationManager<T>...);
    static <T> AuthorizationManager<T> not(AuthorizationManager<T>);
}
```

**注意**：这些是 **`AuthorizationManager`（同步版）**，不是 `ReactiveAuthorizationManager`。**在 WebFlux 的 `access(...)` 里不能直接用**——因为 `access` 要 `ReactiveAuthorizationManager<AuthorizationContext>`。

**那 WebFlux 里怎么组合？** 自己写（这是 WebFlux 下最实际的做法）：

**文件路径**：`src/main/java/test/test26/security/AnyOfManager.java`

```java
package test.test26.security;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.authorization.ReactiveAuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.server.authorization.AuthorizationContext;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 把多个管理器用"或"组合起来 —— WebFlux 版（AuthorizeManagers 只有同步版，用不了）。
 *
 * ★ 语义：任意一个判 true 即通过（短路——后面的不再执行）。
 */
public class AnyOfManager implements ReactiveAuthorizationManager<AuthorizationContext> {

    private final List<ReactiveAuthorizationManager<AuthorizationContext>> delegates;

    @SafeVarargs
    public AnyOfManager(ReactiveAuthorizationManager<AuthorizationContext>... delegates) {
        this.delegates = List.of(delegates);
    }

    @Override
    public Mono<AuthorizationResult> authorize(Mono<Authentication> authentication,
                                               AuthorizationContext context) {
        // ★ 关键：把 authentication 缓存下来 —— Mono 是"冷"的，直接给多个 delegate 会重复执行
        Mono<Authentication> cached = authentication.cache();

        // ★ 注意：直接把 cached 逐个传下去就行，不需要先把值取出来再包回去
        //   （实测教训：之前写成 Mono.fromSupplier(() -> cached).flatMap(...) 会多一层嵌套，
        //     类型对不上 —— 保持"参数就是 Mono<Authentication>"这个形态最省事）
        return tryEach(cached, context, 0);
    }

    private Mono<AuthorizationResult> tryEach(Mono<Authentication> auth,
                                              AuthorizationContext context,
                                              int index) {
        if (index >= delegates.size()) {
            // ★ 全部试完都不通过 → 判拒绝
            return Mono.just(new AuthorizationDecision(false));
        }
        // ★ 短路语义：第一个判 true 的直接返回，后面的管理器根本不会执行
        return delegates.get(index).authorize(auth, context)
                .flatMap(result -> result.isGranted()
                        ? Mono.just(result)
                        : tryEach(auth, context, index + 1));
    }
}
```

**这段里有两个 WebFlux 特有的坑**，必须讲：

**坑一：`Mono` 是"冷"的——直接传给多个 delegate 会重复执行**

Reactor 的 `Mono` 是**声明式**的：**每次订阅都会重新执行一遍上游**。如果你把同一个 `Mono<Authentication>` 传给 3 个 delegate，**上游会被订阅 3 次**（在这里就是"查 3 次身份"）。

**解药是 `.cache()`**——把结果缓存下来，**后续订阅直接拿缓存值，不重新执行**。

> 这个规律在 WebFlux 里**普遍成立**：**任何要"用多次"的 `Mono`/`Flux`，先 `.cache()`**。这是 CLAUDE.md WebFlux 铁律的延伸。

**坑二：`authorize` 的参数是 `Mono<Authentication>` 而不是 `Authentication`**

因为**认证可能是异步的**（要查库、要调远程）。所以不能直接 `.get()` 出来用——**必须保持在响应式链上**，用 `flatMap` 串联。

**在链上凭空造一个 `Mono.just(x)` 是合法的**（`Mono.just(current)`）——前提是**这个值已经在链上拿到过了**。

### 3.2 挂上去并实验

```java
.pathMatchers("/api/mixed/**").access(new AnyOfManager(
        // ★ 泛型必须显式写成 AuthorizationResult —— 见下方"坑三"
        (ReactiveAuthorizationManager<AuthorizationContext>) (auth, ctx) ->
                auth.<AuthorizationResult>map(a -> new AuthorizationDecision(
                                a.getAuthorities().stream()
                                        .anyMatch(g -> "ROLE_ADMIN".equals(g.getAuthority()))))
                        .defaultIfEmpty(new AuthorizationDecision(false)),
        // 条件二：带对 premium token
        new PremiumTokenManager()))
```

**这个 lambda 里有两个地方必须解释**：

**一、`auth.<AuthorizationResult>map(...)` 的类型见证**

`Mono<AuthorizationDecision>` **不能**赋值给 `Mono<AuthorizationResult>`（Java 泛型是**不变的**，不是协变）。所以要**显式指定** `map` 的返回类型为 `AuthorizationResult`——这种写法叫"**类型见证**"（type witness）。

**症状**：不写的话编译报"无法转换 `Mono<AuthorizationDecision>` 到 `Mono<AuthorizationResult>`"。**这个报错信息看着眼熟吧**——它就是 §1.1 那个"网上传的旧写法"变异出来的同类问题。

**二、`.defaultIfEmpty(new AuthorizationDecision(false))` 不能少**

`auth` 在**未认证**时是空 `Mono`。如果不给默认值：

- `map(...)` 什么都不做（`Mono` 保持为空）
- `flatMap` **不执行**（没有值可发射）
- 结果：**整条链静默地什么都没返回**

**症状**：接口**挂住不返回**（或者超时 500），**而不是**干脆地拒绝。这类"静默中断"是 Reactor 里最难查的 bug 之一。

**规律**：**凡是 `Mono` 可能为空的链，都要想清楚"空了怎么办"**——要么 `defaultIfEmpty`，要么 `switchIfEmpty`。

**三、`(ReactiveAuthorizationManager<AuthorizationContext>)` 这个强制转型**

`AnyOfManager` 的构造器是**可变参数**，且泛型是 `ReactiveAuthorizationManager<AuthorizationContext>...`。直接传 lambda 时，**Java 的类型推断推不出 lambda 的目标类型**（因为还要和 `PremiumTokenManager` 一起匹配 varargs）。

**两种解法**（都实测可用）：

```java
// 解法 A：给 lambda 加显式转型（上面用的）
(ReactiveAuthorizationManager<AuthorizationContext>) (auth, ctx) -> ...

// 解法 B：把第一个条件也写成一个类（更清晰，推荐生产用）
new AnyOfManager(new AdminRoleManager(), new PremiumTokenManager())
```

**解法 B 更好**——因为**可复用的命名类比内联 lambda 更好测、更好读**。内联 lambda 适合"只用一次且逻辑极简"的场景。

**测试**（**追加到同一个 `Test04` 类里**——本系列每篇一个测试类，`test01`…`test0N` 全在里面）：

```java
@Test
void test04() {
    show("GET /api/mixed/data（admin 身份，无 token）",
            client.get().uri("/api/mixed/data")
                    .header("Authorization", basic("admin", "pwd"))
                    .exchange());
}

@Test
void test05() {
    show("GET /api/mixed/data（zhangsan 身份 + 正确 token）",
            client.get().uri("/api/mixed/data")
                    .header("Authorization", basic("zhangsan", "pwd"))
                    .header("X-Premium-Token", "let-me-in")
                    .exchange());
}

@Test
void test06() {
    show("GET /api/mixed/data（zhangsan 身份，无 token）",
            client.get().uri("/api/mixed/data")
                    .header("Authorization", basic("zhangsan", "pwd"))
                    .exchange());
}

@Test
void test07() {
    // ★ 对照：完全不带身份 —— 同样是"两条件都不满足"，但走的是认证入口点
    show("GET /api/mixed/data（无身份，无 token）",
            client.get().uri("/api/mixed/data").exchange());
}
```

**跑这三个，你会看到**（**实测**）：

| 实验 | 凭证 | 实测状态码 | 实测响应体 | 为什么 |
|------|------|-----------|-----------|--------|
| `test04` | admin 身份，无 token | **200** | `mixed-data` | 条件一（ADMIN）命中 |
| `test05` | zhangsan + 正确 token | **200** | `mixed-data` | 条件二命中 |
| `test06` | zhangsan，无 token | **403** | `{"code":"FORBIDDEN",...}` | 已认证但两条件都不满足 |
| `test07` | 无身份，无 token | **401** | `{"code":"UNAUTHENTICATED",...}` | 未认证（走认证入口点） |

**这组实验证明"或"的语义**：**两条路任走通一条就行**。`test04` 没有 token 但过了，`test05` 不是 admin 但过了。

**注意 `test06` 与 `test07` 的对照**——**同样是"两条件都不满足"，因为认证状态不同，一个 403 一个 401**。这就是 §2.4 那张表的又一次实证。

**`test04`–`test07` 这四个方法，就是把这张表原样跑了一遍**——你不用另外起服务、另外敲 curl，**点四下绿三角，控制台会逐行打出这四个状态码**。

> **为什么本系列不用 `curl`？** 因为 `WebTestClient` 走的**就是真实的过滤器链**（`RANDOM_PORT` 起真 Netty），状态码是真实的；而 `curl` 需要你手动起服务、手动挡端口冲突。**控制台能一眼看到，就用控制台**——这也是"每步都看到结果"的形态基线。

### 3.3 用 `AuthorizationDecision` 之外的实现携带信息

`AuthorityAuthorizationDecision`（`javap` 实证）能**携带权限列表**：

```text
public class AuthorityAuthorizationDecision extends AuthorizationDecision {
    public AuthorityAuthorizationDecision(boolean, Collection<GrantedAuthority>);
    public Collection<GrantedAuthority> getAuthorities();
}
```

**用途**：当你的拒绝需要说明"**需要哪些权限**"时（比如给客户端一个提示、或者给审计日志记细节）。

**什么时候值得用？** 当**拒绝的原因需要被下游消费**时。如果只是"拒了就拒了"（返回 403 完事），用 `AuthorizationDecision` 就够了——**别为了"显得专业"而多传数据**。


## 4. 一个必须知道的边界：`access()` 不该做什么

### 4.1 先分清：两个 manager，一个管"你是谁"，一个管"你能不能进"

**在讲"不该做什么"之前，必须先纠正一个极容易形成的错误印象。**

读完本篇 §1-§3，再看 §4 的标题「`access()` 不该做什么」，很容易顺手推出这么一条：

> "manager 不做业务判断 → 那它大概只负责校验 token 吧？"

**这条推论是反的。** 问题出在——**"manager" 在这套体系里有两个，名字像、职责完全不同**：

| | 认证管理器 | **授权管理器（本篇主角）** |
|---|---|---|
| 接口 | `ReactiveAuthenticationManager` | **`ReactiveAuthorizationManager`** |
| 回答的问题 | **"你是谁？"**——凭证是真的吗 | **"你能不能进这个门？"** |
| 核心方法的入参 | **凭证**（用户名密码 / token 字符串） | **`Mono<Authentication>`——已经认证完的身份** |
| 碰 token 吗 | **碰**（验签、查 `exp` / `iss` / `aud`） | **不碰** |
| 在哪篇 | **08 篇 §4.4** | **本篇** |

**关键差别在第三行。** 回看 §1.1 那个真实签名：

```text
Mono<AuthorizationResult> authorize(Mono<Authentication> authentication, AuthorizationContext context)
                         ↑ 身份对象，不是凭证
```

**等 `authorize(...)` 被调用时，token 已经被验完、并且被丢掉了**——`Authentication` 里只有"身份 + 权限"，没有原始 token。

#### 那"token 过期"的异常，能在授权管理器里处理吗？

**准确答复是：不是"不该"，是"到不了"。**

token 过期属于**认证阶段**的失败——它在认证管理器那里就已经结束（401），**请求根本不会继续走到授权环节，`authorize(...)` 一行都不会执行**。

完整的失败路径（源码实证，`spring-security-oauth2-jose-7.1.0` / `spring-security-oauth2-resource-server-7.1.0`）：

```mermaid
sequenceDiagram
    participant C as 客户端
    participant F as AuthenticationWebFilter
    participant D as NimbusReactiveJwtDecoder
    participant V as JwtTimestampValidator
    participant M as JwtReactiveAuthenticationManager
    participant E as BearerTokenServerAuthenticationEntryPoint

    C->>F: GET /api/me（Bearer 一个过期的 token）
    Note over F: ① 认证阶段
    F->>D: decode(token)
    D->>V: validate(jwt)
    V-->>D: failure(Jwt expired at ...)
    D-->>M: JwtValidationException
    M-->>F: InvalidBearerTokenException
    Note over F: ② 仍是认证阶段的失败
    F->>E: onAuthenticationFailure(...)
    E-->>C: 401 + WWW-Authenticate: Bearer error=invalid_token
    Note over F: ③ 链在此终止 —— 授权环节不执行
```

**所以对"token 过期"这件事，授权管理器是"旁观者"，不是"处理者"。**

> **真要在 token 过期时自定义响应**——换错误码、加提示、区分"过期"和"签名错"——**落点在认证侧，不在授权侧**：校验器链见 [04 篇 §4](04-凭证：JWT从哪来、怎么验.md)，认证入口点见 [08 篇 §5.4](08-安全上下文与自定义认证.md)。

#### 那"它不做业务判断"到底是什么意思？

**是"别把业务规则塞进来"，不是"它什么判断都不做"。**

判"这个身份能不能进这个门"，**就是它的全部工作**——这是访问控制判断，属于它；"这个订单属不属于这个用户"是业务规则，不属于它。

**还有一处容易走偏**：授权管理器**确实能读到 `Authorization` 头**——`context.getExchange()` 给你整个请求，header 随便读。**但"读得到"不等于"该管"**。把能做的和不该做的并排看：

| 它能做（访问控制范围） | 它不该做 |
|---|---|
| 读已认证身份（`authentication` 参数） | ❌ 从 header 里捞 token 自己解析、自己验签、自己判过期——**那是在授权环节重做一遍认证**，职责错位，还得自己写 401 |
| 读请求头 / 参数 / IP / attribute 做判断 | ❌ 判"这个订单属不属于这个用户"——**业务规则**，该在 service 层（§4.2 展开） |
| 查权限缓存、查租户配置（响应式） | ❌ 阻塞调用（§4.3 展开） |
| 调外部鉴权服务（`WebClient`） | ❌ 缓存长期状态而不定失效策略（§4.4 展开） |

**一句话**：

> **认证管理器回答"你是谁"，授权管理器回答"你能不能进这个门"。token 是前者的材料，不是后者的。**

**还有一件相关的事**：如果你想把授权期间解析出的信息**留给下游**（或者只是记日志），**别用 `ThreadLocal`**——§4.5 讲清了为什么它在 WebFlux 里根本不成立。

### 4.2 它不该做"业务判断"

**反例**：

```java
// ⚠️ 别这么写
public Mono<AuthorizationResult> authorize(Mono<Authentication> auth, AuthorizationContext ctx) {
    String orderId = ctx.getExchange().getRequest().getQueryParams().getFirst("orderId");
    // 查数据库确认这个订单存不存在、属不属于当前用户……
    return orderRepository.findById(orderId)
            .map(order -> new AuthorizationDecision(order.getUserId().equals(currentUserId)));
}
```

**为什么不该？** 三个理由：

| 问题 | 说明 |
|------|------|
| **职责错位** | 这是"**业务规则**"（这个订单归谁），不是"**访问控制**"（你能不能调这个接口）。业务规则该在 service 层，因为它还要被"非 HTTP 入口"（定时任务、消息消费）复用 |
| **可能被绕过** | 你在这里拦了 HTTP，但**同一个 service 方法可能从别的路径被调用**（内部任务、其他 controller）。**授权在入口做、业务规则在服务层做**——两层都要有 |
| **让规则表难读** | `authorizeExchange` 这张表的价值是"**一眼看清谁进哪个门**"。如果每条规则背后都藏着一段查库逻辑，这张表就没法读了 |

**判据一句话**：**`access()` 管"这个请求能不能进来"，不管"这个业务操作对不对"。**

### 4.3 它不该做异步阻塞操作

`authorize` 返回 `Mono`，说明**它支持异步**。但**在 EventLoop 上阻塞是禁止的**（CLAUDE.md WebFlux 铁律）。

```java
// ⚠️ 绝对禁止：在 EventLoop 上阻塞
public Mono<AuthorizationResult> authorize(...) {
    String result = blockingHttpClient.call();     // ← 卡住 EventLoop
    return Mono.just(new AuthorizationDecision(result.equals("ok")));
}
```

**正确做法**：用**响应式客户端**（`WebClient`），保持在链上：

```java
return webClient.get().uri("/verify")
        .retrieve().bodyToMono(String.class)
        .map(r -> new AuthorizationDecision("ok".equals(r)))
        // ★ 出错时的降级：查不通 = 拒绝（fail-closed，不是 fail-open）
        .onErrorReturn(new AuthorizationDecision(false));
```

**注意那个 `onErrorReturn`**——**这是安全代码的关键纪律**：

> **鉴权依赖的外部服务出问题时，默认必须是"拒绝"，不是"放行"。**

**"放行"（fail-open）的后果**：你的鉴权服务一挂，**整个系统变成不设防**。攻击者只要打挂你的鉴权服务，就能畅通无阻。**这叫"通过制造故障来绕过鉴权"**，是真实存在的攻击手法。

**对比一下 00 篇的 Boot 默认行为**——**框架的 `denyAll` 兜底就是同一个道理**：不确定的时候，选拒绝。

### 4.4 它不该缓存过久的状态

如果你在管理器里缓存了授权决策（为了性能），要想清**失效策略**：

| 缓存什么 | 风险 | 建议 |
|---------|------|------|
| 用户的角色列表 | 用户被降权后，缓存期内**仍是旧权限** | TTL 短（秒级），或事件驱动失效 |
| 某个 token 的校验结果 | token 被吊销后仍可用 | **别缓存**（或者用很短的 TTL） |
| 租户配置 | 配置改了不生效 | TTL + 手动刷新入口 |

**判据**：**"这个数据变了之后，多久不变才安全？"**——答不出来就别缓存。

> **一问自查**：鉴权依赖的外部服务挂了，你的管理器该返回 true 还是 false？为什么？（答不上 → 回看 §4.3：必须 fail-closed 返回 false，否则打挂鉴权服务就等于绕过鉴权）

### 4.5 不该用 ThreadLocal——以及在管理器里"把信息交出去"的正确姿势

**这一节回答一个很自然的诉求**：授权时解析出了身份 / 权限 / 租户，想**记下来给后面的业务代码用**（或者仅仅想记日志）——**能不能用 `ThreadLocal`？**

**不能。而且这不是"不推荐"，是在 WebFlux 里根本不成立。**

#### 为什么 ThreadLocal 在 WebFlux 里不能用

**两个独立的原因，任何一个都足以否决它**（实测，`reactor-core-3.8.6`）：

```text
===== ThreadLocal 在 WebFlux 里跨线程 =====
   [调用方线程]           读到 = tenant-A
   [boundedElastic 线程]  读到 = null        ← 线程一换就空了
   [parallel 线程]        读到 = null
```

**原因一：一个请求会在多个线程上执行。** Reactor 链上可以随时切调度器（`publishOn` / `subscribeOn`），框架内部也会切。**线程一变，`ThreadLocal` 就是空的**——你存的信息凭空消失，**不报错、不打警告**（又是一种静默失败）。

**原因二（更危险）：一个线程会被多个请求复用。** Netty 的 EventLoop 线程池是**共享**的——同一个线程先处理请求 A、再处理请求 B：

```text
   [请求A] 设值 = 请求A的租户
   [请求B] 同一个线程上读到 = 请求A的租户   ← A 的租户被 B 看到了
```

**这不是"数据丢失"，是"数据串号"**——在安全场景里，**串号 = 越权**（B 拿着 A 的租户身份去查数据）。这比丢数据严重得多。

> **这就是"WebFlux 里不能用 `ThreadLocal` 传请求上下文"这条纪律的由来。** 底层机制（Reactor Context 为什么能做到、它和 `ThreadLocal` 的本质差别）在 [08 篇 §3.3](08-安全上下文与自定义认证.md) 有完整推导。

#### 那改用 Reactor Context 就一定能传下去吗？——分情况

**Reactor Context 是正确答案，但它有个方向性：只向"订阅链的上游"传播。**

**在过滤器里写，能传给整个后续链**——这正是框架自己的做法（`AuthenticationWebFilter` 就是这样把 `SecurityContext` 交给 controller 的）：

```text
===== 在 Filter 里 contextWrite =====
   [chain.filter]         读到 tenantId = tenant-A        ✅ 传到了
```

**但在授权管理器里写，传不出去**——实测：

```text
===== 在授权管理器内部 contextWrite，后面的 chain.filter 读得到吗 =====
   [manager 内部]         读到 tenantId = 写在 manager 里   ← 自己读得到
   [chain.filter]         读到 tenantId = <无>             ← 外面读不到
```

**为什么？** 看 `AuthorizationWebFilter` 的真实结构（源码实证）：

```java
return ReactiveSecurityContextHolder.getContext()
        .filter((c) -> c.getAuthentication() != null)
        .mapNotNull(SecurityContext::getAuthentication)
        .as((authentication) -> this.authorizationManager.verify(authentication, exchange))
        .switchIfEmpty(chain.filter(exchange));     // ★ 关键在这一行
```

**`chain.filter(exchange)` 是 `verify(...)` 的"兄弟分支"，不是它的上游**——`switchIfEmpty` 只在**前者没有发射值时**才去订阅后者。两个分支的 Context 各自独立，**你在管理器里写的那个，到不了另一个分支**。

**顺带一个源码事实**：`AuthorizationWebFilter` 自己**不做任何 `contextWrite`**——它只负责"问一句 `authorize`，过了就放行"。向下的 Context 广播，框架放在了 `AuthenticationWebFilter` 那一层（认证成功时写入 `SecurityContext`）。**"做决策的那层"和"往下传播的那层"是分开的。**

#### 那"把授权期间的信息交给下游"该怎么做

**先分清你要的是"记录"还是"传递"**——**这两个诉求的答案完全不同**：

| 诉求 | 正确做法 |
|------|---------|
| **记录**（日志 / 审计） | ✅ **直接打结构化日志**（`doOnNext` 里 log）——这不需要"传给谁"，字段设计见 [09 篇](09-安全审计与攻击面.md) |
| **传递**给下游业务代码 | ⚠️ **别在授权管理器里传**——下游需要什么，让它**从已有的源头读**：身份用 `ReactiveSecurityContextHolder.getContext()`，请求头 / 参数用 `exchange` |
| **确实要在链上放东西给下游** | ⚠️ **落点是自定义 `WebFilter`**（[01 篇](01-过滤器链：请求进来之后发生了什么.md)）——只有过滤器能"包住" `chain.filter(exchange)`，才有资格向下传播 Context |

#### 那我在 filter 里用 ThreadLocal 呢？——落点对了，工具还是错的

**一个很自然的想法**："落点既然在过滤器，那我在过滤器里 `ThreadLocal.set(...)` 不就行了？"

**落点你选对了，工具还得换。** 实测——同一条链，只改"有没有线程切换"：

```text
===== A：ThreadLocal + 链路不切线程 =====
   [下游] 读到 = tenant-A           ← 看着能用……
===== B：ThreadLocal + 下游经过一次调度切换 =====
   [下游] 读到 = null               ← 一换线程就没了
===== C：Reactor Context + 同样的调度切换 =====
   [下游] 读到 = tenant-A           ← 跨线程依然是这个值
```

**A 那一行是最危险的**：它让开发和测试环境**全部通过**，于是你以为"能用"。而生产环境**必然**有线程切换（异步 IO、`publishOn`、`boundedElastic`）——到那时就是**丢**（静默失败）或**串**（越权）。

**正确写法**（形态示意；自定义过滤器的完整写法在 [01 篇](01-过滤器链：请求进来之后发生了什么.md)）——**框架自己也是这么做的**，`AuthenticationWebFilter` 认证成功时用的是 `contextWrite`，不是 `ThreadLocal.set`：

```java
return chain.filter(exchange)
        .contextWrite(Context.of("tenantId", tenantId));   // ★ 不是 ThreadLocal.set(...)
```

**下游读**：

```java
Mono.deferContextual(ctx -> {
    String tenantId = ctx.get("tenantId");
    // ...
});
```

**注意 Context 只能"在链上"读**——**不能像 `ThreadLocal` 那样写个 static `get()` 在任意位置取**。"static 门面"在 WebFlux 里**存在**（框架自己的 `ReactiveSecurityContextHolder.getContext()` 就是），**但它的返回值必须是 `Mono`，不是值**——完整依据、以及"业务方法该怎么改"见 [08 篇 §3.3](08-安全上下文与自定义认证.md)。

**判据**：

> **落点决定"能不能传下去"，工具决定"传的过程会不会丢 / 串"——两个都得对。**
> **凡是往下传请求上下文，一律 Reactor Context，没有例外。**

**判据一句话**：

> **授权管理器有"读取权"，没有"广播权"。** 它能看到整个请求，但它不是能把值传给下游的那一环。

**所以回到你最初的想法**：在授权管理器里用 `ThreadLocal` 存解析结果——**三层都不成立**：① `ThreadLocal` 本身在 WebFlux 里就会丢 / 串号；② 换成 Reactor Context 也传不出去（它不在传播路径上）；③ 真想留给下游，正确落点在过滤器或"下游自己读"。

> **一问自查**：为什么"在授权管理器里 `contextWrite` 一个值，让后面的 controller 读到"做不到？那"把信息传给下游"的正确落点在哪？（答不上 → 回看 §4.5：`chain.filter` 是 `verify` 的**兄弟分支**不是上游，Context 传不到；落点是自定义 `WebFilter`）

### 4.6 深水：鉴权管理器的异常语义——三种"失败"，三个下场

§4.3 讲了外部依赖挂掉时 `onErrorReturn(new AuthorizationDecision(false))` 的 fail-closed。但"管理器里出事"不止一种形态——**三类失败，HTTP 层给三个完全不同的下场**。先给实测（/tmp 真实 HTTP，三个路径分别挂"正常判不通过 / 抛一般异常 / 抛 `AuthorizationServiceException`"的管理器，同一账号与匿名各打一遍）：

| 实验 | 管理器行为 | zhangsan（已认证） | 匿名 |
|------|-----------|------------------|------|
| `/ok/denied/ping` | 返回 `AuthorizationDecision(false)` | **403** `Access Denied` | 401 |
| `/fail/npe/ping` | `Mono.error(new IllegalStateException("policy service down"))` | **500**（Boot 错误体） | **500** |
| `/fail/svc/ping` | `Mono.error(new AuthorizationServiceException("authz store unreachable"))` | **403** `Access Denied` | **401** |

中间一行 500 的响应体原文（WebFlux 默认错误体）：

```text
{"timestamp":"2026-10-23T00:46:29.241Z","path":"/fail/npe/ping","status":500,
 "error":"Internal Server Error","requestId":"3f40847b-3"}
```

**为什么是这三个下场？** 分流点在 `ExceptionTranslationWebFilter`（源码实证，spring-security-web-7.1.0）——它**只接一种异常**：

```java
return chain.filter(exchange)
    .onErrorResume(AccessDeniedException.class, (denied) -> ...);   // 其余错误信号一律放行 → 500
```

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    M["管理器 authorize(...)"] --> W{"出的是什么？"}
    W -->|"denied 决策<br/>（verify 默认实现转成<br/>AccessDeniedException）"| E["ExceptionTranslationWebFilter<br/>接住"]
    W -->|"AuthorizationServiceException<br/>（javap 实证：extends<br/>AccessDeniedException）"| E
    W -->|"其他异常 / 错误信号"| N["无人接 → WebFlux 默认错误处理"]
    E --> Q{"已认证？"}
    Q -->|"是"| F403["403"]
    Q -->|"否（含匿名）"| F401["401"]
    N --> F500["500"]
    style F403 fill:#ffe0b2
    style F401 fill:#ffcdd2
    style F500 fill:#ffcdd2
```

**两个结论必须钉死**：

**① 一般异常（NPE、`IllegalStateException`…）→ 500——鉴权 bug 伪装成系统故障。** 排障的人顺着 500 去查"服务是不是挂了"，实际根因是管理器里一行代码的错。**类比：403 是"判决：不许进"，500 是"法庭停电"——对访客都是进不去，对维修工是完全不同的两张工单。**

**② `AuthorizationServiceException` → 403/401——系统故障伪装成"没权限"。** 它的语义是"**授权系统本身没法完成判断**"（`javap` 实证：`org.springframework.security.access.AuthorizationServiceException extends AccessDeniedException`，构造器 `(String)` / `(String, Throwable)`）——但在 7.1.0 的 reactive 链上，它作为 `AccessDeniedException` 的**子类**被 `onErrorResume` 一并接住，照常分流成 403/401。**它是给你自己 catch / 记日志用的语义标记，不是"自动变 500"的开关。** 想要哪个下场都得自己动手：要 fail-closed 拒绝就 `onErrorReturn(false)`（§4.3）；要诚实的 500 就让它继续抛（别在管理器里吞）。

**顺带一个实测发现**：**匿名请求也会进管理器**——`/fail/npe/ping` 匿名打也是 500（错误发生在身份判定之前）。这给 §1.4 的"先判身份再细查"补了个证据：**未认证短路是省掉昂贵 IO 的第一道闸**——顺序反了，连没登录的流量都在打你的下游。

**与 04 篇的分工**：认证阶段的失败统一 401（token 过期/签名错，失败链见 [04 篇 §4.6](04-凭证：JWT从哪来、怎么验.md)）；本节是**授权阶段**的异常语义：403 = 判决，500 = 系统故障。**监控告警按这个口径分诊**：403 走"权限/规则配置"排查（[12 篇 §2.2](12-测试与排错手册.md)），500 走"依赖/代码"排查（12 篇 §2.4 的症状表）——两种失败混进一个告警里，排障方向就乱了。

> **一问自查**：管理器里抛 `AuthorizationServiceException`，已认证用户收到 403 还是 500？为什么？（答不上 → 回看本节结论②：它 extends `AccessDeniedException`，被 `ExceptionTranslationWebFilter` 一并接住——7.1.0 reactive 链上是 403）

### 4.7 深水：每请求一次鉴权查询的放大账

自定义管理器最常见的真实形态是"查一次库 / 查一次 Redis / 调一次远程策略服务"。**这笔账要先算再写**——因为授权环节在**每个请求**的必经之路上。

**先给实测**：一个只在 `authorize` 里自增计数器的管理器，5 次请求前后的读数：

```text
发起前                    invocations=0
5 次 GET /count/ping 之后  invocations=5    ← 5 次请求，5 次进入管理器，默认零缓存
```

**放大效应**（白话：一个入口请求，逼出下游 N 倍的工作量）：

| 账目 | 算法 |
|------|------|
| 管理器调用次数 | 入口 QPS × 每请求命中的管理器数（组合器里每个子判断各算一次；短路能省的见 §3.1） |
| 下游查询量 | 管理器调用次数 × 每次判断的查询数（查库 + 查租户 + 查策略 = 3 倍） |
| 容量预算 | 按**峰值** QPS × 放大系数 × 超时余量预算，不按平均值 |

**类比：每次过马路都打电话问交警**——车流量有多大，交警接线台的话务量就有多大，而且必须按早高峰预算。所以**缓存几乎是必然的**——但缓存判据和失效联动才是深水区（§4.4 的表管"缓存什么"，这里管"怎么失效"）：

1. **TTL 公式**：**撤权生效上界 ≈ 缓存 TTL + 失效传播时间**。合规被问"回收一个权限多久生效"，答案就是这个式子——答不出来，说明缓存策略没想清（§4.4 的判据："这个数据变了之后，多久不变才安全？"）。
2. **事件失效不能完全替代 TTL**：授权变更时发事件删缓存很漂亮，但**事件会丢**（发布方重启、订阅方掉线）——丢了，缓存就永远是旧值。**TTL 是兜底时钟**：事件失效 + TTL 上限，两个都要有。
3. **负缓存陷阱**（把"拒绝"也缓存——下游很贵时很诱人）：用户补了授权，仍被拒，工单标题通常是"权限加了还是 403"。**负缓存的 TTL 要单独收紧。**
4. **缓存键必须含全部判定维度**（身份 + 租户 + 资源类型）——少一维就是串号，**串号 = 越权**（[06 篇 §3.5](06-多租户隔离：tenantId与fail-closed.md) 的 fail-closed 同款纪律）。

> **一问自查**：安全被问"撤掉某人的 ADMIN 后多久生效"，你的缓存方案怎么回答？（答不上 → 回看本节第 1 条：TTL + 失效传播时间——答不出就先补失效策略，再上线缓存）

### 4.8 深水：生产事故反查 ×3——症状 → 根因 → 第一动作

三起高发事故，每起三段：症状（你最先看到什么）→ 根因 → 第一动作（今晚就做什么）。

**事故一：鉴权 bug 伪装成系统故障**

- **症状**：5xx 告警大面积触发，"服务是不是挂了"；但业务代码最近没动过、数据库健康——**500 全集中在几个带 `access()` 规则的路径上**。
- **实测回指**：§4.6 中间一行——管理器里的一般异常**没人接**（`ExceptionTranslationWebFilter` 只接 `AccessDeniedException`），直接落成 WebFlux 默认 500。
- **根因**：管理器依赖的下游（策略服务 / Redis / 配置中心）超时或返回了意外形态，异常类型不是 `AccessDeniedException`——**鉴权问题穿了系统故障的衣服**。
- **第一动作**：按 requestId 捞堆栈定位管理器 → 二选一修法：外部依赖失败要**拒绝**就 `onErrorReturn(false)`（§4.3，fail-closed）；确实要让运维看见"系统故障"就让它继续抛 500——**唯独不许混**：别把"没权限"误报成 500，也别把"下游挂了"静默成 403。监控上给 5xx 按 path 聚合——集中在授权路径的 500，优先怀疑鉴权依赖。

**事故二：deny-by-default 漏网——新端点忘配规则**

- **症状**（两种形态，取决于兜底写了什么）：渗透测试报告"某新端点低权账号可访问"；或者反过来，前端 403 工单暴增——"新接口谁都打不开"。
- **根因**：规则表是**白名单**心智模型，新端点默认不在名单里；"不在名单"被翻译成什么，**完全由兜底那一行决定**：

| 兜底 | 新端点忘配规则的实际形态（实测依据） | 事故类型 |
|------|-----------------------------------|---------|
| `denyAll()` | 403，谁都进不去 | **可用性**事故——上线即发现 |
| `authenticated()` | 静默对**全部登录用户**开放 | **安全**事故——静默 |
| 不写兜底（reactive） | 401/403（[02 篇 §3.5 坑①](02-路径授权：谁可以访问什么.md)：内置拒绝） | 可用性事故，但语义靠框架"碰巧" |
| `permitAll()` | 静默对**全互联网**开放 | 安全事故——最重 |

- **第一动作**：兜底显式写 `denyAll()` 或 `authenticated()`（02 篇 §2.3 对照表）并立一条团队纪律：**规则先于端点合入**；上线冒烟带越权矩阵（[12 篇 §3.2](12-测试与排错手册.md) 的写法、09 篇 §2.8 面②的双账号互探）——"忘配规则"只能靠测试兜住，靠不了自觉。

**事故三：方法级与路径级双层规则互相打架**

- **症状**：开发者拿着 403 截图来问"这个接口明明 `permitAll` 了，为什么 zhangsan 进不去"；或者更隐蔽——**admin 被自己的方法注解挡在门外**，而路径规则明明写着他能进。
- **实测**（路径级规则 + `@PreAuthorize` 双层并存，`@EnableReactiveMethodSecurity` 开启，`javap` 实证存在于 config jar；boss = 只有 ROLE_ADMIN）：

```text
GET /dual/path-permit/ping   路径 permitAll + 方法 @PreAuthorize("hasRole('ADMIN')")
   zhangsan -> 403   ← "permitAll 了怎么还 403"：方法层拒的
   boss     -> 200
GET /dual/path-admin/ping    路径 hasRole('ADMIN') + 方法 @PreAuthorize("hasRole('USER')")
   boss     -> 403   ← 路径层放行的"ADMIN"，被方法层的 USER 要求否决！
   admin    -> 200   （admin 同时有 ROLE_USER+ROLE_ADMIN——两道门都过才放行）
```

- **根因**：双层规则是 **AND 语义**——两道门都要过，**取更严者，永不放宽**。"谁宽听谁"是直觉，不是事实。更刁的形态是第三行：路径层要 ADMIN、方法层要 USER，**两个条件各自合理，交集却可能为空**（只授 ADMIN 的人永远进不去）——这类"规则各自都对、合起来没人能用"的故障，单看任何一层都正常，只有逐端点盘双层矩阵才现形。
- **第一动作**：列出双层矩阵（端点 × 路径规则 × 方法注解），逐行问"两道门的交集是谁"；判据一句话——**双层取严，想放宽必须两层同改**。路径级管不到方法内部，所以第二层不是冗余——分工判据见 [07 篇 §1.2](07-方法级安全：@PreAuthorize与表达式.md)。

> **一问自查**：三起事故的共同点是什么？（答不上 → 回看三段根因：**都是"每个组件按自己写的规则正确工作，组合起来的行为没人验证"**——异常分流、兜底语义、双层叠加，全是组合规则）


## 5. 我们走到了哪

### 5.1 知识点清单

| 概念 | 一句话 | 在哪验证 |
|------|--------|---------|
| **真实签名** | `Mono<AuthorizationResult> authorize(Mono<Authentication>, T)`——**不是 `check`** | §1.1 |
| **`AuthorizationResult` 抽象** | 接口，`AuthorizationDecision` 是最常用实现 | §1.2 |
| **`AuthorizationContext`** | `getExchange()`（整个请求）+ `getVariables()`（路径变量） | §1.3 |
| **判断顺序** | 先判身份是否为空（最便宜）→ 再判权限 → 最后读 exchange | §1.4 |
| **`access()` 的价值** | 自定义逻辑与预设规则**并列在一张表里**，全局可读 | §2.1 / §2.3 |
| **null 安全写法** | 常量在前：`"x".equals(v)`，**不能** `v.equals("x")` | §2.2 |
| **`AuthorizationDecision(false)` 走 401 还是 403** | **由"是否已认证"决定，不由返回值决定** | §2.4 实测表 |
| **泛型不变性** | `Mono<AuthorizationDecision>` ≠ `Mono<AuthorizationResult>`，要写类型见证 `auth.<AuthorizationResult>map(...)` | §3.2 坑一 |
| **`defaultIfEmpty` 不能少** | `Mono` 为空会让整条链静默中断（不报错、不返回） | §3.2 坑二 |
| **varargs + lambda 要显式转型** | 或改用命名类（推荐） | §3.2 坑三 |
| **`AuthorizationManagers`** | `anyOf`/`allOf`/`not`——**只有同步版，WebFlux 用不了** | §3.1 |
| **`Mono` 是冷的** | 要复用必须先 `.cache()`，否则上游重复执行 | §3.1 |
| **两个 manager 的分工** | 认证管"你是谁"，授权管"你能不能进"；**授权管理器拿不到 token** | §4.1 |
| **不该做业务判断** | `access()` 管"能不能进来"，不管"业务对不对" | §4.2 |
| **不该阻塞** | 用 `WebClient`；**外部服务挂了必须 fail-closed** | §4.3 |
| **`ThreadLocal` 不可用** | 跨线程丢 + 同线程**串号**（串号 = 越权），改用 Reactor Context | §4.5 |
| **Context 有传播方向** | 授权管理器里的 `contextWrite` **传不到** `chain.filter`（两者是兄弟分支） | §4.5 |
| **filter 里也不能用 `ThreadLocal`** | 不切线程时"看着能用"，一有调度切换就丢；跨线程一律用 Reactor Context | §4.5 |
| **异常三岔** | denied 决策→403/401；一般异常→**500**；`AuthorizationServiceException`→**403/401 伪装** | §4.6 实测表 |
| **匿名也进管理器** | 未认证请求同样触发 `authorize`——先判身份是省 IO 的第一闸 | §4.6 |
| **放大账与 TTL 公式** | 撤权生效上界 ≈ 缓存 TTL + 失效传播时间；事件失效 + TTL 兜底缺一不可 | §4.7 |
| **双层规则 = AND** | 两道门都要过，取更严者永不放宽；交集可能为空 | §4.8 事故三 |

### 5.2 合上书自测

1. `ReactiveAuthorizationManager` 的方法名和返回类型是什么？网上写 `check` + `Mono<AuthorizationDecision>` 为什么会编译不过？（§1.1）
2. 为什么 `"expected".equals(value)` 比 `value.equals("expected")` 安全？后者在什么场景下出事？（§2.2）
3. `AuthorizationDecision(false)` 返回 403 还是 401？由什么决定？（§2.4 实测表）
4. 为什么把同一个 `Mono` 传给多个管理器会有问题？`.cache()` 解决的是什么？（§3.1）
5. 你的鉴权逻辑要调一个外部服务，服务超时了——该放行还是拒绝？这个原则叫什么？（§4.3）
6. `Mono<AuthorizationDecision>` 为什么不能直接当 `Mono<AuthorizationResult>` 用？（§3.2 坑一）
7. 为什么"这个订单属不属于当前用户"这种判断不该写在 `access()` 里？（§4.2）
8. 认证管理器和授权管理器各回答什么问题？token 过期时，授权管理器会被调用吗？（§4.1）
9. 在授权管理器里用 `ThreadLocal` 存解析结果，后面的业务代码读得到吗？换成 Reactor Context 呢？（§4.5）
10. 管理器抛 `AuthorizationServiceException` 和抛 `IllegalStateException`，已认证用户分别收到什么？哪个是"伪装"？（§4.6）
11. "撤权后多久生效"这个问题，缓存方案靠什么回答？为什么事件失效不能完全替代 TTL？（§4.7）
12. 路径层 `hasRole('ADMIN')` + 方法层 `hasRole('USER')`，一个只有 ADMIN 的用户能进去吗？这叫什么语义？（§4.8 事故三）

### 5.3 一句话收束

> **`access()` 给你的是"把任意逻辑接进授权决策"的能力。能力越大越要克制——它管的是门口那道检查，不是屋里的业务规则。**

### 5.4 下一钩子

到这里，**授权**（谁能访问什么）你已经会写了。但还有个更基础的问题一直没解决：

> **你的身份是从哪来的？**

00-03 篇都用 **HTTP Basic**（测试类里 `basic(user, pwd)` 加 `Authorization` 头）——因为好测。但真实系统不会这么干：

- 密码怎么存？（明文绝对不行）
- 登录之后怎么"记住"？（总不能每个请求都传密码）
- 用户数据在数据库里，怎么接进来？
- **JWT 到底怎么签发和校验？**

**下 00 篇**：[04-凭证：JWT从哪来、怎么验](04-凭证：JWT从哪来、怎么验.md) —— 从"为什么不能每次都传密码"开始，讲到 JWT 的三段结构、签发、三层校验，以及接进 Security 的完整闭环。


## 延伸阅读

> **遇到阻塞？→ [教程 08-SpringSecurity工程/09-安全审计与攻击面]**：本篇 §2.2 提到"真实项目里应该打日志"，09 篇讲完整的审计字段设计与攻击面。
>
> **想深入？→ [教程 04-Reactor响应式实操]**：`.cache()`、冷热 `Mono`、`flatMap` 的顺序语义——本篇 §3.1 那两个坑的底层机制。

## 变更史

- **2026-10-04 新建**：`ReactiveAuthorizationManager`/`AuthorizationResult`/`AuthorizationDecision`/`AuthorizationContext`/`AuthorizationManagers`/`AuthorityAuthorizationDecision` 签名均经本地 jar `javap` 实证；**修正了网上流传的 `check` + `AuthorizationDecision` 错误写法**（7.x 实为 `authorize` + `AuthorizationResult`）。
- **2026-10-04 修订**：代码组织改为 `src/main/java/test/test26/` + `src/test/java/test/test26/test/` 形态（对齐 00 篇口径）；§3.2 原本拆成"形态 A 测试类"与"形态 B 测试类"两处，现已合并进同一个 `Test04`（`test04`–`test07`）；§2.4 与 §3.2 的验证方式由 curl 改为跑 `@Test` 看控制台。
- **2026-10-04 修订（二）**：§4 开头新增 §4.1「两个 manager 的分工」——原 §4.1/§4.2/§4.3 顺移为 §4.2/§4.3/§4.4，篇内引用（知识点清单、自测第 5/7 题）与 06 / 07 / 10 篇中指向本篇 §4.x 的三处引用同步改号。起因：读者读到 §4「`access()` 不该做什么」容易顺势推出"manager 只负责校验 token"，而实测反了——授权管理器 `authorize(...)` 的入参是 `Mono<Authentication>`（已认证身份），token 过期属**认证阶段**失败，其失败链（`JwtTimestampValidator` 返回 failure → `NimbusReactiveJwtDecoder.validateJwt` 抛 `JwtValidationException` → `JwtReactiveAuthenticationManager.onError` 转 `InvalidBearerTokenException` → `AuthenticationWebFilter.onErrorResume` 走 401 并终止链）**全程在授权环节之前**，`authorize()` 一行都不会执行。
- **2026-10-04 修订（三）**：新增 §4.5「不该用 ThreadLocal——以及在管理器里"把信息交出去"的正确姿势」。四组实测（`reactor-core-3.8.6`）沉淀：① `ThreadLocal` 跨线程即空、同线程复用即串号（**串号 = 越权**）；② 过滤器里 `contextWrite` 能传给后续链；③ **授权管理器里的 `contextWrite` 传不到 `chain.filter`**——因为 `AuthorizationWebFilter` 里两者是 `switchIfEmpty` 的**兄弟分支**（源码实证），不在同一条上游链上；④ "传递"的正确落点是自定义 `WebFilter`，"记录"则直接打结构化日志。§4.1 补指引，知识点清单与自测同步。**追加**：补"换到 filter 里用 `ThreadLocal` 同样不行"的三组对照实测——**不切线程时 `ThreadLocal` 碰巧读得到**（最容易骗过测试的一种），一旦下游有调度切换即丢，而同样链路上 Reactor Context 跨线程仍是原值。**再追加**：§4.5 补一句"Context 只能'在链上'读"——static 门面在 WebFlux 里存在，但返回值必须是 `Mono` 而非值，完整依据指向 [08 篇 §3.3](08-安全上下文与自定义认证.md)。
- **2026-10-23 深化**：新增 §4.6「鉴权管理器的异常语义」（三岔实测：denied 决策→403/401、一般异常→**500 无人接**、`AuthorizationServiceException`→**403/401 伪装**——`ExceptionTranslationWebFilter.onErrorResume(AccessDeniedException.class)` 只接一类、`AuthorizationServiceException extends AccessDeniedException` 均经 7.1.0 jar 源码/javap 实证；"匿名请求也进管理器"的实测为 §1.4 判断顺序补证）、§4.7「每请求一次鉴权查询的放大账」（计数实测 5 请求 5 次进入 + TTL 公式与失效联动陷阱四条）、§4.8「生产事故反查 ×3」（鉴权 bug 伪装 500 / deny-by-default 漏网四形态对照 / 双层规则 AND 语义——双层实测含"路径放行的 ADMIN 被方法层 USER 否决"，`@EnableReactiveMethodSecurity` javap 实证）；§5.1/§5.2 补对应条目；与 04 篇 §4.6（认证失败统一 401 的分工）、07 篇 §1.2（方法级分工）、12 篇 §2.2/§2.4/§3.2（症状表与越权冒烟）、02 篇 §3.5 坑①（内置拒绝）、06 篇 §3.5（fail-closed 串号纪律）互锚。技术层零回退，原有结构与代码块未动。
