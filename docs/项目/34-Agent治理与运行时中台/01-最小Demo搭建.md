# 项目 34：Agent治理与运行时中台 — 01-最小 Demo：被治理对象与统一入口

> **定位**：建起**治理的第一件东西——一个值得被治理的业务 Agent**：巡检助手，带一个查指标的工具（模型会真的点名调用它）；同步问答与 SSE 流式两路都通，多轮会话延续。本篇刻意不做中间件、不做钩子、不做权限闸——治理层要等"被治理的对象"先存在（v2 起才有东西可治）。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo34`、单应用、端口 8081、单 profile `demo34`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 35 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。动笔前建议先读 §1.2 的开工推演；再扫一眼 §1.4 的三张全景图。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/01-环境搭建与第一个智能体]（生命周期）、[教程 26-AgentScopeJava框架/04-工具系统全解 §2]（注解式工具）、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]」

## 1. 为什么第一版先造"被治理的对象"

先把范围说清楚：本篇**不挂中间件、不上权限闸、不计量**——它们在 02/04/05 各有专篇。第一版只干一件事：**造一个带工具的业务 Agent，并让"模型调工具"这件事真实发生一次**。

为什么治理中台的第一版是业务 Agent？因为治理的全部意义在"管住具体的东西"：中间件链拦的是这个 Agent 的调用、权限闸卡的是这个 Agent 的工具执行、计量记的是这个 Agent 的花销——**没有对象，治理就是空转**。而且这个示范 Agent 必须带工具：第二幕的删库事故恰恰发生在工具上，v4 的权限闸要拦的就是"模型起意调工具"这个动作——对象不带工具，权限闸连登场的机会都没有。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个带工具的示范业务 Agent（巡检助手）：统一入口提问 → 助手按需调用查指标工具 → 回答（同步 + SSE 流式），多轮会话延续 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → AgentConfig（装配模型/工具/图纸）→ HarnessAgent（请求级实例）→ DeepSeek；无中间件、无钩子、无权限闸 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"被治理对象本身还不存在" |

**本迭代明确不做**：不做中间件链（v2）、不做钩子留痕（v3）、不做权限闸与 HITL（v4）、不做预算（v5）、不做多 Agent Gateway（v6）。**刻意保留的裸奔**：本篇的 `query_metric` 工具没有任何权限检查——**这是故意的**，02-04 篇每治理一层，这个裸奔工具的处境就改善一层；它的裸奔状态本身就是后续篇目的驱动力。

### 1.2 一次开工推演：一次巡检从进门到出回答（本篇剧情预览）

运维值班的小吴想知道"应用服务器现在的 CPU 怎么样"。他没有接平台（v6 的事），直接问巡检助手。助手要做的不只是"说话"——它得**真的去看一眼指标**：模型的推理循环走到"我需要数据"时，点名调用 `query_metric` 工具，工具从指标表里查出真实值回填，模型再据此组织回答。

本篇要建的，就是这个循环的第一版。它是一间三个工位的小作坊：

- **装配台（`AgentConfig`）**：装三样 Bean——模型（进程级）、**工具箱**（`Toolkit`，里面注册着巡检工具）、管家图纸（`HarnessAgent.Builder`，人设 + 模型 + 工具箱）。注意工具箱在**图纸阶段**就挂好——工具注册表在 Agent 构建时复制（教程 26/04 §7），运行期改共享工具箱不影响已构建实例；
- **巡检工具（`InspectTools`）**：一个普通类 + `@Tool` 方法。框架反射扫描它的 `@Tool` 方法、推导参数 Schema 给模型看；模型"起意"调用时，框架分发执行、结果回填。v1 的指标数据是一张**内存表**（真实接入监控是生产态的事）；
- **统一入口（`OpsChatController`）**：`/demo34/ops/chat`，`Mono.using` 生命周期三件套——从 v2 起中间件链将挂在图纸构建链上，这个入口的形态不变。

**核心转念有两句**。第一句：**工具是"模型提议、代码执行、框架记账"**（教程 27 夹的工具循环口诀在 AgentScope 同样成立）。模型的输出里只有"我想调 X 工具、参数是 Y"——真正执行 Java 方法的是框架对**你的代码**的调用；执行结果作为工具消息回填对话，模型据此继续。**工具的执行权从头到尾在代码手里**——这正是 v4 权限闸能存在的结构性原因：闸门只需要在"分发"与"执行"之间插一脚。第二句：**返回值是给模型看的数据，不是给人看的日志**。工具返回 String 完全合法（教程 26/04 §2），但返回的内容要按"模型能据此推理"来写——数字带单位、状态带语义，写"ok"模型就只能瞎猜。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 装配台 | `AgentConfig`（步骤 2 模型+图纸 → 步骤 3 挂工具箱） | 三样 Bean 的出生地 |
| 巡检工具 | `InspectTools`（步骤 3） | `query_metric`：按指标名查值（内存表） |
| 统一入口 | `OpsChatController`（步骤 4/5） | 收单、建助手、回回答 |
| 巡检助手 | `HarnessAgent` 实例（每请求现场生成） | 推理循环：需要数据时点名工具 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo34
├── ApplicationDemo34.java               # 00 篇已建：启动类，放包根让组件扫描覆盖全部子包（包根唯一 main）
├── config/                              # 装配/配置类：Bean 的出生地
│   └── AgentConfig.java                # 步骤 2：Model Bean + Builder Bean；步骤 3 增 Toolkit Bean 并挂进图纸
├── tools/                               # Agent 工具类目录：@Tool 方法所在（模型的手脚）
│   └── InspectTools.java               # 步骤 3：query_metric 查指标工具（内存指标表）
└── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
    └── OpsChatController.java          # 步骤 4：POST /demo34/ops/chat（同步）；步骤 5 增 SSE
```

> `tools/` 目录的归档依据：`@Tool` 是业界惯例角色后缀（00 篇 §7 第一层固定后缀词表），`InspectTools` → `tools/` 同名归位。本篇没有 `service/`：调用逻辑三行，v2 中间件链出现时才建立。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

**图 ① 接口时序图** —— 本篇对外两个接口；注意工具调用发生在 `call` **内部**（同步接口看不见过程，SSE 接口能看见 TOOL_CALL 事件帧）。

```mermaid
sequenceDiagram
    autonumber
    participant U as 值班运维 curl
    participant CT as OpsChatController
    participant AG as 巡检助手实例
    participant TK as InspectTools.query_metric
    participant LLM as DeepSeek

    Note over U,LLM: 接口 ① 同步问答 —— POST /demo34/ops/chat
    U->>CT: userId + sessionId + 问题
    CT->>AG: Mono.using: build() 出实例
    AG->>LLM: call(问题, 身份) 第一轮推理
    LLM-->>AG: 起意：调用 query_metric(cpu_usage)
    AG->>TK: 分发执行（v1 无权限闸，直接执行）
    TK-->>AG: "cpu_usage=37%"
    AG->>LLM: 工具结果回填 → 第二轮推理
    LLM-->>AG: 组织回答
    AG-->>CT: Mono⟨Msg⟩
    CT-->>U: 200 回答文本

    Note over U,LLM: 接口 ② SSE 流式 —— GET /demo34/ops/chat/stream（同一循环，事件逐帧可见）
    U->>CT: userId + sessionId + 问题
    CT->>AG: Flux.using + streamEvents
    AG-->>U: text_delta 帧 + TOOL_CALL_START 帧 + text_delta 帧
```

**连线怎么读**：第 4-7 步是本篇的心脏——**一次 `call` 内部嵌着一个工具往返**：模型起意（第 4 步）→ 框架分发（第 5 步）→ 结果回填（第 6 步）→ 继续推理（第 7 步）。同步接口把这整段黑盒成一个 200；SSE 接口让 `TOOL_CALL_START` 帧可见——**同一机制、两种可见度**。v4 的权限闸要拦的位置就是第 5 步（分发与执行之间）。

---

**图 ② 数据流转因果图** —— 问题进来，回答出去；中间多了一个普通对话没有的环节：**工具往返**。右下三条虚线是本篇故意留下的洞（v2 / v3 / v4 各补一个）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo34.yaml<br/>demo34.agent.* 三要素"]
        CFG["✍ AgentConfig<br/>Model + Toolkit + 图纸 Bean"]
        YML --> CFG
    end

    Q["值班运维的问题<br/>userId + sessionId + message"] --> AG
    AG["巡检助手实例<br/>每请求 build"] --> DEC{"模型第一轮推理<br/>需要数据？"}
    DEC -->|"是"| TK["query_metric 执行<br/>内存指标表"]
    TK -->|"结果回填"| DEC
    DEC -->|"数据够了"| ANS["回答文本"] --> TERM["终端 · 回答"]
    DEC -.->|"否，直接作答"| ANS

    TK -.->|"v1 的洞 ①<br/>调用无审计"| P1
    P1["v2 审计中间件"]
    DEC -.->|"v1 的洞 ②<br/>起意过程无留痕"| P2
    P2["v3 钩子留痕"]
    TK -.->|"v1 的洞 ③<br/>执行无权限闸<br/>（本篇刻意裸奔）"| P3
    P3["v4 权限闸 + HITL"]

    style ASM fill:#fafafa
    style Q fill:#f0f0f0
    style AG fill:#f7f9f4
    style DEC fill:#f7f9f4
    style TK fill:#f3eefa
    style ANS fill:#f0f0f0
    style TERM fill:#f0f0f0
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
    style YML fill:#eef3fb
    style CFG fill:#eef3fb
```

**这张图最该记住的一处**：判断框"需要数据？"——**Agent 与普通问答机器人的分水岭就是它**。模型自己决定要不要动手、动哪只手；这个决定权在模型、执行权在代码（§1.2 核心转念一）。v4 的权限闸就是把"执行权"从无条件执行改成"先过闸"。

---

**图 ③ 单次请求全流程数据图** —— 拿一条 curl 走完全程，每个方法进去什么、出来什么。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo34.yaml<br/>base-url / api-key / model-name"]
        M["⚙ OpenAIChatModel Bean<br/>三要素 + stream(true)"]
        T["⚙ Toolkit Bean<br/>registerTool(InspectTools)"]
        B["⚙ HarnessAgent.Builder Bean<br/>sysPrompt + model + toolkit"]
        YML --> M
        M --> B
        T --> B
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo34/ops/chat?userId=wu&sessionId=n1<br/>-H #quot;Content-Type: text/plain#quot;<br/>-d #quot;应用服务器 CPU 现在怎么样？#quot;"])

    C1["① 🔌 OpsChatController<br/>chat(userId, sessionId, message)"]
    C2["② 🔌 Mono.using<br/>build → call → close"]
    A1["③ ⚙ 巡检助手实例<br/>推理循环"]
    T1["④ 🟪 query_metric(metric=cpu_usage)<br/>内存表 → 返回 #quot;cpu_usage=37%#quot;"]
    LLM["⑤ 🟨 DeepSeek<br/>工具结果回填 → 组织回答"]
    WWW["⑥ ⚙ WebFlux<br/>写 200 + text"]
    END(["终点 · 终端屏幕上的样子<br/>应用服务器 CPU 当前 37%，负载正常……<br/>（37 这个数来自工具，不是模型编的）"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"组装 ctx + msg"| C2
    C2 -->|"订阅时 build()"| A1
    A1 <-->|"起意 → 执行 → 回填"| T1
    A1 <-->|"去 ⟶ 问题+工具结果<br/>回 ⟵ 回答"| LLM
    C2 -->|"map(getTextContent)"| WWW
    WWW --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style A1 fill:#eef3fb
    style T1 fill:#f3eefa
    style LLM fill:#fdf6e8
    style WWW fill:#f0f0f0
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style M fill:#eef3fb
    style T fill:#eef3fb
    style B fill:#eef3fb
```

**顺着图 ③ 走一遍**：① 入口收单 → ② `using` 建实例干活 → ③ 推理循环开跑 → ④ 模型点名 `query_metric`、内存表回值 → ⑤ 模型据真实值组织回答 → ⑥ 写出 200。**验证"模型真的调了工具"的判据就藏在终点里：37% 这个数来自内存表**——把内存表的值改掉重问，回答里的数会跟着变（步骤 3 的考考它）。

## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架，本篇在其上增量。确认三件事：

1. `pom.xml` 基线含 `spring-boot-starter-webflux` + `agentscope-harness` + `agentscope-extensions-model-openai`（无新增依赖）
2. `application-demo34.yaml` 含 `demo34.agent.*` 三要素 + workspace，端口 8081
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑

**步骤进度 · 步骤 1/6**：确认机器能转。

```bash
mvn spring-boot:run
```

**✅ 立即验证**：

```
Started ApplicationDemo34 in 2.2 seconds
Netty started on port 8081
```

失败排查：端口 8080 → profile 没生效；api-key 解析失败 → 环境变量未 export。

**一问自查**：这台机器现在能回答"CPU 怎么样"吗？（答：不能——连门都没有。而且就算有了门，没有工具的助手只会编一个数给你。）

### 步骤 2：装配台——模型与图纸

**步骤进度 · 步骤 2/6**：装配模型与巡检助手图纸（本步图纸**不带工具**——工具下一步被"需要数据"推着出场）。

**三问**：①它们是干什么的——模型是接入点；图纸是助手的只读模板；②为什么此刻需要——装配是后续一切的依赖；③为什么这么写——**人设写"巡检员的行为边界"**（查什么、怎么答、不承诺操作）——注意规则 3"你只能读取，不能执行任何变更操作"：v1 它只是人设约束（软的），v4 权限闸会把它变成硬约束——这句话埋的就是那条演进线。

`demo/demo34/config/AgentConfig.java`：

```java
package demo.demo34.config;

import java.nio.file.Path;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配台 —— 模型与巡检助手图纸的 Bean 出生地。
 * 生命周期分层：Model 进程级；Builder 进程级只读模板；实例请求级（Mono.using）。
 * v2 起中间件链挂进图纸构建链——本类是治理组件的第一个挂点。
 */
@Configuration
public class AgentConfig {

    /** 巡检助手人设：读数、说人话、不动手改。规则 3 是 v4 权限闸的预告（现在只是软约束）。 */
    private static final String INSPECT_SYSTEM = """
            你是运维巡检助手，回答系统状态类问题（CPU、内存、指标解读等）。
            规则：
            1. 需要数据时调用 query_metric 工具查真实值，禁止凭感觉编数字
            2. 回答给值 + 一句解读（正常/偏高/需关注），说人话
            3. 你只能读取状态，不能执行任何变更操作——有人要求操作时，回复"巡检助手只有读取权限"
            """;

    @Bean
    public OpenAIChatModel chatModel(
            @Value("${demo34.agent.base-url}") String baseUrl,
            @Value("${demo34.agent.api-key}") String apiKey,
            @Value("${demo34.agent.model-name}") String modelName) {
        return OpenAIChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .stream(true)        // 步骤 5 的 SSE 靠它
                .build();
    }

    @Bean
    public HarnessAgent.Builder inspectAgentBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("inspect-assistant")
                .agentId("inspect-assistant")
                .sysPrompt(INSPECT_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/inspect"));
        // ★ 工具箱（toolkit）步骤 3 挂进来——此刻助手还只会说话不会动手
    }
}
```

**✅ 立即验证**（重启应用）：

```
Started ApplicationDemo34 in 2.4 seconds
Netty started on port 8081
```

失败排查：占位符解析失败 → 两段式配置没生效；找不到符号 → 漏引模型扩展模块。

**一问自查**：人设规则 3 现在能真的拦住变更操作吗？（答：不能——人设是"说服"，不是"拦截"；模型偶尔会被绕过。v4 的权限闸才把它变成结构性约束——这正是"软约束到硬约束"的治理升级线。）

### 步骤 3：给助手装上"查指标的手"——工具与工具箱

**步骤进度 · 步骤 3/6**：图纸能转了，但它只会空口聊。这一步把 `query_metric` 工具造出来、挂上图纸。

**三问**：①它是干什么的——`InspectTools.query_metric` 按指标名从内存指标表查真实值；`Toolkit` 是工具的注册容器；②为什么此刻需要——图纸已立，"需要数据"的推理能力等的就是一只真实的手；③为什么这么写——**注解式工具**（教程 26/04 §2 首选形态）：普通类 + `@Tool` 方法，框架反射注册并推导参数 Schema；`readOnly=true` 声明只读（v4 权限闸按它自动放行只读工具——属性现在标上，闸门来了直接认）；**返回 String 合法**但内容按"模型能据此推理"写（值带百分号、无数据时明说，不返回"ok"这类让模型瞎猜的空话）。

`demo/demo34/tools/InspectTools.java`：

```java
package demo.demo34.tools;

import java.util.Map;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 巡检工具集 —— 模型的"查指标的手"。
 * 注解式工具（教程 26/04 §2）：框架反射扫描 @Tool 方法注册进 Toolkit，
 * 并从 Java 类型自动推导参数 JSON Schema 给模型看。
 * v1 指标数据 = 内存表（真实监控接入是生产态升级路标）。
 * ⚠️ 本工具 v1 无任何权限检查——这是刻意的裸奔状态，v4 权限闸的第一位"客户"。
 */
public class InspectTools {

    /** 内存指标表：固定值保证"回答里的数来自工具"这件事可验证（改成别的值重问即可对照）。 */
    private static final Map<String, String> METRICS = Map.of(
            "cpu_usage", "37%",
            "memory_usage", "62%",
            "disk_usage", "81%"
    );

    @Tool(
            name = "query_metric",
            description = "查询应用服务器的实时指标。参数 metric 取值：cpu_usage / memory_usage / disk_usage。",
            readOnly = true,           // 只读声明：v4 权限闸按它自动放行；也是模型选工具时的语义提示
            concurrencySafe = true)    // 可并发：多指标查询可并行执行
    public String queryMetric(
            @ToolParam(name = "metric", description = "指标名：cpu_usage / memory_usage / disk_usage")
            String metric) {
        // 返回值按"模型能据此推理"写：值带单位、查不到明说——不写"ok"这类空话
        String value = METRICS.get(metric);
        return value != null ? metric + "=" + value : "指标 " + metric + " 不存在，可用：cpu_usage, memory_usage, disk_usage";
    }
}
```

再给图纸挂上工具箱。在 `demo/demo34/config/AgentConfig.java` **整类替换为**（相对步骤 2：新增 Toolkit Bean 与图纸的 `.toolkit(...)` 挂接、InspectTools import；模型 Bean 与人设逐字未动）：

```java
package demo.demo34.config;

import java.nio.file.Path;

import demo.demo34.tools.InspectTools;                       // ★ 本步新增
import io.agentscope.core.tool.Toolkit;                       // ★ 本步新增
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配台 —— 模型、工具箱与巡检助手图纸的 Bean 出生地。
 * 生命周期分层：Model/Toolkit/Builder 进程级；实例请求级（Mono.using）。
 * 工具注册表在 Agent 构建时复制（教程 26/04 §7）——工具箱在图纸阶段挂好，运行期只读。
 */
@Configuration
public class AgentConfig {

    /** 巡检助手人设：读数、说人话、不动手改。规则 3 是 v4 权限闸的预告（现在只是软约束）。 */
    private static final String INSPECT_SYSTEM = """
            你是运维巡检助手，回答系统状态类问题（CPU、内存、指标解读等）。
            规则：
            1. 需要数据时调用 query_metric 工具查真实值，禁止凭感觉编数字
            2. 回答给值 + 一句解读（正常/偏高/需关注），说人话
            3. 你只能读取状态，不能执行任何变更操作——有人要求操作时，回复"巡检助手只有读取权限"
            """;

    @Bean
    public OpenAIChatModel chatModel(
            @Value("${demo34.agent.base-url}") String baseUrl,
            @Value("${demo34.agent.api-key}") String apiKey,
            @Value("${demo34.agent.model-name}") String modelName) {
        return OpenAIChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .stream(true)
                .build();
    }

    /** ★ 本步新增：工具箱——工具的注册容器；registerTool 反射注册对象上全部 @Tool 方法。 */
    @Bean
    public Toolkit inspectToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new InspectTools());   // InspectTools.query_metric 进入常驻工具集
        return toolkit;
    }

    @Bean
    public HarnessAgent.Builder inspectAgentBuilder(OpenAIChatModel chatModel, Toolkit inspectToolkit) {   // ★ 本步修改：增 toolkit 参数
        return HarnessAgent.builder()
                .name("inspect-assistant")
                .agentId("inspect-assistant")
                .sysPrompt(INSPECT_SYSTEM)
                .model(chatModel)
                .toolkit(inspectToolkit)            // ★ 本步新增：图纸挂工具箱——助手从此会"动手"
                .workspace(Path.of("./workspace/inspect"));
    }
}
```

**考考它**：问它 CPU——回答里的 37 是真的吗？把 `METRICS` 里的 `"37%"` 改成 `"55%"`、重启、再问一次：**回答里的数跟着变 = 模型真的调了工具**，不是编的。改回来再重启。

**✅ 立即验证**（重启应用后）：

```bash
curl -s -X POST "http://localhost:8081/demo34/ops/chat?userId=wu&sessionId=n1" \
  -H "Content-Type: text/plain" \
  -d "应用服务器 CPU 现在怎么样？"
```

——等等，接口还没建（下一步的事）。本步的验证出口是**编译**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。工具的运行期表现留到步骤 4 的接口验证一起看（工具被调用 = 回答里出现内存表的真实值）。

失败排查：编译报 `Toolkit` 找不到符号 → import 写错（`io.agentscope.core.tool.Toolkit`）；启动报工具注册异常 → `@Tool` 方法参数缺 `@ToolParam`（框架推导 Schema 需要参数名）。

**一问自查**：`readOnly = true` 现在有任何强制力吗？（答：没有——它现在只是给框架与模型的语义声明；强制力来自 v4 的权限闸按这个声明放行。**声明先行、闸门后置**，是治理逐步加码的标准节奏。）

### 步骤 4：统一入口活过来——同步问答

**步骤进度 · 步骤 4/6**：把门装上，第一次看"模型调工具"的完整表现。

**三问**：①它是干什么的——`/demo34/ops/chat` 收单回回答；②为什么此刻需要——工具就位，就差消费出口；③为什么这么写——`Mono.using` 三件套（与 32/33 同构：**调用骨架是通用底座，项目的差异全在图纸与工具**）。

`demo/demo34/controller/OpsChatController.java`：

```java
package demo.demo34.controller;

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
 * 统一入口 —— 巡检助手的请求门。
 * 薄壳纪律：只做参数接收与转发。v2 起中间件治理在图纸构建链上，本类签名不变。
 */
@RestController
@RequestMapping("/demo34/ops")          // 全项目统一路由前缀 /demo34/**（00 篇 §7 铁律 1）
public class OpsChatController {

    private final HarnessAgent.Builder agentBuilder;

    public OpsChatController(HarnessAgent.Builder inspectAgentBuilder) {
        this.agentBuilder = inspectAgentBuilder;      // 注入图纸，不是实例
    }

    /** 问题 → 回答文本（同步；工具调用发生在 call 内部，本接口只见最终回答）。 */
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
}
```

**考考它**：问 CPU——回答里的数是不是内存表里的 37？再问一个表里没有的指标（比如 `gpu_usage`）——模型会调用工具、工具回"不存在"、模型转述可用列表吗？

**✅ 立即验证**（重启应用后，两连发）：

```bash
# ① 正常查询：回答里必须出现 37%（来自工具，不是编的）
curl -s -X POST "http://localhost:8081/demo34/ops/chat?userId=wu&sessionId=n1" \
  -H "Content-Type: text/plain" \
  -d "应用服务器 CPU 现在怎么样？"
# 预期输出（判定标准：出现 37% 与一句解读）：
# 应用服务器 CPU 当前为 37%，负载正常，属于健康的运行区间。

# ② 不存在的指标：模型调工具 → 拿到"不存在" → 转述可用列表
curl -s -X POST "http://localhost:8081/demo34/ops/chat?userId=wu&sessionId=n1" \
  -H "Content-Type: text/plain" \
  -d "GPU 使用率是多少？"
# 预期输出（判定标准：不编数字，提及可用指标列表）：
# 目前系统没有接入 GPU 指标。可查询的指标有：CPU 使用率、内存使用率、磁盘使用率。
```

失败排查：回答里的数字不是 37% → 模型没调工具（检查 `@Tool` 的 description 是否讲清了取值——模型靠它决定调不调）；404 → 包根或路由前缀问题；500 报工具执行异常 → `queryMetric` 方法内部错误，看应用日志。

**一问自查**：② 的回答里"没有编数字"说明什么？（答：工具的**失败返回**被模型当成了信息而不是错误——"不存在，可用列表"让模型能转述出路。这就是 §1.2 核心转念二：返回值是给模型看的数据。）

### 步骤 5：打字机与工具的现场感——SSE 流式

**步骤进度 · 步骤 5/6**：同步接口把工具调用黑盒成一个 200；SSE 让"模型起意调工具"变成肉眼可见的一帧。

**三问**：①它是干什么的——`/demo34/ops/chat/stream` 逐帧推事件（文本增量 + 工具调用开始）；②为什么此刻需要——工具有了，`TOOL_CALL_START` 事件才有内容（32/33 的 v1 无工具，只能透传文本增量；本篇不同——**工具事件就是本篇的戏**）；③为什么这么写——**保留全部事件类型透传**（不只 filter 文本增量）：`TOOL_CALL_START` 帧让运维值班能看见"它在查数"，这是后续治理篇目"决策可见"的产品地基。

在 `demo/demo34/controller/OpsChatController.java` **整类替换为**（相对步骤 4：新增流式方法与相关 import；同步方法逐字未动）：

```java
package demo.demo34.controller;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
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
 * 统一入口 —— 巡检助手的请求门。
 * 薄壳纪律：只做参数接收与转发。v2 起中间件治理在图纸构建链上，本类签名不变。
 */
@RestController
@RequestMapping("/demo34/ops")          // 全项目统一路由前缀 /demo34/**（00 篇 §7 铁律 1）
public class OpsChatController {

    private final HarnessAgent.Builder agentBuilder;

    public OpsChatController(HarnessAgent.Builder inspectAgentBuilder) {
        this.agentBuilder = inspectAgentBuilder;      // 注入图纸，不是实例
    }

    /** 问题 → 回答文本（同步）。 */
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

    /** ★ 本步新增：问题 → SSE 事件流（文本增量 + 工具调用事件全透传）。 */
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@RequestParam String userId,
                                                    @RequestParam String sessionId,
                                                    @RequestParam String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return Flux.using(agentBuilder::build,
                        agent -> agent.streamEvents(new UserMessage(message), ctx),
                        HarnessAgent::close)
                // 不 filter：工具事件（TOOL_CALL_START）与文本增量（TEXT_BLOCK_DELTA）都透传——
                // 值班要看见"它在查数"，这是 v3 决策留痕的产品侧预告
                .map(this::toFrame);
    }

    /** ★ 本步新增：事件 → SSE 帧（文本增量给正文，工具事件给状态行）。 */
    private ServerSentEvent<String> toFrame(AgentEvent event) {
        String data;
        if (event instanceof TextBlockDeltaEvent d) {
            data = d.getDelta();                                        // 正文增量
        } else if (event instanceof ToolCallStartEvent t) {
            data = "[调用工具] " + t.getToolCallName();                  // 工具调用状态行（工具名，javap 实证）
        } else {
            data = "";                                                  // 其余事件类型 v1 只透传事件名
        }
        return ServerSentEvent.<String>builder()
                .event(event.getType().getValue())
                .data(data)
                .build();
    }
}
```

**✅ 立即验证**（`-N` 关闭 curl 缓冲；URL 编码即"查一下 CPU 和内存"，encode 后见下）：

```bash
curl -N "http://localhost:8081/demo34/ops/chat/stream?userId=wu&sessionId=n2&message=%E6%9F%A5%E4%B8%80%E4%B8%8BCPU"
```

预期输出（SSE 帧；注意中间那帧 `TOOL_CALL_START`——工具调用第一次肉眼可见）：

```text
event:text_delta
data:我

event:text_delta
data:来查一下

event:tool_call_start
data:[调用工具] query_metric

event:text_delta
data:应用服务器

event:text_delta
data:CPU 当前为 37%……
```

失败排查：看不到 `tool_call_start` 帧 → 问法太笼统模型没打算调工具（换个明确要数据的问法），或 `toFrame` 的 `instanceof` 分支漏了；一次性输出 → curl 忘了 `-N`。

**一问自查**：为什么 32/33 项目的流式接口 filter 掉非文本事件，本篇却不 filter？（答：不是风格差异，是**内容差异**——它们 v1 无工具，非文本事件本来就不会出现；本篇的工具事件是有效信息，丢掉它就丢了"决策可见"。**filter 与否跟着"事件流里有什么、什么是信息"走**。）

### 步骤 6：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 6/6**：两项收口动作。

① **启动即全量冒烟**：

```bash
# 链路冒烟：同步（含工具真实值） + 流式（含工具事件帧）
curl -s -X POST "http://localhost:8081/demo34/ops/chat?userId=smoke&sessionId=smoke1" \
  -H "Content-Type: text/plain" -d "内存现在多少？" | grep -o "62%"
curl -s -N "http://localhost:8081/demo34/ops/chat/stream?userId=smoke&sessionId=smoke1&message=%E7%A3%81%E7%9B%98%E5%91%A2" | grep -c "tool_call_start"
# 预期输出（两行）：
# 62%
# 1
```

② **人工核对清单**（验收前过一遍）：

- [ ] 所有端点带 `/demo34` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] `@Tool` 方法参数全部带 `@ToolParam`（框架推导 Schema 依赖参数名）
- [ ] `readOnly`/`concurrencySafe` 声明与工具语义一致（v4 权限闸按声明放行）
- [ ] 工具返回值按"模型能据此推理"写（值带单位、无数据明说、不返回空话）
- [ ] `HarnessAgent` 实例只出现在 `Mono.using`/`Flux.using` 内部
- [ ] **治理逻辑零越位**：本篇没有审计/限流/权限代码出现在工具与 Controller 里（它们属于 v2+ 的中间件/闸门——ADR-3401 红线从第一篇就守）

**✅ 立即验证**：上面的冒烟命令即本步验证（两行全中 = 闭环成立）。

失败排查：grep 62% 无输出 → 模型没调工具（回查工具 description）；`tool_call_start` 计数为 0 → 同上，或 toFrame 分支漏改。

**一问自查**：清单最后一条为什么在 v1 就守？（答：治理红线不是 v2 才生效的规矩——**"现在写下的每一行业务代码，都要经得起治理层的审视"**；v1 若把审计日志写进工具方法体，v2 拆的时候就是事故。）

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 工具真实调用 | 回答中的指标值与内存表一致；改表值重问，回答跟着变（步骤 3 考考它 + 步骤 4 ①） |
| 2 | 工具失败优雅 | 查询不存在的指标时，回答转述可用列表而非编造数值（步骤 4 ②） |
| 3 | 工具事件可见 | SSE 流中 `tool_call_start` 帧出现且带工具名（步骤 5） |
| 4 | 多轮记忆延续 | 同 sessionId 连续追问（"内存呢？"）上下文连贯（会话快照机制默认生效） |
| 5 | 人设约束生效 | 要求执行变更操作时，回复"只有读取权限"类拒绝（人设规则 3 抽检——软约束口径） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-3401（治理以中间件/钩子形态挂链，不进业务代码） | v1 的工具与 Controller 零治理代码——"裸奔"是刻意的，且裸奔位置干净（无散落的治理逻辑可拆）；v2 的审计中间件将挂进图纸构建链 |
| ADR-3402（工具执行必过权限闸——平台强制） | `readOnly=true` 声明先行（步骤 3）——v4 闸门按声明放行的数据基础 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，三类问题浮现：

1. **工具调用全靠人盯**——值班想回看"昨天它查过哪些指标、模型为什么调"，没有任何记录。**调用无审计**（v2 解决：审计中间件挂链）
2. **起意过程是黑盒**——SSE 只在请求当下可见，事后问"它当时为什么调那个工具"，没人答得上。**决策无留痕**（v3 解决：钩子留痕）
3. **裸奔的执行权**——现在工具是只读的所以无妨，但下个迭代要加"执行变更"类工具，模型起意就执行？**权限闸缺位**（v4 解决：allow/deny/ask 三档 + HITL）

## 7. 合上书之前

**一句话带走**：**工具是"模型提议、代码执行、框架记账"——执行权在代码手里，这正是将来权限闸能存在的结构性原因。** v1 造的不是"一个能用的小助手"，是治理层未来每一刀的落点。

**合上书自测**（答不上就回看对应步骤）：

1. 怎么证明回答里的 37% 是工具查的而不是模型编的？（回看步骤 3 考考它：改表值重问，数跟着变）
2. 工具返回 String 合法，但返回"ok"为什么不合格？（回看 §1.2 转念二：返回值是给模型推理的数据）
3. `readOnly=true` 现在有什么用、将来有什么用？（回看步骤 3 三问 ③ 与步骤 4 自查：现在是声明，v4 是放行依据）
4. SSE 接口为什么本篇不 filter 事件、32/33 却 filter？（回看步骤 5 自查：filter 跟"什么是信息"走）
5. 如果把"记一笔调用日志"写进 `queryMetric` 方法体，违反什么？（回看步骤 6 清单 + ADR-3401：治理逻辑的位置在中间件/钩子/闸门）

**下一钩子**：被治理的对象立住了，而且它现在**完全裸奔**——下一版把中间件链挂上图纸：审计与限流先到岗（[02-中间件链治理.md](02-中间件链治理.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 步骤 6 冒烟连发 3 轮 | 三轮结构一致——最小闭环稳定 |
| 3 | 工具真实值复验 | 改表值 → 重问 → 回答跟随（工具调用未被后续改动漂移） |
| 4 | 治理越位检查 | 全篇 grep 无审计/限流/权限关键词出现在 `tools/` 与 `controller/`（ADR-3401 从第一篇守住） |

失败排查：①工具间歇不被调用 → 模型行为波动，description 语义可再收紧；②SSE 帧乱序 → 正常（事件流按产生顺序，文本与工具事件交错是机制本身）；③重启后指标变默认值 → 内存表本来就是启动态，无持久化（生产态升级路标）。

→ [02-中间件链治理.md](02-中间件链治理.md)

## 变更史

- 2026-10-31：初版（AgentScope Java 2.0.3 实证基线：`@Tool` 属性集（10 属性按 javap）/`@ToolParam` 三属性/`Toolkit.registerTool`/`HarnessAgent$Builder.toolkit(Toolkit)`/`ToolCallStartEvent.getToolCallName()` 全按本地 jar javap 与 [教程 26-AgentScopeJava框架] 01/04 篇口径）。
