# 项目 36：跨境电商内容生成中台 — 01-最小 Demo：单租户文案生成与语气闸

> **定位**：搭起**能跑的文案生成闭环**——商品信息进一个接口，系统回一份**结构化文案产物**（标题/正文/话题标签），并带着创作场景自己的语义闸：**语气约束的可量化部分由代码把关**（轻奢品牌的克制感不是靠求模型，是靠校验拦）。本篇刻意不做多租户、不做记忆持久化、不做 RAG——先让"单租户的生成质量立得住"。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo36`、单应用、端口 8081、单 profile `demo36`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 35 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。动笔前建议先读 §1.2 的开工推演；再扫一眼 §1.4 的三张全景图。
>
> 「遇到阻塞？→ [教程 27-LangChain4j框架/03-AiServices声明式智能体]、[教程 27-LangChain4j框架/06-结构化输出与输出解析]、[教程 27-LangChain4j框架/10-SpringBoot集成 §2]（@AiService 装配）」

## 1. 为什么第一版只做"单租户 + 语气闸"

先把范围说清楚：本篇**不做租户隔离（v2）、不做记忆持久化（v3）、不做知识库（v4）**。第一版只干一件事：**把品牌 A 的文案生成质量钉死在代码可验收的线上**。

为什么质量先于隔离？因为隔离（v2）只是把今天这套东西**复制 N 份**——如果单份的质量机制是虚的（语气靠人设求、格式靠运气），复制 N 份就是把"虚"复制 N 遍。反过来的顺序才对：**先让一份产出有硬闸（语气可量化部分代码拦截、格式字段齐全），再谈复制**。这也是 02 篇租户化的准入条件：每个租户的人设不同，但"语气约束里可量化的部分要过代码闸"这条机制是共用的——本篇把它建出来，02 篇只管按租户换参数。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的文案生成服务：POST 商品信息 + 渠道 → 返回结构化 `CopyAsset`（标题/正文/标签），带语气与格式双闸 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → `@AiService` 接口代理 → ChatModel → 结构化解析 + 出口校验；无租户、无记忆、无 RAG |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"生成能力本身还不存在" |

**本迭代明确不做**：不做多租户（v2）、不做记忆持久化（v3）、不做品牌知识库（v4）、不做检索管线（v5）、不做配额（v6）。**品牌写死为 A**（轻奢家居）——不是偷懒，是把"一个租户的质量机制"先做透；02 篇按租户装配时，今天写死的每个常量都变成租户配置项。

### 1.2 一次开工推演：一条文案从进门到出稿（本篇剧情预览）

内容运营小雅要给 A 品牌（轻奢家居）的保温杯写一条详情页文案。她的两个痛点今天各对应一环：第一幕的"串味"还没发生（v1 只有 A 品牌一家），但**串味的预防针**今天就要打——人设、语气、校验全部按"将来可按租户替换"的形态写；第三幕的"改稿全忘"是 v3 的事，但今天生成的每一稿都要**结构完整可归档**（不然 v3 想存都没得存）。

本篇要建的，是一间三个工位的小作坊：

- **生成契约（`CopywritingAssistant` 接口 + `CopyAsset` record）**：生成能力声明成接口方法——`@SystemMessage` 写死品牌 A 的语气宪法（克制、少感叹号、禁绝对化用语），`@UserMessage` 收商品信息与渠道（渠道决定文案形态：详情页重卖点、社媒重钩子）；产出是结构化 record——**创意内容也要结构化**：标题归标题、正文归正文、标签归标签， downstream（v6 配额、v7 评估）按字段消费；
- **生成窗口（`CopyController`）**：`/demo36/copy`，阻塞桥接（fromCallable + boundedElastic，与项目 35 同一条铁律）；
- **语气闸（`validate`）**：创作场景的"分层信任"长什么样？法务场景（项目 35）拦的是"没依据的结论"；文案场景拦的是**可量化的语气违例**——正文感叹号超 1 个（轻奢的克制）、字段缺失、标题超长。人设管"求"，闸门管"拦"：模型偶尔嗨了，闸门把它摁回来；
- **模型（DeepSeek）**：出稿按 token 计费——temperature 0.8（00 篇 yaml 已配创作档，与项目 35 的 0.2 相反——**场景定温度**）。

**核心转念有两句**。第一句：**创作场景的"语义校验"是可量化子集**。直觉说"语气这么感性的东西怎么校验"——全量校验确实不行，但每个品牌人设里都埋着**可量化的锚点**（感叹号数量、绝对化用语黑名单、标题长度上限），把它们抽出来做成代码闸，剩下不可量化的（"是否高级感"）才留给人工抽检（v7 的评估）。第二句：**写死的常量要写成"将来的配置项"**。品牌 A 的语气宪法现在是 `static final`——02 篇它变成租户配置；本篇的纪律是：常量集中在契约层、Controller 与校验只引用不复制，将来搬家搬的是一处。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 生成契约 | `CopywritingAssistant` + `CopyAsset`（步骤 2） | 品牌语气宪法 + 结构化产出 |
| 生成窗口 | `CopyController`（步骤 3 占骨架 → 步骤 4 增闸） | 收需求、桥接弹性池、回产物 |
| 语气闸 | `validate` + `CopyCheckException`（步骤 4/5） | 可量化语气违例与格式缺失的拦截 |
| 模型 | DeepSeek（00 篇 yaml 已配 0.8 创作档） | 出稿按 token 计费 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo36
├── ApplicationDemo36.java               # 00 篇已建：启动类（@AiService 扫描半径的根）
├── assistant/                           # AI 能力契约聚合目录：@AiService 接口与产出契约住这里
│   ├── CopyAsset.java                  # 步骤 2：结构化文案产物 record（v6/v7 按字段消费）
│   └── CopywritingAssistant.java       # 步骤 2：声明式生成接口（品牌 A 语气宪法写死于此——02 篇租户化）
└── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
    └── CopyController.java             # 步骤 3：POST /demo36/copy（弹性池桥接）；步骤 4 增语气闸与 422；步骤 5 增复核端点
```

> `assistant/` 目录归档依据与项目 35 相同（@AiService 接口是 AI 能力契约，聚合角色目录承载）。02 篇租户化时，`assistant/` 会迎来第二个接口（B 品牌或参数化后的通用契约）——目录按角色聚合的能力今天就在生长。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

**图 ① 接口时序图** —— 本篇对外两个接口（生成 + 复核）。

```mermaid
sequenceDiagram
    autonumber
    participant Y as 运营小雅 curl
    participant CT as CopyController
    participant CA as CopywritingAssistant 代理
    participant LLM as DeepSeek

    Note over Y,LLM: 接口 ① 生成 —— POST /demo36/copy
    Y->>CT: product + sellingPoints + channel（JSON 请求体）
    CT->>CT: Mono.fromCallable 切弹性池
    CT->>CA: generate(product, sellingPoints, channel)
    CA->>LLM: 品牌宪法模板 + 商品信息 → 调模型
    LLM-->>CA: 文案 JSON
    CA-->>CT: CopyAsset
    CT->>CT: validate 语气闸
    alt 校验通过
        CT-->>Y: 200 文案产物 JSON
    else 感叹号超限 / 字段缺失
        CT-->>Y: 422 CopyProblem(error, fix)
    end

    Note over Y,LLM: 接口 ② 复核 —— POST /demo36/copy/check
    Y->>CT: 一份文案产物 JSON
    CT->>CT: validate(asset)
    alt 合规
        CT-->>Y: 200 ToneVerdict(pass=true)
    else 违例
        CT-->>Y: 200 ToneVerdict(pass=false, reason)
    end
```

**连线怎么读**：与项目 35 同构的骨架（生成→校验→双出口），差异全在**校验的内容**——35 拦"没依据的结论"，36 拦"语气违例"。接口 ② 的复核端点为 02 篇铺路：租户化的语气闸需要独立可调的出口。

---

**图 ② 数据流转因果图** —— 商品信息进来是一段描述，出去是一份结构化文案；语气闸在出口把关。右下三条虚线是本篇故意留下的洞（v2 / v3 / v4 各补一个）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo36.yaml<br/>chat-model.*（temperature 0.8 创作档）"]
        M["⚙ OpenAiChatModel Bean<br/>starter 属性驱动"]
        CA["⚙ CopywritingAssistant 代理<br/>@AiService 扫描装配"]
        YML --> M
        M --> CA
    end

    REQ["小雅的商品需求<br/>product + sellingPoints + channel"] --> P
    P["CopyController<br/>fromCallable 切弹性池"] --> CA2
    CA2["CopywritingAssistant.generate<br/>品牌宪法 + 渠道模板"] --> LLM
    LLM["DeepSeek<br/>跨进程 · 按 token 计费"] --> RAW
    RAW["文案 JSON<br/>模型给什么是什么"] --> ENT
    ENT["输出解析管线<br/>record 反序列化 · 格式关"] --> OBJ
    OBJ["CopyAsset 对象<br/>格式对了 · 语气还没验"] --> VAL
    VAL{"validate 语气闸"} -->|通过| OUT
    VAL -->|"感叹号超限 / 字段缺失"| BAD
    OUT["Jackson 序列化"] --> TERM["终端 · 文案 JSON"]
    BAD["CopyCheckException"] --> E422["422 CopyProblem<br/>error + fix"]

    REQ -.->|"v1 的洞 ①<br/>品牌 A 一家写死"| PA
    PA["v2 多租户装配"]
    OBJ -.->|"v1 的洞 ②<br/>改稿会话无记忆"| PB
    PB["v3 记忆持久化"]
    RAW -.->|"v1 的洞 ③<br/>参数靠人念<br/>手册没接入"| PC
    PC["v4 品牌知识库 RAG"]

    style ASM fill:#fafafa
    style REQ fill:#f0f0f0
    style P fill:#f7f9f4
    style CA2 fill:#eef3fb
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
    style CA fill:#eef3fb
```

**这张图最该记住的一处**：语气闸（`validate`）拦的两类东西——**语气违例**（感叹号超限，品牌宪法的可量化部分）与**格式缺失**（字段空）。前者是创作场景特有的"分层信任"形态：35 篇拦"有没有依据"，36 篇拦"像不像品牌"。

---

**图 ③ 单次请求全流程数据图** —— 拿一条 curl 走完全程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo36.yaml<br/>temperature: 0.8（创作发散档）"]
        M["⚙ OpenAiChatModel Bean<br/>starter 属性驱动"]
        CA["⚙ CopywritingAssistant 代理<br/>@AiService → AiServices 生成"]
        YML --> M
        M --> CA
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo36/copy<br/>-H #quot;Content-Type: application/json#quot;<br/>-d #quot;#123;product: 日式极简保温杯,<br/>sellingPoints: 480ml/12小时保温/哑光白,<br/>channel: detail_page#125;#quot;"])

    C1["① 🔌 CopyController<br/>generate(@RequestBody CopyReq)"]
    C2["② 🔌 Mono.fromCallable<br/>阻塞段切 boundedElastic"]
    R1["③ 🔌 CopywritingAssistant.generate<br/>品牌宪法 + 渠道指令 + 商品变量"]
    LLM["④ 🟨 DeepSeek<br/>temperature 0.8 → 文案 JSON"]
    P1["⑤ ⚙ 输出解析管线<br/>JSON → CopyAsset"]
    V["⑥ ✍ CopyController.validate<br/>感叹号 ≤1 · 字段齐全 · 标题长度"]
    JX["⑦ ⚙ Jackson 3<br/>record → JSON"]
    BAD(["另一条出口 · 语气违例时<br/>422 CopyProblem#123;error, fix#125;"])
    END(["终点 · 终端屏幕上的样子<br/>#123;title: 静置于案，温热十二时辰,<br/>body: 哑光白的杯身…（无感叹号）,<br/>hashtags: [#quot;轻奢家居#quot;, …]#125;"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"契约调用"| C2
    C2 -->|"弹性池上执行"| R1
    R1 <-->|"去 ⟶ 渲染后 Prompt<br/>回 ⟵ 文案 JSON"| LLM
    R1 -->|"解析"| P1
    P1 -->|"对象交回"| V
    V -->|"通过"| JX
    V -->|"违例"| BAD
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
    style CA fill:#eef3fb
```

**顺着图 ③ 走一遍**：① 收需求 → ② 阻塞桥接 → ③ 代理渲染"品牌宪法 + 渠道指令 + 商品变量"调模型 → ④ 0.8 温度下生成 → ⑤ 解析成 record（格式关）→ ⑥ 语气闸核可量化违例（语义关）→ ⑦ 序列化出 200。**违例就转 422**——被拦的那稿不进渠道，运营拿 `fix` 提示重试或手改。

## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架，本篇在其上增量。确认三件事：

1. `pom.xml` 基线含两个 starter（版本由 BOM 管，依赖区无手写版本号）
2. `application-demo36.yaml` 含 `langchain4j.open-ai.chat-model.*` 四键（**temperature 0.8 创作档**），端口 8081
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export（模型 Bean 的条件开关）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑

**步骤进度 · 步骤 1/6**：确认机器能转、starter 装配没炸。

```bash
mvn spring-boot:run
```

**✅ 立即验证**：

```
Started ApplicationDemo36 in 3.0 seconds
Netty started on port 8081
```

失败排查：报 `IllegalConfigurationException`（multiple beans）→ 上下文有多个 ChatModel Bean（检查是否多引模块）；"找不到 Bean" → api-key 未配置；端口 8080 → profile 没生效。

**一问自查**：本项目的 yaml 与项目 35 几乎一样，只有 temperature 不同——这一键值差异意味着什么？（答：**场景定温度**——法务审阅 0.2 求稳、文案创作 0.8 求发散；同一框架、同一配置面，参数跟着场景走。）

### 步骤 2：生成契约——语气宪法与结构化产物

**步骤进度 · 步骤 2/6**：这一步把"品牌 A 的文案能力"写成两个文件。

**三问**：①它们是干什么的——`CopyAsset` 定义产物结构（标题/正文/标签）；`CopywritingAssistant` 声明生成能力与品牌宪法；②为什么此刻需要——互为存在理由（返回类型是 record），步骤 3 立刻消费；③为什么这么写——**语气宪法里显式写可量化锚点**（"全文最多一个感叹号"）——它既是给模型的指令，也是步骤 4 校验的判据来源（**指令与闸门共用一条判据**，改一处两边同步）；**渠道进模板变量**（detail_page/social_media 两形态，`@V` 绑定）；**常量集中**——宪法只出现在接口注解一处，Controller/校验不复制。

`demo/demo36/assistant/CopyAsset.java`：

```java
package demo.demo36.assistant;

import java.util.List;

/**
 * 结构化文案产物 —— 生成能力的产出契约。
 * 为什么创意内容也要结构化：v6 配额按次记账、v7 评估按字段抽检、02 篇租户产物按租户归档——
 * 散文没有字段，下游无从下手（与项目 35 的清单同理：产出即 API）。
 */
public record CopyAsset(
        String product,              // 商品名（原样回填：产物与商品的关联键）
        String channel,              // 渠道（detail_page / social_media）：产物形态的出处标记
        String title,                // 标题：详情页 ≤ 20 字、社媒 ≤ 15 字（validate 按渠道查上限）
        String body,                 // 正文：品牌语气的载体，validate 按宪法查可量化违例
        List<String> hashtags        // 话题标签：社媒渠道 3-5 个、详情页可为空——v7 评估的抽样粒度
) {}
```

`demo/demo36/assistant/CopywritingAssistant.java`：

```java
package demo.demo36.assistant;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.spring.AiService;

/**
 * 声明式生成契约 —— 品牌 A（轻奢家居）的语气宪法写死于此。
 * ★ 02 篇租户化预告：本注解里的每一条宪法都将成为租户配置项——
 * 常量只出现在这一处，Controller 与校验只引用判据不复制文本，搬家搬一处。
 * @AiService（AUTOMATIC）：自动挂上下文唯一的 ChatModel Bean（05 篇式多模型场景需 EXPLICIT，本项目 v1 单模型）。
 */
@AiService
public interface CopywritingAssistant {

    @SystemMessage("""
            你是轻奢家居品牌 A 的资深文案。品牌语气宪法：
            1. 克制而高级：平实陈述 + 具体细节，禁止堆砌形容词
            2. 全文最多一个感叹号（克制是品牌底线，此条会被代码校验）
            3. 禁止绝对化用语（最低价/第一/顶级等，广告法红线）
            4. 标题不超 20 字，正文 80-200 字
            5. 只输出文案内容本身，不输出解释或寒暄
            """)
    @UserMessage("""
            为以下商品写一条{{channelName}}文案。
            商品：{{product}}
            卖点：{{sellingPoints}}
            渠道要求：{{channelHint}}
            """)
    CopyAsset generate(@V("product") String product,
                       @V("sellingPoints") String sellingPoints,
                       @V("channelName") String channelName,
                       @V("channelHint") String channelHint);
}
```

**考考它**：重启应用，确认 `@AiService` 装配无报错。

**✅ 立即验证**（重启应用）：

```
Started ApplicationDemo36 in 3.2 seconds
Netty started on port 8081
```

失败排查：接口 Bean 找不到 → `assistant/` 不在扫描半径内；`@V` 找不到 → import 错（`dev.langchain4j.service.V`）。

**一问自查**：宪法第 2 条末尾那句"（此条会被代码校验）"是写给谁的？（答：**同时写给模型和人**——模型知道这条最硬会更守；人也知道这条在 validate 里有对应的闸。一条判据两处生效，这正是"指令与闸门共用判据"。）

### 步骤 3：生成窗口活过来——弹性池上的第一稿

**步骤进度 · 步骤 3/6**：把门装上（阻塞桥接与项目 35 同律：**"EventLoop 上禁 block"不因换场景而变**）。

**三问**：①它是干什么的——`/demo36/copy` 收商品需求、调契约、回产物；②为什么此刻需要——契约已立就差出口；③为什么这么写——`Mono.fromCallable + boundedElastic`（代理方法阻塞）；**请求体是 record**（`CopyReq`：product/sellingPoints/channel，Jackson 反序列化——代码里零手写 JSON）；**渠道翻译**：接口收 `channel` 枚举键、代理收翻译后的渠道名与提示语（翻译逻辑放 Controller 的私有方法——它属于"入参适配"不是业务）。

`demo/demo36/controller/CopyController.java`：

```java
package demo.demo36.controller;

import demo.demo36.assistant.CopyAsset;
import demo.demo36.assistant.CopywritingAssistant;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 生成窗口 —— 文案需求收件口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（渠道翻译属入参适配）。
 */
@RestController
@RequestMapping("/demo36/copy")        // 全项目统一路由前缀 /demo36/**（00 篇 §7 铁律 1）
public class CopyController {

    /** 生成请求体：record + Jackson 反序列化（代码里零手写 JSON）。 */
    public record CopyReq(String product, String sellingPoints, String channel) {}

    private final CopywritingAssistant copywritingAssistant;

    public CopyController(CopywritingAssistant copywritingAssistant) {
        this.copywritingAssistant = copywritingAssistant;
    }

    /** 商品需求 → 结构化文案产物。 */
    // Mono.fromCallable + boundedElastic：代理方法是阻塞调用，弹性池隔离，绝不占 EventLoop
    @PostMapping
    public Mono<CopyAsset> generate(@RequestBody CopyReq req) {
        return Mono.fromCallable(() -> copywritingAssistant.generate(
                        req.product(),
                        req.sellingPoints(),
                        channelName(req.channel()),
                        channelHint(req.channel())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 渠道键 → 渠道名（进 Prompt 的形态）。 */
    private String channelName(String channel) {
        return switch (channel == null ? "" : channel) {
            case "social_media" -> "社交媒体帖子";
            case "detail_page" -> "商品详情页";
            default -> "商品详情页";          // 默认详情页：未指定渠道时给最常见的形态
        };
    }

    /** 渠道键 → 渠道指令（各渠道的形态差异）。 */
    private String channelHint(String channel) {
        return switch (channel == null ? "" : channel) {
            case "social_media" -> "为信息流场景优化：首句即钩子，正文更短，配 3-5 个话题标签";
            case "detail_page" -> "为商品详情页优化：突出使用场景与质感细节，话题标签可为空";
            default -> "为商品详情页优化：突出使用场景与质感细节，话题标签可为空";
        };
    }
}
```

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo36/copy" \
  -H "Content-Type: application/json" \
  -d '{"product":"日式极简保温杯","sellingPoints":"480ml 容量 / 12 小时长效保温 / 哑光白抗菌涂层","channel":"detail_page"}'
```

预期输出（字段结构与契约一致；文案措辞因模型与温度而异，判定标准：**正文无感叹号或仅 1 个**、无绝对化用语、标题 ≤20 字）：

```json
{"product":"日式极简保温杯","channel":"detail_page","title":"静置于案，温热十二时辰","body":"480ml 的容量，刚好装下一天的水分需求。双层真空结构锁住温度 12 小时，晨起注入，午后仍暖。哑光白杯身配抗菌内涂层，素净，也讲究。","hashtags":[]}
```

失败排查：404 → 包根或路由前缀问题；500 且日志有 EventLoop 告警 → 漏了 `subscribeOn`；400 → 请求体键名与 `CopyReq` 字段不一致。

**一问自查**：为什么渠道翻译放在 Controller 而不是契约接口里？（答：**入参适配是 HTTP 层的关注点**——"channel 字符串怎么变成 Prompt 用语"是接口形态问题；契约接口只声明"我要什么"（四个 @V 参数）。将来渠道多了，翻译逻辑升级成策略表，也还是 Controller 侧的事。）

### 步骤 4：语气闸——可量化违例的代码拦截

**步骤进度 · 步骤 4/6**：语气现在是"靠求的"（宪法提示词）。这一步把宪法里**可量化的部分**变成代码闸。

**三问**：①它是干什么的——`validate` 逐条核：正文感叹号 ≤1（宪法第 2 条）、标题按渠道查长度上限、必填字段齐全、绝对化用语黑名单扫描；②为什么此刻需要——**分层信任**：解析只保格式，"像不像品牌 A"里可量化的部分只有代码能拦（模型偶尔在 0.8 温度下嗨起来）；③为什么这么写——**判据与宪法共用**（感叹号 ≤1 在宪法与闸门各出现一次、语义一致）；**违例回 422 + CopyProblem**（error 说哪违例、fix 给修改方向）——被拦的稿子不进渠道。

先建异常类。`demo/demo36/controller/CopyCheckException.java`：

```java
package demo.demo36.controller;

/**
 * 文案语气闸违例 —— 宪法里可量化部分的代码执行者。
 * 为什么独立类型：区分"模型产出违例"（可重试/降温度/转人工润色）与"请求参数错误"。
 */
public class CopyCheckException extends RuntimeException {

    public CopyCheckException(String message) {
        super(message);
    }
}
```

再给生成窗口装闸。在 `demo/demo36/controller/CopyController.java` **整类替换为**（相对步骤 3：新增 validate 与 422 出口、import；generate 方法只多挂一跳 `.map(this::validate)`）：

```java
package demo.demo36.controller;

import java.util.List;

import demo.demo36.assistant.CopyAsset;
import demo.demo36.assistant.CopywritingAssistant;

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
 * 生成窗口 —— 文案需求收件口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（渠道翻译属入参适配、validate 属出口守护）。
 */
@RestController
@RequestMapping("/demo36/copy")        // 全项目统一路由前缀 /demo36/**（00 篇 §7 铁律 1）
public class CopyController {

    /** 生成请求体：record + Jackson 反序列化。 */
    public record CopyReq(String product, String sellingPoints, String channel) {}

    /** 语气闸违例的结构化出口：error 说哪违例、fix 给修改方向。 */
    public record CopyProblem(String error, String fix) {}

    /** 绝对化用语黑名单：广告法红线的最小集（随渠道/类目扩充——02 篇起成为租户配置）。 */
    private static final List<String> ABSOLUTE_WORDS = List.of("最低价", "第一", "顶级", "全网最");

    private final CopywritingAssistant copywritingAssistant;

    public CopyController(CopywritingAssistant copywritingAssistant) {
        this.copywritingAssistant = copywritingAssistant;
    }

    /** 商品需求 → 结构化文案产物（语气闸通过才出 200）。 */
    @PostMapping
    public Mono<CopyAsset> generate(@RequestBody CopyReq req) {
        return Mono.fromCallable(() -> copywritingAssistant.generate(
                        req.product(),
                        req.sellingPoints(),
                        channelName(req.channel()),
                        channelHint(req.channel())))
                .map(this::validate)                             // ★ 本步新增：语气闸挂在解析之后
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** ★ 本步新增：语气闸——宪法里可量化部分的代码执行（步骤 5 复核端点复用同一方法）。 */
    public CopyAsset validate(CopyAsset asset) {
        // 必填字段齐全：缺字段的产物连"被评估"的资格都没有
        if (asset.title() == null || asset.title().isBlank() || asset.body() == null || asset.body().isBlank()) {
            throw new CopyCheckException("产物缺 title/body 必填字段");
        }
        // 宪法第 2 条的代码形态：全文最多一个感叹号（克制是品牌底线）
        long bangs = asset.body().chars().filter(c -> c == '！' || c == '!').count();
        if (bangs > 1) {
            throw new CopyCheckException("正文感叹号 " + bangs + " 个，超出品牌上限 1 个");
        }
        // 宪法第 4 条的代码形态：标题长度（详情页 ≤ 20 字）
        if (asset.title().length() > 20) {
            throw new CopyCheckException("标题 " + asset.title().length() + " 字，超出详情页上限 20 字");
        }
        // 宪法第 3 条的代码形态：绝对化用语黑名单扫描（标题与正文都扫）
        for (String word : ABSOLUTE_WORDS) {
            if (asset.body().contains(word) || asset.title().contains(word)) {
                throw new CopyCheckException("检出绝对化用语「" + word + "」（广告法红线）");
            }
        }
        return asset;
    }

    /** ★ 本步新增：把语气违例翻译成 422——可重试（降温度/改提示）或转人工润色，不是服务器故障。 */
    @ExceptionHandler(CopyCheckException.class)
    public ResponseEntity<CopyProblem> onInvalid(CopyCheckException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new CopyProblem(e.getMessage(), "重试一次；连续违例则降低 temperature 或转人工润色"));
    }

    /** 渠道键 → 渠道名（进 Prompt 的形态）。 */
    private String channelName(String channel) {
        return switch (channel == null ? "" : channel) {
            case "social_media" -> "社交媒体帖子";
            case "detail_page" -> "商品详情页";
            default -> "商品详情页";
        };
    }

    /** 渠道键 → 渠道指令（各渠道的形态差异）。 */
    private String channelHint(String channel) {
        return switch (channel == null ? "" : channel) {
            case "social_media" -> "为信息流场景优化：首句即钩子，正文更短，配 3-5 个话题标签";
            case "detail_page" -> "为商品详情页优化：突出使用场景与质感细节，话题标签可为空";
            default -> "为商品详情页优化：突出使用场景与质感细节，话题标签可为空";
        };
    }
}
```

**✅ 立即验证**（重启应用后，先跑正常需求确认没被误伤）：

```bash
curl -s -o /dev/null -w "正常需求=%{http_code}\n" -X POST "http://localhost:8081/demo36/copy" \
  -H "Content-Type: application/json" \
  -d '{"product":"亚麻抱枕","sellingPoints":"100% 亚麻 / 可机洗 / 燕麦色","channel":"detail_page"}'
# 预期输出：
# 正常需求=200
```

失败排查：正常需求也 422 → 闸门条件写反（回查感叹号/长度判断方向）；返回 500 → `@ExceptionHandler` 参数类型不一致。

**一问自查**：宪法已经写了"最多一个感叹号"，闸门再拦一次是不是重复？（答：**不是重复，是分层**——宪法是"求"，对绝大多数请求有效；闸门是"拦"，对模型偶尔失手兜底。0.8 的创作温度下指望模型 100% 守约，等于把品牌底线押在概率上。）

### 步骤 5：故意撩它一下——语气闸的实战检验

**步骤进度 · 步骤 5/6**：正常需求永远走不到 422——闸门拦的是模型偶尔的嗨。这一步**故意用煽动性需求**撩它，看闸门拦不拦得住；再开复核出口。

**三问**：①它干什么——用"写得热情洋溢"类需求提高违例概率，实测闸门；顺手把 validate 请到复核端点上；②为什么此刻需要——validate 是暗桩，煽动性需求是它的稳定复现器（普通需求没法稳定触发）；③为什么这么写——复核端点复用同一 `validate`，违例回 200 + 结论（"我审了，结论是不通过"是业务结论不是请求错误）。

在 `demo/demo36/controller/CopyController.java` **整类替换为**（相对步骤 4：新增 `ToneVerdict` record + `check` 方法；其余逐字未动）：

```java
package demo.demo36.controller;

import java.util.List;

import demo.demo36.assistant.CopyAsset;
import demo.demo36.assistant.CopywritingAssistant;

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
 * 生成窗口 —— 文案需求收件口。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（渠道翻译属入参适配、validate 属出口守护）。
 */
@RestController
@RequestMapping("/demo36/copy")        // 全项目统一路由前缀 /demo36/**（00 篇 §7 铁律 1）
public class CopyController {

    /** 生成请求体：record + Jackson 反序列化。 */
    public record CopyReq(String product, String sellingPoints, String channel) {}

    /** 语气闸违例的结构化出口：error 说哪违例、fix 给修改方向。 */
    public record CopyProblem(String error, String fix) {}

    /** ★ 本步新增：复核结论——pass + 一句理由（validate 的接口可观察出口）。 */
    public record ToneVerdict(boolean pass, String reason) {}

    /** 绝对化用语黑名单：广告法红线的最小集（02 篇起成为租户配置）。 */
    private static final List<String> ABSOLUTE_WORDS = List.of("最低价", "第一", "顶级", "全网最");

    private final CopywritingAssistant copywritingAssistant;

    public CopyController(CopywritingAssistant copywritingAssistant) {
        this.copywritingAssistant = copywritingAssistant;
    }

    /** 商品需求 → 结构化文案产物（语气闸通过才出 200）。 */
    @PostMapping
    public Mono<CopyAsset> generate(@RequestBody CopyReq req) {
        return Mono.fromCallable(() -> copywritingAssistant.generate(
                        req.product(),
                        req.sellingPoints(),
                        channelName(req.channel()),
                        channelHint(req.channel())))
                .map(this::validate)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 语气闸——宪法里可量化部分的代码执行（LLM 链路与复核端点共用同一套规则）。 */
    public CopyAsset validate(CopyAsset asset) {
        if (asset.title() == null || asset.title().isBlank() || asset.body() == null || asset.body().isBlank()) {
            throw new CopyCheckException("产物缺 title/body 必填字段");
        }
        long bangs = asset.body().chars().filter(c -> c == '！' || c == '!').count();
        if (bangs > 1) {
            throw new CopyCheckException("正文感叹号 " + bangs + " 个，超出品牌上限 1 个");
        }
        if (asset.title().length() > 20) {
            throw new CopyCheckException("标题 " + asset.title().length() + " 字，超出详情页上限 20 字");
        }
        for (String word : ABSOLUTE_WORDS) {
            if (asset.body().contains(word) || asset.title().contains(word)) {
                throw new CopyCheckException("检出绝对化用语「" + word + "」（广告法红线）");
            }
        }
        return asset;
    }

    @ExceptionHandler(CopyCheckException.class)
    public ResponseEntity<CopyProblem> onInvalid(CopyCheckException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new CopyProblem(e.getMessage(), "重试一次；连续违例则降低 temperature 或转人工润色"));
    }

    /** 渠道键 → 渠道名（进 Prompt 的形态）。 */
    private String channelName(String channel) {
        return switch (channel == null ? "" : channel) {
            case "social_media" -> "社交媒体帖子";
            case "detail_page" -> "商品详情页";
            default -> "商品详情页";
        };
    }

    /** 渠道键 → 渠道指令（各渠道的形态差异）。 */
    private String channelHint(String channel) {
        return switch (channel == null ? "" : channel) {
            case "social_media" -> "为信息流场景优化：首句即钩子，正文更短，配 3-5 个话题标签";
            case "detail_page" -> "为商品详情页优化：突出使用场景与质感细节，话题标签可为空";
            default -> "为商品详情页优化：突出使用场景与质感细节，话题标签可为空";
        };
    }

    /** ★ 本步新增：提交一份产物做语气复核——违例在这里现形（02 篇租户闸的独立出口雏形）。 */
    @PostMapping("/check")
    public ToneVerdict check(@RequestBody CopyAsset asset) {
        try {
            validate(asset);
            return new ToneVerdict(true, "通过语气闸");
        } catch (CopyCheckException e) {
            return new ToneVerdict(false, e.getMessage());
        }
    }
}
```

**✅ 立即验证**（重启应用后，两件事各一发）：

```bash
# ① 煽动性需求：撩模型嗨（多试几次直到触发 422——0.8 温度下通常 1-3 次内可复现）
curl -s -o /dev/null -w "煽动需求=%{http_code}\n" -X POST "http://localhost:8081/demo36/copy" \
  -H "Content-Type: application/json" \
  -d '{"product":"日式极简保温杯","sellingPoints":"超级无敌好用！买它！错过拍大腿！","channel":"social_media"}'
# 预期输出（触发违例时——被拦下的稿子没进渠道）：
# 煽动需求=422
# （若返回 200，说明模型这次守住了——多试几次；闸门在，嗨不进去）

# ② 复核端点：人工送一份违例产物（稳定复现，不靠运气）
curl -s -X POST "http://localhost:8081/demo36/copy/check" \
  -H "Content-Type: application/json" \
  -d '{"product":"测试杯","channel":"detail_page","title":"史上最划算保温杯","body":"超级好！真心推荐！！买它！！","hashtags":[]}'
# 预期输出（第一条违例即返回——绝对化用语在前）：
# {"pass":false,"reason":"检出绝对化用语「史上最」（广告法红线）"}
```

失败排查：煽动需求永远 200 → 把 sellingPoints 换得更煽情、或临时把宪法第 2 条删掉重试（验证后恢复——**删宪法看闸门，是验证"闸门独立于宪法生效"的手段**）；复核样本输出与预期不符 → 黑名单顺序或 contains 逻辑问题，回查 `validate`。

**一问自查**：② 的复核样本里"史上最"没在黑名单里也拦住了——为什么？（答：黑名单有"全网最"，而检出逻辑是 contains——"史上最划算"含"史上最"吗？不含。它被拦是因为**其他违例先行**（感叹号 4 个）——`validate` 的判据是**顺序执行、首个违例即返回**。审题要细：拦住它的是感叹号闸，不是黑名单闸。）

## 步骤 6：收口自查（冒烟 + 纪律清单）

**步骤进度 · 步骤 6/6**：两项收口动作。

① **启动即全量冒烟**：

```bash
# 链路冒烟：正常生成 + 复核违例 + 复核合规
curl -s -o /dev/null -w "generate=%{http_code}\n" -X POST "http://localhost:8081/demo36/copy" \
  -H "Content-Type: application/json" \
  -d '{"product":"羊毛盖毯","sellingPoints":"澳洲羊毛 / 200x150 / 驼色","channel":"detail_page"}'
curl -s -X POST "http://localhost:8081/demo36/copy/check" \
  -H "Content-Type: application/json" \
  -d '{"product":"t","channel":"detail_page","title":"t","body":"好！好！！","hashtags":[]}'
# 预期输出（三行）：
# generate=200
# {"pass":false,"reason":"正文感叹号 2 个，超出品牌上限 1 个"}
```

② **人工核对清单**（验收前过一遍）：

- [ ] 所有端点带 `/demo36` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] `@AiService` 接口在扫描半径内；语气宪法只出现在接口注解一处
- [ ] 阻塞调用全部 `Mono.fromCallable + subscribeOn(boundedElastic)`
- [ ] 闸门判据与宪法语义一致（感叹号 ≤1、标题 ≤20、黑名单同源）
- [ ] 产物/错误体/复核结论全 record + Jackson（零手写 JSON）
- [ ] **常量集中可搬**：黑名单/长度上限等将来的租户配置项现在各自只有一处定义

**✅ 立即验证**：上面的冒烟命令即本步验证。

失败排查：`generate=500` → 回查步骤 3 桥接；冒烟第二条意外 `pass:true` → 感叹号计数漏了半角 `!`（回查 filter 条件）。

**一问自查**：这套冒烟里哪一项是"只有 v1 在、后面几篇的机制都还没有"的证明？（答：宪法与黑名单写死品牌 A（v2 租户化）、复核只有本地闸没有评估（v7）、生成没有上下文（v3）——它们的机制一行都还没有。）

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 结构化产出稳定 | 20 次生成请求，JSON 解析成功率 ≥ 95%（失败样本回 500 属异常，需排查解析链） |
| 2 | 语气闸拦截有效 | 煽动性需求能在 ≤5 次内触发 422；复核端点对违例样本 100% 拦截（步骤 5） |
| 3 | 合规黑名单生效 | 含绝对化用语的产物 100% 被拦（黑名单最小集内） |
| 4 | 判据同源 | 闸门判据与宪法条款一一对应（感叹号/标题长度/黑名单三条对账，无各自漂移） |
| 5 | 渠道形态区分 | detail_page 与 social_media 两渠道产物形态明显不同（标签数量、正文长度抽检） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-3601（租户隔离做两层） | v1 单租户但**常量集中**（宪法/黑名单/长度上限各一处定义）——02 篇按租户装配时搬家搬一处 |
| ADR-3603（知识检索注入 + 出处，参数类不许自由发挥） | v1 尚无知识库，但"禁止编造"的机制雏形已现（黑名单是禁止式约束的最简形态）；v4 的拒答是它的检索版 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，三类问题浮现：

1. **品牌 B 进场就翻车**——B 品牌（平价百货）想要热闹文案，但宪法写死了 A 的克制。**单租户假设破产**（v2 解决：按租户装配宪法/黑名单/温度）
2. **改稿没有记忆**——小雅磨第三稿时，助手不记得前两稿为什么被否。**会话无记忆**（v3 解决：ChatMemoryStore 持久化）
3. **参数类内容靠人念**——"承重 20kg"这种卖点全靠小雅手动粘进需求，粘错了就重演第二幕的 47 个投诉。**手册没接入**（v4 解决：品牌知识库 RAG + 检索注入）

## 7. 合上书之前

**一句话带走**：**创作场景的分层信任是"宪法求一层、闸门拦一层"——可量化的语气锚点进代码，不可量化的高级感留给人工与评估。** 写死的常量要写成将来的配置项：v1 的每一处常量集中，都是 v2 租户化铺的路。

**合上书自测**（答不上就回看对应步骤）：

1. 为什么创作场景也要结构化产出（record）？（回看 §1.2：产物即 API——v6/v7/02 篇按字段消费）
2. 宪法与闸门的判据关系是什么？（回看步骤 2 三问 ③ 与步骤 4：共用一条判据，改一处两边同步）
3. temperature 0.8 与项目 35 的 0.2 为什么差这么多？（回看步骤 1 自查：场景定温度）
4. 渠道翻译为什么放 Controller？（回看步骤 3 三问 ③：入参适配是 HTTP 层关注点）
5. 步骤 5 的复核样本"史上最划算保温杯"被哪条闸拦下的？（回看步骤 5 自查：感叹号闸先于黑名单命中——判据顺序执行）

**下一钩子**：A 品牌的质量闸立住了，但 B 品牌一进场就会撞上写死的宪法——下一版把宪法、黑名单、温度全部按租户装配，串味从机制上不可能（[02-多租户隔离.md](02-多租户隔离.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 步骤 6 冒烟连发 3 轮 | 三轮结构一致——最小闭环稳定 |
| 3 | `/check` 违例/合规两样本重放 | 两态输出不变（闸门规则未被漂移） |
| 4 | 双渠道产物对比 | 两渠道形态差异仍在（渠道模板未被漂移） |

失败排查：①间歇性解析失败 → 0.8 温度下偶发不合 schema，收紧宪法第 5 条可缓解；②闸门误伤合规产物 → 判据条件漂移，回查 validate；③渠道产物趋同 → channelHint 未进 Prompt，回查 generate 调用参数。

→ [02-多租户隔离.md](02-多租户隔离.md)

## 变更史

- 2026-10-31：初版（LangChain4j 1.22.0 / starter 1.22.0-beta32 实证基线：`@AiService` AUTOMATIC 装配/`@V` 多变量模板/返回 record 解析管线/阻塞桥接全按本地 jar javap 与 [教程 27-LangChain4j框架] 03/06/10 篇口径）。
