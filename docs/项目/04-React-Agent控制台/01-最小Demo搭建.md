# 项目 04：React Agent 控制台 — 01-最小 Demo 搭建：第一条流式链路

> **定位**：从零搭起参考后端 + agent-console 前端两套工程，跑通第一条"输入 → SSE → 打字机输出"链路。本篇只有单会话、无历史、无工具可视化——**刻意保持最小**，为后续迭代留足演进空间。**本篇是全项目「学习态」的锚点：后端一个包 `demo.demo04`、单应用、端口 8081、单 profile `demo04`**（与 [00-需求分析与架构设计 §6.2] 一致）。
>
> **本篇组织 = 步骤流**：8 个步骤，每步一小段代码（每块 ≤50 行）+ `✅ 立即验证`（后端 curl + 预期输出；前端 tsc 编译 + 浏览器操作）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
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
agent-console/                                # 前端：Vite + React 19 + TS（产物直出 ../agent-console-backend，自身无 dist/）
└── src/
    ├── types/events.ts                       # 步骤 2：事件契约 TS 侧（与 Java 逐一对齐）
    ├── services/sse.ts                       # 步骤 4：fetch+RS 消费 SSE + 帧解析
    ├── hooks/useChatStream.ts                # 步骤 5：本地流式层（rAF 批量缓冲 + 取消）
    ├── components/                           # 步骤 6：ChatInput / LiveOutput / ErrorBanner
    ├── App.tsx                               # 步骤 7：根组件接线
    └── main.tsx                              # 步骤 7：应用入口
```

## 2. 动手前：工程基线确认（2 分钟）

- 本机已装 Node ≥ 18 与 JDK 21，Maven 可用
- 参考后端工程已按 [00 §6.1] 建好 `pom.xml`（spring-boot-starter-parent 4.1.0 + spring-ai-bom 2.0.0 + spring-boot-starter-webflux + spring-ai-starter-model-openai）
- `DEEPSEEK_API_KEY` 已准备（不落明文，走 `.env` 或环境变量）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：两套工程骨架跑起来

**为什么**：后端配置用**两段式**——`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo04.yaml`。**profile 名必须与配置文件名逐字一致**，否则配置整份不生效。启动类放包根 `demo.demo04`，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = Bean 全失踪，单工程多包组织最常见翻车点）。前端此刻只需要 Vite 脚手架 + 产物直出后端 static 的构建配置——react-router/zustand/query 迭代一才用，现在装了就是违反零提前。**本项目不用 Vite dev server**（无 HMR）：前端验证节奏一律 = `npm run build`（tsc 检查 + 产物直出）→ 浏览器刷新 `http://localhost:8081/demo04/`。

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

前端脚手架（在仓库同级目录执行）：

```bash
npm create vite@latest agent-console -- --template react-ts
cd agent-console && npm install
```

`agent-console/vite.config.ts`（整文件替换模板默认内容——绿地口径，免逐行★；**方案 B 形态**：产物直出后端 static，无 dev server/无代理，配置出处见 [00 §6.4]）：

```ts
// vite.config.ts —— 产物直出后端 static（单进程同源）
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  base: '/demo04/',   // 资源引用前缀——产物挂在 /demo04/ 路径下，不设则 js/css 404
  build: {
    outDir: '../agent-console-backend/src/main/resources/static/demo04',
    emptyOutDir: true,   // 每次构建自动清旧产物
  },
});
```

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

```bash
# 终端 2（前端，agent-console 目录）——首次构建，产物直出后端 static/demo04/：
npm install && npm run build
```

预期输出（末尾）：

```
  vite v6.3.5 building for production...
  ✓ built in 1.2s
```

浏览器打开 `http://localhost:8081/demo04/` 能看到 Vite 模板欢迎页（App 还是模板默认内容，步骤 7 替换）——页面由后端 8081 托管，这就是方案 B 的"单进程同源"形态。

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo04` 与文件名 `application-demo04.yaml` 是否逐字一致；`/demo04/` 打开 404 → vite 的 `base` 或 `outDir` 抄错（产物应出现在 `agent-console-backend/src/main/resources/static/demo04/index.html`）；构建报 Node 版本错 → Node 低于 18。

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

`agent-console/src/types/events.ts`（TS 侧契约，完整文件照抄——与上面 12 个 record 逐一对齐）：

```ts
// types/events.ts —— 前后端事件契约的 TypeScript 侧（单一来源）
// 与后端 AgentEvent sealed interface 一一映射；id 单调递增，供断点恢复去重。

export interface BaseEvent {
  id: number;      // 会话级单调递增
  ts: number;      // 毫秒时间戳
}

export type AgentEvent =
  // —— Agent 生命周期 ——
  | (BaseEvent & { type: 'round_start'; roundId: string })
  // —— 思考过程（默认折叠渲染，迭代二接入）——
  | (BaseEvent & { type: 'thought_start'; thoughtId: string })
  | (BaseEvent & { type: 'thought_delta'; thoughtId: string; content: string })
  | (BaseEvent & { type: 'thought_end'; thoughtId: string })
  // —— 工具调用（迭代二接入）——
  | (BaseEvent & {
      type: 'tool_start';
      toolCallId: string;
      name: string;
      args: Record<string, unknown>;        // 后端已脱敏
      parallelGroup?: number;               // 同组并行工具，前端排成一行
    })
  | (BaseEvent & { type: 'tool_progress'; toolCallId: string; message: string })
  | (BaseEvent & {
      type: 'tool_end';
      toolCallId: string;
      status: 'success' | 'error';
      resultPreview?: string;               // 截断的结果摘要，不是完整数据
      durationMs: number;
    })
  // —— HITL 审批（迭代二/三接入）——
  | (BaseEvent & {
      type: 'approval_request';
      approvalId: string;
      toolCallId: string;
      action: string;
      reason: string;
      riskLevel: 'medium' | 'high';
    })
  | (BaseEvent & { type: 'approval_resolved'; approvalId: string; approved: boolean })
  // —— 输出与终结（v1 消费）——
  | (BaseEvent & { type: 'token'; content: string })
  | (BaseEvent & {
      type: 'round_end';
      roundId: string;
      usage: { promptTokens: number; completionTokens: number };
      finishReason: 'stop' | 'tool_loop_budget' | 'cancelled' | 'awaiting_approval' | 'error';
    })
  | (BaseEvent & { type: 'error'; code: string; message: string; recoverable: boolean });
```

**✅ 立即验证**：

```bash
# 后端（agent-console-backend 目录）：
mvn compile
# 预期输出末行：
# BUILD SUCCESS

# 前端（agent-console 目录）：
npx tsc -b
# 预期：无任何输出（零类型错误即成功）
```

失败排查：Java 编译找不到 `JsonSubTypes` → 注解 import 写成了 `tools.jackson.*`（多态注解在 `com.fasterxml.jackson.annotation`）；TS 报联合类型错误 → 字段名大小写抄错（`toolCallId` 驼峰）或 `parallelGroup` 可空性漏 `?`。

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

### 步骤 4：前端 SSE 消费封装（fetch + ReadableStream）

**为什么**：浏览器原生 `EventSource` 只支持 GET、不能带 POST body 与自定义头——对话请求必须 POST，所以用 `fetch` + `ReadableStream` 自研封装（ADR 见 [00 §2 选型表]）。`services/sse.ts` 是**架构角色**为"连接层"的唯一文件（**为什么此刻**：后端 SSE 已通，前端需要一个不依赖 React 的纯函数层把它读进来）；**为什么这么写**：① `TextDecoder(stream: true)` 处理跨 chunk 的多字节中文——一个"你"字的两半落在两个 chunk 里也能正确解码；② `parseSSE` 按"空行分隔帧、`data:` 行拼接"解析，**半条事件留到下一个 chunk**（remainder 缓冲）——这是流解析最常见的翻车点；③ 单帧 JSON 解析失败只跳过该帧，流不整体崩溃；④ 帧解析是模块内私有函数，外界只认识 `streamChat`——暴露面最小。

`agent-console/src/services/sse.ts`（完整文件）：

```ts
// services/sse.ts —— fetch + ReadableStream 消费 SSE
import type { AgentEvent } from '../types/events';

export interface StreamHandlers {
  onEvent: (event: AgentEvent) => void;
  onDone: () => void;
  onError: (error: Error) => void;
}

export async function streamChat(
  request: { sessionId: string; message: string },
  handlers: StreamHandlers,
  signal: AbortSignal,
): Promise<void> {
  const response = await fetch('/demo04/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' },
    body: JSON.stringify(request),          // 契约对象经序列化产出，不手写 JSON 字符串
    signal,
  });
  if (!response.ok || !response.body) {
    throw new Error(`HTTP ${response.status}`);
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder('utf-8'); // stream:true 处理跨 chunk 多字节中文
  let buffer = '';

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const { parsed, remainder } = parseSSE(buffer);
    buffer = remainder;                     // 半条事件留到下一个 chunk
    for (const event of parsed) handlers.onEvent(event);
  }
  handlers.onDone();
}

/** SSE 帧切分：事件以空行分隔；data: 行拼接后反序列化为 AgentEvent。 */
function parseSSE(buffer: string): { parsed: AgentEvent[]; remainder: string } {
  const parsed: AgentEvent[] = [];
  const frames = buffer.split('\n\n');
  const remainder = frames.pop() ?? '';     // 最后一段可能不完整，留待下个 chunk
  for (const frame of frames) {
    let data = '';
    for (const line of frame.split('\n')) {
      if (line.startsWith(':')) continue;               // 心跳注释行
      if (line.startsWith('data:')) data += line.slice(5).trim();
    }
    if (data) {
      try {
        parsed.push(JSON.parse(data) as AgentEvent);
      } catch {
        // 单帧坏数据忽略——流不能因一帧坏数据整体崩溃
      }
    }
  }
  return { parsed, remainder };
}
```

**✅ 立即验证**：

```bash
npx tsc -b
# 预期：无任何输出（零类型错误）
```

失败排查：tsc 报 `parseSSE` 未使用 → 函数签名或调用处抄漏；报 fetch 类型错误 → `lib` 缺 `"DOM"`（tsconfig 按 [00 §6.4] 配置）。

---

### 步骤 5：useChatStream Hook（本地流式层）

**为什么**：组件不该直接认识 fetch——需要一个 Hook 把"连接事件流"翻译成"UI 状态"。**架构角色**：本地流式层（`text`/`status`/`error` 三态 + 发送/取消两个动作）。**为什么此刻**：连接层（步骤 4）就绪，渲染组件（步骤 6）需要状态来源，Hook 是两者的翻译官。**为什么这么写**：① token 高频到达，若每个 token 都 setState 一次，React 会按 token 频率连坐渲染——先攒进 `pendingRef`，`requestAnimationFrame` 每帧最多 flush 一次渲染（这是迭代一"三层状态"中本地层的雏形）；② 取消用 `AbortController` 存 ref，`AbortError` 在 `onError` 里静默分流——主动取消是正常操作路径，不是故障（ADR 04-02）；③ 卸载时 abort 连接 + 冲刷缓冲——StrictMode 双挂载下不泄漏连接；④ `sessionId` 写死 `'demo'` 是 v1 刻意最小，痛点在 §6 兑现。

`agent-console/src/hooks/useChatStream.ts`（完整文件）：

```ts
// hooks/useChatStream.ts —— v1：本地 useState 版；迭代一升级 reducer
import { useCallback, useEffect, useRef, useState } from 'react';
import { streamChat } from '../services/sse';
import type { AgentEvent } from '../types/events';

type Status = 'idle' | 'streaming' | 'done' | 'error';

export function useChatStream() {
  const [text, setText] = useState('');
  const [status, setStatus] = useState<Status>('idle');
  const [error, setError] = useState<string | null>(null);
  const abortRef = useRef<AbortController | null>(null);

  // rAF 批量缓冲：token 先进 ref，每帧最多一次渲染（防逐 token 连坐渲染）
  const pendingRef = useRef<string[]>([]);
  const rafRef = useRef<number | null>(null);

  const flush = useCallback(() => {
    if (rafRef.current !== null) { cancelAnimationFrame(rafRef.current); rafRef.current = null; }
    const chunk = pendingRef.current.join('');
    pendingRef.current = [];
    if (chunk) setText(prev => prev + chunk);
  }, []);

  const handleEvent = useCallback((e: AgentEvent) => {
    switch (e.type) {
      case 'token':
        pendingRef.current.push(e.content);
        if (rafRef.current === null) rafRef.current = requestAnimationFrame(flush);
        break;
      case 'round_end':
        flush();
        setStatus('done');
        break;
      case 'error':
        flush();
        setStatus('error');
        setError(e.message);
        break;
      // thought/tool/approval 等事件 v1 不渲染（迭代二/三接入），此处安全跳过
    }
  }, [flush]);

  const send = useCallback(async (message: string) => {
    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    setText(''); setStatus('streaming'); setError(null);
    try {
      await streamChat(
        { sessionId: 'demo', message },       // v1 单会话写死，迭代一引入多会话
        {
          onEvent: handleEvent,
          onDone: () => flush(),
          onError: err => {
            if (err.name === 'AbortError') return;   // 主动取消不是错误，静默分流
            flush(); setStatus('error'); setError(err.message);
          },
        },
        controller.signal,
      );
    } finally {
      if (abortRef.current === controller) abortRef.current = null;
    }
  }, [handleEvent, flush]);

  // 卸载清理：abort 连接 + 冲刷缓冲
  useEffect(() => () => { abortRef.current?.abort(); flush(); }, [flush]);

  return { text, status, error, send, cancel: () => abortRef.current?.abort() };
}
```

**✅ 立即验证**：

```bash
npx tsc -b
# 预期：无任何输出（零类型错误）
```

失败排查：tsc 报 switch 不可达/类型收窄错 → `e.type` 的 case 值与 events.ts 联合不一致（契约先行：先改契约再改消费）。

---

### 步骤 6：组件三件套（输入 / 输出 / 错误横幅）

**为什么**：UI 拆成三个纯展示组件（**架构角色**：只消费 props 渲染、只通过回调上报，不认识 fetch）。**为什么此刻**：状态层（步骤 5）就绪，只差渲染出口。**为什么这么写**：① `ChatInput` 受控输入 + Enter 发送、Shift+Enter 换行，流式中"发送"换位为"停止"——同一输入区承载两种状态，避免布局跳动；② 空内容守卫在组件层（`!input.trim()` 直接 return）；③ `LiveOutput` 流式时渲染光标 span；`ErrorBanner` 挂 `role="alert"`——错误必须可被读屏播报（a11y 的最小实践，进阶篇 08 展开）。

`agent-console/src/components/ChatInput.tsx`：

```tsx
import { useState } from 'react';

interface ChatInputProps {
  onSend: (text: string) => void;
  streaming: boolean;
  onCancel: () => void;
}

function ChatInput({ onSend, streaming, onCancel }: ChatInputProps) {
  const [input, setInput] = useState('');

  const submit = () => {
    if (!input.trim()) return;
    onSend(input.trim());
    setInput('');
  };

  return (
    <div className="chat-input">
      <textarea
        value={input}
        onChange={e => setInput(e.target.value)}
        onKeyDown={e => {
          if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); submit(); }
        }}
        placeholder="输入你的问题，Enter 发送，Shift+Enter 换行"
      />
      {streaming
        ? <button className="btn-stop" onClick={onCancel}>停止</button>
        : <button onClick={submit}>发送</button>}
    </div>
  );
}
export default ChatInput;
```

`agent-console/src/components/LiveOutput.tsx`：

```tsx
interface LiveOutputProps {
  text: string;
  status: 'idle' | 'streaming' | 'done' | 'error';
}

function LiveOutput({ text, status }: LiveOutputProps) {
  if (status === 'idle') return null;
  return (
    <div className="live-output">
      <pre className="answer-text">{text}</pre>
      {status === 'streaming' && <span className="caret" aria-hidden="true" />}
    </div>
  );
}
export default LiveOutput;
```

`agent-console/src/components/ErrorBanner.tsx`：

```tsx
interface ErrorBannerProps {
  message: string;
  onRetry: () => void;
}

function ErrorBanner({ message, onRetry }: ErrorBannerProps) {
  return (
    <div className="error-banner" role="alert">
      <span>{message}</span>
      <button onClick={onRetry}>重试</button>
    </div>
  );
}
export default ErrorBanner;
```

前端数据流（事件如何变成像素，步骤 7 联调时对照看）：

```mermaid
flowchart LR
    subgraph Net["连接层 services/sse.ts"]
        FETCH["fetch POST /demo04/chat"]
        PARSE["parseSSE<br/>帧切分 + 反序列化"]
    end
    subgraph Hook["本地流式层 useChatStream"]
        PEND["pendingRef token 缓冲"]
        RAF["requestAnimationFrame<br/>每帧最多一次 flush"]
        STATE["text / status / error"]
    end
    subgraph UI["组件层"]
        LIVE["LiveOutput 打字机"]
        BANNER["ErrorBanner"]
        INPUT["ChatInput"]
    end

    INPUT -- "send / cancel" --> FETCH
    FETCH --> PARSE
    PARSE -- "token 事件" --> PEND
    PARSE -- "error 事件 / HTTP 错误" --> BANNER
    PEND --> RAF --> STATE --> LIVE

    style Net fill:#e3f2fd
    style Hook fill:#fff9c4
    style UI fill:#e8f5e9
```

**✅ 立即验证**：

```bash
npx tsc -b
# 预期：无任何输出（零类型错误）
```

失败排查：tsc 抛 props 类型错 → `LiveOutputProps.status` 联合与 Hook 的 `Status` 字面量不一致（统一抄同一份字面量）。

---

### 步骤 7：页面接线与浏览器首次流式

**为什么**：把三件套接上 Hook（**架构角色**：`App` 是唯一认识 Hook 与组件两边的地方；`main.tsx` 挂载入口）。**为什么此刻**：所有零件就绪，只差装配。**为什么这么写**：① `lastMessageRef` 记住上一条消息——重试重发的是**用户原话**，从 state 里取会被新一轮流清空；② `main.tsx` 整文件替换模板版本、去掉 `index.css` 引用（模板自带的 `App.css`/`index.css`/`assets` 无人引用，可留可删，不进打包）；③ `index.html` 改语言与标题——`lang="zh-CN"` 是浏览器渲染与读屏的语言依据。

`agent-console/src/App.tsx`（整文件替换模板默认内容——相对脚手架基线整块全新，免逐行★，绿地口径）：

```tsx
import { useCallback, useRef } from 'react';
import ChatInput from './components/ChatInput';
import ErrorBanner from './components/ErrorBanner';
import LiveOutput from './components/LiveOutput';
import { useChatStream } from './hooks/useChatStream';

function App() {
  const { text, status, error, send, cancel } = useChatStream();
  const lastMessageRef = useRef('');

  const handleSend = useCallback((message: string) => {
    lastMessageRef.current = message;   // 记住上一条，供错误重试
    send(message);
  }, [send]);

  return (
    <div className="chat-page">
      <LiveOutput text={text} status={status} />
      {error && <ErrorBanner message={error} onRetry={() => send(lastMessageRef.current)} />}
      <ChatInput onSend={handleSend} streaming={status === 'streaming'} onCancel={cancel} />
    </div>
  );
}
export default App;
```

`agent-console/src/main.tsx`（整文件替换模板默认内容——绿地口径，免逐行★）：

```tsx
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
```

`agent-console/index.html`（改两处：`lang` 与 `<title>`——其余行与脚手架模板逐字一致）：

```html
<!doctype html>
<html lang="zh-CN">              <!-- ★ 本步修改：原为模板的 lang="en"——渲染与读屏的中文依据 -->
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
    <title>Agent 控制台</title>   <!-- ★ 本步修改：原为模板的 "Vite + React + TS" -->
  </head>
  <body>
    <div id="root"></div>
    <script type="module" src="/src/main.tsx"></script>
  </body>
</html>
```

**✅ 立即验证**（后端在跑即可——前端改动的发布节奏 = `npm run build` → 刷新浏览器）：

```bash
cd agent-console && npm run build   # 产物直出后端 static（yaml 的 file: static-locations 让改产物免重启后端）
```

1. 浏览器打开 `http://localhost:8081/demo04/`（强刷 Ctrl/Cmd+Shift+R 防旧缓存）：Vite 欢迎页被替换为 Agent 控制台（一个输入框 + 发送按钮），Console 无红色报错。
2. 在输入框连按 Enter（空内容）：不触发发送（`submit` 守卫生效）。
3. 输入"你好"发送：打字机逐组 token 出现；DevTools → Network → `demo04/chat` 显示为 POST 请求（页面与 API 同源直连，EventStream/流式响应面板可逐帧看到 `type":"token"` 数据），最后一帧 `round_end`，无错误横幅。

失败排查：页面空白 → `main.tsx` 挂载 id 与 `index.html` 的 `#root` 不一致；请求 404 → fetch 路径不是相对的 `/demo04/chat`；页面还是旧版 → 忘了重新 build 或浏览器缓存（强刷）；curl 通但页面不通 → 产物没落到 static/demo04（核对 vite outDir）。

---

### 步骤 8：v1 收口（取消 / 乱码 / 失败重试）

**为什么**：验收标准 §4 的后三条都依赖"异常路径"正确——正常路径通了只算一半。三项逐一操作确认（**为什么此刻**：这三条依赖步骤 5 的 `AbortError` 分流、步骤 4 的 `TextDecoder stream:true`、步骤 7 的 `lastMessageRef`，全部零件就位后才能收口）。

**✅ 立即验证**（三项浏览器操作序列）：

1. **取消生效**：发送一个长问题，输出中途点"停止"——输出立即定格，**无**错误横幅（AbortError 被静默分流）；Network 面板该请求状态变为 canceled。
2. **无乱码**：发送"请用三段话介绍向量数据库的原理"（长中文），输出完整无 `�` 乱码字符（跨 chunk 多字节解码正确）。
3. **失败可重试**：停掉后端进程（Ctrl+C），再发一条消息——出现错误横幅 + 重试按钮；重启后端（`mvn spring-boot:run`），点"重试"——重新流式输出，且发出的是**上一条**消息（`lastMessageRef` 生效）。

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 所有后端端点带 `/demo04` 前缀；前端 fetch 路径走相对 `/demo04/chat`（同源直连，无代理）；前端改动经 `npm run build` 发布到后端 static
- [ ] 后端包根 `demo.demo04`，启动类 `ApplicationDemo04` 在包根；`@RestController` 类名以 Controller 结尾
- [ ] 代码中零手写 JSON 字符串（请求体经 `JSON.stringify`、事件经 Jackson 序列化产出）
- [ ] `types/events.ts` 与 `AgentEvent` 契约逐字段一致（改协议先改契约两翼）
- [ ] 前端组件零直接 fetch（连接细节只在 `services/sse.ts`）

失败排查：点"停止"却弹错误横幅 → `AbortError` 分流分支漏抄（`err.name` 判断）；重试发出空消息 → 重试用的是 state 而非 `lastMessageRef`。

---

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
