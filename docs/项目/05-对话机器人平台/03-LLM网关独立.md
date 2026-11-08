# 项目 05：用户自定义机器人平台 — 03-LLM 网关独立：模型唯一出口

> **定位**：本篇解决开场第三条痛点——"共用一张 Key 直连供应商，账单糊涂账"。所有对话从"platform 直连 DeepSeek"改为"过一道 **gateway 包**"：机器人记录上的 `model` 字段从摆设变成**路由依据**（v2 痛点①就地兑现），供应商真 Key 收进网关一处，每次调用按机器人×模型记账。读完你将拥有 v3：**模型出口收口了，但账只有流水没有册子**——模型注册表与配额是 04 篇运维平台的活。
>
> 读者画像：已跑通 v2（机器人资产化）。前置阅读：02 篇 §1.4 图③（本篇改造的正是出网那一段）。
>
> 「遇到阻塞？→ [教程 11-企业级架构主干/01-微服务拆分与Agent部署 §LLM 网关]、[教程 11-企业级架构主干/08-成本治理与Token计量 §Token 计量]」

## 1. 需求与上一版痛点（四问）

| 四问 | v3 的回答 |
|------|----------|
| 新增了什么需求 | 开场第三条：**账要能记**——谁的机器人、用的什么模型、调了几次；顺带 v2 痛点①：`model` 字段要生效 |
| 影响了哪些模块 | 新增 `gateway` 包（controller/service/route/metrics/error 五目录）；platform 只改两处（yaml 的 base-url + ChatService 挂归因头）——**业务代码零逻辑变更** |
| 架构如何演进 | 模型出口从"散点直连"收口为"唯一网关"：全平台只有 gateway 拿着真 Key |
| 上一版的痛点 | v2：模型直连无计量、`model` 字段存而不生效、Key 配置散在业务侧 |

**核心转念：网关同院，调用异门。** 直觉说：网关和业务侧同住一个进程，方法调用一步到位，何必绕一圈 HTTP 自环、平白多一跳 loopback？直觉在这翻车，是因为它只算今天的延迟账：方法调用一旦成立，路由、改写、计量的每一段代码都会长成"只有同进程才成立"的形状，将来搬网关时全要返工；而自环 HTTP 从第一行代码起就是拆分后的真实形态——搬出去那天，Java 一行不动，换个地址就完事。

**同进程自环的原理**（本篇学习态的关键机制）：OpenAI 兼容协议的本质是"HTTP + 特定 JSON 结构"，`spring-ai-starter-model-openai` 只关心 base-url 指向谁，不关心对端是远端进程还是本进程。**路径怎么拼（本地 jar 实证）**：2.0.0 已改用官方 OpenAI Java SDK，chat 请求路径是 SDK 内硬编码的相对段 `chat/completions`，直接拼在 base-url 后（无可配置路径属性）——所以网关端点是 `/demo05/gateway/chat/completions`（**无 /v1**），前缀全由 base-url 承载。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}"}}%%
flowchart LR
    subgraph BEFORE["v2：直连（账混一张 Key）"]
        P1["platform·ChatService"] -->|"真 Key 在业务侧 yaml"| L0["DeepSeek"]
    end
    subgraph AFTER["v3：过网关（唯一出口）"]
        P2["platform·ChatService<br/>带 X-Robot-Id 归因头"] -->|"假 Key + 自环 base-url"| GW["gateway<br/>路由 · 改写 · 记账"]
        GW -->|"改写 model + 真 Key 出网"| L1["DeepSeek"]
    end
    BEFORE ==>|"本篇要建的那道闸"| AFTER
    style BEFORE fill:#f5e8e8
    style AFTER fill:#e8f5e9
```

**v3 的边界（做什么/不做什么）**：本篇网关做**路由、改写、转发、计量**四件事；不做**配额与启停**（04 篇运维平台）、不做**健康降级与容灾**（08 篇）、不做**对外鉴权**——学习态网关端点只接受本进程自环（**§4 生产态升级小节**讲服务间认证的选项与证书语义）。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

**图 ① 接口时序图**：

```mermaid
sequenceDiagram
    autonumber
    actor U as 访问者
    participant CS as ChatService（platform）
    participant GW as LlmGatewayController→Service（gateway）
    participant MR as ModelResolver
    participant UM as UsageMeter
    participant L as DeepSeek

    U->>CS: POST /demo05/chat
    CS->>GW: 自环 POST /demo05/gateway/chat/completions<br/>（X-Robot-Id + model 声明）
    GW->>MR: resolve(model 声明) → Route
    MR-->>GW: 上游 endpoint + 真实模型名
    GW->>GW: rewriteModel(body) + 装真 Key
    GW->>L: POST {endpoint}/chat/completions（SSE）
    L-->>UM: 透传流（尾帧带 usage）
    UM-->>GW: 记账 llm.gateway.requests{robot,model}
    GW-->>CS: SSE 帧原样回流
    CS-->>U: 逐帧吐字
```

**图 ② 数据流转因果图**：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    CS["✍ ChatService（改造两行）<br/>options：model=robot.model + X-Robot-Id 头"]
    GW1["✍ LlmGatewayController<br/>chat(/chat/completions) → Mono⟨ResponseEntity⟨Flux⟨DataBuffer⟩⟩⟩"]
    GWS["✍ LlmGatewayService<br/>proxy(authorization, body, robotId)"]
    MR["✍ ModelResolver<br/>resolve(声明模型) → Route"]
    RTE["🟪 Route record<br/>(chatUrl, upstreamModel)"]
    UM["✍ UsageMeter<br/>wrap(透传流, ctx) → Flux⟨DataBuffer⟩"]
    CTX["🟪 GatewayContext<br/>(robotId, declaredModel, upstreamModel)"]
    ACT["🔌 actuator<br/>/actuator/metrics/llm.gateway.requests"]
    L["⚙ DeepSeek<br/>POST {endpoint}/chat/completions"]
    ENDD(["终点 · actuator 指标<br/>llm.gateway.requests{robot=preset-travel,model=deepseek-chat} +1"])

    CS -->|"自环 POST + 归因头"| GW1
    GW1 -->|"Mono⟨String⟩ body + robotId"| GWS
    GWS -->|"声明模型"| MR
    MR -.->|"查静态路由表"| RTE
    GWS <-->|"去 ⟶ 改写后的 body + 真 Key<br/>回 ⟵ SSE 字节流"| L
    GWS -->|"上游流交包装"| UM
    UM -.->|"归因标签来源"| CTX
    UM -->|"包好的透传流"| GWS
    GWS -->|"Mono⟨ResponseEntity⟨Flux⟨DataBuffer⟩⟩⟩"| GW1
    GWS -.->|"计数落点"| ACT
    MR ~~~ UM
    RTE ~~~ CTX
    ACT --> ENDD
```

**图 ③ 单次请求全流程数据图**（拿预置旅游助手的一次对话走全程；上段装配期一次性、下段运行期每轮一次）：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性）"]
        A1["⚙ 自动配置<br/>按 yaml 建 OpenAiChatModel<br/>base-url = localhost:8081/demo05/gateway（自环）"]
        A2["✍ RobotStore<br/>preset-travel.model = deepseek-chat"]
    end
    CUR(["起点 · 终端<br/>curl -N -X POST localhost:8081/demo05/chat<br/>-d '{“robotId”:“preset-travel”,“sessionId”:“s1”,“message”:“你好”}'"])
    C1["① ✍ ChatService<br/>robot=preset-travel → options<br/>model=deepseek-chat + X-Robot-Id: preset-travel"]
    C2["② ⚙ OpenAI SDK<br/>拼 OpenAI 兼容 JSON<br/>POST localhost:8081/demo05/gateway/chat/completions"]
    C3["③ ✍ LlmGatewayService<br/>proxy：ModelResolver.resolve('deepseek-chat')<br/>→ Route(chatUrl=api.deepseek.com/v1/chat/completions, upstreamModel=deepseek-chat)"]
    C4["④ ✍ 改写出网<br/>rewriteModel(body) · 真真 Key 入 Authorization<br/>POST 上游 → Flux⟨DataBuffer⟩"]
    C5["⑤ ✍ UsageMeter.wrap<br/>窥探尾帧 usage{prompt_tokens,completion_tokens}<br/>Counter +1{robot=preset-travel, model=deepseek-chat}"]
    C6["⑥ ✍ 原样回流<br/>ResponseEntity(TEXT_EVENT_STREAM, body)"]
    ENDD(["终点 · 终端 + 指标<br/>data:{…delta…} 逐帧 / curl 结束后查 actuator：<br/>llm.gateway.requests 总数 +1"])

    CUR --> C1
    A1 -.->|"自环 base-url 决定请求打给自己"| C2
    A2 -->|"robot.model 提供声明"| C1
    C1 --> C2
    C2 --> C3
    C3 --> C4
    C4 --> C5
    C5 --> C6
    C6 --> ENDD

    style ASM fill:#eef3e8
    style CUR fill:#f5f5f5
    style C1 fill:#e8f5e9
    style C3 fill:#e8f5e9
    style C4 fill:#e8f5e9
    style C5 fill:#e8f5e9
    style C6 fill:#e8f5e9
    style A1 fill:#e3f2fd
    style A2 fill:#ede7f6
    style ENDD fill:#f5f5f5
```

## 2. 动手前：基线确认

v3 新增一个依赖（actuator——计量要先"看得见"，这是验证三出口之一）：**需在 pom.xml 中添加**：

```xml
<!-- ★ 新增依赖：actuator——/actuator/metrics 是网关计量的可观察出口 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：actuator 就位 + 网关配置段

**三问**：① 这步是干什么的——把"记账"的查询出口和网关自己的配置段立起来；② 为什么此刻需要——先有"看得见"的出口，后面每步的验证才有落点；③ 为什么这么写——网关的上游配置用独立前缀 `demo05.gateway.*` 而不是复用 `spring.ai.openai.*`：因为业务侧那个段马上要改成"指向网关"的假配置——**两段配置从此代表两个角色**（业务侧的假 Key 出不了内网，网关段的真 Key 是全平台唯一）。

`src/main/resources/application-demo05.yaml` **整文件替换为**：

```yaml
server:
  port: 8081

spring:
  application:
    name: demo05
  ai:
    openai:
      api-key: dummy-not-used    # ★ 本步修改：原为 ${DEEPSEEK_API_KEY}——业务侧不再拿真 Key（出不了内网的假钥匙）
      base-url: http://localhost:8081/demo05/gateway   # ★ 本步修改：原为 https://api.deepseek.com——自环！打到自己网关（步骤 5 才生效，先写上）
      chat:
        model: deepseek-chat        # ★ 本步修改：2.0 起参数扁平直挂 chat 下（旧 chat.options.* 层级已弃用）——机器人记录上的 model 会按请求覆盖它
        temperature: 0.7            # ★ 本步修改：随扁平化上移一层
  # ★ 本步新增：actuator 暴露——计量出口
  management:
    endpoints:
      web:
        exposure:
          include: health,metrics

# ★ 本步新增：网关自有配置段——真 Key 全平台唯一住处
demo05:
  gateway:
    upstream:
      base-url: https://api.deepseek.com
      api-key: ${DEEPSEEK_API_KEY}    # 真 Key 只在这里出现
```

**✅ 立即验证**（重启后）：

```bash
curl -s localhost:8081/actuator/health
# 预期输出：
# {"status":"UP","components":{…}}
```

失败排查：404 → pom 里 actuator 依赖没加/yaml 的 `management` 段缩进错（`management` 在 `spring:` 之外，顶层）。

### 步骤 2：最小透传网关（先让字节流过去）

**三问**：① 透传是干什么的——请求原样进出，先证通"管道"；② 为什么先做透传——路由/改写/计量全是叠加在管道上的装饰，管道不通装饰无从挂起；③ 为什么这么写——流式透传返回 `Mono<ResponseEntity<Flux<DataBuffer>>>`：**SSE 帧不解析、不重组、原样直推**，首 token 延迟不受网关影响；请求体收 `Mono<String>` 而不是 String——不阻塞等完整报文，声明式把它编进转发链（EventLoop 线程绝不等待 IO）。

`demo/demo05/gateway/controller/LlmGatewayController.java`（新建；绿地类）：

```java
package demo.demo05.gateway.controller;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import demo.demo05.gateway.service.LlmGatewayService;

/**
 * 网关端点：OpenAI 客户端 SDK 在 base-url 后拼相对段 chat/completions 访问到这里
 * （2.0.0 SDK 硬编码相对段、无 /v1——路径前缀全由 base-url 承载）。
 */
@RestController
@RequestMapping("/demo05/gateway")
public class LlmGatewayController {

    private final LlmGatewayService gateway;

    public LlmGatewayController(LlmGatewayService gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            // required=false：缺头先放进来——归因缺失的裁决权在 service（单一裁决点），
            // controller 不提前拦截，计量才能记到"无归因调用"
            @RequestHeader(value = "X-Robot-Id", required = false) String robotId,
            // Mono<String> 收体：不阻塞等完整报文，编进转发链按需取
            @RequestBody Mono<String> body) {
        // 薄壳纪律：路由/改写/转发/计量全在 service，这里只搬运
        return gateway.proxy(robotId, body);
    }
}
```

`demo/demo05/gateway/service/LlmGatewayService.java`（新建；绿地类；步骤 2 骨架——路由/改写/计量随后长出）：

```java
package demo.demo05.gateway.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 网关核心业务（WebFlux，全链路非阻塞）。
 * 步骤 2 只做透传：路由（步3）/改写（步4）/归因计量（步5/6）随后逐个长出。
 */
@Service
public class LlmGatewayService {

    /** 学习态固定上游（本步）；步骤 3 由 ModelResolver 接管后删除。 */
    private static final String UPSTREAM_CHAT = "https://api.deepseek.com/v1/chat/completions";

    // ★ 本步新增：真 Key 从网关自有配置段注入——全平台唯一住处
    @Value("${demo05.gateway.upstream.api-key}")
    private String upstreamApiKey;

    private final WebClient webClient;

    public LlmGatewayService(WebClient.Builder webClientBuilder) {
        this.webClient = webClientBuilder.build();
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String robotId, Mono<String> body) {
        // flatMap 而不是 block：请求体到达才触发转发——EventLoop 线程绝不等待 IO
        return body.flatMap(requestBody -> {
            Flux<DataBuffer> upstream = webClient.post()
                    .uri(UPSTREAM_CHAT)
                    .headers(h -> h.set("Authorization", "Bearer " + upstreamApiKey)) // ★ 本步新增：装网关持有的真 Key
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToFlux(DataBuffer.class);   // SSE 透传拿原始字节流（不解析不重组）
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(upstream));
        });
    }
}
```

**✅ 立即验证**（业务侧此时仍走旧配置？不——步骤 1 已把 base-url 改指网关。所以本步验证直接打业务端点，一箭双雕证自环）：

```bash
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"preset-general","sessionId":"s-gw","message":"你好"}'
# 预期输出：与 v2 逐帧形态一致（SSE 三段帧）——但这次报文绕了一道本进程网关再出网
# data:{"id":"…","type":"assistant","data":"你好"} … data:{"id":"…","type":"notify","data":"##END##"}
```

失败排查：卡住无输出 → 业务侧 base-url 没指向 `/demo05/gateway`（SDK 会拼 `chat/completions` 相对段，**别在 base-url 末尾多写 /chat/completions**）；502 → 上游 Key/网络（网关段的 `demo05.gateway.upstream.api-key`）；循环自环（请求无限递归）→ 网关的 WebClient 上游写成了 `localhost:8081`。

### 步骤 3：ModelResolver——机器人声明落地为路由

**三问**：① 路由是干什么的——把机器人记录上的 `model` 声明翻译成"发给哪家供应商的哪个模型"；② 为什么此刻需要——`model` 字段存而不生效是 v2 痛点①，收口之后才有"落地"的挂点；③ 为什么这么写——路由表是**静态 Map**（学习态）：`deepseek-chat → DeepSeek 供应商`。"平台能用哪些模型"的册子归运维平台（04 篇），届时静态 Map 换成查册子——**resolver 是册子上岗前的占位工，方法签名不变**。未知模型拒绝（GatewayError 400）而不是兜底默认——错误模型静默走默认会把账记错。

`demo/demo05/gateway/error/GatewayError.java`（新建；绿地类；公共目录 `error/`——错误响应属网关全域）：

```java
package demo.demo05.gateway.error;

/** 网关错误响应体：状态码 + 原因。跨路由/计量/转发全域共用，故住公共目录 error/。 */
public record GatewayError(int status, String reason) {
}
```

`demo/demo05/gateway/route/ModelResolver.java`（新建；绿地类；语义域 `route/`）：

```java
package demo.demo05.gateway.route;

import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * 模型路由：把"机器人声明的模型"翻译成"上游落地"。
 * 学习态静态表——04 篇换成查运维平台的模型注册表（方法签名不变，换表不换门面）。
 */
@Component
public class ModelResolver {

    /** 一条落地路由：发给谁（chatUrl）+ 上游真实模型名（upstreamModel）。 */
    public record Route(String chatUrl, String upstreamModel) {
    }

    // 声明名 → 落地：声明是机器人记录上的 model（对外稳定），落地可随供应商迁移而变
    private static final Map<String, Route> ROUTES = Map.of(
            "deepseek-chat", new Route("https://api.deepseek.com/v1/chat/completions", "deepseek-chat"));

    public Optional<Route> resolve(String declaredModel) {
        return Optional.ofNullable(ROUTES.get(declaredModel));
    }
}
```

`demo/demo05/gateway/service/LlmGatewayService.java` **整类替换为**（接路由 + 拒未知模型）：

```java
package demo.demo05.gateway.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import demo.demo05.gateway.error.GatewayError;
import demo.demo05.gateway.route.ModelResolver;

/** 网关核心业务（WebFlux，全链路非阻塞）。 */
@Service
public class LlmGatewayService {

    // ★ 本步删除：UPSTREAM_CHAT 常量——上游地址由 ModelResolver 按声明给出
    @Value("${demo05.gateway.upstream.api-key}")
    private String upstreamApiKey;

    private final WebClient webClient;
    // ★ 本步新增：路由依赖
    private final ModelResolver modelResolver;

    // ★ 本步修改：构造器追加第 2 参 modelResolver（步骤 2 只有 webClientBuilder 一参）
    public LlmGatewayService(WebClient.Builder webClientBuilder, ModelResolver modelResolver) {
        this.webClient = webClientBuilder.build();
        this.modelResolver = modelResolver;
    }

    // ★ 本步修改：方法签名追加第 3 参 declaredModel（请求体里的 model 字段，步骤 4 从 body 提取）
    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String robotId, Mono<String> body,
                                                        String declaredModel) {
        return Mono.defer(() ->
                modelResolver.resolve(declaredModel)
                        // 未知模型拒绝而非兜底：静默走默认会把账记到错的模型头上
                        .map(route -> this.forward(route, body))
                        .orElseGet(() -> Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(Flux.just(new GatewayError(400,
                                        "模型未注册: " + declaredModel).toString())
                                        .map(s -> org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance
                                                .wrap(s.getBytes()))))));
    }

    // ★ 本步新增：转发抽成私有方法（路由命中后执行）——骨架期的内联 WebClient 链搬进来并装上 route
    private Mono<ResponseEntity<Flux<DataBuffer>>> forward(ModelResolver.Route route, Mono<String> body) {
        return body.flatMap(requestBody -> {
            Flux<DataBuffer> upstream = webClient.post()
                    // ★ 本步修改：原为固定 UPSTREAM_CHAT——改为路由给出的落地地址
                    .uri(route.chatUrl())
                    .headers(h -> h.set("Authorization", "Bearer " + upstreamApiKey))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToFlux(DataBuffer.class);
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(upstream));
        });
    }
}
```

> 注意上面 400 分支的写法有点绕——那是有意的：`orElseGet` 保持整个方法的 `Mono` 形态统一（不提前 subscribe）。步骤 4 改写重构时这段会被顺势简化，先不追求漂亮。

**✅ 立即验证**（打一个未注册模型，看网关的门禁）：

```bash
curl -s -N -X POST localhost:8081/demo05/gateway/chat/completions \
  -H 'Content-Type: application/json' -H 'X-Robot-Id: r-test' \
  -d '{"model":"gpt-99","messages":[{"role":"user","content":"hi"}],"stream":true}'
# 预期输出：400 + {"status":400,"reason":"模型未注册: gpt-99"}
```

失败排查：`model()` 编译不过 → `OpenAiChatOptions.builder()` 链上方法名核对（`model`/`customHeaders` 均为 2.0.0 实证存在）；正常模型也 400 → 路由表键与请求体 `model` 字段值不完全一致（多余空格）。

### 步骤 4：改写转发（rewriteModel——声明名换落地名）

**三问**：① 改写是干什么的——请求体里的 `model` 字段从"平台声明名"换成"上游真实模型名"；② 为什么需要——声明与落地解耦（ADR-003）：将来同一声明迁到别的供应商，机器人记录一字不改；③ 为什么这么写——body 是原始 JSON 字符串（透传形态），改写用 Jackson `readTree` 改一个字段再 `writeValueAsString`——**手写 JSON 字符串是禁区，Jackson 树改写是正道**；SSE 响应里的 `model` 字段是上游回的落地名，不改（改了反而误导排查）。

`demo/demo05/gateway/service/LlmGatewayService.java` 的 `forward` 方法**整方法替换为**（加改写；类内追加 `rewriteModel` 私有方法）：

```java
    // ★ 本步修改：forward 增加改写环节——body 进上游前先换 model 字段
    private Mono<ResponseEntity<Flux<DataBuffer>>> forward(ModelResolver.Route route, Mono<String> body) {
        return body.map(requestBody -> rewriteModel(requestBody, route.upstreamModel()))
                .flatMap(rewritten -> {
                    Flux<DataBuffer> upstream = webClient.post()
                            .uri(route.chatUrl())
                            .headers(h -> h.set("Authorization", "Bearer " + upstreamApiKey))
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(rewritten)
                            .retrieve()
                            .bodyToFlux(DataBuffer.class);
                    return Mono.just(ResponseEntity.ok()
                            .contentType(MediaType.TEXT_EVENT_STREAM)
                            .body(upstream));
                });
    }

    // ★ 本步新增：改写 body 的 model 字段（声明名 → 落地名）
    // 用 Jackson 树改写：禁止手写 JSON 字符串拼接（体系铁律）——坏 body 抛异常由 flatMap 的错误通道走 500，
    // 正常业务里这是"调用方发的不是 OpenAI 兼容体"，值得炸出来而不是吞掉
    private String rewriteModel(String requestBody, String upstreamModel) {
        try {
            com.fasterxml.jackson.databind.JsonNode tree =
                    objectMapper.readTree(requestBody);
            ((com.fasterxml.jackson.databind.node.ObjectNode) tree).put("model", upstreamModel);
            return objectMapper.writeValueAsString(tree);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("请求体不是合法 JSON", e);
        }
    }
```

同步在类内**追加字段与构造参数**（★ 本步新增：`private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;`，构造器追加第 3 参并赋值——Jackson 由 Boot 自动配置提供）。

**✅ 立即验证**：本步与步骤 3 同链路，验证合并到步骤 5 的全链冒烟（透传管道上"改写"肉眼不可见——落地名与声明名当前同值，07 篇分档路由时差异才会显形；此步验证以"对话仍通 + 无 500"为准）。

### 步骤 5：业务侧改道——自环接通 + 归因头

**三问**：① 业务侧要改什么——两行：每轮对话的 `options` 挂上机器人声明的 model + `X-Robot-Id` 归因头；② 为什么此刻需要——网关已就位，业务侧不改道它就是摆设；③ 为什么这么写——归因头用 `OpenAiChatOptions.customHeaders(...)`（2.0.0 实证存在，框架把它附到出站请求头）：**robotId 不进请求体**——它是平台归因元数据，不是对话内容，进 body 会污染发给模型的消息；`model` 用 `.model(robot.model())` 按请求覆盖 yaml 默认——**机器人的 model 字段从此生效**。

`demo/demo05/platform/service/ChatService.java` 的 `chat` 方法内 `client.prompt()` 链**整方法替换为**（其余不变）：

```java
    public Flux<ServerSentEvent<AgentEvent>> chat(ChatReq req) {
        Robot robot = robotStore.findById(req.robotId()).orElse(null);
        if (robot == null) {
            NotifyAgentEvent miss = new NotifyAgentEvent(IdUtils.createId(),
                    TypeContent.notify.name(), "机器人不存在或已删除: " + req.robotId());
            return Flux.just(miss).map(e ->
                    ServerSentEvent.<AgentEvent>builder().data(e).build());
        }

        UserAgentEvent echo = new UserAgentEvent(
                IdUtils.createId(), TypeContent.user.name(), req.message());

        List<ToolCallback> callbacks = toolProvider.getToolCallbacks();
        Flux<AgentEvent> reply = client.prompt()
                // ★ 本步新增：options——按请求覆盖模型声明 + 挂归因头（2.0.0 的 options 收 builder 不收成品）
                .options(OpenAiChatOptions.builder()
                        // 机器人记录上的 model 字段第一次真正生效（v2 它只是存着）
                        .model(robot.model())
                        // customHeaders 会被框架附到出站 HTTP 请求头——网关靠它记账到台
                        .customHeaders(java.util.Map.of("X-Robot-Id", req.robotId())))
                .advisors(advisor -> advisor
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID,
                                req.robotId() + ":" + req.sessionId()))
                .system(robot.prompt())
                .tools(callbacks.stream()
                        .filter(cb -> robot.tools().contains(cb.getToolDefinition().name()))
                        .toList())
                .user(req.message())
                .stream()
                .content()
                .map(token -> (AgentEvent) new AssistantAgentEvent(
                        IdUtils.createId(), TypeContent.assistant.name(), token));

        NotifyAgentEvent end = new NotifyAgentEvent(
                IdUtils.createId(), TypeContent.notify.name(), KeyContent.getEnd());

        return Flux.concat(Flux.just(echo), reply, Flux.just(end))
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
```

同步补 import（★ 本步新增）：`import org.springframework.ai.openai.OpenAiChatOptions;`

网关侧同步收归因头——`demo/demo05/gateway/service/LlmGatewayService.java` 的 `proxy` 签名已是 `(robotId, body, declaredModel)`，Controller 侧补传（★ 修改 `LlmGatewayController.chat` 的转发行为）：

```java
    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            @RequestHeader(value = "X-Robot-Id", required = false) String robotId,
            @RequestBody Mono<String> body) {
        // declaredModel 本步暂传 null——步骤 6 从 body 提取后接入（先把归因头通到 service）
        return gateway.proxy(robotId, body, null);
    }
```

**✅ 立即验证**（全链自环冒烟）：

```bash
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"preset-travel","sessionId":"s-loop","message":"你好"}'
# 预期输出：旅游助手口吻逐帧回复（与 v2 无异）——但这一次报文走了
# 业务侧(假Key) → 自环网关(路由+改写+真Key) → 上游 的完整旅程
```

失败排查：业务侧 401 → 业务侧假 Key 没配（`api-key: dummy-not-used`）——网关不看它，但 SDK 本地校验非空；网关 500 空指针 → `declaredModel` 传了 null 但路由还没接 body 提取（属步骤 6 要接的线，本步冒烟若 400 报"模型未注册: null"即为待接线索，继续步骤 6）。

### 步骤 6：UsageMeter——从请求体提声明、从尾帧偷账

**三问**：① 计量是干什么的——每次调用记一笔：哪台机器人、声明什么模型、上游真实模型、花了多少 token；② 为什么此刻需要——路由/改写都通了，链路上每一跳的信息都齐了，不记就白过；③ 为什么这么写——三个职业操守：**窥探绝不动原指针**（DataBuffer 是引用计数对象，`read()` 一口把下游要的字节吃了，用 `duplicate()` 副本看一眼）；**计量绝不断流**（解析失败只当这笔没账，坏的是账不能是透传）；**声明名从请求体提**（步骤 5 的 `declaredModel` 参数就此接上真实来源）。

`demo/demo05/gateway/metrics/GatewayContext.java`（新建；绿地类；语义域 `metrics/`——字段全是归因标签，语义主域是计量归因）：

```java
package demo.demo05.gateway.metrics;

/** 一次网关调用的归因上下文：计量标签的唯一来源。 */
public record GatewayContext(String robotId, String declaredModel, String upstreamModel) {
}
```

`demo/demo05/gateway/metrics/UsageMeter.java`（新建；绿地类）：

```java
package demo.demo05.gateway.metrics;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;

/**
 * usage 窥探计量：包装上游透传流，只窥探不消费。
 * 尾帧形如 data:{"choices":[…],"usage":{"prompt_tokens":120,"completion_tokens":34}}
 */
@Component
public class UsageMeter {

    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    public UsageMeter(MeterRegistry meterRegistry, ObjectMapper objectMapper) {
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
    }

    /** 包装透传流：正常完成落账、断连记丢失——计量缺失可容忍，绝不能因计量把透传打断。 */
    public Flux<DataBuffer> wrap(Flux<DataBuffer> body, GatewayContext ctx) {
        AtomicReference<long[]> usageRef = new AtomicReference<>();
        return body
                .map(buffer -> {
                    long[] parsed = peekUsageFrame(buffer);   // 只窥探不消费
                    if (parsed != null) usageRef.set(parsed);
                    return buffer;
                })
                .doOnComplete(() -> record(ctx, usageRef.get()))
                .doOnCancel(() -> meterRegistry.counter("llm.gateway.usage.lost").increment());
    }

    /** Buffer 窥探：duplicate 副本看一眼——不动原读指针，透传链路零感知。 */
    private long[] peekUsageFrame(DataBuffer buffer) {
        ByteBuffer bb = buffer.asByteBuffer().duplicate();
        byte[] bytes = new byte[bb.remaining()];
        bb.get(bytes);
        String frame = new String(bytes, StandardCharsets.UTF_8);
        // 双条件过滤：只有带 usage 的尾帧才值得解析——普通 content 帧零开销放行
        if (frame.contains("\"usage\"") && frame.contains("prompt_tokens")) {
            return parseUsage(frame);
        }
        return null;
    }

    /** 剥掉 SSE "data:" 前缀再交给 Jackson：尾帧是唯一手工解析点（供应商流式协议无实体可映射）。 */
    private long[] parseUsage(String frame) {
        try {
            int idx = frame.indexOf("data:");
            String json = idx >= 0 ? frame.substring(idx + 5).trim() : frame;
            JsonNode usage = objectMapper.readTree(json).path("usage");
            if (usage.isMissingNode()) return null;
            return new long[]{usage.path("prompt_tokens").asLong(0),
                    usage.path("completion_tokens").asLong(0)};
        } catch (JacksonException e) {
            return null;   // 解析失败按"无 usage"：坏的是账，不是流
        }
    }

    /** 落账：请求计数 + token 计数，双标签（机器人 × 上游模型）。 */
    private void record(GatewayContext ctx, long[] usage) {
        meterRegistry.counter("llm.gateway.requests",
                "robot", ctx.robotId() == null ? "unknown" : ctx.robotId(),
                "model", ctx.upstreamModel()).increment();
        if (usage != null) {
            meterRegistry.counter("llm.gateway.tokens",
                    "robot", ctx.robotId() == null ? "unknown" : ctx.robotId(),
                    "model", ctx.upstreamModel(),
                    "kind", "prompt").increment(usage[0]);
            meterRegistry.counter("llm.gateway.tokens",
                    "robot", ctx.robotId() == null ? "unknown" : ctx.robotId(),
                    "model", ctx.upstreamModel(),
                    "kind", "completion").increment(usage[1]);
        }
    }
}
```

网关编排接线——`demo/demo05/gateway/service/LlmGatewayService.java` **整类替换为**（提取声明模型 + 包计量 + 顺势简化 400 分支）：

```java
package demo.demo05.gateway.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import demo.demo05.gateway.metrics.GatewayContext;
import demo.demo05.gateway.metrics.UsageMeter;
import demo.demo05.gateway.route.ModelResolver;

/** 网关核心业务（WebFlux，全链路非阻塞）：路由 → 改写 → 转发 → 计量。 */
@Service
public class LlmGatewayService {

    @Value("${demo05.gateway.upstream.api-key}")
    private String upstreamApiKey;

    private final WebClient webClient;
    private final ModelResolver modelResolver;
    // ★ 本步新增：计量算子
    private final UsageMeter usageMeter;
    // ★ 本步新增：Jackson（从请求体提取声明模型用）
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    // ★ 本步修改：构造器追加第 3/4 参 usageMeter 与 objectMapper（上一步两参）
    public LlmGatewayService(WebClient.Builder webClientBuilder, ModelResolver modelResolver,
                             UsageMeter usageMeter,
                             com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        this.webClient = webClientBuilder.build();
        this.modelResolver = modelResolver;
        this.usageMeter = usageMeter;
        this.objectMapper = objectMapper;
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String robotId, Mono<String> body,
                                                        String declaredModelIgnored) {
        // ★ 本步修改：声明模型改从请求体提取（步骤 5 的 Controller 传参弃用——体是唯一事实）
        return body.flatMap(requestBody -> {
            String declared = extractDeclaredModel(requestBody);
            return modelResolver.resolve(declared)
                    .map(route -> doForward(robotId, declared, route, requestBody))
                    // 未知模型拒绝而非兜底：静默走默认会把账记到错的模型头上
                    .orElseGet(() -> Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(Flux.just(("模型未注册: " + declared).getBytes())
                                    .map(b -> org.springframework.core.io.buffer.DefaultDataBufferFactory
                                            .sharedInstance().wrap(b)))));
        });
    }

    // ★ 本步新增：从请求体提取 model 声明（OpenAI 兼容体的必填字段）
    private String extractDeclaredModel(String requestBody) {
        try {
            return objectMapper.readTree(requestBody).path("model").asText(null);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("请求体不是合法 JSON", e);
        }
    }

    // ★ 本步修改：forward 更名 doForward 并接入归因上下文 + 计量包装（改写逻辑原样保留）
    private Mono<ResponseEntity<Flux<DataBuffer>>> doForward(String robotId, String declared,
                                                             ModelResolver.Route route, String requestBody) {
        Flux<DataBuffer> upstream = webClient.post()
                .uri(route.chatUrl())
                .headers(h -> h.set("Authorization", "Bearer " + upstreamApiKey))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(rewriteModel(requestBody, route.upstreamModel()))
                .retrieve()
                .bodyToFlux(DataBuffer.class);
        // 计量包装：窥探尾帧 usage，按 机器人×上游模型 落账
        Flux<DataBuffer> metered = usageMeter.wrap(upstream,
                new GatewayContext(robotId, declared, route.upstreamModel()));
        return Mono.just(ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(metered));
    }

    // ★ 本步新增：改写 body 的 model 字段（声明名 → 落地名）——Jackson 树改写，禁手写 JSON 拼接
    private String rewriteModel(String requestBody, String upstreamModel) {
        try {
            com.fasterxml.jackson.databind.JsonNode tree = objectMapper.readTree(requestBody);
            ((com.fasterxml.jackson.databind.node.ObjectNode) tree).put("model", upstreamModel);
            return objectMapper.writeValueAsString(tree);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("请求体不是合法 JSON", e);
        }
    }
}
```

`demo/demo05/gateway/controller/LlmGatewayController.java` 的 `chat` 方法**整方法替换为**（转发签名收窄——声明模型由网关自己从体里提）：

```java
    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            @RequestHeader(value = "X-Robot-Id", required = false) String robotId,
            @RequestBody Mono<String> body) {
        // ★ 本步修改：原为 gateway.proxy(robotId, body, null)——第三参弃用收窄为两参语义由 service 从体提取
        return gateway.proxy(robotId, body, null);
    }
```

**✅ 立即验证**（记账看得见——验证三出口之指标出口）：

```bash
# ① 跑两轮对话（旅游 + 通用各一轮）
curl -s -o /dev/null -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"preset-travel","sessionId":"s-m1","message":"在吗"}'
curl -s -o /dev/null -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"preset-general","sessionId":"s-m2","message":"在吗"}'

# ② 查请求计数（按机器人×模型双标签）
curl -s "localhost:8081/actuator/metrics/llm.gateway.requests?tag=robot:preset-travel"
# 预期输出：COUNT ≥ 1（每轮对话工具轮次可能有多次上游调用，≥1 即对）
# {"name":"llm.gateway.requests","measurements":[{"statistic":"COUNT","value":1.0}],…}

# ③ 查 token 计量（usage 尾帧被偷到了）
curl -s "localhost:8081/actuator/metrics/llm.gateway.tokens?tag=kind:completion"
# 预期输出：COUNT > 0（completion token 数随回答长度）
```

失败排查：requests 有值但 tokens 为 0 → 上游没回 usage 尾帧（DeepSeek 需请求带 `stream_options.include_usage`——Spring AI 的 OpenAI 适配层默认开启；若你显式关过 `streamUsage`，把它恢复为 true）；robot 标签全是 unknown → `X-Robot-Id` 头没通（ChatService 的 `customHeaders` 段漏抄）。

## 4. 生产态升级：服务间认证与证书语义（先立认知，本篇不落码）

> v3 的网关端点当前"裸奔"（§1 边界）。但服务间认证不是 v3 之后随手补的事——**凭证的几条硬语义必须在写第一行认证代码之前想清楚**，否则会掉进"每请求换证书"的坑。以下结论全部经本地 jar `javap` + 假网关端到端实验实证（2026-10-07，沉淀于 `scripts/api-baseline-spring-ai-2.0.0.md`；对应裁定 = [12-ADR架构决策记录] ADR-020）。

### 4.1 双通道：内部走共享密钥，外部走短期证书

生产态的网关面前站着两类调用方，凭证形态应当分开：

| 调用方 | 凭证 | 为什么 |
|--------|------|--------|
| platform → gateway（内部服务间） | 静态共享密钥（`demo05.gateway.internal-key`，yaml 注入两端） | 内部调用方是可信服务：密钥不过期、零续期、零额外 HTTP 跳；步骤 1 业务侧的 `dummy-not-used` 届时换成同源注入的真密钥 |
| 浏览器等外部访问者 → gateway | 短期 JWT（15 分钟，claim 带 robotId/sessionId，由 `/credential` 端点签发） | 外部匿名不可信：短时效压住滥用窗口，claim 供网关还原"哪台机器人在对话" |

**为什么 platform 不走"每请求一张证书"**（实证判据三条，判据一附官方正道）：

1. **客户端凭证默认在 `build()` 一次性固化**——`apiKey` 只被 `OpenAiChatModel.Builder.build()` 读取（options 的 `getApiKey()` 返回 String，源码唯一消费点在 build）。**但官方留了动态凭证钩子**：`.credential(BearerTokenCredential.create(Supplier))` 每次请求求值（端到端实测：单例 ChatClient 两次调用，Supplier 被调 2 次，`Authorization` 逐请求轮换为 `Bearer rotating-1`/`rotating-2`）——单例 + 滚动证书的正道是这个钩子，不是重建客户端。
2. **启动自环必拒**——ChatClient Bean 创建于上下文刷新期，此刻 Netty 还没监听 8081，"启动时预取一张证书"必然 connection refused（凭证钩子把取值推迟到请求期，此坑随之消解）。
3. **每请求重建客户端是反模式**——为换证书而每请求 `new OpenAiChatModel(...)`（每次两个 OkHttp 客户端 + 连接池）没有对手方收益：**Spring AI 的设计预期就是单例**，工具、记忆、advisor 的惯用法全部建立在单例上；要动态凭证，用判据 1 的钩子。

归因因此**不走证书 claim，走步骤 5 的 `X-Robot-Id` 请求级头**（ADR-009）：`customHeaders` 经每次请求的参数构建器附加（`OpenAiChatModel.java:815`，per-call merged options → `putAdditionalHeader`），端到端实测随请求进网关、且网关不把它转发给上游供应商——归因元数据不出内网。

### 4.2 证书的三条硬语义（外部 JWT 通道，落码前必读）

1. **验签只发生在连接建立时，不在流中**——`WebFilter` 每个 HTTP 请求跑一次验签，SSE 建立后不再逐帧验证。**证书在长连接中途过期，已建立的流不受影响**；下一次请求才会被拒。
2. **401 重取是客户端的事**——前端收到 401 → 调 `/credential` 换新证书 → 重试。为此网关必须把验证失败**统一映射为 401**（`ResponseStatusException(HttpStatus.UNAUTHORIZED)`），且 `onErrorResume` 要挂在验签链之后接住**全部**异常——只接 `SecurityException` 不够：`BadJwtException` 不是它的子类，实测漏过变 500。
3. **`JwtDecoder` 不剥 `Bearer ` 前缀**——把整个 `Authorization` 头传给 `decoder.decode()` 必抛 `BadJwtException`（假网关实验实证：`Invalid unsecured/JWS/JWE header: Invalid JSON object`）。剥壳写成**兼容式**：`header.startsWith("Bearer ") ? header.substring(7) : header`——裸 token 与标准头两种调用都吃，客户端加不加前缀网关都不用改。

### 4.3 双通道判定的最小形态（生产态参考——学习态不落，零提前）

`demo/demo05/gateway/common/filter/CredentialFilter.java`（生产态形态示意，落码时机 = 对外暴露端点或 08 篇容灾）：

```java
// 双通道判定核心（省略类壳与构造注入）：
String token = header.startsWith("Bearer ") ? header.substring(7) : header;   // 兼容式剥壳（4.2 条 3）
if (internalKey.equals(token)) {
    return chain.filter(exchange);            // 内部通道：可信服务密钥直接放行，无过期语义
}
return credentialService.verify(token)        // 外部通道：短期 JWT 验签（连接建立时执行一次）
        .flatMap(jwt -> {
            // claim 还原 robotId/sessionId 挂进 exchange attributes——网关侧身份的唯一来源
            exchange.getAttributes().put("sessionId", jwt.getClaim("robotId") + ":" + jwt.getClaim("sessionId"));
            return chain.filter(exchange);
        })
        // 验签失败统一 401（4.2 条 2）——接全部异常，BadJwtException 不漏成 500
        .onErrorResume(e -> Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "证书校验不通过")));
```

**一问自查**：platform 为什么不做"每请求一张证书"？归因为什么走请求级头不走证书 claim？（答不上 → §4.1 三条判据：固化/自环拒/反模式；归因走 `customHeaders` 每请求附头，与供应商零泄漏。）

## 5. 验收标准（v3 收口）

| # | 验收项 | 量化标准 | 验证方式 |
|---|--------|---------|---------|
| 1 | 出口收口 | 业务侧 yaml 无真 Key；全项目 `grep -r "deepseek.com" src/ --include="*.java"` 只命中 gateway/route 与 gateway 配置段 | 步骤 1 配置 + grep |
| 2 | model 生效 | 机器人声明模型 ≠ yaml 默认时，路由按声明落地（07 篇分档后差异显形；本版验证路由表命中） | 步骤 3 400 验证 |
| 3 | 按机器人记账 | llm.gateway.requests 带 robot 标签且数值随对话增长 | 步骤 6 actuator |
| 4 | token 计量 | llm.gateway.tokens（prompt/completion 两 kind）COUNT > 0 | 步骤 6 actuator |
| 5 | 透传零损 | SSE 帧序与 v2 完全一致（user→assistant…→notify/END） | 步骤 2/5 冒烟 |

## 6. v3 的痛点（演进的真实驱动力）

| 痛点 | 现场 | 逼出哪一篇 |
|------|------|----------|
| 路由表是写死的静态 Map | 换/加模型要改代码——"平台能用哪些模型"没有册子 | 04 篇：模型注册表 |
| 只有流水没有闸门 | 有人拿机器人刷屏，只能看着指标涨，踩不了刹车 | 04 篇：RobotPolicy 启停+配额 |
| 统计无归因聚合 | 指标按标签散着，"每台机器人花了多少"要人肉加总 | 04 篇：StatsController |
| 单上游无降级 | DeepSeek 抖一下，全平台跟着抖 | 08 篇：健康感知候选链 |

## 7. 合上书之前

**一句话收束**：v3 把"每个调用都散着出去"收成"一个门里进出"——门上装了两样东西：**路牌**（model 声明落地为路由）和**账本**（机器人×模型的每一次计数）。治理的大门还没装（04 篇），但门框已经立好了。

**合上书自测**（先答再看锚点）：

1. 自环那一跳，路径为什么是 `/demo05/gateway/chat/completions` 而没有 `/v1`？（→ §1 核心转念：SDK 硬编码相对段，前缀全由 base-url 承载）
2. robotId 为什么走请求头不走请求体？（→ 步骤 5：归因元数据不是对话内容，进 body 会污染发给模型的消息）
3. 计量为什么"窥探"而不是"截流解析"？（→ 步骤 6：DataBuffer 引用计数，read 会吃掉下游的字节；计量绝不能断流）
4. 未知模型为什么 400 而不是兜底默认模型？（→ 步骤 3：静默默认会把账记到错的模型头上）
5. v3 留给 04 篇的三个口子在哪？（→ §6：静态路由表、无闸门、统计散标签）
6. platform 为什么不做"每请求一张证书"，归因为什么走请求级头不走证书 claim？（→ §4.1：凭证 build() 固化换不了、每请求重建违反单例预期；归因走 customHeaders 每请求附头，与供应商零泄漏）

**下一钩子**：门框立好，治理登场。04 篇开场就是 v4 四问——模型注册表怎么让"创建机器人选模型"变成下拉框，RobotPolicy 怎么给每台机器人装上启停与配额两道闸，统计怎么从散标签变成一张运维总览。

## 变更史

- 2026-10-07 **实证回写**：新增 §4「生产态升级：服务间认证与证书语义」（原 §1 边界悬空引用的"生产态升级小节"就此落地）——双通道判定（内部共享密钥/外部短期 JWT，ADR-020 预录）+ 证书三条硬语义（验签只在连接建立、401 统一映射、Bearer 兼容式剥壳）+ "每请求换证书"三条反模式判据（凭证 build() 固化/启动自环必拒/重建违反单例预期），全部经 javap + 假网关端到端实验实证；§5-§7 顺延重排。同批次：04/05 篇 `WebClientAdapter.forClient` → `create()`（Spring 7.0.8 改名实证）。
- 2026-10-05 **场景整体重写**：v3 语义从"凭证验签+线卡路由"改为"模型声明路由 + 机器人归因计量"（无用户体系，JWT 凭证域随多租户语义删除——生产态升级小节留服务间认证议题）；路由主语 lineId→model 声明（ADR-003）；归因通道用 `OpenAiChatOptions.customHeaders`（2.0.0 javap 实证）替代旧 JWT 凭证还原线名；透传/改写/usage 窥探形态承旧 02 篇已实证代码；actuator 与网关配置段两段式拆分（业务假 Key/网关真 Key）。
