# 项目 05：用户自定义机器人平台 — 01-最小 Demo：单体对话跑通

> **定位**：本文是动工第一篇——把"对话主链路"装进一个模块化单体的最小内核：一个 HTTP 入口收对话请求、一台**写死的机器人**（人设在配置里）开口说话、SSE 逐帧吐字、两轮之间记得上一句、还会查一次时间。读完你将拥有 v1：**能对话，但机器人还是代码不是资产**——这个"还是"正是 02 篇的入场券。
>
> 读者画像：已按 [00-需求分析与架构设计] 看懂蓝图，准备动手写代码。前置阅读：00 篇 §3.1（学习态映射规则 + 五条代码规则）。
>
> 「遇到阻塞？→ [教程 02-SpringAI核心机制/01-ChatClient与流式响应 §流式]、[教程 02-SpringAI核心机制/02-会话记忆与多轮对话 §记忆]」

## 1. 为什么最小 Demo 是"模块化单体"而不是直接拆微服务

### 1.1 四问（首迭代豁免）

首迭代没有"上一版"，四问按起点形态回答：

| 四问 | v1 的回答 |
|------|----------|
| 新增了什么需求 | 平台的最小立身之本：**能对话**——入口收请求、机器人开口、逐帧吐字、记得上文 |
| 影响了哪些模块 | 只建 `platform` 包（业务平台的地基）：controller / service / store 地基 / common 契约 |
| 架构如何演进 | 从"无"到"模块化单体"：单应用单包单端口（8081），微服务边界留给包切割线 |
| 上一版的痛点 | v0 痛点（00 篇开场）：机器人焊死在代码里、模型直连无计量——v1 先不解决它们，先把对话跑起来 |

### 1.2 演进策略：先单体合练、后拆分（ADR-005 预留）

直觉说，四个模块（platform/gateway/controlplane/toolhub）就该第一天就四个包各就各位。直觉在这里翻车：**边界没在一个进程里练过就砌墙，砌出来的必然是歪的**——单体里改边界是一次包结构调整，微服务之间改边界是数据迁移 + 双写 + 回滚预案。所以 v1 只建 `platform` 一个包，v3 起 gateway、v4 起 controlplane、v5 起 toolhub 逐轮长出。口诀：**边界进程内练熟，拆分才拆得直。**（完整理由见 00 篇 §2 与 12 篇 ADR-001。）

### 1.3 一次开工推演：对话闭环的最短路径（本篇剧情预览）

动笔前先推演"一句话说给机器人听，一个字回到屏幕"的最短调用链——本篇五步就是把这条链一节节接起来：

```mermaid
flowchart LR
    S1["步1<br/>应用骨架<br/>单应用起得来"] --> S2["步2<br/>对话闭环<br/>契约+入口+编排"]
    S2 --> S3["步3<br/>会话记忆<br/>两轮连得上"]
    S3 --> S4["步4<br/>第一件工具<br/>查时间"]
    S4 --> S5["步5<br/>收口自查<br/>冒烟+纪律清单"]
```

| 步骤 | 新增角色（出现步骤） | 一句话职责 |
|---|---|---|
| 共用工程 | 单应用 `demo.demo05`（步骤 1） | 全平台同一屋檐下合练 |
| 入口 | `ChatController`（步骤 2） | HTTP 收对话请求，返回 SSE 流 |
| 契约 | `ChatReq` + `AgentEvent` 事件族 + `TypeContent` + `KeyContent`（步骤 2，一次建满） | 请求体长什么样、SSE 每帧长什么样 |
| 编排 | `ChatService`（步骤 2；步 3/4 增量演化） | 唯一的对话业务逻辑：拼 prompt、调模型、包帧 |
| 装配 | `ChatConfig`（步骤 2；步 3 增 `ChatMemory` Bean） | ChatClient / ChatMemory 集中装配 |
| 机器人 | **写死在 `ChatService` 常量里的人设**（步骤 2） | v1 的"机器人"：一段字符串，02 篇把它变成资产 |
| 记忆 | `ChatMemory` + 会话键（步骤 3） | 按"机器人:会话"分格存取——机器人隔离的雏形 |
| 工具 | `TimeTools`（步骤 4，@Tool 声明式） | 第一件工具：查当前时间 |

**v1 有意"不管"的四件事**（不是遗漏，是 00 篇 §2 演进纪律）：机器人写死（02 篇资产化）、模型直连无计量（03 篇网关）、无配额无启停（04 篇运维平台）、工具焊在本进程（05 篇工具仓库）。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

开工前先看三张图，后文每一步都在填这三张图。

**图 ① 接口时序图** —— 本篇只有一个对外接口（SSE 对话），时序图的看点是**平台内部三件套的接力顺序**：

```mermaid
sequenceDiagram
    autonumber
    actor U as 访问者
    participant C as ChatController
    participant S as ChatService
    participant M as ChatMemory（经 advisor）
    participant L as DeepSeek

    U->>C: POST /demo05/chat<br/>{robotId, sessionId, message}
    C->>S: chat(req) → Flux⟨AgentEvent⟩
    S->>M: 按会话键 robotId:sessionId 读历史
    M-->>S: List⟨Message⟩（首轮为空）
    S->>L: system(人设) + 历史 + user(message)
    L-->>S: 流式 token
    S-->>U: SSE：user 帧 → assistant 帧若干 → notify 帧（END）
    S->>M: 答完回写本轮两条消息
```

**图 ② 数据流转因果图** —— 时序图答"谁跟谁说话"，这张答"**数据在服务内部怎么流转**"。读法两条：**一个节点就是一次调用**（类名 · 方法(入参) → 返回值），**一根箭头就是一次交接**（`·` 前是发出去的、`·` 后是回来的）。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    U(["起点 · 终端里的 curl<br/>POST /demo05/chat<br/>robotId / sessionId / message"])
    C["✍ ChatController<br/>chat(ChatReq) → Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"]
    S["✍ ChatService<br/>chat(ChatReq) → Flux⟨AgentEvent⟩"]
    K["✍ KeyContent<br/>getEnd() → ##END##（收尾哨兵）"]
    M["✍ ChatConfig<br/>client(ChatClient.Builder) → ChatClient<br/>memory() → ChatMemory"]
    AD["🔌 MessageChatMemoryAdvisor<br/>builder(memory).build()"]
    G["🔌 ChatClient<br/>prompt().system(人设).advisors(记忆).user(话).stream()<br/>→ Flux⟨String⟩"]
    L["⚙ DeepSeek<br/>出主意，按 token 计费——v1 还没记账"]
    W["⚙ WebFlux<br/>按 ServerSentEvent 自动写 text/event-stream"]
    E(["终点 · 终端屏幕上的样子<br/>data:{"id":"…","type":"assistant","data":"你"} ← 逐帧<br/>data:{"id":"…","type":"notify","data":"##END##"} ← 收尾"])

    U -->|"去 ⟶ JSON 请求体三字段<br/>回 ⟵ text/event-stream"| C
    C -->|"透传 ChatReq"| S
    S -->|"robotId:sessionId（会话键）"| AD
    AD <-->|"去 ⟶ 读历史 List⟨Message⟩ · 回 ⟵ 写回本轮两条"| M
    S -->|"system+user+advisors"| G
    G <-->|"去 ⟶ 拼装好的请求 · 回 ⟵ 流式 token"| L
    K -.->|"收尾哨兵被 concat 进流"| S
    M -.->|"装配产出的 Bean 由构造器注入"| S
    S -->|"Flux⟨AgentEvent⟩ 包成 ServerSentEvent"| W
    W --> E
    K ~~~ M
```

**图 ③ 单次请求全流程数据图** —— 拿**一条真实 curl** 走完全程，每个方法进去什么、出来什么，全用同一次请求的真实值。标记：✍ 你要手写 / 🔌 你接线 / ⚙ 框架内部；底色：🟩 手写类 · 🟦 框架类 · ⬜ 框架内部与终端。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    CUR(["起点 · 终端<br/>curl -N -X POST localhost:8081/demo05/chat<br/>-H 'Content-Type: application/json'<br/>-d '{"robotId":"r-demo","sessionId":"s1","message":"你好，介绍一下你自己"}'"])

    C1["① ✍ ChatController<br/>chat(@RequestBody ChatReq)"]
    REQ["🟪 ChatReq<br/>record(robotId, sessionId, message)"]
    C2["② ✍ ChatService<br/>chat(req) → Flux⟨AgentEvent⟩"]
    SYS["🟪 内置机器人人设（v1 写死常量）<br/>'你是一个通用助手…'"]
    KEY["🟪 会话键<br/>r-demo:s1"]
    C3["③ 🔌 MessageChatMemoryAdvisor<br/>按 r-demo:s1 读历史 → List⟨Message⟩（首轮空）<br/>答完回写本轮两条（同一 advisor 的第二件事）"]
    C4["④ 🔌 ChatClient<br/>.prompt()<br/>.advisors(记忆+会话键)<br/>.system(人设)<br/>.user('你好，介绍一下你自己')<br/>.stream().content()"]
    LLM["⑤ ⚙ DeepSeek<br/>出站（Spring AI 适配器拼包）"]
    MAP["⑥ ✍ 回程三步<br/>token → AssistantAgentEvent 帧<br/>末尾 concat NotifyAgentEvent(END)<br/>.map(event → ServerSentEvent.builder().data(event).build())"]
    EVT["🟪 AgentEvent 族（接口 + 三个 record）<br/>UserAgentEvent · AssistantAgentEvent · NotifyAgentEvent"]
    WWW["⑦ ⚙ WebFlux<br/>按 ServerSentEvent 自动写 text/event-stream"]

    ENDD(["终点 · 终端屏幕上的样子<br/>data:{"id":"…","type":"user","data":"你好，介绍一下你自己"}<br/>data:{"id":"…","type":"assistant","data":"你好！"} ← 逐帧<br/>data:{"id":"…","type":"notify","data":"##END##"} ← 收尾"])

    CUR -->|"去 ⟶ HTTP 报文（JSON 文本，三对键值）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 <-->|"去 ⟶ 三个实参：r-demo / s1 / 你好，介绍一下你自己<br/>回 ⟵ Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| C2
    C2 ~~~ KEY
    KEY -->|"robotId + \":\" + sessionId"| C3
    SYS ~~~ C4
    C2 -->|"system(人设) + advisors(记忆)"| C4
    C4 <-->|"去 ⟶ 拼装请求 · 回 ⟵ 流式 token"| LLM
    C2 -->|"token 流 → 事件帧流"| MAP
    MAP -.->|"每帧的运行时类型"| EVT
    MAP -->|"Flux⟨ServerSentEvent⟨AgentEvent⟩⟩"| WWW
    WWW --> ENDD

    style CUR fill:#f5f5f5
    style C1 fill:#e8f5e9
    style C2 fill:#e8f5e9
    style SYS fill:#ede7f6
    style KEY fill:#ede7f6
    style EVT fill:#ede7f6
    style REQ fill:#ede7f6
    style C3 fill:#e3f2fd
    style C4 fill:#e3f2fd
    style LLM fill:#e3f2fd
    style MAP fill:#e8f5e9
    style WWW fill:#eeeeee
    style ENDD fill:#f5f5f5
```

## 2. 动手前：工程基线确认（2 分钟）

本篇代码落进你自己的仓库（pom.xml 已声明 Spring Boot 4.1 / Spring AI 2.0 / WebFlux，无需新增依赖）。开工前确认三件事：

1. **启动类**在包根 `demo.demo05`（组件扫描覆盖全部子包）；**配置文件**两段式：`application.yaml` 里 `spring.profiles.active: demo05`，业务配置在 `application-demo05.yaml`（profile 名与文件名逐字自洽）。
2. **模型接入**：`application-demo05.yaml` 里的 `spring.ai.openai.*` 指向 DeepSeek 兼容端点，Key 用环境变量占位（禁止硬编码）。
3. **盘上对齐清单**（你已手写的骨架与文档口径的出入，抄前对一眼）：
   - `controlller/` 目录名是三个 l 的拼写笔误 → 改为 `controller/`（IDE 报"找不到 Bean"时先查这个）；
   - `AgentEvent.getMessage()` 在每帧序列化时会多出一个 `"message":null` 噪音字段 → 给接口方法加 `@JsonIgnore`（步骤 2 的代码已带）；
   - `SessionDetail.java` 还是空类 → 02 篇会话详情步骤时再填（零提前，此处不碰）。

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**三问**：① 应用骨架是干什么的——一个 Spring Boot 应用 + 一个 profile 配置，是所有后续代码的宿主；② 为什么此刻需要——没有它连 8081 都不监听，后面一切无从谈起；③ 为什么这么写——启动类放包根 `demo.demo05`（组件扫描覆盖全部子包），两段式配置把"激活哪个 profile"与"profile 的业务配置"分开，加新模块只动 `application-demo05.yaml`。

`demo/demo05/ApplicationDemo05.java`（新建；绿地类，注释给足为什么）：

```java
package demo.demo05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 平台启动类。
 * 为什么放包根：@SpringBootApplication 默认只扫描本类所在包及子包——
 * 放根上，platform/gateway/controlplane/toolhub 所有后续子包自动进容器，
 * 加新"微服务"包时启动类一行不改。
 */
@SpringBootApplication
public class ApplicationDemo05 {

    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo05.class, args);
    }
}
```

`src/main/resources/application.yaml`（新建；只做一件事：激活 profile）：

```yaml
spring:
  profiles:
    active: demo05   # 激活 demo05 环境——application-demo05.yaml 才会被加载
```

`src/main/resources/application-demo05.yaml`（新建；端口与模型接入集中在此）：

```yaml
server:
  port: 8081          # 学习态统一端口：所有"微服务"包共用一个进程，端点契约才是边界

spring:
  application:
    name: demo05      # 服务名：日志与后续观测里标识本进程
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY}     # 禁止硬编码：Key 只走环境变量
      base-url: https://api.deepseek.com
      chat:
        options:
          model: deepseek-chat        # v1 直连写死模型——03 篇网关接管后由机器人声明决定
          temperature: 0.7
```

**✅ 立即验证**：

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=demo05
# 预期输出（日志里三行齐才算活）：
# Started ApplicationDemo05 in X.XXX seconds (process running for X.XXX)
# Tomcat/Netty started on port 8081(http)
# The following 1 profile is active: "demo05"
```

失败排查：启动即退且日志出现 `profiles active` 缺失提示 → 检查 `application.yaml` 的 `spring.profiles.active` 拼写；端口占用 → `lsof -i :8081` 找到占用进程。

### 步骤 2：对话契约与对话闭环（HTTP → ChatService → SSE 流）

**三问**：① 对话闭环是干什么的——让"一句话进、一串字出"从终端打到你屏幕上；② 为什么此刻需要——这是平台的最小立身之本，02 篇的机器人资产、03 篇的网关全都挂在这条链上；③ 为什么这么写——**契约一次建满**（事件族一把定形，后续篇目只加新帧不改旧帧，避免"每篇改一遍接口"的返工流水）；SSE 用 `ServerSentEvent` 包帧，帧类型由事件自带 `type` 字段表达——前端按 `type` 分发，比按 SSE event 名分发少一层映射。

先建契约四件（**每类型一个文件**——Java 硬规则：一个 `.java` 最多一个 public 顶层类型且文件名逐字同名，跨包消费的类型尤其如此）。

`demo/demo05/platform/common/content/event/AgentEvent.java`（新建；绿地类）：

```java
package demo.demo05.platform.common.content.event;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 对话流事件契约：SSE 每一帧都是一个 AgentEvent。
 * 为什么是接口 + 三个实现：帧的"形状"统一（id/type/data），帧的"语义"不同
 * （user 回显 / assistant 增量 / notify 控制通知）——前端按 type 分发，新增帧类型 = 加一个 record。
 */
public interface AgentEvent {

    String id();     // 帧号：前端做去重与排序的坐标

    String type();   // 帧类型：取值即 TypeContent 枚举名

    String data();   // 帧载荷：增量 token / 回显文本 / 控制哨兵

    @JsonIgnore  // ★ 盘上对齐清单①：不忽略会把每帧都多序列化一个 "message":null 噪音字段
    Message getMessage();  // 为"携带完整消息对象"的事件预留——v1 三种帧都不带，返回 null
}
```

`demo/demo05/platform/common/content/event/UserAgentEvent.java`（新建）：

```java
package demo.demo05.platform.common.content.event;

/** 用户消息回显帧：把收到的话原样回给前端，让"我说了什么"与"它答了什么"在流里对得上账。 */
public record UserAgentEvent(String id, String type, String data) implements AgentEvent {
    @Override
    public Message getMessage() {
        return null;
    }
}
```

`demo/demo05/platform/common/content/event/AssistantAgentEvent.java`（新建）：

```java
package demo.demo05.platform.common.content.event;

/** 助手增量帧：模型吐出的每个 token 片段一帧——前端逐帧拼接就是打字机效果。 */
public record AssistantAgentEvent(String id, String type, String data) implements AgentEvent {
    @Override
    public Message getMessage() {
        return null;
    }
}
```

`demo/demo05/platform/common/content/event/NotifyAgentEvent.java`（新建）：

```java
package demo.demo05.platform.common.content.event;

/** 控制通知帧：流级信号（收尾哨兵、错误说明等），载荷不是对话内容而是控制信息。 */
public record NotifyAgentEvent(String id, String type, String data) implements AgentEvent {
    @Override
    public Message getMessage() {
        return null;
    }
}
```

`demo/demo05/platform/common/content/content/TypeContent.java`（新建；绿地类）：

```java
package demo.demo05.platform.common.content.content;

/**
 * 帧类型枚举：type 字段的合法取值全集。
 * tool / tool_call 两值本篇未消费——05 篇工具服务化时作为工具事件帧启用（契约一次建满，不加只启用）。
 */
public enum TypeContent {
    user,       // 用户回显帧
    assistant,  // 助手增量帧
    tool,       // 工具结果帧（05 篇启用）
    tool_call,  // 工具调用帧（05 篇启用）
    notify      // 控制通知帧
}
```

`demo/demo05/platform/common/content/content/KeyContent.java`（新建；绿地类）：

```java
package demo.demo05.platform.common.content.content;

/**
 * 流协议常量：收尾哨兵与后续会话存储的键规范。
 * 哨兵为什么不用"最后一帧特殊 type"：前端只需判断 data==END 一个字符串，
 * 任何一帧丢了都能靠"超时未见 END"判流异常——协议判据只有一个，最不容易错。
 */
public class KeyContent {
    private static final String CHUNK_KEY = "demo05:%s:%s:%s";  // 键规范：机器人:会话:轮次（02 篇会话落库启用）
    private static final String END_KEY = "##END##";

    public static String getEnd() {
        return END_KEY;   // 收尾哨兵：notify 帧携带它 = 本轮对话流结束
    }

    public static String getChunkKey(String robotId, String sessionId, String runId) {
        return String.format(CHUNK_KEY, robotId, sessionId, runId);
    }
}
```

`demo/demo05/platform/common/content/req/ChatReq.java`（已在你盘上——确认与文档一致即可）：

```java
package demo.demo05.platform.common.content.req;

/** 对话请求契约：JSON 请求体按字段名自动反序列化进 record。 */
public record ChatReq(String robotId, String sessionId, String message) {
}
```

> 注意：`robotId` 本篇**只透传不消费**（v1 机器人写死）——但契约先立住，02 篇资产化时请求体零改动，这就是契约先行的红利。

再建装配与编排三件。

`demo/demo05/platform/common/config/ChatConfig.java`（已在你盘上——确认与文档一致即可）：

```java
package demo.demo05.platform.common.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 对话相关 Bean 的集中装配处：ChatClient 今天建，ChatMemory 步骤 3 加进来。 */
@Configuration
public class ChatConfig {

    /**
     * ChatClient：对话的统一门面。Builder 由自动配置按 yaml 的模型接入产出——
     * 换模型只改 yaml，代码零改动（03 篇网关接管后这条优势会被再次兑现）。
     */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}
```

`demo/demo05/platform/common/utils/IdUtils.java`（已在你盘上——确认与文档一致即可）：

```java
package demo.demo05.platform.common.utils;

import java.util.UUID;

/** 帧号生成器：去横线 UUID，一帧一个号，前端去重排序的坐标。 */
public class IdUtils {
    public static String createId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
```

`demo/demo05/platform/service/ChatService.java`（新建；绿地类）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.common.content.content.KeyContent;
import demo.demo05.platform.common.content.content.TypeContent;
import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.event.AssistantAgentEvent;
import demo.demo05.platform.common.content.event.NotifyAgentEvent;
import demo.demo05.platform.common.content.event.UserAgentEvent;
import demo.demo05.platform.common.content.req.ChatReq;
import demo.demo05.platform.common.utils.IdUtils;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/**
 * 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。
 * v1 的机器人写死在 ROBOT_SYSTEM 常量里——02 篇它变成 RobotStore 里的一行记录。
 */
@Service
public class ChatService {

    /**
     * v1 写死机器人：人设是一段字符串常量。
     * 为什么明知要改还这么写：先把"人设怎么进 prompt"这条链跑通，
     * 02 篇只把"常量"换成"查库"，链上其他代码一行不动——最小变更看差异最清楚。
     */
    private static final String ROBOT_SYSTEM = """
            你是"小五"，平台里的通用助手。回答简洁友好，用中文。
            """;

    private final ChatClient client;

    public ChatService(ChatClient client) {
        this.client = client;
    }

    /** 一轮对话 = 一条 SSE 流：回显帧 → 增量帧若干 → 收尾帧。 */
    public Flux<ServerSentEvent<AgentEvent>> chat(ChatReq req) {
        // ① 回显帧：流一开先告诉前端"我收到了什么"
        UserAgentEvent echo = new UserAgentEvent(
                IdUtils.createId(), TypeContent.user.name(), req.message());

        // ② 增量帧流：模型每吐一段 token，包成 assistant 帧往下走
        Flux<AgentEvent> reply = client.prompt()
                .system(ROBOT_SYSTEM)
                .user(req.message())
                .stream()
                .content()
                .map(token -> (AgentEvent) new AssistantAgentEvent(
                        IdUtils.createId(), TypeContent.assistant.name(), token));

        // ③ 收尾帧：notify + END 哨兵——前端见到它才知道"说完了"
        NotifyAgentEvent end = new NotifyAgentEvent(
                IdUtils.createId(), TypeContent.notify.name(), KeyContent.getEnd());

        // 三段 concat 成一条流，再统一包上 SSE 壳（WebFlux 据 ServerSentEvent 写 event-stream）
        return Flux.concat(Flux.just(echo), reply, Flux.just(end))
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
}
```

`demo/demo05/platform/controller/ChatController.java`（新建；目录名必须是 `controller/`——盘上对齐清单②）：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.req.ChatReq;
import demo.demo05.platform.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

/** 对话入口：最薄壳——只做参数接收与转发，业务全在 ChatService。 */
@RestController
@RequestMapping("/demo05")
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    /** produces 声明 SSE：前端用 EventSource/fetch-stream 逐帧收。 */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatReq req) {
        return chat.chat(req);
    }
}
```

**✅ 立即验证**：

```bash
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"r-demo","sessionId":"s1","message":"你好，介绍一下你自己"}'
# 预期输出（SSE 逐帧，assistant 帧数量随回答长度不定）：
# data:{"id":"3f2a…","type":"user","data":"你好，介绍一下你自己"}
# data:{"id":"5b8c…","type":"assistant","data":"你好"}
# data:{"id":"7d1e…","type":"assistant","data":"！"}
# data:{"id":"91aa…","type":"assistant","data":"我是"}
# …（逐帧吐字）…
# data:{"id":"c0d2…","type":"notify","data":"##END##"}
```

失败排查：连接挂起无输出 → 看 应用日志是否有模型调用异常（Key 未配/网络不通，`DEEPSEEK_API_KEY` 环境变量确认）；`data:` 里带 `"message":null` → 盘上对齐清单①没做（`AgentEvent` 补 `@JsonIgnore`）。

### 步骤 3：会话记忆（连问两轮记得上一句）

**三问**：① 记忆是干什么的——让第二轮对话知道第一轮说了什么；② 为什么此刻需要——对话没有记忆就是失忆重启，会话（sessionId）字段也才第一次有了消费者；③ 为什么这么写——会话键用 `robotId + ":" + sessionId` 拼接：**机器人隔离从这里就埋下了**（同一 sessionId 在不同机器人下互不可见，这是 02 篇"会话挂机器人名下"的雏形）；记忆 advisor 必须显式挂——2.0.0 自动配置只装配 `ChatMemory` Bean，不自动挂 advisor（javap 实证），忘了挂 = 记忆静默失效且不报错，全项目最阴的坑。

`demo/demo05/platform/common/config/ChatConfig.java` **整类替换为**（新增 `ChatMemory` Bean）：

```java
package demo.demo05.platform.common.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 对话相关 Bean 的集中装配处。 */
@Configuration
public class ChatConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }

    // ★ 本步新增：会话记忆 Bean——内存仓库 + 滑动窗口（只留最近 20 条，防上下文无限膨胀）
    // 2.0.0 官方仓库只有 InMemory 形态（javap 实证）；生产态换持久化仓库时只换这里（10 篇）
    @Bean
    public ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(20)
                .build();
    }
}
```

`demo/demo05/platform/service/ChatService.java` **整类替换为**（注入 `ChatMemory` + 显式挂记忆 advisor + 传会话键；其余与步骤 2 一致）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.common.content.content.KeyContent;
import demo.demo05.platform.common.content.content.TypeContent;
import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.event.AssistantAgentEvent;
import demo.demo05.platform.common.content.event.NotifyAgentEvent;
import demo.demo05.platform.common.content.event.UserAgentEvent;
import demo.demo05.platform.common.content.req.ChatReq;
import demo.demo05.platform.common.utils.IdUtils;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private static final String ROBOT_SYSTEM = """
            你是"小五"，平台里的通用助手。回答简洁友好，用中文。
            """;

    private final ChatClient client;
    // ★ 本步新增：会话记忆依赖（步骤 2 的版本只有 client 一个字段）
    private final ChatMemory memory;

    // ★ 本步修改：构造器追加第 2 参 memory（步骤 2 只有 client 一个参数）
    public ChatService(ChatClient client, ChatMemory memory) {
        this.client = client;
        this.memory = memory;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(ChatReq req) {
        UserAgentEvent echo = new UserAgentEvent(
                IdUtils.createId(), TypeContent.user.name(), req.message());

        Flux<AgentEvent> reply = client.prompt()
                // ★ 本步新增：advisors(...) + param(...) 块——把记忆 advisor 挂到请求链并传会话键
                .advisors(advisor -> advisor
                        // ⚠ 记忆 advisor 必须显式挂：2.0.0 自动配置只装配 ChatMemory Bean，
                        // 不自动挂 MessageChatMemoryAdvisor——忘了挂，记忆静默失效且不报错
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        // CONVERSATION_ID 是 advisor 间约定的参数名：记忆 advisor 按它读写历史。
                        // 会话键 = 机器人:会话——同一会话号换台机器人就是两个记忆格（机器人隔离雏形）
                        .param(ChatMemory.CONVERSATION_ID,
                                req.robotId() + ":" + req.sessionId()))
                .system(ROBOT_SYSTEM)
                .user(req.message())
                .stream()
                .content()
                .map(token -> (AgentEvent) new AssistantAgentEvent(
                        IdUtils.createId(), TypeContent.assistant.name(), token));

        NotifyAgentEvent end = new NotifyAgentEvent(
                IdUtils.createId(), TypeContent.notify.name(), KeyContent.getEnd());

        return Flux.concat(Flux.just(echo), reply, Flux.just(end))
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
}
```

**✅ 立即验证**（两条 curl 连着发，第二条必须"记得"第一条）：

```bash
# ① 第一轮：告诉它一件事
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"r-demo","sessionId":"s-mem","message":"我叫小柒，记住我的名字"}'
# 预期输出（末帧）：
# data:{"id":"…","type":"notify","data":"##END##"}

# ② 第二轮：同一会话问它
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"r-demo","sessionId":"s-mem","message":"我叫什么名字？"}'
# 预期输出：assistant 帧拼接后出现"小柒"三个字（记得 = 记忆链路通）
# data:{"id":"…","type":"assistant","data":"小柒"} …
```

失败排查：第二轮答"你还没告诉我" → 记忆静默失效，九成是 `advisors(...)` 那行没抄（自动配置不会替你挂）；换了 `sessionId` 应当不记得——这是特性不是 bug（不同会话不同记忆格）。

### 步骤 4：第一件工具——TimeTools（@Tool 声明式）

**三问**：① 工具是干什么的——让模型能"动手"查它自己不知道的事（比如当前时间）；② 为什么此刻需要——机器人只会说话不会办事，工具是 05 篇工具仓库的前身，先把声明式形态立起来；③ 为什么这么写——`@Tool` 把名字/描述/入参 Schema 三件套压成注解参数，框架自动装填（手写 `ToolCallback` 是框架内部的活，抄一遍 05 篇还要推倒）；工具名显式指定且用中划线 `time-query`——自定义工具名会原样发给 OpenAI 兼容 API，各供应商校验 `^[a-zA-Z0-9_-]+$`，**禁止点号**（`time.query` 直接 400，实测教训）。

`demo/demo05/platform/tools/TimeTools.java`（新建；绿地类；目录 `tools/` 诞生——`*Tools` 固定后缀即目录）：

```java
package demo.demo05.platform.tools;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 时间工具组：@Tool 声明式首例。
 * 为什么 v1 只有一件：工具的"声明 → 装填 → 执行"链路一件就验得通，
 * 工具数量只是复制粘贴——链路通了，加工具是 05 篇的事。
 */
@Component
public class TimeTools {

    /**
     * 查当前时间。
     * name 显式指定（中划线层级）：工具名会原样作为 tools[].function.name 发给模型 API，
     * 供应商校验 ^[a-zA-Z0-9_-]+$——点号直接 400；description 是模型决定"用不用这个工具"的唯一依据，要写清边界。
     */
    @Tool(name = "time-query", description = "查询当前的日期与时间，当用户询问现在几点/今天日期时使用")
    public String getCurrentTime(
            // @ToolParam 只有 required/description 两个属性（2.0.0 实证）；
            // description 告诉模型这个参数填什么格式
            @ToolParam(required = false, description = "可选，时区如 Asia/Shanghai，不填默认系统时区")
            String zoneId) {
        LocalDateTime now = (zoneId == null || zoneId.isBlank())
                ? LocalDateTime.now()
                : LocalDateTime.now(java.time.ZoneId.of(zoneId));
        return now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }
}
```

`demo/demo05/platform/service/ChatService.java` **整类替换为**（挂载工具：内置机器人的工具名单先写成常量——02 篇它变成机器人记录上的 `tools` 字段）：

```java
package demo.demo05.platform.service;

import java.util.List;

import demo.demo05.platform.common.content.content.KeyContent;
import demo.demo05.platform.common.content.content.TypeContent;
import demo.demo05.platform.common.content.event.AgentEvent;
import demo.demo05.platform.common.content.event.AssistantAgentEvent;
import demo.demo05.platform.common.content.event.NotifyAgentEvent;
import demo.demo05.platform.common.content.event.UserAgentEvent;
import demo.demo05.platform.common.content.req.ChatReq;
import demo.demo05.platform.common.utils.IdUtils;
import demo.demo05.platform.tools.TimeTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    private static final String ROBOT_SYSTEM = """
            你是"小五"，平台里的通用助手。回答简洁友好，用中文。
            """;

    // ★ 本步新增：v1 内置机器人的工具名单——02 篇起改由机器人记录的 tools 字段提供
    private static final List<String> ROBOT_TOOLS = List.of("time-query");

    private final ChatClient client;
    private final ChatMemory memory;
    // ★ 本步新增：工具回调工厂——把 @Tool 类装填成框架可执行的 ToolCallback 列表
    private final MethodToolCallbackProvider toolProvider;

    // ★ 本步修改：构造器追加第 3 参 toolProvider（上一步只有 client 与 memory 两参）
    public ChatService(ChatClient client, ChatMemory memory,
                       MethodToolCallbackProvider toolProvider) {
        this.client = client;
        this.memory = memory;
        this.toolProvider = toolProvider;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(ChatReq req) {
        UserAgentEvent echo = new UserAgentEvent(
                IdUtils.createId(), TypeContent.user.name(), req.message());

        // ★ 本步修改：prompt 链上新增 .toolCallbacks(...)——把名单内工具的回调挂给模型
        List<ToolCallback> callbacks = toolProvider.getToolCallbacks();
        Flux<AgentEvent> reply = client.prompt()
                .advisors(advisor -> advisor
                        .advisors(MessageChatMemoryAdvisor.builder(memory).build())
                        .param(ChatMemory.CONVERSATION_ID,
                                req.robotId() + ":" + req.sessionId()))
                .system(ROBOT_SYSTEM)
                // 工具按名单过滤：模型只看得见挂载的工具——"挂了什么才能用什么"是全项目的工具纪律
                .toolCallbacks(callbacks.stream()
                        .filter(cb -> ROBOT_TOOLS.contains(cb.getToolDefinition().name()))
                        .toList())
                .user(req.message())
                .stream()
                .content()
                .map(token -> (AgentEvent) new AssistantAgentEvent(
                        IdUtils.createId(), TypeContent.assistant.name(), token));

        NotifyAgentEvent end = new NotifyAgentEvent(
                IdUtils.createId(), TypeContent.notify.name(), KeyContent.getEnd());

        return Flux.concat(Flux.just(echo), reply, Flux.just(end))
                .map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build());
    }
}
```

`demo/demo05/platform/common/config/ChatConfig.java` **整类替换为**（装配 `MethodToolCallbackProvider` Bean）：

```java
package demo.demo05.platform.common.config;

import demo.demo05.platform.tools.TimeTools;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 对话相关 Bean 的集中装配处。 */
@Configuration
public class ChatConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }

    @Bean
    public ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(20)
                .build();
    }

    // ★ 本步新增：工具回调工厂——扫过 @Tool 类，产出 MethodToolCallback 列表。
    // 为什么显式建这个 Bean：@Tool 类框架不会自动装填（2.0.0 实证），没人装填工具就是摆设
    @Bean
    public ToolCallbackProvider toolCallbackProvider(TimeTools timeTools) {
        return MethodToolCallbackProvider.builder().toolObjects(timeTools).build();
    }
}
```

**✅ 立即验证**：

```bash
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"r-demo","sessionId":"s-time","message":"现在几点了？"}'
# 预期输出：assistant 帧拼接后出现当前日期时间（如 2026-10-05 2X:XX）——
# 模型自己不知道时间，答对了 = 工具被真实调用
# data:{"id":"…","type":"assistant","data":"现在是"} … data:{"id":"…","type":"assistant","data":"2026-10-05 …"}
```

失败排查：回答"我无法获取实时时间" → 工具没挂上，查 `.toolCallbacks(...)` 那段与 `toolCallbackProvider` Bean；启动报 `NoToolCallbackProvider` 类错误 → `TimeTools` 忘了 `@Component`（扫不进容器）。

### 步骤 5：收口自查（冒烟 + 纪律清单）

**三问**：① 自查是干什么的——v1 交付前的最后一道闸；② 为什么此刻需要——四条链路（对话/记忆/工具/契约）各自验证过了，还要验证它们**同流不串**；③ 为什么这么写——冒烟按"验收标准表"逐条打勾，纪律清单是人工核对项（静态纪律 curl 验不了）。

```bash
# ① 基础对话冒烟
curl -s -o /dev/null -w "%{http_code}" -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"r-demo","sessionId":"s-x","message":"在吗"}'
# 预期输出：200

# ② 会话隔离冒烟：同一 sessionId 换 robotId，不该记得 s-mem 里的"小柒"
curl -N -X POST localhost:8081/demo05/chat \
  -H 'Content-Type: application/json' \
  -d '{"robotId":"r-other","sessionId":"s-mem","message":"我叫什么名字？"}'
# 预期输出：assistant 帧不含"小柒"（不知道 = 隔离生效）
```

**纪律清单**（人工核对）：

- [ ] 无手写 JSON 字符串：所有帧都是 record 经 Jackson 序列化产出，代码里搜不到拼 JSON 的 `"{\"`；
- [ ] 契约一类型一文件：`event/` 下 4 个文件、`content/` 下 2 个文件、`req/` 1 个文件；
- [ ] 工具名 `^[a-zA-Z0-9_-]+$`：无点号；
- [ ] Key 走环境变量：yaml 里搜不到明文 Key；
- [ ] 包间零依赖：v1 只有 platform 一个包（后续包出现后，此条变为"禁止 import 别包任何类"）。

## 4. 验收标准（v1 收口）

| # | 验收项 | 量化标准 | 验证方式 |
|---|--------|---------|---------|
| 1 | 对话闭环 | POST /demo05/chat 返回 SSE，三段帧序（user→assistant…→notify/END）完整 | 步骤 2 curl |
| 2 | 会话记忆 | 同一会话第二轮能复述第一轮事实 | 步骤 3 双 curl |
| 3 | 机器人隔离 | 同 sessionId 跨 robotId 记忆互不可见 | 步骤 5 冒烟② |
| 4 | 工具调用 | 问时间答出真实当前时间 | 步骤 4 curl |
| 5 | 契约稳定 | 请求体三字段（robotId/sessionId/message）02 篇零改动 | 02 篇对照 |

## 5. v1 的痛点（演进的真实驱动力）

| 痛点 | 现场 | 逼出哪一篇 |
|------|------|----------|
| 机器人 = 一段常量 | 换人设要改 `ChatService` 源码重编译——"改配置"与"改代码"不分 | 02 篇：机器人资产化（RobotStore + CRUD） |
| 机器人只有一个 | 想要第二个机器人 = 复制常量 + 改代码 | 02 篇：任何人自助创建 |
| 模型直连无计量 | 谁调了几次、烧多少 Token，日志里翻不到账 | 03 篇：LLM 网关独立 |
| 工具焊在本进程 | 模型直连 + 工具本地装填，出口散着收不拢 | 03/05 篇：网关 + 工具仓库 |

## 6. 合上书之前

**一句话收束**：v1 的价值不在"能对话"——Demo 早就能不能对话了——而在**链路的每一节都被契约钉住了位置**：入口、编排、记忆、工具各就各位，接下来的十一个版本全是往这些位置上"换更好的零件"，而不是重新盖房。

**合上书自测**（先答再看锚点）：

1. 为什么 `robotId` 字段 v1 不消费却先立进契约？（→ 步骤 2 注意块：契约先行的红利）
2. 记忆 advisor 忘挂会发生什么？会报错吗？（→ 步骤 3：静默失效，不报错）
3. 工具名为什么不能带点号？（→ 步骤 4：供应商校验 `^[a-zA-Z0-9_-]+$`，400）
4. 会话键 `robotId:sessionId` 埋下了哪条后续演进的伏笔？（→ 步骤 3：机器人隔离雏形）
5. v1 的四个"有意不管"，各自逼出了哪一篇？（→ §5 痛点表）

**下一钩子**：链路已通，机器人仍是常量。02 篇开场就是 v2 四问——`ROBOT_SYSTEM` 常量怎么变成 RobotStore 里的一行记录，`robots` 五个端点怎么让"任何人都能造机器人"从口号变成 curl 能打出来的事实。

## 变更史

- 2026-10-05 **场景整体重写**（用户自定义机器人平台）：v1 语义从"三条助手线合练"改为"对话主链路 + 写死机器人"（机器人资产化移至 02 篇）；事件契约改用你盘上的 `AgentEvent` 族（Assistant/User/Notify + TypeContent + KeyContent(END)）对齐实码基线；`ChatReq(robotId,sessionId,message)` 沿用盘上契约；会话键改为 `robotId:sessionId` 内联拼接（机器人隔离雏形）；§1.4 全景三图按新链路重画；盘上对齐清单三项（controlller 拼写 / @JsonIgnore / SessionDetail 空类）。旧"线卡制 v1"内容见 git 历史。
