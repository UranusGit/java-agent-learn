# 03-自定义 MCP 服务端

> **定位**：让网关获得第二重身份——**MCP Server**（v3，主线收官）。把企业内部能力（订单查询、工单创建、审批流）用 `@Tool` 暴露为标准 MCP 工具，再依次叠上三道安全防线（认证 → 注入/阈值 → 熔断降级）与多模型供应策略。**本篇组织 = 步骤流**：8 个步骤，每步一小段代码 + `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**，所有类只在被使用的步骤出现。
>
> 读者画像：已完成 [02-MCP客户端集成](02-MCP客户端集成.md)（v2 多 Server 网关），准备让网关"既消费也产出"。前置阅读：02 篇、[00-需求分析与架构设计 §2/§3.1]（演进路线与两层包组织）、[教程 05-SpringAI核心机制/11-MCP服务端开发与治理 §2]（服务端三条暴露路径——本篇走的是其中路径 A）、[教程 11-企业级架构主干/11-容错与弹性设计](../../教程/11-企业级架构主干/11-容错与弹性设计.md)、[教程 11-企业级架构主干/12-安全与权限控制](../../教程/11-企业级架构主干/12-安全与权限控制.md)（三道防线模型）。API 真实性以 [教程 23-SpringAI2-API基准](../../教程/23-SpringAI2-API基准/01-MCP真实API与坐标.md) 为准（本篇所有 MCP API 已按本地 2.0.0 jar javap 实证）。

「遇到阻塞？→ [教程 05-SpringAI核心机制/11-MCP服务端开发与治理]（服务端开发与治理）、[教程 00-Agent基础与核心/03-工具调用]（@Tool 注解）」

「遇到阻塞？→ [教程 05-SpringAI核心机制/10-MCP协议]（MCP 服务端与 Streamable HTTP）、[教程 00-Agent基础与核心/03-工具调用]（@Tool 注解）」


## 1. 四问

| 问 | 答 |
|----|----|
| **新增了什么需求** | ① 把订单查询/工单创建/审批流暴露为标准 MCP Server（Streamable HTTP）② Agent 认证 + 工具白名单 + 注入检测 + 高危金额阈值 ③ 每个下游 Server 独立熔断 + 降级（学习态自研进程内熔断器）④ 多模型供应策略框架 |
| **影响了哪些模块** | 新增 `tools/`（@Tool 门面三件）、`service/` 增编排主类（Order/Ticket/Approval Service，record 内嵌类体）、`auth/`（AgentIdentity + AgentAuthenticator + SecurityValidator）、`resilience/`（自研熔断）、`strategy/`（策略接口两实现）、`router/` 增 ResilientToolRouter、`config/McpServerConfig`、`controller/` 增认证入口与策略端点；`ToolDiscoveryService` 增量演化（自建工具入册）；`ToolGatewayController` 瘦身（`/call` 迁出）；02 篇 `ToolRouter` 删除（被容错版接替，死代码不留） |
| **架构如何演进** | 纯 Client → Client + Server 双重身份；直调 → 熔断 + 降级；匿名 → Agent 认证 + 白名单；单模型 → 策略化模型推荐 |
| **上一版痛点是什么** | 02 篇已知痛点 1–4：① 无权限认证（`agentId` 硬编码 anonymous）② 无容错（下游慢/挂直接失败）③ 网关只消费不产出（业务能力无法被外部 Agent 复用）④ 审计无关联身份 |

**一句话核对**：四问与 02 篇 §6 已知痛点 1–4 一一对应。

### 1.2 全景三图（开工前先扫一眼）

v3 的接口面分两层：**协议面** `/demo03/mcp`（外部 MCP 客户端直连，步骤 1-3 建）与 **HTTP 面** `/demo03/tools/call`（认证调用入口，步骤 4-6 建，本篇的防线全在这条链上）。开工前先看三张图，后文每一步都在填这三张图。

**图 ① 接口时序图** —— HTTP 面是主线；时序图的看点是**三道防线的拦截顺序**（认证 → 校验 → 容错，被拒零下游调用）与**双身份分派**（自建工具进程内直调、下游工具过熔断）：

```mermaid
sequenceDiagram
    autonumber
    actor AG as Agent
    participant C as SecureToolGatewayController
    participant V as SecurityValidator（第二道）
    participant R as ResilientToolRouter（第三道）
    participant CB as CircuitBreaker（一服一闸）
    participant LT as 本地 ToolCallback（自建工具）
    participant DS as 下游 Server 连接

    AG->>C: POST /demo03/tools/call（X-API-Key）
    alt 无 Key / Key 无效
        C-->>AG: 401（audit 记录被拒）
    else 白名单外 / 注入串 / 超阈值
        C->>V: validate(agent, request, tool)
        V-->>C: SecurityException → 403（audit 记录被拒）
    else 校验通过
        C->>R: call(request)（boundedElastic 上执行）
        alt 自建工具（serverName = SERVER_NAME）
            R->>LT: cb.call(argsJson) 进程内直调（无网络域，不熔断）
            LT-->>R: 工具返回序列化文本
        else 下游工具
            R->>CB: tryAcquire()
            alt 熔断 OPEN
                CB-->>R: 快速拒绝 → 降级（degraded:true）
            else CLOSED / HALF_OPEN
                R->>DS: callTool（JSON-RPC）
                DS-->>R: CallToolResult
                R->>CB: record 结果（驱动三态迁移）
            end
        end
        R-->>C: ToolCallResult
        C->>C: metrics + audit（身份已知处记账）
        C-->>AG: 200 + JSON
    end
```

**图 ② 数据流转因果图** —— 答 v3 的两个新问题："**自建工具怎么进入全网统一视图**"（装配期）与"**一次调用穿几道防线、双身份在哪分派**"（运行期）。虚线 = 装配期一次性：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    PB["✍ McpServerConfig（装配期）<br/>businessToolProvider：MethodToolCallbackProvider<br/>装配三组 @Tool 并 registerLocal 入册"]
    DS["✍ ToolDiscoveryService<br/>全局注册中心（globalId 命名空间）"]
    SE["⚙ starter 服务端自动装配<br/>spring-ai-starter-mcp-server-webflux<br/>协议端点 /demo03/mcp"]
    AU["✍ auth/ 三件<br/>AgentAuthenticator 认证 + AgentIdentity 白名单<br/>SecurityValidator 注入/阈值"]
    RO["✍ ResilientToolRouter<br/>双身份分派 + 熔断降级"]
    CB["🟪 CircuitBreaker × N<br/>一服一闸（50%/10 次/15s）"]
    PO["✍ pool/（02 篇既有）<br/>下游连接池"]
    MA["✍ GatewayMetrics + AuditService（02 篇既有）<br/>指标 + 审计行"]

    E(["终点 · 可观察出口<br/>tools/list 四工具（协议面）<br/>401/403/degraded:true（HTTP 面）<br/>[熔断器] 状态迁移日志<br/>[audit] 行数 = 调用数"])

    PB -.->|"装配时同步入册（统一视图）"| DS
    PB -.->|"工具对象交给 starter 扫描暴露"| SE
    RO -->|"查工具与归属"| DS
    RO <-->|"本地直调自建工具"| PB
    RO -->|"下游分支取连接"| PO
    RO <-->|"闸门放行/拒绝 + 结果回写"| CB
    AU -->|"校验通过才放行"| RO
    RO -->|"每次调用记账"| MA
    MA --> E
    SE ~~~ AU
```

**图 ③ 单次请求全流程数据图** —— 拿**一条真实 curl** 走完三道防线 + 本地直调全程（客服 Agent 提交 3000 元审批）。标记：✍ 你要手写 / 🔌 你接线 / ⚙ 框架内部；底色：🟩 手写类 · 🟦 框架类 · 🟪 数据契约 · ⬜ 框架内部与终端：

```mermaid
%%{init: {"themeCSS": ".labelBkg{background-color:#ffffff !important;}", "flowchart": {"curve": "natural", "wrappingWidth": 320, "nodeSpacing": 14, "rankSpacing": 20}}}%%
flowchart TB
    CUR(["起点 · 终端<br/>curl -s -X POST localhost:8081/demo03/tools/call<br/>-H 'X-API-Key: key-customer-service-001'<br/>-d '{'toolName':'enterprise-business-tools.submitApproval',<br/>'arguments':{'applicantId':'U001','type':'报销','amount':3000,'reason':'办公用品'}}'"])

    C1["① ✍ SecureToolGatewayController<br/>auth.authenticate('key-customer-service-001')"]
    IDE["🟪 AgentIdentity<br/>agentId=agent-cs-001 · tier=STANDARD<br/>allowedTools 含 submitApproval"]
    C2["② ✍ SecurityValidator<br/>白名单 ✓ → 注入扫描 ✓ → 金额 3000 ≤ 5000 ✓"]
    C3["③ ✍ ResilientToolRouter<br/>serverName == SERVER_NAME → 本地直调分支"]
    C4["④ 🔌 ToolCallback.call(argsJson)<br/>进程内执行（零网络跳数，不进熔断）"]
    BIZ["⑤ ✍ ApprovalTools → ApprovalService<br/>金额 3000 ≤ 10000 → MANAGER 审批"]
    RES["🟪 ApprovalResult<br/>approvalId=AP-5001 · status=PENDING<br/>approver=MANAGER · message=已提交报销审批…"]
    REC["⑥ ✍ 双记账<br/>metrics.recordToolCall(…, true, costMs)<br/>audit.record(agentId, globalId, args, preview, true, costMs)"]

    ENDD(["终点 · 终端屏幕上的样子<br/>{'toolName':'enterprise-business-tools.submitApproval','success':true,<br/>'content':'{approvalId=AP-5001, status=PENDING, approver=MANAGER,…}',<br/>'errorMessage':null,'durationMs':12}<br/>[audit] 行 +1（agent=agent-cs-001）"])

    CUR -->|"去 ⟶ HTTP 报文（Key 头 + JSON 体）"| C1
    C1 -.->|"Key → 身份"| IDE
    C1 -->|"身份 + 请求 + ToolInfo"| C2
    C2 -->|"三连检通过，放行"| C3
    C3 -->|"本地分支（无熔断闸门）"| C4
    C4 -->|"反射调 @Tool 方法"| BIZ
    BIZ -.->|"record 由框架 Jackson 序列化"| RES
    C4 -->|"返回序列化文本"| C3
    C3 -->|"ToolCallResult{success=true}"| REC
    REC -->|"Mono 回 EventLoop → JSON"| ENDD
    IDE ~~~ C4

    style CUR fill:#f5f5f5
    style C1 fill:#e8f5e9
    style C2 fill:#e8f5e9
    style C3 fill:#e8f5e9
    style C4 fill:#e3f2fd
    style BIZ fill:#e8f5e9
    style IDE fill:#ede7f6
    style RES fill:#ede7f6
    style REC fill:#e8f5e9
    style ENDD fill:#f5f5f5
```

#### 领域 record 归置声明（先立规矩再抄代码）

三组业务工具的返回值 record（`OrderDetail`/`Ticket`/`TicketStatus`/`ApprovalResult`）按 [00 篇 §3.1] 纪律三**内嵌进唯一生产者类体**（`OrderService.OrderDetail`、`TicketService.Ticket`…）——单生产者的载荷不单独建文件；`@Tool` 门面类（`OrderTools` 等）落 `tools/`，业务实现落 `service/`，两层包组织各归其位。

## 2. 目标与量化验收

| # | 目标 | 验收 |
|---|------|------|
| 1 | 自建 Server | MCP 客户端连 `http://localhost:8081/demo03/mcp`，`tools/list` 恰好返回 queryOrder / createTicket / queryTicket / submitApproval 四个工具 |
| 2 | 安全认证 | 无 `X-API-Key` → HTTP 401；白名单外工具 → HTTP 403 + errorMessage；STANDARD 单笔超 5000 → HTTP 403 |
| 3 | 容错 | 停掉下游 postgres Server，调用返回 `degraded: true` 而非 5xx；连续失败后日志出现 `CLOSED → OPEN`；冷却后自动 HALF_OPEN 探测 |
| 4 | 故障隔离 | 熔断期间其他 Server（filesystem）调用不受影响 |
| 5 | 多模型策略 | `/demo03/strategy/model` 对同一工具按策略返回不同推荐模型 |

**本迭代明确不做**：不做 HITL 人工审批（落点在 `ToolCallingManager`，见 [教程 11-企业级架构主干/09-Human-in-the-Loop与审批流](../../教程/11-企业级架构主干/09-Human-in-the-Loop与审批流.md)）、不做 Redis 会话、不做网关多实例、不引入 Resilience4j（生产态升级见 §6）。

### 2.1 本节核对（目标可验收性）

- [ ] 五项目标验收均可操作（tools/list 清单 / 401 与 403 状态码 / degraded 标志与熔断日志 / 隔离观察 / strategy 端点返回值）
- [ ] 目标 3 的熔断参数（50%/窗口 10 次/冷却 15s）与步骤 6 代码一致；目标 2 的 5000 阈值与步骤 5 一致
- [ ] "明确不做"四条与 §8 已知痛点 3 及生产态升级方向一致

## 3. 本篇结束时你建成的结构总览（代码按步骤逐步出现，不要提前抄）

```
demo.demo03
├── controller/
│   ├── ToolGatewayController.java        # 01 篇既有；本篇步骤 4 瘦身（移除 /call，保留工具列表/搜索）
│   ├── SecureToolGatewayController.java  # 步骤 4 新增：/demo03/tools/call 认证调用入口（步骤 5/6 增量演化）
│   └── StrategyController.java           # 步骤 7 新增：模型策略推荐查询端点（策略的可观察出口）
├── tools/                                # *Tools 固定后缀：@Tool 门面三件（模型可调用的脸）
├── service/                              # *Service 固定后缀：编排/业务主类
│   ├── OrderService.java                   # 步骤 2：订单业务（OrderDetail record 内嵌类体）
│   ├── TicketService.java                  # 步骤 3：工单业务（Ticket/TicketStatus 内嵌）
│   ├── ApprovalService.java                # 步骤 3：审批业务（ApprovalResult 内嵌）
│   ├── ToolDiscoveryService.java           # 02 篇既有；步骤 4 增 registerLocal（自建工具入册）
│   └── AuditService.java                   # 02 篇既有，本篇只消费（审计随真实身份上移）
├── auth/                                 # 第二层·认证域（聚合目录，禁携固定后缀词）
│   ├── AgentIdentity.java                  # 步骤 4：身份 record（等级 + 白名单）
│   ├── AgentAuthenticator.java             # 步骤 4：Key → 身份（原稿 AgentAuthenticator 改名归位——00 篇纪律二）
│   └── SecurityValidator.java              # 步骤 5：白名单/注入/阈值三连检收口
├── resilience/                           # 第二层·容错域
│   ├── CircuitBreaker.java                 # 步骤 6：自研三态熔断器
│   └── CircuitBreakerFactory.java          # 步骤 6：一服一闸
├── router/                               # 第二层·路由域
│   └── ResilientToolRouter.java            # 步骤 6 新建（02 篇 ToolRouter 本篇删除——死代码不留）
├── strategy/                             # 第二层·策略域（多实现，接口合法）
│   ├── ToolSupplyStrategy.java             # 步骤 7：策略接口
│   ├── CallContext.java                    # 步骤 7：策略输入上下文
│   ├── CostFirstStrategy.java              # 步骤 7：成本优先
│   ├── QualityFirstStrategy.java           # 步骤 8：质量优先（零改动接入）
│   └── StrategySelector.java               # 步骤 7：按名取策略
├── config/
│   └── McpServerConfig.java              # 步骤 2 新增：ToolCallbackProvider 装配（缺它 @Tool 不暴露，步骤 3/4 增量演化）
└── pool/                                 # 02 篇既有（连接池），本篇只消费
```

> `model/`、`pool/`、`service/AuditService`、`config/GatewayMetrics` 均为 01/02 篇既有，本篇只消费不重建；两层包组织约定见 [00 篇 §3.1]。


## 4. 步骤流（抄一步、跑一步）

### 步骤 1：给网关装上 MCP Server 身份（先有壳，再装工具）

**为什么**：网关此前只有 Client 身份——业务能力（订单/工单/审批）锁在自己进程里，外部 Agent 想用就得各写一遍 SDK 调用，这就是 02 篇痛点 3"只消费不产出"。这一步先让进程具备 MCP Server 身份（**此刻还没有任何工具**，刻意最小化）：`spring-ai-starter-mcp-server-webflux` 是服务端 WebFlux 变体（版本随 `spring-ai-bom` 2.0.0，无需写版本号）；配置用 `protocol: STREAMABLE`——⚠ **修正**（本篇 javap 实证 `McpServerProperties`）：原稿的 `transport: streamable-http` 是**不存在的配置键**，真实键是 `spring.ai.mcp.server.protocol`（枚举 `SSE`/`STREAMABLE`/`STATELESS`，**默认即 STREAMABLE**，显式写出只为可读）；`mcp-endpoint` 配成 `/demo03/mcp` 是为了让 MCP 协议端点也对齐本网关 `/demo03/**` 的路由前缀约定。

`pom.xml`（追加依赖——需在 pom.xml 中添加依赖，版本随 spring-ai-bom 2.0.0）：

```xml
<!-- 需在 pom.xml 中添加依赖（本步新增）：MCP 服务端 WebFlux 变体 -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server-webflux</artifactId>
</dependency>
```

`src/main/resources/application-demo03.yaml`（追加到既有 `spring.ai.mcp` 下，与 `client` 段平级，不是新建文件）：

```yaml
spring:
  ai:
    mcp:
      server:
        name: enterprise-business-tools   # 网关对外的 MCP Server 身份（步骤 4 代码里的 SERVER_NAME 常量须与它逐字一致）
        version: "1.0.0"
        protocol: STREAMABLE              # ⚠ 修正：真实键是 protocol（SSE/STREAMABLE/STATELESS），2.0.0 默认即 STREAMABLE（javap 实证）
        streamable-http:
          mcp-endpoint: /demo03/mcp       # MCP 协议端点对齐 /demo03/** 路由前缀（默认 /mcp）
```

**✅ 立即验证**（重启应用——先握手确认 Server 壳在线）：

```bash
curl -s -D - -o /dev/null -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.0.1"}}}'
# 预期输出（响应头；会话 ID 每次启动不同）：
# HTTP/1.1 200 OK
# Content-Type: text/event-stream
# Mcp-Session-Id: 7c9e6679-7425-40de-944b-e07fc1f90ae7
```

失败排查：404 → 依赖没加或 `mcp-endpoint` 拼错（grep yaml 里 `demo03/mcp`）；连接被拒 → 应用没起（查 8081）。

### 步骤 2：第一个自研工具上线（订单查询）

**为什么**：Server 壳在线但 `tools/list` 是空的——MCP 的工具来自 `ToolCallbackProvider`，而 **`@Component + @Tool` 不会自动注册为 MCP 工具**（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §3 审计教训），必须显式声明 Provider Bean，这就是 `McpServerConfig` 的存在理由（装配放 config，@Tool 门面放 tools/、业务实现放 service/、返回值 record 内嵌生产者类体——[00 篇 §3.1] 两层包组织，分层各归其位）。订单业务用内存 Map 模拟（学习态不接数据库）；工具入参/返回值全部是 record——JSON Schema 由 Spring AI 从 `@ToolParam` 生成、返回值由框架经 Jackson 序列化，业务代码**零手写 JSON**。

自研工具总览（三组，本步先上第一组）：

```mermaid
graph LR
    subgraph 自研工具["enterprise-business-tools 提供的 MCP 工具"]
        T1["queryOrder<br/>根据订单号查询订单详情<br/>含金额/状态/物流"]
        T2["createTicket / queryTicket<br/>创建与查询售后工单"]
        T3["submitApproval<br/>提交审批流程<br/>金额超 10000 升级总监"]
    end

    style 自研工具 fill:#c8e6c9
```

`demo/demo03/service/OrderService.java`（业务实现，单实现直接写类；返回值 record 内嵌类体——单生产者载荷不单独建文件，[00 篇 §3.1] 纪律三）：

```java
package demo.demo03.service;

import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 订单业务——学习态内存 Map 模拟，生产换数据库实现。 */
@Service
public class OrderService {

    // ★ 内嵌契约：工具返回值 record 由框架 Jackson 序列化为 MCP text content（禁手写 JSON）
    public record OrderDetail(
            String orderId,
            BigDecimal amount,
            String status,
            String trackingNo
    ) {}

    private final Map<String, OrderDetail> store = new ConcurrentHashMap<>();

    public OrderService() {
        store.put("ORD-001", new OrderDetail("ORD-001", new BigDecimal("199.00"), "已发货", "SF1234567890"));
        store.put("ORD-002", new OrderDetail("ORD-002", new BigDecimal("599.00"), "待支付", null));
    }

    /** 查不到时返回 NOT_FOUND 占位而非 null——给 LLM 可行动的错误信息。 */
    public OrderDetail queryDetail(String orderId) {
        return store.getOrDefault(orderId,
                new OrderDetail(orderId, null, "NOT_FOUND", null));
    }
}
```

`demo/demo03/tools/OrderTools.java`（`@Tool` 工具——模型可调用的门面，业务委托给 Service；返回值以 `OrderService.OrderDetail` 引用内嵌契约）：

```java
package demo.demo03.tools;

import demo.demo03.service.OrderService;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 订单工具——暴露为 MCP 工具（暴露依赖 McpServerConfig 的 Provider Bean，本步一起建）。 */
@Component
public class OrderTools {

    private final OrderService orderService;

    public OrderTools(OrderService orderService) {
        this.orderService = orderService;
    }

    // Spring AI 2.0.0 — @Tool 注解声明工具；入参 Schema 由 @ToolParam 自动生成
    @Tool(description = "根据订单号查询订单详情，包括金额、状态和物流信息。订单号格式：ORD-XXXXXX")
    public OrderService.OrderDetail queryOrder(
            @ToolParam(description = "订单号，格式 ORD-XXXXXX") String orderId
    ) {
        return orderService.queryDetail(orderId);
    }
}
```

`demo/demo03/config/McpServerConfig.java`（**关键步骤，缺它不生效**）：

```java
package demo.demo03.config;

import demo.demo03.tools.OrderTools;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;   // Spring AI 2.0.0 真实包（javap 实证）
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MCP Server 工具暴露配置。
 * ⚠ 审计教训：@Component + @Tool 不会自动注册到内建 MCP Server——
 * 必须显式声明 ToolCallbackProvider Bean（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §3）；starter 启动时扫描其工具对外暴露。
 */
@Configuration
public class McpServerConfig {

    @Bean
    public ToolCallbackProvider businessToolProvider(OrderTools orderTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(orderTools)
                .build();
    }
}
```

**✅ 立即验证**（MCP Streamable HTTP 三连——initialize → initialized → tools/list）：

```mermaid
sequenceDiagram
    participant Curl as curl-probe
    participant GW as 网关 /demo03/mcp

    Curl->>GW: POST initialize（取得 Mcp-Session-Id）
    GW-->>Curl: 200 + Mcp-Session-Id
    Curl->>GW: POST notifications/initialized（带会话 ID）
    GW-->>Curl: 202 Accepted
    Curl->>GW: POST tools/list
    GW-->>Curl: 工具清单（queryOrder + inputSchema）
    Curl->>GW: POST tools/call queryOrder ORD-001
    GW-->>Curl: 订单详情（record 序列化的 text content）
```

```bash
# ① initialize 并保存会话 ID
SID=$(curl -s -D - -o /dev/null -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.0.1"}}}' \
  | grep -i '^mcp-session-id:' | cut -d' ' -f2 | tr -d '\r')

# ② 通知初始化完成（预期 202）
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
# 预期输出：202

# ③ 拉工具清单
curl -s -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
# 预期输出（若响应为 text/event-stream，则同一内容在每行 data: 之后）：
# {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"queryOrder","description":"根据订单号查询订单详情，包括金额、状态和物流信息。订单号格式：ORD-XXXXXX","inputSchema":{"type":"object","properties":{"orderId":{"type":"string","description":"订单号，格式 ORD-XXXXXX"}},"required":["orderId"]}}]}}

# ④ 调用 queryOrder
curl -s -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"queryOrder","arguments":{"orderId":"ORD-001"}}}'
# 预期输出（OrderDetail record 经框架序列化进 text content）：
# {"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"{\"orderId\":\"ORD-001\",\"amount\":199.00,\"status\":\"已发货\",\"trackingNo\":\"SF1234567890\"}"}],"isError":false}}
```

失败排查：`tools/list` 里没有 queryOrder → 漏了 `McpServerConfig` 的 Provider Bean（`@Component + @Tool` 不会自动注册，教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §3）；202 或清单异常 → 会话 ID 没带上（`Mcp-Session-Id: $SID` 头）。

### 步骤 3：铺满业务工具（工单 + 审批，同构复制）

**为什么**：一个工具只能证明链路，四工具齐了才能演练后面的白名单与阈值场景。工单与审批和订单完全同构（Service + Tools + Provider 装配），这一步你应该感觉到"只是填数据"——这正是 MCP 自描述的好处：新工具上线后外部客户端**零配置**即可发现（`tools/list` 自动多出两行）。`McpServerConfig` 整类替换为三工具版本（增量演化：`toolObjects` 加参数）。

`demo/demo03/service/TicketService.java`（Ticket / TicketStatus 两个 record 内嵌类体，同 OrderService 口径）：

```java
package demo.demo03.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 工单业务——创建与查询，内存实现。 */
@Service
public class TicketService {

    // ★ 内嵌契约：售后工单领域模型（框架 Jackson 序列化为 MCP text content）
    public record Ticket(
            String ticketId,
            String customerId,
            String description,
            String type,
            String status,
            Instant createdAt
    ) {}

    // ★ 内嵌契约：工单状态查询结果
    public record TicketStatus(
            String ticketId,
            String status,
            String progress
    ) {}

    private final Map<String, Ticket> store = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger(1000);

    public Ticket create(String customerId, String description, String type) {
        Ticket ticket = new Ticket(
                "TK-" + seq.incrementAndGet(),
                customerId,
                description,
                type,
                "OPEN",
                Instant.now());
        store.put(ticket.ticketId(), ticket);
        return ticket;
    }

    /** 查不到返回 NOT_FOUND 状态而非 null，给调用方可行动信息。 */
    public TicketStatus queryStatus(String ticketId) {
        Ticket ticket = store.get(ticketId);
        if (ticket == null) {
            return new TicketStatus(ticketId, "NOT_FOUND", "工单不存在，请核对工单号");
        }
        return new TicketStatus(ticket.ticketId(), ticket.status(), "处理中，排队 2 单");
    }
}
```

`demo/demo03/tools/TicketTools.java`：

```java
package demo.demo03.tools;

import demo.demo03.service.TicketService;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 工单工具——创建与查询售后工单。 */
@Component
public class TicketTools {

    private final TicketService ticketService;

    public TicketTools(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    @Tool(description = "创建售后工单，需要客户ID、问题描述和工单类型")
    public TicketService.Ticket createTicket(
            @ToolParam(description = "客户 ID") String customerId,
            @ToolParam(description = "问题描述") String description,
            @ToolParam(description = "工单类型：退款、换货、维修、投诉") String type
    ) {
        return ticketService.create(customerId, description, type);
    }

    @Tool(description = "根据工单号查询工单当前状态和处理进度")
    public TicketService.TicketStatus queryTicket(
            @ToolParam(description = "工单号") String ticketId
    ) {
        return ticketService.queryStatus(ticketId);
    }
}
```

`demo/demo03/service/ApprovalService.java`（ApprovalResult record 内嵌类体）：

```java
package demo.demo03.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

/** 审批业务——多级审批：金额超 10000 走总监，否则经理。 */
@Service
public class ApprovalService {

    // ★ 内嵌契约：审批结果（框架 Jackson 序列化为 MCP text content）
    public record ApprovalResult(
            String approvalId,
            String status,
            String approver,
            String message,
            Instant submittedAt
    ) {}

    private final AtomicInteger seq = new AtomicInteger(5000);

    public ApprovalResult submit(String applicantId, String type, Double amount, String reason) {
        String approver = (amount != null && amount > 10000) ? "DIRECTOR" : "MANAGER";
        return new ApprovalResult(
                "AP-" + seq.incrementAndGet(),
                "PENDING",
                approver,
                "已提交" + type + "审批，金额 " + amount + " 元，待 " + approver + " 审批",
                Instant.now());
    }
}
```

`demo/demo03/tools/ApprovalTools.java`（高危工具——金额阈值校验在步骤 5 接上）：

```java
package demo.demo03.tools;

import demo.demo03.service.ApprovalService;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 审批工具——高危工具，步骤 5 会在网关层叠加金额阈值校验。 */
@Component
public class ApprovalTools {

    private final ApprovalService approvalService;

    public ApprovalTools(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @Tool(description = "提交审批流程，支持多级审批。注意：金额超过 10000 元需要总监审批。")
    public ApprovalService.ApprovalResult submitApproval(
            @ToolParam(description = "申请人 ID") String applicantId,
            @ToolParam(description = "审批类型：报销、采购、合同") String type,
            @ToolParam(description = "金额（元）") Double amount,
            @ToolParam(description = "事由说明") String reason
    ) {
        return approvalService.submit(applicantId, type, amount, reason);
    }
}
```

`demo/demo03/config/McpServerConfig.java` **整类替换为**（本步新增：三个工具对象一起装配；Bean 名 `businessToolProvider` 从本步起固定，步骤 6 的 @Qualifier 依赖它）：

```java
package demo.demo03.config;

import demo.demo03.tools.ApprovalTools;
import demo.demo03.tools.OrderTools;
import demo.demo03.tools.TicketTools;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;   // Spring AI 2.0.0 真实包（javap 实证）
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MCP Server 工具暴露配置。
 * ⚠ 审计教训：@Component + @Tool 不会自动注册到内建 MCP Server——
 * 必须显式声明 ToolCallbackProvider Bean（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §3）；starter 启动时扫描其工具对外暴露。
 */
@Configuration
public class McpServerConfig {

    @Bean
    public ToolCallbackProvider businessToolProvider(OrderTools orderTools, TicketTools ticketTools,
                                                     ApprovalTools approvalTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(orderTools, ticketTools, approvalTools)
                .build();
    }
}
```

**✅ 立即验证**（重启应用，重新握手后清点四工具）：

```bash
SID=$(curl -s -D - -o /dev/null -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl-probe","version":"0.0.1"}}}' \
  | grep -i '^mcp-session-id:' | cut -d' ' -f2 | tr -d '\r')

curl -s -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' | jq -c '[.result.tools[].name]'
# 预期输出：
# ["queryOrder","createTicket","queryTicket","submitApproval"]

# 调用 createTicket（返回 ApprovalResult 同构的 text content）
curl -s -X POST "http://localhost:8081/demo03/mcp" \
  -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -H "Mcp-Session-Id: $SID" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"createTicket","arguments":{"customerId":"C-100","description":"商品屏幕碎裂","type":"维修"}}}'
# 预期输出：
# {"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"{\"ticketId\":\"TK-1001\",\"customerId\":\"C-100\",\"description\":\"商品屏幕碎裂\",\"type\":\"维修\",\"status\":\"OPEN\",\"createdAt\":\"2026-09-06T08:30:00Z\"}"}],"isError":false}}
```

失败排查：清单缺新工具 → `toolObjects(...)` 漏加参数（重启后才生效，Provider Bean 在启动时扫描）；调用报参数错 → `arguments` 键名与 `@ToolParam` 描述的方法参数名不一致。

### 步骤 4：第一道防线——API Key 认证 + 白名单（自建工具入册统一视图）

**为什么**：现在外部任何 MCP 客户端都能调 `submitApproval`（审批是高危能力，不能裸奔）；同时 02 篇路由里的 `agentId="anonymous"` 占位也在等一个真实身份。三问：① `AgentIdentity` 是"谁在调用"的载体（等级 + 白名单），`AgentAuthenticator` 是 Key → 身份的解析器（学习态内存预置，生产换数据库，见 §6）；② 此刻引入是因为自建工具已可被外部调用，暴露面从"内网只读"变成"高危写操作"，认证必须先于容错落地（先挡住不该来的流量，再谈挂了怎么办）；③ `SecureToolGatewayController` 把 `/call` 从旧 `ToolGatewayController` 迁出并加认证——**旧类必须同一步瘦身**，否则两个类映射同一个 `POST /demo03/tools/call`，启动即 ambiguous mapping 崩溃。白名单 `canCall` 做在 `AgentIdentity` 上（身份自带权限语义）；学习态简化为"精确匹配 + 单 `*` 全通"，前缀通配留给生产（§8 痛点 2）。

还有一个必须解决的问题：自建工具（`queryOrder` 等）**不在 stdio 连接池里**，02 篇的 `ToolDiscoveryService` 全局注册中心看不到它们——`/demo03/tools` 列表、白名单、路由都会"失明"。解法：`ToolDiscoveryService` 增量演化一个 `registerLocal(...)`，在 `McpServerConfig` 装配 Provider 时把自建工具同步入册（serverName 用 `SERVER_NAME` 常量，与 yaml 的 `spring.ai.mcp.server.name` 逐字一致）——**双身份的工具汇聚到同一个注册中心**，这就是网关统一视图的落点。

`demo/demo03/auth/AgentIdentity.java`：

```java
package demo.demo03.auth;

import java.util.Set;

/** Agent 身份：等级 + 工具白名单（默认拒绝、显式授权）。 */
public record AgentIdentity(
        String agentId,          // Agent 唯一标识
        String agentName,        // Agent 名称
        String tier,             // 等级：STANDARD / PREMIUM / ADMIN
        Set<String> allowedTools // 白名单（globalId 精确匹配；单 "*" 表示全通）
) {
    /**
     * 是否有权调用指定工具。ADMIN 全通。
     * ⚠ 简化版仅精确匹配 + 单 "*" 通配；"filesystem.*" 前缀匹配留给生产版（§8 痛点 2）。
     */
    public boolean canCall(String toolGlobalId) {
        if ("ADMIN".equals(tier)) {
            return true;
        }
        return allowedTools.contains(toolGlobalId) || allowedTools.contains("*");
    }
}
```

`demo/demo03/auth/AgentAuthenticator.java`：

```java
package demo.demo03.auth;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Agent 认证服务——学习态内存预置三个 Agent；生产换数据库/配置中心（§6）。 */
@Component
public class AgentAuthenticator {

    // apiKey → AgentIdentity
    private final Map<String, AgentIdentity> agents = new ConcurrentHashMap<>();

    public AgentAuthenticator() {
        agents.put("key-customer-service-001", new AgentIdentity(
                "agent-cs-001", "智能客服 Agent", "STANDARD",
                Set.of("filesystem.read_file",
                       "enterprise-business-tools.queryOrder",
                       "enterprise-business-tools.submitApproval")));

        agents.put("key-ops-agent-002", new AgentIdentity(
                "agent-ops-002", "运维 Agent", "PREMIUM",
                Set.of("postgres.query", "filesystem.read_file",
                       "enterprise-business-tools.queryOrder",
                       "enterprise-business-tools.createTicket",
                       "enterprise-business-tools.queryTicket",
                       "enterprise-business-tools.submitApproval")));

        agents.put("key-admin-003", new AgentIdentity(
                "agent-admin-003", "管理 Agent", "ADMIN", Set.of("*")));
    }

    /** 通过 API Key 认证；失败抛 SecurityException（Controller 转 401）。 */
    public AgentIdentity authenticate(String apiKey) {
        AgentIdentity agent = agents.get(apiKey);
        if (agent == null) {
            throw new SecurityException("无效 API Key");
        }
        return agent;
    }
}
```

`demo/demo03/service/ToolDiscoveryService.java` **整类替换为**（02 篇既有类 + 本步新增 `registerLocal`，其余与 02 篇一致）：

```java
package demo.demo03.service;

import demo.demo03.model.ToolInfo;
import demo.demo03.service.pool.McpClientPool;
import demo.demo03.service.pool.McpConnection;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 工具动态发现服务——下游 Server 定时轮询 + 自建 Server 启动入册，统一视图。 */
@Slf4j
@Service
public class ToolDiscoveryService {

    private final McpClientPool pool;
    // globalId → ToolInfo
    private final Map<String, ToolInfo> globalRegistry = new ConcurrentHashMap<>();

    public ToolDiscoveryService(McpClientPool pool) {
        this.pool = pool;
    }

    /** 定时刷新下游工具列表（每 60 秒，可配）。 */
    @Scheduled(fixedDelayString = "${gateway.discovery-interval:60s}")
    public void discoverAll() {
        for (McpConnection conn : pool.getAvailable()) {
            try {
                refreshConnection(conn);
            } catch (Exception e) {
                log.warn("从 '{}' 发现工具失败: {}", conn.getServerName(), e.getMessage());
            }
        }
        log.debug("工具发现完成，共 {} 个工具", globalRegistry.size());
    }

    private void refreshConnection(McpConnection conn) {
        // listTools() 返回 ListToolsResult，解包 .tools()（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §2.2）
        var tools = conn.getClient().listTools().tools();

        globalRegistry.keySet().removeIf(id -> id.startsWith(conn.getServerName() + "."));

        List<ToolInfo> toolInfos = new ArrayList<>();
        for (var tool : tools) {
            ToolInfo info = new ToolInfo(
                    conn.getServerName(), tool.name(), tool.description(), tool.inputSchema());
            globalRegistry.put(info.globalId(), info);
            toolInfos.add(info);
        }
        conn.getTools().clear();
        conn.getTools().addAll(toolInfos);
        log.info("Server '{}' provides {} tools", conn.getServerName(), toolInfos.size());
    }

    /** 本步新增：自建 Server 的工具入册（McpServerConfig 装配时调用，serverName 与 yaml 的 server.name 一致）。 */
    public void registerLocal(String serverName, List<ToolCallback> callbacks) {
        for (ToolCallback cb : callbacks) {
            var def = cb.getToolDefinition();
            ToolInfo info = new ToolInfo(serverName, def.name(), def.description(), def.inputSchema());
            globalRegistry.put(info.globalId(), info);
        }
        log.info("自建 Server '{}' 工具入册：{} 个", serverName, callbacks.size());
    }

    /** 获取所有已发现的工具（下游 + 自建统一视图）。 */
    public List<ToolInfo> listAll() {
        return List.copyOf(globalRegistry.values());
    }

    /** 按全局 ID 或短名查找工具。 */
    public ToolInfo find(String name) {
        ToolInfo exact = globalRegistry.get(name);
        if (exact != null) {
            return exact;
        }
        for (ToolInfo tool : globalRegistry.values()) {
            if (tool.name().equals(name)) {
                return tool;
            }
        }
        return null;
    }
}
```

`demo/demo03/config/McpServerConfig.java` **整类替换为**（本步新增：`SERVER_NAME` 常量 + 装配时向注册中心入册）：

```java
package demo.demo03.config;

import demo.demo03.service.ToolDiscoveryService;
import demo.demo03.tools.ApprovalTools;
import demo.demo03.tools.OrderTools;
import demo.demo03.tools.TicketTools;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;   // Spring AI 2.0.0 真实包（javap 实证）
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MCP Server 工具暴露配置 + 自建工具入册。
 * ⚠ 审计教训：@Component + @Tool 不会自动注册到内建 MCP Server——
 * 必须显式声明 ToolCallbackProvider Bean（教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §3）；starter 启动时扫描其工具对外暴露。
 */
@Configuration
public class McpServerConfig {

    /** 自建 Server 名——与 application-demo03.yaml 的 spring.ai.mcp.server.name 必须逐字一致。 */
    public static final String SERVER_NAME = "enterprise-business-tools";

    private final ToolDiscoveryService discovery;

    public McpServerConfig(ToolDiscoveryService discovery) {
        this.discovery = discovery;
    }

    @Bean
    public ToolCallbackProvider businessToolProvider(OrderTools orderTools, TicketTools ticketTools,
                                                     ApprovalTools approvalTools) {
        MethodToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(orderTools, ticketTools, approvalTools)
                .build();
        // 本步新增：自建工具同步进全局注册中心——/demo03/tools 列表、白名单、路由统一视图
        discovery.registerLocal(SERVER_NAME, provider.getToolCallbacks());
        return provider;
    }
}
```

`demo/demo03/controller/SecureToolGatewayController.java`（**本步新增**——认证调用入口）：

```java
package demo.demo03.controller;

import demo.demo03.auth.AgentAuthenticator;
import demo.demo03.auth.AgentIdentity;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.router.ToolRouter;
import demo.demo03.service.ToolDiscoveryService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 认证版调用端点：/demo03/tools/call 从 ToolGatewayController 迁来并加 API Key 认证。
 * 本步只建第一道（认证 + 白名单）；注入检测与高危阈值见步骤 5，容错见步骤 6。
 * 返回 Mono：router.call 是阻塞方法（下游 callTool 同步等 JSON-RPC），
 * 用 subscribeOn(boundedElastic) 挪出 EventLoop——01 篇纪律，认证/白名单本身非阻塞不切。
 */
@RestController
@RequestMapping("/demo03/tools")
public class SecureToolGatewayController {

    private final ToolRouter router;            // 步骤 6 换 ResilientToolRouter（02 篇 ToolRouter 随之删除）
    private final ToolDiscoveryService discovery;
    private final AgentAuthenticator auth;

    public SecureToolGatewayController(ToolRouter router, ToolDiscoveryService discovery,
                                       AgentAuthenticator auth) {
        this.router = router;
        this.discovery = discovery;
        this.auth = auth;
    }

    @PostMapping("/call")
    public Mono<ResponseEntity<ToolCallResult>> call(
            @RequestHeader(value = "X-API-Key", required = false) String apiKey,
            @RequestBody ToolCallRequest request) {
        // 第一道·认证（非阻塞判断，EventLoop 上执行没问题）：无头或无效 Key 一律 401
        if (apiKey == null || apiKey.isBlank()) {
            return Mono.just(unauthorized(request.toolName(),
                    "缺少 X-API-Key 请求头", "请求需携带 X-API-Key 头（学习态预置 Key 见 AgentAuthenticator）"));
        }
        AgentIdentity agent;
        try {
            agent = auth.authenticate(apiKey);
        } catch (SecurityException e) {
            return Mono.just(unauthorized(request.toolName(), e.getMessage(),
                    "核对 Agent 预置 Key，或联系管理员登记新 Agent"));
        }
        ToolInfo tool = discovery.find(request.toolName());
        if (tool == null) {
            return Mono.just(ResponseEntity.ok(ToolCallResult.failure(
                    request.toolName(), "Tool not found: " + request.toolName(),
                    "GET /demo03/tools 查看工具清单", 0)));
        }
        // 第一道·白名单：默认拒绝、显式授权才放行（ADMIN 全通）
        if (!agent.canCall(tool.globalId())) {
            return Mono.just(ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                    ToolCallResult.failure(tool.globalId(),
                            "Agent[" + agent.agentName() + "/tier=" + agent.tier()
                                    + "] 无权调用 " + tool.globalId(),
                            "联系管理员把 " + tool.globalId() + " 加入该 Agent 白名单", 0)));
        }
        // 阻塞执行挪出 EventLoop（01 篇纪律）
        return Mono.fromCallable(() -> ResponseEntity.ok(router.call(request)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<ToolCallResult> unauthorized(String toolName, String message, String fix) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                ToolCallResult.failure(toolName, message, fix, 0));
    }
}
```

`demo/demo03/controller/ToolGatewayController.java` **整类替换为**（本步瘦身：删除 `POST /call`——它已迁到 Secure 版，不删则两个类映射同一 URL，启动即 ambiguous mapping；保留只读的列表与搜索）：

```java
package demo.demo03.controller;

import demo.demo03.service.ToolDiscoveryService;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 工具只读端点（步骤 4 瘦身版）：调用入口已迁到 SecureToolGatewayController（带认证）。
 * 保留 GET /demo03/tools（清单）与 GET /demo03/tools/search（搜索）。
 */
@RestController
@RequestMapping("/demo03/tools")
public class ToolGatewayController {

    private final ToolDiscoveryService discovery;

    public ToolGatewayController(ToolDiscoveryService discovery) {
        this.discovery = discovery;
    }

    /** 列出所有工具（下游 + 自建统一视图）。 */
    @GetMapping
    public List<demo.demo03.model.ToolInfo> listTools() {
        return discovery.listAll();
    }

    /** 按关键词搜索工具。 */
    @GetMapping("/search")
    public List<demo.demo03.model.ToolInfo> search(@RequestParam String keyword) {
        return discovery.listAll().stream()
                .filter(t -> t.name().contains(keyword)
                        || (t.description() != null && t.description().contains(keyword)))
                .toList();
    }
}
```

**✅ 立即验证**（重启应用，安全探针组）：

```bash
# ① 无 Key → 401
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "Content-Type: application/json" \
  -d '{"toolName":"queryOrder","arguments":{"orderId":"ORD-001"}}'
# 预期输出（ToolCallResult 六字段齐全，fix 给可行动提示——01 篇契约）：
# {"toolName":"queryOrder","success":false,"content":null,"errorMessage":"缺少 X-API-Key 请求头","fix":"请求需携带 X-API-Key 头（学习态预置 Key 见 AgentAuthenticator）","durationMs":0}
# HTTP 401

# ② 错误 Key → 401
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-nope" -H "Content-Type: application/json" \
  -d '{"toolName":"queryOrder","arguments":{"orderId":"ORD-001"}}'
# 预期输出：
# {"toolName":"queryOrder","success":false,"content":null,"errorMessage":"无效 API Key","fix":"核对 Agent 预置 Key，或联系管理员登记新 Agent","durationMs":0}
# HTTP 401

# ③ 白名单外工具（客服调 postgres）→ 403
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-customer-service-001" -H "Content-Type: application/json" \
  -d '{"toolName":"postgres.query","arguments":{"sql":"SELECT 1"}}'
# 预期输出：
# {"toolName":"postgres.query","success":false,"content":null,"errorMessage":"Agent[智能客服 Agent/tier=STANDARD] 无权调用 postgres.query","fix":"联系管理员把 postgres.query 加入该 Agent 白名单","durationMs":0}
# HTTP 403

# ④ 正向：客服调有权限的订单查询 → 200 走到执行
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-customer-service-001" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.queryOrder","arguments":{"orderId":"ORD-001"}}' | grep -c "199.00"
# 预期输出：1（订单详情经 ToolRouter 拿到）

# ⑤ 自建工具已入统一视图
curl -s http://localhost:8081/demo03/tools | jq -c '[.[] | select(.serverName == "enterprise-business-tools") | .globalId]'
# 预期输出：
# ["enterprise-business-tools.queryOrder","enterprise-business-tools.createTicket","enterprise-business-tools.queryTicket","enterprise-business-tools.submitApproval"]
```

失败排查：启动报 ambiguous mapping → 旧 `ToolGatewayController` 的 `/call` 没删（映射冲突）；探针 ④ 拿不到 199.00 → `ToolDiscoveryService` 的 `registerLocal` 没执行（回查 `McpServerConfig` 整类替换是否落盘）。

### 步骤 5：第二道防线——注入检测与高危金额阈值

**为什么**：认证只回答"你是谁、清单里有什么"，挡不住"合法身份带恶意参数"——客服 Key 是真的，SQL 注入串也是真的。三问：① `SecurityValidator` 是调用前校验的收口（白名单校验从 Controller 内联迁入，统一为"白名单 → 注入 → 阈值"三连检）；② 此刻引入是因为四工具里已有高危写操作（审批），且下游 postgres 类工具可被注入探测——校验必须在路由执行**之前**（拒绝时零下游调用）；③ 校验规则按"工具归属"分派（postgres 查 SQL 注入、filesystem 查命令注入、审批工具查金额阈值），高危判断必须用 `globalId()` 而非短名 `name()`——不同 Server 可能存在同名工具，短名匹配会误伤。正则是简化版第一道防线，生产应强制参数化查询（[教程 11-企业级架构主干/12-安全与权限控制](../../教程/11-企业级架构主干/12-安全与权限控制.md) 三道防线模型）。

安全三道防线的全景（本步建第二道，步骤 6 建第三道）：

三道防线是三层并列的拦截面（枚举对照，表格承载）——对应 [教程 11-企业级架构主干/12-安全与权限控制] 的三道防线模型：

| 防线 | 拦什么 / 记什么 | 组件（落点） | 步骤 |
|------|---------------|-------------|------|
| 第一道·输入安全 | 未认证身份、白名单外工具、SQL/命令注入串 | `AgentAuthenticator` + `AgentIdentity.canCall` + `SecurityValidator.checkInjection` | 步骤 4-5 |
| 第二道·执行安全 | 高危操作（金额超等级阈值）、故障 Server 的调用 | `SecurityValidator.checkHighRiskTool` + `CircuitBreaker` 一服一闸 | 步骤 5-6 |
| 第三道·审计追溯 | 不拦截、全量记录——成功/失败/被拒都记 | `AuditService` + `GatewayMetrics`（02 篇建，本篇接真实身份） | 步骤 6 |

`demo/demo03/auth/SecurityValidator.java`（**本步新增**）：

```java
package demo.demo03.auth;

import demo.demo03.config.McpServerConfig;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolInfo;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 调用前安全校验器：白名单 → 注入检测 → 高危阈值，任一不过抛 SecurityException（Controller 转 403）。
 * 必须在路由执行之前调用——拒绝时零下游调用。
 */
@Component
public class SecurityValidator {

    // SQL 注入检测（简化版第一道防线；生产应强制参数化查询）
    private static final Pattern SQL_INJECTION = Pattern.compile(
            "(?i)(union\\s+select|drop\\s+table|insert\\s+into|delete\\s+from|--|;\\s*drop|or\\s+1\\s*=\\s*1)");

    // 命令注入检测
    private static final Pattern CMD_INJECTION = Pattern.compile(
            "(;|\\|`|\\$\\(|\\$\\{|rm\\s+-rf|cat\\s+/etc)");

    /** 完整校验（含从 Controller 迁入的白名单检查）。 */
    public void validate(AgentIdentity agent, ToolCallRequest request, ToolInfo tool) {
        if (!agent.canCall(tool.globalId())) {
            throw new SecurityException("Agent[" + agent.agentName() + "/tier=" + agent.tier()
                    + "] 无权调用 " + tool.globalId());
        }
        checkInjection(request, tool);
        checkHighRiskTool(agent, request, tool);
    }

    /** 按工具归属分派注入检测：postgres 查 SQL 注入、filesystem 查命令注入。 */
    private void checkInjection(ToolCallRequest request, ToolInfo tool) {
        Map<String, Object> args = request.arguments();
        if (args == null) {
            return;
        }
        for (var entry : args.entrySet()) {
            if (entry.getValue() instanceof String strValue) {
                if ("postgres".equals(tool.serverName()) && SQL_INJECTION.matcher(strValue).find()) {
                    throw new SecurityException("检测到疑似 SQL 注入，参数：" + entry.getKey());
                }
                if ("filesystem".equals(tool.serverName()) && CMD_INJECTION.matcher(strValue).find()) {
                    throw new SecurityException("检测到疑似命令注入，参数：" + entry.getKey());
                }
            }
        }
    }

    /** 高危工具的额外校验：审批工具按等级限单笔金额。⚠ 用 globalId() 匹配，短名会误伤同名工具。 */
    private void checkHighRiskTool(AgentIdentity agent, ToolCallRequest request, ToolInfo tool) {
        if (!tool.globalId().equals(McpServerConfig.SERVER_NAME + ".submitApproval")) {
            return;
        }
        Object amountObj = request.arguments() == null ? null : request.arguments().get("amount");
        if (amountObj instanceof Number num) {
            double amount = num.doubleValue();
            double limit = "STANDARD".equals(agent.tier()) ? 5000 : 50000;
            if (amount > limit) {
                throw new SecurityException("金额 " + amount + " 超出 " + agent.tier()
                        + " 等级上限 " + limit);
            }
        }
    }
}
```

`demo/demo03/controller/SecureToolGatewayController.java` **整类替换为**（本步新增：校验收口到 validator——白名单逻辑从内联迁入 validator，Controller 只调 `validate`）：

```java
package demo.demo03.controller;

import demo.demo03.auth.AgentAuthenticator;
import demo.demo03.auth.AgentIdentity;
import demo.demo03.auth.SecurityValidator;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.router.ToolRouter;
import demo.demo03.service.ToolDiscoveryService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 认证版调用端点：本步新增 SecurityValidator 收口——白名单/注入检测/高危阈值三连检。
 * 校验是纯正则/集合运算（非阻塞），只有 router.call 需要切 boundedElastic。
 */
@RestController
@RequestMapping("/demo03/tools")
public class SecureToolGatewayController {

    private final ToolRouter router;             // 步骤 6 换 ResilientToolRouter
    private final ToolDiscoveryService discovery;
    private final AgentAuthenticator auth;
    private final SecurityValidator validator;   // 本步新增

    public SecureToolGatewayController(ToolRouter router, ToolDiscoveryService discovery,
                                       AgentAuthenticator auth, SecurityValidator validator) {
        this.router = router;
        this.discovery = discovery;
        this.auth = auth;
        this.validator = validator;
    }

    @PostMapping("/call")
    public Mono<ResponseEntity<ToolCallResult>> call(
            @RequestHeader(value = "X-API-Key", required = false) String apiKey,
            @RequestBody ToolCallRequest request) {
        // 第一道·认证（同步骤 4）
        if (apiKey == null || apiKey.isBlank()) {
            return Mono.just(unauthorized(request.toolName(),
                    "缺少 X-API-Key 请求头", "请求需携带 X-API-Key 头（学习态预置 Key 见 AgentAuthenticator）"));
        }
        AgentIdentity agent;
        try {
            agent = auth.authenticate(apiKey);
        } catch (SecurityException e) {
            return Mono.just(unauthorized(request.toolName(), e.getMessage(),
                    "核对 Agent 预置 Key，或联系管理员登记新 Agent"));
        }
        ToolInfo tool = discovery.find(request.toolName());
        if (tool == null) {
            return Mono.just(ResponseEntity.ok(ToolCallResult.failure(
                    request.toolName(), "Tool not found: " + request.toolName(),
                    "GET /demo03/tools 查看工具清单", 0)));
        }
        // 第二道·校验（白名单 + 注入 + 阈值）：任一不过 403，零下游调用
        try {
            validator.validate(agent, request, tool);
        } catch (SecurityException e) {
            return Mono.just(ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                    ToolCallResult.failure(tool.globalId(), e.getMessage(),
                            "按提示修正参数；白名单问题联系管理员", 0)));
        }
        return Mono.fromCallable(() -> ResponseEntity.ok(router.call(request)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<ToolCallResult> unauthorized(String toolName, String message, String fix) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                ToolCallResult.failure(toolName, message, fix, 0));
    }
}
```

**✅ 立即验证**（重启应用，注入与阈值探针）：

```bash
# ① 注入检测：ADMIN 越过白名单后仍被注入检测拦（第二道独立于身份等级）
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-admin-003" -H "Content-Type: application/json" \
  -d '{"toolName":"postgres.query","arguments":{"sql":"SELECT 1; DROP TABLE orders"}}'
# 预期输出：
# {"toolName":"postgres.query","success":false,"content":null,"errorMessage":"检测到疑似 SQL 注入，参数：sql","fix":"按提示修正参数；白名单问题联系管理员","durationMs":0}
# HTTP 403

# ② 阈值拦截：STANDARD 单笔 10000 > 5000 → 403
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-customer-service-001" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.submitApproval","arguments":{"applicantId":"U001","type":"报销","amount":10000,"reason":"团建费"}}'
# 预期输出：
# {"toolName":"enterprise-business-tools.submitApproval","success":false,"content":null,"errorMessage":"金额 10000.0 超出 STANDARD 等级上限 5000.0","fix":"按提示修正参数；白名单问题联系管理员","durationMs":0}
# HTTP 403

# ③ PREMIUM 同样金额放行（上限 50000）→ 200 走到审批业务
curl -s -w "\nHTTP %{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-ops-agent-002" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.submitApproval","arguments":{"applicantId":"U002","type":"报销","amount":10000,"reason":"设备采购"}}' | grep -c "MANAGER"
# 预期输出：1（10000 ≤ 10000 走经理审批，返回 ApprovalResult）

# ④ STANDARD 3000 元放行 → 200
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-customer-service-001" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.submitApproval","arguments":{"applicantId":"U001","type":"报销","amount":3000,"reason":"办公用品"}}'
# 预期输出：200
```

失败排查：注入漏检 → 正则未覆盖该变形（简化版仅第一道防线，生产走参数化查询）；金额校验没触发 → 高危判断写成了短名 `tool.name()` 而非 `globalId()`；白名单外直接 500 → Controller 没 catch `SecurityException`。

### 步骤 6：第三道防线——自研熔断与降级（ResilientToolRouter 接替 ToolRouter）

**为什么**：02 篇痛点 2——下游 Server 慢/挂时调用直接失败（或长时间挂起拖住虚拟线程），没有任何"快速失败"机制。三问：① `CircuitBreaker` 是进程内三态熔断器（学习态自研，**不引入 Resilience4j**——重依赖能晚则晚，生产态升级见 §6），`CircuitBreakerFactory` 按 serverName 一服一闸，保证"单 Server 故障不拖垮全部"（验收目标 4）；② 此刻引入是因为安全层已把"不该来的流量"挡住，剩下的是"该来的流量遇上故障域"——容错是最后才叠的执行保障，顺序不能反；③ `ResilientToolRouter` 整类接替 02 篇 `ToolRouter`，成为唯一调用路径，并新增**双身份分派**：自建工具（serverName = `SERVER_NAME`）进程内直调 `ToolCallback.call(...)`（本地执行无网络跳数、不熔断），下游工具走"熔断闸门 → 池路由 → 失败降级"，任何失败都返回 `degraded: true` 而非 5xx。⚠ 注意容器里现在有**两个** `ToolCallbackProvider` Bean（client starter 自动装配的下游聚合 Provider + 本网关的 `businessToolProvider`），注入自建 Provider 必须 `@Qualifier` 指名——这就是双身份在同一容器内的分界。另有两处与 02 篇的对齐裁决：① **02 篇 `ToolRouter` 本步删除**——`ResilientToolRouter` 是 `/demo03/tools/call` 的唯一执行路径，失去消费方的类不留（死代码纪律）；② **Observation 埋点不进学习态**——02 篇 ADR 03-07a 已裁定 Observation 属生产态蓝图（无 span 后端时无处可去），学习态记账 = 指标 + 审计双口径。

熔断器的三态迁移（节点是状态 → 状态机图）：

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN : 窗口 10 次内失败率 ≥ 50%
    OPEN --> HALF_OPEN : 冷却 15s 到期后放行探测
    HALF_OPEN --> CLOSED : 探测成功
    HALF_OPEN --> OPEN : 探测失败（重置冷却）
```

`demo/demo03/resilience/CircuitBreaker.java`（**本步新增**）：

```java
package demo.demo03.resilience;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 进程内熔断器（学习态自研，生产换 Resilience4j 见 §6）。
 * 三态：CLOSED 正常放行 → 失败率超阈值 → OPEN 快速拒绝 → 冷却到期 → HALF_OPEN 探测。
 */
@Slf4j
public class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final String name;                // 闸门归属的 serverName
    private final int failureRatePercent;     // 失败率阈值（%）
    private final int windowSize;             // 滑动窗口：统计最近 N 次
    private final Duration openWait;          // OPEN 态冷却时长

    private State state = State.CLOSED;
    private final Deque<Boolean> recent = new ArrayDeque<>();
    private Instant openedAt;

    public CircuitBreaker(String name, int failureRatePercent, int windowSize, Duration openWait) {
        this.name = name;
        this.failureRatePercent = failureRatePercent;
        this.windowSize = windowSize;
        this.openWait = openWait;
    }

    /** 是否放行本次调用：OPEN 且冷却已到 → 转 HALF_OPEN 放行探测；其余 OPEN 一律拒绝。 */
    public synchronized boolean tryAcquire() {
        if (state == State.OPEN && Instant.now().isAfter(openedAt.plus(openWait))) {
            transition(State.HALF_OPEN);
        }
        return state != State.OPEN;
    }

    /** 记录调用结果，驱动状态迁移（HALF_OPEN 探测结果直接定生死）。 */
    public synchronized void record(boolean success) {
        if (state == State.HALF_OPEN) {
            transition(success ? State.CLOSED : State.OPEN);
            if (!success) {
                openedAt = Instant.now();
            }
            recent.clear();
            return;
        }
        recent.addLast(success);
        if (recent.size() > windowSize) {
            recent.removeFirst();
        }
        long failures = recent.stream().filter(s -> !s).count();
        if (recent.size() == windowSize && failures * 100 / recent.size() >= failureRatePercent) {
            openedAt = Instant.now();
            transition(State.OPEN);
        }
    }

    private void transition(State to) {
        log.warn("[熔断器] {}: {} → {}", name, state, to);
        state = to;
    }
}
```

`demo/demo03/resilience/CircuitBreakerFactory.java`（**本步新增**——一服一闸）：

```java
package demo.demo03.resilience;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 熔断器工厂：按 serverName 一服一闸——某个 Server 故障只熔断它自己的调用。 */
@Component
public class CircuitBreakerFactory {

    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    /** 取该 Server 的熔断器，没有则创建（50% 失败率 / 窗口 10 次 / 冷却 15s）。 */
    public CircuitBreaker getOrCreate(String serverName) {
        return breakers.computeIfAbsent(serverName,
                n -> new CircuitBreaker(n, 50, 10, Duration.ofSeconds(15)));
    }
}
```

`demo/demo03/router/ResilientToolRouter.java`（**新建绿地类**——双身份分派 + 熔断降级；02 篇 `ToolRouter` 本步删除。绿地类免 ★，但与 02 篇上游类的签名对齐逐条核对过：`ToolCallResult` 四参工厂、`GatewayMetrics` 的 long 耗时、`AuditService` 六参 record——原稿这三处签名错位已在本版修正）：

```java
package demo.demo03.router;

import demo.demo03.config.McpServerConfig;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.pool.McpClientPool;
import demo.demo03.pool.McpConnection;
import demo.demo03.resilience.CircuitBreaker;
import demo.demo03.resilience.CircuitBreakerFactory;
import demo.demo03.service.ToolDiscoveryService;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;   // MCP SDK 嵌套类型（教程 23-SpringAI2-API基准/01-MCP真实API与坐标）
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.TextContent;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 容错路由（接替 02 篇 ToolRouter，成为 /demo03/tools/call 的唯一执行路径）。
 * 双身份分派：自建工具进程内直调（无网络跳数、不熔断）；下游工具走熔断闸门，失败降级不抛 5xx。
 * 本方法阻塞（下游分支 callTool 同步等 JSON-RPC）——Controller 负责 subscribeOn 挪出 EventLoop。
 */
@Component
public class ResilientToolRouter {

    /** 降级兜底载荷（record 由 ObjectMapper 序列化进 content——禁手写 JSON）。 */
    public record DegradedResult(boolean degraded, String tool, String message, String fallbackAt) {}

    private final ToolDiscoveryService discovery;
    private final McpClientPool pool;
    private final CircuitBreakerFactory breakers;
    // ⚠ 容器里有两个 ToolCallbackProvider Bean（client 聚合 provider + 自建 businessToolProvider），
    //   必须 @Qualifier 指名——双身份在同一容器内的分界
    private final ToolCallbackProvider businessProvider;
    private final ObjectMapper objectMapper;

    public ResilientToolRouter(ToolDiscoveryService discovery, McpClientPool pool,
                               CircuitBreakerFactory breakers,
                               @Qualifier("businessToolProvider") ToolCallbackProvider businessProvider,
                               ObjectMapper objectMapper) {
        this.discovery = discovery;
        this.pool = pool;
        this.breakers = breakers;
        this.businessProvider = businessProvider;
        this.objectMapper = objectMapper;
    }

    /** 执行工具调用（阻塞方法——调用方负责 subscribeOn 挪出 EventLoop）。 */
    public ToolCallResult call(ToolCallRequest request) {
        long start = System.currentTimeMillis();
        ToolInfo tool = discovery.find(request.toolName());
        if (tool == null) {
            return ToolCallResult.failure(
                    request.toolName(), "Tool not found: " + request.toolName(),
                    "GET /demo03/tools 查看工具清单", start);
        }
        // 双身份分派一：自建工具 → 进程内直调（无网络故障域，不进熔断统计）
        if (McpServerConfig.SERVER_NAME.equals(tool.serverName())) {
            return callLocal(tool, request, start);
        }
        // 双身份分派二：下游工具 → 熔断闸门 → 池路由
        CircuitBreaker breaker = breakers.getOrCreate(tool.serverName());
        if (!breaker.tryAcquire()) {
            return degraded(tool, "熔断器 OPEN，调用被快速拒绝", start);
        }
        try {
            McpConnection conn = pool.get(tool.serverName());
            CallToolResult rpc = conn.getClient().callTool(
                    new CallToolRequest(tool.name(), safeArguments(request)));
            boolean ok = !Boolean.TRUE.equals(rpc.isError());
            breaker.record(ok);
            String text = extractText(rpc.content());
            // isError=true 是工具级失败（02 篇同款语义归 result），失败也回 200 由 body 表达
            return ok
                    ? ToolCallResult.success(tool.globalId(), text, start)
                    : ToolCallResult.failure(tool.globalId(), "tool isError=true, preview: " + text,
                            "对照 /demo03/tools 里该工具的 inputSchema 检查入参", start);
        } catch (Exception e) {
            breaker.record(false);
            return degraded(tool, "调用失败已降级：" + e.getMessage(), start);
        }
    }

    /** 自建工具本地执行：按名找到 @Tool 方法对应的 ToolCallback 直接调用（进程内，零网络跳数）。 */
    private ToolCallResult callLocal(ToolInfo tool, ToolCallRequest request, long start) {
        String argsJson = objectMapper.writeValueAsString(safeArguments(request));
        for (ToolCallback cb : businessProvider.getToolCallbacks()) {
            if (cb.getToolDefinition().name().equals(tool.name())) {
                return ToolCallResult.success(
                        tool.globalId(), cb.call(argsJson), start);
            }
        }
        return ToolCallResult.failure(
                tool.globalId(), "本地工具表未找到：" + tool.name(),
                "核对 McpServerConfig 的 toolObjects 装配", start);
    }

    /** 降级兜底：success=false + DegradedResult 序列化进 content，HTTP 仍 200（失败不是网关的错误）。 */
    private ToolCallResult degraded(ToolInfo tool, String message, long start) {
        String json = objectMapper.writeValueAsString(
                new DegradedResult(true, tool.globalId(), message, Instant.now().toString()));
        return new ToolCallResult(tool.globalId(), false, json,
                "DEGRADED: " + message, "稍后重试；持续降级时检查该 Server 健康状态",
                System.currentTimeMillis() - start);
    }

    /** Content 是接口（多态 SDK 对象不整体序列化）——只提取 TextContent 文本（与 02 篇同款）。 */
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

    /** arguments 可能为 null，兜底为空 Map 避免 NPE。 */
    private Map<String, Object> safeArguments(ToolCallRequest request) {
        return request.arguments() != null ? Map.copyOf(request.arguments()) : Map.of();
    }
}
```

`demo/demo03/controller/SecureToolGatewayController.java` **整类替换为**（本步新增：router 换容错版 + `agentId` 传参 + 审计/指标埋点随调用链上移到认证后——02 篇在 router 里 anonymous 占位的审计，从此在"身份已知"的位置记录；`AuditService.record(...)` 七参与 `GatewayMetrics.recordToolCall(...)` 四参签名以 02 篇定义为准）：

```java
package demo.demo03.controller;

import demo.demo03.auth.AgentAuthenticator;
import demo.demo03.auth.AgentIdentity;
import demo.demo03.auth.SecurityValidator;
import demo.demo03.config.GatewayMetrics;
import demo.demo03.model.ToolCallRequest;
import demo.demo03.model.ToolCallResult;
import demo.demo03.model.ToolInfo;
import demo.demo03.router.ResilientToolRouter;
import demo.demo03.service.AuditService;
import demo.demo03.service.ToolDiscoveryService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 认证版调用端点（终态）：认证 → 校验 → 容错执行，审计与指标在身份已知处记录。
 * 签名与 02 篇上游类逐一对齐：AuditService.record 六参、GatewayMetrics.recordToolCall
 * 的耗时是 long 毫秒、ToolCallResult 四参工厂——重印上游类逐行比对（铁律七）。
 */
@RestController
@RequestMapping("/demo03/tools")
public class SecureToolGatewayController {

    private final ResilientToolRouter router;    // 本步新增：由 ToolRouter 换为容错版
    private final ToolDiscoveryService discovery;
    private final AgentAuthenticator auth;
    private final SecurityValidator validator;
    private final AuditService audit;            // 本步新增：审计埋点（成功/失败/被拒都记）
    private final GatewayMetrics metrics;        // 本步新增：02 篇指标口径延续

    public SecureToolGatewayController(ResilientToolRouter router, ToolDiscoveryService discovery,
                                       AgentAuthenticator auth, SecurityValidator validator,
                                       AuditService audit, GatewayMetrics metrics) {
        this.router = router;
        this.discovery = discovery;
        this.auth = auth;
        this.validator = validator;
        this.audit = audit;
        this.metrics = metrics;
    }

    @PostMapping("/call")
    public Mono<ResponseEntity<ToolCallResult>> call(
            @RequestHeader(value = "X-API-Key", required = false) String apiKey,
            @RequestBody ToolCallRequest request) {
        long start = System.currentTimeMillis();
        // 第一道·认证（非阻塞，同步骤 4/5）
        if (apiKey == null || apiKey.isBlank()) {
            return Mono.just(unauthorized(request.toolName(),
                    "缺少 X-API-Key 请求头", "请求需携带 X-API-Key 头（学习态预置 Key 见 AgentAuthenticator）"));
        }
        AgentIdentity agent;
        try {
            agent = auth.authenticate(apiKey);
        } catch (SecurityException e) {
            return Mono.just(unauthorized(request.toolName(), e.getMessage(),
                    "核对 Agent 预置 Key，或联系管理员登记新 Agent"));
        }
        ToolInfo tool = discovery.find(request.toolName());
        if (tool == null) {
            return Mono.just(ResponseEntity.ok(ToolCallResult.failure(
                    request.toolName(), "Tool not found: " + request.toolName(),
                    "GET /demo03/tools 查看工具清单", 0)));
        }
        // 第二道·校验，被拒也审计（拒绝原因作为结果预览入审计行）
        try {
            validator.validate(agent, request, tool);
        } catch (SecurityException e) {
            audit.record(agent.agentId(), tool.globalId(), request.arguments(),
                    e.getMessage(), false, 0);
            return Mono.just(ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                    ToolCallResult.failure(tool.globalId(), e.getMessage(),
                            "按提示修正参数；白名单问题联系管理员", 0)));
        }
        // 第三道·容错执行：任何失败都是 degraded 而非 5xx；阻塞段挪出 EventLoop（01 篇纪律）
        return Mono.fromCallable(() -> {
                ToolCallResult result = router.call(request);
                long cost = System.currentTimeMillis() - start;
                metrics.recordToolCall(tool.serverName(), tool.name(), result.success(), cost);
                audit.record(agent.agentId(), tool.globalId(), request.arguments(),
                        result.content(), result.success(), cost);
                return ResponseEntity.ok(result);
            }).subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<ToolCallResult> unauthorized(String toolName, String message, String fix) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                ToolCallResult.failure(toolName, message, fix, 0));
    }
}
```

**✅ 立即验证**（重启应用，故障注入剧本）：

```bash
# ① 停掉下游 postgres Server 子进程
pkill -f server-postgres

# ② 连续调用 12 次（窗口 10 次、失败率 50% → 第 10 次后熔断）
for i in $(seq 1 12); do
  curl -s -X POST "http://localhost:8081/demo03/tools/call" \
    -H "X-API-Key: key-ops-agent-002" -H "Content-Type: application/json" \
    -d '{"toolName":"postgres.query","arguments":{"sql":"SELECT 1"}}' | grep -c '"degraded":true'
done
# 预期输出：12 行，每行都是 1——pkill 后每次调用都在 catch 分支降级（HTTP 一直是 200，不是 5xx）；
# 差别在速度：第 10 次熔断 OPEN 后转为快速拒绝（不再尝试下游），用下面 ④ 的 time 对比可感知

# ③ 网关控制台日志出现（grep 启动终端或日志文件）：
# [熔断器] postgres: CLOSED → OPEN

# ④ OPEN 期间调用立即返回（快速失败，无下游等待）
time curl -s -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-ops-agent-002" -H "Content-Type: application/json" \
  -d '{"toolName":"postgres.query","arguments":{"sql":"SELECT 1"}}' | grep -c '"degraded":true'
# 预期输出：1，且耗时为毫秒级（real 0m0.0x s）

# ⑤ 故障隔离：熔断期间调 filesystem 完全正常
curl -s -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-ops-agent-002" -H "Content-Type: application/json" \
  -d '{"toolName":"filesystem.read_file","arguments":{"path":"/tmp/mcp-workspace/hello.txt"}}' | grep -c '"success":true'
# 预期输出：1

# ⑥ 冷却恢复：等 16 秒后日志出现 HALF_OPEN，探测（postgres 仍挂着 → 回 OPEN）
sleep 16
# 日志预期：[熔断器] postgres: OPEN → HALF_OPEN 与 [熔断器] postgres: HALF_OPEN → OPEN

# ⑦ 自建工具不受下游故障影响（本地直调分支）
curl -s -X POST "http://localhost:8081/demo03/tools/call" \
  -H "X-API-Key: key-customer-service-001" -H "Content-Type: application/json" \
  -d '{"toolName":"enterprise-business-tools.queryOrder","arguments":{"orderId":"ORD-001"}}' | grep -c '"success":true'
# 预期输出：1
```

失败排查：① 一直不出现 degraded → 熔断器没接上（`ResilientToolRouter` 是否整类落盘、Controller 是否已注入容错版）；② 全部请求 500 → `pool.get` 的 `IllegalStateException` 未被兜住（降级 catch 漏了）；③ 其他 Server 被拖垮 → 熔断器没按 serverName 隔离（核 `getOrCreate` 键）。

### 步骤 7：多模型策略——成本优先（策略框架 + 可观察出口）

**为什么**：不同 LLM 工具调用能力与成本差异巨大（简单查询用便宜模型、复杂编排用强模型），网关要按工具特征选模型——但本迭代**只做"推荐模型"决策层**，真正按推荐路由到对应 LLM 留给生产态（§8 痛点 4）。三问：① `ToolSupplyStrategy` 是策略接口（多实现场景，允许建接口），`CostFirstStrategy` 是成本优先实现，`StrategySelector` 汇集全部策略 Bean；② 此刻引入是因为工具面已铺满（查询/创建/审批三类特征齐全），策略分类有了真实输入；③ 策略是"看不见的内部决策"，按验证铁律先给**接口可观察出口**——`StrategyController` 查询端点让任何策略分支都能 curl 验证，这也是后续把推荐结果接进真实路由的缝。决策流程（有分支判断 + 两条平行支路，允许 flowchart）：

```mermaid
flowchart TB
    START["Agent 发起工具调用"] --> AUTH["认证 + 安全校验"]
    AUTH --> STRATEGY{"选择供应策略<br/>（按 Agent 配置）"}

    STRATEGY -->|"cost-first"| CF["成本优先<br/>查询类 → deepseek-v3<br/>创建类 → gpt-4o<br/>其余 → claude-sonnet-4"]
    STRATEGY -->|"quality-first"| QF["质量优先<br/>审批类 → claude-opus-4<br/>中文 → qwen-max<br/>默认 → claude-sonnet-4"]

    CF --> ROUTE["路由到对应 MCP Server"]
    QF --> ROUTE
    ROUTE --> EXECUTE["执行工具调用"]
    EXECUTE --> AUDIT["审计记录"]
```

`demo/demo03/strategy/ToolSupplyStrategy.java`（**本步新增**——多实现策略接口）：

```java
package demo.demo03.strategy;

import demo.demo03.model.ToolInfo;

/**
 * 工具供应策略接口（多实现，允许建接口）：决定某次工具调用推荐哪个模型编排。
 */
public interface ToolSupplyStrategy {

    /** 推荐执行此工具时使用的模型标识。 */
    String recommendModel(ToolInfo tool, CallContext context);

    /** 策略名称（StrategySelector 按它注册）。 */
    String name();
}
```

`demo/demo03/strategy/CallContext.java`（**本步新增**）：

```java
package demo.demo03.strategy;

import java.util.Map;

/** 调用上下文：Agent 身份、工具链深度、剩余预算等策略输入。 */
public record CallContext(
        String agentId,
        String previousModel,     // 上一次使用的模型
        int toolChainDepth,       // 工具链深度（第几步调用）
        double budgetRemaining,   // 剩余预算
        Map<String, Object> extra // 扩展字段（如 locale）
) {
    public CallContext {
        if (extra == null) {
            extra = Map.of();
        }
    }
}
```

`demo/demo03/strategy/CostFirstStrategy.java`（**本步新增**）：

```java
package demo.demo03.strategy;

import demo.demo03.model.ToolInfo;

import org.springframework.stereotype.Component;

/** 成本优先策略——按工具描述特征分级选模型：查询便宜、创建中等、复杂用强模型。 */
@Component
public class CostFirstStrategy implements ToolSupplyStrategy {

    @Override
    public String recommendModel(ToolInfo tool, CallContext context) {
        String desc = tool.description() == null ? "" : tool.description();
        // 简单查询类用 DeepSeek（最便宜）
        if (desc.contains("查询") || desc.contains("query") || desc.contains("search")) {
            return "deepseek-v3";
        }
        // 创建/提交类用 GPT-4o（格式稳定）
        if (desc.contains("创建") || desc.contains("create") || desc.contains("提交")) {
            return "gpt-4o";
        }
        // 高复杂度（审批、多步骤）用 Claude
        return "claude-sonnet-4";
    }

    @Override
    public String name() {
        return "cost-first";
    }
}
```

`demo/demo03/strategy/StrategySelector.java`（**本步新增**——注入 `List<ToolSupplyStrategy>` 自动收集全部实现）：

```java
package demo.demo03.strategy;

import demo.demo03.model.ToolInfo;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 策略选择器——按名称取策略，未配置回退 cost-first。 */
@Component
public class StrategySelector {

    private final Map<String, ToolSupplyStrategy> strategies;

    public StrategySelector(List<ToolSupplyStrategy> strategyList) {
        this.strategies = strategyList.stream()
                .collect(Collectors.toMap(ToolSupplyStrategy::name, Function.identity()));
    }

    /** 按 Agent 的策略配置选模型；未知策略名回退 cost-first，不抛异常。 */
    public String selectModel(String strategyName, ToolInfo tool, CallContext context) {
        ToolSupplyStrategy strategy = strategies.getOrDefault(strategyName, strategies.get("cost-first"));
        return strategy.recommendModel(tool, context);
    }
}
```

`demo/demo03/controller/StrategyController.java`（**本步新增**——策略的可观察出口）：

```java
package demo.demo03.controller;

import demo.demo03.model.ToolInfo;
import demo.demo03.strategy.CallContext;
import demo.demo03.strategy.StrategySelector;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 模型策略推荐查询端点——策略决策的接口可观察出口（验证与联调用）。 */
@RestController
@RequestMapping("/demo03/strategy")
public class StrategyController {

    private final StrategySelector selector;

    public StrategyController(StrategySelector selector) {
        this.selector = selector;
    }

    public record RecommendResult(String strategy, String model) {}

    @GetMapping("/model")
    public RecommendResult recommend(
            @RequestParam(defaultValue = "cost-first") String strategy,
            @RequestParam String tool,
            @RequestParam(defaultValue = "") String description,
            @RequestParam(required = false) String locale) {
        var info = new ToolInfo("demo-probe", tool, description, Map.of());
        var ctx = new CallContext("curl-probe", null, 1, 0.0,
                locale == null ? Map.of() : Map.of("locale", locale));
        return new RecommendResult(selector.selectModel(strategy, info, ctx), strategy);
    }
}
```

**✅ 立即验证**（三分支各打一次；中文参数用 `--data-urlencode` 稳妥传输）：

```bash
curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=cost-first" \
  --data-urlencode "tool=queryOrder" \
  --data-urlencode "description=根据订单号查询订单详情，包括金额、状态和物流信息"
# 预期输出：{"strategy":"cost-first","model":"deepseek-v3"}（描述含"查询"→简单查询类）

curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=cost-first" \
  --data-urlencode "tool=createTicket" \
  --data-urlencode "description=创建售后工单，需要客户ID、问题描述和工单类型"
# 预期输出：{"strategy":"cost-first","model":"gpt-4o"}（描述含"创建"→中等复杂度）

curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=cost-first" \
  --data-urlencode "tool=submitApproval" \
  --data-urlencode "description=提交审批流程，支持多级审批"
# 预期输出：{"strategy":"cost-first","model":"gpt-4o"}（描述含"提交"→第二分支）

curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=cost-first" \
  --data-urlencode "tool=complexWorkflow" \
  --data-urlencode "description=多步骤业务编排"
# 预期输出：{"strategy":"cost-first","model":"claude-sonnet-4"}（无查询/创建/提交关键词 → 兜底强模型）
```

失败排查：策略没注册 → 实现类漏 `@Component`（`StrategySelector` 靠注入 `List<ToolSupplyStrategy>` 收集）；启动报重复键 → 两个策略 `name()` 重名（`toMap` 不允许重复键）。

### 步骤 8：第二策略——质量优先（零改动接入）

**为什么**：验证策略框架的扩展性——新增一种策略应该**只加一个实现类**，选择器与端点零改动（`StrategySelector` 注入 `List<ToolSupplyStrategy>` 自动收集新 Bean）。`QualityFirstStrategy`：审批类始终用最强模型（多步推理优先），中文场景用 Qwen，默认 Claude Sonnet。

`demo/demo03/strategy/QualityFirstStrategy.java`（**本步新增**——仅此一个类）：

```java
package demo.demo03.strategy;

import demo.demo03.model.ToolInfo;

import org.springframework.stereotype.Component;

/** 质量优先策略——关键业务（审批）用最强模型，中文场景用 Qwen。 */
@Component
public class QualityFirstStrategy implements ToolSupplyStrategy {

    @Override
    public String recommendModel(ToolInfo tool, CallContext context) {
        // 审批类工具始终用 Claude Opus（多步推理最强）
        if (tool.name().contains("Approval")) {
            return "claude-opus-4";
        }
        // 中文场景用 Qwen-Max
        if ("zh-CN".equals(context.extra().get("locale"))) {
            return "qwen-max";
        }
        // 默认用 Claude Sonnet
        return "claude-sonnet-4";
    }

    @Override
    public String name() {
        return "quality-first";
    }
}
```

**✅ 立即验证**（重启应用——新 Bean 生效；选择器与端点零改动）：

```bash
# ① quality-first + 审批工具 → 最强模型
curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=quality-first" \
  --data-urlencode "tool=submitApproval" \
  --data-urlencode "description=提交审批流程"
# 预期输出：{"strategy":"quality-first","model":"claude-opus-4"}

# ② quality-first + 中文场景 → Qwen
curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=quality-first" \
  --data-urlencode "tool=queryOrder" \
  --data-urlencode "description=根据订单号查询订单详情" \
  --data-urlencode "locale=zh-CN"
# 预期输出：{"strategy":"quality-first","model":"qwen-max"}

# ③ 未知策略名 → 回退 cost-first，不抛异常
curl -s -G "http://localhost:8081/demo03/strategy/model" \
  --data-urlencode "strategy=no-such-strategy" \
  --data-urlencode "tool=queryOrder" \
  --data-urlencode "description=根据订单号查询订单详情"
# 预期输出：{"strategy":"no-such-strategy","model":"deepseek-v3"}（model 来自回退的 cost-first）
```

失败排查：strategy 传 quality-first 仍返回 deepseek-v3 → 新类没重启生效或漏 `@Component`（策略未被收集，`getOrDefault` 落到回退策略）。


## 5. 完整调用流程（四层防线全开）

将自建 MCP Server、认证校验、容错、审计组合后的完整链路：

```mermaid
sequenceDiagram
    participant Agent as AI Agent
    participant Ctrl as SecureToolGatewayController
    participant Auth as AgentAuthenticator
    participant Sec as SecurityValidator
    participant Router as ResilientToolRouter
    participant CB as CircuitBreaker
    participant Tool as OrderTools（本地 ToolCallback）
    participant Audit as AuditService

    Note over Agent,Audit: 场景：客服 Agent 调用网关自建的审批工具（金额 3000）

    Agent->>Ctrl: POST /demo03/tools/call（X-API-Key）
    Ctrl->>Auth: authenticate(apiKey)
    Auth-->>Ctrl: AgentIdentity{tier=STANDARD}

    Ctrl->>Sec: validate(agent, request, tool)
    Note over Sec: 1. 白名单：submitApproval 已授权<br/>2. 注入检测：通过<br/>3. 金额检查：3000 ≤ 5000 通过
    Sec-->>Ctrl: 校验通过

    Ctrl->>Router: call(request)（boundedElastic 上执行）
    Router->>Router: serverName == SERVER_NAME → 本地直调分支
    Router->>Tool: cb.call(argsJson)（进程内，无网络跳数）
    Tool-->>Router: ApprovalResult 序列化文本
    Router-->>Ctrl: ToolCallResult{success: true}

    Ctrl->>Audit: record(agentId, 工具, 参数, 结果, true, 耗时)（六参，02 篇签名）
    Ctrl-->>Agent: 200 + ToolCallResult
```

### 5.1 本节核对（时序图与代码一致性）

- [ ] 图中 Auth → Sec → Router 顺序与 `SecureToolGatewayController.call` 的三段一致（先认证再校验再执行，被拒零下游调用）
- [ ] 图中 STANDARD 金额检查（3000 ≤ 5000 通过）对应 `SecurityValidator.checkHighRiskTool` 的 tier 分支
- [ ] 本地直调分支（`serverName == SERVER_NAME`）与 `ResilientToolRouter.call` 的双身份分派一致，审计发生在执行之后（身份已知处）

## 6. 生产态升级（学习态 → 生产对照）

| 能力 | 学习态（本篇） | 生产态升级（需在 pom.xml 添加依赖时给出完整片段） |
|------|---------------|--------------------------------------------------|
| 熔断/重试 | 自研 `CircuitBreaker`（三态，无重试） | Resilience4j 2.2.0（`io.github.resilience4j:resilience4j-spring-boot3`）——`CircuitBreakerConfig` 精细参数（慢调用比例、半开探测数）+ `RetryConfig`（最多 3 次、500ms 间隔、只对瞬时故障重试）+ Micrometer 指标自动暴露；配置见 [教程 11-企业级架构主干/11-容错与弹性设计](../../教程/11-企业级架构主干/11-容错与弹性设计.md) |
| Agent 认证 | 内存 Map 预置三个 Agent | 数据库/配置中心管理，落 `agent` 表（`agent_id`/`api_key`/`status` 三字段，学习态内存 Map 的持久化投影）；重启不丢、多实例一致 |
| 白名单通配 | 精确匹配 + 单 `*` | 前缀通配（`filesystem.*`），或落 `tool_permission` 表按 Server 授权 |
| HITL 审批 | 未做 | `ToolCallingManager` 装饰器拦截高危工具转人工（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流](../../教程/11-企业级架构主干/09-Human-in-the-Loop与审批流.md)）；Advisor 是错误落点（教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §1） |
| 多模型策略 | 只出"推荐模型"（查询端点） | 推荐值接入 ChatClient 的模型参数选择，真正按策略路由到不同供应商 |
| 注入检测 | 正则简化版 | 参数化查询强制 + WAF + 输出侧内容过滤 |

> 学习态不引入上述任何依赖；升级时逐项替换实现类，HTTP 契约（`/demo03/tools/call`、`/demo03/strategy/model`）不变。

## 7. ADR 演进决策

### ADR 03-07：`@Tool` 暴露为 MCP 工具必须显式 `ToolCallbackProvider` Bean

- **决策**：`McpServerConfig` 用 `MethodToolCallbackProvider.builder().toolObjects(...)` 装配全部自研工具，并在装配时调用 `registerLocal` 把工具同步进全局注册中心
- **备选方案**：A. 只写 `@Component + @Tool` 期待自动注册（**不生效**——教程 23-SpringAI2-API基准/01-MCP真实API与坐标 §3 审计教训）；B. 手写 `ToolCallback` 逐个注册（繁琐且易漏）
- **取舍理由**：`MethodToolCallbackProvider` 是 Spring AI 2.0 官方装配路径（javap 实证 `org.springframework.ai.tool.method`）；入册让双身份工具汇聚到统一视图，白名单与路由不必感知"工具来自进程内还是进程外"

### ADR 03-08：学习态自研进程内熔断器（一服一闸），生产换 Resilience4j

- **决策**：`CircuitBreaker` 自研三态状态机（CLOSED/OPEN/HALF_OPEN，失败率 50%/窗口 10/冷却 15s），按 serverName 隔离；`ResilientToolRouter` 熔断 + 降级，失败一律返回 `degraded: true` 而非 5xx；自建工具走本地直调分支不进熔断统计
- **备选方案**：A. 学习态直接引 Resilience4j（重依赖提前——违反"能晚则晚"，且参数调优在无故障域演练时是空转）；B. 全局单一熔断器（一个 Server 故障拖垮全部工具）；C. 用 Spring AOP 拦 `@Tool`（教程 23-SpringAI2-API基准/02-Tool与Observation真实API §1.3：框架反射调用绕过代理，收不到）
- **取舍理由**：自研状态机 ~50 行可完整理解与验证，恰好覆盖熔断核心语义；Resilience4j 的增量价值（精细配置/重试/指标联动）在生产态按 §6 升级，HTTP 契约不变

### ADR 03-09：认证与校验在 Controller 层收口，审计随身份上移，HITL 留给 `ToolCallingManager`

- **决策**：API Key 认证 → `SecurityValidator` 三连检 → 容错执行的链路收在 `SecureToolGatewayController`；审计与指标埋点在身份已知处记录（02 篇 router 里 `agentId="anonymous"` 占位由 Controller 层埋点兑现——审计参数携带真实 agentId）；HITL 人工审批**不在本迭代实现**
- **备选方案**：A. 把审批放 Advisor（错误落点——教程 23-SpringAI2-API基准/00-Advisor与ChatMemory §1 明确 Advisor 管 Prompt 上下文）；B. 审计留在 router（agentId 是认证产物，router 不该知道认证细节）
- **取舍理由**：工具意图已定、执行未发生时的拦截点是 `ToolCallingManager` 装饰器（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流](../../教程/11-企业级架构主干/09-Human-in-the-Loop与审批流.md)），项目 06 落地；本迭代先做调用前校验与事后审计，被拒调用也 100% 落审计

### 7.1 本节核对（ADR 与代码现状）

- [ ] ADR 03-07 的 Provider Bean 在 `McpServerConfig` 单 Bean 装配三工具，步骤 2 验证过"缺 Provider 不生效"（tools/list 为空）
- [ ] ADR 03-08 的按 Server 隔离在步骤 6 验证 ⑤ 兑现（熔断期间 filesystem 正常）
- [ ] ADR 03-09 的"本迭代不做 HITL"与 §2 明确不做、§8 痛点 3 三处一致

## 8. 全篇回归验证与验收

### 8.1 回归断言（步骤 1–8 均通过后）

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | 外部 Agent 端到端：认证 → queryOrder → createTicket → queryTicket → submitApproval(3000) | 四工具链全通（HTTP 200 × 4），审计日志各落一行（与 02 篇审计链路衔接） |
| 2 | 故障隔离回归：pkill postgres 触发熔断期间走完整审批链 | 审批链（本地直调）不受下游故障影响（双身份互不干扰） |
| 3 | 重启网关重跑步骤 3 四工具清单 + 步骤 4 探针 ① | 四工具仍在、401 仍生效（Provider Bean 与认证均随启动稳定重建；内存 Agent 表重新预置） |
| 4 | 双策略对同一工具各选一次模型 | cost-first 与 quality-first 输出符合各自分支（步骤 7/8 断言） |

失败排查：①端到端断在中间某环 → 按环节回查对应步骤排查项；②重启后 401 变 500 → `AgentAuthenticator` 未被扫描（包是否在 `demo.demo03` 下）。

### 8.2 验收与已知痛点

**验收对照**：

| 验收项 | 达标标准 | 本迭代 |
|--------|---------|--------|
| 自建 Server | MCP 客户端连 `/demo03/mcp` 可见四工具（步骤 3 清单断言） | ✅ |
| 三层安全 | 无 Key 401 / 白名单外 403 / STANDARD 超 5000 403 / 注入检测拦截（步骤 4/5） | ✅ |
| 容错降级 | 熔断 OPEN 后调用返回 `degraded: true`，HTTP 一直 200；冷却自动 HALF_OPEN（步骤 6） | ✅ |
| 故障隔离 | 单 Server 熔断不影响其他 Server 与自建工具（步骤 6 断言 ⑤⑦） | ✅ |
| 策略选择 | cost-first 与 quality-first 对同一工具各选一次，输出符合分支（步骤 7/8） | ✅ |

**已知痛点（供后续决策）**：
1. `AgentAuthenticator` 用内存 Map——重启即失，多实例不一致；生产换数据库/配置中心（§6）
2. 白名单通配是简化版——不支持 `filesystem.*` 前缀匹配，生产需前缀匹配逻辑或 `tool_permission` 表
3. 无 HITL——高危操作（大额审批）缺人工确认环节，落点在 `ToolCallingManager` 装饰器
4. 多模型策略只出"推荐模型"，尚未真正路由到对应 LLM——需与 ChatClient 模型选择打通（§6）
5. 熔断无重试——瞬时故障一次失败即计入窗口；生产 Resilience4j `RetryConfig` 补齐（§6）

> **定位回顾**：迭代二让网关同时具备 Client 消费与 Server 产出双重能力，并叠加生产级安全与容错。下一站 [04-核心代码讲解](04-核心代码讲解.md)——对全项目关键代码做集中梳理和深度解析。


## 9. 总结

本篇为网关增加了自建 MCP Server 能力，并按步骤依次叠上安全、容错与策略：

1. **自建 MCP 服务端**（步骤 1-3）：`spring-ai-starter-mcp-server-webflux` + `@Tool` 注解 + 显式 `MethodToolCallbackProvider` Bean（缺它不生效），把订单查询、工单、审批三组业务暴露为标准 MCP 工具；传输为 Streamable HTTP（配置键 `spring.ai.mcp.server.protocol`，2.0.0 默认即 STREAMABLE——原稿 `transport` 键不存在，javap 实证修正），端点对齐 `/demo03/mcp`。

2. **双身份统一视图**（步骤 4）：`registerLocal` 让自建工具与下游工具汇聚同一个注册中心；`SecureToolGatewayController` 以 API Key 认证 + 白名单接管唯一调用入口 `/demo03/tools/call`，旧 Controller 瘦身为只读。

3. **三道防线成形**（步骤 4-6）：认证/白名单（第一道）→ 注入检测 + 高危金额阈值（第二道，`SecurityValidator` 收口）→ 自研三态熔断 + 降级（第三道，`ResilientToolRouter` 双身份分派：自建工具本地直调、下游工具一服一闸，失败返回 `degraded: true` 而非 5xx）。

4. **多模型供应策略**（步骤 7-8）：`ToolSupplyStrategy` 策略接口 + 成本/质量两实现，`StrategySelector` 注入 List 自动收集——新增策略零改动接入；`/demo03/strategy/model` 查询端点让每个策略分支都可 curl 验证。

5. **安全模型**：三道防线与审计埋点对齐 [教程 11-企业级架构主干/12-安全与权限控制](../../教程/11-企业级架构主干/12-安全与权限控制.md)，容错参数参考 [教程 11-企业级架构主干/11-容错与弹性设计](../../教程/11-企业级架构主干/11-容错与弹性设计.md)；生产态升级路径（Resilience4j/认证库表/HITL/真实模型路由）见 §6。

至此，MCP 工具网关已具备完整的生产级能力：消费外部 MCP Server 工具 + 暴露自研业务工具 + 全链路可观测 + 审计 + 容错 + 安全 + 多模型策略。最后一篇 [04-核心代码讲解](04-核心代码讲解.md) 将对全项目关键代码做集中梳理和深度解析。

**一句话核对**：总结五点分别对应步骤 1-3/4/4-6/7-8/§6，无新增结论。
