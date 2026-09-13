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
| **新增了什么需求** | 一条能跑的流式对话链路：输入消息 → 后端调 LLM → 前端逐 token 打字机输出、可取消、失败可重试 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 参考后端：`ChatController`（薄壳）→ `ChatService`（业务）→ `ChatClient.stream()` → SSE；前端：`services/sse.ts`（fetch+RS）→ `useChatStream`（useState）→ 组件 |
| **上一版痛点是什么** | **首迭代豁免**——v0 是起点，痛点是**将要暴露的**（§6） |

**本篇两条纪律**（贯穿全项目）：

① **契约先行**：`types/events.ts`（TS 联合）与 `demo.demo04.event.AgentEvent`（Java sealed）是同一份事件协议的两面（定义见 [00 §6.5]），v1 就按事件协议解析每一帧——迭代二接 thought/tool 事件时前端解析层**零改动**（ADR 04-01）。

② **零提前**：v1 只写 v1 用到的——不预装 react-router/zustand/query（迭代一才装）、不建空占位组件、后端不接记忆与工具。后续需要的，到那一步再加。

**本篇结束时你会建成的结构总览**（**代码按步骤逐步出现，不要提前抄**）：

```
agent-console-backend/                        # 参考后端：独立 Maven 工程（00 §6.1 的 pom）
└── src/main/
    ├── java/demo/demo04/                     # 单包根（归档口径双层落位，终态树见 00 §6.2.1）
    │   ├── ApplicationDemo04.java            # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
    │   ├── event/                            # 第二层·事件域：前后端事件协议单一来源
    │   │   └── AgentEvent.java               # 步骤 2：事件契约（sealed 12 事件 + record 载荷同文件收口）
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

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo04 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo04.class, args);
    }
}
```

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

```失败排查：端口还是 8080 → profile 没生效，检查 `active: demo04` 与文件名 `application-demo04.yaml` 是否逐字一致。

---

### 步骤 2：事件契约双面落地（12 事件单一来源）

**为什么**：SSE 链路的每一帧 `data` 都是一段事件 JSON——没有契约，前后端就各拼各的字符串，协议漂移无法在编译期发现。`AgentEvent` 就是干这个的（**架构角色**：前后端事件协议的单一来源，Java sealed 闭合联合与 TS 可辨识联合同构）。**为什么此刻**：步骤 3 的 SSE 流每一帧都要发它，契约必须先于流存在。**为什么这么写**：① `sealed` + `permits` 让编译器强制穷尽所有事件类型——新增事件漏改一处编译不过；② 每个事件 record **不带** `type` 字段，而是接口级 `@JsonTypeInfo(property = "type")`——序列化时自动插入 type（12 个 record 手写 type 是重复且易漏，注解一处生效）；③ v1 只发 token/round_end/error 三种，但契约**一次写全 12 种**（契约文件是"单一来源"，一次落地、按迭代消费，见 [00 §8.2] 账本）。注解方案已对本地 jar 做 round-trip 实测：序列化产出 `{"type":"token","id":1,...}`、读回按 type 正确分派。

`demo/demo04/event/AgentEvent.java`（Java 侧契约，完整文件照抄）：

```java
package demo.demo04.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.Map;

/**
 * 事件契约（单一来源，与前端 types/events.ts 一一映射，定义见 00 §6.5）。
 * sealed + permits：新增事件类型时编译器强制穷尽所有 switch——与 TS 可辨识联合同构。
 * @JsonTypeInfo：序列化自动带 type 字段（前端可辨识联合的依据），id 单调递增供断点恢复。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(name = "round_start", value = RoundStart.class),
        @JsonSubTypes.Type(name = "thought_start", value = ThoughtStart.class),
        @JsonSubTypes.Type(name = "thought_delta", value = ThoughtDelta.class),
        @JsonSubTypes.Type(name = "thought_end", value = ThoughtEnd.class),
        @JsonSubTypes.Type(name = "tool_start", value = ToolStart.class),
        @JsonSubTypes.Type(name = "tool_progress", value = ToolProgress.class),
        @JsonSubTypes.Type(name = "tool_end", value = ToolEnd.class),
        @JsonSubTypes.Type(name = "approval_request", value = ApprovalRequest.class),
        @JsonSubTypes.Type(name = "approval_resolved", value = ApprovalResolved.class),
        @JsonSubTypes.Type(name = "token", value = Token.class),
        @JsonSubTypes.Type(name = "round_end", value = RoundEnd.class),
        @JsonSubTypes.Type(name = "error", value = ErrorEvent.class)
})
public sealed interface AgentEvent permits
        RoundStart, ThoughtStart, ThoughtDelta, ThoughtEnd,
        ToolStart, ToolProgress, ToolEnd,
        ApprovalRequest, ApprovalResolved,
        Token, RoundEnd, ErrorEvent {

    long id();   // 会话级单调递增：断线恢复去重依据（迭代三启用）

    long ts();   // 毫秒时间戳
}

record RoundStart(long id, long ts, String roundId) implements AgentEvent {}
record ThoughtStart(long id, long ts, String thoughtId) implements AgentEvent {}
record ThoughtDelta(long id, long ts, String thoughtId, String content) implements AgentEvent {}
record ThoughtEnd(long id, long ts, String thoughtId) implements AgentEvent {}
record ToolStart(long id, long ts, String toolCallId, String name,
                 Map<String, Object> args, Integer parallelGroup) implements AgentEvent {}
record ToolProgress(long id, long ts, String toolCallId, String message) implements AgentEvent {}
record ToolEnd(long id, long ts, String toolCallId, String status,
               String resultPreview, long durationMs) implements AgentEvent {}
record ApprovalRequest(long id, long ts, String approvalId, String toolCallId,
                       String action, String reason, String riskLevel) implements AgentEvent {}
record ApprovalResolved(long id, long ts, String approvalId, boolean approved) implements AgentEvent {}
record Token(long id, long ts, String content) implements AgentEvent {}
record RoundEnd(long id, long ts, String roundId,
                TokenUsage usage, String finishReason) implements AgentEvent {}
record ErrorEvent(long id, long ts, String code, String message, boolean recoverable) implements AgentEvent {}
record TokenUsage(int promptTokens, int completionTokens) {}
```

> 注：Jackson 3（Boot 4.1 的 `tools.jackson`）的多态注解仍在 `com.fasterxml.jackson.annotation` 包（本地 jackson-annotations 2.21 jar 实证；databind 3.1.4 的 pom 注释原文"Annotations remain at Jackson 2.x group id"）。`include()` 默认 `As.PROPERTY`，所以只需显式给 `use` 与 `property`。

> **TS 侧由前端统一生成时从下方 Java sealed 契约推导**（要求已写入 08 篇统一提示词）——契约的单一来源就是 `AgentEvent.java`。

**✅ 立即验证**：

```bash
# 后端（agent-console-backend 目录）：
mvn compile
# 预期输出末行：
# BUILD SUCCESS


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

import demo.demo04.event.AgentEvent;
import demo.demo04.event.ErrorEvent;
import demo.demo04.event.RoundEnd;
import demo.demo04.event.Token;
import demo.demo04.event.TokenUsage;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** 对话业务：v1 全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private static final String SYSTEM_PROMPT = "你是企业内部知识助手，用中文简洁、准确地回答用户问题。";

    private final ChatClient.Builder chatClientBuilder;

    public ChatService(ChatClient.Builder chatClientBuilder) {
        this.chatClientBuilder = chatClientBuilder;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String sessionId, String message) {
        AtomicLong seq = new AtomicLong(0);                       // 本轮事件 id：单调递增
        String roundId = "r-" + UUID.randomUUID().toString().substring(0, 8);
        return chatClientBuilder.build()
                .prompt()
                .system(SYSTEM_PROMPT)
                .user(message)
                .stream()
                .content()                                        // Flux<String> 逐 token 增量
                .<AgentEvent>map(text -> new Token(seq.incrementAndGet(),
                        System.currentTimeMillis(), text))        // 类型见证：后面要拼 RoundEnd
                .concatWithValues(new RoundEnd(seq.incrementAndGet(), System.currentTimeMillis(),
                        roundId, new TokenUsage(0, 0), "stop"))   // v1 用量占位，迭代三接真实计量
                .onErrorResume(e -> Mono.just(new ErrorEvent(seq.incrementAndGet(),
                        System.currentTimeMillis(), "AGENT_ERROR",
                        String.valueOf(e.getMessage()), true)))
                .map(this::toSse);
    }

    /** SSE 包装：id 行 = 事件 id（迭代三断线恢复 Last-Event-ID 的依据）。 */
    private ServerSentEvent<AgentEvent> toSse(AgentEvent event) {
        return ServerSentEvent.<AgentEvent>builder(event)
                .id(String.valueOf(event.id()))
                .build();
    }
}
```

`demo/demo04/controller/ChatController.java`（薄壳：只转发，业务在 service）：

```java
package demo.demo04.controller;

import demo.demo04.event.AgentEvent;
import demo.demo04.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

/** 对话入口：最薄壳，只做参数接收与转发。 */
@RestController
@RequestMapping("/demo04/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    public record ChatRequest(String sessionId, String message) {}

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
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
| 3 | 前端可构建发布 | `npm run build` 零错误，`http://localhost:8081/demo04/` 打开无 Console 报错 | 步骤 1 / 7 |
| 4 | 流式可见 | 发送"你好"打字机逐组出现（成组 token，非每字符一次） | 步骤 7 |
| 5 | 契约双面 | `tsc -b` 与 `mvn compile` 双零错误；12 事件两翼逐一对齐 | 步骤 2 |
| 6 | 取消生效 | 流式中点"停止"立即定格、无错误横幅 | 步骤 8 |
| 7 | 无乱码 | 长中文完整输出（`TextDecoder stream:true` 生效） | 步骤 8 |
| 8 | 失败可重试 | 后端停掉 → 错误横幅 + 重试按钮；重试重发上一条消息 | 步骤 8 |

**本迭代明确不做**：会话持久化、多会话、工具可视化、断线恢复、用量展示（v1 的 `usage` 是占位 0，迭代三接真实计量）。

## 5. ADR 演进决策

### ADR 04-01：契约先行——v1 即全量 12 事件双面落地，而非只写用到的三种
- **决策**：`AgentEvent`（sealed）与 `types/events.ts`（联合）v1 就写全 12 种事件；Java 侧用接口级 `@JsonTypeInfo` 自动产出 type 字段，Controller 从第一天返回 `Flux<ServerSentEvent<AgentEvent>>`
- **取舍理由**：事件 record 不手写 type 字段（12 处重复易漏），注解一处生效、序列化实测产出 `{"type":"token",...}`；迭代二接 thought/tool 事件时**前端解析层零改动**。若 v1 只写三种，迭代二要同时补契约两翼并重测解析，违背"契约单一来源"（[00 §6.5]）

### ADR 04-02：取消用 AbortController + ref，AbortError 静默分流
- **决策**：`abortRef` 存控制器；`onError` 里 `err.name === 'AbortError'` 直接 return
- **取舍理由**：主动取消是正常操作路径，不是故障；进错误态会吓到用户（[教程 01-WebFlux与响应式编程/07-WebFlux测试与性能调优 §2]）

## 6. v1 的痛点（驱动迭代一）

跑通之后立刻能感到的痛：

1. **刷新即失忆**——对话全在内存 state，没有会话概念
2. **单会话枷锁**——`sessionId` 写死 `'demo'`，用户提第二个不相关的问题，上下文互相污染
3. **useState 拥挤**——再加两个状态（工具、审批）这个 Hook 就会失控
4. **消息区裸奔**——只有"本轮"输出区，没有历史列表、没有 TanStack Query 的缓存与分页

这些痛点正是迭代一"多会话 + 三层状态"的需求来源。→ [02-流式对话界面.md](02-流式对话界面.md)

## 7. 总结

| 模块 | 交付物 | 关键点 |
|------|--------|--------|
| 后端契约 | `demo/demo04/event/AgentEvent.java` | sealed 12 事件 + `@JsonTypeInfo` 自动 type（round-trip 实测） |
| 后端业务 | `ChatService` + `ChatController` | `stream().content()` → `.<AgentEvent>map` 类型见证 → SSE id 行 = 事件 id |
| 前端契约 | `src/types/events.ts` | 与 Java 契约逐字段对齐，改协议先改两翼 |
| 前端连接 | `services/sse.ts` | fetch+RS、parseSSE + remainder 缓冲、单帧坏数据不崩流 |
| 前端流式层 | `hooks/useChatStream.ts` | rAF 批量缓冲（每帧一次渲染）、AbortError 分流、卸载清理 |
| 前端组件 | ChatInput / LiveOutput / ErrorBanner / App | 受控输入 + 流式取消 + 错误重试 |
