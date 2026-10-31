# 项目 34：Agent治理与运行时中台 — 06-Gateway多Agent路由

> **定位**：把"中台"二字兑现——第二个业务 Agent（备份助手）**复制治理链即接入**（四件套+权限规则原样挂上，接入成本≈一个 Bean 方法），再由 `GatewayBootstrap` 统一收编：一个 Gateway 持多 Agent、`SendOptions.withAgentId` 显式路由、会话管理与排队归框架（[教程 26/13 §5]）。上一版痛点：第二个 Agent 接入时治理要手动搬、入口散（接 [05 篇](05-预算与成本治理.md) §6 痛点 1）。
>
> **四问**：①新增了什么需求——备份助手（第二被治理对象）+ Gateway 统一入口；②影响了哪些模块——`tools/BackupTools`、`config/` 增图纸与 Gateway Bean、`OpsChatController` 增 `/gateway/chat`；③架构如何演进——单 Agent 治理 → 多 Agent 统一收编（中台形态成立）；④上一版痛点——治理不可复制、入口散（[05 篇](05-预算与成本治理.md) §6）。
>
> 「遇到阻塞？→ [教程 26-AgentScopeJava框架/13-SpringBoot集成与Channel网关 §2.1/§5]（Bean 生命周期分层与 GatewayBootstrap）」

## 1. 开工推演：第二位住客与统一前台

备份助手要接入平台。v5 的世界：治理链是巡检助手图纸上的"私有装修"，新 Agent 要把四件套代码抄一遍、入口还得另开。v6 的世界分两步走平：

1. **接入成本显形**：备份助手的图纸**挂上同款四件套与权限规则**——审计/留痕/限流/预算全套生效，代码量 = 一次构造器复用 + 一行挂接。**治理链是"图纸的挂件"这个设计在接入日兑现红利**：不是"拷贝治理代码"，是"再 new 一份中间件列表"（台账 Bean 共享——两个 Agent 的治理事件进同一本账）；
2. **统一前台**：`GatewayBootstrap` 把两个 Agent 收编进一个 Gateway——`withAgentId("backup")` 显式路由、缺省走 mainAgent；同会话排队（同会话串行防 Agent 自己打架）与会话映射归框架。**共享台账 + 统一前台 = 中台成立的两个标志**。

| 角色 | 真实组件（出现步骤） | 一句话职责 |
|---|---|---|
| 第二住客 | `BackupTools` + `backupAgentBuilder`（步骤 1） | 带工具、挂同款治理链 |
| 统一前台 | `GatewayBootstrap` + `uniChannel`（步骤 2） | 会话映射/排队/路由三件套 |
| 路由出口 | `/gateway/chat`（步骤 3） | withAgentId 显式分派 |

### 1.1 本篇建成什么：结构总览

```
demo.demo34
├── ApplicationDemo34.java               # 00 篇已建（零改动）
├── config/
│   └── AgentConfig.java                # 步骤 1/2：BackupTools Bean + backupAgentBuilder + gateway Bean + uniChannel Bean
├── controller/
│   └── OpsChatController.java          # 步骤 3：增 GET /gateway/chat
└── tools/
    ├── InspectTools.java               # （v1 已有）
    ├── MaintenanceTools.java           # （v4 已有）
    └── BackupTools.java                # 步骤 1：backup_now 工具（第二住客的手）
```

### 1.2 本篇机制全景

**图 ① Gateway 统一前台结构图** —— 多 Agent 与三件套的位置。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    W["运维/业务 curl<br/>GET /gateway/chat"] --> GW["GatewayBootstrap<br/>① 会话映射 ② 同会话排队 ③ 路由"]
    GW -->|"withAgentId(inspect)"| A1["巡检助手<br/>治理链四件套"]
    GW -->|"withAgentId(backup)"| A2["备份助手<br/>治理链四件套（同款）"]
    GW -->|"缺省 mainAgent"| A1

    style GW fill:#fff9c4
    style A1 fill:#f7f9f4
    style A2 fill:#f7f9f4
```

**读图结论**：两个 Agent 各挂同款治理链（审计/留痕/限流/预算 Bean 共享——治理事件同一本账），Gateway 只管"门"不管"治理"——**前台统一、治理随图纸走**，两层各司其职。

---

**图 ② 接入成本对照图** —— 第二住客的清单有多短。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    NEW["接入备份助手要写什么"] --> B1["① 工具类（业务本身）"]
    NEW --> B2["② 图纸 Bean：人设+工具+治理链挂接"]
    NEW --> B3["③ Gateway 一行 .agent(backup, …)"]
    NEW --> N["不需要写的：<br/>审计/限流/留痕/预算的实现<br/>审批台/台账/回放端点<br/>（全部复用）"]

    style N fill:#eef7ee
    style B1 fill:#f7f9f4
    style B2 fill:#f7f9f4
    style B3 fill:#f7f9f4
```

**读图结论**：要写的全是**业务**（工具与图纸），不需要写的是**治理**（全部复用）——这就是 ADR-3401"接入即受治"的最终形态。

## 2. 动手前：工程基线确认

05 篇终态之上增量。确认两点：

1. 05 篇全绿（预算熔断在位——两个 Agent 共享同一预算台账：**总额是平台的不是单个 Agent 的**）
2. 概念对表：`GatewayBootstrap.builder().agent(...).mainAgent(...).build()` → `chatUiChannel()`（[教程 26/13 §5]；`ChatUiChannel` 全应用唯一——Bean 单例）

## 3. 步骤流（抄一步、跑一步）

### 步骤 1：第二住客——备份工具与图纸

**三问**：①干什么——`BackupTools.backup_now`（备份动作本体；ask 档——备份也是写操作）与备份图纸；②为什么此刻——Gateway 要有两个住客才立得住；③为什么这么写——**治理链照抄挂接**（四件套 new 一次、台账 Bean 注入共享——"复制成本≈一个 Bean 方法"的实证）；**备份工具走 ask**（备份是写操作——allow 只给只读，规则纪律跨 Agent 一致）。

`demo/demo34/tools/BackupTools.java`：

```java
package demo.demo34.tools;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 备份工具 —— 第二住客的手（ask 档：备份是写操作，规则纪律跨 Agent 一致）。
 */
public class BackupTools {

    public record BackupRecord(String id, String scope, Instant at) {}

    private final Map<String, BackupRecord> ledger = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();

    @Tool(
            name = "backup_now",
            description = "执行指定范围的备份任务（scope：config / db_schema / workspace）。备份是写操作，需人工审批。",
            readOnly = false,
            concurrencySafe = false)
    public String backupNow(
            @ToolParam(name = "scope", description = "备份范围：config / db_schema / workspace")
            String scope) {
        BackupRecord rec = new BackupRecord("bkp-" + seq.incrementAndGet(), scope, Instant.now());
        ledger.put(rec.id(), rec);
        return "备份完成：" + rec.id() + "（" + scope + "）";
    }

    public List<BackupRecord> ledgerSnapshot() {
        return List.copyOf(ledger.values());
    }
}
```

在 `demo/demo34/config/AgentConfig.java` **追加**（工具 Bean + 备份图纸；治理链四件套原样挂接）：

```java
    /** ★ 本步新增：备份工具 Bean。 */
    @Bean
    public demo.demo34.tools.BackupTools backupTools() {
        return new demo.demo34.tools.BackupTools();
    }

    /** ★ 本步新增：备份图纸——治理链四件套同款挂接（接入成本 ≈ 一个 Bean 方法，ADR-3401 的接入日兑现）。 */
    @Bean
    public HarnessAgent.Builder backupAgentBuilder(
            OpenAIChatModel chatModel,
            demo.demo34.middleware.GovernanceLedger governanceLedger,
            demo.demo34.middleware.DecisionTraceLedger decisionTraceLedger,
            @Value("${demo34.governance.rate-limit-per-minute:10}") int rateLimitPerMinute,
            demo.demo34.middleware.BudgetLedger budgetLedger,
            demo.demo34.tools.BackupTools backupTools,
            io.agentscope.core.permission.PermissionContextState governancePermissionContext) {
        io.agentscope.core.tool.Toolkit toolkit = new io.agentscope.core.tool.Toolkit();
        toolkit.registerTool(backupTools);
        return HarnessAgent.builder()
                .name("backup-assistant")
                .agentId("backup-assistant")
                .sysPrompt("""
                        你是备份运维助手，执行备份类任务。只处理备份相关请求，其他请求请走对口助手。
                        """)
                .model(chatModel)
                .workspace(Path.of("./workspace/backup"))
                .toolkit(toolkit)
                .permissionContext(governancePermissionContext)   // 同款权限闸（backup_now 走 DEFAULT→确认）
                // 同款治理链四件套——台账 Bean 共享：两个 Agent 的治理事件同一本账
                .middlewares(java.util.List.of(
                        new demo.demo34.middleware.AuditMiddleware(governanceLedger),
                        new demo.demo34.middleware.TraceMiddleware(decisionTraceLedger),
                        new demo.demo34.middleware.RateLimitMiddleware(governanceLedger, rateLimitPerMinute),
                        new demo.demo34.middleware.BudgetMiddleware(budgetLedger)));
    }
```

**✅ 立即验证**：`mvn clean compile` → `BUILD SUCCESS`。

**一问自查**：`backup_now` 没配 ask 规则，它会走哪档？（答：**DEFAULT 兜底 → 要确认**——v4 的"新工具默认最严"保险在跨 Agent 场景再次生效；之后运维按需为它补一条显式 ask 规则。**兜底在、补规则是优化不是必须**。）

### 步骤 2：Gateway 统一前台

**三问**：①干什么——`GatewayBootstrap` Bean 收编两个 Agent + `ChatUiChannel` Bean（单例）；②为什么此刻——两个住客就位；③为什么这么写——**Gateway/Channel 装配成 Bean**（全应用唯一——重复创建分裂会话表，[教程 26/13 §2.1]）；**mainAgent 指巡检**（缺省路由的老住客）。

在 `demo/demo34/config/AgentConfig.java` **追加**：

```java
    /** ★ 本步新增：Gateway 统一前台——收编两个住客（Bean 单例：全应用唯一，重复创建分裂会话表）。 */
    @Bean
    public io.agentscope.harness.agent.gateway.HarnessGateway harnessGateway(
            HarnessAgent.Builder inspectAgentBuilder,
            HarnessAgent.Builder backupAgentBuilder) throws Exception {
        return io.agentscope.harness.agent.gateway.GatewayBootstrap.builder()
                .agent("inspect", inspectAgentBuilder.build())     // 住客一（mainAgent）
                .agent("backup", backupAgentBuilder.build())       // 住客二
                .mainAgent("inspect")
                .build();
    }

    /** ★ 本步新增：统一入口 Channel（Gateway 的会话映射/排队/路由三件套）。 */
    @Bean
    public io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel governanceChannel(
            io.agentscope.harness.agent.gateway.HarnessGateway gateway) {
        return gateway.chatUiChannel();
    }
```

> **⚠️ Bootstrap 的 builder 方法签名以你本地 javap 为准**（`agent(String, HarnessAgent)` 或 builder 变体、`build()` 是否抛检查异常）——铁律 0 现场执行：`javap -classpath <harness jar> io.agentscope.harness.agent.gateway.GatewayBootstrap\$Builder`。文档给的是结构方向，签名以 jar 为准。

**✅ 立即验证**（重启应用）：启动正常、日志见 Gateway 装配痕迹。

**一问自查**：Gateway 的 Agent 用的是 `build()` 出的**实例**而非 Builder——实例不被 `Mono.using` 管理会泄漏吗？（答：Gateway 形态下实例由 Gateway 长期持有（[教程 26/13 §5] 的平台形态）——**生命周期模型换挡**：请求级 build/close 是"对话服务"形态，Gateway 持有是"平台前台"形态；两者的资源管理责任方不同（后者在 Gateway 的 start/stop）。形态与生命周期必须配套选择。）

### 步骤 3：统一路由端点

在 `demo/demo34/controller/OpsChatController.java` 中：构造器增 `ChatUiChannel` 注入，类内**追加**：

```java
    /** ★ 本步新增：Gateway 统一路由端点——withAgentId 显式分派，缺省 mainAgent。 */
    @GetMapping(value = "/gateway/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> gatewayChat(@RequestParam String userId,
                                                     @RequestParam String message,
                                                     @RequestParam(required = false) String agent) {
        var options = io.agentscope.harness.agent.gateway.channel.chatui.SendOptions
                .userId(userId)
                .withAgentId(agent == null ? "inspect" : agent);
        return governanceChannel.sendStream(options, message)
                .filter(e -> e.getType() == io.agentscope.core.event.AgentEventType.TEXT_BLOCK_DELTA)
                .map(e -> ServerSentEvent.<String>builder()
                        .event("delta")
                        .data(((io.agentscope.core.event.TextBlockDeltaEvent) e).getDelta())
                        .build());
    }
```

**✅ 立即验证**（重启后，三连发）：

```bash
# ① 缺省路由：走 mainAgent（巡检）
curl -N "http://localhost:8081/demo34/ops/gateway/chat?userId=wu&message=CPU%E6%80%8E%E4%B9%88%E6%A0%B7" | tail -2
# 预期输出：巡检助手风格的回答（读指标）

# ② 显式路由 backup：备份助手应答
curl -N "http://localhost:8081/demo34/ops/gateway/chat?userId=wu&agent=backup&message=%E5%A4%87%E4%BB%BD%E9%85%8D%E7%BD%AE" | tail -2
# 预期输出：备份助手回答（可能提示需审批——DEFAULT 兜底确认了 backup_now）

# ③ 治理账合流：两个 Agent 的调用在同一本审计账
curl -s "http://localhost:8081/demo34/ops/governance/audit" | grep -c "CALL_START"
# 预期输出：>=2（两个住客的调用都在）
```

失败排查：②路由错 → `withAgentId` 的 agentId 与注册名核对；③账不全 → 备份图纸是否真挂了治理链（挂接核对）；Gateway 启动异常 → javap 核对 Bootstrap 签名（文档头注）。

**一问自查**：②里备份助手"提示需审批"——这个确认在 Gateway 形态下走哪个恢复通道？（答：`sendStream` 的事件流直通——`RequireUserConfirm` 事件会作为事件帧流给调用方，恢复走 ConfirmResult 通道（同 v4）。**Gateway 只换门不换闸**——治理机制在 Agent 层，前台变化不影响它们。）

## 4. 验收标准（v6 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 接入即受治 | 备份助手的调用在审计/留痕/限流/预算四本账上都有记录（步骤 3 ③） |
| 2 | 路由正确 | 缺省 mainAgent、`withAgentId` 精确分派（步骤 3 ①②） |
| 3 | 前台唯一 | Gateway/Channel 各一个 Bean（代码审读） |
| 4 | 预算共享 | 两个 Agent 的 token 累进同一本预算账（总额平台视角） |
| 5 | 接入成本 | 新 Agent 的治理代码 ≈ 挂接一行 + 构造注入（无治理实现拷贝） |

## 5. 本迭代的 ADR 落点

| 关联 ADR | 新增决策 | 理由 |
|----------|---------|------|
| 新增 ADR-3415 | 治理链随图纸挂接、台账 Bean 共享 | 接入成本≈一个 Bean 方法；治理事件同一本账（平台视角） |
| 新增 ADR-3416 | Gateway/Channel Bean 单例；Gateway 形态下实例由 Gateway 持有（生命周期换挡） | 前台唯一；形态与生命周期配套选择 |

完整总账见 [09-ADR架构决策记录.md](09-ADR架构决策记录.md)。

## 6. v6 的痛点（演进的真实驱动力）

中台形态成立后，最后一块是"看得见整个平台"：

1. **治理数据散在四本账**——审计/留痕/预算/审批各查各的，值班想要"一屏看全局"（v7 解决：治理指标汇总出口）

## 7. 合上书之前

**一句话带走**：**接入即受治的最终形态是"要写的全是业务，不需要写的全是治理"；前台统一、治理随图纸走——两层各司其职，中台才算成立。**

**合上书自测**：

1. 第二住客的治理代码写了多少？（回看 §1.2 图 ②：挂接+注入，零实现拷贝）
2. `backup_now` 没配规则走哪档？（回看步骤 1 自查：DEFAULT 兜底）
3. Gateway 形态下实例谁管？（回看步骤 2 自查：Gateway 持有，生命周期换挡）
4. 预算是谁的？（回看 §2 确认 2：平台的不是单个 Agent 的）
5. Gateway 只换门不换闸是什么意思？（回看步骤 3 自查：治理在 Agent 层）

**下一钩子**：四本账散着看太累——最后一版把治理指标汇总成一屏（[07-可观测出口.md](07-可观测出口.md)）。

## 8. 全篇回归验证

| # | 操作 | 预期（PASS 判据） |
|---|------|------------------|
| 1 | `mvn clean compile` | `BUILD SUCCESS` |
| 2 | v4/v5 重放 | 审批台与预算熔断对两个住客都生效 |
| 3 | 路由复验 | 双路由行为稳定 |
| 4 | 接入演练 | 心算第三住客的接入清单（验证本篇清单的可复制性） |

→ [07-可观测出口.md](07-可观测出口.md)

## 变更史

- 2026-10-31：初版（AgentScope 2.0.3 实证基线：`GatewayBootstrap`/`HarnessGateway.chatUiChannel()`/`SendOptions.userId/withAgentId`/`sendStream` 全按本地 jar javap 与 [教程 26-AgentScopeJava框架/13 篇] 口径；Bootstrap builder 细节签名标注以本地 javap 为准）。
