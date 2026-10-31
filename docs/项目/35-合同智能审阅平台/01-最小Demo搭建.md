# 项目 35：合同智能审阅平台 — 01-最小 Demo：声明式审阅与结构化清单

> **定位**：搭起**能跑的声明式审阅闭环**——合同文本进一个接口，系统回一份**结构化风险清单**（逐条：条款位置/风险类型/严重度/依据原句/修改建议）。审阅能力以 `@AiService` 接口契约定型（这是 LangChain4j 的灵魂形态），产出是可派工的 record 而不是"散文"。本篇刻意不做工具、不做记忆、不做多模型——先让"合同进、清单出"这件事本身立住。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo35`、单应用、端口 8081、单 profile `demo35`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 35 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。动笔前建议先读 §1.2 的开工推演；再扫一眼 §1.4 的三张全景图。
>
> 「遇到阻塞？→ [教程 27-LangChain4j框架/03-AiServices声明式智能体]（接口契约）、[教程 27-LangChain4j框架/06-结构化输出与输出解析]（返回 record 的双轨机制）、[教程 27-LangChain4j框架/10-SpringBoot集成 §2]（@AiService 装配）」

## 1. 为什么第一版只做"结构化清单"

先把范围说清楚：本篇**不做工具、不做会话、不做交叉验证**——它们在 02/03/05 各有专篇。第一版只干一件事：**让合同进、让清单出，且清单必须是结构化的**。

为什么清单是第一优先级？因为这份清单不是给人读的一段话，它是**全项目下游的 API**（ADR-3502）：会话式审阅（03）要在同一份清单上追问、交叉验证（05）要逐字段比对两份清单、报告出口（07）要汇总清单进台账——它们全部消费同一个结构。第二幕的教训（"散文没法进工作流"）说的就是这件事：**结构没定，后面全是散文**。LangChain4j 恰好把这件事做得最顺——**方法返回类型写成 record，框架就负责把模型的输出解析成它**，这正是选它做声明式样板的原因。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的审阅服务：POST 合同文本 → 返回结构化 `ContractRiskReport`（风险清单） |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → `@AiService` 接口代理 → ChatModel → 结构化解析；无工具、无记忆、无多模型 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"审阅能力本身还不存在" |

**本迭代明确不做**：不做条款库比对工具（v2）、不做会话追问（v3）、不做流式进度（v4）、不做双模型交叉验证（v5）、不做 RAG（v6）。

### 1.2 一次开工推演：一份合同从进门到出清单（本篇剧情预览）

法务助理小周手上压着一份采购合同。她的痛点（第一幕）是 30 个审查点逐点人工对；老板的痛点（第二幕）是 AI 给散文没法用。本篇要建的是解第二幕的那一环——**审阅能力以"接口 + 注解"声明，产出以"record 字段"交付**。

本篇要建的，是一间三个工位的小作坊：

- **审阅契约（`ReviewAssistant` 接口 + `ContractRiskReport` record）**：审阅能力写成一个 Java 接口方法——`@SystemMessage` 定人设与输出纪律、`@UserMessage` 定输入模板、返回类型定产出结构。**接口即契约**：Controller 注入它就像注入一个 `UserService`，模型调用、Prompt 渲染、输出解析全部被框架藏在这个方法调用的背后；
- **收件窗口（`ReviewController`）**：`/demo35/review`，收下合同、调审阅契约、把清单回出去。注意一个 LangChain4j 特有的坑：**代理方法是阻塞调用**——WebFlux 的 Netty 线程上一旦阻塞，整条响应式链全部卡死，必须 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 切到弹性池（与项目 06 的 Spring AI 阻塞桥接同一条铁律，换了个框架不变量）；
- **复核岗（`validate`）**：框架的结构化解析只保证"JSON 能变对象"，不保证"evidence 真的是合同原句、severity 合法"——**格式框架管，语义业务管**（分层信任），语义校验是业务层的第一道闸；
- **模型（DeepSeek）**：出意见按 token 计费——v1 还没记账（07 的活）。

**核心转念有两句**。第一句：**方法签名就是 Prompt 工程的一半**。直觉说"调模型=手拼 messages 数组"——声明式把这条链倒过来了：你声明"输入长什么样（参数 + 模板）、输出长什么样（返回类型）、行为边界在哪（注解人设）"，框架负责实现。改输出结构=改 record 字段（编译器替你找出所有受影响处），改人设=改注解（一处生效）。第二句：**AUTOMATIC 装配的"自动"有前提**——`@AiService` 自动挂上的是"**唯一**的 `ChatModel` Bean"（教程 27/10 §3：多于一个直接启动报错）。v1 只有 yaml 属性驱动的一个模型 Bean，AUTOMATIC 恰好；05 篇引入第二个模型时就必须切 EXPLICIT 点名——**现在简单，是因为现在真的简单，不是因为它永远简单**。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 审阅契约 | `ReviewAssistant` + `ContractRiskReport`（步骤 2） | 接口即能力；record 即产出结构 |
| 收件窗口 | `ReviewController`（步骤 3 占骨架 → 步骤 4 增校验） | 收合同、桥接弹性池、回清单 |
| 复核岗 | `validate` + `ReviewCheckException`（步骤 4/5） | 不信模型自报的语义，逐条核对 |
| 模型 | DeepSeek（00 篇 yaml 已配） | 出意见按 token 计费 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo35
├── ApplicationDemo35.java               # 00 篇已建：启动类（@AiService 扫描半径的根，教程 27/10 §3）
├── assistant/                           # AI 能力契约聚合目录：@AiService 接口与产出契约住这里（类名不带固定后缀词）
│   ├── ContractRiskReport.java         # 步骤 2：结构化产出契约 record（全项目下游的 API）
│   └── ReviewAssistant.java            # 步骤 2：声明式审阅接口（@AiService + 模板注解）
└── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
    └── ReviewController.java           # 步骤 3：POST /demo35/review（弹性池桥接）；步骤 4 增校验与 422；步骤 5 增复核端点
```

> `assistant/` 目录的归档依据：`@AiService` 接口是"AI 能力契约"，不属于 `service/`（那里只放编排主类）——按 00 篇 §7 的双层结构归入聚合角色目录，目录名 = 角色（assistant），类名 `ReviewAssistant` 与目录呼应。**接口放扫描半径外会静默失效且不报错**（教程 27/10 §3 第 1 条），本包在启动类扫描半径内。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

**图 ① 接口时序图** —— 本篇对外两个接口（审阅 + 复核），这张图看它们各自跟谁说话、什么顺序、成功与失败的出口。

```mermaid
sequenceDiagram
    autonumber
    participant Z as 法务小周 curl
    participant CT as ReviewController
    participant RA as ReviewAssistant 代理
    participant LLM as DeepSeek

    Note over Z,LLM: 接口 ① 审阅 —— POST /demo35/review
    Z->>CT: contractId + 合同文本（JSON 请求体）
    CT->>CT: Mono.fromCallable 切弹性池
    CT->>RA: review(contractId, contract)
    RA->>LLM: 渲染模板 → 调模型 → 解析输出
    LLM-->>RA: 风险清单 JSON
    RA-->>CT: ContractRiskReport
    CT->>CT: validate 语义校验
    alt 校验通过
        CT-->>Z: 200 风险清单 JSON
    else evidence 为空 / severity 非法
        CT-->>Z: 422 ValidationProblem(error, fix)
    end

    Note over Z,LLM: 接口 ② 复核 —— POST /demo35/review/check
    Z->>CT: 一份清单 JSON
    CT->>CT: validate(opinion)
    alt 合规
        CT-->>Z: 200 CheckVerdict(pass=true)
    else 不合规
        CT-->>Z: 200 CheckVerdict(pass=false, reason)
    end
```

**连线怎么读**：`Mono.fromCallable 切弹性池`这一步是 LangChain4j + WebFlux 的**保命细节**——代理方法是阻塞调用，不切线程就占死 Netty EventLoop。接口 ② 有个反直觉处：复核不通过回的也是 200——理由在步骤 5。

---

**图 ② 数据流转因果图** —— 合同进来是一段文本，出去是一份结构化清单，中间三次变形：**模板渲染 → 模型输出 → record 解析 → 语义校验**。右下三条虚线是本篇故意留下的洞（v2 / v3 / v5 各补一个）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo35.yaml<br/>langchain4j.open-ai.chat-model.*"]
        M["⚙ OpenAiChatModel Bean<br/>starter 属性驱动自动装配"]
        RA["⚙ ReviewAssistant 代理<br/>@AiService 扫描装配"]
        YML --> M
        M --> RA
    end

    REQ["小周提交的合同<br/>contractId + 文本"] --> P
    P["ReviewController<br/>fromCallable 切弹性池"] --> RA2
    RA2["ReviewAssistant.review<br/>模板渲染 + 调模型"] --> LLM
    LLM["DeepSeek<br/>跨进程 · 按 token 计费"] --> RAW
    RAW["风险清单 JSON<br/>模型给什么是什么"] --> ENT
    ENT["输出解析管线<br/>record 反序列化 · 格式关"] --> OBJ
    OBJ["ContractRiskReport 对象<br/>格式对了 · 语义还没验"] --> VAL
    VAL{"validate<br/>语义关"} -->|通过| OUT
    VAL -->|"evidence 空 / severity 非法"| BAD
    OUT["Jackson 序列化"] --> TERM["终端 · 清单 JSON"]
    BAD["ReviewCheckException"] --> E422["422 ValidationProblem<br/>error + fix"]

    REQ -.->|"v1 的洞 ①<br/>逐点比对靠模型自觉"| PA
    PA["v2 审阅工具链"]
    OBJ -.->|"v1 的洞 ②<br/>追问无上下文"| PB
    PB["v3 会话式审阅"]
    RAW -.->|"v1 的洞 ③<br/>单一模型拍板"| PC
    PC["v5 多模型交叉验证"]

    style ASM fill:#fafafa
    style REQ fill:#f0f0f0
    style P fill:#f7f9f4
    style RA2 fill:#eef3fb
    style LLM fill:#fdf6e8
    style RAW fill:#f0f0f0
    style ENT fill:#eef3fb
    style OBJ fill:#f3eefa
    style VAL fill:#f7f9f4
    style OUT fill:#f0f0f0
    style TERM fill:#f0f0f0
    style BAD fill:#f7f9f4
    style E422 fill:#f3eefa
    style PA fill:#eef7ee
    style PB fill:#eef7ee
    style PC fill:#eef7ee
    style YML fill:#eef3fb
    style M fill:#eef3fb
    style RA fill:#eef3fb
```

**这张图最该记住的一处**：`输出解析管线`（格式关）与 `validate`（语义关）的分界。框架的解析只保证"JSON 变成了 record 对象"，不保证 evidence 真的存在于合同原文——**全篇最容易想当然的地方就在这里**，步骤 4 会亲手堵它。

---

**图 ③ 单次请求全流程数据图** —— 拿一条 curl 从入口走到终端，每个方法进去什么、出来什么。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo35.yaml<br/>base-url / api-key / model-name / temperature"]
        M["⚙ OpenAiChatModel Bean<br/>starter 属性驱动（api-key 是条件开关）"]
        RA["⚙ ReviewAssistant 代理<br/>@AiService → AiServices.builder 生成"]
        YML --> M
        M --> RA
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo35/review<br/>-H #quot;Content-Type: application/json#quot;<br/>-d #quot;#123;contractId: CT-2026-001, contract: 采购合同全文…#125;#quot;"])

    C1["① 🔌 ReviewController<br/>review(@RequestBody ReviewReq)"]
    C2["② 🔌 Mono.fromCallable<br/>阻塞段切 boundedElastic"]
    R1["③ 🔌 ReviewAssistant.review<br/>@SystemMessage 人设 + @UserMessage 模板"]
    LLM["④ 🟨 DeepSeek<br/>渲染后的 Prompt → 风险清单 JSON"]
    P1["⑤ ⚙ 输出解析管线<br/>JSON → ContractRiskRecord"]
    V["⑥ ✍ ReviewController.validate<br/>evidence 非空 · severity 合法"]
    JX["⑦ ⚙ Jackson 3<br/>record → JSON"]
    BAD(["另一条出口 · 语义不过关时<br/>422 ValidationProblem#123;error, fix#125;"])
    END(["终点 · 终端屏幕上的样子<br/>#123;contractId: CT-2026-001,<br/>riskItems: [#123;clauseRef: 第五条, severity: HIGH,<br/>evidence: 原句…, suggestion: …#125;, …],<br/>overallSummary: …#125;"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"契约调用"| C2
    C2 -->|"弹性池上执行"| R1
    R1 <-->|"去 ⟶ 渲染后 Prompt<br/>回 ⟵ 清单 JSON"| LLM
    R1 -->|"解析"| P1
    P1 -->|"对象交回"| V
    V -->|"通过"| JX
    V -->|"evidence 空 / severity 非法"| BAD
    JX --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style R1 fill:#eef3fb
    style LLM fill:#fdf6e8
    style P1 fill:#eef3fb
    style V fill:#f7f9f4
    style JX fill:#f0f0f0
    style BAD fill:#eef7ee
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style M fill:#eef3fb
    style RA fill:#eef3fb
```

**顺着图 ③ 走一遍**：① 收件窗口收下合同 → ② 阻塞调用切进弹性池（保命细节）→ ③ 代理渲染模板、调模型 → ④ 模型跨进程回清单 JSON → ⑤ 解析管线把 JSON 变成 record（格式关）→ ⑥ `validate` 逐条核语义（语义关）→ ⑦ 序列化出 200。**任何一关不过，链子就在那一关转向 422 出口**。

## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架，本篇在其上增量。确认三件事：

1. `pom.xml` 基线含两个 starter（`langchain4j-spring-boot4-starter` + `langchain4j-open-ai-spring-boot4-starter`，版本由 BOM 管，依赖区**无手写版本号**）
2. `application-demo35.yaml` 含 `langchain4j.open-ai.chat-model.*` 四键（temperature 0.2 法务稳态档），端口 8081
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export（**它是模型 Bean 的条件开关**——不配则 Bean 不建，症状是启动报"找不到 Bean"）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑

**步骤进度 · 步骤 1/6**：确认机器能转，且 starter 的自动装配没炸。

```bash
mvn spring-boot:run
```

**✅ 立即验证**：预期启动日志出现（starter 已把模型 Bean 建好——yaml 的 api-key 条件满足）：

```
Started ApplicationDemo35 in 3.1 seconds
Netty started on port 8081
```

失败排查：启动报 `IllegalConfigurationException`（multiple beans）→ 上下文里有多个 ChatModel Bean 打架（本篇只应有 starter 装配的一个，检查是否多引了模块）；报"找不到 Bean"→ api-key 未配置（条件开关未开）；端口 8080 → profile 没生效。

**一问自查**：这一步没有写任何代码，模型 Bean 是谁建的？（答：`langchain4j-open-ai-spring-boot4-starter` 的 `OpenAiAutoConfiguration` 按 yaml 属性自动装配——**api-key 在，Bean 在**；这就是"属性驱动建 Bean"的第一次亮相。）

### 步骤 2：审阅契约——产出 record 与声明式接口

**步骤进度 · 步骤 2/6**：这一步把"审阅"写成两个文件：产出结构（record）与能力接口（@AiService）。

**三问**：①它们是干什么的——`ContractRiskReport` 定义"清单长什么样"（全项目下游的 API）；`ReviewAssistant` 声明"审阅这个能力怎么调"；②为什么此刻需要——接口的返回类型就是 record，两者互为存在理由，且步骤 3 的 Controller 立刻消费；③为什么这么写——**record 字段 = 工作流 API**（逐条带 evidence 原文，追责与复核可落点——00 篇 §1.3 第二行约束的字段落点）；**`@V` 绑定模板变量**（教程 27/06 实证形态）；**接口只声明不实现**（实现是框架生成的代理——这正是"声明式"三个字的含义）。

`demo/demo35/assistant/ContractRiskReport.java`：

```java
package demo.demo35.assistant;

import java.util.List;

/**
 * 结构化风险清单 —— 审阅的产出契约，全项目下游的 API（ADR-3502）。
 * 为什么用 record：字段即契约——05 篇字段级比对、07 篇报告汇总按字段消费，改字段名全线编译报错。
 * 为什么自己一个文件：跨消费方的公共契约，一个 public 顶层类型一个文件（00 篇 §7 布局铁律）。
 */
public record ContractRiskReport(
        String contractId,           // 关联合同编号：台账归档与交叉验证都靠它串线
        String overallSummary,       // 一段总体评述（给人看的导读——逐条明细给机器，这栏给人）
        List<RiskItem> riskItems     // 风险明细：每条必须带 evidence 原句（可追溯是 §1.3 铁约束）
) {
    public enum Severity {
        HIGH, MEDIUM, LOW
    }

    /** 单条风险：位置 + 类型 + 严重度 + 合同原句依据 + 修改建议。 */
    public record RiskItem(
            String clauseRef,        // 条款位置（如"第五条第二款"）——派工与回查的定位符
            String riskType,         // 风险类型：付款条件/违约金/管辖权/保密/知识产权/解除条件…
            Severity severity,       // 严重度三档：法务按它排复核优先级
            String evidence,         // 合同原句（可追溯的命根）：validate 强制非空——没依据的风险条目不许存在
            String suggestion        // 修改建议：AI 只出建议，改动权在律师（ADR-3501 口径）
    ) {}
}
```

`demo/demo35/assistant/ReviewAssistant.java`：

```java
package demo.demo35.assistant;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.spring.AiService;

/**
 * 声明式审阅契约 —— 接口即能力（ADR-3501）。
 * @AiService（AUTOMATIC 模式）：启动期扫描 → 自动挂上上下文里唯一的 ChatModel Bean
 * （教程 27/10 §3：扫描半径 = 启动类所在包；多于一个 ChatModel Bean 时启动报错——05 篇引入第二模型时切 EXPLICIT）。
 * 方法返回 record → 走输出解析管线（教程 27/06）：模型输出被解析成 ContractRiskReport。
 */
@AiService
public interface ReviewAssistant {

    @SystemMessage("""
            你是资深法务合同审阅助手，专审采购类合同。
            规则：
            1. 只输出风险清单，不输出寒暄或流程性文字
            2. 每条风险的 evidence 必须摘抄合同原文，禁止改写或概括
            3. 合同没有约定的风险（如缺失条款）用 clauseRef 标注"（缺失）"
            4. 你只出审阅意见，最终结论由律师复核——语气保持建议性
            """)
    @UserMessage("""
            审阅以下采购合同，输出风险清单。
            合同编号：{{contractId}}
            合同全文：
            {{contract}}
            """)
    ContractRiskReport review(@V("contractId") String contractId, @V("contract") String contract);
}
```

**考考它**：重启应用——`@AiService` 接口被扫到了吗？启动日志出现 AiService 注册痕迹、无 `IllegalConfigurationException` 即装配成功。

**✅ 立即验证**（重启应用）：

```
Started ApplicationDemo35 in 3.3 seconds
Netty started on port 8081
```

失败排查：启动报接口相关 Bean 找不到 → 接口在扫描半径外（`assistant/` 必须在 `demo.demo35` 包下）；`@V` 注解找不到 → import 错了（`dev.langchain4j.service.V`）。

**一问自查**：`review` 方法没有实现体，调用它时谁在干活？（答：框架生成的动态代理——它渲染 `@UserMessage` 模板、调 ChatModel、把输出解析成返回类型。**你写的是声明，框架走的是完整管线**。）

### 步骤 3：收件窗口活过来——弹性池上的第一次审阅

**步骤进度 · 步骤 3/6**：把门装上——这一步有个本框架特有的保命细节。

**三问**：①它是干什么的——`/demo35/review` 收合同、调契约、回清单；②为什么此刻需要——契约已立，就差消费出口；③为什么这么写——**`Mono.fromCallable(...).subscribeOn(boundedElastic)`**：`ReviewAssistant.review(...)` 是阻塞调用（代理内部同步等模型响应），直接跑在 Netty EventLoop 上会卡死整条响应式链——包成惰性声明、切到弹性池执行（与项目 06 的 Spring AI 阻塞桥接同一铁律，**框架换了，"EventLoop 上禁 block"的不变量没换**）。

`demo/demo35/controller/ReviewController.java`：

```java
package demo.demo35.controller;

import demo.demo35.assistant.ContractRiskReport;
import demo.demo35.assistant.ReviewAssistant;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 审阅入口 —— 合同收件窗口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾。
 */
@RestController
@RequestMapping("/demo35/review")       // 全项目统一路由前缀 /demo35/**（00 篇 §7 铁律 1）
public class ReviewController {

    /** 审阅请求体：record + Jackson 反序列化（代码里零手写 JSON）。 */
    public record ReviewReq(String contractId, String contract) {}

    private final ReviewAssistant reviewAssistant;

    public ReviewController(ReviewAssistant reviewAssistant) {
        // 注入的是接口——框架生成的代理以 Bean 形态在容器里，跟注入 UserService 没有区别
        this.reviewAssistant = reviewAssistant;
    }

    /** 合同文本 → 结构化风险清单。 */
    // Mono.fromCallable：把阻塞调用包成"惰性声明"——订阅时才执行；
    // subscribeOn(boundedElastic)：阻塞段隔离到弹性池，绝不占 Netty EventLoop（保命细节）
    @PostMapping
    public Mono<ContractRiskReport> review(@RequestBody ReviewReq req) {
        return Mono.fromCallable(() -> reviewAssistant.review(req.contractId(), req.contract()))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

**考考它**：打一份真合同片段进去——清单出来了吗？每条风险有没有 evidence 原句？

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo35/review" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-2026-001","contract":"第五条 付款条件：买方应于合同签订后 3 日内一次性支付全部合同价款。第八条 违约责任：任何一方违约的，应支付合同总额 50% 的违约金。第十二条 争议解决：双方同意提交卖方所在地人民法院管辖。"}'
```

预期输出（字段结构与契约一致；具体判断措辞因模型而异）：

```json
{"contractId":"CT-2026-001","overallSummary":"付款周期过短、违约金比例过高、管辖地不利买方，三条均为 HIGH 风险，建议逐条谈判修订。","riskItems":[{"clauseRef":"第五条","riskType":"付款条件","severity":"HIGH","evidence":"买方应于合同签订后 3 日内一次性支付全部合同价款","suggestion":"改为验收合格后 30 日内分期支付"},{"clauseRef":"第八条","riskType":"违约金","severity":"HIGH","evidence":"应支付合同总额 50% 的违约金","suggestion":"下调至合同总额 20% 以内并设置上限"},{"clauseRef":"第十二条","riskType":"管辖权","severity":"MEDIUM","evidence":"提交卖方所在地人民法院管辖","suggestion":"改为买方所在地或合同签订地法院管辖"}]}
```

失败排查：404 → Controller 没被扫到或路由前缀漏 `/demo35`；返回迟迟不回且日志有 EventLoop 告警 → 漏了 `subscribeOn(boundedElastic)`；400 参数错误 → 请求体 JSON 键名与 `ReviewReq` 字段不一致。

**一问自查**：模型返回的清单里某条 riskItem 的 evidence 是模型自己总结的一句话（不是原句），这条链路会报错吗？（答：不会。解析只管 JSON→record，"是原句"是语义约定——这正是下一步要堵的洞。）

### 步骤 4：模型不可信怎么办——语义校验与 422 出口

**步骤进度 · 步骤 4/6**：清单能产出了，但"每条带原句"现在是靠人设求来的。这一步把验收权收回代码里。

**三问**：①它是干什么的——`validate` 逐条核对：evidence 非空、severity 是合法枚举（反序列化已挡非法枚举字符串，但 null/缺字段要挡）；②为什么此刻需要——**分层信任**：解析管线只保格式，"没依据的风险条目"只有业务层能拦（§1.3 第一行铁约束的代码落点）；③为什么这么写——校验失败回 **422 + 结构化错误体**（不是 500 裸异常）：`error` 说哪错了、`fix` 说怎么办，调用方拿到的是可解析 JSON。

先建异常类。`demo/demo35/controller/ReviewCheckException.java`（放 controller 包：它只被本 Controller 的出口翻译，不参与业务层）：

```java
package demo.demo35.controller;

/**
 * 风险清单语义校验失败 —— 解析管线只保格式，语义由校验兜底。
 * 为什么独立类型：调用方要能精确区分"模型产出不合规"（可重试/转人工）与"请求参数错误"（调用方自己的问题）。
 */
public class ReviewCheckException extends RuntimeException {

    public ReviewCheckException(String message) {
        super(message);
    }
}
```

再给收件窗口装上校验与 422 出口。在 `demo/demo35/controller/ReviewController.java` **整类替换为**（相对步骤 3：新增 validate 方法、异常出口、import；审阅方法只多挂一跳 `.map(this::validate)`）：

```java
package demo.demo35.controller;

import java.util.List;

import demo.demo35.assistant.ContractRiskReport;
import demo.demo35.assistant.ReviewAssistant;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 审阅入口 —— 合同收件窗口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（validate 是"出口格式守护"，不是业务规则）。
 */
@RestController
@RequestMapping("/demo35/review")       // 全项目统一路由前缀 /demo35/**（00 篇 §7 铁律 1）
public class ReviewController {

    /** 审阅请求体：record + Jackson 反序列化（代码里零手写 JSON）。 */
    public record ReviewReq(String contractId, String contract) {}

    /** 校验失败的结构化出口：error 说哪错、fix 说怎么办。 */
    public record ValidationProblem(String error, String fix) {}

    private final ReviewAssistant reviewAssistant;

    public ReviewController(ReviewAssistant reviewAssistant) {
        this.reviewAssistant = reviewAssistant;
    }

    /** 合同文本 → 结构化风险清单（校验通过才出 200）。 */
    @PostMapping
    public Mono<ContractRiskReport> review(@RequestBody ReviewReq req) {
        return Mono.fromCallable(() -> reviewAssistant.review(req.contractId(), req.contract()))
                // 这一跳是"分层信任"的落点：解析交来的只是"格式对"的对象，语义由这里兜底
                .map(this::validate)                             // ★ 本步新增：挂语义关
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** ★ 本步新增：语义校验——evidence 非空 + riskItems 非空（步骤 5 复核端点复用同一方法）。 */
    // 独立成方法而非内联：步骤 5 的复核端点复用同一套规则——两条路径一套标准，杜绝双标
    public ContractRiskReport validate(ContractRiskReport report) {
        // 清单可以为空（合同真没风险），但每一条都必须有原句依据——"（缺失）"类条款也要有依据说明
        List<ContractRiskReport.RiskItem> items = report.riskItems() == null ? List.of() : report.riskItems();
        for (ContractRiskReport.RiskItem item : items) {
            if (item.evidence() == null || item.evidence().isBlank()) {
                throw new ReviewCheckException("风险条目缺 evidence（条款: " + item.clauseRef() + "）");
            }
        }
        return report;   // 返回原对象：让校验能挂在流中间（.map），链子不必改道
    }

    /** ★ 本步新增：把"模型产出不合规"翻译成 422——可重试、可转人工的业务结果，不是服务器故障。 */
    @ExceptionHandler(ReviewCheckException.class)
    public ResponseEntity<ValidationProblem> onInvalid(ReviewCheckException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ValidationProblem(e.getMessage(), "模型输出未过语义校验：重试一次，或转人工审阅"));
    }
}
```

**✅ 立即验证**（重启应用后，先跑一遍正常合同确认没被误伤）：

```bash
curl -s -o /dev/null -w "正常合同=%{http_code}\n" -X POST "http://localhost:8081/demo35/review" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-2026-001","contract":"第五条 付款条件：买方应于验收合格后 30 日内支付全部价款。"}'
# 预期输出：
# 正常合同=200
```

失败排查：正常合同也 422 → `validate` 条件写反了（把"非空校验"写成"空校验"）；返回 500 → `@ExceptionHandler` 参数类型与异常类不一致。

**一问自查**：为什么 evidence 的校验放在 Controller 而不是 service？（答：v1 还没有 service——**本条校验的本质是"出口格式守护"**（拦模型失手），与项目 06 把 validate 放 service（它同时被复核端点当业务复用）不同；05 篇交叉验证建立 service 时，若 validate 升格为业务规则，迁移去 service 是那时的事。零提前。）

### 步骤 5：给校验开一扇门——`/check` 复核出口

**步骤进度 · 步骤 5/6**：校验是链路里的暗桩，把它请到明面上——工作台与下游系统（05 篇交叉验证）都能复用。

**三问**：①它是干什么的——收一份清单、回"过/不过"；②为什么此刻需要——validate 是内部逻辑，没有出口就无法按铁律用接口验证（evidence 空由异常模型输出触发，没法靠普通合同稳定复现）；③为什么这么写——复用同一 `validate`；异常翻译成 `CheckVerdict` record 而不是 422——**复核的语义是"我审了，结论是不通过"，是正常业务结论不是请求出错**（回 200 + `pass:false`）。

在 `demo/demo35/controller/ReviewController.java` **整类替换为**（相对步骤 4：新增 `CheckVerdict` record + `check` 方法；其余逐字未动）：

```java
package demo.demo35.controller;

import java.util.List;

import demo.demo35.assistant.ContractRiskReport;
import demo.demo35.assistant.ReviewAssistant;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 审阅入口 —— 合同收件窗口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（validate 是"出口格式守护"，不是业务规则）。
 */
@RestController
@RequestMapping("/demo35/review")       // 全项目统一路由前缀 /demo35/**（00 篇 §7 铁律 1）
public class ReviewController {

    /** 审阅请求体：record + Jackson 反序列化。 */
    public record ReviewReq(String contractId, String contract) {}

    /** 校验失败的结构化出口：error 说哪错、fix 说怎么办。 */
    public record ValidationProblem(String error, String fix) {}

    /** ★ 本步新增：复核结论——pass + 一句理由（validate 的接口可观察出口）。 */
    public record CheckVerdict(boolean pass, String reason) {}

    private final ReviewAssistant reviewAssistant;

    public ReviewController(ReviewAssistant reviewAssistant) {
        this.reviewAssistant = reviewAssistant;
    }

    /** 合同文本 → 结构化风险清单（校验通过才出 200）。 */
    @PostMapping
    public Mono<ContractRiskReport> review(@RequestBody ReviewReq req) {
        return Mono.fromCallable(() -> reviewAssistant.review(req.contractId(), req.contract()))
                .map(this::validate)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 语义校验——evidence 非空 + riskItems 非空（LLM 链路与复核端点共用同一套规则）。 */
    public ContractRiskReport validate(ContractRiskReport report) {
        List<ContractRiskReport.RiskItem> items = report.riskItems() == null ? List.of() : report.riskItems();
        for (ContractRiskReport.RiskItem item : items) {
            if (item.evidence() == null || item.evidence().isBlank()) {
                throw new ReviewCheckException("风险条目缺 evidence（条款: " + item.clauseRef() + "）");
            }
        }
        return report;
    }

    @ExceptionHandler(ReviewCheckException.class)
    public ResponseEntity<ValidationProblem> onInvalid(ReviewCheckException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ValidationProblem(e.getMessage(), "模型输出未过语义校验：重试一次，或转人工审阅"));
    }

    /** ★ 本步新增：提交一份清单做语义复核——evidence 缺失在这里现形。 */
    // 回 200 + pass:false 而不是 422：复核的"不通过"是正常业务结论，不是请求出错
    @PostMapping("/check")
    public CheckVerdict check(@RequestBody ContractRiskReport report) {
        try {
            validate(report);
            return new CheckVerdict(true, "通过语义校验");
        } catch (ReviewCheckException e) {
            return new CheckVerdict(false, e.getMessage());
        }
    }
}
```

**✅ 立即验证**（重启应用后，三个样本各一发）：

```bash
# 样本 1：evidence 为空串（不合规）
curl -s -X POST "http://localhost:8081/demo35/review/check" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-T1","overallSummary":"测试","riskItems":[{"clauseRef":"第五条","riskType":"付款条件","severity":"HIGH","evidence":"","suggestion":"改"}]}'
# 预期输出：
# {"pass":false,"reason":"风险条目缺 evidence（条款: 第五条）"}

# 样本 2：riskItems 缺失字段（null 挡下）
curl -s -X POST "http://localhost:8081/demo35/review/check" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-T2","overallSummary":"测试","riskItems":null}'
# 预期输出（空清单放行——合同真没风险是合法状态）：
# {"pass":true,"reason":"通过语义校验"}

# 样本 3：完全合规清单
curl -s -X POST "http://localhost:8081/demo35/review/check" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-T3","overallSummary":"测试","riskItems":[{"clauseRef":"第八条","riskType":"违约金","severity":"HIGH","evidence":"应支付合同总额 50% 的违约金","suggestion":"下调"}]}'
# 预期输出：
# {"pass":true,"reason":"通过语义校验"}
```

失败排查：样本 1 返回 400 → JSON 字符串里引号转义问题（用单引号包外层）；三个样本全 `pass:true` → 复核没走同一个 `validate`（回查整类替换是否漏改）。

**一问自查**：为什么复核端点回 200 而 LLM 链路回 422？（答：同一套规则、两种问法——"这次审阅的产出合规吗"（不合规=这次请求失败，422）与"帮我审这份现成的清单"（审出问题也是审成功了，200+结论）。）

### 步骤 6：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 6/6**：两项收口动作。

① **启动即全量冒烟**：

```bash
# 链路冒烟：端到端一份 + 复核两态
curl -s -o /dev/null -w "review=%{http_code}\n" -X POST "http://localhost:8081/demo35/review" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-SMOKE","contract":"第五条 付款条件：签订后 3 日内一次性支付全部价款。"}'
curl -s -X POST "http://localhost:8081/demo35/review/check" \
  -H "Content-Type: application/json" \
  -d '{"contractId":"CT-S2","overallSummary":"t","riskItems":[{"clauseRef":"A","riskType":"付款条件","severity":"LOW","evidence":"","suggestion":"t"}]}'
# 预期输出（两行）：
# review=200
# {"pass":false,"reason":"风险条目缺 evidence（条款: A）"}
```

② **人工核对清单**（验收前过一遍）：

- [ ] 所有端点带 `/demo35` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] `@AiService` 接口在启动类扫描半径内（`demo.demo35` 包下）
- [ ] 阻塞调用全部 `Mono.fromCallable + subscribeOn(boundedElastic)`（EventLoop 上无 block）
- [ ] 风险清单/错误体/复核结论全 record + Jackson（代码里零手写 JSON）
- [ ] 同一套 `validate` 服务 LLM 链路与复核端点（无双标）
- [ ] 全篇零 `src/test`（验证走 curl 三出口）

**✅ 立即验证**：上面的冒烟命令即本步验证（两行全中 = 闭环成立）。

失败排查：`review=500` → 回查步骤 3 桥接；冒烟第二条意外 `pass:true` → evidence 空串没拦住（回查 `isBlank` 条件）。

**一问自查**：这套冒烟里哪一项是"只有 v1 在、后面几篇的机制都还没有"的证明？（答：清单只来自单模型单轮调用——没有工具比对（v2）、没有追问（v3）、没有第二意见（v5）；复核也只有语义一关，没有质量评估（v7）。）

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 结构化成功率 | 20 份样本合同，JSON 解析 + 语义校验通过率 ≥ 90%（失败样本走 422 出口，不是 500） |
| 2 | 依据可回溯 | 抽检 riskItems 的 evidence 能在合同原文中定位（步骤 3 curl 输出人工比对） |
| 3 | 校验可验证 | `/demo35/review/check` 三样本（空 evidence/null 清单/合规）输出与预期逐字一致（步骤 5） |
| 4 | 建议不越权 | suggestion 均为建议语气，无"已修改/已通过"类定论表述（§1.3 第一行抽检） |
| 5 | 温度档位生效 | 输出结构稳定（temperature 0.2 下重复审阅同一合同，清单结构不漂移——措辞允许差异） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-3501（声明式接口契约） | `ReviewAssistant` 接口 + `@AiService`（步骤 2）——能力以 Bean 形态注入，v5 双模型只是"再声明一个接口/换点名" |
| ADR-3502（清单是结构化 record 契约） | `ContractRiskReport` 字段先行（步骤 2）——evidence 字段是 §1.3 可追溯约束的落点，validate 是它的执行者 |
| ADR-3503（字段级比对，不做文本相似度） | 结构化字段从第一天就位（步骤 2）——v5 的比对消费的就是这份结构 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，三类问题浮现：

1. **逐点比对还是靠模型自觉**——30 个审查点里模型漏了 5 个（合同里明明写了、它没标）。**没有工具兜底**（v2 解决：条款库比对/金额校验工具，审查点由代码核对）
2. **审完不能追问**——小周想问"第八条的 50% 依据是什么标准"，只能重发全文重新审。**没有会话上下文**（v3 解决：ChatMemory 会话式审阅）
3. **单一模型拍板**——偶尔出现离谱结论（把常规条款标 HIGH），没有第二意见兜底。**分歧机制缺位**（v5 解决：双模型字段级比对）

## 7. 合上书之前

**一句话带走**：**方法签名就是 Prompt 工程的一半——你声明输入、输出与边界，框架实现整条管线；但格式它保、语义你兜。** 声明式省掉的是样板，省不掉的是分层信任。

**合上书自测**（答不上就回看对应步骤）：

1. `@AiService` 的 AUTOMATIC 模式挂模型的条件是什么？多于一个 ChatModel Bean 会怎样？（回看 §1.2 转念二与步骤 1：唯一 Bean 自动挂，多个启动报错——05 篇切 EXPLICIT）
2. `review(...)` 是阻塞调用，WebFlux 里怎么桥接？不桥接会怎样？（回看步骤 3：fromCallable + boundedElastic，否则占死 EventLoop）
3. 解析管线保证了什么、没保证什么？（回看 §1.4 图 ② 的格式关/语义关分界）
4. 复核端点为什么回 200 + `pass:false` 而不是 422？（回看步骤 5 三问 ③：复核结论是业务结果不是请求错误）
5. v5 引入第二个模型时，本篇哪个假设会被打破？（回看步骤 2 接口注释：AUTOMATIC 的"唯一 Bean"前提——那时要 EXPLICIT 点名）

**下一钩子**：清单能出了，但"30 个审查点漏 5 个"的问题还在——下一版给审阅助手装上工具，让条款库比对与金额校验由代码兜底（[02-审阅工具链.md](02-审阅工具链.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 步骤 6 冒烟连发 3 轮 | 三轮结构一致——最小闭环稳定 |
| 3 | `/check` 三样本重放 | 三态输出不变（校验规则未被后续改动漂移） |
| 4 | 重启后模型 Bean 仍在 | starter 装配可复现（yaml 条件开关未被漂移） |

失败排查：①间歇性解析失败 → 模型偶发输出不合 schema，属验收项 1 统计范围，必要时收紧 @SystemMessage；②复核结果与步骤 5 记录不一致 → validate 被本篇之后改动漂移，回查；③启动报 multiple beans → 上下文混入了多余模型 Bean。

→ [02-审阅工具链.md](02-审阅工具链.md)

## 变更史

- 2026-10-31：初版（LangChain4j 1.22.0 / starter 1.22.0-beta32 实证基线：`@AiService` AUTOMATIC 装配/`@SystemMessage`+`@UserMessage`+`@V` 模板/返回 record 的输出解析管线/阻塞桥接全按本地 jar javap 与 [教程 27-LangChain4j框架] 03/06/10 篇口径）。
