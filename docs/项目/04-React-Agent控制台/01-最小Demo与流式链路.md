# 项目 04：React Agent 控制台 — 01-最小 Demo 搭建：双通道流式链路

> **定位**：从零搭起**参考后端**，跑通本项目最核心的骨架——**双通道流式链路**（一个通道只管"点火"启动生成并立即返回编号，另一个通道从 Redis Stream 逐帧读出文字）：`POST /demo04/chat` 冷流启动 + `GET /demo04/chat/stream` 观看流。本篇只有单会话、无历史、无落库、无工具——**刻意保持最小**（落库/记忆/观测在 02 篇，工具接入与拦截预案在 03 篇（TimeTools → 装饰器 → 挂管道三步），按 [00 §6.1] 依赖节奏引入）。**本篇是全项目「学习态」的锚点：后端一个包 `demo.demo04`、单应用、端口 8081、单 profile `demo04`**（profile = 一套运行配置套餐，名字与配置文件名逐字绑定；[00-需求分析与生产态架构 §6.2]）。前端由 08 篇统一生成，不进本篇。
>
> **本篇体量预告**：3 个步骤、4 次动手验证，专注约 25 分钟——每步抄完立刻 curl 看到表现，不会让你干读超过 5 分钟。
>
> **路线预告**（步骤 = 产出 → 验证出口；只读这一条线即可直接开工，卡住了再回正文细读）：
> - 步骤 1 建工程骨架 → 启动日志看到 `Netty started on port 8081`
> - 步骤 2 契约 11 文件定盘 → `mvn compile` 看到 `BUILD SUCCESS`
> - 步骤 3 双通道四件套接线（枢纽/装配/编排/薄壳）→ curl 三连：POST 秒回 runId、GET 逐帧吐信封、stop 后流提前终止
>
> 「遇到阻塞？→ [教程 01-WebFlux与响应式编程/00-WebFlux从零入门]、[教程 02-SpringAI核心机制/06-SSE流式通信]、[教程 01-WebFlux与响应式编程/08-跨服务流与RedisStreams背压]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

## 开场：一单外卖的旅程——本篇到底是做什么的

周一早上 9 点，你在控制台敲下一句"用一句话介绍你自己"，按下回车。三秒里，你的这句话跨过 HTTP 大门（`ChatController`），被前台调度（`ChatService`）登记造册，拿到一个 32 位的编号 runId——像外卖平台的订单号。此刻浏览器上立刻显示"已接单"，但后厨（DeepSeek）还在颠勺。

接下来的每一句生成，都从后厨穿过传菜口（Redis Stream）端到你面前的屏幕上——你看着字一个个蹦出来，像盯着出餐口的叫号屏。哪怕你中途刷新页面、断网三十秒，订单号还在：传菜口装了录像（**写入即持久**），重开屏幕能把你看漏的每一帧从头补给你。吃到一半不想吃了？按一下退单铃（停止链），后厨立刻熄火。

本篇的任务：把这条"点单—后厨—传菜口"的链路从零搭起来。先看一眼全景——三块场地、七个角色、六步旅程：

```mermaid
flowchart LR
    subgraph TABLE["你的餐桌 · 前端"]
        U["你：点单"]
        SCREEN["出餐口叫号屏<br/>盯着看菜一步步做好"]
    end
    subgraph SHOP["餐厅 · 后端"]
        WC["前台 ChatController<br/>接单 · 秒发小票"]
        S["调度 ChatService<br/>登记订单 · 点火后厨"]
        K["后厨 DeepSeek<br/>照单做菜（慢工细活）"]
    end
    subgraph PASS["传菜口 · 中转台"]
        BELT["传菜带 Redis Stream<br/>每好一道上一道 · 全程留档可回看"]
        BELL["退单铃 Pub/Sub<br/>一响全店都听得见"]
    end
    U -->|"① 点单，秒拿小票"| WC
    WC --> S
    S -->|"② 点火后厨，不等菜"| K
    K -->|"③ 每好一道就上"| BELT
    BELT -->|"④ 逐道端上桌"| SCREEN
    U -.->|"⑤ 不想要了，按铃"| BELL
    BELL -.->|"⑥ 找到那口灶，熄火"| K
    style TABLE fill:#e3f2fd
    style SHOP fill:#fff9c4
    style PASS fill:#e8f5e9
```

**角色对照表**（故事里的每样东西都是真实组件——通读一遍，后文代码里的名字就都不陌生了）：

| 故事里的东西 | 真实组件 | 它真正干什么 |
|---|---|---|
| 你的点单动作 | `POST /demo04/chat` | 只管"点火"：启动生成，立即返回 runId |
| 订单号 | `runId`（`IdUtils.createId()`） | 本轮生成的唯一编号，打开观看流的钥匙 |
| 出餐口显示屏 | Redis Stream（`chunk:{sessionId}:{runId}`） | 逐帧存下生成的每个增量，谁都能来读 |
| 后厨 | DeepSeek（`chat.prompt().stream()`） | 真正生成文字的模型调用（"冷流"，后台跑） |
| 传菜员 | `ChatService.doChat` 的 `write` | 后厨每出一句话，就写一帧进屏幕 |
| "出餐完毕"的铃 | END 哨兵（`##END##`） | 屏幕读到它，就知道这一单结束了 |
| 前台登记簿 | 句柄表（`runners` Map） | 记着哪些单还在做，退单铃响了好找人 |
| 退单铃 | 停止链（Pub/Sub `semaphore:control:stop`） | 广播"别做了"，谁拿着句柄谁熄火 |
| 菜单 | 契约（`content/dto/` 9 文件 + `content/` 常量 2 文件） | 前后端都认的字段格式，一次定盘 |

> **类比到此为止**：外卖单号丢了就取不了餐，runId 丢了却能凭会话查回；餐厅的叫号屏看一眼就过，Redis Stream 是带录像的——这两处，我们要建的系统比餐厅更可靠，而这正是本篇要亲手做出来的部分。

**核心转念**：直觉上，"聊天"就该是一个请求挂着一条连接，从问到答一条道走完（大多数 SSE 教材也这么教）。但这套直觉在这里会翻车：**连接是易碎品**——代理超时掐它、用户刷新杀它、网络一抖断它；而分钟级的 LLM 生成，恰恰是最需要"活得久"的任务。把易碎品和长任务绑在一起，就是下一节的三个死穴。所以本篇最重要的一个转念是：**易碎的只配点火，耐藏的才配观看——点火归 POST，观看归流。**

**一问自查**：为什么 POST 不直接把回答流回来，而要先返回一个 runId？（答不上 → 往下读 §1 第一段：连接的三个死穴。）

---

## 1. 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一条能跑的对话链路：HTTP 进消息 → 后端调 LLM → SSE 事件流出（curl 逐帧可验），且**能停止** |
| **影响了哪些模块** | 全部（这是地基，无历史包袱） |
| **架构如何演进** | 双通道：`ChatController`（三端点薄壳）→ `ChatService`（编排）→ `ChatClient.stream()` 冷流写入 `RedisUtils` → 观看流订阅端逐帧读出 |
| **上一版痛点是什么** | **首迭代豁免**——v0 是起点，痛点是**将要暴露的**（§6） |

**为什么是双通道，而不是 POST 直接回 SSE**：生成是一段分钟级的长任务，POST 连接挂着等有三个死穴——连接超时被掐、断线后内容全丢、无法第二个窗口看同一轮进度。拆成两通道后：POST 只负责"启动"，立即返回 runId；观看流是 Redis Stream 的订阅端——**写入即持久**，断线重连从头读不丢帧，停止信号也有了抓手（dispose 冷流句柄）。观看端为什么非得是 Redis Stream 这种持久结构，而不是后端攒个内存队列等前端来取？——内存攒的帧进程一重启就蒸发，断线补看立刻成空话，"写入即持久"四个字就是它入选的核心理由（完整备选清单见 ADR 04-02）。这就是开场故事的转念：后厨不能站在你桌边颠勺——把易碎的连接解放出来，让带录像的屏幕承担展示，服务员（连接）也就不用站到腿软了。

**顺带定下观看通道的传输形态——为什么是 SSE 而不是 WebSocket**：观看是纯单向推送（服务端→前端逐帧下发），SSE 借 HTTP 原生流就能表达，断线重连还是浏览器白送的能力；WebSocket 的全双工在这里没有消费方，却要多背一层连接管理与协议升级。哪天真出现"服务端要向所有在线页面主动推实时事件"这类双向需求，再按 [09-ADR架构决策记录 演练 2] 的路径升级不迟。

**本篇两条纪律**（贯穿全项目）：

① **契约先于消费**：`demo.demo04.content.dto` 契约域在步骤 2 **一次建满 9 个文件**（`AgentEvent` 空接口 + 6 事件 record + `StreamEvent` 信封 + `ChatReq` + `Result`，[00 §6.5]）——事件 record 是纯数据协议，一次定盘让"改协议"成为显式设计决策；唯一扩员是 08 篇的 `ErrorNoticeEvent`（role 复用 error）。

② **零提前（代码）**：除契约外，类/字段/依赖只在被用到的那一步出现。本篇后端不接记忆与工具——记忆是 02 篇的事，工具是 03 篇的事。

**本篇结束时你会建成的结构总览**（代码按步骤逐步出现，不要提前抄）：

```
demo.demo04/
├── ApplicationDemo04.java       # 步骤 1：启动类，放包根让组件扫描覆盖全部子包（盘上已有）
├── controller/                  # 第一层：*Controller 固定后缀（端点薄壳）
│   └── ChatController.java      # 步骤 3：POST chat / GET stream / GET stop 三端点（盘上已有）
├── service/                     # 第一层：*Service 固定后缀（编排主类）
│   └── ChatService.java         # 步骤 3：chat/stream/stop + doChat 冷流写入（盘上已有 → 02/04/07/08 增量演化）
├── config/                      # 第一层：*Config 固定后缀（装配）
│   ├── ChatConfig.java          # 步骤 3：ChatClient Bean 统一装配点（盘上已有 → 02 挂 advisor 与工具管道）
│   └── advisor/                 # 第二层：ChatClient 管道附件（02 篇）
│       ├── HistoryAdvisor.java          # 聚合入库 + 半截兜底（02·步9）
│       └── ToolCallingHistoryManager.java  # 工具事件双写装饰器（03·步2）
├── content/                     # 语义域聚合：常量 + 契约 + 工具类（步骤 2）
│   ├── KeyContent.java          # chunk/runner key 模板 + 停止频道 + END 哨兵
│   ├── RoleContent.java         # role 判别器词汇表（user/assistant/tool/event/stop/error/tool_call）
│   ├── dto/                     # 契约域：一类型一文件（步骤 2，全部盘上已有）
│   │   ├── AgentEvent.java      # 空接口——事件族标记（判别器外置，无 sealed 无注解）
│   │   ├── UserAgentEvent.java  # record(content) + toMessage()（02 篇起消费）
│   │   ├── AssistantAgentEvent.java / StopAgentEvent.java / ErrorAgentEvent.java
│   │   ├── ToolCallAgentEvent.java / ToolAgentEvent.java
│   │   ├── StreamEvent.java     # SSE 信封 record(content, type)
│   │   ├── ChatReq.java         # 请求体 record(sessionId, content)
│   │   └── Result.java          # 统一响应体（code/message/data）
│   └── utils/                   # 第一层：*Utils 固定后缀
│       ├── IdUtils.java         # 步骤 3：去横线 UUID
│       └── RedisUtils.java      # 步骤 3：观看流写读 + 停止信号 + 句柄表（本篇的枢纽）
```

> **前端不在本篇**（[CLAUDE.md 前端分工铁律]）：前端在 08 篇收官统一生成一次；本结构树只含你手写的后端——**你手写的每一步都用 curl 立即看到它的表现**。

## 2. 动手前：工程基线确认（2 分钟）

开店前先盘店——灶台（JDK/Maven）、煤气（Redis）、供货渠道（DeepSeek key）三样都在，后面才不会炒到一半熄火：

- 本机已装 JDK 21，Maven 可用；Redis 已在 6379 运行（`docker ps` 查容器，或本机服务）
- 参考后端工程已按 [00 §6.1] 建好 `pom.xml`（spring-boot-starter-parent 4.1.0 + spring-ai-bom 2.0.0 + webflux + spring-ai-starter-model-openai + **data-redis-reactive**——观看流依赖在起步即引入）
- `DEEPSEEK_API_KEY`、`REDIS_HOST`、`REDIS_PASSWORD` 已准备（不落明文，走 `.env`）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：工程骨架跑起来——启动日志看到 Netty started on port 8081（进度 1/3——先把店开起来）

你已经完成了：读了开场故事，知道要建什么。现在动第一锹。

**为什么**：后端配置用**两段式**——`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo04.yaml`。**profile 名必须与配置文件名逐字一致**，否则配置整份不生效。启动类放包根 `demo.demo04`，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = Bean 全失踪，单工程多包组织最常见翻车点）。前端工程整体推迟到 08 篇统一生成（零提前的极致形态）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]   # 密钥走 .env，不落明文
  profiles:
    active: demo04                            # 与 application-demo04.yaml 文件名逐字自洽
```

`src/main/resources/application-demo04.yaml`（业务配置，新建——01 形态：AI 段 + Redis 段；datasource 段 02 篇增量）：

```yaml
server:
  port: 8081
spring:
  web:
    resources:
      # 前端构建产物直出此目录（08 篇统一生成后 build 到这里），Boot 单进程同源托管；
      # 学习态直读 classpath 内目录，改产物后重启即生效
      static-locations: classpath:/statics/demo04/
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-v4-flash
        # 注意：OpenAiChatProperties 没有 timeout 属性（本地 2.0.0 jar javap 实证），
        # 写了也会被 Boot 静默忽略——不要在这里配超时
  data:
    redis:                                        # 观看流与停止信号的存储（本篇起步即用）
      port: 6379
      host: ${REDIS_HOST}
      password: ${REDIS_PASSWORD}
```

`demo/demo04/ApplicationDemo04.java`：

```java
package demo.demo04;

// 入口装置：起容器、起 Netty
import org.springframework.boot.SpringApplication;
// 三合一注解的来源包（自动配置+组件扫描+配置类）
import org.springframework.boot.autoconfigure.SpringBootApplication;

// 打在包根上 = 组件扫描覆盖 demo.demo04 全子树（放错包 = 所有 Bean 失踪）
// 命名规则 ApplicationDemoXX：包根 + 类名是全项目的两条命名锚点
@SpringBootApplication
public class ApplicationDemo04 {

    /** 整个进程的起点：run() 返回时应用已就绪（Netty 已监听 8081）。 */
    static void main(String[] args) {
        // 传类对象：Spring 据此推断出扫描根 = demo.demo04
        SpringApplication.run(ApplicationDemo04.class, args);
        // 主方法到这结束——启动类不写任何业务
    }
}
```

> 放错层级会怎样：把本类挪进 `demo.demo04.config` 之类的子包，扫描根就缩成那个子包，`controller/`、`service/` 下的 Bean 全部失踪——而 Spring 报错的方式特别气人：它不会说"你把启动类放错地方了"，只会一脸无辜地喊"找不到 ChatService"，让你对着一个明明存在的类怀疑人生。

**✅ 立即验证**——**考考它能不能开张**：启动后 Netty 报 8081 就说明店门开了（端口不是默认的 8080，恰好证明你配的 profile 真的生效了）：

```bash
mvn spring-boot:run
```

预期启动日志：

```
Started ApplicationDemo04 in 2.3 seconds
Netty started on port 8081
```

#### 失败排查

端口还是 8080 → profile 没生效，检查 `active: demo04` 与文件名 `application-demo04.yaml` 是否逐字一致；Redis 连接报错 → 检查容器与 `.env` 占位。

---

### 步骤 2：契约菜单一次定盘——mvn compile 看到 BUILD SUCCESS（进度 2/3）

你已经完成了：店开张了（8081 在监听）。但菜单还没定——前后端各拼各的字符串，谁也不认识谁。这一步把 11 个契约文件一次定盘。

**为什么**：双通道里流动的每一帧都要回答两个问题——"这是什么内容"与"它是什么角色"。前者是**载荷**（chunk：纯文本或契约 JSON），后者是**判别器**（role）。没有契约，前后端就各拼各的字符串，协议漂移无法发现。**为什么此刻**：步骤 3 的流写读两端都要消费信封与角色枚举，契约必须先于流存在。

**★ v3 契约形态（判别器外置，[00 §6.5] ADR-3）**：`AgentEvent` 是**空接口**——没有 sealed、没有 `@JsonTypeInfo`。核心认知：这套体系里**不存在跨进程的多态反序列化**——

- **流读路径**：Redis Stream 每帧自带 `role` 字段，订阅端按它分发（信封的 `type`）；
- **DB 读路径**（02 篇起）：`history.role` 列就是判别器，重建时按 role 单态反序列化再 `toMessage()`；
- 所以 Jackson 多态注解与 sealed 穷尽在本体系**没有消费方**——判别信息天然外置在 role 上，契约 JSON 本体不需要携带 type。

**为什么是 9 个文件（不是 1 个）**：Java 规定**一个 `.java` 文件最多只能有一个 `public` 顶层类型，且文件名必须与它同名**（[00 §6.2.1] 落位说明③）。契约要跨包被 `service/` 消费，每个类型都得是 `public`——全塞一个文件要么编译不过（都 public），要么跨包不可见（降包私有，消费方报"找不到符号"，报错还很有误导性）。代价是多几个文件，换来的是单类型单文件、加类型只新建文件。

"判别器外置"用一张图看谁携带判别信息——契约本体素净，两条读路径各从身边拿判别器：

```mermaid
flowchart LR
    C["契约 JSON：素净<br/>只装业务字段，不背身份标签"]
    S["流读路径（本篇）<br/>每一帧自带 role 字段"]
    D["库读路径（02 篇）<br/>每一行自带 role 列"]
    FE["信封 type<br/>前端照 type 分发渲染"]
    TM["按 role 认出角色<br/>重建为 SDK 消息"]
    C --> S
    C --> D
    S -->|"role 喂给信封 type"| FE
    D -->|"role 判别角色"| TM
    style C fill:#fff9c4
    style FE fill:#e3f2fd
    style TM fill:#e3f2fd
```

**① 新建 `demo/demo04/content/dto/AgentEvent.java`**（绿地类）：

```java
package demo.demo04.content.dto;

// 事件契约的族标记：一个空接口。
// 它不声明任何方法、不带任何注解——判别器外置在 role 列/字段上（见本步骤开头），
// 每个 record 用 implements 它的方式声明"我属于事件族"。
// 为什么还留着它：零成本的可读性标记 + 将来若出现真正的多态序列化需求，
// 演进路径是在这里加 @JsonTypeInfo 而不是改 6 个 record（接口级注解一处生效）
public interface AgentEvent {
}
```

**② 六个事件 record，各自一个文件**（绿地类；每个自带 `toMessage()`——**契约自己知道怎么变回 SDK 消息**，重建逻辑跟着数据走；02 篇历史重建时逐个消费）：

`demo/demo04/content/dto/UserAgentEvent.java`：

```java
package demo.demo04.content.dto;

import demo.demo04.content.dto.AgentEvent;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

// 用户消息事件：role=user。content 是用户原话。
// toMessage() 用 builder 重建 SDK 消息——record 是"可序列化形态"，
// SDK Message 是"模型可消费形态"，两者靠 toMessage() 单向转换
public record UserAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return UserMessage.builder()
                .text(content)
                .build();
    }
}
```

`demo/demo04/content/dto/AssistantAgentEvent.java`：

```java
package demo.demo04.content.dto;

import demo.demo04.content.dto.AgentEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

// 模型回复事件：role=assistant。content 是聚合后的完整回答（不是增量）。
// 与流上的纯文本增量是两个形态：流给前端拼字，库里的 JSON 给历史重建——各读各的
public record AssistantAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return AssistantMessage.builder()
                .content(content)
                .build();
    }
}
```

`demo/demo04/content/dto/StopAgentEvent.java`：

```java
package demo.demo04.content.dto;

import demo.demo04.content.dto.AgentEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

// 停止半截事件：role=stop。用户主动停止时已生成的半截话，
// 重建为 AssistantMessage 喂回模型——模型知道"自己之前说到哪"，续答不突兀
public record StopAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return AssistantMessage.builder()
                .content(content)
                .build();
    }
}
```

`demo/demo04/content/dto/ErrorAgentEvent.java`：

```java
package demo.demo04.content.dto;

import demo.demo04.content.dto.AgentEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

// 异常半截事件：role=error。生成中抛错时已生成的半截话，
// 与 StopAgentEvent 同语义：半截也是历史，模型有权知道
public record ErrorAgentEvent(String content) implements AgentEvent {
    public Message toMessage() {
        return AssistantMessage.builder()
                .content(content)
                .build();
    }
}
```

`demo/demo04/content/dto/ToolCallAgentEvent.java`：

```java
package demo.demo04.content.dto;

import demo.demo04.content.dto.AgentEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

import java.util.List;

// 工具调用请求事件：role=tool_call。模型想调什么工具（意图侧）。
// ★ 组件 List<AssistantMessage.ToolCall> 直接复用 SDK 类型：
//   ToolCall(id, type, name, arguments) 四字段与协议逐字段 1:1——
//   尤其 type="function" 绝不能丢，丢了 DeepSeek 直接 400 拒收整个消息列表（历史教训）
public record ToolCallAgentEvent(List<AssistantMessage.ToolCall> calls) implements AgentEvent {
    public Message toMessage() {
        return AssistantMessage.builder()
                .toolCalls(calls)
                .build();
    }
}
```

`demo/demo04/content/dto/ToolAgentEvent.java`：

```java
package demo.demo04.content.dto;

import demo.demo04.content.dto.AgentEvent;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.List;

// 工具执行结果事件：role=tool。工具跑完的返回（结果侧）。
// 与 tool_call 靠 callId 配对：二者必须成对入库，历史重建才合法
public record ToolAgentEvent(List<ToolResponseMessage.ToolResponse> responses) implements AgentEvent {
    public Message toMessage() {
        return ToolResponseMessage.builder()
                .responses(responses)
                .build();
    }
}
```

**③ 新建 `demo/demo04/content/dto/StreamEvent.java`**（SSE 信封——双通道流上真正飞的东西）：

```java
package demo.demo04.content.dto;

// SSE 信封：观看流每一帧的线格式 = {"content":"<载荷>","type":"<role>"}。
// content = 载荷字符串（assistant 帧是纯文本增量；tool_call/tool/event 帧是契约 JSON 串）；
// type    = 判别器（RoleContent 的 name），前端按它分发渲染。
// ★ 组件顺序即构造器位置传参顺序——new StreamEvent(chunk, role)，别写反
public record StreamEvent(String content, String type) {
}
```

**中场歇口气，一问自查**：为什么 `AgentEvent` 是个空接口、连一个方法都不声明？（答不上 → 回看本步骤开头"★ v3 契约形态"：判别信息由 role 外置承担，接口只当"族标记"；真出现多态序列化需求时，它才是 `@JsonTypeInfo` 的落点。）

**④ 新建 `demo/demo04/content/dto/ChatReq.java` 与 `demo/demo04/content/dto/Result.java`**（绿地类）：

```java
package demo.demo04.content.dto;

// 发起对话的请求体：sessionId 是流 key 的命名空间（本篇不落库，02 篇才长出会话实体）
public record ChatReq(String sessionId, String content) {
}
```

```java
package demo.demo04.content.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

// 统一响应体：code=200 成功；非 200 看 message。
// NON_NULL：data 为 null 时不出现在 JSON 里，响应更干净
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Result<T> {
    private int code;
    private String message;
    private T data;

    public static <T> Result<T> success(T data) {
        Result<T> r = new Result<>();
        r.setCode(200);
        r.setData(data);
        return r;
    }

    public static <T> Result<T> success(int code, T data) {
        Result<T> r = new Result<>();
        r.setCode(code);
        r.setData(data);
        return r;
    }

    // private：本项目学习态尚无对外错误出口（保持 private）
    private static <T> Result<T> error(int code, String message) {
        Result<T> r = new Result<>();
        r.setCode(code);
        r.setMessage(message);
        return r;
    }
}
```

**⑤ 新建 `demo/demo04/content/KeyContent.java` 与 `demo/demo04/content/RoleContent.java`**（判别器词汇表与 key 模板——常量域）：

```java
package demo.demo04.content;

// Redis key 模板与协议哨兵：集中一处，杜绝散落的字符串拼接
public class KeyContent {
    // 观看流 key：chunk:{sessionId}:{runId}——一轮一条流，互不串台
    public static final String CHUNK_KEY = "chunk:%s:%s";
    // 句柄表 key（本地 Map 的键格式，不是 Redis key）：停止链按它定位 Disposable
    public static final String RUNNER_KEY = "runner:%s:%s";
    // 停止信号的 Pub/Sub 频道：值 = runner key，跨连接广播停止意图
    public static final String STOP_SEMAPHORE = "semaphore:control:stop";
    // 结束哨兵：观看流读到 content==它即收口（哨兵帧本身被 filter 剔除，不到前端）
    public static final String END_KEY = "##END##";
}
```

```java
package demo.demo04.content;

// role 判别器词汇表：Redis Stream 帧的 role 字段与 DB history 表的 role 列共用这一套值。
// 一次定盘的理由与契约相同：判别词表是协议的一部分，后续若新增 role 属显式决策。
// 本篇消费 assistant（正文帧与 END 哨兵载体）；
// 其余值随各自迭代消费：user/tool_call/tool/stop/error 在 02，event 在 02/04
public enum RoleContent {
    user,
    assistant,
    tool,
    event,
    stop,
    error,
    tool_call
}
```

**✅ 立即验证**——**让契约自证清白**：11 个文件全落盘后编译，看到 `BUILD SUCCESS` 就意味着这份前后端共用的菜单定盘了（顺便，这也是今天第一次可以合理地喝口水）：

```bash
mvn compile
# 预期输出末行：
# BUILD SUCCESS
```

#### 失败排查

`AgentEvent` 相关报"找不到符号" → 哪个 record 忘了 `implements AgentEvent`；`Message`/`AssistantMessage` 编译错 → spring-ai-starter-model-openai 依赖没进 pom（[00 §6.1]）。

---

### 步骤 3：双通道对话闭环——curl 三连看到 runId 秒回、SSE 逐帧、退单即停（进度 3/3）

你已经完成了：店开了（步骤 1）、菜单定了（步骤 2）。这一步把后厨、传菜口、前台、薄壳门面一次性接起来，然后立刻点第一单。

**为什么**：四个角色各司其职——`RedisUtils` 是双通道的**枢纽**（写端把 chunk 追加进 Redis Stream，读端从流头订阅到 END 哨兵；句柄表让停止信号有抓手）；`ChatConfig` 是 ChatClient 的统一装配点（**为什么单独建它**：怎么造 client 是全应用级决策，收在一个 `@Bean` 方法里，后续迭代只改这一处）；`ChatService` 持有编排业务（启动冷流、转发订阅、转发停止）；`ChatController` 是最薄壳（只做参数接收与转发）。**为什么这么写**：① 业务类注入 `ChatClient` 而不是 `Builder`——装配决策归 `ChatConfig`；② `write` 里 `add(...).subscribe()` 是**写端自订阅**——冷流在后台跑，没人等它的返回值，写流是副作用；③ 读端 `takeUntil(END)` + `filter(非 END)`——哨兵负责"何时收口"，但哨兵本身不该到前端。

读码前先猜一处：流读到 END 收口后，这条 `chunk:{sessionId}:{runId}` 在 Redis 里的下场是什么？谁负责清理？——心里有答案了再往下读，对照你的猜想和代码是否同一行。

往下读 `RedisUtils` 代码前，先点破一句只活在注释里的妙处：读端 `doOnComplete` 里有一行 `redis.delete(key)`——**最后一个观看者负责收尸**。流读到 END 就算散场，这条 key 再没人需要，谁读到收口谁顺手把它删掉，Redis 里不留一地瓜子皮。没有这行，每个看过的流 key 都会躺到 TTL 过期才被清，白白占着内存。

停止链也先在脑子里放一遍再读代码——它的精髓是**广播而不是点对点**：多实例部署下，按退单铃的你不一定连着持有句柄的那个节点，所以信号进 Pub/Sub 频道喊一嗓子，谁拿着句柄谁动手。广播的载体就用 Redis 自带的 Pub/Sub——Redis 本就为观看流坐在栈内，停止链不为此多引一个依赖；消息队列当然也能干广播的活，但那是用一个重依赖去换人家免费给的能力，栈内已有就不外求。另外，听广播的耳朵必须打不聋——订阅一旦断了停止链就全店失聪，所以监听端带指数退避无限重试自愈（你读代码时会看到那行 `retryWhen`）：

```mermaid
sequenceDiagram
    participant U as 你（想撤单）
    participant W as 前台（stop 端点）
    participant P as 店内广播（Pub/Sub）
    participant L as 经理（句柄持有者）
    participant K as 后厨（冷流）

    U->>W: ① 报小票号：这道菜不做了
    W->>P: ② 广播全店：这单撤了
    P-->>L: ③ 登记簿里有这单的经理响应
    L->>L: ④ 登记销号（防重复撤单）
    L->>K: ⑤ 熄火停菜
    K-->>L: ⑥ 传菜口宣布"本单到此"，收尾
    Note over P,K: 为什么广播不点对点：你不知道这单<br/>在哪家分店做——广播保证喊得应
```

链路全景（本步验证的就是这条线）：

```mermaid
sequenceDiagram
    participant FE as 前端（观看流）
    participant C as ChatController
    participant S as ChatService
    participant R as RedisUtils
    participant M as DeepSeek

    FE->>C: ① POST /demo04/chat {sessionId, content}
    C->>S: ② chat(sessionId, content)
    S->>S: runId = IdUtils.createId()
    S->>M: ③ prompt().user(content).stream().content()（点火）
    Note over S: 冷流后台运行，subscribe() 立即返回
    S->>R: addRunner(runId, disposable 句柄)
    S-->>FE: {"code":200,"data":"<runId>"}
    FE->>C: ④ GET /demo04/chat/stream?sessionId&runId
    C->>R: subscribe(fromStart + END 哨兵)
    loop ⑤ 逐增量（后厨出餐，传菜员写帧）
        M-->>S: chunk 文本
        S->>R: write(chunk, role=assistant)
        R-->>FE: data:{"content":"你","type":"assistant"}
    end
    S->>R: ⑥ writeEnd(END 哨兵 + TTL 10 分钟)
    R-->>FE: END → 流正常终止
```

`demo/demo04/content/utils/IdUtils.java`（绿地类）：

```java
package demo.demo04.content.utils;

import java.util.UUID;

// id 工厂：去横线 UUID——32 位定长、URL 安全、做 Redis key 片段无转义负担
public class IdUtils {
    public static String createId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
```

`demo/demo04/content/utils/RedisUtils.java`（绿地类，本篇枢纽——整类一次落盘；`JsonUtils` 02 篇才引入，本类不依赖它）：

```java
package demo.demo04.content.utils;

import demo.demo04.content.KeyContent;
import demo.demo04.content.RoleContent;
import demo.demo04.content.dto.StreamEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// 双通道枢纽：写端（write/writeEnd）、读端（subscribe）、停止链（stopRunner/listenStop/句柄表）。
// 为什么 ConcurrentHashMap：多个请求共享本单例，普通 HashMap 并发写会丢更新甚至死循环
@Component
public class RedisUtils {
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;
    // 运行中生成流的句柄表：key=runner:{sessionId}:{runId}，value=Disposable。
    // 这是"执行中"的瞬时状态——进程没了它就该消失，控制面真相（会话/台账）在 DB，不在这里
    private final Map<String, Disposable> runners = new ConcurrentHashMap<>();

    public RedisUtils(ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.redis = redis;
        this.factory = factory;
    }

    @PostConstruct
    public void listenStop() {
        // 开始监听停止信号：Pub/Sub 频道收到 runner key → 找到句柄并 dispose
        redis.listenToChannel(KeyContent.STOP_SEMAPHORE)
                .map(ReactiveSubscription.Message::getMessage)
                // 断连后指数退避无限重试重订阅——订阅断了停止链就聋了，必须自愈
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(3)))
                .subscribe(this::removeRunner);
    }

    /**
     * 优雅关机收尾：进程退出前，对本实例所有运行中的生成流做与"用户停止"等价的收尾。
     *
     * @PreDestroy 跑在容器关闭线程上（不是 EventLoop），这里 block() 合法且必要——
     * 必须确保 END 帧落盘后进程才退出；日常请求路径仍然禁止 block
     */
    @PreDestroy
    public void onShutdown() {
        runners.values().forEach(Disposable::dispose);
    }

    // 写端：把一帧追加进观看流。add(...).subscribe() 是写端自订阅——
    // 冷流在后台跑没人等返回值，写流是副作用；帧只带 role+chunk 两个字段（信封的原料）
    public void write(String chunk, String role, String sessionId, String runId) {
        String key = getChunkKey(sessionId, runId);
        redis.opsForStream()
                .add(key, Map.of("role", role, "chunk", chunk))
                .subscribe();
    }

    // 写端收口：END 哨兵帧（role 借 assistant 载体，读端只认 content）+ 10 分钟 TTL。
    // TTL 是防泄漏：观看者断线没读完，流 key 也不能永远躺在 Redis 里
    public void writeEnd(String sessionId, String runId) {
        String key = getChunkKey(sessionId, runId);
        redis.opsForStream()
                .add(key, Map.of("role", RoleContent.assistant.name(), "chunk", KeyContent.END_KEY))
                .subscribe();
        // redis中删除stream
        redis.expire(key, Duration.ofMinutes(10)).subscribe();
    }

    // 读端：从流头订阅到 END 收口。fromStart=断线重连也能完整重放（写入即持久）；
    // takeUntil(END)=读到哨兵即正常完成；filter=哨兵帧本身不透传给前端；
    // timeout=冷流崩了没写 END 时读端不至于永远挂着；读完删 key=最后一个观看者负责收尸
    public Flux<StreamEvent> subscribe(String sessionId, String runId) {
        String key = getChunkKey(sessionId, runId);
        return StreamReceiver.create(factory)
                .receive(StreamOffset.fromStart(key))
                .map(chunk -> new StreamEvent(chunk.getValue().get("chunk"), chunk.getValue().get("role")))
                .takeUntil(event -> KeyContent.END_KEY.equals(event.content()))
                .filter(event -> !KeyContent.END_KEY.equals(event.content()))
                .doOnComplete(() -> redis.delete(key).subscribe())
                .timeout(Duration.ofSeconds(30), Flux.error(new Exception("30s 内没有接口响应")));
    }

    /**
     * 添加到本地队列中
     */
    public void addRunner(String sessionId, String runId, Disposable disposable) {
        runners.put(getRunnerKey(sessionId, runId), disposable);
    }

    /**
     * 发送停止信号：不直接 dispose——信号走 Pub/Sub 广播，
     * 哪个实例持有句柄哪个实例执行（多实例部署下用户不一定连着同一个节点）
     */
    public void stopRunner(String sessionId, String runId) {
        redis.convertAndSend(KeyContent.STOP_SEMAPHORE, getRunnerKey(sessionId, runId)).subscribe();
    }

    // 停止链终点：移除并 dispose。isDisposed 复查防重复 dispose 抛异常
    public void removeRunner(String key) {
        Disposable disposable = runners.remove(key);
        if (ObjectUtils.isEmpty(disposable) || disposable.isDisposed()) {
            return;
        }
        disposable.dispose();
    }

    public void removeRunner(String sessionId, String runId) {
        Disposable disposable = runners.remove(getRunnerKey(sessionId, runId));
        if (ObjectUtils.isEmpty(disposable) || disposable.isDisposed()) {
            return;
        }
        disposable.dispose();
    }

    private String getRunnerKey(String sessionId, String runId) {
        return String.format(KeyContent.RUNNER_KEY, sessionId, runId);
    }

    private String getChunkKey(String sessionId, String runId) {
        return String.format(KeyContent.CHUNK_KEY, sessionId, runId);
    }
}
```

`demo/demo04/config/ChatConfig.java`（新建——v1 只有"造出 client"一件事；02 篇在此挂记忆 advisor、03 篇挂工具管道）：

```java
package demo.demo04.config;

// ChatClient 入口门面：Spring AI 的使用起点
import org.springframework.ai.chat.client.ChatClient;
// 装配两注解：@Configuration 声明配置类，@Bean 把方法返回值注册为容器单例
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ChatClient 统一装配点：全应用"怎么调模型"的决策都收在这一个 Bean 方法里
 * （挂 advisor、挂工具、选模型……），业务类只注入配好的 ChatClient。
 */
@Configuration
public class ChatConfig {

    /**
     * 参数注入的是自动配置好的 Builder（Spring AI 2.0.0 自动装配提供），拿它产出单例 client。
     * v1 零定制：默认模型/默认参数（模型名来自 application-demo04.yaml）；
     * 02 篇步骤 9 挂 HistoryAdvisor、03 篇步骤 3 挂工具管道——装配增量只改这一个方法
     */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        // v1 零定制直接产出；02 篇在这里挂 advisor
        return builder.build();
    }
}
```

`demo/demo04/service/ChatService.java`（单实现直接写类；v1 无历史无落库——02 篇增量加查历史/存 user/状态推进）：

```java
package demo.demo04.service;

import demo.demo04.content.RoleContent;
import demo.demo04.content.dto.StreamEvent;
import demo.demo04.content.utils.IdUtils;
import demo.demo04.content.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/** 对话编排：v1 全部对话逻辑所在（Controller 只转发）。 */
@Service
@Slf4j
public class ChatService {

    private final ChatClient chat;
    private final RedisUtils redis;

    // 构造器注入：字段 final，构造完就不会再变；手写构造器不用 Lombok（全项目习惯）
    public ChatService(ChatClient chat, RedisUtils redis) {
        this.chat = chat;
        this.redis = redis;
    }

    /**
     * 冷流启动：只负责"点火"并立即返回 runId——生成在后台跑，
     * 前端拿 runId 去 GET /stream 订阅观看流（双通道的分界线就在这行 return）
     */
    public String chat(String sessionId, String content) {
        String runId = IdUtils.createId();
        doChat(sessionId, content, runId);
        return runId;
    }

    /** 观看流转发：直接把 RedisUtils 的订阅 Flux 交给框架，本层不加逻辑 */
    public Flux<StreamEvent> stream(String sessionId, String runId) {
        return redis.subscribe(sessionId, runId);
    }

    /** 停止转发：真正的 dispose 在 RedisUtils 的停止链里 */
    public String stop(String sessionId, String runId) {
        redis.stopRunner(sessionId, runId);
        return runId;
    }

    /**
     * 冷流本体：声明式链——只是把"调模型→写流→收口"的流程描述出来，
     * subscribe() 被调用的那一刻才真正开始执行（响应式的"声明/执行分离"）
     */
    private void doChat(String sessionId, String content, String runId) {
        Disposable disposable = chat.prompt()
                // v1 无历史：只有本轮用户消息；02 篇在此前插入 .messages(getMessages(histories))
                .user(content)
                .stream()
                // Flux<String> 逐 token 增量（不是整段回答）
                .content()
                // 每个增量写进观看流：role=assistant——前端按信封 type 渲染正文
                .doOnNext(chunk -> redis.write(chunk, RoleContent.assistant.name(), sessionId, runId))
                .doOnCancel(() -> log.info("生成被停止，runId={}", runId))
                .doOnComplete(() -> log.info("生成完成，runId={}", runId))
                .doOnError(error -> log.error("生成失败，runId={}", runId, error))
                .doFinally(signal -> {
                    // 无论正常/停止/异常都要收口：END 哨兵让观看流不至于挂到 30s 超时
                    redis.writeEnd(sessionId, runId);
                    // 句柄出表：停止链的终点，防重复 dispose
                    redis.removeRunner(sessionId, runId);
                })
                .subscribe();

        // 点火后立刻登记句柄：stop 端点按 runner key 找到它
        redis.addRunner(sessionId, runId, disposable);
    }
}
```

`demo/demo04/controller/ChatController.java`（薄壳：只转发，业务在 service）。读这段代码前，先把注释里那句脆生生的纪律记牢——**薄壳只认识三样：请求体、信封、被调用的业务类**。哪天你在 controller 里写出了第四样（比如直接伸手摸 Redis），就该警惕：业务逻辑漏到壳里来了——壳漏了，三层架构就成了摆设：

```java
package demo.demo04.controller;

// 薄壳只认识三样：请求体、信封、被调用的业务类——出现第四样就该怀疑逻辑漏在壳里

import demo.demo04.content.dto.ChatReq;
import demo.demo04.content.dto.Result;
import demo.demo04.content.dto.StreamEvent;
import demo.demo04.service.ChatService;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

/** 对话入口：最薄壳，只做参数接收与转发。 */
@RestController
// 路由前缀统一带项目号（含前导斜杠），与同源托管的前端不撞车
@RequestMapping("/demo04/chat")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    // 冷流启动端点：返回 runId（Result 包装），不返回 SSE——流从观看通道走
    @PostMapping
    public Result<String> chat(@RequestBody ChatReq req) {
        String sessionId = req.sessionId();
        String content = req.content();
        return Result.success(service.chat(sessionId, content));
    }

    // 观看流端点：每个 StreamEvent 包成 SSE 帧（只带 data 行，id 行 04 篇才引入）
    @GetMapping("/stream")
    public Flux<ServerSentEvent<StreamEvent>> stream(@RequestParam("sessionId") String sessionId, @RequestParam("runId") String runId) {
        return service.stream(sessionId, runId)
                .map(event -> ServerSentEvent.<StreamEvent>builder()
                        .data(event).build());
    }

    // 停止端点：POST 语义上是写操作，但停止链走 Pub/Sub 用 GET 透传参数更直观（学习态取舍）
    @GetMapping("/stop")
    public Result<String> stop(String sessionId, String runId) {
        service.stop(sessionId, runId);
        return Result.success(runId);
    }
}
```

**✅ 立即验证**（三连——每连考一个能力）：

**第一连，考考它的接力**：点单是否立即拿小票（runId），而不是等菜做好？

```bash
curl -s -X POST http://localhost:8081/demo04/chat -H 'Content-Type: application/json' -d '{"sessionId":"s-1","content":"用一句话介绍你自己"}'
```
预期：`{"code":200,"message":null,"data":"<runId>"}`（32 位无横线十六进制）——注意这条命令**秒回**，后厨还在颠勺。

**第二连，来验验传菜口**。先猜：POST 秒回时后厨才刚开火，此刻凑到屏幕前，前几帧已经出锅了吗？这次订阅会不会扑空？——拿着小票去屏幕前，看字是不是一个个蹦出来：

```bash
curl -N "http://localhost:8081/demo04/chat/stream?sessionId=s-1&runId=<runId>"
```
预期 SSE 逐帧（内容因模型而异，**每帧两字段就是信封**），末帧后流终止：
```
data:{"content":"我","type":"assistant"}

data:{"content":"是","type":"assistant"}

data:{"content":"一个","type":"assistant"}
```

**第三连，考考它的服从性**：再点一单长任务，2 秒后按退单铃。先猜：已经生成的半截帧，会被一并撤走吗？——按铃，看后厨是否立刻熄火：

```bash
# 停止链验证：再发起一轮长回答，2 秒后停止
curl -s -X POST http://localhost:8081/demo04/chat -H 'Content-Type: application/json' -d '{"sessionId":"s-1","content":"写一篇 500 字的散文"}'
curl -s "http://localhost:8081/demo04/chat/stop?sessionId=s-1&runId=<runId>"
curl -N "http://localhost:8081/demo04/chat/stream?sessionId=s-1&runId=<runId>"
```
预期：stop 返回 `{"code":200,"message":null,"data":"<runId>"}`；最后这次订阅只吐出**已生成的半截帧**后流提前终止（启动终端同时出现 `生成被停止` 日志行）。

#### 失败排查

订阅 30 秒超时报 `30s 内没有接口响应` → 冷流没起来（`DEEPSEEK_API_KEY` 未 export 或模型名错），查启动终端错误栈；404 → 启动类不在 `demo.demo04` 包根；Redis 报 `WRONGTYPE` → 该 key 被其他类型占用（换 sessionId 重试并 `DEL` 旧 key）。

**一问自查**（步骤流收官）：`subscribe()` 读到 END 收口后，为什么还要 `delete(key)`？不删会怎样？（答不上 → 回看本步骤开头 RedisUtils 讲解：最后一个观看者负责收尸——不删的话，看过的流 key 都要躺满 10 分钟 TTL 才消失，全占着内存。）

**生成小任务**（改一个参数，先预测再看结果）：把 `writeEnd` 里的 `Duration.ofMinutes(10)` 临时改成 `Duration.ofSeconds(20)`，重启后再点一单；等这单出完餐、再晾 20 秒，拿同一个 runId 重新订阅。先猜：还能从头重看这一单吗？——对照：订阅端只能干等，直到报 `30s 内没有接口响应`——END 落盘后流 key 靠 TTL 续命，过期即蒸发，"写入即持久"也有保质期，保质期就是这条 TTL。验完记得改回 10 分钟（04 篇会把重放窗口升级为显式契约）。

---

> **前端不在本篇生成**：前端在项目收官（08 篇末「前端统一生成提示词」）一次性生成——本篇信封契约已写入该统一提示词的"v1 基础链路"部分。

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 | 验证步骤 |
|---|--------|------|---------|
| 1 | 后端可启动 | `mvn spring-boot:run` 后 Netty 监听 8081 | 步骤 1 |
| 2 | 双通道闭环 | POST 返回 runId；GET stream 逐帧吐 `{"content","type"}` 信封；END 后流终止 | 步骤 3 |
| 3 | 停止链 | stop 后观看流提前终止，启动终端有"生成被停止"日志 | 步骤 3 |
| 4 | 契约完整 | `mvn compile` 零错误；content/dto 9 文件 + content 常量 2 文件与 [00 §6.2.1] 树一致 | 步骤 2 |

**本迭代明确不做**：会话落库与历史重建（02 篇 MyBatis-Flex + PG）、半截兜底（02 篇 HistoryAdvisor）、工具接入与拦截预案（03 篇）、SSE id 行与配额（04 篇）、观测接入（02 篇）。依赖也守零提前：本篇 pom 只有起步四件套（[00 §6.1]）。

## 5. ADR 演进决策

### ADR 04-01：事件契约形态（三次演进，终版 = 判别器外置 B 路线）
- **决策**：`AgentEvent` 空接口 + 6 record（各带 `toMessage()`）+ `StreamEvent(content, type)` 信封；判别器外置——Redis Stream 帧的 `role` 字段与 DB `history.role` 列承担类型判别，契约 JSON 不带 type，不用 sealed/`@JsonTypeInfo`
- **修订史**：v1 一次写全 12 种事件（早期方案）→ 增量长出 → 一次建满 11 文件（sealed + 注解自动 type，2026-09-13 裁定）→ **判别器外置（2026-09-27 用户实码终版裁定）**。终版理由：本体系**不存在跨进程多态反序列化**——流读与 DB 读都天然携带 role 判别信息，注解与 sealed 穷尽没有消费方；契约 record 自带 `toMessage()` 让"重建逻辑跟着数据走"。扩员机制同样简单：新建 record 文件 +（新增 role 时）`RoleContent` 加值 + 消费方接线（08 篇 `ErrorNoticeEvent` 演示——role 复用 error 时枚举零改动）
- **取舍理由（对被放弃的 sealed+注解方案）**：注解方案的收益是"任何 switch 漏一种事件编译不过"与"协议自描述"；代价是注解心智 + permits 三处同步。在本体系中该收益没有落点（重建走白名单 filter + 枚举 switch，`RoleContent` 加值时编译器同样强制处理新分支）；故按"最简单的能用形态"落定

### ADR 04-02：双通道（冷流启动 + Redis Stream 观看流）
- **决策**：POST 只点火并返回 runId；观看走 Redis Stream 订阅端（fromStart + END 哨兵 + TTL）
- **备选**：POST 直接回 SSE（否——连接超时/断线丢内容/无法多端看同一轮）；内存缓冲（否——重启即丢）
- **取舍**：写入即持久，断线重连从头重放；停止信号有句柄表抓手；代价是多一次往返（POST→GET），学习态可接受

### ADR 04-03：取消语义 = AbortError 静默分流（前端——已移交统一生成，废止式保留）

## 6. v1 的痛点（驱动迭代一）

链路通了，先别急着开香槟——自己玩十分钟，你就会撞上这些时刻（后端侧）：

1. **金鱼记忆**——第一轮你告诉它"记住我是小白"，第二轮问"我是谁"，它一脸无辜地装不认识：sessionId 只是流 key 的命名空间，服务端不记得任何会话
2. **说过的话直接蒸发**——消息不落任何地方，`GET` 历史无从谈起；停止/异常时的半截话人间蒸发（[00 §3.1] 管控分离的"控制面真相在 DB"还没影子）
3. **出事全靠猜**——一条 curl 出问题，日志里没有 traceId 可 grep，排查体验约等于掷骰子；模型/Token 观测为零

这些痛点正是迭代一"会话模型 + 记忆 + 落库"的需求来源。→ [02-会话模型记忆与落库观测.md](02-会话模型记忆与落库观测.md)

## 7. 总结

| 模块 | 交付物 | 关键点 |
|------|--------|--------|
| 契约域 | `demo/demo04/content/dto/`（9 文件） | 空接口 + 6 record + 信封；判别器外置（ADR 04-01 终版）；一 public 类型一文件 |
| 常量域 | `content/`（KeyContent/RoleContent） | key 模板集中 + 判别词表一次定盘 |
| 枢纽 | `content/utils/RedisUtils` | 写端自订阅 / 读端哨兵收口 / 停止链 Pub/Sub + 句柄表 / @PreDestroy 收尾 |
| 闭环 | `ChatConfig` + `ChatService` + `ChatController` | 双通道三端点；声明式冷流；薄壳只转发 |

这一篇你把一套**不相信连接**的架构立了起来：**连接会死，写入即持久——点火归 POST，观看归流。** 后面的断线恢复（04 篇）、多端同步（07 篇），全都长在这一句转念上——工具执行链路的机制深潜在 03 篇等你——它是整个项目的第一块承重墙。

**合上书自测**（先答再看锚点；答错不丢人，不回看才丢人）：

1. POST 为什么不直接回 SSE？三个死穴分别是什么？（→ §1）
2. 信封帧的两个字段里，`content` 和 `type` 各装什么？判别器为什么不进契约 JSON？（→ 步骤 2）
3. END 哨兵"读到即收口"，为什么还要 `filter` 掉、不让它到前端？（→ 步骤 3 RedisUtils）
4. stop 为什么不直接 dispose，而要走 Pub/Sub 广播？（→ 步骤 3 停止链）
5. `@PreDestroy` 里可以 `block()`，日常请求路径为什么绝对不行？（→ 步骤 3 ChatService 注释）

答完全部五问，你就拿到了 02 篇的门票——下一篇给这条"金鱼链路"装上记忆与真相。

---

## 变更史

- **v3 B 路线（2026-09-27）**：按用户实码终版对齐——契约 = `AgentEvent` 空接口 + 6 record（各带 `toMessage()`）+ `StreamEvent(content, type)` 信封，判别器外置（Redis Stream `role` 字段 + DB `role` 列），无 sealed/`@JsonTypeInfo`。**盘上已有声明**：你的 demo04 已写完本篇全部内容并评审通过（编译 0 错 + 双通道闭环）——本篇对你的价值是**回看对照**：每段代码前的讲解说明"为什么当初这么写"；「盘上已有」的类不要重写。从零跟走的新读者按步骤逐抄。
- **行文生动化（2026-09-27）**：按 [WRITING-STYLE.md](../../../WRITING-STYLE.md) 重档·场景故事改版——新增开场外卖故事与角色对照表、4 张业务流程横版图（全景/判别器外置/停止链/链路时序）、各验证步"考考它"场景句、中场与节末一问自查、篇末合上书自测；代码块、curl、验收标准、ADR 零改动。
- **特性驱动排序核验（2026-09-28，铁律六之二）**：本篇为**绿地首迭代**（从零起步，无既有骨架可挂）——按铁律六之二边界条款，agent 判断"地基先行"合理：步骤 1 工程骨架、步骤 2 契约一次建满（用户实码裁定 ADR 04-01，优先于本条）、步骤 3 特性入口（双通道三端点）即本篇唯一特性——全篇就是一个特性的地基+入口+闭环，无跨特性组件铺法。维持原 3 步结构，零改动。
- **快读六律对齐（2026-09-29）**：按 [WRITING-STYLE.md](../../../WRITING-STYLE.md) S22-S27 增量对齐——定位块升级**路线预告**（步骤=产出→验证出口，S26①）、3 个步骤标题改**产出式**（步号冻结，S26②）、验证块新增 3 处先猜/预测与 1 处生成小任务（S25）、2 处验证句式变形且双出口结构保留（S09 新规）、三分钟通道五问自检（S27）；代码块、curl、预期输出、图表、验收表、ADR 零改动。
- **实码事实源重整改（2026-09-30）**：包路径全量对齐实码 content/ 聚合结构（dto/utils 树与 package/import 改 content.dto/content.utils）；清除"03 篇审批/摘工具/approval 扩员"全部指针（03 篇已重写为工具执行机制与拦截预案）；Result.error 保持 private（实码形态）；扩员示例改 08 篇 ErrorNoticeEvent。
