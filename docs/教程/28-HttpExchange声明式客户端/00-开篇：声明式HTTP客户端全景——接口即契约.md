# 开篇：声明式 HTTP 客户端全景——接口即契约

> **定位**：本篇是教程 28 夹的开篇全景图——讲清楚声明式 HTTP 客户端（`@HttpExchange`，Spring 官方叫法是 **HTTP Interface，HTTP 接口客户端**）是什么、解决什么问题、和你已经会的 WebClient 是什么关系、为什么 Boot 4.1 时代它是微服务间调用的首选姿势。读者画像：初学者起步的 Java 开发者（会用 Spring Boot 写 Controller，但对"怎么优雅地调用别人的接口"还没系统学过）。前置阅读：[教程 03-WebFlux与响应式编程/00-WebFlux从零入门]（知道 WebClient 这个词即可，不要求熟练）。读完本篇你将拿到一张完整地图——后面 6 篇全在填这张图的格子。

## 1. 一句话认识：它是什么

**声明式 HTTP 客户端 = 你只写一个 Java 接口（方法签名 + 注解描述"调哪个接口、传什么"），运行时 Spring 自动生成实现类，替你把方法调用翻译成 HTTP 请求发出去、把响应翻译回方法返回值**。这套机制的核心是 `@HttpExchange` 注解（Spring Framework 6.0 引入，官方名字叫 **HTTP Interface**），7.0 起补齐了分组注册与按组配置，配合 Spring Boot 4.1 成为微服务间 HTTP 调用的官方首选。

用一张面单类比先立住：**契约接口就像一张快递面单**——收件地址（URL 路径）、内件说明（参数）、配送要求（请求头、超时）全都印在单子上；你把单子递给跑腿员（Spring 生成的代理对象），他负责拨号、上门、取件、把回执带回来。你从没写过"怎么走路、怎么敲门"，你只写了"去哪、取什么"。类比到此为止：面单不会校验收件人是否存在（那是错误处理的事，教程 04 篇），跑腿员也不替你做业务判断（拿到回执后的业务逻辑还是你的）。

### 1.1 先看"没有它"的世界：你正在重复写的样板

假设你要调用户服务查一个用户，用 WebClient 手写是这样的：

```java
// 概念代码：手写式调用（对照用，不是本夹推荐的形态）
public UserDto getUser(Long id) {
    return webClient.get()                          // ① HTTP 方法
            .uri("/api/users/{id}", id)             // ② URL 模板 + 参数
            .retrieve()                             // ③ 发出并准备接响应
            .bodyToMono(UserDto.class)              // ④ 反序列化成对象
            .block();                               // ⑤ 同步等结果
}
```

五行里只有"调哪个接口、传什么"（①②）是你的业务意图，③④⑤全是**搬运手续**——每个接口方法都要重抄一遍。方法一多，`/api/users/`、`/api/orders/` 各写一套，URL 拼错、方法用错、漏 `.block()` 这些低级错误全埋在手续里。换 RestClient 写又是另一套手续。

声明式把手续抽走，同一个调用变成：

```java
// 契约接口（demo.httpx.client/UserApiClient.java 摘录）
// Spring Framework 7.0.8
@HttpExchange("/api/users")                     // 类型级：本接口所有方法共享的路径前缀
public interface UserApiClient {

    @GetExchange("/{id}")                       // 方法级：GET /api/users/{id}
    UserDto get(@PathVariable Long id);         // 参数自动填进 URL 模板
}
```

URL、方法、参数、返回类型——四件事全写在**签名**上，编译器帮你盯着；实现类整个消失。这就是"**声明式**"三个字的含义：你**声明**要什么，不**编写**怎么拿。

### 1.2 核心转念：接口即契约，代理即实现

初学者最反直觉的一点是：`UserApiClient` 是个接口，没有任何类实现它，为什么能 `userApiClient.get(1L)` 直接调？

转念口诀先立住：**"接口即契约，代理即实现"**——接口本身不干活，它只是一张契约面单；Spring 在启动时用 JDK 动态代理（`java.lang.reflect.Proxy`，按接口生成实现类的机制）造出一个"照单办事"的实现对象，注册成普通 Bean。你注入的 `UserApiClient` 拿到的是这个代理：方法一被调用，代理就按注解把调用翻译成 HTTP 请求。**你面向契约写代码，Spring 替你面向字节写代码**。

这个分层是理解整个机制的总钥匙，后面所有章节都在展开这张图：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "basis", "wrappingWidth": 300, "nodeSpacing": 16, "rankSpacing": 24}}}%%
flowchart LR
    A["契约接口<br/>UserApiClient<br/>只写：调哪、传什么、回什么"] -->|"① createClient(接口) 按契约生成"| B["代理对象<br/>JDK 动态代理<br/>注册成 Bean 供你注入"]
    B -->|"② 每次调用翻译成"| C["HttpRequestValues<br/>一次调用的全部请求要素<br/>方法/URL/头/体"]
    C -->|"③ 交给适配器发车"| D["适配器层<br/>WebClientAdapter / RestClientAdapter<br/>决定用什么车执行"]
    D -->|"④ 底层网络库真正发出"| E["HTTP 服务器<br/>对端微服务"]
    E -.->|"⑤ 响应原路反序列化回返回值"| B
```

读图引导：从上往下是"契约怎么变成请求"的四个台阶——**契约接口**（你写的）→ **代理**（Spring 生成的）→ **HttpRequestValues**（一次调用翻译出的请求要素）→ **适配器**（选择底层执行引擎）→ 真实网络。响应沿虚线原路返回，反序列化成方法声明的返回类型。

### 1.3 易混概念辨析：它不是什么

初学者查资料时最容易把三样东西搅在一起，先划清边界：

- **它不是 OpenFeign**。OpenFeign 是 Netflix/开源社区的声明式客户端（`@FeignClient`），思想相同（接口+注解→代理），但那是第三方生态；`@HttpExchange` 是 Spring 官方原生方案，无额外依赖、与 Spring 生态零胶水。两者能力对照见 §2.2。
- **它不是 RPC 框架**。RPC（如 Dubbo、gRPC）走二进制协议、强约定接口；`@HttpExchange` 走标准 HTTP + JSON，对端可以是任何语言写的任何服务——只要它讲 HTTP。
- **它不是 WebClient/RestClient 的替代品**，而是它们**上面的一层表达**。这是最关键的一层关系，下一节展开。

## 2. 与 WebClient / RestClient 的关系：表达层与执行层

这是本篇最重要的一张认知地图，先说结论再讲为什么：**`@HttpExchange` 管"怎么写"，WebClient/RestClient 管"怎么跑"**。

Spring 的 HTTP 客户端家族分两层：

| 层 | 成员 | 职责 | 你写过它的代码吗 |
|---|---|---|---|
| **表达层**（声明式） | `@HttpExchange` + 代理工厂 | 把接口方法翻译成请求描述 | 本夹要教的 |
| **执行层**（命令式/响应式客户端） | `WebClient`（响应式）、`RestClient`（同步）、`RestTemplate`（老牌同步） | 真正发 HTTP、管连接、收响应 | 教程 04 夹 12 篇学过 WebClient |

两层靠一个**适配器**接起来：`WebClientAdapter` 把 `HttpRequestValues` 交给 WebClient 执行，`RestClientAdapter` 交给 RestClient 执行。所以你学过的 WebClient 知识**一个字都不浪费**——超时、错误码、编解码还是执行层的事；`@HttpExchange` 只是把"每个接口重抄一遍的调用手续"收进了接口签名。

用一个类比收拢：**执行层是交通工具，表达层是派单系统**。WebClient 是灵活的电动车（响应式、非阻塞，适合高并发流式），RestClient 是直达的厢式货车（同步阻塞，简单直接），RestTemplate 是还在路上的老款手排挡（能用但 Boot 4 时代不再首选）。派单系统（`@HttpExchange`）不关心你用什么车——同一张契约面单，换一个适配器就换一种跑法，**接口代码一行不改**。类比到此为止：换车不改的是接口，配置类要跟着换（教程 03 篇专讲适配器选型）。

### 2.1 什么场景该用它，什么场景别用

先给判据再展开（完整适用/不适用清单见 §7）：

- **服务 A 定期调服务 B 的一组固定接口**（微服务间通信、调用第三方开放 API）→ 契约固定、路径固定，声明式收益最大；
- **URL 要运行时动态决定**（比如被调方的地址是注册中心动态下发的）→ 注解里的 URL 是编译期写死的，动态地址该直接用 WebClient（项目 05 的工具服务化正是这么裁定的——工具的 executeUrl 注册时才知道，声明式接口的 URI 是编译期固定的）；
- **一个接口只有一个调用点、一次性的探测脚本** → 直接 WebClient 一行反而更省，不必先立契约。

## 3. 为什么此刻值得学：三条硬理由

**第一条：Boot 4.1 时代它是官方主推的微服务间调用姿势**。Spring Framework 7.0 给这套机制补上了最后一块拼图——分组注册（`@ImportHttpServices`，替代 6.1 时代的 `@EnableHttpClients`）：多个下游服务各编一组，每组独立配 baseUrl、超时、客户端类型；Spring Boot 4.0 起自动配置接手装配。你马上要写的企业级项目里"平台调工具服务、网关调模型服务"这类跨服务调用，这就是标准答案。

**第二条：你自己的文档体系已经裁定它为范式**。项目 05（对话机器人平台）的跨包 HTTP 通信铁律就是"一律走声明式 HTTP 接口"——消费方定义带 `@HttpExchange` 的接口，装配成代理 Bean 调对方 controller。学完本夹再回去看项目篇的 `ToolhubCatalogClient`、`ConfigClient` 会一目了然；反之亦然。

**第三条：它是初学者理解"框架生成代码"的最佳标本**。接口没有任何实现却能注入、能调用——这背后是 JDK 动态代理 + 注解元数据 + 参数解析器的一次完整协作，是 Spring 全家桶（MyBatis Mapper、Feign、Spring Data）反复使用的同一套"接口魔法"。在这里把它拆透，你以后见到任何"接口式 API"都有解剖能力。

### 3.1 版本演进：搜资料前先认版本

网上教程鱼龙混杂，这条时间线帮你识别手里的资料是不是过时 API（版本事实以官方 [Spring Framework 7.0 Release Notes](https://github.com/spring-projects/spring-framework/wiki/Spring-Framework-7.0-Release-Notes) 与本地 jar 实证为准）：

| 版本 | 关键事件 | 对学习的影响 |
|---|---|---|
| Spring 6.0（2022） | `@HttpExchange` + `HttpServiceProxyFactory` 手工装配登场 | 最老的教程形态：每个客户端手写配置类 |
| Spring 6.1（2023） | `RestClient`/`RestClientAdapter` 登场；`@EnableHttpClients` 引入批量注册 | 网上大量"@EnableHttpClients"教程属于这一代 |
| Spring 6.2（2024） | `@HttpExchange` 增加 `headers()` 属性 | 老教程接口上没有静态 header 能力 |
| **Spring 7.0 / Boot 4.1（2025-2026，本夹基线）** | `@EnableHttpClients` 移除，换 `@ImportHttpServices` 分组制；`version()` API 版本属性；Boot 侧按组配置 | **本夹全部以此为准**；老教程抄了编译不过就是踩了版本 |

防坑一句话：**6.1 的 `@EnableHttpClients` 与 7.0 的 `@ImportHttpServices` 是两代 API**——搜到的资料先看用的是哪个注解，混着抄必卡。本夹所有 API 以本地 jar 反编译实证（spring-web 7.0.8 / Boot 4.1.0），与全体系铁律 0 一致。

## 4. 一次调用是怎么走完的

把 §1.2 的分层图动起来——你在代码里写下 `userApiClient.get(1L)` 之后，五步旅程：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
sequenceDiagram
    participant You as 你的业务代码
    participant P as 代理对象<br/>（照单办事的跑腿员）
    participant F as 代理工厂<br/>HttpServiceProxyFactory
    participant A as 适配器<br/>WebClientAdapter
    participant S as 用户服务

    Note over F: 启动时一次性：<br/>工厂按契约接口生成代理并注册成 Bean
    You->>P: ① userApiClient.get(1L)
    P->>P: ② 读注解 + 收集参数<br/>翻译成 HttpRequestValues
    P->>A: ③ exchangeForBody(values)
    A->>S: ④ GET /api/users/1（WebClient 发出）
    S-->>A: ⑤ 200 + JSON
    A-->>P: ⑥ 反序列化成 UserDto
    P-->>You: ⑦ 返回 UserDto[id=1, name=xiaobai]
```

启动期只发生一次（生成代理、注册 Bean）；运行期每次调用走 ①→⑦，其中你要关心的只有 ① 和 ⑦，②-⑥ 全是框架的事——但**每一个环节都可以定制**（自定义参数解析器、装饰适配器、换执行引擎），这正是后面篇章逐一展开的内容。

## 5. 一颗彩蛋：同一张契约，两端共用

`@HttpExchange` 接口还有一个初学者很少知道的能力：**它不但能生成客户端代理，还能被服务端 `@Controller` 实现类直接实现**。也就是说：

```java
// 概念代码：双端契约的形态示意
@HttpExchange("/api/users")
public interface UserApi {
    @GetExchange("/{id}")
    UserDto get(@PathVariable Long id);
}

// 服务端：实现同一接口（自动获得路径映射，改动契约两端同步感知）
@RestController
public class UserController implements UserApi { ... }
```

契约改一处，编译器同时逼着客户端和服务端改——这就是"接口即契约"的完全体。本体系的项目篇以"跨服务调用方"视角使用它（服务端由对方团队维护），但这个双端形态值得知道：**API-First 团队常把它当跨语言契约的 Java 落地**。

## 6. 本夹学习地图：七篇怎么读

全夹按"从零到企业级"一条线排布，每篇都有独立可跑的产出（示例工程基于 Boot 4.1 + WebFlux，与实证工程同构，你把代码抄进自己的工程即可跑）：

| 篇 | 学什么 | 你的产出 |
|---|---|---|
| **00（本篇）** | 全景地图：是什么/为什么/与 WebClient 关系/版本演进 | 心里有图 |
| **01** | 手工装配：契约接口 + `HttpServiceProxyFactory` 四行装配 | 第一个能跑的声明式客户端 |
| **02** | 五个注解全属性 + 九种参数绑定规则 | 会写任何形态的契约接口 |
| **03** | 返回类型矩阵（同步四形 + 响应式七形 + Optional）与适配器选型 | 按场景选对执行引擎与返回形态 |
| **04** | 错误处理：两族异常、状态码分流、404 特例、装饰器降级 | 调用失败不裸奔 |
| **05** | Boot 4.1 自动装配：`@ImportHttpServices` 分组 + `spring.http.serviceclient` 按组配置 + **按组超时覆盖陷阱实录** | 多下游服务工程化接入 |
| **06** | 企业级实战：超时预算、重试、可观测、连接池、与项目篇跨包通信范式对齐 | 生产可用的完整清单 |

阅读节奏建议：00→01 连读开工（半小时动手），02-04 按需精读（规格手册），05-06 落生产前必读。

## 7. 适用场景与不适用场景

**适用**：

- 微服务间固定契约的 REST 调用（最主战场）；
- 调第三方开放 API（对方接口稳定，契约值得立一面单）;
- 双端同仓的契约同步（§5 的彩蛋形态）;
- 需要接口级可测试性的场景——契约接口可以轻易用假实现替换（教程 06 篇演示）。

**不适用**：

- **URL 运行时才确定**（注册中心动态下发地址、多实例漂移）——注解 URL 编译期固化，这类场景直接用 WebClient（项目 05 的裁定案例）；
- 极度非标的单次调用（一个接口只有一处调用且形态刁钻）——立契约的收益盖不过成本；
- 非 HTTP 协议（gRPC/WebSocket/私有 TCP）——它只管 HTTP。

## 8. 小结

- 声明式 HTTP 客户端 = **接口即契约，代理即实现**：你在接口上声明"调哪、传什么、回什么"，Spring 用动态代理生成实现，把方法调用翻译成 HTTP 往返；
- 它是 WebClient/RestClient **上层的表达层**：表达层管怎么写，执行层管怎么跑，适配器把两层接起来——你学过的 WebClient 知识全部复用；
- 与 OpenFeign 思想相同但它是 Spring 官方原生方案；与 RPC 划清边界（走标准 HTTP+JSON）；
- 版本分水岭：6.1 的 `@EnableHttpClients` 已被 7.0 的 `@ImportHttpServices` 取代，搜资料先认版本；
- 同一张契约接口可被服务端 Controller 实现，双端共用。

**合上书自测**（答不上来就回对应小节再读一遍）：

1. `userApiClient.get(1L)` 这个接口没有任何实现类，调用时谁在干活？（§1.2）
2. `@HttpExchange` 与 WebClient 是替代关系还是分层关系？各自管什么？（§2）
3. Spring 6.1 与 7.0 的批量注册注解分别叫什么？手里资料该认哪个？（§3.1）
4. 哪类需求**不该**用声明式客户端、该直接上 WebClient？（§7）
5. 契约接口与 `@Controller` 能发生什么关系？（§5）

**下一钩子**：地图在手，该上车了——下一篇你从零装配第一个能跑的声明式客户端：一个契约接口、四行工厂代码，`curl` 还没等你看懂报文，`UserDto` 已经在控制台里了。唯一的坑是"装好了却调不通"的两种最常见姿势错误，我们到时候现场拆。
