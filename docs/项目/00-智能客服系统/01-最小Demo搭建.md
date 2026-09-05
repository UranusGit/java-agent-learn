# 项目 00：智能客服系统 — 01-最小 Demo 搭建

> **定位**：把"智能客服"的最小闭环跑起来——**一个包 `demo.demo00`、单应用、端口 8081、单 profile `demo00`**（与 [00-需求分析与架构设计 §3.1/§7] 一致），实现「用户提问 → AI 回复」的完整链路：同步对话 + SSE 流式双出口。本篇是全项目「学习态」的锚点。**本篇组织 = 步骤流**：3 个步骤，每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出 + 一行失败排查，内联在本步）。抄完一步、跑一步、看到效果，再进下一步，所有类只在被使用的步骤出现。
>
> **读者画像**：刚读完需求分析，准备动手写代码的开发者。
>
> **前置阅读**：[00-需求分析与架构设计]。
>
> 「遇到阻塞？→ [教程 00-基础与核心/01-Spring-AI框架入门]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 01-WebFlux与响应式编程/00-WebFlux从零入门]、[教程 02-SpringAI核心机制/06-SSE流式通信]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 为什么最小 Demo 是"先能说话"而不是一次建全

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的客服 Agent 骨架：Spring Boot 4.1 + Spring AI 2.0 + WebFlux + SSE 流式对话，跑通「用户提问 → AI 流式回复」 |
| **影响了哪些模块** | 全新代码库（这是地基，无历史包袱）：两段式配置 / `ChatClientConfig` / `ChatRequest` / `ChatService` / `ChatController` |
| **架构如何演进** | 从零起步：WebFlux 响应式骨架 + `ChatClient` 单链，不查库、不调工具、不做多轮记忆 |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是"还没有任何东西能跑"：先让用户能跟 AI 说上话。痛点是**将要暴露的**（不查库答不了业务、不调工具做不了事、无记忆接不住追问），见 §5 |

### 1.2 本篇的两条铁律（贯穿后续全部迭代）

① **分层各司其职**：`controller/` 是最薄壳（只做参数接收与转发，零业务逻辑，类名一律 `XxxController`）；`service/` 是全部业务逻辑所在（单实现直接写类，**禁止 interface+impl**）；`config/` 是装配类。启动类放包根 `demo.demo00`、全项目唯一 main，组件扫描覆盖全部子包。

② **WebFlux 阻塞纪律**：EventLoop 上禁止阻塞调用——`chatClient.prompt().call()` 是阻塞 HTTP 调用，必须收敛到 `Schedulers.boundedElastic()`；流式走 `.stream()` 天然非阻塞。「遇到阻塞？→ [教程 01-WebFlux与响应式编程/06-线程模型与调度器]」

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo00
> ├── ApplicationDemo00.java        # 步骤 1：启动类，放包根让组件扫描覆盖全部子包（全项目唯一 main）
> ├── config/
> │   └── ChatClientConfig.java           # 步骤 2：ChatClient Bean 装配——对话客户端单点收口
> ├── model/
> │   └── ChatRequest.java          # 步骤 2：对话请求契约 record（API 实体，零手解参数）
> ├── service/
> │   ├── ChatService.java          # 步骤 2 同步、步骤 3 增流式：对话业务（唯一业务逻辑所在）
> │   └── AgentEvent.java           # 步骤 3：SSE 事件协议（sealed interface，编译期穷尽事件类型）
> └── controller/
>     └── ChatController.java       # 步骤 2 /demo00/chat 同步；步骤 3 增 /demo00/chat/stream（SSE）
> src/main/resources
> ├── application.yaml              # 步骤 1：入口配置——仅 .env 导入 + 激活 profile
> └── application-demo00.yaml       # 步骤 1：业务配置——DeepSeek 连接 + 端口 8081
> ```

一次流式对话请求的全旅程（多角色交互，时序视角）：

```mermaid
sequenceDiagram
    participant U as 用户（curl/前端）
    participant C as ChatController
    participant S as ChatService
    participant K as ChatClient
    participant D as DeepSeek API

    U->>C: POST /demo00/chat/stream（JSON 请求体）
    C->>S: chatStream(ChatRequest)
    S->>K: prompt().user(msg).stream()
    K->>D: 流式 HTTP 请求（非阻塞）
    loop 每个 token 增量
        D-->>K: delta 文本片段
        K-->>S: Flux 增量 token
        S-->>C: Flux&lt;ServerSentEvent&gt; 事件流
        C-->>U: SSE data 行（delta 增量）
    end
    D-->>K: 流结束
    S-->>C: 尾部补 Done 事件
    C-->>U: Done 事件（前端停打字机）
```

---

## 2. 动手前：工程基线确认（2 分钟）

你已有单工程仓库（pom 由 spring-boot-starter-parent 4.1.0 管理，`<properties>` 里 `java.version=21`）。确认 `pom.xml` 的 `dependencyManagement` 里有 `spring-ai-bom` 2.0.0（没有就补上），`<dependencies>` 里有：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-openai</artifactId>
</dependency>
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
</dependency>
```

> **本项目学习态不引入 `spring-boot-starter-test`**：验证一律走接口三出口（curl 打端点 / grep 应用日志 / 查 `/actuator/metrics` 指标），单元测试不作为验证手段——所以依赖清单里没有它，步骤里也不会出现 `mvn test`。

---

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**三问**：
- ① **它是干什么的**：两段式配置 + 启动类 + actuator 探针，构成"应用能启动、能被探活"的最小骨架。
- ② **为什么此刻需要**：后续一切对话能力都要装进这个骨架；本步还没有任何业务端点，验证"应用活了"需要一个标准探针——`/actuator/health`（它也是全项目三出口验证中 actuator 出口的基座）。
- ③ **为什么这么写**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo00.yaml`——**profile 名必须与配置文件名逐字一致**，否则业务配置整份不生效（本项目踩过的真实缺陷）。启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]   # 环境变量从 .env 导入，不落明文
  profiles:
    active: demo00                             # 业务配置在 application-demo00.yaml（名字逐字自洽）
```

`src/main/resources/application-demo00.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo00
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo00/ApplicationDemo00.java`：

```java
package demo.demo00;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo00 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo00.class, args);
    }
}
```

`pom.xml` 需添加 actuator 依赖（探针基座；需在 pom.xml 中添加依赖）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo00 in 2.3 seconds
Netty started on port 8081
```

另开终端打探针：

```bash
curl http://localhost:8081/actuator/health
# 预期输出：
# {"status":"UP"}
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo00` 与文件名 `application-demo00.yaml` 是否逐字一致；health 404 → actuator 依赖没加或没重启应用。

---

### 步骤 2：同步对话闭环（ChatClient Bean → ChatService → ChatController）

**三问**：
- ① **它们是干什么的**：`ChatClientConfig` 把对话客户端装配成一个 Bean（单点收口）；`ChatService` 是全部对话业务逻辑所在；`ChatRequest` 是请求体契约实体；`ChatController` 是最薄壳（只做参数接收与转发）。
- ② **为什么此刻需要**：骨架活了但"说不了话"——这一步接通 DeepSeek，让 `/demo00/chat` 能一问一答。四个类在**同一步**出现，因为它们互为消费方（Controller 消费 Service、Service 消费 ChatClient、请求体绑定消费 ChatRequest），少一个链路就不通。
- ③ **为什么这么写**：Spring AI 2.0.0 自动装配的是 `ChatClient.Builder`（原型 Bean），我们 `build()` 出应用级单例 `ChatClient`——后续迭代（02 工具、03 RAG、04 记忆）都在这一个 Bean 上做增量，装配点永远只有一处。`call().content()` 是**阻塞**调用，WebFlux 铁律要求收敛到 `boundedElastic`（不占 EventLoop）。请求体用 record 而非手解字符串——字段即契约，反序列化交给 Boot 4.1 自动装配的 Jackson（应用代码零手解、零手写 JSON）。

`demo/demo00/config/ChatClientConfig.java`：

```java
package demo.demo00.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 对话客户端装配：全项目唯一 ChatClient Bean，后续工具/RAG/记忆都在这里增量挂接。 */
@Configuration
public class ChatClientConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        // Spring AI 2.0.0 自动装配 ChatClient.Builder（原型 Bean），build 出应用级单例
        return builder.build();
    }
}
```

`demo/demo00/model/ChatRequest.java`：

```java
package demo.demo00.model;

/** 对话请求契约（与 00 篇 §5.2 API 设计一致）；sessionId/userId 在 04 篇记忆与个性化时消费。 */
public record ChatRequest(String sessionId, String message, String userId) {}
```

`demo/demo00/service/ChatService.java`（单实现直接写类，不建接口）：

```java
package demo.demo00.service;

import demo.demo00.model.ChatRequest;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 对话业务：全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient chatClient;

    public ChatService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 同步一次性对话：call() 是阻塞调用，收敛到 boundedElastic（WebFlux 铁律：不占 EventLoop）。 */
    public Mono<String> chat(ChatRequest request) {
        return Mono.fromCallable(() -> chatClient.prompt()
                        .user(request.message())
                        .call()
                        .content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`demo/demo00/controller/ChatController.java`：

```java
package demo.demo00.controller;

import demo.demo00.model.ChatRequest;
import demo.demo00.service.ChatService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo00")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /** 同步对话：返回完整回复（纯文本）。 */
    @PostMapping("/chat")
    public Mono<String> chat(@RequestBody ChatRequest request) {
        return chatService.chat(request);
    }
}
```

**✅ 立即验证**（重启应用加载新类）：

```bash
curl -X POST "http://localhost:8081/demo00/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"用一句话介绍你自己","userId":"u1"}'
# 预期输出（纯文本完整回答，内容因模型而异）：
# 你好，我是电商平台的智能客服助手小智，很高兴为你服务。
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo00` 包根）；401/模型错误 → `DEEPSEEK_API_KEY` 未 export；日志报 `block()/blockFirst()/blockLast() are blocking` → `subscribeOn(Schedulers.boundedElastic())` 那行没抄。

---

### 步骤 3：SSE 流式对话（AgentEvent 事件协议 + /demo00/chat/stream）

**三问**：
- ① **它们是干什么的**：`AgentEvent` 是返回给前端的事件协议；`chatStream` 是流式对话业务；`/demo00/chat/stream` 是 SSE 端点。
- ② **为什么此刻需要**：客服场景 TTFT（首字延迟）目标 < 1 秒（00 篇 §1.2）——同步接口要等模型把话说完才返回，流式让第一个字先到，用户看到"打字机"效果。且流式返回不能只是裸 token 串：前端需要**结束信号**停打字机，事件信封让后续迭代（工具调用通知、RAG 来源，00 篇 §5.2 的目标事件集）有处可挂。
- ③ **为什么这么写**：`AgentEvent` 用 sealed interface + record——编译期穷尽所有事件类型，后续新增事件漏处理直接编译报错（不是运行期才发现）。流式管道里 `map(TokenDelta::new)` 前必须写**显式类型见证** `.<AgentEvent>map(...)`：不写的话泛型被推断为 `Flux<TokenDelta>`，到 `concatWithValues(new Done())` 混入另一种事件直接编译失败（本项目实证过的真实编译坑）。

`demo/demo00/service/AgentEvent.java`：

```java
package demo.demo00.service;

/** Agent 事件协议（v1 最小形态：增量 token / 结束信号；后续迭代扩展工具通知/来源事件）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}
}
```

`demo/demo00/service/ChatService.java` **整类替换为**（本步新增：`chatStream` 流式方法——增量 token → TokenDelta → 尾部补 Done → SSE 信封；`chat` 同步方法保持不变）：

```java
package demo.demo00.service;

import demo.demo00.model.ChatRequest;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 对话业务：全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient chatClient;

    public ChatService(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 同步一次性对话：call() 是阻塞调用，收敛到 boundedElastic（WebFlux 铁律：不占 EventLoop）。 */
    public Mono<String> chat(ChatRequest request) {
        return Mono.fromCallable(() -> chatClient.prompt()
                        .user(request.message())
                        .call()
                        .content())
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 流式对话（本步新增）：.stream() 出增量 token，包装成事件流。 */
    public Flux<ServerSentEvent<AgentEvent>> chatStream(ChatRequest request) {
        return chatClient.prompt()
                .user(request.message())
                .stream()
                .content()                                   // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new) // 显式类型见证：缺了它 concatWithValues 编译失败
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }
}
```

`demo/demo00/controller/ChatController.java` **整类替换为**（本步新增：`/chat/stream` SSE 端点；`chat` 同步端点保持不变）：

```java
package demo.demo00.controller;

import demo.demo00.model.ChatRequest;
import demo.demo00.service.AgentEvent;
import demo.demo00.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo00")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /** 同步对话：返回完整回复（纯文本）。 */
    @PostMapping("/chat")
    public Mono<String> chat(@RequestBody ChatRequest request) {
        return chatService.chat(request);
    }

    /** 流式对话（本步新增）：SSE，打字机效果。 */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chatStream(@RequestBody ChatRequest request) {
        return chatService.chatStream(request);
    }
}
```

这时代码的分层依赖长这样（每个类归位到自己分层，依赖方向自上而下、可回头对照 §1.2 铁律 ①）：

```mermaid
graph TB
    subgraph 接入层["接入层 controller/"]
        C["ChatController<br/>/demo00/chat + /demo00/chat/stream"]
    end

    subgraph 业务层["业务层 service/"]
        S["ChatService<br/>对话业务（同步+流式）"]
        E["AgentEvent<br/>事件协议"]
    end

    subgraph 装配契约["装配与契约 config/ + model/"]
        K["ChatClient Bean<br/>ChatClientConfig 装配"]
        R["ChatRequest<br/>请求契约 record"]
    end

    D["DeepSeek API"]

    C --> S
    S --> K
    K --> D
    S -.-> E
    C -.-> R
    S -.-> R
```

**✅ 立即验证**（重启应用加载新类）：

```bash
curl -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s2","message":"用一句话介绍你自己","userId":"u1"}'
```

预期输出（SSE 流，事件之间隔一个空行；delta 内容因模型而异）：

```
data:{"delta":"你好"}

data:{"delta":"，我是"}

data:{"delta":"智能客服助手小智。"}

data:{}
```

最后一个 `data:{}` 就是 `Done` 事件（record 无字段，序列化为空对象）——前端靠它停打字机。

失败排查：一次性整段返回 → Service 里用了 `call()` 而非 `stream()`；404 → `/chat/stream` 路径笔误或 Controller 未被扫描；没有最后的 `data:{}` → `concatWithValues(new AgentEvent.Done())` 一行漏抄。

---

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 骨架可启动 | 启动日志 `Netty started on port 8081`，探针 `{"status":"UP"}` | 步骤 1 |
| 2 | 同步对话 | `/demo00/chat` 200 返回完整中文回答，内容非空 | 步骤 2 |
| 3 | SSE 流式 | `/demo00/chat/stream` 增量 `data:` 块 ≥ 3，非一次性整段 | 步骤 3 |
| 4 | 首字延迟（TTFT） | SSE 首帧 < 1s（00 篇 §1.2 健康线） | 步骤 3 |
| 5 | 密钥不落明文 | `api-key` 为 `${DEEPSEEK_API_KEY}` 占位 | `grep -n "api-key" src/main/resources/application-demo00.yaml` |
| 6 | 重启稳定性 | 重启后两种模式仍正常 | 回归命令 |

回归命令（重启后连发，两条全过 = v1 闭环成立）：

```bash
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo00/chat" \
  -H "Content-Type: application/json" -d '{"sessionId":"r1","message":"hi","userId":"u1"}'
# 预期输出：200

curl -s -N -X POST "http://localhost:8081/demo00/chat/stream" \
  -H "Content-Type: application/json" -d '{"sessionId":"r2","message":"hi","userId":"u1"}' | grep -c "data:"
# 预期输出：≥ 4（≥3 个 delta + 1 个 Done）
```

失败排查：8081 被占用 → `lsof -i:8081` 找残留进程 kill 后重启；流式退化（计数 = 1）→ 回查步骤 3 失败排查。

## 5. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **不查库答不了业务**：用户问"订单到哪了"，模型只能编——需要工具调用 → [02-工具集成](02-工具集成.md)
2. **私有知识答不了**：产品手册里的"能不能用锡纸"，通用模型不知道——需要 RAG → [03-RAG知识库](03-RAG知识库.md)
3. **无记忆接不住追问**：每轮都是失忆重启，"那能烤整个红薯吗？"接不住——需要 ChatMemory → [04-记忆与会话](04-记忆与会话.md)
4. **重中间件一个没引**：记忆在进程内存、检索靠下一版进程内实现——Redis/PGVector 的「生产态升级」在各对应篇讲解，学习态一律内存先行

三个痛点恰好对应迭代一、二、三，下一篇 [02-工具集成](02-工具集成.md) 给客服装上"查 FAQ、查订单"的手。
