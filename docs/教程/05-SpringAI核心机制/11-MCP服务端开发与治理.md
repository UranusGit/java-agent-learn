# MCP 服务端开发与治理

> **定位**：本文是对 [教程 05-SpringAI核心机制/10-MCP协议] 的**服务端侧扩展**。教程 01 的主线是"协议是什么 + 客户端怎么消费"，服务端只讲到入门三件套（starter + 配置 + `ToolCallbackProvider` Bean）；本文把服务端这一半补成全景：三种能力原语（Tools/Resources/Prompts）的边界与选型、Spring AI 2.0 服务端的三条暴露路径（`@Tool` 自动聚合 / `@McpTool` 注解 / 编程式 API）、传输层选型（STDIO vs SSE vs Streamable HTTP，配置键全部经本地 jar 实证）、生产级治理四件套（命名空间与版本化、准入、鉴权、观测），以及多 MCP Server 的网关化统一接入面；另含本地验证三招（stdio 管道 / curl 三连）与生产部署形态（会话亲和、保活协同、WebMvc/WebFlux 栈选型）。读完本文，你能独立设计一个企业级 MCP 工具中台的服务端侧。
>
> **怎么读这篇**：全篇沿一条动手主线走——把一个 Server 从"能跑"做到"企业级"：空目录起步 → 挂上工具 → 补全能力面 → 裸 SDK 内嵌，每个 demo 先动手做、看到现象，再把现象背后的机制与治理讲透。没有环境跟跑也没关系：每个 demo 的"你会看到什么"都有本仓实测依据（2026-11-04，Spring AI 2.0.0），读现象、学知识同样成立。demo 旅程表见 §1.1。
>
> **读者画像**：要把企业内部能力（订单、工单、风控、检索……）以标准协议暴露给任意 Agent 消费的中高级 Java 工程师与架构师；正在搭建工具中台/网关、需要回答"工具怎么管、怎么鉴权、怎么审计"的技术负责人。
>
> **前置阅读**：[教程 05-SpringAI核心机制/10-MCP协议]（协议架构与客户端消费）、[教程 00-Agent基础与核心/03-工具调用]（`@Tool` 基础）。
>
> **API 真实性基准**：本文所有 SDK 元素均经本地 Maven 仓库 jar `javap` 实证（Spring AI 2.0.0 / MCP SDK mcp-core 2.0.0）。核心实证结论：**服务端 starter 本地真实存在**——`spring-ai-starter-mcp-server`（STDIO 场景，仅依赖 `spring-boot-starter` 无 web 容器）与 `spring-ai-starter-mcp-server-webflux`（HTTP 场景，依赖 `spring-boot-starter-webflux` + `mcp-spring-webflux` + `spring-ai-mcp-annotations`）；服务端工厂与类型是 MCP SDK 的 `io.modelcontextprotocol.server.McpServer` / `McpSyncServer` / `McpAsyncServer`；`@McpTool`/`@McpToolParam` 注解在 `spring-ai-mcp-annotations-2.0.0.jar` 真实存在。Servlet 栈的 `spring-ai-starter-mcp-server-webmvc` 同样真实存在（2026-11-04 Maven Central + 本地补拉 jar 双实证，自带 `spring-boot-starter-web`；本文主线仍为 WebFlux 栈，对照选型见 §3.5）。全文对照 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标]。


## 1. 服务端全景：MCP Server 的角色与三种能力原语

### 1.1 本篇的 demo 旅程：把一个 Server 从"能跑"做到"企业级"

知识跟着动手走。10-MCP协议篇的 Demo 3 里，你已经把一个工单 Server 跑起来过：starter 依赖、最小配置、`@Tool` 工具、Provider Bean——四件套齐备后 `tools/list` 能看到工单工具。本篇沿这条动手主线继续走，四个 demo 层层加深，每个只做一件事：

| Demo | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|-------------|-----------|
| **Demo 1（§2.1）** | 空目录起步：依赖 + 配置 + 启动类，把一个 Spring 应用变成活的 MCP Server | 启动即完成握手；curl 一发拿到 `Mcp-Session-Id`；`tools/list` 是空数组 | 两个 starter 选型、`type: ASYNC` 铁律、自动装配链、配置键全表 |
| **Demo 2（§2.2–2.3）** | 把订单工具挂上去：`@Tool`+Provider 与 `@McpTool` 两条暴露路径 | `tools/list` 出现你的工具、`tools/call` 拿到业务结果 | 三类规格源头、防工具回环、`@McpTool` 注解族全规格、语义注解 |
| **Demo 3（§2.4–2.6）** | 补全能力面：Resources / Prompts / Completions，工具热上下线 | `resources/read` 读到文档、`prompts/get` 取到模板、`addTool` 后新工具实时可见 | 规格 Bean 收拢、动态上下线三件套、Completions、Sampling/Elicitation |
| **Demo 4（§2.7）** | 脱离 Boot：用裸 SDK 内嵌一个 stdio Server | printf 四行 JSON-RPC 管道喂进去，stdout 收到三行响应 | `McpServer.sync` 六入口、stdio 干净 stdout 配方、本地验证三招 |

§3 是贯穿全程的验证与部署线（本地验证三招、传输选型、会话与扩容），§4–§5 把 demo 推向生产（治理四件套、网关化），§6 是行业现场题（企业级应用场景——三个 curl 可逐字对照的确定性 demo）。

### 1.2 MCP Server 到底是什么角色

先把这个角色讲清：一个 MCP Server 就是一个**能力的标准协议封装进程**。它对自己内部说"业务语言"——调 Service、查数据库、走内网 RPC；对外只说一门语言——MCP 的 JSON-RPC 2.0。任何支持 MCP 的客户端（Claude Desktop、IDE Agent、另一个 Spring AI 应用、你自研的网关）都能在零适配成本下发现并调用这些能力。

先看 Server 进程内部——三层从业务到协议：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    SVC["Service 层<br/>订单/工单/风控业务"] -->|"封装"| PRIM["能力原语<br/>Tools / Resources / Prompts"]
    PRIM -->|"注册"| PROT["协议层<br/>JSON-RPC 2.0 方法面"]
```

进程对内说业务语言——调 Service、查数据库；对外的全部接口收口到协议层。这是一条单向管道：每向右一跳，能力就换一种形态（业务方法 → 协议原语 → JSON-RPC 方法），所以才用图而不用表。

再看协议层外接的消费方——任意 MCP 客户端零适配接入：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    PROT2["MCP 协议层"] <--> C1["Claude Desktop"]
    PROT2 <--> C2["IDE Agent"]
    PROT2 <--> C3["Spring AI 应用<br/>（教程 01 §3）"]
    PROT2 <--> C4["企业 MCP 网关<br/>（本文 §5）"]
```

两张图合看就是角色定位：对内业务语言、对外 JSON-RPC 2.0，中间的协议层是唯一跨进程接口——任何人持协议即可消费，这就是"进程边界即安全边界"的图形依据。

这个角色定位带来三个架构级后果，理解了它们才算理解服务端：

- **进程边界即安全边界**。教程 01 §1.1 讲过工具进程级隔离；服务端侧的推论是：暴露出去的每个工具都是一份**对外的 API 契约**，参数 Schema、错误语义、权限模型都要按"给陌生人调用"的标准设计，而不是按"同 JVM 内部方法"的标准。
- **一份实现，多方消费**。同一个工具服务端，可以被研发的 Agent、运营的 Agent、外部的合作方 Agent 同时消费——所以治理（谁能看到哪些工具、调用怎么审计）必须在**服务端/网关侧**解决，不能指望客户端自觉。
- **能力发现是协议内建的**。客户端通过 `tools/list`、`resources/list`、`prompts/list` 自动发现能力，服务端的能力清单变更还能主动推送通知（`notifications/tools/list_changed`，`McpSyncServer.notifyToolsListChanged()`，javap 实证）——这是"运行时动态上下线工具"的协议基础，§2.5 会用它。

### 1.3 三种能力原语：边界与选型

工单 Server 里你写的 `@Tool` 只是三种原语之一。MCP 规范给服务端定义了三种能力原语，它们的**调用发起者**完全不同——这是选型的第一判据：

| 原语 | 协议方法面 | 谁决定何时使用 | 控制权在哪侧 | 典型内容 |
|------|-----------|---------------|-------------|---------|
| **Tools（工具）** | `tools/list` / `tools/call` | **模型**自主决策调用 | 模型 + 客户端确认 | 查订单、建工单、风控审批——**有副作用或需计算的动作** |
| **Resources（资源）** | `resources/list` / `resources/read` | **应用/开发者**显式读取 | 应用代码 | 文档、配置、代码文件、数据集——**URI 寻址的只读上下文数据** |
| **Prompts（提示模板）** | `prompts/list` / `prompts/get` | **用户**显式触发（斜杠命令/菜单） | 用户 | "生成周报""诊断这个告警"——**封装好的可复用工作流入口** |

一句话记忆：**Tools 是模型的、Resources 是应用的、Prompts 是用户的**。三者的 Schema 类型在 `io.modelcontextprotocol.spec.McpSchema` 中分别是 `Tool`（`name/title/description/inputSchema/outputSchema/annotations`）、`Resource`（`uri/name/title/description/mimeType`）、`Prompt`（`name/title/description/arguments`）——全部为 record，javap 实证。

三者的服务端处理签名同构，都是「描述对象 + 处理函数」二元组（`McpServerFeatures` 内嵌类型，javap 实证）：

```java
// SyncToolSpecification:   (Tool, BiFunction<McpSyncServerExchange, CallToolRequest,    CallToolResult>)
// SyncResourceSpecification: (Resource, BiFunction<McpSyncServerExchange, ReadResourceRequest, ReadResourceResult>)
// SyncPromptSpecification:   (Prompt,   BiFunction<McpSyncServerExchange, GetPromptRequest,  GetPromptResult>)
```

注意一个容易踩的差异：`SyncToolSpecification` 有 `Builder`（`builder().tool(...).callHandler(...)`），而 `SyncResourceSpecification` / `SyncPromptSpecification` 是**无 Builder 的 record**，直接用双参构造器——这是 2.0.0 的真实形态，写代码时别想当然。

### 1.4 选型决策

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    START["要暴露一项能力"] --> Q1{"能力的消费时机<br/>由谁决定？"}
    Q1 -->|"模型在推理中<br/>自主决定"| Q2{"有副作用吗？<br/>（写库/外呼/删除）"}
    Q1 -->|"应用代码<br/>构建上下文时"| R_RES["Resources<br/>URI 寻址只读数据<br/>文档/配置/数据集"]
    Q1 -->|"用户显式触发<br/>（斜杠命令）"| R_PROM["Prompts<br/>模板化工作流入口<br/>周报/诊断/复盘"]
    Q2 -->|"只读查询"| T_RO["Tool + annotations<br/>readOnlyHint = true"]
    Q2 -->|"有副作用"| T_RW["Tool + annotations<br/>destructiveHint = true<br/>客户端侧需人工确认"]
    R_RES --> D1{"内容是静态清单<br/>还是动态模板？"}
    D1 -->|"清单"| R_R["resources/list 直读"]
    D1 -->|"pattern 动态生成"| R_T["resources/templates/list<br/>URI 模板（addResourceTemplate）"]
    T_RO --> OUT["进入治理流程<br/>（命名空间/准入/审计，§4）"]
    R_PROM --> OUT
    R_R --> OUT
    R_T --> OUT
    T_RW --> OUT
```

`ToolAnnotations`（`title/readOnlyHint/destructiveHint/idempotentHint/openWorldHint`，javap 实证 record）是**给客户端看的语义提示**——它不改变服务端行为，但客户端（以及背后的人类）会依据 `destructiveHint=true` 决定是否弹人工确认框。把注解标对，是工具供给侧的礼貌，也是 HITL 链路（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）在协议层的挂钩点。


## 2. Spring AI 2.0 服务端开发：三条暴露路径与裸 SDK 直用

### 2.1 依赖与自动装配全景

Demo 1 的起点小到不能再小：**假设你手里就是一个空目录**——不放任何工具、不写一行业务代码，只靠依赖与配置，让这个 Spring 应用成为一个"活的"MCP Server。整个工程一共三个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
order-mcp-server/
├── pom.xml                                        # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/mcpserver/
    │   └── McpServerApplication.java             # 启动类：Spring Boot 入口（服务端能力全部来自自动装配）
    └── resources/
        └── application.yml                       # 配置文件：告诉框架"你是一个 MCP Server"
```

**① pom.xml 全文**（本体系基线 = Spring Boot 4.1.0 + Spring AI 2.0.0 + Java 21；每一行的作用见行内注释）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <!-- Boot 4.1.0 parent：统一管所有 spring-boot-* 依赖与插件的版本 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <groupId>com.example</groupId>
    <artifactId>order-mcp-server</artifactId>
    <version>1.0.0</version>

    <properties>
        <java.version>21</java.version>
        <!-- Spring AI 版本单独提属性：BOM 与依赖两处引用同一个值，升级只改这里 -->
        <spring-ai.version>2.0.0</spring-ai.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>

    <dependencyManagement>
        <dependencies>
            <!-- Spring AI 全家桶版本对齐：所有 spring-ai-* 坐标不写版本号，由 BOM 统一管 -->
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈：响应式容器与 RouterFunction 运行时——MCP 的 /mcp 端点挂在它上面 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- MCP 服务端 starter（HTTP 远程形态，本篇主线）。Spring AI 2.0.0 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-mcp-server-webflux</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- Boot Maven 插件：mvn spring-boot:run 与打可执行 jar 都靠它；版本由 parent 管 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

MCP 服务端 starter 有两个，按部署形态二选一（两个 starter 均为本地仓库 2.0.0 实证存在，依赖树取自各自 pom）——上面的 pom 用的是场景 B：

```xml
<!-- 场景 A：STDIO——Server 作为本地子进程被 Host 拉起（Claude Desktop 式），无 HTTP 端点 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server</artifactId>
</dependency>

<!-- 场景 B：HTTP——独立部署的远程 Server（本教程主线，与本项目 WebFlux 技术栈一致） -->
<!-- Spring AI 2.0.0 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server-webflux</artifactId>
</dependency>
```

`spring-ai-starter-mcp-server` 只带 `spring-boot-starter` + `spring-ai-autoconfigure-mcp-server-common`——**没有 web 容器**，配 `spring.ai.mcp.server.stdio=true` 走标准输入输出；`spring-ai-starter-mcp-server-webflux` 额外带 `spring-ai-autoconfigure-mcp-server-webflux`、`mcp-spring-webflux`（WebFlux 传输提供者）和 **`spring-ai-mcp-annotations`（`@McpTool` 注解路径开箱即用的原因）**。

**② 启动类全文**（`src/main/java/com/example/mcpserver/McpServerApplication.java`——注意里面没有任何工具代码，服务端能力全部来自 starter 的自动装配）：

```java
package com.example.mcpserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class McpServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(McpServerApplication.class, args);
    }
}
```

**③ application.yml 全文**（`src/main/resources/application.yml`——身份三件 + WebFlux 栈铁律；每个键的完整出处见 §3.2 配置键全表）：

```yaml
# order-mcp-server 的最小配置：配完这三件，应用就是一个 MCP Server
spring:
  application:
    name: order-mcp-server              # 应用名：日志与运维标识，与协议无关
  ai:
    mcp:
      server:
        name: order-mcp-server          # 握手时上报的 Server 名（serverInfo.name），客户端按它认人
        version: "1.0.0"                # 握手时上报的版本（serverInfo.version）
        type: ASYNC                     # WebFlux 栈必须 ASYNC——SYNC 的阻塞实现会卡死 EventLoop（§3.2 排雷 1）
        protocol: streamable            # Streamable HTTP 单端点 /mcp（默认值即是，写出明示）
server:
  port: 8084                            # 与 §3.4 验证命令的端口保持一致
```

到这里工程已经能启动。把它跑起来（`mvn spring-boot:run`），拿 curl 打一次握手——完整三连见 §3.4 招二，这里先验第 1 连（实测命令原文）：

```bash
# 第 1 连：initialize 握手——-D - 把响应头打到 stdout，抓 Mcp-Session-Id
curl -s -D - -o /dev/null -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.1"}}}'
```

✅ **立即验证**：看到 `HTTP/1.1 200` 与 `Mcp-Session-Id` 响应头 = 端点活着、协议栈装配成功——零行业务代码，你的应用已经是一个 MCP Server（各失败形态见 §3.4 招三的表）。再打招二的第 2 连 `tools/list`：HTTP 200，但 `tools` 数组是**空的**——这也不是故障，而是"你还没往容器里放任何工具规格"的诚实反馈。为什么空启动也能握手？工具规格从哪来？往下看。

**为什么零代码也能握手：自动装配干了什么**（jar 内类清单实证）——这张心智地图同时是后面所有"工具没出现在 tools/list"问题的排查地图。先看三类"规格源头"——工具从哪来：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    S1["@Tool + ToolCallbackProvider Bean"]
    S2["@McpTool 注解方法<br/>（spring-ai-mcp-annotations）"]
    S3["自定义 Bean：List⟨SyncToolSpecification⟩"]
```

三条路径殊途同归——无论哪种写法，最终都变成 `SyncToolSpecification` 规格。

再看四个自动装配类——谁把它们装起来：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    S1b["源头 A：@Tool + ToolCallbackProvider"] --> A2["ToolCallbackConverterAutoConfiguration<br/>容器内 ToolCallback / ToolCallbackProvider<br/>→ List⟨SyncToolSpecification⟩（路径 A）"]
    S2b["源头 B：@McpTool 注解"] --> A4["McpServerAnnotationScannerAutoConfiguration<br/>扫描注解（路径 B）"]
    S3b["源头 C：自定义规格 Bean"] -->|"直接注入"| A1["McpServerAutoConfiguration<br/>构建 McpSyncServer / McpAsyncServer Bean"]
    A2 -->|"聚合"| A1
    A4 -->|"聚合"| A1
    A3["McpServerStatelessAutoConfiguration<br/>STATELESS 协议专用"] --> OUT["McpSyncServer / McpAsyncServer<br/>挂上 WebFlux Transport 的 RouterFunction 对外服务"]
    A1 --> OUT
```

（自动装配类都在 `spring-ai-autoconfigure-mcp-server-common` 模块。）接线顺序就是排查"工具没出现在 tools/list"时的检查顺序：先确认源头 Bean 存在，再确认对应装配类把它聚进了 McpServer，最后确认 Transport 挂上了 RouterFunction。

javap `McpServerAutoConfiguration` 实证：`mcpSyncServer(...)` 方法注入 `List<SyncToolSpecification>`、`List<SyncResourceSpecification>`、`List<SyncResourceTemplateSpecification>`、`List<SyncPromptSpecification>`、`List<SyncCompletionSpecification>` 以及 `Optional<McpSyncServerCustomizer>`——**容器里所有"规格 Bean"会被自动装配收拢进 Server**。三条路径的本质区别只在于"规格从哪来"。

所以 §2.1 的验证现象可以解释了：空目录起步包里你一个规格 Bean 都没放，`tools/list` 自然为空。下一节把第一种规格放进容器。

### 2.2 路径 A：`@Tool` + 自动聚合（工具复用的主路径）

Demo 2 第一条路，也是 §2.1 末尾那个空 `tools/list` 的直接答案。教程 01 §4.3 讲过"必须显式声明 `ToolCallbackProvider` Bean，否则 `tools/list` 永远为空"。在 2.0.0 的服务端自动装配里还有一层更深的机制：`ToolCallbackConverterAutoConfiguration.syncTools(...)` 会把**容器里所有** `ToolCallback`、`List<ToolCallback>`、`ToolCallbackProvider` Bean 聚合转换成 MCP 工具规格（javap 实证方法签名）。这意味着你在进程内给 ChatClient 用的 `@Tool` 工具（[教程 00-Agent基础与核心/03-工具调用]），换个 starter 就能同时对外服务——**一套工具实现，进程内消费 + 协议对外复用**，这是 MCP 服务端最大的工程红利。

```java
// tools/OrderTools.java —— 与进程内工具同一套写法（Spring AI 2.0.0）
package com.example.mcpserver.tools;

import java.util.List;

import com.example.mcpserver.service.OrderService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

@Component
public class OrderTools {

    private final OrderService orderService;

    public OrderTools(OrderService orderService) {
        this.orderService = orderService;
    }

    @Tool(description = "根据订单号查询订单详情（金额、状态、物流）")
    public OrderDetail queryOrder(
            @ToolParam(description = "订单号，格式 ORD-XXXXXX") String orderId) {
        return orderService.queryDetail(orderId);
    }

    @Tool(description = "统计某客户近 N 天的订单总金额（只读）")
    public long sumRecentAmount(
            @ToolParam(description = "客户 ID") String customerId,
            @ToolParam(description = "统计天数，1-90") int days) {
        return orderService.sumRecentAmount(customerId, days);
    }
}

@Configuration
class McpToolExposureConfig {

    // Spring AI 2.0.0 —— 显式声明 Provider：缺此 Bean，@Tool 不会进入 tools/list
    @Bean
    ToolCallbackProvider orderToolProvider(OrderTools orderTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(orderTools)
                .build();
    }
}
```

一个治理细节值得点名：`ToolCallbackUtils.isMcpToolCallback(...)`（javap 实证，包级私有）会在聚合时**排除 MCP 客户端拉来的工具**（`SyncMcpToolCallback` 类型）。防的是"工具回环"：A 服务的进程同时是 MCP Client（消费 B 的工具）和 MCP Server（对外暴露），若不排除，B 的工具会被 A 原样转发给 C，工具清单在调用链上层层复制、来源失真——供应链攻击面（[教程 12-Agent安全深度/02-ToolPoisoning攻击]）就是这样被放大的。这个默认排除对应的配置键是 `spring.ai.mcp.server.expose-mcp-client-tools`（默认 `false`，configuration-metadata 实证）——官方 server 各页同表收录；**置 `true` 即一行配置实现"消费过的下游工具再对本协议面暴露"**，与 §5 手工聚合的关系 = 自动装配形态（只合并清单、无注册中心/白名单挂点）vs 编排形态（治理点在后者）。

✅ **立即验证**：把上面两个类放进工程，重启应用，然后走一遍 §3.4 招二的 curl 三连——第 2 连 `tools/list` 的 `tools` 数组里出现 `queryOrder` 与 `sumRecentAmount`（`@Tool` 未显式命名时工具名默认取方法名，`description` 文案原样进 Schema）；第 3 连把 `-d` 里的工具名换成 `queryOrder`、`arguments` 换成它的入参——响应 `isError:false`、`text` 是工具返回值（String 返回值被 Jackson 序列化成带引号 JSON 字符串的实测形态，见 §3.4 招二细节③）。`tools/list` 仍为空 = Provider Bean 没接上，按 §2.1 装配链"源头 Bean → 聚合装配类 → Transport"三层排查；三连各自失败时按招三的表对号入座。

### 2.3 路径 B：`@McpTool` 注解（服务端专用 DSL）

Demo 2 第二条路。当某个能力你只想走协议暴露、不想进进程内工具池（比如内部运维工具只开放给公司 Agent 网关），服务端专用注解 `@McpTool` 天然隔离了两个暴露面。先看一条协议面专用的运维工具长什么样：

```java
// tools/OpsDiagnosisTools.java —— 仅协议面暴露，不进进程内工具池（Spring AI 2.0.0）
package com.example.mcpserver.tools;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

@Component
public class OpsDiagnosisTools {

    // @McpTool —— spring-ai-mcp-annotations 注解，仅暴露给 MCP 客户端
    @McpTool(
            name = "ops_diagnose_instance",
            description = "对指定服务实例执行只读健康诊断，返回延迟、错误率与依赖状态",
            title = "实例健康诊断"
    )
    public DiagnosisReport diagnoseInstance(
            @McpToolParam(required = true, description = "实例 ID，形如 i-123456") String instanceId) {
        return new DiagnosisReport(instanceId, System.currentTimeMillis(), "HEALTHY");
    }

    public record DiagnosisReport(String instanceId, long checkedAt, String status) { }
}
```

上面代码里出现的注解来自 `spring-ai-mcp-annotations` jar——一组**服务端专用**注解（javap 实证属性），由 `McpServerAnnotationScannerAutoConfiguration` 自动扫描（配置键 `spring.ai.mcp.server.annotation-scanner.enabled`，默认 `true`）。逐属性认全：

**`@McpTool`**（方法级，直接成为 MCP 工具）——全部属性与默认值（javap 常量池 + 源码双重实证）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `name()` | `String` | `""`（空则用方法名） | 协议面工具名（`tools/list` 原样下发，命名规范见 §4.1） |
| `description()` | `String` | `""` | 模型决策调用与否的唯一依据 |
| `title()` | `String` | `""` | 人类可读的展示名（客户端 UI 用） |
| `annotations()` | `McpAnnotations`（嵌套注解） | `@McpAnnotations` 全默认 | 语义提示族——见下方嵌套规格表 |
| `generateOutputSchema()` | `boolean` | `false` | 是否从返回类型生成 `outputSchema`（结构化输出协商，配合 §4.1 的 tool-response-mime-type） |
| `metaProvider()` | `Class<? extends MetaProvider>` | `DefaultMetaProvider.class` | 为 `_meta` 字段供给数据的提供者类 |

**嵌套注解 `@McpTool.McpAnnotations`**（协议 `ToolAnnotations` 的注解侧形态，即 §1.4 那组语义提示）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `title()` | `String` | `""` | 工具用途的人类可读标题 |
| `readOnlyHint()` | `boolean` | `false` | 只读提示——不声明就按"可能有副作用"对待 |
| `destructiveHint()` | `boolean` | **`true`** | 破坏性提示——**默认按有破坏性处理**：不显式声明 `readOnlyHint=true`/`destructiveHint=false`，客户端（及其背后的人）就该弹人工确认框。保守默认是刻意的：语义提示漏报的代价（误删数据）远大于误报（多一次确认） |
| `idempotentHint()` | `boolean` | `false` | 幂等提示——重复调用是否安全 |
| `openWorldHint()` | `boolean` | `true` | 是否与开放世界实体交互（查外部系统 = true） |

**`@McpToolParam`**（参数级 Schema 描述，与 `@ToolParam` 同构——同样**没有 `value()`**）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `required()` | `boolean` | `true` | 参数是否必填，写入 inputSchema 的 `required` |
| `description()` | `String` | `""` | 参数语义说明 |

**`@McpArg`**（Prompt 模板的参数声明）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `name()` | `String` | `""` | 模板参数名 |
| `description()` | `String` | `""` | 参数说明（用户填模板时可见） |
| `required()` | `boolean` | `false` | 模板参数是否必填——注意与 `@McpToolParam` 的默认值**相反**：工具参数默认必填，模板参数默认可省 |

**`@McpResource`**（资源读取方法，7 个属性——javap 实证补全）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `name()` | `String` | `""` | 程序化/逻辑名称（无 `title` 时的展示回退） |
| `title()` | `String` | `""` | 人类可读展示名 |
| `uri()` | `String` | `""` | 资源 URI（`doc://...` 式寻址；支持 URI 模板做动态清单，§1.4） |
| `description()` | `String` | `""` | 资源内容说明 |
| `mimeType()` | `String` | `"text/plain"` | 资源 MIME 类型 |
| `annotations()` | `McpAnnotations`（`McpResource.McpAnnotations`） | `@McpAnnotations(audience={Role.USER}, priority=0.5)` | 资源语义提示：`audience()`（`Role[]`，无默认，用注解时必填）/`lastModified()`（String，默认 `""`）/`priority()`（double，0-1 重要度） |
| `metaProvider()` | `Class<? extends MetaProvider>` | `DefaultMetaProvider.class` | `_meta` 数据提供者 |

`@Tool` 与 `@McpTool` 的分工：`@Tool` 定义的是**进程内通用工具**（给 ChatClient 用），`@McpTool` 定义的是**协议面工具**（只给 MCP 客户端用）。当某个能力你只想走协议暴露、不想进进程内工具池（比如内部运维工具只开放给公司 Agent 网关），用 `@McpTool` 天然隔离了两个暴露面——这本身就是一种命名空间/准入治理手段（呼应 §4.2）。

**经典案例变体：把语义注解标对**（§1.4 说 `ToolAnnotations` 是"给客户端看的语义提示"——落到注解上就是 `annotations` 属性；注意默认值的方向：不写 `readOnlyHint`，`destructiveHint` 按 `true` 处理，客户端就该弹确认框）：

```java
// tools/SemanticsTools.java —— Spring AI 2.0.0（annotations 属性经 javap 实证）
package com.example.mcpserver.tools;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

@Component
public class SemanticsTools {

    // 你工程里已有的业务类：提供 String restart(String instanceId)——重启实例并返回结果描述
    private final OpsService opsService;

    public SemanticsTools(OpsService opsService) {
        this.opsService = opsService;
    }

    @McpTool(
            name = "ops_restart_instance",
            description = "重启指定服务实例（有副作用，客户端应提示用户确认）",
            annotations = @McpTool.McpAnnotations(
                    title = "实例重启",
                    readOnlyHint = false,       // 显式声明：写操作
                    destructiveHint = true,     // 其实是默认值——写出来是给评审者看的，语义自文档化
                    idempotentHint = true)      // 重复重启同一实例是安全的
    )
    public String restartInstance(
            @McpToolParam(required = true, description = "实例 ID，形如 i-123456") String instanceId) {
        return opsService.restart(instanceId);
    }
}
```

对照着删属性试一遍：把 `readOnlyHint` 标成 `true`（或漏标只读查询工具的注解），客户端确认策略就建立在错误语义上——注解是协议契约的一部分，不是代码注释，标错比不标更糟。

注意 `@McpToolParam` 的属性是 `required()` / `description()`——与 `@ToolParam` 一样**没有 `value()`**，名称靠方法参数名（编译需 `-parameters`，Spring Boot 4.1 默认开启）。

#### 特殊参数注入与方法过滤（官方两条能力的 2.0.0 形态）

`@McpTool` 方法的参数位还能接收**五类特殊参数**（均由框架注入，**不进 inputSchema**、模型不可见——javap 实证，`spring-ai-mcp-annotations` 与 `mcp-core` jar）：

| 特殊参数 | 类型位置 | 作用 | 备注 |
|---------|---------|------|------|
| `McpSyncRequestContext` / `McpAsyncRequestContext` | `org.springframework.ai.mcp.annotation.context` | **统一请求上下文（官方标注 Recommended）**：`info()/debug()/warn()/error(String)` 日志、`progress(int)`/`progress(Consumer<ProgressSpec>)` 进度、`ping()`、`elicitEnabled()`/`elicit(Class)`、`sampleEnabled()`/`sample(String...)`、`rootsEnabled()`/`roots()` 反向操作 + `request()/sessionId()/clientInfo()/requestMeta()` 读取器 | 替代 legacy 的 `McpSyncServerExchange`（官方文档明确标注 legacy）；§2.6 的 Exchange 用法全部有同义方法 |
| `McpTransportContext` | `io.modelcontextprotocol.common`（mcp-core） | 无状态轻量上下文——只读传输层信息，**无**反向操作能力 | STATELESS 服务的专用形态 |
| `McpMeta` | `org.springframework.ai.mcp.annotation`（record） | 读请求 `_meta` 键值（`get(String)` / `meta()`） | |
| `@McpProgressToken String` | 注解参数 | 接收请求携带的进度令牌（客户端不传则拿不到通知） | |
| `CallToolRequest` | `io.modelcontextprotocol.spec.McpSchema`（record：`name()/arguments()/meta()`） | 整请求注入——动态 Schema 工具（按请求自描述参数）用 | |

**方法过滤矩阵**：注解框架按服务端类型自动过滤方法（官方 *Method Filtering by Server Type*；被过滤的方法只记一行 warning、**静默不注册**——工具少一个不报错，全靠自查）：

| 服务端类型 | 接受 | 过滤掉 |
|-----------|------|--------|
| SYNC | 阻塞返回类型（原生/POJO/MCP 类型/集合） | `Mono<T>` / `Flux<T>` / `Publisher<T>` 返回 |
| ASYNC | 响应式返回类型 | 阻塞返回类型 |
| Stateful（SYNC/ASYNC） | 带双向上下文参数的方法（两类 RequestContext、legacy Exchange） | —— |
| STATELESS | `McpTransportContext` 或无上下文参数 | 带双向上下文参数的方法（两类 RequestContext 与 legacy Exchange **全部跳过**，仅 warning） |

**STATELESS 排雷**：§2.6 教的 `createMessage`/`createElicitation` 这类反向能力，在 STATELESS 部署上**没有会话可用**——把带 `McpSyncRequestContext` 的 `@McpTool` 方法搬上 STATELESS 服务，该方法根本不会注册（与下表的过滤矩阵互为回指），症状是"工具少了但启动日志只有一行 warning"。反向能力与 STATELESS 互斥的协议级原因见 §3.1。

### 2.4 路径 C：编程式 API——Resources 与 Prompts 的完整写法

Demo 3 第一件：把 Tools 之外的两种原语也补齐。工具走注解很顺；Resources 和 Prompts 在 2.0.0 也**有了注解速记**（`@McpPrompt` / `@McpResource`，属性表：`@McpResource` 见 §2.3、`@McpPrompt` 见 §2.5——`spring-ai-mcp-annotations` jar javap 实证，修正本节旧稿“注解速记不存在”的断言）。但当资源内容**运行时动态生成**（查库/查对象存储的 `loadDoc` 这类）、或要按租户批量注册时，注解的静态声明力不从心——这时直接向容器投放 `SyncResourceSpecification` / `SyncPromptSpecification` Bean，自动装配会收拢（§2.1 实证的注入列表）。两条路按“静态清单用注解、动态内容用编程式”分流。下面是编程式的完整可编译配置类：

```java
// config/McpResourcePromptConfig.java —— Spring AI 2.0.0 / MCP SDK mcp-core 2.0.0
package com.example.mcpserver.config;

import java.util.List;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class McpResourcePromptConfig {

    // Resource：URI 寻址的只读数据（record 双参构造器——注意无 Builder）
    @Bean
    McpServerFeatures.SyncResourceSpecification apiDocResource() {
        McpSchema.Resource resource = McpSchema.Resource.builder(
                        "doc://api/order-service", "订单服务 API 文档")
                .description("订单服务对内 OpenAPI 描述（Markdown）")
                .mimeType("text/markdown")
                .build();
        return new McpServerFeatures.SyncResourceSpecification(
                resource,
                (McpSyncServerExchange exchange,
                 McpSchema.ReadResourceRequest request) -> new McpSchema.ReadResourceResult(
                        // 注意：资源内容是 ResourceContents（TextResourceContents），不是普通 TextContent
                        List.of(new McpSchema.TextResourceContents(
                                request.uri(), "text/markdown", loadDoc(request.uri())))));
    }

    // Prompt：用户显式触发的模板工作流
    @Bean
    McpServerFeatures.SyncPromptSpecification weeklyReportPrompt() {
        McpSchema.Prompt prompt = new McpSchema.Prompt(
                "weekly-report",
                "生成指定服务的周报",
                List.of(new McpSchema.PromptArgument("service", "服务名", true)));
        return new McpServerFeatures.SyncPromptSpecification(
                prompt,
                (McpSyncServerExchange exchange,
                 McpSchema.GetPromptRequest request) -> new McpSchema.GetPromptResult(
                        null,
                        List.of(new McpSchema.PromptMessage(
                                McpSchema.Role.USER,
                                // ★ PromptMessage 的第二参是 McpSchema.Content（record 唯一构造器 (Role, Content)），
                                //   不是 String——文本内容包一层 TextContent（javap 实证：无 (Role, String) 重载）
                                new McpSchema.TextContent(
                                        "请基于服务 " + serviceName(request) + " 本周的变更与告警数据，"
                                                + "生成一份给技术负责人的周报，包含：变更摘要、故障复盘、下周风险。")))));
    }

    private String serviceName(McpSchema.GetPromptRequest request) {
        Object name = request.arguments().get("service");
        return name != null ? name.toString() : "unknown-service";
    }

    private String loadDoc(String uri) {
        // 生产实现：从文档库/对象存储加载；示例返回占位
        return "# Order Service API\n(doc content of " + uri + ")";
    }
}
```

`McpSchema.Resource.builder(uri, name)` 与 `McpSchema.Prompt` 的三参构造器、`GetPromptResult(description, messages)`、`PromptMessage(role, content)`（content 为 `McpSchema.Content`，文本用 `new TextContent(String)` 包）、`TextContent(String)` 均为 javap 实证签名。

### 2.5 编程式动态上下线：治理的协议抓手

Demo 3 第二件：不重启就把工具上下线。`McpSyncServer` 的完整方法面（javap 实证）中，最有治理价值的一组是：

```java
// io.modelcontextprotocol.server.McpSyncServer（Spring AI 2.0.0 所依赖的 MCP SDK 2.0.0）
void addTool(McpServerFeatures.SyncToolSpecification spec);
void removeTool(String toolName);
List<McpSchema.Tool> listTools();
void notifyToolsListChanged();   // 主动推送 notifications/tools/list_changed 给所有已连接客户端
void closeGracefully();
```

有了 `addTool`/`removeTool`/`notifyToolsListChanged` 三件套，"工具热上下线"不再需要重启发布：灰度一个新工具、下线一个出问题的工具、按租户临时启用某能力，都变成运行时操作，且**变更会实时推送到所有已连接的客户端**——客户端的 Agent 不需要重连就能看到新工具。这是 §4 治理四件套与 §5 网关化的协议层地基。

**注解速记的三张属性表**（2.0.0，javap 实证；与 §2.3 的 `@McpTool` 族同一 jar、同一扫描器）。`@McpResource` 的七属性 §2.3 已给全，回指即可，这里补 `@McpPrompt` 与补全注解 `@McpComplete`：

**`@McpPrompt`**（方法级，方法即 Prompt 模板）：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `name()` | `String` | `""`（空则用方法名） | 模板名（`prompts/list` 原样下发） |
| `title()` | `String` | `""` | 人类可读展示名 |
| `description()` | `String` | `""` | 模板用途说明 |
| `metaProvider()` | `Class<? extends MetaProvider>` | `DefaultMetaProvider.class` | `_meta` 数据提供者 |

**`@McpComplete`**（方法级，补全建议的注解形态）——恰好两个属性且**语义互斥**：

| 属性 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `prompt()` | `String` | `""` | 声明"本方法为**该 Prompt 模板**的参数提供补全候选" |
| `uri()` | `String` | `""` | 声明"本方法为**该资源 URI** 提供补全候选" |

一个方法二选一：填 `prompt` 就是模板参数补全器，填 `uri` 就是资源地址补全器，两个都空等于什么都没声明。方法签名约定：入参取用户已输入的前缀（`CompleteRequest.argument().value()`），返回候选列表。

**再往前一步：Completions——三原语之外的第四种服务端能力**。它不产生内容，只产生**输入建议**：用户在宿主界面填 Prompt 模板参数或资源地址打到一半，客户端调 `completion/complete` 问服务端"以这个前缀还能填什么"，服务端回候选列表。类比：HTML `<datalist>` 的服务端版——表单还是用户填，服务端只递选项卡。类比到此为止：datalist 是纯前端枚举，Completions 的候选可以来自服务注册表/配置中心，等于把"参数怎么填才对"的领域知识下放给每一个客户端。能力开关在 `spring.ai.mcp.server.capabilities.completion`（默认 `true`，§3.2 全表）——实测握手响应里它以 `completions{}` 出现在服务端能力声明中（[教程 05-SpringAI核心机制/10-MCP协议 §2.3] 的能力表）。

编程式注册走与 Resources/Prompts 同一条路——向容器投放 `SyncCompletionSpecification` Bean：

```java
// config/CompletionConfig.java —— Spring AI 2.0.0 / MCP SDK mcp-core 2.0.0（javap 实证）
package com.example.mcpserver.config;

import java.util.List;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class CompletionConfig {

    // SyncCompletionSpecification 是 record 双参构造（无 Builder）——与 §1.3 说的同构性差异一致
    @Bean
    McpServerFeatures.SyncCompletionSpecification serviceArgCompletion() {
        // CompleteReference 是接口，两个实现：PromptReference（模板参数补全）/ ResourceReference（资源地址补全）
        McpSchema.PromptReference ref = new McpSchema.PromptReference("weekly-report");
        return new McpServerFeatures.SyncCompletionSpecification(
                ref,
                (McpSyncServerExchange exchange, McpSchema.CompleteRequest request) -> {
                    String typed = request.argument().value();   // 用户已敲进输入框的前缀
                    List<String> candidates = List.of("order-service", "risk-service", "ops-service")
                            .stream()
                            .filter(s -> s.startsWith(typed))    // 示例按前缀过滤；生产实现查服务注册表
                            .toList();
                    // CompleteCompletion 可带 total/hasMore 分页语义；本例一次性给全
                    return new McpSchema.CompleteResult(
                            new McpSchema.CompleteResult.CompleteCompletion(candidates));
                });
    }
}
```

签名速查（javap 实证，`mcp-core-2.0.0`）：

| 类型 | 形态 | 关键成员 |
|------|------|---------|
| `SyncCompletionSpecification` | record（无 Builder） | `(CompleteReference referenceKey, BiFunction<SyncServerExchange, CompleteRequest, CompleteResult> completionHandler)` |
| `CompleteReference` | **接口**（命名陷阱：不存在 `CompletionReference` 这个类） | `type()` / `identifier()`；实现 `PromptReference`、`ResourceReference` |
| `CompleteRequest` | record + builder | `ref()` / `argument()`（嵌套 record `CompleteArgument(name, value)`）/ `meta()` / `context()` |
| `CompleteResult` | record | 嵌套 `CompleteCompletion(List<String> values)`，可带 `total` / `hasMore` |

两个工程注意：

1. completion 只能**建时注册**——`McpSyncServer` 没有 `addCompletion/removeCompletion`（javap 实证），运行时换候选逻辑要在 handler 内部做（查表路由），而不是换规格；
2. 候选列表是发给客户端渲染的**下拉建议**，不是鉴权边界——真正拦住越权的是工具执行层的租户校验（§4.3）；补全列表泄露一个服务名不构成攻击面，但也不该把内部敏感命名空间倾倒进去。

### 2.6 反向能力的服务端发起面：Sampling 与 Elicitation

[教程 05-SpringAI核心机制/10-MCP协议 §3.7] 讲过三个"反向能力"的概念与客户端开关；服务端侧它们不是配置，而是**两个方法调用**——都挂在 Exchange 上（§3.3 时序图里的那个会话上下文对象）。这一节回答"谁在什么时机调、调了会发生什么"。

**Sampling：工具执行中途借宿主的模型**。`McpSyncServerExchange.createMessage(CreateMessageRequest)`（javap 实证，同步返回 `CreateMessageResult`；Async 版 Mono 化）——工具 handler 执行到一半需要一次模型补全（摘要、分类、翻译），就调它把请求转给宿主的 LLM。典型场景：`summarize_document` 工具不想自带模型依赖，让宿主出算力。写法上它就是一个完整可编译的规格 Bean，`exchange` 由 callHandler 的第一个参数给出：

```java
// config/SummarizeTools.java —— Spring AI 2.0.0 / mcp-core 2.0.0（签名 javap 实证）
package com.example.mcpserver.config;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class SummarizeTools {

    @Bean
    McpServerFeatures.SyncToolSpecification summarizeDocumentTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("summarize_document")
                .description("长文本摘要：输入一段长文本，返回不超过 3 句话的摘要（由宿主模型代跑补全）")
                .inputSchema(Map.of(          // Schema 用 Map 构建，不手写 JSON 串
                        "type", "object",
                        "properties", Map.of(
                                "longText", Map.of("type", "string",
                                        "description", "要摘要的长文本"))),
                        "required", List.of("longText"))
                .build();

        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((McpSyncServerExchange exchange, McpSchema.CallToolRequest request) -> {
                    String longText = String.valueOf(request.arguments().get("longText"));
                    // 服务端反向借宿主的模型做一次补全——宿主没配 sampling 处理器时此调用被拒（见本节末尾）
                    McpSchema.CreateMessageResult llmResult = exchange.createMessage(
                            McpSchema.CreateMessageRequest.builder()
                                    .messages(List.of(new McpSchema.SamplingMessage(
                                            McpSchema.Role.USER,
                                            new McpSchema.TextContent(longText))))
                                    .systemPrompt("你是摘要助手，输出不超过 3 句话。")
                                    .maxTokens(500)
                                    .build());
                    // llmResult.content() 即宿主模型返回的补全内容，随本工具的结果一起回传
                    return McpSchema.CallToolResult.builder()
                            .addTextContent(String.valueOf(llmResult.content()))
                            .build();
                })
                .build();
    }
}
```

**管控视角**：这行代码是第三方 Server"借你的 API Key 刷量"的入口——客户端不注册 sampling 处理器（教程 01 §3.6 的默认态）时它直接被拒；企业内放行要过模型白名单 + Token 预算两道闸（管控落点见 [项目 08-Agent供应链安全网关]）。

**Elicitation：工具执行中途向用户要输入**。`McpSyncServerExchange.createElicitation(ElicitRequest)`（javap 实证，同步返回 `ElicitResult`）——handler 跑到一半发现缺一个用户决策（"退款单超过 30 天，需要用户确认走特殊通道吗？"），发一个表单式请求给宿主。2.0.0 的 `ElicitRequest` 是**接口**，两个实现对应两种模式（javap 实证）：

| 模式 | 实现类 | 语义 | 回执方式 |
|------|--------|------|---------|
| **Form**（表单） | `ElicitFormRequest`（record；静态 `builder(message, requestedSchema)`，`requestedSchema(): Map<String,Object>`） | 宿主渲染表单、用户填完返回 | 同步——`createElicitation` 的返回值就是 `ElicitResult`（`action()` 枚举 + `content()`） |
| **URL**（跳转） | `ElicitUrlRequest`（record；`url()` + `elicitationId()`） | 宿主引导浏览器去外部页面完成（OAuth 授权、支付确认） | 异步——宿主事后发 `elicitation/complete` 通知，服务端经 `McpSyncServer.sendElicitationComplete(elicitationId, notification)`（2.0.0 新增方法）收到回执 |

Form 模式一次往返拿结果；URL 模式把"等待"拆成两段（发起 + 回执通知）——因为用户去浏览器操作的时间不可控，同步挂死请求不可行。分界判据一句话：**输入能在对话框里以结构化字段完成 → Form；需要跳出会话的外部系统交互（登录、支付）→ URL**。

**默认拒绝原则在这里同样成立**：客户端没配 elicitation 处理器时，`createElicitation` 会被拒——工具作者要把"宿主可能不支持"写进 handler 的降级路径（拒绝 → `isError(true)` 提示改走人工通道），而不是假设一定有人接。

**一问自查**：Sampling 与 Elicitation 都是"服务端发起、客户端配合"，它们与普通 `tools/call` 在方向上的本质不同是什么？（答：正常链路是"模型决定调工具、服务端执行"；这两个是执行到一半**反过来**向宿主要资源——模型算力或用户输入。所以客户端不配处理器即拒，是安全的默认。）

### 2.7 路径 D：SDK 命令式构建——脱离 Boot 的嵌入式 Server

前三条路径全部活在 Spring 自动装配里。还有一个场景它们覆盖不了：**宿主不是 Spring Boot 应用**——纯 Java 的 CLI 工具、已有 main 入口的桌面程序、或者单元测试里想内嵌一个真协议 Server——这时你直接面对 MCP SDK 的命令式 API：`McpServer.sync(transport)` 一路链下去 `build()`。写之前先看静态入口全貌（javap 实证，`mcp-core-2.0.0`——**六个静态方法按 transport 接口分三对**）：

| 入口 | 参数 transport 类型 | 返回 Specification | 对应形态 |
|------|--------------------|--------------------|---------|
| `McpServer.sync(...)` / `async(...)` | `McpServerTransportProvider` | `SingleSessionSyncSpecification` / `AsyncSpecification` | stdio、SSE（单会话） |
| `McpServer.sync(...)` / `async(...)` | `McpStreamableServerTransportProvider` | `StreamableSyncSpecification` / `AsyncSpecification` | Streamable HTTP |
| `McpServer.sync(...)` / `async(...)` | `McpStatelessServerTransport` | `StatelessSyncSpecification` / `StatelessAsyncSpecification` | STATELESS（独立构建器类） |

最容易写错的点：`sync(...)` 的返回类型是 **`SingleSessionSyncSpecification`** 这类具体子类型，不是抽象的 `SyncSpecification`——声明变量时照抄下例。

完整可运行的 stdio Server（一个 main，无 Spring）：

```java
// SdkStdioServer.java —— 纯 Java 21 + mcp-core 2.0.0（javap 实证）
// classpath 需要：mcp-core、mcp-json-jackson3、reactor-core、slf4j-api
package demo.sdkserver;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

public class SdkStdioServer {

    public static void main(String[] args) {
        // JSON 序列化器经 ServiceLoader 发现 Jackson3 绑定（McpJsonDefaults.getMapper()）；
        // 显式 new JacksonMcpJsonMapper(JsonMapper) 等价
        var transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper());

        McpSyncServer server = McpServer.sync(transport)      // 返回 SingleSessionSyncSpecification
                .serverInfo("sdk-stdio-server", "1.0.0")      // 握手时上报的 Implementation
                .requestTimeout(Duration.ofSeconds(20))
                .capabilities(McpSchema.ServerCapabilities.builder()
                        .tools(true)                          // 声明 tools 能力（对应 capabilities.tool 配置键）
                        .build())
                .toolCall(                                    // 2.0.0 只有 CallToolRequest 新式 handler
                        McpSchema.Tool.builder()
                                .name("echo")
                                .description("Echo back the given message")
                                .inputSchema(Map.of(          // Schema 用 Map 构建，不手写 JSON 串
                                        "type", "object",
                                        "properties", Map.of(
                                                "message", Map.of("type", "string"))),
                                        "required", List.of("message"))
                                .build(),
                        (exchange, request) ->
                                McpSchema.CallToolResult.builder()
                                        .addTextContent("echo: " + request.arguments().get("message"))
                                        .build())
                .build();

        // stdio 形态：main 线程随后交由传输层读 stdin——宿主杀掉子进程即 Server 下线
        Runtime.getRuntime().addShutdownHook(new Thread(server::closeGracefully));
    }
}
```

写法说明三句：

1. `Tool` 与 `CallToolResult` 都有 Builder（`addTextContent` / `isError`——错误语义与 [教程 05-SpringAI核心机制/10-MCP协议 §4.4] 同一套判据：该让模型知道的失败回 `isError(true)`）；
2. 先建规格再投喂的形态是 `McpServerFeatures.SyncToolSpecification.builder().tool(...).callHandler(...).build()`，适合配合 `McpSyncServer.addTool(...)` 做动态治理（§2.5）；`toolCall(Tool, handler)` 是"一步注册"的速记；
3. 这套 Server 的**验证不需要任何宿主**——printf 几行 JSON-RPC 管道喂进去就能看到响应（§3.4 招一），这也是单测内嵌协议 Server 的标准姿势：测试里把标准流换成内存流（`StdioServerTransportProvider` 的三参构造 `(mapper, InputStream, OutputStream)`，javap 实证）。

Streamable HTTP 形态的裸 SDK 用法（骨架）：`HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/mcp").jsonMapper(McpJsonDefaults.getMapper()).build()` 产出的 Provider 挂进任意 Servlet 容器，其余与 stdio 版对称——但真要独立部署 HTTP 服务，回到 §2.1 的 starter 路径更省（容器、优雅停机、观测都是现成的）。裸 SDK 的甜蜜点在 stdio/嵌入式/测试，不在自建 HTTP 容器。

#### 合上书自查

同一个 `@Tool` 工具类，为什么进程内 ChatClient 和远程 MCP 客户端都能用？——靠 §2.2 的 `ToolCallbackConverterAutoConfiguration` 自动聚合（一套实现双面消费）；说出"容器里所有规格 Bean 会被自动装配收拢进 Server"（§2.1 的 javap 注入列表），说明本节你拿到了。



## 3. 传输层选型：STDIO vs SSE vs Streamable HTTP

### 3.1 三种传输的适用边界

| 维度 | STDIO | HTTP + SSE（旧） | **Streamable HTTP（现行）** |
|------|-------|------------------|---------------------------|
| 部署形态 | Server 是 Host 的**本地子进程** | 远程独立服务 | 远程独立服务 |
| 载体 | 标准输入/输出 | 双端点（`/sse` + message 端点） | 单一 `/mcp` 端点 |
| 会话 | 进程一对一 | `Mcp-Session-Id`（SSE 通道维系） | `Mcp-Session-Id`（HTTP 头维系） |
| 适用 | 个人桌面 Agent（Claude Desktop）、本地开发调试 | 2024-11 旧规范，兼容存量 | **2025-06 规范起的生产默认** |
| starter | `spring-ai-starter-mcp-server` | webflux starter（`protocol: sse`） | webflux starter（`protocol: streamable`，默认） |

这张表的第一行就解释了 §2.1 两个 starter 的分野，最后一行解释了 §2.1 配置里 `protocol: streamable` 的含义。选择逻辑很直接：**本地进程用 STDIO，远程生产用 Streamable HTTP**。SSE 传输在服务端 2.0.0 中仍然可用（`McpServerProperties.ServerProtocol` 枚举 `SSE/STREAMABLE/STATELESS`，javap 实证），定位是兼容存量客户端。另有一个 `STATELESS` 协议（`McpServerStatelessAutoConfiguration` + `WebFluxStatelessServerTransport`，实证存在）：无会话状态、每请求独立，适合纯函数式无状态工具的水平扩容场景。**代价是双向边界的两半**（官方 stateless 页 NOTE 同口径）：无会话 ⇒ **下行通知**（`notifyToolsListChanged` 等以会话为前提）与**对客户端的反向请求**（sampling / elicitation / ping）**均不可用**——§2.6 刚教过的反向能力在这里整体失效，且注解框架对带双向上下文参数的方法直接过滤不注册（§2.3 特殊参数节的过滤矩阵），两层边界叠加才是完整代价。

> **实证修订（2026-11-04）**：上文与定位块的"webmvc 构件不存在"是旧仓库快照下的结论，已推翻——`spring-ai-starter-mcp-server-webmvc:2.0.0` 真实存在（Maven Central + 本地补拉 jar 双实证），自带 `spring-boot-starter-web`，并带三套自动装配（`McpServerSseWebMvcAutoConfiguration` / `McpServerStreamableHttpWebMvcAutoConfiguration` / `McpServerStatelessWebMvcAutoConfiguration`，jar 内 AutoConfiguration.imports 实测）。也就是说 **Servlet 栈同样拥有完整的 SSE / Streamable / STATELESS 服务端路径**（`mcp-spring-webmvc` 的三个 transport 经 `getRouterFunction()` 挂 Spring MVC 函数式路由，与 WebFlux 形态逐字对称）。本文教学主线维持 WebFlux（与本仓技术栈一致），但"什么时候该选 Servlet 线"这个架构问题必须回答——展开见 §3.5。


### 3.2 服务端配置键全表（configuration-metadata 实证）

以下键全部来自 `spring-ai-autoconfigure-mcp-server-common-2.0.0.jar` 内嵌的 `spring-configuration-metadata.json`（javap 常量池交叉核对 `CONFIG_PREFIX = "spring.ai.mcp.server"`）：

```yaml
# application.yml —— Spring AI 2.0.0 服务端配置键（全部实证）
spring:
  ai:
    mcp:
      server:
        enabled: true                    # 默认 true
        name: "order-mcp-server"         # 默认 mcp-server；Implementation.name
        version: "1.0.0"                 # Implementation.version
        type: ASYNC                      # SYNC | ASYNC（默认 sync）——WebFlux 栈必须 ASYNC
        protocol: streamable             # STREAMABLE（默认）| SSE | STATELESS
        stdio: false                     # true = 切到 stdio 并关闭三套 web 传输自动装配（webmvc/webflux starter 上的切换开关）；纯 STDIO starter 缺省即 stdio，无需配此键
        instructions: "订单域工具集，查询只读、退款高危"
        request-timeout: 20s             # 默认 20s
        annotation-scanner:
          enabled: true                  # @McpTool 扫描器，默认 true
        capabilities:                    # 能力开关，全部默认 true
          tool: true
          resource: true
          prompt: true
          completion: true
        tool-response-mime-type:         # 工具名 → 响应 MIME（结构化输出协商）
          query_order: application/json
        tool-change-notification: true   # 工具清单变更通知，默认 true
        resource-change-notification: true
        prompt-change-notification: true
        expose-mcp-client-tools: false   # 默认 false——置 true 才把本进程作为 MCP 客户端拉到的下游工具再暴露到本 Server 面（§2.2 防回环默认值的来源，§5 网关聚合的自动装配形态）
        tool-callback-converter: true    # 关掉即停止"容器内 ToolCallback/Provider → MCP 工具"的自动聚合（唯一开关；条件键，不出现在 configuration-metadata，经 ToolCallbackConverterCondition 消费）
        streamable-http:
          mcp-endpoint: /mcp             # Streamable HTTP 单端点，默认 /mcp
          disallow-delete: false         # 是否拒绝 DELETE（会话终止语义）
          keep-alive-interval: 30s       # 保活间隔（默认 null=不启用；官方口径：streamable-http 下仅作用于 SSE 监听连接，§3.5 回指此处）
        sse:                             # SSE 时代的兼容键（protocol: sse 时生效）
          base-url: ""                   # 键实为 spring.ai.mcp.server.base-url
          sse-endpoint: /sse             # spring.ai.mcp.server.sse-endpoint
          sse-message-endpoint: /mcp/message
```

四个高频误配提前排雷：

1. **`type` 与技术栈不匹配**。`sync`（默认！）的阻塞实现在 EventLoop 上执行会卡死整个响应式应用（WebFlux 铁律见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。本项目 WebFlux 栈必须显式 `type: ASYNC`。教程 01 §4.2 已有此警示，此处从配置键实证角度再次钉死。
2. **`spring.ai.mcp.server.stdio=true` 误开在 HTTP 应用上**。自动装配里有 `McpServerStdioDisabledCondition`（类名实证）做条件守卫，但显式配错仍会导致奇怪的装配行为——HTTP 服务保持默认 `false`。
3. **客户端键与服务端键混淆**。`spring.ai.mcp.client.streamable-http.connections.<name>.url` 是**客户端**连别人的键；服务端被连用的是 `spring.ai.mcp.server.*`。别把客户端连接配置粘进服务端应用。
4. **web + webflux 双 starter 同存时 Servlet 优先**（官方 stdio-sse 页 NOTE 同口径）：classpath 同时存在 `DispatcherServlet`（`spring-boot-starter-web`）与 `DispatcherHandler`（webflux）时，Boot 默认按 Servlet 分发——给 WebFlux MCP Server 工程误加 web starter 后，RouterFunction 挂的 `/mcp` 端点**静默失效**（走 MVC 分发，无对应 handler）。症状是"启动一切正常但 `/mcp` 404"；排查第一刀 = 查依赖树里有没有混入 `spring-boot-starter-web`。

### 3.3 一次 tools/call 的完整交互

```mermaid
sequenceDiagram
    autonumber
    participant Model as 模型（推理侧）
    participant Host as Agent Host<br/>（MCP Client 所在进程）
    participant EP as MCP Server<br/>/mcp 端点（WebFlux）
    participant Srv as McpSyncServer<br/>协议分发
    participant Exch as McpSyncServerExchange<br/>会话上下文
    participant Tool as @Tool/@McpTool 方法<br/>业务 Service

    Model->>Host: 决策调用 queryOrder("ORD-1024")
    Host->>EP: POST /mcp（JSON-RPC tools/call，头带 Mcp-Session-Id）
    EP->>Srv: 反序列化 CallToolRequest
    Srv->>Srv: 输入校验（validateToolInputs + inputSchema）
    Srv->>Exch: 构造 Exchange（sessionId / getClientInfo）
    Exch->>Tool: callHandler 执行业务逻辑
    Tool-->>Exch: 业务结果
    Exch-->>Srv: CallToolResult（content/structuredContent/isError）
    Srv-->>EP: JSON-RPC 响应
    EP-->>Host: 200（结果经 SSE 或 HTTP 体回传）
    Host-->>Model: 工具结果注入对话，继续推理
```

图上第 4、5 步是服务端治理的两个关键挂点：

- **输入校验**在分发层——`McpServer.SyncSpecification` 提供 `validateToolInputs(true)` 与 `strictToolNameValidation(true)`（javap 实证；自动装配路径下由 SDK 内建默认生效）；
- **会话上下文**在 Exchange——`McpSyncServerExchange` 的方法面（javap 实证）：

| 方法 | 语义 |
|------|------|
| `sessionId()` | 当前会话 ID |
| `getClientInfo()` | 调用方 `Implementation`（握手时上报的身份） |
| `getClientCapabilities()` | 客户端能力声明 |
| `transportContext()` | 传输层上下文 |
| `progressNotification()` / `loggingNotification()` / `createElicitation()` | 反方向的三个出口：进度通知、日志通知、向客户端反向要输入（§2.6） |

§4.3 的鉴权与 §4.4 的租户归因都从 Exchange 这个对象下手。

### 3.4 本地验证三招：不起 LLM 也能验通 Server

本节是全篇的"落地刹车"。§2 与 §2.7 的所有代码都有一个共同的验证焦虑：MCP Server 的消费方是 LLM 宿主，难道每次验证都要起一个 Agent？**不用**。协议本身就是可手工驱动的——stdio 形态用管道、HTTP 形态用 curl，三条命令把"依赖装配、Schema 生成、工具执行"全部验完。以下命令与输出均为本仓实测原文（Spring AI 2.0.0 + Boot 4.1.0，2026-11-04；单引号内的 JSON 是测试载荷，按铁律口径不算代码）。

**招一：stdio 管道手测**。stdio Server 消费 stdin 上的换行分隔 JSON-RPC——那就用 printf 喂四行（握手 → 就绪通知 → tools/list → tools/call），stdout 上收响应：

```bash
# 四行 JSON-RPC 喂进 stdio Server；sleep 让 stdin 多开几秒（坑 B 的解法）
( printf '%s\n' \
'{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"pipe-probe","version":"0.1"}}}' \
'{"jsonrpc":"2.0","method":"notifications/initialized"}' \
'{"jsonrpc":"2.0","id":2,"method":"tools/list"}' \
'{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":{"message":"stdio-hello"}}}' \
; sleep 4 ) | java -jar target/mcp-server-stdio.jar
```

动手前先踩平三个坑（全部实测踩过）：

- **坑 A：stdout 污染——stdio 第一大坑**。默认配置下 Spring Boot 的 banner 与全部启动日志**走 stdout**，和 JSON-RPC 报文混在同一条管道里，宿主的解析器连第一个 initialize 响应都读不出来。实测干净配方（stdout 上协议报文零污染行）：

```yaml
# application.yml —— stdio Server 的"干净 stdout"三件套（实测配方）
spring:
  main:
    web-application-type: none      # 明确不启 web 容器（stdio 场景）
    banner-mode: off                # banner 不许占 stdout
  ai:
    mcp:
      server:
        name: mcp-stdio-server
        version: "1.0.0"
        stdio: true                      # web starter 上是切换开关；纯 STDIO starter 缺省即 stdio，此键可省（写出显式无害）
logging:
  file:
    name: /var/log/mcp/server.log   # 日志全部改走文件
  pattern:
    console: ""                     # 控制台 pattern 置空——实测 stdout 只剩协议报文
```

- **坑 B：stdin 提前 EOF**。printf 喂完管道就关，Server 主线程还在启动、没来得及处理最后几行——实测 `tools/call` 的响应丢失。解法就是命令里的 `sleep 4` 让 stdin 多开几秒（生产形态交给宿主进程管理生命周期，不存在这个问题）。
- **坑 C：stderr 是你唯一的安全日志出口**。stdio 形态下启动期问题全在 stderr 里（它不进协议通道），排障先看 stderr。

✅ **立即验证**：跑上面的管道命令，stdout 收到三行响应——`id:1` 带 `capabilities` 与 `serverInfo`、`id:2` 的 `tools` 数组里有 `echo` 且 `inputSchema.required` 含 `message`、`id:3` 的 `text` 是 `"echo: stdio-hello"` = 依赖、Provider、传输三层全部接通；看到 `id:2` 的 `tools` 数组为空 = Provider Bean 没接上，回 §2.1 的装配链按"源头 Bean → 聚合装配类 → Transport"顺序排查。

**招二：curl 三连打 Streamable HTTP**。远程形态验证更直观——三个请求走完协议生命周期（`SID` 从第 1 连的响应头里复制）：

```bash
# 第 1 连：initialize 握手——-D - 把响应头打到 stdout，抓 Mcp-Session-Id
curl -s -D - -o /dev/null -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.1"}}}'

# 第 2 连：tools/list（带会话头）
SID=粘贴上一步的会话ID
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# 第 3 连：tools/call 实际执行一次
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hello-architect"}}}'
```

实测输出有三个细节值得盯着看：① `initialize` 回 `application/json`，而 `tools/list` / `tools/call` 回的是 **SSE 帧**（`event:message` 行 + `data:` 行内嵌 JSON-RPC）——同一端点双形态是 Streamable HTTP 的规范行为不是 bug，curl 里照读 `data:` 行即可；② `notifications/initialized` 通知回 **HTTP 202**——受理即止；③ 工具返回的 String 被 Jackson 序列化成带引号的 JSON 字符串（`"\"echo: hello-architect\""`）——工具返回类型决定报文形态，想回结构化对象就走 `tool-response-mime-type` + `outputSchema`（§4.1 的结构化输出协商）。

✅ **立即验证**：第 1 连看到 `Mcp-Session-Id` 响应头且状态 200 = 端点活着、协议栈装配成功；第 2 连看到 `tools` 数组含你的工具名与完整 `inputSchema` = Provider 路径通了、Schema 生成正确；第 3 连看到 `isError:false` 与工具内容 = 执行链通了。三连各自失败时按招三的表对号入座。

**招三：负路径排错速查**（全部实测形态，协议语义展开见 [教程 05-SpringAI核心机制/10-MCP协议 §2.3]）：

| 现象 | 实测形态 | 根因与对策 |
|------|---------|-----------|
| 所有请求 400 | HTTP 400，`Session ID missing` | 没带（或被剥掉）`Mcp-Session-Id` 头——网关/代理剥自定义头是常见根因，加进透传白名单 |
| 会话 ID 对不上 | HTTP 404，`Session not found` | 服务端重启过或会话过期——重新 initialize，别复用旧 ID |
| `Accept` 只写了 `application/json` | HTTP 400（空响应体） | Streamable HTTP 要求双形态都声明，补 `, text/event-stream` |
| `tools/list` 返回空数组 | HTTP 200 但 `tools` 为空 | Provider Bean 缺失或 `@Tool` 没扫到——按 §2.1 装配链三层逐层查 |
| `tools/call` 报 Unknown tool | HTTP 200，`error.code = -32602` | 工具名不匹配——注意多 Server 场景的命名空间前缀（教程 01 §7.3） |
| GET `/mcp` 卡住不返回 | 连接挂起、无响应 | **正常行为**：GET 是服务端下行 SSE 长连接，curl 手测加 `-m 5` 限时 |

**验证完成判据**：三招全绿 = 依赖装配、注册链、执行链、Schema 四件事全部实证通过——此时再接真宿主（Claude Desktop / 你的 Agent 平台）只剩"消费方配置"一类问题，排障半径从全链路缩小到客户端配置。

### 3.5 生产部署：会话、扩容与负载均衡

写完、验通之后，架构师还要回答部署形态的三件事：**会话状态放在哪、多实例怎么扩、负载均衡怎么配**。三件事在 MCP 语境下都由一个变量决定——**协议形态选了带会话的还是无状态的**（§3.1 的 `protocol`）。

**形态 × 部署拓扑对照**（判据先行，再谈做法）：

| 部署拓扑 | 适用形态 | 负载均衡策略 | 理由 |
|---------|---------|-------------|------|
| 单实例 | 任意 | 无 LB | 最简部署；stdio 形态只能这样（子进程一对一） |
| 多实例 + 会话形态 | STREAMABLE / SSE | **会话亲和**：按 `Mcp-Session-Id` 请求头哈希路由 | 会话表在各实例内存里，跨实例不共享——同一会话的请求必须回到同一实例 |
| 多实例 + STATELESS | STATELESS | 任意轮询 | 无会话状态，任何实例可处理任何请求——水平扩容的自由态（代价见 §3.1：放弃会话通知类能力） |

会话亲和的具体做法按既有基建走（按 `Mcp-Session-Id` 做一致性哈希即可，不需要发明新机制）。代价要心里有数：**粘住的实例宕机，它名下的会话全部失效**——客户端收到 404 后重新 initialize 恢复（[教程 05-SpringAI核心机制/10-MCP协议 §5.7] 的重连语义）。

所以 Server 要把"会话可重建"设计进去：**会话里只放可再生的握手状态，业务状态留在你自己的存储里**——这条设计纪律让"实例挂了换一台重握手"变成无损操作。

**一个必须实证说清的部署陷阱（2026-11-04 实测）**：规范描述的会话终止是"客户端发 DELETE → 服务端销毁会话、后续请求 404"，但 Spring AI 2.0.0 的 WebFlux Streamable 传输**实测 DELETE 返回 200 后会话仍然可用**（同一会话头的 tools/list 照常 200）。

工程结论：**LB/网关的会话表清理不能依赖客户端 DELETE**——以空闲超时为准，DELETE 只当作客户端的礼貌性告别。

顺带说明多实例的进阶方案：SDK 留有 `DefaultMcpStreamableServerSessionFactory` 扩展缝（javap 实证）可以自建会话工厂做"会话表外置（Redis/DB）"，但 SDK 没有任何现成分布式会话实现——动手前先掂量 STATELESS 是不是已经够用（无会话 = 无亲和 = 无这份复杂度）。

**保活与超时的三方协同**。服务端 `keep-alive-interval`（配置键全表 §3.2 的 `streamable-http.keep-alive-interval`，默认 null=不启用；官方口径：streamable-http 下仅作用于 SSE 监听连接）掐半开连接（[教程 05-SpringAI核心机制/10-MCP协议 §5.7]），客户端侧 SDK 没有 keepAlive——所以网关/LB 的 idle timeout 必须与协议静默期协同，否则长会话被 LB 单方面掐掉、两端都懵。核对清单三条：

1. Server keep-alive 间隔 ≤ LB idle timeout；
2. 客户端自建 ping 周期 < LB idle timeout；
3. SSE 响应经过 Nginx/CDN 时**关闭响应缓冲**（`proxy_buffering off` 一类），否则 SSE 帧被代理攒着不吐、流式变成"一次性到账"（通用坑与排障见 [教程 11-企业级架构主干/18-IM渠道接入工程]）。

**WebMvc（Servlet）还是 WebFlux——同题选型**（webmvc starter 已实证存在，2026-11-04 修订，选型自此可以完整回答）：

| 维度 | WebFlux + ASYNC（本文主线） | WebMvc + SYNC |
|------|---------------------------|---------------|
| 线程模型 | EventLoop 少线程 + Reactor 非阻塞 | Servlet 线程池，一请求一线程 |
| 工具实现约束 | 必须**全链路非阻塞**（阻塞工具会卡死 EventLoop——WebFlux 铁律） | **普通阻塞代码直接写**（同步 JDBC/内网 RPC 都行），线程池扛并发 |
| 团队适配 | 要求 Reactor 熟练度 | 传统 Spring MVC 团队零学习成本 |
| 适用 | 已是 WebFlux 技术栈、工具内部本就响应式、长连接密集 | 工具大多是阻塞 IO（查库/调存量 RPC）的团队 |

判据一句话：**工具的天然形态决定栈**——工具方法内部是响应式的（ReactiveMongoClient/WebClient）选 WebFlux；工具方法内部是阻塞 JDBC/legacy RPC 的选 WebMvc，别为了"技术先进"把阻塞代码硬包成响应式再补一堆 `boundedElastic` 调度补丁。两个栈的 MCP 服务端能力对等（SSE/Streamable/STATELESS 三形态齐备、配置键同在 common 包），切换成本主要在工具层代码。

**容量思考的三个抓手**（不给万能公式，给算法）：

1. **连接数**——SSE/Streamable 的会话是长连接，ASYNC 形态下连接只是挂着的读事件，天花板 ≈ EventLoop 数 × 数千；WebMvc 形态下 ≈ 线程池大小——多实例扩容先算这个；
2. **并发工具执行**——真正吃资源的是 tools/call 的业务段，ASYNC 下阻塞段要显式切 `boundedElastic`（[教程 03-WebFlux与响应式编程/06-线程模型与调度器]），容量按 boundedElastic 的并行度与队列算；
3. **下游才是瓶颈**——MCP Server 本身是薄协议层，压测对象必须是"Server + 被调用的下游 Service"整体，单压协议层得到的是虚假容量。

**部署定了之后，把镜头转向对接方**。客户端怎么接这个服务端？四个问题的实证答案全在 [教程 05-SpringAI核心机制/10-MCP协议 §2.4、§5]：

- **装配期握手的失败语义**——`initialized` 开关：默认 eager 握手，服务端不在线则客户端启动直接失败；`false` 转为"启动成功、首调补握手"，服务端恢复后调用或手动 `initialize()` 即自愈；
- **模型可见面的工具白名单**——`McpToolFilter`：过滤发生在 Provider 层，协议清单不受影响；
- **工具动态变更的事件链**——`tools/list_changed` → `McpToolsChangedEvent` → 回调清单自动刷新；
- **多服务端工具名冲突消解**——实测是重名才加 `alt_<N>_<名>` 的冲突消解，**不是**连接名命名空间。

其中与本文部署决策直接联动的一条：**生产客户端建议 `initialized: false`**——这正好把"服务端滚动发布、短暂不在线"从客户端启动失败降级为可重试的调用失败，两侧协同才构成完整的高可用故事。




## 4. 治理四件套

入门能跑通，治理才敢上线。企业级 MCP Server 必须回答四个问题：工具叫什么、谁能进来、谁在调用、出了事怎么查。

### 4.1 命名空间与版本化

**工具命名空间**。多团队共用一个 Server（或一个网关聚合多个 Server，§5）时，裸工具名必然冲突。分层命名是最低成本方案：

```text
<域>_<能力>_<动作>      例：order_query_detail、risk_check_transaction、ops_diagnose_instance
```

命名规范要在准入时（§4.2）机械化校验——`strictToolNameValidation(true)` 保证协议面名称合法，团队前缀规范靠注册清单校验。作为参照：Spring AI 在**客户端侧**聚合多个 MCP Server 时内置了同名问题的解法 `McpToolNamePrefixGenerator` / `DefaultMcpToolNamePrefixGenerator`（spring-ai-mcp jar 实证存在），服务端侧的等价物就是你自己的命名规范 + 准入卡口。

**版本化三层**：

- **Server 级**：`spring.ai.mcp.server.name` + `version`，随握手 `initialize` 上报（`McpSchema.Implementation`），客户端可据此做兼容分支；
- **工具级**：破坏性变更不覆盖旧名——`order_query_detail` 的 v2 用新名（`order_query_detail_v2`）并行暴露，客户端按名迁移，`removeTool` 下线旧名 + `notifyToolsListChanged` 广播；
- **语义注解级**：用 `ToolAnnotations`（`readOnlyHint/destructiveHint/idempotentHint`）声明工具语义，客户端的确认策略依据注解而非猜参数。

**响应类型协商**：`spring.ai.mcp.server.tool-response-mime-type.<tool>`（配置键实证）为单个工具声明响应 MIME，配合 `McpSchema.Tool.outputSchema` 与 `CallToolResult.structuredContent()` 做结构化输出——工具结果直接以 JSON 对象回传，客户端不必从自由文本里抠字段。

### 4.2 准入：Schema 校验与审计注册

一个工具进入 `tools/list`，应该像一次小型上线，而不是加个方法就完事。准入卡口三层：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    IN["工具注册请求<br/>（代码评审 MR / 动态注册 API）"] --> C1{"命名规范校验<br/>域_能力_动作 + 前缀白名单"}
    C1 -->|"不合规"| X1["拒绝注册<br/>回规范修订"]
    C1 -->|"通过"| C2{"Schema 质量校验<br/>inputSchema 完整、required 齐全、<br/>description 无敏感词、注解语义正确"}
    C2 -->|"不达标"| X2["打回<br/>Schema 质量直接决定模型调用质量"]
    C2 -->|"通过"| C3{"安全审查<br/>副作用分级、数据出口评估<br/>（DLP：参数/返回是否带敏感数据）"}
    C3 -->|"高危且无审批闭环"| X3["拒绝或降级为<br/>destructiveHint + 网关强制审批"]
    C3 -->|"通过"| REG["写入注册清单<br/>（名称/版本/Owner/分级/Schema 快照）"]
    REG --> LIVE["addTool + notifyToolsListChanged<br/>上线并对客户端可见"]
    LIVE --> AUD["每次 tools/call 落审计日志<br/>（§4.4 观测）"]

    style X1 fill:#ffcdd2
    style X2 fill:#ffcdd2
    style X3 fill:#ffcdd2
    style LIVE fill:#c8e6c9
```

Schema 质量不是文风问题而是**模型可用性问题**：`description` 是模型决定何时调用、怎么传参的唯一依据（工具接口设计学详见 [教程 18-调优实战与方法论/04-工具调优上：接口设计学]）。准入清单里必须逐项核对：参数是否都有 `@ToolParam/@McpToolParam` 描述、枚举值是否写全、单位是否标注、返回结构是否声明 `outputSchema`。

动态注册的准入用代码落地（Spring AI 2.0.0，注入自动装配的 `McpSyncServer`）：

```java
// registry/ToolAdmissionRegistry.java —— Spring AI 2.0.0（Spring AI 2.0.0 所依赖的 MCP SDK 2.0.0）
package com.example.mcpserver.registry;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.stereotype.Component;

@Component
public class ToolAdmissionRegistry {

    private final McpSyncServer mcpServer;   // 自动装配提供的协议服务 Bean

    public ToolAdmissionRegistry(McpSyncServer mcpServer) {
        this.mcpServer = mcpServer;
    }

    /** 准入 + 上线一体：任何绕过校验的注册路径在编译期就不存在 */
    public void admitAndPublish(AdmissionTicket ticket,
                                McpServerFeatures.SyncToolSpecification spec) {
        validateNaming(ticket.tool().name());        // 域_能力_动作 + 团队前缀白名单
        validateSchema(ticket.tool());               // inputSchema/required/description 完整性
        classifyRisk(ticket);                        // 副作用分级 → 审计清单
        mcpServer.addTool(spec);                     // 协议面上线
        mcpServer.notifyToolsListChanged();          // 广播变更给所有已连接客户端
    }

    public void retire(String toolName) {
        mcpServer.removeTool(toolName);
        mcpServer.notifyToolsListChanged();
    }

    public List<McpSchema.Tool> currentInventory() {
        return mcpServer.listTools();
    }

    private void validateNaming(String name) {
        if (!name.matches("[a-z]+_[a-z]+_[a-z0-9_]+")) {
            throw new IllegalArgumentException("工具命名须为 域_能力_动作: " + name);
        }
    }

    private void validateSchema(McpSchema.Tool tool) {
        Map<String, Object> schema = tool.inputSchema();
        if (schema == null || !schema.containsKey("properties")) {
            throw new IllegalArgumentException("inputSchema 缺失 properties: " + tool.name());
        }
        if (tool.description() == null || tool.description().length() < 20) {
            throw new IllegalArgumentException("description 过短，模型无法可靠决策: " + tool.name());
        }
    }

    private void classifyRisk(AdmissionTicket ticket) {
        // 生产实现：写注册清单表（工具名/版本/Owner/风险级/审批单号），供审计回溯
    }

    public record AdmissionTicket(McpSchema.Tool tool, String owner, String approvalNo) { }
}
```

想更早介入（装配前统一改参数），还有定制钩子：`McpSyncServerCustomizer.customize(McpServer.SyncSpecification<?>)`（javap 实证），可以在 Server 构建前统一设置 `serverInfo`、`instructions`、校验开关。

### 4.3 鉴权：transport 层挂 OAuth/Token

原则一句话：**鉴权在传输层做，工具层只管业务**。MCP Server 是 HTTP 应用，WebFlux 栈下鉴权挂点就是 `WebFilter` 链——在请求进入 `RouterFunction`（`/mcp` 端点）之前完成身份认证，把身份放进 Reactor Context（WebFlux 铁律：**禁止 ThreadLocal 传上下文**，见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]），工具执行时从 Exchange 侧取用。

2025-06 规范把 MCP 的授权方案定为 OAuth 2.1（Server 作为资源服务器，`Mcp-Session-Id` 之外再加 `Authorization: Bearer` 头），完整机器身份模型——Agent 以谁的身份调用、客户端凭证模式、Token 生命周期、攻击面——在 [教程 12-Agent安全深度/05-Agent机器身份与OAuth] 已全量展开，此处只给服务端侧的挂载骨架：

```java
// auth/McpAuthWebFilter.java —— 概念代码（骨架真实：WebFilter/Reactor Context 为 Spring 真实 API；
// Spring Security 资源服务器配置本机未下载 jar，需引入 spring-boot-starter-oauth2-resource-server 后 javap 实证再固化）
package com.example.mcpserver.auth;

import reactor.core.publisher.Mono;
import reactor.util.context.Context;

import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

@Component
public class McpAuthWebFilter implements WebFilter, Ordered {

    static final String CTX_AGENT_KEY = "mcp.agentId";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/mcp")) {
            return chain.filter(exchange);           // 非 MCP 端点不做 MCP 鉴权
        }
        String token = exchange.getRequest().getHeaders().getFirst("Authorization");
        if (token == null || !token.startsWith("Bearer ")) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
        return verifyAndAttribute(exchange, token.substring(7))   // 校验 + 租户归因（生产接 IdP/网关签发体系）
                .flatMap(agentId -> chain.filter(exchange)
                        .contextWrite(ctx -> ctx.put(CTX_AGENT_KEY, agentId)));
    }

    private Mono<String> verifyAndAttribute(ServerWebExchange exchange, String token) {
        // 生产实现：JWKS 校验签名 → 取 clientId/sub → 映射内部 agentId 与租户
        // 占位实现仅示意数据流，禁止在生产使用
        return Mono.just("agent-" + Math.abs(token.hashCode()) % 1000);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 100;  // 在业务过滤链之前
    }

    // 供工具层读取（Reactor Context，非 ThreadLocal）
    public static Mono<String> currentAgentId() {
        return Mono.deferContextual(ctx -> Mono.justOrEmpty(ctx.getOrEmpty(CTX_AGENT_KEY)))
                .cast(String.class);
    }
}
```

工具执行侧就能按身份做数据权限（例如 `queryOrder` 只允许查本租户订单），配合 Exchange 的 `getClientInfo()` 双重核对。会话与鉴权的关系要注意：`Mcp-Session-Id` 是**会话标识不是身份凭证**——会话建立于 `initialize`，鉴权必须逐请求校验 Bearer Token，不能"握手时验一次、会话期内放行"。

把上面骨架放进一次带鉴权的 tools/call 往返，与 §3.3 那张无鉴权时序对照着看：

```mermaid
sequenceDiagram
    autonumber
    participant AG as Agent 客户端<br/>（每请求带 Bearer）
    participant WF as McpAuthWebFilter<br/>（transport 层鉴权）
    participant EP as /mcp 端点<br/>（RouterFunction）
    participant Tool as @Tool 工具方法<br/>（业务 Service）

    AG->>WF: POST /mcp（Authorization: Bearer + Mcp-Session-Id）
    Note over WF: Mcp-Session-Id 是会话标识不是身份凭证——鉴权逐请求做
    WF->>WF: JWKS 验签 → clientId/sub → 映射 agentId 与租户

    alt 校验失败
        WF-->>AG: 401 Unauthorized（请求不进协议层）
    else 校验通过
        WF->>EP: chain.filter + contextWrite（身份写入 Reactor Context）
        EP->>Tool: tools/call 分发（CallToolRequest）
        Tool->>Tool: currentAgentId() 从 Context 取身份（禁止 ThreadLocal）
        Note over Tool: 数据权限：queryOrder 只查本租户订单<br/>配合 Exchange.getClientInfo() 双重核对
        Tool-->>EP: CallToolResult
        EP-->>AG: 200（结果经 SSE 或 HTTP 体回传）
    end
```

鉴权的全部动作（验签、归因、401）都发生在 `/mcp` 端点**之前**的 WebFilter 一处——协议层与工具层对鉴权零感知；身份传导走 Reactor Context：`contextWrite` 放进去、`currentAgentId()` 取出来，全程不碰 ThreadLocal（WebFlux 铁律）。看完应得出：**会话标识 ≠ 身份凭证**，鉴权必须逐请求做，不能"握手验一次、会话期内放行"；工具层拿身份做数据权限，挂点就是骨架里的那一个 WebFilter。

### 4.4 观测：服务端侧 span/指标怎么暴露

先给一个重要的实证结论：**mcp-core 2.0.0 jar 零 Micrometer/Observation 依赖**（`jar tf | grep -i observation` 零命中、pom 无 micrometer 坐标）——即 MCP **服务端侧没有内建观测埋点**。这与客户端侧形成对比：Spring AI 客户端的工具调用观测（`spring.ai.tools.observations.include-content` 等）覆盖的是"你作为 Agent 调别人工具"，不覆盖"你作为 MCP Server 被调"。所以服务端观测必须自建，好在挂点清晰：

- **Span**：自定义 `WebFilter`（复用 §4.3 的那一个，认证+观测同链）在 `/mcp` 请求进入时经 `ObservationRegistry` 开 span（名称建议 `mcp.server.tools/call`，低基数 key-value：工具名、协议、结果状态），从 JSON-RPC 体提取 `method`/工具名；TraceId 传播直接复用 `traceparent` 头的既有链路（[教程 14-TraceId全链路追踪/05-跨服务传播：traceparent穿透WebClient] 的对偶方向），使「Agent → 网关 → 你的 MCP Server → 你的下游」整条链在一个 trace 树里闭合；
- **指标**：同链计数器/计时器（调用次数、时延分布、错误码分布），基数控制遵守 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断]——工具名是天然高基数维度，务必先过 §4.2 的命名规范（枚举化的规范名才能做指标维度）；
- **内容级审计**：参数与结果的完整记录放审计日志而非指标/正链路 span（内容大、含敏感数据，进 span 会污染存储且触碰 DLP 红线），落库方案见 [教程 11-企业级架构主干/04-工具执行可观测与审计] 与 [教程 11-企业级架构主干/06-历史记录持久化与合规]。

组合后的服务端观测视图：WebFilter 链（认证 + 开 span + 计时）→ Exchange 归因（sessionId/getClientInfo 进 span tag 与审计字段）→ 工具执行（业务异常映射 `CallToolResult.isError(true)`，协议层错误不炸连接）→ 审计日志异步落库。整套方案中 Spring 的 `WebFilter`/`ObservationRegistry` 是真实 API，"MCP 请求解析出工具名再建 span"的组合逻辑是本教程给出的概念方案——按铁律声明，落地时按你的 Observation 体系（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]）对齐即可。


## 5. 网关化：多 MCP Server 的统一接入面

单个 Server 的治理到位后，企业马上会遇到下一层问题：工具散在十几个 Server 上，客户端要配十几个连接、鉴权策略各搞一套、审计日志四处散落。**网关化**的答案是把"接入"与"供给"分离——这与本体系反复强调的管控分离（Control Plane 管"谁能用什么"，Data Plane 管"工具怎么执行"）是同一思想的工具域投影（[教程 11-企业级架构主干/00-管控分离架构]）。

先看接入面——客户端只认识一个入口：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    AG1["研发 Agent"] --> G0["MCP 工具网关<br/>统一入口 /mcp<br/>单次握手暴露全网工具"]
    AG2["运营 Agent"] --> G0
    AG3["外部合作方 Agent"] --> G0
```

再看网关上的五个管控件——聚合与裁剪是纵链、审计/限流/鉴权是横链：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    G0b["统一入口 /mcp"] --> G1["聚合：合并 N 个后端 Server 的<br/>tools/list，前缀化命名防冲突"]
    G1 --> G2["裁剪：按租户/Agent 白名单<br/>过滤可见工具清单"]
    G3["审计：全量 tools/call 落审计流<br/>（谁/何时/调什么/参数摘要/结果状态）"] --> G0b
    G4["限流与配额：按 Agent/租户限流<br/>高危工具配额单列"] --> G0b
    G5["鉴权：对外一身份体系<br/>对内映射各后端凭证"] --> G0b
```

最后看后端——被裁剪放行的调用透传到域 Server：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    G2b["白名单裁剪后的 tools/call"] -->|"透传"| S1["订单域 Server<br/>order_* 工具"]
    G2b --> S2["风控域 Server<br/>risk_* 工具"]
    G2b --> S3["运维域 Server<br/>ops_* 工具"]
```

三张图合看：客户端只认识入口（第一张），治理集中一处（第二张），后端 Server 不知道网关存在（第三张）——管控全在网关上，两端零感知。

四个能力逐个说透：

- **聚合（Aggregation）**：网关自身是一个"超级 MCP Server"，向上提供一次握手、一份清单；向下作为 **MCP 客户端**连接 N 个后端 Server（教程 01 §3 的全套客户端机制在此复用），把各自的 `tools/list` 合并。冲突治理用命名空间前缀（`order_`/`risk_`/`ops_` 已在源头规范好，网关只做核对），必要时叠加客户端侧的 `McpToolNamePrefixGenerator` 机制思想做二次兜底。注意防回环：网关聚合来的工具绝不能再被网关自己的 Server 侧转发出去（§2.2 的 `isMcpToolCallback` 排除机制在 SDK 层已挡了一道；官方另给了一条**一行配置的自动装配形态**——服务端键 `expose-mcp-client-tools=true`（§2.2）把客户端拉到的下游工具直接再暴露，但它只有清单合并、没有白名单挂点——学习态手写聚合为的正是注册中心统一视图与命名空间控制，两条路取舍见 [项目 03-MCP工具网关/03-自定义MCP服务端.md] 步骤 1 的对照）。
- **裁剪（Trimming）**：`tools/list` 响应按调用方身份过滤——外部 Agent 只看到公开工具，运营 Agent 看到运营域全集。裁剪必须在**清单层**做而不是调用层拒绝：清单里不出现的工具，模型根本不知道、也就永远不会调，攻击面从"调用被拒"前移到"根本不可见"。
- **审计**：网关是全企业工具调用的天然汇聚点，一条审计流覆盖所有后端。字段至少含：agentId/租户、工具名、参数摘要（DLP 脱敏后）、结果状态、耗时、traceId（与 §4.4 的 span 同源）。
- **限流与配额**：按 Agent/租户两维限流；高危（`destructiveHint=true`）工具单独配额，并可强制升级到 HITL 审批（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）。成本维度可把 Token 计量与工具调用归因合并出"每次工具调用的综合成本"（[教程 11-企业级架构主干/08-成本治理与Token计量]）。

**原理在此，落地在项目**：本文讲的是"为什么与怎么做"的原理层；把网关从最小 demo 逐迭代演进为双面网关（Client+Server 双身份 → 熔断容错 → 计费市场 → 多集群联邦）的完整工程过程，在 [项目 03-MCP工具网关/00-需求分析与架构设计.md] 及其后续迭代篇中全量展开——该项目的需求分析篇把本文 §4 治理四件套落成了具体的数据模型与迭代规划，其 [项目 03-MCP工具网关/03-自定义MCP服务端.md] 正是本文 §2 路径 A（`@Tool` + Provider）的工程化实现。遇到阻塞时按篇互查。

> **想深入？→ [前沿/04-MCP生态全景 §2]**：注册中心在生态里已长成独立赛道——Smithery/mcp.run 等公共注册中心与企业私有注册中心的六功能对标（发现/健康/版本/鉴权/计量/审计）在调研篇有全景对比。本文 §4.2 的准入清单 + `addTool/notifyToolsListChanged` 是它的协议侧地基，多集群联邦的生产态蓝图在 [项目 03-MCP工具网关/07-多集群联邦与路由.md]。



## 6. 企业级应用场景

> **本节做什么**：前文四个 demo 回答了"MCP Server 怎么从能跑做到企业级"（三条暴露路径 → 裸 SDK 内嵌 → 传输选型 → 治理四件套 → 网关化）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§6.1 是看图题（每个行业的现场长什么样），§6.2 是照抄题（四个重点场景共用一个自包含小工程）。MCP 服务端 demo 有一个天然优势：**协议报文完全确定**——JSON-RPC 请求写在 curl 命令里，响应由框架按规范产出，四个场景全部零模型调用、输出逐字可对照（唯一的变量是每次启动重新生成的 `Mcp-Session-Id`）。与 §7「适用场景与不适用场景」分工：那边是选型判断题，这边是行业现场题。

### 6.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 企业工具中台·多业务线工具统一暴露 | 订单、工单、风控各业务线的工具要给全公司的 Agent 用 | 各搞一套内部 RPC，没有标准发现协议——每接一条业务线，客户端就要重写一轮适配 | 路径 A 自动聚合（§2.2）：进程内 `@Tool` 一套实现，进程内消费 + 协议对外双面复用 |
| ISV/软件供应商·工具产品标准化交付 | 把产品能力（BI 查询、CRM 操作）作为工具交付给客户的 Agent 宿主 | 客户的宿主异构（Claude Desktop/自研平台/IDE Agent），逐家定制接口，交付成本失控 | MCP 协议面即标准契约（§1.2 一份实现多方消费）+ Streamable HTTP 远程形态（§3.1） |
| 跨部门平台治理·命名空间与版本化 | 十几个部门往同一工具平台挂工具，工具升级不能砸老调用方 | 裸工具名必撞；覆盖式升级让老客户端静默出错 | `域_能力_动作` 命名 + 工具级 v2 并行暴露（§4.1）；本节场景二现场演示 |
| 金融/支付·高危操作准入 | Agent 能调到退款、转账类工具，误调即资金事故 | 工具进了 `tools/list` 模型就敢调——高危工具与查询工具混在一起没有分级 | 准入三卡口 + 注册清单（§4.2）+ `destructiveHint` 语义注解（§1.4）+ 网关侧强制 HITL |
| 电商·订单/库存工具服务化 | 客服 Agent、运营 Agent、大促值班机器人都要查订单查库存 | 每个系统各连一份库、各写一套查询，口径漂移；改一次工具三处同步 | 订单域独立 Server（§1.2 进程边界即安全边界）+ `addTool` 热上下线（§2.5）；本节场景一即其最小形态 |
| 运维/SRE·内部系统操作工具化 | 值班 Agent 要重启实例、查日志、执行巡检 | 运维工具绝不能混进进程内通用工具池——模型误触重启就是生产事故 | `@McpTool` 协议面专用隔离（§2.3）：只进 MCP 清单、不进进程内工具池 |
| 合规行业·调用全量留痕 | 监管要求每次外部调用逐字可审计：谁、何时、调了什么、参数是什么 | mcp-core 2.0.0 无内建观测埋点（§4.4 实证），协议层不送你审计 | WebFilter 链自建 span/指标（§4.3/§4.4）+ 内容级审计分离落库 |
| 多实例 SaaS·工具服务扩容 | 工具服务要水平扩容扛峰值调用 | 会话粘住实例——宕机一台，它名下会话全失效；客户端 DELETE 还不可信（§3.5 实测） | 形态 × 拓扑对照（§3.5）：无状态工具走 STATELESS 轮询，会话形态走 `Mcp-Session-Id` 亲和 |
| 集团型企业·多 Server 统一接入面 | 工具散在十几个 Server，客户端要配十几个连接、审计四处散落 | 接入面碎片化，鉴权与限流各 Server 一套、口径不一 | 网关化聚合/裁剪/审计/限流（§5）：裁剪前移到清单层收缩攻击面 |
| 上线验收·不起 LLM 验通协议面 | Server 要上线，验收人要证据："依赖装配、Schema、执行链各自验过了吗" | 消费方是 LLM 宿主——难道每次验证都起一个真 Agent？ | 本地验证三招（§3.4）；本节三个场景就是它的企业现场版 |

> 共同判据一眼看穿：上表能落地的行，全部出现"**一套能力要被多宿主、多业务线或多个 Agent 复用，且复用要可治理**"。反例是单体小应用自己一个 Agent 用自己的工具（§7 的不适用场景）——没有跨进程消费方，MCP 服务端是纯开销。

### 6.2 重点场景 × 基础 demo：照抄就能跑

四个最高频的落地形态——**工具中台上线验收、命名空间与版本化、准入与错误语义、三能力原语注解实践**（分别是 §3.4 curl 三连、§4.1 命名规范、§4.2 准入卡口、§2.3/§2.5 三注解属性表的"报文现场版"）。四个场景**共用一个自包含小工程、零模型调用**：JSON-RPC 请求写在 curl 里，响应由框架按规范产出，输出完全确定。每个 demo 都是"一个启动类 + 两三个小类 + 几条 curl"的最小实践件，自包含、照抄即可运行。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test51`、启动类 `ApplicationTest51`、profile 名与配置文件名 `application-test51.yaml` 逐字一致；工程号本身可以换（本篇 = **test51**），自洽不能破。端口固定 **8084**——demo 工程约定不用 8081；10 篇场景四五的 server/client 占 8083/8082，本篇错开用 8084，四个 demo 工程可以同时在线。一处与教程其他篇不同：对外路由不是 `/test51/**` 前缀，而是 **MCP 协议单端点 `/mcp`**（§3.2 的 `streamable-http.mcp-endpoint`，协议端点路径优先于 demo 前缀惯例）。本篇 demo 零模型调用，OpenAI 自动配置在 yaml 全排除，不需要任何模型 key。

demo 骨架目录树（三个场景共用这一个工程）：

```text
src/main/java/test/test51/
├── ApplicationTest51.java         # 启动类：挂 profile test51（下面给出全文）
├── config/
│   └── McpExposureConfig.java     # Provider Bean：@Tool 进 tools/list 的唯一门票（§2.2，下面给出全文）
└── tools/
    ├── OrderQueryTools.java       # 场景一/三：订单域两个只读工具（域_能力_动作 命名，下面给出全文）
    ├── OrderQueryV2Tools.java     # 场景二：v2 并行暴露（工具级版本化，下面给出全文）
    └── ProtocolSurfaceTools.java  # 场景四：三能力原语注解各一（@McpTool/@McpPrompt/@McpResource，下面给出全文）
src/main/resources/
└── application-test51.yaml        # profile 配置（下面给出全文）
```

场景四的类**不进** `McpExposureConfig` 的 Provider Bean——这正是它的演示点之一：`@McpTool` 注解走注解扫描器（§2.3 的 `McpServerAnnotationScannerAutoConfiguration`，默认开启）独立注册，与 @Tool 的 Provider 装配是两条互不相干的链路。

骨架四件（先建好，三个场景共用）——启动类全文：

```java
// test/test51/ApplicationTest51.java —— 启动类：profile 与配置文件名逐字自洽
package test.test51;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 教程 05 夹 11 篇·企业级场景基础 demo
 * 场景一 curl 三连验收 / 场景二 命名空间与版本化 / 场景三 准入与错误语义
 */
@SpringBootApplication
public class ApplicationTest51 {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest51.class);
        application.setAdditionalProfiles("test51");   // 挂上 application-test51.yaml
        application.run(args);
    }
}
```

`src/main/resources/application-test51.yaml` 全文照抄（exclude 清单 = 把与本 demo 无关的自动配置关掉——全家桶工程里数据库/Redis/安全/OpenAI 等自动配置缺配置起不来，排除后纯 WebFlux + MCP 服务端就能启动；本工程只当 Server 不当 Client，MCP 客户端自动配置一并排除——§3.2 排雷 3 的反向面）：

```yaml
# application-test51.yaml —— MCP Server 场景 demo 配置（键的完整规格见本篇 §3.2 全表）
server:
  port: 8084                            # 约定端口：不用 8081；与 10 篇场景四五的 8082/8083 错开
spring:
  ai:
    mcp:
      server:
        name: order-mcp-server          # 握手时上报的 Server 名（serverInfo.name），客户端按它认人
        version: "1.1.0"                # 握手时上报的版本——Server 级版本化的上报位（§4.1）
        type: ASYNC                     # WebFlux 栈铁律：SYNC 的阻塞实现会卡死 EventLoop（§3.2 排雷 1）
        protocol: streamable            # Streamable HTTP 单端点 /mcp（§3.1 的生产默认形态）
        streamable-http:
          mcp-endpoint: /mcp            # 单端点路径（默认即是 /mcp，写出明示）
  autoconfigure:
    exclude:
      # ---- 数据与存储：demo 不连数据库/Redis ----
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      # ---- 安全：demo 端点不做鉴权（生产必须补，挂点见 §4.3 的 WebFilter）----
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      # ---- OpenAI 全家：本 demo 是纯服务端，零模型调用 ----
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
      # ---- MCP 客户端：本工程只当 Server 不当 Client（§3.2 排雷 3 的键混淆反向面）----
      - org.springframework.ai.mcp.client.common.autoconfigure.McpClientAutoConfiguration
```

Provider 装配全文（§2.2 的"缺此 Bean，tools/list 永远为空"）：

```java
// test/test51/config/McpExposureConfig.java —— Provider Bean：§2.2 的"缺此 Bean，tools/list 永远为空"
package test.test51.config;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import test.test51.tools.OrderQueryTools;
import test.test51.tools.OrderQueryV2Tools;

/**
 * 工具暴露装配：把两个工具类的 @Tool 方法收拢成 ToolCallbackProvider。
 * 服务端自动装配（§2.1 实证的 ToolCallbackConverterAutoConfiguration）会把它
 * 转成 MCP 工具规格聚合进 McpServer——没有这个 Bean，@Tool 方法不进 tools/list。
 */
@Configuration
public class McpExposureConfig {

    @Bean
    public ToolCallbackProvider toolCallbackProvider(OrderQueryTools orderQueryTools,
                                                     OrderQueryV2Tools orderQueryV2Tools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(orderQueryTools, orderQueryV2Tools)   // 两个工具类一次收拢
                .build();
    }
}
```

场景一/三共用的工具类全文（`域_能力_动作` 命名即 §4.1 的落地；演示库固定两单——同样入参永远同样出文，这是报文能逐字对照的前提）：

```java
// test/test51/tools/OrderQueryTools.java —— 场景一工具：订单域两个只读查询（@Tool 路径 A，§2.2 同款写法）
package test.test51.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 订单域查询工具（只读）。工具命名走 §4.1 的 域_能力_动作 规范——
 * 工具名会原样进 tools/list，多业务线共用一个 Server 时，域前缀就是命名空间。
 */
@Component
public class OrderQueryTools {

    // 查订单详情：演示库固定收录两单，同样入参永远同样出文——
    // 这是本节 curl 报文能逐字对照的前提（确定性验证优先于数据丰富度）
    @Tool(name = "order_query_detail",
            description = "根据订单号查询订单详情，返回金额、状态与物流单号（只读查询）")
    public String queryDetail(
            @ToolParam(description = "订单号，格式 ORD-数字，演示库收录 ORD-1024 与 ORD-2048") String orderId) {
        if ("ORD-1024".equals(orderId)) {
            return "订单 ORD-1024：金额 ¥299.00，状态 已发货，物流 SF1024000001";
        }
        if ("ORD-2048".equals(orderId)) {
            return "订单 ORD-2048：金额 ¥128.00，状态 已签收，物流 SF2048000002";
        }
        // 未收录单号不抛异常——回工具级兜底文案，报文形态仍是 isError:false 的正常结果
        return "订单 " + orderId + "：未找到（演示库仅收录 ORD-1024 与 ORD-2048）";
    }

    // 统计客户近 N 天订单总额：入参两个，覆盖"多参数工具"的 inputSchema 形态
    @Tool(name = "order_sum_recent",
            description = "统计某客户近 N 天的订单总金额与订单数（只读查询）")
    public String sumRecent(
            @ToolParam(description = "客户 ID，形如 C-9001") String customerId,
            @ToolParam(description = "统计天数，取值 1-90") int days) {
        // 演示库固定值：总额与单数不随调用变化——tools/call 报文逐字可对照
        return "客户 " + customerId + " 近 " + days + " 天订单总额：¥1580.50，共 3 单";
    }
}
```

**场景一：企业工具中台上线——curl 三连验收，报文逐字可对照**

- **业务现场**：订单团队刚把订单查询工具挂上公司工具中台，上线验收人要证据："依赖装配、Schema 生成、工具执行，三件事各自验过了吗？"
- **痛点**：MCP Server 的消费方是 LLM 宿主——没有 §3.4 的验证三招，每次验收都得起一个真 Agent，反馈链路又长又抖。
- **落点**：§3.4 招二的 curl 三连（initialize → tools/list → tools/call）。MCP 报文完全确定：请求是写在 curl 里的 JSON-RPC，响应由框架按规范产出——验收证据可以逐字归档。
- **设计要点**：第 2 连盯三处——工具名（域前缀即命名空间）、`description`（模型决策调用与否的唯一依据，§4.2 Schema 质量卡口管的就是它）、`inputSchema.required`（框架从 `@ToolParam` 自动生成）；第 3 连盯 `isError:false` 与 `text`——String 返回值被 Jackson 序列化成带引号 JSON 字符串（§3.4 招二细节③的现场复现）。

✅ **立即验证**：先起工程（IDE 跑 `ApplicationTest51` 的 main，或 `mvn spring-boot:run`），看到日志 `Netty started on port 8084` 再开打。第 1 连握手——`-D -` 打响应头，`grep` 留下确定性三行（`Mcp-Session-Id` 每次启动重新生成，照抄时以实际值为准）：

```bash
# 第 1 连：initialize 握手
curl -s -D - -o /dev/null -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.1"}}}' \
  | grep -iE "^HTTP|^Mcp-Session-Id|^Content-Type"
```

预期输出原文（实测）：

```text
HTTP/1.1 200 OK
Content-Type: application/json
Mcp-Session-Id: 60435b30-f548-4ac9-b0ef-21e171445a69
```

第 2 连看清单（`SID` 从第 1 连复制）——同一端点 `initialize` 回 JSON、`tools/list` 回 SSE 帧（§3.4 招二细节①），照读 `data:` 行：

```bash
SID=粘贴第 1 连的会话 ID
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

预期输出原文（实测，SSE 帧全文）：

```text
event:message
data:{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"order_query_detail","description":"根据订单号查询订单详情，返回金额、状态与物流单号（只读查询）","inputSchema":{"additionalProperties":false,"type":"object","properties":{"orderId":{"type":"string","description":"订单号，格式 ORD-数字，演示库收录 ORD-1024 与 ORD-2048"}},"required":["orderId"]}},{"name":"order_query_detail_v2","description":"v2：查订单详情，在 v1（金额/状态/物流单号）之上追加预计送达时间与物流轨迹条数（只读查询）","inputSchema":{"additionalProperties":false,"type":"object","properties":{"orderId":{"type":"string","description":"订单号，格式 ORD-数字，演示库收录 ORD-1024 与 ORD-2048"}},"required":["orderId"]}},{"name":"order_sum_recent","description":"统计某客户近 N 天的订单总金额与订单数（只读查询）","inputSchema":{"additionalProperties":false,"type":"object","properties":{"customerId":{"type":"string","description":"客户 ID，形如 C-9001"},"days":{"type":"integer","description":"统计天数，取值 1-90"}},"required":["customerId","days"]}}]}}
```

（v2 工具来自场景二的类——骨架四件建齐后再跑，清单就是上面这样；只建场景一的 `OrderQueryTools` 时清单少 `order_query_detail_v2` 一项，骨架再含场景四的 `ProtocolSurfaceTools` 时清单多 `ops_clean_cache` 一项——见场景四第 1 验证。）这份 `data:` 行就是"Schema 框架生成"的验收证据：`description` 原样进清单、参数类型 `string/integer` 自动推断、`required` 按 `@ToolParam` 默认必填生成、`additionalProperties:false` 兜底。第 3 连实际执行一次：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"order_query_detail","arguments":{"orderId":"ORD-1024"}}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"\"订单 ORD-1024：金额 ¥299.00，状态 已发货，物流 SF1024000001\""}],"isError":false}}
```

三连全绿 = 依赖装配、Schema 生成、执行链三件事全部实证通过（§3.4 的验证完成判据）——验收证据可直接归档。失败按招三的表对号入座：工具不在清单 = Provider Bean 没接上，回 §2.1 装配链"源头 Bean → 聚合装配类 → Transport"逐层查。

**场景二：命名空间与版本化治理——tools/list 里的治理结果**

- **业务现场**：订单工具要升级——返回值新增"预计送达时间与物流轨迹条数"，但老客户端（客服 Agent）还在按 v1 的返回文案解析，直接覆盖旧名就是静默砸调用方。
- **痛点**：裸工具名没有版本语义，升级只有"不动"和"覆盖"两个选项，灰度期两版并存没有协议面表达。
- **落点**：§4.1 的工具级版本化——破坏性变更不覆盖旧名，v2 用新名并行暴露，客户端按名迁移；旧名下线走 §2.5 的 `removeTool` + `notifyToolsListChanged` 广播。域前缀 `order_` 同时是命名空间（§4.1 的 `域_能力_动作`）。
- **设计要点**：治理结果在协议面直接可见——重打 `tools/list` 抽工具名，v1 与 v2 同清单并行；对同一单号各调一版，返回文本的差异就是版本演化的报文证据。

场景二的工具类全文（新文件，照抄即用；建好后重启工程，沿用场景一的会话）：

```java
// test/test51/tools/OrderQueryV2Tools.java —— 场景二工具：v2 并行暴露（§4.1 的工具级版本化）
package test.test51.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 订单查询的 v2 版本：在 v1 之上追加预计送达时间与物流轨迹条数。
 * §4.1 的版本化纪律：破坏性变更不覆盖旧名——新名 order_query_detail_v2 与旧名
 * order_query_detail 并行暴露，客户端按名迁移；旧名下线走 §2.5 的 removeTool + 广播。
 */
@Component
public class OrderQueryV2Tools {

    // v2 与 v1 是两个独立工具：同一份清单里并行可见（本场景的 tools/list 抽名验证）
    @Tool(name = "order_query_detail_v2",
            description = "v2：查订单详情，在 v1（金额/状态/物流单号）之上追加预计送达时间与物流轨迹条数（只读查询）")
    public String queryDetailV2(
            @ToolParam(description = "订单号，格式 ORD-数字，演示库收录 ORD-1024 与 ORD-2048") String orderId) {
        if ("ORD-1024".equals(orderId)) {
            return "订单 ORD-1024：金额 ¥299.00，状态 已发货，物流 SF1024000001，预计 11-12 送达，轨迹 4 条";
        }
        if ("ORD-2048".equals(orderId)) {
            return "订单 ORD-2048：金额 ¥128.00，状态 已签收，物流 SF2048000002，预计 已送达，轨迹 6 条";
        }
        // 与 v1 同一套兜底文案——版本演化只改增强字段，错误语义两版一致
        return "订单 " + orderId + "：未找到（演示库仅收录 ORD-1024 与 ORD-2048）";
    }
}
```

✅ **立即验证**——重发 `tools/list`，只抽工具名（`grep -o` 提取全部 `"name":"..."`；`inputSchema` 里没有 name 键值对，抽出来的恰好就是工具清单）：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":5,"method":"tools/list"}' \
  | grep -o '"name":"[^"]*"'
```

预期输出原文（实测；骨架含场景四的 `ProtocolSurfaceTools` 时会多一行 `"name":"ops_clean_cache"`——四类全建时的完整清单见场景四第 1 验证）：

```text
"name":"order_query_detail"
"name":"order_query_detail_v2"
"name":"order_sum_recent"
```

v1 与 v2 出现在同一份清单里——这就是"按名迁移"的协议面形态。再对同一单号调 v2，和场景一第 3 连的 v1 报文对照：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"order_query_detail_v2","arguments":{"orderId":"ORD-1024"}}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":6,"result":{"content":[{"type":"text","text":"\"订单 ORD-1024：金额 ¥299.00，状态 已发货，物流 SF1024000001，预计 11-12 送达，轨迹 4 条\""}],"isError":false}}
```

同一单号，v2 的 `text` 比 v1 多出"预计 11-12 送达，轨迹 4 条"——增量字段通过新工具名表达，老客户端继续调 v1 拿旧形态，零破坏。迁移完成后的旧名下线与全员广播，机制在 §2.5。命名不规范的工具在 §4.2 的准入第一卡口就该被拦下——`域_能力_动作` 正则校验不过，根本轮不到进清单。

**场景三：准入与错误语义——两种错误，两种报文**

- **业务现场**：验收人继续追问："调用方传错了怎么办？"——工具名写错、参数漏传，报文长什么样、客户端该按什么语义处理？
- **痛点**：两类失败在协议上是**两层**的，混为一谈客户端就不知道该"换工具"还是"改参数"；更危险的是把 schema 校验失败当协议错误处理，重试逻辑会写错方向。
- **落点**：§3.4 招三的负路径实证口径——**协议级 error 只归 method/tool 不存在**（method 不存在 `-32601`、tool 不存在 `-32602`），走 JSON-RPC `error` 对象；**入参 schema 校验失败走工具级错误**（`result.isError:true`），不是协议 error。校验这层是服务端内建默认（§3.3 的 `validateToolInputs`），不用写一行校验代码。
- **设计要点**：三发负路径请求全部打在场景一的工具清单上——错误报文与正常报文同帧对比，两层语义一目了然。

✅ **立即验证**（沿用场景一会话）——第 1 发：调一个协议方法面里不存在的 `tools/history`：

```bash
# 第 1 发：method 不存在 → 协议级 error。-m 5 限时：这类报文送达后 SSE 流不关，
# curl 会挂到超时才退（退出码 28）——与 §3.4 招三对 GET /mcp 的处理同源：手测加限时，报文照读 data: 行
curl -s -m 5 -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":9,"method":"tools/history","params":{}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":9,"error":{"code":-32601,"message":"Method not found: tools/history"}}
```

第 2 发：调一个清单里不存在的工具名：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"order_delete_order","arguments":{"orderId":"ORD-1024"}}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":10,"error":{"code":-32602,"message":"Unknown tool: invalid_tool_name","data":"Tool not found: order_delete_order"}}
```

一个实测细节值得记住：`error.message` 里的 `invalid_tool_name` 是 SDK 消息模板的占位残留，**真正的工具名在 `data` 字段**（`Tool not found: order_delete_order`）——写客户端错误解析时按 `data` 取，别信 message。第 3 发：调真实工具但漏传必填参数 `days`：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"order_sum_recent","arguments":{"customerId":"C-9001"}}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":11,"result":{"content":[{"type":"text","text":"Tool (order_sum_recent) input validation failed: Validation failed: JSON schema validation errors: [: 未找到所需属性“days”]"}],"isError":true}}
```

三发对比就是准入与错误语义的完整地图：

| 发 | 请求 | 报文形态 | 语义层 | 客户端正确动作 |
|---|---|---|---|---|
| 1 | `tools/history`（method 不存在） | `error.code = -32601` | 协议级 | 方法面没这个方法——查协议版本与能力声明 |
| 2 | `tools/call` 工具名不存在 | `error.code = -32602` | 协议级 | 清单没这个名字——刷新 `tools/list` 或改名重试 |
| 3 | `order_sum_recent` 漏 `days` | `result.isError = true` | 工具级 | 按缺失属性修参数重试——方法与工具都没错 |

同一套判据往上游再接一层：这三发是"调用方传错"的**运行时**形态；§4.2 的准入三卡口管的是"工具上线**前**"的形态——命名规范校验（场景二的 `order_` 前缀）、Schema 质量校验（场景一第 2 连盯的 `required`/`description`）、安全审查。上线前卡一层、运行时兜一层，工具治理才算闭环。

**场景四：三能力原语注解实践——一个类把 Tools/Prompts/Resources 补齐**

- **业务现场**：运维团队要把"清缓存"挂上工具中台，但**只给外部网关用**——不能让任何进程内 Agent 的工具循环看到它；售前团队要一份标准化的"订单分析"开场模板，客户宿主自己拉取；对接方要按 URI 读一份服务配置快照。
- **痛点**：三件事是三种控制权（模型决策调 / 用户主动选 / 应用按需读），全塞进 `@Tool` 一种注解，既暴露过度（运维工具进了进程内工具池）又语义混乱（模板和资源根本不是给模型"调"的）。
- **落点**：§2.3 的 `@McpTool`（协议面专用隔离）、§2.5 属性表的 `@McpPrompt`/`@McpArg`（模板 + 模板参数）与 `@McpResource`（URI 寻址资源）——三注解各写一个方法。验证出口从 `tools/list` 扩成五连：`prompts/list` → `prompts/get` → `resources/list` → `resources/read`，外加 `tools/list` 抽名确认 `@McpTool` 混编进同一份工具清单。
- **设计要点**：本工程 `type: ASYNC`——注解扫描器对**阻塞返回类型的方法静默不注册**（Async 系 provider 的统一谓词 `filterNonReactiveReturnTypeMethod`，源码实证），所以三个方法全部返回 `Mono`；String 返回值的包装规则由框架代劳——Prompt 里转 `role=assistant` 的消息、Resource 里转 `text/plain` 内容（下方报文可见）。

场景四的工具类全文（新文件，照抄即用；**不用**改 `McpExposureConfig`——`@McpTool` 走注解扫描器独立注册，这就是暴露面隔离的装配形态）：

```java
// test/test51/tools/ProtocolSurfaceTools.java —— 场景四工具：三能力原语注解各一（§2.3/§2.5 属性表现场版）
package test.test51.tools;

import org.springframework.ai.mcp.annotation.McpArg;
import org.springframework.ai.mcp.annotation.McpPrompt;
import org.springframework.ai.mcp.annotation.McpResource;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 三能力原语的注解形态各一：@McpTool（Tools）/ @McpPrompt（Prompts）/ @McpResource（Resources）。
 * 本工程 type=ASYNC——注解扫描器按 filterNonReactiveReturnTypeMethod 过滤阻塞返回类型
 * （源码实证）：三个方法必须返回 Mono，写成 String 会静默不注册（负路径见下方对照实验）。
 */
@Component
public class ProtocolSurfaceTools {

    // Tools 原语：模型决策调用。仅协议面——不在 MethodToolCallbackProvider 的收拢范围，进程内工具池看不到它
    @McpTool(name = "ops_clean_cache", description = "清理服务器缓存（运维工具，仅协议面暴露）")
    public Mono<String> cleanCache() {
        return Mono.just("缓存已清理（演示）：命中 0 键，耗时 12ms");
    }

    // Prompts 原语：用户主动选模板（不是模型挑）——@McpArg 声明模板参数（默认可省，与工具参数默认必填相反）
    @McpPrompt(name = "order-analysis", description = "生成订单数据分析的开场提示词模板")
    public Mono<String> orderAnalysis(
            @McpArg(name = "customerId", description = "客户 ID，形如 C-9001", required = true) String customerId) {
        return Mono.just("请分析客户 " + customerId + " 近 30 天的订单数据，输出消费趋势与异常订单清单。");
    }

    // Resources 原语：应用控制读取——客户端按 URI 拉内容，模型不决策
    @McpResource(name = "demo-config", uri = "file://configs/demo.yaml",
            description = "演示服务的静态配置样例", mimeType = "text/plain")
    public Mono<String> demoConfig() {
        return Mono.just("order:\n  demo-mode: true\n  max-retry: 3");
    }
}
```

✅ **立即验证**：重启工程（新增类生效），沿用场景一的握手会话。第 1 验证——`tools/list` 抽名，`@McpTool` 的工具与 `@Tool` 的工具混在**同一份清单**里（协议面对消费者只有一份清单，暴露面隔离发生在"进程内工具池"那侧，不在协议面）：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":20,"method":"tools/list"}' \
  | grep -o '"name":"[^"]*"'
```

预期输出原文（实测）：

```text
"name":"order_query_detail"
"name":"order_query_detail_v2"
"name":"order_sum_recent"
"name":"ops_clean_cache"
```

第 2 验证——`prompts/list` 看模板清单：`@McpArg` 生成了 `arguments` 数组（`required:true` 来自注解属性，与工具参数默认必填同向——但模板参数默认值是 false，§2.5 属性表）：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":21,"method":"prompts/list"}'
```

预期输出原文（实测，SSE 帧全文）：

```text
event:message
data:{"jsonrpc":"2.0","id":21,"result":{"prompts":[{"name":"order-analysis","title":"","description":"生成订单数据分析的开场提示词模板","arguments":[{"name":"customerId","description":"客户 ID，形如 C-9001","required":true}]}]}}
```

第 3 验证——`prompts/get` 取一次模板渲染：方法返回的 `Mono<String>` 被框架包装成 **`role:assistant`** 的消息（String 返回值默认按 assistant 角色包装，要 user 角色就返回 `PromptMessage` 自己指定）：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":22,"method":"prompts/get","params":{"name":"order-analysis","arguments":{"customerId":"C-9001"}}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":22,"result":{"messages":[{"role":"assistant","content":{"type":"text","text":"请分析客户 C-9001 近 30 天的订单数据，输出消费趋势与异常订单清单。"}}]}}
```

第 4 验证——`resources/list` 与 `resources/read`：静态 URI 资源进清单，读取结果包装成 `TextResourceContents`（`uri`/`mimeType`/`text` 三字段，`\n` 原样转义——String 返回值按 `mimeType` 注解属性包装）：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":23,"method":"resources/list"}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":23,"result":{"resources":[{"uri":"file://configs/demo.yaml","name":"demo-config","description":"演示服务的静态配置样例","mimeType":"text/plain"}]}}
```

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":24,"method":"resources/read","params":{"uri":"file://configs/demo.yaml"}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":24,"result":{"contents":[{"uri":"file://configs/demo.yaml","mimeType":"text/plain","text":"order:\n  demo-mode: true\n  max-retry: 3"}]}}
```

第 5 验证——`tools/call` 实际执行一次 `@McpTool` 工具，报文形态与 `@Tool` 工具完全一致（协议面无差别）：

```bash
curl -s -X POST http://localhost:8084/mcp \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":25,"method":"tools/call","params":{"name":"ops_clean_cache","arguments":{}}}'
```

预期输出原文（实测）：

```text
event:message
data:{"jsonrpc":"2.0","id":25,"result":{"content":[{"type":"text","text":"缓存已清理（演示）：命中 0 键，耗时 12ms"}],"isError":false}}
```

**对照实验：把 `cleanCache` 的返回类型改回 `String`，重启**——工具**静默消失**，`tools/list` 少 `ops_clean_cache` 一项，唯一线索是启动日志一行 WARN（bean 哈希每次启动不同，以实际为准）：

```text
WARN ... o.s.a.m.a.p.tool.AsyncMcpToolProvider   : No tool methods found in the provided tool objects: [test.test51.tools.ProtocolSurfaceTools@60c98f25]
```

`@McpPrompt`/`@McpResource` 同理（Async 系 provider 共用同一个过滤谓词）——这就是 §2.3 过滤矩阵"**只记一行 warning、静默不注册**"的现场版。SYNC/ASYNC 的返回类型要求汇总（三个 provider 源码同构）：

| 服务端 type | 注解方法必须返回 | 阻塞返回的下场 |
|---|---|---|
| `SYNC` | 阻塞类型（`String`/record/`PromptMessage`…） | `Mono/Flux` 返回被过滤，静默不注册 |
| `ASYNC` | `Mono<...>` / `Flux<...>` | 阻塞返回被过滤，静默不注册（本场景实测） |

另有一个无害的 WARN 别慌：`AsyncMcpResourceProvider : No resource methods found ...`——资源收集分**静态 URI**与 **URI 模板**（`file://configs/{id}` 式）两个分支，本工程只写了静态资源，模板分支为空就打这行提示；要用模板资源时再补（§2.3 属性表的 `uri()` 支持模板形态）。

五连全绿 = 三原语的注解形态、控制权分工（模型调/用户选/应用读）、ASYNC 返回类型纪律全部实证通过。

❓ **一问自查**：

1. 场景一第 2 连清单里的 `inputSchema.required` 是谁生成的？（框架——`@ToolParam` 的描述进 `properties`、必填性进 `required`，你写工具时没写一行 Schema 代码；§3.4 招二第 2 连验证的就是这条生成链。）
2. 场景三第 2 发的报文里，工具名应该从哪个字段取？（`data` 字段——`error.message` 里的 `invalid_tool_name` 是 SDK 消息模板的占位残留，实测原文见上文。）
3. 第 3 发的响应为什么是 `result` 开头而不是 `error`？（schema 校验失败走工具级错误 `isError:true`——协议级 error 只归 method/tool 不存在；客户端按"修参数重试"处理，而不是"查协议"。）
4. 场景四的三个注解方法为什么都返回 `Mono`？（本工程 `type: ASYNC`——Async 系注解 provider 统一过滤阻塞返回类型，写成 `String` 静默不注册，只剩一行 WARN（对照实验实测）；`type: SYNC` 的工程则反过来必须阻塞返回。）
5. `@McpTool` 工具与 `@Tool` 工具在协议面有区别吗？（`tools/list`/`tools/call` 报文完全一致——隔离发生在**进程内工具池**那侧：`@McpTool` 不进 `MethodToolCallbackProvider` 的收拢范围，进程内 Agent 的工具循环看不到它；这正是"运维工具只给网关用"的装配形态。）

## 7. 适用场景与不适用场景

**适用场景**：

- 企业要把内部业务能力（订单/风控/工单/检索）以标准协议暴露给多个、异构的 Agent 客户端消费；
- 需要工具生态的**跨团队/跨公司复用**——消费方不与你共享代码库或技术栈；
- 工具需要**独立的生命周期**：独立发布、独立扩容、独立治理，不与 Agent 进程绑死；
- 要建设统一工具中台/网关，对工具做准入、审计、限流、计费的集中管控；
- 同一套 `@Tool` 实现既要进程内给自家 ChatClient 用，又要协议化对外（路径 A 的复用红利）。

**不适用场景**：

- 单体小应用、工具只有自己一个 Agent 用：直接 `@Tool` 进程内调用即可，MCP 服务端是纯开销（进程间序列化 + 运维成本），参考教程 01 §6 的对比表决策；
- 工具强绑定单次请求上下文（如依赖 WebFlux 请求级 Reactor Context 的临时状态）：MCP 调用来自独立会话，请求级上下文不存在，需要改造为显式参数或会话级状态；
- 超低延迟要求（微秒级进程内调用）：JSON-RPC + HTTP 的协议开销不可忽略；
- 期望"服务端自带观测就绪"：如 §4.4 实证，mcp-core 2.0.0 无内建埋点，观测体系要自建——没有可观测团队配合的项目先掂量这条成本。


## 8. 总结

本文把 [教程 05-SpringAI核心机制/10-MCP协议] 的服务端侧补成全景，核心结论按"实证—开发—传输—治理—网关"五层收拢：

1. **实证基线**：服务端 starter 本地真实存在（`spring-ai-starter-mcp-server` 走 STDIO、`spring-ai-starter-mcp-server-webflux` 走 HTTP 且自带 `@McpTool` 注解支持）；Servlet 栈另有 `server-webmvc` starter（2026-11-04 双实证真实存在，选型对照见 §3.5）；`@McpTool/@McpToolParam` 属性、`McpSyncServer` 方法面、全部服务端配置键均经 javap/元数据实证；mcp-core 2.0.0 无内建观测埋点。
2. **开发三条路 + 裸 SDK**：`@Tool` + `ToolCallbackProvider`（自动聚合，一套实现进程内+协议双消费，SDK 层防工具回环）；`@McpTool` 注解（协议面专用，天然与进程内工具池隔离）；编程式 Specification Bean 与 `addTool/removeTool/notifyToolsListChanged` 动态治理；第四条裸 SDK 命令式构建（`McpServer.sync(transport)` 一路 `build()`，stdio/嵌入式/单测场景）。三原语之外另有第四能力 Completions（补全建议，只能建时注册）与两个服务端反向入口（Exchange 的 `createMessage`/`createElicitation`——客户端不配处理器即拒）。
3. **传输选型**：本地进程 STDIO、远程生产 Streamable HTTP（单 `/mcp` 端点）、SSE 兼容存量、STATELESS 无状态水平扩容；WebFlux 栈铁律 `type: ASYNC`。验证闭环内建——本地验证三招（stdio 管道 / curl 三连 / 负路径速查）不起 LLM 也能验通；部署三问按形态对号：会话形态走 `Mcp-Session-Id` 亲和、STATELESS 走轮询，保活与 LB idle timeout 三方协同，WebMvc(Servlet)+SYNC 与 WebFlux+ASYNC 按工具的天然 IO 形态选栈。
4. **治理四件套**：命名空间与三层版本化；准入（命名/Schema/安全三级卡口 + 注册清单）；鉴权（transport 层 WebFilter + Bearer + Reactor Context，规范依据 OAuth 2.1）；观测（无内建埋点 → WebFilter 链自建 span/指标，内容级审计分离落库）。
5. **网关化**：聚合/裁剪/审计/限流的统一接入面，裁剪前移到清单层收缩攻击面；工程演进全量落地在 [项目 03-MCP工具网关/00-需求分析与架构设计.md]。

下一步学习建议：动手按 §2 跑通一个 ASYNC + streamable 的最小 Server，再读 [项目 03-MCP工具网关/01-最小Demo搭建.md] 对照工程化差距；想深入鉴权体系读 [教程 12-Agent安全深度/05-Agent机器身份与OAuth]，想深入观测对齐读 [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]；客户端侧的对接全景（装配/生命周期/白名单/变更事件/自愈）读 [教程 05-SpringAI核心机制/10-MCP协议 §2.4、§5]，与本文合起来构成 MCP 的完整闭环（10 篇 §9.2 有全链路闭环地图）。

### 合上书自测

不看正文，试着回答（前三问直接出自 §2.3 规格表）：

1. `@McpTool` 有哪 6 个属性？`generateOutputSchema` 默认开还是关？它配合 §4.1 的哪个配置键做结构化输出？
2. `destructiveHint` 不显式声明时按什么处理？这个保守默认为什么是刻意的——漏报和误报各自的代价是什么？
3. `@McpArg` 的 `required()` 默认值与 `@McpToolParam` 相同吗？`@McpResource` 的 `mimeType()` 默认值是什么？
4. `SyncToolSpecification` 和 `SyncResourceSpecification` 的构建方式有什么差异？哪种有 Builder、哪种只能双参构造器？
5. mcp-core 2.0.0 自带服务端观测埋点吗？自建观测的三个挂点分别是什么、内容级审计为什么不进 span？
6. `type: SYNC` 的 Server 跑在 WebFlux 应用里会发生什么？两个服务端 starter 各自带不带 web 容器？
7. 裸 SDK 场景 `McpServer.sync(transport)` 返回什么类型？stdio Server 怎么保证 stdout 只剩协议报文（实测配方三件套）？
8. 多实例部署时负载均衡策略按什么判据选？客户端 DELETE 之后能假设服务端已释放会话吗——实测依据是什么？
