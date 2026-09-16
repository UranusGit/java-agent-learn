# 项目 04：React Agent 控制台 — 01-最小 Demo 搭建：第一条流式链路

> **定位**：从零搭起**参考后端**，跑通第一条"消息进 → SSE 事件流出"链路（curl 逐帧验证）。本篇只有单会话、无历史、无工具可视化——**刻意保持最小**（v2 的四项生产态升级——落库/Redis/观测/预取——都不在本篇，按 [00 §6.1] 依赖节奏分别于 02/04 篇引入）。**本篇是全项目「学习态」的锚点：后端一个包 `demo.demo04`、单应用、端口 8081、单 profile `demo04`**（与 [00-需求分析与生产态架构 §6.2] 一致）。前端由 08 篇统一生成，不进本篇。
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
| **架构如何演进** | `ChatConfig`（装配）→ `ChatController`（薄壳）→ `ChatService`（业务）→ `ChatClient.stream()` → SSE 事件流 |
| **上一版痛点是什么** | **首迭代豁免**——v0 是起点，痛点是**将要暴露的**（§6） |

**本篇两条纪律**（贯穿全项目）：

① **契约单一来源 + 一次建满**：`demo.demo04.event.AgentEvent`（Java sealed）是事件协议唯一来源。事件契约在步骤 2 **一次建满 11 个文件**（接口 + 10 个 record——2026-09-13 用户终版裁定，[00 §6.5]）：纯数据协议先于消费存在，唯一例外是审批两种事件在 03 篇步骤 4 扩员，正好演示 sealed 扩员机制。

② **零提前（代码）+ 契约豁免（协议）**：除事件契约外，类/字段/依赖只在被用到的那一步出现。本篇后端不接记忆与工具——记忆是 02 篇的事，工具是 03 篇的事。

**本篇结束时你会建成的结构总览**（**代码按步骤逐步出现，不要提前抄**）：

```
agent-console-backend/                        # 参考后端：独立 Maven 工程（00 §6.1 的 pom）
└── src/main/
    ├── java/demo/demo04/                     # 单包根（归档口径双层落位，终态树见 00 §6.2.1）
    │   ├── ApplicationDemo04.java            # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
    │   ├── event/                            # 第二层·事件域：前后端事件协议单一来源（一类型一文件）
    │   │   ├── AgentEvent.java               # 步骤 2：sealed 接口 + 注解 + permits（声明中心，本步只放它认识的 10 个成员）
    │   │   ├── Token.java                    # 步骤 2：增量文本（v1 即消费）
    │   │   ├── RoundEnd.java                 # 步骤 2：轮次收尾 + finishReason（v1 即消费）
    │   │   ├── ErrorEvent.java               # 步骤 2：协议内错误（v1 即消费）
    │   │   ├── TokenUsage.java               # 步骤 2：用量载荷（非事件，被 RoundEnd 嵌套）
    │   │   ├── RoundStart.java               # 步骤 2：轮次开始（03 篇编排消费）
    │   │   ├── ThoughtStart.java             # 步骤 2：思考三连（03 篇编排消费）
    │   │   ├── ThoughtDelta.java             # 步骤 2：思考三连（03 篇编排消费）
    │   │   ├── ThoughtEnd.java               # 步骤 2：思考三连（03 篇编排消费）
    │   │   ├── ToolStart.java                # 步骤 2：工具三连（03 篇编排消费）
    │   │   ├── ToolProgress.java             # 步骤 2：工具三连（03 篇编排消费）
    │   │   └── ToolEnd.java                  # 步骤 2：工具三连（03 篇编排消费）
    │   ├── config/                           # 第一层：*Config 固定后缀（装配）
    │   │   └── ChatConfig.java               # 步骤 3：ChatClient Bean 统一装配点（02 篇在此挂记忆 advisor）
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

### 步骤 1：工程骨架跑起来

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

// 入口装置：起容器、起 Netty
import org.springframework.boot.SpringApplication;
// 三合一注解的来源包（自动配置+组件扫描+配置类）
import org.springframework.boot.autoconfigure.SpringBootApplication;

// 打在包根上 = 组件扫描覆盖 demo.demo04 全子树（放错包 = 所有 Bean 失踪）
// 命名规则 ApplicationDemoXX：包根 + 类名是全项目的两条命名锚点
@SpringBootApplication
public class ApplicationDemo04 {

    /** 整个进程的起点：run() 返回时应用已就绪（Netty 已监听 8081）。 */
    public static void main(String[] args) {
        // 传类对象：Spring 据此推断出扫描根 = demo.demo04
        SpringApplication.run(ApplicationDemo04.class, args);
        // 主方法到这结束——启动类不写任何业务
    }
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

### 步骤 2：事件契约一次建满（sealed 接口 + 10 个 record = 11 文件）

**为什么**：SSE 链路的每一帧 `data` 都是一段事件 JSON——没有契约，前后端就各拼各的字符串，协议漂移无法在编译期发现。`AgentEvent` 就是干这个的（**架构角色**：事件协议的单一来源，Java sealed 闭合联合）。**为什么此刻**：步骤 3 的 SSE 流每一帧都要发它，契约必须先于流存在。**为什么一次建满而不是随迭代扩员**（2026-09-13 用户终版裁定）：事件 record 是**纯数据协议**——没有逻辑、没有依赖，它的形态由"一轮 Agent 对话有哪些过程值得看见"这个设计问题决定，而这个问题现在就有完整答案（思考流/工具流/轮次/错误）；一次定盘让"改协议"从迭代内的隐式动作变成显式设计决策，也免去了三次扩员的重复机械劳动。**唯一例外**：审批两种事件（ApprovalRequest/ApprovalResolved）在 03 篇步骤 4 随挂起流扩员——保留一次真实的扩员操作，正好完整演示 sealed 契约的演进机制（[00 §6.5]）。

**为什么是 11 个文件（不是 1 个）**：Java 规定**一个 `.java` 文件最多只能有一个 `public` 顶层类型，且文件名必须与它同名**。契约要跨包被 `service/` 消费，每个类型都得是 `public`——所以 10 个 record 必须各自出文件（把它们全塞进 `AgentEvent.java` 并标 `public` 会直接编译不过；不标 `public` 则跨包不可见，`ChatService` 里 `new Token(...)` 报"找不到符号"）。代价是 11 个文件，换来的是**单事件单文件、加事件只需新建文件**，没有任何间接层。

`demo/demo04/event/AgentEvent.java`（**唯一定义注解与 permits 的文件**——它不认识 record 的实现细节，只声明"联合里有哪些成员"）：

```java
package demo.demo04.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * 事件契约（单一来源）。sealed + permits：扩员时编译器强制穷尽所有 switch。
 * @JsonTypeInfo：序列化自动带 type 字段，id 单调递增供断点恢复（04 篇启用）。
 * v1 消费 token/round_end/error 三种；其余七种在 03 篇事件编排中被消费（契约先行，消费随后）。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
// ↑ 接口级注解一处生效：所有实现 record 序列化自动多一个 type 字段
@JsonSubTypes({
        // ↑ 建立 type 值 → record 类的映射（发的时候写 type，收的时候按 type 还原）
        // ── 对话基本事件（v1 即消费）──
        @JsonSubTypes.Type(name = "token", value = Token.class),
        //   token = 增量文本：流式回答的主体
        @JsonSubTypes.Type(name = "error", value = ErrorEvent.class),
        //   error = 失败也进协议：前端不必区分"连接错"与"业务错"
        // ── 轮次事件（一轮的护栏起点与收尾）──
        @JsonSubTypes.Type(name = "round_start", value = RoundStart.class),
        //   round_start = 一轮的开始：前端据此重置上一轮临时状态
        @JsonSubTypes.Type(name = "round_end", value = RoundEnd.class),
        //   round_end = 一轮收尾：带用量与结束原因
        // ── 思考三连（thoughtId 串成一条完整思考）──
        @JsonSubTypes.Type(name = "thought_start", value = ThoughtStart.class),
        @JsonSubTypes.Type(name = "thought_delta", value = ThoughtDelta.class),
        @JsonSubTypes.Type(name = "thought_end", value = ThoughtEnd.class),
        // ── 工具三连（toolCallId 串成一次工具调用）──
        @JsonSubTypes.Type(name = "tool_start", value = ToolStart.class),
        @JsonSubTypes.Type(name = "tool_progress", value = ToolProgress.class),
        @JsonSubTypes.Type(name = "tool_end", value = ToolEnd.class)
})
// 名义上"接口 + 实现"要写两份名单（permit 与各个 record 的 implements），这是 sealed 的代价；
// 换来的是：任何 switch(event) 漏掉一种事件都编译不过——协议演进的安全性由编译器兜底。
public sealed interface AgentEvent permits
        // sealed：实现类只能是 permit 名单里的这几个；名单与上面 @JsonSubTypes 必须逐行对应
        Token, ErrorEvent,
        // ── 轮次 + 思考 + 工具：01 建满、03 编排消费 ──
        RoundStart, RoundEnd,
        // 思考/工具各自成对：Start-Delta-End / Start-Progress-End
        ThoughtStart, ThoughtDelta, ThoughtEnd,
        ToolStart, ToolProgress, ToolEnd {

    // 两个接口方法 = 所有事件都必须携带的公共字段，靠它们保证"任何一帧都能被定位与排序"
    // id = 会话级单调递增：断线恢复去重依据（迭代三启用）
    long id();

    // ts = 毫秒时间戳（04 篇游标分页与事件追赶都靠它排序）
    long ts();
}
```

**10 个事件 record，各自一个文件**（每个都是 `public record` 单文件；命名成对：每种"开始"必有"结束"，前端据此开/闭折叠块，不必自己维护状态机）。

`demo/demo04/event/Token.java`（增量文本事件——流式回答的主体）：

```java
package demo.demo04.event;

/**
 * 增量文本事件：一条 = 模型吐出的一个片段（不是整段回答）。
 * id/ts 由生产者赋值；前端按 id 去重、按到达顺序 append。
 */
public record Token(long id, long ts, String content) implements AgentEvent {}
// content 是增量片段而非全量：前端 append 而非替换（与 ThoughtDelta 同语义）。
// 注意本文件没有 type 字段——type 由接口上的 @JsonTypeInfo 在序列化时插入，不用手写。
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

`demo/demo04/event/RoundStart.java`（一轮的护栏起点）：

```java
package demo.demo04.event;

/**
 * 轮次开始事件：一轮对话的第一个事件，护栏起点——
 * 前端收到它才清空上一轮的"生成中"临时状态，避免断流残影。
 */
public record RoundStart(long id, long ts, String roundId) implements AgentEvent {}
// roundId 把"这一轮"的所有事件串起来：同一轮的 token/thought/tool 都带同一个 roundId。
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
// finishReason：stop=正常结束（03 篇会加 awaiting_approval、04 篇加 length 截断）。
```

`demo/demo04/event/ThoughtStart.java`（思考流的开头）：

```java
package demo.demo04.event;

/**
 * 思考开始事件：与 ThoughtDelta/ThoughtEnd 靠同一个 thoughtId 串成一条完整思考。
 */
public record ThoughtStart(long id, long ts, String thoughtId) implements AgentEvent {}
// 同轮可能有多条思考，所以必须成对标记——只靠"下一条 thought_start"来断句会出错。
```

`demo/demo04/event/ThoughtDelta.java`（思考的增量文本）：

```java
package demo.demo04.event;

/**
 * 思考增量事件：content 是片段而非全量，前端 append 而非替换（与 Token 同语义）。
 */
public record ThoughtDelta(long id, long ts, String thoughtId, String content) implements AgentEvent {}
```

`demo/demo04/event/ThoughtEnd.java`（思考流收尾）：

```java
package demo.demo04.event;

/**
 * 思考结束事件：前端据此把该 thoughtId 的折叠块从"生成中"切换为"已完成"。
 */
public record ThoughtEnd(long id, long ts, String thoughtId) implements AgentEvent {}
```

`demo/demo04/event/ToolStart.java`（工具调用发起——**注意它引入了 `java.util.Map`**）：

```java
package demo.demo04.event;

import java.util.Map;                                          // 工具事件要带结构化参数

/**
 * 工具调用发起事件：一次工具调用的开头，带参数与并行组标记。
 */
public record ToolStart(long id, long ts, String toolCallId, String name,
                        Map<String, Object> args, Integer parallelGroup) implements AgentEvent {}
// toolCallId 是这次工具调用的唯一键：tool_progress/tool_end 靠它归位到同一张工具卡片。
// args 由后端产出（脱敏责任在后端单点，见 03 篇验收）；
// parallelGroup 为 null 表示串行，非 null 时同组工具在前端分行展示（本项目演示均为 null）。
```

`demo/demo04/event/ToolProgress.java`（执行期的中间态推送）：

```java
package demo.demo04.event;

/**
 * 工具执行进展事件：真实系统里用它报告"已翻到第 3 页"这类进展，避免长任务看着像卡死。
 */
public record ToolProgress(long id, long ts, String toolCallId, String message) implements AgentEvent {}
```

`demo/demo04/event/ToolEnd.java`（工具执行完毕——带后端实测耗时）：

```java
package demo.demo04.event;

/**
 * 工具执行结束事件：status 为 success/failed，durationMs 由后端实测（不靠前端估）。
 */
public record ToolEnd(long id, long ts, String toolCallId, String status,
                      String resultPreview, long durationMs) implements AgentEvent {}
// durationMs 用 System.nanoTime 差值算出：工具耗时的真相源在服务端，前端只负责展示。
// resultPreview 是截断后的预览（完整结果不进事件流，避免大载荷刷屏）。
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

> 这十一个文件里**只有 `AgentEvent.java` 带注解**——`@JsonTypeInfo`/`@JsonSubTypes` 挂在接口上，对全部实现一次性生效；十个 record 各自保持"纯数据"，不重复写注解。

> 注：Jackson 3（Boot 4.1 的 `tools.jackson`）的多态注解仍在 `com.fasterxml.jackson.annotation` 包（本地 jackson-annotations 2.21 jar 实证）。`include()` 默认 `As.PROPERTY`，所以只需显式给 `use` 与 `property`。

> **TS 侧由前端统一生成时从上方 Java sealed 契约推导**（要求已写入 08 篇统一提示词）——契约的单一来源就是 `AgentEvent.java`。

**✅ 立即验证**：

```bash
# 后端（agent-console-backend 目录）：
mvn compile
# 预期输出末行：
# BUILD SUCCESS
```

失败排查：Java 编译找不到 `JsonSubTypes` → 注解 import 写成了 `tools.jackson.*`（多态注解在 `com.fasterxml.jackson.annotation`）；sealed 编译错 → `permits` 名单与 record 文件名/`@JsonSubTypes` 三处任一不一致（新建 record 时三处同步）。

---

### 步骤 3：后端对话闭环（ChatConfig 装配 → ChatService 业务 → ChatController 薄壳 → SSE）

**为什么**：平台要先把"一条消息进、一串事件出"跑通。四个角色各司其职：`ChatConfig` 是 **ChatClient 的统一装配点**（**为什么单独建它**：ChatClient 怎么造——挂哪些 advisor、挂哪些工具、用哪个模型——是全应用级的装配决策，收在一个 `@Bean` 方法里，后续每轮迭代往这一个方法里加东西，业务类只管注入现成的 `ChatClient` 用）；`ChatService` 持有全部对话业务（**架构角色**：构造 Prompt、调模型、把 token 流包装成事件流）；`ChatController` 是最薄壳（只做参数接收与转发，`/demo04/chat`）；`AgentEvent` 上一步已就位，这一步真正被消费。**为什么这么写**：① 业务类注入 `ChatClient` 而不是 `ChatClient.Builder`——装配的事归 `ChatConfig`，业务类拿到的是"配好的客户端"，不在业务里散落 `build()`；② `wrap()` 私有助手统一把事件包成 SSE 帧——它顺带解决了类型提升问题：`wrap` 的返回类型是 `ServerSentEvent<AgentEvent>`，所以 `map(text -> wrap(new Token(...)))` 产出的就是目标流类型，与 `concatWithValues` 拼接不需要显式类型见证；③ `onErrorResume` 把异常也变成一条 `error` 事件——前端拿到的是**协议内**的失败，而不是连接层报错。

链路全景（本步验证的就是这条线）：

```mermaid
sequenceDiagram
    participant FE as 前端（浏览器）
    participant C as ChatController
    participant S as ChatService
    participant M as DeepSeek（OpenAI 协议）

    FE->>C: POST /demo04/chat（sessionId + message）
    C->>S: chat(sessionId, message) 纯转发
    S->>M: client.prompt().stream().content()
    loop 逐 token 增量
        M-->>S: 增量文本（Flux<String>）
        S-->>FE: SSE id:n + data 含 type=token 事件
    end
    S-->>FE: SSE id:n+1 + data 含 type=round_end 事件
    Note over FE: 流结束，flush 缓冲定格输出
```

`demo/demo04/config/ChatConfig.java`（新建——v1 只有"造出 client"一件事；02 篇在此挂记忆 advisor）：

```java
package demo.demo04.config;

// ChatClient 入口门面：Spring AI 的使用起点
import org.springframework.ai.chat.client.ChatClient;
// 装配两注解：@Configuration 声明配置类，@Bean 把方法返回值注册为容器单例
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ChatClient 统一装配点：全应用"怎么调模型"的决策都收在这一个 Bean 方法里
 * （挂 advisor、挂工具、选模型……），业务类只注入配好的 ChatClient。
 */
@Configuration
public class ChatConfig {

    /**
     * 参数注入的是自动配置好的 Builder（Spring AI 2.0.0 自动装配提供），拿它产出单例 client。
     * v1 零定制：默认模型/默认参数（模型名来自 application-demo04.yaml）；
     * 02 篇步骤 3 会在这里挂记忆 advisor——装配增量只改这一个方法。
     */
    // @Bean：把返回值注册为容器单例——ChatService 注入的就是它
    @Bean
    public ChatClient client(ChatClient.Builder builder) {
        // v1 零定制直接产出；02 篇在这里挂记忆 advisor
        return builder.build();
    }
}
```

`demo/demo04/service/ChatService.java`（单实现直接写类，不建接口）：

```java
package demo.demo04.service;

// ── 本项目契约：步骤 2 刚建的那个 sealed 联合（事件是这一层的"产品"）──
// 事件包用通配 import：这一层的"产品"就是全部事件类型，逐个罗列没有信息量
import demo.demo04.event.*;

// ── 框架与响应式基础：ChatClient=注入装配好的客户端（装配决策在 ChatConfig）、
//    ServerSentEvent=SSE 帧类型（一个 data 载荷 + 可选 id/event/retry 行）、
//    @Service=声明为业务组件由组件扫描装配 ──
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

// 响应式两类容器：Flux=0..N（一条对话流）、Mono=0..1（错误兜底时"吐一条事件"）
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

// JDK 基础：UUID 生成轮次标识；AtomicLong 做并发安全计数器（多个请求共享 service 实例，普通 long 会丢更新）
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** 对话业务：v1 全部对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    /** 系统提示词：v1 写死为常量——因为它此刻只有一个调用点。后续迭代要按场景变化时，再上提到配置。 */
    private static final String SYSTEM_PROMPT = "你是企业内部知识助手，用中文简洁、准确地回答用户问题。";

    private final ChatClient client;

    // 构造器注入：字段 final，构造完就不会再变
    public ChatService(ChatClient client) {
        this.client = client;
    }

    /** 一轮对话 = 一条 SSE 事件流（返回 Flux 而非阻塞式结果：WebFlux 里请求线程即 EventLoop，不能等）。 */
    // sessionId 此刻只是透传参数（v1 不落地会话）——它的真正用途到 02 篇才兑现
    public Flux<ServerSentEvent<AgentEvent>> chat(String sessionId, String message) {
        // 先备好两样"每轮专属"的状态，再进模型调用链：
        // seq = 本轮事件 id，单调递增（04 篇升级为会话级，跨轮连续）
        AtomicLong seq = new AtomicLong(0);
        // roundId = 轮次标识：UUID 截 8 位够用且日志可读
        String roundId = "r-" + UUID.randomUUID().toString().substring(0, 8);
        // ↓↓↓ 以下一整条链都是"声明式"的：只是把加工流程描述出来，没有任何一行真正开始调模型 ↓↓↓
        return client.prompt()
                // 进入提示词构建链：系统提示词定义助手人设，每轮都要带
                .system(SYSTEM_PROMPT)
                // 用户消息：本轮真正要回答的问题
                .user(message)
                // v1 的灵魂：换成 .call() 就变阻塞式一次性返回
                .stream()
                // Flux<String> 逐 token 增量（不是整段回答）
                .content()
                // ↓↓↓ 从这里开始是"转换"：把模型吐的文本包成协议事件 ↓↓↓
                // 滤掉空增量：有些供应商会推空串帧，前端没必要见到
                .filter(text -> !text.isEmpty())
                // 每个增量包成一条 Token 事件——wrap 的返回类型已是 ServerSentEvent<AgentEvent>，
                // 所以这里不需要显式类型见证（旧写法 .<AgentEvent>map 是没有 wrap 时的补偿）
                .map(text -> wrap(new Token(seq.incrementAndGet(),
                        System.currentTimeMillis(), text)))
                // 收尾事件拼在流末尾：用量 v1 占位 0；finishReason="stop"=正常收尾
                .concatWithValues(wrap(new RoundEnd(seq.incrementAndGet(),
                        System.currentTimeMillis(), roundId,
                        new TokenUsage(0, 0), "stop")))
                // 兜底：把异常也变成协议内的一条事件——前端只认事件，不必认连接层错误
                .onErrorResume(e -> Mono.just(wrap(new ErrorEvent(seq.incrementAndGet(),
                        System.currentTimeMillis(), "AGENT_ERROR",
                        // String.valueOf：message 可能为 null，转成 "null" 保协议字段完整
                        String.valueOf(e.getMessage()), true))));
        // 方法返回时流还没跑：真正开始执行在框架订阅它的那一刻（响应式的"声明/执行分离"）
    }

    /** SSE 包装：id 行 = 事件 id（迭代三断线恢复 Last-Event-ID 的依据）。 */
    private ServerSentEvent<AgentEvent> wrap(AgentEvent event) {
        // 载荷直接进 builder：序列化时带上 type 字段
        return ServerSentEvent.<AgentEvent>builder(event)
                // id 行独立于 data：浏览器 EventSource 断线重连会自动带上它
                .id(String.valueOf(event.id()))
                // 不写 .data(event)：构造器已把 event 作为载荷传入
                .build();
    }
}
```

`demo/demo04/controller/ChatController.java`（薄壳：只转发，业务在 service）：

```java
package demo.demo04.controller;

// 薄壳只认识两个 demo 包下的东西：契约（做方法返回类型）与被调用的业务类——只出现这两个就对了
import demo.demo04.event.AgentEvent;
import demo.demo04.service.ChatService;

// Spring Web 四件套 + 一个常量：类级路由 / 方法级路由 / 请求体绑定 / 控制器标识
// MediaType=produces 引用它的常量 TEXT_EVENT_STREAM_VALUE；ServerSentEvent=每个流元素包成它才带得上 id 行；
// PostMapping=POST 语义（发消息是有副作用的写操作，不用 GET）；RequestBody=请求体绑定（JSON → ChatRequest record）
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
// 注解同包不同职：方法级路由 + 请求体绑定
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
// RequestMapping=类级路由前缀；RestController=返回值直接序列化进响应体
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// 返回值也是 Flux：Controller 不阻塞、不 collect，直接把流交还框架
import reactor.core.publisher.Flux;

/** 对话入口：最薄壳，只做参数接收与转发。 */
@RestController
// 路由前缀统一带项目号，与前端同源部署时不会撞车
@RequestMapping("/demo04/chat")
public class ChatController {

    // 构造器注入而非字段注入：依赖不可变、可替换；字段名收短为 chat（调用处读起来是"聊天服务.chat(...)"）
    private final ChatService chat;

    public ChatController(ChatService chat) {
        // 只有这一个依赖——多了就该怀疑业务漏在壳里
        this.chat = chat;
    }

    // 声明产出 text/event-stream：客户端据此按 SSE 解析
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
        // 只转发：返回的是尚未订阅的 Flux（此处没有阻塞、没有等模型返回任何字节）
        return chat.chat(request.sessionId(), request.message());
    }

    /** 请求体 record 内嵌本类收尾：只被本类用作 JSON 绑定，private 收窄可见性——
     *  Jackson 3 对 private 嵌套 record 反序列化实测可用（compact 构造器反射可达）。 */
    private record ChatRequest(String sessionId, String message) {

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

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo04` 包根）；401/模型错误 → `DEEPSEEK_API_KEY` 未 export；data 里没有 `type` 字段 → `@JsonTypeInfo` 注解漏抄（无注解时 record 序列化不带 type，前端将无法辨识事件）；注入报"找不到 ChatClient Bean" → `ChatConfig` 不在 `demo.demo04.config` 包（没被扫描）。

---

> **前端不在本篇生成**：前端在项目收官（08 篇末「前端统一生成提示词」）一次性生成——本篇提示词要求已并入该统一提示词的"v1 基础链路"部分。

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 | 验证步骤 |
|---|--------|------|---------|
| 1 | 后端可启动 | `mvn spring-boot:run` 后 Netty 监听 8081 | 步骤 1 |
| 2 | 后端 SSE | curl POST `/demo04/chat` 逐帧吐事件，每帧含 `type` 字段，末帧 `round_end` | 步骤 3 |
| 3 | 契约完整 | `mvn compile` 零错误；sealed 10 事件的 permits/JsonSubTypes/record 文件三处一致 | 步骤 2 |

**本迭代明确不做**：会话持久化（02 篇 MyBatis-Flex + H2）、Redis 事件流与配额（04 篇）、观测接入（02 篇）、预取/预消费（04 篇）、多会话、工具可视化、断线恢复、用量展示（v1 的 `usage` 是占位 0，04 篇接真实计量）。依赖也守零提前：本篇 pom 只有起步三件套（[00 §6.1]）。

## 5. ADR 演进决策

### ADR 04-01：契约单一来源 + 一次建满（2026-09-13 用户终版裁定）
- **决策**：`AgentEvent`（sealed）是事件协议唯一来源；事件契约**一次建满 11 文件**（接口 + 10 record，[00 §6.5]），审批两种事件 03·步4 扩员（保留一次真实扩员演示 sealed 演进机制）；接口级 `@JsonTypeInfo` 自动产出 type 字段
- **修订史**：v1 一次写全 12 种（早期方案）→ 增量长出、只定义被消费的事件（2026-09-13 上午裁定）→ **一次建满、审批随 03 篇扩员（2026-09-13 用户终版裁定，与手写代码实证一致）**。终版理由：事件 record 是纯数据协议（无逻辑无依赖），形态由"一轮 Agent 对话有哪些过程值得看见"这个设计问题决定，而答案现在就完整；协议一次定盘让改协议成为显式设计决策。演进安全性仍由编译器兜底（sealed + permits 穷尽），与"一次建满"不冲突
- **取舍理由（对被放弃的"增量长出"）**：增量长出的收益是"没人消费的代码不出现"（铁律五），代价是三次扩员的机械劳动 + 契约文件数在迭代间反复变动；对纯数据契约，这份收益小于代价——豁免的边界也因此在 [00 §6.5] 写死：**只有事件契约豁免，业务代码零豁免**

### ADR 04-02：取消语义 = AbortError 静默分流（前端——已移交统一生成，废止式保留）

## 6. v1 的痛点（驱动迭代一）

跑通之后立刻能感到的痛（后端侧）：

1. **对话无服务端形态**——sessionId 只是透传参数，服务端不记得任何会话，同一会话第二轮也失忆
2. **无历史**——消息不落任何地方，`GET` 历史无从谈起；重启进程一切归零（[00 §3.1] 管控分离的"状态外置"还没影子）
3. **链路不可查**——一条 curl 出问题，日志里没有 traceId 可 grep；模型/Token 观测为零（02 篇接 Observation 后 `[traceId,spanId]` 进日志）

这些痛点正是迭代一"会话模型 + 记忆 + 落库"的需求来源。→ [02-会话模型记忆与落库观测.md](02-会话模型记忆与落库观测.md)

## 7. 总结

| 模块 | 交付物 | 关键点 |
|------|--------|--------|
| 后端契约 | `demo/demo04/event/`（11 文件） | sealed 10 事件一次建满 + `@JsonTypeInfo` 自动 type（round-trip 实测）；审批 2 事件 03·步4 扩员 |
| 后端装配 | `demo/demo04/config/ChatConfig.java` | ChatClient Bean 统一装配点——装配决策收一处，02 篇起逐轮增量 |
| 后端业务 | `ChatService` + `ChatController` | `stream().content()` → `wrap()` 统一包帧（顺带解决类型提升）→ SSE id 行 = 事件 id |
