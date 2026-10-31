# 项目 33：研发知识管家Agent平台 — 01-最小 Demo：知识问答助手与它的记性

> **定位**：搭起一个**能跑的知识问答助手**——开发者从一个会话入口提问，助手回答研发流程/架构约定类问题；同步问答与 SSE 流式两条路都通，**同一会话多轮记忆延续、重启应用后记忆还在**。本篇刻意不做记忆压缩、不做知识文件入库、不做计划模式——先让"一个助手 + 它的记性"这件事本身立住。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo33`、单应用、端口 8081、单 profile `demo33`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 30 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**——所有类只在被使用的步骤出现。动笔前建议先读 §1.2 的开工推演；再扫一眼 §1.4 的三张全景图，全篇接口与数据流转一次看清。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/01-环境搭建与第一个智能体]（生命周期与调用入口）、[教程 26-AgentScopeJava框架/07-状态持久化与会话]（快照机制）、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]」

## 1. 为什么第一版只做"一个助手 + 它的记性"

先把范围说清楚：本篇**不做压缩、不做知识文件、不做计划**——这些在后面各有专篇（03/04/05）。第一版只干一件事：**让提问进、让回答出，且"记性"从第一版就按框架的终态机制跑**。

为什么记性要第一天就对？因为知识管家的全部价值（00 篇 §1.3）就是"它记得住"——如果 v1 用"把历史拼进 Prompt"这类手搓方式凑合，02 篇的状态管线、03 篇的记忆压缩就全要推倒重来。框架的快照机制（AgentState 按身份存取）是**默认就在跑的**，v1 的任务是把它**接对、验明**：身份怎么传、快照落哪、跨重启怎么恢复——02 篇做的只是"把默认行为升级为显式治理"。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的知识问答助手：会话入口提问 → 返回带白话解释的回答（同步 + SSE 流式），多轮记忆延续、跨重启恢复 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → AgentConfig（装配）→ HarnessAgent（请求级实例）→ DeepSeek + 快照存储；无压缩、无知识文件、无计划 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"助手能力本身还不存在" |

**本迭代明确不做**：不做记忆压缩（v3）、不做工作区知识入库与出处引用（v4）、不做计划模式（v5）、不做多用户隔离治理（v6）、不做指标（v7）。**其中"多用户"有个例外**：`userId` 参数 v1 就要传——不是提前做隔离功能，而是**身份是快照寻址的一半**（`(userId, sessionId)`），身份不传，快照机制根本跑不起来。

### 1.2 一次开工推演：一个问题从进门到出回答（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 6 个步骤里的每个类，都能在这段推演里找到自己的角色。

新人小赵入职第一天，想知道"生产库的变更流程"。第一幕里他问三个人得到三个答案；现在他有了知识管家——但今天这个管家还是一张白纸（知识文件 v4 才入库），它能做的是：**以助手的身份、带着"研发团队助手"的口径**回答问题，并且**记住跟他聊过的每一句**。

本篇要建的，就是这个助手的第一版。它是一间只有两个工位的小作坊：

- **装配台（`AgentConfig`）**：启动时装配两样 Bean——**模型**（`OpenAIChatModel`，进程级单例）和**管家图纸**（`HarnessAgent.Builder`，进程级只读模板：研发助手人设 + 专属工作区）。注意图纸带了一个**专属工作区目录**（`./workspace/kb`）——知识管家与项目 32 的运营助手从此各住各家（工作区是它后天花文件、记任务的底盘，v1 先把"户口"落对）；
- **会话入口（`KnowledgeChatController`）**：`/demo33/kb/chat`，收下"谁（userId）、哪段会话（sessionId）、什么问题（message）"，用 `Mono.using` 现场把图纸 build 成管家、让管家干活、三出口关闭；
- **知识管家（HarnessAgent 实例）**：拿到问题跑推理循环——先凭 `(userId, sessionId)` 读回快照（历史对话），再回答，再把本轮追加进快照回存。**实例生灭、快照长存**——这就是它全部的"记性"；
- **快照存储（框架默认）**：`~/.agentscope/state`（系统属性可改根）。v1 不碰它的配置，但要知道它在那——步骤 5 会亲手戳一戳。

**核心转念有两句**。第一句：**记忆是寻址出来的，不是攒出来的**。直觉说"多轮对话=把历史消息攒在内存里传给模型"——手搓历史在重启那一刻清零，而且并发下谁的记录串谁的都说不清。框架的答案是：每轮调用带着身份进门，框架按身份读快照、答完回存——**记忆跟人走（身份寻址），不跟进程走**。第二句：**人设定口径，快照定连续，各管一件事**。小赵拿到"三个答案"的病根（第一幕）是口径散落；助手的人设（System Prompt）是口径的落点——它约束"怎么答"，快照约束"接着聊"，两件事别混在一段代码里。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 装配台 | `AgentConfig`（步骤 2） | 装出 Model Bean 与管家图纸 Bean（带专属工作区） |
| 会话入口 | `KnowledgeChatController`（步骤 3 占同步 → 步骤 4 增流式） | 收单、按会话建管家、回回答 |
| 知识管家 | `HarnessAgent` 实例（步骤 3 起每请求现场生成） | 读快照 → 回答 → 追加回存 |
| 快照存储 | 框架默认 `~/.agentscope/state`（步骤 5 验证） | 会话状态的落盘处——记性的实体 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo33
├── ApplicationDemo33.java               # 00 篇已建：启动类，放包根让组件扫描覆盖全部子包（包根唯一 main）
├── config/                              # 装配/配置类：Bean 的出生地（本篇装配模型与管家图纸）
│   └── AgentConfig.java                # 步骤 2：Model Bean（进程级）+ HarnessAgent.Builder Bean（带工作区）
└── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
    └── KnowledgeChatController.java    # 步骤 3：POST /demo33/kb/chat（同步）；步骤 4 增 SSE；步骤 5 只验证不改码
```

> 本篇没有 `service/`：调用逻辑三行（Mono.using），薄到不值得单独成类——02 篇状态显式治理出现时 `service/` 才建立。`workspace/kb/` 目录由框架在工作区首次使用时自建，不需要手建。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

**图 ① 接口时序图** —— 本篇对外两个接口（都挂在 `/demo33/kb` 下）。

```mermaid
sequenceDiagram
    autonumber
    participant U as 开发者 curl
    participant CT as KnowledgeChatController
    participant AG as HarnessAgent 实例
    participant LLM as DeepSeek
    participant ST as 快照存储

    Note over U,ST: 接口 ① 同步问答 —— POST /demo33/kb/chat
    U->>CT: userId + sessionId + 问题
    CT->>AG: Mono.using: build() 出实例
    AG->>ST: 按 (userId, sessionId) 读快照
    ST-->>AG: 历史对话（首轮为空）
    AG->>LLM: call(问题 + 历史, 身份)
    LLM-->>AG: 回答
    AG->>ST: 追加本轮 → 回存快照
    AG-->>CT: Mono⟨Msg⟩
    CT-->>U: 200 回答文本
    CT->>AG: close()（三出口必关）

    Note over U,LLM: 接口 ② SSE 流式 —— GET /demo33/kb/chat/stream（同一生命周期，逐帧返回）
    U->>CT: userId + sessionId + 问题
    CT->>AG: Flux.using: build() 出实例
    AG->>LLM: streamEvents(问题, 身份)
    LLM-->>AG: 逐帧事件（文本增量）
    CT-->>U: SSE 逐帧（event 名 + 增量文本）
```

**连线怎么读**：接口 ① 特意画出**快照的读与写两根线**——它们发生在一次 `call` 的内部（回答前后），这是"记性"在时序上的位置。两个接口底层生命周期完全一致；流式的差别只在消费形态。

---

**图 ② 数据流转因果图** —— 问题进来是一段字符串，出去是一段回答；中间经过"快照读回 → 推理 → 快照回存"的循环。右下三条虚线是本篇**故意留下的洞**（v3 / v4 / v5 各补一个）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo33.yaml<br/>demo33.agent.* 三要素 + workspace"]
        CFG["✍ AgentConfig<br/>Model Bean + 管家图纸 Bean"]
        YML --> CFG
    end

    Q["开发者的问题<br/>userId + sessionId + message"] --> AG
    AG["HarnessAgent 实例<br/>每请求 build · 用完即关"] <-->|"读回历史 / 回存追加"| ST
    ST["快照存储（框架默认）<br/>~/.agentscope/state"] 
    AG --> LLM
    LLM["DeepSeek<br/>跨进程 · 按 token 计费"] --> ANS
    ANS["回答文本<br/>同步: 一段 · 流式: 逐帧"] --> TERM["终端 · 回答"]

    ANS -.->|"v1 的洞 ①<br/>会话长了没有治理"| P1
    P1["v3 记忆压缩"]
    ANS -.->|"v1 的洞 ②<br/>答的是模型记忆<br/>不是知识文件"| P2
    P2["v4 工作区知识文件"]
    Q -.->|"v1 的洞 ③<br/>大任务无拆步"| P3
    P3["v5 计划模式"]

    style ASM fill:#fafafa
    style Q fill:#f0f0f0
    style AG fill:#f7f9f4
    style ST fill:#f3eefa
    style LLM fill:#fdf6e8
    style ANS fill:#f0f0f0
    style TERM fill:#f0f0f0
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
    style YML fill:#eef3fb
    style CFG fill:#eef3fb
```

**这张图最该记住的一处**：快照存储（紫）是**系统的一等公民**——它与模型同处一条主链，不是旁路。v1 的全部机制活动（读回/回存）都发生在这一格上；02 篇要做的全部事情，就是把这一格从"框架默认行为"升级为"显式治理"。

---

**图 ③ 单次请求全流程数据图** —— 拿一条 curl 从入口走到终端，每个方法进去什么、出来什么。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo33.yaml<br/>base-url: api.deepseek.com/v1<br/>model-name: deepseek-chat<br/>workspace: ./workspace/kb"]
        M["⚙ OpenAIChatModel Bean<br/>builder 三要素 + stream(true)"]
        B["⚙ HarnessAgent.Builder Bean<br/>name/agentId/sysPrompt/model/workspace"]
        YML --> M
        M --> B
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo33/kb/chat?userId=xiaozhao&sessionId=d1<br/>-H #quot;Content-Type: text/plain#quot;<br/>-d #quot;生产库的变更流程是什么#quot;"])

    C1["① 🔌 KnowledgeChatController<br/>chat(userId, sessionId, message)<br/>薄壳：组装身份 + 转发"]
    C2["② 🔌 Mono.using<br/>build → call → close 三段钉死"]
    A1["③ ⚙ HarnessAgent 实例<br/>请求级"]
    SN["④ ⚙ 快照读回<br/>历史对话（首轮为空）"]
    LLM["⑤ 🟨 DeepSeek<br/>人设 + 历史 + 问题 → 回答"]
    SW["⑥ ⚙ 快照回存<br/>本轮问答追加进快照"]
    WWW["⑦ ⚙ WebFlux<br/>写 200 + text"]
    END(["终点 · 终端屏幕上的样子<br/>一段流程说明（含步骤一二三，<br/>提醒以最新制度为准）"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"组装 ctx + msg"| C2
    C2 -->|"订阅时 build()"| A1
    A1 -->|"凭身份读"| SN
    A1 <-->|"去 ⟶ 人设+历史+问题<br/>回 ⟵ 回答"| LLM
    A1 -->|"答完追加回存"| SW
    C2 -->|"map(getTextContent)"| WWW
    WWW --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style A1 fill:#eef3fb
    style SN fill:#f3eefa
    style LLM fill:#fdf6e8
    style SW fill:#f3eefa
    style WWW fill:#f0f0f0
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style M fill:#eef3fb
    style B fill:#eef3fb
```

**顺着图 ③ 走一遍**：① 入口收下身份与问题 → ② `Mono.using` 订阅时建实例 → ③ 实例就位 → ④ 凭 `(userId, sessionId)` 读回历史 → ⑤ 模型带着人设与历史回答 → ⑥ 本轮问答追加回存 → ⑦ WebFlux 写出 200。**④ 和 ⑥ 就是"记性"的两个动作**——v1 之后的所有记忆能力（压缩/知识文件/计划）都长在它们旁边。

## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架，本篇在其上增量。确认三件事：

1. `pom.xml` 基线含 `spring-boot-starter-webflux` + `agentscope-harness` + `agentscope-extensions-model-openai`（无新增依赖）
2. `application-demo33.yaml` 含 `demo33.agent.*` 三要素 + `workspace: ./workspace`（本篇 AgentConfig 读它）
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑

**步骤进度 · 步骤 1/6**：还没有任何业务代码，先确认这台机器能转。

```bash
mvn spring-boot:run
```

**✅ 立即验证**：预期启动日志出现：

```
Started ApplicationDemo33 in 2.3 seconds
Netty started on port 8081
```

失败排查：端口 8080 → `active: demo33` 与文件名不一致；api-key 占位解析失败 → `DEEPSEEK_API_KEY` 未 export。

**一问自查**：为什么每篇第一版都从"空转一次"开始？（答：把装配问题挡在最便宜的时刻——现在只有三份骨架文件，出了问题排查面最小。）

### 步骤 2：装配台——模型与管家图纸

**步骤进度 · 步骤 2/6**：装配两样 Bean。与项目 32 的装配台同构，但管家图纸多两样专属：**研发口径的人设**与**专属工作区**。

**三问**：①它们是干什么的——模型是接入点；图纸是管家的只读模板（人设 + 工作区 + 模型）；②为什么此刻需要——步骤 3 的入口要注入图纸；③为什么这么写——**工作区在图纸阶段落对**（`./workspace/kb`，知识管家的文件底盘，v4 的知识文件、v5 的计划清单都落这里——户口第一天就落对，后面搬家最贵）；**人设只管口径不管记忆**（"以最新制度为准"的免责句是口径，"记住用户说过的话"不是人设的事——那是快照的机制活）。

`demo/demo33/config/AgentConfig.java`：

```java
package demo.demo33.config;

import java.nio.file.Path;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配台 —— 模型与知识管家图纸的 Bean 出生地。
 * 生命周期分层（教程 26/13 §2.1）：Model 进程级；Builder 进程级只读模板；
 * HarnessAgent 实例请求级（Controller 里 Mono.using 现场 build/close）。
 */
@Configuration
public class AgentConfig {

    /** 知识管家口径：怎么答（诚实、白话、以制度为准）——记忆连续性不归它管，归快照机制。 */
    private static final String KB_SYSTEM = """
            你是研发团队的知识管家，回答研发流程、架构约定、团队规范类问题。
            规则：
            1. 回答分点、给白话解释，像给新同事讲解一样
            2. 不确定的内容明说"这一点我不确定，建议向团队负责人确认"，禁止编造制度细节
            3. 回答结尾提醒：本回答基于对话上下文，制度类问题以最新正式文档为准
            """;

    @Bean
    public OpenAIChatModel chatModel(
            @Value("${demo33.agent.base-url}") String baseUrl,   // 端点从两段式配置读
            @Value("${demo33.agent.api-key}") String apiKey,     // 密钥经环境变量注入
            @Value("${demo33.agent.model-name}") String modelName) {
        return OpenAIChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .stream(true)        // 步骤 4 的 SSE 接口靠它拿逐帧事件
                .build();
    }

    @Bean
    public HarnessAgent.Builder kbAgentBuilder(
            OpenAIChatModel chatModel,
            @Value("${demo33.agent.workspace}") String workspace) {
        return HarnessAgent.builder()
                .name("kb-butler")
                .agentId("kb-butler")                    // 稳定 ID：会话恢复按它寻址
                .sysPrompt(KB_SYSTEM)
                .model(chatModel)
                .workspace(Path.of(workspace));          // 专属工作区：v4 知识文件/v5 计划清单的落盘底盘
    }
}
```

**✅ 立即验证**（重启应用）：

```bash
mvn spring-boot:run
```

预期启动日志正常：

```
Started ApplicationDemo33 in 2.4 seconds
Netty started on port 8081
```

失败排查：占位符解析失败 → 两段式配置没生效；`OpenAIChatModel` 找不到符号 → 漏引模型扩展模块（00 篇 §4.4）。

**一问自查**：为什么工作区配在图纸（Builder）而不是每次调用传？（答：工作区是助手身份的一部分——"这个助手住在哪"，不是某次请求的参数；身份性的配置归图纸，每请求可变的归 RuntimeContext。）

### 步骤 3：会话入口活过来——同步问答

**步骤进度 · 步骤 3/6**：把门装上。

**三问**：①它是干什么的——`/demo33/kb/chat` 收"谁、哪段会话、什么问题"，回一段回答；②为什么此刻需要——装配好了就差消费者；③为什么这么写——`Mono.using` 三参钉死生命周期（与项目 32 同构——两个项目的差异在**图纸与人设**，不在调用骨架：框架的调用形态是通用底座，学到第二遍就该认出它）。

`demo/demo33/controller/KnowledgeChatController.java`：

```java
package demo.demo33.controller;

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
 * 会话入口 —— 知识管家的唯一提问门。
 * 薄壳纪律：只做参数接收与转发。02 篇状态显式治理进 service/，本类签名不变。
 */
@RestController
@RequestMapping("/demo33/kb")          // 全项目统一路由前缀 /demo33/**（00 篇 §7 铁律 1）
public class KnowledgeChatController {

    private final HarnessAgent.Builder agentBuilder;

    public KnowledgeChatController(HarnessAgent.Builder kbAgentBuilder) {
        this.agentBuilder = kbAgentBuilder;      // 注入图纸（只读模板），不是实例
    }

    /** 问题 → 回答文本（同步等完整回答；流式见步骤 4）。 */
    @PostMapping("/chat")
    public Mono<String> chat(@RequestParam String userId,
                             @RequestParam String sessionId,
                             @RequestBody String message) {
        // 身份每请求组装：快照寻址（读历史/存快照）全按它走——缺了它，记忆无从谈起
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

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo33/kb/chat?userId=xiaozhao&sessionId=d1" \
  -H "Content-Type: text/plain" \
  -d "生产库的变更流程一般要经过哪些环节？"
```

预期输出（措辞因模型而异，判定标准：分点、有"不确定/以正式文档为准"类提醒——人设生效）：

```text
一般会经过这些环节（以多数团队的通用实践为例）：
1. 提交变更申请：说明变更内容、影响范围与回滚方案；
2. 评审审批：DBA 或负责人确认风险与时间窗口；
3. 执行变更：在约定窗口执行，通常要求双人复核；
4. 验证与记录：变更后验证业务正常，并归档记录。
⚠️ 这一点我按通用实践回答，具体以你们团队的最新正式文档为准。
```

失败排查：404 → 启动类不在 `demo.demo33` 包根或路由前缀漏 `/demo33`；500 报 `NoSuchBeanDefinitionException` → `AgentConfig` 没被扫到。

**一问自查**：回答里的"以最新正式文档为准"是誰让它说的？（答：图纸里的 KB_SYSTEM 规则 3——口径在人设里，人设在图纸里。**模型的每个可预期行为，都该能指到一行代码或一条配置上**。）

### 步骤 4：打字机效果——SSE 流式接口

**步骤进度 · 步骤 4/6**：长解释类回答等完整返回很煎熬，接上事件流。

**三问**：①它是干什么的——`/demo33/kb/chat/stream` 逐帧推回答（SSE）；②为什么此刻需要——同步门已通，流式是同一能力的另一种消费形态；③为什么这么写——事件流直通保留事件名（与项目 32 同一口径：v4 出现知识文件引用类事件时本接口零改动）。

在 `demo/demo33/controller/KnowledgeChatController.java` **整类替换为**（相对步骤 3：新增流式方法与相关 import；同步方法逐字未动）：

```java
package demo.demo33.controller;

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
 * 会话入口 —— 知识管家的唯一提问门。
 * 薄壳纪律：只做参数接收与转发。02 篇状态显式治理进 service/，本类签名不变。
 */
@RestController
@RequestMapping("/demo33/kb")          // 全项目统一路由前缀 /demo33/**（00 篇 §7 铁律 1）
public class KnowledgeChatController {

    private final HarnessAgent.Builder agentBuilder;

    public KnowledgeChatController(HarnessAgent.Builder kbAgentBuilder) {
        this.agentBuilder = kbAgentBuilder;      // 注入图纸（只读模板），不是实例
    }

    /** 问题 → 回答文本（同步等完整回答）。 */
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

    /** ★ 本步新增：问题 → SSE 事件流（打字机效果；同一套 build/干/close 生命周期）。 */
    // GET + query 传参：浏览器 EventSource 只支持 GET——接口形态跟消费方走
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
                // v1 无工具无文件引用，只透传文本增量；事件名保留——v4 起出现新事件类型时零改动
                .filter(event -> event.getType() == AgentEventType.TEXT_BLOCK_DELTA)
                .map(this::toFrame);
    }

    /** ★ 本步新增：事件 → SSE 帧（event 名 = 事件类型，data = 文本增量）。 */
    private ServerSentEvent<String> toFrame(AgentEvent event) {
        String delta = (event instanceof TextBlockDeltaEvent d) ? d.getDelta() : "";
        return ServerSentEvent.<String>builder()
                .event(event.getType().getValue())
                .data(delta)
                .build();
    }
}
```

**✅ 立即验证**（`-N` 关闭 curl 缓冲）：

```bash
curl -N "http://localhost:8081/demo33/kb/chat/stream?userId=xiaozhao&sessionId=d2&message=%E4%BB%A3%E7%A0%81%E8%AF%84%E5%AE%A1%E7%9A%84%E5%9F%BA%E6%9C%AC%E7%A4%BC%E4%BB%AA"
```

预期输出（SSE 帧，`data:` 逐段冒出）：

```text
event:text_delta
data:代码

event:text_delta
data:评审的

event:text_delta
data:基本礼仪包括……
```

失败排查：一次性输出 → curl 忘了 `-N`；406 → `produces` 缺 `TEXT_EVENT_STREAM_VALUE`。

**一问自查**：流式接口的多轮记忆和同步接口是同一套吗？（答：是——`streamEvents` 与 `call` 走同一个身份寻址与快照机制，消费形态不同，记忆机制相同。）

### 步骤 5：戳一戳它的记性——多轮与跨重启验证

**步骤进度 · 步骤 5/6**：本篇的主角登场——**不改任何代码**，只用 curl 验证两件事：多轮接得上、重启忘不了。

**为什么值得单独一步**：这是全项目产品底线（§1.3"会话必须可恢复"）的第一次实证。框架的快照机制默认就在跑，我们要亲眼确认它跑对了。

**✅ 立即验证**（多轮两连发，同一 `sessionId=d1`）：

```bash
# 第一轮：告诉它一个背景
curl -s -X POST "http://localhost:8081/demo33/kb/chat?userId=xiaozhao&sessionId=d1" \
  -H "Content-Type: text/plain" \
  -d "补充背景：我们组的评审人是我导师老王。回复"已记录"即可"
# 预期输出：
# 已记录。

# 第二轮：接得上第一轮
curl -s -X POST "http://localhost:8081/demo33/kb/chat?userId=xiaozhao&sessionId=d1" \
  -H "Content-Type: text/plain" \
  -d "那我的变更申请该找谁评审？"
# 预期输出（判定标准：提到老王——接上了）：
# 按你刚才补充的背景，你们的评审人是老王，变更申请先提交给他评审即可。
```

**跨重启验证**（本篇的爽点）：

```bash
# ① Ctrl-C 停掉应用，重新启动
mvn spring-boot:run

# ② 重启后拿同一个 sessionId 续问
curl -s -X POST "http://localhost:8081/demo33/kb/chat?userId=xiaozhao&sessionId=d1" \
  -H "Content-Type: text/plain" \
  -d "我的评审人叫什么？"
# 预期输出（判定标准：仍提到老王——进程换了，快照还在）：
# 你的评审人是老王。
```

原理一句话：快照默认落 `~/.agentscope/state`（系统属性 `agentscope.state.home` 可改根，教程 26/01 §5）——**进程只是壳，状态在盘上**。再换一个全新 `sessionId=d9` 问同样的问题，它会老实说不知道（新会话空快照）——**身份就是记忆的地址**，这既是能力也是隔离的根基（v6 的多用户隔离就长在这上面）。

失败排查：第二轮提不到老王 → 两轮 `userId` 或 `sessionId` 不一致（寻址键变了=换了段对话）；重启后丢失 → `~/.agentscope/state` 被清理，或启动命令带了改写快照根目录的系统属性。

**一问自查**：快照机制"默认就在跑"，那 v1 到底做了什么让它生效？（答：两件事——把身份参数接进了每次调用（`RuntimeContext`），并且没有做任何破坏它的事（没有用 Java 成员变量自攒历史）。**框架机制的接入成本应该是"不挡路"，挡了路才是要修的**。）

### 步骤 6：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 6/6**：两项收口动作。

① **启动即全量冒烟**：

```bash
# 链路冒烟：同步 + 流式 + 记忆三件套
curl -s -o /dev/null -w "chat=%{http_code}\n" -X POST "http://localhost:8081/demo33/kb/chat?userId=smoke&sessionId=smoke1" \
  -H "Content-Type: text/plain" -d "一句话说清什么是代码评审"
curl -s -N "http://localhost:8081/demo33/kb/chat/stream?userId=smoke&sessionId=smoke1&message=%E4%BD%A0%E5%A5%BD" | head -2
curl -s -X POST "http://localhost:8081/demo33/kb/chat?userId=smoke&sessionId=smoke1" \
  -H "Content-Type: text/plain" -d "我们刚才聊的是什么话题？一句话回答"
# 预期输出（三行）：
# chat=200
# event:text_delta
# data:你
# （第三条 curl 返回提及"代码评审"类内容——同会话记忆在）
```

② **人工核对清单**（验收前过一遍）：

- [ ] 所有端点带 `/demo33` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] `HarnessAgent` 实例只出现在 `Mono.using`/`Flux.using` 内部
- [ ] 图纸（Builder）上没有每请求状态；身份全部走 `RuntimeContext`
- [ ] **零 Java 成员变量攒对话历史**（记忆唯一来源是快照机制——00 篇 §7 第 3 条红线）
- [ ] 全篇零 `src/test`（验证走 curl 三出口）

**✅ 立即验证**：上面的冒烟命令即本步验证。

失败排查：第三条冒烟答不出话题 → 会话寻址键不一致；`chat=500` → 回查步骤 2 装配。

**一问自查**：这套冒烟里哪一项是"只有 v1 在、后面几篇的机制都还没有"的证明？（答：回答里没有出处引用（v4）、没有压缩痕迹（v3）、没有计划清单（v5）——它们一行都还没有。）

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 同步问答可用 | `/demo33/kb/chat` 对流程/规范类问题返回分点回答 + 免责提醒（步骤 3） |
| 2 | 流式逐帧 | `/demo33/kb/chat/stream` SSE 逐帧输出（步骤 4 curl -N） |
| 3 | 多轮记忆延续 | 同 `(userId, sessionId)` 第二轮引用第一轮信息；换 sessionId 不串（步骤 5） |
| 4 | **跨重启恢复** | 重启应用后同 sessionId 续问，历史信息仍在（步骤 5 跨重启验证——本项目的命根） |
| 5 | 口径约束生效 | 不确定内容明说"建议确认"、结尾带"以正式文档为准"提醒（步骤 3 输出抽检） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-3301（状态用框架快照不自研会话表） | v1 全程零自研存储——快照机制默认生效（步骤 5 实证），02 篇在其上做显式治理 |
| ADR-3302（知识放工作区，不塞 Prompt） | 图纸阶段工作区已落对（步骤 2 `./workspace/kb`）——v4 知识文件的户口；Prompt 只有口径没有知识 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，三类问题浮现：

1. **会话变长开始变笨**——老李的评审季长会话滚到一百多轮后，助手开始忘最早的结论。**快照能恢复，但不会瘦身**（v3 解决：记忆压缩）
2. **答案还是"模型的记忆"**——问"我们组的发布窗口"，助手按行业惯例答了个通用的，团队实际的窗口是周四下午。**口径该来自知识文件，不是模型常识**（v4 解决：工作区知识文件 + 出处引用）
3. **跨天任务没有抓手**——老李周四回来只能靠"接着昨天"碰运气，任务做到哪一步全靠对话里翻。**流水账不是进度**（v5 解决：计划模式）

## 7. 合上书之前

**一句话带走**：**记忆是寻址出来的，不是攒出来的——身份进对了门，快照就替你记一切。** v1 没写一行"记忆代码"，却拿到了跨重启的记性——这就是"用对机制"胜过"堆对代码"。

**合上书自测**（答不上就回看对应步骤）：

1. v1 的"记性"是哪两个动作撑起来的？（回看图 ③ 的 ④⑥：快照读回与回存）
2. 为什么 `userId` v1 就要传、而多用户隔离是 v6 的事？（回看 §1.1 的例外注：身份是寻址键，隔离是治理——先有键才谈治理）
3. 快照默认落在哪里？重启后为什么还在？（回看步骤 5：`~/.agentscope/state`，状态在盘不在进程）
4. 工作区为什么配在图纸阶段？（回看步骤 2 三问 ③：户口第一天落对，后面搬家最贵）
5. 如果有人用 `List<Message>` 成员变量攒历史，违反了哪条红线？（回看步骤 6 清单 + 00 篇 §7 第 3 条：记忆唯一来源是快照）

**下一钩子**：记性立住了，但快照现在是个黑盒——下一版把状态管线打开给你看：快照里到底存了什么、怎么显式治理它（[02-会话状态持久化与恢复.md](02-会话状态持久化与恢复.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 步骤 6 冒烟连发 3 轮 | 三轮结构一致——最小闭环稳定 |
| 3 | 多轮 + 换会话复验 | 同会话接得上、换会话不串（寻址键未被漂移） |
| 4 | 跨重启复验 | 重启后同会话续问历史仍在（快照家底完好） |

失败排查：①间歇性超时 → 模型偶发慢响应，正常范围；②重启后丢失 → 快照根目录被清理或系统属性改写；③口径提醒消失 → 人设被改动，回查 KB_SYSTEM。

→ [02-会话状态持久化与恢复.md](02-会话状态持久化与恢复.md)

## 变更史

- 2026-10-31：初版（AgentScope Java 2.0.3 实证基线：`OpenAIChatModel.builder`/`HarnessAgent.Builder`（含 `workspace(Path)`）/`call(Msg,ctx)`/`streamEvents`/快照落点 `~/.agentscope/state` 全按本地 jar javap 与 [教程 26-AgentScopeJava框架] 01/07 篇口径）。
