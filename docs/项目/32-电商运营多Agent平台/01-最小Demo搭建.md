# 项目 32：电商运营多Agent平台 — 01-最小 Demo：统一入口与单 Agent 闭环

> **定位**：搭起一条**能跑的运营助手流水线**——运营同学从一个统一入口发需求，系统里第一个 Agent（通用运营助手）回一段可用的回答；同步问答与 SSE 流式两条路都通，同一会话多轮记忆延续。本篇刻意不做意图路由、不做多 Agent、不做审校——先让"一个门 + 一个 Agent"这件事本身立住。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo32`、单应用、端口 8081、单 profile `demo32`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 30 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**——所有类只在被使用的步骤出现。动笔前建议先读 §1.2 的开工推演，6 个步骤里的每个类在那段故事里都有自己的角色；再扫一眼 §1.4 的三张全景图，全篇接口与数据流转一次看清。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/01-环境搭建与第一个智能体]（生命周期与调用入口）、[教程 26-AgentScopeJava框架/13-SpringBoot集成与Channel网关 §2]（Bean 生命周期分层）、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]」

## 1. 为什么第一版只做"一个门 + 一个 Agent"

先把范围说清楚：本篇**不做路由、不做审校、不做闸门**——这些在后面各有专篇（02/03/05）。第一版只干一件事：**让需求进、让回答出，且这条链子的每一个接缝都按终态形态接**。

为什么接缝要按终态形态？因为 02 篇的意图路由是在**入口内部**分派（Controller 不变）、03 篇的流水线是在 **Agent 产物**上叠加（调用方式不变）、05 篇的闸门是在**发布动作**上拦（入口不变）——它们的全部扩展都发生在"门"与"Agent"这两个点位的**内侧**。外侧形态（统一入口签名、Builder 共享/实例请求级、Mono.using 生命周期）从第一版就定死，后面六篇都不用再动接口。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的运营助手：统一入口发消息 → 返回回答（同步 + SSE 流式），多轮会话记忆延续 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → AgentConfig（装配）→ HarnessAgent（请求级实例）→ DeepSeek；无路由、无多 Agent、无审校 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"助手能力本身还不存在" |

**本迭代明确不做**：不做意图路由（v2）、不做多 Agent 与审校流水线（v2/v3）、不做发布闸门（v5）、不做成本计量（v6）。

### 1.2 一次开工推演：一条需求从进门到出回答（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 6 个步骤里的每个类，都能在这段推演里找到自己的角色。

大促前一周，运营部的小林要写一段保温杯的促销文案。她现在的做法是打开一个 AI 聊天窗口（第一幕的五个窗口之一）描述需求、等回复、不满意再描述一遍。我们要给她的是一个**统一的门**：一个接口、一套调用方式，至于门后面今天是一个 Agent 还是明天四个专职 Agent，她不需要知道——**这正是"统一入口"的意义：把'找谁干活'从她的工作里拿走**。

本篇要建的，就是这扇门的第一版。它是一间只有两个工位的小作坊：

- **装配台（`AgentConfig`）**：启动时把两样东西装配成 Spring Bean——**模型**（`OpenAIChatModel`，进程级单例：连接池复用，全应用共享一份）和**助手图纸**（`HarnessAgent.Builder`，进程级单例：人设与配置的只读模板）。注意图纸不是助手本人——**助手实例每次请求现场 build、用完即关**，这是 AgentScope 的生命周期模型（实例轻、配置重、状态在存储里）；
- **统一入口（`OpsChatController`）**：全平台唯一的请求门 `/demo32/ops/chat`，收下"谁（userId）、哪段会话（sessionId）、什么需求（message）"，用 `Mono.using` 现场把图纸 build 成助手、让助手干活、无论成败都把助手关掉——**订阅时构建、三出口关闭**，一条都不能漏；
- **运营助手（HarnessAgent 实例）**：拿到需求跑一趟推理-行动循环，把回答返回；
- **模型（DeepSeek）**：出主意按 token 计费——v1 还没记账（v6 的活）。

**核心转念有两句**。第一句：**Bean 装配的是图纸，不是工人**。直觉说"把 Agent 做成单例 Bean 最省事"——错，Agent 实例持有会话状态与资源，单例意味着所有用户共享一个实例的运行时状态，隔离全靠调用方自觉传身份，忘传就串数据（教程 26/13 §2.1 的原话教训）。正确形态是**Builder 单例、Agent 请求级**。第二句：**WebFlux 里资源的生死必须挂在订阅上**。直觉是 try-with-resources 包住一切——但 handler 返回的是"盒子"（Mono），真正干活在订阅时刻，try 块退出时盒子还没拆，资源早就被关了。`Mono.using` 的三个参数恰好把"何时建、干什么、何时关"全部钉在正确的时点上。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 装配台 | `AgentConfig`（步骤 2） | 装出 Model Bean（进程级）与 Builder Bean（只读模板） |
| 统一入口 | `OpsChatController`（步骤 3 占同步 → 步骤 4 增流式） | 收单、按会话建助手、回回答 |
| 运营助手 | `HarnessAgent` 实例（步骤 3 起每请求现场生成） | 跑推理循环、出回答 |
| 模型 | DeepSeek（步骤 2 接入） | 出主意按 token 计费——v1 不记账 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo32
├── ApplicationDemo32.java               # 00 篇已建：启动类，放包根让组件扫描覆盖全部子包（包根唯一 main）
├── config/                              # 装配/配置类：Bean 的出生地（本篇装配模型与助手图纸）
│   └── AgentConfig.java                # 步骤 2：Model Bean（进程级）+ HarnessAgent.Builder Bean（只读模板）
└── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
    └── OpsChatController.java          # 步骤 3：POST /demo32/ops/chat（同步）；步骤 4 增 SSE 流式；步骤 5 只验证不改码
```

> 本篇没有 `service/`：调用 AgentScope 的逻辑极薄（Mono.using 三行），薄到不值得单独成类——Controller 直接持有 Builder Bean。02 篇意图路由出现时，`service/` 才会建立（路由是真业务逻辑），届时调用编排整体迁入 service、Controller 回归纯薄壳——零提前。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

本节三张图回答动手前你最想先知道的几件事：**这个系统对外有哪些接口、谁跟谁在什么顺序说话**（图 ①）、**数据在服务内部怎么流转**（图 ②）、**一条 curl 从进去到屏幕上打出结果，中间每个方法进去什么出来什么**（图 ③）。

**图 ① 接口时序图** —— 本篇对外只有两个接口（都挂在 `/demo32/ops` 下），这张图看它们各自跟谁说话、什么顺序。

```mermaid
sequenceDiagram
    autonumber
    participant U as 运营小林 curl
    participant CT as OpsChatController
    participant AG as HarnessAgent 实例
    participant LLM as DeepSeek

    Note over U,LLM: 接口 ① 同步问答 —— POST /demo32/ops/chat
    U->>CT: userId + sessionId + 需求文本
    CT->>AG: Mono.using: build() 出实例
    AG->>LLM: call(需求, 身份) 推理循环
    LLM-->>AG: 回答
    AG-->>CT: Mono⟨Msg⟩
    CT-->>U: 200 回答文本
    CT->>AG: close()（三出口必关）

    Note over U,LLM: 接口 ② SSE 流式 —— GET /demo32/ops/chat/stream
    U->>CT: userId + sessionId + 需求文本
    CT->>AG: Flux.using: build() 出实例
    AG->>LLM: streamEvents(需求, 身份)
    LLM-->>AG: 逐帧事件（文本增量）
    AG-->>CT: Flux⟨AgentEvent⟩
    CT-->>U: SSE 逐帧（event 名 + 增量文本）
    CT->>AG: close()（流结束即关）
```

**连线怎么读**：`->>` 是请求（去），`-->>` 是回复（回）。两个接口的差别只在**消费形态**——同步等完整回答、流式逐帧收增量；底层生命周期完全一致（build 干活 close）。图上特地把 `close()` 画成**从 Controller 发出的独立一步**：它是 `Mono.using`/`Flux.using` 第三参数的化身——成功、出错、取消三个出口都会走到，漏了它就是资源泄漏。

---

**图 ② 数据流转因果图** —— 图 ① 答"谁跟谁说话"，这张答"数据长什么样、在哪儿变形"。需求进来是一段字符串，出去是一段回答；中间经过两次变形：**身份寻址（读回会话状态）→ 推理（产出回答）→ 状态回存**。右下角三条虚线是本篇**故意留下的洞**（v2 / v3 / v5 各补一个）——它们不是遗漏，是第一版划定的边界。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo32.yaml<br/>demo32.agent.base-url / api-key / model-name"]
        CFG["✍ AgentConfig<br/>Model Bean + HarnessAgent.Builder Bean"]
        YML --> CFG
    end

    REQ["运营小林的需求文本<br/>userId + sessionId + message"] --> AG
    AG["HarnessAgent 实例<br/>每请求 build · 用完即关"] --> LLM
    LLM["DeepSeek<br/>跨进程 · 按 token 计费"] --> ANS
    ANS["回答文本<br/>同步: 一段 · 流式: 逐帧"] --> TERM["终端 · 回答"]
    ST["会话状态<br/>AgentState 快照"] -.->|"按 (userId, sessionId)<br/>读回历史 → 记忆延续"| AG
    AG -.->|"每次调用后回存"| ST

    REQ -.->|"v1 的洞 ①<br/>不管什么需求都进同一个 Agent"| P1
    P1["v2 意图路由 + 专职 Agent"]
    ANS -.->|"v1 的洞 ②<br/>生成即可用 · 无人审"| P2
    P2["v3 审校流水线"]
    ANS -.->|"v1 的洞 ③<br/>对外发布无闸门"| P3
    P3["v5 HITL 发布闸门"]

    style ASM fill:#fafafa
    style REQ fill:#f0f0f0
    style AG fill:#f7f9f4
    style LLM fill:#fdf6e8
    style ANS fill:#f0f0f0
    style TERM fill:#f0f0f0
    style ST fill:#f3eefa
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
    style YML fill:#eef3fb
    style CFG fill:#eef3fb
```

**这张图最该记住的一处**：会话状态（紫）在 Agent 实例**之外**——实例每次请求生灭，状态按身份存取。这就是"新实例能记得旧对话"的机制（步骤 5 会亲手验证），也是图上 Agent 与状态之间两根虚线（读回/回存）的由来。

---

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"组件与组件怎么连"。这张答最实操的一件：**拿一条 curl 从 `OpsChatController` 进去，一个个方法走下来——每个方法进去什么、出来什么，全用同一次请求的真实值**，直到终端打出回答。上半段是**装配期**（容器启动时一次性跑完，之后就只读），下半段是这次请求的完整旅程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo32.yaml<br/>base-url: api.deepseek.com/v1<br/>model-name: deepseek-chat<br/>api-key: ${DEEPSEEK_API_KEY}"]
        M["⚙ OpenAIChatModel Bean<br/>builder 三要素 + stream(true)"]
        B["⚙ HarnessAgent.Builder Bean<br/>name/agentId/sysPrompt/model/workspace"]
        YML --> M
        M --> B
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=s1<br/>-H #quot;Content-Type: text/plain#quot;<br/>-d #quot;帮我写一段保温杯的促销文案，突出保温 12 小时#quot;"])

    C1["① 🔌 OpsChatController<br/>chat(userId, sessionId, message)<br/>薄壳：组装身份 + 转发"]
    C2["② 🔌 Mono.using<br/>第一参: agentBuilder::build<br/>第二参: agent.call(msg, ctx)<br/>第三参: HarnessAgent::close"]
    A1["③ ⚙ HarnessAgent 实例<br/>请求级 · 持会话资源"]
    A2["④ ⚙ RuntimeContext<br/>userId=xiaolin · sessionId=s1"]
    LLM["⑤ 🟨 DeepSeek<br/>推理循环 · 按 token 计费"]
    ST["⑥ ⚙ AgentState 快照<br/>历史读回 → 本次追加 → 回存"]
    WWW["⑦ ⚙ WebFlux<br/>写 200 + text"]
    END(["终点 · 终端屏幕上的样子<br/>保温杯促销文案正文（一段中文，<br/>含「12 小时长效保温」卖点）"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"组装 ctx + msg"| C2
    C2 -->|"订阅时 build()"| A1
    C2 -->|"身份注入"| A2
    A1 <-->|"去 ⟶ 需求 + 历史<br/>回 ⟵ 回答"| LLM
    A1 <-->|"读回 / 回存"| ST
    C2 -->|"map(getTextContent)"| WWW
    WWW --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style A1 fill:#eef3fb
    style A2 fill:#eef3fb
    style LLM fill:#fdf6e8
    style ST fill:#f3eefa
    style WWW fill:#f0f0f0
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style M fill:#eef3fb
    style B fill:#eef3fb
```

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、终端出）。节点方框里只放方法与参数，教学性括注归正文。**谁写什么**：**✍ = 你要手写实现** · **🔌 = 接线**（框架给了类与方法，你写一行接上）· **⚙ = 框架内部**。**底色**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟪 数据契约 · 🟨 跨进程供应商 · ⬜ 框架内部与终端。

**顺着图 ③ 走一遍，就是这条 curl 的一生**：① 统一入口收下身份与需求 → ② `Mono.using` 订阅时把图纸 build 成实例、带着身份调 `call` → ③④ 实例与身份各就各位 → ⑤ 模型跑推理循环出回答 → ⑥ 会话状态读回历史、追加本轮、回存快照 → ⑦ WebFlux 写出 200。**无论哪一步出错，`using` 的第三参都会把实例关掉**——这就是"三出口必关"在数据图上的样子。

## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架（`pom.xml` / 两段式配置 / `ApplicationDemo32.java`），本篇在其上增量。确认三件事：

1. `pom.xml` 基线含 `spring-boot-starter-webflux` + `agentscope-harness` + `agentscope-extensions-model-openai`（无新增依赖，本篇全部用基线内依赖）
2. `application.yaml` 只有两段式骨架（`.env` 导入 + `active: demo32`）；模型三要素在 `application-demo32.yaml`（`demo32.agent.*`，端口 8081）
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑（00 篇骨架第一次转起来）

**步骤进度 · 步骤 1/6**：还没有任何业务代码，先确认这台机器能转。

**为什么**：骨架能编译 ≠ 能运行。启动一次验证三件事——profile 生效（端口 8081 而非默认 8080）、组件扫描正常（启动类在包根）、模型配置装载成功（yaml 键能被读到——本步还没有消费者，下一步的 Bean 会消费它）。

```bash
mvn spring-boot:run
# （application.yaml 已 active: demo32；如需命令行显式覆盖，-Dspring-boot.run.profiles=demo32 等效）
```

**考考它**：启动日志里那行 `Netty started on port 8081` 出现了吗？看到 8081 = profile 生效；如果看到 8080，去查 `active: demo32` 与文件名是不是逐字一致。

**✅ 立即验证**：预期启动日志出现：

```
Started ApplicationDemo32 in 2.2 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo32` 与文件名 `application-demo32.yaml` 是否逐字一致；启动即报 api-key 占位解析失败 → `DEEPSEEK_API_KEY` 未 export。

**一问自查**：这台机器转起来了，但它现在能用吗？（答：不能——一台没有任何接口的空壳。下一步把装配台建起来。）

### 步骤 2：装配台——Model Bean 与助手图纸 Bean

**步骤进度 · 步骤 2/6**：这一步把两样"启动时配一次、之后终身只读"的东西装配成 Bean。

**三问**：①它们是干什么的——`OpenAIChatModel` 是模型接入点（URL/Key/模型名三要素的持有者，进程级复用连接）；`HarnessAgent.Builder` 是助手的**只读图纸**（人设、模型、工作区在 build 前配好，之后不可变）；②为什么此刻需要——步骤 3 的接口要注入 Builder 才能请求级 build 实例，而 Builder 的 `model(...)` 又要求先有 Model Bean——依赖顺序推着它们此刻出现；③为什么这么写——**模型用显式 builder 三要素**（URL/Key/模型名全在代码路径上可见，换端点只改 baseUrl；AgentScope 的字符串快捷形式 `"provider:model"` 依赖各扩展内置官方地址与标准环境变量，公司反代/自定义端点场景必须显式，教程 26/01 §3 的选型口径），**配置值走 `@Value` 从 yaml 读**（00 篇两段式配置的消费者）。

`demo/demo32/config/AgentConfig.java`：

```java
package demo.demo32.config;

import java.nio.file.Path;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配台 —— 模型与助手图纸的 Bean 出生地。
 * 生命周期分层（教程 26/13 §2.1）：Model 进程级（连接复用）；Builder 进程级（不可变模板）；
 * HarnessAgent 实例请求级（Controller 里 Mono.using 现场 build/close）——
 * 禁止把 HarnessAgent 实例本身做成 Bean：单例实例意味着所有用户共享运行时状态，隔离全靠自觉。
 */
@Configuration
public class AgentConfig {

    /** 运营助手人设：通用运营口径（v2 起按意图分派给专职 Agent，本篇先全活一手抓）。 */
    // 提示词写成常量而不是每次现拼：它是"规则"不是"数据"，与请求无关，编译期固化
    private static final String OPS_SYSTEM = """
            你是电商运营部的运营助手，帮助运营同学完成文案、话术、活动策划等日常工作。
            规则：
            1. 产出要可直接使用：文案给成稿、话术给对白、方案给结构
            2. 涉及促销承诺（价格/时长/赠品）用「示例值」占位，禁止编造具体承诺
            3. 生成内容仅供内部使用，你无权对外发布任何内容
            """;

    @Bean
    public OpenAIChatModel chatModel(
            @Value("${demo32.agent.base-url}") String baseUrl,   // 端点从 00 篇两段式配置读
            @Value("${demo32.agent.api-key}") String apiKey,     // 密钥经环境变量注入，禁止硬编码
            @Value("${demo32.agent.model-name}") String modelName) {
        // 显式 builder 三要素（教程 26/01 §3 统一形态）：换供应商只改 baseUrl
        return OpenAIChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .stream(true)        // 打开流式：步骤 4 的 SSE 接口靠它拿逐帧事件
                .build();
    }

    @Bean
    public HarnessAgent.Builder opsAgentBuilder(OpenAIChatModel chatModel) {
        // 图纸只配"不变的东西"：人设、模型、身份、工作区。
        // 身份（userId/sessionId）不在图纸里——那是每请求可变的，走 RuntimeContext（教程 26/01 §4）
        return HarnessAgent.builder()
                .name("ops-assistant")
                .agentId("ops-assistant")                       // 稳定 ID：会话恢复按它寻址
                .sysPrompt(OPS_SYSTEM)
                .model(chatModel)                               // model(Model) 重载：显式实例直接挂
                .workspace(Path.of("./workspace/ops"));         // 工作区根目录：文件/执行记录落这里
    }
}
```

**考考它**：重启应用，装配有没有报错？`OpenAIChatModel.builder()` 在 classpath 上存在吗？（如果报"找不到符号"，回 00 篇 §4.4 排查表第 3 行——模型扩展模块没引。）

**✅ 立即验证**（重启应用）：

```bash
mvn spring-boot:run
```

预期启动日志正常（无 Bean 装配异常）：

```
Started ApplicationDemo32 in 2.4 seconds
Netty started on port 8081
```

失败排查：启动报 `IllegalArgumentException: Could not resolve placeholder 'demo32.agent.base-url'` → 两段式配置没生效（`active: demo32` 与文件名不一致）；报 `OpenAIChatModel` 找不到符号 → 漏引 agentscope-extensions-model-openai。

**一问自查**：为什么 Builder Bean 里不配 userId/sessionId？（答：Builder 是全用户共享的只读图纸，身份是每请求可变的——混进去就制造了一个必须加锁的可变共享点；身份走 `RuntimeContext`，图纸天然线程安全。）

### 步骤 3：统一入口活过来——同步问答接口

**步骤进度 · 步骤 3/6**：装配台就位。这一步把门装上——curl 打进去，屏幕上出现回答。

**三问**：①它是干什么的——`/demo32/ops/chat` 收"谁、哪段会话、什么需求"，回一段回答文本；②为什么此刻需要——装配好了就差消费者，接口是铁律六之一验证能力的唯一出口；③为什么这么写——**`Mono.using` 三参钉死生命周期**：第一参"订阅时 build"（handler 返回的是盒子，资源不能在返回前建）、第三参"三出口关"（成功/出错/取消都关，漏了就是泄漏）。Controller 直接持有 Builder Bean 而不是建 service：本步的调用逻辑只有三行，02 篇路由出现时才值得抽 service（§1.3 注）。

`demo/demo32/controller/OpsChatController.java`：

```java
package demo.demo32.controller;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 统一入口 —— 全平台唯一的运营请求门。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（沾了就没法单独测业务、也没法被别的入口复用）。
 * v2 起意图路由进 service/，本类签名不变——统一入口的形态从第一版就定死。
 */
@RestController
@RequestMapping("/demo32/ops")          // 全项目统一路由前缀 /demo32/**（00 篇 §7 铁律 1）
public class OpsChatController {

    private final HarnessAgent.Builder agentBuilder;

    // 构造器注入而非 @Autowired 字段注入：依赖在编译期固定（字段可 final），
    // 也不会出现"类能 new 出来但依赖是 null"的中间状态
    public OpsChatController(HarnessAgent.Builder opsAgentBuilder) {
        this.agentBuilder = opsAgentBuilder;      // 注入的是图纸（只读模板），不是 Agent 实例
    }

    /** 需求文本 → 回答文本（同步等完整回答；流式见步骤 4）。 */
    // 返回 Mono 而不是裸 String：订阅时刻才是干活时刻——using 的第一参此时才 build 实例
    @PostMapping("/chat")
    public Mono<String> chat(@RequestParam String userId,
                             @RequestParam String sessionId,
                             @RequestBody String message) {
        // 身份每请求组装：状态寻址（读历史/存快照）全按它走
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        // using 三参：① 订阅时 build 实例 ② 用实例干活 ③ 成功/出错/取消三出口都 close
        return Mono.using(
                agentBuilder::build,
                agent -> agent.call(new UserMessage(message), ctx),
                HarnessAgent::close)
                .map(Msg::getTextContent);        // Msg → 纯文本回答
    }
}
```

**考考它**：现在打一条真需求进去——门是活的。看到 200 + 文本 = 链路通、Bean 装配对、路由没歪；如果 404，问题在装配层或路由前缀，跟模型无关。

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=s1" \
  -H "Content-Type: text/plain" \
  -d "帮我写一段保温杯的促销文案，突出保温 12 小时"
```

预期输出（模型回复措辞会有差异，判定标准：一段成稿文案、含"12 小时"卖点、无异常栈）：

```text
【保温杯 · 示例促销文案】
寒冷通勤路上，最治愈的莫过于一口温度刚好的热水。
这款保温杯采用双层真空结构，保温长达 12 小时（示例值）——
早晨灌入，下班 still 温暖相伴。
简约杯身，商务出行不违和，居家办公更顺手。
```

失败排查：404 → 启动类是否在 `demo.demo32` 包根（Controller 没被扫到）或路由漏了 `/demo32` 前缀；500 且日志报 `NoSuchBeanDefinitionException` → `AgentConfig` 没被扫到（检查包路径）；超时 → `baseUrl` 不可达或 Key 未生效。

**一问自查**：`Mono.using` 的第三参 `HarnessAgent::close` 在什么时候执行？（答：这个 Mono 无论成功、出错还是被取消而终结时——三个出口都会走到。这正是它比 try-with-resources 适合 WebFlux 的原因：资源的关闭时机挂在订阅生命周期上，而不是方法返回上。）

### 步骤 4：打字机效果——SSE 流式接口

**步骤进度 · 步骤 4/6**：同步接口要等完整回答才返回，长文案的等待很煎熬。这一步把事件流接出来。

**三问**：①它是干什么的——`/demo32/ops/chat/stream` 把推理过程**逐帧**推给调用方（SSE），打字机效果；②为什么此刻需要——同步门已通，流式只是同一能力另一种消费形态；等 03 篇长文案审校场景再接，等待体验的问题就已经发生过了；③为什么这么写——**事件流直通而不是投影成纯文本**：`Flux<AgentEvent>` 每帧带事件类型（text_delta / tool_call_start / …），本篇只透传文本增量（v1 无工具），但**保留事件名**透传——前端从第一版就能按事件类型渲染，02 篇起出现工具事件时接口零改动（教程 26/13 §4 的产品级口径：事件流是一等形态，纯文本流只是投影）。

在 `demo/demo32/controller/OpsChatController.java` **整类替换为**（相对步骤 3：新增流式方法与相关 import；同步方法逐字未动）：

```java
package demo.demo32.controller;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 统一入口 —— 全平台唯一的运营请求门。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（沾了就没法单独测业务、也没法被别的入口复用）。
 * v2 起意图路由进 service/，本类签名不变——统一入口的形态从第一版就定死。
 */
@RestController
@RequestMapping("/demo32/ops")          // 全项目统一路由前缀 /demo32/**（00 篇 §7 铁律 1）
public class OpsChatController {

    private final HarnessAgent.Builder agentBuilder;

    public OpsChatController(HarnessAgent.Builder opsAgentBuilder) {
        this.agentBuilder = opsAgentBuilder;      // 注入的是图纸（只读模板），不是 Agent 实例
    }

    /** 需求文本 → 回答文本（同步等完整回答；流式见下方流式接口）。 */
    @PostMapping("/chat")
    public Mono<String> chat(@RequestParam String userId,
                             @RequestParam String sessionId,
                             @RequestBody String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return Mono.using(
                agentBuilder::build,
                agent -> agent.call(new UserMessage(message), ctx),
                HarnessAgent::close)
                .map(Msg::getTextContent);
    }

    /** ★ 本步新增：需求文本 → SSE 事件流（打字机效果；同一套 build/干/close 生命周期）。 */
    // GET + query 传参：SSE 由浏览器 EventSource 消费，EventSource 只支持 GET——接口形态跟消费方走
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@RequestParam String userId,
                                                    @RequestParam String sessionId,
                                                    @RequestParam String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        // Flux.using 与 Mono.using 三参同构（教程 26/01 §6）：流结束/出错/取消都会 close
        return Flux.using(agentBuilder::build,
                        agent -> agent.streamEvents(new UserMessage(message), ctx),
                        HarnessAgent::close)
                // v1 无工具，只透传文本增量；事件名保留透传——02 篇起出现工具/边界事件时本接口零改动
                .filter(event -> event.getType() == AgentEventType.TEXT_BLOCK_DELTA)
                .map(this::toFrame);
    }

    /** ★ 本步新增：事件 → SSE 帧（event 名 = 事件类型，data = 文本增量）。 */
    private ServerSentEvent<String> toFrame(AgentEvent event) {
        String delta = (event instanceof TextBlockDeltaEvent d) ? d.getDelta() : "";
        return ServerSentEvent.<String>builder()
                .event(event.getType().getValue())    // 前端按事件类型渲染（教程 26/02 事件全表）
                .data(delta)
                .build();
    }
}
```

**考考它**：同一条需求走流式接口——这次屏幕上**逐帧**冒出文案，而不是一次蹦完。

**✅ 立即验证**（`-N` 关闭 curl 缓冲，才能看到逐帧效果）：

```bash
curl -N "http://localhost:8081/demo32/ops/chat/stream?userId=xiaolin&sessionId=s2&message=%E5%86%99%E4%B8%80%E6%AE%B5%E5%AE%A2%E6%9C%8D%E8%AF%9D%E6%9C%AF%EF%BC%8C%E5%9B%9E%E5%BA%94%E7%89%A9%E6%B5%81%E5%BB%B6%E8%AF%AF"
```

预期输出（SSE 帧；`data:` 是逐段冒出的文本增量，因模型而异）：

```text
event:text_delta
data:亲爱的

event:text_delta
data:顾客您好

event:text_delta
data:，非常抱歉

event:text_delta
data:您的包裹出现了物流延误……
```

失败排查：一次性输出而非逐帧 → curl 忘了 `-N`（缓冲把帧攒一起了），或消费的是同步接口；406 → `produces` 少了 `TEXT_EVENT_STREAM_VALUE`；连接立刻断 → 服务端异常，回看应用日志。

**一问自查**：为什么流式接口用 GET 而同步接口用 POST？（答：不是任意选择——浏览器端 SSE 的标准消费方式 `EventSource` 只支持 GET，参数只能走 query；POST 留给"请求体承载大段文本"的同步场景。接口形态跟消费方走，不跟个人喜好走。）

### 步骤 5：它记得你吗——多轮会话验证

**步骤进度 · 步骤 5/6**：接口都通了，但"多 Agent 平台"的地基是**会话**——同一段对话的第二轮要接得上第一轮。这一步不改任何代码，只用 curl 证明记忆在。

**为什么值得单独一步**：记忆是本项目（33 篇甚至整个知识管家主题）的命根，也是 AgentScope 生命周期模型最反直觉的一幕——**每次请求都是全新实例，它凭什么记得上一轮？** 答案在图 ②：状态不在 Java 对象里，在存储里——第一次 `call` 结束时框架把会话状态快照落盘，第二次调用凭 `(userId, sessionId)` 读回来。亲手验证它，比读十遍文档都牢。

**✅ 立即验证**（两连发，同一个 `sessionId=s1`）：

```bash
# 第一轮：告诉它商品信息
curl -s -X POST "http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=s1" \
  -H "Content-Type: text/plain" \
  -d "记住这个商品：日式极简保温杯，容量 480ml，售 129 元。回复"已记住"即可"
# 预期输出：
# 已记住。

# 第二轮：新实例（接口内部每次 build 新 Agent），但它要接得上
curl -s -X POST "http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=s1" \
  -H "Content-Type: text/plain" \
  -d "刚才那个商品，写一句 15 字以内的卖点短句"
# 预期输出（措辞因模型而异，判定标准：出现 480ml / 129 元中的信息——接上了）：
# 480ml 大容量，日式极简，129 元把温暖带回家。
```

再换一个 `sessionId=s3` 发同样的问题——它会一脸困惑（新会话对应空快照，历史在 s1 的槽位里）。**身份就是记忆的地址**。

失败排查：第二轮答"您还没告诉我商品信息" → 两轮的 `sessionId` 不一致（记忆按会话槽位寻址）；重启应用后旧会话也还在（快照默认落 `~/.agentscope/state`，系统属性 `agentscope.state.home` 可改根，教程 26/01 §5）——若想验证跨重启恢复，重启后拿同一个 `sessionId` 再问"我叫什么/刚才什么商品"即可。

**一问自查**：两次请求之间服务端没有任何 Java 对象存活，第二轮的"记得"是誰在记得？（答：存储里的会话快照。实例是易逝的壳，状态是长存的盘——所以实例可以随手丢，丢的只是壳。）

### 步骤 6：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 6/6**：闭环通了。最后把"它现在是好的"变成"它一直可以是好的"。

**为什么**：学习态不引入测试框架（验证一律走接口三出口），改用**两项收口动作**：

① **启动即全量冒烟**：重启应用，下面的命令序列就是 v1 健康度的接口证明——任何一处装配断裂（Bean 缺失/路由丢失/流式断链）都会在这一串里爆掉：

```bash
# 链路冒烟：同步 + 流式 + 记忆三件套
curl -s -o /dev/null -w "chat=%{http_code}\n" -X POST "http://localhost:8081/demo32/ops/chat?userId=smoke&sessionId=smoke1" \
  -H "Content-Type: text/plain" -d "写一句 10 字以内的杯子文案"
curl -s -N "http://localhost:8081/demo32/ops/chat/stream?userId=smoke&sessionId=smoke1&message=%E4%BD%A0%E5%A5%BD" | head -2
# 预期输出（三行）：
# chat=200
# event:text_delta
# data:你
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 所有端点带 `/demo32` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] `HarnessAgent` 实例只出现在 `Mono.using`/`Flux.using` 内部——没有任何手写 `build()` 后长期持有
- [ ] Model 与 Builder 是 Bean；Agent 实例不是 Bean
- [ ] 身份（userId/sessionId）走 `RuntimeContext`，图纸（Builder）上没有每请求状态
- [ ] 流式接口保留事件名透传（没有把 `Flux<AgentEvent>` 投影成裸 `Flux<String>` 丢掉类型信息）
- [ ] 全篇零 `src/test`（验证走 curl 三出口）

**✅ 立即验证**：上面的冒烟命令即本步验证（三行全中 = 闭环在运行期成立）。

失败排查：`chat=500` 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 2）；流式无输出 → 确认 `stream(true)` 在 Model builder 上（步骤 2）。

**一问自查**：这套冒烟里哪一项是"只有 v1 在、后面几篇的机制都还没有"的证明？（答：只有"一个 Agent 答所有需求"——路由（v2）、审校（v3）、闸门（v5）、计量（v6）在这里一行都没有，它们还没被建出来。）

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 同步问答可用 | `/demo32/ops/chat` 对任意合理需求返回非空中文回答（步骤 3 curl） |
| 2 | 流式逐帧 | `/demo32/ops/chat/stream` 以 SSE 逐帧输出，首帧延迟明显低于同步接口总耗时（步骤 4 curl -N） |
| 3 | 多轮记忆延续 | 同 sessionId 第二轮能引用第一轮信息；换 sessionId 不串会话（步骤 5 两连发） |
| 4 | 生命周期无泄漏 | 冒烟连发 10 轮，应用日志无连接/线程持续增长告警（`using` 三出口关闭生效） |
| 5 | 人设约束生效 | 促销承诺类产出带"示例值"占位而非编造具体承诺（步骤 3 输出抽检） |

## 5. 本迭代的 ADR 落点

v1 的关键取舍已在 00 篇预录 ADR 中定型，本迭代是它们的**首次代码落地**，不新开编号（保持 09 篇总账 3201 起连续闭合）：

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-3201（单进程多 Builder 起步） | Builder 单例 Bean + 请求级实例（步骤 2/3）——v2 的多专职 Agent 只是"多几份图纸 Bean"，进程形态不变 |
| ADR-3202（路由后置） | 统一入口先于路由存在（步骤 3）——v2 把分类逻辑装进门内侧，接口签名不变 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，三类问题浮现：

1. **一个 Agent 全活一手抓**——让写文案它顺口聊起物流政策，让编话术它串进活动策划的梗。**没有分工，就没有专业度**（v2 解决：意图分类 + 三个专职 Agent，每个只带自己领域的规则）
2. **生成即可用**——小林把助手生成的"全场最低价"文案直接贴上了页面，平台又发来一次违禁词警告。**门有了，审查没有**（v3 解决：文案 → 合规审校 Agent 产物交接流水线）
3. **烧了多少不知道**——大促练习周结束，没人说得清这个助手花了多少钱。**计量不在场**（v6 解决：出口计量 + 按 Agent 归因）

## 7. 合上书之前

**一句话带走**：**Bean 装配的是图纸，不是工人；资源的生死挂在订阅上，不挂在方法返回上。** 这两句是 AgentScope + WebFlux 的全部生命周期哲学——后面六篇的每一行代码都站在这两句上。

**合上书自测**（答不上就回看对应步骤）：

1. 为什么不把 `HarnessAgent` 实例做成单例 Bean？（回看步骤 2 的三问 ③ 与 §1.2 核心转念：共享运行时状态 = 串数据风险）
2. `Mono.using` 三个参数各管什么？为什么 handler 里不能 try-with-resources？（回看步骤 3 的三问 ③：订阅时刻 ≠ 方法执行时刻）
3. 第二轮请求的"记得"是谁在记得？（回看步骤 5 的一问自查：存储里的快照，实例只是易逝的壳）
4. 流式接口为什么保留事件名透传、不投影成纯文本流？（回看步骤 4 的三问 ③：事件流是一等形态，v2 起接口零改动）
5. v1 的接口形态（路径/参数/返回）在 v2 意图路由上线时会变吗？（回看 §1 开篇：全部扩展发生在门与 Agent 的内侧，外侧形态从第一版定死）

**下一钩子**：一个门一个 Agent 立住了，但它"全活一手抓"没有专业度——下一版把门内装上意图分类，让文案、话术、策划各归各的专职 Agent（[02-意图路由与专职Agent.md](02-意图路由与专职Agent.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS`——配置/入口两层无编译错误 |
| 2 | 步骤 6 冒烟序列连发 3 轮 | 三轮输出结构逐次一致——最小闭环稳定（跨请求一致性） |
| 3 | 多轮记忆复验 | 同 sessionId 两连发接得上、换 sessionId 不串（记忆寻址未被后续改动漂移） |
| 4 | 重启后旧会话续问 | 快照恢复，能答出重启前的会话内容（状态在存储的再验证） |

失败排查：①间歇性超时 → DeepSeek 偶发慢响应，属验收项 1 正常范围；②连发后线程数异常增长 → 确认 `using` 三参没被改掉第三参；③重启后记忆丢失 → 检查 `~/.agentscope/state` 目录是否被清理（快照家底）。

→ [02-意图路由与专职Agent.md](02-意图路由与专职Agent.md)

## 变更史

- 2026-10-31：初版（AgentScope Java 2.0.3 实证基线：`OpenAIChatModel.builder` 三要素/`HarnessAgent.Builder` 方法集/`call(Msg,ctx)` 与 `streamEvents` 入口/`Mono.using` 生命周期/`TEXT_BLOCK_DELTA` 事件投影全按本地 jar javap 与 [教程 26-AgentScopeJava框架] 01/13 篇口径）。
