# 项目 04：React Agent 控制台 — 01-最小 Demo 搭建：第一条流式链路

> **定位**：从零搭起**参考后端**，跑通第一条"消息进 → SSE 事件流出"链路（curl 逐帧验证）。本篇只有单会话、无历史、无工具可视化——**刻意保持最小**。**本篇是全项目「学习态」的锚点：后端一个包 `demo.demo04`、单应用、端口 8081、单 profile `demo04`**（与 [00-需求分析与架构设计 §6.2] 一致）。前端由 08 篇统一生成，不进本篇。
>
> **本篇组织 = 纯后端步骤流（步骤 1-3，手抄）**——每步 ≤50 行代码 + `✅ 立即验证`，验证一律 **curl 打接口看真实表现**（SSE 逐帧/JSON 字段），单元测试不作为验证手段；前端由 08 篇统一生成（[CLAUDE.md 前端分工铁律]）。
>
> 「遇到阻塞？→ [教程 03-React前端与AgenticUI/00-React入门与现代前端工程 §4 Vite 工程]、[教程 03-React前端与AgenticUI/02-React与SSE流式UI §1 fetch+ReadableStream]、[教程 02-SpringAI核心机制/06-SSE流式通信]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一条能跑的对话链路：HTTP 进消息 → 后端调 LLM → SSE 事件流出（curl 逐帧可验） |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | `ChatController`（薄壳）→ `ChatService`（业务）→ `ChatClient.stream()` → SSE 事件流 |
| **上一版痛点是什么** | **首迭代豁免**——v0 是起点，痛点是**将要暴露的**（§6） |

**本篇两条纪律**（贯穿全项目）：

① **契约单一来源 + 增量长出**：`demo.demo04.event.AgentEvent`（Java sealed）是事件协议唯一来源（增量路线见 [00 §6.5]）——只定义被消费的事件，扩员由编译器穷尽兜底（ADR 04-01 修订版）。

② **零提前**：v1 只写 v1 用到的——后端不接记忆与工具、契约只定义三种事件。后续需要的，到那一步再加。

**本篇结束时你会建成的结构总览**（**代码按步骤逐步出现，不要提前抄**）：

```
agent-console-backend/                        # 参考后端：独立 Maven 工程（00 §6.1 的 pom）
└── src/main/
    ├── java/demo/demo04/                     # 单包根（归档口径双层落位，终态树见 00 §6.2.1）
    │   ├── ApplicationDemo04.java            # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
    │   ├── event/                            # 第二层·事件域：前后端事件协议单一来源（一类型一文件）
    │   │   ├── AgentEvent.java               # 步骤 2：sealed 接口 + 注解 + permits（3 事件起步，03 篇扩员至 12）
    │   │   ├── Token.java                    # 步骤 2：增量文本（下表四个 record 各占一文件）
    │   │   ├── RoundEnd.java                 # 步骤 2：轮次收尾 + finishReason
    │   │   ├── ErrorEvent.java               # 步骤 2：协议内错误（前端不必认连接层错误）
    │   │   └── TokenUsage.java               # 步骤 2：用量载荷（非事件，被 RoundEnd 嵌套）
    │   ├── service/                          # 第一层：*Service 固定后缀（编排主类）
    │   │   └── ChatService.java              # 步骤 3：对话业务（构造 Prompt、包事件流）
    │   └── controller/                       # 第一层：*Controller 固定后缀（端点薄壳）
    │       └── ChatController.java           # 步骤 3：/demo04/chat SSE 入口（最薄壳）
    └── resources/
        ├── application.yaml                  # 步骤 1：全局骨架（.env 导入 + profile 激活）
        ├── application-demo04.yaml           # 步骤 1：业务配置（8081 + DeepSeek + file: static-locations）
        └── static/demo04/                    # 步骤 1 产生（**构建产物目录，非手写**）：npm run build 直出于此，
                                              #   Boot 同源托管 http://localhost:8081/demo04/（方案 B，见 vite outDir）
```

> **前端不在本篇**（[CLAUDE.md 前端分工铁律]）：前端在 08 篇收官统一生成一次；本结构树只含你手写的后端——**你手写的每一步都用 curl 立即看到它的表现**。

## 2. 动手前：工程基线确认（2 分钟）

- 本机已装 Node ≥ 18 与 JDK 21，Maven 可用
- 参考后端工程已按 [00 §6.1] 建好 `pom.xml`（spring-boot-starter-parent 4.1.0 + spring-ai-bom 2.0.0 + spring-boot-starter-webflux + spring-ai-starter-model-openai）
- `DEEPSEEK_API_KEY` 已准备（不落明文，走 `.env` 或环境变量）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：两套工程骨架跑起来

**为什么**：后端配置用**两段式**——`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo04.yaml`。**profile 名必须与配置文件名逐字一致**，否则配置整份不生效。启动类放包根 `demo.demo04`，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = Bean 全失踪，单工程多包组织最常见翻车点）。前端工程整体推迟到 08 篇统一生成（零提前的极致形态）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo04
```

`src/main/resources/application-demo04.yaml`（业务配置，新建）：

```yaml
server:
  port: 8081
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat                      # Spring AI 2.0.0：无 options 中缀，参数直挂
        # 注意：OpenAiChatProperties 没有 timeout 属性（本地 2.0.0 jar javap 实证），
        # 超时属于客户端级配置，v1 不引入
```

`demo/demo04/ApplicationDemo04.java`：

```java
package demo.demo04;

import org.springframework.boot.SpringApplication;                  // 入口装置：起容器、起 Netty
import org.springframework.boot.autoconfigure.SpringBootApplication;  // 三合一注解的来源包（自动配置+组件扫描+配置类）

@SpringBootApplication   // 打在包根上 = 组件扫描覆盖 demo.demo04 全子树（放错包 = 所有 Bean 失踪）
public class ApplicationDemo04 {       // 命名规则 ApplicationDemoXX：包根 + 类名是全项目的两条命名锚点
    /** 整个进程的起点：run() 返回时应用已就绪（Netty 已监听 8081）。 */
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo04.class, args);   // 传类对象：Spring 据此推断出扫描根 = demo.demo04
    }                                                           // 主方法到这结束——启动类不写任何业务
}
```

> 放错层级会怎样：把本类挪进 `demo.demo04.config` 之类的子包，扫描根就缩成那个子包，`controller/`、`service/` 下的 Bean 全部失踪——报错却是"找不到 ChatService"，很容易查错方向。

> 前端工程（agent-console/）不在此步出现——前端在项目收官（08 篇）统一生成一次（2026-09-13 裁定）。

**✅ 立即验证**：

```bash
# 终端 1（后端）：
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
```

预期启动日志（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo04 in 2.3 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo04` 与文件名 `application-demo04.yaml` 是否逐字一致。

---

### 步骤 2：事件契约落地（v1 三事件，随迭代增量长出）

**为什么**：SSE 链路的每一帧 `data` 都是一段事件 JSON——没有契约，前后端就各拼各的字符串，协议漂移无法在编译期发现。`AgentEvent` 就是干这个的（**架构角色**：事件协议的单一来源，Java sealed 闭合联合）。**为什么此刻**：步骤 3 的 SSE 流每一帧都要发它，契约必须先于流存在。**为什么这么写**：① **契约也守零提前（2026-09-13 裁定）**——v1 只定义本步被消费的三种事件（Token/RoundEnd/ErrorEvent），thought/tool/approval 等九种在 03 篇第一个消费它们的步骤里才扩员进联合（扩员 = 新建 record 文件 + permits 增名 + `@JsonSubTypes` 增行，见 [00 §6.5] 增量路线）；② `sealed` + `permits` 让编译器强制穷尽——扩员时漏改一处编译不过；③ record **不带** `type` 字段，接口级 `@JsonTypeInfo(property = "type")` 序列化自动插入（注解一处生效）。注解方案已对本地 jar 做 round-trip 实测：序列化产出 `{"type":"token","id":1,...}`、读回按 type 正确分派。

**为什么是 5 个文件（不是 1 个）**：Java 规定**一个 `.java` 文件最多只能有一个 `public` 顶层类型，且文件名必须与它同名**。契约要跨包被 `service/` 消费，每个类型都得是 `public`——所以 `Token`/`RoundEnd`/`ErrorEvent`/`TokenUsage` 必须各自出文件（把它们全塞进 `AgentEvent.java` 并标 `public` 会直接编译不过；不标 `public` 则跨包不可见，`ChatService` 里 `new Token(...)` 报"找不到符号"）。代价是 5 个文件，换来的是**单事件单文件、加事件只需新建文件**，没有任何间接层。

`demo/demo04/event/AgentEvent.java`（**唯一定义注解与 permits 的文件**——它不认识 record 的实现细节，只声明"联合里有哪些成员"）：

```java
package demo.demo04.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * 事件契约 v1（单一来源）。sealed + permits：扩员时编译器强制穷尽所有 switch。
 * @JsonTypeInfo：序列化自动带 type 字段，id 单调递增供断点恢复（04 篇启用）。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")   // 接口级注解一处生效：所有实现 record 序列化自动多一个 type 字段
@JsonSubTypes({                                                // 建立 type 值 → record 类的映射（发的时候写 type，收的时候按 type 还原）
        @JsonSubTypes.Type(name = "token", value = Token.class),         // ① 增量文本：流式回答的主体
        @JsonSubTypes.Type(name = "round_end", value = RoundEnd.class),  // ② 一轮收尾：带用量与结束原因
        @JsonSubTypes.Type(name = "error", value = ErrorEvent.class)     // ③ 失败也进协议：前端不必区分"连接错"与"业务错"
})
// 名义上"接口 + 实现"要写两份名单（permit 与各个 record 的 implements），这是 sealed 的代价；
// 换来的是：任何 switch(event) 漏掉一种事件都编译不过——协议演进的安全性由编译器兜底。
public sealed interface AgentEvent permits                     // sealed：实现类只能是 permit 名单里的这几个
        Token, RoundEnd, ErrorEvent {                          // 名单在这里再列一遍——与上面 @JsonSubTypes 必须一致

    // 两个接口方法 = 所有事件都必须携带的公共字段，靠它们保证"任何一帧都能被定位与排序"
    long id();   // 会话级单调递增：断线恢复去重依据（迭代三启用）

    long ts();   // 毫秒时间戳（04 篇游标分页与事件追赶都靠它排序）
}
```

`demo/demo04/event/Token.java`（增量文本事件——流式回答的主体）：

```java
package demo.demo04.event;

/**
 * 增量文本事件：一条 = 模型吐出的一个片段（不是整段回答）。
 * id/ts 由生产者赋值；前端按 id 去重、按到达顺序 append。
 */
public record Token(long id, long ts, String content) implements AgentEvent {}
// content 是增量片段而非全量：前端 append 而非替换（与 03 篇的 ThoughtDelta 同语义）。
// 注意本文件没有 type 字段——type 由接口上的 @JsonTypeInfo 在序列化时插入，不用手写。
```

`demo/demo04/event/RoundEnd.java`（一轮收尾——带用量与结束原因）：

```java
package demo.demo04.event;

/**
 * 轮次结束事件：一轮对话的最后一个事件（前端据此收起"生成中"状态）。
 * finishReason 是"这轮为什么结束"的唯一权威字段。
 */
public record RoundEnd(long id, long ts, String roundId,
                       TokenUsage usage, String finishReason) implements AgentEvent {}
// roundId 把"这一轮"的所有事件串起来：同一轮的 token/thought/tool 都带同一个 roundId。
// finishReason：stop=正常结束（03 篇会加 awaiting_approval、04 篇加 length 截断）。
```

`demo/demo04/event/ErrorEvent.java`（失败也进协议——前端不必区分"连接错"与"业务错"）：

```java
package demo.demo04.event;

/**
 * 错误事件：把异常也变成协议内的一条事件，前端只需认事件、不必认连接层错误。
 * recoverable 决定前端自救策略（自动重连 vs 提示用户重发）。
 */
public record ErrorEvent(long id, long ts, String code, String message, boolean recoverable) implements AgentEvent {}
// code 供前端做分支（比 RATE_LIMITED / AGENT_ERROR 这类稳定标识），message 仅供展示、不做判断依据。
```

`demo/demo04/event/TokenUsage.java`（用量载荷——**不是事件**，被 RoundEnd 嵌套携带）：

```java
package demo.demo04.event;

/**
 * 用量载荷：不是事件，因此不实现 AgentEvent，也不出现在 permits 名单里。
 * 它只是 RoundEnd 的一个字段类型，单独出文件是因为 RoundEnd 的公开签名引用到它。
 */
public record TokenUsage(int promptTokens, int completionTokens) {}
// v1 的 round_end 里两个值都是 0（占位）；04 篇接真实计量（measure() 单点出数）。
```

> 这五个文件里**只有 `AgentEvent.java` 带注解**——`@JsonTypeInfo`/`@JsonSubTypes` 挂在接口上，对全部实现一次性生效；四个 record 各自保持"纯数据"，不重复写注解。

> 注：Jackson 3（Boot 4.1 的 `tools.jackson`）的多态注解仍在 `com.fasterxml.jackson.annotation` 包（本地 jackson-annotations 2.21 jar 实证）。`include()` 默认 `As.PROPERTY`，所以只需显式给 `use` 与 `property`。

> **TS 侧由前端统一生成时从上方 Java sealed 契约推导**（要求已写入 08 篇统一提示词）——契约的单一来源就是 `AgentEvent.java`。

**✅ 立即验证**：

```bash
# 后端（agent-console-backend 目录）：
mvn compile
# 预期输出末行：
# BUILD SUCCESS
```

失败排查：Java 编译找不到 `JsonSubTypes` → 注解 import 写成了 `tools.jackson.*`（多态注解在 `com.fasterxml.jackson.annotation`）。

---

### 步骤 3：后端对话闭环（HTTP → ChatService → SSE）

**为什么**：平台要先把"一条消息进、一串事件出"跑通。三个角色各司其职：`ChatService` 持有全部对话业务（**架构角色**：构造 Prompt、调模型、把 token 流包装成事件流；**为什么此刻**：没有它 Controller 就得写业务，薄壳纪律即告失守）；`ChatController` 是最薄壳（只做参数接收与转发，`/demo04/chat`）；`AgentEvent` 上一步已就位，这一步真正被消费。**为什么这么写**：① 注入 `ChatClient.Builder` 而不是建 `AgentConfig` 提供 `ChatClient` Bean——v1 只有一个调用点，system prompt 属于业务语义（后续迭代会按场景变化），先留在 service，出现第二个调用点再考虑共享装配（避免提前抽象）；② `.map` 后要 `.concatWithValues` 拼 `RoundEnd`，流元素类型必须从 `Token` 提升为 `AgentEvent`——所以用显式类型见证 `.<AgentEvent>map(...)`，不写会编译不过（`Flux<Token>` 与 `Flux<AgentEvent>` 不兼容）；③ `onErrorResume` 把异常也变成一条 `error` 事件——前端拿到的是**协议内**的失败，而不是连接层报错。

链路全景（本步验证的就是这条线）：

```mermaid
sequenceDiagram
    participant FE as 前端（浏览器）
    participant C as ChatController
    participant S as ChatService
    participant M as DeepSeek（OpenAI 协议）

    FE->>C: POST /demo04/chat（sessionId + message）
    C->>S: chat(sessionId, message) 纯转发
    S->>M: ChatClient prompt().stream().content()
    loop 逐 token 增量
        M-->>S: 增量文本（Flux<String>）
        S-->>FE: SSE id:n + data 含 type=token 事件
    end
    S-->>FE: SSE id:n+1 + data 含 type=round_end 事件
    Note over FE: 流结束，flush 缓冲定格输出
```

`demo/demo04/service/ChatService.java`（单实现直接写类，不建接口）：

```java
package demo.demo04.service;

// ── 本项目契约：这五个类就是步骤 2 刚建的那个 sealed 联合（事件是这一层的"产品"）──
// 注意每个类型都要单独 import：Java 不跨包自动找类，漏一个就报"找不到符号"（不是包不存在）
import demo.demo04.event.AgentEvent;    // 流元素的静态类型：方法签名里那个 AgentEvent
import demo.demo04.event.ErrorEvent;    // 异常兜底时 new 它
import demo.demo04.event.RoundEnd;      // 流末尾拼它
import demo.demo04.event.Token;         // 每个增量 new 它
import demo.demo04.event.TokenUsage;    // 被 RoundEnd 嵌套（不单独 new，但签名里出现）
// ↑ 上面五行 = 本节要 new/return 的全部事件类型；没用到的事件类这里一个都不该出现

// ── 框架与响应式基础 ──
import org.springframework.ai.chat.client.ChatClient;          // 入口门面：ChatClient 是 Spring AI 的使用起点
import org.springframework.http.codec.ServerSentEvent;        // SSE 帧类型：一个 data 载荷 + 可选 id/event/retry 行
import org.springframework.stereotype.Service;                // @Service：声明为业务组件由组件扫描装配（不写它就只是个普通类）

// 响应式两类容器：Flux=0..N（一条对话流）、Mono=0..1（错误兜底时"吐一条事件"）
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

// JDK 基础：UUID 生成轮次标识；AtomicLong 做并发安全计数器
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;                 // 多个请求共享同一个 service 实例，普通 long 会丢更新

/** 对话业务：v1 全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    /** 系统提示词：v1 写死为常量——因为它此刻只有一个调用点。后续迭代要按场景变化时，再上提到配置。 */
    private static final String SYSTEM_PROMPT = "你是企业内部知识助手，用中文简洁、准确地回答用户问题。";

    /** 注入的是 Builder 而不是 ChatClient：Builder 是单例可复用的，真正的 client 每次构造（下面 chat() 里 build()）。 */
    private final ChatClient.Builder chatClientBuilder;

    public ChatService(ChatClient.Builder chatClientBuilder) {
        this.chatClientBuilder = chatClientBuilder;           // 构造器注入：字段 final，构造完就不会再变
    }

    /** 一轮对话 = 一条 SSE 事件流（返回 Flux 而非阻塞式结果：WebFlux 里请求线程即 EventLoop，不能等）。 */
    // sessionId 此刻只是透传参数（v1 不落地会话）——它的真正用途到 02 篇才兑现
    public Flux<ServerSentEvent<AgentEvent>> chat(String sessionId, String message) {
        // 先备好两样"每轮专属"的状态，再进模型调用链
        AtomicLong seq = new AtomicLong(0);                       // 本轮事件 id：单调递增（04 篇升级为会话级，跨轮连续）
        String roundId = "r-" + UUID.randomUUID().toString().substring(0, 8);   // 轮次标识：截 8 位够用且日志可读
        // ↓↓↓ 以下一整条链都是"声明式"的：只是把加工流程描述出来，没有任何一行真正开始调模型 ↓↓↓
        return chatClientBuilder.build()                          // 每次请求现调 build()：client 不做成字段，避免把有状态对象单例化
                .prompt()                                         // 进入提示词构建链：下面每行都是往这轮请求上加材料
                .system(SYSTEM_PROMPT)                            // 系统提示词：定义助手人设，每轮都要带
                .user(message)                                    // 用户消息：本轮真正要回答的问题
                .stream()                                         // v1 的灵魂：换成 .call() 就变阻塞式一次性返回
                .content()                                        // Flux<String> 逐 token 增量（不是整段回答）
                // ↓↓↓ 从这里开始是"转换"：把模型吐的文本包成协议事件 ↓↓↓
                .<AgentEvent>map(text -> new Token(seq.incrementAndGet(),   // 每个增量包成一条 Token 事件
                        System.currentTimeMillis(), text))        // 类型见证：后面要拼 RoundEnd，元素类型必须提前提升
                .concatWithValues(new RoundEnd(seq.incrementAndGet(), System.currentTimeMillis(),  // 收尾事件拼在流末尾
                        roundId, new TokenUsage(0, 0), "stop"))   // 用量 v1 占位 0；finishReason="stop"=正常收尾
                // 兜底：把异常也变成协议内的一条事件——前端只认事件，不必认连接层错误
                .onErrorResume(e -> Mono.just(new ErrorEvent(seq.incrementAndGet(),   // 异常 → 一条 ErrorEvent
                        System.currentTimeMillis(), "AGENT_ERROR",
                        String.valueOf(e.getMessage()), true)))   // recoverable=true：这类错重发一次往往就好了
                .map(this::toSse);                                // 最后一步：统一包成 SSE 帧（把 id 行补上）
    }   // 方法返回时流还没跑：真正开始执行在框架订阅它的那一刻（响应式的"声明/执行分离"）

    /** SSE 包装：id 行 = 事件 id（迭代三断线恢复 Last-Event-ID 的依据）。 */
    private ServerSentEvent<AgentEvent> toSse(AgentEvent event) {
        return ServerSentEvent.<AgentEvent>builder(event)         // 泛型显式指定为 AgentEvent：序列化时会带上 type 字段
                .id(String.valueOf(event.id()))                   // id 行独立于 data：浏览器 EventSource 断线重连会自动带上它
                .build();                                         // 不写 .data(event)：构造器已把 event 作为载荷传入
    }
    // ↑ 上面三行是 SSE 包装的全部：序列化后就是前端看到的那两行 id: / data:
}                                                                 // 类结束：v1 的 ChatService 一共两个方法
```

`demo/demo04/controller/ChatController.java`（薄壳：只转发，业务在 service）：

```java
package demo.demo04.controller;

// 薄壳只认识两个 demo 包下的东西：契约（做方法返回类型）与被调用的业务类——只出现这两个就对了
import demo.demo04.event.AgentEvent;
import demo.demo04.service.ChatService;

// Spring Web 四件套 + 一个常量：类级路由 / 方法级路由 / 请求体绑定 / 控制器标识
import org.springframework.http.MediaType;                        // produces 引用它的常量 TEXT_EVENT_STREAM_VALUE
import org.springframework.http.codec.ServerSentEvent;            // 每个流元素包成它，才带得上 id 行
import org.springframework.web.bind.annotation.PostMapping;      // POST 语义：发消息是有副作用的写操作，不用 GET
import org.springframework.web.bind.annotation.RequestBody;      // 请求体绑定：JSON → ChatRequest record
import org.springframework.web.bind.annotation.RequestMapping;    // 类级路由前缀
import org.springframework.web.bind.annotation.RestController;   // 声明为 REST 控制器（返回值即响应体）
// ↑ 四个注解同包不同职：路由(类/方法) + 绑定(请求体) + 控制器角色

// 返回值也是 Flux：Controller 不阻塞、不 collect，直接把流交还框架
import reactor.core.publisher.Flux;

/** 对话入口：最薄壳，只做参数接收与转发。 */
@RestController                                       // = @Controller + @ResponseBody：返回值直接序列化进响应体
@RequestMapping("/demo04/chat")                      // 路由前缀统一带项目号，与前端同源部署时不会撞车
public class ChatController {

    // 构造器注入而非字段注入：依赖不可变、可替换；WebFlux 的单例 Bean 建议一律如此
    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;               // 只有这一个依赖——多了就该怀疑业务漏在壳里
    }

    /** 请求体 record：字段名即 JSON 字段名，靠 Jackson 反序列化——比手解 Map 多一层编译期保障。 */
    public record ChatRequest(String sessionId, String message) {}

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)   // 声明产出 text/event-stream：客户端据此按 SSE 解析
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
        // 只转发：返回的是尚未订阅的 Flux（此处没有阻塞、没有等模型返回任何字节）
        return chatService.chat(request.sessionId(), request.message());
    }
}
```

**✅ 立即验证**（后端已在跑，改完代码重启一次）：

```bash
curl -N -X POST "http://localhost:8081/demo04/chat" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"demo","message":"你好"}'
```

预期输出（SSE 流逐帧吐出；token 内容因模型而异，**每帧 data 的第一个字段就是 `type`**）：

```
id:1
data:{"type":"token","id":1,"ts":1757150000000,"content":"你"}

id:2
data:{"type":"token","id":2,"ts":1757150000012,"content":"好"}

id:8
data:{"type":"round_end","id":8,"ts":1757150001200,"roundId":"r-3f2a81c0","usage":{"promptTokens":0,"completionTokens":0},"finishReason":"stop"}
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo04` 包根）；401/模型错误 → `DEEPSEEK_API_KEY` 未 export；data 里没有 `type` 字段 → `@JsonTypeInfo` 注解漏抄（无注解时 record 序列化不带 type，前端将无法辨识事件）。

---

> **前端不在本篇生成**：前端在项目收官（08 篇末「前端统一生成提示词」）一次性生成——本篇提示词要求已并入该统一提示词的"v1 基础链路"部分。

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 | 验证步骤 |
|---|--------|------|---------|
| 1 | 后端可启动 | `mvn spring-boot:run` 后 Netty 监听 8081 | 步骤 1 |
| 2 | 后端 SSE | curl POST `/demo04/chat` 逐帧吐事件，每帧含 `type` 字段，末帧 `round_end` | 步骤 3 |
| 3 | 契约完整 | `mvn compile` 零错误；sealed 三事件与 permits/JsonSubTypes 一致 | 步骤 2 |

**本迭代明确不做**：会话持久化、多会话、工具可视化、断线恢复、用量展示（v1 的 `usage` 是占位 0，迭代三接真实计量）。

## 5. ADR 演进决策

### ADR 04-01：契约单一来源 + 增量长出（2026-09-13 修订——取代早期"v1 一次写全 12 种"）
- **决策**：`AgentEvent`（sealed）是事件协议唯一来源；**只定义被消费的事件**，每种事件在第一个消费它的迭代扩员进联合（01·步2 三事件 → 03·步2 七事件 → 03·步4/5 审批两事件）；接口级 `@JsonTypeInfo` 自动产出 type 字段
- **取舍理由**：契约也是代码，提前铺满 9 种没人消费的事件违反铁律五（2026-09-13 用户裁定）；sealed + permits 保证扩员时编译器强制穷尽（漏改一处编译不过），增量扩员与"单一来源"并不冲突——演进安全性由编译器兜底，不靠提前量

### ADR 04-02：取消语义 = AbortError 静默分流（前端——已移交统一生成，废止式保留）

## 6. v1 的痛点（驱动迭代一）

跑通之后立刻能感到的痛（后端侧）：

1. **对话无服务端形态**——sessionId 只是透传参数，服务端不记得任何会话，同一会话第二轮也失忆
2. **无历史**——消息不落任何地方，`GET` 历史无从谈起

这些痛点正是迭代一"会话模型 + 记忆 + 落库"的需求来源。→ [02-流式对话界面.md](02-流式对话界面.md)

## 7. 总结

| 模块 | 交付物 | 关键点 |
|------|--------|--------|
| 后端契约 | `demo/demo04/event/AgentEvent.java` | sealed 三事件起步（增量长出）+ `@JsonTypeInfo` 自动 type（round-trip 实测） |
| 后端业务 | `ChatService` + `ChatController` | `stream().content()` → `.<AgentEvent>map` 类型见证 → SSE id 行 = 事件 id |
