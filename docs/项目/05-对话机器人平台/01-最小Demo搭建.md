# 项目 05：对话机器人平台 — 01-最小 Demo：模块化单体

> **定位**：从零搭起三条助手线的**共用工程**——**模块化单体**（把所有模块先装进一个应用，用包边界与依赖规则代替服务边界），跑通"对话 → 记忆 → 工具"最小闭环，为后续拆微服务铺好"预切割线"。本篇刻意不引入任何分布式组件。**本篇是全项目「学习态」（跟着文档手写代码的学习形态）的锚点：一个包 `demo.demo05`、单应用、端口 8081、单 profile `demo05`（配置档案名，与配置文件逐字一致）**（与 [00-需求分析与架构设计 §3.1] 一致）。
>
> **本篇的另一条主线：注册制**——助手线靠"声明数据"接入平台，不靠复制代码：三条助手线 90% 的代码相同（工具端点壳、执行分发、自注册），真正不同的只有**系统提示词**和**工具集**，所以 assistant 包一份公共宿主组件、每线只交一张**声明**（线声明类，§1.3 详述）：线是什么是**数据**，启动时经 HTTP **注册**给平台统一运维。后续加第四条线 = 新增一份声明，零公共代码复制。这也是 03 篇 controlplane、04 篇 toolhub 独立演进的种子。
>
> **本篇组织 = 步骤流**：9 步 19 验，专注约 30 分钟。每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。动笔前建议先读 §1.3 的开工推演——9 个步骤里的每个类，都在那段故事里有自己的角色。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/01-微服务拆分与Agent部署 §模块化单体]、[教程 00-基础与核心/01-Spring-AI框架入门]、[教程 00-基础与核心/02-ChatClient与对话模型]、[教程 00-基础与核心/03-工具调用]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 为什么最小 Demo 是"模块化单体"而不是直接拆微服务

先给答案：不是不想拆，是还拆不起——三条助手线哪些该共用、哪些该独享，此刻没人说得准，拆微服务等于把猜想浇成混凝土。先用包边界在单体里合练，边界跑实了再砌墙。四问先把这笔账摊开。

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 三条助手线的 Agent 能力合并进**一个模块化单体**，用包边界与依赖规则验证"预切割线"；且以**注册制**组织助手线——公共能力一份、每线只声明差异 |
| **影响了哪些模块** | 全新代码库（从三个烟囱脚本起步，无既有模块可影响） |
| **架构如何演进** | v0 三座烟囱（每线一个独立脚本、公共逻辑三份拷贝）→ v1 模块化单体（一个应用、平台组件 + 助手线宿主组件，每线一个声明类） |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是三座烟囱现状，症状很具体：新助手想接入，先抄一整套脚手架；Key 混用、零计量、工具重复、出错查无对证——三根烟囱各冒各的烟，谁也帮不上谁 |

### 1.2 演进策略：先模块化单体、后拆分（ADR-001）


```mermaid
flowchart LR
    GOAL["目标：三个脚本合并、边界先立"] --> A["方案 A<br/>直接拆三个微服务"]
    GOAL --> B["方案 B<br/>永久单体不拆"]
    GOAL --> C["方案 C<br/>模块化单体：包边界预切割"]
    A -->|"❌ 边界只是想象<br/>没有运行数据支撑"| NO1["拆错方向再合回来<br/>代价最大"]
    B -->|"❌ 故障域混合<br/>边界永远立不起来"| NO2["三座烟囱换了个目录住"]
    C -->|"✅ 包边界 = 未来进程边界<br/>先验证边界再拆"| YES["ADR-001 采纳"]
    style NO1 fill:#ffebee
    style NO2 fill:#ffebee
    style YES fill:#e8f5e9
```
1. 三条助手线的边界此时只是想象——哪段 Prompt 该统一，只有代码跑起来才知道
2. 单体内的边界重构成本是一次包结构调整；微服务间的边界重构成本是数据迁移+双写+回滚预案
3. 单体内的"通信方式"就是未来微服务的"调用契约"——本篇用 **HTTP 端点**表达跨组件调用，拆分时 URL 不变、部署变进程，调用方零改动

> **本篇的三条包组织约定**（贯穿全部 15 篇）：
>
> ① **组件级一级包 + 功能目录平铺**：每个"微服务"是 `demo.demo05` 下的**一个一级包**（本篇：`platform/` 平台、`assistant/` 助手线；后续篇目：`gateway/`、`controlplane/`、`toolhub/`、`ops/`、`open/`）。包内功能目录**一级平铺、按需出现**：`controller/`（对外 REST，只做参数接收与校验、调 service、返回——最薄壳）+ `service/`（全部业务逻辑，单实现直接写类不建接口）+ `config/`（本包装配类，按需）+ 其他功能目录（如 `event/` 事件协议、`memory/` 会话键、`callback/` 回调——**目录名与其中类的角色呼应**）；**不存在根级"组装根"，也不存在包内再分层级的子域包**。
>
> ② **类名后缀与目录呼应、助手线靠声明而非复制**：挂 `@RestController` 的类一律 `XxxController`、业务类一律 `XxxService`、装配类一律 `XxxConfig`；assistant 包内**公共宿主只有一份**（`AssistantToolController`/`AssistantToolService`/`AssistantPublishService`，`Assistant` 前缀标助手线域），每条助手线**只写一个声明类**（`TrAssistantDefinition`/`GeAssistantDefinition`/`RdAssistantDefinition`，放 `definition/`——"声明这条线是什么"的角色目录），路由按线名参数化（`/demo05/assistant/{assistant}/tools`），三条线共用同一组端点。
>
> ③ **跨包只走 HTTP**：包间**零 Java 依赖**（禁止 import 别包任何类），互相借力一律调对方 **controller 暴露的 HTTP 端点**（学习态单进程也走 `localhost:8081` 自调用，与真实微服务唯一区别是部署形态）。助手线是**工具提供方**：公共宿主暴露工具清单与执行端点，启动时向平台**自注册**线声明（系统提示词 + 工具清单）。

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**）：
>
> ```
> demo.demo05
> ├── ApplicationDemo05.java      # 步骤 1：启动类，放包根让组件扫描覆盖全部一级包
> ├── platform/                   # 平台服务：统一对话入口 + 记忆 + 工具注册表（功能目录一级平铺）
> │   ├── controller/
> │   │   ├── ChatController.java         # 步骤 2：/demo05/chat SSE 入口（薄壳）
> │   │   └── ToolhubController.java      # 步骤 5：/demo05/toolhub 注册端点（平台内预留注册契约，03 拆 controlplane / 04 拆 toolhub 包接管）
> │   ├── service/
> │   │   ├── ChatService.java            # 步骤 2：对话业务（HTTP → ChatService → SSE 流式）；步骤 6 起提示词改从注册表取
> │   │   └── ToolRegistryService.java    # 步骤 5：线注册表（各线的提示词 + 工具描述，内存注册）
> │   ├── config/
> │   │   ├── ChatConfig.java             # 步骤 2：ChatClient Bean 装配
> │   │   ├── MemoryConfig.java           # 步骤 3：ChatMemory Bean 装配
> │   │   └── ToolClientConfig.java       # 步骤 5：远程工具执行客户端 Bean 装配（@HttpExchange 接口 → 动态代理）
> │   ├── client/
> │   │   └── AssistantToolClient.java     # 步骤 5：助手线工具执行的声明式 HTTP 接口（跨包零 Java 依赖，只认 JSON 契约）
> │   ├── event/
> │   │   └── AgentEvent.java             # 步骤 2：返回给前端的事件协议
> │   ├── memory/
> │   │   └── SessionMemory.java          # 步骤 3：助手线命名空间会话键
> │   └── callback/
> │       └── RemoteToolCallback.java     # 步骤 5：远程工具回调（HTTP 打助手线宿主 /tools/execute）
> └── assistant/                   # 助手线：公共宿主一份 + 每线一个声明类（不按线复制脚手架）
>     ├── controller/
>     │   └── AssistantToolController.java     # 步骤 4：泛化工具端点 /demo05/assistant/{assistant}/tools（一条路由服务全部线）
>     ├── service/
>     │   ├── AssistantToolService.java        # 步骤 4：通用执行分发（按线找声明、按名找执行器）
>     │   └── AssistantPublishService.java     # 步骤 6：公共自注册（应用就绪后把全部线声明 POST 给平台）
>     ├── client/
>     │   └── ToolhubClient.java          # 步骤 6：注册端点的声明式 HTTP 接口（助手线 → 平台，跨包零 Java 依赖）
>     ├── config/
>     │   └── ToolhubClientConfig.java    # 步骤 6：注册客户端 Bean 装配（启动线程同步调用，走 RestClientAdapter）
>     ├── definition/
>     │   ├── AssistantDefinition.java         # 步骤 4：线声明契约 record（线名+工具清单；步骤 6 增 systemPrompt）
>     │   ├── TrAssistantDefinition.java       # 步骤 4：travel 线声明（attraction-search 工具；步骤 6 增提示词）
>     │   ├── GeAssistantDefinition.java       # 步骤 7：general 线声明（todo-create 工具）
>     │   └── RdAssistantDefinition.java       # 步骤 8：reading 线声明（book-search 工具）
>     └── schema/
>     │   └── JsonSchemas.java            # 步骤 4：工具入参 Schema 实体（record + 序列化，禁止手写 JSON）
> ```

### 1.3 一次开工推演：三个脚本合并进一个工程（本篇剧情预览）

动手写第一行代码之前，先把本篇要干的事讲成一个故事——后面 9 个步骤里的每个类，都能在这段推演里找到自己的角色。读完这段推演，本篇"到底是做什么的"也就清楚了：**把三个各自为战的脚本合并进一个工程，先合练。**

你的硬盘上住着三个各自为战的脚本：**旅游助手（travel）**、**通用助手（general）**、**读书助手（reading）**。它们各占一个目录，什么都要自备——调模型各揣一份 API Key，用量各记各的账（干脆没记），工具各写各的（"查景点"抄来抄去），出了错各翻各的日志。想再加一个新助手？欢迎，从复制一个旧脚本开始——Key、工具、提示词，全套再抄一遍。这就是 v0 的**三座烟囱**——三根互不相通的烟囱，各冒各的烟，谁也别想借谁的光。

v1 的做法不是把三个脚本拆成三个独立服务各管一方（那是后续迭代的分兵），而是**先合并进一个工程，合练**。合并有两条规矩——它们的完整技术条文，就是本节开头引用块里的三条包组织约定：

**规矩一：片区之间砌边界，边界之间只通 HTTP。** 工程（一个 Spring Boot 应用，`demo.demo05`）用包边界隔出两个片区：**平台区（`platform` 包）**与**助手区（`assistant` 包）**。包边界就是未来的服务边界——片区之间严禁 import（禁止 Java 依赖），一切往来只走 HTTP 端点。今天边界怎么切，将来拆微服务时就怎么落地：URL 不变、部署变进程，调用格式一字不改。

**规矩二：接入先交声明，平台只认声明不认代码。** 每条助手线接入先交一份**声明**（`AssistantDefinition`）：线名（代号）、工具清单、每件工具的执行函数——人设（系统提示词）等平台真要按线取它时再补进声明（步骤 6）。**声明跟着需要长，不一次堆满**：一个没有消费者的字段就是死字段，写了只会让读者犯嘀咕。平台调度任何一条线都只查声明；而工具清单、执行分发、自注册这些公共能力，全工程只有**一套**（公共宿主 `AssistantToolController/Service`）——若每个助手都复制一整套宿主代码，那是把烟囱病搬进工程。

**核心转念：线是声明里的一行数据，不是目录里的三份代码。** 直觉说，三条助手线 = 三份代码；注册制偏不——"线与线的差异"被压成纯数据，宿主对线的全部认知都来自声明。新助手上线 = 交一份新声明，平台与公共宿主一行代码不改。口诀：**助手上线交声明，调度只认声明表。**

**类比到此为止**：真实声明是文件、靠人改；这里的声明是 record，应用启动时自动上报（步骤 6），重复上报还覆盖旧条目——手改文件没这本事。另外，此刻的平台与注册表都还是"光杆机构"：不记账（配额）、不设防（鉴权审计）、网关也未独立（LLM 网关）——这些正是后续篇目的工程，篇末的五个痛点会逐一登场。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 共用工程 | 单应用 `demo.demo05`（步骤 1） | 三个助手同一屋檐下合练 |
| 包边界 | `platform/` 与 `assistant/` 包边界 | 片区之间只通 HTTP，不挖 Java 直引 |
| 平台区 | `platform` 包（步骤 2 起） | 统一对话入口 + 会话记忆 + 声明注册表 |
| 助手区 | `assistant` 包（步骤 4 起） | 工具提供方：公共宿主一份 + 每线一份声明 |
| 线声明 | `TrAssistantDefinition` 等（步骤 4/7/8） | 线名 + 工具清单（人设步骤 6 补入） |
| 公共宿主 | `AssistantToolController`/`AssistantToolService`（步骤 4） | 一套代码接待全部助手的工具查询与执行 |
| 注册表 | `ToolRegistryService`（步骤 5） | 声明在平台侧的唯一事实源 |
| 远程回调 | `RemoteToolCallback`（步骤 5） | 模型点名工具时 HTTP 回助手线执行 |
| 自动注册 | `AssistantPublishService`（步骤 6） | 应用就绪一响，全部声明自动上报 |
| 会话记忆 | `ChatMemory` + `SessionMemory`（步骤 3） | 记忆按助手线分格，格与格互不相通 |
| 模型 | DeepSeek（步骤 2 接入） | 出主意按 token 计费——v1 还没记账 |

（v2 起平台的治理职能将独立为控制面（ControlPlane），注册表也将搬进独立工具注册中心（toolhub）——工程的机构演进，正是本系列后续篇目的主线。）

```mermaid
flowchart LR
    subgraph HQ["平台区（platform 包）"]
        direction TB
        GATE["对话入口 ChatController<br/>全平台唯一对话入口"]
        STAFF["编排 ChatService<br/>按声明取人设、挂记忆与工具"]
        REG["注册表 ToolRegistryService<br/>声明的唯一事实源"]
        POST["远程回调 RemoteToolCallback<br/>HTTP 回助手线执行工具"]
    end
    subgraph CAMP["助手区（assistant 包）"]
        direction TB
        HOST["公共宿主 AssistantToolController/Service<br/>一套代码接待全部助手"]
        SHEET["三份声明 Tr/Ge/Rd Definition<br/>线名+工具清单（人设步骤 6 补）"]
    end
    ALLY["模型（DeepSeek）<br/>出主意，按 token 计费"]
    U["用户"]
    U -->|"① 发话：本轮对话交 travel 线"| GATE
    GATE -->|"② 转交编排"| STAFF
    STAFF -->|"③ 查人设与工具"| REG
    STAFF -->|"④ 携人设与工具请教"| ALLY
    ALLY -->|"⑤ 点名要用某工具"| STAFF
    POST -.->|"⑥ 穿包边界（HTTP）"| HOST
    STAFF -.->|"⑦ 工具结果交还、逐帧回传（SSE）"| U
    classDef hq fill:#e8eef7
    classDef army fill:#e9f2e4
    classDef ally fill:#f7f0e4
    class GATE,STAFF,REG,POST hq
    class HOST,SHEET army
    class ALLY,U ally
```

这张图就是本篇的数据流旅程，也是 9 个步骤的施工图：步骤 1 立工程骨架，步骤 2 平台开门（一句话进来、回答流出去），步骤 3 建会话记忆，步骤 4 助手区开工（声明 + 公共宿主），步骤 5 注册表与远程回调把模型和工具接通，步骤 6 自动注册 + 人设收口，步骤 7/8 第二、三条助手线接入，步骤 9 依赖规则自查。**本篇的任务：把这张图上的每一条线，变成你盘上跑得通的代码。**

**一问自查**：新增第四个助手接入，平台和公共宿主要改几行代码？（答"要改不少"→ 回看本节核心转念：线是数据不是代码；答案在步骤 8 兑现）

---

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

**步骤进度 · 步骤 1/9**：开工先搭骨架。工程此刻还只是一片空地——先立启动类（营门）、挂 profile（`demo05`）、定端口（8081）。

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo05.yaml`——**profile 名必须与配置文件名一致**，否则配置整份不生效（本项目曾踩过的真实缺陷）。Spring 对这种不一致不报错也不警告，只是安安静静用默认值，让你对着 8080 端口怀疑人生。启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖全部一级包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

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

**失败排查**：端口还是 8080 → profile 没生效，检查 `active: demo05` 与文件名 `application-demo05.yaml` 是否逐字一致。

---
### 步骤 2：平台对话闭环（HTTP → ChatService → SSE 流）

**步骤进度 · 步骤 2/9**：骨架立好，先办平台上最要紧的事——对话入口开门接客，编排开始理事。发进来的第一句话，能拿到一帧一帧流出的回答（SSE）。

**为什么**：平台是**统一对话入口**——`/demo05/chat`，请求体自带 `assistantLine`，一个端点服务所有线。四个类各司其职、各进自己的功能目录：`AgentEvent` 是返回给前端的事件协议（sealed interface = 编译期穷尽所有事件类型，放 `platform/event/`）；`ChatConfig` 装配一个全局 `ChatClient` 单例 Bean（放 `platform/config/`——构建成本一次付清，所有对话复用同一份模型参数）；`ChatService` 持有全部对话业务（构造 Prompt、调模型、包装事件流，放 `platform/service/`）；`ChatController` 是最薄壳（只做参数接收与转发，放 `platform/controller/`）。

**契约生长图（先看一眼再动笔——两个契约都会随步骤长出新字段，每步只写当步需要的）**：

```mermaid
flowchart LR
    subgraph REQ["ChatRequest 对话请求体"]
        direction LR
        R3["步骤 2<br/>assistantLine + message"] -->|"步骤 3：sessionId<br/>（记忆按会话存取）"| R4
        R4 -->|"步骤 5：enabledTools<br/>（声明即边界的点单栏）"| R5["步骤 5 终态"]
    end
    subgraph DEF["AssistantDefinition 线声明"]
        direction LR
        D2["步骤 4<br/>assistantId + tools"] -->|"步骤 6：systemPrompt<br/>（平台按线取人设）"| D6["步骤 6 终态"]
    end
    style REQ fill:#e8eef7
    style DEF fill:#e9f2e4
```

每长一个字段，都是因为**当步有了一个真实的消费者**（图上箭头注明是谁）。你在步骤 2 就把 sessionId 抄进去，编译不报错，但你答不出"它此刻被谁消费"——这就是提前，本项目第一个要戒掉的毛病。

照人写代码的顺序：先把入口端点立起来（`ChatController`），再顺着调用链把缺的东西一件件补上。此刻它引用的 `ChatService` 还不存在——红着，正常。

`demo/demo05/platform/controller/ChatController.java`：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo05/chat")
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    // record 请求体：Jackson 反序列化自动映射字段；跨包消费不了它——只在本 controller 用。
    // 只有当步被消费的两个字段：sessionId 步骤 3（记忆）、enabledTools 步骤 5（工具）才补入
    public record ChatRequest(String assistantLine, String message) {
    }

    // produces 声明 SSE：前端用 EventSource/fetch 流式读；返回 Flux 直接被 WebFlux 流式写回，
    // 不攒完整响应——首 token 延迟 = 模型首 token 延迟，不是"全部生成完才回"
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        // 薄壳纪律：只做字段拆包转发，业务全在 ChatService
        return chat.chat(req.assistantLine(), req.message());
    }
}
```

**顺着调用链下一格：编排服务**。

`demo/demo05/platform/service/ChatService.java`（单实现直接写类，不建接口）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;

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
        // 整条链是声明式的：方法返回时 HTTP 请求还没发出，Netty 订阅（收到 SSE 连接）后才逐段执行
        return client
                .prompt()
                .system(resolveSystemPrompt(assistantLine))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                // 类型见证 .<AgentEvent>map 必须写：map(TokenDelta::new) 推断不出目标类型，编译器报歧义
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                // Done 追加在 content 流末尾：前端靠它判断"流结束"，否则只能靠连接关闭猜
                .concatWithValues(new AgentEvent.Done())
                // 每个事件包一层 SSE 帧（data: 行）；不包则前端 EventSource 解析不了
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }

    private String resolveSystemPrompt(String assistantLine) {
        // v1 临时形态：提示词硬编码在 switch 里——它能跑，但改文案要改平台代码；
        // 步骤 6 注册制收口时本方法整体替换为"从注册表取"，改提示词回归改数据
        return switch (assistantLine) {
            case "travel" -> "你是旅游助手，只执行只读 SQL 查询并解释结果。";
            default -> "你是通用助手。";
        };
    }
}
```

service 的返回类型 `Flux<ServerSentEvent<AgentEvent>>` 指向一份还不存在的事件协议——被编译器推着，建它。

`demo/demo05/platform/event/AgentEvent.java`：

```java
package demo.demo05.platform.event;

/** Agent 事件协议（v1 最小形态：增量 token / 完成）。 */
public sealed interface AgentEvent {

    /** 增量 token 事件：SSE 流的主载体，一个 delta 是模型吐出的一小段文本。 */
    record TokenDelta(String delta) implements AgentEvent {}

    /** 流结束标记：前端收到它才知道这轮回答完了（连接关闭只是兜底信号）。 */
    record Done() implements AgentEvent {}
}
```

**最后一块：编排服务构造器要的 `ChatClient` Bean**，还没有装配来源——补上装配。

`demo/demo05/platform/config/ChatConfig.java`：

```java
package demo.demo05.platform.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    /** 全局唯一 ChatClient：模型参数来自 application-demo05.yaml，构建一次、全部对话复用。 */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        // Builder 是 Boot 自动装配的（读了 spring.ai.openai.* 配置）；build() 内部较重，
        // 放 Bean 只构建一次——比每次请求 new 快，也保证所有对话用同一份模型参数
        return builder.build();
    }
}
```

**考考平台的嗓门**：发给 travel 线第一句话，回答能一帧一帧流回来吗？

**✅ 立即验证**：

```bash
curl -N -X POST "http://localhost:8081/demo05/chat" \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","message":"用一句话介绍你自己"}'
```

预期输出（SSE 流，delta 内容因模型而异）：

```
data:{"delta":"我是"}
data:{"delta":"旅游"}
data:{"delta":"助手。"}
```

**失败排查**：404 → Controller 没被扫到（启动类是否在包根）；401/模型错误 → `DEEPSEEK_API_KEY` 未 export。

---
### 步骤 3：会话记忆（连问两轮记得上一句）

**步骤进度 · 步骤 3/9**：平台能接客了，但编排患了失忆症——每轮对话都是初见。给平台建会话记忆，且记忆按助手线分格（`travel:s1` 与 `general:s1` 互不可见）。

```mermaid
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

**为什么**：没有记忆，每轮对话都是失忆重启。Spring AI 2.0.0 的会话记忆三件套：`ChatMemory`（内存仓库 + 消息窗口，Bean 装配放 `platform/config/MemoryConfig`）、`SessionMemory`（把"助手线命名空间"藏进会话键——`travel:s1` 与 `general:s1` 互不可见，这是未来 v6 隔离的雏形；放 `platform/memory/`，目录名即功能，chat 与 memory 同属 platform 组件，包内直注实现类）、ChatClient 的 `advisor` 挂接（**必须显式挂 `MessageChatMemoryAdvisor`**——2.0.0 的自动配置只装配 `ChatMemory` Bean、不会自动挂 advisor（javap 实证）；`ChatMemory.CONVERSATION_ID` 参数告诉 advisor 本轮属于哪个会话）。

这次改动的主阵地就是对话链路本身——先改 `ChatService`（整类替换，★ 标注逐行指给你改动点），再把它新引用的两件家具补出来。

在 `demo/demo05/platform/service/ChatService.java` **整类替换为**（新增记忆：注入 `ChatMemory` + 显式挂 `MessageChatMemoryAdvisor` + 传会话键参数；其余与步骤 2 一致）：
```java
package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.memory.SessionMemory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    // ★ 本步新增：会话记忆两个依赖（步骤 2 的版本没有它们）
    private final ChatClient client;
    // 命名空间门面：把 "travel:s1" 这种键的拼装收敛到一处——所有要会话键的地方都问它，不自己拼字符串
    private final SessionMemory sessionMemory;
    private final ChatMemory chatMemory;

    // ★ 本步修改：构造器参数增加 sessionMemory、chatMemory 两项（步骤 2 只有 client 一个参数）
    public ChatService(ChatClient client, SessionMemory sessionMemory, ChatMemory chatMemory) {
        this.client = client;
        this.sessionMemory = sessionMemory;
        this.chatMemory = chatMemory;
    }

    // ★ 本步修改：chat 方法签名增加第 2 个参数 sessionId（步骤 2 版本只有 assistantLine 与 message）——
    // 记忆按"哪个会话"存取，本步接入记忆后 sessionId 第一次有了消费者
    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String sessionId,
                                                  String message) {
        return client
                .prompt()
                .system(resolveSystemPrompt(assistantLine))
                .advisors(a -> a
                        // ★ 本步新增：以下 advisors(...) + param(...) 三行，把记忆 Advisor 挂到请求链（步骤 2 没有这个 advisors 块）
                        // ⚠ 记忆 Advisor 必须显式挂载：2.0.0 的自动配置只装配 ChatMemory Bean，
                        // 不会自动把 MessageChatMemoryAdvisor 挂到 ChatClient（javap 实证）
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                        // CONVERSATION_ID 是 advisor 间约定的参数名：记忆 Advisor 按它存取历史，
                        // 不传 = 每轮都是新会话（记忆静默失效，不报错——这也是常见踩坑点）
                        .param(ChatMemory.CONVERSATION_ID,
                                sessionMemory.conversationId(assistantLine, sessionId)))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }

    private String resolveSystemPrompt(String assistantLine) {
        return switch (assistantLine) {
            case "travel" -> "你是旅游助手，只执行只读 SQL 查询并解释结果。";
            default -> "你是通用助手。";
        };
    }
}
```

编排这头签名变了，入口契约两头都得动——只改 `ChatService` 一头，`ChatController` 那头直接编译不过（这次是编译器替你把"契约是两边的"盯住了）。先给 `ChatRequest` 加 `sessionId` 字段，再让 `chat` 方法透传：

`demo/demo05/platform/controller/ChatController.java` 的 `ChatRequest` **整 record 替换为**（新增 `sessionId` 字段——本步接入记忆后它第一次有了消费者）：

```java
    // ★ 本步新增：sessionId 字段（步骤 2 版本只有 assistantLine/message 两字段）——记忆按会话存取的坐标
    public record ChatRequest(String assistantLine, String sessionId, String message) {
    }
```

同文件 `chat` 方法**整方法替换为**（透传 `req.sessionId()`）：

```java
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        // ★ 本步修改：原为 (assistantLine, message) 两参转发——增传 req.sessionId()
        return chat.chat(req.assistantLine(), req.sessionId(), req.message());
    }
```

编译红：`SessionMemory` 还不存在——建它。

`demo/demo05/platform/memory/SessionMemory.java`（单实现直接写类，不建接口）：

```java
package demo.demo05.platform.memory;

import org.springframework.stereotype.Component;

/** 会话记忆门面：按助手线命名空间隔离，同一 sessionId 跨助手线互不可见。 */
@Component
public class SessionMemory {

    /** 生成带命名空间的会话键（"travel:s1" 形态）。 */
    public String conversationId(String assistantLine, String sessionId) {
        // 前缀拼装看似多此一举，实则是 v6 隔离的根：记忆存储按这个键分区，
        // 键不同 = 记忆不共享——隔离在数据布局层成立，不靠上层检查
        return assistantLine + ":" + sessionId;
    }
}
```

还差 `ChatMemory` Bean 的装配来源——建它。

`demo/demo05/platform/config/MemoryConfig.java`（**记忆模块自己的 Bean 装配**——配置类跟随所属组件包的 `config/`，不存在根级统一 config）：

```java
package demo.demo05.platform.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MemoryConfig {

    @Bean
    public ChatMemory chatMemory() {
        // Spring AI 2.0.0 官方仅内存仓库（Jdbc/Redis 仓库是更高版本才有，本地 jar 不存在）
        // maxMessages(20)：滑动窗口截断，防长会话把上下文撑爆（每轮全量历史会随 token 计费）
        return MessageWindowChatMemory.builder()
                .maxMessages(20)
                .build();
    }
}
```

**两件家具就位**：记忆本（`ChatMemory`，滑动窗口只留最近 20 条）与分格钥匙（`SessionMemory`）——记忆链路到此闭环。

**考考会话记忆的记忆力**：让 travel 线记住数字 42，下一轮再问——编排翻记忆格还翻得到吗？

**✅ 立即验证**：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-mem","message":"记住数字 42"}' > /dev/null
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-mem","message":"我刚才让你记住的数字是多少？"}'
```

预期：第二轮的 delta 里出现 `42`（第一轮被记住了）。

**失败排查**：答不出 → `MessageChatMemoryAdvisor` 没挂（只传 param 不挂 advisor 记忆不生效）或键没带 `travel:` 前缀。隔离性补测：换 `assistantLine` 同 sessionId 再问，应答不出。

---
### 步骤 4：助手线宿主 + travel 线声明（助手线 = 注册进来的数据，不是抄出来的代码）

**步骤进度 · 步骤 4/9**：编排会记事了，但模型只有一张嘴——答不了「浅草寺评分多少」这种实时数据。真数据在 travel 脚本的工具里；让模型用上它们之前，先把助手线的工具端点建出来（下一步平台把它们接进对话）。第一条助手线正式接入，本步对比着看最清楚：

```mermaid
flowchart LR
    subgraph V0["v0 · 三座烟囱（每线一个独立脚本）"]
        direction LR
        D1["travel 脚本<br/>自备 Key+工具+提示词"]:::old
        C1["general 脚本<br/>自备 Key+工具+提示词"]:::old
        K1["reading 脚本<br/>自备 Key+工具+提示词"]:::old
    end
    subgraph V1["v1 · 一个工程（本篇合练）"]
        direction LR
        P["平台：统一入口+记忆+注册表"]:::hq
        B["公共宿主一套代码 + 三份声明"]:::army
        P ---|"HTTP"| B
    end
    V0 ==>|"合并合练，边界预切"| V1
    classDef old fill:#f4e6e0
    classDef hq fill:#e8eef7
    classDef army fill:#e9f2e4
```

**为什么**：本项目的架构里，**助手线的角色是"工具提供方"**——步骤 2 的对话只会念内置台词，续命的真数据在工具里；助手线负责：告诉平台"我有哪些工具"（清单端点）、替平台执行工具（执行端点）。三条线干这两件事的**代码一模一样**，不同的只有**提示词和工具内容**。所以不按线复制脚手架：**公共宿主一份**（`AssistantToolController` 泛化端点 + `AssistantToolService` 分发 + 公共自注册在步骤 6），**每线只写一个声明类**（`TrAssistantDefinition`：线名、系统提示词、工具描述与执行函数）。命名纪律：宿主类 `Line` 前缀标助手线域、后缀标角色；声明类放 `definition/`（"声明这条线是什么"的角色目录，类名后缀与目录逐字呼应）。

照真实开发的样子动笔：**先把对外的端点立起来**（`AssistantToolController`），再被编译器和调用链推着，把它的依赖一件件补出来——此刻它引用的 `AssistantToolService` 还不存在，IDE 是红的，红着就对了，缺什么下一步补什么。

`demo/demo05/assistant/controller/AssistantToolController.java`（泛化端点：一条路由 `{assistant}` 服务全部线，平台侧 RemoteToolCallback 调的就是它）：

```java
package demo.demo05.assistant.controller;

import demo.demo05.assistant.definition.AssistantDefinition;
import demo.demo05.assistant.service.AssistantToolService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 线工具端点（泛化版）：/demo05/assistant/{assistant}/tools。
 * 按线各写一份 controller 是三座烟囱的老路——路径变量让全部线共用这一个薄壳。
 */
@RestController
@RequestMapping("/demo05/assistant/{assistant}/tools")
public class AssistantToolController {

    private final AssistantToolService host;

    public AssistantToolController(AssistantToolService host) {
        this.host = host;
    }

    /** 工具清单条目：跨包能传的三样（名字/描述/入参 Schema），执行器不外传。 */
    public record ToolSpec(String name, String description, String inputSchema) {}

    @GetMapping
    public List<ToolSpec> list(@PathVariable String assistant) {
        // description 直接给模型看：写得好坏直接影响模型调不调、调得对不对
        return host.assistant(assistant).tools().stream()
                .map(t -> new ToolSpec(t.toolId(), t.description(), t.inputSchema()))
                .toList();
    }

    public record ExecuteRequest(String name, String arguments) {}

    @PostMapping("/execute")
    public String execute(@PathVariable String assistant, @RequestBody ExecuteRequest req) {
        // 薄壳纪律：只转发；未知线/未知工具的 IllegalArgumentException 由全局兜底转 4xx
        return host.execute(line, req.name(), req.arguments());
    }
}
```

端点把活全交给宿主服务——公共宿主是工程的"前台总接待"：Spring 把全部线声明 Bean 收进一张不可变线表——"注册"在单体里的形态，就是一次 `List` 注入。

`demo/demo05/assistant/service/AssistantToolService.java`（公共宿主的执行分发：所有线共用，新增线不改它）：

```java
package demo.demo05.assistant.service;

import demo.demo05.assistant.definition.AssistantDefinition;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 线宿主服务：收集全部 AssistantDefinition Bean → 按线名分发清单与执行。
 * 单实现直接写类不建接口。新增助手线 = 新增声明 Bean，本类零改动。
 */
@Service
public class AssistantToolService {

    // 线表不可变：声明 Bean 在装配期全部就位，运行期只读（并发安全）
    private final Map<String, AssistantDefinition> lines;

    // Spring 注入 List<AssistantDefinition>：所有该类型 Bean 的集合——这就是"注册"在单体里的形态
    public AssistantToolService(List<AssistantDefinition> definitions) {
        this.assistants = definitions.stream()
                .collect(Collectors.toUnmodifiableMap(AssistantDefinition::assistantId, Function.identity()));
    }

    /** 按线名取声明：找不到就抛 404 语义的异常（controller 层转响应）。 */
    public AssistantDefinition assistant(String assistantId) {
        AssistantDefinition def = lines.get(assistantId);
        if (def == null) {
            throw new IllegalArgumentException("未注册的助手线：" + assistantId);
        }
        return def;
    }

    /** 按线名 + 工具名找执行器并调用（宿主唯一需要"聪明"的地方就这一个方法）。 */
    public String execute(String assistantId, String toolId, String arguments) {
        // fail-closed：线不存在/工具不存在都走同一出口，不猜、不兜底执行
        return assistant(assistantId).tools().stream()
                .filter(t -> t.toolId().equals(toolId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "线 " + assistantId + " 未声明工具：" + toolId))
                .executor()
                .execute(arguments);
    }
}
```

**第二步补依赖：线声明契约**。上面构造器注入的 `List<AssistantDefinition>` 指向一份还不存在的契约——现在建它。

`demo/demo05/assistant/definition/AssistantDefinition.java`（**为什么它自己一个文件**：线声明契约要跨目录被宿主与平台消费，Java 硬规则一个 `.java` 只能有一个 public 顶层类型且文件名逐字同名——每个 public 顶层类型单独成文件）：

```java
package demo.demo05.assistant.definition;

import java.util.List;

/**
 * 线声明契约：一条助手线"是什么"的数据——此刻只有线名 + 工具清单。
 * 设计意图：把"线与线的差异"压成纯数据，公共宿主对线的全部认知都来自这个 record，
 * 新增助手线 = 新增一份声明，宿主代码零改动（开闭原则落在数据边界上）。
 * 契约跟着需要长：人设（systemPrompt）要到步骤 6 平台按线取提示词时才有消费者，
 * 现在写了也只是个没人读的死字段——所以本步不写它。
 */
public record AssistantDefinition(String assistantId, List<AssistantTool> tools) {

    /**
     * 线内一个工具：前三个字段是给模型和注册表看的"说明书"，
     * executor 是真正干活的函数——只在业务包内被调用，不跨包传输（跨包只传说明书）。
     */
    public record AssistantTool(String toolId, String description, String inputSchema,
                           ToolExecutor executor) {}

    /**
     * 执行器函数接口：入参是模型生成的 arguments JSON，返回结果 JSON 字符串。
     * 用函数接口而不是类继承：声明类里一个方法引用就能当一个工具，零样板。
     */
    @FunctionalInterface
    public interface ToolExecutor {
        String execute(String arguments);
    }
}
```

先看懂这份契约的格式：此刻两样信息——线名、工具清单（人设步骤 6 才有消费者，提前写就是死字段）；清单里每件工具分两部分，"说明书"（名字/描述/入参 Schema）跨包传输，"执行函数"（executor）只在 assistant 包内被调用——这条纪律，步骤 5 的注册表会再兑现一次。

`demo/demo05/assistant/schema/JsonSchemas.java`（工具入参 Schema 的实体化构造——record + Jackson 序列化产出线格式字符串，禁止手写 JSON 字符串）：

```java
package demo.demo05.assistant.schema;

import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/**
 * Schema 实体与序列化出口：声明类用它把"参数长什么样"表达成 record，
 * 序列化后的字符串就是注册载荷里的 inputSchema（线格式，与 GET /tools 返回完全同源）。
 */
public final class JsonSchemas {

    private JsonSchemas() {}

    /** 单个属性的类型描述（只用到 string/object 两种，够学习态表达）。 */
    public record Prop(String type) {}

    /** JSON Schema 的对象形态：type=object + 属性表 + 必填列表。 */
    public record Schema(String type, Map<String, Prop> properties, List<String> required) {}

    /** 一步到位：构造 object 形态 Schema 并序列化成字符串（声明类只调这一个方法）。 */
    public static String object(ObjectMapper mapper, Map<String, Prop> properties, List<String> required) {
        return mapper.writeValueAsString(new Schema("object", properties, required));
    }
}
```

装备说明书不允许手写 JSON 字符串：用 record 表达、Jackson 序列化产出——说明书格式永远与代码同源，改字段不会出现"文档与线格式两张皮"。

**最后补数据本身：travel 线的声明**——`List<AssistantDefinition>` 里的第一张真表。

`demo/demo05/assistant/definition/TrAssistantDefinition.java`（travel 线的全部代码——一个声明类，第一段：Bean 定义）：

```java
package demo.demo05.assistant.definition;

import demo.demo05.assistant.schema.JsonSchemas;

import tools.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * 旅游线声明：travel 线叫什么（线名）+ 有什么工具（attraction-search）+ 工具怎么执行（方法引用）。
 * 这一个类就是"travel 线接入平台"的全部工作——没有 controller、没有自注册样板。
 * 人设（系统提示词）步骤 6 才补进声明：当下平台用内置台词答话，没人来读声明里的人设。
 */
@Configuration
public class TrAssistantDefinition {

    /** travel 线声明 Bean：宿主 AssistantToolService 收集所有 AssistantDefinition Bean 组成全量线表。 */
    @Bean
    public AssistantDefinition travelLine(ObjectMapper mapper) {
        return new AssistantDefinition(
                "travel",
                List.of(new AssistantDefinition.AssistantTool(
                        // 工具名会原样作为 tools[].function.name 发给供应商 API，
                        // 供应商校验 ^[a-zA-Z0-9_-]+$——禁止点号，层级用中划线
                        "attraction-search",
                        "对个人景点库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。",
                        // Schema 由 record 序列化生成，与线格式永远同源
                        JsonSchemas.object(mapper, Map.of("sql", new JsonSchemas.Prop("string")),
                                List.of("sql")),
                        // 执行器用方法引用挂接：声明与实现同文件，一眼看完一条线
                        this::sqlQuery)));
    }
}
```

`demo/demo05/assistant/definition/TrAssistantDefinition.java`（同文件第二段：attraction-search 执行器，加到类体内）：

```java
    /**
     * attraction-search 执行器：解析模型生成的 arguments → 执行查询 → 结果 record 序列化返回。
     * 错误也要以可行动的 ToolError 返回（不抛异常）：错误回到模型手里它才能自我纠正，
     * 抛异常只会断掉整条 SSE 流。
     */
    private String sqlQuery(String arguments) {
        try {
            // 反序列化而非手解字符串：格式错时 Jackson 报错，被 catch 转成可行动的提示
            SqlQueryArgs args = MAPPER.readValue(arguments, SqlQueryArgs.class);
            // 真实实现接查询引擎（SQL 网关）；此处返回示意数据
            var rows = List.of(new AttractionRow("东京", "浅草寺", 4.6));
            return MAPPER.writeValueAsString(new SqlQueryResult(args.sql(), rows));
        } catch (Exception e) {
            return MAPPER.writeValueAsString(new ToolError("arguments 反序列化失败",
                    "传 JSON 对象，含一个字符串字段 sql，取值为要执行的 SQL 语句；形态参考 GET /tools 返回的 inputSchema"));
        }
    }

    // ---- 以下 record 是执行器的入参/出参实体（本步才用到，零提前） ----

    /** 工具入参实体：arguments JSON 反序列化成它。 */
    record SqlQueryArgs(String sql) {}

    record AttractionRow(String city, String name, double rating) {}

    record SqlQueryResult(String sql, List<AttractionRow> rows) {}

    /** 失败实体：error 说哪错了，fix 告诉怎么改。 */
    record ToolError(String error, String fix) {}
```

看清楚这份声明有多薄：一个 `@Bean` 方法装下 travel 线的全部自我介绍，一个私有方法扛住工具执行——三个烟囱脚本时代，这是一整个工程。

同文件还需一个静态字段（加到类顶部，供执行器序列化/反序列化）：

```java
    // 执行器里直接用 Jackson：声明类不是 Bean 生命周期核心，静态常量比构造注入少一层样板；
    // Boot 的 ObjectMapper 与这里 new 的行为一致（纯 record 映射无定制）
    private static final ObjectMapper MAPPER = new ObjectMapper();
```

**考考声明的效力**：travel 线报到后报得出自己的工具清单吗？编外的"nope 线"来点名，柜台会放行吗？

**✅ 立即验证**：

```bash
curl http://localhost:8081/demo05/assistant/travel/tools
# 预期输出：
# [{"name":"attraction-search","description":"对个人景点库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。","inputSchema":"{\"type\":\"object\",\"properties\":{\"sql\":{\"type\":\"string\"}},\"required\":[\"sql\"]}"}]

curl -s -X POST "http://localhost:8081/demo05/assistant/travel/tools/execute" \
  -H "Content-Type: application/json" \
  -d '{"name":"attraction-search","arguments":"{\"sql\":\"SELECT city, name, rating FROM attractions WHERE rating >= 4.5\"}"}'
# 预期输出（SqlQueryResult 实体序列化：sql 原样带回 + rows 数据）：
# {"sql":"SELECT city, name, rating FROM attractions WHERE rating >= 4.5","rows":[{"city":"东京","name":"浅草寺","rating":4.6}]}

curl http://localhost:8081/demo05/assistant/nope/tools
# 预期输出：500（未注册的助手线：nope——失败也是可观察出口；08 篇统一异常体后转 404 语义）
```

**失败排查**：404 → Controller 没被扫到（启动类是否在 `demo.demo05` 包根）；`travel/tools` 空数组 → `TrAssistantDefinition` 的 `@Bean` 方法没生效（确认类上有 `@Configuration`）；JSON 转义报错 → `arguments` 里的引号要转义（工具入参是 JSON 字符串）。

---
### 步骤 5：工具注册表与远程工具回调（平台接住助手线的工具）

**步骤进度 · 步骤 5/9**：编排会记事了，但模型解决不了"实时数据"——该让它动用助手线的真实工具了。注册表开张受理声明，远程回调就位。本步牵出注册制的两条旅程：

```mermaid
sequenceDiagram
    autonumber
    participant Army as 助手线（assistant 包）
    participant Desk as 注册端点（注册窗口）
    participant Reg as 线注册表（ToolRegistryService）
    participant Staff as 编排（ChatService）
    participant LLM as 模型
    rect rgb(240, 244, 248)
    Note over Army,Reg: 旅程一 · 接入报到（每条线一次，重启自动重报）
    Army->>Desk: 交声明：线名+工具清单（人设步骤 6 起随声明上报）
    Desk->>Reg: 登记入册（重复报到覆盖旧条目）
    end
    rect rgb(248, 244, 238)
    Note over Army,LLM: 旅程二 · 对话与工具调用（每次请求）
    Staff->>Reg: 按线解析本线工具
    Staff->>LLM: 携人设与工具请教
    LLM-->>Staff: 点名要用某件工具
    Staff->>Army: 远程回调持 HTTP 请求回原线执行
    Army-->>Staff: 工具结果回传
    Staff->>LLM: 结果交还，继续生成
    end
```

**为什么**：模型解决不了"实时数据"，要让模型调**助手线的工具**——但助手线与平台之间**没有 Java 依赖**（§1.2 包边界规矩的直接推论），工具对象传不过来，能传的只有"说明书"：名字、描述、入参 Schema。所以平台侧需要两样东西：**线注册表**（`ToolRegistryService`，记住每条线注册的工具描述——注册制下"线上有什么工具"的平台侧唯一事实源，放 `platform/service/`）与**远程工具回调**（`RemoteToolCallback` 实现 Spring AI 的 `ToolCallback` 接口，放 `platform/callback/`——模型发起工具调用时，它通过 HTTP 调助手线宿主的 `/tools/execute` 端点拿结果。这正是真实微服务工具服务的通信形态，04 篇会把注册表独立成 toolhub 组件包）。注意执行器函数不跨包——跨包传输的永远是声明数据。至于每条线的人设（系统提示词），它也走注册通道，但要到步骤 6 平台按线取人设时才登记进注册表——本步它还没有消费者。

旅程一从入口开写：注册端点。

`demo/demo05/platform/controller/ToolhubController.java`（注册端点，薄壳转发）：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.service.ToolRegistryService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo05/toolhub")
public class ToolhubController {

    private final ToolRegistryService registry;

    public ToolhubController(ToolRegistryService registry) {
        this.registry = registry;
    }

    // 请求载荷 record：线身份 + 工具描述清单——这就是"跨包只传声明不传实现"的线格式。
    // 没有 systemPrompt：本步没人消费它（对话还走内置台词），步骤 6 平台按线取人设时再加
    public record RegisterRequest(String assistantLine,
                                  List<ToolRegistryService.ToolSpec> tools) {}

    @PostMapping("/register")
    public Map<String, String> register(@RequestBody RegisterRequest req) {
        // 覆盖式注册（注册表先删后加）：重启重复上线幂等，不堆积脏数据
        registry.register(req.assistantLine(), req.tools());
        return Map.of("status", "registered", "assistant", req.assistantLine());
    }

    /** 查询端点：注册表内容接口可观察（验证自注册是否成功的出口）。 */
    @GetMapping("/tools")
    public Map<String, List<String>> tools() {
        return registry.registeredToolNames();
    }
}
```

端点把注册动作委托给 `ToolRegistryService`——建它。

`demo/demo05/platform/service/ToolRegistryService.java`（单实现直接写类，不建接口；platform 内部 chat 同包跨功能目录直注）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.client.AssistantToolClient;
import demo.demo05.platform.callback.RemoteToolCallback;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** 线注册表：助手线（经注册端点）→ 线声明（线名 + 工具描述）；按线解析出可调用的 ToolCallback。 */
@Service
public class ToolRegistryService {

    /** 工具描述（跨包能传的三样东西：名字、描述、入参 Schema）。 */
    public record ToolSpec(String name, String description, String inputSchema) {}

    /** 注册条目：线身份 + 工具集——本步只登记"有什么工具"；人设步骤 6 随字段生长进注册表。 */
    private record Registration(String assistantLine, List<ToolSpec> tools) {}

    // CopyOnWriteArrayList：注册是极低频写、resolve 是每请求读——写时复制让读无锁
    private final List<Registration> registrations = new CopyOnWriteArrayList<>();

    // ★ 本步新增：工具执行客户端字段与构造器——resolve 产出的远程回调执行时要靠它打助手线的 HTTP 端点
    private final AssistantToolClient toolClient;

    public ToolRegistryService(AssistantToolClient toolClient) {
        this.toolClient = toolClient;
    }

    /** 注册：助手线启动时（或手动 curl）调用。重复注册以最后一次为准（重启自注册幂等语义）。 */
    public void register(String assistantLine, List<ToolSpec> tools) {
        // 先删后加：同一线重复注册覆盖旧条目——重启/重复上线不会堆积脏数据
        registrations.removeIf(r -> r.assistantLine().equals(assistantLine));
        registrations.add(new Registration(assistantLine, tools));
    }

    /** 按助手线 + 声明的工具名过滤，产出真正可执行的远程回调。 */
    public List<ToolCallback> resolve(String assistantLine, List<String> requestedTools) {
        // 双重过滤即"声明即边界"：线不匹配/名字没在请求里声明，都不进模型视野——
        // 未授权工具对模型是"不存在"，而不是"存在但被拒"（不给她诱惑）
        return registrations.stream()
                .filter(r -> r.assistantLine().equals(assistantLine))
                .flatMap(r -> r.tools().stream())
                .filter(spec -> requestedTools.contains(spec.name()))
                .map(spec -> (ToolCallback) new RemoteToolCallback(assistantLine, spec, toolClient))   // ★ 本步修改：原为 new RemoteToolCallback(assistantLine, spec)——补传执行客户端
                .toList();
    }

    /** 查询已注册的全部线:工具名（管理端点用，验证注册是否成功）。 */
    public Map<String, List<String>> registeredToolNames() {
        // distinct 去重兜底：覆盖式注册后理论上无重复，保留 distinct 让展示永远稳定
        return Map.of("assistants", registrations.stream()
                .flatMap(r -> r.tools().stream().map(spec -> r.assistantLine() + ":" + spec.name()))
                .distinct()
                .toList());
    }
}
```

`resolve(...)` 的返回列表里装着 `RemoteToolCallback`——它还不存在，建它。

`demo/demo05/platform/callback/RemoteToolCallback.java`：

```java
package demo.demo05.platform.callback;

import demo.demo05.platform.client.AssistantToolClient;
import demo.demo05.platform.service.ToolRegistryService;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

/** 远程工具回调：模型发起工具调用 → HTTP 打助手线的 /tools/execute 拿结果。 */
public class RemoteToolCallback implements ToolCallback {

    // 这两个字段是回调的"身份"：闭包携带，执行期不需要回查注册表——回调自包含
    private final String assistantLine;
    private final ToolRegistryService.ToolSpec spec;
    // ★ 本步修改：原为 RestClient.create() 内联字段——换注入的声明式客户端（跨包通信一律 @HttpExchange，
    // 装配在 ToolClientConfig；执行链是模型工具调用的同步方法，同步 RestClientAdapter 即可）
    private final AssistantToolClient toolClient;

    // ★ 本步修改：原为 (String, ToolSpec) 双参构造器——追加客户端入参（由 ToolRegistryService 注入传导）
    public RemoteToolCallback(String assistantLine, ToolRegistryService.ToolSpec spec,
                              AssistantToolClient toolClient) {
        this.assistantLine = assistantLine;
        this.spec = spec;
        this.toolClient = toolClient;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        // 模型看到的工具三要素直接来自注册的 spec：平台不加工、不翻译，声明什么就是什么
        return ToolDefinition.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(spec.inputSchema())
                .build();
    }

    @Override
    public String call(String toolInput) {
        // 学习态：同步 HTTP 自调用 localhost:8081；生产态 = 独立 tool-service + 超时/重试/熔断（04/08 篇）
        // 注意：toolInput 是模型生成的 arguments JSON 原样透传——格式对错由助手线 service 的反序列化兜底
        // ★ 本步修改：原为 http.post().uri(...).body(...).retrieve().body(String.class) 手写调用链——
        // 换接口方法调用（HTTP 细节收进接口注解，这里只剩业务语义）
        return toolClient.execute(assistantLine, Map.of("name", spec.name(), "arguments", toolInput));
    }
}
```

`RemoteToolCallback` 引用的 `AssistantToolClient` 还不存在——它就是"平台 → 助手线"的**声明式 HTTP 接口**（`@HttpExchange`）。这里把跨包通信的口径一次讲透：平台不 import 助手线任何类（包间零 Java 依赖），也不在业务代码里手写 WebClient/RestClient 调用链——HTTP 的 URL、方法、参数绑定全部收进一个接口的注解里，Spring 在装配期用 `HttpServiceProxyFactory` 给接口生成动态代理，业务代码调用接口方法 = 发 HTTP。**生产态把 tool-service 拆成独立进程时，改的只有装配处那一个 baseUrl，接口和业务代码零改动**——通信形态就是拆分后的真实形态。

`demo/demo05/platform/client/AssistantToolClient.java`（绿地类：跨包消费的声明式接口自己一个文件——一个 `.java` 只能有一个 public 顶层类型）：

```java
package demo.demo05.platform.client;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

import java.util.Map;

/**
 * 助手线工具执行客户端：平台 → 助手线宿主的声明式 HTTP 接口。
 * 跨包只传 JSON 契约——方法签名（参数名/类型/返回类型）就是契约本身，
 * 与助手线 AssistantToolController 的端点定义逐字对齐（{assistant} 占位符 ↔ @PathVariable）。
 */
public interface AssistantToolClient {

    /**
     * 同步执行一次工具调用。
     * @param line 助手线标识，绑定 URL 模板的 {assistant} 占位符
     * @param body 载荷 record 序列化产物：name=工具名、arguments=模型生成的入参 JSON
     * @return 助手线执行结果文本，原样回给模型
     */
    @PostExchange("/demo05/assistant/{assistant}/tools/execute")
    String execute(@PathVariable String assistant, @RequestBody Map<String, Object> body);
}
```

接口只是"说明书"，代理没人造就不会动——在 `config/` 里装配（这就是唯一知道"对端在哪"的地方）：

`demo/demo05/platform/config/ToolClientConfig.java`（绿地类）：

```java
package demo.demo05.platform.config;

import demo.demo05.platform.client.AssistantToolClient;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 远程工具执行客户端装配：唯一知道"对端在哪"的地方。
 * 用同步 RestClientAdapter——模型工具执行是同步方法（ToolCallback.call 返回 String），
 * 学习态回调链不走响应式管道；生产态拆独立进程只改下面这一个 baseUrl。
 */
@Configuration
public class ToolClientConfig {

    @Bean
    public AssistantToolClient assistantToolClient() {
        RestClient http = RestClient.builder()
                .baseUrl("http://localhost:8081")   // 学习态单进程自环；生产态 = tool-service 独立地址
                .build();
        // createClient 生成接口的动态代理：方法调用 → 读注解元数据 → 组装 HTTP 请求发出去
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(http))
                .build()
                .createClient(AssistantToolClient.class);
    }
}
```

三块拼图（注册表、远程回调、注册端点）就位，现在接进对话主链——编排按线解析工具并挂上回调。改动点不多，★ 标注逐行指给你。

在 `demo/demo05/platform/service/ChatService.java` **整类替换为**（新增工具注册表：`ToolRegistryService` 注入 + `.tools(...)` 挂接 + `enabledTools` 参数；其余与步骤 3 一致）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.memory.SessionMemory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.util.List;

/** 对话业务：平台唯一的对话逻辑所在（Controller 只转发）。 */
@Service
public class ChatService {

    // ★ 本步新增：toolRegistry 字段与构造器第 4 个参数（步骤 4 版本只有前三个）
    private final ChatClient client;
    private final SessionMemory sessionMemory;
    private final ChatMemory chatMemory;
    // 工具注册表：resolve 出的回调列表每请求现算（注册表可变，不能启动时缓存）
    private final ToolRegistryService toolRegistry;

    // ★ 本步修改：构造器追加第 4 参 toolRegistry（步骤 3 版本只有 3 个参数）
    public ChatService(ChatClient client, SessionMemory sessionMemory,
                       ChatMemory chatMemory, ToolRegistryService toolRegistry) {
        this.client = client;
        this.sessionMemory = sessionMemory;
        this.chatMemory = chatMemory;
        this.toolRegistry = toolRegistry;
    }

    // ★ 本步修改：方法签名增加第 4 个参数 enabledTools（步骤 3 版本只有 3 个参数）
    public Flux<ServerSentEvent<AgentEvent>> chat(String assistantLine, String sessionId,
                                                  String message,
                                                  List<String> enabledTools) {
        // 由谁声明用哪些工具是产品决策：v1 前端显式传；04 篇后演进为权限策略按线自动下发
        return client
                .prompt()
                .system(resolveSystemPrompt(assistantLine))
                .advisors(a -> a
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build()) // 记忆 Advisor 显式挂载（见步骤 4 说明）
                        .param(ChatMemory.CONVERSATION_ID,
                                sessionMemory.conversationId(assistantLine, sessionId)))
                // ★ 本步新增：挂接本线已注册的远程工具（步骤 4 版本没有这一行）
                // tools(...) 接受 ToolCallback 列表：这些回调的 name/description/inputSchema
                // 会作为 tools[].function 发给模型——模型决定何时调，执行由 Spring AI 框架接住
                .tools(toolRegistry.resolve(assistantLine, enabledTools))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }

    private String resolveSystemPrompt(String assistantLine) {
        return switch (assistantLine) {
            case "travel" -> "你是旅游助手，只执行只读 SQL 查询并解释结果。";
            default -> "你是通用助手。";
        };
    }
}
```

编排这头会把工具挂进请求，前台那头也得同步——`ChatRequest` 加上 `enabledTools` 点单栏并透传。契约是两边的：只改一头，另一头就在运行期用 NPE 给你表演节目。

在 `demo/demo05/platform/controller/ChatController.java` **整类替换为**（`ChatRequest` 增加 `enabledTools` 字段并透传——本步才用到，零提前；其余与步骤 2 一致）：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.event.AgentEvent;
import demo.demo05.platform.service.ChatService;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

import java.util.List;

@RestController
@RequestMapping("/demo05/chat")
public class ChatController {

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    // ★ 本步修改：ChatRequest 增加第 4 个字段 enabledTools（步骤 3 版本只有 assistantLine/sessionId/message）
    public record ChatRequest(String assistantLine, String sessionId,
                              String message,
                              List<String> enabledTools) {
    }

    // ★ 本步修改：chat.chat(...) 调用末尾透传 req.enabledTools()（步骤 3 版本只传 3 个参数）
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        // 前端传 null 时 Jackson 映射为 null——resolve 侧 filter 对 null 名单会 NPE，
        // 调用方约定：不启用工具就传空数组 []（curl 验证里就是这么传的）
        return chat.chat(req.assistantLine(), req.sessionId(),
                req.message(), req.enabledTools());
    }
}
```

**考考注册表的接待与远程回调的脚程**：travel 线把工具清单送到注册表，再让模型点名动用 attraction-search——请求能穿包边界走一个来回吗？

**✅ 立即验证**（先手动注册 travel 工具——第 6 步会把这一步自动化）：

```bash
curl -s -X POST "http://localhost:8081/demo05/toolhub/register" \
  -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","systemPrompt":"你是旅游助手，只执行只读 SQL 查询并解释结果。","tools":[{"name":"attraction-search","description":"对个人景点库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。","inputSchema":"{\"type\":\"object\",\"properties\":{\"sql\":{\"type\":\"string\"}},\"required\":[\"sql\"]}"}]}'
# 预期输出：
# {"status":"registered","assistant":"travel"}

curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：
# {"assistants":["travel:attraction-search"]}

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-tool","message":"查一下评分 4.5 以上的景点","enabledTools":["attraction-search"]}' | grep -c 浅草寺
# 预期输出：1（模型经 RemoteToolCallback → HTTP → TrAssistantDefinition 的执行器拿到示意数据）
```

**失败排查**：`grep -c` 为 0 → 注册没成功（先查 `/demo05/toolhub/tools`）；有注册但不调用 → `enabledTools` 漏传或与注册名不一致（静默过滤是设计：声明即边界）。

---

### 步骤 6：公共自注册 + 提示词收口（干掉手动 curl，一份代码服务所有线）

**步骤进度 · 步骤 6/9**：接入还要人肉跑腿（上一步的手动 curl），就是烟囱病换了个姿势。设自动注册：应用就绪一响自动上报全部声明；编排从此照声明念人设，不再背台词。

```mermaid
flowchart LR
    START["应用启动完成<br/>ApplicationReadyEvent"] --> PUB["AssistantPublishService<br/>收齐三份声明"]
    PUB -->|"HTTP POST /demo05/toolhub/register<br/>（此刻 8081 已在监听）"| REG["ToolRegistryService<br/>声明进注册表"]
    REG --> READY["平台认识全部助手线<br/>手动 curl 注册成为历史"]
    style START fill:#e3f2fd
    style READY fill:#e8f5e9
```

**为什么**：上一步手动 `curl` 注册能跑通，但"每条助手线上线都要人肉注册"就是烟囱病。注册制的回答不是"给每条线写一个自注册 Config"（那还是复制），而是**公共的 `AssistantPublishService` 一份**：应用就绪后遍历全部 `AssistantDefinition` Bean，把每条线的声明 POST 给平台注册端点。同时本步还是**契约的收网时刻**——前五步你将就了两处"明知是两份数据"：`resolveSystemPrompt` 的 switch 台词，和声明里缺席的人设字段。现在人设有了消费者（平台要按线取提示词），于是按"契约跟着需要长"的规矩，本步四件事顺着一条链走：**声明长出 systemPrompt 字段 → 自注册把它报上去 → 注册表存下并提供查询 → 编排删掉 switch 改从注册表念**。提示词的数据源从 ChatService 代码回归 `TrAssistantDefinition` 声明，**双份归一**：改提示词不改平台代码（03 篇 controlplane / 07 篇灰度版本化都在这个收口上生长）。

**第一件事：契约长字段。** `demo/demo05/assistant/definition/AssistantDefinition.java` **整类替换为**（唯一改动 = record 头多一个字段）：

```java
package demo.demo05.assistant.definition;

import java.util.List;

/**
 * 线声明契约：一条助手线"是什么"的数据。
 * 设计意图：把"线与线的差异"压成纯数据，公共宿主对线的全部认知都来自这个 record，
 * 新增助手线 = 新增一份声明，宿主代码零改动（开闭原则落在数据边界上）。
 */
// ★ 本步新增：systemPrompt 字段（步骤 4 版本只有 assistantId 与 tools 两个）——
// 本步起平台按线取人设，这个字段终于有了消费者；步骤 2 时写它只会是个没人读的死字段
public record AssistantDefinition(String assistantId, String systemPrompt, List<AssistantTool> tools) {

    /**
     * 线内一个工具：前三个字段是给模型和注册表看的"说明书"，
     * executor 是真正干活的函数——只在业务包内被调用，不跨包传输（跨包只传说明书）。
     */
    public record AssistantTool(String toolId, String description, String inputSchema,
                           ToolExecutor executor) {}

    /**
     * 执行器函数接口：入参是模型生成的 arguments JSON，返回结果 JSON 字符串。
     * 用函数接口而不是类继承：声明类里一个方法引用就能当一个工具，零样板。
     */
    @FunctionalInterface
    public interface ToolExecutor {
        String execute(String arguments);
    }
}
```

record 加字段会连带改所有构造调用——目前全工程只有 travel 一个声明 Bean。**第二件事：travel 声明补上人设实参**。`demo/demo05/assistant/definition/TrAssistantDefinition.java` 的 `travelLine` 方法**整方法替换为**（方法体其余部分与步骤 2 一致）：

```java
    /** travel 线声明 Bean：宿主 AssistantToolService 收集所有 AssistantDefinition Bean 组成全量线表。 */
    @Bean
    public AssistantDefinition travelLine(ObjectMapper mapper) {
        return new AssistantDefinition(
                "travel",
                // ★ 本步新增：第二实参 systemPrompt（步骤 4 版本此处只有线名与工具两个实参）——
                // 人设随声明注册上报，平台对话按线取用；改文案只改这里，不再动平台代码
                "你是旅游助手，只执行只读 SQL 查询并解释结果。",
                List.of(new AssistantDefinition.AssistantTool(
                        // 工具名会原样作为 tools[].function.name 发给供应商 API，
                        // 供应商校验 ^[a-zA-Z0-9_-]+$——禁止点号，层级用中划线
                        "attraction-search",
                        "对个人景点库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作。",
                        // Schema 由 record 序列化生成，与线格式永远同源
                        JsonSchemas.object(mapper, Map.of("sql", new JsonSchemas.Prop("string")),
                                List.of("sql")),
                        // 执行器用方法引用挂接：声明与实现同文件，一眼看完一条线
                        this::sqlQuery)));
    }
```

**第三件事：自注册把人设报上去**。`demo/demo05/assistant/service/AssistantPublishService.java`（公共自注册：所有线共用，新增线零改动）：

```java
package demo.demo05.assistant.service;

import demo.demo05.assistant.client.ToolhubClient;
import demo.demo05.assistant.definition.AssistantDefinition;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 线自注册服务（公共宿主件）：应用就绪后把全部线声明 POST 给平台。
 * 所有线共用这一个方法——自注册是公共能力，不是每条线的私有样板。
 */
@Service
public class AssistantPublishService {

    // ★ 本步修改：原为 RestClient.create() 内联字段——换注入的声明式客户端（跨包通信一律 @HttpExchange，
    // 接口与装配见下方两个新文件；生产态 = 独立注册中心 + 失败重试（03/04 篇））
    private final ToolhubClient toolhub;
    private final List<AssistantDefinition> assistants;

    // ★ 本步修改：原为 (List<AssistantDefinition>) 单参构造器——追加注册客户端入参
    // 注入全部线声明 Bean：Spring 的 List 注入就是单体里的"服务发现"
    public AssistantPublishService(ToolhubClient toolhub, List<AssistantDefinition> assistants) {
        this.toolhub = toolhub;
        this.assistants = assistants;
    }

    // ★ 时序关键：用 ApplicationReadyEvent 而不是 @PostConstruct——装配期 Netty 还没监听 8081，
    // 自注册必然 Connection refused；应用完全就绪（端口已监听）后才能发 HTTP
    @EventListener(ApplicationReadyEvent.class)
    void publishAllAssistants() {
        for (AssistantDefinition assistant : assistants) {
            // 载荷由 record/Map 序列化（禁止手写 JSON 字符串）；inputSchema 原样转发声明里生成好的线格式
            // ★ 本步修改：原为 http.post().uri(...).body(...).retrieve().toBodilessEntity() 手写调用链——
            // 换接口方法调用（URL/方法收进 ToolhubClient 注解）
            toolhub.register(Map.of(
                    "assistantLine", assistant.assistantId(),
                    // ★ 本步新增：人设条目（步骤 5 版本载荷只有 assistantLine 与 tools 两样）——
                    // 声明里刚长出的 systemPrompt 从这里上报给平台
                    "systemPrompt", assistant.systemPrompt(),
                    "tools", assistant.tools().stream()
                            .map(t -> Map.of("name", t.toolId(),
                                    "description", t.description(),
                                    "inputSchema", t.inputSchema()))
                            .toList()));
        }
    }
}
```

`AssistantPublishService` 引用的 `ToolhubClient` 是"助手线 → 平台注册端点"的声明式接口——与步骤 5 的 `AssistantToolClient` 同一套口径，不再赘述；差异只有一处值得看：自注册跑在**启动线程**（`ApplicationReadyEvent` 回调），不是 WebFlux EventLoop，所以装配走**同步** `RestClientAdapter`，接口方法直接写同步返回类型 `void`。

`demo/demo05/assistant/client/ToolhubClient.java`（绿地类）：

```java
package demo.demo05.assistant.client;

import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

import java.util.Map;

/**
 * 注册中心客户端：助手线 → 平台注册端点的声明式 HTTP 接口。
 * 方法签名即契约：载荷字段（assistantLine/systemPrompt/tools）与
 * ToolhubController.RegisterRequest 的字段逐字对齐——跨包只传 JSON，不传类型。
 */
public interface ToolhubClient {

    /** 覆盖式注册一条线的声明（重复注册以最后一次为准，重启幂等）。 */
    @PostExchange("/demo05/toolhub/register")
    void register(@RequestBody Map<String, Object> payload);
}
```

`demo/demo05/assistant/config/ToolhubClientConfig.java`（绿地类）：

```java
package demo.demo05.assistant.config;

import demo.demo05.assistant.client.ToolhubClient;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * 注册客户端装配：唯一知道"平台在哪"的地方。
 * 同步 RestClientAdapter——自注册跑在启动线程（ApplicationReadyEvent），同步接口即可；
 * 生产态注册中心拆独立进程，只改这里一个 baseUrl。
 */
@Configuration
public class ToolhubClientConfig {

    @Bean
    public ToolhubClient toolhubClient() {
        RestClient http = RestClient.builder()
                .baseUrl("http://localhost:8081")   // 学习态单进程自环；生产态 = registry-service 独立地址
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(http))
                .build()
                .createClient(ToolhubClient.class);
    }
}
```

**第四件事：注册端点收下人设**。在 `demo/demo05/platform/controller/ToolhubController.java` **整类替换为**（`RegisterRequest` 增加 `systemPrompt` 字段并透传；其余与步骤 5 一致）：

```java
package demo.demo05.platform.controller;

import demo.demo05.platform.service.ToolRegistryService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo05/toolhub")
public class ToolhubController {

    private final ToolRegistryService registry;

    public ToolhubController(ToolRegistryService registry) {
        this.registry = registry;
    }

    // ★ 本步修改：RegisterRequest 增加第 2 个字段 systemPrompt（步骤 5 版本只有 assistantLine 与 tools）——
    // 声明长出人设后，注册载荷跟着长：契约是两边的，只改一头另一头就 400
    public record RegisterRequest(String assistantLine, String systemPrompt,
                                  List<ToolRegistryService.ToolSpec> tools) {}

    @PostMapping("/register")
    public Map<String, String> register(@RequestBody RegisterRequest req) {
        // 覆盖式注册（注册表先删后加）：重启重复上线幂等，不堆积脏数据
        // ★ 本步修改：转发补上 req.systemPrompt()（步骤 5 版本只传 assistantLine 与 tools）
        registry.register(req.assistantLine(), req.systemPrompt(), req.tools());
        return Map.of("status", "registered", "assistant", req.assistantLine());
    }

    /** 查询端点：注册表内容接口可观察（验证自注册是否成功的出口）。 */
    @GetMapping("/tools")
    public Map<String, List<String>> tools() {
        return registry.registeredToolNames();
    }
}
```

**第五件事：注册表存下人设并提供查询**。在 `demo/demo05/platform/service/ToolRegistryService.java` **整类替换为**（`Registration` 加 `systemPrompt`、`register` 加参、新增 `resolveSystemPrompt` 查询方法；其余与步骤 5 一致）：

```java
package demo.demo05.platform.service;

import demo.demo05.platform.client.AssistantToolClient;
import demo.demo05.platform.callback.RemoteToolCallback;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** 线注册表：助手线（经注册端点）→ 线声明（线名 + 人设 + 工具描述）；按线解析工具与人设。 */
@Service
public class ToolRegistryService {

    /** 工具描述（跨包能传的三样东西：名字、描述、入参 Schema）。 */
    public record ToolSpec(String name, String description, String inputSchema) {}

    // ★ 本步修改：Registration 增加第 2 个字段 systemPrompt（步骤 5 版本只有 assistantLine 与 tools）——
    // 至此"线是什么"在平台侧的唯一事实源齐了：线名 + 人设 + 工具集
    private record Registration(String assistantLine, String systemPrompt, List<ToolSpec> tools) {}

    // CopyOnWriteArrayList：注册是极低频写、resolve/resolveSystemPrompt 是每请求读——写时复制让读无锁
    private final List<Registration> registrations = new CopyOnWriteArrayList<>();

    private final AssistantToolClient toolClient;

    public ToolRegistryService(AssistantToolClient toolClient) {
        this.toolClient = toolClient;
    }

    // ★ 本步修改：register 签名增加第 2 参 systemPrompt 并存入条目（步骤 5 版本无此参）
    public void register(String assistantLine, String systemPrompt, List<ToolSpec> tools) {
        // 先删后加：同一线重复注册覆盖旧条目——重启/重复上线不会堆积脏数据
        registrations.removeIf(r -> r.assistantLine().equals(assistantLine));
        registrations.add(new Registration(assistantLine, systemPrompt, tools));
    }

    // ★ 本步新增：按线取系统提示词——ChatService 的 switch 台词在本篇终于有了正式替代
    public String resolveSystemPrompt(String assistantLine) {
        return registrations.stream()
                .filter(r -> r.assistantLine().equals(assistantLine))
                .findFirst()
                .map(Registration::systemPrompt)
                // 线没注册时给通用兜底：对话可用但无线特色——比 500 更合理的降级
                .orElse("你是通用助手。");
    }

    /** 按助手线 + 声明的工具名过滤，产出真正可执行的远程回调。 */
    public List<ToolCallback> resolve(String assistantLine, List<String> requestedTools) {
        // 双重过滤即"声明即边界"：线不匹配/名字没在请求里声明，都不进模型视野——
        // 未授权工具对模型是"不存在"，而不是"存在但被拒"（不给她诱惑）
        return registrations.stream()
                .filter(r -> r.assistantLine().equals(assistantLine))
                .flatMap(r -> r.tools().stream())
                .filter(spec -> requestedTools.contains(spec.name()))
                .map(spec -> (ToolCallback) new RemoteToolCallback(assistantLine, spec, toolClient))
                .toList();
    }

    /** 查询已注册的全部线:工具名（管理端点用，验证注册是否成功）。 */
    public Map<String, List<String>> registeredToolNames() {
        // distinct 去重兜底：覆盖式注册后理论上无重复，保留 distinct 让展示永远稳定
        return Map.of("assistants", registrations.stream()
                .flatMap(r -> r.tools().stream().map(spec -> r.assistantLine() + ":" + spec.name()))
                .distinct()
                .toList());
    }
}
```

自动注册与人设收口都就位，最后一刀：编排不再背诵 travel 线台词（switch 硬编码删除），念的每句人设都来自注册表的声明——提示词从代码回归数据。

在 `demo/demo05/platform/service/ChatService.java` 把 `resolveSystemPrompt` 方法**整方法替换为**（复用步骤 5 已注入的 `toolRegistry` 字段——注册表依赖早就到位，本步零新增字段、构造器零改动；switch 硬编码就此删除，提示词回归注册数据）：

```java
    // ★ 本步修改：整个方法体从 switch 硬编码替换为注册表查询——
    // 删掉了原 switch 的全部行；travel/general/reading 提示词改由各线声明类经注册上送。
    // 调用的 toolRegistry 就是步骤 5 构造器注入的那个字段，无需任何新依赖
    private String resolveSystemPrompt(String assistantLine) {
        // 提示词是"线是什么"的一部分：跟线注册进来，按线取用——改提示词不再动平台代码
        return toolRegistry.resolveSystemPrompt(assistantLine);
    }
```

**考考自动注册的自觉**：重启应用（注册表清空），不派人肉跑腿——自动注册会把全部声明重新报上去吗？编排念的人设，还是不是声明里那句？

**✅ 立即验证**（重启应用——清掉进程内存的注册表，验证自注册 + 提示词收口生效）：

```bash
# 重启后不要手动 curl register，直接：
curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：
# {"assistants":["travel:attraction-search"]}

# 提示词收口的行为证据：travel 对话的自我介绍应体现旅游助手角色（提示词来自 TrAssistantDefinition 注册）
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-r2","message":"用一句话介绍你自己","enabledTools":[]}'
# 预期：delta 内容是"旅游助手"角色描述；把 assistantLine 换成未注册的 "xx" 再问，应答"通用助手"（兜底降级）

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-r2b","message":"查一下评分 4.5 以上的景点","enabledTools":["attraction-search"]}' | grep -c 浅草寺
# 预期输出：1
```

**失败排查**：`/toolhub/tools` 为空 → 自注册没执行（启动日志 grep `ApplicationReadyEvent` 确认方法被调用；若改动时不小心换回了 `@PostConstruct`，会复现下方"时序坑"的 Connection refused）；自我介绍不像旅游助手 → `resolveSystemPrompt` 的 switch 没删干净（还在用硬编码分支）。

> **时序坑原理（初学者必看——为什么是 `@EventListener(ApplicationReadyEvent)` 而不是 `@PostConstruct`）**：Spring 的启动顺序是"先装配 Bean、后启动 Web 服务器"——`@PostConstruct` 在 **Bean 初始化阶段**执行，此时 Netty 还没开始监听 8081，往 `localhost:8081` 发 HTTP 必然 `Connection refused`（100% 复现，不是概率）。`ApplicationReadyEvent` 在应用**完全就绪**（端口已监听）后才发布，此时自注册才能成功。这个坑本身就是"进程内启动时序"的真实教训；生产态注册中心（04 篇）在此之上还有重试机制兜底。

---

### 步骤 7：跨线隔离 = 再写一份声明（general 线上线）

**步骤进度 · 步骤 7/9**：第二条助手线接入——只交一份声明，这就是注册制的直接红利。顺手验一条铁律：别的线的工具，不可窥探。

**为什么**：三座烟囱的痛点之一是"工具重复 + 越权使用"。注册表按助手线分组后，`resolve` 的过滤让**跨线工具天然不可见**——travel 的对话只能解析出 travel 注册的工具。现在接 general 线：**只写一个声明类**（没有 controller、没有自注册 config——公共宿主在步骤 2/6 已经全部就位，这就是注册制的直接红利），重启即完成"general 线上线"。手续简单到可以反复核对：真没漏交材料？真没有——一份声明就是全部材料。

`demo/demo05/assistant/definition/GeAssistantDefinition.java`（与 TrAssistantDefinition 同构的声明类——同构的只是"形状"，内容全是 general 线自己的）：

```java
package demo.demo05.assistant.definition;

import demo.demo05.assistant.schema.JsonSchemas;

import tools.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * 通用助手线声明：提示词 + todo-create 工具。与 travel 线没有共享代码——
 * 共享的是宿主（controller/service/publish），声明之间本来就互不相干。
 */
@Configuration
public class GeAssistantDefinition {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Bean
    public AssistantDefinition generalLine() {
        return new AssistantDefinition(
                "general",
                "你是通用助手，回答日常问题。",
                List.of(new AssistantDefinition.AssistantTool(
                        "todo-create",
                        "创建一条待办事项并返回待办号。",
                        JsonSchemas.object(MAPPER,
                                Map.of("userId", new JsonSchemas.Prop("string"),
                                        "description", new JsonSchemas.Prop("string")),
                                List.of("userId", "description")),
                        this::createTodo)));
    }

    private String createTodo(String arguments) {
        // 真实实现接待办应用；此处返回示意待办号
        // hashCode 只为演示生成稳定假单号：同参数重复调用返回同一单号（幂等演示），不要当真实 ID 用
        return "todo-" + Integer.toHexString(arguments.hashCode());
    }
}
```

**考考隔离铁律**：travel 线的来客点名要 general 线的工具——注册表会给吗？

**✅ 立即验证**（重启，自注册自动带上 general 线）：

```bash
# travel 的对话请求 general 的工具 → 注册表解析不出，模型侧看不到
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"travel","sessionId":"s-x","message":"帮我建一条待办","enabledTools":["todo-create"]}'
# 预期：输出中没有 ticket- 开头的待办号（模型无工具可用，只能口头说明）

curl http://localhost:8081/demo05/toolhub/tools
# 预期输出（general 自注册也生效了）：
# {"assistants":["travel:attraction-search","general:todo-create"]}
```

**失败排查**：`/toolhub/tools` 缺 `general:todo-create` → 重启没执行（自注册挂在 `ApplicationReadyEvent`，回看步骤 6 的时序坑）；travel 侧输出里出现了 `todo-` 待办号 → 不应发生（`resolve` 双重过滤失效，回查步骤 5 的按线过滤逻辑）。

---

### 步骤 8：三条助手线齐活（reading 上线，平台代码零改动）

**步骤进度 · 步骤 8/9**：第三条助手线接入，三条助手线齐编——这一步你应该只写了数据（一份声明），没动一行平台与宿主代码。

**为什么**：铺第三条线——这一步你应该感觉到"只是填数据"：一个声明类，**平台与宿主代码一行不改**（步骤 2 宿主 + 步骤 6 公共自注册的红利）。这正是平台"能力复用、助手自治"目标的第一次兑现：**新增一条线的成本 = 一份声明的字数**。

`demo/demo05/assistant/definition/RdAssistantDefinition.java`（与 general 线同构的声明类：类骨架——`@Configuration` + 静态 `MAPPER` + `@Bean` 方法 + 私有执行器——照抄 GeAssistantDefinition，五处内容换成 reading 自己的：提示词"你是读书助手，基于个人书摘笔记回答。"、工具 `book-search`、描述"在个人书摘笔记库中检索与关键词相关的段落。"、Schema 属性 `keyword:string` 必填、执行返回拼关键词的示意命中串。完整代码如下，可整文件直接抄——执行器比 general 多一步关键词解析（返回串要把关键词拼回去），错误处理沿用 travel 线的 ToolError 纪律）：

```java
package demo.demo05.assistant.definition;

import demo.demo05.assistant.schema.JsonSchemas;

import tools.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * 读书线声明：提示词 + book-search 工具。与 travel/general 线没有共享代码——
 * 共享的是宿主（controller/service/publish），声明之间本来就互不相干。
 */
@Configuration
public class RdAssistantDefinition {

    // 执行器里直接用 Jackson（与 Tr/Ge 线同一形态：静态常量比构造注入少一层样板）
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Bean
    public AssistantDefinition readingLine() {
        return new AssistantDefinition(
                "reading",
                "你是读书助手，基于个人书摘笔记回答。",
                List.of(new AssistantDefinition.AssistantTool(
                        "book-search",
                        "在个人书摘笔记库中检索与关键词相关的段落。",
                        // Schema 由 record 序列化生成，与线格式永远同源（同 travel/general 线）
                        JsonSchemas.object(MAPPER,
                                Map.of("keyword", new JsonSchemas.Prop("string")),
                                List.of("keyword")),
                        this::searchBook)));
    }

    /**
     * book-search 执行器：解析关键词 → 拼示意命中返回；真实实现接笔记检索引擎。
     * 错误以可行动的 ToolError 返回（不抛异常断流）——与 travel 线 sqlQuery 同一纪律。
     */
    private String searchBook(String arguments) {
        try {
            // 反序列化拿关键词：格式错时 Jackson 报错，被 catch 转成可行动的提示
            DocSearchArgs args = MAPPER.readValue(arguments, DocSearchArgs.class);
            return "命中书摘笔记：关于 " + args.keyword() + " 的段落（v1 示意）。";
        } catch (Exception e) {
            return MAPPER.writeValueAsString(new ToolError("arguments 反序列化失败",
                    "传 JSON 对象，含一个字符串字段 keyword，取值为要检索的关键词"));
        }
    }

    /** 工具入参实体：arguments JSON 反序列化成它（与 travel 线 SqlQueryArgs 同一套路）。 */
    record DocSearchArgs(String keyword) {}

    /** 失败实体：error 说哪错了，fix 告诉怎么改（与 travel 线同构，声明类零 import 各自内嵌）。 */
    record ToolError(String error, String fix) {}
}
```

**考考合练成色**：三条助手线各发一句话、各点各的工具——三条助手线都能各自跑通吗？

**✅ 立即验证**（重启，三条助手线全部自注册）：

```bash
curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"general","sessionId":"s8-general","message":"帮我建一条待办，描述：系统闪退","enabledTools":["todo-create"]}'
# 预期：出现 ticket- 开头的待办号

curl -s -N -X POST "http://localhost:8081/demo05/chat" -H "Content-Type: application/json" \
  -d '{"assistantLine":"reading","sessionId":"s8-reading","message":"帮我找一下关于向量数据库的笔记","enabledTools":["book-search"]}'
# 预期：出现"命中内部文档"字样（book-search 经 HTTP 回调执行）

curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：
# {"assistants":["travel:attraction-search","general:todo-create","reading:book-search"]}
```

**失败排查**：`/toolhub/tools` 缺 `reading:book-search` → 声明 Bean 没被扫到或重启自注册没跑（对照步骤 7 排查）；reading 对话无"命中"字样 → `enabledTools` 漏传或与声明的工具名/Schema 不一致（不一致会被静默过滤——声明即边界，回查五处替换是否逐处对上）。

---

### 步骤 9：依赖规则自查（接口化收口）

**步骤进度 · 步骤 9/9**：合练收官前，做一次依赖规则自查——查包边界有没有被偷挖直引（包依赖规则）、点三条助手线的名（全线冒烟）。

**为什么**：此刻包依赖是干净的——assistant 包内部公共宿主与各线声明互不纠缠（声明类之间零 import，宿主只认识 `AssistantDefinition` 契约）；assistant 不 import platform 任何类（注册与执行全走 HTTP）；platform 内部各功能目录同属平台组件直注实现类。但没有任何东西**阻止**下一个改动把它弄脏——边界没人检查时，总有人图省事先挖一条"就这一次"的小道，三个月后它就长成了正式通道。学习态不引入 ArchUnit（那属于构建期单测，不属于接口验证），改用**两项接口可观察的收口动作**：

① **启动即全量冒烟**：重启应用（自注册自动完成），下面的命令序列就是依赖健康度的接口证明——任何一个包依赖断裂（Bean 缺失/循环依赖）都会在启动或冒烟时爆掉：

```bash
curl http://localhost:8081/demo05/toolhub/tools
# 预期输出：{"assistants":["travel:attraction-search","general:todo-create","reading:book-search"]}

for line in travel general reading; do
  curl -s -o /dev/null -w "%{http_code} " -X POST "http://localhost:8081/demo05/chat" \
    -H "Content-Type: application/json" \
    -d "{\"assistantLine\":\"$line\",\"sessionId\":\"smoke\",\"message\":\"hi\",\"enabledTools\":[]}"
done; echo
# 预期输出：200 200 200
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `assistant/*` 不 import `platform/*` 的任何类（注册与执行只准 HTTP）；`platform/*` 不 import `assistant/*`（平台只认注册载荷与 HTTP 端点，不知道 `AssistantDefinition` 存在）
- [ ] `assistant/definition/` 里 Tr/Ge/Rd 三个声明类互相零 import；宿主三件（Controller/Service/PublishService）对新线零 if/switch 分支
- [ ] `assistant/*` 的 Controller 只做参数接收与转发，分发逻辑在 `AssistantToolService`
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾、业务类以 `Service` 结尾、声明契约类以 `Definition` 结尾；所有端点带 `/demo05` 前缀；assistant 包内没有按线划分子包（`definition/` 一层平铺，靠类名前缀区分线）

**考考自查的巡查结论**：三条助手线各喊一声"到"——全线上点名能全 200 吗？

**✅ 立即验证**：上面的冒烟命令即本步验证（三条助手线全 200 = 依赖结构在运行期成立）。

**失败排查**：冒烟 500 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 2/4 的装配）；`/toolhub/tools` 缺线 → 对应声明 Bean 没被扫到或自注册失败（回查步骤 6 的时序坑）。

**一问自查**：跨包调用为什么走 HTTP 而不是 Java 接口？（答不上 → 回看 §1.3 规矩一：边界之间只通 HTTP——今天的 HTTP URL，就是明天微服务的调用契约）

---

## 4. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 三条助手线可用 | `/demo05/chat` 以 travel/general/reading 各连发 3 轮全部 SSE 正常（步骤 2/8 验证） |
| 2 | 记忆与隔离 | 同 sessionId 二轮追问记得；`travel:` 与 `general:` 键互不可见（步骤 3） |
| 3 | 工具与过滤 | 声明即边界：未声明工具 0 次出现在模型侧；跨线工具不可见（步骤 5/7） |
| 4 | 自注册与提示词收口 | 重启后 `/demo05/toolhub/tools` 显示三条助手线工具，无手动注册；提示词由声明类经注册下发（switch 已删，步骤 6/9） |
| 5 | 依赖规则 | 三条助手线冒烟 200×3 + 人工核对清单过（步骤 9） |
| 6 | 注册制红利 | 新增一条线的改动 = 一个声明类文件（步骤 7/8 实证：general/reading 上线零宿主/平台改动） |
| 7 | 部署形态 | 单 jar 单进程、8081、两段式配置（步骤 1） |

## 5. v1 的痛点（演进的真实驱动力）

工程合练成功，但夜幕降临，账单和日志开始报警——五个症状逐一浮现（每一条都是 v2 拆网关的需求来源）：

1. **账单对不上账（成本黑箱）**：三条助手线共用进程，模型每答一句都按 token 计费，LLM 调用却无计量——月底账单来了，"三个助手各花了多少"，没人答得上来
2. **Key 满天飞（密钥散乱）**：供应商 Key 直连业务进程，写死在配置里——哪天贴错一次截图、commit 错一次，就是事故
3. **模型想换换不动（供应商锁定）**：模型参数写死，换一家供应商要挨个改业务代码
4. **一条线打喷嚏全线感冒（无故障域）**：一个线的大查询拖累全部
5. **工具调用挤在对话流里（工具调用混在对话进程）**：远程工具回调与 LLM 请求同进程同线程，工具慢会拖垮对话——需要独立工具服务

→ 这五条症状全部指向同一个药方：**LLM 调用收口到网关 + 工具服务化**。[02-LLM网关独立.md](02-LLM网关独立.md)

---

## 6. 合上书之前

**金句收束**：线是声明里的一行数据，不是目录里的三份代码；边界先切、拆分后行——先合练，后分兵。

**合上书自测**（答不出的，括号里有回看锚点）：

1. 新增第四条助手线，平台与公共宿主要改几行？（零行——回看 §1.3 核心转念与步骤 8）
2. `AssistantPublishService` 为什么监听 `ApplicationReadyEvent` 而不是 `@PostConstruct`？（装配期 Netty 还没监听 8081——回看步骤 6 的时序坑）
3. travel 线的对话为什么调不到 general 的 `todo-create`？这个"看不见"是哪段逻辑实现的？（声明即边界：注册表 resolve 双重过滤——回看步骤 5/7）
4. `MessageChatMemoryAdvisor` 为什么必须显式挂？（2.0.0 自动配置只装配 Bean、不挂 advisor，javap 实证——回看步骤 3）
5. 未来拆微服务时，为什么调用方代码能零改动？（跨包只走 HTTP：URL 不变、部署变进程——回看 §1.2 第 3 条）

**下一钩子**：工程合练成功，但账单对不上账、Key 满天飞、工具调用挤在对话流里——五个症状指向同一座待建的建筑：给平台设 LLM 网关。下一站 [02-LLM网关独立.md](02-LLM网关独立.md)。

---

## 变更史

- 2026-10-02 图表增强批次（用户指令「看图为主」）：§1.2 补三岔路口决策图（方案 A/B/C 取舍）；步骤 3 补会话记忆分格图（travel:s1 与 general:s1 互不可见）；步骤 6 补自注册全链图（启动→声明→注册表）。叙述与代码零变更，纯增图。
- 2026-10-02 步骤 3 编译断点修复（用户实抄发现：ChatService.chat 加 sessionId 但入口契约没同步，照抄编译不过）：补 ChatRequest 整 record 替换（三字段版）与 chat 方法整方法替换（透传 req.sessionId()），衔接句点破「契约是两边的，编译器替你盯住」；修两处指代错误（步骤 3 advisors 注释的基线应为步骤 2、步骤 5 enabledTools 应为第 4 个字段）。技术层零回退：ChatService/SessionMemory/MemoryConfig 代码块原样（MemoryConfig 的 MessageWindowChatMemory.builder() 已 javap 实证）。
- 2026-10-02 步骤序重排（用户质询 TrAssistantDefinition「为什么这么早」成立：旧步 2 的助手线包直到步 5 才被平台消费）：对话闭环提前为**步骤 2**（读者第二步即见 SSE 回答）、会话记忆为步骤 3、助手线包移至**步骤 4**（恰在被消费前一步，开场补缺口钩子）、注册表步骤 5 不变；全部交叉引用同步（契约生长图/角色表/结构树/验收表/自测/★注释基线号/00 篇时间表）；修漏网（switch 注释 da 分支残留+提前引用声明类、冒烟 curl 循环裸 da/cs/km、预期输出文案）。技术层零回退：代码逻辑/curl 形态/验证步骤不变，仅步骤序与参照号。
- 2026-10-02 零提前整改（用户裁定「当下需要什么写什么，读者体验优先」）：① AssistantDefinition 步 2 缩为最小契约（线名+工具清单），systemPrompt 步 6 五段式收口（声明长字段→travel 补实参→publish 载荷→注册端点/注册表→ChatService 删 switch），每段 ★ 标注；② ChatRequest 契约增量演化：步 3 只 assistantLine+message（新增「契约生长图」Mermaid 预告两个契约的生长路径），sessionId 步 4 增、enabledTools 步 5 增、userId 全篇移除（06 篇随配额归因引入）；③ 步 5 注册载荷/注册表去 systemPrompt（resolveSystemPrompt 方法移至步 6）；④ 注册响应键 lines→assistants；⑤ 全部 curl 同步（去 userId 等）。技术层零回退：类结构/依赖注入形态/验证步骤不变，仅字段出现时机与载荷形态随消费点重排。
- 2026-10-02 场景整体重写（批 1b，用户裁定「个人开发者的对话机器人平台」）：§1.3 战前推演章重写为「开工推演：三个脚本合并进一个工程」（角色对照表/核心转念/全景图全量白话化）；三条业务线→三条助手线 travel/reading/general（Tr/Ge/Rd 前缀）；工具 sql-query/ticket-create/doc-search→attraction-search/todo-create/book-search；示意数据 sales 表+2026-07 销售额→attractions 表+评分 4.5 景点查询、工单号 TK→待办号 todo、内部文档→个人书摘笔记；全部步骤锚点句/考考句/五症状章/收官三件套白话直叙化；curl 与预期输出随场景自洽。技术层零回退：代码块结构/★标注/curl 形态/验证步骤/验收表结构原样。
- 2026-10-01 跨包通信 @HttpExchange 化（2026-10-01 用户裁定"微服务之间交互一律 httpexchange，不要方法引用/手写调用链"，API 经 javap 实证 spring-web 7.0.8）：① 步骤 5 新增 `platform/client/AssistantToolClient.java`（@PostExchange 声明式接口）+ `platform/config/ToolClientConfig.java`（RestClientAdapter + HttpServiceProxyFactory 装配）；`RemoteToolCallback` 内联 RestClient 删除改注客户端（字段/构造器/call 方法体带 ★ 修改）；`ToolRegistryService` 构造器注入客户端并传导给回调（★）。② 步骤 6 新增 `assistant/client/ToolhubClient.java` + `assistant/config/ToolhubClientConfig.java`（同步启动线程走 RestClientAdapter）；`AssistantPublishService` 内联 RestClient 删除改注客户端（★）。③ §1 结构总览树补 4 个新文件行。curl/预期输出/验证步骤零变更。

- 2026-10-01 步骤内特性驱动重排（铁律六之二整改，2026-10-01 用户裁定"步骤内也要入口先行"）：步骤 2/3/4/5 代码块顺序由"契约/Config → Service → Controller"自底向上反转为"入口端点先立 → 被编译器推着补依赖"（2：Controller→Service→契约→声明类；3：ChatController→ChatService→AgentEvent→ChatConfig；4：ChatService 整类替换→SessionMemory→MemoryConfig；5：ToolhubController→ToolRegistryService→RemoteToolCallback→ChatService/Controller），每处补一句"缺什么下一步补什么"衔接句、步 2 开头补"照真实开发的样子动笔"引导。技术层零回退：全部代码块/★标注/curl/预期输出逐字节不变，双自检 0 发现
- 2026-10-01 行文整改（治理术语去泄漏+诙谐化）：叙述层增量，代码块/图零变更
- 2026-09-30 代码完整性与实现顺序核查整改（6 处，技术层零回退）：① 步骤 8 RdAssistantDefinition 由"照抄形状替换五处"文字描述展开为完整代码块（代码一行不准省略；实现形态复用 travel 线解析+ToolError 纪律与 general 线类骨架，五处内容仍为原文声明）；② 步骤 6 resolveSystemPrompt 替换块修正——删"新增字段 registry + 构造器加第 N 个参数"错指引（步骤 5 整类版已注入 toolRegistry 且每请求消费，照抄会得两个同类型字段），改为复用既有字段、零构造器改动；③ §1 结构总览树 JsonSchemas.java 行缩进错位修复（误用 platform 层前缀）；④⑤ 步骤 7/8 验证补失败排查行（铁律六组成，其余步骤均有）；⑥ 本条变更记录。核查结论：A1 省略号 0（4 处 `...` 均为注释方法指代豁免）、A2 软省略 0（整类替换块"其余与步骤 X 一致"系差异说明且块完整）、A4 路径标注全覆盖、B1-B5 顺序合规未重排（绿地骨架先行豁免适用步骤 1）。

- 2026-09-28 生动化改版（重档·场景故事档位，主线题材：军事战争宇宙——参谋部与前线）：新增 §1.3 战前推演故事章（角色对照表 + 核心转念"线是编制表上的一行数据，不是营区里的三栋楼" + 开场全景 Mermaid 横版图）与两张中段图（步骤 2 三烟囱→大营结构对比图、步骤 5 注册/调用双旅程时序图）；步骤流节拍化（9 步进度锚点 + 9 处考考它场景句 + 三处一问自查 + 步骤 2/3/4/5 中段节拍断句）；§5 痛点症状句化 + 篇末三件套（金句/自测 5 问/下一钩子）。技术层零回退：代码块/★标注/curl/预期输出/文件路径标注/验收表/交叉引用锚点与改版前逐字节一致。特性驱动排序核验（铁律六之二）：9 步顺序合格未重排——绿地首迭代骨架先行（步骤 1）适用绿地边界；每步均为可独立验证场景（curl 即验证），无"基建开步"与"组件分层铺"。