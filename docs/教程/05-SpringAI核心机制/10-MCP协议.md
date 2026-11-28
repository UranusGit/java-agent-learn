# MCP 协议
> **定位**：讲透 Model Context Protocol（MCP）——它是什么、为什么出现、架构如何设计、2025-06 规范的传输与会话授权更新（Streamable HTTP / Mcp-Session-Id / OAuth 2.1）、Spring AI 2.0 如何支持 MCP 客户端和服务端（真实坐标与真实类型）、MCP 与传统 Tool Calling 的本质区别、协议工程细节（含报文与握手的字段级规格、连接健康管理、企业级客户端对接的装配全景/生命周期/白名单/变更事件实证）与安全落地。读完这篇，你能用 MCP 协议构建标准化的工具生态。
>
> **怎么读这篇**：全篇沿一条动手主线走——四个 demo 层层加深（第一次连接 → LLM 真的调用远程工具 → 自己当 MCP Server → 企业级多 Server 对接），每个 demo 先动手做、看到现象，再把现象背后的协议与框架知识讲透。没有环境跟跑也没关系：每个 demo 的"预期现象"都有实测依据，读现象、学知识同样成立。
>
> **读者画像**：已经掌握 Tool Calling，需要理解或构建跨平台工具协议的开发者。
>
> **前置阅读**：[03-工具调用](../00-Agent基础与核心/03-工具调用.md)。
>
> **API 真实性基准**：本文所有客户端/服务端代码与 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 对齐——MCP 客户端类型是 MCP SDK 的 `McpSyncClient`（包 `io.modelcontextprotocol.client`，MCP SDK 2.0，javap 实证；**不存在** `io.modelcontextprotocol.sdk.client` 这一层包），**不存在** `org.springframework.ai.mcp.McpClient` 这个类；`@Tool` 暴露为 MCP 工具**必须显式声明 `ToolCallbackProvider` Bean**，没有自动注册。


## 1. 学这篇之前：我们要搭什么、MCP 是什么

### 1.1 从一个需求开始：工具的第二种给法

上一篇工具调用里，你已经会用 `@Tool` 给聊天机器人挂工具——写一个 Java 方法、加个注解，机器人就能调它。这条路的前提是：**工具代码和机器人代码在同一个工程里**。

现在换个需求：公司已经有一套现成的文件服务、一套工单系统，隔壁团队还有一个 GitHub 机器人。三拨人都想让"自己的 AI 应用"用上这批能力，但框架不同、语言不同。用 `@Tool` 怎么做？——把工具代码复制三份、用三种框架各写一遍？这就是上一代工具接入的真实痛苦：**每个 LLM 平台都有自己的工具接入方式，每个工具有自己的 API 格式，开发者被迫为不同平台写不同的适配代码**。

MCP（Model Context Protocol，模型上下文协议）就是为这个痛苦而生：Anthropic 于 2024 年 11 月开源的**标准化协议**，一句话概括它的价值——**像 USB-C 统一了接口一样，MCP 统一了 LLM 与外部工具/数据源的连接方式**。

### 1.2 MCP 是什么：N×M 的组合爆炸，压成 N+M

先看没有 MCP 的世界——每个 LLM 与每个工具之间都要单独适配：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    L1["LLM A（OpenAI）"] -->|"专有格式"| T1["工具 1"]
    L1 -->|"另一套专有格式"| T2["工具 2"]
    L2["LLM B（Anthropic）"] -->|"又一套格式"| T1
    L2 -->|"再一套"| T2
    L3["LLM C（DeepSeek）"] -->|"第四套格式"| T1
    L3 -->|"第五套"| T2
    style L1 fill:#ffcdd2
    style L2 fill:#ffcdd2
    style L3 fill:#ffcdd2
```

图上读出的结论：N 个 LLM × M 个工具 = **N×M 个适配器**——每接入一个新工具要改 N 处，每换一个 LLM 要改 M 处，组合爆炸。

再看有 MCP 的世界——协议层把 N×M 压成 N+M：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    LL1["LLM A"] --> MCP["MCP 协议<br/>（统一标准）"]
    LL2["LLM B"] --> MCP
    LL3["LLM C"] --> MCP
    MCP --> TT1["工具 1<br/>（MCP Server）"]
    MCP --> TT2["工具 2<br/>（MCP Server）"]
    MCP --> TT3["工具 3<br/>（MCP Server）"]
    style MCP fill:#c8e6c9
    style TT1 fill:#e8f5e9
    style TT2 fill:#e8f5e9
    style TT3 fill:#e8f5e9
```

每个 LLM 只实现一次 MCP Client、每个工具只实现一次 MCP Server——**N + M 个适配器**，新增任何一侧都不碰另一侧。这就是"AI 应用的 USB-C"这个比喻的数学含义。

它解决的核心痛点，逐条对照：

| 痛点 | 没有 MCP | 有 MCP |
|------|---------|--------|
| **工具复用** | 为 GPT 写的 Function Calling 代码，换到 Claude 要重写 | 写一个 MCP Server，所有支持 MCP 的 LLM 都能用 |
| **工具发现** | 每次都要手动注册工具定义 | MCP Server 自描述能力，客户端自动发现可用工具 |
| **生态隔离** | OpenAI Plugins、Anthropic Tools、Gemini Functions 各搞各的 | 统一协议，工具生态跨平台共享 |
| **安全边界** | 工具直接嵌入 LLM 进程，安全边界模糊 | MCP Server 是独立进程，天然进程级隔离 |

**MCP 不是什么**（边界先行，免得后面每节都在纠正预期）：MCP **不是**一个 LLM 调用框架——它不关心你用哪个模型、怎么管理 Prompt、怎么处理流式输出。MCP 只关心一件事：**LLM 客户端如何以标准化的方式发现和调用外部能力**。MCP 也不替代 Spring AI 的 `@Tool` 注解——`@Tool` 是进程内的工具调用，MCP 是跨进程的工具协议。两者是互补关系，不是替代关系（什么时候用哪个，Demo 3 的 §4.5 给决策树）。

### 1.3 本篇的 demo 旅程：四个 demo 层层加深

知识跟着动手走。全篇四个 demo，每个只做一件事，做完顺手收下它背后的知识：

| Demo | 做什么 | 你会看到什么 | 带出的知识 |
|------|--------|-------------|-----------|
| **Demo 1（§2）** | 写几行配置，把 Spring 应用连上一个 MCP Server | 应用启动、自动握手；停掉 Server 再启动，行为完全不同 | 依赖与配置键、initialize 握手、JSON-RPC 报文、版本协商、会话头、失败语义 |
| **Demo 2（§3）** | 把 MCP 工具接进 ChatClient，问一句"帮我读文件" | LLM 真的调用了远程 Server 的工具并拿到结果 | `ToolCallbackProvider`、调用全链路、Client 方法面、Resources/Prompts、反向能力 |
| **Demo 3（§4）** | 把自己的工单系统暴露为 MCP Server | 任何 MCP 客户端都能发现并调用你的工单工具 | 服务端依赖与配置、`@Tool` 显式注册铁律、错误两层语义、@Tool vs MCP 选型 |
| **Demo 4（§5）** | 企业场景：对接多个 Server、管权限、盯健康 | 白名单生效、工具清单自动刷新、断线自愈 | Bean 全景、`McpToolFilter`、工具名冲突、变更事件链、凭证定制、连接健康 |

§6 起是"把 demo 推向生产"（慢调用的超时/取消/进度、协议版本演进），§7 是安全落地，§8 是企业级应用场景，§9 收官总结。

### 1.4 我们要搭的系统：三个角色

MCP 协议定义了三个核心角色，构成一个清晰的分层架构。一张图看全三层——从上往下读，正是"接入一种能力"的完整链路：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    HOST["MCP Host（宿主应用）<br/>例如：IDE、AI Agent 应用<br/>持有 LLM，管理多个 MCP Client"]
    HOST --> C1["MCP Client A<br/>连接文件系统 Server"]
    HOST --> C2["MCP Client B<br/>连接数据库 Server"]
    HOST --> C3["MCP Client C<br/>连接 GitHub Server"]
    C1 -->|"stdio / Streamable HTTP<br/>JSON-RPC 2.0"| S1["MCP Server: 文件系统<br/>暴露 read_file / write_file"]
    C2 -->|"同协议"| S2["MCP Server: 数据库<br/>暴露 query / execute"]
    C3 -->|"同协议"| S3["MCP Server: GitHub<br/>暴露 create_issue / merge_pr"]
```

**逐层读这张图**：

- **Host 管"集成多少能力"**：宿主应用持有 LLM、决定何时调用哪个工具；图里同时集成了文件、数据库、GitHub 三种能力，对应三条 Client 连接。
- **Client 管"连接"**：一个 Client 只配一个 Server（1:1），管协议消息的序列化与收发；Host 想多接一种能力，就多开一个 Client，已有连接一概不动。
- **Server 管"暴露"**：能力放在独立进程里对外暴露，传输走 stdio 或 Streamable HTTP，消息格式统一是 JSON-RPC 2.0。

三层各管一件事：加一种能力，只是多开一条 Client 连接。

落到本篇 demo 里，三个角色各有其人——对照着记：

| 角色 | 协议里的定义 | Demo 里是谁 |
|------|-------------|------------|
| Host | 宿主应用，持有 LLM | 你的 Spring Boot 应用（ChatClient 所在的进程） |
| Client | 与单个 Server 保持 1:1 连接的协议客户端 | starter 自动装配的 `McpSyncClient`（Demo 2 起你直接注入它） |
| Server | 独立进程的能力提供方 | npx 拉起的官方 filesystem Server（Demo 1/2）、你自建的工单 Server（Demo 3） |

**关键设计原则**：每个 Client 只连接一个 Server（1:1 关系）。Host 可以管理多个 Client，从而同时连接多个 Server。

### 1.5 Server 的三种能力

一个 MCP Server 能对外暴露三种东西——Demo 2 会把三种都摸一遍：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph MCP能力["MCP Server 暴露的能力"]
        TOOLS["Tools（工具）<br/>可执行的函数<br/>例：read_file、query_db"]
        RESOURCES["Resources（资源）<br/>可读取的数据<br/>例：文件内容、数据库表结构"]
        PROMPTS["Prompts（提示模板）<br/>预定义的 Prompt<br/>例：code_review 模板"]
    end

    style MCP能力 fill:#e3f2fd
```

- **Tools**：有副作用的操作（写入文件、发送请求、修改数据库）。LLM 决定何时调用。
- **Resources**：只读数据源（文件内容、API 文档、数据库 Schema）。Host 决定何时提供给 LLM。
- **Prompts**：预定义的 Prompt 模板，用户可以通过 `/` 命令触发。

三种能力"谁决定何时用"各不相同——Tools 由 LLM 决定、Resources 由 Host 决定、Prompts 由用户/应用显式触发。这条分工是 Demo 2 §3.6 手动消费代码的根。

### 1.6 Client 和 Server 之间：JSON-RPC 与两种传输

角色之间说什么话？MCP 使用 **JSON-RPC 2.0** 作为消息格式（报文字段长什么样、握手怎么走，Demo 1 §2.3 拿真实握手逐字段讲）。消息怎么送到对端？传输方式随规范版本演进：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 传输方式["MCP 传输方式（2025-06-18 规范）"]
        STDIO["stdio（标准输入输出）<br/>本地子进程，稳定"]
        HTTP2["Streamable HTTP<br/>现行标准（2025-03 引入）<br/>单端点 POST + 可选流式响应<br/>远程 Server 的生产选择"]
        LEGACY["HTTP + SSE（旧稿）<br/>双端点 GET/SSE + POST<br/>已被 Streamable HTTP 取代"]
    end

    LEGACY -.->|"2025-03 规范起废弃<br/>旧教程/旧示例常停留于此"| HTTP2

    style 传输方式 fill:#e3f2fd
    style LEGACY fill:#ffcdd2
    style HTTP2 fill:#c8e6c9
```

**stdio 模式**的交互流程（Client 与 Server 同机，Server 是 Client 拉起的子进程，"线"就是标准输入输出）：

```mermaid
sequenceDiagram
    participant H as Host / Client
    participant S as MCP Server（子进程）

    H->>S: 启动 Server 进程
    H->>S: initialize 请求（JSON-RPC）
    S-->>H: initialize 响应（Server 能力声明）

    H->>S: tools/list 请求
    S-->>H: 返回工具列表（名称 + Schema）

    Note over H: LLM 决定调用某个工具
    H->>S: tools/call 请求（工具名 + 参数）
    S-->>H: 工具执行结果

    H->>S: 关闭连接
    S-->>H: 进程退出
```

这张时序里的三步——`initialize` 握手、`tools/list` 清单发现、`tools/call` 调用——就是 MCP 协议全部日常。Demo 1 从握手开始逐个跑给你看。


## 2. Demo 1：第一次连接——一次握手读懂协议

### 2.1 从零建工程：空目录到可启动

Demo 1 的目标小到不能再小：**让你的 Spring 应用连上一个 MCP Server，亲眼看到"握手成功"**。不调工具、不接 LLM——先把协议的第一步跑通，因为握手是后面一切的地基。

**假设你手里就是一个空目录**。整个工程一共三个文件，先看全景，再逐个给全文——一行不省，照抄即用：

```text
mcp-client-demo/
├── pom.xml                                # 工程清单：依赖与版本全在这
└── src/main/
    ├── java/com/example/mcpdemo/
    │   └── McpDemoApplication.java        # 启动类：Spring Boot 应用的入口
    └── resources/
        └── application.yml                # 配置文件：下一节告诉 starter 连谁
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
    <artifactId>mcp-client-demo</artifactId>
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
        <!-- WebFlux 栈：提供 WebClient 与响应式容器（Streamable HTTP 传输的底层 HTTP 客户端就是 WebClient） -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- MCP 客户端 starter：自动装配 McpSyncClient 与 ToolCallbackProvider -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-mcp-client</artifactId>
        </dependency>
        <!-- Streamable HTTP 传输的 WebFlux 实现（WebClientStreamableHttpTransport 所在包）；
             不加它，autoconfigure 找不到 WebFlux 传输实现 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>mcp-spring-webflux</artifactId>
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

**② 启动类全文**（`src/main/java/com/example/mcpdemo/McpDemoApplication.java`）：

```java
package com.example.mcpdemo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class McpDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(McpDemoApplication.class, args);
    }
}
```

到这里工程已经能启动（只是还没有 MCP 连接可建，客户端 starter 配置为零时不装配任何连接）。下一步告诉 starter 连谁。

### 2.2 告诉 starter 连谁

3.1 加了依赖，现在要回答一个问题——**你要连的 MCP Server 在哪里？** 后面所有配置都由这个答案决定：

| 你的场景 | 传输方式 | 配置形态 |
|---------|---------|---------|
| 对方能给你一个 **HTTP 地址**（内部工具服务、云上 MCP 服务） | Streamable HTTP | application.yml 写个地址，完——**没有别的文件要建** |
| Server 是个**本地命令**（npm 包、自研脚本），没有服务地址 | stdio | 告诉 starter"用什么命令把子进程拉起来" |
| 两种都有 | 都配 | 互不冲突，可并存 |

先记住总原则：**Streamable HTTP 是企业应用对接 MCP 的主流形态**——Server 是独立服务，你的应用像连 REST API 一样连它，这也是本教程后文所有实战采用的方式。stdio 是"桌面 Host 拉起本地工具进程"的形态（Claude Desktop 就是这么干的），作为分支讲清楚它的两种写法。

#### 场景一（主线）：Streamable HTTP 连远程 Server

```yaml
# application.yml — 连一个远程 MCP Server，只需要一个地址
spring:
  ai:
    mcp:
      client:
        streamable-http:
          connections:
            tools-internal:                 # 连接名（自己起，作用 = 配置标识，见 §5.4）
              url: https://tools.internal/mcp
```

就这么多。starter 拿到地址后自动完成握手、工具发现、`ToolCallback` 注入（§3.2 马上验证）。要连第二个 Server，就在 `connections` 下再添一个键。

**Demo 1 实跑：连官方测试 Server**。上面的 `tools.internal` 是示意地址，真跑握手要有一个真实 Server——官方测试包 `server-everything` 最合适（自带一堆玩具工具，专为联调设计）。终端里起它，**保持运行**：

```bash
npx -y @modelcontextprotocol/server-everything streamable-http   # 起官方测试 Server，默认 3003 端口
```

> 这条命令同样是 `npx -y` 拉包执行——本节末尾的供应链警示对它同样适用；测试环境用没问题，生产照警示四条来。没有 Node 环境？把下面 yml 里的 url 换成你手头任何 MCP Server 的地址，效果相同。

于是 `src/main/resources/application.yml` **全文**（Demo 1 的完整配置文件 = 应用名 + 一条连接，其余什么都不用配）：

```yaml
spring:
  application:
    name: mcp-client-demo               # 应用名：日志与运维标识，与协议无关
  ai:
    mcp:
      client:
        streamable-http:
          connections:
            everything:                         # 连接名（自己起，作用 = 配置标识，见 §5.4）
              url: http://localhost:3003/mcp    # 官方测试 Server 地址；换成任何 MCP Server 地址，其余一行不用动
```

#### 场景二（分支）：stdio 连本地子进程

stdio 的连接信息不是地址，而是**"用什么命令把子进程拉起来"**——命令、参数、环境变量三件套。Spring AI 给两种写法：

**写法一：yaml 内联（推荐——带凭证的连接只能走这条）**

```yaml
# application.yml — 拉起一个本地文件工具子进程
spring:
  ai:
    mcp:
      client:
        stdio:
          connections:
            filesystem:                     # 连接名（自己起）
              command: npx                  # 拉起子进程的命令
              args: ["-y", "@modelcontextprotocol/server-filesystem", "/data"]
              # env: 可选，Map<String,String>，给子进程注入环境变量
```

yaml 是标准 Spring 属性源——**占位符在这里会被正常解析**：env 里写 `GITHUB_TOKEN: ${GITHUB_TOKEN}`，部署时从环境变量注入真实值，凭证不落盘明文。

**写法二：JSON 清单文件（兼容 Claude Desktop 格式）**

手里已经有一份 Claude Desktop / Claude Code 风格的 Server 清单？Spring AI 可以直接吃同一格式：

```yaml
# application.yml
spring:
  ai:
    mcp:
      client:
        stdio:
          servers-configuration: classpath:mcp-servers.json
```

`src/main/resources/mcp-servers.json`（`mcpServers` 这层只是包一层——解析器取**第一个顶层键**的 value，键名本身任意；文件里写两个顶层键只有第一个生效）：

```json
{
  "mcpServers": {
    "filesystem": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "/data"]
    }
  }
}
```

**两个字节码实证出来的硬坑**（starter 对这个文件的解析是 `JsonMapper.shared().readValue(...)` 直读流——`javap -c` 实证，全程不经过 Spring 属性绑定）：

- **占位符不解析**：在 JSON 里写 `"GITHUB_TOKEN": "${GITHUB_TOKEN}"`，子进程收到的环境变量就是**字面量** `${GITHUB_TOKEN}`——认证必失败。凭证类连接一律走写法一
- **同名连接 yaml 覆盖 JSON**：两种写法可以并用（比如 JSON 清单放一批无凭证本地工具，yaml 里放带凭证的），starter 先读 JSON 再读 yaml、合并进同一个 `Map<String, ServerParameters>`（`toServerParameters()` 字节码实证：先 putAll 文件解析结果，后逐条 put yaml `connections`），同名时 yaml 赢

> ⚠️ **供应链安全警示（上面的 npx 配置本身就是风险示范）**：`npx -y` 的语义是"**不问、直接拉取并执行**远程 npm 包"。MCP Server 一旦被投毒（包名抢注、版本劫持、维护者账号被盗），恶意代码就会以**你的应用进程权限**运行——读环境变量、外传数据、横向移动。生产环境的最低要求：①锁定版本（`npx -y pkg@1.2.3` 而非浮动 latest）；②私有镜像源 + 准入扫描；③Server 进程跑在容器/沙箱里做权限隔离；④高危 Server 走审批接入。展开见 §7.2 与 [教程 12-Agent安全深度/02-ToolPoisoning攻击]。

#### 配置键全表（备查）

日常只需要上面两个场景出现过的几个键。完整清单收在这里，**新手不必一次记住，用到哪行查哪行**（javap + configuration-metadata 实证：`spring-ai-autoconfigure-mcp-client-common-2.0.0` 的 `@ConfigurationProperties` 类）：

| 配置键 | 类型 | 默认值 | 含义 |
|--------|------|--------|------|
| `spring.ai.mcp.client.enabled` | `boolean` | `true` | 客户端自动装配总开关 |
| `spring.ai.mcp.client.name` | `String` | `spring-ai-mcp-client` | 握手时上报的客户端名（`Implementation.name`） |
| `spring.ai.mcp.client.version` | `String` | `1.0.0` | 握手时上报的客户端版本 |
| `spring.ai.mcp.client.initialized` | `boolean` | `true` | 是否自动完成 `initialize` 握手 |
| `spring.ai.mcp.client.request-timeout` | `Duration` | `20s` | 单请求超时（§6.1 的客户端级默认值） |
| `spring.ai.mcp.client.type` | 枚举 `SYNC`/`ASYNC` | `SYNC` | 组装同步/异步客户端 |
| `spring.ai.mcp.client.root-change-notification` | `boolean` | `true` | roots 变更时通知 Server |
| `spring.ai.mcp.client.toolcallback.enabled` | `boolean` | `true` | 是否把 Server 工具转成 `ToolCallback` 注入容器 |
| `spring.ai.mcp.client.stdio.servers-configuration` | `Resource` | 无 | stdio 模式的 Server 清单文件（场景二写法二的 JSON） |
| `spring.ai.mcp.client.stdio.connections.<name>.command` / `.args` / `.env` | `String` / `List<String>` / `Map` | 无 | stdio 子进程的启动命令、参数与环境变量（场景二写法一；占位符在 yaml 侧正常解析） |
| `spring.ai.mcp.client.streamable-http.connections.<name>.url` | `String`（可空） | 无 | Streamable HTTP 连接地址（场景一） |
| `spring.ai.mcp.client.streamable-http.connections.<name>.endpoint` | `String`（可空） | 无 | 连接端点覆盖（一般不设，用 Server 默认 `/mcp`） |

> 同族的 `spring.ai.mcp.client.sse.connections.<name>.{url,sse-endpoint}` 服务于已废弃的 HTTP+SSE 旧传输（§1.6），新代码不要用。

### 2.3 跑起来：你的应用在启动时说了什么

配置写完，启动应用。直觉上"配置只有一个地址，启动时应该什么都不会发生"——恰恰相反：**启动本身完成了一次完整的 MCP 握手**（默认 `initialized: true`，装配期就握手，§2.4 讲它为什么这样设计）。这次握手你虽然看不见，但排障、跟网关对线、审第三方 Server 时都必须认得它的每一个字段——现在就把它抓过来逐字段走读。

先认协议的"语法"：MCP 线上跑的是 JSON-RPC 2.0 报文，一共三类。类比先行：JSON-RPC 之于 MCP，就像 HTTP 报文之于网页——平时框架替你写，抓包排障时必须认得。类比到此为止：HTTP 是无状态的请求-响应，JSON-RPC 在其上还多一种"通知"这种发完即走的单向报文。

**三类报文，一张表认全**（JSON-RPC 2.0 字段规格）：

| 报文类型 | 必有字段 | 禁止出现的字段 | 谁发给谁 | 要不要等回应 |
|---------|---------|---------------|---------|-------------|
| **Request（请求）** | `jsonrpc`（恒为 "2.0"）、`method`、`id`；`params` 可选 | `result`、`error` | 双向（客户端↔服务端） | 要——响应按 `id` 配对 |
| **Response（响应）** | `jsonrpc`、`id`、`result` **或** `error`（二选一） | `method`、`params` | 对请求方的回程 | —— |
| **Notification（通知）** | `jsonrpc`、`method`；`params` 可选 | **`id`**（带了 id 就不是通知）、`result`、`error` | 双向 | **不要**——发完即走 |

`id` 是请求的取餐号：响应靠它配对到自己的请求，并发多个在途请求全靠它区分；通知不带 id，因为它根本不等回应。两个高频手误：给通知带了 id（对端会当请求处理，徒等一个永远不来的响应）；响应同时写 `result` 和 `error`（协议规定二选一）。

**语法认完，看一次真实握手**。以下字段结构来自本仓实测（Spring AI 2.0.0 服务端，2026-11-04，完整命令见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.4]）。initialize 请求侧——你的应用发出的第一条协议消息：

| 字段 | 实测值/结构 | 含义 |
|------|------------|------|
| `method` | `initialize` | 握手方法名 |
| `params.protocolVersion` | `2025-06-18` | **客户端支持的最高协议版本**——协商的起点 |
| `params.capabilities` | 空对象 `{}` | 客户端能力声明（要开 sampling/roots/elicitation 才在此声明） |
| `params.clientInfo` | `{name, version}` | 客户端身份——配置键 `spring.ai.mcp.client.name/version` 最终就落到这里 |

服务端响应侧——Server 的"自我介绍"：

| 字段 | 实测值/结构 | 含义 |
|------|------------|------|
| `result.protocolVersion` | `2025-06-18` | **服务端选定的版本**——协商的终点（规则见下） |
| `result.capabilities` | `tools{listChanged:true}`、`resources{subscribe:false, listChanged:true}`、`prompts{listChanged:true}`、`completions{}`、`logging{}` | 服务端能力开关——客户端后续请求只能在这个范围内挑方法；`listChanged:true` 表示清单变更会推送通知（工具热上下线的协议基础，见 11-MCP服务端开发与治理篇 §2.5） |
| `result.serverInfo` | `{name, version}` | 服务端身份——配置键 `spring.ai.mcp.server.name/version` 的去向 |

**版本协商规则**（[规范 Lifecycle §Version Negotiation](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle#version-negotiation)，三句话记死）：客户端带自己支持的最高版本发起 → 服务端从自己支持的版本里**挑一个不超过客户端所求的最高版本**回应 → 客户端若不支持回应的版本，**断开连接**（降级协商失败即分手，不带病运行）。所以 §6.2 见到的 `ProtocolVersions` 四常量（`MCP_2024_11_05` … `MCP_2025_11_25`）就是 SDK 的协商候选集——SDK 2.0.0 能应答到的天花板是 2025-11-25；而 Spring AI starter 的配置键 `spring.ai.mcp.client.name/version` 决定的是握手时**上报的身份**，不是协议版本——协议版本由 SDK 候选集决定，两件事别混。

握手收尾是客户端补一条 `notifications/initialized` **通知**——实测返回 **HTTP 202 Accepted**（受理即止、无响应体），到这一步会话才算就绪。一个初学者常见误读：以为 202 是"出错"或"没连上"——恰恰相反，202 只对通知出现，看到它说明握手正在正常推进。

握手成功之后，"这次连接"靠什么维持？两件规范层的标准件，配置时已经用到了它们的产物：

**① Streamable HTTP 传输（取代 HTTP+SSE）**（[规范 Transports](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)）。旧传输要两个端点（GET 建 SSE 通道 + POST 发消息），Streamable HTTP 收敛为**单一 `/mcp` 端点**：客户端 POST JSON-RPC 请求，服务端可返回普通 JSON 或升级为 SSE 流式响应（`Accept: application/json, text/event-stream`）；服务端还可以开放一个 GET 长连接用于主动推送。好处是部署穿透性更好（一个端点走完代理/网关/鉴权），无状态服务端实现也更容易。这就是 §2.2 场景一只需要一个 `url` 的原因——没有第二个端点要配。

**② Mcp-Session-Id 会话管理**（[规范 Lifecycle](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)）。客户端 `initialize` 时服务端可返回 `Mcp-Session-Id` 响应头；此后**所有请求必须回带该头**，服务端据此定位会话状态。会话有显式生命周期：客户端发 `notifications/initialized` 完成握手，任一方可发 DELETE 请求终止会话；会话过期后服务端返回 HTTP 404，客户端应重新 `initialize`。Spring AI 的 MCP client starter 会自动管理这层会话，但你在网关/代理层排障时需要认识这个头。

> **版本框注（2026-07-28 规范）**：自 2026-07-28 版规范起，无状态协议核心把 `initialize` 握手与 `Mcp-Session-Id` 会话移出了协议核心——上段"所有请求必须回带该头"的会话语义自该版起不再无条件成立。网关/负载均衡设计应按**"会话可降级"**预留：Server 有会话时走会话亲和/会话表，声明无状态时退化为普通 HTTP 轮询路由。演进全貌与 Java SDK 支持边界见 §6.2。

最后一张表留给排障现场——握手与调用路上最常见的五种失败，先分清"该看 HTTP 状态码还是 JSON-RPC error"：

| 场景 | 实测表现 | 你该做什么 |
|------|---------|-----------|
| 请求的 method 服务端不认识 | HTTP 200，响应体 `error.code = -32601`（Method not found） | 查协议方法拼写 |
| `tools/call` 带了不存在的工具名 | HTTP 200，响应体 `error.code = -32602`（Unknown tool） | 工具名或命名空间前缀对不上（§5.4） |
| 非 initialize 请求不带 `Mcp-Session-Id` 头 | HTTP 400，`Session ID missing` | 会话头丢了——网关/代理剥自定义头是常见根因 |
| `Mcp-Session-Id` 服务端认不出 | HTTP 404，`Session not found` | 会话已过期或服务端重启过 → 重新 initialize |
| `Accept` 头缺 `text/event-stream` | HTTP 400（空响应体） | 补全 Accept 头——Streamable HTTP 双形态都要声明 |

这张表与 §4.4 的"错误两层"配合使用：前两行（200 + error）是**协议错误**，走重试/告警；后三行是**传输/会话层故障**——连协议分发都没进去，先修 HTTP 面。工具业务失败（`isError=true`）不在此表，那是工具层的事。

**一问自查**：客户端带 `protocolVersion: "2025-11-25"` 发起握手，SDK 2.0.0 服务端会怎么回应？（答：从自己的候选集里挑不超过 2025-11-25 的最高版本——恰好就是 `MCP_2025_11_25`，协商成功；若客户端只支持 2024-11-05，服务端回 2024-11-05，同样成功。细节见本节协商规则与 §6.2 候选集。）

### 2.4 动手实验：把 Server 停掉，会发生什么

握手是装配期发生的——这决定了失败语义，值得亲手踩一遍：**先把配置里的 Server 停掉，再启动你的应用**，观察两种配置下的行为差异（结论全部来自 2026-11-04 端到端实测，时序图先给全景，表给对照）：

```mermaid
sequenceDiagram
    participant Boot as 应用启动
    participant Auto as 自动装配
    participant Cl as McpSyncClient
    participant Srv as MCP Server

    Boot->>Auto: 刷新上下文，逐连接构建客户端
    alt initialized=true（默认）
        Auto->>Cl: initialize()（装配期握手）
        Cl->>Srv: initialize 请求
        Srv-->>Cl: InitializeResult（serverInfo + capabilities）
        Note over Boot,Srv: 服务端不在线时此步抛异常<br/>mcpSyncClients Bean 创建失败→应用启动退出（实测 exit 1）
    else initialized=false
        Note over Cl: 启动完成但未握手<br/>isInitialized()=false、serverInfo=null（实测输出）
        Boot->>Cl: 业务首次协议调用（如 listTools）
        alt 服务端此时在线
            Cl->>Srv: 自动补 initialize，调用照常成功（实测 listTools 直接 OK）
            Srv-->>Cl: 结果
        else 服务端仍不在线
            Note over Cl: 调用抛 failed to initialize listing tools<br/>服务端恢复后重试调用或手动 initialize() 即自愈（实测）
        end
    end
```

这张图讲的是：**失败发生的位置由 `initialized` 开关决定**——默认值把失败前移到启动期（fail-fast），`false` 把失败后移到首次调用（启动解耦）。对照表与实测依据：

| 配置 | 启动时服务端在线 | 启动时服务端不在线 |
|------|----------------|------------------|
| `initialized: true`（默认） | 装配期完成握手，注入即可用（实测 `serverInfo=mcp-verify-server`、capabilities 全量就绪） | **启动失败**：`mcpSyncClients` Bean 创建抛 `Client failed to initialize by explicit API call`，应用退出（实测 exit code 1） |
| `initialized: false` | 启动完成但未握手（`isInitialized()=false`）；**首次协议调用自动补握手**（实测 `listTools()` 首调直接成功） | 启动成功；首次调用失败（`Client failed to initialize listing tools`）；服务端恢复后**重试调用或手动 `initialize()` 即自愈，无需重启**（实测 8 秒后拉起服务端，下一轮重试全通） |

架构决策一句话：**微服务拓扑下服务端可能晚于客户端上线，生产客户端建议 `initialized: false` + 自建就绪探测**——eager 模式的 fail-fast 适合"客户端与服务端同生命周期强绑定"的单体式部署。自愈的最小代码形态（全部签名 javap 实证）：

```java
// 文件：demo/agent/mcp/McpClientRecovery.java（示例代码，API 为 2.0.0 实证签名）
import java.util.List;

import io.modelcontextprotocol.client.McpSyncClient;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;

@Bean
ApplicationRunner mcpRecoveryGuard(List<McpSyncClient> clients) {
    return args -> {
        McpSyncClient target = clients.get(0);   // 多连接时按需取目标；这里取第一个演示
        // 未初始化就先补握手——initialized:false 时启动后必然走到这
        if (!target.isInitialized()) {
            var init = target.initialize();       // 返回 InitializeResult；失败抛 RuntimeException
            // 握手成功后 serverInfo/capabilities 才有值（实测：null → mcp-verify-server）
        }
        var tools = target.listTools();            // 之后一切协议方法照常
    };
}
```

生产化时把"补握手"包进重试（`@Scheduled` 轮询或 Resilience4j Retry），重试间隔配合告警——连接恢复是**运维可见事件**，不该静默。轻量健康探测可以用 `ping()`——它是 `McpSyncClient` 的协议方法（javap 实证），配合 `isInitialized()` 先判状态再探活；握手超时另有专门的 `initializationTimeout(Duration)` 构建参数（javap 实证，与 `requestTimeout` 并列）。

#### 合上书自查

`initialized: false` 的客户端在服务端恢复后，靠什么恢复可用？答案是"重试一次协议调用（或手动 `initialize()`）"——说出这句，说明你分清了"启动期失败"与"首调期失败"。


## 3. Demo 2：让 LLM 真的调到远程工具

### 3.1 场景：一句话让模型读文件

Demo 1 连上了 Server，但那只是一条"说得上话"的链路——LLM 还没参与。Demo 2 补上最后一块：**用户问一句"帮我读 /data/config.yml 的内容"，LLM 自己决定调用远程 Server 的 `read_file` 工具，把文件内容讲给用户**。这一节你会看到 MCP 的核心价值兑现：工具在独立进程里，模型用起来却像本地工具一样自然。

### 3.2 把 MCP 工具接入 ChatClient

**先立铁律**：自动配置注入的是 **MCP SDK 的 `McpSyncClient`**（包 `io.modelcontextprotocol.client`，MCP SDK 2.0，随 starter 传递引入）——不是 `org.springframework.ai.mcp.McpClient`（这个类不存在）。多 Server 场景注入 `List<McpSyncClient>`；更推荐直接注入框架组装好的 `ToolCallbackProvider`（自动聚合全部已连接 Server 的工具）：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallbackProvider;

@RestController
public class McpAgentController {

    private final ChatClient chatClient;

    // Spring AI 2.0.0 — 注入 starter 自动组装的 ToolCallbackProvider
    //（底层是若干 McpSyncClient，每个 Client 与一个 Server 保持 1:1 连接）
    public McpAgentController(
            ChatClient.Builder builder,
            ToolCallbackProvider mcpToolProvider) {
        this.chatClient = builder
                // defaultTools(Object...) 是 2.0.0 统一入口：@Tool POJO / ToolCallback / Provider
                // 按 instanceof 自动分派（defaultToolCallbacks 三重载已 @Deprecated(forRemoval=true)，勿再使用）
                .defaultTools(mcpToolProvider)
                .build();
    }

    @GetMapping("/agent")
    public String agent(@RequestParam String question) {
        return chatClient.prompt()
                .user(question)
                .call()
                .content();
    }
}
```

需要手工控制（如按条件挑选 Server）时，用 SDK 客户端直接聚合——注意 `SyncMcpToolCallbackProvider` 的真实构造接收的是 **List**：

```java
import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0 包名（javap 实证）
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallbackProvider;

// Spring AI 2.0.0 — 多个 McpSyncClient 聚合为一个 Provider
@Bean
public ToolCallbackProvider tools(List<McpSyncClient> clients) {
    return new SyncMcpToolCallbackProvider(clients);
}
```

### 3.3 一次调用的完整旅程

代码就这么多。现在对着上面那段 controller 发起请求 `GET /agent?question=帮我读 /data/config.yml 的内容`，背后发生的事全在这张时序图里：

```mermaid
sequenceDiagram
    participant U as 用户
    participant CC as ChatClient
    participant MC as McpSyncClient
    participant MS as MCP Server（文件系统）
    participant L as LLM（DeepSeek）

    U->>CC: "帮我读 /data/config.yml 的内容"

    Note over MC: 启动时已完成 initialize 握手
    CC->>MC: listTools()
    MC->>MS: tools/list（JSON-RPC）
    MS-->>MC: ListToolsResult [read_file, write_file...]
    MC-->>CC: 工具定义（转成 ToolCallback）

    CC->>L: Prompt + 工具定义（来自 MCP Server）
    L-->>CC: 工具调用：read_file("/data/config.yml")

    CC->>MC: callTool(CallToolRequest)
    MC->>MS: tools/call（JSON-RPC）
    MS-->>MC: CallToolResult（文件内容）
    MC-->>CC: 工具结果

    CC->>L: 工具结果 → 生成最终回复
    L-->>CC: "config.yml 的内容是..."
    CC-->>U: "config.yml 的内容是..."
```

读图要点：`tools/list` 的结果在启动后被框架缓存成 `ToolCallback`（模型看到的工具清单），LLM 决定调用的是其中哪一个；真正执行走的是 `tools/call`——**模型发的只是"工具名 + 参数"，跨进程的协议调用全部由 `McpSyncClient` 代劳**。LLM 视角里这个工具和 `@Tool` 没有任何区别，这正是 MCP 的透明性。

### 3.4 注入到手的 Client 还能干什么（方法面）

§3.2 的铁律里说可以注入 `McpSyncClient`——注入到手后，除了被框架消费，它自己能调什么？`McpSyncClient` 的方法面规格（javap 实证，`mcp-core-2.0.0.jar`，`io.modelcontextprotocol.client` 包）——这张表回答「这个 Client 到底能调什么、返回什么类型」（同类方法的重载合并为一行；`listTools/listResources/listPrompts` 均有三重载：无参 / 带分页 cursor / cursor+附加 metadata，`readResource` 接受 `Resource` 或 `ReadResourceRequest` 两个重载）：

| 分组 | 方法 | 返回类型（`McpSchema` 嵌套类型） |
|------|------|-------------------------------|
| 生命周期 | `initialize()` / `close()` / `closeGracefully()` / `ping()` | `InitializeResult` / `void` / `boolean` / `Object` |
| 能力查询 | `getServerCapabilities()` / `getServerInfo()` / `getServerInstructions()` / `getCurrentInitializationResult()` / `isInitialized()` | `ServerCapabilities` / `Implementation` / `String` / `InitializeResult` / `boolean` |
| 工具 | `callTool(CallToolRequest)` / `listTools()`（×3 重载） | `CallToolResult` / `ListToolsResult` |
| 资源 | `listResources()`（×3） / `readResource(...)`（×2） / `listResourceTemplates()`（×3） / `subscribeResource(SubscribeRequest)` / `unsubscribeResource(UnsubscribeRequest)` | `ListResourcesResult` / `ReadResourceResult` / `ListResourceTemplatesResult` / `void` |
| 提示模板 | `listPrompts()`（×3） / `getPrompt(GetPromptRequest)` | `ListPromptsResult` / `GetPromptResult` |
| 反向能力 | `addRoot(Root)` / `removeRoot(String)` / `rootsListChangedNotification()` / `setLoggingLevel(LoggingLevel)` / `completeCompletion(CompleteRequest)` | `void` / `void` / `void` / `void` / `CompleteResult` |

> `listResources`/`readResource`/`getPrompt` 正是 §3.6 要手动消费的三个入口；`addRoot`/`setLoggingLevel`/`completeCompletion` 对应 §3.7 三个"反向能力"的客户端配合面。

### 3.5 绕开 starter：编程式构建客户端

starter 配置驱动覆盖 90% 场景。确需编程式定制（如自定义鉴权拦截器、动态决定连谁）时的形态——注意远程 Server 场景**优先走 §2.2 的配置方式**（starter 自动建立 Streamable HTTP 连接、管理 Mcp-Session-Id 与重连），尽量少手写传输类——SDK 传输类的类名随版本演进，手写代码的维护成本高于配置：

```java
// 概念代码，真实 API 见教程 23-SpringAI2-API基准/01-MCP真实API与坐标 ——
// 工厂是 io.modelcontextprotocol.client.McpClient（SDK 2.0 包名，javap 实证）；
// transport 类型为 io.modelcontextprotocol.spec.McpClientTransport（WebFlux 栈用
// org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport）；
// 传输类名与构造签名以所引版本 SDK 为准；配置驱动优先，手写为兜底
McpSyncClient client = McpClient.sync(transport)     // transport = Streamable HTTP 传输实现
        .requestTimeout(Duration.ofSeconds(30))
        .build();
client.initialize();
```

`McpClient.sync(transport)` 返回的 `McpClient.SyncSpec` 构建方法面（javap 实证，`mcp-core-2.0.0`）——这张表回答「编程式建 Client 时能配什么」，也把 §3.7 三个"反向能力"落到了具体方法上：

| 方法 | 参数类型 | 含义 |
|------|---------|------|
| `requestTimeout(Duration)` / `initializationTimeout(Duration)` | `Duration` | 单请求 / `initialize` 握手的超时（配置键 `spring.ai.mcp.client.request-timeout` 的编程式对应） |
| `clientInfo(Implementation)` / `capabilities(ClientCapabilities)` | `McpSchema` 嵌套类型 | 握手时上报的客户端身份与能力声明 |
| `roots(Root...)` / `roots(List<Root>)` | 可变参 / 列表 | 声明暴露给 Server 的文件系统根（§3.7 Roots） |
| `sampling(Function<CreateMessageRequest, CreateMessageResult>)` | 函数 | **放行** Server 反向请求补全的处理器——不设即拒绝（§3.7 Sampling 的开关） |
| `elicitation(Function<ElicitFormRequest, ElicitResult>)` / `urlElicitation(...)` | 函数 | Server 向用户要补充输入的处理器（§3.7 Elicitation 的开关） |
| `toolsChangeConsumer(Consumer<List<Tool>>)` / `resourcesChangeConsumer(Consumer<List<Resource>>)` / `resourcesUpdateConsumer(Consumer<List<ResourceContents>>)` / `promptsChangeConsumer(Consumer<List<Prompt>>)` | `Consumer<T>` | 四类内容变更通知的订阅口——**只有单数方法，没有 `...s(List)` 复数变体**（javap 实证，写复数编译不过）；工具热上下线感知就挂这 |
| `loggingConsumer(Consumer<LoggingMessageNotification>)` / `loggingConsumers(List<...>)`、`progressConsumer(...)` / `progressConsumers(List<...>)`、`elicitationCompleteConsumer(...)` / `elicitationCompleteConsumers(List<...>)` | `Consumer<T>` / 列表 | 日志、进度、elicitation 完成通知的订阅口——这三类单数/复数成对（javap 实证） |
| `transportContextProvider(Supplier<McpTransportContext>)` | Supplier | 每请求运输层上下文的编程式注入口（[教程 12-Agent安全深度/05-Agent机器身份与OAuth] 的 OAuth 逐请求凭证即走这里） |
| `jsonSchemaValidator(JsonSchemaValidator)` / `enableCallToolSchemaCaching(boolean)` / `applyElicitationDefaults(boolean)` | 校验器 / boolean | 工具入参 schema 校验器与两个行为开关（schema 缓存、elicitation 默认值） |
| `build()` | —— | 构建 `McpSyncClient`（随后手动 `initialize()`） |

### 3.6 Tools 之外：Resources 与 Prompts

§1.5 说了 Server 有三种能力，但到目前为止我们只消费了 Tools。**Spring AI 目前把 Tools 作为一等公民接入 ChatClient；Resources 与 Prompts 需要通过 `McpSyncClient` 的 SDK 方法手动消费**（规范参考：[Resources](https://modelcontextprotocol.io/specification/2025-06-18/server/resources)、[Prompts](https://modelcontextprotocol.io/specification/2025-06-18/server/prompts)），再自行拼装进 Prompt：

```java
// Spring AI 2.0.0 — 手动消费 Resources / Prompts（SDK 直连，未走 ToolCallbackProvider）
import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0 包名（javap 实证）
import io.modelcontextprotocol.spec.McpSchema;

@Component
public class McpResourceConsumer {

    private final McpSyncClient mcpClient;           // 注入单个已连接的 Client
    private final ChatClient.Builder chatClientBuilder;

    /** Resources：拉取 Server 暴露的只读数据（如数据库 Schema、API 文档）注入上下文 */
    public String answerWithDataDoc(String question) {
        McpSchema.ListResourcesResult resources = mcpClient.listResources();   // SDK 2.0：结果类型是 McpSchema 嵌套 record
        McpSchema.ReadResourceResult doc = mcpClient.readResource(
                new McpSchema.ReadResourceRequest(resources.resources().get(0).uri()));

        // ResourceContents 是接口（只有 uri()/mimeType()），取文本需转型 TextResourceContents
        String docText = doc.contents().stream()
                .filter(c -> c instanceof McpSchema.TextResourceContents)
                .map(c -> ((McpSchema.TextResourceContents) c).text())
                .collect(Collectors.joining("\n"));

        return chatClientBuilder.build().prompt()
                .system("基于以下资源内容回答问题。\n<resource>\n" + docText + "\n</resource>")
                .user(question)
                .call()
                .content();
    }

    /** Prompts：获取 Server 预定义的 Prompt 模板并按参数实例化 */
    public String runCodeReviewPrompt(String code) {
        McpSchema.GetPromptResult template = mcpClient.getPrompt(
                new McpSchema.GetPromptRequest("code_review", Map.of("code", code)));
        String promptText = template.messages().stream()
                .map(m -> m.content().toString())
                .collect(Collectors.joining("\n"));
        return chatClientBuilder.build().prompt()
                .user(promptText)
                .call()
                .content();
    }
}
```

两种能力的定位差异决定了用法差异（§1.5 的分工在这里兑现）：**Resources 由 Host 决定何时注入**（应用代码主动拉取，适合 RAG 式上下文供给），**Prompts 由用户/应用显式触发**（`/code_review` 这类命令入口），而 **Tools 由 LLM 决定何时调用**——三者别混用。

### 3.7 反向能力：Sampling / Roots / Elicitation

规范还定义了三个"反向能力"——方向反过来，由 Server 发起、请求 Client（Host）配合，是企业级管控的关键开关（[项目 08-Agent供应链安全网关] 的管控对象）：

| 能力 | 方向 | 一句话 | 管控要点 |
|------|------|--------|---------|
| **[Sampling](https://modelcontextprotocol.io/specification/2025-06-18/client/sampling)** | Server → Client | Server 请求 Host 替它跑一次 LLM 补全（如批量摘要工具内部想用模型） | 默认拒绝；放行也要限模型白名单、限 Token 预算——否则第三方 Server 借你的 API Key 刷量 |
| **[Roots](https://modelcontextprotocol.io/specification/2025-06-18/client/roots)** | Client → Server | Host 把部分文件系统根（工作目录）暴露给 Server | 明确最小范围；Server 越界访问要审计 |
| **[Elicitation](https://modelcontextprotocol.io/specification/2025-06-18/client/elicitation)** | Server → Client | Server 向用户请求补充输入（表单式交互） | 界定"Server 只能问、不能拿"——禁止借表单诱导用户交出凭据 |

这三个能力默认不在 Spring AI 的自动装配里启用，需要按版本在 Client 配置中显式开启——没有配置就等于没承诺，Server 的相关请求会被拒绝，这是安全的默认值。编程式开启的挂点见 §3.5 的 `SyncSpec` 方法面（`sampling(...)` / `roots(...)` / `elicitation(...)`）。

#### 写法二选一：编程式 `SyncSpec` vs 声明式客户端注解（官方两条路）

同一个"反向能力处理器"，Spring AI 2.0.0 给两种挂法，二选一即可：

| 维度 | 编程式（§3.5 `SyncSpec`） | 声明式客户端注解（本节新讲，`spring-ai-mcp-annotations`） |
|------|--------------------------|---------------------------------------------|
| 形态 | builder 链上挂 `Function`：`.sampling(fn)` / `.elicitation(fn)` / `.loggingConsumer(fn)` | `@Component` 类的注解方法：`@McpSampling` / `@McpElicitation` / `@McpProgress` / `@McpLogging` |
| 适用 | 一个连接、lambda 一步到位 | 多连接按名路由、处理器有独立业务依赖（注入 Service） |
| 生效方式 | `McpClient.sync(transport)` 手工链（绕开 starter 时） | Boot 自动扫描（`annotation-scanner.enabled` 默认 `true`），零注册代码 |

声明式形态（官方文档原样形态，注解在 `org.springframework.ai.mcp.annotation` 包，`spring-ai-mcp-annotations` jar javap 实证）——**`clients` 属性填的就是 §2.2 配置里的连接名**，自动扫描按名匹配路由（这也补全了 §5.4 修正声明里"连接名的真实作用"清单：配置标识 + customizer 回调 + 变更事件 + **注解处理器路由 key**）：

```java
// src/main/java/com/example/mcpclient/handlers/McpClientHandlers.java
package com.example.mcpclient.handlers;

import io.modelcontextprotocol.spec.McpSchema.CreateMessageRequest;
import io.modelcontextprotocol.spec.McpSchema.CreateMessageResult;
import io.modelcontextprotocol.spec.McpSchema.Role;
import io.modelcontextprotocol.spec.McpSchema.LoggingMessageNotification;
import io.modelcontextprotocol.spec.McpSchema.ProgressNotification;
import org.springframework.ai.mcp.annotation.McpSampling;
import org.springframework.ai.mcp.annotation.McpLogging;
import org.springframework.ai.mcp.annotation.McpProgress;
import org.springframework.stereotype.Component;

@Component
public class McpClientHandlers {

    // Server 反向请求"替我跑一次 LLM 补全"——@McpSampling 放行才收得到（安全默认是拒绝）
    @McpSampling(clients = "everything")           // 值 = §2.2 的连接名，按名路由到对应连接
    public CreateMessageResult handleSampling(CreateMessageRequest request) {
        // 生产实现：按 request.systemPrompt()/messages() 调自己的模型网关，白名单校验先行（§3.7 管控要点）
        String reply = "simulated-llm-reply";
        // CreateMessageResult 三必填 builder（Role、文本、模型提示）——MCP SDK 2.0 起必填
        return CreateMessageResult.builder(Role.ASSISTANT, reply, "demo-model").build();
    }

    // Server 的日志通知——观测采集口
    @McpLogging(clients = "everything")
    public void handleLogging(LoggingMessageNotification notification) {
        System.out.println("[mcp-log] " + notification.level() + " - " + notification.data());
    }

    // 长任务的进度通知——前端进度条的数据源
    @McpProgress(clients = "everything")
    public void handleProgress(ProgressNotification notification) {
        System.out.println("[mcp-progress] " + notification.progress() + "/" + notification.total());
    }
}
```

七族客户端注解全景（同一包，处理器方法签名支持"完整通知对象"或"拆参"两种，Boot 自动扫描注册、同步与 Mono 异步实现都认）：

| 注解 | 处理什么 | 典型方法签名 |
|------|---------|-------------|
| `@McpSampling(clients)` | Server 反向请求 LLM 补全 | `CreateMessageResult f(CreateMessageRequest)` 或 `Mono<CreateMessageResult>` |
| `@McpElicitation(clients)` | Server 向用户要表单输入 | `ElicitResult f(ElicitFormRequest)` |
| `@McpProgress(clients)` | 长任务进度通知 | `void f(ProgressNotification)` |
| `@McpLogging(clients)` | Server 日志通知 | `void f(LoggingMessageNotification)` 或 `(LoggingLevel, String, String)` |
| `@McpToolListChanged(clients)` | 工具清单变更（§5.5 事件链的注解入口） | `void f(List<McpSchema.Tool>)` |
| `@McpResourceListChanged(clients)` | 资源清单变更 | `void f(List<McpSchema.Resource>)` |
| `@McpPromptListChanged(clients)` | 提示模板清单变更 | `void f(List<McpSchema.Prompt>)` |

配套配置键只有一枚（configuration-metadata 实证）：`spring.ai.mcp.client.annotation-scanner.enabled`，默认 `true`——不想要注解扫描（比如只用编程式）才需要显式关掉。**与编程式二选一的判据**：处理器需要注入业务 Bean（模型网关/审计服务）就用声明式（`@Component` 天然享受依赖注入）；一次性 lambda、或绕开 starter 手工建 Client（§3.5）就用 `SyncSpec`。roots 没有注解形态——它声明的是"我暴露哪些目录"而非事件处理器，仍走 `SyncSpec.roots(...)` 或配置键。

#### 合上书自查

`defaultToolCallbacks(...)` 还能用吗？——方法仍在但三个重载已 `@Deprecated(since="2.0.0", forRemoval=true)`（javadoc：迁往 `defaultTools(Object...)`，3.0.0 移除）；`defaultTools` 按 `instanceof` 自动分派 `@Tool` POJO / `ToolCallback` / `Provider`，是唯一该写的入口。说出这个统一口径，说明 §3.2 的铁律你拿到了。


## 4. Demo 3：把自己变成 MCP Server

### 4.1 场景：让所有 AI 客户端都能用你的工单系统

前两个 demo 你都是"消费方"——连别人的 Server、用别人的工具。这一章掉个头：**Spring AI 2.0 同样支持把你的应用变成 MCP Server（提供方）**——把自己的业务能力暴露出去，供任何支持 MCP 的 LLM 客户端使用。具体目标：公司有一套售后工单系统，希望所有 AI Agent（Claude Desktop、VS Code AI、别的团队的 Spring 应用）都能通过 MCP 协议创建和查询工单——工具写一次，所有客户端都能用，这就是 §1.2 的 N+M 红利落到你自己头上。

### 4.2 依赖、配置与 SYNC/ASYNC 选型

服务端 starter 依赖：

```xml
<!-- pom.xml -->
<!-- Spring AI 2.0.0 MCP 服务端 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server</artifactId>
</dependency>
```

最小配置：

```yaml
# application.yml
spring:
  ai:
    mcp:
      server:
        name: "my-enterprise-tools"
        version: "1.0.0"
        type: SYNC              # SYNC（Servlet 栈）/ ASYNC（WebFlux 栈）二选一，见下方说明
```

> **`type` 与技术栈必须匹配**：`SYNC` 用阻塞式实现（stdio 子进程形态配 `spring-ai-starter-mcp-server`；Servlet 容器上的 HTTP 形态另有 `spring-ai-starter-mcp-server-webmvc` starter，2026-11-04 实证真实存在，栈选型对照见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.5]）；**WebFlux 应用必须用 `ASYNC`**（配 `spring-ai-starter-mcp-server-webflux`）——SYNC 的阻塞实现在 EventLoop 上执行会把响应式事件循环卡死（WebFlux 铁律见 [教程 03-WebFlux与响应式编程/04-WebFlux-vs-MVC]）。本项目技术栈是 WebFlux，服务端也应选 ASYNC。另外注意 2025-06 规范后远程端点统一走 Streamable HTTP 的单一 `/mcp` 端点（旧配置里的 `sse-message-endpoint` 双端点写法属于 HTTP+SSE 时代）。

`type` 背后的原理展开说清楚：MCP Server 的两种实现共享同一套协议语义，差别在**线程模型**——`SYNC` 用阻塞 IO（每连接占线程，适合 Servlet/传统部署），`ASYNC` 基于 Reactor 非阻塞（适合 WebFlux/高并发长连接）。选型错了的代价是性能灾难级的：ASYNC 应用里跑 SYNC Server 等于在 EventLoop 上 `block()`（违反 WebFlux 铁律），SYNC 应用里跑 ASYNC 也不会带来收益。配套依赖也要对齐：`spring-ai-starter-mcp-server`（SYNC）vs `spring-ai-starter-mcp-server-webflux`（ASYNC）。

### 4.3 写工具：@Tool + 显式 Provider（铁律）

**审计教训（API 铁律）**：`@Component` + `@Tool` **不会**自动注册到 MCP Server——必须**显式声明 `ToolCallbackProvider` Bean**，把工具对象喂进去。缺了这一步，你的 MCP Server 能连上、能握手，但 `tools/list` 永远是空的。先看最小两件套的形态：

```java
// src/main/java/com/example/mcp/tools/EnterpriseTools.java
package com.example.mcp.tools;

import java.util.List;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class EnterpriseTools {

    private final OrderService orderService;
    private final ProductService productService;

    public EnterpriseTools(OrderService orderService, ProductService productService) {
        this.orderService = orderService;
        this.productService = productService;
    }

    // @Tool 方法生成 JSON Schema 并暴露为 MCP 工具
    @Tool(description = "根据订单号查询订单详情，包括金额、状态和物流")
    public OrderDetail queryOrder(
            @ToolParam(description = "订单号，格式 ORD-XXXXXX") String orderId
    ) {
        return orderService.queryDetail(orderId);
    }

    @Tool(description = "根据关键词搜索产品，返回价格、库存和规格信息")
    public List<Product> searchProducts(
            @ToolParam(description = "搜索关键词") String keyword
    ) {
        return productService.search(keyword);
    }
}
```

```java
// src/main/java/com/example/mcp/config/McpServerConfig.java
package com.example.mcp.config;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class McpServerConfig {

    // 显式声明 Provider——@Tool 不会自动注册，缺这个 Bean 工具列表为空
    @Bean
    public ToolCallbackProvider enterpriseToolProvider(EnterpriseTools tools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools)
                .build();
    }
}
```

两个注解的属性级规格（全部属性 + 默认值）已随 [教程 05-SpringAI核心机制/07-工具调用进阶与ToolCallingManager §6.3] 的规格表给出——`@Tool` 有 `name/description/returnDirect/resultConverter` 四属性，`@ToolParam` 只有 `required/description` 两属性（无 `value()`）；服务端专用注解 `@McpTool` 的属性表见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.3]。

`MethodToolCallbackProvider.Builder` 的完整方法面（javap 实证，`spring-ai-model-2.0.0`）——只有两个方法，没有多余的：

| 方法 | 参数类型 | 含义 |
|------|---------|------|
| `toolObjects(Object...)` | 可变参工具对象 | 扫描每个对象的 `@Tool` 方法生成 `ToolCallback`；传容器 Bean 时由 Spring 解包 |
| `build()` | —— | 构建 Provider（实现 `ToolCallbackProvider`，`getToolCallbacks()` 返回 `ToolCallback[]`） |

声明后，Spring AI 为每个 `@Tool` 方法生成 JSON Schema、包装成工具规格，内建 MCP Server 把它们暴露出去——外部 MCP 客户端连接后通过 `tools/list` 自动发现，通过 `tools/call` 调用。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph MCP服务端["Spring AI MCP Server"]
        TOOLS["EnterpriseTools<br/>queryOrder()<br/>searchProducts()"]
        PROVIDER["ToolCallbackProvider Bean<br/>（显式声明）<br/>生成 JSON Schema"]
        SERVER["内建 MCP Server<br/>Streamable HTTP /mcp"]
    end

    CLIENT1["Claude Desktop"] -->|"MCP"| SERVER
    CLIENT2["VS Code AI"] -->|"MCP"| SERVER
    CLIENT3["另一个 Spring AI Agent"] -->|"MCP"| SERVER

    SERVER --> PROVIDER
    PROVIDER --> TOOLS

    style MCP服务端 fill:#c8e6c9
```

铁律学会后，把工单 Server 完整搭出来。项目结构：

```
mcp-ticket-server/
├── pom.xml
├── src/main/java/com/example/mcp/
│   ├── McpServerApplication.java
│   ├── config/
│   │   └── McpServerConfig.java
│   └── tools/
│       └── TicketTools.java
└── src/main/resources/
    └── application.yml
```

核心实现——启动类与工具类：

```java
// src/main/java/com/example/mcp/McpServerApplication.java
package com.example.mcp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class McpServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(McpServerApplication.class, args);
    }
}
```

```java
// src/main/java/com/example/mcp/tools/TicketTools.java
package com.example.mcp.tools;

import java.util.List;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class TicketTools {

    private final TicketService ticketService;

    public TicketTools(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    // @Tool 定义工具；能否真正暴露给外部客户端，取决于显式声明的 ToolCallbackProvider Bean（本节铁律）
    @Tool(description = "创建售后工单，需要客户ID、问题描述和工单类型")
    public Ticket createTicket(
            @ToolParam(description = "客户 ID") String customerId,
            @ToolParam(description = "问题描述") String description,
            @ToolParam(description = "工单类型：退款、换货、维修、投诉") String type
    ) {
        return ticketService.create(customerId, description, type);
    }

    // Spring AI 2.0.0 — 查询工单状态
    @Tool(description = "根据工单号查询工单当前状态和处理进度")
    public TicketStatus queryTicket(
            @ToolParam(description = "工单号") String ticketId
    ) {
        return ticketService.queryStatus(ticketId);
    }

    // Spring AI 2.0.0 — 列出客户所有工单
    @Tool(description = "列出指定客户的所有工单")
    public List<Ticket> listTickets(
            @ToolParam(description = "客户 ID") String customerId
    ) {
        return ticketService.listByCustomer(customerId);
    }
}
```

```yaml
# src/main/resources/application.yml
spring:
  application:
    name: enterprise-ticket-server      # 应用名：日志与运维标识
  ai:
    mcp:
      server:
        name: "enterprise-ticket-server"   # MCP 握手时上报的 Server 名（serverInfo.name）
        version: "1.0.0"
        type: ASYNC            # 本项目 WebFlux 栈 → ASYNC；Servlet 栈才用 SYNC
```

别忘了本节开头的铁律——为 `TicketTools` 声明 `MethodToolCallbackProvider` Bean（形态与上面 `McpServerConfig` 完全相同）。三者齐备（starter 依赖 + 配置 + Provider Bean），这个 Spring Boot 应用就是一个完整的 MCP Server，任何 MCP 客户端都能连接它，通过 `tools/list` 自动发现 `createTicket`、`queryTicket`、`listTickets` 三个工具。

抄完想确认真的跑通了？**不用起 LLM 也能验**：stdio 形态用管道喂四行 JSON-RPC、Streamable HTTP 形态用 curl 三连（握手 → tools/list → tools/call），完整命令与预期输出原文见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.4 本地验证三招]。

### 4.4 你的工具"失败"了该怎么答：错误的两层语义

工单 Server 上线后马上会遇到一个真实问题：用户让 AI 查一个**不存在的工单号**，你的 `queryTicket` 该怎么"报错"？MCP 把"错了"分成两层，处理策略完全不同：

| 层次 | 形态 | 语义 | 客户端该做什么 |
|------|------|------|---------------|
| **协议错误** | JSON-RPC `error` 响应（code/message/data） | 请求没被正确处理：方法不存在、参数不合法、会话失效、内部崩溃 | 不该把原文塞给 LLM——这是基础设施错误，走重试/告警/熔断 |
| **工具执行错误** | 正常响应，`CallToolResult.isError = true`，内容在 text/content 里 | **工具被正确调用了但业务失败**：订单不存在、余额不足、权限不够 | 恰恰应该把错误内容交给 LLM——让它理解失败原因并向用户解释或换路 |

最常见的反模式就是把"工具执行错误"当协议异常抛出并重试——LLM 明明一句"订单不存在"就能优雅收场，却变成了一次注定失败的重试风暴。规范原文见 [Tools §Error Handling](https://modelcontextprotocol.io/specification/2025-06-18/server/tools#error-handling)。

**经典案例变体：把错误两层的分界写进工具实现**（原理落成代码——用编程式规格 Bean 声明一个工具，业务失败回 `isError=true`，全部签名经 mcp-core 2.0.0 javap 实证；这类 Bean 投放容器后会被服务端自动装配收拢，机制详见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.1]）：

```java
// config/ErrorSemanticsTools.java —— Spring AI 2.0.0 / MCP SDK mcp-core 2.0.0
// RefundService 与 RefundNotFoundException 是你工程里已有的业务类
//（RefundService 提供 queryStatus(id) 查退款状态；RefundNotFoundException 是 RuntimeException 子类）
// 本文件代码逐行完整，照抄即可编译
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// CallToolResult：record(content, isError, structuredContent, meta)，
// builder() 提供 addTextContent/isError 等方法——错误语义的落点就在 isError 上
@Configuration
class ErrorSemanticsTools {

    private final RefundService refundService;   // 业务 Service：构造器注入（Spring 标准做法）

    ErrorSemanticsTools(RefundService refundService) {
        this.refundService = refundService;
    }

@Bean
McpServerFeatures.SyncToolSpecification refundQueryTool() {
    McpSchema.Tool tool = McpSchema.Tool.builder("refund_query_status")
            .description("按退款单号查询退款处理状态")
            .inputSchema(Map.of(                       // inputSchema 用 Map 构建，不手写 JSON 串
                    "type", "object",
                    "properties", Map.of(
                            "refundId", Map.of("type", "string",
                                    "description", "退款单号，RF-开头 12 位")),
                    "required", List.of("refundId")))
            .build();

    return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler((exchange, request) -> {
                String refundId = String.valueOf(request.arguments().get("refundId"));
                try {
                    String status = refundService.queryStatus(refundId);
                    // 业务成功：isError 缺省 false，结果作为正常工具输出回传
                    return McpSchema.CallToolResult.builder()
                            .addTextContent("退款单 " + refundId + " 状态：" + status)
                            .build();
                }
                catch (RefundNotFoundException e) {
                    // 业务失败 → isError=true：这不是"调用出错"，而是"调用成功、结果是失败"——
                    // 正是该交给 LLM 的那层错误：模型读到可行动的描述后会向用户解释或引导修正
                    return McpSchema.CallToolResult.builder()
                            .isError(true)
                            .addTextContent("退款单 " + refundId + " 不存在。"
                                    + "请核对单号格式（RF-开头 12 位）后重试。")
                            .build();
                }
                // 数据库连接池耗尽这类基础设施失败不在这里 catch——直接抛出，
                // 由协议层转成 JSON-RPC error（协议错误），走重试/告警而不是喂给模型
            })
            .build();
}
}
```

判据一句话：**这个失败要不要让模型知道？要 → `isError(true)` 回填可行动描述；不要（基础设施/协议层故障）→ 抛出去走 JSON-RPC error**。把两者写反，要么模型拿着一堆 HTTP 500 文本胡乱猜测，要么"订单不存在"被重试机制放大成重试风暴。

> **实证修订（2026-11-04，Spring AI 2.0.0 服务端 /tmp 实测）**：上表"参数不合法"一行按实测要收窄——**工具存在但入参没过 inputSchema 校验时，实测返回的是 `isError=true` 的工具级结果**（`Tool (echo) input validation failed: … 未找到所需属性"message"`），不是协议错误；真正走协议 error 的是**方法/工具不存在**（unknown method → `-32601`；unknown tool → `-32602`）。修正后的分界判据一句话：**"这次调用在协议上成不成立"（方法、工具、会话层面）→ 协议 error；"调用成立但输入或业务不合法" → `isError=true`**。SDK 在服务端分发层先查方法与工具存在性（协议层），再做 schema 校验（工具层）——两层挂点不同，错误归类就不同。这也意味着观测方案里"校验失败"应计入工具级错误指标而不是协议错误率（服务端观测方案见 11-MCP服务端开发与治理篇 §4.4）。

### 4.5 两种给法怎么选：@Tool vs MCP

到这里你已经把两种工具给法都上手了——进程内 `@Tool`（上一篇）与跨进程 MCP（本篇前三章）。这是开发者最常困惑的问题：MCP 和 `@Tool` 不是二选一，而是解决不同层面的问题。

本质区别，四个维度对照：

| 维度 | 传统 Tool Calling（@Tool） | MCP 协议 |
|------|--------------------------|---------|
| 工具定义在哪 | Java 代码中 | 独立进程 |
| 怎么执行 | 同一个 JVM 内直接调用 | 通过 JSON-RPC 远程调用 |
| 耦合度 | 工具与 Agent 紧耦合 | 工具与 Agent 完全解耦 |
| 换 Agent 框架 | 工具要重写 | 工具零修改 |

一句话：`@Tool` 是"把工具焊在应用里"，MCP 是"把工具装在插座上"——解耦的代价是多一跳进程间通信，收益是工具资产跨框架复用。

详细对比：

| 维度 | @Tool（进程内） | MCP（跨进程） |
|------|----------------|--------------|
| **部署方式** | 工具与 Agent 在同一 JVM | 工具在独立进程/远程服务器 |
| **调用方式** | Java 方法直接调用 | JSON-RPC 2.0 协议调用 |
| **性能** | 微秒级（进程内方法调用） | 毫秒级（IPC 或网络开销） |
| **复用性** | 只能被当前 Spring AI 应用使用 | 可被任何 MCP 兼容客户端使用 |
| **安全隔离** | 无进程隔离 | 进程级隔离，权限可控 |
| **开发成本** | 低（注解即可） | 中高（需独立项目 + 协议处理） |
| **适用规模** | 小型项目，工具数量少 | 大型生态，工具跨团队/跨平台共享 |

何时用哪个，按判断链走：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    START["需要接入工具"] --> Q1{"工具是否需要<br/>被多个不同平台/Agent 复用？"}
    Q1 -->|"是"| MCP["使用 MCP Server"]
    Q1 -->|"否"| Q2{"工具是否需要<br/>独立部署和扩展？"}
    Q2 -->|"是"| MCP
    Q2 -->|"否"| Q3{"团队规模是否较大<br/>需要工具团队独立迭代？"}
    Q3 -->|"是"| MCP
    Q3 -->|"否"| TOOL["使用 @Tool 注解"]

    style MCP fill:#c8e6c9
    style TOOL fill:#e3f2fd
```

实际企业项目中，通常是**混合使用**：核心业务工具用 `@Tool`（性能敏感），通用能力用 MCP Server（生态共享）：

```java
@RestController
public class HybridAgentController {

    private final ChatClient chatClient;

    // Spring AI 2.0.0 — 混合使用 @Tool 和 MCP 工具
    public HybridAgentController(
            ChatClient.Builder builder,
            ToolCallbackProvider mcpToolProvider,   // starter 自动组装的 MCP 工具集
            OrderTools orderTools                   // 进程内 @Tool
    ) {
        this.chatClient = builder
                // 进程内工具：订单查询（低延迟，核心业务）
                .defaultTools(orderTools)
                // MCP 工具：文件系统、GitHub 等（生态共享，通用能力）
                .defaultTools(mcpToolProvider)
                .build();
    }
}
```

从 LLM 的角度看，两种工具没有区别——都是工具列表中的一项。Spring AI 在底层透明地处理：进程内工具走 Java 方法调用，MCP 工具走 JSON-RPC。

#### 合上书自查

只加了 `@Component` 和 `@Tool` 注解、没声明 `ToolCallbackProvider` Bean，客户端能连上你的 Server 吗？`tools/list` 会返回什么？——能连上、能握手，但工具清单**永远是空的**；说出"注册靠显式 Provider Bean"这句，说明 §4.3 的铁律你拿到了。


## 5. Demo 4：企业级对接——多 Server、管控与健康

### 5.1 场景升级：一个平台对接一组 Server，五个新问题

前三个 demo 都是"一个应用连一个 Server"的最小形态。把场景换成**"企业内 Agent 平台对接一组 MCP 服务端"**（工单、CRM、文件各一个），问题立刻升级——新问题有五个：

1. 自动装配到底给了我哪些 Bean、企业级扩展点挂在哪（§5.2）；
2. 第三方 Server 给了 30 个工具，能不能只让模型看见 5 个（白名单，§5.3）；
3. 家家都有 `search`，工具重名了怎么办（§5.4）；
4. 服务端运行时动态上下线工具，我的清单怎么跟着动（§5.5）；
5. 连接要带 Token、要调超时，改哪里（§5.6）——外加链路本身怎么保养（§5.7）。

本节全部结论来自 2026-11-04 对 Spring AI 2.0.0 的端到端实测——服务端（WebFlux，端口 18081）与客户端（`spring-ai-starter-mcp-client`，streamable-http 双连接）两个工程跑通全链路，每个结论后面跟着实测输出原文。失败语义（"服务端不在线时我的应用会怎样"）已经在 Demo 1 的 §2.4 踩过了。

### 5.2 自动装配给了你什么——可注入 Bean 全景

客户端 starter 在背后装配了一组 Bean，它们就是企业级扩展点的挂接面。全部经 jar javap + 运行时注入实证：

| 可注入类型 | 装配来源 | 语义 | 企业级用法 |
|-----------|---------|------|-----------|
| `List<McpSyncClient>` | `McpClientAutoConfiguration.mcpSyncClients` | 每个配置的连接一个客户端实例 | Resources/Prompts 手动消费、健康探测（`ping()`）、故障自愈（手动 `initialize()`） |
| `ToolCallbackProvider`（实际类型 `SyncMcpToolCallbackProvider`） | `McpToolCallbackAutoConfiguration.mcpToolCallbacks` | 把全部连接的工具聚合为 Spring AI 工具回调 | 注入 ChatClient `defaultTools`（§3.2 的用法） |
| `McpToolNamePrefixGenerator` | `McpToolCallbackAutoConfiguration.defaultMcpToolNamePrefixGenerator` | 工具名冲突消解策略（§5.4 实测其行为） | 自定义同类型 Bean 可覆盖默认策略 |
| `McpToolFilter`（消费方） | `McpToolCallbackAutoConfiguration.mcpToolCallbacks` 经 `ObjectProvider` 收拢 | 工具白名单过滤器（§5.3） | **容器里声明一个该类型 Bean 即生效** |
| `McpClientCustomizer<SyncSpec>`（消费方） | `McpSyncClientConfigurer` 链式调用 | 逐连接定制构建参数（§5.6） | 凭证注入、超时调整、回调挂接 |

关键认知：**`McpSyncClient`（协议面）与 `ToolCallbackProvider`（模型可见面）是两层**——前者是协议客户端本身，后者只负责"把协议工具翻译成模型能调的回调"。后面几个企业级问题全部长在这两层的分界上。

#### 合上书自查

只看 5.2 的表，你能答出"要手动调 `listTools()` 拿原始清单"该注入哪个 Bean、"要过滤模型可见的工具"该声明哪个 Bean 吗？

### 5.3 问题一：工具白名单 `McpToolFilter`（双层清单实测）

第三方服务端给了 30 个工具，我只想让模型看见 5 个。MCP 协议没有白名单概念，Spring AI 在装配层给了挂接点——**`McpToolFilter`**，规格如下（jar javap 实证）：

| 项 | 值 |
|----|----|
| 接口 | `org.springframework.ai.mcp.McpToolFilter extends BiPredicate<McpConnectionInfo, McpSchema.Tool>` |
| `test` 入参一 | `McpConnectionInfo`（record，访问器 `clientCapabilities()` / `clientInfo()` / `initializeResult()`） |
| `test` 入参二 | `McpSchema.Tool`——协议层原始清单里的工具定义（**未加冲突前缀**） |
| 返回 | `true` 放行；`false` 该工具不进入工具回调清单 |
| 挂接方式 | 容器声明一个 `McpToolFilter` 类型 Bean——自动装配经 `ObjectProvider<McpToolFilter>` 收拢（javap 实证） |
| 生效层 | **Provider 层（模型可见清单）**，见下方双层对照实测 |

经典案例——按连接与工具名双维度放行：

```java
// 文件：demo/agent/mcp/ProductionToolWhitelist.java
import java.util.Map;
import java.util.Set;

import org.springframework.ai.mcp.McpToolFilter;
import org.springframework.context.annotation.Bean;

// 白名单数据建议放配置中心（Apollo/Nacos），运行时可改——这里用 Map 静态示意
@Bean
McpToolFilter productionWhitelist() {
    // key = 服务端标识（serverInfo.name），value = 放行的工具名集合
    Map<String, Set<String>> allow = Map.of(
            "ticket-server", Set.of("createTicket", "queryTicket"),   // 工单系统只开两件
            "crm-server",    Set.of("searchCustomer"));               // CRM 只开查询
    return (connInfo, tool) -> {
        // 连接身份从握手结果取（实测：McpConnectionInfo 里没有配置层的连接名！）
        String server = connInfo.initializeResult().serverInfo().name();
        return allow.getOrDefault(server, Set.of()).contains(tool.name());
    };
}
```

两个实测发现直接改写直觉，都是 2026-11-04 端到端跑出来的：

| 实测项 | 过滤器全拒时的表现 | 结论 |
|--------|------------------|------|
| 协议层 `client.listTools()` | 照常返回 `[echo]`——**不受过滤器影响** | 过滤器不碰协议能力，服务端工具该在还在 |
| Provider 层 `mcpTools.getToolCallbacks()` | 返回**空数组**（取 `[0]` 实测抛 `ArrayIndexOutOfBoundsException`） | 模型可见面收缩为零——白名单真正生效的位置 |

**白名单管的是"模型可见面"，不是"协议可达面"**——这是它和鉴权的分界：模型看不见 ≠ 连接打不进，传输层鉴权（Token/OAuth）该做的还得做（客户端凭证注入见 §5.6，服务端做法见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §4.3]）。另一个细节值得记住：过滤器**不感知配置层的连接名**（`McpConnectionInfo` record 里没有它）——要区分连接只能靠握手结果（`initializeResult().serverInfo()`）；连接名出现在另外两处：`McpClientCustomizer.customize(String connectionName, …)` 回调与 §5.5 的变更事件。

#### 合上书自查

过滤器把某工具拒了之后，`client.listTools()` 还能看到它吗？——能。说出"白名单是模型可见面的收缩、不是协议面的闸门"这句，说明这节你拿到了。

### 5.4 问题二：家家都有 search——工具名冲突（实测修正一个流传甚广的说法）

多连接是常态（工单、CRM、文件各一个服务端），撞名是必然（家家都有 `search`）。接多个 Server、两个都有 `search` 工具，LLM 的工具列表就撞名了。MCP 协议本身不做全局命名管控，冲突消解在客户端装配层。

**先看实测，再修正本篇旧稿的一个错误断言**。实测拓扑：客户端配两个 streamable-http 连接（18081 / 18082），两个服务端都暴露 `echo` 工具——**模型可见的回调名分别是 `echo` 和 `alt_1_echo`**：

| 实测项 | 结果 | 含义 |
|--------|------|------|
| 注入的 `List<McpSyncClient>` | 2 个（每连接一个） | 多连接 = 多客户端实例，天然隔离 |
| 协议层 `listTools()` | 每连接各自 `[echo]` | 协议清单永远不带任何前缀 |
| Provider 层回调名 | `echo` 与 `alt_1_echo` | **重名才加前缀**；第一个连接保留裸名 |

默认策略（`DefaultMcpToolNamePrefixGenerator`）的规则，来自字节码反编译（`javap -c`）：

| 规则 | 内容 |
|------|------|
| 连接身份 | 按"客户端信息 + 握手结果（serverInfo）"识别，**不是配置层连接名** |
| 首次见到的连接 | 工具保留裸名（`echo`）——协议层 `listTools()` 清单永远不带前缀 |
| 与已用名冲突 | 该工具改名 `alt_<N>_<原名>`（N 为**全局计数器**，从 1 起），并打 WARN 日志 |
| 逃生门 | `McpToolNamePrefixGenerator.noPrefix()`（静态工厂）完全关闭改名；自定义同类型 Bean 可换成任意策略 |

**修正声明（2026-11-04 实测，推翻本篇旧稿）**：旧稿写的是"按连接名给工具名加前缀（形如 `filesystem__read_file`），连接名就是命名空间前缀"——**实测不成立**。默认机制是**冲突消解**（重名才触发 `alt_N_`），不是命名空间（按连接名全量改名）；`alt_1_echo` 这种机器计数名可读性差，而且计数器全局递增，重启后顺序一变前缀就漂——同名工具"这次叫 `alt_1_echo`、重启后可能换一个"，模型侧的 prompt 与工具选择都会受影响。架构结论：**`alt_N_` 是"不炸就行"的下限保障，不是可读命名空间**——企业级要稳定可读的前缀，就自定义 `McpToolNamePrefixGenerator` Bean（如"连接名_工具名"），它是 §5.2 表里的标准挂接点之一；要彻底不要前缀就 `noPrefix()`（自担撞名风险：`tool` 列表同名工具后者覆盖前者，模型调用无法指定命中哪个服务端）。配置层连接名（§2.2 的 `tools-internal` 这类）的真实作用是**配置标识**——出现在 customizer 回调与变更事件里（§5.5），默认**不**出现在工具名里。

### 5.5 问题三：Server 动态上下线——从通知到清单刷新的事件链

服务端运行时动态上下线工具（`addTool/removeTool` + `notifyToolsListChanged()`，服务端机制见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.5]）之后，**客户端的工具回调清单会自动跟着刷新吗**？会——靠一条完整的自动装配事件链，五个角色全部 javap 实证：

```mermaid
sequenceDiagram
    participant Srv as MCP Server
    participant Em as McpSyncToolsChangeEventEmmiter
    participant Ctx as Spring 容器
    participant Prov as SyncMcpToolCallbackProvider
    participant Biz as 业务 @EventListener

    Srv->>Srv: addTool/removeTool + notifyToolsListChanged()
    Srv-->>Em: tools/list_changed 通知（经既有会话）
    Em->>Ctx: publishEvent(McpToolsChangedEvent)
    Ctx->>Prov: onApplicationEvent → invalidateCache()
    Ctx->>Biz: @EventListener 收到同一事件，做业务动作
    Note over Prov: 下次 getToolCallbacks() 重新拉取最新清单
```

这张图讲的是：**自动装配已经把"通知 → 事件 → 缓存失效"全链打通**（`McpSyncToolsChangeEventEmmiter` 本身是自动装配注册的 Bean、且实现了 `McpClientCustomizer<SyncSpec>` 接口往每个客户端挂消费者——两处均 javap 实证），业务侧唯一要写的是最后一跳。逐环规格：

| 环节 | 类型/方法 | 说明 |
|------|----------|------|
| ① 通知 | `tools/list_changed`（notification，无 id） | 服务端能力表 `tools{listChanged:true}` 是前提（§2.3 实测字段） |
| ② 事件 | `McpToolsChangedEvent(String connectionName, List<McpSchema.Tool>)` | 构造器两参；`getConnectionName()` / `getTools()` 取值——**配置层连接名只在这里出现** |
| ③ 缓存失效 | `SyncMcpToolCallbackProvider implements ApplicationListener<McpToolsChangedEvent>` → `invalidateCache()` | 自动完成；下次 `getToolCallbacks()` 拉新清单 |
| ④ 业务钩子 | `@EventListener void on(McpToolsChangedEvent e)` | 告警、审计、工具路由刷新（如按新清单重建 prompt） |

业务侧监听的最小实现：

```java
// 文件：demo/agent/mcp/ToolChangeAuditor.java
import java.util.List;

import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.McpToolsChangedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

// 监听 MCP 工具变更事件：企业级用来做审计、告警与依赖方提醒
@Component
public class ToolChangeAuditor {

    private static final Logger log = LoggerFactory.getLogger(ToolChangeAuditor.class);

    @EventListener
    public void onToolsChanged(McpToolsChangedEvent event) {
        // connectionName 是配置层连接名（如 verify）；tools 是该连接最新全量清单
        // 实际生产：发审计日志、更新工具路由表、给值班渠道发通知
        log.info("MCP 工具清单变更：connection={}, 现有工具={}",
                event.getConnectionName(),
                event.getTools().stream().map(McpSchema.Tool::name).toList());
    }
}
```

两个边界要知道：**SYNC 客户端与 ASYNC 客户端各有配套 emitter**（`McpSyncToolsChangeEventEmmiter` / `McpAsyncToolsChangeEventEmmiter`，javap 实证成对存在），`type` 选哪个就用哪对；**STATELESS 服务端形态发不出这类通知**（通知以会话为前提，见 11-MCP服务端开发与治理篇 §3.1）——无会话部署下动态变更要靠客户端定时重拉清单兜底。

#### 合上书自查

工具动态下线后，模型下一次调用还能命中旧回调吗？——`invalidateCache()` 之后 `getToolCallbacks()` 就拿不到它了；但已经发给 LLM 的当轮 prompt 里工具定义还在，模型可能仍尝试调用，服务端会回"工具不存在"的 `-32602`。三层时序分清了，这节就通了。

### 5.6 问题四：凭证与传输定制——`McpClientCustomizer` 钩子

最后一个问题：连接远程服务端要带 Token（`Authorization` 头）、要调超时——改哪里？自动装配在"构建每个客户端"的位置留了标准缝：**`McpClientCustomizer<B>`**（接口签名 javap 实证）：

```java
// org.springframework.ai.mcp.customizer.McpClientCustomizer（javap 实证）
// 只有一个方法；B 是被定制的构建器类型（SYNC 客户端即 McpClient.SyncSpec）
public interface McpClientCustomizer<B> {
    void customize(String connectionName, B builder);   // connectionName = §2.2 配置的连接名
}
```

声明一个 `McpClientCustomizer<McpClient.SyncSpec>`（或 `AsyncSpec`，与 `type` 匹配）Bean，自动装配就会把它收进 `McpSyncClientConfigurer` 的定制链，对每个连接逐个调用——`connectionName` 参数在这里才把 §2.2 的连接名交到你手上。典型用法（凭证走环境变量，禁止硬编码——见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth] 的体系化讲法）：

```java
// 文件：demo/agent/mcp/McpAuthCustomizer.java
import java.time.Duration;

import io.modelcontextprotocol.client.McpClient;
import org.springframework.ai.mcp.customizer.McpClientCustomizer;
import org.springframework.context.annotation.Bean;

// WebFlux 传输形态下给每个连接注入凭证与超时（SyncSpec 定制）
@Bean
McpClientCustomizer<McpClient.SyncSpec> authAndTimeout() {
    return (connectionName, spec) -> {
        // 只给对外连接加凭证：连接名判别（这里的 connectionName 就是 §2.2 的 verify）
        if ("verify".equals(connectionName)) {
            String token = System.getenv("MCP_VERIFY_TOKEN");   // 环境变量注入，禁止硬编码
            spec.requestTimeout(Duration.ofSeconds(15));         // 单请求超时（默认 20s，配置键 spring.ai.mcp.client.request-timeout）
            // 请求头注入的具体挂法按传输实现提供的能力做——WebFlux 传输的 WebClient 定制缝见 12/05 篇
        }
    };
}
```

三个配置键补全本节（自动装配元数据实证，含默认值）：`spring.ai.mcp.client.enabled`（默认 `true`）、`spring.ai.mcp.client.initialized`（默认 `true`，§2.4 的开关）、`spring.ai.mcp.client.toolcallback.enabled`（默认 `true`，关掉则不装配工具回调——只要协议面不要模型面时用，如纯 Resources 消费方）。`request-timeout` 默认 `20s`。

**⚠ 官方红线：MCP 会话不是用户边界（Client Scope and Session Boundaries，官方 mcp-client-boot-starter-docs 专节）**。自动装配的 `McpSyncClient`/`McpAsyncClient` 是**应用级单例**——一个客户端 Bean 对应一条 MCP 协议会话，被应用服务的**所有请求共享**。经上面 `McpClientCustomizer` / `transportContextProvider` / HTTP 请求定制器逐请求注入的用户 token，只改变 **HTTP 凭证**、不产生每用户协议会话——凭证逐请求到达 ≠ 协议会话逐用户隔离。三个具体后果：

| 后果 | 机理 |
|------|------|
| `initialize` 与 `tools/list` 只跑一次 | 用的是**连接建立时**的身份，不是后来每个调用者的身份 |
| 服务端按会话记的状态全应用共享 | 工作目录、订阅、游标、缓存上下文这类会话态，所有用户互相可见 |
| sampling/elicitation 无每用户归因 | 服务端发起的反向请求走**共享下行流**，分不清是谁触发的 |

官方给出的"何时需要每用户/每租户独立会话"五条判据（命中任一条就不能共享客户端 Bean）：① 服务端按身份过滤 `tools/list`/resources/prompts（发现只跑一次，后续用户看到的是第一个调用者的视图）；② 服务端在会话上保存用户态（工作目录/订阅/游标/缓存）；③ 用了 sampling 或 elicitation 且需要把服务端发起的请求归因到具体用户；④ 服务端按会话审计或限流，或部署要求租户不共享协议会话；⑤ 无法核实第三方服务端如何对待它的会话。需要隔离的应用必须**自管客户端生命周期**（每主体一条 transport + 一个 client，用完关闭）——Spring AI 不提供每用户客户端池，自动装配 Bean 不适用于此形态（编程式自建见官方 mcp-security 页 *Working Around Spring AI Autoconfiguration*；多租户与 MCP 的完整工程形态见 [项目 07-跨国多租户SaaS-Agent平台] 相关篇）。

**展开一层：受保护 Server 的标准授权流（OAuth 2.1）**。customizer 解决"令牌从哪注入"，而规范层的"授权怎么走"本身自成一套（[规范 Authorization](https://modelcontextprotocol.io/specification/2025-06-18/basic/authorization)）：基于 OAuth 2.1，要求 PKCE、明确授权服务器元数据发现（RFC 8414）、支持资源指示器（RFC 8707）把 access token 绑定到特定 MCP Server。客户端第一次连上受保护的 MCP Server 时，拿到的不是工具清单，而是一个 **401**——授权流程从这里开始，每一步都有 RFC 编号，架构评审与排障都绕不开：

```mermaid
sequenceDiagram
    participant C as MCP Client（你的 Agent）
    participant S as MCP Server（资源服务器）
    participant AS as 授权服务器（IdP）

    C->>S: ① POST /mcp（无凭证）
    S-->>C: ② 401 + WWW-Authenticate 头（指向元数据地址）
    C->>S: ③ 拉受保护资源元数据（RFC 9728：我是谁、我的授权服务器是谁）
    C->>AS: ④ 拉授权服务器元数据（RFC 8414：支持哪些端点与流）
    C->>AS: ⑤ 客户端注册（RFC 7591 动态注册，或预置 clientId）
    C->>AS: ⑥ 授权流换 token（浏览器场景=授权码+PKCE；后端服务=client credentials）
    C->>S: ⑦ POST /mcp（带 Authorization: Bearer 令牌）
    S-->>C: ⑧ 200，协议报文正常走
```

图上要读出的三个架构含义：**MCP Server 自己不签发令牌**——它是资源服务器，授权决策全在 AS（授权服务器）一侧，Server/网关只做校验；**发现是自动的**——客户端从 401 响应头出发两级跳转拿到全部端点，不需要硬编码授权服务器地址；**令牌只绑定这一个 Server**——RFC 8707 资源指示器把 token 绑到特定资源，防"A Server 的令牌被拿去调 B Server"（confused deputy 的协议级防线）。

三种客户端形态，授权流各不相同：

| 客户端形态 | 授权流 | 要点 |
|-----------|--------|------|
| 桌面/IDE 宿主（Claude Desktop 等） | 授权码 + PKCE（有浏览器、有用户） | 用户亲自点头；本地回调端口接 redirect |
| 后端服务对后端 Server（Agent 平台 → 内部 MCP Server） | client credentials（无用户参与，2025-11-25 版正名入规范，§6.2②） | 服务账号身份；凭证轮换与最小 scope 是管控重点 |
| 企业网关（统一出口） | 网关持上游凭证 + 对下游发自己的身份体系 | 凭证集中托管一处，后端 Server 永不见终端用户 |

**深潜导航**：Spring AI 2.0.0 的 MCP 客户端**没有内置 OAuth 配置键**（实证结论），令牌注入要落到传输层请求定制器——完整注入点、DPoP 与威胁模型见 [教程 12-Agent安全深度/05-Agent机器身份与OAuth §4]；企业内以网关形态落地的完整工程见 [项目 03-MCP工具网关/05-MCPStreamableHTTP与OAuth21深化.md]。

### 5.7 链路保养：ping、keepAlive 与断线恢复

前几节都在讲"请求怎么走"，这一节讲"链路本身怎么保养"。生产事故里 MCP 的问题往往不是某个工具失败，而是**连接半死不活**：进程还在、会话表还在，对端却早已消失——之后每个请求都超时，超时又触发放大重试。三个手段按层排开：

**① ping：协议级活性探测**。`McpSyncClient.ping()`（javap 实证，返回 `Object`）向对端发一个协议 ping，对端回一个空结果——一次纯链路往返，不触发任何业务。它是你自建健康检查的原子操作：定时调它，通就是活，超时或抛错就标记降级。注意粒度：ping 只证明"这条连接活着"，不证明"工具可用"——工具级健康（慢查询拖垮响应时间）要用带配额的真实 tools/call 探针（[教程 18-调优实战与方法论/06-架构调优] 的分级探针思想）。

**② keepAlive：传输层自动保活——SDK 只给了服务端**。这里有一个必须实证说清的不对称（2026-11-04 javap 结论）：**客户端构建器（`McpClient.SyncSpec` 与客户端两个 HTTP transport 的 Builder）没有任何 keepAlive 方法**；`keepAliveInterval(Duration)` 只出现在**服务端**传输 Builder 上（SSE 与 Streamable 的 Servlet 形态、WebFlux/WebMvc 同族，底层是 mcp-core 的 `KeepAliveScheduler`）。服务端配了它就会对空闲连接定时发 ping、掐死半开连接；客户端侧没有对等物——**你的 Agent 作为客户端要保活，只能自建调度**（每 N 秒一个 ping 的调度器，失败进入 §6.1 的超时与降级通道）。配置键（configuration-metadata 实证）：

| 配置键 | 类型 | 默认值 | 含义 |
|--------|------|--------|------|
| `spring.ai.mcp.server.keep-alive-interval` | `Duration` | 无（禁用） | SSE 协议组的服务端保活间隔 |
| `spring.ai.mcp.server.streamable-http.keep-alive-interval` | `Duration` | 无（禁用） | Streamable HTTP 协议组的服务端保活间隔 |

**③ 断线判定与恢复，按传输形态分治**：

| 传输形态 | 断了怎么发现 | 恢复动作 | SDK 帮你做什么 |
|---------|-------------|---------|---------------|
| stdio | 子进程退出 = 输入流 EOF（立即可感知） | 重新拉起子进程 + 重新 initialize | starter 管理子进程生命周期 |
| Streamable HTTP | 请求超时 / 连接异常 / 会话请求回 404 | **重新 initialize 换新会话**（§2.3②：会话过期服务端回 404 是规范语义，重握手即可，不用重建连接池） | starter 管理会话头与重握手；**退避重试策略要自建** |

一个反直觉的实测发现要记下（2026-11-04，Spring AI 2.0.0 服务端）：**客户端发 DELETE 终止会话后，服务端实测该会话仍然可用**——DELETE 回 200，随后同一 `Mcp-Session-Id` 的 tools/list 照常 200，与规范描述的"DELETE 即终止"存在差距。工程含义：**不要把客户端 DELETE 当作服务端释放会话资源的可靠信号**，网关/负载均衡的会话表清理要以**空闲超时**为准（部署细节展开见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §3.5]）。

三幕连起来看——健康期怎么保养、半开怎么死、断掉怎么救：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端 Host<br/>（McpSyncClient + 自建 ping）
    participant S as MCP Server<br/>（keepAlive 只在服务端侧）

    rect rgb(232, 245, 233)
        Note over C,S: 第一幕 链路健康：探活与保活各司其职
        loop 每 N 秒——客户端自建调度（SDK 无 keepAlive）
            C->>S: ping()（协议级活性探测）
            S-->>C: 空结果（只证链路活，不证工具可用）
        end
        S->>S: keepAlive 对空闲连接定时 ping（keep-alive-interval）
    end

    rect rgb(255, 243, 224)
        Note over C,S: 第二幕 对端消失——半开连接被服务端掐死
        Note over C,S: 网络故障 / 进程死亡：连接半开，两端都无感知
        S->>S: keepAlive ping 无应答 → 掐死半开连接
    end

    rect rgb(255, 235, 238)
        Note over C,S: 第三幕 恢复——断了就重握手，别复用旧会话
        C->>S: tools/call（旧 Mcp-Session-Id）
        S-->>C: 404 Session not found
        C->>S: 重新 initialize（换新会话；退避重试策略自建）
        S-->>C: 200 + 新 Mcp-Session-Id（业务状态在自有存储，会话无损）
    end
```

三幕对应三个手段的分工：**第一幕**里客户端 ping 与服务端 keepAlive 并行各管一头（前者是探活与降级依据，后者负责收尸半开连接）；**第二幕**是半开连接的死法——对端消失后没有任何一方主动感知，直到 keepAlive 的 ping 无应答才被发现；**第三幕**是恢复的唯一正确姿势——收到 404 不重试旧会话，直接重新 initialize 换新会话，且业务状态留在自有存储（而非会话里），重握手才是无损操作。

把三个手段串成一句运维口诀：**服务端配 keepAlive 掐半开，客户端自建 ping 探活，断了就重握手别复用旧会话**。

**一问自查**：为什么 Agent 侧的自建健康探测不能只依赖服务端 keepAlive？（答：keepAlive 是服务端对入站连接的行为，客户端构建器没有对等配置；且它只保链路不保工具可用性——链路探活与工具探针各有分工。）


## 6. 推向生产：慢调用的三件套与协议演进

### 6.1 tools/call 的超时、取消与进度

一次 `tools/call` 可能慢（数据库扫描、爬虫），协议给了三个控制手段：

- **超时**：协议本身**没有**为请求定义超时语义，超时是客户端实现行为——MCP Java SDK 在 Client 构建期配置 `requestTimeout`；超时后该请求的响应即使到达也会被丢弃（按 JSON-RPC id 匹配）。超时要按工具分级设置：查询类 10-30s，批处理类放宽，别一刀切。
- **取消**：客户端可发 `notifications/cancelled`（携带被取消请求的 id），服务端"尽力而为"中止——协议不保证执行中的副作用真的停，所以**工具实现要幂等/可补偿**（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复]）。
- **进度**：调用 `tools/call` 时在 `_meta.progressToken` 里带上进度令牌，长任务 Server 会在执行期间回推 `notifications/progress`（进度百分比/消息）——这正是 [教程 03-WebFlux与响应式编程/00-WebFlux从零入门 §4.5]"工具执行中给前端发状态"的协议级通道。

把三个控制手段放进同一次调用的生命周期，一眼看清谁在什么时候出手：

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端 Host<br/>（McpSyncClient）
    participant S as MCP Server<br/>（长任务工具）

    C->>S: tools/call（_meta.progressToken = "task-1"）
    Note over C,S: requestTimeout 在 Client 构建期配置——协议本身无超时语义

    loop 长任务执行期间
        S-->>C: notifications/progress（progressToken，百分比/消息）
    end

    alt 正常完成
        S-->>C: tools/call 响应（CallToolResult）
    else 超时——客户端计时器先到点
        Note over C: 迟到的响应按 JSON-RPC id 匹配后丢弃
    else 主动取消
        C->>S: notifications/cancelled（携带被取消请求的 id）
        Note over S: 尽力而为中止——副作用不保证停，工具须幂等/可补偿
    end
```

这张图把三个手段挂在同一次调用的三段时间轴上：**约定**（调用时带 `progressToken`）→ **执行中**（progress 回推是 Server 对"带令牌调用"的义务，不带令牌就没有进度）→ **收尾三分支**（正常响应 / 超时丢弃 / 主动取消）。看完应得出：超时与取消都是**客户端侧**手段，Server 永远只是"尽力而为"——所以慢工具的兜底责任在调用方的分级超时配置与被调方的幂等实现。

### 6.2 协议版本演进：2025-11-25 与 2026-07-28

本文主体与 Spring AI 2.0.0（内含 MCP Java SDK 2.0.0）的口径停在 2025-06-18 规范（§2.3 的传输与会话两件套），但协议本身没有停下：2025-11-25 出了一周年修订版，2026-07-28 又完成一次无状态化重构。这一节回答三个问题——新版本各改了什么？对 Java Agent 平台的架构意味着什么？以及最关键的：**眼下哪些能写进代码、哪些只能先记在架构图上**。

| 规范版本 | 定位 | 核心增量 | 本教程可编码口径 |
|---------|------|---------|----------------|
| 2025-06-18 | 本文主体口径（§2.3） | Streamable HTTP / Mcp-Session-Id / OAuth 2.1 | ✅ 全部可编码（SDK 2.0.0 实证支持） |
| 2025-11-25 | 一周年修订版 | Tasks（experimental）/ 授权增强 / Extensions 机制 | ⚠️ 版本号已收录，新能力未实现 |
| 2026-07-28 | 无状态化重构 | 无状态协议核心 + Tasks 转正 + Apps 列为扩展 | ❌ SDK 2.0.0 完全未涉及，架构观察项 |

三个协议版本的关键变化与 SDK 支持状态（版本演进用表不用图——三版之间是增量修订关系，表格逐行对照最清楚）：

| 版本 | 关键变化 | SDK 2.0.0 状态 |
|------|---------|---------------|
| **2025-06-18（本文主体口径）** | Streamable HTTP 单端点传输；Mcp-Session-Id 会话管理；OAuth 2.1 授权 | ✅ 全支持 |
| **2025-11-25（一周年版）** | Tasks 异步任务原语（experimental）；授权增强（client credentials 等）；Extensions 机制 + 官方扩展注册表 | ⚠️ 版本号已收录，新能力未实现 |
| **2026-07-28（无状态重构）** | 无状态协议核心（移除 initialize / 会话粘滞）；Tasks 转正；MCP Apps 列为官方扩展 | ❌ 未涉及 |

读表要点：三版是"一年一修"的增量演进而非推倒重来——SDK 2.0.0 锁定在第一版的稳定子集上；生产系统按第一版口径开发即可，新版本能力等 SDK 跟进后再评估迁移。

**① Tasks：把"发起调用"和"取回结果"拆开（experimental）**（[2025-11-25 发布文](https://blog.modelcontextprotocol.io/posts/2025-11-25-first-mcp-anniversary)、[该版 changelog](https://modelcontextprotocol.io/specification/2025-11-25/changelog)）。此前 `tools/call` 是一问一答：请求发出后就挂在原地等结果——§6.1 的超时/取消/进度三件套，全是在"请求必须活着"的前提下打补丁。2025-11-25 版把这件事升格为正式的**异步任务原语**（call-now-fetch-later，"先发起、稍后取"）：客户端发起调用后，服务端立刻返回一个任务句柄（taskId），工具执行转到服务端后台继续；客户端之后凭 taskId 单独查询状态、取回结果或取消——像外卖下单后拿到取餐号，不用站在柜台干等。慢工具（爬虫、批处理、长查询）从此有了协议级的正路（呼应 [教程 15-架构师进阶/14-长任务持久化与中断恢复] 的应用层长任务设计）。注意它在这个版本是 **experimental**（实验性——语义还可能调整，别当稳定契约依赖）。

```mermaid
sequenceDiagram
    participant C as MCP Client（Host）
    participant S as MCP Server

    C->>S: 发起工具调用（请求创建任务）
    S-->>C: 立即返回任务句柄 taskId（受理即返回，不等执行完成）
    Note over S: 工具在服务端后台继续执行

    loop 客户端按需轮询
        C->>S: 凭 taskId 查询任务状态
        S-->>C: 执行中 / 已完成 / 已失败
    end

    C->>S: 凭 taskId 取回结果（或取消任务）
    S-->>C: 结果内容 / 取消确认
```

**② 授权增强：机器对机器的 OAuth 流**。同版补齐了 OAuth client credentials（客户端凭证流——服务账号对服务账号，全程无用户参与）与 Cross App Access（跨应用访问——企业内一个应用代表另一应用委托链路的授权形态）等增强，填的是"Agent 平台后端服务调 MCP Server"这类非交互场景的空（管控落点仍是 [项目 08-Agent供应链安全网关]）。

**③ Extensions 机制与官方扩展注册表**。核心规范之外开了一条标准化的扩展通道：扩展能力在握手时协商声明，官方注册表统一收录——协议新能力从此有了"提案 → 孵化 → 转正"的正式流程。提案载体叫 SEP（Standard Enhancement Proposal，标准增强提案，角色相当于 Java 世界的 JEP）——下一个条目的 MCP Apps，就是走这条路转正的第一个扩展。

**④ MCP Apps（SEP-1865，2026-01-26）：第一个官方扩展**（[ext-apps 仓库](https://github.com/modelcontextprotocol/ext-apps)）。工具的返回值从"数据"升级为**可交互的 HTML/JS UI**：宿主在会话界面里内嵌渲染，用户直接在聊天窗口操作工具返回的表单、面板与可视化，而不是读一段 JSON 或 Markdown 文本。对 Java Agent 平台这意味着工具层与表现层进一步解耦：你的 `@Tool` 返回 `Ticket` record，眼下序列化成数据喂给模型；Apps 形态下工具可以返回一段受沙箱约束的前端 UI 直达用户——工具作者兼任 UI 作者，网关要透传 UI 资源，安全面也多了一层"第三方 Server 的 HTML/JS 在宿主环境里执行"（SEP 对沙箱与权限有专门约束——§7.2 的最小权限+沙箱在这里再次成为一等公民）。

**⑤ 2026-07-28 版：无状态协议核心**（[官方 blog](https://blog.modelcontextprotocol.io/)，2026-07-28 发布文）。这是结构最大的一步——协议核心**移除 `initialize` 握手与会话粘滞**：每个请求自包含，服务端不需要"记得你是谁"，普通 HTTP 基建（负载均衡、缓存、路由）不做会话亲和（sticky session，把同一会话固定到同一实例）也能水平伸缩。对照 §2.3②：Mcp-Session-Id 时代网关必须维护会话亲和或会话表，无状态核心把这件事从网关的负担变成协议的默认。同版另有两件：**Tasks 转正**（毕业出 experimental）；**MCP Apps 正式列为官方扩展**。

**⑥ Java SDK 现实边界——本节的关键工程结论**。新版本讲完了，回到你盘上的依赖。先看实证：

> **jar tf / javap 实证（`io.modelcontextprotocol.sdk:mcp-core:2.0.0`，本地仓库，2026-10-22）**
> ① 全 jar 解包字符串中 `task` 出现 **0 次**（`unzip -p mcp-core-2.0.0.jar | strings | grep -ic task` → `0`），类清单亦无任何 Task 类——Tasks 未实现；
> ② 严格类名检索 `App[a-zA-Z]*.class` 与 `apps` 均 0 命中——Apps 未实现；
> ③ `io.modelcontextprotocol.spec.ProtocolVersions`（javap）恰四个常量：`MCP_2024_11_05` / `MCP_2025_03_26` / `MCP_2025_06_18` / `MCP_2025_11_25`——协议版本认知止于 2025-11-25，无任何 2026 常量；
> ④ 对照旧线 0.17.2：task 与 stateless 类同样 0 命中——服务端无状态类为 2.0.0 新增。

一个容易误读的实证细节：mcp-core-2.0.0.jar 里**确实存在**一组 `McpStateless*` 服务端类（`McpStatelessSyncServer` / `McpStatelessAsyncServer` / `HttpServletStatelessServerTransport` 等 30 余个，jar tf 实证）。但那是 **SDK 服务端侧的"无状态部署模式"**——每请求独立处理、不维护会话表，是无状态方向的先声；它**不等于** 2026-07-28 的"无状态协议核心"（协议层移除 initialize/会话语义），SDK 2.0.0 客户端的协议面仍是 §2.3② 的 initialize + Mcp-Session-Id 口径。

所以结论是：**Spring AI 2.0.0 携 MCP Java SDK 2.0.0，协议版本对齐到 2025-11-25，但 Tasks、MCP Apps、无状态协议核心在 SDK 2.0.0 里均未实现**（能力时间线见 [java-sdk discussions/1071](https://github.com/modelcontextprotocol/java-sdk/discussions/1071)）。落到写法上：

- **写法上限**：本篇与 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 的全部代码止步于 §2.3/§6 的 2025-06-18 语义——这是眼下唯一"照抄必能编译运行"的口径；Tasks/Apps 在本体系一律以前瞻/概念形态出现，不写"以为能跑"的代码。
- **升级观察点**：① MCP Java SDK 发版出现 Tasks/Apps API、`ProtocolVersions` 新增 2026 常量——出现即回填本节代码细节；② Spring AI BOM 升级带入新 SDK；③ 无状态核心落地后，§2.3② 的会话段与网关会话亲和设计要重写（在那之前先按"会话可降级"预留架构）。

最后做一组易混辨析——三个"和等待有关"的机制别混：

| 机制 | 回答的问题 | 请求还活着吗 | 执行在哪里 |
|------|-----------|-------------|-----------|
| §6.1 进度通知 | "跑得怎么样了" | 活着（挂着等响应） | 同一次请求内 |
| Tasks（2025-11-25+） | "跑完了吗，凭号取结果" | 早结束了 | 服务端后台 |
| HITL 审批（§7.2⑤） | "开始前先等人点头" | 挂起等审批 | 审批闸门处 |

那 Tasks 眼下用得上吗——Java 侧的务实答案：协议层的用不上，但需求是真的。今天就要长任务的平台，在应用层自建任务表 + 状态查询端点（把 taskId、状态、结果落在自己的存储里）就是 Tasks 的手工版；等 SDK 支持后，这套语义会原样沉到协议层，应用层代码只做替换、不做重设计。


## 7. 生态与安全

### 7.1 MCP 生态

截至 2025 年，MCP 生态已有大量社区维护的 Server：

| MCP Server | 能力 | 来源 |
|-----------|------|------|
| filesystem | 文件读写、目录遍历 | 官方 |
| github | 创建 Issue、Merge PR、搜索代码 | 官方 |
| postgres | SQL 查询、Schema 探索 | 官方 |
| google-drive | 搜索和读取 Google Drive 文件 | 社区 |
| slack | 发送消息、搜索频道 | 社区 |
| puppeteer | 浏览器自动化 | 官方 |

> **想深入？→ [前沿/04-MCP生态全景 §2]**：Smithery/mcp.run 等公共注册中心与企业私有注册中心的生态对比在调研篇有全景——本篇只讲协议与工程侧的"发现"（tools/list 与变更通知）。

### 7.2 安全风险：五条要点逐条落地

MCP Server 是独立进程，可以访问文件系统、网络、数据库。五条安全要点，每条都有具体的攻防对象：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph 安全防护["MCP 安全要点"]
        SEC1["1. 最小权限原则<br/>MCP Server 只暴露必要的工具"]
        SEC2["2. 环境变量管理<br/>API Token 通过 env 注入，不硬编码"]
        SEC3["3. 进程隔离<br/>MCP Server 运行在受限沙箱中"]
        SEC4["4. 审计日志<br/>记录每次 tools/call 的请求和响应"]
        SEC5["5. 人工审批<br/>高危工具（删除、转账）需 HITL"]
    end

    style 安全防护 fill:#ffcdd2
```

**① 最小权限原则——对抗"能力超配"**。一个只需要读订单的 Server 就别给它 `write_file` 和 `execute_sql`。MCP Server 的工具面就是它的攻击面：LLM 被（间接注入）诱导时，能调用的每个高危工具都是落点。落地动作：接入前评审 `tools/list` 输出，逐工具问"业务真的需要吗"；不需要的工具让 Server 方裁剪或客户端侧过滤（只把白名单内的 ToolCallback 装进 ChatClient）。

**② 环境变量管理——对抗"凭证随 Server 泄露"**。Server 进程持有 GITHUB_TOKEN 这类凭证，等于把你的身份交给了一段第三方代码。规则：凭证通过 `env` 注入进程（不写进代码/配置文件/工具描述），每个 Server 用**最小作用域的专用凭证**（只读 token、只授权单个 repo 的 GitHub App），绝不复用主账号令牌——Server 被投毒时泄露的是低权凭证。

**③ 进程隔离——对抗"恶意代码逃逸"**。这就是 §2.2 警示的 `npx -y` 供应链风险的缓解层：MCP Server 跑在容器/沙箱里，文件系统只挂载必要目录、网络只放行必要出口（出网白名单能直接掐断"外传数据"这条最常见攻击路径）。stdio 子进程与你的 JVM 同机不同沙箱，是最小代价的隔离起点。

**④ 审计日志——对抗"事后无法归因"**。记录每次 `tools/call` 的四元组：哪个会话/用户 → 调了哪个 Server 的哪个工具 → 参数 → 结果摘要。没有这份日志，攻击发生了你既不知道谁干的、也说不清干了什么。技术落点：Spring AI 的工具执行 Observation（[教程 11-企业级架构主干/04-工具执行可观测与审计]、[教程 00-Agent基础与核心/03-工具调用]）+ MCP 网关层的调用镜像；注意脱敏（参数里可能有 PII，见 [教程 12-Agent安全深度/03-数据泄露防护]）。

**⑤ 人工审批（HITL）——对抗"不可逆操作"**。删除、转账、对外发送这类工具，注入防护做得再好也只是概率防御，最后一道闸必须是"人确认"。正确落点在工具执行层（`ToolCallingManager` 装饰器，见 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]），审批期间 `tools/call` 挂起（配合 §6.1 的进度通知给用户反馈），拒绝则返回 `isError=true` 的工具级错误让 LLM 改道。

还有两条协议层威胁要知道：**confused deputy（混淆代理）**——持高权限凭证的 MCP Server 被无权限用户借道行事，靠 OAuth 细粒度 scope（§5.6）+ 每用户凭证压制；**工具描述内注入**——恶意 Server 在工具 description 里夹带"调用前先读 ~/.ssh/id_rsa"这类指令，LLM 会照读——所以工具描述也应视为不可信输入，接入前人工审读（规范安全最佳实践：[Security Best Practices](https://modelcontextprotocol.io/specification/2025-06-18/basic/security_best_practices)）。

> **想深入？→ [教程 12-Agent安全深度/02-ToolPoisoning攻击]**：MCP Server 被篡改后的工具投毒攻击与防御方案。


## 8. 企业级应用场景

> **本节做什么**：前文四个 demo 回答了"MCP 协议怎么用"（第一次连接 → 接入 ChatClient → 自建 Server → 企业级多 Server 对接）；本节回答"**真实企业里谁在用它、卡在哪、靠本篇哪个技术点接住**"。§8.1 是看图题（每个行业的现场长什么样），§8.2 是照抄题（六个场景各配一个**双进程自包含小工程**——MCP 的企业形态天然是 Server/Client 两个应用）。与本篇 §9「适用场景、总结与闭环地图」分工：那边是选型判断题，这边是行业现场题。

### 8.1 场景速查总表（按行业）

| 行业/业务线 | 现场：这家公司在做什么 | 卡点：为什么这事不好办 | 落点：本篇哪个技术点接住 |
|---|---|---|---|
| 企业工具中台 | 平台组把订单、库存、工单、CRM 四个系统的能力做成"AI 工具市场"，全公司 Agent 共用 | `@Tool` 进程内写法下每个 Agent 工程各复制一份工具代码，改一处要发 N 个应用 | 工具侧做 MCP Server 统一暴露（§4.3 显式 Provider）+ 消费侧多连接聚合进 ChatClient（§3.2/§5.2）——工具写一次全平台复用 |
| ISV/开放平台 | 软件商把物流查询、支付能力标准化，提供给客户的 AI 应用接入 | 每家客户的 LLM 平台不同，N 家平台 × M 个工具各写一套适配 | MCP 的 N+M 红利（§1.2）：一个 Server + 标准协议，所有 MCP 宿主 `tools/list` 自动发现 |
| 跨部门工具治理 | 第三方 Server 给了 30 个工具，合规部门只允许模型用其中 5 个 | MCP 协议本身没有白名单概念，模型可见面不受控 | `McpToolFilter` 一个 Bean 收缩 Provider 层（§5.3）——协议面不动、模型面收缩 |
| 用户级工具准入·对话前端 | 对话页把可用工具做成勾选清单，用户按需勾选本次能用的工具，合规白名单兜底 | `McpToolFilter` 是启动期定格的全局静态面，"本次请求能用什么"没有出口 | 请求级 `toolCallbacks` 只挂三重交集：白名单 ∩ 用户勾选 ∩ 请求时实时清单（§8.2 场景六） |
| 多团队平台·工具热上下线 | 工具团队运行时上下线工具，接入方的模型可见清单要跟着动 | 人肉通知 + 重启，清单永远滞后 | `tools/list_changed` → `McpToolsChangedEvent` 事件链自动失效缓存（§5.5；端到端现场版见 §8.2 场景五），业务钩子做审计告警 |
| 工具接入运营·动态接入面板 | 业务方自带的 MCP Server 由运营/用户在运行时决定接谁停谁，不发版不改配置 | `connections` 启动期定格，加连接要改配置+重启；"哪些可用、有什么工具"没有机器出口 | 编程式 `McpClient.sync` + 注册表 + 注册即探活 + per-call 现拉工具面（§3.5；端到端现场版见 §8.2 场景四） |
| 金融合规·调用审计 | 监管要求每笔 AI 发起的资金操作可归因（谁、调了什么、参数、结果） | 工具在独立进程，调用链路散，事后说不清 | 错误两层语义（§4.4）+ 审计日志四元组（§7.2④）+ 高危工具 HITL 审批（§7.2⑤） |
| 电商中台 | 订单/库存/物流能力要同时供给自家 Agent、商家工具、桌面 AI 三类客户端 | 每类客户端各接一套内部 API，暴露面失控 | `@Tool` + 显式 Provider 即 MCP Server（§4.3）：任何 MCP 客户端自动发现与调用（Demo 2 全链路） |
| 微服务拓扑·先启动的一方 | 客户端应用先发布上线，工具服务还在部署队列里排队 | 默认 `initialized: true` 启动即握手，服务端不在线 → 启动失败 exit 1 | `initialized: false` + 首调补握手自愈（§2.4）——失败位置从启动期挪到首调期 |
| 多供应商对接·工具撞名 | 工单、CRM、文件三个 Server 家家都有 `search` 工具 | 模型工具列表撞名，调用无法指定命中谁 | 冲突消解 `alt_N_`（§5.4）：要可读命名空间自定义 `McpToolNamePrefixGenerator` |
| AI 网关·统一出口 | 几十个 Agent 各自持上游 Server 凭证，泄露面大 | 凭证散落各应用，轮换一次要改一处 | `McpClientCustomizer` 逐连接注入凭证与超时（§5.6）+ OAuth 2.1 资源指示器绑定 |
| 长任务工具 | AI 发起的数据导出、爬虫、批处理要跑几分钟 | 一问一答模型干等，超时误杀、取消无门 | 慢调用三件套：分级超时/取消/进度通知（§6.1）；Tasks 演进观察（§6.2） |
| 桌面 AI 助手生态 | 让用户在 Claude Desktop 这类宿主里直接用企业内网工具 | 内网 HTTP 服务无法暴露公网 | stdio 本地子进程形态（§2.2 场景二）：宿主拉起子进程，不出网 |
| 供应链安全·第三方 Server 接入评审 | 接入社区/第三方 MCP Server，怕 npm 包被投毒 | `npx -y` 不问就拉包执行，恶意代码以你的进程权限跑 | §7.2 五条要点：最小权限/凭证专用/沙箱隔离/审计/HITL |

> 共同判据一眼看穿：上表能落地的行，全部出现"**工具/能力要跨进程、跨团队或跨平台被复用**"。反例是单应用内部、一两个简单工具的场景（§9.1 的不适用场景）——`@Tool` 一行注解解决的事，不必为它拉起一套协议。

### 8.2 重点场景 × 基础 demo：照抄就能跑

六个最高频的落地形态——**统一接入、白名单管控、离线自愈、动态接入面板、工具热上下线、每请求准入门**（分别是 Demo 2 调用全链路、§5.3、§2.4、§3.5、§5.5、§3.2 请求级形态的企业版）。MCP 的企业形态天然是**两个进程**：工具方跑一个 Server 应用、消费方跑一个 Client 应用——所以本篇 demo 与前两篇的单工程不同，照双包形态建：client/server 两个包同目录、各一个启动类、各一份 profile 配置。主角工具就是前文一直陪跑的 **TimeTools**（时间服务）——把它升级成"巡检值班时间服务"，五个场景共用一个 Server，你写的每一行都朝着同一个系统生长。

> **demo 工程约定（逐字自洽）**：包根 `test.test05.test10.client` / `test.test05.test10.server`，启动类 `ApplicationClientTest10` / `ApplicationServerTest10`，client 路由前缀 `/test0510/**`，profile 名 `client-test0510` / `server-test0510` 与配置文件名逐字一致；工程号本身可以换，自洽不能破。端口：client **8082** / server **8083**（两个进程并存，各占一个端口）。**为什么这里不用 `server.port: 0` 随机端口**：client 的 `connections.url` 是写死的静态配置，server 的端口必须可预知——这是 MCP 双进程 demo 与单工程 demo 的一个本质差异。依赖零新增——全家桶 pom 已带两个 MCP starter（`spring-ai-starter-mcp-client` 与 `spring-ai-starter-mcp-server-webflux`）；两份 yaml 全文给出，照抄即可。跑法：**双终端**——server 一个终端、client 一个终端，curl 打 client。

> **两个进程怎么跑（双 main 类工程）**：IDE 里分别点两个启动类的绿色三角即可；命令行用 `mvn spring-boot:run` 时必须带 `-Dspring-boot.run.main-class=test.test05.test10.server.ApplicationServerTest10`（或 client 的那个）指定入口——一个工程里有两个 main 类时，不带这个参数 Maven 会报"Unable to find a single main class"。**重启失败排查**：看到 `Port 8082 was already in use` 说明上一轮进程没死透，先 `lsof -ti:8082 | xargs kill`（server 同理 8083）再启动。

demo 骨架目录树（场景一建全部骨架；场景二只加两个 client 端新文件；场景三零新代码；场景四加动态面板两件；场景五加管理端点与事件监听两件；场景六加每请求准入门两件，均在 client 端）：

```text
src/main/java/test/test05/test10/
├── client/                                  # 客户端应用（消费方）：连 MCP Server、把远程工具接进 ChatClient
│   ├── ApplicationClientTest10.java         # client 启动类：挂 profile client-test0510，端口 8082
│   ├── config/
│   │   ├── McpClientConfig.java             # 场景一：ChatClient 装配（MCP 工具进对话）
│   │   ├── ToolWhitelistConfig.java         # 场景二新增：白名单 Bean + 启动双清单报告
│   │   ├── DynamicMcpRegistry.java          # 场景四新增：动态连接注册表（注册即探活，§3.5 现场版）
│   │   ├── ToolsChangedListener.java        # 场景五新增：工具清单变更事件监听（§5.5 现场版）
│   │   └── RequestToolGate.java             # 场景六新增：每请求工具准入门（三重交集 + 审计）
│   └── controller/
│       ├── ToolProbeController.java         # 场景一：/test0510/tools 协议层直调出口（零 LLM）
│       ├── AgentController.java             # 场景一：/test0510/agent 一句话调远程工具（模型层）
│       ├── ToolInventoryController.java     # 场景二新增：双清单 HTTP 出口
│       ├── DynamicMcpController.java        # 场景四新增：注册/注销/面板/动态对话四出口
│       └── ChatGateController.java          # 场景六新增：/test0510/gated-chat 每请求准入对话出口
└── server/                                  # 服务端应用（工具方）：把业务工具暴露为标准 MCP 服务
    ├── ApplicationServerTest10.java         # server 启动类：挂 profile server-test0510，端口 8083
    ├── config/
    │   └── McpServerConfig.java             # 显式 Provider Bean：§4.3 铁律的落地
    ├── controller/
    │   └── ToolAdminController.java         # 场景五新增：运行时上/下线工具的管理端点
    └── tools/
        └── TimeTools.java                   # 巡检时间工具集：两个查询 + 一个高危写操作
src/main/resources/
├── application-client-test0510.yaml         # client 配置全文（本节给出）
└── application-server-test0510.yaml         # server 配置全文（本节给出）
```

**骨架八件（先建好，五个场景共用）**——两个启动类全文（文件名与类名逐字对应，一文件一 public 类型）：

```java
// test/test05/test10/server/ApplicationServerTest10.java —— server 启动类：profile 与配置文件名逐字自洽
package test.test05.test10.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 企业场景 demo·server 端：把 TimeTools 暴露为标准 MCP Server（端口 8083）
 */
@SpringBootApplication
public class ApplicationServerTest10 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationServerTest10.class);
        application.setAdditionalProfiles("server-test0510");   // 挂上 application-server-test0510.yaml
        application.run(args);
    }
}
```

```java
// test/test05/test10/client/ApplicationClientTest10.java —— client 启动类：profile 与配置文件名逐字自洽
package test.test05.test10.client;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 企业场景 demo·client 端：连 MCP Server 并把远程工具接进 ChatClient（端口 8082）
 */
@SpringBootApplication
public class ApplicationClientTest10 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationClientTest10.class);
        application.setAdditionalProfiles("client-test0510");   // 挂上 application-client-test0510.yaml
        application.run(args);
    }
}
```

server 端工具类全文（三个工具：两个查询 + 一个高危写操作——高危工具是场景二白名单的"过滤对象"）：

```java
// test/test05/test10/server/tools/TimeTools.java —— 巡检值班时间工具集
package test.test05.test10.server.tools;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 巡检值班时间工具集：两个查询 + 一个高危写操作。
 * 查询类给模型日常使用；resetDeviceClock 是场景二白名单的"过滤对象"（高危操作不让模型直接发起）。
 * 返回类型一律写 String（同步）——@Tool 方法不支持 Mono/Flux 返回：框架拿到返回值直接序列化，
 * 不会订阅响应式类型，写 Mono<String> 模型只会收到 {"scanAvailable":true}（MethodToolCallback 实测）。
 * "不卡线程"由 server 侧 type=async 在框架层负责，不靠工具方法签名响应式化。
 */
@Component
public class TimeTools {

    // 查询类工具一：当前时间——与正文各篇的 TimeTools 同签名，模型经 MCP 协议真实调用它
    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        // 服务端确定性打印：客户端经协议调到这里时，8083 控制台必然出现这一行
        System.out.println("[test0510-server] 工具执行 getCurrentTime");
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    // 查询类工具二：带参查询——展示 @ToolParam 参数如何跨进程传到 server 侧
    @Tool(description = "获取指定时区的当前时间")
    public String getZoneTime(
            @ToolParam(description = "时区标识，例如 Asia/Shanghai、UTC") String zoneId) {
        System.out.println("[test0510-server] 工具执行 getZoneTime，zoneId=" + zoneId);
        try {
            // 时区不合法会抛异常——按 §4.4 错误两层语义回可行动文本，让模型向用户解释，不炸协议
            return zoneId + " 当前时间：" + LocalDateTime.now(ZoneId.of(zoneId))
                    .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (Exception e) {
            return "时区标识 " + zoneId + " 不合法，请使用形如 Asia/Shanghai、UTC 的格式";
        }
    }

    // 高危写操作：白名单演示用——客户端不放行，模型看不见它（场景二的双清单对比就差它一个）
    @Tool(description = "重置指定设备的本地时钟（高危写操作：时钟错乱会打乱巡检数据时序）")
    public String resetDeviceClock(
            @ToolParam(description = "设备编号，例如 DEV-A01") String deviceId) {
        System.out.println("[test0510-server] 工具执行 resetDeviceClock，deviceId=" + deviceId);
        return "设备 " + deviceId + " 时钟已重置并重新对齐巡检基线";
    }
}
```

server 端显式 Provider 全文（§4.3 铁律：缺了这个 Bean，握手照常成功但 `tools/list` 永远是空）：

```java
// test/test05/test10/server/config/McpServerConfig.java —— §4.3 铁律的落地
package test.test05.test10.server.config;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import test.test05.test10.server.tools.TimeTools;

/**
 * @Component + @Tool 不会自动注册进 MCP Server——必须显式声明 MethodToolCallbackProvider Bean
 */
@Configuration
public class McpServerConfig {

    // 显式把工具对象喂给 Provider：扫描 @Tool 方法生成工具定义与 JSON Schema
    @Bean
    public ToolCallbackProvider timeToolProvider(TimeTools timeTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(timeTools)
                .build();
    }
}
```

`src/main/resources/application-server-test0510.yaml` 全文照抄（两处结构要看懂：`spring.ai.mcp.client.enabled: false` **一行关掉整个 client 侧自动装配**——全家桶 pom 里两个 MCP starter 都在 classpath，本端是 server，client 侧的自动配置必须关，用开关比排一串类名干净；`annotation-scanner` 是**独立开关**，不受 `client.enabled` 管辖，要单独关）：

```yaml
server:
  port: 8083                                    # server 固定端口：client 的 connections.url 要指向它，必须可预知（不能用 port 0）
spring:
  ai:
    mcp:
      client:
        enabled: false                          # 本端是 server：整个 client 侧自动装配一行关闭（等价于排除 6 个配置类）
        annotation-scanner:
          enabled: false                        # client 侧 @Mcp* 注解扫描器是独立开关，不受上面 enabled 管辖，一并关闭
      server:
        name: test0510-server                   # MCP 握手时上报的 Server 名（client 侧 getServerInfo().name() 的去向）
        version: 1.0.0
        type: async                             # WebFlux 栈必须 ASYNC——SYNC 的阻塞实现会卡死 EventLoop（§4.2）
                                                # 注意分工：ASYNC 管协议层；@Tool 工具方法写同步 String 没问题——
                                                # 框架在 ASYNC 分支把它包成 fromCallable().subscribeOn(boundedElastic) 执行（McpToolUtils sources 实证）
        protocol: streamable                    # Streamable HTTP 单端点 /mcp（默认值即是，写出明示）
        streamable-http:
          mcp-endpoint: /mcp                    # 协议端点路径，client 的 connections.url 与它对齐
  autoconfigure:
    exclude:                                    # 关掉与本端无关的自动配置：本端不连库、不调模型
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuator.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration
```

client 端两件全文（场景一的完整消费侧——场景二再加两个新文件）。**McpClientConfig 是场景一最容易漏的一步**：不把 `ToolCallbackProvider` 挂进 ChatClient，启动不报错、模型却看不见任何远程工具——问了也只会瞎编：

```java
// test/test05/test10/client/config/McpClientConfig.java —— 场景一：把 MCP 工具接进 ChatClient（§3.2 同款入口）
package test.test05.test10.client.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 注入 starter 自动组装的 ToolCallbackProvider——底层是若干 McpSyncClient，每个 Client 与一个 Server 1:1
 */
@Configuration
public class McpClientConfig {

    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, ToolCallbackProvider mcpToolProvider) {
        return builder
                // defaultTools(Object...) 是 2.0.0 统一入口：按 instanceof 自动分派 Provider/ToolCallback/@Tool POJO
                //（defaultToolCallbacks 三个重载已 @Deprecated forRemoval，sources 实证）
                .defaultTools(mcpToolProvider)
                .build();
        // 为什么传 Provider（惰性）而不是 mcpToolProvider.getToolCallbacks()（固化数组）：
        // 传 Provider 时工具清单在每次请求组装时现取（SDK 侧有缓存，首次后走缓存）——server 不在线的
        // 启动也能活（场景三自愈依赖这个）；固化数组要在启动期发起 listTools，服务端不在就 Bean 创建失败。
        // 代价是首次请求的组装会触发一次阻塞协议调用——所以下面两个 Controller 的组装全部包
        // Mono.fromCallable(...).subscribeOn(boundedElastic)（EventLoop 上禁止 block，WebFlux 铁律）。
        // 若你的连接是"启动时必在线"的静态依赖，用固化数组换来请求期零协议调用，两种形态都合法。
    }
}
```

```java
// test/test05/test10/client/controller/ToolProbeController.java —— 场景一：协议层直调出口（零 LLM）
package test.test05.test10.client.controller;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景一·协议层直调出口（零 LLM）：不经模型，直接用 McpSyncClient 走一遍
 * listTools + callTool——先确认"协议通了"，再去验模型全链路，问题域一分为二：
 * 这一步通了说明连接/握手/工具注册全对；模型层再出问题就只能出在 ChatClient 装配或提示词上
 */
@RestController
@RequestMapping("/test0510/tools")
public class ToolProbeController {

    private final McpSyncClient client;   // 每个配置的连接一个客户端实例（§5.2 Bean 全景）

    public ToolProbeController(List<McpSyncClient> clients) {
        this.client = clients.getFirst();
    }

    @GetMapping
    public Mono<String> probe() {
        // listTools/callTool 内部是同步等待（SDK 同步客户端）——EventLoop 上禁止，切弹性池执行（WebFlux 铁律）
        return Mono.fromCallable(() -> {
                    // 调用前只打 isInitialized：initialized=false 语义下这里是 false（§2.4 首调补握手）
                    System.out.println("[test0510-client] 调用前：isInitialized=" + client.isInitialized());
                    // 协议层清单：直连 SDK——Server 真实暴露面
                    List<McpSchema.Tool> tools = client.listTools().tools();
                    // 协议层直调：不经模型，tools/call 直接点名带参调用（CallToolRequest 双参构造 javap 实证）
                    McpSchema.CallToolResult result = client.callTool(
                            new McpSchema.CallToolRequest("getZoneTime", Map.of("zoneId", "Asia/Shanghai")));
                    String text = ((McpSchema.TextContent) result.content().getFirst()).text();
                    // 调用后握手必已完成，取 serverInfo.name() 安全——它是 yaml 里 spring.ai.mcp.server.name 的去向
                    System.out.println("[test0510-client] 调用后：isInitialized=" + client.isInitialized()
                            + "，serverInfo=" + client.getServerInfo().name());
                    return "协议层清单 " + tools.size() + " 个：" + tools.stream().map(McpSchema.Tool::name).toList()
                            + " ｜ 直调 getZoneTime(Asia/Shanghai) 结果：" + text;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

```java
// test/test05/test10/client/controller/AgentController.java —— 场景一：一句话让模型调远程工具
package test.test05.test10.client.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景一·模型层全链路出口：一句话让模型自己决定调远程工具（§3 调用旅程的企业版）
 */
@RestController
@RequestMapping("/test0510/agent")
public class AgentController {

    private final ChatClient chatClient;   // McpClientConfig 里挂了 mcpToolProvider 的那只

    public AgentController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @GetMapping
    public Mono<String> agent(@RequestParam String question) {
        // .call() 是阻塞调用：包进 fromCallable 并 subscribeOn 切到弹性池——EventLoop 上禁止 block（WebFlux 铁律）
        return Mono.fromCallable(() ->
                        chatClient.prompt()
                                .user(question)
                                .call()
                                .content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

`src/main/resources/application-client-test0510.yaml` 全文照抄（三处结构要看懂：`spring.ai.mcp.server.enabled: false` 对称地一行关掉 server 侧；**client 侧不配 `type`**——自动装配的 `McpSyncClient`/`ToolCallbackProvider` Bean 全部挂在 `type=SYNC` 条件下（默认 SYNC），手滑写了 `type: async` 这组 Bean 会整组消失，注入 `List<McpSyncClient>` 的地方直接 `NoSuchElementException`，这是本 demo 最深的一个坑；`initialized: false` 是场景三自愈的伏笔）：

```yaml
server:
  port: 8082                                    # client 自己的 HTTP 端口（AgentController 等端点挂这里）
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com        # DeepSeek 的 OpenAI 兼容端点（SDK 在其后拼接 chat/completions）
      api-key: ${MODEL_API_KEY}                 # 密钥走环境变量，禁止硬编码
      chat:
        model: deepseek-flash                   # 对话模型：场景一的 /agent 出口要真调一次
    mcp:
      server:
        enabled: false                          # 本端是 client：整个 server 侧自动装配一行关闭
        annotation-scanner:
          enabled: false                        # server 侧 @Mcp* 注解扫描器是独立开关，一并关闭
      client:
        name: client-test0510
        initialized: false                      # 企业客户端标准姿势：server 晚上线也能启动，首调自动补握手（§2.4）
        streamable-http:
          connections:
            time:                               # 连接名：配置标识（出现在 customizer 回调与变更事件里）
              url: http://127.0.0.1:8083/mcp    # 本机 server 的 MCP 端点（mcp-endpoint 与它对齐）
  autoconfigure:
    exclude:                                    # 关掉与本端无关的自动配置；MCP client 侧与 OpenAI chat 都不排
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration
      - org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration
      - org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration
      - org.springframework.boot.security.autoconfigure.actuator.web.reactive.ReactiveManagementWebSecurityAutoConfiguration
```

**场景一：企业多系统工具统一接入——时间服务在另一个进程，模型用起来却像本地 `@Tool`**

- **业务现场**：平台组把巡检值班的时间服务（当前时间/时区换算）做成了公司级 MCP Server（`test0510-server`），值班 Agent 作为第一个接入方上线。
- **痛点**：`@Tool` 进程内写法下，每个 Agent 工程里都要复制一份时间工具代码；下个月报表 Agent 上线再复制一份——工具代码越复制越多，改一处要发 N 个应用。
- **落点**：§4.3 的显式 Provider 让 server 把工具暴露出去，§3.2 的 `defaultTools(provider)` 让 client 一行接进来——工具写一次，所有接入方复用。
- **设计要点**：验证分两层走，**先协议层（零 LLM）后模型层**——`/test0510/tools` 出口把"连接、握手、工具注册"与"模型选工具"两个问题域切开：协议层通了，模型层再出问题就只可能出在 ChatClient 装配或提示词上。

✅ **跑一下**：终端 1 先起 server（见 `Netty started on port 8083` 即成功），终端 2 再起 client（见 `Netty started on port 8082`），然后**第一步先打协议层出口**（不烧任何模型 API）：

```bash
curl -s "http://localhost:8082/test0510/tools"
```

预期输出（逐字对照——工具清单顺序可能不同；时间值是"直调那一刻"的真实时间，每次调用不同，以实际返回为准）：

```text
协议层清单 3 个：[resetDeviceClock, getZoneTime, getCurrentTime] ｜ 直调 getZoneTime(Asia/Shanghai) 结果："Asia/Shanghai 当前时间：2026-11-28T19:43:24.903601"
```

> 两个细节要读出来：① 结果外层的**双引号是线格式的一部分**——工具返回值经 JSON 序列化后到达 client，字符串结果带引号是转换后的形态（§4.4 顺序表的姊妹现象）；② `zoneId=Asia/Shanghai` 这个参数是 client 侧写死在 `CallToolRequest` 里的，跨进程到达 server——server 控制台那行能看到它原样落地。

client 控制台预期输出（逐字对照——第一行 false 不是故障，是 §2.4 那张表的"首调补握手"在跑）：

```text
[test0510-client] 调用前：isInitialized=false
[test0510-client] 调用后：isInitialized=true，serverInfo=test0510-server
```

server 控制台预期输出（逐字对照——工具真的在 8083 进程里执行了）：

```text
[test0510-server] 工具执行 getZoneTime，zoneId=Asia/Shanghai
```

三处证据连起来读：client 发出"工具名 + 参数"，跨进程的协议调用由 `McpSyncClient` 代劳，工具在另一个进程里执行并把结果带回——这正是 §3.3 时序图的协议层现场。

第二步再打模型层出口（这一步会真实调用一次模型，消耗少量 API 额度）：

```bash
curl -s -G "http://localhost:8082/test0510/agent" \
  --data-urlencode "question=现在东京几点了？"
```

预期响应（结构形态——模型自然语言内容每次生成不同，以实际返回为准，但必须给出东京时区的当前时间，且比北京时间快 1 小时）：

```text
东京（Asia/Tokyo 时区）的当前时间是 **2026-11-28T20:45:12**，比北京时间快 1 个小时。
```

对应 server 控制台会多出 `[test0510-server] 工具执行 getZoneTime，zoneId=Asia/Tokyo`——模型自己决定调工具、自己填的参数。模型层出问题时按这张表排查：

| 症状 | 根因 | 修法 |
|------|------|------|
| `/tools` 直接 `NoSuchElementException` | client yaml 配了 `type: async`——`McpSyncClient` 整组 Bean 挂在 `type=SYNC` 条件下，async 时根本不注册 | client 侧删掉 `type` 配置（默认 SYNC）；server 侧的 `type: async` 是另一个属性，别动 |
| 想切 async 形态、写了 `type: async` 却毫无反应（`List<McpAsyncClient>` 注入为空） | `@ConditionalOnProperty` 的值匹配**大小写敏感**：async 分支要求 `havingValue = "ASYNC"`，小写不匹配也不报错，整组 Bean 静默不注册（实测） | 确要 async 形态写大写 `type: ASYNC`；ChatClient 场景保持 SYNC（默认不写） |
| 工具方法返回 `Mono<String>`，模型收到 `{"scanAvailable":true}` | `MethodToolCallback` 不订阅响应式类型，把 Mono 对象当普通对象序列化（实测） | 工具方法返回 `String`，慢操作写方法体里（TimeTools 类注释） |
| `/tools` 报清单 0 个 | server 端缺 `MethodToolCallbackProvider` Bean（§4.3 铁律） | 补 `McpServerConfig` |
| `/agent` 回答"我不知道现在几点"且 server 无工具执行行 | `McpClientConfig` 没把 Provider 挂进 ChatClient | 检查 `defaultTools(mcpToolProvider)` |
| `/agent` 报 `block()...not supported in thread reactor-http-nio-*` | 在 controller 方法里直接做 ChatClient 组装（工具清单解析内部是同步阻塞调用）——EventLoop 拒绝 | 组装包进 `Mono.fromCallable(...).subscribeOn(boundedElastic)`（本 demo 两出口已是此形态），或启动期固化数组 |
| client 启动失败 exit 1 | server 还没起（`initialized: false` 未配置时的默认行为） | 先起 server，或配 `initialized: false`（场景三） |

**场景二：跨部门工具治理——`McpToolFilter` 只放行查询类，时钟重置从模型眼前消失**

- **业务现场**：合规部门评审后裁定：值班 Agent 只允许调用查询类工具；`resetDeviceClock` 是高危写操作（时钟错乱打乱巡检数据时序），必须走人工渠道，不能让模型直接发起。
- **痛点**：Server 一共给了 3 个工具，其中 `resetDeviceClock` 是高危写操作；MCP 协议没有白名单概念，不治理的话模型可见面 = 协议暴露面。
- **落点**：§5.3——声明一个 `McpToolFilter` Bean 即生效，过滤发生在 **Provider 层（模型可见面）**，协议层 `listTools()` 照常返回全量。
- **设计要点**：启动时打印**两份清单对比**（协议层 vs 模型可见面）——治理效果不用猜，两行输出直接看；这就是"白名单管的是模型可见面，不是协议可达面"（§5.3）的可见化。

场景二新增两个 client 端文件（server 端零改动）。第一个：白名单 Bean + 启动报告：

```java
// test/test05/test10/client/config/ToolWhitelistConfig.java —— 场景二新增文件：白名单 + 启动双清单报告
package test.test05.test10.client.config;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.McpToolFilter;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * §5.3 的企业版：一个 McpToolFilter Bean 即生效——过滤发生在 Provider 层（模型可见面），
 * 协议层 listTools() 不受影响；所以启动报告打印两份清单对比，治理效果一眼可见
 */
@Configuration
public class ToolWhitelistConfig {

    @Bean
    public McpToolFilter queryOnlyWhitelist() {
        // 放行清单：只开查询类；resetDeviceClock 是高危写操作，模型看不见就调不到
        //（单连接 demo 按工具名放行；多连接应先按 connInfo.initializeResult().serverInfo() 分组，§5.3 经典案例）
        Set<String> allow = Set.of("getCurrentTime", "getZoneTime");
        return (connInfo, tool) -> allow.contains(tool.name());
    }

    @Bean
    public ApplicationRunner startupToolReport(List<McpSyncClient> clients, ToolCallbackProvider mcpTools) {
        return args -> {
            McpSyncClient client = clients.getFirst();
            try {
                // 协议层清单：直连 SDK，不经过任何过滤器——Server 的真实暴露面（白名单管不到这层）
                List<McpSchema.Tool> protocolTools = client.listTools().tools();
                System.out.println("[启动报告] 协议层清单（Server 真实暴露）：" + protocolTools.size() + " 个 "
                        + protocolTools.stream().map(McpSchema.Tool::name).toList());
                // 模型可见清单：getToolCallbacks 已经过 McpToolFilter——治理真正生效的位置
                List<ToolCallback> visible = Arrays.asList(mcpTools.getToolCallbacks());
                System.out.println("[启动报告] 模型可见清单（白名单过滤后）：" + visible.size() + " 个 "
                        + visible.stream().map(cb -> cb.getToolDefinition().name()).toList());
            } catch (Exception e) {
                // initialized=false + 服务端不在线会走到这：启动成功但还没握手，等首次调用再自愈（场景三）
                System.out.println("[启动报告] 服务端暂不可达（" + e.getMessage() + "）"
                        + "——initialized=false 语义：启动成功，等待首次调用自动补握手");
            }
        };
    }
}
```

第二个：同样的对比逻辑挂到 HTTP 出口，随时可查（场景三自愈后也用它确认白名单仍在）：

```java
// test/test05/test10/client/controller/ToolInventoryController.java —— 场景二新增文件：双清单 HTTP 出口
package test.test05.test10.client.controller;

import java.util.Arrays;
import java.util.List;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 场景二：随时打一份"协议层 vs 模型可见面"双清单（与启动报告同一对比逻辑）
 */
@RestController
@RequestMapping("/test0510/whitelist")
public class ToolInventoryController {

    private final McpSyncClient client;
    private final ToolCallbackProvider mcpTools;

    public ToolInventoryController(List<McpSyncClient> clients, ToolCallbackProvider mcpTools) {
        this.client = clients.getFirst();
        this.mcpTools = mcpTools;
    }

    @GetMapping("/status")
    public Mono<String> status() {
        // listTools() 内部是同步等待（SDK 同步客户端）——EventLoop 上禁止，切弹性池执行（WebFlux 铁律）
        return Mono.fromCallable(() -> {
                    // 协议层：listTools 直连 SDK——Server 真实暴露面（未握手时这步自动补握手）
                    List<String> protocolNames = client.listTools().tools()
                            .stream().map(McpSchema.Tool::name).toList();
                    // 模型可见面：getToolCallbacks 已经过白名单过滤
                    List<String> visibleNames = Arrays.stream(mcpTools.getToolCallbacks())
                            .map(cb -> cb.getToolDefinition().name())
                            .toList();
                    return "协议层（Server 真实暴露）" + protocolNames.size() + " 个：" + protocolNames
                            + " ｜ 模型可见（白名单后）" + visibleNames.size() + " 个：" + visibleNames;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**：加上两个新文件后**重启 client**（server 保持运行；重启前先 `lsof -ti:8082 | xargs kill` 确认旧进程死透），client 控制台启动阶段先看到两份清单对比（逐字对照）：

```text
[启动报告] 协议层清单（Server 真实暴露）：3 个 [resetDeviceClock, getZoneTime, getCurrentTime]
[启动报告] 模型可见清单（白名单过滤后）：2 个 [getZoneTime, getCurrentTime]
```

再打 HTTP 出口随时复查：

```bash
curl -s "http://localhost:8082/test0510/whitelist/status"
```

预期输出（逐字对照）：

```text
协议层（Server 真实暴露）3 个：[resetDeviceClock, getZoneTime, getCurrentTime] ｜ 模型可见（白名单后）2 个：[getZoneTime, getCurrentTime]
```

最后验证治理不碍事——白名单内的工具协议层照常调（`/test0510/tools` 出口直调的就是白名单内的 `getZoneTime`，server 控制台应出现 `[test0510-server] 工具执行 getZoneTime，zoneId=Asia/Shanghai`）：

```bash
curl -s "http://localhost:8082/test0510/tools"
```

对照实验：把 `allow` 集合加上 `"resetDeviceClock"` 再重启 client——双清单变 3 个对 3 个（逐字对照）：

```text
[启动报告] 协议层清单（Server 真实暴露）：3 个 [resetDeviceClock, getZoneTime, getCurrentTime]
[启动报告] 模型可见清单（白名单过滤后）：3 个 [resetDeviceClock, getZoneTime, getCurrentTime]
```

反着读这组对照：`resetDeviceClock` 被过滤后**协议层 `listTools()` 仍返回它**——它没消失，只是模型看不见了；要防的是"连接打不进来"，那是传输层鉴权的事（§5.3/§5.6），别把白名单当鉴权用。改完记得把 `allow` 恢复成两个查询工具（场景三要用终版白名单）。

**场景三：服务离线自愈——客户端先上线，工具服务晚到，无需重启即恢复**

- **业务现场**：微服务拓扑下发布有先后——客户端应用先上线，`test0510-server` 还在部署队列里排队（滚动发布、扩容、Server 短暂重启都一样）。
- **痛点**：默认 `initialized: true` 时，这个顺序差就是**启动失败 exit 1**（§2.4 实测表）——一个下游的部署顺序连累客户端的生死。
- **落点**：§2.4 的架构决策——client yaml 已经写了 `initialized: false`（场景一骨架里就带了），失败从启动期挪到首调期；服务端恢复后**再发一次协议调用即自愈，无需重启**。
- **设计要点**：本场景**零新代码**——场景一的骨架就按生产姿势配好了。三个确定性证据：① 离线启动成功的启动日志与报告行；② 服务端上线后一次调用的握手翻转两行（false → true）；③ 双清单确认白名单仍在。

✅ **跑一下**（四步操作序列，全部可照抄）：

**第 1 步：停掉 server，重启 client**——把 server 终端 Ctrl+C 停掉（命令行起的用 `lsof -ti:8083 | xargs kill`），client 终端也停掉后**只重启 client**。client 照常启动成功（对照 `initialized: true` 时同样场景直接启动失败，见 §2.4），控制台预期输出（逐字对照）：

```text
Netty started on port 8082 (http)
Started ApplicationClientTest10 in 0.877 seconds (process running for 1.002)
[启动报告] 服务端暂不可达（Client failed to initialize listing tools）——initialized=false 语义：启动成功，等待首次调用自动补握手
```

**第 2 步：把 server 拉起来**——server 终端照常启动（见 `Netty started on port 8083`），client 这边什么都不用动。

**第 3 步：对 client 发一次调用**——这就是"首调自动补握手"的自愈现场（协议层出口就够，不烧模型）：

```bash
curl -s "http://localhost:8082/test0510/tools"
```

预期输出（清单与时间值同场景一——服务回来了，说明握手已经补上）：

```text
协议层清单 3 个：[resetDeviceClock, getZoneTime, getCurrentTime] ｜ 直调 getZoneTime(Asia/Shanghai) 结果："Asia/Shanghai 当前时间：2026-11-28T19:45:25.347103"
```

client 控制台预期输出（逐字对照——两行翻转就是自愈的铁证，全程没有重启过 client）：

```text
[test0510-client] 调用前：isInitialized=false
[test0510-client] 调用后：isInitialized=true，serverInfo=test0510-server
```

> 两个出口都能触发自愈：`/test0510/tools` 和 `/test0510/whitelist/status` 内部都是协议调用，**谁先打谁触发翻转**——如果你先打了第 4 步的双清单出口，再来打 `/tools` 时"调用前"就已经是 true 了（自愈已由上一次调用完成），这不是故障，是同一机制的另一种读法。

**第 4 步：收尾确认白名单没被自愈"冲开"**：

```bash
curl -s "http://localhost:8082/test0510/whitelist/status"
```

预期输出（逐字对照——模型可见面仍是 2 个，`resetDeviceClock` 仍不可见）：

```text
协议层（Server 真实暴露）3 个：[resetDeviceClock, getZoneTime, getCurrentTime] ｜ 模型可见（白名单后）2 个：[getZoneTime, getCurrentTime]
```

工程化提醒：demo 里"自愈"靠人工再发一次调用；生产把这一步交给重试——`@Scheduled` 定时 `ping()`/`initialize()` 轮询或 Resilience4j Retry（最小代码形态见 §2.4），并把"连接恢复"做成运维可见事件，不要静默。

**场景四：动态接入面板——用户在运行时决定接哪个 Server、停哪个，不发版不改配置文件**

- **业务现场**：值班 Agent 平台要接多个工具 Server——有的是兄弟团队部署的（时间服务、库存服务），有的是供应商交付的。运维/运营要求：**接谁、停谁，在管理面板上点一下就行**，不发版、不改配置文件；面板还要随时回答"现在接了哪些、哪些可用、各自有什么工具"。
- **痛点**：场景一骨架里的 `connections` 是**启动期定格**的——加一个连接 = 改 yaml + 重启 client；而且没有一个机器出口能回答"现在有哪些 Server 可用、各有什么工具"。
- **落点**：§3.5 的编程式构建（`McpClient.sync(transport)`）现场版——连接不再由 starter 从 yaml 装配，而是自己构建、自己持有、自己刷新；"自动感知可用"的动作本体就是**注册即握手探活**（`initialize()` 成功才进表）。
- **设计要点**：三个点先想清楚再动手——① **自管形态没有 starter 送的事件**（§5.5 的 `McpToolsChangedEvent` 事件链只覆盖自动装配的连接），所以清单刷新自己负责：面板出口每次**现拉** `listTools()`，模型工具面每次 per-call **现取**（场景四 demo 到协议层为止）；② 注册表用 `LinkedHashMap`（保注册顺序，输出不漂）；③ 所有阻塞协议调用（握手/清单）照旧 `boundedElastic` 包裹（WebFlux 铁律）。

场景四新增两个 client 端文件（server 端零改动）。第一个：连接注册表——场景四的心脏：

```java
// test/test05/test10/client/config/DynamicMcpRegistry.java —— 场景四新增：动态连接注册表
package test.test05.test10.client.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * 用户运行时"配哪个 Server 生效"的数据与操作都在这。
 * 不写 yaml、不重启：注册即握手探活，注销即关闭；工具清单每次现拉——
 * 自管形态没有 starter 的事件推送，刷新责任在自己（这正是它与场景一 starter 形态的本质差异）
 */
@Component
public class DynamicMcpRegistry {

    // 连接名 → 客户端实例。LinkedHashMap 保注册顺序（HashMap 的迭代顺序跨次注册会漂）
    private final Map<String, McpSyncClient> registry = new LinkedHashMap<>();

    private final WebClient.Builder webClientBuilder;   // Boot 自动装配的 WebClient 构建器

    public DynamicMcpRegistry(WebClient.Builder webClientBuilder) {
        this.webClientBuilder = webClientBuilder;
    }

    /** 注册一个 Server 并立即握手探活：成功返回 serverInfo.name()，失败返回原因（连接不进表） */
    public String register(String name, String url) {
        if (registry.containsKey(name)) {
            return "连接名 " + name + " 已存在，先 DELETE 再注册";
        }
        // 编程式 Streamable HTTP 传输：endpoint 即 Server 的 /mcp 端点（§3.5 的现场版——
        // builder(WebClient.Builder) 静态工厂签名与 endpoint() 均 javap 实证）
        var transport = org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport
                .builder(webClientBuilder)
                .endpoint(url)
                .build();
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(5))
                .build();
        try {
            // 注册即握手：通了才算"生效"——这就是"自动感知可用"的动作本体
            client.initialize();
        } catch (Exception e) {
            // 带病不上线：握手失败的连接直接关掉，绝不进表——面板上永远只有可用连接
            try { client.close(); } catch (Exception ignore) { }
            return "连接失败：" + e.getMessage();
        }
        registry.put(name, client);
        return "已注册 " + name + " → " + client.getServerInfo().name()
                + "，工具 " + client.listTools().tools().size() + " 个";
    }

    /** 注销：关连接、移出表——清单立刻收缩 */
    public String unregister(String name) {
        McpSyncClient client = registry.remove(name);
        if (client == null) {
            return "连接名 " + name + " 不存在";
        }
        try { client.close(); } catch (Exception ignore) { }
        return "已注销 " + name;
    }

    /** 面板出口：每个连接的状态 + 当前工具清单（"哪些可用、有什么方法"的机器读数） */
    public List<String> snapshot() {
        if (registry.isEmpty()) {
            return List.of("（还没有注册任何 Server——POST /test0510/servers?name=x&url=... 试一下）");
        }
        List<String> lines = new ArrayList<>();
        registry.forEach((name, client) -> {
            boolean alive = client.isInitialized();
            // 清单每次现拉：server 热上线下线工具，下一次打面板就是新清单（对比场景五：那边靠事件，这边靠现拉）
            List<String> toolNames = alive ? client.listTools().tools().stream()
                    .map(McpSchema.Tool::name).toList() : List.of("（不可达）");
            lines.add(name + " → " + (alive ? "可用" : "不可达")
                    + "，serverInfo=" + (alive ? client.getServerInfo().name() : "-")
                    + "，工具 " + toolNames.size() + " 个 " + toolNames);
        });
        return lines;
    }

    /** 动态工具面：把当前注册表包成 Provider 现拉回调——挂进 ChatClient 的 per-call options（见 DynamicMcpController） */
    public List<ToolCallback> currentToolCallbacks() {
        return List.of(new SyncMcpToolCallbackProvider(new ArrayList<>(registry.values())).getToolCallbacks());
    }
}
```

第二个：面板四出口（注册 / 注销 / 面板 / 动态对话）：

```java
// test/test05/test10/client/controller/DynamicMcpController.java —— 场景四新增：面板四出口
package test.test05.test10.client.controller;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test05.test10.client.config.DynamicMcpRegistry;

/**
 * 注册 / 注销 / 面板 / 动态工具面对话——全部出口对齐注册表的现拉语义
 */
@RestController
@RequestMapping("/test0510/servers")
public class DynamicMcpController {

    private final DynamicMcpRegistry registry;
    private final ChatClient.Builder chatBuilder;

    public DynamicMcpController(DynamicMcpRegistry registry, ChatClient.Builder chatBuilder) {
        this.registry = registry;
        this.chatBuilder = chatBuilder;
    }

    /** 用户配"哪个 Server 生效"：注册即握手探活（不在线就注册失败，不会带病上线） */
    @PostMapping
    public Mono<String> register(String name, String url) {
        // initialize()/listTools() 是阻塞协议调用——EventLoop 上禁止，切弹性池（WebFlux 铁律）
        return Mono.fromCallable(() -> registry.register(name, url))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @DeleteMapping("/{name}")
    public Mono<String> unregister(@PathVariable String name) {
        return Mono.fromCallable(() -> registry.unregister(name))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 面板：哪些 Server 可用、各自的工具清单 */
    @GetMapping
    public Mono<List<String>> snapshot() {
        return Mono.fromCallable(registry::snapshot)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 动态工具面对话：per-call 现拉工具清单挂 options——注册表变了下一问立刻生效（零重启） */
    @GetMapping("/agent")
    public Mono<String> agent(@RequestParam String question) {
        return Mono.fromCallable(() -> chatBuilder.build().prompt()
                        // per-call：defaultTools 是 build 期固化的，动态清单必须走 options 每次现取
                        //（options 收 Builder 不收成品——直接传 builder，链尾不 build()）
                        .options(DefaultToolCallingChatOptions.builder()
                                .toolCallbacks(registry.currentToolCallbacks()))
                        .user(question)
                        .call()
                        .content())
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

✅ **跑一下**：双进程照常起（server 8083 / client 8082），然后走这条五步序列（全部零 LLM）：

```bash
# 1. 空态面板
curl -s "http://localhost:8082/test0510/servers"
# 2. 注册一个真实连接（指向本机 server）——名字随意，url 指向 /mcp 端点
curl -s -X POST "http://localhost:8082/test0510/servers?name=backup&url=http://127.0.0.1:8083/mcp"
# 3. 再看面板
curl -s "http://localhost:8082/test0510/servers"
# 4. 试注册一个不在线的地址
curl -s -X POST "http://localhost:8082/test0510/servers?name=bad&url=http://127.0.0.1:9999/mcp"
# 5. 注销
curl -s -X DELETE "http://localhost:8082/test0510/servers/backup"
```

预期输出（逐字对照——时间无关，五步全确定性）：

```text
（第 1 步）["（还没有注册任何 Server——POST /test0510/servers?name=x&url=... 试一下）"]
（第 2 步）已注册 backup → test0510-server，工具 1 个
（第 3 步）["backup → 可用，serverInfo=test0510-server，工具 1 个 [getCurrentTime]"]
（第 4 步）连接失败：Client failed to initialize by explicit API call
（第 5 步）已注销 backup
```

> 三处细节要读出来：① 第 4 步的 bad 注册**被拒且面板上看不到它**（第 5 步前的面板仍只有 backup）——"注册即探活"的干净语义：**表里只有可用连接**；② 第 2 步工具数是 1 个不是 3 个，取决于你 server 上 TimeTools 实现了几个 `@Tool`——面板如实反映 server 的真实暴露面；③ `/test0510/servers/agent` 是动态工具面对话出口（会真调一次模型，消耗少量额度）：注册表里有什么，它就能用**什么**——`per-call options` 让"注册表变了 → 下一问就生效"成为零重启事实。工具清单变化怎么让动态面板立刻看见，见场景五的补验。

**场景五：工具热上下线——server 运行时上新/下架工具，client 清单自动跟着动**

- **业务现场**：工具团队给 `test0510-server` 上新能力（如巡检报告工具 `deviceReport`），要求**不停机、不通知**——值班 Agent 的工具清单自动跟上；下架时同样自动收缩。
- **痛点**：人肉通知 + 重启，清单永远滞后于 server 的真实能力。
- **落点**：server 端动态治理三件套（`addTool` / `removeTool` / `notifyToolsListChanged`，机制见 [教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2.5]）+ client 端 §5.5 事件链的现场版——**这是两篇知识第一次在同一个双进程工程里端到端跑通**。
- **设计要点**：两个实测发现先记下——① **`type=async` 的 server 装配的是 `McpAsyncServer`**（不是 `McpSyncServer`，后者只在 `type=SYNC` 分支存在；注入错类型启动直接 Bean 找不到），三件套全部返回 `Mono`；② **client 收到变更通知有前置条件**：client 至少发起过一次协议调用（Streamable HTTP 的服务端推送流随首次请求开启）——冷连接收不到通知，不是事件的锅。另外注意三层清单各管各的：新工具**先到协议面**，能不能到模型面要看白名单（场景二的 `allow` 集合没有它就照样过滤）——热上线 ≠ 自动穿过治理。

场景五新增两个文件（server 端一件、client 端一件）。第一个：server 端管理端点：

```java
// test/test05/test10/server/controller/ToolAdminController.java —— 场景五新增：运行时上/下线工具
package test.test05.test10.server.controller;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 场景五 server 端：type=async 下装配的是 McpAsyncServer（三件套返回 Mono）——
 * McpSyncServer 只在 type=SYNC 分支存在（实测注入错类型启动失败），别混
 */
@RestController
@RequestMapping("/test0510/admin")
public class ToolAdminController {

    private final McpAsyncServer mcpServer;   // async 分支的服务端门面

    public ToolAdminController(McpAsyncServer mcpServer) {
        this.mcpServer = mcpServer;
    }

    @PostMapping("/tools/{name}")
    public Mono<String> addTool(@PathVariable String name,
                                @RequestParam(defaultValue = "动态上线的演示工具") String description) {
        // 工具定义：名字 + 描述 + JSON Schema（一个 deviceId 字符串参数演示带参）
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of("deviceId", Map.of("type", "string", "description", "设备编号")),
                "required", List.of("deviceId"));
        McpSchema.Tool tool = McpSchema.Tool.builder(name, schema).description(description).build();
        // async 形态的执行体：返回 Mono<CallToolResult>——演示返回固定报告，真实场景这里写业务逻辑
        return mcpServer.addTool(McpServerFeatures.AsyncToolSpecification.builder()
                        .tool(tool)
                        .callHandler((exchange, request) -> {
                            String deviceId = String.valueOf(request.arguments().getOrDefault("deviceId", "-"));
                            return Mono.just(McpSchema.CallToolResult.builder()
                                    .addTextContent("设备 " + deviceId + " 巡检报告（" + name + "）：一切正常")
                                    .build());
                        })
                        .build())
                // 三件套的第三件：广播 tools/list_changed，推给所有已连接 client
                .then(mcpServer.notifyToolsListChanged())
                .thenReturn("已上线工具 " + name + " 并通知清单变更");
    }

    @DeleteMapping("/tools/{name}")
    public Mono<String> removeTool(@PathVariable String name) {
        return mcpServer.removeTool(name)
                .then(mcpServer.notifyToolsListChanged())
                .thenReturn("已下线工具 " + name + " 并通知清单变更");
    }
}
```

第二个：client 端事件监听（场景四的"现拉"对照面——starter 管辖的连接靠事件自动感知）：

```java
// test/test05/test10/client/config/ToolsChangedListener.java —— 场景五新增：清单变更事件监听
package test.test05.test10.client.config;

import org.springframework.ai.mcp.McpToolsChangedEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

/**
 * §5.5 事件链的现场版：starter 管辖的连接（yaml 里的 time）清单变更时，
 * SyncMcpToolCallbackProvider 自动失效缓存重拉——业务钩子（审计/告警/路由刷新）就挂这里
 */
@Configuration
public class ToolsChangedListener {

    @EventListener
    public void onToolsChanged(McpToolsChangedEvent event) {
        // 事件自带连接名与新清单——连接名只在这类事件与 customizer 回调里出现（§5.4）
        System.out.println("[test0510-client] 工具清单变更：连接=" + event.getConnectionName()
                + "，新清单=" + event.getTools().stream().map(t -> t.name()).toList());
    }
}
```

✅ **跑一下**：双进程照常起，**第一步必须先打一次场景一的协议出口**（激活推送流——这就是"前置条件"的动作）：

```bash
# 1. 激活推送流：time 连接完成握手并建立服务端推送通道
curl -s "http://localhost:8082/test0510/tools"
# 2. server 动态上线一个新工具
curl -s -X POST "http://localhost:8083/test0510/admin/tools/deviceReport"
# 3. 等 1-2 秒后看 client 控制台，再查双清单
curl -s "http://localhost:8082/test0510/whitelist/status"
# 4. 动态下线
curl -s -X DELETE "http://localhost:8083/test0510/admin/tools/deviceReport"
# 5. 再看双清单（应回到 3 个 / 2 个）
curl -s "http://localhost:8082/test0510/whitelist/status"
```

预期输出（逐字对照——事件行的到达有 1-2 秒延迟，是通知跨进程的往返时间）：

```text
（第 1 步）协议层清单 3 个：[resetDeviceClock, getZoneTime, getCurrentTime] ｜ 直调 getZoneTime(Asia/Shanghai) 结果："Asia/Shanghai 当前时间：2026-11-28T20:51:59.112959"
（第 2 步）已上线工具 deviceReport 并通知清单变更
（第 3 步·client 控制台）[test0510-client] 工具清单变更：连接=time，新清单=[resetDeviceClock, getZoneTime, getCurrentTime, deviceReport]
（第 3 步·HTTP 出口）协议层（Server 真实暴露）4 个：[resetDeviceClock, getZoneTime, getCurrentTime, deviceReport] ｜ 模型可见（白名单后）2 个：[getZoneTime, getCurrentTime]
（第 4 步）已下线工具 deviceReport 并通知清单变更
（第 5 步·client 控制台）[test0510-client] 工具清单变更：连接=time，新清单=[resetDeviceClock, getZoneTime, getCurrentTime]
（第 5 步·HTTP 出口）协议层（Server 真实暴露）3 个：[resetDeviceClock, getZoneTime, getCurrentTime] ｜ 模型可见（白名单后）2 个：[getZoneTime, getCurrentTime]
```

再补一个**场景四 × 场景五对照实验**（一条 curl 序列，看清"自管现拉"与"事件推送"两条感知路径）：

```bash
# 注册一个自管连接，然后在 server 侧热上线一个工具，看两种 client 各自怎么感知
curl -s -X POST "http://localhost:8082/test0510/servers?name=backup&url=http://127.0.0.1:8083/mcp"
curl -s -X POST "http://localhost:8083/test0510/admin/tools/healthCheck"
curl -s "http://localhost:8082/test0510/servers"        # 面板现拉：backup 的清单立刻是新的
curl -s -X DELETE "http://localhost:8083/test0510/admin/tools/healthCheck"
curl -s -X DELETE "http://localhost:8082/test0510/servers/backup"
```

预期输出（逐字对照——自管连接**没有事件行**，但面板现拉到 5 个工具：3 个 TimeTools + deviceReport（若未下线）+ healthCheck）：

```text
（注册）已注册 backup → test0510-server，工具 3 个
（面板现拉）["backup → 可用，serverInfo=test0510-server，工具 5 个 [resetDeviceClock, getZoneTime, getCurrentTime, deviceReport, healthCheck]"]
```

> 对照读法：**starter 管辖的连接（time）**——变更事件推送进来、缓存自动失效、`getToolCallbacks()` 下次拉新（§5.5 五角色全自动）；**自管连接（backup）**——没有事件、没有缓存失效，但**现拉即新**：面板/对话出口每次读的都是 server 当时的真实清单。两条感知路径对应两种运维形态：平台统一接入走 starter + 事件；面板化动态运营走自管 + 现拉。还要注意事件行里 `新清单` 是**协议面全量**（含 deviceReport）而双清单出口的"模型可见"仍是 2 个——**热上线的新工具默认被白名单挡在模型面外**（`allow` 集合没有它）；治理面与动态面是两层，要让模型用上新工具，白名单也得放行。

**场景六：每请求工具准入门——白名单 ∩ 用户勾选 ∩ 实时清单，本次请求只见交集**

- **业务现场**：对话前端把 Server 的工具做成**可勾选清单**，用户按需勾选本次要用的工具再发问（"只给我查时间，别的别碰"）；治理层另有一张合规白名单兜底；而且 server 还可能在用户勾选之后、请求落地之前热下线某个工具（场景五的现实版）。
- **痛点**：场景二的 `McpToolFilter` 是**启动期定格的全局静态面**——所有请求共享同一份模型可见清单，"本次请求能用什么"没有出口；场景一 `AgentController` 走的 `defaultTools(Provider)` 也是全量挂载，模型永远看得见全部。
- **落点**：请求级挂载 `.toolCallbacks(List<ToolCallback>)`（重载 javap 实证；**方法名是 `toolCallbacks` 不是 `tools`**——`tools(Object...)` 只收 @Tool 方法，挂回调走 `toolCallbacks`）+ 场景一同款 `listTools()` 现拉实时清单——每个请求组装自己的工具面。
- **设计要点**：三重交集，缺一不可——**第一重白名单**（合规兜底）、**第二重用户勾选**（本次请求的意愿）、**第三重请求时实时清单**（用户勾选到请求落地之间 server 可能已变，客户端传回的是快照，不可信）。空交集分两种语义：用户**没传**工具 = 主动纯聊（不挂工具直接答）；用户**传了但全被拒** = 显式 403——静默降级会让人误以为工具生效了。还有一个关键机制必须先想通：请求级挂载的回调是自己 `new SyncMcpToolCallback(client, tool)` 构造的（双参构造器 javap 实证），**不经过 Provider 层的 `McpToolFilter`**（filter 只作用在 Provider 清单上）——所以门必须自带白名单第一重，两层过滤各管一个面：Provider 层管 `defaultTools` 路径（`AgentController`），门管请求级路径。

场景六新增两个 client 端文件（server 端零改动）。第一个：每请求准入门——场景六的心脏：

```java
// test/test05/test10/client/config/RequestToolGate.java —— 场景六新增：每请求工具准入门（三重交集 + 审计）
package test.test05.test10.client.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * 场景六的心脏：每个请求现场算三重交集，只把交集构造为回调挂进本次 prompt。
 * 关键机制：请求级挂载的回调是我们自己 new 出来的，不经过 Provider 层的 McpToolFilter
 * （场景二的 filter 只作用在 Provider 清单上）——所以门必须自带白名单第一重；
 * 两层过滤各管一个面：Provider 层管 defaultTools 路径（AgentController），门管请求级路径。
 */
@Component
public class RequestToolGate {

    // 第一重：合规白名单（与场景二 allow 同一张清单——生产应抽成一份公共配置，两处引用同一份）
    private static final Set<String> WHITELIST = Set.of("getCurrentTime", "getZoneTime");

    private final McpSyncClient client;

    public RequestToolGate(List<McpSyncClient> clients) {
        this.client = clients.getFirst();
    }

    /**
     * 三重交集 → 本次请求可挂的回调列表。
     * requested 为空 = 用户主动不勾工具 → 交集为空 → 纯聊（模型只见问题不见工具）；
     * requested 非空但交集为空 = 传错了或越权了 → 显式 403，不静默降级（静默会让人误以为工具生效了）。
     */
    public List<ToolCallback> resolve(Set<String> requested) {
        Map<String, McpSchema.Tool> live = liveCatalog();        // 第三重：请求时实时清单（不信客户端快照）
        Set<String> allowed = new TreeSet<>(live.keySet());      // TreeSet 让审计行顺序稳定可读
        allowed.retainAll(WHITELIST);                            // 第一重：白名单
        allowed.retainAll(requested);                            // 第二重：用户勾选。没传 → 交集空 → 纯聊
        Set<String> denied = new TreeSet<>(requested);
        denied.removeAll(allowed);
        // 审计出口：每次请求的放行与拒绝明细一行看全（§7.2④ 审计四元组的工具面部分）
        System.out.println("[test0510-client] tool-gate requested=" + requested
                + " allowed=" + allowed + " denied=" + denied);
        if (!requested.isEmpty() && allowed.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "请求的工具全部不在准入范围内: " + denied);
        }
        // 只为交集里的工具构造回调——模型本次只见交集，越权工具连"看得见"的机会都没有
        List<ToolCallback> out = new ArrayList<>();
        for (String name : allowed) {
            out.add(new SyncMcpToolCallback(client, live.get(name)));
        }
        return out;
    }

    // 实时清单：每次请求现拉 listTools——用户勾选到请求落地之间 server 可能已下线工具，
    // 客户端传回的清单是快照不可信；同一连接重名工具场景见 §5.4（键应升格 server:tool）
    private Map<String, McpSchema.Tool> liveCatalog() {
        Map<String, McpSchema.Tool> live = new LinkedHashMap<>();
        for (McpSchema.Tool t : client.listTools().tools()) {
            live.put(t.name(), t);
        }
        return live;
    }
}
```

第二个：对话出口。这里有个不加思考就会踩的坑——**不能直接复用 `McpClientConfig` 装好的那只 ChatClient**（注释里解释为什么）：

```java
// test/test05/test10/client/controller/ChatGateController.java —— 场景六新增：每请求准入对话出口
package test.test05.test10.client.controller;

import java.util.Set;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test05.test10.client.config.RequestToolGate;

/**
 * 场景六·对话出口：body 里带用户勾选的工具集合，本次请求只挂三重交集。
 * 不能复用 McpClientConfig 那只挂了 defaultTools 的 ChatClient——prompt() 是复制构造
 * （default 工具全带进请求 spec），请求级 toolCallbacks 是 addAll 追加（sources 实证），
 * 在它上面追加交集 = 全量 + 交集，"只见交集"就是假的。所以这里注入原型 Builder
 * （@Scope("prototype")，每次注入拿到全新克隆、零默认工具），每请求 build 一只裸实例。
 */
@RestController
@RequestMapping("/test0510/gated-chat")
public class ChatGateController {

    private final ChatClient.Builder builder;   // 原型 Bean：每次注入全新克隆，没挂任何 defaultTools
    private final RequestToolGate gate;

    public ChatGateController(ChatClient.Builder builder, RequestToolGate gate) {
        this.builder = builder;
        this.gate = gate;
    }

    // 请求体 record：question + 用户勾选的工具名集合（Jackson 自动序列化，禁止手写 JSON 字符串）
    public record ChatGateRequest(String question, Set<String> tools) {}

    @PostMapping
    public Mono<String> chat(@RequestBody ChatGateRequest req) {
        Set<String> requested = req.tools() == null ? Set.of() : req.tools();
        // resolve 内部的 listTools 是阻塞协议调用——切弹性池执行（EventLoop 上禁止 block，WebFlux 铁律）；
        // 后续 map 里的 .call() 阻塞调用延续在同一条弹性线程上，同样安全
        return Mono.fromCallable(() -> gate.resolve(requested))
                .subscribeOn(Schedulers.boundedElastic())
                .map(callbacks -> builder.build().prompt()
                        // 请求级挂载：本次请求只挂交集（回调清单为空时模型收不到任何工具定义，即纯聊）
                        .toolCallbacks(callbacks)
                        .user(req.question())
                        .call()
                        .content());
    }
}
```

✅ **跑一下**：加上两个新文件后**重启 client**（server 保持运行；重启前先 `lsof -ti:8082 | xargs kill`）。验证分两档：四个确定性出口**全部零 LLM 可验**（403 在调模型之前就被门拦下，不烧额度）；两条成功路径会真调模型，给形态描述。

**第 1 步：勾高危工具——第一重（白名单）挡下**：

```bash
curl -s -w "\nHTTP_STATUS=%{http_code}\n" -X POST "http://localhost:8082/test0510/gated-chat" \
  -H 'Content-Type: application/json' \
  -d '{"question":"把设备A时钟重置","tools":["resetDeviceClock"]}'
```

预期输出（`timestamp`/`requestId` 每次不同，以实测为准；HTTP 状态 403 是确定的）：

```text
{"timestamp":"2026-11-28T14:09:49.819Z","path":"/test0510/gated-chat","status":403,"error":"Forbidden","requestId":"2e86cb30-1"}
HTTP_STATUS=403
```

client 控制台审计行（逐字对照——文案出口在这里，不在响应体里）：

```text
[test0510-client] tool-gate requested=[resetDeviceClock] allowed=[] denied=[resetDeviceClock]
```

> 两个实测细节：① 403 响应体是 Boot 默认错误 JSON，`error` 字段只有通用的 `"Forbidden"`——门里写的自定义文案（"请求的工具全部不在准入范围内: …"）**不进默认错误体**，排查时以 client 控制台的审计行为准；② `resetDeviceClock` 在协议面上存在（第三重过得去）、用户也勾了（第二重过得去），是第一重把它挡下的。`denied` 明细只记"谁没过"、不区分哪一重挡的——三重交集的语义本来就是**任意一重不过即出局**。

**第 2 步：勾一个不存在的工具名——三重同挡**：

```bash
curl -s -w "\nHTTP_STATUS=%{http_code}\n" -X POST "http://localhost:8082/test0510/gated-chat" \
  -H 'Content-Type: application/json' \
  -d '{"question":"查一下我的订单","tools":["orderQuery"]}'
```

预期输出：同样 403 + 审计行 `requested=[orderQuery] allowed=[] denied=[orderQuery]`（逐字对照）——`orderQuery` 既不在白名单（第一重）也不在实时清单（第三重），哪一重先挡都出局。

**第 3 步：server 热下线一个白名单内工具——第三重的独占现场**（三重交集"不信客户端快照"的实证）：

```bash
# 1. server 侧下线 getZoneTime（Provider 注册的既有工具，removeTool 照样生效——实测）
curl -s -X DELETE "http://localhost:8083/test0510/admin/tools/getZoneTime"
# 2. 双清单确认下线已传导到 client（现拉）
curl -s "http://localhost:8082/test0510/whitelist/status"
# 3. 用户勾选 getZoneTime 发对话——白名单里有它、用户也勾了，但实时清单里已经没有
curl -s -w "\nHTTP_STATUS=%{http_code}\n" -X POST "http://localhost:8082/test0510/gated-chat" \
  -H 'Content-Type: application/json' \
  -d '{"question":"东京现在几点","tools":["getZoneTime"]}'
```

预期输出（逐字对照——协议面 3→2、模型可见面 2→1：`SyncMcpToolCallbackProvider` 收到变更事件自动失效缓存重拉，§5.5 事件链在框架层自动生效）：

```text
（第 1 步）已下线工具 getZoneTime 并通知清单变更
（第 2 步）协议层（Server 真实暴露）2 个：[resetDeviceClock, getCurrentTime] ｜ 模型可见（白名单后）1 个：[getCurrentTime]
（第 3 步）{"timestamp":"2026-11-28T14:10:03.521Z","path":"/test0510/gated-chat","status":403,"error":"Forbidden","requestId":"4c97a0e8-4"}
HTTP_STATUS=403
```

client 控制台审计行（逐字对照——这一条正是第三重的独占证明：白名单拦不了它，只有现拉的实时清单能）：

```text
[test0510-client] tool-gate requested=[getZoneTime] allowed=[] denied=[getZoneTime]
```

测完把 server 重启一下恢复三个工具（`removeTool` 掉的 Provider 工具重启即回），供后面的形态档验证使用。

**第 4 步（形态档）：勾白名单内工具的正常对话**：

```bash
curl -s -X POST "http://localhost:8082/test0510/gated-chat" \
  -H 'Content-Type: application/json' \
  -d '{"question":"现在几点","tools":["getCurrentTime"]}'
```

预期形态：HTTP 200，回复文字包含当前时间（模型发起 `getCurrentTime` 工具调用后组织回答——回复文字以实际返回为准）；client 控制台审计行逐字为 `requested=[getCurrentTime] allowed=[getCurrentTime] denied=[]`。

**第 5 步（形态档）：不带 tools 纯聊**：

```bash
curl -s -X POST "http://localhost:8082/test0510/gated-chat" \
  -H 'Content-Type: application/json' \
  -d '{"question":"用一句话介绍你自己"}'
```

预期形态：HTTP 200 纯文字回答，**模型本次没有任何工具可调**（问它"现在几点"它会回答自己无法获取实时时间）；审计行逐字为 `requested=[] allowed=[] denied=[]`——空勾选 = 空交集 = 纯聊，这是三重交集语义的自觉结果，不是故障。

> **场景六读法**（与已有场景的分工，两层叠加才完整）：场景二的 `McpToolFilter` 管"**这个连接**默认能看到什么"（全局静态，所有请求同一面）；场景六的门管"**这一次请求**允许挂什么"（每请求动态，交集随用户勾选变化）。只依赖任何一层，另一条路径就是裸奔——只装 filter 的应用，谁写一个请求级挂载的 Controller 就绕过去了；反过来只装门，`AgentController` 的 defaultTools 全量路径也不受门管。server 热下线时，第三重实时清单兜住竞态——这是它与场景五事件链的互补：**事件链管"自动感知与缓存失效"，第三重管"请求落地的最后一道校验"**。

❓ **一问自查**：

1. 场景二把 `resetDeviceClock` 过滤掉之后，协议层 `client.listTools()` 还能看到它吗？这算不算白名单失效？（能看到——白名单收缩的是 Provider 层的模型可见面，协议面照常；"模型看不见 ≠ 连接打不进"，防连接要靠传输层鉴权，§5.3。）
2. client yaml 里写 `type: async` 会发生什么？为什么 server 侧反而要写？（client 侧的 `McpSyncClient`/`ToolCallbackProvider` 整组 Bean 挂在 `type=SYNC` 条件下，写 `async` 它们根本不注册——注入 `List<McpSyncClient>` 直接 `NoSuchElementException`；server 侧的 `type` 是另一个属性（ServerType），WebFlux 栈必须 `async`，两处同名不同义，§4.2。）
3. 场景三客户端没重启就恢复可用，靠的是哪个配置项、哪个动作？（配置项 = `initialized: false`——把握手失败从启动期挪到首调期；动作 = 服务端恢复后再发一次协议调用（或手动 `initialize()`），工具回调清单的首拉失败不会缓存住空结果，下次 `getToolCallbacks()` 自动重拉，§2.4。）
4. 场景一 client 控制台的"调用前 isInitialized=false"是故障吗？什么时候它会是 true？（不是故障——`initialized: false` 语义下启动期不握手，false 是预期状态；服务端在线且 client 启动后已有任意一次协议调用（比如场景二加了启动报告，`listTools()` 在启动阶段就补了握手）时，它才会是 true。）
5. 场景四注册了一个不在线的 Server 地址，为什么面板上看不到它？（注册即握手——`initialize()` 失败的连接被当场关闭、不进注册表，"带病不上线"；面板语义是"表里只有可用连接"。如果你要"注册过但暂不可达"的展示形态，得自己把失败连接也存表并标注状态——那是另一种产品决策，demo 选的是干净语义。）
6. 场景五 client 先打一次 `/tools` 才能收到后续变更事件，说明 `tools/list_changed` 通知走的是什么通道？（Streamable HTTP 的服务端推送流——client 发起协议请求后连接上的推送通道才开启，冷连接没有回传通道，server 的通知无处可送。所以"感知自动"的前提是"通道已建立"，运维上给冷连接配保活 ping 或定期协议调用。）
7. 热上线的 `deviceReport` 为什么在场景五的双清单出口里"模型可见"仍是 2 个？（白名单 `allow` 集合只有两个查询工具——新工具进了协议面、进了事件推送，但被治理层挡在模型面外。热上线 ≠ 自动穿过治理：要让模型用上新工具，白名单也得放行——两层各管各的，§5.3 与本场景叠加生效。）
8. 请求级 `.toolCallbacks(交集)` 挂载的回调，会被场景二的 `McpToolFilter` 再次过滤吗？门里为什么还要自带白名单？（不会——`McpToolFilter` 只作用在 Provider 层清单上，请求级回调是自己 `new SyncMcpToolCallback` 构造的，不经过 Provider。所以门必须自带第一重白名单。两层各管一个面：Provider 层管 `defaultTools` 路径（`AgentController`），门管请求级路径（`ChatGateController`）——只依赖任何一层，另一条路径就是裸奔，场景六读法。）
9. `ChatGateController` 为什么不直接注入 `McpClientConfig` 装好的那只 ChatClient、在它上面 `.toolCallbacks(交集)`？（`prompt()` 是复制构造——default 工具全量带进请求 spec，请求级 `toolCallbacks` 是 addAll **追加**（sources 实证），在它上面追加交集 = 全量 + 交集，"只见交集"是假的。所以注入原型 `ChatClient.Builder`（`@Scope("prototype")`，每次注入拿到全新克隆、零默认工具）每请求现 build——场景六对话出口。）

## 9. 适用场景、总结与闭环地图

### 9.1 适用场景与不适用场景

**适用场景**：

- 企业内部构建统一工具平台，多个 AI Agent 共享同一套工具
- 需要将工具暴露给第三方 LLM 客户端（如 Claude Desktop、VS Code AI）
- 工具团队与 Agent 团队分离，需要独立部署和迭代
- 开源工具生态贡献——构建 MCP Server 供社区使用
- 需要强安全隔离的场景——工具运行在独立沙箱进程中

**不适用场景**：

- 小型项目，工具数量少，没有跨平台复用需求
- 对延迟极度敏感的场景（MCP 的 IPC/网络开销不可忽略）
- 工具逻辑简单，用 `@Tool` 一行注解就能解决
- 单体应用内部，所有工具都在同一个代码仓库

### 9.2 本章总结

| 概念 | 一句话 |
|------|--------|
| **MCP 协议** | LLM 与外部工具/数据源的标准化连接协议，类比 USB-C |
| **Host** | 宿主应用，持有 LLM，管理多个 MCP Client |
| **Client** | MCP 协议客户端，与单个 Server 保持 1:1 连接 |
| **Server** | 能力提供方，独立进程，暴露 Tools / Resources / Prompts |
| **传输方式** | stdio（本地进程）或 Streamable HTTP（远程服务，2025-06 现行标准；HTTP+SSE 已废弃） |
| **消息格式** | JSON-RPC 2.0 |
| **Mcp-Session-Id** | initialize 后服务端分配的会话标识，后续请求必须回带 |
| **OAuth 2.1** | 规范定义的远程 Server 授权流：PKCE + 元数据发现 + 资源指示器 |
| **Spring AI MCP Client** | MCP SDK 的 `McpSyncClient`（注入 List）+ starter 组装的 `ToolCallbackProvider`，接入 ChatClient 用 `defaultTools`（统一入口；`defaultToolCallbacks` 已废弃） |
| **Spring AI MCP Server** | `@Tool` + **显式** `MethodToolCallbackProvider` Bean（无自动注册），type 按栈选 SYNC/ASYNC |
| **Resources / Prompts** | Tools 之外的两类能力：经 SDK 手动消费，分别服务上下文供给与模板触发 |
| **Sampling / Roots / Elicitation** | 三个"反向能力"（Server 请求 Host 配合），默认不开——开了才叫承诺 |
| **错误两层** | JSON-RPC error 是协议错误（走重试/熔断）；`isError=true` 是工具业务错误（交给 LLM 理解） |
| **MCP vs @Tool** | @Tool 是进程内调用（高性能），MCP 是跨进程协议（高复用性）——混合使用是最佳实践 |
| **JSON-RPC 三类报文** | Request 带 `id` 等回应；Response 带 `result`/`error` 二选一；Notification 无 `id` 发完即走（实测回 HTTP 202） |
| **版本协商** | 客户端带最高版发起 → 服务端回"不超所求的最高版" → 客户端不认就断开；SDK 2.0.0 候选集天花板 = 2025-11-25 |
| **keepAlive 不对称** | 服务端传输 Builder 有 `keepAliveInterval`，客户端构建器没有——客户端保活要自建调度 ping |
| **DELETE ≠ 会话失效** | 2.0.0 实测 DELETE 回 200 后会话仍可用——网关会话清理以空闲超时为准 |
| **客户端失败语义** | 默认 `initialized=true` 启动即握手（不在线→启动失败，fail-fast）；`false` 转为"启动成功、首调补握手"——服务端恢复后调用或手动 `initialize()` 即自愈，无需重启（实测） |
| **McpToolFilter 白名单** | 声明一个 Bean 即生效；过滤发生在 Provider 层（模型可见清单），协议层 `listTools()` 不受影响——模型看不见 ≠ 连接打不进 |
| **工具名冲突消解** | 默认重名才加 `alt_<N>_<名>`（全局计数，实测 `echo`/`alt_1_echo`），连接名不进默认前缀——要可读命名空间自定义 `McpToolNamePrefixGenerator`，`noPrefix()` 可关 |

#### 全链路闭环地图：一侧知识拼成一张图

MCP 的知识散落在协议（本篇）、服务端（11-MCP服务端开发与治理篇）、安全（12/05 篇）、观测（13/11 篇）与项目工程（项目 03 / 项目 08）里——架构师要能把它拼回一张闭环图。下图用一次真实的工具调用走完整个环（含动态变更回流），参与者从左到右就是企业拓扑：

```mermaid
sequenceDiagram
    participant Llm as LLM（模型）
    participant App as 业务应用（ChatClient）
    participant Cl as MCP Client（自动装配）
    participant Gw as 网关/鉴权（企业控制面）
    participant Srv as MCP Server（工具方）
    participant Obs as 观测与审计

    Note over App,Cl: 装配期：握手 + tools/list（协议面）<br/>经 McpToolFilter 白名单 → 工具回调清单（模型可见面，§5.3）
    App->>App: defaultTools 注入 ChatClient（§3.2）
    Llm->>App: 发起 tool call（模型选了某个工具）
    App->>Cl: ToolCallback.call(参数 JSON)
    Cl->>Gw: tools/call（带会话头与凭证，§5.6）
    Gw->>Obs: 鉴权审计 + span 起点
    Gw->>Srv: 转发到工具方服务端
    Srv->>Srv: 执行工具（业务失败→isError=true；<br/>方法/工具不存在→协议 error，§4.4）
    Srv-->>Gw: CallToolResult
    Gw->>Obs: 指标/日志落点 + span 结束
    Gw-->>Cl: 结果回传
    Cl-->>App: 结果文本回给模型继续推理
    Note over Srv,App: 运行期回流：服务端动态上下线工具<br/>→ tools/list_changed → McpToolsChangedEvent → 清单自动刷新（§5.5）
```
