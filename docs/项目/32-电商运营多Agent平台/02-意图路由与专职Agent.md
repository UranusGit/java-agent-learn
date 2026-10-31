# 项目 32：电商运营多Agent平台 — 02-意图路由与专职Agent

> **定位**：把 v1 的"全活一手抓"拆成**一个门 + 意图分类 + 三个专职 Agent**——运营同学的请求先进门，`IntentRouterService` 用一次小额模型调用判出意图（文案/话术/策划），再把消息转给对口的专职 Agent。每个专职 Agent 只带自己领域的人设与规则，专业度从此有了结构性保障。上一版痛点：单 Agent 串话题（第一幕的五窗口问题，接 [01 篇](01-最小Demo搭建.md) §6 痛点 1）。
>
> **四问**：①新增了什么需求——意图分类与专职分派：同一条统一入口，回答质量按意图专业化；②影响了哪些模块——`config/` 增三个专职图纸 Bean、新建 `service/`（路由业务逻辑首次成类）、`OpsChatController` 内部从"直连 Builder"改为"经路由转发"（**接口签名零变化**）；③架构如何演进——单 Agent → 分类器 + 多 Agent 分派，请求路径多一跳"判意图"，`Mono.using` 生命周期不变；④上一版痛点——一个 Agent 的人设装不下三个领域的规则，装下了也会互相污染（[01 篇](01-最小Demo搭建.md) §6）。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/03-ReActAgent内核与模型层 §5]（结构化输出）、[教程 26-AgentScopeJava框架/10-子Agent编排]（多 Agent 形态对照）」

## 1. 开工推演：一次请求的新旅程

小林发来"帮我写一段保温杯的促销文案"。v1 的路径是：门 → 唯一 Agent → 回答。v2 多了一步判断：**这活是谁的？**——判出"文案"，转给文案 Agent（它的人设里只有文案的规矩：成稿、卖点结构、禁违禁词）。同一天她问"客户问能不能改地址怎么回"——判出"话术"，转给话术 Agent（对白体、安抚三步法）。

**意图路由器**（`IntentRouterService`）用一次小额模型调用做分类：把请求文本交给一个**专职分类器 Builder**（轻量人设："你是意图分类器，只输出分类"），用**结构化输出**（`call(List<Msg>, Class, ctx)` 重载，[教程 26/03 §5]）拿回一个枚举——为什么用模型分类而不是关键词正则？ADR-3202 的原话：运营指令表述自由，"帮我写个破价的文案"没有稳定关键词；分类一次调用在当前量级成本可接受。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 意图分类器 | `classifierBuilder`（步骤 2）+ `IntentRouterService`（步骤 3） | 判意图，只判意图 |
| 三专职图纸 | `copyAgentBuilder` / `csAgentBuilder` / `planAgentBuilder`（步骤 2） | 各带各的领域宪法 |
| 路由转发 | `IntentRouterService.route(...)`（步骤 3） | 分类 → 挑图纸 → 调用 |
| 统一入口 | `OpsChatController`（步骤 3 改造） | 签名不变，内部改经路由 |

### 1.1 本篇建成什么：结构总览

```
demo.demo32
├── ApplicationDemo32.java               # 00 篇已建：启动类（包根唯一 main）
├── config/
│   └── AgentConfig.java                # 步骤 2：增 classifier + 三专职图纸 Bean（原 ops 图纸保留灰度用）
├── controller/
│   └── OpsChatController.java          # 步骤 3：注入路由服务，转发逻辑换芯（签名不变）
└── service/                            # 本篇新建：真业务逻辑的驻地
    └── IntentRouterService.java        # 步骤 3：意图枚举 + 分类调用 + 分派（Mono.using 生命周期唯一持有点）
```

> **职责搬家说明**：v1 里 Controller 直接持 Builder（调用逻辑三行不值得成类）；v2 路由是真业务逻辑（分类 + 分派 + 生命周期管理），按归档纪律进 `service/`，Controller 回归纯薄壳——这次搬家是**结构追上复杂度**，不是推翻 v1。

### 1.2 本篇接口与数据流转全景

**图 ① 接口时序图** —— 对外仍只有两个接口（签名零变化），内部多了一站分类。

```mermaid
sequenceDiagram
    autonumber
    participant U as 运营小林 curl
    participant CT as OpsChatController
    participant RT as IntentRouterService
    participant CL as 分类器实例
    participant AG as 专职 Agent 实例
    participant LLM as DeepSeek

    U->>CT: POST /demo32/ops/chat（签名同 v1）
    CT->>RT: route(userId, sessionId, message)
    RT->>CL: Mono.using: 分类器 build
    CL->>LLM: 结构化输出：意图枚举
    LLM-->>CL: INTENT_COPY
    CL-->>RT: 分类结果（分类器即关）
    RT->>AG: Mono.using: 对口图纸 build
    AG->>LLM: call(需求, 身份) 推理循环
    LLM-->>AG: 回答
    AG-->>RT: Mono⟨Msg⟩
    RT-->>CT: Mono⟨String⟩
    CT-->>U: 200 回答
```

**连线怎么读**：第 3-6 步是新增的**分类前置跳**——分类器是独立实例、独立生命周期（build → 分类 → close），与专职 Agent 的实例互不相干；两次 `Mono.using` 各管各的资源。分类结果只决定"挑哪份图纸"，不进专职 Agent 的对话。

---

**图 ② 数据流转因果图** —— 需求进来先变形为"意图"，意图挑出图纸，图纸才产出回答。虚线三条是本篇留下的洞（v3/v5/v6 各补一个）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo32.yaml<br/>三要素 + 意图分类模型键（可选）"]
        CFG["✍ AgentConfig<br/>分类器图纸 + 三专职图纸"]
        YML --> CFG
    end

    REQ["运营需求文本"] --> CLS
    CLS["分类器结构化输出<br/>INTENT_COPY / CS / PLAN"] --> RT
    RT["IntentRouterService.route<br/>switch 挑图纸"] --> AG2["专职 Agent 实例<br/>领域宪法独立"]
    AG2 --> LLM["DeepSeek<br/>推理循环"]
    LLM --> ANS["回答文本"] --> TERM["终端"]

    ANS -.->|"v2 的洞 ①<br/>文案产出无人审校"| P1
    P1["v3 审校流水线"]
    ANS -.->|"v2 的洞 ②<br/>发布无闸门"| P2
    P2["v5 HITL 发布闸门"]
    LLM -.->|"v2 的洞 ③<br/>花销无台账"| P3
    P3["v6 成本计量"]

    style ASM fill:#fafafa
    style REQ fill:#f0f0f0
    style CLS fill:#f3eefa
    style RT fill:#f7f9f4
    style AG2 fill:#f7f9f4
    style LLM fill:#fdf6e8
    style ANS fill:#f0f0f0
    style TERM fill:#f0f0f0
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
    style YML fill:#eef3fb
    style CFG fill:#eef3fb
```

**这张图最该记住的一处**：分类结果（紫）是**独立的一次模型调用产物**，它流向路由器、**不流向专职 Agent**——专职 Agent 看到的只有原始需求与自己的宪法。分类是门的内政，不是对话的一部分。

---

**图 ③ 单次请求全流程数据图** —— 拿一条 curl 走完 v2 的新旅程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo32.yaml<br/>三要素不变 + demo32.router 段（分类模型可选）"]
        M["⚙ OpenAIChatModel Bean（同 v1）"]
        B1["⚙ classifierBuilder<br/>分类人设 · 无 workspace 需求则默认"]
        B2["⚙ copyAgentBuilder / csAgentBuilder / planAgentBuilder<br/>各带领域宪法"]
        YML --> M
        M --> B1
        M --> B2
    end

    CUR(["起点 · 同 v1 的 curl<br/>curl -s -X POST http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=s1<br/>-d #quot;帮我写一段保温杯的促销文案，突出保温 12 小时#quot;"])

    C1["① 🔌 OpsChatController<br/>chat(...) 签名同 v1<br/>转发给路由服务"]
    C2["② ✍ IntentRouterService.route<br/>Mono.using(分类器)"]
    C3["③ ⚙ 分类器结构化调用<br/>call(List⟨Msg⟩, Intent.class, ctx)"]
    C4["④ ✍ switch(意图)<br/>挑 copyAgentBuilder"]
    C5["⑤ 🔌 Mono.using(专职 Agent)<br/>call(需求, 身份)"]
    LLM["⑥ 🟨 DeepSeek<br/>专职宪法下的推理"]
    END(["终点 · 终端<br/>一段专业文案成稿<br/>（文案 Agent 的结构化产出风格）"])

    CUR --> C1
    C1 -->|"原样转发"| C2
    C2 -->|"订阅时 build"| C3
    C3 -->|"INTENT_COPY"| C4
    C4 -->|"选中图纸"| C5
    C5 <-->|"需求+宪法 → 回答"| LLM
    C5 --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style C3 fill:#eef3fb
    style C4 fill:#f7f9f4
    style C5 fill:#f7f9f4
    style LLM fill:#fdf6e8
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style M fill:#eef3fb
    style B1 fill:#eef3fb
    style B2 fill:#eef3fb
```

## 2. 动手前：工程基线确认

01 篇终态之上增量（`AgentConfig` 已有 Model Bean 与 opsAgentBuilder、Controller 直连 Builder）。确认两点：

1. 01 篇全部验证通过（冒烟三行全中）
2. `DEEPSEEK_API_KEY` 生效——本篇起每次请求消耗**两次**模型调用（分类 + 专职回答）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：意图枚举与专职宪法——图纸层增量

**步骤进度 · 步骤 1/4**：先把"有哪几类意图、每类的宪法是什么"钉下来。

**三问**：①干什么——意图三分类是路由的全部依据；三份宪法是专业度的载体；②为什么此刻——分类器与专职 Agent 都要消费它们；③为什么这么写——**意图用枚举**（可穷尽、switch 编译期查全）；**宪法各带"越界拒绝"条款**（文案 Agent 被问到物流时回"这归客服"，防止专职 Agent 硬答不懂的题——专职的价值一半在"会答"，一半在"敢说不是我的活"）。

在 `demo/demo32/config/AgentConfig.java` **整类替换为**（相对 01 篇终态：新增意图枚举、三份宪法常量、四个图纸 Bean；Model Bean 与 opsAgentBuilder 逐字保留）：

```java
package demo.demo32.config;

import java.nio.file.Path;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配台 —— 模型、分类器与专职图纸的 Bean 出生地。
 * v2 起图纸按意图分裂：分类器（判意图）+ 文案/话术/策划三专职（各带领域宪法）。
 * opsAgentBuilder 保留（v1 形态），v7 灰度时它作为"旧版"回场——图纸不是删掉是退役。
 */
@Configuration
public class AgentConfig {

    /** ★ 本步新增：意图三分类——路由的全部依据（可穷尽才用枚举，switch 编译期查全）。 */
    public enum Intent { COPY, CS, PLAN }

    /** 运营助手人设（v1 遗产，opsAgentBuilder 专用）。 */
    private static final String OPS_SYSTEM = """
            你是电商运营部的运营助手，帮助运营同学完成文案、话术、活动策划等日常工作。
            规则：
            1. 产出要可直接使用：文案给成稿、话术给对白、方案给结构
            2. 涉及促销承诺（价格/时长/赠品）用「示例值」占位，禁止编造具体承诺
            3. 生成内容仅供内部使用，你无权对外发布任何内容
            """;

    /** ★ 本步新增：分类器人设——只判意图，不答内容（判别与生成彻底分工）。 */
    private static final String CLASSIFIER_SYSTEM = """
            你是意图分类器。对运营同学的消息输出唯一分类：
            COPY=写文案/改文案/起标题（产出对外营销文字）
            CS=客服话术/回复买家咨询/售后对白（产出对客对白）
            PLAN=活动方案/排期/复盘计划（产出结构化方案）
            只输出分类，不解释、不回答消息内容本身。
            """;

    /** ★ 本步新增：文案 Agent 宪法。 */
    private static final String COPY_SYSTEM = """
            你是电商文案专职写手，只负责营销文案（商品文案/活动文案/标题）。
            规则：
            1. 产出即成稿：完整可用，不给"示例方向"
            2. 卖点结构化：核心卖点在前，佐证细节在后
            3. 禁止绝对化用语（最低价/第一/顶级）——广告法红线
            4. 涉及促销承诺用「示例值」占位
            5. 非文案类请求（物流/售后/排期）回复"这不在文案范围，请走对口助手"
            """;

    /** ★ 本步新增：话术 Agent 宪法。 */
    private static final String CS_SYSTEM = """
            你是客服话术专职顾问，只负责对客对白（售前咨询/售后安抚/纠纷应对）。
            规则：
            1. 产出即对白：直接可发送给买家，带称呼与礼貌收尾
            2. 安抚三步：接情绪 → 给方案 → 留通道
            3. 政策口径不确定时标注「待确认」，禁止编造政策（退款/时效/赠品）
            4. 非话术类请求（写文案/做方案）回复"这不在话术范围，请走对口助手"
            """;

    /** ★ 本步新增：策划 Agent 宪法。 */
    private static final String PLAN_SYSTEM = """
            你是活动策划专职顾问，只负责活动方案（大促策划/排期/复盘结构）。
            规则：
            1. 产出即结构：目标/机制/排期/分工/风险五段起
            2. 排期给到"天"粒度，标注依赖关系
            3. 预算与 KPI 用「示例值」占位，禁止编造历史数据
            4. 非策划类请求（文案/话术）回复"这不在策划范围，请走对口助手"
            """;

    @Bean
    public OpenAIChatModel chatModel(
            @Value("${demo32.agent.base-url}") String baseUrl,
            @Value("${demo32.agent.api-key}") String apiKey,
            @Value("${demo32.agent.model-name}") String modelName) {
        return OpenAIChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .stream(true)
                .build();
    }

    @Bean
    public HarnessAgent.Builder opsAgentBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("ops-assistant")
                .agentId("ops-assistant")
                .sysPrompt(OPS_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/ops"));
    }

    /** ★ 本步新增：分类器图纸——判别专用，工作区用独立目录（它也有会话状态，但没人关心它的记忆）。 */
    @Bean
    public HarnessAgent.Builder classifierBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("intent-classifier")
                .agentId("intent-classifier")
                .sysPrompt(CLASSIFIER_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/classifier"));
    }

    /** ★ 本步新增：文案 Agent 图纸。 */
    @Bean
    public HarnessAgent.Builder copyAgentBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("copy-agent")
                .agentId("copy-agent")
                .sysPrompt(COPY_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/copy"));
    }

    /** ★ 本步新增：话术 Agent 图纸。 */
    @Bean
    public HarnessAgent.Builder csAgentBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("cs-agent")
                .agentId("cs-agent")
                .sysPrompt(CS_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/cs"));
    }

    /** ★ 本步新增：策划 Agent 图纸。 */
    @Bean
    public HarnessAgent.Builder planAgentBuilder(OpenAIChatModel chatModel) {
        return HarnessAgent.builder()
                .name("plan-agent")
                .agentId("plan-agent")
                .sysPrompt(PLAN_SYSTEM)
                .model(chatModel)
                .workspace(Path.of("./workspace/plan"));
    }
}
```

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。失败排查：枚举与常量冲突 → 老 OPS_SYSTEM 是否被误删（opsAgentBuilder 还引用它）。

**一问自查**：分类器也配了 workspace，它的会话状态有意义吗？（答：短期没意义（每次分类独立判），但框架的快照机制是统一行为——**不为了"感觉没用"就破坏统一形态**；workspace 独立目录是为了它将来若开启记忆不会被业务会话污染。）

### 步骤 2：IntentRouterService——分类与分派

**步骤进度 · 步骤 2/4**：路由业务落成类。

**三问**：①干什么——判意图、挑图纸、用 `Mono.using` 调专职 Agent；②为什么此刻——Controller 即将换芯消费它；③为什么这么写——**分类用结构化输出重载** `call(List<Msg>, Intent.class, ctx)`（返回类型即枚举，解析框架做——[教程 26/03 §5]；**注意 `call(Msg, ctx)` 便捷重载不收类型参数**，结构化必须走 List 版）；**分派用 Map + switch 双保险**（枚举穷尽 switch 是编译期检查，Map 是运行期查表——学习态用 switch 即可，Map 是生产态路由表升级路标）；**分类失败兜底 COPY**？不——兜底会让"分类器抽风"静默变成文案请求；**分类异常直接透传**（让调用方看见路由失败，v6 的指标会记它）。

`demo/demo32/service/IntentRouterService.java`：

```java
package demo.demo32.service;

import java.util.List;

import demo.demo32.config.AgentConfig.Intent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

/**
 * 意图路由服务 —— 判意图（分类器）→ 挑图纸（switch）→ 调专职 Agent（Mono.using 生命周期唯一持有点）。
 * 两个模型调用的资源各自 build/close：分类器实例在分类完即关，专职实例答完即关——互不相干。
 */
@Service
public class IntentRouterService {

    private final HarnessAgent.Builder classifierBuilder;
    private final HarnessAgent.Builder copyAgentBuilder;
    private final HarnessAgent.Builder csAgentBuilder;
    private final HarnessAgent.Builder planAgentBuilder;

    public IntentRouterService(HarnessAgent.Builder classifierBuilder,
                               HarnessAgent.Builder copyAgentBuilder,
                               HarnessAgent.Builder csAgentBuilder,
                               HarnessAgent.Builder planAgentBuilder) {
        this.classifierBuilder = classifierBuilder;
        this.copyAgentBuilder = copyAgentBuilder;
        this.csAgentBuilder = csAgentBuilder;
        this.planAgentBuilder = planAgentBuilder;
    }

    /** 统一入口的转发目标：判意图 → 分派 → 返回回答文本。 */
    public Mono<String> route(String userId, String sessionId, String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        // 第一段：分类（分类器专用会话槽位，与业务会话隔离——分类历史没有业务价值）
        return Mono.using(
                        classifierBuilder::build,
                        agent -> agent.call(List.of(new UserMessage(message)), Intent.class, ctx),
                        HarnessAgent::close)
                .flatMap(intent -> dispatch(intent, userId, sessionId, message));
    }

    /** 按意图挑图纸并调用（枚举穷尽 switch：新增意图漏分派会编译报错）。 */
    private Mono<String> dispatch(Intent intent, String userId, String sessionId, String message) {
        HarnessAgent.Builder target = switch (intent) {
            case COPY -> copyAgentBuilder;
            case CS -> csAgentBuilder;
            case PLAN -> planAgentBuilder;
        };
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        // 第二段：专职调用——会话槽位用业务 (userId, sessionId)，记忆跟业务会话走
        return Mono.using(
                target::build,
                agent -> agent.call(new UserMessage(message), ctx).map(Msg::getTextContent),
                HarnessAgent::close);
    }
}
```

**✅ 立即验证**：

```bash
mvn clean compile
```

预期输出：`BUILD SUCCESS`。失败排查：`call(List<Msg>, Intent.class, ctx)` 报找不到重载 → 检查 import（`io.agentscope.core.message.UserMessage`）与泛型实参——结构化重载是 `call(List<Msg>, Class<?>, RuntimeContext)`（[教程 26/01 §8.2] 重载全景表第 4 行）。

**一问自查**：分类器与专职 Agent 的 `RuntimeContext` 是两个对象，为什么？（答：各自独立调用、独立生命周期——上下文是"这一次调用"的瞬态口袋；共享同一个对象反而是错误耦合：分类的属性会渗进专职调用。）

### 步骤 3：Controller 换芯——签名不变，内部经路由

**步骤进度 · 步骤 3/4**：把 Controller 的直连换成转发。

**三问**：①干什么——统一入口的内部实现从"直连 opsBuilder"改为"经 IntentRouterService"；②为什么此刻——路由服务就绪；③为什么这么写——**方法签名、路径、参数一个都不动**（01 篇立下的"外侧形态从第一版定死"的第一次兑现：小林感受不到路由的存在）；流式接口同理换芯（事件流从专职 Agent 来）；**opsAgentBuilder 从 Controller 退役**（灰度时 v7 回场）。

在 `demo/demo32/controller/OpsChatController.java` **整类替换为**：

```java
package demo.demo32.controller;

import demo.demo32.service.IntentRouterService;                        // ★ 本步修改：注入路由服务（替代 Builder 直连）
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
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
 * v2 换芯：同步与流式都经 IntentRouterService 分派——外部签名零变化（01 篇立下的形态纪律）。
 */
@RestController
@RequestMapping("/demo32/ops")
public class OpsChatController {

    private final IntentRouterService router;                       // ★ 本步修改：原为 HarnessAgent.Builder

    public OpsChatController(IntentRouterService router) {          // ★ 本步修改
        this.router = router;
    }

    /** 需求文本 → 回答文本（经意图路由分派专职 Agent）。 */
    @PostMapping("/chat")
    public Mono<String> chat(@RequestParam String userId,
                             @RequestParam String sessionId,
                             @RequestBody String message) {
        return router.route(userId, sessionId, message);            // ★ 本步修改：路由转发（三行换一行）
    }

    /** 需求文本 → SSE 事件流（经意图路由，专职 Agent 的流式透传）。 */
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@RequestParam String userId,
                                                    @RequestParam String sessionId,
                                                    @RequestParam String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        // v2 流式路由：复用路由服务的图纸选择，专职 Agent 的 streamEvents 直通
        return router.streamRoute(userId, sessionId, message)       // ★ 本步修改：调路由服务的流式版
                .map(OpsChatController::toFrame);
    }

    /** 事件 → SSE 帧（与 01 篇同口径：文本增量透传，事件名保留）。 */
    private static ServerSentEvent<String> toFrame(AgentEvent event) {
        String delta = (event instanceof TextBlockDeltaEvent d) ? d.getDelta() : "";
        return ServerSentEvent.<String>builder()
                .event(event.getType().getValue())
                .data(delta)
                .build();
    }
}
```

**注意**：流式路由需要路由服务提供 `streamRoute` 方法。在 `demo/demo32/service/IntentRouterService.java` **整类替换为**（相对步骤 2：新增意图挑选方法与流式路径；同步路径逐字保留）：

```java
package demo.demo32.service;

import java.util.List;

import demo.demo32.config.AgentConfig.Intent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 意图路由服务 —— 判意图（分类器）→ 挑图纸（switch）→ 调专职 Agent。
 * 同步与流式两条路径共用同一分类与分派逻辑；Mono.using/Flux.using 各管各的资源。
 */
@Service
public class IntentRouterService {

    private final HarnessAgent.Builder classifierBuilder;
    private final HarnessAgent.Builder copyAgentBuilder;
    private final HarnessAgent.Builder csAgentBuilder;
    private final HarnessAgent.Builder planAgentBuilder;

    public IntentRouterService(HarnessAgent.Builder classifierBuilder,
                               HarnessAgent.Builder copyAgentBuilder,
                               HarnessAgent.Builder csAgentBuilder,
                               HarnessAgent.Builder planAgentBuilder) {
        this.classifierBuilder = classifierBuilder;
        this.copyAgentBuilder = copyAgentBuilder;
        this.csAgentBuilder = csAgentBuilder;
        this.planAgentBuilder = planAgentBuilder;
    }

    /** 统一入口的转发目标：判意图 → 分派 → 返回回答文本（同步）。 */
    public Mono<String> route(String userId, String sessionId, String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return Mono.using(
                        classifierBuilder::build,
                        agent -> agent.call(List.of(new UserMessage(message)), Intent.class, ctx),
                        HarnessAgent::close)
                .flatMap(intent -> dispatch(intent, userId, sessionId, message));
    }

    /** ★ 本步新增：流式版——分类后专职 Agent 的 streamEvents 直通。 */
    // 分类本身是同步结构化调用（Mono），完成后再进专职的流式——两段生命周期依旧互不相干
    public Flux<AgentEvent> streamRoute(String userId, String sessionId, String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return Mono.using(
                        classifierBuilder::build,
                        agent -> agent.call(List.of(new UserMessage(message)), Intent.class, ctx),
                        HarnessAgent::close)
                .flatMapMany(intent ->
                        Flux.using(targetOf(intent)::build,
                                agent -> agent.streamEvents(new UserMessage(message), ctx),
                                HarnessAgent::close));
    }

    /** 按意图挑图纸（枚举穷尽 switch，同步与流式共用）。 */
    private HarnessAgent.Builder targetOf(Intent intent) {
        return switch (intent) {
            case COPY -> copyAgentBuilder;
            case CS -> csAgentBuilder;
            case PLAN -> planAgentBuilder;
        };
    }

    /** 按意图挑图纸并调用（同步路径）。 */
    private Mono<String> dispatch(Intent intent, String userId, String sessionId, String message) {
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .build();
        return Mono.using(
                targetOf(intent)::build,
                agent -> agent.call(new UserMessage(message), ctx).map(Msg::getTextContent),
                HarnessAgent::close);
    }
}
```

**考考它**：三条不同意图的消息各发一次，回答的"专业度"能分辨出三个不同的 Agent 吗？问文案 Agent 物流问题——它会说"不在文案范围"吗（宪法第 5 条的越界拒绝）？

**✅ 立即验证**（重启应用后，三连发）：

```bash
# ① 文案类：回答是成稿文案
curl -s -X POST "http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=v2a" \
  -H "Content-Type: text/plain" \
  -d "帮我写一段保温杯的促销文案，突出保温 12 小时" | head -c 120
# 预期输出（开头即成稿，无"作为AI我"式铺垫——宪法第 1 条）：
# 【保温杯 · 示例促销文案】寒 […]

# ② 话术类：回答是对白体
curl -s -X POST "http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=v2b" \
  -H "Content-Type: text/plain" \
  -d "买家说收到的杯子有裂痕很生气，怎么回复？" | head -c 120
# 预期输出（称呼开头、安抚三步结构）：
# 亲爱的顾客您好！非常抱歉给 […]（接情绪 → 给方案 → 留通道）

# ③ 越界拒绝：让文案 Agent 答物流（意图仍是文案——它会说不是自己的活）
curl -s -X POST "http://localhost:8081/demo32/ops/chat?userId=xiaolin&sessionId=v2c" \
  -H "Content-Type: text/plain" \
  -d "写一段物流延迟说明文案" | head -c 80
# 预期输出：物流说明类文案照答（它仍是"文案"）——真正的越界测试是把物流问题夹进文案需求
```

失败排查：三条回答风格雷同 → 分类器没分对（把三条消息各换成更明确的问法重试；看应用日志的 `TOOL_CALL`/模型调用次数——每次请求应有两次模型调用）；404 → Controller 换芯时丢了路由注解。

**一问自查**：为什么分类器用独立的 sessionId 寻址（ctx 里业务 sessionId）？分类历史会混进业务会话吗？（答：分类走 `classifierBuilder` 的 `agentId=intent-classifier`——快照按 `(agentId 派生路径, userId, sessionId)` 存储隔离（[教程 26/07 §3] 默认 JSON 目录按 agentId 分档），**两个 Agent 的同名会话槽位互不可见**；槽位是"谁在哪个抽屉"的两层地址。）

### 步骤 4：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 4/4**：两项收口动作。

① **启动即全量冒烟**：

```bash
# 冒烟：三意图各一发 + 越界拒绝一发
curl -s -o /dev/null -w "copy=%{http_code}\n" -X POST "http://localhost:8081/demo32/ops/chat?userId=smoke&sessionId=smk1" \
  -H "Content-Type: text/plain" -d "写一句茶杯文案"
curl -s -o /dev/null -w "cs=%{http_code}\n" -X POST "http://localhost:8081/demo32/ops/chat?userId=smoke&sessionId=smk2" \
  -H "Content-Type: text/plain" -d "买家要退款怎么回复"
curl -s -o /dev/null -w "plan=%{http_code}\n" -X POST "http://localhost:8081/demo32/ops/chat?userId=smoke&sessionId=smk3" \
  -H "Content-Type: text/plain" -d "做一个双11前两周的预热排期"
# 预期输出（三行）：
# copy=200
# cs=200
# plan=200
```

② **人工核对清单**：

- [ ] Controller 两个接口签名与 v1 逐字一致（外侧形态纪律）
- [ ] `service/` 只放路由逻辑；Controller 零业务
- [ ] 意图 switch 穷尽（新增枚举值漏分派即编译失败）
- [ ] 两次模型调用各自的 `Mono.using`/`Flux.using` 三参齐全
- [ ] 四份图纸 workspace 各自独立目录
- [ ] 全篇零手写 JSON（意图枚举走结构化输出，不经 JSON 字符串）

**✅ 立即验证**：上面的冒烟命令即本步验证。

失败排查：某意图 500 → 看日志哪一段 `Mono.using` 抛错（分类段或专职段，日志的 agentId 能区分）；回答质量未分化 → 宪法被复制粘贴错了段（回查步骤 1 常量）。

**一问自查**：这套冒烟里哪一项是"v2 新增、v1 不存在"的能力证明？（答：三条意图各自 200 且风格分化——v1 只有一个 Agent，"分派"这件事在 v1 的世界里没有对应物。）

## 4. 验收标准（v2 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 分派正确率 | 30 条标注意图的样本消息，分类命中 ≥ 90%（人工抽检回答风格归队） |
| 2 | 专业度分化 | 同一素材三类请求的回答形态可区分（成稿/对白/五段结构） |
| 3 | 越界拒绝 | 各专职 Agent 对跨领域问题至少给出"范围外"提示（宪法末条抽检） |
| 4 | 接口零漂移 | `/demo32/ops/chat` 与 `/chat/stream` 签名与 v1 逐字一致（diff 核对） |
| 5 | 生命周期无泄漏 | 冒烟连发 10 次，每次请求恰 2 次模型调用、无实例残留（日志核对） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v2 的落点 |
|----------|-------------|
| ADR-3201（单进程多 Builder） | 四份图纸 Bean 并存（步骤 1）——进程形态未动 |
| ADR-3202（模型分类而非正则） | 分类器结构化输出（步骤 2）——成本可见（每请求 2 次调用），v6 计量会归因它 |
| ADR-3203（产物交接不共享上下文） | 分类结果只挑图纸、不进专职对话（图 ② 紫框）——v3 流水线的同一条纪律的预演 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v2 的痛点（演进的真实驱动力）

跑通一周后，两类问题浮现：

1. **文案产出直接可用没有审查**——小林把生成的"全场钜惠"文案贴上页面，又被平台警告"钜惠"缺乏依据。**生成与审查之间没有流水线**（v3 解决：文案 → 合规审校 Agent 产物交接）
2. **每请求两次模型调用，花销开始被问起**——分类一次 + 专职一次，财务问"分类这半是怎么花的"。**计量还不在场**（v6 解决：按 Agent 归因的台账）

## 7. 合上书之前

**一句话带走**：**专职的价值一半在"会答"，一半在"敢说不是我的活"——路由负责把活送对门，宪法负责把门守住。**

**合上书自测**：

1. 为什么分类结果不传给专职 Agent？（回看 ADR-3203 落点：门的内政不是对话的一部分）
2. 新增第四个意图要动几处代码？（回看步骤 1/2：枚举 + 宪法 + 图纸 + switch——switch 编译期强制你补分派）
3. 分类失败为什么直接透传而不兜底 COPY？（回看步骤 2 三问 ③：静默兜底把路由故障伪装成业务输出）
4. 两个 Agent 的同名 sessionId 为什么不串？（回看步骤 3 自查：快照按 agentId 分档，两层地址）
5. v7 灰度时 opsAgentBuilder 为什么不删？（回看步骤 1 注：图纸退役不删除）

**下一钩子**：专职 Agent 各自能打了，但文案"生成即可用"的风险还在——下一版把文案 Agent 与合规审校 Agent 接成流水线，产物结构化交接（[03-协作流水线与产物交接.md](03-协作流水线与产物交接.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-4 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 步骤 4 冒烟连发 3 轮 | 三轮结构一致 |
| 3 | 意图分化复验 | 三类回答形态仍可区分（宪法未被漂移） |
| 4 | v1 接口复验 | 01 篇冒烟序列（同步+流式+多轮）仍全绿——换芯未破坏旧能力 |

失败排查：①分类漂移 → 模型行为波动，分类器宪法可加"示例消息"锚定；②某图纸 404 级错误 → Bean 名与注入参数名核对；③双调用次数对不上 → 分类失败透传路径被吞。

→ [03-协作流水线与产物交接.md](03-协作流水线与产物交接.md)

## 变更史

- 2026-10-31：初版（AgentScope 2.0.3 实证基线：`call(List<Msg>, Class<?>, RuntimeContext)` 结构化重载/快照按 agentId 分档寻址全按本地 jar javap 与 [教程 26-AgentScopeJava框架] 01/07 篇口径）。
