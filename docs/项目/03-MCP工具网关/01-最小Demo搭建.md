# 项目 03：MCP 工具网关 — 01-最小 Demo：单 Server 对接

> **定位**：本文是动工第一篇——把网关的**最小闭环**装进一个模块化单体的最小内核：启动时自动握手一个 filesystem MCP Server、把它的工具清单缓存进注册中心、再开两个 HTTP 出口（查清单、调工具）。读完你将拥有 v1：**能查能调，但只有一个 Server、清单静态、无权限无审计**——这些"还没有"正是 02 篇的入场券。
>
> 读者画像：已按 [00-需求分析与架构设计] 看懂蓝图，准备动手写代码。前置阅读：00 篇 §3.1（学习态映射规则 + 五条代码规则 + 目录树）。
>
> 「遇到阻塞？→ [教程 05-SpringAI核心机制/10-MCP协议 §2-§3]（客户端配置与消费）、[教程 23-SpringAI2-API基准/01-MCP真实API与坐标]（API 真值基准）」

## 1. 为什么最小 Demo 从"一个 Server"开始，而不是直接搭多 Server 网关

### 1.1 四问（首迭代豁免）

首迭代没有"上一版"，四问按起点形态回答：

| 四问 | v1 的回答 |
|------|----------|
| 新增了什么需求 | 网关的最小立身之本：**能发现、能调用**——启动握手一个 Server、清单缓存成册、HTTP 出口可查可调 |
| 影响了哪些模块 | 全新代码库：controller / registry / model / config 四个目录，六个类 |
| 架构如何演进 | 从"无"到"模块化单体"：v0 单链路 `ToolGatewayController` → `ToolRegistry` → `McpSyncClient` → filesystem Server |
| 上一版的痛点 | **首迭代豁免**——痛点是**将要暴露的**：单 Server、清单静态、无监控审计、无权限（见 §6，供 02 篇决策） |

**一句话核对**：四问答案与 [00 篇 §2 演进路线] 中 v1 行的交付物（filesystem Server 对接：工具清单 + HTTP 调用，静态注册）一致。

### 1.2 演进策略：为什么 v0 不引入 ToolRouter 与连接池

三问先行：**工具路由引擎（`ToolRouter`）此刻是干什么的？** 多 Server 场景下"按工具名找到对应的那一个连接再调用"的解析层。**为什么此刻不需要？** v0 只有一个 `McpSyncClient`，没有"多个 Server 中选一个"的路由问题——调用逻辑暂居 `ToolRegistry`（它已同时持有清单缓存与连接引用）。**不引入会怎样？** 提前引入就是为一个 Client 写"路由"，读者多背一个类却看不到它解决的问题；02 篇引入连接池时，`ToolRouter` 才有真实的路由职责（[00 篇 §8.1 账本]：ToolRouter 归 02 篇）。连接池同理——一条连接不需要"池"。口诀：**边界进程内练熟，抽象在第二实例出现时才长出来。**

### 1.3 一次开工推演：发现闭环 + 调用闭环的最短路径（本篇剧情预览）

动笔前先推演"Agent 问一句'有哪些工具'、调一次'读文件'都得到回答"的最短调用链——本篇五步就是把这条链一节节接起来：

| 步骤 | 新增角色（出现步骤） | 一句话职责 |
|---|---|---|
| 步 1 | 工程骨架（pom + 两段式配置 + `mcp-servers.json` + 启动类） | 应用起得来、MCP 握手自动完成 |
| 步 2 | `ToolInfo` + `ToolRegistry` + `GatewayInitializer` | `tools/list` 结果缓存成册 |
| 步 3 | `ToolGatewayController`（清单 + search） | HTTP 出口：外部能看见工具 |
| 步 4 | `ToolCallRequest/Result` + `GatewayError` + registry 增 `call` | HTTP 出口：外部能用上工具，失败结构化 |
| 步 5 | 回归冒烟 + 纪律自查 | 闭环可重复地通 |

**v1 有意"不管"的四件事**（不是遗漏，是 00 篇 §2 演进纪律）：多 Server（02 篇池化）、动态发现（02 篇）、权限与审计（03/02 篇）、容错熔断（03 篇）。

### 1.4 本篇接口与数据流转全景（开工前先扫一眼）

开工前先看三张图，后文每一步都在填这三张图。

**图 ① 接口时序图** —— 本篇三个对外接口：清单与搜索走内存缓存（不碰 JSON-RPC），调用走完整 JSON-RPC 往返。时序图的看点是**"哪条路碰下游、哪条路不碰"**：

```mermaid
sequenceDiagram
    autonumber
    actor AG as Agent（HTTP 调用方）
    participant C as ToolGatewayController
    participant R as ToolRegistry
    participant M as McpSyncClient
    participant FS as filesystem Server

    AG->>C: GET /demo03/tools（清单）
    C->>R: listAll()
    R-->>C: List⟨ToolInfo⟩（内存缓存）
    C-->>AG: JSON 数组

    AG->>C: GET /demo03/tools/search?keyword=read
    C->>R: listAll() 后内存过滤
    C-->>AG: 过滤后 JSON 数组

    AG->>C: POST /demo03/tools/call（toolName, arguments）
    C->>R: Mono.fromCallable → boundedElastic 执行
    R->>R: find(toolName)
    alt 工具存在
        R->>M: callTool(new CallToolRequest(name, args))
        M->>FS: tools/call（JSON-RPC）
        FS-->>M: CallToolResult（TextContent）
        M-->>R: 解包 → ToolCallResult（success=true）
    else 工具不存在
        R-->>R: 结构化失败（errorMessage + fix 提示）
    end
    R-->>AG: JSON（success / content / errorMessage / fix / durationMs）
```

**图 ② 数据流转因果图** —— 时序图答"谁跟谁说话"，这张答"**数据在网关内部怎么流转、清单从哪来**"。读法两条：**一个节点就是一次调用**（类名 · 方法(入参) → 返回值），**一根箭头就是一次交接**（`·` 前是发出去的、`·` 后是回来的）；虚线节点 `GatewayInitializer` 是**装配期**的一次性动作，其余全是运行期。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    U(["起点 · 终端里的 curl<br/>GET /demo03/tools · POST /demo03/tools/call"])
    C["✍ ToolGatewayController<br/>list() / call(ToolCallRequest) → Mono⟨ToolCallResult⟩"]
    BE["⚙ boundedElastic<br/>subscribeOn 把阻塞执行挪出 EventLoop"]
    R["✍ ToolRegistry<br/>listAll() → List⟨ToolInfo⟩<br/>call(toolName, args) → ToolCallResult"]
    TI["🟪 toolCache<br/>Map⟨globalId, ToolInfo⟩<br/>globalId = serverName.toolName"]
    I["✍ GatewayInitializer（装配期·一次）<br/>onReady() → registry.refresh()"]
    M["🔌 McpSyncClient<br/>callTool(CallToolRequest) → CallToolResult"]
    FS["⚙ filesystem Server（npx 子进程）<br/>读文件 · 列目录 · v1 的全部能力来源"]
    E(["终点 · 终端屏幕上的样子<br/>{'toolName':'filesystem.read_file','success':true,<br/>'content':'Hello from MCP Gateway!','durationMs':38}"])

    U -->|"去 ⟶ HTTP 请求<br/>回 ⟵ JSON"| C
    C -->|"清单查询（不走下游）"| R
    C -->|"调用查询 · subscribeOn"| BE
    BE -->|"阻塞段在这执行"| R
    I -.->|"应用就绪事件触发 refresh · 装填缓存"| R
    R <-->|"缓存条目装填与读取"| TI
    R <-->|"去 ⟶ CallToolRequest(name, args)<br/>回 ⟵ CallToolResult（isError/content）"| M
    M <-->|"去 ⟶ tools/call JSON-RPC · 回 ⟵ TextContent"| FS
    R -->|"成功/失败统一包成 ToolCallResult"| E
    TI ~~~ BE
```

**图 ③ 单次请求全流程数据图** —— 拿**一条真实 curl** 走完全程，每个方法进去什么、出来什么，全用同一次请求的真实值。标记：✍ 你要手写 / 🔌 你接线 / ⚙ 框架内部；底色：🟩 手写类 · 🟦 框架类 · 🟪 数据契约 · ⬜ 框架内部与终端。

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    CUR(["起点 · 终端<br/>curl -s -X POST localhost:8081/demo03/tools/call<br/>-H 'Content-Type: application/json'<br/>-d '{'toolName':'read_file','arguments':{'path':'/tmp/mcp-workspace/hello.txt'}}'"])

    C1["① ✍ ToolGatewayController<br/>call(@RequestBody ToolCallRequest)"]
    REQ["🟪 ToolCallRequest<br/>record(toolName=read_file, arguments={path=…hello.txt})"]
    C2["② ✍ subscribeOn 调度<br/>Mono.fromCallable(() → registry.call(…))<br/>.subscribeOn(Schedulers.boundedElastic())"]
    C3["③ ✍ ToolRegistry<br/>call('read_file', {path=…})"]
    FND["🟪 find 两级查找<br/>短名 read_file → 补前缀 → filesystem.read_file"]
    C4["④ 🔌 McpSyncClient<br/>callTool(new CallToolRequest('read_file', {path…}))"]
    FS["⑤ ⚙ filesystem Server<br/>读 /tmp/mcp-workspace/hello.txt"]
    EXT["⑥ ✍ extractText<br/>TextContent.text() → 'Hello from MCP Gateway!'"]
    RES["🟪 ToolCallResult<br/>record(toolName=filesystem.read_file, success=true,<br/>content=Hello from MCP Gateway!, durationMs=38)"]

    ENDD(["终点 · 终端屏幕上的样子<br/>{'toolName':'filesystem.read_file','success':true,<br/>'content':'Hello from MCP Gateway!',<br/>'errorMessage':null,'fix':null,'durationMs':38}"])

    CUR -->|"去 ⟶ HTTP 报文（JSON 两对键值）"| C1
    C1 -. "Jackson 按 record 字段名反序列化" .-> REQ
    C1 -->|"registry.call(toolName, arguments)"| C2
    C2 -->|"boundedElastic 线程上执行"| C3
    C3 -.->|"查缓存补全限定名"| FND
    C3 -->|"阻塞调用（此刻不在 EventLoop 上）"| C4
    C4 <-->|"去 ⟶ JSON-RPC tools/call · 回 ⟵ CallToolResult"| FS
    C4 -->|"result.content() 交回 registry"| EXT
    EXT -->|"包成 ToolCallResult"| RES
    RES -->|"Mono 回到 EventLoop → JSON"| ENDD

    style CUR fill:#f5f5f5
    style C1 fill:#e8f5e9
    style C2 fill:#e8f5e9
    style C3 fill:#e8f5e9
    style C4 fill:#e3f2fd
    style FS fill:#e3f2fd
    style EXT fill:#e8f5e9
    style REQ fill:#ede7f6
    style FND fill:#ede7f6
    style RES fill:#ede7f6
    style ENDD fill:#f5f5f5
```

## 2. 动手前：工程基线与环境准备

### 2.1 环境准备：一个下游 MCP Server（2 分钟）

filesystem Server 是官方维护的文件操作 MCP Server，用 `npx` 拉起，**无需写任何 Server 代码**：

```bash
# 确保 Node.js 已安装（npx 需要）
node --version   # v20+

# 创建工作目录并写入测试文件（Server 的可访问范围将限制在这个目录）
mkdir -p /tmp/mcp-workspace
echo "Hello from MCP Gateway!" > /tmp/mcp-workspace/hello.txt
```

### 2.2 本篇结束时你建成的结构总览

> **代码按步骤逐步出现，不要提前抄**（每目录一句话用途，铁律九；两层包组织约定见 [00 篇 §3.1]）：

```
demo.demo03
├── ApplicationDemo03.java   # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
├── controller/              # 步骤 3/4：ToolGatewayController（清单 / search / call 三个端点）
├── registry/                # 步骤 2/4：ToolRegistry（*Registry 固定后缀即目录；v0 调用执行暂居此处）
├── model/                   # 步骤 2/4：ToolInfo / ToolCallRequest / ToolCallResult（跨步骤契约，一类型一文件）
└── config/                  # 步骤 1/2：两段式配置 + GatewayInitializer（应用就绪后触发清单拉取）
```

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架 + MCP 客户端连接跑起来

**为什么**：四件事各就各位。① **pom 三件套**——webflux（响应式 Web）、mcp-client（连接下游）、actuator（验证三出口之一）；② `application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo03.yaml`——**profile 名必须与配置文件名逐字一致**，否则配置整份不生效（单工程最常见翻车点）；③ 启动类放包根 `demo.demo03`，组件扫描才能覆盖全部子包；④ `mcp-servers.json` 是 Spring AI MCP 客户端要求的**线格式配置文件**（框架按固定格式读取，不是代码里手写 JSON，不受本体系"禁手写 JSON"约束）——它声明"下游有哪些 Server、用什么命令拉起"。

`pom.xml`（完整文件；BOM 锁版本，三件套不加版本号）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>
    <groupId>demo</groupId>
    <artifactId>demo03</artifactId>
    <version>0.1.0</version>
    <name>demo03</name>
    <properties>
        <java.version>21</java.version>
    </properties>
    <dependencyManagement>
        <dependencies>
            <dependency>                                <!-- BOM 统一锁 Spring AI 版本 -->
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>2.0.0</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>
    <dependencies>
        <dependency>                                    <!-- 响应式 Web：SSE/JSON 出口的载体 -->
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <dependency>                                    <!-- MCP 客户端：连接下游 Server（真实坐标见教程 23/01） -->
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-starter-mcp-client</artifactId>
        </dependency>
        <dependency>                                    <!-- actuator：验证三出口之一 /actuator/metrics -->
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <dependency>                                    <!-- Lombok：@Slf4j 日志注解 -->
            <groupId>org.projectlombok</groupId>
            <artifactId>lombok</artifactId>
            <optional>true</optional>
        </dependency>
    </dependencies>
    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]   # .env 环境变量注入（密钥不进版本库）
  profiles:
    active: demo03                            # 激活业务配置 application-demo03.yaml
```

`src/main/resources/application-demo03.yaml`（业务配置，新建）：

```yaml
server:
  port: 8081                        # 单应用单端口；MCP/网关的 HTTP 出口全走这里

spring:
  application:
    name: demo03
  ai:
    mcp:
      client:
        stdio:
          # MCP 客户端通过 stdio 连本地 Server（键：spring.ai.mcp.client.stdio.servers-configuration）
          servers-configuration: classpath:mcp-servers.json

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics   # 验证三出口之一：/actuator/metrics

logging:
  level:
    org.springframework.ai.mcp: DEBUG  # 看到 MCP 握手过程（本步验证要用）
    demo.demo03: INFO
```

> **一个刻意的"不抄"**：很多网关示例会给 WebFlux 工程配 `server.threads.virtual.enabled=true` 当"阻塞兜底"。本篇不配——该开关作用于 Servlet 栈（Tomcat/Jetty）的线程池，**对 Netty EventLoop 不生效**；阻塞调用的正路是步骤 4 的 `Schedulers.boundedElastic()` 显式调度，不靠开关兜底（[教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。

`src/main/resources/mcp-servers.json`（框架线格式文件，新建）：

```json
{
  "mcpServers": {
    "filesystem": {
      "command": "npx",
      "args": [
        "-y",
        "@modelcontextprotocol/server-filesystem",
        "/tmp/mcp-workspace"
      ]
    }
  }
}
```

`demo/demo03/ApplicationDemo03.java`：

```java
package demo.demo03;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 全项目唯一 main：放包根让组件扫描覆盖全部子包。 */
@SpringBootApplication
public class ApplicationDemo03 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo03.class, args);
    }
}
```

**✅ 立即验证**：

```bash
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效；MCP 行说明握手完成——文案随版本略异，关键是 `filesystem` 与 initialize 出现）：

```
Netty started on port 8081
DEBUG o.s.ai.mcp.client - Starting MCP client for server: filesystem
DEBUG o.s.ai.mcp.client - Sending initialize request...
Started ApplicationDemo03 in 3.1 seconds
```

```bash
curl http://localhost:8081/actuator/health
# 预期输出：
# {"status":"UP"}
```

失败排查：`Connection refused` → npx 没跑起来（先 `node --version`；首次运行 npx 要下载包，耐心等）；配置不生效（端口 8080）→ `active: demo03` 与文件名 `application-demo03.yaml` 是否逐字一致。

这一步背后发生的事（`spring-ai-starter-mcp-client` 自动配置完成，无需你写一行客户端代码）：

```mermaid
sequenceDiagram
    participant App as 网关应用启动
    participant SDK as Spring AI MCP 自动配置
    participant FS as filesystem Server（npx 子进程）

    App->>SDK: 读 mcp-servers.json（stdio.servers-configuration）
    SDK->>FS: npx 启动子进程
    FS-->>SDK: 进程就绪
    SDK->>FS: initialize（JSON-RPC，启动时自动完成）
    FS-->>SDK: 能力声明（支持 tools）
    Note over SDK: McpSyncClient Bean 就绪（此时尚未拉取工具清单）
```

> **MCP 客户端配置详解** → [教程 05-SpringAI核心机制/10-MCP协议 §2.2]：stdio 与 Streamable HTTP 两种传输的选择策略、`mcp-servers.json` 完整格式、连接失败语义与 `initialized` 开关。

### 步骤 2：工具发现（注册中心 + 就绪触发）

**为什么**：三问先行。①**`ToolRegistry` 是干什么的**——工具清单的缓存层：把 `tools/list` 的结果缓存成 `ToolInfo`，后续所有查询（HTTP 端点、权限过滤、审计）都从它读，不再每次打 JSON-RPC；②**为什么此刻需要**——下一步的清单端点就要读它；不缓存的话每个 HTTP 请求都要等一次 Server 往返，且权限/审计（02/03 篇）没有统一的清单数据源；③**为什么这么写**——v0 单 Server，注入自动装配的 `List<McpSyncClient>` 再取第一个（自动配置只产 **List 型 Bean**——单 Server 也是 List，Spring 不做元素级解析，按单个注入启动即 `NoSuchBeanDefinitionException`；客户端已完成 initialize，见步骤 1 时序图）；清单拉取放在 `ApplicationReadyEvent` 而非 `@PostConstruct`——事件在全部 Bean 初始化、Web 服务器启动之后触发，此时握手必已完成（`@PostConstruct` 执行顺序不保证在其他 Bean 就绪之后）。类落 `registry/` 目录——`*Registry` 是惯例固定后缀，类名结尾与目录逐字对应（[00 篇 §3.1] 纪律）。

`demo/demo03/model/ToolInfo.java`（record 契约：一个 MCP 工具的元数据；跨步骤消费，一类型一文件）：

```java
package demo.demo03.model;

import java.util.Map;

/**
 * 工具元数据——直接映射 MCP Server tools/list 返回的单个工具。
 *
 * @param serverName   来源 Server 名称（如 "filesystem"）
 * @param name         工具名（如 "read_file"）
 * @param description  工具描述（LLM 判断何时调用的唯一依据）
 * @param inputSchema  参数 JSON Schema——MCP SDK 2.0.0 的 Tool.inputSchema()
 *                     真实返回 Map（javap 实证；旧版 ToolInputSchema 类型已不存在，ADR 03-04）
 */
public record ToolInfo(
        String serverName,
        String name,
        String description,
        Map<String, Object> inputSchema
) {
    /** 全局唯一标识：serverName.toolName，避免不同 Server 的同名工具冲突（ADR 03-02）。 */
    public String globalId() {
        return serverName + "." + name;
    }
}
```

`demo/demo03/registry/ToolRegistry.java`（单实现直接写类，不建 interface+impl）：

```java
package demo.demo03.registry;

import demo.demo03.model.ToolInfo;
import io.modelcontextprotocol.client.McpSyncClient;      // MCP SDK 类型（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 工具注册中心：从 MCP Server 拉取工具清单并缓存（v0 单 Server 版）。 */
@Service
public class ToolRegistry {

    // 自动装配只有 List<McpSyncClient> 型 Bean（单 Server 也是 List，Spring 不做元素级解析）
    // ——按 List 注入，用时取第一个；02 篇连接池顺势把"取第一个"升级为按名路由
    private final List<McpSyncClient> mcpClients;
    // v0 只有一个下游 Server，名字写死；02 篇连接池接管后此字段退役
    private final String serverName = "filesystem";

    // 全局工具缓存：globalId → ToolInfo（ConcurrentHashMap：refresh 与 HTTP 读并发）
    private final Map<String, ToolInfo> toolCache = new ConcurrentHashMap<>();

    public ToolRegistry(List<McpSyncClient> mcpClients) {
        this.mcpClients = mcpClients;
    }

    /** 拉取工具清单并缓存（GatewayInitializer 在应用就绪后触发）。 */
    public void refresh() {
        // MCP SDK 2.0.0 真实签名：listTools() 返回 ListToolsResult，需 .tools() 解包
        ListToolsResult result = mcpClients.getFirst().listTools();
        toolCache.clear();          // 全量重建：Server 端清单是事实源，本地不做增量合并
        for (Tool tool : result.tools()) {
            ToolInfo info = new ToolInfo(serverName, tool.name(), tool.description(), tool.inputSchema());
            toolCache.put(info.globalId(), info);
        }
    }

    /** 全部已缓存工具。 */
    public List<ToolInfo> listAll() {
        return new ArrayList<>(toolCache.values());
    }
}
```

`demo/demo03/config/GatewayInitializer.java`：

```java
package demo.demo03.config;

import demo.demo03.registry.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 应用就绪后拉取一次工具清单（v0 静态加载；02 篇换动态发现）。 */
@Slf4j
@Component
public class GatewayInitializer {

    private final ToolRegistry registry;

    public GatewayInitializer(ToolRegistry registry) {
        this.registry = registry;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        // 用就绪事件而非 @PostConstruct：此时握手必已完成（见步骤 2 三问）
        registry.refresh();
        log.info("工具注册中心已刷新，共 {} 个工具", registry.listAll().size());
    }
}
```

**✅ 立即验证**：

```bash
mvn spring-boot:run | grep "工具注册中心已刷新"
# 预期输出（数字随你的 server-filesystem 版本而异，新版约 11 个；≥1 即发现闭环成立）：
# ... INFO ... GatewayInitializer - 工具注册中心已刷新，共 11 个工具
```

失败排查：日志行不出现 → ①`GatewayInitializer` 没被扫到（启动类是否在 `demo.demo03` 包根）；②抛异常 → `listTools()` 签名写错（核对 `ListToolsResult` 解包写法，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §2.2）。

### 步骤 3：工具清单端点（HTTP 出口）

**为什么**：①**`ToolGatewayController` 是干什么的**——网关对 Agent 侧的第一个 HTTP 出口，把注册中心缓存的清单暴露出去；②**为什么此刻需要**——步骤 2 的日志只能证明"网关自己知道有 11 个工具"，接口验证的铁则是有 HTTP 出口才算闭环成立，外部（未来的 Agent）才能消费；③**为什么这么写**——Controller 是最薄壳（只转发，零业务逻辑，业务全在 `registry/`）；凡是挂 `@RestController` 对外暴露 HTTP 的类一律叫 `XxxController`（名字即角色）；路由统一带 `/demo03` 前缀。清单读的是内存缓存，非阻塞，直接同步返回。

`demo/demo03/controller/ToolGatewayController.java`：

```java
package demo.demo03.controller;

import demo.demo03.model.ToolInfo;
import demo.demo03.registry.ToolRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 工具网关 REST 端点：清单与搜索（对应 MCP tools/list 的 HTTP 出口）。 */
@RestController
@RequestMapping("/demo03/tools")
public class ToolGatewayController {

    private final ToolRegistry registry;

    public ToolGatewayController(ToolRegistry registry) {
        this.registry = registry;
    }

    /** 全部工具清单（读内存缓存，非阻塞）。 */
    @GetMapping
    public List<ToolInfo> list() {
        return registry.listAll();
    }

    /** 按关键词过滤（匹配工具名或描述）。 */
    @GetMapping("/search")
    public List<ToolInfo> search(@RequestParam String keyword) {
        return registry.listAll().stream()
                .filter(t -> t.name().contains(keyword)
                        || (t.description() != null && t.description().contains(keyword)))
                .toList();
    }
}
```

**✅ 立即验证**（应用保持运行，新开终端）：

```bash
curl -s http://localhost:8081/demo03/tools | grep -o '"name":"[^"]*"'
# 预期输出（节选，全量以你的 server-filesystem 版本为准）：
# "name":"read_file"
# "name":"write_file"
# "name":"list_directory"
# "name":"search_files"
# ...

curl -s "http://localhost:8081/demo03/tools/search?keyword=read"
# 预期输出：只含名字或描述里带 read 的工具（read_file / read_multiple_files），单元素 JSON 数组
```

失败排查：404 → Controller 没被扫到（启动类是否在包根）或路由漏了 `/demo03` 前缀；空数组 `[]` → 步骤 2 的 refresh 没执行（回看启动日志"已刷新"行）。

### 步骤 4：工具调用闭环（tools/call 的 HTTP 出口）

**为什么**：①**这两个 record 是干什么的**——`ToolCallRequest` 是调用请求（工具名 + 参数键值），`ToolCallResult` 是统一结果包装：成功失败都返回结构化 record 而不是把异常抛成 HTTP 500（调用方拿 `success`/`errorMessage`/`fix` 做判断，`fix` 给"下一步怎么办"的可行动提示）；②**为什么此刻需要**——清单端点只解决了"看到工具"，本步解决"用上工具"，v1 的最小闭环才完整；③**为什么这么写**——两个关键决策：

**决策一：调用逻辑暂居 `ToolRegistry`**（增量演化，不新建类）。v0 只有一个连接，"调用"就是"find + callTool"两行，单独成类没有收益；02 篇多连接时拆出 `ToolRouter`（[00 篇 §8.1 账本] 已排）。

**决策二：阻塞调用显式挪出 EventLoop**。`McpSyncClient` 是**同步客户端**——`callTool()` 内部阻塞等待 JSON-RPC 响应。而 WebFlux 的请求处理跑在 Netty EventLoop 上，铁律禁止在 EventLoop 上 block（一个慢工具会卡死同 EventLoop 的所有请求）。正确姿势是 `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`：把阻塞执行交给 boundedElastic 线程池，EventLoop 只负责挂起/恢复响应（[教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。

`demo/demo03/model/ToolCallRequest.java`：

```java
package demo.demo03.model;

import java.util.Map;

/**
 * 工具调用请求。
 *
 * @param toolName  工具名：全名（filesystem.read_file）或短名（read_file，单 Server 时可用）
 * @param arguments 工具参数（工具 inputSchema 的 properties 对应的键值）
 */
public record ToolCallRequest(
        String toolName,
        Map<String, Object> arguments
) {}
```

`demo/demo03/model/ToolCallResult.java`：

```java
package demo.demo03.model;

/**
 * 工具调用结果——统一成功/失败包装，避免用异常传递工具失败。
 *
 * @param toolName     实际调用的工具全名（filesystem.read_file）
 * @param success      是否成功
 * @param content      返回文本内容（成功时）
 * @param errorMessage 失败时说"哪错了"
 * @param fix          失败时说"怎么改"（可行动错误信息）
 * @param durationMs   执行耗时（毫秒）
 */
public record ToolCallResult(
        String toolName,
        boolean success,
        String content,
        String errorMessage,
        String fix,
        long durationMs
) {
    /** 成功工厂：耗时在调用方用 startMs 差值算，record 保持不可变。 */
    public static ToolCallResult success(String toolName, String content, long startMs) {
        return new ToolCallResult(toolName, true, content, null, null, System.currentTimeMillis() - startMs);
    }

    /** 失败工厂：error 说哪错了、fix 说怎么改——调用方不用猜。 */
    public static ToolCallResult failure(String toolName, String error, String fix, long startMs) {
        return new ToolCallResult(toolName, false, null, error, fix, System.currentTimeMillis() - startMs);
    }
}
```

`demo/demo03/registry/ToolRegistry.java` **整类替换为**（本步新增 `call` 执行 + `find` 查找 + `extractText` 结果提取；`refresh`/`listAll` 与步骤 2 逐字一致）：

```java
package demo.demo03.registry;

import demo.demo03.model.ToolCallResult;                 // ★ 本步新增：结果契约
import demo.demo03.model.ToolInfo;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;    // ★ 本步新增：调用请求线格式
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;     // ★ 本步新增：调用响应线格式
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;        // ★ 本步新增：文本内容提取用
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;                               // ★ 本步新增：joining 收集器

/** 工具注册中心：清单缓存 + v0 调用执行（多连接拆分见 02 篇 ToolRouter）。 */
@Service
public class ToolRegistry {

    // 自动装配只有 List<McpSyncClient> 型 Bean（单 Server 也是 List）——按 List 注入，用时取第一个
    private final List<McpSyncClient> mcpClients;
    private final String serverName = "filesystem";

    // 全局工具缓存：globalId → ToolInfo
    private final Map<String, ToolInfo> toolCache = new ConcurrentHashMap<>();

    public ToolRegistry(List<McpSyncClient> mcpClients) {
        this.mcpClients = mcpClients;
    }

    /** 拉取工具清单并缓存（GatewayInitializer 在应用就绪后触发）。 */
    public void refresh() {
        ListToolsResult result = mcpClients.getFirst().listTools();   // 与步骤 2 逐字一致
        toolCache.clear();
        for (Tool tool : result.tools()) {
            ToolInfo info = new ToolInfo(serverName, tool.name(), tool.description(), tool.inputSchema());
            toolCache.put(info.globalId(), info);
        }
    }

    /** 全部已缓存工具。 */
    public List<ToolInfo> listAll() {
        return new ArrayList<>(toolCache.values());
    }

    // ★ 本步新增：两级查找——先按全名精确查，再按短名补前缀查（调用方传哪种都能命中）
    public ToolInfo find(String name) {
        ToolInfo exact = toolCache.get(name);
        return exact != null ? exact : toolCache.get(serverName + "." + name);
    }

    // ★ 本步新增：执行工具调用（阻塞方法——调用方负责 subscribeOn 挪出 EventLoop，见 Controller）
    public ToolCallResult call(String toolName, Map<String, Object> arguments) {
        long start = System.currentTimeMillis();          // 耗时口径：从进入本方法起算，含查找与 RPC 往返
        ToolInfo tool = find(toolName);
        if (tool == null) {
            // 失败也是正路：结构化返回 + 可行动提示，不抛异常不打 500
            return ToolCallResult.failure(toolName, "工具不存在：" + toolName,
                    "GET /demo03/tools 查看工具清单", start);
        }
        try {
            // 防御性拷贝：调用方持有的 Map 在 RPC 期间可能被改，快照后再发
            Map<String, Object> args = arguments != null ? Map.copyOf(arguments) : Map.of();
            // MCP SDK 2.0.0 真实签名：callTool(new CallToolRequest(name, args))，非 callTool(String, Map)
            CallToolResult result = mcpClients.getFirst().callTool(new CallToolRequest(tool.name(), args));
            if (Boolean.TRUE.equals(result.isError())) {
                // isError=true 是工具级失败（如路径越界）——语义归 result，不归 HTTP 层
                return ToolCallResult.failure(tool.globalId(), extractText(result),
                        "对照 GET /demo03/tools 里该工具的 inputSchema 检查入参", start);
            }
            return ToolCallResult.success(tool.globalId(), extractText(result), start);
        } catch (Exception e) {
            // 连接层异常（Server 挂了/超时）——同样结构化返回；熔断隔离 03 篇才加
            return ToolCallResult.failure(tool.globalId(), "工具调用异常：" + e.getMessage(),
                    "检查 mcp-servers.json 的 Server 配置与下游 Server 日志", start);
        }
    }

    // ★ 本步新增：提取文本内容（MCP Content 可能是文本/图片/资源，v0 只取 TextContent）
    private String extractText(CallToolResult result) {
        return result.content().stream()
                .filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text())
                .collect(Collectors.joining("\n"));
    }
}
```

`demo/demo03/controller/ToolGatewayController.java` **整类替换为**（本步新增 `/call` 端点；`list`/`search` 与步骤 3 逐字一致）：

```java
package demo.demo03.controller;

import demo.demo03.model.ToolCallRequest;               // ★ 本步新增
import demo.demo03.model.ToolCallResult;                // ★ 本步新增
import demo.demo03.model.ToolInfo;
import demo.demo03.registry.ToolRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;      // ★ 本步新增
import org.springframework.web.bind.annotation.RequestBody;      // ★ 本步新增
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;                              // ★ 本步新增
import reactor.core.scheduler.Schedulers;                        // ★ 本步新增

import java.util.List;

/** 工具网关 REST 端点：清单/搜索（tools/list 出口）+ 调用（tools/call 出口）。 */
@RestController
@RequestMapping("/demo03/tools")
public class ToolGatewayController {

    private final ToolRegistry registry;

    public ToolGatewayController(ToolRegistry registry) {
        this.registry = registry;
    }

    /** 全部工具清单。 */
    @GetMapping
    public List<ToolInfo> list() {
        return registry.listAll();
    }

    /** 按关键词过滤（匹配工具名或描述）。 */
    @GetMapping("/search")
    public List<ToolInfo> search(@RequestParam String keyword) {
        return registry.listAll().stream()
                .filter(t -> t.name().contains(keyword)
                        || (t.description() != null && t.description().contains(keyword)))
                .toList();
    }

    // ★ 本步新增：调用端点。registry.call 内部阻塞等待 JSON-RPC 响应——
    // WebFlux 铁律禁止在 EventLoop 上 block，用 boundedElastic 把阻塞执行挪出 EventLoop
    @PostMapping("/call")
    public Mono<ToolCallResult> call(@RequestBody ToolCallRequest request) {
        return Mono.fromCallable(() -> registry.call(request.toolName(), request.arguments()))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
```

**✅ 立即验证**（重启应用后执行）：

```bash
curl -s -X POST http://localhost:8081/demo03/tools/call \
  -H "Content-Type: application/json" \
  -d '{"toolName":"read_file","arguments":{"path":"/tmp/mcp-workspace/hello.txt"}}'
# 预期输出（content 读回了步骤 2.1 写入的文件；durationMs 本地 stdio 典型几十毫秒）：
# {"toolName":"filesystem.read_file","success":true,"content":"Hello from MCP Gateway!","errorMessage":null,"fix":null,"durationMs":38}

curl -s -X POST http://localhost:8081/demo03/tools/call \
  -H "Content-Type: application/json" \
  -d '{"toolName":"nope"}'
# 预期输出（失败不抛 HTTP 500，结构化返回 + 可行动提示）：
# {"toolName":"nope","success":false,"content":null,"errorMessage":"工具不存在：nope","fix":"GET /demo03/tools 查看工具清单","durationMs":0}
```

失败排查：第一条 `success=false` 且 error 含异常信息 → Server 没起来（回看启动日志 initialize 行）或路径越界（read_file 只能读 `/tmp/mcp-workspace` 内文件，Server 安全限制）；响应 500 → `callTool` 签名写错（必须 `new CallToolRequest(name, args)`，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §2.2）。

这一步的完整调用链路：

```mermaid
sequenceDiagram
    participant C as curl / Agent
    participant Ctrl as ToolGatewayController
    participant BE as boundedElastic 线程
    participant Reg as ToolRegistry
    participant MC as McpSyncClient
    participant FS as filesystem Server

    C->>Ctrl: POST /demo03/tools/call
    Ctrl->>BE: Mono.fromCallable + subscribeOn（阻塞挪出 EventLoop）
    BE->>Reg: call("read_file", {path})
    Reg->>Reg: find → filesystem.read_file
    Reg->>MC: callTool(new CallToolRequest(...))
    MC->>FS: tools/call（JSON-RPC）
    FS-->>MC: TextContent（文件内容）
    MC-->>Reg: CallToolResult（isError=false）
    Reg-->>Ctrl: ToolCallResult{success=true, content}
    Ctrl-->>C: JSON 响应
```

### 步骤 5：回归自查与已知痛点

**为什么**：此刻闭环已通，但"通"要能**重复地通**——重启后工具清单还在吗？失败路径结构化吗？延迟达标吗？用一组可重复执行的接口命令收口，再人工核对一遍命名/路由纪律（依赖规则等静态纪律不属于接口验证，放验收清单人工核对）。

**① 回归冒烟序列**（重启应用后，逐条执行）：

```bash
# 1. 工具发现幂等：重启不丢清单（refresh 每次启动全量重拉）
curl -s http://localhost:8081/demo03/tools | grep -c '"name"'
# 预期输出：11（与你的 server-filesystem 版本一致，≥1 即通过）

# 2. 搜索出口正常
curl -s "http://localhost:8081/demo03/tools/search?keyword=file" | grep -c '"name"'
# 预期输出：≥2（read_file / write_file 等）

# 3. 失败路径结构化：不存在的工具返回 success=false 而非 HTTP 500
curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8081/demo03/tools/call \
  -H "Content-Type: application/json" -d '{"toolName":"nope"}'
# 预期输出：200（错误语义在 body 的 success/errorMessage 里）

# 4. 延迟抽查 5 次取最大值（本地 stdio 口径）
for i in 1 2 3 4 5; do
  curl -s -X POST http://localhost:8081/demo03/tools/call \
    -H "Content-Type: application/json" \
    -d '{"toolName":"list_directory","arguments":{"path":"/tmp/mcp-workspace"}}' | grep -o '"durationMs":[0-9]*'
done
# 预期输出：5 行 durationMs，全部 < 200（本地 stdio 典型 20-60ms）
```

**② 人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] `@RestController` 类名以 `Controller` 结尾；全部端点带 `/demo03` 前缀
- [ ] Controller 零业务逻辑（只参数接收与转发）；业务全在 `registry/`（v0 调用暂居）——**没有 `service/` 目录是本篇的正常形态**（编排主类 02 篇才出现）
- [ ] 无 interface+impl（单实现直接写类）；无 `src/test/`（验证走接口三出口）
- [ ] 客户端类型是 `io.modelcontextprotocol.client.McpSyncClient`；`CallToolRequest`/`ListToolsResult` 来自 `io.modelcontextprotocol.spec.McpSchema`（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 基准）
- [ ] 代码里零手写 JSON 字符串（record + Jackson；`mcp-servers.json` 是框架线格式文件，不受限）


## 4. 验收标准（v0 收口）

| # | 验收项 | 达标标准 | 本篇步骤 |
|---|--------|---------|---------|
| 1 | 骨架可启动 | `/actuator/health` 返回 UP；Netty 8081 | 步骤 1 |
| 2 | 工具发现闭环 | 启动日志"已刷新"≥1 个工具；`/demo03/tools` 可见 read_file | 步骤 2/3 |
| 3 | 工具调用闭环 | `/demo03/tools/call` 读回 hello.txt 内容；失败返回结构化 error+fix | 步骤 4 |
| 4 | 延迟达标 | 本地 stdio 调用 durationMs < 200ms（5 次抽查） | 步骤 5 |

## 5. ADR 演进决策

### ADR 03-03：v0 用"单连接 + 启动静态加载"验证闭环，调用逻辑暂居 Registry

- **决策**：v0 只对接一个 filesystem Server；清单启动时一次性加载；调用执行（find + callTool）直接写在 `ToolRegistry` 里——为后续迭代留三个接口缝：① 清单来源可换（02 篇 `ToolDiscoveryService` 动态发现）；② 调用可拆（02 篇多连接时拆出 `ToolRouter`，Registry 回归纯缓存职责）；③ 三个 Record（`ToolInfo`/`ToolCallRequest`/`ToolCallResult`）全项目复用
- **备选方案**：A. 直接按最终版做多 Server 连接池 + 独立 Router（过早优化——握手/传输/多 Server 冲突这些真实问题一个都没暴露，就先背上全部复杂度）；B. Controller 直连 `McpSyncClient`（无缓存层，权限/审计没有统一清单数据源，02 篇无从下手）
- **取舍理由**：先让 stdio 握手、JSON-RPC 编解码、starter 自动装配这几条真实链路跑通；缝留在外形不变的方法签名上（`refresh`/`listAll`/`call`），后续换实现不动调用方

### ADR 03-04：`inputSchema` 用 `Map<String, Object>` 原样透传（2.0.0 实证修订）

- **决策**：`ToolInfo.inputSchema` 类型为 `Map<String, Object>`，直接承接 MCP SDK 2.0.0 的 `Tool.inputSchema()` 返回值（javap 实证：record 组件就是 Map；旧版的 `ToolInputSchema` 强类型在 2.0.0 已不存在）
- **备选方案**：A. 引入 SDK 强类型——2.0.0 无此类可选；B. 自己拼 JSON 字符串——违反"禁手写 JSON"且转义地狱；C. 网关侧解析 Schema 内部结构做校验——越权（校验是 Server 的事，网关只透传与展示）
- **取舍理由**：网关只负责透传工具定义；`Map` 与 SDK 返回类型零转换、Jackson 直接按对象序列化，`/demo03/tools` 响应里 schema 结构可直接阅读

## 6. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **只支持单 MCP Server**——自动装配只有 List 型 Bean，v0 按 `getFirst()` 取第一个；第二个 Server 出现时注册与调用全部失效（02 篇连接池接管）
2. **清单静态加载**——Server 上线新工具/下线旧工具，网关重启前感知不到
3. **无监控无审计**——每次调用的参数、结果、耗时只活在当次 HTTP 响应里，无从追溯
4. **无权限无容错**——任何调用方能调任何工具；Server 卡死会一直占住 boundedElastic 线程（无超时无熔断）

→ 这四条全部指向**多 Server 连接池 + 动态发现 + 可观测审计**。[02-MCP客户端集成.md](02-MCP客户端集成.md)

## 7. 总结

本篇完成了 MCP 工具网关的最小可行实现：

1. **工程骨架**：单包 `demo.demo03`、启动类 `ApplicationDemo03`、两段式配置（8081 / 单 profile `demo03`）、`mcp-servers.json` 声明下游 Server；`spring-ai-starter-mcp-client` 自动配置在启动时完成 npx 拉起 + initialize 握手。
2. **工具发现**：`ToolRegistry`（`registry/` 目录）把 `listTools()`（返回 `ListToolsResult` 解包）缓存为 `ToolInfo` record；`GatewayInitializer` 挂 `ApplicationReadyEvent` 触发，启动日志可验证。
3. **HTTP 出口**：`ToolGatewayController` 暴露 `/demo03/tools`（清单/search/call 三个端点），最薄壳转发。
4. **调用闭环**：`callTool(new CallToolRequest(name, args))` 真实签名 + `CallToolResult`/`TextContent` 解包；阻塞调用经 `Schedulers.boundedElastic()` 挪出 EventLoop（WebFlux 铁律）；失败路径结构化返回 error+fix。
5. **API 真实性**：全部按 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标] 与本地 jar javap 实证书写——客户端是 MCP SDK 的 `McpSyncClient`（`io.modelcontextprotocol.client`），嵌套类型在 `io.modelcontextprotocol.spec.McpSchema`，`inputSchema()` 为 `Map`（ADR 03-04 修订），无虚构的 `callTool(String, Map)` 裸签名。

**一句话核对**：总结五点分别对应步骤 1/2/3/4 与教程 23-SpringAI2-API基准/01-MCP真实API与坐标 基准，无新增结论。
