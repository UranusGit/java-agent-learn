# Boot 自动装配：分组注册与按组配置

> **定位**：本篇把 01 篇的手工装配升级成 Boot 4.1 的工程化形态——`@ImportHttpServices` 一个注解注册一组契约、`spring.http.serviceclient` 一段 YAML 配一组地址与超时，多下游服务不再各写配置类。本篇还包含**全夹唯一的实测级深坑**：按组超时在 Boot 4.1.0 的真实行为与对策（端到端实测 + 源码级根因链，网上资料查不到）。读者画像：初学者起步的 Java 开发者（已跑通 01 篇）。前置阅读：[教程 28-HttpExchange声明式客户端/04-错误处理与状态码工程]。所有配置键与装配行为以本地 Boot 4.1.0 jar 源码与实测为准。

## 1. 从手工装配到分组治理：为什么需要升级

01 篇的手工装配在单客户端时代很好用，但下游服务一多就露出疲态：调用户服务一套 `WebClient`+`WebClientAdapter`+`builderFor`，调订单服务再抄一套，调模型服务再抄一套——**装配代码 N 倍复制，baseUrl 与超时散落在 N 个配置类里**，想统一改超时策略要翻遍工程。更本质的问题是：这些配置本质是**环境相关数据**（测试/预发/生产地址不同），写在代码里每次换环境都要发版。

Boot 4.x 的答案是把这套装配收进两个官方机制：**分组注册**（Spring 侧，`@ImportHttpServices`：声明哪些契约属于哪个组）+ **按组配置**（Boot 侧，YAML：每组一套地址/超时/客户端类型）。分工一句话：**注解管"谁和谁一组"，YAML 管"每组怎么跑"**。

## 2. 前置：先补一个依赖

实证环境的一个关键事实：**`spring-boot-starter-webflux` 并不携带自动配置模块**。自动装配的提供者是两个独立 artifact（Boot 4 模块化拆分的产物，jar 实证）：

| artifact | 提供什么 | 你的场景选哪个 |
|---|---|---|
| `spring-boot-webclient` | 响应式侧自动配置（`ReactiveHttpServiceClientAutoConfiguration`，@since 4.0.0） | **WebFlux 工程选这个** |
| `spring-boot-restclient` | 阻塞侧自动配置（`HttpServiceClientAutoConfiguration`，同构） | Servlet 栈选这个 |

pom 添加（版本由 Boot parent 管理，不写 version）：

```xml
<!-- pom.xml：Boot 4.1 parent 之下；声明式 HTTP 客户端（响应式侧）自动配置模块 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-webclient</artifactId>
</dependency>
```

不加它直接用 `@ImportHttpServices` 会怎样？分组能注册（那是 spring-web 的能力），但**没有任何组适配器给组配置底层客户端**——`clientType = WEB_CLIENT` 的组找不到执行引擎，启动失败。这就是"加依赖"这一步的语义：**注解来自框架，装配靠 Boot 模块**。

## 3. `@ImportHttpServices` 全属性规格

`org.springframework.web.service.registry.ImportHttpServices`（Spring 7.0 新增；标在 `@Configuration` 类上；**可重复**——一个类上标多个即注册多个组，javap + 源码 javadoc 实证）：

| 属性 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `value` / `types` | `Class<?>[]` | `{}` | 组内契约接口清单（互为 `@AliasFor` 别名）——显式列举 |
| `group` | String | `"default"`（`HttpServiceGroup.DEFAULT_GROUP_NAME`） | 组名：按组配置与按组取代理的钥匙 |
| `basePackages` | `String[]` | `{}` | 包扫描探测契约接口（含类型或方法级 `@HttpExchange` 的接口） |
| `basePackageClasses` | `Class<?>[]` | `{}` | 同上的类型安全变体（取其所在包） |
| `clientType` | `HttpServiceGroup.ClientType` | `UNSPECIFIED` | 组用哪族引擎：`REST_CLIENT`（阻塞）/ `WEB_CLIENT`（响应式）/ `UNSPECIFIED`（默认按 RestClient 处理，可全局改默认值） |

注册后发生两件事（源码实证）：① 每个契约接口的**代理直接注册为 Bean**——`@Autowired` 按接口类型注入即可；② 容器里出现一个 **`HttpServiceProxyRegistry`** Bean——按组取代理的总登记处，规格如下：

| `HttpServiceProxyRegistry` 方法 | 作用 |
|---|---|
| `<P> P getClient(Class<P>)` | 按契约类型取代理（全局唯一组时） |
| `<P> P getClient(String group, Class<P>)` | 按组名取代理（同契约多组时必用） |
| `Set<String> getGroupNames()` | 已注册的组名清单 |
| `Set<Class<?>> getClientTypesInGroup(String)` | 组内契约清单（诊断用） |

**用注解还是用 registry？** 常规业务注入代理 Bean（类型安全、测试可替换）；框架型代码（按配置动态路由到不同下游）才用 registry 按名取用。

### 3.1 实测改造：01 篇工程接入自动装配

三处改动（对照实证工程真实提交）：

```java
// demo.httpx/Application.java（改动：加一行注解，替换手工配置类）
// Spring Framework 7.0.8 / Spring Boot 4.1.0
@SpringBootApplication
@ImportHttpServices(group = "user-api", types = UserApiClient.class,
        clientType = HttpServiceGroup.ClientType.WEB_CLIENT)   // 响应式引擎组
public class Application {
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
```

```yaml
# src/main/resources/application.yaml（新增：按组配置）
spring:
  http:
    serviceclient:
      user-api:                     # 键 = 组名，与注解的 group 逐字对应
        base-url: http://localhost:18081
        connect-timeout: 1s
        read-timeout: 500ms
```

`SmokeRunner` 不用改——注入 `UserApiClient` 的代码原样工作（Bean 换了生产者，契约没变；这正是"面向契约编程"的红利）。

✅ **立即验证**（场景句：删掉 `UserClientConfig` 重启，问它"没有手工装配你还跑得动吗"）——启动日志三行冒烟输出与 01 篇完全一致（`[1] get(1) = UserDto[id=1, ...]` 等），`base-url` 从 YAML 生效。看到 `NoSuchBeanDefinitionException` 回查三点：注解是否加了、依赖是否补了、组名是否逐字一致。

❓ 一问自查：`@ImportHttpServices` 与 01 篇手工装配能同时用于同一个契约接口吗？（答：不能——两个生产者产同类型 Bean，容器冲突；一个工程选一种为主。）

## 4. 按组配置全属性表

`spring.http.serviceclient.<组名>.*` 的可用属性（Boot 4.1.0 `HttpClientProperties` 类 javap 实证；**注意网传的 `spring.http.service.client` 是错误形态**——本键名以 bind 源码为准，一个横跨 4.0/4.1 的属性漂移坑，§7.3 详述）：

| 属性 | 类型 | 作用 | 缺省行为 |
|---|---|---|---|
| `base-url` | String | 组公共地址：契约相对路径都拼在它后面 | 未配则契约必须带完整地址 |
| `connect-timeout` | Duration | TCP 连接超时 | 跟随底层默认 |
| `read-timeout` | Duration | 响应等待超时（底层映射为 reactor-netty `responseTimeout`） | 跟随底层默认（通常无超时！） |
| `default-header` | Map<String, List<String>> | 组级默认请求头（如统一的 `X-Client`） | 无 |
| `apiversion.default-version` / `apiversion.insert` | String | 组级 API 版本与插入方式（Spring 7 API 版本化的配置侧） | 无 |
| `redirects` | `HttpRedirects` 枚举：`FOLLOW_WHEN_POSSIBLE`/`FOLLOW`/`DONT_FOLLOW`（javap 实证） | 跟随重定向策略 | `FOLLOW_WHEN_POSSIBLE` |
| `ssl.bundle` | String | 挂 SSL Bundle（证书治理） | 无 |
| `cookie-handling` | `HttpCookieHandling` 枚举：`ENABLE_WHEN_POSSIBLE`/`ENABLE`/`DISABLE`（javap 实证） | Cookie 策略 | 不启用 |

两个工程级提醒：① `read-timeout` **必须显式配**——底层默认不设响应超时，意味着对端挂起时你的调用无限等待，这是生产事故的经典来源；② Duration 写法支持 `500ms`/`2s`/`1m`。另有一个**全局层**：`spring.http.clients.*`（注意复数，Boot 4 新前缀，`HttpClientsProperties` 实证）对所有 HTTP 客户端生效——它与按组层的关系正是下一节深坑的入口。

## 5. 装配原理：注解与自动配置的两级协作

`@ImportHttpServices` 与 Boot 自动配置是**接力关系**，一张图看清（全部条件注解源码实证）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart TB
    A["你的注解<br/>@ImportHttpServices(group=user-api,<br/>clientType=WEB_CLIENT)"] -->|"① 按组注册契约<br/>生成代理 Bean"| B["HttpServiceProxyRegistry<br/>+ UserApiClient 代理 Bean"]
    B -->|"② 条件满足：<br/>容器里存在 Registry"| C["Boot 自动配置<br/>@ConditionalOnBean(HttpServiceProxyRegistry)<br/>@ConditionalOnClass(WebClientAdapter)"]
    C -->|"③ 注册两个组配置器"| D1["Properties 配置器<br/>order=最高优先级（先跑）<br/>读 YAML 按组建 WebClient"]
    C --> D2["Customizer 配置器<br/>order=0（后跑）<br/>应用容器里的 WebClientCustomizer"]
    D1 --> E["组适配器<br/>WebClientHttpServiceGroupAdapter<br/>builder.build() → WebClientAdapter"]
    D2 --> E
    E --> F["代理 Bean 接上引擎<br/>可注入、可调用"]
```

读图要点：**①② 是你的代码触发的**（注解注册）；**③④ 是 Boot 模块补位的**（探测到 Registry 才接管装配）——两级缺一即启动失败。组配置器执行顺序是理解 §7 深坑的钥匙：Properties 配置器（最高优先级）先跑，Customizer 配置器（order=0）后跑，**后跑者的改动覆盖先跑者**。

## 6. ★ 实测深坑：按组超时被全局 connector 覆盖

这是本夹最值钱的一节——一个网上查不到、只有端到端实测才能发现的 Boot 4.1.0 真实行为。按现象 → 排查 → 根因 → 对策四段讲。

### 6.1 现象

§3.1 的 YAML 里配了 `read-timeout: 500ms`，调用一个 sleep 2 秒的接口——**等满 2 秒正常返回，超时没生效**。改成配全局 `spring.http.client.read-timeout: 500ms`——**依然不生效**。

### 6.2 排查：三步白盒二分

按"先实证后结论"逐层排除（排查过程浓缩为三步，方法论回指 CLAUDE.md 运行时排错条目）：

1. **connector 层白盒**：绕过全部 Spring 配置，手工构造 `HttpClientSettings(readTimeout=500ms)` → `ClientHttpConnectorBuilder.reactor().build(settings)` → 请求慢接口——**631ms 抛 `ReadTimeoutException`**。机制正常，排除底层；
2. **配置层白盒**：用与 Boot 源码逐字相同的 `Binder.bind("spring.http.serviceclient", ...)` 绑定 YAML——`readTimeout=PT0.5S` 绑定成功。配置正常，排除键名与绑定；
3. **装配层观测**：注入 `HttpServiceClientProperties` 打印容器内的真实值（`readTimeout=PT0.5S` ✓），注册一个自定义 `WebClientHttpServiceGroupConfigurer`（order 最低、手工设 500ms connector）——**超时立刻生效**。证据链闭合：配置器链会执行、手工 connector 能生效，唯独 Boot 自带的按组配置器设置的 connector 被人改掉了。

### 6.3 根因：一条完整的覆盖链（源码逐行实证）

把三个源码事实串起来，真相是**后跑的配置器把先跑的配置器覆盖了**：

1. Boot 自动配置注册了全局 `ClientHttpConnector` Bean（`ReactiveHttpClientAutoConfiguration`，@Lazy——按全局 `spring.http.clients.*` 构建，你没配全局超时则它**没有** readTimeout）；
2. `WebClientAutoConfiguration` 里有个 `WebClientCustomizer` Bean（@Order(0)）：内容就一行——`builder.clientConnector(全局ClientHttpConnector)`，**把全局 connector 装到任何它遇到的 WebClient.Builder 上**；
3. 组配置器执行顺序：**Properties 配置器（order 最高，先跑）** 按组设好了带 500ms 的 connector 与 base-url → **Customizer 配置器（order=0，后跑）** 把上面那个 customizer 应用到组 builder → **`clientConnector(全局connector)` 覆盖了按组 connector**。

`WebClient.Builder.clientConnector()` 是覆盖语义（最后调用者赢），于是：**base-url/default-header 不受影响（customizer 只动 connector），而按组 connect-timeout/read-timeout 全部被全局 connector 冲掉**——完美解释全部现象：base-url 生效、按组超时失效、自定义配置器（跑在 order=0 之后）一设就灵。

用一个类比记住它：**分店先贴了自己的价目表（按组配置），总部随后又贴了一张总表（全局 connector），把分店那张盖住了**——但分店的地址牌（base-url）总部没动，所以地址是对的、价格（超时）是总部的。类比到此为止：这不是官僚问题而是装配顺序问题，解法就是"让分店最后贴"。

### 6.4 对策：自定义组配置器最后落锤（实测生效）

让自定义配置器排在 Customizer 配置器（order=0）**之后**，用按组设置重新装 connector：

```java
// demo.httpx.config/GroupTimeoutFixConfig.java（对策：按组超时的可靠落法）
// Spring Framework 7.0.8 / Spring Boot 4.1.0
@Configuration
public class GroupTimeoutFixConfig {

    @Bean
    public WebClientHttpServiceGroupConfigurer groupTimeoutFixer() {
        return new WebClientHttpServiceGroupConfigurer() {
            @Override
            public int getOrder() {
                return 100;   // 必须大于 0：排在 Boot 的 Customizer 配置器之后，最后落锤
            }

            @Override
            public void configureGroups(Groups<WebClient.Builder> groups) {
                groups.forEachClient((group, builder) -> {
                    HttpClientSettings settings = new HttpClientSettings(null, null,
                            Duration.ofSeconds(1), Duration.ofMillis(500), null, null);  // connect=1s, read=500ms
                    builder.clientConnector(ClientHttpConnectorBuilder.reactor().build(settings));
                });
            }
        };
    }
}
```

实测结果：`[6] 超时验证：异常 = WebClientRequestException / cause = io.netty.handler.timeout.ReadTimeoutException`——按组超时恢复生效。生产化时把 `HttpClientSettings` 从 `HttpServiceClientProperties`（可注入，public `get(group)`）按组读取，即可保留 YAML 配置体验。

### 6.5 深坑的三条沉淀

1. **属性名认源码不认网文**：`spring.http.serviceclient`（按组，bind 源码实证）与 `spring.http.clients`（全局，复数，`HttpClientsProperties` 实证）——搜索结果里的 `spring.http.service.client` 形态在 4.1.0 不存在；
2. **配置生效要跑通"值→行为"的闭环验证**：base-url 生效不等于同节点的 read-timeout 生效（覆盖只发生在 connector 维度）——**逐属性验证，不类推**；
3. **order 是装配层的权力谱系**：最高优先级先跑会被 order=0 覆盖——接手任何"配了不生效"问题，先画配置器的执行顺序图。

## 7. 适用场景与不适用场景

**适用**：

- 多下游服务、每组不同地址/超时策略的微服务架构——分组治理的主场；
- 地址随环境切换（YAML 承载环境差异，代码零改动）；
- 组内契约批量注册与按组统一取用（registry）。

**不适用**：

- **运行期动态地址**（注册中心下发、实例漂移）——`base-url` 虽是配置但非动态刷新，此类场景仍归 WebClient（00 篇判据不变）；
- 深度定制单客户端行为（拦截器链、编解码微调）——Customizer 能覆盖一部分，更细的走 01 篇手工装配；
- 注意本节的**已知深坑**（§6）：按组超时在 4.1.0 需对策代码——升级 Boot 后先回归测试超时行为再下线对策。

## 8. 小结

- 自动装配两级协作：`@ImportHttpServices`（注册分组代理 Bean + Registry）+ Boot 模块自动配置（按组配底层客户端）——依赖要先补 `spring-boot-webclient`（WebFlux 栈）；
- 注解五属性（types/group/basePackages/clientType…），组代理直接可注入，`HttpServiceProxyRegistry` 按组取用；
- 按组配置 `spring.http.serviceclient.<组名>.*`：base-url/connect-timeout/read-timeout/default-header/apiversion/ssl——**read-timeout 必须显式配**；
- **4.1.0 实测深坑**：Customizer 配置器（order=0）会把全局 `ClientHttpConnector` 装回组 builder，按组超时被覆盖失效；对策 = 自定义组配置器 order>0 最后落锤（实测生效）；
- 方法论沉淀：白盒二分（connector 层→配置层→装配层）+ 配置逐属性闭环验证。

**合上书自测**：

1. `@ImportHttpServices` 的 `clientType` 三态各是什么？`UNSPECIFIED` 默认走哪族引擎？（§3）
2. 为什么 starter-webflux 环境直接用自动装配会失败？缺的是什么？（§2/§5）
3. 按组超时失效的根因链是哪三步？为什么 base-url 不受影响？（§6.3）
4. 对策配置器的 order 为什么必须大于 0？（§6.4）
5. `spring.http.serviceclient` 与 `spring.http.clients` 分别管什么？哪个是复数？（§4/§6.5）

**下一钩子**：装配与错误处理都齐了，最后一块拼图是"生产级标准"——超时预算怎么分层设计、重试与幂等怎么不翻车、每次调用怎么自动带上指标与链路追踪、以及你文档体系里项目篇的跨包通信范式如何与今天所学对齐。收官篇见。
