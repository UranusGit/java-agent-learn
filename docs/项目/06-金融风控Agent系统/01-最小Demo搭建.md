# 项目 06：金融风控 Agent 系统 — 01-最小 Demo：结构化预审闭环

> **定位**：搭起一条**能跑的预审流水线**——信信贷员贴一段材料文本进来，系统回一份**结构化预审意见**（风险等级 + 理由 + 置信度 + 缺失清单，一份能被人逐条核对的底稿）。本篇刻意不碰审批流与审计链，先让预审这件事本身立住。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo06`、单应用、端口 8081、单 profile `demo06`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 25 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**——所有类只在被使用的步骤出现。动笔前建议先读 §1.2 的开工推演，6 个步骤里的每个类在那段故事里都有自己的角色；再扫一眼 §1.4 的三张全景图，全篇接口与数据流转一次看清。
>
> 「遇到阻塞？→ [教程 05-SpringAI核心机制/06-结构化输出 §2]、[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 为什么第一版只做"结构化预审"

先把范围说清楚：本篇**不碰审批、不碰审计、不碰脱敏**——这些在后面各有专篇（03/04/06）。第一版只干一件事：**让材料进、让意见出，且意见必须是结构化的**。

为什么非要"结构化"？因为这份意见不是给人读的一段话，它是**下游系统的 API**：审批工作台要按风险等级排待办（03 篇）、审计链要把每一步落进哈希链（04 篇）、交叉验证要逐字段比对两个模型的结论（05 篇）——它们全部消费同一个结构。结构一变，三个下游全改。所以第一版就得把这份结构钉死。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的预审 Agent：POST 材料文本 → 返回结构化预审意见 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → Service → ChatClient → 结构化输出；无审批、无审计、无记忆 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"预审能力本身还不存在" |

**本迭代明确不做**：不做上传/解析（材料以纯文本传入）、不做审批（意见直接返回）、不做审计（v4 再来）、不做多模型（v5 再来）。

### 1.2 一次开工推演：一份材料从收件到出意见（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 6 个步骤里的每个类，都能在这段推演里找到自己的角色。

信贷员小陈的桌上摞着小微企业的贷款申请：营业执照、银行流水、征信摘要，各一摞。她现在做的是人肉流水线——翻材料、对数字、凭经验找风险点、写预审意见。一天 40 份，一份翻二十分钟，从收件到出结果平均 **3.5 天**。

三件事最磨人：**数字要对三遍**（注册资本在营业执照里、月均回款在流水里、负债率在征信里，人眼跨文件比对，看漏一处整份重来）；**风险点靠师傅带**（"年末流水骤降"到底算不算问题？师傅说要结合行业周期看，新人只能猜）；**出了事说不清**（半年前一笔坏账追责，翻记录问"当时看到了什么、为什么给中等风险"——一摞纸质件，翻不出来）。

行里要上 AI 预审。但监管红线摆在那：**终审必须人工**（《个人贷款管理办法》审贷分离）。所以 AI 要做的不是"批贷款"，是**先出一份可核对的底稿**——风险等级、判断理由、置信度、缺了哪些材料，四条摆在一起交给审批员。

本篇要建的，就是这份底稿的第一版。它是一间只有两个工位的小作坊：

- **收件窗口（`PreTrialController`）**：全系统唯一的预审入口 `/demo06/pretrial`，只收单、只回件，一句业务逻辑都不沾；
- **预审员（`PreTrialService`）**：拿到材料，拼好提示词，跑一趟模型，把模型吐出的一段自由文本**装进固定格式的意见单**；
- **意见单（`PreTrialOpinion`）**：一份有固定栏目的表格——申请编号、风险等级、置信度、风险因子明细、材料缺失清单、一段给人看的总结。**下游三个系统全部在等这张表**，所以它的栏目第一步就得定死；
- **复核岗（`validate` + `/review`）**：模型自报的数值不认，逐条核对（置信度在不在 0~1、高风险等级有没有高风险因子撑着）。

**核心转念有两句**。第一句：**先画好格子，再让它答题。** 直觉说，先让模型跑起来看看它给什么，再慢慢调格式——风控里恰好反过来：这张意见单是下游系统的 API，格子没画好，后面三篇全白干。第二句：**框架管格式，业务管语义。** 直觉以为 `entity(Class)` 返回了对象就等于"结果可用"——它只保证 JSON 能解析成对象，不保证 confidence 不在 1.5、不保证高风险等级真的有高风险因子撑着。**格式错了框架会报错，语义错了只有你的业务层会报错**（而它现在还不存在）。

**类比到此为止**：真实银行的预审员会翻原件、会调征信系统、会打电话核实；这里的"预审员"只看信贷员贴过来的一段文本，不碰任何行内系统——学习态如此，后面各篇也不会碰，那是生产态的事。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 收件窗口 | `PreTrialController`（步骤 2） | `/demo06/pretrial` 只收材料、只回意见 |
| 意见单 | `PreTrialOpinion`（步骤 2） | 预审意见的固定格式，下游三个系统全在等它 |
| 预审员 | `PreTrialService`（步骤 2 占位 → 步骤 3 真本事） | 拼提示词、调模型、把自由文本装进意见单 |
| 模型 | DeepSeek（步骤 3 接入） | 出主意按 token 计费——v1 还没记账 |
| 复核岗 | `validate` + `/review`（步骤 4/5） | 不信模型自报的数值，逐条核对 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo06
├── ApplicationDemo06.java               # 00 篇已建：启动类，放包根让组件扫描覆盖全部子包（包根唯一 main）
├── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
│   └── PreTrialController.java          # 步骤 2：POST /demo06/pretrial（材料→意见）；步骤 4 加 422 出口；步骤 5 增 /review
└── service/                             # 全部业务逻辑所在：单实现直接写真实业务类，禁止 interface+impl
    ├── PreTrialOpinion.java             # 步骤 2：结构化输出契约 record（下游三系统的 API）
    ├── PreTrialService.java             # 步骤 2 占位实现 → 步骤 3 真实 LLM 调用 → 步骤 4 加 validate
    └── OpinionValidationException.java  # 步骤 4：语义校验失败异常（validate 抛出即消费）
```

> 本篇没有 `config/`：步骤内没有任何需要装配的 Bean（ChatClient 用注入 `ChatClient.Builder` 现取现建）。后续篇引入记忆/脱敏/审计等需要装配的能力时，`config/` 才会出现——零提前。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

本节三张图回答动手前你最想先知道的几件事：**这个系统对外有哪些接口、谁跟谁在什么顺序说话**（图 ①）、**数据在服务内部怎么流转**（图 ②）、**一条 curl 从进去到屏幕上打出结果，中间每个方法进去什么出来什么**（图 ③）。

**图 ① 接口时序图** —— 本篇对外只有两个接口（都挂在 `/demo06/pretrial` 下），这张图看它们各自跟谁说话、什么顺序、成功与失败的出口分别是什么。

```mermaid
sequenceDiagram
    autonumber
    participant C as 信贷员 curl
    participant CT as PreTrialController
    participant SV as PreTrialService
    participant LLM as DeepSeek

    Note over C,LLM: 接口 ① 预审 —— POST /demo06/pretrial
    C->>CT: ?applicationId=SO-0001 + 材料文本（text/plain）
    CT->>SV: preTrial(applicationId, materialText)
    SV->>LLM: system(预审人设 3 条规则) + user(材料)
    LLM-->>SV: JSON 文本
    SV->>SV: entity 反序列化 → validate 语义校验
    alt 校验通过
        SV-->>CT: Mono⟨PreTrialOpinion⟩
        CT-->>C: 200 预审意见 JSON
    else confidence 越界 / HIGH 无 high 因子
        SV-->>CT: OpinionValidationException
        CT-->>C: 422 ValidationProblem(error, fix)
    end

    Note over C,LLM: 接口 ② 复核 —— POST /demo06/pretrial/review
    C->>CT: 一份意见 JSON
    CT->>SV: validate(opinion)
    alt 合规
        SV-->>CT: 原样返回
        CT-->>C: 200 ReviewVerdict(pass=true)
    else 不合规
        SV-->>CT: OpinionValidationException
        CT-->>C: 200 ReviewVerdict(pass=false, reason)
    end
```

**连线怎么读**：`->>` 是请求（去），`-->>` 是回复（回）；`alt / else` 是分支——**同一个接口的两条出口**。凡出现 `Mono⟨…⟩` 的地方说明这一步是响应式的：链路上没有阻塞，直到 service 内部切到弹性池。最后一段（接口 ②）有个反直觉处值得先记一眼：**校验不通过，回的也是 200**——理由在步骤 5。

---

**图 ② 数据流转因果图** —— 图 ① 答"谁跟谁说话"，这张答"数据长什么样、在哪儿变形"。材料进来是一段字符串，出去是一份结构化的意见单，中间经过三次变形：**拼成 Prompt → 模型吐出自由文本 → 反序列化成对象 → 逐条核验语义**。右下角三条虚线是本篇**故意留下的洞**（v2 / v3 / v4 各补一个）——它们不是遗漏，是第一版划定的边界。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo06.yaml<br/>base-url / model / api-key"]
        BOOT["⚙ ApplicationDemo06<br/>组件扫描 demo.demo06 + 自动配置"]
        CB["⚙ ChatClient.Builder<br/>Spring AI 自动配置产出"]
        YML -.-> BOOT
        BOOT --> CB
    end

    MAT["信贷员贴的材料文本<br/>营业执照 · 流水 · 征信"] --> PROMPT
    PROMPT["PreTrialService.preTrial<br/>拼 Prompt：system 人设 + user 模板"] --> LLM
    LLM["DeepSeek<br/>跨进程 · 按 token 计费"] --> RAW
    RAW["一段 JSON 文本<br/>模型给什么是什么"] --> ENT
    ENT["entity(PreTrialOpinion.class)<br/>第一道关 · 格式"] --> OBJ
    OBJ["PreTrialOpinion 对象<br/>格式对了 · 语义还没验"] --> VAL
    VAL{"validate<br/>第二道关 · 语义"} -->|通过| OUT
    VAL -->|"confidence 越界<br/>HIGH 无 high 因子"| BAD
    OUT["Jackson 序列化"] --> TERM["终端 · 意见 JSON"]
    BAD["OpinionValidationException"] --> E422["422 ValidationProblem<br/>error + fix"]

    CB -.->|构造器注入 Builder<br/>现取现建| PROMPT

    OBJ -.->|"v1 的洞 ①<br/>模型自报自用"| P1
    P1["v2 置信度校准 + 分级路由"]
    VAL -.->|"v1 的洞 ②<br/>终审无人工闸门"| P2
    P2["v3 ToolCallingManager 装饰器"]
    RAW -.->|"v1 的洞 ③<br/>无留痕 · 说不清"| P3
    P3["v4 哈希链审计 + 决策回放"]

    style ASM fill:#fafafa
    style MAT fill:#f0f0f0
    style PROMPT fill:#f7f9f4
    style LLM fill:#fdf6e8
    style RAW fill:#f0f0f0
    style ENT fill:#f7f9f4
    style OBJ fill:#f3eefa
    style VAL fill:#f7f9f4
    style OUT fill:#f0f0f0
    style TERM fill:#f0f0f0
    style BAD fill:#f7f9f4
    style E422 fill:#f3eefa
    style P1 fill:#eef7ee
    style P2 fill:#eef7ee
    style P3 fill:#eef7ee
    style YML fill:#eef3fb
    style BOOT fill:#f0f0f0
    style CB fill:#eef3fb
```

**这张图最该记住的一处**：`entity(...)` 与 `validate` 之间那道**格式关 / 语义关**的分界。框架只保证格式，语义必须自己兜——全篇最容易想当然的地方就在这里，步骤 3 与步骤 4 会反复回到它。

---

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"组件与组件怎么连"（那是一张**结构图**，含装配期与痛点因果）。这张答最实操的一件：**拿一条 curl 从 `PreTrialController` 进去，一个个方法走下来——每个方法进去什么、出来什么，全用同一次请求的真实值**，直到终端打出那份 JSON。上半段是**装配期**（容器启动时一次性跑完，之后就只读），下半段是这次请求的完整旅程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo06.yaml<br/>base-url: api.deepseek.com<br/>model: deepseek-chat<br/>api-key: ${DEEPSEEK_API_KEY}"]
        BOOT["⚙ ApplicationDemo06<br/>@SpringBootApplication<br/>扫描 demo.demo06 全包"]
        CB["⚙ ChatClient.Builder<br/>spring-ai 自动配置产出<br/>（本篇零 @Bean ChatClient）"]
        YML -.-> BOOT
        BOOT --> CB
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo06/pretrial?applicationId=SO-0001<br/>-H #quot;Content-Type: text/plain#quot;<br/>-d #quot;营业执照: … 流水: … 征信: …#quot;"])

    C1["① 🔌 PreTrialController<br/>pretrial(@RequestParam applicationId,<br/>@RequestBody materialText)<br/>薄壳：只转发，零业务"]
    C2["② ✍ PreTrialService<br/>preTrial(applicationId, materialText)"]
    C3["③ 🔌 ChatClient<br/>.prompt()<br/>.system(预审人设 3 条规则)<br/>.user(材料模板装填)<br/>.call()<br/>.entity(PreTrialOpinion.class)"]
    LLM["④ 🟨 DeepSeek<br/>POST /chat/completions<br/>跨进程 · 按 token 计费"]
    V["⑤ ✍ PreTrialService.validate<br/>第一关格式已过 · 这里查语义"]
    JX["⑥ ⚙ Jackson 3<br/>record → JSON 文本"]
    WWW["⑦ ⚙ WebFlux<br/>写 200 + application/json"]
    BAD(["另一条出口 · 语义不过关时<br/>422 ValidationProblem#123;error, fix#125;"])
    END(["终点 · 终端屏幕上的样子<br/>#123;applicationId: SO-0001, riskLevel: MEDIUM,<br/>confidence: 0.72, riskFactors: […],<br/>missingMaterials: [], summaryReason: …#125;"])

    CB -.->|构造器注入 Builder<br/>现取现建| C2
    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 <-->|"去 ⟶ SO-0001 · 材料原文<br/>回 ⟵ Mono⟨PreTrialOpinion⟩"| C2
    C2 <-->|"去 ⟶ 人设 + 材料<br/>回 ⟵ 一段 JSON 文本"| C3
    C3 <-->|"去 ⟶ POST /chat/completions<br/>回 ⟵ JSON 文本"| LLM
    C2 -->|"entity 之后<br/>.map(this::validate)"| V
    V -->|"通过"| JX
    V -->|"越界 / HIGH 无 high 因子"| BAD
    JX --> WWW
    WWW --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style C3 fill:#eef3fb
    style LLM fill:#fdf6e8
    style V fill:#f7f9f4
    style JX fill:#f0f0f0
    style WWW fill:#f0f0f0
    style BAD fill:#eef7ee
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style BOOT fill:#f0f0f0
    style CB fill:#eef3fb
```

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、终端出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现**（类体 / 方法体 / 配置）· **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行，是容器 / 框架替你做掉的事）。**底色**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟪 数据契约 · 🟨 跨进程出去的模型供应商 · ⬜ 框架内部与终端；图底浅绿框是**留给后面几篇的洞**。

**顺着图 ③ 走一遍，就是这条 curl 的一生**：① 收件窗口把申请编号与材料原文转给预审员 → ② 预审员拼好"人设 + 材料"交给对话门面 → ③ ChatClient 把整条链（system / user / call / entity）一次装配发出 → ④ 模型跨进程返回一段 JSON 文本 → ⑤ **第一道关（entity）** 把文本变成对象，**第二道关（validate）** 逐条核对语义 → ⑥ 序列化成 JSON → ⑦ 由 WebFlux 写出响应。**任何一关不过，链子就在那一关转向另一条出口**（422 或 `pass:false`）。


## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架（`pom.xml` / 两段式配置 / `ApplicationDemo06.java`），本篇在其上增量。确认三件事：

1. `pom.xml` 基线含 `spring-boot-starter-webflux` + `spring-ai-starter-model-openai`（无新增依赖，本篇全部用基线内依赖）
2. `application.yaml` 只有两段式骨架（`.env` 导入 + `active: demo06`）；模型/端口配置在 `application-demo06.yaml`（`base-url: https://api.deepseek.com`、`model: deepseek-chat`、`port: 8081`）
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export


## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑（00 篇骨架第一次转起来）

**步骤进度 · 步骤 1/6**：还没有任何业务代码，先确认这台机器能转。

**为什么**：骨架能编译 ≠ 能运行。启动一次验证三件事——profile 生效（端口 8081 而非默认 8080）、组件扫描正常（启动类在包根）、模型配置装载成功。这是后面每一步的地基。

```bash
mvn spring-boot:run
# （application.yaml 已 active: demo06；如需命令行显式覆盖，-Dspring-boot.run.profiles=demo06 等效）
```

**考考它**：启动日志里那行 `Netty started on port 8081` 出现了吗？看到 8081 = profile 生效；如果看到 8080，去查 `active: demo06` 与文件名是不是逐字一致。

**✅ 立即验证**：预期启动日志出现：

```
Started ApplicationDemo06 in 2.1 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo06` 与文件名 `application-demo06.yaml` 是否逐字一致；启动即报 api-key 占位解析失败 → `DEEPSEEK_API_KEY` 未 export。

**一问自查**：这台机器转起来了，但它现在能用吗？（答：不能——一台没有任何接口的空壳。下一步把第一个接口挂上去。）


### 步骤 2：让第一个接口活过来——入口、意见单与占位预审员

**步骤进度 · 步骤 2/6**：上一稿是一台空转的机器。这一步它是**能接活儿**的——curl 打进去，屏幕上会打印出一份 JSON 意见。

**为什么先搭"空架子"而不是直接写业务**：真人写代码就是这个顺序——先想清楚**接口长什么样、回什么**，把这条链子接通、跑一次看它真的活着，再回头把里面的空壳一块块换成真本事。反过来（先把模型调通再想接口）会写出一堆"能跑但没法用"的代码。

这个接口要挂三样东西，一样推着一样出来：

**第一样 · 意见单（`PreTrialOpinion`）**。接口要"回一份预审意见"，那意见长什么样？六个栏目：申请编号、风险等级、置信度、风险因子明细、材料缺失清单、一段给人看的总结。

**三问**：①它是干什么的——结构化输出的目标类型，步骤 3 的 `entity(PreTrialOpinion.class)` 立刻消费它，v3 审批工作台/v4 回放/v5 比对也全部消费它；②为什么此刻需要——接口的返回类型就是它，没有它连方法签名都写不出来；③为什么这么写——record + 嵌套 enum/record 让 Jackson 直接反序列化（Jackson 3 原生支持 record），字段即契约，编译期锁定，任何消费方改字段名都会立刻编译报错。

`demo/demo06/service/PreTrialOpinion.java`（放 service 包：它是预审业务的领域契约，同包 service 产出、controller 透出，两处直接复用）：

```java
package demo.demo06.service;

import java.util.List;

/**
 * 结构化预审意见 —— 与 entity(Class) 配合的结构化输出契约（教程 05-SpringAI核心机制/06-结构化输出 §2）。
 * 全项目消费方：审批工作台(v3)、审计回放(v4)、交叉验证比对(v5)。
 * 为什么用 record：字段即契约——下游三个系统按栏目取值，改一个栏目名会在编译期全线报错，而不是运行期静默返回 null。
 */
public record PreTrialOpinion(
        String applicationId,           // 关联申请编号：审计回放/交叉验证都靠它把多个环节串成一条线
        RiskLevel riskLevel,            // LOW / MEDIUM / HIGH / REJECT_SUGGEST——审批工作台按它排待办优先级
        double confidence,              // 0.0-1.0 置信度：模型自报，v2 起要过校准，v1 先原样透出
        List<RiskFactor> riskFactors,   // 风险因子明细：每条都要能在材料原文里找到依据，否则复核岗拦下
        List<String> missingMaterials,  // 材料缺失清单：宁可说"流水没给"，也不许模型猜一个数出来
        String summaryReason            // 一段人话总结（给审批员看的）——上面五栏是给机器看的，这栏是给人看的
) {
    public enum RiskLevel {
        LOW, MEDIUM, HIGH, REJECT_SUGGEST
    }

    /** 单条风险因子：维度 + 严重度 + 材料中的原话依据 + 一句解释（依据字段是可追溯性的落点，不是装饰）。 */
    public record RiskFactor(
            String dimension,           // 经营稳定性/流水真实性/征信记录/行业风险
            String severity,            // low/medium/high
            String evidence,            // 材料中的依据（可回溯）——复核岗拿它回原文比对
            String description
    ) {}
}
```

**第二样 · 收件窗口（`PreTrialController`）**。最薄的一层：收下材料、交给谁去办、把结果回出去，自己不沾业务。

`demo/demo06/controller/PreTrialController.java`：

```java
package demo.demo06.controller;

import demo.demo06.service.PreTrialOpinion;
import demo.demo06.service.PreTrialService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 预审入口 —— 全系统唯一的预审收件窗口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（沾了就没法单独测业务、也没法被别的入口复用）。
 */
@RestController
@RequestMapping("/demo06/pretrial")          // 全项目统一路由前缀 /demo06/**（00 篇 §7 铁律 1）
public class PreTrialController {

    private final PreTrialService preTrialService;

    // 构造器注入而非 @Autowired 字段注入：依赖在编译期就固定下来（字段可 final），
    // 也不会出现"类能 new 出来但依赖是 null"的中间状态——单实现的依赖就该这么直白
    public PreTrialController(PreTrialService preTrialService) {
        this.preTrialService = preTrialService;      // 构造器注入：依赖关系在编译期可见，不留字段注入的后门
    }

    /** 材料文本 → 结构化预审意见（v1 不做上传/解析：材料以纯文本直传）。 */
    // 返回 Mono 而不是裸对象：整条链是响应式的（service 内部要切弹性池），
    // 若是同步签名，后面的流式与超时控制（09 篇）就没处接
    @PostMapping
    public Mono<PreTrialOpinion> pretrial(@RequestParam String applicationId,
                                          @RequestBody String materialText) {
        return preTrialService.preTrial(applicationId, materialText);
    }
}
```

**第三样 · 预审员（`PreTrialService`）——这一版只是个占位**。接口要活，就得有人干活；但真本事（调模型）放在下一步。此刻它返回一份**写死的意见**，作用是：让整条链子先接通，curl 能打通、JSON 能序列化、路由没写错——把"装配问题"和"业务问题"分开排查。

`demo/demo06/service/PreTrialService.java`（单实现直接写类，不建接口）：

```java
package demo.demo06.service;

import java.util.List;

import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

/**
 * 预审业务（占位版）—— 本步只证明"接口链子是通的"。
 * 为什么允许占位：装配错误（Bean 缺失/路由写错/序列化失败）和业务错误（模型输出不合规）混在一起排查会翻倍耗时。
 * 先让链路活、再换真本事，出了问题一眼知道该查哪一层。
 */
@Service
public class PreTrialService {

    /** 返回一份写死的意见：字段值都是假的不重要，重要的是这份 JSON 能被序列化出去。 */
    public Mono<PreTrialOpinion> preTrial(String applicationId, String materialText) {
        return Mono.just(new PreTrialOpinion(
                applicationId,
                PreTrialOpinion.RiskLevel.MEDIUM,
                0.5,
                List.of(),                                   // 空因子列表：占位而已，步骤 3 起由模型填充
                List.of(),                                   // 空缺失清单：同上
                "占位意见：预审逻辑尚未接入（步骤 3 换成真实模型调用）"));
    }
}
```

**考考它**：现在打一条真材料进去——它会思考吗？不会，它现在是个复读机。但这个复读机证明了一件事：**接口是活的**。看到 200 + JSON = 链路通、序列化对、路由没歪；如果 404，问题在装配层，跟模型无关。

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-0001" \
  -H "Content-Type: text/plain" \
  -d "营业执照: 广州XX贸易有限公司，注册资本500万元，经营范围为纺织服装批发，成立满3年。流水: 公账月均回款 50 万元，年末 3 个月骤降至不足10万元。征信: 无逾期记录，负债率约45%，近期有1笔经营贷申请。"
```

预期输出（**riskLevel/confidence/summaryReason 三项此刻是写死的占位值**，其余字段随请求走）：

```json
{"applicationId":"SO-0001","riskLevel":"MEDIUM","confidence":0.5,"riskFactors":[],"missingMaterials":[],"summaryReason":"占位意见：预审逻辑尚未接入（步骤 3 换成真实模型调用）"}
```

失败排查：404 → 启动类是否在 `demo.demo06` 包根（Controller 没被扫到）或路由漏了 `/demo06` 前缀；500 且日志报 `NoSuchBeanDefinitionException` → `PreTrialService` 没被扫到（检查它是否带了 `@Service`）；返回非 JSON → 序列化器没认出 record（检查 Jackson 3 是否在 classpath，Boot 4.1 自动装配）。

**一问自查**：这一步我们故意写了"假"的业务逻辑，为什么不算提前铺代码？（答：占位实现是**被入口推着出现的**——接口要活就得有人接单，它是链路闭环的最小代价。步骤 3 整个类会被换掉，不产生任何遗留。）


### 步骤 3：让意见真由模型产出——结构化输出接上 DeepSeek

**步骤进度 · 步骤 3/6**：接口通了，但它说的是假话。这一步把复读机换成真的预审员。

**三问**：①它是干什么的——`PreTrialService` 变成真本事：拼 Prompt、调模型、把模型吐出的自由文本变成 `PreTrialOpinion`；②为什么此刻需要——契约已立、链路已通，就差这最后一块（前两步都是为它铺的路）；③为什么这么写——两个易错点在这里集中处理：**阻塞桥接**（`chatClient.call()` 是阻塞调用，直接跑在 Netty EventLoop 上会卡死全线，必须 `Mono.fromCallable(...).subscribeOn(boundedElastic)` 切到弹性池，见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]）；**提示词固化监管红线**（预审 System Prompt 的规则 3 写死"你只做预审建议，终审由人工完成"——这是 ADR-101 在代码里的落点，不是随便一句提示词）。

在 `demo/demo06/service/PreTrialService.java` **整类替换为**（相对步骤 2 的占位版：真实调用取代写死返回值；新增 ChatClient 依赖与 System Prompt 常量）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;          // ★ 本步新增：ChatClient 是 Spring AI 的对话门面
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;                       // ★ 本步新增：弹性池调度器（阻塞段隔离）

/** 预审业务：材料文本 → 结构化预审意见（本应用唯一的对话业务所在）。 */
@Service
public class PreTrialService {

    /** 预审 System Prompt：规则 3 是监管红线（ADR-101：只建议、不终审）。 */
    // 提示词写成 static final 常量而不是每次现拼：它是"规则"不是"数据"，与请求无关，编译期就固化下来
    private static final String PRETRIAL_SYSTEM = """             // ★ 本步新增：系统提示词常量（占位版没有它）
            你是小微企业信贷预审助手。根据信贷员提供的申请材料输出预审意见。
            规则：
            1. 每个风险因子必须引用材料中的具体证据，禁止臆造
            2. 材料不足以判断的维度，归入 missingMaterials 而不是猜测
            3. 你只做预审建议，终审由人工完成——输出中不得出现"批准"字样的最终决定
            """;

    private final ChatClient chatClient;                        // ★ 本步新增：对话依赖（占位版没有任何依赖）

    // 为什么用 ChatClient 而不是直接调 ChatModel：ChatClient 是门面，把"拼提示词 → 调模型 → 解析结果"
    // 收成一条链；直接摸 ChatModel 得自己组装 Prompt、自己取 Content、自己做结构化转换，
    // 而后面几篇要挂的记忆 / 工具 / 流式，也全都得手写——门面把它们留成了一条条可插拔的方法

    // 注入 Builder 而不是现成的 ChatClient：本项目零 @Bean ChatClient，
    // 这样容器里不会出现多个同类型 Bean，也就不需要 @Primary 去消歧
    public PreTrialService(ChatClient.Builder chatClientBuilder) {   // ★ 本步修改：原为无参构造器
        this.chatClient = chatClientBuilder.build();            // 现取现建：每次 build 得到独立实例，配置互不污染
    }

    public Mono<PreTrialOpinion> preTrial(String applicationId, String materialText) {
        // ★ 本步修改：原为 Mono.just(写死意见)——整段换成真实模型调用
        // Mono.fromCallable 的语义：把阻塞调用包成"惰性声明"——订阅时才执行，不订阅什么都不会发生
        return Mono.fromCallable(() -> chatClient.prompt()      // ★ 本步修改：原为 Mono.just(写死意见)
                        .system(PRETRIAL_SYSTEM)                 // 人设与规则：模型的行为边界由这一句划定
                        .user(u -> u.text("""
                                申请编号：{appId}
                                申请材料：
                                {material}
                                """)
                                .param("appId", applicationId)   // 模板占位装填：{} 由 param 按名字替换
                                .param("material", materialText))
                        .call()                                  // call 等完整响应；stream 才是流式（09 篇的事）
                        .entity(PreTrialOpinion.class))          // 结构化输出（教程 05-SpringAI核心机制/04 §2）
                // 这一行是本篇的保命细节：不切线程，上面的阻塞调用会占死 Netty EventLoop，全线卡住
                .subscribeOn(Schedulers.boundedElastic());       // 阻塞段隔离到弹性池，绝不占 EventLoop
    }
}
```

> **API 真实性标注**（本地 jar javap 实证）：`entity(Class)` 是 Spring AI 2.0.0 真实重载（`CallResponseSpec.entity(Class<T>)`）；`entity(Class, spec -> ...)` 同样真实，但 `EntityParamSpec` 仅有 `useProviderStructuredOutput()` 与 `validateSchema()` 两个方法——`maxAttempts()` 不存在，自动重试框架不内置（[教程 23-SpringAI2-API基准]）。本篇用最简 `entity(Class)`：对 DeepSeek（仅支持 `json_object` 一档）与 spec 变体效果差别不大。`.user(u -> u.text(...).param(...))` 的模板占位 `{appId}`/`{material}` 为 `PromptUserSpec.text/param` 真实签名。

预审请求的完整线程旅程（EventLoop 只做订阅与响应组装，阻塞段全在弹性池）：

```mermaid
sequenceDiagram
    participant C as 信贷员 curl
    participant N as Netty EventLoop
    participant B as boundedElastic 弹性池
    participant L as DeepSeek

    C->>N: POST /demo06/pretrial 材料文本
    N->>B: preTrial 订阅即切换线程
    B->>L: 阻塞 HTTP 等待结构化 JSON
    L-->>B: JSON 文本
    B->>B: entity 反序列化
    B-->>N: Mono 完成信号
    N-->>C: 200 预审意见 JSON
```

**最容易写错的三个姿势**（对照）：

| # | 错误姿势 | 后果 | 正确姿势 |
|---|---------|------|---------|
| 1 | `chatClient.call()` 直接在 Netty 线程跑 | EventLoop 阻塞，全线卡死 | `Mono.fromCallable(...).subscribeOn(boundedElastic)` |
| 2 | `entity(PreTrialOpinion.class, spec -> spec.maxAttempts(3))` | `maxAttempts()` 不是 `EntityParamSpec` 的真实方法，编译不过 | `entity(PreTrialOpinion.class)`，或真实重载 `entity(Class, spec -> spec.useProviderStructuredOutput().validateSchema())` |
| 3 | 拿到 `entity()` 结果不校验直接用 | confidence 越界、HIGH 无 high 因子支撑仍被消费 | 业务层 `validate(...)` 兜底（下一步建） |

**考考它**：同一条材料再发一遍——这次屏幕上的意见是**活的**了。看出区别了吗？confidence 不再是 0.5，riskFactors 里出现了具体的维度和证据。**先猜一下它会报什么等级**，再看结果对不对。

**✅ 立即验证**（重启应用后，发同一条材料）：

```bash
curl -s -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-0001" \
  -H "Content-Type: text/plain" \
  -d "营业执照: 广州XX贸易有限公司，注册资本500万元，经营范围为纺织服装批发，成立满3年。流水: 公账月均回款 50 万元，年末 3 个月骤降至不足10万元。征信: 无逾期记录，负债率约45%，近期有1笔经营贷申请。"
```

预期输出（`PreTrialOpinion` 序列化，**字段结构必须与契约一致；各字段值因模型而异**）：

```json
{"applicationId":"SO-0001","riskLevel":"MEDIUM","confidence":0.72,"riskFactors":[{"dimension":"流水真实性","severity":"medium","evidence":"年末 3 个月骤降至不足10万元","description":"公账月均回款 50 万元，年末连续 3 个月骤降，现金流稳定性存疑"}],"missingMaterials":[],"summaryReason":"经营主体成立满 3 年且征信无逾期，但年末流水骤降需关注还款能力；建议进入人工详审。"}
```

再发一份缺失材料样本（只有营业执照、无流水无征信）：

```bash
curl -s -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-0002" \
  -H "Content-Type: text/plain" \
  -d "营业执照: 广州XX贸易有限公司，注册资本500万元，经营范围为纺织服装批发，成立满3年。" | grep -o "missingMaterials\":\[[^]]*\]"
# 预期输出（缺失维度归位，不臆造风险因子）：
# "missingMaterials":["流水","征信"]
```

失败排查：编译错在 `maxAttempts` → 用了臆造 API（回查上表第 2 行）；启动报 `NoUniqueBeanDefinitionException` → 容器里有多余 ChatClient Bean（本篇零 `@Bean ChatClient`，检查是否照抄了旧版资料）；响应迟迟不回且日志有 EventLoop 告警 → 漏了 `subscribeOn(Schedulers.boundedElastic())`。

**一问自查**：模型把 `confidence` 报成 1.5，这条链路会报错吗？（答：不会。`entity()` 只管 JSON 能不能解析成对象，1.5 是个合法的 double——这正是下一步要堵的洞。）


### 步骤 4：模型不可信怎么办——语义校验与 422 出口

**步骤进度 · 步骤 4/6**：意见能产出了，但它现在是"模型说了算"。这一步把验收权收回自己手里。

**三问**：①它是干什么的——`validate` 逐条核对模型自报的数值；②为什么此刻需要——`entity()` 只保格式不保语义，confidence 越界、高风险等级却没有高风险因子撑着，这些只有业务层能拦（**分层信任**：框架管格式，业务管语义）；③为什么这么写——校验失败不是 500 裸异常，而是 **422 + 结构化错误体**（`ValidationProblem` record 经 Jackson 序列化——`error` 说哪错了、`fix` 告诉怎么办），调用方拿到的永远是可解析的 JSON。

**先建异常类**（`validate` 抛出即被消费，故此刻才登场）：

`demo/demo06/service/OpinionValidationException.java`：

```java
package demo.demo06.service;

/**
 * 结构化输出语义校验失败 —— 不能信任 LLM 输出的格式与数值范围。
 * 为什么自定义异常而不是 IllegalArgumentException：调用方要能精确捕获"模型输出不合规"这一类错误，
 * 与"请求参数写错了"区分开——前者可重试或转人工，后者是调用方自己的问题。
 */
public class OpinionValidationException extends RuntimeException {

    public OpinionValidationException(String message) {
        super(message);
    }
}
```

**再给预审员加上复核岗**。在 `demo/demo06/service/PreTrialService.java` **整类替换为**（相对步骤 3：只新增 `validate` 方法与其 import，`preTrial` 方法体多挂一次 `.map(this::validate)`）：

```java
package demo.demo06.service;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 预审业务：材料文本 → 结构化预审意见（本应用唯一的对话业务所在）。 */
@Service
public class PreTrialService {

    /** 预审 System Prompt：规则 3 是监管红线（ADR-101：只建议、不终审）。 */
    private static final String PRETRIAL_SYSTEM = """
            你是小微企业信贷预审助手。根据信贷员提供的申请材料输出预审意见。
            规则：
            1. 每个风险因子必须引用材料中的具体证据，禁止臆造
            2. 材料不足以判断的维度，归入 missingMaterials 而不是猜测
            3. 你只做预审建议，终审由人工完成——输出中不得出现"批准"字样的最终决定
            """;

    private final ChatClient chatClient;

    public PreTrialService(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    public Mono<PreTrialOpinion> preTrial(String applicationId, String materialText) {
        // 与步骤 3 相比，链子只多了一跳（下面那条 .map）——本次整类替换的全部目的就是挂上那道关卡，
        // 其余每一行都逐字未动：这种"只动一处"的替换，正是把改动风险压到最低的写法
        // 链子本身与步骤 3 一致；变化只在下游多挂了一道 map（见下面 ★ 行）
        return Mono.fromCallable(() -> chatClient.prompt()
                        .system(PRETRIAL_SYSTEM)
                        .user(u -> u.text("""
                                申请编号：{appId}
                                申请材料：
                                {material}
                                """)
                                .param("appId", applicationId)
                                .param("material", materialText))
                        .call()
                        .entity(PreTrialOpinion.class))          // 结构化输出（教程 05-SpringAI核心机制/04 §2）
                // 这一跳是"分层信任"的落点：框架交出来的只是"格式对"的对象，能不能用由业务说了算
                .map(this::validate)                             // ★ 本步新增：格式对了还要过语义关（分层信任的落点）
                .subscribeOn(Schedulers.boundedElastic());       // 阻塞段隔离到弹性池，绝不占 EventLoop
    }

    /** ★ 本步新增：分层信任——entity 只保证 JSON 可解析；语义由这里兜底（步骤 5 复核端点复用同一方法）。 */
    // 为什么校验要独立成 public 方法、而不是内联进 preTrial：
    // 步骤 5 的复核端点要复用同一套规则——内联了就只能复制一份，复制出来的规则迟早漂移，
    // 而"同一份意见在两条路径上判定不一致"，恰是合规审计里最忌讳的事
    public PreTrialOpinion validate(PreTrialOpinion opinion) {
        // 第一关：置信度是"概率"不是"分数"——越界说明模型对字段语义的理解已经跑偏
        if (opinion.confidence() < 0 || opinion.confidence() > 1) {
            throw new OpinionValidationException("confidence 越界: " + opinion.confidence());
        }
        // 高风险等级必须有 high 因子撑着：否则"等级"和"依据"对不上，审批员拿到的是一张自相矛盾的单子
        if (opinion.riskLevel() == PreTrialOpinion.RiskLevel.HIGH && opinion.riskFactors().stream()
                .noneMatch(f -> "high".equals(f.severity()))) {
            throw new OpinionValidationException("HIGH 等级必须至少有一个 high 风险因子支撑");
        }
        // 返回原对象而不是 void：让校验可以优雅地挂在流中间（.map(this::validate)），链子不必为此改道
        return opinion;
    }
}
```

**最后给收件窗口装一个"出错时怎么说"的出口**。在 `demo/demo06/controller/PreTrialController.java` **整类替换为**（相对步骤 2：新增 `ValidationProblem` record 与 `@ExceptionHandler` 方法及其 import）：

```java
package demo.demo06.controller;

import demo.demo06.service.OpinionValidationException;           // ★ 本步新增
import demo.demo06.service.PreTrialOpinion;
import demo.demo06.service.PreTrialService;

import org.springframework.http.HttpStatus;                       // ★ 本步新增
import org.springframework.http.ResponseEntity;                   // ★ 本步新增
import org.springframework.web.bind.annotation.ExceptionHandler;  // ★ 本步新增
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 预审入口 —— 全系统唯一的预审收件窗口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（沾了就没法单独测业务、也没法被别的入口复用）。
 */
@RestController
@RequestMapping("/demo06/pretrial")          // 全项目统一路由前缀 /demo06/**（00 篇 §7 铁律 1）
public class PreTrialController {

    private final PreTrialService preTrialService;

    public PreTrialController(PreTrialService preTrialService) {
        this.preTrialService = preTrialService;      // 构造器注入：依赖关系在编译期可见，不留字段注入的后门
    }

    /** 材料文本 → 结构化预审意见（v1 不做上传/解析：材料以纯文本直传）。 */
    @PostMapping
    public Mono<PreTrialOpinion> pretrial(@RequestParam String applicationId,
                                          @RequestBody String materialText) {
        return preTrialService.preTrial(applicationId, materialText);
    }

    /** ★ 本步新增：校验失败的结构化出口（record + Jackson 序列化，代码里零手写 JSON）。 */
    // 两个字段各管一头：error 说"哪错了"（给排查的人），fix 说"怎么办"（给系统或值班的人）
    public record ValidationProblem(String error, String fix) {}

    /** ★ 本步新增：把"模型输出不合规"翻译成 422——不是服务器错误，是可重试、可转人工的业务结果。 */
    // @ExceptionHandler 按异常类型匹配：流里任何一环抛 OpinionValidationException，都会落到这里，
    // 于是"模型失手"从一条 500 堆栈，变成一份调用方读得懂的 JSON
    @ExceptionHandler(OpinionValidationException.class)
    public ResponseEntity<ValidationProblem> onInvalid(OpinionValidationException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ValidationProblem(e.getMessage(), "模型输出未过语义校验：重试一次，或转人工预审"));
    }
}
```

**考考它**：正常材料永远走不到 422——校验拦的是模型偶尔的失手。所以这一步我们直接拿一份**故意写坏的意见**去问复核逻辑，看它认不认得出。下一步的 `/review` 端点就是为它准备的（**先用下一段的 curl 验证 `validate` 的规则对不对**）。

**✅ 立即验证**（重启应用后，先跑一遍正常材料确认没被校验误伤）：

```bash
# ① 正常材料：应当照常返回 200（校验没误伤合规输出）
curl -s -o /dev/null -w "正常材料=%{http_code}\n" -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-0001" \
  -H "Content-Type: text/plain" \
  -d "营业执照: 广州XX贸易有限公司，注册资本500万元，成立满3年。流水: 月均回款50万元。征信: 无逾期记录。"
# 预期输出：
# 正常材料=200
```

失败排查：正常材料也返回 422 → `validate` 规则写反了（回查 `noneMatch` 的条件）；返回 500 → `@ExceptionHandler` 没生效（检查异常类与 handler 的参数类型是否一致，`@ExceptionHandler` 按类型匹配）。

**一问自查**：为什么校验放在 `service` 而不是 `controller`？（答：这是业务规则，不是 HTTP 层的关注点。controller 只负责把它的结论翻译成状态码——所以校验失败在这里变成 422，而在步骤 5 的复核端点里会被翻译成另一种东西。）


### 步骤 5：给校验开一扇门——`/review` 复核出口

**步骤进度 · 步骤 5/6**：校验逻辑已经躺在链路里了，但它是个"暗桩"——只有模型偶尔失手时才现形，没法稳定验证、也没法被别的系统复用。这一步把它请到明面上。

**三问**：①它是干什么的——接收一份预审意见、返回"过/不过"的复核结论，把 `validate` 从"LLM 链路里的暗桩"变成 curl 可验证、调用方可消费的端点（审批工作台 v3 展示意见前、审计回放 v4 复核历史意见，都会消费它）；②为什么此刻需要——`validate` 是纯内部逻辑，没有出口就无法按铁律用接口验证它（置信度越界/HIGH 无 high 因子由异常模型输出触发，没法靠普通材料 curl 稳定复现）；③为什么这么写——复用同一个 `validate` 方法（步骤 4 的 LLM 链路与本端点是同一套校验规则，不存在两套标准），异常在这里被翻译成 `ReviewVerdict` record 而不是 422——复核端点的语义是"我审了，结论是不通过"，不是请求出错。

在 `demo/demo06/controller/PreTrialController.java` **整类替换为**（相对步骤 4：新增 `ReviewVerdict` record + `review` 方法；其余与步骤 4 一致）：

```java
package demo.demo06.controller;

import demo.demo06.service.OpinionValidationException;
import demo.demo06.service.PreTrialOpinion;
import demo.demo06.service.PreTrialService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/**
 * 预审入口 —— 全系统唯一的预审收件窗口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（沾了就没法单独测业务、也没法被别的入口复用）。
 */
@RestController
@RequestMapping("/demo06/pretrial")          // 全项目统一路由前缀 /demo06/**（00 篇 §7 铁律 1）
public class PreTrialController {

    private final PreTrialService preTrialService;

    public PreTrialController(PreTrialService preTrialService) {
        this.preTrialService = preTrialService;      // 构造器注入：依赖关系在编译期可见，不留字段注入的后门
    }

    /** 材料文本 → 结构化预审意见（v1 不做上传/解析：材料以纯文本直传）。 */
    @PostMapping
    public Mono<PreTrialOpinion> pretrial(@RequestParam String applicationId,
                                          @RequestBody String materialText) {
        return preTrialService.preTrial(applicationId, materialText);
    }

    /** 校验失败的结构化出口（record + Jackson 序列化，代码里零手写 JSON）。 */
    public record ValidationProblem(String error, String fix) {}

    /** 把"模型输出不合规"翻译成 422——不是服务器错误，是可重试、可转人工的业务结果。 */
    @ExceptionHandler(OpinionValidationException.class)
    public ResponseEntity<ValidationProblem> onInvalid(OpinionValidationException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ValidationProblem(e.getMessage(), "模型输出未过语义校验：重试一次，或转人工预审"));
    }

    /** ★ 本步新增：复核结论——pass + 一句理由（validate 的接口可观察出口）。 */
    // 为什么是 boolean 而不是抛异常：复核的"不通过"是正常业务结论，不是故障——用值表达，不打断调用方
    public record ReviewVerdict(boolean pass, String reason) {}

    /** ★ 本步新增：提交一份预审意见做语义复核——confidence 越界 / HIGH 无 high 因子支撑在这里现形。 */
    // 与 LLM 链路复用同一个 validate：两条路径一套规则，杜绝"线上按 A 判、复核按 B 判"的双标准
    @PostMapping("/review")
    public ReviewVerdict review(@RequestBody PreTrialOpinion opinion) {
        try {
            preTrialService.validate(opinion);
            return new ReviewVerdict(true, "通过语义校验");
        } catch (OpinionValidationException e) {
            // 复核端点的语义是"我审了，结论是不通过"，不是"请求出错"——所以回 200 + 结论，不回 422
            return new ReviewVerdict(false, e.getMessage());
        }
    }
}
```

**考考它**：拿三份"问题意见"去撞这扇门——一份置信度 1.5、一份高风险却只有中风险因子、一份完全合规。**先猜哪份会被拦，再看结果**。

**✅ 立即验证**（重启应用后，三个样本各一发）：

```bash
# 样本 1：confidence 越界（1.5 不在 [0,1]）
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-TEST1","riskLevel":"LOW","confidence":1.5,"riskFactors":[],"missingMaterials":[],"summaryReason":"测试样本"}'
# 预期输出：
# {"pass":false,"reason":"confidence 越界: 1.5"}

# 样本 2：HIGH 等级但没有 high 风险因子支撑（唯一因子是 medium）
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-TEST2","riskLevel":"HIGH","confidence":0.9,"riskFactors":[{"dimension":"征信记录","severity":"medium","evidence":"近期有1笔经营贷申请","description":"测试描述"}],"missingMaterials":[],"summaryReason":"测试样本"}'
# 预期输出：
# {"pass":false,"reason":"HIGH 等级必须至少有一个 high 风险因子支撑"}

# 样本 3：合规意见（MEDIUM + medium 因子，数值均在界内）
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" \
  -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-TEST3","riskLevel":"MEDIUM","confidence":0.72,"riskFactors":[{"dimension":"流水真实性","severity":"medium","evidence":"年末 3 个月骤降至不足10万元","description":"现金流稳定性存疑"}],"missingMaterials":[],"summaryReason":"测试样本"}'
# 预期输出：
# {"pass":true,"reason":"通过语义校验"}
```

失败排查：样本 1 返回 400 参数错误 → `confidence` 传成了字符串（JSON 数字不要加引号）；三个样本全 `pass:true` → 复用方法不是 `validate`（复核逻辑与 LLM 链路脱钩成两套标准了，回查整类替换是否漏改）。

**一问自查**：为什么复核端点回 200 而 LLM 链路回 422？（答：同一套校验规则，两种问法。"这条链路产出的东西合规吗"——不合规就是这次请求失败；"你帮我审这份现成的意见"——审出问题也是**审成功了**。）


### 步骤 6：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 6/6**：闭环通了。最后做一件事——把"它现在是好的"变成"它一直可以是好的"。

**为什么**：此刻闭环是通的，但没有任何东西阻止下一个改动把它弄脏。学习态不引入测试框架（验证一律走接口三出口：curl / grep 日志 / 指标），改用**两项收口动作**：

① **启动即全量冒烟**：重启应用，下面的命令序列就是预审闭环健康度的接口证明——任何一处装配断裂（Bean 缺失/路由丢失/校验脱钩）都会在这一串里爆掉：

```bash
# 链路冒烟：端到端一份 + 缺失样本归位 + 复核三态
curl -s -o /dev/null -w "pretrial=%{http_code}\n" -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-SMOKE" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年，注册资本500万元。流水: 月均回款50万元。征信: 无逾期。"
curl -s -X POST "http://localhost:8081/demo06/pretrial?applicationId=SO-SMOKE2" \
  -H "Content-Type: text/plain" -d "营业执照: 成立满3年。" | grep -c missingMaterials
curl -s -X POST "http://localhost:8081/demo06/pretrial/review" -H "Content-Type: application/json" \
  -d '{"applicationId":"SO-T","riskLevel":"LOW","confidence":1.5,"riskFactors":[],"missingMaterials":[],"summaryReason":"t"}'
# 预期输出（三行）：
# pretrial=200
# 1
# {"pass":false,"reason":"confidence 越界: 1.5"}
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 所有端点带 `/demo06` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] Controller 只做参数接收与转发，业务逻辑全部在 `service/`
- [ ] service 单实现直接写真实业务类，无 interface+impl
- [ ] 代码里零手写 JSON 字符串（契约/错误体/复核结论全 record + Jackson；curl 命令里的 JSON 字面量不算）
- [ ] 阻塞调用全部隔离在 `boundedElastic`（EventLoop 上无 block）
- [ ] 全篇零 `src/test`（校验逻辑的验证走 `/review` 端点，不写单元测试）

**考考它**：把上面三行冒烟连跑三轮——三轮输出逐字一致吗？一致 = 闭环稳（这也是 §6 回归表第 2 行的判据）。

**✅ 立即验证**：上面的冒烟命令即本步验证（三行全中 = 闭环在运行期成立）。

失败排查：`pretrial=500` 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 3）；`grep -c missingMaterials` 为 0 → 缺失样本被臆造出了风险因子（回查 System Prompt 规则 2）。

**一问自查**：这套冒烟里哪一行是"只有 v1 在、后面几篇的机制都还没有"的证明？（答：只有三行——预审、缺失归位、复核。审批（v3）、审计（v4）、脱敏（v6）在这里一行都没有，它们还没被建出来。）


## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 结构化成功率 | 100 份样本材料，JSON 解析 + 语义校验通过率 ≥ 95%（失败样本走 422 出口，不是 500） |
| 2 | 证据可回溯 | 抽检风险因子 evidence 字段能在材料原文中定位（步骤 3 缺失样本 curl） |
| 3 | 缺失归位 | 材料缺失的维度进 missingMaterials，不臆造风险因子（步骤 3 缺失样本 curl） |
| 4 | 无终审越权 | 输出中无"批准/拒绝"最终决定表述，只有建议等级（System Prompt 规则 3 + 人工抽检） |
| 5 | 校验可验证 | `/demo06/pretrial/review` 三样本（越界/不一致/合规）输出与预期逐字一致（步骤 5） |

## 5. 本迭代的 ADR 落点

v1 的关键取舍已在 00 篇预录 ADR 中定型，本迭代是它们的**首次代码落地**，不新开编号（保持 12 篇总账 101-136 连续闭合）：

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-104（结构化结论比对） | 输出契约 `PreTrialOpinion` schema 先行（步骤 2）——v5 字段级比对与 v4 回放全部消费此契约 |
| ADR-101（终审人工） | System Prompt 规则 3「只做预审建议」（步骤 3）+ 验收项 4 的无越权核验 |

完整总账见 [12-ADR架构决策记录.md](12-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，两类问题浮现：

1. **置信度是"自由心证"**——模型报 0.9 的建议照样出错，报 0.5 的有时很准。审批员盯着这一栏犯嘀咕：**这个数字到底能不能信？什么级别的建议可以走快速通道、什么级别必须转人工？**（v2 解决：把"自报置信度"换成"按历史一致率校准过的置信度"）
2. **没有人工环节**——信贷员直接拿 HIGH 建议当结论用，**监管红线（终审必须人工）形同虚设**：系统里"谁批的"这一栏，现在填的是模型的名字。（v3 解决：给终审动作装一道闸门，模型只能说"我建议提交终审"，真正提交必须有人签字）

## 7. 合上书之前

**一句话带走**：**先画好格子，再让它答题；格子之外的语义，自己兜底。** 这份意见单是下游三个系统的 API——结构钉死了，后面四篇才叠得上去。

**合上书自测**（答不上就回看对应步骤）：

1. 为什么第一步不写模型调用，反而先写一个返回假数据的 `PreTrialService`？（回看步骤 2 的"一问自查"：把装配问题和业务问题分开排查）
2. `entity(PreTrialOpinion.class)` 返回了对象，为什么还不算"结果可用"？它保证了什么、没保证什么？（回看步骤 3 末尾的自查 + 步骤 4 的三问）
3. `validate` 为什么放在 service 而不是 controller？同一套规则为什么一个翻译成 422、另一个翻译成 200+`pass:false`？（回看步骤 4、5 的自查）
4. 如果模型返回的 JSON 里多了一个契约没有的字段，会发生什么？少了一个呢？（提示：Jackson 3 对 record 的默认策略——多余字段默认忽略，缺失字段在 `double` 上会给 0.0，而 `0.0` 能过 `validate`——这是 v1 的一个已知宽松点，v4 的审计与 v5 的交叉验证会补上）

**下一钩子**：`confidence` 这一栏现在还是模型自己说了算。但审批员要的是"这个数字能不能信"——下一版给置信度装上校准器，再配一张风险分级决策矩阵（[02-置信度与风险分级.md](02-置信度与风险分级.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS`——契约/服务/入口三层无编译错误 |
| 2 | 步骤 6 冒烟序列连发 3 轮 | 三轮输出逐字一致——最小闭环稳定（跨请求一致性） |
| 3 | 缺失材料样本 + 完整材料样本混合发 | missingMaterials 归位与风险因子识别互不串扰（跨样本回归） |
| 4 | `/review` 三样本重放 | 越界/不一致/合规三态输出不变（校验规则未被后续改动漂移） |

失败排查：①间歇性 JSON 解析失败 → DeepSeek 偶发非 JSON 输出，属验收项 1 的成功率统计范围，必要时收紧 System Prompt；②连发后线程数异常增长 → 确认 boundedElastic 桥接未丢；③review 结果与步骤 5 记录不一致 → 校验规则被本篇之后的改动漂移，回查 `validate` 方法。

→ [02-置信度与风险分级.md](02-置信度与风险分级.md)


## 变更史

- 2026-10-03：按现行规则体系整改——重排为"入口顺链"的 6 步（接口→契约+占位服务→真实现→校验→复核出口→收口），补 `★ 本步` 改动点标注、补注释密度至 ≥25%、补 §1.2 开工推演与 §1.4 三图、核对表并入"一问自查"、篇末补近因收束三件套。
