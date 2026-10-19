# 教程 08-SpringSecurity工程：Spring Security 工程 — 00-Spring Security 是什么

> **定位**：这是一篇**从零开始**的入门篇。假设你从没接触过 Spring Security——**不知道它是干什么的、为什么存在、装上它会怎样**。本篇只回答三个最基础的问题：**它是什么、解决什么问题、装进项目里会发生什么**。**本篇完全自洽**，不需要任何前置阅读（只需要你写过最简单的 Spring Boot 接口）。
>
> **本分类夹共 13 篇（00-12）**，是一条坡道：**00-03 建立直觉**（是什么 → 过滤器链 → 路径授权 → 自定义鉴权）→ **04-05 凭证与密钥**（JWT 怎么签怎么验、密钥怎么活到生产）→ **06-09 企业级**（多租户隔离 / 方法级安全 / 自定义认证 / 安全审计与攻击面）→ **10-12 收敛**（Agent 场景四条身份链路 / 生产部署 / 测试与排错手册）。
>
> **怎么"看到结果"**：本系列的代码分两处——**主代码在 `src/main/java/test/test26/`**（启动类、Controller、Service、配置类），**测试类在 `src/test/java/test/test26/test/`**。**你会亲手点绿三角、亲眼看到每一步的状态码与响应体**——不是读代码猜结果。
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点某个 `@Test` 方法左边的绿色三角；或命令行 `mvn test -Dtest='test.test26.test.Test01#test01'` |
> | **看输出** | 每个方法打印一行"状态码 = … / 响应体 = …"。**每一步都告诉你该看到什么** |
> | **为什么用 `WebTestClient`**：本篇要回答的是"**请求被拦住没有、返回 401 还是 403**"，这天然是 HTTP 层面的问题。`WebTestClient` 起真实 Netty 服务、走真实过滤器链（**不是 mock**），是最贴切的表达 |
> | **API 口径** | Spring Boot 4.1.0 + Spring Security 7.1.0 + WebFlux + Java 21（本地 jar `javap` 实证，逐条标注） |
> | **本篇实验数** | 3 个 `@Test` |
> | **专注时长** | 约 15 分钟 |
>
> **为什么代码分两处放？** 判据只有一条：**能被 Spring 扫进容器、能对外提供 HTTP 行为的东西 = 主代码**（Controller / Service / Filter / 配置类）；**只为"跑一下看结果"而存在的 = 测试**。把 Controller 塞进 `src/test` 也能跑，但那是"为了测试而造假应用"，不是真实工程的形态——**本系列按真实工程的形态写，你抄下来的东西可以直接搬到生产工程里**。
>
> **⚠️ 编号提示**：本系列统一用 `test26` 这个编号——包名 `test.test26`、目录 `test/test26/`、profile `test26` 三者一致（Java 要求包路径与目录逐字对应，不一致 IDE 会逐文件报红）。**如果你本地已经有别的东西占用了 `test26`，请把本篇工程换一个编号**（比如 `test30`），并把全文的 `test26`/`Test26` 字样一并替换即可。


## 1. 从零说起：一个没有安全框架的接口

### 1.1 先写一个最小的接口

任何 Web 应用的起点都是一样的：**一个 URL，返回一点东西**。

**文件路径**：`src/main/java/test/test26/controller/PingController.java`

```java
package test.test26.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
public class PingController {

    /** 最简单的一个接口：访问 /ping，返回一句话 */
    @GetMapping("/ping")
    public Mono<String> ping() {
        return Mono.just("pong");
    }
}
```

**跑起来，你会看到**（用 curl 打它）：

```bash
curl -i http://localhost:8081/ping
```

```text
HTTP/1.1 200 OK
Content-Type: text/plain;charset=UTF-8

pong
```

**200，拿到了 `pong`**。**这就是"没有安全框架"的状态——谁都能访问。**

### 1.2 现在问一个问题：这样够吗

**对"一个公开的问候接口"，够了。** 但真实系统里，绝大多数接口**不该对所有人开放**。

于是问题来了：

> **"谁能访问这个接口"——这件事该由谁负责？**

**最直觉的答案**：**在每个接口里自己判断**。

```java
// ❌ 最朴素的做法：在每个接口里自己写检查
@GetMapping("/orders")
public Mono<String> orders(ServerHttpRequest request) {
    String token = request.getHeaders().getFirst("Authorization");
    if (token == null || !tokenService.isValid(token)) {
        throw new UnauthorizedException();          // 每个接口都要写一遍
    }
    String userId = tokenService.userIdOf(token);
    if (!permissionService.canReadOrders(userId)) {
        throw new ForbiddenException();
    }
    return Mono.just("订单数据");
}
```

**这段代码"能用"，但有三个致命问题**：

| 问题 | 说明 |
|------|------|
| **重复** | 100 个接口 = 100 遍这段检查。**改一次规则要改 100 处** |
| **会漏** | 新同事写新接口时**忘了加这段**——而且**不报错，只是接口裸奔了** |
| **不统一** | 每个人写法不同：有人抛 401、有人返回 null、有人重定向到登录页 |

**第三个问题最隐蔽**——**它让客户端无法一致地处理**（同一个系统里，未认证有时是 401、有时是 302 跳转）。

### 1.3 答案：把"谁能访问"抽出来

**Spring Security 要解决的就是这件事**：

> **把"谁能访问什么"从每个业务接口里抽出来，变成一份集中的、框架执行的配置。**

**抽出来之后，接口里只剩业务**：

```java
// ✅ 有了安全框架：接口只管业务，检查在别处统一做
@GetMapping("/orders")
public Mono<String> orders() {
    return Mono.just("订单数据");         // 没有一行"检查 token"
}
```

**"检查在别处"的那个"别处"，就是 Spring Security。**

**这就是它的定位**：

| | 没有安全框架 | 有 Spring Security |
|---|---|---|
| 检查在哪 | **每个接口里** | **一处集中的配置** |
| 改规则 | 改 100 处 | 改 1 处 |
| 新接口忘了配 | **裸奔，不报错** | **默认拒绝**（见 §3） |
| 失败响应 | 各写各的 | **框架统一** |

**这个"抽取"带来的最大好处**：**业务代码和信任决策解耦了**。**写业务的人不用想"这个接口该谁能访问"**——**那是配置的事**。

> **一问自查**：如果把权限检查写在每个接口里，有哪三个问题？（答不上 → 回看 §1.2 的三行表格：**重复、会漏、不统一**）


## 2. 它怎么"抽出来"：过滤器

### 2.1 一个关键的架构选择

**"抽出来"这件事，技术上有两种实现方式**：

| 方式 | 怎么做 | 问题 |
|------|-------|------|
| **让业务代码调用** | 提供一个 `securityUtil.check(request)` 让每个接口调 | **还是要每个接口调用**——"忘"的问题没解决 |
| **插到请求链路里** | **在请求到达业务代码之前统一处理** | ✅ **业务代码完全不用知道** |

**Spring Security 选第二种**。

**具体的做法是**：**在 Web 服务器的请求处理管道上插一个"关卡"**——**所有请求都必经这里**。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    C["客户端请求"] --> S["★ 安全检查关卡<br/>（Spring Security 在这一层）"]
    S -->|"通过"| B["你的业务代码<br/>（Controller）"]
    S -->|"不通过"| E["直接返回错误<br/>（401 / 403）"]

    style S fill:#ffe0b2
    style E fill:#ffcdd2
    style B fill:#c8e6c9
```

**这个"关卡"在 WebFlux 里的形式，就是一个 `WebFilter`。**

> **术语前缀**：**Filter（过滤器）** = 请求处理管道上的一节。每个过滤器都可以"看一眼请求、决定放不放行、或者改点东西"，然后交给下一节。**多个过滤器串起来就叫"过滤器链"**。

**这就是 Spring Security 的核心机制——它是一个过滤器。** 01 篇会把它拆开细看；**现在你只要记住"它是一个插在业务代码前面的关卡"**。

### 2.2 这个设计的三条好处

**为什么"插到链路里"比"让业务代码调用"好？**

| 好处 | 说明 |
|------|------|
| **不可能漏** | 关卡在链路上，**所有请求都必经**——**不存在"忘了检查"** |
| **业务代码干净** | 接口里没有任何安全检查代码，**只关心业务** |
| **改一处生效全局** | 规则改了，所有接口的行为一起变 |

**第二条对你（写业务的人）最直接**：

> **你写接口时不需要想"这个接口该谁能访问"——那是配置的事，写在另一个文件里。**

**这是"关注点分离"的一个具体落点**：**业务逻辑**和**访问控制**是两个不同的关注点，**它们放在不同的地方。**

> **一问自查**：为什么"插到请求链路里"比"让业务代码调用检查方法"好？（答不上 → 回看 §2.2 第一行：**所有请求必经，不可能漏**）


## 3. 装进项目会发生什么

### 3.1 最重要的一个行为：默认就要认证

**现在讲本篇最需要你记住的一件事。**

**Spring Security 一旦出现在项目的 classpath 上**（哪怕你一行配置都没写），**它就会自动装上一道关卡**——**而且默认要求"每个请求都要认证"**。

**这个"默认严格"是刻意的设计**，背后的原则叫 **fail-closed（失败即关闭）**：**不确定的时候，选择"拒绝"。**

**为什么这么设计？** 因为它是一个**刻意的取舍**：

| 如果默认放行 | 如果默认要认证 |
|------------|--------------|
| 你"忘了配规则" = **接口对所有人开放** | 你"忘了配规则" = **接口谁都进不去** |
| **静默的风险**——可能几个月后才发现被拖库 | **响亮的报错**——你**立刻**发现，上线前必然修 |
| ❌ | ✅ |

**判据一句话**：

> **安全代码里，"放行"的错误是静默的，"拒绝"的错误是响亮的。**
> **宁可响亮地坏掉，也不要静默地泄露。**

**这条原则在本系列还会出现很多次**——**记住它，后面到处都是它的变体。**

**但要注意一个细节**：**"默认要认证"不等于"默认返回 403"**——**而是"默认要求你证明身份，证明不了就拒绝"**。**具体返回 401 还是 403，取决于"框架有没有可用的认证方式"**（§3.3 讲）。

**而且 Boot 还做了一件"贴心"的事**——**自动造了一个临时账号**（§3.2 会看到）。**所以"默认状态"不是"完全用不了"，而是"你得先知道那个临时账号"。**

### 3.2 亲手验证：装上它之后接口打不开了

**空口说不如跑一遍。**

**第一步**：在你的 `pom.xml` 里加上这个依赖（**这一个依赖就够了**）：

```xml
<!-- 需在 pom.xml 中添加依赖（版本由 Spring Boot 4.1.0 parent 管理，不用写 version） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-security</artifactId>
</dependency>
```

**这一个依赖带来了什么**：

| 内容 | 用途 |
|------|------|
| `spring-security-config` | `ServerHttpSecurity`（配置安全链用的类） |
| `spring-security-web` | `SecurityWebFilterChain`（过滤器链本体） |
| `spring-security-core` | `Authentication` / `AuthorizationDecision` 等核心对象 |
| `spring-security-crypto` | `PasswordEncoder` / BCrypt（08 篇讲） |

> **术语前缀**：**starter** = Spring Boot 的"依赖套餐"。加一个坐标，它帮你把一整套相关依赖都拉进来。

**第二步**：什么都不配，直接启动，然后打 §1.1 那个 `/ping`。

**你会看到**（实测输出）：

```text
HTTP/1.1 401 Unauthorized
WWW-Authenticate: Basic realm="Realm"
Cache-Control: no-cache, no-store, max-age=0, must-revalidate
Pragma: no-cache
Expires: 0
X-Content-Type-Options: nosniff
X-Frame-Options: DENY
X-XSS-Protection: 0
Referrer-Policy: no-referrer
content-length: 0
```

**同一个接口、同一段代码、同样的 curl**——**只因为 classpath 上多了 Security，返回从 200 变成了 401。**

**注意这一堆响应头**：`X-Frame-Options`、`X-XSS-Protection`、`Referrer-Policy`。**它们不是你的 WebFlux 加的，是 Spring Security 加的**——**这是"Security 介入了"的最直接证据**。

**同时注意启动日志里会多出这么一行**（实测）：

```text
Using generated security password: cf9cb9ba-cc8a-4fbb-b923-848ae0afa15f
```

**这一行必须解释**——**它是理解"默认行为"的钥匙**：

**Spring Boot 检测到 classpath 上有 Security，但你没有配任何用户**，于是**自动帮你造了一个**：

| 项 | 值 |
|----|-----|
| 用户名 | **`user`**（固定） |
| 密码 | **启动时随机生成**，打印在日志里 |

**所以你其实"能用"这个系统**——**用 `user` + 日志里那串密码就能访问**。**验证一下**：

```bash
curl -i -u "user:cf9cb9ba-cc8a-4fbb-b923-848ae0afa15f" http://localhost:8081/ping
```

```text
HTTP/1.1 200 OK
Content-Type: text/plain;charset=UTF-8

pong
```

**200，拿到了 `pong`。**

**这个"自动生成的账号"是个非常重要的信号**：

> **框架不是在"刁难你"，它在说："你要么用我的临时账号，要么告诉我真实用户从哪来。"**

**§3.2 那个 401 就是这样来的**——**框架已经启用了一种认证方式（HTTP Basic），只是你不知道账号密码而已。**

**那为什么不用这个自动账号？** 因为它**每次重启都会变**（随机生成），**而且只有两个角色**（`USER`），**没法承载你的业务权限模型**。**它的存在是为了"让你能启动起来"，不是给你生产用的。**

> **好奇这个账号是怎么被造出来的？** 那是 Spring Security 的“默认用户”机制——**第 08 篇会把它背后的 `UserDetails` / `PasswordEncoder` / `ReactiveUserDetailsService` 全部讲开**。现在你只要知道“有这么个临时账号”就够了。

### 3.3 为什么是 401 而不是 403

**这一节需要先分清两种情形——它们的表现不同，原因也不同。**

**情形一：只有 `spring-boot-starter-security`（默认情形）**

**Boot 自动启用了 HTTP Basic**（就是 §3.2 那个自动账号），所以：

```text
没带凭证  →  401 + WWW-Authenticate: Basic realm="Realm"
```

**401 的含义是"请带凭证"**——**`WWW-Authenticate` 这个头就是在告诉你"用 Basic 方式认证"**。

**情形二：Security 在，但"没有配置任何认证入口点"**

如果你的依赖组合让框架**没有可用的认证方式**（比如引入了 `spring-boot-starter-oauth2-resource-server`，它会传递引入 Security，同时改变默认行为），那么未认证时**框架不知道该拿什么"挑战"你**——**于是直接返回 403**：

```text
没带凭证  →  403 Access Denied
```

**两种情形的对照**：

| | 有认证入口点（情形一） | 没有认证入口点（情形二） |
|---|---|---|
| 响应 | **401** + `WWW-Authenticate` | **403** |
| 含义 | "请带凭证"——**我知道该怎么让你证明** | "拒绝"——**我不知道该怎么让你证明** |
| 客户端该做 | **带上凭证重试** | 重新登录也没用（**没入口可登**） |

**这个差别（401 vs 403）是第三篇的核心内容**。**现在你只需要记住**：

> **401 和 403 语义完全不同。401 是"你是谁我不知道"，403 是"我知道你是谁但你不能干这个"。混用会让客户端无法正确处理。**

> **术语前缀**：**认证（Authentication）** = "你是谁"；**授权（Authorization）** = "你能做什么"。**两个词都是 A 开头，概念完全不同**——本系列后面每一篇都建立在这个区分上。

### 3.4 三条实验

**文件路径**：`src/test/java/test/test26/test/Test01.java`

```java
package test.test26.test;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * 本篇的验证类：3 个 @Test，每个对应一个 HTTP 场景。
 *
 * ★ RANDOM_PORT = 真的起一个 Netty 服务（随机端口），
 *   只有这样过滤器链才真实生效 —— 这是"看到真状态码"的前提。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test01 {

    private final WebTestClient client;

    // ★ RANDOM_PORT 启动后，Spring 把实际端口回填到 local.server.port
    public Test01(@Value("${local.server.port}") int port) {
        this.client = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .build();
    }

    /** 打印状态码与响应体 —— 本系列每个实验都用它 */
    private void show(String label, WebTestClient.ResponseSpec spec) {
        spec.expectBody(String.class).consumeWith(res -> {
            System.out.println(label);
            System.out.println("  状态码 = " + res.getStatus().value());
            System.out.println("  响应体 = " + res.getResponseBody());
        });
    }

    @Test
    void test01() {
        show("GET /ping（不带任何凭证）",
                client.get().uri("/ping").exchange());
    }

    @Test
    void test02() {
        show("GET /ping（带上错误的 HTTP Basic 凭证）",
                client.get().uri("/ping")
                        .headers(h -> h.setBasicAuth("user", "wrong-password"))
                        .exchange());
    }

    @Test
    void test03() {
        show("GET /not-exist（连不存在的路径也被拦）",
                client.get().uri("/not-exist").exchange());
    }
}
```

**配套配置**：`src/main/resources/application-test26.yaml`

```yaml
server:
  port: 0                    # ★ 0 = 由系统分配空闲端口（配合 RANDOM_PORT）

spring:
  autoconfigure:
    exclude:
      # ★ 关掉与本系列无关的自动配置，否则上下文起不来（每个项目排除项不同）
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
```

**还需要一个启动类** `src/main/java/test/test26/ApplicationTest26.java`：

```java
package test.test26;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 本系列工程的启动类 —— 放在包根（test.test26），组件扫描覆盖下面所有子包。
 *
 * ★ 它为什么要放包根、为什么要有个启动类：
 *   ① 测试类上的 @SpringBootTest 会从自己的包向上找 @SpringBootConfiguration，
 *      找到这个类才会用它来建上下文；
 *   ② 包根 = 扫描起点，所以 controller/ service/ config/ 这些子包才会被扫到。
 *   换句话说：没有它，你写的 Controller 不会被注册，测试起来是 404。
 */
@SpringBootApplication
public class ApplicationTest26 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationTest26.class, args);
    }
}
```

**跑这三个，你会看到**（实测）：

| 实验 | 请求 | 实测结果 | 说明 |
|------|------|---------|------|
| `test01` | 不带任何凭证 | **401** + `WWW-Authenticate: Basic` | **默认要认证**在工作 |
| `test02` | 带**错误的** Basic 凭证 | **401** | 凭证不对 |
| `test03` | 打不存在的路径 | **401** | **连 404 都轮不到** |

**`test03` 说明了关卡的"位置"**：**它在你业务代码之前**，所以**连"这个路径不存在"这件事都还没轮到判断，就先被拦了**。

**对比一下"用对密码"的情形**（§3.2 验证过）：

```text
带对凭证（user + 日志里的密码）  →  200  pong
```

**三个实验合起来，就是"默认行为"的完整画像**：

> **装上 Security 之后，默认状态是"每个请求都要认证"——你可以用那个临时账号进去，但它不是给生产用的。**

> **一问自查**：装上 Spring Security 后什么都不配，接口会返回什么？启动日志里那行 `Using generated security password` 是什么意思？（答不上 → 回看 §3.2：**401**；那行说明**框架自动造了个 `user` 账号**，密码随机生成）


## 4. 那我该怎么让它跑起来

### 4.1 四条路

**现在你知道了"为什么会 403"。接下来的问题是：怎么放行？**

**有四条路，代价完全不同**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    P["想让接口能访问"] --> Q{"你的目标是什么？"}
    Q -->|"我要用 Security<br/>建真实的安全体系"| B["✅ 解法 B：自定义安全链<br/>（本系列 01-03 篇教这个）"]
    Q -->|"我在学别的东西<br/>Security 是干扰项"| A["解法 A：让 Security 不介入"]
    Q -->|"我用不到这个依赖"| C["解法 C：去掉依赖"]
    Q -->|"临时验证用"| D["⚠️ 解法 D：通配放行<br/>（绝不能上生产）"]

    style B fill:#c8e6c9
    style A fill:#fff9c4
    style D fill:#ffcdd2
```

### 4.2 解法 B（推荐）：自定义安全链

**这是唯一"学到了东西且能上生产"的路**——**它是本系列 01-03 篇的全部内容**。

**先给你看它长什么样**（**看不懂没关系，下 00 篇会逐行讲**）：

**文件路径**：`src/main/java/test/test26/config/SecurityConfig.java`

```java
package test.test26.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

/**
 * 安全链配置 —— 用一个"你自己说了算的"过滤器链，
 * 覆盖掉框架的"拒绝一切"兜底链。
 */
@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http) {
        return http
                // ① 关掉 CSRF（学习态；什么时候能关见 01 篇）
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                // ② 声明授权规则：/ping 放行，其余要认证
                .authorizeExchange(ex -> ex
                        .pathMatchers("/ping").permitAll()      // 放行
                        .anyExchange().authenticated())          // 兜底要认证
                .build();
    }
}
```

**配上它之后，`/ping` 会返回 200**——**因为你在第一条规则里明确说了"放行"**。

**注意第 ② 段最后那行 `anyExchange().authenticated()`**——**这就是"从默认拒绝里开口子"的模式**：

> **你自己写的每一条规则，都是在"默认拒绝"的基础上开一个明确的口子。**

**这个思维方式很重要**——**你写配置时应该问"我开了哪些口子"，而不是"我配了哪些规则"**。

### 4.3 其他三条路

**解法 A：让 Security 不介入**

在 `application.yaml` 里排除它的自动配置：

```yaml
spring:
  autoconfigure:
    exclude:
      # ★ 必须是这个真实类名 —— 写错会静默失效（Spring 找不到类时只是忽略，不报错）
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
```

**适用**：你在学别的技术，Security 完全是干扰项。
**代价**：Security 的所有能力都没了。**这不是"解决问题"，是"绕开问题"**。
**坑**：类名写错**不报错**。验证方法是看响应头——**Security 的特征头（`X-Frame-Options` 等）消失了才说明真生效**（§3.2 那串头就是指纹）。

**解法 C：去掉依赖**

把 `spring-boot-starter-security` 从 `pom.xml` 移除。**根因解法**，但**前提是你确认没有别处依赖它**（比如 `spring-boot-starter-oauth2-resource-server` 会传递引入它）。

**解法 D：通配放行（反模式）**

```java
.authorizeExchange(ex -> ex.anyExchange().permitAll())    // ⚠️ 别这么写
```

**这一行等于整站不设防**，而且**它看起来像"配置了"**（有 `authorizeExchange`、有 `permitAll`），代码评审时很容易被漏掉。
**唯一合理的用法**：临时二分定位"到底是不是 Security 拦的"——**验证完立刻改掉**。

### 4.4 四条路的决策表（随身携带）

| | A. 排除自动配置 | **B. 自定义链（推荐）** | C. 去依赖 | D. 通配放行 |
|---|---|---|---|---|
| **改哪** | yaml | Java 配置类 | pom.xml | Java 配置类 |
| **效果** | Security 完全不介入 | 安全策略你说了算 | Security 消失 | 全放行 |
| **能上生产吗** | ❌（没安全能力） | ✅ | 视情况 | ❌ |
| **适用场景** | 学别的东西时排除干扰 | **所有真实项目** | 确认无依赖时 | 临时二分定位 |
| **风险** | 类名写错静默失效 | 无 | 别处编译不过 | **忘了改 = 事故** |

**一句话记住**：

> **加上 Security 依赖 = 签了一份"默认拒绝"的合同。你写的每条授权规则，都是在合同上开一个明确的口子。**


## 5. 我们走到了哪

### 5.1 知识点清单

| 概念 | 一句话 | 在哪验证的 |
|------|--------|-----------|
| **Spring Security 解决什么** | 把"谁能访问什么"从每个接口里抽出来 | §1.2 / §1.3 |
| **为什么必须抽出来** | 写在接口里会：**重复、会漏、不统一** | §1.2 |
| **怎么抽的** | **插在请求链路里**（一个 `WebFilter`），不是让业务代码调用 | §2.1 |
| **三条好处** | 不可能漏 / 业务代码干净 / 改一处全局生效 | §2.2 |
| **默认要认证（fail-closed）** | 装上依赖就默认"每个请求都要认证"——**刻意的设计** | §3.1 / §3.2 |
| **为什么这么设计** | 安全的错误应该**响亮**（打不开）而不是**静默**（裸奔） | §3.1 |
| **自动生成的临时账号** | Boot 自动造 `user` + 随机密码，**打印在启动日志**——不是给生产用的 | §3.2 |
| **Security 介入的指纹** | **`X-Frame-Options` 等响应头**是它加的 | §3.2 |
| **401 vs 403** | 401 = 有认证入口点但你没带凭证；403 = 没有入口点可挑战 | §3.3 |
| **认证 vs 授权** | 认证 = 你是谁；授权 = 你能做什么 | §3.3 |
| **关卡在业务之前** | 连"路径不存在"都轮不到判断——`test03` 得 401 不是 404 | §3.4 |
| **四条解法** | A 排除 / **B 自定义链（推荐）** / C 去依赖 / D 通配（反模式） | §4 |

### 5.2 合上书自测

1. Spring Security 要解决的核心问题是什么？（§1.3）
2. 把权限检查写在每个接口里，有哪三个问题？第三个为什么最难发现？（§1.2）
3. Spring Security 是怎么"插进"请求链路的？为什么这种设计比"让业务代码调用"好？（§2.1 / §2.2）
4. 装上依赖什么都不配，接口会返回什么？启动日志里那行 `generated security password` 是什么？（§3.1 / §3.2 / §3.3）
5. 怎么判断"Security 有没有介入"？看什么响应头？（§3.2）
6. 403 和 401 分别是什么意思？客户端该做什么？（§3.3）
7. 四条解法里哪条是唯一"能上生产"的？为什么"通配放行"看起来像配置了但其实是反模式？（§4.1 / §4.3）

### 5.3 一句话收束

> **Spring Security 把你的安全决策从代码里搬到了一个地方，然后默认把门关上——它逼你说清楚"谁能进"，而不是让你事后才发现"谁都能进"。**

### 5.4 下一钩子

你已经知道要"自己写一条安全链"了。但那条链到底是什么？

一个请求进来，**在到达你的 Controller 之前，究竟穿过了哪些环节**？为什么你自己写的过滤器有时候"抢"不过 Security 的过滤器？

**下 00 篇**：[01-过滤器链：请求进来之后发生了什么](01-过滤器链：请求进来之后发生了什么.md) —— 把安全链拆开，看它内部的 21 个槽位、顺序是怎么定的、以及你的自定义 `WebFilter` 该站在哪一格。


## 延伸阅读

> **想深入？→ [教程 11-企业级架构主干/12-安全与权限控制]**：Agent 系统特有的安全模型（输入安全 / 执行安全 / 输出安全）——**那是"AI 应用的安全"，本篇是"Web 应用的安全基础设施"**，两者互补。

## 变更史

- **2026-10-04 新建**：本系列从零开始的第一篇。`WebFilter` 机制、`ServerHttpSecurity` 早期形态、默认拒绝行为均经本地 jar `javap` 实证 + `/tmp` 最小工程实跑验证。
- **2026-10-04 修订**：代码组织结构由「全部代码放 `src/test/java/test/security/`」改为「主代码 `src/main/java/test/test26/` + 测试类 `src/test/java/test/test26/test/`」——对齐真实工程形态（Controller/Service/Filter/配置类是主代码，只有"跑一下看结果"的东西才进 src/test）。同批统一：包名 `test.security.*` → `test.test26.*`、启动类 `SecurityLabApplication` → `ApplicationTest26`（移入包根）、profile `security` → `test26`、配置移到 `src/main/resources/application-test26.yaml`。
