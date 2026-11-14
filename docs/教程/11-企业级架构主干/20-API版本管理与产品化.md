# API 版本管理与产品化
> **定位**：本篇是 [10-灰度发布与版本管理](10-灰度发布与版本管理.md) 的姊妹篇。09 回答的是"**流量该切到哪个版本**"（Prompt 版本、模型 A/B、灰度切分），本篇回答的是"**版本本身如何治理生命周期**"——你对外提供的 Agent API 如何版本化、如何声明弃用、如何最终下线，以及更进一步：如何把内部 Agent 能力包装成一个对外可订阅的"产品"。文中所有 Spring Framework 7.0（Spring Boot 4.1 所用 spring-web/spring-webflux 7.0.8）的 API 版本化机制均经本地 jar javap 实证。
>
> **读者画像**：负责 Agent 平台对外接口设计的架构师——API 已经或即将被其他团队、其他公司消费，需要回答"改接口怎么不改崩别人"、"旧版本什么时候能下线"、"接口怎么当产品卖"。
>
> **前置阅读**：[10-灰度发布与版本管理](10-灰度发布与版本管理.md)（模型级状态机与流量切分，本篇多处与其划界）、[12-安全与权限控制](12-安全与权限控制.md)（API Key 鉴权的底层机制）、[08-成本治理与Token计量](08-成本治理与Token计量.md)（对内成本归因，本篇讲对外开放面）。


## 1. 三层版本：为什么需要一篇独立的"API 版本管理"

"版本"在 Agent 系统里至少出现在三个层面，它们的治理主体、变更频率、兼容性含义完全不同。混为一谈是接口事故的第一大来源。

| 层面 | 载体 | 变更频率 | 治理手段 | 归属篇目 |
|------|------|----------|----------|----------|
| 代码版本 | git tag、镜像 tag | 每次发布 | CI/CD、回滚 | [教程 11-企业级架构主干/15-部署与运维] |
| 内容版本 | Prompt 版本、模型快照 | 每次调优 | 灰度切分、A/B、快照 pinning | [教程 11-企业级架构主干/10-灰度发布与版本管理 §2-§4] |
| **接口契约版本** | API 路径、Header、Schema、SSE 事件协议 | 极少，且必须显式声明 | **本篇**：版本化、弃用政策、契约文档 | 本篇 |

三层的关系是**嵌套**的：接口契约版本是最外层的硬壳，内容版本在壳内高速迭代，代码版本在底层滚动。外层壳一旦变化，所有已经按旧壳对接的消费者都会碎裂——所以它必须是最稳定、变更最昂贵的一层。

三层版本各管一段。接口契约版本——最外层硬壳，本篇治理：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    A1["/v1/agents/{id}/chat"]
    A2["X-API-Version: 1.x"]
    A3["SSE 事件协议<br/>delta / done / error"]
```

内容版本——壳内高速迭代，[教程 11-企业级架构主干/10-灰度发布与版本管理] 治理：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    B1["Prompt v12 → v13 灰度"]
    B2["模型 deepseek-v3.1<br/>snapshot 锁定"]
```

代码版本——底层滚动，[教程 11-企业级架构主干/15-部署与运维] 治理：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    C1["git tag / 镜像 tag"]
    C2["蓝绿 / 滚动发布"]
```

三张图合看：三层的变化频率从外到内递增——接口契约最稳定（ breaking 变更才升版本），内容天灰度（Prompt/模型随时换），代码持续部署；**分三层治理的原因就是变更节奏不同、审批流程不同**，混在一套流程里要么拖死迭代、要么放跑破坏性变更。

**Agent 相比传统 REST 服务，接口契约多出一块独有的部分：流式事件协议。** 一个 `GET /v1/agents/{id}/chat` 的 SSE 端点，其真实契约不只是 URL 和参数，还包括 `event:` 名称序列（如 `message.delta`、`message.done`、`error`）、每个事件的 JSON 形状、以及事件的先后顺序约束。这部分契约在传统 OpenAPI 文档里最难表达（见 §5.3），也最容易在迭代中被无意识破坏——消费方通常按事件名做 `switch` 分发，你改名一个事件，他们的解析器就静默走进 default 分支。

因此本篇的立场是：**Agent 的 API 版本化 = 端点版本化 + 流式事件协议版本化**，两者必须绑定在同一个版本号下演进，不允许"端点不变、偷偷改事件"。

## 2. 版本化策略：三方案对比与选型

### 2.1 三种载体，六种维度

业界通行的 API 版本传递方式有三种，各自把版本号放在请求的不同位置：

| 维度 | ① URL 路径<br/>`/v1/agents/chat` | ② 自定义 Header<br/>`X-API-Version: 1` | ③ 内容协商<br/>`?version=1` 或 `Accept: application/vnd.demo.v1+json` |
|------|------|------|------|
| 网关路由友好 | **最好**——网关按路径前缀即可分流 | 差——网关需读 Header 才能路由 | 中——查询参数易读，MediaType 需解析 |
| CDN/HTTP 缓存友好 | **最好**——URL 即缓存键的一部分 | 差——多数缓存层忽略自定义 Header | 中——查询参数参与缓存键，MediaType 参数对共享缓存不透明 |
| 调试直观 | **最好**——curl 一眼可见 | 差——忘记带 Header 是最高频工单来源 | 中——查询参数直观 |
| 客户端接入成本 | 低 | 低（但易遗漏） | 中——MediaType 参数需要客户端理解 vendor type |
| 资源纯度（URI 即资源） | 差——版本污染资源标识 | **好** | **好**——内容协商本是 HTTP 原生机制 |
| 同一资源多版本并存 | 物理隔离，两套 handler | 逻辑共存，一套 handler 内分派 | 逻辑共存 |
| 文档/SDK 生成友好 | **最好**——OpenAPI 天然支持多 path | 中——需全局 Header 参数约定 | 差——多数生成器对 vendor MediaType 支持弱 |

结论不是"选最好的"，而是**按消费者结构选**：对外开放（第三方开发者、多语言 SDK）首选 **URL 路径**，因为你的消费者里总有集成商的网关、企业代理和缓存层，它们只认 URL；对内平台（自己公司的前端和后端团队）可用 **Header**，因为你可以强制 SDK 统一注入，省下 URL 空间；**MediaType 参数**方式纯度最高但生态支持最弱，只建议在重度 REST 纯主义团队使用。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TD
    S{"消费者是谁？"} -->|"外部第三方 / 开放平台"| Q1{"有企业代理、<br/>缓存层、多语言 SDK 吗？"}
    S -->|"仅公司内部团队"| Q2{"能强制所有人<br/>用统一 SDK/网关吗？"}
    Q1 -->|"是（几乎总是）"| P1["URL 路径版本<br/>/v1, /v2"]
    Q1 -->|"否，全是服务间直调"| P2["Header 版本<br/>X-API-Version"]
    Q2 -->|"是，SDK 统一注入"| P2
    Q2 -->|"否，前端直连 curl 调试多"| P1
    P1 -.->|"注意"| N1["路径版本段会入侵<br/>每一个 handler 的映射规则"]
    P2 -.->|"注意"| N2["必须配合强制校验：<br/>缺失版本号要报错而非静默默认"]

    style P1 fill:#c8e6c9
    style P2 fill:#e3f2fd
```

### 2.2 版本共存期：双版本并行的两条路线

新版本发布后，旧版本不会立即消失——共存期通常以月计。共存期有两条部署路线，取舍完全不同：

| | 路线 A：网关路由式（独立部署单元） | 路线 B：应用内路由式（同进程双 handler） |
|---|---|---|
| 形态 | `/v1/*` 与 `/v2/*` 是两个独立服务实例，网关按前缀分流 | 同一服务进程内注册两套 handler，按版本谓词分派 |
| 优点 | 版本间**零代码共享**，互不拖累；v1 可以独立缩容至最小副本 | 无额外部署单元，运维成本低；小团队友好 |
| 缺点 | 两份部署、两份监控、公共逻辑要抽共享库 | 同进程内新旧 handler 相互可见，容易"顺手"耦合；发布原子性绑定 |
| 适用 | 大版本跨越（v1→v2 契约破坏性变更）、v1 即将长尾退役 | 小版本共存（1.4 与 1.5）、内部平台 |

先看路线 A——网关路由式，双版本独立部署：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    G["统一网关"] -->|"path=/v1/**"| S1["agent-service v1<br/>独立部署单元"]
    G -->|"path=/v2/**"| S2["agent-service v2<br/>独立部署单元"]
```

再看路线 B——应用内路由式，单实例内共存：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    APP["agent-service 单实例"] --> H1["RouterFunction v1<br/>RequestPredicates.version"]
    APP --> H2["RouterFunction v2<br/>RequestPredicates.version"]
```

两图对照：路线 A 隔离彻底（旧版本独立进程，故障与发布互不影响）但资源翻倍；路线 B 省资源但两版共享进程（一个版本的 bug 可能拖垮另一版）。小团队过渡期选 B，正式产品化选 A。

路线 A 的流量切分能力（按百分比渐进、按用户特征定向）直接复用 [教程 11-企业级架构主干/10-灰度发布与版本管理 §4] 的切分策略，只是切分对象从"Prompt 版本"换成"API 版本"。路线 B 的实现细节见 §3.4——Spring Framework 7.0 的版本谓词就是为它准备的。

## 3. Spring Framework 7.0 的原生 API 版本化（WebFlux 实证）

Spring Framework 7.0（Spring Boot 4.1 的底层框架，本地版本 spring-web/spring-webflux **7.0.8**）首次内置了 API 版本化一等支持，覆盖三种载体、声明式与函数式两种编程模型，且自带**弃用协议头**机制（§4.2）。以下全部签名经本地 jar javap 实证。

### 3.1 全景：Boot 属性一行启用

Boot 4.1 的 `spring-boot-webflux` 模块在配置元数据中提供以下属性（全部经本地元数据 JSON 实证）：

```yaml
# application.yaml —— Spring Boot 4.1 / spring-boot-webflux 4.1.0
spring:
  webflux:
    apiversion:
      use:
        header: X-API-Version    # 用指定 Header 解析版本（HeaderApiVersionResolver）
      required: true             # 缺版本号即 4xx，禁止静默默认
      supported:                 # 显式支持列表
        - "1.4"
        - "1.5"
      default: "1.5"             # required=false 时的默认版本
      detect-supported: false    # 是否从 @RequestMapping(version=) 自动收集支持列表
```

八个属性键与解析器的对应关系：`use.header` → `HeaderApiVersionResolver(name)`、`use.query-parameter` → `QueryApiVersionResolver(name)`、`use.path-segment` → `PathApiVersionResolver(int)`、`use.media-type-parameter` → `MediaTypeParamApiVersionResolver(MediaType, String)`。注意 **路径版本段** 配置的是"版本在路径中的下标"（如 `/v1/agents` 中下标 0），与 §2.1 的 URL 路径方案同源——框架把"路径放版本"也纳入了统一的版本解析与校验管线。

### 3.2 声明式：`@RequestMapping(version = ...)`

spring-web 7.0.8 的 `@RequestMapping` 新增 `version()` 属性（javap 实证，`@GetMapping` 等组合注解同样携带）。版本不匹配的请求不会进入 handler，由框架直接拒绝：

```java
// Spring Boot 4.1 / spring-web 7.0.8（已 javap 实证）
package com.demo.agent.api;

import org.springframework.web.accept.SemanticApiVersionParser.Version;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api/agents")
public class AgentChatController {

    // 仅 1.5 版本的请求会命中；1.4 请求得到版本不匹配响应
    @GetMapping(value = "/{agentId}/chat", version = "1.5")
    public Flux<String> chatV15(@PathVariable String agentId) {
        return Flux.empty();
    }

    // 1.4 与 1.5 共存期：同一 path 两个 handler 按版本分派
    @GetMapping(value = "/{agentId}/chat", version = "1.4")
    public Flux<String> chatV14(@PathVariable String agentId) {
        return Flux.empty();
    }

    // 方法参数直接注入解析后的版本对象（ApiVersionMethodArgumentResolver 实证：
    // 仅支持 SemanticApiVersionParser.Version 类型参数），可做运行时版本分支
    @GetMapping(value = "/{agentId}/detail", version = "1.5")
    public Mono<String> detail(@PathVariable String agentId, Version apiVersion) {
        // Version 携带 major/minor/patch（javap 实证三个 getter）
        return Mono.just("agent:" + agentId + "@v" + apiVersion);
    }
}
```

注入的 `Version` 类型是 `SemanticApiVersionParser$Version`，实现 `Comparable`，按 major/minor/patch **语义比较**——这是它比字符串比较关键的地方：`"1.10"` 字符串上小于 `"1.9"`，语义比较则正确判出 1.10 > 1.9。**版本号一旦启用语义比较，就不要再发 "1.10" 这种在字符串世界里歧义的写法之外含糊格式（如 "1.x"）**——`SemanticApiVersionParser.parseVersion(String)` 对非法格式会直接解析失败。

### 3.3 编程式：`ApiVersionConfigurer` 全量定制

需要超越属性表达力时（例如自定义弃用策略、多解析器并存），通过 `WebFluxConfigurer.configureApiVersioning(ApiVersionConfigurer)` 编程配置（default 方法，javap 实证）。`ApiVersionConfigurer` 的完整方法面：

| 方法 | 作用 |
|------|------|
| `useRequestHeader(String)` | Header 解析（等价 `use.header` 属性） |
| `useQueryParam(String)` | 查询参数解析 |
| `usePathSegment(int[, Predicate<RequestPath>])` | 路径段下标解析（可加谓词限定哪些路径启用） |
| `useMediaTypeParameter(MediaType, String)` | MediaType 参数解析 |
| `useVersionResolver(ApiVersionResolver...)` | 直接注入自定义解析器（优先于上述快捷方式） |
| `setVersionParser(ApiVersionParser<?>)` | 版本字符串→Comparable 的解析器（默认可注入 `SemanticApiVersionParser`） |
| `setVersionRequired(boolean)` | 是否强制要求版本（false 时可无版本访问） |
| `setDefaultVersion(String)` | 缺省版本 |
| `addSupportedVersions(String...)` / `detectSupportedVersions(boolean)` | 支持列表（静态声明 / 从 handler 映射收集） |
| `setSupportedVersionPredicate(Predicate<Comparable<?>>)` | 用谓词代替枚举式支持列表 |
| `setDeprecationHandler(ApiVersionDeprecationHandler)` | 弃用处理器（§4.2 的主角） |

```java
// Spring Boot 4.1 / spring-webflux 7.0.8（已 javap 实证）
package com.demo.agent.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.accept.SemanticApiVersionParser;
import org.springframework.web.reactive.config.ApiVersionConfigurer;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.accept.StandardApiVersionDeprecationHandler;

import java.net.URI;
import java.time.ZonedDateTime;
import java.time.ZoneOffset;

@Configuration
public class ApiVersioningConfig implements WebFluxConfigurer {

    @Override
    public void configureApiVersioning(ApiVersionConfigurer configurer) {
        // 弃用处理器：为 1.4 声明弃用与日落时间（§4.2 详述，类与 setter 均实证）
        StandardApiVersionDeprecationHandler deprecation =
                new StandardApiVersionDeprecationHandler(new SemanticApiVersionParser());
        deprecation.configureVersion("1.4")
                .setDeprecationDate(ZonedDateTime.of(2026, 10, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                .setDeprecationLink(URI.create("https://api.demo.com/docs/deprecations/v1-4"))
                .setSunsetDate(ZonedDateTime.of(2027, 4, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                .setSunsetLink(URI.create("https://api.demo.com/docs/sunset/v1-4"));

        configurer.useRequestHeader("X-API-Version")
                .setVersionParser(new SemanticApiVersionParser())
                .setVersionRequired(true)
                .addSupportedVersions("1.4", "1.5")
                .setDeprecationHandler(deprecation);
    }
}
```

**注意一个真实边界**：reactive 侧 `DefaultApiVersionStrategy` 的构造器第二参数类型是 `org.springframework.web.accept.ApiVersionParser<?>`（servlet 包的接口，javap 实证）——两个栈共享 parser 抽象、各自持有 strategy/resolver/deprecation 的 reactive 变体。你手写构造时从哪个包 import 要以 reactive 类的真实签名为准，这也是"必须实证再写码"的一个活例子。

### 3.4 函数式路由：`RequestPredicates.version(...)` 与双版本共存

WebFlux 函数式路由（`RouterFunctions`）同样获得版本谓词。`RequestPredicates.version(Object)` 接受字符串（如 `"1.5"` 或 baseline 形式 `"1.5+"`）或 `Comparable`。其字节级行为（`RequestPredicates$ApiVersionPredicate`，javap -c 实证）有三个必须知道的语义：

1. **无版本号的请求会通过版本谓词**（`hasVersion()` 为 false 时直接返回 true）——版本谓词不负责"强制带版本"，强制校验是 `setVersionRequired(true)` 的职责；
2. **baseline 写法 `"1.5+"` 表示"请求版本 ≥ 1.5"**（构造器字节码对 `endsWith("+")` 置 `baselineVersion`，比较逻辑为 `parsedVersion <= requestVersion`）；不带 `+` 则要求精确相等；
3. **未配置 `ApiVersionStrategy` 就使用版本谓词，运行期抛 `IllegalStateException("No ApiVersionStrategy to parse version with")`**——即 §3.1/§3.3 的配置是前置条件，不是可选的。

```java
// Spring Boot 4.1 / spring-webflux 7.0.8（已 javap 实证）
package com.demo.agent.api;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RequestPredicates.POST;
import static org.springframework.web.reactive.function.server.RequestPredicates.path;
import static org.springframework.web.reactive.function.server.RequestPredicates.version;

@Configuration
public class AgentChatRouter {

    @Bean
    public RouterFunction<ServerResponse> agentChatRoutes() {
        return RouterFunctions.route()
                // 1.5 请求进入新版 handler（"1.5+" = 请求版本不低于 1.5）
                .add(RouterFunctions.route(
                        POST("/api/agents/{id}/chat").and(version("1.5+")),
                        this::handleChatV15))
                // 共存期兜底：不带更高版本谓词匹配的旧请求走 1.4 handler
                .add(RouterFunctions.route(
                        POST("/api/agents/{id}/chat").and(version("1.4")),
                        this::handleChatV14))
                .build();
    }

    private Mono<ServerResponse> handleChatV15(ServerRequest request) {
        String agentId = request.pathVariable("id");
        // ... 新版契约：SSE 事件协议 v2（含 usage 事件）
        return ServerResponse.ok().body(Mono.just("v15:" + agentId), String.class);
    }

    private Mono<ServerResponse> handleChatV14(ServerRequest request) {
        String agentId = request.pathVariable("id");
        return ServerResponse.ok().body(Mono.just("v14:" + agentId), String.class);
    }
}
```

`nest(RequestPredicate, RouterFunction)` 可把"整棵子树共享同一版本谓词"的样板收敛为一层：`RouterFunctions.nest(path("/api").and(version("1.5+")), v15Routes())`——路由树按版本"分层"，比在每条 route 上重复 `and(version(...))` 更可维护。

## 4. 弃用政策：对外接口的生命周期状态机

### 4.1 四状态生命周期

对外接口的每个版本都是一个有生命周期的实体。关键不是状态本身，而是**每个状态迁移必须由外部可观测的信号承载**，而不是只活在发布邮件里。

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : 版本发布<br/>契约冻结承诺生效
    ACTIVE --> DEPRECATED : 发布后继版本<br/>并公告弃用（Deprecation 头激活）
    DEPRECATED --> SUNSET : 到达日落日<br/>（Sunset 头已预告日期）
    SUNSET --> REMOVED : 宽限期结束<br/>返回 410 Gone
    DEPRECATED --> ACTIVE : 重大客户申诉<br/>延期（更新 Sunset 日期）
    REMOVED --> [*]

    note right of DEPRECATED
        双版本并行运行期
        新旧 handler 同时在线
        弃用响应头随每个请求下发
    end note
    note right of SUNSET
        只读窗口 / 强迁移期
        仅返回迁移指引与 308 重定向
    end note
```

四个状态对消费者的含义必须写成政策文字（这是"产品化"的一部分，见 §6）：

- **ACTIVE**：契约冻结——只加不改；新增字段向后兼容，删除字段必须走新版本。
- **DEPRECATED**：功能完整可用，但每个响应都携带弃用信号（§4.2），文档页标记弃用徽标，不再接受该版本的功能类工单。
- **SUNSET**：日落日已到或临近，只保留最小可用性；技术上有两种收尾——返回 `308 Permanent Redirect` 指向新版本，或返回 `410 Gone` + 迁移文档链接。选哪个取决于你是否还能承担旧流量的计算成本。
- **REMOVED**：代码与路由下线。**下线动作必须包括把 `addSupportedVersions` 中的对应项移除**——此后该版本请求在版本校验层就被拒绝（`InvalidApiVersionException` 语义），连 handler 都不会被匹配。

### 4.2 协议头：Deprecation 与 Sunset

弃用信号的行业载体是两个 HTTP 响应头：

- **`Sunset`**：RFC 8594（已定稿，[RFC 8594](https://www.rfc-editor.org/rfc/rfc8594)），值为 HTTP 日期，表示该资源将被停用的时点；
- **`Deprecation`**：IETF [draft-ietf-httpapi-deprecation-header](https://datatracker.ietf.org/doc/draft-ietf-httpapi-deprecation-header/)（草案演进中，使用时锁定你公示的格式版本），表示该资源已弃用，可携带弃用时点与替代指引链接。

Spring Framework 7.0 把这套机制做进了 `StandardApiVersionDeprecationHandler`（reactive 变体在 `org.springframework.web.reactive.accept` 包，javap 实证）。其配置 DSL（`configureVersion(String)` 返回 `VersionSpec`）的完整方法面：

| VersionSpec 方法 | 产出 |
|------|------|
| `setDeprecationDate(ZonedDateTime)` | 弃用生效时点 → `Deprecation` 头 |
| `setDeprecationLink(URI[, MediaType])` | 弃用说明链接 → `Link` 头（`rel="deprecation"`） |
| `setSunsetDate(ZonedDateTime)` | 日落时点 → `Sunset` 头（RFC 8594） |
| `setSunsetLink(URI[, MediaType])` | 迁移指引链接 → `Link` 头（`rel="sunset"`） |
| `setExchangePredicate(Predicate<ServerWebExchange>)` | 限定该版本声明仅对哪些请求生效（reactive 版以 ServerWebExchange 为参数；servlet 版对应 `setRequestPredicate`） |

每个命中已弃用版本的请求，都会自动携带这些响应头。**这就是"弃用状态机"从 PPT 走进协议的方法**：消费方的监控和 SDK 只要看响应头就能发现自己在用弃用版本，不需要订阅你的博客。§3.3 的配置类示例已展示完整接线。

`DefaultApiVersionStrategy.handleDeprecations(...)` 在版本解析管线中调用弃用处理器——即弃用头的下发发生在**每次请求的版本校验路径**上，不需要额外的拦截器。

### 4.3 通知期与客户分层沟通

状态机给出协议信号，通知期给出商业承诺。分层沟通的核心是：**越大的客户，越早知道，且拿到的是专属迁移支持而非公告链接**。

| 客户层 | DEPRECATED 通知 | SUNSET 前动作 | 最低通知期（建议） |
|--------|----------------|---------------|--------------------|
| 内部团队 | 版本仪表盘标红 + 平台周报 | 迁移 PR 由平台组代写 | 4 周 |
| 免费层开发者 | 响应头 + 邮件公告 + 文档徽标 | 自动化迁移指引邮件序列 | 8 周 |
| 付费层客户 | 专属客户成功经理 + 破坏性变更清单 | 联调窗口 + 迁移验证环境 | 12 周 |
| 战略/企业客户（合同约束） | 合同规定的 SLA 通知 | 上门联调 + 双跑期承诺 | 26 周（合同为准） |

双跑期（新旧版本同时完整可用的时间窗）就是 §2.2 的共存期——**共存期的长度不是技术决策，是按最大客户的通知期合同倒推的商业决策**，技术只需要回答"双跑要花多少钱"。

弃用时钟的倒排算法（通知期、双跑成本与移除日）见 §4.5。

### 4.4 与 Prompt/模型快照退役的边界

[教程 11-企业级架构主干/10-灰度发布与版本管理 §3.6] 已经给过"模型下线迁移四步法"，那是一个**模型级**的状态机；本篇是**接口级**状态机。两者必须显式划界，否则会出现"接口没变但行为变了"（那是 10 篇的领地：内容版本迁移，靠灰度与快照 pinning 兜底）和"接口变了"（本篇领地：契约变更，必须走版本化）的问责混乱。

| | 内容版本退役（[教程 11-企业级架构主干/10-灰度发布与版本管理 §3.6]） | 接口版本退役（本篇） |
|---|---|---|
| 变更对象 | Prompt 版本、模型 snapshot | 端点、Schema、SSE 事件协议 |
| 消费者感知 | **无感或需验收**（输出分布变化，接口形状不变） | **必然感知**（请求/响应形状变化） |
| 兼容性承诺 | 行为质量承诺（评估指标门槛） | 契约冻结承诺 |
| 迁移载体 | 灰度切分 + 快照锁定 + 回滚 | 版本共存 + Deprecation/Sunset 头 |
| 治理节奏 | 周/日级迭代 | 季度/年级别，合同约束 |

一条实操规则把两者焊住：**接口版本内允许内容版本自由灰度；接口版本升级时，必须绑定一条已验证的"推荐内容版本"**——例如 `/v2/chat` 文档明确标注"配套 Prompt v13+ / model snapshot 2026-08-01"，让消费者升级接口版本时同时获得行为基线，避免"升了接口、行为回归"的双重事故。

### 4.5 弃用时钟的算术：通知期、双跑成本与移除日

§4.3 给了客户分层通知期，§4.2 给了协议信号，但"哪天宣布、哪天日落、哪天删代码"必须由一条倒排的时钟定死，否则会被"再等等看"拖成永久双跑：

```text
T_deprecation = v2 发布日（v1 进入 DEPRECATED）
T_sunset      = T_deprecation + max(合同通知期, 迁移能力)
T_removed     = T_sunset + 宽限期
```

注意中间是 `max` 不是相加：**合同通知期与工程迁移时间都是下限**，取较大者（谁更长谁决定共存期），再加一小段缓冲吸收联调延期。一个按合同驱动的算例（假设值）：

```text
企业客户合同通知期 = 26 周
迁移联调与验证 = 4 周；缓冲 = 2 周
共存期 = max(26, 4) + 2 = 28 周 = 196 天
v2 发布 2026-10-01 → 日落 2027-04-15 → 宽限 14 天 → 移除 2027-04-29
```

如果直接把"26 + 4 + 2 = 32 周"相加，会把共存期无谓拉长 4 周——这 4 周不是免费的。

**双跑成本账**。基础设施只是小头，真正的大头是"每次发布都要维护两套 handler、两套测试矩阵、两套监控看板"：

```text
基础设施 = 旧版最小副本数 × 单价 × 共存小时数
  例：2 副本 × ¥0.5/小时 × 196 天 × 24h = ¥4,704
人力维护 = 共存周数 × 每周投入（人日）
  例：28 周 × 0.2 人日/周 = 5.6 人日
```

所以"能不能提前下线"的答案，往往不取决于那点机器钱，而取决于**旧版长尾是否真的清零**。用四个指标判定（阈值按业务定，示例为常见档位）：

| 指标 | 建议阈值 | 观察期 | 不达标动作 |
|---|---|---|---|
| 活跃调用方数（近 7 天有请求的 Key） | 0 个付费/企业客户 | 14 天 | 客户成功逐个联系 |
| 请求占比 | < 0.5% | 连续 14 天 | 延长共存期或提供迁移工具 |
| 旧版错误率 | 不高于基线 | 7 天 | 先修旧版稳定性再谈下线 |
| 已发出 410 的调用量 | 持续为 0 | 14 天 | 检查是否有客户端仍在硬编码旧地址 |

最后一条纪律：**公告里必须同时写"弃用日"和"移除日"两个日期**。只写 `Deprecation` 头对应的日期，客户很容易把它误读成"到这天就不能用了"；两个日期都写，才能让客户自己排出迁移计划。

## 5. 契约与文档：OpenAPI 时代的 Agent API

### 5.1 契约先行 vs 代码先行

| | 契约先行（contract-first） | 代码先行（code-first） |
|---|---|---|
| 流程 | 先写 OpenAPI YAML，评审定稿，再生成/手写服务端骨架 | 先写 handler，工具从代码反扫出 OpenAPI |
| 优点 | 契约是**评审对象**，破坏性变更在评审层就被拦下；多语言 SDK 可提前生成 | 零同步成本，文档永远"基本"与代码一致 |
| 缺点 | 契约与实现的漂移需要 CI 校验兜底 | 文档质量取决于注解纪律；**破坏性变更在代码评审里极易漏网** |
| 适用 | 对外开放产品（§6）、多团队并行开发的平台 API | 内部工具型 API、单人维护的服务 |

对外产品化场景（§6）我们明确推荐契约先行：因为你承诺给客户的 OpenAPI 文件本身就是产品交付物，客户会拿它生成 SDK——文件里每一个字都是承诺。

### 5.2 springdoc：代码先行的工程化基线

本机 Maven 仓库**未下载 springdoc 的 jar**，无法对其 API 做 javap 实证，因此本节按铁律标注：**以下为概念代码，需先在 pom.xml 中添加依赖（不实际修改 pom.xml）**。坐标以 springdoc 官方发布的与 Boot 4.x 兼容版本为准（引入前须自行核实其 WebFlux 支持版本）：

```xml
<!-- 需在 pom.xml 中添加依赖（概念坐标，版本须核实） -->
<dependency>
    <groupId>org.springdoc</groupId>
    <artifactId>springdoc-openapi-starter-webflux-ui</artifactId>
    <version>需核实与 Boot 4.1 兼容的版本</version>
</dependency>
```

```java
// 概念代码 —— 依赖引入后需对照 springdoc 实际 API 核实（本地无 jar 未实证）
package com.demo.agent.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.accept.SemanticApiVersionParser.Version;
import reactor.core.publisher.Mono;

public class DocumentedAgentController {

    @Operation(summary = "查询 Agent 详情", description = "自 1.5 起返回 usage 统计字段")
    @ApiResponse(responseCode = "410", description = "请求的 API 版本已下线（REMOVED）")
    @GetMapping("/api/agents/{id}")
    public Mono<String> getAgent(String id, Version apiVersion) {
        return Mono.just("agent:" + id);
    }
}
```

值得写进工程规范的三条纪律：① 每个 handler 的 `@Operation.description` 中声明**自哪个接口版本起生效**；② 破坏性变更的评审必须 diff OpenAPI 文件而非 diff Java 代码——代码 diff 看不出"删字段"对 SDK 生成的杀伤力；③ CI 中加入"OpenAPI 文件快照比对"，未评审的契约 diff 直接挂流水线。

### 5.3 SSE 流式端点的表达局限与补救

OpenAPI 3.x 对 SSE 端点的表达是出了名的别扭：`text/event-stream` 响应在 OpenAPI 里只能被描述为"一串文本"，**事件名（`event:` 行）与事件负载的对应关系没有标准 schema 表达**——而事件协议恰恰是 Agent API 契约的核心（§1）。三个已知的表达缺口：

1. **多事件类型无法分别描述 schema**：`message.delta`（增量文本）与 `error`（错误对象）形状不同，OpenAPI 的单一 response 只能挂一个 schema；
2. **事件顺序约束无法表达**："必须先收到 `open` 才会有 `delta`"这类状态机约束，schema 语言无能为力；
3. **SDK 生成器普遍退化为字符串流**：客户拿这种文件生成的 SDK 只会给你 `Flux<String>`，事件分发逻辑全部要手写。

工程化补救是**自定义扩展字段 + 事件字典**（OpenAPI 的 `x-` 扩展机制允许任意私有字段）：

```yaml
# 概念示例：SSE 端点的 OpenAPI 描述约定（x- 扩展为私有约定，非标准）
paths:
  /api/agents/{id}/chat:
    post:
      responses:
        "200":
          content:
            text/event-stream:
              schema:
                type: string
          x-sse-events:                 # 私有扩展：事件字典
            open:
              schema: { $ref: "#/components/schemas/ChatOpen" }
            message.delta:
              schema: { $ref: "#/components/schemas/ChatDelta" }
            usage:                       # 1.5 版新增事件
              schema: { $ref: "#/components/schemas/ChatUsage" }
            done:
              schema: { $ref: "#/components/schemas/ChatDone" }
            error:
              schema: { $ref: "#/components/schemas/ChatError" }
          x-sse-order: "open -> message.delta* -> (usage)? -> done | error"
```

并配套一条政策：**SSE 事件字典是接口契约的一部分，受与端点同级的版本化约束**——新增事件算向后兼容（同版本内允许，但必须在变更日志中公告，因为消费方的 switch 会遇到未知事件）；删除或改名事件是破坏性变更（必须新开接口版本）。把这条写进 §4.1 的 ACTIVE 状态承诺里，SSE 的契约治理就闭环了。

### 5.4 兼容性判定矩阵与契约测试门禁

"破坏性变更"不能靠直觉判断。下面矩阵按 Agent API 的四类契约面（请求、响应、SSE 事件、语义）给出判定；**判定为破坏性的变更必须新开接口版本**，不能用"加个字段应该没事"糊过去：

| 变更 | 契约面 | 破坏性？ | 版本动作 | 客户端影响 |
|---|---|---|---|---|
| 响应新增可选字段 | 响应 | 否 | 同版本 | 多数无感；开启"未知字段报错"的严格反序列化客户端会失败，需公告 |
| 响应删除/改名字段 | 响应 | **是** | 新 MAJOR | SDK 编译失败或运行时字段为空 |
| 请求新增必填字段 | 请求 | **是** | 新 MAJOR | 旧客户端请求直接 4xx |
| 请求新增可选字段并改变默认行为 | 请求/语义 | 否（形状）/ **是**（行为） | 同版本 + 行为公告，或新 MAJOR | 客户端不传该字段时结果变了，属于行为漂移 |
| 字段类型变化（number → string） | 请求/响应 | **是** | 新 MAJOR | 反序列化失败 |
| 枚举新增值 | 响应 | 兼容但危险 | 同版本 + 公告 | 穷举 `switch` 的客户端会落 `default` 分支 |
| 枚举删除或改语义 | 响应/语义 | **是** | 新 MAJOR | 业务判断错误，且编译器不一定报错 |
| 新增 SSE 事件 | 事件 | 兼容但需公告 | 同版本 + 事件字典更新 | 客户端必须"忽略未知事件"，否则会崩 |
| 删除/改名 SSE 事件 | 事件 | **是** | 新 MAJOR | 解析器静默走进 `default`，表现为"机器人不说话了" |
| SSE 事件顺序或必现性变化 | 事件 | **是** | 新 MAJOR | 客户端状态机错乱 |
| 错误码新增/语义变化 | 语义 | 新增通常兼容；**改语义是破坏** | 改语义 → 新 MAJOR | 客户端分支误判，重试策略失效 |
| 鉴权/限流策略收紧 | 语义 | **是**（可感知） | 新 MAJOR 或提前公告 + 迁移窗口 | 旧客户端突然 401/429 |

**消费者兼容矩阵**决定这些变更要通知谁、测谁：

| 客户端类型 | 版本锁定方式 | 升级能力 | 兼容承诺 |
|---|---|---|---|
| 同发布 Web 前端 | 与后端同一次发布 | 强（可同步升级） | 可跟随每次发布，但仍需跑契约测试 |
| 移动 App | 应用商店审核 + 用户不升级 | 弱，旧版本在线上存活数月到数年 | 按最长在网版本承诺兼容窗口 |
| 合作伙伴 SDK | 对方打包进自己的产品 | 很弱，迁移以季度计 | 合同通知期 + 专属迁移支持 |
| 内部服务间调用 | 依赖版本锁定在各自 POM | 中，可协调升级 | 兼容窗口按发布批次约定 |
| 脚本 / curl / 低代码 | 无升级机制（硬编码 URL） | 无 | 只能靠 Sunset 头与 410 + 迁移指引兜底 |

**契约测试门禁**要比较的是"上一版已发布的契约"与"本版构建的契约"，而不是代码与代码——代码 diff 看不出"删一个字段"对 SDK 生成的杀伤力。一条可落地的流水线：

1. **契约快照入库**：`openapi.json` + `sse-events.yaml`（事件字典与顺序约束）随每次发布归档；
2. **归一化**：排序路径/字段、去掉生成时间等噪声，但**不删字段、不删描述**（否则等于把真实变更洗掉）；
3. **分类 diff**：按上表判定每条变化是兼容、需公告还是破坏；
4. **门禁**：出现破坏性变化时，PR 必须带 `api-major` 标签、迁移文档链接与共存计划，否则流水线直接失败；经评审的例外要显式登记，不允许"先合了再说"；
5. **运行时契约测试**：对预发环境发真实请求，校验响应字段与 SSE 事件序列——文件 diff 只能证明"文档写了什么"，运行时测试才能证明"服务真的发了什么"。

测试矩阵的规模可以用算术压下来（示例假设）：5 类客户端 × 4 个在线版本 = 20 个组合，每个 30 分钟就是 10 小时/次发布；把客户端按兼容类归并成 `v1-compatible` / `v2-only` 两类，再各选 3 个代表组合，只需 6 × 30 分钟 = 3 小时，**节省 70%，且请求、响应、事件、语义四个契约面都仍有代表覆盖**。这不是偷懒，而是把测试预算花在"兼容类"而不是"组合数"上。

## 6. 产品化：把 Agent 能力作为产品开放

前五节解决"接口怎么不变坏"，这一节解决"接口怎么变成产品"——把内部 Agent 能力通过统一开放面暴露给外部订阅者。**本篇只讲接口架构，不涉及定价与商务条款**；对内的成本归因与预算治理在 [教程 11-企业级架构主干/08-成本治理与Token计量]，本篇讲的是对外开放面的计量出口。

```mermaid
sequenceDiagram
    autonumber
    participant C as 外部消费者
    participant GW as 统一 API 网关
    participant Q as 配额服务
    participant A as Agent 服务<br/>(版本化路由)
    participant M as 计量服务
    participant B as 账单事件流

    C->>GW: 请求 /v1/agents/{id}/chat<br/>Authorization: Bearer ak_xxx
    GW->>GW: API Key 鉴权 + 读取版本
    GW->>Q: 该 Key 剩余额度？
    Q-->>GW: 允许（本次预算内）
    GW->>A: 转发（注入租户/Key/版本上下文）
    A->>M: 上报计量事件<br/>(Key, 版本, tokens, 时长)
    A-->>C: SSE 流式响应
    M->>B: 异步落账单事件流
    Note over Q,B: 配额是同步前置闸门，<br/>计量是异步后置出口——两者不可合并
```

这条链路有三个架构要点：

1. **配额是同步前置闸门，计量是异步后置出口。** 配额检查必须发生在转发之前（超限直接拒绝，不让流量打进昂贵的 LLM 调用），而计量允许最终一致（先服务后记账）。把两者合并成一个同步链路是常见反模式——计量服务的抖动会直接放大为推理入口的抖动。
2. **版本上下文必须进入计量事件。** 计量事件携带 `(API Key, 接口版本, tokens, 时长)` 四元组，你才能回答"v1 长尾用户还剩多少迁移量"（§4.3 双跑期的成本依据）以及"哪个版本的单请求成本更高"（接口演进的成本账）。
3. **Key 是消费者的身份，版本是消费者的能力。** 两者正交：一个 Key 可以同时被授权访问 v1 和 v2（共存期），版本授权矩阵放在网关侧而不是散在各服务里。API Key 的生命周期管理（发放、轮换、吊销、泄露处置的即时失效）在鉴权机制层面由 [教程 11-企业级架构主干/12-安全与权限控制] 承载，本篇强调的增量是：**Key 的吊销与轮换接口本身也是对外 API，同样要版本化、同样有弃用政策**——不要让"管理 API"成为契约治理的法外之地。

**落地锚点**：这套开放面的完整工程实现（多业务线声明式接入、应用全局骨架、能力开放迭代）见 [项目 05-对话机器人平台/05-工具服务化两级开放 §2]（两级开放架构全景）与 [项目 05-对话机器人平台/04-运维平台 §3]（配额与启停闸门——开放面的治理实现）；实践受阻时按该项目内的验证步骤回推。

## 7. 供需分界线：与 SDK 升级治理的互引划界

最后划清一条容易混淆的边界：[教程 11-企业级架构主干/21-依赖与版本升级治理] 讲的是**消费侧**——你作为 Spring AI、MCP SDK 等第三方库的消费者，如何管理它们的代际升级（升级窗口、兼容性矩阵、依赖收敛）。本篇讲的是**供给侧**——你作为 API 提供方，如何治理自己对外承诺的契约生命周期。同一个人往往同时坐在两端：上午按教程 11-企业级架构主干 的方法评估"Spring AI 升级要不要现在做"，下午按本篇的方法处理"自家 v1 接口的 Sunset 排期"。两套方法论互为镜像——供给侧的 Deprecation/Sunset 政策，恰恰是你消费别人的 SDK 时最希望对方有的东西。

## 8. 企业级应用场景

> **本节做什么**：前文把接口契约的生命周期拆透了——三层版本（§1）、三种版本载体（§2）、Spring Framework 7.0 的原生版本化（§3）、弃用状态机与协议头（§4）、契约文档与兼容矩阵（§5）、产品化开放面（§6）。本节把这些机制装进真实企业的对接现场：每个行业"什么事故逼出了版本治理"、用本篇哪个形态接住、demo 跑起来从 curl 和响应头上能看到什么。
>
> **与 §9「适用/不适用」的分工**：那边是"要不要做版本化、选哪种载体"的选型判断题；本节是"已经要被外部消费了，各行业怎么落地"的行业现场题。
>
> **demo 口径**：六个场景共用一个 `test129` Boot WebFlux 小工程——一个启动类 + 版本治理配置 + 若干领域类 + 六个控制器，curl 打一遍就能看见版本分派、弃用头、410、门禁判定、配额与 SSE 帧。**零真实 LLM**：本篇讲的是接口外壳，不调用模型，所有输出都是确定性的；把 demo 里的 `reply` 换成真实 `ChatClient` 调用即可，版本分派与治理代码一行不用改。所有预期输出均为 /tmp 实跑原文，逐字可复现。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：什么需求 | 卡点：为什么常规做不到 | 落点：本篇哪个形态接住 |
|---|---|---|---|
| 金融·接口对外开放 | 交易类 Agent API 要同时对接三家集成商，各家升级节奏不同 | 改字段只能口头通知，出事才发现 | §2.1 URL 路径版本 + §5.4 兼容矩阵（场景一） |
| 金融·合规通告 | 旧版本必须提前书面告知，且客户监控能自己发现 | 公告只活在邮件里，客户系统看不到 | §4.2 `Deprecation`/`Sunset` 协议头（场景二） |
| 政务·版本下线 | 到期版本必须彻底停用，不能让客户端误以为"网络故障" | 直接删 handler 返回 404，语义模糊 | §4.1 REMOVED + 410 闸门（场景三） |
| 电商·大促前契约冻结 | 大促前两周禁止任何破坏性变更 | 评审靠人肉 diff，漏看一个删字段 | §5.4 契约门禁（场景四） |
| 电商·多端并存 | App 旧版本在网数年，无法强制升级 | 不知道哪些客户端还在用哪个版本 | §6 计量事件带版本上下文（场景五） |
| 多租户 SaaS·开放平台 | 免费/付费套餐配额不同，超限要立刻拒绝 | 配额与计量混在一条同步链路，账务抖动放大为推理抖动 | §6 同步前置配额 + 异步计量（场景五） |
| 多租户 SaaS·版本授权 | 同一个 Key 可同时访问 1.4 与 1.5 | 版本授权散在各服务，无法统一收口 | §6 Key 与版本正交（场景五） |
| 内容平台·流式输出 | SSE 新增 `usage` 事件，老客户端不能崩 | 客户端事件分发没有 default 兜底 | §1/§5.3 事件协议版本化（场景六） |
| 内容平台·事件改名 | 想把 `done` 改成 `completion` | 端点 URL 和 SDK 都没变，破坏性却极高 | §5.4 事件改名判 BREAKING（场景四/六） |
| 医疗·内网客户端 | 医院内网客户端多年不升级 | 无法要求升级，只能靠协议信号与长通知期 | §4.3 客户分层通知 + §5.4 消费矩阵（场景二） |
| 银行·内部平台 | 内部团队统一用 SDK，不想让版本号污染 URL | URL 版本不好看，希望走 Header | §2.1 Header 载体（场景一） |
| 制造业·私有化部署 | 客户现场无法回归测试所有客户端 | 兼容性判定无自动化，靠人记 | §5.4 契约快照 diff + 运行时契约测试（场景四） |
| 物流·迁移期对比 | 客户要同时调新旧版本对比结果 | 双版本独立部署成本高 | §2.2 应用内双 handler（场景一） |
| 在线教育·文档交付 | 客户拿 OpenAPI 生成多语言 SDK | 文档与实现漂移，文档失去承诺价值 | §5.1 契约先行 + §5.3 事件字典（场景二/六） |

### 8.2 重点场景 × 基础 demo：照抄就能跑

六个场景共用一个自包含 Boot 工程：一个启动类 + 一套版本治理配置 + 若干领域类 + 六个控制器。不依赖文档之外任何已有工程，也不引用你现有项目的任何文件。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test129`、启动类 `ApplicationTest129`、路由前缀 `/test129/**`、profile 名与配置文件名 `application-test129.yaml` 逐字一致；工程号本身可以换（本篇 = **test129**），自洽不能破。
>
> **端口怎么取（每次重启都会变）**：yaml 里写 `server.port: 0`，由系统随机分配端口——这样同一台机器可以同时跑多个 demo 工程，互不抢端口。启动后在启动日志里找 `Netty started on port` 那一行：
>
> ```text
> 2026-11-14T23:30:37.621+08:00  INFO 24188 --- [test129] [main] o.s.boot.reactor.netty.NettyWebServer : Netty started on port 58194 (http)
> ```
>
> 把那个数字 export 成变量，后面所有 curl 统一用 `$PORT`（示例里的 58194 是本次实跑分到的端口，你跑出来的数字会不同）：
>
> ```bash
> export PORT=58194    # ← 换成你日志里 "Netty started on port" 后面那个数字；每重启一次要重新 export
> ```
>
> **零 LLM**：本篇讲接口契约外壳，不接模型、不烧额度；配额场景里的 token 数与耗时都是确定性值，方便逐字对账。

先看一张图：一次请求从进来，到决定"哪个版本、带什么弃用信号、还是直接 410"为止，中间经过五道关。本节六个场景里，场景一/二/三/六验证这张图上的不同关口（解析、弃用头、410、流式事件），场景四/五验证版本治理的两端外围（合并前的契约门禁、开放后的配额与计量）。

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端 curl
    participant F as RetiredVersionFilter<br/>(HIGHEST_PRECEDENCE)
    participant H as AbstractHandlerMapping<br/>initApiVersion
    participant S as ApiVersionStrategy
    participant M as HandlerMapping<br/>VersionRequestCondition
    participant D as DeprecationHandler
    participant A as 版本化 handler
    C->>F: GET /test129/agents/a1/profile<br/>X-API-Version: 1.3
    F->>F: 版本 ∈ 已下线集合？
    alt 已下线（1.3）
        F-->>C: 410 Gone + Link rel="sunset"
    else 未下线或无版本
        F->>H: 放行
        H->>S: resolveParseAndValidateVersion(exchange)
        alt 缺版本号（required=true）
            S-->>C: 400 "API version is required."
        else 版本不在 supported 列表
            S-->>C: 400 "Invalid API version: '9.9.0'."
        else 版本有效
            S->>M: 带版本进入 handler 匹配
            alt 该端点存在该版本
                M->>D: handleDeprecations(version)
                D-->>C: 响应 + Deprecation/Sunset/Link（若命中 1.4）
                M->>A: 调用对应版本的方法
                A-->>C: 200 + 该版本契约形状
            else 该端点没有该版本
                M-->>C: 404 Not Found
            end
        end
    end
```

看完这张图应得出一个关键结论：**410 不是框架送的，必须自己加一道前置闸门**——框架的版本校验只会把"不支持"判成 400，因为"你请求了个不存在的版本"与"这个版本曾经存在、现在永久移除"是两种语义（场景三展开）。而"弃用头"确实由框架送，但它发生在版本校验通过、handler 匹配成功之后。

工程目录树（六个场景共用这一个工程）：

```text
test129/
├── pom.xml                                          # 只有 webflux 一件依赖（全文见下）
└── src/main/
    ├── java/test/test129/
    │   ├── ApplicationTest129.java                  # 启动类：挂 profile test129（全文见下）
    │   ├── config/
    │   │   └── ApiVersionConfig.java                # 场景一：三载体解析 + 强制校验 + 弃用处理器
    │   ├── api/
    │   │   ├── AgentProfileController.java          # 场景一：同端点 1.4/1.5 双 handler
    │   │   ├── AgentPathVersionController.java      # 场景一：路径段载体 /pv/{version}/
    │   │   ├── DocsController.java                  # 场景二：版本日历公示
    │   │   ├── ContractGateController.java          # 场景四：契约门禁 HTTP 出口
    │   │   ├── OpenPlatformController.java          # 场景五：配额/计量/账单出口
    │   │   ├── SseContractController.java           # 场景六：两版 SSE 事件流 + 客户端模拟
    │   │   └── SseDocsController.java               # 场景六：事件字典与顺序约束公示
    │   ├── governance/
    │   │   ├── VersionLifecycle.java                # 场景二：版本生命周期台账
    │   │   ├── RetiredVersionFilter.java            # 场景三：日落日 410 闸门
    │   │   ├── ChangeKind.java                      # 场景四：11 种契约变更类型
    │   │   ├── ContractChange.java                  # 场景四：一条待评审变更
    │   │   ├── ChangeClassifier.java                # 场景四：兼容矩阵判定器
    │   │   └── ContractGate.java                    # 场景四：发布门禁
    │   ├── open/
    │   │   ├── ApiKeyRegistry.java                  # 场景五：消费者身份与套餐
    │   │   ├── QuotaGate.java                       # 场景五：同步前置配额闸门
    │   │   └── MeteringService.java                 # 场景五：异步后置计量（Sinks）
    │   └── stream/
    │       └── SseEventProducer.java                # 场景六：事件流与事件字典
    └── resources/
        └── application-test129.yaml                 # profile 配置（全文见下）
```

`pom.xml` 全文（空目录起步包——本篇 demo 只需 WebFlux，版本化机制内建在 `spring-webflux` 7.0.8 里，不引 Spring AI）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!-- 企业级场景 demo 工程：六个 API 版本管理与产品化场景共用（curl 即验版本分派/弃用头/410/配额/SSE） -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>test</groupId>
    <artifactId>test129</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <java.version>21</java.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencies>
        <!-- 唯一 Web 栈：WebFlux（非 MVC）；Spring Framework 7.0.8 的 API 版本化内建在 spring-webflux 里 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

`src/main/resources/application-test129.yaml` 全文（逐行的"为什么这么配"都写在注释里）：

```yaml
server:
  # 端口不写死：0 = 由系统随机分配，启动日志里会打印实际端口（Netty started on port XXXXX）
  # 好处是同一台机器可以同时跑多个 demo 工程，不会互相抢端口
  port: 0
  # 把框架的拒绝原因带进 400 响应体（缺版本号 / 版本不在支持列表），
  # 否则默认错误体只有 status，读者看不到 MissingApiVersionException 的说明。
  # 键名实证：Boot 4.1 的 WebFlux 错误属性在 spring.web.error.*，不是旧记忆里的 server.error.*
spring:
  web:
    error:
      include-message: always
  application:
    name: test129
  autoconfigure:
    # 关掉与本 demo 无关的自动配置：读者工程若带 Redis/JDBC/OpenAI/MCP/Security 依赖，
    # 不排除则上下文因缺它们的配置而起不来（OpenAI 无 api-key 直接装配失败）。
    # 本 demo 只用到 WebFlux（版本化机制内建在 spring-webflux），下面这些统统不需要。
    exclude:
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      - org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.McpToolCallbackAutoConfiguration
      - org.springframework.ai.mcp.client.common.autoconfigure.StdioTransportAutoConfiguration
      - org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerSseWebFluxAutoConfiguration
      - org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerStreamableHttpWebFluxAutoConfiguration
      - org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerStatelessWebFluxAutoConfiguration
```

启动类全文：

```java
// test/test129/ApplicationTest129.java —— 启动类：profile 与配置文件名逐字自洽
package test.test129;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 11 夹 20 篇·企业级场景基础 demo
 * 场景一 同端点双版本（Header / Accept / 路径三种载体）
 * 场景二 弃用通告协议头（Deprecation / Sunset / Link）
 * 场景三 日落日 410 闸门与 400 的边界
 * 场景四 契约兼容矩阵与发布门禁
 * 场景五 开放平台配额 + 计量 + 版本上下文
 * 场景六 SSE 事件协议版本化与客户端容错
 */
@SpringBootApplication
public class ApplicationTest129 {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest129.class);
        application.setAdditionalProfiles("test129");   // 挂上 application-test129.yaml
        application.run(args);
    }
}
```

**场景一：银行/物流·同一端点双版本——三种载体，一套校验**

- **业务现场**：内部 Agent 平台同时服务本行 App（走 Header）和物流合作方（走 URL 路径）。发布 1.5 时新增 `usage` 对象，1.4 必须继续可用；合作方的网关只认 URL 前缀，不解析自定义 Header。
- **痛点**：手工在 Controller 里读 `X-API-Version` 再 `if/else` 分派，会把版本逻辑散进每个 handler；漏一个 handler 就出现"1.4 请求返回 1.5 形状"。更麻烦的是缺版本号时静默默认成最新版——客户以为自己锁了版本，实际一直在用新版。
- **落点**：§2.1 三种载体 + §3.1/§3.3 原生版本化。解析、校验、分派全部交给框架：`ApiVersionConfig` 声明一次，handler 只标 `version = "1.4"`。

打个比方：三种载体像把同一个门牌号写在三个地方——URL 路径贴在门框上（网关、缓存、curl 一眼看见），自定义 Header 写在邀请函里（省空间，但来客可能忘带），`Accept` 媒体类型参数印在名片背面（最符合 HTTP 原教旨，但认得出的人最少）。号码是同一个，认它的成本不同——这就是 §2.1 选型表的由来。

先把版本治理中枢写出来（三个解析器 + 强制校验 + 1.4 的弃用处理器）：

```java
// test/test129/config/ApiVersionConfig.java —— 版本解析三载体 + 弃用协议头（Framework 7.0.8 原生机制）
package test.test129.config;

import java.net.URI;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.accept.SemanticApiVersionParser;
import org.springframework.web.reactive.accept.StandardApiVersionDeprecationHandler;
import org.springframework.web.reactive.config.ApiVersionConfigurer;
import org.springframework.web.reactive.config.WebFluxConfigurer;

/**
 * 本篇六个场景的版本治理中枢。三件事都在这一个类里：
 *   1) 三个版本解析器（Header / Accept 媒体类型参数 / 路径段）——覆盖 §2.1 的三方案；
 *   2) 强制版本校验（required=true）——缺版本号/版本不支持都在这一层被拒；
 *   3) 弃用处理器——1.4 的每个响应自动带 Deprecation / Sunset / Link 头（场景二）。
 */
@Configuration
public class ApiVersionConfig implements WebFluxConfigurer {

    /** 演示用弃用日历：保持常量，避免 demo 结果随运行日期漂移（生产由发布流水线写配置）。 */
    public static final ZonedDateTime V14_DEPRECATION = ZonedDateTime.of(2026, 10, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    public static final ZonedDateTime V14_SUNSET = ZonedDateTime.of(2030, 4, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    @Override
    public void configureApiVersioning(ApiVersionConfigurer configurer) {
        // 弃用处理器：为 1.4 声明弃用日、日落日与两个说明链接。
        // 它把"弃用状态机"从文档搬进了协议——每个命中 1.4 的响应都会自动携带三个头。
        StandardApiVersionDeprecationHandler deprecation =
                new StandardApiVersionDeprecationHandler(new SemanticApiVersionParser());
        deprecation.configureVersion("1.4")
                .setDeprecationDate(V14_DEPRECATION)
                .setDeprecationLink(URI.create("https://api.demo.test/docs/deprecations/v1-4"))
                .setSunsetDate(V14_SUNSET)
                .setSunsetLink(URI.create("https://api.demo.test/docs/sunset/v1-4"));

        configurer
                // 载体①：自定义 Header（对外开放最常用；网关与 curl 都一眼可见）
                .useRequestHeader("X-API-Version")
                // 载体②：媒体类型参数（Accept: application/json;version=1.5）
                // 纯 REST 风格，但客户端必须理解这个参数，生态支持弱
                .useMediaTypeParameter(MediaType.APPLICATION_JSON, "version")
                // 载体③：路径段（/test129/pv/1.4/... 里的第 2 段，从 0 数）
                // 谓词把这个解析器限制在 /test129/pv/** 下，避免污染其他路由
                .usePathSegment(2, path -> path.value().startsWith("/test129/pv/"))
                .setVersionParser(new SemanticApiVersionParser())   // 语义比较：1.10 > 1.9
                .setVersionRequired(true)                            // 缺版本号即 400，禁止静默默认
                .addSupportedVersions("1.4", "1.5")                  // 支持列表以外一律 400
                .setDeprecationHandler(deprecation);
    }
}
```

同一 URL、两个 handler，响应形状各表一版：

```java
// test/test129/api/AgentProfileController.java —— 场景一：同一端点双版本，响应形状不同
package test.test129.api;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 场景一的主角：同一个 URL、同一个方法名语义，按请求里的版本走两个 handler。
 * 1.4 的契约（老）只有 agentId + displayName；1.5 的契约（新）多了 usage 对象。
 * 这就是 §5.4 里"响应新增字段"那种兼容变更——但为了演示形状差异，这里用两个 record 各表一版。
 */
@RestController
@RequestMapping("/test129/agents")
public class AgentProfileController {

    /** 1.4 契约：两个字段。 */
    public record ProfileV14(String agentId, String displayName) {
    }

    /** 1.5 契约：三个字段（新增 usage）。 */
    public record ProfileV15(String agentId, String displayName, Usage usage) {
    }

    /** 1.5 新增的嵌套对象。 */
    public record Usage(int promptTokens, int completionTokens) {
    }

    /** 1.4 的响应形状 —— Header / Accept / 路径三种载体解析出的版本都会在这里被分派。 */
    @GetMapping(value = "/{agentId}/profile", version = "1.4")
    public Mono<ProfileV14> profileV14(@PathVariable String agentId) {
        return Mono.just(new ProfileV14(agentId, "客服助手（v1.4 契约）"));
    }

    /** 1.5 的响应形状 —— 多一个 usage 对象。 */
    @GetMapping(value = "/{agentId}/profile", version = "1.5")
    public Mono<ProfileV15> profileV15(@PathVariable String agentId) {
        return Mono.just(new ProfileV15(agentId, "客服助手（v1.5 契约）",
                new Usage(128, 64)));
    }

    /**
     * 只存在于 1.5 的新端点。请求版本为 1.4 时没有 handler 匹配——
     * 这条 curl 用来实测"版本有效但该端点没有这个版本"会得到什么状态码。
     */
    @GetMapping(value = "/{agentId}/usage", version = "1.5")
    public Mono<Usage> usage(@PathVariable String agentId) {
        return Mono.just(new Usage(1024, 256));
    }

    /** 给场景五复用的固定能力清单：版本化接口也能有公共只读端点。 */
    // version() 是单个 String 不是数组：要覆盖多版本要么写 "1.4+"（baseline 写法，≥1.4 全命中），
    // 要么复制多个 handler。javap 实证 @RequestMapping.version() 返回 String。
    @GetMapping(value = "/capabilities", version = "1.4+")
    public Mono<List<String>> capabilities() {
        return Mono.just(List.of("profile:read", "chat:stream", "usage:read"));
    }
}
```

URL 路径载体的写法（版本段由 `usePathSegment(2, ...)` 解析，`{version}` 同时是路径变量）：

```java
// test/test129/api/AgentPathVersionController.java —— 场景一补充：路径段载体（/test129/pv/{version}/...）
package test.test129.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 对外开放最常见的 URL 路径版本形态：/test129/pv/1.4/agents/{id}/profile。
 * 版本号在路径第 2 段（从 0 数：test129=0、pv=1、1.4=2），由
 * ApiVersionConfig 里的 usePathSegment(2, ...) 解析。
 *
 * 好消息：路径里的版本段与 Header 版本走同一套校验，不需要自己写 if。
 * 代价：每个 handler 的路径上多了一个 {version} 变量（见方法签名）。
 */
@RestController
@RequestMapping("/test129/pv/{version}/agents")
public class AgentPathVersionController {

    /** 1.4 路径契约。 */
    @GetMapping(value = "/{agentId}/profile", version = "1.4")
    public Mono<String> profileV14(@PathVariable String version, @PathVariable String agentId) {
        return Mono.just("path-versioned v" + version + " -> " + agentId + "（旧版路径契约）");
    }

    /** 1.5 路径契约。 */
    @GetMapping(value = "/{agentId}/profile", version = "1.5")
    public Mono<String> profileV15(@PathVariable String version, @PathVariable String agentId) {
        return Mono.just("path-versioned v" + version + " -> " + agentId + "（新版路径契约，含 usage）");
    }
}
```

启动后依次打六条，覆盖"同一端点的三种版本载体 + 两类拒绝"：

```bash
# ① Header 载体：1.4 命中旧 handler
curl -s -H "X-API-Version: 1.4" http://localhost:$PORT/test129/agents/a1/profile
{"agentId":"a1","displayName":"客服助手（v1.4 契约）"}

# ② Header 载体：1.5 命中新 handler（多 usage 对象）
curl -s -H "X-API-Version: 1.5" http://localhost:$PORT/test129/agents/a1/profile
{"agentId":"a1","displayName":"客服助手（v1.5 契约）","usage":{"promptTokens":128,"completionTokens":64}}

# ③ 缺版本号：required=true → 400，绝不静默默认
curl -s -i http://localhost:$PORT/test129/agents/a1/profile
HTTP/1.1 400 Bad Request
{"timestamp":"...","path":"/test129/agents/a1/profile","status":400,"error":"Bad Request","requestId":"...","message":"API version is required."}

# ④ 版本不在支持列表 → 400（注意 9.9 被规范化成 9.9.0）
curl -s -i -H "X-API-Version: 9.9" http://localhost:$PORT/test129/agents/a1/profile
HTTP/1.1 400 Bad Request
{"timestamp":"...","path":"/test129/agents/a1/profile","status":400,"error":"Bad Request","requestId":"...","message":"Invalid API version: '9.9.0'."}

# ⑤ Accept 媒体类型载体：版本藏在 application/json 的参数里
curl -s -i -H "Accept: application/json;version=1.5" http://localhost:$PORT/test129/agents/a1/profile
HTTP/1.1 200 OK
Content-Type: application/json;version=1.5
{"agentId":"a1","displayName":"客服助手（v1.5 契约）","usage":{"promptTokens":128,"completionTokens":64}}

# ⑥ 路径段载体：/test129/pv/1.4/ 与 /test129/pv/1.5/
curl -s http://localhost:$PORT/test129/pv/1.4/agents/a1/profile
path-versioned v1.4 -> a1（旧版路径契约）
curl -s http://localhost:$PORT/test129/pv/1.5/agents/a1/profile
path-versioned v1.5 -> a1（新版路径契约，含 usage）
```

失败排查：③ 若返回 200 而不是 400，检查是否漏了 `setVersionRequired(true)`；⑥ 若返回 400，检查路径谓词——`usePathSegment(2, path -> path.value().startsWith("/test129/pv/"))` 里的下标是**路径段序号**（`test129`=0、`pv`=1、`1.4`=2），不是 `/` 分隔后的数组下标。

**这几条实跑暴露了三个必须写进设计文档的细节**：

| 现象 | 实测结果 | 设计含义 |
|---|---|---|
| 请求版本有效，但该端点没有这个版本 | **404 Not Found**（不是 406） | "端点不存在"与"端点没有这个版本"对客户端不可区分。新端点上线时要么在旧版本里也给一个明确的 404 说明，要么直接给新端点标 `1.4+` baseline |
| 缺版本号 / 版本不在支持列表 | 均 **400**，响应体 `message` 分别为 `API version is required.` 与 `Invalid API version: '9.9.0'.` | 两种语义共用 400，但 message 不同；客户端做错误分支时要读 message 而不能只看状态码 |
| `required=true` 的作用范围 | **全局**：连 `/test129/docs/**`、`/test129/open/billing` 这类文档与账单端点也要求版本号 | 版本强制是 mapping 层属性，不是"只对业务端点生效"；文档端点也要带版本，或给它们单开一套不带版本的映射 |

还有两个 API 真值（javap 实证）：`@RequestMapping.version()` 返回**单个 `String`**，不是数组——要一个 handler 覆盖多版本用 baseline 写法 `"1.4+"`（表示请求版本 ≥ 1.4），别写成 `{"1.4","1.5"}`；方法参数注入 `SemanticApiVersionParser.Version` 只支持 `Version` 与 `Optional<Version>` 两种类型，注入后可直接做运行期分支。

**场景二：政务/医疗·弃用通告——让客户的监控自己发现"你在用旧版"**

- **业务现场**：1.4 进入 DEPRECATED 后，合规要求"每个仍在用旧版的客户都能被自己的监控发现"，而不是等平台打电话通知。某医院内网客户端多年不升级，运维只认 HTTP 响应头。
- **痛点**：公告发在邮件和博客里，客户的 SDK 与告警系统读不到；等真到日落日，对方的报障电话才来。另一个极端是把弃用信息塞进响应体——老客户端按固定 schema 反序列化会直接失败，反而制造事故。
- **落点**：§4.2 的两个协议头 + `StandardApiVersionDeprecationHandler`。响应头是"带外"信号：不改响应体形状，客户监控加一条 Header 规则就能发现。

配置已在场景一的 `ApiVersionConfig` 里（`configureVersion("1.4")` 那一段），这里补上"对客户公示的版本日历"出口：

```java
// test/test129/governance/VersionLifecycle.java —— 版本生命周期台账（对外公示的弃用日历）
package test.test129.governance;

import java.util.List;

/**
 * 一个版本在生命周期状态机里的位置。这张台账就是"产品化"里对客户公示的那份日历：
 * 每个版本什么时候弃用、什么时候日落、通知期多长，全部可查而不是只活在发布邮件里。
 *
 * state 取值对齐 §4.1 四状态：ACTIVE / DEPRECATED / SUNSET / REMOVED。
 */
public record VersionLifecycle(String version,
                               String state,
                               String deprecationDate,
                               String sunsetDate,
                               int noticeWeeks,
                               String note) {

    /** 本 demo 的版本台账（生产由发布流水线维护并随发布提交）。 */
    public static final List<VersionLifecycle> CALENDAR = List.of(
            new VersionLifecycle("1.3", "REMOVED", "2026-03-01", "2026-09-30", 26,
                    "已下线：请求返回 410 + 迁移指引，见场景三"),
            new VersionLifecycle("1.4", "DEPRECATED", "2026-10-01", "2030-04-01", 26,
                    "功能完整可用：每个响应自动携带 Deprecation / Sunset / Link 头"),
            new VersionLifecycle("1.5", "ACTIVE", "-", "-", 0,
                    "当前推荐版本：契约冻结，只加不改"));
}
```

```java
// test/test129/api/DocsController.java —— 场景二：对外公示的版本日历
package test.test129.api;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import test.test129.governance.VersionLifecycle;

/**
 * 契约即交付物：客户会拿你的文档生成 SDK，文档里每一个字都是承诺。
 * 本类只公示版本日历；SSE 事件字典放在场景六的 SseDocsController 里
 * （那份字典要用到事件生产者，按"用到什么引入什么"的顺序晚一步出现）。
 *
 * 注意：这些文档端点本身也吃版本校验（required=true 是全局的），
 * 所以 curl 时同样要带 X-API-Version——这是真实框架行为，不是 demo 的额外要求。
 */
@RestController
@RequestMapping("/test129/docs")
public class DocsController {

    /** 对客户公示的版本生命周期：谁已下线、谁弃用中、谁当前推荐。 */
    @GetMapping(value = "/lifecycle", version = "1.4+")
    public Mono<List<VersionLifecycle>> lifecycle() {
        return Mono.just(VersionLifecycle.CALENDAR);
    }
}
```

用 `-D -` 只打印响应头，能清楚看到 1.4 与 1.5 的差别：

```bash
# 1.4：三个弃用信号全在响应头里
curl -s -D - -o /dev/null -H "X-API-Version: 1.4" http://localhost:$PORT/test129/agents/a1/profile
HTTP/1.1 200 OK
Deprecation: @1790812800
Link: <https://api.demo.test/docs/deprecations/v1-4>; rel="deprecation"; type="text/html"
Sunset: Mon, 1 Apr 2030 00:00:00 GMT
Link: <https://api.demo.test/docs/sunset/v1-4>; rel="sunset"; type="text/html"
Content-Type: application/json
Content-Length: 62

# 1.5：同样的端点，没有任何弃用头
curl -s -D - -o /dev/null -H "X-API-Version: 1.5" http://localhost:$PORT/test129/agents/a1/profile
HTTP/1.1 200 OK
Content-Type: application/json
Content-Length: 113

# 对客户公示的版本日历（文档端点也要带版本号——required=true 全局生效）
curl -s -H "X-API-Version: 1.5" http://localhost:$PORT/test129/docs/lifecycle
[{"version":"1.3","state":"REMOVED","deprecationDate":"2026-03-01","sunsetDate":"2026-09-30","noticeWeeks":26,"note":"已下线：请求返回 410 + 迁移指引，见场景三"},{"version":"1.4","state":"DEPRECATED","deprecationDate":"2026-10-01","sunsetDate":"2030-04-01","noticeWeeks":26,"note":"功能完整可用：每个响应自动携带 Deprecation / Sunset / Link 头"},{"version":"1.5","state":"ACTIVE","deprecationDate":"-","sunsetDate":"-","noticeWeeks":0,"note":"当前推荐版本：契约冻结，只加不改"}]
```

失败排查：若头里没有 `Deprecation`，检查 `setDeprecationHandler(...)` 是否挂到了 `ApiVersionConfigurer` 上——处理器只配置不挂载不会生效；若 `Sunset` 日期与你设置的差几小时，检查 `ZonedDateTime` 的时区（演示统一用 UTC，生产按你的公示口径统一）。

三个头的实测格式**必须写进对接文档**（本地 7.0.8 实跑 + 字节码双证）：

| 头 | 实测值 | 格式说明 |
|---|---|---|
| `Deprecation` | `@1790812800` | 字节码证实由 `epochSecond` 拼成 `@<秒级 Unix 时间戳>`，即 IETF structured-field 的日期写法（Deprecation 头草案后期版本采用）。**不是** `true`，也**不是** ISO 日期 |
| `Sunset` | `Mon, 1 Apr 2030 00:00:00 GMT` | 字节码证实用 `DateTimeFormatter.RFC_1123_DATE_TIME` 渲染——**日字段不补零**。RFC 8594 要求 IMF-fixdate（`01 Apr`），个位数日期上两者字节不同；消费端解析要容忍 |
| `Link` | `<uri>; rel="deprecation"; type="text/html"` | 两个链接都用 `Link` 头，靠 `rel` 区分；`type` 默认 `text/html`，可通过 `setDeprecationLink(URI, MediaType)` 覆盖 |

**场景三：政务·日落日之后返回 410——"删掉 handler"不是下线**

- **业务现场**：1.3 的日落日已过，监管要求"确认已下线"：客户端必须收到明确的"永久移除"信号，而不是一个像网络故障的 404，更不是仍然能通的 200。
- **痛点**：很多团队的下线动作只是把 handler 删掉或从支持列表移除——前者返回 404（客户端重试到天荒地老），后者被框架判成 400（"你传了个不存在的版本"）。两种都不表达"这个版本曾经存在、现在永久没了"。
- **落点**：§4.1 的 REMOVED 状态 + 一道 `HIGHEST_PRECEDENCE` 的 `WebFilter`。它在框架版本校验**之前**跑，把已下线版本拦成 410，并附迁移指引。

```java
// test/test129/governance/RetiredVersionFilter.java —— 场景三：日落日之后的 410 Gone 闸门
package test.test129.governance;

import java.util.List;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * 版本生命周期的终点：请求已下线版本时返回 410 Gone + 迁移指引。
 *
 * 为什么框架不直接给 410？
 *   Spring 的版本校验对"不在 supportedVersions 里"的版本一律 400（InvalidApiVersionException 实证），
 *   它表达的是"你请求了个不存在的版本"；而 REMOVED 表达的是"这个版本曾经存在、现在永久没了"——
 *   语义不同，HTTP 状态码必须不同，所以需要这道显式闸门。
 *
 * 闸门必须在版本校验之前跑（HIGHEST_PRECEDENCE），否则 1.3 会先被框架按"不支持"判成 400。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RetiredVersionFilter implements WebFilter {

    /** 已下线版本集合：生产里由发布流水线在日落日当天写入，这里写死保证 demo 任何时间跑结果一致。 */
    private static final List<String> RETIRED_VERSIONS = List.of("1.3");

    private static final String MIGRATION_URL = "https://api.demo.test/docs/migrate/v1-3-to-1-5";
    private static final String SUNSET_DATE = "2026-09-30";

    private final ObjectMapper objectMapper;

    public RetiredVersionFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 410 的响应体：告诉客户端"没了、什么时候没的、去哪看迁移"。 */
    public record RetiredVersionError(String version, String sunsetDate, String migrationUrl, String message) {
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String version = resolveVersion(exchange.getRequest());
        if (version == null || !RETIRED_VERSIONS.contains(version)) {
            return chain.filter(exchange);   // 不是已下线版本，放行给后续的版本校验与路由
        }
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.GONE);                       // 410：永久移除，客户端不该重试
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        // Link 头把迁移文档机读出来——与弃用期的 rel="sunset" 保持同一套链接语义
        response.getHeaders().add(HttpHeaders.LINK, "<" + MIGRATION_URL + ">; rel=\"sunset\"");
        RetiredVersionError body = new RetiredVersionError(version, SUNSET_DATE, MIGRATION_URL,
                "API 版本 " + version + " 已于 " + SUNSET_DATE + " 下线，请迁移到 1.5");
        byte[] bytes = objectMapper.writeValueAsBytes(body);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    /**
     * demo 只认两种版本载体：Header 与 /test129/pv/{version}/ 路径段。
     * 生产里如果还支持 Accept 媒体类型参数，这里也要按同一优先级补齐（否则闸门会漏）。
     *
     * 注意：PathContainer.elements() 里混着分隔符（Separator）与路径段（PathSegment），
     * 下标不能直接当"第几段"用——必须只对 PathSegment 计数。
     */
    private String resolveVersion(ServerHttpRequest request) {
        String header = request.getHeaders().getFirst("X-API-Version");
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        int segmentIndex = 0;
        String first = null;
        String second = null;
        String third = null;
        for (PathContainer.Element element : request.getPath().pathWithinApplication().elements()) {
            if (element instanceof PathContainer.PathSegment) {
                if (segmentIndex == 0) {
                    first = element.value();
                } else if (segmentIndex == 1) {
                    second = element.value();
                } else if (segmentIndex == 2) {
                    third = element.value();
                    break;
                }
                segmentIndex++;
            }
        }
        if ("test129".equals(first) && "pv".equals(second) && third != null) {
            return third.replace("v", "");
        }
        return null;
    }
}
```

```bash
# 已下线版本：410 Gone + 迁移链接（Header 载体）
curl -s -i -H "X-API-Version: 1.3" http://localhost:$PORT/test129/agents/a1/profile
HTTP/1.1 410 Gone
Content-Type: application/json
Link: <https://api.demo.test/docs/migrate/v1-3-to-1-5>; rel="sunset"
content-length: 178

{"version":"1.3","sunsetDate":"2026-09-30","migrationUrl":"https://api.demo.test/docs/migrate/v1-3-to-1-5","message":"API 版本 1.3 已于 2026-09-30 下线，请迁移到 1.5"}

# 路径载体同样被闸门拦住
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:$PORT/test129/pv/1.3/agents/a1/profile
410

# 对照：1.2 从没发布过（不在 retire 集合）→ 框架判 400，不是 410
curl -s -H "X-API-Version: 1.2" http://localhost:$PORT/test129/agents/a1/profile
{"timestamp":"...","path":"/test129/agents/a1/profile","status":400,"error":"Bad Request","requestId":"...","message":"Invalid API version: '1.2.0'."}
```

失败排查：若 1.3 返回 400 而不是 410，检查过滤器的 `@Order`——它必须比框架的版本校验更早（`Ordered.HIGHEST_PRECEDENCE`）；若路径载体没被拦，检查 `resolveVersion` 是否把路径段也认了（本 demo 同时支持 Header 与 `/pv/{version}/`）。

**410 与 400 的分工**是这条场景的核心：400 说"你的请求有问题"（客户端改请求），410 说"这个东西永久没了，别再来了"（客户端改代码/迁移）。两者绝不能用同一个状态码糊过去——前者会让客户以为传错了参数，后者会让客户以为服务临时挂了。打个比方：400 是你敲错了门牌号（改对还能进），410 是门上贴了"本店已搬迁，新址见链接"（别敲了，照链接走）。另外，**已下线集合在生产里由发布流水线在日落日当天写入**（代码里写死只是为了 demo 可复现），不要靠人肉记得去删代码。

**场景四：电商/制造业·契约门禁——"这次改动敢不敢发"由流水线判**

- **业务现场**：大促前两周冻结契约。某次 PR 看似只改了一个字段名，实际让三家集成商的 SDK 反序列化失败。评审人看 Java diff 看不出"删字段"对 SDK 的杀伤力。
- **痛点**：破坏性变更的判定靠直觉与经验，不同评审人结论不一致；"先合了再说"之后，公告与日落计划全部缺失。
- **落点**：§5.4 的兼容矩阵 + 契约门禁。把矩阵做成可执行判定器，输入变更集，输出 PASS/FAIL 与公告清单。

```java
// test/test129/governance/ChangeKind.java —— §5.4 兼容矩阵里的变更类型（机器可读版）
package test.test129.governance;

/**
 * 契约变更的 11 种类型。它们不是凭空列的——每一种都对应 §5.4 兼容矩阵的一行，
 * 判定结论（兼容 / 需公告 / 破坏）由 ChangeClassifier 统一给出，
 * 这样"这次改动算不算破坏性"不再依赖评审人的直觉。
 */
public enum ChangeKind {
    RESPONSE_ADD_OPTIONAL_FIELD,          // 响应新增可选字段
    RESPONSE_REMOVE_FIELD,                // 响应删除/改名字段
    REQUEST_ADD_REQUIRED_FIELD,           // 请求新增必填字段
    REQUEST_ADD_OPTIONAL_DEFAULT_CHANGE,  // 请求新增可选字段并改变默认行为
    FIELD_TYPE_CHANGE,                    // 字段类型变化
    ENUM_ADD_VALUE,                       // 枚举新增值
    ENUM_REMOVE_OR_RESEMANTIC,            // 枚举删除或改语义
    SSE_ADD_EVENT,                        // 新增 SSE 事件
    SSE_REMOVE_OR_RENAME_EVENT,           // 删除/改名 SSE 事件
    SSE_ORDER_CHANGE,                     // 事件顺序或必现性变化
    ERROR_SEMANTICS_CHANGE                // 错误码语义变化（含鉴权/限流收紧）
}
```

```java
// test/test129/governance/ContractChange.java —— 一条待评审的契约变更
package test.test129.governance;

/**
 * 契约门禁的输入单元：release 里的一条变更描述。
 * id 用于在报告里定位到具体条目（对应 OpenAPI diff 里的一个 pointer）。
 */
public record ContractChange(String id, ChangeKind kind, String description) {
}
```

```java
// test/test129/governance/ChangeClassifier.java —— 场景四：把 §5.4 兼容矩阵变成可执行判定
package test.test129.governance;

import org.springframework.stereotype.Component;

/**
 * "破坏性变更"不能靠直觉判断——这个类把兼容矩阵落地成 switch：
 * 输入一条变更类型，输出契约面、判定结论、版本动作与理由。
 *
 * verdict 三态：
 *   COMPATIBLE —— 同版本即可，无需公告；
 *   ANNOUNCE   —— 形状兼容但客户端可能感知（枚举加值、新增 SSE 事件、行为漂移），必须公告；
 *   BREAKING   —— 必须新开 MAJOR，旧版本走弃用/日落流程。
 */
@Component
public class ChangeClassifier {

    /** 一条变更的判定结果。surface ∈ {REQUEST, RESPONSE, SSE, SEMANTIC}。 */
    public record Classification(String id, String surface, String verdict, String versionAction, String why) {
    }

    public Classification classify(ContractChange change) {
        return switch (change.kind()) {
            case RESPONSE_ADD_OPTIONAL_FIELD -> new Classification(change.id(), "RESPONSE",
                    "COMPATIBLE", "同版本（建议在变更日志提一句）",
                    "字段只增不改形状；开启未知字段严格反序列化的客户端需公告");

            case RESPONSE_REMOVE_FIELD -> new Classification(change.id(), "RESPONSE",
                    "BREAKING", "新 MAJOR",
                    "SDK 编译失败或运行时字段为空");

            case REQUEST_ADD_REQUIRED_FIELD -> new Classification(change.id(), "REQUEST",
                    "BREAKING", "新 MAJOR",
                    "旧客户端不传该字段，请求直接 4xx");

            case REQUEST_ADD_OPTIONAL_DEFAULT_CHANGE -> new Classification(change.id(), "SEMANTIC",
                    "ANNOUNCE", "同版本 + 行为公告，或新 MAJOR",
                    "形状兼容但默认行为变了——属于行为漂移，最隐蔽的一类破坏");

            case FIELD_TYPE_CHANGE -> new Classification(change.id(), "REQUEST/RESPONSE",
                    "BREAKING", "新 MAJOR",
                    "number → string 这类变化会直接反序列化失败");

            case ENUM_ADD_VALUE -> new Classification(change.id(), "RESPONSE",
                    "ANNOUNCE", "同版本 + 公告",
                    "穷举 switch 的客户端会落 default 分支，行为可能错误");

            case ENUM_REMOVE_OR_RESEMANTIC -> new Classification(change.id(), "SEMANTIC",
                    "BREAKING", "新 MAJOR",
                    "业务判断错误，且编译器不一定报错");

            case SSE_ADD_EVENT -> new Classification(change.id(), "SSE",
                    "ANNOUNCE", "同版本 + 事件字典更新",
                    "客户端必须忽略未知事件；不公告会让严格客户端崩");

            case SSE_REMOVE_OR_RENAME_EVENT -> new Classification(change.id(), "SSE",
                    "BREAKING", "新 MAJOR",
                    "解析器静默走进 default，表现为'机器人不说话了'");

            case SSE_ORDER_CHANGE -> new Classification(change.id(), "SSE",
                    "BREAKING", "新 MAJOR",
                    "客户端状态机错乱（如先收到 delta 后收到 open）");

            case ERROR_SEMANTICS_CHANGE -> new Classification(change.id(), "SEMANTIC",
                    "BREAKING", "新 MAJOR 或提前公告 + 迁移窗口",
                    "客户端分支误判、重试策略失效（含鉴权/限流收紧导致的 401/429）");
        };
    }
}
```

```java
// test/test129/governance/ContractGate.java —— 场景四：发布门禁（有破坏性变更没走流程就 FAIL）
package test.test129.governance;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 契约测试门禁的判定核心。它回答流水线上那个关键问题：
 * "这次构建相对上一版已发布契约，能不能直接发？"
 *
 * 三条规则（对应 §5.4 的门禁清单）：
 *   1) 出现 BREAKING → PR 必须打 api-major 标签，否则 FAIL；
 *   2) 出现 BREAKING → 必须给出日落日期（对客户的 Sunset 承诺），否则 FAIL；
 *   3) 出现 ANNOUNCE → 不阻断发布，但必须出现在报告的 announcement 清单里——
 *      "合了再说"正是公告遗漏的高发点。
 */
@Component
public class ContractGate {

    /** 门禁输入：一次发布带来的全部变更 + 两个流程标记。 */
    public record GateRequest(String release,
                              boolean apiMajorLabeled,
                              String sunsetDate,
                              List<ContractChange> changes) {
    }

    /** 门禁输出：决策（PASS/FAIL）、阻断原因、逐条判定、需要公告的条目。 */
    public record GateResult(String release,
                             String decision,
                             List<String> blockers,
                             List<ChangeClassifier.Classification> classifications,
                             List<String> announcements) {
    }

    private final ChangeClassifier classifier;

    public ContractGate(ChangeClassifier classifier) {
        this.classifier = classifier;
    }

    public GateResult evaluate(GateRequest request) {
        // 逐条判定：每条变更都留下可审计的结论，而不是只给一个总分
        List<ChangeClassifier.Classification> classifications = request.changes().stream()
                .map(classifier::classify)
                .toList();

        List<String> blockers = new ArrayList<>();
        List<String> announcements = classifications.stream()
                .filter(c -> "ANNOUNCE".equals(c.verdict()))
                .map(c -> c.id() + "：" + c.why())
                .toList();

        boolean hasBreaking = classifications.stream().anyMatch(c -> "BREAKING".equals(c.verdict()));
        if (hasBreaking && !request.apiMajorLabeled()) {
            blockers.add("存在 BREAKING 变更，但 PR 未打 api-major 标签");
        }
        if (hasBreaking && (request.sunsetDate() == null || request.sunsetDate().isBlank())) {
            blockers.add("存在 BREAKING 变更，但未给出日落日期（Sunset 承诺缺失）");
        }

        return new GateResult(request.release(),
                blockers.isEmpty() ? "PASS" : "FAIL",
                blockers,
                classifications,
                announcements);
    }
}
```

```java
// test/test129/api/ContractGateController.java —— 场景四的 HTTP 出口（CI 可调）
package test.test129.api;

import java.util.Arrays;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import test.test129.governance.ChangeKind;
import test.test129.governance.ContractGate;

/**
 * 契约门禁的两个出口：
 *   GET  /test129/governance/change-kinds —— 查全部变更类型（给评审人对照）
 *   POST /test129/governance/contract-gate —— 提交一次发布的变更集，拿 PASS/FAIL
 *
 * CI 里就是这一步把"破坏性变更"拦在合并之前。
 */
@RestController
@RequestMapping("/test129/governance")
public class ContractGateController {

    private final ContractGate gate;

    public ContractGateController(ContractGate gate) {
        this.gate = gate;
    }

    /** 让评审人知道 kind 字段能填哪些值（避免手写拼错被反序列化拒绝）。 */
    @GetMapping("/change-kinds")
    public Mono<List<String>> changeKinds() {
        return Mono.just(Arrays.stream(ChangeKind.values()).map(Enum::name).toList());
    }

    /** 门禁判定入口。 */
    @PostMapping("/contract-gate")
    public Mono<ContractGate.GateResult> evaluate(@RequestBody ContractGate.GateRequest request) {
        return Mono.just(gate.evaluate(request));
    }
}
```

门禁的判定有五条出口，先把逻辑看全再打 curl：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["变更集 + api-major 标签 + 日落日期"] --> B{"存在 BREAKING？"}
    B -->|"否"| C{"存在 ANNOUNCE？"}
    C -->|"是"| D["PASS + 公告清单"]
    C -->|"否"| E["PASS"]
    B -->|"是"| F{"打了 api-major？"}
    F -->|"否"| G["FAIL：缺标签"]
    F -->|"是"| H{"给了日落日期？"}
    H -->|"否"| I["FAIL：缺 Sunset 承诺"]
    H -->|"是"| J["PASS（新 MAJOR + 共存计划）"]
```

```bash
# 兼容变更集：PASS，但 ANNOUNCE 项进公告清单
curl -s -H "Content-Type: application/json" -H "X-API-Version: 1.5" \
  -X POST http://localhost:$PORT/test129/governance/contract-gate \
  -d '{"release":"1.5.2","apiMajorLabeled":false,"sunsetDate":null,"changes":[{"id":"c1","kind":"RESPONSE_ADD_OPTIONAL_FIELD","description":"profile 新增 usage 对象"},{"id":"c2","kind":"SSE_ADD_EVENT","description":"SSE 流新增 usage 事件"}]}'
{"release":"1.5.2","decision":"PASS","blockers":[],"classifications":[{"id":"c1","surface":"RESPONSE","verdict":"COMPATIBLE","versionAction":"同版本（建议在变更日志提一句）","why":"字段只增不改形状；开启未知字段严格反序列化的客户端需公告"},{"id":"c2","surface":"SSE","verdict":"ANNOUNCE","versionAction":"同版本 + 事件字典更新","why":"客户端必须忽略未知事件；不公告会让严格客户端崩"}],"announcements":["c2：客户端必须忽略未知事件；不公告会让严格客户端崩"]}

# 破坏性变更集且未走流程：FAIL，两条阻断原因同时给出
curl -s -H "Content-Type: application/json" -H "X-API-Version: 1.5" \
  -X POST http://localhost:$PORT/test129/governance/contract-gate \
  -d '{"release":"2.0.0","apiMajorLabeled":false,"sunsetDate":null,"changes":[{"id":"c1","kind":"SSE_REMOVE_OR_RENAME_EVENT","description":"done 改名为 completion"},{"id":"c2","kind":"RESPONSE_REMOVE_FIELD","description":"删掉 displayName"}]}'
{"release":"2.0.0","decision":"FAIL","blockers":["存在 BREAKING 变更，但 PR 未打 api-major 标签","存在 BREAKING 变更，但未给出日落日期（Sunset 承诺缺失）"],"classifications":[{"id":"c1","surface":"SSE","verdict":"BREAKING","versionAction":"新 MAJOR","why":"解析器静默走进 default，表现为'机器人不说话了'"},{"id":"c2","surface":"RESPONSE","verdict":"BREAKING","versionAction":"新 MAJOR","why":"SDK 编译失败或运行时字段为空"}],"announcements":[]}

# 同样的破坏性变更，补齐标签与日落日期：PASS（放行到共存流程）
curl -s -H "Content-Type: application/json" -H "X-API-Version: 1.5" \
  -X POST http://localhost:$PORT/test129/governance/contract-gate \
  -d '{"release":"2.0.0","apiMajorLabeled":true,"sunsetDate":"2027-06-30","changes":[{"id":"c1","kind":"REQUEST_ADD_REQUIRED_FIELD","description":"chat 新增必填 tenantId"}]}'
{"release":"2.0.0","decision":"PASS","blockers":[],"classifications":[{"id":"c1","surface":"REQUEST","verdict":"BREAKING","versionAction":"新 MAJOR","why":"旧客户端不传该字段，请求直接 4xx"}],"announcements":[]}
```

失败排查：若 POST 返回 400，先看 `kind` 是否拼错——`GET /test129/governance/change-kinds` 会列出全部合法枚举值（Jackson 对未知枚举值直接反序列化失败）；若返回 415，检查 `Content-Type: application/json`。

这条场景的工程意义在于：**门禁比较的是"上一版已发布的契约"与"本版构建的契约"**，不是代码与代码。本 demo 用"变更意图"模拟 diff 的输出；生产里把 `ContractChange` 换成 OpenAPI 快照 diff 的分类结果，判定器一行不用改。注意 `ANNOUNCE` 不阻断发布但必须出现在公告清单里——"合了再说"正是公告遗漏的高发点。

**场景五：多租户 SaaS·配额与计量——配额在前，计量在后，版本必须进账单**

- **业务现场**：开放平台按 Key 卖套餐：免费 3 次/窗口、付费 10 次/窗口。财务月底要按"接口版本"拆分 token 成本，回答"1.4 的长尾客户还剩多少迁移量"与"哪个版本单请求更贵"。
- **痛点**：把配额检查放在模型调用之后，超限客户仍然烧掉一次昂贵的推理；把计量塞进同一条同步链路，账务服务抖动会直接放大成推理入口 5xx；计量事件里不记版本，月底对不上"双跑期到底谁在花钱"。
- **落点**：§6 的三个架构要点——配额同步前置、计量异步后置、版本上下文进入计量事件。

这三件事的关系像餐厅：配额是**点单前先看余额**（当场拦，不能等菜上了才说钱不够），计量是**月底出账单**（可以先吃后结，允许最终一致），版本上下文是**账单上必须写清点的是哪份菜单**（否则月底算不出 1.4 套餐与 1.5 套餐各花了多少）。

```java
// test/test129/open/ApiKeyRegistry.java —— 场景五：消费者身份与套餐（Key 是身份，不是版本）
package test.test129.open;

import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Key 是消费者的身份，版本是消费者的能力——两者正交（§6）。
 * 这里只做最小实现：Key → 套餐 → 配额上限。生产里 Key 的发放/轮换/吊销
 * 由鉴权体系承载（见 12-安全与权限控制），本 demo 不重复造。
 */
@Component
public class ApiKeyRegistry {

    /** 一个 Key 的账户信息：套餐名 + 每个窗口的配额上限。 */
    public record KeyAccount(String apiKey, String tier, int quotaPerWindow) {
    }

    private static final Map<String, KeyAccount> ACCOUNTS = Map.of(
            "ak_free_demo", new KeyAccount("ak_free_demo", "FREE", 3),
            "ak_paid_demo", new KeyAccount("ak_paid_demo", "PAID", 10));

    public Optional<KeyAccount> find(String apiKey) {
        return Optional.ofNullable(ACCOUNTS.get(apiKey));
    }
}
```

```java
// test/test129/open/QuotaGate.java —— 场景五：配额是同步前置闸门
package test.test129.open;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

/**
 * 配额检查必须发生在转发之前——超限直接拒绝，绝不让流量打进昂贵的 LLM 调用。
 * 这是"同步前置闸门"，与计量（异步后置出口）不可合并：
 * 把两者塞进一条同步链路，计量服务的抖动会直接放大成推理入口的抖动。
 *
 * 本 demo 用进程内计数模拟"窗口内用量"；生产形态是 Redis 原子计数 / 令牌桶（见 07-多租户隔离）。
 */
@Component
public class QuotaGate {

    private final Map<String, AtomicInteger> usedPerKey = new ConcurrentHashMap<>();

    /**
     * 尝试占用一个配额单位。
     *
     * @return ≥0 表示成功并返回剩余额度；-1 表示超限（本次不计入用量）
     */
    public int tryAcquire(String apiKey, int limit) {
        AtomicInteger used = usedPerKey.computeIfAbsent(apiKey, key -> new AtomicInteger());
        int current = used.incrementAndGet();
        if (current > limit) {
            used.decrementAndGet();   // 超限的请求不能算进用量，否则客户永远回不到额度内
            return -1;
        }
        return limit - current;
    }

    /** 查询当前窗口已用额度（演示端点用）。 */
    public int used(String apiKey) {
        AtomicInteger used = usedPerKey.get(apiKey);
        return used == null ? 0 : used.get();
    }
}
```

```java
// test/test129/open/MeteringService.java —— 场景五：计量是异步后置出口，且必须带版本上下文
package test.test129.open;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Sinks;

/**
 * 计量允许最终一致（先服务后记账）——这是它能异步、能不拖慢推理入口的原因。
 *
 * 本 demo 用 Sinks 直连一个内存清单，好处是 curl 立刻能看到计量结果；
 * 生产形态是 Sinks → 有界队列 → 批量落账单事件流（防丢、防积压、可重放）。
 *
 * 关键设计：计量事件必须携带接口版本。没有版本维度，你回答不了两个问题：
 *   "v1 长尾用户还剩多少迁移量"（双跑期成本依据）
 *   "哪个版本的单请求成本更高"（接口演进的成本账）
 */
@Component
public class MeteringService {

    /** 一条计量事件：身份（Key）+ 能力（版本）+ 成本（tokens）+ 耗时。 */
    public record MeterEvent(String requestId, String apiKey, String apiVersion, int tokens, long millis) {
    }

    /** 账单报表：原始事件 + 按版本聚合的 token 数。 */
    public record BillingReport(List<MeterEvent> events, Map<String, Integer> tokensByVersion) {
    }

    private final Sinks.Many<MeterEvent> sink = Sinks.many().multicast().directBestEffort();
    private final List<MeterEvent> events = new CopyOnWriteArrayList<>();

    public MeteringService() {
        // 订阅者就是"账单事件流"的消费者；directBestEffort 让 demo 里 curl 立即可见
        sink.asFlux().subscribe(events::add);
    }

    public void record(MeterEvent event) {
        sink.tryEmitNext(event);
    }

    public BillingReport report() {
        Map<String, Integer> tokensByVersion = new LinkedHashMap<>();
        for (MeterEvent event : events) {
            tokensByVersion.merge(event.apiVersion(), event.tokens(), Integer::sum);
        }
        return new BillingReport(List.copyOf(events), tokensByVersion);
    }
}
```

```java
// test/test129/api/OpenPlatformController.java —— 场景五：开放面的配额 + 计量 + 版本上下文
package test.test129.api;

import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.accept.SemanticApiVersionParser.Version;

import reactor.core.publisher.Mono;
import test.test129.open.ApiKeyRegistry;
import test.test129.open.MeteringService;
import test.test129.open.QuotaGate;

/**
 * 对外开放面的最小闭环：身份(Key) → 配额(同步前置) → 处理 → 计量(异步后置)。
 * 三条 curl 依次打就依次看到：200 / 429 / 账单报表。
 *
 * 版本对象由框架注入（ApiVersionMethodArgumentResolver 实证：只支持
 * SemanticApiVersionParser.Version 与 Optional<Version> 两种参数类型）——
 * 计量事件里的 apiVersion 就来自这里，而不是自己再解析一遍 Header。
 */
@RestController
@RequestMapping("/test129/open")
public class OpenPlatformController {

    /** 成功响应：把"这次用的哪个版本、还剩多少额度"直接告诉消费者。 */
    public record OpenChatResponse(String requestId, String apiKey, String apiVersion,
                                   String reply, int remainingQuota) {
    }

    /** 失败响应（401/429 共用一个形状）。 */
    public record ErrorBody(String code, String message) {
    }

    private final ApiKeyRegistry keyRegistry;
    private final QuotaGate quotaGate;
    private final MeteringService meteringService;

    public OpenPlatformController(ApiKeyRegistry keyRegistry, QuotaGate quotaGate,
                                  MeteringService meteringService) {
        this.keyRegistry = keyRegistry;
        this.quotaGate = quotaGate;
        this.meteringService = meteringService;
    }

    /** 对外开放的 Agent 调用入口。version = "1.4+" 表示 1.4 及以上都接受。 */
    @GetMapping(value = "/chat", version = "1.4+")
    public Mono<ResponseEntity<Object>> chat(@RequestParam String apiKey,
                                             @RequestParam String message,
                                             Version apiVersion) {
        // ① 身份：认不出 Key 就 401——身份问题不能拖到计费环节才发现
        ApiKeyRegistry.KeyAccount account = keyRegistry.find(apiKey).orElse(null);
        if (account == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ErrorBody("INVALID_API_KEY", "API Key 无效或已吊销")));
        }

        // ② 配额：同步前置闸门——超限直接 429，绝不把请求放进昂贵的推理链路
        int remaining = quotaGate.tryAcquire(apiKey, account.quotaPerWindow());
        if (remaining < 0) {
            return Mono.just(ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "60")   // 告诉客户端多久后再试
                    .body(new ErrorBody("QUOTA_EXCEEDED",
                            "套餐 " + account.tier() + " 的本窗口配额已用尽，请 60 秒后重试")));
        }

        // ③ 处理：本 demo 不接真实模型（零 LLM），回复与 token 数都是确定性的
        String requestId = "req-" + UUID.randomUUID().toString().substring(0, 8);
        int tokens = message.codePointCount(0, message.length()) * 2;
        String reply = "收到：" + message;

        // ④ 计量：异步后置出口。事件里带 apiVersion —— 没有版本维度就答不了"迁移量/版本成本"
        meteringService.record(new MeteringService.MeterEvent(requestId, apiKey,
                apiVersion.toString(), tokens, 5));

        return Mono.just(ResponseEntity.ok(new OpenChatResponse(requestId, apiKey,
                apiVersion.toString(), reply, remaining)));
    }

    /** 账单出口：原始计量事件 + 按版本聚合的 token（双跑期成本核算的依据）。 */
    @GetMapping(value = "/billing", version = "1.4+")
    public Mono<MeteringService.BillingReport> billing() {
        return Mono.just(meteringService.report());
    }

    /** 配额现状查询：让消费者自助看到自己的用量（产品化的一部分）。 */
    @GetMapping(value = "/quota", version = "1.4+")
    public Mono<QuotaView> quota(@RequestParam String apiKey) {
        int limit = keyRegistry.find(apiKey).map(ApiKeyRegistry.KeyAccount::quotaPerWindow).orElse(0);
        return Mono.just(new QuotaView(apiKey, quotaGate.used(apiKey), limit));
    }

    /** 配额视图。 */
    public record QuotaView(String apiKey, int used, int limit) {
    }

    /** 版本号原样回显（给读者确认 Header 传的是什么就记什么）。 */
    @GetMapping(value = "/echo-version", version = "1.4+")
    public Mono<String> echoVersion(@RequestHeader(value = "X-API-Version", required = false) String versionHeader,
                                    Version apiVersion) {
        return Mono.just("resolved=" + apiVersion + ", header=" + versionHeader);
    }
}
```

```bash
# 初始账单为空
curl -s -H "X-API-Version: 1.5" http://localhost:$PORT/test129/open/billing
{"events":[],"tokensByVersion":{}}

# 免费套餐额度 3：前三次成功，剩余额度从 2 递减到 0
curl -s -G -H "X-API-Version: 1.4" --data-urlencode "apiKey=ak_free_demo" --data-urlencode "message=查一下订单" http://localhost:$PORT/test129/open/chat
{"requestId":"req-8fac6f05","apiKey":"ak_free_demo","apiVersion":"1.4.0","reply":"收到：查一下订单","remainingQuota":2}
curl -s -G -H "X-API-Version: 1.4" --data-urlencode "apiKey=ak_free_demo" --data-urlencode "message=再查一下物流" http://localhost:$PORT/test129/open/chat
{"requestId":"req-d1936de7","apiKey":"ak_free_demo","apiVersion":"1.4.0","reply":"收到：再查一下物流","remainingQuota":1}
curl -s -G -H "X-API-Version: 1.5" --data-urlencode "apiKey=ak_free_demo" --data-urlencode "message=第三个请求" http://localhost:$PORT/test129/open/chat
{"requestId":"req-6593c056","apiKey":"ak_free_demo","apiVersion":"1.5.0","reply":"收到：第三个请求","remainingQuota":0}

# 第四次：429 + Retry-After，请求根本没进推理链路
curl -s -i -G -H "X-API-Version: 1.5" --data-urlencode "apiKey=ak_free_demo" --data-urlencode "message=第四个请求" http://localhost:$PORT/test129/open/chat
HTTP/1.1 429 Too Many Requests
Retry-After: 60
Content-Type: application/json
Content-Length: 99

{"code":"QUOTA_EXCEEDED","message":"套餐 FREE 的本窗口配额已用尽，请 60 秒后重试"}

# 账单：三条事件都在，且按版本聚合出 token（1.4 共 22、1.5 共 10）
curl -s -H "X-API-Version: 1.5" http://localhost:$PORT/test129/open/billing
{"events":[{"requestId":"req-8fac6f05","apiKey":"ak_free_demo","apiVersion":"1.4.0","tokens":10,"millis":5},{"requestId":"req-d1936de7","apiKey":"ak_free_demo","apiVersion":"1.4.0","tokens":12,"millis":5},{"requestId":"req-6593c056","apiKey":"ak_free_demo","apiVersion":"1.5.0","tokens":10,"millis":5}],"tokensByVersion":{"1.4.0":22,"1.5.0":10}}

# 认不出的 Key：401（身份问题不能拖到计费环节才发现）
curl -s -i -G -H "X-API-Version: 1.5" --data-urlencode "apiKey=ak_bad" --data-urlencode "message=x" http://localhost:$PORT/test129/open/chat
HTTP/1.1 401 Unauthorized
{"code":"INVALID_API_KEY","message":"API Key 无效或已吊销"}
```

失败排查：若 429 的 `Retry-After` 缺失，检查是否用了 `ResponseEntity.status(...).header(...)` 而不是只设 body；若账单里 `apiVersion` 是 `1.4` 而你在响应里看到 `1.4.0`，这不是 bug——`SemanticApiVersionParser.Version.toString()` 固定补成 `major.minor.patch` 三段（javap 实证）。**这是一个真实的账单口径坑**：想让账单与客户请求头逐字一致，就别用 `Version.toString()` 当对外版本标识，要么存原始 Header，要么显式格式化成两段。

另外注意 `curl` 的中文参数要用 `--data-urlencode`：直接写 `?message=你好` 会因请求行非 ASCII 被 Netty 判 400（本 demo 实跑踩过）。这不是接口设计问题，是 HTTP 请求行的传输编码约束。

**场景六：内容平台·SSE 事件协议——端点没变，事件变了，老客户端不能崩**

- **业务现场**：1.5 想在流里加一个 `usage` 事件，把 token 用量实时回给客户端。老客户端只认 `open`/`message.delta`/`done`，事件分发是 `switch`，没有 default 容错。
- **痛点**：端点 URL、鉴权、请求参数一个没变，SDK 也照常编译——但老客户端收到未知事件时要么抛异常中断，要么把整条流判失败。这类事故在传统 REST 兼容矩阵里根本看不出来。
- **落点**：§1 的"端点 + 事件协议必须同版本演进" + §5.3 的事件字典。新增事件算向后兼容，但**必须公告且客户端必须忽略未知事件**；删除/改名事件是破坏性变更，必须新开版本。

```java
// test/test129/stream/SseEventProducer.java —— 场景六：SSE 事件流与事件字典（契约的独有部分）
package test.test129.stream;

import java.util.ArrayList;
import java.util.List;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;

/**
 * 一个会产出两种事件协议的 SSE 生产者：
 *   1.4：open → message.delta* → done
 *   1.5：open → message.delta* → usage → done（新增 usage 事件）
 *
 * 事件协议是 Agent API 契约里最容易"端点不变、偷偷改事件"的部分（§1）：
 * 端点 URL 一个字没动，消费方的 switch 却可能静默走进 default。
 * 所以事件字典（DICTIONARY）必须和端点一起版本化、一起公示。
 */
@Component
public class SseEventProducer {

    /** 事件字典的一行：哪个版本、什么事件、什么顺序、负载长什么样。 */
    public record EventSpec(String version, String event, String order, String payload) {
    }

    /** 对外公示的事件字典（生产里由 CI 从代码注解生成，并与 OpenAPI 的 x-sse-events 合并）。 */
    public static final List<EventSpec> DICTIONARY = List.of(
            new EventSpec("1.4", "open", "1", "conversation=<会话号>"),
            new EventSpec("1.4", "message.delta", "2..n", "增量文本片段"),
            new EventSpec("1.4", "done", "last", "finishReason=stop"),
            new EventSpec("1.5", "open", "1", "conversation=<会话号>"),
            new EventSpec("1.5", "message.delta", "2..n", "增量文本片段"),
            new EventSpec("1.5", "usage", "n+1（done 之前）", "promptTokens=<n>,completionTokens=<n>"),
            new EventSpec("1.5", "done", "last", "finishReason=stop"));

    /** 每个版本的事件顺序约束（OpenAPI 的 schema 语言表达不了，只能靠字典约定）。 */
    public static final String ORDER_14 = "open -> message.delta* -> done";
    public static final String ORDER_15 = "open -> message.delta* -> (usage)? -> done";

    /** 产出某个版本的完整事件流。 */
    public Flux<ServerSentEvent<String>> chat(String agentId, String version) {
        List<ServerSentEvent<String>> events = new ArrayList<>();
        events.add(event("open", "conversation=conv-" + agentId));
        events.add(event("message.delta", "你好"));
        events.add(event("message.delta", "，我是 " + version + " 版 Agent"));
        if ("1.5".equals(version)) {
            // 新增事件：对 1.4 客户端是"未知事件"，它必须能忽略——这正是场景六要验证的
            events.add(event("usage", "promptTokens=12,completionTokens=8"));
        }
        events.add(event("done", "finishReason=stop"));
        return Flux.fromIterable(events);
    }

    private ServerSentEvent<String> event(String name, String data) {
        return ServerSentEvent.<String>builder()
                .event(name)   // event: 行 = 消费方 switch 的分支键
                .data(data)    // data: 行 = 负载（真实项目里是 record 序列化出的 JSON）
                .build();
    }
}
```

```java
// test/test129/api/SseContractController.java —— 场景六：同一 SSE 端点的两个事件协议版本
package test.test129.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import test.test129.stream.SseEventProducer;

/**
 * 同一个 URL、同一个版本分派机制，产出两套事件序列：
 *   请求版本 1.4 → open / message.delta / done
 *   请求版本 1.5 → open / message.delta / usage / done
 *
 * 用 curl -N 看帧；用 client-simulation 端点看"严格的旧客户端"与"容错客户端"的差别。
 */
@RestController
@RequestMapping("/test129/stream")
public class SseContractController {

    /** 旧客户端认识的事件集合（1.4 契约）。 */
    private static final Set<String> CLIENT_KNOWS_V14 = Set.of("open", "message.delta", "done");

    private final SseEventProducer producer;

    public SseContractController(SseEventProducer producer) {
        this.producer = producer;
    }

    /** 1.4 事件协议。 */
    @GetMapping(value = "/chat", version = "1.4", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatV14(@RequestParam(defaultValue = "a1") String agentId) {
        return producer.chat(agentId, "1.4");
    }

    /** 1.5 事件协议（新增 usage 事件）。 */
    @GetMapping(value = "/chat", version = "1.5", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatV15(@RequestParam(defaultValue = "a1") String agentId) {
        return producer.chat(agentId, "1.5");
    }

    /** 客户端模拟的结果。 */
    public record ClientSimulation(String streamVersion, String clientKnownVersion, boolean strict,
                                   List<String> received, List<String> ignoredUnknown, String result) {
    }

    /**
     * 服务端扮演一个"只认 1.4 事件"的客户端，去消费 1.5 的流：
     *   strict=true  → 遇到 usage 视为契约违约（现实中表现为解析器抛异常/落 default 报错）
     *   strict=false → 忽略未知事件，流正常结束（这是发布的硬性客户端要求）
     */
    @GetMapping(value = "/client-simulation", version = "1.5")
    public Mono<ClientSimulation> simulate(@RequestParam(defaultValue = "false") boolean strict) {
        return producer.chat("a1", "1.5")
                .map(ServerSentEvent::event)
                .collectList()
                .map(names -> {
                    List<String> ignored = new ArrayList<>(names.stream()
                            .filter(name -> !CLIENT_KNOWS_V14.contains(name))
                            .toList());
                    String result;
                    if (!ignored.isEmpty() && strict) {
                        result = "CRASHED：严格客户端遇到未知事件 " + ignored.get(0) + "（等价于抛出解析异常）";
                    } else if (!ignored.isEmpty()) {
                        result = "OK：忽略 " + ignored.size() + " 个未知事件，流正常结束";
                    } else {
                        result = "OK：全部事件已知";
                    }
                    return new ClientSimulation("1.5", "1.4", strict, names, ignored, result);
                });
    }
}
```

事件协议要能对外协商，还需要把"有哪些事件、什么顺序"公示出去。OpenAPI 的 schema 表达不了这层，单独给一个字典出口：

```java
// test/test129/api/SseDocsController.java —— 场景六：SSE 事件字典对外公示
package test.test129.api;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import test.test129.stream.SseEventProducer;

/**
 * §5.3 的工程化补救：OpenAPI 表达不了"事件名 → 负载"的对应关系，
 * 就用一份独立的事件字典补上，并与端点同版本公示。
 *
 * 字典回答三个问题：这个版本有哪些事件、顺序约束是什么、每个事件的负载长什么样。
 * 消费方按它写分发器，发布方按它做兼容判定（新增走同版本、删除/改名走新 MAJOR）。
 */
@RestController
@RequestMapping("/test129/docs")
public class SseDocsController {

    /** 事件字典（含每个事件所属版本与顺序）。 */
    @GetMapping(value = "/sse-events", version = "1.4+")
    public Mono<List<SseEventProducer.EventSpec>> sseEvents() {
        return Mono.just(SseEventProducer.DICTIONARY);
    }

    /** 事件顺序约束单独给一个出口：schema 语言表达不了，只能以文本契约公示。 */
    public record SseOrder(String since14, String since15) {
    }

    @GetMapping(value = "/sse-order", version = "1.4+")
    public Mono<SseOrder> sseOrder() {
        return Mono.just(new SseOrder(SseEventProducer.ORDER_14, SseEventProducer.ORDER_15));
    }
}
```

```bash
# 1.4 事件流：open → delta×2 → done
curl -s -N -H "X-API-Version: 1.4" "http://localhost:$PORT/test129/stream/chat?agentId=a1"
event:open
data:conversation=conv-a1

event:message.delta
data:你好

event:message.delta
data:，我是 1.4 版 Agent

event:done
data:finishReason=stop

# 1.5 事件流：done 之前多一个 usage 事件
curl -s -N -H "X-API-Version: 1.5" "http://localhost:$PORT/test129/stream/chat?agentId=a1"
event:open
data:conversation=conv-a1

event:message.delta
data:你好

event:message.delta
data:，我是 1.5 版 Agent

event:usage
data:promptTokens=12,completionTokens=8

event:done
data:finishReason=stop

# 容错客户端：忽略未知事件，流正常结束
curl -s -H "X-API-Version: 1.5" "http://localhost:$PORT/test129/stream/client-simulation?strict=false"
{"streamVersion":"1.5","clientKnownVersion":"1.4","strict":false,"received":["open","message.delta","message.delta","usage","done"],"ignoredUnknown":["usage"],"result":"OK：忽略 1 个未知事件，流正常结束"}

# 严格客户端：遇到未知事件即当成契约违约
curl -s -H "X-API-Version: 1.5" "http://localhost:$PORT/test129/stream/client-simulation?strict=true"
{"streamVersion":"1.5","clientKnownVersion":"1.4","strict":true,"received":["open","message.delta","message.delta","usage","done"],"ignoredUnknown":["usage"],"result":"CRASHED：严格客户端遇到未知事件 usage（等价于抛出解析异常）"}
```

失败排查：若 `curl` 一直不返回，忘了加 `-N`（curl 会缓冲 SSE 流，看起来像卡住）；若你印象里 SSE 帧是 `event: open`（冒号后带空格），本 demo 实际输出是 `event:open`——Spring 的 `ServerSentEvent.format()` 在冒号后**不加空格**（本 demo 实跑原文即 `event:open`），消费端按字段名解析，不依赖空格。

这条场景把 §5.3 的补救落到了工程上：事件字典（`DICTIONARY`）与顺序约束（`ORDER_14`/`ORDER_15`）作为契约的一部分对外公示，`/test129/docs/sse-events` 可查。真正的兼容承诺是双向的——**发布方承诺"新增事件只增不删、顺序不变"，消费方承诺"忽略未知事件"**，缺任何一边，1.5 加一个 `usage` 就会制造事故。

```bash
# 事件字典：每个事件属于哪个版本、什么顺序、负载形态
curl -s -H "X-API-Version: 1.5" http://localhost:$PORT/test129/docs/sse-events
[{"version":"1.4","event":"open","order":"1","payload":"conversation=<会话号>"},{"version":"1.4","event":"message.delta","order":"2..n","payload":"增量文本片段"},{"version":"1.4","event":"done","order":"last","payload":"finishReason=stop"},{"version":"1.5","event":"open","order":"1","payload":"conversation=<会话号>"},{"version":"1.5","event":"message.delta","order":"2..n","payload":"增量文本片段"},{"version":"1.5","event":"usage","order":"n+1（done 之前）","payload":"promptTokens=<n>,completionTokens=<n>"},{"version":"1.5","event":"done","order":"last","payload":"finishReason=stop"}]

# 顺序约束：schema 表达不了，只能以文本契约公示
curl -s -H "X-API-Version: 1.5" http://localhost:$PORT/test129/docs/sse-order
{"since14":"open -> message.delta* -> done","since15":"open -> message.delta* -> (usage)? -> done"}
```

### 8.3 六个场景用到的机制索引

| 场景 | 验证的性质 | 主要代码件 | curl 出口 |
|---|---|---|---|
| 双版本三载体 | 版本解析 + 强制校验 + 形状分派 | `ApiVersionConfig` / `AgentProfileController` / `AgentPathVersionController` | `GET /test129/agents/{id}/profile`、`/test129/pv/{version}/...` |
| 弃用通告 | Deprecation / Sunset / Link 自动下发 | `ApiVersionConfig`（处理器）/ `VersionLifecycle` / `DocsController` | `GET /test129/agents/{id}/profile`（`-D -`）、`/test129/docs/lifecycle` |
| 日落 410 | REMOVED 语义 + 与 400 的边界 | `RetiredVersionFilter` | 任意路由带 `X-API-Version: 1.3` 或 `/pv/1.3/` |
| 契约门禁 | 兼容矩阵可执行化 + 阻断条件 | `ChangeClassifier` / `ContractGate` / `ContractGateController` | `POST /test129/governance/contract-gate` |
| 开放平台 | 同步配额 + 异步计量 + 版本上下文 | `ApiKeyRegistry` / `QuotaGate` / `MeteringService` / `OpenPlatformController` | `GET /test129/open/chat`、`/billing` |
| SSE 事件协议 | 事件新增的兼容面 + 客户端容错 | `SseEventProducer` / `SseContractController` / `SseDocsController` | `GET /test129/stream/chat`、`/client-simulation`、`/docs/sse-events` |

六个场景合起来只证明一件事：**API 版本治理的能力不在"能不能加个 /v2"，而在三件事——旧请求能不能被正确识别并给对信号（场景一/二/三）、破坏性变更能不能在合并前被拦下（场景四）、开放出去的每个版本能不能被计量与追责（场景五/六）**。版本号只是表象，背后是"契约一旦承诺就必须可观测、可通知、可退出"。

**合上书自问**：如果明天你要给一个已在线上跑了两年的 Agent API 加"新增必填字段"，按照本节，发布前必须同时具备哪三样东西？（提示：新 MAJOR 的共存计划、带版本的计量与旧版本流量归零证据、给客户的弃用与日落两个日期。）

## 9. 适用场景

- **适用场景**：
  - Agent 平台的 API 即将被第三方消费者集成（开放平台、多租户 SaaS 输出、被并购系统的接口整合）；
  - 已有多个版本并行运行，需要正式的弃用政策、通知期承诺与 Sunset 排期；
  - 消费者会基于你的 OpenAPI 文件生成多语言 SDK（契约即交付物）；
  - SSE 流式端点是核心契约，需要把事件协议纳入版本化治理；
  - API Key 的发放/吊销/配额需要作为产品能力对消费者自助开放。
- **不适用场景**：
  - 纯内部服务、唯一消费者是自己的前端——版本谓词与弃用协议头是纯开销，用代码评审纪律即可；
  - 接口仍在探索期、周周改形态——此时硬上版本化等于给流沙打地基，先让契约稳定下来；
  - 只需要管理 Prompt/模型的行为漂移而不动接口形状——那是 [教程 11-企业级架构主干/10-灰度发布与版本管理] 的完整领地，不要用接口版本化来兜行为问题；
  - 第三方依赖（Spring AI/MCP SDK）的升级治理——直接看 [教程 11-企业级架构主干/21-依赖与版本升级治理]。

## 10. 本章总结

- Agent 系统的"版本"分三层：**代码版本、内容版本、接口契约版本**。本篇治理最外层的接口契约，与 [教程 11-企业级架构主干/10-灰度发布与版本管理]（内容版本）、[教程 11-企业级架构主干/15-部署与运维]（代码版本）三层嵌套、各管一段。
- 版本传递三方案中，**对外开放首选 URL 路径**（网关/缓存/调试全友好），对内平台可用 Header；共存期有"网关路由式独立部署"与"应用内双 handler"两条路线，按团队规模与大版本跨度选择。
- Spring Framework 7.0 提供原生 API 版本化：Boot 属性 `spring.webflux.apiversion.*` 一行启用；`@RequestMapping(version=)` 声明式分派；`ApiVersionConfigurer` 编程式全量定制；函数式路由用 `RequestPredicates.version("1.5+")` 做 baseline 匹配。版本对象 `SemanticApiVersionParser.Version` 按语义比较，注入 handler 可做运行时分支。
- 弃用政策的核心是把状态机（ACTIVE→DEPRECATED→SUNSET→REMOVED）的每次迁移都落到**协议信号**上：`StandardApiVersionDeprecationHandler` 原生下发 `Deprecation`/`Sunset`（RFC 8594）与 `Link` 头；通知期按客户分层倒推，共存期长度是商业决策、技术只回答成本。弃用时钟用 `max(合同通知期, 迁移能力) + 缓冲` 倒排（§4.5），下线用活跃调用方/请求占比/错误率/410 量四个指标判定；破坏性变更按 §5.4 的兼容矩阵判定，并用契约快照 diff + 运行时契约测试做门禁。
- SSE 事件协议是 Agent API 契约的独有部分，OpenAPI 表达存在缺口，用 `x-sse-events` 扩展 + 事件字典补救，并纳入与端点同级的版本化约束。
- 产品化开放面的三个架构要点：配额同步前置、计量异步后置、版本上下文进入计量事件；Key 管接口自身也要版本化。完整工程实现见 [项目 05-对话机器人平台/05-工具服务化两级开放] 与 [项目 05-对话机器人平台/04-运维平台]（配额/审计侧）。

### 合上书自测

1. 三层版本（代码 / 内容 / 接口契约）各自的治理载体与手段是什么？"端点不变、偷偷改事件"为什么被明令禁止，它破坏的是哪一层的承诺？
2. 版本传递三方案按消费者结构怎么选？对外开放首选 URL 路径的三条理由分别是什么？
3. `RequestPredicates.version("1.5+")` 的三条实证语义（无版本请求直接通过、baseline 的比较方向、未配置 strategy 抛什么异常）各意味着什么工程约束？"强制带版本"的职责在哪个配置上？
4. `Deprecation` 与 `Sunset` 两个响应头分别由什么机制下发、出现在哪个请求路径上？版本进入 REMOVED 时，为什么只删 handler 不够，还必须动 `addSupportedVersions`？
5. SSE 事件协议为什么必须与端点绑定在同一个版本号下演进？"新增事件"与"删除/改名事件"在兼容性口径上差在哪，各要求发布方做什么？
6. 弃用时钟为什么用 `max(合同通知期, 工程迁移时间)` 而不是把两者相加？兼容矩阵里哪些变更属于"形状兼容但行为破坏"，为什么不能只靠"加字段"解决？

## 11. 交叉引用

- 上游：[10-灰度发布与版本管理](10-灰度发布与版本管理.md)——内容版本治理与流量切分，本篇的姊妹篇与多处划界对象；[08-成本治理与Token计量](08-成本治理与Token计量.md)——对内成本归因（本篇计量出口的上游）；[12-安全与权限控制](12-安全与权限控制.md)——API Key 鉴权机制。
- 下游：[项目 05-对话机器人平台/05-工具服务化两级开放]——开放面工程实现；[教程 11-企业级架构主干/21-依赖与版本升级治理]——消费侧（SDK 代际升级），与本篇供给侧互为镜像。
- 规范来源：[RFC 8594 — The Sunset HTTP Header Field](https://www.rfc-editor.org/rfc/rfc8594)；[draft-ietf-httpapi-deprecation-header](https://datatracker.ietf.org/doc/draft-ietf-httpapi-deprecation-header/)（使用时锁定公示格式版本）。
- API 实证基线：本文 Spring Framework 7.0.8 全部签名基于本地 Maven 仓库 javap 实证，沉淀口径同 [教程 23-SpringAI2-API基准]。

**返回阅读路径**：上一篇 [教程 11-企业级架构主干/19-高可用与灾备设计]；下一篇 [教程 11-企业级架构主干/21-依赖与版本升级治理]（供给侧版本治理与本篇消费侧契约治理互为镜像）。

## 变更史

**变更史**：2026-11-14 新增「企业级应用场景」节（新 §8，原 §8/§9/§10 顺移为 §9/§10/§11）：14 行行业速查表 + 六场景 demo（test129 Boot WebFlux 工程，零 LLM——场景一 版本三载体与强制校验 / 场景二 弃用通告头与版本日历 / 场景三 日落 410 闸门 / 场景四 契约兼容门禁 / 场景五 配额计量与版本上下文 / 场景六 SSE 事件协议版本化；全部 /tmp 实跑取证）。铁律 0 实证（本地 spring-web/spring-webflux 7.0.8 javap + 字节码 + 实跑）：`@RequestMapping.version()` 为单个 `String`（非数组，baseline 写 `"1.4+"`）；`MissingApiVersionException` 与 `InvalidApiVersionException` 均映射 400，message 分别 `API version is required.` / `Invalid API version: '9.9.0'.`；请求版本有效但端点无该版本实测 **404**（非 406）；`ApiVersionMethodArgumentResolver` 仅支持 `SemanticApiVersionParser.Version` 与 `Optional<Version>`；`Deprecation` 头格式 `@<epochSecond>`；`Sunset` 由 `DateTimeFormatter.RFC_1123_DATE_TIME` 渲染（日字段不补零，与 RFC 8594 的 IMF-fixdate 在个位数日期上字节不同）；`Link` 默认 `type="text/html"`；`Version.toString()` 固定三段（`1.4` → `1.4.0`）；`required=true` 对全部 mapping 生效（文档端点也需带版本）。本篇既有章节本轮零内容改动，无顺带修正项。
