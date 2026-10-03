# S项目 05：对话机器人平台 — 01-最小 Demo：模块化单体

> **定位**：从零搭起三条助手线的**共用工程**——**模块化单体**（一个应用、一个包起步），跑通"对话 → 记忆 → 工具"最小闭环，为后续拆微服务铺路。本篇刻意不引入任何分布式组件，也**不引入任何三方组件**：工具执行器一律**直接返回示意 string/JSON**，不接数据库、不调外部 API。**本篇是全项目「学习态」的锚点：一个包 `demo.demo05`、单应用、端口 8081、单 profile `demo05`（配置档案名，与配置文件逐字一致）**（与 [00-需求分析与架构设计 §3.1] 一致）。
>
> **本篇的两条主线**：① **声明式工具**——工具用 Spring AI 2.0 官方的 `@Tool` 注解直接定义（名字/描述/入参 Schema 框架自动产出），业务代码不手摇 `ToolCallback`；**01 写下的每个工具类，04 篇工具服务化时原样搬进 toolhub 工具组，只搬家、不重写**——本篇不写任何"做到一半就要扔"的过渡代码。② **按线装配**——每条助手线 = 一份线声明 Bean（线名 + 人设 + 工具清单），平台只认装配数据：加一条线 = 加一份装配，平台代码零改动。
>
> **本篇组织 = 步骤流**：7 步，专注约 25 分钟。每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。动笔前建议先读 §1.3 的开工推演——7 个步骤里的每个类，都在那段故事里有自己的角色；再扫一眼 §1.4 的全景图，全篇接口与数据流转一次看清。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §模块化单体]、[教程 00-基础与核心/01-Spring-AI框架入门]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 00-基础与核心/03-工具调用]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 为什么最小 Demo 是"模块化单体"而不是直接拆微服务

先给答案：不是不想拆，是还拆不起——三条助手线哪些该共用、哪些该独享，此刻没人说得准，拆微服务等于把猜想浇成混凝土。先在一个包里把闭环跑通，边界跑实了再砌墙。四问先把这笔账摊开。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 三条助手线的 Agent 能力合并进**一个模块化单体**，跑通"对话 → 记忆 → 工具"最小闭环；工具用 `@Tool` 声明式定义，助手线用线声明 Bean 装配 |
| **影响了哪些模块** | 全新代码库（从三个烟囱脚本起步，无既有模块可影响） |
| **架构如何演进** | v0 三座烟囱（每线一个独立脚本、公共逻辑三份拷贝）→ v1 模块化单体（一个应用、一个 `platform` 包、三份线装配） |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是三座烟囱现状，症状很具体：新助手想接入，先抄一整套脚手架；Key 混用、零计量、工具重复、出错查无对证——三根烟囱各冒各的烟，谁也帮不上谁 |

### 1.2 演进策略：先单体合练、后拆分（ADR-001）

```mermaid
%%{init: {"flowchart": {"curve": "natural"}}}%%
flowchart LR
    GOAL["目标：三个脚本合并、闭环先跑通"] --> A["方案 A<br/>直接拆三个微服务"]
    GOAL --> B["方案 B<br/>永久单体不拆"]
    GOAL --> C["方案 C<br/>模块化单体：单包合练<br/>拆分缝留到后续篇"]
    A -->|"❌ 边界只是想象<br/>没有运行数据支撑"| NO1["拆错方向再合回来<br/>代价最大"]
    B -->|"❌ 公共逻辑永远三份<br/>账永远对不上"| NO2["三座烟囱换了个目录住"]
    C -->|"✅ 先合练出公共件<br/>02 篇起逐篇长包"| YES["ADR-001 采纳"]
    style NO1 fill:#ffebee
    style NO2 fill:#ffebee
    style YES fill:#e8f5e9
```
1. 三条助手线的边界此时只是想象——哪段 Prompt 该统一，只有代码跑起来才知道
2. 单体内的边界重构成本是一次包结构调整；微服务间的边界重构成本是数据迁移+双写+回滚预案
3. 拆分的缝不靠提前砌墙，靠**演进**：02 篇长出 `gateway` 包、03 篇长出 `controlplane` 包、04 篇长出 `toolhub` 包——每篇长一个包，每个包都是一篇要解决的痛点逼出来的

> **本篇的包组织约定**（全项目统一，见 [00-需求分析与架构设计 §3.1]）：
>
> ① **01 篇单包起步**：全部代码住 `platform` 包，包内功能目录一级平铺——`controller/`（对外 REST 薄壳）、`service/`（业务编排）、`common/config/`（装配）、`common/content/`（通信契约）、`common/utils/`（公共工具）、`tools/`（`@Tool` 工具组）。目录只在第一个类出现那步才建（零提前）。
>
> ② **类名后缀与目录呼应**：挂 `@RestController` 的类一律 `XxxController`、业务编排类一律 `XxxService`、装配类一律 `XxxConfig`、工具组类一律 `XxxTools`；跨类消费的契约 record 单独成文件（Java 硬规则：一个 `.java` 只能有一个 public 顶层类型）。
>
> ③ **02 篇起逐篇长包**：跨包**零 Java 依赖、只通 HTTP** 的规矩从 02 篇第一道包边界（`gateway`）开始生效——本篇全在同一个包里，同类直接注入，不提前演练 HTTP 自调用。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo05
> ├── ApplicationDemo05.java            # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
> └── platform/                          # 平台：对话 + 记忆 + 工具 + 三条线的装配（01 篇单包）
>     ├── controller/
>     │   ├── ChatController.java        # 步骤 2：POST /demo05/chat SSE 入口（薄壳）
>     │   └── LineController.java        # 步骤 5：GET /demo05/lines 线清单可观察出口
>     ├── service/
>     │   ├── ChatService.java           # 步骤 2：对话编排；步骤 3 挂记忆、步骤 4 挂工具、步骤 5 按线解析
>     │   └── ToolRegistryService.java   # 步骤 5：线注册表（三份线卡的唯一事实源）
>     ├── common/
>     │   ├── config/
>     │   │   ├── ChatConfig.java        # 步骤 2：ChatClient Bean；步骤 3 增 ChatMemory Bean
>     │   │   ├── TrAssistantConfig.java # 步骤 5：travel 线卡（人设 + 工具清单）
>     │   │   ├── GeAssistantConfig.java # 步骤 6：general 线卡
>     │   │   └── RdAssistantConfig.java # 步骤 6：reading 线卡
>     │   ├── content/
>     │   │   ├── ChatRequest.java       # 步骤 2：请求契约（分步生长：sessionId 步 3、enabledTools 步 5）
>     │   │   ├── AgentEvent.java        # 步骤 2：事件契约接口（一次建满）
>     │   │   ├── TokenDelta.java        # 步骤 2：增量 token 事件
>     │   │   ├── Done.java              # 步骤 2：流结束事件（当步即被消费）
>     │   │   └── AssistantLine.java     # 步骤 5：线声明契约（一次建满）
>     │   └── utils/
>     │       └── MemoryUtils.java       # 步骤 3：会话键拼装静态工具
>     ├── tools/
>     │   ├── TimeTools.java             # 步骤 4：time-query（@Tool 声明式第一课，零依赖）
>     │   ├── AttractionTools.java       # 步骤 5：attraction-search（mock JSON 返回）
>     │   ├── TodoTools.java             # 步骤 6：todo-create（mock 单号）
>     │   └── BookSearchTools.java       # 步骤 6：book-search（mock 命中串）
> ```

### 1.3 一次开工推演：三个脚本合并进一个工程（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 7 个步骤里的每个类，都能在这段推演里找到自己的角色。读完这段推演，本篇"到底是做什么的"也就清楚了：**把三个各自为战的脚本合并进一个工程，先合练。**

你的硬盘上住着三个各自为战的脚本：**旅游助手（travel）**、**通用助手（general）**、**读书助手（reading）**。它们各占一个目录，什么都要自备——调模型各揣一份 API Key，用量各记各的账（干脆没记），工具各写各的（"查景点"抄来抄去），出了错各翻各的日志。想再加一个新助手？欢迎，从复制一个旧脚本开始——Key、工具、提示词，全套再抄一遍。这就是 v0 的**三座烟囱**——三根互不相通的烟囱，各冒各的烟，谁也别想借谁的光。

v1 的做法是**先合并进一个工程，合练**。合并后的 `platform` 包是一间厂房，五个工位各司其职：

- **柜台（`ChatController`）**：全平台唯一的对话入口 `/demo05/chat`，只收单、只转发，一句业务逻辑都不沾；
- **编排台（`ChatService`）**：拿到线名就去线卡盒里抽这张线的卡——念卡上的人设、挂卡上的工具，把对话办成一条 SSE 流；
- **线卡盒（`ToolRegistryService`）**：三条线各一张卡（`AssistantLine`：线名 + 人设 + 工具清单），盒子里只有数据，没有逻辑；
- **工具墙（`tools/` 目录）**：一排 `@Tool` 工具组类，每个工具就是一个**声明出来的方法**——注解一挂，名字、描述、入参 Schema 全由框架自动装填；
- **记忆格（`ChatMemory` + `MemoryUtils`）**：按"线:会话"分格存取，travel 与 general 的同一会话号互不可见。

**核心转念有两句**。第一句：**工具是声明出来的方法，不是手摇的机器。** 直觉说，给模型配一个工具 = 实现 `ToolCallback` 接口、手写名字/描述/Schema 三件套、手写执行入口——那是框架内部的活，手写一遍，等 04 篇工具服务化时还要整批推倒换成标准形态，白抄一遍。`@Tool` 注解把这三件套压成两个参数，框架替你装填。第二句：**线是装配表上的一行数据，不是目录里的三份代码。** 新助手上线 = 交一张线卡（一个装配类），柜台、编排台、工具墙一行不改。口诀：**工具用注解声明，助手交线卡接入。**

**类比到此为止**：真实线卡是配置文件、靠人改；这里的线卡是 Bean、装配期自动入盒——重启即重新报到，手改文件没这本事。另外，此刻的厂房还是"光杆机构"：不记账（配额）、不设防（鉴权审计）、模型直连（无网关）、工具焊在本进程（无工具服务）——这些正是后续篇目的工程，篇末的痛点会逐一登场。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 共用工程 | 单应用 `demo.demo05`（步骤 1） | 三个助手同一屋檐下合练 |
| 柜台 | `ChatController`（步骤 2） | `/demo05/chat` 只收单转发 |
| 编排台 | `ChatService`（步骤 2） | 念线卡人设、挂工具、包 SSE 流 |
| 事件契约 | `AgentEvent`/`TokenDelta`/`Done`（步骤 2） | 返回给前端的事件三件套 |
| 记忆格 | `ChatMemory` + `MemoryUtils`（步骤 3） | 按"线:会话"分格存取 |
| 工具墙 | `TimeTools` 等 `@Tool` 工具组（步骤 4/5/6） | 声明出来的工具方法 |
| 线卡 | `AssistantLine` + `Tr/Ge/RdAssistantConfig`（步骤 5/6） | 一条线"是什么"的全部数据 |
| 线卡盒 | `ToolRegistryService`（步骤 5） | 线卡的唯一事实源，按线供人设与工具 |
| 模型 | DeepSeek（步骤 2 接入） | 出主意按 token 计费——v1 还没记账 |

```mermaid
%%{init: {"flowchart": {"curve": "natural"}}}%%
flowchart LR
    subgraph SHOP["platform 包：一间厂房"]
        direction TB
        GATE["柜台 ChatController<br/>/demo05/chat 只收单转发"]
        STAFF["编排台 ChatService<br/>念线卡人设、挂工具、包 SSE"]
        REG["线卡盒 ToolRegistryService<br/>三条线声明的唯一事实源"]
        WALL["工具墙 tools/<br/>TimeTools 等 @Tool 工具组"]
        MEM["记忆格 ChatMemory + MemoryUtils<br/>按 线:会话 分格"]
    end
    ALLY["模型（DeepSeek）<br/>出主意，按 token 计费"]
    U["用户"]
    U -->|"① 发话：线名+会话号+一句话"| GATE
    GATE -->|"② 转交编排台"| STAFF
    STAFF -->|"③ 抽线卡：人设+工具"| REG
    STAFF -->|"④ 记忆格按 线:会话 打开"| MEM
    STAFF -->|"⑤ 携人设与工具请教"| ALLY
    ALLY -->|"⑥ 点名要用某工具"| STAFF
    STAFF -->|"⑦ 执行工具墙上被点名的工具"| WALL
    WALL -->|"⑧ 工具结果回填，续生成"| ALLY
    STAFF -->|"⑨ SSE 逐帧回传"| U
    classDef hq fill:#e8eef7
    classDef army fill:#e9f2e4
    classDef ally fill:#f7f0e4
    class GATE,STAFF,REG,WALL,MEM hq
    class ALLY,U ally
```

这张图就是本篇的数据流旅程，也是 7 个步骤的施工图：步骤 1 立工程骨架，步骤 2 柜台与编排台开门（一句话进来、回答流出去），步骤 3 建记忆格，步骤 4 工具墙挂上第一件工具，步骤 5 线卡与线卡盒就位（travel 线成为第一条正式接入的线），步骤 6 第二、三张线卡入盒（三线齐活），步骤 7 收口自查。**本篇的任务：把这张图上的每一条线，变成你盘上跑得通的代码。**

**一问自查**：新增第四个助手接入，柜台、编排台、工具墙要改几行代码？（答"要改不少"→ 回看本节核心转念：线是装配表上的一行数据；答案在步骤 6 兑现）

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

§1.3 那张图讲的是"这间厂房里谁是谁"。这一节几组图讲的是开工前你最想先知道的几件事：**对外的接口长什么样**（图 ① 接口时序）、**数据在组件之间怎么流转、每一跳传的是什么**（图 ② 数据流转因果）、**一条 curl 从 controller 进去、一个个方法进去什么出来什么、哪些代码要你自己写**（图 ③ 全流程数据图——从接口进来、在服务内部与服务之间怎么流转、直到回到终端逐帧打印）。写到哪一步都可以回来对一眼；而**每个接口在每一步当时长什么样**，跟着 §3 的步骤走（每步开头一张，一版版长）。

**图 ① 接口时序图**——谁在什么顺序跟谁说话，每个接口的入参出参是什么：

```mermaid
sequenceDiagram
    autonumber
    actor U as 调用方
    participant C as ChatController
    participant S as ChatService
    participant R as ToolRegistryService
    participant G as ChatClient（含记忆 advisor）
    participant L as 模型 DeepSeek
    participant T as 工具类 @Tool

    Note over U,T: 阶段 ① 启动装配：三张线卡 → 只读线表（一次性）
    U->>C: 阶段 ② POST /demo05/chat（请求体四字段）
    C->>S: 四参透传
    S->>R: resolveSystemPrompt(线名)
    R-->>S: 人设字符串
    S->>R: resolveTools(线名, 点单)
    R-->>S: 工具回调清单
    S->>G: system + tools + user（带会话键）
    Note over G: 记忆 advisor 按会话键读历史 / 答完写回
    G->>L: messages + tools[].function
    L-->>G: 工具调用意图
    G->>T: 反射执行
    T-->>G: 示意 string / JSON
    G->>L: 回填 tool 消息，续生成
    L-->>G: 增量 token
    G-->>S: Flux 增量文本
    S-->>C: TokenDelta / Done
    C-->>U: SSE 帧
    U->>C: 阶段 ③ GET /demo05/lines
    C->>R: lineToolNames()
    R-->>C: 线名 → 工具清单
    C-->>U: JSON
```

三段读法：

- **阶段 ① 是装配期**，只在应用启动时发生一次：三张线卡以 `AssistantLine` Bean 的形态交出，注册表构造函数把它们收成一张只读线表——这就是"注册"在单体里的模样。
- **阶段 ② 是一次对话的全部往返**，也是本篇 7 个步骤要建的东西：HTTP 进来 → 薄壳拆包 → 编排台问注册表要人设与工具 → 记忆 advisor 挂上会话键 → 交给 `ChatClient` → 模型点名工具、框架执行、结果回填、续生成 → 逐 token 包成 SSE 帧回去。
- **阶段 ③ 是线清单查询**：注册表的内容必须有个可观察出口，否则"线卡入盒了没有"只能靠猜。

本篇对外暴露的接口只有两个 HTTP 端点，外加一个出站调用：

| # | 接口 | 方向 | 入参 | 出参 | 作用 |
|---|---|---|---|---|---|
| ① | `POST /demo05/chat` | 对外 | 请求体四字段：`assistantLine` 线名、`message` 用户话、`sessionId` 会话号、`enabledTools` 工具名数组 | SSE 事件流：`TokenDelta` 帧（`delta` 字段）逐段，末帧 `Done` 空对象 | 全平台唯一的对话入口 |
| ② | `GET /demo05/lines` | 对外 | 无 | 线名到工具名数组的映射 | 线卡盒内容的可观察出口 |
| ③ | `POST {base-url}/chat/completions` | 出站 | 消息列表 + `tools[].function`（工具名/描述/入参 Schema） | OpenAI 兼容协议的流式增量 | 向 DeepSeek 请教生成 |

还有一个不在这张表里的组件：**`ChatMemory`**。它不对外暴露端点，只在每轮对话里被记忆 advisor 按会话键读写——所以它的正确性没法"直接查"，只能通过"第二轮还记不记得"来验证（步骤 3 的两条 curl 就是这么设计的）。

**图 ② 数据流转因果图** —— 时序图答"谁跟谁说话"，这张答"**数据在服务内部与服务之间怎么流转**"。读法只两条：**一个节点就是一次调用**（服务名 · 方法名(入参) → 返回值），**一根箭头就是一次交接**（`·` 前是发出去的数据、`·` 后是回来的数据）。实线双向，唯一的跨进程两跳是 ① 与 ⑥。

图的排布也守两条规矩：**有数据来往的节点左右相邻**（箭头就是它们之间的交接单），**彼此没有数据来往的节点竖着叠成一列**（`~~~` 隐形链——最左侧的痛点列、四个工具类、两张线卡、配置文件与线卡控制器都各自竖排）——竖排不是装饰：图的宽度每涨一分，全图字号就等比缩一分，把并排的节点收进一列，字才放得大。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 340, "nodeSpacing": 12, "rankSpacing": 18}}}%%
flowchart TB
    U["调用方（curl / 前端）"]
    LLM["DeepSeek（OpenAI 兼容）<br/>POST /chat/completions(messages, tools[].function)<br/>→ 工具调用意图 / 增量 token"]

    Q1["痛点一·失忆症"]
    Q2["痛点二·工具全局唯一"]
    Q3["痛点三·人设硬编码"]
    U ~~~ Q1 ~~~ Q2 ~~~ Q3

    subgraph ZONE["平台进程：单应用 demo.demo05 · 端口 8081"]
        direction TB
        BOOT["ApplicationDemo05<br/>main(String[]) → 启动"]
        CFGY["application-demo05.yaml"]
        CREQ["ChatRequest（record）<br/>assistantLine / message / sessionId / enabledTools"]
        CEVT["AgentEvent / TokenDelta(delta) / Done"]
        AL["AssistantLine（record）<br/>lineId / systemPrompt / tools"]
        CC["ChatController<br/>chat(@RequestBody ChatRequest)<br/>→ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"]
        S["ChatService<br/>chat(assistantLine, message, sessionId, enabledTools)<br/>→ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"]
        MU["MemoryUtils<br/>getSessionKey(assistantLine, sessionId) → String"]
        CCFG["ChatConfig<br/>client(ChatClient.Builder) → ChatClient<br/>memory() → ChatMemory"]
        AD["MessageChatMemoryAdvisor<br/>builder(memory).build()<br/>（会话键 = CONVERSATION_ID）"]
        G["ChatClient<br/>prompt().system().toolCallbacks().user().stream()<br/>→ Flux⟨String⟩"]
        LC["LineController<br/>lines() → Map⟨String, List⟨String⟩⟩"]
        ACC["步骤 7 验收"]
        subgraph TOOLG["工具与线卡（@Tool 类 + 装配类）"]
            direction LR
            TT["TimeTools<br/>getCurrentTime() → String"]
            AT["AttractionTools<br/>searchAttractions(city) → String"]
            TD["TodoTools<br/>createTodo(description) → String"]
            BS["BookSearchTools<br/>searchBook(keyword) → String"]
            TR["TrAssistantConfig<br/>travelLine() → AssistantLine"]
            GE["GeAssistantConfig<br/>generalLine() → AssistantLine"]
            RD["RdAssistantConfig<br/>readingLine() → AssistantLine"]
            R["ToolRegistryService<br/>resolveSystemPrompt(lineId) → String<br/>resolveTools(lineId, enabledTools) → List⟨ToolCallback⟩<br/>lineToolNames() → Map⟨String, List⟨String⟩⟩"]
        end
    end

    NEXT["下一步：02 LLM 网关 / 03 控制面 / 04 工具服务化"]

    BOOT -. "启动：读配置" .-> CFGY
    BOOT -. "装配期：扫出线卡 Bean" .-> TR
    R -. "lineId → AssistantLine" .-> AL
    AD -.-> MU
    CCFG -. "产出" .-> G
    U <-->|"① chat 请求（HTTP）· SSE 帧"| CC
    CC <-->|"② chat(request) · Flux（SSE 帧 AgentEvent）"| S
    CC -. "反序列化进 record" .-> CREQ
    S <-->|"③ resolveSystemPrompt / resolveTools · 人设、工具回调"| R
    S <-->|"④ 会话键 · 历史消息 / 写回"| AD
    AD <-->|"读 / 写消息窗口"| CCFG
    S -. "TokenDelta / Done" .-> CEVT
    S <-->|"⑤ prompt().system().toolCallbacks().user().stream() · 增量 token"| G
    G <-->|"⑥ messages + tools[].function（HTTPS）· 工具调用意图 / 增量 token"| LLM
    G <-->|"⑦ 反射执行 @Tool 方法 · 返回值"| TT
    LC -. "lines() · 线名 / 工具名清单" .-> R
    TT -. "装配期扫描" .-> TR
    AT -. "装配期扫描" .-> TR
    TD -. "装配期扫描" .-> GE
    BS -. "装配期扫描" .-> RD
    TR -. "AssistantLine Bean 入盒" .-> R
    GE -. "AssistantLine Bean 入盒" .-> R
    RD -. "AssistantLine Bean 入盒" .-> R
    Q1 -. "逼出：按会话键分格" .-> MU
    Q2 -. "逼出：线卡声明 + 点单过滤" .-> R
    Q3 -. "逼出：人设搬进线卡" .-> AL
    ACC -. "收官" .-> NEXT

    style ZONE fill:#f7f9f4
    style TOOLG fill:#eaf4e4
    style Q1 fill:#f5e8e8
    style Q2 fill:#f5e8e8
    style Q3 fill:#f5e8e8
    style NEXT fill:#eef3fb
    CFGY ~~~ LC
    TT ~~~ AT ~~~ TD ~~~ BS
    RD ~~~ GE
```
读这张图抓四处：

- **数据怎么流（服务内部 vs 服务之间）**：绿框是进程边界，框外只有调用方与模型供应商——**① ⑥ 是仅有的两条"服务之间"通道**（HTTP 入站 / HTTPS 出站，出了框只能跑 JSON 线格式）；框内 ②③④⑤⑦ 全是 Java 对象在组件间传递。每条双向线按「去 · 回」顺序写：`·` 前是发出去的数据，`·` 后是回来的数据。
- **两处回环**：④（每轮先按会话键读历史、答完成对写回）；⑥⑦（模型点名工具 → 框架反射执行 → 产物回填进消息 → 再请教一次模型，一轮对话可连走好几轮）。
- **每个节点就是一次调用**：节点只写三样——**服务名（类名）· 方法名（入参）· `→` 返回值**（HTTP 端点写成 `方法 + 路径`）。注解参数、配置值、字段注释这些细节不占节点，节点只回答"谁被调、传什么、回什么"；要看实现细节，回到对应步骤的代码块。对着连线读，整条链路就是一次请求的调用树。
- **虚线两类**：装配期（`@Tool` 方法 → ToolCallback、三张线卡 Bean 入盒）与痛点因果（三处疼各自逼出哪个组件）——它们都是一次性产物，运行期只读不写。

**图 ③ 单次请求全流程数据图** —— 图 ① 答"谁跟谁在什么顺序说话"，图 ② 答"组件与组件怎么连"（那是一张**结构图**，含装配期与痛点因果）。这张答最实操的一件：**拿一条 curl 从 `ChatController` 进去，一个个方法走下来——每个方法进去什么、出来什么，全用同一次请求的真实值**。样例就是步骤 5 验证 ② 那条 curl（travel 线点 `attraction-search` 查北京——**有工具调用的一轮最完整**）。全图分两段：**上段装配期**（容器启动时一次性跑完，之后只读）与**下段运行期**（这条 curl 的一次完整旅程）。

**连线怎么读**：中间每一跳都是一对——**去 ⟶** 是传进去的东西，**回 ⟵** 是拿回来的东西；整条链的两端各是一根单向（curl 进、终端出）。节点方框里只放方法签名，进出都挂在线上。**谁写什么**：**✍ = 你要手写实现**（类体 / 方法体 / 配置）· **🔌 = 接线**（框架给了类与方法，你在自己代码里写一行把它接上）· **⚙ = 框架内部**（你的代码里没有对应行，是容器 / 框架替你做掉的事）。**底色与图 ① ② 同一套**：🟩 你手写的类 · 🟦 你接上的框架类 · 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部与终端 · 浅灰大框 = 装配期（启动时一次性，运行期只读）。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
        MCFG["✍ ChatConfig.memory()<br/>@Bean → ChatMemory（窗口 20 条）"]
        MTC["🔌 MethodToolCallbackProvider<br/>扫 @Tool 方法 → ToolCallback"]
        TCFG["✍ TrAssistantConfig.travelLine()<br/>@Bean → AssistantLine"]
        AL["AssistantLine（record 契约）<br/>lineId · systemPrompt · List⟨ToolCallback⟩"]
        TRSC["✍ ToolRegistryService(List⟨AssistantLine⟩)<br/>构造器收成 lines 表"]
        CCFG ~~~ MCFG ~~~ MTC ~~~ TCFG
        TCFG -. "产出的线卡" .-> AL
        AL -. "入盒" .-> TRSC
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot; -d 请求体<br/>assistantLine=travel · message=查一下北京的热门景点<br/>sessionId=s-attr · enabledTools=[attraction-search]"])

    C1["① ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 四字段）<br/>assistantLine · message<br/>· sessionId · List⟨String⟩ enabledTools"]
    C2["② ✍ ChatService<br/>chat(assistantLine, message,<br/>sessionId, enabledTools)"]

    C3["③ ✍ ToolRegistryService<br/>resolveSystemPrompt(lineId)"]
    C4["④ ✍ ToolRegistryService<br/>resolveTools(lineId, enabledTools)"]
    C5["⑤ ✍ MemoryUtils<br/>getSessionKey(assistantLine, sessionId)"]
    C6["⑥ 🔌 MessageChatMemoryAdvisor<br/>按会话键读历史 → List⟨Message⟩（首轮为空）<br/>答完回写本轮两条（同一 advisor 的第二件事）"]

    C7["⑦ 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆 + 会话键)<br/>.system(人设)<br/>.toolCallbacks(回调)<br/>.user(话)<br/>.stream()<br/>.content()"]
    LLM["⑧ ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    F["⑨ ⚙ Spring AI 工具框架<br/>MethodToolCallback：<br/>arguments JSON → 反射执行"]
    TOOL["⑩ ✍ AttractionTools<br/>searchAttractions(@ToolParam String city)<br/>（查无此城 → 抛带指引的异常回给模型）"]
    MAP["⑪ ✍ 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent.builder()<br/>　　　　　.data(event).build())"]
    EVT["AgentEvent（接口）<br/>TokenDelta(String delta) · Done()"]
    WWW["⑫ ⚙ WebFlux<br/>按 ServerSentEvent 类型<br/>自动写 text/event-stream"]

    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;故宫#quot;#125; ← 逐段显示<br/>data:#123;#125;　　← 末行空对象收尾"])

    C5 ~~~ C6 ~~~ C7
    TRSC ~~~ CUR
    TRSC -. "装配产出的 Bean 由构造器注入" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本，四对键值）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 四个实参：travel / 查一下北京的热门景点<br/>　　　　/ s-attr / [attraction-search]<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = travel<br/>回 ⟵「你是一个旅游助手，根据用户提供的信息，<br/>　　　给用户提供解答。」"| C3
    C2 <-->|"去 ⟶ lineId = travel · 点单 [attraction-search]<br/>回 ⟵ List⟨ToolCallback⟩（1 个：attraction-search）"| C4
    C2 <-->|"去 ⟶ travel + s-attr<br/>回 ⟵「travel:s-attr」"| C5
    C2 <-->|"去 ⟶ 会话键「travel:s-attr」<br/>回 ⟵ List⟨Message⟩（首轮为空）"| C6
    C2 <-->|"去 ⟶ 人设 String + 1 个 ToolCallback<br/>　　　+「travel:s-attr」+ 历史消息<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ 请求体（JSON 文本：<br/>　　　model · messages · tools · stream）<br/>回 ⟵ SSE chunk（JSON 文本，delta 逐块）"| LLM
    LLM <-->|"去 ⟶ tool_calls（JSON 文本：attraction-search，<br/>　　　arguments 里 city=北京）<br/>回 ⟵ 回填 tool 消息后再出一轮，直到不再点名工具"| F
    F <-->|"去 ⟶ arguments 解析后 city = 北京<br/>回 ⟵ 景点行数组的 JSON 字符串"| TOOL
    C7 <-->|"去 ⟶ 链式继续（拿 Flux⟨String⟩）<br/>回 ⟵ 事件流"| MAP
    MAP -. "new TokenDelta / new Done" .-> EVT
    MAP <-->|"去 ⟶ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩<br/>回 ⟵ 一帧帧写回"| WWW
    WWW -->|"去 ⟶ SSE 帧（文本：data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style MCFG fill:#ffffff
    style MTC fill:#ffffff
    style TCFG fill:#ffffff
    style TRSC fill:#ffffff
    style AL fill:#f3eefa
    style REQ fill:#f3eefa
    style EVT fill:#f3eefa
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style C3 fill:#f7f9f4
    style C4 fill:#f7f9f4
    style C5 fill:#f7f9f4
    style TOOL fill:#f7f9f4
    style MAP fill:#f7f9f4
    style C6 fill:#eef3fb
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style F fill:#f0f0f0
    style WWW fill:#f0f0f0
```

顺着线从上往下读一遍，就是这条 curl 的完整旅程：

- **入口**：`ChatController.chat(@RequestBody ChatRequest)` 收到的是**一段 JSON 文本**，Jackson 按 record 字段名把它变成 `ChatRequest` 对象；它交回 `ChatService` 的那次调用带去**四个实参**（travel / 查一下北京的热门景点 / s-attr / [attraction-search]），拿回来的是 `Flux⟨ServerSentEvent⟨AgentEvent⟩⟩`——此刻只是"声明"，**HTTP 请求还没真正发出去**（Netty 订阅了才开始跑）。
- **编排台那四次查表**：`ChatService.chat` 依次问 `resolveSystemPrompt` 要人设（进 `travel`，回那句人设台词）、问 `resolveTools` 要工具回调（进线名 + 点单，回 1 个 `ToolCallback`）、问 `getSessionKey` 要会话键（进 `travel` + `s-attr`，回 `travel:s-attr`）、由 `MessageChatMemoryAdvisor` 按会话键读历史（进会话键，回首轮为空的 `List⟨Message⟩`）——四件东西凑齐才交给 `ChatClient`。
- **模型那一趟是唯一"绕路"**：`ChatClient` 出站带去请求体（JSON 文本），拿回 SSE chunk；中间模型回 `tool_calls`，框架反序列化 `arguments` 反射进 `AttractionTools.searchAttractions(city)`——进 `北京`、回景点行数组的 JSON 字符串，包成 tool 消息再出站一次，模型才接着生成。这一圈可以走好几轮。
- **回程三步**：`.map(TokenDelta::new)` 把字符串变成事件对象、`.concatWithValues(new Done())` 补流结束标记、`.map(...ServerSentEvent...)` 包成 SSE 帧；WebFlux 按 `ServerSentEvent` 类型自动写成 `text/event-stream`，终端逐帧打印，末行一个空对象收尾。
- **进出是成对的**：整条链一次大进出（curl 进 → 终端出），模型那一趟一次小进出（请求体出 → chunk 回），**每一个方法也各有自己的"进什么、出什么"**——这正是这张图与图 ① 的区别：图 ① 答"谁先谁后说话"，这张把每一手的**具体值**摊开。

**图 ③ 之外的落地物**：pom 依赖见 §2，包结构与"一个 public 类型一个文件"见步骤 1；general / reading 两条线的线卡与工具类（步骤 6）与 travel 线**完全同形**，图 ③ 只画 travel 这一次请求。要看**每个类在每一步怎么写出来**，往下走 §3 各步骤的代码块。
**接口的细节图不放在这里，跟着步骤走** —— 从 §3 步骤 2 起，**每一步的开头都会给出这个接口在当时那一步的完整数据流转图**：图随步骤一版一版长出来（本步把上一版**整份拷贝**过来，加上本步的逻辑），**橙色块 = 本步新增或改动的部分**，上一步的橙色在下一步会被撤掉——所以你任何时候回看某一步的图，橙色都只表示"这一步动了什么"。**这五张生长帧**（外加步骤 5 那张 `GET /lines` 的独立新图）**口径一致**——节点 = 一次调用，连线 = 这一跳交出去的数据此刻长什么样；它们是一张图从最简长到最全的五帧。开工前先看上面三张全景图就够了。

**一问自查**：① 一次对话里 `ToolRegistryService` 被问了两次，分别问什么？② 装配期一共立起几个组件，各自被运行期哪个节点消费？③ 顺着图 ③ 数一遍，从终端那行 JSON 到终端那行打印，数据一共换了几次形状？


## 2. 动手前：工程基线确认（2 分钟）

你已有单工程仓库（pom 由 spring-boot-starter-parent 4.1.0 管理）。确认 `pom.xml` 中有：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-openai</artifactId>
</dependency>
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
</dependency>
```

以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0（没有就补上）。

**一问自查**：为什么依赖清单之外还要单独确认 `spring-ai-bom`？（提示：BOM 管版本、不引包——没有它，`spring-ai-starter-model-openai` 拿不到 2.0.0 的版本裁决）

---

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**步骤进度 · 步骤 1/7**：开工先搭骨架。工程此刻还只是一片空地——先立启动类（营门）、挂 profile（`demo05`）、定端口（8081）。

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo05.yaml`——**profile 名必须与配置文件名一致**，否则配置整份不生效（本项目曾踩过的真实缺陷）。Spring 对这种不一致不报错也不警告，只是安安静静用默认值，让你对着 8080 端口怀疑人生。启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]
  profiles:
    active: demo05
```

`src/main/resources/application-demo05.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo05
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo05/ApplicationDemo05.java`：

```java
package demo.demo05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo05 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo05.class, args);
    }
}
```

**考考它的启动能力**：应用能起来吗？看到 8081 = profile 与端口都生效。

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo05 in 2.3 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo05` 与文件名 `application-demo05.yaml` 是否逐字一致。

---
### 步骤 2：平台对话闭环（HTTP → ChatService → SSE 流）

**步骤进度 · 步骤 2/7**：骨架立好，先办平台上最要紧的事——柜台开门接客，编排台开始理事。发进来的第一句话，能拿到一帧一帧流出的回答（SSE）。

本步的接口图 —— `POST /demo05/chat`（v1 · 刚建成）

接口建成先看清它"天生长什么样"。这张图是最简一帧（后面每走一步就往它身上添东西，到步骤 6 长成完整轨迹）：数据从终端那行 JSON 出发，经反序列化、组装、人设、模型、事件包装，回到终端逐行打印——**此刻还没有记忆、没有工具、没有线卡盒**，图上也就没有它们（零提前，图也一样）。

**图例**：🟩 你手写的类（✍）· 🟦 你接上的框架类（🔌）· 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部（⚙）· 浅灰大框 = 装配期（启动时一次性，运行期只读）。这一帧是接口**刚建成**——整张图都是本步的产物，所以不标橙；橙色从下一版起才用来对比「这一步动了什么」。



```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot; -d 请求体<br/>assistantLine=travel · message=用一句话介绍你自己"])

    C1["1 ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 两字段）<br/>assistantLine · message"]
    C2["2 ✍ ChatService<br/>chat(assistantLine, message)"]
    PR["3 ✍ ChatService<br/>resolveServicePrompt(assistantLine)<br/>私有方法：switch 硬编码人设"]
    C7["4 🔌 ChatClient<br/>.prompt()<br/>.system(人设)<br/>.user(话)<br/>.stream()<br/>.content()"]
    LLM["5 ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    MAP["6 ✍ 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent.builder()<br/>　　　　　.data(event).build())"]
    EVT["AgentEvent（接口）<br/>TokenDelta(String delta) · Done()"]
    WWW["7 ⚙ WebFlux<br/>按 ServerSentEvent 类型<br/>自动写 text/event-stream"]
    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;…一段文本#quot;#125; ← 逐段显示<br/>data:#123;#125;　　← 末行空对象收尾"])

    CCFG ~~~ CUR
    CCFG -. "Bean 注入运行期" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 两个实参：travel / 用一句话介绍你自己<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = travel<br/>回 ⟵ 「你是一个旅游助手，根据用户提供的信息，<br/>　　　给用户提供解答。」"| PR
    C2 <-->|"去 ⟶ 人设 String<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ 请求体（JSON 文本：<br/>　　　model · messages · stream）<br/>回 ⟵ SSE chunk（JSON 文本，delta 逐块）"| LLM
    C7 <-->|"去 ⟶ 链式继续（拿 Flux⟨String⟩）<br/>回 ⟵ 事件流"| MAP
    MAP -. "new TokenDelta / new Done" .-> EVT
    MAP <-->|"去 ⟶ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩<br/>回 ⟵ 一帧帧写回"| WWW
    WWW -->|"去 ⟶ SSE 帧（文本：data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style C1 fill:#f7f9f4
    style REQ fill:#f3eefa
    style C2 fill:#f7f9f4
    style PR fill:#f7f9f4
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style MAP fill:#f7f9f4
    style EVT fill:#f3eefa
    style WWW fill:#f0f0f0
```

读三处：**数据换了几次形状**（JSON 文本 → `ChatRequest` 两字段 → 两个 String → 人设 String → `messages` → SSE chunk → `TokenDelta` → SSE 帧）；**谁写什么**（✍ 的五个站是你手写的类，🔌 的 `ChatClient` 是框架给的、你写一行接上，⚙ 的两个站你的代码里没有对应行）；**此刻的短板**（`resolveServicePrompt` 是 switch 硬编码——步骤 5 会把它整段删掉）。

---

**为什么**：平台是**统一对话入口**——`/demo05/chat`，请求体自带 `assistantLine`，一个端点服务所有线。四个角色各进各的目录：`ChatController` 是柜台薄壳（只拆包转发，放 `controller/`）；`ChatService` 是编排台，持有全部对话业务（放 `service/`）；`ChatClient` Bean 在 `ChatConfig` 集中装配（放 `common/config/`——构建成本一次付清，所有对话复用同一份模型参数）；返回给前端的事件契约三件套 `AgentEvent`/`TokenDelta`/`Done` 放 `common/content/`（跨类消费的契约集中地）。

**契约形态先讲清（本篇只此一次，后面照此办理）**：`ChatRequest` 请求契约**分步生长**——每步只加当步有消费者的字段；事件契约**一次建满**——`TokenDelta` 与 `Done` 当步就都有消费者，一次写齐。每个契约类型一个文件（Java 硬规则：一个 `.java` 只能有一个 public 顶层类型，且文件名与类型逐字同名；把多个 public record 塞一个文件编译不过，降成包私有又跨类不可见——这是初学者最常见的"莫名编译错"）。

**契约生长图（先看一眼再动笔）**——`ChatRequest` 会长两次，`AssistantLine`（步骤 5 登场）则一次建满，两种节奏放一张图里对照：

```mermaid
%%{init: {"flowchart": {"curve": "natural"}}}%%
flowchart LR
    subgraph REQ["ChatRequest 请求契约：分步生长"]
        direction LR
        R2["步骤 2<br/>assistantLine + message"] -->|"步骤 3：sessionId<br/>（记忆按会话存取）"| R3["步骤 3"]
        R3 -->|"步骤 5：enabledTools<br/>（工具点单栏）"| R4["步骤 5 终态"]
    end
    subgraph LINE["AssistantLine 线契约：一次建满"]
        direction LR
        L5["步骤 5 登场即三字段：<br/>lineId + systemPrompt + tools<br/>（当步全部有消费者）"]
    end
    style REQ fill:#e8eef7
    style LINE fill:#e9f2e4
```

每长一个字段，都是因为**当步有了一个真实的消费者**（图上箭头注明是谁）。你在步骤 2 就把 sessionId 抄进去，编译不报错，但你答不出"它此刻被谁消费"——这就是提前，本项目第一个要戒掉的毛病。

照人写代码的顺序：先把入口端点立起来（`ChatController`），再顺着调用链把缺的东西一件件补上。此刻它引用的 `ChatService` 还不存在——红着，正常。

`demo/demo05/platform/controller/ChatController.java`：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.ChatRequest;
import demo.demo05.platform.service.ChatService;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo05")   // 平台所有端点统一 /demo05 前缀，能力名再分一段
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    // 返回 Flux<ServerSentEvent>：WebFlux 认得 SSE 元素类型，自动按 text/event-stream 流式写回，
    // 不攒完整响应——首 token 延迟 = 模型首 token 延迟，不是"全部生成完才回"
    @PostMapping("/chat")
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
        // 薄壳纪律：只做字段拆包转发，业务全在 ChatService
        return chat.chat(request.assistantLine(), request.message());
    }
}
```

请求契约 `ChatRequest`——此刻只有被当步消费的两个字段：

`demo/demo05/platform/common/content/ChatRequest.java`：

```java
package demo.demo05.platform.common.content;

/**
 * 对话请求契约：JSON 请求体按字段名自动反序列化进 record（Jackson 对 record 免注解映射）。
 * 分步生长：sessionId 步骤 3（记忆）、enabledTools 步骤 5（工具点单）才补入——
 * 提前写了也没有消费者，只会让读者犯嘀咕。
 */
public record ChatRequest(String assistantLine, String message) {
}
```

**顺着调用链下一格：编排台**。

`demo/demo05/platform/service/ChatService.java`（单实现直接写类，不建接口）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.Done;
import demo.demo05.platform.common.content.TokenDelta;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message) {
        String system = resolveServicePrompt(assistantLine);
        // 整条链是声明式的：方法返回时 HTTP 请求还没发出，Netty 订阅（收到 SSE 连接）后才逐段执行
        return client.prompt()
                .system(system)
                .user(message)
                .stream()
                .content()                       // Flux<String> 增量 token
                // 类型见证 .<AgentEvent>map 必须写：map(TokenDelta::new) 推断不出目标类型，编译器报歧义
                .<AgentEvent>map(TokenDelta::new)
                // Done 追加在流末尾：前端收到 data:{} 才知道这轮回答完了（连接关闭只是兜底信号）
                .concatWithValues(new Done())
                // 每个事件包一层 SSE 帧（data: 行）；不包则前端 EventSource 解析不了
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }

    private String resolveServicePrompt(String assistantLine) {
        // v1 临时形态：提示词硬编码在 switch 里——它能跑，但改文案要改平台代码；
        // 步骤 5 线卡盒收口时本方法整体删除，改提示词回归改装配数据
        return switch (assistantLine) {
            case "travel" -> "你是一个旅游助手，根据用户提供的信息，给用户提供解答。";
            default -> "你是一个通用助手。";
        };
    }
}
```

service 的返回类型指向三份还不存在的事件契约——被编译器推着，建它们。**事件契约一次建满**：`TokenDelta` 与 `Done` 当步就都有消费者（一个装 token、一个标流结束），三份契约三个文件：

`demo/demo05/platform/common/content/AgentEvent.java`：

```java
package demo.demo05.platform.common.content;

/**
 * Agent 事件契约接口：所有返回给前端的事件都实现它。
 * 当下是普通接口；等前端需要"按 type 字段分发"时再升级 sealed + 类型标记——
 * 契约跟着消费方长，不预支框架特性。
 */
public interface AgentEvent {
}
```

`demo/demo05/platform/common/content/TokenDelta.java`：

```java
package demo.demo05.platform.common.content;

/**
 * 增量 token 事件：SSE 流的主载体，一个 delta 是模型吐出的一小段文本。
 * 序列化后是 {"delta":"..."}——字段名即 record 组件名。
 */
public record TokenDelta(String delta) implements AgentEvent {
}
```

`demo/demo05/platform/common/content/Done.java`：

```java
package demo.demo05.platform.common.content;

/**
 * 流结束标记事件：序列化后是 data:{} 空对象——
 * 前端靠它判断"这轮回答完了"，不用靠连接关闭猜（连接关闭也可能是网络断）。
 */
public record Done() implements AgentEvent {
}
```

**最后一块：编排台要的 `ChatClient` Bean**，还没有装配来源——补上装配。

`demo/demo05/platform/common/config/ChatConfig.java`：

```java
package demo.demo05.platform.common.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    @Bean
    public ChatClient client(ChatClient.Builder builder) {
        // Builder 是 Boot 自动装配的（读了 spring.ai.openai.* 配置）；build() 内部较重，
        // 放 Bean 只构建一次——比每次请求 new 快，也保证所有对话用同一份模型参数
        return builder.build();
    }
}
```

**考考柜台与编排台**：发给 travel 线第一句话，回答能一帧一帧流回来吗？

**✅ 立即验证**：

```bash
curl -N -X POST "http://localhost:8081/demo05/chat" \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"用一句话介绍你自己"}'
```

预期输出（SSE 流，delta 内容因模型而异；最后一帧 `data:{}` 就是 Done 事件）：

```
data:{"delta":"我是"}
data:{"delta":"旅游"}
data:{"delta":"助手。"}
data:{}
```

失败排查：404 → Controller 没被扫到（启动类是否在包根）；401/模型错误 → `DEEPSEEK_API_KEY` 未 export；流里没有最后的 `data:{}` → `Done` 没接上（`concatWithValues(new Done())` 漏了）。

---
### 步骤 3：会话记忆（连问两轮记得上一句）

**步骤进度 · 步骤 3/7**：平台能接客了，但编排患了失忆症——每轮对话都是初见。给平台建会话记忆，且记忆按助手线分格（`travel:s1` 与 `general:s1` 互不可见）。

本步的接口图 —— `POST /demo05/chat`（v2 · 接上记忆）

上一版**整份拷贝**过来，只留本步的橙色块——本步架上**会话记忆**（第二个生长帧）：请求体多了 `sessionId`、`ChatService` 签名多一参，`MemoryUtils` 与 `MessageChatMemoryAdvisor` 首次登场，答案流完后多一个回写动作。

**图例**：🟩 你手写的类（✍）· 🟦 你接上的框架类（🔌）· 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部（⚙）· 浅灰大框 = 装配期（启动时一次性，运行期只读）· 🟧 **橙色块 = 本步新增或改动的那一整块**（框不带标题，含义就看这一句）。往下读代码时，这张图会被**整份拷贝**到下一步继续生长——上一步的橙色在下一步撤掉，橙色只在「本步」生效。



```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
        subgraph ORG[" "]
            direction TB
            MCFG["✍ ChatConfig.memory()<br/>@Bean → ChatMemory（窗口 20 条）"]
        end
        CCFG ~~~ MCFG
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot; -d 请求体<br/>assistantLine=travel · message=记住数字 42<br/>sessionId=s-mem"])

    C1["1 ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 三字段）<br/>assistantLine · message · sessionId"]
    C2["2 ✍ ChatService<br/>chat(assistantLine, message,<br/>sessionId)"]
    PR["3 ✍ ChatService<br/>resolveServicePrompt(assistantLine)<br/>私有方法：switch 硬编码人设"]
    subgraph ORG3[" "]
        direction TB
        MU["4 ✍ MemoryUtils<br/>getSessionKey(assistantLine, sessionId)"]
        AD["5 🔌 MessageChatMemoryAdvisor<br/>按会话键读历史 → List⟨Message⟩（首轮为空）<br/>答完回写本轮两条（同一 advisor 的第二件事）"]
    end
    C7["6 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆 + 会话键)<br/>.system(人设)<br/>.user(话)<br/>.stream()<br/>.content()"]
    LLM["7 ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    MAP["8 ✍ 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent.builder()<br/>　　　　　.data(event).build())"]
    EVT["AgentEvent（接口）<br/>TokenDelta(String delta) · Done()"]
    WWW["9 ⚙ WebFlux<br/>按 ServerSentEvent 类型<br/>自动写 text/event-stream"]
    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;…一段文本#quot;#125; ← 逐段显示<br/>data:#123;#125;　　← 末行空对象收尾"])

    MU ~~~ AD ~~~ C7
    CCFG ~~~ CUR
    CCFG -. "Bean 注入运行期" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 三个实参：travel / 记住数字 42 / s-mem<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = travel<br/>回 ⟵ 「你是一个旅游助手，根据用户提供的信息，<br/>　　　给用户提供解答。」"| PR
    C2 <-->|"去 ⟶ travel + s-mem<br/>回 ⟵「travel:s-mem」"| MU
    C2 <-->|"去 ⟶ 会话键「travel:s-mem」<br/>回 ⟵ List⟨Message⟩（首轮为空）"| AD
    C2 <-->|"去 ⟶ 人设 String +「travel:s-mem」+ 历史消息<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ 请求体（JSON 文本：<br/>　　　model · messages · stream）<br/>回 ⟵ SSE chunk（JSON 文本，delta 逐块）"| LLM
    C7 <-->|"去 ⟶ 链式继续（拿 Flux⟨String⟩）<br/>回 ⟵ 事件流"| MAP
    MAP -. "new TokenDelta / new Done" .-> EVT
    MAP <-->|"去 ⟶ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩<br/>回 ⟵ 一帧帧写回"| WWW
    WWW -->|"去 ⟶ SSE 帧（文本：data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style MCFG fill:#ffd9a8
    style ORG fill:#ffd9a8
    style C1 fill:#f7f9f4
    style REQ fill:#f3eefa
    style C2 fill:#f7f9f4
    style PR fill:#f7f9f4
    style MU fill:#ffd9a8
    style AD fill:#ffd9a8
    style ORG3 fill:#ffd9a8
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style MAP fill:#f7f9f4
    style EVT fill:#f3eefa
    style WWW fill:#f0f0f0
```

对比上一版看两件事：**数据链上多出一条支路**（`travel + s-mem` → `「travel:s-mem」` → 读历史 → 并进 `prompt`），**多出一个回环**（流结束后 `memory.add` 写回同一格）。橙色块落在两处：装配区那个 `@Bean`（记忆本），运行期那一簇（算会话键的 `MemoryUtils` + 按键读写的 advisor）。契约加字段、编排改签名这两类改动散在原有节点里，不另开橙块——「橙色 = 本步新增/改动的那一整块」指的是成簇的新东西。

---

```mermaid
%%{init: {"flowchart": {"curve": "natural"}}}%%
flowchart LR
    subgraph MEM["ChatMemory（按会话键分格存取）"]
        direction LR
        G1["格子 travel:s1<br/>『记住 42』"]
        G2["格子 general:s1<br/>（另一格，互不可见）"]
    end
    Q1["travel 线追问<br/>刚才的数字？"] -->|"键 travel:s1 命中"| G1
    Q2["general 线同 sessionId 追问"] -->|"键 general:s1"| G2
    G1 --> A1["答出 42"]
    G2 --> A2["答不出——格与格不通"]
    style A1 fill:#e8f5e9
    style A2 fill:#fff3e0
```

**为什么**：没有记忆，每轮对话都是失忆重启。Spring AI 2.0.0 的会话记忆三件套：`ChatMemory`（内存仓库 + 消息窗口，Bean 装配进 `ChatConfig`——装配集中一处，跟工程习惯）；`MemoryUtils`（把"助手线命名空间"藏进会话键——`travel:s1` 与 `general:s1` 互不可见，这是未来 v6 隔离的雏形；键拼装是纯静态逻辑，静态工具类比组件更直白，放 `common/utils/`）；ChatClient 的 advisor 挂接（**必须显式挂 `MessageChatMemoryAdvisor`**——2.0.0 的自动配置只装配 `ChatMemory` Bean、不会自动挂 advisor（javap 实证）；`ChatMemory.CONVERSATION_ID` 参数告诉 advisor 本轮属于哪个会话）。

这次改动的主阵地是编排台——先整类替换 `ChatService`（★ 标注逐行指给你改动点），再把它新引用的两件家具补出来。

在 `demo/demo05/platform/service/ChatService.java` **整类替换为**（新增记忆：注入 `ChatMemory` + 显式挂 `MessageChatMemoryAdvisor` + 传会话键；其余与步骤 2 一致）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.Done;
import demo.demo05.platform.common.content.TokenDelta;
import demo.demo05.platform.common.utils.MemoryUtils;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;
    // ★ 本步新增：会话记忆依赖（步骤 2 的版本只有 client 一个字段）
    private final ChatMemory memory;

    // ★ 本步修改：构造器追加第 2 参 memory（步骤 2 只有 client 一个参数）
    public ChatService(ChatClient client, ChatMemory memory) {
        this.client = client;
        this.memory = memory;
    }

    // ★ 本步修改：方法签名追加第 3 参 sessionId（步骤 2 版本只有 assistantLine 与 message）——
    // 记忆按"哪个会话"存取，本步接入记忆后 sessionId 第一次有了消费者
    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message,
                                                  String sessionId) {
        String system = resolveServicePrompt(assistantLine);
        return client.prompt()
                .advisors(advisor -> advisor
                        // ★ 本步新增：以下 advisors(...) + param(...) 块，把记忆 Advisor 挂到请求链（步骤 2 没有）
                        // ⚠ 记忆 Advisor 必须显式挂载：2.0.0 的自动配置只装配 ChatMemory Bean，
                        // 不会自动把 MessageChatMemoryAdvisor 挂到 ChatClient（javap 实证）
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        // CONVERSATION_ID 是 advisor 间约定的参数名：记忆 Advisor 按它存取历史，
                        // 不传 = 每轮都是新会话（记忆静默失效，不报错——这也是常见踩坑点）
                        .param(ChatMemory.CONVERSATION_ID,
                                MemoryUtils.getSessionKey(assistantLine, sessionId)))
                .system(system)
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(TokenDelta::new)
                .concatWithValues(new Done())
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }

    private String resolveServicePrompt(String assistantLine) {
        return switch (assistantLine) {
            case "travel" -> "你是一个旅游助手，根据用户提供的信息，给用户提供解答。";
            default -> "你是一个通用助手。";
        };
    }
}
```

编排台这头签名变了，入口契约两头都得动——只改 `ChatService` 一头，`ChatController` 那头直接编译不过（这次是编译器替你把"契约是两边的"盯住了）。先给 `ChatRequest` 加 `sessionId` 字段，再让 `chat` 方法透传：

`demo/demo05/platform/common/content/ChatRequest.java` **整文件替换为**（新增 `sessionId` 字段——本步接入记忆后它第一次有了消费者）：

```java
package demo.demo05.platform.common.content;

/**
 * 对话请求契约：JSON 请求体按字段名自动反序列化进 record。
 * ★ 本步新增：sessionId 字段（步骤 2 版本只有 assistantLine/message 两字段）——记忆按会话存取的坐标
 */
public record ChatRequest(String assistantLine, String message, String sessionId) {
}
```

`demo/demo05/platform/controller/ChatController.java` 的 `chat` 方法**整方法替换为**（透传 `request.sessionId()`）：

```java
    @PostMapping("/chat")
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
        // ★ 本步修改：原为 (assistantLine, message) 两参转发——增传 request.sessionId()
        return chat.chat(request.assistantLine(), request.message(), request.sessionId());
    }
```

编译红：`MemoryUtils` 还不存在——建它。

`demo/demo05/platform/common/utils/MemoryUtils.java`（单实现直接写类；会话键是纯函数逻辑，静态工具类比组件类更直白）：

```java
package demo.demo05.platform.common.utils;

/**
 * 会话键拼装工具：所有要会话键的地方都问它，不自己拼字符串——
 * 键格式收敛一处，将来改键格式（如加租户前缀）只动这一个类。
 */
public class MemoryUtils {

    /** 键模板："线:会话" 形态（travel:s1）——前缀拼装看似多此一举，实则是 v6 隔离的根。 */
    private static final String SESSION_KEY = "%s:%s";

    /**
     * 生成带命名空间的会话键。
     * 键不同 = 记忆不共享——隔离在数据布局层成立，不靠上层检查；
     * 同一 sessionId 换条线就是另一格记忆，这是 06 篇隔离治理的雏形。
     */
    public static String getSessionKey(String assistantLine, String sessionId) {
        return String.format(SESSION_KEY, assistantLine, sessionId);
    }
}
```

还差 `ChatMemory` Bean 的装配来源——补进 `ChatConfig`。

`demo/demo05/platform/common/config/ChatConfig.java` **整类替换为**（★ 新增 `memory()` Bean；`client()` 与步骤 2 逐字一致）：

```java
package demo.demo05.platform.common.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    @Bean
    public ChatClient client(ChatClient.Builder builder) {
        // Builder 是 Boot 自动装配的（读了 spring.ai.openai.* 配置）；构建一次、全部对话复用
        return builder.build();
    }

    // ★ 本步新增：会话记忆 Bean（步骤 2 版本没有它）
    @Bean
    public ChatMemory memory() {
        // Spring AI 2.0.0 官方仅内存仓库（Jdbc/Redis 仓库是更高版本才有，本地 jar 不存在）
        // maxMessages(20)：滑动窗口截断，防长会话把上下文撑爆（每轮全量历史会随 token 计费）
        return MessageWindowChatMemory.builder()
                .maxMessages(20)
                .build();
    }
}
```

**两件家具就位**：记忆本（`ChatMemory`，滑动窗口只留最近 20 条）与分格钥匙（`MemoryUtils`）——记忆链路到此闭环。

**考考会话记忆的记忆力**：让 travel 线记住数字 42，下一轮再问——编排台翻记忆格还翻得到吗？

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"记住数字 42","sessionId":"s-mem"}' > /dev/null
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"我刚才让你记住的数字是多少？","sessionId":"s-mem"}'
```

预期：第二轮的 delta 里出现 `42`（第一轮被记住了）。

失败排查：答不出 → `MessageChatMemoryAdvisor` 没挂（只传 param 不挂 advisor 记忆不生效）或键没带 `travel:` 前缀。隔离性补测：换 `assistantLine` 同 sessionId 再问，应答不出。

---
### 步骤 4：第一件工具——TimeTools（@Tool 声明式）

**步骤进度 · 步骤 4/7**：编排台会记事了，但模型只有一张嘴，还没有手——答不了"现在几点了"这种它根本不知道的事。给模型装上手：工具墙挂第一件工具。

本步的接口图 —— `POST /demo05/chat`（v3 · 模型长出手）

同样整份拷贝、只留本步橙色——本步给模型**装上手**（第三个生长帧）：出站请求体从 `messages` 变成 `messages + tools[].function`，模型回的不再只有正文、还可能是"点名要用某个工具"，于是链上多出一个**模型 ⇄ 工具框架 ⇄ 工具类**的小回环。

**图例**：🟩 你手写的类（✍）· 🟦 你接上的框架类（🔌）· 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部（⚙）· 浅灰大框 = 装配期（启动时一次性，运行期只读）· 🟧 **橙色块 = 本步新增或改动的那一整块**（框不带标题，含义就看这一句）。往下读代码时，这张图会被**整份拷贝**到下一步继续生长——上一步的橙色在下一步撤掉，橙色只在「本步」生效。



```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
        MCFG["✍ ChatConfig.memory()<br/>@Bean → ChatMemory（窗口 20 条）"]
        subgraph ORG[" "]
            direction TB
            MTC["🔌 MethodToolCallbackProvider<br/>扫 @Tool 方法 → ToolCallback"]
        end
        CCFG ~~~ MCFG
        MCFG ~~~ MTC
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot; -d 请求体<br/>assistantLine=general · message=现在几点了？<br/>sessionId=s-time"])

    C1["1 ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 三字段）<br/>assistantLine · message · sessionId"]
    C2["2 ✍ ChatService<br/>chat(assistantLine, message,<br/>sessionId)"]
    PR["3 ✍ ChatService<br/>resolveServicePrompt(assistantLine)<br/>私有方法：switch 硬编码人设"]
    MU["4 ✍ MemoryUtils<br/>getSessionKey(assistantLine, sessionId)"]
    AD["5 🔌 MessageChatMemoryAdvisor<br/>按会话键读历史 → List⟨Message⟩（首轮为空）<br/>答完回写本轮两条（同一 advisor 的第二件事）"]
    C7["6 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆 + 会话键)<br/>.system(人设)<br/>.toolCallbacks(TimeTools 的回调)<br/>.user(话)<br/>.stream()<br/>.content()"]
    LLM["7 ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    subgraph ORG4[" "]
        direction TB
        FW["8 ⚙ Spring AI 工具框架<br/>MethodToolCallback：<br/>arguments JSON → 反射执行"]
        TOOL["9 ✍ TimeTools<br/>getCurrentTime()<br/>零依赖，JDK 时钟自给"]
    end
    MAP["10 ✍ 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent.builder()<br/>　　　　　.data(event).build())"]
    EVT["AgentEvent（接口）<br/>TokenDelta(String delta) · Done()"]
    WWW["11 ⚙ WebFlux<br/>按 ServerSentEvent 类型<br/>自动写 text/event-stream"]
    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;…一段文本#quot;#125; ← 逐段显示<br/>data:#123;#125;　　← 末行空对象收尾"])

    MU ~~~ AD ~~~ C7
    CCFG ~~~ CUR
    CCFG -. "Bean 注入运行期" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 三个实参：general / 现在几点了？/ s-time<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = general<br/>回 ⟵ 「你是一个通用助手。」"| PR
    C2 <-->|"去 ⟶ general + s-time<br/>回 ⟵「general:s-time」"| MU
    C2 <-->|"去 ⟶ 会话键「general:s-time」<br/>回 ⟵ List⟨Message⟩（首轮为空）"| AD
    C2 <-->|"去 ⟶ 人设 String +「general:s-time」+ 历史消息<br/>　　　+ 1 个 TimeTools 回调<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ 请求体（JSON 文本：<br/>　　　model · messages+ tools[].function · stream）<br/>回 ⟵ SSE chunk（JSON 文本，delta 逐块）"| LLM
    LLM <-->|"去 ⟶ tool_calls（JSON 文本：time-query（无入参））<br/>回 ⟵ 回填 tool 消息后再出一轮，直到不再点名工具"| FW
    FW <-->|"去 ⟶ arguments （无入参）<br/>回 ⟵ 当前日期时间字符串"| TOOL
    C7 <-->|"去 ⟶ 链式继续（拿 Flux⟨String⟩）<br/>回 ⟵ 事件流"| MAP
    MAP -. "new TokenDelta / new Done" .-> EVT
    MAP <-->|"去 ⟶ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩<br/>回 ⟵ 一帧帧写回"| WWW
    WWW -->|"去 ⟶ SSE 帧（文本：data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style MCFG fill:#ffffff
    style MTC fill:#ffd9a8
    style ORG fill:#ffd9a8
    style C1 fill:#f7f9f4
    style REQ fill:#f3eefa
    style C2 fill:#f7f9f4
    style PR fill:#f7f9f4
    style MU fill:#f7f9f4
    style AD fill:#eef3fb
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style FW fill:#ffd9a8
    style TOOL fill:#ffd9a8
    style ORG4 fill:#ffd9a8
    style MAP fill:#f7f9f4
    style EVT fill:#f3eefa
    style WWW fill:#f0f0f0
```

这一步要看清的是：**工具不是被"调用"的，是被"声明"后由框架执行的**——`TimeTools` 只挂了个 `@Tool` 注解，真正把 `tool_calls` 里的参数反射进方法的是 Spring AI 的工具框架（图上 ⑧ 那个 ⚙ 站）。模型 ⇄ 工具那一圈可以在同一次请求里转好几轮，你的代码一行没加。

---

**先立本篇的工具基调（全项目从此照此办理）**：

1. **工具用 `@Tool` 注解声明，不手写 `ToolCallback`。** 为什么？`@Tool` 是 Spring AI 2.0 的官方声明式形态：注解一挂，工具名、描述、入参 Schema 全由框架在装配期自动产出（方法签名 → `MethodToolCallback`）。手写 `ToolCallback`（实现 `getToolDefinition()`/`call()`）是框架内部的活，业务层手写一遍，等 04 篇工具服务化时还要整批推倒换成 `@Tool` 形态——**做完就扔的代码一行都不写**。本篇写下的每个工具类，04 篇会**原样搬进 toolhub 工具组：只搬家，不重写**。
2. **工具执行器一律直接返回示意 string/JSON，零三方组件。** 本篇所有工具不接数据库、不调外部 API、不引任何额外服务——示意数据就地写死。工具的真实后端（数据库、检索引擎）属于生产态升级，届时才标注「需在 pom.xml 添加依赖」。学习阶段，工具的"说明书 + 执行 + 返回"全链路比"数据是真的"重要一百倍。
3. **工具名显式命名、中划线分层。** 工具名会原样作为 `tools[].function.name` 发给供应商 API，供应商普遍校验 `^[a-zA-Z0-9_-]+$`——禁止点号；不写 `name()` 时框架拿方法名当工具名（驼峰直接裸奔给模型），显式命名让工具名受控且可读。

**第一件工具选 `TimeTools` 有讲究**：它是所有框架教程的经典样例（你在项目 04 也写过同款），而且它**连示意数据都不需要**——JDK 时钟自给自足，是"零三方组件"基调的最纯样本。

`demo/demo05/platform/tools/TimeTools.java`（`tools/` 目录随第一个工具类诞生——`XxxTools` 后缀与目录名逐字呼应）：

```java
package demo.demo05.platform.tools;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import org.springframework.ai.tool.annotation.Tool;

/**
 * 时间工具组：模型没有时钟——"现在几点"它只能瞎编，除非给它一件查时间的工具。
 * @Tool 声明式：name/description 框架自动装填进 tools[].function；
 * 04 篇工具服务化时本类原样搬进 toolhub 工具组，只搬家不重写。
 */
public class TimeTools {

    /**
     * 查询当前时间。方法无入参 = 工具无参数（模型侧 Schema 是空对象）——
     * 最简工具形态：一个方法、一句描述，就是一件完整的工具。
     */
    @Tool(name = "time-query", description = "获取当前的日期与时间")
    public String getCurrentTime() {
        // 直接返回字符串给模型：工具返回值会被包装成 tool 消息回填进对话，模型据此作答
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }
}
```

工具类只是"声明"，还没接到对话链上——编排台挂接一行完成：

在 `demo/demo05/platform/service/ChatService.java` 中，`import` 区**新增一行**：

```java
// ★ 本步新增：工具墙第一件工具
import demo.demo05.platform.tools.TimeTools;
```

`chat` 方法**整方法替换为**（挂接 `.tools(...)`）：

```java
    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message,
                                                  String sessionId) {
        String system = resolveServicePrompt(assistantLine);
        return client.prompt()
                .advisors(advisor -> advisor
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID,
                                MemoryUtils.getSessionKey(assistantLine, sessionId)))
                .system(system)
                // ★ 本步新增：挂接工具（步骤 3 版本没有这一行）——
                // .tools(...) 接受任意含 @Tool 方法的对象，框架转成回调后，
                // 名字/描述/入参 Schema 作为 tools[].function 发给模型
                .tools(new TimeTools())
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(TokenDelta::new)
                .concatWithValues(new Done())
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
```

**考考模型的新手**：问一句它自己不可能知道的事——它会不会去点名 `time-query`？

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"general","message":"现在几点了？","sessionId":"s-time"}'
```

预期：delta 里报出的时间与你系统时间一致（可另开终端 `date` 对比）。模型答不出具体时间、或答"我没有时钟"→ 工具没挂上（回查 `.tools(new TimeTools())` 是否加在了 `client.prompt()` 链上）。

一次对话里工具调用的完整走法（④-⑦ 由框架在同一次请求内自动完成，你的代码只有 ①②③⑧）：

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant C as ChatService
    participant LLM as 模型
    participant F as Spring AI 工具框架
    participant T as TimeTools

    U->>C: "现在几点了？"（SSE 请求）
    C->>LLM: prompt + tools[]（time-query 的名字/描述/Schema）
    LLM-->>C: 工具调用意图：调 time-query
    C->>F: 框架接住调用意图
    F->>T: 反射执行 getCurrentTime()
    T-->>F: "2026-10-02 14:33:21"
    F-->>C: 结果包装成 tool 消息回填对话
    C->>LLM: 带工具结果续生成
    LLM-->>U: "现在是 2026-10-02 14:33。"（SSE 逐帧）
```

**一问自查**：`@Tool` 方法是怎么变成模型看得见的 `tools[].function` 的？（答不上 → 回看本步骤基调第 1 条：装配期方法签名 → `MethodToolCallback`，名字/描述/Schema 自动产出）

---
### 步骤 5：travel 线上线——线卡与线卡盒（工具多了之后，挂接要按线治理）

**步骤进度 · 步骤 5/7**：一件工具全局挂着能跑，但三条线各有各的工具集——travel 的对话不该看见 general 的待办工具。引入**线卡**（每线一份声明：线名 + 人设 + 工具清单）与**线卡盒**（注册表），工具挂接从"全局一把抓"升级为"按线供给、按单过滤"。travel 线作为第一条正式接入的线，带它自己的工具 `attraction-search` 上线。

本步的接口图 —— `POST /demo05/chat`（v4 · 改按线供给）

整份拷贝、只留本步橙色——这是本篇改动最大的一版（第四个生长帧）：**人设与工具都改问线卡盒**（③ `resolveSystemPrompt` / ④ `resolveTools`），`resolveServicePrompt` 整个方法从图上消失，两路查表结果并进 `ChatClient` 组装。

**图例**：🟩 你手写的类（✍）· 🟦 你接上的框架类（🔌）· 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部（⚙）· 浅灰大框 = 装配期（启动时一次性，运行期只读）· 🟧 **橙色块 = 本步新增或改动的那一整块**（框不带标题，含义就看这一句）。往下读代码时，这张图会被**整份拷贝**到下一步继续生长——上一步的橙色在下一步撤掉，橙色只在「本步」生效。



```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
        MCFG["✍ ChatConfig.memory()<br/>@Bean → ChatMemory（窗口 20 条）"]
        MTC["🔌 MethodToolCallbackProvider<br/>扫 @Tool 方法 → ToolCallback"]
        subgraph ORG[" "]
            direction TB
            TCFG["✍ TrAssistantConfig.travelLine()<br/>@Bean → AssistantLine"]
            AL["AssistantLine（record 契约）<br/>lineId · systemPrompt · List⟨ToolCallback⟩"]
            TRSC["✍ ToolRegistryService(List⟨AssistantLine⟩)<br/>构造器收成 lines 表"]
        end
        CCFG ~~~ MCFG
        MCFG ~~~ MTC
        MTC ~~~ TCFG
        TCFG -. "产出的线卡" .-> AL
        AL -. "入盒" .-> TRSC
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot; -d 请求体<br/>assistantLine=travel · message=查一下北京的热门景点<br/>sessionId=s-attr · enabledTools=[attraction-search]"])

    C1["1 ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 四字段）<br/>assistantLine · message<br/>· sessionId · List⟨String⟩ enabledTools"]
    C2["2 ✍ ChatService<br/>chat(assistantLine, message,<br/>sessionId, enabledTools)"]
    subgraph ORG2[" "]
        direction TB
        RS["3 ✍ ToolRegistryService<br/>resolveSystemPrompt(lineId)"]
        RT["4 ✍ ToolRegistryService<br/>resolveTools(lineId, enabledTools)"]
    end
    MU["5 ✍ MemoryUtils<br/>getSessionKey(assistantLine, sessionId)"]
    AD["6 🔌 MessageChatMemoryAdvisor<br/>按会话键读历史 → List⟨Message⟩（首轮为空）<br/>答完回写本轮两条（同一 advisor 的第二件事）"]
    C7["7 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆 + 会话键)<br/>.system(人设)<br/>.toolCallbacks(回调)<br/>.user(话)<br/>.stream()<br/>.content()"]
    LLM["8 ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    FW["9 ⚙ Spring AI 工具框架<br/>MethodToolCallback：<br/>arguments JSON → 反射执行"]
    TOOL["10 ✍ AttractionTools<br/>searchAttractions(@ToolParam String city)<br/>查无此城 → 抛带指引的异常回给模型"]
    MAP["11 ✍ 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent.builder()<br/>　　　　　.data(event).build())"]
    EVT["AgentEvent（接口）<br/>TokenDelta(String delta) · Done()"]
    WWW["12 ⚙ WebFlux<br/>按 ServerSentEvent 类型<br/>自动写 text/event-stream"]
    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;故宫#quot;#125; ← 逐段显示<br/>data:#123;#125;　　← 末行空对象收尾"])

    MU ~~~ AD ~~~ C7
    TRSC ~~~ CUR
    TRSC -. "装配产出的 Bean 由构造器注入" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 四个实参：travel / 查一下北京的热门景点 / s-attr / [attraction-search]<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = travel<br/>回 ⟵「你是一个旅游助手，根据用户提供的信息，<br/>　　　给用户提供解答。」"| RS
    C2 <-->|"去 ⟶ lineId = travel · 点单 [attraction-search]<br/>回 ⟵ List⟨ToolCallback⟩（1 个：attraction-search）"| RT
    C2 <-->|"去 ⟶ travel + s-attr<br/>回 ⟵「travel:s-attr」"| MU
    C2 <-->|"去 ⟶ 会话键「travel:s-attr」<br/>回 ⟵ List⟨Message⟩（首轮为空）"| AD
    C2 <-->|"去 ⟶ 人设 String + 1 个 ToolCallback<br/>　　　+「travel:s-attr」+ 历史消息<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ 请求体（JSON 文本：<br/>　　　model · messages+ tools[].function · stream）<br/>回 ⟵ SSE chunk（JSON 文本，delta 逐块）"| LLM
    LLM <-->|"去 ⟶ tool_calls（JSON 文本：attraction-search，<br/>　　　arguments 里 city=北京）<br/>回 ⟵ 回填 tool 消息后再出一轮，直到不再点名工具"| FW
    FW <-->|"去 ⟶ arguments 解析后 city = 北京<br/>回 ⟵ 景点行数组的 JSON 字符串"| TOOL
    C7 <-->|"去 ⟶ 链式继续（拿 Flux⟨String⟩）<br/>回 ⟵ 事件流"| MAP
    MAP -. "new TokenDelta / new Done" .-> EVT
    MAP <-->|"去 ⟶ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩<br/>回 ⟵ 一帧帧写回"| WWW
    WWW -->|"去 ⟶ SSE 帧（文本：data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style MCFG fill:#ffffff
    style MTC fill:#ffffff
    style TCFG fill:#ffd9a8
    style AL fill:#ffd9a8
    style TRSC fill:#ffd9a8
    style ORG fill:#ffd9a8
    style C1 fill:#f7f9f4
    style REQ fill:#f3eefa
    style C2 fill:#f7f9f4
    style RS fill:#ffd9a8
    style RT fill:#ffd9a8
    style ORG2 fill:#ffd9a8
    style MU fill:#f7f9f4
    style AD fill:#eef3fb
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style FW fill:#f0f0f0
    style TOOL fill:#f7f9f4
    style MAP fill:#f7f9f4
    style EVT fill:#f3eefa
    style WWW fill:#f0f0f0
```

**同一张图上看两条线的对比**：底部那条（数据面）和上一版几乎相同，变的是**控制面**——线卡与线表在装配期立起来（装配区那一竖列橙块），编排台每轮现问现取（运行期那一簇橙块）。这就是"声明即边界"：模型只看得见"本线声明 ∩ 本轮点单"的工具，未点单的工具对它**根本不存在**。

---

本步的接口图 —— `GET /demo05/lines`（新建）

同一个平台、另一种数据流：没有外部依赖、没有流式，**数据在装配期就全部备好了**，接口只负责把它翻成 JSON。注意它**不带橙色**——它是本步新建的，不是改出来的。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        TRIO["✍ Tr / Ge / RdAssistantConfig<br/>@Bean → 三张线卡"]
        AL["AssistantLine（record 契约）<br/>lineId · systemPrompt · List⟨ToolCallback⟩"]
        TRIO -. "产出的就是它" .-> AL
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N http://localhost:8081/demo05/lines<br/>无请求体（GET）"])

    S1["① ✍ LineController<br/>lines()<br/>薄壳：把注册表的视图原样透出去"]
    S2["② ✍ ToolRegistryService<br/>lineToolNames()"]
    TAB["线表字段（构造期折出，运行期只读）<br/>Map⟨lineId, AssistantLine⟩"]
    NAME["ToolCallback.getToolDefinition().name()<br/>⚙ 装配期由 MethodToolCallbackProvider<br/>从 @Tool 方法自动产出"]
    JSON["HTTP 响应体（JSON 文本）<br/>线名 → 工具名数组"]
    END(["终点 · 终端打印一行<br/>线名与工具名清单"])

    AL -. "入盒：lineId → 线卡" .-> TAB
    CUR -->|"去 ⟶ HTTP GET 请求"| S1
    S1 <-->|"去 ⟶ 无参调用<br/>回 ⟵ Map⟨线名, List⟨工具名⟩⟩"| S2
    S2 -. "读的就是它" .-> TAB
    TAB -. "逐条取 tools()" .-> NAME
    NAME -->|"回 ⟵ 工具名清单"| JSON
    JSON -->|"去 ⟶ text/json 一行"| END

    style ASM fill:#fafafa
    style TRIO fill:#ffffff
    style AL fill:#f3eefa
    style TAB fill:#f3eefa
    style NAME fill:#f0f0f0
    style JSON fill:#f3eefa
    style S1 fill:#f7f9f4
    style S2 fill:#f7f9f4
```

这条链的看点全在**数据的三个层级**：三张线卡 Bean（`@Bean` 产出）→ 线表字段（构造期折成不可变 `Map`）→ 工具名清单（运行期现取）。同一份"线的信息"在三个环节是三种形态——**线卡是声明出来的，线表是折出来的，工具名是 `ToolCallback.getToolDefinition().name()` 取出来的**。

---

**为什么**：步骤 4 的挂法有两个问题。① 人设还硬编码在 `ChatService` 的 switch 里——改 travel 的文案要改平台代码，三条线的人设塞一个 switch 也越来越长；② 工具全局唯一——travel 与 general 看到同一批工具，"跨线隔离"无从谈起。线卡把"这条线是什么"（人设 + 工具清单）压成一份装配数据；线卡盒是它的事实源：编排台按线名抽卡念人设、按线名 + 点单过滤工具——**未点单的工具对模型"不存在"，而不是"存在但被拒"**（不给她诱惑）。这套"声明即边界"就是 03 篇控制面、04 篇注册中心的种子。

travel 线的工具先行——mock 景点库，重点看**错误也要可自纠**：

`demo/demo05/platform/tools/AttractionTools.java`：

```java
package demo.demo05.platform.tools;

import java.util.List;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import tools.jackson.databind.ObjectMapper;

/**
 * travel 线工具组：attraction-search 查景点。
 * mock 基调：景点数据就地写死、零三方组件——真实景点库属生产态（届时标注需引入数据库依赖）。
 */
public class AttractionTools {

    // 工具返回实体序列化用 Jackson：禁止手拼 JSON 字符串——格式永远与代码同源
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // 示意景点库：真实实现换数据库查询；本篇只认"直接返回示意 JSON"
    private static final List<AttractionRow> ATTRACTIONS = List.of(
            new AttractionRow("北京", "故宫博物院", 4.6),
            new AttractionRow("北京", "八达岭长城", 4.5),
            new AttractionRow("西安", "秦始皇兵马俑", 4.4));

    /**
     * 查询指定城市的热门景点。
     * @ToolParam 的 description 直接进 tools[].function 参数说明——写不清模型就传错参。
     */
    @Tool(name = "attraction-search", description = "查询指定城市的热门景点，返回景点名与评分")
    public String searchAttractions(
            @ToolParam(description = "要查询的城市名，例如：北京") String city) {
        // 按城市过滤示意库
        List<AttractionRow> hits = ATTRACTIONS.stream()
                .filter(r -> r.city().equals(city))
                .toList();
        // 查无此城：抛带行动指引的异常——默认异常处理器会把这句话原样回给模型，
        // 模型能据此自我纠正（换个收录城市重问，或如实告知用户），整条 SSE 流不断
        if (hits.isEmpty()) {
            throw new IllegalArgumentException(
                    "景点库未收录城市 " + city + "，当前收录：北京、西安");
        }
        return MAPPER.writeValueAsString(hits);
    }

    /** 景点行实体：record 字段名即序列化后的 JSON 键名。 */
    public record AttractionRow(String city, String name, double rating) {
    }
}
```

错误自纠这条纪律值得单独点名：工具出错**不要 try-catch 后返回一句"操作失败"**，要抛**带行动指引的异常**——Spring AI 的默认异常处理器（`DefaultToolExecutionExceptionProcessor`）会把异常消息回给模型，模型拿着"当前收录：北京、西安"这句话就知道下一步该干什么。错误信息是写给模型看的提示词，不是写给日志的遗言。

接着是线卡契约——一次建满（三个字段登场当步就都有消费者）：

`demo/demo05/platform/common/content/AssistantLine.java`：

```java
package demo.demo05.platform.common.content;

import java.util.List;

import org.springframework.ai.tool.ToolCallback;

/**
 * 线声明契约：一条助手线"是什么"的三样数据——线名、人设、工具清单。
 * 与 ChatRequest 的分步生长不同，它一次建满：三个字段在登场当步就全部有消费者
 * （线卡盒按 lineId 索引、编排按 systemPrompt 念人设、resolve 按 tools 挂工具）。
 * 跨类消费的契约，按"一个 public 顶层类型一个文件"独立成文件。
 */
public record AssistantLine(String lineId, String systemPrompt, List<ToolCallback> tools) {
}
```

travel 线的线卡装配——这一个类就是 travel 线接入平台的**全部工作**：

`demo/demo05/platform/common/config/TrAssistantConfig.java`：

```java
package demo.demo05.platform.common.config;

import java.util.List;

import demo.demo05.platform.common.content.AssistantLine;
import demo.demo05.platform.tools.AttractionTools;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * travel 线卡装配：人设在这里改（数据），工具在这里点（@Tool 类装成回调）——平台代码零改动。
 * 加线 = 照这个形状再交一张卡，这就是"声明式接入"。
 */
@Configuration
public class TrAssistantConfig {

    /**
     * travel 线卡 Bean：线卡盒（ToolRegistryService）收集所有 AssistantLine Bean 组成全量线表。
     * MethodToolCallbackProvider 扫描 @Tool 方法生成回调数组——
     * 名字/描述/入参 Schema 全部自动产出，装配期一次生成、运行期只读。
     */
    @Bean
    public AssistantLine travelLine() {
        return new AssistantLine(
                "travel",
                "你是一个旅游助手，根据用户提供的信息，给用户提供解答。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new AttractionTools())
                        .build()
                        .getToolCallbacks()));
    }
}
```

线卡有了，还差装线卡的盒子——注册表，编排台唯一的线信息来源：

`demo/demo05/platform/service/ToolRegistryService.java`（单实现直接写类，不建接口）：

```java
package demo.demo05.platform.service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import demo.demo05.platform.common.content.AssistantLine;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

/**
 * 线卡盒（线注册表）：全部 AssistantLine Bean 的唯一事实源——编排台只问它要人设与工具。
 * Spring 注入 List<AssistantLine>：所有线 Bean 的集合——这就是"注册"在单体里的形态。
 * 04 篇工具服务化时，本类演进出注册中心语义（目录/权限/远程执行），类名与位置不变。
 */
@Service
public class ToolRegistryService {
    // 线表不可变：线 Bean 装配期全部就位，运行期只读（并发安全）
    private final Map<String, AssistantLine> lines;

    public ToolRegistryService(List<AssistantLine> lineBeans) {
        this.lines = lineBeans.stream()
                .collect(Collectors.toUnmodifiableMap(AssistantLine::lineId, Function.identity()));
    }

    /** 按线取人设：线没装配时给通用兜底——对话可用但无线特色，比报错更合理的降级。 */
    public String resolveSystemPrompt(String lineId) {
        AssistantLine line = lines.get(lineId);
        return line == null ? "你是一个通用助手。" : line.systemPrompt();
    }

    /**
     * 按线取工具，再用 enabledTools 点单过滤——两道过滤合起来才是"声明即边界"：
     * 先限定本线声明的工具，再限定请求点单的名字。
     * 调用约定：不启用工具也要传空数组 []，传 null 会在这里 NPE（curl 验证里就是这么传的）。
     */
    public List<ToolCallback> resolveTools(String lineId, List<String> enabledTools) {
        AssistantLine line = lines.get(lineId);
        if (line == null) {
            return List.of();
        }
        return line.tools().stream()
                .filter(cb -> enabledTools.contains(cb.getToolDefinition().name()))
                .toList();
    }

    /** 全部线的工具名清单：线清单端点的数据源——注册表内容接口可观察。 */
    public Map<String, List<String>> lineToolNames() {
        return lines.values().stream()
                .collect(Collectors.toMap(AssistantLine::lineId,
                        line -> line.tools().stream()
                                .map(cb -> cb.getToolDefinition().name())
                                .toList()));
    }
}
```

注册表内容不能只有编排台看得见——给运维一个可观察出口（铁律：内部状态先给接口出口再谈验证）：

`demo/demo05/platform/controller/LineController.java`：

```java
package demo.demo05.platform.controller;

import java.util.List;
import java.util.Map;

import demo.demo05.platform.service.ToolRegistryService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 线清单端点：注册表内容的可观察出口——线卡是否入盒、挂了哪些工具，查它就知道。 */
@RestController
public class LineController {

    private final ToolRegistryService registry;

    public LineController(ToolRegistryService registry) {
        this.registry = registry;
    }

    @GetMapping("/demo05/lines")
    public Map<String, List<String>> lines() {
        // 薄壳：直接透出注册表视图（线名 → 工具名清单）
        return registry.lineToolNames();
    }
}
```

最后一刀：编排台从"自己背台词 + 全局挂一件工具"切换为"问线卡盒要一切"。改动点不多，★ 标注逐行指给你。

在 `demo/demo05/platform/service/ChatService.java` **整类替换为**（人设改走注册表、工具改按线解析；其余与步骤 4 一致）：

```java
package demo.demo05.platform.service;

import java.util.List;

import demo.demo05.platform.common.content.AgentEvent;
import demo.demo05.platform.common.content.Done;
import demo.demo05.platform.common.content.TokenDelta;
import demo.demo05.platform.common.utils.MemoryUtils;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private final ChatClient client;
    private final ChatMemory memory;
    // ★ 本步新增：线卡盒（步骤 4 版本没有它）——人设与工具都改问注册表
    private final ToolRegistryService registry;

    // ★ 本步修改：构造器追加第 3 参 registry（步骤 4 版本只有 client 与 memory）
    public ChatService(ChatClient client, ChatMemory memory, ToolRegistryService registry) {
        this.client = client;
        this.memory = memory;
        this.registry = registry;
    }

    // ★ 本步修改：方法签名追加第 4 参 enabledTools（步骤 4 版本只有前三参）——工具点单栏
    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String message,
                                                  String sessionId, List<String> enabledTools) {
        return client.prompt()
                .advisors(advisor -> advisor
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID,
                                MemoryUtils.getSessionKey(assistantLine, sessionId)))
                // ★ 本步修改：原为 switch 硬编码 resolveServicePrompt(...)——人设改由线卡声明、经注册表下发；
                // 顺带删掉了整个 resolveServicePrompt 方法（台词回归 Tr/Ge/Rd 装配类的声明）
                .system(registry.resolveSystemPrompt(assistantLine))
                // ★ 本步修改：原为 .tools(new TimeTools()) 全局挂一件——改按线解析 + 点单过滤，
                // 模型只看得见"本线声明 ∩ 本轮点单"的工具（声明即边界）
                .toolCallbacks(registry.resolveTools(assistantLine, enabledTools))
                .user(message)
                .stream()
                .content()
                .<AgentEvent>map(TokenDelta::new)
                .concatWithValues(new Done())
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
}
```

编排台这头把点单栏用了起来，入口契约两头都得动：

`demo/demo05/platform/common/content/ChatRequest.java` **整文件替换为**（★ 新增 `enabledTools` 字段——本步才用到，零提前）：

```java
package demo.demo05.platform.common.content;

import java.util.List;

/**
 * 对话请求契约：JSON 请求体按字段名自动反序列化进 record。
 * ★ 本步新增：enabledTools 字段（步骤 3 版本只有 assistantLine/message/sessionId）——工具点单栏。
 * 由谁决定用哪些工具是产品决策：v1 前端显式点单；后续篇目演进为权限策略按线自动下发。
 */
public record ChatRequest(String assistantLine, String message, String sessionId,
                          List<String> enabledTools) {
}
```

`demo/demo05/platform/controller/ChatController.java` 的 `chat` 方法**整方法替换为**（透传点单栏）：

```java
    @PostMapping("/chat")
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest request) {
        // ★ 本步修改：原为三参转发——补传 request.enabledTools()（不启用工具也要传 []）
        return chat.chat(request.assistantLine(), request.message(), request.sessionId(),
                request.enabledTools());
    }
```

**考考线卡盒的供给与过滤**：travel 线点 `attraction-search` 查北京——模型能拿到示意景点吗？没点单的线来借工具——盒子会给吗？

**✅ 立即验证**：

```bash
# ① 线卡入盒了吗
curl http://localhost:8081/demo05/lines
# 预期输出：
# {"travel":["attraction-search"]}

# ② travel 线点名查北京
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"查一下北京的热门景点","sessionId":"s-attr","enabledTools":["attraction-search"]}' \
  | grep -c 故宫
# 预期输出：1（模型经工具墙拿到示意 JSON，把故宫写进了回答）

# ③ 错误自纠：问一个没收录的城市（示意库只收录国内两城）
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"查一下东京的景点","sessionId":"s-attr2","enabledTools":["attraction-search"]}'
# 预期：回答里出现"北京""西安"字样（模型拿到工具的异常消息后自我纠正，向用户如实说明收录范围）
```

失败排查：`/demo05/lines` 为空或 404 → `TrAssistantConfig` 没被扫到（启动类是否在包根、类上是否有 `@Configuration`）；`grep -c` 为 0 → `enabledTools` 漏传或与 `@Tool(name=...)` 不一致（静默过滤是设计：声明即边界）；报 NPE → 请求没传 `enabledTools`（约定：不启用工具也要传 `[]`）。

三个新角色就位后的挂接全景——线卡装配进盒，盒按"线 ∩ 点单"供给：

```mermaid
%%{init: {"flowchart": {"curve": "natural"}}}%%
flowchart LR
    subgraph CARDS["三张线卡（common/config 装配类）"]
        direction LR
        TR["TrAssistantConfig<br/>travel：查景点"]
        GE["GeAssistantConfig<br/>general：时间+待办（步骤 6）"]
        RD["RdAssistantConfig<br/>reading：书摘检索（步骤 6）"]
    end
    TOOLS["工具墙 tools/<br/>@Tool 方法 → 回调（装配期自动产出）"]
    subgraph BOX["ToolRegistryService 线卡盒"]
        FILTER["按线取卡<br/>+ 按点单过滤"]
    end
    TR -->|"AssistantLine Bean"| FILTER
    GE -->|"AssistantLine Bean（步骤 6 入盒）"| FILTER
    RD -->|"AssistantLine Bean（步骤 6 入盒）"| FILTER
    TOOLS -.->|"装配期装填"| TR
    TOOLS -.->|"装配期装填"| GE
    TOOLS -.->|"装配期装填"| RD
    FILTER -->|"travel ∩ [attraction-search]"| M["模型只看见本线点过单的工具"]
    style M fill:#e8f5e9
```

**一问自查**：travel 线的请求为什么调不到还没接入的 general 线工具？（答不上 → 回看本步骤"为什么"：线卡按线隔离，`resolveTools` 双重过滤——未声明的工具对模型不存在）

### 步骤 6：三条线齐活（general/reading 上线，平台代码零改动）

**步骤进度 · 步骤 6/7**：第二、三张线卡入盒。这一步你**只写数据**（两个工具类 + 两张线卡），平台代码一行不改——注册制的直接红利。

本步的接口图 —— `POST /demo05/chat`（v5 · 三线齐活）

**这一帧是这条组件调用链的终态**——从上一帧到这里，平台代码一行没改，动的只是装配数据（线卡一张变三张、工具一件变四件），所以调用链与每一跳传什么和上一帧**逐字一致**。

**图例**：🟩 你手写的类（✍）· 🟦 你接上的框架类（🔌）· 🟨 跨进程出去的模型供应商 · 🟪 数据契约（record / 接口）· ⬜ 框架内部（⚙）· 浅灰大框 = 装配期（启动时一次性，运行期只读）· 🟧 **橙色块 = 本步新增或改动的那一整块**（框不带标题，含义就看这一句）。这是最后一帧——从 v1 一路长到这里。



```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期 · 容器启动时一次性完成（运行期只读）"]
        direction TB
        CCFG["✍ ChatConfig.client(ChatClient.Builder)<br/>@Bean → ChatClient"]
        MCFG["✍ ChatConfig.memory()<br/>@Bean → ChatMemory（窗口 20 条）"]
        MTC["🔌 MethodToolCallbackProvider<br/>扫 @Tool 方法 → ToolCallback"]
        TCFG["✍ TrAssistantConfig.travelLine()<br/>@Bean → AssistantLine"]
        AL["AssistantLine（record 契约）<br/>lineId · systemPrompt · List⟨ToolCallback⟩"]
        TRSC["✍ ToolRegistryService(List⟨AssistantLine⟩)<br/>构造器收成 lines 表"]
        subgraph ORG[" "]
            direction TB
            GCFG["✍ GeAssistantConfig.generalLine()<br/>@Bean → AssistantLine"]
            RCFG["✍ RdAssistantConfig.readingLine()<br/>@Bean → AssistantLine"]
            TD["✍ TodoTools<br/>@Tool todo-create"]
            BS["✍ BookSearchTools<br/>@Tool book-search"]
        end
        CCFG ~~~ MCFG
        MCFG ~~~ MTC
        MTC ~~~ TCFG
        TCFG -. "产出的线卡" .-> AL
        AL -. "入盒" .-> TRSC
        GCFG ~~~ RCFG ~~~ TD ~~~ BS
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -N -X POST http://localhost:8081/demo05/chat<br/>-H #quot;Content-Type: application/json#quot; -d 请求体<br/>assistantLine=travel · message=查一下北京的热门景点<br/>sessionId=s-attr · enabledTools=[attraction-search]"])

    C1["1 ✍ ChatController<br/>chat(@RequestBody ChatRequest)<br/>薄壳：只拆包转发"]
    REQ["ChatRequest（record 契约 · 四字段）<br/>assistantLine · message<br/>· sessionId · List⟨String⟩ enabledTools"]
    C2["2 ✍ ChatService<br/>chat(assistantLine, message,<br/>sessionId, enabledTools)"]
    RS["3 ✍ ToolRegistryService<br/>resolveSystemPrompt(lineId)"]
    RT["4 ✍ ToolRegistryService<br/>resolveTools(lineId, enabledTools)"]
    MU["5 ✍ MemoryUtils<br/>getSessionKey(assistantLine, sessionId)"]
    AD["6 🔌 MessageChatMemoryAdvisor<br/>按会话键读历史 → List⟨Message⟩（首轮为空）<br/>答完回写本轮两条（同一 advisor 的第二件事）"]
    C7["7 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆 + 会话键)<br/>.system(人设)<br/>.toolCallbacks(回调)<br/>.user(话)<br/>.stream()<br/>.content()"]
    LLM["8 ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    FW["9 ⚙ Spring AI 工具框架<br/>MethodToolCallback：<br/>arguments JSON → 反射执行"]
    TOOL["10 ✍ AttractionTools<br/>searchAttractions(@ToolParam String city)<br/>查无此城 → 抛带指引的异常回给模型"]
    MAP["11 ✍ 回程三步<br/>.map(TokenDelta::new)<br/>.concatWithValues(new Done())<br/>.map(event -> ServerSentEvent.builder()<br/>　　　　　.data(event).build())"]
    EVT["AgentEvent（接口）<br/>TokenDelta(String delta) · Done()"]
    WWW["12 ⚙ WebFlux<br/>按 ServerSentEvent 类型<br/>自动写 text/event-stream"]
    END(["终点 · 终端屏幕上的样子<br/>data:#123;#quot;delta#quot;:#quot;故宫#quot;#125; ← 逐段显示<br/>data:#123;#125;　　← 末行空对象收尾"])

    MU ~~~ AD ~~~ C7
    TRSC ~~~ CUR
    TRSC -. "装配产出的 Bean 由构造器注入" .-> C2
    CUR -->|"去 ⟶ HTTP 报文（JSON 文本）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 四个实参：travel / 查一下北京的热门景点 / s-attr / [attraction-search]<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 <-->|"去 ⟶ lineId = travel<br/>回 ⟵「你是一个旅游助手，根据用户提供的信息，<br/>　　　给用户提供解答。」"| RS
    C2 <-->|"去 ⟶ lineId = travel · 点单 [attraction-search]<br/>回 ⟵ List⟨ToolCallback⟩（1 个：attraction-search）"| RT
    C2 <-->|"去 ⟶ travel + s-attr<br/>回 ⟵「travel:s-attr」"| MU
    C2 <-->|"去 ⟶ 会话键「travel:s-attr」<br/>回 ⟵ List⟨Message⟩（首轮为空）"| AD
    C2 <-->|"去 ⟶ 人设 String + 1 个 ToolCallback<br/>　　　+「travel:s-attr」+ 历史消息<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C7
    C7 <-->|"去 ⟶ 请求体（JSON 文本：<br/>　　　model · messages+ tools[].function · stream）<br/>回 ⟵ SSE chunk（JSON 文本，delta 逐块）"| LLM
    LLM <-->|"去 ⟶ tool_calls（JSON 文本：attraction-search，<br/>　　　arguments 里 city=北京）<br/>回 ⟵ 回填 tool 消息后再出一轮，直到不再点名工具"| FW
    FW <-->|"去 ⟶ arguments 解析后 city = 北京<br/>回 ⟵ 景点行数组的 JSON 字符串"| TOOL
    C7 <-->|"去 ⟶ 链式继续（拿 Flux⟨String⟩）<br/>回 ⟵ 事件流"| MAP
    MAP -. "new TokenDelta / new Done" .-> EVT
    MAP <-->|"去 ⟶ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩<br/>回 ⟵ 一帧帧写回"| WWW
    WWW -->|"去 ⟶ SSE 帧（文本：data: 行逐帧）"| END

    style ASM fill:#fafafa
    style CCFG fill:#ffffff
    style MCFG fill:#ffffff
    style MTC fill:#ffffff
    style TCFG fill:#ffffff
    style AL fill:#ffffff
    style TRSC fill:#ffffff
    style GCFG fill:#ffd9a8
    style RCFG fill:#ffd9a8
    style TD fill:#ffd9a8
    style BS fill:#ffd9a8
    style ORG fill:#ffd9a8
    style C1 fill:#f7f9f4
    style REQ fill:#f3eefa
    style C2 fill:#f7f9f4
    style RS fill:#f7f9f4
    style RT fill:#f7f9f4
    style MU fill:#f7f9f4
    style AD fill:#eef3fb
    style C7 fill:#eef3fb
    style LLM fill:#fdf6e8
    style FW fill:#f0f0f0
    style TOOL fill:#f7f9f4
    style MAP fill:#f7f9f4
    style EVT fill:#f3eefa
    style WWW fill:#f0f0f0
```

图上橙色块全落在**装配区**（两张新线卡 + 两件新工具类），平台那半边（`ChatController` / `ChatService` / `ToolRegistryService`）**一个橙块都没有**——这就是"新增一条线的成本 = 一个工具类 + 一张线卡"的图形证明。

---

**为什么**：铺第二、三条线——你应该感觉到"只是填数据"：一个工具类 + 一张线卡，柜台、编排台、线卡盒一行不改。这正是平台"能力复用、助手自治"目标的第一次兑现：**新增一条线的成本 = 一个工具类 + 一张线卡的字数**。general 线带两件工具（`time-query` 回归 + `todo-create`），顺带示范"一张线卡挂多件工具"。

`demo/demo05/platform/tools/TodoTools.java`：

```java
package demo.demo05.platform.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * general 线工具组：todo-create 创建待办。
 * mock 基调：返回拼出来的示意单号——真实待办存储属生产态，本篇零三方组件。
 */
public class TodoTools {

    @Tool(name = "todo-create", description = "创建一条待办事项并返回待办号")
    public String createTodo(
            @ToolParam(description = "待办内容，一句话描述要办的事") String description) {
        // 示意单号：同参数重复调用得到同一单号（顺带演示幂等手感），不要当真实 ID 用
        return "todo-" + Integer.toHexString(description.hashCode());
    }
}
```

`demo/demo05/platform/tools/BookSearchTools.java`：

```java
package demo.demo05.platform.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * reading 线工具组：book-search 书摘检索。
 * mock 基调：拼一句示意命中返回——真实笔记检索引擎属生产态，本篇零三方组件。
 */
public class BookSearchTools {

    @Tool(name = "book-search", description = "在个人书摘笔记中检索与关键词相关的段落")
    public String searchBook(
            @ToolParam(description = "检索关键词") String keyword) {
        // 示意命中：关键词原样拼回，让模型与用户都能看到"工具确实拿到了这个参数"
        return "命中书摘笔记：关于「" + keyword + "」的段落（示意数据）。";
    }
}
```

两张线卡——与 `TrAssistantConfig` 同构，内容全是各线自己的：

`demo/demo05/platform/common/config/GeAssistantConfig.java`：

```java
package demo.demo05.platform.common.config;

import java.util.List;

import demo.demo05.platform.common.content.AssistantLine;
import demo.demo05.platform.tools.TimeTools;
import demo.demo05.platform.tools.TodoTools;

import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * general 线卡装配：一张卡挂两件工具（time-query 回归 + todo-create）——
 * toolObjects(...) 可变参数就是"工具清单"的字面形态。
 */
@Configuration
public class GeAssistantConfig {

    @Bean
    public AssistantLine generalLine() {
        return new AssistantLine(
                "general",
                "你是一个通用助手，回答日常问题。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new TimeTools(), new TodoTools())
                        .build()
                        .getToolCallbacks()));
    }
}
```

`demo/demo05/platform/common/config/RdAssistantConfig.java`：

```java
package demo.demo05.platform.common.config;

import java.util.List;

import demo.demo05.platform.common.content.AssistantLine;
import demo.demo05.platform.tools.BookSearchTools;

import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * reading 线卡装配：与 travel/general 卡同构——共享的是平台与线卡盒，
 * 线卡之间本来就互不相干。
 */
@Configuration
public class RdAssistantConfig {

    @Bean
    public AssistantLine readingLine() {
        return new AssistantLine(
                "reading",
                "你是一个读书助手，基于个人书摘笔记回答。",
                List.of(MethodToolCallbackProvider.builder()
                        .toolObjects(new BookSearchTools())
                        .build()
                        .getToolCallbacks()));
    }
}
```

**考考合练成色**：三条线各发一句话、各点各的工具——三条线都能各自跑通吗？跨线的工具还借得动吗？

**✅ 立即验证**（重启应用——两张新线卡随启动入盒）：

```bash
# ① 全线工具清单
curl http://localhost:8081/demo05/lines
# 预期输出（键序可能不同，键值集合一致即可）：
# {"travel":["attraction-search"],"general":["time-query","todo-create"],"reading":["book-search"]}

# ② general 线：time-query 回归 + todo-create
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"general","message":"帮我建一条待办：系统闪退","sessionId":"s6-general","enabledTools":["todo-create"]}'
# 预期：出现 todo- 开头的待办号

# ③ reading 线：书摘检索
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"reading","message":"帮我找一下关于向量数据库的笔记","sessionId":"s6-reading","enabledTools":["book-search"]}'
# 预期：出现"命中书摘笔记"字样

# ④ 跨线隔离：travel 线点名 general 的工具——模型侧应看不到
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"帮我建一条待办","sessionId":"s6-x","enabledTools":["todo-create"]}'
# 预期：输出中没有 todo- 开头的待办号（模型无工具可用，只能口头说明）
```

失败排查：`/demo05/lines` 缺线 → 对应装配类没被扫到（类上 `@Configuration`、启动类在包根）；travel 侧出现了 `todo-` 待办号 → 不应发生（`resolveTools` 双重过滤失效，回查步骤 5 的过滤逻辑）；`time-query` 失效 → 检查 `GeAssistantConfig` 的 `toolObjects` 是否把 `new TimeTools()` 装进去了（步骤 5 起它不再全局挂接，只随 general 线卡供给）。

---
### 步骤 7：收口自查（全线冒烟 + 纪律清单）

**步骤进度 · 步骤 7/7**：合练收官前，做一次全量冒烟 + 纪律清单核对。

**为什么**：跑通的代码和立住纪律的代码是两回事——功能对不代表形态对。本篇立了几条纪律，收官时逐条核对一遍，违反任意一条即回改：

- [ ] `tools/` 四个类都以 `Tools` 结尾、`@Tool(name=...)` 显式命名且为中划线形态（不依赖默认方法名）
- [ ] 所有工具执行器直接返回示意 string/JSON，`tools/` 包零三方组件 import（无数据库/HTTP 客户端/消息队列）
- [ ] 查无数据时抛**带行动指引的异常**（模型可自纠），不是返回一句"操作失败"
- [ ] 契约一个类型一个文件（`common/content/` 五个文件逐字同名）；无手写 JSON 字符串（返回值全部经 Jackson 序列化）
- [ ] 线卡之间零 import；平台类（controller/service）不出现任何一条线的人设台词（台词全在装配类）
- [ ] 跨类消费的契约（`AssistantLine`/`ChatRequest`/`AgentEvent` 三件套）都是 public 顶层类型独立文件

① **启动即全量冒烟**：重启应用，下面的命令序列就是收官验收的接口证明：

```bash
curl http://localhost:8081/demo05/lines
# 预期输出：三条线各自的工具清单（见步骤 6 预期）

for line in travel general reading; do
  curl -s -o /dev/null -w "%{http_code} " -X POST "http://localhost:8081/demo05/chat" \
    -H "Content-Type: application/json" \
    -d "{\"assistantLine\":\"$line\",\"message\":\"hi\",\"sessionId\":\"smoke\",\"enabledTools\":[]}"
done; echo
# 预期输出：200 200 200
```

**考考自查的巡查结论**：三条线各喊一声"到"——全线上点名能全 200 吗？

**✅ 立即验证**：上面的冒烟命令即本步验证（三线全 200 + 清单逐条核对）。

失败排查：冒烟 500 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 2/5 的装配）；`/demo05/lines` 缺线 → 对应装配类没被扫到（回查步骤 6）。

**一问自查**：为什么工具的错误要"抛带行动指引的异常"而不是 catch 后返回"操作失败"？（答不上 → 回看步骤 5：默认异常处理器把异常消息回给模型，模型拿行动指引自我纠正；"操作失败"模型只能干瞪眼）

---

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 三条助手线可用 | `/demo05/chat` 以 travel/general/reading 各连发 3 轮全部 SSE 正常（步骤 6/7 验证） |
| 2 | 记忆与隔离 | 同 sessionId 二轮追问记得；`travel:` 与 `general:` 键互不可见（步骤 3） |
| 3 | 工具与声明即边界 | `/demo05/lines` 三线清单正确；未点单工具 0 次进模型侧；跨线工具不可见（步骤 5/6） |
| 4 | 工具错误可自纠 | `attraction-search` 查未收录城市，模型据异常消息如实说明收录范围（步骤 5） |
| 5 | mock 纪律 | `tools/` 四类零三方组件 import；返回全部为示意 string/JSON（步骤 7 清单） |
| 6 | 声明式接入红利 | 新增一条线 = 一个工具类 + 一张线卡，平台零改（步骤 6 实证） |
| 7 | 部署形态 | 单 jar 单进程、8081、两段式配置（步骤 1） |

## 5. v1 的痛点（演进的真实驱动力）

工程合练成功，但夜幕降临，账单和日志开始报警——五个症状逐一浮现（每一条都是后续篇目的需求来源）：

1. **账单对不上账（成本黑箱）**：三条助手线共用进程，模型每答一句都按 token 计费，LLM 调用却无计量——月底账单来了，"三个助手各花了多少"，没人答得上来
2. **Key 满天飞（密钥散乱）**：供应商 Key 直连业务进程，写死在配置里——哪天贴错一次截图、commit 错一次，就是事故
3. **模型想换换不动（供应商锁定）**：模型参数写死，换一家供应商要挨个改业务代码
4. **一条线打喷嚏全线感冒（无故障域）**：一个线的大查询拖累全部
5. **工具和线卡都焊在代码里（改一句发一版）**：工具是本进程的 Java 对象，别的进程/别的语言用不上；线卡（人设、工具清单）是编译期 Bean，改一句提示词要重新构建发版——工具该独立成服务（04 篇工具服务化），线卡该搬到可热更的控制面（03 篇）

→ 这五条症状全部指向同一个药方：**LLM 调用收口到网关 + 治理搬进控制面 + 工具服务化**。[02-LLM网关独立.md](02-LLM网关独立.md)

---

## 6. 合上书之前

**金句收束**：工具用注解声明，助手交线卡接入——写下的每个工具类，将来只搬家、不重写。

**合上书自测**（答不出的，括号里有回看锚点）：

1. `@Tool` 方法是怎么变成模型看得见的 `tools[].function` 的？（装配期方法签名 → 回调，名字/描述/Schema 自动产出——回看步骤 4 基调）
2. travel 线的对话为什么调不到 general 的 `todo-create`？这个"看不见"是哪段逻辑实现的？（声明即边界：线卡按线隔离 + `resolveTools` 双重过滤——回看步骤 5/6）
3. 新增第四条助手线，平台与线卡盒要改几行？（零行——一个工具类 + 一张线卡——回看步骤 6）
4. `enabledTools` 传 null 会发生什么？约定是什么？（`resolveTools` 过滤处 NPE；约定不启用工具也传 `[]`——回看步骤 5）
5. 01 写下的 `TimeTools`，到 04 篇工具服务化时要重写吗？（不重写——原样搬进 toolhub 工具组，只搬家不重写——回看步骤 4 基调）

**下一钩子**：工程合练成功，但账单对不上账、Key 满天飞、模型想换换不动——五个症状指向同一座待建的建筑：给平台设 LLM 网关。下一站 [02-LLM网关独立.md](02-LLM网关独立.md)。

---

## 变更史

- 2026-10-03 六个步骤图按新图 ③ 口径全面重做（用户：「现在整改其他步骤的图也可以动手了」）：把五张生长帧（步骤 2-6）+ 步骤 5 那张 `GET /lines` 图全部换成 图 ③ 的骨架——① **节点写法照用户手改稿的五条习惯**：`站号 标记 类名` 首行、方法签名另起一行；每个方法调用用**一根 `<-->`**、`去 ⟶ / 回 ⟵` 都写在边标签上；链式调用一行一个方法；`~~~` 竖排只串最短链；② 站号按各帧自身连续编（v1 七站 → v5 十二站），契约节点（`ChatRequest` / `AssistantLine` / `AgentEvent` 三件套）紫色单列，`✍/🔌/⚙` 与底色一一对应（🟩 手写 · 🟦 接线 · 🟨 模型 · 🟪 契约 · ⬜ 框架内部），图例五帧统一改写；③ **装配期去掉 `ApplicationDemo05` 与 `application-demo05.yaml`**——与 图 ③ 口径对齐（装配区只列"这次请求会消费到的产出"，启动类与配置文件归 图 ② / 步骤 1），装配区随步骤从 1 件长到 6 件（v5 到 10 件）；④ 五帧的样例值全用**该步骤真实的那条 curl**（v1 自我介绍 / v2 记住 42 / v3 general 问时间 / v4-v5 travel 查北京）。**★ 本轮最硬的实测结论——橙色 subgraph 不能带标题**：入框边的标签必然压簇标题（v4 实测 3 处），试过 `subGraphTitleMargin` top 10/34/46 三档全部无效或更糟（3 → 5），缩标签只降到 2，去掉入框边标签能降到 1 但丢掉去/回数据；**把簇标题去掉（`subgraph ORG[" "]`）后立刻 0 重叠，且去/回标签一个不丢**——块的语义交给图例（"橙色块 = 本步新增或改动"本来就在图例里）。**顺带修两处旧缺陷**：v1 与 v5 的图例都写着「🟧 橙色块」，但两张图**一个橙块都没有**（v5 的读法段甚至声称"橙色块全落在装配区（三张线卡 + 两个新工具类）"）——v1 改为"刚建成、整图都是本步产物，故不标橙"，v5 补上真正的橙块（两张新线卡 `Ge/RdAssistantConfig` + 两件新工具 `TodoTools`/`BookSearchTools`）。**实测**：v1 1161×1652 · v2 1365×2144 · v3 1310×2231 · v4 1501×2957 · v5 1465×3385 · `GET /lines` 750×1006，全部 **0 重叠 / 0 游离**；落盘后再把文档全部 13 张 flowchart 重新抽出复跑一遍（契约生长图的 `L5` 是"单节点 subgraph"的检测器误报，非缺陷）；结构自检 15 文件 0 发现、mermaid 审计 0 error / 0 warning。**降宽/降高试过的无效路径**：v5 用 `TRSC ~~~ GCFG` 把新装配节点串进主列 → 宽从 1465 涨到 **2165**（否）；四节点改两列 → 1630×3119 对 1465×3385，宽优先故仍选单列。
- 2026-10-03 全篇 13 张 flowchart 统一 `curve: "natural"`（用户：「我的 markdown 中的线为什么是折线的，不能是曲线吗」）：实测 mermaid 11.13.0 的 `flowchart.curve` 默认值是 `"basis"`——**它本来就是曲线**（导出路径 `d` 全是三次贝塞尔 `C` 命令），之所以看着像折线，是因为布局引擎 dagre 把每根线的走向布成直角（先水平、再拐、再垂直），`basis` 只是把那个直角抹成圆角。九种取值实测（同一张图）：`natural` 最弯（相对默认最大偏离 72.9px、平均 7.3px），`bumpY` / `monotoneY` / `bumpX` 40.3 / 41.6 / 35.3，`cardinal` / `monotoneX` 37.8 / 23.9；`linear` 才是真折线（`d` 里没有 `C`）、`stepBefore` 是阶梯折线。**九个取值的 viewBox 全部一字不差（1464.73×2921）、0 重叠 / 0 游离**——`curve` 是纯渲染旋钮，不动布局、不改尺寸。落地：01 篇 13 张 flowchart 统一加 `"curve": "natural"`（8 张改现有 init、5 张原来没有 init 的补一行 `%%{init: {"flowchart": {"curve": "natural"}}}%%`）。**改动前后对拍**（HEAD 版重渲染 vs 现版）：旧 968.83×374 / 1689.08×712 / 1016.81×410 / 973.59×292 / 1678.61×468 与新值逐位相同；13 张全部 0 重叠 / 0 游离。**边界说明**：弧线感更强的连线要靠 ELK 布局（`defaultRenderer: "elk"`，需额外插件），Typora 内置的 mermaid 不带、本机也未装——`natural` 是 Typora 环境内能拿到的最大弯度。另：多图检测脚本对「单节点 subgraph」（如契约生长图的 `L5`）会误报游离，属检测器误报、非图缺陷（HEAD 版同样报）。
- 2026-10-03 图 ③ 补全组件 + 事实纠错（用户：「给我分析这个图还有没有什么补充的地方，调整的地方」→「可以，先提交给我改一版」）：逐条比对文档代码块后改三档——① **事实纠错两处**：起点节点原写 `-d '{assistantLine: travel, …}'`——既非合法 JSON（键值无引号），也漏了 `Content-Type: application/json`（curl `-d` 默认发 `application/x-www-form-urlencoded`，WebFlux 没有能把该媒体类型读成 `ChatRequest` 的 reader，读者照抄直接 415），改为「`-H "Content-Type: application/json" -d 请求体` + 四字段键值读数」，与步骤帧 `CON1` 同款；终点节点原写 `data:{delta: 故宫}`，改为真实序列化形态 `data:{"delta":"故宫"}`（`TokenDelta(String delta)` 的 Jackson 输出，文档自陈在步骤 2 的契约文件里）。② **补齐六个组件**（此前步骤 2-6 各帧都有，终态图 ③ 反而没有）：`ChatRequest`（record 契约，配「Jackson 按 record 字段名反序列化」虚线，补回全图第一次形态跃迁——JSON 文本 → Java 对象）、`AssistantLine`（线卡 record，装配期画出 `TCFG → AL → TRSC` 的「产出入盒」因果）、`AgentEvent` / `TokenDelta` / `Done`（事件契约，答 ⑪ 里 `new Done()` / `TokenDelta::new` 的来处）、`MethodToolCallbackProvider`（装配期，答「④ 回的 `List⟨ToolCallback⟩` 从哪来」）、`Spring AI 工具框架`（新增站 ⑨，`arguments` JSON → 反射执行——原先把「模型点名」与「框架反射执行」画成 `LLM ⇄ TOOL` 一根边，与步骤 4「工具是被声明后由框架执行的」那句自相矛盾）、`MessageChatMemoryAdvisor` 的**写回半环**（并入 ⑥ 节点第三行「答完回写本轮两条」——回写是 advisor 自己做的事、读者不写码，按「节点 = 读者要接的东西」不宜独立成站）。③ **一致性与措辞**：说明段「每一根连线都是一对」改为「中间每一跳都是一对、整条链两端各是一根单向」（`CUR→C1`、`WWW→END`、两条装配虚线本就是单向）；⑪ 回程三步的标注由 🔌 改 ✍（那三行 `.map(...)` 是写在 `ChatService.chat` 方法体里的业务转换，不是「接上框架给的类」）；图 ② 的「工具与线卡」子图底色由 `#fdf6e8` 改 `#eaf4e4`（同一节里同色不同义——`#fdf6e8` 在图 ③ 与六帧里是「模型供应商」）；三个契约节点上的 `◈` 前缀撤掉（该符号在图 ② / 步骤帧里的既定含义是「组件来源行」，此处被误用为「契约标记」）；站号顺延（工具类 ⑨→⑩、回程三步 ⑩→⑪、WebFlux ⑪→⑫）。**实测**：图 ③ 1345×2618 → **1465×2921**（+9% 宽，换 6 个组件的补全），图 ② 2454×2122 不变，均 **0 重叠 / 0 游离**（`textContent` 路径，落盘后按落盘件复验）；结构自检与 mermaid 审计均 0 发现。**降宽试过的无效路径**：把 `C5 ~~~ C6 ~~~ C7` 减成 `C6 ~~~ C7` → 宽反涨到 1763；把 `EVT` 从 `MAP` 改挂 `C7` → 只省 23px 且语义变差（包装事件的是回程三步、不是 ChatClient），两版均否。**未做**：步骤 2-6 六帧未同步（它们与图 ③ 口径不同，用户此前明确「一个图还没改好还想改全部」，等发话）。
- 2026-10-03 图 ③ 改为「一条 curl 串起来的方法链」（用户：「我要一个 curl 命令，从 controller 进去，一个个方法执行进去是什么，出来是什么，这写都要用一条线，或者一个样例给我串起来」）：上一版的「13 站数据形态」是按**数据**切站（HTTP 报文 → record → 四参 → 三件料…），用户要的是按**方法**切站——① 每站 = **一次方法调用**（或一次框架动作），站内两行：**进 ⟶ 传进去什么 / 出 ⟵ 拿回来什么**，全部用同一条 curl 的真实值（travel · 查一下北京的热门景点 · s-attr · [attraction-search]）；② 用 `CUR` / `END` 两个胶囊把「起点 curl」与「终点终端」封住，中间 12 站单列成一条线；③ 装配期分区保留（5 个组件，标 ✍/🔌/⚙）；④ 编排台那四次查表由「并列四点」改为**链式顺序**（`C2→C3→C4→C5→C6→C7`——它们本就是一条链式表达式里的连续调用），宽度 1892 → 1304 → **962**，收成单列一条线、字号约 15px。**实测 962×3284，0 重叠 / 0 游离**；结构自检与 mermaid 审计均 0 发现。
- 2026-10-03 图 ③ 与图 ④ 合并为一张「单次请求全流程数据图」（用户：「我有进肯定要有出啊，这个图是时序图合适还是流程图合适，你给我分析」；我实测时序图合并宽 2890–3058、字号只剩 5px 不可行，且「全景双图规范」要求图 ①（接口时序）与图 ②（因果）必须存在不能删 → 用户「合成一个」）：① 可合并的其实是我后加的两张——图 ③（组件与调用：有哪些组件、谁写什么）与图 ④（数据形态：一份数据每一站长什么样），它们本就是同一件事的两面；② 合并图 = **装配期分区（七个组件，标 ✍/🔌/⚙）+ 运行期一条 13 站形态流水线**，一站同时给出「数据此刻长什么样 + 谁做的 + 谁写什么」；③ 底色按形态分（🟪 进程内 Java 对象 / ⬜ 跨进程文本），形态最剧烈的两跳正好是跨进程的两跳；④ §1.4 由四张图回到**三张**（图 ① 时序 · 图 ② 因果 · 图 ③ 全流程数据图），图 ④ 编号取消；⑤ 同步修正六处指向旧图 ③ 的引用（「图 ③ 的生长帧」「这一帧就是 §1.4 的图 ③」等——步骤图的口径是「组件与调用链」，与新图 ③ 不同，故改为不含图号的表述）。**实测 836×2829，0 重叠 / 0 游离**；结构自检与 mermaid 审计均 0 发现。**时序图被否的实测证据**：8 泳道 + 多行标签 = 2890 宽、单行瘦身版反而 3058 宽，均远超流程图版（836）——**时序图横向铺泳道，宽度下限就是泳道数 × 间距，装不下多行的「形态」**。
- 2026-10-03 新增「图 ④ 单次请求数据形态演化链」+ 图 ③ 改名（用户：「我的接口传入的有参数，这些参数经过这些方法进去的时候是什么样子的，然后按照什么样的方式出来，经过服务内部和服务间是怎么流转的，什么样的方式展示……这些都没有展示，你看是修改这个图合适还是新增一个图」→ 裁定**新增**）：① 原图 ③ 改名「**单次请求组件与调用全景**」（它的内容是组件、调用、谁写什么，与「形态」之名不符），新图 ④ 接回「数据形态演化链」这个名字；② 新图 = **一条纵向流水线 13 站**——① HTTP 报文（JSON 文本）→ ② `ChatRequest`（record 对象）→ ③ 四个方法实参 → ④ 三件料（人设 / 回调清单 / 会话键）→ ⑤ 出站请求体（JSON 文本）→ ⑥ `tool_calls`（JSON）→ ⑦ 工具方法实参 → 返回值 → ⑧ `messages` 多一条 tool 消息 → ⑨ SSE chunk（JSON）→ ⑩ `Flux⟨String⟩` 里的一个个字符串 → ⑪ `TokenDelta` / `Done` 事件对象 → ⑫ SSE 帧（文本）→ ⑬ 终端屏幕；**底色按形态分**（🟪 进程内 Java 对象 / ⬜ 跨进程文本），箭头写**这一跳的转换动作**（谁做的）；③ 与图 ③ 的分工：图 ③ 有分支与回环（组件图），图 ④ 是一条线（同一份数据的形态链）——两个维度不混在一张图上。**实测 855×2005，0 重叠 / 0 游离**；结构自检与 mermaid 审计均 0 发现。**合规说明**：图中不写 JSON 字面量（守铁律八「文案中说明 JSON 形态用文字描述字段结构」），形态对比靠底色与「键值对 / 对象字段 / 参数位」的措辞区分。
- 2026-10-03 图③「单次请求数据形态演化链」重做 + 五帧同步（用户指令：「我要看完这个图，我就能一点不差地实现这个文档的所有代码所有信息」；随后修正「代码细节可以少，组件个数不能少，给我讲清楚逻辑，节点上这么多代码你屁用」，并要求「我之前的那些规范也必须全部遵守」）：① **节点回归「一个组件的一次调用」粒度**——去掉上一版塞进节点的代码原文与方法体，只留 `谁 · 方法(入参) → 回什么`，逻辑交给连线与边标签；② **新增「装配期」分区**（容器启动时一次性跑完）：启动类（组件扫描）→ 配置文件四个键 → `ChatConfig.client` / `ChatConfig.memory` 两个 `@Bean` → `@Tool` 方法组 → `MethodToolCallbackProvider` → `TrAssistantConfig` 线卡 → `ToolRegistryService` 线卡盒，运行期每个节点的来源都能在这段找到；③ **补齐运行期组件**（此前缺 `ChatRequest` 契约、`MessageChatMemoryAdvisor`、`resolveSystemPrompt` / `resolveTools`、事件契约三件套）；④ 按既有规范「随步骤生长的接口图」② 补回 **`◈` 来源行**（跨区块节点标出 Bean / 线卡 / 契约来源）；⑤ 图例由三色扩为五色（🟩 平台核心 · 🟦 编排 · 🟨 模型 · 🟪 契约 · ⬜ 装配期）；⑥ **步骤 2-6 五张生长帧同步**——每帧加装配期分区（组件随步骤从三件长到七件）、补组件、橙块区域制框住本步新增（v2 记忆三件套 / v3 工具链 / v4 线卡与线卡盒），v5 与图③ 逐字一致。**实测**：图③ 1174×3172、五帧 1141×1644 / 1454×1736 / 1791×1810 / 1784×2180 / 1174×3172，全部 **0 重叠 / 0 游离**（`textContent` 路径），落盘后与实测件逐字比对 MATCH；结构自检与 mermaid 审计均 0 发现。**过程教训**：行区间替换必须先断言 `start < end`——本轮首次替换时 `end` 误匹配到前面图 ①② 的「一问自查」行（144 < 294），一次删掉 150 行，靠 `git checkout` 恢复后重做。
- 2026-10-03 六张步骤图按图 ③ 骨架重做（用户：「我说了你最后要演变成和 单次请求数据形态演化链 **一模一样**的图」）：此前各步骤图是我另起的一套写法（`◈` 来源行 + 自定义底色 + 阶段编号只到 ③），与 §1.4 图 ③（`ce01d89` 定稿）**不是同一骨架**，用户三次强调后全部按图 ③ 的形态重做——① 节点回到 `类.方法(入参) → 返回值`（去掉 `◈` 行，与图 ③ 逐字同款）；② 阶段编号统一为 **① 入站 / ② 组装 / ③ 出站与工具回环 / ④ 流式回程**，回程拆 M1/M2/M3 三节点（与图 ③ 一致）；③ 底色统一为图 ③ 的三色：🟩 `#f7f9f4` 平台核心 · 🟨 `#fdf6e8` 模型供应商 · 🟦 `#eef3fb` 流式回程与装配；④ **步骤 6 的图 = 图 ③ 逐字**（1570×1488，与 §1.4 那张同源）。五帧实测 750×1296 / 1437×1342 / 1262×1414 / 1607×1510 / 1570×1488，全部 0 重叠 / 0 游离。图前说明段同步改为"图 ③ 的第二个/第三个/第四个生长帧"。
- 2026-10-03 步骤 6 的图对齐图 ③ 那一轮（用户：「每个步骤前都要一点点补充，一点点加，**最后一点点演变成这个图**」）：v5 原取 general 线问时间，改为与图 ③ 同一轮——travel 线点 `attraction-search` 查北京（`s-attr` / `「travel:s-attr」` / `tool_calls：attraction-search(city=北京)` / `AttractionTools.searchAttractions(city)`），并把两件新工具的连线由"本线未点单"改注"别线工具（不可见）"；§1.4 那句补明**六张步骤图与图 ③ 同口径、是其逐版生长态**（读到步骤 6 即长成图 ③）。实测 1676×1763，0 重叠 / 0 游离。
- 2026-10-03 补回「图 ③ 单次请求数据形态演化链」（用户：「这里里面的图 ③ ……为什么给我删掉了，补充回来」）：上一轮把 §1.4 收成"只留两张全景图"时误删了图 ③（`ce01d89` 引入的那张），现按原稿整段恢复（说明 + 图 + 读法段），§1.4 复归**三图并列**（① 接口时序 · ② 数据流转因果 · ③ 数据形态演化链）；同步把 §1.4 定位说明由"几组图"改回三图口径（并点明图 ③ 答的是"同一份数据自己怎么一路变形"），"接口细节图跟着步骤走"那句由"末尾"改为"**开头**"、"两张"改"三张"。口径重申：图 ③ 与各步骤接口图**同一口径**——节点 = 一次调用（谁 · 方法(入参) → 返回什么），连线 = 这一跳交出去的数据此刻长什么样；各步骤图即图 ③ 的**逐版生长态**（步骤 2 最简，一路加上记忆 / 工具 / 线卡盒，到步骤 6 长成完整轨迹）。
- 2026-10-03 接口图改「橙块区域制」+ 下放到步骤开头（用户指令：「本步的接口图 放到步骤开头」「我说的底色是这种 subgraph ZONE[...] 这种功能类似的，不是说单节点的底色」）：① 六张图由**步骤末尾**移到**各步骤开头**（紧跟「步骤进度」行——读者点开步骤先见全貌、再读代码）；② 本步改动由**逐节点橙色填充**改为**橙色的 subgraph 区域块**：框住"本步新增/改动的那一整块"（v2 会话记忆三件套 / v3 工具链 / v4 线卡与线卡盒 / v5 线卡 + 两件新工具），块内节点统一上色、不再逐个标，且**不另加"平台进程"之类的外层大框**（那是照搬 00 篇 ZONE 的形态，用户明确否掉）；③ 配套技术：`subGraphTitleMargin` 消"簇标题被框内首节点压住"、入框边的标签缩短或移除（`CS --> MU`、`LLM --> F`）；④ 顺带对齐 v3/v4/v5 的 `MU --> AD` 边标签（原仍写旧键 `「travel:s-mem」`）。实测六张 0 重叠 / 0 游离；宽度 v1→v5 = 853→1164→1196→1386→1714（较原版 +3%~16%，是区域框的代价）。
- 2026-10-03 接口图去标题化 + 节点回归数据流（用户两条指令：「本步的接口图 不准使用标题的形式」「我让你画的是数据流图，你给我画节点改了什么……你这完全就是偷懒」）：① 六处 `### 本步的接口图：…` 标题改普通正文行 `本步的接口图 —— …`；② **节点内一律不得出现"本步新增/修改"字样**——此前 v3 起的 `★ 本步 +.tools(new TimeTools())`、`★ 本步新增 · general 线的第二件工具` 等把"改动说明"当成了节点，撤掉后节点只留 `调用(入参) → 返回值` + `◈` 来源行，改动全部由**橙色底色**承担（读者要看到的是数据怎么走，不是一张改动清单）；③ 顺带纠三处数据自相矛盾——v3/v4/v5 的 `CON1` 写 general 线而边标签仍传 travel（`lineId=travel`/`「travel:s-mem」`），逐条对齐；④ v4 的实例由 "general 问时间" 改为 "travel 跑 `attraction-search`"（贴步骤 5 主题），v5 线卡节点改为**列三条线各自的工具清单**（travel：attraction-search / general：time-query·todo-create / reading：book-search），TD/BS 的连线由"直连模型"改走工具框架（`F -.->` 并标"未点单/不可见"）——数据怎么走，图上就得怎么连。实测六张 0 重叠 / 0 游离（v1→v5 宽 853→1001→1159→1339→1668）。
- 2026-10-03 接口图改为「随步骤生长 + 底色制」（用户三轮裁定，取代同日上一版的"§1.4 统一放两张接口图 + 演化图"方案）：① **图下放到对应步骤**（用户：「你这个要放到对应的步骤上，而不是统一放开开头」）——§1.4 只留两张全景图（图 ① 时序、图 ② 因果），接口细节图改为**每步末尾一张**：步骤 2 v1（接口建成）、步骤 3 v2（接记忆）、步骤 4 v3（挂工具）、步骤 5 v4（改按线供给）+ `GET /demo05/lines` 新建图、步骤 6 v5（三线齐活）；② **图随文档一版版长**（用户：「步骤二进行修改……你就把步骤一的图拷贝过来，然后把步骤二的逻辑修改，然后底色框出修改逻辑，步骤三就把步骤二的图拷贝过来，**去掉之前的底色**，然后底色框出步骤三的修改，依次类推」「图要随着文档的完善一点点完善」）——每版整份拷贝上一版，橙色**只标本步改动**，上一步的橙色在下一步撤掉；③ **底色分两类**（用户：「修改底色是一种特殊的底色，同时还有其他的底色用来表述正常的逻辑」）——**常规底色表分类**：🟩`#eaf4e4` 平台组件（扫包/`@Bean` 装配产出）、🟪`#f3eefa` 数据与契约形态、⬜`#f0f0f0` 进程外（终端/模型）；**橙色 `#ffd9a8` 专标本步新增或改动**；④ **跨文档同规矩**（用户：「如果其他文档修改之前文档的逻辑，就把之前文档的图原封不动整个拷贝过来，然后修改本次逻辑，仿照文档内部修改的那种方式」）——留给 02 篇起执行。**六张图实测**（v1→v5 宽度 853→1001→1159→1339→1491，图随步骤递增）：全部 **0 重叠 / 0 游离**，落盘后经 `textContent` 路径复验。**技术要点**：节点内"原型 + 位置 + 类型"三行一体（`◈` 行答"组件怎么来的"，是本轮新增的第三问）；`注意` 上一版把改动节点描红边（`stroke:#d33`）被否，**底色填充**才是要的形态。
- 2026-10-03 新增「图 ③ 单次请求数据形态演化链」（用户指令「还有一个流程图需要补充……这个图是一个请求的整个生命周期，这个请求经过了什么服务，这个数据在整个服务内部是怎么流转的，经过什么怎么转换的，直到请求返回给前端，前端的得到之后渲染位置，前端统一为 console 风格……我要在连接线和节点内部看到数据是怎么变化的，一个方法进去一个方法出来，肯定有一条线连接的」）：§1.4 增第三张图（图① 时序 / 图② 结构 / **图③ 数据轨迹**），取**带工具调用的一轮**（travel 线点 `attraction-search` 查北京）为样例——终端 JSON → HTTP 报文 → `ChatRequest` 四字段 → 四参 → 三条查表（人设 String / 1 个 ToolCallback / 会话键 `「travel:s-attr」`）→ ChatClient 组装 → 出站 `messages + tools[].function` → `tool_calls` → 反射进方法**实参** `(city=北京)` → 示意 JSON → 回填 tool 消息 → 续生成 → SSE chunk → `TokenDelta` → `Done` → SSE 帧 → 终端逐行打印；含**三处回环**（模型⇄工具、ChatClient⇄模型、流结束后 advisor 写回记忆格）与「收流回写」独立节点。口径：**节点 = 一次调用（谁 · 方法(入参) → 返回什么），连线 = 这一跳交出去的数据此刻长什么样**——与图 ② 的分工是"结构图 vs 数据轨迹图"。四条阶段前缀（① 入站 ② 组装 ③ 出站与工具回环 ④ 流式回程）直接写在各段首个节点上。**定稿 1570×1488，0 重叠 / 0 游离**（比图 ② 的 2454 窄 36%，同样窗宽下字号更大）。**三条实战教训（后续篇目复用）**：① **别再想用 `subgraph` 给数据分阶段**——TB 方向 + 顶部入线时 cluster 标题必被框内首节点压住；改用空节点做顶部留白更糟，宽度从 1747 **暴涨到 3909**（dagre 布局被空节点带崩）；正解是**阶段名直接写进各段首节点**、靠底色分段。② **长连线标签要在自然边界手工 `<br/>` 断行**——mermaid 自动折行会在 `attraction-search(city=北京)`、`ChatController.chat(@RequestBody` 这类**标识符/方法签名内部**断开。③ **同一对节点间的往返合并成一条 `<-->` 双向边 +「去／回」标签**，一步消掉两条平行边的标签互压（G ⇄ LLM 那处 57×17px）。**顺带修一处文档损坏**：步骤 5 `ToolRegistryService` 代码块的类声明花括号被写成了 `./`（读者照抄必编译失败），已改回 `{`——全 `docs/` 扫过，仅此一处。（本篇方案当日晚些被上面那条「随步骤生长 + 底色制」取代。）
- 2026-10-02 图②继续拆并排 + 泛型转义纠错（用户裁定「这些不能不并排吗，不并排的话不就能窄一点」并圈出两处：痛点三×DeepSeek、application-demo05.yaml×LineController）：① **拆并排**——`CFGY ~~~ LC` 拆开配置文件与线卡控制器、`TT ~~~ AT ~~~ TD ~~~ BS` 拆开四个工具类、`RD ~~~ GE` 拆开两张线卡、`Q3` 的因果边由 `TR` 改指 `AL` 让痛点三归位左列；② **消最后一处相碰**——`AD → MU` 那条标签与 `⑤` 的标签反复相碰（39×8px），实测改为**无标签虚线** `AD -.-> MU`（`---` 实线亦可）后归零；③ **纠泛型转义**——上一版写的 `&amp;lt;` 在 Markdown 渲染路径下**多转义一层**（页面上显示成 `Flux&amp;lt;ServerSentEvent…`），改用**数学尖括号 `⟨ ⟩`**（U+27E8/27E9）：无需转义、任何渲染路径都对（`Flux⟨ServerSentEvent⟨AgentEvent⟩⟩`、`Map⟨String, List⟨String⟩⟩`）。**教训**：测转义必须在 `textContent` 注入路径下测（模拟 Markdown 读取），用 `innerHTML` 注入会绕过 Markdown 解析、给出错误的"正常"结论。**定稿 2454×2122**（较前版 3205×1714 窄 23%、较最初 3831×2770 窄 36%），27 节点、**0 重叠 / 0 游离**。
- 2026-10-02 图②改为「调用粒度版」（用户裁定「节点很多细节其实是不需要的，只需要服务名、方法名、入参和返回值就够了，连接线就是数据流转和方法调用的前后因果」）：**节点标签全部重写**——只留 `服务名（类名）· 方法名(入参) → 返回值`（HTTP 端点写成 `方法 + 路径`），砍掉此前的步骤号、文件路径、注解参数（`@Tool(name=…)`/`@ToolParam`）、配置键值、教学性括注（「漏挂 = 每轮失忆且不报错」等）；签名逐一按篇内代码块核对（**不凭记忆**），并借此纠出两处与实际不符处：`MessageChatMemoryAdvisor` 是 `builder(memory).build()`（原写成 `advisor(memory)`）、`LineController` 的方法是 `lines()`（原漏写方法名）。**连线标签同步改成调用口径**（`chat(request)`、`resolveSystemPrompt / resolveTools`、`prompt().system().toolCallbacks().user().stream()`），只写传什么/回什么。**布局**：`U ~~~ Q1 ~~~ Q2 ~~~ Q3` 把三个痛点收进最左一列（原在最右、虚线横穿全图），`Q1` 的因果边落点由 `ChatConfig` 改指 `MemoryUtils` 以消标签相碰。**定稿 3205×1714**（比例 1.87 ≈ 16:9，面积 5.5M，较上一版 9.6M 小 43%），27 节点、**0 重叠 / 0 游离**。**技术要点（后续篇目复用）**：mermaid 节点里的 Java 泛型 `<>` 会被当 HTML 标签吞掉（`&lt;` 也无效），**必须写成 `&amp;lt;` / `&amp;gt;`**（实测 `Map&lt;String&gt;` 渲染成 `Map>`，`Map&amp;lt;String&amp;gt;` 才正确）。
- 2026-10-02 图②按「并排节点竖排化」重排（用户裁定「宽度的是由节点个数撑起来的，有些节点可以往下放竖着放，这样就能减少宽度」）：实测确认**撑宽整图的是同一层并排的节点数，不是单个节点的宽度**——27 节点分 14 层，最宽层跨度仅 1059px，但总宽 3831px（各层在水平上互相错开）。三步处置：① **竖排三组无语义耦合的节点**（`TT ~~~ AT ~~~ TD ~~~ BS` 四个工具类、`R ~~~ LC`、`G ~~~ CEVT ~~~ AD`），三段叠加把宽度压到 2904（**-24%**）；② **行宽断行**——自定义断行器只在 ` · ` / `；，、：` / `.`（仅当前一字符是 `)`，即 Java 链式风格）/ ` + ` / `（` / `→` 这些自然边界断，**绝不在标识符、方法签名、文件路径内部断**，阈值 300px；同时 `wrappingWidth` 由 100 提到 320——原来 100 会让 mermaid 把中文长段在空格处乱折，把痛点/NEXT 节点压成细长条；③ **归零两检测**：SVG 包围盒两两相交消重叠（LC 落点由 `LC ~~~ R` 改为 `R ~~~ LC` 后重叠归零）、`path.flowchart-link` 反查游离节点。**定稿 2904×2818**（比例 1.03，近正方形；原 3831×2770 = 1.38），27 节点 / 24 个代码块细节一个未删，**0 重叠、0 游离节点**。**扫过的无效路径**（供 02-14 篇省事）：跨簇盲串 `~~~`（`CEVT~~~TT` / `LLM~~~GE` / `G~~~TR` / `Q3~~~BOOT~~~AT~~~TD~~~BS`）**全部变宽**——`~~~` 会打乱 dagre 的紧凑布局，只有对「同层且互不连接」的节点成组竖排才有效；单纯加大 `rankSpacing` / `nodeSpacing` 只增面积不降宽；`wrappingWidth` 压到 100 虽能再窄 13%，但会把节点挤成细长条（形态不可用）。
- 2026-10-02 图②最终定型（细节全留版）：用户裁定「细节一个不能少」「还是太宽」「宽度是固定的」后，逐项实测确认了物理边界——① 尺寸换算：**渲染字号 = 16px × (文档窗宽 ÷ 图固有宽度)**，只由固有宽度决定；长宽比只决定渲染高度（管"要不要滚动"）；② 固有宽度地板：27 节点 / 24 个代码块时，把 `wrappingWidth` 从 360 压到 70、`nodeSpacing` 50→12、`rankSpacing` 50→18 后，地板约 **3400–3800px**，再降不动；③ 曾试"手工在长标识符内插 `<br/>`"把宽度压到 3408，但会把 `RdAssistantConfig.java`、`resolveSystemPrompt(线名)` 等拦腰截断（可读性反而更差），故废弃；④ 曾试"图只留 11 个运行期组件 + §1.5 全篇类清单表承载细节"，被用户否掉（细节必须留在图里），已回滚。**最终版**：27 节点全细节（每个节点 = 步骤 + 文件路径 + 关键成员），`3831×2770`（竖屏，内容重故竖），包围盒检测 **0 重叠**、**0 游离节点**（BOOT→CFG/TR、R→AL、AD→MU 已接回）。读法段四条照此口径。**遗留待定**：若要在窄窗口下也让字够大，唯一出路是拆图（每张 ≤ ~1600 固有宽度），等用户定夺。
- 2026-10-02 图②定稿（本轮用户连续裁定：底色去色 / 文字不准互相覆盖 / 不准有游离节点 / 细节一个不能少 / 宽度固定故长宽比要用起来 / 内容多可竖屏、内容少才横屏）：① **底色**：`edgeLabelBackground:"transparent"` 被 mermaid 解析成 rgba(0,0,0,0.5)（越改越黑），改用 `themeCSS` 覆写 `.labelBkg` 为 `#ffffff`（白页上视觉无色且仍遮住连线不穿字）；② **零重叠**：建立 SVG 包围盒两两相交检测脚本，逐轮调整标签长度与 `wrappingWidth`，终版 0 重叠；③ **零游离**：增加「无连线节点」检测，补上 BOOT→CFG/TR、R→AL、AD→MU 四条线，终版 0 游离；④ **保内容**：放弃一切"删细节换宽度"的做法，27 节点 / 24 个代码块全覆盖保持不变；⑤ **压空白**（唯一正确的瘦身手段）：`nodeSpacing` 50→12、`rankSpacing` 50→18、`wrappingWidth` 360→100，固有尺寸由 5346×2466 压到 **3831×2770**；⑥ **方向随内容**：内容重 ⇒ 竖屏（实测 1.38），不再强求 2:1。
- 2026-10-02 图②尺寸实测结论（供后续篇目沿用）：**渲染字号 = 16px × (文档窗宽 ÷ 图固有宽度)，只由固有宽度决定，与长宽比无关**；长宽比只决定渲染高度（2:1 时高度=宽度/2，管"要不要滚动"）。27 节点的固有宽度地板实测约 3800px（间距与换行已压到极限后仍降不动），故：窗宽 1600 → 字 6.7px（不可读）、2400 → 10px、3800 → 16px（1:1 可读）。**"单图 + 全篇 24 文件细节 + 窄窗宽下字够大"三者不可兼得**，取舍见 PLAN/后续讨论。
- 2026-10-02 图②升级为「整篇可复刻总图」+ 底色与重叠治理（用户连续裁定：「去掉连接线上文字的背景，调成无色」「连接线上的文字不准互相覆盖」「高度太高，使用 2:1 长宽比」「宽度不变，通过宽度限制高度」「内容也要丰富，要通过这一个图看到整个文档的所有内容和细节，达到直接复刻整个文档的程度」「还有数据是怎么流转的，在服务内部和服务之间」）：① **内容补全**——节点 13→27，逐一覆盖 01 篇全部 24 个代码块：ApplicationDemo05、application-demo05.yaml 全部配置键、ChatRequest 分步生长、AgentEvent/TokenDelta/Done、AssistantLine、ChatController/LineController 两个控制器（含注解与返回类型）、ChatService 完整链式签名、MemoryUtils/ChatMemory/MessageChatMemoryAdvisor（含 CONVERSATION_ID 与"漏挂=失忆不报错"）、ChatClient、四个工具类（含 @Tool name/description 与 @ToolParam）、三张线卡、ToolRegistryService 三个方法、步骤 7 验收与 §5 五条 v1 痛点；② **数据流转口径**——所有实线改为一律「去 ▶ / 回 ◀」双程标注，并显式标出两条跨进程线（① HTTP 入站 / ⑥ HTTPS 出站），框内全为 Java 对象；③ **底色**——`edgeLabelBackground:"transparent"` 被 mermaid 解析成 rgba(0,0,0,0.5) 反而变黑，改用 `themeCSS` 把 `.labelBkg` 覆盖为纯白（白页上视觉无色且仍遮住连线，不穿字）；④ **文字零重叠**——建立 SVG 包围盒两两相交检测，逐轮调标签长度与 `flowchart.wrappingWidth`，终版 0 重叠；⑤ **长宽比**——换行宽度扫描（230→1.94 / 240→1.98 / 250→2.04 / 300→2.38），取 **240 → 4771×2410 = 1.98 ≈ 2:1**；因宽度决定高度，2:1 是"放多大都不至于高过一屏"的关键。读法段由"抓三处"改写为"抓四处"（数据怎么流 / 两处回环 / 节点可落回代码 / 两类虚线）。
- 2026-10-02 图②改竖排 TB（用户裁定「要注意长宽比，16:9 或 4:3 这类屏常用比例会好一点」「尽可能使用屏幕，不翻页的情况下清晰看到丰富信息」）：实测三版原生长宽比——`flowchart LR` 2807×798（3.52:1，放进 1600px 宽文档缩到 57%，字被压小且上下大片留白）、`flowchart TB` 1665×1362（1.22:1，贴近 4:3，缩放 96% 近 1:1）、单痛点节点 TB 1908×1314（1.45:1，但记忆节点被挤到底部、结构变乱，弃）。**取 TB**：原生宽度最小 → 文档里几乎不缩放（字比 LR 版大 69%），比例落进 4:3 家族。同步改：`flowchart LR`→`flowchart TB`、`%%` 注释"顶部一行"→"一列"、读法段「顶部三个粉框」→「左侧三个粉框」、「左边调用方、右下模型供应商」→「顶部调用方、右侧模型供应商」。定稿实测 1665×1362。
- 2026-10-02 图②细节与布局对齐 00 篇（用户指令「细节上和布局上你也可以学习」）：用 mermaid 11.13.0 渲染 00 篇参考图并**逐项量取**其布局参数（viewBox 2503×946；ZONE cluster 613→2302、嵌套 RULE 在 ZONE 底部；组件框统一 260 宽；标签全用 `·` 分列职责、`+` 并列举；**全图无方向符号、无编号**；双向线用 `GW <-->|"换真 Key 出网 · 流式回传"| LLM` 的「去 · 回」单标签写法），照此改：① 边标签由 `▶/◀` 改为 `·` 分隔的「去 · 回」短语（如 `① 请求体四字段 JSON · SSE 帧回答`），去掉方向符号；② 痛点改 00 篇命名式 `痛点N·短语（时点）`；③ 节点职责用 `·` 分隔（`对话入口 · 只拆包转发`）；④ **布局**：`Q1 ~~~ Q2 ~~~ Q3` 隐形链把三个痛点固定成顶部一行（对比实测：不固定则散在左上/右上；包成 PAIN 子图则被推到右下并撑高到 2513×1168——均弃），隐形链已加 `%%` 注释说明不表示数据关系。定稿实测 2513×719（约 3.5:1）。
- 2026-10-02 图②改用 00 篇视觉语言（用户指令「数据流转因果图要使用这个风格」并贴出 [00-需求分析与架构设计 §七个包各管什么] 的风格样例）：对齐该图五项约定——① **节点标签 = `名称（出现时点）<br/>一句话职责 · 职责`**（如 `ChatController（步骤 2）<br/>对话入口，只拆包转发`），组件覆盖 `ChatController/ChatService/ChatMemory+记忆 Advisor/ChatClient/工具类 @Tool/ToolRegistryService`，路由与工具名收进节点标签；② **分区 subgraph + `style` 上色**：`ZONE[平台…]` → `fill:#f7f9f4`、嵌套 `TOOLG[工具：声明出来，造册管起来]` → `fill:#fdf6e8`，痛点节点 → `fill:#f5e8e8`；③ **痛点 → 组件用 `-. "逼出：..." .->` 虚线因果边**（失忆→记忆格、工具全局一把抓→线卡盒、人设硬编码→线卡），即 00 篇「虚线因果边是每个模块的出生证明」的口径；④ 出入合并为 `<-->` 双向线（`▶` 进 / `◀` 回），去掉原「⑧ 长回程边」；⑤ 读法段由"虚线大框/灰底/紫虚线"改写为"粉框=出生证明 / ChatService=唯一枢纽 / 绿框=进程边界、黄框=工具三件套"。方向仍取 `flowchart LR`（实测 2528×865，约 2.9:1 横向；同题 `flowchart TB` 实测 2513×1486 过方，已弃）。
- 2026-10-02 图②精修（用户裁定「继续修改，更好看、结构更清晰、中间描述更好看」）：① 加**进程边界虚线大框**（`subgraph PLATFORM["平台进程 · 单应用 demo05（端口 8081）"]`）——框外只剩调用方与模型，一眼分出"服务之间/服务内部"；② 边标签由 `去：/回：` 改为 `① ▶ / ◀` 编号 + 方向符号（①-⑧ 即阅读顺序），跨进程两条仍加粗标橙并在标签内注明 `（HTTP 跨进程）/（HTTPS 跨进程）`；③ 调用方与模型改圆角 `(["..."])` 区别于组件方块；④ 配色分层——橙边=跨进程、蓝底=进程内组件、紫虚线=装配期产物、`style PLATFORM` 给边界框；⑤ `linkStyle` 索引随边序重排修正为 0/5（原误指 0/6）；⑥ `ChatController` 节点补两条真实路由、工具类节点补四个工具组名。读法段同步改写。渲染基线 3168×713（约 4.4:1，宽屏友好）。
- 2026-10-02 图②返工（用户裁定「数据流转因果图太简陋、要横屏、要能看出数据在服务内部与服务之间怎么流转传递、要兼顾美观」）：v1 竖排 13 节点「数据形态变形链」整体废弃，重做为**横排组件间数据流图**（9 节点 / 8 条双向线 / 2 条跨进程高亮线 / 1 条装配期虚线）；时序图上 `ChatConfig`（ChatClient + ChatMemory 装配）与 `MemoryUtils`（会话键拼装）补进 Note。渲染基线：mermaid@11.13.0 实测 3168×713，`<-->` 双向箭头 marker-start/end 成对已核。
- 2026-10-02 接口全景批次（用户指令「每个文档补一张时序图 + 一张数据流转因果图，读完就知道全篇涉及哪些接口、参数、响应体、与哪些组件交互、起什么作用」）：01 篇新增 §1.4「本篇接口与数据流转全景」——① 接口时序图（7 参与者：调用方/ChatController/ChatService/ToolRegistryService/ChatClient 调用链/模型/工具类；三段 = 启动装配期、一次对话全往返、线清单查询；标注 `resolveSystemPrompt`/`resolveTools`/`lineToolNames` 三个方法级调用点与 `resolve(...)` 入参）+ 接口速查表（`POST /demo05/chat`、`GET /demo05/lines`、出站 `chat/completions` 三行：入参字段、出参形态、作用）+ `ChatMemory` 无端点的说明；② 数据流转因果图（**横排 LR**：调用方 → 平台各组件 → 模型 → 回程；组件间一律 `<-->` 双向箭头，每条线写明「去 / 回」两程实际传的数据——请求体四字段 JSON → ChatRequest 四参 → 人设 String / 工具回调清单 → `Flux ServerSentEvent AgentEvent` → `messages + tools[].function` → 工具调用意图 / 增量 token → 示意 string/JSON；跨进程两条线（调用方↔平台 HTTP、平台↔模型 HTTPS）加粗标橙，进程内为灰底；装配期「@Tool 方法 → ToolCallback、三张线卡 Bean → 只读线表」以虚线汇入线表；含 `ChatService` 数据枢纽与两处回环说明）。§定位块补指向 §1.4。技术层零回退：代码块、curl、★标注、验收表、ADR 逐字未动。
- 2026-10-02 案例素材本土化（用户指令「检查并修改案例与 mock 数据，使用中国特色案例」）：示意景点库由日本素材（东京/浅草寺 4.6、东京/明治神宫 4.5、大阪/大阪城 4.4）换为中国素材（北京/故宫博物院 4.6、北京/八达岭长城 4.5、西安/秦始皇兵马俑 4.4）；逐处同步 `@ToolParam` 示例城市（东京→北京）、查无此城异常收录范围（东京、大阪→北京、西安）、正文引述该异常、curl ②（查北京 + `grep -c 故宫`）、curl ③ 未收录反例（巴黎→东京，明确「示意库只收录国内两城」+ 预期「北京」「西安」）。评分数字与断言结构逐字保留（4.6/4.5/4.4，4.5 分数线语义不变），技术层零回退。
- 2026-10-02 工具层架构重构（用户裁定「工具直接返回 mock string/JSON、零三方组件；@Tool 声明式才是企业标准形态；不写做完就要删的冗余代码」）：① 9 步→7 步——步骤 4/5/6 的助手线宿主（AssistantToolController/AssistantToolService）、线声明 record（AssistantDefinition + Tr/Ge/RdAssistantDefinition + JsonSchemas）、注册端点（ToolhubController）、远程回调（RemoteToolCallback）、@HttpExchange 客户端（AssistantToolClient/ToolhubClient 及两份 Config）、公共自注册（AssistantPublishService）整体移出本篇（注册制/远程回调机制归 04 篇工具服务化，届时引入即为拆分本体、不再有废弃脚手架）；② 工具改 @Tool 声明式（TimeTools/AttractionTools/TodoTools/BookSearchTools 落 `tools/`，MethodToolCallbackProvider 装配，javap 实证 `@Tool(name/description)`、`@ToolParam(required/description)`、`ChatClientRequestSpec.tools(Object...)/toolCallbacks(List)`、`MethodToolCallbackProvider.toolObjects(...)`、`DefaultToolExecutionExceptionProcessor` 错误回模型）；③ 线卡制：AssistantLine 契约（一次建满）+ Tr/Ge/RdAssistantConfig 装配 + ToolRegistryService 线卡盒（resolveSystemPrompt/resolveTools 双重过滤）+ LineController 可观察出口；④ 工具 mock 化：attraction-search 去 SQL 化（入参 sql→city、示意景点库按城市过滤、查无抛可行动异常自纠）、todo-create/book-search 保持 mock、TimeTools 零依赖样例；⑤ 实码对齐（实码事实源）：契约落 `common/content/` 一类型一文件（AgentEvent 普通接口 + TokenDelta/Done）、装配集中 `common/config/ChatConfig`（ChatClient+ChatMemory）、会话键 `common/utils/MemoryUtils` 静态工具、controller 路由 `/demo05`+`/chat` 两段、ChatService 参数序与 SSE builder 形态跟实码、ChatRequest 字段序跟实码；事件契约一次建满（Done 当步消费）；⑥ 全部 curl/预期输出/验收表/自测/痛点/§1 推演与全景图随新架构重写；变更后结构自检与 mermaid 审计 0 发现。
- 2026-10-02 图表增强批次（用户指令「看图为主」）：§1.2 补三岔路口决策图；步骤 3 补会话记忆分格图；步骤 6 补自注册全链图。叙述与代码零变更，纯增图。（注：步骤 6 自注册图已随本批架构重构移除，自注册机制归 04 篇。）
- 2026-10-02 步骤 3 编译断点修复（用户实抄发现：ChatService.chat 加 sessionId 但入口契约没同步）：补 ChatRequest 整 record 替换与 chat 方法整方法替换（透传 sessionId），衔接句点破「契约是两边的，编译器替你盯住」。技术层零回退。
- 2026-10-02 步骤序重排 + 零提前整改 + @HttpExchange 化 + 场景重写（历史批次，详见 git log 对应提交）：对话闭环提前、契约增量演化、声明式 HTTP 客户端、个人开发者场景白话化。其中 @HttpExchange 客户端与注册制机制已随本批（工具层架构重构）移出 01 篇，归 04 篇。
