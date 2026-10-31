# 项目 37：企业模型网关与编排平台 — 01-最小 Demo：统一对话接口与出口第一账

> **定位**：把**网关的门**立起来——业务方从一个统一接口发消息拿回复，**不感知任何供应商细节**（ADR-3702：三要素永远不出网关）；门后是低层 `ChatModel` 手动装配的默认通道（网关基础设施形态，不用 starter）；每一次调用在**出口记账**（TokenUsage 落台账，一份账对发票的第一块砖）。本篇刻意不做路由、不做降级、不做流式——先让"一个门 + 一条通道 + 一本账"立住。**本篇是全项目「学习态」的第一个业务迭代：包 `demo.demo37`、单应用、端口 8081、单 profile `demo37`**（与 [00-需求分析与架构设计 §4] 骨架一致）。
>
> **本篇组织 = 步骤流**：6 步 6 验，专注约 35 分钟。每步一小段代码（≤50 行左右）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查）。**抄完一步、跑一步、看到效果，再进下一步**。动笔前建议先读 §1.2 的开工推演；再扫一眼 §1.4 的三张全景图。
>
> 「遇到阻塞？→ [教程 27-LangChain4j框架/01-环境搭建与第一个AI服务 §4]（低层 ChatModel）、[教程 27-LangChain4j框架/02-消息模型与ChatModel内核]（消息与响应对象）、[教程 03-WebFlux与响应式编程/06-线程模型与调度器]」

## 1. 为什么第一版只做"一个门 + 一条通道 + 一本账"

先把范围说清楚：本篇**不做多模型路由（v2）、不做降级熔断（v3）、不做流式（v4）**。第一版只干一件事：**让业务只认识一个门，并且让这个门从第一天就记账**。

为什么计量要跟门同一天出现？因为第二幕的 18% 无头案，根子是"计量后补"——各团队先直连后补账，补出来的三份账互相对不上。**网关的门开在哪一天，账就从哪一天记起**：v1 只有一条通道、一两个业务方试水，正是把"出口记账"钉进链路的零成本窗口；等通道多了、流量大了再补计量，就是追着历史流量对账的噩梦。这决定了本篇的一处刻意安排：**计量不是附属功能，它和门在同一条主链上**（图 ② 会看到：每个响应必过计量才回到调用方）。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 统一对话接口（POST 消息 → 回复 + token 用量）+ 默认通道（低层 `ChatModel` 手动装配）+ 出口计量台账与查询端点 |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 单体单模块：Controller → ChannelConfig（装配）/ MeterService（记账）→ ChatModel → DeepSeek；无路由、无熔断、无流式 |
| **上一版痛点是什么** | **首迭代豁免**——v0 只有 00 篇工程骨架（可编译、无业务代码），驱动力是"门本身还不存在" |

**本迭代明确不做**：不做多模型路由（v2）、不做降级熔断（v3）、不做流式透传（v4）、不做工具编排（v5）、不做灰度（v7）。**刻意保留的单通道**：v1 只有 `defaultChannel` 一条通道——02 篇的多通道只是"多几个 Bean + 一张路由表"，门的签名从第一天就不变。

### 1.2 一次开工推演：一次调用从进门到记账（本篇剧情预览）

客服团队的工程师老陈想让"工单摘要"功能改走网关。他现在的直连代码里写死了 `api.deepseek.com`、Key 与模型名（第三幕的病灶之一）；改造后他的代码里只会有一个网关 URL 和一个"发消息"的调用——**供应商是谁、今天用哪个模型，他不知道也不需要知道**。

本篇要建的，就是他即将面对的这个门的第一版。它是一间三个工位的小作坊：

- **通道装配台（`ChannelConfig`）**：把"一个可调用的模型端点"装配成 Spring Bean——**手动 builder**（baseUrl/apiKey/modelName/timeout 四要素从 00 篇的自定义配置键读）。为什么不引 starter 自动装配？00 篇 ADR-3701 说得直白：网关要完全掌控通道的构建时机与参数，starter 的"全自动"恰恰是网关要避开的——**业务应用要装配效率，基础设施要控制权，场景定形态**；
- **统一对话接口（`GatewayController`）**：`/demo37/gateway/chat`，全公司业务唯一的模型调用门。请求契约只含业务语义（消息文本），响应契约 v1 只含回复与 token 数——**没有供应商名、没有 baseUrl、没有模型名**（ADR-3702 的契约级执行）；
- **出口记账（`MeterService`）**：模型响应自带的 `TokenUsage`（input/output token 数）在出口落台账——**记账发生在响应回到调用方之前**，漏不掉；台账按次累加，查询端点随时可对账；
- **模型（DeepSeek）**：v1 的默认通道背后就是它——但业务方不知道。

**核心转念有两句**。第一句：**门的价值在"业务不知道"**。直觉说"网关嘛，转发一下而已，加个 URL 前缀的事"——转发只是表象，门的价值是**把'用哪家模型'这个决策从业务代码里物理拿走**：三要素只存在于 `config/` 与 yaml，业务契约与响应里连模型名都没有。信息不出口，就永远不需要业务配合变更（第三幕的五次发版从第一版就不可能发生）。第二句：**账在出口记，不在入口猜**。直觉说"入口记个请求次数就行"——入口只知道"发了一次请求"，不知道这次花了多少 token（模型才知道）；token 用量在响应里，**只有出口能拿到真数**。第二幕三份对不上的账，输就输在"入口估算"上。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 通道装配台 | `ChannelConfig`（步骤 2） | 手动装配默认通道 ChatModel Bean（四要素从配置读） |
| 统一对话接口 | `GatewayController`（步骤 3 占骨架 → 步骤 4 增用量字段） | 全公司唯一的模型调用门 |
| 出口记账 | `MeterService`（步骤 4） | 每次响应落台账 + 查询出口 |
| 默认通道 | DeepSeek（配置指过去，业务不知道） | 出主意按 token 计费——本篇开始记账 |

### 1.3 本篇建成什么：结构总览

**代码按步骤逐步出现，不要提前抄：**

```
demo.demo37
├── ApplicationDemo37.java               # 00 篇已建：启动类，放包根让组件扫描覆盖全部子包（包根唯一 main）
├── config/                              # 装配/配置类：Bean 的出生地（通道的完全控制权在这里）
│   └── ChannelConfig.java              # 步骤 2：默认通道 ChatModel Bean（手动 builder 四要素）
├── service/                             # 业务实现：单实现直接写真实业务类，禁止 interface+impl
│   └── MeterService.java               # 步骤 4：出口计量台账（UsageRecord 嵌套 record）+ 快照查询
└── controller/                          # 对外 REST 最薄壳：只做参数接收与转发，零业务逻辑
    └── GatewayController.java          # 步骤 3：POST /demo37/gateway/chat（契约 + 弹性池）；步骤 4 接计量；步骤 5 增台账查询端点
```

> `meter/` 目录本篇不建：`MeterService` 只有一个类，按"功能目录一级平铺、用到才建"的纪律放 `service/`；v6 可观测扩容（供应商维度统计、对账报表）时若类多起来，再按归档判据独立 `meter/`。`UsageRecord` 嵌套进 `MeterService` 类体（归档终版口径：record 载荷嵌套进唯一生产者）。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

**图 ① 接口时序图** —— 本篇对外两个接口（对话 + 台账查询）。

```mermaid
sequenceDiagram
    autonumber
    participant B as 业务方老陈 curl
    participant CT as GatewayController
    participant MS as MeterService
    participant CM as ChatModel 通道 Bean
    participant LLM as DeepSeek

    Note over B,LLM: 接口 ① 对话 —— POST /demo37/gateway/chat
    B->>CT: message（JSON 请求体）
    CT->>CT: Mono.fromCallable 切弹性池
    CT->>CM: chat(UserMessage)
    CM->>LLM: OpenAI 协议调用（三要素在 Bean 里）
    LLM-->>CM: ChatResponse（回答 + TokenUsage）
    CM-->>CT: ChatResponse
    CT->>MS: record(通道, 响应) ← 出口记账
    MS-->>CT: 记账完成
    CT-->>B: 200 响应（reply + tokens）——无供应商细节

    Note over B,MS: 接口 ② 台账查询 —— GET /demo37/gateway/usage
    B->>CT: 查台账
    CT->>MS: snapshot()
    MS-->>B: UsageRecord 列表（JSON）
```

**连线怎么读**：第 8 步（出口记账）是本篇的灵魂——**它发生在响应回到调用方之前**，序列上不可能被跳过。接口 ① 的响应契约特意标注"无供应商细节"：业务方看到的只有 reply 与 token 数。

---

**图 ② 数据流转因果图** —— 消息进来，回复出去；**计量在出口主链上**（不是旁路）。右下三条虚线是本篇故意留下的洞（v2 / v3 / v4 各补一个）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo37.yaml<br/>demo37.gateway.* 四要素"]
        CFG["✍ ChannelConfig<br/>手动 builder → ChatModel Bean"]
        YML --> CFG
    end

    REQ["业务方的消息<br/>message（契约无供应商细节）"] --> P
    P["GatewayController<br/>fromCallable 切弹性池"] --> CM
    CM["默认通道 ChatModel Bean<br/>手动装配 · 三要素在手"] --> LLM
    LLM["DeepSeek<br/>跨进程 · 按 token 计费"] --> RESP
    RESP["ChatResponse<br/>aiMessage + tokenUsage"] --> METER
    METER["MeterService.record<br/>出口记账 · 主链一环"] --> OUT
    OUT["GatewayChatResponse<br/>reply + tokens"] --> TERM["终端 · 响应 JSON"]
    METER --> LEDGER["台账（内存 List）"]
    LEDGER -.->|"GET /usage 随时对账"| QRY["台账查询"]

    REQ -.->|"v1 的洞 ①<br/>单通道无路由"| PA
    PA["v2 多模型路由"]
    CM -.->|"v1 的洞 ②<br/>故障无切换"| PB
    PB["v3 降级与熔断"]
    RESP -.->|"v1 的洞 ③<br/>流式场景没覆盖"| PC
    PC["v4 流式透传"]

    style ASM fill:#fafafa
    style REQ fill:#f0f0f0
    style P fill:#f7f9f4
    style CM fill:#eef3fb
    style LLM fill:#fdf6e8
    style RESP fill:#f3eefa
    style METER fill:#f7f9f4
    style OUT fill:#f3eefa
    style TERM fill:#f0f0f0
    style LEDGER fill:#f0f0f0
    style QRY fill:#f0f0f0
    style PA fill:#eef7ee
    style PB fill:#eef7ee
    style PC fill:#eef7ee
    style YML fill:#eef3fb
    style CFG fill:#eef3fb
```

**这张图最该记住的一处**：计量（`MeterService.record`）在**主链上**——响应从模型回来后先记账、再组装成业务响应。把它画成旁路（虚线"顺便记一下"）的系统，迟早漏记；主链上的记账漏记即请求失败，**账永远完整**。

---

**图 ③ 单次请求全流程数据图** —— 拿一条 curl 走完全程。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": { "curve": "natural","wrappingWidth": 400, "nodeSpacing": 12, "rankSpacing": 30, "subGraphTitleMargin": {"top": 10, "bottom": 24}}}}%%
flowchart TB
    subgraph ASM["装配期（启动时一次性 · 之后只读）"]
        direction TB
        YML["✍ application-demo37.yaml<br/>base-url / api-key / model-name / timeout-seconds"]
        CM["⚙ ChatModel Bean<br/>OpenAiChatModel.builder 四要素（手动装配）"]
        YML --> CM
    end

    CUR(["起点 · 终端敲下的这条 curl<br/>curl -s -X POST http://localhost:8081/demo37/gateway/chat<br/>-H #quot;Content-Type: application/json#quot;<br/>-d #quot;#123;message: 一句话总结：用户反馈物流慢，已补发。#125;#quot;"])

    C1["① 🔌 GatewayController<br/>chat(@RequestBody GatewayChatRequest)"]
    C2["② 🔌 Mono.fromCallable<br/>阻塞段切 boundedElastic"]
    T1["③ 🔌 chatModel.chat(new UserMessage(msg))<br/>低层调用 · 拿完整 ChatResponse"]
    LLM["④ 🟨 DeepSeek<br/>OpenAI 协议 · 三要素在 Bean 里"]
    T2["⑤ ⚙ ChatResponse 解包<br/>aiMessage().text() + tokenUsage()"]
    M["⑥ ✍ MeterService.record<br/>tokens 落台账"]
    JX["⑦ ⚙ Jackson 3<br/>record → JSON"]
    END(["终点 · 终端屏幕上的样子<br/>#123;reply: 用户反馈物流慢，已补发处理。,<br/>inputTokens: 24, outputTokens: 15#125;<br/>（无供应商名 · 无模型名 · 无 baseUrl）"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"契约调用"| C2
    C2 -->|"弹性池上执行"| T1
    T1 <-->|"去 ⟶ UserMessage<br/>回 ⟵ ChatResponse"| LLM
    T1 -->|"解包"| T2
    T2 -->|"出口记账"| M
    M -->|"组装业务响应"| JX
    JX --> END

    style CUR fill:#f5f5f5
    style C1 fill:#f7f9f4
    style C2 fill:#f7f9f4
    style T1 fill:#eef3fb
    style LLM fill:#fdf6e8
    style T2 fill:#eef3fb
    style M fill:#f7f9f4
    style JX fill:#f0f0f0
    style END fill:#f0f0f0
    style YML fill:#eef3fb
    style CM fill:#eef3fb
```

**顺着图 ③ 走一遍**：① 门收下消息 → ② 阻塞调用切弹性池 → ③ 低层 `chat(UserMessage)` 拿完整响应（**不用 `chat(String)` 便利重载——它丢 TokenUsage，账就没得记了**）→ ④ 模型跨进程响应 → ⑤ 解包回答与用量 → ⑥ 出口记账 → ⑦ 组装业务响应（只有 reply 与 token 数）。**终点里没有供应商名**——业务方看到的一切，就是他该看到的一切。

## 2. 动手前：工程基线确认（2 分钟）

00 篇 §4 已交付工程骨架，本篇在其上增量。确认三件事：

1. `pom.xml` 基线含 `langchain4j-open-ai`（低层实现，**无 starter、无主模块**——v5 编排时才引主模块）；BOM 管版本
2. `application-demo37.yaml` 含 `demo37.gateway.*` 四键（三要素 + timeout-seconds），端口 8081
3. `DEEPSEEK_API_KEY` 已在 `.env` 或环境中 export

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：骨架首跑

**步骤进度 · 步骤 1/6**：确认机器能转。本篇没有 starter 自动装配——启动日志里不会有模型 Bean 的痕迹（它步骤 2 才出现），空转通过即可。

```bash
mvn spring-boot:run
```

**✅ 立即验证**：

```
Started ApplicationDemo37 in 2.1 seconds
Netty started on port 8081
```

失败排查：端口 8080 → profile 没生效；启动报 ClassNotFound（langchain4j 相关）→ 漏引 `langchain4j-open-ai` 或 BOM 没生效（依赖区是否写了版本号）。

**一问自查**：与项目 35/36 的首跑比，本篇启动日志少了什么？（答：starter 自动装配的模型 Bean 痕迹——**本篇不引 starter**，通道由步骤 2 的手动装配给出。三个 LangChain4j 项目、两种集成形态，场景定形态。）

### 步骤 2：通道装配台——手动 builder 装配默认通道

**步骤进度 · 步骤 2/6**：装配网关的第一条通道。

**三问**：①它是干什么的——把"一个可调用的模型端点"装配成 `ChatModel` Bean：三要素 + 超时；②为什么此刻需要——步骤 3 的门要注入它才能转发；③为什么这么写——**手动 builder 不引 starter**（ADR-3701：网关要完全掌控通道构建——自动装配把时机与参数交给了框架的约定，网关恰恰不能交）；**timeout 显式配置**（`Duration.ofSeconds`，从 yaml 读——业务方直连时代各自兜底超时的乱象，从门这里统一掉）；**Bean 名用方法名 `defaultChannel`**（Spring 默认取方法名——02 篇多通道时 `@Bean("mainChannel")` 显式命名，本篇单通道名字即语义）。

`demo/demo37/config/ChannelConfig.java`：

```java
package demo.demo37.config;

import java.time.Duration;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 通道装配台 —— 模型通道 Bean 的出生地（ADR-3701：手动装配，完全掌控）。
 * 三要素 + 超时全部从 00 篇自定义配置键读——starter 的属性面在本项目不存在（不引 starter）。
 * v2 多通道时本类会长出第二三个 @Bean 方法（显式命名），本篇一条通道、名字即语义。
 */
@Configuration
public class ChannelConfig {

    @Bean
    public ChatModel defaultChannel(
            @Value("${demo37.gateway.base-url}") String baseUrl,     // 端点：业务方永远看不到它
            @Value("${demo37.gateway.api-key}") String apiKey,       // 密钥：环境变量注入，禁止硬编码
            @Value("${demo37.gateway.model-name}") String modelName, // 模型名：同样不出门
            @Value("${demo37.gateway.timeout-seconds}") int timeoutSeconds) {
        return OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .timeout(Duration.ofSeconds(timeoutSeconds))   // 超时网关统一兜：业务方不再各自写超时
                .build();
    }
}
```

**✅ 立即验证**（重启应用）：

```
Started ApplicationDemo37 in 2.4 seconds
Netty started on port 8081
```

失败排查：占位符解析失败 → 两段式配置没生效（`active: demo37` 与文件名逐字核对）；`OpenAiChatModel` 找不到符号 → 漏引 `langchain4j-open-ai`。

**一问自查**：这个 Bean 的类型为什么声明成接口 `ChatModel` 而不是实现类 `OpenAiChatModel`？（答：**业务代码面向统一抽象**——v2/v3 换供应商、加通道时，接口类型不变、实现随通道配置变；用接口接住实现是"供应商中立"在类型层面的第一落点。）

### 步骤 3：统一对话接口活过来——门的第一版

**步骤进度 · 步骤 3/6**：把门装上。这一步有两个本框架特有的要点：**用 `chat(ChatMessage...)` 拿完整响应**（便利重载会丢 TokenUsage），以及**响应契约里没有供应商细节**。

**三问**：①它是干什么的——`/demo37/gateway/chat` 收消息、转发通道、回"回复 + token 数"；②为什么此刻需要——通道就位就差门；③为什么这么写——**`chat(new UserMessage(msg))` 而不是 `chat(String)`**：后者返回裸 String、把 `ChatResponse` 里的 TokenUsage 丢了——出口记账要的就是这个对象（教程 27/01 §8：两个重载的差异正是"要不要元数据"）；**`Mono.fromCallable + boundedElastic`**（`chat` 是阻塞调用——第三条 LangChain4j 项目了，铁律没变过）；**契约最小化**（`GatewayChatRequest` 只有 message；`GatewayChatResponse` v1 只有 reply——token 数步骤 4 计量接上时增量加入，零提前）。

`demo/demo37/controller/GatewayController.java`：

```java
package demo.demo37.controller;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 统一对话接口 —— 全公司业务唯一的模型调用门（ADR-3702：业务只见门，不见供应商）。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾。
 */
@RestController
@RequestMapping("/demo37/gateway")     // 全项目统一路由前缀 /demo37/**（00 篇 §7 铁律 1）
public class GatewayController {

    /** 对话请求体：契约只含业务语义——任务类型字段 v2 路由时才需要，零提前。 */
    public record GatewayChatRequest(String message) {}

    /** 对话响应体：v1 只有回复——token 用量步骤 4 计量接上时增量加入。 */
    public record GatewayChatResponse(String reply) {}

    private final ChatModel defaultChannel;

    public GatewayController(ChatModel defaultChannel) {
        // 注入接口类型：供应商实现在 Bean 背后，门不关心门后是谁
        this.defaultChannel = defaultChannel;
    }

    /** 消息 → 回复。业务侧没有任何供应商信息（响应里也没有）。 */
    @PostMapping("/chat")
    public Mono<GatewayChatResponse> chat(@RequestBody GatewayChatRequest req) {
        return Mono.fromCallable(() -> {
                    // chat(ChatMessage...) 拿完整 ChatResponse：便利重载 chat(String) 会丢 TokenUsage——账就没得记了
                    ChatResponse response = defaultChannel.chat(new UserMessage(req.message()));
                    return new GatewayChatResponse(response.aiMessage().text());
                })
                .subscribeOn(Schedulers.boundedElastic());   // 阻塞调用隔离到弹性池，绝不占 EventLoop
    }
}
```

**考考它**：打一条消息进去——回复出来了吗？响应 JSON 里找得到"deepseek"或 baseUrl 吗？（应该找不到——ADR-3702 的第一次实证。）

**✅ 立即验证**（应用运行中，新起一个终端）：

```bash
curl -s -X POST "http://localhost:8081/demo37/gateway/chat" \
  -H "Content-Type: application/json" \
  -d '{"message":"一句话总结：用户反馈物流慢，客服已补发并致歉。"}'
```

预期输出（回复措辞因模型而异；判定标准：一段一句话总结、**响应里无任何供应商细节**）：

```json
{"reply":"用户反馈物流较慢，客服已补发商品并致歉。"}
```

失败排查：404 → 包根或路由前缀问题；500 报 `NoSuchBeanDefinitionException` → `ChannelConfig` 没被扫到；超时 60 秒报错 → `baseUrl` 不可达（网关统一超时生效——这正是超时收编到网关的意义）。

**一问自查**：业务方的老代码里写死了 `api.deepseek.com`，改造后他的代码里有它吗？（答：没有——他只认识 `localhost:8081/demo37/gateway/chat`。**三要素不出门，是物理隔离不是君子协定**：契约里没有那个字段，想泄漏都没地方写。）

### 步骤 4：出口第一账——计量落主链

**步骤进度 · 步骤 4/6**：门通了，但账还没记。这一步把 `MeterService` 建出来、接进主链、给响应加 token 字段。

**三问**：①它是干什么的——每次响应的 `TokenUsage`（input/output token 数）落台账，供 `/usage` 对账；②为什么此刻需要——门一开就该记账（§1 开篇：门开在哪天，账从哪天记起）；v1 流量小，正是把记账钉进主链的零成本窗口；③为什么这么写——**`TokenUsage` 的 Integer 可空**（供应商偶发不回用量——null 按 0 记但**不中断请求**：记账失败不该拖垮业务）；**`CopyOnWriteArrayList`**（并发追加、快照遍历安全——学习态内存台账，v6 的生产态升级路标是数据库）；**响应契约增量演化**（`GatewayChatResponse` 加 `inputTokens`/`outputTokens` 两字段——带 ★ 标注，契约变更下游可见）。

`demo/demo37/service/MeterService.java`：

```java
package demo.demo37.service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import dev.langchain4j.model.chat.response.ChatResponse;

import org.springframework.stereotype.Service;

/**
 * 出口计量 —— 每次模型响应落台账（ADR-3704：计量只在网关出口做，一份账对发票）。
 * 学习态 = 内存 CopyOnWriteArrayList（并发追加安全）；生产态升级路标 = 数据库 + 对账报表（v6）。
 */
@Service
public class MeterService {

    /** 单条用量记录：台账的最小粒度。通道 id 参与记账（v2 多通道后按通道统计靠它）。 */
    public record UsageRecord(
            long seq,                // 流水号：台账顺序的唯一键
            String channelId,        // 哪条通道（v1 只有 default；v2 起按通道统计）
            String modelName,        // 模型名（平台管理出口可见；业务响应契约里没有它——ADR-3702）
            Integer inputTokens,     // 输入 token（供应商偶发不回则为 null——null 也是真实数据，不伪造 0）
            Integer outputTokens,    // 输出 token
            Instant at               // 记账时间：对账的时间轴
    ) {}

    private final List<UsageRecord> ledger = new CopyOnWriteArrayList<>();
    private final AtomicLong seq = new AtomicLong();

    /** 出口记账：ChatResponse 自带的 TokenUsage 落账——记账失败不中断业务（打日志、继续）。 */
    public void record(String channelId, ChatResponse response) {
        try {
            var usage = response.tokenUsage();   // Integer 可空：供应商偶发不回用量，null 照实记
            ledger.add(new UsageRecord(
                    seq.incrementAndGet(),
                    channelId,
                    response.modelName(),        // ChatResponse 自带模型名（javap 实证），台账用它做供应商侧对账
                    usage != null ? usage.inputTokenCount() : null,
                    usage != null ? usage.outputTokenCount() : null,
                    Instant.now()));
        } catch (RuntimeException e) {
            // 记账是主链一环但不是业务前提：台账异常记日志、请求照常返回（账务完整性靠 v6 的对账补偿）
            System.err.println("[meter] 记账失败（请求不受影响）: " + e.getMessage());
        }
    }

    /** 台账快照：查询端点消费（不可变副本，防调用方改动内部状态）。 */
    public List<UsageRecord> snapshot() {
        return List.copyOf(ledger);
    }
}
```

再接进门的主链。在 `demo/demo37/controller/GatewayController.java` **整类替换为**（相对步骤 3：响应契约加两个字段、注入 MeterService、主链挂记账；import 同步）：

```java
package demo.demo37.controller;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import demo.demo37.service.MeterService;                       // ★ 本步新增

import org.springframework.web.bind.annotation.GetMapping;     // ★ 本步新增
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;                                          // ★ 本步新增

/**
 * 统一对话接口 —— 全公司业务唯一的模型调用门（ADR-3702：业务只见门，不见供应商）。
 * 薄壳纪律：只做参数接收与转发，一句业务逻辑都不许沾（计量调用属出口簿记，不是业务）。
 */
@RestController
@RequestMapping("/demo37/gateway")     // 全项目统一路由前缀 /demo37/**（00 篇 §7 铁律 1）
public class GatewayController {

    /** 对话请求体：契约只含业务语义。 */
    public record GatewayChatRequest(String message) {}

    /**
     * 对话响应体：★ 本步修改——增加 inputTokens/outputTokens 两字段（计量接上主链）。
     * 字段是 Integer：供应商偶发不回用量时照实回 null——不伪造 0，调用方看得见"这次没账"。
     */
    public record GatewayChatResponse(String reply, Integer inputTokens, Integer outputTokens) {}

    private final ChatModel defaultChannel;
    private final MeterService meterService;                   // ★ 本步新增：出口簿记

    public GatewayController(ChatModel defaultChannel, MeterService meterService) {   // ★ 本步修改：增构造参数
        this.defaultChannel = defaultChannel;
        this.meterService = meterService;
    }

    /** 消息 → 回复 + token 用量（出口记账在响应组装之前——主链一环）。 */
    @PostMapping("/chat")
    public Mono<GatewayChatResponse> chat(@RequestBody GatewayChatRequest req) {
        return Mono.fromCallable(() -> {
                    ChatResponse response = defaultChannel.chat(new UserMessage(req.message()));
                    meterService.record("default", response);              // ★ 本步新增：出口记账（漏不掉）
                    var usage = response.tokenUsage();
                    return new GatewayChatResponse(
                            response.aiMessage().text(),
                            usage != null ? usage.inputTokenCount() : null,    // ★ 本步新增
                            usage != null ? usage.outputTokenCount() : null);  // ★ 本步新增
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** ★ 本步新增：台账查询——财务与平台管理员的对账出口（GET：纯读）。 */
    @GetMapping("/usage")
    public List<MeterService.UsageRecord> usage() {
        return meterService.snapshot();
    }
}
```

**考考它**：连打两条消息，再查台账——两条记录都在吗？token 数和响应里的对得上吗？

**✅ 立即验证**（重启应用后，两连发 + 查账）：

```bash
# ① 打两条消息（观察响应里的 token 字段）
curl -s -X POST "http://localhost:8081/demo37/gateway/chat" \
  -H "Content-Type: application/json" \
  -d '{"message":"一句话总结：用户反馈物流慢，客服已补发。"}'
# 预期输出（token 数因模型而异，字段必须在）：
# {"reply":"用户反馈物流较慢，客服已补发商品并致歉。","inputTokens":24,"outputTokens":15}

curl -s -o /dev/null -w "second=%{http_code}\n" -X POST "http://localhost:8081/demo37/gateway/chat" \
  -H "Content-Type: application/json" -d '{"message":"写一句杯子文案"}'
# 预期输出：
# second=200

# ② 查台账：两条记录都在，与响应里的 token 数可对上
curl -s "http://localhost:8081/demo37/gateway/usage"
# 预期输出（结构一致，数值因模型而异）：
# [{"seq":1,"channelId":"default","modelName":"deepseek-chat","inputTokens":24,"outputTokens":15,"at":"2026-10-31T12:00:00Z"},{"seq":2,"channelId":"default","modelName":"deepseek-chat","inputTokens":18,"outputTokens":32,"at":"2026-10-31T12:00:05Z"}]
```

失败排查：台账为空 `[]` → `record` 没被调（回查主链挂接是否漏改）；台账条数少于请求数 → 记账在条件分支里了（回查：它必须无条件执行）；响应里 token 全是 null → 供应商没回用量（偶发，重试一次；连续 null 则查模型端点参数）。

**一问自查**：为什么响应契约给业务方看 token 数、却不给模型名？（答：**token 数是业务自己的成本信息**（他要为调用付费，有权看见单价乘数），**模型名是网关的路由细节**（给了它，业务就会开始"指定模型"，第三幕的五次发版就回来了）。出口透明到成本、不透明到路由——这是门的信息边界。）

### 步骤 5：门的保密体检——供应商细节零泄漏核对

**步骤进度 · 步骤 5/6**：门立住了、账记上了，最后做一次**保密体检**：ADR-3702 说三要素永远不出门——逐个出口核对一遍。

**为什么值得单独一步**：泄漏从来不是一处大洞，是许多小口子——响应 JSON、异常栈、日志行、台账字段，每一处都可能把 baseUrl/Key/模型名带出去。体检清单逐项过，比"写代码时小心"可靠得多。

**✅ 立即验证**（四项体检，各一条命令）：

```bash
# ① 响应体：不含供应商痕迹
curl -s -X POST "http://localhost:8081/demo37/gateway/chat" \
  -H "Content-Type: application/json" -d '{"message":"hi"}' \
  | grep -c "deepseek\|api-key\|baseUrl"
# 预期输出：
# 0

# ② 业务响应契约核对：GatewayChatResponse 字段里没有模型名/供应商名（人工核对源码）
#    —— reply / inputTokens / outputTokens 三个字段，全业务语义（ADR-3702）

# ③ 错误路径也不泄漏：发一个空 message 触发异常路径，看返回体
curl -s -X POST "http://localhost:8081/demo37/gateway/chat" \
  -H "Content-Type: application/json" -d '{"message":""}' -o /dev/null -w "%{http_code}\n"
# 预期输出：200 或 4xx/5xx 均可——但响应体与日志面向业务的 STDOUT 不应含三要素
# （低层 SDK 的 DEBUG 日志可能带 URL——生产上以日志脱敏/级别管控兜底，v6 可观测篇收编）

# ④ 台账：modelName 是**平台管理出口**的合法字段（对账需要），但业务响应里没有——分出口治理
curl -s "http://localhost:8081/demo37/gateway/usage" | grep -c "deepseek-chat"
# 预期输出：>=1（台账是平台侧出口，模型名合法在册——与业务响应的"无模型名"不矛盾）
```

**考考它**：把④的台账想象成发给财务的报表、把①的响想象象成给业务方的 API——**同一个模型名，一个出口合法、一个出口违规**，分界线是什么？（答：**谁需要它干什么**——财务对账需要模型名（供应商按模型计价）；业务方拿到模型名只会开始依赖它（指定模型/写死判断）——信息给"需要它干活的人"，不给"会被它绑架的人"。）

**人工核对清单**（保密体检之外，验收前过一遍）：

- [ ] 所有端点带 `/demo37` 前缀；`@RestController` 类名以 `Controller` 结尾
- [ ] `ChatModel` Bean 类型是接口（`ChatModel`），不是实现类
- [ ] `chat(new UserMessage(...))` 拿完整响应（没用丢 TokenUsage 的 `chat(String)` 便利重载）
- [ ] 记账在主链上无条件执行（不在条件分支里）
- [ ] `TokenUsage` 的 null 照实透传（不伪造 0）
- [ ] 阻塞调用全部 `Mono.fromCallable + subscribeOn(boundedElastic)`
- [ ] 全篇零 `src/test`（验证走 curl 三出口）

**一问自查**：③ 的体检里提到"低层 SDK 的 DEBUG 日志可能带 URL"——为什么这不是 v1 的失职？（答：v1 的边界是**契约与业务出口零泄漏**；基础设施日志（DEBUG 级）的管控属于可观测治理（v6）——**治理能力逐篇加码，但红线从第一天就画**。）

### 步骤 6：收口自查（冒烟）

**步骤进度 · 步骤 6/6**：最后一遍全量冒烟。

① **启动即全量冒烟**：

```bash
# 链路冒烟：对话 + 记账 + 对账 + 保密四件套
curl -s -X POST "http://localhost:8081/demo37/gateway/chat" \
  -H "Content-Type: application/json" -d '{"message":"用五个字回复：测试通过"}' > /tmp/gw-smoke.json
grep -c "reply" /tmp/gw-smoke.json
curl -s "http://localhost:8081/demo37/gateway/usage" | grep -c "channelId"
# 预期输出（两行）：
# 1
# >=1（至少一条台账记录）
```

**✅ 立即验证**：上面的冒烟命令即本步验证。

失败排查：`reply` 计数为 0 → 响应结构漂移（回查步骤 4 整类替换）；台账计数为 0 → 记账没接主链。

**一问自查**：这套冒烟里哪一项是"只有 v1 在、后面几篇的机制都还没有"的证明？（答：台账里只有 `default` 一条通道、没有降级记录、没有流式请求——路由（v2）、熔断（v3）、流式（v4）一行都还没有。）

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 统一门可用 | `/demo37/gateway/chat` 对任意合理消息返回非空回复（步骤 3） |
| 2 | **记账完整** | N 次调用后台账恰有 N 条记录；响应 token 数与台账可对上（步骤 4 两连发验证） |
| 3 | 用量真实透传 | 供应商不回用量时响应回 `null` 不伪造 0（构造困难则代码审读核对 null 分支） |
| 4 | **供应商零泄漏** | 业务响应体 grep 不到供应商痕迹（步骤 5 ①②）；契约字段全业务语义 |
| 5 | 超时统一兜底 | `timeout-seconds` 生效（把 yaml 改成 1 秒、发长问题，观察到时错误而非无限等待；改回） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 在 v1 的落点 |
|----------|-------------|
| ADR-3701（低层手动装配，不用 starter） | `ChannelConfig` 手动 builder（步骤 2）——通道构建时机/参数完全在网关手里 |
| ADR-3702（业务不见供应商） | 契约最小化 + 响应无供应商字段（步骤 3/5）——物理隔离从第一版成立 |
| ADR-3704（计量只在出口做） | `MeterService.record` 挂主链（步骤 4）——门开那天账开始记 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v1 的痛点（演进的真实驱动力）

跑通一周后，三类问题浮现：

1. **所有业务挤一条通道**——摘要类小任务和推理类大任务用同一个贵模型，成本结构不合理。**没有路由**（v2 解决：按任务类型分发不同通道）
2. **通道抖动业务遭殃**——供应商偶发 429，业务方直接收到错误。**没有降级**（v3 解决：故障自动切备用通道 + 熔断）
3. **流式场景进不来**——对话类业务要打字机效果，网关只支持同步等完整响应。**流式缺位**（v4 解决：StreamingChatModel 透传）

## 7. 合上书之前

**一句话带走**：**门的价值在"业务不知道"，账的信用在"出口记账"——信息不出口就不用业务配合变更，账在主链上就永远不会缺页。** v1 的门看起来"只是转发"，但保密体检与出口账本已经是它区别于"URL 前缀"的全部尊严。

**合上书自测**（答不上就回看对应步骤）：

1. 为什么不引 starter 自动装配？（回看步骤 2 三问 ③ 与 ADR-3701：业务应用要效率、基础设施要控制权）
2. `chat(String)` 与 `chat(ChatMessage...)` 的差异为什么对网关致命？（回看步骤 3 三问 ③：前者丢 TokenUsage，账没得记）
3. 记账为什么必须在主链上？放"顺便记一下"的旁路会怎样？（回看 §1.4 图 ②：旁路迟早漏记）
4. 模型名在台账里合法、在业务响应里违规——分界线是什么？（回看步骤 5 考考它：信息给需要它干活的人）
5. `TokenUsage` 的 null 为什么照实透传而不是转成 0？（回看步骤 4 三问 ③：null 是真实数据，伪造 0 毁掉的是账的可信度）

**下一钩子**：门立住了、账记上了，但门后只有一条通道——下一版把路由表装进门里：按任务类型分发不同通道，贵模型只干贵活（[02-多模型路由.md](02-多模型路由.md)）。

## 8. 全篇回归验证

**前置条件**：步骤 1-6 各步验证均通过。

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | 步骤 6 冒烟连发 3 轮 | 三轮结构一致——最小闭环稳定 |
| 3 | 记账完整性复验 | 调用 5 次、台账恰 5 条（记账未从主链漂移为旁路） |
| 4 | 保密体检复验 | 步骤 5 四项体检结论不变（供应商细节仍未泄漏） |

失败排查：①间歇性超时 → timeout 生效下的正常失败（v3 降级是它的解药）；②台账出现重复记录 → record 被重试逻辑调了两次（回查主链无重试包装）；③响应字段漂移 → 契约被后续改动污染，回查 GatewayChatResponse。

→ [02-多模型路由.md](02-多模型路由.md)

## 变更史

- 2026-10-31：初版（LangChain4j 1.22.0 实证基线：`OpenAiChatModel.builder` 四要素/`chat(ChatMessage...)` 完整响应/`ChatResponse.aiMessage().text()`/`tokenUsage()`/`modelName()`/`UserMessage(String)` 构造全按本地 jar javap 与 [教程 27-LangChain4j框架] 01/02 篇口径）。
