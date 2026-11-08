# 02-MCP 客户端集成：多 Server 连接池与可观测

> **定位**：把 v1 的"单 Server 玩具"升级为**多 Server 生产级网关**（v2）——MCP Client 连接池、定时健康检查与故障隔离、工具动态发现、调用指标与审计日志。**本篇组织 = 步骤流**：7 个步骤，每步一小段代码 + `✅ 立即验证`（完整命令 + 预期输出原文 + 一行失败排查，内联本步）。抄完一步、跑一步、看到效果，再进下一步。所有类只在被使用的步骤出现；**学习态全程零新增 Maven 依赖**（审计/元数据内存实现，生产态升级见 §4.3）。
>
> 读者画像：已完成 01 篇最小 Demo，准备让网关同时管住多个 MCP Server。前置阅读：[01-最小Demo搭建](01-最小Demo搭建.md)、[00-需求分析与架构设计 §2/§3.1](00-需求分析与架构设计.md)（演进路线与两层包组织）、[教程 05-SpringAI核心机制/10-MCP协议 §2.4、§5]（客户端装配全景/失败语义/变更事件链——本篇的池化与发现决策全部锚定它）。
>
> 「遇到阻塞？→ [教程 11-企业级架构主干/03-全链路可观测性]（观测三层）、[教程 11-企业级架构主干/04-工具执行可观测与审计]（审计设计）。API 真实性以 [教程 23-SpringAI2-API基准/01-MCP真实API与坐标](../../教程/23-SpringAI2-API基准/01-MCP真实API与坐标.md) 为准（客户端类型 `io.modelcontextprotocol.client.McpSyncClient`、`listTools()` 返回 `ListToolsResult` 解包、`callTool(new CallToolRequest(...))`，全部 javap 实证）。

本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**；每个目录的一句话用途见行尾注释）：

```
demo.demo03
├── controller/
│   └── ToolGatewayController.java   # 步骤 6：改查动态注册中心 + 路由（整类替换 01 篇版本；boundedElastic 纪律保留）
├── pool/                            # 步骤 3/4/7：连接池域——状态机、池、启动注册、健康出口、定时巡检
│   ├── McpConnection.java             # 步骤 3 建 / 步骤 5 增量演化（工具缓存）
│   ├── McpClientPool.java             # 步骤 3：serverName → 连接
│   ├── PoolInitializer.java           # 步骤 3：启动注册（NamedClientMcpTransport 权威名）
│   ├── McpPoolHealthIndicator.java    # 步骤 4：/actuator/health 的 mcpPool 组件
│   └── HealthChecker.java             # 步骤 7：定时 ping 巡检与故障隔离
├── router/
│   └── ToolRouter.java              # 步骤 6 新建（01 篇明确不建——v2 才有"多连接选一条"的路由问题）
├── service/                         # *Service 固定后缀：编排主类
│   ├── ToolDiscoveryService.java      # 步骤 5：定时拉 tools/list 的动态发现
│   └── AuditService.java              # 步骤 6：学习态审计（AuditEntry record 内嵌本类体）
├── config/
│   ├── GatewayProperties.java       # 步骤 2：绑定 gateway.audit.* 配置
│   ├── GatewayConfig.java           # 步骤 2/5：网关装配开关（属性绑定、定时调度）
│   └── GatewayMetrics.java          # 步骤 6：Micrometer 指标定义
└── model/                           # 01 篇已有：ToolInfo / ToolCallRequest / ToolCallResult，本篇零改动
```


## 1. 四问（v1 迭代）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 同时管理 filesystem / postgres / github 三个 MCP Server；连接池生命周期管理；定时健康检查与故障隔离；动态工具发现；调用指标 + 审计日志 |
| **影响了哪些模块** | `ToolRegistry`（01 篇 `registry/` 启动加载版）退役，换 `ToolDiscoveryService` 定时动态发现；`ToolRouter` 整类替换（按 serverName 路由 + 指标 + 审计）；新增 `pool/` 连接池域、`router/` 路由域、`service/` 编排主类（发现/审计）、`config/GatewayProperties`、`config/GatewayMetrics` |
| **架构如何演进** | 单 Client → Client 连接池；启动一次性加载 → 定时轮询动态发现；无监控 → `/actuator/metrics` 指标；无审计 → 内存记录 + 结构化日志行 |
| **上一版痛点是什么** | ① 只支持单 Server（01 篇已按 List 注入取 `getFirst()`——自动装配只有 List 型 Bean，按单个注入连单 Server 都起不来；但 v0 恒取第一个，多 Server 无法路由）② 工具列表不刷新（Server 变更感知不到）③ 无监控无审计（调用参数/结果/耗时无从追溯）④ 无权限控制（留迭代二） |

**一句话核对**：四问与 01 篇 §6 已知痛点 1–4 一一对应（痛点 4 留给 v3）。

### 1.2 目标形态与全景三图（开工前先扫一眼）

v2 的接口面与 v1 相同（三个端点不变），变的是**端点背后的内部结构**：单注册中心换成「发现服务 + 连接池 + 路由 + 记账」四件套。开工前先看三张图，后文每一步都在填这三张图。

**图 ① 接口时序图** —— 三个端点对外不变；时序图的看点是**调用端点背后多出的两跳记账**（指标 + 审计，成功失败都记）：

```mermaid
sequenceDiagram
    autonumber
    actor AG as Agent
    participant C as ToolGatewayController
    participant R as ToolRouter（v2 新增）
    participant P as McpClientPool（v2 新增）
    participant MA as Metrics + Audit（v2 新增）
    participant FS as 下游 Server 连接

    AG->>C: GET /demo03/tools（清单）
    C->>C: discovery.listAll()（动态注册中心，60s 刷新）
    C-->>AG: List⟨ToolInfo⟩
    AG->>C: POST /demo03/tools/call
    C->>R: call(request)（boundedElastic 上执行）
    R->>R: discovery.find(toolName)
    alt 工具存在且连接可用
        R->>P: get(serverName)
        P-->>R: McpConnection（CONNECTED/DEGRADED 可用）
        R->>FS: callTool(CallToolRequest)
        FS-->>R: CallToolResult
    else 找不到 / 已隔离
        R->>R: 统一失败分支 fail(...)
    end
    R->>MA: recordToolCall + record（成功失败都记账）
    R-->>C: ToolCallResult
    C-->>AG: JSON
```

**图 ② 数据流转因果图** —— 答v2 的两个新问题："**三条连接从哪来、怎么保持活着**"（装配期 + 两个周期任务）与"**一次调用穿哪些件**"（运行期）。虚线 = 装配期一次性；粗实线节点 = 两个 `@Scheduled` 周期任务：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    ST["⚙ starter 自动装配（装配期）<br/>List⟨McpSyncClient⟩ + List⟨NamedClientMcpTransport⟩<br/>每 Server 一个客户端 · 同序（ADR 03-06）"]
    PI["✍ PoolInitializer（装配期·一次）<br/>registerAll()：name → pool.register"]
    PO["✍ McpClientPool<br/>Map⟨serverName, McpConnection⟩ · get/getAvailable"]
    CO["🟪 McpConnection<br/>三态状态机 CONNECTED/DEGRADED/DISCONNECTED"]
    HC["✍ HealthChecker（周期 30s）<br/>ping 全部连接 → recordHealthCheck"]
    DS["✍ ToolDiscoveryService（周期 60s）<br/>listTools → registry（globalId 命名空间）"]
    RO["✍ ToolRouter（运行期）<br/>find → pool.get → callTool"]
    MA["✍ GatewayMetrics + AuditService（运行期）<br/>mcp.tool.calls/duration + [audit] 行"]
    E(["终点 · 三个可观察出口<br/>/actuator/metrics/mcp.tool.calls<br/>/actuator/health 组件 mcpPool<br/>grep '[audit]' /tmp/demo03.log"])

    ST -.->|"同序配对注入"| PI
    PI -.->|"启动注册 ×3"| PO
    PO <-->|"状态读写"| CO
    HC -->|"ping 结果写状态机 · 3 次判死 · 1 次自愈"| CO
    DS -->|"只刷可用连接 · 装填工具缓存"| PO
    RO -->|"按 serverName 取连接"| PO
    RO -->|"查清单"| DS
    RO -->|"每次调用记账（成功/失败）"| MA
    MA --> E
    ST ~~~ MA
```

**图 ③ 单次请求全流程数据图** —— 拿**一条真实 curl** 走完 v2 全程（对照 01 篇图③，多出的是路由、池取连接与两笔记账）。标记：✍ 你要手写 / 🔌 你接线 / ⚙ 框架内部；底色：🟩 手写类 · 🟦 框架类 · 🟪 数据契约 · ⬜ 框架内部与终端：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    CUR(["起点 · 终端<br/>curl -s -X POST localhost:8081/demo03/tools/call<br/>-d '{'toolName':'filesystem.read_file','arguments':{'path':'/tmp/mcp-workspace/hello.txt'}}'"])

    C1["① ✍ ToolGatewayController<br/>callTool(@RequestBody ToolCallRequest)"]
    C2["② ⚙ boundedElastic<br/>Mono.fromCallable(router.call).subscribeOn"]
    C3["③ ✍ ToolRouter<br/>discovery.find('filesystem.read_file')"]
    TI["🟪 ToolInfo<br/>globalId=filesystem.read_file · serverName=filesystem"]
    C4["④ ✍ McpClientPool.get('filesystem')<br/>isAvailable 判定（DISCONNECTED 拒绝）"]
    C5["⑤ 🔌 McpSyncClient.callTool<br/>new CallToolRequest('read_file', {path…})"]
    FS["⑥ ⚙ filesystem Server<br/>读 hello.txt"]
    REC["⑦ ✍ 双记账<br/>metrics.recordToolCall(filesystem, read_file, true, cost)<br/>audit.record('anonymous', …)"]
    LOG["🟪 [audit] 日志行<br/>agent=anonymous tool=filesystem.read_file<br/>status=SUCCESS durationMs=41"]

    ENDD(["终点 · 终端 + 两个出口<br/>{'toolName':'filesystem.read_file','success':true,'content':'Hello from MCP Gateway!','durationMs':41}<br/>/actuator/metrics/mcp.tool.calls COUNT +1<br/>[audit] 行 +1"])

    CUR -->|"去 ⟶ HTTP 报文"| C1
    C1 -->|"router.call(request)"| C2
    C2 -->|"boundedElastic 线程执行"| C3
    C3 -.->|"命中注册中心"| TI
    C3 -->|"tool.serverName"| C4
    C4 -->|"可用连接"| C5
    C5 <-->|"去 ⟶ JSON-RPC tools/call · 回 ⟵ CallToolResult"| FS
    C5 -->|"结果 + 耗时"| REC
    REC -.->|"同步写一行"| LOG
    REC -->|"Mono 回 EventLoop → JSON"| ENDD
    TI ~~~ C5

    style CUR fill:#f5f5f5
    style C1 fill:#e8f5e9
    style C3 fill:#e8f5e9
    style C4 fill:#e8f5e9
    style REC fill:#e8f5e9
    style C2 fill:#eeeeee
    style C5 fill:#e3f2fd
    style FS fill:#e3f2fd
    style TI fill:#ede7f6
    style LOG fill:#ede7f6
    style ENDD fill:#f5f5f5
```

## 2. 目标与量化验收（学习态验证出口）

| # | 目标 | 验收（接口三出口：curl / grep 日志 / actuator 指标） |
|---|------|------|
| 1 | 多 Server 管理 | 三个 Server 全部注册进连接池，`/actuator/health` 显示各自状态（步骤 4） |
| 2 | 动态发现 | 每个发现周期输出一条 `[discovery]` 日志行（步骤 5）；Server 侧工具增减的端到端演示在 03 篇（自建 Server 才能在线变工具集） |
| 3 | 健康检查 | kill 掉某 Server：30s 级 ping 失败先降级（DEGRADED），连续 3 次后 DISCONNECTED 并被调用隔离（步骤 7） |
| 4 | 调用可观测 | `curl /actuator/metrics/mcp.tool.calls`、`/actuator/metrics/mcp.tool.duration` 有计数与耗时（步骤 6） |
| 5 | 审计日志 | 每次调用一条 `[audit]` 结构化日志行（参数 + 结果预览 + 状态 + 耗时），行数 = 调用次数（步骤 6） |
| 6 | 性能不回退 | 多 Server 后 `mcp.tool.duration` 的 TOTAL_TIME/COUNT 均值 < 200ms（不含 Server 执行时间；Prometheus quantile 是生产态口径，见 §4.3） |

**本迭代明确不做**：不做权限认证（迭代二）、不做熔断重试（迭代二）、不自建 MCP 服务端（迭代二）、**不落地审计数据库**（学习态内存 + 日志，生产态 PostgreSQL 见 §4.3）。

### 2.1 本节核对（目标可验收性）

- [ ] 六项目标的验收都可观察（health 详情 / `[discovery]` 日志行 / DEGRADED→DISCONNECTED 状态迁移 / metrics 计数 / `[audit]` 行数 / TOTAL_TIME 均值）
- [ ] "连续 3 次隔离"与步骤 3 `McpConnection.FAILURE_THRESHOLD=3` 一致
- [ ] "明确不做"清单与 §6 已知痛点 1–4 对应


## 3. 步骤流（抄一步、跑一步）

启动方式统一（日志重定向到文件，方便 grep）：

```bash
mvn spring-boot:run > /tmp/demo03.log 2>&1 &
```

### 步骤 1：三 Server 线格式配置

**为什么**：①`mcp-servers.json` 是什么——Spring AI MCP 客户端要求的**线格式配置文件**（不是代码内手写 JSON，不受"禁止手写 JSON"约束）：每个键是一个 Server 名，值告诉 starter 用什么命令拉起子进程。②为什么此刻需要——本迭代的目标就是多 Server 管理，三个 Server 才能验证连接池与故障隔离。③为什么选这三个——filesystem 零依赖（npx 即跑）、postgres 演示"依赖外部数据库的 Server"、github 演示"带环境变量凭证的 Server"，三种形态覆盖真实接入谱系。

`src/main/resources/mcp-servers.json`（整文件替换；工作目录 `/tmp/mcp-workspace` 沿用 01 篇）：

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
    },
    "postgres": {
      "command": "npx",
      "args": [
        "-y",
        "@modelcontextprotocol/server-postgres",
        "postgresql://localhost:5432/demo"
      ]
    },
    "github": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-github"],
      "env": {
        "GITHUB_TOKEN": "${GITHUB_TOKEN}"
      }
    }
  }
}
```

三个 Server 的能力与依赖差异（用表格不用图——纯枚举对照表格信息密度更高）：

| Server | 典型工具 | 传输 | 接入前置条件 | 失联时的行为（本篇会验证） |
|--------|---------|------|-------------|--------------------------|
| filesystem | read_file / write_file / list_directory / search_files | stdio | 无（npx 即跑） | —— |
| postgres | query / list_tables / describe_table | stdio | 本地 PG 5432 存在 `demo` 库 | 连不上 → 健康检查降级（正好当故障注入素材） |
| github | create_issue / search_code / list_prs | stdio + env | `GITHUB_TOKEN` 有效 | token 失效 → 同上 |

> 没有本地 PG？把 `postgres` 条目先注释掉即可——故障隔离演练（步骤 7）用 github 失联演示同样成立。

> **多 Server 池的启动韧性语义（2026-11-04 端到端实测，比单连接结论更重要）**：三个（未来 N 个）下游 Server 里只要有一个在启动握手时就起不来，会发生什么？实测两态——默认 `initialized: true` 时 **`mcpSyncClients` Bean 创建直接抛异常、网关启动失败 exit 1**（坏进程的 `IOException: Cannot run program` 向上炸穿装配）；`initialized: false` 时**应用正常启动**（实测 Started in 0.605s），坏连接降级为后台 WARN（`Client failed during connect`，进程照常注入 `List<McpSyncClient>`），随后被本篇的健康巡检判死、调用被隔离——**这正是多 Server 网关想要的语义**。所以本篇从步骤 2 起给业务配置显式加 `initialized: false`：一个下游的生死不应该连累网关的生死，隔离交给连接池（单连接视角的失败语义对照见 [教程 05-SpringAI核心机制/10-MCP协议 §2.4]）。github 那行"token 失效报错"与此是两回事——token 在**调用期**才被消费，握手不受它影响。

| 配置 | 启动时某下游进程起不来 | 后续行为 |
|------|----------------------|---------|
| `initialized: true`（默认） | **网关启动失败**（mcpSyncClients Bean 创建抛异常，实测 exit 1） | ——（根本没起来） |
| `initialized: false`（本篇采用） | 应用正常启动，坏连接后台 WARN 降级 | 健康巡检 ping 判死 → DISCONNECTED 隔离；恢复后 ping 自愈（步骤 7 验证） |

**✅ 立即验证**（重启应用，观察 starter 为每个 Server 各创建一个客户端——DEBUG 日志为辅助观察，主断言在步骤 3 自己代码打的日志行上）：

```bash
grep -E "client for server|filesystem|postgres|github" /tmp/demo03.log | head -6
```

预期输出（DEBUG 级连接日志，每个 Server 一条创建/连接记录；github 对 token 失效不敏感——token 在调用期才被消费，握手不受影响）：

```
DEBUG o.s.ai.mcp.client - Starting MCP client for server: filesystem
DEBUG o.s.ai.mcp.client - Starting MCP client for server: postgres
DEBUG o.s.ai.mcp.client - Starting MCP client for server: github
```

失败排查：日志里只有 filesystem → `mcp-servers.json` 没整文件替换成功（核对三个键都在）。

### 步骤 2：gateway 配置与属性绑定

**为什么**：①这两个类是什么——`GatewayProperties` 是 `gateway.*` 配置的类型化绑定（record + `@ConfigurationProperties`，写错键名/值类型启动即报错，而不是运行期静默失效）；`GatewayConfig` 是网关自己的装配开关。②为什么此刻需要——后面步骤的定时发现/定时巡检要读间隔配置，审计要读记录开关，配置骨架必须先立。③为什么这么写——**只绑 `audit` 子配置**：两个间隔由 `@Scheduled` 的占位符直接从配置消费（注解属性无法引用 Bean 字段，学习态不重复建模）；启动类保持 01 篇的最小形态（统一形态锚点），装配开关收敛到 `config/` 包，`@ConfigurationProperties` record 需要显式 `@EnableConfigurationProperties` 才会发生绑定（常见翻车点：写了注解没开扫描，绑定静默不发生）。

`src/main/resources/application-demo03.yaml`（整文件替换为 v2 全量形态；`initialized: false` 的韧性语义见步骤 1 实测表，`gateway.*` 键在此刻引入，消费方在步骤 5/6/7 出现）：

```yaml
server:
  port: 8081

spring:
  application:
    name: demo03
  ai:
    mcp:
      client:
        initialized: false           # ★ 多 Server 韧性关键：某个下游起不来不连累网关启动（语义见步骤 1 实测表）
        # stdio 连接本地 MCP Server（清单见 mcp-servers.json）
        stdio:
          servers-configuration: classpath:mcp-servers.json

# 网关自定义配置
gateway:
  health-check-interval: 30s     # 步骤 7 HealthChecker 的 @Scheduled 占位符消费
  discovery-interval: 60s        # 步骤 5 ToolDiscoveryService 的 @Scheduled 占位符消费
  audit:                         # 本步被 GatewayProperties 绑定，步骤 6 AuditService 消费
    log-arguments: true
    log-results: true
    max-result-length: 4096

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,configprops
  endpoint:
    health:
      show-details: always       # 不开则 /actuator/health 不显示 components 详情（Boot 默认 never）
  metrics:
    tags:
      application: demo03

logging:
  level:
    org.springframework.ai.mcp: DEBUG
    demo.demo03: INFO
```

`demo/demo03/config/GatewayProperties.java`（新建）：

```java
package demo.demo03.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关配置属性——绑定 application-demo03.yaml 的 gateway 前缀。
 * 学习态只绑 audit 子配置：两个 interval 键由 @Scheduled 占位符直接消费，
 * 不重复建模（注解属性引用不了 Bean 字段，绑了也没人读）。
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(Audit audit) {

    /** 审计记录开关与截断阈值（步骤 6 AuditService 消费）。 */
    public record Audit(
            boolean logArguments,     // 是否记录调用参数
            boolean logResults,       // 是否记录结果预览
            int maxResultLength       // 结果预览最大长度（超出截断）
    ) {}
}
```

`demo/demo03/config/GatewayConfig.java`（新建）：

```java
package demo.demo03.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 网关装配开关：没有它，@ConfigurationProperties 的绑定静默不发生
 * （写了注解但没开扫描 = 最常见的"配置怎么不生效"翻车点）。
 */
@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfig {
}
```

**✅ 立即验证**（重启，用 configprops 端点确认绑定组出现；值为 `******` 脱敏是默认行为，不影响"绑定成功"的结论）：

```bash
curl -s http://localhost:8081/actuator/configprops | grep -c gateway
# 预期输出：1（≥1 即绑定组存在）

curl -s http://localhost:8081/actuator/health | head -c 200
# 预期输出（show-details 生效后能看到 components 字段）：
# {"components":{"mcpPool":...（步骤 4 才有 mcpPool，此刻可能只有 ping/db 等内置组件）},"status":"UP"...
```

失败排查：`grep -c gateway` 为 0 → `GatewayConfig` 没被扫描到（启动类是否在 `demo.demo03` 包根）；启动直接报 `ConfigurationPropertiesBindException` → yaml 里 audit 值类型写错（`max-result-length` 必须是整数）。

### 步骤 3：连接池注册闭环（三个类一个主题）

**为什么**：①连接池是什么——`serverName → 连接` 的进程内映射，外加每条连接的状态机；它是"多 Server 统一路由"的地基（路由引擎按 ToolInfo 里的 serverName 来这里取连接）。②为什么此刻需要——步骤 1 已有三个客户端实例，但它们是散落的 Bean，还没有"按名字取连接"的入口。③为什么这么写——三个类一个主题：`McpConnection` 是状态机（**初始即 CONNECTED**：starter 注入的客户端已完成 initialize 握手，不存在"正在握手"态，枚举里放 `CONNECTING` 是与真实时序不符的常见误区）；`McpClientPool` 用 `ConcurrentHashMap`（读多写少：每次调用都 `get`，注册只在启动时发生，无锁读正合适，ADR 03-05）；`PoolInitializer` 负责把 starter 创建的客户端按**权威名字**注册进池——名字不解析 `mcp-servers.json`，而是直接注入自动配置的 `NamedClientMcpTransport`（javap 实证：它正是 starter 创建客户端的同一份输入，`StdioTransportAutoConfiguration.stdioTransports` 产出、`mcpSyncClients` 按序消费，两个注入列表天然同序，ADR 03-06）。这一段“自动装配给了什么”的全景对照表见 [教程 05-SpringAI核心机制/10-MCP协议 §5.2]。

`demo/demo03/pool/McpConnection.java`（新建）：

```java
package demo.demo03.pool;

import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0.0（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）

import java.time.Instant;

/**
 * MCP 连接描述符：一个 Server 一个连接，承载三态状态机。
 * 初始即 CONNECTED——starter 注入前已完成 initialize 握手，没有"正在握手"态。
 */
public class McpConnection {

    public enum Status { CONNECTED, DEGRADED, DISCONNECTED }

    private static final int FAILURE_THRESHOLD = 3;   // 连续失败 3 次才判死（防瞬时抖动误杀）

    private final String serverName;
    private final McpSyncClient client;               // MCP SDK 真实类型
    private volatile Status status = Status.CONNECTED;
    private final Instant connectedAt = Instant.now();
    private volatile Instant lastHealthCheck;
    private volatile int consecutiveFailures;         // 健康巡检单线程写（@Scheduled 默认单线程调度器）

    McpConnection(String serverName, McpSyncClient client) {
        this.serverName = serverName;
        this.client = client;
    }

    /** 记录一次健康检查：成功清零回 CONNECTED（自愈）；失败累计，满 3 次判 DISCONNECTED。 */
    void recordHealthCheck(boolean healthy) {
        lastHealthCheck = Instant.now();
        if (healthy) {
            consecutiveFailures = 0;
            status = Status.CONNECTED;
        } else {
            consecutiveFailures++;
            status = consecutiveFailures >= FAILURE_THRESHOLD
                    ? Status.DISCONNECTED
                    : Status.DEGRADED;
        }
    }

    /** DEGRADED 仍可用（半开语义：宁可慢试一次，不直接拒）；只有 DISCONNECTED 被隔离。 */
    public boolean isAvailable() {
        return status != Status.DISCONNECTED;
    }

    public String getServerName() { return serverName; }
    McpSyncClient getClient() { return client; }
    public Status getStatus() { return status; }
    public int getConsecutiveFailures() { return consecutiveFailures; }
    public Instant getLastHealthCheck() { return lastHealthCheck; }
}
```

`demo/demo03/pool/McpClientPool.java`（新建）：

```java
package demo.demo03.pool;

import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0.0（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP Client 连接池：serverName → 连接。
 * 读多写少（每次工具调用都 get，注册只在启动时），ConcurrentHashMap 无锁读。
 */
@Component
public class McpClientPool {

    private final Map<String, McpConnection> connections = new ConcurrentHashMap<>();

    /** 注册连接（PoolInitializer 在启动完成时调用）。 */
    public void register(String serverName, McpSyncClient client) {
        connections.put(serverName, new McpConnection(serverName, client));
    }

    /** 按名取连接：未知名抛 IllegalArgumentException，已隔离（DISCONNECTED）抛 IllegalStateException。 */
    public McpConnection get(String serverName) {
        McpConnection conn = connections.get(serverName);
        if (conn == null) {
            throw new IllegalArgumentException(
                    "Unknown MCP server: " + serverName + ", available: " + connections.keySet());
        }
        if (!conn.isAvailable()) {
            throw new IllegalStateException("MCP server '" + serverName + "' is " + conn.getStatus());
        }
        return conn;
    }

    /** 全部连接快照（健康巡检与健康出口遍历用）。 */
    public Map<String, McpConnection> getAll() {
        return Map.copyOf(connections);
    }

    /** 可用连接（动态发现只刷新可用连接，隔离中的不浪费调用）。 */
    public List<McpConnection> getAvailable() {
        return connections.values().stream()
                .filter(McpConnection::isAvailable)
                .toList();
    }
}
```

`demo/demo03/pool/PoolInitializer.java`（新建）：

```java
package demo.demo03.pool;

import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0.0（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）

import org.springframework.ai.mcp.client.common.autoconfigure.NamedClientMcpTransport;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动完成时把 starter 创建的客户端注册进连接池。
 * ⚠ 真实注入是 List<McpSyncClient>（每个 Server 一个，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §2.1），
 * 不存在虚构的 Map<String, McpClient> 注册机制。
 * serverName 权威来源 = NamedClientMcpTransport.name()：它是 starter 创建客户端的
 * 同一份输入，两个注入列表天然同序，无需解析 mcp-servers.json（ADR 03-06）。
 */
@Component
public class PoolInitializer {

    private static final Logger log = LoggerFactory.getLogger(PoolInitializer.class);

    private final List<McpSyncClient> clients;
    private final List<NamedClientMcpTransport> transports;
    private final McpClientPool pool;

    public PoolInitializer(List<McpSyncClient> clients,
                           List<NamedClientMcpTransport> transports,
                           McpClientPool pool) {
        this.clients = clients;
        this.transports = transports;
        this.pool = pool;
    }

    /** ApplicationReadyEvent：此刻客户端握手已完成、Web 服务器已就绪（@PostConstruct 则都未必）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void registerAll() {
        for (int i = 0; i < clients.size(); i++) {
            String name = i < transports.size() ? transports.get(i).name() : "server-" + i;
            pool.register(name, clients.get(i));
            log.info("[pool] registered MCP server '{}' ({}/{})", name, i + 1, clients.size());
        }
    }
}
```

**✅ 立即验证**（重启，grep 自己代码打的注册行——三行、名字与 `mcp-servers.json` 键序一致）：

```bash
grep "\[pool\]" /tmp/demo03.log
# 预期输出：
# [pool] registered MCP server 'filesystem' (1/3)
# [pool] registered MCP server 'postgres' (2/3)
# [pool] registered MCP server 'github' (3/3)
```

失败排查：名字全是 `server-i` → `NamedClientMcpTransport` 注入列表与客户端列表数量不齐（是否混入了非 stdio 传输源；核对 `mcp-servers.json` 三个键都可解析）。

### 步骤 4：连接池健康出口（先让池"看得见"再谈治理）

**为什么**：①它是什么——把池内每个连接的状态暴露到 `GET /actuator/health` 的自定义健康指示器。②为什么此刻需要——连接池此刻是"看不见的内存状态"，治理动作（降级/隔离/恢复）都要先有观察出口才可验证——这正是"内部状态看不到的能力先给接口可观察出口"的落地。③为什么这么写——Boot 4.1 把 `HealthIndicator` 移入独立模块 spring-boot-health，包路径 `org.springframework.boot.health.contributor`（javap 实证，区别于旧版 actuator 包路径）；Bean 名去掉 `HealthIndicator` 后缀就是 health 端点里的组件键（`mcpPoolHealthIndicator` → `components.mcpPool`）。

`demo/demo03/pool/McpPoolHealthIndicator.java`（新建）：

```java
package demo.demo03.pool;

import org.springframework.boot.health.contributor.Health;            // Boot 4.1.0：spring-boot-health 模块（javap 实证）
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 连接池健康出口：把每个 Server 的状态暴露到 GET /actuator/health 的 mcpPool 组件。
 * 全部可用 → UP；任一被隔离 → DOWN（运维一眼看到网关降级）。
 */
@Component
public class McpPoolHealthIndicator implements HealthIndicator {

    private final McpClientPool pool;

    public McpPoolHealthIndicator(McpClientPool pool) {
        this.pool = pool;
    }

    @Override
    public Health health() {
        Map<String, Object> details = new LinkedHashMap<>();
        boolean allAvailable = true;
        for (var entry : pool.getAll().entrySet()) {
            McpConnection conn = entry.getValue();
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("status", conn.getStatus().toString());
            one.put("failures", conn.getConsecutiveFailures());
            details.put(entry.getKey(), one);
            allAvailable &= conn.isAvailable();
        }
        return allAvailable
                ? Health.up().withDetails(details).build()
                : Health.down().withDetails(details).build();
    }
}
```

**✅ 立即验证**：

```bash
curl -s http://localhost:8081/actuator/health
# 预期输出（mcpPool 组件含三个 Server；键序与注册顺序一致）：
# {"components":{"mcpPool":{"details":{"filesystem":{"failures":0,"status":"CONNECTED"},
#   "postgres":{"failures":0,"status":"CONNECTED"},"github":{"failures":1,"status":"DEGRADED"}},
#   "status":"UP"},"diskSpace":{...},"ping":{...},"status":"UP"}
```

失败排查：health 里没有 `mcpPool` → 指示器没被扫描（启动类是否在 `demo.demo03` 包根）或 details 为空（启动后 `PoolInitializer` 未执行完，等 `ApplicationReadyEvent` 后再查）；`status` 字段不显示 → `management.endpoint.health.show-details: always` 没配（步骤 2）。

### 步骤 5：工具动态发现（连接长出工具缓存 + 定时刷新注册中心）

**为什么**：①它是什么——`ToolDiscoveryService` 定时对池内可用连接调 `tools/list`，把工具写入全局注册中心（`serverName.toolName` 命名空间隔离，ADR 03-02），同时把工具缓存到连接上。②为什么此刻需要——01 篇的 `ToolRegistry` 只在启动时拉一次，Server 侧工具变化永远感知不到；动态发现是"配置即接入"目标（NFR4）的主体。

**选型对照：轮询 vs 事件推送（协议原生有第二条路，为什么 v2 先选轮询）**。MCP 协议本身就给"工具清单变更"留了推送通道：Server 侧 `notifyToolsListChanged()` → 客户端 SDK 自动接住 → 发 Spring 事件 `McpToolsChangedEvent(connectionName, List<Tool>)` → 监听方收到即可刷新（整条事件链的装配机制与规格见 [教程 05-SpringAI核心机制/10-MCP协议 §5.5]，`McpSyncToolsChangeEventEmmiter` 是自动装配的现成 Bean，网关零代码即可收到事件）。推送比轮询实时得多，但 v2 仍然先轮询，三个理由：

| 维度 | 轮询（本篇 v2） | 事件推送（协议原生） |
|------|----------------|---------------------|
| 覆盖面 | 连 DEGRADED/恢复中的 Server 也能在恢复后被扫到——**自愈语义简单统一** | 通知只在会话活着时到达——失联期间的变更事件**丢了就是丢了**，恢复后必须补一次全量拉取兜底 |
| 故障模型 | 一个定时器，失败路径就是 warn 日志（本步骤可验证） | 事件链横跨 SDK 回调 → 事件总线 → 监听器，坏一路静默失效，排查面大 |
| 生产正解 | 兜底 | **主通道**：生产形态是"事件触发即时 refresh + 轮询兜底"组合——03 篇端到端演示工具热上下线时再接事件链 |

一句话：**推送管实时，轮询管兜底**——学习态先立轮询这条可独立验证的腿，事件链在 03 篇有真实"热上下线"场景时再合流。③为什么这么写——发现周期用 `@Scheduled` 占位符读配置（改配置文件即可调频，不用改代码）；`listTools()` 返回 `ListToolsResult`，必须 `.tools()` 解包（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §2.2）；`McpConnection` 用**整类替换**长出 `tools` 缓存字段（增量演化，本步才需要）；`GatewayConfig` 整类替换补上 `@EnableScheduling`——没有这个开关，`@Scheduled` 方法**静默不执行**（第二大常见翻车点）。同时 01 篇的 `ToolRegistry` 与 `GatewayInitializer` 从此退役：职责被发现服务接管，删除这两个类（下一步的 Controller 会改注入发现服务）。

先做两处增量演化。

`demo/demo03/config/GatewayConfig.java`（**整类替换**，本步新增 `@EnableScheduling`）：

```java
package demo.demo03.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;   // ★ 本步新增

/**
 * 网关装配开关：属性绑定 + 定时调度。
 * 本步新增 @EnableScheduling——@Scheduled 方法没有它就静默不执行（发现/巡检全失灵）。
 */
@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
@EnableScheduling                                     // ★ 本步新增：没有它 @Scheduled 静默不执行
public class GatewayConfig {
}
```

`demo/demo03/pool/McpConnection.java`（**整类替换**，本步新增 `tools` 缓存与 `getTools()`——★ 已标在新增行；其余与步骤 3 逐字一致）：

```java
package demo.demo03.pool;

import demo.demo03.model.ToolInfo;                       // ★ 本步新增：工具缓存字段类型

import io.modelcontextprotocol.client.McpSyncClient;   // MCP SDK 2.0.0（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;      // ★ 本步新增：读多写少的并发容器

/**
 * MCP 连接描述符：一个 Server 一个连接，承载三态状态机 + 该 Server 的工具缓存。
 */
public class McpConnection {

    public enum Status { CONNECTED, DEGRADED, DISCONNECTED }

    private static final int FAILURE_THRESHOLD = 3;

    private final String serverName;
    private final McpSyncClient client;
    private volatile Status status = Status.CONNECTED;
    private final Instant connectedAt = Instant.now();
    private volatile Instant lastHealthCheck;
    private volatile int consecutiveFailures;

    // ★ 本步新增：该 Server 暴露的工具缓存（由 ToolDiscoveryService 定时刷新；
    // CopyOnWriteArrayList——发现线程写、调用线程读，读多写少不加锁）
    private final List<ToolInfo> tools = new CopyOnWriteArrayList<>();

    McpConnection(String serverName, McpSyncClient client) {
        this.serverName = serverName;
        this.client = client;
    }

    /** 记录一次健康检查：成功清零回 CONNECTED（自愈）；失败累计，满 3 次判 DISCONNECTED。 */
    void recordHealthCheck(boolean healthy) {
        lastHealthCheck = Instant.now();
        if (healthy) {
            consecutiveFailures = 0;
            status = Status.CONNECTED;
        } else {
            consecutiveFailures++;
            status = consecutiveFailures >= FAILURE_THRESHOLD
                    ? Status.DISCONNECTED
                    : Status.DEGRADED;
        }
    }

    public boolean isAvailable() {
        return status != Status.DISCONNECTED;
    }

    public String getServerName() { return serverName; }
    McpSyncClient getClient() { return client; }
    public Status getStatus() { return status; }
    public int getConsecutiveFailures() { return consecutiveFailures; }
    public Instant getLastHealthCheck() { return lastHealthCheck; }
    // ★ 本步新增：工具缓存读取口（发现服务写、Router 只读 pool.get 路径不碰它）
    public List<ToolInfo> getTools() { return tools; }
}
```

`demo/demo03/service/ToolDiscoveryService.java`（新建）：

```java
package demo.demo03.service;

import demo.demo03.model.ToolInfo;
import demo.demo03.pool.McpClientPool;
import demo.demo03.pool.McpConnection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具动态发现：定时对池内可用连接拉 tools/list，维护全局注册中心。
 * 命名空间 = serverName.toolName（不同 Server 同名工具不冲突，ADR 03-02）。
 */
@Service
public class ToolDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(ToolDiscoveryService.class);

    private final McpClientPool pool;
    // globalId → ToolInfo
    private final Map<String, ToolInfo> registry = new ConcurrentHashMap<>();

    public ToolDiscoveryService(McpClientPool pool) {
        this.pool = pool;
    }

    /** 发现周期（占位符读配置；fixedDelay = 上轮结束后再计时，首轮启动后立即执行）。 */
    @Scheduled(fixedDelayString = "${gateway.discovery-interval:60s}")
    public void discoverAll() {
        for (McpConnection conn : pool.getAvailable()) {
            try {
                refresh(conn);
            } catch (Exception e) {
                log.warn("[discovery] '{}' 拉取工具列表失败: {}", conn.getServerName(), e.getMessage());
            }
        }
    }

    private void refresh(McpConnection conn) {
        // listTools() 返回 ListToolsResult，必须 .tools() 解包（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §2.2）
        var tools = conn.getClient().listTools().tools();

        // 先清该 Server 旧工具（Server 侧下线的工具不再残留），再写入新清单
        registry.keySet().removeIf(id -> id.startsWith(conn.getServerName() + "."));
        conn.getTools().clear();
        for (var tool : tools) {
            // 2.0.0 实证：Tool.inputSchema() 返回 Map<String,Object>，经 ToolInfo 的 Object 字段透传
            ToolInfo info = new ToolInfo(conn.getServerName(),
                    tool.name(), tool.description(), tool.inputSchema());
            registry.put(info.globalId(), info);
            conn.getTools().add(info);
        }
        log.info("[discovery] server '{}' provides {} tools", conn.getServerName(), tools.size());
    }

    /** 全量工具清单（管理端点用）。 */
    public List<ToolInfo> listAll() {
        return List.copyOf(registry.values());
    }

    /** 按全名（filesystem.read_file）精确查，再按短名（read_file）遍历查。 */
    public ToolInfo find(String name) {
        ToolInfo exact = registry.get(name);
        if (exact != null) {
            return exact;
        }
        return registry.values().stream()
                .filter(t -> t.name().equals(name))
                .findFirst()
                .orElse(null);
    }
}
```

**✅ 立即验证**（重启后首轮发现立即执行；两个出口：自己的日志行 + health 里的工具数）：

```bash
grep "\[discovery\]" /tmp/demo03.log | head -3
# 预期输出（数字因 Server 实际工具集而异，github 失联时只有 warn 行）：
# [discovery] server 'filesystem' provides 11 tools
# [discovery] server 'postgres' provides 6 tools

curl -s http://localhost:8081/actuator/health | grep -o '"filesystem":{"failures":0,"status":"CONNECTED"}'
# 预期输出：
# {"filesystem":{"failures":0,"status":"CONNECTED"}}
```

失败排查：`[discovery]` 一条都没有 → `@EnableScheduling` 没加（步骤 5 的 `GatewayConfig` 是否整类替换）；日志有但 health 里工具数看不到 → 本步的 `McpConnection` 整类替换漏做（health 输出还没带 tools 计数则说明指示器版本是步骤 4 的）。

### 步骤 6：路由 v1 + 指标 + 审计（一次到位的四个类）

**为什么**：①这四个类各是什么——`GatewayMetrics`（Micrometer 计数与计时）、`AuditService`（学习态审计：内存列表 + 结构化日志行）、`ToolRouter` v1（注册中心查 ToolInfo → 连接池取连接 → `callTool`，并把四条路径——找不到/不可用/成功/失败——全部记指标与审计）、`ToolGatewayController`（改注入发现服务，`ToolRegistry` 退役）。②为什么放同一步——这四个类两两依赖（Router 消费 Metrics 与 Audit，Controller 消费 Discovery 与 Router），拆开必出现"提前建、后步才用"的代码，合并则每个类出现即被消费（铁律五）。③为什么这么写——审计**不落库**：学习态引入 JPA/数据库只会把"调用可追溯"拖进建表连库的泥潭，内存写入纳秒级天然不阻塞主链路，生产态升级（PostgreSQL + 异步批量）见 §4.3；结果内容**只提取 `TextContent` 文本**而不序列化整个 `CallToolResult`——`Content` 是接口（多态 SDK 对象，直接 JSON 序列化会踩反序列化坑，见教程 23-SpringAI2-API基准 基准的序列化教训）；`agentId` 此刻统一 `anonymous`（迭代二由认证服务填真实身份，呼应痛点 4）。

`demo/demo03/config/GatewayMetrics.java`（新建）：

```java
package demo.demo03.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 网关指标：Counter 按 Tag 分桶计数 + Timer 记耗时分布。
 * ⚠ 只允许 server/tool/result 这类有限枚举值做 Tag——把订单号等高基数值做 Tag
 * 会造成指标时序爆炸（学习态不上 Prometheus，纪律从此刻养成）。
 */
@Component
public class GatewayMetrics {

    private final MeterRegistry registry;
    private final Timer toolCallTimer;

    public GatewayMetrics(MeterRegistry registry) {
        this.registry = registry;
        // 构造即注册：Bean 就绪后 /actuator/metrics/mcp.tool.duration 立即可见（计数为 0）
        this.toolCallTimer = Timer.builder("mcp.tool.duration")
                .description("MCP tool call duration")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
    }

    /** 记录一次工具调用（同名 Meter 重复 register 是幂等的，返回已注册实例）。 */
    public void recordToolCall(String serverName, String toolName, boolean success, long durationMs) {
        Counter.builder("mcp.tool.calls")
                .tag("server", serverName)
                .tag("tool", toolName)
                .tag("result", success ? "success" : "failure")
                .register(registry)
                .increment();
        toolCallTimer.record(Duration.ofMillis(durationMs));
    }
}
```

`demo/demo03/service/AuditService.java`（新建）：

```java
package demo.demo03.service;

import tools.jackson.databind.ObjectMapper;   // Jackson 3（Boot 4.1）

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import demo.demo03.config.GatewayProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 审计服务（学习态）：内存列表 + 结构化日志行，每次调用一条。
 * 参数经 ObjectMapper 序列化 Map 产出（零手写 JSON 字符串）；结果预览截断，
 * 不含凭证类字段（本地 stdio 无鉴权头，凭证纪律随 04 篇 OAuth 一起落地）。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** 一条审计记录：谁在何时调了什么工具、传了什么、回了什么预览、多久。 */
    public record AuditEntry(String agentId, String toolName, String arguments,
                             String resultPreview, String status, long durationMs,
                             Instant calledAt) {}

    private final List<AuditEntry> entries = new ArrayList<>();
    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;

    public AuditService(GatewayProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 同步记录（内存写入纳秒级，不阻塞调用链；生产态换异步批量落库，§4.3）。 */
    public synchronized void record(String agentId, String toolName, Object arguments,
                                    Object result, boolean success, long durationMs) {
        var cfg = properties.audit();
        String args = cfg.logArguments() ? truncate(toJson(arguments), 1024) : "omitted";
        String preview = cfg.logResults() ? truncate(String.valueOf(result), cfg.maxResultLength()) : "omitted";
        entries.add(new AuditEntry(agentId, toolName, args, preview,
                success ? "SUCCESS" : "FAILED", durationMs, Instant.now()));
        log.info("[audit] agent={} tool={} status={} durationMs={} arguments={} result={}",
                agentId, toolName, success ? "SUCCESS" : "FAILED", durationMs, args, preview);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "serialize-failed: " + e.getMessage();
        }
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
```

`demo/demo03/router/ToolRouter.java`（**新建绿地类**——01 篇刻意不建它（§1.2），v2 多连接才有真实路由职责；绿地类整体免 ★，「为什么造」由上面三问承担）：

```java
package demo.demo03.router;

import demo.demo03.config.GatewayMetrics;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.service.AuditService;
import demo.demo03.pool.McpClientPool;
import demo.demo03.pool.McpConnection;
import demo.demo03.service.ToolDiscoveryService;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;   // MCP SDK 嵌套类型（javap 实证）
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.TextContent;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 工具路由 v2：工具名 → 注册中心查 ToolInfo → 连接池取该 Server 连接 → callTool。
 * 四条路径（找不到/不可用/成功/失败）全部记指标与审计——失败同样要可追溯。
 * 本方法阻塞（内部 callTool 同步等 JSON-RPC）——调用方 Controller 负责 subscribeOn 挪出 EventLoop。
 * agentId v3 由 AgentAuthenticator（03 篇）填真实身份，此刻统一 anonymous。
 */
@Component
public class ToolRouter {

    private final ToolDiscoveryService discovery;
    private final McpClientPool pool;
    private final GatewayMetrics metrics;
    private final AuditService audit;

    public ToolRouter(ToolDiscoveryService discovery, McpClientPool pool,
                      GatewayMetrics metrics, AuditService audit) {
        this.discovery = discovery;
        this.pool = pool;
        this.metrics = metrics;
        this.audit = audit;
    }

    public ToolCallResult call(ToolCallRequest request) {
        long start = System.currentTimeMillis();
        // 1. 查注册中心（全名或短名）
        ToolInfo tool = discovery.find(request.toolName());
        if (tool == null) {
            return fail(request.toolName(), "unknown",
                    "Tool not found: " + request.toolName(), start, request.arguments());
        }
        try {
            // 2. 取该 Server 的连接（未知名/已隔离 → 异常进统一失败分支）
            McpConnection conn = pool.get(tool.serverName());
            // 3. callTool（MCP SDK 真实签名：CallToolRequest record）
            var result = conn.getClient()
                    .callTool(new CallToolRequest(tool.name(), safeArguments(request)));
            boolean ok = !Boolean.TRUE.equals(result.isError());
            String text = extractText(result.content());
            long cost = System.currentTimeMillis() - start;
            metrics.recordToolCall(tool.serverName(), tool.name(), ok, cost);
            audit.record("anonymous", tool.globalId(), request.arguments(), text, ok, cost);
            return ok
                    ? ToolCallResult.success(tool.globalId(), text, cost)
                    : ToolCallResult.failure(tool.globalId(), "tool isError=true, preview: " + text, cost);
        } catch (Exception e) {
            return fail(tool.globalId(), tool.serverName(),
                    "Tool execution failed: " + e.getMessage(), start, request.arguments());
        }
    }

    /** 失败也记账：指标（result=failure）+ 审计行，再返回统一失败结果。 */
    private ToolCallResult fail(String toolName, String serverName, String message,
                                long start, Map<String, Object> arguments) {
        long cost = System.currentTimeMillis() - start;
        metrics.recordToolCall(serverName, toolName, false, cost);
        audit.record("anonymous", toolName, arguments, null, false, cost);
        return ToolCallResult.failure(toolName, message, cost);
    }

    /** Content 是接口（多态 SDK 对象不整体序列化）——只提取 TextContent 的文本。 */
    private String extractText(List<Content> contents) {
        if (contents == null) {
            return "";
        }
        var sb = new StringBuilder();
        for (Content c : contents) {
            if (c instanceof TextContent t) {
                sb.append(t.text()).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private Map<String, Object> safeArguments(ToolCallRequest request) {
        return request.arguments() != null ? Map.copyOf(request.arguments()) : Map.of();
    }
}
```

`demo/demo03/controller/ToolGatewayController.java`（**整类替换** 01 篇版本：查清单换发现服务、调工具换路由；**01 篇的 boundedElastic 纪律原样保留**——`ToolRouter.call` 内部照旧阻塞，EventLoop 上不能跑；删除 01 篇的 `ToolRegistry` 与 `GatewayInitializer` 两个类）：

```java
package demo.demo03.controller;

import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.service.ToolDiscoveryService;
import demo.demo03.router.ToolRouter;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;      // ★ 本步新增：调用端点注解随替换迁入
import org.springframework.web.bind.annotation.RequestBody;     // ★ 本步新增
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;                             // ★ 本步新增：01 篇的 boundedElastic 出口在这
import reactor.core.scheduler.Schedulers;                       // ★ 本步新增

import java.util.List;

/**
 * 工具网关 REST API（薄壳：参数接收与转发，业务全在 service）。
 * GET  /demo03/tools        工具清单（对应 MCP tools/list，来自动态注册中心）
 * POST /demo03/tools/call   调用工具（对应 MCP tools/call）
 * GET  /demo03/tools/search 按关键词过滤
 */
@RestController
@RequestMapping("/demo03/tools")
public class ToolGatewayController {

    private final ToolDiscoveryService discovery;
    private final ToolRouter router;

    public ToolGatewayController(ToolDiscoveryService discovery, ToolRouter router) {
        this.discovery = discovery;
        this.router = router;
    }

    @GetMapping
    public List<ToolInfo> listTools() {
        return discovery.listAll();
    }

    // ★ 本步修改：路由换 ToolRouter；boundedElastic 纪律与 01 篇一致——router.call 阻塞，不能跑在 EventLoop 上
    @PostMapping("/call")
    public Mono<ToolCallResult> callTool(@RequestBody ToolCallRequest request) {
        return Mono.fromCallable(() -> router.call(request))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/search")
    public List<ToolInfo> search(@RequestParam String keyword) {
        return discovery.listAll().stream()
                .filter(t -> t.name().contains(keyword)
                        || (t.description() != null && t.description().contains(keyword)))
                .toList();
    }
}
```

**✅ 立即验证**（重启，跨 Server 双调用 + 三个观察出口一次看全）：

```bash
curl -s -X POST http://localhost:8081/demo03/tools/call \
  -H "Content-Type: application/json" \
  -d '{"toolName":"filesystem.read_file","arguments":{"path":"/tmp/mcp-workspace/hello.txt"}}'
# 预期输出（content 是提取后的纯文本；durationMs 因机器而异）：
# {"toolName":"filesystem.read_file","success":true,"content":"Hello from MCP Gateway!","errorMessage":null,"durationMs":41}

curl -s -X POST http://localhost:8081/demo03/tools/call \
  -H "Content-Type: application/json" \
  -d '{"toolName":"postgres.query","arguments":{"sql":"SELECT 1"}}'
# 预期输出：success=true，content 为查询结果文本（本地 PG 需在跑；没跑 PG 则见下面失败排查）

curl -s "http://localhost:8081/actuator/metrics/mcp.tool.calls?tag=server:filesystem"
# 预期输出（字段顺序可能不同）：
# {"name":"mcp.tool.calls","description":null,"baseUnit":null,
#  "measurements":[{"statistic":"COUNT","value":1.0}],
#  "availableTags":[{"tag":"result","values":["success"]},{"tag":"tool","values":["read_file"]}]}

grep -c "\[audit\]" /tmp/demo03.log
# 预期输出：2（每次调用一条，含失败路径）
```

失败排查：`Unknown MCP server` → 工具没被发现（先看 `[discovery]` 日志行是否存在该 Server）；调 404 → Controller 替换后路由是 `/demo03/tools/call`（还打旧路径 `/tools/call` 当然 404）。

### 步骤 7：健康巡检与故障隔离（30 秒 ping、3 次判死、自动恢复）

**为什么**：①它是什么——定时健康巡检：对池内**全部**连接（含已隔离的）发 SDK 原生 `ping()`，把结果写进连接状态机。②为什么此刻需要——步骤 4 已能看到状态，但状态还是"静态的"：没有巡检，Server 挂了状态也永远 CONNECTED，隔离与恢复都无从谈起。③为什么这么写——`ping()` 用 MCP SDK 原生方法（javap 实证 `McpSyncClient.ping()` 存在），比拿 `tools/list` 当探针更轻（不触发工具枚举）；巡检包含 DISCONNECTED 连接——ping 成功即清零回 CONNECTED，**自愈**不需要重启网关；连续 3 次失败才判死，防一次网络抖动误杀（ADR 03-05）。

`demo/demo03/pool/HealthChecker.java`（新建）：

```java
package demo.demo03.pool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 健康巡检：定时 ping 全部连接（含 DISCONNECTED——ping 成功即自动恢复）。
 * 巡检结果写入 McpConnection 状态机（DEGRADED → 连续 3 次 → DISCONNECTED）。
 */
@Component
public class HealthChecker {

    private static final Logger log = LoggerFactory.getLogger(HealthChecker.class);

    private final McpClientPool pool;

    public HealthChecker(McpClientPool pool) {
        this.pool = pool;
    }

    @Scheduled(fixedDelayString = "${gateway.health-check-interval:30s}")
    public void checkAll() {
        for (McpConnection conn : pool.getAll().values()) {
            boolean healthy;
            try {
                conn.getClient().ping();   // MCP SDK 原生 ping（返回 Object，忽略返回值）
                healthy = true;
            } catch (Exception e) {
                healthy = false;
            }
            conn.recordHealthCheck(healthy);
            if (!healthy) {
                log.warn("[health] '{}' ping 失败，连续 {} 次，当前 {}",
                        conn.getServerName(), conn.getConsecutiveFailures(), conn.getStatus());
            }
        }
    }
}
```

**✅ 立即验证**（故障注入：kill 掉 postgres 的 npx 子进程，每 31 秒看一次状态迁移）：

```bash
pkill -f server-postgres

for i in 1 2 3; do sleep 31; curl -s http://localhost:8081/actuator/health \
  | grep -o '"postgres":{"failures":[0-9]*,"status":"[A-Z]*"}'; done
# 预期输出（巡检周期 30s，三次观察跨过三次失败）：
# {"postgres":{"failures":1,"status":"DEGRADED"}}
# {"postgres":{"failures":2,"status":"DEGRADED"}}
# {"postgres":{"failures":3,"status":"DISCONNECTED"}}

curl -s -X POST http://localhost:8081/demo03/tools/call \
  -H "Content-Type: application/json" \
  -d '{"toolName":"postgres.query","arguments":{"sql":"SELECT 1"}}'
# 预期输出（隔离生效，其余 Server 不受影响）：
# {"toolName":"postgres.query","success":false,"content":null,
#  "errorMessage":"Tool execution failed: MCP server 'postgres' is DISCONNECTED","durationMs":1}
```

失败排查：kill 后状态一直 CONNECTED → 巡检没跑（`@EnableScheduling` 是否在步骤 5 已加；`gateway.health-check-interval` 键拼写核对）；隔离没拦住调用 → `isAvailable()` 是否漏改（DEGRADED 必须仍可用、DISCONNECTED 必须拒绝）。


## 4. 多 Server 调用全流程

```mermaid
sequenceDiagram
    participant Agent as AI Agent
    participant Ctrl as ToolGatewayController
    participant Router as ToolRouter
    participant Disc as ToolDiscoveryService
    participant Pool as McpClientPool
    participant M as GatewayMetrics
    participant A as AuditService
    participant MC1 as 连接: postgres
    participant MC2 as 连接: filesystem

    Note over Agent,MC2: 场景：先查数据库再读文件（两次调用走不同 Server）

    Agent->>Ctrl: POST /demo03/tools/call {postgres.query, {sql}}
    Ctrl->>Router: call(request)
    Router->>Disc: find("postgres.query")
    Disc-->>Router: ToolInfo{serverName=postgres}
    Router->>Pool: get("postgres")
    Pool-->>Router: McpConnection{CONNECTED}
    Router->>MC1: callTool(new CallToolRequest("query", {sql}))
    MC1-->>Router: CallToolResult
    Router->>M: recordToolCall(postgres, query, true, cost)
    Router->>A: record(anonymous, postgres.query, ...)
    Router-->>Ctrl: ToolCallResult{success}

    Agent->>Ctrl: POST /demo03/tools/call {read_file, {path}}
    Ctrl->>Router: call(request)
    Router->>Disc: find("read_file")
    Disc-->>Router: ToolInfo{serverName=filesystem}
    Router->>Pool: get("filesystem")
    Pool-->>Router: McpConnection{CONNECTED}
    Router->>MC2: callTool(new CallToolRequest("read_file", {path}))
    MC2-->>Router: CallToolResult
    Router->>M: recordToolCall(filesystem, read_file, true, cost)
    Router->>A: record(anonymous, filesystem.read_file, ...)
    Router-->>Ctrl: ToolCallResult{success}
    Ctrl-->>Agent: 两次结果
```

### 4.1 本节核对（时序图与代码一致性）

- [ ] `find → pool.get → callTool` 三步与步骤 6 `call()` 的分支一一对应（not found 与不可用两个失败分支也在 `fail()` 中记账）
- [ ] 每次调用后 `recordToolCall` 与 `record` 都出现（成功/失败路径都记指标与审计）
- [ ] 两次调用走不同 Server 的连接，验证"按 serverName 路由"核心结论

### 4.2 工具进出的过程可见（本篇形态与后续演进）

过程可见是工业级标配：用户要看到"调了哪个 Server 的哪个方法、返回什么"。本篇以**审计日志行**形态落地——每次调用一条 `[audit]` 行，自带 `tool=serverName.toolName`（Server 维度）、`result=`（截断预览）、`durationMs`：

| 方向 | 本篇可见形态 | 后续演进（事件协议） |
|------|-------------|---------------------|
| 出（消费下游） | `[audit] tool=filesystem.read_file status=SUCCESS result=...` | OutboundToolStart/End 事件流（前端推送，后续篇） |
| 失败 | `[audit] tool=postgres.query status=FAILED ...` | McpToolError 事件 |
| 预览纪律 | 结果预览经 `max-result-length` 截断；凭证字段不入行（本地 stdio 无鉴权头，OAuth 场景的凭证隔离随 05 篇落地） | callId 关联但不泄露凭证 |

### 4.3 生产态升级（学习态不执行，先给完整蓝图）

学习态的"内存 + 日志"覆盖开发验证；生产化时按需替换，**均需在 pom.xml 中添加依赖**（不实际修改 pom.xml）：

**① 审计持久化（JPA + PostgreSQL）**——需添加依赖：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-jpa</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

生产建表蓝图（学习态不执行；`AuditEntry` record 字段一一对应）：

```sql
CREATE TABLE audit_log (
    log_id         BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    agent_id       VARCHAR(64),
    tool_name      VARCHAR(128) NOT NULL,
    arguments      JSONB,
    result_preview JSONB,
    status         VARCHAR(16)  NOT NULL,
    duration_ms    BIGINT       NOT NULL,
    called_at      TIMESTAMP    NOT NULL
);
CREATE INDEX idx_audit_called_at ON audit_log (called_at);
CREATE INDEX idx_audit_agent_id  ON audit_log (agent_id);
```

`AuditService.record` 换为 `@Async` 异步批量落库（独立线程池执行器，不阻塞调用链——主链路只入队），内存列表与日志行降级为调试辅助。

**② 指标后端（Prometheus + Grafana）**——需添加依赖：

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

`mcp.tool.duration` 的 0.5/0.95/0.99 分位（`publishPercentiles` 已在步骤 6 声明）经 Prometheus 抓取后才可见为 `mcp_tool_duration_seconds{quantile="0.99"}`——00 篇 §9 的 P99 验收在生产态闭环。

**③ 链路追踪（Observation → OpenTelemetry）**：`spring-boot-starter-micrometer-tracing-brave`（或 OTel 桥接）后，每次 `call()` 升级为 Micrometer Observation 包裹、产生 `gen_ai` 语义 Span，审计行携带 traceId 可在 Grafana 从日志跳转链路。体系讲解见 [教程 11-企业级架构主干/03-全链路可观测性](../../教程/11-企业级架构主干/03-全链路可观测性.md)。

可观测三层蓝图（生产态全景；学习态落地的是 Metrics + Logs 两层的进程内最小集）：

```mermaid
graph TB
    subgraph 可观测层["网关可观测性架构（生产态蓝图）"]
        direction TB
        subgraph 指标["Metrics 指标层（学习态已落地）"]
            M1["mcp.tool.calls<br/>按 Server / 工具 / 结果分桶"]
            M2["mcp.tool.duration<br/>耗时分布 + 分位"]
        end

        subgraph 链路["Traces 链路层（生产态）"]
            T3["Span: gen_ai 工具调用<br/>含 Server 名与参数摘要"]
        end

        subgraph 日志["Logs 日志层（学习态已落地）"]
            L2["[audit] 结构化行<br/>全量参数与结果预览"]
        end
    end

    指标 --> PROM["Prometheus（生产态）"]
    链路 --> OTEL["OpenTelemetry → Tempo（生产态）"]
    日志 --> LOKI["Loki / ELK（生产态）"]

    PROM --> GRAFANA["Grafana 统一面板"]
    OTEL --> GRAFANA
    LOKI --> GRAFANA

    style 可观测层 fill:#e3f2fd
    style GRAFANA fill:#c8e6c9
```


## 5. ADR 演进决策

### ADR 03-05：连接池用 `ConcurrentHashMap`，状态机 `volatile` + 渐进式失败计数

- **决策**：`McpClientPool` 用 `ConcurrentHashMap`（读近乎无锁）；`McpConnection.status` 等跨线程字段用 `volatile`；健康巡检**连续 3 次失败**才 DISCONNECTED，一次成功即清零自愈
- **备选方案**：A. `HashMap + synchronized`（全局锁，`get()` 每次调用都执行，吞吐低）；B. 一次失败即断开（瞬时抖动误杀 healthy Server）
- **取舍理由**：池是典型"读多写少"——注册只在启动时发生；三态里 DEGRADED 仍可用（半开语义），只有 DISCONNECTED 被隔离，兼顾隔离强度与误杀容忍

### ADR 03-06：serverName 以 `NamedClientMcpTransport` 为权威源，而非解析配置文件

- **决策**：`PoolInitializer` 同时注入 `List<McpSyncClient>` 与 `List<NamedClientMcpTransport>`，名字取 `transport.name()`，两列表天然同序（starter 就是按同一份 transports 顺序创建客户端的——`McpClientAutoConfiguration.mcpSyncClients` 的输入即 `ObjectProvider<List<NamedClientMcpTransport>>`，javap 实证）
- **备选方案**：A. 手动解析 `mcp-servers.json` 键序配对（多一次文件解析、与框架创建顺序脱钩，文件解析失败还要兜底改名）；B. 虚构 `Map<String, McpClient>` 注入（不存在的注册机制，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 明确禁止）
- **取舍理由**：权威名字来自框架自己的创建输入，顺序一致性由框架保证；退化名 `server-i` 仅防御"数量不齐"的异常配置，正常三 Server 场景不会触发

### ADR 03-07a：学习态可观测 = 指标 + 结构化日志行 + 健康端点三出口，审计不落库

- **决策**：可观测学习态落地 `/actuator/metrics`（`mcp.tool.calls` / `mcp.tool.duration`）+ `[audit]` 结构化日志行 + `/actuator/health` 组件详情三个接口出口；审计存内存列表、同步写（纳秒级）；Observation/OTel/Prometheus/JPA 全部推迟到 §4.3 生产态
- **备选方案**：A. 本迭代即引入 JPA + PostgreSQL 审计表（建表连库拖慢主线，且审计存储方式未定型）；B. 本迭代即包 Observation 自定义 Handler（无 tracer 后端时 Span 无处可去，只剩本地日志——与 `[audit]` 行重叠）
- **取舍理由**：接口三出口已满足"每次调用可追溯"的验收；重依赖"能晚则晚"，升级蓝图完整保留在 §4.3，迭代二做认证时审计行才需要关联真实身份与持久化

### 5.1 本节核对（ADR 与代码现状）

- [ ] ADR 03-05 的实现细节在步骤 3/7 代码中逐条兑现（ConcurrentHashMap / volatile / 阈值 3 / 成功清零）
- [ ] ADR 03-06 的注入形态与步骤 3 `PoolInitializer` 构造器签名一致，未出现解析 `mcp-servers.json` 的代码
- [ ] ADR 03-07a 的三个出口分别对应步骤 6（metrics + audit 行）与步骤 4（health 组件）；编号依据 08 篇总集裁定（03-07 保留给 03 篇 @Tool Provider Bean）


## 6. 验收与已知痛点

**验收对照**：

| 验收项 | 达标标准 | 本迭代 |
|--------|---------|--------|
| 多 Server 管理 | 三 Server 进池，`/actuator/health` 显示各自状态与失败计数（步骤 4） | ✅ |
| 动态发现 | 每周期 `[discovery]` 行 + 注册中心随周期刷新（步骤 5；端到端工具变更演示在 03 篇） | ✅ |
| 健康检查 | 30s 级 ping：失败先 DEGRADED，连续 3 次 DISCONNECTED 并隔离，恢复自愈（步骤 7） | ✅ |
| 调用可观测 | `/actuator/metrics/mcp.tool.calls`、`mcp.tool.duration` 有计数与耗时（步骤 6） | ✅ |
| 审计日志 | 每次调用一条 `[audit]` 行，行数 = 调用次数（步骤 6/7 验证） | ✅ |
| 性能不回退 | `mcp.tool.duration` 的 TOTAL_TIME/COUNT 均值 < 200ms（不含 Server 执行时间） | ✅ |

### 6.1 全篇回归验证（接口三出口，各步骤验证通过后整体重跑）

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 重启网关，重跑步骤 6 双调用 | 两条链路均成功；`[pool]` 注册行 ×3、`[discovery]` 行重现（注册与发现幂等，重启自恢复） |
| 2 | 调不存在的工具 `{"toolName":"nope"}` | `success=false`，errorMessage 含 `Tool not found`；`/actuator/metrics/mcp.tool.calls?tag=result:failure` 计数 +1（失败也记账） |
| 3 | 连续 10 次混合调用后 `grep -c "\[audit\]"` | 行数增量 = 10（成功失败都审计） |
| 4 | 抽查 `mcp.tool.duration` 的 TOTAL_TIME/COUNT | 均值 < 200ms（本地 stdio 口径） |

失败排查：①重启后工具清单空 → 首轮发现周期未跑（看 `[discovery]` 行，@EnableScheduling 核对）；②审计计数不齐 → 日志文件重定向是否失效（重启后 `/tmp/demo03.log` 被 `>` 覆盖，计数要按本次启动后的增量算）。

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有业务端点带 `/demo03` 前缀
- [ ] `controller/` 只有参数接收与转发，业务逻辑全在 `pool/`、`router/`、`service/` 各域目录（两层包组织见 [00 篇 §3.1]）；`service/` 无 interface+impl（单实现直接写类）
- [ ] 代码中零手写 JSON 字符串（`mcp-servers.json` 是框架要求的线格式配置文件，不在约束内）；Jackson 全部 `tools.jackson` 3.x
- [ ] 无 JUnit/Mockito/`src/test/`（验证全部走接口三出口）；无 JPA/H2/PostgreSQL 学习态落地（生产态蓝图仅在 §4.3）
- [ ] 每个代码块前有完整文件路径标注；增量修改均为整类/整文件替换

**已知痛点（供 v3 决策）**：

1. **无权限认证**——任何调用方都能调任何工具，`agentId` 硬编码 `anonymous`
2. **无容错**——下游慢/挂时调用直接失败等超时，没有熔断、重试、降级
3. **网关只消费工具**——自身业务能力（订单/工单/审批）尚未暴露为 MCP Server
4. **审计不持久、无身份**——内存列表重启即失，需认证 + 落库后才能做按 Agent 的成本与安全归因

> **定位回顾**：v2 把网关升级为多 Server、可观测、可审计的中间件。下一站 [03-自定义 MCP 服务端](03-自定义MCP服务端.md)——解决痛点 1（认证）、痛点 2（容错）、痛点 3（自建 Server）。


## 7. 总结

本篇将网关从单 Server 升级为多 Server 中间件：

1. **多 Server 配置与连接池**：`mcp-servers.json` 声明三个 Server，starter 为每个创建一个 `McpSyncClient`（真实注入 `List<McpSyncClient>`）；`PoolInitializer` 以 `NamedClientMcpTransport.name()` 为权威名注册进 `McpClientPool`（ADR 03-06）。

2. **状态机与故障隔离**：`McpConnection` 承载 CONNECTED/DEGRADED/DISCONNECTED 三态，`HealthChecker` 每 30s 用 SDK 原生 `ping()` 巡检，连续 3 次失败隔离、一次成功自愈（ADR 03-05）；`McpPoolHealthIndicator` 把状态暴露到 `/actuator/health`（Boot 4.1 的 spring-boot-health 模块）。

3. **动态发现**：`ToolDiscoveryService` 定期拉 `tools/list`（`ListToolsResult` 解包），以 `serverName.toolName` 命名空间维护全局注册中心；01 篇的 `ToolRegistry`/`GatewayInitializer` 退役。发现通道选了轮询先行、事件推送留作 03 篇合流（选型对照见步骤 5；事件链机制见 [教程 05-SpringAI核心机制/10-MCP协议 §5.5]）。

4. **路由 v1 + 可观测 + 审计**：`ToolRouter` 按 ToolInfo.serverName 从池取连接执行 `callTool(new CallToolRequest(...))`，四条路径全部记账——`GatewayMetrics` 的计数/计时进 `/actuator/metrics`，`AuditService` 每调用一条 `[audit]` 结构化日志行（学习态内存 + 日志，ADR 03-07a；生产态 JPA/Prometheus/Observation 蓝图在 §4.3）。

5. **API 真实性**：客户端类型、调用签名、健康指示器包路径、`Tool.inputSchema()` 返回 `Map<String,Object>` 等全部按本地 jar javap 实证书写（[教程 23-SpringAI2-API基准/01-MCP真实API与坐标](../../教程/23-SpringAI2-API基准/01-MCP真实API与坐标.md)）。

v2 完成后，网关具备生产级多 Server 管理能力。但缺口仍在：它只是工具消费者，且无认证无容错。下一篇 [03-自定义 MCP 服务端](03-自定义MCP服务端.md) 将自建 MCP Server 暴露业务工具，并引入容错、安全与多模型策略。

**一句话核对**：总结五点分别对应步骤 1+3 / 4+7 / 5 / 6 / 教程 23-SpringAI2-API基准/01-MCP真实API与坐标 基准，无新增结论。
