# 教程 08-SpringSecurity工程：Spring Security 工程 — 07-方法级安全：@PreAuthorize与表达式

> **定位**：到第七篇为止，授权都是**按路径**配的（`authorizeExchange`）。但有些规则**跟 URL 无关**，写在方法上更自然。这一篇讲**方法级安全**：`@PreAuthorize` 怎么用、SpEL 表达式能拿到什么、和路径级**怎么选**、以及那个最容易出事的 `ROLE_` 一致性问题。
>
> **本篇解决的实际问题**：① "只有订单创建者本人能取消订单"——这种规则路径级表达不了；② 同一个 URL 下不同方法要不同权限（路径级做不到）；③ service 方法可能被"非 HTTP 入口"（定时任务、消息消费）调用，**路径级保护不到它们**。
>
> **前置**：[03-路径授权](02-路径授权：谁可以访问什么.md)、[04-凭证：JWT从哪来、怎么验](04-凭证：JWT从哪来、怎么验.md)、[自定义鉴权](03-自定义鉴权：access()与鉴权管理器.md)。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 点 `@Test` 左侧绿三角；或 `mvn test -Dtest='test.test26.test.Test08#test01'` |
> | **看输出** | 状态码。方法级拒绝也是 403（和路径级一致） |
> | **API 口径** | Spring Boot 4.1.0 + Spring Security 7.1.0 + WebFlux + Java 21（本地 jar `javap` 实证） |
> | **本篇实验数** | 8 个 `@Test` |
> | **专注时长** | 约 25 分钟 |


## 1. 什么时候该用方法级安全

### 1.1 路径级的三个做不到

**路径级授权（`authorizeExchange`）有个根本限制：它只知道"请求打到了哪个 URL"。**

这带来三个做不到的事：

| 做不到的事 | 例子 | 为什么路径级不行 |
|-----------|------|----------------|
| **依赖参数的规则** | "只有订单创建者能取消订单" | URL 是 `/orders/{id}/cancel`，**URL 里没有"创建者是谁"** |
| **同一 URL 不同方法不同权限** | `/orders` 的 `POST` 要 `order:write`，`GET` 只要登录 | 能配（用 `pathMatchers(HttpMethod, ...)`），但**规则的"归属感"错位**——它描述的是业务操作，却写在 URL 配置里 |
| **保护非 HTTP 入口** | 定时任务调用 `orderService.cancel(id)` | **没有 HTTP 请求**，路径级根本不执行 |

**第三个最容易被忽略，也最危险**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    H["HTTP 请求<br/>/orders/1/cancel"] --> P["路径级授权<br/>✅ 检查了"]
    P --> S["OrderService.cancel()"]
    J["定时任务<br/>（超时订单自动取消）"] --> S
    M["消息消费者<br/>（外部系统发来的取消消息）"] --> S

    J -.->|"❌ 绕过了路径级"| S
    M -.->|"❌ 绕过了路径级"| S

    style P fill:#c8e6c9
    style J fill:#ffcdd2
    style M fill:#ffcdd2
```

**注意那个"绕过了"**——**同一个 service 方法有三个入口，路径级只保护了其中一个是 HTTP 的那个**。

**这就是为什么"授权只做在入口"不够**——**真正的安全边界要落在"能力所在的地方"**（这里就是 service 方法），因为那是所有入口的必经之地。

### 1.2 判据：什么时候用哪个

**不是"哪个更好"，而是"哪个的位置对"**：

| 规则的性质 | 用哪个 | 例子 |
|-----------|-------|------|
| **纯 URL 维度**（这条路径谁能进） | **路径级** | `/admin/**` 要 ADMIN |
| **依赖业务参数**（这个资源的归属） | **方法级** | 只有创建者能改 |
| **需要保护非 HTTP 入口** | **方法级** | 定时任务也能调的 service |
| **细粒度权限**（按操作分） | **方法级** | `order:read` / `order:write` |
| **粗粒度边界**（整块区域的准入） | **路径级** | `/api/**` 要登录 |

**推荐的分工**：

> **路径级守"门口"**（谁能进这个区域）——**便宜、集中、一眼看清全貌**。
> **方法级守"抽屉"**（这个具体操作需要什么）——**精确、跟着能力走、挡住绕行**。

**两者不是替代关系，是分层的**。**一个健康的系统通常两层都有**：

```java
// 第一层：路径级 —— 粗粒度，挡在门口
.authorizeExchange(ex -> ex
        .pathMatchers("/admin/**").hasRole("ADMIN")
        .pathMatchers("/api/**").authenticated()
        .anyExchange().denyAll())

// 第二层：方法级 —— 细粒度，跟着业务能力
@PreAuthorize("hasAuthority('order:write')")
public void cancel(Long orderId) { ... }
```

> **一问自查**：为什么"只做路径级授权"不够？举一个路径级保护不到的具体场景。（答不上 → 回看 §1.1 第三行与流程图：**定时任务/消息消费者调用同一个 service 方法，绕过了路径级**）


## 2. 开启方法级安全

### 2.1 一个注解

**WebFlux 里用 `@EnableReactiveMethodSecurity`**——**不是** `@EnableMethodSecurity` / `@EnableGlobalMethodSecurity`。

**这是 WebFlux 与 Servlet 的一个分界**：

| 场景 | 注解 |
|------|------|
| **WebFlux（响应式）** | **`@EnableReactiveMethodSecurity`** |
| Servlet（MVC） | `@EnableMethodSecurity` |

**`javap` 实证它的三个属性**（`spring-security-config-7.1.0.jar`）：

```text
public @interface EnableReactiveMethodSecurity {
    boolean proxyTargetClass() default false;
    AdviceMode mode() default AdviceMode.PROXY;
    int order() default Ordered.LOWEST_PRECEDENCE;
}
```

**三个属性的规格**：

| 属性 | 默认值 | 含义 | 什么时候改 |
|------|-------|------|-----------|
| `proxyTargetClass` | `false` | `false` = 用 JDK 动态代理（**接口代理**）；`true` = 用 CGLIB（**类代理**） | 被保护的方法**不在接口上**时（`javap` 实证：`@PreAuthorize` 走的是方法拦截，**没有接口就只有 CGLIB 能拦住**） |
| `mode` | `PROXY` | 代理模式；`ASPECTJ` 是编译期织入 | **几乎不改**。ASPECTJ 能拦"同类内部调用"，但要额外的编译配置 |
| `order` | `LOWEST_PRECEDENCE` | 这个拦截器在 AOP 链里的顺序 | 有多个 AOP 切面（事务、缓存）且顺序有要求时 |

**`proxyTargetClass` 是最需要注意的一个。**

**`false` 的坑**：**如果你的 `Service` 类没有实现接口，`false` 会导致方法级安全不生效**——**而且不报错**！

**为什么？** JDK 动态代理**只能代理接口**。你的类没有接口 → **无法用 JDK 代理** → Spring 要么退化成 CGLIB（在 Spring Boot 里通常会自动退，但**显式指定更保险**），要么**静默地没代理上**。

**这一条和 03 篇的"silent failure"是同一类问题**：**不报错，只是不生效**。

**建议**：**如果你的 service 是"单实现直接写类、不建 interface"（本项目的一贯做法），就显式写 `@EnableReactiveMethodSecurity(proxyTargetClass = true)`。**

### 2.2 四种注解（全部规格）

`javap` 实证四个注解的签名（`spring-security-core-7.1.0.jar`）：

```text
public @interface PreAuthorize  { String value(); }
public @interface PostAuthorize { String value(); }
public @interface PreFilter     { String value(); String filterTarget(); }
public @interface PostFilter    { String value(); }
```

**四个注解全表**：

| 注解 | 何时执行 | 表达式里能拿到 | 典型用途 |
|------|---------|--------------|---------|
| **`@PreAuthorize`** | **方法执行前** | `authentication`、`principal`、方法参数 `#参数名` | **最常用**：这个方法需要什么权限 |
| **`@PostAuthorize`** | 方法执行**后** | 上者 + **`returnObject`** | "返回值必须属于当前用户"——**但要小心副作用**（见 §4.3） |
| **`@PreFilter`** | 方法执行前 | 对**集合参数**逐个过滤 | 过滤入参集合（少见） |
| **`@PostFilter`** | 方法执行后 | 对**返回值集合**逐个过滤 | 过滤出参集合（少见，且**性能差**——见 §4.3） |

**`@PreFilter` 多一个 `filterTarget` 属性**——用于**有多个集合参数时指定过滤哪一个**。**这是它唯一比别的注解多出的属性**。

**`@PreAuthorize` 只有一个 `value()`**——**所以它是最简单也最常用的**。**本篇重点讲它**。

> **一问自查**：WebFlux 用哪个注解开启方法级安全？和 Servlet 的区别是什么？（答不上 → 回看 §2.1：**`@EnableReactiveMethodSecurity`**，Servlet 是 `@EnableMethodSecurity`）


## 3. SpEL 表达式：能拿到什么

### 3.1 可用的变量

`@PreAuthorize("...")` 里的字符串是一个 **SpEL 表达式**。**你能在里面访问这些变量**：

| 变量 | 类型 | 说明 |
|------|------|------|
| `authentication` | `Authentication` | 当前身份对象（**最灵活**） |
| `principal` | `Object` | `authentication.getPrincipal()` 的简写 |
| `#参数名` | 任意 | **方法参数**（如 `#orderId`）——**这是方法级独有的能力** |
| `#p0` / `#a0` | 任意 | 参数的位置写法（第一个参数 = `#p0`） |
| `returnObject` | 任意 | **仅 `@PostAuthorize`/`@PostFilter`**：方法返回值 |

**`#参数名` 是方法级安全最核心的能力**——**它让规则能依赖"要操作哪个资源"**，这是路径级永远做不到的。

### 3.2 三个内置辅助方法

SpEL 表达式里有几个内置方法可以用：

| 写法 | 语义 |
|------|------|
| `hasRole('ADMIN')` | 有 `ROLE_ADMIN` 权限（**自动加前缀**） |
| `hasAuthority('order:write')` | 有 `order:write` 权限（**原样，无前缀**） |
| `hasAnyRole('A', 'B')` | 有其中任一角色 |
| `hasAnyAuthority('a', 'b')` | 有其中任一权限 |
| `isAuthenticated()` | 已认证（**不是匿名**） |
| `isAnonymous()` | 未认证 |
| `permitAll()` / `denyAll()` | 全放行 / 全拒绝 |

**注意 `hasRole` / `hasAuthority` 的 `ROLE_` 差别**——**和 02 篇 §1.3 完全一致**（同一套约定）。**这个一致性很重要**：路径级和方法级用同一套语义，**不会出现"路径级过了但方法级 403"的困惑**。

### 3.3 组合与自定义

**逻辑组合**（SpEL 原生支持）：

```java
@PreAuthorize("hasRole('ADMIN') or hasAuthority('order:write')")     // 或
@PreAuthorize("hasRole('ADMIN') and hasAuthority('order:write')")    // 且
@PreAuthorize("not hasRole('BANNED')")                               // 非
```

**调用自定义 Bean 的方法**（这是最强大的一点）：

```java
// ★ 用 @beanName 引用容器里的 Bean
@PreAuthorize("@orderSecurity.isOwner(#orderId, authentication)")
public void cancel(Long orderId) { ... }
```

**`@beanName.method(...)` 的语义**：**把复杂判断抽到一个 Bean 里**。

**为什么这个能力重要？**

| 不抽出去 | 抽到 Bean 里 |
|---------|-------------|
| 表达式里塞复杂逻辑，**可读性差、没法调试** | 普通 Java 方法——**可单测、可打日志、可断点** |
| 逻辑散落在注解字符串里（**编译期不检查**） | 编译期检查（参数类型、方法存在） |
| 无法复用 | 多个方法可共用 |

**这是本篇最重要的实践建议**：

> **只要判断逻辑超过"两三个内置函数能表达的范围"，就抽成一个 Bean 方法。**

**理由**：**注解里的 SpEL 字符串是"编译期不检查的代码"**——**写错了只有运行到那个方法时才报错**。抽成 Bean 之后，**它是普通 Java，IDE 能检查、能测试、能重构**。

**判据**：**你的 `@PreAuthorize` 里的表达式超过一行了吗？** 超过就抽出去。

> **一问自查**：`@PreAuthorize` 表达式里怎么拿到方法参数？为什么建议把复杂判断抽成 Bean？（答不上 → 回看 §3.1 的 `#参数名` + §3.3 的原因表：**SpEL 字符串编译期不检查**）


## 4. 实验与三个必须知道的坑

### 4.1 准备：一个订单服务

**文件路径**：`src/main/java/test/test26/service/OrderService.java`

```java
package test.test26.service;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 订单服务 —— 方法级安全的实验场。
 * ★ 注意：这里的 @PreAuthorize 是"跟着能力走"的 —— 无论从哪个入口进来都生效。
 */
@Service
public class OrderService {

    /** 学习态的"数据库"：orderId → 创建者 userId */
    private final Map<Long, String> owners = new ConcurrentHashMap<>(Map.of(
            1L, "1001",     // 订单 1 属于 zhangsan（userId=1001）
            2L, "9001"      // 订单 2 属于 admin（userId=9001）
    ));

    /** ① 需要 order:read 权限 */
    @PreAuthorize("hasAuthority('order:read')")
    public Mono<String> find(Long orderId) {
        return Mono.just("订单 " + orderId + " 的数据");
    }

    /**
     * ② 需要 order:write 权限 —— 并且只有创建者本人能取消
     * ★ #orderId 是方法参数；authentication 是当前身份
     * ★ 复杂判断抽到 Bean 里（OrderSecurity）—— 见 §3.3 的理由
     */
    @PreAuthorize("hasAuthority('order:write') and @orderSecurity.isOwner(#orderId, authentication)")
    public Mono<String> cancel(Long orderId) {
        return Mono.just("订单 " + orderId + " 已取消");
    }

    /** ③ 只有 ADMIN 角色 —— 演示 hasRole 的 ROLE_ 前缀 */
    @PreAuthorize("hasRole('ADMIN')")
    public Mono<String> forceCancelAll() {
        return Mono.just("全部订单已强制取消");
    }

    /** 供 §4.3 的 @PostAuthorize 演示用 */
    public String ownerOf(Long orderId) {
        return owners.get(orderId);
    }
}
```

**判断归属的 Bean**（`src/main/java/test/test26/service/OrderSecurity.java`）：

```java
package test.test26.service;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * 订单相关的安全判断 —— 抽成 Bean 而不是写在 SpEL 字符串里。
 * ★ 好处：可单测、能打日志、IDE 能检查、可复用（§3.3）
 */
@Component("orderSecurity")     // ★ Bean 名字就是 SpEL 里 @ 后面那个名字
public class OrderSecurity {

    private final OrderService orderService;

    public OrderSecurity(OrderService orderService) {
        this.orderService = orderService;
    }

    /**
     * 这个订单是不是当前用户创建的？
     * ★ 返回 false 就拒绝 —— 注意"查不到"也要返回 false（fail-closed，06 篇的原则）
     */
    public boolean isOwner(Long orderId, Authentication authentication) {
        if (orderId == null || authentication == null) {
            return false;                       // ★ 参数不合法 = 拒绝
        }
        String owner = orderService.ownerOf(orderId);
        if (owner == null) {
            return false;                       // ★ 订单不存在 = 拒绝（不要让它变成"无主=谁都能动"）
        }
        return owner.equals(authentication.getName());
    }
}
```

**注意 `@Component("orderSecurity")`**——**这个名字要和 SpEL 里的 `@orderSecurity` 逐字一致**。不写名字时默认是**类名首字母小写**（`orderSecurity`），恰好一样——**但显式写出来更清晰**。

**`isOwner` 里那两个 `return false` 是本篇的一个重点**：

| 情况 | 返回 | 为什么 |
|------|------|-------|
| 参数为 null | `false` | 参数不合法 → 拒绝 |
| **订单不存在** | **`false`** | ⚠️ **关键**：如果返回 `true`（"没有创建者，那就谁都能动"），**攻击者只要传一个不存在的 ID 就能通过检查** |

**这是又一处 fail-closed**——**"查不到"必须等于"拒绝"，绝不能等于"允许"**。

### 4.2 控制器

**文件路径**：`src/main/java/test/test26/controller/OrderController.java`

```java
package test.test26.controller;

import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import test.test26.service.OrderService;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @GetMapping("/{id}")
    public Mono<String> find(@PathVariable Long id) {
        return orderService.find(id);           // ★ 权限检查在 service 上
    }

    @PostMapping("/{id}/cancel")
    public Mono<String> cancel(@PathVariable Long id) {
        return orderService.cancel(id);
    }

    @PostMapping("/force-cancel")
    public Mono<String> forceCancel() {
        return orderService.forceCancelAll();
    }
}
```

**注意 Controller 里没有任何权限检查**——**全在 service 的注解上**。**这就是方法级安全的价值：保护跟着能力走，不跟着入口走。**

### 4.3 八个实验

**给两个账号不同的权限**（`FakeAuthenticator` 里）：

```java
// zhangsan：有 order:read 和 order:write，但不是 ADMIN
if ("zhangsan".equals(username) && "correct-password".equals(password)) {
    return Mono.just(new Principal("1001", "tenant-a", List.of("USER")));
}
// admin：有 order:read，且是 ADMIN（没有 order:write —— 演示权限与角色的区别）
if ("admin".equals(username) && "correct-password".equals(password)) {
    return Mono.just(new Principal("9001", "tenant-b", List.of("ADMIN")));
}
```

**权限怎么给**：`RolesConverter` 把 `roles` claim 转成 `ROLE_xxx`。**但我们还需要裸权限（`order:read`）**——所以签发时**多放一个 `authorities` claim**：

```java
.claim("roles", roles)
.claim("authorities", authorities)      // ★ 本步新增：裸权限列表
```

**`RolesConverter` 同步读两个 claim**：

```java
@Override
public Mono<AbstractAuthenticationToken> convert(Jwt jwt) {
    // roles → ROLE_xxx（给 hasRole 用）
    List<String> roles = jwt.getClaimAsStringList("roles");
    // authorities → 原样（给 hasAuthority 用）
    List<String> authorities = jwt.getClaimAsStringList("authorities");

    List<GrantedAuthority> granted = new java.util.ArrayList<>();
    if (roles != null) {
        roles.forEach(r -> granted.add(new SimpleGrantedAuthority("ROLE_" + r)));
    }
    if (authorities != null) {
        authorities.forEach(a -> granted.add(new SimpleGrantedAuthority(a)));
    }
    return Mono.just(new JwtAuthenticationToken(jwt, granted, jwt.getSubject()));
}
```

**八个实验与预期**：

| 实验 | 请求 | 预期 | 证明 |
|------|------|------|------|
| `test01` | zhangsan 查订单 1（**自己的**） | **200** | `order:read` + 归属正确 |
| `test02` | zhangsan 取消订单 1（**自己的**） | **200** | `order:write` + isOwner=true |
| `test03` | zhangsan 取消订单 2（**别人的**） | **403** | 有 `order:write` 但 **isOwner=false** |
| `test04` | admin 取消订单 2（**别人的**） | **403** | **admin 没有 `order:write`** |
| `test05` | admin 强制取消（有 ADMIN） | **200** | `hasRole('ADMIN')` |
| `test06` | zhangsan 强制取消（无 ADMIN） | **403** | 无 `ROLE_ADMIN` |
| `test07` | 无 token 查订单 | **401** | 路径级先拦住 |
| `test08` | zhangsan 查**不存在**的订单 999 | **200**（`find` 不查归属） vs `cancel` | 见下 |

**`test03` / `test04` 是最重要的一对**——它们证明了**两种不同的拒绝**：

| 实验 | 身份 | 拒绝原因 |
|------|------|---------|
| `test03` | zhangsan（有 `order:write`） | **归属不对**（订单是别人的） |
| `test04` | admin（是 ADMIN） | **没有 `order:write` 权限** |

**这两个实验合起来说明**：**`@PreAuthorize` 里的 `and` 是真"且"**——**两个条件都要满足**。`test04` 里 admin 虽然是管理员，**但管理员不等于"有 order:write"**——**角色和权限是两套东西**。

**`test08` 是关于 `@PostAuthorize` 的思考题**：

`find` 方法只检查了 `order:read`，**没检查归属**——所以 zhangsan 能查任意订单 ID 的"数据"（`test08` 会 200）。

**这是有意的**——因为 `find` 返回的是假数据。**但如果它返回真实订单，这就是一个越权读取漏洞。**

**这就引出 `@PostAuthorize` 的正确用法和一个大坑**（§4.4）。

### 4.4 `@PostAuthorize` 的坑：方法已经执行了

**问题**：`@PreAuthorize` 在方法**执行前**检查——**不行就不执行**，很干净。

**但"只能查自己订单"这种规则，用 `@PreAuthorize` 写很别扭**（要重新查一遍订单归属）。于是有人用 `@PostAuthorize`：

```java
@PostAuthorize("returnObject.ownerId == authentication.name")
public Order find(Long orderId) { ... }
```

**它的语义**：**方法先执行，拿到返回值，再判断**。

**这带来一个大坑**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    R["请求"] --> E["方法执行<br/>（已经查了库、可能已经改了数据）"]
    E --> C{"@PostAuthorize 检查"}
    C -->|"不通过"| X["403<br/>❌ 但副作用已经发生了"]
    C -->|"通过"| OK["返回结果"]

    style X fill:#ffcdd2
```

**关键**：**方法体已经执行完了**。如果那个方法**有副作用**（写库、发消息、扣钱），**副作用已经发生，而请求返回 403**。

**判断能不能用 `@PostAuthorize`**：

| 方法性质 | 能用 `@PostAuthorize` 吗 |
|---------|----------------------|
| **只读**（查询） | ✅ 可以——最坏情况是"查了不该查的然后拒绝"，**数据没变** |
| **有副作用**（写） | ❌ **危险**——副作用不可撤销 |

**所以 §4.3 的 `test08` 思考题的答案是**：

`find` 是**只读**的，所以**用 `@PostAuthorize` 检查归属是可行的**（加一行 `@PostAuthorize("@orderSecurity.isOwner(#orderId, authentication)")` 即可）。

**但 `cancel` 不行**——它是写操作，**必须用 `@PreAuthorize`**（**在执行前就查归属**）。

**`@PostFilter` 同理**——它对返回值集合逐个过滤。**坑在于**：

| 问题 | 说明 |
|------|------|
| **方法还是执行了** | 数据库查了全部（可能有几万条），然后**内存里过滤掉大部分** |
| **性能差** | **查询本身没优化**——你查了全部再丢，白白浪费 IO 和内存 |

**所以 `@PostFilter` 只在"结果集很小且无法在查询层过滤"时用**。**绝大多数情况应该在数据访问层就过滤**（06 篇 §3.2 说的"忘记也不会错"）。

**判据一句话**：

> **`@PreAuthorize` 是"门卫"（进来之前查），`@PostAuthorize`/`@PostFilter` 是"事后审计"（已经进来了才查）。**
> **能用门卫就用门卫——除非方法纯只读，且重查一遍的成本确实不可接受。**

> **一问自查**：一个 `cancel` 方法用 `@PostAuthorize` 检查归属，会有什么问题？（答不上 → 回看 §4.4 流程图：**取消已经执行了，副作用不可撤销，但请求返回 403**）


## 5. 一个必须避开的坑：`ROLE_` 一致性

### 5.1 症状：方法级"凭空"403

**这是一个非常典型的排查场景**：

> 路径级配得好好的，登录也能过，`authentication` 里明明有权限——**但加上 `@PreAuthorize` 就 403**。

**最常见的原因**：**`hasRole` / `hasAuthority` 与 converter 里加不加 `ROLE_` 前缀不一致。**

### 5.2 三处必须对齐

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    T["token<br/>roles=[ADMIN]<br/>authorities=[order:write]"] --> C["RolesConverter"]
    C --> C1["roles → ROLE_ADMIN"]
    C --> C2["authorities → order:write（原样）"]
    C1 --> P["路径级<br/>hasRole('ADMIN') ✅"]
    C1 --> M1["方法级<br/>hasRole('ADMIN') ✅"]
    C2 --> M2["方法级<br/>hasAuthority('order:write') ✅"]

    C1 -.->|"❌ 若写成<br/>hasAuthority('ADMIN')"| BAD1["403"]
    C2 -.->|"❌ 若写成<br/>hasRole('order:write')"| BAD2["403"]

    style BAD1 fill:#ffcdd2
    style BAD2 fill:#ffcdd2
```

**三处对齐表**：

| claims | converter 转成 | **只能这样检查** | **不能这样检查** |
|--------|--------------|----------------|----------------|
| `roles: [ADMIN]` | `ROLE_ADMIN` | `hasRole('ADMIN')` | ❌ `hasAuthority('ADMIN')` |
| `authorities: [order:write]` | `order:write` | `hasAuthority('order:write')` | ❌ `hasRole('order:write')` |

**两条规则**：

> **`hasRole(X)` 要的是 `ROLE_X`；`hasAuthority(Y)` 要的是 `Y` 原样。**
> **converter 加前缀的字段（roles）只能用 `hasRole` 查；不加前缀的字段（authorities）只能用 `hasAuthority` 查。**

### 5.3 排查清单

**遇到方法级 403，按顺序查四件事**：

| 顺序 | 查什么 | 怎么查 |
|------|-------|-------|
| ① | **方法级安全开启了吗** | 有 `@EnableReactiveMethodSecurity` 吗？**没开的话注解被完全忽略**（连日志都没有） |
| ② | **`proxyTargetClass` 对吗** | service 有接口吗？没接口要 `proxyTargetClass = true` |
| ③ | **`ROLE_` 前缀对吗** | 表达式里的 `hasRole`/`hasAuthority` 与 claim 名 + converter 是否三处对齐（§5.2） |
| ④ | **权限真的在 `authentication` 里吗** | 打日志输出 `authentication.getAuthorities()`——**先确认有，再怀疑规则** |

**第 ④ 步很重要**——**不要在"猜规则写错了"上浪费时间，先把"实际有哪些权限"打出来**。**这是"先看事实，再推理"的通用排查纪律**。

**第 ① 步也常被漏**——**忘了 `@EnableReactiveMethodSecurity` 时，所有 `@PreAuthorize` 静默失效**。

**这是最危险的一种失败**：

> **注解写着 `@PreAuthorize("hasRole('ADMIN')")`，你以为保护了——其实它是一句注释。**

**代码 review 时看不出问题**（注解确实在），**测试如果不专门覆盖"越权访问"也发现不了**。

**这不是理论推演——我实测过。** 把 `@EnableReactiveMethodSecurity` 那段配置**注释掉**，其余代码一字不改，再打同样两组请求：

| 请求 | 开启方法级（正常） | **忘记开启（实测）** |
|------|-----------------|-------------------|
| zhangsan 取消**别人的**订单 | **403** | **200** ← **越权成功** |
| zhangsan 强制取消（无 ADMIN） | **403** | **200** ← **越权成功** |
| 无 token 访问任意接口 | **401** | 401（**路径级仍然生效**） |

**实测输出**（未开启方法级安全时）：

```text
zhangsan 取消别人订单2             200  订单 2 已取消
zhangsan 强制取消                  200  全部订单已强制取消
无 token 查订单（路径级仍生效）      401
```

**注意第三行**——**路径级授权依然在工作**（401）。**这恰恰是最容易让人误判的地方**：

> 你打几个请求，发现"未登录会被拦（401）"，就以为"安全配置没问题"。
> **但方法级那层已经完全失效了，而且从外部完全看不出来。**

**这就是"静默失效"的可怕之处**——**它不会让你发现，直到有人真的越权访问。**

**防御办法三条**：

| 办法 | 说明 |
|------|------|
| **把"方法级安全开启了吗"写进验收清单** | 人工核对——最弱但最省事 |
| **写"越权访问必须 403"的测试用例** | ✅ **这是唯一能真正验证的方式**——只有它会在配置漏掉时**失败** |
| **代码评审时专门看配置类** | `@EnableReactiveMethodSecurity` 应该在某个 `Config` 类上 |

**推荐第二条**——**测试是唯一"不依赖人记得"的防线**：

**这个 `@Test` 就追加在本篇的 `Test08` 里**（`src/test/java/test/test26/test/Test08.java`，和 §4 那些实验同一个类）：

```java
@Test
void test08() {
    // ★ 这个测试的价值不在"验证现在是对的"，而在"未来某天配置漏掉时会失败"
    String token = fetchToken("zhangsan", "correct-password");
    client.post().uri("/api/orders/2/cancel")
            .header("Authorization", "Bearer " + token)
            .exchange()
            .expectStatus().isForbidden();        // ★ 断言，不是打印
    System.out.println("✅ 越权被拦：zhangsan 取消别人的订单 → 403");
    // 如果哪次重构把 @EnableReactiveMethodSecurity 弄掉了，这里会变成 200，测试变红
}
```

**注意这里用的是 `expectStatus().isForbidden()`（断言）而不是 `show(...)`（打印）**——**这是本篇唯一一个"会自己报警"的实验**：前面那些是给你看的，这个**是给未来的你（和 CI）看的**。

**这和 03 篇的"静默失败"、04 篇的"`setJwtValidator` 覆盖式"是同一类陷阱**：

> **Spring Security 里有一类问题，症状统一是"配置看起来对了，但没生效，且不报错"。**
> **对付它们的唯一办法是：不要只看配置，要看实际行为（打日志 / 跑越权测试）。**

**具体到方法级安全，"实际行为"就是跑一次 `test08`**：

- **看到测试通过（403）= 方法级安全真的在生效**
- **看到测试失败（200）= 那层安全根本不存在**

> **为什么用断言而不是 curl？** 因为**断言会持续替你把关**——`curl` 要你记得跑、记得看、记得比对；而 `@Test` 里一句 `expectStatus().isForbidden()`，**配置一改坏它立刻变红**。这就是下一节标题里那句"唯一不依赖人记得的防线"的含义。

> **一问自查**：忘了 `@EnableReactiveMethodSecurity` 会怎样？为什么这个失败特别危险？（答不上 → 回看 §5.3：**所有 `@PreAuthorize` 静默失效**；注解还在，code review 和普通测试都看不出来）


## 6. 我们走到了哪

### 6.1 知识点清单

| 概念 | 一句话 |
|------|--------|
| **路径级的三个做不到** | 依赖参数的规则 / 同一 URL 不同方法 / **保护非 HTTP 入口** |
| **为什么要方法级** | 授权要落在"**能力所在处**"，因为那是所有入口的必经之地 |
| **分工** | 路径级守**门口**（粗粒度、集中）；方法级守**抽屉**（细粒度、跟着能力） |
| **开启注解** | WebFlux = **`@EnableReactiveMethodSecurity`**（非 `@EnableMethodSecurity`） |
| **三个属性** | `proxyTargetClass` / `mode` / `order` |
| **`proxyTargetClass` 的坑** | 无接口的类要设 `true`，否则**可能不生效且不报错** |
| **四个注解** | `@PreAuthorize`（最常用）/ `@PostAuthorize` / `@PreFilter` / `@PostFilter` |
| **`@PreFilter` 独有属性** | `filterTarget`（多个集合参数时指定） |
| **SpEL 可用变量** | `authentication` / `principal` / **`#参数名`** / `returnObject` |
| **`#参数名` 是方法级的核心** | 让规则能依赖"要操作哪个资源" |
| **内置函数** | `hasRole`/`hasAuthority`/`hasAnyRole`/`hasAnyAuthority`/`isAuthenticated`/`isAnonymous` |
| **`ROLE_` 一致性与路径级相同** | 同一套语义，不会路径级过了方法级 403 |
| **`@beanName.method()`** | 复杂判断抽 Bean——**SpEL 字符串编译期不检查** |
| **判据** | 表达式超过一行就抽出去 |
| **`isOwner` 的 fail-closed** | **"订单不存在"必须返回 false**，不能"无主=谁都能动" |
| **`@PostAuthorize` 的坑** | **方法已执行**——有副作用的方法不能用 |
| **`@PostFilter` 的坑** | 方法已执行 + **查询没优化**（查全部再内存过滤） |
| **判据** | "门卫"vs"事后审计"——**能用门卫就用门卫** |
| **三处对齐** | claims ↔ converter ↔ 表达式，`ROLE_` 前缀必须一致 |
| **方法级 403 排查四步** | 开启了吗 → `proxyTargetClass` → `ROLE_` → **先打日志看实际权限** |
| **最危险的失败** | **忘开注解 = 注解变注释**，静默失效，review 和测试都发现不了 |

### 6.2 合上书自测

1. 路径级授权有哪三个做不到的事？为什么"保护非 HTTP 入口"最重要？（§1.1）
2. WebFlux 用哪个注解开启方法级安全？`proxyTargetClass` 什么时候必须设 `true`？（§2.1）
3. `@PreAuthorize` 表达式里怎么拿到方法参数？（§3.1）
4. 为什么建议把复杂判断抽成 Bean 而不是写在表达式里？（§3.3）
5. `isOwner` 里"订单不存在"该返回什么？返回 `true` 会有什么后果？（§4.1）
6. `cancel` 方法能不能用 `@PostAuthorize` 检查归属？为什么？（§4.4）
7. 方法级 403 的排查四步是什么？第 ④ 步为什么要"先打日志"？（§5.3）
8. 忘了 `@EnableReactiveMethodSecurity` 会发生什么？为什么特别危险？（§5.3）

### 6.3 一句话收束

> **授权不该只站在门口——它应该站在每个能力旁边。因为门口可以绕过，能力不能。**

### 6.4 下一钩子

到这一篇为止，**"谁能访问什么"（授权）你已经讲完了**。但有个更基础、也更容易做错的部分，我们一直在简化：

> **身份是怎么来的？**

前面所有篇都用 `FakeAuthenticator`——**两个写死的账号、明文密码**。真实系统里：

- **用户数据在数据库**，怎么接进来？
- **密码怎么存**？（明文绝对不行，那什么行？）
- **除了账号密码，还有别的认证方式吗**？（短信验证码、扫码、SSO……）
- **`Authentication` 对象到底长什么样**？能不能自定义？

**下 00 篇**：[08-安全上下文与自定义认证](08-安全上下文与自定义认证.md) —— 密码哈希、`UserDetails`、自定义 `Authentication`、认证失败的响应，以及 WebFlux 安全上下文的完整机制。


## 延伸阅读

> **想深入？→ [教程 08-SpringSecurity工程/09-安全审计与攻击面]**：方法级安全被绕过是真实攻击手法——09 篇讲完整的攻击面。
>
> **遇到阻塞？→ [教程 08-SpringSecurity工程/03-自定义鉴权：access()与鉴权管理器]**：`access()` 和方法级安全都能做细粒度授权——**区别在于位置**（URL 维度 vs 方法维度）。两篇对照看更清楚。

## 变更史

- **2026-10-04 新建**：`@EnableReactiveMethodSecurity` 三属性、`@PreAuthorize`/`@PostAuthorize`/`@PreFilter`/`@PostFilter` 四注解签名均经本地 jar `javap` 实证。
- **2026-10-04 修订**：代码组织改为 `src/main/java/test/test26/` + `src/test/java/test/test26/test/` 形态（对齐 00 篇口径）；§5.3 那个孤立的 `@Test` 并回 `Test08`（改为 `test08`），验证方式由 curl 改为断言式 `@Test`。
